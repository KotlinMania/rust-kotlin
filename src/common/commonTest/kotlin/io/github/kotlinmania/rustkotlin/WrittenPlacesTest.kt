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
 * What is written to a part of an array, to an array that a newtype keeps in native memory, and through a reference to a
 * buffer stays in the place that Rust writes to, and a clone shares none of it.
 */
class WrittenPlacesTest {
    private val root = KmPath("build/test-scratch/written-places-test")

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

    private val lent by lazy {
        translate(
            "lent",
            "lib.rs" to LENT_LIB,
            "aes/ffi.rs" to LENT_AES_FFI,
            "aes/mod.rs" to LENT_AES_MOD,
            "lent.rs" to LENT_LENT,
        )
    }

    private val parts by lazy {
        translate(
            "parts",
            "lib.rs" to PARTS_LIB,
            "cell.rs" to PARTS_CELL,
            "keys.rs" to PARTS_KEYS,
            "parts.rs" to PARTS_PARTS,
        )
    }

    private val counter by lazy {
        translate(
            "counter",
            "lib.rs" to COUNTER_LIB,
            "counter.rs" to COUNTER_COUNTER,
            "user.rs" to COUNTER_USER,
        )
    }

    @Test
    fun whatIsWrittenToAPartOfAnArrayStaysInTheArray() {
        val held = parts("common/commonMain:parts/Parts.kt")
        assertContains(held, "this.bytes.sliceMut(RangeFrom(start = n)).fill(0u.toUByte())")
        assertContains(held, "this.words.sliceMut(RangeInclusive.new(1u.toUsize(), n)).fill(0uL)")
        assertContains(held, "this.bytes.sliceMut(RangeTo(end = n)).reverse()")
        assertContains(held, "this.words.sliceMut(RangeTo(end = n)).sort()")
        assertContains(held, "for (idx in 0u.toUsize() until this.words[RangeFrom(start = n)].len) {")
        assertContains(held, "this.words[RangeFrom(start = n)][idx] += 1uL")
        assertContains(held, "this.bytes.sliceMut(RangeFrom(start = 1u.toUsize())).rotateLeft(1u.toUsize())")
    }

    @Test
    fun anArrayThatANewtypeHoldsInNativeMemoryIsPutBack() {
        val counted = counter("common/commonMain:counter/Counter.kt").replace(Regex("\\s+"), " ")
        assertContains(counted, "this.value[0u.toUsize()] = this.value[0u.toUsize()].wrappingAdd(1u.toUByte()) return this.value[0u.toUsize()]")
        assertContains(counted, "this.value[at] = this.next()")
        assertContains(counted, "this.value.sliceMut(RangeTo(end = 4u.toUsize())).copyFromSlice(RustArray.of(PrimitiveLayouts.U8, 1u.toUByte(), 2u.toUByte(), 3u.toUByte(), 4u.toUByte()))")
        assertContains(counted, "val (low, high) = this.value.splitAtMut(BLOCK_LEN / 2u)")
        val cell = parts("common/commonMain:cell/Cell.kt").replace(Regex("\\s+"), " ")
        assertContains(cell, "val (low, high) = this.value.splitAtMut(8u.toUsize()) low[0u.toUsize()] = high[0u.toUsize()]")
    }

    @Test
    fun aNewtypeTakenApartInItsParameterIsPutBackWhereItIsWritten() {
        val cell = parts("common/commonMain:cell/Cell.kt").replace(Regex("\\s+"), " ")
        assertContains(cell, "high[7u.toUsize()] = ends[0u.toUsize()] destructuredArg0.value = xi }")
        assertContains(cell, "return xi[0u.toUsize()] } finally { destructuredArg0.value = xi }")
        assertContains(cell, "public fun readOnly(destructuredArg0: Xi): UByte { val xi = destructuredArg0.value return xi[0u.toUsize()] }")
    }

