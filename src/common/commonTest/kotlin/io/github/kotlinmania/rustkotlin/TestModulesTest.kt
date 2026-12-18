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
 * The test modules of a crate: what they declare, what they import, and what they give to the functions of the crate that
 * take it as a slice, a buffer or a key.
 */
class TestModulesTest {
    private val root = KmPath("build/test-scratch/test-modules-test")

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

    private val members by lazy {
        translate(
            "members",
            "lib.rs" to MEMBERS_LIB,
            "bb/boolmask.rs" to MEMBERS_BB_BOOLMASK,
            "bb/mod.rs" to MEMBERS_BB_MOD,
            "key.rs" to MEMBERS_KEY,
        )
    }

    private val keys by lazy {
        translate(
            "keys",
            "lib.rs" to KEYS_LIB,
            "constant_time.rs" to KEYS_CONSTANT_TIME,
            "error.rs" to KEYS_ERROR,
            "keys.rs" to KEYS_KEYS,
            "kinds.rs" to KEYS_KINDS,
        )
    }

    private val random by lazy {
        translate(
            "random",
            "lib.rs" to RANDOM_LIB,
            "agreement.rs" to RANDOM_AGREEMENT,
            "bits.rs" to RANDOM_BITS,
            "deprecated_test.rs" to RANDOM_DEPRECATED_TEST,
            "digest.rs" to RANDOM_DIGEST,
            "error.rs" to RANDOM_ERROR,
            "rand.rs" to RANDOM_RAND,
            "signature.rs" to RANDOM_SIGNATURE,
            "tests/bits_tests.rs" to RANDOM_TESTS_BITS_TESTS,
            "tests/mod.rs" to RANDOM_TESTS_MOD,
            "testutil.rs" to RANDOM_TESTUTIL,
        )
    }

    private val copies by lazy {
        translate(
            "copies",
            "lib.rs" to COPIES_LIB,
            "bb/mod.rs" to COPIES_BB_MOD,
            "error.rs" to COPIES_ERROR,
            "rand.rs" to COPIES_RAND,
        )
    }

    @Test
    fun aMemberThatOnlyTestsCompileIsAnExtensionInTheTests() {
        val key = members("common/commonTest:key/KeyInlineTests.kt")
        assertContains(key, "public fun Key.bytesForTest(): List<UByte> = this.bytes.asList()")
        assertContains(key, "public fun Key.signDuringTest(n: UInt): UInt = this.sign(n)")
        assertContains(members("common/commonTest:bb/boolmask/BoolmaskInlineTests.kt"), "public val BoolMask.Companion.TRUE: BoolMask get() = BoolMask(ULong.MAX_VALUE)")
        assertFalse("bytesForTest" in members("common/commonMain:key/Key.kt"))
        val users = members("common/commonTest:bb/BbInlineTests.kt")
        for (name in listOf("bb.boolmask.TRUE", "bb.boolmask.FALSE", "key.bytesForTest")) {
            assertContains(users, "import io.github.kotlinmania.demo.$name\n")
        }
    }

    @Test
    fun aNameImportedThroughAnotherImportIsFound() {
        val kinds = keys("common/commonTest:kinds/KindsInlineTests.kt")
        assertContains(kinds, "import io.github.kotlinmania.demo.constanttime.verifySlicesAreEqual\n")
        assertContains(kinds, "val algorithm = if (digestAlg == A) {")
    }

    @Test
    fun twoFunctionsThatAnUnderscoreTellsApartKeepTwoNames() {
        val kinds = keys("common/commonTest:kinds/KindsInlineTests.kt")
        assertContains(kinds, "internal fun x25519(privateKey: List<UByte>, publicKey: List<UByte>): Vec<UByte, Global> = x25519Inner(privateKey, publicKey).unwrap()")
        assertContains(kinds, "internal fun x25519Inner(privateKey: List<UByte>, publicKey: List<UByte>): Result<Vec<UByte, Global>, Unspecified> {")
    }

    @Test
    fun aTypeArgumentThatIsOnlyConvertedIsTheSlice() {
        val sources = keys("common/commonMain:keys/Keys.kt")
        assertContains(sources, "public fun UnparsedPublicKey<List<UByte>>.verify(message: List<UByte>, signature: List<UByte>): Result<Unit, Unspecified> =")
        assertContains(sources, "public fun from(aad: List<UByte>): Aad<List<UByte>> = Aad(aad)")
        val tests = keys("common/commonTest:keys/KeysInlineTests.kt")
        assertContains(tests, "UnparsedPublicKey.new(A, publicKey.asSlice()).verify(msg.asSlice(), msg.asSlice())")
        assertContains(tests, "val key = UnparsedPublicKey.new(A, ubyteArrayOf(0x01u.toUByte(), 0x02u.toUByte(), 0x03u.toUByte()).asList())")
        assertContains(random("common/commonTest:signature/SignatureInlineTests.kt"), "UnparsedPublicKey.new(1u.toUByte(), publicKey.asSlice()).verify(msg.asSlice(), sig.asSlice())")
    }

