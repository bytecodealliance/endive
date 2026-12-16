package run.endive.wasi;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.Files.createDirectories;
import static java.nio.file.Files.createDirectory;
import static java.nio.file.Files.createSymbolicLink;
import static java.nio.file.Files.exists;
import static java.nio.file.Files.getLastModifiedTime;
import static java.nio.file.Files.readString;
import static java.nio.file.Files.readSymbolicLink;
import static java.nio.file.Files.writeString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.roastedroot.zerofs.Configuration;
import io.roastedroot.zerofs.ZeroFs;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import run.endive.runtime.ByteBufferMemory;
import run.endive.wasm.types.MemoryLimits;

@Timeout(10)
public class WasiPathResolutionTest {
    private static final int EPERM = WasiErrno.EPERM.value();
    private static final int ENOENT = WasiErrno.ENOENT.value();
    private static final int EEXIST = WasiErrno.EEXIST.value();
    private static final int SUCCESS = WasiErrno.ESUCCESS.value();
    private static final int EBUSY = WasiErrno.EBUSY.value();
    private static final int EINVAL = WasiErrno.EINVAL.value();
    private static final int ENOTDIR = WasiErrno.ENOTDIR.value();
    private static final int FOLLOW = WasiLookupFlags.SYMLINK_FOLLOW;
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    private static final int IOVS = 256;
    private static final int DATA = 512;
    private static final int COUNT_PTR = 1024;

    private final ByteBufferMemory memory = new ByteBufferMemory(new MemoryLimits(1));

    interface Body {
        void run(Path sandbox, Path outside) throws IOException;
    }

