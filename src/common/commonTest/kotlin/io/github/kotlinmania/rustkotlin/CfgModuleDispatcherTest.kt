package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

internal fun renderCfgModuleDispatcherFixture(
    includeConditionalReexport: Boolean = false,
    includeTimeExports: Boolean = false,
    includeAppleTimeBackend: Boolean = false,
    includeEnvironmentAndProcess: Boolean = false,
): Map<String, String> {
    val root = "/crate/src"
    val namespace = "io.github.kotlinmania.osdemo"
    fun backend(code: Int): String =
        """
        use crate::io::Cursor as ReaderCursor;

        pub struct FileAttr { pub code: i32 }
        pub fn stat() -> FileAttr { FileAttr { code: $code } }
        pub fn canonicalize() -> FileAttr { stat() }
        pub fn call_stat(f: &dyn Fn() -> FileAttr) -> FileAttr { f() }

        pub struct OpenOptions { pub readable: bool }
        impl OpenOptions {
            pub fn new() -> Self { Self { readable: false } }
            pub fn read(&mut self, readable: bool) { self.readable = readable; }
        }

        pub struct File { pub readable: bool }
        impl File {
            pub fn open(options: &OpenOptions) -> Self { Self { readable: options.readable } }
            pub fn fsync(&self) -> bool { self.readable }
            pub fn read_cursor(&self, cursor: ReaderCursor) -> ReaderCursor { cursor }
            pub(crate) fn crate_visible(&self) -> bool { self.readable }
            fn private_helper(&self) -> bool { self.readable }
            #[cfg(windows)]
            pub fn windows_only(&self) -> bool { self.readable }
        }
        impl Iterator for File {
            type Item = i32;
            fn next(&mut self) -> Option<i32> { Some($code) }
        }
        #[cfg(windows)]
        impl File {
            pub fn windows_impl(&self) -> bool { self.readable }
        }
        """.trimIndent()
    val sources =
        mutableMapOf(
            "$root/lib.rs" to "pub mod fs; pub mod io; pub mod consumer;",
            "$root/io.rs" to "pub struct Cursor { pub offset: i32 }",
            "$root/fs/mod.rs" to
                """
                cfg_select! {
                    any(target_family = "unix", target_os = "wasi") => { mod unix; use unix as imp; use unix::stat as read_native_attr; }
                    target_os = "windows" => { mod windows; use windows as imp; use windows::stat as read_native_attr; }
                    target_os = "hermit" => { mod hermit; use hermit as imp; use hermit::stat as read_native_attr; }
                    target_os = "motor" => { mod motor; use motor as imp; use motor::stat as read_native_attr; }
                    target_os = "solid_asp3" => { mod solid; use solid as imp; use solid::stat as read_native_attr; }
                    target_os = "uefi" => { mod uefi; use uefi as imp; use uefi::stat as read_native_attr; }
                    target_os = "vexos" => { mod vexos; use vexos as imp; use vexos::stat as read_native_attr; }
                    _ => { mod unsupported; use unsupported as imp; use unsupported::stat as read_native_attr; }
                }
                pub use imp::{File, FileAttr, OpenOptions};
                pub fn metadata() -> FileAttr { read_native_attr() }
                pub fn canonicalize() -> FileAttr { imp::call_stat(&imp::canonicalize) }
                """.trimIndent(),
            "$root/fs/unix.rs" to backend(1),
            "$root/fs/windows.rs" to (backend(2) + "\n#[cfg(test)] mod tests;"),
            "$root/fs/windows/tests.rs" to "fn helper() -> i32 { 2 } #[test] fn uses_windows() { assert_eq!(helper(), 2); }",
            "$root/fs/unsupported.rs" to backend(3),
            "$root/consumer.rs" to
                """
                use crate::fs as fs_imp;
                pub fn get_attr() -> fs_imp::FileAttr { fs_imp::metadata() }
                pub fn sync_file() -> bool {
                    let mut options = fs_imp::OpenOptions::new();
                    options.read(true);
                    fs_imp::File::open(&options).fsync()
                }
                """.trimIndent(),
        )
    if (includeConditionalReexport) {
        val commonReexport = "pub use crate::fs::common::ExtraHomeDirs;"
        sources["$root/fs/mod.rs"] = sources.getValue("$root/fs/mod.rs") +
            "\n#[cfg(unix)] pub mod dirs;\npub mod common;\npub use imp::ExtraHomeDirs;"
        sources["$root/fs/unix.rs"] = sources.getValue("$root/fs/unix.rs") +
            "\n#[cfg(not(target_os = \"wasi\"))] pub use crate::fs::dirs::ExtraHomeDirs;" +
            "\n#[cfg(target_os = \"wasi\")] $commonReexport"
        for (backendFile in listOf("windows.rs", "unsupported.rs")) {
            val path = "$root/fs/$backendFile"
            sources[path] = sources.getValue(path) + "\n$commonReexport"
        }
        sources["$root/fs/dirs.rs"] = "pub struct ExtraHomeDirs { pub count: i32 }"
        sources["$root/fs/common.rs"] = "pub struct ExtraHomeDirs {}"
    }
    if (includeTimeExports || includeAppleTimeBackend) {
        sources["$root/lib.rs"] = sources.getValue("$root/lib.rs") + " pub mod time;"
        sources["$root/time/mod.rs"] =
            """
            cfg_select! {
                target_os = "motor" => { use moto_rt::time as imp; }
                all(target_vendor = "fortanix", target_env = "sgx") => { mod sgx; use sgx as imp; }
                any(unix, target_os = "wasi") => { mod unix; use unix as imp; }
                target_os = "windows" => { mod windows; use windows as imp; }
                _ => { mod unsupported; use unsupported as imp; }
            }
            pub use imp::{SystemTime, UNIX_EPOCH};
            """.trimIndent()
        for ((backend, epoch) in mapOf("unix" to 0, "windows" to 42, "unsupported" to 1)) {
            sources["$root/time/$backend.rs"] =
                """
                pub struct SystemTime { pub seconds: i32 }
                pub const UNIX_EPOCH: SystemTime = SystemTime { seconds: $epoch };
                impl SystemTime {
                    pub const MIN: SystemTime = SystemTime { seconds: -1 };
                    pub const MAX: SystemTime = SystemTime { seconds: 60 };
                    pub fn seconds(&self) -> i32 { self.seconds }
                }
                """.trimIndent()
        }
        if (includeAppleTimeBackend) {
            sources["$root/time/unix.rs"] = sources.getValue("$root/time/unix.rs") +
                """

                #[cfg(target_vendor = "apple")]
                pub const CLOCK: i32 = 8;
                #[cfg(not(target_vendor = "apple"))]
                pub const CLOCK: i32 = 1;
                impl SystemTime {
                    #[cfg(target_vendor = "apple")]
                    pub fn mach_ticks(&self) -> i32 { self.seconds * CLOCK }
                }
                """.trimIndent()
        }
        sources["$root/consumer.rs"] = sources.getValue("$root/consumer.rs") +
            """

            use crate::time::{SystemTime, UNIX_EPOCH};
            pub fn read_epoch() -> SystemTime { UNIX_EPOCH }
            """.trimIndent()
    }
    if (includeEnvironmentAndProcess) {
        sources["$root/lib.rs"] = sources.getValue("$root/lib.rs") + " pub mod env; pub mod process; pub mod os;"
        sources["$root/os/mod.rs"] = "pub use crate::env::*;"
        sources["$root/env/mod.rs"] =
            """
            mod shared;
            cfg_select! {
                unix => { mod unix; pub use unix::*; }
                windows => { mod windows; pub use windows::{Entry, get_env}; }
                all(target_os = "wasi", target_env = "p1") => { mod wasi; pub use wasi::*; }
                _ => { mod unsupported; pub use unsupported::*; }
            }
            """.trimIndent()
        sources["$root/env/shared.rs"] = "pub struct Entry { pub value: i32 }"
        for ((backend, value) in mapOf("unix" to 1, "windows" to 2, "wasi" to 3, "unsupported" to 4)) {
            sources["$root/env/$backend.rs"] =
                """
                pub use super::shared::Entry;
                pub fn get_env(key: i32) -> Entry { Entry { value: key + $value } }
                ${if (backend == "unix") "pub fn unix_only() -> i32 { 0 }" else ""}
                """.trimIndent()
        }
        sources["$root/process/mod.rs"] =
            """
            cfg_select! {
                unix => { mod unix; use unix as imp; }
                windows => { mod windows; use windows as imp; }
                target_os = "wasi" => {
                    mod unsupported;
                    mod imp { pub use super::unsupported::{ChildPipe, output, read_output}; }
                }
                _ => { mod unsupported; use unsupported as imp; }
            }
            pub use imp::{ChildPipe, read_output as read_pipe};
            #[cfg(unix)]
            pub fn output() -> i32 { 10 }
            #[cfg(not(unix))]
            pub use imp::output;
            """.trimIndent()
        for (backend in listOf("unix", "windows", "unsupported")) {
            sources["$root/process/$backend.rs"] =
                """
                pub struct ChildPipe { pub fd: i32 }
                pub fn read_output(pipe: ChildPipe) -> i32 { pipe.fd }
                pub fn output() -> i32 { 20 }
                """.trimIndent()
        }
        sources["$root/consumer.rs"] = sources.getValue("$root/consumer.rs") +
            """

            use crate::{os as env_imp, process as process_imp};
            pub fn read_env() -> env_imp::Entry { env_imp::get_env(5) }
            pub fn cap_output(pipe: process_imp::ChildPipe) -> i32 { process_imp::read_pipe(pipe) }
            """.trimIndent()
    }
    val written = linkedMapOf<String, String>()
    val props = "project.namespace=$namespace\n"
    runSingleFileCommand(
        args = arrayOf("translate", "-r", "--force", "-o", "/proj", root),
        read = sources::getValue,
        readExistingOrNull = { path -> if (path == "/proj/gradle.properties") props else sources[path] },
        write = { path, text -> written[path] = text },
        writeForce = { path, text -> written[path] = text },
        exists = { path -> path in written || path == "/proj/gradle.properties" },
        isDirectory = { path -> path == "/proj" || path == root },
        collectRustFiles = { sources.keys.toList() },
        report = {},
        resolveRustKotlinProperties = { RustKotlinProperties(projectNamespace = namespace) },
        resolvePackageProperties = { null },
        resolveCrateMacroSources = { emptyList() },
        resolveCrateFlatFileModules = { _, _ -> emptySet() },
        resolveCrateRawAbiMetadata = { _, _, raw, split ->
            buildCrateRawAbiMetadataFromSources(
                sources.entries.map { (path, text) -> path.removePrefix("$root/") to text },
                rawAbiMode = raw,
                splitModuleRoots = split,
            )
        },
    )
    return written
}

