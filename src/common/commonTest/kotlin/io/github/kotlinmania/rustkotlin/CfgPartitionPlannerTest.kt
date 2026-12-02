package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CfgPartitionPlannerTest {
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
            )
        val written = linkedMapOf<String, String>()
        val props = "project.namespace=io.github.kotlinmania.osdemo\n"
        val rustProps =
            RustKotlinProperties(
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.osdemo",
            )
        runSingleFileCommand(
            args = arrayOf("translate", "-r", "-f", "-o", "/proj", "/crate/src"),
            read = { path -> sources.getValue(path) },
            readExistingOrNull = { path -> if (path == "/proj/gradle.properties") props else null },
            write = { path, content -> written[path] = content },
            writeForce = { path, content -> written[path] = content },
            exists = { path -> path in written || path == "/proj/gradle.properties" },
            isDirectory = { path -> path == "/proj" || path == "/crate/src" },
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
