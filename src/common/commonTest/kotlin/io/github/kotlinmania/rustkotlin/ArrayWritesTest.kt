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
        assertContains(kt, "withStackFrame { callFrame -> val subSlice0 = callFrame.allocMutPtr(r.limbs); val subSlice1 = callFrame.allocPtr(a.limbs); try { f(subSlice0, subSlice1) } finally {")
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
    fun aPartOfAnArrayHeldInALocalIsThePlaceInTheArray() {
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
        assertContains(kt, "override fun set(index: Int, element: ULong): ULong = array[index].also { array[index] = element }")
        assertContains(kt, "}.subList(2, n.toIndex())\n    parse(bytes, part)\n    part[1] = 7uL\n    return n\n")
        assertContains(kt, "}.subList(0, 3)\n    parse(bytes, part)\n    return part[0]\n")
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
        assertContains(kt, "val subSlice0 = a.limbs.slice(0 until n.toIndex()).toMutableList(); try { add(subSlice0, ((b.limbs).sliceArray(0 until n.toIndex())).asList()) }")
        assertContains(kt, "fun leak(a: Elem, n: Usize): List<Limb> = ((a.limbs).sliceArray(0 until n.toIndex())).asList()")
    }

    @Test
    fun aLoopOverTwoSequencesWritesTheElementsOfTheFirst() {
        val kt =
            translate(
                """
                pub fn negate(r: &mut [u64], a: &[u64]) { r.iter_mut().zip(a.iter()).for_each(|(r, &a)| { *r = !a; }); }
                pub fn fill(out: &mut [u8], bytes: impl Iterator<Item = u8>) {
                    out.iter_mut().zip(bytes).for_each(|(o, i)| { *o = i; });
                }
                pub fn add(x: &mut [u32; 16], input: &[u32; 16]) {
                    for (x, input) in x.iter_mut().zip(input.iter()) { *x = x.wrapping_add(*input); }
                }
                """,
            )
        assertContains(kt, "r1[i] = a1.inv()")
        assertContains(kt, "if (!zipIter1.hasNext()) break")
        assertContains(kt, "out[zipIdx] = i")
        assertContains(kt, "for (i in 0 until minOf(x1.size, input.size)) {")
        assertContains(kt, "x1[i] = x1[i].wrappingAdd(input1)")
    }

    @Test
    fun aValueStoredThroughAReferenceReachesTheCallersArray() {
        val kt =
            translate(
                """
                type State = [u32; 16];
                pub fn set(state: &mut State, v: [u32; 16]) { *state = v; }
                pub fn started(input: &State) -> State { let mut x = *input; x[0] = 1; x }
                pub fn pad(block: &mut [u8], n: usize) -> usize {
                    match block.get_mut(n..) {
                        Some([separator, padding @ ..]) => { *separator = 0x80; padding.len() }
                        _ => 0,
                    }
                }
                """,
            )
        assertContains(kt, "(v).copyInto(state1)")
        assertContains(kt, "val x = input.copyOf()")
        assertContains(kt, "matchVal[0] = separator")
    }

    @Test
    fun aTypeNamedLikeA128BitIntegerIsImportedUnderAnotherName() {
        val sourceRoot = "/crate/src"
        val kt =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", NAMESPACE, "-o", "/crate/out", sourceRoot),
                sources =
                    mapOf(
                        "$sourceRoot/lib.rs" to "pub mod ffi;\npub mod fallback;\n",
                        "$sourceRoot/ffi.rs" to "pub struct U128 { pub hi: u64, pub lo: u64 }\n",
                        "$sourceRoot/fallback.rs" to
                            "use super::ffi::U128;\npub struct Key { h: U128 }\n" +
                            "pub fn mul(a: u64, b: u64) -> u128 { u128::from(a) * u128::from(b) }\n",
                    ),
                dirRoot = sourceRoot,
                metadataStripPrefix = "$sourceRoot/",
            ).values.joinToString("\n")
        assertContains(kt, "import $NAMESPACE.ffi.U128 as FfiU128")
        assertContains(kt, "h: FfiU128")
        assertContains(kt, "fun mul(a: ULong, b: ULong): U128")
    }

    private companion object {
        const val NAMESPACE = "io.github.kotlinmania.arrays"
    }

    @Test
    fun numbersThatComeInObjectsAreSetOneAtATime() {
        val kt =
            translate(
                """
                fn word(x: u8) -> u64 { x as u64 }
                pub fn passed(f: impl Fn(u8) -> u64) -> [u64; 2] { [f(1), f(2)] }
                pub fn listed(words: &[Vec<u64>; 1]) -> [u64; 2] { [words[0][0], words[0][1]] }
                pub fn found(a: Option<u64>) -> [u64; 2] { [a.unwrap(), 0] }
                pub fn plain(a: &[u64; 2]) -> [u64; 3] { [a[1], a[0], word(1)] }
                """,
            )
        assertContains(kt, "= ULongArray(2).also { elems0 -> elems0[0] = f(1u.toUByte()); elems0[1] = f(2u.toUByte()) }")
        assertContains(kt, ".also { elems1 -> elems1[0] = words[0].get(0u.toUsize()); elems1[1] = words[0].get(1u.toUsize()) }")
        assertContains(kt, "= ULongArray(2).also { elems2 -> elems2[0] = a!!; elems2[1] = 0uL }")
        assertContains(kt, "= ulongArrayOf(a[1], a[0], word(1u.toUByte()))")
    }
}
