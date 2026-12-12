package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ForeignItemInlineTestBindingsTest {
    private val pkg = "io.github.kotlinmania.probe.limb"
    private val pkgDir = pkg.replace('.', '/')

    /** One Rust file, `limb.rs`: its own C function, and another that only its `#[cfg(test)]` module declares. */
    private val header =
        FileHeaderContext(
            portLintSourcePath = "limb.rs",
            packageName = pkg,
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.probe",
            crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            projectFfiName = "probe",
            isBatchCrateOutput = true,
        )

    private val mainSource =
        """
        extern "C" {
            fn limbs_less_than(a: *const u64, b: *const u64, num: usize) -> u64;
        }
        """.trimIndent()

    private val testSource =
        """
        extern "C" {
            fn limb_shr(a: u64, shift: usize) -> u64;
        }
        """.trimIndent()

    private val mainOutput = "/proj/src/common/commonMain/kotlin/$pkgDir/Limb.kt"
    private val testOutput = "/proj/src/common/commonTest/kotlin/$pkgDir/LimbInlineTests.kt"

    private val mainCompanions by lazy { renderSingleKotlinFile(mainSource, header.copy(kotlinOutputPath = mainOutput)).companionFiles }
    private val testCompanions by lazy { renderSingleKotlinFile(testSource, header.copy(kotlinOutputPath = testOutput)).companionFiles }

    /** The Node module's `package.json`, `binding.gyp` and `index.js` are the project's, shared by every file. */
    private fun ownPaths(output: String, companions: List<CompanionInteropFile>): Set<String> =
        companions
            .filter { it.kind !is CompanionInteropKind.NapiDistFile }
            .flatMap { resolveCompanionOutputPaths(output, it) }
            .toSet()

    @Test
    fun theBindingFilesOfAModulesInlineTestsDoNotReplaceTheModulesOwn() {
        val main = ownPaths(mainOutput, mainCompanions)
        val test = ownPaths(testOutput, testCompanions)

        assertTrue(main.isNotEmpty() && test.isNotEmpty())
        assertEquals(emptySet(), main intersect test, "written by both, so the second replaces the first")
    }

    @Test
    fun anExpectInCommonTestHasItsActualsInTheTestSourceSetOfEachPlatform() {
        fun pathsOf(kind: CompanionInteropKind): List<String> =
            resolveCompanionOutputPaths(testOutput, testCompanions.single { it.kind == kind })

        assertEquals(listOf("/proj/src/jvm/jvmTest/kotlin/$pkgDir/LimbCommonTestJvmActuals.kt"), pathsOf(CompanionInteropKind.JvmKotlinActuals))
        assertEquals(
            listOf("/proj/src/native/nativeTest/kotlin/$pkgDir/LimbCommonTestNativeActuals.kt"),
            pathsOf(CompanionInteropKind.NativeKotlinActuals),
        )
        assertEquals(listOf("/proj/src/js/jsTest/kotlin/$pkgDir/LimbCommonTestJsActuals.kt"), pathsOf(CompanionInteropKind.JsKotlinActuals))
        assertEquals(
            listOf("/proj/src/js/wasm/wasmJsTest/kotlin/$pkgDir/LimbCommonTestWasmJsActuals.kt"),
            pathsOf(CompanionInteropKind.WasmJsKotlinActuals),
        )
        assertEquals(
            listOf("/proj/src/js/wasm/wasmWasiTest/kotlin/$pkgDir/LimbCommonTestWasmWasiActuals.kt"),
            pathsOf(CompanionInteropKind.WasmWasiKotlinActuals),
        )
        // Android compiles commonTest twice, for host tests and for device tests.
        assertEquals(
            listOf(
                "/proj/src/android/jvm/androidHostTest/kotlin/$pkgDir/LimbCommonTestAndroidActuals.kt",
                "/proj/src/android/jvm/androidDeviceTest/kotlin/$pkgDir/LimbCommonTestAndroidActuals.kt",
            ),
            pathsOf(CompanionInteropKind.AndroidKotlinActuals),
        )
    }

    @Test
    fun anExpectInCommonMainKeepsItsActualsInTheMainSourceSets() {
        fun pathsOf(kind: CompanionInteropKind): List<String> =
            resolveCompanionOutputPaths(mainOutput, mainCompanions.single { it.kind == kind })

        assertEquals(listOf("/proj/src/jvm/jvmMain/kotlin/$pkgDir/LimbJvmActuals.kt"), pathsOf(CompanionInteropKind.JvmKotlinActuals))
        assertEquals(listOf("/proj/src/android/jvm/androidMain/kotlin/$pkgDir/LimbAndroidActuals.kt"), pathsOf(CompanionInteropKind.AndroidKotlinActuals))
        assertEquals(listOf("/proj/src/native/nativeMain/kotlin/$pkgDir/LimbNativeActuals.kt"), pathsOf(CompanionInteropKind.NativeKotlinActuals))
    }

    @Test
    fun theJniBridgeAndTheCFunctionsOfAModulesInlineTestsHaveNamesOfTheirOwn() {
        fun jniObject(companions: List<CompanionInteropFile>): String =
            Regex("""private object (\w+JniBridge)""")
                .find(companions.single { it.kind == CompanionInteropKind.JvmKotlinActuals }.content)!!
                .groupValues[1]

        fun wrapperFunctions(companions: List<CompanionInteropFile>): Set<String> =
            Regex("""\b(probe\w+)\(""")
                .findAll(companions.single { it.kind == CompanionInteropKind.CHeader }.content)
                .map { it.groupValues[1] }
                .toSet()

        // The main and test classes meet on the test runtime's class path: one name would hide the other.
        assertNotEquals(jniObject(mainCompanions), jniObject(testCompanions))
        assertEquals(setOf("probeLimbLimbsLessThan"), wrapperFunctions(mainCompanions))
        assertEquals(1, wrapperFunctions(testCompanions).size)
        assertEquals(emptySet(), wrapperFunctions(mainCompanions) intersect wrapperFunctions(testCompanions))
    }
}
