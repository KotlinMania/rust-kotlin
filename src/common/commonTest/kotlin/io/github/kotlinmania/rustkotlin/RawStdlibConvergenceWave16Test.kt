package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class RawStdlibConvergenceWave16Test {
    @Test
    fun stdPoisonMutexLockKeepsLockResultUnwrap() {
        val rustSource =
            """
            use crate::sync::Mutex;

            pub struct Inner {
                n: usize,
            }

            impl Inner {
                fn register(&mut self) {
                    self.n += 1;
                }
            }

            pub struct Waker {
                inner: Mutex<Inner>,
            }

            impl Waker {
                pub fn register(&self) {
                    let mut inner = self.inner.lock().unwrap();
                    inner.register();
                }
            }
            """.trimIndent()

        val kt =
            renderSingleKotlinFile(
                rustSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.rustlang.std.sync.mpmc.waker",
                    crateNamespaces = mapOf("std" to "io.github.kotlinmania.rustlang.std"),
                ),
            ).text
        assertContains(kt, "this.inner.lock().unwrap()", message = kt)
    }

    @Test
    fun externalCoreFormatterWritesThroughRealFormatterMethods() {
        val rustSource =
            """
            use core::fmt;

            pub struct Pad;

            impl fmt::Display for Pad {
                fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                    write!(f, "x{}", 1)?;
                    f.write_str("y")?;
                    fmt::Display::fmt("z", f)
                }
            }
            """.trimIndent()

        val kt =
            renderSingleKotlinFile(
                rustSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.rustlang.alloc.pad",
                    crateNamespaces =
                        mapOf(
                            "core" to "io.github.kotlinmania.rustlang.core",
                            "alloc" to "io.github.kotlinmania.rustlang.alloc",
                        ),
                    externalCrateSymbolPackages =
                        mapOf("core" to mapOf("Formatter" to listOf("io.github.kotlinmania.rustlang.core.fmt"))),
                ),
            ).text
        assertContains(kt, "f: Formatter", message = kt)
        assertContains(kt, "f.writeStr(", message = kt)
        assertContains(kt, ".fmt(f)", message = kt)
        assertFalse(kt.contains("Display.fmt("), kt)
        assertFalse(kt.contains("import io.github.kotlinmania.rustlang.core.fmt.writeFmt"), kt)
        assertFalse(kt.contains(".append("), kt)
    }

    @Test
    fun crateDeclaredRefGuardFieldAccessReadsOwnField() {
        val rustSource =
            """
            use core::ptr::NonNull;

            pub struct BorrowRef {
                n: usize,
            }

            impl Clone for BorrowRef {
                fn clone(&self) -> Self {
                    BorrowRef { n: self.n }
                }
            }

            pub struct Ref<'b, T: ?Sized + 'b> {
                value: NonNull<T>,
                borrow: BorrowRef,
            }

            impl<'b, T: ?Sized> Ref<'b, T> {
                pub fn clone(orig: &Ref<'b, T>) -> Ref<'b, T> {
                    Ref { value: orig.value, borrow: orig.borrow.clone() }
                }
            }
            """.trimIndent()

        val kt = renderSingleKotlinFile(rustSource).text
        assertFalse(kt.contains(".value.borrow"), kt)
        assertFalse(kt.contains(".value.value"), kt)
    }
}
