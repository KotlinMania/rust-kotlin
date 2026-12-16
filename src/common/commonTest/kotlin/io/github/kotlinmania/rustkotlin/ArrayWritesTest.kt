package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains

/** A Rust array is a value, and a pointer or a slice of it is a view: what Kotlin copies has to behave the same. */
class ArrayWritesTest {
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
    fun whatACallWritesThroughAPointerIsReadBackIntoTheArray() {
        val kt =
            translate(
                """
                pub struct Elem { pub limbs: [u64; 6] }
                pub fn double(f: unsafe extern "C" fn(r: *mut u64, a: *const u64), a: &Elem) -> Elem {
                    let mut r = Elem { limbs: [0; 6] };
                    unsafe { f(r.limbs.as_mut_ptr(), a.limbs.as_ptr()) }
                    r
                }
                """,
            )
        assertContains(kt, "val subSlice0 = r.limbs.asMutPtr(); try { f(subSlice0, a.limbs.asPtr()) } finally {")
        assertContains(
            kt,
            "for (subIdx0 in r.limbs.indices) r.limbs[subIdx0] = " +
                "PrimitiveLayouts.U64.readNative(subSlice0.rawAddress + subIdx0 * PrimitiveLayouts.U64.strideBytes)",
        )
    }

    @Test
    fun aCopiedArrayIsNotSharedWithTheOriginal() {
        val kt =
            translate(
                """
                #[derive(Clone, Copy)]
                pub struct Elem { limbs: [u64; 4] }
                impl Elem { pub fn zero() -> Self { Elem { limbs: [0; 4] } } }
                pub fn from_table(d: &[Elem; 3], i: usize) -> Elem { let mut acc = d[i]; acc.limbs[0] += 1; acc }
                pub fn words(input: &[u32; 16]) -> [u32; 16] { let mut x = *input; x[0] = 1; x }
                pub fn table(a: &Elem) -> [Elem; 3] { let mut d = [Elem::zero(); 3]; d[0] = *a; d }
                pub fn by_value(mut h: [u64; 4]) -> [u64; 4] { h[0] += 1; h }
                """,
            )
        assertContains(kt, "fun clone(): Elem = Elem(limbs.copyOf())")
        assertContains(kt, "val acc = d[i].clone()")
        assertContains(kt, "val x = input.copyOf()")
        assertContains(kt, "MutableList(3) { repeatElem0.clone() }")
        assertContains(kt, "d[0] = a.clone()")
        assertContains(kt, "val h1 = h.copyOf()")
    }

    @Test
    fun aPartOfAnArrayHeldInALocalIsStoredAfterEachUse() {
        val kt =
            translate(
                """
                fn parse(bytes: &[u8], out: &mut [u64]) { out[0] = u64::from(bytes[0]); }
                pub fn parsed(limbs: &mut [u64; 6], bytes: &[u8], n: usize) -> usize {
                    let part = &mut limbs[2..n];
                    parse(bytes, part);
                    part[1] = 7;
                    n
                }
                pub fn last(limbs: &mut [u64; 6], bytes: &[u8]) -> u64 {
                    let part = &mut limbs[..3];
                    parse(bytes, part);
                    part[0]
                }
                """,
            )
        assertContains(kt, "val part = limbs.asList().subList(2, n).toMutableList()")
        assertContains(
            kt,
            """
            |    parse(bytes, part)
            |    for (partIdx in part.indices) limbs[(2) + partIdx] = part[partIdx]
            |    part[1] = 7uL
            |    for (partIdx in part.indices) limbs[(2) + partIdx] = part[partIdx]
            |    return n
            """.trimMargin(),
        )
        assertContains(kt, "val partsValue = part[0]")
    }

    @Test
    fun theLengthOfATypeNamedLimbDoesNotHideItsArray() {
        val kt =
            translate(
                """
                pub type Limb = u64;
                pub struct Elem { limbs: [Limb; 6] }
                fn add(a: &mut [Limb], b: &[Limb]) { a[0] += b[0]; }
                pub fn added(a: &mut Elem, b: &Elem, n: usize) { add(&mut a.limbs[..n], &b.limbs[..n]) }
                pub fn leak(a: &Elem, n: usize) -> &[Limb] { &a.limbs[..n] }
                """,
            )
        assertContains(kt, "val subSlice0 = a.limbs.slice(0 until n).toMutableList(); try { add(subSlice0, ((b.limbs).sliceArray(0 until n)).asList()) }")
        assertContains(kt, "fun leak(a: Elem, n: Int): List<Limb> = ((a.limbs).sliceArray(0 until n)).asList()")
    }

    private companion object {
        const val NAMESPACE = "io.github.kotlinmania.arrays"
    }
}
