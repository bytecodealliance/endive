package run.endive.wasi;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.Files.createDirectory;
import static java.nio.file.Files.readString;
import static java.nio.file.Files.writeString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.roastedroot.zerofs.Configuration;
import io.roastedroot.zerofs.ZeroFs;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import run.endive.runtime.ByteBufferMemory;
import run.endive.wasm.types.MemoryLimits;

@Timeout(10)
public class WasiReadOnlyDirectoryTest {
    private static final int SUCCESS = WasiErrno.ESUCCESS.value();
    private static final int EPERM = WasiErrno.EPERM.value();

    // the read-only preopen is fd 3 and the writable one is fd 4
    private static final int RO = 3;
    private static final int RW = 4;

    private static final int FD_PTR = 0;
    private static final int IOVS = 100;
    private static final int DATA = 200;
    private static final int COUNT_PTR = 300;
    private static final int STAT_BUF = 1000;
    private static final int DIR_BUF = 2000;
    private static final int DIR_BUF_LEN = 1024;

    // the rights some libraries ask for on a plain read
    private static final long READ_RIGHTS =
            WasiRights.FD_READ
                    | WasiRights.FD_SEEK
                    | WasiRights.FD_ALLOCATE
                    | WasiRights.FD_FILESTAT_SET_SIZE
                    | WasiRights.FD_FILESTAT_SET_TIMES;

    private final ByteBufferMemory memory = new ByteBufferMemory(new MemoryLimits(1));

