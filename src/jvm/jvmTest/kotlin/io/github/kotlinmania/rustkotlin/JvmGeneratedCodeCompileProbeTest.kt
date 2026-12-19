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
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.fail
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
        commonSources: List<File> = emptyList(),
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
                if (commonSources.isNotEmpty()) {
                    multiPlatform = true
                    expectActualClasses = true
                    this.commonSources = commonSources.map { it.absolutePath }.toTypedArray()
                }
            }
        val exitCode = K2JVMCompiler().exec(collector, Services.EMPTY, args)
        assertEquals(
            ExitCode.OK,
            exitCode,
            "Generated Kotlin failed to compile cleanly:\n${diagnostics.joinToString("\n")}",
        )
    }

    @Test
    fun localReprCStructObservesForeignWritesAndKeepsRustFieldUpdates() {
        val suffix = randomLong().toULong().toString()
        val root = File(scratchBase.toString(), "local-repr-c-$suffix").absoluteFile
        val namespace = "io.github.kotlinmania.localreprcprobe"
        val ffiName = "localreprcprobe"
        val probeRust =
            """
            pub fn read_back() -> u32 {
                #[repr(C)]
                struct Aggregate {
                    first: u32,
                    second: u32,
                }

                unsafe extern "C" {
                    #[link_name = "memset"]
                    fn fill_bytes(value: *mut Aggregate, byte: i32, count: usize) -> *mut Aggregate;
                }

                let mut value = Aggregate { first: 0, second: 11 };
                assert_eq!(unsafe { fill_bytes(&mut value, 1, 4); 0 }, 0);
                assert_eq!(value.first, 0x01010101u32);
                value.second += 7;
                unsafe { fill_bytes(&mut value, 2, 4); }
                value.first + value.second
            }
            """.trimIndent()

        fun runProbe(command: List<String>, label: String) {
            val log = File(root, "$label.log")
            val process =
                ProcessBuilder(command)
                    .directory(root)
                    .redirectErrorStream(true)
                    .redirectOutput(log)
                    .start()
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("The $label process timed out:\n${log.readText()}")
            }
            assertEquals(0, process.exitValue(), log.readText())
        }

        try {
            root.mkdirs()
            val kotlinOutputPath = "$root/src/jvm/jvmMain/kotlin/${namespace.replace('.', '/')}/Aggregate.kt"
            val translated =
                renderSingleKotlinFile(
                    probeRust,
                    FileHeaderContext(
                        packageName = namespace,
                        projectNamespace = namespace,
                        projectFfiName = ffiName,
                        portLintSourcePath = "aggregate.rs",
                        kotlinOutputPath = kotlinOutputPath,
                    ),
                )
            assertContains(translated.text, "stackFrame.alloc(")
            val nativeCallStorage =
                Regex("""\bfillBytes\((localStorage\w+)\.asMutPtr\(\),""")
                    .findAll(translated.text)
                    .map { it.groupValues[1] }
                    .toList()
            assertEquals(2, nativeCallStorage.size, translated.text)
            assertEquals(1, nativeCallStorage.distinct().size, translated.text)
            assertContains(translated.text, "withStackFrame { stackFrame ->")
            val main = File(root, "Aggregate.kt").apply { writeText(translated.text) }
            val bridge = translated.companionFiles.single { it.kind == CompanionInteropKind.JvmKotlinActuals }
            val bridgeSource = File(root, bridge.relativePath.substringAfterLast('/')).apply { writeText(bridge.content) }
            val native = translated.companionFiles.single { it.kind == CompanionInteropKind.JniCSource }
            val nativeSource = File(root, native.relativePath.substringAfterLast('/')).apply { writeText(native.content) }
            val jniInclude = File(System.getProperty("java.home"), "include")
            val os = System.getProperty("os.name")
            val jniPlatform =
                when {
                    os.startsWith("Mac") -> "darwin"
                    os.startsWith("Linux") -> "linux"
                    os.startsWith("Windows") -> "win32"
                    else -> fail("No JNI include directory mapping for $os")
                }
            val library = File(root, System.mapLibraryName("${ffiName}_jni"))
            runProbe(
                buildList {
                    addAll(listOf("cc", "-shared", "-I", jniInclude.path, "-I", File(jniInclude, jniPlatform).path))
                    if (jniPlatform != "win32") add("-fPIC")
                    addAll(listOf(nativeSource.path, "-o", library.path))
                    if (jniPlatform == "linux") add("-ldl")
                },
                "jni-compile",
            )

            val probe =
                File(root, "Probe.kt").apply {
                    writeText("package $namespace\nfun main() { check(readBack() == 0x02020202u + 18u) }\n")
                }
            val compiled = File(root, "classes")
            compileGeneratedKotlinFiles(listOf(main, bridgeSource, probe), compiled)
            val javaCommand =
                ProcessHandle
                    .current()
                    .info()
                    .command()
                    .orElseThrow()
            val classpath = compiled.path + File.pathSeparator + System.getProperty("java.class.path")
            val libraries = root.path + File.pathSeparator + System.getProperty("java.library.path")
            runProbe(listOf(javaCommand, "-Djava.library.path=$libraries", "-classpath", classpath, "$namespace.ProbeKt"), "writeback")
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun readingFromSharedSliceAdvancesTheCallersMutableBorrow() {
        val sourceRoot = "/slice-reader/src"
        val namespace = "io.github.kotlinmania.slicereaderprobe"
        val sources =
            mapOf(
                "$sourceRoot/lib.rs" to "pub mod traits; pub mod impls; pub mod caller;",
                "$sourceRoot/traits.rs" to
                    """
                    pub trait Read {
                        fn read(&mut self, buf: &mut [u8]) -> Result<usize, u8>;
                    }
                    """.trimIndent(),
                "$sourceRoot/impls.rs" to
                    """
                    use core::cmp;
                    use crate::traits::Read;

                    impl Read for &[u8] {
                        fn read(&mut self, buf: &mut [u8]) -> Result<usize, u8> {
                            let amt = cmp::min(buf.len(), self.len());
                            let (a, b) = self.split_at(amt);
                            if amt == 1 {
                                buf[0] = a[0];
                            } else {
                                buf[..amt].copy_from_slice(a);
                            }
                            *self = b;
                            Ok(amt)
                        }
                    }
                    """.trimIndent(),
                "$sourceRoot/caller.rs" to
                    """
                    use crate::traits::Read;

                    pub fn read_twice(input: &[u8], first: &mut [u8], second: &mut [u8]) -> Result<(usize, usize, usize), u8> {
                        let mut remaining = input;
                        let first_count = remaining.read(first)?;
                        let second_count = remaining.read(second)?;
                        Ok((first_count, second_count, remaining.len()))
                    }
                    """.trimIndent(),
            )
        val generated =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", namespace, "-o", "/slice-reader/out", sourceRoot),
                sources = sources,
                dirRoot = sourceRoot,
                metadataStripPrefix = "$sourceRoot/",
            )
        val root = File(scratchBase.toString(), "slice-reader-${randomLong()}").apply { mkdirs() }
        try {
            val files =
                generated.entries.filter { it.key.endsWith(".kt") }.map { (path, text) ->
                    File(root, path.substringAfterLast('/')).apply { writeText(text) }
                }
            val probe =
                File(root, "SliceReaderProbe.kt").apply {
                    writeText(
                        """
                        package $namespace.verify

                        import $namespace.caller.readTwice
                        import io.github.kotlinmania.rustlang.core.array.RustArray
                        import io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts
                        import io.github.kotlinmania.rustlang.core.toUsize

                        fun verify() {
                            val bytes = RustArray.of(PrimitiveLayouts.U8, 4u.toUByte(), 7u.toUByte(), 11u.toUByte(), 16u.toUByte())
                            val first = RustArray.of(PrimitiveLayouts.U8, 0u.toUByte())
                            val second = RustArray.of(PrimitiveLayouts.U8, 0u.toUByte(), 0u.toUByte())
                            val result = readTwice(bytes, first, second)
                            check(result.okValue() == Triple(1.toUsize(), 2.toUsize(), 1.toUsize()))
                            check(first == RustArray.of(PrimitiveLayouts.U8, 4u.toUByte()))
                            check(second == RustArray.of(PrimitiveLayouts.U8, 7u.toUByte(), 11u.toUByte()))
                            check(bytes == RustArray.of(PrimitiveLayouts.U8, 4u.toUByte(), 7u.toUByte(), 11u.toUByte(), 16u.toUByte()))
                        }
                        """.trimIndent(),
                    )
                }
            val compiled = File(root, "out")
            compileGeneratedKotlinFiles(files + probe, compiled)
            URLClassLoader(arrayOf(compiled.toURI().toURL()), javaClass.classLoader).use { loader ->
                loader.loadClass("$namespace.verify.SliceReaderProbeKt").getMethod("verify").invoke(null)
            }
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun resultCallbacksSelectTheTraitImplementationByExpectedPayload() {
        val sourceRoot = "/result-conversion/src"
        val namespace = "io.github.kotlinmania.resultconversionprobe"
        val sources =
            mapOf(
                "$sourceRoot/lib.rs" to "pub mod timestamp; pub mod conversion;",
                "$sourceRoot/timestamp.rs" to
                    """
                    pub trait Decode { fn decode(value: i32) -> Self; }

                    pub struct Timestamp(i32);
                    impl Decode for Timestamp {
                        fn decode(value: i32) -> Self { Self(value) }
                    }
                    impl Timestamp {
                        pub fn stamp(&self) -> i32 { self.0 }
                    }
                    """.trimIndent(),
                "$sourceRoot/conversion.rs" to
                    """
                    use crate::timestamp::{Decode, Timestamp};

                    pub fn decode_value(value: Result<i32, u8>) -> Result<Timestamp, u8> {
                        value.map(Decode::decode)
                    }

                    pub fn decode_error(value: Result<u8, i32>) -> Result<u8, Timestamp> {
                        return value.map_err(Decode::decode);
                    }
                    """.trimIndent(),
            )
        val generated =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", namespace, "-o", "/result-conversion/out", sourceRoot),
                sources = sources,
                dirRoot = sourceRoot,
                metadataStripPrefix = "$sourceRoot/",
            )
        val root = File(scratchBase.toString(), "result-conversion-${randomLong()}").apply { mkdirs() }
        try {
            val files =
                generated.entries.filter { it.key.endsWith(".kt") }.map { (path, text) ->
                    File(root, path.substringAfterLast('/')).apply { writeText(text) }
                }
            val probe =
                File(root, "ResultConversionProbe.kt").apply {
                    writeText(
                        """
                        package $namespace.verify

                        import $namespace.conversion.decodeError
                        import $namespace.conversion.decodeValue
                        import io.github.kotlinmania.rustlang.core.result.Result

                        fun verify() {
                            check(decodeValue(Result.Ok(42)).okValue().stamp() == 42)
                            check(decodeValue(Result.Err(9u)).errValue() == 9.toUByte())
                            check(decodeError(Result.Err(17)).errValue().stamp() == 17)
                            check(decodeError(Result.Ok(4u)).okValue() == 4.toUByte())
                        }
                        """.trimIndent(),
                    )
                }
            val compiled = File(root, "out")
            compileGeneratedKotlinFiles(files + probe, compiled)
            URLClassLoader(arrayOf(compiled.toURI().toURL()), javaClass.classLoader).use { loader ->
                loader.loadClass("$namespace.verify.ResultConversionProbeKt").getMethod("verify").invoke(null)
            }
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun mutableReborrowWritesThroughToNativeStorage() {
        val root = File(scratchBase.toString(), "mutable-native-reborrow")
        root.mkdirs()
        try {
            val source =
                File(root, "Descriptors.kt").apply {
                    writeText(
                        renderSingleKotlinFile(
                            MUTABLE_DESCRIPTOR_SET_SOURCE,
                            FileHeaderContext(packageName = "io.github.kotlinmania.descriptorprobe"),
                        ).text,
                    )
                }
            val probe =
                File(root, "Probe.kt").apply {
                    writeText(
                        """
                        package io.github.kotlinmania.descriptorprobe

                        import io.github.kotlinmania.rustlang.core.intrinsics.kmDealloc
                        import io.github.kotlinmania.rustlang.core.mem.allocateNativeCell
                        import io.github.kotlinmania.rustlang.core.toUsize

                        fun verify() {
                            val layout = DescriptorSet.typeLayout()
                            val arr = io.github.kotlinmania.rustlang.core.array.RustArray.of(io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts.I32, -1, -1, -1, -1)
                            val raw = allocateNativeCell(DescriptorSet(0.toUsize(), arr), layout)
                            try {
                                check(insert(raw, 12) == 2.toUsize())
                                check(insert(raw, 21) == 4.toUsize())
                                val stored = layout.readNative(raw.rawAddress)
                                check(stored.count == 4.toUsize())
                                val expected = io.github.kotlinmania.rustlang.core.array.RustArray.of(io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts.I32, 12, -1, 21, -1)
                                check(stored.descriptors == expected)
                            } finally {
                                kmDealloc(raw.rawAddress, layout.sizeBytes, layout.alignBytes)
                            }
                        }
                        """.trimIndent(),
                    )
                }
            val out = File(root, "out")
            compileGeneratedKotlinFiles(listOf(source, probe), out)
            URLClassLoader(arrayOf(out.toURI().toURL()), javaClass.classLoader).use { loader ->
                loader.loadClass("io.github.kotlinmania.descriptorprobe.ProbeKt").getMethod("verify").invoke(null)
            }
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun explicitRustRangesPreserveTheirStoredBounds() {
        val root = File(scratchBase.toString(), "rust-range-bounds")
        root.mkdirs()
        try {
            val source =
                File(root, "Ranges.kt").apply {
                    writeText(
                        renderSingleKotlinFile(
                            """
                            use core::ops::{Range, RangeInclusive};

                            pub fn exclusive(start: usize, end: usize) -> Range<usize> { start..end }
                            pub fn inclusive(start: usize, end: usize) -> RangeInclusive<usize> { start..=end }
                            pub fn read_bounds(range: Range<usize>) -> (usize, usize) { (range.start, range.end) }
                            """.trimIndent(),
                            FileHeaderContext(packageName = "io.github.kotlinmania.rangeprobe"),
                        ).text,
                    )
                }
            val probe =
                File(root, "Probe.kt").apply {
                    writeText(
                        """
                        package io.github.kotlinmania.rangeprobe

                        import io.github.kotlinmania.rustlang.core.toUsize

                        fun verify() {
                            check(readBounds(exclusive(5.toUsize(), 3.toUsize())) == Pair(5.toUsize(), 3.toUsize()))
                            check(readBounds(exclusive(6.toUsize(), 6.toUsize())) == Pair(6.toUsize(), 6.toUsize()))
                            check(exclusive(2.toUsize(), 5.toUsize()).toList() == listOf(2, 3, 4).map { it.toUsize() })
                            check(inclusive(2.toUsize(), 5.toUsize()).toList() == listOf(2, 3, 4, 5).map { it.toUsize() })
                        }
                        """.trimIndent(),
                    )
                }
            val out = File(root, "out")
            compileGeneratedKotlinFiles(listOf(source, probe), out)
            URLClassLoader(arrayOf(out.toURI().toURL()), javaClass.classLoader).use { loader ->
                loader.loadClass("io.github.kotlinmania.rangeprobe.ProbeKt").getMethod("verify").invoke(null)
            }
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun matchesKernelCopyTupleStructsAndEvaluatesTheScrutineeOnce() {
        val rust =
            """
            pub struct FdMeta(i32);

            impl FdMeta {
                pub fn score(&self) -> i32 { self.0 + 10 }
            }

            pub struct CopyParams(FdMeta, Option<i32>);
            pub struct Dispatcher { pub evaluations: i32 }

            impl Dispatcher {
                pub fn prepare(&mut self, read: Option<i32>, write: Option<i32>) -> (CopyParams, CopyParams) {
                    self.evaluations += 1;
                    (CopyParams(FdMeta(2), read), CopyParams(FdMeta(3), write))
                }

                pub fn select(&mut self, read: Option<i32>, write: Option<i32>) -> i32 {
                    if let (CopyParams(input_meta, Some(readfd)), CopyParams(output_meta, Some(writefd))) =
                        self.prepare(read, write)
                    {
                        return input_meta.score() + output_meta.score() + readfd + writefd;
                    }
                    -1
                }
            }

            pub fn trailing_fd(params: CopyParams) -> i32 {
                match params {
                    CopyParams(.., Some(fd)) => fd,
                    _ => -1,
                }
            }
            """.trimIndent()

        val root = File(scratchBase.toString(), "kernel-copy-tuple-pattern")
        root.mkdirs()
        try {
            val source =
                File(root, "KernelCopy.kt").apply {
                    writeText(renderSingleKotlinFile(rust, FileHeaderContext(packageName = "io.github.kotlinmania.kernelcopyprobe")).text)
                }
            val probe =
                File(root, "Probe.kt").apply {
                    writeText(
                        """
                        package io.github.kotlinmania.kernelcopyprobe

                        fun verify() {
                            val dispatcher = Dispatcher(0)
                            check(dispatcher.select(7, 8) == 40)
                            check(dispatcher.evaluations == 1)
                            check(dispatcher.select(null, 8) == -1)
                            check(dispatcher.evaluations == 2)
                            check(dispatcher.select(7, null) == -1)
                            check(dispatcher.evaluations == 3)
                            check(trailingFd(dispatcher.prepare(9, 10).first) == 9)
                            check(trailingFd(dispatcher.prepare(null, 10).first) == -1)
                        }
                        """.trimIndent(),
                    )
                }
            val out = File(root, "out")
            compileGeneratedKotlinFiles(listOf(source, probe), out)
            URLClassLoader(arrayOf(out.toURI().toURL()), javaClass.classLoader).use { loader ->
                loader.loadClass("io.github.kotlinmania.kernelcopyprobe.ProbeKt").getMethod("verify").invoke(null)
            }
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun linuxMatchGuardsImportPosixFileTypeExtensions() {
        val sourceRoot = "/file-type-rust/src"
        val outputRoot = "/file-type-kotlin"
        val namespace = "io.github.kotlinmania.filetypeprobe"
        val sources =
            mapOf(
                "$sourceRoot/lib.rs" to
                    """
                    pub mod fs;
                    #[cfg(unix)]
                    pub mod unix_file_type;
                    #[cfg(target_os = "linux")]
                    pub mod kernel_copy;
                    """.trimIndent(),
                "$sourceRoot/fs.rs" to
                    """
                    pub struct FileType(pub i32);
                    pub struct Metadata(pub i32);

                    impl Metadata {
                        pub fn file_type(&self) -> FileType { FileType(self.0) }
                    }
                    """.trimIndent(),
                "$sourceRoot/unix_file_type.rs" to
                    """
                    use crate::fs::FileType;

                    pub trait FileTypeExt {
                        fn is_fifo(&self) -> bool;
                        fn is_block_device(&self) -> bool;
                        fn is_socket(&self) -> bool;
                    }

                    impl FileTypeExt for FileType {
                        fn is_fifo(&self) -> bool { self.0 == 2 }
                        fn is_block_device(&self) -> bool { self.0 == 6 }
                        fn is_socket(&self) -> bool { self.0 == 9 }
                    }
                    """.trimIndent(),
                "$sourceRoot/kernel_copy.rs" to
                    """
                    use crate::fs::Metadata;
                    use crate::unix_file_type::FileTypeExt as _;

                    pub enum Origin { Details(Metadata), Other }

                    pub fn fifo(metadata: Metadata) -> bool {
                        metadata.file_type().is_fifo()
                    }

                    pub fn supports_sendfile(origin: Origin) -> bool {
                        match origin {
                            Origin::Details(metadata) if metadata.file_type().is_block_device() || metadata.file_type().is_socket() => true,
                            _ => false,
                        }
                    }
                    """.trimIndent(),
            )
        val files =
            runSplitCrateCommand(
                args = arrayOf("translate", "-r", "-p", namespace, "-o", outputRoot, sourceRoot),
                sources = sources,
                dirRoot = sourceRoot,
                metadataStripPrefix = "$sourceRoot/",
                initialExistingFiles = mapOf("$outputRoot/build.gradle.kts" to ""),
            )
        val packagePath = namespace.replace('.', '/')
        val metadata = files.getValue("$outputRoot/src/common/commonMain/kotlin/$packagePath/fs/Fs.kt")
        val extensions = files.getValue("$outputRoot/src/native/posix/posixMain/kotlin/$packagePath/unixfiletype/UnixFileType.kt")
        val consumer = files.getValue("$outputRoot/src/native/linux/linuxMain/kotlin/$packagePath/kernelcopy/KernelCopy.kt")
        for (method in listOf("isFifo", "isBlockDevice", "isSocket")) {
            assertContains(consumer, "import $namespace.unixfiletype.$method")
        }
        val root = File(scratchBase.toString(), "posix-file-type-guard")
        root.mkdirs()
        try {
            val kotlinSources =
                listOf("Fs.kt" to metadata, "UnixFileType.kt" to extensions, "KernelCopy.kt" to consumer)
                    .map { (name, content) -> File(root, name).apply { writeText(content) } }
            val probe =
                File(root, "Probe.kt").apply {
                    writeText(
                        """
                        package $namespace.verify

                        import $namespace.fs.Metadata
                        import $namespace.kernelcopy.Origin
                        import $namespace.kernelcopy.fifo
                        import $namespace.kernelcopy.supportsSendfile

                        fun verify() {
                            check(fifo(Metadata(2)))
                            check(!fifo(Metadata(6)))
                            check(supportsSendfile(Origin.Details(Metadata(6))))
                            check(supportsSendfile(Origin.Details(Metadata(9))))
                            check(!supportsSendfile(Origin.Details(Metadata(2))))
                            check(!supportsSendfile(Origin.Other))
                        }
                        """.trimIndent(),
                    )
                }
            val out = File(root, "out")
            compileGeneratedKotlinFiles(kotlinSources + probe, out)
            URLClassLoader(arrayOf(out.toURI().toURL()), javaClass.classLoader).use { loader ->
                loader.loadClass("$namespace.verify.ProbeKt").getMethod("verify").invoke(null)
            }
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun ownedRustStringUsesTheStandardPreludeAndMutatesTheCaller() {
        val namespace = "io.github.kotlinmania.ownedstringprobe"
        val sourceRoot = "/owned-string/src"
        val sources =
            mapOf(
                "$sourceRoot/lib.rs" to
                    """
                    #![no_std]
                    #![feature(prelude_import)]
                    extern crate alloc;
                    extern crate std;
                    #[prelude_import]
                    use std::prelude::rust_2024::*;
                    pub mod buffer;
                    pub mod shadow;
                    """.trimIndent(),
                "$sourceRoot/buffer.rs" to
                    """
                    use alloc::string::{String as Owned, ToString};
                    use core::cell::RefCell;
                    use core::fmt::Write;
                    use std::ffi::{OsStr, OsString};

                    pub fn fresh() -> String {
                        let mut text = String::new();
                        text.try_reserve_exact(24).unwrap();
                        text.push_str("é");
                        text
                    }

                    pub fn append(text: &mut Owned, suffix: &str) -> usize {
                        text.try_reserve(8).unwrap();
                        *text += suffix;
                        unsafe { text.as_mut_vec().push(b'!'); }
                        text.len()
                    }

                    pub fn extend_from_rust(text: &mut Owned) -> usize {
                        append(text, "🦀")
                    }

                    pub fn borrowed(text: &Owned) -> &str { text.as_str() }

                    pub fn from_borrowed(text: &str) -> std::string::String { std::string::String::from(text) }

                    pub fn reserve_only(capacity: usize) -> alloc::string::String {
                        alloc::string::String::with_capacity(capacity)
                    }

                    pub fn from_trait(text: &str) -> String { ToString::to_string(text) }

                    pub fn copy_owned(text: &Owned) -> String { text.to_string() }

                    pub fn lowercase_owned(text: &Owned) -> String { text.to_lowercase() }

                    pub fn parse_owned(text: &Owned) -> Result<i32, String> {
                        text.parse::<i32>().map_err(|error| error.to_string())
                    }

                    pub fn from_os(text: OsString) -> Result<String, OsString> { text.into_string() }

                    pub fn own_os(text: &OsStr) -> OsString { text.to_owned() }

                    pub fn clone_os(text: &OsString) -> OsString { text.clone() }

                    pub fn borrow_os<T: AsRef<OsStr> + ?Sized>(value: &T) -> &OsStr { value.as_ref() }

                    pub struct Label { pub marker: u8 }
                    impl ToString for Label {
                        fn to_string(&self) -> String { "東京".to_owned() }
                    }

                    pub fn display_label<T: ToString>(label: &T) -> String { label.to_string() }

                    pub fn formatted_and_written(text: &str) -> String {
                        let mut output = format!("[{}]", text);
                        write!(&mut output, "✓").unwrap();
                        output
                    }

                    pub fn collect_repeated() -> String {
                        core::iter::repeat('🦀').take(2).collect::<String>()
                    }

                    pub fn append_through_guard(text: &RefCell<Owned>) {
                        let mut guard = text.borrow_mut();
                        guard.push('🦀');
                    }

                    pub fn decode(bytes: Vec<u8>) -> Result<String, std::string::FromUtf8Error> {
                        String::from_utf8(bytes)
                    }

                    pub enum Message { Msg(String) }

                    pub fn make_message(text: &str) -> Message {
                        Message::Msg(format!("[{}]", text).into())
                    }
                    """.trimIndent(),
                "$sourceRoot/shadow.rs" to
                    """
                    #![no_implicit_prelude]
                    pub struct String { pub len: u32 }
                    impl String {
                        pub fn new() -> String { String { len: 17 } }
                    }
                    pub fn shadowed() -> String { String::new() }
                    pub fn local_borrowed(text: &str) -> &str { text }
                    """.trimIndent(),
            )
        val generated =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "--scalar-char", "-p", namespace, "-o", "/owned-string/out", sourceRoot),
                sources = sources,
                dirRoot = sourceRoot,
                metadataStripPrefix = "$sourceRoot/",
            )
        val buffer = generated.entries.single { it.key.endsWith("/buffer/Buffer.kt") }.value
        assertContains(buffer, "import io.github.kotlinmania.rustlang.alloc.string.RustAllocString as Owned")
        assertContains(buffer, "fun fresh(): RustAllocString")
        assertContains(buffer, "fun append(text: Owned, suffix: String)")
        assertContains(buffer, "override fun toRustString(): RustAllocString")

        val root = File(scratchBase.toString(), "owned-rust-string-${randomLong()}").apply { mkdirs() }
        try {
            val kotlinSources =
                generated.entries.filter { it.key.endsWith(".kt") }.map { (path, source) ->
                    File(root, path.substringAfterLast('/')).apply { writeText(source) }
                }
            val probe =
                File(root, "Probe.kt").apply {
                    writeText(
                        """
                        package $namespace.verify

                        import $namespace.buffer.Label
                        import $namespace.buffer.Message
                        import $namespace.buffer.appendThroughGuard
                        import $namespace.buffer.borrowOs
                        import $namespace.buffer.borrowed
                        import $namespace.buffer.cloneOs
                        import $namespace.buffer.collectRepeated
                        import $namespace.buffer.copyOwned
                        import $namespace.buffer.decode
                        import $namespace.buffer.displayLabel
                        import $namespace.buffer.extendFromRust
                        import $namespace.buffer.formattedAndWritten
                        import $namespace.buffer.fresh
                        import $namespace.buffer.fromBorrowed
                        import $namespace.buffer.fromOs
                        import $namespace.buffer.fromTrait
                        import $namespace.buffer.lowercaseOwned
                        import $namespace.buffer.makeMessage
                        import $namespace.buffer.ownOs
                        import $namespace.buffer.parseOwned
                        import $namespace.buffer.reserveOnly
                        import $namespace.shadow.localBorrowed
                        import $namespace.shadow.shadowed
                        import io.github.kotlinmania.rustlang.alloc.string.RustAllocString
                        import io.github.kotlinmania.rustlang.alloc.vec.Vec
                        import io.github.kotlinmania.rustlang.core.cell.RefCell
                        import io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts
                        import io.github.kotlinmania.rustlang.core.toUsize
                        import io.github.kotlinmania.rustlang.std.ffi.OsStr
                        import io.github.kotlinmania.rustlang.std.ffi.OsString

                        fun verify() {
                            fresh().use { original ->
                                val callerAlias: RustAllocString = original
                                check(original.capacity() >= 24.toUsize())
                                copyOwned(original).use { copy ->
                                    check(extendFromRust(original) == 7.toUsize())
                                    check(copy.asStr() == "é")
                                    check(borrowed(callerAlias) == "é🦀!")
                                    check(callerAlias.asBytes() == "é🦀!".encodeToByteArray().map { it.toUByte() })
                                }
                            }
                            fromBorrowed("東京").use { check(it.asStr() == "東京") }
                            fromBorrowed("ὈΔΥΣΣΕΎΣ").use { upper ->
                                lowercaseOwned(upper).use { check(it.asStr() == "ὀδυσσεύς") }
                                check(upper.asStr() == "ὈΔΥΣΣΕΎΣ")
                            }
                            fromBorrowed("+42").use { check(parseOwned(it).unwrap() == 42) }
                            fromBorrowed("2147483648").use { invalid ->
                                parseOwned(invalid).unwrapErr().use { check(it.asStr() == "number too large to fit in target type") }
                            }
                            fromOs(OsString.from("東京")).unwrap().use { check(it.asStr() == "東京") }
                            val invalidOs = OsString.fromVec(listOf(0xffu.toUByte()))
                            check(fromOs(invalidOs).unwrapErr() === invalidOs)
                            val ownedOs = ownOs(invalidOs)
                            val clonedOs = cloneOs(invalidOs)
                            invalidOs.clear()
                            check(ownedOs.asEncodedBytes() == listOf(0xffu.toUByte()))
                            check(clonedOs.asEncodedBytes() == listOf(0xffu.toUByte()))
                            val osBorrow = OsStr.new("PATH")
                            check(borrowOs(osBorrow) === osBorrow)
                            fromTrait("🦀").use { check(it.asStr() == "🦀") }
                            displayLabel(Label(0u.toUByte())).use { check(it.asStr() == "東京") }
                            reserveOnly(16.toUsize()).use { check(it.capacity() >= 16.toUsize() && it.isEmpty()) }
                            formattedAndWritten("é").use { check(it.asStr() == "[é]✓") }
                            (makeMessage("é") as Message.Msg).value.use { check(it.asStr() == "[é]") }
                            collectRepeated().use { check(it.asStr() == "🦀🦀") }
                            fresh().use { value ->
                                val cell = RefCell.new(value)
                                appendThroughGuard(cell)
                                cell.borrow().use { check(it.value.asStr() == "é🦀") }
                            }
                            val utf8 = "🦀".encodeToByteArray().map { it.toUByte() }
                            Vec.fromList(utf8, PrimitiveLayouts.U8).use { bytes ->
                                decode(bytes).unwrap().use { check(it.asStr() == "🦀") }
                            }
                            Vec.fromList(listOf(0xffu.toUByte()), PrimitiveLayouts.U8).use { bytes ->
                                check(decode(bytes).unwrapErr().asBytes() == listOf(0xffu.toUByte()))
                            }
                            check(shadowed().len == 17u)
                            check(localBorrowed("local") == "local")
                        }
                        """.trimIndent(),
                    )
                }
            val out = File(root, "out")
            compileGeneratedKotlinFiles(kotlinSources + probe, out)
            URLClassLoader(arrayOf(out.toURI().toURL()), javaClass.classLoader).use { loader ->
                loader.loadClass("$namespace.verify.ProbeKt").getMethod("verify").invoke(null)
            }
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun rustCharFormattingPreservesSupplementaryScalarsAndProviderErrors() {
        val coreNamespace = "io.github.kotlinmania.rustlang.core"
        val namespace = "$coreNamespace.charformatprobe"
        val asciiPackage = "$coreNamespace.ascii.asciichar"
        val root = File(scratchBase.toString(), "rust-char-format-${randomLong()}").apply { mkdirs() }
        try {
            val header =
                FileHeaderContext(
                    packageName = namespace,
                    projectNamespace = coreNamespace,
                    crateNamespaces = mapOf("core" to coreNamespace),
                    selfCrateAliases = setOf("core"),
                    cratePubUseReexports =
                        mapOf(
                            "ascii.Char" to listOf("crate", "ascii", "ascii_char", "AsciiChar"),
                            "ops.Range" to listOf("crate", "ops", "range", "Range"),
                        ),
                    crateSymbolSubpackages = mapOf("AsciiChar" to listOf("ascii.asciichar"), "Range" to listOf("ops.range")),
                    scalarChar = true,
                )
            val asciiSource =
                File(root, "AsciiChar.kt").apply {
                    val asciiSliceView =
                        """
                        impl [AsciiChar] {
                            pub const fn as_str(&self) -> &str {
                                let ascii_ptr: *const Self = self;
                                let str_ptr = ascii_ptr as *const str;
                                // SAFETY: Each ASCII codepoint in UTF-8 is encoded as one single-byte
                                // code unit having the same value as the ASCII byte.
                                unsafe { &*str_ptr }
                            }
                        }
                        """.trimIndent()
                    writeText(renderSingleKotlinFile(asciiByteEnumSource() + "\n\n" + asciiSliceView, header.copy(packageName = asciiPackage)).text)
                }
            assertContains(asciiSource.readText(), "return fromUtf8Unchecked(")
            val escapeSource =
                File(root, "EscapeUnicode.kt").apply {
                    writeText(
                        renderSingleKotlinFile(
                            """
                            use core::ascii;
                            use core::ops::Range;

                            const HEX_DIGITS: [ascii::Char; 16] = *b"0123456789abcdef".as_ascii().unwrap();

                            // From core/escape.rs.
                            pub const fn escape_unicode<const N: usize>(c: char) -> ([ascii::Char; N], Range<u8>) {
                                const { assert!(N >= 10 && N < u8::MAX as usize) };
                                let c = c as u32;
                                let start = (c | 1).leading_zeros() as usize / 4 - 2;
                                let mut output = [ascii::Char::Null; N];
                                output[3] = HEX_DIGITS[((c >> 20) & 15) as usize];
                                output[4] = HEX_DIGITS[((c >> 16) & 15) as usize];
                                output[5] = HEX_DIGITS[((c >> 12) & 15) as usize];
                                output[6] = HEX_DIGITS[((c >> 8) & 15) as usize];
                                output[7] = HEX_DIGITS[((c >> 4) & 15) as usize];
                                output[8] = HEX_DIGITS[((c >> 0) & 15) as usize];
                                output[9] = ascii::Char::RightCurlyBracket;
                                output[start + 0] = ascii::Char::ReverseSolidus;
                                output[start + 1] = ascii::Char::SmallU;
                                output[start + 2] = ascii::Char::LeftCurlyBracket;
                                (output, (start as u8)..(N as u8))
                            }
                            """.trimIndent(),
                            header,
                        ).text,
                    )
                }
            assertContains(escapeSource.readText(), "c.value")
            val formatSource =
                File(root, "CharFormatting.kt").apply {
                    writeText(
                        renderSingleKotlinFile(
                            """
                            use core::fmt;

                            pub fn write_scalar(c: char, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                                f.write_char(c)
                            }

                            pub struct FailingValue { pub failure: fmt::Error }

                            impl fmt::Display for FailingValue {
                                fn fmt(&self, _f: &mut fmt::Formatter<'_>) -> fmt::Result { Err(self.failure) }
                            }

                            pub fn write_after_provider(value: &FailingValue, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                                fmt::Display::fmt(value, f)?;
                                f.write_char('\u{1f980}')
                            }
                            """.trimIndent(),
                            header,
                        ).text,
                    )
                }
            val probe =
                File(root, "Probe.kt").apply {
                    writeText(
                        """
                        package $namespace

                        import $asciiPackage.AsciiChar
                        import $asciiPackage.asStr
                        import io.github.kotlinmania.rustlang.core.array.RustArray
                        import io.github.kotlinmania.rustlang.core.char.RustChar
                        import io.github.kotlinmania.rustlang.core.fmt.Error
                        import io.github.kotlinmania.rustlang.core.mem.NativeHandleTypeLayout
                        import io.github.kotlinmania.rustlang.core.ptr.SliceRef
                        import io.github.kotlinmania.rustlang.core.result.Result
                        import io.github.kotlinmania.rustlang.core.toUsize

                        fun main() {
                            val allAscii = RustArray.allocate(128, NativeHandleTypeLayout<AsciiChar>()) { checkNotNull(AsciiChar.fromU8(it.toUByte())) }
                            check(allAscii.asStr() == CharArray(128) { it.toChar() }.concatToString())
                            check(SliceRef.empty(NativeHandleTypeLayout<AsciiChar>()).asStr().isEmpty())

                            val expectedEscapes = mapOf(
                                0u to "\\u{0}",
                                0x1fu to "\\u{1f}",
                                0xe0041u to "\\u{e0041}",
                                0xf0000u to "\\u{f0000}",
                                0x10ffffu to "\\u{10ffff}",
                            )
                            for ((point, expected) in expectedEscapes) {
                                val (chars, range) = escapeUnicode(RustChar(point), 10.toUsize())
                                check(chars.subslice(range.start.toUsize(), range.end.toUsize()).asStr() == expected)
                            }

                            val printable = StringBuilder()
                            check(writeScalar(RustChar(0x1f980u), printable) is Result.Ok<*, *>)
                            check(printable.toString() == "🦀")

                            val failed = StringBuilder()
                            val originalError = Error()
                            val result = writeAfterProvider(FailingValue(originalError), failed)
                            check(result is Result.Err<*, *>)
                            check(result.errValue() === originalError)
                            check(failed.isEmpty())
                        }
                        """.trimIndent(),
                    )
                }
            val out = File(root, "out")
            compileGeneratedKotlinFiles(listOf(asciiSource, escapeSource, formatSource, probe), out)
            val classPath = out.absolutePath + File.pathSeparator + System.getProperty("java.class.path")
            val javaCommand =
                ProcessHandle
                    .current()
                    .info()
                    .command()
                    .orElseThrow()
            val log = File(root, "probe.log")
            // The provider links to the emitted ASCII enum and loads its JNI dependency in the same JVM.
            val process =
                ProcessBuilder(
                    javaCommand,
                    "-Djava.library.path=${System.getProperty("java.library.path")}",
                    "-classpath",
                    classPath,
                    "$namespace.ProbeKt",
                ).redirectErrorStream(true).redirectOutput(log).start()
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("The generated escape probe did not finish within 30 seconds:\n${log.readText()}")
            }
            assertEquals(0, process.exitValue(), log.readText())
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    private fun asciiByteEnumSource(): String {
        val escapeVariants =
            mapOf(
                0x00 to "Null",
                0x5c to "ReverseSolidus",
                0x75 to "SmallU",
                0x7b to "LeftCurlyBracket",
                0x7d to "RightCurlyBracket",
            )
        val asciiVariants = (0..127).joinToString(",\n") { "    ${escapeVariants[it] ?: "Byte$it"} = $it" }
        return """
            use core::mem::transmute;

            #[repr(u8)]
            pub enum AsciiChar {
            $asciiVariants
            }

            impl AsciiChar {
                pub const fn from_u8(b: u8) -> Option<Self> {
                    if b <= 127 { Some(unsafe { Self::from_u8_unchecked(b) }) } else { None }
                }

                pub const unsafe fn from_u8_unchecked(b: u8) -> Self {
                    unsafe { transmute(b) }
                }

                pub const fn to_u8(self) -> u8 { self as u8 }
            }
            """.trimIndent()
    }

    @Test
    fun fieldlessIntegerEnumLayoutsPreserveAsciiAndSparseDiscriminants() {
        val root = File(scratchBase.toString(), "integer-enum-layout-${randomLong()}").apply { mkdirs() }
        val rust =
            asciiByteEnumSource() + "\n\n" +
                """
                use core::mem::{align_of, size_of};

                pub fn ascii_size() -> usize { size_of::<AsciiChar>() }
                pub fn ascii_alignment() -> usize { align_of::<AsciiChar>() }

                #[repr(i16)]
                pub enum SparseCode { Before = -7, After, Far = 259 }

                impl SparseCode {
                    pub unsafe fn from_repr(value: i16) -> Self { unsafe { transmute(value) } }
                }
                """.trimIndent()
        try {
            for (finalClasses in listOf(false, true)) {
                val namespace = "io.github.kotlinmania.enumlayoutprobe.${if (finalClasses) "enumclass" else "sealedclass"}"
                val source =
                    renderSingleKotlinFile(rust, FileHeaderContext(packageName = namespace, finalClasses = finalClasses)).text
                assertContains(source, "AsciiChar.typeLayout()")
                assertContains(source, "SparseCode.typeLayout()")
                val generatedFile = File(root, "EnumLayouts.kt").apply { writeText(source) }
                val probe =
                    File(root, "Probe.kt").apply {
                        writeText(
                            """
                            package $namespace

                            import io.github.kotlinmania.rustlang.core.toUsize

                            fun verify() {
                                val ascii = AsciiChar.typeLayout()
                                check(asciiSize() == 1.toUsize() && asciiAlignment() == 1.toUsize())
                                check(ascii.sizeBytes == 1L && ascii.alignBytes == 1L)
                                val buffer = byteArrayOf(17, 0, 34)
                                for (code in 0..127) {
                                    val byte = code.toUByte()
                                    val decoded = checkNotNull(AsciiChar.fromU8(byte))
                                    check(decoded.value == byte)
                                    check(decoded.toU8() == byte)
                                    check(AsciiChar.fromU8Unchecked(byte) === decoded)
                                    check(ascii.fromBitsU64(code.toULong()) === decoded)
                                    check(ascii.toBitsU64(decoded) == code.toULong())
                                    ascii.writeBytes(buffer, 1, decoded)
                                    check(buffer.contentEquals(byteArrayOf(17, code.toByte(), 34)))
                                    check(ascii.readBytes(buffer, 1) === decoded)
                                }
                                for (code in 128..255) check(AsciiChar.fromU8(code.toUByte()) == null)
                                check(runCatching { ascii.fromBitsU64(128uL) }.exceptionOrNull() is IllegalArgumentException)

                                val sparse = SparseCode.typeLayout()
                                check(sparse.sizeBytes == 2L && sparse.alignBytes == 2L && sparse.isSigned)
                                check(SparseCode.fromRepr((-7).toShort()) === SparseCode.Before)
                                check(SparseCode.fromRepr((-6).toShort()) === SparseCode.After)
                                check(SparseCode.fromRepr(259.toShort()) === SparseCode.Far)
                                check(sparse.fromBitsU64(0xfff9uL) === SparseCode.Before)
                                check(sparse.fromBitsU64(0x0103uL) === SparseCode.Far)
                                check(runCatching { sparse.fromBitsU64(1uL) }.exceptionOrNull() is IllegalArgumentException)
                            }
                            """.trimIndent(),
                        )
                    }
                val out = File(root, "out-$finalClasses")
                compileGeneratedKotlinFiles(listOf(generatedFile, probe), out)
                URLClassLoader(arrayOf(out.toURI().toURL()), javaClass.classLoader).use { loader ->
                    loader.loadClass("$namespace.ProbeKt").getMethod("verify").invoke(null)
                }
            }
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun sharedBorrowDefaultsPreserveIdentityThroughBothTraits() {
        val root = File(scratchBase.toString(), "shared-borrow-default")
        root.mkdirs()
        try {
            val source =
                File(root, "SharedBorrow.kt").apply {
                    writeText(
                        renderSingleKotlinFile(
                            """
                            pub trait Input {
                                fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                            }
                            pub trait Output {
                                fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                            }
                            pub struct Device { pub count: i32 }
                            impl Input for Device {}
                            impl Output for Device {}
                            """.trimIndent(),
                            FileHeaderContext(packageName = "io.github.kotlinmania.borrowprobe"),
                        ).text,
                    )
                }
            assertContains(source.readText(), "override fun byRef(): Device = this")
            val probe =
                File(root, "Probe.kt").apply {
                    writeText(
                        """
                        package io.github.kotlinmania.borrowprobe

                        fun verify() {
                            val device = Device(1)
                            val input: Input<Device> = device
                            val output: Output<Device> = device
                            check(input.byRef() === device)
                            output.byRef().count = 3
                            check(input.byRef().count == 3)
                        }
                        """.trimIndent(),
                    )
                }
            val out = File(root, "out")
            compileGeneratedKotlinFiles(listOf(source, probe), out)
            URLClassLoader(arrayOf(out.toURI().toURL()), javaClass.classLoader).use { loader ->
                loader.loadClass("io.github.kotlinmania.borrowprobe.ProbeKt").getMethod("verify").invoke(null)
            }
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun generatedBorrowedConditionalReaderUpdatesTheOwnerAndPreservesErrors() {
        val generated = renderBorrowedConditionalReaderFixture()
        val root = File(scratchBase.toString(), "borrowed-conditional-reader-${randomLong()}").apply { mkdirs() }
        try {
            val sources =
                generated.entries.filter { it.key.endsWith(".kt") }.map { (path, text) ->
                    File(root, path.substringAfterLast('/')).apply { writeText(text) }
                }
            val probe =
                File(root, "BorrowedReaderProbe.kt").apply {
                    writeText(
                        """
                        package io.github.kotlinmania.readprobe.verify

                        import io.github.kotlinmania.readprobe.buffered.Buffered
                        import io.github.kotlinmania.readprobe.buffered.readExact
                        import io.github.kotlinmania.readprobe.buffered.specialByte
                        import io.github.kotlinmania.readprobe.io.Device
                        import io.github.kotlinmania.rustlang.core.array.RustArray
                        import io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts
                        import io.github.kotlinmania.rustlang.core.toUsize

                        fun verify() {
                            val reader = Buffered(buffered = 3u.toUByte(), inner = Device(byte = 7u.toUByte()))
                            val destination = RustArray.of(PrimitiveLayouts.U8, 0u.toUByte())
                            check(reader.readExact(destination).okValue() == 1.toUsize())
                            check(destination[0] == 3u.toUByte())
                            check(reader.buffered == 0u.toUByte())
                            check(reader.inner.byte == 7u.toUByte())
                            check(reader.readExact(destination).okValue() == 1.toUsize())
                            check(destination[0] == 7u.toUByte())
                            check(reader.inner.byte == 0u.toUByte())
                            check(reader.readExact(destination).errValue() == 9u.toUByte())
                            reader.inner.byte = 5u.toUByte()
                            check(reader.specialByte() == 5u.toUByte())
                            check(reader.inner.byte == 0u.toUByte())
                        }
                        """.trimIndent(),
                    )
                }
            val out = File(root, "out")
            compileGeneratedKotlinFiles(sources + probe, out)
            URLClassLoader(arrayOf(out.toURI().toURL()), javaClass.classLoader).use { loader ->
                loader.loadClass("io.github.kotlinmania.readprobe.verify.BorrowedReaderProbeKt").getMethod("verify").invoke(null)
            }
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun generatedDispatchersCompileAndCallEachSelectedBackend() {
        val files = renderCfgModuleDispatcherFixture(includeEnvironmentAndProcess = true)
        val root = File(scratchBase.toString(), "cfg-dispatcher-${randomLong()}")
        val namespace = "io.github.kotlinmania.osdemo.fs"
        val routes =
            mapOf(
                "Posix" to Triple("native/posix/posixMain", 1, 1),
                "Mingw" to Triple("native/mingw/mingwMain", 2, 2),
                "WasmWasi" to Triple("js/wasm/wasmWasiMain", 1, 3),
            )
        try {
            for ((platform, route) in routes) {
                val (sourceSet, fsCode, envCode) = route
                val dir = File(root, platform).apply { mkdirs() }
                fun writeSources(sourceRoot: String): List<File> {
                    val prefix = "/proj/src/$sourceRoot/"
                    return files.filterKeys { it.startsWith(prefix) }.map { (path, text) ->
                        File(dir, path.substringAfter("/src/")).apply {
                            parentFile.mkdirs()
                            writeText(text)
                        }
                    }
                }
                val common = writeSources("common/commonMain")
                val actuals = writeSources(sourceSet)
                val out = File(dir, "classes")
                compileGeneratedKotlinFiles(common + actuals, out, commonSources = common)
                URLClassLoader(arrayOf(out.toURI().toURL()), javaClass.classLoader).use { loader ->
                    val dispatcher = loader.loadClass("$namespace.Fs${platform}ActualsKt")
                    for (name in listOf("metadata", "canonicalize")) {
                        val metadata = dispatcher.getMethod(name).invoke(null)
                        assertEquals(fsCode, metadata.javaClass.getMethod("getCode").invoke(metadata))
                    }
                    val commonConsumer = loader.loadClass("io.github.kotlinmania.osdemo.consumer.ConsumerKt")
                    assertEquals(true, commonConsumer.getMethod("syncFile").invoke(null))
                    val entry = commonConsumer.getMethod("readEnv").invoke(null)
                    assertEquals(5 + envCode, entry.javaClass.getMethod("getValue").invoke(entry))

                    val process = loader.loadClass("io.github.kotlinmania.osdemo.process.Process${platform}ActualsKt")
                    assertEquals(if (platform == "Posix") 10 else 20, process.getMethod("output").invoke(null))
                }
            }
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun generatedAndroidConstantReexportsUseTheSelectedArchitecture() {
        val files = renderAndroidConstantReexportFixture()
        val root = File(scratchBase.toString(), "android-constant-reexports-${randomLong().toULong()}")
        val namespace = "io.github.kotlinmania.androidconstantprobe"
        val shared = files.filterKeys { "/androidNativeMain/" in it }
        val routes =
            mapOf(
                "androidNativeArm64Main" to (0x4000 to 242L),
                "androidNativeX64Main" to (0x10000 to 288L),
            )
        try {
            for ((sourceSet, values) in routes) {
                val (directoryFlag, syscallNumber) = values
                val dir = File(root, sourceSet).apply { mkdirs() }
                fun writeSources(sources: Map<String, String>): List<File> =
                    sources.map { (path, text) ->
                        File(dir, path.substringAfter("/src/")).apply {
                            parentFile.mkdirs()
                            writeText(text)
                        }
                    }
                val common = writeSources(shared)
                val actuals = writeSources(files.filterKeys { "/$sourceSet/" in it })
                val probe =
                    File(dir, "ConstantReexportsProbe.kt").apply {
                        writeText(
                            """
                            package $namespace

                            import $namespace.android.O_TMPFILE
                            import $namespace.android.directoryFlag
                            import $namespace.android.b64.accept4

                            fun verify() {
                                check(directoryFlag() == $directoryFlag)
                                check(O_TMPFILE == ${0x400000 or directoryFlag})
                                check(accept4() == ${syscallNumber}L)
                            }
                            """.trimIndent(),
                        )
                    }
                val classes = File(dir, "classes")
                compileGeneratedKotlinFiles(common + actuals + probe, classes, commonSources = common)
                URLClassLoader(arrayOf(classes.toURI().toURL()), javaClass.classLoader).use { loader ->
                    loader.loadClass("$namespace.ConstantReexportsProbeKt").getMethod("verify").invoke(null)
                }
            }
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun tD7621f98GeneratedVecCallerAndCalleeCompileAndShareInstance() {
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
        assertContains(callerKt, "val glyphs = Vec.new<Glyph>(NativeHandleTypeLayout<Glyph>())")
        assertContains(callerKt, "glyphs.asSlice().toList().also { glyphs.clear() }")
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
    fun manuallyDropBorrowsPayloadAndSuppressesItsDestructor() {
        val namespace = "io.github.kotlinmania.probe.manuallydrop"
        val rust =
            """
            use std::mem::{drop, ManuallyDrop};

            pub trait Inspect {
                fn metadata(&self) -> i32;
            }

            pub fn read_wrapped<T: Inspect>(payload: T) -> i32 {
                let wrapped: ManuallyDrop<T> = ManuallyDrop::new(payload);
                let metadata = wrapped.metadata();
                drop(wrapped);
                metadata
            }

            pub struct Repr(i32, ());

            impl Repr {
                pub fn into_value(self) -> i32 {
                    let this = ManuallyDrop::new(self);
                    this.0
                }
            }
            """.trimIndent()
        val kotlin =
            translateRustSourceToKotlin(
                recognizeRust(rust),
                FileHeaderContext(packageName = namespace, projectNamespace = namespace, portLintDirective = "none"),
            )
        assertContains(kotlin, "import io.github.kotlinmania.rustlang.core.mem.manuallydrop.ManuallyDrop")
        assertContains(kotlin, "ManuallyDrop.new(payload)")
        assertContains(kotlin, "wrapped.deref().metadata()")
        assertContains(kotlin, "drop(wrapped)")
        assertContains(kotlin, "(thisRef).deref().field0")

        SystemFileSystem.createDirectories(scratchBase, mustCreate = false)
        val root = SystemFileSystem.resolve(scratchBase).resolve("manually-drop-${randomLong().toULong()}")
        try {
            SystemFileSystem.createDirectories(root, mustCreate = false)
            val generated = root.resolve("GeneratedManuallyDrop.kt")
            val runner = root.resolve("ManuallyDropSupport.kt")
            val classes = File(root.resolve("classes").toString())
            SystemFileSystem.writeString(generated, kotlin)
            SystemFileSystem.writeString(
                runner,
                """
                package $namespace

                import io.github.kotlinmania.rustlang.core.ops.drop.Drop

                private class Payload : Inspect, Drop {
                    var drops = 0
                    override fun metadata(): Int = 42
                    override fun drop() { drops += 1 }
                }

                fun probe(): Int {
                    val payload = Payload()
                    val metadata = readWrapped(payload)
                    check(payload.drops == 0)
                    check(Repr(23, Unit).intoValue() == 23)
                    return metadata
                }
                """.trimIndent(),
            )
            compileGeneratedKotlinFiles(listOf(File(generated.toString()), File(runner.toString())), classes)
            URLClassLoader(arrayOf(classes.toURI().toURL()), javaClass.classLoader).use { loader ->
                val probe = loader.loadClass("$namespace.ManuallyDropSupportKt").getMethod("probe")
                assertEquals(42, probe.invoke(null))
            }
        } finally {
            deleteRecursively(root)
        }
    }

    @Test
    fun cargoHarnessesCompileAndRunTheSameModuleWithDifferentParents() {
        val namespace = "io.github.kotlinmania.probe.cargotest"
        val libraryNamespace = "$namespace.product"
        val sources =
            mapOf(
                "/crate/Cargo.toml" to
                    """
                    [package]
                    name = "rng-port"
                    autotests = false

                    [lib]
                    name = "rng_source"
                    path = "src/library.rs"

                    [[test]]
                    name = "imports"
                    path = "tests/imports.rs"

                    [[test]]
                    name = "mounted"
                    path = "tests/mounted.rs"
                    """.trimIndent(),
                "/crate/src/library.rs" to
                    """
                    pub fn read_number() -> i32 { 7 }

                    #[macro_export]
                    macro_rules! read_definition {
                        () => {{ ${'$'}crate::read_number() }};
                    }
                    """.trimIndent(),
                "/crate/tests/imports.rs" to
                    """
                    use rng_source::read_number as getrandom_impl;
                    use rng_source::read_definition as defined_number;

                    fn read_number() -> i32 { 1000 }
                    fn expected() -> i32 { defined_number!() + rng_source::read_definition!() - 7 }
                    mod common;
                    """.trimIndent(),
                "/crate/tests/mounted.rs" to
                    """
                    #[path = "../src/backend.rs"] mod backend;
                    #[path = "../src/helper.rs"] mod helper;
                    fn getrandom_impl() -> i32 { backend::backend_number() }
                    fn expected() -> i32 { 19 }
                    mod common;
                    """.trimIndent(),
                "/crate/tests/common/mod.rs" to
                    """
                    use super::{getrandom_impl, expected};

                    #[test]
                    fn scoped_number() { assert_eq!(getrandom_impl(), expected()); }
                    """.trimIndent(),
                "/crate/src/backend.rs" to
                    """
                    use crate::helper::helper_number;
                    pub fn backend_number() -> i32 { helper_number() }
                    """.trimIndent(),
                "/crate/src/helper.rs" to "pub fn helper_number() -> i32 { 19 }",
            )
        val inputs = sources.keys.filter { it.endsWith(".rs") }
        val harnesses = discoverCargoIntegrationTestHarnesses(inputs, sources::get)
        assertEquals(listOf("imports", "mounted"), harnesses.map { it.target.name })
        for (harness in harnesses) {
            assertEquals("rng_source", harness.libraryCrateAlias)
            assertEquals("/crate/src/library.rs", harness.libraryEntryPath)
        }
        val generated =
            harnesses.associate { harness ->
                val plan = planCargoIntegrationTestHarness(harness, CfgTargetProfile(), emptyMap(), true, sources::get)
                assertEquals(setOf(harness.entryPath, "/crate/tests/common/mod.rs"), plan.ownedInputPaths)
                val harnessPackage = "$namespace.${harness.target.name}"
                val aliases = listOf(harness.libraryCrateAlias, rustModuleIdentToKotlin(harness.libraryCrateAlias))
                val output =
                    renderCargoIntegrationTestVariant(
                        plan.variants.single(),
                        FileHeaderContext(
                            packageName = harnessPackage,
                            projectNamespace = harnessPackage,
                            portLintDirective = "none",
                            crateNamespaces = aliases.associateWith { libraryNamespace },
                            externalCrateSymbolPackages = aliases.associateWith { mapOf("readNumber" to listOf(libraryNamespace)) },
                            crateMacroProviderSources = mapOf(harness.libraryCrateAlias to listOf(sources.getValue(requireNotNull(harness.libraryEntryPath)))),
                        ),
                    )
                assertEquals(emptyList(), output.diagnostics)
                harness.target.name to output.text
            }
        assertContains(generated.getValue("imports"), "import $libraryNamespace.readNumber as getrandomImpl")
        assertContains(generated.getValue("mounted"), "return backendNumber()")
        assertContains(generated.getValue("mounted"), "return helperNumber()")

        SystemFileSystem.createDirectories(scratchBase, mustCreate = false)
        val root = SystemFileSystem.resolve(scratchBase).resolve("cargo-harness-${randomLong().toULong()}")
        try {
            SystemFileSystem.createDirectories(root, mustCreate = false)
            val product =
                renderSingleKotlinFile(
                    sources.getValue("/crate/src/library.rs"),
                    FileHeaderContext(packageName = libraryNamespace, portLintDirective = "none"),
                ).text
            val files =
                (generated + ("product" to product)).map { (name, source) ->
                    val path = root.resolve("${rustTypeIdentToKotlin(name)}.kt")
                    SystemFileSystem.writeString(path, source)
                    File(path.toString())
                }
            val classes = File(root.resolve("classes").toString())
            compileGeneratedKotlinFiles(files, classes)
            URLClassLoader(arrayOf(classes.toURI().toURL()), javaClass.classLoader).use { loader ->
                for (harness in harnesses) {
                    val suite = loader.loadClass("$namespace.${harness.target.name}.CommonTests")
                    suite.getMethod("scopedNumber").invoke(suite.getConstructor().newInstance())
                }
            }
        } finally {
            deleteRecursively(root)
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
            assertContains(generatedKt, "public val PAYLOAD: SliceRef<UByte> =")
            assertContains(generatedKt, "RustArray.fromBytes(Base64.decode(")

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

    private fun compileAndVerify(
        scratchName: String,
        packageName: String,
        rustSource: String,
        probeBody: String,
    ): String {
        val root = File(scratchBase.toString(), "$scratchName-${randomLong()}").apply { mkdirs() }
        try {
            val generated = renderSingleKotlinFile(rustSource.trimIndent(), FileHeaderContext(packageName = packageName)).text
            val source = File(root, "Generated.kt").apply { writeText(generated) }
            val probe = File(root, "Probe.kt").apply { writeText("package $packageName\n\n${probeBody.trimIndent()}\n") }
            val out = File(root, "out")
            try {
                compileGeneratedKotlinFiles(listOf(source, probe), out)
            } catch (failure: AssertionError) {
                throw AssertionError("${failure.message}\n--- generated ---\n$generated", failure)
            }
            URLClassLoader(arrayOf(out.toURI().toURL()), javaClass.classLoader).use { loader ->
                loader.loadClass("$packageName.ProbeKt").getMethod("verify").invoke(null)
            }
            return generated
        } finally {
            deleteRecursively(KmPath(root.path))
        }
    }

    @Test
    fun aCallableParameterNamedLikeAPointerFunctionIsCalledWithTheBorrowedObject() {
        val generated =
            compileAndVerify(
                scratchName = "callable-parameter-named-read",
                packageName = "io.github.kotlinmania.callprobe",
                rustSource =
                    """
                    pub struct Cursor {
                        pos: usize,
                    }

                    impl Cursor {
                        pub fn at_end(&self) -> bool {
                            self.pos == 3
                        }

                        pub fn advance(&mut self) -> usize {
                            self.pos += 1;
                            self.pos
                        }

                        pub fn nested<F, R, E>(&mut self, read: F) -> Result<(usize, R), E>
                        where
                            F: FnOnce(&mut Cursor) -> Result<R, E>,
                        {
                            let start = self.pos;
                            let r = read(self)?;
                            Ok((self.pos - start, r))
                        }
                    }

                    pub fn with_cursor<F, R, E>(incomplete: E, read: F) -> Result<R, E>
                    where
                        F: FnOnce(&mut Cursor) -> Result<R, E>,
                    {
                        let mut cursor = Cursor { pos: 0 };
                        let result = read(&mut cursor)?;
                        if cursor.at_end() {
                            Ok(result)
                        } else {
                            Err(incomplete)
                        }
                    }

                    pub fn with_optional<F, R, E>(present: bool, incomplete: E, write: F) -> Result<R, E>
                    where
                        F: FnOnce(Option<&mut Cursor>) -> Result<R, E>,
                    {
                        if present {
                            let mut cursor = Cursor { pos: 0 };
                            let result = write(Some(&mut cursor))?;
                            if cursor.at_end() {
                                Ok(result)
                            } else {
                                Err(incomplete)
                            }
                        } else {
                            write(None)
                        }
                    }
                    """,
                probeBody =
                    """
                    import io.github.kotlinmania.rustlang.core.Usize
                    import io.github.kotlinmania.rustlang.core.result.Result
                    import io.github.kotlinmania.rustlang.core.toUsize

                    fun verify() {
                        val whole = withCursor<String, String>("incomplete") { c -> c.advance(); c.advance(); Result.Ok("at ${'$'}{c.advance()}") }
                        check(whole.okValue() == "at 3")
                        val short = withCursor<String, String>("incomplete") { c -> Result.Ok("at ${'$'}{c.advance()}") }
                        check(short.errValue() == "incomplete")
                        val failed = withCursor<String, String>("incomplete") { c -> c.advance(); Result.Err("refused") }
                        check(failed.errValue() == "refused")
                        val absent = withOptional<Usize, String>(false, "incomplete") { c -> Result.Ok(if (c == null) 0.toUsize() else 1.toUsize()) }
                        check(absent.okValue() == 0.toUsize())
                        val present = withOptional<Usize, String>(true, "incomplete") { c -> c!!.advance(); c.advance(); Result.Ok(c.advance()) }
                        check(present.okValue() == 3.toUsize())
                        val outer = Cursor(pos = 1.toUsize())
                        val nested = outer.nested<String, String> { c -> c.advance(); c.advance(); Result.Ok("inner") }
                        check(nested.okValue() == Pair(2.toUsize(), "inner"))
                        check(outer.atEnd())
                    }
                    """,
            )
        assertContains(generated, "read(cursor)")
        assertContains(generated, "read(this)")
        kotlin.test.assertFalse("asConstPtr" in generated, generated)
        kotlin.test.assertFalse("typeLayoutT" in generated, generated)
    }

    @Test
    fun aSliceGetWithARangeHeldInAVariableChecksBothBounds() {
        compileAndVerify(
            scratchName = "slice-get-range-variable",
            packageName = "io.github.kotlinmania.rangeget",
            rustSource =
                """
                pub struct Bytes<'a> {
                    bytes: &'a [u8],
                }

                impl<'a> Bytes<'a> {
                    pub fn new(bytes: &'a [u8]) -> Self {
                        Self { bytes }
                    }

                    pub fn len(&self) -> usize {
                        self.bytes.len()
                    }

                    pub fn subslice(&self, r: core::ops::Range<usize>) -> Option<Self> {
                        self.bytes.get(r).map(|bytes| Self { bytes })
                    }
                }

                pub fn between(bytes: &[u8], r: core::ops::Range<usize>) -> Option<&[u8]> {
                    bytes.get(r)
                }

                pub fn from(bytes: &[u8], r: core::ops::RangeFrom<usize>) -> Option<&[u8]> {
                    bytes.get(r)
                }

                pub fn up_to(bytes: &[u8], r: core::ops::RangeTo<usize>) -> Option<&[u8]> {
                    bytes.get(r)
                }

                pub struct OutOfRange;

                pub fn tail_len(bytes: &[u8], r: core::ops::RangeFrom<usize>) -> Result<usize, OutOfRange> {
                    let tail = bytes.get(r).ok_or(OutOfRange)?;
                    Ok(tail.len())
                }
                """,
            probeBody =
                """
                import io.github.kotlinmania.rustlang.core.Usize
                import io.github.kotlinmania.rustlang.core.array.RustArray
                import io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts
                import io.github.kotlinmania.rustlang.core.ops.range.Range
                import io.github.kotlinmania.rustlang.core.ops.range.RangeFrom
                import io.github.kotlinmania.rustlang.core.ops.range.RangeTo
                import io.github.kotlinmania.rustlang.core.ptr.SliceRef
                import io.github.kotlinmania.rustlang.core.toUsize

                fun verify() {
                    val data = RustArray.of(PrimitiveLayouts.U8, 10u.toUByte(), 20u.toUByte(), 30u.toUByte(), 40u.toUByte())
                    check(between(data, Range(1.toUsize(), 3.toUsize())) == RustArray.of(PrimitiveLayouts.U8, 20u.toUByte(), 30u.toUByte()))
                    check(between(data, Range(4.toUsize(), 4.toUsize())) == SliceRef.empty(PrimitiveLayouts.U8))
                    check(between(data, Range(0.toUsize(), 5.toUsize())) == null)
                    check(between(data, Range(3.toUsize(), 1.toUsize())) == null)
                    check(between(data, Range(5.toUsize(), 5.toUsize())) == null)
                    check(from(data, RangeFrom(3.toUsize())) == RustArray.of(PrimitiveLayouts.U8, 40u.toUByte()))
                    check(from(data, RangeFrom(4.toUsize())) == SliceRef.empty(PrimitiveLayouts.U8))
                    check(from(data, RangeFrom(5.toUsize())) == null)
                    check(upTo(data, RangeTo(2.toUsize())) == RustArray.of(PrimitiveLayouts.U8, 10u.toUByte(), 20u.toUByte()))
                    check(upTo(data, RangeTo(5.toUsize())) == null)
                    check(tailLen(data, RangeFrom(1.toUsize())).okValue() == 3.toUsize())
                    check(tailLen(data, RangeFrom(5.toUsize())).isErr())
                    val whole = Bytes.new(data)
                    check(whole.subslice(Range(1.toUsize(), 4.toUsize()))!!.len() == 3.toUsize())
                    check(whole.subslice(Range(2.toUsize(), 9.toUsize())) == null)
                }
                """,
        )
    }

    @Test
    fun aConversionTakesItsTargetFromWhereTheLocalIsReturned() {
        val generated =
            compileAndVerify(
                scratchName = "conversion-target-from-return",
                packageName = "io.github.kotlinmania.convprobe",
                rustSource =
                    """
                    pub struct Raw {
                        len: usize,
                    }

                    pub struct Wrapped {
                        raw: Raw,
                    }

                    impl From<Raw> for Wrapped {
                        fn from(raw: Raw) -> Self {
                            Self { raw }
                        }
                    }

                    pub struct Missing;

                    impl Wrapped {
                        pub fn len(&self) -> usize {
                            self.raw.len
                        }
                    }

                    pub fn raw_of(len: usize) -> Option<Raw> {
                        if len == 0 {
                            None
                        } else {
                            Some(Raw { len })
                        }
                    }

                    pub fn mapped(len: usize) -> Result<Wrapped, Missing> {
                        let ret = raw_of(len).map(From::from).ok_or(Missing)?;
                        Ok(ret)
                    }

                    pub fn converted<R>(len: usize, extra: R) -> Result<(Wrapped, R), Missing> {
                        let wrapped = raw_of(len).unwrap().into();
                        Ok((wrapped, extra))
                    }

                    pub fn direct(len: usize) -> Wrapped {
                        let wrapped = Raw { len }.into();
                        wrapped
                    }
                    """,
                probeBody =
                    """
                    import io.github.kotlinmania.rustlang.core.toUsize

                    fun verify() {
                        check(mapped(4.toUsize()).okValue().len() == 4.toUsize())
                        check(mapped(0.toUsize()).isErr())
                        val pair = converted(7.toUsize(), "extra").okValue()
                        check(pair.first.len() == 7.toUsize())
                        check(pair.second == "extra")
                        check(direct(2.toUsize()).len() == 2.toUsize())
                    }
                    """,
            )
        kotlin.test.assertFalse(".into()" in generated, generated)
        kotlin.test.assertFalse("From.from" in generated, generated)
    }

    @Test
    fun aClosureThatGivesTheUnitValueHasAnEmptyBody() {
        val generated =
            compileAndVerify(
                scratchName = "unit-valued-closure",
                packageName = "io.github.kotlinmania.unitclosure",
                rustSource =
                    """
                    pub struct Refused;

                    pub fn discard(r: Result<u8, Refused>) -> Result<(), Refused> {
                        r.map(|_| ())
                    }

                    pub fn discard_named(r: Result<u8, Refused>) -> Result<(), Refused> {
                        r.map(|value| ())
                    }

                    pub fn discard_error(r: Result<u8, Refused>) -> Result<u8, ()> {
                        r.map_err(|_| ())
                    }

                    pub fn run<F: FnOnce()>(f: F) {
                        f()
                    }

                    pub fn run_nothing() {
                        run(|| ())
                    }
                    """,
                probeBody =
                    """
                    import io.github.kotlinmania.rustlang.core.result.Result

                    fun verify() {
                        check(discard(Result.Ok(7u)).okValue() == Unit)
                        check(discard(Result.Err(Refused())).isErr())
                        check(discardNamed(Result.Ok(7u)).okValue() == Unit)
                        check(discardError(Result.Err(Refused())).errValue() == Unit)
                        check(discardError(Result.Ok(7u)).okValue() == 7u.toUByte())
                        runNothing()
                    }
                    """,
            )
        kotlin.test.assertFalse("{ Unit }" in generated, generated)
        kotlin.test.assertFalse("-> Unit }" in generated, generated)
    }

    @Test
    fun aTryInsideAMacroArgumentLeavesTheClosureItIsWrittenIn() {
        val generated =
            compileAndVerify(
                scratchName = "try-in-macro-argument",
                packageName = "io.github.kotlinmania.macrotry",
                rustSource =
                    """
                    pub struct Refused;

                    pub struct Bytes {
                        pos: usize,
                    }

                    impl Bytes {
                        pub fn next(&mut self) -> Result<u8, Refused> {
                            self.pos += 1;
                            if self.pos > 2 {
                                Err(Refused)
                            } else {
                                Ok(self.pos as u8)
                            }
                        }
                    }

                    pub fn with_bytes<F, R>(read: F) -> Result<R, Refused>
                    where
                        F: FnOnce(&mut Bytes) -> Result<R, Refused>,
                    {
                        let mut bytes = Bytes { pos: 0 };
                        read(&mut bytes)
                    }

                    pub fn first_two() -> Result<u8, Refused> {
                        with_bytes(|bytes| {
                            assert_eq!(1, bytes.next()?);
                            assert_eq!(2, bytes.next()?);
                            Ok(9)
                        })
                    }

                    pub fn third_refuses() -> Result<u8, Refused> {
                        with_bytes(|bytes| {
                            assert_eq!(1, bytes.next()?);
                            assert_eq!(2, bytes.next()?);
                            assert_eq!(3, bytes.next()?);
                            Ok(9)
                        })
                    }
                    """,
                probeBody =
                    """
                    fun verify() {
                        check(firstTwo().okValue() == 9u.toUByte())
                        check(thirdRefuses().isErr())
                    }
                    """,
            )
        kotlin.test.assertContains(generated, "return@closure")
    }

    @Test
    fun aHandWrittenDebugImplIsTheTextOfTheDebugFormatAndAnOwnedStringComparesWithAStrByText() {
        val generated =
            compileAndVerify(
                scratchName = "debug-impl-to-string",
                packageName = "io.github.kotlinmania.debugtext",
                rustSource =
                    """
                    use core::fmt;

                    pub struct Sealed {
                        pub secret: u8,
                    }

                    impl fmt::Debug for Sealed {
                        fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                            f.debug_struct("Sealed").finish()
                        }
                    }

                    pub fn debug_text(value: &Sealed) -> String {
                        format!("{:?}", value)
                    }

                    pub fn debug_is_sealed(value: &Sealed) -> bool {
                        format!("{:?}", value) == "Sealed"
                    }

                    pub fn str_first_differs(value: &Sealed) -> bool {
                        "Sealed" != format!("{:?}", value)
                    }

                    pub fn asserted(value: &Sealed) {
                        assert_eq!(format!("{:?}", value), "Sealed");
                    }
                    """,
                probeBody =
                    """
                    fun verify() {
                        val sealed = Sealed(secret = 7u.toUByte())
                        check(debugText(sealed).asStr() == "Sealed")
                        check(debugIsSealed(sealed))
                        check(!strFirstDiffers(sealed))
                        asserted(sealed)
                    }
                    """,
            )
        kotlin.test.assertContains(generated, "override fun toString(): String = StringBuilder().also { this.fmt(it) }.toString()")
        kotlin.test.assertContains(generated, ".asStr() == \"Sealed\"")
    }

    @Test
    fun aByteStringLiteralBoundToALocalIsTheByteSliceItsUsesTake() {
        val generated =
            compileAndVerify(
                scratchName = "byte-string-local",
                packageName = "io.github.kotlinmania.bytelocal",
                rustSource =
                    """
                    pub fn sum(bytes: &[u8]) -> u32 {
                        let mut total = 0u32;
                        for b in bytes {
                            total += *b as u32;
                        }
                        total
                    }

                    pub fn sum_of_literal() -> u32 {
                        let bytes = b"abc";
                        sum(bytes)
                    }

                    pub fn literal_equals(bytes: &[u8]) -> bool {
                        let expected = b"abc";
                        bytes == expected
                    }
                    """,
                probeBody =
                    """
                    fun verify() {
                        check(sumOfLiteral() == 294u)
                        check(literalEquals(io.github.kotlinmania.rustlang.core.ptr.SliceRef.staticBytes("abc")))
                        check(!literalEquals(io.github.kotlinmania.rustlang.core.array.RustArray.of(io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts.U8, 1u.toUByte())))
                    }
                    """,
            )
        kotlin.test.assertContains(generated, "val bytes = SliceRef.staticBytes(\"abc\")")
    }

    @Test
    fun heldIteratorsExactSizeAndLenOverflowCompileAndRunOnJvm() {
        val suffix = randomLong().toULong().toString()
        val root = File(scratchBase.toString(), "held-iterators-runtime-$suffix").absoluteFile
        val repo = File(root, "demo-kotlin")
        val ns = "io.github.kotlinmania.iterprobe"
        val sources =
            listOf(
                "lib.rs" to "pub mod flat;\npub mod stripped;\npub mod limb;\npub mod test_util;",
                "flat.rs" to
                    """
                    use core::iter::FlatMap;
                    use core::mem::size_of;
                    #[derive(Clone)]
                    pub struct ArrayFlatMap<I, Item, F, const LEN: usize> { inner: FlatMap<I, [Item; LEN], F>, remaining: usize }
                    impl<I, Item, F, const LEN: usize> ArrayFlatMap<I, Item, F, LEN> where I: ExactSizeIterator, F: FnMut(I::Item) -> [Item; LEN] {
                        pub fn new(inner: I, f: F) -> Option<Self> {
                            let remaining = inner.len().checked_mul(LEN)?;
                            let inner = inner.flat_map(f);
                            Some(Self { inner, remaining })
                        }
                    }
                    impl<I, Item, F, const LEN: usize> Iterator for ArrayFlatMap<I, Item, F, LEN> where I: Iterator, F: FnMut(I::Item) -> [Item; LEN] {
                        type Item = Item;
                        fn next(&mut self) -> Option<Self::Item> {
                            let result = self.inner.next();
                            if result.is_some() { self.remaining -= 1; }
                            result
                        }
                        fn size_hint(&self) -> (usize, Option<usize>) { (self.remaining, Some(self.remaining)) }
                    }
                    impl<I, Item, F, const LEN: usize> ExactSizeIterator for ArrayFlatMap<I, Item, F, LEN> where I: Iterator, F: FnMut(I::Item) -> [Item; LEN] {}

                    pub struct DownwardCounter { pub remaining: usize }
                    impl Iterator for DownwardCounter {
                        type Item = usize;
                        fn next(&mut self) -> Option<Self::Item> {
                            if self.remaining > 0 {
                                let result = self.remaining;
                                self.remaining -= 1;
                                Some(result)
                            } else {
                                None
                            }
                        }
                        fn size_hint(&self) -> (usize, Option<usize>) { (self.remaining, Some(self.remaining)) }
                    }
                    impl ExactSizeIterator for DownwardCounter {}

                    pub fn check_len_overflow() -> bool {
                        let max: usize = usize::MAX / size_of::<usize>();
                        let ok_mapped = ArrayFlatMap::new(DownwardCounter { remaining: max }, usize::to_be_bytes);
                        let over_mapped = ArrayFlatMap::new(DownwardCounter { remaining: max + 1 }, usize::to_be_bytes);
                        ok_mapped.as_ref().map(|m| m.len()) == Some(max * size_of::<usize>()) && over_mapped.is_none()
                    }
                    """.trimIndent(),
                "stripped.rs" to
                    """
                    use core::iter::Peekable;
                    pub struct LeadingZerosStripped<I> where I: Iterator { inner: Peekable<I> }
                    impl<I> Clone for LeadingZerosStripped<I> where I: Iterator, Peekable<I>: Clone {
                        fn clone(&self) -> Self { Self { inner: self.inner.clone() } }
                    }
                    impl<I> LeadingZerosStripped<I> where I: ExactSizeIterator<Item = u8> {
                        pub fn new(inner: I) -> Self {
                            let mut len = inner.len();
                            let mut inner = inner.peekable();
                            while len > 1 && inner.next_if_eq(&0).is_some() { len -= 1; }
                            Self { inner }
                        }
                    }
                    impl<I> Iterator for LeadingZerosStripped<I> where I: Iterator {
                        type Item = I::Item;
                        fn next(&mut self) -> Option<Self::Item> { self.inner.next() }
                        fn size_hint(&self) -> (usize, Option<usize>) { self.inner.size_hint() }
                    }
                    impl<I> ExactSizeIterator for LeadingZerosStripped<I> where I: ExactSizeIterator {}
                    """.trimIndent(),
                "test_util.rs" to
                    """
                    pub fn assert_iterator<T>(it: impl ExactSizeIterator<Item = T> + Clone, expected: &[T])
                    where
                        T: Copy + core::fmt::Debug + PartialEq,
                    {
                        assert_exact_size_iterator(it.clone(), expected);
                        assert_exact_size_iterator(it, expected);
                    }
                    fn assert_exact_size_iterator<T>(mut it: impl ExactSizeIterator<Item = T>, expected: &[T])
                    where
                        T: Copy + core::fmt::Debug + PartialEq,
                    {
                        assert_eq!(it.len(), expected.len());
                        for i in 0..expected.len() {
                            assert_eq!(it.len(), expected.len() - i);
                            assert_eq!(it.next(), Some(expected[i]));
                        }
                        assert_eq!(it.len(), 0);
                        assert_eq!(it.next(), None);
                    }
                    """.trimIndent(),
                "limb.rs" to
                    """
                    use crate::flat::ArrayFlatMap;
                    use crate::stripped::LeadingZerosStripped;
                    pub fn unstripped_be_bytes(limbs: &[u64]) -> impl ExactSizeIterator<Item = u8> + Clone + '_ {
                        ArrayFlatMap::new(limbs.iter().rev().copied(), u64::to_be_bytes).unwrap()
                    }
                    pub fn be_bytes(limbs: &[u64]) -> LeadingZerosStripped<impl ExactSizeIterator<Item = u8> + Clone + '_> {
                        LeadingZerosStripped::new(unstripped_be_bytes(limbs))
                    }
                    """.trimIndent(),
            )

        try {
            File(repo, "gradle.properties").apply {
                parentFile.mkdirs()
                writeText("project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=$ns\nproject.features=\n")
            }
            for ((rel, body) in sources) {
                File(repo, "tmp/demo/src/$rel").apply {
                    parentFile.mkdirs()
                    writeText(body + "\n")
                }
            }
            runSingleFileCommand(args = arrayOf("-r", "--force", File(repo, "tmp/demo/src").absolutePath, "-o", repo.absolutePath), report = {})

            val probeFile =
                File(repo, "Probe.kt").apply {
                    writeText(
                        """
                        package $ns.probe

                        import $ns.flat.checkLenOverflow
                        import $ns.limb.beBytes
                        import $ns.limb.unstrippedBeBytes
                        import $ns.testutil.assertIterator

                        object Probe {
                            @JvmStatic
                            fun verify() {
                                check(checkLenOverflow())
                                val limbs = io.github.kotlinmania.rustlang.core.array.RustArray.of(io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts.U64, 0x0102030405060708uL, 0x0000000000000009uL)
                                val stripped = beBytes(limbs)
                                val expected = io.github.kotlinmania.rustlang.core.array.RustArray.of(io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts.U8, 9u.toUByte(), 1u.toUByte(), 2u.toUByte(), 3u.toUByte(), 4u.toUByte(), 5u.toUByte(), 6u.toUByte(), 7u.toUByte(), 8u.toUByte())
                                assertIterator(stripped, expected) { it -> it.clone() }
                                val unstripped = unstrippedBeBytes(limbs)
                                check(unstripped.len().toULong() == 16uL)
                            }
                        }
                        """.trimIndent() + "\n",
                    )
                }

            val generatedKt =
                File(repo, "src")
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .toList()
            val classesOut = File(root, "classes")
            compileGeneratedKotlinFiles(generatedKt + probeFile, classesOut)
            URLClassLoader(arrayOf(classesOut.toURI().toURL()), this::class.java.classLoader).use { cl ->
                val cls = cl.loadClass("$ns.probe.Probe")
                cls.getDeclaredMethod("verify").invoke(null)
            }
        } finally {
            deleteRecursively(KmPath(root.absolutePath))
        }
    }

    @Test
    fun silentTranslatorFixesCompileAndRunOnJvm() {
        val ns = "io.github.kotlinmania.probe.silentfixes"
        val root = File("build/test-scratch/silent-fixes-jvm-${randomLong()}").apply { mkdirs() }
        val repo = File(root, "demo-kotlin")
        val sources =
            listOf(
                "lib.rs" to
                    """
                    pub mod word;
                    pub mod custom_ops;
                    pub mod checks;
                    """.trimIndent(),
                "word.rs" to "pub type Word = u64;",
                "custom_ops.rs" to
                    """
                    pub fn read(x: u32) -> u32 { x + 10 }
                    pub fn once(x: u32) -> u32 { x * 3 }
                    """.trimIndent(),
                "checks.rs" to
                    """
                    use core::ffi::c_void;
                    use core::mem::{align_of, size_of};
                    use core::sync::atomic::{AtomicUsize, Ordering};
                    use crate::custom_ops::{once, read};
                    use crate::word::Word;

                    #[repr(C, align(64))]
                    pub struct AlignedStorage<const N: usize>([u64; N]);

                    #[repr(align(32))]
                    pub struct PlainAligned(pub u64);

                    #[repr(C)]
                    pub struct DynamicUsizeFields {
                        pub off: usize,
                        pub delta: isize,
                    }

                    #[repr(C)]
                    #[derive(Copy, Clone, Debug, PartialEq)]
                    pub struct PairItem {
                        pub left: u32,
                        pub right: u32,
                    }

                    const _: () = assert!(align_of::<AlignedStorage<1>>() == 64);
                    const _: () = assert!(align_of::<PlainAligned>() == 32);

                    pub fn next_counter() -> usize {
                        static COUNTER: AtomicUsize = AtomicUsize::new(0);
                        COUNTER.fetch_add(1, Ordering::Relaxed)
                    }

                    pub fn swap_u32(a: &mut u32, b: &mut u32) {
                        core::mem::swap(a, b);
                    }

                    pub fn swap_word(a: &mut Word, b: &mut Word) {
                        core::mem::swap(a, b);
                    }

                    pub fn swap_pair(mut a: u32, mut b: u32) -> (u32, u32) {
                        core::mem::swap(&mut a, &mut b);
                        (a, b)
                    }

                    extern "C" {
                        fn host_fill_bytes(ptr: *mut c_void, len: usize);
                        fn host_fill_pairs(ptr: *mut PairItem, count: usize);
                    }

                    pub fn fill_casted_bytes(buf: &mut [u8]) {
                        unsafe { host_fill_bytes(buf.as_mut_ptr().cast(), buf.len()) }
                    }

                    pub fn fill_pairs(items: &mut [PairItem]) {
                        unsafe { host_fill_pairs(items.as_mut_ptr(), items.len()) }
                    }

                    pub fn format_ints(pos: i32, neg: i32, hex_v: u32, u_val: usize, i_val: isize) -> String {
                        format!(
                            "{:05}|{:05}|{:+05}|{:<5}|{:>5}|{:^5}|{:_^5}|{:#06x}|{:#X}|{:08b}|{:o}|{:+}|{:04}",
                            pos, neg, neg, pos, pos, pos, neg, hex_v, hex_v, 5u8, u_val, u_val, i_val
                        )
                    }

                    pub fn ref_sizes() -> (usize, usize, usize, usize, usize) {
                        (
                            size_of::<&u8>(),
                            size_of::<&AlignedStorage<1>>(),
                            size_of::<&[u8]>(),
                            size_of::<&str>(),
                            align_of::<AlignedStorage<1>>(),
                        )
                    }

                    pub fn copy_exact_slice(dst: &mut [u8], src: &[u8]) {
                        dst.copy_from_slice(src);
                    }

                    pub fn copy_subslice_range(dst: &mut [u8], start: usize, end: usize, src: &[u8]) {
                        dst[start..end].copy_from_slice(src);
                    }

                    pub fn call_custom_read_and_once(x: u32) -> u32 {
                        const _: () = assert!(1 + 2 == 3);
                        read(x) + once(x)
                    }

                    pub fn parse_usize_str(s: &str) -> bool {
                        s.parse::<usize>().is_ok()
                    }
                    """.trimIndent(),
            )

        try {
            File(repo, "gradle.properties").apply {
                parentFile.mkdirs()
                writeText("project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=$ns\nproject.features=\n")
            }
            for ((rel, body) in sources) {
                File(repo, "tmp/demo/src/$rel").apply {
                    parentFile.mkdirs()
                    writeText(body + "\n")
                }
            }
            runSingleFileCommand(args = arrayOf("-r", "--force", File(repo, "tmp/demo/src").absolutePath, "-o", repo.absolutePath), report = {})

            val checksDir = File(repo, "src/jvm/jvmMain/kotlin/io/github/kotlinmania/probe/silentfixes/checks").apply { mkdirs() }
            val hostActuals =
                File(checksDir, "HostFfiActuals.kt").apply {
                    writeText(
                        """
                        package $ns.checks

                        import io.github.kotlinmania.rustlang.core.Usize
                        import io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts
                        import io.github.kotlinmania.rustlang.core.ptr.MutPtr

                        public actual fun hostFillBytes(ptr: MutPtr, len: Usize) {
                            val count = len.toInt()
                            for (i in 0 until count) {
                                PrimitiveLayouts.U8.writeNative(ptr.rawAddress + i.toLong(), (0xA0 + i).toUByte())
                            }
                        }

                        public actual fun hostFillPairs(ptr: MutPtr, count: Usize) {
                            val layout = PairItem.TYPE_LAYOUT
                            val n = count.toInt()
                            for (i in 0 until n) {
                                layout.writeNative(
                                    ptr.rawAddress + i.toLong() * layout.strideBytes,
                                    PairItem((10 + i).toUInt(), (20 + i).toUInt()),
                                )
                            }
                        }
                        """.trimIndent() + "\n",
                    )
                }

            val probeFile =
                File(repo, "Probe.kt").apply {
                    writeText(
                        """
                        package $ns.probe

                        import $ns.checks.DynamicUsizeFields
                        import $ns.checks.PairItem
                        import $ns.checks.callCustomReadAndOnce
                        import $ns.checks.copyExactSlice
                        import $ns.checks.copySubsliceRange
                        import $ns.checks.fillCastedBytes
                        import $ns.checks.fillPairs
                        import $ns.checks.formatInts
                        import $ns.checks.nextCounter
                        import $ns.checks.parseUsizeStr
                        import $ns.checks.refSizes
                        import $ns.checks.swapPair
                        import $ns.checks.swapU32
                        import $ns.checks.swapWord
                        import io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts
                        import io.github.kotlinmania.rustlang.core.mem.withStackFrame
                        import io.github.kotlinmania.rustlang.core.ptr.MutRef
                        import io.github.kotlinmania.rustlang.core.toIsize
                        import io.github.kotlinmania.rustlang.core.toUsize

                        object Probe {
                            @JvmStatic
                            fun verify() {
                                // 1. Function-local static state persists across calls
                                check(nextCounter() == 0u.toUsize())
                                check(nextCounter() == 1u.toUsize())
                                check(nextCounter() == 2u.toUsize())

                                // 2. mem::swap on scalar refs, cross-module scalar alias refs, and locals
                                withStackFrame { frame ->
                                    val c1 = frame.alloc(PrimitiveLayouts.U32, 11u)
                                    val c2 = frame.alloc(PrimitiveLayouts.U32, 22u)
                                    val r1 = MutRef(c1.asMutPtr().rawAddress, PrimitiveLayouts.U32)
                                    val r2 = MutRef(c2.asMutPtr().rawAddress, PrimitiveLayouts.U32)
                                    swapU32(r1, r2)
                                    check(r1.read() == 22u && r2.read() == 11u)

                                    val w1 = frame.alloc(PrimitiveLayouts.U64, 101uL)
                                    val w2 = frame.alloc(PrimitiveLayouts.U64, 202uL)
                                    val wr1 = MutRef(w1.asMutPtr().rawAddress, PrimitiveLayouts.U64)
                                    val wr2 = MutRef(w2.asMutPtr().rawAddress, PrimitiveLayouts.U64)
                                    swapWord(wr1, wr2)
                                    check(wr1.read() == 202uL && wr2.read() == 101uL)
                                }
                                check(swapPair(7u, 9u) == Pair(9u, 7u))

                                // 3. Casted as_mut_ptr() and struct-element slice readback
                                val buf = io.github.kotlinmania.rustlang.core.array.RustArray.of(PrimitiveLayouts.U8, 0u.toUByte(), 0u.toUByte(), 0u.toUByte())
                                fillCastedBytes(buf)
                                check(buf == io.github.kotlinmania.rustlang.core.array.RustArray.of(PrimitiveLayouts.U8, 0xA0u.toUByte(), 0xA1u.toUByte(), 0xA2u.toUByte()))

                                val pairs = io.github.kotlinmania.rustlang.core.array.RustArray.of(PairItem.TYPE_LAYOUT, PairItem(0u, 0u), PairItem(0u, 0u))
                                fillPairs(pairs)
                                check(pairs[0] == PairItem(10u, 20u) && pairs[1] == PairItem(11u, 21u))

                                // 4. Integer format specs
                                formatInts(42, -42, 10u, 9u.toUsize(), (-7).toIsize()).use { formatted ->
                                    val text = formatted.asStr()
                                    check(text == "00042|-0042|-0042|42   |   42| 42  |_-42_|0x000a|0xA|00000101|11|+9|-007") {
                                        "Unexpected format output: ${'$'}text"
                                    }
                                }

                                // 5. size_of::<&T>() at runtime & align_of::<AlignedStorage<1>>()
                                val (sRef, sAlignedRef, sSliceRef, sStrRef, alignedAlign) = refSizes()
                                check(sRef == 8u.toUsize())
                                check(sAlignedRef == 8u.toUsize())
                                check(sSliceRef == 16u.toUsize())
                                check(sStrRef == 16u.toUsize())
                                check(alignedAlign == 64u.toUsize())

                                // 6. copy_from_slice length equality checks
                                val dst = io.github.kotlinmania.rustlang.core.array.RustArray.of(PrimitiveLayouts.U8, 1u.toUByte(), 2u.toUByte(), 3u.toUByte(), 4u.toUByte())
                                copyExactSlice(dst, io.github.kotlinmania.rustlang.core.array.RustArray.of(PrimitiveLayouts.U8, 5u.toUByte(), 6u.toUByte(), 7u.toUByte(), 8u.toUByte()))
                                check(dst == io.github.kotlinmania.rustlang.core.array.RustArray.of(PrimitiveLayouts.U8, 5u.toUByte(), 6u.toUByte(), 7u.toUByte(), 8u.toUByte()))
                                copySubsliceRange(dst, 1u.toUsize(), 3u.toUsize(), io.github.kotlinmania.rustlang.core.array.RustArray.of(PrimitiveLayouts.U8, 9u.toUByte(), 10u.toUByte()))
                                check(dst == io.github.kotlinmania.rustlang.core.array.RustArray.of(PrimitiveLayouts.U8, 5u.toUByte(), 9u.toUByte(), 10u.toUByte(), 8u.toUByte()))

                                var threwExact = false
                                try {
                                    copyExactSlice(dst, io.github.kotlinmania.rustlang.core.array.RustArray.of(PrimitiveLayouts.U8, 1u.toUByte()))
                                } catch (_: IllegalArgumentException) {
                                    threwExact = true
                                }
                                check(threwExact)

                                var threwRange = false
                                try {
                                    copySubsliceRange(dst, 1u.toUsize(), 3u.toUsize(), io.github.kotlinmania.rustlang.core.array.RustArray.of(PrimitiveLayouts.U8, 1u.toUByte(), 2u.toUByte(), 3u.toUByte()))
                                } catch (_: IllegalArgumentException) {
                                    threwRange = true
                                }
                                check(threwRange)

                                // 7 & 8. Crate read/once and unnamed const assertions
                                check(callCustomReadAndOnce(5u) == 15u + 15u)

                                // 9. Dynamic usize struct layout & parse::<usize>()
                                check(DynamicUsizeFields.TYPE_LAYOUT.sizeBytes == PrimitiveLayouts.USIZE.sizeBytes + PrimitiveLayouts.ISIZE.sizeBytes)
                                check(parseUsizeStr("42"))
                                check(!parseUsizeStr("99999999999999999999999999"))
                            }
                        }
                        """.trimIndent() + "\n",
                    )
                }

            val commonKt =
                File(repo, "src/common/commonMain")
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .toList()
            val classesOut = File(root, "classes")
            compileGeneratedKotlinFiles(commonKt + hostActuals + probeFile, classesOut, commonSources = commonKt)
            URLClassLoader(arrayOf(classesOut.toURI().toURL()), this::class.java.classLoader).use { loader ->
                val cls = loader.loadClass("$ns.probe.Probe")
                cls.getDeclaredMethod("verify").invoke(null)
            }
            check(hostActuals.exists())
        } finally {
            deleteRecursively(KmPath(root.absolutePath))
        }
    }

    @Test
    fun nativeArraysSlicesAndBytesCompileAndRunOnJvm() {
        val ns = "io.github.kotlinmania.probe.nativearrays"
        val suffix = randomLong().toULong().toString()
        val root = File(scratchBase.toString(), "native-arrays-runtime-$suffix").absoluteFile
        val repo = File(root, "demo-kotlin")
        val sources =
            listOf(
                "lib.rs" to "pub mod arrays;\npub mod buf;\npub mod holder;",
                "arrays.rs" to
                    """
                    use core::num::Wrapping;
                    use std::io::IoSlice;

                    #[repr(C)]
                    pub struct KeyBlock {
                        pub key: [u8; 32],
                        pub tag: u32,
                    }

                    pub fn make_key(seed: u8) -> KeyBlock {
                        KeyBlock { key: [seed; 32], tag: 7 }
                    }

                    pub fn xor_first(buf: &mut [u8; 4], mask: u8) {
                        buf[0] ^= mask;
                        buf[3] ^= mask;
                    }

                    pub fn mutate_via_try_into(bytes: &mut [u8], mask: u8) -> bool {
                        if let Ok(arr) = (&mut bytes[1..5]).try_into() {
                            xor_first(arr, mask);
                            true
                        } else {
                            false
                        }
                    }

                    pub fn copy_via_try_into(bytes: &[u8]) -> Option<[u8; 4]> {
                        bytes[0..4].try_into().ok()
                    }

                    pub fn sum_hello_and_vec(extra: &[u8]) -> u32 {
                        let hello: &[u8] = b"hello";
                        let mut v: Vec<u8> = Vec::new();
                        v.extend_from_slice(hello);
                        v.extend_from_slice(extra);
                        let ios = IoSlice::new(v.as_slice());
                        let mut sum = 0u32;
                        for b in ios.iter() {
                            sum += *b as u32;
                        }
                        sum
                    }

                    pub fn wrapping_words() -> [Wrapping<u32>; 8] {
                        let mut w = [Wrapping(0u32); 8];
                        w[0] = Wrapping(0xFFFF_FFFFu32) + Wrapping(2u32);
                        w[7] = Wrapping(42u32);
                        w
                    }

                    pub fn endian_roundtrip(x: u32, n: usize) -> (u32, usize) {
                        let xb = x.to_be_bytes();
                        let nb = n.to_be_bytes();
                        (u32::from_be_bytes(xb), nb.len())
                    }

                    pub fn sum_fixed_16(arr: &[u8; 16]) -> u32 {
                        let mut s = 0u32;
                        for b in arr.iter() {
                            s += *b as u32;
                        }
                        s
                    }
                    """.trimIndent(),
                "buf.rs" to
                    """
                    pub trait MiniBuf {
                        fn remaining(&self) -> usize;
                        fn doubled_remaining(&self) -> usize {
                            self.remaining() * 2
                        }
                    }
                    """.trimIndent(),
                "holder.rs" to
                    """
                    use core::ops::Deref;
                    use crate::buf::MiniBuf;

                    pub struct ByteHolder {
                        pub inner: Vec<u8>,
                    }

                    impl Deref for ByteHolder {
                        type Target = [u8];
                        fn deref(&self) -> &[u8] {
                            self.inner.as_slice()
                        }
                    }

                    impl MiniBuf for ByteHolder {
                        fn remaining(&self) -> usize {
                            self.inner.len()
                        }
                    }

                    pub fn holder_doubled(h: &ByteHolder) -> usize {
                        h.doubled_remaining()
                    }
                    """.trimIndent(),
            )
        try {
            File(repo, "gradle.properties").apply {
                parentFile.mkdirs()
                writeText("project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=$ns\nproject.features=\n")
            }
            for ((rel, body) in sources) {
                File(repo, "tmp/demo/src/$rel").apply {
                    parentFile.mkdirs()
                    writeText(body + "\n")
                }
            }
            runSingleFileCommand(args = arrayOf("-r", "--force", File(repo, "tmp/demo/src").absolutePath, "-o", repo.absolutePath), report = {})

            val holderKt =
                File(repo, "src/common/commonMain")
                    .walkTopDown()
                    .first { it.isFile && it.name == "Holder.kt" }
                    .readText()
            check(!holderKt.contains("h.deref().doubledRemaining()")) {
                "Expected no spurious .deref() on trait default method call:\n$holderKt"
            }

            val probeFile =
                File(repo, "Probe.kt").apply {
                    writeText(
                        """
                        package $ns.probe

                        import $ns.arrays.KeyBlock
                        import $ns.arrays.copyViaTryInto
                        import $ns.arrays.endianRoundtrip
                        import $ns.arrays.makeKey
                        import $ns.arrays.mutateViaTryInto
                        import $ns.arrays.sumFixed16
                        import $ns.arrays.sumHelloAndVec
                        import $ns.arrays.wrappingWords
                        import $ns.holder.ByteHolder
                        import $ns.holder.holderDoubled
                        import io.github.kotlinmania.rustlang.alloc.vec.Vec
                        import io.github.kotlinmania.rustlang.alloc.vec.withCapacity
                        import io.github.kotlinmania.rustlang.core.array.RustArray
                        import io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts
                        import io.github.kotlinmania.rustlang.core.toUsize

                        object Probe {
                            @JvmStatic
                            fun verify() {
                                val k = makeKey(5u)
                                check(k.key.len == 32.toUsize() && k.key[0] == 5u.toUByte() && k.key[31] == 5u.toUByte() && k.tag == 7u)
                                check(KeyBlock.TYPE_LAYOUT.sizeBytes == 36L)

                                val buf = RustArray.of(PrimitiveLayouts.U8, 1u.toUByte(), 2u.toUByte(), 3u.toUByte(), 4u.toUByte(), 5u.toUByte(), 6u.toUByte())
                                check(mutateViaTryInto(buf, 0xFFu))
                                check(buf[0] == 1u.toUByte() && buf[1] == (2u xor 0xFFu).toUByte() && buf[4] == (5u xor 0xFFu).toUByte() && buf[5] == 6u.toUByte())

                                val copied = copyViaTryInto(buf)
                                check(copied != null && copied.len == 4.toUsize() && copied[0] == 1u.toUByte())

                                val fixed = RustArray.filled(16, 3u.toUByte(), PrimitiveLayouts.U8)
                                check(sumFixed16(fixed) == 48u)

                                val extra = RustArray.of(PrimitiveLayouts.U8, 1u.toUByte(), 2u.toUByte())
                                check(sumHelloAndVec(extra) == 532u + 3u)

                                val words = wrappingWords()
                                check(words[0].value == 1u && words[7].value == 42u)

                                val (rt, nLen) = endianRoundtrip(0x12345678u, 9.toUsize())
                                check(rt == 0x12345678u && nLen == 8.toUsize())

                                val v = Vec.withCapacity(3.toUsize(), PrimitiveLayouts.U8)
                                v.push(1u.toUByte()); v.push(2u.toUByte()); v.push(3u.toUByte())
                                check(holderDoubled(ByteHolder(v)) == 6.toUsize())
                            }
                        }
                        """.trimIndent() + "\n",
                    )
                }

            val commonKt =
                File(repo, "src/common/commonMain")
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .toList()
            val classesOut = File(root, "classes")
            compileGeneratedKotlinFiles(commonKt + probeFile, classesOut, commonSources = commonKt)
            URLClassLoader(arrayOf(classesOut.toURI().toURL()), this::class.java.classLoader).use { loader ->
                val cls = loader.loadClass("$ns.probe.Probe")
                cls.getDeclaredMethod("verify").invoke(null)
            }
        } finally {
            deleteRecursively(KmPath(root.absolutePath))
        }
    }
}
