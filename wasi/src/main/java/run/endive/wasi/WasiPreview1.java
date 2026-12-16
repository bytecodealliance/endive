package run.endive.wasi;

import static java.lang.Math.max;
import static java.lang.Math.min;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.toList;
import static run.endive.wasi.Descriptors.DataReader;
import static run.endive.wasi.Descriptors.DataWriter;
import static run.endive.wasi.Descriptors.Descriptor;
import static run.endive.wasi.Descriptors.OpenDirectory;
import static run.endive.wasi.Descriptors.OpenFile;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.NonReadableChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.NotLinkException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;
import run.endive.annotations.Buffer;
import run.endive.annotations.HostModule;
import run.endive.annotations.WasmExport;
import run.endive.log.BasicLogger;
import run.endive.log.Logger;
import run.endive.log.SystemLogger;
import run.endive.runtime.ExecutionCompletedException;
import run.endive.runtime.HostFunction;
import run.endive.runtime.Memory;
import run.endive.runtime.WasmRuntimeException;
import run.endive.wasi.Descriptors.Directory;
import run.endive.wasi.Descriptors.InStream;
import run.endive.wasi.Descriptors.OutStream;
import run.endive.wasi.Descriptors.PreopenedDirectory;
import run.endive.wasm.WasmEngineException;

/**
 * <a href="https://github.com/WebAssembly/WASI/blob/v0.2.1/legacy/preview1/docs.md">WASI preview 1</a> implementation
 */
@HostModule("wasi_snapshot_preview1")
public final class WasiPreview1 implements Closeable {
    // Avoid unix:*: owner and group attributes trigger name lookups.
    private static final String FILESTAT_ATTRIBUTES =
            "unix:dev,ino,nlink,size,lastAccessTime,lastModifiedTime,ctime,"
                    + "isSymbolicLink,isDirectory,isRegularFile";
    private static final int MAX_SYMLINKS = 40;

    private final Logger logger;
    private final Random random;
    private final Clock clock;
    private final List<byte[]> arguments;
    private final List<Entry<byte[], byte[]>> environment;
    private final Descriptors descriptors = new Descriptors();
    private final Map<Path, Path> realRoots = new HashMap<>();
    private final boolean throwOnExit0;

    private WasiPreview1(Logger logger, WasiOptions opts) {
        // TODO by default everything should by blocked
        // this works now because streams are null.
        // maybe we want a more explicit way of doing this though
        this.logger = requireNonNull(logger);
        this.random = opts.random();
        this.clock = opts.clock();
        this.arguments =
                opts.arguments().stream().map(value -> value.getBytes(UTF_8)).collect(toList());
        this.environment =
                opts.environment().entrySet().stream()
                        .map(
                                x ->
                                        Map.entry(
                                                x.getKey().getBytes(UTF_8),
                                                x.getValue().getBytes(UTF_8)))
                        .collect(toList());
        this.throwOnExit0 = opts.throwOnExit0();

        descriptors.allocate(new InStream(opts.stdin(), opts.stdinIsTty()));
        descriptors.allocate(new OutStream(opts.stdout(), opts.stdoutIsTty()));
        descriptors.allocate(new OutStream(opts.stderr(), opts.stderrIsTty()));

        for (var directory : preopens(opts)) {
            descriptors.allocate(directory);
            realRoots.computeIfAbsent(directory.root(), WasiPreview1::realPathOrNull);
        }
    }

