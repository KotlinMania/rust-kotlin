package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.github.kotlinmania.io.files.Path as KmPath

class CargoDependencyDiscoveryAndCatalogSyncTest {
    private fun deleteTree(path: KmPath) {
        if (!SystemFileSystem.exists(path)) return
        val meta = SystemFileSystem.metadataOrNull(path)
        if (meta?.isDirectory == true) {
            for (child in SystemFileSystem.list(path)) {
                deleteTree(child)
            }
        }
        SystemFileSystem.delete(path, mustExist = false)
    }

    private fun writeFile(path: KmPath, content: String) {
        path.parent?.let { SystemFileSystem.createDirectories(it, mustCreate = false) }
        SystemFileSystem.sink(path).buffered().use { it.writeString(content) }
    }

    @Test
    fun parsesAllCargoDependencySectionsPackageAliasesTargetTablesAndWorkspaceMembers() {
        val cargoToml =
            """
            [package]
            name = "demo-crate"
            version = "0.1.0"

            [workspace]
            members = [
                "sub_a",
                "sub_b",
            ]

            [workspace.dependencies]
            zeroize = "1.7"

            [dependencies]
            libm = { version = "0.2", optional = true }
            ttfp = { package = "owned_ttf_parser", version = "0.25" }
            local-helper = { path = "../local_helper" }

            [dependencies.constant_time_eq]
            version = "0.3"

            [dev-dependencies]
            blake3 = "1.5"
            rand-core = { package = "rand", version = "0.8" }

            [build-dependencies]
            cc = "1.0"

            [target.'cfg(unix)'.dependencies]
            libc = "0.2"

            [[bench]]
            name = "layout"
            harness = false
            """.trimIndent()

        val manifest = parseCargoTomlManifest(cargoToml)
        assertEquals("demo-crate", manifest.packageName)
        assertEquals(listOf("sub_a", "sub_b"), manifest.workspaceMemberPaths)
        val byAlias = manifest.dependencies.associateBy { it.rustAlias }
        assertFalse("name" in byAlias, "[[bench]] name must not be parsed as a dependency: $byAlias")
        assertFalse("harness" in byAlias, "[[bench]] harness must not be parsed as a dependency: $byAlias")
        assertEquals("libm", byAlias.getValue("libm").packageName)
        assertEquals(CargoDepSection.MAIN, byAlias.getValue("libm").section)
        assertEquals("owned_ttf_parser", byAlias.getValue("ttfp").packageName)
        assertEquals(CargoDepSection.MAIN, byAlias.getValue("ttfp").section)
        assertTrue(byAlias.getValue("local_helper").isLocalPathDep)
        assertEquals("constant_time_eq", byAlias.getValue("constant_time_eq").packageName)
        assertEquals("blake3", byAlias.getValue("blake3").packageName)
        assertEquals(CargoDepSection.DEV, byAlias.getValue("blake3").section)
        assertEquals("rand", byAlias.getValue("rand_core").packageName)
        assertEquals("cc", byAlias.getValue("cc").packageName)
        assertEquals(CargoDepSection.BUILD, byAlias.getValue("cc").section)
        assertEquals("libc", byAlias.getValue("libc").packageName)
        assertEquals(CargoDepSection.MAIN, byAlias.getValue("libc").section)
        assertEquals("zeroize", byAlias.getValue("zeroize").packageName)
        assertEquals(CargoDepSection.WORKSPACE, byAlias.getValue("zeroize").section)
    }

