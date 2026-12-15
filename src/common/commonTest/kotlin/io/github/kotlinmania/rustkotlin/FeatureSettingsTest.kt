package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import io.github.kotlinmania.io.files.Path as KmPath

/** The build is told which Cargo features a crate has, where each is built and what each needs. */
class FeatureSettingsTest {
    private val props =
        """
        project.group=io.github.kotlinmania
        project.name=demo-kotlin
        project.namespace=io.github.kotlinmania.demo
        # Configure a feature with project.feature.<name>.targets, for example jvm,apple.
        project.features=
        project.test.extraTasks=
        project.dependencies.commonMainBundle=demo-commonMain
        """.trimIndent() + "\n"

    private val everyPlatform = "jvm,android,native,js,wasmJs,wasmWasi"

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
    fun theFeaturesTableIsReadWithArraysOnOneLineAndOverSeveral() {
        val manifest =
            parseCargoTomlManifest(
                """
                [package]
                name = "demo"

                [features]
                alloc = []
                default = [
                    "alloc",
                    "dev_urandom_fallback",
                ]
                dev_urandom_fallback = []
                std = ["alloc"]
                wasm32_unknown_unknown_js = ["getrandom/js", "dep:helper"]

                [dependencies]
                getrandom = "0.2"
                """.trimIndent(),
            )
        assertEquals(listOf("alloc", "default", "dev_urandom_fallback", "std", "wasm32_unknown_unknown_js"), manifest.features.keys.toList())
        assertEquals(emptyList(), manifest.features["alloc"])
        assertEquals(listOf("alloc", "dev_urandom_fallback"), manifest.features["default"])
        assertEquals(listOf("alloc"), manifest.features["std"])
        assertEquals(listOf("getrandom/js", "dep:helper"), manifest.features["wasm32_unknown_unknown_js"])
        assertEquals(listOf("getrandom"), manifest.dependencies.map { it.rustAlias })
    }

    @Test
    fun aFeatureIsBuiltForEveryPlatformAndNamedAfterTheFeaturesItNeeds() {
        val updated =
            synchronizeProjectFeatureSettings(
                existingProps = props,
                featurePartitions = mapOf("std" to setOf("std"), "alloc" to setOf("alloc")),
                cargoFeatures = mapOf("alloc" to emptyList(), "default" to listOf("alloc"), "std" to listOf("alloc")),
            )
        assertContains(
            updated,
            "project.features=alloc,std\n" +
                "project.feature.alloc.targets=$everyPlatform\n" +
                "project.feature.std.targets=$everyPlatform\n" +
                "project.feature.std.dependsOn=alloc\n" +
                "project.test.extraTasks=\n",
        )
        assertFalse("project.feature.alloc.dependsOn" in updated, updated)
        assertEquals(updated, synchronizeProjectFeatureSettings(updated, mapOf("std" to setOf("std"), "alloc" to setOf("alloc")), mapOf("std" to listOf("alloc"))))
    }

    @Test
    fun codeGatedOnTwoFeaturesDoesNotMakeOneNeedTheOther() {
        val updated =
            synchronizeProjectFeatureSettings(
                existingProps = props,
                featurePartitions = mapOf("http1" to setOf("client", "http1"), "client" to setOf("http1", "client")),
                cargoFeatures = mapOf("client" to emptyList(), "http1" to emptyList(), "full" to listOf("client", "http1")),
            )
        assertContains(updated, "project.features=client,http1\n")
        assertFalse("dependsOn" in updated, updated)
    }

    @Test
    fun aFeatureNeedsThePartitionForEitherOfTwoFeaturesWhenItIsOneOfThem() {
        val updated =
            synchronizeProjectFeatureSettings(
                existingProps = props,
                featurePartitions =
                    mapOf(
                        "full" to setOf("full"),
                        "client" to setOf("client"),
                        "client-or-server" to setOf("client-or-server"),
                        "without-std" to emptySet(),
                    ),
                cargoFeatures = mapOf("client" to emptyList(), "server" to emptyList(), "full" to listOf("client", "server"), "std" to emptyList()),
            )
        assertContains(updated, "project.features=client-or-server,client,full,without-std\n")
        assertContains(updated, "project.feature.client.dependsOn=client-or-server\n")
        assertContains(updated, "project.feature.full.dependsOn=client-or-server,client\n")
        assertContains(updated, "project.feature.without-std.targets=$everyPlatform\n")
        assertFalse("project.feature.without-std.dependsOn" in updated, updated)
        assertFalse("project.feature.client-or-server.dependsOn" in updated, updated)
    }

    @Test
    fun whatIsAlreadySetIsKeptAndAFeatureSpelledWithAnUnderscoreFindsItsFolder() {
        val existing =
            props.replace("project.features=\n", "project.features=benchmark\nproject.feature.rdrand.targets=linuxX64,mingwX64\n")
        val updated =
            synchronizeProjectFeatureSettings(
                existingProps = existing,
                featurePartitions = mapOf("rdrand" to setOf("rdrand"), "dev-urandom-fallback" to setOf("dev_urandom_fallback")),
                cargoFeatures = mapOf("rdrand" to listOf("dev_urandom_fallback"), "dev_urandom_fallback" to emptyList()),
            )
        assertContains(updated, "project.features=benchmark,dev-urandom-fallback,rdrand\n")
        assertContains(updated, "project.feature.rdrand.targets=linuxX64,mingwX64\n")
        assertContains(updated, "project.feature.dev-urandom-fallback.targets=$everyPlatform\n")
        assertContains(updated, "project.feature.rdrand.dependsOn=dev-urandom-fallback\n")
        assertEquals("# rust-kotlin: manual\n$props", synchronizeProjectFeatureSettings("# rust-kotlin: manual\n$props", mapOf("a" to setOf("a")), emptyMap()))
    }

