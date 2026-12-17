package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ForeignReferenceMarshallingTest {
    private val header =
        FileHeaderContext(
            portLintSourcePath = "poly.rs",
            packageName = "io.github.kotlinmania.probe.poly",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.probe",
            crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            projectFfiName = "probe",
            isBatchCrateOutput = true,
        )

    private val source =
        """
        #[repr(C)]
        pub struct State {
            pub r0: u32,
            pub r1: u32,
            pub key: [u8; 16],
        }

        extern "C" {
            fn probe_update(state: &mut State, input: *const u8, len: usize) -> i32;
            fn probe_finish(state: &mut State, mac: &mut [u8; 16]);
        }
        """.trimIndent()

    private val rendered by lazy { renderSingleKotlinFile(source, header) }

    private val callingActuals by lazy {
        rendered.companionFiles.filter {
            it.kind == CompanionInteropKind.JvmKotlinActuals ||
                it.kind == CompanionInteropKind.AndroidKotlinActuals ||
                it.kind == CompanionInteropKind.NativeKotlinActuals ||
                it.kind == CompanionInteropKind.JsKotlinActuals
        }
    }

    /** One `actual` function: from its line to the brace that closes it at the left margin. */
    private fun function(content: String, name: String): String {
        val start = content.indexOf("actual fun $name(")
        assertTrue(start >= 0, "$name is declared in:\n$content")
        val end = content.indexOf("\n}", start)
        return content.substring(start, if (end < 0) content.length else end + 2)
    }

    @Test
    fun aStructTakenByMutableReferenceIsCopiedToNativeMemoryAndReadBackIntoTheObject() {
        assertEquals(4, callingActuals.size, callingActuals.map { it.relativePath }.toString())
        for (file in callingActuals) {
            val body = function(file.content, "probeUpdate")
            val expected =
                listOf(
                    "val stateLayout = State.TYPE_LAYOUT",
                    "stateAddr = kmAlloc(stateSize, stateAlign)",
                    "stateLayout.writeNative(stateAddr, state)",
                    "val kmResult = ",
                    "val stateAfter = stateLayout.readNative(stateAddr)",
                    "state.r0 = stateAfter.r0",
                    "state.r1 = stateAfter.r1",
                    "state.key = stateAfter.key",
                    "return kmResult",
                    "if (stateAddr != 0L) kmDealloc(stateAddr, stateSize, stateAlign)",
                )
            var from = 0
            for (line in expected) {
                val at = body.indexOf(line, from)
                assertTrue(at >= 0, "${file.relativePath}: `$line` in order in\n$body")
                from = at
            }
            assertContains(body, "} finally {")
        }
    }

    @Test
    fun cIsGivenTheAddressOfTheCopyNotAnAddressOfTheObject() {
        val jvm = rendered.companionFiles.single { it.kind == CompanionInteropKind.JvmKotlinActuals }.content
        assertContains(function(jvm, "probeUpdate"), "PolyJniBridge.probePolyProbeUpdate(stateAddr, input.rawAddress, len.toLong())")
        val native = rendered.companionFiles.single { it.kind == CompanionInteropKind.NativeKotlinActuals }.content
        assertContains(function(native, "probeUpdate"), "probePolyProbeUpdate(stateAddr.toCPointer<ByteVar>(), input.rawAddress.toCPointer<ByteVar>(), len.toULong())")
        for (file in callingActuals) {
            assertFalse("state.rawAddress" in file.content, file.relativePath)
            assertFalse("mac.rawAddress" in file.content, file.relativePath)
            assertFalse("value.rawAddress" in file.content, file.relativePath)
        }
    }

    @Test
    fun aFixedArrayTakenByMutableReferenceIsCopiedOutAndBackIntoTheSameArray() {
        for (file in callingActuals) {
            val body = function(file.content, "probeFinish")
            assertContains(body, "val macLayout = PrimitiveArrayLayouts.uByteArray(mac.size)", message = file.relativePath)
            assertContains(body, "macLayout.writeNative(macAddr, mac)", message = file.relativePath)
            assertContains(body, "macAfter.copyInto(mac)", message = file.relativePath)
            // Both copies are freed, the later one first.
            val freeMac = body.indexOf("kmDealloc(macAddr, macSize, macAlign)")
            val freeState = body.indexOf("kmDealloc(stateAddr, stateSize, stateAlign)")
            assertTrue(freeMac in 0 until freeState, "${file.relativePath}\n$body")
            assertContains(file.content, "import io.github.kotlinmania.rustlang.core.intrinsics.kmAlloc")
            assertContains(file.content, "import io.github.kotlinmania.rustlang.core.intrinsics.kmDealloc")
            assertContains(file.content, "import io.github.kotlinmania.rustlang.core.mem.PrimitiveArrayLayouts")
        }
    }

    @Test
    fun aFunctionThatTakesAnObjectWithNoLayoutIsNotTranslatedAndNoBodyStandsInForIt() {
        // A struct that holds a `Vec` is not one value in memory with a layout C could read.
        val unlaidOut =
            """
            pub struct Holder {
                pub items: Vec<u8>,
            }

            extern "C" {
                fn probe_holder(value: &mut Holder);
            }
            """.trimIndent()
        val failure = assertFailsWith<UncarriedForeignItemException> { renderSingleKotlinFile(unlaidOut, header) }
        assertContains(failure.message.orEmpty(), "probeHolder")
        assertContains(failure.message.orEmpty(), "parameter value: Holder")
    }

    @Test
    fun aTransparentNewtypeOverAnArrayDeclaredInAnotherFileIsCopiedAsItsArray() {
        val sourceRoot = "/crate/src"
        val output =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", sourceRoot),
                sources =
                    mapOf(
                        "$sourceRoot/lib.rs" to "mod ffi;\nmod clmul;\n",
                        "$sourceRoot/ffi.rs" to
                            """
                            pub type Block = [u8; 16];

                            #[repr(transparent)]
                            pub struct Xi(pub Block);
                            """.trimIndent(),
                        "$sourceRoot/clmul.rs" to
                            """
                            use crate::ffi::Xi;

                            extern "C" {
                                fn gcm_gmult_clmul(xi: &mut Xi, h: *const u8);
                            }
                            """.trimIndent(),
                    ),
                dirRoot = sourceRoot,
                metadataStripPrefix = "$sourceRoot/",
            )
        val jvm = output.entries.single { it.key.endsWith("ClmulJvmActuals.kt") }.value
        val body = function(jvm, "gcmGmultClmul")
        assertContains(body, "val xiValue = xi.")
        assertContains(body, "val xiLayout = PrimitiveArrayLayouts.uByteArray(xiValue.size)")
        assertContains(body, "xiLayout.writeNative(xiAddr, xiValue)")
        assertContains(body, " = xiAfter")
        assertFalse("xi.rawAddress" in jvm, jvm)
    }

    private val sharedSource =
        """
        #[repr(C)]
        pub struct Key {
            pub rounds: u32,
            pub words: [u32; 4],
        }

        extern "C" {
            fn probe_init(out: &mut [u8; 16], key: &Key, seed: &[u8; 32]);
        }

        pub fn run(out: &mut [u8; 16], key: &Key, seed: &[u8; 32]) {
            unsafe { probe_init(out, key, seed) }
        }
        """.trimIndent()

    @Test
    fun aSharedReferenceIsDeclaredWithTheObjectItsCallersHoldAndCopiedInOnly() {
        val shared = renderSingleKotlinFile(sharedSource, header)

        // The caller passes the objects it holds, and the declaration takes them: no pointer type between the two.
        assertContains(shared.text, "expect fun probeInit(out: UByteArray, key: Key, seed: UByteArray)")
        assertContains(shared.text, "probeInit(out, key, seed)")

        val jvm = shared.companionFiles.single { it.kind == CompanionInteropKind.JvmKotlinActuals }.content
        val body = function(jvm, "probeInit")
        assertContains(body, "val keyLayout = Key.TYPE_LAYOUT")
        assertContains(body, "keyLayout.writeNative(keyAddr, key)")
        assertContains(body, "val seedLayout = PrimitiveArrayLayouts.uByteArray(seed.size)")
        assertContains(body, "PolyJniBridge.probePolyProbeInit(outAddr, keyAddr, seedAddr)")
        // C may write through `&mut` only: `out` is read back, `key` and `seed` are not.
        assertContains(body, "outAfter.copyInto(out)")
        assertFalse("keyAfter" in body, body)
        assertFalse("seedAfter" in body, body)
        assertContains(body, "if (keyAddr != 0L) kmDealloc(keyAddr, keySize, keyAlign)")
        assertContains(body, "if (seedAddr != 0L) kmDealloc(seedAddr, seedSize, seedAlign)")
    }

    @Test
    fun aStructDeclaredInAnotherFileIsCopiedThroughTheLayoutThatFileWrites() {
        val sourceRoot = "/crate/src"
        val output =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", sourceRoot),
                sources =
                    mapOf(
                        "$sourceRoot/lib.rs" to "mod ffi;\nmod hw;\n",
                        "$sourceRoot/ffi.rs" to
                            """
                            #[repr(C)]
                            pub struct Key {
                                pub rounds: u32,
                                pub words: [u32; 4],
                            }

                            """.trimIndent(),
                        "$sourceRoot/hw.rs" to
                            """
                            use crate::ffi::Key;

                            extern "C" {
                                fn hw_expand(key: &Key, out: &mut Key);
                            }
                            """.trimIndent(),
                    ),
                dirRoot = sourceRoot,
                metadataStripPrefix = "$sourceRoot/",
            )
        // The declaring file writes the layout this one names.
        assertContains(output.entries.single { it.key.endsWith("/ffi/Ffi.kt") }.value, "public fun typeLayout(): StructTypeLayout<Key> = TYPE_LAYOUT")
        assertContains(output.entries.single { it.key.endsWith("/hw/Hw.kt") }.value, "expect fun hwExpand(key: Key, out: Key)")

        val jvm = output.entries.single { it.key.endsWith("HwJvmActuals.kt") }.value
        val expand = function(jvm, "hwExpand")
        assertContains(expand, "val keyLayout = Key.typeLayout()")
        assertContains(expand, "keyLayout.writeNative(keyAddr, key)")
        assertContains(expand, "val outLayout = Key.typeLayout()")
        assertContains(expand, "out.rounds = outAfter.rounds")
        assertContains(expand, "out.words = outAfter.words")
        assertFalse("keyAfter" in expand, expand)
        assertContains(jvm, "import io.github.kotlinmania.sample.ffi.Key")
    }

    @Test
    fun aTransparentNewtypeOverAnArrayOfAnAliasedWordIsCopiedAsThatArray() {
        // ring 0.17.14: `N0([Limb; 2])`, where `Limb` is an alias that ends at `u64`, taken by `&N0`.
        val sourceRoot = "/crate/src"
        val output =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", sourceRoot),
                sources =
                    mapOf(
                        "$sourceRoot/lib.rs" to "mod limb;\nmod n0;\nmod mont;\n",
                        "$sourceRoot/limb.rs" to "type CompilerWord = u64;\npub type Limb = CompilerWord;\n",
                        "$sourceRoot/n0.rs" to
                            """
                            use crate::limb::Limb;

                            #[repr(transparent)]
                            pub struct N0([Limb; 2]);
                            """.trimIndent(),
                        "$sourceRoot/mont.rs" to
                            """
                            use crate::{limb::Limb, n0::N0};

                            extern "C" {
                                fn bn_mul_mont(r: *mut Limb, a: *const Limb, n0: &N0, num: usize);
                            }
                            """.trimIndent(),
                    ),
                dirRoot = sourceRoot,
                metadataStripPrefix = "$sourceRoot/",
            )
        assertContains(output.entries.single { it.key.endsWith("/mont/Mont.kt") }.value, "expect fun bnMulMont(r: MutPtr, a: ConstPtr, n0: N0, num: Usize)")
        val body = function(output.entries.single { it.key.endsWith("MontJvmActuals.kt") }.value, "bnMulMont")
        assertContains(body, "val n0Value = n0.value")
        assertContains(body, "val n0Layout = PrimitiveArrayLayouts.uLongArray(n0Value.size)")
        assertContains(body, "MontJniBridge.sampleMontBnMulMont(r.rawAddress, a.rawAddress, n0Addr, num.toLong())")
        assertFalse("n0After" in body, body)
    }

    @Test
    fun aGenericStructIsTheIntegerItHoldsWhereTransparentAndIsCopiedByItsLayoutWhereNot() {
        val sourceRoot = "/crate/src"
        val output =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", sourceRoot),
                sources =
                    mapOf(
                        "$sourceRoot/lib.rs" to "mod bits;\nmod vp;\n",
                        "$sourceRoot/bits.rs" to
                            """
                            #[repr(transparent)]
                            pub struct BitLength<T = usize>(T);

                            #[repr(C)]
                            pub struct Span<T = usize>(T, T);
                            """.trimIndent(),
                        "$sourceRoot/vp.rs" to
                            """
                            use crate::bits::{BitLength, Span};
                            use core::ffi::c_int;

                            extern "C" {
                                fn set_encrypt_key(user_key: *const u8, bits: BitLength<c_int>, key: *mut u8) -> c_int;
                                fn set_span(span: Span<c_int>) -> c_int;
                            }
                            """.trimIndent(),
                    ),
                dirRoot = sourceRoot,
                metadataStripPrefix = "$sourceRoot/",
            )
        val actuals = output.filter { (path, content) -> path.endsWith("Actuals.kt") && "actual fun setEncryptKey" in content }

        assertEquals(6, actuals.size, "one for each platform: ${actuals.keys}")
        for ((path, content) in actuals) {
            assertContains(content, "bits.value", message = path)
            assertFalse("BitLength.typeLayout" in content, path)
            assertContains(content, "Span.typeLayout<CInt>(PrimitiveLayouts.C_INT)", message = path)
            assertContains(content, "import io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts\n", message = path)
        }
    }
}
