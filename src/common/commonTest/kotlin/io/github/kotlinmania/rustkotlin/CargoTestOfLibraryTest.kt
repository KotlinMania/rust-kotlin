package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import io.github.kotlinmania.io.files.Path as KmPath

/**
 * An integration test of a library, which Cargo compiles as a crate of its own: each of its test functions is written, and
 * what the library declares is known in it.
 */
class CargoTestOfLibraryTest {
    private val root = KmPath("build/test-scratch/cargo-test-of-library-test")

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

    private val reports = mutableListOf<String>()

    /** Translates a crate of these files into a project and gives the file that a path under its `src/common` names. */
    private fun translate(vararg sources: Pair<String, String>): (String) -> String {
        val repo = KmPath(root, "demo-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=io.github.kotlinmania.demo\n",
        )
        writeFile(KmPath(repo, "tmp/demo/Cargo.toml"), "[package]\nname = \"demo\"\nversion = \"0.1.0\"\nedition = \"2021\"\n")
        for ((path, text) in sources) writeFile(KmPath(repo, "tmp/demo/$path"), text.trimIndent() + "\n")
        val inputs = listOf("src", "tests").map { KmPath(repo, "tmp/demo/$it") }.filter(SystemFileSystem::exists).map(KmPath::toString)
        runSingleFileCommand(args = arrayOf("-r", "--force", "-o", repo.toString()) + inputs, report = { reports += it })
        return { path -> readKmFileText(KmPath(repo, "src/common/${path.substringBefore(':')}/kotlin/io/github/kotlinmania/demo/${path.substringAfter(':')}")) }
    }

    private val test by lazy {
        translate("src/lib.rs" to LIB, "src/seal.rs" to SEAL, "tests/seal_tests.rs" to SEAL_TESTS)("commonTest:tests/sealtests/SealTestsTests.kt")
    }

    @Test
    fun eachTestFunctionIsWritten() {
        assertEquals(4, Regex("@kotlin\\.test\\.Test|@Test").findAll(test).count(), test)
        for (name in listOf("opens", "inAModule", "onlyInTests", "byAMacro")) assertContains(test, "fun $name()")
    }

    @Test
    fun whatTheLibraryDeclaresIsKnown() {
        assertContains(test, "import io.github.kotlinmania.demo.seal.Key\n")
        assertEquals(3, Regex.fromLiteral("val tag = RustArray.zeroed(TAG_LEN.toIndex(), PrimitiveLayouts.U8)").findAll(test).count(), test)
        assertFalse("crate." in test, test)
    }

    @Test
    fun aPathFromTheRootOfTheTestStaysInTheTest() {
        assertContains(test, "fun sample(): ")
        assertFalse("import io.github.kotlinmania.demo.sample\n" in test, test)
    }

    /** A test is compiled with the crates that the library depends on, and knows what their Kotlin declares. */
    @Test
    fun whatTheLibraryDependsOnIsKnown() {
        writeFile(KmPath(root, "reading-kotlin/rustkotlin.properties"), "project.namespace=io.github.kotlinmania.reading\n")
        writeFile(KmPath(root, "reading-kotlin/src/common/commonMain/kotlin/Input.kt"), READING.trimIndent() + "\n")
        val text =
            translate(
                "Cargo.toml" to "[package]\nname = \"demo\"\nversion = \"0.1.0\"\nedition = \"2021\"\n\n[dependencies]\nreading = \"1\"",
                "src/lib.rs" to "pub const BYTES: [u8; 2] = [1, 2];",
                "tests/reads.rs" to READS,
            )("commonTest:tests/reads/ReadsTests.kt")
        assertContains(text, "RustArray.of(NativeHandleTypeLayout<Pair<UByte, Usize>>(), Pair(1u.toUByte(), 2u.toUsize()), Pair(2u.toUByte(), 3u.toUsize()))")
    }

    @Test
    fun aMacroOfTheTestsAloneEmbedsItsFile() {
        val tests =
            translate(
                "src/lib.rs" to EMBEDDING,
                "src/vectors.txt" to "one = 1",
            )("commonTest:DemoInlineTests.kt")
        assertContains(tests, "one = 1")
    }

    @Test
    fun aTestOfAFileThatTheCrateLacksIsLeftOutAndNamed() {
        val tests = translate("src/lib.rs" to EMBEDDING.replace("fn other() {}", "fn other() { vectors!(\"gone.txt\"); }"), "src/vectors.txt" to "one = 1")("commonTest:DemoInlineTests.kt")
        assertContains(tests, "fun embeds()")
        assertFalse("fun other()" in tests, tests)
        assertEquals(1, reports.count { it.startsWith("SKIP ") && "tests::other" in it && "gone.txt" in it }, reports.joinToString("\n"))
    }

    private companion object {
        const val READING = """
            package io.github.kotlinmania.reading

            public class Input private constructor(private val bytes: List<UByte>) {
                public fun <R> readAll(read: (Input) -> R): R = read(this)

                public companion object {
                    public fun from(bytes: List<UByte>): Input = Input(bytes)

                    public fun from(of: Input): Input = of
                }
            }
        """

        const val READS = """
            use demo::BYTES;

            #[test]
            fn lengths() {
                let found = reading::Input::from(&BYTES).read_all(|_| 3usize);
                let least = &[(1u8, 2), (2u8, 3)];
                for &(_, n) in least {
                    assert!(found >= n);
                }
            }
        """

        const val LIB = "pub mod seal;"
        const val SEAL = """
            pub const TAG_LEN: usize = 16;

            pub struct Key {
                bytes: [u8; 32],
            }

            impl Key {
                pub fn new(bytes: [u8; 32]) -> Self {
                    Self { bytes }
                }

                pub fn tag(&self, tag: &mut [u8; TAG_LEN]) -> usize {
                    tag[0] = self.bytes[0];
                    TAG_LEN
                }
            }
        """
        const val SEAL_TESTS = """
            use demo::seal::{self, Key};

            fn sample() -> Key {
                Key::new([1; 32])
            }

            macro_rules! sealed {
                (${'$'}name:ident) => {
                    #[test]
                    fn ${'$'}name() {
                        let mut tag = Default::default();
                        assert_eq!(sample().tag(&mut tag), seal::TAG_LEN);
                    }
                };
            }

            sealed!(by_a_macro);

            #[test]
            fn opens() {
                let mut tag = Default::default();
                assert_eq!(sample().tag(&mut tag), 16);
            }

            mod inner {
                #[test]
                fn in_a_module() {
                    let mut tag = Default::default();
                    assert_eq!(crate::sample().tag(&mut tag), demo::seal::TAG_LEN);
                }
            }

            #[cfg(test)]
            #[test]
            fn only_in_tests() {
                assert!(cfg!(test));
            }
        """
        const val EMBEDDING = """
            #[cfg(test)]
            macro_rules! vectors {
                (${'$'}name:expr) => {
                    include_str!(${'$'}name)
                };
            }

            #[cfg(test)]
            mod tests {
                #[test]
                fn embeds() {
                    assert_eq!(vectors!("vectors.txt").len(), 8);
                }

                #[test]
                fn other() {}
            }
        """
    }
}
