package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Item
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StdFilesystemImportRoutingTest {
    @Test
    fun unavailableDependencyKeepsItsCargoSpellingThroughAModuleAlias() {
        val translation =
            renderSingleKotlinFile(
                """
                use missing_port::support as helper;
                use helper::callback;
                pub fn call() { callback(); }
                """.trimIndent(),
                FileHeaderContext(packageName = "io.github.kotlinmania.platformdemo", projectGroup = "io.github.kotlinmania"),
            )

        assertTrue(translation.diagnostics.any { "external Rust crate 'missing_port'" in it })
        assertFalse(translation.diagnostics.any { "external Rust crate 'missingport'" in it })
    }

    @Test
    fun aUseThroughAnImportedModuleResolvesToTheProvider() {
        val threadFunctions = "io.github.kotlinmania.rustlang.std.thread.functions"
        val translation =
            renderSingleKotlinFile(
                """
                use std::thread as worker;
                use worker::spawn as start;

                pub fn run_worker() {
                    let _ = start(|| {});
                    use std::thread;
                    thread::yield_now();
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.platformdemo",
                    externalCrateSymbolPackages =
                        mapOf(
                            "std" to mapOf("spawn" to listOf(threadFunctions), "yieldNow" to listOf(threadFunctions)),
                        ),
                ),
            )

        assertContains(translation.text, "import $threadFunctions.spawn as start")
        assertContains(translation.text, "import $threadFunctions.yieldNow")
        assertEquals(emptyList(), translation.diagnostics)
    }

    @Test
    fun stdIoModuleAliasesResolveToTheRuntimeWithoutAnExternalCrateWarning() {
        val translation =
            renderSingleKotlinFile(
                """
                extern crate std;
                use std::{io, io as os_io};

                pub struct LocalError(i32);
                impl From<LocalError> for io::Error {
                    fn from(error: LocalError) -> Self {
                        io::Error::from_raw_os_error(error.0)
                    }
                }
                pub fn kind(value: os_io::ErrorKind) -> io::ErrorKind { value }
                """.trimIndent(),
                FileHeaderContext(packageName = "io.github.kotlinmania.platformdemo"),
            )

        assertContains(translation.text, "import io.github.kotlinmania.rustlang.core.io.error.Error")
        assertContains(translation.text, "import io.github.kotlinmania.rustlang.core.io.error.ErrorKind")
        assertContains(translation.text, "return Error.fromRawOsError(error.value)")
        assertFalse("import io.github.kotlinmania.io." in translation.text)
        assertEquals(emptyList(), translation.diagnostics)
    }

    @Test
    fun transparentScalarConstructorUsesTheConcreteLayoutAndKeepsTheNicheCheck() {
        val kotlin =
            renderSingleKotlinFile(
                """
                #[repr(transparent)]
                pub struct Checked(i32);
                impl Checked {
                    pub fn new(value: i32) -> Option<Self> {
                        if let ..-1 | 0.. = value {
                            Some(unsafe { Self(core::mem::transmute(value)) })
                        } else {
                            None
                        }
                    }
                    pub fn as_inner(self) -> i32 {
                        unsafe { core::mem::transmute(self) }
                    }
                }
                """.trimIndent(),
                FileHeaderContext(packageName = "io.github.kotlinmania.rustlang.core.num.sample"),
            ).text

        assertContains(kotlin, "fieldLayout: TypeLayout<Int> = PrimitiveLayouts.I32")
        assertContains(kotlin, "fun new(value: Int, fieldLayout: TypeLayout<Int> = PrimitiveLayouts.I32)")
        assertContains(kotlin, "if (value < -1 || value >= 0)")
        assertContains(kotlin, "fun asInner(): Int")
        assertContains(kotlin, "return (this).value")
        assertFalse("UnresolvedTypeLayout" in kotlin)
    }

    @Test
    fun unsignedRangePatternBoundsUseTheSubjectType() {
        val kotlin =
            renderSingleKotlinFile(
                """
                pub fn valid_nanos(value: u32) -> bool {
                    if let 0..=999_999_999 = value { true } else { false }
                }
                """.trimIndent(),
            ).text

        assertContains(kotlin, "value in 0u..999999999u")
    }

    @Test
    fun commonTypeDoesNotImplementATraitFromAPosixSourceSet() {
        val root = "/crate/src"
        val namespace = "io.github.kotlinmania.osdemo"
        val sources =
            mapOf(
                "$root/lib.rs" to "pub mod metadata; #[cfg(unix)] pub mod platform;",
                "$root/metadata.rs" to "pub struct Metadata { pub inode: u32 }",
                "$root/platform.rs" to
                    """
                    pub trait MetadataExt { fn raw_inode(&self) -> u32; }
                    impl MetadataExt for crate::metadata::Metadata {
                        fn raw_inode(&self) -> u32 { self.inode }
                    }
                    """.trimIndent(),
            )
        val files =
            runSplitCrateCommand(
                args = arrayOf("translate", "-r", "-o", "/output", root),
                sources = sources,
                dirRoot = root,
                metadataStripPrefix = "$root/",
                initialExistingFiles = mapOf("/output/gradle.properties" to "project.namespace=$namespace"),
                rustKotlinProperties = RustKotlinProperties(projectNamespace = namespace),
            )

        val packagePath = namespace.replace('.', '/')
        val common = files.getValue("/output/src/common/commonMain/kotlin/$packagePath/metadata/Metadata.kt")
        val platform = files.getValue("/output/src/native/posix/posixMain/kotlin/$packagePath/platform/Platform.kt")
        assertFalse("MetadataExt" in common)
        assertContains(platform, "interface MetadataExt")
        assertContains(platform, "fun Metadata.rawInode()")
    }

    @Test
    fun externalMacroDefinitionsFollowTheCfgOfEachGeneratedTarget() {
        val macros =
            """
            #[cfg(unix)]
            macro_rules! define_backend { () => { pub fn unix_backend() -> bool { true } }; }
            #[cfg(windows)]
            macro_rules! define_backend { () => { pub fn windows_backend() -> bool { true } }; }
            """.trimIndent()
        fun translateFor(family: String): String =
            renderSingleKotlinFile(
                "define_backend!();",
                FileHeaderContext(
                    crateMacroSources = listOf(macros),
                    cfgTargetProfile = CfgTargetProfile(targetFamilies = setOf(family)),
                ),
            ).text

        val unix = translateFor("unix")
        assertContains(unix, "fun unixBackend")
        assertFalse("fun windowsBackend" in unix)
        val windows = translateFor("windows")
        assertContains(windows, "fun windowsBackend")
        assertFalse("fun unixBackend" in windows)
    }

    @Test
    fun explicitDisabledCfgFlagLeavesTargetPartitioningEnabled() {
        val input = "/crate/src/lib.rs"
        val sources =
            mapOf(
                input to "#[cfg(unix)] mod unix;",
                "/crate/src/unix.rs" to
                    """
                    #[cfg(no_global_oom_handling)]
                    pub fn backend() -> i32 { 0 }
                    #[cfg(not(no_global_oom_handling))]
                    pub fn backend() -> i32 { 1 }
                    """.trimIndent(),
            )
        val files =
            TestFilesHarness(
                extraFiles = sources,
                existingOutputContents = mapOf("/output/gradle.properties" to "project.namespace=io.github.kotlinmania.osdemo"),
                directories = mapOf("/crate/src" to sources.keys.toList()),
                rustKotlinProperties = RustKotlinProperties(projectNamespace = "io.github.kotlinmania.osdemo"),
            )

        files.run("translate", "-r", "--cfg", "!no_global_oom_handling", "-o", "/output", "/crate/src")

        val path = "/output/src/native/posix/posixMain/kotlin/io/github/kotlinmania/osdemo/unix/Unix.kt"
        val kotlin = files.writes.getValue(path)
        assertContains(kotlin, "fun backend(): Int = 1")
        assertFalse("fun backend(): Int = 0" in kotlin)
    }

    @Test
    fun wasmWasiExcludesAppleVendorBranches() {
        val kotlin =
            renderSingleKotlinFile(
                """
                #[cfg(target_vendor = "apple")]
                pub fn apple_only() -> i32 { 1 }
                #[cfg(not(target_vendor = "apple"))]
                pub fn portable() -> i32 { 2 }
                """.trimIndent(),
                FileHeaderContext(cfgTargetProfile = CfgTargetProfile(targetOs = "wasi", targetFamilies = setOf("wasm"))),
            ).text

        assertContains(kotlin, "fun portable")
        assertFalse("fun appleOnly" in kotlin)
    }

    @Test
    fun optionQuestionMarkReturnsFromTheClosureInsideAResultFunction() {
        val kotlin =
            renderSingleKotlinFile(
                """
                pub fn read_hint(size_hint: Option<u32>) -> Result<Option<u32>, u32> {
                    let next = size_hint.and_then(|size| size.checked_add(2)?.checked_add(3));
                    Ok(next)
                }
                """.trimIndent(),
            ).text

        assertContains(kotlin, "checkedAdd(2u) ?: return@closure null")
        assertContains(kotlin, ".checkedAdd(3u)")
        assertFalse("Result.Err" in kotlin)
    }

    @Test
    fun recursiveSubtreeKeepsTheCrateModulePathAndItsParentCfg() {
        val root = "/crate/src"
        val subtree = "$root/sys/fs"
        val input = "$subtree/unix.rs"
        val namespace = "io.github.kotlinmania.osdemo"
        val files =
            TestFilesHarness(
                extraFiles = mapOf(input to "pub fn fd() -> i32 { 42 }"),
                existingOutputContents =
                    mapOf(
                        "/output/gradle.properties" to "project.namespace=$namespace",
                        "$root/lib.rs" to "mod sys;",
                        "$root/sys/mod.rs" to "mod fs;",
                        "$subtree/mod.rs" to "#[cfg(unix)] mod unix;",
                    ),
                directories = mapOf(subtree to listOf(input)),
                rustKotlinProperties = RustKotlinProperties(projectNamespace = namespace),
            )

        files.run("translate", "-r", "-o", "/output", subtree)

        val path = "/output/src/native/posix/posixMain/kotlin/io/github/kotlinmania/osdemo/sys/fs/unix/Unix.kt"
        val kotlin = files.writes.getValue(path)
        assertContains(kotlin, "package $namespace.sys.fs.unix")
        assertContains(kotlin, "fun fd(): Int")
    }

    @Test
    fun compilerSymbolRegistrationDoesNotEmitRuntimeFfiCompanions() {
        val source =
            """
            mod runtime_symbols {
                use core::ffi::c_int;
                unsafe extern "C" {
                    #[rustc_canonical_symbol]
                    fn open_for_lint(fd: c_int) -> c_int;
                }
            }
            unsafe extern "C" { pub fn real_open(fd: i32) -> i32; }
            """.trimIndent()
        val rendered = renderSingleKotlinFile(source)
        assertContains(rendered.text, "expect fun realOpen")
        assertFalse(rendered.text.contains("openForLint"))
        assertTrue(rendered.companionFiles.any { it.content.contains("real_open") })
        assertFalse(rendered.companionFiles.any { it.content.contains("open_for_lint") })
    }

    @Test
    fun cfgSelectedModuleAliasSuppliesTypesAndFunctionsFromTheSameBackend() {
        val std = CoreIntrinsicLowering.DEFAULT_STD_NAMESPACE
        val windows = "sys.fs.windows"
        val unix = "sys.fs.unix"
        val result =
            renderSingleKotlinFile(
                """
                cfg_select! {
                    unix => { mod unix; use unix as imp; }
                    windows => { mod windows; use windows as imp; }
                }
                pub use imp::FileAttr;
                pub fn metadata() -> FileAttr { imp::stat() }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "$std.sys.fs",
                    projectNamespace = std,
                    cfgTargetProfile = CfgTargetProfile(targetOs = "windows", targetFamilies = setOf("windows")),
                    crateSymbolSubpackages = mapOf("FileAttr" to listOf(unix, windows), "stat" to listOf(unix, windows)),
                    crateSubpackageRawLeafNames = mapOf(unix to "unix", windows to "windows"),
                ),
            )

        assertContains(result.text, "import $std.$windows.FileAttr")
        assertContains(result.text, "import $std.$windows.stat")
        assertFalse("import $std.$unix.FileAttr" in result.text)
    }

    @Test
    fun stdIoImportsResolveToTheAllocBufferModules() {
        val std = CoreIntrinsicLowering.DEFAULT_STD_NAMESPACE
        val alloc = CoreIntrinsicLowering.DEFAULT_ALLOC_NAMESPACE
        val result =
            renderSingleKotlinFile(
                """
                use crate::{env, io};
                use crate::ffi::OsString;
                use std::io::BufWriter;
                pub fn read_buffer<T>(buffer: io::BufReader<T>) -> io::BufReader<T> { buffer }
                pub fn write_buffer<T>(buffer: BufWriter<T>) -> BufWriter<T> { buffer }
                pub fn file_name(name: OsString) -> OsString { name }
                pub fn native_name(name: crate::ffi::OsString) -> crate::ffi::OsString { name }
                pub fn internal_name(name: crate::ffi::os_str::OsString) -> crate::ffi::os_str::OsString { name }
                pub fn snapshot() { env::vars_os(); }
                pub struct File;
                impl crate::io::IoHandle for File {}
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "$std.fs",
                    projectNamespace = std,
                    crateNamespaces = mapOf("std" to std, "alloc" to alloc),
                    crateFlatFileModules = listOf("env"),
                    crateSymbolSubpackages = mapOf("env" to listOf("sys.env"), "varsOs" to listOf("env")),
                    crateSubpackageRawLeafNames = mapOf("env" to "env"),
                    cratePubUseReexports = mapOf("ffi.OsString" to listOf("crate", "ffi", "os_str", "OsString")),
                ),
            )

        assertContains(result.text, "import $alloc.io.buffered.bufreader.BufReader")
        assertContains(result.text, "import $alloc.io.buffered.bufwriter.BufWriter")
        assertContains(result.text, "import $std.ffi.OsString")
        assertContains(result.text, "fun nativeName(name: OsString): OsString")
        assertContains(result.text, "fun internalName(name: OsString): OsString")
        assertContains(result.text, "$std.env.varsOs")
        assertFalse("$std.ffi.osstr.OsString" in result.text)
        assertContains(result.text, "${CoreIntrinsicLowering.DEFAULT_CORE_NAMESPACE}.io.IoHandle")
        assertFalse(": io.IoHandle" in result.text)
        assertFalse("import $alloc.io.BufReader" in result.text)
        assertFalse("import $std.io.BufWriter" in result.text)
    }

    @Test
    fun processEnvironmentUsesBtreeMapIteratorsFromThePort() {
        val std = CoreIntrinsicLowering.DEFAULT_STD_NAMESPACE
        val btree = "io.github.kotlinmania.btree"
        val result =
            renderSingleKotlinFile(
                """
                use std::collections::btree_map::IntoIter;
                use crate::env;
                pub struct CommandEnvs<'a> {
                    pub iter: crate::collections::btree_map::Iter<'a, i32, i32>,
                }
                pub struct CommandResolvedEnvs {
                    pub inner: IntoIter<i32, i32>,
                }
                pub fn capture() { env::vars_os(); }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "$std.sys.process.env",
                    projectNamespace = std,
                    crateNamespaces = mapOf("std" to std, "btree" to btree),
                ),
            )

        assertContains(result.text, "import $btree.Iter")
        assertContains(result.text, "import $btree.IntoIter")
        assertContains(result.text, "Iter<Int, Int>")
        assertContains(result.text, "IntoIter<Int, Int>")
        assertContains(result.text, "import $std.env.varsOs")
    }

    @Test
    fun ioResultUsesIoErrorAlongsideFormattingImports() {
        val alloc = CoreIntrinsicLowering.DEFAULT_ALLOC_NAMESPACE
        val core = CoreIntrinsicLowering.DEFAULT_CORE_NAMESPACE
        val result =
            renderSingleKotlinFile(
                """
                use core::{error, fmt};
                use core::fmt::Error;
                use crate::io::{self, Read};

                pub fn read_count(count: io::Result<usize>) -> io::Result<usize> {
                    Ok(count?)
                }
                pub fn read_byte() -> Option<io::Result<u8>> { Some(Ok(4)) }
                pub fn fmt() -> fmt::Result { Err(Error) }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "$alloc.io.buffered",
                    projectNamespace = alloc,
                    crateNamespaces = mapOf("alloc" to alloc, "core" to core),
                    crateSubpackageRawLeafNames = mapOf("io" to "io"),
                    externalCrateSymbolPackages = mapOf("core" to mapOf("fmt" to listOf("$core.fmt"))),
                ),
            ).text

        assertFalse("import $core.error\n" in result)
        assertFalse("import $core.fmt\n" in result)
        assertFalse("import $core.fmt.fmt\n" in result)
        assertContains(result, "Result.Err<Usize, $core.io.error.Error>(tryResult.errValue())")
        assertContains(result, "Result.Ok<Usize, $core.io.error.Error>(")
        assertContains(result, "Result.Ok<UByte, $core.io.error.Error>(4u.toUByte())")
    }

    @Test
    fun ffiExpectAndActualsImportCIntFromCoreFfi() {
        val std = CoreIntrinsicLowering.DEFAULT_STD_NAMESPACE
        val core = CoreIntrinsicLowering.DEFAULT_CORE_NAMESPACE
        val result =
            renderSingleKotlinFile(
                """
                use core::ffi::c_int;
                unsafe extern "C" { pub fn close(fd: c_int) -> c_int; }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "$std.sys.fs.unix.runtimesymbols",
                    projectNamespace = std,
                    crateNamespaces = mapOf("core" to core, "std" to std),
                    crateSymbolSubpackages = mapOf("CInt" to listOf("os.raw")),
                    externalCrateSymbolPackages = mapOf("core" to mapOf("CInt" to listOf("$std.os.raw"))),
                ),
            )

        assertContains(result.text, "expect fun close(fd: CInt): CInt")
        assertContains(result.text, "import $core.ffi.primitives.CInt")
        val actuals = result.companionFiles.filter { "actual fun close(" in it.content }
        assertTrue(actuals.isNotEmpty(), "An extern function must have platform actuals")
        val parentPath = std.replace('.', '/') + "/sys/fs/unix"
        for (actual in actuals) {
            assertContains(actual.content, "import $core.ffi.primitives.CInt", message = actual.relativePath)
            assertFalse("$std.os.raw.CInt" in actual.content, actual.relativePath)
            val path = resolveCompanionOutputPath("/project/src/common/commonMain/kotlin/$parentPath/Unix.kt", actual)
            assertTrue(path.endsWith("/kotlin/$parentPath/runtimesymbols/${actual.relativePath}"), path)
        }
    }

    @Test
    fun rustCSizeAliasesUseTheTargetPointerWidth() {
        val signed = recognizeRust("pub type Word = core::ffi::c_ssize_t;").file.items.single()
        val unsigned = recognizeRust("pub type Word = core::ffi::c_size_t;").file.items.single()
        val signedType = (signed as Item.ItemType).ty
        val unsignedType = (unsigned as Item.ItemType).ty
        val profile32 = CfgTargetProfile(pointerWidth = 32)
        val profile64 = CfgTargetProfile(pointerWidth = 64)

        assertEquals(CAbiBridgeKind.I32, FfiInteropCollector.classifyAbiBridge(signedType, "CSsizeT", profile32))
        assertEquals(CAbiBridgeKind.I64, FfiInteropCollector.classifyAbiBridge(signedType, "CSsizeT", profile64))
        assertEquals(CAbiBridgeKind.U32, FfiInteropCollector.classifyAbiBridge(unsignedType, "CSizeT", profile32))
        assertEquals(CAbiBridgeKind.U64, FfiInteropCollector.classifyAbiBridge(unsignedType, "CSizeT", profile64))

        val aliases =
            renderSingleKotlinFile(
                "pub type c_size_t = usize; pub type c_ssize_t = isize; pub type c_ptrdiff_t = isize;",
            ).text
        assertContains(aliases, "typealias CSizeT = Usize")
        assertContains(aliases, "typealias CSsizeT = Isize")
        assertContains(aliases, "typealias CPtrdiffT = Isize")
    }
}
