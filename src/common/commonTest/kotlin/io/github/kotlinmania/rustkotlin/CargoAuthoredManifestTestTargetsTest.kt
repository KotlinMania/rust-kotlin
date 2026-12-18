package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.gen.Visit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CargoAuthoredManifestTestTargetsTest {
    /** What `cargo package` writes as `Cargo.toml` for a crate whose archive leaves the tests folder out. */
    private val published =
        """
        [package]
        name = "sample"
        autolib = false
        autotests = false

        [lib]
        name = "sample"
        path = "src/lib.rs"
        """.trimIndent()

    private fun harnesses(sources: Map<String, String>): List<CargoIntegrationTestHarness> =
        discoverCargoIntegrationTestHarnesses(sources.keys.filter { it.endsWith(".rs") }, sources::get)

    @Test
    fun eachFileInTestsIsATargetOfAnAuthoredManifestThatDeclaresNone() {
        // mio 1.2.5 and rustls-webpki 0.103.17: the archive ships no tests, and the authored manifest lists none.
        val sources =
            mapOf(
                "/crate/Cargo.toml" to published,
                "/crate/Cargo.toml.orig" to "[package]\nname = \"sample\"",
                "/crate/src/lib.rs" to "",
                "/crate/tests/alpha.rs" to "mod common;\n#[test]\nfn one() {}",
                "/crate/tests/beta/main.rs" to "mod helper;\n#[test]\nfn two() {}",
                "/crate/tests/beta/helper.rs" to "pub fn help() {}",
                "/crate/tests/common/mod.rs" to "pub fn shared() {}",
            )

        val byName = harnesses(sources).associate { it.target.name to it.entryPath }

        assertEquals(mapOf("alpha" to "/crate/tests/alpha.rs", "beta" to "/crate/tests/beta/main.rs"), byName)
    }

    @Test
    fun thePublishedManifestAloneGivesAFileItDoesNotListNoTarget() {
        val sources =
            mapOf(
                "/crate/Cargo.toml" to published,
                "/crate/src/lib.rs" to "",
                "/crate/tests/alpha.rs" to "#[test]\nfn one() {}",
            )

        assertEquals(emptyList(), harnesses(sources))
    }

    @Test
    fun aManifestThatWasNeverPackagedIsTheAuthorsOwn() {
        // h2 0.4.21 tests/h2-tests: a package nested in the crate that is never packaged, so it has no `Cargo.toml.orig`.
        val sources =
            mapOf(
                "/crate/Cargo.toml" to published,
                "/crate/Cargo.toml.orig" to "[package]\nname = \"sample\"",
                "/crate/src/lib.rs" to "",
                "/crate/tests/member/Cargo.toml" to "[package]\nname = \"member\"\npublish = false",
                "/crate/tests/member/tests/server.rs" to "#[test]\nfn serves() {}",
            )

        val harness = harnesses(sources).single()

        assertEquals("server", harness.target.name)
        assertEquals("/crate/tests/member", harness.manifestRoot)
        assertEquals("/crate/tests/member/tests/server.rs", harness.entryPath)
        assertEquals("/crate/tests/member/src", harness.librarySourceRoot)
    }

    @Test
    fun aTargetCanNameTheProjectLibrariesItsPackageReachesByPath() {
        // h2 0.4.21: tests/h2-tests depends on ../h2-support for its tests, and h2-support depends on h2 itself.
        val sources =
            mapOf(
                "/crate/Cargo.toml" to "[package]\nname = \"sample\"\nautotests = false\n\n[lib]\nname = \"sample\"\npath = \"src/lib.rs\"",
                "/crate/src/lib.rs" to "pub struct Codec;",
                "/crate/tests/support/Cargo.toml" to
                    """
                    [package]
                    name = "sample-support"

                    [dependencies]
                    sample = { path = "../.." }
                    elsewhere = { path = "../not-in-the-project" }
                    published = "1"
                    """.trimIndent(),
                "/crate/tests/support/src/lib.rs" to "pub mod prelude;",
                "/crate/tests/member/Cargo.toml" to
                    """
                    [package]
                    name = "member"

                    [dev-dependencies]
                    helpers = { package = "sample-support", path = "../support" }

                    [build-dependencies]
                    sample = { path = "../.." }
                    """.trimIndent(),
                "/crate/tests/member/tests/server.rs" to "use helpers::prelude::*;\n#[test]\nfn serves() {}",
            )

        val dependencies = harnesses(sources).single().pathDependencies

        assertEquals(
            listOf(
                CargoPathDependencyLibrary("helpers", "/crate/tests/support", "/crate/tests/support/src/lib.rs"),
                CargoPathDependencyLibrary("sample", "/crate", "/crate/src/lib.rs"),
            ),
            dependencies,
        )
    }

    @Test
    fun declaredTargetsKeepTheirSettingsAndClaimTheirFiles() {
        // hyper 1.13.1: seven declared targets that require `full`, and one test file no table names.
        val authored =
            """
            [package]
            name = "sample"

            [[test]]
            name = "client"
            path = "tests/client.rs"
            required-features = ["full"]

            [[test]]
            name = "renamed"
            path = "tests/other_name.rs"

            [[test]]
            name = "own_main"
            harness = false
            """.trimIndent()
        val sources =
            mapOf(
                "/crate/Cargo.toml" to published,
                "/crate/Cargo.toml.orig" to authored,
                "/crate/src/lib.rs" to "",
                "/crate/tests/client.rs" to "#[test]\nfn connects() {}",
                "/crate/tests/other_name.rs" to "#[test]\nfn named() {}",
                "/crate/tests/own_main.rs" to "fn main() {}",
                "/crate/tests/unlisted.rs" to "#[test]\nfn found() {}",
            )

        val byName = harnesses(sources).associate { it.target.name to it.target }

        assertEquals(setOf("client", "renamed", "unlisted"), byName.keys)
        assertEquals(setOf("full"), byName.getValue("client").requiredFeatures)
        assertEquals("tests/other_name.rs", byName.getValue("renamed").path)
        assertEquals(emptySet(), byName.getValue("unlisted").requiredFeatures)
    }

    @Test
    fun anAuthoredManifestThatTurnsAutotestsOffHasOnlyItsDeclaredTargets() {
        val authored =
            """
            [package]
            name = "sample"
            autotests = false

            [[test]]
            name = "listed"
            """.trimIndent()
        val sources =
            mapOf(
                "/crate/Cargo.toml" to published,
                "/crate/Cargo.toml.orig" to authored,
                "/crate/src/lib.rs" to "",
                "/crate/tests/listed.rs" to "#[test]\nfn one() {}",
                "/crate/tests/unlisted.rs" to "#[test]\nfn two() {}",
            )

        assertEquals(listOf("listed"), harnesses(sources).map { it.target.name })
    }

    @Test
    fun aTestGatedOnAFurtherFeatureInAnInferredTargetIsPlannedForThatCombination() {
        // rustls-webpki 0.103.17 tests/client_auth_revocation.rs: the file needs either provider, its tests need alloc.
        val sources =
            mapOf(
                "/crate/Cargo.toml" to published,
                "/crate/Cargo.toml.orig" to "[package]\nname = \"sample\"",
                "/crate/src/lib.rs" to "",
                "/crate/tests/revocation.rs" to
                    """
                    #![cfg(any(feature = "ring", feature = "aws-lc-rs"))]
                    #[test]
                    fn verifies() {}

                    #[cfg(feature = "alloc")]
                    #[test]
                    fn needs_alloc() {}
                    """.trimIndent(),
            )

        val harness = harnesses(sources).single()
        val plan = planCargoIntegrationTestHarness(harness, CfgTargetProfile(), emptyMap(), true, sources::get)

        assertEquals(emptyList(), plan.omissions)
        val testsByRoot = plan.variants.associate { it.partition.testRoot to tests(it) }
        assertEquals(setOf("verifies"), testsByRoot["src/features/ring-or-aws-lc-rs/ringOrAwsLcRsTest"])
        assertEquals(setOf("needs_alloc"), testsByRoot["src/features/alloc/allocTest"])
        val alloc = plan.variants.single { it.partition.testRoot == "src/features/alloc/allocTest" }
        assertEquals(setOf("ring-or-aws-lc-rs", "alloc"), assertIs<CfgSourcePartition.Feature>(alloc.partition).requiredFeatures)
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