    @Test
    public void symlinksCannotLeadOutside(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    writeString(sandbox.resolve("file.txt"), "inside");
                    createDirectory(outside.resolve("empty"));
                    createSymbolicLink(sandbox.resolve("abs"), outside.toAbsolutePath());
                    createSymbolicLink(
                            sandbox.resolve("rel"), sandbox.getFileSystem().getPath("../outside"));
                    createSymbolicLink(
                            sandbox.resolve("secret"),
                            outside.resolve("secret.txt").toAbsolutePath());
                    FileTime secretTime = getLastModifiedTime(outside.resolve("secret.txt"));

                    try (var wasi = wasi(sandbox)) {
                        for (String link : new String[] {"abs", "rel"}) {
                            String secret = link + "/secret.txt";
                            assertEquals(EPERM, open(wasi, 3, 0, secret), secret);
                            assertEquals(EPERM, open(wasi, 3, FOLLOW, link), link);
                            assertEquals(EPERM, wasi.pathCreateDirectory(3, link + "/d"));
                            assertEquals(EPERM, wasi.pathUnlinkFile(3, secret));
                            assertEquals(EPERM, wasi.pathRemoveDirectory(3, link + "/empty"));
                            assertEquals(EPERM, wasi.pathRename(3, secret, 3, "moved"));
                            assertEquals(EPERM, wasi.pathRename(3, "file.txt", 3, link + "/x"));
                            assertEquals(EPERM, wasi.pathLink(3, 0, secret, 3, "hard"));
                            assertEquals(EPERM, wasi.pathLink(3, 0, link, 3, "hard"));
                            assertEquals(EPERM, wasi.pathLink(3, 0, "file.txt", 3, link + "/x"));
                            assertEquals(EPERM, wasi.pathSymlink("x", 3, link + "/x"));
                            assertEquals(EPERM, wasi.pathFilestatGet(memory, 3, 0, secret, 0));
                            assertEquals(EPERM, wasi.pathFilestatGet(memory, 3, FOLLOW, link, 0));
                            assertEquals(
                                    EPERM,
                                    wasi.pathFilestatSetTimes(
                                            3, FOLLOW, link, 0, 0, WasiFstFlags.MTIM));
                            assertEquals(EPERM, wasi.pathReadlink(memory, 3, secret, 0, 64, 128));
                        }
                        assertEquals(EPERM, open(wasi, 3, 0, "../outside/secret.txt"));
                        assertEquals(EPERM, wasi.pathLink(3, 0, "secret", 3, "hard"));

                        assertEquals(SUCCESS, wasi.pathSymlink("../outside/missing", 3, "gone"));
                        assertEquals(EEXIST, wasi.pathSymlink("x", 3, "gone"));
                        assertEquals(EEXIST, wasi.pathLink(3, 0, "file.txt", 3, "gone"));
                    }

                    assertEquals("secret", readString(outside.resolve("secret.txt")));
                    assertEquals(secretTime, getLastModifiedTime(outside.resolve("secret.txt")));
                    try (Stream<Path> entries = java.nio.file.Files.list(outside)) {
                        assertEquals(2, entries.count());
                    }
                });
    }

    @Test
    public void absoluteLinksAreFollowedInside(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    Path root = sandbox.toAbsolutePath();
                    createDirectory(sandbox.resolve("d"));
                    createDirectory(sandbox.resolve("sibling"));
                    writeString(sandbox.resolve("d/file.txt"), "inside");
                    writeString(sandbox.resolve("sibling/file.txt"), "sibling");
                    createSymbolicLink(sandbox.resolve("dir"), root.resolve("d"));
                    createSymbolicLink(sandbox.resolve("file"), root.resolve("d/file.txt"));
                    createSymbolicLink(sandbox.resolve("chain"), root.resolve("dir"));
                    createSymbolicLink(sandbox.resolve("itself"), root);
                    createSymbolicLink(sandbox.resolve("around"), root.resolve("d/../dir"));
                    createSymbolicLink(sandbox.resolve("out"), outside.toAbsolutePath());
                    createSymbolicLink(sandbox.resolve("up"), root.resolve("../outside"));
                    createSymbolicLink(sandbox.resolve("d/sibling"), root.resolve("sibling"));
                    createSymbolicLink(sandbox.resolve("d/same"), root.resolve("d/file.txt"));
                    createDirectory(sandbox.resolve("d/inner"));
                    createSymbolicLink(
                            sandbox.resolve("s"), sandbox.getFileSystem().getPath("d/inner"));
                    createSymbolicLink(sandbox.resolve("gone"), root.resolve("missing/../d"));
                    createSymbolicLink(sandbox.resolve("twisted"), root.resolve("s/../file.txt"));

                    try (var wasi = wasi(sandbox)) {
                        assertEquals(SUCCESS, open(wasi, 3, 0, "dir/file.txt"));
                        assertEquals(SUCCESS, open(wasi, 3, FOLLOW, "file"));
                        assertEquals(SUCCESS, open(wasi, 3, 0, "chain/file.txt"));
                        assertEquals(SUCCESS, open(wasi, 3, 0, "itself/d/file.txt"));
                        assertEquals(SUCCESS, open(wasi, 3, 0, "around/file.txt"));
                        assertEquals(SUCCESS, open(wasi, 3, 0, "d/sibling/file.txt"));
                        assertEquals(SUCCESS, wasi.pathFilestatGet(memory, 3, FOLLOW, "file", 0));
                        assertEquals(WasiFileType.REGULAR_FILE.value(), memory.read(16));
                        assertEquals(SUCCESS, wasi.pathCreateDirectory(3, "dir/created"));
                        // ".." applies to the name before it; Windows drops it from the link
                        if (readSymbolicLink(sandbox.resolve("gone"))
                                .equals(root.resolve("missing/../d"))) {
                            assertEquals(ENOENT, open(wasi, 3, 0, "gone/file.txt"));
                            assertEquals(SUCCESS, open(wasi, 3, FOLLOW, "twisted"));
                        }

                        // ".." after the walk started again cannot leave the directory either
                        assertEquals(EPERM, open(wasi, 3, 0, "itself/../outside/secret.txt"));
                        assertEquals(EPERM, open(wasi, 3, 0, "out/secret.txt"));
                        assertEquals(EPERM, open(wasi, 3, 0, "up/secret.txt"));
                        assertEquals(EPERM, wasi.pathCreateDirectory(3, "up/created"));

                        // a directory's descriptor is confined to that directory
                        int dirFd = openFd(wasi, "d", WasiOpenFlags.DIRECTORY);
                        assertEquals(SUCCESS, open(wasi, dirFd, FOLLOW, "same"));
                        assertEquals(EPERM, open(wasi, dirFd, 0, "sibling/file.txt"));
                        assertEquals(EPERM, open(wasi, dirFd, FOLLOW, "sibling"));

                        // a guest cannot create one: its paths are not host paths
                        assertEquals(
                                EPERM, wasi.pathSymlink(root.resolve("d").toString(), 3, "new"));
                    }

                    assertTrue(exists(sandbox.resolve("d/created")));
                    assertFalse(exists(outside.resolve("created")));
                });
    }

    @Test
    public void absoluteLinksMayNameTheRealDirectory(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    // the directory is mapped through a link in its parents: its configured
                    // path and its real path differ
                    Path real = sandbox.toRealPath();
                    Path via =
                            createSymbolicLink(
                                    sandbox.resolveSibling("via"),
                                    sandbox.toAbsolutePath().getParent());
                    Path configured = via.resolve("sandbox").toAbsolutePath();
                    writeString(sandbox.resolve("file.txt"), "inside");
                    createSymbolicLink(sandbox.resolve("real"), real.resolve("file.txt"));
                    createSymbolicLink(
                            sandbox.resolve("configured"), configured.resolve("file.txt"));
                    createSymbolicLink(
                            sandbox.resolve("out"), via.toAbsolutePath().resolve("outside"));

                    try (var wasi = wasi(via.resolve("sandbox"))) {
                        assertEquals(SUCCESS, open(wasi, 3, FOLLOW, "real"));
                        assertEquals(SUCCESS, open(wasi, 3, FOLLOW, "configured"));
                        assertEquals(EPERM, open(wasi, 3, 0, "out/secret.txt"));
                    }
                });
    }

    @Test
    public void deepSymlinksCannotLeadOutside(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    Path deep = createDirectories(sandbox.resolve("a/b/c/d"));
                    writeString(deep.resolve("f.txt"), "inside");
                    Path c = deep.getParent();
                    createSymbolicLink(c.resolve("up"), c.getFileSystem().getPath("../../../.."));
                    createSymbolicLink(c.resolve("abs"), outside.toAbsolutePath());
                    createSymbolicLink(c.resolve("back"), c.getFileSystem().getPath("../c"));
                    createSymbolicLink(
                            c.resolve("gone"),
                            c.getFileSystem().getPath("../../../../outside/created"));
                    createSymbolicLink(
                            sandbox.resolve("gone"),
                            sandbox.getFileSystem().getPath("../outside/created"));
                    FileTime secretTime = getLastModifiedTime(outside.resolve("secret.txt"));

                    try (var wasi = wasi(sandbox)) {
                        for (int follow : new int[] {0, FOLLOW}) {
                            assertEquals(
                                    EPERM, open(wasi, 3, follow, "a/b/c/up/outside/secret.txt"));
                            assertEquals(EPERM, open(wasi, 3, follow, "a/b/c/abs/secret.txt"));
                            assertEquals(SUCCESS, open(wasi, 3, follow, "a/b/c/back/d/f.txt"));
                            assertEquals(ENOTDIR, open(wasi, 3, follow, "a/b/c/d/f.txt/x/y"));
                        }
                        for (String gone : new String[] {"gone", "a/b/c/gone"}) {
                            assertEquals(
                                    EPERM,
                                    wasi.pathOpen(
                                            memory,
                                            3,
                                            FOLLOW,
                                            gone,
                                            WasiOpenFlags.CREAT,
                                            WasiRights.FD_WRITE,
                                            0,
                                            0,
                                            0),
                                    gone);
                        }
                        int created =
                                openFd(
                                        wasi,
                                        3,
                                        "a/b/c/d/new.txt",
                                        WasiOpenFlags.CREAT,
                                        WasiRights.FD_WRITE);
                        write(wasi, created, "new");
                    }

                    assertEquals("new", readString(deep.resolve("new.txt")));
                    assertUnchanged(outside, secretTime);
                });
    }

    @Test
    public void deepDescriptorsDoNotFollowReplacedNames(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    Path c = createDirectories(sandbox.resolve("a/b/c"));
                    createDirectory(c.resolve("d"));
                    writeString(c.resolve("d/secret.txt"), "inside");
                    FileTime secretTime = getLastModifiedTime(outside.resolve("secret.txt"));

                    try (var wasi = wasi(sandbox)) {
                        // the names now lead to the outside directory and its secret
                        int dirFd = openFd(wasi, "a/b/c/d", WasiOpenFlags.DIRECTORY);
                        int fileFd = openFd(wasi, "a/b/c/d/secret.txt", 0);
                        assertEquals(SUCCESS, wasi.pathRename(3, "a/b/c/d", 3, "a/b/c/moved"));
                        createSymbolicLink(
                                c.resolve("d"), c.getFileSystem().getPath("../../../../outside"));

                        assertNotFound(wasi, dirFd, true);
                        wasi.fdFilestatSetTimes(fileFd, 0, 0, WasiFstFlags.MTIM);
                    }

                    assertUnchanged(outside, secretTime);
                });
    }

    @Test
    public void descriptorsDoNotFollowReplacedNames(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    createDirectory(sandbox.resolve("d"));
                    writeString(sandbox.resolve("f.txt"), "file");
                    FileTime secretTime = getLastModifiedTime(outside.resolve("secret.txt"));

                    try (var wasi = wasi(sandbox)) {
                        int dirFd = openFd(wasi, "d", WasiOpenFlags.DIRECTORY);
                        int fileFd = openFd(wasi, "f.txt", 0);
                        assertEquals(SUCCESS, wasi.pathRename(3, "d", 3, "e"));
                        assertEquals(SUCCESS, wasi.pathRename(3, "f.txt", 3, "g"));
                        createSymbolicLink(
                                sandbox.resolve("d"),
                                sandbox.getFileSystem().getPath("../outside"));
                        createSymbolicLink(
                                sandbox.resolve("f.txt"),
                                sandbox.getFileSystem().getPath("../outside/secret.txt"));

                        assertEquals(ENOENT, open(wasi, dirFd, 0, "secret.txt"));
                        assertEquals(ENOENT, wasi.pathCreateDirectory(dirFd, "created"));
                        assertEquals(ENOENT, wasi.fdReaddir(memory, dirFd, 0, 64, 0, 128));
                        wasi.fdFilestatSetTimes(fileFd, 0, 0, WasiFstFlags.MTIM);
                    }

                    assertFalse(exists(outside.resolve("created")));
                    assertEquals(secretTime, getLastModifiedTime(outside.resolve("secret.txt")));
                });
    }

    @Test
    public void nestedPreopenDoesNotFollowReplacedRoot(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    createDirectory(sandbox.resolve("cache"));
                    FileTime secretTime = getLastModifiedTime(outside.resolve("secret.txt"));

                    try (var wasi = wasi(nested(sandbox, "cache"))) {
                        assertEquals(SUCCESS, wasi.pathRename(3, "cache", 3, "cache.old"));
                        assertEquals(SUCCESS, wasi.pathSymlink("../outside", 3, "cache"));
                        assertNotFound(wasi, 4, true);
                    }

                    assertUnchanged(outside, secretTime);
                });
    }

    @Test
    public void deeplyNestedPreopenDoesNotFollowReplacedNames(@TempDir Path tempDir)
            throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    createDirectories(sandbox.resolve("a/b"));
                    FileTime secretTime = getLastModifiedTime(outside.resolve("secret.txt"));

                    try (var wasi = wasi(nested(sandbox, "a/b"))) {
                        assertEquals(SUCCESS, wasi.pathRename(3, "a/b", 3, "a/b.old"));
                        assertEquals(SUCCESS, wasi.pathSymlink("../../outside", 3, "a/b"));
                        assertNotFound(wasi, 4, true);

                        assertEquals(SUCCESS, wasi.pathUnlinkFile(3, "a/b"));
                        assertEquals(SUCCESS, wasi.pathRename(3, "a/b.old", 3, "a/b"));
                        assertEquals(SUCCESS, wasi.fdFilestatGet(memory, 4, 0));

                        assertEquals(SUCCESS, wasi.pathRename(3, "a", 3, "a.old"));
                        assertEquals(SUCCESS, wasi.pathCreateDirectory(3, "x"));
                        assertEquals(SUCCESS, wasi.pathSymlink("../../outside", 3, "x/b"));
                        assertEquals(SUCCESS, wasi.pathSymlink("x", 3, "a"));
                        assertNotFound(wasi, 4, true);
                    }

                    assertUnchanged(outside, secretTime);
                });
    }

    @Test
    public void readOnlyNestedPreopenDoesNotFollowReplacedRoot(@TempDir Path tempDir)
            throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    createDirectory(sandbox.resolve("cache"));
                    var options =
                            WasiOptions.builder()
                                    .withDirectory("/sandbox", sandbox)
                                    .withReadOnlyDirectory("/cache", sandbox.resolve("cache"));

                    try (var wasi = wasi(options)) {
                        assertEquals(SUCCESS, wasi.pathRename(3, "cache", 3, "cache.old"));
                        assertEquals(SUCCESS, wasi.pathSymlink("../outside", 3, "cache"));
                        assertNotFound(wasi, 4, false);
                    }
                });
    }

    @Test
    public void missingNestedPreopenCannotBeALink(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    FileTime secretTime = getLastModifiedTime(outside.resolve("secret.txt"));

                    try (var wasi = wasi(nested(sandbox, "cache"))) {
                        assertEquals(SUCCESS, wasi.pathSymlink("../outside", 3, "cache"));
                        assertNotFound(wasi, 4, true);

                        // once created as a directory, it can be used
                        assertEquals(SUCCESS, wasi.pathUnlinkFile(3, "cache"));
                        assertEquals(SUCCESS, wasi.pathCreateDirectory(3, "cache"));
                        assertEquals(SUCCESS, wasi.pathCreateDirectory(4, "created"));
                    }

                    assertTrue(exists(sandbox.resolve("cache/created")));
                    assertUnchanged(outside, secretTime);
                });
    }

    @Test
    public void descriptorsUnderNestedPreopenDoNotFollowReplacedRoot(@TempDir Path tempDir)
            throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    createDirectory(sandbox.resolve("cache"));
                    writeString(sandbox.resolve("cache/secret.txt"), "cached");
                    FileTime secretTime = getLastModifiedTime(outside.resolve("secret.txt"));

                    try (var wasi = wasi(nested(sandbox, "cache"))) {
                        int dirFd = openFd(wasi, 4, ".", WasiOpenFlags.DIRECTORY);
                        // Windows cannot rename a directory while a file in it is open
                        int fileFd = windowsHost(sandbox) ? -1 : openFd(wasi, 4, "secret.txt", 0);
                        assertEquals(SUCCESS, wasi.pathRename(3, "cache", 3, "cache.old"));
                        assertEquals(SUCCESS, wasi.pathSymlink("../outside", 3, "cache"));

                        assertNotFound(wasi, dirFd, true);
                        if (fileFd >= 0) {
                            assertEquals(ENOENT, wasi.fdFilestatGet(memory, fileFd, 0));
                            assertEquals(
                                    ENOENT,
                                    wasi.fdFilestatSetTimes(fileFd, 0, 0, WasiFstFlags.MTIM));
                        }
                    }

                    assertUnchanged(outside, secretTime);
                });
    }

    @Test
    public void preopenReachedThroughAnotherKeepsItsDirectory(@TempDir Path tempDir)
            throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    // the inner directory lies elsewhere, but its path goes through the outer one
                    Path elsewhere = createDirectory(sandbox.resolveSibling("elsewhere"));
                    createDirectory(elsewhere.resolve("cache"));
                    createSymbolicLink(sandbox.resolve("link"), elsewhere.toAbsolutePath());
                    FileTime secretTime = getLastModifiedTime(outside.resolve("secret.txt"));

                    try (var wasi = wasi(nested(sandbox, "link/cache"))) {
                        assertEquals(SUCCESS, wasi.pathSymlink("../outside", 3, "cache"));
                        assertEquals(SUCCESS, wasi.pathRename(3, "link", 3, "link.old"));
                        assertEquals(SUCCESS, wasi.pathSymlink(".", 3, "link"));
                        assertEquals(ENOENT, open(wasi, 4, 0, "secret.txt"));
                        assertEquals(SUCCESS, wasi.pathCreateDirectory(4, "created"));
                    }

                    assertTrue(exists(elsewhere.resolve("cache/created")));
                    assertUnchanged(outside, secretTime);
                });
    }

    @Test
    public void preopenReachedThroughItselfKeepsItsDirectory(@TempDir Path tempDir)
            throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    // Windows drops ".." before it follows links
                    if (windowsHost(sandbox)) {
                        return;
                    }
                    createDirectory(sandbox.resolve("sub"));
                    createSymbolicLink(
                            sandbox.resolve("link"), sandbox.getFileSystem().getPath("sub"));
                    FileTime secretTime = getLastModifiedTime(outside.resolve("secret.txt"));

                    try (var wasi = wasi(sandbox.resolve("link/.."))) {
                        assertEquals(SUCCESS, wasi.pathSymlink("../outside", 3, "replacement"));
                        assertEquals(SUCCESS, wasi.pathRename(3, "replacement", 3, "link"));
                        assertEquals(ENOENT, open(wasi, 3, 0, "outside/secret.txt"));
                        assertEquals(SUCCESS, wasi.pathCreateDirectory(3, "created"));
                    }

                    assertTrue(exists(sandbox.resolve("created")));
                    assertUnchanged(outside, secretTime);
                });
    }

    @Test
    public void symlinkedNestedPreopenDoesNotFollowReplacedRoot(@TempDir Path tempDir)
            throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    Path root = sandbox.toAbsolutePath();
                    createDirectory(sandbox.resolve("cache"));
                    Path link = createSymbolicLink(sandbox.resolveSibling("link"), root);
                    Path existing =
                            createSymbolicLink(
                                    sandbox.resolveSibling("existing"), root.resolve("cache"));
                    Path missing =
                            createSymbolicLink(
                                    sandbox.resolveSibling("missing"), root.resolve("later"));
                    FileTime secretTime = getLastModifiedTime(outside.resolve("secret.txt"));

                    for (Path inner : new Path[] {link.resolve("cache"), existing, missing}) {
                        var options =
                                WasiOptions.builder()
                                        .withDirectory("/sandbox", sandbox)
                                        .withDirectory("/cache", inner);
                        try (var wasi = wasi(options)) {
                            assertEquals(SUCCESS, wasi.pathRename(3, "cache", 3, "cache.old"));
                            assertEquals(SUCCESS, wasi.pathSymlink("../outside", 3, "cache"));
                            assertEquals(SUCCESS, wasi.pathSymlink("../outside", 3, "later"));
                            assertNotFound(wasi, 4, true);

                            assertEquals(SUCCESS, wasi.pathUnlinkFile(3, "cache"));
                            assertEquals(SUCCESS, wasi.pathUnlinkFile(3, "later"));
                            assertEquals(SUCCESS, wasi.pathRename(3, "cache.old", 3, "cache"));
                        }
                    }

                    assertUnchanged(outside, secretTime);
                });
    }

    @Test
    public void nestedPreopensWork(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    Path root = sandbox.toAbsolutePath();
                    createDirectory(sandbox.resolve("cache"));
                    writeString(sandbox.resolve("file.txt"), "outer");
                    createSymbolicLink(sandbox.resolve("cache/inner"), root.resolve("cache/g"));
                    createSymbolicLink(sandbox.resolve("cache/outer"), root.resolve("file.txt"));

                    try (var wasi = wasi(nested(sandbox, "cache"))) {
                        int out =
                                openFd(
                                        wasi,
                                        3,
                                        "cache/f",
                                        WasiOpenFlags.CREAT,
                                        WasiRights.FD_WRITE);
                        write(wasi, out, "shared");
                        int in = openFd(wasi, 4, "f", 0);
                        assertEquals("shared", read(wasi, in));

                        openFd(wasi, 4, ".", WasiOpenFlags.DIRECTORY);
                        assertEquals(SUCCESS, wasi.fdPrestatDirName(memory, 4, DATA, 6));
                        assertEquals("/cache", new String(memory.readBytes(DATA, 6), UTF_8));

                        assertEquals(SUCCESS, wasi.pathRename(4, "f", 4, "g"));
                        assertEquals(SUCCESS, open(wasi, 4, FOLLOW, "inner"));
                        assertEquals(EBUSY, wasi.pathRename(4, ".", 4, "h"));
                        assertEquals(EINVAL, wasi.pathRemoveDirectory(4, "."));
                        assertEquals(EPERM, open(wasi, 4, 0, "../file.txt"));
                        // absolute links are still followed only below the inner directory
                        assertEquals(EPERM, open(wasi, 4, FOLLOW, "outer"));
                        assertEquals(SUCCESS, open(wasi, 3, FOLLOW, "cache/outer"));
                    }

                    assertEquals("shared", readString(sandbox.resolve("cache/g")));
                });
    }

    @Test
    public void nestedPreopensKeepTheirOwnReadOnlyFlag(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    createDirectory(sandbox.resolve("cache"));
                    var readOnlyInner =
                            WasiOptions.builder()
                                    .withDirectory("/sandbox", sandbox)
                                    .withReadOnlyDirectory("/cache", sandbox.resolve("cache"));
                    try (var wasi = wasi(readOnlyInner)) {
                        assertEquals(EPERM, wasi.pathCreateDirectory(4, "a"));
                        assertEquals(SUCCESS, wasi.pathCreateDirectory(3, "cache/b"));
                    }

                    var readOnlyOuter =
                            WasiOptions.builder()
                                    .withReadOnlyDirectory("/sandbox", sandbox)
                                    .withDirectory("/cache", sandbox.resolve("cache"));
                    try (var wasi = wasi(readOnlyOuter)) {
                        assertEquals(EPERM, wasi.pathCreateDirectory(3, "cache/c"));
                        assertEquals(SUCCESS, wasi.pathCreateDirectory(4, "d"));
                    }

                    assertFalse(exists(sandbox.resolve("cache/a")));
                    assertTrue(exists(sandbox.resolve("cache/b")));
                    assertFalse(exists(sandbox.resolve("cache/c")));
                    assertTrue(exists(sandbox.resolve("cache/d")));
                });
    }

    @Test
    public void sameDirectoryMappedTwice(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    var options =
                            WasiOptions.builder()
                                    .withDirectory("/a", sandbox)
                                    .withDirectory("/b", sandbox);
                    try (var wasi = wasi(options)) {
                        int out = openFd(wasi, 3, "f", WasiOpenFlags.CREAT, WasiRights.FD_WRITE);
                        write(wasi, out, "shared");
                        assertEquals("shared", read(wasi, openFd(wasi, 4, "f", 0)));
                        assertEquals(EBUSY, wasi.pathRename(4, ".", 3, "g"));
                        assertEquals(EPERM, open(wasi, 4, 0, "../outside/secret.txt"));
                    }
                });
    }

    @Test
    public void preopenedSymlinkIsADirectory(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    Path link =
                            createSymbolicLink(
                                    sandbox.resolveSibling("link"), sandbox.toAbsolutePath());
                    try (var wasi = wasi(link)) {
                        assertEquals(SUCCESS, wasi.fdFilestatGet(memory, 3, 0));
                        assertEquals(WasiFileType.DIRECTORY.value(), memory.read(16));
                        assertEquals(SUCCESS, wasi.pathFilestatGet(memory, 3, 0, ".", 0));
                        assertEquals(WasiFileType.DIRECTORY.value(), memory.read(16));
                        openFd(wasi, ".", WasiOpenFlags.DIRECTORY);
                    }
                });
    }

    @Test
    public void invalidUtf8PathsAreRejected(@TempDir Path tempDir) throws IOException {
        onBothFileSystems(
                tempDir,
                (sandbox, outside) -> {
                    int eilseq = WasiErrno.EILSEQ.value();
                    try (var wasi = wasi(sandbox)) {
                        assertEquals(eilseq, wasi.pathCreateDirectory(3, "\uFFFD"));
                        assertEquals(eilseq, wasi.pathSymlink("\uFFFD", 3, "link"));
                        assertEquals(eilseq, wasi.pathReadlink(memory, 3, "\uFFFD", 0, 0, 128));
                    }
                });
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
        Path sandbox = createDirectory(base.resolve("sandbox"));
        Path outside = createDirectory(base.resolve("outside"));
        writeString(outside.resolve("secret.txt"), "secret");
        body.run(sandbox, outside);
    }

    private static boolean windowsHost(Path path) {
        return WINDOWS && path.getFileSystem() == FileSystems.getDefault();
    }

    private int open(WasiPreview1 wasi, int dirFd, int lookupFlags, String path) {
        return wasi.pathOpen(memory, dirFd, lookupFlags, path, 0, WasiRights.FD_READ, 0, 0, 0);
    }

    private int openFd(WasiPreview1 wasi, String path, int openFlags) {
        return openFd(wasi, 3, path, openFlags);
    }

    private int openFd(WasiPreview1 wasi, int dirFd, String path, int openFlags) {
        return openFd(wasi, dirFd, path, openFlags, WasiRights.FD_READ);
    }

    private int openFd(WasiPreview1 wasi, int dirFd, String path, int openFlags, long rights) {
        assertEquals(SUCCESS, wasi.pathOpen(memory, dirFd, 0, path, openFlags, rights, 0, 0, 0));
        return memory.readInt(0);
    }

    private void write(WasiPreview1 wasi, int fd, String data) {
        byte[] bytes = data.getBytes(UTF_8);
        memory.write(DATA, bytes);
        memory.writeI32(IOVS, DATA);
        memory.writeI32(IOVS + 4, bytes.length);
        assertEquals(SUCCESS, wasi.fdWrite(memory, fd, IOVS, 1, COUNT_PTR));
    }

    private String read(WasiPreview1 wasi, int fd) {
        memory.writeI32(IOVS, DATA);
        memory.writeI32(IOVS + 4, 64);
        assertEquals(SUCCESS, wasi.fdRead(memory, fd, IOVS, 1, COUNT_PTR));
        return new String(memory.readBytes(DATA, memory.readInt(COUNT_PTR)), UTF_8);
    }

    // a directory descriptor whose directory was replaced by a link to outside
    private void assertNotFound(WasiPreview1 wasi, int fd, boolean writable) {
        assertEquals(ENOENT, open(wasi, fd, 0, "secret.txt"));
        assertEquals(ENOENT, wasi.fdReaddir(memory, fd, 0, 64, 0, 128));
        assertEquals(ENOENT, wasi.pathFilestatGet(memory, fd, 0, "secret.txt", 0));
        assertEquals(ENOENT, wasi.fdFilestatGet(memory, fd, 0));
        if (writable) {
            assertEquals(
                    ENOENT,
                    wasi.pathFilestatSetTimes(fd, 0, "secret.txt", 0, 0, WasiFstFlags.MTIM));
            assertEquals(ENOENT, wasi.pathCreateDirectory(fd, "created"));
            assertEquals(ENOENT, wasi.pathUnlinkFile(fd, "secret.txt"));
        }
    }

    private static void assertUnchanged(Path outside, FileTime secretTime) throws IOException {
        assertEquals("secret", readString(outside.resolve("secret.txt")));
        assertEquals(secretTime, getLastModifiedTime(outside.resolve("secret.txt")));
        try (Stream<Path> entries = java.nio.file.Files.list(outside)) {
            assertEquals(1, entries.count());
        }
    }

    // the outer directory is fd 3 and the inner one fd 4
    private static WasiOptions.Builder nested(Path sandbox, String inner) {
        return WasiOptions.builder()
                .withDirectory("/sandbox", sandbox)
                .withDirectory("/cache", sandbox.resolve(inner));
    }

    private static WasiPreview1 wasi(Path directory) {
        return wasi(WasiOptions.builder().withDirectory("/sandbox", directory));
    }

    private static WasiPreview1 wasi(WasiOptions.Builder options) {
        return WasiPreview1.builder().withOptions(options.build()).build();
    }
}
