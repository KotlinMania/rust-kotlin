package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import io.github.kotlinmania.io.files.Path as KmPath

/**
 * The text of `{:?}`, of `{:02x}` and of a failed assertion is the one that Rust gives.
 */
class DebugTextsTest {
    private val root = KmPath("build/test-scratch/debug-texts-test")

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

    private val texts by lazy {
        translate(
            "texts",
            "lib.rs" to TEXTS_LIB,
            "ids.rs" to TEXTS_IDS,
        )
    }

    private val ids by lazy { texts("common/commonMain:ids/Ids.kt") }

    @Test
    fun aDerivedDebugPrintsTheNamesOfRust() {
        val structs = texts("common/commonMain:DemoStructs.kt")
        assertContains(structs, "override fun toString(): String = \"Source(())\"")
        assertContains(structs, "Params { key_bytes: ")
    }

    @Test
    fun aVariantPrintsItsRustName() {
        assertContains(ids, "Aes128Gcm -> \"AES_128_GCM\"")
        assertContains(ids, "is Empty -> \"Empty\"")
        assertEquals(2, ids.split("final override fun toString(): String =").size - 1)
    }

    @Test
    fun aDebugOfABoundedTypeIsItsText() {
        assertContains(ids, "override fun toString(): String = StringBuilder().also { (this as UnparsedKey<SliceRef<UByte>>).fmtOfInstance(it) }.toString()")
        assertContains(ids, "import io.github.kotlinmania.demo.ids.fmt as fmtOfInstance\n")
    }

    @Test
    fun hexadecimalDigitsFillTheirWidth() {
        assertContains(ids, "byte.toString(16).padStart(2, '0')")
        assertContains(ids, "\"0x\" + x.toUInt().toString(16).uppercase().padStart(8, '0')")
        assertContains(ids, "b.toString(16).padStart(8)")
    }

    @Test
    fun anAssertionThatATestLooksForHasItsText() {
        assertContains(texts("common/commonMain:DemoStructs.kt"), "check(!this.isZero(a)) { \"assertion failed: !self.is_zero(a)\" }")
    }

    @Test
    fun aWrittenEqualityOfAGenericTypeIsItsEquals() {
        assertContains(ids, "is Data<*> -> this.eq(other as Data<A>)")
        assertContains(ids, "is Pairs<*, *> -> this.eq(other as Pairs<A, B>)")
    }

    @Test
    fun anAssertionComparesTheWholeOfEachSide() {
        val tests = texts("common/commonTest:ids/IdsInlineTests.kt")
        assertContains(tests, "check(b == (a && b))")
        assertContains(tests, "check((a || b) == a)")
        assertContains(tests, "check(a != (n == 4u.toUByte()))")
        assertContains(tests.replace(Regex("\\s+"), " "), "check((if (a) { 1 } else { 2 }) == 1)")
    }

    @Test
    fun theWidestNumberOfAnotherTypeIsTheWidestUsize() {
        assertContains(ids, "public val MOST: Usize = widened(UInt.MAX_VALUE)")
        assertContains(ids, "public fun new(algorithm: AlgorithmID, bytes: SliceRef<UByte>): UnparsedKey<SliceRef<UByte>> = UnparsedKey(algorithm = algorithm, bytes = bytes)")
    }

