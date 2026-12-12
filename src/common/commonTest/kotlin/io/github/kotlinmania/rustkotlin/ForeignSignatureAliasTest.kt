package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ForeignSignatureAliasTest {
    private val sourceRoot = "/crate/src"

    /** The shape of ring 0.17.14: a public alias that reaches a private, target-conditional one. */
    private val sources =
        mapOf(
            "$sourceRoot/lib.rs" to "mod bb;\nmod c;\nmod limb;\nmod arithmetic;\n",
            "$sourceRoot/bb/mod.rs" to
                """
                mod boolmask;
                mod leaky;
                mod word;

                pub(crate) use self::{boolmask::BoolMask, leaky::LeakyWord, word::Word};
                """.trimIndent(),
            "$sourceRoot/bb/leaky.rs" to
                """
                #[cfg(target_pointer_width = "64")]
                type CompilerWord = u64;

                #[cfg(target_pointer_width = "32")]
                type CompilerWord = u32;

                pub(crate) type LeakyWord = CompilerWord;
                """.trimIndent(),
            "$sourceRoot/bb/word.rs" to
                """
                use super::LeakyWord;

                pub(crate) type Word = LeakyWord;
                """.trimIndent(),
            "$sourceRoot/bb/boolmask.rs" to
                """
                use super::Word;

                #[repr(transparent)]
                pub struct BoolMask(Word);
                """.trimIndent(),
            "$sourceRoot/c.rs" to
                """
                use core::num::NonZeroUsize;

                pub(crate) type size_t = usize;
                pub(crate) type NonZero_size_t = NonZeroUsize;
                """.trimIndent(),
            "$sourceRoot/limb.rs" to
                """
                use crate::bb;

                pub type Limb = bb::Word;
                pub type LimbMask = bb::BoolMask;
                pub type Window = bb::Word;
                pub type LeakyWindow = bb::LeakyWord;
                """.trimIndent(),
            "$sourceRoot/arithmetic.rs" to
                """
                use crate::{c, limb::{Limb, LimbMask, Window}};

                extern "C" {
                    fn limbs_mul_add_limb(r: *mut Limb, a: *const Limb, b: Limb, num_limbs: c::size_t) -> Limb;
                    fn bn_gather5(out: *mut Limb, num: c::NonZero_size_t, table: *const Limb, power: Window);
                    fn limbs_less_than(a: *const Limb, b: *const Limb, num_limbs: c::NonZero_size_t) -> LimbMask;
                }
                """.trimIndent(),
        )

    private val output: Map<String, String> by lazy {
        runSplitCrateCommand(
            args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", sourceRoot),
            sources = sources,
            dirRoot = sourceRoot,
            metadataStripPrefix = "$sourceRoot/",
        )
    }

    private fun file(suffix: String): String = output.entries.single { it.key.endsWith(suffix) }.value

    @Test
    fun noFunctionOfTheSampleIsLeftUnbridgedOnAnyPlatform() {
        val actuals = output.filterKeys { it.endsWith("Actuals.kt") }
        assertEquals(6, actuals.size, actuals.keys.toString())
        for ((path, text) in actuals) {
            assertFalse("Unsupported C ABI" in text, "$path\n$text")
        }
    }

    @Test
    fun aPublicAliasThatReachesAPrivateOneCrossesAsTheIntegerItNames() {
        assertContains(
            file("arithmetic_wrapper.h"),
            "uint64_t sampleArithmeticLimbsMulAddLimb(void* r, void* a, uint64_t b, uint64_t numLimbs);",
        )
        assertContains(
            file("ArithmeticJvmActuals.kt"),
            "ArithmeticJniBridge.sampleArithmeticLimbsMulAddLimb(r.rawAddress, a.rawAddress, b.toLong(), numLimbs.toLong()).toULong()",
        )
        assertContains(
            file("ArithmeticNativeActuals.kt"),
            "sampleArithmeticLimbsMulAddLimb(r.rawAddress.toCPointer<ByteVar>(), a.rawAddress.toCPointer<ByteVar>(), b, numLimbs)",
        )
    }

    @Test
    fun aNonZeroIntegerCrossesAsTheIntegerItHolds() {
        // `usize` is as wide as a pointer in C; the Kotlin NonZeroUsize holds an Int, so it is widened at the call.
        assertContains(file("arithmetic_wrapper.h"), "void sampleArithmeticBnGather5(void* out, uint64_t num, void* table, uint64_t power);")
        assertContains(file("ArithmeticJvmActuals.kt"), "sampleArithmeticBnGather5(out.rawAddress, num.get().toLong(), table.rawAddress, power.toLong())")
        assertContains(file("ArithmeticNativeActuals.kt"), "num.get().toULong()")
    }

    @Test
    fun anAliasOfATransparentNewtypeIsBuiltFromTheIntegerCReturns() {
        assertContains(file("arithmetic_wrapper.h"), "uint64_t sampleArithmeticLimbsLessThan(void* a, void* b, uint64_t numLimbs);")
        assertContains(
            file("ArithmeticJvmActuals.kt"),
            "LimbMask(ArithmeticJniBridge.sampleArithmeticLimbsLessThan(a.rawAddress, b.rawAddress, numLimbs.get().toLong()).toULong())",
        )
        assertContains(file("ArithmeticNativeActuals.kt"), "LimbMask(sampleArithmeticLimbsLessThan(")
    }
}
