package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Item

/** The types of Kotlin whose `compareTo` orders as Rust does: not the floats, where `NaN` is in no order to Rust. */
private val ORDERED = setOf("Byte", "UByte", "Short", "UShort", "Int", "UInt", "Long", "ULong", "Boolean", "Char")

/** Whether Rust orders the values of [item] by its fields, one after the other. */
internal fun derivesOrder(item: Item.Struct): Boolean = hasDeriveTrait(item.attrs, "PartialOrd")

/**
 * The `compareTo` of the type [name], for which Rust derives `PartialOrd`, or null where one of [fields], each a name and a
 * type, has no order in Kotlin.
 *
 * A type with parameters has it as an extension, for only the ordered ones give it an order:
 * `operator fun <T : Comparable<T>> BitLength<T>.compareTo(other: BitLength<T>): Int`.
 */
internal fun renderDerivedOrder(
    item: Item.Struct,
    name: String,
    fields: List<Pair<String, String>>,
    modifiers: String,
    indent: String,
): String? {
    val parameters =
        item.generics.params
            .toList()
            .filter { it !is GenericParam.LifetimeParam }
    val names = parameters.map { rustTypeIdentToKotlin((it as? GenericParam.TypeParam)?.takeIf { p -> p.bounds.isEmpty() }?.ident?.cleanIdent() ?: return null) }
    if (fields.isEmpty() || item.generics.whereClause != null || fields.any { (_, type) -> type.trim() !in ORDERED && type.trim() !in names }) return null
    val ordered = fields.mapTo(hashSetOf()) { it.second.trim() }
    val generics = if (names.isEmpty()) "" else names.joinToString(", ", "<", "> ") { if (it in ordered) "$it : Comparable<$it>" else it }
    val self = if (names.isEmpty()) name else name + names.joinToString(", ", "<", ">")
    val head = "$indent${modifiers}operator fun $generics${if (names.isEmpty()) "" else "$self."}compareTo(other: $self): Int"
    val parts = fields.map { (field, _) -> "this.$field.compareTo(other.$field)" }
    if (parts.size == 1) return "$head = ${parts.single()}"
    val steps = parts.dropLast(1).joinToString("") { "$indent    $it.let { if (it != 0) return it }\n" }
    return "$head {\n$steps$indent    return ${parts.last()}\n$indent}"
}

/** Imports the `compareTo` that Kotlin needs for [expr], where it is an extension that another package declares. */
internal fun KotlinJ2KEmitter.importOrderOf(expr: Expr.Binary) {
    if (expr.op !is BinOp.Lt && expr.op !is BinOp.Le && expr.op !is BinOp.Gt && expr.op !is BinOp.Ge) return
    val types = expressionTypes ?: return
    if (types.isNonZero(expr.left)) {
        importOrder("${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.num.nonzero")
        return
    }
    val type = types.itemOf(expr.left) ?: return
    val struct = type.item as? Item.Struct ?: return
    if (!derivesOrder(struct) || struct.generics.parameterNames().isEmpty()) return
    val subpackage = TranslationSession.crateInference.packageOf(type.module)
    importOrder(listOfNotNull(currentNamespacePrefix(), subpackage.ifEmpty { null }).joinToString("."))
}

private fun KotlinJ2KEmitter.importOrder(from: String) {
    if (from == headerContext.packageName) return
    extraTypePathImports += "import $from.compareTo"
    operatorImports += "import $from.compareTo"
}
