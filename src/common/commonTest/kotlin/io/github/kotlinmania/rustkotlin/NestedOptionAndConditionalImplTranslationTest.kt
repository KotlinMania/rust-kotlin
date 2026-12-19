package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class NestedOptionAndConditionalImplTranslationTest {
    private val coreHeader =
        FileHeaderContext(
            packageName = "io.github.kotlinmania.probe",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.probe",
            crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            portLintDirective = "none",
        )

    @Test
    fun nestedOptionPreservesSomeNoneDiscriminantsWhileSingleLayerRemainsNullable() {
        val singleLayerKt =
            renderSingleKotlinFile(
                """
                pub fn unwrap_or_neg_one(a: Option<i32>) -> Option<i32> {
                    let local: Option<i32> = None;
                    if a.is_some() { a } else { local }
                }
                """.trimIndent(),
                coreHeader,
            ).text
        assertContains(singleLayerKt, "public fun unwrapOrNegOne(a: Int?): Int?")
        assertContains(singleLayerKt, "val local: Int? = null")
        assertContains(singleLayerKt, "a != null")
        assertFalse(singleLayerKt.contains("import io.github.kotlinmania.rustlang.core.option.Option"))

        val nestedKt =
            renderSingleKotlinFile(
                """
                pub type MaybeInt = Option<i32>;

                pub fn answer() -> bool {
                    let x: Option<Option<i32>> = Some(None);
                    x.is_some()
                }

                pub fn inferred_bindings() -> (bool, bool, i32) {
                    let a = Some(None::<i32>);
                    let b = Some(Some(42));
                    let mut c = None;
                    c = Some(Some(7));
                    (a.is_some(), a.unwrap().is_none(), b.unwrap().unwrap() + c.unwrap().unwrap())
                }

                pub fn alias_roundtrip(v: Option<MaybeInt>) -> Option<MaybeInt> {
                    v
                }
                """.trimIndent(),
                coreHeader,
            ).text
        assertContains(nestedKt, "import io.github.kotlinmania.rustlang.core.option.Option")
        assertContains(nestedKt, "val x: Option<Int?> = Option.Some<Int?>(null)")
        assertContains(nestedKt, "return x.isSome()")
        assertFalse(nestedKt.contains("val x: Int? = null"))
        assertContains(nestedKt, "val a = Option.Some<Int?>(null)")
        assertContains(nestedKt, "val b = Option.Some<Int?>(42)")
        assertContains(nestedKt, "var c: Option<Int?> = Option.None<Int?>()")
        assertContains(nestedKt, "c = Option.Some<Int?>(7)")
        assertContains(nestedKt, "public fun aliasRoundtrip(v: Option<MaybeInt>): Option<MaybeInt>")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(nestedKt, "NestedOptionBindings.kt")

        val conflictKt =
            renderSingleKotlinFile(
                """
                pub struct Option {
                    pub flag: bool,
                }

                pub fn nested_with_local_option_struct(x: core::option::Option<core::option::Option<i32>>) -> bool {
                    x.is_some()
                }
                """.trimIndent(),
                coreHeader,
            ).text
        assertContains(conflictKt, "import io.github.kotlinmania.rustlang.core.option.Option as RustOption")
        assertContains(conflictKt, "x: RustOption<Int?>")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(conflictKt, "NestedOptionConflict.kt")
    }

    @Test
    fun nestedOptionMatchIfLetLetElseAndMatchesPreserveOrderAndExhaustivenessWithoutDuplicateNull() {
        val matchKt =
            renderSingleKotlinFile(
                """
                pub fn match_some_none_first(x: Option<Option<i32>>) -> i32 {
                    match x {
                        Some(None) => 1,
                        Some(Some(v)) => v + 10,
                        None => 3,
                    }
                }

                pub fn match_none_first(x: Option<Option<i32>>) -> i32 {
                    match x {
                        None => 30,
                        Some(Some(v)) => v + 20,
                        Some(None) => 10,
                    }
                }

                pub fn match_two_arms(x: Option<Option<i32>>) -> i32 {
                    match x {
                        Some(inner) => inner.unwrap_or(9),
                        None => -1,
                    }
                }

                pub fn match_three_layers(x: Option<Option<Option<i32>>>) -> i32 {
                    match x {
                        None => 1,
                        Some(None) => 2,
                        Some(Some(None)) => 3,
                        Some(Some(Some(v))) => 100 + v,
                    }
                }

                pub fn control_flow_forms(x: Option<Option<i32>>) -> i32 {
                    if let Some(Some(v)) = x {
                        return v + 50;
                    }
                    let Some(inner) = x else {
                        return -10;
                    };
                    if matches!(inner, Some(_)) { 99 } else { 0 }
                }
                """.trimIndent(),
                coreHeader,
            ).text

        assertContains(matchKt, "x is Option.Some && x.value == null -> 1")
        assertContains(matchKt, "x is Option.Some && x.value != null ->")
        assertContains(matchKt, "val v = x.value!!")
        assertContains(matchKt, "x is Option.None -> 30")
        assertContains(matchKt, "when (x)")
        assertContains(matchKt, "is Option.Some ->")
        assertContains(matchKt, "is Option.None -> -1")
        assertContains(matchKt, "public fun matchThreeLayers(x: Option<Option<Int?>>): Int")
        assertContains(matchKt, "x is Option.Some && x.value is Option.None -> 2")
        assertContains(matchKt, "x is Option.Some && x.value is Option.Some && x.value.unwrap() == null -> 3")
        assertContains(matchKt, "when (val tryOpt = x) { is Option.Some -> tryOpt.value; is Option.None -> return -10 }")
        assertFalse(Regex("""(?m)^\s*null\s*->""").containsMatchIn(matchKt), "Unexpected null -> arm in:\n$matchKt")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(matchKt, "NestedOptionMatch.kt")
    }

    @Test
    fun nestedOptionCombinatorsEqualityTryContainersAndErasedMapToNested() {
        val combinatorKt =
            renderSingleKotlinFile(
                """
                pub fn combinators_and_eq(x: Option<Option<i32>>) -> (Option<Option<i32>>, Option<i32>, bool, bool) {
                    let mapped: Option<Option<i32>> = x.map(|inner| inner.map(|v| v * 2));
                    let flat: Option<i32> = mapped.clone().flatten();
                    let eq_some_none = x == Some(None);
                    let ne_none = x != None;
                    (mapped, flat, eq_some_none, ne_none)
                }

                pub fn mutating_ops_and_try(x: Option<Option<i32>>) -> Option<Option<i32>> {
                    let mut slot: Option<Option<i32>> = Some(None);
                    let _taken = slot.take();
                    let _prev = slot.replace(Some(Some(11)));
                    let inner: Option<i32> = x?;
                    Some(inner.map(|v| v + 1))
                }

                pub fn containers(a: Option<i32>) -> (usize, Option<Option<i32>>) {
                    let arr: [Option<Option<i32>>; 3] = [Some(None), None, Some(Some(5))];
                    let items: Vec<Option<Option<i32>>> = vec![Some(None), None, Some(Some(8))];
                    let count = arr.iter().filter(|e| e.is_some()).count() + items.iter().filter(|e| e.is_some()).count();
                    let wrapped = a.map(|v| if v > 0 { Some(v) } else { None });
                    (count, wrapped)
                }
                """.trimIndent(),
                coreHeader,
            ).text

        assertContains(combinatorKt, "val mapped: Option<Int?> = x.map(")
        assertContains(combinatorKt, "val flat: Int? = mapped.unwrapOr(null)")
        assertContains(combinatorKt, "(x).eq(Option.Some<Int?>(null))")
        assertContains(combinatorKt, "!(x).eq(Option.None<Int?>())")
        assertContains(combinatorKt, "slot.also { slot = Option.None<Int?>() }")
        assertContains(combinatorKt, "slot.also { slot = Option.Some<Int?>(11) }")
        assertContains(combinatorKt, "when (val tryResult = x) { is Option.Some -> tryResult.value; is Option.None -> return Option.None<Int?>() }")
        assertContains(combinatorKt, "RustArray.of(NativeHandleTypeLayout<Option<Int?>>(), Option.Some<Int?>(null), Option.None<Int?>(), Option.Some<Int?>(5))")
        assertContains(combinatorKt, "Vec.from(listOf(Option.Some<Int?>(null), Option.None<Int?>(), Option.Some<Int?>(8)), NativeHandleTypeLayout<Option<Int?>>())")
        assertContains(combinatorKt, "arr.filter({ e -> e.isSome() })")
        assertContains(combinatorKt, "Option.Some<Int?>(")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(combinatorKt, "NestedOptionCombinators.kt")
    }

    @Test
    fun conditionalTraitImplKeepsOwnerUnconstrainedAndSynthesizesBoundedExtensionAndWitness() {
        val condKt =
            renderSingleKotlinFile(
                """
                pub trait Measure {
                    fn measure(&self) -> usize;
                    fn doubled(&self) -> usize {
                        self.measure() * 2
                    }
                }

                pub struct Wrap<T> {
                    pub inner: T,
                }

                impl<T: Measure> Measure for Wrap<T> {
                    fn measure(&self) -> usize {
                        self.inner.measure()
                    }
                }

                pub struct Metric {
                    pub n: usize,
                }

                impl Measure for Metric {
                    fn measure(&self) -> usize {
                        self.n
                    }
                }

                pub struct Plain {
                    pub tag: i32,
                }

                pub fn total<M: Measure>(m: &M) -> usize {
                    m.measure() + m.doubled()
                }

                pub fn use_both() -> (usize, i32) {
                    let measurable = Wrap { inner: Metric { n: 21 } };
                    let unconstrained = Wrap { inner: Plain { tag: 9 } };
                    (total(&measurable), unconstrained.inner.tag)
                }
                """.trimIndent(),
                coreHeader,
            ).text

        assertContains(condKt, "public open class Wrap<T>(public var inner: T)")
        assertFalse(condKt.contains("class Wrap<T : Measure>"))
        assertFalse(condKt.contains("class Wrap<T>(public var inner: T) : Measure"))
        assertContains(condKt, "public fun <T : Measure> Wrap<T>.measure(): Usize")
        assertContains(condKt, "public fun <T : Measure> Wrap<T>.doubled(): Usize = this.asMeasure().doubled()")
        assertContains(condKt, "public class WrapMeasureAdapter<T : Measure>(")
        assertContains(condKt, "public fun <T : Measure> Wrap<T>.asMeasure(): Measure = WrapMeasureAdapter<T>(this)")
        assertContains(condKt, "total(measurable.asMeasure())")
        assertContains(condKt, "val unconstrained = Wrap(inner = Plain(tag = 9))")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(condKt, "ConditionalImpl.kt")
    }

    @Test
    fun conditionalTraitImplSupportsPartiallyBoundedOwnersWhereClausesAndExternalTraits() {
        val multiBoundKt =
            renderSingleKotlinFile(
                """
                pub trait Base {
                    fn base_id(&self) -> usize;
                }

                pub trait Scale {
                    fn factor(&self) -> usize;
                }

                pub trait Measure {
                    fn measure(&self) -> usize;
                }

                pub struct BoundedWrap<T: Base> {
                    pub inner: T,
                }

                impl<T: Base + Measure> Measure for BoundedWrap<T> {
                    fn measure(&self) -> usize {
                        self.inner.base_id() + self.inner.measure()
                    }
                }

                pub struct WhereWrap<T> {
                    pub inner: T,
                }

                impl<T> Measure for WhereWrap<T>
                where
                    T: Measure + Scale,
                {
                    fn measure(&self) -> usize {
                        self.inner.measure() * self.inner.factor()
                    }
                }

                pub struct MixedWhereWrap<T> {
                    pub inner: T,
                }

                impl<T: Base> Measure for MixedWhereWrap<T>
                where
                    T: Measure,
                {
                    fn measure(&self) -> usize {
                        self.inner.base_id() + self.inner.measure()
                    }
                }
                """.trimIndent(),
                coreHeader,
            ).text

        assertContains(multiBoundKt, "public open class BoundedWrap<T : Base>(public var inner: T)")
        assertFalse(multiBoundKt.contains("class BoundedWrap<T : Base>(public var inner: T) : Measure"))
        assertContains(multiBoundKt, "public fun <T> BoundedWrap<T>.measure(): Usize where T : Base, T : Measure")
        assertContains(multiBoundKt, "public class BoundedWrapMeasureAdapter<T>(")
        assertContains(multiBoundKt, ") : Measure where T : Base, T : Measure")
        assertContains(multiBoundKt, "public fun <T> WhereWrap<T>.measure(): Usize where T : Measure, T : Scale")
        assertContains(multiBoundKt, "public fun <T> MixedWhereWrap<T>.measure(): Usize where T : Base, T : Measure")
        assertFalse(multiBoundKt.contains("<T : Base> MixedWhereWrap<T>.measure(): Int where"))
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(multiBoundKt, "ConditionalImplBounds.kt")

        val bytesLimitKt =
            renderSingleKotlinFile(
                """
                use crate::BufMut;

                #[derive(Debug)]
                pub struct Limit<T> {
                    inner: T,
                    limit: usize,
                }

                impl<T> Limit<T> {
                    pub fn into_inner(self) -> T {
                        self.inner
                    }
                }

                unsafe impl<T: BufMut> BufMut for Limit<T> {
                    fn remaining_mut(&self) -> usize {
                        self.limit
                    }

                    unsafe fn advance_mut(&mut self, cnt: usize) {
                        self.limit -= cnt;
                    }
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.bytes.buf",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.bytes",
                    crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    portLintDirective = "none",
                ),
            ).text

        assertContains(bytesLimitKt, "public open class Limit<T>(")
        assertFalse(bytesLimitKt.contains(") : BufMut"))
        assertFalse(bytesLimitKt.contains("class Limit<T : BufMut>"))
        assertContains(bytesLimitKt, "public fun <T : BufMut> Limit<T>.remainingMut(): Usize")
        assertContains(bytesLimitKt, "public fun <T : BufMut> Limit<T>.advanceMut(cnt: Usize)")
        assertFalse(bytesLimitKt.contains("LimitBufMutAdapter"))
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(bytesLimitKt, "Limit.kt")
    }
}
