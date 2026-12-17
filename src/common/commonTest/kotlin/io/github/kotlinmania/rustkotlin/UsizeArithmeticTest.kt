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

    @Test
    fun aSizeHasTheWidthOfAnAddress() {
        for (part in listOf(
            "WIDEST: Usize = Usize.MAX_VALUE",
            "BIG: Usize = 1u.toUsize() shl 32",
            "LEAST: Isize = Isize.MIN_VALUE",
            "len.checkedMul(8u.toUsize())",
            "Usize.fromBeBytes(bytes)",
            "{ value: Usize -> value.toBeBytes() }",
            "sizeOf<Usize>(typeLayoutT = PrimitiveLayouts.USIZE)",
            "NonZero.new<NonZeroUsizeInner, Usize>(count - 1u)",
            "UByte.tryFrom(n)",
        )) {
            assertContains(sizes, part)
        }
    }

    @Test
    fun whatKotlinCountsIsConverted() {
        for (part in listOf(
            "1u shl bit.toInt()",
            ".take(n.toCount())",
            ".take(Usize.MAX_VALUE.toCount())",
            "(0u.toUsize() until list.size.toUsize()).reversed()",
            "list[at] + list[at + 1u]",
            ".alloc(PrimitiveLayouts.USIZE, list.size.toUsize())",
        )) {
            assertContains(sizes, part)
        }
    }

    @Test
    fun aSizeIsAddedRaisedAndWrittenAsOne() {
        for (part in listOf(
            "list.fold(Usize.ZERO) { sum, item -> sum + item }",
            "optElems.fold(Usize.ZERO)",
            "in 0..9 -> true",
            "n.clamp(1u.toUsize(), high)",
            "n.pow(3u)",
            "public fun nothing(): List<Usize?>",
            "listOf(1u.toUByte(), (-2).toShort(), n, true)",
            "(n.toULong().toString(16)) + \" \" + (\"0b\" + n.toULong().toString(2).padStart(4, '0'))",
        )) {
            assertContains(sizes, part)
        }
    }

    @Test
    fun aLoopOverBytesHasBytes() {
        assertContains(sizes, "in 0u until n.toUInt()) {\n        val i = at.toUByte()\n")
    }

    private val sizes by lazy { renderSingleKotlinFile(SIZES).text }

    private companion object {
        const val SIZES = """
use core::num::NonZero;

pub const WIDEST: usize = usize::MAX;
pub const BIG: usize = 1 << 32;
pub const LEAST: isize = isize::MIN;

pub fn doubled(len: usize) -> Option<usize> {
    len.checked_mul(8)
}
pub fn of_bytes(bytes: [u8; 8]) -> usize {
    usize::from_be_bytes(bytes)
}
pub fn all_bytes(list: &[usize]) -> Vec<[u8; 8]> {
    list.iter().copied().map(usize::to_be_bytes).collect()
}
pub fn mask(bit: usize) -> u32 {
    1u32 << bit
}
pub fn first(list: &[u8], n: usize) -> Vec<u8> {
    list.iter().copied().take(n).collect()
}
pub fn everything(list: &[u8]) -> Vec<u8> {
    list.iter().copied().take(usize::MAX).collect()
}
pub fn total(list: &[usize]) -> usize {
    list.iter().sum()
}
pub fn total_if_all(list: &[Option<usize>]) -> Option<usize> {
    list.iter().copied().sum()
}
pub fn digit(n: i32) -> bool {
    matches!(n, 0..=9)
}
pub fn rest(count: usize) -> Option<NonZero<usize>> {
    NonZero::<usize>::new(count - 1)
}
pub fn same_size() -> bool {
    core::mem::size_of::<usize>() == core::mem::size_of::<*const u8>()
}
pub fn backwards(list: &[u8]) -> Vec<usize> {
    let mut at = Vec::new();
    for i in (0..list.len()).rev() {
        at.push(i);
    }
    at
}
pub fn hex(n: usize) -> String {
    format!("{:x} {:#06b}", n, n)
}
pub fn within(n: usize, high: usize) -> usize {
    n.clamp(1, high)
}
pub fn power(n: usize) -> usize {
    n.pow(3)
}
pub fn nothing() -> [Option<usize>; 2] {
    [None; 2]
}
pub fn mixed(n: usize) -> (u8, i16, usize, bool) {
    (1, -2, n, true)
}
pub fn narrow(n: usize) -> Result<u8, core::num::TryFromIntError> {
    u8::try_from(n)
}
pub fn as_index(list: &[u32], at: usize) -> u32 {
    list[at] + list[at + 1]
}
pub fn octets(n: u8) -> u32 {
    let mut sum = 0u32;
    for i in 0..n {
        sum += u32::from(i);
    }
    sum
}
pub fn advance(at: &mut usize) {
    *at += 1;
}
pub fn advanced(list: &[u8]) -> usize {
    let mut at = list.len();
    advance(&mut at);
    at
}
"""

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
