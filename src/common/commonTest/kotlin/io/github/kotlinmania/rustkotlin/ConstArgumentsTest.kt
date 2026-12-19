package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import io.github.kotlinmania.io.files.Path as KmPath

/**
 * Const generics: Kotlin has no const parameters, so a class and a function are given the length as a value, and each call
 * passes what rustc infers for it.
 */
class ConstArgumentsTest {
    private val root = KmPath("build/test-scratch/const-arguments-test")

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

    private fun demo(case: String) =
        translate(case, "lib.rs" to "pub mod chunks;\npub mod cipher;\npub mod bytes;", "chunks.rs" to CHUNKS, "cipher.rs" to CIPHER, "bytes.rs" to BYTES)

    @Test
    fun aTypeHoldsItsLengthAndItsFunctionsAreGivenIt() {
        val chunks = demo("declarations")("common/commonMain:chunks/Chunks.kt")
        assertContains(chunks, "public var value: SliceRef<T>,\n    public val n: Usize,\n)")
        assertContains(chunks, "public open fun clone(): Chunks<T> = Chunks(value, n)")
        assertContains(chunks, "public fun <T> asChunks(slice: SliceRef<T>, n: Usize): Pair<Chunks<T>, SliceRef<T>> {")
        assertContains(chunks, "return Pair(Chunks(chunks, n), rest)")
        assertContains(chunks, "return Part(data = data, len = len)")
        assertContains(chunks, "public fun zeroed(n: Usize): Table = Table(RustArray.zeroed(n.toIndex(), PrimitiveLayouts.U64), n)")
    }

    @Test
    fun aCallPassesTheLengthThatItsResultIsUsedWith() {
        val cipher = demo("calls")("common/commonMain:cipher/Cipher.kt")
        assertContains(cipher, "val (whole, rest) = asChunks(data, BLOCK_LEN)")
        assertContains(cipher, "val rest1 = Part.new(rest, BLOCK_LEN)!!\n    return count + finish(rest1)")
        assertContains(cipher, "val rest1 = Part.new(rest, BLOCK_LEN)!!\n    return finish(rest1)")
        assertContains(cipher, "val table = Table.zeroed(ENTRIES)")
    }

    @Test
    fun theLengthOfWhatAFunctionReturnsIsPassedAndAnExtensionReadsItsReceivers() {
        val bytes = demo("functions")("common/commonMain:bytes/Bytes.kt")
        assertContains(bytes, "value.toUByte()) }, 8u.toUsize())")
        assertContains(bytes, ".each(): Usize where I : Iterator<Item> = len")
    }

    @Test
    fun aTraitsFunctionForAnArrayIsGivenItsLength() {
        val lib = translate("arrays", "lib.rs" to ARRAYS)("common/commonMain:DemoFunctions.kt")
        assertContains(lib, "public fun three(): RustArray<UByte> = fresh<RustArray<UByte>>({ zeroedUByteArrayn(3u.toUsize()) })")
        assertContains(lib, "public fun zeroedUByteArrayn(n: Usize): RustArray<UByte> = RustArray.zeroed(n.toIndex(), PrimitiveLayouts.U8)")
    }

    private companion object {
        val ARRAYS =
            """
            pub trait Zeroed {
                fn zeroed() -> Self;
            }
            impl<const N: usize> Zeroed for [u8; N] {
                fn zeroed() -> Self {
                    [0; N]
                }
            }
            pub fn fresh<T: Zeroed>() -> T {
                T::zeroed()
            }
            pub fn three() -> [u8; 3] {
                fresh()
            }
            """.trimIndent()

        val CHUNKS =
            """
            #[derive(Clone)]
            pub struct Chunks<'a, T, const N: usize>(&'a [T]);

            pub fn as_chunks<T, const N: usize>(slice: &[T]) -> (Chunks<T, N>, &[T]) {
                let whole = slice.len() / N * N;
                let (chunks, rest) = slice.split_at(whole);
                (Chunks(chunks), rest)
            }

            impl<'a, T, const N: usize> Chunks<'a, T, N> {
                pub fn len(&self) -> usize {
                    self.0.len() / N
                }
            }

            pub struct Part<'a, T, const LEN: usize> {
                data: &'a [T],
            }

            impl<'a, T, const LEN: usize> Part<'a, T, LEN> {
                pub fn new(data: &'a [T]) -> Option<Self> {
                    if data.len() >= LEN {
                        return None;
                    }
                    Some(Self { data })
                }
            }

            pub struct Table<const N: usize>([u64; N]);

            impl<const N: usize> Table<N> {
                pub fn zeroed() -> Self {
                    Self([0; N])
                }
            }
            """.trimIndent()

        val CIPHER =
            """
            use crate::chunks::{self, Chunks, Part, Table};

            pub const BLOCK_LEN: usize = 16;

            pub type PartBlock<'a> = Part<'a, u8, BLOCK_LEN>;

            fn encrypt(blocks: Chunks<u8, BLOCK_LEN>) -> usize {
                blocks.len()
            }

            fn finish(rest: PartBlock) -> usize {
                rest.data.len()
            }

            pub fn seal(data: &[u8]) -> usize {
                let (whole, rest) = chunks::as_chunks(data);
                let count = encrypt(whole);
                let rest = PartBlock::new(rest).unwrap();
                count + finish(rest)
            }

            pub fn last(rest: &[u8]) -> usize {
                let rest = PartBlock::new(rest).unwrap();
                finish(rest)
            }

            pub fn table() -> u64 {
                const ENTRIES: usize = BLOCK_LEN * 2;
                let table = Table::<ENTRIES>::zeroed();
                table.0[0]
            }
            """.trimIndent()

        val BYTES =
            """
            pub struct FlatMap<I, F, const LEN: usize> {
                inner: I,
                f: F,
            }

            impl<I, F, const LEN: usize> FlatMap<I, F, LEN>
            where
                I: Iterator,
                F: FnMut(I::Item) -> [u8; LEN],
            {
                pub fn new(inner: I, f: F) -> Self {
                    Self { inner, f }
                }

                pub fn each(&self) -> usize {
                    LEN
                }
            }

            type Limb = u64;

            pub fn size(limbs: &[Limb]) -> usize {
                let bytes = FlatMap::new(limbs.iter().copied(), Limb::to_be_bytes);
                bytes.each()
            }
            """.trimIndent()
    }
}
