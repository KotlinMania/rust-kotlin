package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains

/**
 * A `usize` is a Kotlin `Int` that is never below zero. Rust says where a difference would be, and the `Int` does not.
 */
class UsizeDifferencesTest {
    private val text by lazy { renderSingleKotlinFile(SOURCE).text }

    @Test
    fun aCheckedDifferenceBelowZeroIsNone() {
        assertContains(text, "return total.checkedSub(used)?.takeIf { it >= 0 }")
        assertContains(text, "return this.end.checkedSub(this.start)?.takeIf { it >= 0 }")
        for (signature in listOf("path(a: Int, b: Int): Int?", "aliased(a: Len, b: Len): Len?", "generic(a: Int, b: Int): Int?")) {
            assertContains(text, "public fun $signature {\n    return a.checkedSub(b)?.takeIf { it >= 0 }\n}")
        }
    }

    @Test
    fun aSaturatingDifferenceStopsAtZero() {
        assertContains(text, "a.saturatingSub(b).coerceAtLeast(0) + a.wrappingSub(b) / 2")
        assertContains(text, "a?.let({ it -> it.saturatingSub(n).coerceAtLeast(0) })")
    }

    @Test
    fun aDifferenceThatIsAssignedStopsAtZeroToo() {
        assertContains(text, ".saturatingSub(b).coerceAtLeast(0))")
        assertContains(text, "this.n = this.n.saturatingSub(n).coerceAtLeast(0)")
        assertContains(text, "m = (m.checkedSub(by)?.takeIf { it >= 0 } ?: 0)")
    }

    @Test
    fun anOverflowingDifferenceSaysThatItWentBelowZero() {
        assertContains(text, "a.overflowingSub(b).let { (value, _) -> Pair(value, value < 0) }")
    }

    @Test
    fun aSignedStepOfASizeStopsAtZero() {
        assertContains(text, "return a.checkedAdd(b)?.takeIf { it >= 0 }")
        assertContains(text, "return a.saturatingAdd(b).coerceAtLeast(0)")
        assertContains(text, "return a.absDiff(b).toInt()")
    }

    @Test
    fun aDifferenceOfAnIsizeCanBeNegative() {
        assertContains(text, "public fun signed(a: Int, b: Int): Int? {\n    return a.checkedSub(b)\n}")
    }

    @Test
    fun aLimitOnACountIsOfTheLargestSize() {
        val limits = renderSingleKotlinFile(LIMITS).text
        assertContains(limits, "public val BYTES: Int = Int.MAX_VALUE / 8")
        assertContains(limits, "public val ITEMS: Int = Int.MAX_VALUE / sizeOf<ULong>(typeLayoutT = PrimitiveLayouts.U64)")
        assertContains(limits, "public val ONES: Int = (UInt.MAX_VALUE / 255u).toInt()")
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
