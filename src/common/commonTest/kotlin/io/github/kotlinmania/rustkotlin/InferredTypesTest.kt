package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import io.github.kotlinmania.io.files.Path as KmPath

/**
 * Types that only rustc's inference tells: the text beside the expression does not, and Kotlin either cannot find them or
 * needs another function for each.
 */
class InferredTypesTest {
    private val root = KmPath("build/test-scratch/inferred-types-test")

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

    @Test
    fun aMethodOfArraysOfSeveralLengthsIsAFunctionForEach() {
        val file = translate("split", "lib.rs" to "pub mod split;\npub mod tag;", "split.rs" to SPLIT, "tag.rs" to TAG)
        val tag = file("common/commonMain:tag/Tag.kt")
        assertContains(tag, "public fun key(value: RustArray<UByte>): Key = Key(words = arraySplitMapU8x16ToU32x4(value, ")
        assertContains(tag, "val (n0, n1, n2) = arraySplitMapU8x12ToU32x3(nonce.asRef(), ")
        assertContains(tag, "val unswapped: RustArray<ULong> = arraySplitMapU8x16ToU64x2(xi, ")
        val split = file("common/commonMain:split/Split.kt")
        assertContains(split, "fun arraySplitMapU8x16ToU32x4(array: RustArray<UByte>, f: (RustArray<UByte>) -> UInt): RustArray<UInt>")
    }

    @Test
    fun aConversionGoesToTheTypeItsResultIsUsedAs() {
        val tag = translate("into", "lib.rs" to "pub mod split;\npub mod tag;", "split.rs" to SPLIT, "tag.rs" to TAG)("common/commonMain:tag/Tag.kt")
        assertContains(tag, "public fun sealed(raw: RustArray<UByte>): Usize = finish(Tag.from(raw))")
        assertContains(tag, "val tag = when (val tryResult = Tag.tryFrom(data))")
        val over = translate("over", "lib.rs" to "pub mod over;\npub mod uses;", "over.rs" to OVER, "uses.rs" to USES)
        val declared = over("common/commonMain:over/Over.kt")
        assertContains(declared, "public fun within(data: SliceMut<UByte>): Usize = encrypt(Overlapping.from(data))")
        assertContains(declared, "public fun one(a: RustArray<UByte>): Usize = update((a).into())")
        val uses = over("common/commonMain:uses/Uses.kt")
        assertContains(uses, "import io.github.kotlinmania.demo.over.from\n")
        assertContains(uses, "public fun near(len: BlockLen): Usize = Usize.from(len)")
    }

    @Test
    fun aBareNumberIsOfTheTypeItIsUsedWith() {
        val numbers = translate("numbers", "lib.rs" to "pub mod numbers;", "numbers.rs" to NUMBERS)("common/commonMain:numbers/Numbers.kt")
        assertContains(numbers, "tail.fill(0u.toUByte())")
        assertContains(numbers, "bytes.fold(0u.toUByte(), { acc, b -> acc or b }) == 0u.toUByte()")
        assertContains(numbers, "val key1 = run { val slice = key; check(slice.len.toInt() == 32); slice }")
        assertContains(numbers, "val a = RustArray.zeroed(4, PrimitiveLayouts.U32)")
    }

    @Test
    fun aTypeThatOnlyTheResultTellsIsWritten() {
        val curve = translate("result", "lib.rs" to "pub mod mont;\npub mod curve;", "mont.rs" to MONT, "curve.rs" to CURVE)("common/commonMain:curve/Curve.kt")
        assertContains(curve, "generate<RustArray<UByte>>(n, { constructableZeroUByteArray32() })")
        assertContains(curve, "val zz: Elem<R> = q.elemProduct(z, z)\n    val plain: Elem<Unencoded> = run {")
        assertContains(curve, "val tmp = Elem.zero<R>()")
        assertContains(curve, "val bytes = RustArray.zeroed(32, PrimitiveLayouts.U8)")
    }
}

