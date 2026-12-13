package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.files.readBytes
import io.github.kotlinmania.io.files.writeBytes
import io.github.kotlinmania.io.writeString
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.github.kotlinmania.io.files.Path as KmPath

/** A crate's own C is written into the port, where the port's build compiles C. */
class CrateNativeSourcesTest {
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

    /** A crate laid out as one with generated headers and assembly is: two folders of headers, C and assembly. */
    private val crate =
        listOf(
            CrateNativeFile("include/demo-core/base.h", "#include <demo_generated/prefix.h>\n#include <stdint.h>\n"),
            CrateNativeFile("include/demo-core/asm_base.h", "#include <demo_generated/prefix_asm.h>\n"),
            CrateNativeFile("pregenerated/demo_generated/prefix.h", "#define mul demo_0_1_0_mul\n"),
            CrateNativeFile("pregenerated/demo_generated/prefix_asm.h", "#define _mul _demo_0_1_0_mul\n"),
            CrateNativeFile("pregenerated/mul-linux64.S", "#include <demo-core/asm_base.h>\n"),
            CrateNativeFile("pregenerated/mul-nasm.asm"),
            CrateNativeFile("pregenerated/mul-nasm.o"),
            CrateNativeFile("crypto/internal.h", "#include <demo-core/base.h>\n"),
            CrateNativeFile("crypto/mem.c", "#include \"internal.h\"\n#include <string.h>\n"),
            CrateNativeFile("crypto/bn/mont.c", "  #  include \"../internal.h\"\n#include \"mont.inl\"\n"),
            CrateNativeFile("crypto/bn/mont.inl", "\n"),
            CrateNativeFile("third_party/asm/adx_mul.S", "#include <demo-core/asm_base.h>\n"),
            CrateNativeFile("third_party/LICENSE"),
            CrateNativeFile("LICENSE"),
            CrateNativeFile("docs/LICENSE-docs"),
            CrateNativeFile("src/lib.rs"),
            CrateNativeFile("build.rs"),
            CrateNativeFile("crypto/bn/asm/mont.pl"),
        )

    @Test
    fun aCrateWithNothingToCompileHasNoPlan() {
        val plan = planCrateNativeSources(listOf(CrateNativeFile("include/demo.h", "#include <stdint.h>\n"), CrateNativeFile("src/lib.rs")))
        assertTrue(plan.isEmpty)
        assertEquals(emptyList(), plan.units)
        assertEquals(emptyList(), plan.problems)
    }

    @Test
    fun aFolderIncludedFromIsWrittenAtTheTopAndEveryOtherFileKeepsItsPath() {
        val plan = planCrateNativeSources(crate)
        assertEquals(emptyList(), plan.problems)
        assertEquals(listOf("include", "pregenerated"), plan.includeRoots)
        assertEquals(
            mapOf(
                "crypto/bn/mont.c" to "crypto/bn/mont.c",
                "crypto/bn/mont.inl" to "crypto/bn/mont.inl",
                "crypto/internal.h" to "crypto/internal.h",
                "crypto/mem.c" to "crypto/mem.c",
                "include/demo-core/asm_base.h" to "demo-core/asm_base.h",
                "include/demo-core/base.h" to "demo-core/base.h",
                "pregenerated/demo_generated/prefix.h" to "demo_generated/prefix.h",
                "pregenerated/demo_generated/prefix_asm.h" to "demo_generated/prefix_asm.h",
                "pregenerated/mul-linux64.S" to "mul-linux64.S",
                "pregenerated/mul-nasm.asm" to "mul-nasm.asm",
                "pregenerated/mul-nasm.o" to "mul-nasm.o",
                "third_party/LICENSE" to "third_party/LICENSE",
                "third_party/asm/adx_mul.S" to "third_party/asm/adx_mul.S",
            ),
            plan.destinations,
        )
    }

    @Test
    fun aLicenceBesideCarriedCIsCarriedAndTheOnesAtTheRootAndBesideNoCAreNot() {
        val plan = planCrateNativeSources(crate)
        assertEquals("third_party/LICENSE", plan.destinations["third_party/LICENSE"])
        assertFalse("LICENSE" in plan.destinations)
        assertFalse("docs/LICENSE-docs" in plan.destinations)
    }