class CfgModuleDispatcherTest {
    @Test
    fun wildcardAndExplicitReexportsUseCommonTypesAndForwardToEachRealBackend() {
        val written = renderCfgModuleDispatcherFixture(includeEnvironmentAndProcess = true)
        val pkg = "kotlin/io/github/kotlinmania/osdemo"
        val env = written.getValue("/proj/src/common/commonMain/$pkg/env/EnvFunctions.kt")
        assertContains(env, "public expect class Entry")
        assertContains(env, "public expect fun getEnv(key: Int): Entry")
        assertFalse("unixOnly" in env)
        assertFalse(".env.unix." in env)
        val wasi = written.getValue("/proj/src/js/wasm/wasmWasiMain/$pkg/env/EnvWasmWasiActuals.kt")
        assertContains(wasi, "public actual typealias Entry = io.github.kotlinmania.osdemo.env.shared.Entry")
        assertContains(wasi, "io.github.kotlinmania.osdemo.env.wasi.getEnv(key)")
        assertContains(written.getValue("/proj/src/native/posix/posixMain/$pkg/env/unix/Unix.kt"), "fun unixOnly()")

        val process = written.getValue("/proj/src/common/commonMain/$pkg/process/ProcessFunctions.kt")
        assertContains(process, "public expect class ChildPipe")
        assertContains(process, "public expect fun readPipe(pipe: ChildPipe): Int")
        assertContains(process, "public expect fun output(): Int")
        val mingw = written.getValue("/proj/src/native/mingw/mingwMain/$pkg/process/ProcessMingwActuals.kt")
        assertContains(mingw, "io.github.kotlinmania.osdemo.process.windows.readOutput(pipe)")
        assertContains(mingw, "io.github.kotlinmania.osdemo.process.windows.output()")
        val posix = written.getValue("/proj/src/native/posix/posixMain/$pkg/process/ProcessPosixActuals.kt")
        assertContains(posix, "public actual fun output(): Int = 10")
        val wasiProcess = written.getValue("/proj/src/js/wasm/wasmWasiMain/$pkg/process/ProcessWasmWasiActuals.kt")
        assertContains(wasiProcess, "io.github.kotlinmania.osdemo.process.unsupported.readOutput(pipe)")
        assertFalse(".process.imp." in wasiProcess)

        val consumer = written.getValue("/proj/src/common/commonMain/$pkg/consumer/Consumer.kt")
        assertContains(consumer, "import io.github.kotlinmania.osdemo.env.Entry")
        assertContains(consumer, "import io.github.kotlinmania.osdemo.env.getEnv")
        assertContains(consumer, "import io.github.kotlinmania.osdemo.process.readPipe")
        assertFalse(".env.unix." in consumer)
    }

