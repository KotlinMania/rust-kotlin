package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.files.resolve
import io.github.kotlinmania.io.files.writeBytes
import io.github.kotlinmania.io.files.writeString
import io.github.kotlinmania.rand.randomLong
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.github.kotlinmania.io.files.Path as KmPath

class JvmNativeIoTest {
    private val scratchDir = KmPath("build/test-scratch/jvm-io")

    private fun prepareScratchDir(): KmPath {
        SystemFileSystem.createDirectories(scratchDir, mustCreate = false)
        return SystemFileSystem.resolve(scratchDir)
    }

    @Test
    fun probeTargetKotlinFileAndExclusiveWriteRoundTrip() {
        val base = prepareScratchDir()
        val suffix = randomLong().toULong().toString()
        val target = base.resolve("rust-kotlin-jvm-probe-$suffix.kt").toString()
        val initialContent = "package sample\npublic fun initial(): Int = 1\n"
        val updatedContent = "package sample\npublic fun updated(): Int = 2\n"
        try {
            val missingDetails = probeTargetKotlinFile(target)
            assertFalse(missingDetails.exists)
            assertNull(missingDetails.resolvedRealPath)
            if (isJvmWindowsHost()) {
                assertTrue(missingDetails.win32CreationDisposition != 0u)
            } else {
                assertTrue(missingDetails.posixOpenFlags != 0)
            }

            writeNew(target, initialContent)
            assertFailsWith<Exception> {
                writeNew(target, updatedContent)
            }

            val existingDetails = probeTargetKotlinFile(target)
            assertTrue(existingDetails.exists)
            assertTrue(existingDetails.isRegularFile)
            assertFalse(existingDetails.isDirectory)
            assertFalse(existingDetails.isSymbolicLink)
            assertTrue(existingDetails.isReadable)
            assertTrue(existingDetails.isWritable)
            assertFalse(existingDetails.isReadOnly)
            assertNotNull(existingDetails.resolvedRealPath)
            assertEquals(initialContent.encodeToByteArray().size.toLong(), existingDetails.sizeBytes)

            writeOverwrite(target, updatedContent)
            assertEquals(updatedContent, readInput(target))
        } finally {
            SystemFileSystem.delete(KmPath(target), mustExist = false)
        }
    }

    @Test
    fun probeTargetKotlinFileHandlesCaseInsensitivePathsWithoutFalseSymlink() {
        val base = prepareScratchDir()
        val suffix = randomLong().toULong().toString()
        val upperTarget = base.resolve("JvmCaseProbe$suffix.kt").toString()
        val lowerAlias = base.resolve("jvmcaseprobe$suffix.kt").toString()
        val initialContent = "package sample\npublic fun initialCase(): Int = 1\n"
        val updatedContent = "package sample\npublic fun updatedCase(): Int = 2\n"
        try {
            writeNew(upperTarget, initialContent)
            val lowerDetails = probeTargetKotlinFile(lowerAlias)
            assertFalse(lowerDetails.isSymbolicLink)
            if (lowerDetails.exists) {
                assertTrue(lowerDetails.isRegularFile)
                writeOverwrite(lowerAlias, updatedContent)
                assertEquals(updatedContent, readInput(upperTarget))
            }
        } finally {
            SystemFileSystem.delete(KmPath(upperTarget), mustExist = false)
            SystemFileSystem.delete(KmPath(lowerAlias), mustExist = false)
        }
    }

