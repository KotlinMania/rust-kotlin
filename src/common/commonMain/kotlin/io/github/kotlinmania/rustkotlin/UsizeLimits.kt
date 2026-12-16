package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType

private const val WIDEST_USIZE: String = "Int.MAX_VALUE"

/**
 * `u32::MAX as usize`, and `u64::MAX` likewise, as the greatest `usize` there is: an `Int` does not hold the number, and
 * the one with its bits is -1, which every length is above.
 */
internal fun KotlinJ2KEmitter.renderWidestUsize(expr: Expr.Cast): String? =
    WIDEST_USIZE.takeIf { isUsize(expr.ty) && isWiderThanUsize(expr.expr) && writesUsizeAsInt() }

/** The same of a call of a function of the crate that only converts what it is given: `usize_from_u32(u32::MAX)`. */
internal fun KotlinJ2KEmitter.renderWidestUsize(expr: Expr.Call): String? {
    val argument = expr.args.toList().singleOrNull() ?: return null
    if (!isWiderThanUsize(argument)) return null
    val path = (unwrapParenOrGroupExpr(expr.func) as? Expr.Path)?.takeIf { it.qself == null }?.path ?: return null
    val function = expressionTypes?.itemAt(path)?.item as? Item.Fn ?: return null
    val parameter =
        (
            function.sig.inputs
                .toList()
                .singleOrNull() as? FnArg.Typed
        )?.patType?.pat as? Pat.Ident ?: return null
    val body = (function.block.stmts.singleOrNull() as? Stmt.ExprStmt)?.takeIf { it.semiToken == null }?.expr as? Expr.Cast ?: return null
    val converted = (unwrapParenOrGroupExpr(body.expr) as? Expr.Path)?.path?.singleSegment()?.cleanIdent()
    return WIDEST_USIZE.takeIf { converted == parameter.ident.cleanIdent() && isUsize(body.ty) && writesUsizeAsInt() }
}

private fun KotlinJ2KEmitter.writesUsizeAsInt(): Boolean =
    !headerContext.rawAbiMode && resolvePointerSizedNumericKind(signed = true) == NumericKind.I32

private fun isUsize(type: SynType): Boolean = (unwrapSynType(type) as? SynType.Path)?.path?.isIdent("usize") == true

private fun KotlinJ2KEmitter.isWiderThanUsize(expr: Expr): Boolean {
    val path = (unwrapParenOrGroupExpr(expr) as? Expr.Path)?.takeIf { it.qself == null }?.path?.cleanIdentStrings() ?: return false
    return path.takeLast(2).let { it == listOf("u32", "MAX") || it == listOf("u64", "MAX") }
}