    @Test
    fun eachCSourceAndEachAssemblySourceBelowTheTopGetsAUnitOfItsOwn() {
        val plan = planCrateNativeSources(crate)
        assertEquals(
            listOf(
                "csrc_crypto_bn_mont_wrapper.c",
                "csrc_crypto_mem_wrapper.c",
                "csrc_third_party_asm_adx_mul.S",
            ),
            plan.units.map { it.fileName },
        )
        assertEquals(
            "/* Compiles crypto/bn/mont.c by itself, as Cargo's build of the crate does. */\n#include \"crypto/bn/mont.c\"\n",
            plan.units[0].content,
        )
        assertEquals(
            "/* Compiles third_party/asm/adx_mul.S by itself, as Cargo's build of the crate does. */\n" +
                "#include \"third_party/asm/adx_mul.S\"\n",
            plan.units[2].content,
        )
        // The assembly that is at the top is compiled where it is.
        assertFalse(plan.units.any { "mul_linux64" in it.fileName })
    }

    @Test
    fun twoFilesThatWouldBeWrittenToOnePathAreAProblemAndSoIsAHeaderFoundInTwoFolders() {
        val onePath =
            planCrateNativeSources(
                listOf(
                    CrateNativeFile("a.c", "#include <lib/x.h>\n"),
                    CrateNativeFile("include/lib/x.h", "\n"),
                    CrateNativeFile("include/lib/y.h", "\n"),
                    CrateNativeFile("lib/y.h", "\n"),
                ),
            )
        assertEquals(listOf("include/lib/y.h and lib/y.h would both be written to lib/y.h"), onePath.problems)

        val twoFolders =
            planCrateNativeSources(
                listOf(
                    CrateNativeFile("a.c", "#include <lib/x.h>\n"),
                    CrateNativeFile("include/lib/x.h", "\n"),
                    CrateNativeFile("generated/lib/x.h", "\n"),
                ),
            )
        assertEquals(
            listOf("a.c includes lib/x.h, which the crate has at generated/lib/x.h, include/lib/x.h"),
            twoFolders.problems,
        )
    }

    @Test
    fun anIncludeThatIsNoLongerFoundOnceItsFolderIsAtTheTopIsAProblem() {
        val plan =
            planCrateNativeSources(
                listOf(
                    CrateNativeFile("crypto/b.c", "#include <gen_h/p.h>\n"),
                    CrateNativeFile("crypto/x.h", "\n"),
                    CrateNativeFile("gen/gen_h/p.h", "\n"),
                    CrateNativeFile("gen/a.S", "#include \"../crypto/x.h\"\n"),
                ),
            )
        assertEquals(
            listOf("gen/a.S includes ../crypto/x.h, which is not found once crypto/x.h is at crypto/x.h"),
            plan.problems,
        )
    }

    @Test
    fun includeLinesAreReadWithEitherQuoteAndWithSpaces() {
        assertEquals(
            listOf("a/b.h", "c.h", "d.inl"),
            scanIncludeTargets(
                "#include <a/b.h>\n" +
                    "  #  include \"c.h\"   // why\n" +
                    "#include\t\"d.inl\"\n" +
                    "#include MACRO_NAMED\n" +
                    "// #include <no.h>\n" +
                    "#define X \"#include <no.h>\"\n",
            ),
        )
    }

    @Test
    fun aNameWithABodyOrAValueIsDefinedAndADeclarationIsNot() {
        val names = CDefinedNames()
        scanCDefinedNames(
            """
            #include <string.h>
            /* uint64_t in_a_comment(void) { } */
            uint64_t demo_mul(uint64_t a, uint64_t b) { return a * b; }
            static int helper(int x) { return x; }
            void *memcpy(void *, const void *, size_t);
            extern int demo_flag;
            int demo_ready = 0;
            uint32_t demo_caps[4] = {0};
            const char *demo_name;
            const char *const demo_text = "int in_a_string = 1;";
            struct demo_state;
            typedef int demo_int;
            RING_NOINLINE // why
            __attribute__((target("adx,bmi2")))
            void demo_adx(uint8_t out[32], const uint8_t scalar[32]) {
              memcpy(out, scalar, 32);
              int local = 0;
            }
            """.trimIndent(),
            isAssembly = false,
            into = names,
        )
        assertEquals(setOf("demo_mul", "demo_ready", "demo_caps", "demo_name", "demo_text", "demo_adx"), names.defined)
    }