private const val SPLIT =
    """
pub trait ArraySplitMap<I, O, const CN: usize, const ON: usize> {
    fn array_split_map(self, f: impl Fn([I; CN]) -> O) -> [O; ON];
}

impl<I, O> ArraySplitMap<I, O, 4, 3> for [I; 12] {
    fn array_split_map(self, f: impl Fn([I; 4]) -> O) -> [O; 3] {
        let [a0, a1, a2, a3, b0, b1, b2, b3, c0, c1, c2, c3] = self;
        [f([a0, a1, a2, a3]), f([b0, b1, b2, b3]), f([c0, c1, c2, c3])]
    }
}

impl<I, O> ArraySplitMap<I, O, 4, 4> for [I; 16] {
    fn array_split_map(self, f: impl Fn([I; 4]) -> O) -> [O; 4] {
        let [a0, a1, a2, a3, b0, b1, b2, b3, c0, c1, c2, c3, d0, d1, d2, d3] = self;
        [f([a0, a1, a2, a3]), f([b0, b1, b2, b3]), f([c0, c1, c2, c3]), f([d0, d1, d2, d3])]
    }
}

impl<I, O> ArraySplitMap<I, O, 8, 2> for [I; 16] {
    fn array_split_map(self, f: impl Fn([I; 8]) -> O) -> [O; 2] {
        let [a0, a1, a2, a3, a4, a5, a6, a7, b0, b1, b2, b3, b4, b5, b6, b7] = self;
        [f([a0, a1, a2, a3, a4, a5, a6, a7]), f([b0, b1, b2, b3, b4, b5, b6, b7])]
    }
}
"""

private const val TAG =
    """
use crate::split::ArraySplitMap;
use core::num::NonZeroU32;

pub const NONCE_LEN: usize = 96 / 8;

pub struct Tag([u8; 16]);

impl From<[u8; 16]> for Tag {
    fn from(value: [u8; 16]) -> Self {
        Self(value)
    }
}

impl AsRef<[u8]> for Tag {
    fn as_ref(&self) -> &[u8] {
        &self.0
    }
}

pub struct TooLong(usize);

impl TryFrom<&[u8]> for Tag {
    type Error = TooLong;
    fn try_from(value: &[u8]) -> Result<Self, Self::Error> {
        let raw: [u8; 16] = value.try_into().map_err(|_| TooLong(value.len()))?;
        Ok(Self::from(raw))
    }
}

pub struct Nonce([u8; NONCE_LEN]);

impl AsRef<[u8; NONCE_LEN]> for Nonce {
    fn as_ref(&self) -> &[u8; NONCE_LEN] {
        &self.0
    }
}

pub struct Key {
    words: [u32; 4],
}

pub fn key(value: [u8; 16]) -> Key {
    Key { words: value.array_split_map(u32::from_le_bytes) }
}

pub fn counter(nonce: Nonce) -> u32 {
    let [n0, n1, n2] = nonce.as_ref().array_split_map(u32::from_le_bytes);
    n0 ^ n1 ^ n2
}

pub fn halves(xi: [u8; 16]) -> u64 {
    let unswapped: [u64; 2] = xi.array_split_map(u64::from_be_bytes);
    unswapped[0] ^ unswapped[1]
}

fn finish(tag: Tag) -> usize {
    tag.as_ref().len()
}

pub fn sealed(raw: [u8; 16]) -> usize {
    finish(raw.into())
}

pub fn opened(data: &[u8]) -> Result<usize, TooLong> {
    let tag = data.try_into()?;
    Ok(finish(tag))
}

pub fn increment(n: u32) -> Option<NonZeroU32> {
    let n: NonZeroU32 = n.try_into().ok()?;
    Some(n)
}
"""

