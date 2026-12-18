package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.SynType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class SignatureUseAliasTest {
    @Test
    fun crateRootedModuleAliasStaysQualifiedWhenAnotherModuleInspectsTheSignature() {
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                sources =
                    listOf(
                        "fs.rs" to
                            """
                            use crate::sys::{fs as fs_imp};
                            pub struct File(fs_imp::BackendFile);
                            impl File {
                                pub fn as_inner(&self) -> &fs_imp::BackendFile { &self.0 }
                            }
                            """.trimIndent(),
                        "sys/fs.rs" to "pub struct BackendFile { pub bytes: u64 }",
                    ),
                splitModuleRoots = true,
            )
        val method = assertNotNull(CrateFnAstRegistry.lookupMethod(metadata.fnAstRegistryKey, "File", "as_inner"))
        val returnType = assertIs<ReturnType.TypeReturn>(method.first.output).ty
        val target = assertIs<SynType.Path>(assertIs<SynType.Reference>(returnType).elem)
        assertEquals(
            listOf("crate", "sys", "fs", "BackendFile"),
            target.path.segments
                .toList()
                .map { it.cleanIdent() },
        )

        val namespace = "io.github.kotlinmania.sample"
        val output =
            renderSingleKotlinFile(
                """
                use crate::fs::File;
                pub fn size(file: &File) -> u64 {
                    let inner = file.as_inner();
                    inner.bytes
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "$namespace.consumer",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = namespace,
                    crateFnAstRegistryKey = metadata.fnAstRegistryKey,
                    crateSymbolSubpackages = metadata.symbolSubpackages,
                    crateSubpackageRawLeafNames = metadata.subpackageRawLeafNames,
                    isBatchCrateOutput = true,
                ),
            )
        assertFalse(output.diagnostics.any { "fs_imp" in it })
    }
}
