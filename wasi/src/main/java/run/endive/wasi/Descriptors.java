package run.endive.wasi;

import static java.util.Objects.requireNonNull;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;

final class Descriptors {
    private final List<Descriptor> descriptors = new ArrayList<>();
    private final NavigableSet<Integer> freeFds = new TreeSet<>();

    public Descriptor get(int fd) {
        if (fd < 0 || fd >= descriptors.size()) {
            return null;
        }
        return descriptors.get(fd);
    }

    public int allocate(Descriptor descriptor) {
        Integer fd = freeFds.pollFirst();
        if (fd != null) {
            descriptors.set(fd, descriptor);
            return fd;
        }
        descriptors.add(descriptor);
        return descriptors.size() - 1;
    }

    public void free(int fd) {
        descriptors.set(fd, null);
        freeFds.add(fd);
    }

    public void set(int fd, Descriptor descriptor) {
        descriptors.set(fd, descriptor);
    }

    public void closeAll() {
        RuntimeException exception = null;
        for (var descriptor : descriptors) {
            try {
                if (descriptor instanceof Closeable) {
                    ((Closeable) descriptor).close();
                }
            } catch (Throwable t) {
                if (exception == null) {
                    exception = new RuntimeException();
                }
                exception.addSuppressed(t);
            }
        }
        if (exception != null) {
            throw exception;
        }
    }

    interface Descriptor {}

    interface DataReader {
        int read(byte[] data) throws IOException;
    }

    interface DataWriter {
        int write(byte[] data) throws IOException;
    }

    interface Directory {
        Path root();

        List<String> names();

        /** Whether the guest is kept from changing anything under this directory. */
        boolean readOnly();

        /** Whether the file system, not Endive, confines the guest under this directory. */
        boolean trusted();
    }

    static final class InStream implements Descriptor, DataReader {
        private final InputStream in;
        private final boolean tty;

        public InStream(InputStream in) {
            this(in, true);
        }

        public InStream(InputStream in, boolean tty) {
            this.in = requireNonNull(in);
            this.tty = tty;
        }

        public boolean isTty() {
            return tty;
        }

        @Override
        public int read(byte[] data) throws IOException {
            return in.read(data);
        }

        public int available() throws IOException {
            return in.available();
        }
    }

    static final class OutStream implements Descriptor, DataWriter {
        private final OutputStream out;
        private final boolean tty;

        public OutStream(OutputStream out) {
            this(out, true);
        }

        public OutStream(OutputStream out, boolean tty) {
            this.out = requireNonNull(out);
            this.tty = tty;
        }

        public boolean isTty() {
            return tty;
        }

        @Override
        public int write(byte[] data) throws IOException {
            out.write(data);
            return data.length;
        }
    }

    static final class PreopenedDirectory implements Descriptor, Directory {
        private final byte[] name;
        private final Path root;
        private final List<String> names;
        private final boolean readOnly;
        private final boolean trusted;

        public PreopenedDirectory(
                byte[] name, Path root, List<String> names, boolean readOnly, boolean trusted) {
            this.name = requireNonNull(name);
            this.root = requireNonNull(root);
            this.names = List.copyOf(names);
            this.readOnly = readOnly;
            this.trusted = trusted;
        }

        public byte[] name() {
            return name;
        }

        @Override
        public Path root() {
            return root;
        }

        @Override
        public List<String> names() {
            return names;
        }

        @Override
        public boolean readOnly() {
            return readOnly;
        }

        @Override
        public boolean trusted() {
            return trusted;
        }
    }

    static final class OpenDirectory implements Descriptor, Directory {
        private final Path root;
        private final List<String> names;
        private final boolean readOnly;
        private final boolean trusted;

        public OpenDirectory(Path root, List<String> names, boolean readOnly, boolean trusted) {
            this.root = requireNonNull(root);
            this.names = List.copyOf(names);
            this.readOnly = readOnly;
            this.trusted = trusted;
        }

        @Override
        public Path root() {
            return root;
        }

        @Override
        public List<String> names() {
            return names;
        }

        @Override
        public boolean readOnly() {
            return readOnly;
        }

        @Override
        public boolean trusted() {
            return trusted;
        }
    }

    static final class OpenFile implements Descriptor, Closeable, DataReader, DataWriter {
        private final Path root;
        private final List<String> names;
        private final FileChannel channel;
        private final boolean channelAppends;
        private int fdFlags;
        private final long rights;
        private final boolean readOnly;
        private final boolean trusted;

        public OpenFile(
                Path root,
                List<String> names,
                FileChannel channel,
                boolean channelAppends,
                int fdFlags,
                long rights,
                boolean readOnly,
                boolean trusted) {
            this.root = requireNonNull(root);
            this.names = List.copyOf(names);
            this.channel = requireNonNull(channel);
            this.channelAppends = channelAppends;
            this.fdFlags = fdFlags;
            this.rights = rights;
            this.readOnly = readOnly;
            this.trusted = trusted;
        }

        public Path root() {
            return root;
        }

        public List<String> names() {
            return names;
        }

        public FileChannel channel() {
            return channel;
        }

        /** Whether the channel itself was opened with {@code APPEND}. */
        public boolean channelAppends() {
            return channelAppends;
        }

        public int fdFlags() {
            return fdFlags;
        }

        public void setFdFlags(int fdFlags) {
            this.fdFlags = fdFlags;
        }

        public long rights() {
            return rights;
        }

        /** Whether the file was opened under a read-only directory. */
        public boolean readOnly() {
            return readOnly;
        }

        /** Whether the file was opened under a trusted directory. */
        public boolean trusted() {
            return trusted;
        }

        @Override
        public int read(byte[] data) throws IOException {
            return channel.read(ByteBuffer.wrap(data));
        }

        public int read(byte[] data, long position) throws IOException {
            return channel.read(ByteBuffer.wrap(data), position);
        }

        @Override
        public int write(byte[] data) throws IOException {
            if (!channelAppends && (fdFlags & WasiFdFlags.APPEND) != 0) {
                channel.position(channel.size());
            }
            return channel.write(ByteBuffer.wrap(data));
        }

        public int write(byte[] data, long position) throws IOException {
            return channel.write(ByteBuffer.wrap(data), position);
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }
}
