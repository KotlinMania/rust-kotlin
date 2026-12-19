package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.github.kotlinmania.io.files.Path as KmPath

class ConstantTimeEqAndVisibilityFixesTest {
    private fun deleteTree(path: KmPath) {
        val meta = SystemFileSystem.metadataOrNull(path) ?: return
        if (meta.isDirectory) {
            for (child in SystemFileSystem.list(path)) {
                deleteTree(child)
            }
        }
        SystemFileSystem.delete(path, mustExist = false)
    }

    private fun writeFile(path: KmPath, content: String) {
        path.parent?.let { SystemFileSystem.createDirectories(it) }
        SystemFileSystem.sink(path).buffered().use { it.writeString(content) }
    }

    @Test
    fun privateTopLevelFunctionsEmitInternalWhilePublicAndTestFunctionsRemainPublic() {
        val rust =
            """
            fn helper_ne(a: &[u8], b: &[u8]) -> u8 {
                let mut acc = 0u8;
                for i in 0..a.len() {
                    acc |= a[i] ^ b[i];
                }
                acc
            }

            pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
                a.len() == b.len() && helper_ne(a, b) == 0
            }

            #[test]
            fn smoke_check() {
                assert!(constant_time_eq(b"a", b"a"));
            }
            """.trimIndent()

        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "internal fun helperNe(a: SliceRef<UByte>, b: SliceRef<UByte>): UByte")
        assertFalse(kt.contains("public fun helperNe("), "Private Rust fn must not emit public fun:\n$kt")
        assertContains(kt, "public fun constantTimeEq(a: SliceRef<UByte>, b: SliceRef<UByte>): Boolean")
        assertContains(kt, "@kotlin.test.Test\n    public fun smokeCheck()")
    }

    @Test
    fun commonMainPrefersPortableBlackBoxOverTargetArchInlineAsmSiblings() {
        val rust =
            """
            #[cfg(any(target_arch = "x86", target_arch = "x86_64"))]
            #[cfg(not(miri))]
            #[inline]
            fn optimizer_hide(mut value: u8) -> u8 {
                unsafe {
                    core::arch::asm!("/* {0} */", inout(reg_byte) value, options(pure, nomem, nostack, preserves_flags));
                    value
                }
            }

            #[cfg(any(
                target_arch = "arm",
                target_arch = "aarch64",
                target_arch = "riscv32",
                target_arch = "riscv64"
            ))]
            #[cfg(not(miri))]
            #[inline]
            fn optimizer_hide(mut value: u8) -> u8 {
                unsafe {
                    core::arch::asm!("/* {0} */", inout(reg) value, options(pure, nomem, nostack, preserves_flags));
                    value
                }
            }

            #[cfg(any(
                not(any(
                    target_arch = "x86",
                    target_arch = "x86_64",
                    target_arch = "arm",
                    target_arch = "aarch64",
                    target_arch = "riscv32",
                    target_arch = "riscv64",
                )),
                miri,
            ))]
            #[inline(never)]
            fn optimizer_hide(value: u8) -> u8 {
                core::hint::black_box(value)
            }

            pub fn check_byte(x: u8) -> bool {
                optimizer_hide(x) == 0
            }
            """.trimIndent()

        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.hint.blackBox")
        assertContains(kt, "internal fun optimizerHide(value: UByte): UByte")
        assertContains(kt, "return blackBox(value)")
        assertFalse(kt.contains("return run {"), "Must not pick inline asm! Unit no-op branch in commonMain:\n$kt")
    }

    @Test
    fun kdocDoctestsUnwrapFileOptInAndPreserveKotlinClassLiterals() {
        val rust =
            """
            /// Compares two fixed-size byte strings.
            ///
            /// # Examples
            ///
            /// ```
            /// assert!(constant_time_eq_16(&[3u8; 16], &[3u8; 16]));
            /// assert!(!constant_time_eq_16(&[3u8; 16], &[7u8; 16]));
            /// ```
            ///
            /// ```
            /// fn demo() {
            ///     let bytes: [u8; 4] = [1u8, 2u8, 3u8, 4u8];
            ///     assert!(bytes[0] == 1u8);
            /// }
            /// ```
            pub fn constant_time_eq_16(a: &[u8; 16], b: &[u8; 16]) -> bool {
                a[0] == b[0]
            }
            """.trimIndent()

        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "check(constantTimeEq16(RustArray.filled(16, 3u.toUByte(), PrimitiveLayouts.U8), RustArray.filled(16, 3u.toUByte(), PrimitiveLayouts.U8)))")
        assertFalse(kt.contains("ExperimentalUnsignedTypes.cls"), "Must never mangle ::class to .cls:\n$kt")
        assertFalse(kt.contains("doctestEntry"), "Doctest wrapper must unwrap cleanly even with @file:OptIn:\n$kt")
        assertFalse(kt.contains("@file:OptIn(ExperimentalUnsignedTypes::class)"))
    }

    @Test
    fun cfgTestModRootSplitsRouteToCommonTestAndFeatureFlagsPreserveTargetArchPartitions() {
        val root = KmPath("build/test-scratch/memchr-routing-fixes")
        deleteTree(root)
        try {
            val repo = KmPath(root, "memchr-demo-kotlin")
            writeFile(KmPath(repo, "settings.gradle.kts"), "rootProject.name = \"memchr-demo-kotlin\"\n")
            writeFile(
                KmPath(repo, "gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=memchr-demo-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.memchrdemo
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(repo, "tmp/memchr_demo/Cargo.toml"),
                """
                [package]
                name = "memchr_demo"
                version = "0.1.0"
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(repo, "tmp/memchr_demo/src/lib.rs"),
                """
                #[cfg(test)]
                mod tests;

                #[cfg(feature = "std")]
                pub mod std_helpers;

                pub mod arch;
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(repo, "tmp/memchr_demo/src/std_helpers.rs"),
                "pub fn from_std() -> usize { 1 }\n",
            )
            writeFile(
                KmPath(repo, "tmp/memchr_demo/src/tests/mod.rs"),
                "mod sub;\n",
            )
            writeFile(
                KmPath(repo, "tmp/memchr_demo/src/tests/sub/mod.rs"),
                """
                pub const SEED_VAL: usize = 42;
                pub struct SeedCase {
                    pub value: usize,
                }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(repo, "tmp/memchr_demo/src/arch/mod.rs"),
                """
                pub mod all;
                #[cfg(target_arch = "aarch64")]
                pub mod aarch64;
                #[cfg(target_arch = "x86_64")]
                pub mod x86_64;
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(repo, "tmp/memchr_demo/src/arch/all.rs"),
                "pub fn fallback_find() -> usize { 0 }\n",
            )
            writeFile(
                KmPath(repo, "tmp/memchr_demo/src/arch/aarch64/neon.rs"),
                "pub fn neon_find() -> usize { 1 }\n",
            )
            writeFile(
                KmPath(repo, "tmp/memchr_demo/src/arch/x86_64/avx2.rs"),
                "pub fn avx2_find() -> usize { 2 }\n",
            )

            runSingleFileCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        "--cfg",
                        "feature=std",
                        "--cfg",
                        "feature=alloc",
                        "-p",
                        "io.github.kotlinmania.memchrdemo",
                        KmPath(repo, "tmp/memchr_demo/src").toString(),
                        "-o",
                        repo.toString(),
                    ),
                report = {},
            )

            // 1. Split mod.rs files under #[cfg(test)] mod tests; must route to commonTest, NOT commonMain
            val testSubConstants =
                KmPath(repo, "src/common/commonTest/kotlin/io/github/kotlinmania/memchrdemo/tests/sub/SubConstants.kt")
            val testSubStructs =
                KmPath(repo, "src/common/commonTest/kotlin/io/github/kotlinmania/memchrdemo/tests/sub/SubStructs.kt")
            val wrongMainSubConstants =
                KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/memchrdemo/tests/sub/SubConstants.kt")
            val wrongMainSubStructs =
                KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/memchrdemo/tests/sub/SubStructs.kt")
            assertTrue(SystemFileSystem.metadataOrNull(testSubConstants)?.isRegularFile == true, "Expected $testSubConstants in commonTest")
            assertTrue(SystemFileSystem.metadataOrNull(testSubStructs)?.isRegularFile == true, "Expected $testSubStructs in commonTest")
            assertFalse(SystemFileSystem.metadataOrNull(wrongMainSubConstants)?.isRegularFile == true, "Must not emit $wrongMainSubConstants in commonMain")
            assertFalse(SystemFileSystem.metadataOrNull(wrongMainSubStructs)?.isRegularFile == true, "Must not emit $wrongMainSubStructs in commonMain")
            assertFalse(readKmFileText(testSubConstants).contains("port-lint:"), "Split mod.rs must not emit port-lint header")

            // 2. Explicitly enabled --cfg feature=std promotes std_helpers to commonMain, while target_arch partitions STAY out of commonMain!
            val stdHelpersMain =
                KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/memchrdemo/stdhelpers/StdHelpers.kt")
            val neonTarget =
                KmPath(repo, "src/targets/aarch64/aarch64Main/kotlin/io/github/kotlinmania/memchrdemo/arch/aarch64/neon/Neon.kt")
            val avx2Target =
                KmPath(repo, "src/targets/x86_64/x86_64Main/kotlin/io/github/kotlinmania/memchrdemo/arch/x8664/avx2/Avx2.kt")
            val wrongMainNeon =
                KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/memchrdemo/arch/aarch64/neon/Neon.kt")
            val wrongMainAvx2 =
                KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/memchrdemo/arch/x8664/avx2/Avx2.kt")
            assertTrue(SystemFileSystem.metadataOrNull(stdHelpersMain)?.isRegularFile == true, "Expected --cfg feature=std in commonMain")
            assertTrue(SystemFileSystem.metadataOrNull(neonTarget)?.isRegularFile == true, "Expected aarch64 module in src/targets/aarch64/aarch64Main")
            assertTrue(SystemFileSystem.metadataOrNull(avx2Target)?.isRegularFile == true, "Expected x86_64 module in src/targets/x86_64/x86_64Main")
            assertFalse(SystemFileSystem.metadataOrNull(wrongMainNeon)?.isRegularFile == true, "Must not emit aarch64 SIMD in commonMain")
            assertFalse(SystemFileSystem.metadataOrNull(wrongMainAvx2)?.isRegularFile == true, "Must not emit x86_64 SIMD in commonMain")
        } finally {
            deleteTree(root)
        }
    }
}