    @Test
    fun discoverExternalCrateAbiFromDiskFallsBackToGradlePropertiesForSubpackageCrate() {
        val base = prepareScratchDir()
        val suffix = randomLong().toULong().toString()
        val repoRoot = base.resolve("gradle-props-$suffix")
        val encodeDir = repoRoot.resolve("src/common/commonMain/kotlin/io/github/kotlinmania/objc2/encode/encoding")
        val runtimeDir = repoRoot.resolve("src/common/commonMain/kotlin/io/github/kotlinmania/objc2/runtime")
        val gradlePropsPath = repoRoot.resolve("gradle.properties").toString()
        val encodingKtPath = encodeDir.resolve("Encoding.kt").toString()
        val anchorPath = runtimeDir.resolve("RuntimeStructs.kt").toString()
        val crateNamespaces = mapOf("objc2Encode" to "io.github.kotlinmania.objc2.encode")
        try {
            listOf(encodeDir, runtimeDir).forEach { dir ->
                SystemFileSystem.createDirectories(dir, mustCreate = false)
            }
            writeOverwrite(
                gradlePropsPath,
                "project.namespace=io.github.kotlinmania.objc2\ncrate.objc2_encode=io.github.kotlinmania.objc2.encode\n",
            )
            writeOverwrite(
                encodingKtPath,
                "package io.github.kotlinmania.objc2.encode.encoding\npublic sealed class Encoding\n",
            )
            writeOverwrite(
                anchorPath,
                "package io.github.kotlinmania.objc2.runtime\npublic class AnyObject\n",
            )

            val scan = discoverExternalCrateAbiFromDisk(anchorPath, crateNamespaces)
            val encodeSyms = scan.symbolPackages["objc2Encode"].orEmpty()
            assertEquals(
                listOf("io.github.kotlinmania.objc2.encode.encoding"),
                encodeSyms["Encoding"],
            )
        } finally {
            listOf(encodingKtPath, anchorPath, gradlePropsPath).forEach { path ->
                SystemFileSystem.delete(KmPath(path), mustExist = false)
            }
        }
    }

    @Test
    fun discoverExternalCrateAbiFromDiskFindsMultiCrateSymbolsAndInvalidatesOnNewFiles() {
        val base = prepareScratchDir()
        val suffix = randomLong().toULong().toString()
        val repoRoot = base.resolve("multi-crate-$suffix")
        val coreRoot = repoRoot.resolve("src/common/commonMain/kotlin/io/github/kotlinmania/rustlang/core")
        val maybeUninitDir = coreRoot.resolve("mem/maybeuninit")
        val peekableDir = coreRoot.resolve("iter/adapters/peekable")
        val nonNullDir = coreRoot.resolve("ptr/nonnull")
        val ioDir = coreRoot.resolve("io")
        val allocBufferDir =
            repoRoot.resolve("src/common/commonMain/kotlin/io/github/kotlinmania/rustlang/alloc/io/buffered/bufreader/buffer")
        val rustKotlinPropsPath = repoRoot.resolve("rustkotlin.properties").toString()
        val maybeUninitPath = maybeUninitDir.resolve("MaybeUninit.kt").toString()
        val peekablePath = peekableDir.resolve("Peekable.kt").toString()
        val nonNullPath = nonNullDir.resolve("NonNull.kt").toString()
        val errorPath = ioDir.resolve("Error.kt").toString()
        val borrowedBufPath = ioDir.resolve("BorrowedBuf.kt").toString()
        val anchorPath = allocBufferDir.resolve("Buffer.kt").toString()
        val crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core")
        try {
            listOf(maybeUninitDir, peekableDir, nonNullDir, ioDir, allocBufferDir).forEach { dir ->
                SystemFileSystem.createDirectories(dir, mustCreate = false)
            }
            writeOverwrite(
                rustKotlinPropsPath,
                "project.namespace=io.github.kotlinmania.rustlang\ncrate.core=io.github.kotlinmania.rustlang.core\n",
            )
            writeOverwrite(
                maybeUninitPath,
                "package io.github.kotlinmania.rustlang.core.mem.maybeuninit\npublic class MaybeUninit<T>\n",
            )
            writeOverwrite(
                peekablePath,
                "package io.github.kotlinmania.rustlang.core.iter.adapters.peekable\npublic class Peekable<I>\n",
            )
            writeOverwrite(
                nonNullPath,
                "package io.github.kotlinmania.rustlang.core.ptr.nonnull\npublic class NonNull<T>\n",
            )
            writeOverwrite(
                errorPath,
                "package io.github.kotlinmania.rustlang.core.io\npublic class ErrorKind\n",
            )
            writeOverwrite(
                anchorPath,
                "package io.github.kotlinmania.rustlang.alloc.io.buffered.bufreader.buffer\npublic class Buffer\n",
            )

            val firstScan = discoverExternalCrateAbiFromDisk(anchorPath, crateNamespaces)
            val firstCore = firstScan.symbolPackages["core"].orEmpty()
            assertEquals(
                listOf("io.github.kotlinmania.rustlang.core.mem.maybeuninit"),
                firstCore["MaybeUninit"],
            )
            assertEquals(
                listOf("io.github.kotlinmania.rustlang.core.iter.adapters.peekable"),
                firstCore["Peekable"],
            )
            assertEquals(
                listOf("io.github.kotlinmania.rustlang.core.ptr.nonnull"),
                firstCore["NonNull"],
            )
            assertEquals(
                listOf("io.github.kotlinmania.rustlang.core.io"),
                firstCore["ErrorKind"],
            )
            assertNull(firstCore["BorrowedBuf"])

            writeOverwrite(
                borrowedBufPath,
                "package io.github.kotlinmania.rustlang.core.io\npublic class BorrowedBuf\n",
            )

            val secondScan = discoverExternalCrateAbiFromDisk(anchorPath, crateNamespaces)
            val secondCore = secondScan.symbolPackages["core"].orEmpty()
            assertEquals(
                listOf("io.github.kotlinmania.rustlang.core.io"),
                secondCore["BorrowedBuf"],
            )
        } finally {
            listOf(
                borrowedBufPath,
                errorPath,
                nonNullPath,
                peekablePath,
                maybeUninitPath,
                anchorPath,
                rustKotlinPropsPath,
            ).forEach { path ->
                SystemFileSystem.delete(KmPath(path), mustExist = false)
            }
        }
    }

