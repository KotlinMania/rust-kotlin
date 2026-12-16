package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
class SingleFileTranslationTest {
    @Test fun crossbeamEpochUsesUnsignedWrappingArithmetic() {
        // crossbeam-epoch/src/epoch.rs: Epoch, wrapping_sub and successor with their 64-bit aliases.
        val source =
            """
            type EpochRepr = u64;
            type EpochReprSigned = i64;
            pub(crate) struct Epoch {
                /// The least significant bit is set if pinned. The rest of the bits hold the epoch.
                data: EpochRepr,
            }

            impl Epoch {
                pub(crate) fn wrapping_sub(self, rhs: Self) -> EpochReprSigned {
                    // The result is the same with `(self.data & !1).wrapping_sub(rhs.data & !1) as isize >> 1`,
                    // because the possible difference of LSB in `(self.data & !1).wrapping_sub(rhs.data & !1)`
                    // will be ignored in the shift operation.
                    self.data.wrapping_sub(rhs.data & !1) as EpochReprSigned >> 1
                }

                pub(crate) fn successor(self) -> Epoch {
                    Epoch {
                        data: self.data.wrapping_add(2),
                    }
                }
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source, FileHeaderContext(portLintSourcePath = "epoch.rs"))
        assertContains(result.text, "import io.github.kotlinmania.rustlang.core.num.wrappingAdd")
        assertContains(result.text, "import io.github.kotlinmania.rustlang.core.num.wrappingSub")
        assertContains(result.text, "this.data.wrappingAdd(2uL)")
        assertContains(result.text, "this.data.wrappingSub(rhs.data and 1uL.inv()).toLong() shr 1")
    }

    @Test fun completeFunctionTranslationReadsAndWritesExactlyOneNamedFile() {
        val files = TestFilesHarness("pub fn choose_item(flag_value: bool) -> bool { !flag_value }")
        files.run("translate", "one.rs", "One.kt")
        assertEquals(listOf("one.rs"), files.reads)
        assertEquals(setOf("One.kt"), files.writes.keys)
        val output = files.writes.getValue("One.kt")
        assertContains(output, "public fun chooseItem(flagValue: Boolean): Boolean")
        assertContains(output, "!flagValue")
    }

    @Test
    fun cliScalarCharPreservesSupplementaryCodePoints() {
        val files = TestFilesHarness("""pub fn scalar_max() -> char { '\u{10ffff}' }""")
        files.run("translate", "--scalar-char", "one.rs", "Scalar.kt")
        val output = files.writes.getValue("Scalar.kt")
        assertContains(output, "import io.github.kotlinmania.rustlang.core.char.RustChar")
        assertContains(output, "fun scalarMax(): RustChar")
        assertContains(output, "RustChar(0x10ffffu)")
    }

    @Test fun invalidCommandsExtraOptionsAndRootFilesRejectBeforeAnyIo() {
        for (args in listOf(
            listOf("other", "one.rs", "One.kt"),
            listOf("candidates", "one.rs", "One.kt"),
            listOf("translate", "one.rs", "directory"),
            listOf("translate", "one.rs", "One.kt", "--extra-option"),
            listOf("translate", "lib.rs", "Lib.kt"),
            listOf("translate", "mod.rs", "Mod.kt"),
        )) {
            val files = TestFilesHarness("pub const X: u32 = 1;")
            assertFailsWith<Exception>(args.toString()) { files.run(*args.toTypedArray()) }
            assertEquals(emptyList(), files.reads)
            assertEquals(emptyMap(), files.writes)
        }
    }

    @Test fun inspectNeverProducesOutputFiles() {
        val inspection = TestFilesHarness("pub const X: u32 = 1;")
        inspection.run("inspect", "one.rs")
        assertEquals(listOf("one.rs"), inspection.reads)
        assertEquals(emptyMap(), inspection.writes)
    }

    @Test fun unparsedInputFailsImmediatelyWithoutPassThroughFallback() {
        val files = TestFilesHarness("fn invalid( {")
        assertFailsWith<Exception> {
            files.run("translate", "one.rs", "One.kt")
        }
        assertEquals(emptyMap(), files.writes)

        var attempts = 0
        assertFailsWith<Exception> {
            runSingleFileCommand(
                arrayOf("translate", "one.rs", "One.kt"),
                read = { "pub const X: u32 = 1;" },
                write = { _, _ ->
                    attempts += 1
                    error("write failed")
                },
                report = {},
                resolveRustKotlinProperties = { null },
                resolvePackageProperties = { null },
                resolveCrateMacroSources = { emptyList() },
                resolveCrateFlatFileModules = { _, _ -> emptySet() },
                resolveCrateRawAbiMetadata = { _, _, _, _ -> CrateRawAbiMetadata() },
            )
        }
        assertEquals(1, attempts)
    }

    @Test fun unionStructEnumAndAttachedImplTranslateAsKotlinClasses() {
        val source =
            """
            pub struct GlyphId(pub u16);
            impl GlyphId {
                pub fn next_id(&self) -> u16 {
                    self.0 + 1
                }
            }
            pub union Bits {
                pub integer: u32,
                pub float: f32,
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        assertContains(result.text, "public open class GlyphId")
        assertContains(result.text, "public open fun nextId(): UShort")
        assertContains(result.text, "public open class Bits")
        assertFalse(result.text.contains("pub union"))
    }

    @Test fun macroRulesAndFormatStringsExpandIntoKotlinAst() {
        val source =
            """
            macro_rules! impl_val {
                (${'$'}t:ty) => {
                    impl ${'$'}t {
                        pub fn describe(&self) -> String {
                            format!("value={}", self.code)
                        }
                    }
                };
            }
            pub struct Entry {
                pub code: u32,
            }
            impl_val!(Entry);
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        assertContains(result.text, "public open class Entry")
        assertContains(result.text, "public open fun describe(): RustAllocString")
        assertContains(result.text, "RustAllocString.from(\"value=\${this.code}\")")
    }

    @Test fun quoteAndTokenMacrosTranslateToTypedKotlinCalls() {
        val source =
            """
            pub fn build_tokens(serde_path: &syn::Path) -> proc_macro2::TokenStream {
                let sep = syn::Token![::](proc_macro2::Span::call_site());
                quote! {
                    use #serde_path as _serde;
                }
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        assertContains(result.text, "val sep = PathSep.from(Span.callSite())")
        assertContains(result.text, "return quote(\"use `#`serdePath as _serde ;\", \"serdePath\" to serdePath)")
    }

    @Test fun tryOperatorTranslatesToGetOrElseNonLocalFailureReturn() {
        val source =
            """
            pub fn arbitrary(u: &mut Unstructured) -> Result<IndexMap> {
                u.arbitrary_iter()?.collect()
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        assertContains(result.text, "import io.github.kotlinmania.rustlang.core.result.Result")
        assertContains(result.text, "when (val tryResult = u.arbitraryIter()) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()) }.collect()")
    }

    @Test fun rustKotlinPropertiesAndPerFolderPackagePropertiesResolveViaKmIo() {
        val rustKotlinProps =
            parseRustKotlinProperties(
                """
                project.group=io.github.kotlinmania
                project.name=indexmap-kotlin
                """.trimIndent(),
            )
        assertEquals("io.github.kotlinmania", rustKotlinProps.projectGroup)
        assertEquals("io.github.kotlinmania.indexmap", rustKotlinProps.projectNamespace)

        val folderProps =
            parsePackageProperties(
                """
                package=io.github.kotlinmania.indexmap.map.custom
                crate.core=io.github.kotlinmania.rustcore
                """.trimIndent(),
            )
        val ctx =
            inferFileHeaderContextWithResolvers(
                inputPath = "/workspace/indexmap-kotlin/tmp/indexmap/src/map/slice.rs",
                outputPath = "/workspace/indexmap-kotlin/tmp/indexmap/src/map/Slice.kt",
                rustKotlinProperties = rustKotlinProps,
                packageProperties = folderProps,
                resolveRustKotlinProperties = { null },
                resolvePackageProperties = { null },
                resolveCrateMacroSources = { emptyList() },
                resolveCrateFlatFileModules = { _, _ -> emptySet() },
            )
        assertEquals("io.github.kotlinmania.indexmap.map.custom", ctx.packageName)
        assertEquals("io.github.kotlinmania.rustcore", ctx.crateNamespaces["core"])
    }

    @Test fun starlarkScopeTracksShadowingBlockUnscopingAndModuleImports() {
        val source =
            """
            use std::io::{self, Read};

            pub fn check_crc(data: &[u8], start: usize) -> io::Result<usize> {
                let mut reader = Crc32Reader::new(data, 0x9be3e0a3, false);
                let count = reader.read(&mut buf[..0])?;
                {
                    let reader = reader.into_inner();
                    consume(reader);
                }
                let mut reader = Crc32Reader::new(&data[start..], 1, false);
                if reader.read(&mut buf[..count]).is_err() {
                    return Err(io::Error::new(io::ErrorKind::InvalidData, "Invalid checksum"));
                }
                Ok(count)
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        assertContains(result.text, "import io.github.kotlinmania.rustlang.core.io.error.Error")
        assertContains(result.text, "import io.github.kotlinmania.rustlang.core.result.Result")
        assertContains(result.text, "public fun checkCrc(data: List<UByte>, start: Int): Result<Int, Error>")
        assertContains(result.text, "var reader = Crc32Reader.new(data, 0x9be3e0a3, false)")
        assertContains(result.text, "val count = when (val tryResult = reader.read(buf[0 until 0])) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err<Int, Error>(tryResult.errValue()) }")
        assertContains(result.text, "val reader1 = reader.intoInner()")
        assertContains(result.text, "consume(reader1)")
        assertContains(result.text, "var reader2 = Crc32Reader.new(((data).subList(start, (data).size)), 1, false)")
        assertContains(result.text, "if (reader2.read(buf[0 until count]).isErr())")
        assertContains(result.text, "Error.new(ErrorKind.InvalidData, \"Invalid checksum\")")
    }

    @Test fun unitStructValueConstructionUnreachableOkUnitAndDerefSelf() {
        val source =
            """
            //! Reimplements core logic and types from `std::io` in an `alloc`-friendly
            //! fashion.

            use alloc::vec::Vec;
            use core::fmt::{self, Display};
            use core::result;

            pub enum ErrorKind {
                Other,
            }

            pub struct Error;

            impl Display for Error {
                fn fmt(&self, _formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
                    unreachable!()
                }
            }

            impl Error {
                pub(crate) fn new(_kind: ErrorKind, _error: &'static str) -> Error {
                    Error
                }
            }

            pub type Result<T> = result::Result<T, Error>;

            pub trait Write {
                fn write(&mut self, buf: &[u8]) -> Result<usize>;

                fn write_all(&mut self, buf: &[u8]) -> Result<()> {
                    // All our Write impls in no_std mode always write the whole buffer in
                    // one call infallibly.
                    let result = self.write(buf);
                    debug_assert!(result.is_ok());
                    debug_assert_eq!(result.unwrap_or(0), buf.len());
                    Ok(())
                }

                fn flush(&mut self) -> Result<()>;
            }

            impl<W: Write> Write for &mut W {
                #[inline]
                fn write(&mut self, buf: &[u8]) -> Result<usize> {
                    (*self).write(buf)
                }
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        assertContains(result.text, "// Reimplements core logic and types from `std.io` in an `alloc`-friendly")
        assertContains(result.text, "// All our Write impls in noStd mode always write the whole buffer in")
        assertContains(result.text, "return error(\"unreachable\")")
        assertContains(result.text, "return Error()")
        assertContains(result.text, "check(result.unwrapOr(0) == buf.size)")
        assertContains(result.text, "return RustResult.Ok<Unit, Error>(Unit)")
        assertFalse(result.text.contains("fun <W : Write> W.write("))
    }

    @Test fun serdeJsonPatternsSubpatMatchCompoundShiftScreamingSnakeTriAndNestedMacros() {
        val source =
            """
            const F64_POW10: [f64; 2] = [1.0, 10.0];

            macro_rules! overflow {
                (${'$'}a:ident * 10 + ${'$'}b:ident, ${'$'}c:expr) => {
                    match ${'$'}c {
                        c => ${'$'}a >= c / 10 && (${'$'}a > c / 10 || ${'$'}b > c % 10),
                    }
                };
            }

            macro_rules! partialeq_numeric {
                (${'$'}(${'$'}eq:ident [${'$'}(${'$'}ty:ty)*])*) => {
                    ${'$'}(${'$'}(
                        impl PartialEq<${'$'}ty> for Value {
                            fn eq(&self, other: &${'$'}ty) -> bool {
                                ${'$'}eq(self, *other as _)
                            }
                        }
                    )*)*
                }
            }

            partialeq_numeric! {
                eq_i64[i32 i64]
                eq_bool[bool]
            }

            pub fn parse_digits(next: u8, fp_mant: u64, shift: i32) -> Result<u64, Error> {
                let mut mant = fp_mant;
                mant >>= shift;
                mant <<= shift;
                debug_assert!(shift < 64, "shift overflow");
                let scale = F64_POW10[0];
                let limit = u64::MAX;
                match next {
                    b'0' => Ok(0),
                    c @ b'1'..=b'9' => {
                        let digit = (c - b'0') as u64;
                        if overflow!(mant * 10 + digit, u64::MAX) {
                            return Err(Error);
                        }
                        Ok(mant + digit + (scale as u64) + (limit & 0))
                    }
                    other => Ok(other as u64),
                }
            }

            pub fn read_step(self_peek: Result<Option<u8>, Error>) -> Result<u8, Error> {
                match tri!(self_peek) {
                    Some(b' ' | b'\n' | b'\t' | b'\r') => Ok(0),
                    Some(other) => Ok(other),
                    None => Ok(0),
                }
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        assertContains(result.text, "public fun Value.eq(other: Int): Boolean")
        assertContains(result.text, "public fun Value.eq(other: Long): Boolean")
        assertContains(result.text, "public fun Value.eq(other: Boolean): Boolean")
        assertContains(result.text, "mant = mant shr shift")
        assertContains(result.text, "mant = mant shl shift")
        assertContains(result.text, "check(shift < 64) { \"shift overflow\" }")
        assertContains(result.text, "val scale = F64_POW10[0]")
        assertContains(result.text, "val limit = ULong.MAX_VALUE")
        assertContains(result.text, "in 49u.toUByte()..57u.toUByte() ->")
        assertContains(result.text, "val c = next")
        assertContains(result.text, "val other = next")
        assertContains(result.text, "val matchVal = when (val tryResult = selfPeek) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err<UByte, Error>(tryResult.errValue()) }")
        assertContains(result.text, "matchVal != null && (matchVal == 32u.toUByte() || matchVal == 10u.toUByte() || matchVal == 9u.toUByte() || matchVal == 13u.toUByte()) -> Result.Ok<UByte, Error>(0u.toUByte())")
    }

    @Test fun cliRichOptionsSupportRecursiveBatchStdoutDryRunForceSkipAndHeaderOverrides() {
        val helpRun = TestFilesHarness("pub const X: u32 = 1;")
        helpRun.run("--help")
        assertEquals(emptyList(), helpRun.reads)
        assertContains(helpRun.messages.single(), "Usage:")

        val versionRun = TestFilesHarness("pub const X: u32 = 1;")
        versionRun.run("--version")
        assertEquals(emptyList(), versionRun.reads)
        assertContains(versionRun.messages.single(), "rust-kotlin 0.1.0")

        val stdoutRun =
            TestFilesHarness(
                source = "use serde_core::de::Visitor;\npub fn ping() -> i32 { 7 }",
                rustKotlinProperties = parseRustKotlinProperties("crate.serde_core=io.github.kotlinmania.serdecore"),
            )
        stdoutRun.run(
            "--stdout",
            "-p",
            "io.github.kotlinmania.demo",
            "/repo/tests/suite/ping_case.rs",
        )
        assertEquals(emptyMap(), stdoutRun.writes)
        val stdoutKt = stdoutRun.messages.single()
        assertContains(stdoutKt, "// port-lint: tests tests/suite/ping_case.rs")
        assertContains(stdoutKt, "package io.github.kotlinmania.demo")
        assertContains(stdoutKt, "import io.github.kotlinmania.serdecore.de.Visitor")
        assertContains(stdoutKt, "public fun ping(): Int")

        val noPortLintRun = TestFilesHarness("pub fn quiet_fn() -> bool { true }")
        noPortLintRun.run("translate", "-o", "dir/QuietCase.kt", "-q", "dir/quiet_case.rs")
        assertEquals(setOf("dir/QuietCase.kt"), noPortLintRun.writes.keys)
        assertEquals(emptyList(), noPortLintRun.messages)
        assertFalse(noPortLintRun.writes.getValue("dir/QuietCase.kt").contains("// port-lint:"))

        val dryRun = TestFilesHarness("pub fn check_dry() -> u8 { 1 }")
        dryRun.run("translate", "--dry-run", "sub/check_dry.rs")
        assertEquals(emptyMap(), dryRun.writes)
        assertContains(dryRun.messages.single(), "dry-run: sub/check_dry.rs -> sub/CheckDry.kt")

        val batchFiles =
            TestFilesHarness(
                source = "pub fn entry() -> i32 { 1 }",
                extraFiles =
                    mapOf(
                        "crate/src/top_level.rs" to "pub fn top() -> i32 { 1 }",
                        "crate/src/private/inner_mod.rs" to "pub fn inner() -> i32 { 2 }",
                    ),
                existingOutputContents =
                    mapOf(
                        "out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/toplevel/TopLevel.kt" to
                            "// rust-kotlin: manual\npackage io.github.kotlinmania.sample.toplevel\n",
                    ),
                directories =
                    mapOf(
                        "crate/src" to
                            listOf(
                                "crate/src/top_level.rs",
                                "crate/src/private/inner_mod.rs",
                            ),
                    ),
            )
        batchFiles.run(
            "translate",
            "-r",
            "-o",
            "out/src/common/commonMain/kotlin/io/github/kotlinmania/sample",
            "crate/src",
        )
        assertEquals(
            setOf("out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/priv/innermod/InnerMod.kt"),
            batchFiles.writes.keys,
        )
        val innerKt = batchFiles.writes.getValue("out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/priv/innermod/InnerMod.kt")
        assertContains(innerKt, "// port-lint: source private/inner_mod.rs")
        assertContains(innerKt, "package io.github.kotlinmania.sample.priv.innermod")

        val forceRun =
            TestFilesHarness(
                source = "pub fn replace_me() -> i32 { 9 }",
                existingOutputs = setOf("Existing.kt"),
            )
        forceRun.run("translate", "-f", "-o", "Existing.kt", "existing.rs")
        assertEquals(setOf("Existing.kt"), forceRun.forcedWrites.keys)
    }

    @Test fun phaseFourRegressionCoversUntilLoopsWhenGuardsForwardDeserializeLocalItemsCompanionAndDeduplication() {
        val source =
            """
            use alloc::string::String;
            use core::fmt::Display;
            use core::result::Result;

            pub struct Config {
                pub limit: usize,
            }

            impl Default for Config {
                fn default() -> Self {
                    Config { limit: 16 }
                }
            }

            impl From<Vec<u8>> for Config {
                fn from(bytes: Vec<u8>) -> Self {
                    Config { limit: bytes.len() }
                }
            }

            impl From<Vec<String>> for Config {
                fn from(items: Vec<String>) -> Self {
                    Config { limit: items.len() }
                }
            }

            impl<T> SeqSpec for ExternalSeq<T> {
                type ItemSlot = Vec<T>;
            }

            impl<'de> Deserializer<'de> for ExternalDe {
                type Error = DeError;

                forward_to_deserialize_any! {
                    bool i8 byte_buf unit_struct tuple tuple_struct struct enum ignored_any
                }
            }

            impl<'de> Deserializer<'de> for &'de ExternalDe {
                type Error = DeError;

                forward_to_deserialize_any! {
                    bool i8
                }
            }

            pub fn evaluate_cases(pair: (Option<i32>, Option<i32>), code: u8) -> i32 {
                #[cfg(target_pointer_width = "64")]
                type WordChunk = u64;
                #[cfg(target_pointer_width = "32")]
                type WordChunk = u32;
                const STEP_SIZE: usize = 8;
                struct LocalHelper;
                impl LocalHelper {
                    fn seed() -> i32 {
                        1
                    }
                }
                fn local_step(v: i32) -> i32 {
                    v + 1
                }

                let tail_range = 3..;
                let mut total = code as i32 + (code - 1) as i32 + (-1 as i64) as i32;
                for _ in 0..4 {
                    for _ in 0..2 {
                        total += local_step(STEP_SIZE as i32);
                    }
                }
                let bonus = match code {
                    b'0' => 0,
                    b'1'..=b'9' => {
                        total += 1;
                        2
                    }
                    0xFF => return -1,
                    _ => (code & 0b0001_1111 | 0b1100_0000) as i32,
                };
                match pair {
                    (Some(a), Some(b)) if a == b => a + b + bonus + tail_range.start,
                    (Some(n), None) => n + total,
                    _ => total,
                }
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        val kt = result.text

        assertFalse(kt.contains("import alloc.string.String"))
        assertFalse(kt.contains("import core.result.Result"))
        assertFalse(kt.contains("import core.fmt.Display"))

        assertContains(kt, "public typealias ItemSlot<T> = Vec<T, Global>")
        assertContains(kt, "public typealias WordChunk = ULong")
        assertFalse(kt.contains("typealias WordChunk = UInt"))

        assertContains(kt, "public companion object")
        assertContains(kt, "public fun default(): Config")
        assertEquals(1, Regex("fun from\\(").findAll(kt).count())

        assertContains(kt, "public fun <V : Visitor> ExternalDe.deserializeBool(visitor: V): Result<Any?, DeError>")
        assertContains(kt, "public fun <V : Visitor> ExternalDe.deserializeI8(visitor: V): Result<Any?, DeError>")
        assertContains(kt, "public fun <V : Visitor> ExternalDe.deserializeByteBuf(visitor: V): Result<Any?, DeError>")
        assertContains(kt, "public fun <V : Visitor> ExternalDe.deserializeUnitStruct(name: String, visitor: V): Result<Any?, DeError>")
        assertContains(kt, "public fun <V : Visitor> ExternalDe.deserializeTuple(len: Int, visitor: V): Result<Any?, DeError>")
        assertContains(
            kt,
            "public fun <V : Visitor> ExternalDe.deserializeTupleStruct(name: String, len: Int, visitor: V): Result<Any?, DeError>",
        )
        assertContains(
            kt,
            "public fun <V : Visitor> ExternalDe.deserializeStruct(name: String, fields: List<String>, visitor: V): Result<Any?, DeError>",
        )
        assertContains(
            kt,
            "public fun <V : Visitor> ExternalDe.deserializeEnum(name: String, variants: List<String>, visitor: V): Result<Any?, DeError>",
        )
        assertContains(kt, "public fun <V : Visitor> ExternalDe.deserializeIgnoredAny(visitor: V): Result<Any?, DeError>")
        assertEquals(1, Regex("ExternalDe\\.deserializeBool\\(").findAll(kt).count())

        assertContains(kt, "val STEP_SIZE: Int = 8")
        assertContains(kt, "open class LocalHelper")
        assertFalse(kt.contains("public open class LocalHelper"))
        assertContains(kt, "fun localStep(v: Int): Int")
        assertFalse(kt.contains("public fun localStep"))

        assertContains(kt, "val tailRange = 3 until Int.MAX_VALUE")
        assertContains(kt, "code.toInt() + (code - 1u.toUByte()).toUByte().toInt()")
        assertContains(kt, "for (unused in 0 until 4)")
        assertContains(kt, "for (unused1 in 0 until 2)")
        assertContains(kt, "48u.toUByte() -> {\n")
        assertContains(kt, "in 49u.toUByte()..57u.toUByte() -> {")
        assertContains(kt, "0xFFu.toUByte() -> {\n")
        assertContains(kt, "return -1")
        assertContains(kt, "0x1F")
        assertContains(kt, "0xC0")
        assertFalse(kt.contains("0b0001"))
        assertFalse(kt.contains("-> run {"))
        assertContains(kt, "when {")
        assertContains(kt, "pair.first != null && pair.second != null && pair.first == pair.second ->")
        assertFalse(kt.contains(" if "))
        assertFalse(kt.contains("..<"))
    }

    @Test fun splitModuleRootsSplitsImplementationModAndSkipsPureContainersWithoutPortLintOrModKt() {
        val files =
            mapOf(
                "tmp/windows-sys/src/lib.rs" to
                    """
                    pub mod Win32;
                    """.trimIndent(),
                "tmp/windows-sys/src/Win32/mod.rs" to
                    """
                    pub mod Foundation;
                    pub mod System;
                    """.trimIndent(),
                "tmp/windows-sys/src/Win32/Foundation/mod.rs" to
                    """
                    pub type BOOL = i32;
                    pub type HANDLE = *mut core::ffi::c_void;
                    pub const INVALID_HANDLE_VALUE: HANDLE = -1isize as _;
                    #[repr(C)]
                    pub struct FILETIME {
                        pub dwLowDateTime: u32,
                        pub dwHighDateTime: u32,
                    }
                    windows_link::link!("kernel32.dll" "system" fn CloseHandle(hobject : HANDLE) -> BOOL);
                    """.trimIndent(),
                "tmp/windows-sys/src/Win32/System/Console.rs" to
                    """
                    pub const STD_OUTPUT_HANDLE: u32 = 4294967285u32;
                    windows_link::link!("kernel32.dll" "system" fn GetStdHandle(nstdhandle : u32) -> super::super::Foundation::HANDLE);
                    """.trimIndent(),
            )
        val written =
            runSplitCrateCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        "-p",
                        "io.github.kotlinmania.windowssys",
                        "-o",
                        "proj/src/common/commonMain/kotlin/io/github/kotlinmania/windowssys",
                        "tmp/windows-sys/src",
                    ),
                sources = files,
                dirRoot = "tmp/windows-sys/src",
                useCrateMetadata = true,
                rustKotlinProperties = RustKotlinProperties(rawAbi = true),
            )

        assertFalse(written.keys.any { it.endsWith("/Lib.kt") || it.endsWith("/Mod.kt") })
        assertFalse(written.keys.any { it.contains("/win32/Mod") })

        val foundationTypes = written["proj/src/common/commonMain/kotlin/io/github/kotlinmania/windowssys/win32/foundation/FoundationTypes.kt"]
        val foundationStructs = written["proj/src/common/commonMain/kotlin/io/github/kotlinmania/windowssys/win32/foundation/FoundationStructs.kt"]
        val foundationConsts = written["proj/src/common/commonMain/kotlin/io/github/kotlinmania/windowssys/win32/foundation/FoundationConstants.kt"]
        val foundationFns = written["proj/src/common/commonMain/kotlin/io/github/kotlinmania/windowssys/win32/foundation/FoundationFunctions.kt"]
        val consoleKt = written["proj/src/common/commonMain/kotlin/io/github/kotlinmania/windowssys/win32/system/console/Console.kt"]

        assertTrue(foundationTypes != null && !foundationTypes.contains("port-lint"))
        assertTrue(foundationStructs != null && !foundationStructs.contains("port-lint"))
        assertTrue(foundationConsts != null && !foundationConsts.contains("port-lint"))
        assertTrue(foundationFns != null && !foundationFns.contains("port-lint"))
        assertContains(foundationStructs, "public data class FILETIME(")
        assertContains(foundationFns, "public expect fun CloseHandle(")
        assertTrue(consoleKt != null)
        assertContains(consoleKt, "package io.github.kotlinmania.windowssys.win32.system.console")
        assertContains(consoleKt, "public expect fun GetStdHandle(")

        assertTrue("proj/src/native/interop/cinterop/Win32Foundation.def" in written)
        assertTrue("proj/src/native/nativeMain/kotlin/io/github/kotlinmania/windowssys/win32/foundation/FoundationNativeActuals.kt" in written)
        assertTrue("proj/src/jvm/jvmMain/kotlin/io/github/kotlinmania/windowssys/win32/foundation/FoundationJvmActuals.kt" in written)
        assertTrue("proj/src/jvm/jvmMain/c/windowssys_win32_foundation_jni.c" in written)
        assertTrue("proj/src/android/jvm/androidMain/kotlin/io/github/kotlinmania/windowssys/win32/foundation/FoundationAndroidActuals.kt" in written)
        assertTrue("proj/src/js/jsMain/kotlin/io/github/kotlinmania/windowssys/win32/foundation/FoundationJsActuals.kt" in written)
        assertTrue("proj/src/js/node-windowssys/src/windowssys_win32_foundation_bindings.cpp" in written)
        assertTrue("proj/src/js/node-windowssys/dist/package.json" in written)
        assertTrue("proj/src/js/node-windowssys/dist/binding.gyp" in written)
        assertTrue("proj/src/js/node-windowssys/dist/index.js" in written)
        assertTrue("proj/src/js/wasm/wasmJsMain/kotlin/io/github/kotlinmania/windowssys/win32/foundation/FoundationWasmJsActuals.kt" in written)
        assertTrue("proj/src/js/wasm/wasmWasiMain/kotlin/io/github/kotlinmania/windowssys/win32/foundation/FoundationWasmWasiActuals.kt" in written)
    }

    @Test fun splitModuleRootsCrateModuleUsePathsImportFromTheDeclaringSubpackage() {
        val sources =
            listOf(
                "lib.rs" to "pub mod cpu;\npub mod op;\npub mod shape;\npub mod tensor;\n",
                "op.rs" to "pub enum Op { Neg }\npub struct BackpropOp(Option<Op>);\n",
                "shape.rs" to "pub trait Dim {}\npub struct Shape(Vec<usize>);\n",
                "cpu/mod.rs" to "pub mod kernels;\n",
                "cpu/kernels.rs" to "pub trait VecOps {}\n",
                "tensor.rs" to
                    """
                    use crate::cpu::kernels::VecOps;
                    use crate::op::{BackpropOp, Op};
                    use crate::shape::Dim;
                    pub struct Tensor { op: BackpropOp }
                    pub fn apply<D: Dim, V: VecOps>(op: Op, dim: D, ops: V) {}
                    """.trimIndent(),
            )
        val meta = buildCrateRawAbiMetadataFromSources(sources = sources, splitModuleRoots = true)
        val tensorKt =
            renderSingleKotlinFile(
                sources.last().second,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.demo.tensor",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.demo",
                    portLintDirective = "none",
                    crateFlatFileModules = listOf("op", "shape", "tensor"),
                    crateSymbolSubpackages = meta.symbolSubpackages,
                ),
            ).text
        assertContains(tensorKt, "import io.github.kotlinmania.demo.op.Op\n")
        assertContains(tensorKt, "import io.github.kotlinmania.demo.op.BackpropOp\n")
        assertContains(tensorKt, "import io.github.kotlinmania.demo.shape.Dim\n")
        assertContains(tensorKt, "import io.github.kotlinmania.demo.cpu.kernels.VecOps\n")
        assertFalse(tensorKt.contains("import io.github.kotlinmania.demo.Op\n"), tensorKt)
    }

    @Test fun explicitStdResultIsQualifiedWhenTheFileDeclaresItsOwnResult() {
        val source =
            """
            #[derive(Debug)]
            pub enum Error { Msg(String) }
            pub type Result<T> = std::result::Result<T, Error>;
            """.trimIndent()
        fun header(crateNamespaces: Map<String, String>) =
            FileHeaderContext(
                packageName = "io.github.kotlinmania.demo.error",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.demo",
                portLintDirective = "none",
                crateNamespaces = crateNamespaces,
            )
        val stdlibKt = renderSingleKotlinFile(source, header(emptyMap())).text
        assertContains(stdlibKt, "typealias Result<T> = io.github.kotlinmania.rustlang.core.result.Result<T, Error>")
        val taggedKt = renderSingleKotlinFile(source, header(mapOf("core" to "org.rustlang.core"))).text
        assertContains(taggedKt, "typealias Result<T> = org.rustlang.core.result.Result<T, Error>")
    }

    @Test fun forceOverwriteSkipsManualProtectedKotlinFile() {
        val protectedFirstLine =
            "// rust-kotlin: manual\npackage io.github.kotlinmania.sample\npublic fun kept(): Int = 1\n"
        val protectedSecondLine =
            "// port-lint: source second.rs\n// rust-kotlin: manual\npackage io.github.kotlinmania.sample\npublic fun keptSecond(): Int = 2\n"
        val files =
            TestFilesHarness(
                extraFiles =
                    mapOf(
                        "crate/src/first.rs" to "pub fn first() -> i32 { 10 }",
                        "crate/src/second.rs" to "pub fn second() -> i32 { 20 }",
                        "crate/src/third.rs" to "pub fn third() -> i32 { 30 }",
                    ),
                existingOutputContents =
                    mapOf(
                        "out/first/First.kt" to protectedFirstLine,
                        "out/second/Second.kt" to protectedSecondLine,
                        "out/third/Third.kt" to "package io.github.kotlinmania.sample.third\npublic fun oldThird(): Int = 3\n",
                    ),
                directories =
                    mapOf(
                        "crate/src" to
                            listOf(
                                "crate/src/first.rs",
                                "crate/src/second.rs",
                                "crate/src/third.rs",
                            ),
                    ),
            )
        files.run("translate", "-r", "--force", "-o", "out", "crate/src")
        assertEquals(setOf("out/third/Third.kt"), files.forcedWrites.keys)
        assertFalse("out/first/First.kt" in files.writes)
        assertFalse("out/second/Second.kt" in files.writes)
        assertTrue(files.messages.any { it == "skip manual out/first/First.kt" }, files.messages.toString())
        assertTrue(files.messages.any { it == "skip manual out/second/Second.kt" }, files.messages.toString())
        assertTrue(isManualProtectedContent("# rust-kotlin: manual\nCFLAGS=-O2\n"))
        assertFalse(isManualProtectedContent("package demo\n// port-lint: source foo.rs\n"))
    }

    @Test fun forceOverwriteReplacesUnmarkedExistingFile() {
        val forceRun =
            TestFilesHarness(
                source = "pub fn replace_me() -> i32 { 9 }",
                existingOutputs = setOf("Existing.kt"),
                existingOutputContents = mapOf("Unmarked.kt" to "package sample\npublic fun stale(): Int = 0\n"),
            )
        forceRun.run("translate", "-f", "-o", "Unmarked.kt", "replace_me.rs")
        assertEquals(setOf("Unmarked.kt"), forceRun.forcedWrites.keys)
        val replaced = forceRun.forcedWrites.getValue("Unmarked.kt")
        assertContains(replaced, "public fun replaceMe(): Int")
        assertContains(replaced, "return 9")
    }

    @Test fun splitModuleRootsMergesDuplicateCfgInlineModWithoutExclusiveCreateCollision() {
        val windowsConsoleSource =
            """
            #[cfg(windows)]
            pub mod windows_console {
                pub fn enable_ansi_colors() -> bool { true }
            }

            #[cfg(not(windows))]
            pub mod windows_console {
                pub fn enable_ansi_colors() -> bool { false }
            }

            pub fn enable_ansi_colors() -> bool {
                windows_console::enable_ansi_colors()
            }
            """.trimIndent()
        val openWorldFiles =
            TestFilesHarness(
                extraFiles = mapOf("crate/src/windows.rs" to windowsConsoleSource),
                directories = mapOf("crate/src" to listOf("crate/src/windows.rs")),
            )
        openWorldFiles.run(
            "translate",
            "-r",
            "-p",
            "io.github.kotlinmania.anstylequery",
            "-o",
            "out",
            "crate/src",
        )
        val mergedKey = "out/windows/windowsconsole/WindowsConsole.kt"
        assertTrue(mergedKey in openWorldFiles.writes, "Expected $mergedKey in ${openWorldFiles.writes.keys}")
        assertEquals(1, openWorldFiles.writes.keys.count { it == mergedKey })
        val mergedContent = openWorldFiles.writes.getValue(mergedKey)
        assertEquals(1, Regex("""\bfun enableAnsiColors\b""").findAll(mergedContent).count(), mergedContent)

        val windowsTargeted =
            TestFilesHarness(
                extraFiles = mapOf("crate/src/windows.rs" to windowsConsoleSource),
                directories = mapOf("crate/src" to listOf("crate/src/windows.rs")),
            )
        windowsTargeted.run(
            "translate",
            "-r",
            "--cfg",
            "target_os=windows",
            "--cfg",
            "target_family=windows",
            "-p",
            "io.github.kotlinmania.anstylequery",
            "-o",
            "out",
            "crate/src",
        )
        val targetedContent = windowsTargeted.writes.getValue(mergedKey)
        assertContains(targetedContent, "public fun enableAnsiColors(): Boolean = true")
        assertFalse(targetedContent.contains("false"), targetedContent)

        val disjointMergeSource =
            """
            #[cfg(windows)]
            pub mod inner {
                pub fn win_only() -> i32 { 1 }
            }

            #[cfg(not(windows))]
            pub mod inner {
                pub fn unix_only() -> i32 { 2 }
            }
            """.trimIndent()
        val disjointRun =
            TestFilesHarness(
                extraFiles = mapOf("crate/src/mod_pair.rs" to disjointMergeSource),
                directories = mapOf("crate/src" to listOf("crate/src/mod_pair.rs")),
            )
        disjointRun.run(
            "translate",
            "-r",
            "-p",
            "io.github.kotlinmania.sample",
            "-o",
            "out",
            "crate/src",
        )
        val disjointKt = disjointRun.writes.getValue("out/modpair/inner/Inner.kt")
        assertContains(disjointKt, "public fun winOnly(): Int")
        assertContains(disjointKt, "public fun unixOnly(): Int")
    }

    @Test fun includeMacroPathResolutionAndModifiedUtf8Chunking() {
        assertEquals(
            "tmp/jiff-tzdb/concatenated-zoneinfo.dat",
            resolveIncludeTargetPath("tmp/jiff-tzdb/lib.rs", "concatenated-zoneinfo.dat"),
        )
        assertEquals(
            "/crate/assets/table.bin",
            resolveIncludeTargetPath("/crate/src/sub/mod.rs", "../../assets/table.bin"),
        )
        assertEquals(
            "sub/data.bin",
            resolveIncludeTargetPath("src\\lib.rs", "..\\sub\\data.bin"),
        )
        assertEquals(listOf(""), chunkModifiedUtf8String("", maxBytesPerChunk = 16))
        val pair = "\uD83D\uDE80"
        val repeated = pair.repeat(5)
        val chunks = chunkModifiedUtf8String(repeated, maxBytesPerChunk = 12)
        assertEquals(3, chunks.size)
        assertEquals(repeated, chunks.joinToString(""))
        assertTrue(chunks.all { !it.first().isLowSurrogate() && !it.last().isHighSurrogate() })
    }

    @Test fun transmuteLocalInitializerDoesNotLeakEnclosingReturnType() {
        val source =
            """
            pub struct RawBits {
                pub v: u64,
            }

            pub struct Handle {
                pub id: u64,
            }

            pub fn leak_guard(raw: RawBits) -> &'static str {
                let handle = unsafe { core::mem::transmute(raw) };
                let _ = handle;
                "ok"
            }

            pub fn typed_local(raw: RawBits) -> Handle {
                let handle: Handle = unsafe { core::mem::transmute(raw) };
                handle
            }

            pub fn explicit_return(raw: RawBits) -> Handle {
                return unsafe { core::mem::transmute(raw) };
            }

            pub fn tail_return(raw: RawBits) -> Handle {
                unsafe { core::mem::transmute(raw) }
            }

            pub fn closure_return(raw: RawBits) -> &'static str {
                let conv = |r: RawBits| -> Handle { unsafe { core::mem::transmute(r) } };
                let _h = conv(raw);
                "done"
            }
            """.trimIndent()
        val result =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                ),
            )
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(result.text, "TransmuteLocalInit.kt")
        assertFalse(
            result.text.contains("transmuteWithLayouts<RawBits, String>"),
            "Unannotated local transmute must not inherit enclosing return type String:\n${result.text}",
        )
        assertFalse(
            result.text.contains(", String>("),
            "Unannotated local transmute must not resolve enclosing return type String:\n${result.text}",
        )
        assertContains(result.text, "val handle = transmute(raw)")
        assertContains(result.text, "val handle: Handle = transmuteWithLayouts<RawBits, Handle>(raw")
        assertContains(result.text, "return transmuteWithLayouts<RawBits, Handle>(raw")
        val tailReturnCount = Regex("""transmuteWithLayouts<RawBits, Handle>\(""").findAll(result.text).count()
        assertEquals(4, tailReturnCount, "Expected typed local, return, tail return, and closure return to resolve Handle:\n${result.text}")
        assertContains(
            result.text,
            "transmuteWithLayouts<RawBits, Handle>(r, RawBits.TYPE_LAYOUT, Handle.typeLayout())",
        )
    }

    @Test fun vecRepeatMacroEvaluatesElementOnceEvenWhenCountIsZero() {
        val source =
            """
            pub fn next_value() -> i32 {
                7
            }

            pub fn make_lit_vec() -> Vec<i32> {
                vec![7; 3]
            }

            pub fn make_empty_lit_vec() -> Vec<i32> {
                vec![7; 0]
            }

            pub fn make_call_vec() -> Vec<i32> {
                vec![next_value(); 3]
            }

            pub fn make_zero_call_vec() -> Vec<i32> {
                vec![next_value(); 0]
            }

            pub fn make_comma_vec() -> Vec<i32> {
                vec![next_value(), 3]
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(result.text, "VecRepeat.kt")
        assertContains(result.text, "Vec.fromElem(7, 3, PrimitiveLayouts.I32)")
        assertContains(result.text, "Vec.fromElem(7, 0, PrimitiveLayouts.I32)")
        assertContains(result.text, "Vec.fromElem(nextValue(), 3, PrimitiveLayouts.I32)")
        assertContains(result.text, "Vec.fromElem(nextValue(), 0, PrimitiveLayouts.I32)")
        assertContains(result.text, "Vec.from(listOf(nextValue(), 3), PrimitiveLayouts.I32)")
    }

    @Test fun trailingEofCommentsPreservedOnMainFileAndOmittedFromSplitModCompanions() {
        val source =
            """
            // leading line comment
            pub fn shared_fn() -> i32 {
                1
            }

            pub mod inner {
                pub fn shared_fn() -> i32 {
                    2
                }
            }

            // trailing eof line comment
            /* trailing eof block comment */
            """.trimIndent()
        val result = renderSingleKotlinFile(source, FileHeaderContext(packageName = "io.github.kotlinmania.sample"))
        assertContains(result.text, "// leading line comment")
        assertContains(result.text, "public fun sharedFn(): Int {\n    return 1\n}")
        assertContains(result.text, "// trailing eof line comment")
        assertContains(result.text, "// trailing eof block comment")
        val innerCompanion = result.companionFiles.single { it.relativePath == "inner/Inner.kt" }
        assertContains(innerCompanion.content, "public fun sharedFn(): Int {\n    return 2\n}")
        assertFalse(
            innerCompanion.content.contains("trailing eof line comment"),
            "Split companion must not inherit parent EOF comment:\n${innerCompanion.content}",
        )
        assertFalse(
            innerCompanion.content.contains("trailing eof block comment"),
            "Split companion must not inherit parent EOF block comment:\n${innerCompanion.content}",
        )

        val single = renderSingleKotlinFile("pub fn solo() -> i32 { 1 }\n// solitary eof\n")
        assertContains(single.text, "public fun solo(): Int {\n    return 1\n}\n\n// solitary eof\n")
    }

    @Test fun arrayRepeatEvaluatesSideEffectingOperandOnceAndRespectsConstControl() {
        val source =
            """
            pub struct Item {
                pub id: i32,
            }

            pub fn tick(n: &mut i32) -> i32 {
                *n += 1;
                *n
            }

            pub fn make_item() -> Item {
                Item { id: 1 }
            }

            pub fn repeat_three() -> i32 {
                let mut n = 0;
                let _a = [tick(&mut n); 3];
                n
            }

            pub fn repeat_one() -> i32 {
                let mut n = 0;
                let _a = [tick(&mut n); 1];
                n
            }

            pub fn repeat_zero() -> i32 {
                let mut n = 0;
                let _a = [tick(&mut n); 0];
                n
            }

            pub fn repeat_mutable_generic() -> usize {
                let mut items = [make_item(); 3];
                items.len()
            }

            pub fn repeat_panic_zero() -> [i32; 0] {
                [panic!("boom"); 0]
            }

            pub fn repeat_lit_array() -> [i32; 4] {
                let a: [i32; 4] = [0; 4];
                a
            }

            pub fn repeat_lit_and_const() -> ([i32; 4], [Vec<i32>; 3]) {
                ([0; 4], [const { Vec::new() }; 3])
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(result.text, "RepeatEval.kt")
        assertContains(result.text, "run { val repeatElem0 = tick(localStorage")
        assertContains(result.text, "; IntArray(3) { repeatElem0 } }")
        assertContains(result.text, "run { val repeatElem1 = tick(localStorage")
        assertContains(result.text, "; IntArray(1) { repeatElem1 } }")
        assertContains(result.text, "run { val repeatElem2 = tick(localStorage")
        assertContains(result.text, "; IntArray(0) { repeatElem2 } }")
        assertContains(result.text, "run { val repeatElem3 = makeItem(); MutableList(3) { repeatElem3 } }")
        assertContains(result.text, "error(\"boom\")")
        assertFalse(result.text.contains("repeatElem4"), "Direct diverging repeat must not allocate a repeatElem temp:\n${result.text}")
        assertContains(result.text, "IntArray(4) { 0 }")
        assertContains(result.text, "return Pair(IntArray(4) { 0 }, List(3) { Vec.new<Int>(PrimitiveLayouts.I32) })")
    }

    @Test fun optionEagerUnwrapOrAndMapOrEvaluateFallbackBeforeBranchingWhileElseStaysLazy() {
        val source =
            """
            pub fn fallback() -> i32 {
                panic!("eager panic")
            }

            pub fn bump(n: &mut i32) -> i32 {
                *n += 1;
                *n
            }

            pub fn eager_var_unwrap_or() -> i32 {
                let x = Some(42);
                x.unwrap_or(fallback())
            }

            pub fn eager_some_unwrap_or() -> i32 {
                Some(42).unwrap_or(fallback())
            }

            pub fn lazy_unwrap_or_else(x: Option<i32>) -> i32 {
                x.unwrap_or_else(|| fallback())
            }

            pub fn eager_map_or(opt: Option<i32>, n: &mut i32) -> i32 {
                opt.map_or(bump(&mut n), |v| v + 1)
            }

            pub fn lazy_map_or_else(opt: Option<i32>, n: &mut i32) -> i32 {
                opt.map_or_else(|| bump(&mut n), |v| v + 1)
            }

            pub fn pure_literal_fallbacks(opt: Option<i32>) -> i32 {
                opt.unwrap_or(0) + opt.map_or(10, |v| v + 1)
            }

            pub fn eager_ok_or(opt: Option<i32>, n: &mut i32) -> Result<i32, i32> {
                opt.ok_or(bump(&mut n))
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(result.text, "OptionEager.kt")
        assertContains(result.text, "val x: Int? = 42")
        assertContains(result.text, "run { val optRecv0 = x; val optDefault0 = fallback(); optRecv0 ?: optDefault0 }")
        assertContains(result.text, "run { val optRecv1 = 42; fallback(); optRecv1 }")
        assertContains(result.text, "(x ?: fallback())")
        assertContains(
            result.text,
            "run { val optRecv2 = opt; val optDefault2 = bump(n); if (optRecv2 != null) optRecv2.let({ v -> v + 1 }) else optDefault2 }",
        )
        assertContains(result.text, "(opt?.let({ v -> v + 1 }) ?: bump(n))")
        assertContains(result.text, "(opt ?: 0)")
        assertContains(result.text, "(opt?.let({ v -> v + 1 }) ?: 10)")
        assertContains(result.text, "run { val optRecv3 = opt; val optErr3 = bump(n);")
    }

    @Test fun optionTakeAndFmtWriteRespectReceiverIdentityAndRetainNullableSomeStorage() {
        val negativeTwinsSource =
            """
            pub struct Counter {
                pub value: i32,
            }

            impl Counter {
                pub fn take(&mut self) -> i32 {
                    self.value
                }

                pub fn write_str(&self, _s: &str) -> usize {
                    1
                }

                pub fn write_char(&self, _c: char) -> usize {
                    1
                }

                pub fn pad(&self, _s: &str) -> usize {
                    1
                }
            }

            pub fn call_take(mut counter: Counter) -> i32 {
                counter.take()
            }

            pub fn call_write_named_c(c: &Counter) -> usize {
                c.write_str("hello") + c.write_char('x') + c.pad("y")
            }

            pub fn call_write_named_f(f: &Counter) -> usize {
                f.write_str("hello") + f.write_char('x') + f.pad("y")
            }
            """.trimIndent()
        val negativeResult = renderSingleKotlinFile(negativeTwinsSource)
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(negativeResult.text, "ReceiverIdentityNegative.kt")
        assertContains(negativeResult.text, "return counter.take()")
        assertFalse(negativeResult.text.contains("counter = null"), "Custom Counter.take must not become Option.take:\n${negativeResult.text}")
        assertContains(negativeResult.text, "c.writeStr(\"hello\")")
        assertContains(negativeResult.text, "c.writeChar('x')")
        assertContains(negativeResult.text, "c.pad(\"y\")")
        assertContains(negativeResult.text, "f.writeStr(\"hello\")")
        assertContains(negativeResult.text, "f.writeChar('x')")
        assertContains(negativeResult.text, "f.pad(\"y\")")
        assertFalse(negativeResult.text.contains(".append("), "Custom Counter write_str/write_char/pad must not become .append():\n${negativeResult.text}")

        val positiveSource =
            """
            use std::fmt;

            pub struct Holder {
                pub slot: Option<i32>,
            }

            pub fn fmt_write(f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("ok")?;
                f.write_char('!')?;
                f.pad("done")
            }

            pub fn take_inferred_some() -> Option<i32> {
                let mut x = Some(42);
                let _y = x.take();
                x
            }

            pub fn take_holder_field(h: &mut Holder) -> Option<i32> {
                h.slot.take()
            }
            """.trimIndent()
        val positiveResult = renderSingleKotlinFile(positiveSource)
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(positiveResult.text, "ReceiverIdentityPositive.kt")
        assertContains(positiveResult.text, "f.append(\"ok\")")
        assertContains(positiveResult.text, "f.append('!')")
        assertContains(positiveResult.text, "f.append(\"done\")")
        assertContains(positiveResult.text, "var x: Int? = 42")
        assertContains(positiveResult.text, "x.also { x = null }")
        assertContains(positiveResult.text, "h.slot.also { h.slot = null }")
    }

    @Test fun sliceGetAndGetMutLowerToGetOrNullWithoutHijackingCustomOrMapGet() {
        val source =
            """
            use std::collections::HashMap;

            pub struct Store {
                pub value: i32,
            }

            impl Store {
                pub fn get(&self, _idx: usize) -> i32 {
                    self.value
                }
            }

            pub struct FlagIter<'a> {
                pub flags: &'a [i32],
                pub idx: usize,
            }

            impl<'a> FlagIter<'a> {
                pub fn next_flag(&mut self) -> Option<i32> {
                    while let Some(flag) = self.flags.get(self.idx) {
                        self.idx += 1;
                        return Some(*flag);
                    }
                    None
                }
            }

            pub fn slice_get_copied(xs: &[i32], i: usize) -> Option<i32> {
                xs.get(i).copied()
            }

            pub fn slice_get_mut(xs: &mut [i32], i: usize) -> Option<&mut i32> {
                xs.get_mut(i)
            }

            pub fn array_get(arr: [i32; 4], i: usize) -> Option<&i32> {
                arr.get(i)
            }

            pub fn custom_store_get(store: &Store, idx: usize) -> i32 {
                store.get(idx)
            }

            pub fn map_get(map: &HashMap<String, i32>, k: &str) -> Option<&i32> {
                map.get(k)
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(result.text, "SliceGet.kt")
        assertContains(result.text, "xs.getOrNull(i)")
        assertEquals(2, Regex("""xs\.getOrNull\(i\)""").findAll(result.text).count(), result.text)
        assertContains(result.text, "arr.getOrNull(i)")
        assertContains(result.text, "this.flags.getOrNull(this.idx)")
        assertContains(result.text, "store.get(idx)")
        assertFalse(result.text.contains("store.getOrNull("), "Custom Store.get must not become getOrNull:\n${result.text}")
        assertContains(result.text, "map.get(RustAllocString.from(k))")
        assertFalse(result.text.contains("map.getOrNull("), "HashMap.get must not become getOrNull:\n${result.text}")
    }

    @Test fun usizeMaxSwarDivisionRemainderAndShiftPreserveAllOnesBitmaskSemantics() {
        val source =
            """
            pub const fn splat(b: u8) -> usize {
                (b as usize) * (usize::MAX / 255)
            }

            pub fn swar_ops(divisor: usize, shift: u32) -> (usize, usize, usize, bool) {
                let quotient = usize::MAX / divisor;
                let rem = usize::MAX % 255;
                let shifted = usize::MAX >> shift;
                let within_bounds = divisor < usize::MAX;
                (quotient, rem, shifted, within_bounds)
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(result.text, "UsizeMaxSwar.kt")
        assertContains(result.text, "return (b.toInt()) * ((UInt.MAX_VALUE / 255u).toInt())")
        assertContains(result.text, "(UInt.MAX_VALUE / 255u).toInt()")
        assertContains(result.text, "(UInt.MAX_VALUE / divisor.toUInt()).toInt()")
        assertContains(result.text, "(UInt.MAX_VALUE % 255u).toInt()")
        assertContains(result.text, "(UInt.MAX_VALUE shr shift.toInt()).toInt()")
        assertContains(result.text, "val withinBounds = divisor < Int.MAX_VALUE")
        assertFalse(Regex("""\bInt\.MAX_VALUE\s*/""").containsMatchIn(result.text), "Signed Int.MAX_VALUE division corrupts SWAR lanes:\n${result.text}")

        val defaultReg = RuntimeRuleRegistry.default()
        val overriddenEntries = LinkedHashMap(defaultReg.root.entries)
        for (mapKey in listOf("builtinScalarTypes", "primitiveAndBuiltinTypes")) {
            val origMap = (overriddenEntries[mapKey] as YamlNode.Mapping).entries
            val updated = LinkedHashMap(origMap)
            updated["usize"] = YamlNode.Scalar("Long")
            updated["isize"] = YamlNode.Scalar("Long")
            overriddenEntries[mapKey] = YamlNode.Mapping(updated)
        }
        val prevReg = TranslationSession.activeRuleRegistryOverride
        TranslationSession.activeRuleRegistryOverride =
            RuntimeRuleRegistry(YamlNode.Mapping(overriddenEntries), defaultReg.loadedFileNames)
        val result64 =
            try {
                renderSingleKotlinFile(source)
            } finally {
                TranslationSession.activeRuleRegistryOverride = prevReg
            }
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(result64.text, "UsizeMaxSwar64.kt")
        assertContains(result64.text, "return (b.toLong()) * ((ULong.MAX_VALUE / 255uL).toLong())")
        assertContains(result64.text, "(ULong.MAX_VALUE / 255uL).toLong()")
        assertContains(result64.text, "(ULong.MAX_VALUE / divisor.toULong()).toLong()")
        assertContains(result64.text, "(ULong.MAX_VALUE % 255uL).toLong()")
        assertContains(result64.text, "(ULong.MAX_VALUE shr shift.toInt()).toLong()")
        assertContains(result64.text, "val withinBounds = divisor < Long.MAX_VALUE")
        assertFalse(Regex("""\bLong\.MAX_VALUE\s*/""").containsMatchIn(result64.text), "Signed Long.MAX_VALUE division corrupts SWAR lanes:\n${result64.text}")
    }

    @Test fun unsignedBitwiseNotIntLiteralLowersWithExactUnsignedWidthUnderTypeAliasAndInference() {
        val source =
            """
            type Mask = u16;

            pub struct Finder {
                masks: Box<[Mask; 256]>,
                needle_len: usize,
            }

            impl Finder {
                pub fn find(&self, haystack: &[u8]) -> Option<usize> {
                    let needle_mask: Mask = 1 << (self.needle_len - 1);
                    let mut result = !1;
                    for (i, &byte) in haystack.iter().enumerate() {
                        result |= self.masks[usize::from(byte)];
                        result <<= 1;
                        if (result & needle_mask) == 0 {
                            return Some(i + 1 - self.needle_len);
                        }
                    }
                    None
                }

                pub fn direct_masks(&self) -> (Mask, Mask, u8, u32, u64) {
                    let mut annotated: Mask = !1;
                    annotated |= self.masks[0];
                    let mut inferred = !1;
                    inferred |= self.masks[0];
                    let b: u8 = !1;
                    let w: u32 = !1;
                    let q: u64 = !1;
                    (annotated, inferred, b, w, q)
                }
            }
            """.trimIndent()
        val result = renderSingleKotlinFile(source)
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(result.text, "ShiftOrUnsignedNot.kt")
        assertContains(result.text, "var result = (1u.toUShort()).inv()")
        assertContains(result.text, "var annotated: Mask = (1u.toUShort()).inv()")
        assertContains(result.text, "var inferred = (1u.toUShort()).inv()")
        assertContains(result.text, "val b: UByte = (1u.toUByte()).inv()")
        assertContains(result.text, "val w: UInt = 1u.inv()")
        assertContains(result.text, "val q: ULong = 1uL.inv()")
        assertContains(result.text, "((1u.toUShort()).toUInt() shl (this.needleLen - 1)).toUShort()")
        assertFalse(result.text.contains("(0u.toUShort()).inv()"), "Bitwise !1 must never emit 0u.inv():\n${result.text}")
        assertFalse(result.text.contains("= 1.inv()"), "Unsigned bitwise !1 must not emit signed Int 1.inv():\n${result.text}")
        assertFalse(result.text.contains("= (1).inv()"), "Unsigned bitwise !1 must not emit signed Int (1).inv():\n${result.text}")
    }

    @Test
    fun constGenericArrayLengthDefaultAndCallSiteInference() {
        val source =
            """
            type Block16 = [u8; 16];

            fn optimizer_hide(value: u8) -> u8 {
                value
            }

            fn constant_time_ne_n<const N: usize>(a: &[u8; N], b: &[u8; N]) -> u8 {
                let mut tmp = 0;
                for i in 0..N {
                    tmp |= a[i] ^ b[i];
                }
                optimizer_hide(tmp)
            }

            pub fn constant_time_eq_n<const N: usize>(a: &[u8; N], b: &[u8; N]) -> bool {
                constant_time_ne_n(a, b) == 0
            }

            pub fn constant_time_eq_16(a: &[u8; 16], b: &[u8; 16]) -> bool {
                constant_time_eq_n(a, b)
            }

            pub fn constant_time_eq_32(a: &[u8; 32], b: &[u8; 32]) -> bool {
                constant_time_eq_n(a, b)
            }

            pub fn constant_time_eq_64(a: &[u8; 64], b: &[u8; 64]) -> bool {
                constant_time_eq_n(a, b)
            }

            pub fn eq_outer<const M: usize>(a: &[u8; M], b: &[u8; M]) -> bool {
                constant_time_eq_n(a, b)
            }

            pub fn eq_block(a: &Block16, b: &Block16) -> bool {
                constant_time_eq_n(a, b)
            }

            pub fn eq_literals() -> bool {
                let lhs = [3u8; 20];
                let rhs = [7u8; 20];
                constant_time_eq_n(&lhs, &rhs) && constant_time_eq_n(&[1u8, 2u8, 3u8, 4u8], &[1u8, 2u8, 3u8, 4u8])
            }
            """.trimIndent()

        val result = renderSingleKotlinFile(source)
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(result.text, "ConstantTimeEqN.kt")
        assertContains(result.text, "fun constantTimeNeN(a: UByteArray, b: UByteArray, n: Int = a.size): UByte")
        assertContains(result.text, "public fun constantTimeEqN(a: UByteArray, b: UByteArray, n: Int = a.size): Boolean")
        assertContains(result.text, "constantTimeNeN(a, b, n) == 0u.toUByte()")
        assertContains(result.text, "return constantTimeEqN(a, b, 16)")
        assertContains(result.text, "return constantTimeEqN(a, b, 32)")
        assertContains(result.text, "return constantTimeEqN(a, b, 64)")
        assertContains(result.text, "public fun eqOuter(a: UByteArray, b: UByteArray, m: Int = a.size): Boolean")
        assertContains(result.text, "return constantTimeEqN(a, b, m)")
        assertContains(result.text, "constantTimeEqN(lhs, rhs, 20)")
        assertContains(result.text, ", 4)")
        assertFalse(result.text.contains("n: Int = 0"), "Array-length const N must default to a.size, not 0:\n${result.text}")

        val chunks =
            translateModuleRootIntoFocusedChunks(
                source = source,
                modulePascalName = "ConstantTimeEq",
                headerContext =
                    FileHeaderContext(
                        portLintSourcePath = null,
                        packageName = "io.github.kotlinmania.constanttimeeq",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.constanttimeeq",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                        portLintDirective = "none",
                    ),
            )
        val fnChunk = chunks.first { it.fileName == "ConstantTimeEqFunctions.kt" }.text
        assertContains(fnChunk, "public fun constantTimeEqN(a: UByteArray, b: UByteArray, n: Int = a.size): Boolean")
        assertContains(fnChunk, "return constantTimeEqN(a, b, 16)")
        assertContains(fnChunk, "return constantTimeEqN(a, b, 32)")
        assertContains(fnChunk, "return constantTimeEqN(a, b, 64)")
    }

    @Test
    fun unusedUnderscoreLocalBindingsPreserveSideEffectsAndTryPropagation() {
        val source =
            """
            pub struct WavReader {
                pub pos: u32,
            }

            impl WavReader {
                pub fn read_le_u16(&mut self) -> Result<u16, i32> {
                    self.pos += 2;
                    Ok(0)
                }

                pub fn read_le_u32(&mut self) -> Result<u32, i32> {
                    self.pos += 4;
                    Ok(4)
                }

                pub fn consume_fact(&mut self) -> u32 {
                    self.pos += 4;
                    self.pos
                }
            }

            pub struct WavWriter {
                pub finalized: bool,
                pub updates: u32,
            }

            impl WavWriter {
                pub fn update_header(&mut self) -> Result<(), i32> {
                    self.updates += 1;
                    Ok(())
                }

                pub fn finish_if_needed(&mut self) {
                    if !self.finalized {
                        let _r = self.update_header();
                    }
                }
            }

            pub fn parse_wave_header(reader: &mut WavReader) -> Result<u32, i32> {
                let _samples_per_channel = reader.consume_fact();
                let _cb_size = try!(reader.read_le_u16());
                let _channel_mask = reader.read_le_u32()?;
                let _pure_lit = 42;
                let _pure_fn = |x: i32| x + 1;
                let _used_val = reader.consume_fact();
                Ok(_used_val)
            }
            """.trimIndent()

        val batchHeader =
            FileHeaderContext(
                portLintSourcePath = "src/read.rs",
                packageName = "io.github.kotlinmania.hound",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.hound",
                crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                isBatchCrateOutput = true,
            )
        val batchOut = renderSingleKotlinFile(source, batchHeader).text
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(batchOut, "HoundRead.kt")
        assertContains(batchOut, "this.updateHeader()")
        assertContains(batchOut, "reader.consumeFact()")
        assertContains(batchOut, "reader.readLeU16()")
        assertContains(batchOut, "reader.readLeU32()")
        assertContains(batchOut, "val usedVal = reader.consumeFact()")
        assertFalse(batchOut.contains("samplesPerChannel"), "Unused _samples_per_channel binding must not declare unused val:\n$batchOut")
        assertFalse(batchOut.contains("cbSize"), "Unused _cb_size binding must not declare unused val:\n$batchOut")
        assertFalse(batchOut.contains("channelMask"), "Unused _channel_mask binding must not declare unused val:\n$batchOut")
        assertFalse(batchOut.contains("pureLit"), "Pure _pure_lit must be elided:\n$batchOut")
        assertFalse(batchOut.contains("pureFn"), "Pure _pure_fn closure must be elided:\n$batchOut")
    }
}
