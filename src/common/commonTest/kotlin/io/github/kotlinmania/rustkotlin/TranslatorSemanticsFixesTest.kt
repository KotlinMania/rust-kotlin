package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import io.github.kotlinmania.io.files.Path as KmPath

/** Regression checks for function-local statics, mem::swap, C buffer readback, integer formats, layout queries, copy_from_slice, unnamed const checks, read/once scoping, and WASI usize lowering. */
class TranslatorSemanticsFixesTest {
    private val root = KmPath("build/test-scratch/translator-semantics-fixes-test")

    private fun deleteTree(path: KmPath) {
        if (!SystemFileSystem.exists(path)) return
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
            for (child in SystemFileSystem.list(path)) deleteTree(child)
        }
        SystemFileSystem.delete(path, mustExist = false)
    }

    private fun writeFile(path: KmPath, content: String) {
        path.parent?.let { SystemFileSystem.createDirectories(it) }
        SystemFileSystem.sink(path).buffered().use { it.writeString(content) }
    }

    @BeforeTest
    fun startEmpty() {
        deleteTree(root)
        clearCargoDiscoveryCache()
    }

    @AfterTest
    fun leaveNothing() {
        clearCargoDiscoveryCache()
        deleteTree(root)
    }

    private fun translateCrate(case: String, vararg sources: Pair<String, String>): (String) -> String {
        val repo = KmPath(root, "$case/demo-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=io.github.kotlinmania.demo\nproject.features=\n",
        )
        for ((path, text) in sources) writeFile(KmPath(repo, "tmp/demo/src/$path"), text + "\n")
        runSingleFileCommand(args = arrayOf("-r", "--force", KmPath(repo, "tmp/demo/src").toString(), "-o", repo.toString()), report = {})
        return { path -> readKmFileText(KmPath(repo, "src/${path.substringBefore(':')}/kotlin/io/github/kotlinmania/demo/${path.substringAfter(':')}")) }
    }

    @Test
    fun functionLocalStaticsHoistToFileLevelWithoutCollision() {
        val kt =
            renderSingleKotlinFile(
                """
                use core::sync::atomic::{AtomicUsize, Ordering};

                pub fn next_a() -> usize {
                    static COUNT: AtomicUsize = AtomicUsize::new(0);
                    COUNT.fetch_add(1, Ordering::Relaxed)
                }

                pub fn next_b() -> usize {
                    static COUNT: AtomicUsize = AtomicUsize::new(10);
                    COUNT.fetch_add(1, Ordering::Relaxed)
                }
                """.trimIndent(),
            ).text
        assertContains(kt, "private val COUNT: AtomicUsize = AtomicUsize.new(0u.toUsize())")
        assertContains(kt, "private val COUNTL9")
        assertContains(kt, "AtomicUsize.new(10u.toUsize())")
        assertFalse("    val COUNT:" in kt, kt)
    }

    @Test
    fun memSwapLowersForMutableRefsAndCrossModuleScalarAliases() {
        val file =
            translateCrate(
                "swap",
                "lib.rs" to "pub mod word;\npub mod swapper;",
                "word.rs" to "pub type Word = u64;",
                "swapper.rs" to
                    """
                    use crate::word::Word;

                    pub fn swap_words(a: &mut Word, b: &mut Word) {
                        core::mem::swap(a, b);
                    }

                    pub fn swap_locals(mut a: u32, mut b: u32) -> (u32, u32) {
                        core::mem::swap(&mut a, &mut b);
                        (a, b)
                    }
                    """.trimIndent(),
            )
        val swapper = file("common/commonMain:swapper/Swapper.kt")
        assertContains(swapper, "public fun swapWords(a: MutRef<Word>, b: MutRef<Word>)")
        assertContains(swapper, "a.read()")
        assertContains(swapper, "a.write(b.read())")
        assertContains(swapper, "aStorage.read()")
        assertContains(swapper, "aStorage.write(bStorage.read())")
    }

    @Test
    fun castedAsMutPtrAndStructSlicesReadBackAfterCalls() {
        val kt =
            renderSingleKotlinFile(
                """
                use core::ffi::{c_int, c_void};

                #[repr(C)]
                #[derive(Copy, Clone)]
                pub struct PairItem {
                    pub a: u32,
                    pub b: u32,
                }

                extern "C" {
                    fn libc_fill_bytes(ptr: *mut c_void, len: usize) -> c_int;
                    fn fill_pairs(ptr: *mut PairItem, count: usize);
                }

                pub fn call_casted(buf: &mut [u8]) -> i32 {
                    unsafe { libc_fill_bytes(buf.as_mut_ptr().cast(), buf.len()) as i32 }
                }

                pub fn call_local_ptr(buf: &mut [u8]) -> i32 {
                    let p = buf.as_mut_ptr() as *mut c_void;
                    unsafe { libc_fill_bytes(p, buf.len()) as i32 }
                }

                pub fn call_structs(items: &mut [PairItem]) {
                    unsafe { fill_pairs(items.as_mut_ptr(), items.len()) }
                }
                """.trimIndent(),
            ).text
        assertContains(kt, "withStackFrame { callFrame -> val subSlice0 = callFrame.allocMutPtr(buf)")
        assertContains(kt, "PrimitiveLayouts.U8.readNative(subSlice0.rawAddress + subIdx0 * PrimitiveLayouts.U8.strideBytes)")
        assertContains(kt, "PairItem.typeLayout()")
        assertContains(kt, "val subSlice0 = callFrame.allocSlice(PairItem.typeLayout(), items.size) { items[it] }.asMutPtr()")
        assertContains(kt, "PairItem.typeLayout().readNative(subSlice0.rawAddress + subIdx0 * PairItem.typeLayout().strideBytes)")
    }

    @Test
    fun integerFormatSpecsSupportWidthSignCenterAndPrefix() {
        val kt =
            renderSingleKotlinFile(
                """
                pub fn fmt_cases(pos: i32, neg: i32, hex_v: u32) -> String {
                    format!("{:05}|{:05}|{:+05}|{:<5}|{:>5}|{:^5}|{:_^5}|{:#X}", pos, neg, neg, pos, pos, pos, pos, hex_v)
                }
                """.trimIndent(),
            ).text
        assertContains(kt, "0uL - v.toULong()")
        assertContains(kt, ".padEnd(5)")
        assertContains(kt, ".padStart(5)")
        assertContains(kt, "\"0x\" + hexV.toString(16).uppercase()")
    }

    @Test
    fun sizeOfReferenceIsRuntimeAndAlignedStructPreservesExplicitAlign() {
        val kt =
            renderSingleKotlinFile(
                """
                use core::mem::{align_of, size_of};

                #[repr(C, align(64))]
                pub struct AlignedStorage<const N: usize>([u64; N]);

                #[repr(C, align(64))]
                pub struct MultiAligned<const N: usize> {
                    pub lanes: [u64; N],
                    pub tag: u8,
                }

                const _ALIGN_CHECK: () = assert!(align_of::<AlignedStorage<1>>() == 64);
                const _MULTI_CHECK: () = assert!(align_of::<MultiAligned<2>>() == 64);

                pub fn ptr_sizes() -> (usize, usize, usize) {
                    (size_of::<&u8>(), size_of::<&AlignedStorage<1>>(), size_of::<&[u8]>())
                }
                """.trimIndent(),
            ).text
        assertContains(kt, "AlignedTypeLayout(TransparentTypeLayout(PrimitiveArrayLayouts.uLongArray(1)")
        assertContains(kt, "MultiAligned.typeLayout(n = 2u.toUsize())")
        assertContains(kt, "public val ALIGN_CHECK: Unit = check(alignOf<AlignedStorage>(")
        assertContains(kt, "PrimitiveLayouts.USIZE.sizeBytes.toUsize()")
        assertContains(kt, "(PrimitiveLayouts.USIZE.sizeBytes * 2L).toUsize()")
    }

    @Test
    fun unnamedConstAssertionsEmittedWithoutDroppingAndPureItemBlocksStayClean() {
        val kt =
            renderSingleKotlinFile(
                """
                pub trait Marker {}
                pub struct Target;
                const _: () = { impl Marker for Target {} };
                const _: () = assert!(1 + 1 == 2);

                pub fn local_check() {
                    const _: () = assert!(2 + 2 == 4);
                }
                """.trimIndent(),
            ).text
        assertContains(kt, "private val constCheckL")
        assertContains(kt, "check(1 + 1 == 2)")
        assertContains(kt, "check(2 + 2 == 4)")
        assertContains(kt, "public open class Target : Marker")
    }

    @Test
    fun crateReadAndOnceAreNotHijackedByStdlibRules() {
        val file =
            translateCrate(
                "readonce",
                "lib.rs" to "pub mod helpers;\npub mod caller;",
                "helpers.rs" to
                    """
                    pub fn read(v: u32) -> u32 { v + 1 }
                    pub fn once(v: u32) -> u32 { v + 2 }
                    """.trimIndent(),
                "caller.rs" to
                    """
                    use crate::helpers::{read, once};

                    pub fn run_both(x: u32) -> u32 {
                        read(x) + once(x)
                    }
                    """.trimIndent(),
            )
        val caller = file("common/commonMain:caller/Caller.kt")
        assertContains(caller, "= read(x) + once(x)")
        assertFalse("typeLayoutT" in caller, caller)
        assertFalse("listOf(" in caller, caller)
    }

    @Test
    fun wasiUsizeStructLayoutIsDynamicAndParseChecksBounds() {
        val kt =
            renderSingleKotlinFile(
                """
                #[repr(C)]
                pub struct SpanInfo {
                    pub offset: usize,
                    pub signed_offset: isize,
                }

                pub fn parse_usize(s: &str) -> Result<usize, core::num::ParseIntError> {
                    s.parse::<usize>()
                }
                """.trimIndent(),
            ).text
        assertContains(kt, "FieldSpec(\"offset\", PrimitiveLayouts.USIZE.sizeBytes, PrimitiveLayouts.USIZE.alignBytes)")
        assertContains(kt, "FieldSpec(\"signedOffset\", PrimitiveLayouts.ISIZE.sizeBytes, PrimitiveLayouts.ISIZE.alignBytes)")
        assertContains(kt, "toULongOrNull()?.takeIf { it <= Usize.MAX.toULong() }?.toUsize()")
    }

    @Test
    fun pointerSizeOfUsesDynamicTargetLayouts() {
        val kt =
            renderSingleKotlinFile(
                """
                use core::mem::{align_of, size_of};

                pub fn raw_ptr_metrics() -> (usize, usize, usize, usize) {
                    (
                        size_of::<*const u8>(),
                        size_of::<*mut u8>(),
                        size_of::<*const [u8]>(),
                        align_of::<*mut [u8]>(),
                    )
                }
                """.trimIndent(),
            ).text
        assertContains(kt, "PrimitiveLayouts.CONST_PTR")
        assertContains(kt, "PrimitiveLayouts.MUT_PTR")
        assertFalse("constPtrLayout(64L)" in kt, kt)
        assertFalse("mutPtrLayout(64L)" in kt, kt)
        assertContains(kt, "(PrimitiveLayouts.USIZE.sizeBytes * 2L).toUsize()")
        assertContains(kt, "PrimitiveLayouts.USIZE.alignBytes.toUsize()")
    }

    @Test
    fun localAndCrateMemberLenAndCloneSuppressUnusedCoreImports() {
        val repo = KmPath(root, "member-imports/demo-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=io.github.kotlinmania.demo\nproject.features=\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/Cargo.toml"),
            "[package]\nname = \"demo\"\nversion = \"0.1.0\"\nedition = \"2021\"\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/src/lib.rs"),
            """
            pub mod reader;

            pub use reader::Reader;
            """.trimIndent() + "\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/src/reader.rs"),
            """
            #[derive(Clone)]
            pub struct Reader(pub usize);

            impl Reader {
                pub fn len(&self) -> usize { self.0 }
                pub fn use_self_len(&self) -> usize { self.len() }
            }
            """.trimIndent() + "\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/tests/tests.rs"),
            """
            use demo::Reader;

            #[test]
            fn reader_len_and_clone() {
                let r = Reader(3);
                assert_eq!(r.len(), 3);
                let r2 = r.clone();
                assert_eq!(r2.len(), 3);
            }
            """.trimIndent() + "\n",
        )
        runSingleFileCommand(args = arrayOf("-r", "--force", KmPath(repo, "tmp/demo").toString(), "-o", repo.toString()), report = {})
        val readerKt = readKmFileText(KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/demo/reader/Reader.kt"))
        val testsKt = readKmFileText(KmPath(repo, "src/common/commonTest/kotlin/io/github/kotlinmania/demo/tests/tests/TestsTests.kt"))
        assertFalse("import io.github.kotlinmania.rustlang.core.slice.len" in readerKt, readerKt)
        assertFalse("import io.github.kotlinmania.rustlang.core.str.len" in readerKt, readerKt)
        assertFalse("import io.github.kotlinmania.rustlang.core.clone.clone" in testsKt, testsKt)
        assertFalse("import io.github.kotlinmania.rustlang.core.slice.len" in testsKt, testsKt)
        assertFalse("import io.github.kotlinmania.rustlang.core.str.len" in testsKt, testsKt)
        assertFalse("import io.github.kotlinmania.rustlang.core.ptr.constptr.len" in testsKt, testsKt)
    }

    @Test
    fun batchSanitizationCoversMatchArmsTypedUnderscoresMultilineLocalsAndCargoTests() {
        val repo = KmPath(root, "sanitize-batch/demo-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=io.github.kotlinmania.demo\nproject.features=\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/Cargo.toml"),
            "[package]\nname = \"demo\"\nversion = \"0.1.0\"\nedition = \"2021\"\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/src/lib.rs"),
            """
            pub struct Boxed(pub u32);
            impl Boxed {
                pub fn take(&mut self) -> u32 { self.0 }
                pub fn build() -> Self { Boxed(1) }
            }

            pub fn check_match_val(opt: Option<u32>, f: impl FnOnce(&mut Boxed) -> u32) -> u32 {
                match opt {
                    Some(v) => {
                        let mut b = Boxed(v);
                        f(&mut b)
                    }
                    None => 0,
                }
            }
            """.trimIndent() + "\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/tests/tests.rs"),
            """
            use demo::Boxed;

            #[test]
            fn unused_locals_clean() {
                const _C: Boxed = Boxed(1);
                let _typed: Boxed = Boxed::build();
                let multi = demo::check_match_val(
                    Some(7),
                    |b| b.take(),
                );
                let _ = multi;
            }
            """.trimIndent() + "\n",
        )
        runSingleFileCommand(args = arrayOf("-r", "--force", KmPath(repo, "tmp/demo").toString(), "-o", repo.toString()), report = {})
        val libKt = readKmFileText(KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/demo/DemoFunctions.kt"))
        val testsKt = readKmFileText(KmPath(repo, "src/common/commonTest/kotlin/io/github/kotlinmania/demo/tests/tests/TestsTests.kt"))
        assertContains(libKt, "val b = Boxed(")
        assertFalse("var b =" in libKt, libKt)
        assertFalse("val C:" in testsKt, testsKt)
        assertContains(testsKt, "run<Boxed> { Boxed.build() }")
        assertFalse("val typed:" in testsKt, testsKt)
        assertFalse("val multi =" in testsKt, testsKt)
    }

    @Test
    fun libcCPrimitivesReexportCoreFfiPrimitiveValueClasses() {
        val kt =
            renderSingleKotlinFile(
                """
                pub type c_char = i8;
                pub type c_int = i32;
                pub type c_long = i64;
                pub type c_ulong = u64;
                pub type int32_t = i32;
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.libc",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text
        assertContains(kt, "public typealias CChar = io.github.kotlinmania.rustlang.core.ffi.primitives.CChar")
        assertContains(kt, "public typealias CInt = io.github.kotlinmania.rustlang.core.ffi.primitives.CInt")
        assertContains(kt, "public typealias CLong = io.github.kotlinmania.rustlang.core.ffi.primitives.CLong")
        assertContains(kt, "public typealias CUlong = io.github.kotlinmania.rustlang.core.ffi.primitives.CUlong")
        assertContains(kt, "public typealias Int32T = Int")
    }

    @Test
    fun nonRecursiveLibcInvocationKeepsPrimitivesInCommonMainWithoutTargetsDir() {
        val repo = KmPath(root, "libc-nonrec/libc-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=libc-kotlin\nproject.namespace=io.github.kotlinmania.libc\nproject.features=\n",
        )
        writeFile(
            KmPath(repo, "tmp/libc/src/lib.rs"),
            "mod primitives;\npub use primitives::*;\n",
        )
        val primitivesRs = KmPath(repo, "tmp/libc/src/primitives.rs")
        writeFile(
            primitivesRs,
            """
            pub type c_int = i32;
            cfg_if! {
                if #[cfg(target_arch = "aarch64")] {
                    pub type c_char = u8;
                } else {
                    pub type c_char = i8;
                }
            }
            cfg_if! {
                if #[cfg(all(target_pointer_width = "64", not(windows)))] {
                    pub type c_long = i64;
                    pub type c_ulong = u64;
                } else {
                    pub type c_long = i32;
                    pub type c_ulong = u32;
                }
            }
            """.trimIndent() + "\n",
        )
        val reports = mutableListOf<String>()
        runSingleFileCommand(args = arrayOf("--force", primitivesRs.toString(), "-o", repo.toString()), report = { reports += it })
        val primary = KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/libc/Primitives.kt")
        val nested = KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/libc/primitives/Primitives.kt")
        val targetFile = if (SystemFileSystem.exists(primary)) primary else nested
        val primitivesKt = readKmFileText(targetFile)
        assertContains(primitivesKt, "public typealias CChar = io.github.kotlinmania.rustlang.core.ffi.primitives.CChar")
        assertContains(primitivesKt, "public typealias CInt = io.github.kotlinmania.rustlang.core.ffi.primitives.CInt")
        assertContains(primitivesKt, "public typealias CLong = io.github.kotlinmania.rustlang.core.ffi.primitives.CLong")
        assertContains(primitivesKt, "public typealias CUlong = io.github.kotlinmania.rustlang.core.ffi.primitives.CUlong")
        assertFalse(SystemFileSystem.exists(KmPath(repo, "src/targets")), "src/targets should not be created in non-recursive mode")
    }

    @Test
    fun shadowedUnsignedAliasDoesNotRecurseOnCountOnes() {
        val kt =
            renderSingleKotlinFile(
                """
                pub type u_short = core::ffi::c_ushort;
                pub type u_int = core::ffi::c_uint;
                pub type u_long = core::ffi::c_ulong;
                pub type dev_t = u32;

                pub fn make_dev(ma: core::ffi::c_uint) -> dev_t {
                    let ma = ma as dev_t;
                    ma
                }

                pub enum Interrupt {
                    Gpio = 4,
                    Interrupt = 30,
                }

                #[repr(u32)]
                pub enum SubInterrupt {
                    Gpio = Interrupt::Gpio as u32,
                }

                pub struct CpuSet {
                    bits: [u64; 4],
                }

                pub fn count_bits(n: usize, cpuset: &CpuSet) -> core::ffi::c_int {
                    let mut s: u32 = 0;
                    for i in cpuset.bits[..n].iter() {
                        s += i.count_ones();
                    }
                    s as core::ffi::c_int
                }
                """.trimIndent(),
            ).text
        assertContains(kt, "i.countOnes()")
        assertFalse("countOnes().toUInt()" in kt, kt)
        assertContains(kt, "Interrupt.Gpio.value")
        assertFalse("Interrupt.Gpio.value.toUInt()" in kt, kt)
        assertContains(kt, "ma.toUInt()")
        assertFalse("ma.toCUint()" in kt, kt)
        assertFalse("toCUlong().toULong()" in kt, kt)
    }

    @Test
    fun libcCPrimitiveValueClassesPaddingNoCloneMutableCArraysAndCrossCast() {
        val repo = KmPath(root, "libc-cprim-fix/libc-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=libc-kotlin\nproject.namespace=io.github.kotlinmania.libc\nproject.features=\n",
        )
        writeFile(
            KmPath(repo, "tmp/libc/src/lib.rs"),
            "mod primitives;\npub use primitives::*;\npub mod sample;\npub use sample::*;\n",
        )
        val primitivesRs = KmPath(repo, "tmp/libc/src/primitives.rs")
        writeFile(
            primitivesRs,
            """
            pub type c_int = i32;
            pub type c_uint = u32;
            pub type c_ulong = u64;
            pub type c_uchar = u8;
            pub type c_ushort = u16;
            pub type c_void = u8;
            """.trimIndent() + "\n",
        )
        val sampleRs = KmPath(repo, "tmp/libc/src/sample.rs")
        writeFile(
            sampleRs,
            """
            use crate::*;
            pub type pthread_t = c_uint;
            pub type u8_alias = c_uchar;
            pub type u16_alias = c_ushort;

            pub const INIT_MASK: pthread_t = 0xFFFFFFFF;
            pub const VERSION_MAJOR: u8_alias = 3;
            pub const VERSION_FULL: u16_alias = (VERSION_MAJOR as u16_alias) << 8;

            #[repr(C)]
            #[derive(Copy, Clone)]
            pub struct SampleRecord {
                pub flags: c_ulong,
                pub words: [c_ulong; 4],
                __pad: Padding<*mut c_void>,
                __pad_val: Padding<c_ulong>,
            }

            extern "C" {
                pub fn current_tid() -> pthread_t;
            }
            """.trimIndent() + "\n",
        )
        runSingleFileCommand(args = arrayOf("--force", primitivesRs.toString(), sampleRs.toString(), "-o", repo.toString()), report = {})
        val commonText =
            listKotlinFilesUnder(KmPath(repo, "src/common/commonMain").toString())
                .filter { !it.endsWith("/Primitives.kt") }
                .joinToString("\n") { readKmFileText(KmPath(it)) }
        val jvmText =
            listKotlinFilesUnder(KmPath(repo, "src/jvm/jvmMain").toString())
                .joinToString("\n") { readKmFileText(KmPath(it)) }

        assertContains(commonText, "toCUint()")
        assertContains(commonText, ".toUByte().toCUshort()")
        assertContains(commonText, "public var words: MutableList<CUlong>")
        assertContains(commonText, "(PrimitiveLayouts.C_ULONG).readNative")
        assertFalse("PrimitiveLayouts.U64.readNative" in commonText, commonText)
        assertFalse("pad.clone()" in commonText, commonText)
        assertFalse("padVal.clone()" in commonText, commonText)
        assertFalse("flags.clone()" in commonText, commonText)
        assertContains(jvmText, ".toCUint()")
    }

    @Test
    fun libcUnionsArraysTransparentWrappersFloatActualsShadowedTypesSyscallAndMinLiterals() {
        val repo = KmPath(root, "libc-edge-fixes/libc-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=libc-kotlin\nproject.namespace=io.github.kotlinmania.libc\nproject.features=\n",
        )
        writeFile(
            KmPath(repo, "tmp/libc/src/lib.rs"),
            "mod primitives;\npub use primitives::*;\npub mod arch_a;\npub mod arch_b;\npub mod edge;\npub use edge::*;\n",
        )
        val primitivesRs = KmPath(repo, "tmp/libc/src/primitives.rs")
        writeFile(
            primitivesRs,
            """
            pub type c_char = i8;
            pub type c_uchar = u8;
            pub type c_short = i16;
            pub type c_ushort = u16;
            pub type c_int = i32;
            pub type c_uint = u32;
            pub type c_long = i64;
            pub type c_ulong = u64;
            pub type c_float = f32;
            pub type c_double = f64;
            pub type c_void = u8;
            """.trimIndent() + "\n",
        )
        val archARs = KmPath(repo, "tmp/libc/src/arch_a.rs")
        writeFile(
            archARs,
            """
            use crate::*;
            pub type nlink_t = u32;
            #[repr(C)]
            #[derive(Copy, Clone)]
            pub struct ipc_perm {
                pub uid: c_uint,
            }
            """.trimIndent() + "\n",
        )
        val archBRs = KmPath(repo, "tmp/libc/src/arch_b.rs")
        writeFile(
            archBRs,
            """
            use crate::*;
            pub type nlink_t = u64;
            #[repr(C)]
            #[derive(Copy, Clone)]
            pub struct ipc_perm {
                pub uid: c_ulong,
            }
            #[repr(C)]
            #[derive(Copy, Clone)]
            pub struct shmid_ds {
                pub perm: crate::arch_a::ipc_perm,
                pub nlink: crate::arch_a::nlink_t,
            }

            pub unsafe fn call_cross_sys(fd: c_int) -> c_int {
                crate::syscall(crate::edge::SYS_CALL_NO as c_long, fd as c_long) as c_int
            }
            """.trimIndent() + "\n",
        )
        val edgeRs = KmPath(repo, "tmp/libc/src/edge.rs")
        writeFile(
            edgeRs,
            """
            use crate::*;
            pub type u_int = c_uint;
            pub type char_buf = [c_char; 4];

            pub const INT8_MIN: i8 = -128;
            pub const INT16_MIN: i16 = -32768;

            #[repr(C)]
            #[derive(Copy, Clone)]
            pub struct pargs {
                pub ar_ref: u_int,
            }

            #[repr(C)]
            #[derive(Copy, Clone)]
            pub struct padded_struct {
                pub bytes: [c_char; 4],
                __pad: Padding<[c_char; 4]>,
            }

            pub const PADDED_INIT: padded_struct = padded_struct {
                bytes: [0; 4],
                __pad: Padding::uninit(),
            };

            pub const PADDED_LIST_INIT: padded_struct = padded_struct {
                bytes: [0, 1, 2, 3],
                __pad: Padding::uninit(),
            };

            #[repr(C)]
            #[derive(Copy, Clone)]
            pub struct matrix_chars {
                pub grid: [[c_char; 2]; 2],
                pub alias_buf: char_buf,
            }

            #[repr(C)]
            #[derive(Copy, Clone)]
            pub union sample_union {
                pub raw_chars: [c_char; 4],
                pub alias_chars: char_buf,
            }

            #[repr(C, align(4))]
            #[derive(Copy, Clone)]
            pub struct in6_addr {
                pub s6_addr: [c_uchar; 16],
            }

            extern "C" {
                pub fn c_atof(s: *const c_char) -> c_double;
                pub fn c_strtof(s: *const c_char) -> c_float;
                pub fn syscall(num: c_long, ...) -> c_long;
            }

            pub const SYS_CALL_NO: c_int = 102;

            pub unsafe fn call_sys(fd: c_int) -> c_int {
                let mut args = [fd as c_long];
                syscall(SYS_CALL_NO as c_long, args[..].as_mut_ptr()) as c_int
            }

            pub fn branch_errno(err: c_int, ok: bool) -> c_int {
                let ret = if !ok { err } else { 0 };
                ret
            }
            """.trimIndent() + "\n",
        )
        runSingleFileCommand(
            args = arrayOf("--force", primitivesRs.toString(), archARs.toString(), archBRs.toString(), edgeRs.toString(), "-o", repo.toString()),
            report = {},
        )
        val archBKt = readKmFileText(KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/libc/archb/ArchB.kt"))
        val edgeKt = readKmFileText(KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/libc/edge/Edge.kt"))
        val jvmActuals =
            listKotlinFilesUnder(KmPath(repo, "src/jvm/jvmMain").toString())
                .joinToString("\n") { readKmFileText(KmPath(it)) }

        // Qualified external struct & typealias use archA, not current archB
        assertContains(archBKt, "io.github.kotlinmania.libc.archa.IpcPerm.typeLayout()")
        assertContains(archBKt, "(PrimitiveLayouts.U32).readNative")
        assertContains(archBKt, "syscall(SYS_CALL_NO.toCLong()")
        assertFalse("syscall(SYS_CALL_NO.toLong()" in archBKt, archBKt)
        assertContains(archBKt, "(PrimitiveLayouts.U32).readNative")

        // Negative byte/short min literals keep parens
        assertContains(edgeKt, "(-128).toByte()")
        assertContains(edgeKt, "(-32768).toShort()")

        // Shadowed UInt (= CUint) uses PrimitiveLayouts.C_UINT
        assertContains(edgeKt, "(PrimitiveLayouts.C_UINT).readNative")

        // Padding::uninit, [0; 4], [0, 1, 2, 3] for MutableList<CChar>
        assertContains(edgeKt, "pad = mutableListOf()")
        assertContains(edgeKt, "MutableList(4)")
        assertContains(edgeKt, "mutableListOf(0.toCChar()")

        // 2D list, alias list, union list readNative
        assertContains(edgeKt, ".map { it.toMutableList() }")
        assertContains(edgeKt, "toMutableList()")

        // Transparent array wrapper wraps fixedListTypeLayout in TransparentTypeLayout
        assertContains(edgeKt, "TransparentTypeLayout<MutableList<CUchar>, List<CUchar>>(fixedListTypeLayout(")

        // syscall arg0 as CLong and MutableList<CLong> readback uses PrimitiveLayouts.C_LONG
        assertContains(edgeKt, "PrimitiveLayouts.C_LONG.readNative")

        // if/else branch joint CInt numeric kind
        assertContains(edgeKt, "0.toCInt()")

        // FFI actuals wrap CDouble / CFloat
        assertContains(jvmActuals, ".toCDouble()")
        assertContains(jvmActuals, ".toCFloat()")
    }

    @Test
    fun derivedCloneStructWithNestedCloneStructOmitsCoreCloneImport() {
        val kt =
            renderSingleKotlinFile(
                """
                #[derive(Clone)]
                pub struct Inner {
                    pub x: u32,
                }

                #[derive(Clone)]
                pub struct Outer {
                    pub inner: Inner,
                }
                """.trimIndent(),
            ).text
        assertContains(kt, "public open fun clone(): Outer = Outer(inner.clone())")
        assertFalse("import io.github.kotlinmania.rustlang.core.clone.clone" in kt, kt)
    }

    @Test
    fun numericConversionExtensionImportsOmittedWhenAllCallsAreMemberMethods() {
        val onlyMemberKt =
            renderSingleKotlinFile(
                """
                use core::ffi::c_int;

                pub fn c_as_usize(v: c_int) -> usize {
                    v as usize
                }
                """.trimIndent(),
            ).text
        assertContains(onlyMemberKt, "return v.toUsize()")
        assertFalse("import io.github.kotlinmania.rustlang.core.toUsize" in onlyMemberKt, onlyMemberKt)

        val mixedKt =
            renderSingleKotlinFile(
                """
                use core::ffi::c_int;

                pub fn both_as_usize(a: c_int, b: i32) -> usize {
                    (a as usize) + (b as usize)
                }
                """.trimIndent(),
            ).text
        assertContains(mixedKt, "b.toUsize()")
        assertContains(mixedKt, "import io.github.kotlinmania.rustlang.core.toUsize")
    }

    @Test
    fun sizeOfCastToIsizeOmitsTopLevelToIsizeImport() {
        val kt =
            renderSingleKotlinFile(
                """
                #[repr(C)]
                pub struct Foo {
                    pub a: u32,
                }

                pub fn foo_size_signed() -> isize {
                    core::mem::size_of::<Foo>() as isize
                }
                """.trimIndent(),
            ).text
        assertContains(kt, ".toIsize()")
        assertFalse("import io.github.kotlinmania.rustlang.core.toIsize" in kt, kt)
    }

    @Test
    fun derivedCloneSkipsScalarAliasesAndSameFileUnionsOnCrossModuleCollision() {
        val file =
            translateCrate(
                "clonecollision",
                "lib.rs" to "pub mod os_a;\npub mod os_b;\npub use os_a::*;",
                "os_a.rs" to
                    """
                    #[derive(Clone)]
                    pub struct sigset_t {
                        pub bits: u64,
                    }

                    #[derive(Clone)]
                    pub struct sigval {
                        pub x: i32,
                    }
                    """.trimIndent(),
                "os_b.rs" to
                    """
                    pub type sigset_t = u32;

                    pub union sigval {
                        pub a: i32,
                        pub b: u64,
                    }

                    #[derive(Clone)]
                    pub struct Holder {
                        pub mask: sigset_t,
                        pub val_: sigval,
                    }
                    """.trimIndent(),
            )
        val osB = file("common/commonMain:osb/OsB.kt")
        assertContains(osB, "public open fun clone(): Holder = Holder(mask, value)")
        assertFalse("mask.clone()" in osB, osB)
        assertFalse("value.clone()" in osB, osB)
        assertFalse("import io.github.kotlinmania.rustlang.core.clone.clone" in osB, osB)
    }

    @Test
    fun coercedCNumberReturnAndArgumentOmitMemberConversionImports() {
        val kt =
            renderSingleKotlinFile(
                """
                use core::ffi::{c_int, c_long, c_uint, c_ulong};

                extern "C" {
                    fn raw_call() -> c_long;
                    fn take_ulong(v: c_ulong);
                }

                pub unsafe fn wrap_return() -> c_int {
                    raw_call()
                }

                pub fn forward_speed(speed: c_uint) {
                    unsafe { take_ulong(speed) };
                }
                """.trimIndent(),
            ).text
        assertContains(kt, ".toCInt()")
        assertContains(kt, ".toCUlong()")
        assertFalse("import io.github.kotlinmania.rustlang.core.ffi.primitives.toCInt" in kt, kt)
        assertFalse("import io.github.kotlinmania.rustlang.core.ffi.primitives.toCUlong" in kt, kt)
    }

    @Test
    fun sizeHintEqualityCoercesZeroTupleToUsize() {
        val kt =
            renderSingleKotlinFile(
                """
                pub fn check_empty<T>(it: impl ExactSizeIterator<Item = T>) {
                    assert_eq!(it.size_hint(), (0, Some(0)));
                }
                """.trimIndent(),
            ).text
        assertContains(kt, "it.sizeHint() == Pair(0u.toUsize(), 0u.toUsize())")
    }

    @Test
    fun moduleQualifiedExternalCrateReturnCoercesCIntComparison() {
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(
                    """
                    pub unsafe fn detect(name: *const core::ffi::c_char) -> bool {
                        let rc = libc::sysctlbyname(name);
                        if rc != 0 {
                            return false;
                        }
                        true
                    }
                    """.trimIndent(),
                ),
                FileHeaderContext(
                    portLintSourcePath = "cpu/darwin.rs",
                    packageName = "io.github.kotlinmania.demo",
                    projectNamespace = "io.github.kotlinmania.demo",
                    crateNamespaces = mapOf("libc" to "io.github.kotlinmania.libc"),
                    externalCrateFnReturnTypes =
                        mapOf(
                            "sysctlbyname" to "CInt",
                            "io.github.kotlinmania.libc.unix.bsd.apple.sysctlbyname" to "CInt",
                        ),
                ),
            )
        assertContains(kt, "rc != 0.toCInt()")
    }

    @Test
    fun prunesUnusedUseAndExtensionImportsForGenericFunAndReceiverTypes() {
        val kt =
            renderSingleKotlinFile(
                """
                use some_mod::{UnusedType, UnusedHelper};

                pub struct Wrapper<T> {
                    pub inner: T,
                }

                impl<T> Wrapper<T> {
                    pub fn from_ref(v: &T) -> &T {
                        v
                    }
                }

                impl Wrapper<[u8; 4]> {
                    pub fn fmt(&self, _f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
                        Ok(())
                    }
                }

                pub fn slice_len_only(xs: &[u8]) -> usize {
                    xs.len()
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.sample",
                    projectNamespace = "io.github.kotlinmania.sample",
                    isBatchCrateOutput = true,
                ),
            ).text
        assertFalse("UnusedType" in kt, kt)
        assertFalse("UnusedHelper" in kt, kt)
        assertFalse("import io.github.kotlinmania.rustlang.core.ptr.fromRef" in kt, kt)
        assertFalse("import io.github.kotlinmania.rustlang.core.fmt.fmt" in kt, kt)
        assertFalse("import io.github.kotlinmania.rustlang.core.str.len" in kt, kt)
        assertFalse("import io.github.kotlinmania.rustlang.core.ptr.constptr.len" in kt, kt)
        assertContains(kt, "xs.size.toUsize()")
    }

    @Test
    fun detektCleanupForLoopDestructureStackFrameAndShadowing() {
        val file =
            translateCrate(
                "detektfixes",
                "lib.rs" to "pub mod demo;",
                "demo.rs" to
                    """
                    extern "C" {
                        fn fill_buf(p: *mut u8) -> i32;
                    }

                    pub fn stack_frame_tail(cond: bool) -> i32 {
                        let mut buf = [0u8; 4];
                        let p = buf.as_mut_ptr();
                        unsafe { fill_buf(p) };
                        if cond {
                            return 1;
                        } else {
                            return 2;
                        }
                    }

                    pub fn check_loops_and_tuples(items: &[(usize, u32)], slice: &[u8]) -> usize {
                        /* comment before unused assert */
                        let _checked: () = assert!(slice.len() >= 2);
                        let (head, _unused) = slice.split_at(1);
                        let mut acc = 0usize;
                        for _ in 0..3 {
                            acc += 1;
                        }
                        for (idx, val_) in items.iter().enumerate() {
                            acc += val_.0;
                            let _ = idx;
                        }
                        let closure = |v: &mut u32| {
                            let mut unchanged = *v;
                            unchanged
                        };
                        acc + head.len() + (closure(&mut 1) as usize)
                    }
                    """.trimIndent(),
            )
        val demo = file("common/commonMain:demo/Demo.kt")
        assertContains(demo, "return withStackFrame { stackFrame ->")
        assertFalse(Regex("""\breturn if \(cond\)""").containsMatchIn(demo), demo)
        assertContains(demo, "val (head, _) =")
        assertContains(demo, "for (ignored in 0 until 3)")
        assertContains(demo, "check(slice.size.toUsize() >= 2u)")
        assertFalse("_checked" in demo, demo)
        assertContains(demo, "val unchanged")
    }

    @Test
    fun elidesIdentityMapOnArrayAndIter() {
        val kt =
            renderSingleKotlinFile(
                """
                pub fn sum_limbs() -> [u64; 2] {
                    let limbs: [u64; 2] = [1, 2];
                    limbs.map(u64::from)
                }
                """.trimIndent(),
            ).text
        assertFalse(".map(" in kt, kt)
    }

    @Test
    fun arrayAndSlicePointersUseScopedStackFramesWithoutLeakingOrShadowing() {
        val file =
            translateCrate(
                "stackframeptr",
                "lib.rs" to
                    """
                    pub mod helper;
                    """.trimIndent(),
                "helper.rs" to
                    """
                    extern "C" {
                        fn c_xor(dst: *mut u64, a: *const u64, b: *const u64, len: usize);
                    }

                    pub fn call_args_and_locals(dst: &mut [u64], a: &[u64], b: &[u64], nested_arg: &[u64]) {
                        unsafe {
                            c_xor(dst.as_mut_ptr(), a.as_ptr(), b.as_ptr(), dst.len());
                            c_xor(dst.as_mut_ptr(), b.as_ptr(), {
                                let inner = nested_arg.as_ptr();
                                c_xor(dst.as_mut_ptr(), inner, b.as_ptr(), dst.len());
                                inner
                            }, dst.len());
                        }
                        let run_closure = |x: &[u64]| {
                            let local_ptr = x.as_ptr();
                            unsafe { c_xor(dst.as_mut_ptr(), local_ptr, a.as_ptr(), dst.len()); }
                        };
                        run_closure(a);
                    }

                    pub fn returning_ptr_keeps_heap_alloc(s: &[u8]) -> *const u8 {
                        s.as_ptr()
                    }

                    pub fn from_raw_parts_does_not_stack_wrap(s: &[u8]) -> &[u8] {
                        unsafe { core::slice::from_raw_parts(s.as_ptr(), s.len()) }
                    }
                    """.trimIndent(),
            )
        val helper = file("common/commonMain:helper/Helper.kt")
        assertContains(helper, "withStackFrame { callFrame -> val subSlice0 = callFrame.allocMutPtr(dst); val subSlice1 = callFrame.allocPtr(a); val subSlice2 = callFrame.allocPtr(b)")
        assertContains(helper, "callFrame1 -> val subSliceNested10 = callFrame1.allocMutPtr(dst)")
        assertContains(helper, "withStackFrame { stackFrame2 ->")
        assertContains(helper, "val inner = stackFrame2.allocPtr(nestedArg)")
        assertContains(helper, "val localPtr = stackFrame1.allocPtr(x)")
        assertContains(helper, "fun returningPtrKeepsHeapAlloc(s: List<UByte>): ConstPtr = s.asPtr()")
        assertContains(helper, "linearSliceView(s.asPtr()")
    }

    @Test
    fun prunesHoistedUnusedImportsGenericTAndStdlibMemberExtImports() {
        val file =
            translateCrate(
                "importprune",
                "lib.rs" to "pub mod defs;\npub mod ops;\npub mod user;",
                "defs.rs" to
                    """
                    pub const UNUSED_CONST: usize = 16;
                    pub struct Tag;
                    """,
                "ops.rs" to
                    """
                    pub struct T;
                    """,
                "user.rs" to
                    """
                    use core::mem::MaybeUninit;
                    use alloc::vec::Vec;
                    use alloc::string::String;

                    extern "C" {
                        fn c_use(p: *mut u8);
                    }

                    pub fn local_hoist_and_members(mut s: String, mut v: Vec<u8>, b: u8) -> usize {
                        {
                            use crate::defs::UNUSED_CONST;
                            let mut uninit = MaybeUninit::<u8>::uninit();
                            unsafe { c_use(uninit.as_mut_ptr()) };
                        }
                        let take_mut: &mut [u8] = &mut v;
                        let _copy = s.clone();
                        let _ = take_mut.len();
                        usize::from(b)
                    }

                    pub fn generic_t_does_not_import_ops_t<T>() -> usize {
                        0
                    }

                    pub fn qualified_synthesized_tag_stays_pruned() -> crate::defs::Tag {
                        crate::defs::Tag
                    }
                    """.trimIndent(),
            )
        val user = file("common/commonMain:user/User.kt")
        assertFalse("UNUSED_CONST" in user, user)
        assertFalse("import io.github.kotlinmania.rustlang.core.slice.asMutPtr" in user, user)
        assertFalse("import io.github.kotlinmania.rustlang.core.clone.clone" in user, user)
        assertFalse("import io.github.kotlinmania.rustlang.core.slice.len" in user, user)
        assertFalse("import io.github.kotlinmania.rustlang.core.str.len" in user, user)
        assertFalse("import io.github.kotlinmania.rustlang.core.convert.num.from" in user, user)
        assertFalse("ops.T" in user, user)
        assertContains(user, "b.toUsize()")
    }

    @Test
    fun externalSymbolWalkerRecordsUsizeAndIsizeReturnTypes() {
        val fnReturnTypes = linkedMapOf<String, String>()
        ExternalKotlinSymbolWalker(
            sourceText =
                """
                package io.github.kotlinmania.untrusted.input

                import io.github.kotlinmania.rustlang.core.Isize
                import io.github.kotlinmania.rustlang.core.Usize

                public open class Input {
                    public open fun len(): Usize = 0u.toUsize()
                    public open fun offset(): Isize = 0.toIsize()
                }
                """.trimIndent(),
            expectedCrateNs = "io.github.kotlinmania.untrusted",
            pkgMapBySym = linkedMapOf(),
            twoFieldResultFns = linkedSetOf(),
            nullableReturnFns = linkedSetOf(),
            fnConstParams = linkedMapOf(),
            tupleStructArity = linkedMapOf(),
            unitStructs = linkedSetOf(),
            enumVariantTypeArity = linkedMapOf(),
            unitEnumVariants = linkedSetOf(),
            companionExtensionPackages = linkedMapOf(),
            fnReturnTypes = fnReturnTypes,
            fnParamSimpleTypes = linkedMapOf(),
            traitConstTypes = linkedMapOf(),
        ).scan()
        assertContains(fnReturnTypes["Input.len"].orEmpty(), "Usize")
        assertContains(fnReturnTypes["Input.offset"].orEmpty(), "Isize")
    }

    @Test
    fun preservesMultilineTupleStructDestructuringAndEliminatesResidualUnusedImports() {
        val files =
            translateCrate(
                "residualimports",
                "lib.rs" to "pub mod der;\npub mod elem;\npub mod iter;\npub mod wrap;",
                "der.rs" to
                    """
                    #[repr(u8)]
                    pub enum Tag {
                        BitString = 0x03,
                    }

                    impl Tag {
                        pub const fn into(self) -> u8 {
                            self as u8
                        }
                    }

                    impl From<Tag> for usize {
                        fn from(tag: Tag) -> Self {
                            Self::from(Tag::into(tag))
                        }
                    }

                    pub fn expect_tag(tag: Tag, actual_tag: u8) -> bool {
                        usize::from(tag) == usize::from(actual_tag)
                    }
                    """.trimIndent(),
                "elem.rs" to
                    """
                    #[derive(Clone, Copy)]
                    pub struct Elem {
                        pub limbs: [u64; 2],
                    }

                    #[cfg(test)]
                    mod tests {
                        use super::Elem;

                        fn consume_elem() -> Elem {
                            Elem { limbs: [1, 2] }
                        }

                        #[test]
                        fn elem_copy_uses_clone_without_ext_import() {
                            let a = consume_elem();
                            let mut actual = a;
                            actual.limbs[0] = 3;
                            assert!(actual.limbs[0] != a.limbs[0]);
                        }
                    }
                    """.trimIndent(),
                "iter.rs" to
                    """
                    pub struct ArrayFlatMap<I> {
                        pub inner: I,
                    }

                    impl<I: ExactSizeIterator> Iterator for ArrayFlatMap<I> {
                        type Item = u8;
                        fn next(&mut self) -> Option<Self::Item> {
                            None
                        }
                    }

                    impl<I: ExactSizeIterator> ExactSizeIterator for ArrayFlatMap<I> {}

                    impl<I> ArrayFlatMap<I> {
                        pub fn new(inner: I) -> Option<Self> {
                            Some(Self { inner })
                        }
                    }

                    #[cfg(test)]
                    mod tests {
                        use super::ArrayFlatMap;

                        #[test]
                        fn if_let_some_exact_size_iter_len_does_not_import_slice_len() {
                            let src = [1u8, 2u8];
                            if let Some(mapped) = ArrayFlatMap::new(src.iter()) {
                                let _n = mapped.len();
                            }
                        }
                    }
                    """.trimIndent(),
                "wrap.rs" to
                    """
                    pub struct My<T>(pub T);

                    pub fn compute(a: u64, b: u64, c: u64) -> My<u64> {
                        My(a + b + c)
                    }

                    pub fn use_multiline_destructure(very_long_first_arg: u64, very_long_second_arg: u64, very_long_third_arg: u64) -> u64 {
                        let My(out) = compute(very_long_first_arg, very_long_second_arg, very_long_third_arg);
                        out
                    }
                    """.trimIndent(),
            )
        val der = files("common/commonMain:der/Der.kt")
        assertFalse("import io.github.kotlinmania.rustlang.core.convert.num.from" in der, der)
        val elemTest = files("common/commonTest:elem/ElemInlineTests.kt")
        assertFalse("import io.github.kotlinmania.rustlang.core.clone.clone" in elemTest, elemTest)
        val iterTest = files("common/commonTest:iter/IterInlineTests.kt")
        assertFalse("import io.github.kotlinmania.rustlang.core.slice.len" in iterTest, iterTest)
        assertFalse("import io.github.kotlinmania.rustlang.core.str.len" in iterTest, iterTest)
        val wrap = files("common/commonMain:wrap/Wrap.kt")
        assertContains(wrap, "val tupleStructVal = compute(")
        assertContains(wrap, "val out = tupleStructVal.value")
    }

    @Test
    fun eliminatesExternalFromImportAndGlobTypeParamShadowAndRuntimePointerWidthCfg() {
        val renderedDer =
            renderSingleKotlinFile(
                source =
                    """
                    pub enum Tag { BitString = 3 }
                    impl Tag {
                        pub const fn into(self) -> u8 { self as u8 }
                    }
                    impl From<Tag> for usize {
                        fn from(tag: Tag) -> Self { Self::from(Tag::into(tag)) }
                    }
                    pub fn check_tag(tag: Tag) -> usize {
                        usize::from(tag)
                    }
                    """.trimIndent(),
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.demo.der",
                        projectNamespace = "io.github.kotlinmania.demo",
                        portLintSourcePath = "der.rs",
                        isBatchCrateOutput = true,
                        externalCompanionExtensionPackages =
                            mapOf(
                                "Usize.from" to listOf("io.github.kotlinmania.rustlang.core.convert.num"),
                            ),
                    ),
            ).text
        assertFalse("import io.github.kotlinmania.rustlang.core.convert.num.from" in renderedDer, renderedDer)

        val repo = KmPath(root, "wasm-wasi-and-ops-t/demo-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=io.github.kotlinmania.demo\nproject.features=\n",
        )
        writeFile(
            KmPath(repo, "Cargo.toml"),
            """
            [package]
            name = "demo"
            version = "0.1.0"
            edition = "2021"
            """.trimIndent() + "\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/Cargo.toml"),
            """
            [package]
            name = "demo"
            version = "0.1.0"
            edition = "2021"
            """.trimIndent() + "\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/src/lib.rs"),
            "pub mod ops;\npub mod array_map;\npub mod const_cfg;\npub mod cpu;\npub mod montgomery;\npub mod suite_ops;\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/src/cpu.rs"),
            """
            pub(crate) trait GetFeature<T> {
                fn get_feature(&self) -> Option<T>;
            }
            pub struct Sse;
            pub struct Neon;
            pub struct Features;
            impl GetFeature<Sse> for Features {
                fn get_feature(&self) -> Option<Sse> { None }
            }
            impl GetFeature<Neon> for Features {
                fn get_feature(&self) -> Option<Neon> { None }
            }
            """.trimIndent() + "\n",
        )
        writeFile(KmPath(repo, "tmp/demo/src/ops.rs"), "pub struct T;\n")
        writeFile(KmPath(repo, "tmp/demo/src/montgomery.rs"), "pub enum R {}\n")
        writeFile(
            KmPath(repo, "tmp/demo/src/suite_ops.rs"),
            """
            use crate::montgomery::*;
            pub mod elem;
            pub mod p256;
            pub mod p384;
            pub enum Q {}
            type PublicElem<E> = elem::PublicElem<Q, E>;
            """.trimIndent() + "\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/src/suite_ops/elem.rs"),
            """
            pub struct PublicElem<M, E>(pub core::marker::PhantomData<(M, E)>);
            impl<M, E> PublicElem<M, E> {
                pub fn from_hex(_hex: &str) -> Self { Self(core::marker::PhantomData) }
            }
            """.trimIndent() + "\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/src/suite_ops/p256.rs"),
            """
            use super::{elem::*, *,};
            #[cfg(test)]
            pub(super) static GENERATOR: (PublicElem<R>, PublicElem<R>) = (
                PublicElem::from_hex("11"),
                PublicElem::from_hex("22"),
            );
            pub fn id(x: PublicElem<R>) -> PublicElem<R> { x }
            """.trimIndent() + "\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/src/suite_ops/p384.rs"),
            """
            use super::{elem::*, *,};
            pub(super) static GENERATOR: (PublicElem<R>, PublicElem<R>) = (
                PublicElem::from_hex("33"),
                PublicElem::from_hex("44"),
            );
            """.trimIndent() + "\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/src/array_map.rs"),
            """
            pub struct ArrayFlatMap<I>(pub I);
            impl<I> ArrayFlatMap<I> {
                pub fn new<B, F: FnMut(usize) -> [u8; N], const N: usize>(_inner: I, _f: F) -> usize {
                    N
                }
            }
            pub fn test_map() -> usize {
                ArrayFlatMap::new((), usize::to_be_bytes)
            }
            """.trimIndent() + "\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/src/const_cfg.rs"),
            """
            pub const B: u32 = if cfg!(target_pointer_width = "64") { 6 } else { 5 };
            pub fn check_width(x: u32) -> bool {
                #[cfg(target_pointer_width = "64")]
                assert!(x == 6);
                #[cfg(target_pointer_width = "32")]
                let _ = x;
                if cfg!(target_pointer_width = "64") { x == 6 } else { x == 5 }
            }
            """.trimIndent() + "\n",
        )
        writeFile(
            KmPath(repo, "tmp/demo/tests/t_tests.rs"),
            """
            mod inner {
                mod nested {
                    use super::super::*;
                    fn helper<T>() {}
                    #[test]
                    fn calls_helper() {
                        helper::<u8>();
                    }
                }
            }
            """.trimIndent() + "\n",
        )
        runSingleFileCommand(
            args =
                arrayOf(
                    "-r",
                    "--force",
                    "-o",
                    repo.toString(),
                    KmPath(repo, "tmp/demo/src").toString(),
                    KmPath(repo, "tmp/demo/tests").toString(),
                ),
            report = {},
        )
        val tTests = readKmFileText(KmPath(repo, "src/common/commonTest/kotlin/io/github/kotlinmania/demo/tests/ttests/TTestsTests.kt"))
        assertFalse("import io.github.kotlinmania.demo.ops.T" in tTests, tTests)
        val arrayMap = readKmFileText(KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/demo/arraymap/ArrayMap.kt"))
        assertContains(arrayMap, "sizeOf<Usize>(typeLayoutT = PrimitiveLayouts.USIZE)")
        val p256 = readKmFileText(KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/demo/suiteops/p256/P256.kt"))
        assertContains(p256, "import io.github.kotlinmania.demo.montgomery.R")
        val p256InlineTests =
            readKmFileText(KmPath(repo, "src/common/commonTest/kotlin/io/github/kotlinmania/demo/suiteops/p256/P256InlineTests.kt"))
        assertContains(p256InlineTests, "import io.github.kotlinmania.demo.montgomery.R")
        val constCfg = readKmFileText(KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/demo/constcfg/ConstCfg.kt"))
        assertContains(constCfg, "public val B: UInt =\n    if (true) {")
        assertContains(constCfg, "if (Usize.BITS == 64u) {\n        check(x == 6u)\n    }")
        assertContains(constCfg, "return if (Usize.BITS == 64u) {")
    }

    @Test
    fun genericReceiverOverloadsAvoidJvmNameInNonCommonTargetsAndKeepJvmNameInCommon() {
        val gcmRs =
            """
            pub struct Context<K>(pub K);
            pub struct KeyA;
            pub struct KeyB;

            impl Context<KeyA> {
                pub fn inner(&mut self) -> u32 {
                    1
                }
            }

            impl Context<KeyB> {
                pub fn inner(&mut self) -> u32 {
                    2
                }
            }
            """.trimIndent()
        val x8664Kt =
            renderSingleKotlinFile(
                source = gcmRs,
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.demo.gcm",
                        projectNamespace = "io.github.kotlinmania.demo",
                        kotlinOutputPath = "/repo/src/targets/x86_64/x86_64Main/kotlin/io/github/kotlinmania/demo/gcm/GcmX8664.kt",
                        portLintSourcePath = "gcm.rs",
                        isBatchCrateOutput = true,
                    ),
            ).text
        assertFalse("JvmName" in x8664Kt, x8664Kt)
        assertContains(x8664Kt, "public fun Context<KeyB>.inner(overload2: Unit = Unit): UInt = 2u")

        val commonKt =
            renderSingleKotlinFile(
                source = gcmRs,
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.demo.gcm",
                        projectNamespace = "io.github.kotlinmania.demo",
                        kotlinOutputPath = "/repo/src/common/commonMain/kotlin/io/github/kotlinmania/demo/gcm/Gcm.kt",
                        portLintSourcePath = "gcm.rs",
                        isBatchCrateOutput = true,
                    ),
            ).text
        assertContains(commonKt, "@kotlin.jvm.JvmName(\"ContextInnerOverload2\")")
        assertContains(commonKt, "public fun Context<KeyB>.inner(): UInt = 2u")
    }

    @Test
    fun letTupleAndLetChainWithoutElseOmitEmptyElseBlock() {
        val kt =
            renderSingleKotlinFile(
                source =
                    """
                    pub fn demo(cond: bool, x: Option<u32>, y: Option<u32>) -> u32 {
                        if let (Some(a), Some(b)) = (x, y) {
                            return a + b;
                        }
                        if cond && let Some(a) = x {
                            return a;
                        }
                        0
                    }
                    """.trimIndent(),
            ).text
        assertFalse("else {}" in kt, kt)
        assertFalse("else {" in kt, kt)
        assertContains(kt, "Unit\n    }")
    }

    @Test
    fun detektCleanupNamedArgValIgnoredForLoopsAndExtensionImportPruning() {
        val ktNamedAndLoops =
            renderSingleKotlinFile(
                source =
                    """
                    pub struct BoxedLimbs(pub u32);
                    impl BoxedLimbs {
                        pub fn zero() -> Self { Self(0) }
                        pub fn deref_mut(&mut self) -> &mut u32 { &mut self.0 }
                    }
                    pub struct Elem {
                        pub limbs: BoxedLimbs,
                    }
                    pub fn demo_val_and_loops(a: u32, b: u32) -> Elem {
                        let mut limbs = BoxedLimbs::zero();
                        *limbs.deref_mut() = 1;
                        for _ in 0..a {
                            for _ in 0..b {
                            }
                        }
                        for _ in 0..b {
                        }
                        Elem { limbs }
                    }
                    """.trimIndent(),
                headerContext = FileHeaderContext(isBatchCrateOutput = true, portLintSourcePath = "demo.rs"),
            ).text
        assertContains(ktNamedAndLoops, "val limbs = BoxedLimbs.zero()")
        assertContains(ktNamedAndLoops, "for (ignored in 0u until a)")
        assertContains(ktNamedAndLoops, "for (ignored1 in 0u until b)")
        assertContains(ktNamedAndLoops, "for (ignored in 0u until b)")

        val files =
            translateCrate(
                "detektimports",
                "lib.rs" to "pub mod cpu;\npub mod iter_wrap;\npub mod bigint;\npub mod caller;",
                "cpu.rs" to
                    """
                    pub(crate) trait GetFeature<T> {
                        fn get_feature(&self) -> Option<T>;
                    }
                    pub struct Features;
                    pub struct Values;
                    pub struct Aes;
                    pub struct Neon;
                    impl Features {
                        pub fn values(&self) -> Values { Values }
                    }
                    impl GetFeature<Aes> for Features {
                        fn get_feature(&self) -> Option<Aes> { None }
                    }
                    impl GetFeature<Neon> for Values {
                        fn get_feature(&self) -> Option<Neon> { None }
                    }
                    """.trimIndent(),
                "iter_wrap.rs" to
                    """
                    use core::iter::{ExactSizeIterator, Peekable};
                    pub struct LeadingZerosStripped<I> {
                        pub inner: Peekable<I>,
                    }
                    impl<I: Iterator + Clone> Clone for LeadingZerosStripped<I> {
                        fn clone(&self) -> Self {
                            LeadingZerosStripped { inner: self.inner.clone() }
                        }
                    }
                    impl<I: ExactSizeIterator> LeadingZerosStripped<I> {
                        pub fn new(inner: I) -> Self {
                            let inner = inner.peekable();
                            Self { inner }
                        }
                    }
                    """.trimIndent(),
                "bigint.rs" to
                    """
                    use core::ops::Deref;
                    pub struct Limbs(pub [u64; 2]);
                    impl Deref for Limbs {
                        type Target = [u64];
                        fn deref(&self) -> &[u64] { &self.0 }
                    }
                    pub struct Elem {
                        pub limbs: Limbs,
                    }
                    pub struct AsChunks<'a>(&'a [u64]);
                    impl AsChunks<'_> {
                        pub fn len(&self) -> usize { self.0.len() }
                    }
                    pub fn as_chunks(s: &[u64]) -> (AsChunks<'_>, &[u64]) {
                        (AsChunks(s), &[])
                    }
                    pub fn check_lengths(a: &Elem, slice: &[u64]) -> usize {
                        let chunked = match as_chunks(slice) {
                            (m, []) => m,
                            _ => return 0,
                        };
                        a.limbs.len() + chunked.len()
                    }
                    """.trimIndent(),
                "caller.rs" to
                    """
                    use crate::cpu::{Features, Neon, Values};
                    pub fn use_values(cpu: Features) -> Option<Neon> {
                        let v: Values = cpu.values();
                        v.get_feature()
                    }
                    """.trimIndent(),
            )
        val iterWrapKt = files("common/commonMain:iterwrap/IterWrap.kt")
        assertFalse("import io.github.kotlinmania.rustlang.core.clone.clone" in iterWrapKt, iterWrapKt)
        assertFalse("import io.github.kotlinmania.rustlang.core.iter.adapters.peekable.peekable" in iterWrapKt, iterWrapKt)

        val bigintKt = files("common/commonMain:bigint/Bigint.kt")
        assertContains(bigintKt, "return a.limbs.deref().size.toUsize() + chunked.len()")
        assertFalse("import io.github.kotlinmania.rustlang.core.str.len" in bigintKt, bigintKt)
        assertFalse("import io.github.kotlinmania.rustlang.core.ptr.constptr.len" in bigintKt, bigintKt)
        assertFalse("import io.github.kotlinmania.rustlang.core.ptr.mutptr.len" in bigintKt, bigintKt)

        val callerKt = files("common/commonMain:caller/Caller.kt")
        assertContains(callerKt, "v.getFeatureNeon()")
        assertFalse("getFeatureAes" in callerKt, callerKt)
    }

    @Test
    fun autoDerefSliceLenWithExternalListLenClassifiesCoreSliceAndDropsUnusedLenImports() {
        val kt =
            renderSingleKotlinFile(
                source =
                    """
                    use core::marker::PhantomData;
                    pub struct Elem<M> {
                        pub limbs: BoxedLimbs<M>,
                        pub _m: PhantomData<M>,
                    }
                    pub fn check_elem<M>(a: &Elem<M>, _name: &str, _p: *const u8) -> usize {
                        a.limbs.len()
                    }
                    """.trimIndent(),
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.demo.bigint",
                        projectNamespace = "io.github.kotlinmania.demo",
                        isBatchCrateOutput = true,
                        portLintSourcePath = "bigint.rs",
                        crateSymbolSubpackages =
                            mapOf(
                                "BoxedLimbs" to listOf("boxedlimbs"),
                            ),
                        crateDerefTargetSpecs =
                            mapOf(
                                "BoxedLimbs" to CrateDerefTargetSpec(ownerTypeParams = listOf("M"), targetRenderedType = "List<ULong>"),
                            ),
                        externalCrateFnReturnTypes =
                            mapOf(
                                "List.len" to "Usize",
                            ),
                    ),
            ).text
        assertContains(kt, "= a.limbs.deref().len()")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.slice.len")
        assertFalse("import io.github.kotlinmania.rustlang.core.str.len" in kt, kt)
        assertFalse("import io.github.kotlinmania.rustlang.core.ptr.constptr.len" in kt, kt)
        assertFalse("import io.github.kotlinmania.rustlang.core.ptr.mutptr.len" in kt, kt)
    }

    @Test
    fun crossFileDerefTargetResolvesInsteadOfTargetAssocPlaceholderOnLenCalls() {
        val files =
            translateCrate(
                "deref-target-len",
                "lib.rs" to "pub mod boxed_limbs;\npub mod caller;",
                "boxed_limbs.rs" to
                    """
                    use core::marker::PhantomData;
                    use core::ops::{Deref, DerefMut};
                    pub struct BoxedLimbs<M> {
                        limbs: [u64; 2],
                        m: PhantomData<M>,
                    }
                    impl<M> Deref for BoxedLimbs<M> {
                        type Target = [u64];
                        fn deref(&self) -> &Self::Target {
                            &self.limbs
                        }
                    }
                    impl<M> DerefMut for BoxedLimbs<M> {
                        fn deref_mut(&mut self) -> &mut Self::Target {
                            &mut self.limbs
                        }
                    }
                    """.trimIndent(),
                "caller.rs" to
                    """
                    use crate::boxed_limbs::BoxedLimbs;
                    use core::ops::Deref;
                    pub struct Elem<M> {
                        pub limbs: BoxedLimbs<M>,
                    }
                    pub fn check_len<M>(a: &Elem<M>, _s: &str, _p: *const u8) -> usize {
                        a.limbs.deref().len() + a.limbs.len()
                    }
                    """.trimIndent(),
            )
        val callerKt = files("common/commonMain:caller/Caller.kt")
        assertContains(callerKt, "a.limbs.deref().size.toUsize()")
        assertFalse("import io.github.kotlinmania.rustlang.core.str.len" in callerKt, callerKt)
        assertFalse("import io.github.kotlinmania.rustlang.core.ptr.constptr.len" in callerKt, callerKt)
        assertFalse("import io.github.kotlinmania.rustlang.core.ptr.mutptr.len" in callerKt, callerKt)
        assertFalse("import io.github.kotlinmania.rustlang.core.slice.len" in callerKt, callerKt)
    }

    @Test
    fun crateResultTypeAliasSubstitutesTypeParamForOkAndErrConstructors() {
        val files =
            translateCrate(
                "result-alias-subst",
                "lib.rs" to
                    """
                    pub enum Error { Version }
                    pub enum Status<T> { Complete(T), Partial }
                    pub type Result<T> = core::result::Result<Status<T>, Error>;
                    pub fn parse(flag: u8) -> Result<u8> {
                        if flag == 0 {
                            Ok(Status::Partial)
                        } else if flag == 1 {
                            Ok(Status::Complete(flag))
                        } else {
                            Err(Error::Version)
                        }
                    }
                    """.trimIndent(),
            )
        val fnsKt = files("common/commonMain:DemoFunctions.kt")
        assertContains(fnsKt, "RustResult.Ok<Status<UByte>, Error>(Status.Partial())")
        assertContains(fnsKt, "RustResult.Ok<Status<UByte>, Error>(Status.Complete(flag))")
        assertContains(fnsKt, "RustResult.Err<Status<UByte>, Error>(Error.Version)")
    }

    @Test
    fun macroRulesMultiPunctFatArrowStopDoesNotSplitInclusiveRangePattern() {
        val rust =
            """
            macro_rules! next {
                (${'$'}bytes:ident) => {
                    match ${'$'}bytes.next() {
                        Some(b) => b,
                        None => return None,
                    }
                };
            }
            macro_rules! expect {
                (${'$'}bytes:ident.next() == ${'$'}pat:pat => ${'$'}ret:expr) => {
                    expect!(next!(${'$'}bytes) => ${'$'}pat |? ${'$'}ret)
                };
                (${'$'}e:expr => ${'$'}pat:pat |? ${'$'}ret:expr) => {
                    match ${'$'}e {
                        v@${'$'}pat => v,
                        _ => return ${'$'}ret,
                    }
                };
            }
            pub fn parse_digit(bytes: &mut core::slice::Iter<u8>) -> Option<u8> {
                let d = expect!(bytes.next() == b'0'..=b'9' => None);
                Some(d - b'0')
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertFalse("expect(bytes" in kt, kt)
        assertContains(kt, "48u.toUByte()..57u.toUByte()")
    }

    @Test
    fun labeledLoopValueBreakAndContinueTargetOuterLoop() {
        val rust =
            """
            pub fn scan(bytes: &[u8]) -> &[u8] {
                let mut i = 0usize;
                let value_slice = 'value: loop {
                    'ws: loop {
                        if i >= bytes.len() {
                            break 'value &bytes[0..0];
                        }
                        if bytes[i] == b' ' {
                            i += 1;
                            continue 'ws;
                        }
                        break 'value &bytes[i..];
                    }
                };
                value_slice
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "val valueSlice =")
        assertContains(kt, "run loopBlock")
        assertContains(kt, "continue@wsLoop")
        assertContains(kt, "return@loopBlock")
    }

    @Test
    fun tryFromSliceWitnessForByteArrayAndTypeAliasGeneratesLengthCheckedUByteArray() {
        val rust =
            """
            pub const BLOCK_SIZE: usize = 8;
            pub type ByteBlock = [u8; BLOCK_SIZE];
            pub fn peek_n<U>(buf: &[u8], n: usize) -> Option<U>
            where
                U: for<'a> TryFrom<&'a [u8]>,
            {
                let sub = buf.get(..n)?;
                U::try_from(sub).ok()
            }
            pub fn use_both(buf: &[u8]) -> (Option<[u8; 8]>, Option<ByteBlock>) {
                (peek_n::<[u8; 8]>(buf, 8), peek_n::<ByteBlock>(buf, BLOCK_SIZE))
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertFalse("UByteArray.tryFrom(" in kt, kt)
        assertFalse("ByteBlock.tryFrom(" in kt, kt)
        assertContains(kt, "wArg0.toUByteArray()")
        assertContains(kt, "TryFromSliceError")
    }

    @Test
    fun crossModuleCrateRootSingleArgFnValueAndToNeBytesIterCopiedEnumerate() {
        val files =
            translateCrate(
                "fn-ref-and-iter",
                "lib.rs" to
                    """
                    pub mod simd;
                    pub fn is_token(b: u8) -> bool { b > 32 }
                    """.trimIndent(),
                "simd.rs" to
                    """
                    use crate::is_token;
                    pub fn match_block(f: fn(u8) -> bool, block: [u8; 8]) -> usize {
                        for (i, b) in block.iter().copied().enumerate() {
                            if !f(b) { return i; }
                        }
                        8
                    }
                    pub fn run_check(x: usize) -> usize {
                        let _ = match_block(is_token, [0u8; 8]);
                        for (i, b) in x.to_ne_bytes().iter().copied().enumerate() {
                            if b != 0 { return i; }
                        }
                        8
                    }
                    """.trimIndent(),
            )
        val simdKt = files("common/commonMain:simd/Simd.kt")
        assertContains(simdKt, "matchBlock(::isToken")
        assertContains(simdKt, "block.mapIndexed")
        assertContains(simdKt, "toLeBytes().mapIndexed")
        assertFalse(".iter()" in simdKt, simdKt)
    }

    @Test
    fun disabledBareCfgFlagPrunesSimdModulesDuringPartitioning() {
        val input = "/crate/src/lib.rs"
        val sources =
            mapOf(
                input to "pub mod simd;",
                "/crate/src/simd/mod.rs" to
                    """
                    mod swar;
                    #[cfg(not(all(httparse_simd, target_arch = "x86_64")))]
                    pub use self::swar::*;
                    #[cfg(all(httparse_simd, target_arch = "x86_64"))]
                    mod sse42;
                    #[cfg(all(httparse_simd, target_arch = "x86_64"))]
                    pub use self::sse42::*;
                    """.trimIndent(),
                "/crate/src/simd/swar.rs" to "pub fn scan() -> usize { 1 }",
                "/crate/src/simd/sse42.rs" to "pub fn scan() -> usize { 2 }",
            )
        val files =
            TestFilesHarness(
                extraFiles = sources,
                existingOutputContents = mapOf("/output/gradle.properties" to "project.namespace=io.github.kotlinmania.simddemo"),
                directories = mapOf("/crate/src" to sources.keys.toList()),
                rustKotlinProperties = RustKotlinProperties(projectNamespace = "io.github.kotlinmania.simddemo"),
            )
        files.run("translate", "-r", "--cfg", "!httparse_simd", "-o", "/output", "/crate/src")
        val swarPath = "/output/src/common/commonMain/kotlin/io/github/kotlinmania/simddemo/simd/swar/Swar.kt"
        val ssePath = "/output/src/targets/x86_64/x86_64Main/kotlin/io/github/kotlinmania/simddemo/simd/sse42/Sse42.kt"
        assertContains(files.writes.keys, swarPath)
        assertFalse(ssePath in files.writes.keys, files.writes.keys.toString())
    }

    @Test
    fun mutableResultLocalWidensErrOrOkSubtypeToResultSupertype() {
        val files =
            translateCrate(
                "mutable-result-local",
                "lib.rs" to
                    """
                    pub enum Error { TooManyHeaders }
                    pub enum Status<T> { Complete(T), Partial }
                    pub type Result<T> = core::result::Result<Status<T>, Error>;
                    pub fn parse(n: usize) -> Result<usize> {
                        let mut result = Err(Error::TooManyHeaders);
                        if n > 0 {
                            result = Ok(Status::Complete(n));
                        }
                        result
                    }
                    """.trimIndent(),
            )
        val fnsKt = files("common/commonMain:DemoFunctions.kt")
        assertContains(fnsKt, "val result = arrayOf<RustResult<Status<Usize>, Error>>(RustResult.Err<Status<Usize>, Error>(Error.TooManyHeaders))")
        assertContains(fnsKt, "result[0] = RustResult.Ok<Status<Usize>, Error>(Status.Complete(n))")
        assertContains(fnsKt, "return result[0]")
    }

    @Test
    fun arrayConstPatternEqualityUsesContentEquals() {
        val rust =
            """
            pub fn is_get(buf: Option<[u8; 4]>) -> bool {
                const GET: [u8; 4] = *b"GET ";
                match buf {
                    Some(GET) => true,
                    _ => false,
                }
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, ".contentEquals(GET)")
        assertFalse("== GET" in kt, kt)
    }

    @Test
    fun discardedMatchStatementEmitsEmptyBracesForPureArms() {
        val rust =
            """
            pub enum Status<T> { Complete(T), Partial }
            pub fn step(opt: Option<u8>, st: Status<()>) -> Option<u8> {
                ({
                    match opt {
                        Some(b) => b,
                        None => return None,
                    }
                });
                match st {
                    Status::Complete(v) => v,
                    Status::Partial => return None,
                };
                Some(1)
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "else -> {}")
        assertContains(kt, "is Status.Complete -> {}")
        assertFalse("val b = matchVal" in kt, kt)
        assertFalse("val (v) = matchVal" in kt, kt)
    }

    @Test
    fun discardedMatchInsideIfOrLoopArmEmitsEmptyBraces() {
        val rust =
            """
            pub enum Status<T> { Complete(T), Partial }
            pub fn run_step(flag: bool, opt: Option<u8>, st: Status<()>) -> Option<u8> {
                if flag {
                    match st {
                        Status::Complete(v) => v,
                        Status::Partial => return None,
                    }
                }
                loop {
                    match opt {
                        Some(13) => {
                            let _ = flag;
                            match opt {
                                Some(10) => 10,
                                _ => return None,
                            }
                        }
                        _ => break,
                    }
                }
                Some(1)
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "is Status.Complete -> {}")
        assertContains(kt, "10u.toUByte() -> {}")
        assertFalse("val (v) = matchVal" in kt, kt)
    }

    @Test
    fun byteStringLiteralsUseUnsignedTypesForDefaultAsRefToVecAndEquality() {
        val rust =
            """
            pub fn take_slice(bytes: &[u8]) -> usize { bytes.len() }
            pub fn check_bytes(value: &[u8]) {
                let raw = b"foo.com\n";
                let _ = raw;
                let _ = take_slice(b"GET /".as_ref());
                let v = b"GET /".to_vec();
                let _ = v;
                let utf8 = b"\xe3\x81\xb2";
                let _ = utf8;
                assert_eq!(value, b"baguette");
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "@file:OptIn(ExperimentalUnsignedTypes::class)")
        assertContains(kt, "val raw = \"foo.com\\n\".encodeToByteArray().map { it.toUByte() }")
        assertContains(kt, "takeSlice(\"GET /\".encodeToByteArray().map { it.toUByte() })")
        assertContains(kt, "Vec.from((\"GET /\".encodeToByteArray().toUByteArray()).toList(), PrimitiveLayouts.U8)")
        assertContains(kt, "val utf8 = ubyteArrayOf(227u.toUByte(), 129u.toUByte(), 178u.toUByte()).asList()")
        assertContains(kt, "value == \"baguette\".encodeToByteArray().map { it.toUByte() }")
    }

    @Test
    fun deriveDefaultChainPropagatesResultAndGenericEnumVariantPayloadType() {
        val rust =
            """
            #[derive(Debug, PartialEq)]
            pub enum Error { Bad }
            #[derive(Debug, PartialEq)]
            pub enum Status<T> { Complete(T), Partial }
            #[derive(Default)]
            pub struct Cfg { flag: bool }
            impl Cfg {
                pub fn set_flag(&mut self, v: bool) -> &mut Self {
                    self.flag = v;
                    self
                }
                pub fn parse(&self, buf: &[u8]) -> Result<Status<usize>, Error> {
                    Ok(Status::Complete(buf.len()))
                }
            }
            #[test]
            fn parses() {
                let res = Cfg::default().set_flag(true).parse(b"hi");
                assert_eq!(res, Ok(Status::Complete(2)));
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "Result.Ok<Status<Usize>, Error>(Status.Complete(2u.toUsize()))")
    }

    @Test
    fun subwordHalfOpenRangeWidensBothEndpointsToMatchingUnsignedType() {
        val rust =
            """
            pub fn scan() -> usize {
                let mut total = 0;
                for b in 0..32_u8 {
                    total += b as usize;
                }
                total
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "for (at in 0u until 32u)")
    }

    @Test
    fun structReturningRawPointerFieldsSkipsStackFrameAllocation() {
        val rust =
            """
            pub struct Bytes<'a> {
                start: *const u8,
                end: *const u8,
                cursor: *const u8,
                _p: core::marker::PhantomData<&'a ()>,
            }
            impl<'a> Bytes<'a> {
                pub fn new(slice: &'a [u8]) -> Self {
                    let start = slice.as_ptr();
                    let end = unsafe { start.add(slice.len()) };
                    Self { start, end, cursor: start, _p: core::marker::PhantomData }
                }
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertFalse("withStackFrame" in kt, kt)
        assertContains(kt, "val start = slice.asPtr()")
    }

    @Test
    fun valueBreakingLoopWithoutBareBreakAndFalseCfgGuardOmitDeadCode() {
        val rust =
            """
            pub fn scan(x: u64, flag: bool) -> u64 {
                let v = 'outer: loop {
                    if flag {
                        break 'outer x;
                    }
                };
                if cfg!(debug_assertions) && v > 10 {
                    return 0;
                }
                v
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "@Suppress(\"UnreachableCode\")")
        assertContains(kt, "error(\"unreachable\")")
        assertFalse("if (false &&" in kt, kt)
        assertContains(kt, "return v")
    }

    @Test
    fun sliceMaybeUninitPointerAliasLowersWithoutNonNullFrom() {
        val rust =
            """
            use core::mem::MaybeUninit;
            pub struct Header { pub code: u8 }
            pub unsafe fn deinit_slice_mut<'a, 'b, T>(s: &'a mut &'b mut [T]) -> &'a mut &'b mut [MaybeUninit<T>] {
                let s: *mut &mut [T] = s;
                let s = s as *mut &mut [MaybeUninit<T>];
                &mut *s
            }
            pub unsafe fn assume_init_slice<T>(s: &mut [MaybeUninit<T>]) -> &mut [T] {
                let s: *mut [MaybeUninit<T>] = s;
                let s = s as *mut [T];
                &mut *s
            }
            pub fn cast_and_call(headers: &mut [Header]) -> usize {
                unsafe {
                    let p: *mut [Header] = headers;
                    let p = p as *mut [MaybeUninit<Header>];
                    (&mut *p).len()
                }
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertFalse("NonNull.from(" in kt, kt)
        assertContains(kt, "sliceAsMaybeUninitMut(")
        assertContains(kt, ".assumeInit()")
    }

    @Test
    fun mutRefSliceMemTakeDropGuardAndMutIterSetLowerFaithfully() {
        val rust =
            """
            use core::mem;
            use core::mem::MaybeUninit;
            pub struct Header { pub code: u8 }
            pub fn parse_headers(headers: &mut &mut [MaybeUninit<Header>], n: u8) -> usize {
                struct Guard<'r1, 'r2> {
                    headers: &'r1 mut &'r2 mut [MaybeUninit<Header>],
                    count: usize,
                }
                impl Drop for Guard<'_, '_> {
                    fn drop(&mut self) {
                        let hs = mem::take(self.headers);
                        *self.headers = &mut hs[..self.count];
                    }
                }
                let mut guard = Guard { headers, count: 0 };
                let mut iter = guard.headers.iter_mut();
                let slot = match iter.next() {
                    Some(h) => h,
                    None => return 0,
                };
                *slot = MaybeUninit::new(Header { code: n });
                guard.count += 1;
                guard.count
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "MutRef<MutableList<MaybeUninit<Header>>>")
        assertContains(kt, "try {")
        assertContains(kt, "finally {")
        assertContains(kt, "guard.drop()")
        assertContains(kt, ".listIterator()")
        assertContains(kt, "iter.set(")
    }

    @Test
    fun genericEnumUnitVariantEmitsStructuralEquality() {
        val rust =
            """
            pub enum Status<T> {
                Complete(T),
                Partial,
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "public class Partial<T>() : Status<T>() {")
        assertContains(kt, "override fun equals(other: Any?): Boolean = other is Partial<*>")
        assertContains(kt, "override fun hashCode(): Int = \"Status::Partial\".hashCode()")
        assertFalse("override fun toString()" in kt, kt)
    }

    @Test
    fun mutRefSliceParamPromotionUsesLocalSlotWithoutNativeHandleRegistry() {
        val rust =
            """
            pub struct Header { pub code: u8 }
            fn inner(s: &mut &mut [Header]) -> usize {
                let hs = core::mem::take(s);
                *s = &mut hs[..1];
                s.len()
            }
            pub fn outer(mut dst: &mut [Header]) -> usize {
                inner(&mut dst)
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "var dstSlot = dst")
        assertContains(kt, "object : TypeLayout<MutableList<Header>>")
        assertFalse("allocateNativeCell(" in kt, kt)
        assertFalse("NativeHandleTypeLayout" in kt, kt)
    }

    @Test
    fun ignoreAndCfgAttrIgnoreAttributesOmitKotlinTestAnnotation() {
        val rust =
            """
            #[test]
            #[ignore]
            fn always_ignored() {}

            #[test]
            #[cfg_attr(miri, ignore)]
            fn miri_ignored() {}
            """.trimIndent()
        val defaultKt = renderSingleKotlinFile(rust).text
        assertContains(defaultKt, "// Rust #[ignore]: omitted from default test execution\n    public fun alwaysIgnored()")
        assertFalse("@kotlin.test.Test\n    public fun alwaysIgnored()" in defaultKt, defaultKt)
        assertContains(defaultKt, "@kotlin.test.Test\n    public fun miriIgnored()")
        assertFalse("@kotlin.test.Ignore" in defaultKt, defaultKt)

        val miriKt =
            renderSingleKotlinFile(
                rust,
                FileHeaderContext(cfgTargetProfile = CfgTargetProfile(enabledCfgFlags = setOf("miri"))),
            ).text
        assertContains(miriKt, "// Rust #[ignore]: omitted from default test execution\n    public fun alwaysIgnored()")
        assertContains(miriKt, "// Rust #[ignore]: omitted from default test execution\n    public fun miriIgnored()")
        assertFalse("@kotlin.test.Test" in miriKt, miriKt)
        assertFalse("@kotlin.test.Ignore" in miriKt, miriKt)
    }

    @Test
    fun bytesWave1PointerCastAbortTryFromDanglingAndBoundMatchLowerCleanly() {
        val rust =
            """
            use core::ops::Bound;
            use core::ptr::NonNull;
            pub fn ptr_mask(p: *mut u8, mask: usize) -> usize {
                (p as usize) & mask
            }
            pub fn die() -> ! {
                std::process::abort()
            }
            pub fn cast_u64(b: u64) -> usize {
                match usize::try_from(b) {
                    Ok(v) => v,
                    Err(_) => 0,
                }
            }
            pub fn make_dangling() -> NonNull<u8> {
                NonNull::dangling()
            }
            pub fn start_of(b: Bound<&usize>) -> usize {
                match b {
                    Bound::Included(&n) => n,
                    Bound::Excluded(&n) => n,
                    Bound::Unbounded => 0,
                }
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "p.rawAddress.toUsize()")
        assertContains(kt, "error(\"process aborted\")")
        assertFalse("std.process.abort" in kt, kt)
        assertContains(kt, "Usize.tryFrom(b)")
        assertFalse("b.toByte()" in kt, kt)
        assertContains(kt, "NonNull.dangling()")
        assertFalse("NonNull.dangling<" in kt, kt)
        assertContains(kt, "is Bound.Unbounded")
    }

    @Test
    fun bytesWave2AbortVecDequeMutRefTryClosureRangesCheckedAddToVecBoxAndAllocImports() {
        val rust =
            """
            use alloc::boxed::Box;
            use alloc::collections::VecDeque;
            use alloc::vec::Vec;
            use core::ops::{Range, RangeFull, RangeInclusive, RangeTo, RangeToInclusive};
            use core::sync::atomic::AtomicPtr;
            use core::sync::atomic::AtomicUsize;

            pub fn abort() -> ! {
                std::process::abort()
            }

            pub fn deque_len(d: &VecDeque<u8>) -> usize {
                d.len()
            }

            pub fn with_mut_ptr<R>(p: &mut AtomicPtr<u8>, f: impl FnOnce(&mut *mut u8) -> R) -> R {
                f(p.get_mut())
            }

            pub fn try_closure_ok(x: Result<u64, ()>) -> u64 {
                (|| -> Result<u64, ()> {
                    let v = x?;
                    return Ok(v);
                })().unwrap_or(0)
            }

            pub fn slice_with_ranges(
                xs: &mut [u8],
                rf: RangeFull,
                r: Range<usize>,
                ri: RangeInclusive<usize>,
                rt: RangeTo<usize>,
                rti: RangeToInclusive<usize>,
            ) -> usize {
                xs[rf].len() + xs[r].len() + xs[ri].len() + xs[rt].len() + xs[rti].len()
            }

            pub fn inc_checked(n: usize) -> Option<usize> {
                n.checked_add(1)
            }

            pub fn copy_bytes(data: &[u8]) -> Vec<u8> {
                data.to_vec()
            }

            pub fn box_roundtrip(x: u64, c: &mut AtomicUsize) -> usize {
                let _ = c;
                let p = Box::into_raw(Box::new(x));
                let addr = p as usize;
                let _b = unsafe { Box::<u64>::from_raw(p) };
                addr
            }

            pub fn vec_raw(ptr: *mut u8, len: usize, cap: usize) -> Vec<u8> {
                let _s = unsafe { core::slice::from_raw_parts(ptr, len) };
                unsafe { Vec::from_raw_parts(ptr, len, cap) }
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "error(\"process aborted\")")
        assertFalse("std.process.abort" in kt, kt)
        assertContains(kt, "import io.github.kotlinmania.rustlang.alloc.collections.VecDeque")
        assertContains(kt, "MutRef(ref.pointer.rawAddress, ref.layout)")
        assertContains(kt, "r.let { rangeVal -> xs.subList(rangeVal.start.toIndex(), rangeVal.end.toIndex()) }")
        assertContains(kt, "ri.let { rangeVal -> xs.subList(rangeVal.start().toIndex(), rangeVal.end().toIndex() + 1) }")
        assertContains(kt, "rt.let { rangeVal -> xs.subList(0, rangeVal.end.toIndex()) }")
        assertContains(kt, "rti.let { rangeVal -> xs.subList(0, rangeVal.end.toIndex() + 1) }")
        assertContains(kt, "n.checkedAdd(1u.toUsize())")
        assertContains(kt, "Vec.from(data, PrimitiveLayouts.U8)")
        assertContains(kt, "p.rawAddress.toUsize()")
        assertContains(kt, "Box.fromRaw<ULong>(p, PrimitiveLayouts.U64)")
        assertContains(kt, "import io.github.kotlinmania.rustlang.alloc.boxed.new")
        assertContains(kt, "import io.github.kotlinmania.rustlang.alloc.vec.fromRawParts")
    }

    @Test
    fun bytesWave3ZipMutEnumeratePartialEqManuallyDropBoxAndMemTake() {
        val rust =
            """
            use alloc::boxed::Box;
            use alloc::vec::Vec;
            use core::mem::{self, ManuallyDrop};

            pub struct MyBytes;
            impl PartialEq<str> for MyBytes {
                fn eq(&self, _other: &str) -> bool { true }
            }
            pub fn eq_str(other: &str, b: &MyBytes) -> bool {
                b == other
            }

            pub fn zip_assign(dst: &mut [u8], src: &[u8]) {
                for (i, (d, s)) in dst.iter_mut().zip(src.iter()).enumerate() {
                    let _ = i;
                    *d = *s;
                }
            }

            pub struct Shared { pub cap: usize }
            pub fn take_vec_field(v: &mut Vec<u8>) -> Vec<u8> {
                mem::take(v)
            }
            pub fn box_shared_roundtrip(cap: usize) -> usize {
                let s = Box::new(Shared { cap });
                let p = Box::into_raw(s);
                let b = unsafe { Box::from_raw(p) };
                let md = ManuallyDrop::new(b);
                md.cap
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "b.eq(other)")
        assertContains(kt, "for (zipIdx in 0 until minOf(dst.size, src.size))")
        assertContains(kt, "dst[zipIdx] = s")
        assertContains(kt, "Vec.new<UByte>(PrimitiveLayouts.U8)")
        assertContains(kt, "Box.new(s, Shared.TYPE_LAYOUT)")
        assertContains(kt, "Box.fromRaw<Shared>(p, Shared.TYPE_LAYOUT)")
        assertContains(kt, "(md).deref().deref().cap")
    }

    @Test
    fun bytesWave4GenericConstPointerIdBoxFromRawAndBlanketCmpSkip() {
        val rust =
            """
            use alloc::boxed::Box;
            use alloc::vec::Vec;
            use core::mem::ManuallyDrop;
            use core::ops::{Bound, RangeBounds};
            use core::ptr;

            pub struct Vtable { pub id: usize }
            static STATIC_VT: Vtable = Vtable { id: 1 };

            pub struct Holder { pub vt: &'static Vtable }
            impl Holder {
                pub fn is_static(&self) -> bool {
                    self.vt as *const Vtable == &STATIC_VT
                }
            }

            pub struct Owned<T> { pub owner: T }
            impl<T> Owned<T> {
                const VTABLE: Vtable = Vtable { id: core::mem::size_of::<T>() };
            }
            pub fn owned_vt<T>() -> &'static Vtable {
                &Owned::<T>::VTABLE
            }

            pub struct Shared { pub cap: usize }
            pub fn box_from_raw_into_vec(shared: *mut Shared) -> Vec<u8> {
                let b = unsafe { Box::from_raw(shared) };
                let _md = ManuallyDrop::new(b);
                Vec::new()
            }

            pub fn null_u8_add(n: usize) -> *const u8 {
                ptr::null::<u8>().wrapping_add(n)
            }

            pub fn null_mut_u8_add(n: usize) -> *mut u8 {
                ptr::null_mut::<u8>().wrapping_add(n)
            }

            pub fn range_start_inc(r: impl RangeBounds<usize>) -> usize {
                match r.start_bound() {
                    Bound::Excluded(n) => n.checked_add(1).unwrap(),
                    _ => 0,
                }
            }

            pub struct Foo;
            impl PartialEq<[u8]> for Foo {
                fn eq(&self, _other: &[u8]) -> bool { true }
            }
            impl<'a, T: ?Sized> PartialEq<&'a T> for Foo where Foo: PartialEq<T> {
                fn eq(&self, other: &&'a T) -> bool { *self == **other }
            }
            impl<'a, T: ?Sized> PartialOrd<&'a T> for Foo where Foo: PartialOrd<T> {
                fn partial_cmp(&self, other: &&'a T) -> Option<core::cmp::Ordering> {
                    self.partial_cmp(&**other)
                }
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "this.vt === STATIC_VT")
        assertContains(kt, "public fun <T> VTABLE(): Vtable")
        assertContains(kt, "Owned.VTABLE<T>()")
        assertContains(kt, "Box.fromRaw<Shared>(shared, Shared.TYPE_LAYOUT)")
        assertFalse("Box.fromRaw<Shared>(shared, Shared.TYPE_LAYOUT).deref()" in kt, kt)
        assertContains(kt, "ConstPtr(0L).wrappingAdd(n, PrimitiveLayouts.U8)")
        assertContains(kt, "MutPtr(0L).wrappingAdd(n, PrimitiveLayouts.U8)")
        assertContains(kt, "checkedAdd(1u.toUsize())")
        assertFalse("partialCmpPartialOrd" in kt, kt)
        assertContains(kt, "eq(other: List<UByte>)")
    }

    @Test
    fun bytesWave5ManuallyDropVecBoxFromRawIntoRawAndTraitSelfTake() {
        val rust =
            """
            use alloc::boxed::Box;
            use alloc::vec::Vec;
            use core::mem::ManuallyDrop;
            use core::ops::Deref;

            pub struct Shared { pub buf: *mut u8, pub cap: usize }
            pub struct Owned<T> { pub owner: T }

            pub struct MyBytes;
            impl Deref for MyBytes {
                type Target = [u8];
                fn deref(&self) -> &[u8] { &[] }
            }

            pub trait MyBufMut {
                fn put_u8(&mut self, _n: u8) {}
            }

            pub struct MyMut;
            impl Deref for MyMut {
                type Target = [u8];
                fn deref(&self) -> &[u8] { &[] }
            }
            impl MyBufMut for MyMut {}
            impl MyMut {
                pub fn extend_from_slice(&mut self, _s: &[u8]) {}
                pub fn put_res(&mut self, r: Result<MyMut, MyBytes>) {
                    match r {
                        Ok(m) => { *self = m; }
                        Err(bytes) => self.extend_from_slice(&bytes),
                    }
                }
                pub fn put_iter(&mut self, it: impl Iterator<Item = u8>) {
                    for b in it {
                        self.put_u8(b);
                    }
                }
            }

            pub fn md_vec_ptr(v: Vec<u8>) -> *mut u8 {
                let mut md = ManuallyDrop::new(v);
                md.as_mut_ptr()
            }

            pub fn box_from_raw_md_field(shared: *mut Shared) -> usize {
                let s = unsafe { *Box::from_raw(shared) };
                let s = ManuallyDrop::new(s);
                s.cap
            }

            pub fn md_vec_with_cap_extend(n: usize, data: &[u8]) -> usize {
                let mut v = ManuallyDrop::new(Vec::with_capacity(n));
                v.extend_from_slice(data);
                v.capacity()
            }

            pub fn box_into_raw_deref_field<T: AsRef<[u8]>>(owner: T) -> *mut Owned<T> {
                let owned = Box::into_raw(Box::new(Owned { owner }));
                let _o = unsafe { &*owned }.owner.as_ref();
                owned
            }

            pub fn box_into_raw_deref_slice_as_ref(owner: &[u8]) -> &[u8] {
                let owned = Box::into_raw(Box::new(Owned { owner }));
                unsafe { &*owned }.owner.as_ref()
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "md.deref().asMutPtr()")
        assertContains(kt, "(s1).deref().cap")
        assertFalse("(s1).deref().deref().cap" in kt, kt)
        assertContains(kt, "ManuallyDrop.new(Vec.withCapacity<UByte>(n, PrimitiveLayouts.U8))")
        assertContains(kt, "rustDerefPtr<Owned<List<UByte>>>(owned).owner")
        assertFalse("List<UByte>>>(owned).owner.asRef()" in kt, kt)
        assertContains(kt, "selfMut.extendFromSlice(bytes.deref())")
        assertFalse("bytes.deref().deref()" in kt, kt)
        assertContains(kt, "this.putU8(b)")
        assertFalse("this.deref().putU8" in kt, kt)
    }

    @Test
    fun bytesWave6TraitDefaultSelfTakeAdapter() {
        val out =
            translateCrate(
                "bytes-wave6-take-adapter",
                "lib.rs" to
                    """
                    pub mod buf;
                    pub mod bytes_mut;
                    pub use buf::{Buf, BufMut};
                    pub use bytes_mut::BytesMut;
                    """.trimIndent(),
                "buf/mod.rs" to
                    """
                    mod buf_impl;
                    mod buf_mut;
                    mod take;
                    pub use buf_impl::Buf;
                    pub use buf_mut::BufMut;
                    pub use take::Take;
                    """.trimIndent(),
                "buf/buf_impl.rs" to
                    """
                    use super::Take;

                    pub trait Buf {
                        fn remaining(&self) -> usize;
                        fn chunk(&self) -> &[u8];
                        fn advance(&mut self, cnt: usize);
                        fn copy_to_bytes(&mut self, len: usize) -> crate::BytesMut {
                            use super::BufMut;
                            let mut ret = crate::BytesMut::with_capacity(len);
                            ret.put(self.take(len));
                            ret
                        }
                        fn take(self, limit: usize) -> Take<Self> where Self: Sized {
                            Take { inner: self, limit }
                        }
                    }
                    """.trimIndent(),
                "buf/buf_mut.rs" to
                    """
                    pub unsafe trait BufMut {
                        fn remaining_mut(&self) -> usize;
                        fn put<T: super::Buf>(&mut self, mut _src: T) where Self: Sized {}
                    }
                    """.trimIndent(),
                "buf/take.rs" to
                    """
                    use super::Buf;

                    pub struct Take<T> {
                        pub inner: T,
                        pub limit: usize,
                    }

                    impl<T: Buf> Buf for Take<T> {
                        fn remaining(&self) -> usize { self.inner.remaining().min(self.limit) }
                        fn chunk(&self) -> &[u8] { self.inner.chunk() }
                        fn advance(&mut self, cnt: usize) { self.inner.advance(cnt); }
                    }
                    """.trimIndent(),
                "bytes_mut.rs" to
                    """
                    use crate::buf::BufMut;

                    pub struct BytesMut;
                    impl BytesMut {
                        pub fn with_capacity(_n: usize) -> BytesMut { BytesMut }
                    }
                    unsafe impl BufMut for BytesMut {
                        fn remaining_mut(&self) -> usize { 0 }
                        fn put<T: crate::buf::Buf>(&mut self, mut _src: T) where Self: Sized {}
                    }
                    """.trimIndent(),
            )
        val bufImpl = out("common/commonMain:buf/bufimpl/BufImpl.kt")
        assertContains(bufImpl, "public interface Buf<T : Buf<T>>")
        assertContains(bufImpl, "ret.put(this.take(len).asBuf())")
    }

    @Test
    fun bytesWave8IoSliceCheckedRangeGet() {
        val rust =
            """
            use std::io::IoSlice;

            pub fn slice_get<'a>(s: IoSlice<'a>, limit: usize) -> Option<&'a [u8]> {
                s.get(..limit)
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rust).text
        assertContains(kt, "val rRecv = s.deref();")
        assertContains(kt, "else null")
        assertFalse(".get(0u.toUsize() until limit)" in kt, kt)
    }

    @Test
    fun bytesWave9FromBitsIoSliceVecFromEqAndBorrowedSliceBufDefaults() {
        val bitsKt =
            renderSingleKotlinFile(
                """
                pub fn decode() -> f32 {
                    f32::from_bits(0xff46_7172)
                }
                pub fn decode64() -> f64 {
                    f64::from_bits(0x4009_21fb_5444_2d18)
                }
                """.trimIndent(),
            ).text
        assertContains(bitsKt, "Float.fromBits(0xff467172u.toInt())")
        assertFalse(".toIndex()" in bitsKt, bitsKt)
        assertContains(bitsKt, "Double.fromBits(0x400921fb54442d18uL.toLong())")

        val ioSliceKt =
            renderSingleKotlinFile(
                """
                use std::io::IoSlice;

                pub fn check_vectored(n: usize) -> Vec<u8> {
                    let bufs = [IoSlice::new(&[]); 16];
                    assert!(bufs.iter().all(|b| b.is_empty()));
                    let out = Vec::from(bufs[..n].iter().flat_map(|b| b.iter().copied()).collect::<Vec<u8>>());
                    for i in n..16 {
                        assert!(bufs[i].is_empty());
                    }
                    out
                }
                """.trimIndent(),
            ).text
        assertFalse(".iter().all(" in ioSliceKt, ioSliceKt)
        assertContains(ioSliceKt, ".deref().isEmpty()")
        assertFalse(".copied()" in ioSliceKt, ioSliceKt)

        val out =
            translateCrate(
                "byteswave9",
                "lib.rs" to
                    """
                    pub mod buf;
                    pub mod bytes;
                    pub mod user;
                    """.trimIndent(),
                "buf/mod.rs" to
                    """
                    mod buf_impl;
                    pub use self::buf_impl::Buf;
                    """.trimIndent(),
                "buf/buf_impl.rs" to
                    """
                    pub trait Buf {
                        fn remaining(&self) -> usize;
                        fn chunk(&self) -> &[u8];
                        fn advance(&mut self, cnt: usize);
                        fn has_remaining(&self) -> bool {
                            self.remaining() > 0
                        }
                        fn get_u8(&mut self) -> u8 {
                            let b = self.chunk()[0];
                            self.advance(1);
                            b
                        }
                        fn chain<U: Buf>(self, next: U) -> (Self, U)
                        where
                            Self: Sized,
                        {
                            (self, next)
                        }
                    }

                    impl Buf for &[u8] {
                        fn remaining(&self) -> usize { self.len() }
                        fn chunk(&self) -> &[u8] { self }
                        fn advance(&mut self, cnt: usize) { *self = &self[cnt..]; }
                    }
                    """.trimIndent(),
                "bytes.rs" to
                    """
                    use crate::buf::Buf;
                    use core::ops::Deref;

                    pub struct Bytes(pub Vec<u8>);

                    impl Deref for Bytes {
                        type Target = [u8];
                        fn deref(&self) -> &[u8] { &self.0 }
                    }

                    impl Buf for Bytes {
                        fn remaining(&self) -> usize { self.0.len() }
                        fn chunk(&self) -> &[u8] { &self.0 }
                        fn advance(&mut self, _cnt: usize) {}
                    }
                    """.trimIndent(),
                "user.rs" to
                    """
                    use crate::buf::Buf;
                    use crate::bytes::Bytes;

                    pub fn test_all(input: &[u8], a: Bytes, b: Bytes) -> u8 {
                        let mut s = input;
                        assert!(s.has_remaining());
                        s.advance(1);
                        let v = Vec::from(b"abc");
                        assert!(a == b"abc");
                        assert!(v.len() == 3);
                        let _chained = a.chain(b);
                        s.get_u8()
                    }
                    """.trimIndent(),
            )
        val bufKt = out("common/commonMain:buf/bufimpl/BufImpl.kt")
        assertContains(bufKt, "public class ListUByteBufAdapter internal constructor(")
        assertContains(bufKt, "public fun List<UByte>.asBuf(): ListUByteBufAdapter")
        assertContains(bufKt, "public fun List<UByte>.hasRemaining(): Boolean = this.asBuf().hasRemaining()")
        assertContains(bufKt, "public fun kotlin.reflect.KMutableProperty0<List<UByte>>.getU8(): UByte {")
        assertContains(bufKt, "public fun <U : Buf<*>> List<UByte>.chain(next: U): Pair<ListUByteBufAdapter, U>")

        val userKt = out("common/commonMain:user/User.kt")
        assertContains(userKt, "import io.github.kotlinmania.demo.buf.bufimpl.hasRemaining")
        assertContains(userKt, "import io.github.kotlinmania.demo.buf.bufimpl.advance")
        assertContains(userKt, "import io.github.kotlinmania.demo.buf.bufimpl.getU8")
        assertContains(userKt, "advance(1u.toUsize())")
        assertContains(userKt, "Vec.from((\"abc\".encodeToByteArray().toUByteArray()).asList()")
        assertContains(userKt, "a.deref() == (\"abc\".encodeToByteArray().toUByteArray()).asList()")
        assertContains(userKt, "a.chain(b)")
    }
}
