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
        assertContains(swapper, "var a1 = a")
        assertContains(swapper, "a1 = b1")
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
        assertContains(kt, "val subSlice0 = buf.asMutPtr()")
        assertContains(kt, "PrimitiveLayouts.U8.readNative(subSlice0.rawAddress + subIdx0 * PrimitiveLayouts.U8.strideBytes)")
        assertContains(kt, "PairItem.typeLayout()")
        assertContains(kt, "val subSlice0 = stackFrame.allocSlice(PairItem.typeLayout(), items.size) { items[it] }.asMutPtr()")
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
}
