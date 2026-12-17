package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class Batch2bbObjc2BatchJTest {
    private fun runSampleKmpProject(files: Map<String, String>): Map<String, String> =
        runSplitCrateCommand(
            args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", "/crate/src"),
            sources = files,
            dirRoot = "/crate/src",
            metadataStripPrefix = "/crate/src/",
            initialExistingFiles = mapOf("/crate/out/build.gradle.kts" to "kotlin {}"),
            rustKotlinProperties =
                RustKotlinProperties(
                    projectNamespace = "io.github.kotlinmania.sample",
                    crateNamespaces =
                        mapOf(
                            "core" to "io.github.kotlinmania.rustlang.core",
                            "alloc" to "io.github.kotlinmania.rustlang.alloc",
                            "std" to "io.github.kotlinmania.rustlang.std",
                        ),
                ),
        )

    @Test
    fun externalEncodeCrateEncodingsAndInnerReturnArgConstsLowerCleanly() {
        val rs =
            """
            pub struct Sel;
            pub struct AnyObject;
            pub struct NSZone;
            pub unsafe trait Encode { const ENCODING: Encoding; }
            pub unsafe trait RefEncode { const ENCODING_REF: Encoding; }
            pub unsafe trait EncodeArgument { const ENCODING_ARGUMENT: Encoding; }
            pub unsafe trait EncodeReturn { const ENCODING_RETURN: Encoding; }
            pub unsafe trait EncodeArguments { const ENCODINGS: &'static [Encoding]; }
            pub trait ConvertArgument { type __Inner: EncodeArgument; }
            pub trait ConvertReturn<T> { type Inner: EncodeReturn; }
            pub fn __send_message_dummy(_args: &[Encoding], _ret: Encoding) {}

            pub fn check_encode_paths() {
                let _: Encoding = <*mut core::ffi::c_void as Encode>::ENCODING;
                let _: Encoding = <bool as ConvertArgument>::__Inner::ENCODING;
                let _: Encoding = <bool as ConvertReturn<()>>::Inner::ENCODING;
                __send_message_dummy(
                    <(*mut core::ffi::c_void,) as EncodeArguments>::ENCODINGS,
                    <() as EncodeReturn>::ENCODING_RETURN,
                );
                __send_message_dummy(
                    <(<*mut NSZone as ConvertArgument>::__Inner,) as EncodeArguments>::ENCODINGS,
                    <*const u32 as EncodeReturn>::ENCODING_RETURN,
                );
            }
            """.trimIndent()
        val header =
            FileHeaderContext(
                projectNamespace = "io.github.kotlinmania.objc2",
                packageName = "io.github.kotlinmania.objc2",
                externalCrateSymbolPackages =
                    mapOf(
                        "objc2-encode" to
                            mapOf(
                                "Encoding" to listOf("io.github.kotlinmania.objc2.encode.encoding"),
                            ),
                    ),
            )
        val kt = translateRustSourceToKotlin(recognizeRust(rs), header)
        assertContains(kt, "Encoding.Pointer(Encoding.Void)")
        assertContains(kt, "Bool.ENCODING")
        assertContains(kt, "listOf(Encoding.Pointer(Encoding.Void))")
        assertContains(kt, "listOf(NSZone.ENCODING_REF)")
        assertContains(kt, "Unit.ENCODING_RETURN")
        assertContains(kt, "UInt.ENCODING_REF")
        assertFalse("MutPtr.ENCODING" in kt, kt)
        assertFalse("Boolean.Inner" in kt, kt)
        assertFalse("Boolean.inner" in kt, kt)
    }

    @Test
    fun batchJCrossFileProtocolUnwrapIntoEnumTupleLoadPtrUnusedLocalAndBoolCastLower() {
        val libRs =
            """
            pub mod bool_mod;
            pub mod ivar;
            pub mod parse_box;
            pub mod protocol;
            pub mod test_cases;
            """.trimIndent()
        val boolRs =
            """
            pub mod inner {
                pub type BOOL = bool;
            }
            #[derive(Copy, Clone)]
            pub struct Bool {
                value: inner::BOOL,
            }
            impl Bool {
                pub fn as_raw(self) -> inner::BOOL {
                    self.value
                }
            }
            """.trimIndent()
        val ivarRs =
            """
            pub struct Ivar;
            impl Ivar {
                pub unsafe fn load_ptr<T>(&self, _ptr: *const u8) -> *mut T {
                    core::ptr::null_mut()
                }
            }
            """.trimIndent()
        val parseBoxRs =
            """
            #[derive(PartialEq, Eq)]
            pub enum EncodingBox {
                UChar,
                Int,
                BitField(u8, Option<Box<(u64, EncodingBox)>>),
            }
            pub fn assert_bitfield(_expected: EncodingBox) {}
            """.trimIndent()
        val protocolRs =
            """
            pub struct AnyProtocol;
            pub unsafe trait ProtocolType {
                fn protocol() -> Option<&'static AnyProtocol> {
                    None
                }
            }
            pub trait NSObjectProtocol {}
            unsafe impl ProtocolType for dyn NSObjectProtocol {}

            pub struct ProtocolObject<P: ?Sized>(core::marker::PhantomData<P>);
            pub trait Foo {}
            impl<P: ?Sized> ProtocolObject<P> {
                pub fn from_ref<T>(obj: &T) -> &Self {
                    let _ = obj;
                    unimplemented!()
                }
            }
            pub struct Retained<T>(*mut T);
            pub struct RcTest;
            pub fn objc_msg_send_super<R>() -> R { unimplemented!() }
            """.trimIndent()
        val testCasesRs =
            """
            use crate::bool_mod::Bool;
            use crate::ivar::Ivar;
            use crate::parse_box::{assert_bitfield, EncodingBox};
            use crate::protocol::{
                objc_msg_send_super, AnyProtocol, Foo, NSObjectProtocol, ProtocolObject, ProtocolType,
                RcTest, Retained,
            };

            pub fn check_all(b: Bool, ivar: &Ivar, dummy: *const u8, foo_val: u32, src: Retained<RcTest>, bar_src: &RcTest) {
                let raw_as_int = b.as_raw() as usize;
                let _ = raw_as_int;

                let _p: &'static AnyProtocol = <dyn NSObjectProtocol>::protocol().unwrap();
                let _bar: &ProtocolObject<dyn Foo> = ProtocolObject::from_ref(bar_src);

                let _r: Retained<RcTest> = {
                    let _tmp = 1;
                    objc_msg_send_super()
                };

                let _converted: Retained<RcTest> = Into::into(src);
                unsafe {
                    *ivar.load_ptr::<u32>(dummy) = foo_val;
                }
                assert_bitfield(EncodingBox::BitField(4, Some(Box::new((8, EncodingBox::UChar)))));
            }
            """.trimIndent()
        val outputs =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to libRs,
                    "/crate/src/bool_mod.rs" to boolRs,
                    "/crate/src/ivar.rs" to ivarRs,
                    "/crate/src/parse_box.rs" to parseBoxRs,
                    "/crate/src/protocol.rs" to protocolRs,
                    "/crate/src/test_cases.rs" to testCasesRs,
                ),
            )
        val ivarKt = outputs.entries.firstOrNull { it.key.endsWith("Ivar.kt") }?.value
        assertNotNull(ivarKt)
        assertContains(ivarKt, "public open fun loadPtr(")
        assertFalse("loadPtr<" in ivarKt, ivarKt)

        val testKt = outputs.entries.firstOrNull { it.key.endsWith("TestCases.kt") }?.value
        assertNotNull(testKt)
        assertContains(testKt, "if (b.asRaw()) 1u else 0u")
        assertContains(testKt, "NSObjectProtocol.protocol()!!")
        assertFalse(".unwrap()" in testKt, testKt)
        assertContains(testKt, "run<ProtocolObject<Foo>> { ProtocolObject.fromRef<Foo, _>(barSrc) }")
        assertFalse("Into.into" in testKt, testKt)
        assertFalse("ivar.loadPtr<" in testKt, testKt)
        assertContains(testKt, "(PrimitiveLayouts.U32).writeNative(")
        assertContains(testKt, "EncodingBox.BitField(4u.toUByte(), Pair(8uL, EncodingBox.UChar))")
    }
}
