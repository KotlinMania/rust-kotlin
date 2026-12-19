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
 * The tests of a crate are those of a debug build, with a `usize` as wide as the crate's, and one that gives a `Result` fails with it.
 */
class TestConditionsTest {
    private val root = KmPath("build/test-scratch/test-conditions-test")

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

    private val debug by lazy {
        translate(
            "debug",
            "lib.rs" to DEBUG_LIB,
        )
    }

    private val widths by lazy {
        translate(
            "widths",
            "lib.rs" to WIDTHS_LIB,
        )
    }

    private val results by lazy {
        translate(
            "results",
            "lib.rs" to RESULTS_LIB,
            "error.rs" to RESULTS_ERROR,
            "reader.rs" to RESULTS_READER,
        )
    }

    @Test
    fun aTestOfAReleaseBuildIsLeftOut() {
        assertContains(debug("common/commonTest:DemoInlineTests.kt"), "public fun short()")
        assertFalse("public fun long()" in debug("common/commonTest:DemoInlineTests.kt"))
    }

    @Test
    fun aTestExpectsWhatTheCratesUsizeGives() {
        val tests = widths("common/commonTest:DemoInlineTests.kt").replace(Regex("\\s+"), " ")
        assertContains(tests, "if (Usize.BITS == 64u) { check(RustArray.of(PrimitiveLayouts.U8, (len shr 40).toUByte(), 0u.toUByte()) == expected) }")
        assertFalse("val unused = expected" in tests)
        assertContains(tests, "if (Usize.BITS == 64u) { check(r == null) } else {")
    }

    @Test
    fun aTestOfTheMachinesWordKeepsItsWidth() {
        assertContains(widths("common/commonTest:DemoInlineTests.kt"), "val words = RustArray.of(PrimitiveLayouts.U64, 0x89900aabbccddeefuL)")
        assertContains(widths("common/commonMain:DemoFunctions.kt"), "if (Usize.BITS == 64u) {")
    }

    @Test
    fun aTestThatGivesAResultFailsWithItsError() {
        val tests = results("common/commonTest:reader/ReaderInlineTests.kt")
        assertContains(tests, "readsTheFirst().unwrap()")
        assertContains(tests, "fun readsTheFirst(): Result<Unit, Unspecified>")
    }

    private companion object {
        const val DEBUG_LIB = """
pub fn twice(x: u32) -> u32 {
    if cfg!(debug_assertions) { x + x } else { x * 2 }
}

#[cfg(test)]
mod tests {
    use super::*;

    const LAST: u32 = if cfg!(any(not(debug_assertions), feature = "slow_tests")) { 1_000_000 } else { 10 };

    #[test]
    fn short() {
        for i in 0..LAST { assert_eq!(twice(i), i + i); }
    }

    #[cfg(not(debug_assertions))]
    #[test]
    fn long() {
        for i in 0..1_000_000_000 { assert_eq!(twice(i), i + i); }
    }
}
"""

        const val WIDTHS_LIB = """
pub const LIMIT: usize = usize::MAX / 8;

pub fn bits(bytes: usize) -> Option<u64> {
    (bytes as u64).checked_mul(8)
}

pub fn word() -> u64 {
    if cfg!(target_pointer_width = "64") { 8 } else { 4 }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn check(len: usize, expected: &[u8; 2]) {
        #[cfg(target_pointer_width = "64")]
        assert_eq!(&[(len >> 40) as u8, 0], expected);

        #[cfg(target_pointer_width = "32")]
        let _ = expected;
        assert!(len > 0);
    }

    #[test]
    fn widths() {
        check(LIMIT, &[0xff, 0]);
        let r = bits(LIMIT + 1);
        if cfg!(target_pointer_width = "64") {
            assert!(r.is_none());
        } else {
            assert_eq!(r, Some((LIMIT as u64 + 1) * 8));
        }
    }

    #[test]
    fn words() {
        #[cfg(target_pointer_width = "32")]
        let words = [0xbccddeefu32, 0x89900aab];
        #[cfg(target_pointer_width = "64")]
        let words = [0x8990_0aab_bccd_deefu64];
        assert_eq!(words.len(), 1);
    }
}
"""

        const val RESULTS_LIB = """
pub mod error;
pub mod reader;
"""

        const val RESULTS_ERROR = """
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Unspecified;
"""

        const val RESULTS_READER = """
use crate::error::Unspecified;

pub fn read(input: &[u8]) -> Result<u8, Unspecified> {
    input.first().copied().ok_or(Unspecified)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::error;

    #[test]
    fn reads_the_first() -> Result<(), error::Unspecified> {
        for n in 0..3u8 {
            assert_eq!(read(&[n])?, n);
        }
        Ok(())
    }

    #[test]
    fn gives_what_it_calls_gives() -> Result<(), error::Unspecified> {
        read(&[1]).map(|_| ())
    }

    #[test]
    fn refuses_nothing() {
        assert!(read(&[]).is_err());
    }
}
"""
    }
}
