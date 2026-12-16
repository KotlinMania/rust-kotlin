package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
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
    fun aWriteThroughThePartsOfASliceReachesTheArray() {
        val counter = translate("parts", "lib.rs" to "pub mod counter;", "counter.rs" to COUNTER)("common/commonMain:counter/Counter.kt")
        assertContains(counter, "val elements = this.value")
        assertContains(counter, "elements[elements.size - 4] = ")
        assertContains(counter, "elements[elements.size - 1] = ")
    }

    @Test
    fun aFunctionOfAnEnumIsNotTheVariantOfThatName() {
        val failure = translate("variant", "lib.rs" to "pub mod failure;", "failure.rs" to FAILURE)("common/commonMain:failure/Failure.kt")
        assertContains(failure, "public fun make(p: List<UByte>): Failure = Failure.partial(p)")
        assertContains(failure, "Failure.partialInner(p.size)")
    }

    @Test
    fun anImplementationBesideTheModuleOfItsTypeIsKept() {
        val plain = translate("beside", "lib.rs" to "pub mod plain;", "plain.rs" to PLAIN)("common/commonMain:plain/Plain.kt")
        assertContains(plain, "public open fun size(): Int =")
        assertContains(plain, "public fun fromSlice(padding: List<UByte>?): Plain =")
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
