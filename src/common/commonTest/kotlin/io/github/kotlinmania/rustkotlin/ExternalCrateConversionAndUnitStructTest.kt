package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

/** A test target written against its own library: what the library's Kotlin on disk tells the translator. */
class ExternalCrateConversionAndUnitStructTest {
    private val libraryNs = "io.github.kotlinmania.sealedbytes"

    private fun translate(
        source: String,
        fnParamTypes: Map<String, List<String>>,
    ): String =
        renderSingleKotlinFile(
            source.trimIndent(),
            FileHeaderContext(
                packageName = "$libraryNs.tests.tests",
                projectGroup = "io.github.kotlinmania",
                crateNamespaces = mapOf("sealedbytes" to libraryNs),
                externalCrateSymbolPackages =
                    mapOf("sealedbytes" to mapOf("Input" to listOf("$libraryNs.input"), "EndOfInput" to listOf("$libraryNs.reader"))),
                externalCrateFnParamSimpleTypes = fnParamTypes,
                externalCrateUnitStructs = setOf("EndOfInput"),
            ),
        ).text

    private val source =
        """
        pub fn convert(slice: &[u8]) -> bool {
            let input: sealedbytes::Input = slice.into();
            input.is_empty()
        }

        pub fn refused() -> sealedbytes::EndOfInput {
            sealedbytes::EndOfInput
        }
        """

    @Test
    fun intoCallsTheFromImplThatWasRenamedBesideAnInherentFrom() {
        val kt =
            translate(
                source,
                mapOf(
                    "Input.from#1" to listOf("SliceRef<UByte>"),
                    "Input.fromUByteSlice#1" to listOf("SliceRef<UByte>"),
                ),
            )
        assertContains(kt, "import $libraryNs.input.Input")
        assertContains(kt, "val input: Input = Input.from(slice)")
        assertFalse(".into()" in kt, kt)
    }

    @Test
    fun intoCallsFromWhenTheLibraryHasOnlyTheFromImpl() {
        val kt = translate(source, mapOf("Input.from#1" to listOf("SliceRef<UByte>")))
        assertContains(kt, "val input: Input = Input.from(slice)")
    }

    @Test
    fun intoIsLeftAloneWhenTheLibraryHasNoFromForTheValue() {
        val kt = translate(source, mapOf("Input.from#1" to listOf("SliceRef<UInt>")))
        assertContains(kt, "slice.into()")
    }

    @Test
    fun aUnitStructOfTheLibraryIsWrittenAsAValue() {
        val kt = translate(source, emptyMap())
        assertContains(kt, "import $libraryNs.reader.EndOfInput")
        assertContains(kt, "return EndOfInput()")
    }
}
