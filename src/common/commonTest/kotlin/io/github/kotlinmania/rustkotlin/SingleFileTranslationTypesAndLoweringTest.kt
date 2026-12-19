package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.rustlang.core.I128
import io.github.kotlinmania.rustlang.core.U128
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
class SingleFileTranslationTypesAndLoweringTest {
    @Test fun customCfgKeyValueHonorsConfiguredAndUnconfiguredPredicatesAcrossProfilesT6225cc1a() {
        val cfgSource =
            """
            #[cfg(target_pointer_width = "32")]
            pub fn width() -> u32 {
                32
            }
            #[cfg(target_pointer_width = "64")]
            pub fn width() -> u32 {
                64
            }
            pub fn configured() -> bool {
                cfg!(all(feature = "tracing", probe_flag, flavor = "mint"))
            }
            pub fn featureonly() -> bool {
                cfg!(feature = "tracing")
            }
            pub fn flagonly() -> bool {
                cfg!(probe_flag)
            }
            pub fn keyonly() -> bool {
                cfg!(flavor = "mint")
            }
            pub fn unconfigured() -> bool {
                cfg!(flavor = "lemon")
            }
            #[cfg(flavor = "mint")]
            pub const MINT_ACTIVE: bool = true;
            #[cfg(flavor = "lemon")]
            pub const LEMON_ACTIVE: bool = true;
            """.trimIndent()

        val profiles =
            listOf(
                Triple("wasm32", 32, arrayOf("--cfg", "target_arch=wasm32", "--cfg", "target_pointer_width=32", "--cfg", "target_os=unknown", "--cfg", "target_family=wasm")),
                Triple("x86_64-msvc", 64, arrayOf("--cfg", "target_arch=x86_64", "--cfg", "target_pointer_width=64", "--cfg", "target_os=windows", "--cfg", "target_env=msvc", "--cfg", "target_family=windows")),
                Triple("x86_64-gnu", 64, arrayOf("--cfg", "target_arch=x86_64", "--cfg", "target_pointer_width=64", "--cfg", "target_os=linux", "--cfg", "target_env=gnu", "--cfg", "target_family=unix")),
                Triple("aarch64-macos", 64, arrayOf("--cfg", "target_arch=aarch64", "--cfg", "target_pointer_width=64", "--cfg", "target_os=macos", "--cfg", "target_family=unix")),
            )

        val extraArgs =
            arrayOf(
                "--force",
                "--cfg",
                "feature=tracing",
                "--cfg",
                "probe_flag",
                "--cfg",
                "flavor=\"mint\"",
                "--cfg",
                "closed_world",
                "-p",
                "io.github.kotlinmania.probe",
                "-o",
                "out/Config.kt",
                "plain/config.rs",
            )
        for ((label, expectedWidth, targetArgs) in profiles) {
            val written =
                runSplitCrateCommand(
                    args = targetArgs + extraArgs,
                    sources = mapOf("plain/config.rs" to cfgSource),
                    useCrateMetadata = false,
                )
            val kt = written["out/Config.kt"] ?: error("missing output for $label")
            assertContains(kt, "public fun configured(): Boolean {\n    return true\n}")
            assertContains(kt, "public fun featureonly(): Boolean {\n    return true\n}")
            assertContains(kt, "public fun flagonly(): Boolean {\n    return true\n}")
            assertContains(kt, "public fun keyonly(): Boolean {\n    return true\n}")
            assertContains(kt, "public fun unconfigured(): Boolean {\n    return false\n}")
            assertContains(kt, "public val MINT_ACTIVE: Boolean = true")
            assertFalse(kt.contains("LEMON_ACTIVE"))
            assertContains(kt, "return ${expectedWidth}u")
        }
    }

    @Test fun inferredComparisonLiteralsMatchUnsignedFieldsIndexedArraysAndShortAliasesT4c390c99() {
        val guidSentinelSource =
            """
            #[repr(C)]
            pub struct GUID {
                pub marker: u32,
            }
            impl GUID {
                pub const fn from_u128(value: u128) -> Self {
                    Self { marker: (value & 0xff) as u32 + 1 }
                }
            }
            pub fn check_sentinel() -> bool {
                let number: u128 = 0x11223344_5566_7788_99aa_bbccddeeff48;
                GUID::from_u128(number).marker == 73
            }
            """.trimIndent()
        val sentinelKt = renderSingleKotlinFile(guidSentinelSource).text
        assertContains(sentinelKt, "Guid.fromU128(number).marker == 73u")

        val guidOwnerRenamedSource =
            guidSentinelSource
                .replace("struct GUID", "struct RecordId")
                .replace("impl GUID", "impl RecordId")
                .replace("GUID::from_u128", "RecordId::from_u128")
        val ownerRenamedKt = renderSingleKotlinFile(guidOwnerRenamedSource).text
        assertContains(ownerRenamedKt, "RecordId.fromU128(number).marker == 73u")

        val guidMethodRenamedSource =
            guidSentinelSource
                .replace("fn from_u128", "fn from_bits")
                .replace("GUID::from_u128", "GUID::from_bits")
        val methodRenamedKt = renderSingleKotlinFile(guidMethodRenamedSource).text
        assertContains(methodRenamedKt, "Guid.fromBits(number).marker == 73u")

        val guidLayoutSource =
            """
            #[repr(C)]
            pub struct GUID {
                pub data1: u32,
                pub data2: u16,
                pub data3: u16,
                pub data4: [u8; 8],
            }
            impl GUID {
                pub const fn from_u128(uuid: u128) -> Self {
                    Self {
                        data1: (uuid >> 96) as u32,
                        data2: ((uuid >> 80) & 0xffff) as u16,
                        data3: ((uuid >> 64) & 0xffff) as u16,
                        data4: [
                            (uuid >> 56) as u8,
                            (uuid >> 48) as u8,
                            (uuid >> 40) as u8,
                            (uuid >> 32) as u8,
                            (uuid >> 24) as u8,
                            (uuid >> 16) as u8,
                            (uuid >> 8) as u8,
                            uuid as u8,
                        ],
                    }
                }
            }
            pub fn check_layout() -> bool {
                let number: u128 = 0x11223344_5566_7788_99aa_bbccddeeff00;
                let id = GUID::from_u128(number);
                id.data1 == 0x11223344 && id.data2 == 0x5566 && id.data3 == 0x7788 && id.data4[0] == 0x99 && id.data4[7] == 0x00
            }
            """.trimIndent()
        val layoutPlainKt = renderSingleKotlinFile(guidLayoutSource).text
        assertContains(layoutPlainKt, "id.data1 == 0x11223344u")
        assertContains(layoutPlainKt, "id.data2 == 0x5566u.toUShort()")
        assertContains(layoutPlainKt, "id.data3 == 0x7788u.toUShort()")
        assertContains(layoutPlainKt, "id.data4[0u.toUsize()] == 0x99u.toUByte()")
        assertContains(layoutPlainKt, "id.data4[7u.toUsize()] == 0x00u.toUByte()")

        val layoutRawKt =
            renderSingleKotlinFile(
                guidLayoutSource,
                FileHeaderContext(
                    portLintSourcePath = "guid.rs",
                    packageName = "io.github.kotlinmania.sample",
                    rawAbiMode = true,
                    finalClasses = true,
                ),
            ).text
        assertContains(layoutRawKt, "id.data1 == 0x11223344u")
        assertContains(layoutRawKt, "id.data2 == 0x5566u.toUShort()")
        assertContains(layoutRawKt, "id.data4[0] == 0x99u.toUByte()")

        val aliasNamedSource =
            """
            pub type CEnumRepr = i16;
            pub const fn negative() -> CEnumRepr {
                -7
            }
            pub fn check_alias() -> bool {
                negative() == -7
            }
            """.trimIndent()
        val aliasNamedKt = renderSingleKotlinFile(aliasNamedSource).text
        assertContains(aliasNamedKt, "public typealias CEnumRepr = Short")
        assertContains(aliasNamedKt, "negative() == (-7).toShort()")

        val aliasRenamedSource = aliasNamedSource.replace("CEnumRepr", "WireRepr")
        val aliasRenamedKt = renderSingleKotlinFile(aliasRenamedSource).text
        assertContains(aliasRenamedKt, "public typealias WireRepr = Short")
        assertContains(aliasRenamedKt, "negative() == (-7).toShort()")
    }