    @Test
    fun discoversSiblingWorkspaceAndMavenLocalArtifactsDynamicallyWithoutHardcodedLists() {
        val root = KmPath("build/test-scratch/cargo-discovery-test")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            val wsRoot = KmPath(root, "workspace")
            val m2Root = KmPath(root, "m2/io/github/kotlinmania")

            writeFile(
                KmPath(wsRoot, "libm-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=libm-kotlin
                project.version=0.2.16
                project.namespace=io.github.kotlinmania.libm
                """.trimIndent(),
            )
            writeFile(
                KmPath(wsRoot, "hmac-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=hmac-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.hmac
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(wsRoot, "blake3-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=blake3-kotlin
                project.version=0.1.2
                project.namespace=io.github.kotlinmania.blake3
                """.trimIndent(),
            )
            writeFile(
                KmPath(m2Root, "image-kotlin/maven-metadata-local.xml"),
                """
                <metadata>
                  <groupId>io.github.kotlinmania</groupId>
                  <artifactId>image-kotlin</artifactId>
                  <versioning>
                    <release>0.2.5</release>
                  </versioning>
                </metadata>
                """.trimIndent(),
            )

            val targetRepo = KmPath(wsRoot, "demo-kotlin")
            writeFile(
                KmPath(targetRepo, "gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=demo-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.demo
                """.trimIndent(),
            )
            writeFile(
                KmPath(targetRepo, "tmp/demo/Cargo.toml"),
                """
                [package]
                name = "demo"
                version = "0.1.0"

                [dependencies]
                libm = "0.2"
                img = { package = "image", version = "0.25" }
                ttfp = { package = "owned_ttf_parser", version = "0.25" }
                demo_internal = { path = "../internal" }

                [dev-dependencies]
                blake3 = "1.5"
                """.trimIndent(),
            )
            val srcFile = KmPath(targetRepo, "tmp/demo/src/math.rs")
            writeFile(srcFile, "pub fn f(x: f32) -> f32 { libm::floorf(x) }\n")

            val result =
                discoverCargoDependenciesFromDisk(
                    anchorPath = srcFile.toString(),
                    extraWorkspaceRoot = wsRoot.toString(),
                    mavenLocalRepoDir = m2Root.toString(),
                )

            assertEquals("io.github.kotlinmania.libm", result.crateNamespaces["libm"])
            assertEquals("io.github.kotlinmania.blake3", result.crateNamespaces["blake3"])
            assertEquals("io.github.kotlinmania.image", result.crateNamespaces["img"])
            assertEquals("0.2.16", result.resolvedCrates.getValue("libm").version)
            assertEquals("0.1.2", result.resolvedCrates.getValue("blake3").version)
            assertEquals("0.2.5", result.resolvedCrates.getValue("img").version)
            assertEquals(listOf("owned_ttf_parser"), result.missingCargoDeps.map { it.packageName })
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }

    @Test
    fun synchronizesExternalLibrariesIntoLibsVersionsTomlPerSourceSetAndHonorsManualMarker() {
        val initialToml =
            """
            [versions]
            kotlin = "2.4.21"
            rustLang = "0.3.0"

            [libraries]
            rust-lang-kotlin = { module = "io.github.kotlinmania:rust-lang-kotlin", version.ref = "rustLang" }

            [bundles]
            demo-commonMain = [
              "rust-lang-kotlin",
            ]
            demo-commonTest = [
            ]
            """.trimIndent() + "\n"
        val initialProps =
            """
            project.group=io.github.kotlinmania
            project.name=demo-kotlin
            project.namespace=io.github.kotlinmania.demo
            project.dependencies.commonMainBundle=demo-commonMain
            project.dependencies.commonTestBundle=demo-commonTest
            """.trimIndent() + "\n"

        val mainArts =
            listOf(
                DiscoveredKotlinCrateArtifact("rust_lang", "io.github.kotlinmania", "rust-lang-kotlin", "0.3.4", "io.github.kotlinmania.rustlang"),
                DiscoveredKotlinCrateArtifact("libm", "io.github.kotlinmania", "libm-kotlin", "0.2.16", "io.github.kotlinmania.libm"),
            )
        val testArts =
            listOf(
                DiscoveredKotlinCrateArtifact("blake3", "io.github.kotlinmania", "blake3-kotlin", "0.1.2", "io.github.kotlinmania.blake3"),
                DiscoveredKotlinCrateArtifact("libm", "io.github.kotlinmania", "libm-kotlin", "0.2.16", "io.github.kotlinmania.libm"),
            )

        var writtenToml: String? = null
        val changed =
            synchronizeProjectExternalCatalog(
                projectNamespace = "io.github.kotlinmania.demo",
                existingToml = initialToml,
                existingProps = initialProps,
                mainArtifacts = mainArts,
                testArtifacts = testArts,
                writeProps = {},
                writeToml = { writtenToml = it },
            )
        assertTrue(changed)
        val out = writtenToml!!
        assertContains(out, """rustLang = "0.3.4"""")
        assertContains(out, """libm = "0.2.16"""")
        assertContains(out, """blake3 = "0.1.2"""")
        assertContains(out, """libm-kotlin = { module = "io.github.kotlinmania:libm-kotlin", version.ref = "libm" }""")
        assertContains(out, """blake3-kotlin = { module = "io.github.kotlinmania:blake3-kotlin", version.ref = "blake3" }""")
        val mainBundleBlock = out.substringAfter("demo-commonMain = [").substringBefore("]")
        val testBundleBlock = out.substringAfter("demo-commonTest = [").substringBefore("]")
        assertContains(mainBundleBlock, "\"libm-kotlin\"")
        assertFalse(mainBundleBlock.contains("\"blake3-kotlin\""))
        assertContains(testBundleBlock, "\"blake3-kotlin\"")
        assertFalse(testBundleBlock.contains("\"libm-kotlin\""))

        val manualToml = "# rust-kotlin: manual\n$initialToml"
        var manualWritten = false
        val manualChanged =
            synchronizeProjectExternalCatalog(
                projectNamespace = "io.github.kotlinmania.demo",
                existingToml = manualToml,
                existingProps = initialProps,
                mainArtifacts = mainArts,
                testArtifacts = testArts,
                writeProps = {},
                writeToml = { manualWritten = true },
            )
        assertFalse(manualChanged)
        assertFalse(manualWritten)
    }

    @Test
    fun endToEndBatchCliAutoDiscoversCargoDepsIndexesSiblingsAndSyncsLibsVersionsToml() {
        val root = KmPath("build/test-scratch/cargo-e2e-test")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            val wsRoot = KmPath(root, "ws")
            writeFile(
                KmPath(wsRoot, "libm-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=libm-kotlin
                project.version=0.2.16
                project.namespace=io.github.kotlinmania.libm
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(wsRoot, "libm-kotlin/src/common/commonMain/kotlin/io/github/kotlinmania/libm/math/Floorf.kt"),
                """
                package io.github.kotlinmania.libm.math

                public fun floorf(x: Float): Float = x
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(wsRoot, "hmac-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=hmac-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.hmac
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(wsRoot, "blake3-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=blake3-kotlin
                project.version=0.1.2
                project.namespace=io.github.kotlinmania.blake3
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(wsRoot, "blake3-kotlin/src/common/commonMain/kotlin/io/github/kotlinmania/blake3/Hasher.kt"),
                """
                package io.github.kotlinmania.blake3

                public open class Hasher {
                    public companion object {
                        public fun default(): Hasher = Hasher()
                    }
                }
                """.trimIndent() + "\n",
            )

            val demoRepo = KmPath(wsRoot, "demo-kotlin")
            writeFile(
                KmPath(demoRepo, "gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=demo-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.demo
                project.dependencies.commonMainBundle=demo-commonMain
                project.dependencies.commonTestBundle=demo-commonTest
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "gradle/libs.versions.toml"),
                """
                [versions]
                kotlin = "2.4.21"

                [libraries]

                [bundles]
                demo-commonMain = [
                ]
                demo-commonTest = [
                ]
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/Cargo.toml"),
                """
                [package]
                name = "demo"
                version = "0.1.0"

                [dependencies]
                libm = "0.2"
                ttfp = { package = "owned_ttf_parser", version = "0.25" }

                [dev-dependencies]
                blake3 = "1.5"
                hmac = "0.12"
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/src/calc.rs"),
                """
                use ttfp::Face;

                pub fn floor_and_collect(x: f32, _f: &Face) -> Vec<f32> {
                    vec![libm::floorf(x)]
                }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/src/traits.rs"),
                """
                #[cfg(feature = "traits-preview")]
                pub fn trait_stub() -> usize { 0 }

                #[cfg(all(test, feature = "traits-preview"))]
                mod test {
                    use hmac::SimpleHmac;

                    #[test]
                    fn test_hmac_feature_suite() {
                        let _ = SimpleHmac::new();
                    }
                }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/tests/hash_test.rs"),
                """
                #[test]
                fn check_hash() {
                    let _h = blake3::Hasher::default();
                }
                """.trimIndent() + "\n",
            )

            val reports = mutableListOf<String>()
            runSingleFileCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        KmPath(demoRepo, "tmp/demo").toString(),
                        "-o",
                        demoRepo.toString(),
                    ),
                report = { reports += it },
            )

            val calcKt = readKmFileText(KmPath(demoRepo, "src/common/commonMain/kotlin/io/github/kotlinmania/demo/calc/Calc.kt"))
            val testKt = readKmFileText(KmPath(demoRepo, "src/common/commonTest/kotlin/io/github/kotlinmania/demo/hashtest/HashTest.kt"))
            val updatedToml = readKmFileText(KmPath(demoRepo, "gradle/libs.versions.toml"))

            assertContains(calcKt, "import io.github.kotlinmania.libm.math.floorf")
            assertContains(calcKt, "import io.github.kotlinmania.rustlang.alloc.vec.Vec")
            assertContains(calcKt, "import io.github.kotlinmania.ownedttfparser.Face")
            assertContains(testKt, "import io.github.kotlinmania.blake3.Hasher")

            assertContains(updatedToml, """libm = "0.2.16"""")
            assertContains(updatedToml, """blake3 = "0.1.2"""")
            assertContains(updatedToml, """rustLang = """")
            assertContains(updatedToml, """libm-kotlin = { module = "io.github.kotlinmania:libm-kotlin", version.ref = "libm" }""")
            assertContains(updatedToml, """blake3-kotlin = { module = "io.github.kotlinmania:blake3-kotlin", version.ref = "blake3" }""")
            val mainBundle = updatedToml.substringAfter("demo-commonMain = [").substringBefore("]")
            val testBundle = updatedToml.substringAfter("demo-commonTest = [").substringBefore("]")
            assertContains(mainBundle, "\"libm-kotlin\"")
            assertContains(mainBundle, "\"rust-lang-kotlin\"")
            assertFalse(mainBundle.contains("\"hmac-kotlin\""), "Feature test-only dep must not pollute commonMain:\n$updatedToml")
            assertContains(testBundle, "\"blake3-kotlin\"")
            assertContains(testBundle, "\"hmac-kotlin\"")
            val depsReport = reports.firstOrNull { it.startsWith("deps [") }.orEmpty()
            assertFalse(
                depsReport.substringBefore(" -> ").contains("demo-kotlin"),
                "Self-artifact must not appear in deps summary: $depsReport",
            )
            assertTrue(
                reports.any { "unseeded Cargo dependency 'owned_ttf_parser'" in it },
                "Expected explicit diagnostic for unseeded owned_ttf_parser in:\n${reports.joinToString("\n")}",
            )
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }

    @Test
    fun fixesCommit2HandCheckImportRegressionsCrateIoGlyphIdCollisionLocalUseAndFmtWidth() {
        val ttfpSource =
            """
            use crate::glyph::GlyphId;
            use owned_ttf_parser::{self as ttfp, AsFaceRef};

            pub fn from_glyph_id(id: GlyphId) -> ttfp::GlyphId {
                ttfp::GlyphId(id.0)
            }
            """.trimIndent()
        val ttfpHeader =
            FileHeaderContext(
                packageName = "io.github.kotlinmania.abglyph.glyph.ttfp",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.abglyph",
                crateSymbolSubpackages = mapOf("GlyphId" to listOf("glyph")),
                isBatchCrateOutput = true,
                portLintDirective = "none",
            )
        val ttfpKt = renderSingleKotlinFile(ttfpSource, ttfpHeader).text
        assertContains(ttfpKt, "import io.github.kotlinmania.abglyph.glyph.GlyphId")
        assertFalse(
            ttfpKt.contains("import io.github.kotlinmania.ownedttfparser.GlyphId"),
            "External GlyphId must be qualified instead of colliding with crate GlyphId:\n$ttfpKt",
        )
        assertContains(ttfpKt, "io.github.kotlinmania.ownedttfparser.GlyphId")

        val localUseAndWidthSource =
            """
            pub struct Rect {
                pub w: f32,
            }

            impl Rect {
                pub fn width(&self) -> f32 {
                    self.w
                }
            }

            pub fn measure_and_zero(r: &Rect, data: &mut [u8]) -> f32 {
                use zeroize::Zeroize;
                data.zeroize();
                r.width()
            }
            """.trimIndent()
        val localUseKt =
            renderSingleKotlinFile(
                localUseAndWidthSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.sample",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.sample",
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(localUseKt, "import io.github.kotlinmania.zeroize.Zeroize")
        assertFalse(
            localUseKt.contains("core.fmt.width"),
            "Rect.width() must not inject bogus core.fmt.width:\n$localUseKt",
        )

        val crateIoSource =
            """
            pub fn call_local_io(x: usize) -> usize {
                io::copy_wide(x)
            }
            """.trimIndent()
        val crateIoKt =
            renderSingleKotlinFile(
                crateIoSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.blake3",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.blake3",
                    crateFlatFileModules = listOf("io"),
                    crateSubpackageRawLeafNames = mapOf("io" to "io"),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(crateIoKt, "import io.github.kotlinmania.blake3.io.copyWide")
        assertFalse(
            crateIoKt.contains("import io.github.kotlinmania.io.copyWide"),
            "Same-crate io::copy_wide must not resolve as external io.github.kotlinmania.io:\n$crateIoKt",
        )

        val inlineCfgTestTraitUseSource =
            """
            pub struct DemoHasher;

            #[cfg(test)]
            mod test {
                use digest::array::AsArrayMut;

                #[test]
                fn test_trait_ext() {
                    let mut out = [0u8; 4];
                    let _r = out.as_array_mut();
                }
            }
            """.trimIndent()
        val inlineTestKt =
            renderInlineRustTests(
                inlineCfgTestTraitUseSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.blake3.traits",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.blake3",
                    isBatchCrateOutput = true,
                    testClassName = "TraitsInlineTests",
                    portLintDirective = "none",
                ),
            )?.text
        assertTrue(inlineTestKt != null, "Expected inline test translation")
        assertContains(inlineTestKt, "import io.github.kotlinmania.digest.array.AsArrayMut")
    }

    @Test
    fun multiCrateWorkspaceMembersResolveAsSelfCrateAndFeaturePartitionedIoVisibleToLibRs() {
        val root = KmPath("build/test-scratch/cargo-c3c-regressions")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            // 1. Multi-crate Cargo workspace (ab_glyph shape): member path deps become selfCrateAliases
            val abRepo = KmPath(root, "ws/ab-glyph-kotlin")
            writeFile(KmPath(abRepo, "settings.gradle.kts"), "rootProject.name = \"ab-glyph-kotlin\"\n")
            writeFile(
                KmPath(abRepo, "gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=ab-glyph-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.abglyph
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/Cargo.toml"),
                """
                [workspace]
                members = ["rasterizer", "glyph", "dev"]
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/rasterizer/Cargo.toml"),
                """
                [package]
                name = "ab_glyph_rasterizer"
                version = "0.1.0"
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/rasterizer/src/raster.rs"),
                """
                pub struct Rasterizer;
                impl Rasterizer {
                    pub fn new() -> Self {
                        Self
                    }
                }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/rasterizer/tests/issues.rs"),
                """
                use ab_glyph_rasterizer::*;

                #[test]
                fn smoke_rasterizer() {
                    let _r = Rasterizer::new();
                }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/glyph/Cargo.toml"),
                """
                [package]
                name = "ab_glyph"
                version = "0.1.0"

                [dependencies]
                ab_glyph_rasterizer = { path = "../rasterizer" }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/glyph/src/font.rs"),
                "pub trait Font {}\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/glyph/src/outlined.rs"),
                """
                use ab_glyph_rasterizer::Rasterizer;

                pub fn make_rasterizer() -> Rasterizer {
                    Rasterizer
                }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/dev/Cargo.toml"),
                """
                [package]
                name = "ab_glyph_dev"
                version = "0.1.0"

                [dependencies]
                ab_glyph = { path = "../glyph" }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/dev/src/layout.rs"),
                """
                use ab_glyph::Font;

                pub fn use_font<F: Font>(_f: &F) {}
                """.trimIndent() + "\n",
            )

            val abReports = mutableListOf<String>()
            runSingleFileCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        "--package",
                        "io.github.kotlinmania.abglyph",
                        KmPath(abRepo, "tmp/ab_glyph").toString(),
                        "-o",
                        abRepo.toString(),
                    ),
                report = { abReports += it },
            )
            val outlinedKt =
                readKmFileText(
                    KmPath(abRepo, "src/common/commonMain/kotlin/io/github/kotlinmania/abglyph/glyph/outlined/Outlined.kt"),
                )
            val layoutKt =
                readKmFileText(
                    KmPath(abRepo, "src/common/commonMain/kotlin/io/github/kotlinmania/abglyph/dev/layout/Layout.kt"),
                )
            val issuesKt =
                readKmFileText(
                    KmPath(abRepo, "src/common/commonTest/kotlin/io/github/kotlinmania/abglyph/rasterizer/issues/Issues.kt"),
                )
            assertContains(outlinedKt, "import io.github.kotlinmania.abglyph.rasterizer.raster.Rasterizer")
            assertFalse(outlinedKt.contains("abglyphrasterizer"), "Workspace member must not emit external abglyphrasterizer:\n$outlinedKt")
            assertContains(layoutKt, "import io.github.kotlinmania.abglyph.glyph.font.Font")
            assertFalse(layoutKt.contains("import io.github.kotlinmania.abglyph.Font\n"), "Must resolve subpackage Font:\n$layoutKt")
            assertContains(issuesKt, "import io.github.kotlinmania.abglyph.rasterizer.raster.Rasterizer")
            assertFalse(issuesKt.contains("abglyphrasterizer"), "Workspace member test must not emit external abglyphrasterizer:\n$issuesKt")
            assertFalse(abReports.any { "unavailable external Rust crate 'ab_glyph" in it }, abReports.joinToString("\n"))

            // 2. Feature-partitioned sibling module `src/io.rs` visible to `lib.rs` under `-o <projectRoot>`
            val b3Repo = KmPath(root, "ws/blake3-demo-kotlin")
            writeFile(KmPath(b3Repo, "settings.gradle.kts"), "rootProject.name = \"blake3-demo-kotlin\"\n")
            writeFile(
                KmPath(b3Repo, "gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=blake3-demo-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.blake3demo
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(b3Repo, "tmp/blake3_demo/Cargo.toml"),
                """
                [package]
                name = "blake3_demo"
                version = "0.1.0"
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(b3Repo, "tmp/blake3_demo/src/io.rs"),
                """
                pub fn copy_wide(x: usize) -> usize { x + 1 }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(b3Repo, "tmp/blake3_demo/src/lib.rs"),
                """
                #[cfg(feature = "std")]
                mod io;

                pub struct Hasher;

                impl Hasher {
                    pub fn update_reader(&mut self, x: usize) -> usize {
                        io::copy_wide(x)
                    }
                }
                """.trimIndent() + "\n",
            )

            runSingleFileCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        KmPath(b3Repo, "tmp/blake3_demo/src").toString(),
                        "-o",
                        b3Repo.toString(),
                    ),
                report = {},
            )
            val structsKt =
                readKmFileText(
                    KmPath(b3Repo, "src/common/commonMain/kotlin/io/github/kotlinmania/blake3demo/Blake3demoStructs.kt"),
                )
            assertContains(structsKt, "import io.github.kotlinmania.blake3demo.io.copyWide")
            assertFalse(structsKt.contains("Io.copyWide"), "Must not emit unresolved Io.copyWide:\n$structsKt")
            assertFalse(structsKt.contains("import io.github.kotlinmania.io.copyWide"), "Must not resolve external io:\n$structsKt")
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }
}
