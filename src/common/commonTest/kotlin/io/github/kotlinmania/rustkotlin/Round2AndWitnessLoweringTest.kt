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
}