private const val NUMBERS =
    """
pub struct Block {
    bytes: [u8; 16],
}

pub fn clear(block: &mut Block, len: usize) {
    let (head, tail) = block.bytes.split_at_mut(len);
    tail.fill(0);
    head[0] = 1;
}

pub fn all_zero(bytes: &[u8]) -> bool {
    bytes.iter().fold(0, |acc, b| acc | b) == 0
}

pub fn first_is_zero(bytes: &[u8]) -> bool {
    match bytes.first() {
        Some(b) => *b == 0,
        None => true,
    }
}

pub fn sum(words: &[u64]) -> u64 {
    let mut total = 0;
    for w in words {
        total += w;
    }
    total
}

pub struct Words([u32; 8]);

impl Words {
    pub fn new(value: [u32; 8]) -> Self {
        Self(value)
    }
}

pub fn opens(key: &[u8]) -> usize {
    let key = key.try_into().unwrap();
    take_key(key)
}

fn take_key(key: &[u8; 32]) -> usize {
    key.len()
}

pub struct Wrapper([u8; 32]);

impl Wrapper {
    pub fn new(key: [u8; 32]) -> Self {
        Self(key)
    }
}

pub fn two(keys: &[u8; 64]) -> (Wrapper, Wrapper) {
    let (k_2, k_1) = keys.split_at(32);
    (Wrapper::new(k_1.try_into().unwrap()), Wrapper::new(k_2.try_into().unwrap()))
}

pub fn nonzero(n: u32) -> core::num::NonZeroU32 {
    core::num::NonZeroU32::try_from(n).unwrap()
}

pub fn count(n: usize) -> Option<u32> {
    let n = u32::try_from(n).ok()?;
    Some(n << 1)
}

pub fn shifted(x: u64) -> u32 {
    let mut a = [0; 4];
    a[1] = 7;
    for i in 0..4 {
        a[i] += (x >> (i * 8)) as u32;
    }
    a[0] | a[1] & 0xff
}
"""

private const val OVER =
    """
pub struct Overlapping<'i, T> {
    in_out: &'i mut [T],
    start: usize,
}

impl<'i, T> Overlapping<'i, T> {
    pub fn new(in_out: &'i mut [T], start: usize) -> Self {
        Self { in_out, start }
    }
    pub fn len(&self) -> usize {
        self.in_out.len() - self.start
    }
}

impl<'i, T> From<&'i mut [T]> for Overlapping<'i, T> {
    fn from(in_out: &'i mut [T]) -> Self {
        Self { in_out, start: 0 }
    }
}

#[derive(Clone, Copy)]
pub struct AsChunks<'a, T, const N: usize>(&'a [T]);

impl<'a, T, const N: usize> AsChunks<'a, T, N> {
    pub fn len(&self) -> usize {
        self.0.len() / N
    }
}

impl<'a, T, const N: usize> From<&'a [T; N]> for AsChunks<'a, T, N> {
    fn from(array: &'a [T; N]) -> Self {
        Self(array)
    }
}

pub fn as_chunks<T, const N: usize>(slice: &[T]) -> (AsChunks<T, N>, &[T]) {
    let whole = slice.len() / N;
    (AsChunks(&slice[..whole * N]), &slice[whole * N..])
}

pub fn encrypt(mut in_out: Overlapping<'_, u8>) -> usize {
    in_out.len()
}

pub fn within(data: &mut [u8]) -> usize {
    encrypt(data.into())
}

pub fn padded(data: &mut [u8; 64]) -> usize {
    let (head, tail) = data.split_at_mut(16);
    encrypt(tail.into()) + head.len()
}

fn update(blocks: AsChunks<u8, 16>) -> usize {
    blocks.len()
}

pub fn one(a: [u8; 16]) -> usize {
    update((&a).into())
}

pub struct BlockLen(usize);

impl From<BlockLen> for usize {
    fn from(len: BlockLen) -> usize {
        len.0
    }
}

pub fn block_len(len: BlockLen) -> usize {
    let n: usize = len.into();
    n * 2
}

pub fn times(len: BlockLen, n: usize) -> usize {
    n * usize::from(len)
}

pub fn whole(block: &mut [u8; 16]) -> usize {
    encrypt(block.as_mut().into())
}
"""

private const val USES =
    """
use crate::over::BlockLen;

pub fn far(len: BlockLen) -> usize {
    usize::from(len)
}

pub fn near(len: BlockLen) -> usize {
    len.into()
}
"""

