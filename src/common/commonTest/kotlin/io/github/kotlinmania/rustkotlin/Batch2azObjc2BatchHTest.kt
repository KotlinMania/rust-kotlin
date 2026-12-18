package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class Batch2azObjc2BatchHTest {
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
    fun batchHFnPtrCastWitnessesHashInHashCodeDeriveDefaultRetainedPointeeAndWeakRouting() {
        val libRs =
            """
            pub mod encode;
            pub mod runtime;
            pub mod define_class;
            pub mod define;
            pub mod retained;
            pub mod weak;
            pub mod test_object;
            """.trimIndent()
        val encodeRs =
            """
            #[derive(Clone, Copy, PartialEq, Eq)]
            pub enum Encoding {
                Short,
                Void,
                Object,
                Class,
                Sel,
                Unknown,
                Pointer(&'static Encoding),
            }

            pub trait Encode {
                const ENCODING: Encoding;
            }
            pub trait RefEncode {
                const ENCODING_REF: Encoding;
            }
            pub trait EncodeReturn {
                const ENCODING_RETURN: Encoding;
            }
            pub trait EncodeArguments {
                const ENCODINGS: &'static [Encoding];
            }

            impl Encode for i16 {
                const ENCODING: Encoding = Encoding::Short;
            }
            impl<T: ?Sized + RefEncode> RefEncode for *mut T {
                const ENCODING_REF: Encoding = Encoding::Pointer(&T::ENCODING_REF);
            }
            impl<T: Encode> EncodeReturn for T {
                const ENCODING_RETURN: Encoding = T::ENCODING;
            }
            impl EncodeReturn for () {
                const ENCODING_RETURN: Encoding = Encoding::Void;
            }
            impl EncodeArguments for () {
                const ENCODINGS: &'static [Encoding] = &[];
            }
            impl<A: Encode> EncodeArguments for (A,) {
                const ENCODINGS: &'static [Encoding] = &[A::ENCODING];
            }
            """.trimIndent()
        val runtimeRs =
            """
            use crate::encode::{Encoding, RefEncode};

            pub type Imp = *const u8;
            pub struct Sel;
            pub struct AnyClass;
            pub struct NSObject;
            pub struct NSZone;
            pub unsafe trait Message {}
            unsafe impl Message for NSObject {}
            impl RefEncode for NSZone {
                const ENCODING_REF: Encoding = Encoding::Void;
            }
            impl RefEncode for NSObject {
                const ENCODING_REF: Encoding = Encoding::Object;
            }
            impl NSObject {
                pub fn new() -> crate::retained::Retained<NSObject> { loop {} }
                pub fn hash(&self, _state: &mut u64) {}
            }
            pub fn objc_msg_send<R>(_recv: *const u8, _sel: &str) -> R { loop {} }
            pub fn objc_msg_send_super<R>(_recv: *const u8, _sup: *const u8, _sel: &str) -> R { loop {} }
            """.trimIndent()
        val defineClassRs =
            """
            use crate::encode::{Encode, Encoding};
            use crate::retained::Retained;
            use crate::runtime::Message;

            #[derive(Clone, Copy)]
            pub struct RetainedReturnValue;
            impl Encode for RetainedReturnValue {
                const ENCODING: Encoding = Encoding::Object;
            }
            pub fn objc_sel(_name: &str) -> &'static str { "" }

            pub trait ConvertArgument {
                fn __from_defined_param(inner: Self) -> Self;
            }
            impl<T> ConvertArgument for T {
                fn __from_defined_param(inner: Self) -> Self {
                    inner
                }
            }

            pub trait MaybeOptionRetained {
                fn consumed_return(self) -> u32;
                fn autorelease_return(self) -> u32;
            }
            impl<T: Message> MaybeOptionRetained for Retained<T> {
                fn consumed_return(self) -> u32 { 1 }
                fn autorelease_return(self) -> u32 { 1 }
            }
            impl<T: Message> MaybeOptionRetained for Option<Retained<T>> {
                fn consumed_return(self) -> u32 { 0 }
                fn autorelease_return(self) -> u32 { 0 }
            }
            pub struct InitFamily;
            pub struct NoneFamily;
            pub trait MessageReceiveRetained<Receiver, Ret> {
                fn into_return(obj: Ret) -> u32;
            }
            impl<Receiver, Ret: MaybeOptionRetained> MessageReceiveRetained<Receiver, Ret> for InitFamily {
                fn into_return(obj: Ret) -> u32 { obj.consumed_return() }
            }
            impl<Receiver, Ret: MaybeOptionRetained> MessageReceiveRetained<Receiver, Ret> for NoneFamily {
                fn into_return(obj: Ret) -> u32 { obj.autorelease_return() }
            }
            """.trimIndent()
        val defineRs =
            """
            use crate::encode::{EncodeArguments, EncodeReturn};
            use crate::runtime::{AnyClass, Imp, Sel};

            pub trait MethodImplementation {
                type Arguments: EncodeArguments;
                type Return: EncodeReturn;
                fn __imp(self) -> Imp;
            }
            impl<T, R> MethodImplementation for extern "C" fn(T, Sel) -> R {
                type Arguments = ();
                type Return = R;
                fn __imp(self) -> Imp { core::ptr::null() }
            }
            impl<T, R, A> MethodImplementation for extern "C" fn(T, Sel, A) -> R {
                type Arguments = (A,);
                type Return = R;
                fn __imp(self) -> Imp { core::ptr::null() }
            }

            pub struct ClassBuilder;
            impl ClassBuilder {
                pub fn root<F>(func: F) -> Self
                where
                    F: MethodImplementation<Arguments = (), Return = ()>,
                {
                    let _ = (F::Arguments::ENCODINGS, F::Return::ENCODING_RETURN, func.__imp());
                    ClassBuilder
                }
                pub fn add_method<F>(&mut self, _sel: Sel, func: F)
                where
                    F: MethodImplementation,
                {
                    let _ = (F::Arguments::ENCODINGS, F::Return::ENCODING_RETURN, func.__imp());
                }
            }
            """.trimIndent()
        val retainedRs =
            """
            pub struct Retained<T>(pub core::marker::PhantomData<T>);
            impl<T> Retained<T> {
                pub fn new_instance() -> Self { loop {} }
                pub fn into_raw(_this: Self) -> *mut T { loop {} }
                pub unsafe fn from_raw(_ptr: *mut T) -> Option<Self> { None }
                pub fn autorelease_ptr(_this: Self) -> *mut T { loop {} }
                pub unsafe fn retain(_ptr: *mut T) -> Option<Self> { None }
            }
            """.trimIndent()
        val weakRs =
            """
            use crate::retained::Retained;
            use crate::runtime::Message;

            pub struct Weak<T>(pub core::marker::PhantomData<T>);
            impl<T> Weak<T> {
                pub fn load(&self) -> Option<Retained<T>> { None }
                fn from_retained(_obj: &Retained<T>) -> Self { loop {} }
            }
            impl<T: Message> Default for Weak<T> {
                fn default() -> Self { loop {} }
            }
            impl<T: Message> From<&Retained<T>> for Weak<T> {
                fn from(obj: &Retained<T>) -> Self {
                    Weak::from_retained(obj)
                }
            }
            """.trimIndent()
        val testObjectRs =
            """
            use core::hash::Hash;
            use crate::define::ClassBuilder;
            use crate::define_class::{
                ConvertArgument, InitFamily, MessageReceiveRetained, NoneFamily, RetainedReturnValue,
            };
            use crate::encode::{Encoding, RefEncode};
            use crate::retained::Retained;
            use crate::runtime::{AnyClass, Message, NSObject, NSZone, Sel, objc_msg_send_super};
            use crate::weak::Weak;

            #[derive(Default, Debug, PartialEq, Eq)]
            pub struct ThreadTestData {
                pub alloc: usize,
            }

            pub struct Foo {
                pub __superclass: NSObject,
            }
            unsafe impl Message for Foo {}
            impl RefEncode for Foo {
                const ENCODING_REF: Encoding = Encoding::Object;
            }
            impl Hash for Foo {
                fn hash<H: core::hash::Hasher>(&self, state: &mut H) {
                    Hash::hash(&self.__superclass, state);
                }
            }
            impl Foo {
                extern "C" fn init_fn() {}
                extern "C" fn error_ret(
                    _this: &Foo,
                    _cmd: Sel,
                    err: Option<&mut *mut Foo>,
                ) -> RetainedReturnValue {
                    let err = <Option<&mut *mut Foo> as ConvertArgument>::__from_defined_param(err);
                    if let Some(err) = err {
                        *err = Retained::autorelease_ptr(Self::new_obj());
                    }
                    let res = None;
                    <NoneFamily as MessageReceiveRetained<*const Foo, Option<Retained<Foo>>>>::into_return(res)
                }
                pub fn new_obj() -> Retained<Foo> { loop {} }
                pub fn cond_ret(&self, flag: bool) -> u32 {
                    let obj = flag.then(Self::new_obj);
                    <NoneFamily as MessageReceiveRetained<*const Foo, Option<Retained<Foo>>>>::into_return(obj)
                }
            }

            pub fn check_all(init_obj: &Foo, mut b: ClassBuilder) {
                extern "C" fn class_init(_cls: AnyClass, _cmd: Sel) {}
                extern "C" fn local_i16(_this: &NSObject, _cmd: Sel) -> i16 { 0 }
                let _root = ClassBuilder::root(class_init as extern "C" fn(_, _));
                b.add_method(Sel, local_i16 as extern "C" fn(_, _) -> _);
                b.add_method(Sel, Foo::error_ret as extern "C" fn(_, _, _) -> _);

                let _d = ThreadTestData::default();
                let obj = NSObject::new();
                let ptr = Retained::into_raw(obj);
                let _restored = unsafe { Retained::from_raw(ptr) };

                let _x = init_obj.cond_ret(true);

                let obj_for_weak = Foo::new_obj();
                let weak = Weak::from(&obj_for_weak);
                let _loaded = weak.load().unwrap();
                let _empty: Weak<Foo> = Weak::default();
            }
            """.trimIndent()

        val generated =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to libRs,
                    "/crate/src/encode.rs" to encodeRs,
                    "/crate/src/runtime.rs" to runtimeRs,
                    "/crate/src/define_class.rs" to defineClassRs,
                    "/crate/src/define.rs" to defineRs,
                    "/crate/src/retained.rs" to retainedRs,
                    "/crate/src/weak.rs" to weakRs,
                    "/crate/src/test_object.rs" to testObjectRs,
                ),
            )

        val testObjKt = generated.entries.firstOrNull { it.key.endsWith("TestObject.kt") }?.value
        assertNotNull(testObjKt, "Expected TestObject.kt")

        // H1: concrete FnCallback (no Any?), SAM (::invoke).imp(), and concrete Short/Encoding.Pointer encodings
        assertContains(testObjKt, "::invoke).imp()")
        assertContains(testObjKt, "Short.ENCODING")
        assertContains(testObjKt, "Encoding.Pointer(Foo.ENCODING_REF)")
        assertContains(testObjKt, "RetainedReturnValue.ENCODING")
        assertFalse(testObjKt.contains("Unit.ENCODING_RETURN, Any.ENCODING") || testObjKt.contains("Any.ENCODING"), "Should not emit Any.ENCODING: $testObjKt")

        // H2: Hash::hash UFCS inside override fun hashCode(): Int updates state
        assertContains(testObjKt, "state = 31 * state + this.superclass.hashCode()")

        // H3: #[derive(Default)] companion fun default()
        assertContains(testObjKt, "public fun default(): ThreadTestData = ThreadTestData(0u.toUsize())")

        // H4: Retained.fromRaw<NSObject>(ptr) without unbound <T>, and autoreleasePtr without .deref()
        assertContains(testObjKt, "Retained.fromRaw<NSObject>(ptr)")
        assertFalse(testObjKt.contains("Retained.fromRaw<T>"), "Should not leak unbound <T>: $testObjKt")
        assertContains(testObjKt, "Retained.autoreleasePtr(Foo.newObj())")
        assertContains(testObjKt, ".write(Retained.autoreleasePtr(Foo.newObj()))")

        // H5: Boolean.then infers Retained<Foo>? -> autoreleaseReturnNullable
        assertContains(testObjKt, "wArg0.autoreleaseReturnNullable()")

        // H6: Weak.from(&obj) routes to fromWeakT(obj) and Weak.default() routes to defaultWeakT()
        assertContains(testObjKt, "fromWeakT(objForWeak)")
        assertContains(testObjKt, "defaultWeakT()")
        assertContains(testObjKt, "weak.load()!!")
    }
}
