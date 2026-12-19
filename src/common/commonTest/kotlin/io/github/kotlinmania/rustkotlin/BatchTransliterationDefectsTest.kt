package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.files.writeString
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.github.kotlinmania.io.files.Path as KmPath

class BatchTransliterationDefectsTest {
    private fun deleteTree(target: KmPath) {
        val meta = SystemFileSystem.metadataOrNull(target) ?: return
        if (meta.isDirectory) {
            for (child in SystemFileSystem.list(target)) {
                deleteTree(child)
            }
        }
        SystemFileSystem.delete(target, mustExist = false)
    }

    @Test
    fun rustdocIncludeBytesAndPackagedCrateRootFallbackResolveRelativePaths() {
        val scratchRoot = KmPath("build/tmp-batch-defects-doc-include-test")
        deleteTree(scratchRoot)
        try {
            val glyphCrateDir = KmPath(scratchRoot, "ab_glyph/glyph")
            val glyphSrcDir = KmPath(glyphCrateDir, "src")
            val fontsDir = KmPath(scratchRoot, "ab_glyph/dev/fonts")
            SystemFileSystem.createDirectories(glyphSrcDir, mustCreate = true)
            SystemFileSystem.createDirectories(fontsDir, mustCreate = true)
            SystemFileSystem.writeString(
                KmPath(glyphCrateDir, "Cargo.toml"),
                """
                [package]
                name = "ab_glyph"
                version = "0.2.29"
                """.trimIndent() + "\n",
            )
            SystemFileSystem.writeString(KmPath(fontsDir, "OpenSans.ttf"), "TTFDATA")
            val fontRsPath = KmPath(glyphSrcDir, "font.rs")
            val fontRs =
                """
                /// Example loading font bytes:
                /// ```
                /// let font_bytes = include_bytes!("../../dev/fonts/OpenSans.ttf");
                /// assert_eq!(font_bytes.len(), 7);
                /// ```
                pub trait Font {
                    fn units_per_em(&self) -> Option<f32>;
                }
                """.trimIndent()
            SystemFileSystem.writeString(fontRsPath, fontRs)

            val rendered =
                renderSingleKotlinFile(
                    fontRs,
                    FileHeaderContext(
                        sourceFilePath = fontRsPath.toString(),
                        packageName = "io.github.kotlinmania.glyph.font",
                        projectNamespace = "io.github.kotlinmania.glyph",
                        portLintDirective = "none",
                    ),
                ).text
            assertContains(rendered, "Base64.decode(\"VFRGREFUQQ==\")")
            assertContains(rendered, "public interface Font")
            ZeroUnderscoreIdentifierValidator.requireZeroViolations(rendered, "Font.kt")

            val packagedCrateDir = KmPath(scratchRoot, "tmp/packaged_subcrate")
            val packagedTestsDir = KmPath(packagedCrateDir, "tests")
            SystemFileSystem.createDirectories(packagedTestsDir, mustCreate = true)
            SystemFileSystem.writeString(
                KmPath(packagedCrateDir, "Cargo.toml"),
                """
                [package]
                name = "packaged-subcrate"
                version = "1.2.3"
                """.trimIndent() + "\n",
            )
            val testRsPath = KmPath(packagedTestsDir, "check_manifest.rs")
            val packagedKt =
                renderSingleKotlinFile(
                    """
                    pub fn manifest_text() -> &'static str {
                        include_str!("../../Cargo.toml")
                    }
                    """.trimIndent(),
                    FileHeaderContext(
                        sourceFilePath = testRsPath.toString(),
                        packageName = "io.github.kotlinmania.packaged",
                        portLintDirective = "none",
                    ),
                ).text
            assertContains(packagedKt, "packaged-subcrate")

            val missingCtxErr =
                assertFailsWith<IllegalStateException> {
                    renderSingleKotlinFile("""pub const RAW: &str = include_str!("missing.txt");""")
                }
            assertContains(missingCtxErr.message.orEmpty(), "requires FileHeaderContext.sourceFilePath")

            val missingFileErr =
                assertFailsWith<IllegalArgumentException> {
                    renderSingleKotlinFile(
                        """pub const RAW: &str = include_str!("nonexistent_asset.txt");""",
                        FileHeaderContext(
                            sourceFilePath = fontRsPath.toString(),
                            portLintDirective = "none",
                        ),
                    )
                }
            assertContains(missingFileErr.message.orEmpty(), "include_str! target file not found")
        } finally {
            deleteTree(scratchRoot)
        }
    }

