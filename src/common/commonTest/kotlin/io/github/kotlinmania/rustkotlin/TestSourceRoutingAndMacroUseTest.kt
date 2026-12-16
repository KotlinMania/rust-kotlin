package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Item
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TestSourceRoutingAndMacroUseTest {
    /** A crate published without its tests: `autotests = false` and no `[[test]]`, with the tests folder restored. */
    private val sources =
        mapOf(
            "/proj/gradle.properties" to
                """
                project.group=io.github.kotlinmania
                project.namespace=io.github.kotlinmania.sample
                """.trimIndent(),
            "/proj/tmp/sample/Cargo.toml" to
                """
                [package]
                name = "sample"
                autotests = false

                [lib]
                name = "sample"
                path = "src/lib.rs"
                """.trimIndent(),
            "/proj/tmp/sample/src/lib.rs" to "pub fn answer() -> u32 { 42 }",
            // rustls-webpki 0.103.17 tests/better_tls.rs
            "/proj/tmp/sample/tests/either.rs" to
                """
                #![cfg(any(feature = "ring", feature = "aws-lc-rs"))]

                #[test]
                fn verifies() {
                    assert_eq!(1, 1);
                }

                #[cfg(feature = "alloc")]
                #[test]
                fn needs_alloc() {}
                """.trimIndent(),
            // mio 1.2.5 tests/aio.rs
            "/proj/tmp/sample/tests/bsd.rs" to
                """
                #![cfg(target_os = "freebsd")]

                #[test]
                fn aio() {}
                """.trimIndent(),
            // hyper 1.13.1 tests/integration.rs: only invocations of a macro its support module defines.
            "/proj/tmp/sample/tests/generated.rs" to
                """
                #[macro_use]
                mod support;

                t! { get_one }
                t! { get_two }
                """.trimIndent(),
            "/proj/tmp/sample/tests/support/mod.rs" to
                """
                macro_rules! t {
                    (${'$'}name:ident) => (
                        #[test]
                        fn ${'$'}name() {
                            assert_eq!(1, 1);
                        }
                    );
                }
                """.trimIndent(),
            // No definition of `missing!` exists anywhere.
            "/proj/tmp/sample/tests/unexpandable.rs" to "missing! { one }",
        )

    private val directories =
        setOf(
            "/proj",
            "/proj/src/common/commonMain/kotlin",
            "/proj/tmp",
            "/proj/tmp/sample",
            "/proj/tmp/sample/src",
            "/proj/tmp/sample/tests",
            "/proj/tmp/sample/tests/support",
        )

    private class MapNavigator(
        private val files: Map<String, String>,
    ) : CrateFileTreeNavigator<String>() {
        override fun parentOf(node: String): String? = node.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }

        override fun childNamed(dir: String, name: String): String = "$dir/$name"

        override fun childrenOf(dir: String): List<String> = files.keys.filter { it.substringBeforeLast('/', "") == dir }

        override fun nameOf(node: String): String = node.substringAfterLast('/')

        override fun pathKey(node: String): String = node

        override fun isDirectory(node: String): Boolean = files.keys.any { it.startsWith("$node/") }

        override fun isRegularFile(node: String): Boolean = node in files

        override fun canonicalize(node: String): String = node

        override fun readText(file: String): String = files.getValue(file)
    }

    private fun runProject(): Pair<Map<String, String>, List<String>> {
        val written = linkedMapOf<String, String>()
        val reported = mutableListOf<String>()
        val navigator = MapNavigator(sources)
        runSingleFileCommand(
            args = arrayOf("-r", "-o", "/proj", "/proj/tmp/sample/src", "/proj/tmp/sample/tests"),
            read = { path -> requireNotNull(sources[path]) { "missing $path" } },
            readExistingOrNull = sources::get,
            write = { path, text -> written[path] = text },
            writeForce = { path, text -> written[path] = text },
            exists = { it in sources || it in written },
            isDirectory = { it in directories },
            listKtFilesInDir = { emptyList() },
            deleteKt = {},
            collectRustFiles = { roots ->
                roots.flatMap { root ->
                    val prefix = "${root.trimEnd('/')}/"
                    sources.keys.filter { it.endsWith(".rs") && (it == root || it.startsWith(prefix)) }.sorted()
                }
            },
            report = { reported += it },
            resolveRustKotlinProperties = {
                RustKotlinProperties(projectGroup = "io.github.kotlinmania", projectNamespace = "io.github.kotlinmania.sample")
            },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { path -> path?.let(navigator::discoverMacroSourcesForFile).orEmpty() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateExportSources = { emptyList() },
            resolveCrateRawAbiMetadata = { _, _, _, _ -> CrateRawAbiMetadata() },
        )
        return written to reported
    }

    @Test
    fun aTestFileGatedOnEitherOfTwoFeaturesIsWrittenToTheirCombinedSourceSet() {
        val (written, _) = runProject()

        val either = written.entries.single { "/either/" in it.key }
        assertTrue("/proj/src/features/ring-or-aws-lc-rs/ringOrAwsLcRsTest/kotlin/" in either.key, either.key)
        assertTrue("fun verifies()" in either.value, either.value)
    }

    @Test
    fun aTestFileThatOnlyInvokesAMacroOfItsMacroUseModuleIsWrittenExpanded() {
        val (written, reported) = runProject()

        val generated = written.entries.single { "/generated/" in it.key }
        assertTrue("fun getOne()" in generated.value, generated.value)
        assertTrue("fun getTwo()" in generated.value, generated.value)
        assertTrue(reported.none { "generated.rs" in it && it.startsWith("SKIP") }, reported.joinToString("\n"))
    }

    @Test
    fun aTestFileThatWritesNothingIsNamedWithWhatExcludedIt() {
        val (written, reported) = runProject()

        assertTrue(written.keys.none { "/bsd/" in it || "/unexpandable/" in it }, written.keys.joinToString("\n"))
        val bsd = reported.single { it.startsWith("SKIP /proj/tmp/sample/tests/bsd.rs") }
        assertTrue("no supported target satisfies" in bsd && "freebsd" in bsd, bsd)
        val unexpandable = reported.single { it.startsWith("SKIP /proj/tmp/sample/tests/unexpandable.rs") }
        assertTrue("missing!" in unexpandable, unexpandable)

        val either = written.entries.single { "/either/" in it.key }
        assertTrue("fun needsAlloc()" !in either.value, either.value)
        val needsAlloc = reported.single { it.startsWith("SKIP /proj/tmp/sample/tests/either.rs: test needs_alloc:") }
        assertTrue("alloc" in needsAlloc && "ringOrAwsLcRsTest" in needsAlloc, needsAlloc)
    }

    @Test
    fun macroUseModulesOfTheFileItselfAreMacroSourcesWhereverTheFileDeclaresItsModules() {
        val files =
            mapOf(
                "/crate/Cargo.toml" to "[package]\nname = \"sample\"",
                "/crate/tests/integration.rs" to "#[macro_use]\nmod support;\nt! { one }",
                "/crate/tests/support/mod.rs" to "macro_rules! t { (${'$'}n:ident) => ( fn ${'$'}n() {} ); }",
                "/crate/src/lib.rs" to "mod outer;",
                "/crate/src/outer.rs" to "#[macro_use]\nmod inner;\nu! { two }",
                "/crate/src/outer/inner.rs" to "macro_rules! u { (${'$'}n:ident) => ( fn ${'$'}n() {} ); }",
            )
        val navigator = MapNavigator(files)

        val crateRoot = navigator.discoverMacroSourcesForFile("/crate/tests/integration.rs")
        assertEquals(listOf(files.getValue("/crate/tests/support/mod.rs")), crateRoot)
        val expanded = expandFileMacroRules(recognizeRust(files.getValue("/crate/tests/integration.rs")).file, crateRoot).file
        assertEquals(listOf("one"), expanded.items.filterIsInstance<Item.Fn>().map { it.sig.ident.toString() })

        val module = navigator.discoverMacroSourcesForFile("/crate/src/outer.rs")
        assertEquals(listOf(files.getValue("/crate/src/outer/inner.rs")), module)
    }

    @Test
    fun aMacroUseModuleInsideAMacroUseModuleIsLookedForInItsOwnDirectory() {
        val files =
            mapOf(
                "/crate/src/lib.rs" to "#[macro_use]\nmod polyfill;",
                "/crate/src/polyfill.rs" to "#[macro_use]\nmod cold_error;",
                "/crate/src/polyfill/cold_error.rs" to "macro_rules! cold { (${'$'}n:ident) => ( pub struct ${'$'}n; ); }",
            )
        val sources = MapNavigator(files).discoverMacroSourcesForFile("/crate/src/lib.rs")
        assertTrue(files.getValue("/crate/src/polyfill/cold_error.rs") in sources, sources.joinToString("\n"))
    }
}