    @Test fun uintReturnContextPropagatesIntoUnsuffixedReturnLiteralsTae1a4eff() {
        val cfgWidthSource =
            """
            #[cfg(target_pointer_width = "32")]
            pub fn width() -> u32 {
                32
            }
            #[cfg(target_pointer_width = "64")]
            pub fn width() -> u32 {
                64
            }
            pub fn branch_width(flag: bool, tag: i32) -> u32 {
                if flag {
                    return 16;
                }
                match tag {
                    0 => 32,
                    _ => if flag { 48 } else { 64 },
                }
            }
            """.trimIndent()

        for ((pathPrefix, pkgSuffix) in listOf("plain" to "plain", "windows" to "windows")) {
            for (ptrWidth in listOf(32, 64)) {
                val kt =
                    renderSingleKotlinFile(
                        cfgWidthSource,
                        FileHeaderContext(
                            portLintSourcePath = "$pathPrefix/config.rs",
                            packageName = "io.github.kotlinmania.probe.$pkgSuffix",
                            currentRelativeSourceDir = pathPrefix,
                            cfgTargetProfile =
                                CfgTargetProfile(
                                    pointerWidth = ptrWidth,
                                    useRelativeDirPlatformHints = false,
                                ),
                        ),
                    ).text
                assertContains(kt, "public fun width(): UInt {\n    return ${ptrWidth}u\n}")
                assertContains(kt, "return 16u")
                assertContains(kt, "0 -> 32u")
                assertContains(kt, "48u")
                assertContains(kt, "64u")
            }
        }
    }

