package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.SynType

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
        "split", "split_whitespace", "lines", "char_indices" -> {
            if (!isRenderedRustOwnedString(inferExprRenderedType(expr.receiver, selfTypeName))) return null
            renderExpr(expr.copy(receiver = (parseRustExpr("x.as_str()") as Expr.MethodCall).copy(receiver = expr.receiver)), indent, selfTypeName)
        }
        "map" -> {
            val array = mappedArrayType(expr) ?: return null
            val callback = renderUnexpected(argument ?: return null, indent, selfTypeName)
            val recv = receiverText(expr, indent, selfTypeName)
            if (isIdentityLambdaText(callback)) {
                val recvTy = inferExprRenderedType(expr.receiver, selfTypeName)?.removeSuffix("?")?.trim()
                if (recvTy == array) "$recv.copyOf()" else "$recv.to$array()"
            } else {
                "$recv.map($callback).to$array()"
            }
        }
        "size_hint" -> {
            if (argument != null) return null
            val rawRecv = unwrapTrailingIterReceiver(expr.receiver)
            if (!isArrayOrListType(inferExprRenderedType(rawRecv, selfTypeName))) return null
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.slice.iter")
            "${atomicRecvExpr(rawRecv, renderUnexpected(rawRecv, indent, selfTypeName))}.iter().sizeHint()"
        }
        "count" -> {
            if (argument != null || !isKotlinIterated(expr.receiver, selfTypeName)) return null
            "${receiverText(expr, indent, selfTypeName)}.count().toUsize()"
        }
        "skip", "nth", "step_by", "windows" -> renderCountedAdapter(expr, argument ?: return null, indent, selfTypeName)
        "take", "repeat" -> {
            if (argument == null || headerContext.rawAbiMode || !isPointerSized(argument, selfTypeName)) return null
            val isText = inferExprRenderedType(expr.receiver, selfTypeName) in setOf("String", "CharSequence")
            if (if (expr.method.cleanIdent() == "repeat") !isText else !isKotlinIterated(expr.receiver, selfTypeName)) return null
            "${receiverText(expr, indent, selfTypeName)}.${expr.method.cleanIdent()}(${if (isText) renderKotlinIndex(argument, indent, selfTypeName) else renderKotlinCount(argument, indent, selfTypeName)})"
        }
        "flat_map" -> {
            if (argument == null || !expected.startsWith("FlatMap<")) return null
            if (!hasRustIteratorMemberMethod(expr.receiver, selfTypeName)) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.iter.adapters.flatten.flatMap")
            }
            "${receiverText(expr, indent, selfTypeName)}.flatMap(${renderUnexpected(argument, indent, selfTypeName)})"
        }
        "peekable" -> {
            if (argument != null || !expected.startsWith("Peekable<")) return null
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            val rawRecv = unwrapTrailingIterReceiver(expr.receiver)
            val isSliceOrArray = isArrayOrListType(inferExprRenderedType(rawRecv, selfTypeName))
            val hasMemberPeekable = isSliceOrArray || hasRustIteratorMemberMethod(expr.receiver, selfTypeName)
            if (hasMemberPeekable) {
                recordMemberResolvedCoreExt("peekable")
            } else {
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.iter.adapters.peekable.peekable")
                recordCoreExtTargetPkg("peekable", "$coreNs.iter.adapters.peekable")
            }
            if (isSliceOrArray) {
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.slice.iter")
                "${atomicRecvExpr(rawRecv, renderUnexpected(rawRecv, indent, selfTypeName))}.iter().peekable()"
            } else {
                "${receiverText(expr, indent, selfTypeName)}.peekable()"
            }
        }
        "next_if_eq" -> {
            val type = inferExprRenderedType(expr.receiver, selfTypeName)?.takeIf { it.headKotlinTypePath().simpleKotlinTypeName() == "Peekable" } ?: return null
            val element = type.asKotlinRenderedType()?.typeArgs?.lastOrNull() ?: return null
            val wanted = (unwrapParenOrGroupExpr(argument ?: return null) as? Expr.Reference)?.expr ?: argument
            val receiver = receiverText(expr, indent, selfTypeName)
            val value = renderTypedNumericInitializer(wanted, resolveNumericKind(element), indent, selfTypeName)
            "$receiver.nextIfEq($value)"
        }
        "rchunks" -> {
            if (argument == null || !isArrayOrListType(inferExprRenderedType(expr.receiver, selfTypeName))) return null
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.slice.rchunks")
            val size = renderTypedNumericInitializer(argument, NumericKind.USIZE, indent, selfTypeName)
            "${receiverText(expr, indent, selfTypeName)}.rchunks($size).toList()"
        }
        "chain" -> {
            val repeated = unwrapRepeatSourceArg(argument ?: return null) ?: return renderChain(expr, argument, indent, selfTypeName)
            val element = inferExprRenderedType(expr.receiver, selfTypeName)?.let { extractIndexedElementRenderedType(it, selfTypeName) }
            val value = renderTypedNumericInitializer(repeated, element?.let(::resolveNumericKind), indent, selfTypeName)
            "(${receiverText(expr, indent, selfTypeName)}.asSequence() + generateSequence { $value })"
        }
        else -> null
    }
}

