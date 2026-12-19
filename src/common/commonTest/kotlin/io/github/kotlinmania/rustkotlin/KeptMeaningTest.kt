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

/** Rust whose Kotlin could compile and do something else: a write that is lost, a function that is skipped or left out. */
class KeptMeaningTest {
    private val root = KmPath("build/test-scratch/kept-meaning-test")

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
    fun aMethodOfItsOwnNamedIntoIsNoConversion() {
        val der = translate("into", "lib.rs" to "pub mod der;", "der.rs" to DER)("common/commonMain:der/Der.kt")
        assertContains(der, "fun Usize.Companion.from(tag: Tag): Usize = tag.into().toUsize()")
        assertContains(der, "fun UByte.Companion.from(tag: Tag): UByte = tag.into()")
        assertContains(der, "&& tag.into() == actual && UByte.from(tag) == actual")
    }

    @Test
    fun whatIsKnownIsNotWrittenAgain() {
        val read = translate("known", "lib.rs" to "pub mod der;\npub mod sha;", "der.rs" to DER, "sha.rs" to SHA)
        val der = read("common/commonMain:der/Der.kt")
        assertContains(der, "matchVal == null -> ")
        assertFalse("!= null &&" in der, der)
        val sha = read("common/commonMain:sha/Sha.kt")
        assertContains(sha, "RustArray.zeroed((TWICE + 1u).toIndex(), PrimitiveLayouts.U8)")
        assertContains(sha, "RustArray.zeroed((3u.toUsize() * Limbs.MAX).toIndex(), PrimitiveLayouts.U64)")
        assertContains(sha, "RustArray.typeLayout(PrimitiveLayouts.U64, n.toIndex())")
        assertContains(sha, "(hi * 0x10u.toUByte()).toUByte() or lo")
        assertContains(sha, "@Suppress(\"UNCHECKED_CAST\")\n    val a1 = tupleVal1[0] as W32")
    }

    @Test
    fun aWriteThroughThePartsOfASliceReachesTheArray() {
        val counter = translate("parts", "lib.rs" to "pub mod counter;", "counter.rs" to COUNTER)("common/commonMain:counter/Counter.kt")
        assertContains(counter, "val elements = this.value")
        assertContains(counter, "elements[elements.len() - 4u],")
        assertContains(counter, "elements[elements.len() - 1u] = ")
    }

    @Test
    fun aPartOfATupleThatALoopWritesIsWrittenInTheSequence() {
        val cases = translate("tuples", "lib.rs" to "pub mod cases;", "cases.rs" to CASES)("common/commonMain:cases/Cases.kt")
        assertContains(cases, "for (writtenAt in 0u.toUsize() until this.attributes.len())")
        assertContains(cases, "this.attributes.set(writtenAt, this.attributes.get(writtenAt).copy(third = true))")
    }

    @Test
    fun aBorrowedIteratorGoesOnWhereItWasLeft() {
        val cases = translate("lines", "lib.rs" to "pub mod cases;", "cases.rs" to CASES)("common/commonMain:cases/Cases.kt")
        assertContains(cases, "val lines = text.lines().iterator()")
        assertContains(cases, "line.split(',', limit = 3)")
    }

    @Test
    fun aListThatAMethodTakesAsAnArrayIsWrittenBack() {
        val packet = translate("packet", "lib.rs" to "pub mod packet;", "packet.rs" to PACKET)("common/commonMain:packet/Packet.kt")
        assertContains(packet, "val (len: SliceMut<UByte>, rest) = split(plaintext, 4u.toUsize())")
        assertContains(packet, "cipher.encryptBlock(len, 4u.toUsize())")
    }

    @Test
    fun whatTheTestsOfEveryArchitectureCallIsCommon() {
        val read = translate("tested", "lib.rs" to "pub mod arch;", "arch.rs" to ARCH)
        assertContains(read("common/commonMain:arch/Arch.kt"), "public fun words(counter: RustArray<UInt>): RustArray<UInt>")
        assertContains(read("common/commonMain:arch/Arch.kt"), "public expect fun width(): UInt")
        assertContains(read("targets/aarch64/aarch64Main:arch/ArchAarch64.kt"), "public actual fun width(): UInt = 2u")
    }

