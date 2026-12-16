package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.SynType

/**
 * `&mut x.0` as an argument, where `x` keeps its array in native memory for C to read. The field gives a copy there,
 * so what the callee writes into the copy is put back after the call.
 */
internal fun KotlinJ2KEmitter.tryExtractHeldArrayArg(
    argExpr: Expr,
    argIndex: Int,
    indent: String,
    selfTypeName: String?,
): Triple<String, String, String>? {
    val reference = unwrapParenOrGroupExpr(argExpr) as? Expr.Reference ?: return null
    if (reference.mutability == null) return null
    val place = unwrapParenOrGroupExpr(reference.expr) as? Expr.Field ?: return null
    val type = expandValueAlias(inferExprRenderedType(place, selfTypeName))?.trim() ?: return null
    if (type !in PRIMITIVE_ARRAY_TYPES) return null
    val owner = inferExprRenderedType(place.base, selfTypeName)?.headKotlinTypePath()?.simpleKotlinTypeName() ?: return null
    if (!isHeldInNativeMemory(owner)) return null
    val field = renderExpr(place, indent, selfTypeName)
    val lent = "subSlice$argIndex"
    return Triple("val $lent = $field", lent, "$field = $lent")
}

/** Whether the array that the newtype [owner] is made of lives in a native cell. */
private fun KotlinJ2KEmitter.isHeldInNativeMemory(owner: String): Boolean {
    val struct =
        sameFileNestedItems(file.items)
            .filterIsInstance<Item.Struct>()
            .firstOrNull { !itemHasDocOnlyCfg(it) && rustTypeIdentToKotlin(it.ident.toString()) == owner }
    if (struct != null) return sourceTransparentField(struct, owner) != null
    return scopedAbiKeysForRenderedType(owner).any { it in headerContext.crateTransparentArrayNewtypes }
}

/** Whether [expr] is a local that Rust has as a `&[u64]` and Kotlin as an array of its own, as `let one = &one[..n]` makes. */
internal fun KotlinJ2KEmitter.isArrayGivenAsSlice(expr: Expr, selfTypeName: String?): Boolean {
    val local = unwrapParenOrGroupExpr(expr) as? Expr.Path ?: return false
    val slice = expressionTypes?.typeOf(local) as? SynType.Reference ?: return false
    return slice.mutability == null && slice.elem is SynType.Slice && inferExprRenderedType(local, selfTypeName)?.trim() in PRIMITIVE_ARRAY_TYPES
}

/** `&array[..]`, the whole of an array of integers as the slice that Kotlin has as a list: the type of that list. */
internal fun KotlinJ2KEmitter.wholeArrayAsList(
    expr: Expr,
    selfTypeName: String?,
): String? {
    val reference = unwrapParenOrGroupExpr(expr) as? Expr.Reference ?: return null
    if (reference.mutability != null) return null
    val place = unwrapParenOrGroupExpr(reference.expr) as? Expr.Index ?: return null
    val range = unwrapParenOrGroupExpr(place.index) as? Expr.Range ?: return null
    if (range.start != null || range.end != null) return null
    val type = expandValueAlias(inferExprRenderedType(place.expr, selfTypeName))?.trim() ?: return null
    if (type !in PRIMITIVE_ARRAY_TYPES) return null
    return "List<${PrimitiveArrayTypeCatalog.elemType(type, "Float")}>"
}