    @Test
    fun includeBytesAndIncludeStrLowerEmptySmallLargeAndConcatPayloads() {
        val base = prepareScratchDir()
        val suffix = randomLong().toULong().toString()
        val caseDir = base.resolve("include-$suffix")
        val subDir = caseDir.resolve("sub")
        SystemFileSystem.createDirectories(subDir, mustCreate = false)
        val rustPath = caseDir.resolve("lib.rs")
        val emptyPath = caseDir.resolve("empty.bin")
        val smallBinPath = caseDir.resolve("small.bin")
        val largeBinPath = caseDir.resolve("large.bin")
        val concatBinPath = subDir.resolve("concat.bin")
        val smallTxtPath = caseDir.resolve("small.txt")
        val largeTxtPath = caseDir.resolve("large.txt")
        val largeBytes = ByteArray(65_000) { idx -> ((idx * 37 + 11) and 0xFF).toByte() }
        val smallBytes = byteArrayOf(0x00, 0x01, 0x7F, (-128).toByte(), (-1).toByte())
        val concatBytes = byteArrayOf(0x42, 0x7E, (-42).toByte())
        val smallText = "line1 \"quote\" \$var\nline2 café \uD83D\uDE80"
        val largeText = "0123456789abcdef".repeat(3_500)
        try {
            SystemFileSystem.writeBytes(emptyPath, byteArrayOf())
            SystemFileSystem.writeBytes(smallBinPath, smallBytes)
            SystemFileSystem.writeBytes(largeBinPath, largeBytes)
            SystemFileSystem.writeBytes(concatBinPath, concatBytes)
            SystemFileSystem.writeString(smallTxtPath, smallText)
            SystemFileSystem.writeString(largeTxtPath, largeText)

            val rustSource =
                """
                pub fn empty_bytes() -> &'static [u8] {
                    include_bytes!("empty.bin")
                }

                pub fn small_bytes() -> &'static [u8] {
                    include_bytes!("small.bin")
                }

                pub fn large_bytes() -> &'static [u8] {
                    include_bytes!("large.bin")
                }

                pub fn concat_bytes() -> &'static [u8] {
                    include_bytes!(concat!("sub/", "concat.bin"))
                }

                pub fn small_text() -> &'static str {
                    include_str!("small.txt")
                }

                pub fn large_text() -> &'static str {
                    include_str!("large.txt")
                }
                """.trimIndent()
            val kt =
                renderSingleKotlinFile(
                    rustSource,
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.sample",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.sample",
                        sourceFilePath = rustPath.toString(),
                    ),
                ).text

            assertContains(kt, "import kotlin.io.encoding.Base64")
            assertContains(kt, "return emptyList()")
            assertContains(kt, "Base64.decode(\"${Base64.Default.encode(smallBytes)}\").map { it.toUByte() }")
            assertContains(kt, "Base64.decode(\"${Base64.Default.encode(concatBytes)}\").map { it.toUByte() }")
            assertContains(kt, "return \"line1 \\\"quote\\\" \\\$var\\nline2 café \uD83D\uDE80\"")

            val largeEncoded = Base64.Default.encode(largeBytes)
            assertTrue(largeEncoded.length > 80_000)
            assertContains(kt, "Base64.decode(\n")
            assertContains(kt, "buildString {")
            val chunkLiterals = Regex("append\\(\"([^\"]*)\"\\)").findAll(kt).map { it.groupValues[1] }.toList()
            assertTrue(chunkLiterals.size >= 4, "Expected chunked appends for large binary + string: $chunkLiterals")
            assertTrue(chunkLiterals.all { it.length <= 48_000 })
            val firstEncoded = Base64.Default.encode(largeBytes).substring(0, 48_000)
            assertContains(kt, "append(\"$firstEncoded\")")
        } finally {
            listOf(largeTxtPath, smallTxtPath, concatBinPath, largeBinPath, smallBinPath, emptyPath, rustPath).forEach {
                SystemFileSystem.delete(it, mustExist = false)
            }
            SystemFileSystem.delete(subDir, mustExist = false)
            SystemFileSystem.delete(caseDir, mustExist = false)
        }
    }

    @Test
    fun transparentBoolNewtypeWithSplitSubmoduleAliasBridgesAcrossNativeJvmAndJs() {
        val sources =
            linkedMapOf(
                "lib.rs" to
                    """
                    pub mod runtime;
                    pub mod ffi;
                    """.trimIndent(),
                "runtime/mod.rs" to
                    """
                    pub mod bool;
                    """.trimIndent(),
                "runtime/bool.rs" to
                    """
                    mod inner {
                        pub(crate) type BOOL = bool;
                    }
                    #[repr(transparent)]
                    pub struct Bool {
                        value: inner::BOOL,
                    }
                    """.trimIndent(),
                "ffi/class.rs" to
                    """
                    use crate::runtime::bool::Bool;
                    extern "C" {
                        pub fn check(b: Bool) -> Bool;
                    }
                    """.trimIndent(),
            )
        val written =
            runSplitCrateCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        "-p",
                        "io.github.kotlinmania.objc2",
                        "-o",
                        "proj/src/common/commonMain/kotlin/io/github/kotlinmania/objc2",
                        "crate/src",
                    ),
                sources = sources.mapKeys { "crate/src/${it.key}" },
                dirRoot = "crate/src",
                metadataStripPrefix = "crate/src/",
                rustKotlinProperties =
                    RustKotlinProperties(
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.objc2",
                        projectName = "objc2-kotlin",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                        projectFfiName = "Objc2",
                    ),
            )
        val nativeActuals =
            written.entries.firstOrNull { it.key.endsWith("ClassNativeActuals.kt") }?.value
                ?: error("Missing ClassNativeActuals.kt in ${written.keys}")
        val jvmActuals =
            written.entries.firstOrNull { it.key.endsWith("ClassJvmActuals.kt") }?.value
                ?: error("Missing ClassJvmActuals.kt in ${written.keys}")
        val jsActuals =
            written.entries.firstOrNull { it.key.endsWith("ClassJsActuals.kt") }?.value
                ?: error("Missing ClassJsActuals.kt in ${written.keys}")

        assertContains(nativeActuals, "Bool(objc2FfiClsClassCheck(b.value))")
        assertContains(jvmActuals, "Bool(FfiClsClassJniBridge.objc2FfiClsClassCheck(b.value))")
        assertContains(jsActuals, "if (ffiClsClassNapiAddon != null) Bool((ffiClsClassNapiAddon.objc2FfiClsClassCheck(b.value) as Boolean))")
        assertFalse(nativeActuals.contains("Bool()"))
        assertFalse(jvmActuals.contains("Bool()"))
        assertFalse(jsActuals.contains(": Bool =\n    throw UnsupportedOperationException"))
    }
}
