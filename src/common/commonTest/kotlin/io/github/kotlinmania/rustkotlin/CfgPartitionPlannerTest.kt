package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CfgPartitionPlannerTest {
    @Test
    fun sharedPalTimeKeepsTheWasiPathAliasAndEachNativeCfgProfile() {
        val namespace = "io.github.kotlinmania.palpathfixture"
        val packagePath = namespace.replace('.', '/')
        val sources =
            linkedMapOf(
                "lib.rs" to "pub mod sys;",
                "sys/mod.rs" to "pub mod pal; #[cfg(target_os = \"wasi\")] pub mod consumer;",
                "sys/pal/mod.rs" to
                    """
                    cfg_select! {
                        unix => { mod unix; pub use self::unix::*; }
                        target_os = "wasi" => { mod wasi; pub use self::wasi::*; }
                        _ => {}
                    }
                    """.trimIndent(),
                "sys/pal/unix/mod.rs" to "pub mod time;",
                "sys/pal/wasi/mod.rs" to
                    """
                    #[path = "../unix/time.rs"]
                    pub mod time;
                    """.trimIndent(),
                "sys/pal/unix/time.rs" to
                    """
                    pub struct Timespec { pub tv_sec: i64 }
                    impl Timespec {
                        #[cfg(target_vendor = "apple")]
                        pub fn apple_normalization(&self) -> i64 { self.tv_sec + 1 }
                    }
                    """.trimIndent(),
                "sys/consumer.rs" to
                    """
                    use crate::sys::pal::time::Timespec;
                    pub fn seconds(value: Timespec) -> i64 { value.tv_sec }
                    """.trimIndent(),
            )
        val absoluteSources = sources.mapKeys { (path, _) -> "/fixture/src/$path" }
        val written = linkedMapOf<String, String>()
        runSingleFileCommand(
            args = arrayOf("translate", "-r", "--force", "-o", "/proj", "/fixture/src"),
            read = absoluteSources::getValue,
            readExistingOrNull = { path -> if (path == "/proj/gradle.properties") "project.namespace=$namespace\n" else absoluteSources[path] },
            writeForce = { path, kotlin -> written[path] = kotlin },
            exists = { path -> path in written || path == "/proj/gradle.properties" },
            isDirectory = { path -> path == "/proj" || path == "/fixture/src" },
            collectRustFiles = { absoluteSources.keys.toList() },
            report = {},
            resolveRustKotlinProperties = { RustKotlinProperties(projectNamespace = namespace) },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { emptyList() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateRawAbiMetadata = { _, _, rawAbi, split ->
                buildCrateRawAbiMetadataFromSources(sources.toList(), rawAbiMode = rawAbi, splitModuleRoots = split)
            },
        )

        val apple = written.getValue("/proj/src/apple/appleMain/kotlin/$packagePath/sys/pal/unix/time/Time.kt")
        val linux = written.getValue("/proj/src/native/linux/linuxMain/kotlin/$packagePath/sys/pal/unix/time/Time.kt")
        val android = written.getValue("/proj/src/android/native/androidNativeMain/kotlin/$packagePath/sys/pal/unix/time/Time.kt")
        val wasiDir = "/proj/src/js/wasm/wasmWasiMain/kotlin/$packagePath"
        val wasi = written.getValue("$wasiDir/sys/pal/wasi/time/Time.kt")
        val consumer = written.getValue("$wasiDir/sys/consumer/Consumer.kt")
        assertContains(apple, "fun appleNormalization(")
        for (nonApple in listOf(linux, android, wasi)) assertFalse(nonApple.contains("appleNormalization"), nonApple)
        assertContains(wasi, "// port-lint: source sys/pal/unix/time.rs")
        assertContains(wasi, "package $namespace.sys.pal.wasi.time")
        assertContains(consumer, "import $namespace.sys.pal.wasi.time.Timespec")
        assertFalse(consumer.contains("import $namespace.sys.pal.time.Timespec"), consumer)
        assertFalse("$wasiDir/sys/pal/unix/time/Time.kt" in written, written.keys.toString())
        assertFalse(written.keys.any { it.startsWith("/proj/src/native/posix/") && it.endsWith("/sys/pal/unix/time/Time.kt") })
    }

    @Test
    fun cfgAttrPathAlternativesUseTheSelectedPhysicalModulesAndRetainTheirAlias() {
        val namespace = "io.github.kotlinmania.pathroutes"
        val packagePath = namespace.replace('.', '/')
        val moduleRoot =
            """
            #[cfg_attr(unix, path = "unix.rs")]
            #[cfg_attr(windows, path = "windows.rs")]
            #[cfg_attr(not(any(unix, windows)), path = "stub.rs")]
            mod os;

            use crate::os::platform;
            pub fn call_platform() -> i32 { platform() }
            """.trimIndent()
        val sources =
            mapOf(
                "lib.rs" to moduleRoot,
                "unix.rs" to "pub fn platform() -> i32 { 11 }",
                "windows.rs" to "pub fn platform() -> i32 { 22 }",
                "stub.rs" to "pub fn platform() -> i32 { 33 }",
                "os.rs" to "pub fn unreachable_default() -> i32 { 44 }",
            )
        val plan = collectModuleCfgPartitions(sources)
        val unix = plan.partitionsForRelPath("unix.rs").single()
        val windows = plan.partitionsForRelPath("windows.rs").single()
        val stubs = plan.partitionsForRelPath("stub.rs")
        assertEquals(CfgSourcePartition.Core, plan.partitionsForRelPath("lib.rs").single())
        assertEquals("src/native/posix/posixMain", unix.mainRoot)
        assertEquals("src/native/mingw/mingwMain", windows.mainRoot)
        assertEquals(setOf("src/js/webMain", "src/js/wasm/wasmWasiMain"), stubs.map { it.mainRoot }.toSet())
        assertEquals(CfgSourcePartition.UnsupportedTarget, plan.partitionsForRelPath("os.rs").single())

        val os =
            recognizeRust(moduleRoot)
                .file.items
                .filterIsInstance<io.github.kotlinmania.syn.Item.Mod>()
                .single()
        val previousProfile = TranslationSession.cfgTargetProfile
        try {
            TranslationSession.cfgTargetProfile = CfgTargetProfile()
            assertEquals(null, extractActiveModulePathOverrideStem(os.attrs))
            for ((partition, selected) in listOf(unix to "unix", windows to "windows") + stubs.map { it to "stub" }) {
                TranslationSession.cfgTargetProfile = CfgTargetProfile().forPartition(partition, emptySet())
                assertEquals(selected, extractActiveModulePathOverrideStem(os.attrs))
            }
        } finally {
            TranslationSession.cfgTargetProfile = previousProfile
        }

        val absoluteSources = sources.mapKeys { (path, _) -> "/crate/src/$path" }
        val written = linkedMapOf<String, String>()
        runSingleFileCommand(
            args = arrayOf("translate", "-r", "--force", "-o", "/proj", "/crate/src"),
            read = absoluteSources::getValue,
            readExistingOrNull = { path -> if (path == "/proj/gradle.properties") "project.namespace=$namespace\n" else absoluteSources[path] },
            writeForce = { path, kotlin -> written[path] = kotlin },
            exists = { path -> path in written || path == "/proj/gradle.properties" },
            isDirectory = { path -> path == "/proj" || path == "/crate/src" },
            collectRustFiles = { absoluteSources.keys.toList() },
            report = {},
            resolveRustKotlinProperties = { RustKotlinProperties(projectNamespace = namespace) },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { emptyList() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateRawAbiMetadata = { _, _, _, _ -> CrateRawAbiMetadata() },
        )
        assertContains(written.getValue("/proj/${unix.mainRoot}/kotlin/$packagePath/unix/Unix.kt"), "platform(): Int = 11")
        assertContains(written.getValue("/proj/${windows.mainRoot}/kotlin/$packagePath/windows/Windows.kt"), "platform(): Int = 22")
        for (stub in stubs) {
            val platformFiles = written.filterKeys { it.startsWith("/proj/${stub.mainRoot}/kotlin/$packagePath/") }
            assertEquals(1, platformFiles.values.count { it.contains("platform(): Int = 33") }, written.keys.toString())
        }
        assertFalse(written.filterKeys { it.startsWith("/proj/src/common/commonMain/") }.values.any { it.contains("fun platform()") })
        assertFalse(written.values.any { it.contains("unreachableDefault") })
    }

    @Test
    fun routesPlatformModulesDeclaredInsideInlineModules() {
        val plan =
            collectModuleCfgPartitions(
                mapOf(
                    "lib.rs" to "mod sys;",
                    "sys/mod.rs" to "mod io;",
                    "sys/io/mod.rs" to
                        """
                        mod is_terminal {
                            cfg_select! {
                                any(target_family = "unix", target_os = "wasi") => { mod isatty; }
                                target_os = "windows" => { mod windows; }
                                target_os = "hermit" => { mod hermit; }
                                target_os = "motor" => { mod motor; }
                                _ => { mod unsupported; }
                            }
                        }

                        #[cfg(target_os = "linux")]
                        pub(crate) mod ancillary {
                            #![cfg(target_arch = "x86_64")]
                            mod socket;
                        }
                        """.trimIndent(),
                    "sys/io/is_terminal/isatty.rs" to "pub fn is_terminal() -> bool { true }",
                    "sys/io/is_terminal/windows.rs" to "pub fn is_terminal() -> bool { true }",
                    "sys/io/is_terminal/unsupported.rs" to "pub fn is_terminal() -> bool { false }",
                    "sys/io/ancillary/socket.rs" to "pub fn socket() -> i32 { 0 }",
                ),
            )
        assertEquals(
            setOf("src/native/posix/posixMain", "src/js/wasm/wasmWasiMain"),
            plan.partitionsForRelPath("sys/io/is_terminal/isatty.rs").map { it.mainRoot }.toSet(),
        )
        assertEquals("src/native/mingw/mingwMain", plan.partitionsForRelPath("sys/io/is_terminal/windows.rs").single().mainRoot)
        assertEquals("src/js/webMain", plan.partitionsForRelPath("sys/io/is_terminal/unsupported.rs").single().mainRoot)
        assertEquals("src/native/linux/linuxX64Main", plan.partitionsForRelPath("sys/io/ancillary/socket.rs").single().mainRoot)
    }

    @Test
    fun docAlternativesDoNotWidenPlatformModulesToCommon() {
        val sources =
            mapOf(
                "os/net/mod.rs" to
                    """
                    #[cfg(not(all(doc, target_os = "wasi")))]
                    #[cfg(any(target_os = "linux", target_os = "android", target_os = "cygwin", doc))]
                    pub(super) mod linux_ext;
                    """.trimIndent(),
                "os/net/linux_ext/mod.rs" to "mod socket;",
                "os/net/linux_ext/socket.rs" to "pub fn socket() -> i32 { 1 }",
            )

        val plan = collectModuleCfgPartitions(sources)
        assertEquals(
            setOf("src/native/linux/linuxMain", "src/android/native/androidNativeMain"),
            plan.partitionsForRelPath("os/net/linux_ext/socket.rs").map { it.mainRoot }.toSet(),
        )
    }

    @Test
    fun nestedAndroidArchitectureModulesFollowTheirNativeTargets() {
        val sources =
            mapOf(
                "lib.rs" to "#[cfg(unix)] mod unix; #[cfg(windows)] mod windows;",
                "unix/mod.rs" to
                    """
                    #[cfg(any(target_os = "linux", target_os = "android"))]
                    mod linux_like;
                    """.trimIndent(),
                "unix/linux_like/mod.rs" to
                    """
                    cfg_if! {
                        if #[cfg(target_os = "linux")] { mod linux; }
                        else if #[cfg(target_os = "android")] { mod android; }
                    }
                    """.trimIndent(),
                "unix/linux_like/android/mod.rs" to "#[cfg(target_pointer_width = \"64\")] mod b64;",
                "unix/linux_like/android/b64/mod.rs" to
                    """
                    cfg_if! {
                        if #[cfg(target_arch = "x86_64")] { mod x86_64; }
                        else if #[cfg(target_arch = "aarch64")] { mod aarch64; }
                    }
                    #[cfg(all(feature = "stat-extra", target_arch = "x86_64"))]
                    mod stat_extra;
                    """.trimIndent(),
                "unix/linux_like/android/b64/x86_64.rs" to "pub type Dev = u64;",
                "unix/linux_like/android/b64/aarch64.rs" to "pub type Dev = u64;",
                "unix/linux_like/android/b64/stat_extra.rs" to "pub type Extra = i32;",
                "unix/linux_like/linux/mod.rs" to
                    """
                    #[cfg(all(target_env = "gnu", target_arch = "aarch64"))] mod aarch64;
                    #[cfg(all(target_env = "musl", target_arch = "aarch64"))] mod musl;
                    """.trimIndent(),
                "unix/linux_like/linux/aarch64.rs" to "pub type Dev = u64;",
                "unix/linux_like/linux/musl.rs" to "pub type Dev = u64;",
                "windows/mod.rs" to "pub type Dev = u32;",
                "arch_only.rs" to "#![cfg(target_arch = \"x86_64\")] pub type Dev = u32;",
                "arm_windows.rs" to "#![cfg(all(target_arch = \"aarch64\", target_os = \"windows\"))] pub type Dev = u32;",
            )
        val plan = collectModuleCfgPartitions(sources)
        for ((rustArch, kotlinTarget) in mapOf("x86_64" to "androidNativeX64", "aarch64" to "androidNativeArm64")) {
            val partition = plan.partitionsForRelPath("unix/linux_like/android/b64/$rustArch.rs").single()
            assertEquals("src/android/native/${kotlinTarget}Main", partition.mainRoot)
            assertEquals("src/android/native/${kotlinTarget}Test", partition.testRoot)
            val profile = CfgTargetProfile().forPartition(partition, plan.allPartitionedFeatures)
            assertEquals("android", profile.targetOs)
            assertEquals(rustArch, profile.targetArch)
            assertEquals(setOf("unix"), profile.targetFamilies)
        }
        assertEquals(
            "src/native/linux/linuxArm64Main",
            plan.partitionsForRelPath("unix/linux_like/linux/aarch64.rs").single().mainRoot,
        )
        assertEquals(CfgSourcePartition.UnsupportedTarget, plan.partitionsForRelPath("unix/linux_like/linux/musl.rs").single())
        assertEquals("src/targets/x86_64/x86_64Main", plan.partitionsForRelPath("arch_only.rs").single().mainRoot)
        assertEquals(CfgSourcePartition.UnsupportedTarget, plan.partitionsForRelPath("arm_windows.rs").single())
        val featureModule = "unix/linux_like/android/b64/stat_extra.rs"
        assertEquals(
            "src/features/stat-extra/androidNativeX64Main",
            plan.partitionsForRelPath(featureModule).single().mainRoot,
        )
        assertEquals(
            "src/android/native/androidNativeX64Main",
            plan
                .applyExplicitEnabledFeatures(setOf("stat-extra"))
                .partitionsForRelPath(featureModule)
                .single()
                .mainRoot,
        )
    }

    @Test
    fun preservesInheritedAppleVendorAndArchitecture() {
        val plan =
            collectModuleCfgPartitions(
                mapOf(
                    "lib.rs" to "#[cfg(target_vendor = \"apple\")] mod apple;",
                    "apple/mod.rs" to
                        """
                        #[cfg(target_arch = "aarch64")] mod arm;
                        #[cfg(target_arch = "x86_64")] mod x64;
                        #[cfg(all(target_os = "macos", target_arch = "aarch64"))] mod macos_arm;
                        """.trimIndent(),
                    "apple/arm.rs" to "pub struct NativeArm;",
                    "apple/x64.rs" to "pub struct NativeX64;",
                    "apple/macos_arm.rs" to "pub struct MacosArm;",
                ),
            )
        val arm = plan.partitionsForRelPath("apple/arm.rs").single()
        assertEquals("src/apple/appleMain", arm.mainRoot)
        assertEquals("src/apple/appleTest", arm.testRoot)
        val profile = CfgTargetProfile().forPartition(arm, plan.allPartitionedFeatures)
        assertEquals("apple", profile.targetVendor)
        assertEquals("aarch64", profile.targetArch)
        assertEquals(CfgSourcePartition.UnsupportedTarget, plan.partitionsForRelPath("apple/x64.rs").single())
        assertEquals("src/apple/macos/macosArm64Main", plan.partitionsForRelPath("apple/macos_arm.rs").single().mainRoot)
    }

    @Test
    fun routesFeatureFfiActualsAndExplicitMacosFeatureIntoTheirKmpSourceSets() {
        val sources =
            mapOf(
                "/crate/src/lib.rs" to
                    """
                    #[cfg(feature = "platform-ffi")]
                    mod magnitude;
                    #[cfg(all(feature = "platform-ffi", target_os = "macos"))]
                    mod apple_value;
                    """.trimIndent(),
                "/crate/src/magnitude.rs" to
                    """
                    extern "C" { fn abs(value: i32) -> i32; }
                    pub fn magnitude(value: i32) -> i32 { unsafe { abs(value) } }
                    """.trimIndent(),
                "/crate/src/apple_value.rs" to
                    """
                    pub fn apple_value() -> i32 { 7 }
                    #[cfg(test)]
                    mod tests {
                        use super::apple_value;
                        #[test]
                        fn checks_apple_value() { assert_eq!(apple_value(), 7); }
                    }
                    """.trimIndent(),
            )
        val props = "project.group=io.github.kotlinmania\nproject.namespace=io.github.kotlinmania.platformprobe\n"
        val rustProps = RustKotlinProperties(projectGroup = "io.github.kotlinmania", projectNamespace = "io.github.kotlinmania.platformprobe")

        fun translate(vararg options: String): Map<String, String> {
            val written = linkedMapOf<String, String>()
            runSingleFileCommand(
                args = arrayOf("translate", "-r", "-f", *options, "-o", "/proj", "/crate/src"),
                read = { path -> sources.getValue(path) },
                readExistingOrNull = { path -> if (path == "/proj/gradle.properties") props else written[path] },
                write = { path, content -> written[path] = content },
                writeForce = { path, content -> written[path] = content },
                exists = { path -> path in written || path == "/proj/gradle.properties" },
                isDirectory = { path -> path == "/proj" || path == "/crate/src" },
                collectRustFiles = { sources.keys.toList() },
                report = {},
                resolveRustKotlinProperties = { rustProps },
                resolvePackageProperties = { null },
                resolveCrateMacroSources = { emptyList() },
                resolveCrateFlatFileModules = { _, _ -> emptySet() },
                resolveCrateRawAbiMetadata = { _, _, _, _ -> CrateRawAbiMetadata() },
            )
            return written
        }

        val featureRoot = "/proj/src/features/platform-ffi"
        val packageRoot = "io/github/kotlinmania/platformprobe"
        val partitioned = translate()
        assertContains(partitioned.getValue("$featureRoot/platformFfiMain/kotlin/$packageRoot/magnitude/Magnitude.kt"), "expect fun abs")
        for ((target, suffix) in mapOf("native" to "Native", "jvm" to "Jvm", "android" to "Android", "js" to "Js", "wasmJs" to "WasmJs", "wasmWasi" to "WasmWasi")) {
            val file = "Magnitude${suffix}Actuals.kt"
            assertContains(partitioned.getValue("$featureRoot/ffi/platformFfiMain/${target}Main/kotlin/$packageRoot/magnitude/$file"), "actual fun abs")
            assertFalse(partitioned.keys.any { it.endsWith("/$file") && !it.startsWith("$featureRoot/") })
        }
        assertTrue(partitioned.keys.any { it.startsWith("/proj/src/js/node-") && it.endsWith("/dist/binding.gyp") })

        val enabled = translate("--cfg", "feature=platform-ffi")
        assertTrue("/proj/src/common/commonMain/kotlin/$packageRoot/magnitude/Magnitude.kt" in enabled)
        assertTrue("/proj/src/apple/macos/macosMain/kotlin/$packageRoot/applevalue/AppleValue.kt" in enabled)
        assertTrue("/proj/src/apple/macos/macosTest/kotlin/$packageRoot/applevalue/AppleValueInlineTests.kt" in enabled)
        assertFalse(enabled.keys.any { it.startsWith("$featureRoot/") })
    }

    @Test
    fun orderedPlatformBackendsKeepFeatureVariantsAndSharedModulesOnTheRightTargets() {
        val plan =
            collectModuleCfgPartitions(
                mapOf(
                    "lib.rs" to
                        """
                        cfg_if! {
                            if #[cfg(any(target_os = "macos", target_os = "openbsd"))] {
                                mod util_libc;
                                #[path = "getentropy.rs"] mod imp;
                            } else if #[cfg(all(
                                not(feature = "linux_disable_fallback"),
                                any(
                                    all(target_os = "android", any(target_arch = "aarch64", target_arch = "x86_64")),
                                    all(target_os = "linux", any(
                                        target_arch = "aarch64", target_arch = "x86_64", target_arch = "powerpc64",
                                        target_arch = "s390x", target_env = "musl"
                                    ))
                                )
                            ))] {
                                mod util_libc;
                                #[path = "linux_android_with_fallback.rs"] mod imp;
                            } else if #[cfg(any(target_os = "android", target_os = "linux"))] {
                                mod util_libc;
                                #[path = "linux_android.rs"] mod imp;
                            } else if #[cfg(any(target_os = "ios", target_os = "visionos", target_os = "tvos", target_os = "watchos"))] {
                                #[path = "apple-other.rs"] mod imp;
                            } else if #[cfg(all(target_arch = "wasm32", target_os = "wasi"))] {
                                #[path = "wasi.rs"] mod imp;
                            } else if #[cfg(windows)] {
                                #[path = "windows.rs"] mod imp;
                            } else if #[cfg(all(feature = "rdrand", any(target_arch = "x86_64", target_arch = "x86")))] {
                                #[path = "rdrand.rs"] mod imp;
                            } else if #[cfg(all(feature = "js", any(target_arch = "wasm32", target_arch = "wasm64"), target_os = "unknown"))] {
                                #[path = "js.rs"] mod imp;
                            }
                        }
                        """.trimIndent(),
                ),
            )
        fun roots(file: String) = plan.partitionsForRelPath(file).map { it.mainRoot }.toSet()
        val fallbackLeafs = setOf("androidNativeArm64Main", "androidNativeX64Main", "linuxArm64Main", "linuxX64Main")
        assertEquals(
            fallbackLeafs.map { "src/features/without-linux-disable-fallback/$it" }.toSet(),
            roots("linux_android_with_fallback.rs"),
        )
        assertEquals(
            setOf("src/features/linux-disable-fallback/androidNativeMain", "src/features/linux-disable-fallback/linuxMain"),
            roots("linux_android.rs"),
        )
        assertEquals(
            setOf(
                "src/apple/macos/macosMain",
                "src/android/native/androidNativeArm64Main",
                "src/android/native/androidNativeX64Main",
                "src/native/linux/linuxArm64Main",
                "src/native/linux/linuxX64Main",
            ),
            roots("util_libc.rs"),
        )
        assertEquals(setOf("src/apple/ios/iosMain", "src/apple/tvos/tvosMain", "src/apple/watchos/watchosMain"), roots("apple-other.rs"))
        assertEquals(setOf("src/features/js/webMain"), roots("js.rs"))
        assertEquals(setOf("src/js/wasm/wasmWasiMain"), roots("wasi.rs"))
        assertEquals(listOf(CfgSourcePartition.UnsupportedTarget), plan.partitionsForRelPath("rdrand.rs"))
        assertEquals("AppleOther.kt", computeTargetKotlinFileName("apple-other.rs"))
    }

    @Test
    fun integrationHarnessPathsDoNotOverrideTheLibraryTarget() {
        val plan =
            collectModuleCfgPartitions(
                mapOf(
                    "src/lib.rs" to
                        """
                        mod util;
                        #[cfg(feature = "alternate")]
                        mod alternate;
                        """.trimIndent(),
                    "src/util.rs" to "fn shared() {}",
                    "src/alternate.rs" to "fn alternate() {}",
                    "tests/x86.rs" to
                        """
                        #![cfg(target_arch = "x86_64")]
                        #[path = "../src/util.rs"] mod util;
                        #[path = "../src/alternate.rs"] mod alternate;
                        mod helper;
                        """.trimIndent(),
                    "tests/x86/helper.rs" to "fn test_only() {}",
                ),
            )
        assertEquals(listOf(CfgSourcePartition.Core), plan.partitionsForRelPath("src/util.rs"))
        assertEquals("src/features/alternate/alternateMain", plan.partitionsForRelPath("src/alternate.rs").single().mainRoot)
        assertEquals("src/targets/x86_64/x86_64Test", plan.partitionsForRelPath("tests/x86.rs").single().testRoot)
        assertEquals("src/targets/x86_64/x86_64Test", plan.partitionsForRelPath("tests/x86/helper.rs").single().testRoot)
    }

    @Test
    fun nativePointerWidthAndAppleArchitectureRemainWithinTheirCompileTargets() {
        val plan =
            collectModuleCfgPartitions(
                mapOf(
                    "lib.rs" to
                        """
                        cfg_if! {
                            if #[cfg(unix)] { mod unix; }
                            else if #[cfg(any(target_env = "wasi", target_os = "wasi"))] { mod wasi; }
                        }
                        #[cfg(any(target_env = "musl", target_env = "ohos"))] mod musl;
                        """.trimIndent(),
                    "unix/mod.rs" to
                        """
                        #[cfg(any(target_os = "macos", target_os = "ios", target_os = "tvos", target_os = "watchos", target_os = "netbsd"))]
                        mod bsd;
                        #[cfg(target_os = "android")] mod android;
                        #[cfg(all(target_os = "linux", target_arch = "x86_64"))] mod linux;
                        """.trimIndent(),
                    "unix/bsd/mod.rs" to
                        """
                        #[cfg(target_vendor = "apple")] mod apple;
                        """.trimIndent(),
                    "unix/bsd/apple/mod.rs" to
                        """
                        cfg_if! {
                            if #[cfg(target_pointer_width = "32")] { mod b32; }
                            else if #[cfg(target_pointer_width = "64")] { mod b64; }
                        }
                        """.trimIndent(),
                    "unix/bsd/apple/b64/mod.rs" to """#[cfg(target_arch = "aarch64")] mod aarch64;""",
                    "unix/android/mod.rs" to """#[cfg(target_pointer_width = "32")] mod b32;""",
                    "unix/linux/mod.rs" to
                        """
                        cfg_if! {
                            if #[cfg(target_pointer_width = "32")] { mod x32; }
                            else { mod lp64; }
                        }
                        """.trimIndent(),
                ),
            )
        val unsupported = listOf(CfgSourcePartition.UnsupportedTarget)
        assertEquals(unsupported, plan.partitionsForRelPath("musl/mod.rs"))
        assertEquals(unsupported, plan.partitionsForRelPath("unix/bsd/apple/b32/mod.rs"))
        assertEquals(unsupported, plan.partitionsForRelPath("unix/android/b32/mod.rs"))
        assertEquals(unsupported, plan.partitionsForRelPath("unix/linux/x32.rs"))
        assertEquals("src/apple/appleMain", plan.partitionsForRelPath("unix/bsd/apple/b64/aarch64/mod.rs").single().mainRoot)
        assertEquals("src/native/linux/linuxX64Main", plan.partitionsForRelPath("unix/linux/lp64.rs").single().mainRoot)
        assertEquals("src/js/wasm/wasmWasiMain", plan.partitionsForRelPath("wasi/mod.rs").single().mainRoot)
    }

    @Test
    fun mixedFeatureAndTargetConditionSeparatesFallbackWithoutLeakOrDuplicates() {
        val sources =
            mapOf(
                "/crate/src/lib.rs" to
                    """
                    #[cfg(all(feature = "metal", target_os = "macos"))]
                    pub mod backend;
                    #[cfg(not(all(feature = "metal", target_os = "macos")))]
                    #[path = "backend_fallback.rs"]
                    pub mod backend;

                    pub fn kind_name() -> &'static str {
                        #[cfg(all(feature = "metal", target_os = "macos"))]
                        { return "metal-macos"; }
                        #[cfg(not(all(feature = "metal", target_os = "macos")))]
                        { return "fallback"; }
                    }
                    """.trimIndent(),
                "/crate/src/backend.rs" to
                    """
                    pub fn activate() -> i32 {
                        #[cfg(all(feature = "metal", target_os = "macos"))]
                        { return 42; }
                        #[cfg(not(all(feature = "metal", target_os = "macos")))]
                        { return 0; }
                    }
                    """.trimIndent(),
                "/crate/src/backend_fallback.rs" to
                    """
                    #![cfg(not(all(feature = "metal", target_os = "macos")))]
                    pub fn activate() -> i32 {
                        1
                    }
                    """.trimIndent(),
            )
        val written = linkedMapOf<String, String>()
        val props =
            """
            project.group=io.github.kotlinmania
            project.namespace=io.github.kotlinmania.mixedcrate
            """.trimIndent()
        val rustProps =
            RustKotlinProperties(
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.mixedcrate",
            )
        runSingleFileCommand(
            args = arrayOf("translate", "-r", "-f", "-o", "/proj", "/crate/src"),
            read = { path -> sources.getValue(path) },
            readExistingOrNull = { path -> if (path == "/proj/gradle.properties") props else null },
            write = { path, content -> written[path] = content },
            writeForce = { path, content -> written[path] = content },
            exists = { path -> path in written || path == "/proj/gradle.properties" },
            isDirectory = { path -> path == "/proj" || path == "/crate/src" },
            collectRustFiles = { listOf("/crate/src/lib.rs", "/crate/src/backend.rs", "/crate/src/backend_fallback.rs") },
            report = {},
            resolveRustKotlinProperties = { rustProps },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { emptyList() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateRawAbiMetadata = { _, _, _, _ -> CrateRawAbiMetadata() },
        )

        val coreFns = written.getValue("/proj/src/common/commonMain/kotlin/io/github/kotlinmania/mixedcrate/MixedcrateFunctions.kt")
        assertContains(coreFns, "\"fallback\"")
        assertFalse(coreFns.contains("\"metal-macos\""), "Core must not leak metal-macos branch:\n$coreFns")
        assertFalse("/proj/src/common/commonMain/kotlin/io/github/kotlinmania/mixedcrate/backend/Backend.kt" in written)
        assertFalse("/proj/src/common/commonMain/kotlin/io/github/kotlinmania/mixedcrate/backendfallback/BackendFallback.kt" in written)

        val metalMacosBackend =
            written.getValue("/proj/src/features/metal/macosMain/kotlin/io/github/kotlinmania/mixedcrate/backend/Backend.kt")
        assertContains(metalMacosBackend, "return 42")
        assertFalse(metalMacosBackend.contains("return 0"), "metal/macosMain must prune negated fallback:\n$metalMacosBackend")

        val fallbackKt =
            written.getValue(
                "/proj/src/features/without-metal-macos/withoutMetalMacosMain/kotlin/io/github/kotlinmania/mixedcrate/backendfallback/BackendFallback.kt",
            )
        assertContains(fallbackKt, "activate(): Int = 1")
    }

    @Test
    fun candleStyleCrateRoutesFeaturesArchitecturesAndHostSystemPartitions() {
        val sources =
            mapOf(
                "/repo/src/lib.rs" to
                    """
                    #[cfg(feature = "accelerate")]
                    mod accelerate;
                    #[cfg(feature = "mkl")]
                    mod mkl;
                    #[cfg(feature = "cuda")]
                    pub mod cuda_backend;
                    #[cfg(feature = "metal")]
                    pub mod metal_backend;
                    pub mod cpu;
                    pub mod quantized;
                    """.trimIndent(),
                "/repo/src/accelerate.rs" to "pub fn acc_add() -> i32 { 1 }\n",
                "/repo/src/mkl.rs" to "pub fn mkl_add() -> i32 { 2 }\n",
                "/repo/src/cuda_backend/mod.rs" to
                    """
                    #[cfg(feature = "cudnn")]
                    pub mod cudnn;
                    #[cfg(feature = "cutile")]
                    pub mod cutile;
                    pub mod device;
                    """.trimIndent(),
                "/repo/src/cuda_backend/cudnn.rs" to "pub fn cudnn_ok() -> i32 { 3 }\n",
                "/repo/src/cuda_backend/cutile.rs" to "pub fn cutile_ok() -> i32 { 4 }\n",
                "/repo/src/cuda_backend/device.rs" to "pub fn cuda_ok() -> i32 { 5 }\n",
                "/repo/src/metal_backend/mod.rs" to "pub fn metal_ok() -> i32 { 6 }\n",
                "/repo/src/cpu/mod.rs" to
                    """
                    #[cfg(any(target_arch = "x86", target_arch = "x86_64"))]
                    pub mod avx;
                    #[cfg(target_arch = "wasm32")]
                    #[cfg(target_feature = "simd128")]
                    pub mod simd128;
                    #[cfg(any(target_arch = "aarch64", all(target_arch = "arm", target_feature = "neon")))]
                    pub mod neon;
                    pub mod kernels;
                    """.trimIndent(),
                "/repo/src/cpu/avx.rs" to "pub fn avx_dot() -> i32 { 7 }\n",
                "/repo/src/cpu/simd128.rs" to "pub fn simd_dot() -> i32 { 8 }\n",
                "/repo/src/cpu/neon.rs" to "pub fn neon_dot() -> i32 { 9 }\n",
                "/repo/src/cpu/kernels.rs" to
                    """
                    pub fn add_kind() -> i32 {
                        #[cfg(feature = "mkl")]
                        { return 100; }
                        #[cfg(all(feature = "accelerate", not(feature = "mkl")))]
                        { return 200; }
                        #[cfg(not(any(feature = "mkl", feature = "accelerate")))]
                        { return 300; }
                    }
                    """.trimIndent(),
                "/repo/src/quantized/mod.rs" to
                    """
                    #[cfg(not(target_arch = "wasm32"))]
                    pub mod tokenizer;
                    #[cfg(feature = "cuda")]
                    pub mod cuda;
                    #[cfg(feature = "metal")]
                    pub mod metal;
                    #[cfg(not(feature = "metal"))]
                    mod metal {
                        pub fn dummy() -> i32 { 0 }
                    }
                    """.trimIndent(),
                "/repo/src/quantized/tokenizer.rs" to "pub fn tok() -> i32 { 10 }\n",
                "/repo/src/quantized/cuda.rs" to
                    """
                    pub fn qcuda() -> i32 { 11 }
                    #[cfg(test)]
                    mod tests {
                        #[test]
                        fn test_qcuda() { assert_eq!(qcuda(), 11); }
                    }
                    """.trimIndent(),
                "/repo/src/quantized/metal.rs" to "pub fn qmetal() -> i32 { 12 }\n",
            )
        val written = linkedMapOf<String, String>()
        val props =
            """
            project.group=io.github.kotlinmania
            project.namespace=io.github.kotlinmania.candle
            """.trimIndent()
        val rustProps =
            RustKotlinProperties(
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.candle",
            )
        runSingleFileCommand(
            args = arrayOf("translate", "-r", "-f", "-o", "/proj", "/repo/src"),
            read = { path -> sources.getValue(path) },
            readExistingOrNull = { path -> if (path == "/proj/gradle.properties") props else null },
            write = { path, content -> written[path] = content },
            writeForce = { path, content -> written[path] = content },
            exists = { path -> path in written || path == "/proj/gradle.properties" },
            isDirectory = { path -> path == "/proj" || path == "/repo/src" },
            collectRustFiles = { sources.keys.sorted() },
            report = {},
            resolveRustKotlinProperties = { rustProps },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { emptyList() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateRawAbiMetadata = { _, _, _, _ -> CrateRawAbiMetadata() },
        )

        val coreKernels = written.getValue("/proj/src/common/commonMain/kotlin/io/github/kotlinmania/candle/cpu/kernels/Kernels.kt")
        assertContains(coreKernels, "return 300")
        assertFalse(coreKernels.contains("return 100"), "commonMain must exclude mkl kernel:\n$coreKernels")
        assertFalse(coreKernels.contains("return 200"), "commonMain must exclude accelerate kernel:\n$coreKernels")

        assertTrue("/proj/src/features/accelerate/accelerateMain/kotlin/io/github/kotlinmania/candle/accelerate/Accelerate.kt" in written)
        assertTrue("/proj/src/features/mkl/mklMain/kotlin/io/github/kotlinmania/candle/mkl/Mkl.kt" in written)
        assertTrue("/proj/src/features/cuda/cudaMain/kotlin/io/github/kotlinmania/candle/cudabackend/device/Device.kt" in written)
        assertTrue("/proj/src/features/cudnn/cudnnMain/kotlin/io/github/kotlinmania/candle/cudabackend/cudnn/Cudnn.kt" in written)
        assertTrue("/proj/src/features/cutile/cutileMain/kotlin/io/github/kotlinmania/candle/cudabackend/cutile/Cutile.kt" in written)
        assertTrue("/proj/src/features/cuda/cudaMain/kotlin/io/github/kotlinmania/candle/quantized/cuda/Cuda.kt" in written)
        assertTrue("/proj/src/features/cuda/cudaTest/kotlin/io/github/kotlinmania/candle/quantized/cuda/CudaInlineTests.kt" in written)
        assertTrue("/proj/src/features/metal/metalMain/kotlin/io/github/kotlinmania/candle/metalbackend/MetalBackendFunctions.kt" in written)
        assertTrue("/proj/src/features/metal/metalMain/kotlin/io/github/kotlinmania/candle/quantized/metal/Metal.kt" in written)
        assertTrue("/proj/src/common/hostSystemMain/kotlin/io/github/kotlinmania/candle/quantized/tokenizer/Tokenizer.kt" in written)
        assertTrue("/proj/src/targets/x86_64/x86_64Main/kotlin/io/github/kotlinmania/candle/cpu/avx/Avx.kt" in written)
        assertTrue("/proj/src/targets/aarch64/aarch64Main/kotlin/io/github/kotlinmania/candle/cpu/neon/Neon.kt" in written)
        assertTrue("/proj/src/targets/wasm32/wasm32Main/kotlin/io/github/kotlinmania/candle/cpu/simd128/Simd128.kt" in written)
    }

    @Test
    fun structuredRootDetectionAndTestPortLintPathsResolveCleanly() {
        assertEquals(
            "/proj/",
            extractProjectRootPrefixFromKotlinPath(
                "/proj/src/features/metal/macosMain/kotlin/io/github/kotlinmania/candle/metal/Device.kt",
            ),
        )
        assertEquals(
            "/proj/",
            extractProjectRootPrefixFromKotlinPath(
                "/proj/src/targets/aarch64/aarch64Main/kotlin/io/github/kotlinmania/candle/cpu/neon/Neon.kt",
            ),
        )
        assertEquals(
            "io.github.kotlinmania.candle.metal",
            inferKotlinPackageName("/proj/src/features/metal/metalMain/kotlin/io/github/kotlinmania/candle/metal/Device.kt"),
        )
        assertEquals(
            "tests/tensor_tests.rs",
            inferPortLintRelativePath(
                inputPath = "/repo/candle-kotlin/tmp/candle-upstream/candle-core/tests/tensor_tests.rs",
                fallbackSourceRoot = "/repo/candle-kotlin/tmp/candle-upstream/candle-core/tests",
            ),
        )
    }

    @Test
    fun osAndFamilyModulesRouteToIdeSourceSetDirectories() {
        val sources =
            mapOf(
                "/crate/src/lib.rs" to
                    """
                    #[cfg(target_os = "macos")]
                    mod mac_impl;
                    #[cfg(target_os = "linux")]
                    mod linux_impl;
                    #[cfg(windows)]
                    mod win_impl;
                    #[cfg(unix)]
                    mod posix_impl;
                    #[cfg(target_vendor = "apple")]
                    mod apple_impl;
                    """.trimIndent(),
                "/crate/src/mac_impl.rs" to "pub fn m() -> i32 { 1 }\n",
                "/crate/src/linux_impl.rs" to "pub fn l() -> i32 { 2 }\n",
                "/crate/src/win_impl.rs" to "pub fn w() -> i32 { 3 }\n",
                "/crate/src/posix_impl.rs" to "pub fn p() -> i32 { 4 }\n",
                "/crate/src/apple_impl.rs" to "pub fn a() -> i32 { 5 }\n",
                "/crate/benches/buffer.rs" to "pub fn measure() -> i32 { 6 }\n",
            )
        val written = linkedMapOf<String, String>()
        val props = "project.namespace=io.github.kotlinmania.osdemo\n"
        val rustProps =
            RustKotlinProperties(
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.osdemo",
            )
        runSingleFileCommand(
            args = arrayOf("translate", "-r", "-f", "-o", "/proj", "/crate"),
            read = { path -> sources.getValue(path) },
            readExistingOrNull = { path -> if (path == "/proj/gradle.properties") props else null },
            write = { path, content -> written[path] = content },
            writeForce = { path, content -> written[path] = content },
            exists = { path -> path in written || path == "/proj/gradle.properties" },
            isDirectory = { path -> path == "/proj" || path == "/crate" },
            collectRustFiles = { sources.keys.sorted() },
            report = {},
            resolveRustKotlinProperties = { rustProps },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { emptyList() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateRawAbiMetadata = { _, _, _, _ -> CrateRawAbiMetadata() },
        )

        assertTrue("/proj/src/apple/macos/macosMain/kotlin/io/github/kotlinmania/osdemo/macimpl/MacImpl.kt" in written)
        assertTrue("/proj/src/native/linux/linuxMain/kotlin/io/github/kotlinmania/osdemo/linuximpl/LinuxImpl.kt" in written)
        assertTrue("/proj/src/native/mingw/mingwMain/kotlin/io/github/kotlinmania/osdemo/winimpl/WinImpl.kt" in written)
        assertTrue("/proj/src/native/posix/posixMain/kotlin/io/github/kotlinmania/osdemo/posiximpl/PosixImpl.kt" in written)
        assertTrue("/proj/src/apple/appleMain/kotlin/io/github/kotlinmania/osdemo/appleimpl/AppleImpl.kt" in written)
        assertTrue("/proj/src/common/commonBenchmark/kotlin/io/github/kotlinmania/osdemo/benches/buffer/Buffer.kt" in written)
        assertFalse(written.keys.any { "/commonMain/" in it && it.endsWith("/Buffer.kt") })
    }

    @Test
    fun explicitWindowsFileUsesTheUnselectedAncestorsRuntimeCfg() {
        val namespace = "io.github.kotlinmania.rustlang.std"
        val properties = "project.namespace=$namespace\n"
        val source = "/crate/src/os/windows/fs.rs"
        val sources =
            mapOf(
                "/crate/src/lib.rs" to "pub mod os;",
                "/crate/src/os/mod.rs" to
                    """
                    #[cfg(doc)]
                    cfg_select! { _ => { pub mod windows; } }
                    #[cfg(not(doc))]
                    cfg_select! { target_family = "windows" => { pub mod windows; } }
                    """.trimIndent(),
                "/crate/src/os/windows/mod.rs" to "pub mod fs;",
                source to
                    """
                    #[cfg(windows)]
                    pub fn backend() -> i32 { 1 }
                    #[cfg(not(windows))]
                    pub fn backend() -> i32 { 0 }
                    """.trimIndent(),
            )
        val written = linkedMapOf<String, String>()
        runSingleFileCommand(
            args = arrayOf("translate", "-r", "-f", "-o", "/proj", source),
            read = sources::getValue,
            readExistingOrNull = { path -> if (path == "/proj/gradle.properties") properties else sources[path] },
            write = { path, content -> written[path] = content },
            writeForce = { path, content -> written[path] = content },
            exists = { path -> path in written || path == "/proj/gradle.properties" },
            isDirectory = { path -> path == "/proj" },
            report = {},
            resolveRustKotlinProperties = { RustKotlinProperties(projectNamespace = namespace) },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { emptyList() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateRawAbiMetadata = { _, _, _, _ -> CrateRawAbiMetadata() },
        )

        val outputs = written.filterKeys { it.endsWith(".kt") }
        val dest = "/proj/src/native/mingw/mingwMain/kotlin/io/github/kotlinmania/rustlang/std/os/windows/fs/Fs.kt"
        assertEquals(setOf(dest), outputs.keys)
        assertContains(outputs.getValue(dest), "backend(): Int = 1")
    }

    @Test
    fun unixBackendsRetainPosixAndWasiRoutesAndNarrowTheirChildren() {
        val platformModules =
            """
            cfg_select! {
                any(target_family = "unix", target_os = "wasi") => {
                    mod unix;
                    use unix as imp;
                }
                target_os = "windows" => { mod windows; }
                _ => {}
            }
            """.trimIndent()
        val unixModule =
            """
            mod shared;
            #[cfg(not(target_os = "wasi"))]
            mod posix_only;
            #[cfg(target_os = "wasi")]
            mod wasi_only;
            #[cfg(test)]
            mod tests;
            pub fn open() -> i32 { 0 }
            """.trimIndent()
        val sourceBody = "pub fn open() -> i32 { 0 }"
        val plan =
            collectModuleCfgPartitions(
                mapOf(
                    "lib.rs" to "mod sys;",
                    "sys/mod.rs" to "mod fd; mod fs;",
                    "sys/fd/mod.rs" to platformModules,
                    "sys/fd/unix.rs" to unixModule,
                    "sys/fs/mod.rs" to
                        """
                        $platformModules
                        #[cfg(all(any(target_family = "unix", target_os = "wasi"), not(target_os = "wasi")))]
                        mod posix_only;
                        """.trimIndent(),
                    "sys/fs/unix.rs" to unixModule,
                    "sys/fs/unix/shared.rs" to sourceBody,
                    "sys/fs/unix/posix_only.rs" to sourceBody,
                    "sys/fs/unix/wasi_only.rs" to sourceBody,
                    "sys/fs/unix/tests.rs" to "#[test] fn checks_open() {}",
                    "sys/fs/posix_only.rs" to sourceBody,
                    "sys/fs/windows.rs" to sourceBody,
                ),
            )

        val posix = "src/native/posix/posixMain"
        val wasi = "src/js/wasm/wasmWasiMain"
        val roots = listOf(posix, wasi)
        for (path in listOf("sys/fd/unix.rs", "sys/fs/unix.rs", "sys/fs/unix/shared.rs")) {
            assertEquals(roots, plan.partitionsForRelPath(path).map { it.mainRoot }, path)
        }
        val profiles = plan.partitionsForRelPath("sys/fs/unix.rs").map { CfgTargetProfile().forPartition(it, emptySet()) }
        assertEquals(setOf("unix"), profiles[0].targetFamilies)
        assertEquals("wasi", profiles[1].targetOs)
        assertEquals("wasm32", profiles[1].targetArch)
        assertEquals(32, profiles[1].pointerWidth)
        assertEquals(listOf(posix), plan.partitionsForRelPath("sys/fs/posix_only.rs").map { it.mainRoot })
        assertEquals(listOf(posix), plan.partitionsForRelPath("sys/fs/unix/posix_only.rs").map { it.mainRoot })
        assertEquals(listOf(wasi), plan.partitionsForRelPath("sys/fs/unix/wasi_only.rs").map { it.mainRoot })
        assertEquals(
            listOf("src/native/posix/posixTest", "src/js/wasm/wasmWasiTest"),
            plan.partitionsForRelPath("sys/fs/unix/tests.rs").map { it.testRoot },
        )
        assertEquals(listOf("src/native/mingw/mingwMain"), plan.partitionsForRelPath("sys/fs/windows.rs").map { it.mainRoot })
    }

    @Test
    fun oneRustInputEmitsDistinctPosixAndWasiKotlinThroughTheCli() {
        val namespace = "io.github.kotlinmania.rustlang.std"
        val source = "/crate/src/sys/fs/unix.rs"
        val properties = "/proj/gradle.properties"
        val sources =
            mapOf(
                "/crate/src/lib.rs" to "pub mod sys;",
                "/crate/src/sys/mod.rs" to "pub mod fs;",
                "/crate/src/sys/fs/mod.rs" to
                    """
                    cfg_select! {
                        any(target_family = "unix", target_os = "wasi") => { mod unix; }
                        _ => {}
                    }
                    """.trimIndent(),
                source to
                    """
                    #[cfg(target_family = "unix")]
                    pub fn posix_backend() -> i32 { 1 }
                    #[cfg(all(target_family = "wasm", target_os = "wasi"))]
                    pub fn wasi_backend() -> i32 { 2 }
                    """.trimIndent(),
            )
        val written = linkedMapOf<String, String>()
        runSingleFileCommand(
            args = arrayOf("translate", "-r", "-f", "-o", "/proj", source),
            read = sources::getValue,
            readExistingOrNull = { path -> if (path == properties) "project.namespace=$namespace\n" else sources[path] },
            write = { path, content -> written[path] = content },
            writeForce = { path, content -> written[path] = content },
            exists = { path -> path in written || path in sources || path == properties },
            isDirectory = { path -> path == "/proj" },
            report = {},
            resolveRustKotlinProperties = { RustKotlinProperties(projectNamespace = namespace) },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { emptyList() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateRawAbiMetadata = { _, _, _, _ -> CrateRawAbiMetadata() },
        )

        val outputPath = "kotlin/io/github/kotlinmania/rustlang/std/sys/fs/unix/Unix.kt"
        val posixPath = "/proj/src/native/posix/posixMain/$outputPath"
        val wasiPath = "/proj/src/js/wasm/wasmWasiMain/$outputPath"
        assertEquals(setOf(posixPath, wasiPath), written.keys.filter { it.endsWith(".kt") }.toSet())
        val posix = written.getValue(posixPath)
        val wasi = written.getValue(wasiPath)
        assertContains(posix, "fun posixBackend(): Int = 1")
        assertFalse(posix.contains("fun wasiBackend("))
        assertContains(wasi, "fun wasiBackend(): Int = 2")
        assertFalse(wasi.contains("fun posixBackend("))
    }

    @Test
    fun rustKotlinPropertiesPartitionOverridesRouteFeatureAndTestsToCustomFolders() {
        val mergedProps =
            requireNotNull(
                parseMergedRustKotlinProperties(
                    gradlePropsContent = "project.group=io.github.kotlinmania\nproject.namespace=io.github.kotlinmania.demo\n",
                    rustKotlinPropsContent = "partition.feature.metal=src/apple/metalMain|src/apple/metalTest\n",
                ),
            )
        val sources =
            mapOf(
                "/crate/src/lib.rs" to
                    """
                    #[cfg(feature = "metal")]
                    pub mod metal_backend;
                    """.trimIndent(),
                "/crate/src/metal_backend.rs" to
                    """
                    pub fn has_gpu() -> i32 { 7 }
                    #[cfg(test)]
                    mod tests {
                        #[test]
                        fn test_gpu() { assert_eq!(has_gpu(), 7); }
                    }
                    """.trimIndent(),
            )
        val written = linkedMapOf<String, String>()
        runSingleFileCommand(
            args = arrayOf("translate", "-r", "-f", "-o", "/proj", "/crate/src"),
            read = { path -> sources.getValue(path) },
            readExistingOrNull = { path ->
                if (path == "/proj/gradle.properties") "project.namespace=io.github.kotlinmania.demo\n" else null
            },
            write = { path, content -> written[path] = content },
            writeForce = { path, content -> written[path] = content },
            exists = { path -> path in written || path == "/proj/gradle.properties" },
            isDirectory = { path -> path == "/proj" || path == "/crate/src" },
            collectRustFiles = { sources.keys.sorted() },
            report = {},
            resolveRustKotlinProperties = { mergedProps },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { emptyList() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateRawAbiMetadata = { _, _, _, _ -> CrateRawAbiMetadata() },
        )

        assertTrue("/proj/src/apple/metalMain/kotlin/io/github/kotlinmania/demo/metalbackend/MetalBackend.kt" in written)
        assertTrue("/proj/src/apple/metalTest/kotlin/io/github/kotlinmania/demo/metalbackend/MetalBackendInlineTests.kt" in written)
    }
}
