package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.github.kotlinmania.io.files.Path as KmPath

/**
 * In Rust `c_int` is another name for `i32`. The library has a type of its own for each of C's numbers, so the conversion is
 * written that the Rust does not need, and what `i32` has is called on the `Int`.
 */
class CNumbersTest {
    private val root = KmPath("build/test-scratch/c-numbers-test")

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

    private val demo by lazy {
        val repo = KmPath(root, "demo-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=io.github.kotlinmania.demo\nproject.features=\n",
        )
        for ((path, text) in listOf("lib.rs" to LIB, "bssl.rs" to BSSL, "own.rs" to OWN)) writeFile(KmPath(repo, "tmp/demo/src/$path"), text + "\n")
        runSingleFileCommand(args = arrayOf("-r", "--force", KmPath(repo, "tmp/demo/src").toString(), "-o", repo.toString()), report = {})
        val read = { path: String -> readKmFileText(KmPath(repo, "src/${path.substringBefore(':')}/kotlin/io/github/kotlinmania/demo/${path.substringAfter(':')}")) }
        read
    }

    private val functions by lazy { demo("common/commonMain:DemoFunctions.kt") }

    private fun assertWritten(text: String, vararg parts: String) {
        for (part in parts) assertContains(text, part)
    }

    @Test
    fun aForeignFunctionKeepsTheTypesOfC() {
        assertWritten(
            functions,
            "public expect fun setKey(bits: CInt, key: MutPtr): CInt",
            "public expect fun getauxval(type: CUlong): CUlong",
            "public expect fun puts(text: ConstPtr): CInt",
            " == 0.toCInt()",
            "getauxval(AT_HWCAP) and AES == AES",
        )
        val constants = demo("common/commonMain:DemoConstants.kt")
        assertWritten(constants, "AT_HWCAP: CUlong = 16u.toCUlong()", "AES: CUlong = 1u.toCUlong() shl 3")
    }

    @Test
    fun aPlatformFileImportsThem() {
        for (folder in listOf("native/nativeMain", "jvm/jvmMain", "js/jsMain")) {
            val listed = SystemFileSystem.list(KmPath(root, "demo-kotlin/src/$folder/kotlin/io/github/kotlinmania/demo").also { demo("common/commonMain:DemoFunctions.kt") })
            val actuals = listed.filter { it.name.endsWith(".kt") }.map(::readKmFileText).filter { "actual fun setKey(" in it }
            assertTrue(actuals.isNotEmpty(), folder)
            for (text in actuals) {
                for (name in listOf("CInt", "CUlong", "toCInt", "toCUlong")) {
                    assertContains(text, "import io.github.kotlinmania.rustlang.core.ffi.primitives.$name\n", message = folder)
                }
            }
        }
    }

    @Test
    fun aConversionIsWrittenWhereOneIsTakenForTheOther() {
        assertWritten(
            functions,
            "public fun asRust(n: CInt): Int = n.toInt()",
            "public fun asC(n: Int): CInt = (n + 1).toCInt()",
            "public fun ones(n: CInt): UInt = (n.toInt()).countOnes()",
            "public fun wide(n: CInt): Long = n.toLong()",
            "Int.tryFrom(n).map({ number -> number.toCInt() }).ok()",
            "UByte.tryFrom(n.toInt()).ok()",
            "public fun none(): CInt = 0.toCInt()",
            "n.toInt()\n    } else {\n        1\n",
            "1.toCInt()\n    } else {\n        0.toCInt()\n",
            "listOf(1.toCInt(), n.toCInt())",
            "pair == Pair(12.toCInt(), 12)",
            "Pair(n, 2.toCInt()) == Pair(1.toCInt(), n)",
            "n.toUInt().toString(16)",
        )
        assertContains(demo("common/commonMain:DemoStructs.kt"), "Int.tryFrom(value.value).map({ number -> number.toCInt() }).map({ BitLength(it) })")
    }

    @Test
    fun aRangeOfThemGivesThem() {
        assertWritten(
            functions,
            "for (at in 0 until n.toInt()) {\n        val i = at.toCInt()\n        sum += i\n",
            "(0 until n.toInt()).map { it.toCInt() }.map(",
            "list.fold(CInt.ZERO) { sum, item -> sum + item }",
        )
    }

    @Test
    fun oneIsLentInMemoryOfItsOwnType() {
        assertWritten(
            functions,
            "public fun detect(value: MutRef<CInt>): CInt {",
            ".alloc(PrimitiveLayouts.C_INT, 0.toCInt())",
            ".alloc(PrimitiveLayouts.USIZE, sizeOfVal(value, typeLayoutT = PrimitiveLayouts.C_INT))",
            "sizeOf<CChar>(typeLayoutT = PrimitiveLayouts.C_CHAR), alignOf<CLong>(typeLayoutT = PrimitiveLayouts.C_LONG)",
        )
    }

