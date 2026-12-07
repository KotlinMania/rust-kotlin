package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.files.resolve
import io.github.kotlinmania.io.files.writeBytes
import io.github.kotlinmania.io.files.writeString
import io.github.kotlinmania.rand.randomLong
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.File
import java.net.URLClassLoader
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import io.github.kotlinmania.io.files.Path as KmPath

class JvmGeneratedCodeCompileProbeTest {
    private val scratchBase = KmPath("build/test-scratch/generated-compile-probe")

    private fun deleteRecursively(path: KmPath) {
        val meta = SystemFileSystem.metadataOrNull(path) ?: return
        if (meta.isDirectory) {
            for (child in SystemFileSystem.list(path)) {
                deleteRecursively(child)
            }
        }
        SystemFileSystem.delete(path, mustExist = false)
    }

    private fun compileGeneratedKotlinFiles(
        sourceFiles: List<File>,
        outDir: File,
    ) {
        outDir.mkdirs()
        val diagnostics = mutableListOf<String>()
        val collector =
            object : MessageCollector {
                private var hasErr = false

                override fun clear() {
                    diagnostics.clear()
                    hasErr = false
                }

                override fun hasErrors(): Boolean = hasErr

                override fun report(
                    severity: CompilerMessageSeverity,
                    message: String,
                    location: CompilerMessageSourceLocation?,
                ) {
                    if (severity.isError || severity.isWarning) {
                        val loc = location?.let { "${it.path}:${it.line}:${it.column}: " }.orEmpty()
                        diagnostics += "[${severity.name}] $loc$message"
                    }
                    if (severity.isError) hasErr = true
                }
            }
        val cp = System.getProperty("java.class.path")
        val args =
            K2JVMCompiler().createArguments().apply {
                freeArgs = sourceFiles.map { it.absolutePath }
                destination = outDir.absolutePath
                classpath = cp
                noStdlib = true
                jvmTarget = "21"
                allWarningsAsErrors = true
                optIn = arrayOf("kotlin.ExperimentalUnsignedTypes")
            }
        val exitCode = K2JVMCompiler().exec(collector, Services.EMPTY, args)
        assertEquals(
            ExitCode.OK,
            exitCode,
            "Generated Kotlin failed to compile cleanly against rust-lang-kotlin 0.3.4:\n${diagnostics.joinToString("\n")}",
        )
    }

