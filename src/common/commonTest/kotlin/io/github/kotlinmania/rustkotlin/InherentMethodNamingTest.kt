package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class InherentMethodNamingTest {
    @Test
    fun keepsThePublicMethodAndDispatchesByTheOriginalRustName() {
        val source =
            """
            pub struct Path(i32);
            pub struct OpenOptions;
            pub struct OtherOptions;

            impl OpenOptions {
                fn _open(&self, path: &Path) -> i32 {
                    path.0 + 2
                }

                fn __open(&self, path: &Path) -> i32 {
                    Self::_open(self, path)
                }
            }

            impl OpenOptions {
                pub fn open<P: AsRef<Path>>(&self, path: P) -> i32 {
                    self._open(path.as_ref())
                }

                pub fn open1(&self, path: &Path) -> i32 {
                    path.0 + 1
                }
            }

            impl OtherOptions {
                fn _open(&self, path: &Path) -> i32 {
                    path.0
                }
            }

            pub fn call_helper(options: &OpenOptions, path: &Path) -> i32 {
                OpenOptions::_open(options, path)
            }

            pub fn call_double_helper(options: &OpenOptions, path: &Path) -> i32 {
                options.__open(path)
            }

            pub fn call_other(options: &OtherOptions, path: &Path) -> i32 {
                options._open(path)
            }
            """.trimIndent()
        val kotlin = renderSingleKotlinFile(source).text

        assertContains(kotlin, "fun open(")
        assertContains(kotlin, "fun open1(")
        assertContains(kotlin, "fun open2(")
        assertContains(kotlin, "fun open3(")
        assertContains(kotlin, "this.open2(")
        assertContains(kotlin, "options.open2(path)")
        assertContains(kotlin, "options.open3(path)")
        assertContains(kotlin, "options.open(path)")
        assertFalse(kotlin.contains("= this.open(path)"), kotlin)
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(kotlin, "OpenOptions.kt")
    }
}
