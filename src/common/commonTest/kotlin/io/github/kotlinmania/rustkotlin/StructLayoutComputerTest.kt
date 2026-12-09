package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class StructLayoutComputerTest {
    @Test
    fun reprCNaturalAlignmentAndTrailingPaddingAreComputedDeterministically() {
        val rustSource =
            """
            #[repr(C)]
            pub struct Header {
                pub tag: u8,
                pub count: u32,
                pub flags: u16,
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rustSource).text
        assertContains(kt, "public val TYPE_LAYOUT: StructTypeLayout<Header> =")
        assertContains(kt, "FieldSpec(\"tag\", 1L, 1L)")
        assertContains(kt, "FieldSpec(\"count\", 4L, 4L)")
        assertContains(kt, "FieldSpec(\"flags\", 2L, 2L)")
        assertContains(kt, "repr = ReprKind.C")
        assertContains(kt, "PrimitiveLayouts.U8).readNative(addr)")
        assertContains(kt, "PrimitiveLayouts.U32).readNative(addr + 4L)")
        assertContains(kt, "PrimitiveLayouts.U16).readNative(addr + 8L)")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(kt, "Header.kt")
    }

    @Test
    fun reprCKeepsTypedRustMarkersAtZeroSizeAndOneByteAlignment() {
        val rustSource =
            """
            #[repr(C)]
            pub struct MarkedBytes {
                pub first: u8,
                pub phantom: core::marker::PhantomData<u64>,
                pub pinned: core::marker::PhantomPinned,
                pub last: u8,
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rustSource).text
        assertContains(kt, "phantom: PhantomData<ULong>")
        assertContains(kt, "pinned: PhantomPinned")
        assertContains(kt, "public val TYPE_LAYOUT: StructTypeLayout<MarkedBytes> =")
        assertContains(kt, "FieldSpec(\"phantom\", 0L, 1L)")
        assertContains(kt, "FieldSpec(\"pinned\", 0L, 1L)")
        assertContains(kt, "(PhantomData.typeLayout<ULong>()).readNative(addr + 1L)")
        assertContains(kt, "(PhantomPinned.typeLayout()).readNative(addr + 1L)")
        assertContains(kt, "(PrimitiveLayouts.U8).writeNative(addr + 1L, value.last)")
    }

    @Test
    fun reprCUsesTheActualLayoutOfALocalTypeNamedPhantomPinned() {
        val rustSource =
            """
            #[repr(C)]
            pub struct PhantomPinned { pub word: u32 }

            #[repr(C)]
            pub struct Header {
                pub first: u8,
                pub local: PhantomPinned,
                pub last: u8,
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rustSource).text
        assertContains(kt, "public val TYPE_LAYOUT: StructTypeLayout<Header> =")
        assertContains(kt, "FieldSpec(\"local\", 4L, 4L)")
        assertContains(kt, "(PhantomPinned.typeLayout()).readNative(addr + 4L)")
        assertContains(kt, "(PrimitiveLayouts.U8).writeNative(addr + 8L, value.last)")
    }

    @Test
    fun reprPackedEliminatesInterFieldAndTrailingPadding() {
        val rustSource =
            """
            #[repr(C, packed)]
            pub struct PackedHeader {
                pub tag: u8,
                pub count: u32,
                pub flags: u16,
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rustSource).text
        assertContains(kt, "public val TYPE_LAYOUT: StructTypeLayout<PackedHeader> =")
        assertContains(kt, "packedAlign = 1L")
        assertContains(kt, "PrimitiveLayouts.U32).readNative(addr + 1L)")
        assertContains(kt, "PrimitiveLayouts.U16).readNative(addr + 5L)")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(kt, "PackedHeader.kt")
    }

    @Test
    fun reprAlignAndNestedArrayAndPointerFieldsComputeExactOffsets() {
        val rustSource =
            """
            #[repr(C, align(16))]
            pub struct AlignedBlock {
                pub lanes: [u16; 3],
                pub next: *const u8,
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rustSource).text
        assertEquals(16L, StructLayoutComputer.alignUp(16L, 16L))
        assertContains(kt, "public val TYPE_LAYOUT: StructTypeLayout<AlignedBlock> =")
        assertContains(kt, "explicitAlign = 16L")
        assertContains(kt, "constPtrLayout(64)).readNative(addr + 8L)")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(kt, "AlignedBlock.kt")
    }

    @Test
    fun genericStructCarriesRuntimeTypeLayoutDictionaryParameter() {
        val rustSource =
            """
            #[repr(C)]
            pub struct TaggedSlot<T> {
                pub tag: u8,
                pub item: T,
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(rustSource).text
        assertContains(
            kt,
            "import io.github.kotlinmania.rustlang.core.mem.TypeLayout",
        )
        assertContains(
            kt,
            "public fun <T> typeLayout(typeLayoutT: TypeLayout<T>):",
        )
        assertContains(kt, "structLayout.offsetOf(\"item\")")
        assertContains(kt, "(typeLayoutT).readNative(")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(kt, "TaggedSlot.kt")
    }
}
