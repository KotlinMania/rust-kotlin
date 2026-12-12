package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ForeignItemBridgeHonestyTest {
    private val pkg = "io.github.kotlinmania.probe.gcm"
    private val pkgDir = pkg.replace('.', '/')

    private val header =
        FileHeaderContext(
            portLintSourcePath = "gcm/kernel.rs",
            packageName = pkg,
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.probe",
            crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            projectFfiName = "probe",
            isBatchCrateOutput = true,
        )

    /** A struct passed by value is not something the C wrapper carries, so none of these three is bridged. */
    private val byValue =
        """
        pub struct Block {
            pub lo: u64,
            pub hi: u64,
        }

        extern "C" {
            fn probe_absorb(block: Block);
            fn probe_count(block: Block) -> i32;
            fn probe_make() -> Block;
            static probe_state: Block;
        }
        """.trimIndent()

    /** The platforms whose bindings call the C wrapper; the Wasm host imports say what they lack in their own words. */
    private val wrapperActualKinds =
        setOf(
            CompanionInteropKind.JvmKotlinActuals,
            CompanionInteropKind.AndroidKotlinActuals,
            CompanionInteropKind.NativeKotlinActuals,
            CompanionInteropKind.JsKotlinActuals,
            CompanionInteropKind.WasmJsKotlinActuals,
        )

    /** The text of one `actual` declaration: from its line to the next blank line. */
    private fun declaration(content: String, marker: String): String {
        val start = content.indexOf(marker)
        assertTrue(start >= 0, "$marker is declared in:\n$content")
        val end = content.indexOf("\n\n", start).let { if (it < 0) content.length else it }
        return content.substring(start, end)
    }

    @Test
    fun aFunctionTheWrapperCannotCarryFailsOnEveryPlatformAndSaysWhichFunction() {
        val rendered = renderSingleKotlinFile(byValue, header)
        val actuals = rendered.companionFiles.filter { it.kind in wrapperActualKinds }
        assertEquals(wrapperActualKinds, actuals.map { it.kind }.toSet(), "one actuals file per platform")

        for (file in actuals) {
            for (name in listOf("probeAbsorb", "probeCount", "probeMake")) {
                val text = declaration(file.content, "actual fun $name(")
                assertContains(text, "throw UnsupportedOperationException(\"Unsupported C ABI bridge for $name\")", message = "${file.relativePath}: $name\n$text")
            }
        }
    }

    @Test
    fun aStaticTheWrapperCannotCarryFailsWhenReadInsteadOfYieldingAMadeUpValue() {
        val rendered = renderSingleKotlinFile(byValue, header)
        for (file in rendered.companionFiles.filter { it.kind in wrapperActualKinds }) {
            val text = declaration(file.content, "actual val PROBE_STATE")
            assertContains(text, "throw UnsupportedOperationException(", message = "${file.relativePath}\n$text")
            assertFalse("Block()" in text, "${file.relativePath} builds no value of its own:\n$text")
        }
    }

    private val plain =
        """
        extern "C" {
            fn probe_kernel(input: *const u8, len: usize) -> i32;
        }

        pub fn kernel(input: *const u8, len: usize) -> i32 {
            unsafe { probe_kernel(input, len) }
        }
        """.trimIndent()

    @Test
    fun aFileInAnArchitectureSourceSetGetsNativeBindingsBesideItAndNoActualsElsewhere() {
        for (arch in listOf("aarch64", "x86_64")) {
            val root = "/proj/src/targets/$arch/${arch}Main/kotlin/$pkgDir"
            val output = "$root/Kernel.kt"
            val rendered = renderSingleKotlinFile(plain, header.copy(kotlinOutputPath = output))
            val companions = rendered.companionFiles.associateBy { it.kind }

            // Only native targets compile this source set: an `expect` here could be met by no JVM, JS or
            // Wasm actual, and an actual written into those source sets would answer no `expect` they see.
            assertEquals(
                setOf(
                    CompanionInteropKind.CInteropDef,
                    CompanionInteropKind.CHeader,
                    CompanionInteropKind.CSource,
                    CompanionInteropKind.NativeKotlinActuals,
                ),
                companions.keys,
                arch,
            )
            assertFalse("expect " in rendered.text, "$arch:\n${rendered.text}")
            val native = companions.getValue(CompanionInteropKind.NativeKotlinActuals)
            assertEquals("$root/KernelNativeActuals.kt", resolveCompanionOutputPath(output, native))
            assertFalse("actual " in native.content, "$arch:\n${native.content}")
            assertContains(native.content, "cinterop.")

            // Two architectures hold the same module, so each one's C files carry its source set in their names.
            val def = companions.getValue(CompanionInteropKind.CInteropDef)
            assertContains(def.relativePath, arch.replace("_", ""), ignoreCase = true)
        }
    }

    @Test
    fun theSameModuleInTwoArchitectureSourceSetsWritesTwoSetsOfBindingFiles() {
        fun paths(arch: String): Set<String> {
            val output = "/proj/src/targets/$arch/${arch}Main/kotlin/$pkgDir/Kernel.kt"
            return renderSingleKotlinFile(plain, header.copy(kotlinOutputPath = output))
                .companionFiles
                .map { resolveCompanionOutputPath(output, it) }
                .toSet()
        }

        val shared = paths("aarch64") intersect paths("x86_64")
        assertTrue(shared.isEmpty(), "written by both, so the second would replace the first: $shared")
    }
}