    @Test fun swiftExportConcreteGenericStructUnionAndEnumVariantsUseInternalConstructorAndSetter() {
        val source =
            """
            use core::ffi::c_void;

            #[repr(C)]
            pub struct iovec {
                pub iov_base: *mut c_void,
                pub iov_len: usize,
            }

            #[repr(C)]
            pub union sigval {
                pub sival_int: i32,
                pub sival_ptr: *mut c_void,
            }

            pub enum PtrEvent {
                Empty,
                Captured(*const c_void),
            }
            """.trimIndent()
        val kt =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.libc.unix",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                    finalClasses = true,
                ),
            ).text
        assertContains(kt, "public class Iovec internal constructor(")
        assertContains(kt, "iovBaseCtorArg: MutPtr")
        assertContains(kt, "public var iovBase: MutPtr = iovBaseCtorArg\n        internal set")
        assertContains(kt, "public constructor() : this(")
        assertContains(kt, "public operator fun invoke(")
        assertContains(kt, "public fun copy(")
        assertContains(kt, "public class Sigval internal constructor(")
        assertContains(kt, "sivalPtrCtorArg: MutPtr")
        assertContains(kt, "public class Captured internal constructor(valueCtorArg: ConstPtr) : PtrEvent()")
        assertFalse(Regex("""\b_[a-zA-Z0-9]|__""").containsMatchIn(kt), "Expected zero forbidden underscores in:\n$kt")

        assertTrue(Comparable::class.isInstance(U128(0uL, 1uL)), "Expected U128 to inherit Comparable<U128>")
        assertTrue(Comparable::class.isInstance(I128(0L, 1uL)), "Expected I128 to inherit Comparable<I128>")
        assertTrue(U128(0uL, 2uL).compareTo(U128(0uL, 1uL)) > 0)
        assertTrue(I128(-1L, 0uL).compareTo(I128(0L, 1uL)) < 0)
    }

    // A Kotlin function has no C address. The cast is not written as a body that fails when it runs: the file is
    // not translated, and the reason names the value.
    @Test fun aKotlinFunctionCastToItsAddressFailsTheTranslationOfItsFile() {
        val source =
            """
            pub struct HandlerHolder {
                pub handler: Option<fn(i32)>,
            }

            impl HandlerHolder {
                pub fn address(&self) -> usize {
                    match self.handler {
                        Some(handler) => handler as usize,
                        None => 0 as usize,
                    }
                }
            }
            """.trimIndent()
        val failure =
            assertFailsWith<IllegalStateException> {
                renderSingleKotlinFile(
                    source,
                    FileHeaderContext(
                        packageName = "io.github.kotlinmania.libc.vxworks",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.libc",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                        portLintDirective = "none",
                        finalClasses = true,
                    ),
                )
            }
        assertContains(failure.message.orEmpty(), "Cannot expose an address for handler")
        assertContains(failure.message.orEmpty(), "a Kotlin function has no C function address")
    }

    @Test fun reprCUnionExternFnFieldUsesCFnPtrAndCastsViaRawAddress() {
        val source =
            """
            #[repr(C)]
            pub union sa_u_t {
                pub sa_handler: Option<unsafe extern "C" fn(i32) -> !>,
            }

            impl PartialEq for sa_u_t {
                fn eq(&self, other: &sa_u_t) -> bool {
                    unsafe {
                        let h1 = match self.sa_handler {
                            Some(handler) => handler as usize,
                            None => 0 as usize,
                        };
                        let h2 = match other.sa_handler {
                            Some(handler) => handler as usize,
                            None => 0 as usize,
                        };
                        h1 == h2
                    }
                }
            }
            """.trimIndent()
        val kotlin =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.libc.vxworks",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                    finalClasses = true,
                ),
            ).text
        assertContains(kotlin, "import io.github.kotlinmania.rustlang.core.ffi.CFnPtr")
        assertContains(kotlin, "public var saHandler: CFnPtr? = null")
        assertContains(kotlin, "handler.rawAddress.toUsize()")
    }

    @Test fun foldNoneIdentityClosureLowersToLastOrNullWithoutNothingMismatch() {
        val source =
            """
            use proc_macro2::{Span, TokenStream};

            fn join_spans(tokens: TokenStream) -> Span {
                let mut iter = tokens.into_iter().map(|tt| tt.span());
                let Some(first) = iter.next() else {
                    return Span::call_site();
                };
                iter.fold(None, |_prev, next| Some(next))
                    .and_then(|last| first.join(last))
                    .unwrap_or(first)
            }
            """.trimIndent()
        val kt =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.quote",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.quote",
                    crateNamespaces = mapOf("proc_macro2" to "io.github.kotlinmania.procmacro2"),
                    portLintDirective = "none",
                ),
            ).text
        assertContains(kt, "iter.lastOrNull()?.let({ last -> first.join(last) }) ?: first")
        assertFalse(kt.contains("iter.fold(null,"), "Expected zero untyped fold(null, ...) in:\n$kt")
    }

    @Test fun structTypeLayoutUsesFlatOffsetsPrimitiveArraysAndBodyApplyForLargeStructs() {
        val extraFields = (0 until 66).joinToString("\n") { "    pub f$it: u32," }
        val source =
            """
            pub type c_char = u8;
            pub type size_t = usize;
            pub const KI_NGROUPS: usize = 16;

            #[repr(C)]
            pub struct SmallBuf {
                pub len: size_t,
                pub name: [c_char; 8],
            }

            #[repr(C)]
            pub struct HugeProc {
                pub groups: [u32; KI_NGROUPS],
            $extraFields
            }

            extern "C" {
                pub fn touch_len(n: size_t);
            }
            """.trimIndent()
        val kt =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.libc",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    portLintDirective = "none",
                    finalClasses = true,
                ),
            ).text
        assertContains(kt, "FieldSpec(\"len\", PrimitiveLayouts.USIZE.sizeBytes, PrimitiveLayouts.USIZE.alignBytes)")
        assertContains(kt, "(PrimitiveLayouts.USIZE).readNative(addr + TYPE_LAYOUT.structLayout.offsetOf(\"len\"))")
        assertContains(kt, "(RustArray.typeLayout(PrimitiveLayouts.U8, 8)).readNative(addr + TYPE_LAYOUT.structLayout.offsetOf(\"name\"))")
        assertContains(kt, ".writeNative(addr + TYPE_LAYOUT.structLayout.offsetOf(\"name\"), value.name)")
        assertContains(kt, "public val TYPE_LAYOUT: StructTypeLayout<SmallBuf> =")
        assertContains(kt, "StructLayout.compute(")
        assertContains(kt, "HugeProc().apply {")
        assertFalse(kt.contains("USIZE64"), "Expected FFI size_t = ULong to use U64, not USIZE64, in:\n$kt")
        val maxDepth =
            kt.lines().maxOf { line ->
                var cur = 0
                var best = 0
                for (ch in line) {
                    if (ch == '(') {
                        cur++
                        if (cur > best) best = cur
                    } else if (ch == ')') {
                        cur--
                    }
                }
                best
            }
        kotlin.test.assertTrue(maxDepth <= 8, "Expected flat offset expressions with max paren depth <= 8, got $maxDepth in:\n$kt")
    }

    @Test fun regexInlineSubmoduleSplitLocalHelperOrderConstGenericsAndLowering() {
        val buildersRs =
            """
            struct Builder {
                pats: Vec<String>,
            }

            impl Builder {
                fn new(pat: &str) -> Builder {
                    Builder { pats: vec![pat.to_string()] }
                }
            }

            pub(crate) mod string {
                use super::Builder;
                pub struct RegexBuilder {
                    builder: Builder,
                }
                impl RegexBuilder {
                    pub fn new(pattern: &str) -> RegexBuilder {
                        RegexBuilder { builder: Builder::new(pattern) }
                    }
                }
            }

            pub(crate) mod bytes {
                use super::Builder;
                pub struct RegexBuilder {
                    builder: Builder,
                }
                impl RegexBuilder {
                    pub fn new(pattern: &str) -> RegexBuilder {
                        RegexBuilder { builder: Builder::new(pattern) }
                    }
                }
            }
            """.trimIndent()
        val buildersArtifact =
            renderSingleKotlinFile(
                buildersRs,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.regex.builders",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.regex",
                    portLintDirective = "none",
                ),
            )
        assertContains(buildersArtifact.text, "package io.github.kotlinmania.regex.builders")
        assertContains(buildersArtifact.text, "class Builder internal constructor(")
        assertFalse(buildersArtifact.text.contains("class RegexBuilder"), buildersArtifact.text)
        val companionByPath = buildersArtifact.companionFiles.associate { it.relativePath to it.content }
        val stringMod = companionByPath.getValue("string/String.kt")
        val bytesMod = companionByPath.getValue("bytes/Bytes.kt")
        assertContains(stringMod, "package io.github.kotlinmania.regex.builders.string")
        assertContains(stringMod, "import io.github.kotlinmania.regex.builders.Builder")
        assertContains(stringMod, "public open class RegexBuilder(")
        assertContains(bytesMod, "package io.github.kotlinmania.regex.builders.bytes")
        assertContains(bytesMod, "import io.github.kotlinmania.regex.builders.Builder")
        assertContains(bytesMod, "public open class RegexBuilder(")

        val loweringRs =
            """
            use alloc::borrow::Cow;
            use alloc::sync::Arc;
            use core::iter::repeat;

            pub struct Match {
                data: Vec<u8>,
            }

            impl Match {
                pub fn as_bytes(&self) -> &[u8] {
                    &self.data
                }
            }

            pub struct Captures {
                items: Vec<Option<Match>>,
            }

            impl Captures {
                pub fn extract<const N: usize>(&self) -> usize {
                    assert_eq!(N, self.items.len());
                    N
                }
            }

            impl core::fmt::Debug for Captures {
                fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
                    struct CapturesDebugMap<'a>(&'a Captures);
                    impl<'a> core::fmt::Debug for CapturesDebugMap<'a> {
                        fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
                            for (group_index, maybe_match) in self.0.items.iter().enumerate() {
                                let key = Key(group_index, None);
                                match maybe_match {
                                    None => {
                                        let _ = key;
                                        let _ = None::<()>;
                                    }
                                    Some(mat) => {
                                        let _ = Value(mat);
                                    }
                                }
                            }
                            Ok(())
                        }
                    }
                    struct Key<'a>(usize, Option<&'a str>);
                    impl<'a> core::fmt::Debug for Key<'a> {
                        fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
                            write!(f, "{}", self.0)?;
                            Ok(())
                        }
                    }
                    struct Value<'a>(&'a Match);
                    f.debug_tuple("Captures").field(&CapturesDebugMap(self)).finish()
                }
            }

            pub fn helpers<S: AsRef<str>>(
                haystack: &[u8],
                needle: u8,
                matches: &mut [bool],
                pat: S,
                arc_val: Arc<Match>,
                mat: &Match,
            ) -> String {
                let pos = haystack.iter().position(|&b| b == needle).expect("found");
                matches[pos] = true;
                let _ = mat.as_bytes();
                let _ = Arc::clone(&arc_val);
                let _ = Cow::Borrowed(pat.as_ref());
                repeat('~').take(79).collect::<String>()
            }
            """.trimIndent()
        val loweredKt =
            renderSingleKotlinFile(
                loweringRs,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.regex.bytes",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.regex",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text
        val keyIdx = loweredKt.indexOf("class Key(")
        val valIdx = loweredKt.indexOf("class Value(")
        val mapIdx = loweredKt.indexOf("class CapturesDebugMap(")
        kotlin.test.assertTrue(keyIdx in 0..<mapIdx, "Expected local class Key before CapturesDebugMap:\n$loweredKt")
        kotlin.test.assertTrue(valIdx in 0..<mapIdx, "Expected local class Value before CapturesDebugMap:\n$loweredKt")
        assertContains(loweredKt, "this.field0")
        assertFalse(loweredKt.contains("Result.failure"), loweredKt)
        assertContains(loweredKt, "public open fun extract(n: Usize): Usize")
        assertContains(loweredKt, "check(n == this.items.len())")
        assertContains(loweredKt, "matches: SliceMut<Boolean>")
        assertContains(loweredKt, "pat: String")
        assertContains(loweredKt, "mat.asBytes()")
        assertContains(loweredKt, ".indexOfFirst({ b -> b == needle }).takeIf { it >= 0 }")
        assertContains(loweredKt, "RustAllocString.from(('~').toString().repeat(79))")
    }

    @Test
    fun maybeUninitPaddingAndZippedForEachPreserveImportsAndMethodNames() {
        val typesRs =
            """
            use core::mem::MaybeUninit;

            #[repr(transparent)]
            #[derive(Clone, Copy)]
            pub(crate) struct Padding<T: Copy>(MaybeUninit<T>);

            impl<T: Copy> Default for Padding<T> {
                fn default() -> Self {
                    Self(MaybeUninit::zeroed())
                }
            }

            impl<T: Copy> Padding<T> {
                pub(crate) const fn uninit() -> Self {
                    Self(MaybeUninit::uninit())
                }
            }

            pub trait GgmlType: Sized {
                fn zeros() -> Self {
                    unsafe { core::mem::MaybeUninit::zeroed().assume_init() }
                }
            }
            """.trimIndent()
        val typesKt =
            renderSingleKotlinFile(
                typesRs,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.libc.types",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    rawAbiMode = true,
                    finalClasses = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(typesKt, "import io.github.kotlinmania.rustlang.core.mem.maybeuninit.MaybeUninit")
        assertContains(typesKt, "MaybeUninit.zeroed(NativeHandleTypeLayout<T>())")
        assertContains(typesKt, "MaybeUninit.uninit(NativeHandleTypeLayout<T>())")
        assertContains(typesKt, "public fun clone(): Padding<T>")
        assertContains(typesKt, "public fun <T> default(): Padding<T>")
        assertContains(typesKt, "MaybeUninit.zeroed(NativeHandleTypeLayout<T>()).assumeInit()")

        val kernelsRs =
            """
            pub trait VecOps: Sized {
                fn vec_add(lhs: &[Self], rhs: &[Self], res: &mut [Self]);
                unsafe fn vec_dot(lhs: *const Self, rhs: *const Self, res: *mut Self, len: usize);
                unsafe fn vec_reduce_sum(xs: *const Self, res: *mut Self, len: usize);
            }

            impl VecOps for f32 {
                fn vec_add(lhs: &[Self], rhs: &[Self], res: &mut [Self]) {
                    #[cfg(feature = "mkl")]
                    crate::mkl::vs_add(lhs, rhs, res);
                    #[cfg(not(feature = "mkl"))]
                    lhs.iter().zip(rhs).zip(res).for_each(|((&a, &b), y)| *y = a + b)
                }
                unsafe fn vec_dot(_lhs: *const Self, _rhs: *const Self, _res: *mut Self, _len: usize) {}
                unsafe fn vec_reduce_sum(_xs: *const Self, _res: *mut Self, _len: usize) {}
            }
            """.trimIndent()
        val kernelsKt =
            renderSingleKotlinFile(
                kernelsRs,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.candle.cpu.kernels",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.candle",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    cfgTargetProfile = CfgTargetProfile(enabledFeatures = emptySet()),
                    portLintDirective = "none",
                ),
            ).text
        assertFalse(kernelsKt.contains("vsAdd"), "Disabled #[cfg] call leaked import or body:\n$kernelsKt")
        assertContains(kernelsKt, "public fun vecOpsVecAddFloat(")
        assertContains(kernelsKt, "public fun vecOpsVecDotFloat(")
        assertContains(kernelsKt, "public fun vecOpsVecReduceSumFloat(")
        assertContains(kernelsKt, "for (i in 0 until minOf(lhs.len.toInt(), rhs.len.toInt(), res.len.toInt()))")
        assertContains(kernelsKt, "res[i] = a + b")
    }

    @Test
    fun splitModuleRootsStripsCommentIdentifiersAndResolvesPascalCaseModulesAndConstPtrCasts() {
        val crateSources =
            linkedMapOf(
                "tmp/ws/src/core/mod.rs" to
                    """
                    pub type PCSTR = *const u8;
                    pub type PCWSTR = *const u16;
                    """.trimIndent(),
                "tmp/ws/src/Win32/System/Variant/mod.rs" to
                    """
                    #[repr(C)]
                    pub struct VARIANT {
                        pub vt: u16,
                    }
                    """.trimIndent(),
                "tmp/ws/src/Win32/Devices/Demo/mod.rs" to
                    """
                    use crate::core::PCSTR;
                    pub const RT_RCDATA: crate::core::PCWSTR = 10u16 as _;
                    pub struct HOLDER {
                        // Mentions PCSTR only in a comment, not in code!
                        pub item: super::super::System::Variant::VARIANT,
                    }
                    pub fn label_of(p: PCSTR) -> usize {
                        p as usize
                    }
                    """.trimIndent(),
            )
        val flags =
            arrayOf(
                "translate",
                "-r",
                "--force",
                "-p",
                "io.github.kotlinmania.ws",
                "-o",
                "/proj/src/common/commonMain/kotlin/io/github/kotlinmania/ws",
                "tmp/ws/src",
            )
        val out =
            runSplitCrateCommand(
                args = flags,
                sources = crateSources,
                dirRoot = "tmp/ws/src",
                metadataStripPrefix = "tmp/ws/src/",
                finalStructsOverride = true,
                rustKotlinProperties = RustKotlinProperties(finalStructs = true),
            )
        val demoConsts = out.getValue("/proj/src/common/commonMain/kotlin/io/github/kotlinmania/ws/win32/devices/demo/DemoConstants.kt")
        assertContains(demoConsts, "import io.github.kotlinmania.ws.core.Pcwstr")
        assertContains(demoConsts, "ConstPtr(")
        assertFalse(demoConsts.contains("MutPtr"), "Expected ConstPtr for PCWSTR cast:\n$demoConsts")

        val demoStructs = out.getValue("/proj/src/common/commonMain/kotlin/io/github/kotlinmania/ws/win32/devices/demo/DemoStructs.kt")
        assertContains(demoStructs, "import io.github.kotlinmania.ws.win32.system.variant.Variant")
        assertFalse(demoStructs.contains("import io.github.kotlinmania.ws.core.Pcstr"), "Comment-only Pcstr leaked into DemoStructs:\n$demoStructs")
    }

    @Test fun normalModePrimitiveArraysAndF16StructLayoutsEmitFlatBytes() {
        val source =
            """
            #[repr(C)]
            pub struct BlockQ40 {
                pub d: f16,
                pub qs: [u8; 4],
                pub mat: [[u8; 4]; 2],
            }
            """.trimIndent()
        val kt =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.candle.quantized",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.candle",
                    portLintDirective = "none",
                ),
            ).text
        assertContains(kt, "public var d: F16,")
        assertContains(kt, "public var qs: RustArray<UByte> = qsCtorArg")
        assertContains(kt, "public var mat: RustArray<RustArray<UByte>> = matCtorArg")
        assertContains(kt, "PrimitiveLayouts.F16_LAYOUT")
        assertContains(kt, "RustArray.typeLayout(PrimitiveLayouts.U8, 4)")
        assertContains(kt, "RustArray.typeLayout(RustArray.typeLayout(PrimitiveLayouts.U8, 4), 2)")
        assertContains(kt, "public val TYPE_LAYOUT: StructTypeLayout<BlockQ40> =")
        assertContains(kt, "StructLayout.compute(")
        assertFalse(kt.contains("FixedArray<"), "Expected unboxed UByteArray instead of FixedArray in:\n$kt")
    }

    @Test fun endianByteArraysFromBytesAndCopyFromSliceLowerCleanly() {
        val source =
            """
            pub fn encode(x: u32, y: u128) -> ([u8; 4], [u8; 16]) {
                (x.to_be_bytes(), y.to_ne_bytes())
            }

            pub fn decode(buf: &[u8]) -> (u16, u32, u64, u128, f32, f64) {
                let a = u16::from_be_bytes(buf[..2].try_into().unwrap());
                let b = u32::from_le_bytes(buf[2..6].try_into().unwrap());
                let c = u64::from_ne_bytes(buf[6..14].try_into().unwrap());
                let d = u128::from_be_bytes(buf[14..30].try_into().unwrap());
                let e = f32::from_le_bytes(buf[30..34].try_into().unwrap());
                let f = f64::from_be_bytes(buf[34..42].try_into().unwrap());
                (a, b, c, d, e, f)
            }

            pub fn decode_array(arr: &[u8; 4]) -> u16 {
                u16::from_be_bytes(arr[..2].try_into().unwrap())
            }

            pub fn vendor_bytes(ebx: u32) -> [u8; 12] {
                let mut vendor_id = [0u8; 12];
                vendor_id[0..4].copy_from_slice(&ebx.to_ne_bytes());
                vendor_id
            }

            pub unsafe fn bytes_ptr() -> *const u8 {
                let bytes = [1u8, 2u8, 3u8, 4u8];
                (&bytes).as_ptr()
            }
            """.trimIndent()
        val kt =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.demo",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.demo",
                    portLintDirective = "none",
                ),
            ).text
        assertContains(kt, "Pair<RustArray<UByte>, RustArray<UByte>>")
        assertContains(kt, "RustArray.of(PrimitiveLayouts.U8, (rawBits shr 24).toUByte()")
        assertContains(kt, "y.toLeBytes()")
        assertContains(kt, "U128.fromBeBytes(RustArray.fromSliceCopy(buf[Range(start = 14u.toUsize(), end = 30u.toUsize())]))")
        assertContains(kt, "arr[RangeTo(end = 2u.toUsize())]")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.num.f32.f32FromLeBytes")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.num.f64.f64FromBeBytes")
        assertContains(kt, "f32FromLeBytes(")
        assertContains(kt, "f64FromBeBytes(")
        assertContains(kt, "var vendorId = RustArray.zeroed(12, PrimitiveLayouts.U8)")
        assertContains(kt, "vendorId.sliceMut(Range(start = 0u.toUsize(), end = 4u.toUsize())).copyFromSlice(")
        assertContains(kt, "stackFrame.allocSlice(PrimitiveLayouts.U8, initSlice.len.toInt())")
        assertFalse(kt.contains("FixedArray<"), "Expected unboxed UByteArray instead of FixedArray in:\n$kt")
    }

    @Test fun stdlibCoreAndAllocFfiTypesImportFromRustLangInNormalMode() {
        val source =
            """
            use core::ffi::{c_int, CStr};
            use std::os::raw::c_char;
            use alloc::ffi::CString;

            pub fn ffi_roundtrip(code: c_int, ch: c_char, s: &CStr) -> CString {
                let _ = (code, ch, s);
                todo!()
            }
            """.trimIndent()
        val kt =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.demo",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.demo",
                    portLintDirective = "none",
                ),
            ).text
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.ffi.primitives.CInt")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.ffi.primitives.CChar")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.ffi.cstr.CStr")
        assertContains(kt, "import io.github.kotlinmania.rustlang.alloc.ffi.cstr.CString")
        assertContains(kt, "fun ffiRoundtrip(code: CInt, ch: CChar, s: CStr): CString")
    }

    @Test fun cfgSelectTargetHasAtomicAndNonCompilingRustdocFences() {
        val source =
            """
            /// Example:
            /// ```ignore
            /// let skipped = ...;
            /// ```
            /// ```rust
            /// let a = ...;
            /// ```
            pub fn pick_exit() -> i32 {
                cfg_select! {
                    target_os = "hermit" => { 10 }
                    all(target_has_atomic = "64", target_os = "macos") => { 42 }
                    _ => { 0 }
                }
            }
            """.trimIndent()
        val kt =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.rustlang.std.sys.exit",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.rustlang.std",
                    portLintDirective = "none",
                    cfgTargetProfile =
                        CfgTargetProfile(
                            pointerWidth = 64,
                            targetArch = "aarch64",
                            targetOs = "macos",
                            targetFamilies = setOf("unix"),
                        ),
                ),
            ).text
        assertContains(kt, "```ignore")
        assertContains(kt, "let skipped = ...;")
        assertContains(kt, "```kotlin")
        assertContains(kt, "return 42")
        assertFalse(kt.contains("cfgSelect("), "cfg_select! should expand statically:\n$kt")
    }

    @Test fun tupleStructDestructuringMutBorrowAndValueBinding() {
        val source =
            """
            pub struct Buf(pub Vec<u8>);

            impl Buf {
                pub fn push_byte(&mut self, b: u8) {
                    let Self(inner) = self;
                    inner.push(b);
                }

                pub fn take_len(self) -> usize {
                    let Buf(v) = self;
                    v.len()
                }
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(source).text
        assertContains(kt, "var inner by run {")
        assertContains(kt, "kotlin.properties.ReadWriteProperty<Any?, V>")
        assertContains(kt, "place({ this.value }, { this.value = it })")
        assertContains(kt, "val v = this.value")
        assertFalse(kt.contains("val (inner)"), "TupleStruct destructuring must not emit Kotlin component destructuring:\n$kt")
    }

    @Test fun hoistedLocalFnOptionInferenceEmptyListEnvAndTailUnsafeReturn() {
        val source =
            """
            use core::slice::memchr;

            pub struct Env(pub Vec<(String, String)>);
            impl Env {
                pub fn new(entries: Vec<(String, String)>) -> Self {
                    Env(entries)
                }
            }

            pub fn read_env(bytes: &[u8]) -> Env {
                unsafe {
                    let mut result = Vec::new();
                    if let Some(entry) = parse(bytes) {
                        result.push(entry);
                    }
                    return Env::new(result);
                }

                fn parse(input: &[u8]) -> Option<(String, String)> {
                    if input.is_empty() {
                        return None;
                    }
                    let pos = memchr::memchr(b'=', &input[1..]).map(|p| p + 1);
                    pos.map(|p| {
                        let head = input[..p].to_vec();
                        let _ = head;
                        (String::new(), String::new())
                    })
                }
            }

            pub fn opt_flatten(r: Result<Option<i32>, i32>) -> Option<i32> {
                r.ok().flatten()
            }
            """.trimIndent()
        val kt = renderSingleKotlinFile(source).text
        assertContains(kt, "val result = Vec.new<Pair<RustAllocString, RustAllocString>>(NativeHandleTypeLayout<Pair<RustAllocString, RustAllocString>>())")
        assertContains(kt, "input[RangeFrom(start = 1u.toUsize())]")
        assertContains(kt, "return pos?.let({")
        assertContains(kt, "return Env.new(result)")
        assertFalse(kt.contains("return run {"), "Tail unsafe ending in return should not emit unreachable outer return:\n$kt")
        assertContains(kt, ".toVec()")
        assertFalse(kt.contains(".flatten()"), "Option .flatten() should erase in Kotlin:\n$kt")
    }

    @Test fun ioResultPoisonErrorIntoInnerDropMapAndTraitCompanion() {
        val source =
            """
            use crate::io;

            pub struct Holder(pub Vec<u8>);

            pub trait HolderExt {
                fn from_bytes_vec(vec: Vec<u8>) -> Self;
            }

            impl HolderExt for Holder {
                fn from_bytes_vec(vec: Vec<u8>) -> Self {
                    Holder(vec)
                }
            }

            pub fn use_helpers(res: Result<(), i32>, r: io::Result<()>) -> Result<(), i32> {
                let _ = HolderExt::from_bytes_vec(Vec::new());
                let _ = r;
                res.map(drop)
            }

            pub fn poison_mapper<T>(p: PoisonError<T>) -> T {
                let f: fn(PoisonError<T>) -> T = PoisonError::into_inner;
                f(p)
            }

            pub fn trait_ref_mapper() -> fn(Vec<u8>) -> Holder {
                HolderExt::from_bytes_vec
            }
            """.trimIndent()
        val kt =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.rustlang.std.sample",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.rustlang.std",
                    portLintDirective = "none",
                ),
            ).text
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.io.error.Error")
        assertContains(kt, "r: Result<Unit, Error>")
        assertContains(kt, "res.map({ Unit })")
        assertContains(kt, "public companion object {")
        assertContains(kt, "public fun fromBytesVec(vec: Vec<UByte, Global>): Holder = Holder.fromBytesVec(vec)")
        assertContains(kt, "{ it.intoInner() }")
        assertContains(kt, "{ HolderExt.fromBytesVec(it) }")
    }

    @Test fun formatBoolKeywordTurbofishStrParseOrElseTopLevelFnAndBinaryFloatCoercion() {
        val source =
            """
            pub fn fallback_fn() -> Option<i32> {
                Some(42)
            }

            pub fn check_all(opt: Option<i32>, version: &str) -> String {
                let _picked = opt.or_else(fallback_fn);
                let _parsed: Vec<_> = version.split('.').map(str::parse::<usize>).collect();
                let f: f32 = 0b1111_1111;
                let d: f64 = 0xFF;
                let _ = (f, d);
                format!("dropped: {}, ok: {}", false, true)
            }
            """.trimIndent()
        val kt =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.rustlang.std.sample",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.rustlang.std",
                    portLintDirective = "none",
                ),
            ).text
        assertFalse(kt.contains("${'$'}false"), "format! bool should not emit ${'$'}false:\n$kt")
        assertFalse(kt.contains("${'$'}true"), "format! bool should not emit ${'$'}true:\n$kt")
        assertContains(kt, "dropped: false, ok: true")
        assertFalse(kt.contains("?: ."), "or_else(top_level_fn) should not emit stray dot:\n$kt")
        assertContains(kt, "?: fallbackFn()")
        assertFalse(kt.contains("::parse<"), "Callable reference must not carry type args:\n$kt")
        assertContains(kt, ".toULongOrNull()?.takeIf { it <= Usize.MAX.toULong() }?.toUsize()")
        assertFalse(kt.contains("0b11111111.0f"), "Binary int coerced to Float must not get .0f suffix:\n$kt")
        assertFalse(kt.contains("0xFF.0"), "Hex int coerced to Float/Double must not get .0/.0f suffix:\n$kt")
        assertContains(kt, "(0xFF).toFloat()")
        assertContains(kt, "(0xFF).toDouble()")
    }

    @Test fun nonFinalUnionFieldNullabilityAddrOfReadUnalignedAndExternWrapperToLocalHelper() {
        val source =
            """
            #[repr(C)]
            pub union U {
                pub ptr: *mut i32,
                pub arr: [i32; 2],
            }

            #[repr(C)]
            pub struct S {
                pub len: i32,
            }

            pub fn same_ptr(a: &U, b: &U) -> bool {
                unsafe { a.ptr == b.ptr }
            }

            pub fn same_arr(a: &U, b: &U) -> bool {
                unsafe { a.arr.iter().zip(b.arr.iter()).all(|(x, y)| x == y) }
            }

            pub fn read_len(s: &S) -> i32 {
                unsafe {
                    let p = core::ptr::addr_of!(s.len);
                    p.read_unaligned()
                }
            }

            #[allow(non_snake_case)]
            pub fn local_helper(x: &S) -> i32 {
                x.len
            }

            #[allow(non_snake_case)]
            pub unsafe extern "C" fn WRAPPER(x: &S) -> i32 {
                local_helper(x)
            }
            """.trimIndent()
        val kt =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.libc.sample",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text
        assertContains(kt, "(a.ptr)?.rawAddress ?: 0L")
        assertContains(kt, "(b.ptr)?.rawAddress ?: 0L")
        assertContains(kt, "(a.arr!!.zip(b.arr!!)).all({ (x, y) -> x == y })")
        assertFalse(kt.contains("kotlin.Unit"), "Closure tuple parameter must not emit kotlin.Unit:\n$kt")
        assertContains(kt, "readUnaligned(PrimitiveLayouts.I32)")
        assertContains(kt, "public fun wrapper(x: S): Int")
    }

    @Test fun flatFileTransparentNewtypeAliasQdivOpaqueEnumAndNullableUnionCastLowerCleanly() {
        val source =
            """
            pub type quad_t = i64;

            #[repr(C)]
            pub struct qdiv_t {
                pub quot: quad_t,
                pub rem: quad_t,
            }

            #[repr(transparent)]
            pub struct SceUid(pub i32);

            pub enum FILE {}

            #[repr(C)]
            pub union sigval {
                pub sival_int: i32,
                pub sival_ptr: *mut i8,
            }

            pub fn sigval_eq(a: &sigval, b: &sigval) -> bool {
                unsafe { (a.sival_ptr as usize) == (b.sival_ptr as usize) }
            }

            extern "C" {
                pub fn qdiv(a: quad_t, b: quad_t) -> qdiv_t;
                pub fn sce_reg(id: SceUid) -> i32;
                pub fn efopen(p: *const i8) -> FILE;
            }
            """.trimIndent()
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                listOf("psp.rs" to source),
                rawAbiMode = false,
                splitModuleRoots = true,
                includeUnsupportedTargets = true,
            )
        val emitted =
            renderSingleKotlinFile(
                source,
                FileHeaderContext(
                    portLintSourcePath = "psp.rs",
                    packageName = "io.github.kotlinmania.libc.psp",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ).withCrateMetadata(metadata),
            )
        val kt = emitted.text
        assertContains(kt, "(a.sivalPtr?.rawAddress ?: 0L)")
        assertContains(kt, "(b.sivalPtr?.rawAddress ?: 0L)")
        assertContains(kt, "public expect fun qdiv(a: QuadT, b: QuadT): QdivT")
        assertContains(kt, "public expect fun sceReg(id: SceUid): Int")
        assertContains(kt, "public expect fun efopen(p: ConstPtr): FILE")
        val jvmActuals = emitted.companionFiles.first { "JvmActuals" in it.relativePath }.content
        assertContains(jvmActuals, "libcPspSceReg(id.value)")
        assertContains(jvmActuals, "FILE(")
    }

    @Test
    fun deduplicatedTimevalFieldsSameFileCrateSymbolAndSizeOfInU64Arithmetic() {
        val unixMod =
            """
            #[repr(C)]
            pub struct timeval {
                pub tv_sec: i64,
                #[cfg(not(gnu_time_bits64))]
                pub tv_usec: i32,
                #[cfg(gnu_time_bits64)]
                pub tv_usec: i64,
            }
            """.trimIndent()
        val dragonflyMod =
            """
            #[repr(C)]
            pub struct utmpx {
                pub ut_tv: crate::timeval,
            }

            extern "C" {
                pub fn getutxuser() -> utmpx;
            }
            """.trimIndent()
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "unix/mod.rs" to unixMod,
                    "unix/dragonfly/mod.rs" to dragonflyMod,
                ),
                rawAbiMode = false,
                splitModuleRoots = true,
                includeUnsupportedTargets = true,
            )
        val dfEmitted =
            renderSingleKotlinFile(
                dragonflyMod,
                FileHeaderContext(
                    portLintSourcePath = "unix/dragonfly/mod.rs",
                    packageName = "io.github.kotlinmania.libc.unix.dragonfly",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ).withCrateMetadata(metadata),
            )
        assertContains(dfEmitted.text, "public expect fun getutxuser(): Utmpx")

        val b64Mod =
            """
            #[repr(C)]
            pub struct ipc_perm {
                pub key: i32,
            }
            """.trimIndent()
        val b32M68kMod =
            """
            #[repr(C)]
            pub struct ipc_perm {
                pub key: i32,
            }

            #[repr(C)]
            pub struct shmid_ds {
                pub shm_perm: crate::ipc_perm,
            }

            pub fn add_size_u64(len: u64) -> u64 {
                len + core::mem::size_of::<u64>() as u64 - 1
            }

            pub fn add_size_u64_uncoerced(len: u64) -> u64 {
                len + core::mem::size_of::<u64>()
            }
            """.trimIndent()
        val b32Metadata =
            buildCrateRawAbiMetadataFromSources(
                listOf("unix/linux_like/linux/gnu/b64/aarch64/mod.rs" to b64Mod),
                rawAbiMode = false,
                splitModuleRoots = true,
                includeUnsupportedTargets = true,
            )
        val m68kEmitted =
            renderSingleKotlinFile(
                b32M68kMod,
                FileHeaderContext(
                    portLintSourcePath = "unix/linux_like/linux/gnu/b32/m68k/mod.rs",
                    packageName = "io.github.kotlinmania.libc.unix.linuxlike.linux.gnu.b32.m68k",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ).withCrateMetadata(b32Metadata),
            )
        assert(!m68kEmitted.text.contains("b64.aarch64")) { "Expected local ipc_perm, got:\n${m68kEmitted.text}" }
        assertContains(m68kEmitted.text, "sizeOf<ULong>(typeLayoutT = PrimitiveLayouts.U64).toULong()")
    }

    @Test
    fun wave5CrossPackageAliasesSegszTMdmBufCfsetispeedAtexitMemUseAndUsizeShift() {
        val unixMod =
            """
            pub use crate::bsd::*;

            extern "C" {
                pub fn cfsetispeed(termios: *mut u8, speed: crate::speed_t) -> i32;
            }
            """.trimIndent()
        val bsdMod =
            """
            pub use crate::bsd::apple::*;
            pub const MDMBUF: crate::tcflag_t = 0x00100000;
            """.trimIndent()
        val appleMod =
            """
            pub type tcflag_t = u64;
            pub type speed_t = u64;
            """.trimIndent()
        val netbsdMod =
            """
            pub type tcflag_t = u32;
            pub const CRTSCTS: tcflag_t = 0x00010000;
            pub const CHWFLOW: tcflag_t = crate::MDMBUF | crate::CRTSCTS;
            """.trimIndent()
        val solarishMod =
            """
            pub type speed_t = u32;
            pub fn set_spd(t: *mut u8, speed: speed_t) -> i32 {
                unsafe { crate::cfsetispeed(t, speed) }
            }
            """.trimIndent()
        val freebsdMod =
            """
            pub type segsz_t = isize;
            pub type sigset_t = u32;
            """.trimIndent()
        val freebsd11Mod =
            """
            #[repr(C)]
            pub struct kinfo_proc {
                pub ki_rssize: crate::segsz_t,
            }
            """.trimIndent()
        val openbsdMod =
            """
            pub type size_t = u64;
            pub const _MAX_PAGE_SHIFT: u32 = 12;
            pub const PTHREAD_STACK_MIN: size_t = 1_usize << _MAX_PAGE_SHIFT;

            pub fn ioc_sz() -> usize {
                mem::size_of::<u64>()
            }
            """.trimIndent()
        val ntoMod =
            """
            pub unsafe fn atexit(cb: extern "C" fn()) -> i32 {
                extern "C" {
                    pub fn __cxa_atexit(cb1: extern "C" fn()) -> i32;
                }
                __cxa_atexit(cb)
            }
            """.trimIndent()

        val metadata =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "unix/mod.rs" to unixMod,
                    "unix/bsd/mod.rs" to bsdMod,
                    "unix/bsd/apple/mod.rs" to appleMod,
                    "unix/bsd/netbsd/mod.rs" to netbsdMod,
                    "unix/solarish/mod.rs" to solarishMod,
                    "unix/freebsd/mod.rs" to freebsdMod,
                    "unix/freebsd/freebsd11/mod.rs" to freebsd11Mod,
                    "unix/openbsd/mod.rs" to openbsdMod,
                    "unix/nto/mod.rs" to ntoMod,
                ),
                rawAbiMode = false,
                splitModuleRoots = true,
                includeUnsupportedTargets = true,
            )

        fun ctx(srcPath: String, pkg: String) =
            FileHeaderContext(
                portLintSourcePath = srcPath,
                packageName = pkg,
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.libc",
                crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                portLintDirective = "none",
            ).withCrateMetadata(metadata)

        val netbsdKt = renderSingleKotlinFile(netbsdMod, ctx("unix/bsd/netbsd/mod.rs", "io.github.kotlinmania.libc.unix.bsd.netbsd")).text
        assertContains(netbsdKt, "MDMBUF.toUInt() or CRTSCTS")

        val solarishKt = renderSingleKotlinFile(solarishMod, ctx("unix/solarish/mod.rs", "io.github.kotlinmania.libc.unix.solarish")).text
        assertContains(solarishKt, "speed.toULong()")

        val freebsd11Kt = renderSingleKotlinFile(freebsd11Mod, ctx("unix/freebsd/freebsd11/mod.rs", "io.github.kotlinmania.libc.unix.freebsd.freebsd11")).text
        assertContains(freebsd11Kt, "(PrimitiveLayouts.ISIZE).readNative(")

        val openbsdKt = renderSingleKotlinFile(openbsdMod, ctx("unix/openbsd/mod.rs", "io.github.kotlinmania.libc.unix.openbsd")).text
        assertContains(openbsdKt, "1u.toUsize() shl MAX_PAGE_SHIFT.toInt()")
        assert(!openbsdKt.contains("import io.github.kotlinmania.mem.")) { "Unexpected io.github.kotlinmania.mem import:\n$openbsdKt" }

        val ntoKt = renderSingleKotlinFile(ntoMod, ctx("unix/nto/mod.rs", "io.github.kotlinmania.libc.unix.nto")).text
        assertContains(ntoKt, "public fun atexit(cb: CFnPtr): Int")
    }

    @Test
    fun wave6ConstUsizeWidthLocalB32GlobFromRefNonTransparentAndCompoundSizeOfConst() {
        val libMod =
            """
            pub use self::unix::*;
            """.trimIndent()
        val unixMod =
            """
            pub use self::linux_like::*;
            """.trimIndent()
        val linuxLikeMod =
            """
            pub use self::gnu::*;
            """.trimIndent()
        val gnuMod =
            """
            pub use self::b64::*;
            """.trimIndent()
        val b64Mod =
            """
            pub use self::aarch64::*;
            """.trimIndent()
        val aarch64Mod =
            """
            #[repr(C)]
            pub struct ipc_perm {
                pub key: i32,
            }
            """.trimIndent()
        val b32ArmMod =
            """
            #[repr(C)]
            pub struct ipc_perm {
                pub key: i32,
            }

            #[repr(C)]
            pub struct msqid_ds {
                pub msg_perm: crate::ipc_perm,
            }
            """.trimIndent()
        val freebsdMod =
            """
            pub const TDNAMLEN: usize = 16;
            """.trimIndent()
        val freebsd11Mod =
            """
            #[repr(C)]
            pub struct kinfo_proc {
                pub ki_tdname: [u8; crate::TDNAMLEN + 1],
            }
            """.trimIndent()
        val uclibcMod =
            """
            pub type size_t = u64;
            pub const CPU_SETSIZE: size_t = core::mem::size_of::<u64>() * 8;

            #[repr(C)]
            pub struct siginfo_t {
                pub si_signo: i32,
            }

            impl siginfo_t {
                pub unsafe fn si_addr(&self) -> *mut u8 {
                    #[repr(C)]
                    struct siginfo_sigfault {
                        _si_signo: i32,
                        si_addr: *mut u8,
                    }
                    (*core::ptr::from_ref(self).cast::<siginfo_sigfault>()).si_addr
                }
            }
            """.trimIndent()

        val metadata =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "lib.rs" to libMod,
                    "unix/mod.rs" to unixMod,
                    "unix/linux_like/mod.rs" to linuxLikeMod,
                    "unix/linux_like/gnu/mod.rs" to gnuMod,
                    "unix/linux_like/gnu/b64/mod.rs" to b64Mod,
                    "unix/linux_like/gnu/b64/aarch64/mod.rs" to aarch64Mod,
                    "unix/freebsd/mod.rs" to freebsdMod,
                    "unix/freebsd/freebsd11/mod.rs" to freebsd11Mod,
                    "unix/uclibc/mod.rs" to uclibcMod,
                ),
                rawAbiMode = false,
                splitModuleRoots = true,
                includeUnsupportedTargets = true,
            )

        fun ctx(srcPath: String, pkg: String) =
            FileHeaderContext(
                portLintSourcePath = srcPath,
                packageName = pkg,
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.libc",
                crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                portLintDirective = "none",
            ).withCrateMetadata(metadata)

        val b32Kt =
            renderSingleKotlinFile(
                b32ArmMod,
                ctx("unix/linux_like/gnu/b32/arm/mod.rs", "io.github.kotlinmania.libc.unix.linuxlike.gnu.b32.arm"),
            ).text
        assert(!b32Kt.contains("b64.aarch64")) { "Expected local IpcPerm in b32 arm, got:\n$b32Kt" }

        val freebsd11Kt =
            renderSingleKotlinFile(
                freebsd11Mod,
                ctx("unix/freebsd/freebsd11/mod.rs", "io.github.kotlinmania.libc.unix.freebsd.freebsd11"),
            ).text
        assertContains(freebsd11Kt, "(TDNAMLEN + 1u)")
        assert(!freebsd11Kt.contains("TDNAMLEN + 1uL")) { "Unexpected 1uL for Int const:\n$freebsd11Kt" }

        val uclibcKt =
            renderSingleKotlinFile(
                uclibcMod,
                ctx("unix/uclibc/mod.rs", "io.github.kotlinmania.libc.unix.uclibc"),
            ).text
        assertContains(uclibcKt, "constPtrFromRustCast(this)")
        assertContains(uclibcKt, "(sizeOf<ULong>(typeLayoutT = PrimitiveLayouts.U64) * 8u).toULong()")
    }

    @Test
    fun wave7DisabledArchScanCrossFileFromRefZeroedNominalAndNullOsPubUse() {
        val libMod =
            """
            pub use self::unix::*;
            """.trimIndent()
        val unixMod =
            """
            extern "C" {
                pub fn cfsetispeed(termios: *mut u8, speed: crate::speed_t) -> i32;
            }
            pub use self::linux_like::*;
            pub use self::bsd::*;
            pub use self::solarish::*;
            pub use self::hurd::*;
            """.trimIndent()
        val linuxLikeMod =
            """
            pub type speed_t = u32;
            #[repr(C)]
            pub struct siginfo_t {
                pub si_signo: i32,
            }
            extern "C" {
                pub fn cfsetispeed(termios: *mut u8, speed: crate::speed_t) -> i32;
            }
            pub use self::gnu::*;
            """.trimIndent()
        val gnuMod =
            """
            cfg_if! {
                if #[cfg(target_pointer_width = "32")] {
                    mod b32;
                    pub use self::b32::*;
                } else {
                    mod b64;
                    pub use self::b64::*;
                }
            }
            """.trimIndent()
        val b64Mod =
            """
            pub use self::aarch64::*;
            """.trimIndent()
        val aarch64Mod =
            """
            #[repr(C)]
            pub struct ipc_perm {
                pub key: i32,
            }
            """.trimIndent()
        val b32Mod =
            """
            pub type nlink_t = u32;
            mod arm;
            pub use self::arm::*;
            """.trimIndent()
        val b32ArmMod =
            """
            #[repr(C)]
            pub struct ipc_perm {
                pub key: i32,
            }
            #[repr(C)]
            pub struct shmid_ds {
                pub shm_perm: crate::ipc_perm,
                pub nlink: crate::nlink_t,
            }
            """.trimIndent()
        val bsdMod =
            """
            pub use self::apple::*;
            """.trimIndent()
        val appleMod =
            """
            pub type speed_t = u64;
            extern "C" {
                pub fn cfsetispeed(termios: *mut u8, speed: crate::speed_t) -> i32;
            }
            """.trimIndent()
        val solarishMod =
            """
            pub type speed_t = u32;
            pub fn cfsetspeed(termios: *mut u8, speed: crate::speed_t) -> i32 {
                unsafe { crate::cfsetispeed(termios, speed) }
            }
            """.trimIndent()
        val l4reUclibcMod =
            """
            impl crate::siginfo_t {
                pub unsafe fn si_addr(&self) -> *mut u8 {
                    #[repr(C)]
                    struct siginfo_sigfault {
                        _si_signo: i32,
                        si_addr: *mut u8,
                    }
                    (*core::ptr::from_ref(self).cast::<siginfo_sigfault>()).si_addr
                }
            }
            """.trimIndent()
        val hurdMod =
            """
            #[repr(C)]
            pub struct cpu_set_t {
                pub bits: [u64; 1],
            }
            pub fn cpu_alloc_size() -> usize {
                let dummy: cpu_set_t = unsafe { core::mem::zeroed() };
                core::mem::size_of_val(&dummy.bits[0])
            }
            """.trimIndent()

        val sources =
            listOf(
                "lib.rs" to libMod,
                "unix/mod.rs" to unixMod,
                "unix/linux_like/mod.rs" to linuxLikeMod,
                "unix/linux_like/gnu/mod.rs" to gnuMod,
                "unix/linux_like/gnu/b64/mod.rs" to b64Mod,
                "unix/linux_like/gnu/b64/aarch64/mod.rs" to aarch64Mod,
                "unix/linux_like/gnu/b32/mod.rs" to b32Mod,
                "unix/linux_like/gnu/b32/arm/mod.rs" to b32ArmMod,
                "unix/bsd/mod.rs" to bsdMod,
                "unix/bsd/apple/mod.rs" to appleMod,
                "unix/solarish/mod.rs" to solarishMod,
                "unix/l4re_uclibc/mod.rs" to l4reUclibcMod,
                "unix/hurd/mod.rs" to hurdMod,
            )

        val defaultMetadata =
            buildCrateRawAbiMetadataFromSources(
                sources,
                rawAbiMode = false,
                splitModuleRoots = true,
                includeUnsupportedTargets = true,
                includeDisabledArchTargets = false,
            )
        assert("unix.linuxlike.gnu.b32" !in defaultMetadata.subpackageRawLeafNames)
        assertEquals("U64", defaultMetadata.fnParamNumericKinds["unix.cfsetispeed"]?.getOrNull(1))

        val b32Metadata =
            buildCrateRawAbiMetadataFromSources(
                sources,
                rawAbiMode = false,
                splitModuleRoots = true,
                includeUnsupportedTargets = true,
                includeDisabledArchTargets = isDisabledPointerWidthOrArchRelPath("unix/linux_like/gnu/b32/arm/mod.rs", CfgTargetProfile()),
            )
        assert("unix.linuxlike.gnu.b32" in b32Metadata.subpackageRawLeafNames)

        val b32Chunks =
            translateModuleRootIntoFocusedChunks(
                source = b32ArmMod,
                modulePascalName = "Arm",
                headerContext =
                    FileHeaderContext(
                        portLintSourcePath = null,
                        packageName = "io.github.kotlinmania.libc.unix.linuxlike.gnu.b32.arm",
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.libc",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                        portLintDirective = "none",
                        isModuleRootSource = true,
                    ).withCrateMetadata(b32Metadata),
            )
        val b32Structs = b32Chunks.first { it.fileName == "ArmStructs.kt" }.text
        assert(!b32Structs.contains("b64.aarch64")) { "Expected local IpcPerm in split ArmStructs, got:\n$b32Structs" }

        val solarishKt =
            renderSingleKotlinFile(
                solarishMod,
                FileHeaderContext(
                    portLintSourcePath = "unix/solarish/mod.rs",
                    packageName = "io.github.kotlinmania.libc.unix.solarish",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ).withCrateMetadata(defaultMetadata),
            ).text
        assertContains(solarishKt, "cfsetispeed(termios, speed.toULong())")

        val uclibcKt =
            renderSingleKotlinFile(
                l4reUclibcMod,
                FileHeaderContext(
                    portLintSourcePath = "unix/l4re_uclibc/mod.rs",
                    packageName = "io.github.kotlinmania.libc.unix.l4re_uclibc",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ).withCrateMetadata(defaultMetadata),
            ).text
        assertContains(uclibcKt, "constPtrFromRustCast(this)")

        val hurdMeta =
            defaultMetadata.copy(
                typeAliasDefaults = defaultMetadata.typeAliasDefaults + ("CpuSetT" to "0u"),
            )
        val hurdKt =
            renderSingleKotlinFile(
                hurdMod,
                FileHeaderContext(
                    portLintSourcePath = "unix/hurd/mod.rs",
                    packageName = "io.github.kotlinmania.libc.unix.hurd",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                    moduleDeclaredNominalTypeNames = setOf("CpuSetT"),
                ).withCrateMetadata(hurdMeta),
            ).text
        assert(!hurdKt.contains("val dummy: CpuSetT = 0u")) { "Expected CpuSetT zeroed layout instead of 0u, got:\n$hurdKt" }
    }

    @Test
    fun wave8EliminatesZeroedEnumCastsFinalUnionOpenRedundantConversions() {
        assertEquals("0u", defaultInitializerForType("kotlin.UInt"))

        val unionSrc =
            """
            #[repr(C)]
            #[derive(Copy, Clone)]
            pub union poll_ctl_ext_u {
                pub addr: *mut u8,
                pub data32: u32,
            }
            impl core::fmt::Debug for poll_ctl_ext_u {
                fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
                    f.debug_struct("poll_ctl_ext_u").finish_non_exhaustive()
                }
            }
            impl PartialEq for poll_ctl_ext_u {
                fn eq(&self, other: &Self) -> bool {
                    unsafe { self.data32 == other.data32 }
                }
            }
            """.trimIndent()
        val unionKt = renderSingleKotlinFile(unionSrc).text
        assertContains(unionKt, "public class PollCtlExtU internal constructor")
        assert(!unionKt.contains("open fun fmt(")) { "Final union should not emit open fun fmt:\n$unionKt" }
        assert(!unionKt.contains("open fun eq(")) { "Final union should not emit open fun eq:\n$unionKt" }

        val vxworksLike =
            """
            pub const SIZEOF_LOCK: usize = 40;
            #[repr(C)]
            pub struct lock_t {
                size: [u8; SIZEOF_LOCK],
            }
            pub const MUTEX_INIT: lock_t = lock_t { size: [0; SIZEOF_LOCK] };

            pub enum nfsstat {
                NFSERR_WFLUSH = 99,
            }
            pub const M_NFS: i32 = 1;
            pub const S_ERR: i32 = M_NFS | nfsstat::NFSERR_WFLUSH as i32;

            pub const fn cmsg_align(len: usize) -> usize {
                len + 7 & !7
            }
            pub fn align_sum(n: usize) -> usize {
                cmsg_align(n) + cmsg_align(core::mem::size_of::<u64>())
            }

            pub const MDMBUF: u32 = 1;
            pub const CRTSCTS: u64 = 2;
            pub const CDTRCTS: u32 = 4;
            pub const CHWFLOW: u32 = (MDMBUF | CRTSCTS as u32) | CDTRCTS;
            pub const MAX_PAGE_SHIFT: usize = 12;
            pub const PTHREAD_STACK_MIN: usize = 1usize << MAX_PAGE_SHIFT;
            """.trimIndent()
        val vxKt =
            renderSingleKotlinFile(
                vxworksLike,
                FileHeaderContext(
                    portLintSourcePath = "vxworks.rs",
                    packageName = "io.github.kotlinmania.libc.vxworks",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text
        assertContains(vxKt, "(RustArray.typeLayout(PrimitiveLayouts.U8, SIZEOF_LOCK.toIndex()))")
        assert(!vxKt.contains("PrimitiveArrayLayouts.uByteArray((SIZEOF_LOCK).toInt())")) { "Unexpected redundant .toInt() on SIZEOF_LOCK:\n$vxKt" }
        assert(!vxKt.contains("Nfsstat.NfserrWflush.value.toInt()")) { "Unexpected redundant .value.toInt():\n$vxKt" }
        assert(!vxKt.contains("cmsgAlign(n).toInt()")) { "Unexpected redundant cmsgAlign(n).toInt():\n$vxKt" }
        assert(!vxKt.contains(") or CDTRCTS).toUInt()")) { "Unexpected redundant .toUInt() on UInt bitwise expression:\n$vxKt" }
        assert(!vxKt.contains("MAX_PAGE_SHIFT.toInt()).toULong()")) { "Unexpected redundant .toULong() on uL shift:\n$vxKt" }
    }

    @Test
    fun wave9SanitizesCReservedKeywordsInReprCStructWrapperHeaders() {
        val rs =
            """
            #[repr(C)]
            pub struct sync_t {
                pub _union: u32,
                pub _private: i64,
            }

            extern "C" {
                pub fn check_sync(s: *mut sync_t) -> i32;
            }
            """.trimIndent()

        val out =
            runSplitCrateCommand(
                args =
                    arrayOf(
                        "translate",
                        "--force",
                        "-p",
                        "io.github.kotlinmania.sample",
                        "-o",
                        "/proj/src/common/commonMain/kotlin/io/github/kotlinmania/sample",
                        "tmp/sample/src/nto/mod.rs",
                    ),
                sources = mapOf("tmp/sample/src/nto/mod.rs" to rs),
                dirRoot = "tmp/sample/src",
                metadataStripPrefix = "tmp/sample/src/",
                rustKotlinProperties = RustKotlinProperties(),
            )

        val header = out.getValue("/proj/src/native/interop/cinterop/nto_wrapper.h")
        assertContains(header, "uint32_t field0Union;")
        assertContains(header, "int64_t field1Private;")
        assertContains(header, "offsetof(km_c_SyncT_t, field0Union) == 0")
        assertContains(header, "offsetof(km_c_SyncT_t, field1Private) == 8")
        assert(!header.contains("uint32_t union;")) { "Bare C keyword 'union' emitted:\n$header" }
        assert(!header.contains("int64_t private;")) { "Bare C++ keyword 'private' emitted:\n$header" }
    }

    @Test
    fun wave9PrunesSpeculativeCorePointerReadWriteAndSifieldsUnusedImports() {
        val rs =
            """
            #[repr(C)]
            pub struct Sifields {
                pub si_pid: i32,
            }

            #[repr(C)]
            pub struct SiginfoF {
                pub sifields: Sifields,
            }

            impl SiginfoF {
                unsafe fn sifields(&self) -> Sifields {
                    (*self).sifields
                }
                pub unsafe fn si_pid(&self) -> i32 {
                    self.sifields().si_pid
                }
            }

            pub unsafe fn cast_const_only(c: *const u8, _m: *mut u8) -> *const u32 {
                c.cast::<u32>()
            }

            pub unsafe fn mutate_ref(flags: &mut i32) {
                *flags = *flags | 1;
            }
            """.trimIndent()

        val meta =
            buildCrateRawAbiMetadataFromSources(
                listOf(
                    "gnu/mod.rs" to "impl SiginfoF { pub unsafe fn sifields(&self) -> i32 { 0 } }",
                    "musl/mod.rs" to rs,
                ),
                rawAbiMode = false,
                splitModuleRoots = true,
            )

        val kt =
            renderSingleKotlinFile(
                rs,
                FileHeaderContext(
                    portLintSourcePath = "musl/mod.rs",
                    packageName = "io.github.kotlinmania.libc.musl",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ).withCrateMetadata(meta),
            ).text

        assertContains(kt, "import io.github.kotlinmania.rustlang.core.ptr.constptr.cast")
        assert(!kt.contains("import io.github.kotlinmania.rustlang.core.ptr.mutptr.cast")) { "Unexpected unused mutptr.cast:\n$kt" }
        assert(!kt.contains("import io.github.kotlinmania.rustlang.core.ptr.constptr.read")) { "Unexpected unused constptr.read:\n$kt" }
        assert(!kt.contains("import io.github.kotlinmania.rustlang.core.ptr.mutptr.read")) { "Unexpected unused mutptr.read:\n$kt" }
        assert(!kt.contains("import io.github.kotlinmania.rustlang.core.ptr.mutptr.write")) { "Unexpected unused mutptr.write:\n$kt" }
        assert(!kt.contains("gnu.sifields")) { "Unexpected unused gnu.sifields:\n$kt" }
    }

    @Test
    fun wave9FromRefCastOmitsUnusedMutPtrCast() {
        val rs =
            """
            #[repr(C)]
            pub struct siginfo_t {
                pub si_signo: i32,
            }

            #[repr(C)]
            struct siginfo_sigfault {
                si_signo: i32,
                si_addr: *mut i8,
            }

            extern "C" {
                pub fn f(p: *mut u8);
            }

            impl siginfo_t {
                pub unsafe fn si_addr(&self) -> *mut i8 {
                    (*core::ptr::from_ref(self).cast::<siginfo_sigfault>()).si_addr
                }
            }
            """.trimIndent()

        val kt =
            renderSingleKotlinFile(
                rs,
                FileHeaderContext(
                    portLintSourcePath = "uclibc/mod.rs",
                    packageName = "io.github.kotlinmania.libc.uclibc",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.libc",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text

        assertContains(kt, "import io.github.kotlinmania.rustlang.core.ptr.constptr.cast")
        assert(!kt.contains("import io.github.kotlinmania.rustlang.core.ptr.mutptr.cast")) { "Unexpected unused mutptr.cast:\n$kt" }
    }
}
