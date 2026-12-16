package run.endive.wasi;

import static java.util.Collections.unmodifiableMap;
import static java.util.Collections.unmodifiableSet;
import static java.util.Objects.requireNonNull;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

public final class WasiOptions {
    private final Random random;
    private final Clock clock;
    private final OutputStream stdout;
    private final OutputStream stderr;
    private final InputStream stdin;
    private final boolean stdinIsTty;
    private final boolean stdoutIsTty;
    private final boolean stderrIsTty;
    private final List<String> arguments;
    private final Map<String, String> environment;
    private final Map<String, Path> directories;
    private final Set<String> readOnlyDirectories;
    private final Set<String> trustedDirectories;
    private final boolean throwOnExit0;

    public static Builder builder() {
        return new Builder();
    }

    private WasiOptions(
            Random random,
            Clock clock,
            OutputStream stdout,
            OutputStream stderr,
            InputStream stdin,
            boolean stdinIsTty,
            boolean stdoutIsTty,
            boolean stderrIsTty,
            List<String> arguments,
            Map<String, String> environment,
            Map<String, Path> directories,
            Set<String> readOnlyDirectories,
            Set<String> trustedDirectories,
            boolean throwOnExit0) {
        this.random = requireNonNull(random);
        this.clock = requireNonNull(clock);
        this.stdout = requireNonNull(stdout);
        this.stderr = requireNonNull(stderr);
        this.stdin = requireNonNull(stdin);
        this.stdinIsTty = stdinIsTty;
        this.stdoutIsTty = stdoutIsTty;
        this.stderrIsTty = stderrIsTty;
        this.arguments = List.copyOf(arguments);
        this.environment = unmodifiableMap(new LinkedHashMap<>(environment));
        this.directories = unmodifiableMap(new LinkedHashMap<>(directories));
        this.readOnlyDirectories = unmodifiableSet(new LinkedHashSet<>(readOnlyDirectories));
        this.trustedDirectories = unmodifiableSet(new LinkedHashSet<>(trustedDirectories));
        this.throwOnExit0 = throwOnExit0;
    }

    public Random random() {
        return random;
    }

    public Clock clock() {
        return clock;
    }

    public OutputStream stdout() {
        return stdout;
    }

    public OutputStream stderr() {
        return stderr;
    }

    public InputStream stdin() {
        return stdin;
    }

    public boolean stdinIsTty() {
        return stdinIsTty;
    }

    public boolean stdoutIsTty() {
        return stdoutIsTty;
    }

    public boolean stderrIsTty() {
        return stderrIsTty;
    }

    public List<String> arguments() {
        return arguments;
    }

    public Map<String, String> environment() {
        return environment;
    }

    public Map<String, Path> directories() {
        return directories;
    }

    /** The guest names of the directories mapped read-only. */
    Set<String> readOnlyDirectories() {
        return readOnlyDirectories;
    }

    /** The guest names of the directories whose file system confines the guest. */
    Set<String> trustedDirectories() {
        return trustedDirectories;
    }

    public boolean throwOnExit0() {
        return throwOnExit0;
    }

    public static final class Builder {
        // ThreadLocalRandom is correctly substituted in graal native-image:
        // https://github.com/oracle/graal/blob/f63ba1767a34d9a4e9d747d077d684f20f4d934d/substratevm/src/com.oracle.svm.core/src/com/oracle/svm/core/jdk/ThreadLocalRandomAccessors.java#L38
        private Random random = ThreadLocalRandom.current();
        private Clock clock = Clock.systemUTC();
        private OutputStream stdout = IO.nullOutputStream();
        private OutputStream stderr = IO.nullOutputStream();
        private InputStream stdin = IO.nullInputStream();
        private boolean stdinIsTty = true;
        private boolean stdoutIsTty = true;
        private boolean stderrIsTty = true;
        private List<String> arguments = List.of();
        private final Map<String, String> environment = new LinkedHashMap<>();
        private final Map<String, Path> directories = new LinkedHashMap<>();
        private final Set<String> readOnlyDirectories = new LinkedHashSet<>();
        private final Set<String> trustedDirectories = new LinkedHashSet<>();
        private boolean throwOnExit0 = true;

