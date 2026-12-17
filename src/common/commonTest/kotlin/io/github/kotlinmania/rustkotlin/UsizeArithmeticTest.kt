package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

/**
 * A `usize` is the library's `Usize` and an `isize` its `Isize`. Their methods are Rust's, so a call is written as the Rust has it.
 */
class UsizeArithmeticTest {
    private val text by lazy { renderSingleKotlinFile(SOURCE).text }

    @Test
    fun aCheckedDifferenceIsTheLibrarysOwn() {
        assertContains(text, "public fun rest(total: Usize, used: Usize): Usize? {\n    return total.checkedSub(used)")
        assertContains(text, "public open fun len(): Usize? {\n        return this.end.checkedSub(this.start)")
        for (signature in listOf("path(a: Usize, b: Usize): Usize?", "aliased(a: Len, b: Len): Len?", "generic(a: Usize, b: Usize): Usize?")) {
            assertContains(text, "public fun $signature {\n    return a.checkedSub(b)")
        }
        assertContains(text, "public fun signed(a: Isize, b: Isize): Isize? {\n    return a.checkedSub(b)")
    }

    @Test
    fun nothingIsAddedToADifference() {
        assertContains(text, "return a.saturatingSub(b) + a.wrappingSub(b) / 2u")
        assertContains(text, "a?.let({ it -> it.saturatingSub(n) })")
        assertContains(text, ".saturatingSub(b))")
        assertContains(text, "this.n = this.n.saturatingSub(n)")
        assertContains(text, "m = (m.checkedSub(by) ?: 0u.toUsize())")
        assertContains(text, "public fun over(a: Usize, b: Usize): Pair<Usize, Boolean> {\n    return a.overflowingSub(b)")
        assertFalse("coerceAtLeast" in text, text)
        assertFalse("takeIf" in text, text)
    }

    @Test
    fun aSignedStepKeepsItsName() {
        assertContains(text, "public fun moved(a: Usize, b: Isize): Usize? {\n    return a.checkedAddSigned(b)")
        assertContains(text, "public fun movedSat(a: Usize, b: Isize): Usize {\n    return a.saturatingAddSigned(b)")
        assertContains(text, "public fun diff(a: Usize, b: Usize): Usize {\n    return a.absDiff(b)")
        for (name in listOf("absDiff", "checkedAddSigned", "saturatingAddSigned", "overflowingSub")) {
            assertContains(text, "import io.github.kotlinmania.rustlang.core.num.$name\n")
        }
    }

    @Test
    fun theLargestSizeIsTheTypesOwn() {
        val limits = renderSingleKotlinFile(LIMITS).text
        assertContains(limits, "public val BYTES: Usize = Usize.MAX_VALUE / 8u")
        assertContains(limits, "public val ITEMS: Usize = Usize.MAX_VALUE / sizeOf<ULong>(typeLayoutT = PrimitiveLayouts.U64)")
        assertContains(limits, "public val ONES: Usize = Usize.MAX_VALUE / 255u")
    }

    private companion object {
        const val SOURCE = """
pub struct Span { pub start: usize, pub end: usize }
impl Span {
    pub fn len(&self) -> Option<usize> { self.end.checked_sub(self.start) }
    pub fn area(&self, width: usize) -> Option<usize> { self.end.checked_mul(width) }
    pub fn after(&self, n: usize) -> Option<usize> { self.end.checked_add(n) }
}
pub fn rest(total: usize, used: usize) -> Option<usize> {
    total.checked_sub(used)
}
pub fn tail<'a>(data: &'a [u8], n: usize) -> Result<&'a [u8], ()> {
    let at = data.len().checked_sub(n).ok_or(())?;
    Ok(&data[at..])
}
pub fn next(n: usize) -> usize {
    n.checked_add(1).unwrap_or(0)
}
pub fn both(a: usize, b: usize) -> usize {
    a.saturating_sub(b) + a.wrapping_sub(b) / 2
}
pub fn over(a: usize, b: usize) -> (usize, bool) {
    a.overflowing_sub(b)
}
pub fn signed(a: isize, b: isize) -> Option<isize> { a.checked_sub(b) }
pub fn quotient(a: usize, b: usize) -> Option<usize> { a.checked_div(b) }
pub fn power(a: usize, b: u32) -> Option<usize> { a.checked_pow(b) }
pub fn moved(a: usize, b: isize) -> Option<usize> { a.checked_add_signed(b) }
pub fn moved_sat(a: usize, b: isize) -> usize { a.saturating_add_signed(b) }
pub fn path(a: usize, b: usize) -> Option<usize> { usize::checked_sub(a, b) }
pub fn path_sat(a: usize, b: usize) -> usize { usize::saturating_sub(a, b) }
pub fn passed(a: Option<usize>, n: usize) -> Option<usize> { a.map(|it| it.saturating_sub(n)) }
pub fn many(a: &[usize], n: usize) -> Vec<usize> { a.iter().map(|x| x.saturating_sub(n + 1)).collect() }
pub fn diff(a: usize, b: usize) -> usize { a.abs_diff(b) }
pub fn under(a: usize, b: usize, c: usize) -> bool { a.wrapping_sub(b) < c }
pub type Len = usize;
pub fn aliased(a: Len, b: Len) -> Option<Len> { a.checked_sub(b) }
pub fn generic<T: Into<usize>>(a: T, b: usize) -> Option<usize> { a.into().checked_sub(b) }
pub fn held(a: &mut usize, b: usize) { *a = a.saturating_sub(b); }
pub struct Left { pub n: usize }
impl Left {
    pub fn take(&mut self, n: usize) { self.n = self.n.saturating_sub(n); }
}
pub fn shrink(mut n: usize, by: usize) -> usize {
    n = n.saturating_sub(by);
    let mut m = n;
    m = m.checked_sub(by).unwrap_or(0);
    m
}
"""

        const val LIMITS = """
pub const BYTES: usize = usize::MAX / 8;
pub const ITEMS: usize = usize::MAX / core::mem::size_of::<u64>();
pub const ONES: usize = usize::MAX / 255;
"""
    }
}
