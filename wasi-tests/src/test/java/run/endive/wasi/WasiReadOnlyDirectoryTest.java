package run.endive.wasi;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.Files.createDirectory;
import static java.nio.file.Files.exists;
import static java.nio.file.Files.readString;
import static java.nio.file.Files.writeString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.Set;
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
    private static final int ENOTCAPABLE = WasiErrno.ENOTCAPABLE.value();

    // the read-only preopen comes first, so it is fd 3; the writable one is fd 4
    private static final int RO = 3;
    private static final int RW = 4;

    private static final int FD_PTR = 0;
    private static final int IOVS = 100;
    private static final int DATA = 200;
    private static final int COUNT_PTR = 300;
    private static final int STAT_BUF = 1000;
    private static final int DIR_BUF = 2000;
    private static final int DIR_BUF_LEN = 1024;

    private final ByteBufferMemory memory = new ByteBufferMemory(new MemoryLimits(1));

    interface Body {
        void run(Path readOnly, Path writable) throws IOException;
    }

    // fdstat

    @Test
    public void readOnlyPreopenReportsNoWriteRights(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    try (var wasi = wasi(ro, rw)) {
                        assertReadOnlyDirectoryRights(wasi, RO);
                    }
                });
    }

    @Test
    public void writablePreopenReportsFullRights(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    try (var wasi = wasi(ro, rw)) {
                        assertEquals(SUCCESS, wasi.fdFdstatGet(memory, RW, STAT_BUF));
                        assertEquals(WasiRights.DIRECTORY_RIGHTS_BASE, rightsBase());
                        assertEquals(
                                WasiRights.DIRECTORY_RIGHTS_BASE | WasiRights.FILE_RIGHTS_BASE,
                                rightsInheriting());
                    }
                });
    }

    // path_open

    @Test
    public void openForWritingIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(
                tempDir,
                wasi -> open(wasi, RO, "file.txt", 0, WasiRights.FD_READ | WasiRights.FD_WRITE, 0));
    }

    @Test
    public void openWithCreateIsRefused(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    var before = snapshot(ro);
                    try (var wasi = wasi(ro, rw)) {
                        assertEquals(
                                ENOTCAPABLE,
                                open(
                                        wasi,
                                        RO,
                                        "new.txt",
                                        WasiOpenFlags.CREAT,
                                        WasiRights.FD_READ,
                                        0));
                        assertEquals(
                                ENOTCAPABLE,
                                open(
                                        wasi,
                                        RO,
                                        "new.txt",
                                        WasiOpenFlags.CREAT | WasiOpenFlags.EXCL,
                                        WasiRights.FD_READ,
                                        0));
                        assertEquals(
                                ENOTCAPABLE,
                                open(
                                        wasi,
                                        RO,
                                        "new-dir",
                                        WasiOpenFlags.CREAT | WasiOpenFlags.DIRECTORY,
                                        WasiRights.FD_READ,
                                        0));
                    }
                    assertFalse(exists(ro.resolve("new.txt")));
                    assertFalse(exists(ro.resolve("new-dir")));
                    assertEquals(before, snapshot(ro));
                });
    }

    @Test
    public void openWithTruncateIsRefused(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    var before = snapshot(ro);
                    try (var wasi = wasi(ro, rw)) {
                        assertEquals(
                                ENOTCAPABLE,
                                open(
                                        wasi,
                                        RO,
                                        "file.txt",
                                        WasiOpenFlags.TRUNC,
                                        WasiRights.FD_READ,
                                        0));
                    }
                    assertEquals(5, Files.size(ro.resolve("file.txt")));
                    assertEquals(before, snapshot(ro));
                });
    }

    @Test
    public void openForAppendingIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(
                tempDir,
                wasi -> open(wasi, RO, "file.txt", 0, WasiRights.FD_READ, WasiFdFlags.APPEND));
    }

    // path calls that change the tree

    @Test
    public void createDirectoryIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathCreateDirectory(RO, "created"));
    }

    @Test
    public void removeDirectoryIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathRemoveDirectory(RO, "empty"));
    }

    @Test
    public void unlinkFileIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathUnlinkFile(RO, "file.txt"));
    }

    @Test
    public void symlinkIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathSymlink("file.txt", RO, "link"));
    }

    @Test
    public void renameWithinReadOnlyIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathRename(RO, "file.txt", RO, "moved.txt"));
    }

    @Test
    public void renameOutOfReadOnlyIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathRename(RO, "file.txt", RW, "moved.txt"));
    }

    @Test
    public void renameIntoReadOnlyIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathRename(RW, "other.txt", RO, "moved.txt"));
    }

    @Test
    public void linkOutOfReadOnlyIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathLink(RO, 0, "file.txt", RW, "hard.txt"));
    }

    @Test
    public void linkIntoReadOnlyIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.pathLink(RW, 0, "other.txt", RO, "hard.txt"));
    }

    @Test
    public void pathFilestatSetTimesIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(
                tempDir,
                wasi -> wasi.pathFilestatSetTimes(RO, 0, "file.txt", 0, 0, WasiFstFlags.MTIM));
    }

    @Test
    public void pathFilestatSetTimesFollowingLinksIsRefused(@TempDir Path tempDir)
            throws IOException {
        assertRefused(
                tempDir,
                wasi ->
                        wasi.pathFilestatSetTimes(
                                RO,
                                WasiLookupFlags.SYMLINK_FOLLOW,
                                "file.txt",
                                0,
                                0,
                                WasiFstFlags.MTIM));
    }

    @Test
    public void fdFilestatSetTimesOnPreopenIsRefused(@TempDir Path tempDir) throws IOException {
        assertRefused(tempDir, wasi -> wasi.fdFilestatSetTimes(RO, 0, 0, WasiFstFlags.MTIM));
    }

    // reading

    @Test
    public void filesCanBeRead(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    try (var wasi = wasi(ro, rw)) {
                        int fd = openFd(wasi, RO, "file.txt", 0, WasiRights.FD_READ, 0);
                        assertEquals("hello", read(wasi, fd));
                    }
                });
    }

    @Test
    public void directoriesCanBeListed(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    try (var wasi = wasi(ro, rw)) {
                        assertEquals(
                                SUCCESS,
                                wasi.fdReaddir(memory, RO, DIR_BUF, DIR_BUF_LEN, 0, COUNT_PTR));
                        int used = memory.readInt(COUNT_PTR);
                        String listing = new String(memory.readBytes(DIR_BUF, used), ISO_8859_1);
                        for (String name : List.of("file.txt", "sub", "empty")) {
                            assertTrue(listing.contains(name), name);
                        }
                    }
                });
    }

    @Test
    public void filesCanBeStatted(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    try (var wasi = wasi(ro, rw)) {
                        assertEquals(
                                SUCCESS, wasi.pathFilestatGet(memory, RO, 0, "file.txt", STAT_BUF));
                        assertEquals(WasiFileType.REGULAR_FILE.value(), memory.read(STAT_BUF + 16));
                        assertEquals(5, memory.readLong(STAT_BUF + 32));
                    }
                });
    }

    @Test
    public void extraRightsOnAReadDoNotFailTheOpen(@TempDir Path tempDir) throws IOException {
        // some standard libraries ask for these on a plain read
        long rights =
                WasiRights.FD_READ
                        | WasiRights.FD_SEEK
                        | WasiRights.FD_DATASYNC
                        | WasiRights.FD_ALLOCATE
                        | WasiRights.FD_FILESTAT_SET_SIZE
                        | WasiRights.FD_FILESTAT_SET_TIMES;
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    try (var wasi = wasi(ro, rw)) {
                        int fd = openFd(wasi, RO, "file.txt", 0, rights, 0);
                        assertEquals("hello", read(wasi, fd));
                    }
                });
    }

    // files opened under a read-only preopen

    @Test
    public void fileOpenedForReadingCannotBeChanged(@TempDir Path tempDir) throws IOException {
        long rights =
                WasiRights.FD_READ
                        | WasiRights.FD_ALLOCATE
                        | WasiRights.FD_FILESTAT_SET_SIZE
                        | WasiRights.FD_FILESTAT_SET_TIMES;
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    var before = snapshot(ro);
                    try (var wasi = wasi(ro, rw)) {
                        int fd = openFd(wasi, RO, "file.txt", 0, rights, 0);
                        setUpWrite("changed");
                        assertEquals(ENOTCAPABLE, wasi.fdWrite(memory, fd, IOVS, 1, COUNT_PTR));
                        assertEquals(ENOTCAPABLE, wasi.fdPwrite(memory, fd, IOVS, 1, 0, COUNT_PTR));
                        assertEquals(ENOTCAPABLE, wasi.fdAllocate(fd, 0, 100));
                        assertEquals(ENOTCAPABLE, wasi.fdFilestatSetSize(fd, 0));
                        assertEquals(ENOTCAPABLE, wasi.fdFilestatSetSize(fd, 100));
                        assertEquals(
                                ENOTCAPABLE, wasi.fdFilestatSetTimes(fd, 0, 0, WasiFstFlags.MTIM));
                    }
                    assertEquals("hello", readString(ro.resolve("file.txt")));
                    assertEquals(before, snapshot(ro));
                });
    }

    @Test
    public void fileOpenedForReadingReportsNoWriteRights(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    try (var wasi = wasi(ro, rw)) {
                        long rights = WasiRights.FILE_RIGHTS_BASE & ~WasiRights.FD_WRITE;
                        int fd = openFd(wasi, RO, "file.txt", 0, rights, 0);
                        assertEquals(SUCCESS, wasi.fdFdstatGet(memory, fd, STAT_BUF));
                        assertEquals(0, rightsBase() & WasiRights.FILE_WRITE_RIGHTS);
                        assertEquals(WasiRights.FD_READ, rightsBase() & WasiRights.FD_READ);
                    }
                });
    }

    @Test
    public void readWriteOpenMaskedByInheritedRightsOpensButCannotWrite(@TempDir Path tempDir)
            throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    try (var wasi = wasi(ro, rw)) {
                        // ask for every file right, limited to what the directory passes on
                        assertEquals(SUCCESS, wasi.fdFdstatGet(memory, RO, STAT_BUF));
                        long rights = WasiRights.FILE_RIGHTS_BASE & rightsInheriting();
                        assertEquals(0, rights & WasiRights.FD_WRITE);

                        int fd = openFd(wasi, RO, "file.txt", 0, rights, 0);
                        setUpWrite("changed");
                        assertEquals(ENOTCAPABLE, wasi.fdWrite(memory, fd, IOVS, 1, COUNT_PTR));
                    }
                    assertEquals("hello", readString(ro.resolve("file.txt")));
                });
    }

    // subdirectories

    @Test
    public void subdirectoryInheritsReadOnly(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    var before = snapshot(ro);
                    try (var wasi = wasi(ro, rw)) {
                        int fd =
                                openFd(
                                        wasi,
                                        RO,
                                        "sub",
                                        WasiOpenFlags.DIRECTORY,
                                        WasiRights.FD_READ,
                                        0);
                        assertReadOnlyDirectoryRights(wasi, fd);
                        assertEquals(ENOTCAPABLE, wasi.pathCreateDirectory(fd, "created"));
                        assertEquals(
                                ENOTCAPABLE, wasi.fdFilestatSetTimes(fd, 0, 0, WasiFstFlags.MTIM));
                    }
                    assertEquals(before, snapshot(ro));
                });
    }

    // the writable neighbour

    @Test
    public void writablePreopenStillAllowsCreatingFiles(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    try (var wasi = wasi(ro, rw)) {
                        int fd =
                                openFd(
                                        wasi,
                                        RW,
                                        "new.txt",
                                        WasiOpenFlags.CREAT,
                                        WasiRights.FD_WRITE,
                                        0);
                        setUpWrite("written");
                        assertEquals(SUCCESS, wasi.fdWrite(memory, fd, IOVS, 1, COUNT_PTR));
                    }
                    assertEquals("written", readString(rw.resolve("new.txt")));
                });
    }

    // options

    @Test
    public void readOnlyDirectoriesListsOnlyReadOnlyNames() {
        var options =
                WasiOptions.builder()
                        .withDirectory("/ro", Path.of("ro"), true)
                        .withDirectory("/rw", Path.of("rw"))
                        .withDirectory("/also-rw", Path.of("also-rw"), false)
                        .build();
        assertEquals(Set.of("/ro"), options.readOnlyDirectories());
    }

    @Test
    public void writableMappingClearsReadOnly() {
        var options =
                WasiOptions.builder()
                        .withDirectory("/data", Path.of("first"), true)
                        .withDirectory("/data", Path.of("second"))
                        .build();
        assertEquals(Set.of(), options.readOnlyDirectories());
        assertEquals(Map.of("/data", Path.of("second")), options.directories());
    }

    @Test
    public void directoriesHoldsEveryMapping() {
        var options =
                WasiOptions.builder()
                        .withDirectory("/ro", Path.of("ro"), true)
                        .withDirectory("/rw", Path.of("rw"))
                        .build();
        assertEquals(List.of("/ro", "/rw"), List.copyOf(options.directories().keySet()));
        assertEquals(Path.of("ro"), options.directories().get("/ro"));
        assertEquals(Path.of("rw"), options.directories().get("/rw"));
    }

    // helpers

    interface Call {
        int run(WasiPreview1 wasi);
    }

    /** Runs a call that must fail with ENOTCAPABLE and leave both host trees as they were. */
    private void assertRefused(Path tempDir, Call call) throws IOException {
        onBothFileSystems(
                tempDir,
                (ro, rw) -> {
                    var readOnlyBefore = snapshot(ro);
                    var writableBefore = snapshot(rw);
                    try (var wasi = wasi(ro, rw)) {
                        assertEquals(ENOTCAPABLE, call.run(wasi));
                    }
                    assertEquals(readOnlyBefore, snapshot(ro));
                    assertEquals(writableBefore, snapshot(rw));
                });
    }

    private void assertReadOnlyDirectoryRights(WasiPreview1 wasi, int fd) {
        assertEquals(SUCCESS, wasi.fdFdstatGet(memory, fd, STAT_BUF));
        long base = rightsBase();
        long inheriting = rightsInheriting();
        long writeRights = WasiRights.DIRECTORY_WRITE_RIGHTS | WasiRights.FILE_WRITE_RIGHTS;
        assertEquals(0, base & writeRights);
        assertEquals(0, inheriting & writeRights);
        for (int right :
                new int[] {
                    WasiRights.PATH_OPEN, WasiRights.FD_READDIR, WasiRights.PATH_FILESTAT_GET
                }) {
            assertEquals(right, base & right);
            assertEquals(right, inheriting & right);
        }
        assertEquals(WasiRights.FD_READ, inheriting & WasiRights.FD_READ);
    }

    private long rightsBase() {
        return memory.readLong(STAT_BUF + 8);
    }

    private long rightsInheriting() {
        return memory.readLong(STAT_BUF + 16);
    }

    private int open(
            WasiPreview1 wasi, int dirFd, String path, int openFlags, long rights, int fdFlags) {
        return wasi.pathOpen(memory, dirFd, 0, path, openFlags, rights, 0, fdFlags, FD_PTR);
    }

    private int openFd(
            WasiPreview1 wasi, int dirFd, String path, int openFlags, long rights, int fdFlags) {
        assertEquals(SUCCESS, open(wasi, dirFd, path, openFlags, rights, fdFlags));
        return memory.readInt(FD_PTR);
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

    /** Every entry under the root, with its type, contents and modification time. */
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
        run(tempDir, body);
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
                        .withDirectory("/ro", readOnly, true)
                        .withDirectory("/rw", writable)
                        .build();
        return WasiPreview1.builder().withOptions(options).build();
    }
}
