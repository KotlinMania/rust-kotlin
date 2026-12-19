package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What ring 0.17.14 hands to C by reference or by address beyond plain structs and arrays: a generic `repr(C)`
 * struct with its argument given, structs built of those, a wrapper kept in native memory, a `repr(C)` union, a
 * transparent newtype over its own type parameter, and an atomic static. Each is carried; none gets a body that
 * throws in place of the call.
 */
class ForeignGenericLayoutMarshallingTest {
    private val header =
        FileHeaderContext(
            portLintSourcePath = "ops.rs",
            packageName = "io.github.kotlinmania.probe.ops",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.probe",
            crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            projectFfiName = "probe",
            isBatchCrateOutput = true,
        )

    /** One function of an actuals file: from its declaration to the brace that closes it at the left margin. */
    private fun function(content: String, name: String): String {
        val start = Regex("fun (<[^>]*> )?$name\\(").find(content)?.range?.first ?: -1
        assertTrue(start >= 0, "$name is declared in:\n$content")
        val end = content.indexOf("\n}", start)
        return content.substring(start, if (end < 0) content.length else end + 2)
    }

    private fun jvm(rendered: SingleFileTranslation): String =
        rendered.companionFiles.single { it.kind == CompanionInteropKind.JvmKotlinActuals }.content

    private fun assertNoBodyThrows(rendered: SingleFileTranslation) {
        for (file in rendered.companionFiles.filter { it.kind != CompanionInteropKind.WasmWasiKotlinActuals }) {
            assertFalse("Unsupported C ABI" in file.content, "${file.relativePath}\n${file.content}")
        }
    }

    private val curve =
        """
        use core::marker::PhantomData;

        const ELEM_LIMBS: usize = 5;

        #[repr(C)]
        pub struct Elem<E: Encoding> {
            limbs: [u64; ELEM_LIMBS],
            encoding: PhantomData<E>,
        }

        pub trait Encoding {}
        pub struct T;
        impl Encoding for T {}

        #[repr(C)]
        pub struct ExtPoint {
            x: Elem<T>,
            y: Elem<T>,
            z: Elem<T>,
            t: Elem<T>,
        }

        extern "C" {
            fn x25519_fe_invert(out: &mut Elem<T>, z: &Elem<T>);
            fn x25519_fe_neg(f: &mut Elem<T>);
            fn x25519_ge_scalarmult_base(h: &mut ExtPoint, a: &[u8; 32], has_adx: i32);
        }
        """.trimIndent()

    @Test
    fun aGenericStructWithItsArgumentGivenIsCopiedThroughItsOwnTypeLayout() {
        val rendered = renderSingleKotlinFile(curve, header)
        // `&Elem<T>` is declared with the object its callers hold, as `&mut Elem<T>` is.
        assertContains(rendered.text, "expect fun x25519FeInvert(out: Elem<T>, z: Elem<T>)")
        assertNoBodyThrows(rendered)

        val invert = function(jvm(rendered), "x25519FeInvert")
        assertContains(invert, "val outLayout = Elem.typeLayout<T>()")
        assertContains(invert, "val zLayout = Elem.typeLayout<T>()")
        assertContains(invert, "outLayout.writeNative(outAddr, out)")
        assertContains(invert, "OpsJniBridge.probeOpsX25519FeInvert(outAddr, zAddr)")
        // C writes through `&mut` only.
        assertContains(invert, "out.limbs = outAfter.limbs")
        assertFalse("zAfter" in invert, invert)

        val neg = function(jvm(rendered), "x25519FeNeg")
        assertContains(neg, "val fLayout = Elem.typeLayout<T>()")
        assertContains(neg, "f.limbs = fAfter.limbs")
    }

