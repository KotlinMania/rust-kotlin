package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class Batch2auObjc2BatchCTest {
    private fun runSampleKmpProject(sources: Map<String, String>): Map<String, String> =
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
    fun flattenedConstBlocksScopeObjectHoistingGuardDerefAndQSelfResolution() {
        val libRs =
            """
            pub mod runtime;
            pub mod convert;
            pub mod defined;
            """.trimIndent()
        val runtimeRs =
            """
            pub trait ClassType {
                type __SubclassingType;
                fn cls() -> u32;
            }
            mod private {
                pub struct ForDefinedSubclasses;
            }
            pub struct NSObject;
            impl ClassType for NSObject {
                type __SubclassingType = private::ForDefinedSubclasses;
                fn cls() -> u32 { 1 }
            }
            """.trimIndent()
        val convertRs =
            """
            pub struct Bool;
            pub trait ConvertReturn {
                type Inner;
            }
            impl<T> ConvertReturn for T {
                type Inner = Self;
            }
            impl ConvertReturn for bool {
                type Inner = Bool;
            }
            """.trimIndent()
        val definedRs =
            """
            use crate::convert::ConvertReturn;
            use crate::runtime::{ClassType, NSObject};
            use core::sync::atomic::AtomicUsize;
            use std::sync::Mutex;

            #[cfg(test)]
            mod tests {
                use super::*;

                #[test]
                fn test_scope_hoist_and_qself() {
                    #[derive(PartialEq, Eq)]
                    enum Operation {
                        DropIvar,
                        DropClass,
                    }

                    static OPERATIONS: Mutex<Vec<Operation>> = Mutex::new(Vec::new());

                    struct FirstClass {
                        superclass: <NSObject as ClassType>::__SubclassingType,
                    }
                    const _: () = {
                        static OBJC2_CLASS: AtomicUsize = AtomicUsize::new(0);
                        impl ClassType for FirstClass {
                            type __SubclassingType = Self;
                            fn cls() -> u32 {
                                OBJC2_CLASS.load(core::sync::atomic::Ordering::Relaxed) as u32
                            }
                        }
                    };
                    const _: () = {
                        static OBJC2_CLASS: AtomicUsize = AtomicUsize::new(1);
                        pub struct SecondClass {
                            pub superclass: <FirstClass as ClassType>::__SubclassingType,
                        }
                        impl ClassType for SecondClass {
                            type __SubclassingType = Self;
                            fn cls() -> u32 {
                                OBJC2_CLASS.load(core::sync::atomic::Ordering::Relaxed) as u32
                            }
                        }
                    };

                    fn check(expected: &[Operation]) {
                        let mut ops = OPERATIONS.lock().unwrap();
                        assert_eq!(&**ops, expected);
                        ops.clear();
                    }

                    fn ret_bool() -> <bool as ConvertReturn>::Inner {
                        unimplemented!()
                    }

                    fn ret_ptr() -> <*mut FirstClass as ConvertReturn>::Inner {
                        core::ptr::null_mut()
                    }

                    OPERATIONS.lock().unwrap().push(Operation::DropIvar);
                    check(&[Operation::DropIvar]);
                }
            }
            """.trimIndent()

        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to libRs,
                    "/crate/src/runtime.rs" to runtimeRs,
                    "/crate/src/convert.rs" to convertRs,
                    "/crate/src/defined.rs" to definedRs,
                ),
            )
        val inlineKt = out["/crate/out/src/common/commonTest/kotlin/io/github/kotlinmania/sample/defined/DefinedInlineTests.kt"]
        assertNotNull(inlineKt, out.keys.toString())

        assertContains(inlineKt, "private object TestScopeHoistAndQselfScope")
        assertContains(inlineKt, "TestScopeHoistAndQselfScope.run()")
        assertContains(inlineKt, "sealed class Operation")
        assertContains(inlineKt, "data object DropIvar : Operation()")
        assertContains(inlineKt, "public open class FirstClass(")
        assertContains(inlineKt, "ForDefinedSubclasses")
        assertContains(inlineKt, "ClassType<FirstClass>")
        assertContains(inlineKt, "var superclass: FirstClass")
        assertContains(inlineKt, "val OBJC2_CLASS: AtomicUsize")
        assertContains(inlineKt, "val OBJC2_CLASS_1: AtomicUsize")
        assertContains(inlineKt, "ops.deref().asSlice() == expected")
        assertContains(inlineKt, "ops.deref().clear()")
        assertContains(inlineKt, "OPERATIONS.lock().deref().push(Operation.DropIvar)")
        assertContains(inlineKt, "internal fun retBool(): Bool")
        assertContains(inlineKt, "internal fun retPtr(): MutPtr")
        assertFalse(inlineKt.contains("Unresolved") && inlineKt.contains("SubclassingType"))
    }

    @Test
    fun threadLocalWithClosureGuardsUByteArrayTupleCoercionsUnsignedEqAndClosureFnRef() {
        val rustSrc =
            """
            use core::cell::RefCell;

            #[derive(Default, Clone)]
            pub struct ThreadData {
                pub retain: usize,
            }

            std::thread_local! {
                static TEST_DATA: RefCell<ThreadData> = RefCell::default();
            }

            pub fn from_utf8_unchecked(_bytes: &[u8]) -> &str {
                ""
            }

            pub fn takes_opt_pair(_expected: Option<(u64, bool)>) {}

            pub fn takes_triple(t: (u16, u8, u8)) -> (u16, u8, u8) {
                t
            }

            pub fn log2_align() -> u8 {
                0
            }

            pub fn once_runner<F: FnOnce()>(f: F) {
                f();
            }

            pub fn bump_and_verify() {
                TEST_DATA.with(|data| {
                    data.borrow_mut().retain += 1;
                });
                let _snap = TEST_DATA.with(|data| data.borrow().clone());
                let raw_bytes: [u8; 2] = [65, 66];
                let _s = from_utf8_unchecked(&raw_bytes);
                takes_opt_pair(Some((1, true)));
                let _t = takes_triple((1, 0, 2));
                assert!(log2_align() == 0);
                assert!(log2_align() == if true { 3 } else { 2 });
                once_runner(|| {
                    fn local_cb(_x: u32) {}
                    let _fp = local_cb as extern "C" fn(u32);
                });
            }
            """.trimIndent()

        val kt = translateRustSourceToKotlin(recognizeRust(rustSrc))
        assertContains(kt, "TEST_DATA.let({ data ->")
        assertContains(kt, "(data.borrowMut()).value.retain += 1")
        assertContains(kt, "data.borrow().deref().clone()")
        assertContains(kt, "fromUtf8Unchecked(rawBytes.asList())")
        assertContains(kt, "takesOptPair(Pair(1uL, true))")
        assertContains(kt, "takesTriple(Triple(1u.toUShort(), 0u.toUByte(), 2u.toUByte()))")
        assertContains(kt, "log2Align() == 0u.toUByte()")
        assertContains(kt, "3u.toUByte()")
        assertContains(kt, "::localCb")
    }

    @Test
    fun multiLevelSubclassQSelfAssocChainResolvesWithoutStackOverflow() {
        val rustSrc =
            """
            pub struct MainThreadOnly;
            pub struct AnyThread;

            pub trait ClassType {
                type Super: ClassType;
                type ThreadKind;
                fn check_kind() -> bool;
            }

            pub trait ValidThreadKind<Kind> {
                fn check() -> bool;
            }
            impl ValidThreadKind<MainThreadOnly> for ThirdClass {
                fn check() -> bool { true }
            }
            impl ValidThreadKind<AnyThread> for ThirdClass {
                fn check() -> bool { true }
            }

            pub struct RootClass;
            impl ClassType for RootClass {
                type Super = RootClass;
                type ThreadKind = MainThreadOnly;
                fn check_kind() -> bool { true }
            }

            pub struct FirstClass;
            impl ClassType for FirstClass {
                type Super = RootClass;
                type ThreadKind = <<Self as ClassType>::Super as ClassType>::ThreadKind;
                fn check_kind() -> bool { true }
            }

            pub struct SecondClass;
            impl ClassType for SecondClass {
                type Super = FirstClass;
                type ThreadKind = <<Self as ClassType>::Super as ClassType>::ThreadKind;
                fn check_kind() -> bool { true }
            }

            pub struct ThirdClass;
            impl ClassType for ThirdClass {
                type Super = SecondClass;
                type ThreadKind = <<Self as ClassType>::Super as ClassType>::ThreadKind;
                fn check_kind() -> bool {
                    <Self as ValidThreadKind<Self::ThreadKind>>::check()
                }
            }
            """.trimIndent()

        val kt = translateRustSourceToKotlin(recognizeRust(rustSrc))
        assertContains(kt, "public open class ThirdClass")
        assertContains(kt, "MainThreadOnly")
    }
}