    @Test
    fun aNewtypeInNativeMemoryHasTheLayoutOfItsArray() {
        val cell = parts("common/commonMain:cell/Cell.kt")
        assertContains(cell, "public val fieldLayout: TypeLayout<Block> = RustArray.typeLayout(PrimitiveLayouts.U8, BLOCK_LEN.toIndex()),")
        assertFalse("NativeHandleTypeLayout" in cell)
    }

    @Test
    fun aCloneSharesNothingThatIsWritten() {
        val sources = lent("common/commonMain:lent/Lent.kt")
        assertContains(sources, "public open fun clone(): BlockState = BlockState(state.clone(), done)")
        assertContains(sources, "public open fun clone(): Context = Context(block.clone(), pending.copy(), names.clone(), numPending)")
    }

    @Test
    fun aBufferAssignedThroughItsReferenceIsTheCallersOwn() {
        val sources = lent("common/commonMain:lent/Lent.kt")
        assertContains(sources, "u.cloneFrom(k.clone())")
        assertContains(sources, "k.cloneFrom(newK)")
        assertContains(sources, "text.cloneFrom(RustAllocString.from(with))")
    }

    @Test
    fun aPointerToATypeParameterStepsByTheElement() {
        assertContains(lent("common/commonMain:lent/Lent.kt"), "outputConst.add(this.start, this.inOut.elementLayout)")
    }

    @Test
    fun whatCWritesToLivesInTheLayoutOfItsType() {
        val sources = lent("common/commonMain:aes/ffi/Ffi.kt")
        assertContains(sources, "MaybeUninit.uninit(RustArray.typeLayout(PrimitiveLayouts.U8, BLOCK_LEN.toIndex()))")
        assertContains(sources, "stackFrame.alloc(AesKey.TYPE_LAYOUT, AesKey(")
    }

    @Test
    fun aVectorIsEqualToASliceOfTheSameElements() {
        assertContains(parts("common/commonMain:keys/Keys.kt") + parts("common/commonMain:parts/Parts.kt"), "v.asRef() == list && array == v.asRef()")
    }

