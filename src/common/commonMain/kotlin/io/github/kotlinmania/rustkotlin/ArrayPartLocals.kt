package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.RangeLimits
import io.github.kotlinmania.syn.token.And
import io.github.kotlinmania.syn.token.Mut

/**
 * `let part = &mut array[range];`, for an array the library has no live view of: [value] is a list over those elements
 * of the array itself.
 */
internal class ArrayPart(
    val value: String,
    val type: String,
)

internal fun KotlinJ2KEmitter.mutableArrayPart(
    initializer: Expr,
    indent: String,
    selfTypeName: String?,
): ArrayPart? {
    val borrow = (unwrapParenOrGroupExpr(initializer) as? Expr.Reference)?.takeIf { it.mutability != null } ?: return null
    val part = arrayRange(borrow.expr, indent, selfTypeName) ?: return null
    if (part.type !in PRIMITIVE_ARRAY_TYPES || liveArrayViewType(part.type) != null) return null
    return ArrayPart(part.ownView(indent), "MutableList<${PrimitiveArrayTypeCatalog.elemType(part.type, "Float")}>")
}

/**
 * `array[range]` where [array] is an array of primitives or a `Vec`, as the place it is in Rust: the elements from [start]
 * up to [end] of the array itself, where Kotlin's `sliceArray` would give a copy of them.
 */
internal class ArrayRange(
    val base: Expr,
    val array: String,
    val type: String,
    val start: String,
    val end: String,
    /** Where the part begins and all its indices, by the type that [array] is indexed by: a `Vec` takes a `usize`. */
    val first: String,
    val indices: String,
) {
    fun ownView(indent: String): String = "${renderOwnArrayView(array, type, indent)}.subList($start, $end)"
}

/** The indices of [list], the Kotlin text of [expr], by the type that it is indexed by: a `Vec` takes a `usize`. */
internal fun KotlinJ2KEmitter.indicesOf(expr: Expr, list: String, selfTypeName: String?): String {
    val inferred = inferExprRenderedType(expr, selfTypeName)
    return when {
        isLibraryVec(inferred) -> {
            recordMemberResolvedCoreExt("len")
            "0u.toUsize() until $list.len()"
        }
        !headerContext.rawAbiMode &&
            inferred
                ?.removeSuffix("?")
                ?.trim()
                ?.asKotlinRenderedType()
                ?.simpleName in setOf("SliceRef", "SliceMut", "RustArray") ->
            "0u.toUsize() until $list.len"
        else -> "$list.indices"
    }
}

/** Whether [type] is the library's `Vec` where its functions take a `usize` as they do in Rust. */
internal fun KotlinJ2KEmitter.isLibraryVec(type: String?): Boolean =
    !headerContext.rawAbiMode && type?.asKotlinRenderedType()?.simpleName == "Vec" && "Vec" !in inspector.declaredTypeNames

internal fun KotlinJ2KEmitter.arrayRange(
    expr: Expr,
    indent: String,
    selfTypeName: String?,
): ArrayRange? {
    if (headerContext.rawAbiMode) return null
    val place = unwrapParenOrGroupExpr(expr) as? Expr.Index ?: return null
    val range = unwrapParenOrGroupExpr(place.index) as? Expr.Range ?: return null
    val source = unwrapParenOrGroupExpr(place.expr)
    if (!source.canBeReadAgain()) return null
    val type = expandValueAlias(inferExprRenderedType(source, selfTypeName))?.trim() ?: return null
    val isVec = type.asKotlinRenderedType()?.simpleName == "Vec" && "Vec" !in inspector.declaredTypeNames
    if (type !in PRIMITIVE_ARRAY_TYPES && !isVec) return null
    val array = renderExpr(source, indent, selfTypeName)
    val end = range.end?.let { renderKotlinBound(it, indent, selfTypeName) }
    val isClosed = range.limits is RangeLimits.Closed
    val start = range.start?.let { renderKotlinBound(it, indent, selfTypeName) } ?: "0"
    val lastIndex =
        when {
            end == null ->
                if (isVec) {
                    recordMemberResolvedCoreExt("len")
                    "$array.len().toIndex()"
                } else {
                    "$array.size"
                }
            isClosed -> "($end) + 1"
            else -> end
        }
    val first = if (isVec) range.start?.let { renderUsize(it, indent, selfTypeName) } ?: "0u.toUsize()" else start
    return ArrayRange(
        base = source,
        array = array,
        type = type,
        start = start,
        end = lastIndex,
        first = first,
        indices =
            if (isVec) {
                val endUsize =
                    range.end?.let { renderUsize(it, indent, selfTypeName) } ?: run {
                        recordMemberResolvedCoreExt("len")
                        "$array.len()"
                    }
                "$first ${if (isClosed) ".." else "until"} $endUsize"
            } else {
                "$start until $lastIndex"
            },
    )
}

/** Whether naming this place twice means the same place both times and does nothing else. */
private fun Expr.canBeReadAgain(): Boolean =
    when (this) {
        is Expr.Path -> true
        is Expr.Field -> base.canBeReadAgain()
        is Expr.Paren -> expr.canBeReadAgain()
        is Expr.Index -> expr.canBeReadAgain() && (index is Expr.Path || index is Expr.Lit)
        else -> false
    }

/** `array[range]` whose elements are written to: a list over the elements of the array or the `Vec` itself. */
internal fun KotlinJ2KEmitter.renderWrittenPart(
    expr: Expr,
    indent: String,
    selfTypeName: String?,
): String? {
    val part = unwrapParenOrGroupExpr(expr) as? Expr.Index ?: return null
    if (unwrapParenOrGroupExpr(part.index) !is Expr.Range) return null
    val borrow = Expr.Reference(emptyList(), And.default(), Mut.default(), part)
    mutableArrayPart(borrow, indent, selfTypeName)?.let { return it.value }
    val type = expandValueAlias(inferExprRenderedType(part.expr, selfTypeName))?.trim() ?: return null
    val isVec = type.asKotlinRenderedType()?.simpleName == "Vec" && "Vec" !in inspector.declaredTypeNames
    val isNativeMutSlice =
        !headerContext.rawAbiMode &&
            type.asKotlinRenderedType()?.simpleName in setOf("SliceMut", "RustArray")
    return if (isVec || isNativeMutSlice || liveArrayViewType(type) != null) renderExpr(borrow, indent, selfTypeName) else null
}

/** `array[range].fill(x)`: Kotlin's own function for a range of an array. */
internal fun KotlinJ2KEmitter.renderRangedArrayMethod(
    call: Expr.MethodCall,
    indent: String,
    selfTypeName: String?,
): String? {
    if (call.method.cleanIdent() !in RANGED_ARRAY_METHODS) return null
    val part = arrayRange(call.receiver, indent, selfTypeName)?.takeIf { it.type in PRIMITIVE_ARRAY_TYPES } ?: return null
    val onWhole = renderExpr(call.copy(receiver = part.base), indent, selfTypeName).trim()
    val range = (unwrapParenOrGroupExpr(call.receiver) as Expr.Index).index.let(::unwrapParenOrGroupExpr) as Expr.Range
    if (range.start == null && range.end == null) return onWhole
    if (!onWhole.endsWith(")")) return null
    val opened = onWhole.removeSuffix(")")
    return "$opened${if (opened.endsWith("(")) "" else ", "}${part.start}, ${part.end})"
}

private val RANGED_ARRAY_METHODS = setOf("fill", "reverse", "sort", "sort_unstable")
