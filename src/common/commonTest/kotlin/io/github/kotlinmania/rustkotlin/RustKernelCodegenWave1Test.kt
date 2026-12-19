package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class RustKernelCodegenWave1Test {
    @Test
    fun emitsStructTypeLayoutAndBitfieldsMatchingKernelAbiContract() {
        val rustSource =
            """
            #[repr(C)]
            pub struct Header {
                pub tag: u8,
                pub count: u32,
                pub big: u128,
            }

            #[repr(C, packed(2))]
            pub struct PackedPair {
                pub a: u8,
                pub b: u32,
            }

            #[repr(C, align(16))]
            pub struct AlignedFrame {
                pub value: i128,
            }

            #[repr(transparent)]
            pub struct HandleWord(pub u64);

            pub struct Point {
                pub x: i32,
                pub y: i32,
            }

            #[repr(C)]
            pub struct ControlWord {
                #[bits(3)]
                pub mode: u8,
                #[bits(5)]
                pub flags: u8,
                #[bits(8)]
                pub signed_bias: i8,
            }
            """.trimIndent()

        val kt = renderSingleKotlinFile(rustSource).text
        assertContains(kt, "public val TYPE_LAYOUT: StructTypeLayout<Header> =")
        assertContains(kt, "StructLayout.compute(")
        assertContains(kt, "FieldSpec(\"big\", 16L, 16L)")
        assertContains(kt, "(PrimitiveLayouts.U128).readNative(addr + 16L)")
        assertContains(kt, "public val TYPE_LAYOUT: StructTypeLayout<PackedPair> =")
        assertContains(kt, "packedAlign = 2L")
        assertContains(kt, "public val TYPE_LAYOUT: StructTypeLayout<AlignedFrame> =")
        assertContains(kt, "explicitAlign = 16L")
        assertContains(kt, "(PrimitiveLayouts.I128).readNative(addr)")
        assertContains(kt, "public val TYPE_LAYOUT: StructTypeLayout<HandleWord> =")
        assertContains(kt, "repr = ReprKind.TRANSPARENT")
        assertContains(kt, "public val TYPE_LAYOUT: StructTypeLayout<Point> =")
        assertContains(kt, "repr = ReprKind.RUST")
        assertContains(kt, "BitfieldLayout(\"mode\", 0L, 1L, 0, 3, false)")
        assertContains(kt, "BitfieldLayout(\"flags\", 0L, 1L, 3, 5, false)")
        assertContains(kt, "BitfieldLayout(\"signedBias\", 1L, 1L, 0, 8, true)")
        assertFalse(kt.contains("UnresolvedTypeLayout"), kt)
        assertFalse(kt.contains("u128Layout("), kt)
        assertFalse(kt.contains("i128Layout("), kt)
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(kt, "KernelLayouts.kt")
    }

    @Test
    fun emitsRustCharAndOptionRustCharPrimitiveLayouts() {
        val rustSource =
            """
            #[repr(C)]
            pub struct ScalarEntry {
                pub ch: char,
                pub next: Option<char>,
            }
            """.trimIndent()

        val header =
            FileHeaderContext(
                packageName = "io.github.kotlinmania.demo",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.demo",
                scalarChar = true,
                portLintDirective = "none",
            )
        val kt = renderSingleKotlinFile(rustSource, header).text
        assertContains(kt, "PrimitiveLayouts.RUST_CHAR")
        assertContains(kt, "PrimitiveLayouts.OPTION_RUST_CHAR")
        assertContains(kt, "FieldSpec(\"ch\", 4L, 4L)")
        assertContains(kt, "FieldSpec(\"next\", 4L, 4L)")
        assertFalse(kt.contains("UnresolvedTypeLayout"), kt)
        assertFalse(kt.contains("TransparentTypeLayout<RustChar"), kt)
    }

    @Test
    fun emitsConcreteTypeLayoutsOnVecAndRetiresUnresolvedTypeLayout() {
        val rustSource =
            """
            pub struct Glyph {
                pub id: u16,
                pub advance: f32,
            }

            pub trait DynErr {}

            pub fn build_containers() -> Vec<Glyph> {
                let mut bytes: Vec<u8> = Vec::with_capacity(32);
                bytes.push(7u8);
                let mut words = vec![1u128, 2u128];
                words.push(3u128);
                let mut glyphs = vec![];
                glyphs.push(Glyph { id: 1u16, advance: 2.0f32 });
                let mut errs: Vec<Box<dyn DynErr>> = Vec::new();
                let _ = errs.len();
                glyphs
            }
            """.trimIndent()

        val kt = renderSingleKotlinFile(rustSource).text
        assertContains(kt, "Vec.withCapacity<UByte>(32u.toUsize(), PrimitiveLayouts.U8)")
        assertContains(kt, "Vec.from(listOf(U128(0x0uL, 0x1uL), U128(0x0uL, 0x2uL)), PrimitiveLayouts.U128)")
        assertContains(kt, "Vec.new<Glyph>(Glyph.TYPE_LAYOUT)")
        assertContains(kt, "NativeHandleTypeLayout<DynErr>()")
        assertFalse(kt.contains("UnresolvedTypeLayout"), kt)
    }

    @Test
    fun emitsWithStackFrameMutRefSliceMutAndRetiresKMutableProperty0AndAddressableArrayLocal() {
        val rustSource =
            """
            #[repr(C)]
            pub struct Counter {
                pub value: i32,
            }

            pub fn bump(c: &mut i32) {
                *c += 1;
            }

            pub fn copy_value(dst: &mut i32, src: &mut i32) {
                *dst = *src;
            }

            pub unsafe fn stack_alloc_probe() -> (*mut u8, i32) {
                let mut buf: [u8; 4] = [1, 2, 3, 4];
                let p = buf.as_mut_ptr();
                let mut count: i32 = 41;
                let _raw = &raw mut count;
                bump(&mut count);
                (p, count)
            }
            """.trimIndent()

        val kt = renderSingleKotlinFile(rustSource).text
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.mem.withStackFrame")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.ptr.MutRef")
        assertContains(kt, "fun bump(c: MutRef<Int>)")
        assertContains(kt, "withStackFrame { stackFrame ->")
        assertContains(kt, "stackFrame.allocSlice(PrimitiveLayouts.U8, initSlice.len.toInt())")
        assertContains(kt, "stackFrame.alloc(PrimitiveLayouts.I32, 41)")
        assertContains(kt, ".writeCopyFrom(src)")
        assertFalse(kt.contains("AddressableArrayLocal"), kt)
        assertFalse(kt.contains("KMutableProperty0"), kt)
        assertFalse(kt.contains("UnresolvedTypeLayout"), kt)
    }

    @Test
    fun emitsInlineCStructCompanionWithStaticAssertsForReprCFfiStructs() {
        val rustSource =
            """
            #[repr(C)]
            pub struct PacketHeader {
                pub tag: u8,
                pub length: u32,
                pub checksum: u16,
            }

            unsafe extern "C" {
                pub fn send_packet(hdr: *const PacketHeader) -> i32;
            }
            """.trimIndent()

        val header =
            FileHeaderContext(
                packageName = "io.github.kotlinmania.netdemo",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.netdemo",
                kotlinOutputPath = "src/common/commonMain/kotlin/io/github/kotlinmania/netdemo/Packet.kt",
                portLintDirective = "none",
            )
        val result = renderSingleKotlinFile(rustSource, header)
        val cHeader =
            result.companionFiles
                .firstOrNull { it.kind is CompanionInteropKind.CHeader }
                ?.content
                .orEmpty()
        assertContains(cHeader, "typedef struct km_c_PacketHeader {")
        assertContains(cHeader, "uint8_t tag;")
        assertContains(cHeader, "uint32_t length;")
        assertContains(cHeader, "uint16_t checksum;")
        assertContains(cHeader, "_Static_assert(sizeof(km_c_PacketHeader_t) == 12")
        assertContains(cHeader, "_Static_assert(offsetof(km_c_PacketHeader_t, length) == 4")
        assertContains(cHeader, "_Static_assert(offsetof(km_c_PacketHeader_t, checksum) == 8")
    }

    @Test
    fun wave2SpecializesUnannotatedBTreeMapNewFromReturnTypeAndImportsBareStrUtf8Error() {
        val rustSource =
            """
            use alloc::collections::BTreeMap;

            pub struct EnvKey(pub u32);

            pub fn capture_map() -> BTreeMap<EnvKey, u32> {
                let mut result = BTreeMap::new();
                result
            }

            pub fn check_utf8() -> Result<String, str::Utf8Error> {
                todo!()
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rustSource).text
        assertContains(kt, "BTreeMap.new<EnvKey, UInt>()")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.str.error.Utf8Error")
    }
}
