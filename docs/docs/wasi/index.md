---
sidebar_position: 50
sidebar_label: WASI P1
title: WASI Preview 1
---
<!--
```java
//DEPS run.endive:wasi:999-SNAPSHOT
//DEPS com.google.jimfs:jimfs:1.3.0
//DEPS run.endive:docs-lib:999-SNAPSHOT
```
-->

The **W**eb**A**ssembly **S**ystem **I**nterface is a suite of host functions that a Wasm module can import
to provide system-level capabilities, such as:

* stdin / stdout / stderr
* environment variables
* command line arguments
* system clock
* random number generation
* basic reading and writing of files (through use of a virtual file system)

All such capabilities are virtualized; i.e., the _guest_ will not have direct
access to the corresponding _host_ resources, but they will be mediated by the WASI layer,
which can be configured to limit their surface.

:::warning[Security Consideration]
Guest paths, including `..` and symbolic links, are resolved inside the mapped directories. Concurrent changes to those directories (from other instances, threads or processes) are not supported: for untrusted guests use a virtual file system (for example [ZeroFs](https://github.com/roastedroot/zerofs) or [Jimfs](https://github.com/google/jimfs)) holding a copy of the data they need. See [Security Best Practices](/docs/security/best-practices).
:::

Add the dependency to your build:

```xml
<dependency>
  <groupId>run.endive</groupId>
  <artifactId>wasi</artifactId>
  <version>${endive.version}</version>
</dependency>
```

## Usage

As a host who is running Wasm modules, WASI is just a collection of imports that you need to provide
to a wasi-compiled module when instantiating it. You'll also need to configure some options for how
these functions behave and what the module can and cannot do.

Remember that you have full control over those functions, you can use just part of provided implementation or swap in specific implementations to better control what is being executed.

### Instantiation

In order to instantiate a WASI module you need an instance of `WasiPreview1`. 

For instance, download the following example from the link or with curl:

```bash
curl https://raw.githubusercontent.com/bytecodealliance/endive/main/wasm-corpus/src/main/resources/compiled/hello-wasi.wat.wasm > hello-wasi.wasm
```

<!--
```java
docs.FileOps.copyFromWasmCorpus("hello-wasi.wat.wasm", "hello-wasi.wasm");
```
-->

```java
import run.endive.wasi.WasiOptions;
import run.endive.wasi.WasiPreview1;
import run.endive.wasm.Parser;
import run.endive.runtime.Store;

import java.io.File;

// let's just use the default options for now
var options = WasiOptions.builder().build();
// create our instance of wasip1
var wasi = WasiPreview1.builder().withOptions(options).build();
// create the module and connect the host functions
var store = new Store().addFunction(wasi.toHostFunctions());
// instantiate and execute the main entry point
store.instantiate("hello-wasi", Parser.parse(new File("hello-wasi.wasm")));
```

:::note
Notice that we don't explicitly execute the module. The module will run when you instantiate it. This
is part of the WASI spec. A WASI module will implicitly call [`_start`](https://webassembly.github.io/spec/core/syntax/modules.html#start-function). To learn more [read this blog post](https://dylibso.com/blog/wasi-command-reactor/).
:::

### stdin, stdout, and stderr

To start with, you want to orchestrate stdin, stdout, and stderr of the module.
Often, this is the way you communicate with basic WASI-enabled modules by way of the [command pattern](https://dylibso.com/blog/wasi-command-reactor/).
In order to make it easy to manipulate these streams, we expose stdin as an [InputStream](https://docs.oracle.com/javase/8/docs/api/java/io/InputStream.html)
and stdout/stderr as an [OutputStream](https://docs.oracle.com/javase/8/docs/api/java/io/OutputStream.html).

Download from the link or with curl:

```bash
curl https://raw.githubusercontent.com/bytecodealliance/endive/main/wasm-corpus/src/main/resources/compiled/greet-wasi.rs.wasm > greet-wasi.wasm
```

<!--
```java
docs.FileOps.copyFromWasmCorpus("greet-wasi.rs.wasm", "greet-wasi.wasm");
```
-->

```java
// Let's create a fake stdin stream with the bytes "Endive"
var fakeStdin = new ByteArrayInputStream("Endive".getBytes());
// We will create two output streams to capture stdout and stderr
var fakeStdout = new ByteArrayOutputStream();
var fakeStderr = new ByteArrayOutputStream();
// now pass those to our wasi options builder
var wasiOpts = WasiOptions.builder().withStdout(fakeStdout).withStderr(fakeStderr).withStdin(fakeStdin).build();

var wasi = WasiPreview1.builder().withOptions(wasiOpts).build();

// greet-wasi is a rust program that greets the string passed in stdin
var store = new Store().addFunction(wasi.toHostFunctions());
// instantiating will execute the module if it's a WASI command-pattern module
store.instantiate("greet-wasi", Parser.parse(new File("greet-wasi.wasm")));


// check that we output the greeting
assert(fakeStdout.toString().equals("Hello, Endive!"));
// there should be no bytes in stderr!
assert(fakeStderr.toString().equals(""));
```

<!--
```java
docs.FileOps.writeResult("docs/wasi", "index.md.result", fakeStdout.toString() + fakeStderr.toString());
```
-->

Notice that it is always possible to connect standard output, standard input and standard error to the system's real streams. 
For instance, you would write:

```java
var wasi = WasiOptions.builder().withStdout(System.out).withStderr(System.err).withStdin(System.in).build();
```

a convenient shorthand for doing the same is:

```java
var wasi = WasiOptions.builder().inheritSystemStreams().build()
```

## Arguments

Especially when using CLIs, it's useful to provide command line arguments to the Wasm Module.

You can do that by using:

```java
var wasi = WasiOptions.builder().withArguments(List.of("executable-name", "--more", "--options")).build();
```

## Environment variables

To expose environment variables to your WASI module you can list them in the options:

```java
var wasi = WasiOptions.builder().
    withEnvironment("ENV_ONE_KEY", "my-one-key-value").
    withEnvironment("ENV_TWO_KEY", "my-two-key-value").
    build();
```

## Disk

The guest only reaches the directories you map. Paths are resolved one name at a time, symbolic links are followed only inside the directory a path starts from, and a path leading outside of it fails with `EPERM`. The example uses [Google's Jimfs](https://github.com/google/jimfs):

<!--
```java
new File("my-source").mkdirs();
```
-->

```java
import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;

try (FileSystem fs = Jimfs.newFileSystem(Configuration.unix().toBuilder().setAttributeViews("unix").build())) {
    Path source = Path.of("my-source");
    Path target = fs.getPath("my-source");
    run.endive.wasi.Files.copyDirectory(source, target);

    var wasi = WasiOptions.builder().withDirectory(target.toString(), target).build();

    // ...
}
```

Use `withReadOnlyDirectory` to map a directory the guest can read and list but not change. Every call that would change something under it (create, write, rename, etc.) fails with `EPERM`. Keep read-only and writable mappings on separate host trees, because a read-only mapping only guards paths reached through it.

<!--
```java
new File("data").mkdirs();
new File("lib").mkdirs();
```
-->

```java
var wasi = WasiOptions.builder().
    withDirectory("/data", Path.of("data")).
    withReadOnlyDirectory("/lib", Path.of("lib")).
    build();
```

Use `withTrustedDirectory` for a directory on a file system that confines the guest by itself, such as an in-memory file system created for that guest alone, or one without symbolic links. Guest paths under it are resolved by their names, without reading the file system for each name: `..` still cannot leave the directory, but symbolic links are followed by the file system wherever they lead, and the guest cannot create any (`EPERM`). The default file system cannot be trusted, and every other directory mapped from the same file system must be trusted too. Combine it with `withReadOnlyDirectory` to also keep the guest from changing the directory.

## Supported functions

If your module calls a WASI function that we don't support, or uses a feature that we don't support, we will throw a `WasmRuntimeException`.

For the most up-to-date info, and to see what specific functions we support, see the [WasiPreview1.java](https://github.com/bytecodealliance/endive/blob/main/wasi/src/main/java/run/endive/wasi/WasiPreview1.java) and the following table:


| WASI Function           | Supported  | Notes                                                                     |
|-------------------------|------------|---------------------------------------------------------------------------|
| args_get                | ✅         |                                                                           |
| args_sizes_get          | ✅         |                                                                           |
| clock_res_get           | 🟡         | See `clock_time_get`.                                                     |
| clock_time_get          | 🟡         | Clock IDs `process_cputime_id` and `thread_cputime_id` are not supported. |
| environ_get             | ✅         |                                                                           |
| environ_sizes_get       | ✅         |                                                                           |
| fd_advise               | ✅         |                                                                           |
| fd_allocate             | ✅         |                                                                           |
| fd_close                | ✅         |                                                                           |
| fd_datasync             | ✅         |                                                                           |
| fd_fdstat_get           | ✅         |                                                                           |
| fd_fdstat_set_flags     | 🟡         | Only `APPEND` can be changed, not cleared on write-only append files.     |
| fd_fdstat_set_rights    | ❌         |                                                                           |
| fd_filestat_get         | ✅         |                                                                           |
| fd_filestat_set_size    | ✅         |                                                                           |
| fd_filestat_set_times   | ✅         |                                                                           |
| fd_pread                | ✅         |                                                                           |
| fd_prestat_dir_name     | ✅         |                                                                           |
| fd_prestat_get          | ✅         |                                                                           |
| fd_pwrite               | 🟡         | Not supported for files opened in append mode.                            |
| fd_read                 | ✅         |                                                                           |
| fd_readdir              | ✅         |                                                                           |
| fd_renumber             | ✅         |                                                                           |
| fd_seek                 | ✅         |                                                                           |
| fd_sync                 | ✅         |                                                                           |
| fd_tell                 | ✅         |                                                                           |
| fd_write                | 🟡         | Appends are atomic only on files opened write-only in append mode.        |
| path_create_directory   | ✅         |                                                                           |
| path_filestat_get       | ✅         |                                                                           |
| path_filestat_set_times | ✅         |                                                                           |
| path_link               | ✅         |                                                                           |
| path_open               | ✅         |                                                                           |
| path_readlink           | ✅         |                                                                           |
| path_remove_directory   | ✅         |                                                                           |
| path_rename             | ✅         |                                                                           |
| path_symlink            | 🟡         | Absolute targets are not allowed.                                         |
| path_unlink_file        | ✅         |                                                                           |
| poll_oneoff             | ✅         |                                                                           |
| proc_exit               | ✅         |                                                                           |
| proc_raise              | 💀         | This function is no longer part of WASI.                                  |
| random_get              | ✅         |                                                                           |
| sched_yield             | ✅         |                                                                           |
| sock_accept             | ❌         |                                                                           |
| sock_recv               | ❌         |                                                                           |
| sock_send               | ❌         |                                                                           |
| sock_shutdown           | ✅         |                                                                           |
