package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.github.kotlinmania.io.files.Path as KmPath

/** A crate's own C is compiled and called where the crate compiles and calls it. */
class CrateNativeConditionsTest {
    private fun deleteTree(path: KmPath) {
        if (!SystemFileSystem.exists(path)) return
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
            for (child in SystemFileSystem.list(path)) deleteTree(child)
        }
        SystemFileSystem.delete(path, mustExist = false)
    }

    private fun writeFile(path: KmPath, content: String) {
        path.parent?.let { SystemFileSystem.createDirectories(it, mustCreate = false) }
        SystemFileSystem.sink(path).buffered().use { it.writeString(content) }
    }

    private fun cConditionOf(cfg: String, isExact: Boolean = false): String? =
        cTargetConditionOfCfg(lexRustTokenTrees(cfg), isExact)?.let { renderCTargetCondition(it) ?: "1" }

    private val x64 = "(defined(__x86_64__) || defined(_M_X64))"
    private val a64 = "(defined(__aarch64__) || defined(_M_ARM64))"

    @Test
    fun aCfgOfArchitectureAndSystemIsACConditionOnTheCompilersOwnNames() {
        assertEquals("$x64 && !defined(_WIN32)", cConditionOf("""all(target_arch = "x86_64", not(target_os = "windows"))"""))
        assertEquals("$a64 || $x64", cConditionOf("""any(target_arch = "aarch64", target_arch = "x86_64")"""))
        assertEquals("!($a64 || $x64)", cConditionOf("""not(any(target_arch = "aarch64", target_arch = "x86_64"))"""))
        assertEquals("(defined(__linux__) && !defined(__ANDROID__)) || defined(__ANDROID__)", cConditionOf("""any(target_os = "linux", target_os = "android")"""))
        assertEquals("defined(_WIN32)", cConditionOf("windows"))
        // Every target has the byte order the translation is told.
        assertEquals(a64, cConditionOf("""all(target_arch = "aarch64", target_endian = "little")"""))
        assertEquals("0", cConditionOf("""all(target_arch = "aarch64", target_endian = "big")"""))
    }

    @Test
    fun whatCCannotTestNeverNarrowsACondition() {
        // A part C cannot test is left out of an `all`: the result holds wherever the predicate does.
        assertEquals(x64, cConditionOf("""all(target_arch = "x86_64", feature = "std")"""))
        // An `any` with such a part, and a `not` of one, may hold anywhere.
        assertNull(cConditionOf("""any(target_arch = "x86_64", feature = "std")"""))
        assertNull(cConditionOf("""not(all(target_arch = "x86_64", feature = "std"))"""))
        assertNull(cConditionOf("test"))
        assertNull(cConditionOf("""target_os = "macos""""))
        assertNull(cConditionOf("""target_arch = "riscv64""""))
        // Read exactly, a predicate with such a part has no condition at all.
        assertNull(cConditionOf("""all(target_arch = "x86_64", feature = "std")""", isExact = true))
        assertEquals(x64, cConditionOf("""all(target_arch = "x86_64")""", isExact = true))
    }

    @Test
    fun aConditionIsWrittenWithoutWhatItsOtherPartsAlreadySay() {
        val arm = "(defined(__arm__) || defined(_M_ARM))"
        val x86 = "(defined(__i386__) || defined(_M_IX86))"
        // A target has one architecture: naming one rules the others out, and naming two holds nowhere.
        assertEquals(x64, cConditionOf("""all(not(target_arch = "x86"), target_arch = "x86_64")"""))
        assertEquals("0", cConditionOf("""all(target_arch = "aarch64", target_arch = "x86_64")"""))
        assertEquals("$x64 && !defined(_WIN32)", cConditionOf("""all(target_arch = "x86_64", not(windows))"""))
        // One of a few, and one of fewer of them, is one of the fewer.
        assertEquals(
            "$x86 || $x64",
            cConditionOf("""all(any(target_arch = "aarch64", target_arch = "x86", target_arch = "x86_64"), any(target_arch = "x86", target_arch = "x86_64"))"""),
        )
        assertEquals(a64, cConditionOf("""all(any(target_arch = "aarch64", target_arch = "x86_64"), target_arch = "aarch64")"""))
        assertEquals(
            "$a64 || $x64 || $arm",
            cConditionOf(
                """any(all(any(target_arch = "aarch64", target_arch = "arm", target_arch = "x86_64"), any(target_arch = "aarch64", target_arch = "x86_64")), """ +
                    """all(any(target_arch = "aarch64", target_arch = "arm", target_arch = "x86_64"), target_arch = "arm"))""",
            ),
        )
        assertEquals(a64, cConditionOf("""any(target_arch = "aarch64", all(target_arch = "aarch64", not(windows)))"""))
        // What is neither is kept as it is written.
        assertEquals("!$a64", cConditionOf("""not(target_arch = "aarch64")"""))
        assertEquals("($a64 || $x64) && !defined(_WIN32)", cConditionOf("""all(any(target_arch = "aarch64", target_arch = "x86_64"), any(target_arch = "x86_64", target_arch = "aarch64"), not(windows))"""))
    }

    private fun nameConditions(rust: String): Map<String, String> = rustNameCConditions(listOf(rust.trimIndent()))

    @Test
    fun aNameIsNamedUnderTheCfgOfTheBlockStatementOrItemItIsIn() {
        val names =
            nameConditions(
                """
                fn scalar_mult(out: &mut Point) {
                    #[cfg(all(target_arch = "x86_64", not(target_os = "windows")))]
                    {
                        if has_adx() {
                            prefixed_extern! {
                                fn mult_adx(out: &mut Point);
                            }
                            return unsafe { mult_adx(out) };
                        }
                    }
                    #[cfg(target_arch = "aarch64")]
                    if let Some(cpu) = neon() {
                        return mult_neon(out, cpu);
                    } else {
                        mult_neon_slow(out);
                    }
                    #[cfg(target_arch = "aarch64")]
                    let helper = make_helper(out);
                    mult_generic(out)
                }

                #[cfg(target_arch = "x86_64")]
                #[inline]
                fn only_x64() -> u32 { x64_table() }
                """,
            )
        assertEquals("$x64 && !defined(_WIN32)", names["mult_adx"])
        assertEquals("$x64 && !defined(_WIN32)", names["has_adx"])
        assertEquals(a64, names["mult_neon"])
        assertEquals(a64, names["mult_neon_slow"])
        assertEquals(a64, names["make_helper"])
        assertEquals(x64, names["x64_table"])
        // What is named outside every `cfg` is named everywhere, and has no condition.
        assertFalse("mult_generic" in names, names.toString())
        assertFalse("scalar_mult" in names, names.toString())
        // `out` is named in a block under a `cfg` and outside it.
        assertFalse("out" in names, names.toString())
    }

    @Test
    fun aNameInAnArmOfCfgIfIsNamedWhereThatArmIsTaken() {
        val names =
            nameConditions(
                """
                fn block_data_order(state: &mut State) {
                    cfg_if! {
                        if #[cfg(all(target_arch = "aarch64", target_endian = "little"))] {
                            if let Some(cpu) = cpu.get_feature() {
                                sha_ffi!(unsafe { Sha512 => order_hw }, state, cpu)
                            } else {
                                sha_ffi!(unsafe { () => order_nohw }, state, ())
                            }
                        } else if #[cfg(target_arch = "x86_64")] {
                            sha_ffi!(unsafe { Avx => order_avx }, state, cpu);
                            sha_ffi!(unsafe { () => order_nohw }, state, ())
                        } else {
                            fallback_order(state)
                        }
                    }
                }
                """,
            )
        assertEquals(a64, names["order_hw"])
        assertEquals(x64, names["order_avx"])
        // Named in two arms: under the first, or under the second where the first is not taken.
        assertEquals("$a64 || $x64", names["order_nohw"])
        assertEquals("!$a64 && !$x64", names["fallback_order"])
        assertFalse("state" in names, names.toString())
    }

    @Test
    fun whatAnAttributeCoversIsNeverTakenToRunOnPastItsEnd() {
        val names =
            nameConditions(
                """
                fn pick(kind: Kind) -> u32 {
                    let table = [
                        #[cfg(target_arch = "x86_64")]
                        first_entry,
                        second_entry,
                    ];
                    match kind {
                        #[cfg(target_arch = "x86_64")]
                        Kind::Fast => fast_path(),
                        Kind::Slow => slow_path(),
                    }
                }

                #[cfg(target_arch = "x86_64")]
                const WIDTH: usize = fast_width();
                const DEPTH: usize = plain_depth();

                #[cfg(feature = "std")]
                fn with_std() { std_only() }

                fn negated(flag: bool) { if !(flag) { plain_call() } }
                """,
            )
        assertEquals(x64, names["first_entry"])
        assertEquals(x64, names["fast_path"])
        assertEquals(x64, names["fast_width"])
        for (everywhere in listOf("second_entry", "slow_path", "plain_depth", "std_only", "plain_call", "flag")) {
            assertFalse(everywhere in names, "$everywhere: $names")
        }
    }

    @Test
    fun whatAMacroIsGivenIsNamedWhereverTheMacroIsCalled() {
        val names =
            nameConditions(
                """
                macro_rules! declare {
                    (${'$'}name:ident) => {
                        #[cfg(target_arch = "x86_64")]
                        fn ${'$'}name() { inside_template() }
                    };
                }

                some_macro! {
                    #[cfg(target_arch = "x86_64")]
                    fn given() { inside_given() }
                }

                #[cfg(target_arch = "aarch64")]
                other_macro!(under_cfg);
                """,
            )
        assertFalse("inside_template" in names, names.toString())
        assertFalse("inside_given" in names, names.toString())
        assertEquals(a64, names["under_cfg"])
    }

    @Test
    fun aSourceThatCannotBeReadAsTokensLeavesNoNameWithACondition() {
        val readable = "#[cfg(target_arch = \"x86_64\")]\nfn f() { g() }\n"
        assertEquals(x64, rustNameCConditions(listOf(readable))["g"])
        assertTrue(rustNameCConditions(listOf(readable, "fn broken( { \"unterminated")).isEmpty())
    }

    private val buildScript =
        """
        const X86: &str = "x86";
        const X86_64: &str = "x86_64";
        const AARCH64: &str = "aarch64";
        const ARM: &str = "arm";

        #[rustfmt::skip]
        const DEMO_SRCS: &[(&[&str], &str)] = &[
            (&[], "crypto/mem.c"),
            (&[ARM, X86_64, X86], "crypto/crypto.c"),
            (&[X86_64], "crypto/mul_adx.c"),
            (&[X86_64], SHA_X86_64),
            (&[AARCH64, X86_64], "crypto/nistz.c"),
            (&[ARM], "crypto/poly_arm.c"),
        ];

        const SHA_X86_64: &str = "crypto/sha/asm/sha-x86_64.pl";
        const DEMO_TEST_SRCS: &[&str] = &[("crypto/test.c")];

        fn main() {}
        """.trimIndent()

    @Test
    fun theBuildScriptsTableSaysWhichArchitecturesASourceIsCompiledFor() {
        assertEquals(
            mapOf(
                "crypto/crypto.c" to setOf("arm", "x86_64", "x86"),
                "crypto/mul_adx.c" to setOf("x86_64"),
                "crypto/sha/asm/sha-x86_64.pl" to setOf("x86_64"),
                "crypto/nistz.c" to setOf("aarch64", "x86_64"),
                "crypto/poly_arm.c" to setOf("arm"),
            ),
            readBuildScriptSourceArchitectures(buildScript),
        )
    }

    @Test
    fun aTableWithAnEntryThatCannotBeReadIsNotReadAtAll() {
        val unknownArchitecture = buildScript.replace("(&[ARM], \"crypto/poly_arm.c\")", "(&[\"riscv64\"], \"crypto/poly_arm.c\")")
        assertTrue(readBuildScriptSourceArchitectures(unknownArchitecture).isEmpty())
        val computedPath = buildScript.replace("(&[X86_64], SHA_X86_64)", "(&[X86_64], path_of())")
        assertTrue(readBuildScriptSourceArchitectures(computedPath).isEmpty())
        assertTrue(readBuildScriptSourceArchitectures("fn main() {}\n").isEmpty())
    }

    @Test
    fun aSourceTheBuildScriptCompilesForSomeArchitecturesHasAUnitThatCompilesItForThose() {
        val files =
            listOf(
                CrateNativeFile("crypto/mem.c", "#include <demo_generated/prefix.h>\n"),
                CrateNativeFile("crypto/poly_arm.c", "\n"),
                CrateNativeFile("crypto/asm/poly_arm_asm.S", "\n"),
                CrateNativeFile("pregenerated/demo_generated/prefix.h", "\n"),
                CrateNativeFile("pregenerated/mul-linux64.S", "\n"),
            )
        val plan =
            planCrateNativeSources(
                files,
                mapOf("crypto/poly_arm.c" to setOf("arm"), "crypto/asm/poly_arm_asm.S" to setOf("x86_64", "aarch64")),
            )
        assertTrue(plan.problems.isEmpty(), plan.problems.toString())
        val units = plan.units.associate { it.fileName to it.content }
        assertEquals(
            "/* Compiles crypto/mem.c by itself, as Cargo's build of the crate does. */\n#include \"crypto/mem.c\"\n",
            units["csrc_crypto_mem_wrapper.c"],
        )
        assertEquals(
            "/* Compiles crypto/poly_arm.c by itself, for the architectures the crate's build script compiles it for. */\n" +
                "#if (defined(__arm__) || defined(_M_ARM))\n#include \"crypto/poly_arm.c\"\n#endif\n",
            units["csrc_crypto_poly_arm_wrapper.c"],
        )
        assertEquals(
            "/* Compiles crypto/asm/poly_arm_asm.S by itself, for the architectures the crate's build script compiles it for. */\n" +
                "#if $a64 || $x64\n#include \"crypto/asm/poly_arm_asm.S\"\n#endif\n",
            units["csrc_crypto_asm_poly_arm_asm.S"],
        )
        // The JNI library compiles each C source too, from units of its own folder; the build takes the assembly itself.
        assertEquals(
            mapOf("csrc_crypto_mem.c" to units["csrc_crypto_mem_wrapper.c"], "csrc_crypto_poly_arm.c" to units["csrc_crypto_poly_arm_wrapper.c"]),
            plan.jniUnits.associate { it.fileName to it.content },
        )
        // The Node addon is given every unit and the assembly at the top of the folder.
        assertEquals(
            listOf("csrc_crypto_asm_poly_arm_asm.S", "csrc_crypto_mem_wrapper.c", "csrc_crypto_poly_arm_wrapper.c", "mul-linux64.S"),
            plan.compiledSources,
        )
    }

    @Test
    fun theAddonsBuildIsGivenTheCratesSourcesAndTheFolderOfItsHeaders() {
        assertEquals(
            "../../../native/interop/cinterop/csrc_crypto_mem_wrapper.c",
            relativePathFromFolder("ws/demo-kotlin/src/js/node-demo/dist", "ws/demo-kotlin/src/native/interop/cinterop/csrc_crypto_mem_wrapper.c"),
        )
        assertEquals("../../../native/interop/cinterop", relativePathFromFolder("/p/src/js/node-demo/dist", "/p/src/native/interop/cinterop"))
        val plain = buildNapiBindingGypContent("demo", listOf("../src/demo_napi_module.cpp"))
        assertTrue("\"<!@(node -p \\\"require('node-addon-api').include\\\")\"\n      ]," in plain, plain)
        val withC =
            buildNapiBindingGypContent(
                "demo",
                listOf("../src/demo_napi_module.cpp", "../../../native/interop/cinterop/csrc_crypto_mem_wrapper.c"),
                listOf("../../../native/interop/cinterop"),
            )
        assertTrue("\"../../../native/interop/cinterop/csrc_crypto_mem_wrapper.c\"" in withC, withC)
        assertTrue("\"<!@(node -p \\\"require('node-addon-api').include\\\")\",\n        \"../../../native/interop/cinterop\"\n      ]," in withC, withC)
    }

    @Test
    fun endToEndTheJniLibraryAndTheAddonHoldTheCratesCAndCallIt() {
        val root = KmPath("build/test-scratch/crate-native-conditions-test")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            val demoRepo = KmPath(root, "ws/demo-kotlin")
            writeFile(
                KmPath(demoRepo, "gradle.properties"),
                "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.version=0.1.0\n" +
                    "project.namespace=io.github.kotlinmania.demo\nproject.features=\n" +
                    "project.ffi.native=true\nproject.ffi.jvm=true\nproject.ffi.napi=true\nproject.ffi.name=Demo\n" +
                    "project.dependencies.commonMainBundle=demo-commonMain\n",
            )
            writeFile(
                KmPath(demoRepo, "gradle/libs.versions.toml"),
                "[versions]\nkotlin = \"2.4.21\"\n\n[libraries]\n\n[bundles]\ndemo-commonMain = [\n]\n",
            )
            val crateRoot = KmPath(demoRepo, "tmp/demo")
            writeFile(KmPath(crateRoot, "Cargo.toml"), "[package]\nname = \"demo\"\nversion = \"0.1.0\"\n")
            writeFile(
                KmPath(crateRoot, "build.rs"),
                """
                const X86_64: &str = "x86_64";
                const DEMO_SRCS: &[(&[&str], &str)] = &[
                    (&[], "crypto/mul.c"),
                    (&[X86_64], "crypto/mul_adx.c"),
                ];
                fn main() {}
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(crateRoot, "src/lib.rs"),
                """
                extern "C" {
                    #[link_name = "demo_0_1_0_mul"]
                    fn mul(a: u64, b: u64) -> u64;
                    fn getpid() -> i32;
                }

                #[repr(transparent)]
                pub struct Carry([u64; 2]);

                #[export_name = "demo_0_1_0_sum"]
                unsafe extern "C" fn sum(r: *mut u64, a: *const u64, c: &Carry, d: &mut Carry, n: usize) -> usize {
                    d.0[0] = c.0[1];
                    n
                }

                #[export_name = "demo_0_1_0_unused"]
                extern "C" fn unused(a: u64) -> u64 {
                    a
                }

                pub fn product(a: u64, b: u64) -> u64 {
                    #[cfg(all(target_arch = "x86_64", not(target_os = "windows")))]
                    {
                        if a > 1 {
                            extern "C" {
                                #[link_name = "demo_0_1_0_mul_adx"]
                                fn mul_adx(a: u64, b: u64) -> u64;
                            }
                            return unsafe { mul_adx(a, b) };
                        }
                    }
                    unsafe { mul(a, b) }
                }

                pub fn process() -> i32 {
                    unsafe { getpid() }
                }
                """.trimIndent() + "\n",
            )
            writeFile(KmPath(crateRoot, "include/demo-core/base.h"), "#include <demo_generated/prefix.h>\n#include <stdint.h>\n")
            writeFile(
                KmPath(crateRoot, "pregenerated/demo_generated/prefix.h"),
                "#define mul demo_0_1_0_mul\n#define mul_adx demo_0_1_0_mul_adx\n#define sum demo_0_1_0_sum\n",
            )
            writeFile(
                KmPath(crateRoot, "crypto/mul.c"),
                "#include <demo-core/base.h>\n#include <unistd.h>\nuint64_t mul(uint64_t a, uint64_t b) { (void)getpid(); return a * b; }\n",
            )
            writeFile(
                KmPath(crateRoot, "crypto/mul_adx.c"),
                "#include <demo-core/base.h>\nuint64_t mul_adx(uint64_t a, uint64_t b) { return a * b; }\n",
            )

            val reported = mutableListOf<String>()
            runSingleFileCommand(
                args = arrayOf("-r", "--force", "-o", demoRepo.toString(), KmPath(crateRoot, "src").toString()),
                report = { reported += it },
            )
            val log = reported.joinToString("\n")
            val guard = "$x64 && !defined(_WIN32)"

            fun onlyFileWith(folder: KmPath, suffix: String, needle: String): String {
                val names = SystemFileSystem.list(folder).map { it.name }.sorted()
                val name =
                    names.firstOrNull { it.endsWith(suffix) && needle in readKmFileText(KmPath(folder, it)) }
                        ?: error("no $suffix with $needle among $names\n$log")
                return readKmFileText(KmPath(folder, name))
            }

            // The build script compiles one source for x86_64 alone, and so does each unit of it.
            val nativeFolder = KmPath(demoRepo, "src/native/interop/cinterop")
            val jniFolder = KmPath(demoRepo, "src/jvm/jvmMain/c")
            val guardedUnit =
                "/* Compiles crypto/mul_adx.c by itself, for the architectures the crate's build script compiles it for. */\n" +
                    "#if $x64\n#include \"crypto/mul_adx.c\"\n#endif\n"
            assertEquals(guardedUnit, readKmFileText(KmPath(nativeFolder, "csrc_crypto_mul_adx_wrapper.c")))
            assertEquals(guardedUnit, readKmFileText(KmPath(jniFolder, "csrc_crypto_mul_adx.c")))
            assertEquals(
                "/* Compiles crypto/mul.c by itself, as Cargo's build of the crate does. */\n#include \"crypto/mul.c\"\n",
                readKmFileText(KmPath(jniFolder, "csrc_crypto_mul.c")),
            )
            assertTrue("crate C for JNI [2 units] -> " in log, log)

            // The JNI library calls what the crate's C defines, and looks up what the system has.
            val jni = onlyFileWith(jniFolder, "_jni.c", "demo_0_1_0_mul(")
            assertTrue("extern uint64_t demo_0_1_0_mul(uint64_t, uint64_t);" in jni, jni)
            assertTrue("    uint64_t km_res = demo_0_1_0_mul(" in jni, jni)
            assertFalse("\"demo_0_1_0_mul\"" in jni, jni)
            assertTrue("dlsym(RTLD_DEFAULT, \"getpid\")" in jni, jni)
            // The function the Rust names for one architecture is called from that architecture's bindings alone, and is
            // absent on the system the Rust leaves out.
            assertFalse("mul_adx" in jni, jni)
            val x64Jni = onlyFileWith(jniFolder, "_jni.c", "demo_0_1_0_mul_adx(")
            assertTrue(x64Jni.startsWith("#if ${x64.removeSurrounding("(", ")")}\n"), x64Jni)
            assertTrue("#if $guard\n    uint64_t km_res = demo_0_1_0_mul_adx(" in x64Jni, x64Jni)
            assertTrue("#else\n    (void)a;\n    (void)b;\n    errno = ENOSYS;\n    uint64_t km_res = " in x64Jni, x64Jni)
            assertFalse("\"demo_0_1_0_mul_adx\"" in x64Jni, x64Jni)

            // So does the native wrapper.
            val native = onlyFileWith(nativeFolder, "_wrapper.c", "demo_0_1_0_mul_adx(")
            assertTrue("#if $guard\n    return (uint64_t)demo_0_1_0_mul_adx(" in native, native)
            assertTrue("#else\n    (void)a;\n    (void)b;\n    errno = ENOSYS;\n" in native, native)

            // On WebAssembly the crate's C calls back the function that Rust defines for it, and no other.
            val wasiFolder = KmPath(demoRepo, "src/js/wasm/wasmWasiMain/kotlin/io/github/kotlinmania/demo")
            val wasi = onlyFileWith(wasiFolder, "WasmWasiActuals.kt", "WasmImport")
            assertTrue(
                "@kotlin.wasm.WasmExport(\"demo_0_1_0_sum\")\n" +
                    "internal fun sumCalledByC(r: Int, a: Int, c: Int, d: Int, n: Int): Int {\n" +
                    "    val dValue = Carry.typeLayout().readNative(d.toUInt().toLong())\n" +
                    "    val kmResult = sum(MutPtr(r.toUInt().toLong()), ConstPtr(a.toUInt().toLong()), " +
                    "Carry.typeLayout().readNative(c.toUInt().toLong()), dValue, n.toUInt().toLong().toULong().toUsize())\n" +
                    "    Carry.typeLayout().writeNative(d.toUInt().toLong(), dValue)\n" +
                    "    return (kmResult.toLong()).toInt()\n" +
                    "}" in wasi,
                wasi,
            )
            assertFalse("demo_0_1_0_unused" in wasi, wasi)
            // A program has only what its Kotlin names, so each call to the C names that function.
            assertTrue("    withFunctionsCalledByC { wasiDemoMul(a.toLong(), b.toLong()) }.toULong()" in wasi, wasi)
            val named = readKmFileText(KmPath(wasiFolder, "FunctionsCalledByC.kt"))
            assertTrue("internal val functionsCalledByC: List<Any> = listOf(::sumCalledByC)" in named, named)

            // And the addon, which is built from the crate's sources as well as its bindings.
            val addonFolder = KmPath(demoRepo, "src/js/node-demo")
            val napi = onlyFileWith(KmPath(addonFolder, "src"), "_bindings.cpp", "demo_0_1_0_mul(")
            assertTrue("extern \"C\" {\nextern uint64_t demo_0_1_0_mul(uint64_t, uint64_t);" in napi, napi)
            assertTrue("    uint64_t km_res = demo_0_1_0_mul(" in napi, napi)
            assertFalse("\"demo_0_1_0_mul" in napi, napi)
            assertFalse("mul_adx" in napi, napi)
            val x64Napi = onlyFileWith(KmPath(addonFolder, "src"), "_bindings.cpp", "demo_0_1_0_mul_adx(")
            assertTrue("#if $guard\n    uint64_t km_res = demo_0_1_0_mul_adx(" in x64Napi, x64Napi)
            assertFalse("\"demo_0_1_0_mul" in x64Napi, x64Napi)
            val gyp = readKmFileText(KmPath(addonFolder, "dist/binding.gyp"))
            assertTrue("\"../../../native/interop/cinterop/csrc_crypto_mul_wrapper.c\"" in gyp, gyp)
            assertTrue("\"../../../native/interop/cinterop/csrc_crypto_mul_adx_wrapper.c\"" in gyp, gyp)
            assertTrue(",\n        \"../../../native/interop/cinterop\"\n      ]," in gyp, gyp)
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }
}