    @Test
    fun aFieldHasTheSizeThatCHasOnTheTarget() {
        val structs = demo("common/commonMain:DemoStructs.kt")
        assertWritten(
            structs,
            "FieldSpec(\"rounds\", 4L, 4L)",
            "FieldSpec(\"flags\", PrimitiveLayouts.C_LONG.sizeBytes, PrimitiveLayouts.C_LONG.alignBytes)",
            "(PrimitiveLayouts.C_UINT).writeNative(addr, value.rounds)",
        )
        assertFalse("12.toIndex()" in structs, structs)
        val bssl = demo("common/commonMain:bssl/Bssl.kt")
        assertWritten(bssl, "public typealias Underlying = CInt", "return raw == 1.toCInt()", "public fun from(ret: CInt): Status = Status(ret)")
    }

    @Test
    fun aModulesOwnAliasIsWhatTheModuleSays() {
        val own = demo("common/commonMain:own/Own.kt")
        assertWritten(
            own,
            "public typealias CInt = Int",
            "public fun add(a: CInt, b: Int): CInt = a + b",
            "import io.github.kotlinmania.rustlang.core.convert.num.tryFrom\n",
        )
        assertFalse("toCInt()" in own, own)
        assertFalse("ffi.primitives" in own, own)
    }

    private companion object {
        const val LIB = """
mod bssl;
mod own;

use core::ffi::{c_char, c_int, c_long, c_uint, c_ulong};

pub struct BitLength<T = usize>(T);

impl TryFrom<BitLength<usize>> for BitLength<c_int> {
    type Error = bssl::Unspecified;
    fn try_from(value: BitLength<usize>) -> Result<Self, Self::Error> {
        value.0.try_into().map(Self).map_err(|_| bssl::Unspecified)
    }
}

#[repr(C)]
pub struct Key {
    pub rounds: c_uint,
    pub flags: c_long,
}

const AT_HWCAP: c_ulong = 16;
const AES: c_ulong = 1 << 3;

extern "C" {
    fn set_key(bits: c_int, key: *mut u8) -> c_int;
    fn getauxval(type_: c_ulong) -> c_ulong;
    fn puts(text: *const c_char) -> c_int;
}

pub fn set(bits: c_int, key: &mut [u8; 4]) -> bool {
    unsafe { set_key(bits, key.as_mut_ptr()) == 0 }
}

pub fn has_aes() -> bool {
    unsafe { getauxval(AT_HWCAP) & AES == AES }
}

pub fn say(text: *const c_char) -> c_int {
    unsafe { puts(text) }
}

pub fn as_rust(n: c_int) -> i32 {
    n
}

pub fn as_c(n: i32) -> c_int {
    n + 1
}

pub fn chosen(n: c_int) -> i32 {
    if n > 3 { n } else { 1 }
}

pub fn flag(has_adx: bool) -> c_int {
    if has_adx { 1 } else { 0 }
}

pub fn ones(n: c_int) -> u32 {
    n.count_ones()
}

pub fn wide(n: c_int) -> i64 {
    i64::from(n)
}

pub fn made(n: u64) -> Option<c_int> {
    c_int::try_from(n).ok()
}

pub fn small(n: c_int) -> Option<u8> {
    u8::try_from(n).ok()
}

pub fn counted(n: c_int) -> c_int {
    let mut sum = 0;
    for i in 0..n {
        sum += i;
    }
    sum
}

pub fn total(list: &[c_int]) -> c_int {
    list.iter().sum()
}

pub fn detect(value: &mut c_int) -> c_int {
    *value += 1;
    0
}

pub fn detected() -> bool {
    let mut value: c_int = 0;
    let rc = detect(&mut value);
    assert_eq!(rc, 0);
    rc == 0 && value != 0
}

pub fn pair(n: c_int) -> bool {
    (n, 2) == (1, n)
}

pub fn sizes() -> (usize, usize) {
    (core::mem::size_of::<c_char>(), core::mem::align_of::<c_long>())
}

pub fn none() -> c_int {
    c_int::default()
}

pub fn last(n: c_int) -> c_int {
    let mut at: c_int = 0;
    for i in 0..n {
        at = as_rust(i) + i;
    }
    at
}

pub fn listed(n: c_int) -> Vec<c_int> {
    (0..n).map(|i| i * 2).collect()
}

pub fn same(pair: (c_int, i32)) -> bool {
    pair == (12, 12)
}
pub fn several(n: i32) -> Vec<c_int> {
    vec![1, n]
}
pub fn hex(n: c_int) -> String {
    format!("{:x}", n)
}
pub struct Schedule {
    pub words: [u32; 4 * 3],
    pub rounds: c_uint,
}
fn grow(len: &mut usize) {
    *len += 1;
}
pub fn lent(value: c_int) -> usize {
    let mut len = core::mem::size_of_val(&value);
    grow(&mut len);
    len
}
"""

        const val BSSL = """
use core::ffi::c_int;

#[derive(Debug)]
pub struct Unspecified;

type Underlying = c_int;

#[repr(transparent)]
pub struct Status(c_int);

impl Status {
    pub fn is_one(&self) -> bool {
        let raw: Underlying = self.0;
        raw == 1
    }
}

impl From<c_int> for Status {
    fn from(ret: c_int) -> Self {
        Self(ret)
    }
}
"""

        const val OWN = """
#[allow(non_camel_case_types)]
pub type c_int = i32;

pub fn add(a: c_int, b: i32) -> c_int {
    a + b
}
pub fn made(n: u64) -> Option<c_int> {
    c_int::try_from(n).ok()
}
"""
    }
}
