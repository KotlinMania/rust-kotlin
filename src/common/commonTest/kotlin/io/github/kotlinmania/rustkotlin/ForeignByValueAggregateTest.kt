package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A struct or union that C takes or returns by value. Rust passes it by value; so does the port: the wrapper is
 * given the address of a copy and passes what is there, and a result is stored where the Kotlin side reads it.
 */
class ForeignByValueAggregateTest {
    private val header =
        FileHeaderContext(
            portLintSourcePath = "gcm/kernel.rs",
            packageName = "io.github.kotlinmania.probe.gcm",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.probe",
            crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            projectFfiName = "probe",
            isBatchCrateOutput = true,
        )

    private val source =
        """
        const TAG_LEN: usize = 16;

        #[repr(C)]
        pub struct Block {
            pub lo: u64,
            pub hi: u64,
        }

        #[repr(C)]
        pub struct Tagged {
            pub block: Block,
            pub tag: [u8; TAG_LEN],
            pub len: usize,
        }

        extern "C" {
            fn probe_absorb(block: Block);
            fn probe_count(block: Block, tagged: Tagged) -> i32;
            fn probe_make(seed: u32) -> Block;
            static probe_state: Block;
            static mut probe_scratch: Tagged;
        }
        """.trimIndent()

    private val rendered by lazy { renderSingleKotlinFile(source, header) }

    private fun file(kind: CompanionInteropKind): String = rendered.companionFiles.single { it.kind == kind }.content

    private fun function(content: String, name: String): String {
        val start = content.indexOf("fun $name(")
        assertTrue(start >= 0, "$name is declared in:\n$content")
        val end = content.indexOf("\n}", start)
        return content.substring(start, if (end < 0) content.length else end + 2)
    }

    @Test
    fun noBindingBodyThrowsOrMakesUpAValue() {
        for (companion in rendered.companionFiles.filter { it.kind != CompanionInteropKind.WasmWasiKotlinActuals }) {
            assertFalse("UnsupportedOperationException" in companion.content, "${companion.relativePath}\n${companion.content}")
            assertFalse("Unsupported C ABI" in companion.content, companion.relativePath)
        }
    }

    @Test
    fun cIsToldTheStructsWithTheFieldsRustGivesThem() {
        for (kind in listOf(CompanionInteropKind.CHeader, CompanionInteropKind.JniCSource, CompanionInteropKind.NapiCppSource)) {
            val c = file(kind)
            assertContains(c, "typedef struct km_v_Block {\n    uint64_t m0;\n    uint64_t m1;\n} km_v_Block_t;", message = kind.toString())
            // A struct inside a struct is that struct, and an array keeps its length.
            assertContains(c, "typedef struct km_v_Tagged {\n    km_v_Block_t m0;\n    uint8_t m1[16];\n    uint64_t m2;\n} km_v_Tagged_t;", message = kind.toString())
            assertTrue(c.indexOf("km_v_Block_t;") < c.indexOf("typedef struct km_v_Tagged"), "the inner struct is declared first in $kind")
        }
    }

    @Test
    fun aStructTakenByValueIsCopiedToNativeMemoryAndTheWrapperPassesWhatIsThere() {
        val jvm = file(CompanionInteropKind.JvmKotlinActuals)
        val count = function(jvm, "probeCount")
        assertContains(count, "val blockLayout = Block.TYPE_LAYOUT")
        assertContains(count, "blockLayout.writeNative(blockAddr, block)")
        assertContains(count, "val taggedLayout = Tagged.TYPE_LAYOUT")
        assertContains(count, "KernelJniBridge.probeGcmKernelProbeCount(blockAddr, taggedAddr)")
        // C was given a copy: nothing is read back.
        assertFalse("blockAfter" in count, count)

        val jni = file(CompanionInteropKind.JniCSource)
        assertContains(jni, "typedef int32_t (*km_fn_t)(km_v_Block_t, km_v_Tagged_t);")
        assertContains(jni, "km_fn_ptr(*(km_v_Block_t*)(void*)(uintptr_t)block, *(km_v_Tagged_t*)(void*)(uintptr_t)tagged)")
        val wrapper = file(CompanionInteropKind.CSource)
        assertContains(wrapper, "typedef int32_t (*km_fn_t)(km_v_Block_t, km_v_Tagged_t);")
        assertContains(wrapper, "km_fn_ptr(*(km_v_Block_t*)block, *(km_v_Tagged_t*)tagged)")
        val napi = file(CompanionInteropKind.NapiCppSource)
        assertContains(napi, "km_fn_ptr(*(km_v_Block_t*)block, *(km_v_Tagged_t*)tagged)")
    }