    @Test
    fun appleScopedBackendAndActualsShareTheirTargetPartitions() {
        val written = renderCfgModuleDispatcherFixture(includeAppleTimeBackend = true)
        val pkg = "kotlin/io/github/kotlinmania/osdemo/time"
        val partitions =
            mapOf(
                "apple/appleMain" to "Apple",
                "native/linux/linuxMain" to "Linux",
                "android/native/androidNativeMain" to "AndroidNative",
                "js/wasm/wasmWasiMain" to "WasmWasi",
            )
        for ((partition, suffix) in partitions) {
            val backend = written.getValue("/proj/src/$partition/$pkg/unix/Unix.kt")
            assertContains(backend, if (suffix == "Apple") "CLOCK: Int = 8" else "CLOCK: Int = 1")
            assertEquals(suffix == "Apple", "fun machTicks(" in backend)
            val actual = written.getValue("/proj/src/$partition/$pkg/Time${suffix}Actuals.kt")
            assertContains(actual, "public actual typealias SystemTime = io.github.kotlinmania.osdemo.time.unix.SystemTime")
        }
        assertFalse("/proj/src/native/posix/posixMain/$pkg/TimePosixActuals.kt" in written)
        assertFalse("/proj/src/native/posix/posixMain/$pkg/unix/Unix.kt" in written)
        val common = written.getValue("/proj/src/common/commonMain/$pkg/TimeFunctions.kt")
        assertContains(common, "public fun seconds(): Int")
        assertFalse("machTicks" in common)
    }

