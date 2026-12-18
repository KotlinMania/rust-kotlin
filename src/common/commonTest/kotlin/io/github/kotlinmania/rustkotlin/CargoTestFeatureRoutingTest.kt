package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.gen.Visit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CargoTestFeatureRoutingTest {
    private val manifest =
        """
        [package]
        name = "sample"
        autotests = false

        [[test]]
        name = "either"
        path = "tests/either.rs"

        [[test]]
        name = "nested"
        path = "tests/nested.rs"
        required-features = ["client", "http2"]

        [[test]]
        name = "bsd"
        path = "tests/bsd.rs"
        """.trimIndent()

    private val sources =
        mapOf(
            "/crate/Cargo.toml" to manifest,
            // rustls-webpki 0.103.17 tests/better_tls.rs: a crate-level gate on either of two features.
            "/crate/tests/either.rs" to
                """
                #![cfg(any(feature = "ring", feature = "aws-lc-rs"))]
                #[test]
                fn verifies() {}
                """.trimIndent(),
            // hyper-util 0.1.22 tests/legacy_client_http2.rs: a test gated on one more feature than its file.
            "/crate/tests/nested.rs" to
                """
                #![cfg(all(feature = "client", feature = "http2"))]
                #[test]
                fn alpn() {}

                #[cfg(feature = "server")]
                #[test]
                fn upgrade() {}

                #[cfg(target_os = "freebsd")]
                #[test]
                fn kqueue() {}
                """.trimIndent(),
            // mio 1.2.5 tests/aio.rs: a crate-level gate no supported target satisfies.
            "/crate/tests/bsd.rs" to
                """
                #![cfg(target_os = "freebsd")]
                #[test]
                fn aio() {}
                """.trimIndent(),
        )

    private fun plans(): Map<String, CargoIntegrationTestHarnessPlan> {
        val inputs = sources.keys.filter { it.endsWith(".rs") }
        return discoverCargoIntegrationTestHarnesses(inputs, sources::get).associate { harness ->
            harness.target.name to planCargoIntegrationTestHarness(harness, CfgTargetProfile(), emptyMap(), true, sources::get)
        }
    }

    @Test
    fun aTestCrateGatedOnEitherOfTwoFeaturesIsPlannedIntoTheirCombinedSourceSet() {
        val either = plans().getValue("either")

        val variant = either.variants.single()
        val partition = assertIs<CfgSourcePartition.Feature>(variant.partition)
        assertEquals("src/features/ring-or-aws-lc-rs/ringOrAwsLcRsTest", partition.testRoot)
        assertEquals(setOf("verifies"), tests(variant))
        assertEquals(emptyList(), either.omissions)
    }

    @Test
    fun aTestGatedOnAFurtherFeatureIsPlannedIntoTheSourceSetForThatCombination() {
        val nested = plans().getValue("nested")

        val testsByRoot = nested.variants.associate { it.partition.testRoot to tests(it) }
        assertEquals(setOf("alpn"), testsByRoot["src/features/http2/http2Test"])
        assertEquals(setOf("upgrade"), testsByRoot["src/features/server/serverTest"])
        val server = nested.variants.single { it.partition.testRoot == "src/features/server/serverTest" }
        assertEquals(setOf("client", "http2", "server"), assertIs<CfgSourcePartition.Feature>(server.partition).requiredFeatures)
    }

    @Test
    fun whatThePlanLeavesOutIsNamedWithThePredicateThatExcludedIt() {
        val plans = plans()

        val kqueue = plans.getValue("nested").omissions.single()
        assertTrue(kqueue.startsWith("test kqueue:"), kqueue)
        assertTrue("freebsd" in kqueue, kqueue)

        val bsd = plans.getValue("bsd")
        assertEquals(emptyList(), bsd.variants)
        val wholeFile = bsd.omissions.single()
        assertTrue("no supported target satisfies" in wholeFile, wholeFile)
        assertTrue("freebsd" in wholeFile, wholeFile)
    }

    private fun tests(variant: CargoIntegrationTestVariant): Set<String> =
        buildSet {
            object : Visit() {
                override fun visitItemFn(i: Item.Fn) {
                    if (i.attrs.any { it.path().isIdent("test") }) add(i.sig.ident.toString())
                }
            }.visitFile(variant.recognized.file)
        }
}