        private Builder() {}

        public Builder withRandom(Random random) {
            this.random = random;
            return this;
        }

        public Builder withClock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public Builder withStdout(OutputStream stdout) {
            this.stdout = stdout;
            return this;
        }

        public Builder withStdout(OutputStream stdout, boolean isTty) {
            this.stdout = stdout;
            this.stdoutIsTty = isTty;
            return this;
        }

        public Builder withStderr(OutputStream stderr) {
            this.stderr = stderr;
            return this;
        }

        public Builder withStderr(OutputStream stderr, boolean isTty) {
            this.stderr = stderr;
            this.stderrIsTty = isTty;
            return this;
        }

        public Builder withStdin(InputStream stdin) {
            this.stdin = stdin;
            return this;
        }

        public Builder withStdin(InputStream stdin, boolean isTty) {
            this.stdin = stdin;
            this.stdinIsTty = isTty;
            return this;
        }

        /**
         * Inherits {@code System.in}, {@code System.out} and {@code System.err}.
         */
        public Builder inheritSystemStreams() {
            this.stdout = System.out;
            this.stdin = System.in;
            this.stderr = System.err;
            return this;
        }

        /**
         * @deprecated renamed to {@link #inheritSystemStreams()}
         */
        @Deprecated
        @SuppressWarnings("InlineMeSuggester")
        public Builder inheritSystem() {
            return inheritSystemStreams();
        }

        public Builder withArguments(List<String> arguments) {
            this.arguments = List.copyOf(arguments);
            return this;
        }

        public Builder withEnvironment(String name, String value) {
            this.environment.put(name, value);
            return this;
        }

        public Builder withDirectory(String guest, Path host) {
            this.directories.put(guest, host);
            this.readOnlyDirectories.remove(guest);
            this.trustedDirectories.remove(guest);
            return this;
        }

        /** Maps a host directory the guest can read but not change. */
        public Builder withReadOnlyDirectory(String guest, Path host) {
            this.directories.put(guest, host);
            this.readOnlyDirectories.add(guest);
            return this;
        }

        /**
         * Maps a directory on a file system that confines the guest by itself, such as one created
         * for this guest alone. Guest paths under it are resolved by their names, without checking
         * symbolic links: the file system follows them wherever they lead, and the guest cannot
         * create any. The default file system cannot be trusted, and every other directory mapped
         * from the same file system must be trusted too. Use {@link #withReadOnlyDirectory} as well
         * to also keep the guest from changing it.
         */
        public Builder withTrustedDirectory(String guest, Path host) {
            this.directories.put(guest, host);
            this.trustedDirectories.add(guest);
            return this;
        }

        public Builder withThrowOnExit0(boolean throwOnExit0) {
            this.throwOnExit0 = throwOnExit0;
            return this;
        }

        public WasiOptions build() {
            for (String guest : trustedDirectories) {
                FileSystem fileSystem = directories.get(guest).getFileSystem();
                if (fileSystem == FileSystems.getDefault()) {
                    throw new IllegalArgumentException(
                            "A trusted directory cannot be on the default file system: " + guest);
                }
                for (var entry : directories.entrySet()) {
                    if (!trustedDirectories.contains(entry.getKey())
                            && entry.getValue().getFileSystem().equals(fileSystem)) {
                        throw new IllegalArgumentException(
                                "A trusted directory cannot share its file system with one that is"
                                        + " not trusted: "
                                        + guest
                                        + ", "
                                        + entry.getKey());
                    }
                }
            }
            return new WasiOptions(
                    random,
                    clock,
                    stdout,
                    stderr,
                    stdin,
                    stdinIsTty,
                    stdoutIsTty,
                    stderrIsTty,
                    arguments,
                    environment,
                    directories,
                    readOnlyDirectories,
                    trustedDirectories,
                    throwOnExit0);
        }
    }
}
