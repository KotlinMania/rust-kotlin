package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class Batch2axObjc2BatchFTest {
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
    fun batchFMacroConcatAndAssertAvailableAndTraitsAndBoolThenAndMutRefAssign() {
        val libRs =
            """
            #[macro_use]
            pub mod macros;
            pub mod top_level_traits;
            pub mod rc;
            pub mod macro_helpers;
            pub mod caller;
            """.trimIndent()
        val macrosModRs =
            """
            pub mod available;
            #[macro_export]
            macro_rules! __define_class_name {
                (${'$'}class:ident,) => {
                    concat!("Sample::", stringify!(${'$'}class))
                };
            }
            """.trimIndent()
        val macrosAvailableRs =
            """
            #[macro_export]
            macro_rules! available {
                (
                    $(
                        ${'$'}os:ident $(= ${'$'}major:literal $(. ${'$'}minor:literal $(. ${'$'}patch:literal)?)?)?
                    ),* $(,)?
                ) => {
                    ${'$'}crate::macro_helpers::is_available({
                        #[allow(clippy::needless_update)]
                        const VERSION: ${'$'}crate::macro_helpers::AvailableVersion = ${'$'}crate::macro_helpers::AvailableVersion {
                            $(
                                ${'$'}os: $(${'$'}crate::__available_version!(${'$'}major $(. ${'$'}minor $(. ${'$'}patch)?)?))?,
                            )*
                            .. ${'$'}crate::macro_helpers::AvailableVersion::MAX
                        };
                        VERSION
                    })
                };
                (
                    $(
                        ${'$'}os:ident $(= ${'$'}major:literal $(. ${'$'}minor:literal $(. ${'$'}patch:literal)?)?)?,
                    )*
                    ..
                ) => {
                    ${'$'}crate::macro_helpers::is_available({
                        #[allow(clippy::needless_update)]
                        const VERSION: ${'$'}crate::macro_helpers::AvailableVersion = ${'$'}crate::macro_helpers::AvailableVersion {
                            $(
                                ${'$'}os: $(${'$'}crate::__available_version!(${'$'}major $(. ${'$'}minor $(. ${'$'}patch)?)?))?,
                            )*
                            .. ${'$'}crate::macro_helpers::AvailableVersion::MIN
                        };
                        VERSION
                    })
                };
            }

            #[macro_export]
            macro_rules! __available_version {
                ($(${'$'}part:tt)*) => {
                    ${'$'}crate::macro_helpers::OSVersion::from_str(concat!($(stringify!(${'$'}part),)*))
                };
            }
            """.trimIndent()
        val topLevelTraitsRs =
            """
            pub trait ClassType {
                type Super: ClassType;
                type ThreadKind;
                fn cls() -> usize;
            }

            pub trait DefinedClass: ClassType {
                type Ivars;
                fn ivars(&self) -> &Self::Ivars;
                fn ivars_offset() -> usize;
            }
            """.trimIndent()
        val rcRs =
            """
            use core::ops::Deref;
            use core::marker::PhantomData;

            pub struct Retained<T>(PhantomData<T>);
            impl<T> Retained<T> {
                pub fn make() -> Self {
                    Self(PhantomData)
                }
            }
            impl<T> Deref for Retained<T> {
                type Target = T;
                fn deref(&self) -> &T {
                    unimplemented!()
                }
            }
            """.trimIndent()
        val macroHelpersRs =
            """
            use crate::rc::Retained;
            use crate::top_level_traits::{ClassType, DefinedClass};

            pub struct AvailableVersion {
                pub macos: OSVersion,
                pub tvos: OSVersion,
            }
            impl AvailableVersion {
                pub const MIN: Self = Self { macos: OSVersion::MIN, tvos: OSVersion::MIN };
                pub const MAX: Self = Self { macos: OSVersion::MAX, tvos: OSVersion::MAX };
            }

            #[derive(Clone, Copy, PartialEq, Eq)]
            pub struct OSVersion {
                pub major: u16,
            }
            impl OSVersion {
                pub const MIN: Self = Self { major: 0 };
                pub const MAX: Self = Self { major: 999 };
                pub fn from_str(_s: &str) -> Self { Self { major: 1 } }
            }

            pub fn is_available(v: AvailableVersion) -> bool {
                v.macos == OSVersion::MIN
            }

            pub trait ConvertArg {
                type Inner;
                type Writeback;
                fn into_arg(self) -> (Self::Inner, Self::Writeback);
            }
            pub trait ConvertTarget {
                fn as_raw(self) -> usize;
            }
            impl<T> ConvertTarget for T {
                fn as_raw(self) -> usize { 0 }
            }
            impl<T: ConvertTarget> ConvertArg for T {
                type Inner = T;
                type Writeback = ();
                fn into_arg(self) -> (Self::Inner, Self::Writeback) { (self, ()) }
            }
            impl<T> ConvertArg for Option<Retained<T>> {
                type Inner = usize;
                type Writeback = ();
                fn into_arg(self) -> (Self::Inner, Self::Writeback) { (0, ()) }
            }
            pub fn into_arguments<Inner, Writeback, A: ConvertArg<Inner = Inner, Writeback = Writeback>>(arg: A) -> (Inner, Writeback) {
                arg.into_arg()
            }

            pub trait MaybeOptionRetained {
                type Inner;
                fn consumed_return(self) -> usize;
            }

            impl<T> MaybeOptionRetained for Retained<T> {
                type Inner = T;
                fn consumed_return(self) -> usize { 1 }
            }

            impl<T> MaybeOptionRetained for Option<Retained<T>> {
                type Inner = T;
                fn consumed_return(self) -> usize { 2 }
            }

            pub fn message_receive_into_return<Ret: MaybeOptionRetained>(obj: Ret) -> usize {
                obj.consumed_return()
            }

            pub fn define_class<T: DefinedClass>(flag: bool) -> (usize, usize)
            where
                T::Super: ClassType,
            {
                let _sz = core::mem::size_of::<T::Ivars>();
                if flag {
                    (T::Super::cls(), T::ivars_offset())
                } else {
                    (T::cls(), 0)
                }
            }

            #[cfg(test)]
            mod tests {
                use crate::available;

                #[test]
                fn test_available_inside_assert() {
                    assert!(available!(..));
                    assert!(!available!());
                    assert!(available!(macos = 10.0, ..));
                    assert!(!available!(tvos = 1.2));
                }
            }
            """.trimIndent()
        val callerRs =
            """
            use core::fmt;
            use crate::macro_helpers::{define_class, message_receive_into_return};
            use crate::rc::Retained;
            use crate::top_level_traits::{ClassType, DefinedClass};

            pub struct Base;
            impl ClassType for Base {
                type Super = Base;
                type ThreadKind = bool;
                fn cls() -> usize { 10 }
            }

            pub struct Child {
                superclass: Base,
            }
            impl Child {
                pub fn new_ret() -> Retained<Child> {
                    Retained::make()
                }
                pub fn fmt_debug(&self) {
                    let _iv = <Self as DefinedClass>::ivars(self);
                }
                pub fn eq_super(&self, other: &Self) -> bool {
                    std::cmp::PartialEq::eq(&self.superclass, &other.superclass)
                }
                pub fn cond_then(&self, p: bool) -> Option<Retained<Child>> {
                    p.then(Child::new_ret)
                }
                pub fn cond_then_some(&self, p: bool) -> Option<Retained<Child>> {
                    p.then_some(Child::new_ret())
                }
                pub fn set_err(&self, err: Option<&mut *mut u8>) {
                    if let Some(err) = err {
                        *err = core::ptr::null_mut();
                    }
                }
            }
            impl ClassType for Child {
                type Super = Base;
                type ThreadKind = ();
                fn cls() -> usize { 20 }
            }
            impl DefinedClass for Child {
                type Ivars = ();
                fn ivars(&self) -> &() { &() }
                fn ivars_offset() -> usize { 4 }
            }

            pub fn check_all(r: Retained<Child>, opt: Option<Retained<Child>>) -> (usize, usize, &str) {
                let name = concat!(crate::__define_class_name!(Child,), "\0");
                let a = message_receive_into_return(r);
                let b = message_receive_into_return(opt);
                let _ = define_class::<Child>(true);
                (a, b, name)
            }

            #[cfg(test)]
            mod tests {
                use super::*;

                struct Inner;
                impl ClassType for Inner {
                    type Super = Base;
                    type ThreadKind = ();
                    fn cls() -> usize { 30 }
                }
                impl DefinedClass for Inner {
                    type Ivars = u32;
                    fn ivars(&self) -> &u32 { &7 }
                    fn ivars_offset() -> usize { 8 }
                }

                #[test]
                fn test_nested_deref_ivars() {
                    let obj: Retained<Inner> = Retained::make();
                    let _ = obj.ivars();
                }
            }
            """.trimIndent()

        val outputs =
            runSampleKmpProject(
                mapOf(
                    "lib.rs" to libRs,
                    "macros/mod.rs" to macrosModRs,
                    "macros/available.rs" to macrosAvailableRs,
                    "top_level_traits.rs" to topLevelTraitsRs,
                    "rc.rs" to rcRs,
                    "macro_helpers.rs" to macroHelpersRs,
                    "caller.rs" to callerRs,
                ),
            )

        val macroHelpersKt =
            outputs["/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/macrohelpers/MacroHelpers.kt"]
        assertNotNull(macroHelpersKt)
        // F2A: defineClass puts TypeLayout<Ivars> after required witness parameters, not before
        val defineClassSig = macroHelpersKt.substringAfter("fun <").substringBefore(")")
        assertContains(macroHelpersKt, "clsSuperFn: () -> Usize")
        assertContains(macroHelpersKt, "ivarsOffsetTFn: () -> Usize")
        assertContains(macroHelpersKt, "typeLayoutIvars: TypeLayout<Ivars> = NativeHandleTypeLayout()")
        val superFnIdx = defineClassSig.indexOf("clsSuperFn:")
        val layoutIvarsIdx = defineClassSig.indexOf("typeLayoutIvars:")
        assertFalse(layoutIvarsIdx < superFnIdx, "typeLayoutIvars should come after witness parameters:\n$defineClassSig")
        // F2B: Super : ClassType<*, *> uses wildcards for inner assocs
        assertContains(macroHelpersKt, "Super : ClassType<*, *>")
        assertFalse(macroHelpersKt.contains("ClassType<Super, Super, ThreadKind>"), macroHelpersKt)
        // F3A: MaybeOptionRetained treated as non-nominal-only (no superinterface in header of messageReceiveIntoReturn),
        // while ConvertArg (blanket + returns own assoc types) stays nominal!
        assertContains(macroHelpersKt, "consumedReturnRetFn: (Ret) -> Usize")
        assertContains(macroHelpersKt, "fun <Inner, Writeback, A : ConvertArg<Inner, Writeback>> intoArguments(arg: A): Pair<Inner, Writeback>")

        val callerKt = outputs["/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/caller/Caller.kt"]
        assertNotNull(callerKt)
        assertContains(callerKt, "ClassType<Base, Boolean>")
        // F1: concat! expanded inner __define_class_name!
        assertContains(callerKt, "Sample::Child\\u0000")
        assertFalse(callerKt.contains("defineClassName(Child)"), callerKt)
        // F3B: nullable + non-nullable witness forwarding
        assertContains(callerKt, "wArg0.consumedReturn()")
        assertContains(callerKt, "wArg0.consumedReturnNullable()")
        // F4A: <Self as DefinedClass>::ivars(self) -> this.ivars()
        assertContains(callerKt, "this.ivars()")
        assertFalse(callerKt.contains("DefinedClass.ivars("), callerKt)
        // F5: PartialEq.eq(&this.superclass, &other.superclass) -> (this.superclass == other.superclass)
        assertContains(callerKt, "(this.superclass == other.superclass)")
        assertFalse(callerKt.contains("PartialEq.eq("), callerKt)
        // F6A: bool::then & bool::then_some
        assertContains(callerKt, "if (p) (Child::newRet)() else null")
        assertContains(callerKt, "if (p) (Child.newRet()) else null")
        // F6B: *mut_ref = rhs -> .write(rhs)
        assertContains(callerKt, "(err2).write(MutPtr(0L))")
        // F2A: trailing named typeLayoutIvars after positional witnesses at call site too
        assertContains(
            callerKt,
            "defineClass<Unit, Base, Unit, Child>(true, { Child.cls() }, { Child.ivarsOffset() }, { Base.cls() }, typeLayoutIvars = PrimitiveLayouts.UNIT)",
        )

        val callerTestKt =
            outputs["/crate/out/src/common/commonTest/kotlin/io/github/kotlinmania/sample/caller/CallerInlineTests.kt"]
        assertNotNull(callerTestKt)
        // F4B: Retained<NestedScope.Inner>.ivars() auto-derefs
        assertContains(callerTestKt, "obj.deref().ivars()")

        val macroHelpersTestKt =
            outputs["/crate/out/src/common/commonTest/kotlin/io/github/kotlinmania/sample/macrohelpers/MacroHelpersInlineTests.kt"]
        assertNotNull(macroHelpersTestKt)
        // F7: available! expanded inside assert!
        assertContains(macroHelpersTestKt, "isAvailable(")
        assertFalse(macroHelpersTestKt.contains("available("), macroHelpersTestKt)
    }
}