    @Test
    fun aStructWhoseFieldsAreGenericStructsHasALayoutAndIsCopiedThroughIt() {
        val rendered = renderSingleKotlinFile(curve, header)
        assertContains(rendered.text, "public val TYPE_LAYOUT: StructTypeLayout<ExtPoint>")
        assertContains(rendered.text, "FieldSpec(\"x\", Elem.typeLayout<T>().sizeBytes, 8L)")
        assertContains(rendered.text, "(Elem.typeLayout<T>()).writeNative(addr, value.x)")

        val base = function(jvm(rendered), "x25519GeScalarmultBase")
        assertContains(base, "val hLayout = ExtPoint.TYPE_LAYOUT")
        for (field in listOf("x", "y", "z", "t")) assertContains(base, "h.$field = hAfter.$field")
        assertContains(base, "OpsJniBridge.probeOpsX25519GeScalarmultBase(hAddr, a.rawAddress, hasAdx)")
    }

    @Test
    fun aGenericStructIsGivenTheLayoutOfTheArgumentItsOwnLayoutReads() {
        val rendered =
            renderSingleKotlinFile(
                """
                #[repr(C)]
                pub struct Tagged<V> {
                    pub value: V,
                    pub tag: u32,
                }

                extern "C" {
                    fn probe_tagged(tagged: &mut Tagged<u64>);
                }
                """.trimIndent(),
                header,
            )
        assertNoBodyThrows(rendered)
        val body = function(jvm(rendered), "probeTagged")
        assertContains(body, "val taggedLayout = Tagged.typeLayout<ULong>(PrimitiveLayouts.U64)")
        assertContains(body, "tagged.value = taggedAfter.value")
        assertContains(body, "tagged.tag = taggedAfter.tag")
    }

    private val table =
        """
        #[derive(Clone, Copy)]
        #[repr(C)]
        pub struct U128 {
            pub hi: u64,
            pub lo: u64,
        }

        const HTABLE_LEN: usize = 16;

        #[repr(C, align(16))]
        pub struct HTable {
            Htable: [U128; HTABLE_LEN],
        }

        extern "C" {
            fn gcm_init(Htable: &mut HTable, h: &[u64; 2]);
            fn gcm_gmult(xi: &mut [u8; 16], Htable: &HTable);
        }
        """.trimIndent()

    @Test
    fun aWrapperKeptInNativeMemorySaysItsRealLayoutAndIsCopiedThroughIt() {
        val rendered = renderSingleKotlinFile(table, header.copy(portLintSourcePath = "gcm.rs", packageName = "io.github.kotlinmania.probe.gcm"))
        // The struct keeps its field in native memory under whatever layout an instance was built with; what C
        // sees is the field's own layout, at the alignment the struct asks for.
        assertContains(
            rendered.text,
            "public fun typeLayout(): TypeLayout<HTable> = " +
                "TransparentTypeLayout(AlignedTypeLayout(RustArray.typeLayout(U128.typeLayout(), HTABLE_LEN.toIndex()), 16L), " +
                "{ ptr, layout -> HTable(ptr, layout) }, { it.htable })",
        )
        assertContains(rendered.text, "expect fun gcmGmult(xi: SliceMut<UByte>, htable: HTable)")
        assertNoBodyThrows(rendered)

        val gmult = function(jvm(rendered), "gcmGmult")
        assertContains(gmult, "val htableLayout = HTable.typeLayout()")
        assertContains(gmult, "htableLayout.writeNative(htableAddr, htable)")
        assertContains(gmult, "GcmJniBridge.probeGcmGcmGmult(xi.rawAddress, htableAddr)")
        assertFalse("htableAfter" in gmult, gmult)
        // `&mut HTable` is the object too, in the struct's own file as in any other; what C wrote is read back.
        assertContains(rendered.text, "expect fun gcmInit(htable: HTable, h: SliceRef<ULong>)")
        val init = function(jvm(rendered), "gcmInit")
        assertContains(init, "val htableLayout = HTable.typeLayout()")
        assertContains(init, "GcmJniBridge.probeGcmGcmInit(htableAddr, h.rawAddress)")
        assertContains(init, "htable.htable = htableAfter.htable")
    }

