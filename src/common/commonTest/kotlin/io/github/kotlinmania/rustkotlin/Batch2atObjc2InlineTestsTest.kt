package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class Batch2atObjc2InlineTestsTest {
    private fun runObjc2KmpProject(sources: Map<String, String>): Map<String, String> =
        runSplitCrateCommand(
            args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", "/crate/src"),
            sources = sources,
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
    fun cfgTestModulesRouteToCommonTestAndResolveInlineTestReexports() {
        val libRs =
            """
            pub mod rc;
            #[cfg(test)]
            mod test_utils;
            pub mod verify;
            """.trimIndent()
        val testUtilsRs =
            """
            pub trait MethodImplementation {
                type Arguments;
            }
            impl<F> MethodImplementation for F {
                type Arguments = ();
            }
            pub fn add_method<F: MethodImplementation>(_f: F) {}
            pub fn custom_class() -> u32 {
                extern "C-unwind" fn two_arg(_this: u32, _cmd: u32, a: i32, b: i32) -> i32 {
                    a + b
                }
                add_method(two_arg as extern "C-unwind" fn(_, _, _, _) -> _);
                42
            }
            """.trimIndent()
        val rcModRs =
            """
            #[cfg(test)]
            mod test_object;
            #[cfg(test)]
            pub(crate) use self::test_object::RcTestObject;
            """.trimIndent()
        val testObjectRs =
            """
            pub struct RcTestObject(pub i32);
            """.trimIndent()
        val verifyRs =
            """
            pub fn verify_ok() -> bool {
                true
            }

            #[cfg(test)]
            mod tests {
                use crate::rc::RcTestObject;
                use crate::test_utils;

                #[test]
                fn uses_cfg_test_helpers() {
                    let obj = RcTestObject(test_utils::custom_class() as i32);
                    assert_eq!(obj.0, 42);
                }
            }
            """.trimIndent()

        val out =
            runObjc2KmpProject(
                mapOf(
                    "/crate/src/lib.rs" to libRs,
                    "/crate/src/test_utils.rs" to testUtilsRs,
                    "/crate/src/rc/mod.rs" to rcModRs,
                    "/crate/src/rc/test_object.rs" to testObjectRs,
                    "/crate/src/verify.rs" to verifyRs,
                ),
            )

        assertFalse(out.keys.any { it.contains("commonMain") && it.endsWith("TestUtils.kt") }, out.keys.toString())
        assertFalse(out.keys.any { it.contains("commonMain") && it.endsWith("TestObject.kt") }, out.keys.toString())
        val testUtilsKt = out["/crate/out/src/common/commonTest/kotlin/io/github/kotlinmania/sample/testutils/TestUtils.kt"]
        val testObjectKt = out["/crate/out/src/common/commonTest/kotlin/io/github/kotlinmania/sample/rc/testobject/TestObject.kt"]
        val verifyInlineKt = out["/crate/out/src/common/commonTest/kotlin/io/github/kotlinmania/sample/verify/VerifyInlineTests.kt"]
        assertNotNull(testUtilsKt, out.keys.toString())
        assertNotNull(testObjectKt, out.keys.toString())
        assertNotNull(verifyInlineKt, out.keys.toString())
        assertContains(testUtilsKt, "public fun customClass(): UInt")
        assertContains(testObjectKt, "class RcTestObject")
        assertContains(verifyInlineKt, "import io.github.kotlinmania.sample.rc.testobject.RcTestObject")
        assertContains(verifyInlineKt, "import io.github.kotlinmania.sample.testutils.customClass")
        assertContains(verifyInlineKt, "customClass()")
    }

    @Test
    fun unitTestOkResultIfChainSyncUnsafeCellMutexGuardAndStaticAssertionsLowerCleanly() {
        val sampleRs =
            """
            use core::cell::SyncUnsafeCell;
            use core::mem::MaybeUninit;
            use std::sync::Mutex;

            pub struct MyClass(pub i32);

            #[cfg(test)]
            mod tests {
                use super::*;

                static_assertions::assert_impl_all!(MyClass: Send, Sync);
                static_assertions::assert_not_impl_any!(MyClass: Copy);

                #[test]
                fn ok_in_if_else_sync_cell_mutex_and_assert_impl() {
                    let expected = if cfg!(target_vendor = "apple") {
                        Ok(())
                    } else {
                        Err("nope".to_string())
                    };
                    let _ = expected;

                    static CELL: SyncUnsafeCell<MaybeUninit<MyClass>> = SyncUnsafeCell::new(MaybeUninit::uninit());
                    unsafe {
                        CELL.get().write(MaybeUninit::new(MyClass(7)));
                    }
                    let got = unsafe { CELL.get().read().assume_init() };
                    assert_eq!(got.0, 7);

                    let m: Mutex<Vec<i32>> = Mutex::new(Vec::new());
                    m.lock().unwrap().push(1);
                }
            }
            """.trimIndent()

        val out = runObjc2KmpProject(mapOf("/crate/src/sample.rs" to sampleRs))
        val inlineKt = out["/crate/out/src/common/commonTest/kotlin/io/github/kotlinmania/sample/sample/SampleInlineTests.kt"]
        assertNotNull(inlineKt, out.keys.toString())

        assertFalse(inlineKt.contains("assertImplAll"), inlineKt)
        assertFalse(inlineKt.contains("assertNotImplAny"), inlineKt)
        assertContains(inlineKt, "Result.Ok<Unit, RustAllocString>(Unit)")
        assertContains(inlineKt, "Result.Err<Unit, RustAllocString>(RustAllocString.from(\"nope\"))")
        assertContains(inlineKt, "MaybeUninit.uninit(NativeHandleTypeLayout<MyClass>())")
        assertContains(inlineKt, "CELL.get().write(MaybeUninit.new(MyClass(7), NativeHandleTypeLayout<MyClass>()), MaybeUninit.typeLayout(NativeHandleTypeLayout<MyClass>()))")
        assertContains(inlineKt, "CELL.get().read(MaybeUninit.typeLayout(NativeHandleTypeLayout<MyClass>())).assumeInit()")
        assertContains(inlineKt, "val m: Mutex<Vec<Int, Global>> = Mutex.new(Vec.new<Int>(PrimitiveLayouts.I32))")
        assertContains(inlineKt, "m.lock().deref().push(1)")
        assertFalse(inlineKt.contains("m.lock().unwrap()"), inlineKt)
    }

    @Test
    fun batchBNestedBlockStaticsOrphanMethodTypeArgsEncodingsModulePathAndLocalConstOverride() {
        val encodeRs =
            """
            pub struct Encoding;
            pub trait Encode {
                const ENCODING: Encoding;
            }
            pub trait RefEncode {
                const ENCODING_REF: Encoding;
            }
            pub trait EncodeArgument {
                const ENCODING_ARGUMENT: Encoding;
            }
            pub trait EncodeArguments {
                const ENCODINGS: &'static [Encoding];
            }
            pub trait EncodeReturn {
                const ENCODING_RETURN: Encoding;
            }
            impl Encode for u32 {
                const ENCODING: Encoding = Encoding;
            }
            impl Encode for i32 {
                const ENCODING: Encoding = Encoding;
            }
            impl EncodeArguments for () {
                const ENCODINGS: &'static [Encoding] = &[];
            }
            impl EncodeReturn for () {
                const ENCODING_RETURN: Encoding = Encoding;
            }
            """.trimIndent()
        val verifyRs =
            """
            use crate::encode::{Encode, EncodeArguments, EncodeReturn, RefEncode, Encoding};
            use core::cell::SyncUnsafeCell;
            use core::mem::MaybeUninit;
            use std::sync::Mutex;

            pub struct AnyClass;
            impl AnyClass {
                pub fn verify_sel<A: EncodeArguments, R: EncodeReturn>(&self, _sel: u32) -> bool {
                    let _ = A::ENCODINGS;
                    let _ = R::ENCODING_RETURN;
                    true
                }
            }

            #[cfg(test)]
            mod tests {
                use super::*;

                #[test]
                fn verify_nested_statics_encodings_module_path_and_local_override() {
                    static OPERATIONS: Mutex<Vec<i32>> = Mutex::new(Vec::new());
                    static OBJC2_CLASS: SyncUnsafeCell<MaybeUninit<AnyClass>> = SyncUnsafeCell::new(MaybeUninit::uninit());

                    struct LocalObj;
                    impl RefEncode for LocalObj {
                        const ENCODING_REF: Encoding = Encoding;
                    }
                    impl LocalObj {
                        fn register_into_cell(c: AnyClass) {
                            unsafe {
                                OBJC2_CLASS.get().write(MaybeUninit::new(c));
                            }
                            OPERATIONS.lock().unwrap().push(1);
                        }
                    }

                    let name = module_path!();
                    assert_eq!(name, "io::github::kotlinmania::sample::verify");
                    let cls = AnyClass;
                    let _ = cls.verify_sel::<(), u32>(1);
                    let _ = cls.verify_sel::<(u32,), ()>(2);
                    let _ = cls.verify_sel::<(i32, i32), i32>(3);
                    let got = unsafe { OBJC2_CLASS.get().read().assume_init() };
                    let _ = got;
                    LocalObj::register_into_cell(AnyClass);
                }
            }
            """.trimIndent()

        val out =
            runObjc2KmpProject(
                mapOf(
                    "/crate/src/encode.rs" to encodeRs,
                    "/crate/src/verify.rs" to verifyRs,
                ),
            )
        val inlineKt = out["/crate/out/src/common/commonTest/kotlin/io/github/kotlinmania/sample/verify/VerifyInlineTests.kt"]
        assertNotNull(inlineKt, out.keys.toString())

        assertContains(inlineKt, "import io.github.kotlinmania.sample.encode.ENCODINGS")
        assertContains(inlineKt, "import io.github.kotlinmania.sample.encode.ENCODING_RETURN")
        assertContains(inlineKt, "val OPERATIONS: Mutex<Vec<Int, Global>> = Mutex.new(Vec.new<Int>(PrimitiveLayouts.I32))")
        assertContains(inlineKt, "public override val ENCODING_REF: Encoding")
        assertContains(inlineKt, "get() = Companion.ENCODING_REF")
        assertContains(inlineKt, "OBJC2_CLASS.get().write(MaybeUninit.new(c, NativeHandleTypeLayout<AnyClass>()), MaybeUninit.typeLayout(NativeHandleTypeLayout<AnyClass>()))")
        assertContains(inlineKt, "OPERATIONS.lock().deref().push(1)")
        assertContains(inlineKt, "val name = \"io::github::kotlinmania::sample::verify\"")
        assertContains(inlineKt, "cls.verifySel(1u, Unit.ENCODINGS, UInt.ENCODING)")
        assertContains(inlineKt, "cls.verifySel(2u, listOf(UInt.ENCODING), Unit.ENCODING_RETURN)")
        assertContains(inlineKt, "cls.verifySel(3u, listOf(Int.ENCODING, Int.ENCODING), Int.ENCODING)")
        assertContains(inlineKt, "OBJC2_CLASS.get().read(MaybeUninit.typeLayout(NativeHandleTypeLayout<AnyClass>())).assumeInit()")
    }
}
