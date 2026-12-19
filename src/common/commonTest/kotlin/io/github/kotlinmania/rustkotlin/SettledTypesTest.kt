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
 * What Rust leaves to its inference and Kotlin does not find by itself: the type arguments that only a `PhantomData` has,
 * the types of a closure, the slice that a type is taken for, and which of two things of one name is meant.
 */
class SettledTypesTest {
    private val root = KmPath("build/test-scratch/settled-types-test")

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

    private val types by lazy {
        translate(
            "types",
            "lib.rs" to T_LIB,
            "bits.rs" to T_BITS,
            "der.rs" to T_DER,
            "bigint.rs" to T_BIGINT,
            "error.rs" to T_ERROR,
            "signature.rs" to T_SIGNATURE,
            "rsa.rs" to T_RSA,
            "rsa/keypair.rs" to T_RSA_KEYPAIR,
            "rsa/modulus.rs" to T_RSA_MODULUS,
            "rsa/exponent.rs" to T_RSA_EXPONENT,
            "rsa/verification.rs" to T_RSA_VERIFICATION,
        )
    }

    private val modules by lazy {
        translate(
            "modules",
            "lib.rs" to M_LIB,
            "ops.rs" to M_OPS,
            "c.rs" to M_C,
            "limb.rs" to M_LIMB,
            "polyfill.rs" to M_POLYFILL,
            "bigint.rs" to M_BIGINT,
            "bigint/boxed.rs" to M_BIGINT_BOXED,
            "bigint/modulus.rs" to M_BIGINT_MODULUS,
            "bigint/private.rs" to M_BIGINT_PRIVATE,
            "rsa.rs" to M_RSA,
            "rsa/public_modulus.rs" to M_RSA_PUBLIC_MODULUS,
            "rsa/components.rs" to M_RSA_COMPONENTS,
            "rsa/keypair.rs" to M_RSA_KEYPAIR,
            "rsa/exponent.rs" to M_RSA_EXPONENT,
            "rsa/key.rs" to M_RSA_KEY,
            "io.rs" to M_IO,
            "io/der.rs" to M_IO_DER,
            "io/writer.rs" to M_IO_WRITER,
            "io/der_writer.rs" to M_IO_DER_WRITER,
        )
    }

    @Test
    fun aTypeThatOnlyAMarkerHasIsWritten() {
        val bigint = types("common/commonMain:bigint/Bigint.kt")
        assertContains(bigint, "Elem<M, RR>(")
        assertContains(bigint, "amm(fromStorageM(this))")
        val modulus = modules("common/commonMain:bigint/modulus/Modulus.kt")
        assertContains(modulus, "BoxedLimbs.zero<L>(l.limbs().len())")
        assertContains(modulus, "Elem<L, Unencoded>(limbs = limbs, encoding = PhantomData())")
        assertContains(modulus, "public open fun allocZero(): BoxedLimbs<M> = BoxedLimbs.zero<M>(this.limbs.len())")
    }

    @Test
    fun aDerivedOrderIsCompareTo() {
        val bits = types("common/commonMain:bits/Bits.kt")
        assertContains(bits, "public operator fun <T : Comparable<T>> BitLength<T>.compareTo(other: BitLength<T>): Int")
        assertContains(bits, "public open operator fun compareTo(other: Plain): Int")
        assertContains(types("common/commonMain:rsa/modulus/Modulus.kt"), "import io.github.kotlinmania.demo.bits.compareTo\n")
        assertContains(types("common/commonMain:rsa/exponent/Exponent.kt"), "import io.github.kotlinmania.rustlang.core.num.nonzero.compareTo\n")
    }

    @Test
    fun aClosureThatOnlyReturnsFromWithinALoopIsAFunction() {
        assertContains(types("common/commonMain:rsa/exponent/Exponent.kt"), "closure@fun(input1: Reader): Result<ULong, Unspecified> {")
        assertContains(modules("common/commonMain:rsa/exponent/Exponent.kt"), "closure@fun(input1): Result<ULong, Unit> {")
    }

