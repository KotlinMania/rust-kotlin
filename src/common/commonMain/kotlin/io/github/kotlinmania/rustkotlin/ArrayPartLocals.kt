package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.RangeLimits
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.gen.Visit

/**
 * `let part = &mut array[range];`, for an array the library has no live view of: the local is a list of those elements,
 * and [writeBack] stores them in the array again. It is null where the local takes the name of the array itself, which
 * nothing can read after that.
 */
internal class ArrayPart(
    val value: String,
    val type: String,
    private val array: String,
    private val start: String?,
    private val isArrayHidden: Boolean,
) {
    fun writeBack(local: String): String? {
        if (isArrayHidden) return null
        val index = if (start == null || start == "0") "partIdx" else "($start) + partIdx"
        return "for (partIdx in $local.indices) $array[$index] = $local[partIdx]"
    }
}

internal fun KotlinJ2KEmitter.mutableArrayPart(
    initializer: Expr,
    localRaw: String?,
    indent: String,
    selfTypeName: String?,
): ArrayPart? {
    if (headerContext.rawAbiMode || localRaw == null) return null
    val borrow = (unwrapParenOrGroupExpr(initializer) as? Expr.Reference)?.takeIf { it.mutability != null } ?: return null
    val place = unwrapParenOrGroupExpr(borrow.expr) as? Expr.Index ?: return null
    val range = unwrapParenOrGroupExpr(place.index) as? Expr.Range ?: return null
    val source = unwrapParenOrGroupExpr(place.expr)
    if (source !is Expr.Path && source !is Expr.Field) return null
    val arrayType = inferExprRenderedType(source, selfTypeName)?.trim() ?: return null
    if (arrayType !in PRIMITIVE_ARRAY_TYPES || liveArrayViewType(arrayType) != null) return null
    val array = renderExpr(source, indent, selfTypeName)
    val start = range.start?.let { renderTypedNumericInitializer(it, NumericKind.I32, indent, selfTypeName) }
    val end = range.end?.let { renderTypedNumericInitializer(it, NumericKind.I32, indent, selfTypeName) }
    val endExclusive =
        when {
            end == null -> "$array.size"
            range.limits is RangeLimits.Closed -> "($end) + 1"
            else -> end
        }
    return ArrayPart(
        value = "$array.asList().subList(${start ?: "0"}, $endExclusive).toMutableList()",
        type = "MutableList<${PrimitiveArrayTypeCatalog.elemType(arrayType, "Float")}>",
        array = array,
        start = start,
        isArrayHidden = (source as? Expr.Path)?.path?.singleSegment()?.cleanIdent() == localRaw,
    )
}

/** What stores the array parts that [stmt] can write in their arrays again. */
internal fun KotlinJ2KEmitter.arrayPartWriteBacks(stmt: Stmt): List<String> {
    if (currentArrayPartWriteBacks.isEmpty()) return emptyList()
    val named = linkedSetOf<String>()
    object : Visit() {
        override fun visitPath(p: Path) {
            p
                .singleSegment()
                ?.cleanIdent()
                ?.let(scopeBuilder::resolveLocalKotlinName)
                ?.let(named::add)
            super.visitPath(p)
        }
    }.visitStmt(stmt)
    return named.mapNotNull(currentArrayPartWriteBacks::get)
}

/**
 * The lines of a statement that is followed by [writeBacks]. A value the statement returns or ends the block with is
 * computed first, since computing it may write the parts.
 */
internal fun linesWithWriteBacks(
    rendered: String,
    writeBacks: List<String>,
    isBlockValue: Boolean,
    indent: String,
): List<String> {
    val after = writeBacks.map { "$indent$it" }
    val statement = rendered.trimStart()
    return when {
        after.isEmpty() || rendered.isBlank() -> listOf(rendered)
        statement.startsWith("return ") ->
            listOf("${indent}val partsValue = ${statement.removePrefix("return ")}") + after + "${indent}return partsValue"
        isBlockValue -> listOf("${indent}val partsValue = $statement") + after + "${indent}partsValue"
        else -> listOf(rendered) + after
    }
}
