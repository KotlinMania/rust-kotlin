package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class Wave4KanbanTranspilerFixesTest {
    @Test
    fun coreErrorAndStdErrorMapToCoreErrorAndExternalWindowsSysKeepsFfiDisabled() {
        val errorTraitSource =
            """
            use core::error::Error;

            #[derive(Clone, Debug)]
            pub struct ConsoleFailure {
                pub code: i32,
            }

            impl Error for ConsoleFailure {
                fn description(&self) -> &str {
                    "console failure"
                }
            }

            pub fn check_std_error(err: &dyn std::error::Error) -> std::io::Result<usize> {
                let _ = err;
                Ok(4)
            }
            """.trimIndent()

        val errorKt =
            renderSingleKotlinFile(
                errorTraitSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.anstylewincon",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.anstylewincon",
                    crateNamespaces =
                        mapOf(
                            "core" to "io.github.kotlinmania.rustlang.core",
                            "std" to "io.github.kotlinmania.rustlang.std",
                        ),
                    portLintDirective = "none",
                ),
            ).text

        assertContains(errorKt, "import io.github.kotlinmania.rustlang.core.error.Error")
        assertContains(errorKt, ": Error")
        assertContains(errorKt, "override fun description(): String")
        assertContains(errorKt, "Result<Usize, io.github.kotlinmania.rustlang.core.io.error.Error>")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(errorKt, "ConsoleFailure.kt")

        val initialGradleProps =
            """
            project.group=io.github.kotlinmania
            project.name=anstyle-wincon-kotlin
            project.namespace=io.github.kotlinmania.anstylewincon
            project.ffi.native=false
            project.ffi.jvm=false
            project.ffi.napi=false
            project.ffi.name=Ffi
            """.trimIndent()

        val winconSources =
            mapOf(
                "tmp/anstyle-wincon/src/ansi.rs" to
                    """
                    pub fn write_colored(data: &[u8]) -> std::io::Result<usize> {
                        Ok(data.len())
                    }
                    """.trimIndent(),
                "tmp/anstyle-wincon/src/lib.rs" to
                    """
                    pub mod ansi;

                    pub fn set_colors(fg: u16) -> u16 {
                        inner::apply_attr(fg)
                    }

                    mod inner {
                        use windows_sys::Win32::System::Console::FOREGROUND_RED;
                        use windows_sys::Win32::System::Console::SetConsoleTextAttribute;

                        pub(crate) fn apply_attr(fg: u16) -> u16 {
                            let _ = unsafe { SetConsoleTextAttribute(0, fg | FOREGROUND_RED) };
                            fg
                        }
                    }
                    """.trimIndent(),
            )

        val out =
            runSplitCrateCommand(
                args =
                    arrayOf(
                        "translate",
                        "-r",
                        "--force",
                        "-p",
                        "io.github.kotlinmania.anstylewincon",
                        "-o",
                        "/proj/src/common/commonMain/kotlin/io/github/kotlinmania/anstylewincon",
                        "tmp/anstyle-wincon/src",
                    ),
                sources = winconSources,
                dirRoot = "tmp/anstyle-wincon/src",
                metadataStripPrefix = "tmp/anstyle-wincon/src/",
                initialExistingFiles = mapOf("/proj/gradle.properties" to initialGradleProps),
                rustKotlinProperties =
                    RustKotlinProperties(
                        crateNamespaces =
                            mapOf(
                                "core" to "io.github.kotlinmania.rustlang.core",
                                "std" to "io.github.kotlinmania.rustlang.std",
                            ),
                    ),
            )

        val updatedProps = out.getValue("/proj/gradle.properties")
        assertContains(updatedProps, "project.ffi.native=false")
        assertContains(updatedProps, "project.ffi.jvm=false")
        assertContains(updatedProps, "project.ffi.napi=false")
        assertContains(
            out.keys.joinToString("\n"),
            "/proj/src/common/commonMain/kotlin/io/github/kotlinmania/anstylewincon/AnstylewinconFunctions.kt",
        )
        val ansiKt = out.getValue("/proj/src/common/commonMain/kotlin/io/github/kotlinmania/anstylewincon/ansi/Ansi.kt")
        assertContains(ansiKt, "import io.github.kotlinmania.rustlang.core.io.error.Error")
    }

    @Test
    fun pointerSwarUsizeAndIsizeEmitUsize32AndIsize32LayoutsWhenLoweredToInt() {
        val swarSource =
            """
            const USIZE_BYTES: usize = (usize::BITS / 8) as usize;

            #[repr(C)]
            pub struct WordWindow {
                pub pos: usize,
                pub delta: isize,
            }

            pub unsafe fn read_tail_word(end: *const u8) -> usize {
                end.sub(USIZE_BYTES).cast::<usize>().read()
            }

            pub unsafe fn read_unaligned_signed_word(ptr: *const isize) -> isize {
                ptr.add(1).read_unaligned()
            }
            """.trimIndent()

        val kt = renderSingleKotlinFile(swarSource).text
        assertContains(kt, "end.sub(USIZE_BYTES, PrimitiveLayouts.U8).cast().read(PrimitiveLayouts.USIZE)")
        assertContains(kt, "ptr.add(1u.toUsize(), PrimitiveLayouts.ISIZE).readUnaligned(PrimitiveLayouts.ISIZE)")
        assertContains(kt, "FieldSpec(\"pos\", PrimitiveLayouts.USIZE.sizeBytes, PrimitiveLayouts.USIZE.alignBytes)")
        assertContains(kt, "FieldSpec(\"delta\", PrimitiveLayouts.ISIZE.sizeBytes, PrimitiveLayouts.ISIZE.alignBytes)")
        assertContains(kt, "(PrimitiveLayouts.USIZE).readNative(addr + TYPE_LAYOUT.structLayout.offsetOf(\"pos\"))")
        assertContains(kt, "(PrimitiveLayouts.ISIZE).readNative(addr + TYPE_LAYOUT.structLayout.offsetOf(\"delta\"))")
        assertFalse(kt.contains("USIZE64"), "Expected 32-bit Int usize lowering to use USIZE32, not USIZE64:\n$kt")
        assertFalse(kt.contains("ISIZE64"), "Expected 32-bit Int isize lowering to use ISIZE32, not ISIZE64:\n$kt")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(kt, "SwarWord.kt")

        val rawAbiKt =
            renderSingleKotlinFile(
                "#[repr(C)] pub struct RawWindow { pub pos: usize, pub delta: isize }",
                FileHeaderContext(rawAbiMode = true, portLintDirective = "none"),
            ).text
        assertContains(rawAbiKt, "public data class RawWindow(public var pos: Usize = 0u.toUsize(), public var delta: Isize = 0.toIsize())")
    }

    @Test
    fun sliceIterOnListReceiverOmitsNonExistentCoreSliceIterImports() {
        val sliceSource =
            """
            const COEFFS: [f64; 3] = [1.0, 2.0, 3.0];

            pub fn check_slice_ops(weights: &[f64]) -> usize {
                if let Some(_first) = COEFFS.iter().next() {
                    if let Some((_head, tail)) = weights.split_first() {
                        if let Some(_second) = weights.iter().next() {
                            return tail.len();
                        }
                    }
                }
                0
            }
            """.trimIndent()

        val kt =
            renderSingleKotlinFile(
                sliceSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.randdistr",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.randdistr",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text

        assertContains(kt, "import io.github.kotlinmania.rustlang.core.slice.splitFirst")
        assertFalse(kt.contains("import io.github.kotlinmania.rustlang.core.slice.iter"), "Must not emit missing core.slice.iter:\n$kt")
        assertFalse(kt.contains("import io.github.kotlinmania.rustlang.core.slice.iterMut"))
        assertFalse(kt.contains("import io.github.kotlinmania.rustlang.core.slice.chunksExact"))
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(kt, "SliceIterSample.kt")
    }

    @Test
    fun ffiInteropEmitsAppleFrameworkDlopenWin32DllLoadLibraryAndReprEnumExternParams() {
        val whoamiAndMemmapModRs =
            """
            use core::ffi::{c_char, c_int, c_uchar, c_ulong, c_void};

            #[repr(C)]
            pub enum ComputerNameFormat {
                NetBios,
                DnsHostname,
            }

            #[repr(i32)]
            pub enum ExtendedNameFormat {
                NameSamCompatible = 2,
                NameDisplay = 3,
            }

            #[link(name = "CoreFoundation", kind = "framework")]
            extern "system" {
                pub fn CFStringGetLength(the_string: *const c_void) -> isize;
            }

            #[link(name = "SystemConfiguration", kind = "framework")]
            extern "system" {
                pub fn SCDynamicStoreCopyComputerName(store: *mut c_void, encoding: *mut u32) -> *mut c_void;
            }

            #[link(name = "secur32")]
            extern "system" {
                pub fn GetUserNameExW(format: ExtendedNameFormat, buf: *mut c_char, size: *mut c_ulong) -> c_uchar;
            }

            #[link(name = "advapi32")]
            extern "system" {
                pub fn GetUserNameW(buf: *mut c_char, size: *mut c_ulong) -> c_int;
            }

            #[link(name = "kernel32")]
            extern "system" {
                pub fn GetComputerNameExW(format: ComputerNameFormat, buf: *mut c_char, size: *mut c_ulong) -> c_int;
                pub fn CheckComputerNameFormat(format: ComputerNameFormat, ext: ExtendedNameFormat) -> c_int;
            }

            extern "system" {
                pub fn CreateFileMappingW(
                    file: *mut c_void,
                    attrs: *mut c_void,
                    protect: u32,
                    max_high: u32,
                    max_low: u32,
                    name: *const u16,
                ) -> *mut c_void;
                pub fn BCryptGenRandom(algo: *mut c_void, buf: *mut u8, len: u32, flags: u32) -> i32;
            }
            """.trimIndent()

        val out =
            runSplitCrateCommand(
                args =
                    arrayOf(
                        "translate",
                        "--force",
                        "-p",
                        "io.github.kotlinmania.whoami",
                        "-o",
                        "/proj/src/common/commonMain/kotlin/io/github/kotlinmania/whoami",
                        "tmp/whoami/src/os/mod.rs",
                    ),
                sources = mapOf("tmp/whoami/src/os/mod.rs" to whoamiAndMemmapModRs),
                dirRoot = "tmp/whoami/src",
                metadataStripPrefix = "tmp/whoami/src/",
                rustKotlinProperties = RustKotlinProperties(finalStructs = true),
            )

        val cSrc = out.getValue("/proj/src/native/interop/cinterop/os_wrapper.c")
        val jniSrc = out.getValue("/proj/src/jvm/jvmMain/c/whoami_os_jni.c")
        val napiSrc = out.getValue("/proj/src/js/node-whoami/src/whoami_os_bindings.cpp")
        val nativeActuals = out.getValue("/proj/src/native/nativeMain/kotlin/io/github/kotlinmania/whoami/os/OsNativeActuals.kt")
        val jvmActuals = out.getValue("/proj/src/jvm/jvmMain/kotlin/io/github/kotlinmania/whoami/os/OsJvmActuals.kt")
        val wasmWasiActuals = out.getValue("/proj/src/js/wasm/wasmWasiMain/kotlin/io/github/kotlinmania/whoami/os/OsWasmWasiActuals.kt")

        // 1. Apple framework dlopen paths (and no bogus /usr/lib/lib<Framework>.dylib, lib<Framework>.so, or <Framework>.dll)
        for (bridgeSrc in listOf(cSrc, jniSrc, napiSrc)) {
            assertContains(
                bridgeSrc,
                "dlopen(\"/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation\", RTLD_LAZY | RTLD_LOCAL)",
            )
            assertContains(
                bridgeSrc,
                "dlopen(\"/System/Library/Frameworks/SystemConfiguration.framework/SystemConfiguration\", RTLD_LAZY | RTLD_LOCAL)",
            )
            assertFalse(bridgeSrc.contains("libCoreFoundation"))
            assertFalse(bridgeSrc.contains("CoreFoundation.dll"))
            assertFalse(bridgeSrc.contains("libSystemConfiguration"))
        }

        // 2. Win32 #[link(name = "...")] and well-known Win32 symbol DLL lookup + __stdcall under _WIN32
        for (bridgeSrc in listOf(cSrc, jniSrc, napiSrc)) {
            assertContains(bridgeSrc, "LoadLibraryA(\"secur32.dll\")")
            assertContains(bridgeSrc, "LoadLibraryA(\"advapi32.dll\")")
            assertContains(bridgeSrc, "LoadLibraryA(\"kernel32.dll\")")
            assertContains(bridgeSrc, "LoadLibraryA(\"bcrypt.dll\")")
            assertContains(bridgeSrc, "__stdcall *km_fn_t")
        }
        val createMappingSection = cSrc.substringAfter("whoamiOsCreateFileMappingW(").substringBefore("\n}\n")
        assertContains(createMappingSection, "GetModuleHandleA(\"kernel32.dll\")")
        assertContains(createMappingSection, "GetProcAddress(km_h_kernel32, \"CreateFileMappingW\")")

        // 3. #[repr(C)] and #[repr(i32)] enum extern parameters bridge as int32_t (CAbiBridgeKind.I32) without redundant .toInt()
        val cHeader = out.getValue("/proj/src/native/interop/cinterop/os_wrapper.h")
        assertContains(cHeader, "uint8_t whoamiOsGetUserNameExW(int32_t format, char* buf,")
        assertContains(cHeader, "int32_t whoamiOsGetComputerNameExW(int32_t format, char* buf,")
        assertContains(nativeActuals, "whoamiOsGetUserNameExW(format.value,")
        assertContains(nativeActuals, "whoamiOsGetComputerNameExW(format.value.toInt(),")
        assertContains(jvmActuals, "OsJniBridge.whoamiOsGetUserNameExW(format.value,")
        assertContains(jvmActuals, "OsJniBridge.whoamiOsGetComputerNameExW(format.value.toInt(),")
        assertContains(wasmWasiActuals, "wasiWhoamiOsCheckComputerNameFormat(format.value.toInt(), ext.value)")

        for ((path, content) in out) {
            if (path.endsWith(".kt")) {
                ZeroUnderscoreIdentifierValidator.requireZeroViolations(content, path)
            }
        }
    }
}