    @Test
    fun assemblyDefinesTheNamesItsGloblLinesGive() {
        val names = CDefinedNames()
        scanCDefinedNames(
            "#include <demo-core/asm_base.h>\n.text\n.globl demo_fast\n.hidden demo_fast\n  .global\t_demo_apple\n.private_extern _demo_apple\n" +
                "demo_local:\n\tret\n",
            isAssembly = true,
            into = names,
        )
        assertEquals(setOf("demo_fast", "_demo_apple"), names.defined)
        assertEquals(setOf("demo_fast", "_demo_apple", "demo_apple"), names.linkerNames())
    }

    @Test
    fun aDefinedNameIsFoundUnderTheNameAHeaderRenamesItTo() {
        val names = CDefinedNames()
        scanCDefinedNames("uint64_t mul(uint64_t a, uint64_t b) { return a * b; }\n", isAssembly = false, into = names)
        scanCDefinedNames(".globl _mul_asm\n", isAssembly = true, into = names)
        scanCDefinedNames(
            "#define mul demo_0_1_0_mul\n#  define _mul_asm _demo_0_1_0_mul_asm\n#define unused demo_0_1_0_unused\n#define CALL(x) g\n#define TWO a b\n",
            isAssembly = false,
            into = names,
        )
        val found = names.linkerNames()
        assertTrue("demo_0_1_0_mul" in found)
        assertTrue("demo_0_1_0_mul_asm" in found)
        assertFalse("demo_0_1_0_unused" in found)
        assertFalse("g" in found)
        assertFalse("a" in found)
    }

    @Test
    fun theDefinitionFileNamesTheAssemblysArchiveAndOneForEachCUnit() {
        assertEquals(
            "# The crate's own C and assembly, compiled from this folder: no declarations, only what the bindings link.\n" +
                "package = io.github.kotlinmania.demo.csrc.cinterop\n" +
                "staticLibraries = demo_wrapper.a csrc_crypto_bn_mont_wrapper.a csrc_crypto_mem_wrapper.a\n",
            buildCrateNativeDefContent("io.github.kotlinmania.demo", "demo", planCrateNativeSources(crate)),
        )
        assertEquals("DemoCsrc.def", crateNativeDefFileName("Demo"))
    }

    @Test
    fun anArchitecturesWrapperIsCompiledForThatArchitectureAlone() {
        assertEquals("defined(__x86_64__) || defined(_M_X64)", cArchitectureConditionForSourceRoot("src/targets/x86_64/x86_64Main"))
        assertEquals("defined(__aarch64__) || defined(_M_ARM64)", cArchitectureConditionForSourceRoot("src/targets/aarch64/aarch64Main"))
        assertEquals(null, cArchitectureConditionForSourceRoot("src/common/commonMain"))
        assertEquals(null, cArchitectureConditionForSourceRoot(null))
        assertEquals("int f(void);\n", withinCArchitectureCondition("int f(void);\n", null, isHeader = false))
        assertEquals(
            "#if defined(__x86_64__) || defined(_M_X64)\nint f(void) { return 1; }\n#endif /* defined(__x86_64__) || defined(_M_X64) */\n",
            withinCArchitectureCondition("int f(void) { return 1; }\n", "defined(__x86_64__) || defined(_M_X64)", isHeader = false),
        )
        assertEquals(
            "#ifndef DEMO_H\n#define DEMO_H\n#if defined(__x86_64__) || defined(_M_X64)\n\nint f(void);\n\n" +
                "#endif /* defined(__x86_64__) || defined(_M_X64) */\n#endif /* DEMO_H */\n",
            withinCArchitectureCondition(
                "#ifndef DEMO_H\n#define DEMO_H\n\nint f(void);\n\n#endif /* DEMO_H */\n",
                "defined(__x86_64__) || defined(_M_X64)",
                isHeader = true,
            ),
        )
    }

