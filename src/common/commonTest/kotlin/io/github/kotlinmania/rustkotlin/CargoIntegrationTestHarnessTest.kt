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

    @Test
    fun macroGeneratedIntegrationTestsAreNotDroppedAcrossCliShapesAndImportCrateSymbolsNotCoreError() {
        val sources =
            mapOf(
                "/proj/gradle.properties" to
                    """
                    project.group=io.github.kotlinmania
                    project.namespace=io.github.kotlinmania.httparse
                    crate.core=io.github.kotlinmania.rustlang.core
                    """.trimIndent(),
                "/proj/tmp/httparse/Cargo.toml" to
                    """
                    [package]
                    name = "httparse"
                    autotests = false

                    [lib]
                    name = "httparse"
                    path = "src/lib.rs"

                    [[test]]
                    name = "uri"
                    path = "tests/uri.rs"
                    """.trimIndent(),
                "/proj/tmp/httparse/src/lib.rs" to
                    """
                    pub enum Error { Token }
                    pub struct Request;
                    impl Request { pub fn new() -> Self { Request } }
                    pub enum Status<T> { Complete(T) }
                    pub const EMPTY_HEADER: u8 = 0;
                    """.trimIndent(),
                "/proj/tmp/httparse/tests/uri.rs" to
                    """
                    use httparse::{Error, Request, Status, EMPTY_HEADER};

                    macro_rules! req {
                        (${'$'}name:ident) => (
                            #[test]
                            fn ${'$'}name() {
                                let _ = EMPTY_HEADER;
                                let _ = Request::new();
                                let _ = Status::Complete(1usize);
                                assert!(matches!(Error::Token, Error::Token));
                            }
                        );
                    }

                    req! { urltest_001 }
                    req! { urltest_002 }
                    """.trimIndent(),
            )
        val dirs =
            setOf(
                "/proj",
                "/proj/src/common/commonMain/kotlin",
                "/proj/tmp",
                "/proj/tmp/httparse",
                "/proj/tmp/httparse/src",
                "/proj/tmp/httparse/tests",
            )
        val props =
            RustKotlinProperties(
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.httparse",
                crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            )

        fun runCli(vararg args: String): Map<String, String> {
            val written = linkedMapOf<String, String>()
            runSingleFileCommand(
                args = arrayOf(*args),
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
                    if (root == "/proj/tmp/httparse/src") {
                        CrateRawAbiMetadata(
                            symbolSubpackages =
                                mapOf(
                                    "Error" to listOf(""),
                                    "Request" to listOf(""),
                                    "Status" to listOf(""),
                                    "EMPTY_HEADER" to listOf(""),
                                ),
                        )
                    } else {
                        CrateRawAbiMetadata(symbolSubpackages = mapOf("NUM" to listOf("")))
                    }
                },
            )
            return written
        }

        val testPaths =
            listOf(
                runCli("-r", "-o", "/proj", "/proj/tmp/httparse/tests"),
                runCli("-r", "-o", "/proj", "/proj/tmp/httparse/src", "/proj/tmp/httparse/tests"),
                runCli("-r", "-o", "/proj", "/proj/tmp/httparse/src", "/proj/tmp/httparse/tests/uri.rs"),
            )
        for (written in testPaths) {
            val uriTest =
                written.entries.singleOrNull { it.key.endsWith("/UriTests.kt") }?.value
                    ?: error("Expected UriTests.kt to be emitted; wrote: ${written.keys}")
            assertTrue("fun urltest001()" in uriTest, uriTest)
            assertTrue("fun urltest002()" in uriTest, uriTest)
            assertTrue("import io.github.kotlinmania.httparse.Error" in uriTest, uriTest)
            assertTrue("import io.github.kotlinmania.httparse.Request" in uriTest, uriTest)
            assertFalse("io.github.kotlinmania.rustlang.core.error.Error" in uriTest, uriTest)
            assertFalse("io.github.kotlinmania.rustlang.core.error.Request" in uriTest, uriTest)
        }
    }

    @Test
    fun standaloneTestImportOfOwnCrateDoesNotHijackToCoreError() {
        val source =
            """
            use httparse::{Error, Request, Status, EMPTY_HEADER};

            #[test]
            fn parses_ok() {
                let err: Result<Status<usize>, Error> = Err(Error::Token);
                let _ = EMPTY_HEADER;
                let _ = Request::new();
                assert_eq!(err, Err(Error::Token));
            }
            """.trimIndent()
        val header =
            FileHeaderContext(
                packageName = "io.github.kotlinmania.httparse",
                projectNamespace = "io.github.kotlinmania.httparse",
                selfCrateAliases = setOf("httparse"),
                crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                crateSymbolSubpackages = mapOf("NUM_OF_HEADERS" to listOf("")),
                externalCrateSymbolPackages =
                    mapOf(
                        "core" to
                            mapOf(
                                "Error" to listOf("io.github.kotlinmania.rustlang.core.error"),
                                "Request" to listOf("io.github.kotlinmania.rustlang.core.error"),
                            ),
                    ),
                portLintDirective = "tests",
                testClassName = "UriTests",
            )
        val emitted = renderSingleKotlinFile(source, header).text
        assertFalse("io.github.kotlinmania.rustlang.core.error.Error" in emitted, emitted)
        assertFalse("io.github.kotlinmania.rustlang.core.error.Request" in emitted, emitted)
    }

    @Test
    fun externalTestMacroHarnessIsNotDropped() {
        val sources =
            mapOf(
                "/crate/Cargo.toml" to
                    """
                    [package]
                    name = "sample"
                    autotests = false

                    [[test]]
                    name = "props"
                    path = "tests/props.rs"
                    """.trimIndent(),
                "/crate/tests/props.rs" to
                    """
                    proptest! {
                        #[test]
                        fn roundtrip(x in 0u32..10) {
                            let _ = x;
                        }
                    }
                    """.trimIndent(),
            )
        val harness = discoverCargoIntegrationTestHarnesses(listOf("/crate/tests/props.rs"), sources::get).single()
        val plan = planCargoIntegrationTestHarness(harness, CfgTargetProfile(), emptyMap(), true, sources::get)
        assertEquals(1, plan.variants.size)
        assertEquals(CfgSourcePartition.Core, plan.variants.single().partition)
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
