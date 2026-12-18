package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CrateImportedNamesTest {
    private fun translate(vararg files: Pair<String, String>): Map<String, String> {
        val sourceRoot = "/crate/src"
        return runSplitCrateCommand(
            args = arrayOf("-r", "--force", "-p", NAMESPACE, "-o", "/crate/out", sourceRoot),
            sources = files.associate { (path, source) -> "$sourceRoot/$path" to source.trimIndent() },
            dirRoot = sourceRoot,
            metadataStripPrefix = "$sourceRoot/",
        )
    }

    private fun Map<String, String>.named(fileName: String): String = entries.single { it.key.endsWith("/$fileName") }.value

    @Test
    fun aNameIsTakenFromTheModuleItsGlobNamesNotFromTheNearestOne() {
        val output =
            translate(
                "lib.rs" to "mod curve; mod montgomery;",
                "montgomery.rs" to "pub struct R(pub u32);\npub struct Elem(pub u64);",
                "curve.rs" to "mod elem; mod ops;",
                "curve/elem.rs" to "pub struct Elem(pub u8);",
                "curve/ops.rs" to
                    """
                    use crate::montgomery::*;
                    pub struct Pair { pub elem: Elem, pub r: R }
                    """,
            )
        val ops = output.named("Ops.kt")
        assertContains(ops, "import $NAMESPACE.montgomery.Elem")
        assertContains(ops, "import $NAMESPACE.montgomery.R")
        assertFalse("curve.elem" in ops, ops)
    }

    @Test
    fun aLoneCapitalThatNoGlobBringsInStaysATypeParameter() {
        val output =
            translate(
                "lib.rs" to "mod montgomery; mod reader;",
                "montgomery.rs" to "pub struct R(pub u32);",
                "reader.rs" to "pub struct Reader<R> { pub inner: R }",
            )
        assertFalse("montgomery" in output.named("Reader.kt"))
    }

    @Test
    fun anAliasIsWrittenWithItsOwnDefaultArgumentsOnly() {
        val output =
            translate(
                "lib.rs" to "mod elem; mod ops; mod plain; mod user; mod other;",
                "elem.rs" to "pub struct Unencoded;\npub struct Elem<M, E> { pub m: M, pub e: E }\npub struct N;",
                "ops.rs" to "use crate::elem::{Elem, Unencoded, N};\npub type Scalar<E = Unencoded> = Elem<N, E>;",
                "plain.rs" to "pub struct Scalar(pub u8);",
                "user.rs" to "use crate::ops::Scalar;\npub fn read(s: &Scalar) -> bool { true }",
                "other.rs" to "use crate::plain::Scalar;\npub fn read(s: &Scalar) -> bool { true }",
            )
        assertContains(output.named("User.kt"), "s: Scalar<Unencoded>")
        assertContains(output.named("Other.kt"), "s: Scalar)")
    }

    @Test
    fun aConstantGivenAsAGenericArgumentIsImportedAsTheConstantItIs() {
        val output =
            translate(
                "lib.rs" to "mod chunks; mod ffi; mod user;",
                "chunks.rs" to "pub struct Chunks<'a, T, const N: usize>(pub &'a [T]);",
                "ffi.rs" to "pub const BLOCK_LEN: usize = 16;",
                "user.rs" to
                    """
                    use crate::{chunks::Chunks, ffi::BLOCK_LEN};
                    pub fn whole(input: Chunks<u8, BLOCK_LEN>) -> usize { BLOCK_LEN }
                    """,
            )
        val user = output.named("User.kt")
        assertContains(user, "import $NAMESPACE.ffi.BLOCK_LEN")
        assertFalse("ffi.BlockLen" in user, user)
    }

    @Test
    fun anImplOfThePrivateSealedMarkerIsLeftOutWithTheMarker() {
        val output =
            translate(
                "lib.rs" to "mod sealed { pub trait Sealed {} }\npub mod input;",
                "input.rs" to
                    """
                    use crate::sealed;
                    pub trait Positive: sealed::Sealed { fn get(&self) -> u32; }
                    pub struct One(pub u32);
                    impl sealed::Sealed for One {}
                    impl Positive for One { fn get(&self) -> u32 { self.0 } }
                    """,
            )
        val joined = output.values.joinToString("\n")
        assertContains(joined, "class One")
        assertFalse("Sealed" in joined, joined)
    }

    @Test
    fun theSettledCfgIfMacroIsNotImported() {
        val output =
            translate(
                "lib.rs" to "pub mod words;",
                "words.rs" to
                    """
                    use cfg_if::cfg_if;
                    cfg_if! {
                        if #[cfg(target_pointer_width = "64")] { pub const WORD: usize = 8; } else { pub const WORD: usize = 4; }
                    }
                    """,
            )
        assertTrue(output.values.none { source -> source.lineSequence().any { it.startsWith("import") && "cfgIf" in it } })
    }

    private companion object {
        const val NAMESPACE = "io.github.kotlinmania.sample"
    }
}
