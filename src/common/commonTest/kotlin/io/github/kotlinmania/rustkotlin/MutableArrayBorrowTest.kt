package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class MutableArrayBorrowTest {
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
    fun whatACalleeWritesReachesTheArrayItWasLent() {
        val kt =
            translate(
                """
                pub fn fill(out: &mut [u8]) { out[0] = 1; }
                pub fn local() -> [u8; 32] { let mut k = [0u8; 32]; fill(&mut k); k }
                pub fn untyped() -> [u8; 4] { let mut k = [0; 4]; fill(&mut k[..]); k }
                pub fn lent(k: &mut [u8; 32]) { fill(k); }
                """,
            )
        assertFalse("chunksExactMut" in kt, kt)
        assertContains(kt, "val k = RustArray.zeroed(32, PrimitiveLayouts.U8)\n    fill(k)\n    return k")
        assertContains(kt, "val k = RustArray.zeroed(4, PrimitiveLayouts.U8)\n    fill(k.asMutSlice())\n    return k")
        assertContains(kt, "fun lent(k: SliceMut<UByte>) {\n    fill(k)")
        assertFalse("toMutableList()" in kt, kt)
    }

    @Test
    fun aBorrowedPartOfAnArrayIsThatPartOfTheArray() {
        val kt =
            translate(
                """
                pub struct Buffer { bytes: [u8; 8] }
                impl Buffer {
                    pub fn as_mut_bytes(&mut self) -> &mut [u8] { &mut self.bytes[..] }
                }
                pub fn head(b: &mut [u8; 64], n: usize) -> &mut [u8] { let c = &mut b[..n]; c }
                """,
            )
        assertContains(kt, "public open fun asMutBytes(): SliceMut<UByte> = this.bytes.asMutSlice()")
        assertContains(kt, "val c = b.sliceMut(RangeTo(end = n))")
    }

    @Test
    fun anArrayWithoutAViewIsWrittenBack() {
        val kt =
            translate(
                """
                pub fn fill(out: &mut [u64]) { out[0] = 1; }
                pub fn local() -> [u64; 4] { let mut r = [0; 4]; fill(&mut r); r }
                """,
            )
        assertContains(kt, "fill(r)")
    }

    @Test
    fun aMutableArrayOfStructsIsAMutableList() {
        val kt =
            translate(
                """
                pub struct W(pub u32);
                pub fn read(w: &[W; 16]) -> u32 { w[0].0 }
                pub fn mix(w: &mut [W; 16]) { w[0] = W(1); }
                """,
            )
        assertContains(kt, "fun read(w: SliceRef<W>)")
        assertContains(kt, "fun mix(w: SliceMut<W>)")
    }

    private companion object {
        const val NAMESPACE = "io.github.kotlinmania.sample"
    }
}