    @Test
    fun nestedConcatEnvIncludeMacrosAndCargoMetadataEnvEvaluateDeterministically() {
        val scratchRoot = KmPath("build/tmp-batch-defects-env-include-test")
        deleteTree(scratchRoot)
        try {
            val crateDir = KmPath(scratchRoot, "tmp/assert_cmd")
            val srcDir = KmPath(crateDir, "src")
            val assetsDir = KmPath(crateDir, "assets")
            SystemFileSystem.createDirectories(srcDir, mustCreate = true)
            SystemFileSystem.createDirectories(assetsDir, mustCreate = true)
            SystemFileSystem.writeString(
                KmPath(crateDir, "Cargo.toml"),
                """
                [package]
                name = "assert-cmd"
                version = "2.0.16"
                description = "Test CLI applications"
                """.trimIndent() + "\n",
            )
            SystemFileSystem.writeString(KmPath(assetsDir, "banner.txt"), "banner-ok")
            val cargoRsPath = KmPath(srcDir, "cargo.rs")
            val rustSource =
                """
                const CURRENT_TARGET: &str = include_str!(concat!(env!("OUT_DIR"), "/current_target.txt"));
                const STDLIB_SYMBOLS: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/stdlib-symbols.bin"));
                const BANNER: &str = include_str!(concat!(env!("CARGO_MANIFEST_DIR"), "/assets/banner.txt"));

                pub fn pkg_meta() -> (&'static str, &'static str, Option<&'static str>, Option<&'static str>) {
                    (
                        env!("CARGO_PKG_VERSION"),
                        env!("CARGO_CRATE_NAME"),
                        option_env!("CARGO_PKG_NAME"),
                        option_env!("UNSET_BUILD_SCRIPT_VAR"),
                    )
                }
                """.trimIndent()
            SystemFileSystem.writeString(cargoRsPath, rustSource)

            val kt =
                renderSingleKotlinFile(
                    rustSource,
                    FileHeaderContext(
                        sourceFilePath = cargoRsPath.toString(),
                        packageName = "io.github.kotlinmania.assertcmd.cargo",
                        projectNamespace = "io.github.kotlinmania.assertcmd",
                        portLintDirective = "none",
                    ),
                ).text
            assertContains(kt, "public val CURRENT_TARGET: String = \"\"")
            assertContains(kt, "public val STDLIB_SYMBOLS: SliceRef<UByte> = SliceRef.empty(PrimitiveLayouts.U8)")
            assertContains(kt, "public val BANNER: String = \"banner-ok\"")
            assertContains(kt, "\"2.0.16\"")
            assertContains(kt, "\"assert_cmd\"")
            assertContains(kt, "\"assert-cmd\"")
            assertContains(kt, "null")
            ZeroUnderscoreIdentifierValidator.requireZeroViolations(kt, "Cargo.kt")
        } finally {
            deleteTree(scratchRoot)
        }
    }

