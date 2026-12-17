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
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.slice.chunksExactMut")
        assertContains(kt, "val k = UByteArray(32) { 0u.toUByte() }\n    fill(k.chunksExactMut((k.size + 1).toUsize()).intoRemainder())\n    return k")
        assertContains(kt, "val k = UByteArray(4) { 0u.toUByte() }\n    fill(k.chunksExactMut((k.size + 1).toUsize()).intoRemainder())\n    return k")
        assertContains(kt, "fun lent(k: UByteArray) {\n    fill(k.chunksExactMut((k.size + 1).toUsize()).intoRemainder())")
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
        assertContains(kt, "fun asMutBytes(): MutableList<UByte> = this.bytes.chunksExactMut((this.bytes.size + 1).toUsize()).intoRemainder()")
        assertContains(kt, "val c = b.chunksExactMut((b.size + 1).toUsize()).intoRemainder().subList(0, n.toIndex())")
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
        assertContains(
            kt,
            "run { val subSlice0 = r.toMutableList(); try { fill(subSlice0) } finally { for (subIdx0 in subSlice0.indices) r[subIdx0] = subSlice0[subIdx0] } }",
        )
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
        assertContains(kt, "fun read(w: List<W>)")
        assertContains(kt, "fun mix(w: MutableList<W>)")
    }

    private companion object {
        const val NAMESPACE = "io.github.kotlinmania.sample"
    }
}
