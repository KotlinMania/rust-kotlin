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
 * A struct that holds an adapter over an iterator of its own type parameter. Kotlin uses `FlatMap<*, *, Item>` and
 * `Peekable<*, Item>` from `rust-lang-kotlin`, and `ExactSizeIterator` keeps its native `Usize` length without GC
 * collections.
 */
class HeldIteratorsTest {
    private val root = KmPath("build/test-scratch/held-iterators-test")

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

    private val file by lazy {
        translate(
            "iterators",
            "lib.rs" to "pub mod flat;\npub mod stripped;\npub mod limb;",
            "flat.rs" to FLAT,
            "stripped.rs" to STRIPPED,
            "limb.rs" to LIMB,
        )
    }

    @Test
    fun aStructHoldsTheIteratorThatTheAdapterGives() {
        val flat = file("common/commonMain:flat/Flat.kt")
        assertContains(flat, "public open class ArrayFlatMap<Item>(\n    public var inner: FlatMap<*, *, Item>,")
        assertContains(flat, ") : ExactSizeIterator<ArrayFlatMap<Item>, Item>,\n    Clone<ArrayFlatMap<Item>> {")
        assertContains(flat, "inner.flatMap(f)")
        assertFalse("AbstractCollection" in flat, flat)
        val stripped = file("common/commonMain:stripped/Stripped.kt")
        assertContains(stripped, "public var inner: Peekable<*, Item>,")
        assertContains(stripped, ") : ExactSizeIterator<LeadingZerosStripped<Item>, Item>,\n    Clone<LeadingZerosStripped<Item>> {")
        assertContains(stripped, "inner1.nextIfEq(0u.toUByte()) != null")
        assertFalse("ArrayDeque" in stripped, stripped)
        assertFalse("AbstractCollection" in stripped, stripped)
    }

    /** Two iterators that shared what is left would each skip the elements the other took. */
    @Test
    fun aCloneOfAHeldIteratorGoesItsOwnWay() {
        assertContains(file("common/commonMain:flat/Flat.kt"), "ArrayFlatMap(inner.clone(), remaining)")
        assertFalse("asSequence" in file("common/commonMain:flat/Flat.kt"))
        assertContains(file("common/commonMain:stripped/Stripped.kt"), "LeadingZerosStripped(inner = this.inner.clone())")
    }

    @Test
    fun anExactSizeIteratorIsNotErasedToCollection() {
        val limb = file("common/commonMain:limb/Limb.kt")
        assertContains(limb, "public fun unstrippedBeBytes(limbs: SliceRef<ULong>): ExactSizeIterator<*, UByte>")
        assertContains(limb, "limbs.toList().asReversed().iter(),")
        assertContains(limb, "public fun beBytes(limbs: SliceRef<ULong>): LeadingZerosStripped<UByte>")
        assertFalse("Collection<" in limb, limb)
    }

    /** An endless iterator beside a slice ends with the slice, and `rchunks` uses `rust-lang-kotlin`. */
    @Test
    fun aRepeatedValueFillsWhatIsLeft() {
        val limb = file("common/commonMain:limb/Limb.kt")
        assertContains(limb, "(inputLimbs.asSequence() + generateSequence { 0uL }).iterator()")
        assertContains(limb, "for (zipIdx in 0 until result.len.toInt())")
        assertContains(limb, ".rchunks(8u.toUsize()).toList()")
    }

    private companion object {
        val FLAT =
            """
            use core::iter::FlatMap;
            #[derive(Clone)]
            pub struct ArrayFlatMap<I, Item, F, const LEN: usize> { inner: FlatMap<I, [Item; LEN], F>, remaining: usize }
            impl<I, Item, F, const LEN: usize> ArrayFlatMap<I, Item, F, LEN> where I: ExactSizeIterator, F: FnMut(I::Item) -> [Item; LEN] {
                pub fn new(inner: I, f: F) -> Option<Self> {
                    let remaining = inner.len().checked_mul(LEN)?;
                    let inner = inner.flat_map(f);
                    Some(Self { inner, remaining })
                }
            }
            impl<I, Item, F, const LEN: usize> Iterator for ArrayFlatMap<I, Item, F, LEN> where I: Iterator, F: FnMut(I::Item) -> [Item; LEN] {
                type Item = Item;
                fn next(&mut self) -> Option<Self::Item> {
                    let result = self.inner.next();
                    if result.is_some() { self.remaining -= 1; }
                    result
                }
                fn size_hint(&self) -> (usize, Option<usize>) { (self.remaining, Some(self.remaining)) }
            }
            impl<I, Item, F, const LEN: usize> ExactSizeIterator for ArrayFlatMap<I, Item, F, LEN> where I: Iterator, F: FnMut(I::Item) -> [Item; LEN] {}
            """.trimIndent()

        val STRIPPED =
            """
            use core::iter::Peekable;
            pub struct LeadingZerosStripped<I> where I: Iterator { inner: Peekable<I> }
            impl<I> Clone for LeadingZerosStripped<I> where I: Iterator, Peekable<I>: Clone {
                fn clone(&self) -> Self { Self { inner: self.inner.clone() } }
            }
            impl<I> LeadingZerosStripped<I> where I: ExactSizeIterator<Item = u8> {
                pub fn new(inner: I) -> Self {
                    let mut len = inner.len();
                    let mut inner = inner.peekable();
                    while len > 1 && inner.next_if_eq(&0).is_some() { len -= 1; }
                    Self { inner }
                }
            }
            impl<I> Iterator for LeadingZerosStripped<I> where I: Iterator {
                type Item = I::Item;
                fn next(&mut self) -> Option<Self::Item> { self.inner.next() }
                fn size_hint(&self) -> (usize, Option<usize>) { self.inner.size_hint() }
            }
            impl<I> ExactSizeIterator for LeadingZerosStripped<I> where I: ExactSizeIterator {}
            """.trimIndent()

        val LIMB =
            """
            use crate::flat::ArrayFlatMap;
            use crate::stripped::LeadingZerosStripped;
            pub fn unstripped_be_bytes(limbs: &[u64]) -> impl ExactSizeIterator<Item = u8> + Clone + '_ {
                ArrayFlatMap::new(limbs.iter().rev().copied(), u64::to_be_bytes).unwrap()
            }
            pub fn be_bytes(limbs: &[u64]) -> LeadingZerosStripped<impl ExactSizeIterator<Item = u8> + Clone + '_> {
                LeadingZerosStripped::new(unstripped_be_bytes(limbs))
            }
            pub fn parse(input: &[u8], result: &mut [u64]) -> Result<(), ()> {
                let input_limbs = input.rchunks(8).map(|chunk| {
                    let mut padded = [0; 8];
                    padded[(8 - chunk.len())..].copy_from_slice(chunk);
                    u64::from_be_bytes(padded)
                });
                if input_limbs.len() > result.len() { return Err(()); }
                result.iter_mut().zip(input_limbs.chain(core::iter::repeat(0))).for_each(|(r, i)| *r = i);
                Ok(())
            }
            """.trimIndent()
    }
}
