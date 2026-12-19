package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.ExprParse
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.parse2

/** `vec![0; n].into_boxed_slice()` as the list of `n` zeros that it is: nothing can be added to a `Box<[T]>`. */
internal fun KotlinJ2KEmitter.renderBoxedSlice(expr: Expr.MethodCall, indent: String, selfTypeName: String?): String? {
    if (!isIntoBoxedSlice(expr)) return null
    val target = if (!headerContext.rawAbiMode) "RustArray" else "List"
    return renderRepeatedNumber(expr.receiver, expr, target, indent, selfTypeName)
}

/** What `Box::leak` lends of a boxed slice as the list that can be written to, which nothing else holds. */
internal fun KotlinJ2KEmitter.renderLeakedSlice(expr: Expr.Call, indent: String, selfTypeName: String?): String? {
    val called = (unwrapExprParens(expr.func) as? Expr.Path)?.takeIf { it.qself == null }?.path?.cleanIdentStrings()
    if (called?.takeLast(2) != listOf("Box", "leak") || "Box" in inspector.declaredTypeNames) return null
    val boxed =
        expr.args
            .toList()
            .singleOrNull()
            ?.let(::unwrapExprParens) as? Expr.MethodCall ?: return null
    if (!isIntoBoxedSlice(boxed)) return null
    if (!headerContext.rawAbiMode) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
        renderRepeatedNumber(boxed.receiver, boxed, "RustArray", indent, selfTypeName)?.let { return "$it.also { it.disarmCleaner() }" }
        val copied = (unwrapExprParens(boxed.receiver) as? Expr.MethodCall)?.takeIf { it.method.cleanIdent() == "to_vec" && it.args.isEmpty() }?.receiver
        val list = withExpectedTargetAndKind(null, null) { renderExpr(copied ?: boxed, indent, selfTypeName) }
        return "RustArray.fromSliceCopy(${atomicRecvExpr(copied ?: boxed, list)}).also { it.disarmCleaner() }"
    }
    renderRepeatedNumber(boxed.receiver, boxed, "MutableList", indent, selfTypeName)?.let { return it }
    val copied = (unwrapExprParens(boxed.receiver) as? Expr.MethodCall)?.takeIf { it.method.cleanIdent() == "to_vec" && it.args.isEmpty() }?.receiver
    val list = withExpectedTargetAndKind(null, null) { renderExpr(copied ?: boxed, indent, selfTypeName) }
    return "${atomicRecvExpr(copied ?: boxed, list)}.toMutableList()"
}

private fun isIntoBoxedSlice(call: Expr.MethodCall): Boolean = call.method.cleanIdent() == "into_boxed_slice" && call.args.isEmpty()

/** The [list] of what `vec![0; n]` repeats, where that is a number: anything else is cloned for each place. */
private fun KotlinJ2KEmitter.renderRepeatedNumber(
    vec: Expr,
    boxed: Expr,
    list: String,
    indent: String,
    selfTypeName: String?,
): String? {
    val mac = (unwrapExprParens(vec) as? Expr.Macro)?.mac?.takeIf { it.path.lastCleanIdent() == "vec" } ?: return null
    val (element, count) = repeatedParts(mac.tokens)?.toList()?.map { parse2(ExprParse::parse, it.clone()).getOrNull() ?: return null } ?: return null
    val expected =
        currentExpectedParseTargetType
            ?.asKotlinRenderedType()
            ?.takeIf { it.simpleName in setOf("List", "MutableList", "RustArray", "SliceRef", "SliceMut") }
            ?.typeArgs
            ?.singleOrNull()
    val type = expected ?: inferredElementType(boxed) ?: inferExprRenderedType(element, selfTypeName) ?: return null
    val kind = resolveNumericKind(type)
    if (kind == null && (element as? Expr.Lit)?.lit !is Lit.Bool) return null
    val value = withExpectedTargetAndKind(type, kind) { renderTypedNumericInitializer(element, kind, indent, selfTypeName) }
    val size =
        withExpectedTargetAndKind(null, NumericKind.I32) {
            normalizeArrayLengthToIntExpr(renderTypedNumericInitializer(count, NumericKind.I32, indent, selfTypeName), count, selfTypeName)
        }
    if (list == "RustArray") {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
        val layoutExpr = resolveRustArrayElementLayoutExpr(null, type, selfTypeName)
        return if (isZeroLiteralExpr(element)) {
            "RustArray.zeroed($size, $layoutExpr)"
        } else {
            "RustArray.filled($size, $value, $layoutExpr)"
        }
    }
    return "$list($size) { $value }"
}

private fun KotlinJ2KEmitter.inferredElementType(slice: Expr): String? =
    expressionTypes
        ?.typeOf(slice)
        ?.let { renderType(it, null) }
        ?.asKotlinRenderedType()
        ?.typeArgs
        ?.singleOrNull()
