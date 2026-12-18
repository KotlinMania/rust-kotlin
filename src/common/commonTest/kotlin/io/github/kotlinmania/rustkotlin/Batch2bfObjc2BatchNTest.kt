package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class Batch2bfObjc2BatchNTest {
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
                        ),
                ),
        )

    @Test
    fun n1DisambiguatedAsRefAndN2HashImportAndProtocolObjectHashHash() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        pub mod runtime;
                        pub mod traits;
                        """.trimIndent(),
                    "/crate/src/runtime.rs" to
                        """
                        use core::hash;

                        #[repr(C)]
                        pub struct AnyObject(u8);
                        #[repr(C)]
                        pub struct AnyClass(AnyObject);

                        impl AsRef<AnyClass> for AnyClass {
                            fn as_ref(&self) -> &AnyClass { self }
                        }

                        impl AsRef<AnyObject> for AnyClass {
                            fn as_ref(&self) -> &AnyObject { &self.0 }
                        }

                        pub trait NSObjectProtocol {
                            fn hash_method(&self) -> usize;
                        }

                        pub struct ProtocolObject<P: ?Sized>(core::marker::PhantomData<P>);

                        impl<P: ?Sized + NSObjectProtocol> ProtocolObject<P> {
                            pub fn hash(&self) -> usize { 42 }
                        }

                        impl<P: ?Sized + NSObjectProtocol> hash::Hash for ProtocolObject<P> {
                            fn hash<H: hash::Hasher>(&self, state: &mut H) {
                                <usize as hash::Hash>::hash(&self.hash(), state);
                            }
                        }

                        pub fn check_as_ref_and_hash(cls: &AnyClass, proto: &ProtocolObject<dyn NSObjectProtocol>) -> bool {
                            let obj: &AnyObject = cls.as_ref();
                            let mut hasher = core::hash::BuildHasherDefault::<core::hash::DefaultHasher>::new();
                            let h: usize = 123;
                            hash::Hash::hash(&h, &mut hasher);
                            hash::Hash::hash(proto, &mut hasher);
                            obj.0 == 0
                        }
                        """.trimIndent(),
                    "/crate/src/traits.rs" to
                        """
                        pub trait FooProto {}
                        """.trimIndent(),
                ),
            )
        val runtimeKt = out.getValue("/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/runtime/Runtime.kt")
        assertContains(runtimeKt, "val obj: AnyObject = cls.asRefAnyObject()")
        assertContains(runtimeKt, "import io.github.kotlinmania.rustlang.core.hash.hash")
        assertContains(runtimeKt, "proto.hashHash(hasher)")
    }

    @Test
    fun n3DefaultCellWitnessAndOwnedDoubleDeref() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to "pub mod defined_ivars;",
                    "/crate/src/defined_ivars.rs" to
                        """
                        use core::cell::Cell;
                        use core::fmt;
                        use core::ops::Deref;

                        pub struct NSObject(u8);
                        pub struct RcTestObject(u8);

                        pub struct ForDefinedSubclasses(pub NSObject);
                        impl Deref for ForDefinedSubclasses {
                            type Target = NSObject;
                            fn deref(&self) -> &Self::Target { &self.0 }
                        }
                        impl fmt::Debug for ForDefinedSubclasses {
                            fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                                fmt::Debug::fmt(&**self, f)
                            }
                        }

                        pub struct RcIvar {
                            superclass: ForDefinedSubclasses,
                        }
                        impl Deref for RcIvar {
                            type Target = NSObject;
                            fn deref(&self) -> &Self::Target { &self.superclass }
                        }
                        impl RcIvar {
                            pub fn ivars(&self) -> &Cell<Option<Retained<RcTestObject>>> {
                                loop {}
                            }
                        }

                        pub struct RcIvarSubclass {
                            superclass: RcIvar,
                        }
                        impl Deref for RcIvarSubclass {
                            type Target = RcIvar;
                            fn deref(&self) -> &Self::Target { &self.superclass }
                        }

                        pub struct Retained<T>(T);
                        impl<T> Deref for Retained<T> {
                            type Target = T;
                            fn deref(&self) -> &Self::Target { &self.0 }
                        }

                        pub trait DefinedClass {
                            type Ivars;
                        }
                        impl DefinedClass for RcIvar {
                            type Ivars = Cell<Option<Retained<RcTestObject>>>;
                        }

                        pub struct Alloc<T>(core::marker::PhantomData<T>);

                        pub fn init_no_finalize<T: DefinedClass>(_obj: Alloc<T>) -> T::Ivars
                        where
                            T::Ivars: Default,
                        {
                            Default::default()
                        }

                        pub fn use_cell_and_double_deref(obj2: Retained<RcIvarSubclass>) {
                            let _cell = init_no_finalize::<RcIvar>(Alloc(core::marker::PhantomData));
                            let _iv = (**obj2).ivars();
                        }
                        """.trimIndent(),
                ),
            )
        val combined = out.values.joinToString("\n")
        // N3a: nullable inner type produces { null } inside Cell.default(defaultTFn = { null })
        assertContains(combined, "Cell.default(defaultTFn = { null })")
        // N3b: &**self keeps single deref, while owned (**obj2).ivars() emits double deref
        assertContains(combined, "this.deref()")
        assertFalse(combined.contains("this.deref().deref()"), combined)
        assertContains(combined, "obj2.deref().deref().ivars()")
    }

    @Test
    fun n4RetainedTraitsAndMethodEncodingIterCollectResult() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        pub mod rc;
                        pub mod iter_mod;
                        """.trimIndent(),
                    "/crate/src/rc.rs" to
                        """
                        use core::ops::Deref;

                        pub struct Retained<T>(T);
                        impl<T> Deref for Retained<T> {
                            type Target = T;
                            fn deref(&self) -> &Self::Target { &self.0 }
                        }

                        pub trait DefaultRetained {
                            fn default_retained() -> Retained<Self> where Self: Sized;
                        }
                        impl<T: DefaultRetained> Default for Retained<T> {
                            fn default() -> Self {
                                T::default_retained()
                            }
                        }

                        pub trait RetainedIntoIterator {
                            type Item;
                            type IntoIter: Iterator<Item = Self::Item>;
                            fn retained_into_iter(this: Retained<Self>) -> Self::IntoIter where Self: Sized;
                        }
                        impl<T: RetainedIntoIterator> IntoIterator for Retained<T> {
                            type Item = T::Item;
                            type IntoIter = T::IntoIter;
                            fn into_iter(self) -> Self::IntoIter {
                                T::retained_into_iter(self)
                            }
                        }

                        pub trait RetainedFromIterator<T> {
                            fn retained_from_iter<I: IntoIterator<Item = T>>(iter: I) -> Retained<Self> where Self: Sized;
                        }
                        impl<T, U: RetainedFromIterator<T>> core::iter::FromIterator<T> for Retained<U> {
                            fn from_iter<I: IntoIterator<Item = T>>(iter: I) -> Self {
                                U::retained_from_iter(iter)
                            }
                        }

                        pub struct Collection;
                        pub struct Iter<'a>(&'a Collection);
                        impl<'a> Iterator for Iter<'a> {
                            type Item = u8;
                            fn next(&mut self) -> Option<u8> { None }
                        }
                        pub struct IntoIter(Retained<Collection>);
                        impl Iterator for IntoIter {
                            type Item = u8;
                            fn next(&mut self) -> Option<u8> { None }
                        }
                        impl DefaultRetained for Collection {
                            fn default_retained() -> Retained<Self> { Retained(Collection) }
                        }
                        impl<'a> IntoIterator for &'a Collection {
                            type Item = u8;
                            type IntoIter = Iter<'a>;
                            fn into_iter(self) -> Self::IntoIter { Iter(self) }
                        }
                        impl RetainedIntoIterator for Collection {
                            type Item = u8;
                            type IntoIter = IntoIter;
                            fn retained_into_iter(this: Retained<Self>) -> Self::IntoIter { IntoIter(this) }
                        }
                        impl RetainedFromIterator<u8> for Collection {
                            fn retained_from_iter<I: IntoIterator<Item = u8>>(_iter: I) -> Retained<Self> { Retained(Collection) }
                        }

                        pub fn exercise_retained_traits() {
                            let obj: Retained<Collection> = Default::default();
                            for _ in &*obj {}
                            for _ in &obj {}
                            for _ in obj {}
                            let _: Retained<Collection> = [1u8, 2u8].into_iter().collect();
                        }
                        """.trimIndent(),
                    "/crate/src/iter_mod.rs" to
                        """
                        pub struct ParseError;
                        pub struct EncodingIter;
                        impl Iterator for EncodingIter {
                            type Item = Result<u8, ParseError>;
                            fn next(&mut self) -> Option<Self::Item> { None }
                        }

                        pub fn collect_encodings() -> Vec<u8> {
                            EncodingIter.collect::<Result<_, _>>().unwrap_or_else(|_e| panic!("bad"))
                        }
                        """.trimIndent(),
                ),
            )
        val rcKt = out.getValue("/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/rc/Rc.kt")
        assertContains(rcKt, "where IntoIter : Iterable<Item>")
        assertFalse(rcKt.contains("where IntoIter : Iterator<Item>"), rcKt)
        assertContains(rcKt, "val obj: Retained<Collection> = defaultRetainedT({ Collection.defaultRetained() })")
        assertContains(rcKt, "obj.deref().intoIter()")
        assertContains(rcKt, "obj.intoIter({ wArg0 -> Collection.retainedIntoIter(wArg0) })")
        assertContains(rcKt, "fromIteratorFromIterRetainedU(")

        val iterKt = out.getValue("/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/itermod/IterMod.kt")
        assertContains(iterKt, "run<Result<Vec<UByte, Global>, ParseError>>")
        assertContains(iterKt, "is Result.Ok<*, *> -> collectAcc.push(collectItem.okValue())")
        assertContains(iterKt, "is Result.Err<*, *> -> return@run Result.Err<Vec<UByte, Global>, ParseError>(collectItem.errValue())")
    }

    @Test
    fun n5ExternProtocolPtrEqGenericDefineClassAllocatedAndN6StringFromUtf8() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/lib.rs" to
                        """
                        use core::ptr;

                        pub trait ProtocolType {
                            const NAME: &'static str;
                            fn protocol() -> Option<&'static str> { Some(Self::NAME) }
                            const __INNER: ();
                        }

                        macro_rules! extern_protocol {
                            (${'$'}(${'$'}tt:tt)*) => {};
                        }

                        pub struct AnyClass;
                        impl AnyClass {
                            pub fn as_ptr(&self) -> *const Self { self as *const Self }
                        }

                        pub trait ClassType {
                            fn class() -> AnyClass;
                        }

                        pub struct Allocated<T>(*mut T);
                        impl<T> Allocated<T> {
                            pub fn new(ptr: *mut T) -> Self { Self(ptr) }
                        }

                        pub fn check_n5_and_n6(cls: *const AnyClass, item: &AnyClass, bytes: Vec<u8>) {
                            let _eq = ptr::eq(cls, item);
                            let _alloc = Allocated::new(ptr::null_mut());
                            let _s = String::from_utf8(bytes).unwrap();
                            extern_protocol!(
                                #[name = "NSObject"]
                                pub unsafe trait Foo {}
                            );
                            let _n = Foo::NAME;

                            struct GenericDefineClass<T>(T);
                            impl<T> ClassType for GenericDefineClass<T> {
                                fn class() -> AnyClass { AnyClass }
                            }
                            impl<T> GenericDefineClass<T> {
                                extern "C" fn generic(&self, _cmd: u32) {}
                            }
                            let _fp = <GenericDefineClass<()>>::generic as unsafe extern "C" fn(_, _);
                        }
                        """.trimIndent(),
                ),
            )
        val combined = out.values.joinToString("\n")
        assertContains(combined, "eq(cls, NonNull.from(item).asPtr().asConstPtr())")
        assertContains(combined, "Allocated.new<Any?>(MutPtr(0L))")
        assertContains(combined, "import io.github.kotlinmania.rustlang.alloc.string.fromUtf8String")
        assertContains(combined, "fromUtf8String(bytes).unwrap()")
        assertContains(combined, "public companion object : ProtocolType")
        assertContains(combined, "public override val NAME: String = \"NSObject\"")
        assertContains(combined, "override fun cls(): AnyClass = Companion.cls<T>()")
        assertContains(combined, "GenericDefineClass")
        assertFalse(combined.contains("GenericDefineClass.generic"), combined)
    }

    @Test
    fun oBatchRefinesFromRawAnyNullAssocItemCollectCoreHashAndAsRefElemPtrCoercion() {
        val out =
            runSampleKmpProject(
                mapOf(
                    "/crate/src/retained.rs" to
                        """
                        use core::ptr::NonNull;

                        pub struct Retained<T>(NonNull<T>);
                        impl<T> Retained<T> {
                            pub unsafe fn new_nonnull(ptr: NonNull<T>) -> Self { Self(ptr) }
                            pub unsafe fn from_raw(ptr: *mut T) -> Option<Self> {
                                NonNull::new(ptr).map(|ptr| Self::new_nonnull(ptr))
                            }
                        }
                        """.trimIndent(),
                    "/crate/src/method_iter.rs" to
                        """
                        pub struct EncodingBox;
                        pub struct EncodingParseError;
                        pub struct MethodEncodingIter;
                        impl Iterator for MethodEncodingIter {
                            type Item = Result<(EncodingBox, Option<isize>), EncodingParseError>;
                            fn next(&mut self) -> Option<Self::Item> { None }
                        }
                        pub fn collect_encodings() -> Vec<(EncodingBox, Option<isize>)> {
                            MethodEncodingIter.collect::<Result<_, _>>().unwrap_or_else(|_e| panic!("bad"))
                        }
                        """.trimIndent(),
                    "/crate/src/hash_mod.rs" to
                        """
                        use std::collections::hash_map::DefaultHasher;
                        use std::hash::Hash;

                        pub fn hash_int() {
                            let integer = 5;
                            let mut hasher = DefaultHasher::new();
                            integer.hash(&mut hasher);
                        }
                        """.trimIndent(),
                    "/crate/src/define_mod.rs" to
                        """
                        use core::ptr;

                        #[repr(transparent)]
                        pub struct AnyClass(*const ());
                        impl AnyClass {
                            pub fn classes() -> impl AsRef<[&'static AnyClass]> { Vec::new() }
                        }

                        pub fn is_present(cls: *const AnyClass, items: impl AsRef<[&'static AnyClass]>) -> bool {
                            items.as_ref().iter().any(|item| ptr::eq(cls, *item))
                        }

                        pub fn is_present_classes(cls: *const AnyClass) -> bool {
                            AnyClass::classes().iter().any(|item| ptr::eq(cls, *item))
                        }
                        """.trimIndent(),
                ),
            )
        val retainedKt = out.getValue("/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/retained/Retained.kt")
        assertContains(retainedKt, "Retained.newNonnull(ptr1)")
        assertFalse(retainedKt.contains("Retained.newNonnull<Any?>"), retainedKt)

        val methodIterKt = out.getValue("/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/methoditer/MethodIter.kt")
        assertContains(methodIterKt, "run<Result<Vec<Pair<EncodingBox, Isize?>, Global>, EncodingParseError>>")

        val hashKt = out.getValue("/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/hashmod/HashMod.kt")
        assertContains(hashKt, "import io.github.kotlinmania.rustlang.core.hash.hash")

        val defineKt = out.getValue("/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/definemod/DefineMod.kt")
        assertContains(defineKt, "items.asRef().any({ item -> eq(cls, NonNull.from(item).asPtr().asConstPtr()) })")
        assertContains(defineKt, "AnyClass.classes().asRef().any({ item -> eq(cls, NonNull.from(item).asPtr().asConstPtr()) })")
    }
}
