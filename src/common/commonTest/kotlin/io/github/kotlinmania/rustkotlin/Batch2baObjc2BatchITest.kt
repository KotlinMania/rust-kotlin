package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class Batch2baObjc2BatchITest {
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
    fun batchIEncodeConstsWeakInlineProtocolTypeAndTestObjectFixesLowerCleanly() {
        val libRs =
            """
            pub mod top_level_traits;
            pub mod encode;
            pub mod runtime;
            pub mod define_class;
            pub mod define;
            pub mod retained;
            pub mod weak;
            pub mod test_object;
            """.trimIndent()
        val topLevelTraitsRs =
            """
            pub unsafe trait Message {}
            pub unsafe trait ProtocolType {
                const NAME: &'static str;
                const __INNER: ();
                fn protocol() -> Option<u32> { Some(1) }
            }
            """.trimIndent()
        val encodeRs =
            """
            use core::cell::{Cell, UnsafeCell};
            use core::ffi::c_void;
            use core::mem::{ManuallyDrop, MaybeUninit};
            use core::num::Wrapping;
            use core::sync::atomic::AtomicPtr;

            #[derive(Clone, Copy, PartialEq, Eq)]
            pub enum Encoding {
                Char,
                UChar,
                Short,
                Int,
                UInt,
                ULongLong,
                Void,
                String,
                Object,
                Class,
                Sel,
                Unknown,
                Pointer(&'static Encoding),
                Atomic(&'static Encoding),
                Array(u64, &'static Encoding),
            }

            pub unsafe trait Encode {
                const ENCODING: Encoding;
            }
            pub unsafe trait RefEncode {
                const ENCODING_REF: Encoding;
            }
            pub unsafe trait EncodeReturn {
                const ENCODING_RETURN: Encoding;
            }
            pub unsafe trait EncodeArgument {
                const ENCODING_ARGUMENT: Encoding;
            }
            pub unsafe trait EncodeArguments {
                const ENCODINGS: &'static [Encoding];
            }

            unsafe impl Encode for i8 {
                const ENCODING: Encoding = Encoding::Char;
            }
            unsafe impl Encode for u8 {
                const ENCODING: Encoding = Encoding::UChar;
            }
            unsafe impl Encode for u32 {
                const ENCODING: Encoding = Encoding::UInt;
            }
            unsafe impl Encode for u64 {
                const ENCODING: Encoding = Encoding::ULongLong;
            }
            unsafe impl RefEncode for i8 {
                const ENCODING_REF: Encoding = Encoding::String;
            }
            unsafe impl RefEncode for u8 {
                const ENCODING_REF: Encoding = Encoding::String;
            }
            unsafe impl RefEncode for i32 {
                const ENCODING_REF: Encoding = Encoding::Pointer(&Encoding::Int);
            }
            unsafe impl EncodeReturn for () {
                const ENCODING_RETURN: Encoding = Encoding::Void;
            }
            unsafe impl<T: Encode> EncodeReturn for T {
                const ENCODING_RETURN: Encoding = T::ENCODING;
            }
            unsafe impl<T: Encode> EncodeArgument for T {
                const ENCODING_ARGUMENT: Encoding = T::ENCODING;
            }
            unsafe impl EncodeArguments for () {
                const ENCODINGS: &'static [Encoding] = &[];
            }

            #[cfg(test)]
            mod tests {
                use super::*;

                #[test]
                fn encode_qself_variants() {
                    assert_eq!(<*const *const i8>::ENCODING, Encoding::Pointer(&Encoding::String));
                    assert_eq!(<*const c_void>::ENCODING, Encoding::Pointer(&Encoding::Void));
                    assert_eq!(<&*const c_void>::ENCODING, Encoding::Pointer(&Encoding::Pointer(&Encoding::Void)));
                    assert_eq!(AtomicPtr::<i32>::ENCODING, Encoding::Atomic(&Encoding::Pointer(&Encoding::Int)));
                    assert_eq!(<AtomicPtr<c_void>>::ENCODING, Encoding::Atomic(&Encoding::Pointer(&Encoding::Void)));
                    assert_eq!(<ManuallyDrop<Option<&u8>>>::ENCODING, u8::ENCODING_REF);
                    assert_eq!(<&ManuallyDrop<Option<&u8>>>::ENCODING, <&&u8>::ENCODING);
                    assert_eq!(<UnsafeCell<u8>>::ENCODING, u8::ENCODING);
                    assert_eq!(<Cell<u8>>::ENCODING, u8::ENCODING);
                    assert_eq!(<MaybeUninit<u8>>::ENCODING, u8::ENCODING);
                    assert_eq!(<Wrapping<u8>>::ENCODING, u8::ENCODING);
                    assert_eq!(<extern "C" fn()>::ENCODING, Encoding::Pointer(&Encoding::Unknown));
                    assert_eq!(<crate::runtime::Imp>::ENCODING, Encoding::Pointer(&Encoding::Unknown));
                    assert_eq!(<()>::ENCODING_RETURN, Encoding::Void);
                    let _ = <()>::ENCODINGS;
                    assert_eq!(<(i8,)>::ENCODINGS, &[i8::ENCODING]);
                    assert_eq!(<(i8, u32)>::ENCODINGS, &[i8::ENCODING, u32::ENCODING]);
                    assert_eq!(<[u64; 2]>::ENCODING, Encoding::Array(2, &Encoding::ULongLong));
                    assert_eq!(1 == 1, 2 == 2);
                    assert_eq!(<()>::ENCODINGS.len(), 0);
                }
            }
            """.trimIndent()
        val runtimeRs =
            """
            use crate::encode::{Encoding, RefEncode};
            use crate::top_level_traits::{Message, ProtocolType};

            pub type Imp = unsafe extern "C-unwind" fn();
            pub struct Sel;
            pub struct NSObject;
            pub struct NSZone;
            unsafe impl Message for NSObject {}
            impl RefEncode for NSZone {
                const ENCODING_REF: Encoding = Encoding::Void;
            }
            impl RefEncode for NSObject {
                const ENCODING_REF: Encoding = Encoding::Object;
            }
            impl NSObject {
                pub fn new() -> crate::retained::Retained<NSObject> { loop {} }
                pub fn retain(&self) -> crate::retained::Retained<NSObject> { loop {} }
            }
            pub trait NSObjectProtocol {
                fn is_equal(&self) -> bool { true }
            }
            unsafe impl ProtocolType for dyn NSObjectProtocol {
                const NAME: &'static str = "NSObject";
                const __INNER: () = ();
            }
            pub struct ProtocolObject<P: ?Sized>(pub core::marker::PhantomData<P>);
            impl<P: ?Sized> ProtocolObject<P> {
                pub fn from_ref<T>(_obj: &T) -> &Self { loop {} }
            }

            #[cfg(test)]
            mod tests {
                use super::*;

                #[test]
                fn test_imp_encoding_and_protocol() {
                    let e = Imp::ENCODING;
                    assert!(e == e);
                    let p = NSObjectProtocol::protocol();
                    assert!(p.is_some());
                    let obj = NSObject::new();
                    let _: &ProtocolObject<dyn NSObjectProtocol> = ProtocolObject::from_ref(&obj);
                }
            }
            """.trimIndent()
        val defineClassRs =
            """
            use crate::encode::Encode;
            use crate::retained::Retained;
            use crate::top_level_traits::Message;

            #[derive(Clone, Copy)]
            pub struct RetainedReturnValue;
            impl Encode for RetainedReturnValue {
                const ENCODING: Encoding = crate::encode::Encoding::Object;
            }
            pub trait ConvertArgument {
                type __Inner;
                fn __from_defined_param(inner: Self::__Inner) -> Self;
            }
            impl<T> ConvertArgument for T {
                type __Inner = Self;
                fn __from_defined_param(inner: Self::__Inner) -> Self {
                    inner
                }
            }
            pub trait ConvertReturn {
                type __Inner;
            }
            impl<T> ConvertReturn for *mut T {
                type __Inner = Self;
            }
            pub trait MaybeOptionRetained {
                fn autorelease_return(self) -> u32;
            }
            impl<T: Message> MaybeOptionRetained for Retained<T> {
                fn autorelease_return(self) -> u32 { 1 }
            }
            impl<T: Message> MaybeOptionRetained for Option<Retained<T>> {
                fn autorelease_return(self) -> u32 { 0 }
            }
            pub struct NoneFamily;
            pub trait MessageReceiveRetained<Receiver, Ret> {
                fn into_return(obj: Ret) -> u32;
            }
            impl<Receiver, Ret: MaybeOptionRetained> MessageReceiveRetained<Receiver, Ret> for NoneFamily {
                fn into_return(obj: Ret) -> u32 { obj.autorelease_return() }
            }
            """.trimIndent()
        val defineRs =
            """
            use crate::encode::{Encode, EncodeArguments};
            use crate::runtime::{Imp, Sel};

            pub trait MethodImplementation {
                type Arguments: EncodeArguments;
                type Return: Encode;
                fn __imp(self) -> Imp;
            }
            impl<T, R: Encode> MethodImplementation for extern "C" fn(T, Sel) -> R {
                type Arguments = ();
                type Return = R;
                fn __imp(self) -> Imp { loop {} }
            }
            impl<T, R: Encode, A: Encode> MethodImplementation for extern "C" fn(T, Sel, A) -> R {
                type Arguments = (A,);
                type Return = R;
                fn __imp(self) -> Imp { loop {} }
            }

            pub struct ClassBuilder;
            impl ClassBuilder {
                pub fn add_class_method<F>(&mut self, _sel: Sel, func: F)
                where
                    F: MethodImplementation,
                {
                    let _ = (F::Arguments::ENCODINGS, F::Return::ENCODING, func.__imp());
                }
            }
            """.trimIndent()
        val retainedRs =
            """
            use core::ops::Deref;
            pub struct Retained<T>(pub core::marker::PhantomData<T>);
            impl<T> Deref for Retained<T> {
                type Target = T;
                fn deref(&self) -> &T { loop {} }
            }
            impl<T> Retained<T> {
                pub fn autorelease_ptr(_this: Self) -> *mut T { loop {} }
            }
            """.trimIndent()
        val weakRs =
            """
            use crate::retained::Retained;
            use crate::top_level_traits::Message;

            pub struct Weak<T>(pub core::marker::PhantomData<T>);
            impl<T> Weak<T> {
                pub fn load(&self) -> Option<Retained<T>> { None }
            }
            impl<T: Message> Default for Weak<T> {
                fn default() -> Self { loop {} }
            }
            impl<T: Message> From<&Retained<T>> for Weak<T> {
                fn from(_obj: &Retained<T>) -> Self { loop {} }
            }

            #[cfg(test)]
            mod tests {
                use super::*;
                use crate::test_object::RcObj;

                #[test]
                fn test_weak_inline() {
                    let obj = RcObj::new();
                    let w = Weak::from(&obj);
                    let _ = w.load();
                    let _d: Weak<RcObj> = Weak::default();
                }
            }
            """.trimIndent()
        val testObjectRs =
            """
            use crate::define::ClassBuilder;
            use crate::define_class::{ConvertArgument, ConvertReturn, NoneFamily, MessageReceiveRetained};
            use crate::encode::{Encoding, RefEncode};
            use crate::retained::Retained;
            use crate::runtime::{NSObject, NSZone, Sel};
            use crate::top_level_traits::Message;

            pub struct RcObj {
                pub superclass: NSObject,
            }
            unsafe impl Message for RcObj {}
            impl RefEncode for RcObj {
                const ENCODING_REF: Encoding = Encoding::Object;
            }
            pub trait ObjBase {
                fn retain(&self) -> Retained<Self> where Self: Sized { loop {} }
            }
            impl ObjBase for RcObj {}
            impl RcObj {
                pub fn new() -> Retained<Self> { loop {} }
                extern "C" fn alloc(_cls: &NSObject, _cmd: Sel) -> <*mut Self as ConvertReturn>::__Inner { loop {} }
                extern "C" fn alloc_zone(_cls: &NSObject, _cmd: Sel, _z: <*const NSZone as ConvertArgument>::__Inner) -> <*mut Self as ConvertReturn>::__Inner { loop {} }
                extern "C" fn retain(&self, _cmd: Sel) -> *mut Self { loop {} }
                extern "C" fn err_method(
                    &self,
                    _cmd: Sel,
                    err: <Option<&mut *mut RcObj> as ConvertArgument>::__Inner,
                ) -> u32 {
                    let err1 = err;
                    let err2 = <Option<&mut *mut RcObj> as ConvertArgument>::__from_defined_param(err1);
                    if let Some(err3) = err2 {
                        *err3 = Retained::autorelease_ptr(RcObj::new());
                    }
                    let objc2_result = if true { None } else { Some(RcObj::new()) };
                    <NoneFamily as MessageReceiveRetained<*const RcObj, Option<Retained<RcObj>>>>::into_return(objc2_result)
                }
            }
            pub fn register_methods(b: &mut ClassBuilder) {
                b.add_class_method(Sel, RcObj::alloc as extern "C" fn(_, _) -> _);
                b.add_class_method(Sel, RcObj::alloc_zone as extern "C" fn(_, _, _) -> _);
                b.add_class_method(Sel, RcObj::err_method as extern "C" fn(_, _, _) -> _);
            }
            """.trimIndent()

        val generated =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to libRs,
                    "/crate/src/top_level_traits.rs" to topLevelTraitsRs,
                    "/crate/src/encode.rs" to encodeRs,
                    "/crate/src/runtime.rs" to runtimeRs,
                    "/crate/src/define_class.rs" to defineClassRs,
                    "/crate/src/define.rs" to defineRs,
                    "/crate/src/retained.rs" to retainedRs,
                    "/crate/src/weak.rs" to weakRs,
                    "/crate/src/test_object.rs" to testObjectRs,
                ),
            )

        val encodeTestsKt = generated.entries.firstOrNull { it.key.endsWith("EncodeInlineTests.kt") }?.value
        assertNotNull(encodeTestsKt, "Expected EncodeInlineTests.kt")
        assertContains(encodeTestsKt, "Encoding.Pointer(Byte.ENCODING_REF)")
        assertContains(encodeTestsKt, "Encoding.Pointer(Encoding.Void)")
        assertContains(encodeTestsKt, "Encoding.Pointer(Encoding.Pointer(Encoding.Void))")
        assertContains(encodeTestsKt, "Encoding.Atomic(Int.ENCODING_REF)")
        assertContains(encodeTestsKt, "Encoding.Atomic(Encoding.Pointer(Encoding.Void))")
        assertContains(encodeTestsKt, "UByte.ENCODING_REF")
        assertContains(encodeTestsKt, "Encoding.Pointer(UByte.ENCODING_REF)")
        assertContains(encodeTestsKt, "UByte.ENCODING")
        assertContains(encodeTestsKt, "Encoding.Pointer(Encoding.Unknown)")
        assertContains(encodeTestsKt, "Unit.ENCODING_RETURN")
        assertContains(encodeTestsKt, "Unit.ENCODINGS")
        assertContains(encodeTestsKt, "listOf(Byte.ENCODING)")
        assertContains(encodeTestsKt, "listOf(Byte.ENCODING, UInt.ENCODING)")
        assertContains(encodeTestsKt, "Encoding.Array(2uL, ULong.ENCODING)")
        assertContains(encodeTestsKt, "check((1 == 1) == (2 == 2))")

        val runtimeKt = generated.entries.firstOrNull { it.key.endsWith("Runtime.kt") }?.value
        assertNotNull(runtimeKt, "Expected Runtime.kt")
        assertContains(runtimeKt, "public companion object : ProtocolType")
        assertContains(runtimeKt, "public override val NAME: String = \"NSObject\"")
        assertContains(runtimeKt, "public override val INNER: Unit = Unit")

        val runtimeTestsKt = generated.entries.firstOrNull { it.key.endsWith("RuntimeInlineTests.kt") }?.value
        assertNotNull(runtimeTestsKt, "Expected RuntimeInlineTests.kt")
        assertContains(runtimeTestsKt, "Encoding.Pointer(Encoding.Unknown)")
        assertContains(runtimeTestsKt, "NSObjectProtocol.protocol()")
        assertContains(runtimeTestsKt, "run<ProtocolObject<NSObjectProtocol>>")

        val weakTestsKt = generated.entries.firstOrNull { it.key.endsWith("WeakInlineTests.kt") }?.value
        assertNotNull(weakTestsKt, "Expected WeakInlineTests.kt")
        assertContains(weakTestsKt, "fromWeakT(obj)")
        assertContains(weakTestsKt, "defaultWeakT()")

        val testObjKt = generated.entries.firstOrNull { it.key.endsWith("TestObject.kt") }?.value
        assertNotNull(testObjKt, "Expected TestObject.kt")
        assertContains(testObjKt, "RcObj.ENCODING_REF")
        assertContains(testObjKt, "NSZone.ENCODING_REF")
        assertContains(testObjKt, "Encoding.Pointer(RcObj.ENCODING_REF)")
        assertContains(testObjKt, "public open fun retain(cmd: Sel): MutPtr")
        assertFalse(testObjKt.contains("override fun retain(cmd: Sel)"), "Arity mismatch must not emit override: $testObjKt")
        assertContains(testObjKt, "(err3).write(Retained.autoreleasePtr(RcObj.new()))")
        assertFalse(testObjKt.contains("RcObj.new().deref()"), "Must not deref Retained arg: $testObjKt")
        assertContains(testObjKt, "wArg0.autoreleaseReturnNullable()")
    }
}
