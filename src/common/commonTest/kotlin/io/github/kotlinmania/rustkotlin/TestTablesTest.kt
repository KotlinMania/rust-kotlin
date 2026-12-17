package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains

/**
 * Tables of test cases and what loops and comparisons do with them: nested and long tuples, chained iterators, held ranges,
 * and arrays, lists and vectors compared with each other.
 */
class TestTablesTest {
    private val text by lazy { renderSingleKotlinFile(SOURCE).text }

    @Test
    fun aNestedPatternIsTakenApartInSteps() {
        assertContains(text, "val (part0, part1) =")
        assertContains(text, "val (thisFixed, thisAsn1) = part0")
        assertContains(text, "val (otherFixed, otherAsn1) = part1")
    }

    @Test
    fun thePartsOfALongTupleAreCast() {
        assertContains(text, "for ((i, part2) in TEST_CASES.mapIndexed { index, item -> Pair(index.toUsize(), item) }) {")
        assertContains(text, "val rInput = part2[0] as List<UInt>")
        assertContains(text, "val w = part2[2] as UInt")
    }

    @Test
    fun chainedIteratorsAreASum() {
        assertContains(text, "in (listOf(zero) + ArrayDeque(GOOD_SMALL))) {")
    }

    @Test
    fun sequencesAreComparedByTheirElements() {
        assertContains(text, "k.asSlice() == ubyteArrayOf(1u.toUByte(), 2u.toUByte(), 123u.toUByte(), 123u.toUByte()).asList()")
        assertContains(text, "return v.asSlice() == tag.asList() && expected == tag.asList()")
    }

    @Test
    fun aRangeIsCollectedInTheTypeOfItsElements() {
        assertContains(text, "Vec.from((0u.toUByte() until 32u.toUByte()).map { it.toUByte() }, PrimitiveLayouts.U8)")
        assertContains(text, "more.resize(4u.toUsize(), 123u.toUByte())")
        assertContains(text, "tag[0] = (tag[0] - 1u.toUByte()).toUByte()")
    }

    @Test
    fun anOpenRangeIsHeldAndUsedTwice() {
        assertContains(text, "val range: RangeFrom<Usize> = RangeFrom(1u.toUsize())")
        assertContains(text, "return ((v).subList(r.start.toIndex(), (v).size)).size.toUsize()")
    }

    @Test
    fun aPartOfAVectorIsWrittenInPlace() {
        assertContains(text, "override fun set(index: Int, element: UByte): UByte = lentVec.set(index.toUsize(), element)")
        assertContains(text, ".subList(range.start.toIndex(), ")
    }

    private companion object {
        const val SOURCE = """
#[derive(Clone, Copy, PartialEq, Debug)]
pub struct Alg(u32);
pub static A: Alg = Alg(1);
pub static B: Alg = Alg(2);

pub fn a(name: &str) -> bool {
    let ((this_fixed, this_asn1), (other_fixed, other_asn1)) = match name {
        "x" => ((&A, &B), (&B, &A)),
        "y" => ((&B, &A), (&A, &B)),
        _ => unreachable!(),
    };
    for (alg, other) in [(this_fixed, other_fixed), (this_asn1, other_asn1)] {
        if alg == other {
            return false;
        }
    }
    true
}

const TEST_CASES: &[(&[u32], &[u32], u32, u32, &[u32])] = &[
    (&[1, 2], &[3], 4, 5, &[6]),
    (&[1], &[3, 4], 4, 6, &[6]),
];

pub fn b() -> u32 {
    let mut sum = 0;
    for (i, (r_input, a, w, expected_retval, expected_r)) in TEST_CASES.iter().enumerate() {
        sum += r_input[0] + a[0] + *w + *expected_retval + expected_r[0] + (i as u32);
    }
    sum
}

pub static GOOD_SMALL: &[(&[u8], u8)] = &[(&[0x02, 0x01], 0x01), (&[0x03], 0x02)];
static GOOD_LARGE: &[(&[u8], &[u8])] = &[(&[0x02, 0x01], &[0x01, 0x02])];
static BAD: &[&[u8]] = &[&[], &[0x02]];
static ZERO: &[u8] = &[0x02, 0x00];

pub fn c() -> usize {
    let zero = (ZERO, 0x00);
    let mut n = 0;
    for &(test_in, test_out) in core::iter::once(&zero).chain(GOOD_SMALL.iter()) {
        n += test_in.len() + usize::from(test_out);
    }
    for (test_in, test_out) in GOOD_SMALL
        .iter()
        .map(|(test_in, test_out)| (*test_in, core::slice::from_ref(test_out)))
        .chain(GOOD_LARGE.iter().copied())
    {
        n += test_in.len() + test_out.len();
    }
    for &test_in in [ZERO].iter().chain(BAD.iter()) {
        n += test_in.len();
    }
    n
}

pub fn d(bytes: &[u8]) -> bool {
    let buf: Vec<u8> = (0..32).collect();
    let mut more = vec![1u8, 2];
    more.resize(4, 123);
    let k = more.clone();
    more.extend_from_slice(bytes);
    buf.iter().any(|x| *x != 0) && k == [1, 2, 123, 123] && [1, 2, 3][..] == more
}

pub struct Rand<'a> {
    pub bytes: &'a [u8],
}

pub fn e(hex: &Vec<u8>) -> usize {
    let r = Rand { bytes: hex };
    let s = Rand { bytes: &hex[1..] };
    r.bytes.len() + s.bytes.len()
}

pub struct Seq<'a> {
    pub bytes: &'a [&'a [u8]],
    pub current: core::cell::UnsafeCell<usize>,
}

pub fn f() -> usize {
    let s = Seq { bytes: &[&[1, 2], &[3]], current: core::cell::UnsafeCell::new(0) };
    s.bytes.len()
}

pub fn g(len: usize) -> usize {
    let mut v = vec![0u8; len];
    let range = 1..;
    let part = &mut v[range.clone()];
    part[0] = 3;
    take(&mut v, range)
}

pub fn take(v: &mut [u8], r: core::ops::RangeFrom<usize>) -> usize {
    v[r].len()
}

pub fn h(expected: &[u8]) -> bool {
    let mut tag = [0u8; 2];
    tag[0] -= 1;
    let v: Vec<u8> = vec![255, 0];
    v == tag && expected == &tag[..]
}

pub fn i(input: &str) -> usize {
    let elems = input.split(", ").collect::<Vec<&str>>();
    first(&elems, 0).len() + elems.len()
}

fn first<'a>(elems: &[&'a str], i: usize) -> &'a str {
    elems[i]
}
"""
    }
}
