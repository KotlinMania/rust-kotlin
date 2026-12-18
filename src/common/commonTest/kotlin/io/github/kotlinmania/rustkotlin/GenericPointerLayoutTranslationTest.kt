package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class GenericPointerLayoutTranslationTest {
    @Test
    fun genericMutabilityCastRetainsRawAddress() {
        val output =
            translateRustSourceToKotlin(
                recognizeRust("fn shared<T>(p: *mut T) -> *const T { p as *const T }"),
            )
        assertContains(output, "fun shared(p: MutPtr): ConstPtr")
        assertContains(output, "ConstPtr(p.rawAddress, p.rawMeta)")
        assertFalse(output.contains("org.rustlang.runtime"))
        assertFalse(output.contains("COpaquePointer"))
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(output, "shared.kt")
    }

    @Test
    fun genericIdentityMethodCastRetainsRawAddress() {
        val output =
            translateRustSourceToKotlin(
                recognizeRust("fn identity<T>(p: *mut T) -> *mut T { p.cast::<T>() }"),
            )
        assertContains(output, "fun identity(p: MutPtr): MutPtr")
        assertFalse(output.contains("org.rustlang.runtime"))
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(output, "identity.kt")
    }

    @Test
    fun inferredGenericIdentityMethodCastUsesReturnType() {
        val output =
            translateRustSourceToKotlin(
                recognizeRust("fn identity<T>(p: *mut T) -> *mut T { p.cast() }"),
            )
        assertContains(output, "fun identity(p: MutPtr): MutPtr")
        assertFalse(output.contains("org.rustlang.runtime"))
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(output, "identityInferred.kt")
    }

    @Test
    fun genericPointerArithmeticThreadsRuntimeTypeLayoutEvidence() {
        val output =
            translateRustSourceToKotlin(
                recognizeRust("fn advance<T>(p: *mut T) -> *mut T { unsafe { p.add(1) } }"),
            )
        assertContains(output, "typeLayoutT: TypeLayout<*>")
        assertContains(output, "p: MutPtr")
        assertFalse(output.contains("org.rustlang.runtime"))
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(output, "advance.kt")
    }

    @Test
    fun phantomPointerCastAndLenStripUnusedTypeParams() {
        val castOut =
            PhantomRawPointerTypeStripper.strip(
                "public open fun <U> cast(): NonNull {\n    return transmuteWithLayouts<NonNull, NonNull>(this)\n}",
            )
        assertContains(castOut, "public open fun cast(): NonNull", message = castOut)
        val lenOut =
            PhantomRawPointerTypeStripper.strip(
                "public fun <T> MutPtr.len(): Int = metadata((this).asConstPtr())",
            )
        assertContains(lenOut, "public fun MutPtr.len(): Int", message = lenOut)
        val nonNullKt =
            renderSingleKotlinFile(
                """
                pub struct NonNull<T: ?Sized>(*const T);
                impl<T: ?Sized> NonNull<T> {
                    pub const fn cast<U>(self) -> NonNull<U> {
                        unsafe { core::mem::transmute(self) }
                    }
                }
                """.trimIndent(),
            ).text
        assertContains(nonNullKt, "public open fun cast(): NonNull", message = nonNullKt)
        val layoutNewKept =
            PhantomRawPointerTypeStripper.strip(
                "public fun <T> new(typeLayoutT: TypeLayout<T> = NativeHandleTypeLayout()): Layout = Layout()",
            )
        assertContains(layoutNewKept, "public fun <T> new(typeLayoutT: TypeLayout<T>", message = layoutNewKept)
    }
}
