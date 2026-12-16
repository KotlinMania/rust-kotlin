package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import io.github.kotlinmania.io.files.Path as KmPath

/** Arrays, pointers and numbers that Rust lends to C, and what C writes in them. */
class LentToCTest {
    private val root = KmPath("build/test-scratch/lent-to-c-test")

    private fun deleteTree(path: KmPath) {
        if (!SystemFileSystem.exists(path)) return
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
            for (child in SystemFileSystem.list(path)) deleteTree(child)
        }
        SystemFileSystem.delete(path, mustExist = false)
    }

    private fun writeFile(path: KmPath, content: String) {
        path.parent?.let { SystemFileSystem.createDirectories(it) }
        SystemFileSystem.sink(path).buffered().use { it.writeString(content) }
    }

    @BeforeTest
    fun startEmpty() {
        deleteTree(root)
        clearCargoDiscoveryCache()
    }

    @AfterTest
    fun leaveNothing() {
        clearCargoDiscoveryCache()
        deleteTree(root)
    }

    /** Translates [sources] into a project and gives the file that a path under its `src/` names. */
    private fun translate(case: String, vararg sources: Pair<String, String>): (String) -> String {
        val repo = KmPath(root, "$case/demo-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=io.github.kotlinmania.demo\nproject.features=\n",
        )
        for ((path, text) in sources) writeFile(KmPath(repo, "tmp/demo/src/$path"), text + "\n")
        runSingleFileCommand(args = arrayOf("-r", "--force", KmPath(repo, "tmp/demo/src").toString(), "-o", repo.toString()), report = {})
        return { path -> readKmFileText(KmPath(repo, "src/${path.substringBefore(':')}/kotlin/io/github/kotlinmania/demo/${path.substringAfter(':')}")) }
    }

    @Test
    fun whatCWritesInTheArrayOfANewtypeIsKept() {
        val scalar = translate("newtype", "lib.rs" to "pub mod scalar;", "scalar.rs" to SCALAR)("common/commonMain:scalar/Scalar.kt")
        assertContains(scalar, "val subSlice0 = r.value")
        assertContains(scalar, "x25519ScMask(subSlice0)")
        assertContains(scalar, "r.value = subSlice0")
    }

    @Test
    fun aFunctionOfCThatAClosureDeclaresTakesItsOwnNumbers() {
        val open = translate("closures", "lib.rs" to "pub mod open;", "open.rs" to OPEN)("common/commonMain:open/Open.kt")
        assertContains(open, "openA(output, input, len.toULong())")
        assertContains(open, "openB(output, input, 5uL)")
        assertContains(open, "openB(output, (output).asConstPtr(), n.toULong())")
        assertContains(open, "openC(subSlice0, (p).asConstPtr(), len.toULong())")
    }

    @Test
    fun aPointerThatWritesIsLentToOneThatReads() {
        val pairs = translate("pairs", "lib.rs" to "pub mod pairs;", "pairs.rs" to PAIRS)("common/commonMain:pairs/Pairs.kt")
        assertContains(pairs, "f(r, (r).asConstPtr(), a)")
    }

    @Test
    fun wrappedIntegersAreUnwrappedForCAndWrappedAgain() {
        val pairs = translate("wrapped", "lib.rs" to "pub mod pairs;", "pairs.rs" to PAIRS)("common/commonMain:pairs/Pairs.kt")
        assertContains(pairs, "val subPlace0 = state.map { it.value }.toMutableList()")
        assertContains(pairs, "state[subAt0] = Wrapping(subPlace0[subAt0])")
    }

    @Test
    fun theCellOfALengthIsAsWideAsTheLength() {
        val darwin = translate("length", "lib.rs" to "pub mod darwin;", "darwin.rs" to DARWIN)("common/commonMain:darwin/Darwin.kt")
        assertContains(darwin, "stackFrame.alloc(PrimitiveLayouts.USIZE64, sizeOfVal(")
        assertContains(darwin, ".asMutPtr(), MutPtr(0L), 0uL)")
    }
}

private const val SCALAR = """
pub const SCALAR_LEN: usize = 32;

#[repr(transparent)]
pub struct MaskedScalar([u8; SCALAR_LEN]);

impl MaskedScalar {
    pub fn from_bytes_masked(bytes: [u8; SCALAR_LEN]) -> Self {
        extern "C" {
            fn x25519_sc_mask(a: &mut [u8; SCALAR_LEN]);
        }
        let mut r = Self(bytes);
        unsafe { x25519_sc_mask(&mut r.0) };
        r
    }
}
"""

