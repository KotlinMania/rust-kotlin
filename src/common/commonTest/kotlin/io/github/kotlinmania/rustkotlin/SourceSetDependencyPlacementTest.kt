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

/** A dependency is declared for the source set whose files import it, not for every target. */
class SourceSetDependencyPlacementTest {
    private val winlib =
        DiscoveredKotlinCrateArtifact("winlib", "io.github.kotlinmania", "winlib-kotlin", "0.1.4", "io.github.kotlinmania.winlib")
    private val libm =
        DiscoveredKotlinCrateArtifact("libm", "io.github.kotlinmania", "libm-kotlin", "0.2.16", "io.github.kotlinmania.libm")

    private val props =
        """
        project.group=io.github.kotlinmania
        project.name=demo-kotlin
        project.namespace=io.github.kotlinmania.demo
        project.dependencies.commonMainBundle=demo-commonMain
        project.dependencies.commonTestBundle=demo-commonTest
        project.dependencies.commonBenchmarkBundle=
        project.benchmark.targets=
        """.trimIndent() + "\n"

    private val toml =
        """
        [versions]
        kotlin = "2.4.21"
        libm = "0.2.16"
        winlib = "0.1.4"

        [libraries]
        libm-kotlin = { module = "io.github.kotlinmania:libm-kotlin", version.ref = "libm" }
        winlib-kotlin = { module = "io.github.kotlinmania:winlib-kotlin", version.ref = "winlib" }

        [bundles]
        demo-commonMain = [
          "libm-kotlin",
          "winlib-kotlin",
        ]
        demo-commonTest = [
        ]
        """.trimIndent() + "\n"

