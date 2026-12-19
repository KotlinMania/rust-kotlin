package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertNotNull

class Batch2avObjc2BatchDTest {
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
    fun crossFileTraitObjectQSelfLiftedAssocsExtensionImportsAndStandaloneTraitCalls() {
        val libRs =
            """
            pub mod top_level_traits;
            pub mod runtime;
            pub mod define_class;
            pub mod defined_ivars;
            pub mod convert;
            pub mod caller;
            """.trimIndent()
        val topLevelTraitsRs =
            """
            pub trait Message {}
            pub trait AnyThread {
                fn thread_marker(&self) -> Self;
            }
            pub trait ClassType: Message {
                type Super: Message;
                type ThreadKind;
                type __SubclassingType;
            }
            pub trait DefinedClass: ClassType {
                type Ivars;
                fn has_ivars_flag() -> bool { false }
            }
            """.trimIndent()
        val runtimeRs =
            """
            use crate::top_level_traits::{AnyThread, ClassType, Message};
            use core::ffi::CStr;

            pub struct Bool(pub u8);
            impl Bool {
                pub fn as_bool(self) -> bool { self.0 != 0 }
                pub fn new(v: bool) -> Self { Self(if v { 1 } else { 0 }) }
            }

            mod private {
                pub struct ForDefinedSubclasses(pub(super) super::NSObject);
            }

            impl core::ops::Deref for private::ForDefinedSubclasses {
                type Target = NSObject;
                fn deref(&self) -> &NSObject { &self.0 }
            }

            pub struct NSObject;
            impl Message for NSObject {}
            impl ClassType for NSObject {
                type Super = NSObject;
                type ThreadKind = dyn AnyThread;
                type __SubclassingType = private::ForDefinedSubclasses;
            }

            pub struct Ivar;
            impl Ivar {
                pub fn type_encoding(&self) -> impl AsRef<CStr> {
                    CStr::from_bytes_until_nul(b"i\0").unwrap()
                }
                pub fn opt_encoding(&self) -> Option<impl AsRef<CStr>> {
                    Some(CStr::from_bytes_until_nul(b"i\0").unwrap())
                }
            }
            pub struct ClassMeta;
            impl ClassMeta {
                pub fn instance_variables(&self) -> impl AsRef<[Ivar]> {
                    &[]
                }
            }
            """.trimIndent()
        val defineClassRs =
            """
            use crate::top_level_traits::{ClassType, DefinedClass};
            use core::marker::PhantomData;

            pub struct InitFamily;
            pub struct RetainedReturnValue;

            pub trait MessageReceiveRetained<Receiver, Ret> {
                fn into_return(obj: Ret) -> RetainedReturnValue;
            }
            impl<Ret, T: ClassType> MessageReceiveRetained<T, Ret> for InitFamily {
                fn into_return(_obj: Ret) -> RetainedReturnValue {
                    RetainedReturnValue
                }
            }

            pub struct ClassBuilderHelper<T>(pub PhantomData<T>);
            impl<T: DefinedClass> ClassBuilderHelper<T> {
                pub fn add_method(&mut self, _sel: u32) {}
            }

            pub fn define_class_helper<T: DefinedClass>(register_impls: impl FnOnce(&mut ClassBuilderHelper<T>)) {
                let mut builder = ClassBuilderHelper(PhantomData);
                register_impls(&mut builder);
            }
            """.trimIndent()
        val definedIvarsRs =
            """
            use crate::top_level_traits::DefinedClass;

            pub trait DefinedIvarsHelper {
                const HAS_IVARS: bool;
            }
            impl<T: DefinedClass> DefinedIvarsHelper for T {
                const HAS_IVARS: bool = core::mem::size_of::<T::Ivars>() > 0;
            }
            """.trimIndent()
        val convertRs =
            """
            use crate::runtime::Bool;

            pub trait ConvertArgument {
                type __Inner;
                fn __from_defined_param(inner: Self::__Inner) -> Self;
            }
            impl ConvertArgument for bool {
                type __Inner = Bool;
                fn __from_defined_param(inner: Self::__Inner) -> Self {
                    inner.as_bool()
                }
            }

            pub trait ConvertReturn<MethodFamily> {
                type Inner;
                fn convert_defined_return(self) -> Self::Inner;
            }
            impl<MethodFamily> ConvertReturn<MethodFamily> for bool {
                type Inner = Bool;
                fn convert_defined_return(self) -> Self::Inner {
                    Bool::new(self)
                }
            }
            """.trimIndent()
        val callerRs =
            """
            use crate::convert::{ConvertArgument, ConvertReturn};
            use crate::define_class::{define_class_helper, InitFamily, MessageReceiveRetained, RetainedReturnValue};
            use crate::defined_ivars::DefinedIvarsHelper;
            use crate::runtime::{Bool, ClassMeta, ForDefinedSubclasses, Ivar, NSObject};
            use crate::top_level_traits::{ClassType, DefinedClass, Message};

            pub struct MyObj {
                superclass: <NSObject as ClassType>::__SubclassingType,
            }
            impl Message for MyObj {}
            impl ClassType for MyObj {
                type Super = NSObject;
                type ThreadKind = <<Self as ClassType>::Super as ClassType>::ThreadKind;
                type __SubclassingType = Self;
            }
            impl DefinedClass for MyObj {
                type Ivars = ();
            }
            impl MyObj {
                pub fn as_super_obj(&self) -> &NSObject {
                    &*self.superclass
                }
            }

            pub fn run_all(param: Bool, ivar: &Ivar, cls: &ClassMeta) -> Bool {
                define_class_helper::<MyObj>(|objc2_builder| {
                    objc2_builder.add_method(1);
                });
                let has = <MyObj as DefinedIvarsHelper>::HAS_IVARS;
                let _ret: RetainedReturnValue = if (has) {
                    <InitFamily as MessageReceiveRetained<MyObj, u32>>::into_return(1)
                } else {
                    RetainedReturnValue
                };
                let b = <bool as ConvertArgument>::__from_defined_param(param);
                let _s = ivar.type_encoding().to_str();
                let _opt_s = ivar.opt_encoding().unwrap().to_str();
                let _n = cls.instance_variables().len();
                let _first = &cls.instance_variables()[0];
                let raw: [u8; 2] = [65, 66];
                let _txt = unsafe { core::str::from_utf8_unchecked(&raw) };
                <bool as ConvertReturn<InitFamily>>::convert_defined_return(b)
            }
            """.trimIndent()

        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to libRs,
                    "/crate/src/top_level_traits.rs" to topLevelTraitsRs,
                    "/crate/src/runtime.rs" to runtimeRs,
                    "/crate/src/define_class.rs" to defineClassRs,
                    "/crate/src/defined_ivars.rs" to definedIvarsRs,
                    "/crate/src/convert.rs" to convertRs,
                    "/crate/src/caller.rs" to callerRs,
                ),
            )
        val callerKt = out["/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/caller/Caller.kt"]
        assertNotNull(callerKt, out.keys.toString())

        assertContains(callerKt, "import io.github.kotlinmania.sample.runtime.deref")
        assertContains(callerKt, "import io.github.kotlinmania.sample.defineclass.addMethod")
        assertContains(callerKt, "import io.github.kotlinmania.sample.defineclass.messageReceiveRetainedIntoReturnInitFamily")
        assertContains(callerKt, "import io.github.kotlinmania.sample.definedivars.blanketDefinedIvarsHelperHasIvars")
        assertContains(callerKt, "import io.github.kotlinmania.sample.convert.convertArgumentFromDefinedParamBoolean")
        assertContains(callerKt, "import io.github.kotlinmania.sample.convert.convertDefinedReturn")
        assertContains(callerKt, "ClassType<NSObject, AnyThread<*>, MyObj>")
        assertContains(callerKt, "blanketDefinedIvarsHelperHasIvars<Unit, NSObject, AnyThread<*>, MyObj, MyObj>")
        assertContains(callerKt, "ivar.typeEncoding().asRef().toStr()")
        assertContains(callerKt, "ivar.optEncoding()!!.asRef().toStr()")
        assertContains(callerKt, "cls.instanceVariables().asRef().len()")
        assertContains(callerKt, "cls.instanceVariables().asRef()[0u.toUsize()]")
        assertContains(callerKt, "fromUtf8Unchecked(raw)")
        assertContains(callerKt, "b.convertDefinedReturn()")
    }
}
