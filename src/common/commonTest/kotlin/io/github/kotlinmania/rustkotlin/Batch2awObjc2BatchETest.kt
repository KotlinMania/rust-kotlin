package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class Batch2awObjc2BatchETest {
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
    fun batchECrossFileMacroHelpersMethodFamilyBlanketAllocAndTupleBitFieldLowering() {
        val libRs =
            """
            pub mod top_level_traits;
            pub mod encode;
            pub mod runtime;
            pub mod __macro_helpers;
            pub mod caller;
            """.trimIndent()
        val topLevelTraitsRs =
            """
            pub struct AnyClass;
            pub struct Allocated<T>(core::marker::PhantomData<T>);
            impl<T> Allocated<T> {
                pub unsafe fn alloc(_cls: &AnyClass) -> Self { Self(core::marker::PhantomData) }
            }
            pub trait Message {}
            pub trait ClassType: Message {
                type Super: ClassType;
                type ThreadKind;
                type __SubclassingType;
                fn class() -> &'static AnyClass;
            }
            pub trait DefinedClass: ClassType {
                fn ivars_offset() -> isize;
                fn drop_flag_offset() -> isize;
            }
            pub unsafe trait AnyThread {
                fn alloc() -> Allocated<Self>
                where
                    Self: Sized + ClassType,
                {
                    unsafe { Allocated::alloc(Self::class()) }
                }
            }
            unsafe impl<T: ClassType<ThreadKind = dyn AnyThread>> AnyThread for T {}
            """.trimIndent()
        val encodeRs =
            """
            pub enum Encoding {
                Bool,
                BitField(u8, Option<&'static (u64, Encoding)>),
            }
            pub trait Encode {
                const ENCODING: Encoding;
            }
            impl Encode for u32 {
                const ENCODING: Encoding = Encoding::Bool;
            }
            pub trait EncodeArguments {
                const ENCODINGS: &'static [Encoding];
            }
            impl<A: Encode> EncodeArguments for (A,) {
                const ENCODINGS: &'static [Encoding] = &[A::ENCODING];
            }
            pub trait EncodeFnPtr {
                type Arguments: EncodeArguments;
                fn encoding(&self) -> Encoding;
            }
            impl<R1, S, A: Encode, R> EncodeFnPtr for extern "C-unwind" fn(R1, S, A) -> R {
                type Arguments = (A,);
                fn encoding(&self) -> Encoding { A::ENCODING }
            }
            pub trait Log2Alignment {
                const LOG2_ALIGNMENT: u8;
            }
            impl<T> Log2Alignment for T {
                const LOG2_ALIGNMENT: u8 = (core::mem::align_of::<T>().trailing_zeros()) as u8;
            }
            """.trimIndent()
        val runtimeRs =
            """
            use crate::top_level_traits::{AnyClass, AnyThread, ClassType, Message};

            pub struct Sel;
            pub struct AnyObject;
            pub struct NSObject;
            impl Message for NSObject {}
            impl ClassType for NSObject {
                type Super = NSObject;
                type ThreadKind = dyn AnyThread;
                type __SubclassingType = NSObject;
                fn class() -> &'static AnyClass { &AnyClass }
            }
            """.trimIndent()
        val macroHelpersModRs =
            """
            pub mod define_class;
            pub mod method_family;
            pub mod convert;
            pub use self::define_class::*;
            pub use self::method_family::*;
            pub use self::convert::*;
            """.trimIndent()
        val defineClassRs =
            """
            use crate::top_level_traits::{ClassType, DefinedClass};
            use crate::__macro_helpers::method_family::{
                AllocFamily, CopyFamily, InitFamily, MethodFamily, MutableCopyFamily, NewFamily, NoneFamily,
            };
            use core::marker::PhantomData;

            pub struct Retained<T>(PhantomData<T>);
            pub struct RetainedReturnValue;
            pub struct ClassBuilderHelper<T>(PhantomData<T>);
            impl<T: DefinedClass> ClassBuilderHelper<T> {
                pub fn add_method<F>(&mut self, _func: F) {}
            }

            pub trait MessageReceiveRetained<Receiver, Ret> {
                fn into_return(obj: Ret) -> RetainedReturnValue;
            }
            impl<Receiver, Ret> MessageReceiveRetained<Receiver, Ret> for NewFamily {
                fn into_return(_obj: Ret) -> RetainedReturnValue { RetainedReturnValue }
            }
            impl<Receiver, Ret> MessageReceiveRetained<Receiver, Ret> for InitFamily {
                fn into_return(_obj: Ret) -> RetainedReturnValue { RetainedReturnValue }
            }

            use crate::encode::{EncodeArguments, EncodeFnPtr, Encoding};
            pub fn register_cb<F: EncodeFnPtr>(f: F) -> &'static [Encoding] {
                let _ = f;
                F::Arguments::ENCODINGS
            }
            pub fn define_class<T: DefinedClass>(
                register_impls: impl FnOnce(&mut ClassBuilderHelper<T>),
            )
            where
                T::Super: ClassType,
            {
                let _s = <T::Super as ClassType>::class();
                let _i = T::ivars_offset();
                let _d = T::drop_flag_offset();
                let mut h = ClassBuilderHelper(PhantomData);
                register_impls(&mut h);
            }
            """.trimIndent()
        val methodFamilyRs =
            """
            pub struct AllocFamily;
            pub struct NewFamily;
            pub struct InitFamily;
            pub struct CopyFamily;
            pub struct MutableCopyFamily;
            pub struct NoneFamily;
            pub struct MethodFamily<const FAMILY: usize>(core::marker::PhantomData<()>);
            pub const fn method_family(_sel: &str) -> usize { 0 }
            """.trimIndent()
        val convertRs =
            """
            use core::ptr::NonNull;

            pub trait ConvertReturn<MethodFamily> {
                type Inner;
                fn convert_defined_return(self) -> Self::Inner;
            }
            impl<T, MethodFamily> ConvertReturn<MethodFamily> for T {
                type Inner = Self;
                fn convert_defined_return(self) -> Self::Inner { self }
            }
            pub trait AnotherTrait {
                type Inner;
            }
            impl<T> AnotherTrait for *mut T {
                type Inner = NonNull<T>;
            }
            """.trimIndent()
        val callerRs =
            """
            use crate::top_level_traits::{Allocated, AnyClass, AnyThread, ClassType, DefinedClass, Message};
            use crate::encode::{Encode, Encoding, Log2Alignment};
            use crate::runtime::{AnyObject, NSObject, Sel};
            use crate::__macro_helpers::{
                ConvertReturn, InitFamily, MessageReceiveRetained, MethodFamily,
                Retained, RetainedReturnValue, method_family, register_cb,
            };

            pub struct Align16;
            pub struct FnCallback;
            pub struct MyObj;
            impl Message for MyObj {}
            impl ClassType for MyObj {
                type Super = NSObject;
                type ThreadKind = dyn AnyThread;
                type __SubclassingType = MyObj;
                fn class() -> &'static AnyClass { &AnyClass }
            }
            impl DefinedClass for MyObj {
                fn ivars_offset() -> isize { 0 }
                fn drop_flag_offset() -> isize { 0 }
            }
            impl MyObj {
                pub fn init_nil() -> RetainedReturnValue {
                    let __objc2_result = { None };
                    <MethodFamily<{ method_family(stringify!(init)) }> as MessageReceiveRetained<
                        MyObj,
                        Option<Retained<MyObj>>,
                    >>::into_return(__objc2_result)
                }

                pub fn new_method(&self, _cmd: Sel) -> RetainedReturnValue {
                    let __objc2_result = { None };
                    <MethodFamily<{ method_family(stringify!(newItem)) }> as MessageReceiveRetained<
                        MyObj,
                        Option<Retained<MyObj>>,
                    >>::into_return(__objc2_result)
                }

                pub fn ret_ptr(&self, _cmd: Sel) -> <*mut Self as ConvertReturn<InitFamily>>::Inner {
                    core::ptr::null_mut()
                }

                pub fn release_and_err(obj: &AnyObject, super_cls: &AnyClass) {
                    let _res: i32 = unsafe { msg_send![obj, boolAndError: false, error: _] };
                    unsafe { msg_send![super(obj, super_cls), release] };
                }

                pub fn register() {
                    crate::__macro_helpers::define_class::<Self>(|objc2_builder| {
                        objc2_builder.add_method(Self::new_method as FnCallback);
                    });
                }
            }

            pub fn check_all() -> Allocated<MyObj> {
                extern "C-unwind" fn local_cb(_this: &AnyObject, _cmd: Sel, _a: u32) {}
                let f: extern "C-unwind" fn(_, _, _) -> _ = local_cb;
                let _e = register_cb(f);
                assert!(<Align16 as Log2Alignment>::LOG2_ALIGNMENT == 0);
                let _bf = Encoding::BitField(4, Some(&(0, Encoding::Bool)));
                MyObj::alloc()
            }
            """.trimIndent()

        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to libRs,
                    "/crate/src/top_level_traits.rs" to topLevelTraitsRs,
                    "/crate/src/encode.rs" to encodeRs,
                    "/crate/src/runtime.rs" to runtimeRs,
                    "/crate/src/__macro_helpers/mod.rs" to macroHelpersModRs,
                    "/crate/src/__macro_helpers/define_class.rs" to defineClassRs,
                    "/crate/src/__macro_helpers/method_family.rs" to methodFamilyRs,
                    "/crate/src/__macro_helpers/convert.rs" to convertRs,
                    "/crate/src/caller.rs" to callerRs,
                ),
            )
        val topTraitsKt =
            out["/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/topleveltraits/TopLevelTraits.kt"]
        val callerKt = out["/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/caller/Caller.kt"]
        assertNotNull(topTraitsKt, out.keys.toString())
        assertNotNull(callerKt, out.keys.toString())

        assertContains(topTraitsKt, "fun <T> anyThreadAlloc(clsTFn: () -> AnyClass): Allocated<T>")
        assertContains(callerKt, "import io.github.kotlinmania.sample.macrohelpers.defineclass.addMethod")
        assertContains(callerKt, "import io.github.kotlinmania.sample.macrohelpers.defineclass.messageReceiveRetainedIntoReturnInitFamily")
        assertContains(callerKt, "import io.github.kotlinmania.sample.macrohelpers.defineclass.messageReceiveRetainedIntoReturnNewFamily")
        assertContains(callerKt, "import io.github.kotlinmania.sample.topleveltraits.anyThreadAlloc")
        assertContains(callerKt, "val objc2Result: Retained<MyObj>? = null")
        assertContains(callerKt, "messageReceiveRetainedIntoReturnInitFamily(objc2Result)")
        assertContains(callerKt, "messageReceiveRetainedIntoReturnNewFamily(objc2Result)")
        assertContains(callerKt, "public open fun retPtr(cmd: Sel): MutPtr")
        assertFalse(callerKt.contains("MutPtr<T>"))
        assertContains(callerKt, "objcMsgSend<Int>(obj, \"boolAndError:error:\", false)")
        assertContains(callerKt, "objcMsgSendSuperUnit(obj, superCls, \"release\")")
        assertContains(callerKt, "MyObj.dropFlagOffset()")
        assertContains(callerKt, "MyObj.ivarsOffset()")
        assertContains(callerKt, "NSObject.cls()")
        assertFalse(callerKt.contains("this.dropFlagOffset()"))
        assertContains(callerKt, "MyObj::newMethod")
        assertFalse(callerKt.contains("it.newMethod()"))
        assertContains(callerKt, "UInt.ENCODING")
        assertContains(callerKt, "== 0u.toUByte()")
        assertContains(callerKt, "Pair(0uL, Encoding.Bool)")
        assertContains(callerKt, "anyThreadAlloc<MyObj>({ MyObj.cls() })")
    }
}