    private static Path realPathOrNull(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return null;
        }
    }

    // A directory inside another starts from the outermost one, and the names leading to it are
    // checked on every call; one whose path leads through a mapped directory uses its real path.
    private static List<PreopenedDirectory> preopens(WasiOptions opts) {
        List<String> guests = new ArrayList<>(opts.directories().keySet());
        List<Path> roots = new ArrayList<>();
        List<Path> reals = new ArrayList<>();
        for (Path path : opts.directories().values()) {
            roots.add(followLink(path));
            reals.add(realPath(path, new int[] {MAX_SYMLINKS}));
        }
        int[] outer = new int[guests.size()];
        for (int i = 0; i < guests.size(); i++) {
            outer[i] = outermost(reals, i);
            Path root = roots.get(i);
            if (outer[i] < 0
                    && !root.toAbsolutePath().equals(reals.get(i))
                    && passesThrough(root, reals, new int[] {MAX_SYMLINKS})) {
                roots.set(i, reals.get(i));
            }
        }

        List<PreopenedDirectory> preopens = new ArrayList<>();
        for (int i = 0; i < guests.size(); i++) {
            byte[] name = guests.get(i).getBytes(UTF_8);
            boolean readOnly = opts.readOnlyDirectories().contains(guests.get(i));
            if (outer[i] < 0) {
                preopens.add(new PreopenedDirectory(name, roots.get(i), List.of(), readOnly));
            } else {
                Path root = roots.get(outer[i]);
                var names = new ArrayList<>(namesAfter(reals.get(outer[i]), reals.get(i)));
                preopens.add(new PreopenedDirectory(name, root, names, readOnly));
            }
        }
        return preopens;
    }

    // a symlinked preopen is followed once, as opening the directory would
    private static Path followLink(Path path) {
        if (!Files.isSymbolicLink(path)) {
            return path;
        }
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path;
        }
    }

    // a missing directory is placed where its links lead
    private static Path realPath(Path path, int[] links) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            // missing, or a link to something missing
        }
        Path absolute = path.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent == null) {
            return absolute;
        }
        Path directory = realPath(parent, links);
        Path next = directory.resolve(absolute.getFileName()).normalize();
        if (Files.isSymbolicLink(next) && links[0]-- > 0) {
            try {
                return realPath(directory.resolve(Files.readSymbolicLink(next)), links);
            } catch (IOException e) {
                return next;
            }
        }
        return next;
    }

    // the index of the outermost other directory containing the one at index, or -1
    private static int outermost(List<Path> reals, int index) {
        Path real = reals.get(index);
        int outer = -1;
        for (int i = 0; i < reals.size(); i++) {
            Path other = reals.get(i);
            if (other.getFileSystem().equals(real.getFileSystem())
                    && real.startsWith(other)
                    && !real.equals(other)
                    && (outer < 0 || other.getNameCount() < reals.get(outer).getNameCount())) {
                outer = i;
            }
        }
        return outer;
    }

    // whether resolving the path looks a name up in one of the directories or below them
    private static boolean passesThrough(Path path, List<Path> directories, int[] links) {
        Path absolute = path.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent == null) {
            return false;
        }
        if (passesThrough(parent, directories, links)) {
            return true;
        }
        Path directory = realPath(parent, links);
        for (Path other : directories) {
            if (other.getFileSystem().equals(directory.getFileSystem())
                    && directory.startsWith(other)) {
                return true;
            }
        }
        Path next = directory.resolve(absolute.getFileName());
        if (!Files.isSymbolicLink(next)) {
            return false;
        }
        if (links[0]-- <= 0) {
            return true;
        }
        try {
            return passesThrough(
                    directory.resolve(Files.readSymbolicLink(next)), directories, links);
        } catch (IOException e) {
            return true;
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private Logger logger;
        private WasiOptions opts;

        private Builder() {}

        public Builder withLogger(Logger logger) {
            this.logger = logger;
            return this;
        }

        public Builder withOptions(WasiOptions opts) {
            this.opts = opts;
            return this;
        }

        private static boolean isAndroid() {
            try {
                Class.forName("android.os.Build");
                return true;
            } catch (ClassNotFoundException e) {
                // Fallback: check known system property
                String runtime = System.getProperty("java.runtime.name");
                return runtime != null && runtime.toLowerCase(Locale.ROOT).contains("android");
            }
        }

        public WasiPreview1 build() {
            if (logger == null && isAndroid()) {
                logger = new BasicLogger();
            } else if (logger == null) {
                logger = new SystemLogger();
            }
            if (opts == null) {
                opts = WasiOptions.builder().build();
            }
            return new WasiPreview1(logger, opts);
        }
    }

    @Override
    public void close() {
        descriptors.closeAll();
    }

    @WasmExport
    public int adapterCloseBadfd(int fd) {
        logger.tracef("adapter_close_badfd: [%s]", fd);
        throw new WasmRuntimeException("We don't yet support this WASI call: adapter_close_badfd");
    }

    @WasmExport
    public int adapterOpenBadfd(int fd) {
        logger.tracef("adapter_open_badfd: [%s]", fd);
        throw new WasmRuntimeException("We don't yet support this WASI call: adapter_open_badfd");
    }

    @WasmExport
    public int argsGet(Memory memory, int argv, int argvBuf) {
        logger.tracef("args_get: [%s, %s]", argv, argvBuf);
        for (byte[] argument : arguments) {
            memory.writeI32(argv, argvBuf);
            argv += 4;
            memory.write(argvBuf, argument);
            argvBuf += argument.length;
            memory.writeByte(argvBuf, (byte) 0);
            argvBuf++;
        }
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int argsSizesGet(Memory memory, int argc, int argvBufSize) {
        logger.tracef("args_sizes_get: [%s, %s]", argc, argvBufSize);
        int bufSize = arguments.stream().mapToInt(x -> x.length + 1).sum();
        memory.writeI32(argc, arguments.size());
        memory.writeI32(argvBufSize, bufSize);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int clockResGet(Memory memory, int clockId, int resultPtr) {
        logger.tracef("clock_res_get: [%s, %s]", clockId, resultPtr);
        switch (clockId) {
            case WasiClockId.REALTIME:
            case WasiClockId.MONOTONIC:
                memory.writeLong(resultPtr, 1L);
                return wasiResult(WasiErrno.ESUCCESS);
            case WasiClockId.PROCESS_CPUTIME_ID:
            case WasiClockId.THREAD_CPUTIME_ID:
                return wasiResult(WasiErrno.ENOTSUP);
            default:
                return wasiResult(WasiErrno.EINVAL);
        }
    }

    @WasmExport
    public int clockTimeGet(Memory memory, int clockId, long precision, int resultPtr) {
        logger.tracef("clock_time_get: [%s, %s, %s]", clockId, precision, resultPtr);
        switch (clockId) {
            case WasiClockId.REALTIME:
            case WasiClockId.MONOTONIC:
                memory.writeLong(resultPtr, clockTime(clockId));
                return wasiResult(WasiErrno.ESUCCESS);
            case WasiClockId.PROCESS_CPUTIME_ID:
            case WasiClockId.THREAD_CPUTIME_ID:
                return wasiResult(WasiErrno.ENOTSUP);
            default:
                return wasiResult(WasiErrno.EINVAL);
        }
    }

    @WasmExport
    public int environGet(Memory memory, int environ, int environBuf) {
        logger.tracef("environ_get: [%s, %s]", environ, environBuf);
        for (Entry<byte[], byte[]> entry : environment) {
            byte[] name = entry.getKey();
            byte[] value = entry.getValue();
            byte[] data = new byte[name.length + value.length + 2];
            System.arraycopy(name, 0, data, 0, name.length);
            data[name.length] = '=';
            System.arraycopy(value, 0, data, name.length + 1, value.length);
            data[data.length - 1] = '\0';

            memory.writeI32(environ, environBuf);
            environ += 4;
            memory.write(environBuf, data);
            environBuf += data.length;
        }
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int environSizesGet(Memory memory, int environCount, int environBufSize) {
        logger.tracef("environ_sizes_get: [%s, %s]", environCount, environBufSize);
        int bufSize =
                environment.stream()
                        .mapToInt(x -> x.getKey().length + x.getValue().length + 2)
                        .sum();
        memory.writeI32(environCount, environment.size());
        memory.writeI32(environBufSize, bufSize);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdAdvise(int fd, long offset, long len, int advice) {
        logger.tracef("fd_advise: [%s, %s, %s, %s]", fd, offset, len, advice);

        if (len < 0 || offset < 0) {
            return wasiResult(WasiErrno.EINVAL);
        }

        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if ((descriptor instanceof InStream) || (descriptor instanceof OutStream)) {
            return wasiResult(WasiErrno.ESPIPE);
        }
        if (descriptor instanceof Directory) {
            return wasiResult(WasiErrno.EISDIR);
        }
        if (!(descriptor instanceof OpenFile)) {
            throw unhandledDescriptor(descriptor);
        }

        // do nothing: advise is optional, and Java does not support it
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdAllocate(int fd, long offset, long len) {
        logger.tracef("fd_allocate: [%s, %s, %s]", fd, offset, len);

        if (len <= 0 || offset < 0) {
            return wasiResult(WasiErrno.EINVAL);
        }

        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if ((descriptor instanceof InStream) || (descriptor instanceof OutStream)) {
            return wasiResult(WasiErrno.EINVAL);
        }
        if (descriptor instanceof Directory) {
            return wasiResult(WasiErrno.EISDIR);
        }
        if (!(descriptor instanceof OpenFile)) {
            throw unhandledDescriptor(descriptor);
        }
        if (((OpenFile) descriptor).readOnly()) {
            return wasiResult(WasiErrno.EPERM);
        }

        var channel = ((OpenFile) descriptor).channel();
        try {
            long size = offset + len;
            if (size > channel.size()) {
                long position = channel.position();
                try {
                    channel.position(size - 1);
                    if (channel.write(ByteBuffer.wrap(new byte[1])) != 1) {
                        return wasiResult(WasiErrno.EIO);
                    }
                } finally {
                    channel.position(position);
                }
            }
        } catch (NonWritableChannelException e) {
            return wasiResult(WasiErrno.ENOTCAPABLE);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdClose(int fd) {
        logger.tracef("fd_close: [%s]", fd);
        Descriptor descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }
        descriptors.free(fd);
        try {
            if (descriptor instanceof Closeable) {
                ((Closeable) descriptor).close();
            }
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdDatasync(int fd) {
        logger.tracef("fd_datasync: [%s]", fd);
        return wasiResult(fileSync(fd, false));
    }

    @WasmExport
    public int fdFdstatGet(Memory memory, int fd, int buf) {
        logger.tracef("fd_fdstat_get: [%s, %s]", fd, buf);
        int flags = 0;
        long rightsBase;
        long rightsInheriting = 0;

        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        WasiFileType fileType;
        if (descriptor instanceof InStream) {
            var inStream = (InStream) descriptor;
            fileType = inStream.isTty() ? WasiFileType.CHARACTER_DEVICE : WasiFileType.UNKNOWN;
            rightsBase = WasiRights.FD_READ;
        } else if (descriptor instanceof OutStream) {
            var outStream = (OutStream) descriptor;
            fileType = outStream.isTty() ? WasiFileType.CHARACTER_DEVICE : WasiFileType.UNKNOWN;
            rightsBase = WasiRights.FD_WRITE;
        } else if (descriptor instanceof Directory) {
            fileType = WasiFileType.DIRECTORY;
            rightsBase = WasiRights.DIRECTORY_RIGHTS_BASE;
            rightsInheriting = rightsBase | WasiRights.FILE_RIGHTS_BASE;
        } else if (descriptor instanceof OpenFile) {
            var file = (OpenFile) descriptor;
            fileType = WasiFileType.REGULAR_FILE;
            rightsBase = file.rights() & WasiRights.FILE_RIGHTS_BASE;
            flags = file.fdFlags();
        } else {
            throw unhandledDescriptor(descriptor);
        }

        memory.write(buf, new byte[8]);
        memory.writeByte(buf, (byte) fileType.value());
        memory.writeShort(buf + 2, (short) flags);
        memory.writeLong(buf + 8, rightsBase);
        memory.writeLong(buf + 16, rightsInheriting);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdFdstatSetFlags(int fd, int flags) {
        logger.tracef("fd_fdstat_set_flags: [%s, %s]", fd, flags);

        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if ((descriptor instanceof InStream) || (descriptor instanceof OutStream)) {
            return wasiResult(WasiErrno.EINVAL);
        }
        if ((descriptor instanceof OpenDirectory) || (descriptor instanceof PreopenedDirectory)) {
            return wasiResult(WasiErrno.ESUCCESS);
        }
        if (!(descriptor instanceof OpenFile)) {
            throw unhandledDescriptor(descriptor);
        }

        var file = (OpenFile) descriptor;
        int changed = flags ^ file.fdFlags();
        if ((changed & ~WasiFdFlags.APPEND) != 0 || (changed != 0 && file.channelAppends())) {
            return wasiResult(WasiErrno.ENOTSUP);
        }
        file.setFdFlags(flags);

        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdFdstatSetRights(int fd, long rightsBase, long rightsInheriting) {
        logger.errorf(
                "fd_fdstat_set_rights operation not supported: [%s, %s, %s]",
                fd, rightsBase, rightsInheriting);
        return wasiResult(WasiErrno.ENOTSUP);
    }

    @WasmExport
    public int fdFilestatGet(Memory memory, int fd, int buf) {
        logger.tracef("fd_filestat_get: [%s, %s]", fd, buf);

        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if ((descriptor instanceof InStream) || (descriptor instanceof OutStream)) {
            Map<String, Object> attributes =
                    Map.of(
                            "dev", 0L,
                            "ino", 0L,
                            "nlink", 1L,
                            "size", 0L,
                            "lastAccessTime", FileTime.from(Instant.EPOCH),
                            "lastModifiedTime", FileTime.from(Instant.EPOCH),
                            "ctime", FileTime.from(Instant.EPOCH));
            writeFileStat(memory, buf, attributes, WasiFileType.CHARACTER_DEVICE);
            return wasiResult(WasiErrno.ESUCCESS);
        }

        var resolved = descriptorPath(descriptor);
        if (resolved.isError()) {
            return resolved.error();
        }

        Map<String, Object> attributes;
        try {
            attributes = readFileStatAttributes(resolved.path(), LinkOption.NOFOLLOW_LINKS);
        } catch (UnsupportedOperationException e) {
            return wasiResult(WasiErrno.ENOTSUP);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }

        writeFileStat(memory, buf, attributes, getFileType(attributes));
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdFilestatSetSize(int fd, long size) {
        logger.tracef("fd_filestat_set_size: [%s, %s]", fd, size);

        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if ((descriptor instanceof InStream) || (descriptor instanceof OutStream)) {
            return wasiResult(WasiErrno.EINVAL);
        }
        if (descriptor instanceof Directory) {
            return wasiResult(WasiErrno.EISDIR);
        }
        if (!(descriptor instanceof OpenFile)) {
            throw unhandledDescriptor(descriptor);
        }
        if (((OpenFile) descriptor).readOnly()) {
            return wasiResult(WasiErrno.EPERM);
        }

        SeekableByteChannel channel = ((OpenFile) descriptor).channel();
        try {
            long position = channel.position();
            try {
                if (size <= channel.size()) {
                    channel.truncate(size);
                } else {
                    channel.position(size - 1);
                    if (channel.write(ByteBuffer.wrap(new byte[1])) != 1) {
                        return wasiResult(WasiErrno.EIO);
                    }
                }
            } finally {
                channel.position(position);
            }
        } catch (NonWritableChannelException e) {
            return wasiResult(WasiErrno.ENOTCAPABLE);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdFilestatSetTimes(int fd, long accessTime, long modifiedTime, int fstFlags) {
        logger.tracef(
                "fd_filestat_set_times: [%s, %s, %s, %s]", fd, accessTime, modifiedTime, fstFlags);

        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if ((descriptor instanceof InStream) || (descriptor instanceof OutStream)) {
            return wasiResult(WasiErrno.EINVAL);
        }
        if (isReadOnly(descriptor)) {
            return wasiResult(WasiErrno.EPERM);
        }

        var resolved = descriptorPath(descriptor);
        if (resolved.isError()) {
            return resolved.error();
        }

        return wasiResult(
                setFileTimes(
                        resolved.path(),
                        modifiedTime,
                        accessTime,
                        fstFlags,
                        LinkOption.NOFOLLOW_LINKS));
    }

    @WasmExport
    public int fdPread(Memory memory, int fd, int iovs, int iovsLen, long offset, int nreadPtr) {
        logger.tracef("fd_pread: [%s, %s, %s, %s, %s]", fd, iovs, iovsLen, offset, nreadPtr);

        if (offset < 0) {
            return wasiResult(WasiErrno.EINVAL);
        }

        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (descriptor instanceof InStream) {
            return wasiResult(WasiErrno.ESPIPE);
        }
        if (descriptor instanceof OutStream) {
            return wasiResult(WasiErrno.EBADF);
        }
        if (descriptor instanceof Directory) {
            return wasiResult(WasiErrno.EISDIR);
        }
        if (!(descriptor instanceof OpenFile)) {
            throw unhandledDescriptor(descriptor);
        }
        var file = (OpenFile) descriptor;

        int totalRead = 0;
        for (var i = 0; i < iovsLen; i++) {
            int base = iovs + (i * 8);
            int iovBase = memory.readInt(base);
            var iovLen = memory.readInt(base + 4);
            if (iovLen < 0) {
                return wasiResult(WasiErrno.EINVAL);
            }
            try {
                byte[] data = new byte[iovLen];
                int read = file.read(data, offset);
                if (read < 0) {
                    break;
                }
                memory.write(iovBase, data, 0, read);
                offset += read;
                totalRead += read;
                if (read < iovLen) {
                    break;
                }
            } catch (NonReadableChannelException e) {
                return wasiResult(WasiErrno.ENOTCAPABLE);
            } catch (IOException e) {
                return wasiResult(WasiErrno.EIO);
            }
        }

        memory.writeI32(nreadPtr, totalRead);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdPrestatDirName(Memory memory, int fd, int path, int pathLen) {
        logger.tracef("fd_prestat_dir_name: [%s, %s, %s]", fd, path, pathLen);
        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (!(descriptor instanceof PreopenedDirectory)) {
            return wasiResult(WasiErrno.EBADF);
        }
        byte[] name = ((PreopenedDirectory) descriptor).name();

        if (pathLen < name.length) {
            return wasiResult(WasiErrno.ENAMETOOLONG);
        }

        memory.write(path, name);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdPrestatGet(Memory memory, int fd, int buf) {
        logger.tracef("fd_prestat_get: [%s, %s]", fd, buf);
        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (!(descriptor instanceof PreopenedDirectory)) {
            return wasiResult(WasiErrno.EBADF);
        }
        int length = ((PreopenedDirectory) descriptor).name().length;

        memory.writeI32(buf, 0); // preopentype::dir
        memory.writeI32(buf + 4, length);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdPwrite(
            Memory memory, int fd, int iovs, int iovsLen, long offset, int nwrittenPtr) {
        logger.tracef("fd_pwrite: [%s, %s, %s, %s, %s]", fd, iovs, iovsLen, offset, nwrittenPtr);

        if (offset < 0) {
            return wasiResult(WasiErrno.EINVAL);
        }

        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (descriptor instanceof InStream) {
            return wasiResult(WasiErrno.EBADF);
        }
        if (descriptor instanceof OutStream) {
            return wasiResult(WasiErrno.ESPIPE);
        }
        if (descriptor instanceof Directory) {
            return wasiResult(WasiErrno.EISDIR);
        }

        if (!(descriptor instanceof OpenFile)) {
            throw unhandledDescriptor(descriptor);
        }
        var file = (OpenFile) descriptor;
        if (file.readOnly()) {
            return wasiResult(WasiErrno.EPERM);
        }

        if (flagSet(file.fdFlags(), WasiFdFlags.APPEND)) {
            return wasiResult(WasiErrno.ENOTSUP);
        }

        var totalWritten = 0;
        for (var i = 0; i < iovsLen; i++) {
            var base = iovs + (i * 8);
            var iovBase = memory.readInt(base);
            var iovLen = memory.readInt(base + 4);
            if (iovLen < 0) {
                return wasiResult(WasiErrno.EINVAL);
            }
            var data = memory.readBytes(iovBase, iovLen);
            try {
                int written = file.write(data, offset);
                offset += written;
                totalWritten += written;
                if (written < iovLen) {
                    break;
                }
            } catch (NonWritableChannelException e) {
                return wasiResult(WasiErrno.ENOTCAPABLE);
            } catch (IOException e) {
                return wasiResult(WasiErrno.EIO);
            }
        }

        memory.writeI32(nwrittenPtr, totalWritten);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdRead(Memory memory, int fd, int iovs, int iovsLen, int nreadPtr) {
        logger.tracef("fd_read: [%s, %s, %s, %s]", fd, iovs, iovsLen, nreadPtr);
        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (descriptor instanceof OutStream) {
            return wasiResult(WasiErrno.EBADF);
        }
        if (descriptor instanceof Directory) {
            return wasiResult(WasiErrno.EISDIR);
        }
        if (!(descriptor instanceof DataReader)) {
            throw unhandledDescriptor(descriptor);
        }
        DataReader reader = (DataReader) descriptor;

        int totalRead = 0;
        for (var i = 0; i < iovsLen; i++) {
            int base = iovs + (i * 8);
            int iovBase = memory.readInt(base);
            var iovLen = memory.readInt(base + 4);
            if (iovLen < 0) {
                return wasiResult(WasiErrno.EINVAL);
            }
            try {
                byte[] data = new byte[iovLen];
                int read = reader.read(data);
                if (read < 0) {
                    break;
                }
                memory.write(iovBase, data, 0, read);
                totalRead += read;
                if (read < iovLen) {
                    break;
                }
            } catch (NonReadableChannelException e) {
                return wasiResult(WasiErrno.ENOTCAPABLE);
            } catch (IOException e) {
                return wasiResult(WasiErrno.EIO);
            }
        }

        memory.writeI32(nreadPtr, totalRead);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdReaddir(
            Memory memory, int dirFd, int buf, int bufLen, long cookie, int bufUsedPtr) {
        logger.tracef("fd_readdir: [%s, %s, %s, %s, %s]", dirFd, buf, bufLen, cookie, bufUsedPtr);
        if (cookie < 0) {
            return wasiResult(WasiErrno.EINVAL);
        }

        var descriptor = descriptors.get(dirFd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (!(descriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        var resolved = descriptorPath(descriptor);
        if (resolved.isError()) {
            return resolved.error();
        }
        Path directory = resolved.path();

        int used = 0;
        try (Stream<Path> stream = Files.list(directory)) {
            Stream<Path> special = Stream.of(directory.resolve("."), directory.resolve(".."));
            Iterator<Path> iterator = Stream.concat(special, stream).skip(cookie).iterator();
            while (iterator.hasNext()) {
                Path entryPath = iterator.next();
                byte[] name = entryPath.getFileName().toString().getBytes(UTF_8);
                cookie++;

                Map<String, Object> attributes;
                try {
                    attributes = readFileStatAttributes(entryPath, LinkOption.NOFOLLOW_LINKS);
                } catch (UnsupportedOperationException e) {
                    return wasiResult(WasiErrno.ENOTSUP);
                } catch (NoSuchFileException e) {
                    continue;
                }

                ByteBuffer entry =
                        ByteBuffer.allocate(24 + name.length).order(ByteOrder.LITTLE_ENDIAN);
                entry.putLong(0, cookie);
                entry.putLong(8, ((Number) attributes.get("ino")).longValue());
                entry.putInt(16, name.length);
                entry.put(20, (byte) getFileType(attributes).value());
                entry.position(24);
                entry.put(name);

                int writeSize = min(entry.capacity(), bufLen - used);
                memory.write(buf + used, entry.array(), 0, writeSize);
                used += writeSize;

                if (used == bufLen) {
                    break;
                }
            }
        } catch (NotDirectoryException e) {
            return wasiResult(WasiErrno.ENOTDIR);
        } catch (NoSuchFileException e) {
            return wasiResult(WasiErrno.ENOENT);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }

        memory.writeI32(bufUsedPtr, used);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdRenumber(int from, int to) {
        logger.tracef("fd_renumber: [%s, %s]", from, to);

        var fromDescriptor = descriptors.get(from);
        if (fromDescriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (from == to) {
            return wasiResult(WasiErrno.ESUCCESS);
        }

        var toDescriptor = descriptors.get(to);
        if (toDescriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        try {
            if (toDescriptor instanceof Closeable) {
                ((Closeable) toDescriptor).close();
            }
        } catch (IOException e) {
            // ignored
        }

        descriptors.free(from);
        descriptors.set(to, fromDescriptor);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdSeek(Memory memory, int fd, long offset, int whence, int newOffsetPtr) {
        logger.tracef("fd_seek: [%s, %s, %s, %s]", fd, offset, whence, newOffsetPtr);
        if (whence < 0 || whence > 2) {
            return wasiResult(WasiErrno.EINVAL);
        }

        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if ((descriptor instanceof InStream) || (descriptor instanceof OutStream)) {
            return wasiResult(WasiErrno.ESPIPE);
        }
        if (descriptor instanceof Directory) {
            return wasiResult(WasiErrno.EISDIR);
        }
        if (!(descriptor instanceof OpenFile)) {
            throw unhandledDescriptor(descriptor);
        }
        SeekableByteChannel channel = ((OpenFile) descriptor).channel();

        long newOffset;
        try {
            switch (whence) {
                case WasiWhence.SET:
                    channel.position(offset);
                    break;
                case WasiWhence.CUR:
                    channel.position(channel.position() + offset);
                    break;
                case WasiWhence.END:
                    channel.position(channel.size() + offset);
                    break;
            }
            newOffset = channel.position();
        } catch (IllegalArgumentException e) {
            return wasiResult(WasiErrno.EINVAL);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }

        memory.writeLong(newOffsetPtr, newOffset);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdSync(int fd) {
        logger.tracef("fd_sync: [%s]", fd);
        return wasiResult(fileSync(fd, true));
    }

    @WasmExport
    public int fdTell(Memory memory, int fd, int offsetPtr) {
        logger.tracef("fd_tell: [%s, %s]", fd, offsetPtr);
        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if ((descriptor instanceof InStream) || (descriptor instanceof OutStream)) {
            return wasiResult(WasiErrno.ESPIPE);
        }
        if (descriptor instanceof Directory) {
            return wasiResult(WasiErrno.EISDIR);
        }
        if (!(descriptor instanceof OpenFile)) {
            throw unhandledDescriptor(descriptor);
        }
        SeekableByteChannel channel = ((OpenFile) descriptor).channel();

        long offset;
        try {
            offset = channel.position();
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }

        memory.writeLong(offsetPtr, offset);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int fdWrite(Memory memory, int fd, int iovs, int iovsLen, int nwrittenPtr) {
        logger.tracef("fd_write: [%s, %s, %s, %s]", fd, iovs, iovsLen, nwrittenPtr);
        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (descriptor instanceof InStream) {
            return wasiResult(WasiErrno.EBADF);
        }
        if (descriptor instanceof Directory) {
            return wasiResult(WasiErrno.EISDIR);
        }
        if (descriptor instanceof OpenFile && ((OpenFile) descriptor).readOnly()) {
            return wasiResult(WasiErrno.EPERM);
        }
        if (!(descriptor instanceof DataWriter)) {
            throw unhandledDescriptor(descriptor);
        }
        DataWriter writer = (DataWriter) descriptor;

        var totalWritten = 0;
        for (var i = 0; i < iovsLen; i++) {
            var base = iovs + (i * 8);
            var iovBase = memory.readInt(base);
            var iovLen = memory.readInt(base + 4);
            if (iovLen < 0) {
                return wasiResult(WasiErrno.EINVAL);
            }
            var data = memory.readBytes(iovBase, iovLen);
            try {
                int written = writer.write(data);
                totalWritten += written;
                if (written < iovLen) {
                    break;
                }
            } catch (NonWritableChannelException e) {
                return wasiResult(WasiErrno.ENOTCAPABLE);
            } catch (IOException e) {
                return wasiResult(WasiErrno.EIO);
            }
        }

        memory.writeI32(nwrittenPtr, totalWritten);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int pathCreateDirectory(int dirFd, @Buffer String rawPath) {
        logger.tracef("path_create_directory: [%s, \"%s\"]", dirFd, rawPath);
        var descriptor = descriptors.get(dirFd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (!(descriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        Directory directory = (Directory) descriptor;

        if (rawPath.isEmpty()) {
            return wasiResult(WasiErrno.ENOENT);
        }
        if (directory.readOnly()) {
            return wasiResult(WasiErrno.EPERM);
        }
        var resolved = resolvePath(directory, rawPath, false);
        if (resolved.isError()) {
            return resolved.error();
        }
        Path path = resolved.path();

        try {
            Files.createDirectory(path);
        } catch (FileAlreadyExistsException e) {
            return wasiResult(WasiErrno.EEXIST);
        } catch (NoSuchFileException e) {
            return wasiResult(WasiErrno.ENOENT);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int pathFilestatGet(
            Memory memory, int dirFd, int lookupFlags, @Buffer String rawPath, int buf) {
        logger.tracef("path_filestat_get: [%s, %s, \"%s\", %s]", dirFd, lookupFlags, rawPath, buf);
        var descriptor = descriptors.get(dirFd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (!(descriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        Directory directory = (Directory) descriptor;

        if (rawPath.isEmpty()) {
            return wasiResult(WasiErrno.ENOENT);
        }
        var resolved =
                resolvePath(
                        directory, rawPath, flagSet(lookupFlags, WasiLookupFlags.SYMLINK_FOLLOW));
        if (resolved.isError()) {
            return resolved.error();
        }
        Path path = resolved.path();

        LinkOption[] linkOptions = toLinkOptions(lookupFlags);

        Map<String, Object> attributes;
        try {
            attributes = readFileStatAttributes(path, linkOptions);
        } catch (UnsupportedOperationException e) {
            return wasiResult(WasiErrno.ENOTSUP);
        } catch (NoSuchFileException e) {
            return wasiResult(WasiErrno.ENOENT);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }

        writeFileStat(memory, buf, attributes, getFileType(attributes));

        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int pathFilestatSetTimes(
            int fd,
            int lookupFlags,
            @Buffer String rawPath,
            long accessTime,
            long modifiedTime,
            int fstFlags) {
        logger.tracef(
                "path_filestat_set_times: [%s, %s, \"%s\", %s, %s, %s]",
                fd, lookupFlags, rawPath, accessTime, modifiedTime, fstFlags);

        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (!(descriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        Directory directory = (Directory) descriptor;

        if (rawPath.isEmpty()) {
            return wasiResult(WasiErrno.ENOENT);
        }
        if (directory.readOnly()) {
            return wasiResult(WasiErrno.EPERM);
        }
        var resolved =
                resolvePath(
                        directory, rawPath, flagSet(lookupFlags, WasiLookupFlags.SYMLINK_FOLLOW));
        if (resolved.isError()) {
            return resolved.error();
        }
        Path path = resolved.path();

        return wasiResult(
                setFileTimes(path, modifiedTime, accessTime, fstFlags, toLinkOptions(lookupFlags)));
    }

    @WasmExport
    public int pathLink(
            int oldFd,
            int oldFlags,
            @Buffer String rawOldPath,
            int newFd,
            @Buffer String rawNewPath) {
        logger.tracef(
                "path_link: [%s, %s, \"%s\", %s, \"%s\"]",
                oldFd, oldFlags, rawOldPath, newFd, rawNewPath);
        var oldDescriptor = descriptors.get(oldFd);
        if (oldDescriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }
        if (!(oldDescriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        Directory oldDirectory = (Directory) oldDescriptor;

        var newDescriptor = descriptors.get(newFd);
        if (newDescriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }
        if (!(newDescriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        Directory newDirectory = (Directory) newDescriptor;

        if (rawOldPath.isEmpty() || rawNewPath.isEmpty()) {
            return wasiResult(WasiErrno.ENOENT);
        }
        if (oldDirectory.readOnly() || newDirectory.readOnly()) {
            return wasiResult(WasiErrno.EPERM);
        }
        var oldResolved =
                resolvePath(
                        oldDirectory,
                        rawOldPath,
                        flagSet(oldFlags, WasiLookupFlags.SYMLINK_FOLLOW));
        if (oldResolved.isError()) {
            return oldResolved.error();
        }
        Path oldPath = oldResolved.path();

        if (rawNewPath.endsWith("/")) {
            return wasiResult(WasiErrno.ENOENT);
        }
        var newResolved = resolvePath(newDirectory, rawNewPath, false);
        if (newResolved.isError()) {
            return newResolved.error();
        }
        Path newPath = newResolved.path();
        if (Files.exists(newPath, LinkOption.NOFOLLOW_LINKS)) {
            return wasiResult(WasiErrno.EEXIST);
        }
        if (Files.isDirectory(oldPath, LinkOption.NOFOLLOW_LINKS)) {
            return wasiResult(WasiErrno.EACCES);
        }

        // some providers (ZeroFs, macOS) link the target of a symlink
        if (Files.isSymbolicLink(oldPath)
                && resolvePath(oldDirectory, rawOldPath, true).error() == WasiErrno.EPERM.value()) {
            return wasiResult(WasiErrno.EPERM);
        }

        try {
            Files.createLink(newPath, oldPath);
        } catch (UnsupportedOperationException | AtomicMoveNotSupportedException e) {
            return wasiResult(WasiErrno.ENOTSUP);
        } catch (NoSuchFileException e) {
            return wasiResult(WasiErrno.ENOENT);
        } catch (DirectoryNotEmptyException e) {
            return wasiResult(WasiErrno.ENOTEMPTY);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int pathOpen(
            Memory memory,
            int dirFd,
            int lookupFlags,
            @Buffer String rawPath,
            int openFlags,
            long rightsBase,
            long rightsInheriting,
            int fdFlags,
            int fdPtr) {
        logger.tracef(
                "path_open: [%s, %s, \"%s\", %s, %s, %s, %s, %s]",
                dirFd,
                lookupFlags,
                rawPath,
                openFlags,
                rightsBase,
                rightsInheriting,
                fdFlags,
                fdPtr);
        var descriptor = descriptors.get(dirFd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (!(descriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        Directory directory = (Directory) descriptor;

        if (rawPath.endsWith("\0")) {
            return wasiResult(WasiErrno.EINVAL);
        }
        if (rawPath.isEmpty()) {
            return wasiResult(WasiErrno.ENOENT);
        }
        // other write rights pass, since libraries ask for them on plain reads
        if (directory.readOnly()
                && (flagSet(rightsBase, WasiRights.FD_WRITE)
                        || flagSet(openFlags, WasiOpenFlags.CREAT)
                        || flagSet(openFlags, WasiOpenFlags.TRUNC)
                        || flagSet(fdFlags, WasiFdFlags.APPEND))) {
            return wasiResult(WasiErrno.EPERM);
        }

        var resolved =
                resolvePath(
                        directory, rawPath, flagSet(lookupFlags, WasiLookupFlags.SYMLINK_FOLLOW));
        if (resolved.isError()) {
            return resolved.error();
        }
        Path path = resolved.path();

        if (flagSet(openFlags, WasiOpenFlags.DIRECTORY)
                && !flagSet(lookupFlags, WasiLookupFlags.SYMLINK_FOLLOW)
                && Files.isSymbolicLink(path)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }

        if (!flagSet(lookupFlags, WasiLookupFlags.SYMLINK_FOLLOW) && Files.isSymbolicLink(path)) {
            return wasiResult(WasiErrno.ELOOP);
        }

        if (Files.isDirectory(path)) {
            if (flagSet(rightsBase, WasiRights.FD_WRITE)) {
                return wasiResult(WasiErrno.EISDIR);
            }
            int fd =
                    descriptors.allocate(
                            new OpenDirectory(
                                    directory.root(), resolved.names(), directory.readOnly()));
            memory.writeI32(fdPtr, fd);
            return wasiResult(WasiErrno.ESUCCESS);
        }

        if (rawPath.endsWith("/")) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        if (flagSet(openFlags, WasiOpenFlags.DIRECTORY) && Files.exists(path)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }

        Set<OpenOption> openOptions = new HashSet<>(List.of());

        boolean append = flagSet(fdFlags, WasiFdFlags.APPEND);
        boolean truncate = flagSet(openFlags, WasiOpenFlags.TRUNC);
        boolean read = flagSet(rightsBase, WasiRights.FD_READ);
        // FileChannel cannot combine APPEND with READ or TRUNCATE_EXISTING
        boolean channelAppends = append && !read;

        if (read) {
            openOptions.add(StandardOpenOption.READ);
        }
        if (flagSet(rightsBase, WasiRights.FD_WRITE)) {
            openOptions.add(StandardOpenOption.WRITE);
        }

        if (flagSet(openFlags, WasiOpenFlags.CREAT)) {
            if (flagSet(openFlags, WasiOpenFlags.EXCL)) {
                openOptions.add(StandardOpenOption.CREATE_NEW);
            } else {
                openOptions.add(StandardOpenOption.CREATE);
            }
            openOptions.add(StandardOpenOption.WRITE);
        }
        if (truncate && !channelAppends) {
            openOptions.add(StandardOpenOption.TRUNCATE_EXISTING);
        }
        if (channelAppends) {
            openOptions.add(StandardOpenOption.APPEND);
        }
        if (flagSet(fdFlags, WasiFdFlags.SYNC)) {
            openOptions.add(StandardOpenOption.SYNC);
        }
        if (flagSet(fdFlags, WasiFdFlags.DSYNC)) {
            openOptions.add(StandardOpenOption.DSYNC);
        }
        // ignore WasiFdFlags.RSYNC and WasiFdFlags.NONBLOCK

        int fd;
        try {
            FileChannel channel = FileChannel.open(path, openOptions);
            if (truncate && channelAppends) {
                try {
                    channel.truncate(0);
                } catch (IOException e) {
                    channel.close();
                    throw e;
                }
            }
            fd =
                    descriptors.allocate(
                            new OpenFile(
                                    directory.root(),
                                    resolved.names(),
                                    channel,
                                    channelAppends,
                                    fdFlags,
                                    rightsBase,
                                    directory.readOnly()));
        } catch (FileAlreadyExistsException e) {
            return wasiResult(WasiErrno.EEXIST);
        } catch (NoSuchFileException e) {
            return wasiResult(WasiErrno.ENOENT);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }

        memory.writeI32(fdPtr, fd);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int pathReadlink(
            Memory memory, int dirFd, @Buffer String rawPath, int buf, int bufLen, int bufUsedPtr) {
        logger.tracef(
                "path_readlink: [%s, \"%s\", %s, %s, %s]", dirFd, rawPath, buf, bufLen, bufUsedPtr);

        var descriptor = descriptors.get(dirFd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (!(descriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        Directory directory = (Directory) descriptor;

        if (rawPath.isEmpty()) {
            return wasiResult(WasiErrno.ENOENT);
        }
        var resolved = resolvePath(directory, rawPath, false);
        if (resolved.isError()) {
            return resolved.error();
        }
        Path path = resolved.path();

        Path link;
        try {
            link = Files.readSymbolicLink(path);
        } catch (UnsupportedOperationException e) {
            return wasiResult(WasiErrno.ENOTSUP);
        } catch (NotLinkException e) {
            return wasiResult(WasiErrno.EINVAL);
        } catch (NoSuchFileException e) {
            return wasiResult(WasiErrno.ENOENT);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }

        String separator = link.getFileSystem().getSeparator();
        byte[] name = link.toString().replace(separator, "/").getBytes(UTF_8);
        int used = min(name.length, bufLen);
        memory.write(buf, name, 0, used);
        memory.writeI32(bufUsedPtr, used);

        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int pathRemoveDirectory(int dirFd, @Buffer String rawPath) {
        logger.tracef("path_remove_directory: [%s, \"%s\"]", dirFd, rawPath);
        var descriptor = descriptors.get(dirFd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (!(descriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        Directory directory = (Directory) descriptor;

        if (rawPath.isEmpty()) {
            return wasiResult(WasiErrno.ENOENT);
        }
        if (directory.readOnly()) {
            return wasiResult(WasiErrno.EPERM);
        }
        var resolved = resolvePath(directory, rawPath, false);
        if (resolved.isError()) {
            return resolved.error();
        }
        Path path = resolved.path();
        if (resolved.names().size() == directory.names().size()) {
            return wasiResult(WasiErrno.EINVAL);
        }

        try {
            var attributes =
                    Files.readAttributes(
                            path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory()) {
                return wasiResult(WasiErrno.ENOTDIR);
            }
            Files.delete(path);
        } catch (NoSuchFileException e) {
            return wasiResult(WasiErrno.ENOENT);
        } catch (DirectoryNotEmptyException e) {
            return wasiResult(WasiErrno.ENOTEMPTY);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int pathRename(
            int oldFd, @Buffer String oldRawPath, int newFd, @Buffer String newRawPath) {
        logger.tracef(
                "path_rename: [%s, \"%s\", %s, \"%s\"]", oldFd, oldRawPath, newFd, newRawPath);
        var oldDescriptor = descriptors.get(oldFd);
        if (oldDescriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }
        if (!(oldDescriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        Directory oldDirectory = (Directory) oldDescriptor;

        var newDescriptor = descriptors.get(newFd);
        if (newDescriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }
        if (!(newDescriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        Directory newDirectory = (Directory) newDescriptor;

        if (oldRawPath.isEmpty() || newRawPath.isEmpty()) {
            return wasiResult(WasiErrno.ENOENT);
        }
        if (oldDirectory.readOnly() || newDirectory.readOnly()) {
            return wasiResult(WasiErrno.EPERM);
        }
        var oldResolved = resolvePath(oldDirectory, oldRawPath, false);
        if (oldResolved.isError()) {
            return oldResolved.error();
        }
        var newResolved = resolvePath(newDirectory, newRawPath, false);
        if (newResolved.isError()) {
            return newResolved.error();
        }
        if (oldResolved.names().size() == oldDirectory.names().size()
                || newResolved.names().size() == newDirectory.names().size()) {
            return wasiResult(WasiErrno.EBUSY);
        }
        Path oldPath = oldResolved.path();
        Path newPath = newResolved.path();

        if (Files.isDirectory(oldPath, LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(newPath, LinkOption.NOFOLLOW_LINKS)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        if (Files.isRegularFile(oldPath, LinkOption.NOFOLLOW_LINKS)
                && Files.isDirectory(newPath, LinkOption.NOFOLLOW_LINKS)) {
            return wasiResult(WasiErrno.EISDIR);
        }

        try {
            Files.move(
                    oldPath,
                    newPath,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            return wasiResult(WasiErrno.EXDEV);
        } catch (UnsupportedOperationException e) {
            return wasiResult(WasiErrno.ENOTSUP);
        } catch (NoSuchFileException e) {
            return wasiResult(WasiErrno.ENOENT);
        } catch (DirectoryNotEmptyException e) {
            return wasiResult(WasiErrno.ENOTEMPTY);
        } catch (IOException e) {
            // the default provider reports a non-empty target as a generic exception
            return wasiResult(isNonEmptyDirectory(newPath) ? WasiErrno.ENOTEMPTY : WasiErrno.EIO);
        }
        return wasiResult(WasiErrno.ESUCCESS);
    }

    private static boolean isNonEmptyDirectory(Path path) {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (Stream<Path> entries = Files.list(path)) {
            return entries.findAny().isPresent();
        } catch (IOException e) {
            return false;
        }
    }

    @WasmExport
    public int pathSymlink(@Buffer String oldRawPath, int dirFd, @Buffer String newRawPath) {
        logger.tracef("path_symlink: [\"%s\", %s, \"%s\"]", oldRawPath, dirFd, newRawPath);
        var descriptor = descriptors.get(dirFd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }
        if (!(descriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        Directory directory = (Directory) descriptor;

        if (oldRawPath.isEmpty() || newRawPath.isEmpty()) {
            return wasiResult(WasiErrno.ENOENT);
        }
        if (directory.readOnly()) {
            return wasiResult(WasiErrno.EPERM);
        }
        if (oldRawPath.indexOf('\uFFFD') >= 0) {
            return wasiResult(WasiErrno.EILSEQ);
        }
        Path target = relativePath(directory.root(), oldRawPath);
        if (target == null) {
            return wasiResult(WasiErrno.EPERM);
        }

        var newResolved = resolvePath(directory, newRawPath, false);
        if (newResolved.isError()) {
            return newResolved.error();
        }
        Path newPath = newResolved.path();

        if (Files.exists(newPath, LinkOption.NOFOLLOW_LINKS)) {
            return wasiResult(WasiErrno.EEXIST);
        }
        if (newRawPath.endsWith("/")) {
            return wasiResult(WasiErrno.ENOENT);
        }

        try {
            Files.createSymbolicLink(newPath, target);
        } catch (UnsupportedOperationException | AtomicMoveNotSupportedException e) {
            return wasiResult(WasiErrno.ENOTSUP);
        } catch (NoSuchFileException e) {
            return wasiResult(WasiErrno.ENOENT);
        } catch (DirectoryNotEmptyException e) {
            return wasiResult(WasiErrno.ENOTEMPTY);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int pathUnlinkFile(int dirFd, @Buffer String rawPath) {
        logger.tracef("path_unlink_file: [%s, \"%s\"]", dirFd, rawPath);
        var descriptor = descriptors.get(dirFd);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }

        if (!(descriptor instanceof Directory)) {
            return wasiResult(WasiErrno.ENOTDIR);
        }
        Directory directory = (Directory) descriptor;

        if (rawPath.isEmpty()) {
            return wasiResult(WasiErrno.ENOENT);
        }
        if (directory.readOnly()) {
            return wasiResult(WasiErrno.EPERM);
        }
        var resolved = resolvePath(directory, rawPath, false);
        if (resolved.isError()) {
            return resolved.error();
        }
        Path path = resolved.path();

        try {
            var attributes =
                    Files.readAttributes(
                            path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isDirectory()) {
                return wasiResult(WasiErrno.EISDIR);
            }
            if (rawPath.endsWith("/")) {
                return wasiResult(WasiErrno.ENOTDIR);
            }
            Files.delete(path);
        } catch (NoSuchFileException e) {
            return wasiResult(WasiErrno.ENOENT);
        } catch (IOException e) {
            return wasiResult(WasiErrno.EIO);
        }
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int pollOneoff(
            Memory memory, int inPtr, int outPtr, int nsubscriptions, int neventsPtr) {
        logger.tracef("poll_oneoff: [%s, %s, %s, %s]", inPtr, outPtr, nsubscriptions, neventsPtr);
        if (nsubscriptions <= 0) {
            return wasiResult(WasiErrno.EINVAL);
        }

        int nevents = 0;
        List<Entry<Long, Long>> clockSubs = new ArrayList<>();
        List<Entry<InStream, Long>> readSubs = new ArrayList<>();

        // collect clock and read subscriptions
        for (int i = 0; i < nsubscriptions; i++) {
            long userData = memory.readLong(inPtr);
            byte eventType = memory.read(inPtr + 8);
            inPtr += 16;
            switch (eventType) {
                case WasiEventType.CLOCK:
                    int clockId = memory.readInt(inPtr);
                    long timeout = memory.readLong(inPtr + 8);
                    short flags = memory.readShort(inPtr + 24);
                    if (clockId != WasiClockId.REALTIME && clockId != WasiClockId.MONOTONIC) {
                        return wasiResult(WasiErrno.EINVAL);
                    }
                    if (flagSet(flags, WasiSubClockFlags.SUBSCRIPTION_CLOCK_ABSTIME)) {
                        timeout -= clockTime(clockId);
                    }
                    clockSubs.add(Map.entry(timeout, userData));
                    break;
                case WasiEventType.FD_READ:
                case WasiEventType.FD_WRITE:
                    int fd = memory.readInt(inPtr);
                    if (fd < 0) {
                        return wasiResult(WasiErrno.EBADF);
                    }
                    var descriptor = descriptors.get(fd);
                    if (descriptor instanceof InStream && eventType == WasiEventType.FD_READ) {
                        readSubs.add(Map.entry((InStream) descriptor, userData));
                    } else if (descriptor instanceof OutStream
                            && eventType == WasiEventType.FD_WRITE) {
                        // assume output streams are always writable
                        writeEvent(memory, outPtr, userData, eventType, WasiErrno.ESUCCESS);
                        outPtr += 32;
                        nevents++;
                    } else {
                        WasiErrno errno;
                        if (descriptor == null) {
                            errno = WasiErrno.EBADF;
                        } else if (descriptor instanceof OpenFile) {
                            // per specification: this event always triggers for regular files
                            errno = WasiErrno.ESUCCESS;
                        } else {
                            errno = WasiErrno.ENOTSUP;
                        }
                        writeEvent(memory, outPtr, userData, eventType, errno);
                        outPtr += 32;
                        nevents++;
                    }
                    break;
                default:
                    return wasiResult(WasiErrno.EINVAL);
            }
            inPtr += 32;
        }

        // sleep until the earliest clock sub, or forever if we only have read subs
        long minTimeout = clockSubs.stream().mapToLong(Entry::getKey).min().orElse(Long.MAX_VALUE);

        // loop until at least one event is triggered
        long start = System.nanoTime();
        do {
            // process available read events
            for (var entry : readSubs) {
                InStream stream = entry.getKey();
                long userData = entry.getValue();
                try {
                    int available = stream.available();
                    if (available <= 0) {
                        continue;
                    }
                    writeEvent(memory, outPtr, userData, WasiEventType.FD_READ, WasiErrno.ESUCCESS);
                    memory.writeLong(outPtr + 16, available);
                    outPtr += 32;
                    nevents++;
                } catch (IOException e) {
                    writeEvent(memory, outPtr, userData, WasiEventType.FD_READ, WasiErrno.EIO);
                    outPtr += 32;
                    nevents++;
                }
            }

            // sleep if no events have triggered
            long elapsed = System.nanoTime() - start;
            if (nevents == 0) {
                long duration = max(minTimeout, 0) - elapsed;
                // poll if we have read subs, rather than waiting for the full clock timeout
                if (!readSubs.isEmpty()) {
                    duration = min(duration, MILLISECONDS.toNanos(100));
                }
                try {
                    NANOSECONDS.sleep(duration);
                } catch (InterruptedException e) {
                    throw new WasmEngineException("Thread interrupted", e);
                }
            }

            // process available clock events
            for (var entry : clockSubs) {
                long timeout = entry.getKey();
                long userData = entry.getValue();
                if (timeout <= elapsed) {
                    writeEvent(memory, outPtr, userData, WasiEventType.CLOCK, WasiErrno.ESUCCESS);
                    outPtr += 32;
                    nevents++;
                }
            }
        } while (nevents == 0);

        memory.writeI32(neventsPtr, nevents);
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public void procExit(int code) {
        logger.tracef("proc_exit: [%s]", code);
        if (code == 0 && !throwOnExit0) {
            throw new ExecutionCompletedException("proc_exit: 0");
        }
        throw new WasiExitException(code);
    }

    @WasmExport
    public int procRaise(int sig) {
        logger.tracef("proc_raise: [%s]", sig);
        throw new WasmRuntimeException("We don't yet support this WASI call: proc_raise");
    }

    @WasmExport
    public int randomGet(Memory memory, int buf, int bufLen) {
        logger.tracef("random_get: [%s, %s]", buf, bufLen);
        if (bufLen < 0) {
            return wasiResult(WasiErrno.EINVAL);
        }

        byte[] data = new byte[min(bufLen, 4096)];
        int written = 0;
        while (written < bufLen) {
            if (Thread.currentThread().isInterrupted()) {
                throw new WasmEngineException("Thread interrupted");
            }
            int size = min(data.length, bufLen - written);
            if (size < data.length) {
                data = new byte[size];
            }
            random.nextBytes(data);
            memory.write(buf + written, data, 0, size);
            written += size;
        }
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int schedYield() {
        logger.trace("sched_yield");
        // do nothing here
        return wasiResult(WasiErrno.ESUCCESS);
    }

    @WasmExport
    public int sockAccept(int sock, int fdFlags, int roFdPtr) {
        logger.tracef("sock_accept: [%s, %s, %s]", sock, fdFlags, roFdPtr);
        throw new WasmRuntimeException("We don't yet support this WASI call: sock_accept");
    }

    @WasmExport
    public int sockRecv(
            int sock, int riDataPtr, int riDataLen, int riFlags, int roDataLenPtr, int roFlagsPtr) {
        logger.tracef(
                "sock_recv: [%s, %s, %s, %s, %s, %s]",
                sock, riDataPtr, riDataLen, riFlags, roDataLenPtr, roFlagsPtr);
        throw new WasmRuntimeException("We don't yet support this WASI call: sock_recv");
    }

    @WasmExport
    public int sockSend(int sock, int siDataPtr, int siDataLen, int siFlags, int retDataLenPtr) {
        logger.tracef(
                "sock_send: [%s, %s, %s, %s, %s]",
                sock, siDataPtr, siDataLen, siFlags, retDataLenPtr);
        throw new WasmRuntimeException("We don't yet support this WASI call: sock_send");
    }

    @WasmExport
    public int sockShutdown(int sock, int how) {
        logger.tracef("sock_shutdown: [%s, %s]", sock, how);
        Descriptor descriptor = descriptors.get(sock);
        if (descriptor == null) {
            return wasiResult(WasiErrno.EBADF);
        }
        // sockets are not supported, so this cannot be a socket
        return wasiResult(WasiErrno.ENOTSOCK);
    }

    public HostFunction[] toHostFunctions() {
        return WasiPreview1_ModuleFactory.toHostFunctions(this);
    }

    private int wasiResult(WasiErrno errno) {
        if (errno != WasiErrno.ESUCCESS) {
            logger.tracef("result = %s", errno.name());
        }
        return errno.value();
    }

    private static void writeEvent(
            Memory memory, int index, long userData, byte eventType, WasiErrno errno) {
        memory.fill((byte) 0, index, index + 32);
        memory.writeLong(index, userData);
        memory.writeShort(index + 8, (short) errno.value());
        memory.writeByte(index + 10, eventType);
    }

    private long clockTime(int clockId) {
        switch (clockId) {
            case WasiClockId.REALTIME:
                Instant now = clock.instant();
                return SECONDS.toNanos(now.getEpochSecond()) + now.getNano();
            case WasiClockId.MONOTONIC:
                return System.nanoTime();
            default:
                throw new IllegalArgumentException("Invalid clockId: " + clockId);
        }
    }

    private WasiErrno setFileTimes(
            Path path, long modifiedTime, long accessTime, int flags, LinkOption... options) {
        boolean modifiedSet = flagSet(flags, WasiFstFlags.MTIM);
        boolean modifiedNow = flagSet(flags, WasiFstFlags.MTIM_NOW);
        boolean accessSet = flagSet(flags, WasiFstFlags.ATIM);
        boolean accessNow = flagSet(flags, WasiFstFlags.ATIM_NOW);

        if ((modifiedSet && modifiedNow) || (accessSet && accessNow)) {
            return WasiErrno.EINVAL;
        }

        FileTime lastModifiedTime = toFileTime(modifiedTime, modifiedSet, modifiedNow);
        FileTime lastAccessTime = toFileTime(accessTime, accessSet, accessNow);

        try {
            Files.getFileAttributeView(path, BasicFileAttributeView.class, options)
                    .setTimes(lastModifiedTime, lastAccessTime, null);
        } catch (IOException e) {
            return WasiErrno.EIO;
        }
        return WasiErrno.ESUCCESS;
    }

    private FileTime toFileTime(long time, boolean set, boolean now) {
        if (set) {
            return FileTime.from(time, NANOSECONDS);
        }
        if (now) {
            return FileTime.from(clock.instant());
        }
        return null;
    }

    private WasiErrno fileSync(int fd, boolean metadata) {
        var descriptor = descriptors.get(fd);
        if (descriptor == null) {
            return WasiErrno.EBADF;
        }

        if ((descriptor instanceof InStream)
                || (descriptor instanceof OutStream)
                || (descriptor instanceof Directory)) {
            return WasiErrno.EINVAL;
        }

        if (!(descriptor instanceof OpenFile)) {
            throw unhandledDescriptor(descriptor);
        }
        var channel = ((OpenFile) descriptor).channel();

        try {
            channel.force(metadata);
        } catch (IOException e) {
            return WasiErrno.EIO;
        }
        return WasiErrno.ESUCCESS;
    }

    private static final class ResolvedPath {
        private final Path path;
        private final List<String> names;
        private final int error;

        ResolvedPath(Path path, List<String> names) {
            this.path = path;
            this.names = names;
            this.error = 0;
        }

        ResolvedPath(int error) {
            this.path = null;
            this.names = null;
            this.error = error;
        }

        boolean isError() {
            return path == null;
        }

        int error() {
            return error;
        }

        Path path() {
            return path;
        }

        /** The names from the preopened directory to the path. */
        List<String> names() {
            return names;
        }
    }

    /** Resolves a guest path name by name, keeping ".." and symbolic links inside the directory. */
    private ResolvedPath resolvePath(Directory directory, String rawPath, boolean followFinal) {
        // invalid UTF-8 is decoded as U+FFFD
        if (rawPath.indexOf('\uFFFD') >= 0) {
            return new ResolvedPath(wasiResult(WasiErrno.EILSEQ));
        }
        Path guestPath = relativePath(directory.root(), rawPath);
        if (guestPath == null) {
            return new ResolvedPath(wasiResult(WasiErrno.EPERM));
        }
        List<String> plain = plainNames(directory.names(), guestPath);
        // the walk makes no call for a single name it does not follow
        if (plain != null && (plain.size() > 1 || (followFinal && !plain.isEmpty()))) {
            var real = resolveReal(directory.root(), plain);
            if (real != null) {
                return real;
            }
        }

        var start = walkDirectories(directory.root(), directory.names());
        if (start.isError()) {
            return start;
        }
        Path current = start.path();
        List<String> names = new ArrayList<>(start.names());
        Deque<Path> parents = new ArrayDeque<>();
        Deque<String> pending = names(guestPath);
        int symlinks = 0;
        try {
            while (!pending.isEmpty()) {
                String name = pending.pollFirst();
                if (name.equals(".")) {
                    continue;
                }
                if (name.equals("..")) {
                    if (parents.isEmpty()) {
                        return new ResolvedPath(wasiResult(WasiErrno.EPERM));
                    }
                    current = parents.pop();
                    names.remove(names.size() - 1);
                    continue;
                }

                Path next = current.resolve(name);
                boolean last = pending.isEmpty();
                BasicFileAttributes attributes = last && !followFinal ? null : lstat(next);
                if (attributes != null && attributes.isSymbolicLink() && (!last || followFinal)) {
                    if (++symlinks > MAX_SYMLINKS) {
                        return new ResolvedPath(wasiResult(WasiErrno.ELOOP));
                    }
                    Path target = Files.readSymbolicLink(next);
                    Deque<String> expanded;
                    if (target.getRoot() == null) {
                        expanded = names(target);
                    } else {
                        // an absolute target is a host path: followed only below the directory
                        // the walk started from, where the walk starts again
                        expanded = namesBelow(start.path(), target);
                        if (expanded == null) {
                            return new ResolvedPath(wasiResult(WasiErrno.EPERM));
                        }
                        current = start.path();
                        names = new ArrayList<>(start.names());
                        parents.clear();
                    }
                    expanded.addAll(pending);
                    pending = expanded;
                    continue;
                }
                if (!last && attributes == null) {
                    return new ResolvedPath(wasiResult(WasiErrno.ENOENT));
                }
                if (!last && !attributes.isDirectory()) {
                    return new ResolvedPath(wasiResult(WasiErrno.ENOTDIR));
                }
                parents.push(current);
                names.add(name);
                current = next;
            }
        } catch (IOException e) {
            return new ResolvedPath(wasiResult(WasiErrno.EIO));
        }
        return new ResolvedPath(current, names);
    }

    // the start names followed by the guest names, or null if these have "." or ".."
    private static List<String> plainNames(List<String> start, Path guestPath) {
        List<String> names = new ArrayList<>(start);
        for (String name : names(guestPath)) {
            if (name.equals(".") || name.equals("..")) {
                return null;
            }
            names.add(name);
        }
        return names;
    }

    /** Resolves names that cross no symbolic link without a walk, or returns null to walk them. */
    private ResolvedPath resolveReal(Path root, List<String> names) {
        Path path = pathOf(root, names);
        try {
            try {
                return crossesNoLink(root, names) ? new ResolvedPath(path, names) : null;
            } catch (NoSuchFileException e) {
                // a missing last name, as for a file about to be created
            }
            List<String> parent = names.subList(0, names.size() - 1);
            // not even a dangling link, which creating a file would follow
            if ((parent.isEmpty() || crossesNoLink(root, parent)) && lstat(path) == null) {
                return new ResolvedPath(path, names);
            }
        } catch (IOException e) {
            // the walk reports it
        }
        return null;
    }

    // a real path never ends in a link, so one with the same names crossed none
    private boolean crossesNoLink(Path root, List<String> names) throws IOException {
        Path real = realRoots.get(root);
        return real != null && pathOf(root, names).toRealPath().equals(pathOf(real, names));
    }

    private boolean isReal(Path root, List<String> names) {
        try {
            return crossesNoLink(root, names);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * The names that lead from a directory to an absolute link target, or null if the target is
     * not below it. The directory is compared both as it was configured and as its real path:
     * links are often written with the real one (macOS /private/var, Silverblue /var/home).
     */
    private static Deque<String> namesBelow(Path directory, Path target) throws IOException {
        if (!target.isAbsolute()) {
            return null;
        }
        Path configured = directory.toAbsolutePath();
        if (target.startsWith(configured)) {
            return namesAfter(configured, target);
        }
        Path real = directory.toRealPath();
        if (target.startsWith(real)) {
            return namesAfter(real, target);
        }
        return null;
    }

    // not Path.relativize: it drops ".." lexically on the default file system
    private static Deque<String> namesAfter(Path base, Path target) {
        Deque<String> names = names(target);
        for (int i = 0; i < base.getNameCount(); i++) {
            names.removeFirst();
        }
        return names;
    }

    /** Whether the descriptor is a directory or file the guest may not change. */
    private static boolean isReadOnly(Descriptor descriptor) {
        if (descriptor instanceof Directory) {
            return ((Directory) descriptor).readOnly();
        }
        return descriptor instanceof OpenFile && ((OpenFile) descriptor).readOnly();
    }

    /** Resolves a descriptor again, so that a replaced name cannot lead elsewhere. */
    private ResolvedPath descriptorPath(Descriptor descriptor) {
        if (descriptor instanceof OpenFile) {
            var file = (OpenFile) descriptor;
            List<String> names = file.names();
            if (names.size() > 1 && isReal(file.root(), names)) {
                return new ResolvedPath(pathOf(file.root(), names), names);
            }
            var parent = walkDirectories(file.root(), names.subList(0, names.size() - 1));
            if (parent.isError()) {
                return parent;
            }
            return new ResolvedPath(parent.path().resolve(names.get(names.size() - 1)), names);
        }
        if (descriptor instanceof Directory) {
            var directory = (Directory) descriptor;
            List<String> names = directory.names();
            if (!names.isEmpty() && isReal(directory.root(), names)) {
                return new ResolvedPath(pathOf(directory.root(), names), names);
            }
            return walkDirectories(directory.root(), names);
        }
        throw unhandledDescriptor(descriptor);
    }

    /** Checks that the names below the root are still real directories. */
    private ResolvedPath walkDirectories(Path root, List<String> names) {
        Path path = root;
        try {
            for (String name : names) {
                path = path.resolve(name);
                var attributes = lstat(path);
                if (attributes == null || !attributes.isDirectory()) {
                    return new ResolvedPath(wasiResult(WasiErrno.ENOENT));
                }
            }
        } catch (IOException e) {
            return new ResolvedPath(wasiResult(WasiErrno.EIO));
        }
        return new ResolvedPath(path, names);
    }

    // null if the path is invalid or absolute; on Windows a root can also be "\" or a drive
    private static Path relativePath(Path root, String path) {
        Path parsed;
        try {
            parsed = root.getFileSystem().getPath(path);
        } catch (InvalidPathException e) {
            return null;
        }
        return parsed.getRoot() == null ? parsed : null;
    }

    private static Path pathOf(Path root, List<String> names) {
        Path path = root;
        for (String name : names) {
            path = path.resolve(name);
        }
        return path;
    }

    private static BasicFileAttributes lstat(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    private static Deque<String> names(Path path) {
        Deque<String> names = new ArrayDeque<>();
        for (Path name : path) {
            if (!name.toString().isEmpty()) {
                names.add(name.toString());
            }
        }
        return names;
    }

    private static Map<String, Object> readFileStatAttributes(Path path, LinkOption... options)
            throws IOException {
        if (path.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            return Files.readAttributes(path, FILESTAT_ATTRIBUTES, options);
        }
        // No "unix" view (e.g. Windows): use the basic view.
        // ctime falls back to the modification time.
        BasicFileAttributes basic = Files.readAttributes(path, BasicFileAttributes.class, options);
        Object fileKey = basic.fileKey();
        Map<String, Object> attributes = new HashMap<>();
        attributes.put("dev", 0L);
        attributes.put(
                "ino",
                fileKey instanceof Number
                        ? ((Number) fileKey).longValue()
                        : inodeFromPath(path, options));
        attributes.put("nlink", 1L);
        attributes.put("size", basic.size());
        attributes.put("lastAccessTime", basic.lastAccessTime());
        attributes.put("lastModifiedTime", basic.lastModifiedTime());
        attributes.put("ctime", basic.lastModifiedTime());
        attributes.put("isSymbolicLink", basic.isSymbolicLink());
        attributes.put("isDirectory", basic.isDirectory());
        attributes.put("isRegularFile", basic.isRegularFile());
        return attributes;
    }

    // Without a numeric file key (e.g. Windows), derive the inode number from the real path,
    // so that different files get different, non-zero numbers. A file keeps its number while
    // its path does not change; hard links to the same file get different numbers.
    private static long inodeFromPath(Path path, LinkOption... options) {
        Path real;
        try {
            real = path.toRealPath(options);
        } catch (IOException e) {
            real = path.toAbsolutePath().normalize();
        }
        // 64-bit FNV-1a
        long hash = 0xcbf29ce484222325L;
        for (byte b : real.toString().getBytes(UTF_8)) {
            hash ^= b & 0xff;
            hash *= 0x100000001b3L;
        }
        return hash != 0 ? hash : 1;
    }

    private static void writeFileStat(
            Memory memory, int buf, Map<String, Object> attributes, WasiFileType fileType) {
        memory.writeLong(buf, (long) attributes.get("dev"));
        memory.writeLong(buf + 8, ((Number) attributes.get("ino")).longValue());
        memory.write(buf + 16, new byte[8]);
        memory.writeByte(buf + 16, (byte) fileType.value());
        memory.writeLong(buf + 24, ((Number) attributes.get("nlink")).longValue());
        memory.writeLong(buf + 32, (long) attributes.get("size"));
        memory.writeLong(buf + 40, fileTimeToNanos(attributes, "lastAccessTime"));
        memory.writeLong(buf + 48, fileTimeToNanos(attributes, "lastModifiedTime"));
        memory.writeLong(buf + 56, fileTimeToNanos(attributes, "ctime"));
    }

    private static long fileTimeToNanos(Map<String, Object> attributes, String name) {
        return ((FileTime) attributes.get(name)).to(NANOSECONDS);
    }

    private static WasiFileType getFileType(Map<String, Object> attributes) {
        if ((boolean) attributes.get("isSymbolicLink")) {
            return WasiFileType.SYMBOLIC_LINK;
        }
        if ((boolean) attributes.get("isDirectory")) {
            return WasiFileType.DIRECTORY;
        }
        if ((boolean) attributes.get("isRegularFile")) {
            return WasiFileType.REGULAR_FILE;
        }
        return WasiFileType.UNKNOWN;
    }

    private static LinkOption[] toLinkOptions(int lookupFlags) {
        return flagSet(lookupFlags, WasiLookupFlags.SYMLINK_FOLLOW)
                ? new LinkOption[0]
                : new LinkOption[] {LinkOption.NOFOLLOW_LINKS};
    }

    private static boolean flagSet(long flags, long mask) {
        if (Long.bitCount(mask) != 1) {
            throw new IllegalArgumentException("mask must be a single bit");
        }
        return (flags & mask) != 0;
    }

    private static RuntimeException unhandledDescriptor(Descriptor descriptor) {
        return new WasmRuntimeException("Unhandled descriptor: " + descriptor.getClass().getName());
    }
}
