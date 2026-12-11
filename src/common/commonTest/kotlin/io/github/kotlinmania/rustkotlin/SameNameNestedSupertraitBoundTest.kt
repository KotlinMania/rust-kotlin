package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertTrue

class SameNameNestedSupertraitBoundTest {
    @Test
    fun boundOnATraitWhoseSupertraitInANestedModuleSharesItsNameIsRendered() {
        // ring 0.17.14 src/rand.rs: the sealed-trait pattern with one name for the public and the sealed trait.
        val source =
            """
            pub(crate) mod sealed {
                pub trait RandomlyConstructable: Sized {}
            }
            pub trait RandomlyConstructable: sealed::RandomlyConstructable {}
            impl<T> RandomlyConstructable for T where T: sealed::RandomlyConstructable {}
            pub struct Random<T: RandomlyConstructable>(T);
            pub fn generate<T: RandomlyConstructable>(v: T) -> T {
                v
            }
            """.trimIndent()
        val header = FileHeaderContext(crateNonNominalOnlyTraits = setOf("RandomlyConstructable"))

        val emitted = renderSingleKotlinFile(source, header).text

        assertTrue("fun <T> generate(v: T): T" in emitted, emitted)
        assertTrue("class Random<T>(" in emitted, emitted)
    }
}