/** An adapter that takes a count, as the function of a Kotlin collection that does the same. */
private fun KotlinJ2KEmitter.renderCountedAdapter(
    expr: Expr.MethodCall,
    count: Expr,
    indent: String,
    selfTypeName: String?,
): String? {
    val method = expr.method.cleanIdent()
    val isHeld = unwrapParenOrGroupExpr(expr.receiver) !is Expr.MethodCall
    if (!isKotlinIterated(expr.receiver, selfTypeName) || (isHeld && method != "windows")) return null
    val receiver = receiverText(expr, indent, selfTypeName)
    val number = renderKotlinCount(count, indent, selfTypeName)
    return when (method) {
        "skip" -> "$receiver.drop($number)"
        "nth" -> "$receiver.elementAtOrNull($number)"
        "windows" -> "$receiver.windowed($number)"
        else -> "$receiver.filterIndexed { at, _ -> at % $number == 0 }"
    }
}

/** Whether [expr] is the `count()` of a Kotlin collection. */
internal fun KotlinJ2KEmitter.isCountOfCollection(expr: Expr.MethodCall, selfTypeName: String?): Boolean =
    !hasCrateDeclaredTrait("Iterator") && isKotlinIterated(expr.receiver, selfTypeName)

/** Whether the functions of Kotlin's own collections go through [receiver]. */
private fun KotlinJ2KEmitter.isKotlinIterated(receiver: Expr, selfTypeName: String?): Boolean {
    if (headerContext.rawAbiMode) return false
    val head = inferExprRenderedType(receiver, selfTypeName)?.removeSuffix("?")?.headKotlinTypePath()?.simpleKotlinTypeName()
    if (head != null) return head in KOTLIN_ITERATED || head in PRIMITIVE_ARRAY_TYPES
    val call = unwrapParenOrGroupExpr(receiver) as? Expr.MethodCall ?: return false
    return call.method.cleanIdent() in ADAPTERS && expressionTypes?.itemOf(call.receiver) == null
}

private val KOTLIN_ITERATED = setOf("List", "MutableList", "ArrayList", "ArrayDeque", "Array", "Iterable", "Collection", "Sequence", "Set", "MutableSet", "SliceRef", "SliceMut", "RustArray")

private val ADAPTERS = setOf("iter", "iter_mut", "into_iter", "copied", "cloned", "filter", "map", "filter_map", "flat_map", "zip", "take_while", "skip_while", "chars", "bytes")

/** Whether [expr] is a crate `chain` method (such as `Buf::chain`) rather than `Iterator::chain`. */
private fun KotlinJ2KEmitter.isCrateChainCall(expr: Expr.MethodCall, selfTypeName: String?): Boolean {
    val recvTy = inferExprRenderedType(expr.receiver, selfTypeName)?.removeSuffix("?")?.trim()
    if (resolveBorrowedSliceMethod("chain", recvTy) != null) return true
    if (recvTy != null) {
        val simple = recvTy.headKotlinTypePath().simpleKotlinTypeName()
        if (simple !in KOTLIN_ITERATED && simple !in PRIMITIVE_ARRAY_TYPES) {
            if (resolveMethodSignatureForOwner(simple, "chain") != null ||
                "$simple.chain" in headerContext.crateInstanceMethodKeys
            ) {
                return true
            }
        }
    }
    return false
}

/** The elements of one iterator and then those of another, of which Kotlin makes one list. */
private fun KotlinJ2KEmitter.renderChain(expr: Expr.MethodCall, next: Expr, indent: String, selfTypeName: String?): String? {
    if (isCrateChainCall(expr, selfTypeName)) return null
    if (expressionTypes?.itemOfIterator(expr) == null) return null
    val first = receiverText(expr, indent, selfTypeName)
    if (first.startsWith("ArrayDeque(") || first.endsWith(".iterator()")) return null
    return "($first + ${atomicRecvExpr(next, renderUnexpected(next, indent, selfTypeName))})"
}

/** The type of `array.map(f)` where it is an array of integers in Kotlin too. */
private fun KotlinJ2KEmitter.mappedArrayType(expr: Expr.MethodCall): String? {
    if (expr.method.cleanIdent() != "map") return null
    val mapped = expressionTypes?.typeOf(expr) as? SynType.Array ?: return null
    return renderType(mapped, null).takeIf { it in PRIMITIVE_ARRAY_TYPES }
}

