package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains

class IntegerConversionLoweringTest {
    private fun translate(sources: Map<String, String>): String {
        val sourceRoot = "/crate/src"
        return runSplitCrateCommand(
            args = arrayOf("-r", "--force", "-p", NAMESPACE, "-o", "/crate/out", sourceRoot),
            sources = sources.mapKeys { "$sourceRoot/${it.key}" }.mapValues { it.value.trimIndent() },
            dirRoot = sourceRoot,
            metadataStripPrefix = "$sourceRoot/",
        ).values.joinToString("\n")
    }

    private fun translate(source: String): String = translate(mapOf("lib.rs" to source))

    @Test
    fun anOperationOnWrappingIntegersWrapsTheResult() {
        val kt =
            translate(
                """
                use core::num::Wrapping;
                type W32 = Wrapping<u32>;
                pub fn parity(x: W32, y: W32, z: W32) -> W32 { x ^ y ^ z }
                pub fn mix(h: &mut [W32; 8], a: W32) {
                    h[0] += a;
                    h[1] = (h[0] & a) + !a;
                }
                pub fn narrow(x: Wrapping<u8>, n: usize) -> Wrapping<u8> { (x + x) << n }
                pub fn below(x: Wrapping<usize>, n: usize) -> bool { x < Wrapping(n) }
                """,
            )
        assertContains(kt, "Wrapping((x.value xor y.value) xor z.value)")
        assertContains(kt, "h[0u.toUsize()] = Wrapping(h[0u.toUsize()].value + a.value)")
        assertContains(kt, "h[1u.toUsize()] = Wrapping((h[0u.toUsize()].value and a.value) + a.value.inv())")
        assertContains(kt, "Wrapping((((x.value.toUInt() + x.value.toUInt()).toUByte()).toUInt() shl (n.toInt() and 7)).toUByte())")
        assertContains(kt, "= x.value < n")
    }

    @Test
    fun aConversionToAnotherNameOfAnIntegerConverts() {
        val kt =
            translate(
                """
                type Limb = u64;
                pub fn flag(b: bool) -> Limb { Limb::from(b) }
                pub fn bit(b: bool) -> u32 { b.into() }
                pub fn wide(b: u32) -> Limb { Limb::from(b) }
                """,
            )
        assertContains(kt, "fun flag(b: Boolean): Limb = (if (b) 1.toULong() else 0.toULong())")
        assertContains(kt, "fun bit(b: Boolean): UInt = (if (b) 1.toUInt() else 0.toUInt())")
        assertContains(kt, "fun wide(b: UInt): Limb = b.toULong()")
    }

    @Test
    fun bytesOfAnAliasedIntegerAreThatIntegersBytes() {
        val kt =
            translate(
                """
                use core::num::{NonZeroU32, NonZeroUsize};
                type Limb = u64;
                pub struct Empty;
                pub fn bytes() -> fn(Limb) -> [u8; 8] { Limb::to_be_bytes }
                pub fn count(n: usize) -> Result<NonZeroUsize, Empty> { NonZeroUsize::new(n).ok_or(Empty) }
                pub fn remaining(iterations: NonZeroU32) -> u32 { iterations.into() }
                """,
            )
        assertContains(kt, "value: ULong -> RustArray.of(PrimitiveLayouts.U8, (value shr 56).toUByte()")
        assertContains(kt, "fun remaining(iterations: NonZeroU32): UInt = iterations.get()")
    }

    @Test
    fun aPrivateItemOfAModuleIsImportedFromThatModule() {
        val kt =
            translate(
                mapOf(
                    "lib.rs" to "pub mod digest;",
                    "digest.rs" to "mod sha2;\nenum BlockLen { A, B }\npub fn f() -> usize { sha2::sha2_32::LEN }",
                    "digest/sha2/mod.rs" to "use super::BlockLen;\npub mod sha2_32;\npub(super) const X: BlockLen = BlockLen::A;",
                    "digest/sha2/sha2_32.rs" to
                        "use super::BlockLen;\npub const LEN: usize = 1;\npub(in super::super) const B: BlockLen = BlockLen::B;",
                ),
            )
        assertContains(kt, "import $NAMESPACE.digest.BlockLen")
        check("import $NAMESPACE.BlockLen" !in kt) { kt }
    }

    private companion object {
        const val NAMESPACE = "io.github.kotlinmania.sample"
    }
}
