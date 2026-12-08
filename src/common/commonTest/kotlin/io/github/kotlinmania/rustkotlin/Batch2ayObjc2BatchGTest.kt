package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class Batch2ayObjc2BatchGTest {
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
    fun batchGHashUfcsAndStandaloneTraitWitnessesAndOsVersionAndThreadKindAndRefCellAndFromRef() {
        val libRs =
            """
            pub mod runtime;
            pub mod define_class;
            pub mod os_version;
            pub mod ivar_helpers;
            pub mod tests;
            """.trimIndent()
        val runtimeRs =
            """
            use core::ops::Deref;

            pub unsafe trait MessageReceiver {}
            unsafe impl<T: ?Sized> MessageReceiver for *const T {}
            pub unsafe trait Message {}
            pub unsafe trait RefEncode {}
            pub unsafe trait ProtocolType {}

            pub struct Retained<T>(pub *const T);
            impl<T: Message> Deref for Retained<T> {
                type Target = T;
                fn deref(&self) -> &T { unsafe { &*self.0 } }
            }

            pub struct ProtocolObject<P: ?Sized> {
                _priv: [u8; 0],
                _p: core::marker::PhantomData<P>,
            }
            impl<P: ?Sized + ProtocolType> ProtocolObject<P> {
                pub fn from_ref<T: ?Sized + Message>(obj: &T) -> &ProtocolObject<P> {
                    loop {}
                }
            }

            pub trait AnyThread {
                fn alloc() -> Allocated<Self>
                where
                    Self: ClassType + Sized,
                {
                    loop {}
                }
            }
            pub struct Allocated<T>(pub core::marker::PhantomData<T>);
            pub unsafe trait ClassType: Message {
                type Super: ClassType;
                type ThreadKind: ?Sized;
            }
            impl<T: ClassType<ThreadKind = dyn AnyThread>> AnyThread for T {}

            pub struct NSObject {
                pub __super: u32,
            }
            unsafe impl Message for NSObject {}
            unsafe impl ClassType for NSObject {
                type Super = NSObject;
                type ThreadKind = dyn AnyThread;
            }
            impl NSObject {
                pub fn hash(&self, state: &mut u64) {
                    *state = self.__super as u64;
                }
            }

            pub trait MyProto {}
            unsafe impl ProtocolType for dyn MyProto {}
            pub struct DummyClass(pub u32);
            unsafe impl Message for DummyClass {}
            unsafe impl MyProto for DummyClass {}
            impl DummyClass {
                pub fn new_retained() -> Retained<DummyClass> { loop {} }
                pub fn alloc(_cls: u32) -> Allocated<DummyClass> { loop {} }
                pub fn ivar_val(&self) -> u32 { self.0 }
            }
            unsafe impl ClassType for DummyClass {
                type Super = NSObject;
                type ThreadKind = <<Self as ClassType>::Super as ClassType>::ThreadKind;
            }
            """.trimIndent()
        val defineClassRs =
            """
            use crate::runtime::{Message, MessageReceiver, RefEncode};

            pub struct NewFamily;
            pub trait MaybeOptionRetained {
                type Inner: ?Sized + RefEncode;
                fn consumed_return(self) -> u32;
            }
            impl<T: Message> MaybeOptionRetained for Retained<T> {
                type Inner = T;
                fn consumed_return(self) -> u32 { 1 }
            }
            impl<T: Message> MaybeOptionRetained for Option<Retained<T>> {
                type Inner = T;
                fn consumed_return(self) -> u32 { 0 }
            }
            pub trait MessageReceiveRetained<Receiver, Ret> {
                fn into_return(obj: Ret) -> u32;
            }
            impl<Receiver, Ret> MessageReceiveRetained<Receiver, Ret> for NewFamily
            where
                Receiver: MessageReceiver,
                Ret: MaybeOptionRetained,
            {
                fn into_return(obj: Ret) -> u32 {
                    obj.consumed_return()
                }
            }

            pub trait ConvertArgument {
                fn __from_defined_param(inner: Self) -> Self;
            }
            impl<T> ConvertArgument for T {
                fn __from_defined_param(inner: Self) -> Self {
                    inner
                }
            }
            """.trimIndent()
        val osVersionRs =
            """
            #[derive(Clone, Copy)]
            pub struct AvailableVersion {
                pub macos: u32,
                pub ios: u32,
                pub tvos: u32,
            }
            impl AvailableVersion {
                pub const MIN: Self = AvailableVersion { macos: 0, ios: 0, tvos: 0 };
            }
            """.trimIndent()
        val ivarHelpersRs =
            """
            use crate::runtime::{Allocated, DummyClass, Retained};

            pub trait DefinedClass {}
            impl DefinedClass for DummyClass {}

            pub fn init<T: DefinedClass>(obj: Allocated<T>) -> Retained<T> {
                loop {}
            }
            """.trimIndent()
        val testsRs =
            """
            use core::cell::RefCell;
            use core::hash::Hash;
            use crate::define_class::{ConvertArgument, MessageReceiveRetained, NewFamily};
            use crate::ivar_helpers::init;
            use crate::runtime::{AnyThread, ClassType, DummyClass, MyProto, NSObject, ProtocolObject};

            #[derive(Default)]
            pub struct ThreadTestData {
                pub count: u32,
            }

            #[test]
            fn verify_all_batch_g_patterns() {
                // G1: Hash::hash UFCS lowering
                let base = NSObject { __super: 7 };
                let mut h = 0u64;
                core::hash::Hash::hash(&base, &mut h);

                // G2B: witness forwarding on receiverless standalone trait fn + generic arg return unification
                let ret_code = <NewFamily as MessageReceiveRetained<*const NSObject, Retained<DummyClass>>>::into_return(DummyClass::new_retained());
                let mut x = 10u32;
                let xr = &mut x;
                let xr2 = <*mut u32 as ConvertArgument>::__from_defined_param(xr);

                // G2C: generic init(alloc()) preserves DummyClass inner type
                let built = init(DummyClass::alloc());
                let _v = built.ivar_val();

                // G3A + G3B: local const shadowing + Expr.Struct rest copy on class
                {
                    const VERSION: u32 = 1;
                    {
                        const VERSION: u32 = 2;
                        assert_eq!(VERSION, 2);
                    }
                    assert_eq!(VERSION, 1);
                }
                let av1 = crate::os_version::AvailableVersion { ..crate::os_version::AvailableVersion::MIN };
                let av2 = crate::os_version::AvailableVersion { tvos: 9, ..crate::os_version::AvailableVersion::MIN };

                // G4A + G5: arity-aware DummyClass::alloc() despite 1-arg DummyClass::alloc(cls) + multi-hop ThreadKind
                let _alloc = DummyClass::alloc();
                fn needs_any_thread<T: AnyThread>() {}
                let _: fn() = needs_any_thread::<DummyClass>;

                // G6A + G6B: RefCell.default(defaultTFn = ...) and ProtocolObject.fromRef(obj.deref())
                let data: RefCell<ThreadTestData> = RefCell::default();
                let obj = DummyClass::new_retained();
                let _p: &ProtocolObject<dyn MyProto> = ProtocolObject::from_ref(&*obj);
                let _p2: &ProtocolObject<dyn MyProto> = ProtocolObject::from_ref(&obj);
                let _ = (ret_code, xr2, av1, av2, data);
            }
            """.trimIndent()

        val generated =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to libRs,
                    "/crate/src/runtime.rs" to runtimeRs,
                    "/crate/src/define_class.rs" to defineClassRs,
                    "/crate/src/os_version.rs" to osVersionRs,
                    "/crate/src/ivar_helpers.rs" to ivarHelpersRs,
                    "/crate/src/tests.rs" to testsRs,
                ),
            )

        val defineClassKt = generated.entries.firstOrNull { it.key.endsWith("DefineClass.kt") }?.value
        assertNotNull(defineClassKt, "Expected DefineClass.kt")
        assertContains(defineClassKt, "fun <Ret> messageReceiveRetainedIntoReturnNewFamily(")
        assertFalse(defineClassKt.contains("where Inner"), "Dead Inner assoc should be pruned: $defineClassKt")

        val testsKt = generated.entries.firstOrNull { it.key.endsWith("TestsInlineTests.kt") }?.value
        assertNotNull(testsKt, "Expected Tests.kt")
        // G1
        assertContains(testsKt, "base.hash(")
        assertFalse(testsKt.contains("Hash.hash("), "Hash.hash should lower to receiver call: $testsKt")
        // G2B
        assertContains(testsKt, "messageReceiveRetainedIntoReturnNewFamily(")
        assertContains(testsKt, "wArg0.consumedReturn()")
        // G2C
        assertContains(testsKt, "built.deref().ivarVal()")
        // G3A + G3B
        assertContains(testsKt, "val VERSION: UInt")
        assertContains(testsKt, "val VERSION1: UInt")
        assertFalse(testsKt.contains(".copy("), "Open class struct rest should not emit .copy(): $testsKt")
        assertContains(testsKt, "tvos = 9u")
        // G4A
        assertContains(testsKt, "anyThreadAlloc<DummyClass>()")
        // G6A + G6B
        assertContains(testsKt, "RefCell.default(defaultTFn = { ThreadTestData.default() })")
        assertContains(testsKt, "ProtocolObject.fromRef(obj.deref())")
    }

    @Test
    fun defaultTypeParamEnumStaticConstructorPreservesDefaultTypeArgInCrossFileMatch() {
        val libRs =
            """
            pub enum Encoding {
                Char,
            }
            pub mod helper;
            pub mod static_str;
            """.trimIndent()
        val helperRs =
            """
            use super::Encoding;

            pub enum Helper<'a, E = Encoding> {
                Item(&'a E),
                None,
            }

            impl Helper<'_> {
                pub fn new(_e: &Encoding) -> Self {
                    Self::None
                }
            }
            """.trimIndent()
        val staticStrRs =
            """
            use crate::Encoding;
            use crate::helper::Helper;

            pub fn check_encoding(enc: &Encoding) -> u32 {
                match Helper::new(enc) {
                    Helper::Item(inner) => match inner {
                        Encoding::Char => 1,
                    },
                    Helper::None => 0,
                }
            }
            """.trimIndent()

        val generated =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to libRs,
                    "/crate/src/helper.rs" to helperRs,
                    "/crate/src/static_str.rs" to staticStrRs,
                ),
            )
        val staticStrKt = generated.entries.firstOrNull { it.key.endsWith("StaticStr.kt") }?.value
        assertNotNull(staticStrKt, "Expected StaticStr.kt")
        assertContains(staticStrKt, "is Helper.Item ->")
        assertContains(staticStrKt, "val (inner) = matchVal")
    }
}
