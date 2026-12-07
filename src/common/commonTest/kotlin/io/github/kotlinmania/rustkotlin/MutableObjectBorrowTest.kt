package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains

internal val MUTABLE_DESCRIPTOR_SET_SOURCE =
    """
    #[repr(C)]
    pub struct DescriptorSet { pub count: usize, pub descriptors: [i32; 4] }
    pub unsafe fn insert(raw: *mut DescriptorSet, fd: i32) -> usize {
        let set = unsafe { &mut *raw };
        let index = set.count;
        set.count = index + 1;
        set.descriptors[index] = fd;
        set.count += 1;
        set.count
    }
    """.trimIndent()

class MutableObjectBorrowTest {
    @Test
    fun mutablePointerReborrowReadsAndPersistsFieldAndIndexUpdates() {
        val kotlin = renderSingleKotlinFile(MUTABLE_DESCRIPTOR_SET_SOURCE).text

        assertContains(kotlin, "RustMutableReference(MutPtr((raw).rawAddress), DescriptorSet.typeLayout())")
        assertContains(kotlin, "(set).read().count")
        assertContains(kotlin, "currentValue.count = __rustFieldValue; targetPlace.write(currentValue)")
        assertContains(kotlin, "currentValue.descriptors[index] = __rustFieldValue; targetPlace.write(currentValue)")
        assertContains(kotlin, "currentValue.count += (1); targetPlace.write(currentValue)")
    }

    @Test
    fun methodAndFieldAccessReadThroughAMutablePlace() {
        val kotlin =
            renderSingleKotlinFile(
                """
                pub struct Payload { pub count: i32 }
                impl Payload {
                    pub fn bump(&mut self) { self.count += 1; }
                }
                pub struct Slot<T> { pub inner: T }
                impl<T> Slot<T> {
                    pub fn slot_mut(&mut self) -> &mut T { &mut self.inner }
                }
                pub fn update(slot: &mut Slot<Payload>) -> i32 {
                    slot.slot_mut().bump();
                    slot.slot_mut().count
                }
                """.trimIndent(),
            ).text

        assertContains(kotlin, "fun slotMut(): kotlin.reflect.KMutableProperty0<T>")
        assertContains(kotlin, ".get().bump()")
        assertContains(kotlin, ".get().count")
    }

    @Test
    fun mutableObjectsUseTheirDeclaredTypeAndOwnedReplacementStillWritesThrough() {
        val source =
            """
            pub trait Sink {
                fn write(&mut self, value: u8);
            }

            pub struct Buffer<W: ?Sized + Sink> {
                bytes: Vec<u8>,
                counter: i32,
                inner: W,
            }

            impl<W: ?Sized + Sink> Buffer<W> {
                pub fn writer_mut(&mut self) -> &mut W {
                    &mut self.inner
                }

                pub fn bytes_mut(&mut self) -> &mut Vec<u8> {
                    &mut self.bytes
                }

                pub fn counter_mut(&mut self) -> &mut i32 {
                    &mut self.counter
                }

                pub fn write_byte(&mut self, value: u8) {
                    self.writer_mut().write(value);
                }

                pub fn replace_bytes(&mut self, replacement: Vec<u8>) -> Vec<u8> {
                    core::mem::replace(self.bytes_mut(), replacement)
                }
            }

            pub struct Slot<T> {
                inner: T,
            }

            impl<T> Slot<T> {
                pub fn slot_mut(&mut self) -> &mut T {
                    &mut self.inner
                }
            }
            """.trimIndent()

        val kotlin = renderSingleKotlinFile(source).text
        assertContains(kotlin, "fun writerMut(): W")
        assertContains(kotlin, "fun bytesMut(): Vec<UByte, Global>")
        assertContains(kotlin, "writerMut().write(value)")
        assertContains(kotlin, "placeReceiver.bytes = placeValue")
        assertContains(kotlin, "fun counterMut(): kotlin.reflect.KMutableProperty0<Int>")
        assertContains(kotlin, "return this::counter")
        assertContains(kotlin, "fun slotMut(): kotlin.reflect.KMutableProperty0<T>")
    }
}