    @Test
    fun rust2015TryMacroAndAnonymousTraitMethodParametersNormalizeCleanly() {
        val houndSource =
            """
            #[derive(Clone, Copy, Debug, PartialEq, Eq)]
            pub enum SampleFormat {
                Float,
                Int,
            }

            pub trait Sample: Sized {
                fn write<W>(self, writer: &mut W, bits: u16) -> Result<(), i32>;
                fn read<R>(reader: &mut R, SampleFormat, bytes: u16, bits: u16) -> Result<Self, i32>;
            }

            pub fn read_wave_header(step: Result<usize, i32>, next: Result<usize, i32>) -> Result<usize, i32> {
                let first = try!(step);
                let second = std::try!(next,);
                let raw_tok = stringify!(try!(untouched));
                let _ = raw_tok;
                Ok(first + second)
            }
            """.trimIndent()

        val kt =
            renderSingleKotlinFile(
                houndSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.hound",
                    projectNamespace = "io.github.kotlinmania.hound",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text
        assertContains(kt, "public fun <R> read(")
        assertContains(kt, "arg1: SampleFormat")
        assertContains(kt, "bytes: UShort")
        assertContains(kt, "bits: UShort")
        assertFalse(kt.contains("try!("), "Expected Rust 2015 try!(...) outside stringify! to lower cleanly:\n$kt")
        assertTrue(kt.contains("val rawTok = \"try ! (untouched)\"") || kt.contains("val rawTok = \"try!(untouched)\""))
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(kt, "Hound.kt")
    }

    @Test
    fun matchGuardSmartCastAndUnionPointerFieldCastsWritebackAndAssocTypeCycles() {
        val codexGuardSource =
            """
            pub struct HistoryState {
                pub history_cursor: Option<isize>,
            }

            impl HistoryState {
                pub fn advance(&self, total_entries: usize) -> Option<isize> {
                    match self.history_cursor {
                        None => None,
                        Some(idx) if (idx as usize) + 1 >= total_entries => None,
                        Some(idx) => Some(idx + 1),
                    }
                }
            }
            """.trimIndent()

        val codexKt =
            renderSingleKotlinFile(
                codexGuardSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.codex",
                    projectNamespace = "io.github.kotlinmania.codex",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text
        assertContains(codexKt, "+ 1u >= totalEntries")
        assertFalse(codexKt.contains("Cannot expose an address"))
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(codexKt, "HistoryState.kt")

        val pyportSource =
            """
            pub type PY_INT32_T = i32;
            pub type Py_ssize_t = ::libc::ssize_t;
            """.trimIndent()
        val objectSource =
            """
            use crate::pyport::Py_ssize_t;

            #[repr(C)]
            pub union PyObjectObRefcnt {
                pub ob_refcnt: Py_ssize_t,
                pub ob_overflow: u32,
            }

            #[repr(C)]
            pub struct PyObject {
                pub ob_refcnt: PyObjectObRefcnt,
            }
            """.trimIndent()
        val refcountSource =
            """
            use crate::object::PyObject;
            use crate::pyport::PY_INT32_T;
            use core::ffi::c_int;

            pub unsafe fn py_is_immortal(op: *mut PyObject) -> c_int {
                (((*op).ob_refcnt.ob_refcnt as PY_INT32_T) < 0) as c_int
            }

            pub unsafe fn py_incref_direct(op: *mut PyObject) {
                if ((*op).ob_refcnt.ob_refcnt) < 0 {
                    return;
                }
                (*op).ob_refcnt.ob_refcnt += 1;
                (*op).ob_refcnt.ob_refcnt = 1;
            }
            """.trimIndent()

        val crateMeta =
            buildCrateRawAbiMetadataFromSources(
                sources =
                    listOf(
                        "pyport.rs" to pyportSource,
                        "object.rs" to objectSource,
                        "refcount.rs" to refcountSource,
                    ),
                rawAbiMode = false,
            )
        assertEquals("ISIZE", crateMeta.numericTypeKinds["PySsizeT"])
        val refcountKt =
            renderSingleKotlinFile(
                refcountSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.pyo3ffi",
                    projectNamespace = "io.github.kotlinmania.pyo3ffi",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                    crateTypeAliasDefaults = crateMeta.typeAliasDefaults,
                    crateNumericTypeKinds = crateMeta.numericTypeKinds,
                    cratePointerTypeAliases = crateMeta.pointerTypeAliases,
                    crateStructFieldTypes = crateMeta.structFieldTypes,
                    crateSymbolSubpackages = crateMeta.symbolSubpackages,
                ),
            ).text
        assertContains(refcountKt, ".obRefcnt.obRefcnt)!!).toInt()) < 0")
        assertContains(refcountKt, ".obRefcnt.obRefcnt)!!) < 0)")
        assertContains(refcountKt, "targetLayout.writeNative(targetPtr.rawAddress, currentValue)")
        assertContains(refcountKt, "currentValue.obRefcnt.obRefcnt = (currentValue.obRefcnt.obRefcnt!!) + (1.toIsize())")
        assertContains(refcountKt, "currentValue.obRefcnt.obRefcnt = 1.toIsize()")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(refcountKt, "Refcount.kt")

        val nonNumericPtrErr =
            assertFailsWith<IllegalStateException> {
                renderSingleKotlinFile(
                    """
                    pub struct OpaqueHandle {
                        pub tag: i32,
                    }

                    pub fn bad_addr(slot: Option<OpaqueHandle>) -> usize {
                        slot as usize
                    }
                    """.trimIndent(),
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.neg",
                        portLintDirective = "none",
                    ),
                )
            }
        assertContains(nonNumericPtrErr.message.orEmpty(), "Cannot expose an address")

        val pyo3CycleSource =
            """
            pub trait PyClassMutability {
                type Storage;
                type ImmutableChild: PyClassMutability;
                type MutableChild: PyClassMutability;
            }

            pub struct ImmutableClass(());
            pub struct MutableClass(());

            impl PyClassMutability for ImmutableClass {
                type Storage = ();
                type ImmutableChild = ImmutableClass;
                type MutableChild = MutableClass;
            }

            impl PyClassMutability for MutableClass {
                type Storage = ();
                type ImmutableChild = ImmutableClass;
                type MutableChild = MutableClass;
            }

            pub struct PyClassObjectBase<M: PyClassMutability> {
                pub storage: M::Storage,
            }

            pub type ImmutableBase = PyClassObjectBase<ImmutableClass>;
            """.trimIndent()
        val pyo3Kt =
            renderSingleKotlinFile(
                pyo3CycleSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.pyo3.pycell",
                    projectNamespace = "io.github.kotlinmania.pyo3",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text
        assertContains(pyo3Kt, "public interface PyClassMutability<out Storage, out ImmutableChild, out MutableChild>")
        assertContains(pyo3Kt, ": PyClassObjectBase<ImmutableClass, Unit, ImmutableClass, MutableClass>")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(pyo3Kt, "PycellImpl.kt")
    }

    @Test
    fun preservesReceiverMethodTraitBoundsAndEmitsBuiltinCompanionConsts() {
        val convertSource =
            """
            pub trait ConvertArgument {
                type __Inner;
                type __WritebackOnDrop;
                fn __into_argument(self) -> (Self::__Inner, Self::__WritebackOnDrop);
            }
            impl ConvertArgument for bool {
                type __Inner = i8;
                type __WritebackOnDrop = ();
                fn __into_argument(self) -> (Self::__Inner, Self::__WritebackOnDrop) {
                    (if self { 1 } else { 0 }, ())
                }
            }
            pub trait ConvertArguments {
                type __Inner;
                type __WritebackOnDrop;
                fn __into_arguments(self) -> (Self::__Inner, Self::__WritebackOnDrop);
            }
            impl<A: ConvertArgument, B: ConvertArgument> ConvertArguments for (A, B) {
                type __Inner = (A::__Inner, B::__Inner);
                type __WritebackOnDrop = (A::__WritebackOnDrop, B::__WritebackOnDrop);
                fn __into_arguments(self) -> (Self::__Inner, Self::__WritebackOnDrop) {
                    let (a, b) = self;
                    let a = a.__into_argument();
                    let b = b.__into_argument();
                    ((a.0, b.0), (a.1, b.1))
                }
            }
            """.trimIndent()
        val convertKt =
            renderSingleKotlinFile(
                convertSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.sample",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text
        assertContains(convertKt, "A : ConvertArgument<InnerA, WritebackOnDropA>")
        assertContains(convertKt, "B : ConvertArgument<InnerB, WritebackOnDropB>")

        val encodeSource =
            """
            pub enum Encoding {
                Short,
                LongLong,
                Pointer(&'static Encoding),
            }
            pub trait Encode {
                const ENCODING: Encoding;
            }
            pub trait RefEncode {
                const ENCODING_REF: Encoding;
            }
            impl Encode for i16 {
                const ENCODING: Encoding = Encoding::Short;
            }
            impl Encode for i64 {
                const ENCODING: Encoding = Encoding::LongLong;
            }
            impl Encode for isize {
                const ENCODING: Encoding = i64::ENCODING;
            }
            impl RefEncode for i16 {
                const ENCODING_REF: Encoding = Encoding::Pointer(&i16::ENCODING);
            }
            """.trimIndent()
        val encodeKt =
            renderSingleKotlinFile(
                encodeSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.sample",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text
        assertContains(encodeKt, "public val Short.Companion.ENCODING: Encoding get() = Encoding.Short")
        assertContains(encodeKt, "public val Long.Companion.ENCODING: Encoding get() = Encoding.LongLong")
        assertContains(encodeKt, "public val Short.Companion.ENCODING_REF: Encoding get() = Encoding.Pointer(Short.ENCODING)")
        assertFalse(encodeKt.contains("ENCODING1"))

        val helperVariantSource =
            """
            pub enum Helper<E> {
                BitField(u8, Option<(i64, E)>),
                Indirection(E),
            }
            pub trait EncodingType: Sized {
                fn helper(&self) -> Helper<Self>;
            }
            pub fn compare<E1: EncodingType, E2: EncodingType>(enc1: &E1, enc2: &E2) -> bool {
                match (enc1.helper(), enc2.helper()) {
                    (Helper::BitField(s1, Some((o1, t1))), Helper::BitField(s2, Some((o2, t2)))) => {
                        s1 == s2 && o1 == o2 && compare(&t1, &t2)
                    }
                    (Helper::Indirection(t1), Helper::Indirection(t2)) => compare(&t1, &t2),
                    _ => false,
                }
            }
            """.trimIndent()
        val helperKt =
            renderSingleKotlinFile(
                helperVariantSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.sample",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text
        assertContains(helperKt, "as Helper.BitField<E1>")
        assertContains(helperKt, "as Helper.BitField<E2>")
        assertContains(helperKt, "is Helper.Indirection")
        assertFalse(helperKt.contains("as Helper.Indirection<*>"))
    }
}
