package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class Batch2bcObjc2BatchKTest {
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
    fun k1LiftedAssocsCrossFileMultiHopDerefAndUfcsNominalReceiver() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        pub mod ops;
                        pub mod rc;
                        pub mod test_file;
                        """.trimIndent(),
                    "/crate/src/ops.rs" to
                        """
                        pub struct NSObject;
                        impl NSObject {
                            pub fn cls(&self) -> usize { 42 }
                        }
                        """.trimIndent(),
                    "/crate/src/rc.rs" to
                        """
                        use core::ops::Deref;
                        use crate::ops::NSObject;

                        pub trait ThreadKind {}
                        pub struct AnyThread;
                        impl ThreadKind for AnyThread {}

                        pub trait ClassType {
                            type ThreadKind: ThreadKind;
                        }
                        impl ClassType for NSObject {
                            type ThreadKind = AnyThread;
                        }

                        pub struct InnerRef<T: ?Sized>(pub *const T);
                        impl<T: ?Sized> Deref for InnerRef<T> {
                            type Target = T;
                            fn deref(&self) -> &Self::Target { unimplemented!() }
                        }

                        pub struct Retained<T: ?Sized>(pub InnerRef<T>);
                        impl<T: ?Sized> Deref for Retained<T> {
                            type Target = InnerRef<T>;
                            fn deref(&self) -> &Self::Target { &self.0 }
                        }

                        impl<T: ClassType + ?Sized> Retained<T> {
                            pub fn downcast<U: ClassType>(self) -> Result<Retained<U>, Retained<T>> {
                                Err(self)
                            }
                        }
                        """.trimIndent(),
                    "/crate/src/test_file.rs" to
                        """
                        use crate::ops::NSObject;
                        use crate::rc::Retained;

                        pub fn check(obj: Retained<NSObject>, other: Retained<NSObject>) {
                            let _c = obj.cls();
                            let _d = Retained::downcast::<NSObject>(obj);
                            let _m = other.downcast::<NSObject>();
                        }
                        """.trimIndent(),
                ),
            )
        val kt = out.entries.firstOrNull { it.key.endsWith("TestFile.kt") }?.value
        assertNotNull(kt, out.keys.toString())
        assertContains(kt, "obj.deref().deref().cls()")
        assertContains(kt, "obj.downcast<")
        assertContains(kt, "other.downcast<")
        assertFalse("Retained.downcast(" in kt, kt)
    }

    @Test
    fun k2DefaultHasherCatchUnwindAssertUnwindSafeAndTrailingBlockSemicolon() {
        val rs =
            """
            use core::hash::{Hash, Hasher};
            use std::collections::hash_map::DefaultHasher;
            use std::panic::{catch_unwind, AssertUnwindSafe};

            pub fn check(expected: i32) -> i32 {
                let mut h = DefaultHasher::new();
                expected.hash(&mut h);
                let _ = h.finish();
                let res = catch_unwind(AssertUnwindSafe(|| {
                    let expected1 = AssertUnwindSafe(expected);
                    {
                        let _inner = expected1.0;
                    }
                    expected1.0
                }));
                res.unwrap_or(0)
            }
            """.trimIndent()
        val header =
            FileHeaderContext(
                projectNamespace = "io.github.kotlinmania.sample",
                packageName = "io.github.kotlinmania.sample",
                crateNamespaces =
                    mapOf(
                        "core" to "io.github.kotlinmania.rustlang.core",
                        "std" to "io.github.kotlinmania.rustlang.std",
                    ),
            )
        val kt = translateRustSourceToKotlin(recognizeRust(rs), header)
        assertContains(kt, "object : Hasher")
        assertContains(kt, "try {")
        assertContains(kt, "catch (e: Throwable)")
        assertContains(kt, "expected1.value")
    }

    @Test
    fun k3ProtocolWitnessPruningMsgSendSuperBlockTypeAndSamFnRefCast() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        pub struct Sel;
                        pub struct Foo;
                        impl Foo {
                            pub fn ping(&self) -> usize { 7 }
                        }
                        pub trait ProtocolType {
                            fn protocol() -> usize;
                        }
                        pub trait MyProto {}
                        unsafe impl ProtocolType for dyn MyProto {
                            fn protocol() -> usize { 1 }
                        }
                        pub struct ClassBuilderHelper;
                        impl ClassBuilderHelper {
                            pub fn add_protocol_methods<P: ProtocolType + ?Sized>(&mut self) -> usize {
                                let _ = P::protocol();
                                1
                            }
                        }
                        pub struct RcTestObject;
                        impl RcTestObject {
                            pub unsafe extern "C" fn retain(&self, _sel: Sel) -> *mut Self {
                                core::ptr::null_mut()
                            }
                            pub fn retain_simple(&self) -> usize { 1 }
                        }
                        pub unsafe fn objc_msg_send_super<R>() -> R { unimplemented!() }

                        pub unsafe fn test_helper<P: ProtocolType + ?Sized>(b: &mut ClassBuilderHelper) -> usize {
                            let objc2_result = {
                                let _tmp = 1;
                                unsafe { objc_msg_send_super::<Foo>() }
                            };
                            let _ = objc2_result.ping();
                            let _f: fn(&RcTestObject, Sel) -> *mut RcTestObject =
                                RcTestObject::retain as unsafe extern "C" fn(_, Sel) -> *mut _;
                            b.add_protocol_methods::<P>()
                        }
                        """.trimIndent(),
                    "/crate/src/caller.rs" to
                        """
                        use crate::ClassBuilderHelper;
                        use crate::MyProto;

                        pub fn register_proto(b: &mut ClassBuilderHelper) -> usize {
                            b.add_protocol_methods::<dyn MyProto>()
                        }
                        """.trimIndent(),
                ),
            )
        val callerKt = out.entries.firstOrNull { it.key.endsWith("Caller.kt") }?.value
        assertNotNull(callerKt, out.keys.toString())
        val structsKt = out.entries.firstOrNull { it.key.endsWith("SampleStructs.kt") }?.value
        assertNotNull(structsKt, out.keys.toString())
        val functionsKt = out.entries.firstOrNull { it.key.endsWith("SampleFunctions.kt") }?.value
        assertNotNull(functionsKt, out.keys.toString())
        assertContains(structsKt, "fun addProtocolMethods(")
        assertFalse("fun <P" in structsKt, structsKt)
        assertContains(functionsKt, "objc2Result.ping()")
        assertContains(functionsKt, "run<(RcTestObject, Sel) -> MutPtr> { RcTestObject::retain }")
        assertContains(callerKt, "b.addProtocolMethods(")
        assertFalse("addProtocolMethods<MyProto>" in callerKt, callerKt)
    }

    @Test
    fun k4ExternalEncodeBoundsAndEmptyAsRefBorrowSuppression() {
        val rs =
            """
            use core::borrow::Borrow;
            pub unsafe trait Encode {}
            pub fn impls_encode<T: Encode>(_: T) {}
            pub fn impls_as_ref_borrow<T: AsRef<U> + Borrow<U>, U>(_: T) {}
            """.trimIndent()
        val header =
            FileHeaderContext(
                projectNamespace = "io.github.kotlinmania.objc2",
                packageName = "io.github.kotlinmania.objc2",
                externalCrateSymbolPackages =
                    mapOf(
                        "objc2-encode" to mapOf("Encoding" to listOf("io.github.kotlinmania.objc2.encode.encoding")),
                    ),
            )
        val kt = translateRustSourceToKotlin(recognizeRust(rs), header)
        assertContains(kt, "fun <T> implsEncode(")
        assertContains(kt, "fun <T, U> implsAsRefBorrow(")
        assertFalse("T : Encode" in kt, kt)
        assertFalse("AsRef<" in kt, kt)
        assertFalse("Borrow<" in kt, kt)
    }

    @Test
    fun k5BoolSelfEmptySliceCastErasedPtrCastUnwrapAndIdentityReturn() {
        val rs =
            """
            pub struct Encoding;
            pub struct Bool(u8);
            impl Bool {
                pub const YES: Self = Self(1);
                pub fn as_raw(self) -> u8 { self.0 }
            }
            pub struct CustomObject;
            pub struct Retained<T>(pub *mut T);
            impl<T> Retained<T> {
                pub unsafe fn from_raw(ptr: *mut T) -> Option<Self> {
                    Some(Self(ptr))
                }
            }
            pub struct Builder {
                pub cls: core::ptr::NonNull<u8>,
            }
            pub unsafe fn raw_fn() -> *mut CustomObject { core::ptr::null_mut() }
            pub fn make_obj() -> Result<Retained<CustomObject>, ()> {
                Ok(unsafe { Retained::from_raw(raw_fn()) }.unwrap())
            }
            pub fn id<T>(x: T) -> T { x }
            pub fn check(b: Builder, expected_i8: i8) {
                let _raw = Bool::YES.as_raw() as usize;
                let _encs = &[] as &[Encoding];
                let _p: *const u32 = b.cls.as_ptr().cast();
                assert!(id(-3) == expected_i8);
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rs), FileHeaderContext("io.github.kotlinmania.sample", "io.github.kotlinmania.sample"))
        assertContains(kt, "Bool.YES.asRaw().toUsize()")
        assertFalse("Bool.YES: Self" in kt, kt)
        assertContains(kt, "emptyList<Encoding>()")
        assertContains(kt, "b.cls.asPtr().cast()")
        assertContains(kt, "Retained.fromRaw<CustomObject>(rawFn())")
        assertContains(kt, "id((-3).toByte()) == expectedI8")
    }
}
