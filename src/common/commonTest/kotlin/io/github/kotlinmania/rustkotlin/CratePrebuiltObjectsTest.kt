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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.github.kotlinmania.io.files.Path as KmPath

/** An object a crate ships already assembled is linked for the target its header names. */
class CratePrebuiltObjectsTest {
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

    /** The first bytes of a COFF file: its machine, its count of sections and the size of its optional header. */
    private fun coffHeader(machine: Int, sections: Int = 6, optionalHeaderSize: Int = 0): ByteArray {
        val header = ByteArray(24)

        fun put(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }
        put(0, machine)
        put(2, sections)
        put(16, optionalHeaderSize)
        return header
    }

    private val windowsX64 = CratePrebuiltObjectTarget(os = "windows", architecture = "x86_64")
    private val windowsX86 = CratePrebuiltObjectTarget(os = "windows", architecture = "x86")

    @Test
    fun aCoffObjectSaysItIsForWindowsAndWhichMachine() {
        assertEquals(windowsX64, cratePrebuiltObjectTarget(coffHeader(0x8664)))
        assertEquals(windowsX86, cratePrebuiltObjectTarget(coffHeader(0x014C)))
        assertEquals(CratePrebuiltObjectTarget("windows", "aarch64"), cratePrebuiltObjectTarget(coffHeader(0xAA64)))
        assertEquals("mingw_x64", windowsX64.konanTargetName)
        assertNull(windowsX86.konanTargetName)
        assertNull(CratePrebuiltObjectTarget("windows", "aarch64").konanTargetName)
    }