    private fun deleteTree(path: KmPath) {
        if (!SystemFileSystem.exists(path)) return
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
            for (child in SystemFileSystem.list(path)) deleteTree(child)
        }
        SystemFileSystem.delete(path, mustExist = false)
    }

    private fun writeFile(path: KmPath, content: String) {
        path.parent?.let { SystemFileSystem.createDirectories(it, mustCreate = false) }
        SystemFileSystem.sink(path).buffered().use { it.writeString(content) }
    }

    @Test
    fun aSourceSetLineIsAddedAfterTheBundleLinesInNameOrderAndGainsAliasesInPlace() {
        val first = ensureSourceSetDependencyInGradleProperties(props, "mingwMain", "winlib-kotlin")
        assertContains(
            first,
            "project.dependencies.commonBenchmarkBundle=\nproject.dependencies.sourceSet.mingwMain=winlib-kotlin\nproject.benchmark.targets=",
        )
        val second = ensureSourceSetDependencyInGradleProperties(first, "appleMain", "libc-kotlin")
        assertContains(
            second,
            "project.dependencies.sourceSet.appleMain=libc-kotlin\nproject.dependencies.sourceSet.mingwMain=winlib-kotlin\n",
        )
        val third = ensureSourceSetDependencyInGradleProperties(second, "mingwMain", "libc-kotlin")
        assertContains(third, "project.dependencies.sourceSet.mingwMain=libc-kotlin,winlib-kotlin\n")
        assertEquals(third, ensureSourceSetDependencyInGradleProperties(third, "mingwMain", "winlib-kotlin"))
    }

    @Test
    fun aLibraryIsRemovedFromABundleWrittenOverLinesOrOnOneLine() {
        val overLines = TomlManifestEditor(toml)
        assertTrue(overLines.removeLibFromBundle("demo-commonMain", "winlib-kotlin"))
        assertContains(overLines.render(), "demo-commonMain = [\n  \"libm-kotlin\",\n]\n")
        assertFalse(overLines.removeLibFromBundle("demo-commonMain", "winlib-kotlin"))

        val oneLine = "[bundles]\ndemo-commonMain = [\"a-kotlin\", \"winlib-kotlin\", \"b-kotlin\"]\n"
        val middle = TomlManifestEditor(oneLine)
        assertTrue(middle.removeLibFromBundle("demo-commonMain", "winlib-kotlin"))
        assertEquals("[bundles]\ndemo-commonMain = [\"a-kotlin\", \"b-kotlin\"]\n", middle.render())
        val last = TomlManifestEditor(oneLine)
        assertTrue(last.removeLibFromBundle("demo-commonMain", "b-kotlin"))
        assertEquals("[bundles]\ndemo-commonMain = [\"a-kotlin\", \"winlib-kotlin\"]\n", last.render())
    }

    @Test
    fun anArtifactOnlyAPlatformSourceSetImportsIsDeclaredThereAndLeavesTheCommonBundle() {
        val (placedToml, placedProps) =
            synchronizeProjectSourceSetDependencies(
                projectNamespace = "io.github.kotlinmania.demo",
                existingToml = toml,
                existingProps = props,
                importsBySourceSet = mapOf("mingwMain" to listOf(winlib, libm)),
                commonImports = { _, art -> art == libm },
            )
        assertContains(placedProps!!, "project.dependencies.sourceSet.mingwMain=winlib-kotlin\n")
        assertFalse("libm-kotlin" in placedProps.substringAfter("sourceSet.mingwMain=").substringBefore("\n"))
        assertContains(placedToml, "demo-commonMain = [\n  \"libm-kotlin\",\n]\n")
        assertContains(placedToml, """winlib-kotlin = { module = "io.github.kotlinmania:winlib-kotlin", version.ref = "winlib" }""")
    }

    @Test
    fun anArtifactACommonFileImportsStaysInTheCommonBundle() {
        val (placedToml, placedProps) =
            synchronizeProjectSourceSetDependencies(
                projectNamespace = "io.github.kotlinmania.demo",
                existingToml = toml,
                existingProps = props,
                importsBySourceSet = mapOf("mingwMain" to listOf(winlib)),
                commonImports = { tests, _ -> !tests },
            )
        assertEquals(toml, placedToml)
        assertEquals(props, placedProps)
    }

    @Test
    fun aTestSourceSetAsksOnlyForWhatItsMainSourceSetAndTheCommonTestsDoNotHave() {
        val (_, mainHasIt) =
            synchronizeProjectSourceSetDependencies(
                projectNamespace = "io.github.kotlinmania.demo",
                existingToml = toml,
                existingProps = props,
                importsBySourceSet = mapOf("mingwMain" to listOf(winlib), "mingwTest" to listOf(winlib)),
                commonImports = { _, _ -> false },
            )
        assertContains(mainHasIt!!, "project.dependencies.sourceSet.mingwMain=winlib-kotlin\n")
        assertFalse("sourceSet.mingwTest" in mainHasIt)

        val (_, testOnly) =
            synchronizeProjectSourceSetDependencies(
                projectNamespace = "io.github.kotlinmania.demo",
                existingToml = toml,
                existingProps = props,
                importsBySourceSet = mapOf("mingwTest" to listOf(winlib)),
                commonImports = { _, _ -> false },
            )
        assertContains(testOnly!!, "project.dependencies.sourceSet.mingwTest=winlib-kotlin\n")
    }

    @Test
    fun endToEndADependencyCargoDeclaresForOneTargetIsDeclaredWhereItsModuleIsWritten() {
        val root = KmPath("build/test-scratch/source-set-dependency-test")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            val wsRoot = KmPath(root, "ws")
            for ((name, version) in listOf("libm" to "0.2.16", "winlib" to "0.1.4")) {
                writeFile(
                    KmPath(wsRoot, "$name-kotlin/gradle.properties"),
                    """
                    project.group=io.github.kotlinmania
                    project.name=$name-kotlin
                    project.version=$version
                    project.namespace=io.github.kotlinmania.$name
                    """.trimIndent() + "\n",
                )
            }
            writeFile(
                KmPath(wsRoot, "libm-kotlin/src/common/commonMain/kotlin/io/github/kotlinmania/libm/math/Floorf.kt"),
                "package io.github.kotlinmania.libm.math\n\npublic fun floorf(x: Float): Float = x\n",
            )
            writeFile(
                KmPath(wsRoot, "winlib-kotlin/src/native/mingw/mingwMain/kotlin/io/github/kotlinmania/winlib/Handle.kt"),
                """
                package io.github.kotlinmania.winlib

                public open class Handle {
                    public companion object {
                        public fun new(): Handle = Handle()
                    }
                }
                """.trimIndent() + "\n",
            )

            val demoRepo = KmPath(wsRoot, "demo-kotlin")
            writeFile(KmPath(demoRepo, "gradle.properties"), props.replace("project.name=demo-kotlin\n", "project.name=demo-kotlin\nproject.version=0.1.0\n"))
            writeFile(KmPath(demoRepo, "gradle/libs.versions.toml"), toml)
            writeFile(
                KmPath(demoRepo, "tmp/demo/Cargo.toml"),
                """
                [package]
                name = "demo"
                version = "0.1.0"

                [dependencies]
                libm = "0.2"

                [target.'cfg(windows)'.dependencies]
                winlib = "0.1"
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/src/lib.rs"),
                """
                pub mod calc;
                #[cfg(windows)]
                pub mod win;
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/src/calc.rs"),
                "pub fn floor(x: f32) -> f32 {\n    libm::floorf(x)\n}\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/src/win.rs"),
                "use winlib::Handle;\n\npub fn open() -> Handle {\n    Handle::new()\n}\n",
            )

            runSingleFileCommand(
                args = arrayOf("-r", "--force", KmPath(demoRepo, "tmp/demo").toString(), "-o", demoRepo.toString()),
                report = {},
            )

            val winKt = readKmFileText(KmPath(demoRepo, "src/native/mingw/mingwMain/kotlin/io/github/kotlinmania/demo/win/Win.kt"))
            val calcKt = readKmFileText(KmPath(demoRepo, "src/common/commonMain/kotlin/io/github/kotlinmania/demo/calc/Calc.kt"))
            val updatedProps = readKmFileText(KmPath(demoRepo, "gradle.properties"))
            val updatedToml = readKmFileText(KmPath(demoRepo, "gradle/libs.versions.toml"))

            assertContains(winKt, "import io.github.kotlinmania.winlib.Handle")
            assertContains(calcKt, "import io.github.kotlinmania.libm.math.floorf")
            assertContains(updatedProps, "project.dependencies.sourceSet.mingwMain=winlib-kotlin\n")
            val commonBundle = updatedToml.substringAfter("demo-commonMain = [").substringBefore("]")
            assertContains(commonBundle, "\"libm-kotlin\"")
            assertFalse("\"winlib-kotlin\"" in commonBundle, updatedToml)
            assertContains(updatedToml, """winlib-kotlin = { module = "io.github.kotlinmania:winlib-kotlin", version.ref = "winlib" }""")
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }
}