    @Test
    fun anAliasOfASliceOrABoxIsWrittenInPlace() {
        assertContains(types("common/commonMain:bigint/Bigint.kt"), "out[out.len() - 1u] = out[out.len() - 1u] and")
        val modules = modules("common/commonMain:bigint/boxed/Boxed.kt")
        assertContains(modules, "public var limbs: SliceMut<Limb> = limbsCtorArg")
        assertContains(modules, "BoxedLimbs<M>(limbs = RustArray.zeroed(len.toIndex(), NativeHandleTypeLayout<Limb>()).also { it.disarmCleaner() }, m = PhantomData())")
        assertContains(modules("common/commonMain:bigint/priv/Private.kt"), "PrivateExponent(limbs = dP.intoLimbs())")
    }

    @Test
    fun aLiteralHasTheTypeThatATraitObjectTakes() {
        assertContains(types("common/commonMain:rsa/modulus/Modulus.kt"), "output.writeByte(0u.toUByte())")
    }

    @Test
    fun aSealedMarkerOfAnotherFileIsNotImplemented() {
        assertFalse("Sealed" in types("common/commonMain:rsa/Rsa.kt"))
        assertFalse("Sealed" in types("common/commonMain:signature/Signature.kt"))
    }

    @Test
    fun aConstantThatIsANumberIsNamedAlikeWhereItIsUsed() {
        assertContains(types("common/commonMain:rsa/exponent/Exponent.kt"), "public val C_65537: PublicExponent")
        assertContains(types("common/commonMain:rsa/keypair/Keypair.kt"), "PublicExponent.C_65537")
    }

    @Test
    fun aDefaultThatIsAnEarlierParameterIsWhatThatParameterIs() {
        assertContains(modules("common/commonMain:rsa/keypair/Keypair.kt"), "structArg0: KeyPairComponents<SliceRef<UByte>, SliceRef<UByte>>, f: UInt")
    }

    @Test
    fun aPrivateTypeIsImportedFromTheModuleThatThePathNames() {
        val modulus = modules("common/commonMain:rsa/publicmodulus/PublicModulus.kt")
        assertContains(modulus, "import io.github.kotlinmania.demo.rsa.N\n")
        assertFalse("ops.N" in modulus)
    }

    @Test
    fun twoConversionsOfOneNameAreBothImported() {
        val writer = modules("common/commonMain:io/derwriter/DerWriter.kt")
        assertContains(writer, "import io.github.kotlinmania.demo.io.der.from\n")
        assertContains(writer, "import io.github.kotlinmania.demo.io.writer.from\n")
        assertContains(writer, "Usize.from(length)")
    }

    @Test
    fun whatMakesATypeParameterFromAnIteratorIsPassed() {
        val key = modules("common/commonMain:rsa/key/Key.kt")
        assertContains(key, "public fun <B> from(publicKey: PublicKey, fromIterBFn: (Iterable<UByte>) -> B): PublicKeyComponents<B> =")
        assertContains(key, "n = fromIterBFn(publicKey.n.beBytes())")
    }

    @Test
    fun anArrayGivenAsASliceIsAListInATuple() {
        val bigint = modules("common/commonMain:bigint/Bigint.kt")
        assertContains(bigint, "val one = RustArray.zeroed(MAX_LIMBS.toIndex(), PrimitiveLayouts.U64)")
        assertContains(bigint, "AliasingSlices3OfTuple2(Pair(AliasingSlices2OfMutSlice(inOut.derefMut()), one1))")
    }

    @Test
    fun aWrappedSizeOfCIsTheWidthThatCHas() {
        assertContains(modules("common/commonMain:limb/Limb.kt"), "BitIndex(Wrapping(LIMB_BITS - leadingBits))")
    }