    @Test
    fun whatIsNotACoffObjectHasNoReading() {
        val elf = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()) + ByteArray(20)
        assertNull(cratePrebuiltObjectTarget(elf))
        assertNull(cratePrebuiltObjectTarget(byteArrayOf(0x64, 0x86.toByte())))
        assertNull(cratePrebuiltObjectTarget(ByteArray(24)))
        // A linked image has an optional header; a header with no sections is not an object's.
        assertNull(cratePrebuiltObjectTarget(coffHeader(0x8664, optionalHeaderSize = 240)))
        assertNull(cratePrebuiltObjectTarget(coffHeader(0x8664, sections = 0)))
    }

    @Test
    fun anObjectGoesIntoTheFolderOfTheTargetItIsFor() {
        val plan =
            planCrateNativeSources(
                listOf(
                    CrateNativeFile("crypto/mul.c", "#include <demo/base.h>\n"),
                    CrateNativeFile("include/demo/base.h", "#include <stdint.h>\n"),
                    CrateNativeFile("pregenerated/mul-elf.S", ""),
                    CrateNativeFile("pregenerated/mul-nasm.asm"),
                    CrateNativeFile("pregenerated/mul-nasm.o", prebuiltFor = windowsX64),
                    CrateNativeFile("pregenerated/mul-win32n.o", prebuiltFor = windowsX86),
                    CrateNativeFile("pregenerated/unknown.o"),
                ),
            )
        assertEquals(emptyList(), plan.problems)
        assertEquals("targets/mingw_x64/mul-nasm.o", plan.destinations["pregenerated/mul-nasm.o"])
        // No Kotlin/Native target is Windows on 32-bit x86, and one header says nothing: both keep their place.
        assertEquals("pregenerated/mul-win32n.o", plan.destinations["pregenerated/mul-win32n.o"])
        assertEquals("pregenerated/unknown.o", plan.destinations["pregenerated/unknown.o"])
        assertEquals("pregenerated/mul-nasm.asm", plan.destinations["pregenerated/mul-nasm.asm"])
        assertEquals(
            listOf(
                CratePrebuiltObject("targets/mingw_x64/mul-nasm.o", windowsX64),
                CratePrebuiltObject("pregenerated/mul-win32n.o", windowsX86),
            ),
            plan.prebuiltObjects,
        )
        assertEquals(listOf(CratePrebuiltObject("targets/mingw_x64/mul-nasm.o", windowsX64)), plan.linkedPrebuiltObjects)
    }

    @Test
    fun twoObjectsOfOneNameForOneTargetAreAProblem() {
        val plan =
            planCrateNativeSources(
                listOf(
                    CrateNativeFile("crypto/mul.c", ""),
                    CrateNativeFile("a/mul-nasm.o", prebuiltFor = windowsX64),
                    CrateNativeFile("b/mul-nasm.o", prebuiltFor = windowsX64),
                ),
            )
        assertEquals(listOf("a/mul-nasm.o and b/mul-nasm.o would both be written to targets/mingw_x64/mul-nasm.o"), plan.problems)
    }

    @Test
    fun theDefinitionFileNamesTheArchiveThatTakesTheObjects() {
        val plan =
            planCrateNativeSources(
                listOf(
                    CrateNativeFile("crypto/mul.c", ""),
                    CrateNativeFile("pregenerated/mul-nasm.o", prebuiltFor = windowsX64),
                ),
            )
        assertEquals(
            "# The crate's own C and assembly, compiled from this folder: no declarations, only what the bindings link.\n" +
                "package = io.github.kotlinmania.demo.csrc.cinterop\n" +
                "staticLibraries = demo_wrapper.a csrc_crypto_mul_wrapper.a\n",
            buildCrateNativeDefContent("io.github.kotlinmania.demo", "demo", plan),
        )
    }

    @Test
    fun theAddonLinksTheObjectsWhereTheCrateHasThemAndCompilesTheAssemblyElsewhere() {
        assertEquals("win" to "x64", napiPlatformOf(windowsX64))
        assertEquals("win" to "arm64", napiPlatformOf(CratePrebuiltObjectTarget("windows", "aarch64")))
        assertNull(napiPlatformOf(windowsX86))

        val sources = listOf("../src/demo_napi_module.cpp", "../../../native/interop/cinterop/csrc_crypto_mul_wrapper.c")
        val includeDirs = listOf("../../../native/interop/cinterop")
        // With no objects the file is what it was.
        assertEquals(
            buildNapiBindingGypContent("demo", sources, includeDirs),
            buildNapiBindingGypContent("demo", sources, includeDirs, assemblySources = emptyList(), prebuiltObjects = emptyList()),
        )

        val gyp =
            buildNapiBindingGypContent(
                "demo",
                sources,
                includeDirs,
                assemblySources = listOf("../../../native/interop/cinterop/mul-elf.S"),
                prebuiltObjects =
                    listOf(
                        NapiPrebuiltObjects(
                            os = "win",
                            arch = "x64",
                            paths =
                                listOf(
                                    "../../../native/interop/cinterop/targets/mingw_x64/add-nasm.o",
                                    "../../../native/interop/cinterop/targets/mingw_x64/mul-nasm.o",
                                ),
                        ),
                    ),
            )
        val conditions =
            """
              "conditions": [
                [
                  "OS=='linux'",
                  {
                    "libraries": [ "-lm" ]
                  }
                ],
                [
                  "OS=='win'",
                  {
                    "conditions": [
                      [
                        "target_arch=='x64'",
                        {
                          "libraries": [
                            "../../../native/interop/cinterop/targets/mingw_x64/add-nasm.o",
                            "../../../native/interop/cinterop/targets/mingw_x64/mul-nasm.o"
                          ]
                        },
                        {
                          "sources": [
                            "../../../native/interop/cinterop/mul-elf.S"
                          ]
                        }
                      ]
                    ]
                  },
                  {
                    "sources": [
                      "../../../native/interop/cinterop/mul-elf.S"
                    ]
                  }
                ]
              ],
"""
        assertTrue(conditions.trimStart('\n').replace("\n        ", "\n").removePrefix("        ") in gyp, gyp)
        // The assembly is in no list that every platform compiles.
        assertFalse("mul-elf.S" in gyp.substringBefore("\"conditions\""), gyp)
    }

    @Test
    fun endToEndAnObjectIsWrittenUnderItsTargetAndNamedForTheAddon() {
        val root = KmPath("build/test-scratch/crate-prebuilt-objects-test")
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
                    fn demo_mul(a: u64, b: u64) -> u64;
                }

                pub fn product(a: u64, b: u64) -> u64 {
                    unsafe { demo_mul(a, b) }
                }
                """.trimIndent() + "\n",
            )
            writeFile(KmPath(crateRoot, "include/demo/base.h"), "#include <stdint.h>\n")
            writeFile(KmPath(crateRoot, "crypto/glue.c"), "#include <demo/base.h>\nuint64_t demo_glue(void) { return 1; }\n")
            writeFile(
                KmPath(crateRoot, "pregenerated/mul-elf.S"),
                "#if defined(__ELF__)\n.text\n.globl demo_mul\ndemo_mul:\n    ret\n#endif\n",
            )
            writeFile(KmPath(crateRoot, "pregenerated/mul-nasm.asm"), "global demo_mul\ndemo_mul:\n    ret\n")
            val object64 = coffHeader(0x8664) + ByteArray(40) { it.toByte() }
            val object32 = coffHeader(0x014C) + ByteArray(40) { (it * 3).toByte() }
            SystemFileSystem.writeBytes(KmPath(crateRoot, "pregenerated/mul-nasm.o"), object64)
            SystemFileSystem.writeBytes(KmPath(crateRoot, "pregenerated/mul-win32n.o"), object32)

            val reported = mutableListOf<String>()
            runSingleFileCommand(
                args = arrayOf("-r", "--force", "-o", demoRepo.toString(), KmPath(crateRoot, "src").toString()),
                report = { reported += it },
            )
            val log = reported.joinToString("\n")

            val nativeFolder = KmPath(demoRepo, "src/native/interop/cinterop")
            assertContentEquals(object64, SystemFileSystem.readBytes(KmPath(nativeFolder, "targets/mingw_x64/mul-nasm.o")), log)
            assertFalse(SystemFileSystem.exists(KmPath(nativeFolder, "mul-nasm.o")), log)
            assertFalse(SystemFileSystem.exists(KmPath(nativeFolder, "pregenerated/mul-nasm.o")), log)
            assertContentEquals(object32, SystemFileSystem.readBytes(KmPath(nativeFolder, "pregenerated/mul-win32n.o")), log)
            assertTrue("crate prebuilt objects [1 for mingw_x64] -> " in log, log)
            assertTrue("note: 1 prebuilt objects are for a target Kotlin/Native does not have: carried, linked nowhere" in log, log)

            val def = readKmFileText(KmPath(nativeFolder, "DemoCsrc.def"))
            assertTrue("staticLibraries = demo_wrapper.a csrc_crypto_glue_wrapper.a" in def, def)

            val gyp = readKmFileText(KmPath(demoRepo, "src/js/node-demo/dist/binding.gyp"))
            assertTrue("\"OS=='win'\"" in gyp, gyp)
            assertTrue("\"target_arch=='x64'\"" in gyp, gyp)
            assertTrue("\"../../../native/interop/cinterop/targets/mingw_x64/mul-nasm.o\"" in gyp, gyp)
            assertFalse("mul-win32n.o" in gyp, gyp)
            assertFalse(".S\"" in gyp.substringBefore("\"conditions\""), gyp)
            assertEquals(2, gyp.split("\"../../../native/interop/cinterop/csrc_pregenerated_mul_elf.S\"").size - 1, gyp)
            assertTrue("\"../../../native/interop/cinterop/csrc_crypto_glue_wrapper.c\"" in gyp.substringBefore("\"conditions\""), gyp)
        } finally {
            deleteTree(root)
            clearCargoDiscoveryCache()
        }
    }
}
