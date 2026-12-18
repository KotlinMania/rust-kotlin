package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ConstrainedImplOwnerPlacementTest {
    @Test
    fun repeatedOwnerBoundsAreMembersAndAdditionalBoundsAreExtensions() {
        val owner =
            """
            pub trait Sink {
                fn send(&mut self, value: u8);
            }

            pub trait Checkpoint {
                fn checkpoint(&self) -> u8;
            }

            pub struct Buffer<S: ?Sized + Sink> {
                inner: S,
            }

            impl<S> Buffer<S> where S: ?Sized + Sink {
                pub fn get_ref(&self) -> &S {
                    &self.inner
                }
            }

            impl<S: ?Sized + Sink> Sink for Buffer<S> {
                fn send(&mut self, value: u8) {
                    self.inner.send(value);
                }
            }

            impl<S: ?Sized + Sink + Checkpoint> Buffer<S> {
                pub fn checkpoint_buffer(&self) -> u8 {
                    self.inner.checkpoint()
                }
            }
            """.trimIndent()
        val consumer =
            """
            use crate::buffer::{Buffer, Checkpoint, Sink};

            pub fn use_buffer<S: Sink + Checkpoint>(buffer: &mut Buffer<S>) -> u8 {
                let _inner = buffer.get_ref();
                buffer.send(1);
                buffer.checkpoint_buffer()
            }
            """.trimIndent()
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                sources = listOf("lib.rs" to "pub mod buffer;\npub mod consumer;", "buffer.rs" to owner, "consumer.rs" to consumer),
                splitModuleRoots = true,
            )
        assertNull(metadata.companionExtensionSubpackages["Buffer.getRef"])
        assertNull(metadata.companionExtensionSubpackages["Buffer.send"])
        assertEquals(listOf("buffer"), metadata.companionExtensionSubpackages["Buffer.checkpointBuffer"])

        val namespace = "io.github.kotlinmania.sample"
        val kotlin =
            renderSingleKotlinFile(
                consumer,
                FileHeaderContext(
                    packageName = "$namespace.consumer",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = namespace,
                    isBatchCrateOutput = true,
                ).withCrateMetadata(metadata),
            ).text
        assertContains(kotlin, "import $namespace.buffer.checkpointBuffer\n")
        assertFalse(kotlin.contains("import $namespace.buffer.getRef\n"), kotlin)
        assertFalse(kotlin.contains("import $namespace.buffer.send\n"), kotlin)
    }
}
