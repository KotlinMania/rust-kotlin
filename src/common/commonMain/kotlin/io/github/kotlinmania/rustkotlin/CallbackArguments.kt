package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.SynType

/**
 * A C callback handed to a function of another file. Each file declares the callback interfaces it uses, so the two
 * name the same Rust `fn` type differently: the function is handed the callback's `invoke`, which fits both.
 */
internal fun KotlinJ2KEmitter.renderCallbackForOtherFile(
    callee: Expr,
    parameterType: SynType?,
    argument: Expr,
    indent: String,
    selfTypeName: String?,
): String? {
    if (parameterType == null || unwrapSynType(parameterType) !is SynType.FnPtr) return null
    if (argument !is Expr.Field && argument !is Expr.Path) return null
    val function = (unwrapParenOrGroupExpr(callee) as? Expr.Path)?.path?.lastCleanIdent() ?: return null
    if (localFileUniqueTopFn(function) != null) return null
    val type = inferExprRenderedType(argument, selfTypeName)?.trim() ?: return null
    if (type !in synthesizedSamFnPtrByName) return null
    val rendered = renderExpr(argument, indent, selfTypeName)
    return if (rendered.endsWith("::invoke")) rendered else "$rendered::invoke"
}