    @Test
    fun structsOfAnotherFileAreCopiedThroughTheLayoutsThatFileWrites() {
        val sourceRoot = "/crate/src"
        val output =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", sourceRoot),
                sources =
                    mapOf(
                        "$sourceRoot/lib.rs" to "mod ops;\nmod gcm;\nmod bits;\nmod verify;\n",
                        "$sourceRoot/ops.rs" to curve,
                        "$sourceRoot/gcm.rs" to table,
                        "$sourceRoot/bits.rs" to "#[derive(Clone, Copy)]\n#[repr(transparent)]\npub struct BitLength<T = usize>(T);\n",
                        "$sourceRoot/verify.rs" to
                            """
                            use crate::{bits::BitLength, gcm::HTable, ops::{Elem, ExtPoint, T}};
                            use core::num::NonZeroU64;

                            extern "C" {
                                fn x25519_ge_double(r: &mut ExtPoint, a: &ExtPoint, e: &Elem<T>);
                                fn aes_gcm_kernel(input: *const u8, in_bits: BitLength<NonZeroU64>, Htable: &HTable);
                            }
                            """.trimIndent(),
                    ),
                dirRoot = sourceRoot,
                metadataStripPrefix = "$sourceRoot/",
            )
        val primary = output.entries.single { it.key.endsWith("/verify/Verify.kt") }.value
        assertContains(primary, "expect fun x25519GeDouble(r: ExtPoint, a: ExtPoint, e: Elem<T>)")
        assertContains(primary, "expect fun aesGcmKernel(input: ConstPtr, inBits: BitLength<NonZeroU64>, htable: HTable)")

        val jvm = output.entries.single { it.key.endsWith("VerifyJvmActuals.kt") }.value
        assertFalse("UnsupportedOperationException" in jvm, jvm)
        val double = function(jvm, "x25519GeDouble")
        assertContains(double, "val rLayout = ExtPoint.typeLayout()")
        assertContains(double, "val aLayout = ExtPoint.typeLayout()")
        assertContains(double, "val eLayout = Elem.typeLayout<T>()")
        assertContains(double, "r.x = rAfter.x")
        assertFalse("aAfter" in double, double)

