package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

internal fun renderBorrowedConditionalReaderFixture(includeUnprovenUses: Boolean = false): Map<String, String> {
    val sourceRoot = "/crate/src"
    val unprovenCalls =
        if (includeUnprovenUses) {
            """
            impl<R: Reader + ?Sized> Buffered<R> {
                pub fn retain_self(&mut self) -> &mut Self { crate::io::borrow_identity(self) }
                pub fn observe_size(&mut self) -> usize { crate::io::concrete_size(self) }
                pub fn observe_type(&mut self) -> &'static str { crate::io::concrete_type(self) }
                pub fn observe_default(&mut self) -> usize { crate::io::reader_size(self) }
            }
            """.trimIndent()
        } else {
            ""
        }
    val unprovenHelpers =
        if (includeUnprovenUses) {
            """
            pub fn concrete_size<R: Reader + ?Sized>(r: &mut R) -> usize { std::mem::size_of_val(r) }
            pub fn concrete_type<R: Reader + ?Sized>(_r: &mut R) -> &'static str { std::any::type_name::<R>() }
            pub fn reader_size<R: Reader + ?Sized>(r: &mut R) -> usize { r.default_size() }
            """.trimIndent()
        } else {
            ""
        }
    val unforwardedDefault =
        if (includeUnprovenUses) "fn default_size(&self) -> usize { std::mem::size_of_val(self) }" else ""
    val sources =
        mapOf(
            "$sourceRoot/lib.rs" to "pub mod io; pub mod buffered;",
            "$sourceRoot/io.rs" to
                """
                pub trait Reader {
                    fn read(&mut self, buf: &mut [u8]) -> Result<usize, u8>;
                    fn single_byte(&mut self) -> u8;
                    fn read_exact(&mut self, buf: &mut [u8]) -> Result<usize, u8> {
                        default_read_exact(self, buf)
                    }
                    fn by_ref(&mut self) -> &mut Self where Self: Sized { self }
                    $unforwardedDefault
                }

                pub fn default_read_exact<R: Reader + ?Sized>(r: &mut R, buf: &mut [u8]) -> Result<usize, u8> {
                    r.read(buf)
                }

                pub fn borrow_identity<R: Reader + ?Sized>(r: &mut R) -> &mut R { r }

                pub trait SpecializedByte {
                    fn special_byte(&mut self) -> u8;
                }

                pub fn delegated_single_byte<R: Reader>(reader: &mut R) -> u8 { read_single_byte(reader) }
                fn read_single_byte<R: Reader>(reader: &mut R) -> u8 { reader.single_byte() }

                pub struct Device { pub byte: u8 }

                impl Reader for Device {
                    fn read(&mut self, buf: &mut [u8]) -> Result<usize, u8> {
                        if self.byte == 0 { return Err(9); }
                        buf[0] = self.byte;
                        self.byte = 0;
                        Ok(1)
                    }

                    fn single_byte(&mut self) -> u8 {
                        let byte = self.byte;
                        self.byte = 0;
                        byte
                    }
                }
                """.trimIndent() + "\n$unprovenHelpers",
            "$sourceRoot/buffered.rs" to
                """
                use crate::io::{Reader, SpecializedByte};

                pub struct Buffered<R: ?Sized> { pub buffered: u8, pub inner: R }

                impl<R: Reader + ?Sized> Reader for Buffered<R> {
                    fn read(&mut self, buf: &mut [u8]) -> Result<usize, u8> {
                        if self.buffered != 0 {
                            buf[0] = self.buffered;
                            self.buffered = 0;
                            return Ok(1);
                        }
                        self.inner.read(buf)
                    }

                    fn read_exact(&mut self, buf: &mut [u8]) -> Result<usize, u8> {
                        crate::io::default_read_exact(self, buf)
                    }

                    fn single_byte(&mut self) -> u8 { self.inner.single_byte() }
                }

                impl<S> SpecializedByte for Buffered<S> where Self: Reader {
                    fn special_byte(&mut self) -> u8 { crate::io::delegated_single_byte(self) }
                }
                """.trimIndent() + "\n$unprovenCalls",
        )
    return runSplitCrateCommand(
        args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.readprobe", "-o", "/crate/out", sourceRoot),
        sources = sources,
        dirRoot = sourceRoot,
        metadataStripPrefix = "$sourceRoot/",
    )
}

class BorrowedConditionalTraitAdapterTest {
    @Test
    fun boundedBorrowUsesOriginalOwnerThroughTheCrossModuleTrait() {
        val buffered = renderBorrowedConditionalReaderFixture().entries.single { it.key.endsWith("Buffered.kt") }.value
        assertContains(buffered, "class Buffered<R>(")
        assertFalse("class Buffered<R : Reader" in buffered, buffered)
        assertContains(buffered, "class BufferedReaderAdapter<R : Reader<*>>(")
        assertContains(buffered, "private val value: Buffered<R>")
        assertContains(buffered, ") : Reader<BufferedReaderAdapter<R>>")
        assertContains(buffered, "this.value.read(buf)")
        assertContains(buffered, "defaultReadExact(this.asReader(), buf)")
        assertContains(buffered, "<S : Reader<*>> Buffered<S>.specialByte()")
        assertContains(buffered, "delegatedSingleByte(this.asReader())")
    }

    @Test
    fun concreteSelfCanEscapeOrBeObservedOnlyThroughTheOwner() {
        val buffered = renderBorrowedConditionalReaderFixture(includeUnprovenUses = true).entries.single { it.key.endsWith("Buffered.kt") }.value
        assertContains(buffered, "borrowIdentity(this)")
        assertContains(buffered, "concreteSize(this)")
        assertContains(buffered, "concreteType(this)")
        assertContains(buffered, "readerSize(this)")
    }
}
