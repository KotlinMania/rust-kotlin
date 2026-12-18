package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.ForeignItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.SynType

/**
 * A C function this file binds, passed to a foreign function where C takes a function pointer. Rust hands C the
 * function's own address there, so the argument is that address: the property the bindings give it, held as the
 * runtime's address type. Null when the call is not that, and the argument is then written as any other.
 *
 * A function of the port has no C address. Passed there it stays a Kotlin function, which the address type does
 * not accept, so the call does not compile: nothing is handed to C in its place.
 */
internal fun KotlinJ2KEmitter.renderBoundCFunctionArgument(
    callee: Expr,
    paramTy: SynType?,
    arg: Expr,
): String? {
    val nullable = ffiCollector.foreignFunctionPointerNullability(paramTy) ?: return null
    boundCFunctionOf(callee) ?: return null
    var value = unwrapParenOrGroupExpr(arg)
    // `Some(f)` where C may be given no function, and `f as unsafe extern "C" fn(..)`, are still `f`.
    while (true) {
        value =
            when {
                value is Expr.Cast -> unwrapParenOrGroupExpr(value.expr)
                nullable && value is Expr.Call && singlePlainIdentOf(value.func) == "Some" && value.args.size == 1 ->
                    unwrapParenOrGroupExpr(value.args.toList().single())
                else -> break
            }
    }
    val (rawName, attrs, kotlinName) = boundCFunctionOf(value) ?: return null
    val addressName =
        ffiCollector.recordForeignFunctionAddress(
            fnKotlinName = kotlinName,
            cSymbolName = ffiCollector.foreignLinkName(attrs, rawName),
            existingScopeNames = ffiCollector.declaredModuleSymbolNames() + inspector.declaredTopLevelFnRawNames.map(::rustFunctionIdentToKotlin),
        )
    ffiCollector.cFnPtrImport(headerContext.packageName)?.let { CoreIntrinsicLowering.registerCoreImport(this, it) }
    return "$C_FN_PTR_TYPE { $addressName }"
}

private fun KotlinJ2KEmitter.singlePlainIdentOf(expr: Expr): String? {
    val path = (unwrapParenOrGroupExpr(expr) as? Expr.Path)?.takeIf { it.qself == null } ?: return null
    val segment =
        path.path.segments
            .toList()
            .singleOrNull()
            ?.takeIf { it.arguments is PathArguments.None } ?: return null
    return segment.cleanIdent()
}

/** The foreign function [expr] names: its Rust name, its attributes and its Kotlin name. Null for anything else. */
private fun KotlinJ2KEmitter.boundCFunctionOf(expr: Expr): Triple<String, List<Attribute>, String>? {
    val rawName = singlePlainIdentOf(expr) ?: return null
    for (item in activeLocalBlockItems) {
        if (item !is Item.ForeignMod || itemHasDocOnlyCfg(item)) continue
        for (foreign in item.items) {
            if (foreign is ForeignItem.Fn &&
                !foreignItemHasDocOnlyCfg(foreign) &&
                foreign.sig.ident
                    .toString()
                    .removePrefix("r#") == rawName
            ) {
                return Triple(rawName, foreign.attrs, activeLocalForeignFnRenames[rawName] ?: rustFunctionIdentToKotlin(rawName))
            }
        }
    }
    if (scopeBuilder.resolveLocalKotlinName(rawName) != null) return null
    val attrs = inspector.topLevelForeignFnAttrs[rawName] ?: return null
    return Triple(rawName, attrs, inspector.collidingTopLevelForeignFnRenames[rawName] ?: rustFunctionIdentToKotlin(rawName))
}