    private val architectureLines =
        "project.feature.aarch64.dir=src/targets/aarch64\n" +
            "project.feature.aarch64.targets=jvm,android,js,wasmJs,wasmWasi\n" +
            "project.feature.x86_64.dir=src/targets/x86_64\n" +
            "project.feature.x86_64.mainDir=src/targets/x86_64/x86_64Main\n" +
            "project.feature.x86_64.testDir=src/targets/x86_64/x86_64Test\n" +
            "project.feature.x86_64.targets=jvm,js,wasmJs,wasmWasi\n"

    @Test
    fun anArchitecturesCodeIsABuildOfItsOwnOnThePlatformsThatRunOnBoth() {
        val updated = synchronizeProjectArchitectureSettings(props, setOf("x86_64", "aarch64"))
        assertContains(updated, "project.features=aarch64,x86_64\n${architectureLines}project.test.extraTasks=\n")
        assertEquals(updated, synchronizeProjectArchitectureSettings(updated, setOf("aarch64", "x86_64")))

        // The Cargo features are added beside them, and what a port has set is kept.
        val withFeatures = synchronizeProjectFeatureSettings(updated, mapOf("alloc" to setOf("alloc")), mapOf("alloc" to emptyList()))
        assertContains(withFeatures, "project.features=aarch64,x86_64,alloc\n")
        val set = props.replace("project.features=\n", "project.features=alloc\nproject.feature.aarch64.targets=jvm\n")
        val kept = synchronizeProjectArchitectureSettings(set, setOf("aarch64"))
        assertContains(kept, "project.features=alloc,aarch64\nproject.feature.aarch64.dir=src/targets/aarch64\nproject.feature.aarch64.targets=jvm\n")
        assertEquals(props, synchronizeProjectArchitectureSettings(props, emptySet()))
    }

    @Test
    fun endToEndACratesFeaturesAreNamedWithTheirTargetsAndWhatTheyNeed() {
        val root = KmPath("build/test-scratch/feature-settings-test")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            val demoRepo = KmPath(root, "ws/demo-kotlin")
            writeFile(KmPath(demoRepo, "gradle.properties"), props.replace("project.name=demo-kotlin\n", "project.name=demo-kotlin\nproject.version=0.1.0\n"))
            writeFile(
                KmPath(demoRepo, "gradle/libs.versions.toml"),
                "[versions]\nkotlin = \"2.4.21\"\n\n[libraries]\n\n[bundles]\ndemo-commonMain = [\n]\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/Cargo.toml"),
                """
                [package]
                name = "demo"
                version = "0.1.0"

                [features]
                alloc = []
                default = ["alloc"]
                std = ["alloc"]
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/src/lib.rs"),
                """
                pub mod plain;
                #[cfg(feature = "alloc")]
                pub mod heap;
                #[cfg(feature = "std")]
                pub mod io;
                #[cfg(target_arch = "aarch64")]
                pub mod neon;
                #[cfg(target_arch = "x86_64")]
                pub mod avx;
                """.trimIndent() + "\n",
            )
            writeFile(KmPath(demoRepo, "tmp/demo/src/plain.rs"), "pub fn one() -> u32 {\n    1\n}\n")
            writeFile(KmPath(demoRepo, "tmp/demo/src/heap.rs"), "pub fn two() -> u32 {\n    2\n}\n")
            writeFile(KmPath(demoRepo, "tmp/demo/src/io.rs"), "pub fn three() -> u32 {\n    3\n}\n")
            writeFile(KmPath(demoRepo, "tmp/demo/src/neon.rs"), "pub fn four() -> u32 {\n    4\n}\n")
            writeFile(KmPath(demoRepo, "tmp/demo/src/avx.rs"), "pub fn five() -> u32 {\n    5\n}\n")

            runSingleFileCommand(
                args = arrayOf("-r", "--force", KmPath(demoRepo, "tmp/demo").toString(), "-o", demoRepo.toString()),
                report = {},
            )

            assertContains(
                readKmFileText(KmPath(demoRepo, "src/features/alloc/allocMain/kotlin/io/github/kotlinmania/demo/heap/Heap.kt")),
                "fun two()",
            )
            assertContains(
                readKmFileText(KmPath(demoRepo, "src/features/std/stdMain/kotlin/io/github/kotlinmania/demo/io/Io.kt")),
                "fun three()",
            )
            val updatedProps = readKmFileText(KmPath(demoRepo, "gradle.properties"))
            assertContains(
                updatedProps,
                "project.features=aarch64,x86_64,alloc,std\n" +
                    "project.feature.alloc.targets=$everyPlatform\n" +
                    "project.feature.std.targets=$everyPlatform\n" +
                    "project.feature.std.dependsOn=alloc\n" +
                    architectureLines,
            )
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }
}
