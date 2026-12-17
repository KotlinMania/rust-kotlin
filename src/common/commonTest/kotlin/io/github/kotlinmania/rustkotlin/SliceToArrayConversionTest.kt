package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains

class SliceToArrayConversionTest {
    private fun translate(source: String): String {
        val sourceRoot = "/crate/src"
        return runSplitCrateCommand(
            args = arrayOf("-r", "--force", "-p", NAMESPACE, "-o", "/crate/out", sourceRoot),
            sources = mapOf("$sourceRoot/lib.rs" to source.trimIndent()),
            dirRoot = sourceRoot,
            metadataStripPrefix = "$sourceRoot/",
        ).values.joinToString("\n")
    }

    @Test
    fun aSliceOfAnotherLengthIsNotConverted() {
        val kt =
            translate(
                """
                const BLOCK_LEN: usize = 16;
                pub struct Unspecified;
                pub fn key(value: &[u8]) -> Result<[u8; 32], Unspecified> {
                    let raw: [u8; 32] = value.try_into().map_err(|_| Unspecified)?;
                    Ok(raw)
                }
                pub fn key_ref(value: &[u8]) -> &[u8; BLOCK_LEN] { value.try_into().unwrap() }
                """,
            )
        assertContains(
            kt,
            "run { val slice = value; if (slice.size == 32) Result.Ok<UByteArray, TryFromSliceError>(slice.toUByteArray()) " +
                "else Result.Err<UByteArray, TryFromSliceError>(TryFromSliceError(Unit)) }",
        )
        assertContains(kt, "run { val slice = value; check(slice.size == BLOCK_LEN.toIndex()); slice.toUByteArray() }")
    }

    @Test
    fun theLengthComesFromWhereTheArrayIsUsed() {
        val kt =
            translate(
                """
                pub type Seed = [u8; 32];
                pub struct Halves { prefix: [u8; 16], seed: Seed }
                fn takes(key: &[u8; 16]) -> u8 { key[0] }
                fn from_seed(seed: &Seed) -> u8 { seed[0] }
                pub fn pass(value: &[u8]) -> u8 { takes(value.try_into().unwrap()) }
                pub fn halves(h: &[u8], seed: Seed) -> Halves { Halves { prefix: h.try_into().unwrap(), seed } }
                pub fn seeded(seed: &[u8]) -> Result<u8, core::array::TryFromSliceError> {
                    let seed = seed.try_into()?;
                    Ok(from_seed(seed))
                }
                """,
            )
        assertContains(kt, "takes(run { val slice = value; check(slice.size == 16); slice.toUByteArray() })")
        assertContains(kt, "prefix = run { val slice = h; check(slice.size == 16); slice.toUByteArray() }")
        assertContains(kt, "run { val slice = seed; if (slice.size == 32) Result.Ok<UByteArray, TryFromSliceError>(slice.toUByteArray())")
    }

    @Test
    fun aMutableArrayMadeFromASliceIsWrittenBackToIt() {
        val kt =
            translate(
                """
                fn fill(out: &mut [u8; 32]) { out[0] = 1; }
                pub fn filled(out: &mut [u8]) -> Result<(), core::array::TryFromSliceError> {
                    let out = out.try_into()?;
                    fill(out);
                    Ok(())
                }
                """,
            )
        assertContains(kt, "if (slice.size == 32) Result.Ok<MutableList<UByte>, TryFromSliceError>(slice)")
        assertContains(
            kt,
            "run { val subSlice0 = out1.toUByteArray(); try { fill(subSlice0) } " +
                "finally { for (subIdx0 in subSlice0.indices) out1[subIdx0] = subSlice0[subIdx0] } }",
        )
    }

    @Test
    fun anArraySplitInTwoIsWrittenThroughBothParts() {
        val kt =
            translate(
                """
                pub fn split(n: u8) -> [u8; 16] {
                    let mut block = [0u8; 16];
                    let (a, b) = block.split_at_mut(8);
                    a[0] = n;
                    b[0] = n;
                    block
                }
                """,
            )
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.slice.splitAtMut")
        assertContains(kt, "val (a, b) = block.chunksExactMut((block.size + 1).toUsize()).intoRemainder().splitAtMut(8u.toUsize())")
    }

    private companion object {
        const val NAMESPACE = "io.github.kotlinmania.sample"
    }
}
