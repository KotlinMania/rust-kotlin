package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class Batch2beObjc2BatchMTest {
    private fun runSampleKmpProject(
        files: Map<String, String>,
        externalMetadata: Map<String, String> = emptyMap(),
    ): Map<String, String> =
        runSplitCrateCommand(
            args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", "/crate/src"),
            sources = files,
            dirRoot = "/crate/src",
            metadataStripPrefix = "/crate/src/",
            initialExistingFiles =
                mapOf("/crate/out/build.gradle.kts" to "kotlin {}") + externalMetadata,
            rustKotlinProperties =
                RustKotlinProperties(
                    projectNamespace = "io.github.kotlinmania.sample",
                    crateNamespaces =
                        mapOf(
                            "core" to "io.github.kotlinmania.rustlang.core",
                            "alloc" to "io.github.kotlinmania.rustlang.alloc",
                            "std" to "io.github.kotlinmania.rustlang.std",
                            "ext_enc" to "io.github.kotlinmania.extenc",
                        ),
                ),
        )

    @Test
    fun m1MessageReceiverAndFourTupleEncodeArguments() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        pub mod encode;
                        pub mod runtime;
                        """.trimIndent(),
                    "/crate/src/encode.rs" to
                        """
                        pub trait Encode {
                            const ENCODING: u8 = 0;
                        }

                        pub trait EncodeArguments {
                            fn __invoke<R>(msg_send_fn: i32, receiver: *mut i32, sel: i32, args: Self) -> R;
                        }

                        impl EncodeArguments for () {
                            fn __invoke<R>(_msg_send_fn: i32, _receiver: *mut i32, _sel: i32, _args: Self) -> R {
                                loop {}
                            }
                        }

                        impl<A: Encode, B: Encode, C: Encode, D: Encode> EncodeArguments for (A, B, C, D) {
                            fn __invoke<R>(_msg_send_fn: i32, _receiver: *mut i32, _sel: i32, _args: Self) -> R {
                                loop {}
                            }
                        }

                        impl Encode for i32 {}
                        """.trimIndent(),
                    "/crate/src/runtime.rs" to
                        """
                        use crate::encode::EncodeArguments;
                        use core::ops::Deref;

                        pub struct AnyObject;
                        pub struct AnyClass;
                        pub struct Sel;
                        pub struct Retained<T>(*mut T);

                        pub trait Message {}

                        impl Message for AnyObject {}
                        impl<T> Deref for Retained<T> {
                            type Target = T;
                            fn deref(&self) -> &T { loop {} }
                        }

                        pub trait MessageReceiver {
                            unsafe fn send_message<A: EncodeArguments, R>(self, sel: i32, args: A) -> R;
                        }

                        impl<T: Message> MessageReceiver for &T {
                            unsafe fn send_message<A: EncodeArguments, R>(self, sel: i32, args: A) -> R {
                                A::__invoke(0, core::ptr::null_mut(), sel, args)
                            }
                        }

                        impl MessageReceiver for &mut AnyObject {
                            unsafe fn send_message<A: EncodeArguments, R>(self, sel: i32, args: A) -> R {
                                A::__invoke(0, core::ptr::null_mut(), sel, args)
                            }
                        }

                        pub struct CustomObject;
                        impl Message for CustomObject {}

                        pub fn call_tuple(obj: Retained<CustomObject>, sel: i32) -> i32 {
                            unsafe { MessageReceiver::send_message(&*obj, sel, (1i32, 2i32, 3i32, 4i32)) }
                        }
                        """.trimIndent(),
                ),
            )
        val runtimeKt = out.entries.firstOrNull { it.key.endsWith("Runtime.kt") }?.value
        assertNotNull(runtimeKt, out.keys.toString())
        assertContains(runtimeKt, "fun <T : Message, A, R> T.sendMessage(")
        assertContains(runtimeKt, "encodeArgumentsInvokeABCD<Int, Int, Int, Int, Int>")
        assertContains(runtimeKt, "obj.deref().sendMessage(")
    }

    @Test
    fun m2StandaloneFromIntoPenultTurbofishAsRefAndDirectRetain() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        pub mod rc;
                        pub mod runtime;
                        pub mod test_file;
                        """.trimIndent(),
                    "/crate/src/rc.rs" to
                        """
                        use core::ops::Deref;

                        pub trait Message {}
                        pub trait ClassType {
                            fn as_super(&self) -> &AnyObject;
                        }
                        pub trait AsRef<T> {
                            fn as_ref(&self) -> &T;
                        }

                        pub struct AnyObject;
                        pub struct NSObject;
                        pub struct ProtocolObject<P: ?Sized>(core::marker::PhantomData<P>);
                        pub struct Retained<T>(*mut T);

                        impl Message for AnyObject {}
                        impl Message for NSObject {}
                        impl<P: ?Sized> Message for ProtocolObject<P> {}
                        impl<T> Retained<T> {
                            pub fn retain(&self) -> Self { loop {} }
                            pub fn cast_unchecked<U>(_obj: Self) -> Retained<U> { loop {} }
                        }
                        impl<T> Deref for Retained<T> {
                            type Target = T;
                            fn deref(&self) -> &T { loop {} }
                        }
                        impl ClassType for NSObject {
                            fn as_super(&self) -> &AnyObject { loop {} }
                        }
                        impl<P: ?Sized> ProtocolObject<P> {
                            pub fn from_retained<T: Message>(obj: Retained<T>) -> Retained<Self> {
                                Retained::cast_unchecked(obj)
                            }
                        }
                        impl<T: AsRef<U>, U: Message> From<T> for Retained<U> {
                            fn from(obj: T) -> Self {
                                obj.as_ref().retain()
                            }
                        }
                        impl<T: ClassType> From<Retained<T>> for Retained<AnyObject> {
                            fn from(obj: Retained<T>) -> Self {
                                Retained::cast_unchecked(obj)
                            }
                        }
                        impl<P: ?Sized> From<Retained<ProtocolObject<P>>> for Retained<AnyObject> {
                            fn from(obj: Retained<ProtocolObject<P>>) -> Self {
                                Retained::cast_unchecked(obj)
                            }
                        }
                        pub trait NSObjectProtocol {}
                        impl NSObject {
                            pub fn new() -> Retained<Self> { loop {} }
                            pub fn cls() -> &'static AnyClass { loop {} }
                        }
                        pub struct AnyClass;
                        impl AnyClass {
                            pub fn as_ref_any_object(&self) -> &AnyObject { loop {} }
                        }
                        impl AsRef<AnyObject> for AnyClass {
                            fn as_ref(&self) -> &AnyObject { self.as_ref_any_object() }
                        }
                        impl AsRef<ProtocolObject<dyn NSObjectProtocol>> for AnyClass {
                            fn as_ref(&self) -> &ProtocolObject<dyn NSObjectProtocol> { loop {} }
                        }
                        """.trimIndent(),
                    "/crate/src/runtime.rs" to
                        """
                        use crate::rc::{NSObject, Retained};
                        pub struct Subclass;
                        impl DerefWrap for Subclass {}
                        pub trait DerefWrap {}
                        impl core::ops::Deref for Subclass {
                            type Target = NSObject;
                            fn deref(&self) -> &NSObject { loop {} }
                        }
                        impl Subclass {
                            pub fn retain(&self) -> Retained<Self> { loop {} }
                        }
                        pub fn direct_retain(this_ref: &Subclass) -> Retained<Subclass> {
                            this_ref.retain()
                        }
                        """.trimIndent(),
                    "/crate/src/test_file.rs" to
                        """
                        use crate::rc::{AnyObject, NSObject, NSObjectProtocol, ProtocolObject, Retained};
                        pub fn check_conversions() {
                            let obj1 = NSObject::new();
                            let _: Retained<AnyObject> = obj1.into();
                            let p = ProtocolObject::<dyn NSObjectProtocol>::from_retained(NSObject::new());
                            let _: Retained<AnyObject> = p.into();
                            let cls = NSObject::cls();
                            let _: &AnyObject = cls.as_ref();
                        }
                        """.trimIndent(),
                ),
            )
        val testKt = out.entries.firstOrNull { it.key.endsWith("TestFile.kt") }?.value
        val runtimeKt = out.entries.firstOrNull { it.key.endsWith("Runtime.kt") }?.value
        assertNotNull(testKt, out.keys.toString())
        assertNotNull(runtimeKt, out.keys.toString())
        assertContains(testKt, "fromRetainedAnyObject(obj1)")
        assertContains(testKt, "ProtocolObject.fromRetained<NSObjectProtocol, _>(NSObject.new())")
        assertContains(testKt, "fromRetainedAnyObjectRetainedProtocolObjectP(p)")
        assertContains(testKt, "cls.asRefAnyObject()")
        assertContains(runtimeKt, "= thisRef.retain()")
        assertFalse(runtimeKt.contains("thisRef.deref().retain()"), runtimeKt)
    }

    @Test
    fun m3MsgSendBlockTailAndBareAssocIvarsResolution() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        pub mod test_file;
                        """.trimIndent(),
                    "/crate/src/test_file.rs" to
                        """
                        use core::cell::Cell;
                        use core::ops::Deref;

                        pub struct Retained<T>(*mut T);
                        impl<T> Deref for Retained<T> {
                            type Target = T;
                            fn deref(&self) -> &T { loop {} }
                        }

                        pub trait ConvertArgument {
                            type Inner;
                            type WritebackOnDrop;
                            fn into_argument(self) -> (Self::Inner, Self::WritebackOnDrop);
                        }

                        impl<T> ConvertArgument for T {
                            type Inner = T;
                            type WritebackOnDrop = ();
                            fn into_argument(self) -> (Self::Inner, Self::WritebackOnDrop) {
                                (self, ())
                            }
                        }

                        pub trait DefinedClass {
                            type Ivars;
                            fn ivars(&self) -> &Self::Ivars;
                        }

                        pub struct RcIvar;
                        impl DefinedClass for RcIvar {
                            type Ivars = Cell<Option<Retained<RcIvar>>>;
                            fn ivars(&self) -> &Self::Ivars { loop {} }
                        }

                        pub fn read_ivar(obj1: &Retained<RcIvar>) -> Option<Retained<RcIvar>> {
                            unsafe { (*obj1.ivars().as_ptr()).clone() }
                        }
                        """.trimIndent(),
                ),
            )
        val testKt = out.entries.firstOrNull { it.key.endsWith("TestFile.kt") }?.value
        assertNotNull(testKt, out.keys.toString())
        assertContains(testKt, ".ivars().asPtr()).get()")
        assertContains(testKt, "fun intoArgument(): Pair<Inner, WritebackOnDrop>")
    }

    @Test
    fun m4ModTestsOptionRetainedAsPtrTurbofishDerefAndHash() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        pub mod rc;
                        pub mod test_file;
                        """.trimIndent(),
                    "/crate/src/rc.rs" to
                        """
                        use core::hash::{Hash, Hasher};
                        use core::ops::Deref;

                        pub struct Retained<T>(*mut T);
                        impl<T> Retained<T> {
                            pub fn as_ptr(_this: &Self) -> *const T { loop {} }
                            pub fn from_raw(_ptr: *mut T) -> Option<Retained<T>> { loop {} }
                        }
                        impl<T> Deref for Retained<T> {
                            type Target = T;
                            fn deref(&self) -> &T { loop {} }
                        }
                        impl<T: Hash> Hash for Retained<T> {
                            fn hash<H: Hasher>(&self, state: &mut H) {
                                (**self).hash(state);
                            }
                        }

                        pub struct NSObject;
                        impl NSObject {
                            pub fn new() -> Retained<Self> { loop {} }
                            pub fn hash(&self) -> usize { 42 }
                        }
                        """.trimIndent(),
                    "/crate/src/test_file.rs" to
                        """
                        use crate::rc::{NSObject, Retained};
                        use core::hash::{Hash, Hasher};

                        pub struct FakeSubclass;
                        impl core::ops::Deref for FakeSubclass {
                            type Target = NSObject;
                            fn deref(&self) -> &NSObject { loop {} }
                        }
                        impl FakeSubclass {
                            pub fn new() -> Retained<Self> { loop {} }
                        }

                        pub fn use_hash<H: Hasher>(int_val: i32, hasher: &mut H, obj: Retained<NSObject>, foo: NSObject) {
                            int_val.hash(hasher);
                            let _ = obj.hash();
                            <_ as Hash>::hash(&foo, hasher);
                            let _ = Retained::from_raw(Retained::as_ptr(&obj).cast_mut());
                        }

                        pub fn test_turbofish() {
                            fn impls_borrow<T, U>(_: &T) {}
                            let obj = FakeSubclass::new();
                            impls_borrow::<FakeSubclass, FakeSubclass>(&obj);
                        }

                        #[cfg(test)]
                        mod tests {
                            use super::*;

                            fn will_panic(param: Option<&mut Option<Retained<NSObject>>>, panic_after: bool) {
                                let _ = (param, panic_after);
                            }

                            #[test]
                            fn test_writeback_option() {
                                will_panic(None, false);
                                let mut p: Option<Retained<NSObject>> = None;
                                will_panic(Some(&mut p), true);
                            }
                        }
                        """.trimIndent(),
                ),
            )
        val testKt = out.entries.firstOrNull { it.key.endsWith("TestFile.kt") }?.value
        val inlineTestKt = out.entries.firstOrNull { it.key.endsWith("TestFileInlineTests.kt") }?.value
        assertNotNull(testKt, out.keys.toString())
        assertNotNull(inlineTestKt, out.keys.toString())
        assertContains(testKt, "io.github.kotlinmania.rustlang.core.hash.hash")
        assertContains(testKt, "obj.deref().hash()")
        assertContains(testKt, "foo.hash(hasher)")
        assertContains(testKt, "implsBorrow<FakeSubclass, FakeSubclass>(obj.deref())")
        assertContains(testKt, "Retained.fromRaw<NSObject>(Retained.asPtr(obj).castMut())")
        assertFalse(testKt.contains("rc.hash\n"), testKt)
        assertContains(inlineTestKt, "willPanic(Option.None<Retained<NSObject>?>(), false)")
        assertContains(inlineTestKt, "Option.Some<Retained<NSObject>?>(")
    }

    @Test
    fun m5WriteNativeTypedLiteralAndIvarLoadPtrDeref() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        pub mod test_file;
                        """.trimIndent(),
                    "/crate/src/test_file.rs" to
                        """
                        pub struct Ivar;
                        pub struct AnyObject;
                        impl Ivar {
                            pub unsafe fn load<T>(&self, _obj: &AnyObject) -> &T { loop {} }
                        }

                        pub unsafe fn write_u32(ptr: *mut u32) {
                            *ptr = 4;
                        }

                        pub unsafe fn load_ptr(ivar: &Ivar, obj: &AnyObject) {
                            let ptr = *ivar.load::<*const AnyObject>(obj);
                            assert!(ptr.is_null());
                        }
                        """.trimIndent(),
                ),
            )
        val testKt = out.entries.firstOrNull { it.key.endsWith("TestFile.kt") }?.value
        assertNotNull(testKt, out.keys.toString())
        assertContains(testKt, ".writeNative((ptr1).rawAddress, 4u)")
        assertContains(testKt, "val ptr = ivar.load<ConstPtr>(obj)")
        assertFalse(testKt.contains("typeLayout()).readNative"), testKt)
    }
}