    private companion object {
        const val TEXTS_LIB = """
extern crate alloc;
use alloc::string::String;

#[derive(Debug, Clone)]
pub struct Source(());

#[derive(Debug)]
pub struct Marker;

pub struct Boxed {
    pub inner: Source,
}

#[derive(Debug)]
pub struct Params {
    pub key_bytes: [u8; 3],
    pub label: String,
    limit: Option<u32>,
    source: Source,
}

impl Params {
    pub fn new(key_bytes: [u8; 3], label: &str) -> Self {
        Self { key_bytes, label: String::from(label), limit: Some(3), source: Source(()) }
    }

    pub fn check(&self, a: u32) -> u32 {
        assert!(!self.key_bytes.is_empty());
        assert!(!self.is_zero(a));
        100 / a
    }

    fn is_zero(&self, a: u32) -> bool { a == 0 }
}

pub fn source() -> Source { Source(()) }

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    #[should_panic(expected = "!self.is_zero(a)")]
    fn zero() {
        let _ = Params::new([1, 2, 3], "x").check(0);
    }

    #[test]
    fn text() {
        assert_eq!("Source(())", alloc::format!("{:?}", source()));
        assert_eq!(
            "Params { key_bytes: [1, 2, 3], label: \"x\", limit: Some(3), source: Source(()) }",
            alloc::format!("{:?}", Params::new([1, 2, 3], "x"))
        );
    }
}
pub mod ids;
"""

        const val TEXTS_IDS = """
extern crate alloc;

#[allow(non_camel_case_types)]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum AlgorithmID {
    AES_128_GCM,
    CHACHA20_POLY1305,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Curve {
    P256,
    P384,
}

#[derive(Debug)]
pub enum Shape<'a, T> {
    Empty,
    Circle(u32),
    Label { text_of: &'a str, held: T },
    Bytes([u8; 2]),
}

pub struct UnparsedKey<B> {
    algorithm: AlgorithmID,
    bytes: B,
}

impl<B: AsRef<[u8]>> UnparsedKey<B> {
    pub fn new(algorithm: AlgorithmID, bytes: B) -> Self {
        Self { algorithm, bytes }
    }
}

impl<B> core::fmt::Debug for UnparsedKey<B>
where
    B: AsRef<[u8]>,
{
    fn fmt(&self, f: &mut core::fmt::Formatter) -> Result<(), core::fmt::Error> {
        f.debug_struct("UnparsedKey")
            .field("algorithm", &self.algorithm)
            .field("len", &self.bytes.as_ref().len())
            .finish()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn text() {
        assert_eq!("AES_128_GCM", alloc::format!("{:?}", AlgorithmID::AES_128_GCM));
        assert_eq!("Circle(3)", alloc::format!("{:?}", Shape::<u8>::Circle(3)));
        let key = UnparsedKey::new(AlgorithmID::CHACHA20_POLY1305, &[1u8, 2]);
        assert_eq!("UnparsedKey { algorithm: CHACHA20_POLY1305, len: 2 }", alloc::format!("{:?}", key));
    }
}

pub fn hex(fmt: &mut core::fmt::Formatter, bytes: &[u8]) -> Result<(), core::fmt::Error> {
    for byte in bytes {
        write!(fmt, "{:02x}", byte)?;
    }
    Ok(())
}

pub fn hexes(a: i32, b: u16, name: &str) -> alloc::string::String {
    let mut text = alloc::string::String::new();
    for x in [a, a + 1] {
        text.push_str(&alloc::format!("{x:#010X} {b:>4} {b:8x} {0:b} {name} {n:o};", b + 1, n = b));
    }
    text
}

const fn widened(x: u32) -> usize { x as usize }

pub const MOST: usize = widened(u32::MAX);

pub fn fits(bytes: &[u8]) -> bool { bytes.len() <= u32::MAX as usize && bytes.len() < MOST && widened(7) == 7 }

#[derive(Clone)]
pub struct Data<A>(A);

impl<A> PartialEq for Data<A> where A: PartialEq {
    fn eq(&self, other: &Self) -> bool { self.0.eq(&other.0) }
}

pub struct Pairs<A, B> { a: A, b: B }

impl<A: PartialEq, B: PartialEq> PartialEq for Pairs<A, B> {
    fn eq(&self, other: &Self) -> bool { self.a == other.a && self.b == other.b }
}

pub fn same(a: &Data<u8>) -> bool { a == &a.clone() }

#[cfg(test)]
mod equality_tests {
    #[test]
    fn compares_the_whole_of_each_side() {
        let (a, b, n) = (true, false, 3u8);
        assert_eq!(b, a && b);
        assert_eq!(a || b, a);
        assert_ne!(a, n == 4);
        assert_eq!((a && b), b);
        assert_eq!(if a { 1 } else { 2 }, 1);
        assert_eq!(n, if b { 4 } else { 3 });
        assert!(b == (a && b));
    }
}
"""
    }
}
