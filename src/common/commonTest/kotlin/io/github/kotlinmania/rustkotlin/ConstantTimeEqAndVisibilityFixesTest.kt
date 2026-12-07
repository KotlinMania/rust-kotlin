package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class ConstantTimeEqAndVisibilityFixesTest {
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
        assertContains(kt, "internal fun helperNe(a: List<UByte>, b: List<UByte>): UByte")
        assertFalse(kt.contains("public fun helperNe("), "Private Rust fn must not emit public fun:\n$kt")
        assertContains(kt, "public fun constantTimeEq(a: List<UByte>, b: List<UByte>): Boolean")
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
        assertContains(kt, "check(constantTimeEq16(UByteArray(16) { 3u.toUByte() }, UByteArray(16) { 3u.toUByte() }))")
        assertFalse(kt.contains("ExperimentalUnsignedTypes.cls"), "Must never mangle ::class to .cls:\n$kt")
        assertFalse(kt.contains("doctestEntry"), "Doctest wrapper must unwrap cleanly even with @file:OptIn:\n$kt")
        assertContains(kt, "@file:OptIn(ExperimentalUnsignedTypes::class)")
    }
}