    @Test
    fun aStructReturnedByValueIsStoredWhereTheKotlinSideReadsIt() {
        assertContains(rendered.text, "expect fun probeMake(seed: UInt): Block")
        for (kind in listOf(CompanionInteropKind.JvmKotlinActuals, CompanionInteropKind.NativeKotlinActuals, CompanionInteropKind.JsKotlinActuals)) {
            val make = function(file(kind), "probeMake")
            val expected =
                listOf(
                    "fun probeMake(seed: UInt): Block {",
                    "val kmRetLayout = Block.TYPE_LAYOUT",
                    "kmRetAddr = kmAllocZeroed(kmRetSize, kmRetAlign)",
                    "kmRetAddr",
                    "return kmRetLayout.readNative(kmRetAddr)",
                    "if (kmRetAddr != 0L) kmDealloc(kmRetAddr, kmRetSize, kmRetAlign)",
                )
            var from = 0
            for (line in expected) {
                val at = make.indexOf(line, from)
                assertTrue(at >= 0, "$kind: `$line` in order in\n$make")
                from = at
            }
        }
        // The wrapper returns nothing; it is given the address after the function's own arguments.
        assertContains(file(CompanionInteropKind.JvmKotlinActuals), "external fun probeGcmKernelProbeMake(seed: Int, kmRetAddr: Long)")
        val wrapper = file(CompanionInteropKind.CSource)
        assertContains(wrapper, "void probeGcmKernelProbeMake(uint32_t seed, void* km_ret) {")
        assertContains(wrapper, "typedef km_v_Block_t (*km_fn_t)(uint32_t);")
        assertContains(wrapper, "*(km_v_Block_t*)km_ret = km_fn_ptr(seed);")
        assertContains(file(CompanionInteropKind.JniCSource), "*(km_v_Block_t*)(void*)(uintptr_t)km_ret = km_fn_ptr(")
    }

    @Test
    fun aStaticOfStructTypeIsReadAndWrittenAtTheAddressOfTheCSymbol() {
        val jvm = file(CompanionInteropKind.JvmKotlinActuals)
        assertContains(jvm, "actual val PROBE_STATE: Block\n    get() = Block.TYPE_LAYOUT.readNative(GcmKernelJniBridge.probeGcmKernelGetPROBESTATE())")
        assertContains(jvm, "actual var PROBE_SCRATCH: Tagged")
        assertContains(jvm, "Tagged.TYPE_LAYOUT.writeNative(GcmKernelJniBridge.probeGcmKernelGetPROBESCRATCH(), value)")
        // The wrapper gives the address of the symbol and has no function that stores a value.
        val jni = file(CompanionInteropKind.JniCSource)
        assertContains(jni, "void* km_res = km_sym_ptr;")
        assertFalse("SetPROBESCRATCH" in jni, jni)
    }

    @Test
    fun aFunctionWhoseArgumentCCannotBeToldIsNotTranslatedAndNoBodyStandsInForIt() {
        // A struct that holds a `Vec` is not a value C can be given a declaration of.
        val failure =
            assertFailsWith<UncarriedForeignItemException> {
                renderSingleKotlinFile(
                    """
                    pub struct Holder {
                        pub items: Vec<u8>,
                    }

                    extern "C" {
                        fn probe_holder(value: Holder) -> i32;
                    }
                    """.trimIndent(),
                    header,
                )
            }
        assertContains(failure.message.orEmpty(), "probeHolder")
        assertContains(failure.message.orEmpty(), "parameter value: Holder")
    }
}
