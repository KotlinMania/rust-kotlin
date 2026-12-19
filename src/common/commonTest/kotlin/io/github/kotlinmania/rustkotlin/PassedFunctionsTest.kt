package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import io.github.kotlinmania.io.files.Path as KmPath

/**
 * What Kotlin chooses by the declared type and Rust by the type that a function is called with: the implementation of a
 * `where` bound, and the methods of an iterator that a function only knows as one. The caller passes them. Beside it, the
 * other ways in which test code asks more of the types than product code does.
 */
class PassedFunctionsTest {
    private val root = KmPath("build/test-scratch/passed-functions-test")

    private fun deleteTree(path: KmPath) {
        if (!SystemFileSystem.exists(path)) return
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
            for (child in SystemFileSystem.list(path)) deleteTree(child)
        }
        SystemFileSystem.delete(path, mustExist = false)
    }

    private fun writeFile(path: KmPath, content: String) {
        path.parent?.let { SystemFileSystem.createDirectories(it) }
        SystemFileSystem.sink(path).buffered().use { it.writeString(content) }
    }

    @BeforeTest
    fun startEmpty() {
        deleteTree(root)
        clearCargoDiscoveryCache()
    }

    @AfterTest
    fun leaveNothing() {
        clearCargoDiscoveryCache()
        deleteTree(root)
    }

    /** Translates [sources] into a project and gives the file that a path under its `src/` names. */
    private fun translate(case: String, vararg sources: Pair<String, String>): (String) -> String {
        val repo = KmPath(root, "$case/demo-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=io.github.kotlinmania.demo\nproject.features=\n",
        )
        for ((path, text) in sources) writeFile(KmPath(repo, "tmp/demo/src/$path"), text + "\n")
        runSingleFileCommand(args = arrayOf("-r", "--force", KmPath(repo, "tmp/demo/src").toString(), "-o", repo.toString()), report = {})
        return { path -> readKmFileText(KmPath(repo, "src/${path.substringBefore(':')}/kotlin/io/github/kotlinmania/demo/${path.substringAfter(':')}")) }
    }

    private val crate by lazy {
        translate(
            "crate",
            "lib.rs" to CRATE_LIB,
            "aead/aes.rs" to CRATE_AEAD_AES,
            "aead/aes_gcm.rs" to CRATE_AEAD_AES_GCM,
            "aead/mod.rs" to CRATE_AEAD_MOD,
            "cpu/arm.rs" to CRATE_CPU_ARM,
            "cpu/intel.rs" to CRATE_CPU_INTEL,
            "cpu/mod.rs" to CRATE_CPU_MOD,
            "der.rs" to CRATE_DER,
            "ec/mod.rs" to CRATE_EC_MOD,
            "ec/p256.rs" to CRATE_EC_P256,
            "error.rs" to CRATE_ERROR,
            "hkdf.rs" to CRATE_HKDF,
            "mont.rs" to CRATE_MONT,
            "polyfill/array_flat_map.rs" to CRATE_POLYFILL_ARRAY_FLAT_MAP,
            "polyfill/mod.rs" to CRATE_POLYFILL_MOD,
            "polyfill/test.rs" to CRATE_POLYFILL_TEST,
        )
    }

    private val aliased by lazy {
        translate(
            "aliased",
            "lib.rs" to ALIASED_LIB,
            "ec/elem.rs" to ALIASED_EC_ELEM,
            "ec/mod.rs" to ALIASED_EC_MOD,
            "montgomery.rs" to ALIASED_MONTGOMERY,
        )
    }

    @Test
    fun theImplementationThatAWhereBoundMeansIsPassed() {
        val ec = crate("common/commonTest:ec/EcInlineTests.kt")
        assertContains(
            ec,
            "internal fun <E : Encoding> assertPoint(q: Modulus, actual: Elem<R>, expected: TestPoint<E>, convert: (Elem<R>, Modulus) -> Elem<E>) {",
        )
        assertContains(ec, "val xAff1 = convert(xAff, q)")
        assertContains(ec, "value.convertUnencoded(q1)")
    }

    @Test
    fun theResultTellsWhichImplementationOfAnAliasedTypeIsMeant() {
        val ec = aliased("common/commonTest:ec/EcInlineTests.kt")
        assertContains(ec, Regex("""assertPoint\(ops, actual, expected, \{[^}]*value\.convertUnencoded\(q\)"""))
        assertContains(ec, Regex("""assertPoint\(ops, actual, expected1, \{[^}]*value\.convert\(q\)"""))
    }

    @Test
    fun theMethodsOfAnIteratorArePassed() {
        val helpers = crate("common/commonTest:polyfill/test/Test.kt")
        assertContains(helpers, "clone: (I) -> I")
        assertFalse("next: (" in helpers, helpers)
        assertFalse("sizeHint: (" in helpers, helpers)
        assertContains(helpers, "it.next()")
        assertContains(helpers, "it.len()")
        val callers = crate("common/commonTest:polyfill/arrayflatmap/ArrayFlatMapInlineTests.kt")
        assertContains(callers, "value.clone()")
    }

    @Test
    fun aTestWithANameOfTheArchitectureIsWrittenForEachOfThem() {
        val common = crate("common/commonTest:cpu/CpuInlineTests.kt")
        assertContains(common, "public fun testCommon() {")
        assertFalse("testStaticIsSubsetOfDynamic" in common)
        val arm = crate("targets/aarch64/aarch64Test:cpu/CpuAarch64InlineTests.kt")
        assertContains(arm, "import io.github.kotlinmania.demo.cpu.arm.get\n")
        assertContains(arm, "public fun testStaticIsSubsetOfDynamic() {")
        assertContains(crate("targets/x86_64/x86_64Test:cpu/CpuX8664InlineTests.kt"), "import io.github.kotlinmania.demo.cpu.intel.get\n")
        assertContains(crate("targets/portable/portableTest:cpu/CpuPortableInlineTests.kt"), "val dynamic = get(cpu)")
    }

    @Test
    fun aPartOfAnArrayOfLimbsIsWrittenInPlace() {
        val mont = crate("common/commonTest:mont/MontInlineTests.kt")
        assertContains(mont, "val r1 = r.sliceMut(RangeTo(end = rInput.len()))")
        assertContains(mont, "r1.copyFromSlice(rInput)")
        assertContains(mont, "check(r2 == expectedR)")
    }

    @Test
    fun aFunctionOfABodyHasTheTypeArgumentThatItsResultTells() {
        val ec = crate("common/commonTest:ec/EcInlineTests.kt")
        assertContains(ec, "fun <E : Encoding> consumeElem(q1: Modulus, elems: SliceRef<String>, i: Usize): Elem<E> {")
        assertContains(ec, "val x = consumeElem<E>(q, elems.asSliceRef(), 0u.toUsize())")
        assertContains(ec, "val expected: TestPoint<Unencoded> = consumePoint<Unencoded>(q, \"abcd, abcdefgh\")")
    }

    @Test
    fun anOptionalVectorIsComparedByItsElements() {
        assertContains(crate("common/commonTest:hkdf/HkdfInlineTests.kt"), "check(expectedPublic?.asSlice().asSliceRef() == pair.publicKey().asRef())")
    }

    @Test
    fun aTraitOfOneInstanceOfAGenericStructIsOfTheStruct() {
        val hkdf = crate("common/commonTest:hkdf/HkdfInlineTests.kt")
        assertContains(hkdf, ") : KeyType {")
        assertContains(hkdf, ".expand(RustArray.of(Vec.typeLayout(PrimitiveLayouts.U8), info), My(out.len()))")
    }

    private companion object {
        const val CRATE_LIB = """
#![no_std]
extern crate alloc;
pub mod error;
pub mod aead;
pub mod ec;
pub mod cpu;
pub mod hkdf;
pub mod mont;
pub mod polyfill;
pub mod der;
"""

        const val CRATE_AEAD_AES = """
pub const BLOCK_LEN: usize = 16;
#[cfg(test)]
mod aes_gcm_tests {
    use super::{super::aes_gcm::MAX_IN_OUT_LEN, *};

    #[test]
    fn test_max() {
        assert_eq!(MAX_IN_OUT_LEN - BLOCK_LEN, 48);
    }
}
"""

        const val CRATE_AEAD_AES_GCM = """
pub(super) const MAX_IN_OUT_LEN: usize = 64;
"""

        const val CRATE_AEAD_MOD = """
pub mod aes;
pub mod aes_gcm;
"""

        const val CRATE_CPU_ARM = """
pub(in super::super) mod featureflags {
    use super::super::Features;
    pub(in super::super) fn get_or_init() -> Features { Features(1) }
    pub(in super::super) fn get(cpu_features: Features) -> u32 { cpu_features.0 | STATIC_DETECTED }
    pub(in super::super) const STATIC_DETECTED: u32 = 1;
}
"""

        const val CRATE_CPU_INTEL = """
pub(in super::super) mod featureflags {
    use super::super::Features;
    pub(in super::super) fn get_or_init() -> Features { Features(2) }
    pub(in super::super) fn get(cpu_features: Features) -> u32 { cpu_features.0 | STATIC_DETECTED }
    pub(in super::super) const STATIC_DETECTED: u32 = 2;
}
"""

        const val CRATE_CPU_MOD = """
#[derive(Copy, Clone)]
pub struct Features(u32);
pub fn features() -> Features { featureflags::get_or_init() }
cfg_if::cfg_if! {
    if #[cfg(any(all(target_arch = "aarch64", target_endian = "little"), all(target_arch = "arm", target_endian = "little")))] {
        pub mod arm;
        use arm::featureflags;
    } else if #[cfg(any(target_arch = "x86", target_arch = "x86_64"))] {
        pub mod intel;
        use intel::featureflags;
    } else {
        mod featureflags {
            use super::Features;
            pub(super) fn get_or_init() -> Features { Features(0) }
            pub(super) fn get(_cpu_features: Features) -> u32 { STATIC_DETECTED }
            pub(super) const STATIC_DETECTED: u32 = 0;
        }
    }
}
const CAPS_STATIC: u32 = featureflags::STATIC_DETECTED;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_static_is_subset_of_dynamic() {
        let cpu = features();
        let dynamic = featureflags::get(cpu);
        assert_eq!(dynamic & CAPS_STATIC, CAPS_STATIC);
    }

    #[test]
    fn test_common() {
        let cpu = features();
        assert_eq!(cpu.0 & CAPS_STATIC, CAPS_STATIC);
    }
}
"""

        const val CRATE_DER = """
use crate::error;
pub struct Reader { pub at: usize }
pub fn small(input: &mut Reader) -> Result<u8, error::Unspecified> { input.at += 1; if input.at > 1 { Err(error::Unspecified) } else { Ok(1) } }
#[cfg(test)]
mod tests {
    use super::*;
    fn with_i<F, R>(value: &[u8], f: F) -> Result<R, error::Unspecified>
    where F: FnOnce(&mut Reader) -> Result<R, error::Unspecified> {
        f(&mut Reader { at: value.len() })
    }
    #[test]
    fn rejects() {
        for &test_in in [&[1u8, 2][..], &[3]].iter() {
            let result = with_i(test_in, small);
            assert_eq!(result, Err(error::Unspecified));
        }
        let result = with_i(&[], |input| { assert_eq!(small(input)?, 1); Ok(()) });
        assert_eq!(result, Ok(()));
    }
}
"""

        const val CRATE_EC_MOD = """
use core::marker::PhantomData;
pub mod p256;
pub struct Scalar { pub value: u32 }
pub trait Encoding {}
pub struct R;
pub struct Unencoded;
impl Encoding for R {}
impl Encoding for Unencoded {}
pub struct Elem<E: Encoding> { pub limbs: [u64; 4], pub encoding: PhantomData<E> }
pub struct Modulus { pub n: u64 }
impl Modulus {
    pub fn product(&self, a: &Elem<R>, b: &Elem<R>) -> Elem<R> {
        let mut limbs = a.limbs;
        limbs[0] = limbs[0].wrapping_mul(b.limbs[0]) % self.n;
        Elem { limbs, encoding: PhantomData }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    extern crate std;
    use std::{vec, vec::Vec};

    trait Convert<E: Encoding> {
        fn convert(self, q: &Modulus) -> Elem<E>;
    }
    impl Convert<R> for Elem<R> {
        fn convert(self, _q: &Modulus) -> Elem<R> { self }
    }
    impl Convert<Unencoded> for Elem<R> {
        fn convert(self, _q: &Modulus) -> Elem<Unencoded> { Elem { limbs: self.limbs, encoding: PhantomData } }
    }

    pub(super) fn point_mul_base_tests(f: impl Fn(&Scalar) -> u32) {
        assert_eq!(f(&Scalar { value: 3 }), 3);
    }

    enum TestPoint<E: Encoding> {
        Infinity,
        Affine(Elem<E>, Elem<E>),
    }

    fn assert_elems_are_equal<E: Encoding>(q: &Modulus, a: &Elem<E>, b: &Elem<E>) {
        assert!(q.n > 0);
        for i in 0..4 {
            assert_eq!(a.limbs[i], b.limbs[i]);
        }
    }

    fn assert_point<E: Encoding>(q: &Modulus, actual: &Elem<R>, expected: &TestPoint<E>)
    where
        Elem<R>: Convert<E>,
    {
        match expected {
            TestPoint::Infinity => {
                assert_eq!(actual.limbs[0], 0);
            }
            TestPoint::Affine(expected_x, expected_y) => {
                let x_aff = q.product(actual, actual);
                let y_aff = {
                    let z = q.product(actual, actual);
                    q.product(&z, actual)
                };
                let x_aff = x_aff.convert(q);
                let y_aff = y_aff.convert(q);
                assert_elems_are_equal(q, &x_aff, expected_x);
                assert_elems_are_equal(q, &y_aff, expected_y);
            }
        }
    }

    fn consume_elem(q: &Modulus, limbs_out: &mut [u64], elems: &[&str], i: usize) {
        limbs_out[i] = elems[i].len() as u64 % q.n;
    }

    fn consume_point<E: Encoding>(q: &Modulus, name: &str) -> TestPoint<E> {
        fn consume_elem<E: Encoding>(q: &Modulus, elems: &[&str], i: usize) -> Elem<E> {
            let mut limbs = [0u64; 4];
            limbs[0] = elems[i].len() as u64 % q.n;
            Elem { limbs, encoding: PhantomData }
        }
        if name == "inf" {
            return TestPoint::Infinity;
        }
        let elems = name.split(", ").collect::<Vec<&str>>();
        let x = consume_elem(q, &elems, 0);
        let y = consume_elem(q, &elems, 1);
        TestPoint::Affine(x, y)
    }

    #[test]
    fn points() {
        let q = &Modulus { n: 97 };
        let expected: TestPoint<Unencoded> = consume_point(q, "abcd, abcdefgh");
        assert_point(q, &Elem { limbs: [2, 0, 0, 0], encoding: PhantomData }, &expected);
        let mut out = vec![0u64; 4];
        consume_elem(q, &mut out, &["a", "bc"], 1);
        assert_eq!(out[1], 2);
        point_mul_base_tests(|s| s.value);
    }
}
"""

        const val CRATE_EC_P256 = """
use super::Scalar;
#[cfg(any(all(target_arch = "aarch64", target_endian = "little"), target_arch = "x86_64"))]
pub fn point_mul_base_vartime(s: &Scalar) -> u32 { s.value }

#[cfg(test)]
mod tests {
    #[cfg(any(all(target_arch = "aarch64", target_endian = "little"), target_arch = "x86_64"))]
    #[test]
    fn p256_point_mul_base_vartime_test() {
        use super::{super::tests::point_mul_base_tests, *};
        point_mul_base_tests(point_mul_base_vartime);
    }
}
"""

        const val CRATE_ERROR = """
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Unspecified;
"""

        const val CRATE_HKDF = """
use crate::error;
pub struct Prk { pub key: u8 }
pub trait KeyType { fn len(&self) -> usize; }
pub struct Okm<'a, L: KeyType> { pub info: &'a [&'a [u8]], pub len: L }
impl Prk {
    pub fn expand<'a, L: KeyType>(&'a self, info: &'a [&'a [u8]], len: L) -> Result<Okm<'a, L>, error::Unspecified> {
        if len.len() > 255 { return Err(error::Unspecified); }
        Ok(Okm { info, len })
    }
}
impl<L: KeyType> Okm<'_, L> {
    pub fn fill(self, out: &mut [u8]) -> Result<(), error::Unspecified> {
        if out.len() != self.len.len() { return Err(error::Unspecified); }
        out[0] = self.info[0][0];
        Ok(())
    }
}

#[derive(Debug, PartialEq, Eq)]
pub struct Alg { pub id: u8 }
pub static A1: Alg = Alg { id: 1 };
pub static A2: Alg = Alg { id: 2 };

#[cfg(test)]
mod tests {
    use super::*;
    use alloc::{format, string::String, vec, vec::Vec};

    struct Case { hash: u8, public: Option<Vec<u8>>, error: Option<String> }
    impl Case {
        fn consume(&mut self) -> Option<&'static Alg> { if self.hash == 1 { Some(&A1) } else { Some(&A2) } }
        fn consume_public(&mut self) -> Option<Vec<u8>> { self.public.take() }
        fn consume_error(&mut self) -> Option<String> { self.error.take() }
    }
    fn run<F>(mut f: F) where F: FnMut(&str, &mut Case) -> Result<(), error::Unspecified> {
        let mut case = Case { hash: 1, public: Some(vec![1, 2]), error: None };
        f("", &mut case).unwrap();
    }
    struct Pair { public: [u8; 2] }
    impl Pair { fn public_key(&self) -> &Self { self } }
    impl AsRef<[u8]> for Pair { fn as_ref(&self) -> &[u8] { &self.public } }

    struct My(usize);
    impl KeyType for My { fn len(&self) -> usize { self.0 } }

    #[test]
    fn expands() {
        let prk = Prk { key: 1 };
        let info = vec![7u8, 8];
        let mut out = vec![0u8; 2];
        prk.expand(&[&info], My(out.len())).unwrap().fill(&mut out).unwrap();
        let okm = prk.expand(&[b"info"], My(2)).unwrap();
        okm.fill(&mut out).unwrap();
        assert!(prk.expand(&[b"info", &info[..]], My(256)).is_err());
    }

    #[test]
    fn chooses() {
        run(|section, case| {
            assert_eq!(section, "");
            let algorithm = {
                let digest_alg = case.consume().unwrap();
                if digest_alg == &A1 {
                    A1.id
                } else if digest_alg == &A2 {
                    A2.id
                } else {
                    unreachable!()
                }
            };
            assert_eq!(algorithm, 1);
            let expected_error = case.consume_error();
            let expected_public = {
                let expected_if_no_error = case.consume_public();
                if expected_error.is_none() {
                    Some(expected_if_no_error.unwrap())
                } else {
                    None
                }
            };
            let pair = Pair { public: [1, 2] };
            assert_eq!(expected_error, None);
            assert_eq!(expected_public.as_deref(), Some(pair.public_key().as_ref()));
            assert_eq!(expected_error, Some(format!("{}", 1)).filter(|_| false));
            Ok(())
        });
    }
}
"""

        const val CRATE_MONT = """
pub type Limb = u64;
pub const MAX_LIMBS: usize = 8;
extern "C" {
    fn limbs_mul_add_limb(r: *mut Limb, a: *const Limb, b: Limb, num_limbs: usize) -> Limb;
}
pub fn add(r: &mut [Limb], a: &[Limb], b: Limb) -> Limb {
    unsafe { limbs_mul_add_limb(r.as_mut_ptr(), a.as_ptr(), b, r.len()) }
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_mul_add_words() {
        const ZERO: Limb = 0;
        const MAX: Limb = ZERO.wrapping_sub(1);
        static TEST_CASES: &[(&[Limb], &[Limb], Limb, Limb, &[Limb])] = &[
            (&[0], &[0], 0, 0, &[0]),
            (&[MAX], &[0], MAX, 0, &[MAX]),
        ];
        for (i, (r_input, a, w, expected_retval, expected_r)) in TEST_CASES.iter().enumerate() {
            let mut r = [0; MAX_LIMBS];
            let r = {
                let r = &mut r[..r_input.len()];
                r.copy_from_slice(r_input);
                r
            };
            assert_eq!(r.len(), a.len());
            let actual_retval =
                unsafe { limbs_mul_add_limb(r.as_mut_ptr(), a.as_ptr(), *w, a.len()) };
            assert_eq!(&r, expected_r, "{}: {:x?} != {:x?}", i, r, expected_r);
            assert_eq!(actual_retval, *expected_retval, "{}: {:x?} != {:x?}", i, actual_retval, *expected_retval);
        }
    }

    #[test]
    fn conditional_copy() {
        fn generate() -> [u8; 8] { [3; 8] }
        fn xor_assign_at_start<'a>(a: impl IntoIterator<Item = &'a mut u8>, b: impl IntoIterator<Item = &'a u8>) {
            a.into_iter().zip(b).for_each(|(a, b)| *a ^= *b);
        }
        let mut out = generate();
        let input = generate();
        let b = input[0] & 1 == 0;
        let ref_in = input;
        let ref_out = if b { input } else { out };
        assert_eq!(ref_in, input);
        assert_eq!(ref_out, out);
        let mut ref_out = ref_out;
        xor_assign_at_start(&mut ref_out, &ref_in);
        out = [0; 8];
        assert_eq!(ref_out, out);
    }
}

pub fn nested_part(values: &[u64]) -> u64 {
    let mut r = [0u64; 8];
    {
        let r = &mut r[..values.len()];
        r.copy_from_slice(values);
    }
    r[0] + r[1]
}
"""

        const val CRATE_POLYFILL_ARRAY_FLAT_MAP = """
use core::iter::FlatMap;

/// A specialized version of `core::iter::FlatMap` for mapping over exact-sized
/// iterators with a function that returns an array.
///
/// `ArrayFlatMap` differs from `FlatMap` in that `ArrayFlatMap` implements
/// `ExactSizeIterator`. Since the result of `F` always has `LEN` elements, if
/// `I` is an exact-sized iterator of length `inner_len` then we know the
/// length of the flat-mapped result is `inner_len * LEN`. (The constructor
/// verifies that this multiplication doesn't overflow `usize`.)
#[derive(Clone)]
pub struct ArrayFlatMap<I, Item, F, const LEN: usize> {
    inner: FlatMap<I, [Item; LEN], F>,
    remaining: usize,
}

impl<I, Item, F, const LEN: usize> ArrayFlatMap<I, Item, F, LEN>
where
    I: ExactSizeIterator,
    F: FnMut(I::Item) -> [Item; LEN],
{
    /// Constructs an `ArrayFlatMap` wrapping the given iterator, using the
    /// given function
    pub fn new(inner: I, f: F) -> Option<Self> {
        let remaining = inner.len().checked_mul(LEN)?;
        let inner = inner.flat_map(f);
        Some(Self { inner, remaining })
    }
}

impl<I, Item, F, const LEN: usize> Iterator for ArrayFlatMap<I, Item, F, LEN>
where
    I: Iterator,
    F: FnMut(I::Item) -> [Item; LEN],
{
    type Item = Item;

    fn next(&mut self) -> Option<Self::Item> {
        let result = self.inner.next();
        if result.is_some() {
            self.remaining -= 1;
        }
        result
    }

    /// Required for implementing `ExactSizeIterator`.
    fn size_hint(&self) -> (usize, Option<usize>) {
        (self.remaining, Some(self.remaining))
    }
}

impl<I, Item, F, const LEN: usize> ExactSizeIterator for ArrayFlatMap<I, Item, F, LEN>
where
    I: Iterator,
    F: FnMut(I::Item) -> [Item; LEN],
{
}

#[cfg(test)]
mod tests {
    use super::*;
    use core::mem::size_of;

    #[test]
    fn test_array_flat_map() {
        static TEST_CASES: &[(&[u16], fn(u16) -> [u8; 2], &[u8])] = &[
            // Empty input
            (&[], u16::to_be_bytes, &[]),
            // Non-empty input.
            (
                &[0x0102, 0x0304, 0x0506],
                u16::to_be_bytes,
                &[1, 2, 3, 4, 5, 6],
            ),
            // Test with a different mapping function.
            (
                &[0x0102, 0x0304, 0x0506],
                u16::to_le_bytes,
                &[2, 1, 4, 3, 6, 5],
            ),
        ];
        TEST_CASES.iter().copied().for_each(|(input, f, expected)| {
            let mapped = ArrayFlatMap::new(input.iter().copied(), f).unwrap();
            super::super::test::assert_iterator(mapped, expected);
        });
    }

    // Does ArrayFlatMap::new() handle overflow correctly?
    #[test]
    fn test_array_flat_map_len_overflow() {
        struct DownwardCounter {
            remaining: usize,
        }
        impl Iterator for DownwardCounter {
            type Item = usize;

            fn next(&mut self) -> Option<Self::Item> {
                if self.remaining > 0 {
                    let result = self.remaining;
                    self.remaining -= 1;
                    Some(result)
                } else {
                    None
                }
            }

            fn size_hint(&self) -> (usize, Option<usize>) {
                (self.remaining, Some(self.remaining))
            }
        }
        impl ExactSizeIterator for DownwardCounter {}

        const MAX: usize = usize::MAX / size_of::<usize>();

        static TEST_CASES: &[(usize, bool)] = &[(MAX, true), (MAX + 1, false)];
        TEST_CASES.iter().copied().for_each(|(input_len, is_some)| {
            let inner = DownwardCounter {
                remaining: input_len,
            };
            let mapped = ArrayFlatMap::new(inner, usize::to_be_bytes);
            assert_eq!(mapped.is_some(), is_some);
            if let Some(mapped) = mapped {
                assert_eq!(mapped.len(), input_len * size_of::<usize>());
            }
        });
    }
}
"""

        const val CRATE_POLYFILL_MOD = """
mod array_flat_map;
pub use self::array_flat_map::ArrayFlatMap;
#[cfg(test)]
mod test;
"""

        const val CRATE_POLYFILL_TEST = """
pub fn assert_iterator<T>(it: impl ExactSizeIterator<Item = T> + Clone, expected: &[T])
where
    T: Copy + core::fmt::Debug + PartialEq,
{
    // Assert that the cloned iterator is correct.
    assert_exact_size_iterator(it.clone(), expected);
    // Assert that the original iterator is correct.
    assert_exact_size_iterator(it, expected);
}

/// Asserts that `it` adheres to the `ExactSizeIterator` contract.
fn assert_exact_size_iterator<T>(mut it: impl ExactSizeIterator<Item = T>, expected: &[T])
where
    T: Copy + core::fmt::Debug + PartialEq,
{
    assert_eq!(it.len(), expected.len());
    assert_eq!(it.size_hint(), expected.iter().size_hint());

    for i in 0..expected.len() {
        let len = it.len();
        assert_eq!(len, expected.len() - i);
        assert_eq!(it.size_hint(), (len, Some(len)));
        assert_eq!(it.next(), Some(expected[i]));
    }

    assert_eq!(it.len(), 0);
    assert_eq!(it.size_hint(), (0, Some(0)));
    assert_eq!(it.next(), None);
}
"""

        const val ALIASED_LIB = """
pub mod montgomery;
pub mod ec;
"""

        const val ALIASED_EC_ELEM = """
use crate::montgomery::Encoding;
use core::marker::PhantomData;
#[derive(Clone, Copy)]
pub struct Elem<M, E: Encoding> { pub limbs: [u64; 4], pub m: PhantomData<M>, pub encoding: PhantomData<E> }
"""

        const val ALIASED_EC_MOD = """
use crate::montgomery::*;
use core::marker::PhantomData;
pub mod elem;
pub type Elem<E> = elem::Elem<Q, E>;
#[derive(Clone, Copy)]
pub enum Q {}
pub struct Modulus<M> { pub n: u64, pub m: PhantomData<M> }
pub struct Ops { pub n: u64 }
impl Ops { pub fn modulus(&self) -> Modulus<Q> { Modulus { n: self.n, m: PhantomData } } }

#[cfg(test)]
mod tests {
    use super::*;

    trait Convert<E: Encoding> {
        fn convert(self, q: &Modulus<Q>) -> Elem<E>;
    }
    impl Convert<R> for Elem<R> {
        fn convert(self, _q: &Modulus<Q>) -> Elem<R> { self }
    }
    impl Convert<Unencoded> for Elem<R> {
        fn convert(self, _q: &Modulus<Q>) -> Elem<Unencoded> { Elem { limbs: self.limbs, m: PhantomData, encoding: PhantomData } }
    }

    enum TestPoint<E: Encoding> {
        Infinity,
        Affine(Elem<E>),
    }

    fn assert_point<E: Encoding>(ops: &Ops, actual: &Elem<R>, expected: &TestPoint<E>)
    where
        Elem<R>: Convert<E>,
    {
        let q = &ops.modulus();
        match expected {
            TestPoint::Infinity => assert_eq!(actual.limbs[0], 0),
            TestPoint::Affine(expected_x) => {
                let x_aff = Elem { limbs: actual.limbs, m: PhantomData, encoding: PhantomData };
                let x_aff = x_aff.convert(q);
                assert_eq!(x_aff.limbs[0], expected_x.limbs[0]);
            }
        }
    }

    fn consume_point<E: Encoding>(ops: &Ops, name: &str) -> TestPoint<E> {
        TestPoint::Affine(Elem { limbs: [ops.n, 0, 0, 0], m: PhantomData, encoding: PhantomData })
    }

    fn run(file: &str, mut f: impl FnMut(&str) -> Result<(), ()>) { f(file).unwrap(); }

    pub(super) fn base_tests(ops: &Ops, f: impl Fn(u32) -> Elem<R>) {
        run("a", |section| {
            assert_eq!(section, "a");
            let expected: TestPoint<Unencoded> = consume_point(ops, "r");
            let actual = f(1);
            assert_point(ops, &actual, &expected);
            Ok(())
        });
    }

    #[test]
    fn plain() {
        let ops = &Ops { n: 97 };
        let expected: TestPoint<Unencoded> = consume_point(ops, "r");
        let actual = Elem { limbs: [97, 0, 0, 0], m: PhantomData, encoding: PhantomData };
        assert_point(ops, &actual, &expected);
        let expected: TestPoint<R> = consume_point(ops, "r");
        assert_point(ops, &actual, &expected);
        base_tests(ops, |_| Elem { limbs: [97, 0, 0, 0], m: PhantomData, encoding: PhantomData });
    }
}
pub const MAX_LEN: usize = Len::MAX.into();
pub enum Len { A = 4 }
impl Len { pub const MAX: Self = Self::A; const fn into(self) -> usize { self as usize } }
pub struct Pending { pub bytes: [u8; MAX_LEN] }

#[cfg(test)]
mod lengths {
    mod max_input {
        use super::super::super::ec;
        fn pending() -> ec::Pending { ec::Pending { bytes: [0u8; ec::MAX_LEN] } }
        #[test]
        fn fills() { assert_eq!(pending().bytes.len(), 4); }
    }
}
"""

        const val ALIASED_MONTGOMERY = """
pub trait Encoding {}
#[derive(Clone, Copy)]
pub enum R {}
#[derive(Clone, Copy)]
pub enum Unencoded {}
impl Encoding for R {}
impl Encoding for Unencoded {}
"""
    }
}