    @Test
    fun reexportOnlyDispatcherUsesThePlatformConstantAndKeepsConsumersOnTheSharedType() {
        val written = renderCfgModuleDispatcherFixture(includeTimeExports = true)
        val pkg = "kotlin/io/github/kotlinmania/osdemo"
        val common = written.getValue("/proj/src/common/commonMain/$pkg/time/TimeFunctions.kt")
        assertContains(common, "public expect class SystemTime")
        assertContains(common, "public expect val UNIX_EPOCH: SystemTime")
        assertContains(common, "public val MIN: SystemTime")
        assertContains(common, "public val MAX: SystemTime")
        assertContains(common, "public fun seconds(): Int")

        val windows = written.getValue("/proj/src/native/mingw/mingwMain/$pkg/time/TimeMingwActuals.kt")
        assertContains(windows, "public actual typealias SystemTime = io.github.kotlinmania.osdemo.time.windows.SystemTime")
        assertContains(windows, "get() = io.github.kotlinmania.osdemo.time.windows.UNIX_EPOCH")
        val web = written.getValue("/proj/src/js/webMain/$pkg/time/TimeWebActuals.kt")
        assertContains(web, "get() = io.github.kotlinmania.osdemo.time.unsupported.UNIX_EPOCH")
        assertFalse(web.contains("import io.github.kotlinmania.imp."))
        val consumer = written.getValue("/proj/src/common/commonMain/$pkg/consumer/Consumer.kt")
        assertContains(consumer, "import io.github.kotlinmania.osdemo.time.SystemTime")
        assertContains(consumer, "import io.github.kotlinmania.osdemo.time.UNIX_EPOCH")
        assertFalse(consumer.contains("time.unix"))
    }

