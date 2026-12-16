package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.gen.Fold

/**
 * [file] with `out[out.len() - 1] &= mask` for `*out.last_mut().unwrap() &= mask`: Kotlin has no reference to an element, and
 * writes to it by its place in the list. Both panic where there is none.
 */
internal fun withWrittenElements(file: File): File =
    object : Fold() {
        override fun foldExpr(e: Expr): Expr =
            when (val folded = super.foldExpr(e)) {
                is Expr.Assign -> writtenElement(folded.left)?.let { folded.copy(left = it) } ?: folded
                is Expr.Binary -> if (folded.op.assigns()) writtenElement(folded.left)?.let { folded.copy(left = it) } ?: folded else folded
                else -> folded
            }
    }.foldFile(file)

private fun writtenElement(place: Expr): Expr? {
    val unwrapped = (unwrapExprParens(place) as? Expr.Unary)?.takeIf { it.op is UnOp.Deref }?.expr?.let(::unwrapExprParens) as? Expr.MethodCall ?: return null
    if (unwrapped.method.cleanIdent() !in setOf("unwrap", "expect")) return null
    val element = unwrapExprParens(unwrapped.receiver) as? Expr.MethodCall ?: return null
    if (!element.args.isEmpty() || !element.receiver.isPlace()) return null
    val list = element.receiver.toTokenStream()
    return when (element.method.cleanIdent()) {
        "last_mut" -> parseRustExpr("$list[$list.len() - 1]")
        "first_mut" -> parseRustExpr("$list[0]")
        else -> null
    }
}

/** Whether this names a value without doing anything: `self.limbs`. */
private fun Expr.isPlace(): Boolean =
    when (this) {
        is Expr.Path -> true
        is Expr.Field -> base.isPlace()
        else -> false
    }
