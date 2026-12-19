package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class Batch2bdObjc2BatchLTest {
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
    fun l1DefaultHasherWriteListCatchUnwindAndAssertUnwindSafeDeref() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        pub mod test_file;
                        """.trimIndent(),
                    "/crate/src/test_file.rs" to
                        """
                        use core::hash::{Hash, Hasher};
                        use std::collections::hash_map::DefaultHasher;
                        use std::panic::{catch_unwind, AssertUnwindSafe};

                        pub struct Counter {
                            pub autorelease: usize,
                        }

                        impl Counter {
                            pub fn assert_current(&self) {}
                        }

                        pub fn check_unwind(c: &mut Counter) -> bool {
                            let expected2 = AssertUnwindSafe(c);
                            let res = catch_unwind(|| {
                                expected2.autorelease += 1;
                                expected2.assert_current();
                                7usize
                            });
                            let mut h = DefaultHasher::new();
                            42usize.hash(&mut h);
                            let _ = h.finish();
                            res.is_ok()
                        }
                        """.trimIndent(),
                ),
            )
        val functionsKt = out.entries.firstOrNull { it.key.endsWith("TestFile.kt") }?.value
        assertNotNull(functionsKt, out.keys.toString())
        assertContains(functionsKt, "override fun write(bytes: List<UByte>)")
        assertContains(functionsKt, "Ok<Usize, Throwable>")
        assertContains(functionsKt, "Err<Usize, Throwable>(e)")
        assertContains(functionsKt, "(expected2).deref().autorelease")
        assertContains(functionsKt, "expected2.deref().assertCurrent()")
    }

    @Test
    fun l2LowercasePathPruningSamCastAndClosureMapWitness() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        pub mod rc;
                        pub mod builder;
                        """.trimIndent(),
                    "/crate/src/rc.rs" to
                        """
                        pub struct Sel;
                        pub struct MutPtr;
                        pub struct RcTestObject;
                        impl RcTestObject {
                            pub unsafe extern "C" fn retain(&self, _sel: Sel) -> MutPtr { MutPtr }
                            pub unsafe extern "C" fn retain_other(&self, _sel: Sel, _x: usize) -> MutPtr { MutPtr }
                        }

                        pub unsafe fn call_take() -> fn(&RcTestObject, Sel) -> *mut RcTestObject {
                            RcTestObject::retain as unsafe extern "C" fn(_, Sel) -> *mut _
                        }
                        """.trimIndent(),
                    "/crate/src/builder.rs" to
                        """
                        pub trait ClassType {
                            fn cls() -> usize;
                        }

                        pub trait ProtocolType {
                            fn protocol() -> Option<usize>;
                        }

                        pub trait MyProto {}
                        impl ProtocolType for dyn MyProto {
                            fn protocol() -> Option<usize> { Some(1) }
                        }

                        pub struct ClassBuilder;
                        impl ClassBuilder {
                            pub fn add_class_method<F: ClassType>(&mut self) {
                                let _ = F::cls();
                            }
                            pub fn root<T: ClassType>(_name: &str, f: impl FnOnce(&mut ClassBuilder)) {
                                let _ = T::cls();
                                let mut b = ClassBuilder;
                                f(&mut b);
                            }
                        }

                        pub struct ClassBuilderHelper;
                        impl ClassBuilderHelper {
                            pub fn add_protocol_methods<P: ProtocolType + ?Sized>(&mut self) -> Option<usize> {
                                P::protocol().map(|p| p + 1)
                            }
                        }

                        pub fn register_root<F: ClassType>(b: Option<&mut ClassBuilder>, h: &mut ClassBuilderHelper) {
                            let _ = h.add_protocol_methods::<dyn MyProto>();
                            ClassBuilder::root::<F>("Demo", |_cls| {});
                            let _ = b.map(|mut this| this.add_class_method::<F>());
                        }
                        """.trimIndent(),
                ),
            )
        val rcFunctionsKt = out.entries.firstOrNull { it.key.endsWith("Rc.kt") }?.value
        assertNotNull(rcFunctionsKt, out.keys.toString())
        assertContains(rcFunctionsKt, "run<(RcTestObject, Sel) -> MutPtr> { RcTestObject::retain }")

        val builderStructsKt = out.entries.firstOrNull { it.key.endsWith("Builder.kt") }?.value
        assertNotNull(builderStructsKt, out.keys.toString())
        assertContains(builderStructsKt, "fun addProtocolMethods(")
        assertFalse("fun <P" in builderStructsKt, builderStructsKt)

        assertContains(builderStructsKt, "thisRef.addClassMethod<F>(clsFFn)")
    }

    @Test
    fun l3BlockLevelExternMacroExpansionInTests() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        #[cfg(test)]
                        mod tests {
                            pub struct NSObject;

                            #[test]
                            fn outside_impl_using_this() {
                                extern_methods!(
                                    #[unsafe(method(hash))]
                                    fn obj_hash(this: &NSObject) -> usize;
                                );
                                extern_protocol!(
                                    #[name = "NSObject"]
                                    unsafe trait Foo {}
                                );
                                let obj = NSObject;
                                let _ = obj_hash(&obj);
                            }
                        }
                        """.trimIndent(),
                ),
            )
        val testsKt = out.entries.firstOrNull { it.key.endsWith("SampleInlineTests.kt") }?.value
        assertNotNull(testsKt, out.keys.toString())
        assertContains(testsKt, "fun objHash(thisRef: NSObject): Usize")
        assertContains(testsKt, "objcMsgSend<Usize>(thisRef, \"hash\")")
        assertContains(testsKt, "interface Foo")
        assertFalse("externMethods(" in testsKt, testsKt)
        assertFalse("externProtocol(" in testsKt, testsKt)
    }

    @Test
    fun l4ScopeLocalSamCellAsPtrMultiHopDerefClosureReturnAndSubstituteReturn() {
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
                        use core::ops::Deref;

                        pub struct InnerMost;
                        impl InnerMost {
                            pub fn leaf_val(&self) -> usize { 9 }
                        }

                        pub struct Wrap1(pub InnerMost);
                        impl Deref for Wrap1 {
                            type Target = InnerMost;
                            fn deref(&self) -> &Self::Target { &self.0 }
                        }

                        pub struct Wrap2(pub Wrap1);
                        impl Deref for Wrap2 {
                            type Target = Wrap1;
                            fn deref(&self) -> &Self::Target { &self.0 }
                        }

                        pub struct Wrap3(pub Wrap2);
                        impl Deref for Wrap3 {
                            type Target = Wrap2;
                            fn deref(&self) -> &Self::Target { &self.0 }
                        }

                        pub struct Wrap4(pub Wrap3);
                        impl Deref for Wrap4 {
                            type Target = Wrap3;
                            fn deref(&self) -> &Self::Target { &self.0 }
                        }

                        pub struct Holder<T>(pub T);
                        impl<T> Holder<T> {
                            pub fn new(v: T) -> Self { Self(v) }
                            pub fn get_t(&self) -> &T { &self.0 }
                        }

                        pub fn as_inner_most(w: &Wrap4) -> &InnerMost {
                            w
                        }
                        """.trimIndent(),
                    "/crate/src/test_file.rs" to
                        """
                        use core::cell::Cell;
                        use crate::rc::{Holder, InnerMost};

                        pub struct LocalIvar;

                        pub fn pool<F: FnOnce() -> R, R>(f: F) -> R {
                            f()
                        }

                        pub fn take_cb(_cb: fn(&LocalIvar)) {}

                        pub fn exercise_l4(c: &Cell<u32>, h: Holder<InnerMost>) -> usize {
                            take_cb(|_x| {});
                            let v = unsafe { *c.as_ptr() };
                            let _n: u32 = v;
                            let kept = pool(|| h);
                            kept.get_t().leaf_val() + (v as usize)
                        }
                        """.trimIndent(),
                ),
            )
        val rcFunctionsKt = out.entries.firstOrNull { it.key.endsWith("Rc.kt") }?.value
        assertNotNull(rcFunctionsKt, out.keys.toString())
        assertContains(rcFunctionsKt, "w.deref().deref().deref().deref()")

        val functionsKt = out.entries.firstOrNull { it.key.endsWith("TestFile.kt") }?.value
        assertNotNull(functionsKt, out.keys.toString())
        assertContains(functionsKt, ".asPtr()).get()")
        assertContains(functionsKt, "kept.getT().leafVal()")
    }

    @Test
    fun l5NoTurbofishDowncastEmptyListExternalVariantAndQselfNumeric() {
        val out =
            runSampleKmpProject(
                files =
                    mapOf(
                        "/crate/src/lib.rs" to
                            """
                            pub mod traits;
                            pub mod convert;
                            """.trimIndent(),
                        "/crate/src/traits.rs" to
                            """
                            pub trait ClassType {
                                type Super;
                                fn cls() -> usize;
                            }

                            pub trait DowncastTarget: ClassType {}

                            pub struct AnyObject;
                            pub struct FakeSubclass;
                            impl ClassType for FakeSubclass {
                                type Super = AnyObject;
                                fn cls() -> usize { 1 }
                            }
                            impl DowncastTarget for FakeSubclass {}

                            pub struct Retained<T>(pub T);
                            impl<T> Retained<T> {
                                pub fn downcast<U: DowncastTarget>(self) -> Result<Retained<U>, Self> {
                                    let _ = U::cls();
                                    Err(self)
                                }
                            }

                            pub fn new_sub(r: Retained<AnyObject>) -> Retained<FakeSubclass> {
                                r.downcast().unwrap()
                            }

                            pub fn check_empty_list(v: Vec<usize>) -> bool {
                                v == &[]
                            }

                            pub fn check_str_into() -> &'static str {
                                "bitfield".into()
                            }

                            pub fn check_ext_enum() {
                                let _ = ext_enc::EncodingBox::BitField(64, None);
                            }
                            """.trimIndent(),
                        "/crate/src/convert.rs" to
                            """
                            pub trait ConvertArgument {
                                fn __from_defined_param(inner: Self) -> Self;
                            }

                            impl<T: Copy> ConvertArgument for T {
                                fn __from_defined_param(inner: Self) -> Self {
                                    inner
                                }
                            }

                            pub fn check_i8() -> i8 {
                                <i8 as ConvertArgument>::__from_defined_param(-3)
                            }
                            """.trimIndent(),
                    ),
                externalMetadata =
                    mapOf(
                        "/crate/deps/ext_enc/rust-kotlin-meta.json" to
                            """
                            {
                              "packageName": "io.github.kotlinmania.extenc",
                              "enumVariantTupleFieldTypes": {
                                "EncodingBox.BitField": ["UByte", "String?"]
                              }
                            }
                            """.trimIndent(),
                    ),
            )
        val traitsFunctionsKt = out.entries.firstOrNull { it.key.endsWith("Traits.kt") }?.value
        assertNotNull(traitsFunctionsKt, out.keys.toString())
        assertContains(traitsFunctionsKt, "r.downcast<AnyObject, FakeSubclass>({ FakeSubclass.cls() }).unwrap()")
        assertContains(traitsFunctionsKt, "RustArray.zeroed(0, PrimitiveLayouts.USIZE)")
        assertContains(traitsFunctionsKt, "= \"bitfield\"")

        val convertFunctionsKt = out.entries.firstOrNull { it.key.endsWith("Convert.kt") }?.value
        assertNotNull(convertFunctionsKt, out.keys.toString())
        assertContains(convertFunctionsKt, "(-3).toByte()")

        val fnParamSimpleTypes = linkedMapOf<String, List<String>>()
        ExternalKotlinSymbolWalker(
            sourceText =
                """
                package io.github.kotlinmania.extenc

                public sealed class EncodingBox {
                    public data class BitField(
                        public val field0: UByte,
                        public val field1: String?,
                    ) : EncodingBox()
                }
                """.trimIndent(),
            expectedCrateNs = "io.github.kotlinmania.extenc",
            pkgMapBySym = linkedMapOf("EncodingBox" to linkedSetOf()),
            twoFieldResultFns = linkedSetOf(),
            nullableReturnFns = linkedSetOf(),
            fnConstParams = linkedMapOf(),
            tupleStructArity = linkedMapOf(),
            enumVariantTypeArity = linkedMapOf(),
            unitEnumVariants = linkedSetOf(),
            companionExtensionPackages = linkedMapOf(),
            fnReturnTypes = linkedMapOf(),
            fnParamSimpleTypes = fnParamSimpleTypes,
            traitConstTypes = linkedMapOf(),
        ).scan()
        assertContains(fnParamSimpleTypes["EncodingBox.BitField"].orEmpty(), "UByte")
        val extEnumKt =
            translateRustSourceToKotlin(
                recognizeRust(
                    """
                    pub fn check_ext_enum() {
                        let _ = ext_enc::EncodingBox::BitField(64, None);
                    }
                    """.trimIndent(),
                ),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.sample",
                    packageName = "io.github.kotlinmania.sample",
                    crateNamespaces = mapOf("ext_enc" to "io.github.kotlinmania.extenc"),
                    externalCrateSymbolPackages =
                        mapOf("ext_enc" to mapOf("EncodingBox" to listOf("io.github.kotlinmania.extenc"))),
                    externalCrateFnParamSimpleTypes = fnParamSimpleTypes,
                ),
            )
        assertContains(extEnumKt, "EncodingBox.BitField(64u.toUByte(), null)")
    }
}
