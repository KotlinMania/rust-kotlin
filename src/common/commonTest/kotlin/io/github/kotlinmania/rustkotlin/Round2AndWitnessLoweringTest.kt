package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Round2AndWitnessLoweringTest {
    private val stdHeader =
        FileHeaderContext(
            crateNamespaces =
                mapOf(
                    "core" to "io.github.kotlinmania.rustlang.core",
                    "alloc" to "io.github.kotlinmania.rustlang.alloc",
                    "std" to "io.github.kotlinmania.rustlang.std",
                ),
        )

    @Test
    fun wildcardBareFnLocalOmitsExplicitTypeAndForwardsLayoutToLambda() {
        val rust =
            """
            pub struct NonNull<T>(*mut T);

            pub unsafe fn dealloc<T>(ptr: NonNull<u8>, _cmd: usize) -> usize {
                let _ = ptr;
                core::mem::size_of::<T>()
            }

            pub fn setup_dealloc<T>() -> usize {
                let func: unsafe extern "C-unwind" fn(_, _) -> _ = dealloc::<T>;
                let _ = func;
                1
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), stdHeader)
        assertFalse("(Any?, Any?)" in kt, "Wildcard fn ptr should not emit (Any?, Any?):\n$kt")
        assertContains(kt, "arg0: NonNull")
        assertContains(kt, "typeLayoutT = typeLayoutT")
        assertContains(kt, "fun <T> setupDealloc(typeLayoutT: TypeLayout<T>")
    }

    @Test
    fun blanketImplConstLoweredToHelperAndPropagatesLayoutAndWitnesses() {
        val rust =
            """
            trait Log2Alignment {
                const LOG2_ALIGNMENT: u8;
            }

            impl<T> Log2Alignment for T {
                const LOG2_ALIGNMENT: u8 = core::mem::align_of::<T>() as u8;
            }

            pub fn log2_for<T>() -> u8 {
                T::LOG2_ALIGNMENT
            }

            pub trait NamedClass {
                const NAME: &'static str;
            }

            trait IsOkClass {
                const IS_OK: bool;
            }

            impl<T: NamedClass> IsOkClass for T {
                const IS_OK: bool = T::NAME == "NSObject";
            }

            pub fn check_is_ok<T: NamedClass>() -> bool {
                <T as IsOkClass>::IS_OK
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), stdHeader)
        assertContains(kt, "fun <T> blanketLog2AlignmentLog2Alignment(typeLayoutT: TypeLayout<T>")
        assertFalse("val LOG2_ALIGNMENT: UByte =" in kt, "Blanket impl const must not emit top-level val:\n$kt")
        assertContains(kt, "blanketLog2AlignmentLog2Alignment<T>(typeLayoutT = typeLayoutT)")
        assertContains(kt, "blanketIsOkClassIsOk")
        assertFalse("= false" in kt, "Blanket impl const must not synthesize fake defaulted witness:\n$kt")
        assertContains(kt, "nameTVal: String")
    }

    @Test
    fun blanketHelperWithLiftedAssocPropagatesIvarsLayout() {
        val rust =
            """
            pub trait DefinedClass {
                type Ivars;
                fn ivars_offset() -> isize;
            }

            pub trait DefinedHelper {
                const HAS_IVARS: bool;
            }

            impl<T: DefinedClass> DefinedHelper for T {
                const HAS_IVARS: bool = core::mem::size_of::<T::Ivars>() > 0;
            }

            pub fn has_ivars_for<T: DefinedClass>() -> bool {
                T::HAS_IVARS
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), stdHeader)
        assertContains(kt, "fun <Ivars, T : DefinedClass<Ivars>> blanketDefinedHelperHasIvars(typeLayoutIvars: TypeLayout<Ivars>")
        assertContains(kt, "fun <Ivars, T : DefinedClass<Ivars>> hasIvarsFor(typeLayoutIvars: TypeLayout<Ivars>")
        assertContains(kt, "blanketDefinedHelperHasIvars<Ivars, T>(typeLayoutIvars = typeLayoutIvars)")
    }

    @Test
    fun traitDefaultMethodSelfConstUsesThisReceiver() {
        val rust =
            """
            pub trait ProtocolLike {
                const NAME: &'static str;

                fn name_len(&self) -> usize {
                    Self::NAME.len()
                }
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), stdHeader)
        assertContains(kt, "this.NAME")
        assertFalse("ProtocolLike.NAME" in kt, "Trait default body should reference this.NAME, not ProtocolLike.NAME:\n$kt")
    }

    @Test
    fun debugAssertionsDisabledByDefaultConsistentlyBetweenCfgItemAndMacro() {
        val rust =
            """
            #[cfg(debug_assertions)]
            static DEBUG_ONLY: u32 = 1;

            pub fn is_debug() -> bool {
                cfg!(debug_assertions)
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), stdHeader)
        assertFalse("DEBUG_ONLY" in kt, "debug_assertions cfg item must be omitted when cfg!(debug_assertions) is false:\n$kt")
        assertContains(kt, "return false")
    }

    @Test
    fun escapingUnsafeCellUsesAddressableLocalAndCollectionsAndOptionDestructureWork() {
        val rust =
            """
            use std::ffi::CStr;
            use std::sync::OnceLock;

            pub fn cell_ptr() -> *mut i32 {
                let inner = Box::new(core::cell::UnsafeCell::new(core::ptr::null_mut::<i32>()));
                inner.get()
            }

            pub fn sum_pairs(pair_opt: Option<(i32, i32)>) -> Option<i32> {
                pair_opt.map(|(a, b)| a + b)
            }

            pub fn cached_val(lock: &OnceLock<u32>) -> u32 {
                *lock.get_or_init(|| 42u32)
            }

            pub fn str_and_cstr(s: &str, cstr: &CStr) -> (&str, &[u8], usize) {
                let trimmed = s.trim_start_matches('x');
                let bytes = cstr.to_bytes();
                let lossy = cstr.to_string_lossy();
                (trimmed, bytes, lossy.len())
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), stdHeader)
        assertContains(kt, "AddressableLocal")
        assertContains(kt, ".asMutPtr()")
        assertContains(kt, "trimStart")
        assertTrue("getOrInit" in kt, "Expected OnceLock.getOrInit in:\n$kt")
    }

    @Test
    fun multiHopPubUseAndImplIntoIteratorLowerCleanly() {
        val sources =
            mapOf(
                "/crate/src/lib.rs" to
                    """
                    mod inner;
                    pub mod reexport {
                        pub use super::inner::helper_num;
                    }
                    pub use reexport::helper_num;
                    pub fn consume_iter(items: impl IntoIterator<Item = &'static str>) -> usize {
                        let mut count = 0usize;
                        for _item in items {
                            count += 1;
                        }
                        count
                    }
                    """.trimIndent(),
                "/crate/src/inner.rs" to
                    """
                    pub fn helper_num() -> u32 {
                        7
                    }
                    """.trimIndent(),
            )
        val out =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", "/crate/src"),
                sources = sources,
                dirRoot = "/crate/src",
            )
        val joined = out.values.joinToString("\n")
        assertContains(joined, "Iterable<String>")
        assertTrue(out.keys.any { it.endsWith(".kt") })
    }

    @Test
    fun batch1aGenericMatchCastsPointerCoercionsAndCrossFileExtensionsWork() {
        val singleRust =
            """
            use std::ffi::{CStr, CString};
            use core::cell::UnsafeCell;
            use core::marker::PhantomData;
            use core::num::ParseIntError;
            use core::ptr::NonNull;

            pub enum OtherEnum {
                None,
            }

            pub enum Gen<'a, E> {
                Pair(u8, Option<&'a (u64, E)>),
                Ref(&'a E),
                NoneInvalid,
            }

            impl<'a, E> Gen<'a, E> {
                pub fn inspect_gen(&self) -> u64 {
                    use Gen::*;
                    match self {
                        Pair(sz, None) => *sz as u64,
                        Pair(_, Some((off, _item))) => *off,
                        Ref(item) => {
                            let _used = item;
                            1
                        }
                        NoneInvalid => 0,
                    }
                }
            }

            #[repr(C)]
            pub struct OpaqueHandle {
                _priv: [u8; 0],
            }

            #[repr(C)]
            pub struct Wrapper {
                pub inner: *const OpaqueHandle,
            }

            extern "C" {
                fn ext_get(name: *const i8) -> *const OpaqueHandle;
            }

            impl Wrapper {
                pub fn fetch(name: *const i8) -> &'static Wrapper {
                    let ptr: *const Wrapper = unsafe { ext_get(name) }.cast();
                    unsafe { &*ptr }
                }

                pub fn into_mut(&self) -> *mut Self {
                    let ptr: *const Self = self;
                    ptr as _
                }
            }

            pub struct IvarHost;
            impl IvarHost {
                pub unsafe fn ivar_at<T>(ptr: NonNull<Self>, _off: isize) -> NonNull<T> {
                    ptr.cast()
                }
                pub unsafe fn read_ivar<I>(ptr: NonNull<Self>) -> NonNull<I> {
                    Self::ivar_at::<I>(ptr, 4)
                }
            }

            #[repr(transparent)]
            pub struct TransparentWeak<T> {
                inner: Box<UnsafeCell<*mut T>>,
                marker: PhantomData<T>,
            }

            extern "C" {
                fn destroy_weak(ptr: *mut *mut OpaqueHandle);
            }

            impl<T> Drop for TransparentWeak<T> {
                fn drop(&mut self) {
                    unsafe { destroy_weak(self.inner.get() as *mut *mut OpaqueHandle) };
                }
            }

            pub unsafe fn parse_cstr_utf8(p: *mut i8) -> &'static str {
                let cstr = CStr::from_ptr(p);
                core::str::from_utf8(cstr.to_bytes()).unwrap()
            }

            pub fn parse_layout_int(s: &str) -> Result<Option<isize>, ParseIntError> {
                if s.is_empty() {
                    return Ok(None);
                }
                s.parse().map(Some)
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(singleRust), stdHeader)
        assertTrue("Gen.None" !in kt, "Did not expect bogus Gen.None in:\n$kt")
        assertContains(kt, "is Gen.Pair")
        assertContains(kt, "is Gen.Ref")
        assertTrue("extGet(name).inner" !in kt, "Did not expect .inner on raw pointer .cast() in:\n$kt")
        assertTrue("ivarAt<I>" !in kt, "Expected orphan type arg <I> to be stripped in:\n$kt")
        assertContains(kt, "CStr.fromPtr((p).asConstPtr())")
        assertContains(kt, "fromUtf8")
        assertContains(kt, "ParseIntError(IntErrorKind.InvalidDigit)")

        val splitSources =
            mapOf(
                "/crate/src/lib.rs" to
                    """
                    mod ext_def;
                    mod caller;
                    """.trimIndent(),
                "/crate/src/ext_def.rs" to
                    """
                    pub trait Marker {}
                    pub enum BoxedHelper<E> {
                        One(E),
                    }
                    impl<E: Marker> BoxedHelper<E> {
                        pub fn measure(&self) -> usize {
                            0
                        }
                    }
                    pub struct BoxedWrapper;
                    impl BoxedWrapper {
                        pub fn wrap<E>(v: E) -> BoxedHelper<E> {
                            BoxedHelper::One(v)
                        }
                    }
                    """.trimIndent(),
                "/crate/src/caller.rs" to
                    """
                    use crate::ext_def::{BoxedWrapper, Marker};
                    pub struct Concrete;
                    impl Marker for Concrete {}
                    pub fn run_measure(v: Concrete) -> usize {
                        BoxedWrapper::wrap(v).measure()
                    }
                    """.trimIndent(),
            )
        val out =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", "/crate/src"),
                sources = splitSources,
                dirRoot = "/crate/src",
            )
        val callerKt = out.entries.first { it.key.endsWith("Caller.kt") }.value
        assertContains(callerKt, "import io.github.kotlinmania.sample.crate.src.extdef.measure")
    }

    @Test
    fun batch1bTupleReassignCfgStructOrderingInterpolatedPtrAndCrossFileMetadataWork() {
        val singleRust =
            """
            use core::cmp::Ordering;
            use core::marker::PhantomData;
            use core::cell::UnsafeCell;

            #[repr(transparent)]
            pub struct SyncCell<T: ?Sized> {
                inner: UnsafeCell<T>,
            }

            impl<T> SyncCell<T> {
                pub const fn new(value: T) -> Self {
                    Self { inner: UnsafeCell::new(value) }
                }
            }

            pub struct Pool;
            pub struct PoolGuard<'p> {
                #[cfg(all(debug_assertions, not(feature = "unstable-autoreleasesafe")))]
                inner: Option<&'p Pool>,
                #[cfg(not(all(debug_assertions, not(feature = "unstable-autoreleasesafe"))))]
                inner: PhantomData<&'p Pool>,
            }

            impl<'p> PoolGuard<'p> {
                pub fn make(_inner: Option<&'p Pool>) -> Self {
                    Self {
                        #[cfg(all(debug_assertions, not(feature = "unstable-autoreleasesafe")))]
                        inner: _inner,
                        #[cfg(not(all(debug_assertions, not(feature = "unstable-autoreleasesafe"))))]
                        inner: PhantomData,
                    }
                }
                pub unsafe fn ptr_as_ref<T: ?Sized>(self, ptr: *const T) -> &'p T {
                    unsafe { &*ptr }
                }
            }

            pub fn strip_prefix_mut(mut selector: &[u8]) -> usize {
                (selector, _) = match selector {
                    [b'a', rest @ ..] => (rest, true),
                    _ => (selector, false),
                };
                selector.len()
            }

            #[derive(PartialEq, Eq)]
            pub struct Ver(pub u32);

            impl PartialOrd for Ver {
                fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
                    self.0.partial_cmp(&other.0)
                }
            }

            pub fn ver_le(a: Ver, b: Ver) -> bool {
                a <= b
            }

            pub unsafe fn panic_with_ptr_interp<T>(ptr: *const T) -> &'static T {
                let r = unsafe { ptr.as_ref() };
                r.unwrap_or_else(|| panic!("invalid object {ptr:?}"))
            }

            pub struct SizeField;
            impl SizeField {
                pub fn opt_size(&self) -> Option<usize> {
                    Some(4)
                }
            }

            pub fn sum_and_max_opt(items: &[Option<usize>], fields: &[SizeField]) -> (Option<usize>, Option<usize>, Option<usize>, Option<usize>) {
                let s = items.iter().map(|x| *x).sum();
                let m = items.iter().map(|x| *x).max().flatten();
                let fs = fields.iter().map(|f| f.opt_size()).sum();
                let fm = fields.iter().map(|f| f.opt_size()).max().flatten();
                (s, m, fs, fm)
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(singleRust), stdHeader)
        assertContains(kt, "UnsafeCell.new(layout.readNative(ptr.rawAddress), layout)")
        assertContains(kt, "PoolGuard(inner = PhantomData())")
        assertContains(kt, "var selector = selector")
        assertContains(kt, "public open operator fun compareTo(other: Ver): Int")
        assertTrue("ConstPtr<" !in kt, "Did not expect unstripped ConstPtr<...> in interpolated panic:\n$kt")
        assertContains(kt, "r ?: error(")
        assertContains(kt, "optElems.fold(Usize.ZERO) { sum, item -> sum + item!! }")
        assertContains(kt, ".filterNotNull().maxOrNull()")

        val splitSources =
            mapOf(
                "/crate/src/lib.rs" to
                    """
                    mod types;
                    mod consumer;
                    """.trimIndent(),
                "/crate/src/types.rs" to
                    """
                    use core::ffi::CStr;

                    #[derive(Clone, Copy)]
                    pub enum Prim { IntKind }
                    impl Prim {
                        pub fn equivalents(&self) -> &[Self] { &[] }
                        pub fn tag(&self) -> i32 { 1 }
                    }

                    pub enum Helper<E> {
                        Primitive(Prim),
                        Other(E),
                    }
                    impl<E: ?Sized> Helper<E> {
                        pub fn sized_helper_method(&self) -> usize { 0 }
                    }

                    pub struct BoxErr;
                    pub struct ParseErr;
                    impl From<BoxErr> for ParseErr {
                        fn from(_: BoxErr) -> Self { ParseErr }
                    }
                    impl ParseErr {
                        pub fn decode(flag: bool) -> Result<i32, BoxErr> {
                            if flag { Ok(1) } else { Err(BoxErr) }
                        }
                    }

                    pub struct EncIter<'a> { pub raw: &'a str }
                    impl<'a> Iterator for EncIter<'a> {
                        type Item = Result<i32, BoxErr>;
                        fn next(&mut self) -> Option<Self::Item> { Some(Ok(1)) }
                    }
                    impl<'a> EncIter<'a> {
                        pub fn step(&mut self) -> Result<i32, BoxErr> { Ok(1) }
                    }

                    pub struct Klass;
                    impl Klass {
                        pub fn make_iter() -> EncIter<'static> { EncIter { raw: "" } }
                        pub fn lookup(&self, _name: &CStr) -> usize { 0 }
                    }
                    pub fn accept_cstr(_name: &CStr) -> usize { 0 }
                    pub struct Guard;
                    impl Guard {
                        pub fn ptr_as_ref(&self, _ptr: *const u8) -> usize { 0 }
                    }
                    """.trimIndent(),
                "/crate/src/consumer.rs" to
                    """
                    use crate::types::{accept_cstr, EncIter, Guard, Helper, Klass, ParseErr};
                    use std::ffi::CString;

                    pub fn match_helper_tag(h: Helper<i32>) -> i32 {
                        match h {
                            Helper::Primitive(prim) => prim.equivalents().iter().map(|p| p.tag()).next().unwrap_or(0),
                            Helper::Other(v) => v,
                        }
                    }

                    pub fn check_try_and_deref(k: Klass, g: Guard, p: *mut u8) -> Result<i32, ParseErr> {
                        let mut iter = Klass::make_iter();
                        let a = iter.step()?;
                        let b = match iter.next() {
                            Some(res) => res?,
                            None => 0,
                        };
                        let name = CString::new("abc").unwrap();
                        let _ = accept_cstr(&name);
                        let _ = k.lookup(&name);
                        let _ = g.ptr_as_ref(p);
                        Ok(a + b)
                    }
                    """.trimIndent(),
            )
        val out =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", "/crate/src"),
                sources = splitSources,
                dirRoot = "/crate/src",
            )
        val consumerKt = out.entries.first { it.key.endsWith("Consumer.kt") }.value
        assertTrue(
            "import io.github.kotlinmania.sample.crate.src.types.sizedHelperMethod" !in consumerKt,
            "Did not expect ?Sized bound to trigger companion extension import:\n$consumerKt",
        )
        assertContains(consumerKt, "prim\n                .equivalents()\n                .map(")
        assertContains(consumerKt, "acceptCstr(name.deref())")
        assertContains(consumerKt, "k.lookup(name.deref())")
        assertContains(consumerKt, "g.ptrAsRef((p).asConstPtr())")
    }

    @Test
    fun batch2aReceiverlessImplGenericArgsPascalLocalsAndUnsafeCellGetWork() {
        val singleRust =
            """
            use core::cell::UnsafeCell;
            use core::ffi::CStr;

            pub struct SyncBox<T> {
                value: UnsafeCell<T>,
            }

            impl<T> SyncBox<T> {
                pub fn get_ptr(&self) -> *mut T {
                    self.value.get()
                }
            }

            pub fn call_pascal_local_and_closure_bytes(make_fn: fn(i32) -> i32) -> usize {
                let CFCreateFn = make_fn;
                let _ = CFCreateFn(7);
                let _ = CStr::from_bytes_with_nul(b"abc\0");
                let accept_bytes = |xs: &[u8]| xs.len();
                accept_bytes(b"hello\0")
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(singleRust), stdHeader)
        assertContains(kt, "return this.value.fieldStorage")
        assertContains(kt, "val cFCreateFn = makeFn")
        assertContains(kt, "cFCreateFn(7)")
        assertContains(kt, "CStr.fromBytesWithNul(SliceRef.staticBytes(\"abc\\u0000\"))")
        assertContains(kt, "acceptBytes(SliceRef.staticBytes(\"hello\\u0000\"))")

        val splitSources =
            mapOf(
                "/crate/src/lib.rs" to
                    """
                    mod defs;
                    mod use_site;
                    """.trimIndent(),
                "/crate/src/defs.rs" to
                    """
                    pub trait Bound {}
                    pub struct Wrap<T>(pub T);
                    impl<T: Bound> Wrap<T> {
                        pub fn retain_ptr(_v: *const T) -> *const T { _v }
                    }
                    pub struct ConcreteTag;
                    pub enum Tagged<'a, E> {
                        Empty(&'a E),
                        Pair(ConcreteTag, E),
                    }
                    impl<E> Tagged<'_, E> {
                        pub fn make(_e: E) -> Tagged<'static, ConcreteTag> {
                            Tagged::Pair(ConcreteTag, ConcreteTag)
                        }
                    }
                    """.trimIndent(),
                "/crate/src/use_site.rs" to
                    """
                    use crate::defs::{Bound, ConcreteTag, Tagged, Wrap};
                    pub struct Item;
                    impl Bound for Item {}
                    pub fn run_check(ptr: *const Item, e: ConcreteTag) -> usize {
                        let _ = Wrap::<Item>::retain_ptr(ptr);
                        match Tagged::<ConcreteTag>::make(e) {
                            Tagged::Empty(_) => 1,
                            Tagged::Pair(_, x) => { let _ = x; 2 }
                        }
                    }
                    """.trimIndent(),
            )
        val out =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", "/crate/src"),
                sources = splitSources,
                dirRoot = "/crate/src",
            )
        val useSiteKt = out.entries.first { it.key.endsWith("UseSite.kt") }.value
        assertTrue(
            "import io.github.kotlinmania.sample.crate.src.defs.retainPtr" !in useSiteKt,
            "Did not expect receiverless inherent impl to register top-level companion extension import:\n$useSiteKt",
        )
        assertContains(useSiteKt, "is Tagged.Pair")
    }

    @Test
    fun batch2bMixedImplDefaultEnumArgsLoopVecTryIntoShadowingAndListCoercionWork() {
        val singleRust =
            """
            pub enum ParseInner {
                Empty,
                Boxed(i32),
            }

            pub enum ErrKind {
                TooLarge,
            }

            pub enum BoxNode {
                BitField(u8),
            }

            impl ParseInner {
                fn next_tok(&mut self) -> Result<ParseInner, ErrKind> { Ok(ParseInner::Empty) }
            }

            pub fn parse_loop_and_vec(s: &str, flag: bool, val_u64: u64) -> Result<(bool, Vec<i32>, BoxNode), ErrKind> {
                let _p = s.as_ptr();
                let found = loop {
                    if flag {
                        break true;
                    } else {
                        break false;
                    }
                };
                let mut items = Vec::new();
                let mut parser = ParseInner::Empty;
                if let Ok(inner) = parser.next_tok() {
                    match inner {
                        ParseInner::Empty => {}
                        ParseInner::Boxed(v) => items.push(v),
                    }
                }
                let size = val_u64.try_into().map_err(|_| ErrKind::TooLarge)?;
                Ok((found, items, BoxNode::BitField(size)))
            }

            pub fn accept_bytes(_xs: &[u8]) -> usize { _xs.len() }

            pub fn call_with_slice_array() -> usize {
                let mut buf = [0u8; 8];
                let part = &buf[..4];
                accept_bytes(part)
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(singleRust), stdHeader)
        assertContains(kt, "val p = stackFrame.allocPtr(s)")
        assertContains(kt, "val found = run loopBlock")
        assertContains(kt, "return@loopBlock0 true")
        assertContains(kt, "val items = Vec.new<Int>(PrimitiveLayouts.I32)")
        assertContains(kt, "UByte.tryFrom(valU64)")
        assertContains(kt, "acceptBytes(part)")

        val splitSources =
            mapOf(
                "/crate/src/lib.rs" to
                    """
                    mod helper;
                    mod consumer;
                    """.trimIndent(),
                "/crate/src/helper.rs" to
                    """
                    pub trait Bound {}
                    pub struct Mixed<T: ?Sized>(pub *const T);
                    impl<T: ?Sized + Bound> Mixed<T> {
                        pub fn from_raw(_p: *const T) -> Self { Mixed(_p) }
                        pub fn ptr_val(&self) -> *const T { self.0 }
                    }

                    pub struct DefaultTag;
                    pub trait EncTrait {
                        fn helper(&self) -> EncHelper<'_, Self>;
                    }
                    pub enum EncHelper<'a, E = DefaultTag> {
                        Leaf(&'a E),
                        Pair(u8, Option<&'a (u64, E)>),
                    }
                    impl EncHelper<'_> {
                        pub fn make_default(x: &DefaultTag) -> Self { EncHelper::Leaf(x) }
                    }
                    impl EncTrait for DefaultTag {
                        fn helper(&self) -> EncHelper<'_, Self> { EncHelper::make_default(self) }
                    }
                    pub struct ParseError;
                    """.trimIndent(),
                "/crate/src/consumer.rs" to
                    """
                    use crate::helper::{Bound, DefaultTag, EncHelper, EncTrait, Mixed, ParseError};
                    pub struct Target;
                    impl Bound for Target {}
                    pub enum WrapError {
                        ParseError(ParseError),
                    }
                    impl From<ParseError> for WrapError {
                        fn from(e: ParseError) -> Self { Self::ParseError(e) }
                    }
                    pub fn use_mixed(p: *const Target, d: &DefaultTag) -> &DefaultTag {
                        let _ = Mixed::<Target>::from_raw(p);
                        match EncHelper::make_default(d) {
                            EncHelper::Leaf(x) => x,
                            EncHelper::Pair(_, Some((_, t))) => t,
                            EncHelper::Pair(_, None) => d,
                        }
                    }
                    pub fn use_trait_helper(d: &DefaultTag) -> &DefaultTag {
                        match d.helper() {
                            EncHelper::Leaf(x) => x,
                            EncHelper::Pair(_, Some((_, t))) => t,
                            EncHelper::Pair(_, None) => d,
                        }
                    }
                    """.trimIndent(),
            )
        val out =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", "/crate/src"),
                sources = splitSources,
                dirRoot = "/crate/src",
            )
        val consumerKt = out.entries.first { it.key.endsWith("Consumer.kt") }.value
        assertTrue(
            "import io.github.kotlinmania.sample.crate.src.helper.fromRaw" !in consumerKt,
            "Did not expect mixed receiver+static inherent impl to register top-level companion import:\n$consumerKt",
        )
        assertTrue(
            "import io.github.kotlinmania.sample.crate.src.helper.helper" !in consumerKt,
            "Did not expect TraitItem.Fn name to trigger spurious helper import:\n$consumerKt",
        )
        assertContains(consumerKt, "public data class ParseError(\n        public var value: io.github.kotlinmania.sample.crate.src.helper.ParseError,\n    )")
        assertContains(consumerKt, "public fun from(e: io.github.kotlinmania.sample.crate.src.helper.ParseError): WrapError")
        assertContains(consumerKt, "is EncHelper.Pair")

        val extRust =
            """
            use core::ffi::CStr;
            use core::sync::atomic::{AtomicU32, Ordering};

            pub fn check_ext(a: &AtomicU32) -> bool {
                let version = a.load(Ordering::Relaxed);
                let mut arr = [0u8; 4];
                let _ = arr.as_mut_ptr();
                let part = &arr[..2];
                let _ = CStr::from_bytes_until_nul(part);
                let _ = CStr::from_bytes_until_nul(&[0u8; 4]);
                version == 0
            }
            """.trimIndent()
        val extHeader =
            stdHeader.copy(
                externalCrateFnReturnTypes = mapOf("AtomicU32.load" to "UInt"),
                externalCrateFnParamSimpleTypes = mapOf("CStr.fromBytesUntilNul#1" to listOf("List<UByte>")),
            )
        val extKt = translateRustSourceToKotlin(recognizeRust(extRust), extHeader)
        assertContains(extKt, "version == 0u")
        assertContains(extKt, "CStr.fromBytesUntilNul(part)")
        assertContains(extKt, "CStr.fromBytesUntilNul(RustArray.zeroed(4, PrimitiveLayouts.U8))")
    }

    @Test
    fun batch2cStdlibShadowingLoopUnreachableExternMacrosTupleStructFromTests() {
        val rustSrc =
            """
            use alloc::string::String;
            use core::sync::atomic::{AtomicU32, Ordering};

            pub enum EncodingBox {
                String,
                Struct(String),
            }

            pub struct Ver {
                pub major: u16,
                pub minor: u8,
            }

            pub fn check_all(bytes: &[u8]) -> bool {
                let min = if true { (11, 0) } else { (10, 12) };
                let _v = Ver { major: min.0, minor: min.1 };
                static CUR_VER: AtomicU32 = AtomicU32::new(0);
                let version = CUR_VER.load(Ordering::Relaxed);
                let _b: bool = version == 0;
                type Boolean = u8;
                let flag: Boolean = 0;
                let _ = flag != 0;
                let has_items = loop {
                    if bytes.is_empty() {
                        break false;
                    }
                    break true;
                };
                has_items
            }
            """.trimIndent()
        val stdHeader =
            FileHeaderContext(
                portLintSourcePath = "batch2c.rs",
                packageName = "io.github.kotlinmania.sample",
                crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core", "alloc" to "io.github.kotlinmania.rustlang.alloc"),
                externalCompanionExtensionPackages = mapOf("UByte.ENCODING" to listOf("io.github.kotlinmania.sample.enc")),
                externalCrateFnReturnTypes = mapOf("AtomicU32.load" to "UInt"),
            )
        val kt = translateRustSourceToKotlin(recognizeRust(rustSrc), stdHeader)
        assertContains(kt, "public data class Struct(public var value: RustAllocString) : EncodingBox()")
        assertContains(kt, "Ver(major = min.first.toUShort(), minor = min.second.toUByte())")
        assertContains(kt, "version == 0u")
        assertContains(kt, "flag != 0u.toUByte()")
        assertContains(kt, "@Suppress(\"UnreachableCode\")")
        assertContains(kt, "error(\"unreachable\")")

        val splitSources =
            mapOf(
                "/crate/src/lib.rs" to
                    """
                    #[macro_use]
                    mod ffi;
                    mod verify;
                    mod runtime;
                    """.trimIndent(),
                "/crate/src/ffi.rs" to
                    """
                    macro_rules! extern_c {
                        { ${'$'}(${'$'}t:tt)* } => { extern "C" { ${'$'}(${'$'}t)* } };
                    }
                    extern_c! {
                        pub fn get_offset(size: usize) -> isize;
                    }
                    """.trimIndent(),
                "/crate/src/verify.rs" to
                    """
                    pub enum Inner {
                        MethodNotFound,
                    }
                    pub struct VerificationError(pub Inner);
                    impl From<Inner> for VerificationError {
                        fn from(e: Inner) -> Self { VerificationError(e) }
                    }
                    """.trimIndent(),
                "/crate/src/runtime.rs" to
                    """
                    use crate::ffi::get_offset;
                    use crate::verify::{Inner, VerificationError};

                    pub fn from_bytes(bytes: &[u8]) -> usize { bytes.len() }
                    pub fn compute_offset(sz: usize) -> isize {
                        let _ = get_offset(0);
                        get_offset(sz)
                    }
                    pub fn call_slice() -> usize {
                        let buf = [0u8; 4];
                        let part = &buf[..2];
                        from_bytes(part)
                    }
                    pub fn lookup(opt: Option<u8>) -> Result<u8, VerificationError> {
                        let v = opt.ok_or(Inner::MethodNotFound)?;
                        Ok(v)
                    }
                    """.trimIndent(),
            )
        val out =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", "/crate/src"),
                sources = splitSources,
                dirRoot = "/crate/src",
                rustKotlinProperties =
                    RustKotlinProperties(
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    ),
            )
        val runtimeKt = out.entries.first { it.key.endsWith("Runtime.kt") }.value
        assertContains(runtimeKt, "getOffset(0u.toUsize())")
        assertContains(runtimeKt, "getOffset(sz)")
        assertContains(runtimeKt, "")
        assertContains(runtimeKt, "fromBytes(part)")
        assertContains(runtimeKt, "VerificationError.from(tryResult.errValue())")
    }

    @Test
    fun traitImplConstCompanionImportAndSubmoduleCompanionMethodImport() {
        val splitSources =
            mapOf(
                "/crate/src/lib.rs" to
                    """
                    pub mod encode;
                    pub mod apple;
                    pub mod caller;
                    """.trimIndent(),
                "/crate/src/encode.rs" to
                    """
                    pub trait Encode {
                        const ENCODING: i32;
                    }
                    impl Encode for u8 {
                        const ENCODING: i32 = 1;
                    }
                    """.trimIndent(),
                "/crate/src/apple/mod.rs" to
                    """
                    pub mod version;
                    """.trimIndent(),
                "/crate/src/apple/version.rs" to
                    """
                    pub struct OSVersion(pub u32);
                    impl OSVersion {
                        pub fn from_bytes() -> u32 { 42 }
                    }
                    """.trimIndent(),
                "/crate/src/caller.rs" to
                    """
                    use crate::apple::version::OSVersion;

                    pub fn read_ver() -> (i32, u32) {
                        (u8::ENCODING, OSVersion::from_bytes())
                    }
                    """.trimIndent(),
            )
        val out =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", "/crate/src"),
                sources = splitSources,
                dirRoot = "/crate/src",
                rustKotlinProperties =
                    RustKotlinProperties(
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    ),
            )
        val callerKt = out.entries.first { it.key.endsWith("Caller.kt") }.value
        assertContains(callerKt, ".encode.ENCODING")
        assertContains(callerKt, ".apple.version.OSVersion")
    }

    @Test
    fun externalTraitConstWitnessLiftedAssocBoundAndMacroWitness() {
        val rust =
            """
            pub trait Message {}
            pub trait ClassType {
                type Super: Message;
            }
            pub trait MethodImplementation {
                type Arguments;
            }
            pub trait Named {
                const NAME: &'static str;
            }

            pub fn cast_super<T: ClassType>(x: T::Super) -> T::Super {
                x
            }

            pub fn check_args<F: MethodImplementation>() -> usize
            where
                F::Arguments: EncodeArguments,
            {
                F::Arguments::ENCODINGS.len()
            }

            pub fn panic_name<T: Named>() {
                panic!("dup {}", T::NAME);
            }
            """.trimIndent()
        val extHeader =
            stdHeader.copy(
                externalTraitConstTypes = mapOf("EncodeArguments.ENCODINGS" to "List<Encoding>"),
                externalCrateSymbolPackages =
                    stdHeader.externalCrateSymbolPackages +
                        ("objc2_encode" to mapOf("Encoding" to listOf("io.github.kotlinmania.sample.encode"))),
            )
        val kt = translateRustSourceToKotlin(recognizeRust(rust), extHeader)
        assertContains(kt, "Super : Message")
        assertContains(kt, "encodingsArgumentsVal: List<Encoding>")
        assertContains(kt, "import io.github.kotlinmania.sample.encode.Encoding")
        assertContains(kt, "fun <T : Named> panicName(nameTVal: String = \"\")")
    }

    @Test
    fun boundedInherentImplWithoutReceiverlessFnsPromotedToExtension() {
        val rust =
            """
            pub trait DefinedClass {}
            pub struct Allocated<T>(*mut T);
            impl<T: DefinedClass> Allocated<T> {
                pub fn set_ivars(&self) {}
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), stdHeader)
        assertContains(kt, "public fun <T : DefinedClass> Allocated<T>.setIvars()")
    }

    @Test
    fun mutRefToAddressableLocalPointerAndConstPtrCoercion() {
        val rust =
            """
            pub struct Super {
                pub x: i32,
            }
            pub struct AnyObject {
                pub raw: i32,
            }
            extern "C" {
                pub fn send_msg(obj: *const AnyObject, sup: *mut Super);
            }
            pub unsafe fn dispatch(obj: &AnyObject) {
                let mut sup = Super { x: 1 };
                let receiver: *mut Super = &mut sup;
                send_msg(obj, receiver);
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), stdHeader)
        assertContains(kt, "stackFrame.alloc(")
        assertContains(kt, ".asMutPtr()")
        assertContains(kt, "NonNull.from(obj).asPtr().asConstPtr()")
    }

    @Test
    fun sameFileImplMethodWitnessPropagationAndForwarding() {
        val rust =
            """
            pub trait Encode {
                const ENCODING: i32;
            }
            pub struct Ivar(pub i32);
            impl Ivar {
                pub fn load_ptr<T: Encode>(&self) -> i32 {
                    T::ENCODING
                }
            }
            pub fn read_ivar<T: Encode>(ivar: &Ivar) -> i32 {
                ivar.load_ptr::<T>()
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), stdHeader)
        assertContains(kt, "public fun <T : Encode> readIvar(ivar: Ivar, encodingTVal: Int = 0): Int")
        assertContains(kt, "ivar.loadPtr<T>(encodingTVal)")
    }

    @Test
    fun batch2ePointerAliasesShadowingModuleCallAndPhantomStripLowering() {
        val customHeader =
            stdHeader.copy(
                externalCrateSymbolPackages =
                    stdHeader.externalCrateSymbolPackages +
                        mapOf(
                            "core" to
                                mapOf(
                                    "NonNull" to listOf("io.github.kotlinmania.rustlang.core.ptr.nonnull"),
                                ),
                        ),
            )
        val rust =
            """
            use core::ffi::c_void;
            use core::ptr::NonNull;

            pub type CFStringRef = *mut c_void;
            pub type Boolean = u8;

            pub fn take_const_ptr(p: *const c_void) {}
            pub fn take_nonnull(p: NonNull<u8>) {}

            pub struct Obj;
            pub struct Boxed;
            impl Boxed {
                pub fn load_ptr<T>(&self, p: *const T) -> *const T {
                    p
                }
                pub fn use_load(&self, p: *const c_void) -> *const u8 {
                    self.load_ptr::<u8>(p.cast())
                }
            }

            pub trait Enc {
                fn invoke(&self) -> u32;
            }
            mod inner {
                use super::Enc;
                pub fn send<A: Enc>(a: &A) -> u32 {
                    a.invoke()
                }
            }

            pub fn check_shadow_and_aliases(p: *mut Obj, raw_mut: *mut u8, cf: CFStringRef, ret: Boolean) -> bool {
                let p: *const Obj = p;
                take_const_ptr(cf);
                take_nonnull(NonNull::new_unchecked(raw_mut));
                let buf = [1u8, 2u8, 3u8];
                let n = 2usize;
                let buf = &buf[..n];
                let _slice_len = buf.len();
                let _called = inner::send::<Obj>(&Obj);
                ret != 0
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), customHeader)
        assertContains(kt, "fun loadPtr(")
        assertFalse("fun <T> loadPtr" in kt, "Orphaned pointer type param T should be stripped:\n$kt")
        assertFalse("loadPtr<UByte>" in kt, "Call site type arg to emptied loadPtr should be stripped:\n$kt")
        assertContains(kt, "io.github.kotlinmania.rustlang.core.ptr.nonnull.NonNull")
        assertContains(kt, "(cf).asConstPtr()")
        assertContains(kt, "0u.toUByte()")
    }

    @Test
    fun batch2eClosuresDeferredBoundsDerefWriteMacroAndErasedGenericsLowering() {
        val rust =
            """
            use core::fmt::Write;
            use core::marker::PhantomData;
            use core::ops::Deref;

            pub struct Deferred<F: FnOnce()>(pub F);

            pub trait Retainable {
                fn retain(&self);
            }

            pub struct Retained<T: ?Sized>(PhantomData<T>);
            impl<T: ?Sized> Deref for Retained<T> {
                type Target = T;
                fn deref(&self) -> &T {
                    loop {}
                }
            }

            pub fn clone_retained<T: Retainable>(r: &Retained<T>) {
                r.retain();
            }

            pub fn format_and_write(name: &str) -> String {
                let mut s = format!("hello {}", name);
                write!(&mut s, "!").unwrap();
                s
            }

            pub fn call_closure() -> u32 {
                let add_one = |x| x + 1u32;
                add_one(5u32)
            }

            pub struct Item;
            pub struct Helper<T> {
                _marker: PhantomData<T>,
            }

            pub unsafe fn ptr_helpers(p: *mut Item, len: usize) -> Helper<u32> {
                core::ptr::drop_in_place(p);
                let _s = core::ptr::slice_from_raw_parts_mut(p, len);
                let _v = core::slice::from_raw_parts_mut(p, len);
                Helper { _marker: PhantomData }
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), stdHeader)
        assertContains(kt, "Deferred<F : () -> Unit>")
        assertContains(kt, "r.deref().retain()")
        assertContains(kt, "var s = RustAllocString.from(\"hello \$name\")")
        assertContains(kt, "s.pushStr(\"!\")")
        assertFalse("write(" in kt && ".unwrap()" in kt, "Write macro unwrap should be stripped:\n$kt")
        assertContains(kt, "x: UInt")
        assertContains(kt, "dropInPlace(")
        assertContains(kt, "sliceFromRawPartsMut(")
        assertContains(kt, "Helper<UInt>(")
    }

    @Test
    fun batch2fLocalForeignRetClosureOptionRetDerefAndConcreteDerefLowering() {
        val rust =
            """
            use core::ffi::c_void;
            use core::marker::PhantomData;
            use core::ops::Deref;

            pub type CFStringRef = *mut c_void;
            pub type Boolean = u8;

            pub struct MyStruct(pub u32);
            pub fn take_const(p: *const c_void) {}

            pub fn check_local_extern_and_closure(flag: bool) -> MyStruct {
                extern "C" {
                    fn get_cf() -> CFStringRef;
                    fn get_bool() -> Boolean;
                }
                let cf = unsafe { get_cf() };
                take_const(cf);
                let ok = unsafe { get_bool() };
                let _nz = ok != 0;
                let getter = |pick: bool| {
                    if !pick {
                        return None;
                    }
                    Some(MyStruct(7))
                };
                getter(flag).expect("expected MyStruct")
            }

            pub trait Retainable {
                fn retain(&self);
            }

            pub struct Retained<T: ?Sized>(PhantomData<T>);
            impl<T> Retained<T> {
                pub fn retain(raw: *mut T) -> *mut T {
                    raw
                }
            }
            impl<T: ?Sized> Deref for Retained<T> {
                type Target = T;
                fn deref(&self) -> &T {
                    loop {}
                }
            }
            impl<T: Retainable> Retained<T> {
                pub fn clone_it(&self) {
                    let _ = self.retain();
                }
            }

            pub struct AnyObject;
            impl AnyObject {
                pub fn cls(&self) -> u32 {
                    1
                }
            }
            pub struct Exception(pub AnyObject);
            impl Deref for Exception {
                type Target = AnyObject;
                fn deref(&self) -> &AnyObject {
                    &self.0
                }
            }
            impl Exception {
                pub fn check_cls(&self) -> u32 {
                    self.cls()
                }
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), stdHeader)
        assertContains(kt, "(cf).asConstPtr()")
        assertContains(kt, "0u.toUByte()")
        assertContains(kt, "getter(flag) ?: error(\"expected MyStruct\")")
        assertContains(kt, "this.deref().retain()")
        assertContains(kt, "this.deref().cls()")
    }

    @Test
    fun batch2fMallocSliceDropStringBuilderCStringTuplePairAndCrossFileSpecLowering() {
        val customHeader =
            stdHeader.copy(
                crateFnGenericLiftingSpecs =
                    mapOf(
                        "Retained.fromRaw" to
                            FnGenericLiftingSpec(
                                formalTypeParams = listOf("T"),
                                liftedAssocs = emptyList(),
                                valueArity = 1,
                                strippedPointerParamTypeParams = listOf(0 to "T"),
                            ),
                    ),
            )
        val rust =
            """
            use core::fmt::Write;
            use core::ptr::NonNull;
            use std::ffi::CString;

            pub struct MallocSlice<T> {
                ptr: NonNull<[T]>,
            }
            impl<T> MallocSlice<T> {
                pub unsafe fn drop_slice(&mut self) {
                    core::ptr::drop_in_place(self.ptr.as_ptr());
                }
            }

            pub fn format_cstring(tag: &str) -> CString {
                let mut types = format!("a{}", tag);
                write!(&mut types, "b").unwrap();
                CString::new(types).unwrap()
            }

            pub fn ret_pair(flag: bool, p: NonNull<u8>, q: NonNull<u8>) -> (Option<NonNull<u8>>, Option<NonNull<u8>>) {
                if flag {
                    (Some(p), Some(q))
                } else {
                    (None, None)
                }
            }

            pub struct Item;
            pub fn call_cross_file_spec(p: *mut Item) {
                let _ = Retained::from_raw(p);
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), customHeader)
        assertContains(kt, "dropInPlace(")
        assertContains(kt, "CString.new(types.asStr())")
        assertContains(kt, "Pair(p, q)")
        assertFalse("Option.Some<" in kt, "Tuple Option elements should lower to nullable Pair(p, q):\n$kt")
        assertContains(kt, "Retained.fromRaw<Item>(p)")
    }

    @Test
    fun batch2gOwnerStrippedPointerSamAndOverloadableMemImports() {
        val rust =
            """
            pub struct Retained<T>(*mut T);

            impl<T> Retained<T> {
                pub unsafe fn from_raw(ptr: *mut T) -> Option<Self> {
                    if ptr.is_null() { None } else { Some(Self(ptr)) }
                }
            }

            pub struct Item;

            pub fn call_owner_stripped(p: *mut Item) -> Option<Retained<Item>> {
                unsafe { Retained::from_raw(p) }
            }

            pub unsafe fn call_sam_fn(
                cb: unsafe extern "C" fn(*const u8, usize) -> u8,
                len: usize,
            ) -> bool {
                let ptr: *const u8 = core::ptr::null();
                cb(ptr, len) != 0
            }

            pub fn use_both_as_ptr(a: &str, s: &[u8]) -> (*const u8, *const u8) {
                (a.as_ptr(), s.as_ptr())
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), stdHeader)
        assertContains(kt, "fun <T> fromRaw(ptr: MutPtr)")
        assertContains(kt, "Retained.fromRaw<Item>(p)")
        assertContains(kt, "cb(ptr, len) != 0u.toUByte()")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.mem.asPtr")
        assertContains(kt, "return Pair(a.encodeToByteArray().asPtr(), s.asPtr())")
    }

    @Test
    fun batch2gTupleUnsafeLocalCrossFileDirectMethodAndFmtClosureOk() {
        val headerWithCrossFileMethod =
            stdHeader.copy(
                crateFnReturnTypes = mapOf("Wrapper.isKindOf" to "Boolean"),
                crateInstanceMethodKeys = setOf("Wrapper.isKindOf"),
                crateDerefTargetSpecs =
                    mapOf(
                        "Wrapper" to CrateDerefTargetSpec(targetRenderedType = "Inner"),
                    ),
            )
        val rust =
            """
            use core::fmt;
            use core::ops::Deref;

            pub struct Inner;
            impl Inner {
                pub fn is_kind_of(&self) -> bool {
                    true
                }
            }

            pub struct Wrapper(Inner);
            impl Deref for Wrapper {
                type Target = Inner;
                fn deref(&self) -> &Self::Target {
                    &self.0
                }
            }

            pub struct PairHolder;
            impl PairHolder {
                pub unsafe fn first(&self) -> Wrapper { Wrapper(Inner) }
                pub unsafe fn second(&self) -> Inner { Inner }
            }

            pub fn check_tuple_and_direct(h: &PairHolder) -> bool {
                let (w, _i) = unsafe { (h.first(), h.second()) };
                w.is_kind_of()
            }

            fn with_str<R>(f: impl FnOnce(&str) -> R) -> R {
                f("ok")
            }

            pub struct MyErr;
            impl fmt::Display for MyErr {
                fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                    with_str(|s| {
                        f.write_str(s)?;
                        Ok(())
                    })
                }
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), headerWithCrossFileMethod)
        assertContains(kt, "w.isKindOf()")
        assertFalse("w.deref().isKindOf()" in kt, "Cross-file direct method should not insert .deref():\n$kt")
        assertFalse("Result.Ok(Unit)" in kt, "Ok(()) inside fmt closure should lower to Unit:\n$kt")
        assertFalse("Result.success(Unit)" in kt, "Ok(()) inside fmt closure should lower to Unit:\n$kt")
    }

    @Test
    fun batch2hInstanceMethodTraitsExpectedTargetTransmuteAsPtrAndOptionAsDeref() {
        val header =
            stdHeader.copy(
                crateFnReturnTypes = mapOf("Retained.retain" to "Retained<T>?"),
                crateOwnerImplementedTraits = mapOf("Holder" to listOf("Proto")),
                crateDerefTargetSpecs =
                    mapOf(
                        "Holder" to CrateDerefTargetSpec(targetRenderedType = "Inner"),
                        "Retained" to CrateDerefTargetSpec(ownerTypeParams = listOf("T"), targetRenderedType = "T"),
                    ),
            )
        val rust =
            """
            use core::ffi::c_void;
            use core::marker::PhantomData;
            use core::ops::Deref;
            use core::ptr::NonNull;

            pub trait Message {
                fn retain(&self) -> Retained<Self>;
            }

            pub struct Retained<T: ?Sized>(NonNull<T>, PhantomData<T>);
            impl<T: ?Sized + Message> Retained<T> {
                pub unsafe fn retain(ptr: *mut T) -> Option<Self> {
                    if ptr.is_null() { None } else { todo!() }
                }
                pub unsafe fn from_raw(ptr: *mut T) -> Option<Self> {
                    if ptr.is_null() { None } else { todo!() }
                }
            }
            impl<T: ?Sized> Deref for Retained<T> {
                type Target = T;
                fn deref(&self) -> &T { todo!() }
            }
            impl<T: Message> Clone for Retained<T> {
                fn clone(&self) -> Self {
                    self.deref().retain()
                }
            }

            pub struct Weak<T: ?Sized>(*mut *mut c_void, PhantomData<T>);
            impl<T: ?Sized + Message> Weak<T> {
                pub fn load(&self) -> Option<Retained<T>> {
                    let obj: *mut c_void = core::ptr::null_mut();
                    unsafe { Retained::from_raw(obj.cast()) }
                }
            }

            pub struct Writeback<T: Message> {
                ptr: NonNull<*mut T>,
            }
            impl<T: Message> Writeback<T> {
                pub fn drop_like(&mut self) {
                    let _new: Option<Retained<T>> = unsafe { Retained::retain(*self.ptr.as_ptr()) };
                }
            }

            pub trait Proto {
                fn is_kind(&self) -> bool;
            }
            pub struct Inner;
            impl Inner {
                pub fn is_kind(&self) -> bool { false }
            }
            pub struct Holder(Inner);
            impl Deref for Holder {
                type Target = Inner;
                fn deref(&self) -> &Self::Target { &self.0 }
            }
            impl Proto for Holder {
                fn is_kind(&self) -> bool { true }
            }

            pub fn check_holder(h: &Holder) -> bool {
                h.is_kind()
            }

            pub unsafe fn call_transmuted(raw_ptr: *mut c_void, a: *mut c_void, b: *mut c_void) -> bool {
                let fn_ptr = {
                    core::mem::transmute::<*mut c_void, unsafe extern "C" fn(*mut c_void, *const c_void) -> u8>(raw_ptr)
                };
                fn_ptr(a, b) != 0
            }

            pub fn byte_str_ptr() -> *const u8 {
                b"kCFAllocatorNull\0".as_ptr()
            }

            pub struct NSObject;
            fn nsstring_to_str(_obj: &NSObject) -> &str {
                "ok"
            }
            pub fn option_as_deref_map(name: Option<Retained<NSObject>>) -> alloc::string::String {
                let s = name.as_deref().map(|n| nsstring_to_str(n));
                alloc::string::String::from(s.unwrap_or_default())
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), header)
        assertContains(kt, "this.deref().retain()")
        assertContains(kt, "Retained.fromRaw<T>(obj)")
        assertContains(kt, "Retained.retain<T>(this.ptr.asPtr())")
        assertContains(kt, "h.isKind()")
        assertFalse("h.deref().isKind()" in kt, "Trait method on Holder should not insert .deref():\n$kt")
        assertContains(kt, "fnPtr(a, (b).asConstPtr()) != 0u.toUByte()")
        assertContains(kt, "return (SliceRef.staticBytes(\"kCFAllocatorNull\\u0000\")).asPtr()")
        assertContains(kt, "?.deref()?.let")
    }

    @Test
    fun batch2iCrossFileFnAstWitnessesOwnerConstrainedExtensionAndDerefSliceIter() {
        val crossFileDecls =
            recognizeRust(
                """
                pub trait Encode {
                    const ENCODING: i32;
                }
                pub trait Defined {
                    fn ivars_offset() -> i32;
                }
                pub struct DropFlag(u8);
                impl Encode for DropFlag {
                    const ENCODING: i32 = 1;
                }
                pub struct ClassBuilder;
                impl ClassBuilder {
                    pub fn add_ivar<T: Encode>(&mut self, name: &str) {
                        let _ = (name, T::ENCODING);
                    }
                }
                pub fn setup_dealloc<T: Defined>() -> i32 {
                    T::ivars_offset()
                }
                """.trimIndent(),
            ).file
        val traits = crossFileDecls.items.filterIsInstance<Item.Trait>().associateBy { rustTypeIdentToKotlin(it.ident.toString()) }
        val topFns = crossFileDecls.items.filterIsInstance<Item.Fn>().associateBy { it.sig.ident.toString() }
        val impls = crossFileDecls.items.filterIsInstance<Item.Impl>()
        val addIvarImpl = impls.single { it.items.any { m -> m is ImplItem.Fn && m.sig.ident.toString() == "add_ivar" } }
        val addIvarFn = addIvarImpl.items.filterIsInstance<ImplItem.Fn>().single()
        CrateTraitAstRegistry.register("test-batch2i-traits", traits)
        CrateFnAstRegistry.register(
            "test-batch2i-fns",
            CrateFnAstSnapshot(
                topFnsByRawName = topFns,
                implMethodsByOwnerAndRawName = mapOf(("ClassBuilder" to "add_ivar") to Triple(addIvarFn.sig, addIvarFn.block, addIvarImpl.generics)),
            ),
        )
        val crossHeader =
            stdHeader.copy(
                crateTraitAstRegistryKey = "test-batch2i-traits",
                crateFnAstRegistryKey = "test-batch2i-fns",
                crateInstanceMethodKeys = setOf("ClassBuilder.addIvar"),
                crateTraitDefaultlessAssocTypes = emptyMap(),
            )
        val rust =
            """
            use core::marker::PhantomData;
            use core::ops::Deref;

            pub trait Defined {
                fn ivars_offset() -> i32;
            }

            pub struct Allocated<T>(usize, PhantomData<T>);
            impl<T> Allocated<T> {
                pub fn new(raw: usize) -> Self {
                    Self(raw, PhantomData)
                }
                pub fn set_ivars(self) where T: Defined {
                    defined_ivars::register::<T>();
                }
            }

            pub fn call_builder<T: Defined>(b: &mut ClassBuilder) -> i32 {
                b.add_ivar::<DropFlag>("flag");
                setup_dealloc::<T>()
            }

            pub struct Item(pub i32);
            impl Item {
                pub fn code(&self) -> i32 { self.0 }
            }
            pub struct MallocSlice<T>(PhantomData<T>);
            impl<T> Deref for MallocSlice<T> {
                type Target = [T];
                fn deref(&self) -> &[T] { &[] }
            }
            pub fn collect_codes(s: &MallocSlice<Item>) -> alloc::vec::Vec<i32> {
                s.iter().map(|it| it.code()).collect()
            }
            """.trimIndent()
        val kt = translateRustSourceToKotlin(recognizeRust(rust), crossHeader)
        assertContains(kt, "b.addIvar<DropFlag>(\"flag\", DropFlag.ENCODING)")
        assertContains(kt, "setupDealloc<T>(ivarsOffsetTFn)")
        assertContains(kt, "public fun <T> Allocated<T>.setIvars() where T : Defined")
        assertContains(kt, "public fun <T> new(raw: Usize)")
        assertContains(kt, "Vec.from(s.deref().map({ it -> it.code() }).toList(), PrimitiveLayouts.I32)")
    }

    @Test
    fun batch2jLiftedAssocWitnessesBlanketSelfTraitBoundsAndConversions() {
        val rust =
            """
            use core::ffi::CStr;
            use core::ptr::{self, NonNull};
            use std::ffi::CString;

            pub trait EncodeArgs {
                const ENCODINGS: i32;
            }
            impl EncodeArgs for () {
                const ENCODINGS: i32 = 0;
            }
            pub trait MethodImpl {
                type Callee;
                type Args: EncodeArgs;
                fn imp(&self) -> i32;
            }
            pub struct Builder;
            impl Builder {
                pub fn add<F: MethodImpl>(&mut self, func: F) {
                    let _ = (func.imp(), F::Args::ENCODINGS);
                }
                pub fn root<F: MethodImpl<Callee = u8, Args = ()>>(func: F) -> Self {
                    let mut b = Builder;
                    b.add(func);
                    b
                }
            }
            pub fn call_unmapped<F: MethodImpl>(b: &mut Builder, f: F) {
                b.add(f);
            }
            pub fn unmapped_plain(b: &mut Builder, f: fn(u8)) {
                let _ = f;
                let _ = b;
            }

            pub trait Msg {
                fn id(&self) -> u32;
                fn eq_msg(&self, other: &Self) -> bool;
            }
            pub trait Semantics<R, Ret> {
                fn prep(recv: R) -> u64;
                fn conv(raw: u64) -> Ret;
            }
            pub trait Extender<T> {
                type PlusOne;
                fn add_arg(self, arg: T) -> Self::PlusOne;
            }
            pub trait InnerSend<R, Ret> {
                fn send<A>(recv: R, args: A) -> Ret;
            }
            impl<R, Ret, M> InnerSend<R, Ret> for M
            where
                M: Semantics<R, Ret>,
            {
                fn send<A>(recv: R, _args: A) -> Ret {
                    let ptr = Self::prep(recv);
                    Self::conv(ptr)
                }
            }
            pub trait SendErr<R, Ret> {
                fn send_err<A, E>(recv: R, args: A) -> Ret
                where
                    A: Extender<*mut *mut E>,
                    <A as Extender<*mut *mut E>>::PlusOne: EncodeArgs;
                fn send_static_err<A, E>(recv: R, args: A) -> Ret
                where
                    A: Extender<*mut *mut E>,
                    <A as Extender<*mut *mut E>>::PlusOne: EncodeArgs,
                {
                    Self::send_err(recv, args)
                }
            }
            pub fn trigger_err<R, Ret, M, A, E>(recv: R, args: A) -> Option<u8>
            where
                M: InnerSend<R, Ret>,
                A: Extender<*mut *mut E>,
            {
                let mut err: *mut E = ptr::null_mut();
                let args1 = args.add_arg(&mut err);
                let _ = M::send(recv, args1);
                None
            }

            pub trait BaseClass {
                type Super: Msg;
                fn as_base(&self) -> &Self;
            }
            pub trait SubClass: BaseClass {
                fn as_sub(&self) -> &Self;
                fn read_ptr(&self) -> u32 {
                    use_sub(self)
                }
            }
            pub fn use_sub<T: SubClass>(_obj: &T) -> u32
            where
                T::Super: Msg,
            {
                1
            }

            pub fn tuple_into_cstr() -> (CStr, CStr) {
                (CString::new("a").unwrap().into(), CStr::from_bytes_with_nul_unchecked(b"b\0").into())
            }
            pub fn map_or_ptr(cls: Option<&u8>) -> *const u8 {
                cls.map_or(ptr::null(), |c| c)
            }
            pub fn read_nonnull(p: NonNull<NonNull<u8>>) -> NonNull<u8> {
                unsafe { *p.as_ptr() }
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rust),
                stdHeader.copy(
                    crateTraitDefaultlessAssocTypes =
                        mapOf(
                            "MethodImpl" to listOf("Callee", "Args"),
                            "Extender" to listOf("PlusOne"),
                            "BaseClass" to listOf("Super"),
                        ),
                    crateCompanionExtensionSubpackages = mapOf("Unit.ENCODINGS" to listOf("testpkg")),
                ),
            )
        assertContains(kt, "public fun <F : MethodImpl<UByte, Unit>> root(func: F): Builder")
        assertContains(kt, "b.add(func, Unit.ENCODINGS)")
        assertContains(kt, "Unit.ENCODINGS")
        assertFalse("encodingsArgsVal" in kt && "root(" in kt && "b.add(func, encodings" in kt)
        assertContains(kt, "prepMFn: (R) -> ULong")
        assertContains(kt, "convMFn: (ULong) -> Ret")
        assertContains(kt, "PlusOne : EncodeArgs")
        assertContains(kt, "this.sendErr<PlusOne, A>(recv, args)")
        assertContains(kt, "args.addArg(localStorage")
        assertContains(kt, ".asMutPtr())")
        assertContains(kt, "public interface SubClass<T : SubClass<T, Super>, Super> : BaseClass<T, Super> where Super : Msg<Super>")
        assertContains(kt, ".asCStr()")
        assertContains(kt, "NonNull.from(")
        assertContains(kt, ".asPtr().asConstPtr()")
        assertContains(kt, "NonNull.newUnchecked(PrimitiveLayouts.mutPtrLayout(64L).readNative((")
    }

    @Test
    fun batch2kTransitiveSelfFieldWitnessesStandaloneDefaultsPointerConstAndDocHiddenMarker() {
        val encodeRs =
            """
            pub trait Encode {
                const ENCODING: i32;
            }
            pub trait RefEncode {
                const ENCODING_REF: i32;
            }
            impl<T: RefEncode> Encode for *mut T {
                const ENCODING: i32 = T::ENCODING_REF;
            }
            pub trait EncodeArguments {
                const ENCODINGS: i32;
                unsafe fn invoke<R>(args: Self) -> R;
            }
            impl EncodeArguments for () {
                const ENCODINGS: i32 = 0;
                unsafe fn invoke<R>(_args: Self) -> R {
                    loop {}
                }
            }
            """.trimIndent()
        val receiverRs =
            """
            use crate::encode::EncodeArguments;

            pub trait MessageReceiver {
                fn send_message<A: EncodeArguments, R>(self, args: A) -> R {
                    let _ = self;
                    unsafe { A::invoke(args) }
                }
                fn send_enc<A: EncodeArguments>(self) -> i32 {
                    let _ = self;
                    A::ENCODINGS
                }
            }
            impl<T> MessageReceiver for *mut T {}

            pub unsafe fn send_msg<A: EncodeArguments, R>(args: A) -> R {
                unsafe { A::invoke(args) }
            }
            pub unsafe fn forward_msg<A: EncodeArguments, R>(args: A) -> R {
                unsafe { send_msg(args) }
            }
            """.trimIndent()
        val builderRs =
            """
            use crate::encode::EncodeArguments;

            pub trait MethodImpl {
                type Args: EncodeArguments;
                fn imp(&self) -> i32;
            }
            pub struct InnerBuilder;
            impl InnerBuilder {
                pub fn add_method<F: MethodImpl>(&mut self, func: F) {
                    let _ = (func.imp(), F::Args::ENCODINGS);
                }
            }
            pub struct OuterBuilder {
                inner: InnerBuilder,
            }
            impl OuterBuilder {
                pub fn add_method<F: MethodImpl>(&mut self, func: F) {
                    self.inner.add_method(func);
                }
            }
            """.trimIndent()
        val protocolRs =
            """
            use core::fmt;
            use core::marker::PhantomData;

            pub trait Marker {}
            pub trait ImplementedBy<T: ?Sized> {
                #[doc(hidden)]
                const __INNER: ();
            }
            pub struct ProtocolObject<P: ?Sized>(PhantomData<P>);
            impl<P: ?Sized + Marker> fmt::Debug for ProtocolObject<P> {
                fn fmt(&self, _f: &mut fmt::Formatter<'_>) -> fmt::Result {
                    Ok(())
                }
            }
            pub fn from_ref<T: ?Sized, P: ImplementedBy<T>>(_obj: &T) -> &ProtocolObject<P> {
                loop {}
            }
            """.trimIndent()
        val meta =
            buildCrateRawAbiMetadataFromSources(
                sources =
                    listOf(
                        "encode.rs" to encodeRs,
                        "receiver.rs" to receiverRs,
                        "builder.rs" to builderRs,
                        "protocol.rs" to protocolRs,
                    ),
                splitModuleRoots = true,
            )
        assertTrue(
            "Unit.ENCODINGS" in meta.companionExtensionSubpackages,
            "Expected Unit.ENCODINGS in companionExtensionSubpackages, got: ${meta.companionExtensionSubpackages}",
        )
        assertTrue(
            "ProtocolObject.fmt" in meta.companionExtensionSubpackages && "ProtocolObject.fmt" in meta.instanceMethodKeys,
            "Expected ProtocolObject.fmt indexed, got ext=${meta.companionExtensionSubpackages}, methods=${meta.instanceMethodKeys}",
        )
        assertTrue(
            "MutPtr.sendMessage" in meta.companionExtensionSubpackages && "MutPtr.sendMessage" in meta.instanceMethodKeys,
            "Expected MutPtr.sendMessage indexed, got ext=${meta.companionExtensionSubpackages}, methods=${meta.instanceMethodKeys}",
        )
        assertContains(meta.pointerTraitConstDelegations.toString(), "ENCODING=ENCODING_REF")

        val baseHeader =
            stdHeader.copy(
                projectNamespace = "io.github.kotlinmania.crate",
                rootProjectNamespace = "io.github.kotlinmania.crate",
                crateSymbolSubpackages = meta.symbolSubpackages,
                crateTraitDefaultlessAssocTypes = meta.traitDefaultlessAssocTypes,
                crateTraitAstRegistryKey = meta.traitAstRegistryKey,
                crateFnGenericLiftingSpecs = meta.fnGenericLiftingSpecs,
                crateCompanionExtensionSubpackages = meta.companionExtensionSubpackages,
                cratePointerTraitConstDelegations = meta.pointerTraitConstDelegations,
                crateInstanceMethodKeys = meta.instanceMethodKeys,
                crateFnAstRegistryKey = meta.fnAstRegistryKey,
                crateStructFieldTypes = meta.structFieldTypes,
                crateFnReturnTypes = meta.fnReturnTypes,
            )

        val receiverKt =
            translateRustSourceToKotlin(
                recognizeRust(receiverRs),
                baseHeader.copy(packageName = "io.github.kotlinmania.crate.receiver"),
            )
        assertContains(receiverKt, "invokeAFn: (A) -> R")
        assertFalse("invokeAFn: (A) -> Any?" in receiverKt, "Propagated witness return type R should not erase to Any?:\n$receiverKt")
        assertContains(receiverKt, "public fun <A : EncodeArguments, R> MutPtr.sendMessage(")
        assertFalse("public fun <T," in receiverKt && "MutPtr.sendMessage" in receiverKt)

        val builderKt =
            translateRustSourceToKotlin(
                recognizeRust(builderRs),
                baseHeader.copy(packageName = "io.github.kotlinmania.crate.builder"),
            )
        assertContains(builderKt, "encodingsArgsVal: Int")
        assertContains(builderKt, "this.inner.addMethod(func, encodingsArgsVal)")

        val protocolKt =
            translateRustSourceToKotlin(
                recognizeRust(protocolRs),
                baseHeader.copy(packageName = "io.github.kotlinmania.crate.protocol"),
            )
        assertContains(protocolKt, "public fun <T, P> fromRef(obj: T): ProtocolObject<P>")
        assertFalse(": ImplementedBy" in protocolKt, "Expected #[doc(hidden)] unit-const marker bound suppressed:\n$protocolKt")

        val callerRs =
            """
            use crate::encode::RefEncode;

            pub struct MyObj;
            impl RefEncode for MyObj {
                const ENCODING_REF: i32 = 42;
            }
            pub fn call_site(ptr: *mut u8, n: usize) -> (i32, usize) {
                let c = <*mut MyObj as crate::encode::Encode>::ENCODING;
                let e = ptr.send_enc::<()>();
                let r: usize = ptr.send_message(());
                let _ = (e, n);
                (c, r)
            }
            """.trimIndent()
        val callerKt =
            translateRustSourceToKotlin(
                recognizeRust(callerRs),
                baseHeader.copy(packageName = "io.github.kotlinmania.crate.caller"),
            )
        assertContains(callerKt, "MyObj.ENCODING_REF")
        assertContains(callerKt, "import io.github.kotlinmania.crate.encode.ENCODINGS")
        assertContains(callerKt, "import io.github.kotlinmania.crate.receiver.sendMessage")
        assertContains(callerKt, "ptr.sendMessage")
        assertContains(callerKt, "Unit.ENCODINGS")
    }

    @Test
    fun batch2lCrossFileNoSpuriousExtImportErasedPtrGenericsUfcsWitnessesHashShadowAndWriteback() {
        val helperRs =
            """
            pub struct ParseObj;
            pub trait HelperExt {
                fn helper(&self) -> usize;
            }
            impl HelperExt for ParseObj {
                fn helper(&self) -> usize { 1 }
            }
            """.trimIndent()
        val parseRs =
            """
            use crate::encode::helper::{HelperExt, ParseObj};
            pub fn call_helper(p: &ParseObj) -> usize {
                p.helper()
            }
            """.trimIndent()
        val recvRs =
            """
            pub trait Message {}
            pub trait EncodeArgs {
                const ARGS_CODE: usize;
            }
            pub unsafe trait MessageReceiver {
                unsafe fn send_super_message<A: EncodeArgs>(&self, sel: usize) -> usize;
            }
            impl<T: Message> MessageReceiver for *const T {
                unsafe fn send_super_message<A: EncodeArgs>(&self, sel: usize) -> usize {
                    sel + A::ARGS_CODE
                }
            }
            pub fn forward_super<T: MessageReceiver, A: EncodeArgs>(obj: &T, sel: usize) -> usize {
                unsafe { MessageReceiver::send_super_message::<A>(&*obj, sel) }
            }
            """.trimIndent()
        val nsobjRs =
            """
            pub struct NSObj;
            pub struct Retained<T>(pub T);
            impl NSObj {
                pub fn hash(&self) -> usize { 1 }
            }
            pub fn take_nsobj(_x: &NSObj) {}
            pub trait NSObjectProtocol {
                fn description(&self) -> Retained<NSObj> {
                    Retained(NSObj)
                }
            }
            impl NSObjectProtocol for NSObj {}
            impl<T> core::ops::Deref for Retained<T> {
                type Target = T;
                fn deref(&self) -> &T { &self.0 }
            }
            """.trimIndent()
        val protoRs =
            """
            use crate::nsobj::{NSObj, NSObjectProtocol, take_nsobj};
            impl core::hash::Hash for NSObj {
                fn hash<H>(&self, state: &mut H) {
                    self.hash().hash(state);
                }
            }
            pub fn check_proto(r: &NSObj) -> usize {
                let desc = r.description();
                take_nsobj(&desc);
                r.hash()
            }
            """.trimIndent()
        val writebackRs =
            """
            use crate::nsobj::Retained;
            pub trait ConvertArg {
                fn __into_arg(self) -> usize;
            }
            impl<T> ConvertArg for &mut Retained<T> {
                fn __into_arg(self) -> usize { 1 }
            }
            impl<T> ConvertArg for &mut Option<Retained<T>> {
                fn __into_arg(self) -> usize { 2 }
            }
            impl<T> ConvertArg for Option<&mut Option<Retained<T>>> {
                fn __into_arg(self) -> usize {
                    match self {
                        Some(this_ref) => this_ref.__into_arg(),
                        None => 0,
                    }
                }
            }
            pub trait Extend<A> {
                fn extend<I: IntoIterator<Item = A>>(&mut self, iter: I);
            }
            impl<T, A> Extend<A> for Retained<T> {
                fn extend<I: IntoIterator<Item = A>>(&mut self, _iter: I) {}
            }
            """.trimIndent()

        val metadata =
            buildCrateRawAbiMetadataFromSources(
                sources =
                    listOf(
                        "encode/helper.rs" to helperRs,
                        "encode/parse.rs" to parseRs,
                        "recv.rs" to recvRs,
                        "nsobj.rs" to nsobjRs,
                        "proto.rs" to protoRs,
                        "writeback.rs" to writebackRs,
                    ),
                splitModuleRoots = true,
            )
        val baseHeader =
            FileHeaderContext(
                projectNamespace = "io.github.kotlinmania.crate",
                rootProjectNamespace = "io.github.kotlinmania.crate",
                packageName = "io.github.kotlinmania.crate",
                crateSymbolSubpackages = metadata.symbolSubpackages,
                crateFnParamSimpleTypes = metadata.fnParamSimpleTypes,
                crateCrossFileTraitImpls = metadata.crossFileTraitImpls,
                crateFnAstRegistryKey = metadata.fnAstRegistryKey,
                crateTraitAstRegistryKey = metadata.traitAstRegistryKey,
                crateCompanionExtensionSubpackages = metadata.companionExtensionSubpackages,
                cratePointerTraitConstDelegations = metadata.pointerTraitConstDelegations,
                crateInstanceMethodKeys = metadata.instanceMethodKeys,
                crateOwnerImplementedTraits = metadata.ownerImplementedTraits,
                crateDerefTargetSpecs = metadata.derefTargetSpecs,
                crateFnReturnTypes = metadata.fnReturnTypes,
            )

        val parseKt =
            translateRustSourceToKotlin(
                recognizeRust(parseRs),
                baseHeader.copy(packageName = "io.github.kotlinmania.crate.encode.parse"),
            )
        assertFalse("import io.github.kotlinmania.crate.encode.helper.helper" in parseKt, parseKt)

        val recvKt =
            translateRustSourceToKotlin(
                recognizeRust(recvRs),
                baseHeader.copy(packageName = "io.github.kotlinmania.crate.recv"),
            )
        assertContains(recvKt, "fun <A : EncodeArgs> ConstPtr.sendSuperMessage(sel: Usize, argsCodeAVal: Usize = Usize.ZERO)")
        assertFalse("T : Message," in recvKt, recvKt)
        assertFalse("T : Message>" in recvKt, recvKt)
        assertContains(recvKt, "obj.sendSuperMessage<A>(sel, argsCodeAVal)")

        assertTrue("Retained" in metadata.derefTargetSpecs, "derefTargetSpecs=${metadata.derefTargetSpecs}")
        assertTrue(
            metadata.ownerImplementedTraits["NSObj"].orEmpty().contains("NSObjectProtocol"),
            "ownerImplementedTraits=${metadata.ownerImplementedTraits}",
        )
        val protoKt =
            translateRustSourceToKotlin(
                recognizeRust(protoRs),
                baseHeader.copy(packageName = "io.github.kotlinmania.crate.proto"),
            )
        assertContains(protoKt, "NSObj.hashHash(")
        assertContains(protoKt, "hashCode()")
        assertContains(protoKt, "desc.deref()")
        assertContains(protoKt, "r.hash()")

        val writebackKt =
            translateRustSourceToKotlin(
                recognizeRust(writebackRs),
                baseHeader.copy(packageName = "io.github.kotlinmania.crate.writeback"),
            )
        assertContains(writebackKt, "fun <T> Retained<T>?.intoArgNullable(")
        assertContains(writebackKt, "thisRef.intoArgNullable()")
        assertFalse("underlyingIntoArg" in writebackKt, writebackKt)
        assertContains(writebackKt, "Iterable<A>")
        assertTrue(
            writebackKt.lines().any { "Retained<T>.extend(" in it && "A" in it },
            writebackKt,
        )
    }

    @Test
    fun batch2nSliceAndOptionPatternNumericCoercionAndPrimitiveArrayAsSlice() {
        val rs =
            """
            pub fn is_private_v4(octets: [u8; 4]) -> bool {
                match octets {
                    [10, ..] => true,
                    [172, 16..=31, ..] => true,
                    _ => false,
                }
            }

            pub fn has_ed_marker(bytes: &[u8], idx: usize) -> bool {
                match bytes.get(idx) {
                    Some(0xED) => true,
                    _ => false,
                }
            }

            pub fn octets_slices(mut arr: [u8; 4]) -> (&[u8], &mut [u8]) {
                let s = arr.as_slice();
                let m = arr.as_mut_slice();
                (s, m)
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.crate",
                    packageName = "io.github.kotlinmania.crate.net",
                ),
            )
        assertContains(kt, "10u.toUByte()")
        assertContains(kt, "172u.toUByte()")
        assertContains(kt, "16u.toUByte()..31u.toUByte()")
        assertContains(kt, "0xEDu.toUByte()")
        assertContains(kt, "arr.asSlice()")
        assertContains(kt, "arr.asMutSlice()")
    }

    @Test
    fun batch2oGuardEnumDiscriminantCastAndHigherOrderClosureOptionTry() {
        val rs =
            """
            pub enum ErrorKind {
                NotFound,
                PermissionDenied,
            }

            impl ErrorKind {
                pub fn from_prim(ek: u32) -> Option<Self> {
                    match ek {
                        v if v == (ErrorKind::NotFound as _) => Some(ErrorKind::NotFound),
                        v if v == (ErrorKind::PermissionDenied as _) => Some(ErrorKind::PermissionDenied),
                        _ => None,
                    }
                }
            }

            pub struct Parser<'a> {
                pub state: &'a [u8],
            }

            impl<'a> Parser<'a> {
                pub fn read_atomically<T, F>(&mut self, inner: F) -> Option<T>
                where
                    F: FnOnce(&mut Parser<'_>) -> Option<T>,
                {
                    inner(self)
                }

                pub fn read_char(&mut self) -> Option<char> {
                    None
                }

                pub fn read_given_char(&mut self, target: char) -> Option<()> {
                    self.read_atomically(|p| p.read_char().and_then(|c| if c == target { Some(()) } else { None }))
                }

                pub fn read_sep(&mut self) -> Option<u8> {
                    self.read_atomically(|p| {
                        p.read_char()?;
                        Some(1u8)
                    })
                }
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.crate",
                    packageName = "io.github.kotlinmania.crate.test",
                ),
            )
        assertContains(kt, "0.toUInt()")
        assertContains(kt, "1.toUInt()")
        assertFalse("as ErrorKind" in kt, kt)
        assertContains(kt, "p.readChar()?.let")
        assertContains(kt, "?: return@closure")
        assertFalse("Result.Err" in kt, kt)
        assertFalse(".andThen(" in kt, kt)
    }

    @Test
    fun batch2pImportedModulePubUseAliasTypeAliasVariantAndLargeSliceDestructure() {
        val rs =
            """
            use crate::ascii;

            pub enum ErrorData<T> {
                Os(T),
                Other,
            }

            pub type Inner = ErrorData<u32>;

            pub fn f() -> ascii::Char {
                ascii::Char::Null
            }

            pub fn match_inner(x: Inner) -> u32 {
                match x {
                    Inner::Os(c) => c,
                    _ => 0,
                }
            }

            pub fn unpack_segments(segs: [u16; 8]) -> u16 {
                let [a, b, c, d, e, f, g, h] = segs;
                a + b + c + d + e + f + g + h
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.crate",
                    packageName = "io.github.kotlinmania.crate.test",
                    cratePubUseReexports = mapOf("ascii.Char" to listOf("crate", "ascii", "ascii_char", "AsciiChar")),
                    crateSymbolSubpackages = mapOf("AsciiChar" to listOf("ascii.asciichar")),
                ),
            )
        assertContains(kt, "AsciiChar")
        assertContains(kt, "AsciiChar.Null")
        assertFalse("ascii.Char" in kt, kt)
        assertContains(kt, "is ErrorData.Os")
        assertFalse("is Inner.Os" in kt, kt)
        for (i in 0..7) {
            assertContains(kt, "segs[$i]")
        }
        assertFalse("val (a, b, c, d, e, f, g, h)" in kt, kt)
    }

    @Test
    fun batch2qCoreIoErrorResultAndSealedVariantRepeatListTypeArg() {
        val ioUtilRs =
            """
            use crate::error::Error;
            use crate::io::error::Result;

            pub fn ok_unit() -> Result<()> {
                Ok(())
            }
            """.trimIndent()
        val ioUtilKt =
            translateRustSourceToKotlin(
                recognizeRust(ioUtilRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.io.util",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateSymbolSubpackages =
                        mapOf(
                            "Error" to listOf("error", "io.error"),
                            "Result" to listOf("io.error"),
                        ),
                ),
            )
        assertContains(ioUtilKt, "io.github.kotlinmania.rustlang.core.io.error.Error")
        assertFalse("core.error.Error>(Unit)" in ioUtilKt, ioUtilKt)

        val repeatRs =
            """
            pub enum AsciiChar {
                Null,
                ReverseSolidus,
            }

            pub fn make_buf() -> Vec<AsciiChar> {
                let mut out = [AsciiChar::Null; 4];
                out[0] = AsciiChar::ReverseSolidus;
                out.to_vec()
            }
            """.trimIndent()
        val repeatKt =
            translateRustSourceToKotlin(
                recognizeRust(repeatRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.crate",
                    packageName = "io.github.kotlinmania.crate.escape",
                ),
            )
        assertContains(repeatKt, "RustArray.allocate(4, NativeHandleTypeLayout<AsciiChar>()) { AsciiChar.Null }")
    }

    @Test
    fun batch2rLocallyDeclaredHasherBoundAndCoreAsciiCharMethodsImport() {
        val hasherRs =
            """
            pub trait Hasher {
                fn write_u8(&mut self, i: u8);
            }

            pub fn hash_u8<H: Hasher>(x: u8, state: &mut H) {
                state.write_u8(x);
            }
            """.trimIndent()
        val hasherKt =
            translateRustSourceToKotlin(
                recognizeRust(hasherRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.hash",
                ),
            )
        assertContains(hasherKt, "fun <H : Hasher> hashU8(")

        val asciiRs =
            """
            pub fn check_ascii(b: u8, other: u8) -> bool {
                b.is_ascii_lowercase() && b.eq_ignore_ascii_case(&other)
            }
            """.trimIndent()
        val asciiKt =
            translateRustSourceToKotlin(
                recognizeRust(asciiRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.ascii.asciichar",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateCompanionExtensionSubpackages =
                        mapOf(
                            "UByte.isAsciiLowercase" to listOf("num"),
                            "UByte.eqIgnoreAsciiCase" to listOf("num"),
                        ),
                ),
            )
        assertContains(asciiKt, "import io.github.kotlinmania.rustlang.core.char.methods.isAsciiLowercase")
        assertContains(asciiKt, "import io.github.kotlinmania.rustlang.core.char.methods.eqIgnoreAsciiCase")
        assertFalse("core.num.isAsciiLowercase" in asciiKt, asciiKt)
    }

    @Test
    fun batch2sCfgAttrPathModuleOverrideAndLargeTupleParamDestructuring() {
        val modRs =
            """
            #[cfg_attr(target_pointer_width = "64", path = "error/repr_bitpacked.rs")]
            mod repr;

            use repr::Repr;

            pub fn f(r: Repr) -> Repr {
                r
            }
            """.trimIndent()
        val modKt =
            translateRustSourceToKotlin(
                recognizeRust(modRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.crate",
                    packageName = "io.github.kotlinmania.crate.io.error",
                ),
            )
        assertContains(modKt, "import io.github.kotlinmania.crate.io.error.reprbitpacked.Repr")
        assertFalse(".repr.Repr" in modKt, modKt)

        val tupleRs =
            """
            pub fn from_tuple5<T>(tuple: (T, T, T, T, T)) -> [T; 5] {
                let (e, d, c, b, a) = tuple;
                [e, d, c, b, a]
            }

            #[allow(non_snake_case)]
            pub fn from_tuple12<T>(tuple: (T, T, T, T, T, T, T, T, T, T, T, T)) -> [T; 12] {
                let (E, D, C, B, A, Z, Y, X, W, V, U, T) = tuple;
                [E, D, C, B, A, Z, Y, X, W, V, U, T]
            }
            """.trimIndent()
        val tupleKt =
            translateRustSourceToKotlin(
                recognizeRust(tupleRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.crate",
                    packageName = "io.github.kotlinmania.crate.tuple",
                ),
            )
        assertContains(tupleKt, "tuple[0] as T")
        assertContains(tupleKt, "RustArray.of(")
        assertFalse("floatArrayOf(" in tupleKt, tupleKt)
    }

    @Test
    fun batch2tCoreIoResultOptionUnitTrySliceIfLetMethodNumericAndReceiverWitness() {
        val writeRs =
            """
            use crate::io::{Error, Result};

            pub trait Write {
                fn write(&mut self, buf: &[u8]) -> Result<usize>;
                fn write_all(&mut self, mut buf: &[u8]) -> Result<()> {
                    while !buf.is_empty() {
                        match self.write(buf) {
                            Ok(0) => return Err(Error::WRITE_ALL_EOF),
                            Ok(n) => buf = &buf[n..],
                            Err(_) => return Err(Error::WRITE_ALL_EOF),
                        }
                    }
                    Ok(())
                }
            }
            """.trimIndent()
        val writeKt =
            translateRustSourceToKotlin(
                recognizeRust(writeRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.io.write",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        assertContains(writeKt, "RustResult.Ok<Unit, io.github.kotlinmania.rustlang.core.io.error.Error>(Unit)")
        assertContains(writeKt, "RustResult.Err<Unit, io.github.kotlinmania.rustlang.core.io.error.Error>(Error.WRITE_ALL_EOF)")
        assertFalse("core.error.Error>" in writeKt, writeKt)

        val parserRs =
            """
            pub trait ReadNumberHelper: Sized {
                fn checked_mul(&self, other: u32) -> Option<Self>;
            }

            impl ReadNumberHelper for u8 {
                fn checked_mul(&self, other: u32) -> Option<Self> {
                    Self::checked_mul(*self, other.try_into().ok()?)
                }
            }

            pub struct Parser<'a> {
                state: &'a [u8],
            }

            impl<'a> Parser<'a> {
                fn read_atomically<T, F>(&mut self, inner: F) -> Option<T>
                where
                    F: FnOnce(&mut Parser<'_>) -> Option<T>,
                {
                    inner(self)
                }

                fn read_char(&mut self) -> Option<char> {
                    self.state.split_first().map(|(&b, tail)| {
                        self.state = tail;
                        char::from(b)
                    })
                }

                fn read_given_char(&mut self, target: char) -> Option<()> {
                    self.read_atomically(|p| {
                        p.read_char().and_then(|c| if c == target { Some(()) } else { None })
                    })
                }

                fn read_separator<T, F>(&mut self, sep: char, index: usize, inner: F) -> Option<T>
                where
                    F: FnOnce(&mut Parser<'_>) -> Option<T>,
                {
                    self.read_atomically(move |p| {
                        if index > 0 {
                            p.read_given_char(sep)?;
                        }
                        inner(p)
                    })
                }

                fn read_radix(&mut self, radix: u32, max_digits: u32) -> Option<u32> {
                    Some(radix + max_digits)
                }

                fn call_radix(&mut self, ch: char, i: usize) -> Option<u32> {
                    self.read_separator(ch, i, |p1| p1.read_radix(10, 3))
                }
            }
            """.trimIndent()
        val parserKt =
            translateRustSourceToKotlin(
                recognizeRust(parserRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.net.parser",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        assertContains(parserKt, "UByte.tryFrom(other)")
        assertFalse("other.tryInto()" in parserKt, parserKt)
        assertContains(parserKt, "p.readGivenChar(sep) ?: return@")
        assertFalse("Result.Ok" in parserKt, parserKt)
        assertContains(parserKt, "p1.readRadix(10u, 3u)")
        assertContains(parserKt, "?.let({ (b, tail) ->")

        val sliceIfLetAndEscapeRs =
            """
            pub struct Ipv6Addr([u16; 8]);
            impl Ipv6Addr {
                pub fn segments(&self) -> [u16; 8] {
                    self.0
                }
                pub fn to_ipv4(&self) -> Option<(u8, u8)> {
                    if let [0, 0, 0, 0, 0, 0 | 0xffff, ab, cd] = self.segments() {
                        let [a, b] = ab.to_be_bytes();
                        let [c, d] = cd.to_be_bytes();
                        Some((a + b, c + d))
                    } else {
                        None
                    }
                }
            }

            pub struct EscapeIterInner<const N: usize, E> {
                data: [u8; N],
                marker: core::marker::PhantomData<E>,
            }
            impl<const N: usize, E> EscapeIterInner<N, E> {
                const LITERAL_ESCAPE_START: u8 = 128;
                pub fn limit(&self) -> u8 {
                    unsafe { *self.data.get_unchecked(0) + Self::LITERAL_ESCAPE_START }
                }
            }
            """.trimIndent()
        val sliceIfLetAndEscapeKt =
            translateRustSourceToKotlin(
                recognizeRust(sliceIfLetAndEscapeRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.escape",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        assertContains(sliceIfLetAndEscapeKt, ".len.toInt() == 8")
        assertContains(sliceIfLetAndEscapeKt, "RustArray.of(PrimitiveLayouts.U8, (rawBits shr 8).toUByte(), rawBits.toUByte())")
        assertFalse("ab.toBeBytes()" in sliceIfLetAndEscapeKt, sliceIfLetAndEscapeKt)
        assertContains(sliceIfLetAndEscapeKt, "this.data.getUnchecked(0u.toUsize())")
        assertContains(sliceIfLetAndEscapeKt, "public val EscapeIterInner.Companion.LITERAL_ESCAPE_START: UByte")

        val sipWitnessRs =
            """
            pub struct State(pub u64);
            pub trait Sip {
                fn c_rounds(state: &mut State);
                fn d_rounds(state: &mut State);
            }
            pub struct Sip13Rounds;
            impl Sip for Sip13Rounds {
                fn c_rounds(_state: &mut State) {}
                fn d_rounds(_state: &mut State) {}
            }
            pub struct Hasher<S: Sip> {
                state: State,
                _marker: core::marker::PhantomData<S>,
            }
            impl<S: Sip> Hasher<S> {
                pub fn write(&mut self) {
                    S::c_rounds(&mut self.state);
                }
            }
            pub struct SipHasher13 {
                hasher: Hasher<Sip13Rounds>,
            }
            impl SipHasher13 {
                pub fn write(&mut self) {
                    self.hasher.write();
                }
            }
            """.trimIndent()
        val sipWitnessKt =
            translateRustSourceToKotlin(
                recognizeRust(sipWitnessRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.hash.sip",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        assertContains(sipWitnessKt, "{ wArg0 -> Sip13Rounds.cRounds(wArg0) }")
    }

    @Test
    fun batch2uForLoopDerefSliceLenMemTakeCrossFileTupleVariantRangeUnionAndCharHelpers() {
        val derefForLoopRs =
            """
            use crate::mem::take;

            pub fn drain_slices(bufs: &mut [IoSlice]) -> usize {
                let _ = take(bufs);
                let mut total = 0;
                for buf in bufs {
                    total += buf.len();
                    consume_bytes(buf);
                }
                total
            }

            pub fn consume_bytes(_b: &[u8]) {}
            """.trimIndent()
        val derefForLoopKt =
            translateRustSourceToKotlin(
                recognizeRust(derefForLoopRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.io.ioslice",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateSymbolSubpackages =
                        mapOf(
                            "take" to listOf("mem", "io.util"),
                            "IoSlice" to listOf("io.ioslice"),
                        ),
                    crateDerefTargetSpecs =
                        mapOf(
                            "IoSlice" to CrateDerefTargetSpec(emptyList(), "List<UByte>"),
                        ),
                ),
            )
        assertContains(derefForLoopKt, "import io.github.kotlinmania.rustlang.core.mem.take")
        assertFalse("io.util.take" in derefForLoopKt, derefForLoopKt)
        assertContains(derefForLoopKt, "buf.len()")
        assertContains(derefForLoopKt, "consumeBytes(buf.asSliceRef())")

        val tupleVarRs =
            """
            pub fn parse_ip(v: Option<Ipv4Addr>) -> Option<IpAddr> {
                v.map(IpAddr::V4)
            }
            """.trimIndent()
        val tupleVarKt =
            translateRustSourceToKotlin(
                recognizeRust(tupleVarRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.net.parser",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateEnumVariantTupleFieldTypes = mapOf("IpAddr.V4" to listOf("Ipv4Addr")),
                ),
            )
        assertContains(tupleVarKt, "{ IpAddr.V4(it) }")

        val rangeAndUnionRs =
            """
            pub union MaybeEscapedData<const N: usize> {
                pub escape_seq: [u8; N],
                pub literal: char,
            }

            pub struct EscapeIter<const N: usize> {
                data: MaybeEscapedData<N>,
                alive: core::ops::Range<u8>,
            }

            pub fn make_seq() -> ([u8; 2], core::ops::Range<u8>) {
                ([1, 2], 0..2)
            }

            pub fn empty_iter<const N: usize>(data: MaybeEscapedData<N>) -> EscapeIter<N> {
                EscapeIter { data, alive: 0..0 }
            }

            pub fn read_first<const N: usize>(e: &EscapeIter<N>) -> &u8 {
                unsafe { e.data.escape_seq.get_unchecked(0) }
            }
            """.trimIndent()
        val rangeAndUnionKt =
            translateRustSourceToKotlin(
                recognizeRust(rangeAndUnionRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.escape",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        assertContains(rangeAndUnionKt, "import io.github.kotlinmania.rustlang.core.ops.range.Range")
        assertContains(rangeAndUnionKt, "Range(start = 0u.toUByte(), end = 2u.toUByte())")
        assertContains(rangeAndUnionKt, "Range(start = 0u.toUByte(), end = 0u.toUByte())")
        assertContains(rangeAndUnionKt, "(e.data.escapeSeq!!).getUnchecked(0u.toUsize())")

        val charHelpersRs =
            """
            pub fn from_byte(b: u8) -> char {
                char::from(b)
            }

            pub fn unchecked_char(v: u32) -> char {
                unsafe { char::from_u32_unchecked(v) }
            }

            pub fn repl() -> char {
                char::REPLACEMENT_CHARACTER
            }
            """.trimIndent()
        val charHelpersKt =
            translateRustSourceToKotlin(
                recognizeRust(charHelpersRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.wtf8",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateCompanionExtensionSubpackages =
                        mapOf(
                            "Char.fromU32Unchecked" to listOf("char.methods"),
                            "Char.REPLACEMENT_CHARACTER" to listOf("char.methods"),
                        ),
                ),
            )
        assertContains(charHelpersKt, "b.toInt().toChar()")
        assertContains(charHelpersKt, "v.toInt().toChar()")
        assertContains(charHelpersKt, "'\\uFFFD'")
        assertFalse("char.methods" in charHelpersKt, charHelpersKt)
    }

    @Test
    fun batch2vCrossFileStandaloneDefaultsSupertraitMarkerAndMemTakeWitness() {
        val traitsRs =
            """
            pub trait Step {
                fn forward(start: Self, n: usize) -> Self;
            }
            pub trait TrustedStep: Step {}
            pub trait MyIter {
                type Item;
                fn next(&mut self) -> Option<Self::Item>;
                fn extra(&self) -> usize {
                    helper_fn()
                }
            }
            fn helper_fn() -> usize {
                1
            }
            """.trimIndent()
        val extStructRs =
            """
            pub struct ExternalStruct {
                pub x: usize,
            }
            """.trimIndent()
        val myEnumRs =
            """
            pub enum MyEnum {
                A = 0,
                B = 1,
            }
            """.trimIndent()
        val implsRs =
            """
            use crate::ext_struct::ExternalStruct;
            use crate::my_enum::MyEnum;
            use crate::traits::{MyIter, TrustedStep};

            impl MyIter for ExternalStruct {
                type Item = usize;
                fn next(&mut self) -> Option<usize> {
                    Some(self.x)
                }
            }

            unsafe impl TrustedStep for MyEnum {}
            """.trimIndent()
        val meta =
            buildCrateRawAbiMetadataFromSources(
                sources =
                    listOf(
                        "traits.rs" to traitsRs,
                        "ext_struct.rs" to extStructRs,
                        "my_enum.rs" to myEnumRs,
                        "impls.rs" to implsRs,
                    ),
                splitModuleRoots = true,
            )
        val implsHeader =
            FileHeaderContext(
                projectNamespace = "io.github.kotlinmania.crate",
                rootProjectNamespace = "io.github.kotlinmania.crate",
                packageName = "io.github.kotlinmania.crate.impls",
                crateNamespaces = mapOf("crate" to "io.github.kotlinmania.crate"),
                crateSymbolSubpackages = meta.symbolSubpackages,
                crateTraitAstRegistryKey = meta.traitAstRegistryKey,
                crateSelfParameterizedTraits = meta.selfParameterizedTraits,
                crateCrossFileTraitImpls = meta.crossFileTraitImpls,
                crateOwnerImplementedTraits = meta.ownerImplementedTraits,
            )
        val implsKt =
            translateRustSourceToKotlin(
                recognizeRust(implsRs),
                implsHeader,
            )
        assertContains(implsKt, "fun ExternalStruct.next(")
        assertFalse("fun ExternalStruct.extra(" in implsKt, "Cross-file trait defaults must not be materialized:\n$implsKt")

        val myEnumKt =
            translateRustSourceToKotlin(
                recognizeRust(myEnumRs),
                implsHeader.copy(packageName = "io.github.kotlinmania.crate.my_enum"),
            )
        assertFalse("TrustedStep" in myEnumKt, "Cross-file supertrait with abstract methods must not attach TrustedStep:\n$myEnumKt")

        val memTakeRs =
            """
            use core::mem;

            pub fn take_slice(bufs: &mut &mut [u8]) -> &mut [u8] {
                mem::take(bufs)
            }

            pub fn take_generic<T: Default>(x: &mut T) -> T {
                mem::take(x)
            }
            """.trimIndent()
        val memTakeKt =
            translateRustSourceToKotlin(
                recognizeRust(memTakeRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.io.ioslice",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        assertContains(memTakeKt, "return mem.take(bufs)")
        assertContains(memTakeKt, "take(x, defaultTFn)")
    }

    @Test
    fun batch2wCfgSelectTypeSelfPrimConstUncheckedOptionSingleSliceFmtAndVariantNumeric() {
        val rs =
            """
            use core::fmt::Formatter;

            pub type RawOsError = cfg_select! {
                target_os = "uefi" => usize,
                target_pointer_width = "16" => i16,
                _ => i32,
            };

            pub trait Step {
                fn forward(start: Self, n: usize) -> Self;
                fn forward_unchecked(start: Self, n: usize) -> Self;
            }

            impl Step for u8 {
                fn forward(start: Self, n: usize) -> Self {
                    let _ = Self::MAX + 1;
                    start + (n as u8)
                }
                fn forward_unchecked(start: Self, n: usize) -> Self {
                    start.wrapping_add(n as u8)
                }
            }

            impl Step for i128 {
                fn forward(start: Self, n: usize) -> Self {
                    let _ = Self::MIN - 1;
                    start
                }
                fn forward_unchecked(start: Self, n: usize) -> Self {
                    unsafe { start.checked_add_unsigned(n as u128).unwrap_unchecked() }
                }
            }

            pub fn char_bounds() -> (char, char) {
                (char::MIN, char::MAX)
            }

            pub fn unpack_single<T>(array: [T; 1]) -> T {
                let [t] = array;
                t
            }

            pub fn use_fmt(fmt: &mut Formatter<'_>) -> usize {
                let _ = fmt;
                0
            }

            pub enum SeekFrom {
                Start(u64),
            }

            pub fn rewind_seek() -> SeekFrom {
                SeekFrom::Start(0)
            }

            pub struct Hasher<S>(S);
            impl<S> Hasher<S> {
                pub fn new_with_keys(key0: u64, key1: u64) -> Self {
                    let _ = (key0, key1);
                    loop {}
                }
            }
            pub fn default_hasher<S>() -> Hasher<S> {
                Hasher::new_with_keys(0, 0)
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.batch2w",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        assertContains(kt, "public typealias RawOsError = Int")
        assertContains(kt, "1u.toUByte()")
        assertContains(kt, "I128(0x0L, 0x1uL)")
        assertContains(kt, "checkedAddUnsigned(")
        assertContains(kt, ")!!")
        assertFalse("unwrapUnchecked" in kt, kt)
        assertContains(kt, "Char.MIN_VALUE")
        assertContains(kt, "Char.MAX_VALUE")
        assertContains(kt, "val t = array[0]")
        assertContains(kt, "fmt: StringBuilder")
        assertContains(kt, "SeekFrom.Start(0uL)")
        assertContains(kt, "Hasher.newWithKeys<S>(0uL, 0uL)")
    }

    @Test
    fun batch2xStepComparableCrateFmtResultAppendableBridgeAndAutoImports() {
        val rs =
            """
            pub trait Step: Clone + PartialOrd + Sized {
                fn forward(start: Self, n: usize) -> Self;
            }

            pub struct DisplayBuffer {
                len: usize,
            }

            impl crate::fmt::Write for DisplayBuffer {
                fn write_str(&mut self, _s: &str) -> crate::fmt::Result {
                    self.len += 1;
                    Ok(())
                }
            }

            pub fn check_fmt_and_oct(f: &mut crate::fmt::Formatter<'_>, b: u8) -> (bool, bool) {
                let has_fmt = f.width().is_some() || f.precision().is_some();
                (has_fmt, b.is_ascii_octdigit())
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.net.displaybuffer",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        assertContains(kt, "public interface Step<T> : Comparable<T>")
        assertContains(kt, "public open class DisplayBuffer(public var len: Usize) : Appendable")
        assertContains(kt, "public open fun writeStr(s: String): Result<Unit, Error>")
        assertContains(kt, "public override fun append(value: CharSequence?): Appendable")
        assertContains(kt, "public override fun append(value: CharSequence?, startIndex: Int, endIndex: Int): Appendable")
        assertContains(kt, "public override fun append(value: Char): Appendable")
        assertContains(kt, "public open fun writeFmt(s: String): Result<Unit, Error> = this.writeStr(s)")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.fmt.width")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.fmt.precision")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.char.methods.isAsciiOctdigit")
    }

    @Test
    fun batch2yFmtResultErrorMaybeUninitListIterFindWildcardClosureTraitSelfCastAndPtrTurbofish() {
        val rs =
            """
            pub struct Formatter;
            pub struct NonNull<T>(*mut T);
            pub struct AtomicPtr<T>(*mut T);
            pub struct MaybeUninit<T>(T);
            pub trait Display {
                fn fmt(&self, f: &mut Formatter) -> core::fmt::Result;
            }
            pub trait Write {
                fn write_str(&mut self, s: &str) -> Result<(), u32>;
                fn by_ref(&mut self) -> &mut Self { self }
                fn helper_wrap(&mut self) -> Result<(), u32> {
                    default_write(self)
                }
            }
            pub fn default_write<W: Write + ?Sized>(w: &mut W) -> Result<(), u32> {
                w.write_str("")
            }
            pub fn find_positive(xs: &[i32]) -> Option<&i32> {
                xs.iter().find(|&&x| x > 0)
            }
            pub fn find_char_idx(s: &str) -> Option<usize> {
                s.find(|c: char| c == 'a')
            }
            pub fn fold_keep_second(xs: &[i32]) -> i32 {
                xs.iter().fold(0, |_, &b| b)
            }
            pub unsafe fn assume_slice(buf: &mut [MaybeUninit<u8>]) -> &mut [u8] {
                unsafe { MaybeUninit::slice_assume_init_mut(buf) }
            }
            pub unsafe fn ptr_helpers(p: *mut u8, f: *mut u32) {
                let _nn = unsafe { NonNull::new_unchecked::<()>(p) };
                let _ap = AtomicPtr::<u32>::new(f);
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.io.write",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.fmt.Error")
        assertContains(kt, "public fun fmt(f: Formatter): Result<Unit, Error>")
        assertContains(kt, "@Suppress(\"UNCHECKED_CAST\")\n    public fun byRef(): T {\n        return (this as T)\n    }")
        assertContains(kt, "public fun helperWrap(): Result<Unit, UInt> {\n        return defaultWrite(this)\n    }")
        assertContains(kt, "public fun <W : Write<*>> defaultWrite(w: W)")
        assertContains(kt, ".find({ x -> x > 0 })")
        assertContains(kt, "s.indexOfFirst({ c: Char -> c == 'a' }).takeIf { it >= 0 }")
        assertContains(kt, "{ _, b -> b }")
        assertContains(kt, "SliceMut<UByte>")
        assertContains(kt, "NonNull.newUnchecked(p)")
        assertContains(kt, "AtomicPtr.new(f)")
    }

    @Test
    fun batch2zMaybeUninitRepeatLayoutErasedPtrNoTypeArgsStepCompanionAndSameImplSiblingCalls() {
        val rs =
            """
            pub struct MaybeUninit<T>(T);
            pub struct NonNull<T>(*mut T);
            pub struct AtomicPtr<T>(*mut T);
            pub struct NonZero<T>(T);
            pub trait Step: Clone + PartialOrd {
                fn forward_checked(start: Self, count: usize) -> Option<Self>;
            }
            impl Step for NonZero<u8> {
                fn forward_checked(start: Self, count: usize) -> Option<Self> {
                    let _a = Self::forward_checked(start, count);
                    Step::forward_checked(start, count)
                }
            }
            impl Step for u16 {
                fn forward_checked(start: Self, count: usize) -> Option<Self> {
                    None
                }
            }
            pub fn uninit_buf() -> [MaybeUninit<u8>; 4] {
                [const { MaybeUninit::uninit() }; 4]
            }
            pub unsafe fn raw_ptr_no_turbofish(p: *mut u8, f: *mut u32) {
                let _nn = unsafe { NonNull::new_unchecked(p) };
                let _ap = AtomicPtr::new(f);
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.iter.range",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        assertContains(kt, "PrimitiveLayouts.U8")
        assertContains(kt, "NonNull.newUnchecked(p)")
        assertContains(kt, "AtomicPtr.new(f)")
        assertFalse(kt.contains("public fun <T : Step<T>>"))
        assertContains(kt, "public fun forwardChecked(start: T, count: Usize): T?")
        assertContains(kt, "val a = stepForwardCheckedNonZeroUByte(start, count)")
        assertContains(kt, "return stepForwardCheckedNonZeroUByte(start, count)")
    }

    @Test
    fun batch2aaDefaultWitnessNotInterceptedNonZeroMinMaxFmtImportsAndMutableMaybeUninitArray() {
        val rs =
            """
            pub struct NonZeroU8Inner;
            pub struct NonZero<T, Inner>(T, Inner);
            pub struct MaybeUninit<T>(T);
            pub struct Formatter;
            pub trait Default {
                fn default() -> Self;
            }
            impl<T: Default, U: Default> Default for (T, U) {
                fn default() -> Self {
                    ({ let x: T = Default::default(); x }, { let x: U = Default::default(); x })
                }
            }
            pub fn use_nonzero_minmax() -> (NonZero<u8, NonZeroU8Inner>, NonZero<u8, NonZeroU8Inner>) {
                (NonZero::<u8, NonZeroU8Inner>::MIN, NonZero::<u8, NonZeroU8Inner>::MAX)
            }
            impl NonZero<u8, NonZeroU8Inner> {
                pub fn min_and_max() -> (Self, Self) {
                    (Self::MIN, Self::MAX)
                }
            }
            pub fn format_parts(f: &mut Formatter, s: &str, x: u8) {
                let _ = f.write_fmt(s);
                let _ = x.fmt(f);
            }
            pub fn make_buf() -> [MaybeUninit<u8>; 8] {
                [const { MaybeUninit::uninit() }; 8]
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.iter.range",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        assertContains(kt, "defaultTFn()")
        assertContains(kt, "defaultUFn()")
        assertContains(kt, "NonZero.newUnchecked<NonZeroU8Inner, UByte>(1u.toUByte())")
        assertContains(kt, "NonZero.newUnchecked<NonZeroU8Inner, UByte>(UByte.MAX_VALUE)")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.fmt.writeFmt")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.fmt.fmt")
        assertContains(kt, "public fun makeBuf(): RustArray<MaybeUninit<UByte>>")
        assertContains(kt, "RustArray.allocate(8, MaybeUninit.typeLayout<UByte>(PrimitiveLayouts.U8)) { MaybeUninit.uninit(PrimitiveLayouts.U8) }")
    }

    @Test
    fun batch2abUseCollisionStepArg0DispatchNonZeroNewRefLetElseVariantAndMutMatchBinding() {
        val rs =
            """
            use crate::num::nonzero::NonZero;
            use crate::ops::Range;
            use crate::range::Range as NewRange;
            pub enum ErrorData<C> {
                Custom(C),
                Empty,
            }
            pub trait Step: Clone + PartialOrd {
                fn forward_checked(start: Self, count: usize) -> Option<Self>;
                fn backward_checked(start: Self, count: usize) -> Option<Self>;
            }
            impl Step for char {
                fn forward_checked(start: Self, count: usize) -> Option<Self> {
                    let start1 = start as u32;
                    let mut res = Step::forward_checked(start1, count)?;
                    if res < 0xD800 {
                        res = Step::forward_checked(res, 1)?;
                    }
                    let _m = Self::MAX;
                    None
                }
                fn backward_checked(_start: Self, _count: usize) -> Option<Self> {
                    let _m = Self::MIN;
                    None
                }
            }
            impl Step for NonZero<u8> {
                fn forward_checked(start: Self, count: usize) -> Option<Self> {
                    if start <= Self::MAX {
                        start.get().checked_add(count as u8).and_then(NonZero::new)
                    } else {
                        None
                    }
                }
                fn backward_checked(start: Self, count: usize) -> Option<Self> {
                    Step::forward_checked(start, count)
                }
            }
            pub fn unwrap_custom<C>(d: ErrorData<C>) -> Option<C> {
                let ErrorData::Custom(c) = d else {
                    return None;
                };
                Some(c)
            }
            pub fn assign_in_match(mut p: (u32, u32)) -> u32 {
                match p {
                    (self_ref, next_v) => {
                        self_ref = next_v;
                        self_ref
                    }
                }
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.iter.range",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateSymbolSubpackages = mapOf("NonZero" to listOf("num.nonzero")),
                ),
            )
        assertFalse(kt.contains("import io.github.kotlinmania.rustlang.core.num.nonzero.compareTo"), "NonZero.compareTo is an instance method, not a package-level function:\n$kt")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.num.nonzero.checkedAdd")
        assertContains(kt, "UInt.forwardChecked(start1, count)")
        assertContains(kt, "res < 0xD800u")
        assertContains(kt, "Char.MAX_VALUE")
        assertContains(kt, "Char.MIN_VALUE")
        assertContains(kt, "{ NonZero.new<NonZeroU8Inner, UByte>(it) }")
        assertContains(kt, "stepForwardCheckedNonZeroUByte(start, count)")
        assertContains(kt, "when (val tryVariant = d) { is ErrorData.Custom -> tryVariant.value; else -> return null }")
        assertContains(kt, "var selfRef = p.first")
        assertFalse(kt.contains("import io.github.kotlinmania.rustlang.core.range.Range\n"))
    }

    @Test
    fun batch2acAmbiguousRangeFieldInherentBoundImplsLetElseCastCharMaxStepAndStructCollision() {
        val meta =
            buildCrateRawAbiMetadataFromSources(
                sources =
                    listOf(
                        "ops/range.rs" to "pub struct Range<Idx> { pub start: Idx, pub end: Idx }\npub struct RangeInclusive<Idx> { pub start: Idx, pub end: Idx }\nimpl<Idx: PartialOrd> RangeInclusive<Idx> { pub fn is_empty(&self) -> bool { false } }",
                        "range.rs" to "pub struct Range<Idx> { pub start: Idx, pub end: Idx }\npub struct RangeInclusive<Idx> { pub start: Idx, pub last: Idx }",
                        "unicode/unicode_data.rs" to "struct Range { start: u16, len: u16 }",
                    ),
                splitModuleRoots = true,
                finalStructs = true,
            )
        assertFalse("Range.start" in meta.structFieldTypes)
        assertFalse("RangeInclusive.isEmpty" in meta.companionExtensionSubpackages)

        val rs =
            """
            use crate::ops::range::{Range as LegacyRange, RangeInclusive as LegacyRangeInclusive};
            use crate::range::{Range, RangeInclusive};
            use crate::net::Ipv4Addr;

            pub trait Step: Clone + PartialOrd {
                fn forward_checked(start: Self, count: usize) -> Option<Self>;
            }

            pub struct Ipv4Addr;
            impl Ipv4Addr {
                pub fn from_bits(bits: u32) -> Self { Self }
                pub fn to_bits(&self) -> u32 { 0 }
            }

            pub struct Range<Idx> {
                pub start: Idx,
                pub end: Idx,
            }

            impl<A: Step> Range<A> {
                pub fn spec_next(&mut self) -> Option<A> {
                    if self.start < self.end {
                        let _n = Step::forward_checked(self.start.clone(), 1)?;
                    }
                    None
                }
            }

            pub enum ErrorData<C> {
                Custom(C),
                Empty,
            }
            pub struct Repr;
            impl Repr {
                pub fn into_data(&self) -> ErrorData<CustomOwner> { ErrorData::Empty }
            }
            pub struct CustomOwner;
            pub struct Error { repr: Repr }
            impl Error {
                pub fn into_custom(&self) -> CustomOwner {
                    let ErrorData::Custom(c) = self.repr.into_data() else { unreachable!() };
                    c
                }
            }

            pub fn char_max_bits() -> u32 {
                char::MAX as u32
            }

            pub fn step_ipv4(start: Ipv4Addr, count: usize) -> Option<Ipv4Addr> {
                u32::forward_checked(start.to_bits(), count).map(Ipv4Addr::from_bits)
            }
            """.trimIndent()
        val collisionRs =
            """
            pub struct IterWrap(pub crate::ops::range::Range<usize>);
            pub fn make_collision_range<A>(s: A, e: A) -> crate::range::Range<A> {
                Range { start: s, end: e }
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.range.iter",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateStructFieldTypes = meta.structFieldTypes,
                    crateCompanionExtensionSubpackages = meta.companionExtensionSubpackages,
                    crateSymbolSubpackages = meta.symbolSubpackages,
                ),
            )
        val collisionKt =
            translateRustSourceToKotlin(
                recognizeRust(collisionRs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.range.iter",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateStructFieldTypes = meta.structFieldTypes,
                    crateCompanionExtensionSubpackages = meta.companionExtensionSubpackages,
                    crateSymbolSubpackages = meta.symbolSubpackages,
                ),
            )
        assertContains(kt, "this.start.clone().let { traitRecv0 -> traitRecv0.forwardChecked(traitRecv0, 1u.toUsize()) }")
        assertFalse(kt.contains("Step.forwardChecked(this.start.clone(), 1)"))
        assertFalse(kt.contains("UShort.forwardChecked"))
        assertContains(kt, "when (val tryVariant = this.repr.intoData()) { is ErrorData.Custom -> tryVariant.value;")
        assertContains(kt, "Char.MAX_VALUE.code.toUInt()")
        assertContains(kt, "UInt.forwardChecked(start.toBits(), count)?.let({ Ipv4Addr.fromBits(it) })")
        assertContains(collisionKt, "io.github.kotlinmania.rustlang.core.range.Range(start = s, end = e)")
    }

    @Test
    fun batch2adCoreMemGetAliasMatchCastSliceImplDerefEnumVariantCallbackPrimitiveSelfAliasAndShadowedAssocBound() {
        val rs =
            """
            pub struct CustomOwner;
            pub enum ErrorData<C> {
                Os(i32),
                Custom(C),
            }
            pub type Inner = ErrorData<CustomOwner>;
            pub struct Repr {
                value: Inner,
            }
            impl Repr {
                pub fn custom_mut(&mut self) -> Option<&mut CustomOwner> {
                    match &mut self.value {
                        ErrorData::Custom(m) => Some(m),
                        _ => None,
                    }
                }
            }

            pub struct IoSlice;
            impl core::ops::Deref for IoSlice {
                type Target = [u8];
                fn deref(&self) -> &[u8] { &[] }
            }
            pub trait Write {
                fn write(&mut self, data: &[u8]) -> usize;
                fn write_vectored(&mut self, bufs: &[IoSlice]) -> usize;
            }
            impl Write for &mut [u8] {
                fn write(&mut self, _data: &[u8]) -> usize { 0 }
                fn write_vectored(&mut self, bufs: &[IoSlice]) -> usize {
                    self.write(bufs[0])
                }
            }

            pub enum IpAddr {
                V4(u32),
                V6(u128),
            }
            pub fn parse_opt_ip(v4: Option<u32>) -> Option<IpAddr> {
                v4.map(IpAddr::V4)
            }

            pub trait ReadNumberHelper: Sized {
                fn checked_mul(&self, other: u8) -> Option<Self>;
            }
            impl ReadNumberHelper for u8 {
                fn checked_mul(&self, other: u8) -> Option<Self> {
                    u8::checked_mul(*self, other)
                }
            }

            pub trait Residual<O> {}
            pub trait Try {
                type Output;
                type Residual: Residual<Self::Output>;
            }
            pub fn spec_try_fold<B, R: Try<Output = B>>(init: B) -> B {
                init
            }

            pub fn slice_get_and_ascii(len: usize) -> usize {
                let b = unknown_buf();
                let _s = &b[0..len];
                b"0123".as_ascii().is_some() as usize
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.net.parser",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateDerefTargetSpecs =
                        mapOf("IoSlice" to CrateDerefTargetSpec(targetRenderedType = "List<UByte>")),
                ),
            )
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.mem.get")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.slice.asAscii")
        assertContains(kt, "is ErrorData.Custom")
        assertContains(kt, "this.write(bufs[0u.toUsize()].asSliceRef())")
        assertContains(kt, "v4?.let({ IpAddr.V4(it) })")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.num.checkedMul as coreNumCheckedMul")
        assertContains(kt, "this.coreNumCheckedMul(other)")
        assertFalse(kt.contains("Residual : Residual<"))
    }

    @Test
    fun batch2aeAsAsciiUnwrapSliceGuardPrimitiveReturnLocalDefaultEnumerateMutLoopAsRefImplAndMutableListArrayCoercion() {
        val rs =
            """
            pub struct Cursor<T> {
                inner: T,
            }

            impl<T: AsRef<[u8]>> Cursor<T> {
                pub fn split_len(&self) -> usize {
                    self.inner.len()
                }
            }

            pub fn take_mut_slice(_buf: &mut [u8]) {}

            pub fn pass_array_to_mut_slice(mut buf: [u8; 4]) {
                take_mut_slice(&mut buf);
            }

            pub fn ascii_check(bytes: &[u8]) -> usize {
                bytes.as_ascii().unwrap().len()
            }

            pub fn seg_arr(flag: bool) -> [u16; 8] {
                if flag {
                    [0, 0, 0, 0, 0, 0, 0, 1]
                } else {
                    [0; 8]
                }
            }

            pub fn guard_and_enumerate_and_local_default(flag: bool) -> usize {
                #[derive(Default)]
                struct Span {
                    start: usize,
                    len: usize,
                }
                let mut current = Span::default();
                let segs = seg_arr(flag);
                let ok = match segs {
                    [a, b, ..] if a == 0 && b < 0x200 => true,
                    _ => false,
                };
                for (i, segment) in segs.iter().enumerate() {
                    if segment == 0 {
                        current.start = i;
                        current.len += 1;
                    }
                }
                let mut groups: [u16; 4] = [0; 4];
                for (j, slot) in groups.iter_mut().enumerate() {
                    *slot = (j as u16) + 1;
                }
                if ok { current.len } else { segs.cmp(&[0; 8]) as usize }
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.net.ipaddr",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.cmp.cmp")
        assertContains(kt, "public fun Cursor<SliceRef<UByte>>.splitLen()")
        assertContains(kt, "takeMutSlice(buf)")
        assertContains(kt, "bytes.asAscii()!!")
        assertFalse(kt.contains(".asAscii().unwrap()"))
        assertContains(kt, "RustArray.zeroed(4, PrimitiveLayouts.U16)")
        assertContains(kt, "var current = Span(0u.toUsize(), 0u.toUsize())")
        assertFalse(kt.contains("Span.default()"))
        assertContains(kt, "segs[1] < 0x200u.toUShort()")
        assertContains(kt, "if (segment == 0u.toUShort())")
        assertContains(kt, "for (at in 0u.toUsize() until groups.len)")
        assertContains(kt, "groups[at] =")
    }

    @Test
    fun batch2afMutableSliceArgDoubleDerefMapOrRangeBoundsContainsCompanionShadowNarrowSubAsciiAsStrAndHashTraits() {
        val rs =
            """
            pub struct IoSlice;
            pub struct AsciiChar(u8);
            pub struct Range<T> {
                pub start: T,
                pub end: T,
            }

            impl<T> Range<T> {
                pub fn contains<U>(&self, item: &U) -> bool
                where
                    T: PartialOrd<U>,
                    U: PartialOrd<T>,
                {
                    <Self as RangeBounds<T>>::contains(self, item)
                }
            }

            pub fn backslash(c: u8) -> u8 {
                c
            }

            pub struct EscapeIterInner<E> {
                e: E,
            }

            impl<E> EscapeIterInner<E> {
                pub fn backslash(c: u8) -> u8 {
                    backslash(c)
                }

                pub fn narrow_len(start: u8, end: u8) -> usize {
                    usize::from(end - start)
                }
            }

            pub fn slice_write(_s: &mut [u8]) {}

            pub fn call_mut_slice(mut arr: [u8; 4]) {
                slice_write(&mut arr);
                slice_write(arr.as_mut_slice());
            }

            pub fn pick_non_empty<'a>(bufs: &'a [IoSlice]) -> &'a [u8] {
                bufs.iter().find(|b| !b.deref().is_empty()).map_or(&[][..], |b| &**b)
            }

            pub fn ascii_slice_str(chars: &[AsciiChar]) -> &str {
                chars.as_str()
            }

            pub trait Hasher {
                fn finish(&self) -> u64;
                fn write(&mut self, bytes: &[u8]);
            }

            pub trait Hash {
                fn hash<H: Hasher>(&self, state: &mut H);
                fn hash_slice<H: Hasher>(data: &[Self], state: &mut H)
                where
                    Self: Sized,
                {
                    for piece in data {
                        piece.hash(state);
                    }
                }
            }

            pub trait BuildHasher {
                type Hasher: Hasher;
                fn build_hasher(&self) -> Self::Hasher;
                fn hash_one<T: Hash>(&self, x: T) -> u64 {
                    let mut hasher = self.build_hasher();
                    x.hash(&mut hasher);
                    hasher.finish()
                }
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.hash",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateDerefTargetSpecs =
                        mapOf("IoSlice" to CrateDerefTargetSpec(targetRenderedType = "List<UByte>")),
                    crateFnParamSimpleTypes =
                        mapOf("sliceWrite" to listOf("List<UByte>")),
                    crateCompanionExtensionSubpackages =
                        mapOf("Hasher.finish" to listOf("hash.sip")),
                ),
            )
        assertContains(kt, "sliceWrite(arr.asMutSlice())")
        assertContains(kt, "SliceRef.empty(PrimitiveLayouts.U8)")
        assertContains(kt, "b.deref()")
        assertContains(kt, "kmCompareValues(startBound0.value, item)")
        assertContains(kt, "io.github.kotlinmania.rustlang.core.hash.backslash(c)")
        assertContains(kt, "(end - start).toUByte()")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.ascii.asciichar.asStr")
        assertFalse(kt.contains("import io.github.kotlinmania.rustlang.core.hash.sip.finish"))
        assertContains(kt, "public interface Hash<T>")
        assertContains(kt, "public companion object")
        assertContains(kt, "public fun <T : Hash<*>, H : Hasher> hashSlice")
        assertContains(kt, "where Hasher : io.github.kotlinmania.rustlang.core.hash.Hasher")
    }

    @Test
    fun batch2agCheckedSignedDiffBuildHasherDetachOwnerAssocNeverShortCircuitTryBlockAndBlanketSizeHintOptionPredicates() {
        val rs =
            """
            use crate::io::size_hint::SizeHint;

            pub trait Hasher {
                fn finish(&self) -> u64;
            }

            pub trait BuildHasher {
                type Hasher: Hasher;
                fn build_hasher(&self) -> Self::Hasher;
            }

            pub struct BuildHasherDefault<H>(core::marker::PhantomData<H>);

            impl<H: Default + Hasher> BuildHasher for BuildHasherDefault<H> {
                type Hasher = H;
                fn build_hasher(&self) -> H {
                    H::default()
                }
            }

            pub trait Try {
                type Output;
                type Residual;
                fn from_output(output: Self::Output) -> Self;
                fn from_residual(residual: Self::Residual) -> Self;
            }

            pub trait Step {}
            pub trait TrustedStep: Step {}

            pub mod ops {
                pub struct RangeInclusive<A> {
                    pub start: A,
                    pub end: A,
                }
            }

            trait RangeInclusiveIteratorImpl {
                type Item;
                fn spec_try_fold<B, F, R>(&mut self, init: B, f: F) -> R
                where
                    R: Try<Output = B>;
            }

            impl<A: Step> RangeInclusiveIteratorImpl for ops::RangeInclusive<A> {
                type Item = A;
                fn spec_try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    R: Try<Output = B>,
                {
                    let mut accum = init;
                    accum = f(accum, self.start)?;
                    try { accum }
                }
            }

            impl<T: TrustedStep> RangeInclusiveIteratorImpl for ops::RangeInclusive<T> {
                fn spec_try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    R: Try<Output = B>,
                {
                    let mut accum = init;
                    accum = f(accum, self.start)?;
                    try { accum }
                }
            }

            impl<A: Step> ops::RangeInclusive<A> {
                fn try_fold<B, F, R>(&mut self, init: B, f: F) -> R
                where
                    R: Try<Output = B>,
                {
                    self.spec_try_fold(init, f)
                }

                fn fold<B, F>(mut self, init: B, f: F) -> B {
                    self.try_fold(init, NeverShortCircuit::wrap_mut_2(f)).0
                }
            }

            pub trait LocalSizeHint {
                fn lower_bound(&self) -> usize;
                fn upper_bound(&self) -> Option<usize>;
            }

            impl<T: ?Sized> LocalSizeHint for T {
                default fn lower_bound(&self) -> usize {
                    0
                }
                default fn upper_bound(&self) -> Option<usize> {
                    None
                }
            }

            pub fn chain_lower<T>(first: &T) -> usize {
                SizeHint::lower_bound(first)
            }

            pub fn seek_check(pos: u64, limit: u64, offset: i64) -> Option<i64> {
                if !pos.checked_add_signed(offset).is_some_and(|p| p <= limit) {
                    return None;
                }
                Some(limit.checked_signed_diff(pos).unwrap())
            }
            """.trimIndent()
        val sizeHintTrait =
            recognizeRust(
                """
                pub trait SizeHint {
                    fn lower_bound(&self) -> usize;
                    fn upper_bound(&self) -> Option<usize>;
                }
                """.trimIndent(),
            ).file.items.filterIsInstance<Item.Trait>().single()
        CrateTraitAstRegistry.register("test-batch2ag-traits", mapOf("SizeHint" to sizeHintTrait))
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.io.util",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateSymbolSubpackages = mapOf("SizeHint" to listOf("io.sizehint")),
                    crateTraitAstRegistryKey = "test-batch2ag-traits",
                    externalCrateTupleStructArity = mapOf("NeverShortCircuit" to 1),
                ),
            )
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.num.checkedSignedDiff")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.io.sizehint.lowerBound")
        assertContains(kt, "first.lowerBound()")
        assertContains(kt, "public fun <H : Hasher> BuildHasherDefault<H>.buildHasher(")
        assertFalse(kt.contains("class BuildHasherDefault<H>") && kt.contains(") : BuildHasher<H>"))
        assertContains(kt, "fromOutputRFn: (B) -> R")
        assertContains(kt, "fromResidualRFn: (Residual) -> R")
        assertContains(kt, "return fromOutputRFn(accum)")
        assertContains(kt, "is ControlFlow.Continue<*, *> -> tryBranch.value")
        assertContains(kt, "is ControlFlow.Break<*, *> -> return fromResidualRFn(tryBranch.value)")
        assertContains(kt, "this.specTryFold(init, f, fromOutputRFn, fromResidualRFn)")
        assertContains(kt, "NeverShortCircuit.fromOutput(")
        assertContains(kt, "NeverShortCircuit.fromResidual<")
        assertContains(kt, ").value")
        assertContains(kt, "public fun lowerBound(): Usize {\n        return 0u.toUsize()\n    }")
        assertContains(kt, "public fun upperBound(): Usize? {\n        return null\n    }")
        assertContains(kt, "?.let({ p -> p <= limit }) == true")
        assertContains(kt, "limit.checkedSignedDiff(pos)!!")
    }

    @Test
    fun batch2ahBlanketTypeIdSipWriteU8OptionNoneCursorMutRefOsFunctionsDerefManuallyDropAndRangeInto() {
        val crossHasher =
            recognizeRust(
                """
                pub trait Hasher {
                    fn finish(&self) -> u64;
                    fn write(&mut self, bytes: &[u8]);
                    fn write_u8(&mut self, i: u8) {
                        self.write(&[i]);
                    }
                }
                """.trimIndent(),
            ).file.items.filterIsInstance<Item.Trait>().single()
        CrateTraitAstRegistry.register("test-batch2ah-traits", mapOf("Hasher" to crossHasher))
        val rs =
            """
            use crate::intrinsics::reflection::type_id;
            use crate::io::error::{Error, ErrorKind};
            use crate::ops::Range as OpsRange;
            use crate::sync::atomic::{AtomicPtr, Ordering};

            pub trait Any {
                fn type_id(&self) -> TypeId;
            }

            impl<T: 'static + ?Sized> Any for T {
                fn type_id(&self) -> TypeId {
                    TypeId::of::<T>()
                }
            }

            pub trait IsUnit {
                const IS_UNIT: bool;
            }

            impl<T: ?Sized> IsUnit for T {
                const IS_UNIT: bool = type_id::<Self>() == type_id::<()>();
            }

            pub struct State {
                pub v0: u64,
            }

            pub trait Sip {
                fn c_rounds(state: &mut State);
            }

            pub struct SipHasher13 {
                hasher: Hasher<Sip13Rounds>,
            }

            pub struct Hasher<S: Sip> {
                pub state: State,
                marker: core::marker::PhantomData<S>,
            }

            impl<S: Sip> crate::hash::Hasher for Hasher<S> {
                fn finish(&self) -> u64 {
                    self.state.v0
                }

                fn write(&mut self, _msg: &[u8]) {
                    S::c_rounds(&mut self.state);
                }

                fn write_str(&mut self, s: &str) {
                    self.write(s.as_bytes());
                    self.write_u8(0xff);
                }
            }

            impl SipHasher13 {
                pub fn write_str(&mut self, s: &str) {
                    self.hasher.write_str(s);
                }

                pub fn check_none(&self) -> Option<()> {
                    assert_failed(AssertKind::Eq, 1usize, 1usize, Option::None);
                    None
                }
            }

            pub struct Cursor<T> {
                inner: T,
                pos: u64,
            }

            impl<T> Cursor<T> {
                pub const fn into_parts_mut(&mut self) -> (&mut u64, &mut T) {
                    (&mut self.pos, &mut self.inner)
                }
            }

            pub struct OsFunctions;

            impl OsFunctions {
                pub const DEFAULT: Self = OsFunctions;
            }

            static OS_FUNCTIONS: AtomicPtr<OsFunctions> = AtomicPtr::new(OsFunctions::DEFAULT as *const _ as *mut _);

            pub fn os_ptr_cast_and_deref() -> OsFunctions {
                unsafe { &*OS_FUNCTIONS.load(Ordering::Relaxed) }
            }

            pub struct Custom;
            pub struct CustomOwner;
            pub struct SimpleMessage;
            pub enum ErrorData<C> {
                Custom(C),
                SimpleMessage(SimpleMessage),
            }

            pub struct Repr(*mut u8, ());

            impl Repr {
                pub fn data(&self) -> ErrorData<&Custom> {
                    unsafe { decode_repr(self.0, |c| &*c) }
                }

                pub fn into_data(self) -> ErrorData<CustomOwner> {
                    let this = core::mem::ManuallyDrop::new(self);
                    unsafe { decode_repr(this.0, |_| CustomOwner) }
                }
            }

            unsafe fn decode_repr<C, F>(ptr: *mut u8, make_custom: F) -> ErrorData<C>
            where
                F: FnOnce(*mut Custom) -> C,
            {
                ErrorData::Custom(make_custom(ptr.cast()))
            }

            pub fn simple_msg_deref(ptr: *mut u8) -> ErrorData<SimpleMessage> {
                unsafe { ErrorData::SimpleMessage(&*ptr.cast::<SimpleMessage>().as_ptr()) }
            }

            pub fn range_bound_user() -> OpsRange<u8> {
                OpsRange { start: 0, end: 1 }
            }

            pub fn error_from_kind(flag: bool) -> core::result::Result<(), Error> {
                if !flag {
                    return Err(ErrorKind::InvalidInput.into());
                }
                Ok(())
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.io.util",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateSymbolSubpackages =
                        mapOf(
                            "Hasher" to listOf("hash"),
                            "Range" to listOf("ops.range", "range"),
                            "Error" to listOf("io.error"),
                            "ErrorKind" to listOf("io.error"),
                        ),
                    crateSubpackageRawLeafNames = mapOf("hash" to "hash", "ops" to "ops", "ops.range" to "range", "range" to "range", "io.error" to "error"),
                    crateTraitAstRegistryKey = "test-batch2ah-traits",
                    crateFromImplPairs = setOf("Error" to "ErrorKind"),
                ),
            )
        assertFalse(kt.contains("public fun typeId(): TypeId = RustTypeId.of<T>()"))
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.RustTypeId")
        assertContains(kt, "RustTypeId.of<Any>() == RustTypeId.of<Unit>()")
        assertContains(kt, "this.hasher.writeStr(s, { wArg0 -> Sip13Rounds.cRounds(wArg0) })")
        assertContains(kt, "public open fun writeU8(i: UByte, cRoundsSFn: (State) -> Unit)")
        assertContains(kt, "assertFailed(AssertKind.Eq, 1u.toUsize(), 1u.toUsize(), null)")
        assertContains(kt, "Pair(MutRef(allocateNativeCell(this.pos, PrimitiveLayouts.U64).rawAddress, PrimitiveLayouts.U64), this.inner)")
        assertContains(kt, "constPtrFromRustCast(OsFunctions.DEFAULT)")
        assertContains(kt, "rustDerefPtr<OsFunctions>(")
        assertContains(kt, "(Custom.TYPE_LAYOUT).readNative((c).rawAddress)")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.mem.manuallydrop.ManuallyDrop")
        assertContains(kt, "val thisRef = ManuallyDrop.new(this)")
        assertContains(kt, "(thisRef).deref().field0")
        assertContains(kt, "ErrorData.SimpleMessage(rustDerefPtr<SimpleMessage>(ptr.cast().asPtr()))")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.ops.range.Range")
        assertContains(kt, "Error.from(ErrorKind.InvalidInput)")
    }

    @Test
    fun batch2aiUtilQualifiedFromReprBitpackedPrivateFromPrimBorrowedBufAndParserWitnesses() {
        val rs =
            """
            use crate::fmt::Error;
            use crate::mem::MaybeUninit;
            use crate::ptr::NonNull;
            use crate::slice;

            pub fn fmt_err(e: Error) -> Error {
                e
            }

            pub fn invalid_input_err() -> crate::result::Result<(), crate::io::error::Error> {
                Err(crate::io::error::ErrorKind::InvalidInput.into())
            }

            pub fn decode_kind(kind_bits: u32) -> crate::io::error::ErrorKind {
                crate::io::error::ErrorKind::from_prim(kind_bits).unwrap_or_else(|| unreachable_unchecked())
            }

            pub struct BorrowedBuf<'data, T> {
                buf: &'data mut [MaybeUninit<T>],
                filled: usize,
                init: bool,
            }

            impl<'data, T: Copy> From<&'data mut [T]> for BorrowedBuf<'data, T> {
                fn from(slice: &'data mut [T]) -> BorrowedBuf<'data, T> {
                    BorrowedBuf {
                        buf: unsafe { &mut *(slice as *mut [T] as *mut [MaybeUninit<T>]) },
                        filled: 0,
                        init: true,
                    }
                }
            }

            pub struct BorrowedCursor<'a, T> {
                buf: NonNull<MaybeUninit<T>>,
                borrowed_buf: NonNull<BorrowedBuf<'a, T>>,
            }

            impl<'a, T> BorrowedCursor<'a, T> {
                fn buf_mut(&mut self) -> &mut [MaybeUninit<T>] {
                    let len = self.buf_len();
                    unsafe { slice::from_raw_parts_mut(self.buf.as_ptr(), len) }
                }

                fn buf_len(&self) -> usize {
                    unsafe {
                        let borrowed_buf = self.borrowed_buf.as_ptr();
                        let buf_ptr: *const &'a mut [MaybeUninit<T>] = &raw const (*borrowed_buf).buf;
                        let buf_ptr: *const *const [MaybeUninit<T>] = buf_ptr.cast();
                        let buf: *const [MaybeUninit<T>] = *buf_ptr;
                        buf.len()
                    }
                }

                fn unfilled_slice(&mut self) -> &mut [MaybeUninit<T>] {
                    let filled = self.filled();
                    unsafe { self.buf_mut().get_unchecked_mut(filled..) }
                }

                fn filled(&self) -> usize {
                    unsafe { (*self.borrowed_buf.as_ptr()).filled }
                }

                unsafe fn set_buf_init(&mut self, init: bool) {
                    unsafe {
                        (*self.borrowed_buf.as_ptr()).init = init;
                    }
                }
            }

            impl<'a, T: Default + Copy> BorrowedCursor<'a, T> {
                pub fn ensure_init(&mut self) -> &mut [T] {
                    self.unfilled_slice().write_default();
                    unsafe { self.set_buf_init(true) };
                    unsafe { self.unfilled_slice().assume_init_mut() }
                }
            }

            trait ReadNumberHelper: Sized {
                const ZERO: Self;
                fn checked_mul(&self, other: u32) -> Option<Self>;
                fn checked_add(&self, other: u32) -> Option<Self>;
            }

            impl ReadNumberHelper for u8 {
                const ZERO: Self = 0;
                fn checked_mul(&self, other: u32) -> Option<Self> { None }
                fn checked_add(&self, other: u32) -> Option<Self> { None }
            }

            impl ReadNumberHelper for u16 {
                const ZERO: Self = 0;
                fn checked_mul(&self, other: u32) -> Option<Self> { None }
                fn checked_add(&self, other: u32) -> Option<Self> { None }
            }

            pub struct Ipv4Addr([u8; 4]);
            pub struct Ipv6Addr([u16; 8]);
            pub struct Parser;

            impl Parser {
                fn read_atomically<T, F>(&mut self, inner: F) -> Option<T>
                where
                    F: FnOnce(&mut Parser) -> Option<T>,
                {
                    inner(self)
                }

                fn read_separator<T, F>(&mut self, _sep: char, _index: usize, inner: F) -> Option<T>
                where
                    F: FnOnce(&mut Parser) -> Option<T>,
                {
                    inner(self)
                }

                fn read_radix_max_digits<T: ReadNumberHelper + TryFrom<u32>>(&mut self, radix: u32) -> Option<T> {
                    let result = radix;
                    result.try_into().ok()
                }

                fn read_decimal<T: ReadNumberHelper>(&mut self, first: u32) -> Option<T> {
                    let mut result = T::ZERO.checked_add(first)?;
                    result = result.checked_mul(10)?;
                    Some(result)
                }

                fn read_ipv4_addr(&mut self) -> Option<Ipv4Addr> {
                    let mut groups = [0; 4];
                    for (i, slot) in groups.iter_mut().enumerate() {
                        *slot = self.read_separator('.', i, |p| p.read_radix_max_digits(10))?;
                    }
                    Some(groups.into())
                }

                fn read_ipv6_addr(&mut self) -> Option<Ipv6Addr> {
                    fn read_groups(p: &mut Parser, groups: &mut [u16]) -> usize {
                        for (i, slot) in groups.iter_mut().enumerate() {
                            let group = p.read_separator(':', i, |p| p.read_radix_max_digits(16));
                            match group {
                                Some(g) => *slot = g,
                                None => return i,
                            }
                        }
                        groups.len()
                    }
                    let mut tail = [0; 7];
                    let limit = 4;
                    let _ = read_groups(self, &mut tail[..limit]);
                    let mut head = [0; 8];
                    let _ = read_groups(self, &mut head);
                    Some(head.into())
                }

                fn read_port(&mut self) -> Option<u16> {
                    self.read_atomically(|p| p.read_decimal(1))
                }
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.net.parser",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateSymbolSubpackages =
                        mapOf(
                            "ErrorKind" to listOf("io.error"),
                            "Error" to listOf("fmt", "io.error"),
                        ),
                    crateFnReturnTypes = mapOf("ErrorKind.fromPrim" to "ErrorKind?"),
                    crateFromImplPairs =
                        setOf(
                            "Error" to "ErrorKind",
                            "Ipv4Addr" to "UByteArray",
                            "Ipv6Addr" to "UShortArray",
                        ),
                ),
            )
        assertContains(kt, "io.github.kotlinmania.rustlang.core.io.error.Error.from(ErrorKind.InvalidInput)")
        assertContains(kt, "ErrorKind.fromPrim(kindBits) ?: unreachableUnchecked()")
        assertContains(kt, "BorrowedBuf(buf = rustDerefPtr<SliceRef<MaybeUninit<T>>>")
        assertContains(kt, "linearMutSliceView(this.buf.asPtr(), len, MaybeUninit.typeLayout(NativeHandleTypeLayout<T>()))")
        assertContains(kt, "addrOf(rustDerefPtr<BorrowedBuf<T>>(borrowedBuf).buf)")
        assertContains(kt, "rustDerefPtr<BorrowedBuf<T>>(this.borrowedBuf.asPtr()).filled")
        assertContains(kt, "rustDerefPtr<BorrowedBuf<T>>(this.borrowedBuf.asPtr()).init = init")
        assertContains(kt, "this.unfilledSlice().writeDefault(defaultTFn)")
        assertContains(kt, "public open fun <T> readRadixMaxDigits(radix: UInt, tryFromTFn: (UInt) -> Result<T, *>): T?")
        assertContains(kt, "tryFromTFn(result).ok()")
        assertContains(kt, "checkedAddTFn(zeroTVal, first)")
        assertContains(kt, "checkedMulTFn(result, 10u)")
        assertContains(kt, "RustArray.zeroed(4, PrimitiveLayouts.U8)")
        assertContains(kt, "UByte.tryFrom(wArg0)")
        assertContains(kt, "Ipv4Addr.from(groups.toUByteArray())")
        assertContains(kt, "RustArray.zeroed(7, PrimitiveLayouts.U16)")
        assertContains(kt, "UShort.tryFrom(wArg0)")
        assertContains(kt, "Ipv6Addr.from(head.toUShortArray())")
        assertContains(kt, "UShort.ZERO")
    }

    @Test
    fun batch2ajWtf8AndAnyLowering() {
        val rs =
            """
            use crate::intrinsics::reflection::{type_id, type_id_vtable};
            use crate::mem::type_info::{TraitImpl, TypeKind};
            use crate::{hash, ptr, str};

            pub trait Any {
                fn type_id(&self) -> TypeId;
            }

            impl<T: 'static + ?Sized> Any for T {
                fn type_id(&self) -> TypeId {
                    TypeId::of::<T>()
                }
            }

            impl dyn Any {
                pub fn is<T: Any>(&self) -> bool {
                    TypeId::of::<T>() == self.type_id()
                }

                pub unsafe fn downcast_unchecked_ref<T: Any>(&self) -> &T {
                    debug_assert!(self.is::<T>());
                    unsafe { &*(self as *const dyn Any as *const T) }
                }

                pub unsafe fn downcast_unchecked_mut<T: Any>(&mut self) -> &mut T {
                    debug_assert!(self.is::<T>());
                    unsafe { &mut *(self as *mut dyn Any as *mut T) }
                }
            }

            impl dyn Any + Send {
                pub unsafe fn downcast_unchecked_ref<T: Any>(&self) -> &T {
                    unsafe { <dyn Any>::downcast_unchecked_ref::<T>(self) }
                }
            }

            pub struct TypeId {
                pub(crate) data: [*const (); 4],
            }

            impl TypeId {
                pub const fn of<T: ?Sized + 'static>() -> TypeId {
                    const { type_id::<T>() }
                }

                pub fn trait_info_of<T: TryAsDynCompatible + ?Sized>(self) -> Option<TraitImpl<T>> {
                    unsafe { core::mem::transmute(self.trait_info_of_trait_type_id(const { type_id::<T>() })) }
                }

                pub fn trait_info_of_trait_type_id(self, trait_ty: TypeId) -> Option<TraitImpl<*const ()>> {
                    if self.size().is_none() {
                        return None;
                    }
                    if matches!(trait_ty.info().kind, TypeKind::DynTrait(_))
                        && let Some(vtable) = type_id_vtable(self, trait_ty)
                    {
                        Some(TraitImpl { vtable })
                    } else {
                        None
                    }
                }

                pub fn as_u128(self) -> u128 {
                    let mut bytes = [0; 16];
                    for (i, chunk) in self.data.iter().copied().enumerate() {
                        let chunk = (chunk.addr() as u32).to_le_bytes();
                        let start = i * chunk.len();
                        bytes[start..(start + chunk.len())].copy_from_slice(&chunk);
                    }
                    u128::from_ne_bytes(bytes)
                }
            }

            pub trait TryAsDynCompatible {}

            pub const fn try_as_dyn<T: ?Sized, U: TryAsDynCompatible + ?Sized>(t: &T) -> Option<&U> {
                let vtable = const { type_id::<T>().trait_info_of::<U>().as_ref().map(TraitImpl::get_vtable) };
                match vtable {
                    Some(dyn_metadata) => {
                        let pointer = ptr::from_raw_parts(t as *const T as *const (), dyn_metadata);
                        Some(unsafe { &*pointer })
                    }
                    None => None,
                }
            }

            pub const fn try_as_dyn_mut<T: ?Sized, U: TryAsDynCompatible + ?Sized>(t: &mut T) -> Option<&mut U> {
                let vtable = const { type_id::<T>().trait_info_of::<U>().as_ref().map(TraitImpl::get_vtable) };
                match vtable {
                    Some(dyn_metadata) => {
                        let pointer = ptr::from_raw_parts_mut(t as *mut T as *mut (), dyn_metadata);
                        Some(unsafe { &mut *pointer })
                    }
                    None => None,
                }
            }

            pub struct Wtf8Wrap { bytes: [u8] }
            impl Wtf8Wrap {
                pub fn as_str(&self) -> Result<&str, str::Utf8Error> {
                    str::from_utf8(&self.bytes)
                }

                pub fn make_lower(&mut self) {
                    self.bytes.make_ascii_lowercase()
                }

                pub fn count_chars(&self, s: &str) -> usize {
                    for c in s.chars() {
                        let _ = c.escape_debug_ext(EscapeDebugExtArgs { escape_single_quote: false, escape_double_quote: true, .. });
                    }
                    s.chars().count()
                }

                pub unsafe fn clone_bytes(&self, dst: *mut ()) {
                    unsafe { self.bytes.clone_to_uninit(dst) }
                }
            }

            impl hash::Hash for Wtf8Wrap {
                fn hash<H: hash::Hasher>(&self, state: &mut H) {
                    state.write(&self.bytes);
                }
            }

            pub fn check_surrogate_guard(mut iter: impl Iterator<Item = u8>) -> u8 {
                match (iter.next(), iter.next()) {
                    (Some(b2), Some(_b3)) if b2 >= 0xA0 => b2,
                    _ => 0,
                }
            }

            pub fn encode_next(cp: u32) -> u16 {
                let mut buf = [0; 2];
                let _ = encode_utf16_raw(cp, &mut buf);
                buf[0]
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                FileHeaderContext(
                    projectNamespace = "io.github.kotlinmania.rustlang.core",
                    packageName = "io.github.kotlinmania.rustlang.core.any",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    crateSymbolSubpackages =
                        mapOf(
                            "Utf8Error" to listOf("str.error"),
                            "TraitImpl" to listOf("mem.typeinfo"),
                            "TypeKind" to listOf("mem.typeinfo"),
                            "typeId" to listOf("intrinsics.reflection"),
                            "typeIdVtable" to listOf("intrinsics.reflection"),
                            "fromRawParts" to listOf("ptr.metadata"),
                            "fromRawPartsMut" to listOf("ptr.metadata"),
                        ),
                    crateFnReturnTypes =
                        mapOf(
                            "ptr.metadata.fromRawParts" to "ConstPtr",
                            "ptr.metadata.fromRawPartsMut" to "MutPtr",
                            "fromRawParts" to "ConstPtr",
                            "fromRawPartsMut" to "MutPtr",
                        ),
                    crateInstanceMethodKeys = setOf("TraitImpl.getVtable"),
                ),
            )
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.str.error.Utf8Error")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.str.rustChars")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.clone.cloneToUninit")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.char.methods.makeAsciiLowercase")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.char.methods.escapeDebugExt")
        assertContains(kt, "s.rustChars()")
        assertContains(kt, "public inline fun <reified T> T.typeId(): TypeId")
        assertContains(kt, "return TypeId.of<T>()")
        assertContains(kt, "public inline fun <reified T> Any.isMatch(): Boolean")
        assertContains(kt, "public inline fun <reified T> Any.downcastUncheckedRef(")
        assertContains(kt, "public inline fun <reified T> Any.downcastUncheckedMut(")
        assertContains(kt, "public inline fun <reified T : TryAsDynCompatible> traitInfoOf(")
        assertContains(kt, "public inline fun <reified T> of(): TypeId")
        assertContains(kt, "return typeId<T>()")
        assertContains(kt, "RustArray.zeroed(16, PrimitiveLayouts.U8)")
        assertContains(kt, "this.data.mapIndexed")
        assertContains(kt, "is TypeKind.DynTrait -> true")
        assertContains(kt, "TraitImpl(vtable = vtable)")
        assertContains(kt, "?.let({ it.getVtable() })")
        assertContains(kt, "rustDerefPtr<U>(pointer)")
        assertContains(kt, "state = 31 * state + (this.bytes).hashCode()")
        assertContains(kt, "matchVal.first != null && matchVal.second != null && matchVal.first!! >= 0xA0u.toUByte()")
        assertContains(kt, "RustArray.zeroed(2, PrimitiveLayouts.U16)")
        assertTrue("<dyn Any>" !in kt && "Any.downcastUncheckedRef<T>(this)" !in kt)
    }

    @Test
    fun `batch2alWarningFreeLowering eliminates redundant casts conversions and signature mismatches`() {
        val rustSource =
            """
            pub enum Ordering { Less, Equal, Greater }
            pub struct State { pub v0: u64 }
            pub struct Ipv4Addr { pub octets: [u8; 4] }
            impl Ipv4Addr {
                pub fn to_bits(self) -> u32 { 0 }
            }
            impl From<Ipv4Addr> for u32 {
                fn from(ip: Ipv4Addr) -> u32 { ip.to_bits() }
            }

            pub enum IpAddr {
                V4(Ipv4Addr),
                V6(u128),
            }
            impl IpAddr {
                pub fn is_loopback(&self) -> bool {
                    match *self {
                        IpAddr::V4(ip) => ip.to_bits() == 0,
                        IpAddr::V6(_) => false,
                    }
                }
            }

            pub struct Range<Idx> { pub start: Idx, pub end: Idx }
            pub struct EscapeIter { pub alive: Range<u8> }
            impl EscapeIter {
                const LITERAL_ESCAPE_START: u8 = 128;
                pub fn start_byte() -> u8 { Self::LITERAL_ESCAPE_START }
                pub fn printable() -> Self { Self { alive: Self::LITERAL_ESCAPE_START..(Self::LITERAL_ESCAPE_START + 1) } }
            }

            pub fn cmp_quad_elem<T, U, V, W>(a: (T, U, V, W), b: (T, U, V, W)) -> Option<Ordering> {
                a.0.partial_cmp(&b.0)
            }

            pub fn check_opt_chain(opt: Option<u8>, idx: usize, len: usize) -> usize {
                match opt {
                    Some(c) => c as usize,
                    None if idx == len => 0,
                    None => 1,
                }
            }

            pub trait Sip {
                fn c_rounds(_: &mut State);
            }
            pub struct Sip13Rounds;
            impl Sip for Sip13Rounds {
                fn c_rounds(state: &mut State) { state.v0 = 1; }
            }

            pub fn checked_step_u8(start: u8, n: usize) -> Option<u8> {
                match u8::try_from(n) {
                    Ok(n1) => start.checked_add(n1),
                    Err(_) => None,
                }
            }

            pub fn checked_mul_u32(a: u32, other: u32) -> Option<u32> {
                a.checked_mul(other.try_into().ok()?)
            }

            pub fn raw_slice_view(ptr: *const u8, len: usize) -> &'static [u8] {
                unsafe { slice::from_raw_parts(ptr, len) }
            }

            pub fn encode_raw_os(code: RawOsError) -> usize {
                code as usize
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rustSource),
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.rustlang.core.batch2al",
                        projectNamespace = "io.github.kotlinmania.rustlang.core",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                        crateSymbolSubpackages = mapOf("RawOsError" to listOf("io.error")),
                        crateNumericTypeKinds = mapOf("io.error.RawOsError" to "I32"),
                    ),
            )
        assertContains(kt, "kmPartialCompareValues(a[0], b[0])")
        assertTrue("as T)" !in kt)
        assertTrue("this as IpAddr.V4" !in kt)
        assertTrue("matchVal == null &&" !in kt)
        assertContains(kt, "idx == len -> 0")
        assertContains(kt, "public fun cRounds(arg0: State)")
        assertContains(kt, "public override fun cRounds(arg0: State)")
        assertContains(kt, "start.checkedAdd(n1)")
        assertTrue("start.checkedAdd(n1.toUByte())" !in kt)
        assertTrue(".ok() ?: return null)).toUInt()" !in kt)
        assertContains(kt, "linearSliceView(ptr, len, PrimitiveLayouts.U8)")
        assertContains(kt, "return ip.toBits()")
        assertTrue("ip.toBits().toUInt()" !in kt)
        assertContains(kt, "return EscapeIter.LITERAL_ESCAPE_START")
        assertContains(kt, "Range(start = EscapeIter.LITERAL_ESCAPE_START, end = (EscapeIter.LITERAL_ESCAPE_START + 1u.toUByte()).toUByte())")
        assertTrue("LITERAL_ESCAPE_START.toUByte()" !in kt)
        assertContains(kt, "return code")
        assertTrue("code.toInt()" !in kt)
    }

    @Test
    fun `batch2amJvmPlatformDeclarationClashLowering annotates colliding accessors and deduplicates erased fn overloads`() {
        val rustSource =
            """
            pub trait Step {}
            pub trait TrustedStep: Step {}
            pub trait Try {}
            pub struct RangeInclusive<Idx> { pub start: Idx, pub end: Idx }

            pub trait RangeInclusiveIteratorImpl {
                type Item;
                fn spec_try_fold<B, F, R>(&mut self, init: B, f: F) -> R
                where
                    F: FnMut(B, Self::Item) -> R,
                    R: Try;
            }

            impl<A: Step> RangeInclusiveIteratorImpl for RangeInclusive<A> {
                type Item = A;
                fn spec_try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    F: FnMut(B, A) -> R,
                    R: Try,
                {
                    loop {}
                }
            }

            impl<T: TrustedStep> RangeInclusiveIteratorImpl for RangeInclusive<T> {
                type Item = T;
                fn spec_try_fold<B, F, R>(&mut self, init: B, mut f: F) -> R
                where
                    F: FnMut(B, T) -> R,
                    R: Try,
                {
                    loop {}
                }
            }

            pub struct SocketAddrV4 {
                pub ip: u32,
                pub port: u16,
                pub vtable: u64,
            }
            impl SocketAddrV4 {
                pub fn set_ip(&mut self, new_ip: u32) { self.ip = new_ip; }
                pub fn set_port(&mut self, new_port: u16) { self.port = new_port; }
                pub fn get_vtable(&self) -> u64 { self.vtable }
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rustSource),
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.rustlang.core.batch2am",
                        projectNamespace = "io.github.kotlinmania.rustlang.core",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    ),
            )
        assertContains(kt, "@set:kotlin.jvm.JvmName(\"assignIpField\")")
        assertContains(kt, "@set:kotlin.jvm.JvmName(\"assignPortField\")")
        assertContains(kt, "@get:kotlin.jvm.JvmName(\"vtableField\")")
        assertTrue(Regex("""\bfun\b[^{]*\bspecTryFold\(""").findAll(kt.substringAfter("public interface RangeInclusiveIteratorImpl")).count() == 1)
    }

    @Test
    fun batch2anDetektDestructuringAndSwiftExportNonRecursiveBounds() {
        val rs =
            """
            pub trait Hasher {
                fn finish(&self) -> u64;
            }
            pub trait Hash {
                fn hash<H: Hasher>(&self, state: &mut H);
                fn hash_slice<H: Hasher>(data: &[Self], state: &mut H) where Self: Sized {
                    for piece in data {
                        piece.hash(state);
                    }
                }
            }
            pub fn hash_one<T: Hash>(x: &T, s: &mut impl Hasher) {
                x.hash(s);
            }

            pub trait Write {
                fn write(&mut self, buf: &[u8]) -> usize;
                fn flush(&mut self);
                fn write_fmt(&mut self, args: u32) {
                    default_write_fmt(self, args);
                }
                fn by_ref(&mut self) -> &mut Self {
                    self
                }
            }
            pub fn default_write_fmt<W: Write + ?Sized>(this: &mut W, _args: u32) {
                this.flush();
            }

            pub trait Step: PartialOrd + Clone {
                fn steps_between(start: &Self, end: &Self) -> (usize, Option<usize>);
                fn forward_checked(start: Self, count: usize) -> Option<Self>;
            }
            pub struct Range<Idx> {
                pub start: Idx,
                pub end: Idx,
            }
            impl<A: Step> Range<A> {
                pub fn count_steps(&self) -> usize {
                    Step::steps_between(&self.start, &self.end).0
                }
                pub fn advance_one(&mut self) -> Option<A> {
                    Step::forward_checked(self.start.clone(), 1)
                }
            }

            pub fn tuple_destructure_four(t: (u8, u8, u8, u8)) -> u8 {
                let (a, b, c, d) = t;
                a + b + c + d
            }
            pub fn generic_tuple_destructure_four<A, B, C, D>(t: (A, B, C, D)) -> A {
                let (a, _b, _c, _d) = t;
                a
            }
            pub fn slice_destructure_four(s: &[u8]) -> u8 {
                if let [a, b, c, d] = *s {
                    a + b + c + d
                } else {
                    0
                }
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.rustlang.core.batch2an",
                        projectNamespace = "io.github.kotlinmania.rustlang.core",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    ),
            )
        assertFalse(kt.contains("val (a, b, c, d) ="))
        assertFalse(kt.contains("val (a, _b, _c, _d) ="))
        assertContains(kt, "public interface Hash<T>")
        assertContains(kt, "(piece as Hash<*>).hash(state)")
        assertContains(kt, "public fun <T : Hash<*>, H : Hasher> hashSlice")
        assertContains(kt, "public fun <T : Hash<*>> hashOne")
        assertContains(kt, "public interface Write<T>")
        assertContains(kt, "defaultWriteFmt(this, args)")
        assertContains(kt, "public fun <W : Write<*>> defaultWriteFmt")
        assertFalse(kt.contains("public fun <T : Step<T>>"))
        assertContains(kt, "this.start.stepsBetween(this.start, this.end)")
        assertContains(kt, "this.start.clone().let { traitRecv0 -> traitRecv0.forwardChecked(traitRecv0, 1u.toUsize()) }")
    }

    @Test
    fun batch2apStructFieldSameNamedMethodCollisionInternalVisibility() {
        val rs =
            """
            pub struct SocketAddrV4 {
                ip: u32,
                port: u16,
                pub raw_port: u16,
            }

            impl SocketAddrV4 {
                pub fn ip(&self) -> u32 {
                    self.ip
                }

                pub fn port(&self) -> u16 {
                    self.port
                }

                pub fn raw_port(&self) -> u16 {
                    self.raw_port
                }
            }

            pub struct PlainPair {
                pub first: u32,
                pub second: u32,
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.rustlang.core.net.socketaddr",
                        projectNamespace = "io.github.kotlinmania.rustlang.core",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    ),
            )
        assertContains(kt, "internal var ip: UInt")
        assertContains(kt, "internal var port: UShort")
        assertContains(kt, "internal var rawPort: UShort")
        assertContains(kt, "public open fun ip(): UInt")
        assertContains(kt, "public open fun port(): UShort")
        assertContains(kt, "public open fun rawPort(): UShort")
        assertContains(kt, "public var first: UInt")
        assertContains(kt, "public var second: UInt")
    }

    @Test
    fun batch2aqDetektCleanUnusedBindingsVarCouldBeValAndImports() {
        val rs =
            """
            #[repr(u32)]
            #[derive(Copy, Clone)]
            pub enum Tag {
                One = 1,
                Two = 2,
            }

            pub enum ControlFlow<B, C> {
                Break(B),
                Continue(C),
            }

            pub enum Repr {
                Simple(u32),
                Other,
            }

            pub fn fmt_match(repr: Repr) -> String {
                match repr {
                    Repr::Simple(ipv4) => format!("::ffff:{ipv4}"),
                    Repr::Other => String::new(),
                }
            }

            impl Repr {
                pub fn data(&self) -> Repr {
                    Repr::Other
                }
            }

            pub struct Item {
                pub x: u32,
            }

            fn touch(_xs: &mut [u8]) {}

            pub fn check_bindings(
                cf: ControlFlow<i32, ()>,
                v: u32,
                repr: Repr,
                items: &[Item],
            ) -> bool {
                let mut groups = [0u8; 4];
                touch(&mut groups);
                groups[0] = 1;
                let _sum = groups[0] as u32 + (v & 0xff) | 0x1;
                let _matched = match repr.data() {
                    Repr::Simple(_) => true,
                    _ => false,
                };
                match cf {
                    ControlFlow::Break(b) => b == 0,
                    ControlFlow::Continue(()) => false,
                } && match v {
                    k if k == 0 => true,
                    _ => items.is_empty(),
                }
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(rs),
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.rustlang.core.sample",
                        projectNamespace = "io.github.kotlinmania.rustlang.core",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                        crateSymbolSubpackages =
                            mapOf(
                                "writeBytes" to listOf("ptr", "ptr.mutptr"),
                                "Error" to listOf("error"),
                            ),
                    ),
            )
        assertContains(kt, "val (ipv4) = repr")
        assertContains(kt, "\"::ffff:${'$'}ipv4\"")
        assertFalse(kt.contains("cfContinueValueVal"), "ControlFlow::Continue(()) must not emit unused cfContinueValueVal:\n$kt")
        assertFalse(kt.contains("val k = v"), "Guard-only binding must not emit unused val k = v:\n$kt")
        assertFalse(kt.contains("val matchVal = "), "Simple type-check match must not emit unused val matchVal:\n$kt")
        assertContains(kt, "groups = RustArray.zeroed(4, PrimitiveLayouts.U8)")
        assertFalse(kt.contains("import kotlin.experimental.and"), "UInt & with C-enum toByte must not import experimental.and:\n$kt")
        assertFalse(kt.contains("import kotlin.experimental.or"), "UInt | with C-enum toByte must not import experimental.or:\n$kt")
        assertFalse(kt.contains("import io.github.kotlinmania.rustlang.core.ptr.writeBytes"), "StructLayout writeBytes must not import core.ptr.writeBytes:\n$kt")
        assertFalse(kt.contains("import io.github.kotlinmania.rustlang.core.error.Error"), "Missing unqualified Error must not import core.error.Error:\n$kt")
    }

    @Test
    fun batch2arObjc2RegressionsAndRustLangCoreImports() {
        val coreHasher =
            recognizeRust(
                """
                pub trait Hasher {
                    fn finish(&self) -> u64;
                }
                """.trimIndent(),
            ).file.items.filterIsInstance<io.github.kotlinmania.syn.Item.Trait>().single()
        CrateTraitAstRegistry.register("test-batch2ar-hasher", mapOf("Hasher" to coreHasher))
        val singleRs =
            """
            use core::hash::Hasher;
            use core::sync::atomic::AtomicPtr;

            pub trait Encode {
                const ENCODING: i32;
            }

            pub trait RefEncode {
                const ENCODING_REF: i32;
            }

            impl<T: Encode> RefEncode for AtomicPtr<T> {
                const ENCODING_REF: i32 = T::ENCODING;
            }

            impl<Ret, A> Encode for extern "C" fn(A) -> Ret {
                const ENCODING: i32 = 1;
            }

            /// - [`DowncastTarget`][${'$'}crate::DowncastTarget]
            pub trait Message {
                fn retain(&self) -> Retained<Self> {
                    Retained(0)
                }
            }

            pub trait ClassType: Message {
                type Super: Message;
            }

            pub trait DowncastTarget: ClassType {}

            pub struct Retained<T>(pub usize);

            impl<T> Retained<T> {
                fn deref(&self) -> &T {
                    loop {}
                }
            }

            impl<T: Message> Retained<T> {
                pub fn clone(&self) -> Retained<T> {
                    self.deref().retain()
                }
            }

            impl<T: PartialEq<U>, U> PartialEq<Retained<U>> for Retained<T> {
                fn eq(&self, other: &Retained<U>) -> bool {
                    (**self).eq(&**other)
                }
                fn ne(&self, other: &Retained<U>) -> bool {
                    (**self).ne(&**other)
                }
            }

            impl<T> Hasher for Retained<T>
            where
                for<'a> &'a T: Hasher,
            {
                fn finish(&self) -> u64 {
                    (&**self).finish()
                }
            }

            pub fn bit_bytes(size_bits: u8, other: usize) -> usize {
                (usize::from(size_bits).next_power_of_two().max(8) / 8).max(other)
            }

            pub fn write_appendable<T: core::fmt::Write>(out: &mut T, args: core::fmt::Arguments<'_>) {
                let _ = out.write_str("hi");
                let _ = out.write_char('!');
                let _ = out.write_fmt(args);
            }

            pub fn finish_hasher<H: Hasher>(h: &H) -> u64 {
                h.finish()
            }
            """.trimIndent()
        val kt =
            translateRustSourceToKotlin(
                recognizeRust(singleRs),
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.objc2.sample",
                        projectNamespace = "io.github.kotlinmania.objc2",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                        crateTraitAstRegistryKey = "test-batch2ar-hasher",
                        externalCrateSymbolPackages =
                            mapOf(
                                "core" to
                                    mapOf(
                                        "Hasher" to listOf("io.github.kotlinmania.rustlang.core.hash"),
                                        "AtomicPtr" to listOf("io.github.kotlinmania.rustlang.core.sync.atomic"),
                                    ),
                            ),
                    ),
            )
        assertFalse(kt.contains("fun interface FnCallback"), "Generic fn ptr impl must not synthesize FnCallback:\n$kt")
        assertFalse(kt.contains(": ClassType<*,"), "Supertype clause must not emit star projection:\n$kt")
        assertFalse(kt.contains(": Message<*>"), "Message with default Self return method and supertype must not emit Message<*>:\n$kt")
        assertContains(kt, "[DowncastTarget]")
        assertFalse(kt.contains("[\$DowncastTarget]"), "KDoc \$crate:: must normalize without leading \$:\n$kt")
        assertFalse(kt.contains("AtomicPtr.ENCODING"), "Generic AtomicPtr<T> const must not emit broken top-level val:\n$kt")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.hash.Hasher")
        assertContains(kt, "public open class Retained<T>(public var value: Usize)")
        assertContains(kt, "public fun <T : Message<T>> Retained<T>.clone(): Retained<T>")
        assertContains(kt, "maxOf(")
        assertContains(kt, "out.append(\"hi\")")
        assertContains(kt, "out.append('!')")
        assertContains(kt, "out.writeFmt(args)")

        val splitSources =
            mapOf(
                "/crate/src/lib.rs" to
                    """
                    mod ffi;
                    mod runtime;
                    mod encode;
                    mod rc;
                    mod forwarding;
                    mod helper;
                    mod msg_send;
                    """.trimIndent(),
                "/crate/src/ffi.rs" to
                    """
                    extern "C" {
                        pub fn objc_msg_send();
                        pub fn objc_msg_send_stret();
                    }
                    """.trimIndent(),
                "/crate/src/runtime.rs" to
                    """
                    use crate::ffi;
                    pub type Imp = unsafe extern "C" fn();
                    pub fn get_imp() -> Imp {
                        ffi::objc_msg_send
                    }
                    pub fn get_imp_cond(flag: bool) -> Imp {
                        if flag {
                            ffi::objc_msg_send
                        } else {
                            ffi::objc_msg_send_stret
                        }
                    }
                    pub trait MsgReceiver {
                        fn send_msg<A: crate::encode::EncodeArgs, R: crate::encode::EncodeReturn>(self, a: A) -> R {
                            A::invoke(get_imp(), a)
                        }
                    }
                    impl MsgReceiver for *mut () {}
                    """.trimIndent(),
                "/crate/src/encode.rs" to
                    """
                    pub trait EncodeReturn {}
                    pub trait EncodeArgs {
                        fn invoke<R: EncodeReturn>(imp: crate::runtime::Imp, a: Self) -> R;
                    }
                    macro_rules! unit_encode_args {
                        () => {
                            impl EncodeArgs for () {
                                fn invoke<R: EncodeReturn>(_imp: crate::runtime::Imp, _a: Self) -> R {
                                    loop {}
                                }
                            }
                        };
                    }
                    unit_encode_args!();
                    """.trimIndent(),
                "/crate/src/rc.rs" to
                    """
                    use core::ops::Deref;
                    pub struct RcBox<T>(pub usize);
                    impl<T> Deref for RcBox<T> {
                        type Target = T;
                        fn deref(&self) -> &T {
                            loop {}
                        }
                    }
                    """.trimIndent(),
                "/crate/src/forwarding.rs" to
                    """
                    use core::hash::Hasher;
                    use crate::rc::RcBox;
                    impl<T: PartialEq<U>, U> PartialEq<RcBox<U>> for RcBox<T> {
                        fn eq(&self, other: &RcBox<U>) -> bool {
                            (**self).eq(&**other)
                        }
                        fn ne(&self, other: &RcBox<U>) -> bool {
                            (**self).ne(&**other)
                        }
                    }
                    impl<T> Hasher for RcBox<T>
                    where
                        for<'a> &'a T: Hasher,
                    {
                        fn finish(&self) -> u64 {
                            (&**self).finish()
                        }
                    }
                    """.trimIndent(),
                "/crate/src/helper.rs" to
                    """
                    use crate::encode::{EncodeArgs, EncodeReturn};
                    use crate::runtime::MsgReceiver;
                    pub trait MsgSendForward {
                        fn forward<A: EncodeArgs, R: EncodeReturn>(ptr: *mut (), a: A) -> R;
                    }
                    impl MsgSendForward for () {
                        fn forward<A: EncodeArgs, R: EncodeReturn>(ptr: *mut (), a: A) -> R {
                            MsgReceiver::send_msg(ptr, a)
                        }
                    }
                    pub fn call_unit<R: EncodeReturn>(ptr: *mut ()) -> R {
                        MsgReceiver::send_msg(ptr, ())
                    }
                    """.trimIndent(),
                "/crate/src/msg_send.rs" to
                    """
                    use crate::encode::{EncodeArgs, EncodeReturn};
                    use crate::runtime::MsgReceiver;
                    pub trait ConvertArguments<Inner: EncodeArgs> {
                        type WritebackOnDrop;
                        fn __into_arguments(self) -> (Inner, Self::WritebackOnDrop);
                    }
                    pub trait RetainSemantics<Receiver, Return> {
                        type ReturnInner: EncodeReturn;
                        fn prepare_message_send(receiver: Receiver) -> *mut ();
                        fn convert_message_return(ret: Self::ReturnInner, ptr: *mut ()) -> Return;
                    }
                    pub trait MsgSend<Receiver, Return> {
                        fn send_message<A: ConvertArguments<Inner>, Inner: EncodeArgs>(receiver: Receiver, args: A) -> Return;
                    }
                    impl<Receiver, Return, MethodFamily> MsgSend<Receiver, Return> for MethodFamily
                    where
                        MethodFamily: RetainSemantics<Receiver, Return>,
                    {
                        fn send_message<A: ConvertArguments<Inner>, Inner: EncodeArgs>(receiver: Receiver, args: A) -> Return {
                            let ptr = Self::prepare_message_send(receiver);
                            let (args, _helper) = A::__into_arguments(args);
                            let ret = MsgReceiver::send_msg(ptr, args);
                            Self::convert_message_return(ret, ptr)
                        }
                    }
                    """.trimIndent(),
            )
        val out =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.objc2sample", "-o", "/crate/out", "/crate/src"),
                sources = splitSources,
                dirRoot = "/crate/src",
                metadataStripPrefix = "/crate/src/",
                rustKotlinProperties =
                    RustKotlinProperties(
                        projectNamespace = "io.github.kotlinmania.objc2sample",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    ),
            )
        val runtimeKt = out.entries.first { it.key.endsWith("Runtime.kt") }.value
        val forwardingKt = out.entries.first { it.key.endsWith("Forwarding.kt") }.value
        val helperKt = out.entries.first { it.key.endsWith("Helper.kt") }.value
        val msgSendKt = out.entries.first { it.key.endsWith("MsgSend.kt") }.value
        assertContains(runtimeKt, "Imp(::objcMsgSend)")
        assertContains(runtimeKt, "Imp(::objcMsgSendStret)")
        assertContains(forwardingKt, "public fun <T> RcBox<T>.finish(): ULong where T : Hasher = (this.deref()).finish()")
        assertContains(forwardingKt, "this.deref() == other.deref()")
        assertContains(forwardingKt, "this.deref() != other.deref()")
        assertContains(helperKt, "invokeAFn: (Imp, A) -> R")
        assertContains(helperKt, "import io.github.kotlinmania.objc2sample.encode.encodeArgsInvoke")
        assertContains(helperKt, "encodeArgsInvoke")
        assertFalse(helperKt.contains("Unit.invoke("), "Unit trait witness must use encodeArgsInvoke, not Unit.invoke:\n$helperKt")
        assertContains(msgSendKt, "import io.github.kotlinmania.objc2sample.runtime.Imp")
        assertContains(msgSendKt, "invokeInnerFn: (Imp, Inner) -> ReturnInner")
        assertContains(msgSendKt, "ptr.sendMsg(args1, invokeInnerFn)")
        assertFalse(msgSendKt.contains("(Any?) -> Any?"), "RetainSemantics send_message witness must infer ReturnInner, not Any?:\n$msgSendKt")

        val onlyHashKt =
            translateRustSourceToKotlin(
                recognizeRust(
                    """
                    use core::hash::{Hash, Hasher};
                    pub struct OnlyHash(pub i32);
                    impl Hash for OnlyHash {
                        fn hash<H: Hasher>(&self, state: &mut H) {
                            self.0.hash(state);
                        }
                    }
                    """.trimIndent(),
                ),
                headerContext =
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.syn",
                        projectNamespace = "io.github.kotlinmania.syn",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                        externalCrateSymbolPackages =
                            mapOf("core" to mapOf("Hasher" to listOf("io.github.kotlinmania.rustlang.core.hash"))),
                    ),
            )
        assertFalse(onlyHashKt.contains("core.hash"), "Unused Hasher import when Hash lowers to hashCode() must be pruned:\n$onlyHashKt")
    }
}