    @Test
    fun endToEndACratesCIsWrittenIntoThePortByteForByte() {
        val root = KmPath("build/test-scratch/crate-native-sources-test")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            val demoRepo = KmPath(root, "ws/demo-kotlin")
            writeFile(
                KmPath(demoRepo, "gradle.properties"),
                "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.version=0.1.0\n" +
                    "project.namespace=io.github.kotlinmania.demo\nproject.features=\n" +
                    "project.dependencies.commonMainBundle=demo-commonMain\n",
            )
            writeFile(
                KmPath(demoRepo, "gradle/libs.versions.toml"),
                "[versions]\nkotlin = \"2.4.21\"\n\n[libraries]\n\n[bundles]\ndemo-commonMain = [\n]\n",
            )
            val crateRoot = KmPath(demoRepo, "tmp/demo")
            writeFile(KmPath(crateRoot, "Cargo.toml"), "[package]\nname = \"demo\"\nversion = \"0.1.0\"\n")
            writeFile(KmPath(crateRoot, "src/lib.rs"), "pub fn one() -> u32 {\n    1\n}\n")
            for (file in crate) {
                file.text?.let { writeFile(KmPath(crateRoot, file.path), it) }
            }
            // Not text in any encoding: it has to arrive as it left.
            val objectBytes = byteArrayOf(0x64, 0x86.toByte(), 0x00, 0xFF.toByte(), 0xFE.toByte(), 0x0A, 0x0D, 0x00)
            SystemFileSystem.writeBytes(KmPath(crateRoot, "pregenerated/mul-nasm.o"), objectBytes)
            writeFile(KmPath(crateRoot, "pregenerated/mul-nasm.asm"), "%include \"demo_generated/prefix_nasm.inc\"\n")
            writeFile(KmPath(crateRoot, "crypto/bn/asm/mont.pl"), "#!/usr/bin/env perl\n")
            writeFile(KmPath(crateRoot, "third_party/LICENSE"), "The licence of what third_party holds.\n")
            writeFile(KmPath(crateRoot, "LICENSE"), "The crate's licence.\n")

            val reported = mutableListOf<String>()
            // The crate's sources and its tests are given, as a port's regeneration gives them: the crate is one.
            writeFile(KmPath(crateRoot, "tests/one.rs"), "#[test]\nfn one_is_one() {\n    assert_eq!(1, 1);\n}\n")
            runSingleFileCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        "-o",
                        demoRepo.toString(),
                        KmPath(crateRoot, "src").toString(),
                        KmPath(crateRoot, "tests").toString(),
                    ),
                report = { reported += it },
            )

            val folder = KmPath(demoRepo, "src/native/interop/cinterop")
            assertEquals("#include \"internal.h\"\n#include <string.h>\n", readKmFileText(KmPath(folder, "crypto/mem.c")))
            assertEquals("#include <demo_generated/prefix.h>\n#include <stdint.h>\n", readKmFileText(KmPath(folder, "demo-core/base.h")))
            assertEquals("#define mul demo_0_1_0_mul\n", readKmFileText(KmPath(folder, "demo_generated/prefix.h")))
            assertEquals("#include <demo-core/asm_base.h>\n", readKmFileText(KmPath(folder, "mul-linux64.S")))
            assertContentEquals(objectBytes, SystemFileSystem.readBytes(KmPath(folder, "mul-nasm.o")))
            assertEquals(
                "/* Compiles crypto/mem.c by itself, as Cargo's build of the crate does. */\n#include \"crypto/mem.c\"\n",
                readKmFileText(KmPath(folder, "csrc_crypto_mem_wrapper.c")),
            )
            assertTrue(SystemFileSystem.exists(KmPath(folder, "csrc_third_party_asm_adx_mul.S")))
            // What the crate's build runs to make its sources is not carried: the port has what it made.
            assertFalse(SystemFileSystem.exists(KmPath(folder, "crypto/bn/asm/mont.pl")))
            assertFalse(SystemFileSystem.exists(KmPath(folder, "include")))
            val said = reported.filter { it.startsWith("crate C [") }
            assertEquals(1, said.size, reported.joinToString("\n"))
            assertTrue(said[0].startsWith("crate C [13 files, 3 units] -> "), said[0])
            assertEquals("The licence of what third_party holds.\n", readKmFileText(KmPath(folder, "third_party/LICENSE")))
            assertFalse(SystemFileSystem.exists(KmPath(folder, "LICENSE")))
            assertTrue(said[0].endsWith("demo-kotlin/src/native/interop/cinterop"), said[0])
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }

    @Test
    fun endToEndABindingCallsTheCratesOwnCAndAnArchitecturesWrapperIsCompiledForItAlone() {
        val root = KmPath("build/test-scratch/crate-native-calls-test")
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
                KmPath(crateRoot, "src/lib.rs"),
                """
                extern "C" {
                    #[link_name = "demo_0_1_0_mul"]
                    fn mul(a: u64, b: u64) -> u64;
                    fn getpid() -> i32;
                }

                pub fn product(a: u64, b: u64) -> u64 {
                    unsafe { mul(a, b) }
                }

                pub fn process() -> i32 {
                    unsafe { getpid() }
                }

                #[cfg(target_arch = "x86_64")]
                pub mod fast;
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(crateRoot, "src/fast.rs"),
                """
                extern "C" {
                    #[link_name = "demo_0_1_0_mul_adx"]
                    fn mul_adx(a: u64, b: u64) -> u64;
                }

                pub fn product_adx(a: u64, b: u64) -> u64 {
                    unsafe { mul_adx(a, b) }
                }
                """.trimIndent() + "\n",
            )
            writeFile(KmPath(crateRoot, "include/demo-core/base.h"), "#include <demo_generated/prefix.h>\n#include <stdint.h>\n")
            writeFile(
                KmPath(crateRoot, "pregenerated/demo_generated/prefix.h"),
                "#define mul demo_0_1_0_mul\n#define mul_adx demo_0_1_0_mul_adx\n",
            )
            writeFile(
                KmPath(crateRoot, "crypto/mul.c"),
                "#include <demo-core/base.h>\n#include <unistd.h>\nuint64_t mul(uint64_t a, uint64_t b) { (void)getpid(); return a * b; }\n",
            )
            writeFile(KmPath(crateRoot, "pregenerated/mul_adx-elf.S"), "#include <demo-core/base.h>\n.globl mul_adx\nmul_adx:\n\tret\n")

            val reported = mutableListOf<String>()
            runSingleFileCommand(
                args = arrayOf("-r", "--force", "-o", demoRepo.toString(), KmPath(crateRoot, "src").toString()),
                report = { reported += it },
            )

            val folder = KmPath(demoRepo, "src/native/interop/cinterop")
            val written = SystemFileSystem.list(folder).map { it.name }.sorted()
            val listing = written.joinToString(", ") + "\n" + reported.joinToString("\n")
            fun wrapperWith(needle: String, suffix: String): String {
                val name =
                    written.firstOrNull { !it.startsWith("csrc_") && it.endsWith(suffix) && needle in readKmFileText(KmPath(folder, it)) }
                        ?: error("no $suffix with $needle among: $listing")
                return readKmFileText(KmPath(folder, name))
            }

            // The function the crate's C defines is declared and called; nothing looks it up.
            val shared = wrapperWith("demo_0_1_0_mul(", "_wrapper.c")
            assertTrue("extern uint64_t demo_0_1_0_mul(uint64_t, uint64_t);" in shared, shared)
            assertFalse("\"demo_0_1_0_mul\"" in shared, shared)
            assertFalse(shared.startsWith("#if defined(__x86_64__)"), shared)
            // The one the crate only calls is the system's, and is not declared as the crate's.
            assertFalse("extern int32_t getpid" in shared, shared)

            // The x86_64 module's wrapper and header are compiled for x86_64 alone.
            val fast = wrapperWith("demo_0_1_0_mul_adx(", "_wrapper.c")
            assertTrue(fast.startsWith("#if defined(__x86_64__) || defined(_M_X64)\n"), fast)
            assertTrue(fast.endsWith("#endif /* defined(__x86_64__) || defined(_M_X64) */\n"), fast)
            assertTrue("extern uint64_t demo_0_1_0_mul_adx(uint64_t, uint64_t);" in fast, fast)
            assertFalse("dlsym" in fast, fast)
            val fastHeader = wrapperWith("MulAdx", "_wrapper.h")
            assertTrue("#if defined(__x86_64__) || defined(_M_X64)\n" in fastHeader, fastHeader)
            assertTrue(fastHeader.trimEnd().endsWith("_WRAPPER_H */"), fastHeader)

            // One definition file links what the build makes of the crate's C.
            assertEquals(
                "# The crate's own C and assembly, compiled from this folder: no declarations, only what the bindings link.\n" +
                    "package = io.github.kotlinmania.demo.csrc.cinterop\n" +
                    "staticLibraries = demo_wrapper.a csrc_crypto_mul_wrapper.a\n",
                readKmFileText(KmPath(folder, "DemoCsrc.def")),
            )
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }
}