    @Test
    fun commonDispatcherDeclaresOnlyTheContractAndActualsCallTheSelectedBackend() {
        val namespace = "io.github.kotlinmania.osdemo"
        val packagePath = namespace.replace('.', '/') + "/fs"
        val written = renderCfgModuleDispatcherFixture()
        val common = written.getValue("/proj/src/common/commonMain/kotlin/$packagePath/FsFunctions.kt")
        assertContains(common, "public expect class FileAttr")
        assertContains(common, "public expect class File : Iterable<Int> {")
        assertContains(common, "public fun fsync(): Boolean")
        assertContains(common, "import io.github.kotlinmania.osdemo.io.Cursor")
        assertContains(common, "public fun readCursor(cursor: Cursor): Cursor")
        assertContains(common, "public fun next(): Int?")
        assertContains(common, "internal fun crateVisible(): Boolean")
        assertContains(common, "public companion object {\n        public fun open(options: OpenOptions): File")
        assertContains(common, "public expect class OpenOptions {")
        assertContains(common, "public fun read(readable: Boolean)")
        assertContains(common, "public companion object {\n        public fun new(): OpenOptions")
        assertFalse("privateHelper" in common)
        assertFalse("windowsOnly" in common)
        assertFalse("windowsImpl" in common)
        assertContains(common, "public expect fun metadata(): FileAttr")
        assertFalse("import $namespace.fs." in common)
        assertFalse("stat()" in common)

        val webFallback = "/proj/src/js/webMain/kotlin/$packagePath/unsupported/Unsupported.kt"
        assertContains(written.getValue(webFallback), "fun stat()")
        assertFalse(written.keys.any { "/commonMain/" in it && it.endsWith("/unsupported/Unsupported.kt") })

        val expected =
            mapOf(
                "native/posix/posixMain/kotlin/$packagePath/FsPosixActuals.kt" to "unix",
                "native/mingw/mingwMain/kotlin/$packagePath/FsMingwActuals.kt" to "windows",
                "js/wasm/wasmWasiMain/kotlin/$packagePath/FsWasmWasiActuals.kt" to "unix",
                "js/webMain/kotlin/$packagePath/FsWebActuals.kt" to "unsupported",
            )
        assertEquals(expected.size, written.keys.count { it.endsWith("Actuals.kt") })
        for ((file, backend) in expected) {
            val actual = written.getValue("/proj/src/$file")
            assertContains(actual, "public actual typealias FileAttr = $namespace.fs.$backend.FileAttr")
            assertContains(actual, "public actual typealias File = $namespace.fs.$backend.File")
            assertContains(actual, "public actual typealias OpenOptions = $namespace.fs.$backend.OpenOptions")
            assertContains(actual, "public actual fun metadata(): FileAttr")
            assertContains(actual, "import $namespace.fs.$backend.stat as readNativeAttr")
            val reference = "canonicalizeFrom${backend.replaceFirstChar { it.uppercase() }}"
            assertContains(actual, "import $namespace.fs.$backend.canonicalize as $reference")
            assertContains(actual, "::$reference")
        }
        val windows = written.getValue("/proj/src/native/mingw/mingwMain/kotlin/$packagePath/windows/Windows.kt")
        assertContains(windows, "fun windowsOnly(")
        assertContains(windows, "fun windowsImpl(")
        val testFile = "/proj/src/native/mingw/mingwTest/kotlin/$packagePath/windows/tests/Tests.kt"
        assertContains(written.getValue(testFile), "fun usesWindows()")
        assertFalse(written.keys.any { "/mingwMain/" in it && it.endsWith("/windows/tests/Tests.kt") })

        val consumerPath = namespace.replace('.', '/') + "/consumer/Consumer.kt"
        val consumer = written.getValue("/proj/src/common/commonMain/kotlin/$consumerPath")
        assertContains(consumer, "import $namespace.fs.FileAttr")
        assertFalse("import $namespace.fs.unix." in consumer)
        assertFalse("import $namespace.fs.windows." in consumer)
    }