    private companion object {
        const val LENT_LIB = """
pub mod aes;
pub mod lent;
"""

        const val LENT_AES_FFI = """
use super::Block;
use core::ffi::{c_int, c_uint};

#[repr(C)]
#[derive(Clone)]
pub struct AES_KEY {
    pub rd_key: [u32; 4 * (MAX_ROUNDS + 1)],
    pub rounds: c_uint,
}

const MAX_ROUNDS: usize = 14;

impl AES_KEY {
    pub unsafe fn new(
        f: unsafe extern "C" fn(*const u8, c_int, *mut AES_KEY) -> c_int,
        bytes: &[u8],
    ) -> Result<Self, ()> {
        let mut key = Self {
            rd_key: [0; 4 * (MAX_ROUNDS + 1)],
            rounds: 0,
        };
        if 0 == unsafe { f(bytes.as_ptr(), 128, &mut key) } {
            Ok(key)
        } else {
            Err(())
        }
    }

    pub unsafe fn encrypt_block(
        &self,
        f: unsafe extern "C" fn(&Block, *mut Block, &AES_KEY),
        a: Block,
    ) -> Block {
        let mut result = core::mem::MaybeUninit::uninit();
        unsafe {
            f(&a, result.as_mut_ptr(), self);
            result.assume_init()
        }
    }
}
"""

        const val LENT_AES_MOD = """
pub mod ffi;
pub const BLOCK_LEN: usize = 16;
pub type Block = [u8; BLOCK_LEN];
"""

        const val LENT_LENT = """
#[derive(Clone)]
pub enum State {
    Wide([u64; 8]),
    Narrow([u32; 8]),
}

#[derive(Clone)]
pub struct BlockState {
    state: State,
    done: u64,
}

impl BlockState {
    pub fn new() -> Self {
        Self { state: State::Narrow([0; 8]), done: 0 }
    }
    pub fn update(&mut self, n: u64) {
        self.done += n;
    }
}

#[derive(Clone)]
pub struct Context {
    block: BlockState,
    pending: [u8; 4],
    names: Vec<u8>,
    num_pending: usize,
}

impl Context {
    pub fn new() -> Self {
        Self { block: BlockState::new(), pending: [0; 4], names: Vec::new(), num_pending: 0 }
    }
    pub fn update(&mut self, n: u64) {
        self.block.update(n);
    }
    pub fn done(&self) -> u64 {
        self.block.done
    }
}

pub struct Overlapping<'o, T> {
    in_out: &'o mut [T],
    start: usize,
}

impl<'o, T> Overlapping<'o, T> {
    pub fn new(in_out: &'o mut [T], start: usize) -> Self {
        Self { in_out, start }
    }
    pub fn len(&self) -> usize {
        self.in_out.len() - self.start
    }
    pub fn into_unwritten_output(self) -> &'o mut [T] {
        let len = self.len();
        &mut self.in_out[..len]
    }
    pub fn with_input_output_len<R>(self, f: impl FnOnce(*const T, *mut T, usize) -> R) -> R {
        let len = self.len();
        let output = self.in_out.as_mut_ptr();
        let output_const: *const T = output;
        let input = if self.start == 0 {
            output_const
        } else {
            unsafe { output_const.add(self.start) }
        };
        f(input, output, len)
    }
}

pub fn overwrite(to: &mut [u8], from: &[u8]) {
    to[..from.len()].copy_from_slice(from);
}

pub fn finish(in_out: Overlapping<u8>, buf: &[u8; 4]) {
    overwrite(in_out.into_unwritten_output(), buf);
}

pub struct Signing {
    format: fn(x: u8, out: &mut [u8]) -> usize,
}

fn fixed(x: u8, out: &mut [u8]) -> usize {
    out[0] = x;
    1
}

pub static FIXED: Signing = Signing { format: fixed };

pub struct Signature {
    value: [u8; 8],
    limbs: [u64; 2],
    len: usize,
}

fn fill_limbs(to: &mut [u64]) {
    to[0] = 7;
}

impl Signature {
    pub fn new<F>(fill: F) -> Self
    where
        F: FnOnce(&mut [u8; 8]) -> usize,
    {
        let mut r = Self { value: [0; 8], limbs: [0; 2], len: 0 };
        r.len = fill(&mut r.value);
        r
    }
    pub fn with_limbs(fill: impl FnOnce(&mut [u64; 2])) -> Self {
        let mut r = Self { value: [0; 8], limbs: [0; 2], len: 0 };
        fill(&mut r.limbs);
        r
    }
    pub fn bytes(&self) -> &[u8] {
        &self.value[..self.len]
    }
}

pub fn sign(alg: &Signing, x: u8) -> Signature {
    Signature::new(|sig_bytes| (alg.format)(x, sig_bytes))
}

pub fn sign_limbs() -> Signature {
    Signature::with_limbs(|limbs| fill_limbs(limbs))
}

pub fn halves(len: usize) -> Vec<u8> {
    let mut result = vec![4u8; 1 + 2 * len];
    {
        let (x, y) = (&mut result[1..]).split_at_mut(len);
        x[0] = 1;
        y[0] = 2;
    }
    let (_, last) = result[1..].split_at_mut(len);
    last[1] = 3;
    result
}

pub fn iterate(times: usize) -> Vec<u8> {
    fn step(times: usize, k: &mut Vec<u8>, u: &mut Vec<u8>) {
        for _ in 0..times {
            let new_k = vec![k[0] + 1, u[0]];
            *u = k.clone();
            *k = new_k;
        }
    }
    let mut k = vec![1u8, 2];
    let mut u = k.clone();
    step(1, &mut k, &mut u);
    step(times, &mut k, &mut u);
    k
}

pub fn reset(text: &mut String, with: &str) {
    *text = String::from(with);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_clone_is_apart() {
        let a = Context::new();
        let mut b = a.clone();
        b.update(3);
        assert_eq!(a.done(), 0);
        assert_eq!(b.done(), 3);
        assert_eq!(iterate(2).len(), 2);
    }
}
"""

        const val PARTS_LIB = """
pub mod cell;
pub mod parts;
pub mod keys;
"""

        const val PARTS_CELL = """
pub const BLOCK_LEN: usize = 16;
pub type Block = [u8; BLOCK_LEN];

#[repr(transparent)]
pub struct Xi(pub Block);

#[repr(transparent)]
pub struct Words(pub [u32; 4]);

extern "C" {
    fn mix(xi: &mut Xi, data: *const u8, len: usize);
    fn mix_words(words: &mut Words);
}

impl Xi {
    pub fn mix(&mut self, data: &[u8]) {
        unsafe { mix(self, data.as_ptr(), data.len()) }
    }
    pub fn of(block: Block) -> Self {
        Self(block)
    }
}

impl Words {
    pub fn mixed(mut self) -> [u32; 4] {
        unsafe { mix_words(&mut self) };
        self.0
    }
}

pub fn swap_halves(Xi(xi): &mut Xi, f: impl FnOnce(&mut [u8; 2])) {
    let mut ends = [xi[0], xi[15]];
    f(&mut ends);
    let (low, high) = xi.split_at_mut(BLOCK_LEN / 2);
    low[0] = ends[1];
    high[7] = ends[0];
}

pub fn first_if_set(Xi(xi): &mut Xi, set: bool) -> u8 {
    if !set {
        return 0;
    }
    xi[0] = 1;
    xi[0]
}

pub fn read_only(Xi(xi): &Xi) -> u8 {
    xi[0]
}

impl Xi {
    pub fn set(&mut self, n: usize) {
        self.0[0] = 5;
        self.0[n..].fill(0);
        self.0.reverse();
        let block = &mut self.0;
        block[1] = 3;
        for b in self.0.iter_mut() {
            *b ^= 1;
        }
        self.0[2..4].copy_from_slice(&[7, 8]);
        let (low, high) = self.0.split_at_mut(8);
        low[0] = high[0];
    }
}

pub fn count(Words(words): &mut Words) -> u32 {
    words[0] += 1;
    words[0]
}
"""

        const val PARTS_KEYS = """
use crate::cell::{Block, Words, Xi};

pub struct Context {
    xi: Xi,
    words: Words,
}

impl Context {
    pub fn new(block: Block) -> Self {
        Self { xi: Xi(block), words: Words([0; 4]) }
    }
    pub fn add(&mut self, data: &[u8]) {
        self.xi.mix(data);
    }
    pub fn finish(self) -> Block {
        self.xi.0
    }
}
"""

        const val PARTS_PARTS = """
pub struct Held {
    pub bytes: [u8; 16],
    pub words: [u64; 4],
}

pub fn zero_tail(mut output: [u8; 16], n: usize) -> [u8; 16] {
    output[n..].fill(0);
    output
}

pub fn zero_head(words: &mut [u64; 4], n: usize) {
    words[..n].fill(7);
}

pub fn zero_all(words: &mut [u64; 4]) {
    words[..].fill(0);
    words.fill(1);
}

impl Held {
    pub fn clear(&mut self, n: usize) {
        self.bytes[n..].fill(0);
        self.words[1..=n].fill(0);
    }
    pub fn turn(&mut self, n: usize) {
        self.bytes[..n].reverse();
        self.words[n..].reverse();
        self.words[..n].sort();
        self.bytes[1..].rotate_left(1);
        self.words[1..].rotate_left(1);
        self.words[1..].swap(0, 1);
    }
    pub fn count(&mut self, n: usize) {
        for word in self.words[n..].iter_mut() {
            *word += 1;
        }
        for byte in self.bytes[n..].iter_mut() {
            *byte ^= 1;
        }
        self.words[n..].iter_mut().for_each(|word| *word = 0);
        if let Some(last) = self.words[..n].last_mut() {
            *last = 3;
        }
    }
    pub fn halves(&mut self, n: usize) {
        let (a, b) = self.words[1..].split_at_mut(n);
        a[0] = b[0];
        let (c, d) = self.bytes[1..].split_at_mut(n);
        c[0] = d[0];
        for pair in self.bytes[2..].chunks_exact_mut(2) {
            pair[0] = pair[1];
        }
        for pair in self.words[2..].chunks_mut(2) {
            pair[0] = 1;
        }
    }
}

pub fn fill_in_list(values: &mut [u32], n: usize) {
    values[n..].fill(9);
}

pub fn numbered(bytes: &mut [u8; 8], v: &mut Vec<u32>, n: usize) {
    for (i, b) in bytes[n..].iter_mut().enumerate() {
        *b = i as u8;
    }
    for x in v[1..n].iter_mut() {
        *x += 1;
    }
    for x in &mut bytes[..4] {
        *x = 0;
    }
    v[n..].fill(1);
    bytes[..4].iter_mut().zip(v[1..].iter()).for_each(|(b, x)| *b ^= *x as u8);
}

pub fn nested(blocks: &mut [[u8; 4]; 2], i: usize) {
    blocks[i][1..].fill(0);
    blocks[0][..2].copy_from_slice(&[1, 2]);
}

pub fn has(v: &Vec<u8>, list: &[u8]) -> bool {
    if *v == list {
        return true;
    }
    list != &v[1..]
}

pub fn same(v: &Vec<u8>, list: &[u8], array: [u8; 4]) -> bool {
    v.as_ref() == list && array == *v.as_ref() && list != v.as_slice() && *list == v[..]
}
"""

        const val COUNTER_LIB = """
pub mod counter;
pub mod user;
"""

        const val COUNTER_COUNTER = """
pub const BLOCK_LEN: usize = 16;

#[repr(transparent)]
pub struct Counter(pub [u8; BLOCK_LEN]);

extern "C" {
    fn step(counter: &mut Counter);
}

impl Counter {
    pub fn step(&mut self) {
        unsafe { step(self) }
    }

    pub fn next(&mut self) -> u8 {
        self.0[0] = self.0[0].wrapping_add(1);
        self.0[0]
    }

    pub fn store_next(&mut self, at: usize) {
        self.0[at] = self.next();
    }

    pub fn store(&mut self, at: usize, value: u8) {
        self.0[at] ^= value;
        self.0[..4].copy_from_slice(&[1, 2, 3, 4]);
    }

    pub fn halves(&mut self, value: u8) {
        let (low, high) = self.0.split_at_mut(BLOCK_LEN / 2);
        low[0] = value;
        let seen = high[0];
        high[1] = seen;
        self.step();
    }

    pub fn typed(&mut self) -> u8 {
        let block: &mut [u8] = &mut self.0;
        block[1] = 9;
        block.len() as u8
    }

    pub fn lent(&mut self, f: fn(&mut [u8]) -> bool) -> bool {
        f(&mut self.0[4..])
    }

    pub fn sum(&mut self) -> u32 {
        self.0.iter_mut().map(|b| { *b += 1; u32::from(*b) }).sum()
    }

    pub fn clear_if(&mut self, set: bool) {
        if set {
            self.0[0] = 0;
        } else {
            self.0.fill(1);
        }
        match self.0[1] {
            0 => self.0[2] = 1,
            _ => {}
        }
    }
}
"""

        const val COUNTER_USER = """
use crate::counter::Counter;
use core::num::NonZeroU32;

impl Counter {
    pub fn increment_by(&mut self, increment_by: NonZeroU32) {
        let [.., c0, c1, c2, c3] = &mut self.0;
        let old_value: u32 = u32::from_be_bytes([*c0, *c1, *c2, *c3]);
        let new_value = old_value.wrapping_add(increment_by.get());
        [*c0, *c1, *c2, *c3] = u32::to_be_bytes(new_value);
    }
}

pub fn started(value: u8) -> Counter {
    let mut counter = Counter([0; 16]);
    counter.0[15] = value;
    for (i, b) in counter.0[..4].iter_mut().enumerate() {
        *b = i as u8;
    }
    counter
}
"""
    }
}