    @Test
    fun aFunctionOfAnEnumIsNotTheVariantOfThatName() {
        val failure = translate("variant", "lib.rs" to "pub mod failure;", "failure.rs" to FAILURE)("common/commonMain:failure/Failure.kt")
        assertContains(failure, "public fun make(p: SliceRef<UByte>): Failure = Failure.partial(p)")
        assertContains(failure, "Failure.partialInner(p.len())")
    }

    @Test
    fun anImplementationBesideTheModuleOfItsTypeIsKept() {
        val plain = translate("beside", "lib.rs" to "pub mod plain;", "plain.rs" to PLAIN)("common/commonMain:plain/Plain.kt")
        assertContains(plain, "public open fun size(): Usize =")
        assertContains(plain, "public fun fromSlice(padding: SliceRef<UByte>?): Plain =")
    }

    @Test
    fun aFunctionInABodyIsTypedByTheOthersInThatBody() {
        val scalars = translate("nested", "lib.rs" to "pub mod scalars;", "scalars.rs" to SCALARS)("common/commonMain:scalars/Scalars.kt")
        assertContains(scalars, "val tmp = Elem.zero<R>()")
    }

    @Test
    fun aTypeThatHasTheNameOfAnAliasElsewhereIsItself() {
        val file =
            translate(
                "alias",
                "lib.rs" to "pub mod error;\npub mod digest;",
                "error.rs" to "pub struct TooLong<T> { pub given: T }\nimpl<T> TooLong<T> { pub fn new(given: T) -> Self { Self { given } } }",
                "digest.rs" to DIGEST,
            )
        assertContains(file("common/commonMain:error/Error.kt"), "public fun <T> new(given: T): TooLong<T>")
        assertContains(file("common/commonMain:digest/Digest.kt"), "Result.Err<ULong, TooLong>(")
    }
}

private const val COUNTER =
    """
pub struct Counter([u8; 16]);

impl Counter {
    pub fn increment_by(&mut self, by: u32) {
        let [.., c0, c1, c2, c3] = &mut self.0;
        let old: u32 = u32::from_be_bytes([*c0, *c1, *c2, *c3]);
        [*c0, *c1, *c2, *c3] = u32::to_be_bytes(old.wrapping_add(by));
    }
}
"""

private const val FAILURE =
    """
pub enum Failure { PartialInner(usize), Partial(usize) }

impl Failure {
    pub fn partial_inner(value: usize) -> Self { Self::PartialInner(value) }

    pub fn partial(padding: Option<&[u8]>) -> Self {
        match padding { None => Self::partial_inner(0), Some(p) => Self::partial_inner(p.len()) }
    }
}

pub fn make(p: &[u8]) -> Failure { Failure::partial(Some(p)) }
"""

private const val PLAIN =
    """
pub use self::inner::Plain;

mod inner {
    pub enum Plain { One(usize), Two(u8) }

    impl Plain {
        pub(super) fn one(value: usize) -> Self { Self::One(value) }
    }
}

impl Plain {
    pub fn from_slice(padding: Option<&[u8]>) -> Self {
        match padding { None => Self::one(0), Some(p) => Self::one(p.len()) }
    }

    pub fn size(&self) -> usize { match self { Self::One(v) => *v, Self::Two(v) => usize::from(*v) } }
}
"""

private const val SCALARS =
    """
use core::marker::PhantomData;

pub struct R;

pub struct Elem<E> { limbs: [u64; 4], e: PhantomData<E> }

impl<E> Elem<E> {
    pub fn zero() -> Self { Self { limbs: [0; 4], e: PhantomData } }
}

pub fn invert(a: &Elem<R>) -> Elem<R> {
    fn mul(a: &Elem<R>, b: &Elem<R>) -> Elem<R> {
        Elem { limbs: [a.limbs[0] * b.limbs[0], 0, 0, 0], e: PhantomData }
    }
    fn mul_zero(b: &Elem<R>) -> Elem<R> {
        let tmp = Elem::zero();
        mul(&tmp, b)
    }
    mul_zero(a)
}
"""

private const val DIGEST =
    """
use crate::error;

pub type TooLong = error::TooLong<u64>;

pub fn bits(bytes: u64) -> Result<u64, TooLong> {
    bytes.checked_mul(8).ok_or_else(|| TooLong::new(bytes))
}
"""

