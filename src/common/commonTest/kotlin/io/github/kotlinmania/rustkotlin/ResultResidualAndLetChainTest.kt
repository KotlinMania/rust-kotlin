package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ResultResidualAndLetChainTest {
    @Test
    fun resultQuestionMarkCallsTheOverloadedStandaloneFromImplementation() {
        val sourceRoot = "/crate/src"
        val namespace = "io.github.kotlinmania.sample"
        val sources =
            mapOf(
                "$sourceRoot/lib.rs" to "mod types; mod conversions; mod caller;",
                "$sourceRoot/types.rs" to "pub struct AllocationError; pub struct ParseError; pub struct OutputError;",
                "$sourceRoot/conversions.rs" to
                    """
                    use crate::types::{AllocationError, OutputError, ParseError};

                    impl From<ParseError> for OutputError {
                        fn from(_: ParseError) -> Self { OutputError }
                    }

                    impl From<AllocationError> for OutputError {
                        fn from(_: AllocationError) -> Self { OutputError }
                    }
                    """.trimIndent(),
                "$sourceRoot/caller.rs" to
                    """
                    use crate::types::{AllocationError, OutputError};

                    pub fn forward(value: Result<u8, AllocationError>) -> Result<u8, OutputError> {
                        Ok(value?)
                    }
                    """.trimIndent(),
            )
        val output =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", namespace, "-o", "/crate/out", sourceRoot),
                sources = sources,
                dirRoot = sourceRoot,
                metadataStripPrefix = "$sourceRoot/",
            )
        val caller = output.entries.single { it.key.endsWith("Caller.kt") }.value
        val conversions = output.entries.single { it.key.endsWith("Conversions.kt") }.value
        val conversionPackage = conversions.lineSequence().single { it.startsWith("package ") }.removePrefix("package ")
        assertEquals("$namespace.conversions", conversionPackage)
        assertContains(conversions, "fun fromOutputError(arg0: AllocationError)")
        assertContains(caller, "import $conversionPackage.fromOutputError")
        assertContains(caller, "import $namespace.types.AllocationError")
        assertContains(caller, "fromOutputError(tryResult.errValue())")
        assertFalse("OutputError.from(" in caller, caller)
        assertFalse("fromOutputErrorAllocationError" in caller, caller)
    }

    @Test
    fun letChainBindsEachPatternBeforeTheNextCondition() {
        val source =
            """
            fn initial(value: Option<i32>) -> Option<i32> { value }
            fn next(value: i32) -> Result<i32, bool> { Ok(value + 1) }

            pub fn inspect(allow: bool, input: Option<i32>) -> i32 {
                if allow && let Some(first_value) = initial(input)
                    && first_value > 0
                    && let Ok(second_value) = next(first_value)
                    && second_value > 1
                {
                    second_value
                } else {
                    -1
                }
            }
            """.trimIndent()
        val output = translateRustSourceToKotlin(recognizeRust(source)).substringAfter("fun inspect(")
        val pieces =
            listOf(
                "if (allow)",
                "initial(input)",
                "val firstValue =",
                "firstValue > 0",
                "next(firstValue)",
                "val secondValue =",
                "secondValue > 1",
            )
        pieces.forEach { assertContains(output, it) }
        val positions = pieces.map { output.indexOf(it) }
        assertEquals(positions.sorted(), positions, output)
        assertEquals(1, Regex("initial\\(input\\)").findAll(output).count(), output)
        assertEquals(1, Regex("next\\(firstValue\\)").findAll(output).count(), output)
        assertTrue(Regex("(?m)^\\s+secondValue$").containsMatchIn(output), output)
    }
}