private const val OPEN = """
fn with_len<R>(data: &mut [u8], f: impl FnOnce(*const u8, *mut u8, usize) -> R) -> R {
    let len = data.len();
    let p = data.as_mut_ptr();
    f(p.cast_const(), p, len)
}

pub fn a(data: &mut [u8]) -> u32 {
    extern "C" {
        fn open_a(output: *mut u8, input: *const u8, len: usize);
    }
    with_len(data, |input, output, len| {
        unsafe { open_a(output, input, len) };
        1
    })
}

pub fn b(data: &mut [u8]) -> u32 {
    with_len(data, |input, output, len| {
        extern "C" {
            fn open_b(output: *mut u8, input: *const u8, len: usize);
        }
        unsafe { open_b(output, input, 5) };
        let n = len;
        unsafe { open_b(output, output, n) };
        1
    })
}

pub fn c(data: &mut [u8], len: usize) -> u32 {
    extern "C" {
        fn open_c(output: *mut u8, input: *const u8, len: usize);
    }
    let p = data.as_mut_ptr();
    unsafe { open_c(p, p, len) };
    1
}
"""

private const val PAIRS = """
use core::num::{NonZeroUsize, Wrapping};

pub struct LenMismatchError(usize);

pub trait AliasingSlices3<T> {
    fn with_pointers_rab<R>(
        self,
        expected_len: usize,
        f: impl FnOnce(*mut T, *const T, *const T) -> R,
    ) -> Result<R, LenMismatchError>
    where
        Self: Sized;
}

pub trait AliasingSlices2<T> {
    fn with_pointers_ra<R>(
        self,
        expected_len: usize,
        f: impl FnOnce(*mut T, *const T) -> R,
    ) -> Result<R, LenMismatchError>
    where
        Self: Sized;
}

impl<T> AliasingSlices2<T> for &mut [T] {
    fn with_pointers_ra<R>(
        self,
        expected_len: usize,
        f: impl FnOnce(*mut T, *const T) -> R,
    ) -> Result<R, LenMismatchError> {
        if self.len() != expected_len {
            return Err(LenMismatchError(self.len()));
        }
        let p = self.as_mut_ptr();
        Ok(f(p, p.cast_const()))
    }
}

pub struct InOut<T>(pub T);

impl<T> AliasingSlices3<T> for InOut<&mut [T]> {
    fn with_pointers_rab<R>(
        self,
        expected_len: usize,
        f: impl FnOnce(*mut T, *const T, *const T) -> R,
    ) -> Result<R, LenMismatchError> {
        <&mut [T] as AliasingSlices2<T>>::with_pointers_ra(self.0, expected_len, |r, a| f(r, r, a))
    }
}

pub unsafe fn glue<U, Cpu, const N: usize>(
    state: &mut [Wrapping<U>; 8],
    data: &[[u8; N]],
    cpu: Cpu,
    f: unsafe extern "C" fn(*mut [Wrapping<U>; 8], *const [u8; N], NonZeroUsize),
) {
    if let Some(blocks) = NonZeroUsize::new(data.len()) {
        let data = data.as_ptr();
        let _: Cpu = cpu;
        unsafe { f(state, data, blocks) }
    }
}

pub fn run(state: &mut [Wrapping<u32>; 8], data: &[[u8; 64]]) {
    extern "C" {
        fn sha256_block(state: *mut [Wrapping<u32>; 8], data: *const [u8; 64], num: NonZeroUsize);
    }
    unsafe { glue::<u32, (), 64>(state, data, (), sha256_block) }
}
"""

private const val DARWIN = """
use core::ffi::{c_char, c_int, c_void};

extern "C" {
    fn sysctlbyname(name: *const c_char, oldp: *mut c_void, oldlenp: *mut usize, newp: *mut c_void, newlen: usize) -> c_int;
}

fn from_mut<T: ?Sized>(r: &mut T) -> *mut T {
    r
}

pub fn detect(name: &core::ffi::CStr) -> bool {
    let mut value: c_int = 0;
    let mut len = core::mem::size_of_val(&value);
    let value_ptr = from_mut(&mut value).cast::<c_void>();
    let rc = unsafe { sysctlbyname(name.as_ptr(), value_ptr, &mut len, core::ptr::null_mut(), 0) };
    if rc != 0 {
        return false;
    }
    if len != core::mem::size_of_val(&value) {
        return false;
    }
    value != 0
}
"""
