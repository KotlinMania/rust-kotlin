package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains

class ContextualNumericLocalTest {
    @Test
    fun callbackAssignmentUsesTheNumericTypeOfItsCollectionElement() {
        val sourceRoot = "/crate/src"
        val sources =
            mapOf(
                "$sourceRoot/lib.rs" to "mod buffer; mod reader;",
                "$sourceRoot/buffer.rs" to
                    """
                    pub struct Buffer { pub data: [u8; 1] }

                    impl Buffer {
                        pub fn consume_with<V>(&mut self, mut visitor: V) -> bool
                        where V: FnMut(&[u8]) {
                            visitor(&self.data);
                            true
                        }
                    }
                    """.trimIndent(),
                "$sourceRoot/reader.rs" to
                    """
                    use crate::buffer::Buffer;

                    pub fn read_first(buffer: &mut Buffer) -> Option<Result<u8, ()>> {
                        let mut first = 0;
                        if buffer.consume_with(|claimed| first = claimed[0]) {
                            return Some(Ok(first));
                        }
                        None
                    }
                    """.trimIndent(),
            )
        val output =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", sourceRoot),
                sources = sources,
                dirRoot = sourceRoot,
                metadataStripPrefix = "$sourceRoot/",
            )
        val reader = output.entries.single { it.key.endsWith("Reader.kt") }.value
        assertContains(reader, "var first = 0u.toUByte()")
        assertContains(reader, "first = claimed[0u.toUsize()]")
    }
}