/** [function], which gives arrays of integers, for a parameter whose function gives lists, or null where it is not one. */
internal fun KotlinJ2KEmitter.renderFunctionGivingLists(function: Expr, indent: String, selfTypeName: String?): String? {
    if (!headerContext.rawAbiMode) return null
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
    mappedArrayType(expr)?.let { return it }
    val isRepeated = expr.method.cleanIdent() == "chain" && expr.args.first()?.let(::unwrapRepeatSourceArg) != null
    if (expr.method.cleanIdent() == "chain" && !isRepeated) {
        if (isCrateChainCall(expr, selfTypeName)) return null
        return expressionTypes?.itemOfIterator(expr)?.let { "List<${renderType(it, selfTypeName)}>" }
    }
    if ((!isRepeated && expr.method.cleanIdent() != "rchunks") || hasCrateDeclaredTrait("Iterator")) return null
    val receiver = inferExprRenderedType(expr.receiver, selfTypeName)?.takeIf { isRepeated || isArrayOrListType(it) }
    val element = receiver?.let { extractIndexedElementRenderedType(it, selfTypeName) }
    return element?.let { if (isRepeated) "Sequence<$it>" else "List<List<$it>>" }
}

/**
 * What makes an item of the range [source] the [element] it is in Rust: Kotlin's ranges of bytes and shorts give `Int` or
 * `UInt`, and a range of one of C's numbers is written as one of the numbers it is in Rust.
 */
internal fun narrowedRangeItem(emitter: KotlinJ2KEmitter, source: Expr, element: String?): String? {
    if (element == null || emitter.unwrapParenOrGroupExpr(source) !is Expr.Range) return null
    val isNarrow = element in setOf("UByte", "UShort", "Byte", "Short") || cNumberNamed(element)?.let(emitter::crateHasItsOwn) == false
    return if (isNarrow) "it.to$element()" else null
}

/** The range [source] as the list of the items it has in Rust, for an iterator's [method], where Kotlin's range has others. */
internal fun KotlinJ2KEmitter.renderNarrowedRange(source: Expr, method: String, indent: String, selfTypeName: String?): String? {
    if (method in RANGE_METHODS || unwrapParenOrGroupExpr(source) !is Expr.Range) return null
    val item = narrowedRangeItem(this, source, inferForLoopElementRenderedType(source, selfTypeName)) ?: return null
    return "(${renderExpr(unwrapParenOrGroupExpr(source), indent, selfTypeName)}).map { $item }"
}

/** Whether [receiverExpr] resolves to an iterator type/bound whose `Iterator` trait already supplies member methods like `flatMap` / `peekable`. */
private fun KotlinJ2KEmitter.hasRustIteratorMemberMethod(receiverExpr: Expr, selfTypeName: String?): Boolean {
    if ("Iterator" in inspector.declaredTypeNames) return false
    val recvType = inferExprRenderedType(receiverExpr, selfTypeName)?.removeSuffix("?")?.trim()
    val recvSimple = recvType?.simpleKotlinTypeName()
    val resolvedRecv = recvSimple?.let(::resolveTypeAliasOwnerName) ?: recvSimple
    return resolvedRecv in KNOWN_RUST_ITERATOR_TYPES_WITH_FLAT_MAP ||
        (
            resolvedRecv != null &&
                resolvedRecv in activeTypeParamNames &&
                currentTypeParamBoundTraitPaths[resolvedRecv].orEmpty().any {
                    it.lastKotlinTypeName() in KNOWN_RUST_ITERATOR_TRAITS
                }
        ) ||
        resolvedRecv?.let { owner ->
            val traits = headerContext.crateOwnerImplementedTraits[owner].orEmpty() + getMethodLookupIndex().implTraitsByOwner[owner].orEmpty()
            traits.any { it in KNOWN_RUST_ITERATOR_TRAITS }
        } == true
}

/** The methods that are written as those of Kotlin's range itself. */
private val RANGE_METHODS = setOf("contains", "is_empty", "len", "rev", "step_by", "collect")
private val KNOWN_RUST_ITERATOR_TRAITS = setOf("Iterator", "ExactSizeIterator", "DoubleEndedIterator")
private val KNOWN_RUST_ITERATOR_TYPES_WITH_FLAT_MAP =
    setOf(
        "Iterator",
        "ExactSizeIterator",
        "DoubleEndedIterator",
        "Iter",
        "IterMut",
        "IntoIter",
        "Map",
        "Filter",
        "FilterMap",
        "FlatMap",
        "Flatten",
        "Enumerate",
        "Zip",
        "Chain",
        "Take",
        "Skip",
        "Peekable",
        "Rev",
        "Copied",
        "Cloned",
        "Chunks",
        "ChunksExact",
        "ChunksMut",
        "ChunksExactMut",
        "Windows",
    )
