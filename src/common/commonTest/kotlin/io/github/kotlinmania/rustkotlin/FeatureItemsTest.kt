package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import io.github.kotlinmania.io.files.Path as KmPath

/**
 * An item behind a Cargo feature in a file that is common code. It is compiled with the feature only, so it goes to the
 * feature's source set, in a file of its own beside the one of the common code.
 */
class FeatureItemsTest {
    private val root = KmPath("build/test-scratch/feature-items-test")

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
            "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=io.github.kotlinmania.demo\nproject.features=alloc\nproject.feature.alloc.targets=jvm,android,native,js,wasmJs,wasmWasi\n",
        )
        for ((path, text) in sources) writeFile(KmPath(repo, "tmp/demo/src/$path"), text + "\n")
        runSingleFileCommand(args = arrayOf("-r", "--force", KmPath(repo, "tmp/demo/src").toString(), "-o", repo.toString()), report = {})
        return { path -> readKmFileText(KmPath(repo, "src/${path.substringBefore(':')}/kotlin/io/github/kotlinmania/demo/${path.substringAfter(':')}")) }
    }

    private val file by lazy {
        translate(
            "case",
            "lib.rs" to LIB,
            "bits.rs" to BITS,
            "n0.rs" to N0,
            "big.rs" to BIG,
            "limb.rs" to LIMB,
            "error/mod.rs" to ERROR,
        )
    }

    @Test
    fun aMemberBehindAFeatureIsAnExtensionInTheFeature() {
        val bits = file("features/alloc/allocMain:bits/BitsAlloc.kt")
        assertContains(bits, "public fun BitLength<Usize>.halfRoundedUp(): BitLength<Usize> =")
        assertContains(bits, "public fun BitLength<Usize>.trySub1(): Result<BitLength<Usize>, Unit> {")
        assertFalse("halfRoundedUp" in file("common/commonMain:bits/Bits.kt"))
        assertContains(file("features/alloc/allocMain:error/ErrorStructsAlloc.kt"), "public fun KeyRejected.Companion.tooSmall(): KeyRejected =")
        assertContains(file("features/alloc/allocMain:n0/N0Alloc.kt"), "public val N0.Companion.LIMBS_USED: Usize get() = 64u.toUsize() / LIMB_BITS")
    }

    @Test
    fun aFunctionBehindAFeatureIsInTheFeature() {
        assertContains(file("features/alloc/allocMain:limb/LimbAlloc.kt"), "public fun <R> fold(limbs: SliceRef<Limb>, init: (Window) -> R, fold: (R, Window) -> R): R {")
        assertContains(file("features/alloc/allocMain:error/ErrorFunctionsAlloc.kt"), "public fun <T> erased(arg0: T): KeyRejected = KeyRejected.tooSmall()")
        assertFalse("fun <R> fold(" in file("common/commonMain:limb/Limb.kt"))
    }

    @Test
    fun whatIsAlsoCompiledWithoutTheFeatureStaysInCommonCode() {
        val limb = file("common/commonMain:limb/Limb.kt")
        assertContains(limb, "public fun rejectEven(a: SliceRef<Limb>): Result<Unit, Unit> =")
        assertContains(limb, "public fun reduce(a: SliceMut<Limb>) {")
    }

    @Test
    fun codeOfTheFeatureImportsWhatTheFeatureAdds() {
        val big = file("features/alloc/allocMain:big/Big.kt")
        for (name in listOf("bits.halfRoundedUp", "bits.trySub1", "error.tooSmall", "error.erased", "limb.fold", "limb.rejectEven", "n0.LIMBS_USED")) {
            assertContains(big, "import io.github.kotlinmania.demo.$name\n")
        }
        assertContains(big, "public fun boxed(limbs: SliceRef<Limb>): SliceRef<Limb> = limbs.into()")
    }

    private companion object {
        const val LIB = """
#[cfg(feature = "alloc")]
extern crate alloc;
pub mod bits;
mod error;
mod limb;
mod n0;
#[cfg(feature = "alloc")]
pub mod big;
"""

        const val BITS = """
#[derive(Clone, Copy, PartialEq)]
pub struct BitLength<T = usize>(T);
impl BitLength<usize> {
    #[cfg(feature = "alloc")]
    pub(crate) fn half_rounded_up(&self) -> Self { Self((self.0 / 2) + (self.0 & 1)) }
    pub const fn bytes(&self) -> usize { self.0 / 8 }
    #[cfg(feature = "alloc")]
    pub(crate) fn try_sub_1(self) -> Result<Self, ()> { let sum = self.0.checked_sub(1).ok_or(())?; Ok(Self(sum)) }
}
"""

        const val N0 = """
use crate::limb::Limb;
#[derive(Clone, Copy)]
pub struct N0([Limb; 2]);
impl N0 {
    #[cfg(feature = "alloc")]
    pub(super) const LIMBS_USED: usize = 64 / crate::limb::LIMB_BITS;
    pub const fn new(n0: u64) -> Self { Self([n0, 0]) }
}
"""

        const val BIG = """
use crate::{bits::BitLength, error::{self, KeyRejected}, limb::{self, Limb, Window}, n0::N0};
use alloc::boxed::Box;
pub fn check(bits: BitLength, limbs: &[Limb]) -> Result<u64, KeyRejected> {
    let half = bits.half_rounded_up();
    if half.bytes() < 2 { return Err(error::KeyRejected::too_small()); }
    limb::reject_even(limbs).map_err(error::erased)?;
    let less = half.try_sub_1().map_err(|_| KeyRejected::too_small())?;
    if N0::LIMBS_USED == 2 { return Err(KeyRejected::wrong()); }
    let total = limb::fold(limbs, |w: Window| w.0, |acc, w| acc + w.0);
    Ok(total + less.bytes() as u64)
}
pub fn boxed(limbs: &[Limb]) -> Box<[Limb]> { limbs.into() }
"""

        const val LIMB = """
#[cfg(feature = "alloc")]
use core::num::Wrapping;
#[cfg(any(test, feature = "alloc"))]
use crate::bits;
pub type Limb = u64;
pub const LIMB_BITS: usize = 64;
pub struct Window(pub u64);
#[cfg(any(test, feature = "alloc"))]
pub fn reject_even(a: &[Limb]) -> Result<(), ()> { if a[0] & 1 == 0 { Err(()) } else { Ok(()) } }
#[cfg(any(feature = "alloc", not(target_arch = "aarch64")))]
pub fn reduce(a: &mut [Limb]) { a[0] = 0; }
#[cfg(not(target_arch = "aarch64"))]
pub fn mul(a: &mut [Limb]) { reduce(a) }
#[cfg(target_arch = "aarch64")]
pub fn mul(a: &mut [Limb]) { a[0] *= 2; }
#[cfg(feature = "alloc")]
pub fn fold<R, I: FnOnce(Window) -> R, F: Fn(R, Window) -> R>(limbs: &[Limb], init: I, fold: F) -> R {
    const WINDOW_BITS: Wrapping<usize> = Wrapping(5);
    let first = init(Window(limbs[0] >> WINDOW_BITS.0));
    limbs.iter().fold(first, |acc, limb| fold(acc, Window(*limb)))
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects() { assert!(reject_even(&[2]).is_err()); }
}
"""

        const val ERROR = """
pub struct KeyRejected(&'static str);
impl KeyRejected {
    pub(crate) fn wrong() -> Self { Self("Wrong") }
    #[cfg(feature = "alloc")]
    pub(crate) fn too_small() -> Self { Self("TooSmall") }
}
#[cfg(feature = "alloc")]
pub(crate) fn erased<T>(_: T) -> KeyRejected { KeyRejected::too_small() }
"""
    }
}