        // A transparent newtype over its type parameter is, in C, what the argument is: here a 64-bit integer.
        val kernel = function(jvm, "aesGcmKernel")
        assertContains(kernel, "val htableLayout = HTable.typeLayout()")
        assertContains(kernel, "VerifyJniBridge.sampleVerifyAesGcmKernel(input.rawAddress, inBits.value.get().toLong(), htableAddr)")
    }

    private val union =
        """
        #[repr(C)]
        pub union InOut<T>
        where
            T: Copy,
        {
            pub input: T,
            pub out: Out,
        }

        #[derive(Clone, Copy)]
        #[repr(align(16), C)]
        pub struct Out {
            pub tag: [u8; 16],
        }

        pub fn seal(key: &[u32; 8]) -> [u8; 16] {
            #[repr(align(16), C)]
            #[derive(Clone, Copy)]
            struct seal_data_in {
                key: [u32; 8],
                counter: u32,
            }

            let mut data = InOut {
                input: seal_data_in { key: *key, counter: 0 },
            };

            extern "C" {
                fn chacha20_poly1305_seal(out: *mut u8, data: &mut InOut<seal_data_in>);
            }

            unsafe {
                chacha20_poly1305_seal(core::ptr::null_mut(), &mut data);
                data.out.tag
            }
        }
        """.trimIndent()

    @Test
    fun aUnionHasALayoutThatWritesTheMemberItHoldsAndReadsEveryMemberBack() {
        val rendered = renderSingleKotlinFile(union, header.copy(portLintSourcePath = "integrated.rs", packageName = "io.github.kotlinmania.probe.integrated"))
        assertContains(rendered.text, "public fun <T> typeLayout(typeLayoutT: TypeLayout<T>): TypeLayout<InOut<T>> =")
        assertContains(rendered.text, "override val alignBytes: Long = listOf((typeLayoutT).alignBytes, (Out.typeLayout()).alignBytes).max()")
        assertContains(rendered.text, "override val sizeBytes: Long = alignUpBytes(listOf((typeLayoutT).sizeBytes, (Out.typeLayout()).sizeBytes).max(), alignBytes)")
        assertContains(rendered.text, "value.input?.let { (typeLayoutT).writeNative(addr, it) }")
        assertContains(rendered.text, "value.out?.let { (Out.typeLayout()).writeNative(addr, it) }")
        // A wrapper read from memory is a view of that memory; the union is given a copy it owns.
        assertContains(rendered.text, "InOut<T>(input = (typeLayoutT).readNative(addr), out = Out(Out.typeLayout().readNative(addr).tag))")
    }

    @Test
    fun aFunctionHoistedOutOfTheFunctionThatDeclaresAStructIsGenericInItAndGivenItsLayout() {
        val rendered = renderSingleKotlinFile(union, header.copy(portLintSourcePath = "integrated.rs", packageName = "io.github.kotlinmania.probe.integrated"))
        assertNoBodyThrows(rendered)
        // The hoisted declaration is outside `seal`, where `SealDataIn` and its layout are not in scope.
        assertContains(
            rendered.text,
            "internal expect fun <SealDataIn> sealExternChacha20Poly1305Seal(out: MutPtr, data: InOut<SealDataIn>, typeLayoutSealDataIn: TypeLayout<SealDataIn>)",
        )
        assertTrue(
            Regex("= sealExternChacha20Poly1305Seal\\(out, data, localTypeLayoutL\\d+C\\d+\\(\\)\\)").containsMatchIn(rendered.text),
            rendered.text,
        )

        val body = function(jvm(rendered), "sealExternChacha20Poly1305Seal")
        assertContains(jvm(rendered), "actual fun <SealDataIn> sealExternChacha20Poly1305Seal(out: MutPtr, data: InOut<SealDataIn>, typeLayoutSealDataIn: TypeLayout<SealDataIn>)")
        assertContains(body, "val dataLayout = InOut.typeLayout<SealDataIn>(typeLayoutSealDataIn)")
        assertContains(body, "data.input = dataAfter.input")
        assertContains(body, "data.out = dataAfter.out")
        assertContains(jvm(rendered), "import io.github.kotlinmania.rustlang.core.mem.TypeLayout")
    }

    @Test
    fun anAtomicStaticIsTheAtomicAtTheAddressOfTheCSymbol() {
        val rendered =
            renderSingleKotlinFile(
                """
                use core::sync::atomic::{AtomicU32, Ordering};

                extern "C" {
                    static avx2_available: AtomicU32;
                }

                pub fn mark() {
                    let flag = unsafe { &avx2_available };
                    flag.store(1, Ordering::Relaxed);
                }
                """.trimIndent(),
                header.copy(portLintSourcePath = "intel.rs", packageName = "io.github.kotlinmania.probe.intel"),
            )
        assertNoBodyThrows(rendered)
        // Rust stores through the address of C's own `uint32_t`; the Kotlin atomic is a view of that address.
        val actuals = jvm(rendered)
        assertContains(actuals, "actual val AVX2_AVAILABLE: AtomicU32")
        assertContains(actuals, "AtomicU32.TYPE_LAYOUT.readNative(IntelJniBridge.probeIntelGetAVX2AVAILABLE())")
        assertFalse("check(" in actuals, actuals)
        assertContains(actuals, "external fun probeIntelGetAVX2AVAILABLE(): Long")

        val jni = rendered.companionFiles.single { it.kind == CompanionInteropKind.JniCSource }.content
        assertContains(jni, "void* km_res = km_sym_ptr;")
        assertFalse("*km_sym_ptr" in jni, jni)
        val wrapper = rendered.companionFiles.single { it.kind == CompanionInteropKind.CSource }.content
        assertContains(wrapper, "return km_sym_ptr;")
    }
}
