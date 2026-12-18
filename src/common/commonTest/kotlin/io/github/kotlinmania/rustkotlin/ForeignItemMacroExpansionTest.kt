package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.ForeignItem
import io.github.kotlinmania.syn.Item
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ForeignItemMacroExpansionTest {
    /** ring 0.17.14 src/prefixed.rs: every C function is declared through these two macros. */
    private val ringMacros =
        """
        macro_rules! prefixed_extern {
            {
                $(
                    $( #[${'$'}meta:meta] )*
                    ${'$'}vis:vis fn ${'$'}name:ident ( $( ${'$'}arg_pat:ident : ${'$'}arg_ty:ty ),* $(,)? )
                    $( -> ${'$'}ret_ty:ty )?;
                )+
            } => {
                extern "C" {
                    $(
                        prefixed_item! {
                            link_name
                            ${'$'}name
                            {
                                $( #[${'$'}meta] )*
                                ${'$'}vis fn ${'$'}name ( $( ${'$'}arg_pat : ${'$'}arg_ty ),* ) $( -> ${'$'}ret_ty )?;
                            }
                        }
                    )+
                }
            };
        }

        macro_rules! prefixed_item {
            {
                ${'$'}attr:ident
                ${'$'}name:ident
                { $( ${'$'}item:tt )+ }
            } => {
                prefixed_item! {
                    ${'$'}attr
                    { concat!("probe_core_", stringify!(${'$'}name)) }
                    { $( ${'$'}item )+ }
                }
            };
            {
                ${'$'}attr:ident
                { ${'$'}prefixed_name:expr }
                { $( ${'$'}item:tt )+ }
            } => {
                #[${'$'}attr = ${'$'}prefixed_name]
                $( ${'$'}item )+
            };
        }
        """.trimIndent()

    private val viaMacro =
        """
        use core::ffi::c_int;

        $ringMacros

        prefixed_extern! {
            fn probe_add(a: c_int, b: c_int) -> c_int;
            fn probe_sub(a: c_int, b: c_int) -> c_int;
        }

        pub fn add(a: i32, b: i32) -> i32 {
            unsafe { probe_add(a, b) }
        }
        """.trimIndent()

    private val written =
        """
        use core::ffi::c_int;

        extern "C" {
            #[link_name = "probe_core_probe_add"]
            fn probe_add(a: c_int, b: c_int) -> c_int;
            #[link_name = "probe_core_probe_sub"]
            fn probe_sub(a: c_int, b: c_int) -> c_int;
        }

        pub fn add(a: i32, b: i32) -> i32 {
            unsafe { probe_add(a, b) }
        }
        """.trimIndent()

    private val header =
        FileHeaderContext(
            packageName = "io.github.kotlinmania.probe",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.probe",
            crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            projectFfiName = "probe",
            isBatchCrateOutput = true,
        )

    @Test
    fun aMacroInvocationInAnExternBlockIsExpandedToItsForeignItems() {
        val expanded = expandFileMacroRules(recognizeRust(viaMacro).file, emptyList()).file

        val block = expanded.items.filterIsInstance<Item.ForeignMod>().single()
        val functions = block.items.filterIsInstance<ForeignItem.Fn>()
        assertEquals(listOf("probe_add", "probe_sub"), functions.map { it.sig.ident.toString() })
        assertEquals(functions.size, block.items.size, "no macro invocation is left in the block")
    }

    @Test
    fun aFunctionDeclaredThroughAMacroGetsTheSameDeclarationsActualsAndBindingsAsOneWrittenOut() {
        val fromMacro = renderSingleKotlinFile(viaMacro, header)
        val fromBlock = renderSingleKotlinFile(written, header)

        assertTrue("expect fun probeAdd(" in fromMacro.text, fromMacro.text)
        assertTrue("expect fun probeSub(" in fromMacro.text, fromMacro.text)
        assertTrue(fromBlock.companionFiles.isNotEmpty(), "the written-out block yields actuals and binding files")
        assertEquals(
            fromBlock.companionFiles.map { it.relativePath }.sorted(),
            fromMacro.companionFiles.map { it.relativePath }.sorted(),
        )
        for (companion in fromBlock.companionFiles) {
            val counterpart = fromMacro.companionFiles.single { it.relativePath == companion.relativePath }
            assertEquals(companion.content, counterpart.content, companion.relativePath)
        }
    }

    @Test
    fun aLinkNameBuiltWithConcatAndStringifyIsTheSymbolTheBindingsCall() {
        val companions = renderSingleKotlinFile(viaMacro, header).companionFiles

        val c = companions.filter { it.relativePath.endsWith(".c") || it.relativePath.endsWith(".cpp") || it.relativePath.endsWith(".h") }
        assertTrue(c.isNotEmpty(), "C binding files are written: ${companions.map { it.relativePath }}")
        assertTrue(c.any { "probe_core_probe_add" in it.content }, "the C side calls the computed symbol")
        assertTrue(c.any { "probe_core_probe_sub" in it.content }, "the C side calls the computed symbol")
    }
}