    @Test
    fun aVectorThatGrowsIsLentAsWhatTheFunctionAsks() {
        val tests = keys("common/commonTest:keys/KeysInlineTests.kt")
        assertContains(tests, "key.sealInPlaceAppendTag(Aad.from(aad.asSlice()), run { val grownVec = inOut; object : AsMut<MutableList<UByte>>, Extend<UByte> {")
        assertContains(tests, "openWithin({ inOut: MutableList<UByte>, from: RangeFrom<Usize> -> key.openWithin(inOut, from) }).unwrap()")
    }

    @Test
    fun partsOfALargeTupleHaveTheirTypes() {
        val agreement = random("common/commonTest:agreement/AgreementInlineTests.kt")
        assertContains(agreement, "val alg = part0[1] as Algorithm")
        assertContains(agreement, "val n = part0[3] as Usize")
    }

    @Test
    fun aMethodThatEveryTypeOfATraitHasIsFound() {
        assertContains(random("common/commonMain:rand/Rand.kt"), "public fun fill(dest: MutableList<UByte>): Result<Unit, Unspecified> = this.fillImpl(dest)")
        assertContains(random("common/commonTest:agreement/AgreementInlineTests.kt"), "check(rng.fill(run { val lentVec = buf; object : AbstractMutableList<UByte>() {")
    }

    @Test
    fun aCellOfAStructOfAnotherFileGivesItsAddress() {
        assertContains(
            random("common/commonTest:agreement/AgreementInlineTests.kt"),
            "current = AddressableLocal<Usize>(0u.toUsize(), PrimitiveLayouts.USIZE)",
        )
    }

    @Test
    fun anOwnedTextIsMatchedAsText() {
        assertContains(random("common/commonTest:agreement/AgreementInlineTests.kt"), "error != null && error.asStr() == \"WRONG_NONCE_LENGTH\" ->")
    }

    @Test
    fun anArrayKeepsItsValueWhenTheNameItCameFromIsWritten() {
        val functions = copies("common/commonMain:bb/BbFunctions.kt")
        assertContains(functions, "    val before = block.copyOf()\n")
        assertContains(functions, Regex("""val chosen =\s+\(if \(pick\) \{\s+block\s+\} else \{\s+seed\s+\}\)\.copyOf\(\)"""))
        assertContains(functions, "    val last = block\n")
        val tests = copies("common/commonTest:bb/BbInlineTests.kt")
        assertContains(tests, Regex("""\} else \{\s+out\s+\}\)\.copyOf\(\)"""))
        assertContains(tests, "check((refOut).contentEquals(out))")
        assertContains(tests, ".expose()[0] and 0x0fu.toUByte()) == 0u.toUByte()")
    }

