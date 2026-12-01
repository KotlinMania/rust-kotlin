package io.github.kotlinmania.rustkotlin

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
        assertContains(kt, "(this as Gen.Pair<E>).field1 == null")
        assertContains(kt, "as Gen.Ref<E>")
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
}
