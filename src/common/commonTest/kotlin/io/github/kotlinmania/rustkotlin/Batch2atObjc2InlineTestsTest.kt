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
        assertContains(inlineKt, "Result.Ok<Unit, String>(Unit)")
        assertContains(inlineKt, "Result.Err<Unit, String>(\"nope\")")
        assertContains(inlineKt, "MaybeUninit.uninit(UnresolvedTypeLayout<MyClass>())")
        assertContains(inlineKt, "CELL.get().write(MaybeUninit.new(MyClass(7), UnresolvedTypeLayout<MyClass>()), UnresolvedTypeLayout<MaybeUninit<MyClass>>())")
        assertContains(inlineKt, "CELL.get().read(UnresolvedTypeLayout<MaybeUninit<MyClass>>()).assumeInit()")
        assertContains(inlineKt, "m.lock().push(1)")
        assertFalse(inlineKt.contains("m.lock().unwrap()"), inlineKt)
    }
}
