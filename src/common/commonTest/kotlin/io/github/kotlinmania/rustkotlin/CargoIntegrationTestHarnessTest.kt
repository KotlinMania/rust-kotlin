package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.gen.Visit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CargoIntegrationTestHarnessTest {
    @Test
    fun fullBatchPreservesMixedWasmFeatureGuardsAndExcludesWebFromHostOnlyTests() {
        val sources =
            mapOf(
                "/crate/Cargo.toml" to
                    """
                    [package]
                    name = "sample"
                    autotests = false

                    [[test]]
                    name = "normal"
                    path = "tests/normal.rs"

                    [[test]]
                    name = "custom"
                    path = "tests/custom.rs"
                    """.trimIndent(),
                "/crate/tests/normal.rs" to
                    """
                    #![cfg(not(all(target_arch = "wasm32", target_os = "unknown", feature = "custom", not(feature = "js"))))]
                    mod common;
                    """.trimIndent(),
                "/crate/tests/custom.rs" to
                    """
                    #![cfg(all(target_arch = "wasm32", target_os = "unknown", feature = "custom", not(feature = "js")))]
                    #[test]
                    fn replacement() {}
                    mod common;
                    """.trimIndent(),
                "/crate/tests/common/mod.rs" to
                    """
                    #[test]
                    fn everywhere() {}

                    #[test]
                    #[cfg(not(target_arch = "wasm32"))]
                    fn host_only() {}

                    #[test]
                    #[cfg(not(feature = "custom"))]
                    fn default_only() {}
                    """.trimIndent(),
            )
        val inputs = sources.keys.filter { it.endsWith(".rs") }
        val plans =
            discoverCargoIntegrationTestHarnesses(inputs, sources::get).associate { harness ->
                harness.target.name to planCargoIntegrationTestHarness(harness, CfgTargetProfile(), emptyMap(), true, sources::get)
            }

        val custom = plans.getValue("custom").variants.single()
        val customPartition = assertIs<CfgSourcePartition.Feature>(custom.partition)
        assertEquals(setOf("custom"), customPartition.requiredFeatures)
        assertEquals(setOf("js"), customPartition.disabledFeatures)
        assertEquals("unknown", custom.profile.targetOs)
        assertEquals(setOf("everywhere", "replacement"), tests(custom))

        val normal = plans.getValue("normal").variants
        val webFallback = normal.single { it.partition.testRoot == "src/features/without-custom/webTest" }
        assertEquals(setOf("custom"), assertIs<CfgSourcePartition.FeatureFallback>(webFallback.partition).disabledFeatures)
        assertEquals(setOf("everywhere", "default_only"), tests(webFallback))
        val webFeature = normal.single { it.partition.testRoot == "src/features/js/webTest" }
        assertEquals(setOf("custom", "js"), assertIs<CfgSourcePartition.Feature>(webFeature.partition).requiredFeatures)
        assertEquals(setOf("everywhere"), tests(webFeature))
        assertFalse(normal.any { it.partition.testRoot == "src/js/webTest" })
        val hostOnly = normal.filter { "host_only" in tests(it) }.map { it.partition.testRoot }.toSet()
        assertEquals(
            setOf(
                "src/native/nativeTest",
                "src/jvm/jvmTest",
                "src/android/jvm/androidHostTest",
                "src/android/jvm/androidDeviceTest",
            ),
            hostOnly,
        )
        assertTrue(normal.any { it.partition.testRoot == "src/js/wasm/wasmWasiTest" && "everywhere" in tests(it) })
    }

    private fun tests(variant: CargoIntegrationTestVariant): Set<String> =
        buildSet {
            object : Visit() {
                override fun visitItemFn(i: Item.Fn) {
                    if (i.attrs.any { it.path().lastCleanIdent() == "test" }) add(i.sig.ident.toString())
                    super.visitItemFn(i)
                }
            }.visitFile(variant.recognized.file)
        }
}