    @Test
    public void pathOpenIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> open(wasi, RO, "file.txt", 0, WasiRights.FD_WRITE, 0));
        assertRefused(tempDir, wasi -> open(wasi, RO, "new.txt", WasiOpenFlags.CREAT, 0, 0));
        assertRefused(tempDir, wasi -> open(wasi, RO, "file.txt", WasiOpenFlags.TRUNC, 0, 0));
        assertRefused(
                tempDir,
                wasi -> open(wasi, RO, "file.txt", 0, WasiRights.FD_READ, WasiFdFlags.APPEND));
    }

    @Test
    public void pathCreateDirectoryIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathCreateDirectory(RO, "created"));
    }

    @Test
    public void pathRemoveDirectoryIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathRemoveDirectory(RO, "empty"));
    }

    @Test
    public void pathUnlinkFileIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathUnlinkFile(RO, "file.txt"));
    }

    @Test
    public void pathSymlinkIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathSymlink("file.txt", RO, "link"));
    }

    @Test
    public void pathRenameIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathRename(RO, "file.txt", RO, "moved.txt"));
        assertRefused(tempDir, wasi -> wasi.pathRename(RO, "file.txt", RW, "moved.txt"));
        assertRefused(tempDir, wasi -> wasi.pathRename(RW, "other.txt", RO, "moved.txt"));
    }

    @Test
    public void pathLinkIsRefused(@TempDir Path tempDir) throws IOException {
        // a link out of the read-only tree would give the file a writable name
        assertRefused(tempDir, wasi -> wasi.pathLink(RO, 0, "file.txt", RW, "hard.txt"));
        assertRefused(tempDir, wasi -> wasi.pathLink(RW, 0, "other.txt", RO, "hard.txt"));
    }

    @Test
    public void pathFilestatSetTimesIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(
                tempDir,
                wasi -> wasi.pathFilestatSetTimes(RO, 0, "file.txt", 0, 0, WasiFstFlags.MTIM));
    }

    @Test
    public void fdFilestatSetTimesIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.fdFilestatSetTimes(RO, 0, 0, WasiFstFlags.MTIM));
        assertRefused(
                tempDir,
                wasi -> wasi.fdFilestatSetTimes(openForReading(wasi), 0, 0, WasiFstFlags.MTIM));
    }

    @Test
    public void fdWriteIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(
                tempDir,
                wasi -> {
                    int fd = openForReading(wasi);
                    setUpWrite("changed");
                    return wasi.fdWrite(memory, fd, IOVS, 1, COUNT_PTR);
                });
    }

    @Test
    public void fdPwriteIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(
                tempDir,
                wasi -> {
                    int fd = openForReading(wasi);
                    setUpWrite("changed");
                    return wasi.fdPwrite(memory, fd, IOVS, 1, 0, COUNT_PTR);
                });
    }

    @Test
    public void fdAllocateIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.fdAllocate(openForReading(wasi), 0, 100));
    }

    @Test
    public void fdFilestatSetSizeIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.fdFilestatSetSize(openForReading(wasi), 0));
    }

    @Test
    public void filesCanBeReadListedAndStatted(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    try (var wasi = wasi(ro, rw)) {
                        assertEquals("hello", read(wasi, openForReading(wasi)));

                        assertEquals(
                                SUCCESS,
                                wasi.fdReaddir(memory, RO, DIR_BUF, DIR_BUF_LEN, 0, COUNT_PTR));
                        int used = memory.readInt(COUNT_PTR);
                        String listing = new String(memory.readBytes(DIR_BUF, used), ISO_8859_1);
                        for (String name : List.of("file.txt", "sub", "empty")) {
                            assertTrue(listing.contains(name), name);
                        }

                        assertEquals(
                                SUCCESS, wasi.pathFilestatGet(memory, RO, 0, "file.txt", STAT_BUF));
                        assertEquals(5, memory.readLong(STAT_BUF + 32));
                    }
                });
    }

    @Test
    public void subdirectoryIsReadOnly(@TempDir Path tempDir) throws IOException {
        assertRefused(
                tempDir,
                wasi -> {
                    int fd = openFd(wasi, RO, "sub", WasiOpenFlags.DIRECTORY, WasiRights.FD_READ);
                    return wasi.pathUnlinkFile(fd, "inner.txt");
                });
    }

    @Test
    public void writableMappingReplacesReadOnlyMapping(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    var options =
                            WasiOptions.builder()
                                    .withReadOnlyDirectory("/data", ro)
                                    .withDirectory("/data", ro)
                                    .build();
                    try (var wasi = WasiPreview1.builder().withOptions(options).build()) {
                        assertEquals(SUCCESS, wasi.pathCreateDirectory(3, "created"));
                    }
                    assertTrue(Files.isDirectory(ro.resolve("created")));
                });
    }

    interface Body {
        void run(Path readOnly, Path writable) throws IOException;
    }

    interface Call {
        int run(WasiPreview1 wasi);
    }

    // runs a call that must fail with EPERM and leave both host trees as they were
    private void assertRefused(Path tempDir, Call call) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    var readOnlyBefore = snapshot(ro);
                    var writableBefore = snapshot(rw);
                    try (var wasi = wasi(ro, rw)) {
                        assertEquals(EPERM, call.run(wasi));
                    }
                    assertEquals(readOnlyBefore, snapshot(ro));
                    assertEquals(writableBefore, snapshot(rw));
                });
    }

    private int open(
            WasiPreview1 wasi, int dirFd, String path, int openFlags, long rights, int fdFlags) {
        return wasi.pathOpen(memory, dirFd, 0, path, openFlags, rights, 0, fdFlags, FD_PTR);
    }

    private int openFd(WasiPreview1 wasi, int dirFd, String path, int openFlags, long rights) {
        assertEquals(SUCCESS, open(wasi, dirFd, path, openFlags, rights, 0));
        return memory.readInt(FD_PTR);
    }

    private int openForReading(WasiPreview1 wasi) {
        return openFd(wasi, RO, "file.txt", 0, READ_RIGHTS);
    }

    private void setUpWrite(String data) {
        byte[] bytes = data.getBytes(UTF_8);
        memory.write(DATA, bytes);
        memory.writeI32(IOVS, DATA);
        memory.writeI32(IOVS + 4, bytes.length);
    }

    private String read(WasiPreview1 wasi, int fd) {
        memory.writeI32(IOVS, DATA);
        memory.writeI32(IOVS + 4, 64);
        assertEquals(SUCCESS, wasi.fdRead(memory, fd, IOVS, 1, COUNT_PTR));
        return new String(memory.readBytes(DATA, memory.readInt(COUNT_PTR)), UTF_8);
    }

    // every entry under the root, with its type, contents and modification time
    private static Map<String, String> snapshot(Path root) throws IOException {
        Map<String, String> entries = new TreeMap<>();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                String state;
                if (Files.isSymbolicLink(path)) {
                    state = "link " + Files.readSymbolicLink(path);
                } else if (Files.isDirectory(path)) {
                    state = "directory";
                } else {
                    state = "file " + readString(path);
                }
                state += " " + Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS);
                entries.put(root.relativize(path).toString(), state);
            }
        }
        return entries;
    }

    private static void onBothFileSystems(Path tempDir, Body body) throws IOException {
        run(Files.createTempDirectory(tempDir, "run"), body);
        try (FileSystem fs =
                ZeroFs.newFileSystem(
                        Configuration.unix().toBuilder().setAttributeViews("unix").build())) {
            run(createDirectory(fs.getPath("/base")), body);
        }
    }

    private static void run(Path base, Body body) throws IOException {
        Path ro = createDirectory(base.resolve("ro"));
        writeString(ro.resolve("file.txt"), "hello");
        createDirectory(ro.resolve("sub"));
        writeString(ro.resolve("sub/inner.txt"), "inner");
        createDirectory(ro.resolve("empty"));

        Path rw = createDirectory(base.resolve("rw"));
        writeString(rw.resolve("other.txt"), "writable");

        body.run(ro, rw);
    }

    private static WasiPreview1 wasi(Path readOnly, Path writable) {
        var options =
                WasiOptions.builder()
                        .withReadOnlyDirectory("/ro", readOnly)
                        .withDirectory("/rw", writable)
                        .build();
        return WasiPreview1.builder().withOptions(options).build();
    }
}
