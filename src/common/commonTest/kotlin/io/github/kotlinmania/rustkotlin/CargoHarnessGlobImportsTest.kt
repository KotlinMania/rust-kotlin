package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Item
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CargoHarnessGlobImportsTest {
    /** The shape of h2 0.4.21 tests/h2-support: a prelude that re-exports its own modules, another crate's items and all of h2. */
    private val support =
        CrateRawAbiMetadata(
            symbolSubpackages =
                mapOf(
                    "Mock" to listOf("frames"),
                    "headers" to listOf("frames"),
                    "idleMs" to listOf("mock"),
                    "MAGIC_PREFACE" to listOf("prelude"),
                ),
            subpackageRawLeafNames = mapOf("frames" to "frames", "mock" to "mock", "prelude" to "prelude"),
            externallyVisibleUseReexports =
                mapOf(
                    "prelude.frames" to listOf("crate", "frames"),
                    "prelude.mock" to listOf("crate", "mock"),
                    "prelude.idle_ms" to listOf("crate", "mock", "idle_ms"),
                    "prelude.client" to listOf("h2", "client"),
                    "prelude.mock_io" to listOf("tokio_test", "io"),
                    "prelude.HeaderMap" to listOf("http", "HeaderMap"),
                ),
            pubUseGlobs = mapOf("prelude" to listOf(listOf("h2"))),
        )

    private val h2 =
        CrateRawAbiMetadata(
            symbolSubpackages = mapOf("Reason" to listOf("frame.reason"), "Connection" to listOf("client")),
            subpackageRawLeafNames = mapOf("client" to "client", "frame" to "frame", "frame.reason" to "reason"),
            externallyVisibleUseReexports =
                mapOf(
                    "Reason" to listOf("crate", "frame", "Reason"),
                    "frame.Reason" to listOf("crate", "frame", "reason", "Reason"),
                ),
        )

    private val crates = CargoHarnessLocalCrates(mapOf("h2_support" to support, "h2" to h2))

    private fun uses(source: String): Set<String> {
        val leaves = mutableListOf<UseLeaf>()
        expandLocalCrateGlobImports(recognizeRust(source).file, crates)
            .items
            .filterIsInstance<Item.Use>()
            .forEach { collectUseLeaves(it.tree, emptyList(), leaves) }
        return leaves.mapTo(linkedSetOf()) { leaf -> leaf.segments.joinToString("::") + leaf.alias?.let { " as $it" }.orEmpty() }
    }

    @Test
    fun eachNameAGlobImportBringsInIsImportedFromThePathThatDeclaresIt() {
        val source =
            """
            use h2_support::prelude::*;

            #[test]
            fn ping() {
                let (io, mut mock) = mock::new();
                let _frame = frames::headers(1);
                let _conn = client::handshake(io);
                let _reason = Reason::NO_ERROR;
                let _map = HeaderMap::new();
                let _builder = mock_io::Builder::new();
                idle_ms(1);
                assert_eq!(MAGIC_PREFACE.len(), 24);
            }
            """.trimIndent()

        assertEquals(
            setOf(
                "h2_support::prelude::*",
                // its own modules, re-exported by name
                "h2_support::mock",
                "h2_support::frames",
                // an item re-exported from one of them
                "h2_support::mock::idle_ms",
                // declared in the prelude itself
                "h2_support::prelude::MAGIC_PREFACE",
                // re-exported by name from another crate of the project, and from a crate outside it, one under a new name
                "h2::client",
                "http::HeaderMap",
                "tokio_test::io as mock_io",
                // reached through `pub use h2::*`, and declared two re-exports further in
                "h2::frame::reason::Reason",
            ),
            uses(source),
        )
    }

    @Test
    fun aNameTheModuleDeclaresOrImportsItselfIsLeftToThatDeclaration() {
        val source =
            """
            use h2_support::prelude::*;
            use other::frames;
            use elsewhere::Reason as Why;

            fn idle_ms(_: u64) {}

            #[test]
            fn ping() {
                let _frame = frames::headers(1);
                idle_ms(1);
                let _why = Why::NO_ERROR;
                let io = unknown::thing();
                let _conn = io;
            }
            """.trimIndent()

        assertEquals(setOf("h2_support::prelude::*", "other::frames", "elsewhere::Reason as Why"), uses(source))
    }

    @Test
    fun aGlobImportIsExpandedInTheModuleThatHoldsIt() {
        val source =
            """
            mod inner {
                use h2_support::prelude::*;

                pub fn build() -> u32 {
                    frames::headers(1)
                }
            }

            #[test]
            fn ping() {
                let _frame = frames::headers(1);
            }
            """.trimIndent()

        val expanded = expandLocalCrateGlobImports(recognizeRust(source).file, crates)

        assertTrue(expanded.items.none { it is Item.Use }, "the root module holds no glob import")
        val inner = expanded.items.filterIsInstance<Item.Mod>().single()
        val leaves = mutableListOf<UseLeaf>()
        (inner.content as io.github.kotlinmania.syn.ModContent.Inline)
            .items
            .filterIsInstance<Item.Use>()
            .forEach { collectUseLeaves(it.tree, emptyList(), leaves) }
        assertEquals(setOf("h2_support::frames", "h2_support::prelude::*"), leaves.mapTo(hashSetOf()) { it.segments.joinToString("::") })
    }

    @Test
    fun aTestTargetOfAPackageNestedInTheCrateResolvesTheProjectLibrariesItNames() {
        val sources =
            mapOf(
                "/proj/tmp/sample/Cargo.toml" to "[package]\nname = \"sample\"\nautotests = false",
                "/proj/tmp/sample/src/lib.rs" to "pub struct Codec;\nimpl Codec {\n    pub fn new() -> Self {\n        Codec\n    }\n}",
                "/proj/tmp/sample/tests/support/Cargo.toml" to
                    "[package]\nname = \"sample-support\"\n\n[dependencies]\nsample = { path = \"../..\" }",
                "/proj/tmp/sample/tests/support/src/lib.rs" to "pub mod frames;\npub mod prelude;",
                "/proj/tmp/sample/tests/support/src/frames.rs" to "pub fn headers(id: u32) -> u32 {\n    id\n}",
                "/proj/tmp/sample/tests/support/src/prelude.rs" to "pub use super::frames;\npub use sample::*;",
                "/proj/tmp/sample/tests/suite/Cargo.toml" to
                    "[package]\nname = \"suite\"\n\n[dev-dependencies]\nsample-support = { path = \"../support\" }",
                "/proj/tmp/sample/tests/suite/tests/ping.rs" to
                    """
                    use sample_support::prelude::*;

                    #[test]
                    fn ping() {
                        let _frame = frames::headers(1);
                        let _codec = Codec::new();
                    }
                    """.trimIndent(),
            )
        val dirs =
            setOf(
                "/proj",
                "/proj/src/common/commonMain/kotlin",
                "/proj/tmp",
                "/proj/tmp/sample",
                "/proj/tmp/sample/src",
                "/proj/tmp/sample/tests",
                "/proj/tmp/sample/tests/support",
                "/proj/tmp/sample/tests/support/src",
                "/proj/tmp/sample/tests/suite",
                "/proj/tmp/sample/tests/suite/tests",
            )
        val props = RustKotlinProperties(projectGroup = "io.github.kotlinmania", projectNamespace = "io.github.kotlinmania.sample")
        val written = linkedMapOf<String, String>()
        runSingleFileCommand(
            args = arrayOf("-r", "-o", "/proj", "/proj/tmp/sample/src", "/proj/tmp/sample/tests"),
            read = { path -> requireNotNull(sources[path]) { "missing $path" } },
            readExistingOrNull = sources::get,
            write = { path, text -> written[path] = text },
            writeForce = { path, text -> written[path] = text },
            exists = { it in sources || it in written },
            isDirectory = { it in dirs },
            listKtFilesInDir = { emptyList() },
            deleteKt = {},
            collectRustFiles = { roots ->
                roots.flatMap { root ->
                    val prefix = "${root.trimEnd('/')}/"
                    sources.keys.filter { it.endsWith(".rs") && (it == root || it.startsWith(prefix)) }.sorted()
                }
            },
            report = {},
            resolveRustKotlinProperties = { props },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { emptyList() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateExportSources = { emptyList() },
            resolveCrateRawAbiMetadata = { _, root, _, _ ->
                when (root) {
                    "/proj/tmp/sample/src" -> CrateRawAbiMetadata(symbolSubpackages = mapOf("Codec" to listOf("")))
                    "/proj/tmp/sample/tests/support/src" ->
                        CrateRawAbiMetadata(
                            symbolSubpackages = mapOf("headers" to listOf("frames")),
                            subpackageRawLeafNames = mapOf("frames" to "frames", "prelude" to "prelude"),
                            externallyVisibleUseReexports = mapOf("prelude.frames" to listOf("crate", "frames")),
                            pubUseGlobs = mapOf("prelude" to listOf(listOf("sample"))),
                        )
                    else -> CrateRawAbiMetadata()
                }
            },
        )

        val suite =
            written.entries.singleOrNull { it.key.endsWith("/PingTests.kt") }
                ?: error("Expected PingTests.kt to be emitted; wrote: ${written.keys}")
        assertEquals(
            "/proj/src/common/commonTest/kotlin/io/github/kotlinmania/sample/suite/tests/ping/PingTests.kt",
            suite.key,
        )
        assertTrue("package io.github.kotlinmania.sample.suite.tests.ping" in suite.value, suite.value)
        assertTrue("import io.github.kotlinmania.sample.support.src.frames.headers" in suite.value, suite.value)
        assertTrue("import io.github.kotlinmania.sample.Codec" in suite.value, suite.value)
    }
}