    private companion object {
        const val MEMBERS_LIB = """
pub mod bb;
pub mod key;
"""

        const val MEMBERS_BB_BOOLMASK = """
#[repr(transparent)]
pub struct BoolMask(u64);

impl BoolMask {
    #[cfg(test)]
    pub(super) const TRUE: Self = Self(u64::MAX);
    #[cfg(test)]
    pub(super) const FALSE: Self = Self(0);

    pub(crate) fn leak(self) -> bool {
        self.0 != 0
    }
}

impl core::ops::BitAnd for BoolMask {
    type Output = BoolMask;
    fn bitand(self, rhs: Self) -> Self {
        BoolMask(self.0 & rhs.0)
    }
}
"""

        const val MEMBERS_BB_MOD = """
mod boolmask;
pub use boolmask::BoolMask;

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn t() {
        assert!((BoolMask::TRUE & BoolMask::TRUE).leak());
        for m in [BoolMask::TRUE, BoolMask::FALSE] {
            let _ = m.leak();
        }
        assert_eq!(crate::key::Key::new([1, 2, 3, 4]).bytes_for_test(), &[1, 2, 3, 4]);
    }
}
"""

        const val MEMBERS_KEY = """
pub struct Key {
    bytes: [u8; 4],
}
impl Key {
    pub fn new(bytes: [u8; 4]) -> Self {
        Self { bytes }
    }
    #[cfg(test)]
    pub(super) fn bytes_for_test(&self) -> &[u8] {
        &self.bytes
    }
    fn sign(&self, n: u32) -> u32 {
        n + u32::from(self.bytes[0])
    }
    #[cfg(test)]
    fn sign_during_test(&self, n: u32) -> u32 {
        self.sign(n)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn t() {
        assert_eq!(Key::new([1, 0, 0, 0]).sign_during_test(3), 4);
    }
}
"""

        const val KEYS_LIB = """
#![no_std]
extern crate alloc;
pub mod error;
pub mod constant_time;
pub mod kinds;
pub mod keys;
"""

        const val KEYS_CONSTANT_TIME = """
use crate::error;

pub fn verify_slices_are_equal(a: &[u8], b: &[u8]) -> Result<(), error::Unspecified> {
    if a == b { Ok(()) } else { Err(error::Unspecified) }
}
"""

        const val KEYS_ERROR = """
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Unspecified;
"""

        const val KEYS_KEYS = """
use crate::error;
use crate::kinds::Algorithm;

#[derive(Clone, Copy)]
pub struct UnparsedPublicKey<B> {
    algorithm: &'static Algorithm,
    bytes: B,
}

impl<B> AsRef<[u8]> for UnparsedPublicKey<B>
where
    B: AsRef<[u8]>,
{
    fn as_ref(&self) -> &[u8] {
        self.bytes.as_ref()
    }
}

impl<B: core::fmt::Debug> core::fmt::Debug for UnparsedPublicKey<B>
where
    B: AsRef<[u8]>,
{
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        f.debug_struct("UnparsedPublicKey")
            .field("bytes", &self.bytes.as_ref().len())
            .finish()
    }
}

impl<B> UnparsedPublicKey<B> {
    /// Makes one.
    #[inline]
    pub fn new(algorithm: &'static Algorithm, bytes: B) -> Self {
        Self { algorithm, bytes }
    }

    /// Verifies it.
    #[inline]
    pub fn verify(&self, message: &[u8], signature: &[u8]) -> Result<(), error::Unspecified>
    where
        B: AsRef<[u8]>,
    {
        if self.bytes.as_ref() == message && signature.len() > 0 { Ok(()) } else { Err(error::Unspecified) }
    }
}

pub fn agree<B: AsRef<[u8]>, R>(
    peer: &UnparsedPublicKey<B>,
    kdf: impl FnOnce(&[u8]) -> R,
) -> Result<R, error::Unspecified> {
    if peer.bytes.as_ref().is_empty() { Err(error::Unspecified) } else { Ok(kdf(peer.bytes.as_ref())) }
}

#[derive(Clone, Copy)]
pub struct Aad<A>(A);

impl<A: AsRef<[u8]>> Aad<A> {
    #[inline]
    pub fn from(aad: A) -> Self {
        Aad(aad)
    }
}

impl<A> AsRef<[u8]> for Aad<A>
where
    A: AsRef<[u8]>,
{
    fn as_ref(&self) -> &[u8] {
        self.0.as_ref()
    }
}

pub struct Key(u8);

impl Key {
    pub fn seal_in_place_append_tag<A, InOut>(&self, aad: Aad<A>, in_out: &mut InOut) -> Result<(), error::Unspecified>
    where
        A: AsRef<[u8]>,
        InOut: AsMut<[u8]> + for<'in_out> Extend<&'in_out u8>,
    {
        self.seal_in_place_separate_tag(aad, in_out.as_mut())
            .map(|tag| in_out.extend(tag.as_ref()))
    }

    pub fn seal_in_place_separate_tag<A>(&self, aad: Aad<A>, in_out: &mut [u8]) -> Result<[u8; 2], error::Unspecified>
    where
        A: AsRef<[u8]>,
    {
        for b in in_out.iter_mut() {
            *b ^= self.0;
        }
        Ok([aad.as_ref().len() as u8, self.0])
    }

    pub fn open_within<'a>(&self, in_out: &'a mut [u8], from: core::ops::RangeFrom<usize>) -> Result<&'a mut [u8], error::Unspecified> {
        in_out.get_mut(from).ok_or(error::Unspecified)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::kinds::A;
    use alloc::vec;
    use alloc::vec::Vec;

    fn open_within<OpenWithin>(open_within: OpenWithin) -> Result<(), error::Unspecified>
    where
        OpenWithin: for<'a> Fn(&'a mut [u8], core::ops::RangeFrom<usize>) -> Result<&'a mut [u8], error::Unspecified>,
    {
        for in_prefix_len in 0..3 {
            let mut in_out = vec![123u8; in_prefix_len + 4];
            let output = open_within(&mut in_out, in_prefix_len..)?;
            assert_eq!(output.len(), 4);
        }
        Ok(())
    }

    #[test]
    fn opens() {
        let key = Key(3);
        open_within(|in_out, from| key.open_within(in_out, from)).unwrap();
    }

    #[test]
    fn seals() {
        let key = Key(3);
        let mut in_out = Vec::from(&[1u8, 2, 3][..]);
        let aad = vec![1u8, 2];
        key.seal_in_place_append_tag(Aad::from(&aad), &mut in_out).unwrap();
        key.seal_in_place_append_tag(Aad::from(vec![1u8, 2, 3]), &mut in_out).unwrap();
        key.seal_in_place_append_tag(Aad::from([1u8, 2, 3]), &mut in_out).unwrap();
        assert_eq!(in_out.len(), 9);
    }

    #[test]
    fn verifies() {
        let public_key = vec![1u8, 2, 3];
        let msg = vec![1u8, 2, 3];
        assert_eq!(UnparsedPublicKey::new(&A, &public_key).verify(&msg, &msg), Ok(()));
        let key = UnparsedPublicKey::new(&A, &[0x01, 0x02, 0x03]);
        assert_eq!(key.as_ref(), &[0x01, 0x02, 0x03]);
        assert!(key.verify(&msg, &[1]).is_ok());
        let peer = UnparsedPublicKey::new(&A, &public_key);
        let result = agree(&peer, |key_material| {
            assert_eq!(key_material, &[1, 2, 3]);
        });
        assert_eq!(result, Ok(()));
    }
}
"""

        const val KEYS_KINDS = """
#[derive(Clone, Copy, PartialEq, Eq)]
pub struct Algorithm { id: u8 }
pub static A: Algorithm = Algorithm { id: 1 };
pub static B: Algorithm = Algorithm { id: 2 };
pub static C: Algorithm = Algorithm { id: 3 };
pub static D: Algorithm = Algorithm { id: 4 };
pub static HA: Algorithm = Algorithm { id: 11 };
pub static HB: Algorithm = Algorithm { id: 12 };
pub static HC: Algorithm = Algorithm { id: 13 };
pub static HD: Algorithm = Algorithm { id: 14 };

#[derive(Clone, Copy)]
pub struct Sha512 { _private: () }
pub struct Features(u32);
impl Features {
    pub fn get(&self) -> Option<Sha512> { if self.0 & 1 == 1 { Some(Sha512 { _private: () }) } else { None } }
}

pub struct Random<T>(T);
impl<T> Random<T> {
    pub fn expose(self) -> T { self.0 }
}
pub fn generate<T: Default>(n: u8) -> Result<Random<T>, crate::error::Unspecified> {
    if n == 0 { Err(crate::error::Unspecified) } else { Ok(Random(T::default())) }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::constant_time;
    use constant_time::verify_slices_are_equal;
    use crate::error;

    fn x25519(private_key: &[u8], public_key: &[u8]) -> alloc::vec::Vec<u8> {
        x25519_(private_key, public_key).unwrap()
    }

    fn x25519_(private_key: &[u8], public_key: &[u8]) -> Result<alloc::vec::Vec<u8>, error::Unspecified> {
        verify_slices_are_equal(private_key, public_key)?;
        Ok(alloc::vec::Vec::from(public_key))
    }

    fn with<F>(f: F) -> Result<(), error::Unspecified> where F: FnOnce(&Algorithm) -> Result<(), error::Unspecified> { f(&A) }

    #[test]
    fn four_arms() {
        with(|digest_alg| {
            let algorithm = {
                if digest_alg == &A {
                    HA
                } else if digest_alg == &B {
                    HB
                } else if digest_alg == &C {
                    HC
                } else if digest_alg == &D {
                    HD
                } else {
                    unreachable!()
                }
            };
            assert!(algorithm == HA);
            Ok(())
        }).unwrap();
        assert_eq!(x25519(&[1, 2], &[1, 2]), &[1, 2]);
    }

    #[test]
    fn detects() {
        let cpu = Features(1);
        assert!(matches!(cpu.get(), Some(Sha512 { .. })));
        assert!(!matches!(Features(0).get(), Some(Sha512 { .. })));
        assert_eq!(constant_time::verify_slices_are_equal(&[1], &[1]), Ok(()));
    }

    #[test]
    fn copies() -> Result<(), error::Unspecified> {
        let mut out = generate::<[u8; 4]>(1)?.expose();
        let input = generate::<[u8; 4]>(1)?.expose();
        let ref_in = input;
        let mut ref_out = out;
        ref_out[0] = 1;
        out[0] = 1;
        assert_eq!(ref_in, input);
        assert_eq!(ref_out, out);
        Ok(())
    }
}
"""

        const val RANDOM_LIB = """
pub mod error;
pub mod bits;
pub mod rand;
pub mod testutil;
pub mod deprecated_test;
pub mod digest;
pub mod agreement;
pub mod signature;
pub use deprecated_test as test;

#[cfg(test)]
mod tests;
"""

        const val RANDOM_AGREEMENT = """
use crate::{error, rand};

pub struct Curve {
    pub seed_len: usize,
}

pub static CURVE_A: Curve = Curve { seed_len: 32 };
pub static CURVE_B: Curve = Curve { seed_len: 48 };

pub struct Algorithm {
    pub curve: &'static Curve,
}

pub static ALG_A: Algorithm = Algorithm { curve: &CURVE_A };
pub static ALG_B: Algorithm = Algorithm { curve: &CURVE_B };

pub struct PrivateKey {
    bytes: [u8; 48],
    algorithm: &'static Algorithm,
}

impl PrivateKey {
    pub fn generate(alg: &'static Algorithm, rng: &dyn rand::SecureRandom) -> Result<Self, error::Unspecified> {
        let mut bytes = [0u8; 48];
        rng.fill(&mut bytes[..alg.curve.seed_len])?;
        Ok(Self { bytes, algorithm: alg })
    }

    pub fn bytes_for_test(&self) -> &[u8] {
        &self.bytes[..self.algorithm.curve.seed_len]
    }
}

#[cfg(test)]
mod tests {
    use crate::testutil as test;
    use crate::{agreement, digest, rand::{self, SecureRandom as _}};

    static ALGS: [(&str, &agreement::Algorithm, &agreement::Curve, usize); 2] = [
        ("A", &agreement::ALG_A, &super::CURVE_A, 4),
        ("B", &agreement::ALG_B, &super::CURVE_B, 6),
    ];

    #[test]
    fn generates() {
        let random_00 = test::rand::FixedByteRandom { byte: 0x00 };
        for &(_, alg, curve, n) in ALGS.iter() {
            assert!(agreement::PrivateKey::generate(alg, &random_00).is_ok());
            let num_bytes = curve.seed_len;
            let mut n_bytes = [0u8; 48];
            {
                let n_bytes = &mut n_bytes[..num_bytes];
                n_bytes[n - 1] += 1;
                let rng = test::rand::FixedSliceRandom { bytes: n_bytes };
                assert!(agreement::PrivateKey::generate(alg, &rng).is_ok());
            }
            {
                let bytes = [&n_bytes[..num_bytes], &[0u8; 48][..num_bytes]];
                let rng = test::rand::FixedSliceSequenceRandom {
                    bytes: &bytes,
                    current: core::cell::UnsafeCell::new(0),
                };
                let key = agreement::PrivateKey::generate(alg, &rng).unwrap();
                assert_eq!(&n_bytes[..num_bytes], key.bytes_for_test());
            }
        }
    }

    #[test]
    fn fills() {
        for len in [0usize, 1, 2].iter() {
            let mut buf = vec![0; *len];
            let rng = rand::SystemRandom::new();
            assert!(rng.fill(&mut buf).is_ok());
            assert!(buf.iter().any(|x| *x != 0));
        }
    }

    #[test]
    fn reads() {
        test::run("x", |section, test_case| {
            assert_eq!(section, "");
            let digest_alg = test_case.consume_digest_alg("HMAC");
            let k = test_case.consume_bytes("k");
            let algorithm = {
                let digest_alg = match digest_alg {
                    Some(digest_alg) => digest_alg,
                    None => {
                        return Ok(());
                    }
                };
                if digest_alg == &digest::SHA1 {
                    &agreement::ALG_A
                } else if digest_alg == &digest::SHA256 {
                    &agreement::ALG_B
                } else {
                    unreachable!()
                }
            };
            let rng = test::rand::FixedSliceRandom { bytes: &k };
            assert!(agreement::PrivateKey::generate(algorithm, &rng).is_ok());
            let error = test_case.consume_optional_string("FAILS");
            match error.as_deref() {
                Some("WRONG_NONCE_LENGTH") => {
                    return Ok(());
                }
                Some(unexpected) => {
                    unreachable!("unexpected error result: {}", unexpected);
                }
                None => {}
            }
            let key_bytes = {
                let as_vec = test_case.consume_bytes("KEY");
                let mut as_array = [0u8; 48];
                as_array.copy_from_slice(&as_vec);
                as_array
            };
            assert_eq!(key_bytes[0], 0);
            let expected_public = if key_bytes[0] == 1 { Some(test_case.consume_bytes("P")) } else { None };
            if let Some(expected_public) = expected_public {
                assert_eq!(expected_public, key_bytes);
            }
            Ok(())
        });
    }
}
"""

        const val RANDOM_BITS = """
use crate::error::InputTooLongError;

#[derive(Clone, Copy, Debug, Eq, PartialEq, PartialOrd)]
#[repr(transparent)]
pub struct BitLength<T = usize>(T);

pub(crate) trait FromByteLen<T>: Sized {
    fn from_byte_len(bytes: T) -> Result<Self, InputTooLongError<T>>;
}

impl FromByteLen<usize> for BitLength<usize> {
    #[inline]
    fn from_byte_len(bytes: usize) -> Result<Self, InputTooLongError> {
        match bytes.checked_mul(8) {
            Some(bits) => Ok(Self(bits)),
            None => Err(InputTooLongError::new(bytes)),
        }
    }
}

impl FromByteLen<u64> for BitLength<u64> {
    #[inline]
    fn from_byte_len(bytes: u64) -> Result<Self, InputTooLongError<u64>> {
        match bytes.checked_mul(8) {
            Some(bits) => Ok(Self(bits)),
            None => Err(InputTooLongError::new(bytes)),
        }
    }
}

impl FromByteLen<usize> for BitLength<u64> {
    #[inline]
    fn from_byte_len(bytes: usize) -> Result<Self, InputTooLongError<usize>> {
        match (bytes as u64).checked_mul(8) {
            Some(bits) => Ok(Self(bits)),
            None => Err(InputTooLongError::new(bytes)),
        }
    }
}

impl<T: Copy> BitLength<T> {
    #[inline]
    pub(crate) fn as_bits(self) -> T {
        self.0
    }
}

impl BitLength<usize> {
    #[inline]
    pub const fn as_usize_bytes_rounded_up(&self) -> usize {
        let round_up = ((self.0 >> 2) | (self.0 >> 1) | self.0) & 1;
        (self.0 / 8) + round_up
    }
}
"""

        const val RANDOM_DEPRECATED_TEST = """
pub use crate::testutil::{run, TestCase};

pub mod rand {
    pub type FixedByteRandom = crate::testutil::rand::FixedByteRandom;
    pub type FixedSliceRandom<'a> = crate::testutil::rand::FixedSliceRandom<'a>;
    pub type FixedSliceSequenceRandom<'a> = crate::testutil::rand::FixedSliceSequenceRandom<'a>;
}
"""

        const val RANDOM_DIGEST = """
#[derive(Debug)]
pub struct Algorithm {
    pub id: u8,
}

impl PartialEq for Algorithm {
    fn eq(&self, other: &Self) -> bool {
        self.id == other.id
    }
}

pub static SHA1: Algorithm = Algorithm { id: 1 };
pub static SHA256: Algorithm = Algorithm { id: 2 };
"""

        const val RANDOM_ERROR = """
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Unspecified;

pub struct InputTooLongError<T = usize> {
    imprecise_input_length: T,
}

impl<T> InputTooLongError<T> {
    pub(crate) fn new(imprecise_input_length: T) -> Self {
        Self { imprecise_input_length }
    }
}
"""

        const val RANDOM_RAND = """
use crate::error;

pub fn u64_from_usize(x: usize) -> u64 {
    x as u64
}

pub trait SecureRandom: sealed::SecureRandom {
    fn fill(&self, dest: &mut [u8]) -> Result<(), error::Unspecified>;
}

impl<T> SecureRandom for T
where
    T: sealed::SecureRandom,
{
    #[inline(always)]
    fn fill(&self, dest: &mut [u8]) -> Result<(), error::Unspecified> {
        self.fill_impl(dest)
    }
}

pub(crate) mod sealed {
    use crate::error;

    pub trait SecureRandom: core::fmt::Debug {
        fn fill_impl(&self, dest: &mut [u8]) -> Result<(), error::Unspecified>;
    }
}

#[derive(Clone, Debug)]
pub struct SystemRandom(());

impl SystemRandom {
    pub fn new() -> Self {
        Self(())
    }
}

impl sealed::SecureRandom for SystemRandom {
    fn fill_impl(&self, dest: &mut [u8]) -> Result<(), error::Unspecified> {
        dest.fill(1);
        Ok(())
    }
}
"""

        const val RANDOM_SIGNATURE = """
use crate::error;

#[derive(Clone, Copy)]
pub struct UnparsedPublicKey<B> {
    algorithm: u8,
    bytes: B,
}

impl<B> UnparsedPublicKey<B> {
    pub fn new(algorithm: u8, bytes: B) -> Self {
        Self { algorithm, bytes }
    }
}

impl<B> AsRef<[u8]> for UnparsedPublicKey<B>
where
    B: AsRef<[u8]>,
{
    fn as_ref(&self) -> &[u8] {
        self.bytes.as_ref()
    }
}

impl<B> UnparsedPublicKey<B> {
    pub fn verify(&self, message: &[u8], signature: &[u8]) -> Result<(), error::Unspecified>
    where
        B: AsRef<[u8]>,
    {
        if self.bytes.as_ref() == message && signature.len() == usize::from(self.algorithm) {
            Ok(())
        } else {
            Err(error::Unspecified)
        }
    }
}

pub fn agree<B: AsRef<[u8]>, R>(
    peer: &UnparsedPublicKey<B>,
    kdf: impl FnOnce(&[u8]) -> R,
) -> Result<R, error::Unspecified> {
    let bytes = peer.bytes.as_ref();
    if bytes.is_empty() {
        return Err(error::Unspecified);
    }
    Ok(kdf(bytes))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testutil as test;

    #[test]
    fn verifies() {
        let key = UnparsedPublicKey::new(3, &[0x01, 0x02, 0x03]);
        let _: &dyn AsRef<[u8]> = &key;
        assert_eq!(key.as_ref(), &[0x01, 0x02, 0x03]);
        test::run("x", |_section, test_case| {
            let public_key = test_case.consume_bytes("Q");
            let msg = test_case.consume_bytes("Msg");
            let sig = test_case.consume_bytes("Sig");
            let actual = UnparsedPublicKey::new(1, &public_key).verify(&msg, &sig);
            assert_eq!(actual.is_ok(), msg.is_empty());
            let peer = UnparsedPublicKey::new(2, &public_key);
            let result = agree(&peer, |key_material| {
                assert_eq!(key_material, &msg[..]);
            });
            assert_eq!(result, Ok(()));
            assert!(agree(&peer, not_called).is_err());
            let slices = UnparsedPublicKey::new(2, &msg[..]);
            assert!(slices.verify(&msg, sig.as_ref()).is_err());
            Ok(())
        });
    }

    fn not_called(_: &[u8]) -> u8 {
        unreachable!()
    }
}
"""

        const val RANDOM_TESTS_BITS_TESTS = """
use crate::{
    bits::{BitLength, FromByteLen as _},
    rand::u64_from_usize,
};

#[test]
fn test_from_byte_len_overflow() {
    const USIZE_MAX_VALID_BYTES: usize = usize::MAX / 8;

    // Maximum valid input for BitLength<usize>.
    match BitLength::<usize>::from_byte_len(USIZE_MAX_VALID_BYTES) {
        Ok(bits) => {
            assert_eq!(bits.as_usize_bytes_rounded_up(), USIZE_MAX_VALID_BYTES);
            assert_eq!(bits.as_bits(), usize::MAX & !0b111);
        }
        Err(_) => unreachable!(),
    }

    // Minimum invalid usize input for BitLength<usize>.
    assert!(BitLength::<usize>::from_byte_len(USIZE_MAX_VALID_BYTES + 1).is_err());

    // Minimum invalid usize input for BitLength<u64> on 64-bit targets.
    {
        let r = BitLength::<u64>::from_byte_len(USIZE_MAX_VALID_BYTES + 1);
        if cfg!(target_pointer_width = "64") {
            assert!(r.is_err());
        } else {
            match r {
                Ok(bits) => {
                    assert_eq!(
                        bits.as_bits(),
                        (u64_from_usize(USIZE_MAX_VALID_BYTES) + 1) * 8
                    );
                }
                Err(_) => unreachable!(),
            }
        }
    }

    const U64_MAX_VALID_BYTES: u64 = u64::MAX / 8;

    // Maximum valid u64 input for BitLength<u64>.
    match BitLength::<u64>::from_byte_len(U64_MAX_VALID_BYTES) {
        Ok(bits) => assert_eq!(bits.as_bits(), u64::MAX & !0b111),
        Err(_) => unreachable!(),
    };

    // Minimum invalid usize input for BitLength<u64> on 64-bit targets.
    assert!(BitLength::<u64>::from_byte_len(U64_MAX_VALID_BYTES + 1).is_err());
}
"""

        const val RANDOM_TESTS_MOD = """
mod bits_tests;
"""

        const val RANDOM_TESTUTIL = """
use crate::{digest, error};
extern crate alloc;
use alloc::{string::String, vec::Vec};

pub struct TestCase {
    attributes: Vec<(String, String)>,
}

impl TestCase {
    pub fn consume_bytes(&mut self, key: &str) -> Vec<u8> {
        let _ = key;
        Vec::new()
    }

    pub fn consume_optional_bytes(&mut self, key: &str) -> Option<Vec<u8>> {
        let _ = key;
        None
    }

    pub fn consume_digest_alg(&mut self, key: &str) -> Option<&'static digest::Algorithm> {
        let _ = key;
        Some(&digest::SHA256)
    }

    pub fn consume_optional_string(&mut self, key: &str) -> Option<String> {
        let _ = key;
        None
    }
}

pub fn run<F>(name: &str, mut f: F)
where
    F: FnMut(&str, &mut TestCase) -> Result<(), error::Unspecified>,
{
    let mut test_case = TestCase { attributes: Vec::new() };
    let _ = f(name, &mut test_case);
}

pub mod rand {
    use crate::{error, rand};

    #[derive(Debug)]
    pub struct FixedByteRandom {
        pub byte: u8,
    }

    impl rand::sealed::SecureRandom for FixedByteRandom {
        fn fill_impl(&self, dest: &mut [u8]) -> Result<(), error::Unspecified> {
            dest.fill(self.byte);
            Ok(())
        }
    }

    #[derive(Debug)]
    pub struct FixedSliceRandom<'a> {
        pub bytes: &'a [u8],
    }

    impl rand::sealed::SecureRandom for FixedSliceRandom<'_> {
        fn fill_impl(&self, dest: &mut [u8]) -> Result<(), error::Unspecified> {
            dest.copy_from_slice(self.bytes);
            Ok(())
        }
    }

    #[derive(Debug)]
    pub struct FixedSliceSequenceRandom<'a> {
        /// The value.
        pub bytes: &'a [&'a [u8]],
        pub current: core::cell::UnsafeCell<usize>,
    }

    impl rand::sealed::SecureRandom for FixedSliceSequenceRandom<'_> {
        fn fill_impl(&self, dest: &mut [u8]) -> Result<(), error::Unspecified> {
            let current = unsafe { *self.current.get() };
            let bytes = self.bytes[current];
            dest.copy_from_slice(bytes);
            unsafe { *self.current.get() += 1 };
            Ok(())
        }
    }
}
"""

        const val COPIES_LIB = """
#![no_std]
pub mod bb;
pub mod error;
pub mod rand;
"""

        const val COPIES_BB_MOD = """
use crate::error;

pub(crate) fn xor_assign_at_start<'a>(
    a: impl IntoIterator<Item = &'a mut u8>,
    b: impl IntoIterator<Item = &'a u8>,
) {
    a.into_iter().zip(b).for_each(|(a, b)| *a ^= *b);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rand;

    #[test]
    fn conditional_memcpy() -> Result<(), error::Unspecified> {
        let rng = rand::SystemRandom::new();
        for _ in 0..100 {
            let mut out = rand::generate::<[u8; 256]>(&rng)?.expose();
            let input = rand::generate::<[u8; 256]>(&rng)?.expose();
            let b = (rand::generate::<[u8; 1]>(&rng)?.expose()[0] & 0x0f) == 0;
            let ref_in = input;
            let ref_out = if b { input } else { out };
            out[0] = 3;
            assert_eq!(ref_in, input);
            assert_eq!(ref_out, out);
        }
        Ok(())
    }

    #[test]
    fn conditional_memxor() -> Result<(), error::Unspecified> {
        let rng = rand::SystemRandom::new();
        for _ in 0..256 {
            let mut out = rand::generate::<[u8; 256]>(&rng)?.expose();
            let input = rand::generate::<[u8; 256]>(&rng)?.expose();
            let b = (rand::generate::<[u8; 1]>(&rng)?.expose()[0] & 0x0f) != 0;
            let ref_in = input;
            let mut ref_out = out;
            if b {
                xor_assign_at_start(&mut ref_out, &ref_in)
            };
            out[1] = 2;
            assert_eq!(ref_in, input);
            assert_eq!(ref_out, out);
        }
        Ok(())
    }
}

pub fn kept(seed: [u8; 4], pick: bool) -> ([u8; 4], [u8; 4], [u8; 4]) {
    let mut block = seed;
    let before = block;
    let chosen = if pick { block } else { seed };
    block[0] = 9;
    let last = block;
    (before, chosen, last)
}
"""

        const val COPIES_ERROR = """
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Unspecified;
"""

        const val COPIES_RAND = """
//! Cryptographic pseudo-random number generation.
//!
//! *ring* functions that generate random bytes take a `&dyn SecureRandom`
//! parameter to make it clear which functions are non-deterministic.

use crate::error;

/// A secure random number generator.
pub trait SecureRandom: sealed::SecureRandom {
    /// Fills `dest` with random bytes.
    fn fill(&self, dest: &mut [u8]) -> Result<(), error::Unspecified>;
}

impl<T> SecureRandom for T
where
    T: sealed::SecureRandom,
{
    #[inline(always)]
    fn fill(&self, dest: &mut [u8]) -> Result<(), error::Unspecified> {
        self.fill_impl(dest)
    }
}

/// A random value constructed from a `SecureRandom` that hasn't been exposed
/// through any safe Rust interface.
///
/// Intentionally does not implement any traits other than `Sized`.
pub struct Random<T: RandomlyConstructable>(T);

impl<T: RandomlyConstructable> Random<T> {
    /// Expose the random value.
    #[inline]
    pub fn expose(self) -> T {
        self.0
    }
}

/// Generate the new random value using `rng`.
#[inline]
pub fn generate<T: RandomlyConstructable>(
    rng: &dyn SecureRandom,
) -> Result<Random<T>, error::Unspecified> {
    let mut r = T::zero();
    rng.fill(r.as_mut_bytes())?;
    Ok(Random(r))
}

pub(crate) mod sealed {
    use crate::error;

    pub trait SecureRandom: core::fmt::Debug {
        /// Fills `dest` with random bytes.
        fn fill_impl(&self, dest: &mut [u8]) -> Result<(), error::Unspecified>;
    }

    pub trait RandomlyConstructable: Sized {
        fn zero() -> Self; // `Default::default()`
        fn as_mut_bytes(&mut self) -> &mut [u8]; // `AsMut<[u8]>::as_mut`
    }

    impl<const N: usize> RandomlyConstructable for [u8; N] {
        #[inline]
        fn zero() -> Self {
            [0; N]
        }

        #[inline]
        fn as_mut_bytes(&mut self) -> &mut [u8] {
            &mut self[..]
        }
    }
}

/// A type that can be returned by `ring::rand::generate()`.
pub trait RandomlyConstructable: sealed::RandomlyConstructable {}
impl<T> RandomlyConstructable for T where T: sealed::RandomlyConstructable {}

/// A secure random number generator where the random values come directly
/// from the operating system.
///
/// "Directly from the operating system" here presently means "whatever the
/// `getrandom` crate does" but that may change in the future. That roughly
/// means calling libc's `getrandom` function or whatever is analogous to that;
/// see the `getrandom` crate's documentation for more info.
///
/// A single `SystemRandom` may be shared across multiple threads safely.
///
/// `new()` is guaranteed to always succeed and to have low latency; it won't
/// try to open or read from a file or do similar things. The first call to
/// `fill()` may block a substantial amount of time since any and all
/// initialization is deferred to it. Therefore, it may be a good idea to call
/// `fill()` once at a non-latency-sensitive time to minimize latency for
/// future calls.
#[derive(Clone, Debug)]
pub struct SystemRandom(());

impl SystemRandom {
    /// Constructs a new `SystemRandom`.
    #[inline(always)]
    pub fn new() -> Self {
        Self(())
    }
}


// Use the `getrandom` crate whenever it is using the environment's (operating
// system's) CSPRNG. Avoid using it on targets where it uses the `rdrand`
// implementation.
impl sealed::SecureRandom for SystemRandom {
    #[inline(always)]
    fn fill_impl(&self, dest: &mut [u8]) -> Result<(), error::Unspecified> {
        for d in dest.iter_mut() { *d = 7; }
        Ok(())
    }
}
"""
    }
}
