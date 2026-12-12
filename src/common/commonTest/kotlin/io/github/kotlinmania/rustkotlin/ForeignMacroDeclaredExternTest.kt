package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ring 0.17.14 declares eight GHASH C functions inside its own `htable_new!` and `ghash!` macros and passes each
 * on as a function value. The macro is expanded where it is used: the C function is declared and bound there,
 * and the expression after it is translated.
 */
class ForeignMacroDeclaredExternTest {
    private val sourceRoot = "/crate/src"

    private val sources: Map<String, String> =
        mapOf(
                    "$sourceRoot/lib.rs" to "mod gcm;\n",
                    "$sourceRoot/gcm.rs" to "#[macro_use]\nmod ffi;\n\nmod clmul;\n",
                    "$sourceRoot/gcm/ffi.rs" to
                        """
                        macro_rules! htable_new {
                            ( ${'$'}name:ident, ${'$'}value:expr ${'$'}(,)? ) => {{
                                use crate::gcm::ffi::HTable;
                                extern "C" {
                                    fn ${'$'}name(HTable: &mut HTable, h: &[u64; 2]);
                                }
                                HTable::new(${'$'}name, ${'$'}value)
                            }};
                        }

                        #[repr(C)]
                        pub struct HTable {
                            table: [u64; 32],
                        }

                        impl HTable {
                            pub(super) unsafe fn new(
                                init: unsafe extern "C" fn(HTable: &mut HTable, &[u64; 2]),
                                value: [u64; 2],
                            ) -> Self {
                                let mut r = Self { table: [0; 32] };
                                unsafe { init(&mut r, &value) };
                                r
                            }
                        }
                        """.trimIndent(),
                    "$sourceRoot/gcm/clmul.rs" to
                        """
                        use super::ffi::HTable;

                        pub struct Key {
                            h_table: HTable,
                        }

                        impl Key {
                            pub fn new(value: [u64; 2]) -> Self {
                                Self {
                                    h_table: unsafe { htable_new!(gcm_init_clmul, value) },
                                }
                            }
                        }
                        """.trimIndent(),
                )

    /** The crate's files as a tree, so that the macros in scope for a file are found the way they are on disk. */
    private class MapNavigator(
        private val files: Map<String, String>,
    ) : CrateFileTreeNavigator<String>() {
        override fun parentOf(node: String): String? = node.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }

        override fun childNamed(dir: String, name: String): String = "$dir/$name"

        override fun childrenOf(dir: String): List<String> = files.keys.filter { it.substringBeforeLast('/', "") == dir }

        override fun nameOf(node: String): String = node.substringAfterLast('/')

        override fun pathKey(node: String): String = node

        override fun isDirectory(node: String): Boolean = files.keys.any { it.startsWith("$node/") }

        override fun isRegularFile(node: String): Boolean = node in files

        override fun canonicalize(node: String): String = node

        override fun readText(file: String): String = files.getValue(file)
    }

    private val macrosInScopeOfClmul by lazy { MapNavigator(sources).discoverMacroSourcesForFile("$sourceRoot/gcm/clmul.rs") }

    private val output by lazy {
        runSplitCrateCommand(
            args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", sourceRoot),
            sources = sources,
            macroSources = macrosInScopeOfClmul,
            dirRoot = sourceRoot,
            metadataStripPrefix = "$sourceRoot/",
        )
    }

    @Test
    fun aMacroOfAModuleDeclaredWithMacroUseBesideTheDirectoryIsInScopeInTheDirectorysFiles() {
        // `gcm.rs` sits beside `gcm/` and declares `#[macro_use] mod ffi;`: the macros of `gcm/ffi.rs` are in
        // scope in `gcm/clmul.rs`, which is declared after it.
        assertTrue(macrosInScopeOfClmul.any { "macro_rules! htable_new" in it }, macrosInScopeOfClmul.toString())
    }

    @Test
    fun theCFunctionAMacroDeclaresIsDeclaredAndBoundWhereTheMacroIsUsed() {
        val clmul = output.entries.single { it.key.endsWith("/clmul/Clmul.kt") }.value
        // No call to a function named for the macro, and no name left undeclared.
        assertFalse("htableNew(" in clmul, clmul)
        assertContains(clmul, "internal expect fun newExternGcmInitClmul(", message = clmul)
        assertContains(clmul, "HTable.new(", message = clmul)
        assertTrue(output.keys.any { it.endsWith("ClmulJvmActuals.kt") }, output.keys.joinToString("\n"))
        val jvm = output.entries.single { it.key.endsWith("ClmulJvmActuals.kt") }.value
        assertContains(jvm, "actual fun newExternGcmInitClmul(")
        assertFalse("throw " in jvm, jvm)
    }
}
