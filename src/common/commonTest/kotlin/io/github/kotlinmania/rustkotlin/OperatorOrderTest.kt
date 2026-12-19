package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains

/** Kotlin computes in the order that Rust does, where its own operators and a macro's text would give another. */
class OperatorOrderTest {
    private fun kotlinOf(source: String): String = renderSingleKotlinFile(source.trimIndent()).text

    @Test
    fun aBitOperatorThatRustComputesFirstIsInParentheses() {
        val kt =
            kotlinOf(
                """
                pub fn masked(a: u32, b: u32, c: u32) -> u32 { a | b & c }
                pub fn mixed(a: u32, b: u32, c: u32) -> u32 { a ^ b << c }
                pub fn indexed(a: &[u32]) -> u32 { a[0] | a[1] & 0xff }
                pub fn in_order(a: u32, b: u32, c: u32) -> u32 { a & b | c }
                """,
            )
        assertContains(kt, "fun masked(a: UInt, b: UInt, c: UInt): UInt {\n    return a or (b and c)\n")
        assertContains(kt, "fun mixed(a: UInt, b: UInt, c: UInt): UInt {\n    return a xor (b shl c.toInt())\n")
        assertContains(kt, "fun indexed(a: SliceRef<UInt>): UInt {\n    return a[0u.toUsize()] or (a[1u.toUsize()] and 0xffu)\n")
        assertContains(kt, "fun inOrder(a: UInt, b: UInt, c: UInt): UInt {\n    return a and b or c\n")
    }

    @Test
    fun anArgumentOfAMacroIsOneValue() {
        val kt =
            kotlinOf(
                """
                macro_rules! double { (DOLLARa:expr) => { DOLLARa * 2 }; }
                macro_rules! invert { (DOLLARa:expr) => { !DOLLARa }; }
                macro_rules! wide { (DOLLARa:expr) => { DOLLARa as u64 }; }
                macro_rules! sum { (DOLLAR(DOLLARa:expr),+) => { 0 DOLLAR(+ DOLLARa)+ }; }
                macro_rules! apply { (DOLLARa:expr, DOLLARop:tt, DOLLARb:expr) => { DOLLARa DOLLARop DOLLARb }; }
                pub fn m1(x: u32, y: u32) -> u32 { double!(x + y) }
                pub fn m2(x: u32, y: u32) -> u32 { invert!(x | y) }
                pub fn m3(x: u32, y: u32) -> u64 { wide!(x + y) }
                pub fn m4(x: u32, y: u32) -> u32 { sum!(x * y, x & y) }
                pub fn m5(x: u32, y: u32) -> u32 { apply!(x + y, *, y | x) }
                pub fn m6(x: u32, y: u32) -> bool { apply!(x + 1, ==, y * 2) }
                """.replace("DOLLAR", "$"),
            )
        assertContains(kt, "fun m1(x: UInt, y: UInt): UInt {\n    return (x + y) * 2u\n")
        assertContains(kt, "fun m2(x: UInt, y: UInt): UInt {\n    return (x or y).inv()\n")
        assertContains(kt, "fun m3(x: UInt, y: UInt): ULong {\n    return (x + y).toULong()\n")
        assertContains(kt, "fun m4(x: UInt, y: UInt): UInt {\n    return 0u + x * y + (x and y)\n")
        assertContains(kt, "fun m5(x: UInt, y: UInt): UInt {\n    return (x + y) * (y or x)\n")
        assertContains(kt, "fun m6(x: UInt, y: UInt): Boolean {\n    return x + 1u == y * 2u\n")
    }
}
