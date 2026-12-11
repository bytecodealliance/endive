package run.endive.wasi;

import static java.nio.file.Files.createDirectory;
import static java.nio.file.Files.createSymbolicLink;
import static java.nio.file.Files.exists;
import static java.nio.file.Files.writeString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.roastedroot.zerofs.Configuration;
import io.roastedroot.zerofs.ZeroFs;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import run.endive.runtime.ByteBufferMemory;
import run.endive.wasm.types.MemoryLimits;

@Timeout(10)
public class WasiTrustedDirectoryTest {
    private static final int SUCCESS = WasiErrno.ESUCCESS.value();
    private static final int EPERM = WasiErrno.EPERM.value();
    private static final int FD_PTR = 0;
    private static final int STAT_BUF = 1000;

    private final ByteBufferMemory memory = new ByteBufferMemory(new MemoryLimits(1));

    interface Body {
        void run(Path sandbox) throws IOException;
    }

    @Test
    public void linksAreLeftToTheFileSystem() throws IOException {
        onZeroFs(
                sandbox -> {
                    try (var wasi = trusted(sandbox)) {
                        int file = openFd(wasi, 3, "out/secret.txt", 0);
                        assertEquals(SUCCESS, wasi.fdFilestatGet(memory, file, STAT_BUF));
                        assertEquals(6, memory.readLong(STAT_BUF + 32));

                        // descriptors opened under it are trusted too
                        int dir = openFd(wasi, 3, "d", WasiOpenFlags.DIRECTORY);
                        assertEquals(SUCCESS, open(wasi, dir, "up/secret.txt"));
                        assertEquals(SUCCESS, wasi.fdFilestatGet(memory, dir, STAT_BUF));
                    }
                    try (var wasi =
                            wasi(WasiOptions.builder().withDirectory("/sandbox", sandbox))) {
                        assertEquals(EPERM, open(wasi, 3, "out/secret.txt"));
                    }
                });
    }

    @Test
    public void namesCannotLeaveTheDirectory() throws IOException {
        onZeroFs(
                sandbox -> {
                    try (var wasi = trusted(sandbox)) {
                        assertEquals(EPERM, open(wasi, 3, "../outside/secret.txt"));
                        assertEquals(EPERM, open(wasi, 3, "/base/outside/secret.txt"));
                        assertEquals(SUCCESS, open(wasi, 3, "d/../file.txt"));

                        int dir = openFd(wasi, 3, "d", WasiOpenFlags.DIRECTORY);
                        assertEquals(EPERM, open(wasi, dir, "../file.txt"));
                    }
                });
    }

    @Test
    public void guestCannotCreateLinks() throws IOException {
        onZeroFs(
                sandbox -> {
                    try (var wasi = trusted(sandbox)) {
                        assertEquals(EPERM, wasi.pathSymlink("file.txt", 3, "link"));
                    }
                    assertFalse(exists(sandbox.resolve("link"), LinkOption.NOFOLLOW_LINKS));
                });
    }

    @Test
    public void combinesWithReadOnly() throws IOException {
        onZeroFs(
                sandbox -> {
                    var options =
                            WasiOptions.builder()
                                    .withTrustedDirectory("/sandbox", sandbox)
                                    .withReadOnlyDirectory("/sandbox", sandbox);
                    try (var wasi = wasi(options)) {
                        assertEquals(SUCCESS, open(wasi, 3, "out/secret.txt"));
                        assertEquals(EPERM, wasi.pathCreateDirectory(3, "created"));
                    }

                    // a plain mapping replaces both
                    options.withDirectory("/sandbox", sandbox);
                    try (var wasi = wasi(options)) {
                        assertEquals(EPERM, open(wasi, 3, "out/secret.txt"));
                        assertEquals(SUCCESS, wasi.pathCreateDirectory(3, "created"));
                    }
                });
    }

    @Test
    public void defaultFileSystemCannotBeTrusted(@TempDir Path tempDir) {
        var options = WasiOptions.builder().withTrustedDirectory("/data", tempDir);
        assertThrows(IllegalArgumentException.class, options::build);
    }

    @Test
    public void otherDirectoriesOnTheFileSystemMustBeTrusted(@TempDir Path tempDir)
            throws IOException {
        onZeroFs(
                sandbox -> {
                    Path other = sandbox.resolveSibling("outside");
                    var plain =
                            WasiOptions.builder()
                                    .withTrustedDirectory("/sandbox", sandbox)
                                    .withDirectory("/other", other);
                    assertThrows(IllegalArgumentException.class, plain::build);
                    var readOnly =
                            WasiOptions.builder()
                                    .withTrustedDirectory("/sandbox", sandbox)
                                    .withReadOnlyDirectory("/other", other);
                    assertThrows(IllegalArgumentException.class, readOnly::build);

                    WasiOptions.builder()
                            .withTrustedDirectory("/sandbox", sandbox)
                            .withTrustedDirectory("/other", other)
                            .build();
                    WasiOptions.builder()
                            .withTrustedDirectory("/sandbox", sandbox)
                            .withDirectory("/host", tempDir)
                            .build();
                });
    }

    @Test
    public void nestedTrustedDirectories() throws IOException {
        onZeroFs(
                sandbox -> {
                    var options =
                            WasiOptions.builder()
                                    .withTrustedDirectory("/sandbox", sandbox)
                                    .withTrustedDirectory("/d", sandbox.resolve("d"));
                    try (var wasi = wasi(options)) {
                        assertEquals(SUCCESS, open(wasi, 4, "up/secret.txt"));
                        assertEquals(EPERM, open(wasi, 4, "../file.txt"));
                        assertEquals(SUCCESS, wasi.pathCreateDirectory(4, "created"));
                    }
                    assertTrue(exists(sandbox.resolve("d/created")));
                });
    }

    private static void onZeroFs(Body body) throws IOException {
        try (FileSystem fs =
                ZeroFs.newFileSystem(
                        Configuration.unix().toBuilder().setAttributeViews("unix").build())) {
            Path base = createDirectory(fs.getPath("/base"));
            Path outside = createDirectory(base.resolve("outside"));
            writeString(outside.resolve("secret.txt"), "secret");

            Path sandbox = createDirectory(base.resolve("sandbox"));
            writeString(sandbox.resolve("file.txt"), "inside");
            createDirectory(sandbox.resolve("d"));
            // links made by the host, leading out of the sandbox
            createSymbolicLink(sandbox.resolve("out"), outside);
            createSymbolicLink(sandbox.resolve("d/up"), fs.getPath("../../outside"));
            body.run(sandbox);
        }
    }

    private static WasiPreview1 trusted(Path sandbox) {
        return wasi(WasiOptions.builder().withTrustedDirectory("/sandbox", sandbox));
    }

    private static WasiPreview1 wasi(WasiOptions.Builder options) {
        return WasiPreview1.builder().withOptions(options.build()).build();
    }

    private int open(WasiPreview1 wasi, int dirFd, String path) {
        return wasi.pathOpen(memory, dirFd, 0, path, 0, WasiRights.FD_READ, 0, 0, FD_PTR);
    }

    private int openFd(WasiPreview1 wasi, int dirFd, String path, int openFlags) {
        assertEquals(
                SUCCESS,
                wasi.pathOpen(memory, dirFd, 0, path, openFlags, WasiRights.FD_READ, 0, 0, FD_PTR));
        return memory.readInt(FD_PTR);
    }
}
