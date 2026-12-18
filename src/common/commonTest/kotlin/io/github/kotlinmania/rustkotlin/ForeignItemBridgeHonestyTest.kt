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

    private val kotlinActualKinds =
        setOf(
            CompanionInteropKind.JvmKotlinActuals,
            CompanionInteropKind.AndroidKotlinActuals,
            CompanionInteropKind.NativeKotlinActuals,
            CompanionInteropKind.JsKotlinActuals,
            CompanionInteropKind.WasmJsKotlinActuals,
            CompanionInteropKind.WasmWasiKotlinActuals,
        )

    @Test
    fun noPlatformsBindingThrowsOrReturnsAMadeUpValueInPlaceOfACallToC() {
        val rendered = renderSingleKotlinFile(byValue, header)
        val actuals = rendered.companionFiles.filter { it.kind in kotlinActualKinds }
        assertEquals(kotlinActualKinds, actuals.map { it.kind }.toSet(), "one actuals file per platform")

        for (file in actuals) {
            for (refused in listOf("throw ", "UnsupportedOperationException", "error(", "TODO(", "check(", "Block()")) {
                assertFalse(refused in file.content, "${file.relativePath} contains `$refused`:\n${file.content}")
            }
            // Each declaration is written and reaches the wrapper.
            for (name in listOf("probeAbsorb", "probeCount", "probeMake", "PROBE_STATE")) {
                assertContains(file.content, " $name", message = file.relativePath)
            }
        }
    }

    @Test
    fun onWasmWasiAnAddressIsPassedToTheImportedWrapperAsTheOffsetInLinearMemoryItIs() {
        val wasi = renderSingleKotlinFile(byValue, header).companionFiles.single { it.kind == CompanionInteropKind.WasmWasiKotlinActuals }.content
        assertContains(wasi, "@kotlin.wasm.WasmImport(\"probe\", \"probeGcmKernelProbeCount\")\nprivate external fun wasiProbeGcmKernelProbeCount(p0: Int): Int")
        assertContains(wasi, "wasiProbeGcmKernelProbeCount(blockAddr.toInt())")
        assertContains(wasi, "wasiProbeGcmKernelProbeMake(kmRetAddr.toInt())")
        assertContains(wasi, "Block.TYPE_LAYOUT.readNative(wasiProbeGcmKernelGetPROBESTATE().toUInt().toLong())")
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
    fun aFileInAnArchitectureSourceSetIsBoundOnEveryPlatformThatHasTheArchitecture() {
        for (arch in listOf("aarch64", "x86_64")) {
            val output = "/proj/src/targets/$arch/${arch}Main/kotlin/$pkgDir/Kernel.kt"
            val rendered = renderSingleKotlinFile(plain, header.copy(kotlinOutputPath = output))
            val companions = rendered.companionFiles.associateBy { it.kind }

            assertContains(rendered.text, "expect fun ", message = "$arch:\n${rendered.text}")
            for (
            (kind, sourceSet) in mapOf(
                CompanionInteropKind.NativeKotlinActuals to "nativeMain",
                CompanionInteropKind.JvmKotlinActuals to "jvmMain",
                CompanionInteropKind.AndroidKotlinActuals to "androidMain",
                CompanionInteropKind.JsKotlinActuals to "jsMain",
            )
            ) {
                val actuals = companions.getValue(kind)
                assertEquals(
                    "/proj/src/targets/$arch/ffi/${arch}Main/$sourceSet/kotlin/$pkgDir/${actuals.relativePath}",
                    resolveCompanionOutputPath(output, actuals),
                )
                assertContains(actuals.content, "actual fun ", message = "$arch $sourceSet:\n${actuals.content}")
            }

            // To Rust, WebAssembly is another architecture: what is compiled for this one is not compiled for it.
            assertTrue(companions.keys.none { it in setOf(CompanionInteropKind.WasmJsKotlinActuals, CompanionInteropKind.WasmWasiKotlinActuals) })

            // One library holds both architectures' C, so each file compiles for its own alone and carries its name.
            val condition = "#if ${cArchitectureConditionForSourceRoot("src/targets/$arch/${arch}Main")}\n"
            for (kind in listOf(CompanionInteropKind.CSource, CompanionInteropKind.JniCSource, CompanionInteropKind.NapiCppSource)) {
                val source = companions.getValue(kind)
                assertTrue(source.content.startsWith(condition), "${source.relativePath}:\n${source.content}")
                assertContains(source.relativePath.replace("_", ""), arch.replace("_", ""), ignoreCase = true)
            }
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

        // The addon's own files are the crate's, the same whichever module wrote them.
        val shared = (paths("aarch64") intersect paths("x86_64")).filterNot { "/dist/" in it }
        assertTrue(shared.isEmpty(), "written by both, so the second would replace the first: $shared")
    }
}
