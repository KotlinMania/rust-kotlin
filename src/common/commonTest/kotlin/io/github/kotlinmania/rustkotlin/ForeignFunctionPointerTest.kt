package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A function pointer in a foreign declaration is the address of a C function, and a C function the file binds is
 * handed on to C as its own address. No platform gives C a null in place of a function Rust passes.
 */
class ForeignFunctionPointerTest {
    private val pkg = "io.github.kotlinmania.probe.hooks"

    private val header =
        FileHeaderContext(
            portLintSourcePath = "hooks.rs",
            packageName = pkg,
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.probe",
            crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            projectFfiName = "probe",
            isBatchCrateOutput = true,
        )

    private val source =
        """
        pub type Finisher = unsafe extern "C" fn(code: i32);

        extern "C" {
            fn probe_register(cb: extern "C" fn(i32) -> i32) -> i32;
            fn probe_sort(base: *mut u8, n: usize, cmp: Option<unsafe extern "C" fn(*const u8, *const u8) -> i32>);
            fn probe_at_finish(cb: Finisher);
            fn probe_current() -> Option<unsafe extern "C" fn(i32) -> i32>;
            fn probe_default() -> extern "C" fn(i32) -> i32;
            #[link_name = "probe_twice_v2"]
            fn probe_twice(x: i32) -> i32;
            fn probe_compare(a: *const u8, b: *const u8) -> i32;
        }

        pub fn install(base: *mut u8, n: usize) -> i32 {
            unsafe {
                probe_sort(base, n, Some(probe_compare));
                probe_sort(base, n, None);
                probe_register(probe_twice) + probe_register(probe_twice)
            }
        }
        """.trimIndent()

    private val kotlinActualKinds =
        setOf(
            CompanionInteropKind.JvmKotlinActuals,
            CompanionInteropKind.AndroidKotlinActuals,
            CompanionInteropKind.NativeKotlinActuals,
            CompanionInteropKind.JsKotlinActuals,
            CompanionInteropKind.WasmJsKotlinActuals,
            CompanionInteropKind.WasmWasiKotlinActuals,
        )

    @Test
    fun aForeignDeclarationTakesAndReturnsTheAddressOfACFunction() {
        val text = renderSingleKotlinFile(source, header).text
        assertContains(text, "import io.github.kotlinmania.rustlang.core.ffi.CFnPtr", message = text)
        assertContains(text, "expect fun probeRegister(cb: CFnPtr): Int", message = text)
        assertContains(text, "expect fun probeSort(base: MutPtr, n: ULong, cmp: CFnPtr?)", message = text)
        assertContains(text, "expect fun probeAtFinish(cb: CFnPtr)", message = text)
        assertContains(text, "expect fun probeCurrent(): CFnPtr?", message = text)
        assertContains(text, "expect fun probeDefault(): CFnPtr", message = text)
        // The alias is still a Kotlin function type where the port itself takes one.
        assertContains(text, "fun interface Finisher", message = text)
        // No callback interface is made for a parameter that is an address.
        assertFalse("ProbeRegisterCbCallback" in text, text)
        assertFalse("ProbeSortCmpCallback" in text, text)
    }

    @Test
    fun aBoundCFunctionIsHandedToCAsItsOwnAddress() {
        val text = renderSingleKotlinFile(source, header).text
        assertContains(text, "probeSort(base, n.toULong(), CFnPtr { probeCompareAddress })", message = text)
        assertContains(text, "probeSort(base, n.toULong(), null)", message = text)
        assertContains(text, "probeRegister(CFnPtr { probeTwiceAddress }) + probeRegister(CFnPtr { probeTwiceAddress })", message = text)
        // One address property a function, however often it is passed.
        assertEquals(1, Regex("internal expect val probeTwiceAddress: Long").findAll(text).count(), text)
        assertEquals(1, Regex("internal expect val probeCompareAddress: Long").findAll(text).count(), text)
    }

    @Test
    fun everyPlatformPassesTheAddressAndNoneANull() {
        val rendered = renderSingleKotlinFile(source, header)
        val actuals = rendered.companionFiles.filter { it.kind in kotlinActualKinds }
        assertEquals(kotlinActualKinds, actuals.map { it.kind }.toSet(), "one actuals file per platform")
        for (file in actuals) {
            val content = file.content
            assertContains(content, "cb.rawAddress", message = "${file.relativePath}\n$content")
            assertContains(content, "(cmp?.rawAddress ?: 0L)", message = "${file.relativePath}\n$content")
            assertContains(content, "CFnPtr.fromRawAddress(", message = "${file.relativePath}\n$content")
            assertContains(content, "val probeTwiceAddress: Long", message = "${file.relativePath}\n$content")
            assertContains(content, "val probeCompareAddress: Long", message = "${file.relativePath}\n$content")
            for (refused in listOf("0L.toCPointer", "0L.toString", "0L.toInt", "(0L)", "throw ", "error(", "TODO(", "Callback {")) {
                assertFalse(refused in content, "${file.relativePath} contains `$refused`:\n$content")
            }
        }
    }

    @Test
    fun theAddressIsTheSymbolTheFunctionBinds() {
        val rendered = renderSingleKotlinFile(source, header)
        val jni = rendered.companionFiles.single { it.kind == CompanionInteropKind.JniCSource }.content
        // The getter looks the function's own symbol up, by its link name, and returns where it is.
        assertContains(jni, "\"probe_twice_v2\"", message = jni)
        assertContains(jni, "km_res = km_sym_ptr;", message = jni)
        val wrapper = rendered.companionFiles.single { it.kind == CompanionInteropKind.CSource }.content
        assertContains(wrapper, "return km_sym_ptr;", message = wrapper)
        assertContains(wrapper, "\"probe_compare\"", message = wrapper)
    }

    @Test
    fun aFunctionTheWrapperCallsByNameIsTakenByNameToo() {
        val libc =
            """
            extern "C" {
                fn free(p: *mut u8);
                fn probe_release_with(p: *mut u8, release: unsafe extern "C" fn(*mut u8));
            }

            pub fn release(p: *mut u8) {
                unsafe { probe_release_with(p, free) }
            }
            """.trimIndent()
        val rendered = renderSingleKotlinFile(libc, header)
        assertContains(rendered.text, "probeReleaseWith(p, CFnPtr { freeAddress })", message = rendered.text)
        val wrapper = rendered.companionFiles.single { it.kind == CompanionInteropKind.CSource }.content
        assertContains(wrapper, "return (void*)(uintptr_t)&free;", message = wrapper)
    }

    @Test
    fun aFunctionOfThePortIsNotHandedToCAsAnAddress() {
        val port =
            """
            extern "C" {
                fn probe_register(cb: extern "C" fn(i32) -> i32) -> i32;
            }

            extern "C" fn twice(x: i32) -> i32 {
                x * 2
            }

            pub fn install() -> i32 {
                unsafe { probe_register(twice) }
            }
            """.trimIndent()
        val rendered = renderSingleKotlinFile(port, header)
        // It stays a Kotlin function, which the address type does not accept; no address is made up for it.
        assertContains(rendered.text, "probeRegister(::twice)", message = rendered.text)
        assertFalse("twiceAddress" in rendered.text, rendered.text)
        for (file in rendered.companionFiles.filter { it.kind in kotlinActualKinds }) {
            assertContains(file.content, "cb.rawAddress", message = file.content)
        }
    }
}
