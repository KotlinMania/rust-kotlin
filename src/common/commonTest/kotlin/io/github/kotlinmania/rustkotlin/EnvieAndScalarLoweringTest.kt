package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class EnvieAndScalarLoweringTest {
    private val coreTaggedHeader =
        FileHeaderContext(
            portLintSourcePath = "lib.rs",
            packageName = "io.github.kotlinmania.sample",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.sample",
            crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
        )

    @Test
    fun scalarCharRefCellAndFmtWriteResultLowering() {
        val rust =
            """
            use core::cell::{Ref, RefCell, RefMut};
            use core::fmt;

            pub fn decode_chars(b: u8, u: u32, ch: char) -> (Option<char>, char, char, Result<char, ()>, u32, Result<u8, ()>) {
                (
                    char::from_u32(u),
                    char::from_u32_unchecked(u),
                    char::from(b),
                    char::try_from(u),
                    u32::from(ch),
                    u8::try_from(ch),
                )
            }

            pub fn cell_string_ops(cell: &RefCell<String>, r: Ref<'_, String>, mut rm: RefMut<'_, String>) -> usize {
                let s: &str = r.as_str();
                let mut g = cell.borrow_mut();
                g.push_str(s);
                rm.push_str(s);
                rm.push('!');
                rm.clear();
                r.len()
            }

            pub fn write_fmt_unit(f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("ok")?;
                write!(f, "!")?;
                f.write_str("tail")
            }

            pub fn write_fmt_tagged(f: &mut fmt::Formatter<'_>) -> Result<(), fmt::Error> {
                f.write_str("ok")?;
                write!(f, "!")?;
                f.write_str("tail")
            }
            """.trimIndent()

        val kt = translateRustSourceToKotlin(recognizeRust(rust), coreTaggedHeader.copy(scalarChar = true))
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.char.RustChar")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.result.Result")
        assertContains(kt, "RustChar.fromU32(")
        assertContains(kt, "RustChar.fromU32Unchecked(")
        assertContains(kt, "RustChar.fromU32Unchecked(b.toUInt())")
        assertContains(kt, "RustChar.tryFrom(")
        assertContains(kt, "(ch).value")
        assertContains(kt, ".tryToUByte()")
        assertContains(kt, "r.value.asStr()")
        assertContains(kt, "rm.value.pushStr(s)")
        assertContains(kt, "rm.value.pushStr(encodeUtf16Raw(")
        assertContains(kt, "rm.value.clear()")
        assertContains(kt, "r.value.len()")
        assertContains(kt, "cell.borrowMut().use")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.fmt.Error")
        assertContains(kt, "public fun writeFmtUnit(f: StringBuilder): Result<Unit, Error>")
        assertContains(kt, "public fun writeFmtTagged(f: StringBuilder): Result<Unit, Error>")
        assertContains(kt, "Result.Ok<Unit, Error>(Unit)")
    }

    @Test
    fun rustCharAndI32NichesKeepTheirPrimitiveLayouts() {
        val rust =
            """
            use core::mem::transmute;
            use core::num::NonZero;

            macro_rules! define_valid_range_type {
                (${'$'}(pub struct ${'$'}name:ident(${'$'}int:ident is ${'$'}pat:pat);)+) => {${'$'}(
                    #[repr(transparent)]
                    pub struct ${'$'}name(pattern_type!(${'$'}int is ${'$'}pat));
                    impl ${'$'}name {
                        pub const fn new(val: ${'$'}int) -> Option<Self> {
                            if let ${'$'}pat = val {
                                Some(unsafe { ${'$'}name(transmute(val)) })
                            } else {
                                None
                            }
                        }

                        pub const unsafe fn new_unchecked(val: ${'$'}int) -> Self {
                            unsafe { transmute(val) }
                        }

                        pub const fn as_inner(self) -> ${'$'}int {
                            unsafe { transmute(self) }
                        }
                    }
                )+};
            }

            define_valid_range_type! {
                pub struct I32NotAllOnes(i32 is ..-1 | 0..);
                pub struct NonZeroCharInner(char is '\u{1}' ..= '\u{10ffff}');
            }

            pub fn as_nonzero(value: char) -> Option<NonZero<char>> {
                NonZero::new(value)
            }
            """.trimIndent()
        val header =
            coreTaggedHeader.copy(
                portLintSourcePath = "num/niche_types.rs",
                packageName = "io.github.kotlinmania.rustlang.core.num.nichetypes",
                projectNamespace = "io.github.kotlinmania.rustlang",
                scalarChar = true,
            )
        val kotlin = translateRustSourceToKotlin(recognizeRust(rust), header)
        assertContains(kotlin, "import io.github.kotlinmania.rustlang.core.char.RustChar")
        assertContains(kotlin, "fieldLayout: TypeLayout<Int> = PrimitiveLayouts.I32")
        assertContains(
            kotlin,
            "fieldLayout: TypeLayout<RustChar> = TransparentTypeLayout<RustChar, UInt>(PrimitiveLayouts.U32, { RustChar(it) }, { it.value })",
        )
        assertContains(kotlin, "fun asInner(): RustChar")
        assertContains(kotlin, "value in RustChar(0x1u)..RustChar(0x10ffffu)")
        assertContains(kotlin, "fun asNonzero(value: RustChar): NonZero<RustChar, NonZeroCharInner>?")
        assertContains(kotlin, "NonZero.new<NonZeroCharInner, RustChar>(value)")
        assertFalse(kotlin.contains("UnresolvedTypeLayout<NonZeroCharInner>"))
        assertFalse(kotlin.contains("PrimitiveLayouts.CHAR"))
    }

    @Test
    fun scalarFormatterCallsUseTheRustTraitAndReceiver() {
        val provider =
            """
            use core::fmt;

            pub struct AlwaysEscaped;
            pub struct MaybeEscaped;
            pub struct EscapeIterInner<const N: usize, Escaping> { pub escaping: Escaping }

            impl<const N: usize> fmt::Display for EscapeIterInner<N, AlwaysEscaped> {
                fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                    f.write_str("escaped")
                }
            }

            impl<const N: usize> fmt::Display for EscapeIterInner<N, MaybeEscaped> {
                fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                    const { assert!(N >= 1) };
                    f.write_char('\u{1f980}')
                }
            }
            """.trimIndent()
        val runtimeNamespace = "io.github.kotlinmania.rustlang.core"
        val header = coreTaggedHeader.copy(projectNamespace = runtimeNamespace, scalarChar = true)
        val escapePackage = "$runtimeNamespace.escape"
        val providerKotlin =
            translateRustSourceToKotlin(recognizeRust(provider), header.copy(packageName = escapePackage))
        assertContains(providerKotlin, "EscapeIterInner<AlwaysEscaped>.kmDisplayFmtEscapeIterInnerAlwaysEscaped(")
        assertContains(providerKotlin, "EscapeIterInner<MaybeEscaped>.kmDisplayFmtEscapeIterInnerMaybeEscaped(")
        assertContains(providerKotlin, "encodeUtf16Raw(")
        assertContains(providerKotlin, "RustChar(0x1f980u)")
        assertContains(providerKotlin, ".toCharArray().concatToString()")

        val caller =
            """
            use crate::escape::{EscapeIterInner, MaybeEscaped};
            use core::fmt;

            pub fn format(c: char, escaped: &EscapeIterInner<10, MaybeEscaped>, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                <char as fmt::Debug>::fmt(&c, f)?;
                fmt::Display::fmt(escaped, f)
            }

            pub fn scalar_value(c: char) -> u32 { c as u32 }
            """.trimIndent()
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                sources = listOf("lib.rs" to "pub mod escape; pub mod char;", "escape.rs" to provider, "char.rs" to caller),
                splitModuleRoots = true,
            )
        val callerKotlin =
            translateRustSourceToKotlin(
                recognizeRust(caller),
                header.copy(packageName = "$runtimeNamespace.char").withCrateMetadata(metadata),
            )
        assertContains(callerKotlin, "import $runtimeNamespace.fmt.kmDebugFmt")
        assertContains(callerKotlin, "import $escapePackage.kmDisplayFmtEscapeIterInnerMaybeEscaped")
        assertContains(callerKotlin, "c.kmDebugFmt(f)")
        assertContains(callerKotlin, "escaped.kmDisplayFmtEscapeIterInnerMaybeEscaped(f, 10)")
        assertContains(callerKotlin, "c.value")
        assertFalse(callerKotlin.contains("f.append("))
    }

    @Test
    fun envieStdEnvHashMapSplitFilterMapParseAndCoreResultImports() {
        val rust =
            """
            use std::collections::HashMap;
            use std::env;

            pub struct EnvBox {
                vars: HashMap<String, String>,
            }

            impl EnvBox {
                pub fn empty() -> Self {
                    let mut m = HashMap::new();
                    m.insert(String::from("K"), String::from("v"));
                    let copied = m.clone();
                    EnvBox { vars: copied }
                }

                pub fn from_pairs(pairs: Vec<(String, String)>) -> Self {
                    EnvBox { vars: HashMap::from(pairs) }
                }

                pub fn parse_lines(content: &str) -> HashMap<String, String> {
                    content
                        .lines()
                        .filter_map(|line| {
                            let (k, v) = line.split_once('=')?;
                            Some((k.trim().to_string(), v.trim().to_string()))
                        })
                        .collect()
                }

                pub fn get_lower(&self, key: &str) -> Result<String, String> {
                    let env = self.vars.get(key).cloned().or_else(|| env::var(key).ok());
                    env.map(|v| v.to_lowercase()).ok_or_else(|| format!("missing {key}"))
                }

                pub fn export_one(&self, key: &str) -> Result<(), String> {
                    let val = self.get_lower(key)?;
                    env::set_var(key, val);
                    Ok(())
                }

                pub fn get_num(&self, key: &str) -> Result<i32, String> {
                    self.get_lower(key).and_then(|v| v.parse::<i32>().map_err(|e| e.to_string()))
                }

                pub fn build_str(name: &str) -> String {
                    let mut out = String::new();
                    out.push_str(name);
                    out
                }
            }
            """.trimIndent()

        val kt = translateRustSourceToKotlin(recognizeRust(rust), coreTaggedHeader)
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.result.Result")
        assertFalse(kt.contains("import io.github.kotlinmania.rustlang.core.result.andThen"))
        assertContains(kt, ".andThen(")
        assertContains(kt, "import io.github.kotlinmania.rustlang.alloc.string.RustAllocString")
        assertContains(kt, "import io.github.kotlinmania.rustlang.std.env.variable")
        assertContains(kt, "import io.github.kotlinmania.rustlang.std.env.setVar")
        assertContains(kt, "var m: MutableMap<RustAllocString, RustAllocString> = mutableMapOf()")
        assertContains(kt, "m.put(RustAllocString.from(\"K\"), RustAllocString.from(\"v\"))")
        assertContains(kt, "this.vars.get(RustAllocString.from(key))?.clone() ?: variable(OsStr.new(key)).ok()")
        assertContains(kt, "setVar(OsStr.new(key), OsStr.new(")
        assertContains(kt, ".asStr()))")
        assertContains(kt, ".toMap(LinkedHashMap())")
        assertContains(kt, ".toMutableMap()")
        assertContains(kt, ".mapNotNull")
        assertContains(kt, "indexOf('=')")
        assertContains(kt, "Pair(RustAllocString.from(k.trim()), RustAllocString.from(v.trim()))")
        assertContains(kt, "RustAllocString.from(v.asStr().lowercase())")
        assertContains(kt, "Result.Ok<RustAllocString, RustAllocString>(it)")
        assertContains(kt, "rustFromStrRadixInt(v.asStr(), 10u)")
        assertContains(kt, "RustAllocString.from(buildString { e.fmt(this) })")
        assertContains(kt, "var out = RustAllocString.new()")
        assertContains(kt, "out.pushStr(name)")
        assertFalse(kt.contains("env.setVar("), "std::env call must not collide with local `val env`:\n$kt")
    }
}
