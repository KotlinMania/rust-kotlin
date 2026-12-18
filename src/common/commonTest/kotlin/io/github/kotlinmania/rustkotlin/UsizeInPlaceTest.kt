package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

/** A `usize` where Kotlin counts by `Int` itself, or where nothing beside it says what it is. */
class UsizeInPlaceTest {
    private val text by lazy { renderSingleKotlinFile(SOURCE).text }

    @Test
    fun anAliasOfAnArrayIsIndexedAsAnArray() {
        assertContains(text, "x1[a1] = x1[a1].wrappingAdd(x1[b1])")
        assertContains(text, "import io.github.kotlinmania.rustlang.core.slice.get\n")
        assertContains(text, "import io.github.kotlinmania.rustlang.core.slice.set\n")
    }

    @Test
    fun anEnumIsCastToAUsize() {
        assertContains(text, "public fun toUsize(): Usize = value.toUsize()")
        assertContains(text, "public fun toIsize(): Isize = value.toIsize()")
        assertContains(text, "return this.toUsize()")
    }

    @Test
    fun anArrayFromAFunctionCountsInUsize() {
        assertContains(text, "ULongArray(4) { at ->\nval i = at.toUsize()\n square(i + 1u)  }")
        assertContains(text, "ULongArray(4) { at -> square(at.toUsize()) }")
        assertContains(text, "UByteArray(3) { 7u.toUByte() }")
    }

    @Test
    fun anOwnedStringIsParsedByTheLibrary() {
        assertContains(text, "rustFromStrRadixUsize(text.asStr(), 10u)")
        assertContains(text, "rustFromStrRadixIsize(text.asStr(), 10u)")
    }

    @Test
    fun anOwnedStringIsCutByAUsize() {
        assertContains(text, "line.truncate(0u.toUsize())")
        assertContains(text, "line.remove(1u.toUsize())")
        assertContains(text, "line.insert(2u.toUsize(), ")
    }

    @Test
    fun aRangeWrittenAsAStructHasTheTypeOfItsField() {
        val constants = renderSingleKotlinFile(STATICS).text
        assertContains(constants, "held = Range(start = 2u.toUsize(), end = 5u.toUsize())")
        assertContains(constants, "of.held.clone().let { it.start.toIndex() until it.end.toIndex() }")
    }

    @Test
    fun theMethodOfAVariantIsKnown() {
        assertContains(text, "Length.Short.size() == 64u.toUsize()")
        assertFalse("size() == 64)" in text, text)
    }

    @Test
    fun theOnlyImplementationTellsTheTypeOfALiteral() {
        assertContains(text, "size(expand(My(4u.toUsize())))")
    }

    @Test
    fun aNumberInATupleIsOfTheTypeBesideIt() {
        assertContains(text, "Pair(at, rest.size.toUsize()) == Pair(len, 0u.toUsize())")
    }

    @Test
    fun aConstantOfATypeIsComparedInItsOwnType() {
        assertContains(text, "LIMBS_USED == 2u.toUsize()")
    }

    @Test
    fun aVecIsCopiedIntoAtAUsize() {
        assertContains(text, "check(copyStart0 in 0..copyLen0 && srcTmp0.size == copyLen0 - copyStart0)")
        assertContains(text, "made[((copyStart0) + idxTmp0).toUsize()] = srcTmp0[idxTmp0]")
    }

    @Test
    fun aSumOfBytesIsAByte() {
        assertContains(text, "sum = (sum + a).toUByte()")
    }

    @Test
    fun whatIsTakenInsteadOfNoneIsOfTheTypeThatIsHeld() {
        assertContains(text, "x?.let(NonZeroUsize::get) ?: 0u.toUsize()")
    }

    @Test
    fun anArrayWrittenAsAListIsGivenOnAsOne() {
        assertContains(text, "val block = listOf(1u.toUByte(), 2u.toUByte())\n    return head(block)")
    }

    private companion object {
        const val SOURCE = """
type State = [u32; 4];
pub fn step(x: &mut State, a: usize, b: usize) {
    fn add(x: &mut State, a: usize, b: usize) { x[a] = x[a].wrapping_add(x[b]); }
    add(x, a, b);
}
#[derive(Clone, Copy)]
pub enum Length { Short = 512 / 8, Long = 1024 / 8 }
impl Length {
    pub const fn size(self) -> usize { self as usize }
    pub const fn signed(self) -> isize { self as isize }
}
pub fn check() { assert_eq!(Length::Short.size(), 64); }
fn square(i: usize) -> u64 { (i * i) as u64 }
pub fn squares() -> [u64; 4] { core::array::from_fn(|i| square(i + 1)) }
pub fn named() -> [u64; 4] { core::array::from_fn(square) }
pub fn same() -> [u8; 3] { core::array::from_fn(|_| 7) }
pub fn number(text: String) -> usize { text.parse::<usize>().unwrap() }
pub trait KeyType { fn size(&self) -> usize; }
pub struct My<T>(pub T);
impl KeyType for My<usize> { fn size(&self) -> usize { self.0 } }
pub fn expand<L: KeyType>(len: L) -> L { len }
pub fn size(of: My<usize>) -> usize { of.0 }
pub fn expanded() -> usize { size(expand(My(4))) }
pub fn is_whole(at: usize, rest: &[u8], len: usize) -> bool {
    assert_eq!((at, rest.len()), (len, 0));
    true
}
pub fn padded(n: usize) -> Vec<u8> {
    let mut made = vec![0u8; n + 2];
    made[n..].copy_from_slice(&[1u8, 2]);
    made
}
pub fn total(parts: &[(u8, u8)]) -> u8 {
    let mut sum = 0;
    for &(a, _) in parts { sum += a; }
    sum
}
pub struct N0(u64);
impl N0 { const LIMBS_USED: usize = 64 / 32; }
pub fn takes_two() -> bool { N0::LIMBS_USED == 2 }
pub fn held(x: Option<core::num::NonZeroUsize>) -> usize { x.map(core::num::NonZeroUsize::get).unwrap_or(0) }
pub fn head(data: &[u8]) -> u8 { data[0] }
pub fn head_of_two() -> u8 {
    let block = [1u8, 2];
    head(&block)
}
pub fn cut(line: &mut String) { line.truncate(0); line.remove(1); line.insert(2, 'x'); }
pub fn signed_number(text: String) -> isize { text.parse::<isize>().unwrap() }
"""

        const val STATICS = """
use core::ops::Range;
pub struct Template { pub bytes: &'static [u8], pub held: Range<usize> }
pub static TEMPLATE: Template = Template { bytes: &[1, 2, 3, 4, 5, 6], held: Range { start: 2, end: 5 } };
pub fn part(of: &Template) -> &[u8] { &of.bytes[of.held.clone()] }
"""
    }
}