    @Test
    fun tD7621f98GeneratedVecCallerAndCalleeCompileAndShareInstanceAgainstRustLang034() {
        val devLayoutRs =
            """
            pub struct Glyph {
                pub code: u32,
            }

            pub fn layout_paragraph(max_width: f32, target: &mut Vec<Glyph>) {
                target.push(Glyph { code: 42 });
                target.push(Glyph { code: max_width as u32 });
            }
            """.trimIndent()
        val devBenchRs =
            """
            use crate::dev::layout::layout_paragraph;

            fn run_iter<F: FnMut()>(mut f: F) {
                f();
            }

            pub fn run_layout_probe() -> u32 {
                let mut glyphs = vec![];
                run_iter(|| {
                    glyphs.clear();
                    layout_paragraph(600.0, &mut glyphs);
                });
                let first_len = glyphs.len() as u32;
                let first_sum = glyphs[0].code + glyphs[1].code;
                run_iter(|| {
                    glyphs.clear();
                    layout_paragraph(750.0, &mut glyphs);
                });
                let mut drained_sum: u32 = 0;
                for g in glyphs.drain(..) {
                    drained_sum += g.code;
                }
                let after_drain_len = glyphs.len() as u32;
                first_len * 100000 + first_sum * 100 + drained_sum + after_drain_len * 1000000
            }
            """.trimIndent()

        val meta =
            buildCrateRawAbiMetadataFromSources(
                sources = listOf("dev/src/layout.rs" to devLayoutRs, "dev/benches/layout.rs" to devBenchRs),
                rawAbiMode = false,
                splitModuleRoots = true,
                stripCargoContainerDirs = true,
            )
        val calleeKt =
            renderSingleKotlinFile(
                devLayoutRs,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.probe.dev.layout",
                    projectNamespace = "io.github.kotlinmania.probe",
                    sourceFilePath = "tmp/probe/dev/src/layout.rs",
                    isBatchCrateOutput = true,
                    crateSymbolSubpackages = meta.symbolSubpackages,
                    crateFnParamNumericKinds = meta.fnParamNumericKinds,
                    crateFnParamSimpleTypes = meta.fnParamSimpleTypes,
                    crateStructFieldNames = meta.structFieldNames,
                    crateStructFieldTypes = meta.structFieldTypes,
                ),
            ).text
        val callerKt =
            renderSingleKotlinFile(
                devBenchRs,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.probe.dev.benches.layout",
                    projectNamespace = "io.github.kotlinmania.probe",
                    sourceFilePath = "tmp/probe/dev/benches/layout.rs",
                    isBatchCrateOutput = true,
                    crateSymbolSubpackages = meta.symbolSubpackages,
                    crateFnParamNumericKinds = meta.fnParamNumericKinds,
                    crateFnParamSimpleTypes = meta.fnParamSimpleTypes,
                    crateStructFieldNames = meta.structFieldNames,
                    crateStructFieldTypes = meta.structFieldTypes,
                ),
            ).text

        assertContains(calleeKt, "import io.github.kotlinmania.rustlang.alloc.alloc.Global")
        assertContains(calleeKt, "import io.github.kotlinmania.rustlang.alloc.vec.Vec")
        assertContains(calleeKt, "target: Vec<Glyph, Global>")
        assertContains(callerKt, "import io.github.kotlinmania.rustlang.alloc.vec.Vec")
        assertContains(callerKt, "import io.github.kotlinmania.rustlang.alloc.vec.new")
        assertContains(callerKt, "import io.github.kotlinmania.probe.dev.layout.Glyph")
        assertContains(callerKt, "val glyphs = Vec.new<Glyph>()")
        assertContains(callerKt, "glyphs.asSlice().also { glyphs.clear() }")
        assertEquals(false, callerKt.contains("0 until 0"), "Vec::drain(..) must never lower to 0 until 0:\n$callerKt")

        SystemFileSystem.createDirectories(scratchBase, mustCreate = false)
        val tempRoot = SystemFileSystem.resolve(scratchBase).resolve("t_d7621f98-${randomLong().toULong()}")
        try {
            val srcDir = tempRoot.resolve("src")
            val classesDir = tempRoot.resolve("classes")
            SystemFileSystem.createDirectories(srcDir, mustCreate = false)
            val calleeFile = srcDir.resolve("DevLayout.kt")
            val callerFile = srcDir.resolve("BenchLayout.kt")
            SystemFileSystem.writeString(calleeFile, calleeKt)
            SystemFileSystem.writeString(callerFile, callerKt)

            compileGeneratedKotlinFiles(
                sourceFiles = listOf(File(calleeFile.toString()), File(callerFile.toString())),
                outDir = File(classesDir.toString()),
            )

            URLClassLoader(arrayOf(File(classesDir.toString()).toURI().toURL()), this::class.java.classLoader).use { loader ->
                val cls = loader.loadClass("io.github.kotlinmania.probe.dev.benches.layout.BenchLayoutKt")
                val method = cls.declaredMethods.single { it.name.startsWith("runLayoutProbe") && it.parameterCount == 0 }
                val rawResult = method.invoke(null) as Int
                // first_len=2, first_sum=42+600=642, drained_sum=42+750=792, after_drain_len=0
                // 2*100000 + 642*100 + 792 + 0*1000000 = 264992
                assertEquals(264992, rawResult, "Caller and callee must mutate the same shared Vec<Glyph, Global> instance and drain(..) must empty it")
            }
        } finally {
            deleteRecursively(tempRoot)
        }
    }

    @Test
    fun t58677261IncludeBytesHighBitPayloadCompilesAndPreservesUnsignedBytes() {
        SystemFileSystem.createDirectories(scratchBase, mustCreate = false)
        val tempRoot = SystemFileSystem.resolve(scratchBase).resolve("t_58677261-${randomLong().toULong()}")
        try {
            val rsDir = tempRoot.resolve("rs")
            val srcDir = tempRoot.resolve("src")
            val classesDir = tempRoot.resolve("classes")
            SystemFileSystem.createDirectories(rsDir, mustCreate = false)
            SystemFileSystem.createDirectories(srcDir, mustCreate = false)

            val payloadPath = rsDir.resolve("data.bin")
            val rawBytes = byteArrayOf(0x00, 0x7f, 0x80.toByte(), 0xfe.toByte(), 0xff.toByte())
            SystemFileSystem.writeBytes(payloadPath, rawBytes)

            val rustSource =
                """
                pub const PAYLOAD: &[u8] = include_bytes!("data.bin");

                pub fn payload_unsigned_sum() -> u32 {
                    let mut sum: u32 = 0;
                    for b in PAYLOAD {
                        sum += *b as u32;
                    }
                    sum
                }
                """.trimIndent()
            val rustPath = rsDir.resolve("probe.rs")
            SystemFileSystem.writeString(rustPath, rustSource)

            val generatedKt =
                renderSingleKotlinFile(
                    rustSource,
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.probe.bytes",
                        projectNamespace = "io.github.kotlinmania.probe",
                        sourceFilePath = rustPath.toString(),
                    ),
                ).text
            assertContains(generatedKt, "public val PAYLOAD: List<UByte> =")
            assertContains(generatedKt, ".map { it.toUByte() }")

            val ktFile = srcDir.resolve("IncludeBytesProbe.kt")
            SystemFileSystem.writeString(ktFile, generatedKt)
            compileGeneratedKotlinFiles(
                sourceFiles = listOf(File(ktFile.toString())),
                outDir = File(classesDir.toString()),
            )

            URLClassLoader(arrayOf(File(classesDir.toString()).toURI().toURL()), this::class.java.classLoader).use { loader ->
                val cls = loader.loadClass("io.github.kotlinmania.probe.bytes.IncludeBytesProbeKt")
                val sumMethod = cls.declaredMethods.single { it.name.startsWith("payloadUnsignedSum") }
                val rawSum = sumMethod.invoke(null) as Int
                // 0 + 127 + 128 + 254 + 255 = 764
                assertEquals(764, rawSum, "include_bytes! must preserve unsigned bytes > 0x7f without sign extension")
            }
        } finally {
            deleteRecursively(tempRoot)
        }
    }
}