    private companion object {
        const val T_LIB = """
extern crate alloc;
mod bits;
mod der;
mod bigint;
mod error;
mod rsa;
pub mod signature;
mod sealed {
    pub trait Sealed {}
}
"""

        const val T_BITS = """
use crate::error::TooLong;
#[derive(Clone, Copy, Debug, Eq, PartialEq, PartialOrd)]
pub struct BitLength<T = usize>(T);
pub(crate) trait FromByteLen<T>: Sized {
    fn from_byte_len(bytes: T) -> Result<Self, TooLong<T>>;
}
impl FromByteLen<usize> for BitLength<usize> {
    fn from_byte_len(bytes: usize) -> Result<Self, TooLong<usize>> {
        match bytes.checked_mul(8) { Some(b) => Ok(Self(b)), None => Err(TooLong::new(bytes)) }
    }
}
impl FromByteLen<usize> for BitLength<u64> {
    fn from_byte_len(bytes: usize) -> Result<Self, TooLong<usize>> {
        match (bytes as u64).checked_mul(8) { Some(b) => Ok(Self(b)), None => Err(TooLong::new(bytes)) }
    }
}
impl<T> BitLength<T> { pub const fn from_bits(bits: T) -> Self { Self(bits) } }
impl BitLength<usize> { pub fn bytes_up(&self) -> usize { (self.0 + 7) / 8 } }
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub struct Plain(pub u32);
"""

        const val T_DER = """
use crate::error;
pub struct Reader { at: usize }
pub struct Positive { v: usize }
impl Reader {
    pub fn read_byte(&mut self) -> Result<u8, error::Unspecified> { self.at += 1; Ok(1) }
    pub fn at_end(&self) -> bool { self.at > 3 }
}
pub fn nested<F, R, E: Copy>(input: &mut Reader, error: E, decoder: F) -> Result<R, E>
where
    F: FnOnce(&mut Reader) -> Result<R, E>,
{
    decoder(input)
}
pub fn positive(input: &mut Reader) -> Result<Positive, error::Unspecified> { Ok(Positive { v: 1 }) }
pub trait Accumulator {
    fn write_byte(&mut self, value: u8) -> Result<(), error::Unspecified>;
}
pub struct Writer { bytes: Vec<u8> }
impl Writer { pub fn new() -> Self { Self { bytes: Vec::with_capacity(3) } } }
impl Accumulator for Writer {
    fn write_byte(&mut self, value: u8) -> Result<(), error::Unspecified> { self.bytes.push(value); Ok(()) }
}
impl From<Writer> for Box<[u8]> {
    fn from(writer: Writer) -> Self { writer.bytes.into_boxed_slice() }
}
pub struct Measure { len: usize }
impl From<Measure> for usize { fn from(m: Measure) -> usize { m.len } }
"""

        const val T_BIGINT = """
use crate::der::Reader;
use core::marker::PhantomData;
pub trait PublicModulus {}
pub struct R;
pub struct RR;
pub struct Unencoded;
pub struct Storage<M> { limbs: Vec<u64>, m: PhantomData<M> }
pub struct Elem<M, E = Unencoded> { limbs: Vec<u64>, m: PhantomData<M>, encoding: PhantomData<E> }
impl<M, E> From<Elem<M, E>> for Storage<M> { fn from(elem: Elem<M, E>) -> Self { Self { limbs: elem.limbs, m: PhantomData } } }
impl<M, E> Elem<M, E> {
    pub fn clone_into(&self, out: Storage<M>) -> Self { Self { limbs: out.limbs, m: PhantomData, encoding: self.encoding } }
}
fn amm<M>(s: Storage<M>) -> Elem<M, Unencoded> { Elem { limbs: s.limbs, m: PhantomData, encoding: PhantomData } }
impl<M> Elem<M, R> { pub fn into_unencoded(self) -> Elem<M, Unencoded> { amm(Storage::from(self)) } }
pub struct One<M, E>(Elem<M, E>);
impl<M> One<M, RR> {
    pub fn newRR(out: Storage<M>) -> Self {
        let acc: Elem<M, R> = Elem { limbs: out.limbs, m: PhantomData, encoding: PhantomData };
        Self(Elem { limbs: acc.limbs, m: PhantomData, encoding: PhantomData })
    }
}
impl<M: PublicModulus, E> One<M, E> { pub fn clone_into(&self, out: Storage<M>) -> Self { Self(self.0.clone_into(out)) } }
pub struct Window(u32);
pub fn fold<R, I: FnOnce(Window) -> R, F: Fn(R, Window) -> R>(limbs: &[u64], init: I, fold: F) -> R {
    let first = init(Window(0));
    fold(first, Window(1))
}
fn power<M>(acc: Elem<M, R>, w: Window, tmp: Elem<M, R>) -> (Elem<M, R>, Elem<M, R>) { (acc, tmp) }
pub fn exp<M>(base: Elem<M, RR>, t: Storage<M>) -> Elem<M, Unencoded> {
    let mut acc = Elem { limbs: base.limbs, m: PhantomData, encoding: PhantomData };
    let tmp = Elem { limbs: t.limbs, m: PhantomData, encoding: PhantomData };
    let (acc, _) = fold(
        &[1, 2],
        |initial_window| {
            // Keeps this comment.
            acc.limbs[0] = 2;
            (acc, tmp)
        },
        |(acc, tmp), window| power(acc, window, tmp),
    );
    acc.into_unencoded()
}
pub fn negate(out: &mut [u64], lead: usize) {
    *out.last_mut().unwrap() &= (!0) >> lead;
}
"""

        const val T_ERROR = """
#[derive(Clone, Copy)]
pub struct Unspecified;
pub struct TooLong<T>(T);
impl<T> TooLong<T> { pub fn new(t: T) -> Self { Self(t) } }
pub fn erase<T>(_: T) -> Unspecified { Unspecified }
"""

        const val T_SIGNATURE = """
use crate::sealed;
pub trait VerificationAlgorithm: core::fmt::Debug + Sync + sealed::Sealed { fn verify(&self) -> bool; }
"""

        const val T_RSA = """
use crate::{bigint, bits, der, error};
#[derive(Debug)]
pub struct RsaParameters { min_bits: bits::BitLength }
fn parse(input: &mut der::Reader) -> Result<(der::Positive, der::Positive), error::Unspecified> {
    der::nested(input, error::Unspecified, |input| {
        let n = der::positive(input)?;
        let e = der::positive(input)?;
        Ok((n, e))
    })
}
enum N {}
impl bigint::PublicModulus for N {}
mod keypair;
mod modulus;
mod exponent;
mod verification;
"""

        const val T_RSA_KEYPAIR = """
use super::exponent::PublicExponent;
use crate::error;
pub struct Components<Public, Private = Public> { pub n: Public, pub d: Private }
pub struct KeyPair { e: PublicExponent }
impl KeyPair {
    pub fn from_components<Public, Private>(c: &Components<Public, Private>) -> Result<Self, error::Unspecified>
    where Public: AsRef<[u8]>, Private: AsRef<[u8]> {
        let c = Components { n: c.n.as_ref(), d: c.d.as_ref() };
        Self::from_components_(&c, 1)
    }
    fn from_components_(&Components { n, d }: &Components<&[u8]>, f: u32) -> Result<Self, error::Unspecified> {
        Ok(Self { e: PublicExponent::_65537 })
    }
}
pub fn counter(i: usize) -> [u8; 4] { u32::to_be_bytes(i.try_into().unwrap()) }
"""

        const val T_RSA_MODULUS = """
use super::N;
use crate::{bigint, bits::{self, FromByteLen as _}, der::{self, Accumulator}, error};
pub struct PublicModulus { one: bigint::One<N, bigint::RR> }
impl PublicModulus {
    pub fn cloned(&self, s: bigint::Storage<N>) -> Self { Self { one: self.one.clone_into(s) } }
}
pub fn check(bits: bits::BitLength, min_bits: bits::BitLength) -> bool {
    let up = bits::BitLength::from_byte_len(bits.bytes_up()).map_err(error::erase::<error::TooLong<usize>>).unwrap();
    assert!(min_bits >= bits);
    up < min_bits
}
pub fn write(output: &mut dyn Accumulator) -> Result<(), error::Unspecified> {
    output.write_byte(0)?;
    output.write_byte(0x82)
}
pub fn all() -> Result<Box<[u8]>, error::Unspecified> {
    let mut w = der::Writer::new();
    write(&mut w)?;
    Ok(w.into())
}
pub struct Key { serialized: Box<[u8]> }
impl Key { pub fn new() -> Result<Self, error::Unspecified> { let serialized = all().map_err(|_: error::Unspecified| error::Unspecified)?; Ok(Self { serialized }) } }
pub fn measured(m: der::Measure) -> usize { let length: usize = { m.into() }; length }
"""

        const val T_RSA_EXPONENT = """
use crate::{der, error};
use core::num::NonZeroU64;
#[derive(Clone, Copy)]
pub struct PublicExponent(NonZeroU64);
impl PublicExponent {
    pub(super) const _3: Self = Self(NonZeroU64::new(3).unwrap());
    pub(super) const _65537: Self = Self(NonZeroU64::new(65537).unwrap());
    pub fn read(input: &mut der::Reader, min: Self) -> Result<Self, error::Unspecified> {
        let value = der::nested(input, error::Unspecified, |input| {
            let mut value = 0u64;
            loop {
                let byte = input.read_byte()?;
                value = (value << 8) | u64::from(byte);
                if input.at_end() {
                    return Ok(value);
                }
            }
        })?;
        let value = NonZeroU64::new(value).ok_or(error::Unspecified)?;
        if value < min.0 { return Err(error::Unspecified); }
        Ok(Self(value))
    }
    pub fn low(self) -> NonZeroU64 { NonZeroU64::try_from(self.0.get() & !1).unwrap() }
}
"""

        const val T_RSA_VERIFICATION = """
use super::RsaParameters;
use crate::{sealed, signature};
impl signature::VerificationAlgorithm for RsaParameters { fn verify(&self) -> bool { true } }
impl sealed::Sealed for RsaParameters {}
"""

        const val M_LIB = """
extern crate alloc;
mod ops;
mod c;
mod bigint;
mod rsa;
mod io;
mod polyfill;
mod limb;
"""

        const val M_OPS = """
pub enum N {}
pub struct Scalar<M> { pub m: core::marker::PhantomData<M> }
pub fn one() -> Scalar<N> { Scalar { m: core::marker::PhantomData } }
"""

        const val M_C = """
#[allow(non_camel_case_types)]
pub(crate) type size_t = usize;
"""

        const val M_LIMB = """
use crate::c;
use core::num::Wrapping;
pub type Limb = u64;
pub const LIMB_BITS: usize = 64;
pub struct BitIndex(Wrapping<c::size_t>);
const WINDOW_BITS: Wrapping<c::size_t> = Wrapping(5);
pub fn start(n: usize) -> BitIndex {
    let mut leading_bits = (n * LIMB_BITS) % 5;
    if leading_bits == 0 {
        leading_bits = WINDOW_BITS.0;
    }
    BitIndex(Wrapping(LIMB_BITS - leading_bits))
}
"""

        const val M_POLYFILL = """
use core::iter::FlatMap;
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
    pub fn new(inner: I, f: F) -> Option<Self> {
        let remaining = inner.len().checked_mul(LEN)?;
        Some(Self { inner: inner.flat_map(f), remaining })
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

#[derive(Clone)]
pub struct Stripped<I> { inner: I }
impl<I: ExactSizeIterator<Item = u8>> Stripped<I> { pub fn new(inner: I) -> Self { Self { inner } } }
impl<I: ExactSizeIterator<Item = u8>> Iterator for Stripped<I> {
    type Item = u8;
    fn next(&mut self) -> Option<u8> { self.inner.next() }
}
impl<I: ExactSizeIterator<Item = u8>> ExactSizeIterator for Stripped<I> {}
"""

        const val M_BIGINT = """
mod boxed;
mod modulus;
mod private;
use crate::limb::Limb;
use core::marker::PhantomData;
pub use self::{modulus::{Modulus, OwnedModulus}, private::PrivateExponent};
pub(crate) use self::boxed::BoxedLimbs;
pub trait PublicModulus {}
pub enum Unencoded {}
pub enum RR {}
pub struct Elem<M, E = Unencoded> {
    limbs: BoxedLimbs<M>,
    encoding: PhantomData<E>,
}
pub struct One<M, E>(Elem<M, E>);
impl<M: PublicModulus, E> One<M, E> {
    pub fn clone_into(&self, out: BoxedLimbs<M>) -> Self {
        One(Elem { limbs: out, encoding: PhantomData })
    }
}
pub unsafe trait AliasingSlices3<T> {}
unsafe impl<T> AliasingSlices3<T> for &mut [T] {}
unsafe impl<T, RA> AliasingSlices3<T> for (RA, &[T]) where RA: AliasingSlices2<T> {}
unsafe impl<T> AliasingSlices3<T> for (&mut [T], &[T], &[T]) {}
pub unsafe trait AliasingSlices2<T> {}
unsafe impl<T> AliasingSlices2<T> for &mut [T] {}
pub fn limbs_mul(in_out: impl AliasingSlices3<Limb>, n: &[Limb]) -> Result<(), ()> {
    let _ = in_out;
    if n.is_empty() { Err(()) } else { Ok(()) }
}
pub const MAX_LIMBS: usize = 8;
pub fn from_amm<M>(mut in_out: BoxedLimbs<M>, n: &[Limb]) -> Result<Elem<M, Unencoded>, ()> {
    let mut one = [0; MAX_LIMBS];
    one[0] = 1;
    let one = &one[..n.len()];
    limbs_mul((&mut in_out[..], one), n)?;
    Ok(Elem { limbs: in_out, encoding: PhantomData })
}
"""

        const val M_BIGINT_BOXED = """
use crate::limb::Limb;
use alloc::{boxed::Box, vec};
use core::{marker::PhantomData, ops::{Deref, DerefMut}};
pub struct BoxedLimbs<M> {
    limbs: Box<[Limb]>,
    m: PhantomData<M>,
}
impl<M> Deref for BoxedLimbs<M> {
    type Target = [Limb];
    fn deref(&self) -> &Self::Target { &self.limbs }
}
impl<M> DerefMut for BoxedLimbs<M> {
    fn deref_mut(&mut self) -> &mut Self::Target { &mut self.limbs }
}
impl<M> BoxedLimbs<M> {
    pub(super) fn zero(len: usize) -> Self {
        Self { limbs: vec![0; len].into_boxed_slice(), m: PhantomData }
    }
    pub(super) fn into_limbs(self) -> Box<[Limb]> { self.limbs }
}
"""

        const val M_BIGINT_MODULUS = """
use super::{super::limb::Limb, BoxedLimbs, Elem, PublicModulus, Unencoded};
use core::marker::PhantomData;
pub struct OwnedModulus<M> {
    inner: BoxedLimbs<M>,
}
impl<M: PublicModulus> Clone for OwnedModulus<M> {
    fn clone(&self) -> Self {
        let mut inner = BoxedLimbs::zero(self.inner.len());
        inner.copy_from_slice(&self.inner);
        Self { inner }
    }
}
impl<M> OwnedModulus<M> {
    fn verify<L>(&self, l: &Modulus<L>) -> Result<(), ()> {
        if self.inner.len() > l.limbs().len() { Err(()) } else { Ok(()) }
    }
    pub fn to_elem<L>(&self, l: &Modulus<L>) -> Result<Elem<L, Unencoded>, ()> {
        self.verify(l)?;
        let mut limbs = BoxedLimbs::zero(l.limbs().len());
        limbs[..self.inner.len()].copy_from_slice(&self.inner);
        Ok(Elem { limbs, encoding: PhantomData })
    }
}
impl<M: PublicModulus> OwnedModulus<M> {
    pub fn be_bytes(&self) -> impl ExactSizeIterator<Item = u8> + Clone + '_ {
        self.inner.iter().map(|l| *l as u8)
    }
}
pub struct Modulus<'a, M> {
    limbs: &'a [Limb],
    m: PhantomData<M>,
}
impl<M> Modulus<'_, M> {
    pub fn limbs(&self) -> &[Limb] { self.limbs }
    pub fn alloc_zero(&self) -> BoxedLimbs<M> { BoxedLimbs::zero(self.limbs.len()) }
}
"""

        const val M_BIGINT_PRIVATE = """
use super::BoxedLimbs;
use crate::limb::Limb;
use alloc::boxed::Box;
pub struct PrivateExponent {
    limbs: Box<[Limb]>,
}
impl PrivateExponent {
    #[allow(non_snake_case)]
    pub fn from_len<M>(n: usize) -> Result<Self, ()> {
        let mut dP = BoxedLimbs::<M>::zero(n);
        dP.reverse();
        Ok(Self { limbs: dP.into_limbs() })
    }
    pub(super) fn limbs(&self) -> &[Limb] { &self.limbs }
}
"""

        const val M_RSA = """
use crate::bigint;
mod components;
mod exponent;
mod key;
mod keypair;
mod public_modulus;
pub use self::{components::KeyPairComponents, key::PublicKeyComponents};
enum N {}
impl bigint::PublicModulus for N {}
"""

        const val M_RSA_PUBLIC_MODULUS = """
use crate::{bigint::{self, RR}, rsa::N};
pub struct PublicModulus {
    value: bigint::OwnedModulus<N>,
    one: bigint::One<N, RR>,
}
impl PublicModulus {
    pub fn be_bytes(&self) -> impl ExactSizeIterator<Item = u8> + Clone + '_ { self.value.be_bytes() }
    pub(super) fn copy(&self, m: &bigint::Modulus<N>) -> Self {
        Self { value: self.value.clone(), one: self.one.clone_into(m.alloc_zero()) }
    }
}
"""

        const val M_RSA_COMPONENTS = """
use super::PublicKeyComponents;
pub struct KeyPairComponents<Public, Private = Public> {
    pub public_key: PublicKeyComponents<Public>,
    pub d: Private,
}
"""

        const val M_RSA_KEYPAIR = """
use super::{KeyPairComponents, PublicKeyComponents};
pub struct KeyPair { n: u32 }
impl KeyPair {
    pub fn from_components<Public, Private>(components: &KeyPairComponents<Public, Private>) -> Result<Self, ()>
    where Public: AsRef<[u8]>, Private: AsRef<[u8]> {
        let components = KeyPairComponents {
            public_key: PublicKeyComponents { n: components.public_key.n.as_ref(), e: components.public_key.e.as_ref() },
            d: components.d.as_ref(),
        };
        Self::from_components_(&components, 3)
    }
    fn from_components_(&KeyPairComponents { public_key, d }: &KeyPairComponents<&[u8]>, f: u32) -> Result<Self, ()> {
        Ok(Self { n: f + d.len() as u32 + public_key.n.len() as u32 })
    }
}
"""

        const val M_RSA_EXPONENT = """
use crate::polyfill::{ArrayFlatMap, Stripped};
use core::num::NonZeroU64;
pub struct PublicExponent(NonZeroU64);
impl PublicExponent {
    pub fn from_be_bytes(input: untrusted::Input) -> Result<u64, ()> {
        let value = input.read_all((), |input| {
            if input.peek(0) { return Err(()); }
            let mut value = 0u64;
            loop {
                let byte = input.read_byte().map_err(|untrusted::EndOfInput| ())?;
                value = (value << 8) | u64::from(byte);
                if input.at_end() { return Ok(value); }
            }
        })?;
        Ok(value)
    }
    pub fn be_bytes(&self) -> impl ExactSizeIterator<Item = u8> + '_ {
        let bytes = ArrayFlatMap::new(core::iter::once(self.0.get()), u64::to_be_bytes).unwrap();
        Stripped::new(bytes)
    }
}
"""

        const val M_RSA_KEY = """
use super::{exponent::PublicExponent, public_modulus::PublicModulus};
use core::iter::FromIterator;
pub struct PublicKey { n: PublicModulus, e: PublicExponent }
pub struct PublicKeyComponents<B> {
    pub n: B,
    pub e: B,
}
impl<B> From<&PublicKey> for PublicKeyComponents<B>
where
    B: FromIterator<u8>,
{
    fn from(public_key: &PublicKey) -> Self {
        Self {
            n: public_key.n.be_bytes().collect(),
            e: public_key.e.be_bytes().collect(),
        }
    }
}
pub fn owned(key: &PublicKey) -> PublicKeyComponents<alloc::vec::Vec<u8>> { PublicKeyComponents::<alloc::vec::Vec<u8>>::from(key) }
"""

        const val M_IO = """
pub mod der;
pub mod writer;
pub mod der_writer;
"""

        const val M_IO_DER = """
#[derive(Clone, Copy)]
#[repr(u8)]
pub enum Tag { Integer = 2, Sequence = 0x30 }
impl From<Tag> for usize { fn from(tag: Tag) -> Self { tag as Self } }
impl From<Tag> for u8 { fn from(tag: Tag) -> Self { tag as Self } }
"""

        const val M_IO_WRITER = """
pub struct TooLongError(());
impl TooLongError { pub fn new() -> Self { TooLongError(()) } }
pub trait Accumulator {
    fn write_byte(&mut self, value: u8) -> Result<(), TooLongError>;
}
pub(super) struct LengthMeasurement { len: usize }
impl LengthMeasurement { pub fn zero() -> Self { Self { len: 0 } } }
impl From<LengthMeasurement> for usize {
    fn from(len: LengthMeasurement) -> usize { len.len }
}
impl Accumulator for LengthMeasurement {
    fn write_byte(&mut self, _value: u8) -> Result<(), TooLongError> { self.len += 1; Ok(()) }
}
"""

        const val M_IO_DER_WRITER = """
use super::{der::*, writer::*, *};
pub(super) fn write_tlv<F>(output: &mut dyn Accumulator, tag: Tag, write_value: F) -> Result<(), TooLongError>
where
    F: Fn(&mut dyn Accumulator) -> Result<(), TooLongError>,
{
    let length: usize = {
        let mut length = LengthMeasurement::zero();
        write_value(&mut length)?;
        length.into()
    };
    let length: u16 = length.try_into().map_err(|_| TooLongError::new())?;
    let [lo, _hi] = length.to_le_bytes();
    output.write_byte(tag.into())?;
    output.write_byte(lo)?;
    write_value(output)
}
"""
    }
}