    @Test
    fun actualAliasesFollowTheTargetSpecificUnixReexport() {
        val namespace = "io.github.kotlinmania.osdemo.fs"
        val pkg = namespace.replace('.', '/')
        val commonRoot = "/proj/src/common/commonMain/kotlin/$pkg"
        val posixRoot = "/proj/src/native/posix/posixMain/kotlin/$pkg"
        val wasiRoot = "/proj/src/js/wasm/wasmWasiMain/kotlin/$pkg"
        val written = renderCfgModuleDispatcherFixture(includeConditionalReexport = true)

        val posix = written.getValue("$posixRoot/FsPosixActuals.kt")
        val wasi = written.getValue("$wasiRoot/FsWasmWasiActuals.kt")
        val posixProvider = "public actual typealias ExtraHomeDirs = $namespace.dirs.ExtraHomeDirs"
        val wasiProvider = "public actual typealias ExtraHomeDirs = $namespace.common.ExtraHomeDirs"
        assertContains(written.getValue("$commonRoot/FsFunctions.kt"), "public expect class ExtraHomeDirs")
        assertContains(posix, posixProvider)
        assertContains(wasi, wasiProvider)
        assertFalse(wasiProvider in posix)
        assertFalse(posixProvider in wasi)
        assertContains(written.getValue("$posixRoot/dirs/Dirs.kt"), "class ExtraHomeDirs")
        assertContains(written.getValue("$commonRoot/common/Common.kt"), "class ExtraHomeDirs")
    }

    @Test
    fun qualifiedBackendCallUsesItsOwnParameterTypes() {
        val namespace = "io.github.kotlinmania.osdemo"
        val output =
            renderSingleKotlinFile(
                """
                pub struct Entry { pub code: i32 }
                pub fn copy(from: &Entry, to: &Entry) -> i32 { crate::fs::unix::copy(from, to) }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "$namespace.fs",
                    projectNamespace = namespace,
                    crateSubpackageRawLeafNames = mapOf("fs" to "fs", "fs.unix" to "unix"),
                    crateSymbolSubpackages = mapOf("copy" to listOf("fs.unix")),
                    crateFnParamSimpleTypes = mapOf("fs.unix.copy#2" to listOf("Entry", "Entry")),
                    crateFnParamPointerKinds = mapOf("copy#2" to listOf("CONST_PTR", "")),
                ),
            ).text
        assertContains(output, "$namespace.fs.unix.copy(from, to)")
        assertFalse("NonNull.from(from)" in output)
    }
}