private const val MONT =
    """
use core::marker::PhantomData;

pub trait Encoding {}
pub trait ReductionEncoding {
    type Output: Encoding;
}

#[derive(Copy, Clone)]
pub enum Unencoded {}
impl Encoding for Unencoded {}

#[derive(Copy, Clone)]
pub enum R {}
impl Encoding for R {}
impl ReductionEncoding for R {
    type Output = Unencoded;
}

#[derive(Copy, Clone)]
pub enum RInverse {}
impl Encoding for RInverse {}
impl ReductionEncoding for Unencoded {
    type Output = RInverse;
}

pub trait ProductEncoding {
    type Output: Encoding;
}

impl<E: ReductionEncoding> ProductEncoding for (Unencoded, E) {
    type Output = E::Output;
}

impl<E: Encoding> ProductEncoding for (R, E) {
    type Output = E;
}

pub struct Elem<E: Encoding> {
    pub limbs: [u64; 6],
    encoding: PhantomData<E>,
}

impl<E: Encoding> Elem<E> {
    pub fn zero() -> Self {
        Self { limbs: [0; 6], encoding: PhantomData }
    }
}

pub struct Ops {
    q: u64,
}

impl Ops {
    pub fn elem_product<EA: Encoding, EB: Encoding>(
        &self,
        a: &Elem<EA>,
        b: &Elem<EB>,
    ) -> Elem<<(EA, EB) as ProductEncoding>::Output>
    where
        (EA, EB): ProductEncoding,
    {
        let mut r = Elem::zero();
        r.limbs[0] = a.limbs[0] * b.limbs[0] * self.q;
        r
    }

    pub fn is_zero(&self, a: &Elem<Unencoded>) -> bool {
        a.limbs[0] == 0
    }
}
"""

private const val CURVE =
    """
use crate::mont::{Elem, Ops, R, Unencoded};

pub struct Random<T>(T);

impl<T> Random<T> {
    pub fn expose(self) -> T {
        self.0
    }
}

pub trait Constructable: Sized {
    fn zero() -> Self;
}

impl Constructable for [u8; 32] {
    fn zero() -> Self {
        [0u8; 32]
    }
}

pub struct Unspecified;

pub fn generate<T: Constructable>(seed: u8) -> Result<Random<T>, Unspecified> {
    if seed == 0 {
        return Err(Unspecified);
    }
    Ok(Random(T::zero()))
}

pub fn seeded(n: u8) -> Result<[u8; 32], Unspecified> {
    let seed: [u8; 32] = generate(n)?.expose();
    Ok(seed)
}

pub fn affine(q: &Ops, z: &Elem<R>, x: &Elem<Unencoded>) -> bool {
    let zz = q.elem_product(z, z);
    let plain = {
        let zzz = q.elem_product(&zz, z);
        q.elem_product(&zzz, x)
    };
    q.is_zero(&plain)
}

fn same(a: &Elem<R>) -> u64 {
    a.limbs[1]
}

pub fn table() -> u64 {
    let mut tmp = Elem::zero();
    tmp.limbs[1] = 3;
    let d = [same(&tmp); 4];
    d[0]
}

pub fn encode(x: u8) -> [u8; 32] {
    let mut bytes = [0; 32];
    to_bytes(&mut bytes, x);
    let sign = bytes[0] & 1;
    bytes[31] ^= sign << 7;
    bytes
}

fn to_bytes(out: &mut [u8; 32], x: u8) {
    out[0] = x;
}

pub fn padded(input: &[u8]) -> usize {
    let mut block = [0u8; 16];
    let (used, rest) = block.split_at_mut(input.len());
    used.copy_from_slice(input);
    rest.fill(1);
    take(&block) + fill_all(&mut block[..4])
}

fn take(block: &[u8; 16]) -> usize {
    block.len()
}

fn fill_all(block: &mut [u8]) -> usize {
    block.fill(9);
    block.len()
}
"""
