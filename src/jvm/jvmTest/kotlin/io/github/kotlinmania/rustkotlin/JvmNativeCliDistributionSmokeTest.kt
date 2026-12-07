package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.files.resolve
import io.github.kotlinmania.io.files.writeString
import io.github.kotlinmania.rand.randomLong
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import io.github.kotlinmania.io.files.Path as KmPath

class JvmNativeCliDistributionSmokeTest {
    private val scratchBase = KmPath("build/test-scratch/native-cli-smoke")

    private fun locateReleaseBinaryAndRules(): Pair<KmPath, KmPath>? {
        val candidates =
            listOf(
                KmPath("build/bin/rust-kotlin") to KmPath("build/bin/rules"),
                KmPath("build/bin/macosArm64/releaseExecutable/rust-kotlin.kexe") to
                    KmPath("build/bin/macosArm64/releaseExecutable/rules"),
            )
        for ((binPath, rulesPath) in candidates) {
            if (SystemFileSystem.metadataOrNull(binPath)?.isRegularFile == true &&
                SystemFileSystem.metadataOrNull(rulesPath)?.isDirectory == true
            ) {
                return SystemFileSystem.resolve(binPath) to SystemFileSystem.resolve(rulesPath)
            }
        }
        return null
    }

    private fun deleteRecursively(path: KmPath) {
        val meta = SystemFileSystem.metadataOrNull(path) ?: return
        if (meta.isDirectory) {
            for (child in SystemFileSystem.list(path)) {
                deleteRecursively(child)
            }
        }
        SystemFileSystem.delete(path, mustExist = false)
    }

    private fun copyRegularFile(
        src: KmPath,
        dst: KmPath,
    ) {
        SystemFileSystem.writeString(dst, readInput(src.toString()))
    }

    private fun runCliFromConsumerDir(
        executable: String,
        consumerDir: String,
        args: List<String>,
    ): Pair<Int, String> {
        val pb =
            ProcessBuilder(listOf(executable) + args)
                .directory(java.io.File(consumerDir))
                .redirectErrorStream(true)
        pb.environment().remove("RUST_KOTLIN_RULES_DIR")
        val process = pb.start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        return exitCode to output
    }

    @Test
    fun distributedNativeCliResolvesRulesRelativeToExecutableAcrossConsumerLayouts() {
        val (srcBin, srcRules) = locateReleaseBinaryAndRules() ?: return
        val ymlFiles =
            SystemFileSystem
                .list(srcRules)
                .filter { it.name.endsWith(".yml") }
                .sortedBy { it.name }
        assertTrue(ymlFiles.isNotEmpty(), "Expected staged YAML rule files next to native CLI binary")

        SystemFileSystem.createDirectories(scratchBase, mustCreate = false)
        val tempRoot = SystemFileSystem.resolve(scratchBase).resolve("run-${randomLong().toULong()}")
        try {
            // 1. Standalone distribution layout: dist/rust-kotlin.kexe + dist/rules/*.yml
            val standaloneDist = tempRoot.resolve("dist")
            val standaloneRules = standaloneDist.resolve("rules")
            val standaloneBin = standaloneDist.resolve("rust-kotlin.kexe")
            val standaloneConsumer = tempRoot.resolve("consumer-standalone")
            val standaloneRustSrc = standaloneConsumer.resolve("tmp/sample/src")
            val standaloneOutDir = standaloneConsumer.resolve("out")
            SystemFileSystem.createDirectories(standaloneRules, mustCreate = false)
            SystemFileSystem.createDirectories(standaloneRustSrc, mustCreate = false)
            SystemFileSystem.createDirectories(standaloneOutDir, mustCreate = false)
            copyBinaryExecutable(srcBin.toString(), standaloneBin.toString())
            for (yml in ymlFiles) {
                copyRegularFile(yml, standaloneRules.resolve(yml.name))
            }
            val sampleRs = standaloneRustSrc.resolve("sample.rs")
            SystemFileSystem.writeString(sampleRs, "pub fn add_one(x: i32) -> i32 { x + 1 }\n")

            val (standaloneExit, standaloneOut) =
                runCliFromConsumerDir(
                    executable = standaloneBin.toString(),
                    consumerDir = standaloneConsumer.toString(),
                    args =
                        listOf(
                            "translate",
                            "-r",
                            "--dry-run",
                            "--force",
                            "-p",
                            "io.github.kotlinmania.sample",
                            "-o",
                            standaloneOutDir.toString(),
                            standaloneRustSrc.toString(),
                        ),
                )
            assertEquals(0, standaloneExit, "Standalone CLI failed: $standaloneOut")
            assertContains(standaloneOut, "Sample.kt")

            // 2. Workspace bin/ layout: workspace/bin/rust-kotlin.kexe + workspace/rust-kotlin/.../rules/*.yml
            val workspaceDir = tempRoot.resolve("workspace")
            val workspaceBinDir = workspaceDir.resolve("bin")
            val workspaceBin = workspaceBinDir.resolve("rust-kotlin.kexe")
            val workspaceRules =
                workspaceDir.resolve("rust-kotlin/src/common/commonMain/resources/io/github/kotlinmania/rustkotlin/rules")
            val workspaceConsumer = workspaceDir.resolve("ab-glyph-kotlin")
            val workspaceRustSrc = workspaceConsumer.resolve("tmp/sample/src")
            val workspaceOutDir = workspaceConsumer.resolve("out")
            SystemFileSystem.createDirectories(workspaceBinDir, mustCreate = false)
            SystemFileSystem.createDirectories(workspaceRules, mustCreate = false)
            SystemFileSystem.createDirectories(workspaceRustSrc, mustCreate = false)
            SystemFileSystem.createDirectories(workspaceOutDir, mustCreate = false)
            copyBinaryExecutable(srcBin.toString(), workspaceBin.toString())
            for (yml in ymlFiles) {
                copyRegularFile(yml, workspaceRules.resolve(yml.name))
            }
            val wsSampleRs = workspaceRustSrc.resolve("sample.rs")
            SystemFileSystem.writeString(wsSampleRs, "pub fn mul_two(x: i32) -> i32 { x * 2 }\n")

            val (wsExit, wsOut) =
                runCliFromConsumerDir(
                    executable = "../bin/rust-kotlin.kexe",
                    consumerDir = workspaceConsumer.toString(),
                    args =
                        listOf(
                            "translate",
                            "-r",
                            "--dry-run",
                            "--force",
                            "-p",
                            "io.github.kotlinmania.sample",
                            "-o",
                            "out",
                            "tmp/sample/src",
                        ),
                )
            assertEquals(0, wsExit, "Workspace bin/ CLI failed: $wsOut")
            assertContains(wsOut, "Sample.kt")
        } finally {
            deleteRecursively(tempRoot)
        }
    }

    private fun copyBinaryExecutable(
        src: String,
        dst: String,
    ) {
        val srcFile = java.io.File(src)
        val dstFile = java.io.File(dst)
        srcFile.copyTo(dstFile, overwrite = true)
        check(dstFile.setExecutable(true, false)) {
            "Failed to set executable bit on $dst"
        }
    }
}