private const val CASES = """
pub struct Case {
    attributes: Vec<(String, String, bool)>,
}

impl Case {
    pub fn consume(&mut self, key: &str) -> Option<String> {
        for (name, value, consumed) in &mut self.attributes {
            if key == name {
                if *consumed {
                    panic!("twice");
                }
                *consumed = true;
                return Some(value.clone());
            }
        }
        None
    }
}

pub fn count(text: &str) -> usize {
    let lines = &mut text.lines();
    let mut n = 0;
    while take(lines) {
        n += 1;
    }
    n
}

fn take(lines: &mut dyn Iterator<Item = &str>) -> bool {
    lines.next().is_some()
}

pub fn fields(line: &str) -> Vec<&str> {
    line.splitn(3, ',').collect()
}
"""

private const val PACKET = """
pub struct Cipher(u8);

impl Cipher {
    pub fn encrypt_block<const N: usize>(&self, block: &mut [u8; N]) {
        for b in block.iter_mut() {
            *b ^= self.0;
        }
    }
}

pub fn seal(cipher: &Cipher, plaintext: &mut [u8]) {
    let (len, rest): (&mut [u8; 4], _) = split(plaintext);
    cipher.encrypt_block(len);
    rest[0] = 0;
}

fn split<T, const N: usize>(slice: &mut [T]) -> (&mut [T; N], &mut [T]) {
    let (head, tail) = slice.split_at_mut(N);
    (head.try_into().unwrap(), tail)
}
"""

private const val ARCH = """
#[cfg(target_arch = "aarch64")]
pub fn width() -> u32 {
    2
}

#[cfg(not(target_arch = "aarch64"))]
pub fn width() -> u32 {
    1
}

#[cfg(any(test, not(target_arch = "aarch64")))]
pub fn words(counter: [u32; 4]) -> [u32; 4] {
    counter
}
"""

private const val DER = """
#[derive(Clone, Copy, PartialEq)]
#[repr(u8)]
pub enum Tag { Boolean = 0x01, Integer = 0x02 }
impl From<Tag> for usize { fn from(tag: Tag) -> Self { Self::from(Tag::into(tag)) } }
impl From<Tag> for u8 { fn from(tag: Tag) -> Self { Tag::into(tag) } }
impl Tag { pub const fn into(self) -> u8 { self as u8 } }
pub fn check(tag: Tag, actual: u8) -> bool { usize::from(tag) != usize::from(actual) && tag.into() == actual && u8::from(tag) == actual }
pub fn first(rest: &[u8]) -> Result<u8, ()> {
    match rest.first() {
        None => Ok(0),
        Some(x) if x & 0x80 == 0x80 => Ok(1),
        Some(_) => Err(()),
    }
}
pub fn lines(lines: &mut dyn Iterator<Item = &str>) -> bool {
    loop {
        let line = lines.next();
        match line {
            None => return false,
            Some(text) if text.is_empty() => return true,
            Some(text) if text.starts_with('#') => {}
            Some(text) => return text.len() > 3,
        }
    }
}
"""

private const val SHA = """
use core::num::Wrapping;
type W32 = Wrapping<u32>;
pub const MAX: usize = 8;
pub const TWICE: usize = MAX * 2;
pub struct Limbs; impl Limbs { pub const MAX: usize = 6; }
fn step3(mut a: W32, b: W32, c: W32, d: W32, e: W32, f: fn(W32) -> W32) -> (W32, W32, W32, W32, W32) {
    a = f(a) + b;
    (a, b, c, d, e)
}
fn mixed(a: u32) -> (u32, u8, u32, u32) { (a, 1, a, a) }
pub fn run(h: &mut [W32; 5], f: fn(W32) -> W32) -> u32 {
    let (a, b, c, d, e) = (h[0], h[1], h[2], h[3], h[4]);
    let (a, b, c, d, e) = step3(a, b, c, d, e, f);
    h[0] = a + b + c + d + e;
    let (p, q, r, _) = mixed(3);
    p + q as u32 + r
}
pub fn bufs() -> usize {
    let a = [0u8; MAX];
    let b = [0u8; TWICE + 1];
    let c = [0u64; 3 * Limbs::MAX];
    a.len() + b.len() + c.len()
}

#[repr(C)]
pub struct Point {
    xyz: [u64; 3 * Limbs::MAX],
}

#[repr(C, align(64))]
pub struct Aligned<const N: usize>([u64; N]);

pub fn hex(hi: u8, lo: u8) -> u8 {
    (hi * 0x10) | lo
}
"""
