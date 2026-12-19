package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BTreeBatchTranslationTest {
    private val namespace = "io.github.kotlinmania.btree"
    private val header =
        FileHeaderContext(
            packageName = "$namespace.map.tests",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = namespace,
            isBatchCrateOutput = true,
            portLintDirective = "none",
        )

    @Test
    fun infersKeysAndValuesFromInsertionLoopsAfterExpandingTestMacros() {
        val source =
            """
            use std::collections::BTreeMap;
            macro_rules! append_case {
                (${'$'}name:ident, ${'$'}len:expr) => {
                    #[test]
                    fn ${'$'}name() {
                        let mut a = BTreeMap::new();
                        for i in 0..8 { a.insert(i, i); }
                        let mut b = BTreeMap::new();
                        for i in 5..${'$'}len { b.insert(i, 2 * i); }
                        a.append(&mut b);
                        assert_eq!(a.len(), ${'$'}len);
                    }
                };
            }
            append_case!(test_append_9, 9);
            """.trimIndent()

        val kotlin = renderSingleKotlinFile(source, header).text
        assertContains(kotlin, "import $namespace.BTreeMap")
        assertContains(kotlin, "fun testAppend9()")
        assertContains(kotlin, "a = BTreeMap.new<Int, Int>()")
        assertContains(kotlin, "b = BTreeMap.new<Int, Int>()")
        assertContains(kotlin, "a.append(b)")
    }

    @Test
    fun usesTheTypesOfTheOuterMapInsertAfterAnInnerShadow() {
        val source =
            """
            use std::collections::BTreeMap;
            pub fn build() {
                let mut map = BTreeMap::new();
                {
                    let mut map = BTreeMap::new();
                    for key in 0..8 { map.insert(key, key); }
                }
                for key in 0u32..8 { map.insert(key, 8i64); }
            }
            """.trimIndent()

        val kotlin = renderSingleKotlinFile(source, header).text
        assertContains(kotlin, "map = BTreeMap.new<UInt, Long>()")
        assertContains(kotlin, "map1 = BTreeMap.new<Int, Int>()")
    }

    @Test
    fun sameCrateImportsUseTheIndexedSiblingAndFlattenedInlineModule() {
        val node =
            """
            pub struct NodeRef;
            pub(crate) mod marker {
                pub(crate) struct Mut { pub value: i32 }
            }
            """.trimIndent()
        val source =
            """
            use super::node::{self, marker, NodeRef};
            pub fn f(node: NodeRef, value: marker::Mut) -> node::NodeRef { node }
            """.trimIndent()
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                listOf("node.rs" to node, "fix.rs" to source),
                splitModuleRoots = true,
            )
        val fixHeader =
            header.withCrateMetadata(metadata).copy(
                packageName = "$namespace.fix",
                crateFlatFileModules = listOf("node", "fix"),
            )
        val kotlin = renderSingleKotlinFile(source, fixHeader).text
        assertContains(kotlin, "import $namespace.node.NodeRef")
        assertContains(kotlin, "import $namespace.node.Mut")
        assertFalse(kotlin.contains("import $namespace.NodeRef"), kotlin)
        assertFalse(kotlin.contains("marker.Mut"), kotlin)
    }

    @Test
    fun parentGlobResolvesLocalBTreeAndItsImportedMarkerModule() {
        val node = "pub(crate) mod marker { pub(crate) struct Mut { pub value: i32 } }"
        val map =
            """
            use super::node::marker;
            pub struct BTreeMap<K, V> { pub key: K, pub value: V }
            impl<K, V> BTreeMap<K, V> {
                pub fn new() -> BTreeMap<K, V> { panic!("fixture") }
                pub fn insert(&mut self, key: K, value: V) {}
            }
            mod tests;
            """.trimIndent()
        val source =
            """
            use super::*;
            pub fn f(marker: marker::Mut) -> BTreeMap<i32, i32> {
                let mut map = BTreeMap::new();
                for i in 0..8 { map.insert(i, i); }
                map
            }
            """.trimIndent()
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                listOf("node.rs" to node, "map.rs" to map, "map/tests.rs" to source),
                splitModuleRoots = true,
            )
        val kotlin = renderSingleKotlinFile(source, header.withCrateMetadata(metadata)).text
        assertContains(kotlin, "import $namespace.map.BTreeMap")
        assertContains(kotlin, "import $namespace.node.Mut")
        assertContains(kotlin, "map = BTreeMap.new<Int, Int>()")
        assertFalse(kotlin.contains("import $namespace.BTreeMap"), kotlin)
        assertFalse(kotlin.contains("io.github.kotlinmania.marker"), kotlin)
    }

    @Test
    fun dormantMutRefAndPtrReadWriteLowerWithoutTypeMismatchOrIoReadHijack() {
        val borrowSource =
            """
            use core::marker::PhantomData;
            use core::ptr::NonNull;
            pub struct DormantMutRef<'a, T> {
                ptr: NonNull<T>,
                _marker: PhantomData<&'a mut T>,
            }
            impl<'a, T> DormantMutRef<'a, T> {
                pub fn new(t: &'a mut T) -> (&'a mut T, Self) {
                    let ptr = NonNull::from(t);
                    let new_ref = unsafe { &mut *ptr.as_ptr() };
                    (new_ref, Self { ptr, _marker: PhantomData })
                }
            }
            """.trimIndent()
        val coreHeader =
            header.copy(
                packageName = "$namespace.borrow",
                crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                externalCrateSymbolPackages =
                    mapOf(
                        "core" to
                            mapOf(
                                "read" to listOf("io.github.kotlinmania.rustlang.core.ptr"),
                                "write" to listOf("io.github.kotlinmania.rustlang.core.ptr"),
                                "Read" to listOf("io.github.kotlinmania.rustlang.core.io.read"),
                                "NonNull" to listOf("io.github.kotlinmania.rustlang.core.ptr.nonnull"),
                            ),
                    ),
            )
        val borrowKt = renderSingleKotlinFile(borrowSource, coreHeader).text
        assertContains(borrowKt, "val newRef = rustDerefPtr<T>(ptr.asPtr())")

        val memSource =
            """
            use core::ptr;
            pub fn replace_val<T, R>(v: &mut T, change: impl FnOnce(T) -> (T, R)) -> R {
                let value = unsafe { ptr::read(v) };
                let (new_value, ret) = change(value);
                unsafe { ptr::write(v, new_value); }
                ret
            }
            """.trimIndent()
        val memKt = renderSingleKotlinFile(memSource, coreHeader.copy(packageName = "$namespace.mem")).text
        assertContains(memKt, "import io.github.kotlinmania.rustlang.core.ptr.read")
        assertContains(memKt, "import io.github.kotlinmania.rustlang.core.ptr.write")
        assertFalse(memKt.contains("io.github.kotlinmania.rustlang.core.io.read.Read"), memKt)
        assertContains(memKt, "NonNull.from(v).asPtr()")
    }

    @Test
    fun crossFileTypeAliasOwnerAndSealedMatchAndUninitializedTupleAndDefaultedTraitConstsLowerCleanly() {
        val node =
            """
            use core::marker::PhantomData;
            pub struct NodeRef<BorrowType, K, V, Type> {
                height: usize,
                _m: PhantomData<(BorrowType, K, V, Type)>,
            }
            pub enum Owned {}
            pub struct Mut<'a>(PhantomData<&'a mut ()>);
            pub enum LeafOrInternal {}
            pub type Root<K, V> = NodeRef<Owned, K, V, LeafOrInternal>;
            pub trait BorrowType {
                const TRAVERSAL_PERMIT: bool = true;
            }
            impl BorrowType for Owned {
                const TRAVERSAL_PERMIT: bool = false;
            }
            impl<'a> BorrowType for Mut<'a> {}
            impl<K, V> Root<K, V> {
                pub fn new() -> Self { panic!("fixture") }
                pub fn borrow_mut(&mut self) -> NodeRef<Mut<'_>, K, V, LeafOrInternal> { panic!("fixture") }
            }
            impl<B, K, V, T> NodeRef<B, K, V, T> {
                pub fn height(&self) -> usize { self.height }
                pub fn calc_length(&self) -> usize { 0 }
            }
            """.trimIndent()
        val split =
            """
            use super::node::Root;
            impl<K, V> Root<K, V> {
                pub fn calc_split_length(total_num: usize, root_a: &Root<K, V>, root_b: &Root<K, V>) -> (usize, usize) {
                    let (length_a, length_b);
                    if root_a.height() < root_b.height() {
                        length_a = root_a.calc_length();
                        length_b = total_num - length_a;
                    } else {
                        length_b = root_b.calc_length();
                        length_a = total_num - length_b;
                    }
                    (length_a, length_b)
                }
                pub fn make_root() -> Root<K, V> {
                    let mut r = Root::new();
                    let _m = r.borrow_mut();
                    r
                }
            }
            """.trimIndent()
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                listOf("node.rs" to node, "split.rs" to split),
                splitModuleRoots = true,
            )
        val nodeKt =
            renderSingleKotlinFile(
                node,
                header.withCrateMetadata(metadata).copy(packageName = "$namespace.node"),
            ).text
        assertContains(nodeKt, "public override val TRAVERSAL_PERMIT: Boolean = false")
        assertContains(nodeKt, "public val TRAVERSAL_PERMIT: Boolean = true")

        val splitKt =
            renderSingleKotlinFile(
                split,
                header.withCrateMetadata(metadata).copy(packageName = "$namespace.split"),
            ).text
        assertContains(splitKt, "NodeRef.Companion.calcSplitLength")
        assertContains(splitKt, "NodeRef.new")
        assertContains(splitKt, "import $namespace.node.borrowMut")
        assertContains(splitKt, "val lengthA: Usize")
        assertContains(splitKt, "val lengthB: Usize")
        assertFalse(splitKt.contains("val (lengthA, lengthB)"), splitKt)
    }

    @Test
    fun coreIteratorTraitsAndPeekableAdapterAndLocalTraitHoistingLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val iterRs =
            """
            pub trait Iterator {
                type Item;
                fn next(&mut self) -> Option<Self::Item>;
                fn advance_by(&mut self, n: usize) -> Result<(), usize> {
                    trait SpecAdvanceBy {
                        fn spec_advance_by(&mut self, n: usize) -> Result<(), usize>;
                    }
                    impl<I: Iterator> SpecAdvanceBy for I {
                        fn spec_advance_by(&mut self, n: usize) -> Result<(), usize> {
                            Ok(())
                        }
                    }
                    self.spec_advance_by(n)
                }
            }
            pub trait TrustedLen: Iterator {}
            """.trimIndent()
        val doubleEndedRs =
            """
            use super::iterator::Iterator;
            pub trait DoubleEndedIterator: Iterator {
                fn next_back(&mut self) -> Option<Self::Item>;
            }
            """.trimIndent()
        val peekableRs =
            """
            use super::iterator::Iterator;
            pub trait MyMarker {}
            pub struct Peekable<I: Iterator> {
                iter: I,
                peeked: Option<Option<I::Item>>,
            }
            impl<I: Iterator + MyMarker> MyMarker for Peekable<I> {}
            """.trimIndent()
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "iterator.rs" to iterRs,
                    "double_ended.rs" to doubleEndedRs,
                    "peekable.rs" to peekableRs,
                ),
                splitModuleRoots = true,
            )
        val baseCoreHeader =
            FileHeaderContext(
                packageName = "$coreNs.iterator",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = coreNs,
                crateNamespaces = mapOf("core" to coreNs),
                isBatchCrateOutput = true,
                portLintDirective = "none",
            ).withCrateMetadata(metadata)

        val iterKt = renderSingleKotlinFile(iterRs, baseCoreHeader).text
        assertContains(iterKt, "private interface SpecAdvanceBy")
        assertFalse(iterKt.contains("        interface SpecAdvanceBy"), iterKt)

        val doubleEndedKt = renderSingleKotlinFile(doubleEndedRs, baseCoreHeader.copy(packageName = "$coreNs.doubleended")).text
        assertContains(doubleEndedKt, "interface DoubleEndedIterator<")
        assertContains(doubleEndedKt, ": Iterator<")
        assertContains(doubleEndedKt, "import $coreNs.iterator.Iterator")

        val peekableKt = renderSingleKotlinFile(peekableRs, baseCoreHeader.copy(packageName = "$coreNs.peekable")).text
        assertContains(peekableKt, "public open class Peekable<I : Iterator<Item>, Item>")
        assertContains(peekableKt, "class PeekableMyMarkerAdapter<I, Item>")
        assertContains(peekableKt, "fun <I, Item> Peekable<I, Item>.asMyMarker()")
    }

    @Test
    fun sliceIndexOverloadsAndCrossFileUnitStructAndOptionGetOrInsertWithLowerCleanly() {
        val nodeRs =
            """
            use core::mem::MaybeUninit;
            use core::slice::SliceIndex;
            pub struct LeafNode<K> {
                pub keys: [MaybeUninit<K>; 4],
            }
            pub struct NodeRef<K> {
                leaf: LeafNode<K>,
            }
            impl<K> NodeRef<K> {
                pub fn as_leaf_mut(&mut self) -> &mut LeafNode<K> { &mut self.leaf }
                pub unsafe fn key_area_mut<I, Output: ?Sized>(&mut self, index: I) -> &mut Output
                where
                    I: SliceIndex<[MaybeUninit<K>], Output = Output>,
                {
                    unsafe { self.as_leaf_mut().keys.as_mut_slice().get_unchecked_mut(index) }
                }
            }
            """.trimIndent()
        val setValRs =
            """
            pub struct SetValZST;
            """.trimIndent()
        val callerRs =
            """
            use super::set_val::SetValZST;
            pub struct Holder {
                pub root: Option<i32>,
            }
            pub fn use_all(h: &mut Holder) -> (i32, SetValZST) {
                let r = *h.root.get_or_insert_with(|| 42);
                (r, SetValZST)
            }
            """.trimIndent()
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                listOf("node.rs" to nodeRs, "set_val.rs" to setValRs, "caller.rs" to callerRs),
                splitModuleRoots = true,
            )
        val nodeHeader =
            header.withCrateMetadata(metadata).copy(
                packageName = "$namespace.node",
                crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            )
        val nodeKt = renderSingleKotlinFile(nodeRs, nodeHeader).text
        assertContains(nodeKt, "fun keyAreaMut(index: Usize): MaybeUninit<K>")
        assertContains(nodeKt, "fun keyAreaMut(index: UsizeRange): MutableList<MaybeUninit<K>>")
        assertContains(nodeKt, "(this.asLeafMut()).get().keys[index]")
        assertContains(nodeKt, "(this.asLeafMut()).get().keys.let { val from = index.first.toIndex(); it.subList(from, if (index.isEmpty()) from else index.last.toIndex() + 1) }")
        assertFalse(nodeKt.contains("SliceIndex"), nodeKt)

        val callerKt = renderSingleKotlinFile(callerRs, nodeHeader.copy(packageName = "$namespace.caller")).text
        assertContains(callerKt, "SetValZST()")
        assertContains(callerKt, "h.root ?: (42).also { h.root = it }")
    }

    @Test
    fun peekableSubtraitFBoundWitnessOrderWritebackAndIoReadLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val optionRs =
            """
            struct Item<A> { opt: Option<A> }
            pub enum Option<T> { None, Some(T) }
            """.trimIndent()
        val iterRs =
            """
            pub trait Iterator {
                type Item;
                fn next(&mut self) -> Option<Self::Item>;
                fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                fn try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    Self: Sized,
                    F: FnMut(B, Self::Item) -> R,
                    R: Try<Output = B>,
                {
                    let mut accum = init;
                    while let Some(x) = self.next() {
                        accum = f(accum, x)?;
                    }
                    R::from_output(accum)
                }
            }
            """.trimIndent()
        val exactSizeRs =
            """
            use crate::iterator::Iterator;
            pub trait ExactSizeIterator: Iterator {
                fn len(&self) -> usize { 0 }
            }
            """.trimIndent()
        val peekableRs =
            """
            use crate::iterator::Iterator;
            pub trait SourceIter {
                type Source;
            }
            pub struct Peekable<I: Iterator> {
                iter: I,
                peeked: Option<Option<I::Item>>,
            }
            impl<I: Iterator> Iterator for Peekable<I> {
                type Item = I::Item;
                fn next(&mut self) -> Option<I::Item> { None }
                fn try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    F: FnMut(B, Self::Item) -> R,
                    R: Try<Output = B>,
                {
                    if let Some(None) = self.peeked.take() {
                        return R::from_output(init);
                    }
                    let x = f(init, self.next().unwrap())?;
                    self.iter.try_fold(x, f)
                }
            }
            impl<I: SourceIter + Iterator> SourceIter for Peekable<I> {
                type Source = I::Source;
            }
            impl<I: Iterator> Peekable<I> {
                pub fn next_back(&mut self) -> Option<I::Item> {
                    match self.peeked.as_mut() {
                        Some(v @ Some(_)) => self.iter.next().or_else(|| v.take()),
                        Some(None) => None,
                        None => self.iter.next(),
                    }
                }
            }
            """.trimIndent()
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "option.rs" to optionRs,
                    "iterator.rs" to iterRs,
                    "exactsize.rs" to exactSizeRs,
                    "peekable.rs" to peekableRs,
                ),
                splitModuleRoots = true,
            )
        val coreHeader =
            FileHeaderContext(
                packageName = "$coreNs.iterator",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = coreNs,
                crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                isBatchCrateOutput = true,
                portLintDirective = "none",
            ).withCrateMetadata(metadata)

        val iterKt = renderSingleKotlinFile(iterRs, coreHeader).text
        assertContains(iterKt, "fromOutputRFn: (B) -> R, fromResidualRFn: (Residual) -> R")

        val exactSizeKt = renderSingleKotlinFile(exactSizeRs, coreHeader.copy(packageName = "$coreNs.exactsize")).text
        assertContains(exactSizeKt, "ExactSizeIterator<T : ExactSizeIterator<T, Item>, Item> : Iterator<T, Item>")

        val peekableKt = renderSingleKotlinFile(peekableRs, coreHeader.copy(packageName = "$coreNs.peekable")).text
        assertFalse(peekableKt.contains("import $coreNs.option.Item"), peekableKt)
        assertFalse(peekableKt.contains("typealias Source<I> = I.Source"), peekableKt)
        assertFalse(peekableKt.contains("Iterator<Peekable<I, Item>, Item, Item>"), peekableKt)
        assertContains(peekableKt, "Iterator<Peekable<I, Item>, Item>")
        assertContains(peekableKt, "fromOutputRFn: (B) -> R, fromResidualRFn: (Residual) -> R")
        assertContains(peekableKt, "var v = matchVal.value")
        assertContains(peekableKt, "matchVal.value = v")

        val tcpRs =
            """
            use std::io;
            pub struct S;
            impl io::Read for S {}
            """.trimIndent()
        val tcpKt =
            renderSingleKotlinFile(
                tcpRs,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.sample.tcp",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.sample",
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to "io.github.kotlinmania.rustlang.std"),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(tcpKt, "import $allocNs.io.read.Read")
    }

    @Test
    fun specializedGenericOverloadsExtendOverrideNonZeroIntoAndPtrReadLowerCleanly() {
        val nodeRs =
            """
            use core::num::NonZero;
            pub struct Leaf;
            pub struct Internal;
            pub struct LeafOrInternal;
            pub struct NodeRef<B, K, V, Type> {
                pub height: usize,
                _m: core::marker::PhantomData<(B, K, V, Type)>,
            }
            impl<B, K, V> NodeRef<B, K, V, Leaf> {
                pub fn forget_type(self) -> NodeRef<B, K, V, LeafOrInternal> {
                    NodeRef { height: self.height, _m: core::marker::PhantomData }
                }
            }
            impl<B, K, V> NodeRef<B, K, V, Internal> {
                pub fn forget_type(self) -> NodeRef<B, K, V, LeafOrInternal> {
                    NodeRef { height: self.height, _m: core::marker::PhantomData }
                }
                pub fn from_height(h: NonZero<usize>) -> usize {
                    h.into()
                }
            }
            """.trimIndent()
        val setRs =
            """
            use core::ptr;
            pub struct MySet<T>(T);
            impl<T> Extend<T> for MySet<T> {
                fn extend<I: IntoIterator<Item = T>>(&mut self, _iter: I) {}
            }
            impl<T> MySet<T> {
                pub unsafe fn read_self(&mut self) -> MySet<T> {
                    unsafe { ptr::read(self) }
                }
            }
            """.trimIndent()
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                listOf("node.rs" to nodeRs, "set.rs" to setRs),
                splitModuleRoots = true,
            )
        val nodeHeader =
            header.withCrateMetadata(metadata).copy(
                packageName = "$namespace.node",
                crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            )
        val nodeKt = renderSingleKotlinFile(nodeRs, nodeHeader).text
        assertContains(nodeKt, "NodeRef<B, K, V, Leaf>.forgetType()")
        assertContains(nodeKt, "NodeRef<B, K, V, Internal>.forgetType()")
        assertContains(nodeKt, "@kotlin.jvm.JvmName(\"NodeRefForgetTypeOverload2\")")
        assertContains(nodeKt, "h.get()")

        val setKt = renderSingleKotlinFile(setRs, nodeHeader.copy(packageName = "$namespace.set")).text
        assertContains(setKt, "open fun <I : Iterable<T>> extend(iter: I)")
        assertContains(setKt, "extend(")
        assertContains(setKt, "read<MySet<T>>(")
    }

    @Test
    fun iteratorDefaultsTryFoldForwardingStepByRangeAssocAndBTreeWave4bFixesLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val iterRs =
            """
            pub trait Default { fn default() -> Self; }
            pub trait Iterator {
                type Item;
                fn next(&mut self) -> Option<Self::Item>;
                fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                fn try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    Self: Sized,
                    F: FnMut(B, Self::Item) -> R,
                    R: Try<Output = B>,
                {
                    let mut accum = init;
                    while let Some(x) = self.next() {
                        accum = f(accum, x)?;
                    }
                    try { accum }
                }
                fn partition<B, F>(self, f: F) -> (B, B)
                where
                    Self: Sized,
                    B: Default,
                    F: FnMut(&Self::Item) -> bool,
                {
                    let left: B = Default::default();
                    let right: B = Default::default();
                    (left, right)
                }
            }
            """.trimIndent()
        val clonedRs =
            """
            use crate::iterator::Iterator;
            pub struct Cloned<I> { it: I }
            impl<I, T> Iterator for Cloned<I>
            where
                I: Iterator<Item = T>,
            {
                type Item = T;
                fn next(&mut self) -> Option<T> { self.it.next() }
                fn try_fold<B, F, R>(&mut self, init: B, f: F) -> R
                where
                    F: FnMut(B, Self::Item) -> R,
                    R: Try<Output = B>,
                {
                    self.it.try_fold(init, f)
                }
            }
            """.trimIndent()
        val stepByRs =
            """
            use crate::iterator::Iterator;
            pub struct Range<T> { pub start: T, pub end: T }
            pub struct StepBy<I> { pub iter: I }
            impl<I: Iterator> Iterator for StepBy<I> {
                type Item = I::Item;
                fn next(&mut self) -> Option<I::Item> { None }
            }
            trait SpecStepBy: Iterator {
                fn spec_nth(&mut self, n: usize) -> Option<Self::Item>;
            }
            impl SpecStepBy for StepBy<Range<u8>> {
                fn spec_nth(&mut self, _n: usize) -> Option<Self::Item> { None }
            }
            """.trimIndent()
        val coreMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf("iterator.rs" to iterRs, "cloned.rs" to clonedRs, "step_by.rs" to stepByRs),
                splitModuleRoots = true,
            )
        val coreHeader =
            FileHeaderContext(
                packageName = "$coreNs.iterator",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = coreNs,
                crateNamespaces = mapOf("core" to coreNs),
                isBatchCrateOutput = true,
                portLintDirective = "none",
            ).withCrateMetadata(coreMeta)

        val iterKt = renderSingleKotlinFile(iterRs, coreHeader).text
        assertContains(iterKt, "val left: B = defaultBFn()")

        val clonedKt = renderSingleKotlinFile(clonedRs, coreHeader.copy(packageName = "$coreNs.cloned")).text
        assertContains(clonedKt, "fromOutputRFn: (B) -> R, fromResidualRFn: (Residual) -> R")
        assertContains(clonedKt, "this.it.tryFold(init, f, fromOutputRFn, fromResidualRFn)")

        val stepByKt = renderSingleKotlinFile(stepByRs, coreHeader.copy(packageName = "$coreNs.stepby")).text
        assertContains(stepByKt, "StepBy<Range<UByte>>.specNth(n: Usize): UByte?")
        assertFalse(stepByKt.contains("I.Item"), stepByKt)

        val btreeRs =
            """
            use core::cmp::Ord;
            pub trait IsSetVal { fn is_set_val() -> bool; }
            pub fn probe<K: Ord, V>(keys: &[K], start: usize, a: K, b: K, res: Result<Option<K>, ()>) -> (bool, K, Option<K>) {
                let is_set = <V as IsSetVal>::is_set_val();
                let m = Ord::max(a, b);
                let mut found: Option<K> = None;
                for (idx, _k) in unsafe { keys.get_unchecked(start..) }.iter().enumerate() {
                    let _ = idx;
                }
                match res {
                    Ok(Some(parent)) => { found = Some(parent); }
                    _ => {}
                }
                (is_set, m, found)
            }
            """.trimIndent()
        val btreeKt =
            renderSingleKotlinFile(
                btreeRs,
                header.copy(crateNamespaces = mapOf("core" to coreNs)),
            ).text
        assertContains(btreeKt, "isSetValVFn: () -> Boolean")
        assertContains(btreeKt, "kmCompareValues(a, b) >= 0")
        assertContains(btreeKt, "keys.subList(start.toIndex(), keys.size)")
        assertContains(btreeKt, "res.okValue()!!")
    }

    @Test
    fun wave5IsPartitionedIteratorFindCollectTupleParamsGuardOrAndFactoryTypeArgsLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val iterRs =
            """
            pub trait Iterator {
                type Item;
                fn next(&mut self) -> Option<Self::Item>;
                fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                fn all<F: FnMut(Self::Item) -> bool>(&mut self, _f: F) -> bool { true }
                fn any<F: FnMut(Self::Item) -> bool>(&mut self, _f: F) -> bool { false }
                fn find<P: FnMut(&Self::Item) -> bool>(&mut self, _predicate: P) -> Option<Self::Item> { None }
                fn is_partitioned<P>(mut self, mut predicate: P) -> bool
                where
                    Self: Sized,
                    P: FnMut(Self::Item) -> bool,
                {
                    self.all(&mut predicate) || !self.any(predicate)
                }
            }
            pub struct Rev<T> { iter: T }
            impl<I: Iterator> Rev<I> {
                pub fn find_rev<P: FnMut(&I::Item) -> bool>(&mut self, predicate: P) -> Option<I::Item> {
                    self.iter.find(predicate)
                }
            }
            """.trimIndent()
        val iterKt =
            renderSingleKotlinFile(
                iterRs,
                FileHeaderContext(
                    packageName = "$coreNs.iterator",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(iterKt, "this.all(predicate) || !this.any(predicate)")
        assertContains(iterKt, "this.iter.find(predicate)")
        assertFalse(iterKt.contains("this.iter.indexOf("), iterKt)

        val guardAndFactoryRs =
            """
            use core::ops::Bound::{self, Included, Excluded};
            pub trait Allocator {}
            pub struct NodeRef<K, V> { _m: core::marker::PhantomData<(K, V)> }
            impl<K, V> NodeRef<K, V> {
                pub fn new<A: Allocator>(_alloc: A) -> NodeRef<K, V> {
                    NodeRef { _m: core::marker::PhantomData }
                }
            }
            pub fn make_node<K, V, A: Allocator>(alloc: A) -> NodeRef<K, V> {
                let n = NodeRef::new(alloc);
                n
            }
            pub fn check_bounds<Q: Ord>(start: Bound<Q>, end: Bound<Q>) -> bool {
                match (start, end) {
                    (Included(s) | Excluded(s), Included(e) | Excluded(e)) if s > e => true,
                    _ => false,
                }
            }
            """.trimIndent()
        val gfKt =
            renderSingleKotlinFile(
                guardAndFactoryRs,
                header.copy(crateNamespaces = mapOf("core" to coreNs)),
            ).text
        assertContains(gfKt, "NodeRef.new<K, V, _>(alloc)")
        assertContains(gfKt, "kmCompareValues(")
        assertContains(gfKt, "as? Included")
    }

    @Test
    fun wave6FnTraitAssocRewriteIteratorRefTryFoldWitnessSelfFactoryAndLoopLateinitLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val adaptersRs =
            """
            pub trait Try {
                type Output;
                type Residual;
                fn from_output(output: Self::Output) -> Self;
                fn from_residual(residual: Self::Residual) -> Self;
            }
            pub trait Iterator {
                type Item;
                fn next(&mut self) -> Option<Self::Item>;
                fn try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    Self: Sized,
                    F: FnMut(B, Self::Item) -> R,
                    R: Try<Output = B>,
                {
                    let mut accum = init;
                    while let Some(x) = self.next() {
                        accum = f(accum, x)?;
                    }
                    try { accum }
                }
            }
            pub struct SkipWhile<I, P> { iter: I, predicate: P }
            impl<I: Iterator, P: FnMut(&I::Item) -> bool> SkipWhile<I, P> {
                pub fn step(&mut self) -> Option<I::Item> {
                    self.iter.next()
                }
            }
            pub struct Fuse<I> { iter: Option<I> }
            fn and_then_or_clear<T, U>(opt: &mut Option<T>, f: impl FnOnce(&mut T) -> Option<U>) -> Option<U> {
                let x = f(opt.as_mut()?);
                if x.is_none() {
                    *opt = None;
                }
                x
            }
            impl<I: Iterator> Fuse<I> {
                pub fn next_i(&mut self) -> Option<I::Item> {
                    and_then_or_clear(&mut self.iter, Iterator::next)
                }
                pub fn try_fold_i<Acc, Fold, R>(&mut self, acc: Acc, fold: Fold) -> R
                where
                    Fold: FnMut(Acc, I::Item) -> R,
                    R: Try<Output = Acc>,
                {
                    if let Some(ref mut iter) = self.iter {
                        iter.try_fold(acc, fold)
                    } else {
                        R::from_output(acc)
                    }
                }
            }
            pub fn build_peekable() {
                let mut p = VecDeque::from([1, 2]).peekable();
                let _ = p.peek();
            }
            """.trimIndent()
        val adaptersKt =
            renderSingleKotlinFile(
                adaptersRs,
                FileHeaderContext(
                    packageName = "$coreNs.adapters",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(adaptersKt, "(SkipWhile<I, (Item) -> Boolean>).step()")
        assertFalse(adaptersKt.contains("I.Item"), adaptersKt)
        assertContains(adaptersKt, "andThenOrClear(this.iter, { it.next() })")
        assertContains(adaptersKt, "iter.tryFold(acc, fold, fromOutputRFn, fromResidualRFn)")
        assertContains(adaptersKt, "p.peek()")

        val btreeWave6Rs =
            """
            use core::mem::ManuallyDrop;
            pub trait Allocator {}
            pub struct NodeRef<K, V> { _m: core::marker::PhantomData<(K, V)> }
            impl<K, V> NodeRef<K, V> {
                pub fn new_leaf<A: Allocator>(_alloc: A) -> Self {
                    NodeRef { _m: core::marker::PhantomData }
                }
            }
            pub fn make_leaf<K, V, A: Allocator + Clone>(alloc: ManuallyDrop<A>) -> NodeRef<K, V> {
                let a = (*alloc).clone();
                let leaf = NodeRef::new_leaf(a);
                let mut open_node;
                loop {
                    open_node = leaf;
                    break;
                }
                open_node
            }
            """.trimIndent()
        val btreeWave6Kt =
            renderSingleKotlinFile(
                btreeWave6Rs,
                header.copy(crateNamespaces = mapOf("core" to coreNs)),
            ).text
        assertFalse(btreeWave6Kt.contains("manuallydrop.deref"), btreeWave6Kt)
        assertContains(btreeWave6Kt, "NodeRef.newLeaf<K, V, _>(a)")
        assertContains(btreeWave6Kt, "lateinit var openNode: NodeRef<K, V>")
    }

    @Test
    fun wave7TryFoldControlFlowIntersperseClosureMutOptionInsertAsMutAndVariantStarProjectionLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val iterRs =
            """
            pub enum ControlFlow<B, C = ()> { Continue(C), Break(B) }
            impl<B, C> ControlFlow<B, C> {
                pub fn from_output(c: C) -> Self { ControlFlow::Continue(c) }
                pub fn from_residual(b: ControlFlow<B, !>) -> Self { loop {} }
                pub fn from_try<R: Try<Output = C>>(r: R) -> ControlFlow<R, C> {
                    match R::branch(r) {
                        ControlFlow::Continue(c) => ControlFlow::Continue(c),
                        ControlFlow::Break(b) => ControlFlow::Break(R::from_residual(b)),
                    }
                }
                pub fn into_try<R: Try<Output = C>>(self) -> R { loop {} }
            }
            pub trait Clone { fn clone(&self) -> Self; }
            pub trait Try {
                type Output;
                type Residual;
                fn from_output(output: Self::Output) -> Self;
                fn from_residual(residual: Self::Residual) -> Self;
                fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
            }
            pub trait Iterator {
                type Item;
                fn next(&mut self) -> Option<Self::Item>;
                fn try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    Self: Sized,
                    F: FnMut(B, Self::Item) -> R,
                    R: Try<Output = B>,
                {
                    let mut accum = init;
                    while let Some(x) = self.next() {
                        accum = f(accum, x)?;
                    }
                    try { accum }
                }
                fn fold<B, F>(self, init: B, _f: F) -> B
                where
                    Self: Sized,
                    F: FnMut(B, Self::Item) -> B,
                {
                    init
                }
            }
            pub struct TakeWhile<I, P> { iter: I, flag: bool, predicate: P }
            impl<I: Iterator, P: FnMut(&I::Item) -> bool> Iterator for TakeWhile<I, P> {
                type Item = I::Item;
                fn next(&mut self) -> Option<I::Item> { self.iter.next() }
                fn try_fold<Acc, Fold, R>(&mut self, init: Acc, fold: Fold) -> R
                where
                    Self: Sized,
                    Fold: FnMut(Acc, Self::Item) -> R,
                    R: Try<Output = Acc>,
                {
                    fn check<'a, T, Acc, R: Try<Output = Acc>>(
                        flag: &'a mut bool,
                        p: &'a mut impl FnMut(&T) -> bool,
                        mut fold: impl FnMut(Acc, T) -> R + 'a,
                    ) -> impl FnMut(Acc, T) -> ControlFlow<R, Acc> + 'a {
                        move |acc, x| {
                            if p(&x) {
                                ControlFlow::from_try(fold(acc, x))
                            } else {
                                *flag = true;
                                ControlFlow::Break(try { acc })
                            }
                        }
                    }
                    if self.flag {
                        try { init }
                    } else {
                        let flag = &mut self.flag;
                        let p = &mut self.predicate;
                        self.iter.try_fold(init, check(flag, p, fold)).into_try()
                    }
                }
            }
            pub struct IntersperseWith<I: Iterator, G> { iter: I, separator: G }
            impl<I: Iterator, G: FnMut() -> I::Item> IntersperseWith<I, G> {
                pub fn new(iter: I, separator: G) -> Self {
                    Self { iter, separator }
                }
            }
            pub fn accum_fold<I: Iterator, B, F: FnMut(B, I::Item) -> B>(mut iter: I, init: B, mut f: F) -> B {
                iter.fold(init, |mut accum, x| {
                    accum = f(accum, x);
                    accum
                })
            }
            """.trimIndent()
        val iterKt =
            renderSingleKotlinFile(
                iterRs,
                FileHeaderContext(
                    packageName = "$coreNs.adapters",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(iterKt, "branchRFn: (R) -> ControlFlow<Residual, C>")
        assertContains(iterKt, "ControlFlow.Break(fromOutputRFn(acc))")
        assertContains(iterKt, "ControlFlow.fromOutput<R, Acc>(wArg0)")
        assertContains(iterKt, "ControlFlow.fromResidual<R, Acc>(wArg0)")
        assertContains(iterKt, ".intoTry(fromOutputRFn)")
        assertFalse(iterKt.contains("this.iter.tryFold(init, check(flag, p, fold, branchRFn, fromOutputRFn, fromResidualRFn), { wArg0 -> wArg0.branch() }"), iterKt)
        assertContains(iterKt, "): IntersperseWith<I, () -> Item, Item>")
        assertContains(iterKt, "var accum = accumInit")

        val optAndMatchRs =
            """
            pub enum ForceResult<L, I> { Leaf(L), Internal(I) }
            pub struct Node { pub x: i32 }
            pub struct Map { pub root: Option<Node> }
            pub fn init_and_unwrap(map: &mut Map) -> &mut Node {
                let _ = map.root.insert(Node { x: 1 });
                map.root.as_mut().unwrap()
            }
            pub fn pair_match(a: ForceResult<i32, i32>, b: ForceResult<i32, i32>) -> i32 {
                match (a, b) {
                    (ForceResult::Internal(x), ForceResult::Internal(y)) => x + y,
                    _ => 0,
                }
            }
            """.trimIndent()
        val optKt =
            renderSingleKotlinFile(
                optAndMatchRs,
                header.copy(crateNamespaces = mapOf("core" to coreNs)),
            ).text
        assertContains(optKt, ".also { map.root = it }")
        assertContains(optKt, "map.root!!")
        assertContains(optKt, "is ForceResult.Internal")
    }

    @Test
    fun wave8MapWhileClosureControlFlowHoistedPairVariantCheckBinaryOpsOutputAndStructFieldDefaultLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val mapWhileRs =
            """
            pub enum ControlFlow<B, C = ()> { Continue(C), Break(B) }
            impl<B, C> ControlFlow<B, C> {
                pub fn from_output(c: C) -> Self { ControlFlow::Continue(c) }
                pub fn from_residual(b: ControlFlow<B, !>) -> Self { loop {} }
                pub fn from_try<R: Try<Output = C>>(r: R) -> ControlFlow<R, C> { loop {} }
                pub fn into_try<R: Try<Output = C>>(self) -> R { loop {} }
            }
            pub trait Try {
                type Output;
                type Residual;
                fn from_output(output: Self::Output) -> Self;
                fn from_residual(residual: Self::Residual) -> Self;
                fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
            }
            pub trait Iterator {
                type Item;
                fn next(&mut self) -> Option<Self::Item>;
                fn try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    Self: Sized,
                    F: FnMut(B, Self::Item) -> R,
                    R: Try<Output = B>,
                {
                    let mut accum = init;
                    while let Some(x) = self.next() {
                        accum = f(accum, x)?;
                    }
                    try { accum }
                }
            }
            pub struct MapWhile<I, P> { iter: I, predicate: P }
            impl<B, I: Iterator, P: FnMut(I::Item) -> Option<B>> Iterator for MapWhile<I, P> {
                type Item = B;
                fn next(&mut self) -> Option<B> { None }
                fn try_fold<Acc, Fold, R>(&mut self, init: Acc, mut fold: Fold) -> R
                where
                    Self: Sized,
                    Fold: FnMut(Acc, Self::Item) -> R,
                    R: Try<Output = Acc>,
                {
                    self.iter.try_fold(init, |acc, x| {
                        match (self.predicate)(x) {
                            Some(v) => ControlFlow::from_try(fold(acc, v)),
                            None => ControlFlow::Break(try { acc }),
                        }
                    }).into_try()
                }
            }
            """.trimIndent()
        val mapWhileKt =
            renderSingleKotlinFile(
                mapWhileRs,
                FileHeaderContext(
                    packageName = "$coreNs.adapters",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(mapWhileKt, "ControlFlow.fromOutput<R, Acc>(wArg0) }, { wArg0: ControlFlow<R, Nothing> -> ControlFlow.fromResidual<R, Acc>(wArg0) }).intoTry(fromOutputRFn)")
        assertFalse(mapWhileKt.contains("wArg0.branch()"), mapWhileKt)

        val setAndSplitRs =
            """
            use core::ops::Sub;
            pub struct BTreeSet<T> { pub v: T }
            impl<T> Sub<&BTreeSet<T>> for &BTreeSet<T> {
                type Output = BTreeSet<T>;
                fn sub(self, _rhs: &BTreeSet<T>) -> BTreeSet<T> { loop {} }
            }
            pub enum ForceResult<L, I> { Leaf(L), Internal(I) }
            pub struct Node<B, K> { pub b: B, pub k: K }
            impl<B, K> Node<B, K> {
                pub fn force(self) -> ForceResult<Node<B, K>, Node<B, K>> { loop {} }
            }
            pub fn unpack_pair<K>(a: Node<i32, K>, b: Node<i32, K>) -> i32 {
                match (a.force(), b.force()) {
                    (ForceResult::Internal(x), ForceResult::Internal(y)) => x.b + y.b,
                    _ => 0,
                }
            }
            """.trimIndent()
        val setKt =
            renderSingleKotlinFile(
                setAndSplitRs,
                header.copy(crateNamespaces = mapOf("core" to coreNs)),
            ).text
        assertContains(setKt, "Sub<BTreeSet<T>, BTreeSet<T>>")
        assertContains(setKt, "check(matchElem")
        assertFalse(setKt.contains("as ForceResult.Internal"), setKt)
    }

    @Test
    fun wave9BoxAllocMutPtrWriteNavigateTuplesWitnessesAndCrossFileOptionFieldsLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val multiFiles =
            listOf(
                "map.rs" to
                    """
                    use core::ops::Bound;
                    pub struct Root<K, V> { pub k: K, pub v: V }
                    pub struct BTreeMap<K, V, A> {
                        pub root: Option<Root<K, V>>,
                        pub alloc: A,
                    }
                    pub struct IntoIter<K, V, A> {
                        pub alloc: A,
                        pub count: usize,
                    }
                    impl<K, V, A: Default> Default for IntoIter<K, V, A> {
                        fn default() -> Self {
                            IntoIter { alloc: Default::default(), count: 0 }
                        }
                    }
                    pub fn bound_check(b: Bound<i32>) -> i32 {
                        match b {
                            Bound::Included(x) => x,
                            _ => 0,
                        }
                    }
                    """.trimIndent(),
                "entry.rs" to
                    """
                    use super::map::{BTreeMap, Root};
                    pub struct Dormant<T> { pub inner: T }
                    impl<T> Dormant<T> {
                        pub fn reborrow(&mut self) -> &mut T { &mut self.inner }
                    }
                    pub struct Vacant<K, V, A> { pub dormant: Dormant<BTreeMap<K, V, A>> }
                    impl<K, V, A> Vacant<K, V, A> {
                        pub fn touch(&mut self, r: Root<K, V>) {
                            let map = unsafe { self.dormant.reborrow() };
                            let _ = map.root.insert(r);
                            let _ = map.root.as_mut().unwrap();
                        }
                    }
                    """.trimIndent(),
                "node.rs" to
                    """
                    use alloc::boxed::Box;
                    pub trait Allocator {}
                    pub struct LeafNode<K, V> { pub len: u16, pub k: K, pub v: V }
                    impl<K, V> LeafNode<K, V> {
                        pub unsafe fn init(this: *mut Self) {
                            unsafe { (&raw mut (*this).len).write(0); }
                        }
                        pub fn new<A: Allocator>(alloc: A) -> Box<Self, A> {
                            let mut leaf = Box::new_uninit_in(alloc);
                            unsafe {
                                LeafNode::init(leaf.as_mut_ptr());
                                leaf.assume_init()
                            }
                        }
                    }
                    """.trimIndent(),
                "navigate.rs" to
                    """
                    pub struct Handle<B, K, V> { pub b: B, pub k: K, pub v: V }
                    pub struct ValMut;
                    pub struct LeafRange<BorrowType, K, V> { pub front: Option<Handle<BorrowType, K, V>> }
                    impl<BorrowType, K, V> LeafRange<BorrowType, K, V> {
                        pub fn perform<R>(&mut self, f: impl Fn(Handle<BorrowType, K, V>) -> R) -> Option<R> {
                            self.front.take().map(f)
                        }
                    }
                    impl<K, V> LeafRange<ValMut, K, V> {
                        pub fn next_checked(&mut self) -> Option<Handle<ValMut, K, V>> {
                            self.perform(|kv| unsafe { core::ptr::read(&kv) })
                        }
                    }
                    pub trait IsSetVal { fn is_set_val() -> bool; }
                    pub fn inner_bifurcate<V: IsSetVal>(v: V) -> Result<(i32, usize, usize, bool, i64), ()> {
                        let _ = V::is_set_val();
                        let _ = v;
                        Ok((1, 2, 3, true, 4))
                    }
                    pub fn outer_bifurcate<V: IsSetVal>(v: V) -> i32 {
                        match inner_bifurcate(v) {
                            Ok((a, b, c, mut d, e)) => {
                                d = !d;
                                let _ = (b, c, d, e);
                                a
                            }
                            Err(_) => 0,
                        }
                    }
                    """.trimIndent(),
            )
        val btreeMeta =
            buildCrateRawAbiMetadataFromSources(
                multiFiles,
                splitModuleRoots = true,
            )
        val btreeHeader =
            FileHeaderContext(
                packageName = "io.github.kotlinmania.btree",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.btree",
                crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                isBatchCrateOutput = true,
                portLintDirective = "none",
            ).withCrateMetadata(btreeMeta)
        val rendered =
            multiFiles.associate { (fileName, src) ->
                val sub = fileName.removeSuffix(".rs")
                fileName to renderSingleKotlinFile(src, btreeHeader.copy(packageName = "io.github.kotlinmania.btree.$sub")).text
            }
        val mapKt = rendered.getValue("map.rs")
        assertContains(mapKt, "import $coreNs.ops.range.Bound")
        val entryKt = rendered.getValue("entry.rs")
        assertContains(entryKt, ".also { (map).get().root = it }")
        assertContains(entryKt, "(map).get().root!!")
        val nodeKt = rendered.getValue("node.rs")
        assertContains(nodeKt, "0u.toUShort()")
        assertContains(nodeKt, "Box<LeafNode<K, V>, A>")
        assertContains(nodeKt, "Box.newUninitIn<LeafNode<K, V>, A>(alloc)")
        assertContains(nodeKt, "Box.asMutPtr(leaf)")
        assertContains(nodeKt, "import $allocNs.boxed.assumeInit")
        val navKt = rendered.getValue("navigate.rs")
        assertContains(navKt, "Handle<ValMut, K, V>")
        assertContains(navKt, "isSetValVFn: () -> Boolean")
        assertContains(navKt, "okVal[0] as Int")
        assertContains(navKt, "okVal[4] as Long")
    }

    @Test
    fun wave10CoreIterBranchCopyByRefSizedAndBTreeNodeLenMutNavigateLoopLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val markerRs =
            """
            pub trait Clone { fn clone(&self) -> Self; }
            pub trait Copy: Clone {}
            """.trimIndent()
        val copiedRs =
            """
            use super::marker::Copy;
            pub fn copy_fold<T: Copy, Acc>(mut f: impl FnMut(Acc, T) -> Acc) -> impl FnMut(Acc, T) -> Acc {
                move |acc, elt| f(acc, elt)
            }
            """.trimIndent()
        val byRefRs =
            """
            pub trait Iterator {
                type Item;
                fn next(&mut self) -> Option<Self::Item>;
            }
            pub struct ByRefSized<'a, I>(pub &'a mut I);
            impl<I: Iterator> Iterator for ByRefSized<'_, I> {
                type Item = I::Item;
                fn next(&mut self) -> Option<Self::Item> {
                    I::next(self.0)
                }
            }
            """.trimIndent()
        val coreMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf("marker.rs" to markerRs, "copied.rs" to copiedRs, "by_ref_sized.rs" to byRefRs),
                splitModuleRoots = true,
            )
        val coreHeader =
            FileHeaderContext(
                packageName = "$coreNs.copied",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = coreNs,
                crateNamespaces = mapOf("core" to coreNs),
                isBatchCrateOutput = true,
                portLintDirective = "none",
            ).withCrateMetadata(coreMeta)
        val copiedKt = renderSingleKotlinFile(copiedRs, coreHeader).text
        assertFalse(copiedKt.contains("T : Copy"), "Copy marker bound must be erased so Kotlin primitives work:\n$copiedKt")
        assertFalse(copiedKt.contains("Copy<"), copiedKt)

        val byRefKt = renderSingleKotlinFile(byRefRs, coreHeader.copy(packageName = "$coreNs.byrefsized")).text
        assertContains(byRefKt, "this.value.next()")
        assertFalse(byRefKt.contains("nextIFn"), byRefKt)

        val btreeNodeRs =
            """
            use alloc::boxed::Box;
            pub trait Allocator {}
            pub struct Mut;
            pub struct Leaf;
            pub struct Edge;
            pub struct LeafNode<K, V> { pub len: u16, pub k: K, pub v: V }
            impl<K, V> LeafNode<K, V> {
                pub unsafe fn init(this: *mut Self) {
                    unsafe { (&raw mut (*this).len).write(0); }
                }
                pub fn new<A: Allocator>(alloc: A) -> Box<Self, A> {
                    let mut leaf = Box::new_uninit_in(alloc);
                    unsafe {
                        LeafNode::init(leaf.as_mut_ptr());
                        leaf.assume_init()
                    }
                }
            }
            pub struct NodeRef<B, K, V, T> { pub leaf: LeafNode<K, V>, _m: core::marker::PhantomData<(B, T)> }
            impl<K, V, T> NodeRef<Mut, K, V, T> {
                pub fn len_mut(&mut self) -> &mut u16 { &mut self.leaf.len }
            }
            pub struct Handle<Node, Type> { pub node: Node, pub idx: usize, _m: core::marker::PhantomData<Type> }
            impl<K, V> Handle<NodeRef<Mut, K, V, Leaf>, Edge> {
                pub fn set_len(&mut self, n: u16) -> usize {
                    *self.node.len_mut() = n;
                    usize::from(n)
                }
            }
            pub fn diverging_ok_loop(r: Result<i32, i32>) -> i32 {
                match r {
                    Ok(v) => {
                        loop {
                            return v;
                        }
                    }
                    Err(e) => e,
                }
            }
            """.trimIndent()
        val nodeKt =
            renderSingleKotlinFile(
                btreeNodeRs,
                header.copy(crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs)),
            ).text
        assertContains(nodeKt, "LeafNode.init<K, V>(Box.asMutPtr(leaf))")
        assertContains(nodeKt, "(this.node.lenMut()).set(n)")
        assertContains(nodeKt, "return n.toUsize()")
        assertContains(nodeKt, "error(\"unreachable\")")
    }

    @Test
    fun wave11ClonedByRefSizedTryFoldBlanketIsSetValReplaceClosureAndRangeFullLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val cloneAndByRefRs =
            """
            pub enum ControlFlow<B, C = ()> { Continue(C), Break(B) }
            pub struct NeverShortCircuit<T>(pub T);
            impl<T> NeverShortCircuit<T> {
                pub fn wrap_mut_2<A, B>(mut f: impl FnMut(A, B) -> T) -> impl FnMut(A, B) -> Self {
                    move |a, b| NeverShortCircuit(f(a, b))
                }
                pub fn from_output(x: T) -> Self { NeverShortCircuit(x) }
                pub fn from_residual(_x: NeverShortCircuit<!>) -> Self { loop {} }
            }
            pub trait Clone { fn clone(&self) -> Self; }
            pub trait Try {
                type Output;
                type Residual;
                fn from_output(output: Self::Output) -> Self;
                fn from_residual(residual: Self::Residual) -> Self;
                fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
            }
            pub trait Iterator {
                type Item;
                fn next(&mut self) -> Option<Self::Item>;
                fn try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    Self: Sized,
                    F: FnMut(B, Self::Item) -> R,
                    R: Try<Output = B>,
                {
                    let mut accum = init;
                    while let Some(x) = self.next() {
                        accum = f(accum, x)?;
                    }
                    try { accum }
                }
            }
            pub struct Cloned<I> { pub it: I }
            impl<'a, I, T: 'a> Cloned<I> where I: Iterator<Item = &'a T>, T: Clone {
                pub fn clone_map(&mut self) -> Option<T> {
                    self.it.next().map(T::clone)
                }
            }
            pub struct ByRefSized<'a, I>(pub &'a mut I);
            impl<I: Iterator> Iterator for ByRefSized<'_, I> {
                type Item = I::Item;
                fn next(&mut self) -> Option<Self::Item> { I::next(self.0) }
                fn try_fold<B, F, R>(&mut self, init: B, f: F) -> R
                where
                    Self: Sized,
                    F: FnMut(B, Self::Item) -> R,
                    R: Try<Output = B>,
                {
                    I::try_fold(self.0, init, f)
                }
                fn fold<B, F>(self, init: B, f: F) -> B
                where
                    Self: Sized,
                    F: FnMut(B, Self::Item) -> B,
                {
                    I::try_fold(self.0, init, NeverShortCircuit::wrap_mut_2(f)).0
                }
            }
            """.trimIndent()
        val iterKt =
            renderSingleKotlinFile(
                cloneAndByRefRs,
                FileHeaderContext(
                    packageName = "$coreNs.adapters",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(iterKt, "?.let({ it.clone() })")
        assertContains(iterKt, "this.value.tryFold(init, f, fromOutputRFn, fromResidualRFn)")
        assertContains(iterKt, "NeverShortCircuit.fromResidual<B>(wArg0) }).value")

        val btreeWave11Files =
            listOf(
                "set_val.rs" to
                    """
                    pub trait IsSetVal { fn is_set_val() -> bool; }
                    impl<V> IsSetVal for V {
                        default fn is_set_val() -> bool { false }
                    }
                    """.trimIndent(),
                "mem.rs" to
                    """
                    pub fn replace<T, R>(v: &mut T, change: impl FnOnce(T) -> (T, R)) -> R {
                        let (nv, r) = change(unsafe { core::ptr::read(v) });
                        let _ = nv;
                        r
                    }
                    """.trimIndent(),
                "nav.rs" to
                    """
                    use super::set_val::IsSetVal;
                    use super::mem::replace;
                    use core::ops::RangeBounds;
                    pub struct Edge { pub x: i32 }
                    impl Edge {
                        pub fn next_opt(self) -> Option<(Self, i32)> { Some((self, 1)) }
                        pub fn step(&mut self) -> i32 {
                            replace(self, |e| e.next_opt().unwrap())
                        }
                        pub fn check_set<V>(&self) -> bool { V::is_set_val() }
                        pub fn extract<R: RangeBounds<i32>>(&self, _r: R) {}
                        pub fn retain_all(&self) { self.extract(..); }
                    }
                    """.trimIndent(),
            )
        val meta = buildCrateRawAbiMetadataFromSources(btreeWave11Files, splitModuleRoots = true)
        val navKt =
            renderSingleKotlinFile(
                btreeWave11Files.last().second,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.nav",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(meta),
            ).text
        assertContains(navKt, "e.nextOpt()!!")
        assertContains(navKt, "isSetValVFn: () -> Boolean = { false }")
        assertContains(navKt, "this.extract(object : RangeBounds<Int> { override fun startBound(): Bound<Int> = Bound.Unbounded(); override fun endBound(): Bound<Int> = Bound.Unbounded() })")
    }

    @Test
    fun wave12IntoIteratorChainClosureMemTakeDropSkipLenBoundAndOverloadedHandleReadLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/drop.rs" to "pub trait Drop { fn drop(&mut self); }",
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn size_hint(&self) -> (usize, Option<usize>) { (0, None) }
                    }
                    """.trimIndent(),
                "iter/traits/exact_size.rs" to
                    """
                    use super::iterator::Iterator;
                    pub trait ExactSizeIterator: Iterator {
                        fn len(&self) -> usize {
                            let (lower, _upper) = self.size_hint();
                            lower
                        }
                    }
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use super::iterator::Iterator;
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    """.trimIndent(),
                "iter/adapters/chain.rs" to
                    """
                    use crate::iter::traits::collect::IntoIterator;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Chain<A, B> { a: Option<A>, b: Option<B> }
                    impl<A, B> Chain<A, B> {
                        pub fn new(a: A, b: B) -> Self { Self { a: Some(a), b: Some(b) } }
                    }
                    pub fn chain<A, B>(a: A, b: B) -> Chain<A::IntoIter, B::IntoIter>
                    where
                        A: IntoIterator,
                        B: IntoIterator<Item = A::Item>,
                    {
                        Chain::new(a.into_iter(), b.into_iter())
                    }
                    impl<A, B> Iterator for Chain<A, B>
                    where
                        A: Iterator,
                        B: Iterator<Item = A::Item>,
                    {
                        type Item = A::Item;
                        fn next(&mut self) -> Option<A::Item> {
                            self.a.as_mut().and_then(Iterator::next).or_else(|| self.b.as_mut()?.next())
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/skip.rs" to
                    """
                    use crate::iter::traits::exact_size::ExactSizeIterator;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Skip<I> { iter: I, n: usize }
                    impl<I: Iterator> Iterator for Skip<I> {
                        type Item = I::Item;
                        fn next(&mut self) -> Option<I::Item> {
                            let _s = core::mem::take(&mut self.n);
                            let v = self.iter.next();
                            if let Some(x) = v { drop(x); }
                            None
                        }
                    }
                    impl<I: ExactSizeIterator> ExactSizeIterator for Skip<I> {}
                    impl<I: ExactSizeIterator> Skip<I> {
                        pub fn remaining(&self) -> usize { self.len() }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        val chainKt =
            renderSingleKotlinFile(
                coreFiles[4].second,
                FileHeaderContext(
                    packageName = "$coreNs.iter.adapters.chain",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text
        assertContains(chainKt, "Chain.new(a.intoIter(), b.intoIter())")
        assertContains(chainKt, "run closure@{")
        assertFalse(chainKt.contains("}())"))

        val skipKt =
            renderSingleKotlinFile(
                coreFiles[5].second,
                FileHeaderContext(
                    packageName = "$coreNs.iter.adapters.skip",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text
        assertContains(skipKt, "(this.n).also { this.n = Usize.ZERO }")
        assertContains(skipKt, "drop(x)")
        assertFalse(skipKt.contains("Drop(x)"))
        assertContains(skipKt, "Skip<I>.len(): Usize")

        val btreeFiles =
            listOf(
                "range.rs" to "pub enum Bound<T> { Included(T), Excluded(T), Unbounded }",
                "map.rs" to
                    """
                    use core::ops::Bound;
                    pub fn make_inc(x: i32) -> Bound<i32> { Bound::Included(x) }
                    """.trimIndent(),
            )
        val btreeMeta = buildCrateRawAbiMetadataFromSources(btreeFiles, splitModuleRoots = true)
        val mapKt =
            renderSingleKotlinFile(
                btreeFiles[1].second,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.map",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(btreeMeta),
            ).text
        assertContains(mapKt, "import $coreNs.ops.range.Bound")
        assertFalse(mapKt.contains("import io.github.kotlinmania.btree.range.Bound"))
    }

    @Test
    fun wave13PeekableOptionTakeChainDefaultSkipMayHaveSideEffectNodeLenMutAndMergeIterInnerLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "option.rs" to
                    """
                    pub enum Option<T> { None, Some(T) }
                    impl<T> Option<T> {
                        pub fn take(&mut self) -> Option<T> { Option::None }
                    }
                    """.trimIndent(),
                "default.rs" to "pub trait Default { fn default() -> Self; }",
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                    }
                    pub trait TrustedRandomAccessNoCoerce {
                        const MAY_HAVE_SIDE_EFFECT: bool;
                    }
                    """.trimIndent(),
                "iter/adapters/peekable.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Peekable<I: Iterator> {
                        iter: I,
                        peeked: Option<Option<I::Item>>,
                    }
                    impl<I: Iterator> Peekable<I> {
                        pub fn take_peek(&mut self) -> Option<I::Item> {
                            match self.peeked.take() {
                                Some(Some(v)) => Some(v),
                                Some(None) => None,
                                None => self.iter.next(),
                            }
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/chain.rs" to
                    """
                    use crate::default::Default;
                    pub struct Chain<A, B> { a: Option<A>, b: Option<B> }
                    impl<A, B> Chain<A, B> {
                        pub fn new(a: A, b: B) -> Self { Self { a: Some(a), b: Some(b) } }
                    }
                    impl<A: Default, B: Default> Default for Chain<A, B> {
                        fn default() -> Self {
                            Chain::new(Default::default(), Default::default())
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/skip.rs" to
                    """
                    use crate::iter::traits::iterator::{Iterator, TrustedRandomAccessNoCoerce};
                    pub struct Skip<I> { iter: I, n: usize }
                    impl<I: TrustedRandomAccessNoCoerce> TrustedRandomAccessNoCoerce for Skip<I> {
                        const MAY_HAVE_SIDE_EFFECT: bool = I::MAY_HAVE_SIDE_EFFECT;
                    }
                    impl<I: Iterator> Skip<I> {
                        pub fn check_side_effect(&self) -> bool where Self: TrustedRandomAccessNoCoerce {
                            Self::MAY_HAVE_SIDE_EFFECT
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        val peekKt =
            renderSingleKotlinFile(
                coreFiles[3].second,
                FileHeaderContext(
                    packageName = "$coreNs.iter.adapters.peekable",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text
        assertContains(peekKt, "matchVal is Option.Some && matchVal.value != null")
        assertFalse(peekKt.contains("as Option.Some<*>"))

        val chainKt =
            renderSingleKotlinFile(
                coreFiles[4].second,
                FileHeaderContext(
                    packageName = "$coreNs.iter.adapters.chain",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text
        assertContains(chainKt, "Chain.new(defaultAFn(), defaultBFn())")

        val skipKt =
            renderSingleKotlinFile(
                coreFiles[5].second,
                FileHeaderContext(
                    packageName = "$coreNs.iter.adapters.skip",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text
        assertContains(skipKt, "mayHaveSideEffectSkipVal: Boolean")
        assertFalse(skipKt.contains("Skip.MAY_HAVE_SIDE_EFFECT"))

        val btreeFiles =
            listOf(
                "merge_iter.rs" to
                    """
                    pub struct MergeIterInner<I: core::iter::Iterator> {
                        a: I,
                        b: I,
                        peeked: Option<I::Item>,
                    }
                    """.trimIndent(),
                "set.rs" to
                    """
                    use super::merge_iter::MergeIterInner;
                    pub struct Iter<T>(core::marker::PhantomData<T>);
                    impl<T> core::iter::Iterator for Iter<T> {
                        type Item = T;
                        fn next(&mut self) -> Option<T> { None }
                    }
                    pub struct Union<T>(MergeIterInner<Iter<T>>);
                    """.trimIndent(),
            )
        val btreeMeta = buildCrateRawAbiMetadataFromSources(btreeFiles, splitModuleRoots = true)
        val setKt =
            renderSingleKotlinFile(
                btreeFiles[1].second,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.set",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(btreeMeta),
            ).text
        assertContains(setKt, "MergeIterInner<Iter<T>, T>")
    }

    @Test
    fun wave14NonZeroUsizeInnerPreservedExtendRenameNoOverrideHashWriteLengthPrefixAndPartialOrdLeLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "num/nonzero.rs" to
                    """
                    pub trait ZeroablePrimitive { type NonZeroInner; }
                    pub struct NonZero<T: ZeroablePrimitive>(T::NonZeroInner);
                    """.trimIndent(),
                "iter/adapters/skip.rs" to
                    """
                    use crate::num::nonzero::NonZero;
                    pub fn advance(n: usize) -> Result<(), NonZero<usize>> {
                        let _ = n;
                        Ok(())
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        val skipKt =
            renderSingleKotlinFile(
                coreFiles[1].second,
                FileHeaderContext(
                    packageName = "$coreNs.iter.adapters.skip",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text
        assertContains(skipKt, "NonZero<Usize, NonZeroUsizeInner>")
        assertFalse(skipKt.contains("NonZero<Int, NonZeroInner>"))

        val mapSrc =
            """
            use core::hash::{Hash, Hasher};
            pub struct MiniMap<K, V> { len: usize, _k: core::marker::PhantomData<(K, V)> }
            impl<K, V> Extend<(K, V)> for MiniMap<K, V> {
                fn extend<T: IntoIterator<Item = (K, V)>>(&mut self, _iter: T) {}
            }
            impl<'a, K: Copy, V: Copy> Extend<(&'a K, &'a V)> for MiniMap<K, V> {
                fn extend<T: IntoIterator<Item = (&'a K, &'a V)>>(&mut self, _iter: T) {}
            }
            impl<K: Hash, V: Hash> Hash for MiniMap<K, V> {
                fn hash<H: Hasher>(&self, state: &mut H) {
                    state.write_length_prefix(self.len);
                }
            }
            pub fn cmp_bounds<K: PartialOrd>(k: &K, end: &K) -> bool {
                (*k).le(end) && (*k).lt(end)
            }
            """.trimIndent()
        val mapKt =
            renderSingleKotlinFile(
                mapSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.map",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertFalse(mapKt.contains("override fun <T : Iterable<Pair<K, V>>> extendKV"))
        assertFalse(mapKt.contains("writeLengthPrefix"))
        assertContains(mapKt, "kmCompareValues(k, end) <= 0")
        assertContains(mapKt, "kmCompareValues(k, end) < 0")
    }

    @Test
    fun wave15TryForEachControlFlowPredicateCastDuplicateLocalCheckFnAndNominalIterImportSkipLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/try_trait.rs" to
                    """
                    pub enum ControlFlow<B, C = ()> { Continue(C), Break(B) }
                    impl<B, C> ControlFlow<B, C> {
                        pub fn from_output(c: C) -> Self { Self::Continue(c) }
                        pub fn from_residual(b: B) -> Self { Self::Break(b) }
                    }
                    pub trait Try {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn from_residual(residual: Self::Residual) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    use crate::ops::try_trait::{ControlFlow, Try};
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn try_for_each<F, R>(&mut self, mut f: F) -> R
                        where
                            Self: Sized,
                            F: FnMut(Self::Item) -> R,
                            R: Try<Output = ()>,
                        {
                            while let Some(x) = self.next() {
                                f(x)?;
                            }
                            try { () }
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/filter.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::try_trait::ControlFlow;
                    pub struct Filter<I, P> { iter: I, predicate: P }
                    impl<I: Iterator, P: FnMut(&I::Item) -> bool> Filter<I, P> {
                        pub fn count_matching(&mut self) -> usize {
                            let mut n = 0usize;
                            let _ = self.iter.try_for_each(|el| {
                                n += (self.predicate)(&el) as usize;
                                if n < 4 { ControlFlow::Continue(()) } else { ControlFlow::Break(()) }
                            });
                            n
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        val filterKt =
            renderSingleKotlinFile(
                coreFiles[2].second,
                FileHeaderContext(
                    packageName = "$coreNs.iter.adapters.filter",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text
        assertContains(filterKt, "if ((this.predicate)(el)) 1u else 0u")
        assertContains(filterKt, "ControlFlow.fromOutput<Unit, Unit>(wArg0)")
        assertFalse(filterKt.contains("import $coreNs.iter.traits.iterator.tryForEach"))
    }

    @Test
    fun wave16OnceOnceWithRepeatNDoubleEndedTakeCheckAndMatchUpperBoundLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "option.rs" to "pub enum Option<T> { None, Some(T) }",
                "num/nonzero.rs" to
                    """
                    pub struct NonZero<T>(T);
                    impl<T> NonZero<T> {
                        pub fn new(n: T) -> Option<Self> { Some(Self(n)) }
                        pub fn get(self) -> T { self.0 }
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                        fn try_for_each<F, R>(&mut self, mut f: F) -> R where F: FnMut(Self::Item) -> R;
                    }
                    """.trimIndent(),
                "iter/range.rs" to
                    """
                    pub struct RangeStep;
                    impl RangeStep {
                        pub fn try_for_each(&mut self) {}
                    }
                    """.trimIndent(),
                "iter/traits/double_ended.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait DoubleEndedIterator: Iterator {
                        fn next_back(&mut self) -> Option<Self::Item>;
                        fn advance_back_by(&mut self, n: usize) -> usize {
                            trait SpecAdvanceBackBy {
                                fn spec_advance_back_by(&mut self, n: usize) -> usize;
                            }
                            impl<I: DoubleEndedIterator> SpecAdvanceBackBy for I {
                                fn spec_advance_back_by(&mut self, n: usize) -> usize {
                                    for i in 0..n {
                                        if self.next_back().is_none() { return n - i; }
                                    }
                                    0
                                }
                            }
                            self.spec_advance_back_by(n)
                        }
                    }
                    """.trimIndent(),
                "iter/sources/once.rs" to
                    """
                    pub struct Once<T> {
                        inner: crate::option::IntoIter<T>,
                    }
                    pub fn once<T>(value: T) -> Once<T> {
                        Once { inner: Some(value).into_iter() }
                    }
                    """.trimIndent(),
                "iter/sources/once_with.rs" to
                    """
                    pub struct OnceWith<F> { make: Option<F> }
                    impl<A, F: FnOnce() -> A> OnceWith<F> {
                        pub fn size_hint(&self) -> (usize, Option<usize>) { self.make.iter().size_hint() }
                        pub fn len(&self) -> usize { self.make.iter().len() }
                    }
                    """.trimIndent(),
                "iter/sources/repeat_n.rs" to
                    """
                    use crate::num::nonzero::NonZero;
                    pub struct RepeatNInner<T> { count: NonZero<usize>, element: T }
                    impl<T> RepeatNInner<T> {
                        pub fn new(element: T, count: usize) -> Option<Self> {
                            let count = NonZero::<usize>::new(count)?;
                            Some(Self { element, count })
                        }
                        pub fn dec(&self) -> Option<NonZero<usize>> {
                            let count = self.count.get();
                            NonZero::<usize>::new(count - 1)
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/filter.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Filter<I> { iter: I }
                    impl<I: Iterator> Filter<I> {
                        pub fn drive(&mut self) { self.iter.try_for_each(|_| ()); }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val onceKt = renderCore(5, "iter.sources.once")
        assertContains(onceKt, "public var inner: ArrayDeque<T>")
        assertFalse(onceKt.contains("import $coreNs.option.IntoIter"))

        val onceWithKt = renderCore(6, "iter.sources.oncewith")
        assertContains(onceWithKt, "ArrayDeque(listOfNotNull(this.make)).size")

        val repeatNKt = renderCore(7, "iter.sources.repeatn")
        assertContains(repeatNKt, "NonZero.new<NonZeroUsizeInner, Usize>(count)")
        assertContains(repeatNKt, "NonZero.new<NonZeroUsizeInner, Usize>(count - 1u)")
        assertFalse(repeatNKt.contains("NonZeroI32Inner"))

        val doubleEndedKt = renderCore(4, "iter.traits.doubleended")
        assertContains(doubleEndedKt, "@Suppress(\"UNCHECKED_CAST\")")
        assertContains(doubleEndedKt, "(this as T).specAdvanceBackBy(n)")

        val filterKt = renderCore(8, "iter.adapters.filter")
        assertFalse(filterKt.contains("import $coreNs.iter.range.tryForEach"))

        // Expr.Match non-diverging arm inference imports cross-module NodeRef.upperBound cleanly.
        val btreeFiles =
            listOf(
                "node.rs" to
                    """
                    pub struct NodeRef<T>(T);
                    impl<T> NodeRef<T> { pub fn reborrow(&self) -> NodeRef<T> { NodeRef(self.0) } }
                    """.trimIndent(),
                "navigate.rs" to
                    """
                    use crate::node::NodeRef;
                    impl<T> NodeRef<T> {
                        pub fn upper_bound(&self, bound: usize) -> usize { bound }
                    }
                    """.trimIndent(),
                "map.rs" to
                    """
                    use crate::node::NodeRef;
                    pub struct BTreeMap<T> { root: Option<NodeRef<T>> }
                    impl<T> BTreeMap<T> {
                        pub fn upper_bound(&self, bound: usize) -> usize {
                            let root_node = match self.root {
                                None => return 0,
                                Some(root) => root.reborrow(),
                            };
                            root_node.upper_bound(bound)
                        }
                    }
                    """.trimIndent(),
            )
        val btreeMeta = buildCrateRawAbiMetadataFromSources(btreeFiles, splitModuleRoots = true)
        val mapKt =
            renderSingleKotlinFile(
                btreeFiles[2].second,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.map",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(btreeMeta),
            ).text
        assertContains(mapKt, "import io.github.kotlinmania.btree.navigate.upperBound")
    }

    @Test
    fun wave17RepeatNResultErrArgsTakeOptionTryWitnessNominalTraitImportAndBTreeIteratorsLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/try_trait.rs" to
                    """
                    pub enum ControlFlow<B, C> { Continue(C), Break(B) }
                    pub trait Try {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn from_residual(residual: Self::Residual) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    """.trimIndent(),
                "num/nonzero.rs" to
                    """
                    pub struct NonZero<T>(T);
                    impl<T> NonZero<T> {
                        pub fn new(n: T) -> Option<Self> { Some(Self(n)) }
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    use crate::ops::try_trait::Try;
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                        where
                            F: FnMut(B, Self::Item) -> R,
                            R: Try<Output = B>,
                        {
                            let mut accum = init;
                            while let Some(x) = self.next() {
                                accum = f(accum, x)?;
                            }
                            try { accum }
                        }
                        fn find_map<B, F>(&mut self, f: F) -> Option<B>
                        where
                            F: FnMut(Self::Item) -> Option<B>;
                    }
                    """.trimIndent(),
                "iter/range.rs" to
                    """
                    pub struct RangeStep;
                    impl RangeStep {
                        pub fn find_map(&mut self) {}
                    }
                    """.trimIndent(),
                "iter/sources/repeat_n.rs" to
                    """
                    use crate::num::nonzero::NonZero;
                    pub fn advance_empty(skip: usize) -> Result<(), NonZero<usize>> {
                        NonZero::new(skip).map(Err).unwrap_or(Ok(()))
                    }
                    """.trimIndent(),
                "iter/adapters/take.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Take<I> { iter: I, n: usize }
                    impl<I: Iterator> Take<I> {
                        pub fn spec_for_each<F: FnMut(I::Item)>(mut self, f: F) {
                            fn check<Item>(mut action: impl FnMut(Item)) -> impl FnMut(usize, Item) -> Option<usize> {
                                move |more, x| {
                                    action(x);
                                    more.checked_sub(1)
                                }
                            }
                            self.iter.try_fold(self.n, check(f));
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/filter_map.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct FilterMap<I, F> { iter: I, f: F }
                    impl<B, I: Iterator, F: FnMut(I::Item) -> Option<B>> FilterMap<I, F> {
                        pub fn next_item(&mut self) -> Option<B> { self.iter.find_map(&mut self.f) }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val repeatNKt = renderCore(4, "iter.sources.repeatn")
        assertContains(repeatNKt, "Result.Err<Unit, NonZero<Usize, NonZeroUsizeInner>>(it)")

        val takeKt = renderCore(5, "iter.adapters.take")
        assertContains(takeKt, "Option.fromOutput(wArg0)")
        assertContains(takeKt, "Option.fromResidual<Usize>(wArg0)")
        assertFalse(takeKt.contains("Int.fromOutput"))

        val filterMapKt = renderCore(6, "iter.adapters.filtermap")
        assertFalse(filterMapKt.contains("import $coreNs.iter.range.findMap"))

        val btreeKt =
            renderSingleKotlinFile(
                """
                pub fn collect_and_map<K, V, I: IntoIterator<Item = (K, V)>>(iter: I) -> Vec<(K, V)> {
                    let mapped = iter.into_iter().map(|(k, v)| (k, v));
                    let _ = mapped;
                    iter.into_iter().collect()
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.map",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(btreeKt, "iter.map(")
        assertFalse(btreeKt.contains("iter.iterator().map("))
        assertFalse(btreeKt.contains("iter.iterator().collect("))
    }

    @Test
    fun wave18FuseImplZipImplUfcsDispatchTakeRepeatItemStepBySetupWitnessAndSortByLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                    }
                    """.trimIndent(),
                "iter/traits/double_ended.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait DoubleEndedIterator: Iterator {
                        fn next_back(&mut self) -> Option<Self::Item>;
                    }
                    """.trimIndent(),
                "iter/sources/repeat.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Repeat<A> { element: A }
                    impl<A> Iterator for Repeat<A> {
                        type Item = A;
                        fn next(&mut self) -> Option<A> { None }
                    }
                    """.trimIndent(),
                "iter/adapters/take.rs" to
                    """
                    use crate::iter::sources::repeat::Repeat;
                    use crate::iter::traits::double_ended::DoubleEndedIterator;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Take<I> { iter: I, n: usize }
                    impl<I: Iterator> Iterator for Take<I> {
                        type Item = I::Item;
                        fn next(&mut self) -> Option<I::Item> { self.iter.next() }
                    }
                    impl<T> DoubleEndedIterator for Take<Repeat<T>> {
                        fn next_back(&mut self) -> Option<Self::Item> { self.next() }
                    }
                    """.trimIndent(),
                "iter/adapters/fuse.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Fuse<I> { iter: Option<I> }
                    impl<I: Iterator> Iterator for Fuse<I> {
                        type Item = I::Item;
                        fn next(&mut self) -> Option<I::Item> { FuseImpl::next(self) }
                    }
                    trait FuseImpl<I: Iterator> {
                        fn next(&mut self) -> Option<I::Item>;
                    }
                    impl<I: Iterator> FuseImpl<I> for Fuse<I> {
                        fn next(&mut self) -> Option<I::Item> { self.iter.as_mut()?.next() }
                    }
                    """.trimIndent(),
                "iter/adapters/step_by.rs" to
                    """
                    pub struct StepBy<I> { iter: I }
                    pub trait SpecRangeSetup<T> {
                        fn setup(inner: T, step: usize) -> T;
                    }
                    impl<I> StepBy<I> {
                        pub fn new(iter: I, step: usize) -> StepBy<I> {
                            let iter = <I as SpecRangeSetup<I>>::setup(iter, step);
                            StepBy { iter }
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val takeKt = renderCore(3, "iter.adapters.take")
        assertContains(takeKt, "Take<Repeat<T>>.nextBack(): T?")

        val fuseKt = renderCore(4, "iter.adapters.fuse")
        assertContains(fuseKt, "this.nextI()")
        assertFalse(fuseKt.contains("Fuse<I>.next(): Item? where I : Iterator<I, Item> = this.next()"))

        val stepByKt = renderCore(5, "iter.adapters.stepby")
        assertContains(stepByKt, "setupIFn: (I, Usize) -> I")

        val sortKt =
            renderSingleKotlinFile(
                """
                pub fn from_iter_sort<K, V, T: IntoIterator<Item = (K, V)>>(iter: T) -> usize {
                    let mut inputs: Vec<_> = iter.into_iter().collect();
                    inputs.sort_by(|a, b| a.0.cmp(&b.0));
                    inputs.len()
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.map",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(sortKt, "iter.toMutableList()")
        assertContains(sortKt, "inputs.sortWith(Comparator { a, b -> (")
        assertContains(sortKt, ").toInt() })")
    }

    @Test
    fun wave19MemReplaceInPlaceGetOrInsertWithTargetShadowedTuplePtrDerefAndMutArraySortByLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val mapKt =
            renderSingleKotlinFile(
                """
                use core::mem;
                pub struct NodeRef<K, V>(K, V);
                impl<K, V> NodeRef<K, V> {
                    pub fn new() -> Self { loop {} }
                }
                pub struct Holder<K, V> {
                    root: Option<NodeRef<K, V>>,
                    length: usize,
                }
                impl<K, V> Holder<K, V> {
                    pub fn clear(&mut self) {
                        let _ = Holder {
                            root: mem::replace(&mut self.root, None),
                            length: mem::replace(&mut self.length, 0),
                        };
                    }
                    pub fn ensure_root(&mut self) -> &mut NodeRef<K, V> {
                        self.root.get_or_insert_with(|| NodeRef::new())
                    }
                }
                pub fn from_array<K, V, const N: usize>(mut arr: [(K, V); N]) -> usize {
                    arr.sort_by(|a, b| a.0.cmp(&b.0));
                    arr.len()
                }
                pub fn shadow_tuple_ptr<K, V>(pair: (&mut K, &mut V)) -> (&mut K, &mut V) {
                    let (k, v) = pair;
                    let (k, v) = (k as *mut _, v as *mut _);
                    unsafe { (&mut *k, &mut *v) }
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.map",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(mapKt, "(this.length).also { this.length = 0u.toUsize() }")
        assertContains(mapKt, "(this.root).also { this.root = null }")
        assertContains(mapKt, "NodeRef.new<K, V>()")
        assertContains(mapKt, "val arr1 = arr.toMutableList()")
        assertContains(mapKt, "arr1.sortWith(Comparator { a, b -> (kmCompareValues(a.first, b.first)")
        assertContains(mapKt, "rustDerefPtr<K>(k1)")
        assertContains(mapKt, "rustDerefPtr<V>(v1)")
    }

    @Test
    fun wave20QselfTakeRepeatSpecWitnessStaticZipImplGuardFieldSubAndBTreeMapFixesLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                    }
                    pub trait DoubleEndedIterator: Iterator {
                        fn next_back(&mut self) -> Option<Self::Item>;
                    }
                    """.trimIndent(),
                "iter/sources/repeat.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Repeat<A> { element: A }
                    impl<A> Iterator for Repeat<A> {
                        type Item = A;
                        fn next(&mut self) -> Option<A> { loop {} }
                    }
                    """.trimIndent(),
                "iter/adapters/take.rs" to
                    """
                    use crate::iter::traits::iterator::{Iterator, DoubleEndedIterator};
                    pub struct Take<I> { iter: I }
                    impl<I: Iterator> Iterator for Take<I> {
                        type Item = <I as Iterator>::Item;
                        fn next(&mut self) -> Option<<I as Iterator>::Item> { self.iter.next() }
                    }
                    impl<T> DoubleEndedIterator for Take<crate::iter::sources::repeat::Repeat<T>> {
                        fn next_back(&mut self) -> Option<Self::Item> { self.next() }
                    }
                    """.trimIndent(),
                "iter/adapters/copied.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Copied<I> { it: I }
                    trait SpecNextChunk<const N: usize, T> {
                        fn spec_next_chunk(&mut self) -> Option<T>;
                    }
                    impl<I: Iterator<Item = T>, T> Copied<I> {
                        pub fn next_chunk<const N: usize>(&mut self) -> Option<T> {
                            <I as SpecNextChunk<N, T>>::spec_next_chunk(&mut self.it)
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/zip.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Zip<A, B> { a: A, b: B }
                    trait ZipImpl<A, B> {
                        fn new(a: A, b: B) -> Self;
                    }
                    impl<A: Iterator, B: Iterator> ZipImpl<A, B> for Zip<A, B> {
                        fn new(a: A, b: B) -> Zip<A, B> { Zip { a, b } }
                    }
                    impl<A, B> Zip<A, B> {
                        pub fn new(a: A, b: B) -> Zip<A, B> { ZipImpl::new(a, b) }
                    }
                    """.trimIndent(),
                "iter/adapters/filter_map.rs" to
                    """
                    use core::mem::MaybeUninit;
                    pub fn next_chunk<B, const N: usize>() {
                        struct Guard<'a, T> {
                            array: &'a mut [MaybeUninit<T>],
                            initialized: usize,
                        }
                        let mut array: [MaybeUninit<B>; N] = [const { MaybeUninit::uninit() }; N];
                        let mut guard = Guard { array: &mut array, initialized: 0 };
                        let _dst = unsafe { guard.array.as_mut_ptr().add(0) };
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text
        val takeKt = renderCore(2, "iter.adapters.take")
        assertContains(takeKt, "Take<Repeat<T>>.nextBack(): T?")
        val copiedKt = renderCore(3, "iter.adapters.copied")
        assertContains(copiedKt, "specNextChunkIFn(this.it)")
        val zipKt = renderCore(4, "iter.adapters.zip")
        assertContains(zipKt, "zipImplNewZipAB(a, b)")
        val filterMapKt = renderCore(5, "iter.adapters.filtermap")
        assertContains(filterMapKt, "NativeHandleTypeLayout<MaybeUninit<B>>()")

        val mapKt =
            renderSingleKotlinFile(
                """
                pub struct ExtractIf<K, V, F> { pred: F, k: K, v: V }
                impl<K, V, F: FnMut(&K, &mut V) -> bool> Iterator for ExtractIf<K, V, F> {
                    type Item = (K, V);
                    fn next(&mut self) -> Option<(K, V)> { None }
                }
                pub fn drain_all<K, V, F: FnMut(&K, &mut V) -> bool>(ex: ExtractIf<K, V, F>) {
                    ex.for_each(drop);
                }
                pub fn sort_from_iter<K, V, T: IntoIterator<Item = (K, V)>>(iter: T) -> usize {
                    let mut inputs: Vec<_> = iter.into_iter().collect();
                    inputs.sort_by(|a, b| a.0.cmp(&b.0));
                    inputs.len()
                }
                pub struct RootHolder { x: usize }
                impl RootHolder {
                    pub fn reborrow(&mut self) -> &mut Option<usize> { loop {} }
                }
                pub fn set_root(holder: &mut RootHolder) {
                    let root = holder.reborrow();
                    *root = Some(42);
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.map",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(mapKt, "while (true) { val item0 = iter0.next() ?: break; item0.let({ drop(it) }) }")
        assertContains(mapKt, "kmCompareValues(a.first, b.first)")
        assertContains(mapKt, "var root = holder.reborrow()")
    }

    @Test
    fun wave21BorrowErasureRuntimeDispatchQualifiedExtImportTakeMutationTupleSomeLetElseGenericSortAndKCmpLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val btreeFiles =
            listOf(
                "map.rs" to
                    """
                    use core::borrow::Borrow;
                    use core::cmp::Ordering;
                    pub trait MyAlloc {}
                    pub struct CursorMut<K, V, A>(K, V, A);
                    impl<K: Ord, V, A: MyAlloc> CursorMut<K, V, A> {
                        pub fn remove_next(&mut self) -> Option<(K, V)> { None }
                    }
                    pub fn search_key<K: Borrow<Q>, Q: Ord>(k: &K, q: &Q) -> Ordering {
                        q.cmp(k.borrow())
                    }
                    pub fn compare_keys<K: Ord>(a: &K, b: &K) -> Ordering {
                        K::cmp(a, b)
                    }
                    """.trimIndent(),
                "set.rs" to
                    """
                    use crate::map;
                    use crate::map::MyAlloc;
                    pub struct CursorMut<T, A> { inner: map::CursorMut<T, (), A> }
                    impl<T: Ord, A: MyAlloc> CursorMut<T, A> {
                        pub fn remove_next(&mut self) -> Option<T> {
                            self.inner.remove_next().map(|(k, _)| k)
                        }
                    }
                    pub enum AnswerEnum<T> { Answer(Option<T>) }
                    impl<T> AnswerEnum<T> {
                        pub fn take_answer(&mut self) -> Option<T> {
                            match self {
                                AnswerEnum::Answer(answer) => answer.take(),
                            }
                        }
                    }
                    pub fn check_bounds<T: Ord>(a: Option<T>, b: Option<T>) -> bool {
                        let (Some(lo), Some(hi)) = (a, b) else { return true };
                        lo <= hi
                    }
                    pub fn sort_generic<T: Ord, const N: usize>(mut arr: [T; N]) -> usize {
                        arr.sort();
                        let _ = IntoIterator::into_iter(arr);
                        N
                    }
                    """.trimIndent(),
            )
        val meta = buildCrateRawAbiMetadataFromSources(btreeFiles, splitModuleRoots = true)
        val mapKt =
            renderSingleKotlinFile(
                btreeFiles[0].second,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.map",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(meta),
            ).text
        assertFalse("where K : Borrow<Q>" in mapKt, mapKt)
        assertContains(mapKt, "if (borrowSrc is Borrow<*>) borrowSrc.borrow() else borrowSrc")
        assertFalse("cmpKFn" in mapKt, mapKt)
        assertContains(mapKt, "kmCompareValues(a, b)")

        val setKt =
            renderSingleKotlinFile(
                btreeFiles[1].second,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.set",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(meta),
            ).text
        assertContains(setKt, "import io.github.kotlinmania.btree.map.removeNext")
        assertContains(setKt, "var (answer) = this")
        assertContains(setKt, "this.value = answer")
        assertContains(setKt, "val lo = a ?: return true")
        assertContains(setKt, "val hi = b ?: return true")
        assertContains(setKt, "arr1.sortWith(Comparator { a, b -> kmCompareValues(a, b) })")
        assertContains(setKt, "ArrayDeque(arr1)")
    }

    @Test
    fun wave22RecursiveTupleExtendNominalEmptyMatchNothingAssumeInitDropOpsRangeSubInterfaceAndOptionAndCmpLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/range.rs" to
                    """
                    pub struct Range<Idx> { pub start: Idx, pub end: Idx }
                    """.trimIndent(),
                "range/mod.rs" to
                    """
                    pub struct Range<Idx> { pub start: Idx, pub end: Idx }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                    }
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    pub trait Extend<A> {
                        fn extend_one(&mut self, item: A);
                    }
                    impl Extend<()> for () {
                        fn extend_one(&mut self, _item: ()) {}
                    }
                    impl<A, B, ExA: Extend<A>, ExB: Extend<B>> Extend<(A, B)> for (ExA, ExB) {
                        fn extend_one(&mut self, item: (A, B)) {
                            self.0.extend_one(item.0);
                            self.1.extend_one(item.1);
                        }
                    }
                    """.trimIndent(),
                "array/mod.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    use core::mem::MaybeUninit;
                    pub trait SpecNextChunk<T>: Iterator<Item = T> {
                        fn spec_next_chunk(&mut self) -> Option<T>;
                    }
                    pub struct TryFromSliceError(());
                    impl From<core::convert::Infallible> for TryFromSliceError {
                        fn from(x: core::convert::Infallible) -> TryFromSliceError {
                            match x {}
                        }
                    }
                    pub fn drop_slice<T>(arr: &mut [MaybeUninit<T>], n: usize) {
                        unsafe { arr[..n].assume_init_drop(); }
                    }
                    pub fn make_range(n: usize) -> crate::ops::range::Range<usize> {
                        0..n
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        val collectKt =
            renderSingleKotlinFile(
                coreFiles[3].second,
                FileHeaderContext(
                    packageName = "$coreNs.iter.traits.collect",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text
        assertContains(collectKt, "ExA : Extend<A>")
        assertContains(collectKt, "ExB : Extend<B>")

        val arrayKt =
            renderSingleKotlinFile(
                coreFiles[4].second,
                FileHeaderContext(
                    packageName = "$coreNs.array",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text
        assertFalse("public fun next(): T?" in arrayKt, arrayKt)
        assertContains(arrayKt, "error(\"unreachable\")")
        assertContains(arrayKt, "import $coreNs.mem.maybeuninit.assumeInitDrop")
        assertContains(arrayKt, "import $coreNs.ops.range.Range")

        val setKt =
            renderSingleKotlinFile(
                """
                use core::cmp::Ordering;
                pub fn use_cmp<T, F: FnMut(&T, &T) -> Ordering>(_f: F) {}
                pub struct SymDiff<T>(T);
                impl<T: Ord> Iterator for SymDiff<T> {
                    type Item = T;
                    fn next(&mut self) -> Option<T> {
                        use_cmp(Self::Item::cmp);
                        let a: Option<T> = None;
                        let b: Option<T> = None;
                        if a.and(b).is_none() {
                            return None;
                        }
                        None
                    }
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.set",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(setKt, "kmCompareValues(a, b)")
        assertContains(setKt, "if (a != null) b else null")
    }

    @Test
    fun wave23FlatMapQSelfIntoIterDirectConstGenericMethodTupleDefaultAndFilterMapSumLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn map<B, F: FnMut(Self::Item) -> B>(self, f: F) -> crate::iter::adapters::map::Map<Self, F> where Self: Sized { loop {} }
                    }
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait Default {
                        fn default() -> Self;
                    }
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    impl<I: Iterator> IntoIterator for I {
                        type Item = I::Item;
                        type IntoIter = I;
                        fn into_iter(self) -> I { self }
                    }
                    pub trait FromIterator<A> {
                        fn from_iter<T: IntoIterator<Item = A>>(iter: T) -> Self;
                    }
                    impl<A, B, ExA: Default, ExB: Default> FromIterator<(A, B)> for (ExA, ExB) {
                        fn from_iter<T: IntoIterator<Item = (A, B)>>(_iter: T) -> Self {
                            Self::default()
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/map.rs" to
                    """
                    pub struct Map<I, F> { iter: I, f: F }
                    """.trimIndent(),
                "iter/adapters/flatten.rs" to
                    """
                    use crate::iter::adapters::map::Map;
                    use crate::iter::traits::collect::IntoIterator;
                    pub struct FlattenCompat<I, U> { iter: I, inner: Option<U> }
                    pub struct FlatMap<I, U: IntoIterator, F> {
                        inner: FlattenCompat<Map<I, F>, <U as IntoIterator>::IntoIter>,
                    }
                    """.trimIndent(),
                "iter/adapters/filter.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Filter<I, P> { iter: I, predicate: P }
                    impl<I: Iterator, P: FnMut(&I::Item) -> bool> Filter<I, P> {
                        pub fn count(self) -> usize {
                            fn to_usize<T>(mut predicate: impl FnMut(&T) -> bool) -> impl FnMut(T) -> usize {
                                move |x| predicate(&x) as usize
                            }
                            self.iter.map(to_usize(self.predicate)).sum()
                        }
                    }
                    """.trimIndent(),
                "array/iter.rs" to
                    """
                    pub struct IntoIter<T, const N: usize> { data: [T; N] }
                    impl<T, const N: usize> IntoIter<T, N> {
                        fn unsize(&self) -> usize { 0 }
                        pub fn as_len(&self) -> usize { self.unsize() }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val collectKt = renderCore(1, "iter.traits.collect")
        assertContains(collectKt, "Pair(defaultExAFn(), defaultExBFn())")

        val flattenKt = renderCore(3, "iter.adapters.flatten")
        assertContains(flattenKt, "FlattenCompat<Map<I, F>, IntoIter>")

        val filterKt = renderCore(4, "iter.adapters.filter")
        assertContains(filterKt, ".fold(Usize.ZERO, { acc, x -> acc + x })")
        assertContains(filterKt, "import $coreNs.iter.adapters.map.fold")

        val iterKt = renderCore(5, "array.iter")
        assertContains(iterKt, "this.unsize()")
        assertFalse("this.unsize(n)" in iterKt, iterKt)
    }

    @Test
    fun wave24DebugErasureMixedInherentImplMultiOwnerAssocAndIntoIteratorWhereClausesLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "fmt/mod.rs" to
                    """
                    pub struct Formatter;
                    pub type Result = crate::result::Result<(), ()>;
                    pub trait Debug {
                        fn fmt(&self, f: &mut Formatter) -> Result;
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self { self }
                        fn for_each<F>(self, f: F) where Self: Sized, F: FnMut(Self::Item) {}
                    }
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    impl<I: Iterator> IntoIterator for I {
                        type Item = I::Item;
                        type IntoIter = I;
                        fn into_iter(self) -> I { self }
                    }
                    pub struct DummyIter;
                    impl Iterator for DummyIter {
                        type Item = usize;
                        fn next(&mut self) -> Option<usize> { None }
                    }
                    pub struct DummyInto;
                    impl IntoIterator for DummyInto {
                        type Item = usize;
                        type IntoIter = DummyIter;
                        fn into_iter(self) -> DummyIter { DummyIter }
                    }
                    pub trait Extend<A> {
                        fn extend<T: IntoIterator<Item = A>>(&mut self, iter: T);
                    }
                    impl Extend<()> for () {
                        fn extend<I: IntoIterator<Item = ()>>(&mut self, iter: I) {
                            iter.into_iter().for_each(|_| {});
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/zip.rs" to
                    """
                    use crate::fmt::{self, Debug};
                    use crate::iter::traits::collect::IntoIterator;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Zip<A, B> { a: A, b: B }
                    impl<A: Iterator, B: Iterator> Zip<A, B> {
                        pub fn new(a: A, b: B) -> Zip<A, B> { Zip { a, b } }
                        fn super_nth(&mut self) -> Option<(A::Item, B::Item)> {
                            let x = self.a.next()?;
                            let y = self.b.next()?;
                            Some((x, y))
                        }
                    }
                    pub fn zip<A: IntoIterator, B: IntoIterator>(a: A, b: B) -> Zip<A::IntoIter, B::IntoIter> {
                        Zip::new(a.into_iter(), b.into_iter())
                    }
                    impl<A: Debug, B: Debug> Debug for Zip<A, B> {
                        fn fmt(&self, _f: &mut fmt::Formatter) -> fmt::Result { Ok(()) }
                    }
                    """.trimIndent(),
                "iter/adapters/flatten.rs" to
                    """
                    use crate::iter::traits::collect::IntoIterator;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Map<I, F> { iter: I, f: F }
                    pub struct FlattenCompat<I, U> { iter: I, inner: Option<U> }
                    pub struct FlatMap<I, U: IntoIterator, F> {
                        inner: FlattenCompat<Map<I, F>, <U as IntoIterator>::IntoIter>,
                    }
                    impl<I: Iterator, U: IntoIterator, F: FnMut(I::Item) -> U> FlatMap<I, U, F> {
                        pub fn next_item(&mut self) -> Option<U::Item> { None }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val collectKt = renderCore(2, "iter.traits.collect")
        assertContains(collectKt, "where IntoIter : Iterator<*, A>")
        assertContains(collectKt, "where IntoIter : Iterator<*, Unit>")
        assertFalse("iter.forEach(" in collectKt, collectKt)
        assertTrue("iter.intoIter().forEach" in collectKt || "intoIterIFn(iter).forEach" in collectKt, collectKt)
        assertFalse("fun <Item, IntoIter, I : IntoIterator<Unit, IntoIter>>" in collectKt, collectKt)

        val zipKt = renderCore(3, "iter.adapters.zip")
        assertFalse("import $coreNs.fmt.Debug" in zipKt, zipKt)
        assertFalse("ZipDebugAdapter" in zipKt, zipKt)
        assertFalse("A : Debug" in zipKt, zipKt)
        assertContains(zipKt, "Zip<A, B>.superNth(): Pair<ItemA, ItemB>?")
        assertContains(zipKt, "A : Iterator<*, ItemA>")
        assertContains(zipKt, "B : Iterator<*, ItemB>")
        assertContains(zipKt, "zip(a: A, b: B): Zip<IntoIterA, IntoIterB>")
        assertContains(zipKt, "IntoIterA : Iterator<*, ItemA>")
        assertContains(zipKt, "IntoIterB : Iterator<*, ItemB>")

        val flattenKt = renderCore(4, "iter.adapters.flatten")
        assertContains(flattenKt, "ItemI")
        assertContains(flattenKt, "ItemU")
        assertContains(flattenKt, "IntoIter : Iterator<*, ItemU>")
    }

    @Test
    fun wave25FnSubstDisambiguationStarSelfIteratorChangeOutputTypeIfResultTypeArgsRangeCoercionAndMutArrayRecvLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/try_trait.rs" to
                    """
                    pub trait Residual<O> {
                        type TryType;
                    }
                    pub trait Try {
                        type Output;
                        type Residual;
                    }
                    pub(crate) type ChangeOutputType<T: Try<Residual: Residual<V>>, V> =
                        <T::Residual as Residual<V>>::TryType;
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self { self }
                    }
                    pub struct DummyIter;
                    impl Iterator for DummyIter {
                        type Item = usize;
                        fn next(&mut self) -> Option<usize> { None }
                    }
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::traits::iterator::{DummyIter, Iterator};
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    pub struct DummyInto;
                    impl IntoIterator for DummyInto {
                        type Item = usize;
                        type IntoIter = DummyIter;
                        fn into_iter(self) -> DummyIter { DummyIter }
                    }
                    """.trimIndent(),
                "iter/adapters/zip.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Zip<A, B> { a: A, b: B }
                    impl<A: Iterator, B: Iterator> Iterator for Zip<A, B> {
                        type Item = (A::Item, B::Item);
                        fn next(&mut self) -> Option<Self::Item> { None }
                        fn fold<Acc, F>(self, init: Acc, mut f: F) -> Acc
                        where
                            F: FnMut(Acc, Self::Item) -> Acc,
                        {
                            init
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/flatten.rs" to
                    """
                    use crate::iter::traits::collect::IntoIterator;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Map<I, F> { iter: I, f: F }
                    pub struct FlattenCompat<I, U> { iter: I, inner: Option<U> }
                    pub struct FlatMap<I, U: IntoIterator, F> {
                        inner: FlattenCompat<Map<I, F>, <U as IntoIterator>::IntoIter>,
                    }
                    impl<I: Iterator, U: IntoIterator, F: FnMut(I::Item) -> U> Iterator for FlatMap<I, U, F> {
                        type Item = U::Item;
                        fn next(&mut self) -> Option<Self::Item> { None }
                        fn fold<Acc, Fold>(self, init: Acc, fold: Fold) -> Acc
                        where
                            Fold: FnMut(Acc, Self::Item) -> Acc,
                        {
                            init
                        }
                    }
                    """.trimIndent(),
                "array/mod.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::try_trait::{ChangeOutputType, Residual, Try};
                    pub struct IntoIter<T, const N: usize> { inner: [T; N] }
                    impl<T, const N: usize> IntoIter<T, N> {
                        pub fn new_unchecked(arr: [T; N]) -> Self { IntoIter { inner: arr } }
                    }
                    pub fn iter_next_chunk<T, const N: usize>(iter: &mut impl Iterator<Item = T>) -> Option<T> {
                        iter.next()
                    }
                    pub fn try_from_fn<R, const N: usize, F>(cb: F) -> ChangeOutputType<R, [R::Output; N]>
                    where
                        R: Try<Residual: Residual<[R::Output; N]>>,
                        F: FnMut(usize) -> R,
                    {
                        loop {}
                    }
                    pub fn split_chunk<T, const N: usize>(flag: bool, arr: [T; N]) -> Result<[T; N], IntoIter<T, N>> {
                        if flag {
                            Err(IntoIter::new_unchecked(arr))
                        } else {
                            Ok(arr)
                        }
                    }
                    pub fn loop_u8(remaining: u8) -> usize {
                        let mut acc = 0usize;
                        for _ in 0..remaining {
                            acc += 1;
                        }
                        acc
                    }
                    impl<T, const N: usize> [T; N] {
                        pub fn as_mut_slice(&mut self) -> &mut [T] {
                            self
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val zipKt = renderCore(3, "iter.adapters.zip")
        assertContains(zipKt, "f: (Acc, Pair<ItemA, ItemB>) -> Acc")
        assertFalse("Pair<Item, Item>" in zipKt, zipKt)

        val flattenKt = renderCore(4, "iter.adapters.flatten")
        assertContains(flattenKt, "(FlatMap<I, U, (ItemI) -> U, ItemU, IntoIter>).fold")
        assertContains(flattenKt, "fold: (Acc, ItemU) -> Acc")

        val arrayKt = renderCore(5, "array")
        assertContains(arrayKt, "ImplI : Iterator<*, T>")
        assertFalse("import $coreNs.ops.trytrait.ChangeOutputType" in arrayKt, arrayKt)
        assertFalse("ChangeOutputType" in arrayKt, arrayKt)
        assertContains(arrayKt, "): TryType")
        assertContains(arrayKt, "Result.Err<List<T>, IntoIter<T>>(")
        assertContains(arrayKt, "0u until remaining.toUInt()")
        assertContains(arrayKt, "MutableList<T>.asMutSlice")
    }

    @Test
    fun wave26DropOverrideLayoutTraitSelfBoundPromotionDefaultConstParamPtrReadValueAndDerefAliasLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/drop.rs" to
                    """
                    pub trait Drop {
                        fn drop(&mut self);
                    }
                    """.trimIndent(),
                "ops/deref.rs" to
                    """
                    pub trait Deref {
                        type Target;
                        fn deref(&self) -> &Self::Target;
                    }
                    """.trimIndent(),
                "mem/manually_drop.rs" to
                    """
                    use crate::ops::deref::Deref;
                    pub struct ManuallyDrop<T> { value: T }
                    impl<T> Deref for ManuallyDrop<T> {
                        type Target = T;
                        fn deref(&self) -> &T { &self.value }
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn size_hint(&self) -> (usize, Option<usize>) { (0, None) }
                        fn by_ref(&mut self) -> &mut Self { self }
                    }
                    pub struct DummyIter;
                    impl Iterator for DummyIter {
                        type Item = usize;
                        fn next(&mut self) -> Option<usize> { None }
                    }
                    """.trimIndent(),
                "iter/adapters/zip.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub unsafe trait TrustedRandomAccessNoCoerce {
                        const MAY_HAVE_SIDE_EFFECT: bool;
                        fn size(&self) -> usize
                        where
                            Self: Iterator,
                        {
                            self.size_hint().0
                        }
                    }
                    """.trimIndent(),
                "array/drain.rs" to
                    """
                    use crate::ops::drop::Drop;
                    pub struct Drain<T> { ptr: *mut T }
                    impl<T> Drop for Drain<T> {
                        fn drop(&mut self) {
                            let _ = core::mem::size_of::<T>();
                        }
                    }
                    """.trimIndent(),
                "array/iter.rs" to
                    """
                    use crate::mem::manually_drop::ManuallyDrop;
                    pub struct PolymorphicIter<T> { inner: T }
                    impl<T> PolymorphicIter<T> {
                        pub fn len(&self) -> usize { 0 }
                    }
                    type InnerSized<T, const N: usize> = PolymorphicIter<[T; N]>;
                    pub struct IntoIter<T, const N: usize> {
                        inner: ManuallyDrop<InnerSized<T, N>>,
                        buf: [T; N],
                    }
                    impl<T, const N: usize> IntoIter<T, N> {
                        pub fn len(&self) -> usize {
                            self.inner.len()
                        }
                        pub fn get_unchecked_val(&mut self, idx: usize) -> T {
                            let elem_ref = &self.buf[idx];
                            unsafe { core::ptr::read(elem_ref) }
                        }
                    }
                    impl<T, const N: usize> Default for IntoIter<T, N> {
                        fn default() -> Self {
                            loop {}
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val zipKt = renderCore(4, "iter.adapters.zip")
        assertContains(zipKt, "SelfType.size(): Usize")
        assertContains(zipKt, "SelfType : TrustedRandomAccessNoCoerce")
        assertContains(zipKt, "SelfType : Iterator<")

        val drainKt = renderCore(5, "array.drain")
        assertContains(drainKt, "override fun drop()")
        assertFalse("override fun drop(typeLayoutT" in drainKt, drainKt)

        val iterKt = renderCore(6, "array.iter")
        assertContains(iterKt, "this.inner.deref().len()")
        assertContains(iterKt, "public val n: Usize,")
        assertFalse("read(elemRef)" in iterKt, iterKt)
    }

    @Test
    fun wave27ResidualWhereSubstitutionTryWitnessDispatchNullStructFieldTypeMutSliceRecvAndListZipLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/try_trait.rs" to
                    """
                    pub trait FromResidual<R = <Self as Try>::Residual> {
                        fn from_residual(residual: R) -> Self;
                    }
                    pub trait Try: FromResidual {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                    }
                    pub trait Residual<O> {
                        type TryType: Try<Output = O, Residual = Self>;
                    }
                    pub(crate) type ChangeOutputType<T: Try<Residual: Residual<V>>, V> =
                        <T::Residual as Residual<V>>::TryType;
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self { self }
                    }
                    pub struct DummyIter;
                    impl Iterator for DummyIter {
                        type Item = usize;
                        fn next(&mut self) -> Option<usize> { None }
                    }
                    """.trimIndent(),
                "iter/adapters/mod.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::try_trait::{ChangeOutputType, FromResidual, Residual, Try};
                    pub struct GenericShunt<'a, I, R> {
                        iter: I,
                        residual: &'a mut Option<R>,
                    }
                    pub fn try_process<I, T, R, F, U>(iter: I, mut f: F) -> ChangeOutputType<I::Item, U>
                    where
                        I: Iterator<Item: Try<Output = T, Residual = R>>,
                        F: FnMut(GenericShunt<'_, I, R>) -> U,
                        R: Residual<U>,
                    {
                        let mut residual = None;
                        let shunt = GenericShunt { iter, residual: &mut residual };
                        let value = f(shunt);
                        match residual {
                            Some(r) => FromResidual::from_residual(r),
                            None => Try::from_output(value),
                        }
                    }
                    """.trimIndent(),
                "array/iter_inner.rs" to
                    """
                    pub trait PartialDrop {
                        fn partial_drop(&mut self);
                    }
                    impl<T> PartialDrop for [T] {
                        fn partial_drop(&mut self) {}
                    }
                    pub fn zip_slices<T>(a: &[T], b: &[T]) -> usize {
                        let mut n = 0usize;
                        for (_, _) in core::iter::zip(a, b) {
                            n += 1;
                        }
                        n
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val adaptersKt = renderCore(2, "iter.adapters")
        assertContains(adaptersKt, "TryType : Try<TryType, U, R>")
        assertFalse("Try<TryType, O," in adaptersKt, adaptersKt)
        assertContains(adaptersKt, "val residual: R? = null")
        assertContains(adaptersKt, "fromOutputTryTypeFn(value)")
        assertContains(adaptersKt, "fromResidualTryTypeFn(r)")

        val iterInnerKt = renderCore(3, "array.iterinner")
        assertContains(iterInnerKt, "MutableList<T>.partialDrop")
        assertContains(iterInnerKt, "a.zip(b)")
    }

    @Test
    fun wave28AttachedConstParamBindingUntypedCastDerefSubtraitOverrideAndNamedConstWitnessArgsLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/try_trait.rs" to
                    """
                    pub trait Try {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn from_residual(residual: Self::Residual) -> Self;
                    }
                    pub struct NeverShortCircuit<T>(pub T);
                    impl<T> NeverShortCircuit<T> {
                        pub fn wrap_mut_2<A, B, F: FnMut(A, B) -> A>(f: F) -> impl FnMut(A, B) -> Self { loop {} }
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn fold<B, F>(self, init: B, f: F) -> B where Self: Sized, F: FnMut(B, Self::Item) -> B { init }
                        fn by_ref(&mut self) -> &mut Self { self }
                    }
                    pub struct DummyIter;
                    impl Iterator for DummyIter {
                        type Item = usize;
                        fn next(&mut self) -> Option<usize> { None }
                    }
                    """.trimIndent(),
                "iter/adapters/map_windows.rs" to
                    """
                    pub struct Buffer<T, const N: usize> {
                        buf: [core::mem::MaybeUninit<T>; N],
                        start: usize,
                    }
                    impl<T, const N: usize> Buffer<T, N> {
                        fn buffer_ptr(&self) -> *const core::mem::MaybeUninit<T> {
                            self.buf.as_ptr()
                        }
                        pub fn check_bounds(&self) -> bool {
                            self.start + N <= 2 * N
                        }
                        pub fn as_array_ref(&self) -> &[T; N] {
                            unsafe { &*self.buffer_ptr().add(self.start).cast() }
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/array_chunks.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::try_trait::{NeverShortCircuit, Try};
                    pub struct ArrayChunks<I, const N: usize> { iter: I }
                    impl<I: Iterator, const N: usize> ArrayChunks<I, N> {
                        pub fn try_rfold<B, F, R>(&mut self, init: B, _f: F) -> R
                        where
                            F: FnMut(B, [I::Item; N]) -> R,
                            R: Try<Output = B>,
                        {
                            try { init }
                        }
                        pub fn rfold<B, F>(mut self, init: B, f: F) -> B
                        where
                            F: FnMut(B, [I::Item; N]) -> B,
                        {
                            self.try_rfold(init, NeverShortCircuit::wrap_mut_2(f)).0
                        }
                    }
                    pub trait SpecFold: Iterator {
                        fn fold<B, F>(self, init: B, f: F) -> B
                        where
                            Self: Sized,
                            F: FnMut(B, Self::Item) -> B;
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val mapWindowsKt = renderCore(2, "iter.adapters.mapwindows")
        assertContains(mapWindowsKt, "this.start + n <= 2u.toUsize() * n")
        assertFalse("this.start + N" in mapWindowsKt, mapWindowsKt)
        assertContains(mapWindowsKt, "rustDerefPtr<List<T>>(")

        val arrayChunksKt = renderCore(3, "iter.adapters.arraychunks")
        assertContains(arrayChunksKt, "public override fun <B> fold(")
        assertContains(arrayChunksKt, "fromOutputRFn = ")
    }

    @Test
    fun wave29ConstraintArgWhereClausesLocalTraitUfcsAndTupleExtendTypeArgsLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/try_trait.rs" to
                    """
                    pub trait Residual<O> {
                        type TryType;
                    }
                    pub trait Try {
                        type Output;
                        type Residual;
                        fn branch(self) -> crate::ops::control_flow::ControlFlow<Self::Residual, Self::Output>;
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self { self }
                    }
                    pub struct DummyIter;
                    impl Iterator for DummyIter {
                        type Item = usize;
                        fn next(&mut self) -> Option<usize> { None }
                    }
                    """.trimIndent(),
                "iter/adapters/mod.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::try_trait::Try;
                    pub struct GenericShunt<I, R> { iter: I, residual: Option<R> }
                    impl<I, R> GenericShunt<I, R>
                    where
                        I: Iterator<Item: Try<Residual = R>>,
                    {
                        pub fn step(&mut self) -> Option<R> { None }
                    }
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::traits::iterator::{DummyIter, Iterator};
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    pub struct DummyInto;
                    impl IntoIterator for DummyInto {
                        type Item = usize;
                        type IntoIter = DummyIter;
                        fn into_iter(self) -> DummyIter { DummyIter }
                    }
                    pub trait Extend<A> {
                        fn extend<T: IntoIterator<Item = A>>(&mut self, iter: T);
                    }
                    pub trait FromIterator<A> {
                        fn from_iter<T: IntoIterator<Item = A>>(iter: T) -> Self;
                    }
                    fn default_extend<ExtendT: Extend<T>, I: IntoIterator<Item = T>, T>(collection: &mut ExtendT, iter: I) {
                        trait SpecExtend<I> {
                            fn extend(&mut self, iter: I);
                        }
                        impl<ExtendT: Extend<T>, I: Iterator<Item = T>, T> SpecExtend<I> for ExtendT {
                            fn extend(&mut self, _iter: I) {}
                        }
                        SpecExtend::extend(collection, iter.into_iter());
                    }
                    impl<A, B, C, D, ExA: Extend<A>, ExB: Extend<B>, ExC: Extend<C>, ExD: Extend<D>> Extend<(A, B, C, D)> for (ExA, ExB, ExC, ExD) {
                        fn extend<Iter: IntoIterator<Item = (A, B, C, D)>>(&mut self, _iter: Iter) {}
                    }
                    impl<A, B, C, D, ExA: Default + Extend<A>, ExB: Default + Extend<B>, ExC: Default + Extend<C>, ExD: Default + Extend<D>> FromIterator<(A, B, C, D)> for (ExA, ExB, ExC, ExD) {
                        fn from_iter<Iter: IntoIterator<Item = (A, B, C, D)>>(iter: Iter) -> Self {
                            let mut res = Self::default();
                            res.extend(iter);
                            res
                        }
                    }
                    impl<A, B, C, D, E, ExA: Extend<A>, ExB: Extend<B>, ExC: Extend<C>, ExD: Extend<D>, ExE: Extend<E>> Extend<(A, B, C, D, E)> for (ExA, ExB, ExC, ExD, ExE) {
                        fn extend<Iter: IntoIterator<Item = (A, B, C, D, E)>>(&mut self, _iter: Iter) {}
                    }
                    impl<A, B, C, D, E, ExA: Default + Extend<A>, ExB: Default + Extend<B>, ExC: Default + Extend<C>, ExD: Default + Extend<D>, ExE: Default + Extend<E>> FromIterator<(A, B, C, D, E)> for (ExA, ExB, ExC, ExD, ExE) {
                        fn from_iter<Iter: IntoIterator<Item = (A, B, C, D, E)>>(iter: Iter) -> Self {
                            let mut res = Self::default();
                            res.extend(iter);
                            res
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val adaptersKt = renderCore(2, "iter.adapters")
        assertContains(adaptersKt, "Item : Try<")

        val collectKt = renderCore(3, "iter.traits.collect")
        assertContains(collectKt, "collection.extend(iter.intoIter())")
        assertFalse("SpecExtend.extend(" in collectKt, collectKt)
        assertContains(collectKt, "res.extend<IntoIter, A, B, C, D, ExA, ExB, ExC, ExD, Iter>(iter)")
        assertContains(collectKt, "res.extendABCDE<IntoIter, A, B, C, D, E, ExA, ExB, ExC, ExD, ExE, Iter>(iter)")
    }

    @Test
    fun wave30ArrayChunksSupertraitTryForEachShadowedResidualDrainMapWindowsAndPolymorphicIterLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/control_flow.rs" to
                    """
                    pub enum ControlFlow<B, C = ()> { Continue(C), Break(B) }
                    impl<B, C> ControlFlow<B, C> {
                        pub fn break_value(self) -> Option<B> { match self { ControlFlow::Break(x) => Some(x), ControlFlow::Continue(_) => None } }
                    }
                    """.trimIndent(),
                "ops/try_trait.rs" to
                    """
                    use crate::ops::control_flow::ControlFlow;
                    pub trait FromResidual<R = <Self as Try>::Residual> { fn from_residual(residual: R) -> Self; }
                    pub trait Try: FromResidual {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    pub trait Residual<O> { type TryType: Try<Output = O, Residual = Self>; }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    use crate::ops::try_trait::Try;
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                        fn try_for_each<F, R>(&mut self, mut f: F) -> R where Self: Sized, F: FnMut(Self::Item) -> R, R: Try<Output = ()> {
                            loop {
                                match self.next() {
                                    Some(x) => { let _ = f(x); }
                                    None => return R::from_output(()),
                                }
                            }
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/zip.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait TrustedRandomAccessNoCoerce {
                        fn size(&self) -> usize where Self: Iterator { 0 }
                    }
                    """.trimIndent(),
                "iter/adapters/array_chunks.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    use crate::iter::adapters::zip::TrustedRandomAccessNoCoerce;
                    use crate::ops::control_flow::ControlFlow;
                    pub struct ArrayChunks<I: Iterator, const N: usize> { iter: I }
                    impl<I: Iterator, const N: usize> Iterator for ArrayChunks<I, N> {
                        type Item = [I::Item; N];
                        fn next(&mut self) -> Option<Self::Item> {
                            self.try_for_each(ControlFlow::Break).break_value()
                        }
                    }
                    pub trait SpecFold: Iterator {
                        fn fold_chunk<B>(&mut self, init: B) -> B;
                    }
                    impl<I: Iterator, const N: usize> SpecFold for ArrayChunks<I, N> {
                        fn fold_chunk<B>(&mut self, init: B) -> B { init }
                    }
                    impl<I: Iterator + TrustedRandomAccessNoCoerce, const N: usize> ArrayChunks<I, N> {
                        pub fn fast_len(&self) -> usize { self.iter.size() }
                    }
                    """.trimIndent(),
                "array/mod.rs" to
                    """
                    use crate::ops::try_trait::{Residual, Try};
                    pub fn try_from_fn<F, T, R, const N: usize>(_cb: F) -> R
                    where
                        F: FnMut(usize) -> R,
                        R: Try<Output = T, Residual: Residual<[T; N]>>,
                    {
                        loop {}
                    }
                    """.trimIndent(),
                "mem/mod.rs" to
                    """
                    pub const unsafe fn conjure_zst<T>() -> T {
                        const { assert!(core::mem::size_of::<T>() == 0); }
                        loop {}
                    }
                    """.trimIndent(),
                "array/drain.rs" to
                    """
                    use crate::mem::conjure_zst;
                    use crate::ptr::{NonNull, drop_in_place};
                    pub unsafe fn drain_drop_and_conjure<T>(slice: &mut [T]) -> T {
                        drop_in_place(NonNull::from(slice).as_ptr());
                        conjure_zst::<T>()
                    }
                    """.trimIndent(),
                "iter/adapters/map_windows.rs" to
                    """
                    use crate::mem::MaybeUninit;
                    pub struct Buffer<T, const N: usize> {
                        buffer: [[MaybeUninit<T>; N]; 2],
                        start: usize,
                    }
                    impl<T, const N: usize> Buffer<T, N> {
                        pub fn try_from_half(first_half: [T; N]) -> Option<Self> {
                            let buffer = [MaybeUninit::new(first_half).transpose(), [const { MaybeUninit::uninit() }; N]];
                            Some(Self { buffer, start: 0 })
                        }
                    }
                    """.trimIndent(),
                "array/iter/iter_inner.rs" to
                    """
                    use crate::mem::MaybeUninit;
                    pub struct PolymorphicIter<Data: ?Sized> {
                        data: Data,
                    }
                    impl<T, const N: usize> PolymorphicIter<[MaybeUninit<T>; N]> {
                        pub fn empty() -> Self {
                            PolymorphicIter { data: [const { MaybeUninit::uninit() }; N] }
                        }
                        pub fn clone_self(&self) -> Self {
                            Self::empty()
                        }
                    }
                    impl<T> PolymorphicIter<[MaybeUninit<T>]> {
                        pub fn as_mut_slice(&mut self) -> &mut [MaybeUninit<T>] {
                            &mut self.data
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val arrayChunksKt = renderCore(4, "iter.adapters.arraychunks")
        assertContains(arrayChunksKt, "Iterator<ArrayChunks<I, Item>, List<Item>>")
        assertContains(arrayChunksKt, "SpecFold<ArrayChunks<I, Item>, List<Item>>")
        assertContains(arrayChunksKt, "ControlFlow.fromOutput<List<Item>, Unit>")
        assertContains(arrayChunksKt, "import $coreNs.iter.adapters.zip.size")

        val arrayModKt = renderCore(5, "array")
        assertFalse("Residual : $coreNs.ops.trytrait.Residual<" in arrayModKt, arrayModKt)

        val drainKt = renderCore(7, "array.drain")
        assertContains(drainKt, "dropInPlace(")
        assertContains(drainKt, "conjureZst<T>()")
        assertFalse("conjureZst<T>(typeLayoutT" in drainKt, drainKt)

        val mapWindowsKt = renderCore(8, "iter.adapters.mapwindows")
        assertContains(mapWindowsKt, "mutableListOf(")
        assertContains(mapWindowsKt, "MutableList(n.toIndex()) { MaybeUninit.uninit(NativeHandleTypeLayout<T>()) }")
        assertFalse("UnresolvedTypeLayout" in mapWindowsKt, mapWindowsKt)

        val iterInnerKt = renderCore(9, "array.iter.iterinner")
        assertContains(iterInnerKt, "PolymorphicIter<MutableList<MaybeUninit<T>>>.asMutSlice")
        assertContains(iterInnerKt, "data = MutableList(n.toIndex()) { MaybeUninit.uninit(NativeHandleTypeLayout<T>()) }")
        assertContains(iterInnerKt, "PolymorphicIter.empty<T>(")
        assertFalse("PolymorphicIter.empty<MutableList<" in iterInnerKt, iterInnerKt)
    }

    @Test
    fun wave31LoopValueReturnTransposeMutListCastInitNonZeroDivSubwordUntilIdentityTryFromCoreIterNextAndSpecSelfDispatchLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/control_flow.rs" to
                    """
                    pub enum ControlFlow<B, C = ()> { Continue(C), Break(B) }
                    """.trimIndent(),
                "ops/try_trait.rs" to
                    """
                    use crate::ops::control_flow::ControlFlow;
                    pub struct NeverShortCircuit<T>(pub T);
                    impl<T> NeverShortCircuit<T> {
                        pub fn wrap_mut_1<A>(mut f: impl FnMut(A) -> T) -> impl FnMut(A) -> Self { move |a| NeverShortCircuit(f(a)) }
                    }
                    pub trait FromResidual<R = <Self as Try>::Residual> { fn from_residual(residual: R) -> Self; }
                    pub trait Try: FromResidual {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    pub trait Residual<O> { type TryType: Try<Output = O, Residual = Self>; }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                    }
                    """.trimIndent(),
                "iter/adapters/step_by.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    use crate::num::NonZero;
                    use crate::ops::range::Range;
                    pub struct StepBy<I> { pub iter: I, pub step: NonZero<usize> }
                    trait StepByBackImpl<I> {
                        type Item;
                        fn spec_next_back(&mut self) -> Option<Self::Item> where I: Iterator;
                    }
                    trait StepByImpl<I> {
                        type Item;
                        fn spec_next(&mut self) -> Option<Self::Item>;
                        fn spec_nth(&mut self, n: usize) -> Option<Self::Item>;
                    }
                    impl<I: Iterator> StepBy<I> {
                        pub fn rem_step(&self, x: usize) -> usize { x % self.step }
                        pub fn div_step(&self, x: usize) -> usize { x / self.step }
                    }
                    impl<I: Iterator> StepByImpl<I> for StepBy<I> {
                        type Item = I::Item;
                        fn spec_next(&mut self) -> Option<I::Item> { self.iter.next() }
                        fn spec_nth(&mut self, _n: usize) -> Option<I::Item> { self.iter.next() }
                    }
                    impl StepByImpl<Range<u16>> for StepBy<Range<u16>> {
                        type Item = u16;
                        fn spec_next(&mut self) -> Option<u16> {
                            let _s = usize::try_from(self.step.get()).unwrap_or(usize::MAX);
                            let remaining: u16 = 4;
                            for _ in 0..remaining {}
                            None
                        }
                        fn spec_nth(&mut self, _n: usize) -> Option<u16> {
                            self.next()
                        }
                    }
                    """.trimIndent(),
                "array/mod.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::control_flow::ControlFlow;
                    use crate::ops::try_trait::{NeverShortCircuit, Residual, Try};
                    pub fn try_from_fn<F, T, R, const N: usize>(mut cb: F) -> <R::Residual as Residual<[T; N]>>::TryType
                    where
                        F: FnMut(usize) -> R,
                        R: Try<Output = T, Residual: Residual<[T; N]>>,
                    {
                        loop {
                            match cb(0).branch() {
                                ControlFlow::Break(r) => break <R::Residual as Residual<[T; N]>>::TryType::from_residual(r),
                                ControlFlow::Continue(_) => break <R::Residual as Residual<[T; N]>>::TryType::from_output(loop {}),
                            }
                        }
                    }
                    pub fn from_fn<T, F, const N: usize>(f: F) -> [T; N] where F: FnMut(usize) -> T {
                        try_from_fn(NeverShortCircuit::wrap_mut_1(f)).0
                    }
                    fn try_from_fn_erased<T, R: Try<Output = T>>(mut g: impl FnMut(usize) -> R) -> ControlFlow<R::Residual> {
                        let _ = g(0)?;
                        ControlFlow::Continue(())
                    }
                    fn consume_iter<T>(iter: &mut impl Iterator<Item = T>) -> Option<T> {
                        iter.next()
                    }
                    """.trimIndent(),
                "iter/adapters/map_windows.rs" to
                    """
                    use crate::mem::MaybeUninit;
                    use crate::ptr::drop_in_place;
                    pub struct Buffer<T, const N: usize> {
                        buffer: [[MaybeUninit<T>; N]; 2],
                    }
                    impl<T, const N: usize> Buffer<T, N> {
                        pub fn try_from_half(first_half: [T; N]) -> Option<Self> {
                            let buffer = [MaybeUninit::new(first_half).transpose(), [const { MaybeUninit::uninit() }; N]];
                            Some(Self { buffer })
                        }
                        pub unsafe fn drop_elem(&mut self, to_drop: *mut MaybeUninit<T>) {
                            drop_in_place(to_drop.cast_init());
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val stepByKt = renderCore(3, "iter.adapters.stepby")
        assertContains(stepByKt, "public fun specNextBack(): Item?")
        assertFalse("public fun <Item> specNextBack" in stepByKt, stepByKt)
        assertContains(stepByKt, "x % this.step.get()")
        assertContains(stepByKt, "x / this.step.get()")
        assertContains(stepByKt, "0u until remaining.toUInt()")
        assertContains(stepByKt, "Result.Ok<Usize, Nothing>(")
        assertContains(stepByKt, "this.specNextRangeUShort()")

        val arrayKt = renderCore(4, "array")
        assertContains(arrayKt, "return run loopBlock")
        assertContains(arrayKt, "fromResidualTryTypeFn: (Residual) -> TryType")
        assertFalse("Residual<TryType>" in arrayKt, arrayKt)
        assertContains(arrayKt, "tryFromFn(NeverShortCircuit.wrapMut1(f), n,")
        assertContains(arrayKt, ").value")
        assertFalse("fromResidualRFn" in arrayKt, arrayKt)
        assertContains(arrayKt, "iter.next()")
        assertFalse("hasNext()" in arrayKt, arrayKt)

        val mapWindowsKt = renderCore(5, "iter.adapters.mapwindows")
        assertContains(mapWindowsKt, ".transpose().toMutableList()")
        assertContains(mapWindowsKt, "dropInPlace(toDrop.castInit())")
    }

    @Test
    fun wave32AdaptersStructsTryProjectionAndRCollisionFlattenIntoIterTryTypeResidualAndMapWindowsTypeArgsLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/control_flow.rs" to
                    """
                    use crate::ops::try_trait::Try;
                    pub enum ControlFlow<B, C = ()> { Continue(C), Break(B) }
                    impl<B, C> ControlFlow<B, C> {
                        pub fn break_value(self) -> Option<B> { match self { ControlFlow::Break(x) => Some(x), ControlFlow::Continue(_) => None } }
                        pub fn from_try<R: Try<Output = C>>(r: R) -> ControlFlow<R, C> {
                            match r.branch() {
                                ControlFlow::Continue(c) => ControlFlow::Continue(c),
                                ControlFlow::Break(b) => ControlFlow::Break(R::from_residual(b)),
                            }
                        }
                        pub fn into_try<R: Try<Output = C>>(self) -> R {
                            match self {
                                ControlFlow::Continue(c) => R::from_output(c),
                                ControlFlow::Break(b) => loop {},
                            }
                        }
                    }
                    """.trimIndent(),
                "ops/try_trait.rs" to
                    """
                    use crate::ops::control_flow::ControlFlow;
                    pub trait FromResidual<R = <Self as Try>::Residual> { fn from_residual(residual: R) -> Self; }
                    pub trait Try: FromResidual {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    pub trait Residual<O> { type TryType: Try<Output = O, Residual = Self>; }
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    """.trimIndent(),
                "iter/adapters/map_windows.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct MapWindows<I: Iterator, F, const N: usize> { pub iter: I, pub f: F }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    use crate::iter::adapters::map_windows::MapWindows;
                    use crate::ops::control_flow::ControlFlow;
                    use crate::ops::try_trait::{Residual, Try};
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                        fn try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R where Self: Sized, F: FnMut(B, Self::Item) -> R, R: Try<Output = B> {
                            let mut acc = init;
                            while let Some(x) = self.next() {
                                acc = f(acc, x)?;
                            }
                            R::from_output(acc)
                        }
                        fn try_for_each<F, R>(&mut self, mut f: F) -> R where Self: Sized, F: FnMut(Self::Item) -> R, R: Try<Output = ()> {
                            fn call<T, R>(mut f: impl FnMut(T) -> R) -> impl FnMut((), T) -> R {
                                move |(), item| f(item)
                            }
                            self.try_fold((), call(f))
                        }
                        fn map_windows<F, R, const N: usize>(self, f: F) -> MapWindows<Self, F, N> where Self: Sized, F: FnMut(&[Self::Item; N]) -> R {
                            MapWindows { iter: self, f }
                        }
                        fn try_reduce<R>(&mut self, _f: impl FnMut(Self::Item, Self::Item) -> R) -> <R::Residual as Residual<Option<Self::Item>>>::TryType
                        where
                            Self: Sized,
                            R: Try<Output = Self::Item, Residual: Residual<Option<Self::Item>>>,
                        {
                            loop {}
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/mod.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::control_flow::ControlFlow;
                    use crate::ops::try_trait::Try;
                    pub struct GenericShunt<'a, I, R> { pub iter: I, pub residual: &'a mut Option<R> }
                    impl<I: Iterator<Item: Try<Residual = R>>, R> Iterator for GenericShunt<'_, I, R> {
                        type Item = <I::Item as Try>::Output;
                        fn next(&mut self) -> Option<Self::Item> {
                            self.try_for_each(ControlFlow::Break).break_value()
                        }
                        fn try_fold<B, F, T>(&mut self, init: B, mut f: F) -> T
                        where
                            F: FnMut(B, Self::Item) -> T,
                            T: Try<Output = B>,
                        {
                            self.iter.try_fold(init, |acc, x| match x.branch() {
                                ControlFlow::Continue(x) => ControlFlow::from_try(f(acc, x)),
                                ControlFlow::Break(r) => {
                                    *self.residual = Some(r);
                                    ControlFlow::Break(T::from_output(acc))
                                }
                            }).into_try()
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/flatten.rs" to
                    """
                    use crate::iter::traits::collect::IntoIterator;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct FlattenCompat<I, U> { pub iter: I, pub front: Option<U> }
                    pub struct Flatten<I: Iterator<Item: IntoIterator>> {
                        pub inner: FlattenCompat<I, <I::Item as IntoIterator>::IntoIter>,
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val iterKt = renderCore(4, "iter.traits.iterator")
        assertContains(iterKt, "MapWindows<T, (List<Item>) -> R, Item>")
        assertContains(iterKt, "TryType : Try<TryType, Item?, Residual>")

        val adaptersKt = renderCore(5, "iter.adapters")
        assertContains(adaptersKt, "Item : Try<Item, Output, R>")
        assertFalse("Item : Try<Item, *, R>" in adaptersKt, adaptersKt)
        assertFalse("branchRFn" in adaptersKt, adaptersKt)
        assertContains(adaptersKt, "GenericShunt<I, R>.tryForEach(f: (Output) -> R1")

        val flattenKt = renderCore(6, "iter.adapters.flatten")
        assertContains(flattenKt, "class Flatten<I : Iterator<I, Item>, Item, IntoIter>")
        assertContains(flattenKt, "FlattenCompat<I, IntoIter>")
        assertContains(flattenKt, "Item : IntoIterator<*, IntoIter>")
    }

    @Test
    fun wave33AdaptersFromTryFlattenAssocBindingsDrainSliceDropIterInnerEmptyAndCollectExtendLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/control_flow.rs" to
                    """
                    use crate::ops::Try;
                    pub enum ControlFlow<B, C = ()> {
                        Continue(C),
                        Break(B),
                    }
                    impl<R: Try> ControlFlow<R, R::Output> {
                        pub fn from_try(r: R) -> Self {
                            match R::branch(r) {
                                ControlFlow::Continue(v) => ControlFlow::Continue(v),
                                ControlFlow::Break(v) => ControlFlow::Break(R::from_residual(v)),
                            }
                        }
                    }
                    """.trimIndent(),
                "ops/try_trait.rs" to
                    """
                    use crate::ops::ControlFlow;
                    pub trait FromResidual<R = <Self as Try>::Residual> {
                        fn from_residual(residual: R) -> Self;
                    }
                    pub trait Try: FromResidual {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    use crate::ops::Try;
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                        fn try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                        where
                            Self: Sized,
                            F: FnMut(B, Self::Item) -> R,
                            R: Try<Output = B>,
                        {
                            let mut accum = init;
                            while let Some(x) = self.next() {
                                accum = f(accum, x)?;
                            }
                            try { accum }
                        }
                    }
                    """.trimIndent(),
                "iter/traits/double_ended.rs" to
                    """
                    use crate::iter::Iterator;
                    pub trait DoubleEndedIterator: Iterator {
                        fn next_back(&mut self) -> Option<Self::Item>;
                    }
                    """.trimIndent(),
                "iter/traits/marker.rs" to
                    """
                    use crate::iter::Iterator;
                    pub unsafe trait TrustedLen: Iterator {}
                    """.trimIndent(),
                "iter/sources/once.rs" to
                    """
                    use crate::iter::Iterator;
                    pub struct Once<T>(Option<T>);
                    pub fn once<T>(value: T) -> Once<T> { Once(Some(value)) }
                    impl<T> Iterator for Once<T> {
                        type Item = T;
                        fn next(&mut self) -> Option<T> { self.0.take() }
                    }
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::{Iterator, TrustedLen};
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    impl<I: Iterator> IntoIterator for I {
                        type Item = I::Item;
                        type IntoIter = I;
                        fn into_iter(self) -> I { self }
                    }
                    pub trait Extend<A> {
                        fn extend<T: IntoIterator<Item = A>>(&mut self, iter: T);
                        fn extend_one(&mut self, item: A) {
                            self.extend(Some(item));
                        }
                    }
                    fn default_extend<ExtendT, I, T>(collection: &mut ExtendT, iter: I)
                    where
                        ExtendT: Extend<T>,
                        I: IntoIterator<Item = T>,
                    {
                        trait SpecExtend<I> {
                            fn extend(&mut self, iter: I);
                        }
                        impl<ExtendT, I, T> SpecExtend<I> for ExtendT
                        where
                            ExtendT: Extend<T>,
                            I: TrustedLen<Item = T>,
                        {
                            fn extend(&mut self, mut iter: I) {
                                let _ = iter.next();
                            }
                        }
                        collection.extend(iter.into_iter());
                    }
                    """.trimIndent(),
                "iter/adapters/mod.rs" to
                    """
                    use crate::iter::Iterator;
                    use crate::ops::{ControlFlow, Try};
                    pub struct GenericShunt<'a, I, R> {
                        iter: I,
                        residual: &'a mut Option<R>,
                    }
                    impl<I, R> Iterator for GenericShunt<'_, I, R>
                    where
                        I: Iterator<Item: Try<Residual = R>>,
                    {
                        type Item = <I::Item as Try>::Output;
                        fn next(&mut self) -> Option<Self::Item> { None }
                        fn try_fold<B, F, T>(&mut self, init: B, mut f: F) -> T
                        where
                            F: FnMut(B, Self::Item) -> T,
                            T: Try<Output = B>,
                        {
                            self.iter.try_fold(init, |acc, x| match Try::branch(x) {
                                ControlFlow::Continue(x) => ControlFlow::from_try(f(acc, x)),
                                ControlFlow::Break(r) => {
                                    *self.residual = Some(r);
                                    ControlFlow::Break(try { acc })
                                }
                            });
                            T::from_output(init)
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/flatten.rs" to
                    """
                    use crate::iter::{DoubleEndedIterator, IntoIterator, Iterator};
                    pub struct FlattenCompat<I, U> {
                        iter: I,
                        front: Option<U>,
                    }
                    pub struct FlatMap<I, U: IntoIterator, F> {
                        inner: FlattenCompat<I, U::IntoIter>,
                        f: F,
                    }
                    impl<I: DoubleEndedIterator, U, F> DoubleEndedIterator for FlatMap<I, U, F>
                    where
                        F: FnMut(I::Item) -> U,
                        U: IntoIterator<IntoIter: DoubleEndedIterator>,
                    {
                        fn next_back(&mut self) -> Option<U::Item> {
                            None
                        }
                    }
                    pub struct Flatten<I: Iterator<Item: IntoIterator>> {
                        inner: FlattenCompat<I, <I::Item as IntoIterator>::IntoIter>,
                    }
                    impl<I, U> Iterator for Flatten<I>
                    where
                        I: Iterator<Item: IntoIterator<IntoIter = U, Item = U::Item>>,
                        U: Iterator,
                    {
                        type Item = U::Item;
                        fn next(&mut self) -> Option<U::Item> { None }
                    }
                    """.trimIndent(),
                "array/iter/iter_inner.rs" to
                    """
                    use crate::mem::MaybeUninit;
                    trait PartialDrop {
                        unsafe fn partial_drop(&mut self, len: usize);
                    }
                    impl<T> PartialDrop for [MaybeUninit<T>] {
                        unsafe fn partial_drop(&mut self, _len: usize) {
                            unsafe { self.assume_init_drop(); }
                        }
                    }
                    pub struct PolymorphicIter<DATA: ?Sized>
                    where
                        DATA: PartialDrop,
                    {
                        data: DATA,
                    }
                    impl<DATA: ?Sized> Drop for PolymorphicIter<DATA>
                    where
                        DATA: PartialDrop,
                    {
                        fn drop(&mut self) {
                            unsafe { self.data.partial_drop(0); }
                        }
                    }
                    impl<T, const N: usize> PolymorphicIter<[MaybeUninit<T>; N]> {
                        pub fn empty() -> Self {
                            loop {}
                        }
                    }
                    trait SpecPolymorphicIterClone<const N: usize> {
                        fn spec_clone(this: &PolymorphicIter<[MaybeUninit<Self>; N]>) -> PolymorphicIter<[MaybeUninit<Self>; N]>
                        where
                            Self: Sized;
                    }
                    impl<T: Clone, const N: usize> SpecPolymorphicIterClone<N> for T {
                        default fn spec_clone(this: &PolymorphicIter<[MaybeUninit<Self>; N]>) -> PolymorphicIter<[MaybeUninit<Self>; N]> {
                            let new = PolymorphicIter::<[MaybeUninit<T>; N]>::empty();
                            let _ = this;
                            new
                        }
                    }
                    impl<T: Copy, const N: usize> SpecPolymorphicIterClone<N> for T {
                        fn spec_clone(this: &PolymorphicIter<[MaybeUninit<Self>; N]>) -> PolymorphicIter<[MaybeUninit<Self>; N]> {
                            let new = PolymorphicIter::<[MaybeUninit<T>; N]>::empty();
                            let _ = this;
                            new
                        }
                    }
                    impl<T: Clone, const N: usize> Clone for PolymorphicIter<[MaybeUninit<T>; N]> {
                        fn clone(&self) -> Self {
                            SpecPolymorphicIterClone::<N>::spec_clone(self)
                        }
                    }
                    """.trimIndent(),
                "array/iter.rs" to
                    """
                    use crate::array::iter::iter_inner::PolymorphicIter;
                    use crate::iter::IntoIterator;
                    use crate::mem::MaybeUninit;
                    type InnerSized<T, const N: usize> = PolymorphicIter<[MaybeUninit<T>; N]>;
                    pub struct IntoIter<T, const N: usize> {
                        inner: InnerSized<T, N>,
                    }
                    impl<T, const N: usize> IntoIterator for [T; N] {
                        type Item = T;
                        type IntoIter = IntoIter<T, N>;
                        fn into_iter(self) -> IntoIter<T, N> {
                            IntoIter::empty()
                        }
                    }
                    impl<T, const N: usize> IntoIter<T, N> {
                        pub fn new(array: [T; N]) -> Self {
                            IntoIterator::into_iter(array)
                        }
                        pub fn empty() -> Self {
                            let inner = InnerSized::empty();
                            IntoIter { inner }
                        }
                    }
                    """.trimIndent(),
                "array/drain.rs" to
                    """
                    use crate::ptr::{NonNull, drop_in_place, from_raw_parts_mut};
                    pub struct Drain<T> {
                        ptr: NonNull<T>,
                    }
                    impl<T> Drop for Drain<T> {
                        fn drop(&mut self) {
                            let slice = unsafe { from_raw_parts_mut(self.ptr.as_ptr(), 1) };
                            unsafe { drop_in_place(NonNull::from(slice).as_ptr()); }
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val iterTraitKt = renderCore(2, "iter.traits.iterator")
        assertContains(iterTraitKt, "interface Iterator<T, Item> : IntoIterator<Item, T>")
        assertContains(iterTraitKt, "public override fun intoIter(): T = this as T")

        val collectKt = renderCore(6, "iter.traits.collect")
        assertContains(collectKt, "this.extend(once(item))")
        assertContains(collectKt, "I : TrustedLen, I : Iterator<I, T>")
        assertFalse("I.intoIter(): I = this" in collectKt, collectKt)

        val adaptersKt = renderCore(7, "iter.adapters")
        assertContains(adaptersKt, "ControlFlow.fromTry(f(acc, x1), branchTFn, fromResidualTFn)")
        assertFalse("import $coreNs.ops.trytrait.branch" in adaptersKt, adaptersKt)

        val flattenKt = renderCore(8, "iter.adapters.flatten")
        assertContains(flattenKt, "public var inner: FlattenCompat<I, IntoIter>")
        assertContains(flattenKt, "Flatten<I, ItemI, U>.next()")
        assertContains(flattenKt, "IntoIter : DoubleEndedIterator<*, ItemU>")
        assertFalse("DoubleEndedIterator<*, Item>" in flattenKt, flattenKt)

        val iterInnerKt = renderCore(9, "array.iter.iterinner")
        assertContains(iterInnerKt, "import $coreNs.mem.maybeuninit.assumeInitDrop")
        assertContains(iterInnerKt, "PolymorphicIter.empty<T>(n)")
        assertContains(iterInnerKt, "specPolymorphicIterCloneSpecCloneT(this, n)")
        assertFalse("PolymorphicIter.empty<MutableList<MaybeUninit<T>>>" in iterInnerKt, iterInnerKt)

        val arrayIterKt = renderCore(10, "array.iter")
        assertContains(arrayIterKt, "array.intoIterFromTArrayn(n)")
        assertContains(arrayIterKt, "PolymorphicIter.empty<T>(n)")

        val drainKt = renderCore(11, "array.drain")
        assertContains(drainKt, "dropInPlace(NonNull.from(slice).asPtr())")
    }

    @Test
    fun wave34DrainDropInPlaceIfSliceIterReadElemRefIterInnerIndexRangeAndWitnessApitImplIterTryMapAndOptionSliceMethodsLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ptr/mod.rs" to
                    """
                    pub unsafe fn read<T>(_src: *const T) -> T { loop {} }
                    pub unsafe fn drop_in_place<T: ?Sized>(_to_drop: *mut T) {}
                    """.trimIndent(),
                "ops/control_flow.rs" to
                    """
                    pub enum ControlFlow<B, C = ()> {
                        Continue(C),
                        Break(B),
                    }
                    """.trimIndent(),
                "ops/try_trait.rs" to
                    """
                    use crate::ops::ControlFlow;
                    pub trait FromResidual<R = <Self as Try>::Residual> {
                        fn from_residual(residual: R) -> Self;
                    }
                    pub trait Try: FromResidual {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    pub trait Residual<O>: Sized {
                        type TryType: Try<Output = O, Residual = Self>;
                    }
                    pub type ChangeOutputType<T, V> = <<T as Try>::Residual as Residual<V>>::TryType;
                    pub struct NeverShortCircuit<T>(pub T);
                    impl<T> NeverShortCircuit<T> {
                        pub fn wrap_mut_1<A>(mut f: impl FnMut(A) -> T) -> impl FnMut(A) -> NeverShortCircuit<T> {
                            move |a| NeverShortCircuit(f(a))
                        }
                    }
                    """.trimIndent(),
                "ops/index_range.rs" to
                    """
                    #[derive(Clone)]
                    pub struct IndexRange {
                        start: usize,
                        end: usize,
                    }
                    impl IndexRange {
                        pub fn start(&self) -> usize { self.start }
                        pub fn end(&self) -> usize { self.end }
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                    }
                    """.trimIndent(),
                "array/drain.rs" to
                    """
                    use crate::mem::ManuallyDrop;
                    use crate::ptr::{NonNull, drop_in_place, from_raw_parts_mut};
                    pub struct Drain<'l, 'f, T, F> {
                        ptr: NonNull<T>,
                        f: &'f mut F,
                    }
                    impl<'l, 'f, T, U, F: FnMut(T) -> U> Drain<'l, 'f, T, F> {
                        pub unsafe fn new<const N: usize>(_array: &'l mut ManuallyDrop<[T; N]>, _f: &'f mut F) -> Self {
                            loop {}
                        }
                    }
                    impl<T, U, F: FnMut(T) -> U> FnMut<(usize,)> for &mut Drain<'_, '_, T, F> {
                        extern "rust-call" fn call_mut(&mut self, (_idx,): (usize,)) -> U {
                            loop {}
                        }
                    }
                    impl<T, F> Drop for Drain<'_, '_, T, F> {
                        fn drop(&mut self) {
                            let slice = if true {
                                from_raw_parts_mut::<[T]>(self.ptr.as_ptr(), 1)
                            } else {
                                unsafe { from_raw_parts_mut::<[T]>(self.ptr.as_ptr(), 2) }
                            };
                            unsafe { drop_in_place(slice) }
                        }
                    }
                    """.trimIndent(),
                "array/iter.rs" to
                    """
                    use crate::ptr::read;
                    pub struct IntoIter<T, const N: usize> {
                        data: [T; N],
                    }
                    impl<T, const N: usize> IntoIter<T, N> {
                        pub fn as_mut_slice(&mut self) -> &mut [T] { &mut self.data }
                        pub unsafe fn get_elem(&mut self, idx: usize) -> T {
                            let elem_ref = unsafe { self.as_mut_slice().get_unchecked_mut(idx) };
                            unsafe { read(elem_ref) }
                        }
                    }
                    """.trimIndent(),
                "array/iter/iter_inner.rs" to
                    """
                    use crate::mem::MaybeUninit;
                    use crate::ops::IndexRange;
                    trait PartialDrop {
                        unsafe fn partial_drop(&mut self, alive: IndexRange);
                    }
                    impl<T> PartialDrop for [MaybeUninit<T>] {
                        unsafe fn partial_drop(&mut self, alive: IndexRange) {
                            unsafe { self.get_unchecked_mut(alive).assume_init_drop(); }
                        }
                    }
                    pub struct PolymorphicIter<DATA: ?Sized>
                    where
                        DATA: PartialDrop,
                    {
                        alive: IndexRange,
                        data: DATA,
                    }
                    impl<DATA: ?Sized> Drop for PolymorphicIter<DATA>
                    where
                        DATA: PartialDrop,
                    {
                        fn drop(&mut self) {
                            unsafe { self.data.partial_drop(self.alive.clone()) }
                        }
                    }
                    impl<T> PolymorphicIter<[MaybeUninit<T>]> {
                        pub fn as_slice(&self) -> &[T] {
                            unsafe { self.data.get_unchecked(self.alive.clone()).assume_init_ref() }
                        }
                    }
                    """.trimIndent(),
                "array/mod.rs" to
                    """
                    use crate::array::drain::Drain;
                    use crate::iter::Iterator;
                    use crate::mem::ManuallyDrop;
                    use crate::ops::{ChangeOutputType, NeverShortCircuit, Residual, Try};
                    pub struct TryFromSliceError(());
                    pub fn iter_next_chunk<T, const N: usize>(iter: &mut impl Iterator<Item = T>) -> Option<T> {
                        iter.next()
                    }
                    pub fn call_chunk<I: Iterator<Item = i32>>(it: &mut I) -> Option<i32> {
                        iter_next_chunk::<i32, 4>(it)
                    }
                    pub fn try_from_fn<F, const N: usize, R>(mut cb: F) -> ChangeOutputType<R, [R::Output; N]>
                    where
                        F: FnMut(usize) -> R,
                        R: Try<Residual: Residual<[R::Output; N]>>,
                    {
                        match cb(0).branch() {
                            ControlFlow::Break(r) => FromResidual::from_residual(r),
                            ControlFlow::Continue(_) => Try::from_output(loop {}),
                        }
                    }
                    impl<T, const N: usize> [T; N] {
                        pub fn map<F, U>(self, f: F) -> [U; N]
                        where
                            F: FnMut(T) -> U,
                        {
                            self.try_map(NeverShortCircuit::wrap_mut_1(f)).0
                        }
                        pub fn try_map<R>(self, mut f: impl FnMut(T) -> R) -> ChangeOutputType<R, [R::Output; N]>
                        where
                            R: Try<Residual: Residual<[R::Output; N]>>,
                        {
                            let mut me = ManuallyDrop::new(self);
                            let mut f = unsafe { Drain::new(&mut me, &mut f) };
                            try_from_fn(&mut f)
                        }
                        pub fn split_ref<const M: usize>(&self) -> (&[T; M], &[T]) {
                            self.split_first_chunk::<M>().unwrap()
                        }
                    }
                    impl<'a, T, const N: usize> TryFrom<&'a [T]> for &'a [T; N] {
                        type Error = TryFromSliceError;
                        fn try_from(slice: &'a [T]) -> Result<&'a [T; N], TryFromSliceError> {
                            slice.as_array().ok_or(TryFromSliceError(()))
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val drainKt = renderCore(5, "array.drain")
        assertContains(drainKt, "dropInPlace(NonNull.from(slice).asPtr())")

        val arrayIterKt = renderCore(6, "array.iter")
        assertContains(arrayIterKt, "read<T>(NonNull.from(elemRef).asPtr().asConstPtr())")

        val iterInnerKt = renderCore(7, "array.iter.iterinner")
        assertContains(iterInnerKt, "partialDropDataFn(this.data, this.alive.clone())")
        assertContains(iterInnerKt, "this.getUncheckedMut(alive.start() until alive.end())")
        assertContains(iterInnerKt, "idxRange.start() until idxRange.end()")

        val arrayModKt = renderCore(8, "array")
        assertContains(arrayModKt, "public fun <T, ImplI : Iterator<*, T>> iterNextChunk(iter: ImplI")
        assertContains(arrayModKt, "iterNextChunk<Int, _>(it, 4u.toUsize())")
        assertContains(arrayModKt, "{ fnArg0 -> f1.callMut(fnArg0) }")
        assertContains(arrayModKt, "NeverShortCircuit.fromOutput")
        assertContains(arrayModKt, ").value")
        assertFalse(").first" in arrayModKt, arrayModKt)
        assertFalse(".unwrap()" in arrayModKt, arrayModKt)
        assertFalse(".okOr(" in arrayModKt, arrayModKt)
    }

    @Test
    fun wave35DoubleEndedThisCastFlattenBlanketDefaultTryBlockResidualBoundNeverShortCircuitAndIteratorControlFlowSpecIterEqGuardOrdMaxLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/control_flow.rs" to
                    """
                    pub enum ControlFlow<B, C = ()> { Continue(C), Break(B) }
                    """.trimIndent(),
                "ops/try_trait.rs" to
                    """
                    use crate::ops::control_flow::ControlFlow;
                    pub trait FromResidual<R = <Self as Try>::Residual> {
                        fn from_residual(residual: R) -> Self;
                    }
                    pub trait Try: FromResidual {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    pub trait Residual<O>: FromResidual<Self> {
                        type TryType: Try<Output = O, Residual = Self>;
                    }
                    pub type ChangeOutputType<T, V> = <<T as Try>::Residual as Residual<V>>::TryType;
                    pub struct NeverShortCircuit<T>(pub T);
                    impl<T> NeverShortCircuit<T> {
                        pub fn wrap_mut_1<A>(mut f: impl FnMut(A) -> T) -> impl FnMut(A) -> NeverShortCircuit<T> {
                            move |a| NeverShortCircuit(f(a))
                        }
                    }
                    """.trimIndent(),
                "cmp.rs" to
                    """
                    pub enum Ordering { Less, Equal, Greater }
                    pub trait Ord {
                        fn max(self, other: Self) -> Self;
                        fn min(self, other: Self) -> Self;
                    }
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    """.trimIndent(),
                "iter/traits/exact_size.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait ExactSizeIterator: Iterator {
                        fn len(&self) -> usize;
                    }
                    """.trimIndent(),
                "iter/traits/double_ended.rs" to
                    """
                    use crate::array::iter_next_chunk_back;
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::try_trait::Try;
                    pub trait DoubleEndedIterator: Iterator {
                        fn next_back(&mut self) -> Option<Self::Item>;
                        fn next_chunk_back<const N: usize>(&mut self) -> Option<Self::Item>
                        where
                            Self: Sized,
                        {
                            iter_next_chunk_back(self)
                        }
                        fn try_rfold<B, F, R>(&mut self, init: B, f: F) -> R
                        where
                            Self: Sized,
                            F: FnMut(B, Self::Item) -> R,
                            R: Try<Output = B>,
                        {
                            R::from_output(init)
                        }
                    }
                    """.trimIndent(),
                "array/mod.rs" to
                    """
                    use crate::iter::traits::double_ended::DoubleEndedIterator;
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::control_flow::ControlFlow;
                    use crate::ops::try_trait::{ChangeOutputType, FromResidual, NeverShortCircuit, Residual, Try};
                    pub fn iter_next_chunk<T, const N: usize>(iter: &mut impl Iterator<Item = T>) -> Option<T> {
                        iter.next()
                    }
                    pub fn iter_next_chunk_back<T, const N: usize>(iter: &mut impl DoubleEndedIterator<Item = T>) -> Option<T> {
                        iter.next_back()
                    }
                    pub fn try_from_fn<F, const N: usize, R>(mut cb: F) -> ChangeOutputType<R, [R::Output; N]>
                    where
                        F: FnMut(usize) -> R,
                        R: Try<Residual: Residual<[R::Output; N]>>,
                    {
                        match cb(0).branch() {
                            ControlFlow::Break(r) => FromResidual::from_residual(r),
                            ControlFlow::Continue(_) => Try::from_output(loop {}),
                        }
                    }
                    pub fn from_fn<T, const N: usize, F>(cb: F) -> [T; N]
                    where
                        F: FnMut(usize) -> T,
                    {
                        try_from_fn(NeverShortCircuit::wrap_mut_1(cb)).0
                    }
                    impl<T, const N: usize> [T; N] {
                        pub fn map<F, U>(self, f: F) -> [U; N]
                        where
                            F: FnMut(T) -> U,
                        {
                            self.try_map(NeverShortCircuit::wrap_mut_1(f)).0
                        }
                        pub fn try_map<R>(self, mut f: impl FnMut(T) -> R) -> ChangeOutputType<R, [R::Output; N]>
                        where
                            R: Try<Residual: Residual<[R::Output; N]>>,
                        {
                            let _ = f;
                            loop {}
                        }
                        pub fn as_arr_ref(slice: &[T]) -> Option<&[T; N]> {
                            slice.as_array()
                        }
                        pub fn split_first_ref<const M: usize>(&self) -> (&[T; M], &[T]) {
                            self.split_first_chunk::<M>().unwrap()
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/flatten.rs" to
                    """
                    use crate::iter::traits::collect::IntoIterator;
                    use crate::iter::traits::iterator::Iterator;
                    pub trait ConstSizeIntoIterator: IntoIterator {
                        fn size() -> Option<usize>;
                    }
                    impl<T: IntoIterator> ConstSizeIntoIterator for T {
                        default fn size() -> Option<usize> {
                            None
                        }
                    }
                    pub struct FlattenCompat<I, U> {
                        iter: I,
                        frontiter: Option<U>,
                    }
                    impl<I, U> FlattenCompat<I, U>
                    where
                        I: Iterator,
                        I::Item: IntoIterator<IntoIter = U, Item = U::Item>,
                        U: Iterator,
                    {
                        pub fn size_hint(&self) -> (usize, Option<usize>) {
                            let (flo, fhi) = self.frontiter.as_ref().map_or((0, Some(0)), U::size_hint);
                            if let Some(fixed_size) = <I::Item as ConstSizeIntoIterator>::size() {
                                let (lower, upper) = self.iter.size_hint();
                                let lower = lower.saturating_mul(fixed_size).saturating_add(flo);
                                let upper = try { fhi?.checked_add(fixed_size.checked_mul(upper?)?)? };
                                return (lower, upper);
                            }
                            (flo, None)
                        }
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    use crate::array::iter_next_chunk;
                    use crate::cmp::{Ord, Ordering};
                    use crate::iter::traits::double_ended::DoubleEndedIterator;
                    use crate::iter::traits::exact_size::ExactSizeIterator;
                    use crate::ops::control_flow::ControlFlow;
                    use crate::ops::try_trait::{ChangeOutputType, Residual, Try};
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                        fn size_hint(&self) -> (usize, Option<usize>) { (0, None) }
                        fn try_fold<B, F, R>(&mut self, mut init: B, mut f: F) -> R
                        where
                            Self: Sized,
                            F: FnMut(B, Self::Item) -> R,
                            R: Try<Output = B>,
                        {
                            if let Some(x) = self.next() {
                                init = f(init, x)?;
                            }
                            R::from_output(init)
                        }
                        fn try_for_each<F, R>(&mut self, f: F) -> R
                        where
                            Self: Sized,
                            F: FnMut(Self::Item) -> R,
                            R: Try<Output = ()>,
                        {
                            R::from_output(())
                        }
                        fn reduce<F>(mut self, f: F) -> Option<Self::Item>
                        where
                            Self: Sized,
                            F: FnMut(Self::Item, Self::Item) -> Self::Item,
                        {
                            let first = self.next()?;
                            Some(first)
                        }
                        fn all<F>(&mut self, f: F) -> bool
                        where
                            Self: Sized,
                            F: FnMut(Self::Item) -> bool,
                        {
                            fn check<T>(mut f: impl FnMut(T) -> bool) -> impl FnMut((), T) -> ControlFlow<()> {
                                move |(), x| if f(x) { ControlFlow::Continue(()) } else { ControlFlow::Break(()) }
                            }
                            self.try_fold((), check(f)) == ControlFlow::Continue(())
                        }
                        fn rposition<P>(&mut self, predicate: P) -> Option<usize>
                        where
                            P: FnMut(Self::Item) -> bool,
                            Self: Sized + ExactSizeIterator + DoubleEndedIterator,
                        {
                            fn check<T>(mut predicate: impl FnMut(T) -> bool) -> impl FnMut(usize, T) -> ControlFlow<usize, usize> {
                                move |mut i, x| {
                                    i -= 1;
                                    if predicate(x) { ControlFlow::Break(i) } else { ControlFlow::Continue(i) }
                                }
                            }
                            let n = self.len();
                            self.try_rfold(n, check(predicate)).break_value()
                        }
                        fn max(self) -> Option<Self::Item>
                        where
                            Self: Sized,
                            Self::Item: Ord,
                        {
                            self.reduce(Ord::max)
                        }
                        fn min(self) -> Option<Self::Item>
                        where
                            Self: Sized,
                            Self::Item: Ord,
                        {
                            self.reduce(Ord::min)
                        }
                        fn pick_chunk_fn<const N: usize>(&mut self, flag: bool) -> Option<Self::Item>
                        where
                            Self: Sized,
                        {
                            let f = if flag { iter_next_chunk::<Self::Item, N> } else { iter_next_chunk::<Self::Item, N> };
                            f(self)
                        }
                    }
                    trait SpecIterEq<B: Iterator>: Iterator {
                        fn spec_iter_eq<F>(self, b: B, f: F) -> bool
                        where
                            F: FnMut(Self::Item, <B as Iterator>::Item) -> ControlFlow<()>;
                    }
                    pub fn check_hint_eq<A: Iterator, B: Iterator>(a: A, b: B) -> bool {
                        match (a.size_hint(), b.size_hint()) {
                            ((_, Some(a)), (_, Some(b))) if a == b => true,
                            _ => false,
                        }
                    }
                    pub fn iter_compare<A, B, F, T>(mut a: A, mut b: B, f: F) -> ControlFlow<T, Ordering>
                    where
                        A: Iterator,
                        B: Iterator,
                        F: FnMut(A::Item, B::Item) -> ControlFlow<T>,
                    {
                        fn compare<B, X, T>(
                            b: &mut B,
                            mut f: impl FnMut(X, B::Item) -> ControlFlow<T>,
                        ) -> impl FnMut(X) -> ControlFlow<ControlFlow<T, Ordering>>
                        where
                            B: Iterator,
                        {
                            move |x| match b.next() {
                                None => ControlFlow::Break(ControlFlow::Continue(Ordering::Greater)),
                                Some(y) => f(x, y).map_break(ControlFlow::Break),
                            }
                        }
                        match a.try_for_each(compare(&mut b, f)) {
                            ControlFlow::Continue(()) => ControlFlow::Continue(Ordering::Equal),
                            ControlFlow::Break(x) => x,
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val doubleEndedKt = renderCore(5, "iter.traits.doubleended")
        assertContains(doubleEndedKt, "iterNextChunkBack((this as T), n)")

        val arrayKt = renderCore(6, "array")
        assertFalse("ops.trytrait.Residual<" in arrayKt, arrayKt)
        assertContains(arrayKt, "{ wArg0: List<T> -> NeverShortCircuit.fromOutput(wArg0) }")
        assertContains(arrayKt, "{ wArg0: NeverShortCircuitResidual -> NeverShortCircuit.fromResidual<List<T>>(wArg0) }")
        assertContains(arrayKt, "{ wArg0: List<U> -> NeverShortCircuit.fromOutput(wArg0) }")
        assertContains(arrayKt, "{ wArg0: NeverShortCircuitResidual -> NeverShortCircuit.fromResidual<List<U>>(wArg0) }")
        assertContains(arrayKt, "import $coreNs.slice.asArray")
        assertContains(arrayKt, "import $coreNs.slice.splitFirstChunk")

        val flattenKt = renderCore(7, "iter.adapters.flatten")
        assertContains(flattenKt, "sizeItemIFn: () -> Usize? = { null }")
        assertContains(flattenKt, "run tryBlock")
        assertContains(flattenKt, "?: return@tryBlock")
        assertFalse("is Result.Ok" in flattenKt, flattenKt)

        val iterKt = renderCore(8, "iter.traits.iterator")
        assertContains(iterKt, "ControlFlow.fromOutput<Unit, Unit>(wArg0)")
        assertContains(iterKt, "ControlFlow.fromOutput<Usize, Usize>(wArg0)")
        assertContains(iterKt, "ControlFlow.fromOutput<ControlFlow<T, Ordering>, Unit>(wArg0)")
        assertContains(iterKt, "(this as ExactSizeIterator<T, Item>).len()")
        assertContains(iterKt, "(this as DoubleEndedIterator<T, Item>).tryRfold(")
        assertContains(iterKt, "this.reduce({ a, b -> max(a, b) })")
        assertContains(iterKt, "this.reduce({ a, b -> min(a, b) })")
        assertContains(iterKt, "iterNextChunk<Item, _>(")
        assertContains(iterKt, "matchVal.first.second == matchVal.second.second")
        assertFalse("Item, T : SpecIterEq<B, T, Item>, Item" in iterKt, iterKt)
        assertContains(iterKt, "interface SpecIterEq<B : Iterator<*, ItemB>, ItemB, T : SpecIterEq<B, ItemB, T, Item>, Item>")
        assertContains(iterKt, "specIterEq(b: B, f: (Item, ItemB) -> ControlFlow<Unit, Unit>): Boolean")
    }

    @Test
    fun wave36LocalFnImplTraitUnifyIterTryFoldFlattenIntoIterBoundsTryFindCheckTryReduceSumProductSpecIterEqStepBySetupAndRepeatNNextLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "clone.rs" to
                    """
                    pub trait Clone: Sized {
                        fn clone(&self) -> Self;
                    }
                    """.trimIndent(),
                "ops/control_flow.rs" to
                    """
                    pub enum ControlFlow<B, C = ()> { Continue(C), Break(B) }
                    """.trimIndent(),
                "ops/try_trait.rs" to
                    """
                    use crate::ops::control_flow::ControlFlow;
                    pub trait FromResidual<R = <Self as Try>::Residual> {
                        fn from_residual(residual: R) -> Self;
                    }
                    pub trait Try: FromResidual {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    pub trait Residual<O>: FromResidual<Self> {
                        type TryType: Try<Output = O, Residual = Self>;
                    }
                    pub type ChangeOutputType<T, V> = <<T as Try>::Residual as Residual<V>>::TryType;
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    """.trimIndent(),
                "iter/traits/accum.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait Sum<A = Self>: Sized {
                        fn sum<I: Iterator<Item = A>>(iter: I) -> Self;
                    }
                    pub trait Product<A = Self>: Sized {
                        fn product<I: Iterator<Item = A>>(iter: I) -> Self;
                    }
                    """.trimIndent(),
                "iter/traits/double_ended.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::control_flow::ControlFlow;
                    use crate::ops::try_trait::Try;
                    pub trait DoubleEndedIterator: Iterator {
                        fn next_back(&mut self) -> Option<Self::Item>;
                        fn try_rfold<B, F, R>(&mut self, init: B, f: F) -> R
                        where
                            Self: Sized,
                            F: FnMut(B, Self::Item) -> R,
                            R: Try<Output = B>,
                        {
                            R::from_output(init)
                        }
                        fn rfind<P>(&mut self, predicate: P) -> Option<Self::Item>
                        where
                            Self: Sized,
                            P: FnMut(&Self::Item) -> bool,
                        {
                            fn check<T>(mut predicate: impl FnMut(&T) -> bool) -> impl FnMut((), T) -> ControlFlow<T> {
                                move |(), x| if predicate(&x) { ControlFlow::Break(x) } else { ControlFlow::Continue(()) }
                            }
                            self.try_rfold((), check(predicate)).break_value()
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/step_by.rs" to
                    """
                    pub trait SpecRangeSetup<T> {
                        fn setup(inner: T, step: usize) -> T;
                    }
                    impl<T> SpecRangeSetup<T> for T {
                        default fn setup(inner: T, _step: usize) -> T {
                            inner
                        }
                    }
                    pub struct StepBy<I> {
                        iter: I,
                        step_minus_one: usize,
                    }
                    impl<I> StepBy<I> {
                        pub fn new(iter: I, step: usize) -> StepBy<I> {
                            let iter = <I as SpecRangeSetup<I>>::setup(iter, step);
                            StepBy { iter, step_minus_one: step - 1 }
                        }
                    }
                    """.trimIndent(),
                "iter/sources/repeat_n.rs" to
                    """
                    use crate::clone::Clone;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct RepeatN<A> {
                        pub value: Option<A>,
                    }
                    pub fn repeat_n<T: Clone>(element: T, _count: usize) -> RepeatN<T> {
                        RepeatN { value: Some(element) }
                    }
                    impl<A: Clone> Iterator for RepeatN<A> {
                        type Item = A;
                        fn next(&mut self) -> Option<A> {
                            self.value.as_ref().map(Clone::clone)
                        }
                    }
                    """.trimIndent(),
                "array/mod.rs" to
                    """
                    use crate::clone::Clone;
                    use crate::iter::sources::repeat_n::repeat_n;
                    use crate::ops::control_flow::ControlFlow;
                    use crate::ops::try_trait::Try;
                    pub fn repeat_item<T: Clone>(val: T) -> T {
                        let mut iter = repeat_n(val, 1);
                        iter.next().unwrap()
                    }
                    pub fn try_erased<R: Try>(mut cb: impl FnMut() -> R) -> ControlFlow<R::Residual> {
                        let _item = cb().branch()?;
                        ControlFlow::Continue(())
                    }
                    """.trimIndent(),
                "iter/adapters/flatten.rs" to
                    """
                    use crate::iter::traits::collect::IntoIterator;
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::control_flow::ControlFlow;
                    use crate::ops::try_trait::Try;
                    pub struct FlattenCompat<I, U> {
                        iter: I,
                        frontiter: Option<U>,
                    }
                    impl<I, U> FlattenCompat<I, U>
                    where
                        I: Iterator<Item: IntoIterator<IntoIter = U>>,
                    {
                        fn iter_fold<Acc, Fold>(self, mut acc: Acc, mut fold: Fold) -> Acc
                        where
                            Fold: FnMut(Acc, U) -> Acc,
                        {
                            fn flatten<T: IntoIterator, Acc>(
                                mut fold: impl FnMut(Acc, T::IntoIter) -> Acc,
                            ) -> impl FnMut(Acc, T) -> Acc {
                                move |acc, iter| fold(acc, iter.into_iter())
                            }
                            self.iter.fold(acc, flatten(fold))
                        }
                        fn iter_try_fold<Acc, Fold, R>(&mut self, mut acc: Acc, mut fold: Fold) -> R
                        where
                            Fold: FnMut(Acc, U) -> R,
                            R: Try<Output = Acc>,
                        {
                            if let Some(u) = self.frontiter.take() {
                                acc = fold(acc, u)?;
                            }
                            R::from_output(acc)
                        }
                    }
                    impl<I, U> FlattenCompat<I, U>
                    where
                        I: Iterator,
                        I::Item: IntoIterator<IntoIter = U, Item = U::Item>,
                        U: Iterator,
                    {
                        pub fn advance_by(&mut self, n: usize) -> Result<(), usize> {
                            fn advance<U: Iterator>(n: usize, iter: U) -> ControlFlow<(), usize> {
                                ControlFlow::Continue(n)
                            }
                            match self.iter_try_fold(n, advance) {
                                ControlFlow::Continue(rem) => Err(rem),
                                ControlFlow::Break(()) => Ok(()),
                            }
                        }
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    use crate::iter::traits::accum::{Product, Sum};
                    use crate::iter::traits::collect::IntoIterator;
                    use crate::ops::control_flow::ControlFlow;
                    use crate::ops::try_trait::{ChangeOutputType, FromResidual, Residual, Try};
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                        fn fold<B, F>(mut self, init: B, mut f: F) -> B
                        where
                            Self: Sized,
                            F: FnMut(B, Self::Item) -> B,
                        {
                            init
                        }
                        fn try_fold<B, F, R>(&mut self, mut init: B, mut f: F) -> R
                        where
                            Self: Sized,
                            F: FnMut(B, Self::Item) -> R,
                            R: Try<Output = B>,
                        {
                            if let Some(x) = self.next() {
                                init = f(init, x)?;
                            }
                            R::from_output(init)
                        }
                        fn try_reduce<F, R>(&mut self, f: F) -> ChangeOutputType<R, Option<Self::Item>>
                        where
                            Self: Sized,
                            F: FnMut(Self::Item, Self::Item) -> R,
                            R: Try<Output = Self::Item>,
                            R::Residual: Residual<Option<Self::Item>>,
                        {
                            let first = match self.next() {
                                Some(i) => i,
                                None => return Try::from_output(None),
                            };
                            match self.try_fold(first, f).branch() {
                                ControlFlow::Break(r) => FromResidual::from_residual(r),
                                ControlFlow::Continue(i) => Try::from_output(Some(i)),
                            }
                        }
                        fn try_find<F, R>(&mut self, f: F) -> ChangeOutputType<R, Option<Self::Item>>
                        where
                            Self: Sized,
                            F: FnMut(&Self::Item) -> R,
                            R: Try<Output = bool>,
                            R::Residual: Residual<Option<Self::Item>>,
                        {
                            #[inline]
                            fn check<I, V, R>(
                                mut f: impl FnMut(&I) -> V,
                            ) -> impl FnMut((), I) -> ControlFlow<ChangeOutputType<V, Option<I>>>
                            where
                                V: Try<Output = bool, Residual = R>,
                                R: Residual<Option<I>>,
                            {
                                move |(), x| match f(&x).branch() {
                                    ControlFlow::Continue(false) => ControlFlow::Continue(()),
                                    ControlFlow::Continue(true) => ControlFlow::Break(Try::from_output(Some(x))),
                                    ControlFlow::Break(r) => ControlFlow::Break(FromResidual::from_residual(r)),
                                }
                            }
                            match self.try_fold((), check(f)) {
                                ControlFlow::Break(x) => x,
                                ControlFlow::Continue(()) => Try::from_output(None),
                            }
                        }
                        fn sum<S>(self) -> S
                        where
                            Self: Sized,
                            S: Sum<Self::Item>,
                        {
                            Sum::sum(self)
                        }
                        fn product<P>(self) -> P
                        where
                            Self: Sized,
                            P: Product<Self::Item>,
                        {
                            Product::product(self)
                        }
                        fn eq_by<I, F>(self, other: I, eq: F) -> bool
                        where
                            Self: Sized,
                            I: IntoIterator,
                            F: FnMut(Self::Item, I::Item) -> bool,
                        {
                            self.spec_iter_eq(other.into_iter())
                        }
                    }
                    trait SpecIterEq<B: Iterator>: Iterator {
                        fn spec_iter_eq(self, b: B) -> bool;
                    }
                    impl<A: Iterator, B: Iterator> SpecIterEq<B> for A {
                        fn spec_iter_eq(self, _b: B) -> bool { true }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val doubleEndedKt = renderCore(5, "iter.traits.doubleended")
        assertContains(doubleEndedKt, "ControlFlow.fromOutput<Item, Unit>(wArg0)")
        assertContains(doubleEndedKt, "ControlFlow.fromResidual<Item, Unit>(wArg0)")

        val stepByKt = renderCore(6, "iter.adapters.stepby")
        assertContains(stepByKt, "setupIFn: (I, Usize) -> I = { wArg0, _ -> wArg0 }")

        val arrayKt = renderCore(8, "array")
        assertContains(arrayKt, "import $coreNs.iter.sources.repeatn.next")
        assertContains(arrayKt, "is ControlFlow.Continue -> tryResult.cfContinueValue()")

        val flattenKt = renderCore(9, "iter.adapters.flatten")
        assertContains(flattenKt, "ItemI : IntoIterator<ItemU, U>")
        assertContains(flattenKt, "U : Iterator<*, ItemU>")
        assertContains(flattenKt, "ControlFlow.fromOutput<Unit, Usize>(wArg0)")
        assertContains(flattenKt, "ControlFlow.fromResidual<Unit, Usize>(wArg0)")

        val iterKt = renderCore(10, "iter.traits.iterator")
        assertContains(iterKt, "this.tryFold(first, f, fromOutputRFn, fromResidualRFn).branch()")
        assertContains(iterKt, "fromOutputTryTypeFn: (I?) -> TryType")
        assertContains(iterKt, "fromResidualTryTypeFn: (R) -> TryType")
        assertContains(iterKt, "sumSFn(")
        assertContains(iterKt, "productPFn(")
        assertContains(iterKt, "(this as T).specIterEq(")
    }

    @Test
    fun wave37PinAsMutAttachmentFlattenTransparentWhereAndRefFoldWitnessCollectFromIterAndConditionalIteratorAdaptersLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/deref.rs" to
                    """
                    pub trait Deref { type Target: ?Sized; fn deref(&self) -> &Self::Target; }
                    pub trait DerefMut: Deref { fn deref_mut(&mut self) -> &mut Self::Target; }
                    """.trimIndent(),
                "pin.rs" to
                    """
                    use crate::ops::deref::DerefMut;
                    pub struct Pin<Ptr> { pub pointer: Ptr }
                    impl<Ptr: DerefMut> Pin<Ptr> {
                        pub fn as_mut(&mut self) -> Pin<&mut Ptr::Target> { loop {} }
                    }
                    """.trimIndent(),
                "ops/coroutine.rs" to
                    """
                    use crate::pin::Pin;
                    pub trait Coroutine<R = ()> {
                        fn resume(self: Pin<&mut Self>, arg: R);
                    }
                    pub fn step<G: Coroutine<()>>(mut g: Pin<&mut G>) {
                        g.as_mut().resume(());
                    }
                    """.trimIndent(),
                "ops/control_flow.rs" to
                    """
                    pub enum ControlFlow<B, C = ()> { Continue(C), Break(B) }
                    """.trimIndent(),
                "ops/try_trait.rs" to
                    """
                    use crate::ops::control_flow::ControlFlow;
                    pub trait FromResidual<R = <Self as Try>::Residual> {
                        fn from_residual(residual: R) -> Self;
                    }
                    pub trait Try: FromResidual {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    pub trait FromIterator<A>: Sized {
                        fn from_iter<T: IntoIterator<Item = A>>(iter: T) -> Self;
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    use crate::iter::adapters::map::Map;
                    use crate::iter::adapters::take::Take;
                    use crate::iter::traits::collect::FromIterator;
                    use crate::ops::try_trait::Try;
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                        fn size_hint(&self) -> (usize, Option<usize>) { (0, None) }
                        fn take(self, n: usize) -> Take<Self> where Self: Sized { Take::new(self, n) }
                        fn map<B, F>(self, f: F) -> Map<Self, F> where Self: Sized, F: FnMut(Self::Item) -> B { Map::new(self, f) }
                        fn next_chunk<const N: usize>(&mut self) -> Option<Self::Item> where Self: Sized { self.next() }
                        fn max(self) -> Option<Self::Item> where Self: Sized { self.next() }
                        fn try_fold<B, F, R>(&mut self, mut init: B, mut f: F) -> R
                        where
                            Self: Sized,
                            F: FnMut(B, Self::Item) -> R,
                            R: Try<Output = B>,
                        {
                            if let Some(x) = self.next() {
                                init = f(init, x)?;
                            }
                            R::from_output(init)
                        }
                        fn collect<B: FromIterator<Self::Item>>(self) -> B where Self: Sized {
                            FromIterator::from_iter(self)
                        }
                        fn map_then_max<B, F>(self, f: F) -> Option<B>
                        where
                            Self: Sized,
                            F: FnMut(Self::Item) -> B,
                        {
                            self.map(f).max()
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/map.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Map<I, F> { iter: I, f: F }
                    impl<I, F> Map<I, F> {
                        pub fn new(iter: I, f: F) -> Map<I, F> { Map { iter, f } }
                    }
                    impl<B, I: Iterator, F> Iterator for Map<I, F>
                    where
                        F: FnMut(I::Item) -> B,
                    {
                        type Item = B;
                        fn next(&mut self) -> Option<B> { self.iter.next().map(&mut self.f) }
                    }
                    """.trimIndent(),
                "iter/adapters/take.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Take<I> { iter: I, n: usize }
                    impl<I> Take<I> {
                        pub fn new(iter: I, n: usize) -> Take<I> { Take { iter, n } }
                    }
                    impl<I: Iterator> Iterator for Take<I> {
                        type Item = I::Item;
                        fn next(&mut self) -> Option<I::Item> { self.iter.next() }
                    }
                    """.trimIndent(),
                "array/mod.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub fn iter_next_chunk<T, const N: usize>(iter: &mut impl Iterator<Item = T>) -> Option<T> {
                        iter.next()
                    }
                    impl<T: Clone, const N: usize> [T; N] {
                        pub fn copy_from(&mut self, other: &[T; N]) {
                            self.clone_from_slice(other);
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/filter.rs" to
                    """
                    use crate::array::iter_next_chunk;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Filter<I, P> { iter: I, predicate: P }
                    impl<I: Iterator, P> Iterator for Filter<I, P>
                    where
                        P: FnMut(&I::Item) -> bool,
                    {
                        type Item = I::Item;
                        fn next(&mut self) -> Option<I::Item> { self.iter.next() }
                        fn next_chunk<const N: usize>(&mut self) -> Option<I::Item> {
                            let f = iter_next_chunk::<Self::Item, N>;
                            f(self)
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/array_chunks.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct ArrayChunks<I> { iter: I }
                    impl<I: Iterator> ArrayChunks<I> {
                        pub fn take_chunk(&mut self, rem: usize) -> Option<I::Item> {
                            self.iter.by_ref().take(rem).next_chunk::<4>()
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/flatten.rs" to
                    """
                    use crate::iter::traits::collect::IntoIterator;
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::try_trait::Try;
                    pub struct FlattenCompat<I, U> { iter: I, frontiter: Option<U> }
                    #[repr(transparent)]
                    pub struct Flatten<I: Iterator<Item: IntoIterator>> {
                        inner: FlattenCompat<I, <I::Item as IntoIterator>::IntoIter>,
                    }
                    impl<I, U> Iterator for Flatten<I>
                    where
                        I: Iterator,
                        I::Item: IntoIterator<IntoIter = U, Item = U::Item>,
                        U: Iterator,
                    {
                        type Item = U::Item;
                        fn next(&mut self) -> Option<U::Item> { None }
                    }
                    impl<I> Default for Flatten<I>
                    where
                        I: Default + Iterator<Item: IntoIterator>,
                    {
                        fn default() -> Flatten<I> { loop {} }
                    }
                    impl<I, U> FlattenCompat<I, U>
                    where
                        I: Iterator,
                        I::Item: IntoIterator<IntoIter = U, Item = U::Item>,
                        U: Iterator,
                    {
                        fn iter_try_fold<Acc, Fold, R>(&mut self, acc: Acc, _fold: Fold) -> R
                        where
                            Fold: FnMut(Acc, U) -> R,
                            R: Try<Output = Acc>,
                        {
                            R::from_output(acc)
                        }
                        pub fn try_fold<Acc, Fold, R>(&mut self, init: Acc, fold: Fold) -> R
                        where
                            Fold: FnMut(Acc, U::Item) -> R,
                            R: Try<Output = Acc>,
                        {
                            fn flatten<U: Iterator, Acc, R: Try<Output = Acc>>(
                                mut fold: impl FnMut(Acc, U::Item) -> R,
                            ) -> impl FnMut(Acc, U) -> R {
                                move |acc, iter| iter.try_fold(acc, &mut fold)
                            }
                            self.iter_try_fold(init, flatten(fold))
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val coroutineKt = renderCore(2, "ops.coroutine")
        assertFalse("import $coreNs.pin.asMut" in coroutineKt, coroutineKt)

        val arrayKt = renderCore(9, "array")
        assertContains(arrayKt, "import $coreNs.slice.cloneFromSlice")

        val filterKt = renderCore(10, "iter.adapters.filter")
        assertContains(filterKt, "class FilterIteratorAdapter<")
        assertContains(filterKt, ".asIterator(): FilterIteratorAdapter<")
        assertContains(filterKt, "iterNextChunk<Item, _>(arg0.asIterator(), n)")

        val arrayChunksKt = renderCore(11, "iter.adapters.arraychunks")
        assertContains(arrayChunksKt, "import $coreNs.iter.adapters.take.asIterator")
        assertContains(arrayChunksKt, "this.iter.byRef().take(rem).asIterator().nextChunk(4u.toUsize())")

        val iterKt = renderCore(6, "iter.traits.iterator")
        assertContains(iterKt, "fromIterBFn(this)")
        assertContains(iterKt, "this.map(f).asIterator().max()")

        val flattenKt = renderCore(12, "iter.adapters.flatten")
        assertContains(flattenKt, "): Flatten<I, Item, IntoIter> where Item : IntoIterator<*, IntoIter> =")
        assertFalse("U.Item" in flattenKt, flattenKt)
        assertContains(flattenKt, "flatten(fold1: (Acc, Item) -> R, fromOutputRFn: (Acc) -> R, fromResidualRFn: (Residual) -> R)")
    }

    @Test
    fun wave38OverloadableAsIteratorRevAdapterCopiedIterNextChunkFlattenNewTryCollectAndTraitAssocOrdBoundsLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/try_trait.rs" to
                    """
                    pub trait Try {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn from_residual(residual: Self::Residual) -> Self;
                    }
                    pub trait Residual<O> {
                        type TryType: Try<Output = O, Residual = Self>;
                    }
                    pub type ChangeOutputType<T, V> = <<T as Try>::Residual as Residual<V>>::TryType;
                    """.trimIndent(),
                "cmp.rs" to
                    """
                    pub enum Ordering { Less, Equal, Greater }
                    pub trait PartialOrd<Rhs = Self> {
                        fn partial_cmp(&self, other: &Rhs) -> Option<Ordering>;
                        fn le(&self, other: &Rhs) -> bool { true }
                    }
                    pub trait Ord: PartialOrd<Self> {
                        fn cmp(&self, other: &Self) -> Ordering;
                    }
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    pub trait FromIterator<A>: Sized {
                        fn from_iter<T: IntoIterator<Item = A>>(iter: T) -> Self;
                    }
                    """.trimIndent(),
                "iter/traits/double_ended.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait DoubleEndedIterator: Iterator {
                        fn next_back(&mut self) -> Option<Self::Item>;
                    }
                    """.trimIndent(),
                "iter/adapters/by_ref_sized.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct ByRefSized<'a, I>(pub &'a mut I);
                    impl<I: Iterator> Iterator for ByRefSized<'_, I> {
                        type Item = I::Item;
                        fn next(&mut self) -> Option<I::Item> { self.0.next() }
                    }
                    """.trimIndent(),
                "iter/adapters/mod.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    use crate::ops::try_trait::{ChangeOutputType, Residual, Try};
                    pub struct GenericShunt<'a, I, R> {
                        iter: I,
                        residual: &'a mut Option<R>,
                    }
                    impl<I, R, T> Iterator for GenericShunt<'_, I, R>
                    where
                        I: Iterator<Item = T>,
                        T: Try<Residual = R>,
                    {
                        type Item = T::Output;
                        fn next(&mut self) -> Option<T::Output> { None }
                    }
                    pub(crate) fn try_process<I, T, R, F, U>(iter: I, mut f: F) -> ChangeOutputType<I::Item, U>
                    where
                        I: Iterator<Item = T>,
                        T: Try<Output = T, Residual = R>,
                        R: Residual<U>,
                        F: FnMut(GenericShunt<'_, I, R>) -> U,
                    {
                        let mut residual = None;
                        let shunt = GenericShunt { iter, residual: &mut residual };
                        let value = f(shunt);
                        match residual {
                            Some(r) => Try::from_residual(r),
                            None => Try::from_output(value),
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/map.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Map<I, F> { iter: I, f: F }
                    impl<I, F> Map<I, F> {
                        pub fn new(iter: I, f: F) -> Map<I, F> { Map { iter, f } }
                    }
                    impl<B, I: Iterator, F> Iterator for Map<I, F>
                    where
                        F: FnMut(I::Item) -> B,
                    {
                        type Item = B;
                        fn next(&mut self) -> Option<B> { self.iter.next().map(&mut self.f) }
                    }
                    """.trimIndent(),
                "iter/adapters/rev.rs" to
                    """
                    use crate::iter::traits::double_ended::DoubleEndedIterator;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Rev<T> { iter: T }
                    impl<T> Rev<T> {
                        pub fn new(iter: T) -> Rev<T> { Rev { iter } }
                    }
                    impl<I> Iterator for Rev<I>
                    where
                        I: DoubleEndedIterator,
                    {
                        type Item = I::Item;
                        fn next(&mut self) -> Option<I::Item> { self.iter.next_back() }
                    }
                    """.trimIndent(),
                "iter/adapters/take.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Take<I> { iter: I, n: usize }
                    impl<I> Take<I> {
                        pub fn new(iter: I, n: usize) -> Take<I> { Take { iter, n } }
                    }
                    impl<I: Iterator> Iterator for Take<I> {
                        type Item = I::Item;
                        fn next(&mut self) -> Option<I::Item> { self.iter.next() }
                    }
                    """.trimIndent(),
                "array/mod.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub fn iter_next_chunk<T, const N: usize>(iter: &mut impl Iterator<Item = T>) -> Option<T> {
                        iter.next()
                    }
                    """.trimIndent(),
                "iter/adapters/copied.rs" to
                    """
                    use crate::array;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Copied<I> { it: I }
                    impl<I> Copied<I> {
                        pub fn new(it: I) -> Copied<I> { Copied { it } }
                    }
                    impl<'a, I, T: 'a + Copy> Iterator for Copied<I>
                    where
                        I: Iterator<Item = &'a T>,
                    {
                        type Item = T;
                        fn next(&mut self) -> Option<T> { None }
                    }
                    pub trait SpecNextChunk<'a, T: 'a + Copy>: Iterator<Item = &'a T> {
                        fn spec_next_chunk<const N: usize>(&mut self) -> Option<T>;
                    }
                    impl<'a, I, T: 'a + Copy> SpecNextChunk<'a, T> for I
                    where
                        I: Iterator<Item = &'a T>,
                    {
                        fn spec_next_chunk<const N: usize>(&mut self) -> Option<T> {
                            array::iter_next_chunk(&mut self.copied())
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/array_chunks.rs" to
                    """
                    use crate::iter::traits::double_ended::DoubleEndedIterator;
                    pub struct ArrayChunks<I> { iter: I }
                    impl<I: DoubleEndedIterator> ArrayChunks<I> {
                        pub fn take_rev_chunk(&mut self, rem: usize) -> Option<I::Item> {
                            self.iter.by_ref().rev().take(rem).next_chunk::<4>()
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/flatten.rs" to
                    """
                    use crate::iter::traits::collect::IntoIterator;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct FlattenCompat<I, U> { iter: I, frontiter: Option<U> }
                    impl<I: Iterator, U> FlattenCompat<I, U> {
                        fn new(iter: I) -> FlattenCompat<I, U> {
                            FlattenCompat { iter, frontiter: None }
                        }
                    }
                    pub struct Flatten<I: Iterator<Item: IntoIterator>> {
                        inner: FlattenCompat<I, <I::Item as IntoIterator>::IntoIter>,
                    }
                    impl<I: Iterator<Item: IntoIterator>> Flatten<I> {
                        pub fn new(iter: I) -> Flatten<I> {
                            Flatten { inner: FlattenCompat::new(iter) }
                        }
                    }
                    impl<I> Default for Flatten<I>
                    where
                        I: Default + Iterator<Item: IntoIterator>,
                    {
                        fn default() -> Self {
                            Flatten::new(Default::default())
                        }
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    use crate::cmp::{Ord, Ordering, PartialOrd};
                    use crate::iter::adapters::by_ref_sized::ByRefSized;
                    use crate::iter::adapters::copied::Copied;
                    use crate::iter::adapters::map::Map;
                    use crate::iter::adapters::rev::Rev;
                    use crate::iter::adapters::take::Take;
                    use crate::iter::adapters::try_process;
                    use crate::iter::traits::collect::{FromIterator, IntoIterator};
                    use crate::iter::traits::double_ended::DoubleEndedIterator;
                    use crate::ops::try_trait::{ChangeOutputType, Residual, Try};
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                        fn map<B, F>(self, f: F) -> Map<Self, F> where Self: Sized, F: FnMut(Self::Item) -> B { Map::new(self, f) }
                        fn rev(self) -> Rev<Self> where Self: Sized + DoubleEndedIterator { Rev::new(self) }
                        fn take(self, n: usize) -> Take<Self> where Self: Sized { Take::new(self, n) }
                        fn copied<'a, T: 'a + Copy>(self) -> Copied<Self> where Self: Sized + Iterator<Item = &'a T> { Copied::new(self) }
                        fn next_chunk<const N: usize>(&mut self) -> Option<Self::Item> where Self: Sized { self.next() }
                        fn collect<B: FromIterator<Self::Item>>(self) -> B where Self: Sized { FromIterator::from_iter(self) }
                        fn try_collect<B>(&mut self) -> ChangeOutputType<Self::Item, B>
                        where
                            Self: Sized,
                            Self::Item: Try<Residual: Residual<B>>,
                            B: FromIterator<<Self::Item as Try>::Output>,
                        {
                            try_process(ByRefSized(self), |i| i.collect())
                        }
                        fn max(self) -> Option<Self::Item> where Self: Sized { self.next() }
                        fn max_by_key<B: Ord, F>(self, f: F) -> Option<B> where Self: Sized, F: FnMut(Self::Item) -> B {
                            self.map(f).max()
                        }
                        fn cmp_by<I, F>(self, _other: I, _cmp: F) -> Ordering
                        where
                            Self: Sized,
                            I: IntoIterator<Item = Self::Item>,
                            F: FnMut(Self::Item, Self::Item) -> Ordering,
                        { Ordering::Equal }
                        fn cmp<I>(self, other: I) -> Ordering
                        where
                            Self: Sized,
                            I: IntoIterator<Item = Self::Item>,
                            Self::Item: Ord,
                        {
                            self.cmp_by(other, |x, y| x.cmp(&y))
                        }
                        fn partial_cmp_by<I, F>(self, _other: I, _cmp: F) -> Option<Ordering>
                        where
                            Self: Sized,
                            I: IntoIterator<Item = Self::Item>,
                            F: FnMut(Self::Item, Self::Item) -> Option<Ordering>,
                        { None }
                        fn partial_cmp<I>(self, other: I) -> Option<Ordering>
                        where
                            Self: Sized,
                            I: IntoIterator<Item = Self::Item>,
                            Self::Item: PartialOrd,
                        {
                            self.partial_cmp_by(other, |x, y| x.partial_cmp(&y))
                        }
                        fn is_sorted_by<F>(self, _compare: F) -> bool
                        where
                            Self: Sized,
                            F: FnMut(Self::Item, Self::Item) -> bool,
                        { true }
                        fn is_sorted(self) -> bool
                        where
                            Self: Sized,
                            Self::Item: PartialOrd,
                        {
                            self.is_sorted_by(|a, b| a <= b)
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val revKt = renderCore(7, "iter.adapters.rev")
        assertContains(revKt, "class RevIteratorAdapter<")
        assertContains(revKt, ".asIterator(): RevIteratorAdapter<")

        val arrayChunksKt = renderCore(11, "iter.adapters.arraychunks")
        assertContains(arrayChunksKt, "import $coreNs.iter.adapters.rev.asIterator")
        assertContains(arrayChunksKt, "import $coreNs.iter.adapters.take.asIterator")
        assertContains(arrayChunksKt, "this.iter\n        .byRef()\n        .rev()\n        .asIterator()\n        .take(rem)\n        .asIterator()\n        .nextChunk(4u.toUsize())")

        val copiedKt = renderCore(10, "iter.adapters.copied")
        assertContains(copiedKt, "iterNextChunk(this.copied().asIterator(), n)")

        val flattenKt = renderCore(12, "iter.adapters.flatten")
        assertFalse("IntoIter : Iterator<IntoIter, Item>" in flattenKt, flattenKt)

        val iterKt = renderCore(13, "iter.traits.iterator")
        assertContains(iterKt, "import $coreNs.iter.adapters.asIterator")
        assertContains(iterKt, "import $coreNs.iter.adapters.byrefsized.asIterator")
        assertContains(iterKt, "import $coreNs.iter.adapters.map.asIterator")
        assertContains(iterKt, "ByRefSized(this).asIterator()")
        assertContains(iterKt, "{ i -> i.asIterator().collect(fromIterBFn) }")
        assertContains(iterKt, "kmCompareValues(x, y)")
        assertContains(iterKt, "kmPartialCompareValues(x, y)")
        assertContains(iterKt, "(a as PartialOrd<Item>).le(b)")
    }

    @Test
    fun wave39PromotedAssocTraitDefaultsControlFlowEqSpecIterEqCastAndExtendMapAsIteratorLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "clone.rs" to
                    """
                    pub trait Clone {
                        fn clone(&self) -> Self;
                    }
                    """.trimIndent(),
                "ops/control_flow.rs" to
                    """
                    pub enum ControlFlow<B, C = ()> {
                        Continue(C),
                        Break(B),
                    }
                    """.trimIndent(),
                "ops/try_trait.rs" to
                    """
                    use crate::ops::control_flow::ControlFlow;
                    pub trait Try {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn from_residual(residual: Self::Residual) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    pub trait Residual<O> {
                        type TryType: Try<Output = O, Residual = Self>;
                    }
                    pub type ChangeOutputType<T, V> = <<T as Try>::Residual as Residual<V>>::TryType;
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    pub trait FromIterator<A>: Sized {
                        fn from_iter<T: IntoIterator<Item = A>>(iter: T) -> Self;
                    }
                    pub trait Extend<A> {
                        fn extend<T: IntoIterator<Item = A>>(&mut self, iter: T);
                    }
                    impl<T, ExtendT> FromIterator<(T,)> for (ExtendT,)
                    where
                        ExtendT: Default + Extend<T>,
                    {
                        fn from_iter<Iter: IntoIterator<Item = (T,)>>(iter: Iter) -> Self {
                            let mut res = ExtendT::default();
                            res.extend(iter.into_iter().map(|t| t.0));
                            (res,)
                        }
                    }
                    impl<A, B, ExA: Extend<A>, ExB: Extend<B>> Extend<(A, B)> for (ExA, ExB) {
                        fn extend<Iter: IntoIterator<Item = (A, B)>>(&mut self, _iter: Iter) {}
                    }
                    """.trimIndent(),
                "iter/traits/double_ended.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait DoubleEndedIterator: Iterator {
                        fn next_back(&mut self) -> Option<Self::Item>;
                        fn rfind<P>(&mut self, _predicate: P) -> Option<Self::Item>
                        where
                            Self: Sized,
                            P: FnMut(&Self::Item) -> bool,
                        { None }
                    }
                    """.trimIndent(),
                "iter/adapters/map.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Map<I, F> { iter: I, f: F }
                    impl<I, F> Map<I, F> {
                        pub fn new(iter: I, f: F) -> Map<I, F> { Map { iter, f } }
                    }
                    impl<B, I: Iterator, F> Iterator for Map<I, F>
                    where
                        F: FnMut(I::Item) -> B,
                    {
                        type Item = B;
                        fn next(&mut self) -> Option<B> { self.iter.next().map(&mut self.f) }
                    }
                    """.trimIndent(),
                "iter/adapters/copied.rs" to
                    """
                    use crate::array;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Copied<I> { it: I }
                    impl<I> Copied<I> {
                        pub fn new(it: I) -> Copied<I> { Copied { it } }
                    }
                    impl<'a, I, T: 'a + Copy> Iterator for Copied<I>
                    where
                        I: Iterator<Item = &'a T>,
                    {
                        type Item = T;
                        fn next(&mut self) -> Option<T> { None }
                    }
                    pub trait SpecNextChunk<'a, T: 'a + Copy>: Iterator<Item = &'a T> {
                        fn spec_next_chunk<const N: usize>(&mut self) -> Option<T>;
                    }
                    impl<'a, I, T: 'a + Copy> SpecNextChunk<'a, T> for I
                    where
                        I: Iterator<Item = &'a T>,
                    {
                        fn spec_next_chunk<const N: usize>(&mut self) -> Option<T> {
                            array::iter_next_chunk(&mut self.copied())
                        }
                    }
                    """.trimIndent(),
                "array/mod.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub fn iter_next_chunk<T, const N: usize>(iter: &mut impl Iterator<Item = T>) -> Option<T> {
                        iter.next()
                    }
                    """.trimIndent(),
                "iter/adapters/cycle.rs" to
                    """
                    pub struct Cycle<I> { orig: I }
                    impl<I: Clone> Cycle<I> {
                        pub fn new(orig: I) -> Cycle<I> { Cycle { orig } }
                    }
                    """.trimIndent(),
                "iter/adapters/intersperse.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Intersperse<I: Iterator> where I::Item: Clone { iter: I, sep: I::Item }
                    impl<I: Iterator> Intersperse<I> where I::Item: Clone {
                        pub fn new(iter: I, sep: I::Item) -> Intersperse<I> { Intersperse { iter, sep } }
                    }
                    """.trimIndent(),
                "iter/adapters/flatten.rs" to
                    """
                    use crate::iter::traits::collect::IntoIterator;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Flatten<I: Iterator<Item: IntoIterator>> { iter: I }
                    impl<I: Iterator<Item: IntoIterator>> Flatten<I> {
                        pub fn new(iter: I) -> Flatten<I> { Flatten { iter } }
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    use crate::iter::adapters::copied::Copied;
                    use crate::iter::adapters::cycle::Cycle;
                    use crate::iter::adapters::flatten::Flatten;
                    use crate::iter::adapters::intersperse::Intersperse;
                    use crate::iter::adapters::map::Map;
                    use crate::iter::traits::collect::{Extend, IntoIterator};
                    use crate::iter::traits::double_ended::DoubleEndedIterator;
                    use crate::ops::control_flow::ControlFlow;
                    use crate::ops::try_trait::Try;
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn map<B, F>(self, f: F) -> Map<Self, F> where Self: Sized, F: FnMut(Self::Item) -> B { Map::new(self, f) }
                        fn find<P>(&mut self, _predicate: P) -> Option<Self::Item> where Self: Sized, P: FnMut(&Self::Item) -> bool { None }
                        fn try_fold<B, F, R>(&mut self, init: B, _f: F) -> R
                        where
                            Self: Sized,
                            F: FnMut(B, Self::Item) -> R,
                            R: Try<Output = B>,
                        { R::from_output(init) }
                        fn all<F>(&mut self, f: F) -> bool
                        where
                            Self: Sized,
                            F: FnMut(Self::Item) -> bool,
                        {
                            fn check<T>(mut f: impl FnMut(T) -> bool) -> impl FnMut((), T) -> ControlFlow<()> {
                                move |(), x| {
                                    if f(x) { ControlFlow::Continue(()) } else { ControlFlow::Break(()) }
                                }
                            }
                            self.try_fold((), check(f)) == ControlFlow::Continue(())
                        }
                        fn intersperse(self, separator: Self::Item) -> Intersperse<Self>
                        where
                            Self: Sized,
                            Self::Item: Clone,
                        {
                            Intersperse::new(self, separator)
                        }
                        fn flatten(self) -> Flatten<Self>
                        where
                            Self: Sized,
                            Self::Item: IntoIterator,
                        {
                            Flatten::new(self)
                        }
                        fn cycle(self) -> Cycle<Self>
                        where
                            Self: Sized + Clone,
                        {
                            Cycle::new(self)
                        }
                        fn copied<'a, T: 'a + Copy>(self) -> Copied<Self>
                        where
                            Self: Sized + Iterator<Item = &'a T>,
                        {
                            Copied::new(self)
                        }
                        fn unzip<A, B, FromA, FromB>(self) -> (FromA, FromB)
                        where
                            FromA: Default + Extend<A>,
                            FromB: Default + Extend<B>,
                            Self: Sized + Iterator<Item = (A, B)>,
                        {
                            let mut unzipped: (FromA, FromB) = (Default::default(), Default::default());
                            unzipped.extend(self);
                            unzipped
                        }
                        fn partition_in_place<'a, T: 'a, P>(mut self, mut predicate: P) -> usize
                        where
                            Self: Sized + DoubleEndedIterator<Item = &'a mut T>,
                            P: FnMut(&T) -> bool,
                        {
                            let _ = self.find(|x| predicate(x));
                            let _ = self.rfind(|x| predicate(x));
                            0
                        }
                        fn eq_by<I, F>(self, other: I, eq: F) -> bool
                        where
                            Self: Sized,
                            I: IntoIterator,
                            F: FnMut(Self::Item, I::Item) -> bool,
                        {
                            fn compare<X, Y>(mut eq: impl FnMut(X, Y) -> bool) -> impl FnMut(X, Y) -> ControlFlow<()> {
                                move |x, y| if eq(x, y) { ControlFlow::Continue(()) } else { ControlFlow::Break(()) }
                            }
                            SpecIterEq::spec_iter_eq(self, other.into_iter(), compare(eq))
                        }
                    }
                    trait SpecIterEq<B: Iterator>: Iterator {
                        fn spec_iter_eq<F>(self, b: B, f: F) -> bool
                        where
                            F: FnMut(Self::Item, <B as Iterator>::Item) -> ControlFlow<()>;
                    }
                    impl<A: Iterator, B: Iterator> SpecIterEq<B> for A {
                        fn spec_iter_eq<F>(self, _b: B, _f: F) -> bool
                        where
                            F: FnMut(Self::Item, <B as Iterator>::Item) -> ControlFlow<()>,
                        { true }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val iterKt = renderCore(11, "iter.traits.iterator")
        assertContains(iterKt, "== ControlFlow.Continue<Unit, Unit>(Unit)")
        assertContains(iterKt, "(this as SelfType).specIterEq(other.intoIter(), compare(eq))")
        assertContains(iterKt, "SelfType.intersperse(separator: Item): Intersperse<SelfType, Item>")
        assertContains(iterKt, "Item : Clone<Item>")
        assertContains(iterKt, "SelfType.flatten(): Flatten<SelfType, Item, IntoIter>")
        assertContains(iterKt, "Item : IntoIterator<*, IntoIter>")
        assertContains(iterKt, "SelfType.cycle(): Cycle<SelfType>")
        assertContains(iterKt, "SelfType : Clone<SelfType>")
        assertContains(iterKt, "SelfType.copied(): Copied<SelfType>")
        assertContains(iterKt, "SelfType.unzip(")
        assertContains(iterKt, "SelfType.partitionInPlace(predicate: (T) -> Boolean): Usize")

        val copiedKt = renderCore(6, "iter.adapters.copied")
        assertContains(copiedKt, "import $coreNs.iter.traits.iterator.copied")
        assertContains(copiedKt, "iterNextChunk(this.copied().asIterator(), n)")

        val collectKt = renderCore(3, "iter.traits.collect")
        assertContains(collectKt, "import $coreNs.iter.adapters.map.asIterator")
        assertContains(collectKt, "res.extend(iter.intoIter().map({ t -> t }).asIterator())")
    }

    @Test
    fun wave40PairExtendImportOverriddenTraitMethodGuardInlineTupleExtendAdapterOptionTryFoldAndTakeRepeatAdapterLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "clone.rs" to
                    """
                    pub trait Clone {
                        fn clone(&self) -> Self;
                    }
                    """.trimIndent(),
                "ops/control_flow.rs" to
                    """
                    pub enum ControlFlow<B, C = ()> {
                        Continue(C),
                        Break(B),
                    }
                    """.trimIndent(),
                "ops/try_trait.rs" to
                    """
                    use crate::ops::control_flow::ControlFlow;
                    pub trait Try {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn from_residual(residual: Self::Residual) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    """.trimIndent(),
                "iter/traits/marker.rs" to
                    """
                    pub unsafe trait TrustedRandomAccessNoCoerce {}
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    pub trait Extend<A> {
                        fn extend<T: IntoIterator<Item = A>>(&mut self, iter: T);
                        fn extend_one(&mut self, _item: A) {}
                        fn extend_reserve(&mut self, _additional: usize) {}
                    }
                    fn default_extend<ExtendT, I, T>(collection: &mut ExtendT, iter: I)
                    where
                        ExtendT: Extend<T>,
                        I: IntoIterator<Item = T>,
                    {
                        collection.extend_reserve(1);
                        let _ = iter;
                    }
                    impl<A, B, ExA: Extend<A>, ExB: Extend<B>> Extend<(A, B)> for (ExA, ExB) {
                        fn extend<Iter: IntoIterator<Item = (A, B)>>(&mut self, iter: Iter) {
                            default_extend(self, iter);
                        }
                        fn extend_one(&mut self, item: (A, B)) {
                            self.0.extend_one(item.0);
                            self.1.extend_one(item.1);
                        }
                        fn extend_reserve(&mut self, additional: usize) {
                            self.0.extend_reserve(additional);
                            self.1.extend_reserve(additional);
                        }
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    use crate::iter::traits::collect::{Extend, IntoIterator};
                    use crate::iter::traits::marker::TrustedRandomAccessNoCoerce;
                    use crate::ops::try_trait::Try;
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn try_fold<B, F, R>(&mut self, init: B, _f: F) -> R
                        where
                            Self: Sized,
                            F: FnMut(B, Self::Item) -> R,
                            R: Try<Output = B>,
                        { R::from_output(init) }
                        fn unzip<A, B, FromA, FromB>(self) -> (FromA, FromB)
                        where
                            FromA: Default + Extend<A>,
                            FromB: Default + Extend<B>,
                            Self: Sized + Iterator<Item = (A, B)>,
                        {
                            let mut unzipped: (FromA, FromB) = (Default::default(), Default::default());
                            unzipped.extend(self);
                            unzipped
                        }
                        unsafe fn __iterator_get_unchecked(&mut self, _idx: usize) -> Self::Item
                        where
                            Self: TrustedRandomAccessNoCoerce,
                        {
                            unreachable!()
                        }
                    }
                    """.trimIndent(),
                "array/iter.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub struct IntoIter<T> { item: T }
                    impl<T> Iterator for IntoIter<T> {
                        type Item = T;
                        fn next(&mut self) -> Option<T> { None }
                        unsafe fn __iterator_get_unchecked(&mut self, _idx: usize) -> T {
                            unreachable!()
                        }
                    }
                    """.trimIndent(),
                "iter/sources/repeat.rs" to
                    """
                    use crate::clone::Clone;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Repeat<A> { element: A }
                    impl<A: Clone> Iterator for Repeat<A> {
                        type Item = A;
                        fn next(&mut self) -> Option<A> { Some(self.element.clone()) }
                    }
                    """.trimIndent(),
                "iter/adapters/take.rs" to
                    """
                    use crate::clone::Clone;
                    use crate::iter::sources::repeat::Repeat;
                    use crate::iter::traits::iterator::Iterator;
                    pub struct Take<I> { iter: I, n: usize }
                    impl<I: Iterator> Iterator for Take<I> {
                        type Item = I::Item;
                        fn next(&mut self) -> Option<I::Item> {
                            if self.n != 0 {
                                self.n -= 1;
                                self.iter.next()
                            } else {
                                None
                            }
                        }
                    }
                    impl<I: Iterator> Take<I> {
                        pub fn spec_for_each<F: FnMut(I::Item)>(self, f: F) {
                            fn check<Item>(mut action: impl FnMut(Item)) -> impl FnMut(usize, Item) -> Option<usize> {
                                move |more, x| {
                                    action(x);
                                    more.checked_sub(1)
                                }
                            }
                            if self.n > 0 {
                                let _ = self.iter.try_fold(self.n - 1, check(f));
                            }
                        }
                    }
                    impl<T: Clone> Take<Repeat<T>> {
                        pub fn next_back(&mut self) -> Option<T> {
                            self.next()
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val iterKt = renderCore(5, "iter.traits.iterator")
        assertContains(iterKt, "import $coreNs.iter.traits.collect.extend")
        assertContains(iterKt, "public fun iteratorGetUnchecked(idx: Usize): Item")
        assertFalse("SelfType.iteratorGetUnchecked" in iterKt, iterKt)

        val collectKt = renderCore(4, "iter.traits.collect")
        assertContains(collectKt, "object : Extend<Pair<A, B>>")
        assertContains(collectKt, "public override fun <IntoIter, T : IntoIterator<Pair<A, B>, IntoIter>> extend(iter1: T) where IntoIter : Iterator<Pair<A, B>> = this@extend.extend(iter1)")
        assertContains(collectKt, "this@extend.extendOne(item)")

        val takeKt = renderCore(8, "iter.adapters.take")
        assertContains(takeKt, "import $coreNs.option.Option")
        assertContains(takeKt, "Option.fromOutput(wArg0)")
        assertContains(takeKt, "Option.fromResidual<Usize>(wArg0)")
        assertContains(takeKt, "import $coreNs.iter.sources.repeat.asIterator")
        assertContains(takeKt, "Take(this.iter.asIterator(), this.n)")
        assertContains(takeKt, "finally { this.n = ")
    }

    @Test
    fun wave42CollectTupleTypeParamCollisionCopiedDequeAndFlattenAdapters() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/control_flow.rs" to
                    """
                    pub enum ControlFlow<B, C = ()> { Continue(C), Break(B) }
                    """.trimIndent(),
                "ops/try_trait.rs" to
                    """
                    use crate::ops::control_flow::ControlFlow;
                    pub trait FromResidual<R = <Self as Try>::Residual> { fn from_residual(residual: R) -> Self; }
                    pub trait Try: FromResidual {
                        type Output;
                        type Residual;
                        fn from_output(output: Self::Output) -> Self;
                        fn branch(self) -> ControlFlow<Self::Residual, Self::Output>;
                    }
                    """.trimIndent(),
                "mem/maybe_uninit.rs" to
                    """
                    pub struct MaybeUninit<T> { value: T }
                    impl<T> MaybeUninit<T> {
                        pub const fn uninit() -> Self { unimplemented!() }
                        pub unsafe fn array_assume_init<const N: usize>(array: [Self; N]) -> [T; N] { unimplemented!() }
                    }
                    """.trimIndent(),
                "array/iter.rs" to
                    """
                    use crate::mem::maybe_uninit::MaybeUninit;
                    use crate::ops::range::Range;
                    pub struct IntoIter<T, const N: usize> { alive: Range<usize> }
                    impl<T, const N: usize> IntoIter<T, N> {
                        pub const unsafe fn new_unchecked(buffer: [MaybeUninit<T>; N], initialized: Range<usize>) -> Self {
                            unimplemented!()
                        }
                    }
                    """.trimIndent(),
                "iter/traits/iterator.rs" to
                    """
                    use crate::iter::adapters::fuse::Fuse;
                    use crate::iter::adapters::map::Map;
                    pub trait Iterator {
                        type Item;
                        fn next(&mut self) -> Option<Self::Item>;
                        fn map<B, F>(self, f: F) -> Map<Self, F> where Self: Sized, F: FnMut(Self::Item) -> B {
                            Map::new(self, f)
                        }
                        fn fuse(self) -> Fuse<Self> where Self: Sized {
                            Fuse::new(self)
                        }
                    }
                    """.trimIndent(),
                "iter/traits/double_ended.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait DoubleEndedIterator: Iterator {
                        fn next_back(&mut self) -> Option<Self::Item>;
                    }
                    """.trimIndent(),
                "iter/traits/marker.rs" to
                    """
                    pub unsafe trait TrustedFused {}
                    """.trimIndent(),
                "iter/adapters/mod.rs" to
                    """
                    pub unsafe trait SourceIter {
                        type Source;
                        unsafe fn as_inner(&mut self) -> &mut Self::Source;
                    }
                    """.trimIndent(),
                "iter/traits/collect.rs" to
                    """
                    use crate::iter::traits::iterator::Iterator;
                    pub trait IntoIterator {
                        type Item;
                        type IntoIter: Iterator<Item = Self::Item>;
                        fn into_iter(self) -> Self::IntoIter;
                    }
                    pub trait Extend<A> {
                        fn extend<I: IntoIterator<Item = A>>(&mut self, iter: I);
                        fn extend_one(&mut self, item: A) {}
                    }
                    fn default_extend<A, E: Extend<A>, Iter: IntoIterator<Item = A>>(target: &mut E, iter: Iter) {
                        for item in iter.into_iter() {
                            target.extend_one(item);
                        }
                    }
                    impl<A, B, C, D, E, F, G, H, I, ExA, ExB, ExC, ExD, ExE, ExF, ExG, ExH, ExI>
                        Extend<(A, B, C, D, E, F, G, H, I)>
                        for (ExA, ExB, ExC, ExD, ExE, ExF, ExG, ExH, ExI)
                    where
                        ExA: Extend<A>, ExB: Extend<B>, ExC: Extend<C>, ExD: Extend<D>,
                        ExE: Extend<E>, ExF: Extend<F>, ExG: Extend<G>, ExH: Extend<H>, ExI: Extend<I>,
                    {
                        fn extend<Iter: IntoIterator<Item = (A, B, C, D, E, F, G, H, I)>>(&mut self, iter: Iter) {
                            default_extend(self, iter);
                        }
                        fn extend_one(&mut self, item: (A, B, C, D, E, F, G, H, I)) {
                            self.0.extend_one(item.0);
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/fuse.rs" to
                    """
                    use crate::iter::adapters::SourceIter;
                    use crate::iter::traits::double_ended::DoubleEndedIterator;
                    use crate::iter::traits::iterator::Iterator;
                    use crate::iter::traits::marker::TrustedFused;
                    pub struct Fuse<I> { pub iter: Option<I> }
                    impl<I> Fuse<I> {
                        pub fn new(iter: I) -> Fuse<I> { Fuse { iter: Some(iter) } }
                    }
                    impl<I: Iterator> Iterator for Fuse<I> {
                        type Item = I::Item;
                        fn next(&mut self) -> Option<I::Item> { None }
                    }
                    impl<I: DoubleEndedIterator> DoubleEndedIterator for Fuse<I> {
                        fn next_back(&mut self) -> Option<I::Item> { None }
                    }
                    unsafe impl<I> SourceIter for Fuse<I> where I: SourceIter + TrustedFused {
                        type Source = I::Source;
                        unsafe fn as_inner(&mut self) -> &mut I::Source {
                            self.iter.as_mut().unwrap().as_inner()
                        }
                    }
                    """.trimIndent(),
                "iter/adapters/map.rs" to
                    """
                    use crate::iter::adapters::SourceIter;
                    use crate::iter::traits::double_ended::DoubleEndedIterator;
                    use crate::iter::traits::iterator::Iterator;
                    use crate::iter::traits::marker::TrustedFused;
                    pub struct Map<I, F> { pub iter: I, pub f: F }
                    impl<I, F> Map<I, F> {
                        pub fn new(iter: I, f: F) -> Map<I, F> { Map { iter, f } }
                    }
                    impl<B, I: Iterator, F: FnMut(I::Item) -> B> Iterator for Map<I, F> {
                        type Item = B;
                        fn next(&mut self) -> Option<B> { self.iter.next().map(&mut self.f) }
                    }
                    impl<B, I: DoubleEndedIterator, F: FnMut(I::Item) -> B> DoubleEndedIterator for Map<I, F> {
                        fn next_back(&mut self) -> Option<B> { self.iter.next_back().map(&mut self.f) }
                    }
                    unsafe impl<I: TrustedFused, F> TrustedFused for Map<I, F> {}
                    unsafe impl<I: SourceIter, F> SourceIter for Map<I, F> {
                        type Source = I::Source;
                        unsafe fn as_inner(&mut self) -> &mut I::Source { self.iter.as_inner() }
                    }
                    """.trimIndent(),
                "iter/adapters/flatten.rs" to
                    """
                    use crate::iter::adapters::SourceIter;
                    use crate::iter::adapters::fuse::Fuse;
                    use crate::iter::adapters::map::Map;
                    use crate::iter::traits::collect::IntoIterator;
                    use crate::iter::traits::double_ended::DoubleEndedIterator;
                    use crate::iter::traits::iterator::Iterator;
                    use crate::iter::traits::marker::TrustedFused;
                    pub struct FlattenCompat<I, U> {
                        pub iter: Fuse<I>,
                        pub frontiter: Option<U>,
                        pub backiter: Option<U>,
                    }
                    impl<I, U> FlattenCompat<I, U> where I: Iterator {
                        pub fn new(iter: I) -> FlattenCompat<I, U> {
                            FlattenCompat { iter: iter.fuse(), frontiter: None, backiter: None }
                        }
                    }
                    impl<I, U> Iterator for FlattenCompat<I, U>
                    where
                        I: Iterator,
                        I::Item: IntoIterator<IntoIter = U, Item = U::Item>,
                        U: Iterator,
                    {
                        type Item = U::Item;
                        fn next(&mut self) -> Option<U::Item> { None }
                    }
                    impl<I, U> DoubleEndedIterator for FlattenCompat<I, U>
                    where
                        I: DoubleEndedIterator,
                        I::Item: IntoIterator<IntoIter = U, Item = U::Item>,
                        U: DoubleEndedIterator,
                    {
                        fn next_back(&mut self) -> Option<U::Item> { None }
                    }
                    trait OneShot {}
                    impl<I, U> Iterator for FlattenCompat<I, U>
                    where
                        I: Iterator,
                        I::Item: IntoIterator<IntoIter = U, Item = U::Item>,
                        U: Iterator + OneShot,
                    {
                        fn next(&mut self) -> Option<U::Item> { None }
                    }
                    pub struct FlatMap<I, U: IntoIterator, F> {
                        pub inner: FlattenCompat<Map<I, F>, U::IntoIter>,
                    }
                    impl<I: Iterator, U: IntoIterator, F: FnMut(I::Item) -> U> FlatMap<I, U, F> {
                        pub fn new(iter: I, f: F) -> FlatMap<I, U, F> {
                            FlatMap { inner: FlattenCompat::new(iter.map(f)) }
                        }
                    }
                    impl<I: Iterator, U: IntoIterator, F: FnMut(I::Item) -> U> Iterator for FlatMap<I, U, F> {
                        type Item = U::Item;
                        fn next(&mut self) -> Option<U::Item> { self.inner.next() }
                    }
                    impl<I: DoubleEndedIterator, U: IntoIterator, F: FnMut(I::Item) -> U> DoubleEndedIterator for FlatMap<I, U, F>
                    where
                        U::IntoIter: DoubleEndedIterator,
                    {
                        fn next_back(&mut self) -> Option<U::Item> { self.inner.next_back() }
                    }
                    unsafe impl<I, U, F> SourceIter for FlatMap<I, U, F>
                    where
                        I: SourceIter + TrustedFused,
                        U: IntoIterator,
                    {
                        type Source = I::Source;
                        unsafe fn as_inner(&mut self) -> &mut I::Source { SourceIter::as_inner(&mut self.inner.iter) }
                    }
                    """.trimIndent(),
                "iter/adapters/copied.rs" to
                    """
                    use crate::array;
                    use crate::mem::maybe_uninit::MaybeUninit;
                    use crate::ptr;
                    pub trait SpecNextChunk<const N: usize, T> {
                        fn spec_next_chunk(&mut self) -> Result<[T; N], array::iter::IntoIter<T, N>>;
                    }
                    impl<'a, const N: usize, T: 'a> SpecNextChunk<N, T> for crate::slice::Iter<'a, T> {
                        fn spec_next_chunk(&mut self) -> Result<[T; N], array::iter::IntoIter<T, N>> {
                            let mut raw_array = [const { MaybeUninit::uninit() }; N];
                            let len = self.len();
                            unsafe {
                                ptr::copy_nonoverlapping(self.as_ref().as_ptr(), raw_array.as_mut_ptr() as *mut T, len);
                                let _ = self.advance_by(len);
                                Err(array::iter::IntoIter::new_unchecked(raw_array, 0..len))
                            }
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val collectKt = renderCore(8, "iter.traits.collect")
        assertContains(collectKt, "public override fun <IntoIter, I1 : IntoIterator<List<Any?>, IntoIter>> extend(iter1: I1)")
        assertContains(collectKt, "this@extend.extend<IntoIter, A, B, C, D, E, F, G, H, I, ExA, ExB, ExC, ExD, ExE, ExF, ExG, ExH, ExI, I1>(iter1)")

        val mapKt = renderCore(10, "iter.adapters.map")
        assertContains(mapKt, "public class MapDoubleEndedIteratorAdapter<Item, B, I : DoubleEndedIterator<I, Item>>(")
        assertContains(mapKt, "public override fun nextBack(): B? = this.value.nextBack()")
        assertContains(mapKt, ").asDoubleEndedIterator(): MapDoubleEndedIteratorAdapter<Item, B, I>")

        val flattenKt = renderCore(11, "iter.adapters.flatten")
        assertContains(flattenKt, "import $coreNs.iter.adapters.fuse.asInner")
        assertContains(flattenKt, "import $coreNs.iter.adapters.map.asIterator")
        assertContains(flattenKt, "import $coreNs.iter.adapters.map.asDoubleEndedIterator")
        assertContains(flattenKt, "import $coreNs.iter.adapters.map.asInner")
        assertContains(flattenKt, "FlattenCompat.new<_, _, IntoIter>(iter.map(f).asIterator()).let")
        assertContains(flattenKt, "Fuse(recv1.iter.iter?.asIterator())")
        assertContains(flattenKt, "Fuse(recv3.iter.iter?.asDoubleEndedIterator())")
        assertContains(flattenKt, "object : SourceIter<Source>, TrustedFused { public override fun asInner(): Source = ")

        val copiedKt = renderCore(12, "iter.adapters.copied")
        assertContains(copiedKt, "callFrame.allocPtr(this.toList())")
        assertContains(copiedKt, "repeat(minOf(len.toCount(), this.size)) { this.removeFirst() }")
        assertContains(copiedKt, "IntoIter.newUnchecked(rawArray.toMutableList(),")
    }

    @Test
    fun wave43StepByPrimitiveRangeSizeHintAdvanceLoopsAndArrayTryFromHash() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val coreFiles =
            listOf(
                "ops/range.rs" to
                    """
                    pub struct Range<Idx> { pub start: Idx, pub end: Idx }
                    """.trimIndent(),
                "range/iter.rs" to
                    """
                    use crate::ops::range::Range;
                    pub struct RangeIter<Idx>(pub Range<Idx>);
                    """.trimIndent(),
                "hash/mod.rs" to
                    """
                    pub trait Hasher { fn write(&mut self, bytes: &[u8]); }
                    pub trait Hash { fn hash<H: Hasher>(&self, state: &mut H); }
                    impl<T: Hash> Hash for *const T {
                        fn hash<H: Hasher>(&self, state: &mut H) { let _ = state; }
                    }
                    impl<A: Hash, B: Hash, C: Hash, D: Hash> Hash for (A, B, C, D) {
                        fn hash<H: Hasher>(&self, state: &mut H) { let _ = state; }
                    }
                    impl<T: Hash> Hash for [T] {
                        fn hash<H: Hasher>(&self, state: &mut H) { let _ = state; }
                    }
                    """.trimIndent(),
                "convert/mod.rs" to
                    """
                    pub trait TryFrom<T>: Sized {
                        type Error;
                        fn try_from(value: T) -> Result<Self, Self::Error>;
                    }
                    """.trimIndent(),
                "iter/adapters/step_by.rs" to
                    """
                    use crate::ops::range::Range;
                    use crate::range::iter::RangeIter;
                    pub struct StepBy<I> { pub iter: I, pub step_minus_one: usize, pub first_take: bool }
                    pub trait SpecRangeSetup<T> { fn setup(inner: T, step: usize) -> T; }
                    trait StepByImpl<I> {
                        type Item;
                        fn spec_next(&mut self) -> Option<Self::Item>;
                        fn spec_nth(&mut self, n: usize) -> Option<Self::Item>;
                    }
                    trait StepByBackImpl<I> {
                        type Item;
                        fn spec_next_back(&mut self) -> Option<Self::Item>;
                        fn spec_nth_back(&mut self, n: usize) -> Option<Self::Item>;
                    }
                    impl SpecRangeSetup<Range<u8>> for () {
                        fn setup(r: Range<u8>, _step: usize) -> Range<u8> {
                            let _inner_len = r.size_hint().0;
                            r
                        }
                    }
                    impl SpecRangeSetup<RangeIter<i32>> for () {
                        fn setup(r: RangeIter<i32>, _step: usize) -> RangeIter<i32> {
                            let _inner_len = r.size_hint().0;
                            r
                        }
                    }
                    impl StepByImpl<Range<u8>> for StepBy<Range<u8>> {
                        type Item = u8;
                        fn spec_next(&mut self) -> Option<u8> { None }
                        fn spec_nth(&mut self, n: usize) -> Option<u8> {
                            self.advance_by(n).ok()?;
                            self.next()
                        }
                    }
                    impl StepByBackImpl<Range<u8>> for StepBy<Range<u8>> {
                        type Item = u8;
                        fn spec_next_back(&mut self) -> Option<u8> { None }
                        fn spec_nth_back(&mut self, n: usize) -> Option<u8> {
                            if self.advance_back_by(n).is_err() {
                                return None;
                            }
                            self.next_back()
                        }
                    }
                    """.trimIndent(),
                "array/mod.rs" to
                    """
                    use crate::convert::TryFrom;
                    use crate::hash::{Hash, Hasher};
                    pub struct TryFromSliceError(());
                    impl<T: Copy, const N: usize> TryFrom<&[T]> for [T; N] {
                        type Error = TryFromSliceError;
                        fn try_from(slice: &[T]) -> Result<[T; N], TryFromSliceError> {
                            <&Self>::try_from(slice).copied()
                        }
                    }
                    impl<T: Copy, const N: usize> TryFrom<&mut [T]> for [T; N] {
                        type Error = TryFromSliceError;
                        fn try_from(slice: &mut [T]) -> Result<[T; N], TryFromSliceError> {
                            <Self>::try_from(&*slice)
                        }
                    }
                    impl<'a, T, const N: usize> TryFrom<&'a [T]> for &'a [T; N] {
                        type Error = TryFromSliceError;
                        fn try_from(slice: &'a [T]) -> Result<&'a [T; N], TryFromSliceError> {
                            Err(TryFromSliceError(()))
                        }
                    }
                    impl<T: Hash, const N: usize> Hash for [T; N] {
                        fn hash<H: Hasher>(&self, state: &mut H) {
                            Hash::hash(&self[..], state)
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        fun renderCore(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                coreFiles[idx].second,
                FileHeaderContext(
                    packageName = "$coreNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text

        val stepByKt = renderCore(4, "iter.adapters.stepby")
        assertContains(stepByKt, "rangeHint0.start < rangeHint0.end")
        assertContains(stepByKt, "r.value")
        assertFalse("r.sizeHint()" in stepByKt, stepByKt)
        assertContains(stepByKt, "NonZero.newUnchecked<NonZeroUsizeInner, Int>(")
        assertContains(stepByKt, "if (this.specNext() == null)")
        assertContains(stepByKt, "if (this.specNextBack() == null)")
        assertFalse("this.advanceBy(" in stepByKt, stepByKt)
        assertFalse("this.advanceBackBy(" in stepByKt, stepByKt)

        val arrayKt = renderCore(5, "array")
        assertContains(arrayKt, "import $coreNs.result.copied")
        assertContains(arrayKt, "tryFromTArraynTSlice(slice, n).copied()")
        assertContains(arrayKt, "tryFromTArrayn((slice as List<T>), n)")
        assertFalse("List.tryFrom(" in arrayKt, arrayKt)
        assertContains(arrayKt, "import $coreNs.hash.hashFromTSlice")
        assertContains(arrayKt, "this.hashFromTSlice(state)")
        assertFalse("NonNull.from(" in arrayKt, arrayKt)
    }

    @Test
    fun wave44FuseAsInnerImportResultCopiedTryNoStarPtrCopyTAndNoSpuriousCrossOwnerExtImport() {
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocFiles =
            listOf(
                "collections/btree/node.rs" to
                    """
                    pub struct NodeRef<T> { pub v: T }
                    impl<T> NodeRef<T> {
                        pub fn reborrow(&self) -> &Self { self }
                    }
                    """.trimIndent(),
                "io/bufreader.rs" to
                    """
                    use core::io::borrowed_buf::BorrowedCursor;
                    pub struct MyErr;
                    pub fn do_read(cursor: &mut BorrowedCursor) -> Result<usize, MyErr> {
                        let _ = cursor.reborrow();
                        let x = helper()?;
                        Ok(x)
                    }
                    fn helper() -> Result<usize, MyErr> { Ok(1) }
                    """.trimIndent(),
                "collections/vec_deque/mod.rs" to
                    """
                    use core::ops::try_trait::Try;
                    use core::ptr;
                    pub struct IntoIter<T> { pub x: T }
                    impl<T> IntoIter<T> {
                        pub fn try_fold<B, F, R>(&mut self, init: B, _f: F) -> R
                        where
                            F: FnMut(B, T) -> R,
                            R: Try<Output = B>,
                        {
                            R::from_output(init)
                        }
                        pub unsafe fn copy_slice(head: &[T], dst: *mut T, n: usize) {
                            ptr::copy_nonoverlapping(head.as_ptr(), dst, n);
                        }
                    }
                    """.trimIndent(),
            )
        val allocMeta = buildCrateRawAbiMetadataFromSources(allocFiles, splitModuleRoots = true)
        fun renderAlloc(idx: Int, subpkg: String): String =
            renderSingleKotlinFile(
                allocFiles[idx].second,
                FileHeaderContext(
                    packageName = "$allocNs.$subpkg",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = allocNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(allocMeta),
            ).text

        val bufReaderKt = renderAlloc(1, "io.bufreader")
        assertFalse("btree.node.reborrow" in bufReaderKt, bufReaderKt)
        assertContains(bufReaderKt, "is Result.Ok<*, *> -> tryResult.okValue()")
        assertContains(bufReaderKt, "is Result.Err<*, *> -> return Result.Err<Usize, MyErr>(tryResult.errValue())")

        val vecDequeKt = renderAlloc(2, "collections.vecdeque")
        assertContains(vecDequeKt, "where R : Try<R, B, Residual>")
        assertContains(vecDequeKt, "withStackFrame { callFrame -> val subSlice0 = callFrame.allocPtr(head); copyNonoverlapping(subSlice0, dst, n, typeLayoutT = NativeHandleTypeLayout<T>()) }")

        val coreFiles =
            listOf(
                "slice/cmp.rs" to
                    """
                    pub trait SlicePartialEq<B> {
                        unsafe fn equal_same_length(lhs: *const Self, rhs: *const B, len: usize) -> bool;
                    }
                    impl<A, B> SlicePartialEq<B> for A {
                        unsafe fn equal_same_length(_lhs: *const Self, _rhs: *const B, len: usize) -> bool {
                            let size = len * Self::SIZE;
                            size == 0
                        }
                    }
                    """.trimIndent(),
            )
        val coreMeta = buildCrateRawAbiMetadataFromSources(coreFiles, splitModuleRoots = true)
        val cmpKt =
            renderSingleKotlinFile(
                coreFiles[0].second,
                FileHeaderContext(
                    packageName = "$coreNs.slice.cmp",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(coreMeta),
            ).text
        assertFalse("A.SIZE" in cmpKt, cmpKt)
        assertContains(cmpKt, ".sizeBytes.toUsize()")
    }

    @Test
    fun wave45SliceImportsRangeBoundsResultSmartCastsLocalStaticMutRefWritebackAndTryFold() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val src =
            """
            pub struct MyErr;
            impl MyErr {
                pub fn is_interrupted(&self) -> bool { false }
            }
            pub struct BufWriter {
                pub buf: Vec<u8>,
            }
            impl BufWriter {
                pub fn flush_buf(&mut self, write_fn: impl Fn(&[u8]) -> Result<usize, MyErr>) -> Result<(), MyErr> {
                    struct BufGuard<'a> {
                        buffer: &'a mut Vec<u8>,
                        written: usize,
                    }
                    impl<'a> BufGuard<'a> {
                        fn new(buffer: &'a mut Vec<u8>) -> Self {
                            Self { buffer, written: 0 }
                        }
                        fn remaining(&self) -> &[u8] {
                            &self.buffer[self.written..]
                        }
                        fn finish(&mut self) {
                            self.buffer.as_mut_slice().copy_within(self.written.., 0);
                        }
                    }
                    let mut guard = BufGuard::new(&mut self.buf);
                    let r = write_fn(guard.remaining());
                    match r {
                        Ok(0) => return Err(MyErr),
                        Ok(n) => { guard.written += n; }
                        Err(ref e) if e.is_interrupted() => {}
                        Err(e) => return Err(e),
                    }
                    guard.finish();
                    Ok(())
                }
            }
            pub fn consume_with(buf: &[u8], amt: usize) -> Option<&[u8]> {
                buf.get(..amt)
            }
            pub fn total_len(bufs: &[&[u8]]) -> usize {
                bufs.iter().map(|b| b.len()).sum::<usize>()
            }
            pub fn slice_contains_u16(needle: u16, arr: &[u16]) -> bool {
                let chunks = arr.chunks_exact(4);
                for chunk in chunks {
                    if chunk.iter().fold(false, |acc, &x| acc | (x == needle)) {
                        return true;
                    }
                }
                chunks.remainder().iter().any(|&x| x == needle)
            }
            pub struct MiniDeque<T> {
                pub items: Vec<T>,
            }
            impl<T> MiniDeque<T> {
                pub fn split_len(src: &[T], mid: usize) -> usize {
                    let (left, right) = src.split_at(mid);
                    left.len() + right.len()
                }
                pub fn search(&self, back: &[T], f: impl FnMut(&T) -> Ordering) -> Result<usize, usize> {
                    back.binary_search_by(f)
                }
                pub fn write_iter(&mut self, written: &mut usize) {
                    *written += 1;
                }
                pub fn write_iter_wrapping(&mut self) -> usize {
                    struct Guard<'a, T> {
                        deque: &'a mut MiniDeque<T>,
                        written: usize,
                    }
                    let mut guard = Guard { deque: self, written: 0 };
                    guard.deque.write_iter(&mut guard.written);
                    guard.written
                }
                pub fn try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    F: FnMut(B, T) -> R,
                    R: Try<Output = B>,
                {
                    let mut acc = init;
                    if let Some(x) = self.items.pop() {
                        acc = f(acc, x)?;
                    }
                    R::from_output(acc)
                }
                pub fn fold<B, F>(mut self, init: B, mut f: F) -> B
                where
                    F: FnMut(B, T) -> B,
                {
                    match self.try_fold(init, |b, item| Ok::<B, !>(f(b, item))) {
                        Ok(b) => b,
                    }
                }
            }
            """.trimIndent()
        val meta = buildCrateRawAbiMetadataFromSources(listOf("lib_test.rs" to src), splitModuleRoots = true)
        val kt =
            renderSingleKotlinFile(
                src,
                FileHeaderContext(
                    packageName = "$allocNs.io.buffered",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = allocNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(meta),
            ).text

        // 1. core.slice auto-imports for copyWithin, chunksExact, binarySearchBy, splitAt
        assertContains(kt, "import $coreNs.slice.copyWithin")
        assertContains(kt, "import $coreNs.slice.chunksExact")
        assertContains(kt, "import $coreNs.slice.binarySearchBy")
        // 2. copyWithin(self.written.., 0) lowers RangeFrom to RangeBounds<Int>
        assertContains(kt, "object : RangeBounds<Usize>")
        assertContains(kt, "Bound.Included(rStart)")
        assertContains(kt, "Bound.Unbounded()")
        // 3. &self.buffer[self.written..] has no bogus .deref()
        assertFalse(".subList(this.written, (this.buffer).len())).deref()" in kt, kt)
        // 4. Local struct static method BufGuard::new -> bufGuardNew
        assertContains(kt, "fun bufGuardNew(")
        assertContains(kt, "bufGuardNew(this.buf)")
        assertFalse("BufGuard.new(" in kt, kt)
        // 5. Result smart-casts without <*, *> and last arm preserves smart-cast + unreachable else
        assertFalse("is Result.Ok<*, *>" in kt, kt)
        assertFalse("is Result.Err<*, *>" in kt, kt)
        assertContains(kt, "r is Result.Err ->")
        assertContains(kt, "else -> error(\"unreachable\")")
        // 6. List.get(..amt) -> bounds-checked subList
        assertContains(kt, "if (rStart <= rEnd && rEnd <= rRecv.size.toUsize()) rRecv.subList(rStart.toIndex(), rEnd.toIndex()) else null")
        // 7. sum::<usize>() on Kotlin Iterable -> a fold, for Kotlin has no sum() of a Usize
        assertContains(kt, ".fold(Usize.ZERO) { sum, item -> sum + item }")
        assertFalse(".sum<Int>()" in kt, kt)
        // 8. chunksExact loop + remainder strip .iter()
        assertFalse("chunk.iter()" in kt, kt)
        assertFalse("chunks.remainder().iter()" in kt, kt)
        // 9. split_at destructuring types left & right as List<T> -> .size
        assertContains(kt, "left.size.toUsize() + right.size.toUsize()")
        // 10. RustMutableReference call-site wrapping with try/finally writeback
        assertContains(kt, "stackFrame.alloc(PrimitiveLayouts.USIZE, guard.written)")
        assertContains(kt, "finally { guard.written = mutRef0.read() }")
        // 11. try_fold with Ok::<B, !> forwards Result.fromOutput/fromResidual and adds exhaustive else
        assertContains(kt, "Result.fromOutput<B, Nothing>")
        assertContains(kt, "Result.fromResidual<B, Nothing>")
    }

    @Test
    fun wave46CmpErasedPtrClosuresCallbackWrappersCompareBytesIoDerefGetMutAndVecDequeIterators() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val cmpSrc =
            """
            use crate::intrinsics::compare_bytes;
            use crate::cmp::{Ordering, PartialEq, PartialOrd, Ord};
            use crate::ops::ControlFlow;

            type AlwaysBreak<B> = ControlFlow<B, !>;

            pub trait SlicePartialEq<B> {
                unsafe fn equal_same_length(lhs: *const Self, rhs: *const B, len: usize) -> bool;
            }
            impl<A: PartialEq<B>, B> SlicePartialEq<B> for A {
                unsafe fn equal_same_length(lhs: *const A, rhs: *const B, len: usize) -> bool {
                    if len == 0 {
                        return compare_bytes(lhs as *const u8, rhs as *const u8, len) == 0;
                    }
                    *lhs == *rhs
                }
            }
            pub fn eq_slices<T: PartialEq<U>, U>(a: &[T], b: &[U]) -> bool {
                if a.len() == b.len() {
                    unsafe { SlicePartialEq::equal_same_length(a.as_ptr(), b.as_ptr(), a.len()) }
                } else {
                    false
                }
            }
            fn chaining_impl<A: PartialOrd, B, C>(
                left: &[A],
                right: &[A],
                elem_chain: impl Fn(&A, &A) -> ControlFlow<B, ()>,
                len_chain: impl Fn(usize, usize) -> ControlFlow<B, C>,
            ) -> ControlFlow<B, C> {
                for i in 0..left.len() {
                    elem_chain(&left[i], &right[i])?;
                }
                len_chain(left.len(), right.len())
            }
            pub fn partial_compare_slices<A: PartialOrd>(left: &[A], right: &[A]) -> Option<Ordering> {
                let elem_chain = |a, b| match PartialOrd::partial_cmp(a, b) {
                    Some(Ordering::Equal) => ControlFlow::Continue(()),
                    non_eq => ControlFlow::Break(non_eq),
                };
                let len_chain = |a, b| ControlFlow::Break(usize::partial_cmp(&a, &b));
                let AlwaysBreak::Break(b) = chaining_impl(left, right, elem_chain, len_chain);
                b
            }
            pub fn chain_less_slices<A: PartialOrd>(left: &[A], right: &[A]) -> ControlFlow<bool, ()> {
                chaining_impl(left, right, PartialOrd::chaining_less, usize::chaining_less)
            }
            """.trimIndent()
        val cmpMeta = buildCrateRawAbiMetadataFromSources(listOf("slice/cmp.rs" to cmpSrc), splitModuleRoots = true)
        val cmpKt =
            renderSingleKotlinFile(
                cmpSrc,
                FileHeaderContext(
                    packageName = "$coreNs.slice.cmp",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(cmpMeta),
            ).text
        assertContains(cmpKt, "kmCompareBytes(")
        assertFalse("compareBytes(" in cmpKt, cmpKt)
        assertContains(cmpKt, "withStackFrame { callFrame -> val subSlice0 = callFrame.allocPtr(a); val subSlice1 = callFrame.allocPtr(b); slicePartialEqEqualSameLengthA<T, U>(subSlice0, subSlice1, a.size.toUsize()) }")
        assertContains(cmpKt, "{ a: A, b: A ->")
        assertContains(cmpKt, "{ a: Usize, b: Usize ->")
        assertFalse("Int.partialCmp(" in cmpKt, cmpKt)
        assertContains(cmpKt, "tupleStructVal.cfBreakValue()")
        assertContains(cmpKt, "{ p0: A, p1: A -> p0.chainingLess(p1) }")
        assertContains(cmpKt, "{ p0: Usize, p1: Usize -> p0.chainingLess(p1) }")

        val allocSrc =
            """
            pub struct Buffer {
                buf: Box<[MaybeUninit<u8>]>,
                pos: usize,
            }
            impl Buffer {
                pub fn with_capacity(capacity: usize) -> Self {
                    let buf = Box::new_uninit_slice(capacity);
                    Self { buf, pos: 0 }
                }
                pub fn try_with_capacity(capacity: usize) -> Result<Self, AllocError> {
                    match Box::try_new_uninit_slice(capacity) {
                        Ok(buf) => Ok(Self { buf, pos: 0 }),
                        Err(e) => Err(e),
                    }
                }
            }
            pub fn total_io_len(bufs: &mut [IoSliceMut<'_>]) -> usize {
                bufs.iter().map(|b| b.len()).sum::<usize>()
            }
            pub struct MyBufWriter<W> {
                inner: W,
            }
            impl<W> MyBufWriter<W> {
                pub fn get_mut(&mut self) -> &mut W {
                    &mut self.inner
                }
                pub fn flush_all(&mut self, buf: &[u8]) {
                    self.get_mut().write_all(buf);
                }
            }
            pub struct Iter<T> {
                pub items: Vec<T>,
            }
            pub struct MiniDeque<T> {
                pub items: Vec<T>,
            }
            impl<T> MiniDeque<T> {
                pub fn iter(&self) -> Iter<T> {
                    Iter { items: Vec::new() }
                }
                pub fn clone_via_iter(&self) -> Vec<T> {
                    let mut out = Vec::new();
                    out.extend(self.iter().cloned());
                    out
                }
                pub fn write_iter(&mut self, iter: impl Iterator<Item = T>) {
                    iter.enumerate().for_each(|(i, element)| {
                        let _ = (i, element);
                    });
                }
                pub fn list_try_fold<B, F, R>(head: &[T], init: B, f: F) -> R
                where
                    F: FnMut(B, T) -> R,
                    R: Try<Output = B>,
                {
                    head.iter().map(|x| x).try_fold(init, f)
                }
            }
            """.trimIndent()
        val allocMeta = buildCrateRawAbiMetadataFromSources(listOf("alloc_wave46.rs" to allocSrc), splitModuleRoots = true)
        val allocKt =
            renderSingleKotlinFile(
                allocSrc,
                FileHeaderContext(
                    packageName = "$allocNs.collections.vecdeque",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = allocNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(allocMeta),
            ).text
        assertContains(allocKt, "Box.newUninitSlice<UByte>(capacity, PrimitiveLayouts.U8).deref().toMutableList()")
        assertContains(allocKt, "Box.tryNewUninitSlice<UByte>(capacity, PrimitiveLayouts.U8).map { boxSlice -> boxSlice.deref().toMutableList() }")
        assertContains(allocKt, "b.deref().size")
        assertContains(allocKt, "this.getMut().get().writeAll(buf)")
        assertContains(allocKt, "this.iter().map { it.clone() }")
        assertContains(allocKt, "iter.asSequence().mapIndexed { index, item -> Pair(index, item) }")
        assertContains(allocKt, "for (tryFoldItem")
    }

    @Test
    fun wave47ZeroErrorTargetsLineWriterWrappedIndexBufReadExtractIfBufferIntoIterIterAndCmp() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val cmpSrc =
            """
            use crate::cmp::{Ordering, PartialOrd, Ord};
            use crate::ops::ControlFlow;

            type AlwaysBreak<B> = ControlFlow<B, !>;

            pub trait Ord {
                fn cmp(&self, other: &Self) -> Ordering;
            }
            trait UnsignedBytewiseOrd: Ord {}
            impl UnsignedBytewiseOrd for u8 {}

            fn chaining_impl<A: PartialOrd, B, C>(
                left: &[A],
                right: &[A],
                elem_chain: impl Fn(&A, &A) -> ControlFlow<B, ()>,
                len_chain: impl Fn(&usize, &usize) -> ControlFlow<B, C>,
            ) -> ControlFlow<B, C> {
                for i in 0..left.len() {
                    elem_chain(&left[i], &right[i])?;
                }
                len_chain(&left.len(), &right.len())
            }
            pub fn partial_compare_slices<A: PartialOrd>(left: &[A], right: &[A]) -> Option<Ordering> {
                let elem_chain = |a, b| match PartialOrd::partial_cmp(a, b) {
                    Some(Ordering::Equal) => ControlFlow::Continue(()),
                    non_eq => ControlFlow::Break(non_eq),
                };
                let len_chain = |a: &_, b: &_| ControlFlow::Break(usize::partial_cmp(a, b));
                let AlwaysBreak::Break(b) = chaining_impl(left, right, elem_chain, len_chain);
                b
            }
            pub fn chain_less_slices<A: PartialOrd>(left: &[A], right: &[A]) -> ControlFlow<bool, ()> {
                chaining_impl(left, right, PartialOrd::__chaining_less, usize::__chaining_less)
            }
            pub trait SliceChain {
                fn chaining_less(left: &[Self], right: &[Self]) -> ControlFlow<bool, ()>;
            }
            impl<A: PartialOrd + UnsignedBytewiseOrd> SliceChain for A {
                fn chaining_less(left: &[Self], right: &[Self]) -> ControlFlow<bool, ()> {
                    let _ = (left, right);
                    ControlFlow::Continue(())
                }
            }
            """.trimIndent()
        val cmpMeta = buildCrateRawAbiMetadataFromSources(listOf("slice/cmp.rs" to cmpSrc), splitModuleRoots = true)
        val cmpKt =
            renderSingleKotlinFile(
                cmpSrc,
                FileHeaderContext(
                    packageName = "$coreNs.slice.cmp",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(cmpMeta),
            ).text
        assertContains(cmpKt, "{ a: Usize, b: Usize -> ControlFlow.Break<Ordering?, Nothing>(")
        assertContains(cmpKt, "ControlFlow.Continue<Ordering?, Unit>(Unit)")
        assertContains(cmpKt, "ControlFlow.Break<Ordering?, Unit>(nonEq)")
        assertContains(cmpKt, "{ p0: A, p1: A -> p0.chainingLess(p1) }")
        assertContains(cmpKt, "{ p0: Usize, p1: Usize -> p0.chainingLess(p1) }")
        assertContains(cmpKt, "A : Ord<A>")

        val bufWriterSrc =
            """
            pub struct BufWriter<W> {
                inner: W,
            }
            impl<W> BufWriter<W> {
                pub fn get_mut(&mut self) -> &mut W {
                    &mut self.inner
                }
            }
            """.trimIndent()
        val specFromIterSrc =
            """
            use super::VecDeque;
            pub trait SpecFromIter<T, I> {
                fn spec_from_iter(iterator: I) -> Self;
            }
            impl<T, I: Iterator<Item = T>> SpecFromIter<T, I> for VecDeque<T> {
                fn spec_from_iter(iterator: I) -> Self {
                    let _ = iterator;
                    VecDeque { items: Vec::new() }
                }
            }
            """.trimIndent()
        val allocSrc =
            """
            use core::mem::MaybeUninit;
            use core::ops::{Add, Range, RangeBounds};
            use core::slice;
            use crate::bufwriter::BufWriter;
            use self::spec_from_iter::SpecFromIter;

            pub struct WrappedIndex(usize);
            impl WrappedIndex {
                pub fn add(&self, offset: usize) -> WrappedIndex {
                    WrappedIndex(self.0 + offset)
                }
            }
            impl Add<usize> for WrappedIndex {
                type Output = usize;
                fn add(self, rhs: usize) -> usize {
                    self.0 + rhs
                }
            }
            pub struct LineWriter<W> {
                inner: BufWriter<W>,
            }
            impl<W> LineWriter<W> {
                pub fn get_mut(&mut self) -> &mut W {
                    self.inner.get_mut()
                }
            }
            pub struct Split<B>(B, u8);
            pub fn make_split<B>(buf: B, byte: u8) -> Split<B> {
                Split(buf, byte)
            }
            pub trait BufRead: Sized {
                fn split(self, byte: u8) -> Split<Self> {
                    make_split(self, byte)
                }
            }
            pub struct Buffer {
                buf: Box<[MaybeUninit<u8>]>,
                pos: usize,
                filled: usize,
            }
            impl Buffer {
                pub fn backshift(&mut self) {
                    self.buf.copy_within(self.pos..self.filled, 0);
                }
            }
            pub fn resolve_range<R: RangeBounds<usize>>(range: R, old_len: usize) -> (usize, usize) {
                let Range { start, end } = slice::range(range, ..old_len);
                (start, end)
            }
            pub struct VecDeque<T> {
                pub items: Vec<T>,
            }
            impl<T> VecDeque<T> {
                pub fn pop_front(&mut self) -> Option<T> { None }
                fn buffer_range(&mut self) -> *mut [T] { core::ptr::slice_from_raw_parts_mut(core::ptr::null_mut(), 0) }
                pub fn range_mut_slices(&mut self) -> (core::slice::IterMut<'_, T>, core::slice::IterMut<'_, T>) {
                    let (a, b) = unsafe { (&mut *self.buffer_range(), &mut *self.buffer_range()) };
                    (a.iter_mut(), b.iter_mut())
                }
            }
            impl<T> core::iter::FromIterator<T> for VecDeque<T> {
                fn from_iter<I: IntoIterator<Item = T>>(iter: I) -> VecDeque<T> {
                    SpecFromIter::spec_from_iter(iter.into_iter())
                }
            }
            pub struct ArrayIter<T>(Vec<MaybeUninit<T>>);
            impl<T> ArrayIter<T> {
                pub fn new_unchecked<const N: usize>(buf: [MaybeUninit<T>; N], alive: Range<usize>) -> Self {
                    let _ = (buf, alive);
                    ArrayIter(Vec::new())
                }
            }
            pub struct IntoIter<T> {
                inner: VecDeque<T>,
            }
            impl<T> IntoIter<T> {
                pub fn next(&mut self) -> Option<T> {
                    self.inner.pop_front()
                }
                pub fn next_chunk<const N: usize>(&mut self, flag: bool, init: usize) -> Result<[T; N], ArrayIter<T>> {
                    let raw_arr = [const { MaybeUninit::uninit() }; N];
                    if flag {
                        Ok(unsafe { raw_arr.transpose().assume_init() })
                    } else {
                        Err(ArrayIter::new_unchecked(raw_arr, 0..init))
                    }
                }
            }
            pub struct DequeIter<'a, T> {
                i1: core::slice::Iter<'a, T>,
            }
            impl<'a, T> DequeIter<'a, T> {
                pub fn advance_by(&mut self, n: usize) -> Result<(), NonZero<usize>> {
                    let rem = self.i1.advance_by(n);
                    match rem {
                        Ok(()) => Ok(()),
                        Err(k) => self.i1.advance_by(k.get()),
                    }
                }
            }
            """.trimIndent()
        val allocMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "bufwriter.rs" to bufWriterSrc,
                    "collections/vec_deque/spec_from_iter.rs" to specFromIterSrc,
                    "collections/vec_deque/mod.rs" to allocSrc,
                ),
                splitModuleRoots = true,
            )
        val allocKt =
            renderSingleKotlinFile(
                allocSrc,
                FileHeaderContext(
                    packageName = "$allocNs.collections.vecdeque",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = allocNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(allocMeta),
            ).text
        assertFalse("class WrappedIndex" in allocKt && ": Add<Int, Int>" in allocKt, allocKt)
        assertContains(allocKt, "this.inner.getMut().get()")
        assertContains(allocKt, "makeSplit((this as T), byte)")
        assertContains(allocKt, "import $coreNs.slice.copyWithin")
        assertContains(allocKt, "run { val rStart: Usize = this.pos; val rEnd: Usize = this.filled; object : RangeBounds<Usize>")
        assertContains(allocKt, "val sliceBoundEnd = oldLen")
        assertContains(allocKt, "Range(sliceStart, sliceEnd)")
        assertContains(allocKt, "this.inner.popFront()")
        assertFalse("this.inner.removeFirstOrNull()" in allocKt, allocKt)
        assertContains(allocKt, "NonZero.newUnchecked(")
        assertContains(allocKt, "MaybeUninit.uninit(NativeHandleTypeLayout<T>())")
        assertContains(allocKt, "rawArr.map { it.assumeInit() }")
        assertContains(allocKt, "ArrayIter.newUnchecked(rawArr, Range(start = 0u.toUsize(), end = init)")
        assertContains(allocKt, "specFromIterVecDequeT(iter.iterator())")
        assertFalse("(a).read()" in allocKt, allocKt)
    }

    @Test
    fun wave48ZeroErrorTargetsCmpBufReadGenericDrainLineWriterShimBufWriterBufReaderAndVecDeque() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val cmpSrc =
            """
            pub trait PartialEq<Rhs = Self> {
                fn eq(&self, other: &Rhs) -> bool;
            }
            trait BytewiseEq<Rhs = Self>: PartialEq<Rhs> {}
            impl BytewiseEq for u8 {}
            pub trait SlicePartialEq<B> {
                fn equal_same_length(lhs: *const Self, rhs: *const B, len: usize) -> bool;
            }
            impl<A: BytewiseEq> SlicePartialEq<A> for A {
                fn equal_same_length(lhs: *const A, rhs: *const A, len: usize) -> bool {
                    let _ = (lhs, rhs, len);
                    true
                }
            }
            """.trimIndent()
        val cmpMeta = buildCrateRawAbiMetadataFromSources(listOf("slice/cmp.rs" to cmpSrc), splitModuleRoots = true)
        val cmpKt =
            renderSingleKotlinFile(
                cmpSrc,
                FileHeaderContext(
                    packageName = "$coreNs.slice.cmp",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(cmpMeta),
            ).text
        assertContains(cmpKt, "A : PartialEq<A>")
        assertFalse("A : PartialEq<Rhs>" in cmpKt, cmpKt)

        val bufWriterSrc =
            """
            pub struct BufWriter<W> {
                inner: W,
                buf: Vec<u8>,
            }
            impl<W> BufWriter<W> {
                pub fn get_mut(&mut self) -> &mut W {
                    &mut self.inner
                }
                pub fn buffer_mut(&mut self) -> &mut Vec<u8> {
                    &mut self.buf
                }
                pub fn write_to_buf(&mut self, buf: &[u8]) -> usize {
                    buf.len()
                }
            }
            """.trimIndent()
        val utilSrc =
            """
            pub struct Split<B>(B, u8);
            pub struct Lines<B>(B);
            pub fn split<B>(buf: B, byte: u8) -> Split<B> {
                Split(buf, byte)
            }
            pub fn lines<B>(buf: B) -> Lines<B> {
                Lines(buf)
            }
            """.trimIndent()
        val allocSrc =
            """
            use core::io::IoSlice;
            use core::io::SizeHint;
            use core::ops::Try;
            use core::ptr::NonNull;
            use crate::bufwriter::BufWriter;
            use crate::util::{Split, Lines, split, lines};

            pub trait BufRead: Sized {
                fn fill_buf(&mut self) -> &[u8];
                fn split(self, byte: u8) -> Split<Self> {
                    split(self, byte)
                }
                fn lines(self) -> Lines<Self> {
                    lines(self)
                }
            }
            pub fn copy_from_buf<W>(writer: &mut BufWriter<W>) -> usize {
                let buf = writer.buffer_mut();
                buf.len()
            }
            pub struct BufReader<R> {
                inner: R,
            }
            impl<R> BufReader<R> {
                pub fn get_ref(&self) -> &R {
                    &self.inner
                }
            }
            impl<T> SizeHint for BufReader<T> {
                fn lower_bound(&self) -> usize {
                    SizeHint::lower_bound(self.get_ref())
                }
            }
            pub struct LineWriterShim<'a, W> {
                buffer: &'a mut BufWriter<W>,
            }
            impl<'a, W> LineWriterShim<'a, W> {
                pub fn scan_and_buffer(&mut self, bufs: &[IoSlice<'_>]) -> (Option<usize>, usize) {
                    let last = bufs.iter().enumerate().rev().find_map(|(i, buf)| {
                        if buf.is_empty() { None } else { Some(i) }
                    });
                    let buffered: usize = bufs
                        .iter()
                        .filter(|buf| !buf.is_empty())
                        .map(|buf| self.buffer.write_to_buf(buf))
                        .sum();
                    (last, buffered)
                }
                pub fn find_first_nonempty(&mut self, bufs: &[IoSlice<'_>]) -> usize {
                    let mut iter = bufs.iter();
                    if let Some(buf) = iter.by_ref().find(|&buf| !buf.is_empty()) {
                        self.buffer.write_to_buf(buf)
                    } else {
                        0
                    }
                }
            }
            pub struct VecDeque<T> {
                pub head: usize,
                pub len: usize,
            }
            impl<T> VecDeque<T> {
                fn ptr(&self) -> *mut T { core::ptr::null_mut() }
                pub fn swap_elems(&mut self, i: usize, j: usize) {
                    unsafe {
                        core::ptr::swap(self.ptr().add(i), self.ptr().add(j));
                    }
                }
                pub fn prepend<I: IntoIterator<Item = T>>(&mut self, other: I)
                where
                    I::IntoIter: DoubleEndedIterator,
                {
                    let _rev = other.into_iter().rev();
                }
            }
            pub struct Drain<'a, T: 'a> {
                deque: NonNull<VecDeque<T>>,
            }
            impl<T> Drop for Drain<'_, T> {
                fn drop(&mut self) {
                    struct DropGuard<'r, 'a, T>(&'r mut Drain<'a, T>);
                    impl<T> Drop for DropGuard<'_, '_, T> {
                        fn drop(&mut self) {
                            let source_deque = unsafe { self.0.deque.as_mut() };
                            let _h = source_deque.head;
                        }
                    }
                    let _g = DropGuard(self);
                }
            }
            pub struct DequeIter<'a, T> {
                i1: core::slice::Iter<'a, T>,
            }
            impl<'a, T> DequeIter<'a, T> {
                pub fn try_fold_items<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    F: FnMut(B, &T) -> R,
                    R: Try<Output = B>,
                {
                    let acc = self.i1.try_fold(init, &mut f)?;
                    self.i1.try_fold(acc, f)
                }
                pub fn advance_arm(&mut self, flag: bool, n: usize) -> Result<(), core::num::NonZero<usize>> {
                    if flag {
                        Ok(())
                    } else {
                        self.i1.advance_by(n)
                    }
                }
            }
            """.trimIndent()
        val allocMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf("bufwriter.rs" to bufWriterSrc, "util.rs" to utilSrc, "alloc_wave48.rs" to allocSrc),
                splitModuleRoots = true,
            )
        val allocKt =
            renderSingleKotlinFile(
                allocSrc,
                FileHeaderContext(
                    packageName = "$allocNs.io.wave48",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = allocNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                    externalCrateSymbolPackages = mapOf("core" to mapOf("SizeHint" to listOf("$coreNs.io.sizehint"))),
                ).withCrateMetadata(allocMeta),
            ).text
        assertContains(allocKt, "split((this as T), byte)")
        assertContains(allocKt, "lines((this as T))")
        assertContains(allocKt, "buf.len()")
        assertFalse("buf.get().len()" in allocKt, allocKt)
        assertContains(allocKt, "import $coreNs.io.sizehint.lowerBound")
        assertContains(allocKt, ".asReversed().firstNotNullOfOrNull(")
        assertContains(allocKt, "this.buffer.writeToBuf(buf.deref())")
        assertContains(allocKt, "while (iter.isNotEmpty())")
        assertContains(allocKt, "swap<T>(")
        assertContains(allocKt, "other.iterator().asSequence().toList().asReversed()")
        assertContains(allocKt, "this.value.deque.asMut<VecDeque<T, Global>>()")
        assertContains(allocKt, "run<R> { var tryFoldAcc")
        assertContains(allocKt, "Result.Err<Unit, NonZero<Usize, NonZeroUsizeInner>>(NonZero.newUnchecked(")
    }

    @Test
    fun wave49WhenVarHoistBufReadEmptySimpleIntoIterRangeAndTransposeBufWriterDrainPartitionPointUtilAndIter() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val utilSrc =
            """
            pub struct Split<B>(B, u8);
            pub struct Lines<B>(B);
            pub fn split<B>(buf: B, byte: u8) -> Split<B> {
                Split(buf, byte)
            }
            pub fn lines<B>(buf: B) -> Lines<B> {
                Lines(buf)
            }
            """.trimIndent()
        val btreeMapSrc =
            """
            pub struct Range<K, V>(K, V);
            """.trimIndent()
        val allocSrc =
            """
            use core::io::IoSlice;
            use core::mem::{ManuallyDrop, MaybeUninit};
            use core::ops::{Range, Try};
            use crate::util::{Split, Lines, split, lines};

            pub trait BufRead: Sized {
                fn fill_buf(&mut self) -> &[u8];
                fn split(self, byte: u8) -> Split<Self>
                where
                    Self: Sized,
                {
                    split(self, byte)
                }
                fn lines(self) -> Lines<Self>
                where
                    Self: Sized,
                {
                    lines(self)
                }
            }

            pub struct WriterPanicked {
                buf: Vec<u8>,
            }
            pub struct BufWriter<W: core::io::Write> {
                buf: Vec<u8>,
                panicked: bool,
                inner: W,
            }
            impl<W: core::io::Write> BufWriter<W> {
                pub fn get_mut(&mut self) -> &mut W {
                    &mut self.inner
                }
                pub fn into_parts(self) -> Result<Vec<u8>, WriterPanicked> {
                    let mut this = ManuallyDrop::new(self);
                    let buf = core::mem::take(&mut this.buf);
                    let res = if !this.panicked { Ok(buf) } else { Err(WriterPanicked { buf }) };
                    res
                }
                pub fn backshift(&mut self, written: usize) {
                    self.buf.as_mut_slice().copy_within(written.., 0);
                }
                pub fn write_first(&mut self, bufs: &[IoSlice<'_>]) -> Result<usize, ()> {
                    let mut iter = bufs.iter();
                    if let Some(buf) = iter.by_ref().find(|&b| !b.is_empty()) {
                        let _ = self.get_mut().write(buf);
                        Ok(buf.len())
                    } else {
                        Ok(0)
                    }
                }
                pub fn try_new_buf(inner: W) -> Result<BufWriter<W>, ()> {
                    let buf = Vec::try_with_capacity(64).map_err(|_| ())?;
                    Ok(BufWriter { buf, panicked: false, inner })
                }
            }

            pub struct TakeExt<T> {
                pub limit: u64,
                pub inner: T,
            }
            impl<T> TakeExt<T> {
                pub fn is_done(&self) -> bool {
                    self.limit == 0
                }
            }
            pub fn fill_uninit_bytes(unfilled: &mut [MaybeUninit<u8>]) {
                unfilled.write_filled(0);
            }

            pub struct Drain<T> {
                pub remaining: usize,
            }
            impl<T> Drain<T> {
                pub fn drop_with_guard(&mut self) {
                    struct DropGuard<'a, T>(&'a mut Drain<T>);
                    let guard = DropGuard(self);
                    if guard.0.remaining != 0 {
                        guard.0.remaining = 0;
                    }
                }
            }

            pub fn find_partition<T>(back: &[T], pred: impl Fn(&T) -> bool) -> usize {
                back.partition_point(pred)
            }
            pub fn drop_slice_ptr<T>(back: &mut [T], begin: usize) {
                let drop_back: *mut [T] = &mut back[begin..];
                let drop_front = unsafe { back.get_unchecked_mut(begin..) as *mut _ };
                unsafe {
                    core::ptr::drop_in_place(drop_back);
                    core::ptr::drop_in_place(drop_front);
                };
            }
            pub struct ArrayIter<T>(Vec<MaybeUninit<T>>);
            impl<T> ArrayIter<T> {
                pub fn new_unchecked<const N: usize>(buf: [MaybeUninit<T>; N], alive: Range<usize>) -> Self {
                    let _ = (buf, alive);
                    ArrayIter(Vec::new())
                }
            }
            pub fn into_iter_chunk<T, const N: usize>(flag: bool, init: usize) -> Result<[T; N], ArrayIter<T>> {
                let raw_arr = [const { MaybeUninit::uninit() }; N];
                if flag {
                    Ok(unsafe { raw_arr.transpose().assume_init() })
                } else {
                    Err(ArrayIter::new_unchecked(raw_arr, 0..init))
                }
            }

            pub struct DequeIter<'a, T> {
                i1: core::slice::IterMut<'a, T>,
            }
            impl<'a, T> DequeIter<'a, T> {
                pub fn as_mut_slice_ref(&mut self) -> &mut [T] {
                    self.i1.as_mut_slice()
                }
                pub fn rfold_items<B>(&mut self, init: B, f: impl FnMut(B, &mut T) -> B) -> B {
                    self.i1.rfold(init, f)
                }
                pub fn advance_back(&mut self, n: usize) -> Result<(), core::num::NonZero<usize>> {
                    self.i1.advance_back_by(n)
                }
                pub fn try_rfold_items<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    F: FnMut(B, &mut T) -> R,
                    R: Try<Output = B>,
                {
                    let acc = self.i1.try_rfold(init, &mut f)?;
                    self.i1.try_rfold(acc, f)
                }
            }
            """.trimIndent()
        val allocMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf("util.rs" to utilSrc, "collections/btree/map.rs" to btreeMapSrc, "alloc_wave49.rs" to allocSrc),
                splitModuleRoots = true,
            )
        val allocKt =
            renderSingleKotlinFile(
                allocSrc,
                FileHeaderContext(
                    packageName = "$allocNs.io.wave49",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = allocNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                    externalCrateFnParamSimpleTypes = mapOf("Write.write#1" to listOf("List<UByte>")),
                ).withCrateMetadata(allocMeta),
            ).text
        assertContains(allocKt, "split((this as T), byte)")
        assertContains(allocKt, "lines((this as T))")
        assertContains(allocKt, "Result.Ok<Vec<UByte, Global>, WriterPanicked>(buf)")
        assertContains(allocKt, "Result.Err<Vec<UByte, Global>, WriterPanicked>(WriterPanicked(buf = buf))")
        assertContains(allocKt, "run { val lentVec = this.buf; object : AbstractMutableList<UByte>()")
        assertContains(allocKt, "}.copyWithin(")
        assertContains(allocKt, "this.getMut().get().write(buf.deref())")
        assertContains(allocKt, "Vec.tryWithCapacity<UByte>(64)")
        assertFalse("when (val matchVal = run { var " in allocKt, allocKt)
        assertFalse("when (val tryBranch = (run<R> { var " in allocKt, allocKt)
        assertContains(allocKt, "this.limit == 0uL")
        assertContains(allocKt, ": UByte = 0u.toUByte()")
        assertContains(allocKt, "guard.value.remaining")
        assertFalse("guard.first.remaining" in allocKt, allocKt)
        assertContains(allocKt, "import $coreNs.slice.partitionPoint")
        assertContains(allocKt, "dropInPlace(dropBack)")
        assertContains(allocKt, "dropInPlace(dropFront)")
        assertContains(allocKt, "rawArr.map { it.assumeInit() }")
        assertFalse("import $allocNs.collections.btree.map.Range" in allocKt, allocKt)
        assertContains(allocKt, "asMutSliceRef(): MutableList<T> = this.i1\n")
        assertContains(allocKt, "this.i1.asReversed().fold(init, f)")
        assertContains(allocKt, "this.i1.removeLast()")
    }

    @Test
    fun wave50ZeroErrorTargetsIntoIterBufReadDrainIterUtilAndHighMultiplierClusters() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val btreeNodeSrc =
            """
            const B: usize = 6;
            """.trimIndent()
        val btreeMapSrc =
            """
            pub struct Range<K, V>(K, V);
            """.trimIndent()
        val boxSrc =
            """
            pub struct Box<T, A>(T, A);
            impl<T, A> core::convert::From<Box<T, A>> for core::ptr::NonNull<T> {
                fn from(b: Box<T, A>) -> Self {
                    let _ = b;
                    core::ptr::NonNull::dangling()
                }
            }
            """.trimIndent()
        val utilSrc =
            """
            pub struct Split<B> {
                pub buf: B,
                pub delim: u8,
            }
            pub struct Lines<B> {
                pub buf: B,
            }
            pub(super) const fn split<B>(buf: B, delim: u8) -> Split<B> {
                Split { buf, delim }
            }
            pub(super) const fn lines<B>(buf: B) -> Lines<B> {
                Lines { buf }
            }
            """.trimIndent()
        val allocSrc =
            """
            use core::io::{BorrowedCursor, IoSlice, IoSliceMut, SizeHint};
            use core::iter::TrustedRandomAccessNoCoerce;
            use core::mem::{self, MaybeUninit};
            use core::num::NonZero;
            use core::ptr::NonNull;
            use core::slice;
            use crate::io::util::{Split, Lines, split, lines};

            pub type IoResult<T> = core::result::Result<T, core::io::error::Error>;

            pub trait Read {
                fn read(&mut self, buf: &mut [u8]) -> IoResult<usize>;
            }

            pub trait Write {
                fn write_all_vectored(&mut self, bufs: &mut [IoSlice<'_>]) -> IoResult<()>;
            }

            pub trait BufRead: Read {
                fn fill_buf(&mut self) -> IoResult<&[u8]>;
                fn read_until(&mut self, byte: u8, buf: &mut Vec<u8>) -> IoResult<usize>;
                fn split(self, byte: u8) -> Split<Self>
                where
                    Self: Sized,
                {
                    split(self, byte)
                }
                fn lines(self) -> Lines<Self>
                where
                    Self: Sized,
                {
                    lines(self)
                }
            }

            pub struct ArrayIter<T>(Vec<MaybeUninit<T>>);
            impl<T> ArrayIter<T> {
                pub fn new_unchecked<const N: usize>(buf: [MaybeUninit<T>; N], alive: core::ops::Range<usize>) -> Self {
                    let _ = (buf, alive);
                    ArrayIter(Vec::new())
                }
            }
            pub fn into_iter_range<T, const N: usize>(init: usize) -> ArrayIter<T> {
                let raw_arr = [const { MaybeUninit::uninit() }; N];
                ArrayIter::new_unchecked(raw_arr, 0..init)
            }

            pub struct FakeDeque<T> {
                pub len: usize,
            }
            impl<T> FakeDeque<T> {
                pub fn slice_ranges<R: core::ops::RangeBounds<usize>>(&self, range: R, len: usize) -> (usize, usize) {
                    let _ = (range, len);
                    (0, 0)
                }
            }
            pub struct Drain<T> {
                pub deque: NonNull<FakeDeque<T>>,
                pub idx: usize,
                pub remaining: usize,
            }
            impl<T> Drain<T> {
                pub fn new(deque: &mut FakeDeque<T>) -> Self {
                    Drain { deque: NonNull::from(deque), idx: 0, remaining: 0 }
                }
                pub fn as_slices(&self, deque: &FakeDeque<T>) -> (usize, usize) {
                    let logical_remaining_range = self.idx..self.idx + self.remaining;
                    deque.slice_ranges(logical_remaining_range.clone(), logical_remaining_range.end)
                }
            }

            pub struct DequeIter<'a, T> {
                i1: core::slice::IterMut<'a, T>,
                i2: core::slice::IterMut<'a, T>,
            }
            unsafe impl<T> TrustedRandomAccessNoCoerce for DequeIter<'_, T> {
                const MAY_HAVE_SIDE_EFFECT: bool = false;
            }
            impl<'a, T> DequeIter<'a, T> {
                pub fn into_slices(self) -> (&'a mut [T], &'a mut [T]) {
                    (self.i1.into_slice(), self.i2.into_slice())
                }
                pub fn __iterator_get_unchecked(&mut self, idx: usize) -> &'a mut T {
                    let i1_len = self.i1.len();
                    if idx < i1_len {
                        unsafe { self.i1.__iterator_get_unchecked(idx) }
                    } else {
                        unsafe { self.i2.__iterator_get_unchecked(idx - i1_len) }
                    }
                }
                pub fn advance_by(&mut self, n: usize) -> Result<(), NonZero<usize>> {
                    match self.i1.advance_by(n) {
                        Ok(()) => Ok(()),
                        Err(n) => {
                            mem::swap(&mut self.i1, &mut self.i2);
                            self.i1.advance_by(n.get())
                        }
                    }
                }
            }

            pub struct Repeat {
                byte: u8,
            }
            impl Repeat {
                pub fn read(&mut self, buf: &mut [u8]) -> IoResult<usize> {
                    Ok(buf.len())
                }
                pub fn read_buf(&mut self, mut buf: BorrowedCursor<'_>) -> IoResult<()> {
                    buf.as_mut().write_filled(self.byte);
                    Ok(())
                }
                pub fn read_vectored(&mut self, bufs: &mut [IoSliceMut<'_>]) -> IoResult<usize> {
                    let mut n = 0;
                    for buf in bufs {
                        n += self.read(buf)?;
                    }
                    Ok(n)
                }
            }

            pub fn take_fill(mut buf: BorrowedCursor<'_>, limit: usize) {
                let unfilled_before_advance = buf.as_mut();
                unfilled_before_advance[limit..].write_filled(0);
            }

            pub fn bytes_size_hint<R: Read>(inner: &R) -> (usize, Option<usize>) {
                SizeHint::size_hint(inner)
            }

            pub fn inlined_slow_read_byte<R: Read>(reader: &mut R) -> Option<IoResult<u8>> {
                let mut byte = 0;
                loop {
                    return match reader.read(slice::from_mut(&mut byte)) {
                        Ok(0) => None,
                        Ok(_) => Some(Ok(byte)),
                        Err(e) => Some(Err(e)),
                    };
                }
            }

            pub fn split_next<B: BufRead>(buf_reader: &mut B, delim: u8) -> Option<IoResult<Vec<u8>>> {
                let mut buf = Vec::new();
                match buf_reader.read_until(delim, &mut buf) {
                    Ok(0) => None,
                    Ok(_) => Some(Ok(buf)),
                    Err(e) => Some(Err(e)),
                }
            }

            pub struct Dropper<'a, T>(&'a mut [T]);
            pub fn drop_back_mut<T>(back: &mut [T]) {
                let drop_back = back as *mut _;
                let _back_dropper = Dropper(unsafe { &mut *drop_back });
            }

            pub fn rev_range_and_iter(count1: usize, count2: usize) -> usize {
                let mut sum = 0;
                for offset in (0..count1).rev() {
                    sum += offset;
                }
                let mut iter = (0..count2).rev();
                if let Some(first) = iter.next() {
                    sum += first;
                    for rest in iter {
                        sum += rest;
                    }
                }
                sum
            }

            pub fn copy_vectored<W: Write>(to: &mut W, front: &[u8], back: &[u8]) -> IoResult<()> {
                let mut bufs = [IoSlice::new(front), IoSlice::new(back)];
                to.write_all_vectored(&mut bufs)
            }

            pub struct Custom;
            impl Custom {
                pub fn from_raw(drop_fn: fn(NonNull<u8>)) {
                    let _ = drop_fn;
                }
            }
            pub fn convert_oom_and_drop_fn() -> core::io::error::Error {
                fn drop_box_raw<T>(ptr: NonNull<u8>) {
                    let _ = ptr;
                }
                Custom::from_raw(drop_box_raw::<Custom>);
                core::io::error::ErrorKind::OutOfMemory.into()
            }
            """.trimIndent()
        val allocMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "collections/btree/node.rs" to btreeNodeSrc,
                    "collections/btree/map.rs" to btreeMapSrc,
                    "boxed.rs" to boxSrc,
                    "io/util.rs" to utilSrc,
                    "alloc_wave50.rs" to allocSrc,
                ),
                splitModuleRoots = true,
            )
        val allocKt =
            renderSingleKotlinFile(
                allocSrc,
                FileHeaderContext(
                    packageName = "$allocNs.wave50",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = allocNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                    externalTraitConstTypes = mapOf("TrustedRandomAccessNoCoerce.MAY_HAVE_SIDE_EFFECT" to "Boolean"),
                    externalCrateSymbolPackages =
                        mapOf(
                            coreNs to
                                mapOf(
                                    "SizeHint" to listOf("$coreNs.io.sizehint"),
                                    "lowerBound" to listOf("$coreNs.io.sizehint"),
                                    "upperBound" to listOf("$coreNs.io.sizehint"),
                                    "Error" to listOf("$coreNs.io.error"),
                                    "ErrorKind" to listOf("$coreNs.io.error"),
                                ),
                        ),
                    externalCrateFnParamSimpleTypes =
                        mapOf(
                            "Error.from#1" to listOf("ErrorKind"),
                            "$coreNs.io.error.Error.from#1" to listOf("ErrorKind"),
                            "Read.read#1" to listOf("MutableList<UByte>"),
                        ),
                ).withCrateMetadata(allocMeta),
            ).text
        assertFalse("import $allocNs.collections.btree.map.Range" in allocKt, allocKt)
        assertContains(allocKt, "import $coreNs.ops.range.Range")
        assertContains(allocKt, "split((this as T), byte)")
        assertContains(allocKt, "lines((this as T))")
        assertContains(allocKt, "Range(start = this.idx, end = this.idx + this.remaining)")
        assertContains(allocKt, "NonNull.from(deque)")
        assertFalse("fromNonNullT(deque)" in allocKt, allocKt)
        assertContains(allocKt, "public override val MAY_HAVE_SIDE_EFFECT: Boolean\n        get() = Companion.MAY_HAVE_SIDE_EFFECT")
        assertContains(allocKt, "this.i1[idx]")
        assertContains(allocKt, "this.i2[idx - i1Len]")
        assertFalse("underlyingIteratorGetUnchecked" in allocKt, allocKt)
        assertContains(allocKt, "this.i1.toMutableList()")
        assertContains(allocKt, "this.i2.toMutableList()")
        assertFalse("repeat(minOf(n1.get()" in allocKt, allocKt)
        assertContains(allocKt, "this.read(buf.derefMut())")
        assertContains(allocKt, "Pair(inner.lowerBound(), inner.upperBound())")
        assertContains(allocKt, "stackFrame.alloc(PrimitiveLayouts.U8, 0u.toUByte())")
        assertContains(allocKt, "linearMutSliceView(")
        assertContains(allocKt, "Vec.new<UByte>(PrimitiveLayouts.U8)")
        assertContains(allocKt, "Dropper(rustDerefPtr<MutableList<T>>(dropBack))")
        assertContains(allocKt, "for (offset in (0u.toUsize() until count1).reversed()) {")
        assertContains(allocKt, "ArrayDeque((0u.toUsize() until count2).asIterable().reversed())")
        assertContains(allocKt, "iter.removeFirstOrNull()")
        assertContains(allocKt, "mutableListOf(IoSlice.new(front), IoSlice.new(back))")
        assertContains(allocKt, "{ arg0 -> dropBoxRaw<Custom>(arg0) }")
        assertContains(allocKt, "Error.from(ErrorKind.OutOfMemory)")
    }

    @Test
    fun wave51UtilDrainSpliceImplsGenericSpecFromIterAndIfTupleDropperLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val drainDeclSrc =
            """
            use core::ptr::NonNull;
            pub struct FakeDeque<T, A>(T, A);
            pub struct Drain<T, A> {
                pub deque: NonNull<FakeDeque<T, A>>,
                pub drain_len: usize,
            }
            """.trimIndent()
        val intoIterDeclSrc =
            """
            pub struct IntoIter<T, A = crate::alloc::Global>(T, A);
            """.trimIndent()
        val boxSrc =
            """
            pub struct Box<T, A>(T, A);
            impl<T, A> core::convert::From<Box<T, A>> for core::ptr::NonNull<T> {
                fn from(b: Box<T, A>) -> Self {
                    let _ = b;
                    core::ptr::NonNull::dangling()
                }
            }
            """.trimIndent()
        val waveSrc =
            """
            use core::io::{BorrowedBuf, IoSlice};
            use core::mem::MaybeUninit;
            use core::ops::RangeBounds;
            use core::ptr::{self, NonNull};
            use crate::collections::vec_deque::drain::{Drain, FakeDeque};
            use crate::collections::vec_deque::into_iter::IntoIter;
            use crate::string::String;

            pub trait Write {
                fn write(&mut self, buf: &[u8]) -> Result<usize, core::io::error::Error>;
                fn write_all(&mut self, buf: &[u8]) -> Result<(), core::io::error::Error>;
            }
            pub trait Read {
                fn read(&mut self, buf: &mut [u8]) -> Result<usize, core::io::error::Error>;
            }
            impl Write for Vec<u8> {
                fn write(&mut self, buf: &[u8]) -> Result<usize, core::io::error::Error> {
                    Self::write_all(self, buf)?;
                    Ok(buf.len())
                }
                fn write_all(&mut self, buf: &[u8]) -> Result<(), core::io::error::Error> {
                    let _ = buf;
                    Ok(())
                }
            }
            impl Read for &[u8] {
                fn read(&mut self, buf: &mut [u8]) -> Result<usize, core::io::error::Error> {
                    let _ = buf;
                    *self = &self[0..];
                    Ok(0)
                }
            }
            pub fn read_deque_front(mut front: &[u8], buf: &mut [u8]) -> Result<usize, core::io::error::Error> {
                Read::read(&mut front, buf)
            }

            pub fn trim_line(buf: &mut String) {
                if buf.ends_with('\n') {
                    buf.pop();
                    if buf.ends_with('\r') {
                        buf.pop();
                    }
                }
            }

            pub struct SliceHolder;
            impl SliceHolder {
                pub fn slice_ranges<R: RangeBounds<usize>>(&self, range: R, len: usize) -> (usize, usize) {
                    let _ = (range, len);
                    (0, 0)
                }
            }
            pub fn call_slice_ranges(holder: &SliceHolder, idx: usize, rem: usize) -> (usize, usize) {
                let logical = idx..idx + rem;
                holder.slice_ranges(logical.clone(), logical.end)
            }

            pub fn make_nonnull(h: &mut SliceHolder) -> NonNull<SliceHolder> {
                NonNull::from(h)
            }

            impl<T, A> Drain<T, A> {
                pub fn fill_from(&mut self) -> &mut FakeDeque<T, A> {
                    unsafe { self.deque.as_mut() }
                }
            }

            pub fn use_into_iter<T>(it: IntoIter<T>) -> IntoIter<T> {
                it
            }

            pub fn stack_buf_copy(front: &[u8], back: &[u8]) -> BorrowedBuf<'static> {
                let mut bufs = [IoSlice::new(front), IoSlice::new(back)];
                let _ = &bufs;
                let mut raw = [MaybeUninit::uninit(); 16];
                let bb: BorrowedBuf<'_> = raw.as_mut_slice().into();
                bb
            }

            pub struct Dropper<'a, T>(&'a mut [T]);
            pub fn drop_if_tuple<T>(front: &mut [T], back: &mut [T], start: usize, end: usize) {
                let flen = front.len();
                let blen = back.len();
                let fptr = front.as_mut_ptr();
                let bptr = back.as_mut_ptr();
                unsafe {
                    let (drop_a, drop_b, drop_c) = if end <= flen {
                        let pre = ptr::slice_from_raw_parts_mut(fptr, start);
                        let mid = ptr::slice_from_raw_parts_mut(fptr.add(end), flen - end);
                        (pre, mid, Some(back as *mut [T]))
                    } else if start >= flen {
                        let mid = ptr::slice_from_raw_parts_mut(bptr, start - flen);
                        let suf = ptr::slice_from_raw_parts_mut(bptr.add(end - flen), blen - (end - flen));
                        (front as *mut [T], mid, Some(suf))
                    } else {
                        let pre = ptr::slice_from_raw_parts_mut(fptr, start);
                        let suf = ptr::slice_from_raw_parts_mut(bptr.add(end - flen), blen - (end - flen));
                        (pre, suf, None)
                    };
                    match drop_c {
                        Some(c) => {
                            let _g_a = Dropper(&mut *drop_a);
                            let _g_b = Dropper(&mut *drop_b);
                            ptr::drop_in_place(c);
                        }
                        None => {
                            let _g_a = Dropper(&mut *drop_a);
                            ptr::drop_in_place(drop_b);
                        }
                    }
                }
            }
            """.trimIndent()
        val allocMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "collections/vec_deque/drain.rs" to drainDeclSrc,
                    "collections/vec_deque/into_iter.rs" to intoIterDeclSrc,
                    "boxed.rs" to boxSrc,
                    "alloc_wave51.rs" to waveSrc,
                ),
                splitModuleRoots = true,
            )
        val kt =
            renderSingleKotlinFile(
                waveSrc,
                FileHeaderContext(
                    packageName = "$allocNs.wave51",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = allocNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(allocMeta),
            ).text
        assertContains(kt, "buf.asStr().endsWith('\\n')")
        assertContains(kt, "buf.asStr().endsWith('\\r')")
        assertFalse("import $allocNs.boxed.from" in kt, kt)
        assertContains(kt, "object : RangeBounds<Usize>")
        assertContains(kt, "this.deque.asMut<FakeDeque<T, A>>()")
        assertContains(kt, "this.writeAll(buf)")
        assertFalse("Vec.writeAll(this, buf)" in kt, kt)
        assertContains(kt, "::value.read(buf)")
        assertContains(kt, "it: IntoIter<T, Global>")
        assertContains(kt, "mutableListOf(IoSlice.new(front), IoSlice.new(back))")
        assertContains(kt, "MaybeUninit.uninit(PrimitiveLayouts.U8)")
        assertContains(kt, "BorrowedBuf.from(raw)")
        assertContains(kt, "Dropper(rustDerefPtr<MutableList<T>>(dropA))")
        assertContains(kt, "Dropper(rustDerefPtr<MutableList<T>>(dropB))")
        assertContains(kt, "dropInPlace(dropB)")
    }

    @Test
    fun wave52ImplsCursorSpecExtendSpliceSpecFromIterVecDequeStructsAndCheckedNextMultipleOfLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val implsSrc =
            """
            use core::io::Write;
            impl Read for &[u8] {
                fn read(&mut self, buf: &mut [u8]) -> Result<usize, core::io::error::Error> {
                    let _ = buf;
                    *self = &self[0..];
                    Ok(0)
                }
            }
            impl<A: core::alloc::Allocator> Write for Vec<u8, A> {
                fn write(&mut self, buf: &[u8]) -> Result<usize, core::io::error::Error> {
                    Self::write_all(self, buf)?;
                    Ok(buf.len())
                }
                fn write_all(&mut self, buf: &[u8]) -> Result<(), core::io::error::Error> {
                    let _ = buf;
                    Ok(())
                }
            }
            """.trimIndent()
        val vecSrc =
            """
            pub struct Vec<T, A = crate::alloc::Global>(T, A);
            impl<T> core::iter::FromIterator<T> for Vec<T> {
                fn from_iter<I: IntoIterator<Item = T>>(iter: I) -> Self {
                    let _ = iter;
                    loop {}
                }
            }
            """.trimIndent()
        val dequeSrc =
            """
            use core::cmp::Ordering;
            use core::ops::{Add, Index};
            use core::clone::TrivialClone;
            use crate::vec::Vec;
            pub struct WrappedIndex(usize);
            impl WrappedIndex {
                pub fn add(self, offset: usize) -> WrappedIndex { WrappedIndex(self.0 + offset) }
            }
            impl Add<usize> for WrappedIndex {
                type Output = usize;
                fn add(self, rhs: usize) -> usize { self.0 + rhs }
            }
            impl PartialOrd<usize> for WrappedIndex {
                fn partial_cmp(&self, other: &usize) -> Option<Ordering> {
                    self.0.partial_cmp(other)
                }
            }
            pub struct Iter<T>(T);
            impl<T> Iterator for Iter<T> {
                type Item = T;
                fn next(&mut self) -> Option<T> { None }
            }
            pub struct FakeDeque<T, A = crate::alloc::Global>(T, A);
            impl<T, A> FakeDeque<T, A> {
                pub fn get(&self, index: usize) -> Option<&T> { let _ = index; None }
                pub fn iter(&self) -> Iter<T> { loop {} }
                pub fn retain_idx(&mut self, cur: usize, f: impl Fn(&T) -> bool) -> bool {
                    f(&self[cur])
                }
                pub fn partial_cmp_deque(&self, other: &Self) -> Option<Ordering> {
                    self.iter().partial_cmp(other.iter())
                }
                pub fn cmp_deque(&self, other: &Self) -> Ordering {
                    self.iter().cmp(other.iter())
                }
            }
            impl<T, A> Index<usize> for FakeDeque<T, A> {
                type Output = T;
                fn index(&self, index: usize) -> &T { self.get(index).unwrap() }
            }
            impl<T, A> core::iter::Extend<T> for FakeDeque<T, A> {
                fn extend<I: IntoIterator<Item = T>>(&mut self, iter: I) { let _ = iter; }
                fn extend_reserve(&mut self, additional: usize) { let _ = additional; }
            }
            pub fn trivial_clone_fn<T: TrivialClone>(x: T) -> T { x }
            """.trimIndent()
        val waveSrc =
            """
            use core::iter::TrustedLen;
            use crate::collections::vec_deque::FakeDeque;
            use crate::vec::Vec;

            pub fn read_cursor_split(c: &mut core::io::cursor::Cursor<&[u8]>, buf: &mut [u8]) -> Result<usize, core::io::error::Error> {
                c.split().1.read(buf)
            }
            pub fn try_pos_to_usize(pos_mut: &mut u64) -> Result<usize, core::io::error::Error> {
                let pos: usize = (*pos_mut).try_into().map_err(|_| core::io::error::Error::INVALID_UTF8)?;
                Ok(pos)
            }
            pub fn write_box_slice<A: core::alloc::Allocator>(pos: &mut u64, inner: &mut Box<[u8], A>, buf: &[u8]) -> Result<usize, core::io::error::Error> {
                core::io::cursor::slice_write(pos, inner, buf)
            }
            pub fn extend_iter<T, I: Iterator<Item = T>>(mut iter: I) -> Option<(usize, Option<usize>)> {
                let _first = iter.next()?;
                Some(iter.size_hint())
            }
            pub fn extend_trusted<T, I: TrustedLen<Item = T>>(iter: I) -> (usize, Option<usize>) {
                iter.size_hint()
            }
            pub fn from_iter_deque<T, I: Iterator<Item = T>>(iterator: I) -> FakeDeque<T, crate::alloc::Global> {
                Vec::from_iter(iterator).into()
            }
            pub fn next_multiple(s: usize) -> Option<usize> {
                s.checked_next_multiple_of(8192)
            }
            """.trimIndent()
        val fromImplSrc =
            """
            use crate::collections::vec_deque::FakeDeque;
            use crate::vec::Vec;
            impl<T, A> From<Vec<T, A>> for FakeDeque<T, A> {
                fn from(other: Vec<T, A>) -> Self { let _ = other; loop {} }
            }
            """.trimIndent()
        val allocMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "alloc.rs" to "pub struct Global;",
                    "io/impls.rs" to implsSrc,
                    "vec/mod.rs" to vecSrc,
                    "collections/vec_deque/mod.rs" to dequeSrc,
                    "collections/vec_deque/from_impl.rs" to fromImplSrc,
                    "wave52.rs" to waveSrc,
                ),
                splitModuleRoots = true,
            )
        val extReturnTypes =
            mapOf(
                "Cursor.split" to "Pair<List<UByte>, List<UByte>>",
            )
        val extParamSimpleTypes =
            mapOf(
                "sliceWrite#3" to listOf("", "MutableList<UByte>", "List<UByte>"),
            )
        fun mkCtx(subpkg: String): FileHeaderContext =
            FileHeaderContext(
                packageName = "$allocNs.$subpkg",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = allocNs,
                crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                isBatchCrateOutput = true,
                portLintDirective = "none",
                externalCrateFnReturnTypes = extReturnTypes,
                externalCrateFnParamSimpleTypes = extParamSimpleTypes,
            ).withCrateMetadata(allocMeta)

        val implsKt = renderSingleKotlinFile(implsSrc, mkCtx("io.impls")).text
        assertContains(implsKt, "this.writeAll(buf)")
        assertFalse("Vec.writeAll(this, buf)" in implsKt, implsKt)

        val dequeKt = renderSingleKotlinFile(dequeSrc, mkCtx("collections.vecdeque")).text
        assertContains(dequeKt, "operator fun plus(rhs: Usize): Usize = this.addUsize(rhs)")
        assertContains(dequeKt, "operator fun compareTo(other: Usize): Int")
        assertContains(dequeKt, "f(this.index(cur))")
        assertContains(dequeKt, "kmPartialCompareValues(")
        assertContains(dequeKt, "kmCompareValues(")
        assertContains(dequeKt, "open fun extendReserve(additional: Usize)")
        assertFalse(": Extend<" in dequeKt, dequeKt)
        assertContains(dequeKt, "T : TrivialClone<T>")

        val waveKt = renderSingleKotlinFile(waveSrc, mkCtx("wave52")).text
        assertContains(waveKt, "c.split().second")
        assertContains(waveKt, "::value.read(buf)")
        assertContains(waveKt, "Usize.tryFrom((posMut).read()).mapErr(")
        assertContains(waveKt, "((inner).derefMut() as MutableList<UByte>)")
        assertContains(waveKt, "I : Iterator<T>")
        assertContains(waveKt, "if (iter.hasNext()) iter.next() else null")
        assertContains(waveKt, "Pair(Usize.ZERO, null)")
        assertContains(waveKt, "I : TrustedLen, I : Iterator<T>")
        assertFalse("TrustedLen<T>" in waveKt, waveKt)
        assertContains(waveKt, "fromFakeDequeTA(fromIteratorFromIterVecT(Iterable { iterator }, NativeHandleTypeLayout<T>()))")
        assertContains(waveKt, "checkedAdd(")
    }

    @Test
    fun wave53ImplsQSelfCursorExternalPairSplitIntoPartsMutSpecExtendSpliceAndVecDequeRangeRevLowerCleanly() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val coreCursorKt =
            """
            package $coreNs.io.cursor

            public open class Cursor<T>(public var inner: T, public var pos: ULong) {
                public open fun intoPartsMut(): Pair<RustMutableReference<ULong>, T> = Pair(RustMutableReference(allocateNativeCell(this.pos, PrimitiveLayouts.U64), PrimitiveLayouts.U64), this.inner)
            }

            public fun Cursor<List<UByte>>.split(): Pair<List<UByte>, List<UByte>> = Pair(emptyList(), emptyList())

            public fun sliceWrite(posMut: RustMutableReference<ULong>, slice: MutableList<UByte>, buf: List<UByte>): Result<Int> = Result.Ok(0)
            """.trimIndent()
        val extPkgMap = linkedMapOf<String, LinkedHashSet<String>>()
        val extRetTypes = linkedMapOf<String, String>()
        val extParamTypes = linkedMapOf<String, List<String>>()
        val extClassTps = linkedMapOf<String, List<String>>()
        ExternalKotlinSymbolWalker(
            sourceText = coreCursorKt,
            expectedCrateNs = coreNs,
            pkgMapBySym = extPkgMap,
            twoFieldResultFns = linkedSetOf(),
            nullableReturnFns = linkedSetOf(),
            fnConstParams = linkedMapOf(),
            tupleStructArity = linkedMapOf(),
            enumVariantTypeArity = linkedMapOf(),
            unitEnumVariants = linkedSetOf(),
            companionExtensionPackages = linkedMapOf(),
            fnReturnTypes = extRetTypes,
            fnParamSimpleTypes = extParamTypes,
            traitConstTypes = linkedMapOf(),
            structFieldTypes = linkedMapOf(),
            classTypeParams = extClassTps,
        ).scan()
        kotlin.test.assertEquals("Pair<List<UByte>, List<UByte>>", extRetTypes["Cursor.split"])
        kotlin.test.assertEquals("Pair<RustMutableReference<ULong>, T>", extRetTypes["Cursor.intoPartsMut"])
        kotlin.test.assertEquals(listOf("T"), extClassTps["Cursor"])
        kotlin.test.assertEquals(listOf("", "MutableList<UByte>", "List<UByte>"), extParamTypes["sliceWrite#3"])

        val implsSrc =
            """
            use core::io::Write;
            impl Read for &[u8] {
                fn read(&mut self, buf: &mut [u8]) -> Result<usize, core::io::error::Error> {
                    let _ = buf;
                    *self = &self[0..];
                    Ok(0)
                }
            }
            impl<A: core::alloc::Allocator> Write for Vec<u8, A> {
                fn write(&mut self, buf: &[u8]) -> Result<usize, core::io::error::Error> {
                    <Self as Write>::write_all(self, buf)?;
                    Ok(buf.len())
                }
                fn write_all(&mut self, buf: &[u8]) -> Result<(), core::io::error::Error> {
                    let _ = buf;
                    Ok(())
                }
            }
            """.trimIndent()
        val vecSrc =
            """
            pub struct Vec<T, A = crate::alloc::Global>(T, A);
            impl<T, A> Vec<T, A> {
                pub fn into_raw_parts_with_allocator(self) -> (*mut T, usize, usize, A) {
                    let _ = self;
                    loop {}
                }
            }
            """.trimIndent()
        val waveSrc =
            """
            use crate::io::read::Read;
            use core::io::cursor::{Cursor, slice_write};
            use core::iter::{Copied, Rev, repeat_n, repeat_with};
            use core::ops::Range;
            use core::ptr;
            use crate::vec::Vec;

            pub fn read_cursor_ufcs(c: &mut Cursor<&[u8]>, buf: &mut [u8]) -> Result<usize, core::io::error::Error> {
                Read::read(&mut Cursor::split(c).1, buf)
            }
            pub fn write_cursor_box<A: core::alloc::Allocator>(c: &mut Cursor<Box<[u8], A>>, buf: &[u8]) -> Result<usize, core::io::error::Error> {
                let (pos, inner) = c.into_parts_mut();
                slice_write(pos, inner, buf)
            }
            pub fn rev_vec_iter<T>(iterator: Rev<crate::vec::IntoIter<T>>) -> usize {
                let iterator = iterator.into_inner();
                let slice = iterator.as_slice();
                let len = slice.len();
                iterator.forget_remaining_elements_and_dealloc();
                len
            }
            pub fn copied_slice_iter<T>(iter: Copied<core::slice::Iter<'_, T>>) -> usize {
                iter.into_inner().as_slice().len()
            }
            pub fn collect_by_ref_into_iter<I: Iterator>(mut replace_with: I) -> usize {
                let collected = replace_with.by_ref().collect::<Vec<_>>().into_iter();
                collected.len()
            }
            pub fn rev_range_and_len(count: usize, range: Range<usize>) -> usize {
                let mut sum = range.len();
                for offset in (0..count).rev() {
                    sum += offset;
                }
                sum
            }
            pub fn unpack_raw_parts<T, A>(other: Vec<T, A>) -> (*mut T, usize, usize, A) {
                let (ptr, len, cap, alloc) = other.into_raw_parts_with_allocator();
                (ptr, len, cap, alloc)
            }
            pub fn repeat_helpers<T>(value: T, n: usize, gen: impl FnMut() -> T) {
                let _a = repeat_n(value, n);
                let _b = repeat_with(gen).take(n);
            }
            pub struct DequeHolder<T, A>(T, A);
            impl<T, A> DequeHolder<T, A> {
                pub fn copy_ranges(&mut self, ranges: [(*const T, *mut T, usize); 2]) {
                    for (src, dst, count) in ranges {
                        unsafe { ptr::copy_nonoverlapping(src, dst, count); }
                    }
                }
                pub fn make_splice<I: IntoIterator<Item = T>>(&mut self, iter: I) -> I::IntoIter {
                    iter.into_iter()
                }
            }
            """.trimIndent()
        val readTraitSrc =
            """
            pub trait Read {
                fn read(&mut self, buf: &mut [u8]) -> Result<usize, core::io::error::Error>;
            }
            """.trimIndent()
        val allocMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "alloc.rs" to "pub struct Global;",
                    "io/read.rs" to readTraitSrc,
                    "io/impls.rs" to implsSrc,
                    "vec/mod.rs" to vecSrc,
                    "wave53.rs" to waveSrc,
                ),
                splitModuleRoots = true,
            )
        fun mkCtx(subpkg: String): FileHeaderContext =
            FileHeaderContext(
                packageName = "$allocNs.$subpkg",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = allocNs,
                crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                isBatchCrateOutput = true,
                portLintDirective = "none",
                externalCrateSymbolPackages = mapOf("core" to extPkgMap.mapValues { it.value.toList() }),
                externalCrateFnReturnTypes = extRetTypes,
                externalCrateFnParamSimpleTypes = extParamTypes,
                externalCrateClassTypeParams = extClassTps,
            ).withCrateMetadata(allocMeta)

        val implsKt = renderSingleKotlinFile(implsSrc, mkCtx("io.impls")).text
        assertContains(implsKt, "this.writeAll(buf)")
        assertFalse("Vec.writeAll(this, buf)" in implsKt, implsKt)

        val waveKt = renderSingleKotlinFile(waveSrc, mkCtx("wave53")).text
        assertContains(waveKt, "Cursor.split(c).second")
        assertContains(waveKt, "::value.read(buf)")
        assertContains(waveKt, "((inner).derefMut() as MutableList<UByte>)")
        assertContains(waveKt, "iterator1.toList()")
        assertContains(waveKt, "iterator1.clear()")
        assertContains(waveKt, "iter.intoInner().toList()")
        assertContains(waveKt, "Vec.from(replaceWith.asSequence().toList())")
        assertContains(waveKt, "for (offset in (0u.toUsize() until count).reversed()) {")
        assertContains(waveKt, "rngLen")
        assertContains(waveKt, "tupleVal[0] as MutPtr")
        assertContains(waveKt, "tupleVal[1] as Usize")
        assertContains(waveKt, "tupleVal[3] as A")
        assertContains(waveKt, "List(n) { value.clone() }")
        assertContains(waveKt, "List(n.toIndex()) { gen() }")
        assertContains(waveKt, "copyNonoverlapping(src, dst, count, typeLayoutT = NativeHandleTypeLayout<T>())")
        assertContains(waveKt, "): Iterator<T>")
    }

    @Test
    fun `wave54 clears remaining vecdeque errors and alloc io cursor generic read defects`() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val extCoreCursorKt =
            """
            package $coreNs.io.cursor
            public open class Cursor<T>(public var inner: T, public var pos: ULong) {
                public open fun getRef(): T = this.inner
                public open fun position(): ULong = this.pos
                public open fun setPosition(pos: ULong) { this.pos = pos }
            }
            public fun Cursor<List<UByte>>.split(): Pair<List<UByte>, List<UByte>> = Pair(emptyList(), emptyList())
            """.trimIndent()
        val extCoreBorrowedCursorKt =
            """
            package $coreNs.io.borrowedbuf
            public open class BorrowedCursor<T> {
                public open fun ensureInit(defaultTFn: () -> T): MutableList<T> = mutableListOf()
            }
            """.trimIndent()
        val extCoreIoSliceKt =
            """
            package $coreNs.io.ioslice
            public open class IoSlice {
                public open fun deref(): List<UByte> = emptyList()
                public companion object {
                    public fun new(buf: List<UByte>): IoSlice = IoSlice()
                }
            }
            public open class IoSliceMut {
                public open fun deref(): List<UByte> = emptyList()
                public open fun derefMut(): MutableList<UByte> = mutableListOf()
            }
            """.trimIndent()
        val extPkgMap = linkedMapOf<String, LinkedHashSet<String>>()
        val extRetTypes = linkedMapOf<String, String>()
        val extParamTypes = linkedMapOf<String, List<String>>()
        val extClassTps = linkedMapOf<String, List<String>>()
        val extConstParams = linkedMapOf<String, Pair<Int, List<String>>>()
        for (ktSrc in listOf(extCoreCursorKt, extCoreBorrowedCursorKt, extCoreIoSliceKt)) {
            ExternalKotlinSymbolWalker(
                sourceText = ktSrc,
                expectedCrateNs = coreNs,
                pkgMapBySym = extPkgMap,
                twoFieldResultFns = linkedSetOf(),
                nullableReturnFns = linkedSetOf(),
                fnConstParams = extConstParams,
                tupleStructArity = linkedMapOf(),
                enumVariantTypeArity = linkedMapOf(),
                unitEnumVariants = linkedSetOf(),
                companionExtensionPackages = linkedMapOf(),
                fnReturnTypes = extRetTypes,
                fnParamSimpleTypes = extParamTypes,
                traitConstTypes = linkedMapOf(),
                classTypeParams = extClassTps,
            ).scan()
        }
        kotlin.test.assertEquals("T", extRetTypes["Cursor.getRef"])
        kotlin.test.assertEquals("Pair<List<UByte>, List<UByte>>", extRetTypes["Cursor.split"])

        val vecIntoIterSrc = "pub struct IntoIter<T>(core::marker::PhantomData<T>);\n"
        val vecSpliceSrc = "pub struct Splice<'a, I: Iterator> { pub inner: &'a mut I }\n"
        val vdSpliceSrc =
            """
            use crate::vec::Vec;
            pub struct Drain<'a, T, A>(&'a mut T, core::marker::PhantomData<A>);
            impl<'a, T, A> Drain<'a, T, A> {
                pub fn fill<I: Iterator<Item = T>>(&mut self, iter: &mut I) -> bool {
                    let _ = iter.next();
                    true
                }
            }
            pub struct Splice<'a, I: Iterator, A = crate::alloc::Global> {
                pub drain: Drain<'a, I::Item, A>,
                pub replace_with: I,
            }
            impl<I: Iterator, A> Splice<'_, I, A> {
                pub fn finish(&mut self) {
                    let mut collected = self.replace_with.by_ref().collect::<Vec<I::Item>>().into_iter();
                    let _ = self.drain.fill(&mut collected);
                }
            }
            """.trimIndent()
        val vdSpecFromIterSrc =
            """
            pub struct VecDeque<T>(core::marker::PhantomData<T>);
            pub trait SpecFromIter<T, I> {
                fn spec_from_iter(iter: I) -> Self;
            }
            impl<T> SpecFromIter<T, crate::vec::IntoIter<T>> for VecDeque<T> {
                fn spec_from_iter(iterator: crate::vec::IntoIter<T>) -> Self {
                    iterator.into_vecdeque()
                }
            }
            """.trimIndent()
        val vdModSrc =
            """
            use core::ops::RangeBounds;
            use core::slice;
            use self::splice::Splice;
            pub struct VecDeque<T, A = crate::alloc::Global> {
                pub ptr: *mut T,
                pub alloc: A,
            }
            impl<T, A> VecDeque<T, A> {
                pub fn ptr(&self) -> *mut T { self.ptr }
                pub fn reserve(&mut self, _n: usize) {}
                pub fn len(&self) -> usize { 0 }
                pub fn nonoverlapping_ranges(&self, count: usize) -> [(*const T, *mut T, usize); 2] {
                    let ptr = self.ptr();
                    let src_ptr = ptr;
                    let dst_ptr = ptr;
                    [(src_ptr, dst_ptr, count), (core::ptr::null(), core::ptr::null_mut(), 0)]
                }
                pub fn splice<R, I>(&mut self, _range: R, replace_with: I) -> Splice<'_, I::IntoIter, A>
                where
                    R: RangeBounds<usize>,
                    I: IntoIterator<Item = T>,
                {
                    let _ = replace_with;
                    todo!()
                }
                pub fn copy_range<R: RangeBounds<usize>>(&mut self, src: R) {
                    let range = slice::range(src, ..self.len());
                    self.reserve(range.len());
                }
            }
            impl<T: Clone, A> VecDeque<T, A> {
                pub fn extend_clones(&mut self, value: T, extra: usize) {
                    let _ = core::iter::repeat_n(value, extra);
                }
            }
            """.trimIndent()
        val readTraitSrc =
            """
            use core::io::{BorrowedCursor, IoSliceMut, Result};
            use core::mem::MaybeUninit;
            pub struct Take<T>(pub T);
            pub trait Read {
                fn read(&mut self, buf: &mut [u8]) -> Result<usize>;
                fn take(self) -> Take<Self> where Self: Sized { Take(self) }
                fn read_array<const N: usize>(&mut self) -> Result<[u8; N]> where Self: Sized {
                    let mut buf = [MaybeUninit::uninit(); N];
                    let _ = &mut buf;
                    Ok(unsafe { MaybeUninit::array_assume_init(buf) })
                }
            }
            pub trait BufRead: Read {
                fn fill_buf(&mut self) -> Result<&[u8]>;
                fn split(self, _byte: u8) -> usize where Self: Sized { 0 }
            }
            pub fn default_read_vectored<F>(read: F, bufs: &mut [IoSliceMut<'_>]) -> Result<usize>
            where
                F: FnOnce(&mut [u8]) -> Result<usize>,
            {
                let buf = bufs.iter_mut().find(|b| !b.is_empty()).map_or(&mut [][..], |b| &mut **b);
                read(buf)
            }
            pub fn default_read_buf<F>(read: F, mut cursor: BorrowedCursor<'_, u8>) -> Result<()>
            where
                F: FnOnce(&mut [u8]) -> Result<usize>,
            {
                let _ = read(cursor.ensure_init())?;
                Ok(())
            }
            """.trimIndent()
        val bufReaderSrc =
            """
            use crate::io::read::Read;
            use core::io::Result;
            pub struct BufReader<R> { pub inner: R }
            impl<R: Read + ?Sized> Read for BufReader<R> {
                fn read(&mut self, buf: &mut [u8]) -> Result<usize> {
                    self.inner.read(buf)
                }
            }
            """.trimIndent()
        val cursorSrc =
            """
            use core::io::{Cursor, IoSlice, Result};
            use core::mem::MaybeUninit;
            use crate::io::read::{BufRead, Read};
            impl<T> Read for Cursor<T> where T: AsRef<[u8]> {
                fn read(&mut self, _buf: &mut [u8]) -> Result<usize> {
                    let s = Cursor::split(self).1;
                    self.set_position(self.get_ref().as_ref().len() as u64);
                    Ok(s.len())
                }
            }
            impl<T> BufRead for Cursor<T> where T: AsRef<[u8]> {
                fn fill_buf(&mut self) -> Result<&[u8]> {
                    Ok(Cursor::split(self).1)
                }
            }
            pub fn fill_spare(spare: &mut [MaybeUninit<u8>], diff: usize) {
                unsafe {
                    spare.get_unchecked_mut(..diff).fill(core::mem::MaybeUninit::new(0));
                }
            }
            pub fn sum_slices(bufs: &[IoSlice<'_>]) -> usize {
                bufs.iter().fold(0usize, |a, b| a.saturating_add(b.len()))
            }
            """.trimIndent()
        val genericSrc =
            """
            use core::io::{BorrowedBuf, IoSlice, Result};
            use core::mem::MaybeUninit;
            use crate::io::buffered::bufreader::BufReader;
            use crate::io::read::Read;
            pub trait BufferedReaderSpec {
                fn copy_to(&mut self) -> Result<u64>;
            }
            impl<I> BufferedReaderSpec for BufReader<I> where Self: Read, I: ?Sized {
                fn copy_to(&mut self) -> Result<u64> {
                    let _ = self.read(&mut []);
                    Ok(0)
                }
            }
            pub fn make_io_slices(front: &[u8], back: &[u8]) {
                let bufs = &mut [IoSlice::new(front), IoSlice::new(back)];
                let _ = bufs;
            }
            pub fn stack_buf() {
                let buf: &mut [_] = &mut [MaybeUninit::uninit(); 8];
                let mut buf: BorrowedBuf<'_, u8> = buf.into();
                let _ = buf;
            }
            """.trimIndent()

        val allocMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "alloc.rs" to "pub struct Global;",
                    "vec/into_iter.rs" to vecIntoIterSrc,
                    "vec/splice.rs" to vecSpliceSrc,
                    "collections/vec_deque/splice.rs" to vdSpliceSrc,
                    "collections/vec_deque/spec_from_iter.rs" to vdSpecFromIterSrc,
                    "collections/vec_deque/mod.rs" to vdModSrc,
                    "io/read.rs" to readTraitSrc,
                    "io/buffered/bufreader.rs" to bufReaderSrc,
                    "io/cursor.rs" to cursorSrc,
                    "io/copy/generic.rs" to genericSrc,
                ),
                splitModuleRoots = true,
            )
        fun mkCtx(subpkg: String): FileHeaderContext =
            FileHeaderContext(
                packageName = "$allocNs.$subpkg",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = allocNs,
                crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                isBatchCrateOutput = true,
                portLintDirective = "none",
                externalCrateSymbolPackages = mapOf("core" to extPkgMap.mapValues { it.value.toList() }),
                externalCrateFnReturnTypes = extRetTypes,
                externalCrateFnParamSimpleTypes = extParamTypes,
                externalCrateClassTypeParams = extClassTps,
                externalCrateFnConstParams = extConstParams,
            ).withCrateMetadata(allocMeta)

        val spliceKt = renderSingleKotlinFile(vdSpliceSrc, mkCtx("collections.vecdeque.splice")).text
        assertContains(spliceKt, "object : Iterator<Item>")

        val specFromIterKt = renderSingleKotlinFile(vdSpecFromIterSrc, mkCtx("collections.vecdeque.specfromiter")).text
        assertContains(specFromIterKt, "iterator: ArrayDeque<T>")
        assertFalse("vec.intoiter.IntoIter" in specFromIterKt, specFromIterKt)

        val vdKt = renderSingleKotlinFile(vdModSrc, mkCtx("collections.vecdeque")).text
        assertContains(vdKt, "Triple(srcPtr.asConstPtr(), dstPtr, count)")
        assertContains(vdKt, "): Splice<Iterator<T>, A, T>")
        assertContains(vdKt, "rngLen")
        assertContains(vdKt, "List(extra) { value.clone() }")

        val readKt = renderSingleKotlinFile(readTraitSrc, mkCtx("io.read")).text
        assertContains(readKt, "(MaybeUninit.arrayAssumeInit(buf)).toUByteArray()")
        assertContains(readKt, "mutableListOf<UByte>()")
        assertContains(readKt, "b.derefMut()")
        assertContains(readKt, "cursor.ensureInit(defaultTFn = { 0u.toUByte() })")

        val cursorKt = renderSingleKotlinFile(cursorSrc, mkCtx("io.cursor")).text
        assertContains(cursorKt, "this.split().second")
        assertFalse("field1" in cursorKt, cursorKt)
        assertContains(cursorKt, "this.getRef().size.toUsize().toULong()")
        assertFalse("getRef().asRef()" in cursorKt, cursorKt)
        assertContains(cursorKt, "MaybeUninit.new(0u.toUByte(), PrimitiveLayouts.U8)")
        assertContains(cursorKt, "b.deref().size")

        val genericKt = renderSingleKotlinFile(genericSrc, mkCtx("io.copy.generic")).text
        assertContains(genericKt, "public fun <I : Read<I>> BufReader<I>.copyTo()")
        assertContains(genericKt, "mutableListOf(IoSlice.new(front), IoSlice.new(back))")
        assertContains(genericKt, "MaybeUninit.uninit(PrimitiveLayouts.U8)")
    }

    @Test
    fun wave55SpliceDrainDropGuardCursorMutSliceInitReadDerefAndErrorBox() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val extCoreKt =
            """
            package $coreNs.io.cursor
            public open class Cursor<T>(public var inner: T, public var pos: ULong) {
                public open fun position(): ULong = this.pos
                public open fun setPosition(pos: ULong) { this.pos = pos }
            }
            public fun Cursor<List<UByte>>.split(): Pair<List<UByte>, List<UByte>> = Pair(emptyList(), emptyList())
            """.trimIndent()
        val extCoreErrorKt =
            """
            package $coreNs.io.error
            public open class Custom {
                public open fun intoRaw(): io.github.kotlinmania.rustlang.core.ptr.nonnull.NonNull = error("stub")
            }
            public open class CustomOwner {
                public open fun intoRaw(): io.github.kotlinmania.rustlang.core.ptr.nonnull.NonNull = error("stub")
            }
            public open class Error {
                public open fun getRef(): io.github.kotlinmania.rustlang.core.error.Error? = null
                public open fun intoCustomOwner(): io.github.kotlinmania.rustlang.core.result.Result<CustomOwner, Error> = error("stub")
            }
            """.trimIndent()
        val extPkgMap = linkedMapOf<String, LinkedHashSet<String>>()
        val extRetTypes = linkedMapOf<String, String>()
        val extParamTypes = linkedMapOf<String, List<String>>()
        val extClassTps = linkedMapOf<String, List<String>>()
        for (ktSrc in listOf(extCoreKt, extCoreErrorKt)) {
            ExternalKotlinSymbolWalker(
                sourceText = ktSrc,
                expectedCrateNs = coreNs,
                pkgMapBySym = extPkgMap,
                twoFieldResultFns = linkedSetOf(),
                nullableReturnFns = linkedSetOf(),
                fnConstParams = linkedMapOf(),
                tupleStructArity = linkedMapOf(),
                enumVariantTypeArity = linkedMapOf(),
                unitEnumVariants = linkedSetOf(),
                companionExtensionPackages = linkedMapOf(),
                fnReturnTypes = extRetTypes,
                fnParamSimpleTypes = extParamTypes,
                traitConstTypes = linkedMapOf(),
                classTypeParams = extClassTps,
            ).scan()
        }

        // 1. core/mem/drop_guard.rs
        val dropGuardSrc =
            """
            use core::mem::ManuallyDrop;
            pub struct DropGuard<T, F>
            where
                F: FnOnce(T),
            {
                pub inner: ManuallyDrop<T>,
                f: ManuallyDrop<F>,
            }
            impl<T, F> DropGuard<T, F>
            where
                F: FnOnce(T),
            {
                pub fn new(inner: T, f: F) -> Self {
                    Self { inner: ManuallyDrop::new(inner), f: ManuallyDrop::new(f) }
                }
                pub fn dismiss(guard: Self) -> T {
                    let mut guard = ManuallyDrop::new(guard);
                    unsafe { ManuallyDrop::take(&mut guard.inner) }
                }
            }
            """.trimIndent()
        val dropGuardKt =
            renderSingleKotlinFile(
                dropGuardSrc,
                FileHeaderContext(
                    packageName = "$coreNs.mem.dropguard",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = coreNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(dropGuardKt, "): DropGuard<T, F> where F : (T) -> Unit = DropGuard<T, F>(")
        assertContains(dropGuardKt, "public fun <T> dismiss(guard: DropGuard<T, (T) -> Unit>): T")

        // 2. alloc: cross-file ambiguous Drain + Splice, Cursor mutSliceInit, Read DropGuard, Error Box/downcast
        val vecDrainSrc = "pub struct Drain<'a, T>(&'a mut T);\n"
        val vdDrainSrc =
            """
            pub struct Drain<'a, T, A>(&'a mut T, core::marker::PhantomData<A>);
            impl<'a, T, A> Drain<'a, T, A> {
                pub fn fill<I: Iterator<Item = T>>(&mut self, iter: &mut I) -> bool {
                    let _ = iter.next();
                    true
                }
            }
            """.trimIndent()
        val vdSpliceSrc =
            """
            use super::drain::Drain;
            use crate::vec::Vec;
            pub struct Splice<'a, I: Iterator, A = crate::alloc::Global> {
                pub drain: Drain<'a, I::Item, A>,
                pub replace_with: I,
            }
            impl<I: Iterator, A> Splice<'_, I, A> {
                pub fn finish(&mut self) {
                    let mut collected = self.replace_with.by_ref().collect::<Vec<I::Item>>().into_iter();
                    let _ = self.drain.fill(&mut collected);
                }
            }
            """.trimIndent()
        val readSrc =
            """
            use core::io::Result;
            use core::mem::DropGuard;
            use crate::vec::Vec;
            pub trait Read {
                fn read(&mut self, buf: &mut [u8]) -> Result<usize>;
            }
            impl Read for &[u8] {
                fn read(&mut self, _buf: &mut [u8]) -> Result<usize> {
                    *self = &self[0..];
                    Ok(0)
                }
            }
            pub fn append_vec(mut buf: Vec<u8>, f: impl FnOnce(&mut Vec<u8>) -> Result<usize>) -> Result<usize> {
                let len_original = buf.len();
                let mut g = DropGuard::new((len_original, &mut buf), |(len, buf)| unsafe {
                    buf.set_len(len);
                });
                let ret = f(g.1);
                let _appended = unsafe { g.1.get_unchecked(g.0..) };
                g.0 = g.1.len();
                ret
            }
            """.trimIndent()
        val cursorSrc =
            """
            use core::io::{Cursor, Result};
            use crate::io::read::Read;
            impl<T> Read for Cursor<T> where T: AsRef<[u8]> {
                fn read(&mut self, buf: &mut [u8]) -> Result<usize> {
                    let n = Read::read(&mut Cursor::split(self).1, buf)?;
                    self.set_position(self.position() + n as u64);
                    Ok(n)
                }
            }
            """.trimIndent()
        val errorSrc =
            """
            use core::error;
            use core::io::{Custom, CustomOwner, Error, ErrorKind};
            use core::result;
            use crate::boxed::Box;
            impl Error {
                pub fn into_inner(self) -> Option<Box<dyn error::Error + Send + Sync>> {
                    let custom_owner = self.into_custom_owner().ok()?;
                    let ptr = custom_owner.into_raw().as_ptr();
                    let custom = unsafe { Box::<Custom>::from_raw(ptr) };
                    let ptr = custom.into_raw().as_ptr();
                    Some(unsafe { Box::from_raw(ptr) })
                }
                pub fn downcast<E>(self) -> result::Result<E, Self>
                where
                    E: error::Error + Send + Sync + 'static,
                {
                    if let Some(e) = self.get_ref() && e.is::<E>() {
                        if let Some(b) = self.into_inner() && let Ok(err) = b.downcast::<E>() {
                            Ok(*err)
                        } else {
                            unsafe { core::hint::unreachable_unchecked() }
                        }
                    } else {
                        Err(self)
                    }
                }
            }
            fn make_owner(error: Box<dyn error::Error + Send + Sync>, custom: Custom) {
                let _e = Box::into_non_null(error);
                let _c = Box::into_non_null(Box::new(custom));
            }
            """.trimIndent()
        val allocMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "alloc.rs" to "pub struct Global;",
                    "vec/drain.rs" to vecDrainSrc,
                    "collections/vec_deque/drain.rs" to vdDrainSrc,
                    "collections/vec_deque/splice.rs" to vdSpliceSrc,
                    "io/read.rs" to readSrc,
                    "io/cursor.rs" to cursorSrc,
                    "io/error.rs" to errorSrc,
                ),
                splitModuleRoots = true,
            )
        fun mkCtx(subpkg: String): FileHeaderContext =
            FileHeaderContext(
                packageName = "$allocNs.$subpkg",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = allocNs,
                crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                isBatchCrateOutput = true,
                portLintDirective = "none",
                externalCrateSymbolPackages = mapOf("core" to extPkgMap.mapValues { it.value.toList() }),
                externalCrateFnReturnTypes = extRetTypes,
                externalCrateFnParamSimpleTypes = extParamTypes,
                externalCrateClassTypeParams = extClassTps,
            ).withCrateMetadata(allocMeta)

        val spliceKt = renderSingleKotlinFile(vdSpliceSrc, mkCtx("collections.vecdeque.splice")).text
        assertContains(spliceKt, "object : Iterator<Item>")

        val cursorKt = renderSingleKotlinFile(cursorSrc, mkCtx("io.cursor")).text
        assertContains(cursorKt, "val mutSliceInit0 = (")
        assertContains(cursorKt, "var value: List<UByte> = mutSliceInit0")
        assertFalse("var value: List<UByte> = (this.split().second)" in cursorKt, cursorKt)

        val readKt = renderSingleKotlinFile(readSrc, mkCtx("io.read")).text
        assertContains(readKt, "(g).deref().second")
        assertContains(readKt, ".asSlice().subList(((g).deref().first).toIndex(),")
        assertContains(readKt, "g.inner = ManuallyDrop.new(g.deref().copy(first =")

        val errorKt = renderSingleKotlinFile(errorSrc, mkCtx("io.error")).text
        assertContains(errorKt, "custom.deref().intoRaw().asPtr()")
        assertContains(errorKt, "Box.fromRaw<io.github.kotlinmania.rustlang.core.error.Error>(ptr1, NativeHandleTypeLayout<io.github.kotlinmania.rustlang.core.error.Error>()).deref()")
        assertContains(errorKt, "public inline fun <reified E> Error.downcast()")
        assertContains(errorKt, "(e is E)")
        assertContains(errorKt, "if (downcastVal")
        assertContains(errorKt, "Box.intoNonNull(Box.new(error, NativeHandleTypeLayout<io.github.kotlinmania.rustlang.core.error.Error>()))")
        assertContains(errorKt, "Box.intoNonNull(Box.new(custom, NativeHandleTypeLayout<Custom>()))")
    }

    @Test
    fun wave56SpliceBoxAndWave4DownstreamFixes() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"

        // 1. Splice orphan same-file impl Drain::fill(&mut collected) + Box::into_non_null(Box::new(custom))
        val vdDrainSrc =
            """
            pub struct Drain<'a, T: 'a> {
                pub tail_len: usize,
                _m: core::marker::PhantomData<&'a mut T>,
            }
            """.trimIndent()
        val vdSpliceSrc =
            """
            use super::drain::Drain;
            pub struct Splice<'a, I: Iterator + 'a> {
                drain: Drain<'a, I::Item>,
                replace_with: I,
            }
            impl<I: Iterator> Drop for Splice<'_, I> {
                fn drop(&mut self) {
                    let mut collected = self.replace_with.by_ref().collect::<Vec<I::Item>>().into_iter();
                    if collected.len() > 0 {
                        let _filled = self.drain.fill(&mut collected);
                    }
                }
            }
            impl<T> Drain<'_, T> {
                unsafe fn fill<I: Iterator<Item = T>>(&mut self, replace_with: &mut I) -> bool {
                    let _ = replace_with.next();
                    true
                }
            }
            """.trimIndent()
        val errorSrc =
            """
            pub struct Custom;
            impl Custom {
                pub fn from_raw() -> Self { Custom }
            }
            pub fn wrap_box() {
                let custom = Custom::from_raw();
                let _c = Box::into_non_null(Box::new(custom));
            }
            """.trimIndent()
        val allocMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "collections/vec_deque/drain.rs" to vdDrainSrc,
                    "collections/vec_deque/splice.rs" to vdSpliceSrc,
                    "io/error.rs" to errorSrc,
                ),
                splitModuleRoots = true,
            )
        val spliceCtx =
            FileHeaderContext(
                packageName = "$allocNs.collections.vecdeque.splice",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = allocNs,
                crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                isBatchCrateOutput = true,
                portLintDirective = "none",
            ).withCrateMetadata(allocMeta)
        val spliceKt = renderSingleKotlinFile(vdSpliceSrc, spliceCtx).text
        assertContains(spliceKt, "object : Iterator<Item>")

        val errorCtx = spliceCtx.copy(packageName = "$allocNs.io.error")
        val errorKt = renderSingleKotlinFile(errorSrc, errorCtx).text
        assertContains(errorKt, "Box.intoNonNull(Box.new(custom, Custom.TYPE_LAYOUT))")

        // 2. unicode-ident: Align8<UByteArray>, TRIE_START.value, LEAF.value[offset], CHUNK not PascalCased, wrappingShr import
        val tablesSrc =
            """
            #[repr(C, align(8))]
            pub(crate) struct Align8<T>(pub(crate) T);
            pub(crate) const CHUNK: usize = 64;
            pub(crate) static TRIE_START: Align8<[u8; 4]> = Align8([0x03, 0x09, 0x0D, 0x11]);
            pub(crate) static LEAF: Align8<[u8; 4]> = Align8([0x00, 0xFF, 0x7F, 0x01]);
            """.trimIndent()
        val uidLibSrc =
            """
            mod tables;
            use crate::tables::{CHUNK, LEAF, TRIE_START};
            static ZERO: u8 = 0;
            pub fn is_xid_start(ch: char) -> bool {
                let chunk = *TRIE_START.0.get(ch as usize / 8 / CHUNK).unwrap_or(&ZERO);
                let offset = chunk as usize * CHUNK / 2 + ch as usize / 8 % CHUNK;
                unsafe { LEAF.0.get_unchecked(offset) }.wrapping_shr(ch as u32 % 8) & 1 != 0
            }
            """.trimIndent()
        val uidMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf("lib.rs" to uidLibSrc, "tables.rs" to tablesSrc),
                splitModuleRoots = true,
            )
        val uidNs = "io.github.kotlinmania.unicodeident"
        val fakeCoreExt = mapOf("core" to mapOf("Chunk" to listOf("$coreNs.slice")))
        val uidTablesKt =
            renderSingleKotlinFile(
                tablesSrc,
                FileHeaderContext(
                    packageName = "$uidNs.tables",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = uidNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    externalCrateSymbolPackages = fakeCoreExt,
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(uidMeta),
            ).text
        assertContains(uidTablesKt, "Align8(ubyteArrayOf(0x03u.toUByte(), 0x09u.toUByte(), 0x0Du.toUByte(), 0x11u.toUByte()))")

        val uidFnKt =
            renderSingleKotlinFile(
                uidLibSrc,
                FileHeaderContext(
                    packageName = uidNs,
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = uidNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    externalCrateSymbolPackages = fakeCoreExt,
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(uidMeta),
            ).text
        assertContains(uidFnKt, "import $uidNs.tables.CHUNK")
        assertContains(uidFnKt, "import $coreNs.num.wrappingShr")
        assertContains(uidFnKt, "TRIE_START.value.getOrNull(")
        assertContains(uidFnKt, "chunk.toUsize() * CHUNK")
        assertContains(uidFnKt, "(LEAF.value[offset]).wrappingShr(")
        assertContains(uidFnKt, "and 1u.toUByte() != 0u.toUByte()")

        // 3. unicode-segmentation: screaming-snake enum variants (GC_LV -> GcLv, gr::GC_ZWJ -> GraphemeCat.GcZwj) + binarySearchBy import
        val segTablesGraphemeSrc =
            """
            pub use self::GraphemeCat::*;
            #[derive(Copy, Clone, PartialEq, Eq)]
            pub enum GraphemeCat {
                GC_Control,
                GC_CR,
                GC_LF,
                GC_LV,
                GC_ZWJ,
            }
            pub const TABLE: &[(char, char, GraphemeCat)] = &[('\n', '\n', GC_LF), ('\r', '\r', GC_CR), ('\u{ac00}', '\u{ac00}', GC_LV)];
            pub fn lookup(c: char, r: &[(char, char, GraphemeCat)]) -> bool {
                use core::cmp::Ordering::{Equal, Greater, Less};
                r.binary_search_by(|&(lo, hi, _)| {
                    if lo <= c && c <= hi { Equal } else if hi < c { Less } else { Greater }
                }).is_ok()
            }
            """.trimIndent()
        val segGraphemeSrc =
            """
            use crate::tables::grapheme::GraphemeCat;
            pub fn check_pair(a: GraphemeCat, b: GraphemeCat) -> bool {
                use crate::tables::grapheme::GraphemeCat::*;
                match (a, b) {
                    (GC_CR, GC_LF) => true,
                    (GC_Control | GC_CR, _) => false,
                    (GC_LV, _) => true,
                    _ => false,
                }
            }
            pub fn is_zwj(cat: GraphemeCat) -> bool {
                use crate::tables::grapheme as gr;
                cat == gr::GC_ZWJ
            }
            """.trimIndent()
        val segMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf("tables/grapheme.rs" to segTablesGraphemeSrc, "grapheme.rs" to segGraphemeSrc),
                splitModuleRoots = true,
            )
        val segNs = "io.github.kotlinmania.unicodesegmentation"
        val segTableGraphemeKt =
            renderSingleKotlinFile(
                segTablesGraphemeSrc,
                FileHeaderContext(
                    packageName = "$segNs.tables.grapheme",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = segNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(segMeta),
            ).text
        assertContains(segTableGraphemeKt, "import $coreNs.slice.binarySearchBy")
        assertContains(segTableGraphemeKt, "Triple('\\n', '\\n', GcLf)")
        assertContains(segTableGraphemeKt, "Triple('\\r', '\\r', GcCr)")
        assertContains(segTableGraphemeKt, "Triple('\\uac00', '\\uac00', GcLv)")
        assertFalse("GC_LF" in segTableGraphemeKt, segTableGraphemeKt)
        assertFalse("GC_LV" in segTableGraphemeKt, segTableGraphemeKt)

        val segGraphemeKt =
            renderSingleKotlinFile(
                segGraphemeSrc,
                FileHeaderContext(
                    packageName = "$segNs.grapheme",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = segNs,
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(segMeta),
            ).text
        assertContains(segGraphemeKt, "GraphemeCat.GcCr")
        assertContains(segGraphemeKt, "GraphemeCat.GcLf")
        assertContains(segGraphemeKt, "GraphemeCat.GcLv")
        assertContains(segGraphemeKt, "cat == GraphemeCat.GcZwj")
        assertFalse("GC_CR" in segGraphemeKt, segGraphemeKt)
        assertFalse("GC_ZWJ" in segGraphemeKt, segGraphemeKt)

        // 4. semver: var pos: Position = Position.Major, strip_prefix('.') -> substring(1), extern crate alloc -> rustlang.alloc
        val semverLibSrc =
            """
            extern crate alloc;
            mod identifier;
            mod parse;
            """.trimIndent()
        val semverIdSrc =
            """
            use crate::alloc::alloc::Layout;
            pub fn mk_layout() -> Layout {
                Layout::new::<u8>()
            }
            """.trimIndent()
        val semverParseSrc =
            """
            #[derive(Copy, Clone)]
            pub enum Position { Major, Minor, Patch }
            pub fn parse_ver(text: &str) -> Option<&str> {
                let mut pos = Position::Major;
                let rest = text.strip_prefix('.')?;
                pos = Position::Minor;
                let _ = pos;
                rest.strip_suffix('+')
            }
            """.trimIndent()
        val semverMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf("lib.rs" to semverLibSrc, "identifier.rs" to semverIdSrc, "parse.rs" to semverParseSrc),
                splitModuleRoots = true,
            )
        val semverNs = "io.github.kotlinmania.semver"
        val semverIdKt =
            renderSingleKotlinFile(
                semverIdSrc,
                FileHeaderContext(
                    packageName = "$semverNs.identifier",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = semverNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(semverMeta),
            ).text
        assertContains(semverIdKt, "import $allocNs.alloc.Layout")
        assertFalse("$semverNs.alloc" in semverIdKt, semverIdKt)

        val semverParseKt =
            renderSingleKotlinFile(
                semverParseSrc,
                FileHeaderContext(
                    packageName = "$semverNs.parse",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = semverNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(semverMeta),
            ).text
        assertContains(semverParseKt, "var pos: Position = Position.Major")
        assertContains(semverParseKt, ".takeIf { it.startsWith('.') }?.substring(1)")
        assertContains(semverParseKt, ".takeIf { it.endsWith('+') }?.dropLast(1)")

        // 5. ExternalKotlinSymbolWalker indexes sibling serdecore packages under serde-kotlin
        val serdePkgs = linkedMapOf<String, LinkedHashSet<String>>()
        ExternalKotlinSymbolWalker(
            sourceText = "package io.github.kotlinmania.serdecore.de\npublic interface Deserialize<T>\n",
            expectedCrateNs = "io.github.kotlinmania.serde",
            pkgMapBySym = serdePkgs,
            twoFieldResultFns = linkedSetOf(),
            nullableReturnFns = linkedSetOf(),
            fnConstParams = linkedMapOf(),
            tupleStructArity = linkedMapOf(),
            enumVariantTypeArity = linkedMapOf(),
            unitEnumVariants = linkedSetOf(),
            companionExtensionPackages = linkedMapOf(),
            fnReturnTypes = linkedMapOf(),
            fnParamSimpleTypes = linkedMapOf(),
            traitConstTypes = linkedMapOf(),
        ).scan()
        assertContains(serdePkgs["Deserialize"].orEmpty(), "io.github.kotlinmania.serdecore.de")
    }

    @Test
    fun wave57StdPartitionAndWave45ZeroErrorFixes() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val stdNs = "io.github.kotlinmania.rustlang.std"

        // 1. unicode-ident: cross-file const CHUNK: usize must NOT emit redundant CHUNK.toInt()
        val uiTablesSrc =
            """
            #[repr(C, align(8))]
            pub(crate) struct Align8<T>(pub(crate) T);
            pub(crate) const CHUNK: usize = 64;
            pub(crate) static TRIE_START: Align8<[u8; 4]> = Align8([1, 2, 3, 4]);
            pub(crate) static LEAF: Align8<[u8; 4]> = Align8([1, 2, 3, 4]);
            """.trimIndent()
        val uiLibSrc =
            """
            use crate::tables::{CHUNK, LEAF, TRIE_START};
            static ZERO: u8 = 0;
            pub fn is_xid_start(ch: char) -> bool {
                let chunk = *TRIE_START.0.get(ch as usize / 8 / CHUNK).unwrap_or(&ZERO);
                let offset = chunk as usize * CHUNK / 2 + ch as usize / 8 % CHUNK;
                unsafe { LEAF.0.get_unchecked(offset) }.wrapping_shr(ch as u32 % 8) & 1 != 0
            }
            """.trimIndent()
        val uiMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf("tables.rs" to uiTablesSrc, "lib.rs" to uiLibSrc),
                splitModuleRoots = true,
            )
        val uiKt =
            renderSingleKotlinFile(
                uiLibSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.unicodeident",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.unicodeident",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                    scalarChar = true,
                ).withCrateMetadata(uiMeta),
            ).text
        assertFalse("CHUNK.toInt()" in uiKt, uiKt)

        // 2. unicode-width: Align32<[[u8; 4]; 2]> double index -> UByte shift/and, RustChar/UByte.into(),
        //    wrapping_add_signed, WidthInfo::COMBINING_LONG_SOLIDUS_OVERLAY in match, Pair<Byte, _> if-width,
        //    and --scalar-char String.chars().rfold(...)
        val uwSrc =
            """
            #[repr(align(32))]
            struct Align32<T>(T);
            static WIDTH_LEAVES: Align32<[[u8; 4]; 2]> = Align32([[1, 2, 3, 4], [5, 6, 7, 8]]);
            #[derive(Clone, Copy, PartialEq, Eq)]
            pub struct WidthInfo(u16);
            impl WidthInfo {
                pub const DEFAULT: Self = WidthInfo(0);
                pub const COMBINING_LONG_SOLIDUS_OVERLAY: Self = WidthInfo(1);
            }
            pub fn lookup_width(c: char) -> (u8, WidthInfo) {
                let cp = c as usize;
                let packed_widths = WIDTH_LEAVES.0[0][cp >> 2 & 0x3];
                let width = packed_widths >> (2 * (cp & 0x3)) & 0x3;
                if width < 3 {
                    (width, WidthInfo::DEFAULT)
                } else {
                    (2, WidthInfo::COMBINING_LONG_SOLIDUS_OVERLAY)
                }
            }
            pub fn single_char_width(c: char) -> Option<usize> {
                Some(lookup_width(c).0.into())
            }
            pub fn width_in_str(c: char, next_info: WidthInfo) -> (i8, WidthInfo) {
                if matches!(next_info, WidthInfo::COMBINING_LONG_SOLIDUS_OVERLAY) {
                    let width = if c == 'a' { 0 } else { 2 };
                    return (width, WidthInfo::DEFAULT);
                }
                let cp: u32 = c.into();
                if cp > 0 {
                    return (1, WidthInfo::DEFAULT);
                }
                (0, WidthInfo::DEFAULT)
            }
            pub fn str_width(s: &str) -> usize {
                s.chars().rfold((0usize, WidthInfo::DEFAULT), |(sum, next_info), c| {
                    let (add, info) = width_in_str(c, next_info);
                    (sum.wrapping_add_signed(add as isize), info)
                }).0
            }
            """.trimIndent()
        val uwKt =
            renderSingleKotlinFile(
                uwSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.unicodewidth.tables",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.unicodewidth",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                    scalarChar = true,
                ),
            ).text
        assertContains(uwKt, "packedWidths.toUInt() shr")
        assertContains(uwKt, ".toUByte()")
        assertContains(uwKt, "WidthInfo.COMBINING_LONG_SOLIDUS_OVERLAY")
        assertFalse("WidthInfo.combiningLongSolidusOverlay" in uwKt, uwKt)
        assertContains(uwKt, "val cp: UInt = c.value")
        assertContains(uwKt, "val width: Byte =")
        assertContains(uwKt, "(lookupWidth(c).first).toUsize()")
        assertContains(uwKt, "ArrayDeque<RustChar>")
        assertContains(uwKt, ".asReversed()\n        .fold(")
        assertFalse("wrappingAddSigned" in uwKt, uwKt)

        // 3. unicode-segmentation: immutable lookup_interval -> 0x80u, UShort + 1 -> 1u.toUShort(),
        //    TABLE[range] -> .slice(range), uppercase pub fn Alphabetic -> alphabetic, no pkg-only import,
        //    var cat: WordCat = WordCat.WcAny, and --scalar-char char_indices()
        val usDerivedSrc = "pub fn Alphabetic(_c: char) -> bool { true }"
        val usWordTableSrc =
            """
            #[derive(Clone, Copy, PartialEq, Eq)]
            pub enum WordCat { WC_Any, WC_ZWJ }
            pub use self::WordCat::*;
            pub const WORD_CAT_LOOKUP: &[u16] = &[0, 1, 2];
            pub const WORD_CAT_TABLE: &[(char, char, WordCat)] = &[('a', 'z', WordCat::WC_Any)];
            pub fn word_category(c: char) -> usize {
                let lookup_interval = 0x80;
                let idx = (c as u32 / lookup_interval) as usize;
                let range = WORD_CAT_LOOKUP.get(idx..idx + 2).map(|r| r[0] as usize..(r[1] + 1) as usize).unwrap_or(0..1);
                let slice = &WORD_CAT_TABLE[range];
                let lower = idx as u32 * lookup_interval;
                let upper = lower + lookup_interval - 1;
                (slice.len() as u32 + upper) as usize
            }
            """.trimIndent()
        val usUtilSrc =
            """
            use crate::tables::derived_property;
            use crate::tables::derived_property::Alphabetic;
            use crate::tables::word as wd;
            pub fn check_alpha(c: char, s: &str) -> bool {
                let mut cat = wd::WC_Any;
                cat = wd::WC_ZWJ;
                let _ = cat;
                for (_i, ch) in s.char_indices() {
                    if !Alphabetic(ch) { return false; }
                }
                let _ = derived_property::Alphabetic(c);
                s.chars().next_back().is_some()
            }
            """.trimIndent()
        val usMeta =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "tables/derived_property.rs" to usDerivedSrc,
                    "tables/word.rs" to usWordTableSrc,
                    "util.rs" to usUtilSrc,
                ),
                splitModuleRoots = true,
            )
        val usWordKt =
            renderSingleKotlinFile(
                usWordTableSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.unicodesegmentation.tables.word",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.unicodesegmentation",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                    scalarChar = true,
                ).withCrateMetadata(usMeta),
            ).text
        assertContains(usWordKt, "val lookupInterval = 0x80u")
        assertContains(usWordKt, "WORD_CAT_TABLE.slice(range.let { it.start.toIndex()..it.endInclusive.toIndex() })")
        val usUtilKt =
            renderSingleKotlinFile(
                usUtilSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.unicodesegmentation.util",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.unicodesegmentation",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                    scalarChar = true,
                ).withCrateMetadata(usMeta),
            ).text
        assertFalse("import io.github.kotlinmania.unicodesegmentation.tables.derivedproperty\n" in usUtilKt, usUtilKt)
        assertContains(usUtilKt, "import io.github.kotlinmania.unicodesegmentation.tables.derivedproperty.alphabetic")
        assertContains(usUtilKt, "alphabetic(ch)")
        assertContains(usUtilKt, "var cat: WordCat = WordCat.WcAny")
        assertContains(usUtilKt, "ArrayDeque<Pair<Usize, RustChar>>")
        assertContains(usUtilKt, ".removeLastOrNull()")

        // 4. glob: PatternToken::Char import suppressed so kotlin.Char is never shadowed
        val globSrc =
            """
            pub enum PatternToken { AnyChar, Char(char) }
            use PatternToken::{AnyChar, Char};
            pub fn make(c: char) -> PatternToken {
                let _ = AnyChar;
                Char(c)
            }
            """.trimIndent()
        val globKt =
            renderSingleKotlinFile(
                globSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.glob",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.glob",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertFalse("import io.github.kotlinmania.glob.PatternToken.Char" in globKt, globKt)
        assertContains(globKt, "PatternToken.Char(c)")

        // 5. log: Ordering activates sync.atomic extensions, format_args! -> Arguments, Iterator tail -> .iterator()
        val logSrc =
            """
            use core::fmt::Arguments;
            use core::sync::atomic::Ordering;
            pub struct Record<'a> { pub args: Arguments<'a> }
            pub fn set_level(n: usize) {
                MAX_LEVEL.store(n, Ordering::Relaxed);
            }
            pub fn make_rec() -> Record<'static> {
                Record { args: format_args!("") }
            }
            pub fn iter_levels() -> impl Iterator<Item = usize> {
                (1..6).map(|i| i)
            }
            """.trimIndent()
        val logKt =
            renderSingleKotlinFile(
                logSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.log",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.log",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(logKt, "import $coreNs.sync.atomic.store")
        assertContains(logKt, "Arguments.fromStr(\"\")")
        assertContains(logKt, ".iterator()")

        // 6. std io::prelude::*, NonZero::new(*ptr), digest Box<dyn Trait> no .deref(), base64ct E::Unpadded::decode,
        //    ExternalKotlinSymbolWalker default-public serdecore, libm dual-cfg Core, pathdiff inline feature mod
        val stdTcpSrc =
            """
            use crate::io::prelude::*;
            pub fn use_read<R: Read>(_r: &mut R) {}
            """.trimIndent()
        val stdTcpKt =
            renderSingleKotlinFile(
                stdTcpSrc,
                FileHeaderContext(
                    packageName = "$stdNs.net.tcp",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = stdNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(stdTcpKt, "import $allocNs.io.read.Read")

        val digestSrc =
            """
            pub trait DynDigest {
                fn box_clone(&self) -> Box<dyn DynDigest>;
            }
            impl Clone for Box<dyn DynDigest> {
                fn clone(&self) -> Self {
                    self.box_clone()
                }
            }
            """.trimIndent()
        val digestKt =
            renderSingleKotlinFile(
                digestSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.digest",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.digest",
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertFalse("boxClone().deref()" in digestKt, digestKt)

        val serdeDefaultPublicPkgs = linkedMapOf<String, LinkedHashSet<String>>()
        ExternalKotlinSymbolWalker(
            sourceText = "package io.github.kotlinmania.serdecore.ser\ninterface Serialize {\n    fun serialize()\n}\n",
            expectedCrateNs = "io.github.kotlinmania.serde",
            pkgMapBySym = serdeDefaultPublicPkgs,
            twoFieldResultFns = linkedSetOf(),
            nullableReturnFns = linkedSetOf(),
            fnConstParams = linkedMapOf(),
            tupleStructArity = linkedMapOf(),
            enumVariantTypeArity = linkedMapOf(),
            unitEnumVariants = linkedSetOf(),
            companionExtensionPackages = linkedMapOf(),
            fnReturnTypes = linkedMapOf(),
            fnParamSimpleTypes = linkedMapOf(),
            traitConstTypes = linkedMapOf(),
        ).scan()
        assertContains(serdeDefaultPublicPkgs["Serialize"].orEmpty(), "io.github.kotlinmania.serdecore.ser")

        val libmPlan =
            collectModuleCfgPartitions(
                mapOf(
                    "math/mod.rs" to
                        """
                        #[cfg(feature = "unstable-public-internals")]
                        pub mod support;
                        #[cfg(not(feature = "unstable-public-internals"))]
                        pub(crate) mod support;
                        """.trimIndent(),
                    "math/support/mod.rs" to "pub fn helper() {}",
                ),
            )
        assertTrue(libmPlan.partitionsForRelPath("math/support/mod.rs") == listOf(CfgSourcePartition.Core))

        val pathdiffPlan =
            collectModuleCfgPartitions(
                mapOf(
                    "lib.rs" to
                        """
                        pub fn diff_paths() {}
                        #[cfg(feature = "camino")]
                        mod utf8_paths {
                            pub fn diff_utf8_paths() {}
                        }
                        """.trimIndent(),
                ),
            )
        assertContains(pathdiffPlan.allPartitionedFeatures, "camino")
    }

    @Test
    fun wave58CrashesStdFacadesAndWave4510MultiplierFixes() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val stdNs = "io.github.kotlinmania.rustlang.std"

        // 1. libm: OtherSign<Self::Unsigned> projected type alias no longer crashes + crate traits Float/Int not prefixed with kotlin.
        val libmFiles =
            listOf(
                "math/support/int_traits.rs" to
                    """
                    pub trait MinInt {
                        type OtherSign: MinInt;
                        type Unsigned: MinInt;
                    }
                    pub type OtherSign<I> = <I as MinInt>::OtherSign;
                    pub trait Int: MinInt {
                        fn signed(self) -> OtherSign<Self::Unsigned>;
                        fn unsigned(self) -> Self::Unsigned;
                    }
                    """.trimIndent(),
                "math/support/float_traits.rs" to
                    """
                    use super::int_traits::Int;
                    pub trait Float {
                        type Int: Int;
                        fn to_bits(self) -> Self::Int;
                    }
                    """.trimIndent(),
                "math/generic/ceil.rs" to
                    """
                    use crate::math::support::float_traits::Float;
                    use crate::math::support::int_traits::Int;
                    pub fn ceil<F: Float>(x: F) -> F where F::Int: Int { x }
                    """.trimIndent(),
            )
        val libmMeta = buildCrateRawAbiMetadataFromSources(libmFiles, splitModuleRoots = true)
        val intTraitsKt =
            renderSingleKotlinFile(
                libmFiles[0].second,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.libm.math.support.inttraits",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libm",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(libmMeta),
            ).text
        assertContains(intTraitsKt, "fun signed(): OtherSign")
        val ceilKt =
            renderSingleKotlinFile(
                libmFiles[2].second,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.libm.math.generic.ceil",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libm",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(libmMeta),
            ).text
        assertFalse("kotlin.Float<" in ceilKt, ceilKt)
        assertFalse("kotlin.Int<" in ceilKt, ceilKt)

        // 2. anstream: match (state, *value) with uninferred loop var n as u8 does not crash
        val anstreamSrc =
            """
            pub enum State { Normal, Ansi256 }
            pub struct Ansi256Color(pub u8);
            pub fn dispatch(params: &Params) {
                let state = State::Ansi256;
                for param in params {
                    for value in param {
                        match (state, *value) {
                            (State::Ansi256, n) => {
                                let _c = Ansi256Color(n as u8);
                            }
                            _ => {}
                        }
                    }
                }
            }
            """.trimIndent()
        val anstreamKt =
            renderSingleKotlinFile(
                anstreamSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.anstream.adapter.wincon",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.anstream",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(anstreamKt, "Ansi256Color(")

        // 3. iana-time-zone: qualified core.error.Error override fun source() + cfg(any(test, target_os="android")) fn is NOT @Test
        val ianaSrc =
            """
            use std::io::Error;
            pub enum GetTimezoneError {
                IoError(Error),
                OsError,
            }
            impl std::error::Error for GetTimezoneError {
                fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
                    match self {
                        GetTimezoneError::IoError(err) => Some(err),
                        GetTimezoneError::OsError => None,
                    }
                }
            }
            #[cfg(any(test, target_os = "android"))]
            pub(crate) fn android_helper() -> usize { 1 }
            """.trimIndent()
        val ianaKt =
            renderSingleKotlinFile(
                ianaSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.ianatimezone",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.ianatimezone",
                    crateNamespaces = mapOf("core" to coreNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(ianaKt, "public override fun source():")
        assertFalse("@kotlin.test.Test" in ianaKt, ianaKt)

        // 4. anstyle + pulldown-cmark: *Assign overrides, Sub override operator minus, Index -> operator fun get
        val opsSrc =
            """
            use core::ops::{BitOrAssign, Index, Sub, SubAssign};
            pub struct Effects(pub u16);
            impl BitOrAssign for Effects {
                fn bitor_assign(&mut self, rhs: Effects) { self.0 |= rhs.0; }
            }
            impl Sub for Effects {
                type Output = Effects;
                fn sub(self, rhs: Effects) -> Effects { Effects(self.0 & !rhs.0) }
            }
            impl SubAssign for Effects {
                fn sub_assign(&mut self, rhs: Effects) { self.0 &= !rhs.0; }
            }
            impl Index<usize> for Effects {
                type Output = u16;
                fn index(&self, idx: usize) -> &u16 { let _ = idx; &self.0 }
            }
            """.trimIndent()
        val opsKt =
            renderSingleKotlinFile(
                opsSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.anstyle",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.anstyle",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(opsKt, "public override fun bitorAssign(")
        assertContains(opsKt, "public override fun subAssign(")
        assertContains(opsKt, "public override operator fun minus(")
        assertContains(opsKt, "public open operator fun get(index: Usize): UShort = this.index(index)")

        // 5. owo-colors: <_ as Display>::fmt(&self.0, f)? -> strongly typed fmtTFn + witness dispatch
        val owoSrc =
            """
            use core::fmt;
            pub struct BoldDisplay<'a, T: ?Sized>(pub &'a T);
            impl<'a, T: ?Sized + fmt::Display> fmt::Display for BoldDisplay<'a, T> {
                fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                    f.write_str("bold")?;
                    <_ as fmt::Display>::fmt(&self.0, f)?;
                    f.write_str("reset")
                }
            }
            """.trimIndent()
        val owoKt =
            renderSingleKotlinFile(
                owoSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.owocolors.styles",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.owocolors",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(owoKt, "fmtTFn: (T, StringBuilder) -> Result<Unit, Error>")
        assertContains(owoKt, "fmtTFn(this.value, f)")
        assertFalse("Any.fmt(" in owoKt, owoKt)

        // 6. log panic! -> kotlin.error when error() is shadowed + unicode-width Pair<UByte, _> + unicode-segmentation map_or IntRange + sha2 State256 alias + bytes [_; SIZE] + url alloc::string::String + once_cell/serde_json module alias chaining + base64ct ok_or
        val multiSrc =
            """
            use alloc::string::String;
            use core::sync::atomic;
            use atomic::{AtomicUsize, Ordering};
            use core::result;
            pub fn error(_msg: &str) {}
            pub fn fail_now() -> result::Result<(), u8> {
                panic!("boom");
            }
            pub fn take_str(input: &str) -> bool {
                input.starts_with('[')
            }
            pub type State256 = [u32; 8];
            pub const H256: State256 = [1, 2, 3, 4, 5, 6, 7, 8];
            pub fn width_pair(w: u8, flag: bool) -> (u8, bool) {
                if w < 3 {
                    (w, flag)
                } else {
                    match w {
                        3 => (1, true),
                        _ => (2, false),
                    }
                }
            }
            pub fn slice_lookup(tbl: &[u8], lookup: &[u8], idx: usize) -> &[u8] {
                let range = lookup.get(idx..idx + 2).map_or(0..1, |r| (r[0] as usize)..(r[1] as usize));
                &tbl[range]
            }
            pub fn read_be_u16(chunk: &[u8]) -> Option<u16> {
                const SIZE: usize = 2;
                chunk.get(..SIZE).map(|src| unsafe { u16::from_be_bytes(*(src as *const _ as *const [_; SIZE])) })
            }
            pub enum ErrKind { InvalidLength }
            pub fn add_checked(mut out_pos: usize, n: usize) -> Result<usize, ErrKind> {
                out_pos = out_pos.checked_add(n).ok_or(ErrKind::InvalidLength)?;
                Ok(out_pos)
            }
            pub fn use_atomic(a: &AtomicUsize) -> usize {
                a.load(Ordering::Acquire)
            }
            """.trimIndent()
        val multiKt =
            renderSingleKotlinFile(
                multiSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.multi",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.multi",
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(multiKt, "kotlin.error(\"boom\")")
        assertContains(multiKt, "import $coreNs.sync.atomic.AtomicUsize")
        assertContains(multiKt, "import $coreNs.sync.atomic.Ordering")
        assertContains(multiKt, "input.startsWith('[')")
        assertFalse("input.asStr()" in multiKt, multiKt)
        assertContains(multiKt, "public val H256: State256 = uintArrayOf(")
        assertContains(multiKt, "Pair(1u.toUByte(), true)")
        assertContains(multiKt, "tbl.slice(range)")
        assertContains(multiKt, "rustDerefPtr<List<UByte>>")
        assertContains(multiKt, "Result.Ok<Usize, ErrKind>(it)")

        // 7. serde_json sibling trait Read does NOT get bogus <*> + btree R: Iterator<Item=usize> + rust-lang TcpStream byRef() + Wstr *as_ptr()
        val serdeFiles =
            listOf(
                "read.rs" to "pub trait Read<'de> { fn peek(&mut self) -> Option<u8>; }",
                "de.rs" to
                    """
                    use crate::read::Read;
                    pub struct Deserializer<R> { read: R }
                    impl<'de, R: Read<'de>> Deserializer<R> {
                        pub fn new(read: R) -> Self { Deserializer { read } }
                    }
                    """.trimIndent(),
            )
        val serdeMeta = buildCrateRawAbiMetadataFromSources(serdeFiles, splitModuleRoots = true)
        val deKt =
            renderSingleKotlinFile(
                serdeFiles[1].second,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.serdejson.de",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.serdejson",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(serdeMeta),
            ).text
        assertFalse("Read<*>" in deKt, deKt)

        val btreeStdSrc =
            """
            use core::io::{Read, Write, Result as IoResult};
            use core::num::NonZero;
            use core::ptr::NonNull;
            pub fn fix_children<R: Iterator<Item = usize>>(_range: R) {}
            pub fn call_fix(len: usize) { fix_children(0..len); }
            pub struct Stream;
            impl Read for Stream {
                fn read(&mut self, _buf: &mut [u8]) -> IoResult<usize> { Ok(0) }
            }
            impl Write for Stream {
                fn write(&mut self, _buf: &[u8]) -> IoResult<usize> { Ok(0) }
                fn flush(&mut self) -> IoResult<()> { Ok(()) }
            }
            pub struct WStrUnits { lpwstr: NonNull<u16> }
            impl WStrUnits {
                pub fn peek(&self) -> Option<NonZero<u16>> {
                    unsafe { NonZero::new(*self.lpwstr.as_ptr()) }
                }
            }
            """.trimIndent()
        val btreeStdKt =
            renderSingleKotlinFile(
                btreeStdSrc,
                FileHeaderContext(
                    packageName = "$stdNs.net.tcp",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = stdNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(btreeStdKt, "(0u.toUsize() until len).asIterable().iterator()")
        assertContains(btreeStdKt, "public override fun byRef(): Stream = this")
        assertContains(btreeStdKt, "(PrimitiveLayouts.U16).readNative((this.lpwstr.asPtr()).rawAddress)")
    }

    @Test
    fun wave59CompactByteTablesAndStdRemainingFixes() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val stdNs = "io.github.kotlinmania.rustlang.std"

        // 1. Large byte array (>= 128 bytes) lowers to chunked hex decoding (prevents Chrome WasmGC init crash & ktlint O(N^2) hang)
        val bigHexElems = (0 until 140).joinToString(", ") { "0x${(it and 0xFF).toString(16).padStart(2, '0')}" }
        val bigTableSrc =
            """
            pub static LEAF: [u8; 140] = [$bigHexElems];
            pub const LOOKUP: &[u8] = &[$bigHexElems];
            """.trimIndent()
        val bigTableKt =
            renderSingleKotlinFile(
                bigTableSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.unicodeident.tables",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.unicodeident",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(bigTableKt, ".joinToString(\"\")")
        assertContains(bigTableKt, "UByteArray(")
        assertContains(bigTableKt, "List(")
        assertFalse("ubyteArrayOf(" in bigTableKt, bigTableKt)
        assertTrue(bigTableKt.lines().all { it.length <= 220 }, "Expected wrapped compact lines:\n$bigTableKt")

        // 2. ToSocketAddrs<Iter> returning Result<Self::Iter, Error> must NOT mark Iter as `out` (Result is invariant)
        //    + ReentrantLockGuard<RefCell<...>> derefs cleanly
        //    + io::copy resolves to alloc.io.copy.copy
        val stdSrc =
            """
            use crate::io::{self, Error, Result as IoResult};
            use crate::cell::RefCell;
            use crate::sync::ReentrantLockGuard;
            pub trait ToSocketAddrs {
                type Iter;
                fn to_socket_addrs(&self) -> IoResult<Self::Iter>;
            }
            pub fn read_guard(g: &ReentrantLockGuard<'_, RefCell<usize>>) -> usize {
                *g.borrow()
            }
            pub fn copy_streams<R, W>(r: &mut R, w: &mut W) -> io::Result<u64> {
                io::copy(r, w)
            }
            """.trimIndent()
        val stdKt =
            renderSingleKotlinFile(
                stdSrc,
                FileHeaderContext(
                    packageName = "$stdNs.net.socketaddr",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = stdNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(stdKt, "public interface ToSocketAddrs<Iter>")
        assertFalse("ToSocketAddrs<out Iter>" in stdKt, stdKt)
        assertContains(stdKt, "import io.github.kotlinmania.rustlang.alloc.io.copy.copy")
        assertContains(stdKt, "copy(r, w)")

        // 3. 2D byte tables (e.g. unicode-width Align64<[[u8; 32]; 6]>) emit compact hex arrayOf(...).map { ... }
        val row32 = (0 until 32).joinToString(", ") { "0x${(it and 0xFF).toString(16).padStart(2, '0')}" }
        val rows6 = (0 until 6).joinToString(", ") { "[$row32]" }
        val table2dSrc =
            """
            pub struct Align32<T>(pub T);
            pub static LEAVES: Align32<[[u8; 32]; 6]> = Align32([$rows6]);
            """.trimIndent()
        val table2dKt =
            renderSingleKotlinFile(
                table2dSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.unicodewidth.tables",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.unicodewidth",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(table2dKt, "arrayOf(")
        assertContains(table2dKt, ").map { h -> UByteArray(")
        assertFalse("ubyteArrayOf(" in table2dKt, table2dKt)

        // 4. log-kotlin: Some(MaybeStaticStr::Static(s)) smart-casts matchVal without redundant `as` cast
        val logSrc =
            """
            pub enum MaybeStaticStr {
                Static(&'static str),
                Str(&'static str),
            }
            pub struct Record {
                module_path: Option<MaybeStaticStr>,
            }
            impl Record {
                pub fn module_path_static(&self) -> Option<&'static str> {
                    match self.module_path {
                        Some(MaybeStaticStr::Static(s)) => Some(s),
                        _ => None,
                    }
                }
            }
            """.trimIndent()
        val logKt =
            renderSingleKotlinFile(
                logSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.log",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.log",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(logKt, "is MaybeStaticStr.Static ->")
        assertContains(logKt, "val (s) = matchVal")
        assertFalse("matchVal as MaybeStaticStr.Static" in logKt, logKt)

        // 5. anstyle-kotlin: `impl Into<Color>` lowers to `Color` with `.into()` elided + `f.alternate()` -> `false`
        val anstyleSrc =
            """
            use core::fmt;
            pub struct Color(pub u8);
            pub struct Style { pub bg: Option<Color> }
            impl Style {
                pub fn bg_color(mut self, c: Option<Color>) -> Self { self.bg = c; self }
                pub fn fmt_it(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                    if f.alternate() { Ok(()) } else { Ok(()) }
                }
            }
            impl Color {
                pub fn on(self, background: impl Into<Color>) -> Style {
                    Style { bg: None }.bg_color(Some(background.into()))
                }
            }
            """.trimIndent()
        val anstyleKt =
            renderSingleKotlinFile(
                anstyleSrc,
                FileHeaderContext(
                    packageName = "ai.solace.tui.anstyle",
                    projectGroup = "ai.solace.tui",
                    projectNamespace = "ai.solace.tui.anstyle",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(anstyleKt, "public open fun on(background: Color): Style")
        assertFalse("background.into()" in anstyleKt, anstyleKt)
        assertContains(anstyleKt, "if (false)")
        assertFalse("f.alternate()" in anstyleKt, anstyleKt)

        // 6. btree-kotlin: same-file unique method signature infers Iterator<Int> for Range even when receiver type is uninferred
        val btreeNodeSrc =
            """
            pub struct NodeRef;
            pub struct PairNode(pub NodeRef, pub NodeRef);
            impl NodeRef {
                pub fn correct_childrens_parent_links<R: core::iter::Iterator<Item = usize>>(&mut self, _range: R) {}
            }
            pub fn fix_pair(p: PairNode, start: usize, end: usize) {
                let (mut left, mut right) = (p.0, p.1);
                left.correct_childrens_parent_links(start..end);
                right.correct_childrens_parent_links(0..end);
            }
            """.trimIndent()
        val btreeNodeKt =
            renderSingleKotlinFile(
                btreeNodeSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.btree.node",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.btree",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(btreeNodeKt, "(start until end).asIterable().iterator()")
        assertContains(btreeNodeKt, "(0u.toUsize() until end).asIterable().iterator()")

        // 7. byteorder-kotlin: `*((&n.to_be()) as *const u16 as *const [u8; 2])` lowers to inline bytes, NOT unresolved core.num.toNeBytes
        val byteorderSrc =
            """
            pub fn u16_ne_bytes(n: u16) -> [u8; 2] {
                unsafe { *(&n.to_be() as *const u16 as *const [u8; 2]) }
            }
            """.trimIndent()
        val byteorderKt =
            renderSingleKotlinFile(
                byteorderSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.byteorder",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.byteorder",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(byteorderKt, "ubyteArrayOf(")
        assertFalse("core.num.toNeBytes" in byteorderKt, byteorderKt)
        assertFalse(".toNeBytes()" in byteorderKt, byteorderKt)
    }

    @Test
    fun wave60DefaultTypeArgsCallbackWrapExternalCompanionsBitflagsAndBinFiltering() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"

        // 1. Cross-file default generic type arguments (e.g. NamedTempFile<F = File>, ErrorImpl<E = ()>)
        val defaultSrc =
            """
            pub fn open_temp(x: NamedTempFile, e: ErrorImpl) -> NamedTempFile {
                let _ = e;
                x
            }
            """.trimIndent()
        val defaultKt =
            renderSingleKotlinFile(
                defaultSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.tempfile.api",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.tempfile",
                    crateNamespaces = mapOf("core" to coreNs),
                    crateSymbolSubpackages = mapOf("NamedTempFile" to listOf("file"), "File" to listOf("fs"), "ErrorImpl" to listOf("error")),
                    crateOwnerDefaultTypeArgs = mapOf("NamedTempFile" to listOf("File"), "ErrorImpl" to listOf("Unit")),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(defaultKt, "x: NamedTempFile<File>")
        assertContains(defaultKt, "e: ErrorImpl<Unit>")
        assertContains(defaultKt, "import io.github.kotlinmania.tempfile.fs.File")

        // 2. Bare top-level functions passed to map_err / any wrap into `{ fn(it) }` (zstd mapErrorCode, unicode-segmentation isAlphanumeric)
        val callbackSrc =
            """
            use crate::util::{map_error_code, is_alphanumeric};
            pub fn run_it(r: Result<usize, usize>, xs: &[char]) -> Result<usize, String> {
                let _ = xs.iter().any(is_alphanumeric);
                r.map_err(map_error_code)
            }
            """.trimIndent()
        val callbackKt =
            renderSingleKotlinFile(
                callbackSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.zstd.bulk",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.zstd",
                    crateNamespaces = mapOf("core" to coreNs),
                    crateSymbolSubpackages = mapOf("mapErrorCode" to listOf("util"), "isAlphanumeric" to listOf("util")),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(callbackKt, ".any({ isAlphanumeric(it) })")
        assertContains(callbackKt, ".mapErr({ mapErrorCode(it) })")

        // 3. External companion extension does NOT falsely import alloc.io.error.new for core.error.Error or ed25519.signature.Error
        val extCompSrc =
            """
            use core::error::Error;
            pub fn make_err() -> Error {
                Error::new()
            }
            """.trimIndent()
        val extCompKt =
            renderSingleKotlinFile(
                extCompSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.ed25519dalek",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.ed25519dalek",
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    externalCompanionExtensionPackages = mapOf("Error.new" to listOf("$allocNs.io.error")),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertFalse("alloc.io.error.new" in extCompKt, extCompKt)

        // 4. Path-qualified `bitflags::bitflags!` expands into a real struct + flag constants + bitwise methods/operators
        val bitflagsSrc =
            """
            bitflags::bitflags! {
                /// Option flags
                #[derive(Debug, Clone, Copy, PartialEq, Eq)]
                pub struct Options: u32 {
                    const ENABLE_TABLES = 1 << 1;
                    const ENABLE_FOOTNOTES = 1 << 2;
                }
            }
            """.trimIndent()
        val bitflagsKt =
            renderSingleKotlinFile(
                bitflagsSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.pulldowncmark",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.pulldowncmark",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(bitflagsKt, "public open class Options(")
        assertContains(bitflagsKt, "ENABLE_TABLES")
        assertContains(bitflagsKt, "ENABLE_FOOTNOTES")
        assertContains(bitflagsKt, "public open fun contains(")
        assertContains(bitflagsKt, "public fun empty(): Options")

        // 5. unicode-width: #[derive(PartialEq, Eq, Debug)] on open class emits equals/hashCode/toString + non-mut static emits val
        val widthInfoSrc =
            """
            #[derive(Clone, Copy, Debug, PartialEq, Eq)]
            pub struct WidthInfo(pub u16);
            static IMMUT_TABLE: &[u8] = &[1, 2, 3];
            static mut MUT_COUNTER: u32 = 0;
            """.trimIndent()
        val widthInfoKt =
            renderSingleKotlinFile(
                widthInfoSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.unicodewidth.tables",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.unicodewidth",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(widthInfoKt, "override fun equals(other: Any?): Boolean")
        assertContains(widthInfoKt, "override fun hashCode(): Int")
        assertContains(widthInfoKt, "override fun toString(): String")
        assertContains(widthInfoKt, "val IMMUT_TABLE:")
        assertContains(widthInfoKt, "var MUT_COUNTER:")

        // 6. Box<MaybeUninit<T>, A>.assume_init() calls alloc.boxed.assumeInit without deref()
        //    + ReentrantLockGuard<RefCell<...>> field auto-derefs on borrow_mut()
        val boxAndGuardSrc =
            """
            use alloc::boxed::Box;
            use core::alloc::Allocator;
            use core::cell::RefCell;
            use crate::sync::ReentrantLockGuard;
            pub struct LeafNode;
            pub fn alloc_leaf<A: Allocator>(alloc: A) -> Box<LeafNode, A> {
                let leaf = Box::<LeafNode, A>::new_uninit_in(alloc);
                unsafe { leaf.assume_init() }
            }
            pub struct StdoutLock {
                inner: ReentrantLockGuard<'static, RefCell<usize>>,
            }
            impl StdoutLock {
                pub fn touch(&mut self) {
                    let _ = self.inner.borrow_mut();
                }
            }
            """.trimIndent()
        val boxAndGuardKt =
            renderSingleKotlinFile(
                boxAndGuardSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.rustlang.std.io.stdio",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.rustlang.std",
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(boxAndGuardKt, "leaf.assumeInit()")
        assertFalse("leaf.deref().assumeInit()" in boxAndGuardKt, boxAndGuardKt)
        assertContains(boxAndGuardKt, "this.inner.deref().borrowMut()")

        // 7. anstyle: core::ops::{BitOrAssign,Sub,SubAssign} align overridden param name `other` -> `rhs`
        //    + log: private `mod sealed { pub trait KVs }` & standalone impl emit `internal` (Swift Export safe)
        //    + unicode-ident: compact hex byte table arg wraps onto its own line inside `Align8(\n    run { ... },\n)`
        val opsAndSealedSrc =
            """
            pub struct Effects(pub u8);
            impl core::ops::BitOrAssign<Effects> for Effects {
                fn bitor_assign(&mut self, other: Effects) {
                    self.0 |= other.0;
                }
            }
            impl core::ops::Sub<Effects> for Effects {
                type Output = Effects;
                fn sub(self, other: Effects) -> Effects {
                    Effects(self.0 & !other.0)
                }
            }
            mod sealed {
                pub trait KVs<'a> {
                    fn into_kvs(self) -> Option<&'a [(&'a str, &'a str)]>;
                }
            }
            use self::sealed::KVs;
            impl<'a> KVs<'a> for &'a [(&'a str, &'a str)] {
                fn into_kvs(self) -> Option<&'a [(&'a str, &'a str)]> {
                    Some(self)
                }
            }
            pub struct Align8<T>(pub T);
            static TABLE: Align8<[u8; 130]> = Align8([${(0 until 130).joinToString(", ") { "0x${(it and 0xFF).toString(16).padStart(2, '0')}" }}]);
            """.trimIndent()
        val opsAndSealedKt =
            renderSingleKotlinFile(
                opsAndSealedSrc,
                FileHeaderContext(
                    packageName = "ai.solace.tui.anstyle",
                    projectGroup = "ai.solace.tui",
                    projectNamespace = "ai.solace.tui.anstyle",
                    crateNamespaces = mapOf("core" to coreNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(opsAndSealedKt, "public override fun bitorAssign(rhs: Effects)")
        assertContains(opsAndSealedKt, "public override fun sub(rhs: Effects): Effects")
        assertContains(opsAndSealedKt, "internal interface KVs")
        assertContains(opsAndSealedKt, "internal fun List<Pair<String, String>>.intoKvs()")
        assertContains(opsAndSealedKt, "Align8(\n        run {")
    }

    @Test
    fun wave61MacroMultiTokenRepetitionCfgDispatcherRefMutPostDerefPointerAbiAndScalarCharTests() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val stdNs = "io.github.kotlinmania.rustlang.std"

        // 1. Multi-token punct repetition separator `$(b == $sep) ||+` + byte-slice `starts_with`/`ends_with`
        val macroAndSliceSrc =
            """
            macro_rules! path_separator_bytes {
                ($(${'$'}sep:literal),+) => (
                    pub const fn is_sep_byte(b: u8) -> bool {
                        $(b == ${'$'}sep) ||+
                    }
                )
            }
            path_separator_bytes!(b'\\', b'/');
            pub fn has_double_slash(path_os: &[u8]) -> bool {
                path_os.starts_with(b"//") && path_os.ends_with(b"/")
            }
            """.trimIndent()
        val macroAndSliceKt =
            renderSingleKotlinFile(
                macroAndSliceSrc,
                FileHeaderContext(
                    packageName = "$stdNs.sys.path.unix",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = stdNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(macroAndSliceKt, "public fun isSepByte(b: UByte): Boolean = b == 92u.toUByte() || b == 47u.toUByte()")
        assertContains(macroAndSliceKt, "import $coreNs.slice.startsWith")
        assertContains(macroAndSliceKt, "import $coreNs.slice.endsWith")
        assertContains(macroAndSliceKt, "\"//\".encodeToByteArray().map { it.toUByte() }")

        // 2. RefMut `.value` auto-deref on chained `this.inner.borrowMut().write(buf)` + BufRead<StdinLock>
        val stdioSrc =
            """
            use core::cell::RefCell;
            use alloc::io::{BufRead, Read};
            use crate::sync::ReentrantLockGuard;
            pub struct LineWriter<W>(W);
            impl<W> LineWriter<W> {
                pub fn write(&mut self, buf: &[u8]) -> usize { buf.len() }
            }
            pub struct StdoutLock {
                inner: ReentrantLockGuard<RefCell<LineWriter<i32>>>,
            }
            impl StdoutLock {
                pub fn write_bytes(&mut self, buf: &[u8]) -> usize {
                    self.inner.borrow_mut().write(buf)
                }
            }
            pub struct StdinLock;
            impl Read for StdinLock {}
            impl BufRead for StdinLock {}
            """.trimIndent()
        val stdioKt =
            renderSingleKotlinFile(
                stdioSrc,
                FileHeaderContext(
                    packageName = "$stdNs.io.stdio",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = stdNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(stdioKt, "this.inner.deref().borrowMut().value.write(buf)")
        assertContains(stdioKt, ": Read<StdinLock>, BufRead<StdinLock>")

        // 3. Associated `File::open(&path, opts)` must NOT inherit `extern "C" fn open(*const c_char, i32)` pointer ABI
        val fsFiles =
            listOf(
                "libc_ext.rs" to
                    """
                    extern "C" {
                        pub fn open(path: *const i8, oflag: i32) -> i32;
                    }
                    """.trimIndent(),
                "fs_common.rs" to
                    """
                    pub struct Path;
                    pub struct OpenOptions;
                    pub struct File;
                    impl File {
                        pub fn open(path: &Path, opts: &OpenOptions) -> File { File }
                    }
                    pub fn open_it(p: &Path, opts: &OpenOptions) -> File {
                        File::open(p, opts)
                    }
                    """.trimIndent(),
            )
        val fsMeta = buildCrateRawAbiMetadataFromSources(fsFiles, splitModuleRoots = true)
        val fsCommonKt =
            renderSingleKotlinFile(
                fsFiles[1].second,
                FileHeaderContext(
                    packageName = "$stdNs.sys.fs.common",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = stdNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(fsMeta),
            ).text
        assertContains(fsCommonKt, "File.open(p, opts)")
        assertFalse("NonNull.from" in fsCommonKt, fsCommonKt)

        // 4. Same-file enum default generic type parameter (`enum Scheme2<T = Box<ByteStr>>`)
        val schemeSrc =
            """
            pub struct ByteStr;
            pub struct Scheme {
                pub inner: Scheme2,
            }
            pub enum Scheme2<T = Box<ByteStr>> {
                None,
                Other(T),
            }
            """.trimIndent()
        val schemeKt =
            renderSingleKotlinFile(
                schemeSrc,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.http.uri.scheme",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.http",
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(schemeKt, "public var inner: Scheme2<ByteStr>")

        // 5. `--scalar-char` omits redundant `core.char.methods.isAscii` import when `RustChar` owns member `isAscii()`
        val scalarCharKt =
            renderSingleKotlinFile(
                """
                pub fn is_xid_start(ch: char) -> bool {
                    ch.is_ascii()
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.unicodeident",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.unicodeident",
                    crateNamespaces = mapOf("core" to coreNs),
                    scalarChar = true,
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(scalarCharKt, "ch.isAscii()")
        assertFalse("import $coreNs.char.methods.isAscii" in scalarCharKt, scalarCharKt)
    }

    @Test
    fun wave62ScalarCharEmptyElseCfgUnorderedTryBlockSamFieldExternalHomonymAndBufReaderExtTests() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val stdNs = "io.github.kotlinmania.rustlang.std"

        // 1. `--scalar-char` `s.chars()` uses `if (...) { ... } else { ... }` with no `};` EmptyElseBlock finding
        val charsKt =
            renderSingleKotlinFile(
                """
                pub fn count_chars(s: &str) -> usize {
                    s.chars().count()
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.unicodewidth.tables",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.unicodewidth",
                    crateNamespaces = mapOf("core" to coreNs),
                    scalarChar = true,
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(charsKt, "} else {")
        assertFalse("continue } };" in charsKt, charsKt)

        // 2. Macro repetition whose inner pattern starts with the same token as `immediateNext` (`cfg_unordered!`)
        val cfgUnorderedSrc =
            """
            macro_rules! cfg_unordered {
                ($(#[cfg(${'$'}cfg:meta)] ${'$'}os:item)* #[else] ${'$'}fallback:item) => {
                    $(#[cfg(${'$'}cfg)] ${'$'}os)*
                    #[cfg(not(any($(${'$'}cfg),*)))] ${'$'}fallback
                };
            }
            cfg_unordered! {
                #[cfg(target_os = "windows")]
                pub mod os {
                    pub const OS: &str = "windows";
                }
                #[else]
                pub mod os {
                    pub const OS: &str = "unix";
                }
            }
            """.trimIndent()
        val cfgUnorderedExpanded = expandFileMacroRules(recognizeRust(cfgUnorderedSrc).file)
        assertTrue(
            cfgUnorderedExpanded.file.items.any { it is io.github.kotlinmania.syn.Item.Mod && it.ident.cleanIdent() == "os" },
            "Expected expanded Item.Mod(os), got: ${cfgUnorderedExpanded.file.items.map { it::class.simpleName }} (defs=${cfgUnorderedExpanded.definitions.keys})",
        )
        val cfgUnorderedResult =
            renderSingleKotlinFile(
                cfgUnorderedSrc,
                FileHeaderContext(
                    packageName = "$stdNs.sys.envconsts",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = stdNs,
                    crateNamespaces = mapOf("core" to coreNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            )
        val cfgUnorderedCombined =
            (listOf(cfgUnorderedResult.text) + cfgUnorderedResult.companionFiles.map { it.content }).joinToString("\n")
        assertContains(cfgUnorderedCombined, "public val OS: String = \"unix\"")

        // 3. `Metadata::len() -> u64` preserves `ULong` instead of blindly defaulting `.len()` to `Int`,
        //    `try { ... }` with expected `Result<Unit, Error>` uses labeled `run tryBlockN@{ ...; Result.Ok(...) }`,
        //    `Vec::try_reserve` / `Vec::try_with_capacity` `?` converts `TryReserveError -> io::Error` via `fromError(...)`,
        //    and struct literal SAM fields wrap bare function references as `::fn`.
        val fsAndErrorKt =
            renderSingleKotlinFile(
                """
                use core::io::error::Error;
                use alloc::vec::Vec;
                pub struct Metadata;
                impl Metadata {
                    pub fn len(&self) -> u64 { 0 }
                }
                pub fn size_as_usize(m: &Metadata) -> usize {
                    usize::try_from(m.len()).unwrap_or(usize::MAX)
                }
                pub fn reserve_and_try(buf: &mut Vec<u8>) -> Result<(), Error> {
                    buf.try_reserve(16)?;
                    let _v: Vec<u8> = Vec::try_with_capacity(8)?;
                    let r: Result<(), Error> = try {
                        buf.try_reserve(4)?;
                    };
                    r
                }
                pub fn decode_err(_code: i32) -> i32 { 0 }
                pub struct OsFunctions {
                    pub decode: fn(i32) -> i32,
                }
                pub fn make_fns() -> OsFunctions {
                    OsFunctions { decode: decode_err }
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "$stdNs.fs",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = stdNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertFalse("Result.Ok<Int, Nothing>(m.len())" in fsAndErrorKt, fsAndErrorKt)
        assertContains(fsAndErrorKt, "import $allocNs.io.error.fromError")
        assertContains(fsAndErrorKt, "fromError(tryResult.errValue())")
        assertContains(fsAndErrorKt, "run tryBlock")
        assertContains(fsAndErrorKt, "decode = ::decodeErr")

        // 4. Cross-crate homonym guard: external `btree::IntoIter<K, V>` and `vte::Parser` must NOT inherit
        //    same-crate `crateOwnerDefaultTypeArgs` (`IntoIter<T, A = Global>` / `Parser<CB = ()>`).
        val homonymFiles =
            listOf(
                "local_parser.rs" to
                    """
                    pub struct Parser<CB = ()>(CB);
                    pub struct IntoIter<T, A = Global>(T, A);
                    """.trimIndent(),
                "consumer.rs" to
                    """
                    use vte::Parser as VteParser;
                    use btree::IntoIter;
                    pub struct Holder {
                        pub local: crate::local_parser::Parser,
                        pub ext_parser: vte::Parser,
                        pub ext_iter: IntoIter<i32, i32>,
                    }
                    """.trimIndent(),
            )
        val homonymMeta = buildCrateRawAbiMetadataFromSources(homonymFiles, splitModuleRoots = true)
        val homonymKt =
            renderSingleKotlinFile(
                homonymFiles[1].second,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.vt100.consumer",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.vt100",
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "vte" to "io.github.kotlinmania.vte", "btree" to "io.github.kotlinmania.btree"),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(homonymMeta),
            ).text
        assertContains(homonymKt, "public var local: Parser<Unit>")
        assertFalse("vte.Parser<Unit>" in homonymKt, homonymKt)
        assertContains(homonymKt, "public var extIter: IntoIter<Int, Int>")
        assertFalse("IntoIter<Int, Int, Global>" in homonymKt, homonymKt)
    }

    @Test
    fun wave63SliceDerefDispatcherFromStrAndImplKDocLowering() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val stdNs = "io.github.kotlinmania.rustlang.std"

        // 1. Byte-slice starts_with/ends_with, UnsafePinned<MaybeUninit<T>>, CString->CStr, Vec->List, *RefMut = rhs,
        //    elided cfg.into().0, SocketAddr::V4, and merged impl+method KDoc.
        val coreAndDerefKt =
            renderSingleKotlinFile(
                """
                use core::cell::RefCell;
                use core::mem::MaybeUninit;
                use core::net::{SocketAddr, SocketAddrV4};
                use core::pin::UnsafePinned;
                use core::ffi::CStr;
                use alloc::ffi::CString;

                pub fn check_bytes(path: &[u8]) -> bool {
                    path.starts_with(b"//") && path.ends_with(b"/")
                }

                pub struct COpaque<T> {
                    inner: UnsafePinned<MaybeUninit<T>>,
                }

                impl<T> COpaque<T> {
                    pub fn uninit() -> Self {
                        Self { inner: UnsafePinned::new(MaybeUninit::uninit()) }
                    }
                    pub fn zeroed() -> Self {
                        Self { inner: UnsafePinned::new(MaybeUninit::zeroed()) }
                    }
                }

                pub fn with_cstr<F: FnOnce(&CStr) -> i32>(s: CString, f: F) -> i32 {
                    f(&s)
                }

                pub struct Buf {
                    inner: Vec<u8>,
                }

                impl Buf {
                    pub fn as_bytes(&self) -> &[u8] {
                        &self.inner
                    }
                }

                pub fn overwrite_cell(cell: &RefCell<i32>, next: i32) {
                    *cell.borrow_mut() = next;
                }

                pub struct Stdio(pub i32);

                pub struct Command;

                /// # Convenience
                impl Command {
                    /// Configure stdin.
                    pub fn stdin<T: Into<Stdio>>(&mut self, cfg: T) -> i32 {
                        cfg.into().0
                    }
                }

                pub fn wrap_v4(v: SocketAddrV4) -> SocketAddr {
                    SocketAddr::V4(v)
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "$stdNs.test",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = stdNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(coreAndDerefKt, "startsWith(\"//\".encodeToByteArray().map { it.toUByte() })")
        assertContains(coreAndDerefKt, "endsWith(\"/\".encodeToByteArray().map { it.toUByte() })")
        assertContains(coreAndDerefKt, "MaybeUninit.uninit(NativeHandleTypeLayout<T>())")
        assertContains(coreAndDerefKt, "MaybeUninit.zeroed(NativeHandleTypeLayout<T>())")
        assertContains(coreAndDerefKt, "f(s.deref())")
        assertContains(coreAndDerefKt, "this.inner.asSlice()")
        assertContains(coreAndDerefKt, "cell.borrowMut().value = next")
        assertContains(coreAndDerefKt, "cfg.value")
        assertFalse("cfg.first" in coreAndDerefKt, coreAndDerefKt)
        assertContains(coreAndDerefKt, "SocketAddr.V4(v)")
        assertFalse("SocketAddr.v4(" in coreAndDerefKt, coreAndDerefKt)
        assertFalse("*/\n    /**" in coreAndDerefKt, coreAndDerefKt)
        assertContains(coreAndDerefKt, "* # Convenience\n     *\n     * Configure stdin.")

        // 2. Explicit `use crate::fs::create_dir` inside `Dir::create_dir` must qualify with `std.fs`, NOT `std.sys.fs.common`.
        val shadowedFsFiles =
            listOf(
                "fs.rs" to "pub fn create_dir(p: i32) -> i32 { p }",
                "sys/fs/common.rs" to
                    """
                    use crate::fs::create_dir;
                    pub struct Dir;
                    impl Dir {
                        pub fn create_dir(&self, p: i32) -> i32 {
                            create_dir(p)
                        }
                    }
                    """.trimIndent(),
            )
        val shadowedFsMeta = buildCrateRawAbiMetadataFromSources(shadowedFsFiles, splitModuleRoots = true)
        val shadowedFsKt =
            renderSingleKotlinFile(
                shadowedFsFiles[1].second,
                FileHeaderContext(
                    packageName = "$stdNs.sys.fs.common",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = stdNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(shadowedFsMeta),
            ).text
        assertContains(shadowedFsKt, "$stdNs.fs.createDir(p)")
        assertFalse("$stdNs.sys.fs.common.createDir(" in shadowedFsKt, shadowedFsKt)

        // 3. Array of tuple (String, Result<LevelFilter, ParseLevelError>) sibling unification + `&s.parse()` -> `LevelFilter.fromStr(s)`.
        val parseLogKt =
            renderSingleKotlinFile(
                """
                #[derive(PartialEq)]
                pub enum LevelFilter { Off, Error }
                #[derive(PartialEq)]
                pub struct ParseLevelError(());
                impl core::str::FromStr for LevelFilter {
                    type Err = ParseLevelError;
                    fn from_str(s: &str) -> Result<LevelFilter, ParseLevelError> {
                        if s == "off" { Ok(LevelFilter::Off) } else { Err(ParseLevelError(())) }
                    }
                }
                pub fn verify_parse() {
                    let tests = [
                        ("off", Ok(LevelFilter::Off)),
                        ("bad", Err(ParseLevelError(()))),
                    ];
                    for &(s, ref expected) in &tests {
                        assert_eq!(expected, &s.parse());
                    }
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.log",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.log",
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(parseLogKt, "Result.Ok<LevelFilter, ParseLevelError>(LevelFilter.Off)")
        assertContains(parseLogKt, "Result.Err<LevelFilter, ParseLevelError>(ParseLevelError(Unit))")
        assertContains(parseLogKt, "LevelFilter.fromStr(s)")

        // 4. CfgModuleDispatcher: inline `mod is_terminal { cfg_select! { ... } }` + platform-polymorphic `is_terminal`,
        //    plus `#[derive(Default)]` and `impl From<T>` on dispatched `expect class`.
        val ioModSource =
            """
            mod is_terminal {
                cfg_select! {
                    any(target_family = "unix", target_os = "wasi") => {
                        mod isatty;
                        pub use isatty::*;
                    }
                    target_os = "windows" => {
                        mod windows;
                        pub use windows::*;
                    }
                    _ => {
                        mod unsupported;
                        pub use unsupported::*;
                    }
                }
            }
            pub use is_terminal::is_terminal;
            """.trimIndent()
        val ioSources =
            mapOf(
                "sys/io/mod.rs" to ioModSource,
                "sys/io/is_terminal/isatty.rs" to
                    """
                    use crate::os::fd::AsFd;
                    pub fn is_terminal(fd: &impl AsFd) -> bool { true }
                    """.trimIndent(),
                "sys/io/is_terminal/windows.rs" to
                    """
                    use crate::os::windows::io::AsHandle;
                    pub fn is_terminal(h: &impl AsHandle) -> bool { true }
                    """.trimIndent(),
                "sys/io/is_terminal/unsupported.rs" to
                    """
                    pub fn is_terminal<T>(_: &T) -> bool { false }
                    """.trimIndent(),
            )
        val ioDispatcher =
            requireNotNull(
                findCfgModuleDispatcher(
                    file = recognizeRust(ioModSource).file,
                    moduleRelativePath = "sys/io/mod.rs",
                    readModuleSource = ioSources::get,
                ),
            ) { "Expected inline mod is_terminal { cfg_select! } to produce a CfgModuleDispatcher" }
        val ioCommon =
            translateModuleRootIntoFocusedChunks(
                source = ioModSource,
                modulePascalName = "Io",
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.sys.io",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
                cfgModuleEmission = CfgModuleEmission.Common(ioDispatcher),
            ).joinToString("\n") { it.text }
        assertContains(ioCommon, "public expect fun isTerminal(arg0: Any): Boolean")
        val posixTarget = ioDispatcher.targets.first { it.name == "Posix" }
        val ioPosix =
            translateModuleRootIntoFocusedChunks(
                source = ioModSource,
                modulePascalName = "Io",
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.sys.io",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        cfgTargetProfile = posixTarget.profile,
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
                cfgModuleEmission = CfgModuleEmission.Actual(ioDispatcher),
            ).single().text
        assertContains(ioPosix, "public actual fun isTerminal(arg0: Any): Boolean = if (arg0 is")
        assertContains(ioPosix, "isterminal.isatty.isTerminal(arg0) else false")
        val webTarget = ioDispatcher.targets.first { it.name == "Web" }
        val ioWeb =
            translateModuleRootIntoFocusedChunks(
                source = ioModSource,
                modulePascalName = "Io",
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.sys.io",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        cfgTargetProfile = webTarget.profile,
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
                cfgModuleEmission = CfgModuleEmission.Actual(ioDispatcher),
            ).single().text
        assertContains(ioWeb, "public actual fun isTerminal(arg0: Any): Boolean = $stdNs.sys.io.isterminal.unsupported.isTerminal(arg0)")

        val stdioModSource =
            """
            cfg_select! {
                target_family = "unix" => {
                    mod unix;
                    use unix as imp;
                }
                target_os = "windows" => {
                    mod windows;
                    use windows as imp;
                }
                _ => {
                    mod unsupported;
                    use unsupported as imp;
                }
            }
            pub use imp::{FileTimes, Stdio};
            """.trimIndent()
        val backendBody =
            """
            #[derive(Default)]
            pub struct FileTimes;
            pub enum Stdio { Inherit }
            impl From<i32> for Stdio {
                fn from(_: i32) -> Stdio { Stdio::Inherit }
            }
            """.trimIndent()
        val stdioSources =
            mapOf(
                "sys/process/mod.rs" to stdioModSource,
                "sys/process/unix.rs" to backendBody,
                "sys/process/windows.rs" to backendBody,
                "sys/process/unsupported.rs" to backendBody,
            )
        val stdioDispatcher =
            requireNotNull(
                findCfgModuleDispatcher(
                    file = recognizeRust(stdioModSource).file,
                    moduleRelativePath = "sys/process/mod.rs",
                    readModuleSource = stdioSources::get,
                ),
            )
        val stdioCommon =
            translateModuleRootIntoFocusedChunks(
                source = stdioModSource,
                modulePascalName = "Process",
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.sys.process",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
                cfgModuleEmission = CfgModuleEmission.Common(stdioDispatcher),
            ).joinToString("\n") { it.text }
        assertContains(stdioCommon, "public fun default(): FileTimes")
        assertContains(stdioCommon, "public fun from(arg0: Int): Stdio")
    }

    @Test
    fun wave64StateShadowLogArgsTupleParamsUfcsIterableAndDispatcherLifetimes() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val stdNs = "io.github.kotlinmania.rustlang.std"

        // 1. Same-file `enum State` must NOT be replaced by cross-module `type State = u32` (`UInt.StartDir`),
        //    generic `fn() -> T` must NOT synthesize non-generic `FnCallback`,
        //    `std::sync::Mutex::lock().unwrap_or_else(...)` must NOT inject `.deref()`,
        //    `format_args!` + `.line(Some(30))` must coerce `Arguments.fromStr(...)` and `30u`,
        //    destructured tuple param `(handle, io)` must type `io.stdin?.let(...)`,
        //    and destructured tuple `(Vec::new(), Vec::new())` must infer `Vec.new<UByte>()`.
        val multiFiles =
            listOf(
                "sys/other.rs" to "pub type State = u32;",
                "sys/process.rs" to
                    """
                    pub struct ExitStatus;
                    pub struct ExitStatusError;
                    impl From<ExitStatusError> for ExitStatus {
                        fn from(_: ExitStatusError) -> Self { ExitStatus }
                    }
                    """.trimIndent(),
                "sample.rs" to
                    """
                    use crate::sys::process as imp;
                    use core::fmt::Arguments;
                    use std::sync::poison::mutex::Mutex;

                    #[derive(Copy, Clone, PartialEq, PartialOrd)]
                    enum State {
                        Prefix = 0,
                        StartDir = 1,
                        Body = 2,
                        Done = 3,
                    }

                    pub fn check_state(front: State) -> bool {
                        front <= State::StartDir || front == State::Body
                    }

                    pub fn print_to<T>(global_s: fn() -> T) -> T {
                        global_s()
                    }

                    pub struct StdinHolder {
                        inner: Mutex<i32>,
                    }

                    impl StdinHolder {
                        pub fn lock_val(&self) -> i32 {
                            *self.inner.lock().unwrap_or_else(|e| e.into_inner())
                        }
                    }

                    pub struct RecordBuilder;
                    impl RecordBuilder {
                        pub fn new() -> Self { RecordBuilder }
                        pub fn args(&mut self, _args: Arguments<'_>) -> &mut Self { self }
                        pub fn line(&mut self, _line: Option<u32>) -> &mut Self { self }
                    }

                    pub fn test_log_builder() {
                        let fmt_args = format_args!("hello");
                        let mut b = RecordBuilder::new();
                        b.args(fmt_args).line(Some(30));
                    }

                    pub struct Pipe;
                    pub struct StdioPipes {
                        pub stdin: Option<Pipe>,
                    }
                    pub struct Child {
                        pub handle: i32,
                        pub stdin: Option<i32>,
                    }
                    impl Child {
                        pub fn from_inner((handle, io): (i32, StdioPipes)) -> Child {
                            Child {
                                handle,
                                stdin: io.stdin.map(|_| 1),
                            }
                        }
                    }

                    pub fn read_to_end_buf(buf: &mut Vec<u8>) {}
                    pub fn capture_pair() -> (Vec<u8>, Vec<u8>) {
                        let (mut stdout, mut stderr) = (Vec::new(), Vec::new());
                        read_to_end_buf(&mut stdout);
                        read_to_end_buf(&mut stderr);
                        (stdout, stderr)
                    }

                    pub struct ExitStatus(imp::ExitStatus);
                    pub struct ExitStatusError(imp::ExitStatusError);
                    impl From<ExitStatusError> for ExitStatus {
                        fn from(error: ExitStatusError) -> Self {
                            Self(error.0.into())
                        }
                    }

                    pub trait ToSocketAddrs {
                        type Iter: Iterator<Item = i32>;
                        fn to_socket_addrs(&self) -> Result<Self::Iter, i32>;
                    }

                    pub fn send_first<A: ToSocketAddrs>(addr: A) -> Result<Option<i32>, i32> {
                        Ok(addr.to_socket_addrs()?.next())
                    }
                    """.trimIndent(),
            )
        val multiMeta = buildCrateRawAbiMetadataFromSources(multiFiles, splitModuleRoots = true)
        val sampleKt =
            renderSingleKotlinFile(
                multiFiles[2].second,
                FileHeaderContext(
                    packageName = "$stdNs.sample",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = stdNs,
                    crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ).withCrateMetadata(multiMeta),
            ).text
        assertContains(sampleKt, "State.StartDir")
        assertContains(sampleKt, "State.Body")
        assertFalse("UInt.StartDir" in sampleKt, sampleKt)
        assertFalse("fun interface FnCallback" in sampleKt, sampleKt)
        assertFalse(".lock().deref()" in sampleKt, sampleKt)
        assertContains(sampleKt, ".args(Arguments.fromStr(fmtArgs))")
        assertContains(sampleKt, ".line(30u)")
        assertContains(sampleKt, "io.stdin?.let(")
        assertFalse("io.stdin.map(" in sampleKt, sampleKt)
        assertContains(sampleKt, "Pair(Vec.new<UByte>(PrimitiveLayouts.U8), Vec.new<UByte>(PrimitiveLayouts.U8))")
        assertContains(sampleKt, "$stdNs.sys.process.ExitStatus.from(error.value)")
        assertContains(sampleKt, ".firstOrNull()")

        // 2. CfgModuleDispatcher: lifetime-normalized `impl<'a> Iterator for SplitPaths<'a>` vs `impl Iterator for SplitPaths<'_>`
        //    plus `impl Error for JoinPathsError` and `impl fmt::Display for JoinPathsError`.
        val pathsModSource =
            """
            cfg_select! {
                target_family = "unix" => {
                    mod unix;
                    use unix as imp;
                }
                target_os = "windows" => {
                    mod windows;
                    use windows as imp;
                }
                _ => {
                    mod unsupported;
                    use unsupported as imp;
                }
            }
            pub use imp::{JoinPathsError, SplitPaths};
            """.trimIndent()
        val pathsUnix =
            """
            use core::fmt;
            pub struct SplitPaths<'a> { _p: &'a str }
            impl<'a> Iterator for SplitPaths<'a> {
                type Item = &'a str;
                fn next(&mut self) -> Option<&'a str> { None }
                fn size_hint(&self) -> (usize, Option<usize>) { (0, Some(0)) }
            }
            pub struct JoinPathsError;
            impl fmt::Display for JoinPathsError {
                fn fmt(&self, _f: &mut fmt::Formatter<'_>) -> fmt::Result { Ok(()) }
            }
            impl crate::error::Error for JoinPathsError {}
            """.trimIndent()
        val pathsUnsupported =
            """
            use core::fmt;
            pub struct SplitPaths<'a> { _p: &'a str }
            impl Iterator for SplitPaths<'_> {
                type Item = &str;
                fn next(&mut self) -> Option<&str> { None }
                fn size_hint(&self) -> (usize, Option<usize>) { (0, Some(0)) }
            }
            pub struct JoinPathsError;
            impl fmt::Display for JoinPathsError {
                fn fmt(&self, _f: &mut fmt::Formatter<'_>) -> fmt::Result { Ok(()) }
            }
            impl crate::error::Error for JoinPathsError {}
            """.trimIndent()
        val pathsSources =
            mapOf(
                "sys/paths/mod.rs" to pathsModSource,
                "sys/paths/unix.rs" to pathsUnix,
                "sys/paths/windows.rs" to pathsUnix,
                "sys/paths/unsupported.rs" to pathsUnsupported,
            )
        val pathsDispatcher =
            requireNotNull(
                findCfgModuleDispatcher(
                    file = recognizeRust(pathsModSource).file,
                    moduleRelativePath = "sys/paths/mod.rs",
                    readModuleSource = pathsSources::get,
                ),
            )
        val pathsCommon =
            translateModuleRootIntoFocusedChunks(
                source = pathsModSource,
                modulePascalName = "Paths",
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.sys.paths",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
                cfgModuleEmission = CfgModuleEmission.Common(pathsDispatcher),
            ).joinToString("\n") { it.text }
        assertContains(pathsCommon, "public expect class JoinPathsError : Error")
        assertContains(pathsCommon, "public fun fmt(")
        assertContains(pathsCommon, "public expect class SplitPaths : Iterable<String> {")
        assertContains(pathsCommon, "public fun next(): String?")
        assertContains(pathsCommon, "public fun sizeHint(): Pair<Usize, Usize?>")
    }

    @Test
    fun `wave65 wraps long listOf tables and multiline run blocks and sealed Display PartialEq and Stdio followups`() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val stdNs = "io.github.kotlinmania.rustlang.std"

        // 1. Long static listOf table wrapping + multiline scalar-char chars() and from_le_bytes() (no semicolons)
        val tableSource =
            """
            pub const BIG_TABLE: &[([u8; 3], [u8; 3])] = &[
                ([0x05, 0x06, 0x00], [0x05, 0x06, 0x00]),
                ([0x90, 0x08, 0x00], [0x91, 0x08, 0x00]),
                ([0xE2, 0x08, 0x00], [0xE2, 0x08, 0x00]),
                ([0xBE, 0x09, 0x00], [0xBE, 0x09, 0x00]),
            ];

            pub fn count_chars(s: &str) -> usize {
                s.chars().rev().count()
            }

            pub fn decode_u32(b: [u8; 4]) -> u32 {
                u32::from_le_bytes(b)
            }
            """.trimIndent()
        val tableKt =
            renderSingleKotlinFile(
                source = tableSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.unicodewidth.tables",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.unicodewidth",
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        isBatchCrateOutput = true,
                        scalarChar = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(tableKt, "listOf(\n        Pair(")
        assertFalse(tableKt.contains(";"), "Expected no single-line semicolons in emitted scalar-char / from_le_bytes blocks:\n$tableKt")

        // 2. Multiline primary constructor with >= 2 supertypes + Display toString() + cross-type PartialEq on sealed class
        val logSource =
            """
            use core::fmt;

            pub trait TraitA {}
            pub trait TraitB {}

            #[derive(Debug, Clone)]
            pub struct Style {
                pub a: i32,
                pub b: i32,
                pub c: i32,
            }
            impl TraitA for Style {}
            impl TraitB for Style {}
            impl fmt::Display for Style {
                fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                    f.write_str("style")
                }
            }

            #[derive(Clone, Copy, PartialEq, Eq, Debug)]
            #[repr(usize)]
            pub enum Level {
                Error = 1,
                Info,
            }
            #[derive(Clone, Copy, PartialEq, Eq, Debug)]
            pub enum LevelFilter {
                Off,
                Error,
                Info,
            }
            impl Level {
                pub fn as_str(&self) -> &'static str {
                    match self {
                        Level::Error => "ERROR",
                        Level::Info => "INFO",
                    }
                }
            }
            impl fmt::Display for Level {
                fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                    f.write_str(self.as_str())
                }
            }
            impl PartialEq<LevelFilter> for Level {
                fn eq(&self, other: &LevelFilter) -> bool {
                    *self as usize == *other as usize
                }
            }
            """.trimIndent()
        val logKt =
            renderSingleKotlinFile(
                source = logSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.log",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.log",
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(logKt, ") : TraitA,\n    TraitB {")
        assertContains(logKt, "override fun toString(): String = StringBuilder().also { this.fmt(it) }.toString()")
        assertContains(logKt, "final override fun toString(): String = StringBuilder().also { this.fmt(it) }.toString()")
        assertContains(logKt, "final override fun equals(other: Any?): Boolean =")
        assertContains(logKt, "is LevelFilter -> this.eq(other)")

        // 3. Stdio followups: unbound-generic fn() -> T skips FnCallback, SpecReadByte override, BufReader::spec_read_byte(&mut *self.inner)
        val stdioSource =
            """
            use alloc::io::buffered::bufreader::BufReader;
            use alloc::io::util::SpecReadByte;
            use crate::sync::poison::mutex::MutexGuard;

            pub fn with_unbound_ret(f: fn() -> T) -> T {
                f()
            }

            pub struct StdinRaw;

            pub struct Stdin {
                inner: &'static crate::sync::poison::mutex::Mutex<BufReader<StdinRaw>>,
            }

            impl Stdin {
                pub fn lock(&self) -> StdinLock<'static> {
                    StdinLock { inner: self.inner.lock().unwrap_or_else(|e| e.into_inner()) }
                }
            }

            pub struct StdinLock<'a> {
                inner: MutexGuard<'a, BufReader<StdinRaw>>,
            }

            impl SpecReadByte for StdinLock<'_> {
                fn spec_read_byte(&mut self) -> Option<Result<u8, i32>> {
                    BufReader::spec_read_byte(&mut *self.inner)
                }
            }
            """.trimIndent()
        val stdioKt =
            renderSingleKotlinFile(
                source = stdioSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.io.stdio",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        externalCompanionExtensionPackages = mapOf("BufReader.specReadByte" to listOf("$allocNs.io.buffered.bufreader")),
                        externalCrateFnReturnTypes = mapOf("SpecReadByte.specReadByte" to "Result<UByte, Error>?"),
                        crateDerefTargetSpecs = mapOf("MutexGuard" to CrateDerefTargetSpec(listOf("T"), "T")),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertFalse(stdioKt.contains(".lock().deref()"), "Expected no spurious .deref() on Stdin.lock():\n$stdioKt")
        assertFalse(stdioKt.contains("fun interface FnCallback"), "Expected no FnCallback for unbound generic return:\n$stdioKt")
        assertContains(stdioKt, "public override fun specReadByte()")
        assertContains(stdioKt, "this.inner.deref().specReadByte()")
        assertFalse(stdioKt.contains("BufReader.specReadByte("), "Expected receiver extension call instead of BufReader.specReadByte:\n$stdioKt")

        // 4. CfgModuleDispatcher: type SplitPaths<'a> = iter::Map<..., impl FnMut(...) -> PathBuf> intersects with Windows struct SplitPaths
        val pathsModSource =
            """
            cfg_select! {
                target_family = "unix" => {
                    mod unix;
                    use unix as imp;
                }
                target_os = "windows" => {
                    mod windows;
                    use windows as imp;
                }
                _ => {
                    mod unsupported;
                    use unsupported as imp;
                }
            }
            pub use imp::{SplitPaths, SplitPathsRef};
            """.trimIndent()
        val pathsUnix =
            """
            use crate::path::{Path, PathBuf};
            use crate::{iter, slice};
            pub type SplitPaths<'a> = iter::Map<
                slice::Split<'a, u8, impl FnMut(&u8) -> bool + 'static>,
                impl FnMut(&[u8]) -> PathBuf + 'static,
            >;
            pub type SplitPathsRef<'a> = iter::Map<
                slice::Split<'a, u8, impl FnMut(&u8) -> bool + 'static>,
                impl FnMut(&[u8]) -> &'_ Path + 'static,
            >;
            """.trimIndent()
        val pathsWindows =
            """
            use crate::path::{self, PathBuf};
            pub struct SplitPaths<'a> { _p: &'a str }
            impl<'a> Iterator for SplitPaths<'a> {
                type Item = PathBuf;
                fn next(&mut self) -> Option<PathBuf> { None }
            }
            pub struct SplitPathsRef<'a> { _p: &'a str }
            impl<'a> Iterator for SplitPathsRef<'a> {
                type Item = &'a path::Path;
                fn next(&mut self) -> Option<&'a path::Path> { None }
            }
            """.trimIndent()
        val pathsSources =
            mapOf(
                "sys/paths/mod.rs" to pathsModSource,
                "sys/paths/unix.rs" to pathsUnix,
                "sys/paths/windows.rs" to pathsWindows,
                "sys/paths/unsupported.rs" to pathsWindows,
            )
        val pathsDispatcher =
            requireNotNull(
                findCfgModuleDispatcher(
                    file = recognizeRust(pathsModSource).file,
                    moduleRelativePath = "sys/paths/mod.rs",
                    readModuleSource = pathsSources::get,
                ),
            )
        val pathsCommon =
            translateModuleRootIntoFocusedChunks(
                source = pathsModSource,
                modulePascalName = "Paths",
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.sys.paths",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
                cfgModuleEmission = CfgModuleEmission.Common(pathsDispatcher),
            ).joinToString("\n") { it.text }
        assertContains(pathsCommon, "public expect class SplitPaths {")
        assertContains(pathsCommon, "public fun next(): PathBuf?")
        assertContains(pathsCommon, "public expect class SplitPathsRef {")
        assertContains(pathsCommon, "public fun next(): Path?")
    }

    @Test
    fun `wave66 formats tables ktlint patterns and skips unused fmt import and fixes CommandEnv default and SocketAddr`() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val stdNs = "io.github.kotlinmania.rustlang.std"

        // 1. unicode-width Tables.kt 3 ktlint patterns: multiline when-arm block, multiline if-when cond, multiline chained calls
        val tablesSource =
            """
            pub fn classify(c: char, flag: bool, leaf: &[(u8, u8)]) -> bool {
                if flag {
                    if matches!(c, 'a' | 'b') {
                        return true;
                    }
                }
                let idx = match c {
                    'x' => 1,
                    'y'..='z' => 2,
                    _ => return false,
                };
                let _ = idx;
                leaf.binary_search_by(|&(lo, hi)| {
                    if lo < hi {
                        core::cmp::Ordering::Less
                    } else {
                        core::cmp::Ordering::Equal
                    }
                }).is_ok()
            }

            pub fn str_sum(s: &str) -> usize {
                s.chars().rfold((0usize, 0usize), |(acc, n), _| {
                    (acc + 1, n + 1)
                }).0
            }
            """.trimIndent()
        val tablesKt =
            renderSingleKotlinFile(
                source = tablesSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.unicodewidth.tables",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.unicodewidth",
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        isBatchCrateOutput = true,
                        scalarChar = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertFalse(tablesKt.contains("-> { "), "Expected no single-line when-arm brace blocks:\n$tablesKt")
        assertContains(tablesKt, "if (\n")
        assertContains(tablesKt, "leaf\n        .binarySearchBy(")
        assertContains(tablesKt, "\n        .isOk()")
        assertContains(tablesKt, "}.asReversed()\n        .fold(")
        assertContains(tablesKt, "\n        .first")

        // 2. anstyle Reset.kt: Display -> toString() calls this.fmt(it) without unused core.fmt.fmt import
        val resetSource =
            """
            use core::fmt;
            pub struct Reset;
            impl fmt::Display for Reset {
                fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                    f.write_str("reset")
                }
            }
            """.trimIndent()
        val resetKt =
            renderSingleKotlinFile(
                source = resetSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "ai.solace.tui.anstyle",
                        projectGroup = "ai.solace.tui",
                        projectNamespace = "ai.solace.tui.anstyle",
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(resetKt, "override fun toString(): String = StringBuilder().also { this.fmt(it) }.toString()")
        assertFalse(resetKt.contains("import $coreNs.fmt.fmt"), "Expected no unused core.fmt.fmt import:\n$resetKt")

        // 3. CommandEnv.default(): Boolean -> false (even when crateTypeAliasDefaults poisons Boolean), BTreeMap -> BTreeMap.new()
        val envSource =
            """
            use alloc::collections::BTreeMap;

            #[derive(Default)]
            pub struct CommandEnv {
                clear: bool,
                pub saw_path: bool,
                vars: BTreeMap<String, Option<String>>,
            }
            """.trimIndent()
        val envKt =
            renderSingleKotlinFile(
                source = envSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.sys.process.env",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        crateTypeAliasDefaults = mapOf("Boolean" to "0u"),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(envKt, "public fun default(): CommandEnv = CommandEnv(false, false, BTreeMap.new<RustAllocString, RustAllocString?>())")

        // 4. SocketAddr: Pair disambiguated toSocketAddrs calls, (&*self.0, self.1) & (**self) -> .asStr(), Vec.into_iter() -> ArrayDeque
        val socketSource =
            """
            use alloc::vec;
            use core::option;

            pub struct Ipv4Addr;
            pub struct Ipv6Addr;
            pub enum IpAddr { V4(Ipv4Addr), V6(Ipv6Addr) }
            pub struct SocketAddr;

            pub trait ToSocketAddrs {
                type Iter;
                fn to_socket_addrs(&self) -> Result<Self::Iter, i32>;
            }

            impl ToSocketAddrs for (IpAddr, u16) {
                type Iter = option::IntoIter<SocketAddr>;
                fn to_socket_addrs(&self) -> Result<option::IntoIter<SocketAddr>, i32> {
                    let (ip, port) = *self;
                    match ip {
                        IpAddr::V4(ref a) => (*a, port).to_socket_addrs(),
                        IpAddr::V6(ref a) => (*a, port).to_socket_addrs(),
                    }
                }
            }

            impl ToSocketAddrs for (Ipv4Addr, u16) {
                type Iter = option::IntoIter<SocketAddr>;
                fn to_socket_addrs(&self) -> Result<option::IntoIter<SocketAddr>, i32> {
                    Ok(Some(SocketAddr).into_iter())
                }
            }

            impl ToSocketAddrs for (Ipv6Addr, u16) {
                type Iter = option::IntoIter<SocketAddr>;
                fn to_socket_addrs(&self) -> Result<option::IntoIter<SocketAddr>, i32> {
                    Ok(Some(SocketAddr).into_iter())
                }
            }

            impl ToSocketAddrs for (&str, u16) {
                type Iter = vec::IntoIter<SocketAddr>;
                fn to_socket_addrs(&self) -> Result<vec::IntoIter<SocketAddr>, i32> {
                    Ok(vec![SocketAddr].into_iter())
                }
            }

            impl ToSocketAddrs for (String, u16) {
                type Iter = vec::IntoIter<SocketAddr>;
                fn to_socket_addrs(&self) -> Result<vec::IntoIter<SocketAddr>, i32> {
                    (&*self.0, self.1).to_socket_addrs()
                }
            }

            impl ToSocketAddrs for str {
                type Iter = vec::IntoIter<SocketAddr>;
                fn to_socket_addrs(&self) -> Result<vec::IntoIter<SocketAddr>, i32> {
                    Ok(vec![SocketAddr].into_iter())
                }
            }

            impl ToSocketAddrs for String {
                type Iter = vec::IntoIter<SocketAddr>;
                fn to_socket_addrs(&self) -> Result<vec::IntoIter<SocketAddr>, i32> {
                    (**self).to_socket_addrs()
                }
            }
            """.trimIndent()
        val socketKt =
            renderSingleKotlinFile(
                source = socketSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.net.socketaddr",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(socketKt, "Pair(a, port).toSocketAddrsFromIpv4AddrUShort()")
        assertContains(socketKt, "Pair(a1, port).toSocketAddrsFromIpv6AddrUShort()")
        assertContains(socketKt, "Pair(this.first.asStr(), this.second).toSocketAddrsFromStringUShort()")
        assertContains(socketKt, "this.asStr().toSocketAddrs()")
        assertContains(socketKt, "ArrayDeque((Vec.from(listOf(SocketAddr()), SocketAddr.TYPE_LAYOUT)).asSlice())")

        // 5. Scoped externalCrateFnReturnTypes key triggers override on attached supertrait method
        val overrideSource =
            """
            use alloc::io::util::SpecReadByte;
            pub struct Lock;
            impl SpecReadByte for Lock {
                fn spec_read_byte(&mut self) -> Option<Result<u8, i32>> { None }
            }
            """.trimIndent()
        val overrideKt =
            renderSingleKotlinFile(
                source = overrideSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.io.stdio",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        externalCrateFnReturnTypes = mapOf("alloc.io.util.SpecReadByte.specReadByte" to "Result<UByte, Error>?"),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(overrideKt, "public override fun specReadByte()")
    }

    @Test
    fun wave67LintAndStdBatchFixes() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val stdNs = "io.github.kotlinmania.rustlang.std"

        // 1. rfold after multiline run { ... } keeps .asReversed() on the closing brace line
        //    and multiline if ((when ... && when ...)) strips redundant outer parens.
        val tablesSource =
            """
            pub fn probe(s: &str, a: u8, b: u8) -> usize {
                if (match a { 1 | 2 => true, _ => false } && match b { 3 | 4 => true, _ => false }) {
                    return 2;
                }
                s.chars().rfold((0usize, 0u8), |(sum, _), _| (sum + 1, 0)).0
            }
            """.trimIndent()
        val tablesKt =
            renderSingleKotlinFile(
                source = tablesSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.unicodewidth.tables",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.unicodewidth",
                        crateNamespaces = mapOf("core" to coreNs),
                        scalarChar = true,
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(tablesKt, "}.asReversed()\n        .fold(")
        assertFalse(tablesKt.contains("}\n        .asReversed()"))
        assertFalse(tablesKt.contains("if (\n        (when"))

        // 2. Unused uppercase import, Err(CONST) binding suppression, local-member clone suppression,
        //    unwrap_or(*self) -> ?: this, multiline fmt/compareTo/cmp/variants/chains.
        val logLikeSource =
            """
            use core::sync::atomic::Ordering;
            use core::fmt;

            const INITIALIZING: usize = 1;

            #[derive(Clone)]
            pub struct Record {
                pub x: i32,
            }

            pub struct RecordBuilder {
                record: Record,
            }

            impl RecordBuilder {
                pub fn a(&mut self) -> &mut Self { self }
                pub fn b(&mut self) -> &mut Self { self }
                pub fn c(&mut self) -> &mut Self { self }
                pub fn d(&mut self) -> &mut Self { self }
                pub fn build(&self) -> Record {
                    self.record.clone()
                }
            }

            #[repr(usize)]
            #[derive(Copy, Clone, PartialEq, Eq)]
            pub enum Level {
                /// Error level
                Error = 1,
                /// Warn level
                Warn = 2,
            }

            pub enum MaybeStr {
                Static(&'static str),
                Borrowed(&'static str),
            }

            impl fmt::Display for Level {
                fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                    f.write_str("lvl")
                }
            }

            impl PartialOrd for Level {
                fn partial_cmp(&self, other: &Level) -> Option<core::cmp::Ordering> {
                    Some((*self as usize).cmp(&(*other as usize)))
                }
            }

            impl Level {
                pub fn from_usize(u: usize) -> Option<Level> {
                    if u == 1 { Some(Level::Error) } else { None }
                }
                pub fn inc(&self) -> Level {
                    Level::from_usize(2).unwrap_or(*self)
                }
            }

            pub fn set_inner(res: Result<usize, usize>, mut b: RecordBuilder) -> i32 {
                b.a().b().c().d();
                match res {
                    Err(INITIALIZING) => {
                        let _ = INITIALIZING;
                        1
                    }
                    _ => 0,
                }
            }
            """.trimIndent()
        val logLikeKt =
            renderSingleKotlinFile(
                source = logLikeSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.log",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.log",
                        crateNamespaces = mapOf("core" to coreNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertFalse(logLikeKt.contains("import $coreNs.sync.atomic.Ordering"))
        assertFalse(logLikeKt.contains("import $coreNs.clone.clone"))
        assertFalse(logLikeKt.contains("val Initializing"))
        assertContains(logLikeKt, "Level.fromUsize(2u.toUsize()) ?: this")
        assertContains(logLikeKt, "run {\n            f.append(\"lvl\")\n            Result.Ok<Unit,")
        assertContains(logLikeKt, "public open operator fun compareTo(other: Level): Int =\n        when (this.partialCmp(other)) {")
        assertContains(logLikeKt, "public data class Static(\n        public var value: String,\n    ) : MaybeStr()")
        assertContains(logLikeKt, "Level(1u.toUsize())\n\n    /**")
        assertFalse(logLikeKt.contains("import $coreNs.cmp.Ordering.Less"))
        assertContains(logLikeKt, "b\n        .a()\n        .b()\n        .c()\n        .d()")

        // 3. BTreeMap.new<K, V>(), 4.min(idx) -> minOf(4, idx), external SpecReadByte override,
        //    external IpAddr.V4 field typing, Cloned wrapper, and fromIteratorFromIterVecT.
        val stdSource =
            """
            use alloc::collections::BTreeMap;
            use core::net::{IpAddr, Ipv4Addr, SocketAddr};

            #[derive(Default)]
            pub struct EnvHolder {
                pub vars: BTreeMap<String, Option<String>>,
            }

            pub fn clamp_four(idx: usize) -> usize {
                4.min(idx)
            }

            pub fn unwrap_v4(ip: IpAddr, port: u16) -> (Ipv4Addr, u16) {
                match ip {
                    IpAddr::V4(ref a) => (*a, port),
                    _ => unreachable!(),
                }
            }

            pub fn cloned_addrs(xs: &[SocketAddr]) -> Result<core::iter::Cloned<core::slice::Iter<'_, SocketAddr>>, i32> {
                Ok(xs.iter().cloned())
            }

            pub fn from_iter_vec(xs: Vec<SocketAddr>) -> Vec<SocketAddr> {
                Vec::from_iter(xs)
            }
            """.trimIndent()
        val stdKt =
            renderSingleKotlinFile(
                source = stdSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.net.socketaddr",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        externalCrateSymbolPackages =
                            mapOf(
                                "alloc" to mapOf("fromIteratorFromIterVecT" to listOf("$allocNs.vec")),
                            ),
                        externalCrateFnParamSimpleTypes =
                            mapOf(
                                "IpAddr.V4" to listOf("Ipv4Addr"),
                            ),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(stdKt, "BTreeMap.new<RustAllocString, RustAllocString?>()")
        assertContains(stdKt, "minOf(4u.toUsize(), idx)")
        assertContains(stdKt, "Cloned(ArrayDeque(xs))")
        assertContains(stdKt, "fromIteratorFromIterVecT(xs)")

        // 4. External Kotlin ABI scanner captures 1-arg Result<T>? interface methods (SpecReadByte.specReadByte)
        //    and nominal simple enum variant payload types (IpAddr.V4 -> Ipv4Addr).
        val scannedRetTypes = linkedMapOf<String, String>()
        val scannedParamTypes = linkedMapOf<String, List<String>>()
        ExternalKotlinSymbolWalker(
            sourceText =
                """
                package $allocNs.io.util
                public interface SpecReadByte {
                    public fun specReadByte(): Result<UByte>?
                }
                """.trimIndent(),
            expectedCrateNs = allocNs,
            pkgMapBySym = linkedMapOf(),
            twoFieldResultFns = linkedSetOf(),
            nullableReturnFns = linkedSetOf(),
            fnConstParams = linkedMapOf(),
            tupleStructArity = linkedMapOf(),
            enumVariantTypeArity = linkedMapOf(),
            unitEnumVariants = linkedSetOf(),
            companionExtensionPackages = linkedMapOf(),
            fnReturnTypes = scannedRetTypes,
            fnParamSimpleTypes = scannedParamTypes,
            traitConstTypes = linkedMapOf(),
        ).scan()
        ExternalKotlinSymbolWalker(
            sourceText =
                """
                package $coreNs.net.ipaddr
                public sealed class IpAddr {
                    public data class V4(public var value: Ipv4Addr) : IpAddr()
                }
                """.trimIndent(),
            expectedCrateNs = coreNs,
            pkgMapBySym = linkedMapOf(),
            twoFieldResultFns = linkedSetOf(),
            nullableReturnFns = linkedSetOf(),
            fnConstParams = linkedMapOf(),
            tupleStructArity = linkedMapOf(),
            enumVariantTypeArity = linkedMapOf(),
            unitEnumVariants = linkedSetOf(),
            companionExtensionPackages = linkedMapOf(),
            fnReturnTypes = scannedRetTypes,
            fnParamSimpleTypes = scannedParamTypes,
            traitConstTypes = linkedMapOf(),
        ).scan()
        assertContains(scannedRetTypes.keys, "SpecReadByte.specReadByte")
        assertTrue(scannedParamTypes["IpAddr.V4"] == listOf("Ipv4Addr"))
    }

    @Test
    fun wave68ThreeCratesZeroLintAndStdNetStdioFixes() {
        val coreNs = "io.github.kotlinmania.rustlang.core"
        val allocNs = "io.github.kotlinmania.rustlang.alloc"
        val stdNs = "io.github.kotlinmania.rustlang.std"

        // 1. unicode-width Tables.kt:624-627: aligned RHS `when` after `&&` inside multiline `if (\n...\n)`
        val ifAndSource =
            """
            pub fn check(a: u8, b: u8) -> usize {
                if (match a { 1 | 2 => true, _ => false } && match b { 3 | 4 => true, _ => false }) {
                    return 2;
                }
                0
            }
            """.trimIndent()
        val ifAndKt =
            renderSingleKotlinFile(
                source = ifAndSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.unicodewidth.tables",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.unicodewidth",
                        crateNamespaces = mapOf("core" to coreNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(ifAndKt, "        } &&\n        when (b) {")
        assertFalse(ifAndKt.contains("        } &&\n            when (b) {"))

        // 2. log-kotlin: kmDiscriminant arms at indent 12 + blank line before commented local fun;
        //    anstyle-kotlin: 4-space continuation supertypes, multiline AbstractIterator, multiline statement tryResult.
        val lintSource =
            """
            pub trait T1 {}
            pub trait T2 {}
            pub struct S { pub a: i32, pub b: i32, pub c: i32 }
            impl T1 for S {}
            impl T2 for S {}

            pub struct MyIter { pub x: i32 }
            impl core::iter::Iterator for MyIter {
                type Item = i32;
                fn next(&mut self) -> Option<i32> { None }
            }

            pub enum LevelFilter { Off, Error, Info }

            pub fn do_try(x: Result<i32, i32>) -> Result<(), i32> {
                x?;
                Ok(())
            }

            pub fn local_items() {
                fn first_fn() {}
                // Comment before second local fn
                fn second_fn() {}
                first_fn();
                second_fn();
            }
            """.trimIndent()
        val lintKt =
            renderSingleKotlinFile(
                source = lintSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.sample",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.sample",
                        crateNamespaces = mapOf("core" to coreNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(lintKt, ") : T1,\n    T2 {")
        assertContains(lintKt, "override fun iterator(): Iterator<Int> =\n        object : AbstractIterator<Int>() {")
        assertContains(lintKt, "        when (this) {\n            Off -> 0")
        assertContains(lintKt, "fun firstFn() {}\n\n    // Comment before second local fn")
        assertContains(lintKt, "    when (val tryResult = x) {\n        is Result.Ok<*, *> -> tryResult.okValue()\n        is Result.Err<*, *> -> return Result.Err<Unit, Int>(tryResult.errValue())\n    }")

        // 3. Stdio.kt thread_local! { static OUTPUT_CAPTURE = const { Cell::new(None) } } +
        //    SocketAddr.kt fromIteratorFromIterVecT(...).intoIter() -> ArrayDeque(...asSlice()) +
        //    Unix.kt path.strip_prefix(".").unwrap_or(path) keeps Result.unwrapOr(path).
        val stdioAndNetSource =
            """
            use core::cell::Cell;
            use core::net::SocketAddr;

            thread_local! {
                static OUTPUT_CAPTURE: Cell<Option<i32>> = const {
                    Cell::new(None)
                }
            }

            pub fn set_capture(v: Option<i32>) -> Result<Option<i32>, i32> {
                OUTPUT_CAPTURE.try_with(|slot| slot.replace(v))
            }

            pub fn lookup_addrs(addrs: Vec<SocketAddr>) -> Result<alloc::vec::IntoIter<SocketAddr>, i32> {
                Ok(Vec::from_iter(addrs).into_iter())
            }

            pub struct MyPath;
            impl MyPath {
                pub fn strip_prefix(&self, _p: &str) -> Result<MyPath, i32> { Ok(MyPath) }
            }
            pub fn trim_path(p: MyPath) -> MyPath {
                p.strip_prefix(".").unwrap_or(p)
            }
            """.trimIndent()
        val stdioAndNetKt =
            renderSingleKotlinFile(
                source = stdioAndNetSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.io.stdio",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        externalCrateSymbolPackages =
                            mapOf(
                                "alloc" to mapOf("fromIteratorFromIterVecT" to listOf("$allocNs.vec")),
                            ),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(stdioAndNetKt, "public val OUTPUT_CAPTURE: Cell<Int?>")
        assertContains(stdioAndNetKt, "Result.Ok<Int?, Int>(OUTPUT_CAPTURE.let(")
        assertContains(stdioAndNetKt, "ArrayDeque(fromIteratorFromIterVecT(addrs).asSlice())")
        assertContains(stdioAndNetKt, "p.stripPrefix(\".\").unwrapOr(p)")
        assertFalse(stdioAndNetKt.contains("p.stripPrefix(\".\") ?: p"))
    }

    @Test
    fun wave69AnstyleValueSemanticsAndStdProcessFsExitAndStdio() {
        val coreNs = CoreIntrinsicLowering.DEFAULT_CORE_NAMESPACE
        val allocNs = CoreIntrinsicLowering.DEFAULT_ALLOC_NAMESPACE
        val stdNs = CoreIntrinsicLowering.DEFAULT_STD_NAMESPACE

        // 1. anstyle-kotlin: 0-field unit struct equals/hashCode, computed getter for struct consts,
        //    and by-value `mut self` cloning `this` before mutating fields.
        val anstyleSource =
            """
            #[derive(Copy, Clone, Default, Debug, PartialEq, Eq, Hash)]
            pub struct Reset;

            #[derive(Copy, Clone, Default, PartialEq, Eq, Hash)]
            pub struct Effects(u16);

            impl Effects {
                pub const PLAIN: Self = Effects(0);
                pub const BOLD: Self = Effects(1);

                pub const fn new() -> Self {
                    Self::PLAIN
                }

                pub const fn insert(mut self, other: Effects) -> Self {
                    self.0 |= other.0;
                    self
                }
            }
            """.trimIndent()
        val anstyleKt =
            renderSingleKotlinFile(
                source = anstyleSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "ai.solace.tui.anstyle",
                        projectGroup = "ai.solace.tui",
                        projectNamespace = "ai.solace.tui.anstyle",
                        crateNamespaces = mapOf("core" to coreNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(anstyleKt, "override fun equals(other: Any?): Boolean = other is Reset")
        assertContains(anstyleKt, "override fun hashCode(): Int = 0")
        assertContains(anstyleKt, "public val PLAIN: Effects\n            get() = Effects(0u.toUShort())")
        assertContains(anstyleKt, "val selfMut = this.clone()")
        assertContains(anstyleKt, "selfMut.value = selfMut.value or other.value")
        assertContains(anstyleKt, "return selfMut")

        // 2. thread_local! expands even when a crate-local `macro_rules! thread_local` exists (std::io::stdio),
        //    AND cfg_select! in commonMain with only OS/family arms + `_` selects portable `_` arm (std::sys::exit).
        val stdioExitSource =
            """
            macro_rules! thread_local {
                (${'$'}(${'$'}t:tt)*) => {};
            }

            use core::cell::Cell;

            thread_local! {
                /// Captured output stream.
                static OUTPUT_CAPTURE: Cell<Option<i32>> = const {
                    Cell::new(None)
                }
            }

            cfg_select! {
                target_os = "linux" => {
                    pub fn unique_thread_exit() {
                        let _ = 1;
                    }
                }
                _ => {
                    pub fn unique_thread_exit() {}
                }
            }
            """.trimIndent()
        val stdioExitKt =
            renderSingleKotlinFile(
                source = stdioExitSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.sys.exit",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(stdioExitKt, "public val OUTPUT_CAPTURE: Cell<Int?>")
        assertContains(stdioExitKt, "public fun uniqueThreadExit() {}")
        assertFalse(stdioExitKt.contains("val _ = 1"))

        // 3. Crate-level: scoped Mutex.lock() resolution, ReadDir nominal Iterator element inference,
        //    AsRef<Path> param deref coercion, and String -> Path.new(...) coercion.
        val stdSources =
            listOf(
                "sync/poison/mutex.rs" to
                    """
                    pub struct PoisonError<T>(pub T);
                    pub type LockResult<T> = Result<T, PoisonError<T>>;
                    pub struct MutexGuard<T>(pub T);
                    impl<T> core::ops::Deref for MutexGuard<T> {
                        type Target = T;
                        fn deref(&self) -> &T { &self.0 }
                    }
                    pub struct Mutex<T>(pub T);
                    impl<T> Mutex<T> {
                        pub fn lock(&self) -> LockResult<MutexGuard<T>> { Ok(MutexGuard(self.0)) }
                    }
                    """.trimIndent(),
                "sync/nonpoison/mutex.rs" to
                    """
                    pub struct MutexGuard<T>(pub T);
                    pub struct Mutex<T>(pub T);
                    impl<T> Mutex<T> {
                        pub fn lock(&self) -> MutexGuard<T> { MutexGuard(self.0) }
                    }
                    """.trimIndent(),
                "path.rs" to
                    """
                    pub struct Path;
                    impl Path {
                        pub fn new(_s: &str) -> &Path { &Path }
                        pub fn strip_prefix<P: AsRef<Path>>(&self, _base: P) -> Result<&Path, i32> { Ok(self) }
                    }
                    pub struct PathBuf;
                    impl core::ops::Deref for PathBuf {
                        type Target = Path;
                        fn deref(&self) -> &Path { Path::new("") }
                    }
                    """.trimIndent(),
                "fs.rs" to
                    """
                    use crate::path::{Path, PathBuf};
                    pub struct DirEntry;
                    impl DirEntry {
                        pub fn path(&self) -> PathBuf { PathBuf }
                    }
                    pub struct ReadDir;
                    impl Iterator for ReadDir {
                        type Item = Result<DirEntry, i32>;
                        fn next(&mut self) -> Option<Result<DirEntry, i32>> { None }
                    }
                    pub fn read_dir<P: AsRef<Path>>(_path: P) -> Result<ReadDir, i32> { Ok(ReadDir) }
                    pub fn remove_file<P: AsRef<Path>>(_path: P) -> Result<(), i32> { Ok(()) }
                    """.trimIndent(),
                "sys/fs/common.rs" to
                    """
                    use crate::fs::{read_dir, remove_file};
                    use crate::path::Path;
                    use crate::sync::poison::mutex::Mutex;

                    pub fn clean_dir(path: &Path) -> Result<(), i32> {
                        for child in read_dir(path)? {
                            let child = child?;
                            remove_file(&child.path())?;
                        }
                        let _ = path.strip_prefix(".");
                        Ok(())
                    }

                    pub fn lock_val(m: &Mutex<i32>) -> i32 {
                        let _g = m.lock().unwrap_or_else(|e| e.0);
                        0
                    }
                    """.trimIndent(),
            )
        val crateMeta = buildCrateRawAbiMetadataFromSources(stdSources, splitModuleRoots = true)
        val commonHeader =
            FileHeaderContext(
                packageName = "$stdNs.sys.fs.common",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = stdNs,
                crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                isBatchCrateOutput = true,
                portLintDirective = "none",
            ).withCrateMetadata(crateMeta)
        val commonKt = renderSingleKotlinFile(stdSources.last().second, commonHeader).text
        assertContains(commonKt, "removeFile(child1.path().deref())")
        assertContains(commonKt, "path.stripPrefix(Path.new(\".\"))")
        assertFalse(commonKt.contains("m.lock().deref()"), "Expected no bogus .deref() on LockResult:\n$commonKt")

        // 4. CfgModuleDispatcher: unit enum variants (Stdio.Inherit/Null/MakePipe),
        //    sibling-submodule Command.spawn extension, and alias-normalized Stdio.Companion.from(ChildPipe).
        val processSources =
            mapOf(
                "sys/pipe/mod.rs" to
                    """
                    cfg_select! {
                        unix => { mod unix; pub use unix::Pipe; }
                        _ => { mod unsupported; pub use unsupported::Pipe; }
                    }
                    """.trimIndent(),
                "sys/pipe/unix.rs" to "pub struct FileDesc;\npub type Pipe = FileDesc;\n",
                "sys/pipe/unsupported.rs" to "pub struct Pipe;\n",
                "sys/process/mod.rs" to
                    """
                    cfg_select! {
                        unix => { mod unix; use unix as imp; }
                        windows => { mod windows; use windows as imp; }
                        _ => { mod unsupported; use unsupported as imp; }
                    }
                    pub use imp::{ChildPipe, Command, Stdio};
                    """.trimIndent(),
                "sys/process/unix/mod.rs" to
                    """
                    mod common;
                    mod unix;
                    pub use self::common::{ChildPipe, Command, Stdio};
                    """.trimIndent(),
                "sys/process/unix/common.rs" to
                    """
                    pub type ChildPipe = crate::sys::pipe::Pipe;
                    pub struct Command;
                    pub enum Stdio { Inherit, Null, MakePipe, Fd(ChildPipe) }
                    impl From<crate::sys::pipe::unix::FileDesc> for Stdio {
                        fn from(_fd: crate::sys::pipe::unix::FileDesc) -> Stdio { Stdio::Inherit }
                    }
                    """.trimIndent(),
                "sys/process/unix/unix.rs" to
                    """
                    use super::common::{Command, Stdio};
                    impl Command {
                        pub fn spawn(&mut self, default: Stdio, needs_stdin: bool) -> i32 { 0 }
                    }
                    """.trimIndent(),
                "sys/process/windows.rs" to
                    """
                    pub struct ChildPipe;
                    pub struct Command;
                    impl Command {
                        pub fn spawn(&mut self, default: Stdio, needs_stdin: bool) -> i32 { 0 }
                    }
                    pub enum Stdio { Inherit, Null, MakePipe }
                    impl From<ChildPipe> for Stdio {
                        fn from(_pipe: ChildPipe) -> Stdio { Stdio::Inherit }
                    }
                    """.trimIndent(),
                "sys/process/unsupported.rs" to
                    """
                    pub struct ChildPipe;
                    pub struct Command;
                    impl Command {
                        pub fn spawn(&mut self, _default: Stdio, _needs_stdin: bool) -> i32 { 0 }
                    }
                    pub enum Stdio { Inherit, Null, MakePipe }
                    impl From<ChildPipe> for Stdio {
                        fn from(_pipe: ChildPipe) -> Stdio { Stdio::Inherit }
                    }
                    """.trimIndent(),
            )
        val procDispatcher =
            findCfgModuleDispatcher(
                file = recognizeRust(processSources.getValue("sys/process/mod.rs")).file,
                moduleRelativePath = "sys/process/mod.rs",
                baseProfile = CfgTargetProfile(),
                readModuleSource = { processSources[it] },
            )
        val nonNullProcDispatcher = requireNotNull(procDispatcher) { "Expected process CfgModuleDispatcher" }
        val commonProcKt =
            translateModuleRootIntoFocusedChunks(
                source = processSources.getValue("sys/process/mod.rs"),
                modulePascalName = "Process",
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.sys.process",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        portLintDirective = "none",
                    ),
                cfgModuleEmission = CfgModuleEmission.Common(nonNullProcDispatcher),
            ).single().text
        assertContains(commonProcKt, "public expect val Stdio.Companion.Inherit: Stdio")
        assertContains(commonProcKt, "public expect val Stdio.Companion.Null: Stdio")
        assertContains(commonProcKt, "public expect val Stdio.Companion.MakePipe: Stdio")
        assertContains(commonProcKt, "public expect fun Command.spawn(default: Stdio, needsStdin: Boolean): Int")
        assertContains(commonProcKt, "public expect fun Stdio.Companion.from(value: ChildPipe): Stdio")
    }

    @Test
    fun wave70MutSelfFieldCopyAndStdZeroErrorCluster() {
        val coreNs = CoreIntrinsicLowering.DEFAULT_CORE_NAMESPACE
        val allocNs = CoreIntrinsicLowering.DEFAULT_ALLOC_NAMESPACE
        val stdNs = CoreIntrinsicLowering.DEFAULT_STD_NAMESPACE

        // 1. anstyle-kotlin: `*self = self.insert(rhs)` inside `&mut self` copies fields back into `this`
        //    instead of a dead `var selfMut = this; selfMut = ...`.
        val mutSelfSource =
            """
            #[derive(Copy, Clone, Default, PartialEq, Eq)]
            pub struct Effects(u16);

            impl Effects {
                pub const fn insert(mut self, other: Effects) -> Self {
                    self.0 |= other.0;
                    self
                }
                pub fn bitor_assign(&mut self, rhs: Effects) {
                    *self = self.insert(rhs);
                }
            }
            """.trimIndent()
        val mutSelfKt =
            renderSingleKotlinFile(
                source = mutSelfSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "ai.solace.tui.anstyle",
                        projectGroup = "ai.solace.tui",
                        projectNamespace = "ai.solace.tui.anstyle",
                        crateNamespaces = mapOf("core" to coreNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(mutSelfKt, "val nextSelf = this.insert(rhs)")
        assertContains(mutSelfKt, "this.value = nextSelf.value")
        assertFalse(mutSelfKt.contains("var selfMut = this"), mutSelfKt)

        // 2. Exit.kt expression-position cfg_select! selects portable `_` arm in commonMain,
        //    AND UnsafePinned `self.get_unchecked_mut()` + `ptr::from_mut(self)` lower cleanly,
        //    AND Iterator structs synthesize default `sizeHint()`, AND `crate::str::Utf8Error` imports cleanly,
        //    AND `BTreeMap<K, V> = BTreeMap::new()` gets explicit `<K, V>`,
        //    AND closures / `try_with` / `Ok(())` get explicit `Result` type arguments.
        val stdMiscSource =
            """
            use core::cell::{Cell, UnsafeCell};
            use core::pin::Pin;
            use core::ptr;
            use alloc::collections::BTreeMap;

            pub fn exit_portably(code: i32) -> i32 {
                cfg_select! {
                    target_os = "linux" => { code + 1 },
                    target_os = "windows" => { code + 2 },
                    _ => { code }
                }
            }

            #[repr(transparent)]
            pub struct UnsafePinned<T> {
                value: UnsafeCell<T>,
            }

            impl<T> UnsafePinned<T> {
                pub fn get_mut_pinned(self: Pin<&mut Self>) -> *mut T {
                    unsafe { self.get_unchecked_mut() }.get_mut_unchecked()
                }
                pub fn get_mut_unchecked(&mut self) -> *mut T {
                    ptr::from_mut(self) as *mut T
                }
            }

            pub struct SimpleIter;
            impl Iterator for SimpleIter {
                type Item = i32;
                fn next(&mut self) -> Option<i32> { None }
            }

            pub fn parse_err() -> Result<&'static str, crate::str::Utf8Error> {
                Ok("")
            }

            pub fn make_map() -> BTreeMap<i32, i32> {
                let result: BTreeMap<i32, i32> = BTreeMap::new();
                result
            }

            thread_local! {
                static CAP: Cell<Option<i32>> = const { Cell::new(None) };
            }

            pub fn check_cap() -> bool {
                CAP.try_with(|s| { s.set(None); }) == Ok(())
            }

            pub fn vectored_ok(xs: &[i32]) -> Result<usize, i32> {
                let total = || Ok(xs.len());
                total()
            }
            """.trimIndent()
        val stdMiscKt =
            renderSingleKotlinFile(
                source = stdMiscSource,
                headerContext =
                    FileHeaderContext(
                        packageName = "$stdNs.sys.exit",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = stdNs,
                        crateNamespaces = mapOf("core" to coreNs, "alloc" to allocNs, "std" to stdNs),
                        isBatchCrateOutput = true,
                        portLintDirective = "none",
                    ),
            ).text
        assertContains(stdMiscKt, "public fun exitPortably(code: Int): Int = code")
        assertContains(stdMiscKt, "public open fun getMutPinned(): MutPtr = this.getMutUnchecked()")
        assertContains(stdMiscKt, "public open fun getMutUnchecked(): MutPtr = mutPtrFromRustCast(this.fieldStorage)")
        assertContains(stdMiscKt, "public open fun sizeHint(): Pair<Usize, Usize?> = Pair(Usize.ZERO, null)")
        assertContains(stdMiscKt, "import $coreNs.str.error.Utf8Error")
        assertContains(stdMiscKt, "val result: BTreeMap<Int, Int> = BTreeMap.new<Int, Int>()")
        assertContains(stdMiscKt, "Result.Ok<Unit?, Any?>(CAP.let(")
        assertContains(stdMiscKt, "Result.Ok<Unit, Any?>(Unit)")
        assertContains(stdMiscKt, "Result.Ok<Usize, Int>(xs.size.toUsize())")
    }
}
