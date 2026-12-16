package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Item

/**
 * [expr], a call of an iterator's or a slice's method that Kotlin's collections have in another form, or null.
 *
 * Most adapters are written with the function of a Kotlin list of the same name, which goes through all of it at once.
 * What is asked for as an iterator, or never ends, is written as a sequence, which like Rust's goes as far as it is read.
 */
internal fun KotlinJ2KEmitter.renderIteratorCall(expr: Expr.MethodCall, indent: String, selfTypeName: String?): String? {
    if (expr.turbofish != null || hasCrateDeclaredTrait("Iterator")) return null
    val argument = expr.args.toList().singleOrNull()
    val expected = currentExpectedParseTargetType.orEmpty()
    return when (expr.method.cleanIdent()) {
        "len", "size_hint" -> {
            if (argument != null || !isExactSizeIterator(expr.receiver, selfTypeName, isHint = expr.method.cleanIdent() == "size_hint")) return null
            val size = "${receiverText(expr, indent, selfTypeName)}.size"
            if (expr.method.cleanIdent() == "len") size else "$size.let { n -> Pair(n, n) }"
        }
        "flat_map" -> {
            if (argument == null || !expected.startsWith("Iterator<")) return null
            "${receiverText(expr, indent, selfTypeName)}.asSequence().flatMap(${renderUnexpected(argument, indent, selfTypeName)}).iterator()"
        }
        "peekable" -> {
            if (argument != null || !expected.startsWith("ArrayDeque<")) return null
            "ArrayDeque(${renderUnexpected(expr.receiver, indent, selfTypeName)})"
        }
        "next_if_eq" -> {
            val type = inferExprRenderedType(expr.receiver, selfTypeName)?.takeIf { it.startsWith("ArrayDeque<") } ?: return null
            val element = type.asKotlinRenderedType()?.singleArgOf("ArrayDeque") ?: return null
            val wanted = (unwrapParenOrGroupExpr(argument ?: return null) as? Expr.Reference)?.expr ?: argument
            val receiver = receiverText(expr, indent, selfTypeName)
            val value = renderTypedNumericInitializer(wanted, resolveNumericKind(element), indent, selfTypeName)
            "$receiver.firstOrNull()?.takeIf { it == $value }?.also { $receiver.removeFirst() }"
        }
        "rchunks" -> {
            if (argument == null || !isArrayOrListType(inferExprRenderedType(expr.receiver, selfTypeName))) return null
            val size = renderExpr(argument, indent, selfTypeName)
            "${receiverText(expr, indent, selfTypeName)}.let { whole -> (whole.size downTo 1 step $size).map { end -> whole.subList(maxOf(0, end - $size), end) } }"
        }
        "chain" -> {
            val repeated = unwrapRepeatSourceArg(argument ?: return null) ?: return null
            val element = inferExprRenderedType(expr.receiver, selfTypeName)?.let { extractIndexedElementRenderedType(it, selfTypeName) }
            val value = renderTypedNumericInitializer(repeated, element?.let(::resolveNumericKind), indent, selfTypeName)
            "(${receiverText(expr, indent, selfTypeName)}.asSequence() + generateSequence { $value })"
        }
        else -> null
    }
}

/** Whether [receiver] is a Kotlin collection for being an `ExactSizeIterator`. A class of the crate has its own [isHint]. */
private fun KotlinJ2KEmitter.isExactSizeIterator(receiver: Expr, selfTypeName: String?, isHint: Boolean): Boolean {
    val head = inferExprRenderedType(receiver, selfTypeName)?.removeSuffix("?")?.headKotlinTypePath()?.simpleKotlinTypeName() ?: return false
    if (head in activeTypeParamNames) return "ExactSizeIterator" in currentTypeParamTraitBounds[head].orEmpty()
    return head == "Collection" || (!isHint && "len" !in inspector.instanceMethodsByType[head].orEmpty() && expressionTypes?.hasExactSize(head) == true)
}

/** [function], which gives arrays of integers, for a parameter whose function gives lists, or null where it is not one. */
internal fun KotlinJ2KEmitter.renderFunctionGivingLists(function: Expr, indent: String, selfTypeName: String?): String? {
    if (function !is Expr.Path || expressionTypes?.givesArrayForList(function) != true) return null
    val rendered = renderExpr(function, indent, selfTypeName)
    return if (rendered.startsWith("{")) "${rendered.removeSuffix("}").trimEnd()}.asList() }" else "{ ${rendered.removePrefix("::")}(it).asList() }"
}

private fun KotlinJ2KEmitter.receiverText(expr: Expr.MethodCall, indent: String, selfTypeName: String?): String =
    atomicRecvExpr(expr.receiver, renderUnexpected(expr.receiver, indent, selfTypeName))

/** [expr] as it is written where nothing asks it for a type. */
private fun KotlinJ2KEmitter.renderUnexpected(expr: Expr, indent: String, selfTypeName: String?): String =
    withExpectedTargetAndKind(null, null) { renderExpr(expr, indent, selfTypeName) }

/** The type that Kotlin has for what [expr] gives, where [renderIteratorCall] writes it as a list. */
internal fun KotlinJ2KEmitter.iteratorCallType(expr: Expr.MethodCall, selfTypeName: String?): String? {
    val isRepeated = expr.method.cleanIdent() == "chain" && expr.args.first()?.let(::unwrapRepeatSourceArg) != null
    if ((!isRepeated && expr.method.cleanIdent() != "rchunks") || hasCrateDeclaredTrait("Iterator")) return null
    val receiver = inferExprRenderedType(expr.receiver, selfTypeName)?.takeIf { isRepeated || isArrayOrListType(it) }
    val element = receiver?.let { extractIndexedElementRenderedType(it, selfTypeName) }
    return element?.let { if (isRepeated) "Sequence<$it>" else "List<List<$it>>" }
}

/**
 * What a class of the crate has in place of `ExactSizeIterator`: it is a Kotlin collection, which knows its size. Null
 * where the class has a function of its own that a collection has too.
 */
internal fun KotlinJ2KEmitter.exactSizeSupertype(attachedImpls: List<Item.Impl>, item: String, indent: String): Pair<String, String>? {
    if (hasCrateDeclaredTrait("Iterator") || "AbstractCollection" in inspector.declaredTypeNames) return null
    val exact = attachedImpls.filterNot { isDocOnlyCfgAttribute(it.attrs) }.firstOrNull { it.traitPath?.path?.lastCleanIdent() == "ExactSizeIterator" } ?: return null
    if (attachedImpls.flatMap { it.fns() }.any { it.sig.cleanFnName() in COLLECTION_METHODS }) return null
    val size = if (exact.fns().any { it.sig.cleanFnName() == "len" }) "this.len()" else "this.sizeHint().first"
    return "AbstractCollection<$item>()" to "${indent}override val size: Int\n$indent    get() = $size"
}

private val COLLECTION_METHODS = setOf("is_empty", "contains", "clear", "remove", "add", "size", "stream", "to_array")
