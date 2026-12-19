package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

/**
 * A function-pointer type with a C ABI and a foreign function declared with the same signature are written with
 * the same parameter types, so that a bound C function is a value of the callback type.
 */
class ForeignCallbackSignatureTest {
    private val header =
        FileHeaderContext(
            portLintSourcePath = "table.rs",
            packageName = "io.github.kotlinmania.probe.table",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.probe",
            crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            projectFfiName = "probe",
            isBatchCrateOutput = true,
        )

    private val source =
        """
        #[repr(C)]
        pub struct Table {
            pub words: [u64; 4],
            pub n: u32,
        }

        impl Table {
            pub unsafe fn new(init: unsafe extern "C" fn(table: &mut Table, key: &[u64; 2]), key: [u64; 2]) -> Self {
                let mut r = Self { words: [0; 4], n: 0 };
                unsafe { init(&mut r, &key) };
                r
            }
        }

        pub fn make(key: [u64; 2]) -> Table {
            extern "C" {
                fn table_init(table: &mut Table, key: &[u64; 2]);
            }
            unsafe { Table::new(table_init, key) }
        }
        """.trimIndent()

    @Test
    fun theCallbackTypeAndTheBoundCFunctionTakeTheSameParameterTypes() {
        val text = renderSingleKotlinFile(source, header).text
        assertContains(text, "public operator fun invoke(table: Table, key: SliceRef<ULong>)", message = text)
        assertContains(text, "fun tableInit(table: Table, key1: SliceRef<ULong>) = makeExternTableInit(table, key1)", message = text)
        assertContains(text, "Table.new(::tableInit, key)", message = text)
        // The callback is called with the objects the function holds.
        assertContains(text, "init(r, key)", message = text)
        assertFalse("ConstPtr" in text, text)
    }
}
