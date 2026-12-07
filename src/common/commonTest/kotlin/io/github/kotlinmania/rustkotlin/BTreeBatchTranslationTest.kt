package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class BTreeBatchTranslationTest {
    private val namespace = "io.github.kotlinmania.btree"
    private val header = FileHeaderContext(
        packageName = "$namespace.map.tests",
        projectGroup = "io.github.kotlinmania",
        projectNamespace = namespace,
        isBatchCrateOutput = true,
        portLintDirective = "none",
    )

    @Test
    fun infersKeysAndValuesFromInsertionLoopsAfterExpandingTestMacros() {
        val source = """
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
        val source = """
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
        val node = """
            pub struct NodeRef;
            pub(crate) mod marker {
                pub(crate) struct Mut { pub value: i32 }
            }
        """.trimIndent()
        val source = """
            use super::node::{self, marker, NodeRef};
            pub fn f(node: NodeRef, value: marker::Mut) -> node::NodeRef { node }
        """.trimIndent()
        val metadata = buildCrateRawAbiMetadataFromSources(
            listOf("node.rs" to node, "fix.rs" to source),
            splitModuleRoots = true,
        )
        val fixHeader = header.withCrateMetadata(metadata).copy(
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
        val map = """
            use super::node::marker;
            pub struct BTreeMap<K, V> { pub key: K, pub value: V }
            impl<K, V> BTreeMap<K, V> {
                pub fn new() -> BTreeMap<K, V> { panic!("fixture") }
                pub fn insert(&mut self, key: K, value: V) {}
            }
            mod tests;
        """.trimIndent()
        val source = """
            use super::*;
            pub fn f(marker: marker::Mut) -> BTreeMap<i32, i32> {
                let mut map = BTreeMap::new();
                for i in 0..8 { map.insert(i, i); }
                map
            }
        """.trimIndent()
        val metadata = buildCrateRawAbiMetadataFromSources(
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
}
