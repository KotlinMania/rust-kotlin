package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains

class CoreCellSemanticsTest {
    @Test
    fun coreCellMarkerImplDoesNotSuppressAnyDestructor() {
        // Canonical library/core/src/cell.rs uses ManuallyDrop only here.
        val source =
            """
            use crate::mem::{self, ManuallyDrop};
            #[marker]
            pub unsafe trait CloneFromCell: Clone {}
            unsafe impl<T: CloneFromCell> CloneFromCell for ManuallyDrop<T> {}
            pub struct UnsafeCell<T> { value: T }
            impl<T> UnsafeCell<T> {
                pub const fn new(value: T) -> UnsafeCell<T> { UnsafeCell { value } }
                pub const fn into_inner(self) -> T { self.value }
            }
            """.trimIndent()
        val output = renderSingleKotlinFile(source).text
        assertContains(output, "class UnsafeCell<T>")
        assertContains(output, "fun intoInner(): T")
    }

    @Test
    fun storedManuallyDropUsesTheRuntimeWrapper() {
        val source =
            """
            use core::mem::ManuallyDrop;
            pub struct Suppressed<T> { value: ManuallyDrop<T> }
            """.trimIndent()
        val output = renderSingleKotlinFile(source).text
        assertContains(output, "import io.github.kotlinmania.rustlang.core.mem.manuallydrop.ManuallyDrop")
        assertContains(output, "value: ManuallyDrop<T>")
    }
}
