package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

/**
 * A trait of the crate implemented for `Wrapping<u32>` and `Wrapping<u64>`, as SHA-2 is written. Kotlin cannot add an
 * interface to a type of another library, so each implementation's items and the functions over them are written once
 * for each of the two types.
 */
class TraitOnForeignIntegersTest {
    private val files: Map<String, String> =
        "/crate/src".let { root ->
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", NAMESPACE, "-o", "/crate/out", root),
                sources = mapOf("$root/lib.rs" to "pub mod sha;\npub mod rounds;\npub mod chosen;\n", "$root/sha.rs" to SHA, "$root/rounds.rs" to ROUNDS, "$root/chosen.rs" to CHOSEN),
                dirRoot = root,
                metadataStripPrefix = "$root/",
            )
        }

    private fun inPackage(name: String): String = files.values.single { "package $NAMESPACE.$name\n" in it }

    @Test
    fun eachFunctionIsWrittenForEachOfTheTypes() {
        val kt = inPackage("sha")
        assertContains(kt, "fun blockWrappingU32(upperH: RustArray<Wrapping<UInt>>, m: SliceRef<Wrapping<UInt>>): RustArray<Wrapping<UInt>>")
        assertContains(kt, "fun blockWrappingU64(upperH: RustArray<Wrapping<ULong>>, m: SliceRef<Wrapping<ULong>>): RustArray<Wrapping<ULong>>")
        assertContains(kt, "val SHA2_BIG_SIGMA_0_WRAPPING_U32: UInt = 2u")
        assertContains(kt, "RustArray.of(TransparentTypeLayout(PrimitiveLayouts.U64, { Wrapping(it) }, { it.value }), Wrapping(0x428a2f98d728ae22uL), Wrapping(0x7137449123ef65cduL))")
        assertContains(kt, "fun sha2RotrWrappingU32(value: Wrapping<UInt>, count: UInt): Wrapping<UInt> = Wrapping(value.value.rotateRight(count))")
        assertFalse("interface Sha2" in kt, kt)
    }

    @Test
    fun namesThatDifferByCaseAloneStayTwoNames() {
        val kt = inPackage("sha")
        assertContains(kt, "fun upperSigma0WrappingU32(x: Wrapping<UInt>): Wrapping<UInt> = sha2RotrWrappingU32(x, SHA2_BIG_SIGMA_0_WRAPPING_U32)")
        assertContains(kt, "fun sigma0WrappingU32(x: Wrapping<UInt>): Wrapping<UInt> = sha2RotrWrappingU32(x, SHA2_SMALL_SIGMA_0_WRAPPING_U32)")
        assertContains(kt, "w1[i] = upperSigma0WrappingU32(mt)")
        assertContains(kt, "val t1 = Wrapping((h.value + sigma0WrappingU32(wt).value) + kt.value)")
        assertContains(kt, "upperH1[1u.toUsize()] = Wrapping(upperH1[1u.toUsize()].value + h.value)")
    }

    @Test
    fun anotherFileCallsTheCopyOfItsOwnType() {
        val kt = inPackage("rounds")
        assertContains(kt, "import $NAMESPACE.sha.blockWrappingU32")
        assertContains(kt, "state1.cloneFromSlice(blockWrappingU32(state1, m))")
        assertFalse("for (i in newValue.indices)" in kt, kt)
    }

    @Test
    fun aWrappingIntegerBehindAnAliasIsComputedOnTheIntegerItHolds() {
        val kt = inPackage("rounds")
        assertContains(kt, "val tupleVal = step(a, Wrapping(0x5a827999u), ::parity)")
        assertContains(kt, "rotl(Wrapping(a1.value + a1.value), 5u)")
        assertContains(kt, "fun rotl(x: W32, n: UInt): W32 = Wrapping(x.value.rotateLeft(n))")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.num.rotateLeft")
    }

    /** The call is seen only when the macro around it is expanded. */
    @Test
    fun aCallThatAMacroWroteCallsTheCopyOfItsOwnTypeToo() {
        val kt = inPackage("chosen")
        assertContains(kt, "import $NAMESPACE.sha.blockWrappingU32")
        assertContains(kt, "state1.cloneFromSlice(blockWrappingU32(state1, m))")
    }

    private companion object {
        const val NAMESPACE = "io.github.kotlinmania.rounds"

        val SHA =
            """
            use core::num::Wrapping;
            use core::ops::Add;
            pub(super) const CHAINING_WORDS: usize = 2;
            #[inline]
            pub(super) fn block<S: Sha2>(mut H: [S; CHAINING_WORDS], M: &[S]) -> [S; CHAINING_WORDS] {
                let mut W = S::zero_w();
                let W: &mut [S] = W.as_mut();
                for (Wt, Mt) in W.iter_mut().zip(M) {
                    *Wt = SIGMA_0(*Mt);
                }
                let mut h = H[1];
                for (Kt, Wt) in S::K.as_ref().iter().zip(W.iter()) {
                    let T1 = h + sigma_0(*Wt) + *Kt;
                    h = T1;
                }
                H[1] += h;
                H
            }
            #[inline(always)]
            fn SIGMA_0<S: Sha2>(x: S) -> S { x.rotr(S::BIG_SIGMA_0) }
            #[inline(always)]
            fn sigma_0<S: Sha2>(x: S) -> S { x.rotr(S::SMALL_SIGMA_0) }
            pub(super) trait Sha2: Copy + Add<Output = Self> {
                const BIG_SIGMA_0: u32;
                const SMALL_SIGMA_0: u32;
                const ROUNDS: usize;
                type W: AsMut<[Self]>;
                fn zero_w() -> Self::W;
                const K: &'static Self::W;
                fn rotr(self, count: u32) -> Self;
            }
            impl Sha2 for Wrapping<u32> {
                const BIG_SIGMA_0: u32 = 2;
                const SMALL_SIGMA_0: u32 = 7;
                const ROUNDS: usize = 2;
                type W = [Self; Self::ROUNDS];
                fn zero_w() -> Self::W { [Self(0); Self::ROUNDS] }
                const K: &'static Self::W = &[Self(0x428a2f98), Self(0x71374491)];
                fn rotr(self, count: u32) -> Self { Self(self.0.rotate_right(count)) }
            }
            impl Sha2 for Wrapping<u64> {
                const BIG_SIGMA_0: u32 = 28;
                const SMALL_SIGMA_0: u32 = 1;
                const ROUNDS: usize = 2;
                type W = [Self; Self::ROUNDS];
                fn zero_w() -> Self::W { [Self(0); Self::ROUNDS] }
                const K: &'static Self::W = &[Self(0x428a2f98d728ae22), Self(0x7137449123ef65cd)];
                fn rotr(self, count: u32) -> Self { Self(self.0.rotate_right(count)) }
            }
            """.trimIndent()

        val CHOSEN =
            """
            use super::sha::CHAINING_WORDS;
            use core::num::Wrapping;
            pub type State = [Wrapping<u32>; CHAINING_WORDS];
            pub fn update(state: &mut State, m: &[Wrapping<u32>]) {
                cfg_if::cfg_if! {
                    if #[cfg(target_arch = "riscv64")] { state[0] = m[0]; } else { *state = super::sha::block(*state, m); }
                }
            }
            """.trimIndent()

        val ROUNDS =
            """
            use super::sha::{block, CHAINING_WORDS};
            use core::num::Wrapping;
            pub type State = [Wrapping<u32>; CHAINING_WORDS];
            pub type W32 = Wrapping<u32>;
            pub fn update(state: &mut State, m: &[Wrapping<u32>]) { *state = block(*state, m); }
            fn parity(x: W32, y: W32, z: W32) -> W32 { x ^ y ^ z }
            pub fn steps(a: W32) -> W32 {
                let (a, _b, _c, _d) = step(a, Wrapping(0x5a827999), parity);
                rotl(a + a, 5)
            }
            fn step(a: W32, k: W32, f: impl Fn(W32, W32, W32) -> W32) -> (W32, W32, W32, W32) { (f(a, k, a), a, a, k) }
            fn rotl(x: W32, n: u32) -> W32 { Wrapping(x.0.rotate_left(n)) }
            """.trimIndent()
    }
}
