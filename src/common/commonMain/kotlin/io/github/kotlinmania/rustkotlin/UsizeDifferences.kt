package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.SynType

/**
 * [rendered], the Kotlin of [expr], with the floor of a `usize` in it. A `usize` is a Kotlin `Int` that is never below
 * zero: the library's `checkedSub` of an `Int` finds nothing wrong with 3 - 5, and Rust's of a `usize` gives `None`.
 */
internal fun KotlinJ2KEmitter.withUsizeFloor(expr: Expr, rendered: String, selfTypeName: String?): String {
    if (headerContext.rawAbiMode) return rendered
    val (method, receiver) =
        when (expr) {
            is Expr.MethodCall -> expr.method.cleanIdent() to expr.receiver
            is Expr.Call -> {
                val path = (unwrapParenOrGroupExpr(expr.func) as? Expr.Path)?.takeIf { it.qself == null }?.path?.cleanIdentStrings()
                if (path?.size != 2 || path.first() != "usize") return rendered
                path.last() to null
            }
            else -> return rendered
        }
    val called = FLOORED[method] ?: return rendered
    if ((receiver != null && !isUsizeValue(receiver) && !isOfUsize(expr)) || ".$called(" !in rendered) return rendered
    val ofInt = called.removeSuffix("Signed")
    val text =
        if (ofInt == called) {
            rendered
        } else {
            CoreIntrinsicLowering.registerCoreImport(this, "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.num.$ofInt")
            rendered.replace(".$called(", ".$ofInt(")
        }
    return when {
        ofInt.startsWith("checked") -> "$text?.takeIf { it >= 0 }"
        called == "absDiff" -> "$text.toInt()"
        ofInt.startsWith("saturating") -> "$text.coerceAtLeast(${if (receiver != null && inferExprRenderedType(receiver, selfTypeName) == "Long") "0L" else "0"})"
        else -> "$text.let { (value, _) -> Pair(value, value < 0) }"
    }
}

private fun KotlinJ2KEmitter.isUsizeValue(expr: Expr): Boolean {
    val type = expressionTypes?.typeOf(expr) ?: sourceInitializerType(expr) ?: return false
    val value = if (type is SynType.Reference) type.elem else type
    return (value as? SynType.Path)?.path?.singleSegment()?.cleanIdent() == "usize"
}

/** Whether the other side of a subtraction is a `usize`, which the receiver is then as well. */
private fun KotlinJ2KEmitter.isOfUsize(expr: Expr): Boolean =
    expr is Expr.MethodCall && expr.method.cleanIdent().endsWith("_sub") && expr.args
        .toList()
        .singleOrNull()
        ?.let { isUsizeValue(it) } == true

private val FLOORED =
    mapOf(
        "abs_diff" to "absDiff",
        "checked_sub" to "checkedSub",
        "saturating_sub" to "saturatingSub",
        "overflowing_sub" to "overflowingSub",
        "checked_add_signed" to "checkedAddSigned",
        "saturating_add_signed" to "saturatingAddSigned",
    )
