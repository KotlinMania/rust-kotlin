package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

/** What a file can only translate by knowing what the other modules of its crate declare. */
class CrateWideNamesTest {
    private fun translate(vararg modules: Pair<String, String>): Map<String, String> {
        val sourceRoot = "/crate/src"
        return runSplitCrateCommand(
            args = arrayOf("-r", "--force", "-p", NAMESPACE, "-o", "/crate/out", sourceRoot),
            sources = modules.associate { (name, source) -> "$sourceRoot/$name" to source.trimIndent() },
            dirRoot = sourceRoot,
            metadataStripPrefix = "$sourceRoot/",
        )
    }

    private fun Map<String, String>.inPackage(name: String): String =
        values.filter { "package $NAMESPACE$name\n" in it }.joinToString("\n")

    @Test
    fun aTypeInCapitalsIsATypeArgument() {
        val kt =
            translate(
                "lib.rs" to
                    """
                    pub mod encodings;
                    use encodings::*;
                    pub struct Elem<E> { e: E }
                    type Public<E> = Elem<E>;
                    pub struct Modulus { rr: Public<RR> }
                    """,
                "encodings.rs" to "pub enum RR {}",
            ).inPackage("")
        assertContains(kt, "rr: Public<RR>")
    }

    @Test
    fun aConstantIsNotTakenForTheTypeOfTheSameKotlinName() {
        val kt =
            translate(
                "lib.rs" to
                    """
                    pub enum BlockLen { A }
                    pub const BLOCK_LEN: usize = 16;
                    pub struct Chunks<T, const N: usize> { t: T }
                    pub fn update(input: Chunks<u8, BLOCK_LEN>) {}
                    """,
            ).inPackage("")
        assertFalse("Chunks<UByte, BlockLen>" in kt, kt)
    }

    @Test
    fun aGlobImportBringsInTheModulesToo() {
        val files =
            translate(
                "lib.rs" to "pub mod ops; pub mod curve;",
                "ops.rs" to
                    """
                    pub mod elem;
                    pub mod p256;
                    pub type Elem<E> = elem::Elem<E>;
                    pub struct CommonOps { pub num_limbs: elem::NumLimbs }
                    """,
                "ops/elem.rs" to
                    """
                    pub enum NumLimbs { P256, P384 }
                    pub struct Elem<E> { pub limbs: [u64; 6], pub e: E }
                    """,
                "ops/p256.rs" to
                    """
                    use super::*;
                    pub static COMMON_OPS: CommonOps = CommonOps { num_limbs: elem::NumLimbs::P256 };
                    """,
                "curve.rs" to
                    """
                    use crate::ops::*;
                    pub struct Curve { pub ops: &'static CommonOps }
                    pub static P256: Curve = Curve { ops: &p256::COMMON_OPS };
                    """,
            )
        assertContains(files.inPackage(".ops.p256"), "CommonOps(numLimbs = NumLimbs.P256)")
        val curve = files.inPackage(".curve")
        assertContains(curve, "import $NAMESPACE.ops.p256.COMMON_OPS")
        assertContains(curve, "Curve(ops = COMMON_OPS)")
    }

    @Test
    fun anAliasOfAnotherModuleIsKnownToHoldAnArray() {
        val kt =
            translate(
                "lib.rs" to "pub mod ops;",
                "ops.rs" to
                    """
                    pub mod elem;
                    pub mod p256;
                    pub type Scalar<E> = elem::Elem<E>;
                    """,
                "ops/elem.rs" to
                    """
                    pub struct Elem<E> { pub limbs: [u64; 6], pub e: E }
                    """,
                "ops/p256.rs" to
                    """
                    use super::*;
                    extern "C" { fn p256_sqr(r: *mut u64, a: *const u64); }
                    pub fn square<E>(r: &mut Scalar<E>, a: &Scalar<E>) {
                        unsafe { p256_sqr(r.limbs.as_mut_ptr(), a.limbs.as_ptr()) }
                    }
                    """,
            ).values.joinToString("\n")
        assertContains(kt, "for (subIdx0 in r.limbs.indices) r.limbs[subIdx0] = PrimitiveLayouts.U64.readNative(")
    }

    private companion object {
        const val NAMESPACE = "io.github.kotlinmania.names"
    }
}
