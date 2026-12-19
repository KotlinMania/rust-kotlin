package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.rustkotlin.reused.starlark.AssignCount
import io.github.kotlinmania.rustkotlin.reused.starlark.FormatParser
import io.github.kotlinmania.rustkotlin.reused.starlark.FormatToken
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.ExprParse
import io.github.kotlinmania.syn.FieldValue
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.RangeLimits
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.parse2
import io.github.kotlinmania.syn.span

/** How arithmetic on bytes and shorts ends, which Kotlin computes as `Int` or `UInt`. */
private val NARROWED_SUFFIXES = listOf(").toUByte()", ").toUShort()", ").toByte()", ").toShort()")

internal fun KotlinJ2KEmitter.atomicRecvExpr(
    expr: Expr,
    rendered: String,
): String = if (isAtomicPostfixReceiver(expr, rendered)) rendered else "($rendered)"

internal fun KotlinJ2KEmitter.registerCoreMemberImport(
    subpackage: String,
    symbol: String,
    skipIfSamePackage: Boolean = false,
) {
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val pkg = if (subpackage.isEmpty()) coreNs else "$coreNs.$subpackage"
    if (!skipIfSamePackage || headerContext.packageName != pkg) {
        CoreIntrinsicLowering.registerCoreImport(this, "$pkg.$symbol")
    }
}

internal fun KotlinJ2KEmitter.extractSingleSegmentLocalKotlinName(expr: Expr): String? =
    (unwrapParenOrGroupExpr(expr) as? Expr.Path)
        ?.takeIf { it.qself == null && it.path.segments.size == 1 }
        ?.path
        ?.segments
        ?.first()
        ?.ident
        ?.toString()
        ?.let { raw -> scopeBuilder.resolveLocalKotlinName(raw.removePrefix("r#")) ?: rustValueIdentToKotlin(raw) }

internal fun KotlinJ2KEmitter.markNonNullChecked(
    sourceExpr: Expr,
    rendered: String,
    wrapNonAtomic: Boolean = true,
): String {
    val isSimpleLocal = rendered.isNotEmpty() && rendered.all { it.isLetterOrDigit() || it == '_' }
    if (isSimpleLocal && rendered in currentSmartCastNonNullLocals) {
        return rendered
    }
    if (isSimpleLocal) {
        currentSmartCastNonNullLocals = currentSmartCastNonNullLocals + rendered
    }
    val recv = if (wrapNonAtomic) atomicRecvExpr(sourceExpr, rendered) else rendered
    return "$recv!!"
}

private val NARROW_INTEGER_KINDS: Set<NumericKind> =
    setOf(NumericKind.U8, NumericKind.U16, NumericKind.I8, NumericKind.I16)

private fun KotlinJ2KEmitter.renderNarrowCoercedNumericExpr(
    operand: Expr,
    elemKind: NumericKind?,
    indent: String,
    selfTypeName: String?,
): String {
    if (elemKind == null) return renderExpr(operand, indent, selfTypeName)
    val rendered = renderTypedNumericInitializer(operand, elemKind, indent, selfTypeName)
    val expectedSuffix = NUMERIC_COERCE_SUFFIX_BY_KIND[elemKind]
    val alreadyConverted =
        expectedSuffix == null ||
            elemKind !in NARROW_INTEGER_KINDS ||
            rendered.endsWith(".$expectedSuffix")
    return if (!alreadyConverted && inferExprNumericKind(operand, selfTypeName) != elemKind) {
        coerceRenderedNumericExpr(operand, rendered, elemKind)
    } else {
        rendered
    }
}

private fun KotlinJ2KEmitter.isSafeInlineRepeatOperand(expr: Expr): Boolean =
    when (val core = unwrapParenOrGroupExpr(expr)) {
        is Expr.Lit, is Expr.Path, is Expr.Const -> true
        is Expr.Unary ->
            (core.op is UnOp.Neg || core.op is UnOp.NotOp) &&
                unwrapParenOrGroupExpr(core.expr) is Expr.Lit
        else -> false
    }

internal fun KotlinJ2KEmitter.isDirectDivergingRenderedExpr(
    expr: Expr,
    rendered: String,
): Boolean {
    val core = unwrapParenOrGroupExpr(expr)
    if (core is Expr.Return || core is Expr.Break || core is Expr.Continue) return true
    val trimmed = rendered.trim()
    return trimmed.startsWith("error(") || trimmed.startsWith("TODO(")
}

private fun KotlinJ2KEmitter.renderRepeatCollectionExpr(
    repExpr: Expr,
    elemText: String,
    lenText: String,
    ctorName: String,
): String {
    if (isSafeInlineRepeatOperand(repExpr)) {
        return "$ctorName($lenText) { $elemText }"
    }
    if (isDirectDivergingRenderedExpr(repExpr, elemText)) {
        return elemText
    }
    val tmp = "repeatElem${closureLabelCounter++}"
    return "run { val $tmp = $elemText; $ctorName($lenText) { ${copyRepeatedValue(repExpr, tmp)} } }"
}

internal fun KotlinJ2KEmitter.isZeroLiteralExpr(expr: Expr): Boolean =
    when (val u = unwrapParenOrGroupExpr(expr)) {
        is Expr.Lit ->
            when (val lit = u.lit) {
                is Lit.Int -> lit.value.base10Digits().let { it.isNotEmpty() && it.all { ch -> ch == '0' || ch == '_' } }
                is Lit.Float -> lit.value.base10Digits().let { it.isNotEmpty() && it.all { ch -> ch == '0' || ch == '.' || ch == '_' } }
                is Lit.Bool -> !lit.value.value()
                else -> false
            }
        else -> false
    }

private fun KotlinJ2KEmitter.unwrapNativeArrayOrSliceElem(renderedType: String?): String? {
    val expanded = expandValueAlias(renderedType?.removeSuffix("?")?.trim()) ?: return null
    val parsed = expanded.asKotlinRenderedType() ?: return null
    if (parsed.simpleName in setOf("RustArray", "SliceRef", "SliceMut")) {
        return parsed.typeArgs
            .singleOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "*" }
    }
    return null
}

private fun KotlinJ2KEmitter.renderNativeRustArrayOrRepeatExpr(
    containerExpr: Expr,
    elems: List<Expr>?,
    repeatSpec: Pair<Expr, Expr>?,
    indent: String,
    selfTypeName: String?,
): String {
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val rawTarget = currentExpectedParseTargetType?.removeSuffix("?")?.trim()
    val targetTy = expandValueAlias(rawTarget)
    val effectiveContainerTy =
        targetTy ?: currentEnclosingReturnRenderedType
            ?.takeIf { callArgumentNestingDepth == 0 && !inLocalInitializerPosition }
            ?.removeSuffix("?")
            ?.trim()
    val targetHead = effectiveContainerTy?.asKotlinRenderedType()?.simpleName
    val synContainer = expressionTypes?.typeOf(containerExpr)?.let(::unwrapSynType)
    val synElem =
        when (synContainer) {
            is SynType.Array -> synContainer.elem
            is SynType.Slice -> synContainer.elem
            is SynType.Reference -> {
                when (val inner = unwrapSynType(synContainer.elem)) {
                    is SynType.Array -> inner.elem
                    is SynType.Slice -> inner.elem
                    else -> null
                }
            }
            else -> null
        }
    val repeatOrFirstVariantOwner =
        (repeatSpec?.first ?: elems?.firstOrNull())?.let { sample ->
            val rendered = withExpectedTargetAndKind(null, null) { renderExpr(sample, indent, selfTypeName) }
            val prefix = rendered.substringBefore('(').trim()
            if ('.' in prefix && '<' !in prefix) {
                val ownerPart = prefix.substringBeforeLast('.').trim()
                val variantPart = prefix.substringAfterLast('.').trim()
                val ownerSimple = ownerPart.substringAfterLast('.')
                val isEnumOrSealedVariant =
                    ownerPart.isNotEmpty() &&
                        variantPart.isNotEmpty() &&
                        variantPart.first().isUpperCase() &&
                        !isScreamingSnakeIdent(variantPart) &&
                        ownerSimple.isNotEmpty() &&
                        ownerSimple.first().isUpperCase() &&
                        resolveNumericKind(ownerSimple) == null &&
                        ownerSimple !in NON_SEALED_VARIANT_OWNER_BUILTINS &&
                        (
                            ownerSimple in inspector.enumTypeNames ||
                                ownerSimple in headerContext.crateSymbolSubpackages ||
                                inferExprRenderedType(sample, selfTypeName)?.removeSuffix("?")?.trim()?.substringAfterLast('.') == ownerSimple
                        )
                if (isEnumOrSealedVariant) ownerPart else null
            } else {
                null
            }
        }
    val elemLitFallback =
        (repeatSpec?.first ?: elems?.firstOrNull())?.let { sample ->
            when (val lit = (unwrapParenOrGroupExpr(sample) as? Expr.Lit)?.lit) {
                is Lit.Char -> if (lit.value.value() > 0xFFFF) "Int" else "Char"
                is Lit.Float -> if (lit.value.suffix().isEmpty()) "Double" else null
                is Lit.Bool -> "Boolean"
                is Lit.Str -> "String"
                else -> null
            }
        }
    val baseElemRendered =
        unwrapNativeArrayOrSliceElem(effectiveContainerTy)
            ?: synElem?.let { renderType(it, selfTypeName).trim() }
            ?: elems?.let { inferUnifiedResultSiblingElementType(it, selfTypeName) }
            ?: elems?.let { inferTaggedOptionSiblingElementType(it, selfTypeName) }
            ?: elems?.firstNotNullOfOrNull { inferExplicitArrayElementRenderedType(it, selfTypeName) }
            ?: repeatSpec?.let { inferExplicitArrayElementRenderedType(it.first, selfTypeName) }
            ?: inferredRenderedType(containerExpr, selfTypeName)?.let(::unwrapNativeArrayOrSliceElem)
            ?: (elems?.firstOrNull()?.let { inferExprRenderedType(it, selfTypeName)?.removeSuffix("?")?.trim() })
            ?: (repeatSpec?.first?.let { inferExprRenderedType(it, selfTypeName)?.removeSuffix("?")?.trim() })
            ?: repeatOrFirstVariantOwner
            ?: elemLitFallback
            ?: "UByte"
    val widenedToSliceRef =
        elems != null &&
            elems.size > 1 &&
            baseElemRendered.startsWith("RustArray<") &&
            baseElemRendered.endsWith(">") &&
            elems.any { inferExprRenderedType(it, selfTypeName)?.removeSuffix("?")?.trim()?.startsWith("SliceRef<") == true }
    val elemRendered =
        if (widenedToSliceRef) {
            "SliceRef<${baseElemRendered.removePrefix("RustArray<").removeSuffix(">").trim()}>"
        } else {
            baseElemRendered
        }
    val elemKind = resolveNumericKind(elemRendered)
    val layoutExpr = resolveRustArrayElementLayoutExpr(if (widenedToSliceRef) null else synElem, elemRendered, selfTypeName)
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
    val prevParseTarget = currentExpectedParseTargetType
    currentExpectedParseTargetType = elemRendered
    try {
        if (elems != null) {
            if (elems.isEmpty()) {
                return when (targetHead) {
                    "SliceRef" -> {
                        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.SliceRef")
                        "SliceRef.empty($layoutExpr)"
                    }
                    "SliceMut" -> {
                        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.SliceMut")
                        "SliceMut.emptyMut($layoutExpr)"
                    }
                    else -> "RustArray.zeroed(0, $layoutExpr)"
                }
            }
            if (elems.size >= 128 && (elemKind == NumericKind.U8 || elemKind == NumericKind.I8)) {
                val isSigned = elemKind == NumericKind.I8
                val hexAll = extractCompactByteHex(elems, isSigned = isSigned, isUnsigned = !isSigned)
                if (hexAll != null) {
                    val chunks = hexAll.chunked(128)
                    val hexVar = "hex${closureLabelCounter++}"
                    val innerIndent = "$indent    "
                    val chunkIndent = "$indent        "
                    val conv = if (isSigned) "toByte" else "toUByte"
                    return buildString {
                        appendLine("run {")
                        appendLine("${innerIndent}val $hexVar =")
                        appendLine("${chunkIndent}arrayOf(")
                        for (chunk in chunks) {
                            appendLine("$chunkIndent    \"$chunk\",")
                        }
                        appendLine("$chunkIndent).joinToString(\"\")")
                        appendLine(
                            "${innerIndent}RustArray.allocate($hexVar.length / 2, $layoutExpr) { i -> (($hexVar[i * 2].digitToInt(16) shl 4) or $hexVar[i * 2 + 1].digitToInt(16)).$conv() }",
                        )
                        append("$indent}")
                    }
                }
            }
            val elemItems = elems.map { elem -> renderNarrowCoercedNumericExpr(elem, elemKind, indent, selfTypeName) }
            val renderedElems = elemItems.joinToString(", ")
            return if (elemItems.size >= 4 && renderedElems.length >= 160 && '\n' !in renderedElems) {
                val itemIndent = "$indent    "
                "RustArray.of(\n$itemIndent$layoutExpr,\n$itemIndent${elemItems.joinToString(",\n$itemIndent")},\n$indent)"
            } else {
                "RustArray.of($layoutExpr, $renderedElems)"
            }
        }
        val (repExpr, lenExpr) = repeatSpec!!
        val renderedElem = renderNarrowCoercedNumericExpr(repExpr, elemKind, indent, selfTypeName)
        val len = normalizeArrayLengthToIntExpr(renderTypedNumericInitializer(lenExpr, NumericKind.I32, indent, selfTypeName), lenExpr, selfTypeName)
        if (isZeroLiteralExpr(repExpr) && (elemKind != null || elemRendered == "Boolean")) {
            return "RustArray.zeroed($len, $layoutExpr)"
        }
        if (isSafeInlineRepeatOperand(repExpr)) {
            return if (elemKind != null || elemRendered == "Boolean" || elemRendered == "Char") {
                "RustArray.filled($len, $renderedElem, $layoutExpr)"
            } else {
                "RustArray.allocate($len, $layoutExpr) { $renderedElem }"
            }
        }
        if (isDirectDivergingRenderedExpr(repExpr, renderedElem)) {
            return renderedElem
        }
        val tmp = "repeatElem${closureLabelCounter++}"
        return "run { val $tmp = $renderedElem; RustArray.allocate($len, $layoutExpr) { ${copyRepeatedValue(repExpr, tmp)} } }"
    } finally {
        currentExpectedParseTargetType = prevParseTarget
    }
}

internal fun KotlinJ2KEmitter.renderUsizeRangeObject(
    rangeExpr: Expr.Range,
    indent: String,
    selfTypeName: String?,
): String {
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val startUsize = rangeExpr.start?.let { renderTypedNumericInitializer(it, NumericKind.USIZE, indent, selfTypeName) }
    val endUsize = rangeExpr.end?.let { renderTypedNumericInitializer(it, NumericKind.USIZE, indent, selfTypeName) }
    return when {
        startUsize == null && endUsize == null -> {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.range.RangeFull")
            "RangeFull()"
        }
        startUsize != null && endUsize == null -> {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.range.RangeFrom")
            "RangeFrom(start = $startUsize)"
        }
        startUsize == null && endUsize != null && rangeExpr.limits is RangeLimits.HalfOpen -> {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.range.RangeTo")
            "RangeTo(end = $endUsize)"
        }
        startUsize == null && endUsize != null && rangeExpr.limits is RangeLimits.Closed -> {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.range.RangeToInclusive")
            "RangeToInclusive(end = $endUsize)"
        }
        startUsize != null && endUsize != null && rangeExpr.limits is RangeLimits.HalfOpen -> {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.range.Range")
            "Range(start = $startUsize, end = $endUsize)"
        }
        else -> {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.range.RangeInclusive")
            "RangeInclusive.new($startUsize, $endUsize)"
        }
    }
}

private fun KotlinJ2KEmitter.renderArrayOrRepeatExpr(
    containerExpr: Expr,
    elems: List<Expr>?,
    repeatSpec: Pair<Expr, Expr>?,
    indent: String,
    selfTypeName: String?,
): String {
    if (!headerContext.rawAbiMode) {
        return renderNativeRustArrayOrRepeatExpr(containerExpr, elems, repeatSpec, indent, selfTypeName)
    }
    val targetTy = expandValueAlias(currentExpectedParseTargetType?.removeSuffix("?")?.trim())
    val effectiveContainerTy =
        targetTy ?: currentEnclosingReturnRenderedType
            ?.takeIf { callArgumentNestingDepth == 0 && !inLocalInitializerPosition }
            ?.removeSuffix("?")
            ?.trim()
    val resolvedArrayTy =
        effectiveContainerTy?.takeIf { it in PRIMITIVE_ARRAY_TYPES }
            ?: effectiveContainerTy
                ?.let { inspector.typeAliasTargets[it.simpleKotlinTypeName()] }
                ?.let { renderType(it, selfTypeName).removeSuffix("?").trim() }
                ?.takeIf { it in PRIMITIVE_ARRAY_TYPES }
            ?: if (effectiveContainerTy == null ||
                (!effectiveContainerTy.startsWith("List<") && !effectiveContainerTy.startsWith("MutableList<") && !effectiveContainerTy.startsWith("Slice<"))
            ) {
                inferPrimitiveArrayTypeForArrayLiteral(containerExpr, selfTypeName)
            } else {
                null
            }
    if (resolvedArrayTy != null) {
        return renderStructPrimitiveArrayFieldInit(containerExpr, resolvedArrayTy, indent, selfTypeName)
    }
    val elemParseTarget =
        (targetTy ?: effectiveContainerTy)?.let { extractIndexedElementRenderedType(it, selfTypeName) }
            ?: elems?.let { inferTaggedOptionSiblingElementType(it, selfTypeName) }
            ?: elems?.let { inferUnifiedResultSiblingElementType(it, selfTypeName) }
            ?: (expectedRenderedType(containerExpr) ?: inferredRenderedType(containerExpr, selfTypeName))
                ?.let { extractIndexedElementRenderedType(it, selfTypeName) }
                ?.takeIf { it.startsWith("List<") && it != "List<*>" }
    val elemKind = targetTy?.let(::primitiveArrayElementNumericKind) ?: elemParseTarget?.let(this::resolveNumericKind)
    val prevParseTarget = currentExpectedParseTargetType
    currentExpectedParseTargetType = elemParseTarget
    val isMutableList =
        (targetTy ?: currentEnclosingReturnRenderedType.takeIf { callArgumentNestingDepth == 0 }?.removeSuffix("?")?.trim())
            ?.startsWith("MutableList<") == true
    return if (elems != null) {
        val listTarget =
            when {
                isMutableList && elemKind == NumericKind.U8 -> "MutableList<UByte>"
                !isMutableList && elemKind == NumericKind.U8 -> "List<UByte>"
                isMutableList && elemKind == NumericKind.I8 -> "MutableList<Byte>"
                !isMutableList && elemKind == NumericKind.I8 -> "List<Byte>"
                else -> null
            }
        if (listTarget != null) {
            tryRenderCompactByteTableInit(elems, listTarget, indent)?.let {
                currentExpectedParseTargetType = prevParseTarget
                return it
            }
        }
        if (elemParseTarget != null) {
            tryRenderCompact2DByteTableInit(elems, isMutableList, elemParseTarget, indent)?.let {
                currentExpectedParseTargetType = prevParseTarget
                return it
            }
        }
        val elemWantsMutableList = elemParseTarget?.startsWith("MutableList<") == true
        val elemItems =
            try {
                elems.map { elem ->
                    val rendered = renderNarrowCoercedNumericExpr(elem, elemKind, indent, selfTypeName)
                    if (elemWantsMutableList &&
                        !rendered.startsWith("MutableList(") &&
                        !rendered.startsWith("mutableListOf(") &&
                        !rendered.endsWith(".toMutableList()") &&
                        !rendered.startsWith("ArrayList(") &&
                        (rendered.endsWith(".transpose()") || inferExprRenderedType(elem, selfTypeName)?.trim()?.startsWith("MutableList<") != true)
                    ) {
                        val atom = if (isAtomicPostfixReceiver(elem, rendered)) rendered else "($rendered)"
                        "$atom.toMutableList()"
                    } else if (elemParseTarget?.startsWith("List<") == true) {
                        coerceExprViaDerefIfNeeded(elem, rendered, elemParseTarget, selfTypeName)
                    } else {
                        rendered
                    }
                }
            } finally {
                currentExpectedParseTargetType = prevParseTarget
            }
        val renderedElems = elemItems.joinToString(", ")
        val fnName = if (isMutableList) "mutableListOf" else "listOf"
        if (elemItems.size >= 4 && renderedElems.length >= 160 && '\n' !in renderedElems) {
            val itemIndent = "$indent    "
            "$fnName(\n$itemIndent${elemItems.joinToString(",\n$itemIndent")},\n$indent)"
        } else {
            "$fnName($renderedElems)"
        }
    } else {
        val (repExpr, lenExpr) = repeatSpec!!
        val renderedElem =
            try {
                renderNarrowCoercedNumericExpr(repExpr, elemKind, indent, selfTypeName)
            } finally {
                currentExpectedParseTargetType = prevParseTarget
            }
        val len = normalizeArrayLengthToIntExpr(renderTypedNumericInitializer(lenExpr, NumericKind.I32, indent, selfTypeName), lenExpr, selfTypeName)
        val baseCtorName = if (isMutableList) "MutableList" else "List"
        val repeatElemPrefix = renderedElem.substringBefore('(').trim()
        val repeatVariantOwnerType =
            if ('.' in repeatElemPrefix && '<' !in repeatElemPrefix) {
                val ownerPart = repeatElemPrefix.substringBeforeLast('.').trim()
                val variantPart = repeatElemPrefix.substringAfterLast('.').trim()
                val ownerSimple = ownerPart.substringAfterLast('.')
                val isEnumOrSealedVariant =
                    ownerPart.isNotEmpty() &&
                        variantPart.isNotEmpty() &&
                        variantPart.first().isUpperCase() &&
                        !isScreamingSnakeIdent(variantPart) &&
                        ownerSimple.isNotEmpty() &&
                        ownerSimple.first().isUpperCase() &&
                        resolveNumericKind(ownerSimple) == null &&
                        ownerSimple !in NON_SEALED_VARIANT_OWNER_BUILTINS &&
                        (
                            ownerSimple in inspector.enumTypeNames ||
                                ownerSimple in headerContext.crateSymbolSubpackages ||
                                inferExprRenderedType(repExpr, selfTypeName)?.removeSuffix("?")?.trim()?.substringAfterLast('.') == ownerSimple
                        )
                if (isEnumOrSealedVariant) ownerPart else null
            } else {
                null
            }
        renderRepeatCollectionExpr(
            repExpr = repExpr,
            elemText = renderedElem,
            lenText = len,
            ctorName = if (repeatVariantOwnerType != null) "$baseCtorName<$repeatVariantOwnerType>" else baseCtorName,
        )
    }
}

/** [base], of which a part is taken: where that is an array literal, what is expected of the part tells nothing of its form. */
private fun KotlinJ2KEmitter.renderIndexedBase(base: Expr, indent: String, selfTypeName: String?): String {
    val literal = unwrapParenOrGroupExpr(base)
    if (literal !is Expr.Array && literal !is Expr.Repeat) return renderExpr(base, indent, selfTypeName)
    val target = currentExpectedParseTargetType
    currentExpectedParseTargetType = null
    return try {
        renderExpr(base, indent, selfTypeName)
    } finally {
        currentExpectedParseTargetType = target
    }
}

/** `UnsafeCell::new(value)` for a field whose cell gives its address away, or null where [expr] is something else. */
private fun KotlinJ2KEmitter.renderAddressableCell(expr: Expr, cell: EscapingUnsafeCellSpec, indent: String, selfTypeName: String?): String? {
    val (value, _) = unwrapUnsafeCellNewCallExpr(expr, this) ?: return null
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.AddressableLocal")
    if ("PrimitiveLayouts." in cell.layoutExpr) CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.PrimitiveLayouts")
    val target = currentExpectedParseTargetType
    currentExpectedParseTargetType = cell.innerRenderedType
    val held =
        try {
            renderTypedNumericInitializer(value, resolveNumericKind(cell.innerRenderedType), indent, selfTypeName)
        } finally {
            currentExpectedParseTargetType = target
        }
    return "AddressableLocal<${cell.innerRenderedType}>($held, ${cell.layoutExpr})"
}

/**
 * A `Vec` that is lent as a `T: AsMut<[u8]> + Extend<&u8>`: the two interfaces over it, since the library's `Vec` gives itself
 * and no list to write to. Null for anything else, which has the interfaces if it is taken at all.
 */
private fun KotlinJ2KEmitter.renderGrowingVec(expr: Expr, indent: String, selfTypeName: String?): String? {
    val lent = (unwrapParenOrGroupExpr(expr) as? Expr.Reference)?.expr ?: expr
    val elem = inferredVecElement(lent, selfTypeName) ?: return null
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.convert.AsMut")
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.iter.traits.collect.Extend")
    val iterators = "$coreNs.iter.traits"
    val asMutTarget = if (headerContext.rawAbiMode) "MutableList<$elem>" else "SliceMut<$elem>"
    val asMutBody =
        if (headerContext.rawAbiMode) {
            renderVecView("grownVec", elem)
        } else {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.SliceMut")
            "grownVec.asSliceMut()"
        }
    val members =
        listOf(
            "override fun asMut(): $asMutTarget = $asMutBody",
            "override fun <IntoIter, I : $iterators.collect.IntoIterator<$elem, IntoIter>> extend(iter: I) where IntoIter : $iterators.iterator.Iterator<IntoIter, $elem> " +
                "{ val items = iter.intoIter(); while (true) grownVec.push(items.next() ?: break) }",
        )
    return "run { val grownVec = ${renderExprForm(lent, indent, selfTypeName)}; object : AsMut<$asMutTarget>, Extend<$elem> { ${members.joinToString("; ")} } }"
}

private val NON_SEALED_VARIANT_OWNER_BUILTINS: Set<String> =
    setOf("UByte", "UShort", "UInt", "ULong", "Byte", "Short", "Int", "Long", "Float", "Double", "Char", "Boolean", "String", "Unit")

internal fun KotlinJ2KEmitter.renderExpr(expr: Expr, indent: String, selfTypeName: String?): String {
    if (expressionTypes?.isLentToGrow(expr) == true) renderGrowingVec(expr, indent, selfTypeName)?.let { return it }
    val copied = currentCopiedRead?.takeIf { it.source === expr }
    if (copied != null) currentCopiedRead = null
    val rendered = renderExprForm(expr, indent, selfTypeName)
    return if (copied == null) rendered else copyReadValue(expr, rendered, copied.isWritten, selfTypeName)
}

/** [expr], of the type that rustc infers for it where neither the literal nor its place in the text says one. */
private fun KotlinJ2KEmitter.renderInferredLit(expr: Expr.Lit): String {
    val isBare = (expr.lit as? Lit.Int)?.value?.suffix() == ""
    if (!isBare || currentExpectedNumericKind != null) return renderLit(expr.lit)
    val kind = expressionTypes?.typeOf(expr)?.let { resolveNumericKind(renderType(it, null)) } ?: return renderLit(expr.lit)
    return withExpectedNumericKind(kind) { renderLit(expr.lit) }
}

private fun KotlinJ2KEmitter.renderExprForm(expr: Expr, indent: String, selfTypeName: String?): String =
    when (expr) {
        is Expr.Lit -> renderInferredLit(expr)
        is Expr.Path -> renderExprPath(expr, selfTypeName)
        is Expr.Binary -> renderExprBinary(expr, indent, selfTypeName)
        is Expr.Unary -> renderExprUnary(expr, indent, selfTypeName)
        is Expr.Reference -> renderExprReference(expr, indent, selfTypeName)
        is Expr.RawAddr -> renderExprRawAddr(expr, indent, selfTypeName)
        is Expr.Paren -> {
            val innerExpr = expr.expr
            val rendered = renderExpr(innerExpr, indent, selfTypeName)
            val isNarrowed = innerExpr is Expr.Binary && NARROWED_SUFFIXES.any(rendered::endsWith) && hasNoTopLevelSpacesOrColons(rendered)
            if (isNarrowed || (innerExpr is Expr.Unary && innerExpr.op is UnOp.Deref)) {
                rendered
            } else {
                "($rendered)"
            }
        }
        is Expr.Group -> renderExpr(expr.expr, indent, selfTypeName)
        is Expr.Try -> {
            val prevParseTarget = currentExpectedParseTargetType
            val inner =
                try {
                    if (prevParseTarget != null &&
                        !prevParseTarget.endsWith("?") &&
                        currentEnclosingReturnRenderedType?.endsWith("?") == true
                    ) {
                        currentExpectedParseTargetType = "$prevParseTarget?"
                    }
                    renderExpr(expr.expr, indent, selfTypeName)
                } finally {
                    currentExpectedParseTargetType = prevParseTarget
                }
            val retKw = currentClosureLabel?.let { "return@$it" } ?: "return"
            val enclosingRet = currentEnclosingReturnRenderedType
            val exprInferredTy = inferExprRenderedType(expr.expr, selfTypeName)
            val exprParsed = exprInferredTy.asKotlinRenderedType()
            val exprBase = exprParsed?.simpleName
            val enclosingParsed = enclosingRet.asKotlinRenderedType()
            val enclosingBase = enclosingParsed?.simpleName
            val nullableClosureOperand =
                currentClosureLabel != null && enclosingParsed == null &&
                    (exprParsed?.isNullable ?: isKnownNullableOptionExpr(expr.expr, inner, selfTypeName))
            val tryFromResidualWitness =
                enclosingRet?.removeSuffix("?")?.trim()?.let { currentTypeParamWitnessCalls[it to "from_residual"] }
            if (enclosingRet == "Unit" || isFmtWriteOrUnitExpr(expr.expr, selfTypeName)) {
                inner
            } else if (tryFromResidualWitness != null) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.controlflow.ControlFlow")
                val innerAtom = if (isAtomicPostfixReceiver(expr.expr, inner)) inner else "($inner)"
                if (innerAtom.contains("var ")) {
                    "run { val tryBranch = $innerAtom.branch(); when (tryBranch) { " +
                        "is ControlFlow.Continue<*, *> -> tryBranch.value; " +
                        "is ControlFlow.Break<*, *> -> $retKw $tryFromResidualWitness(tryBranch.value) } }"
                } else {
                    "when (val tryBranch = $innerAtom.branch()) { " +
                        "is ControlFlow.Continue<*, *> -> tryBranch.value; " +
                        "is ControlFlow.Break<*, *> -> $retKw $tryFromResidualWitness(tryBranch.value) }"
                }
            } else if (exprBase == "ControlFlow" || (exprBase == null && enclosingBase == "ControlFlow")) {
                val cfPair = enclosingParsed?.takeIf { !it.isNullable }?.pairArgsOf("ControlFlow")
                val cfFirstArg = cfPair?.first
                val cfSecondArg = cfPair?.second
                renderTaggedTwoArmTry(
                    scrutineeExpr = inner,
                    returnKeyword = retKw,
                    sumTypeName = "ControlFlow",
                    continueArmSimple = "Continue",
                    continueAccessor = "cfContinueValue()",
                    earlyReturnArmSimple = "Break",
                    earlyReturnAccessor = "cfBreakValue()",
                    earlyReturnTypeArgs = buildExplicitResultTypeArgsSuffix(cfFirstArg, cfSecondArg),
                    castEarlyPayloadTo = cfFirstArg?.takeIf(::isUsableExplicitResultTypeArg),
                    isUntypedScrutinee = exprInferredTy != null && exprBase != "ControlFlow",
                    multilineIndent = if (headerContext.isBatchCrateOutput && currentDirectStmtExpr === expr) indent else null,
                )
            } else if (!hasDeclaredOptionEnum() &&
                (
                    isTaggedCoreOptionRenderedType(exprInferredTy) ||
                        (
                            isTaggedCoreOptionRenderedType(enclosingRet) &&
                                !enclosingParsed!!.matchesSimple("Result", "RustResult") &&
                                rustResultTypeArguments(exprInferredTy) == null
                        )
                )
            ) {
                renderTaggedOptionTry(inner, retKw, exprInferredTy, enclosingRet)
            } else if (nullableClosureOperand ||
                (enclosingParsed?.isNullable == true && !enclosingParsed.matchesSimple("Result", "RustResult"))
            ) {
                "($inner ?: $retKw null)"
            } else {
                renderSourceResultTry(
                    expression = inner,
                    returnKeyword = retKw,
                    sourceType = exprInferredTy,
                    operand = expr.expr,
                    selfType = selfTypeName,
                    multilineIndent = if (headerContext.isBatchCrateOutput && currentDirectStmtExpr === expr) indent else null,
                )
            }
        }
        is Expr.Await -> renderExpr(expr.base, indent, selfTypeName)
        is Expr.Cast -> renderExprCast(expr, indent, selfTypeName)
        is Expr.Call -> renderExprCall(expr, indent, selfTypeName)
        is Expr.MethodCall -> renderExprMethodCall(expr, indent, selfTypeName)
        is Expr.Field -> {
            if (currentHeldArrays.isNotEmpty()) currentHeldArrays[keyOf(expr)]?.let { return it }
            val savedKind = currentExpectedNumericKind
            currentExpectedNumericKind = null
            val base =
                try {
                    renderExpr(expr.base, indent, selfTypeName)
                } finally {
                    currentExpectedNumericKind = savedKind
                }
            val baseRenderedTy = inferExprRenderedType(expr.base, selfTypeName)
            val manuallyDroppedPayload = rustManuallyDropPayload(baseRenderedTy)
            val safeBase =
                when {
                    mutableReferencePointeeType(baseRenderedTy) != null -> "($base).read()"
                    mutablePlaceValueType(baseRenderedTy) != null -> "($base).get()"
                    refCellGuardPointeeType(baseRenderedTy) != null && !isDeclaredGuardOwnField(baseRenderedTy, expr.member) -> "($base).value"
                    manuallyDroppedPayload != null -> {
                        val mdSimple =
                            manuallyDroppedPayload
                                .removeSuffix("?")
                                .trim()
                                .asKotlinRenderedType()
                                ?.simpleName
                        if (mdSimple == "Box" && "Box" !in inspector.declaredTypeNames) {
                            "($base).deref().deref()"
                        } else {
                            "($base).deref()"
                        }
                    }
                    baseRenderedTy
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.asKotlinRenderedType()
                        ?.simpleName == "Box" &&
                        "Box" !in inspector.declaredTypeNames -> "($base).derefMut()"
                    isStdlibDerefGuardRenderedType(baseRenderedTy) &&
                        !(baseRenderedTy?.removeSuffix("?")?.trim()?.headKotlinTypePath() == "AssertUnwindSafe" && expr.member is Member.Unnamed) ->
                        "($base).deref()"
                    baseRenderedTy?.endsWith("?") == true && !base.endsWith("!!") ->
                        markNonNullChecked(expr.base, base, wrapNonAtomic = true)
                    else -> base
                }
            when (val m = expr.member) {
                is Member.Named -> "$safeBase.${rustFieldIdentToKotlin(m.ident.toString())}"
                is Member.Unnamed -> {
                    val idx = m.index.index.toInt()
                    val effectiveBaseTy =
                        manuallyDroppedPayload ?: baseRenderedTy
                            ?: if ((expr.base as? Expr.Path)?.path?.isIdent("self") == true) selfTypeName else null
                    val cleanBaseTy = effectiveBaseTy?.removeSuffix("?")?.trim()
                    if (idx == 0 && cleanBaseTy != null && cleanBaseTy in activeTypeParamNames) {
                        safeBase
                    } else if (cleanBaseTy == "List<Any?>" ||
                        cleanBaseTy?.startsWith("List<") == true ||
                        (idx >= 3 && cleanBaseTy?.startsWith("List<") != false)
                    ) {
                        val recv = if (safeBase.any { it == ' ' }) "($safeBase)" else safeBase
                        val elemTy =
                            resolveUnnamedTupleFieldSynType(expr.base, idx)
                                ?.let { renderType(it, selfTypeName) }
                                ?.takeIf { it.isNotEmpty() && it != "Any?" && it != "Any" && '*' !in it }
                        if (elemTy != null) "($recv[$idx] as $elemTy)" else "$recv[$idx]"
                    } else {
                        val memberName = tupleAccessMemberName(expr.base, idx, selfTypeName)
                        if ('\n' in safeBase && safeBase.contains("\n$indent    .")) {
                            "$safeBase\n$indent    .$memberName"
                        } else {
                            "$safeBase.$memberName"
                        }
                    }
                }
            }
        }
        is Expr.Index -> {
            val savedKind = currentExpectedNumericKind
            currentExpectedNumericKind = null
            try {
                val rawBase = renderIndexedBase(expr.expr, indent, selfTypeName)
                val rawBaseTy = (currentTypedLocals[rawBase] ?: inferExprRenderedType(expr.expr, selfTypeName))?.removeSuffix("?")?.trim()
                val rawBaseParsed = rawBaseTy?.asKotlinRenderedType()
                val asRefInnerBaseTy =
                    if (rawBaseParsed != null && rawBaseParsed.simpleName == "AsRef" && rawBaseParsed.typeArgs.size == 1) {
                        rawBaseParsed.typeArgs[0].trim()
                    } else {
                        null
                    }
                val base =
                    if (asRefInnerBaseTy != null) {
                        recordMemberResolvedCoreExt("asRef")
                        "${atomicRecvExpr(expr.expr, rawBase)}.asRef()"
                    } else {
                        rawBase
                    }
                val indexExpr = expr.index
                val isVecBase = isMutableVecExpr(expr.expr, base, selfTypeName) || (asRefInnerBaseTy ?: rawBaseTy)?.asKotlinRenderedType()?.simpleName == "Vec"
                if (indexExpr is Expr.Range) {
                    val baseTy = asRefInnerBaseTy ?: rawBaseTy
                    val ownerBase = baseTy?.headKotlinTypePath()?.simpleKotlinTypeName()
                    val isCustomIndexImplType =
                        !isVecBase &&
                            ownerBase != null &&
                            ownerBase !in setOf("List", "MutableList", "Array", "ArrayDeque", "Map", "MutableMap", "String", "Vec") &&
                            baseTy !in PRIMITIVE_ARRAY_TYPES &&
                            (
                                "Index" in headerContext.crateOwnerImplementedTraits[ownerBase].orEmpty() ||
                                    file.items.filterIsInstance<Item.Impl>().any { impl ->
                                        !itemHasDocOnlyCfg(impl) &&
                                            impl.traitPath?.path?.lastIdentText() == "Index" &&
                                            extractDirectOwnerTypeName(impl.selfType, impl.generics) == ownerBase
                                    }
                            )
                    val isNativeSliceOrArrayBase =
                        !headerContext.rawAbiMode &&
                            ownerBase in setOf("SliceRef", "SliceMut", "RustArray")
                    if (isNativeSliceOrArrayBase) {
                        val rangeObj = renderUsizeRangeObject(indexExpr, indent, selfTypeName)
                        "$base[$rangeObj]"
                    } else if (!headerContext.rawAbiMode && isVecBase) {
                        val rangeObj = renderUsizeRangeObject(indexExpr, indent, selfTypeName)
                        val baseAtom = if (isAtomicPostfixReceiver(expr.expr, base)) base else "($base)"
                        "$baseAtom.asSliceRef()[$rangeObj]"
                    } else if (isCustomIndexImplType) {
                        "$base[${renderUsizeRangeObject(indexExpr, indent, selfTypeName)}]"
                    } else {
                        val start = indexExpr.start?.let { renderKotlinBound(it, indent, selfTypeName) }
                        val end = indexExpr.end?.let { renderKotlinBound(it, indent, selfTypeName) }
                        val op =
                            when (indexExpr.limits) {
                                is RangeLimits.HalfOpen -> " until "
                                is RangeLimits.Closed -> ".."
                            }
                        when {
                            isVecBase -> {
                                val startIdx = start ?: "0"
                                val endExcl =
                                    when {
                                        end == null -> {
                                            recordMemberResolvedCoreExt("len")
                                            if (headerContext.rawAbiMode) "($base).len()" else "($base).len().toIndex()"
                                        }
                                        indexExpr.limits is RangeLimits.Closed -> "(($end) + 1)"
                                        else -> end
                                    }
                                when {
                                    start == null && end == null -> "($base).asSlice()"
                                    else -> "(($base).asSlice().subList($startIdx, $endExcl))"
                                }
                            }
                            baseTy == "String" ->
                                when {
                                    start == null && end == null -> base
                                    start != null && end != null -> "$base.substring($start$op$end)"
                                    start != null -> "$base.substring($start)"
                                    else -> "$base.substring(0$op$end)"
                                }
                            baseTy != null && baseTy in PRIMITIVE_ARRAY_TYPES ->
                                when {
                                    start == null && end == null -> base
                                    start != null && end != null -> "(($base).sliceArray($start$op$end))"
                                    start != null -> "(($base).sliceArray($start until $base.size))"
                                    else -> "(($base).sliceArray(0$op$end))"
                                }
                            headerContext.rawAbiMode ||
                                headerContext.finalClasses ||
                                baseTy?.startsWith("List<") == true ||
                                baseTy?.startsWith("MutableList<") == true -> {
                                val startIdx = start ?: "0"
                                val endExcl =
                                    when {
                                        end == null -> "($base).size"
                                        indexExpr.limits is RangeLimits.Closed -> "(($end) + 1)"
                                        else -> end
                                    }
                                when {
                                    start == null && end == null -> base
                                    else -> "(($base).subList($startIdx, $endExcl))"
                                }
                            }
                            else -> {
                                if (start != null || end != null) {
                                    registerCoreMemberImport("mem", "get")
                                }
                                when {
                                    start == null && end == null -> base
                                    start != null && end != null -> "$base[$start$op$end]"
                                    start != null -> "$base[$start until $base.size]"
                                    else -> "$base[0$op$end]"
                                }
                            }
                        }
                    }
                } else {
                    val idxRenderedTy = inferExprRenderedType(indexExpr, selfTypeName)?.removeSuffix("?")?.trim()
                    val baseTyForIdx = asRefInnerBaseTy ?: rawBaseTy
                    val idxParsed = idxRenderedTy?.asKotlinRenderedType()
                    val idxSimple = idxParsed?.simpleName
                    val isUsizeRustRange =
                        idxSimple == "RangeFull" ||
                            (idxSimple in setOf("Range", "RangeInclusive", "RangeTo", "RangeToInclusive") && idxParsed?.singleTypeArg?.trim() == "Usize")
                    val isListLikeBase =
                        isVecBase ||
                            baseTyForIdx?.startsWith("List<") == true ||
                            baseTyForIdx?.startsWith("MutableList<") == true
                    val isHeldRange = idxParsed?.singleArgOf("Range") == "Usize"
                    val isNativeSliceBase =
                        !headerContext.rawAbiMode &&
                            baseTyForIdx?.headKotlinTypePath()?.simpleKotlinTypeName() in setOf("SliceRef", "SliceMut", "RustArray")
                    if (isNativeSliceBase && isUsizeRustRange) {
                        val range = renderExpr(indexExpr, indent, selfTypeName)
                        val baseAtom = if (isAtomicPostfixReceiver(expr.expr, base)) base else "($base)"
                        "$baseAtom[$range]"
                    } else if (isUsizeRustRange && isListLikeBase) {
                        val range = renderExpr(indexExpr, indent, selfTypeName)
                        val rangeAtom = atomicRecvExpr(indexExpr, range)
                        val baseAtom = if (isAtomicPostfixReceiver(expr.expr, base)) base else "($base)"
                        val sliceBase = if (isVecBase) "$baseAtom.asSlice()" else baseAtom
                        val isMutableListBase = baseTyForIdx?.startsWith("MutableList<") == true
                        when {
                            idxSimple == "RangeFull" -> sliceBase
                            idxSimple == "Range" && !isMutableListBase ->
                                "$sliceBase.slice($rangeAtom.let { it.start.toIndex() until it.end.toIndex() })"
                            idxSimple == "Range" ->
                                "$rangeAtom.let { rangeVal -> $sliceBase.subList(rangeVal.start.toIndex(), rangeVal.end.toIndex()) }"
                            idxSimple == "RangeInclusive" ->
                                "$rangeAtom.let { rangeVal -> $sliceBase.subList(rangeVal.start().toIndex(), rangeVal.end().toIndex() + 1) }"
                            idxSimple == "RangeTo" ->
                                "$rangeAtom.let { rangeVal -> $sliceBase.subList(0, rangeVal.end.toIndex()) }"
                            idxSimple == "RangeToInclusive" ->
                                "$rangeAtom.let { rangeVal -> $sliceBase.subList(0, rangeVal.end.toIndex() + 1) }"
                            else -> "$sliceBase.slice($rangeAtom)"
                        }
                    } else if (idxRenderedTy == "IntRange" || idxRenderedTy == "UsizeRange" || isHeldRange) {
                        val range = renderExpr(indexExpr, indent, selfTypeName)
                        val idx =
                            when {
                                idxRenderedTy == "IntRange" -> range
                                isHeldRange -> "${atomicRecvExpr(indexExpr, range)}.let { it.start.toIndex() until it.end.toIndex() }"
                                else -> "${atomicRecvExpr(indexExpr, range)}.let { it.start.toIndex()..it.endInclusive.toIndex() }"
                            }
                        val baseAtom = if (isAtomicPostfixReceiver(expr.expr, base)) base else "($base)"
                        when {
                            isVecBase -> "$baseAtom.asSlice().slice($idx)"
                            baseTyForIdx == "String" -> "$baseAtom.substring($idx)"
                            baseTyForIdx != null && baseTyForIdx in PRIMITIVE_ARRAY_TYPES -> "$baseAtom.sliceArray($idx)"
                            else -> "$baseAtom.slice($idx)"
                        }
                    } else if (isVecBase) {
                        val baseAtom = if (isAtomicPostfixReceiver(expr.expr, base)) base else "($base)"
                        "$baseAtom.get(${renderVecIndex(indexExpr, indent, selfTypeName)})"
                    } else {
                        val idx = renderIndexOf(indexExpr, baseTyForIdx, indent, selfTypeName)
                        val ownerBase = baseTyForIdx?.headKotlinTypePath()?.simpleKotlinTypeName()
                        val hasExplicitIndexMethod =
                            ownerBase != null &&
                                ownerBase !in setOf("List", "MutableList", "Array", "ArrayDeque", "Map", "MutableMap", "String", "Vec", "SliceRef", "SliceMut", "RustArray") &&
                                "index" in inspector.instanceMethodsByType[ownerBase].orEmpty() &&
                                "get" in inspector.instanceMethodsByType[ownerBase].orEmpty()
                        if (hasExplicitIndexMethod) {
                            val baseAtom = if (isAtomicPostfixReceiver(expr.expr, base)) base else "($base)"
                            "$baseAtom.index($idx)"
                        } else {
                            "$base[$idx]"
                        }
                    }
                }
            } finally {
                currentExpectedNumericKind = savedKind
            }
        }
        is Expr.Tuple -> {
            val elems = expr.elems.toList()
            val pairCtor = if ("Pair" in inspector.declaredTypeNames) "kotlin.Pair" else "Pair"
            val tripleCtor = if ("Triple" in inspector.declaredTypeNames) "kotlin.Triple" else "Triple"
            val hasTransmuteElem =
                elems.any { e ->
                    val unwrapped = unwrapParenOrGroupExpr(e)
                    unwrapped is Expr.Call &&
                        (unwrapped.func as? Expr.Path)
                            ?.path
                            ?.segments
                            ?.last()
                            ?.ident
                            ?.toString() in setOf("transmute", "transmute_unchecked")
                }
            val hasIntoElem =
                elems.any { e ->
                    val unwrapped = unwrapParenOrGroupExpr(e)
                    unwrapped is Expr.MethodCall &&
                        unwrapped.method.toString().removePrefix("r#") == "into" &&
                        unwrapped.args.isEmpty()
                }
            val hasRangeElem = elems.any { unwrapParenOrGroupExpr(it) is Expr.Range }
            val hasMutRefElem = elems.any { (unwrapParenOrGroupExpr(it) as? Expr.Reference)?.mutability != null }
            val hasUnsuffixedNumLitElem =
                callArgumentNestingDepth == 0 &&
                    !inLocalInitializerPosition &&
                    elems.any { e ->
                        val u = unwrapParenOrGroupExpr(e)
                        u is Expr.Lit && (u.lit is Lit.Int || u.lit is Lit.Float)
                    }
            val expectedTupleParsed =
                (
                    currentExpectedParseTargetType
                        ?: if (hasTransmuteElem || hasIntoElem || hasRangeElem || hasMutRefElem || hasUnsuffixedNumLitElem) {
                            currentEnclosingReturnRenderedType
                        } else {
                            null
                        }
                )?.removeSuffix("?")
                    ?.trim()
                    .asKotlinRenderedType()
            val expectedElemTypes =
                expectedTupleParsed
                    ?.takeIf {
                        elems.size in 2..3 &&
                            (
                                (elems.size == 2 && (it.headPath == "Pair" || it.headPath == "kotlin.Pair")) ||
                                    (elems.size == 3 && (it.headPath == "Triple" || it.headPath == "kotlin.Triple"))
                            ) &&
                            it.arity == elems.size
                    }?.typeArgs
            fun renderTupleElem(idx: Int): String {
                val elemTarget = expectedElemTypes?.get(idx)?.trim()?.takeIf { it.isNotEmpty() }
                if (elemTarget == null) {
                    val rendered = renderExpr(elems[idx], indent, selfTypeName)
                    val isWhole = wholeArrayAsList(elems[idx], selfTypeName) != null && !rendered.endsWith("()")
                    return if (isWhole || isArrayGivenAsSlice(elems[idx], selfTypeName)) "$rendered.asList()" else rendered
                }
                val elemNumKind = resolveNumericKind(elemTarget.removeSuffix("?"))
                val savedParseTarget = currentExpectedParseTargetType
                val savedReturnTarget = currentEnclosingReturnRenderedType
                val savedNumKind = currentExpectedNumericKind
                currentExpectedParseTargetType = elemTarget
                currentEnclosingReturnRenderedType = elemTarget
                currentExpectedNumericKind = elemNumKind
                return try {
                    val renderedElem =
                        if (elemNumKind != null) {
                            renderTypedNumericInitializer(elems[idx], elemNumKind, indent, selfTypeName)
                        } else {
                            renderExpr(elems[idx], indent, selfTypeName)
                        }
                    if (elemTarget
                            .removeSuffix("?")
                            .trim()
                            .headKotlinTypePath()
                            .simpleKotlinTypeName() == "ConstPtr" &&
                        inferExprRenderedType(elems[idx], selfTypeName)
                            ?.removeSuffix("?")
                            ?.trim()
                            ?.headKotlinTypePath()
                            ?.simpleKotlinTypeName() == "MutPtr" &&
                        !renderedElem.endsWith(".asConstPtr()")
                    ) {
                        "${atomicRecvExpr(elems[idx], renderedElem)}.asConstPtr()"
                    } else if (isArrayGivenAsSlice(elems[idx], selfTypeName) && !renderedElem.endsWith("()")) {
                        "$renderedElem.asList()"
                    } else if (elemTarget in synthesizedSamFnPtrByName && inferExprRenderedType(elems[idx], selfTypeName) != elemTarget) {
                        // Kotlin makes a function the interface that is asked for only where it is an argument itself.
                        "$elemTarget($renderedElem)"
                    } else {
                        renderedElem
                    }
                } finally {
                    currentExpectedParseTargetType = savedParseTarget
                    currentEnclosingReturnRenderedType = savedReturnTarget
                    currentExpectedNumericKind = savedNumKind
                }
            }
            when (elems.size) {
                0 -> "Unit"
                1 -> renderExpr(elems[0], indent, selfTypeName)
                2 -> "$pairCtor(${renderTupleElem(0)}, ${renderTupleElem(1)})"
                3 -> "$tripleCtor(${renderTupleElem(0)}, ${renderTupleElem(1)}, ${renderTupleElem(2)})"
                else -> "listOf(${elems.joinToString(", ") { renderUntypedElement(it, indent, selfTypeName) }})"
            }
        }
        is Expr.Array -> renderArrayOrRepeatExpr(expr, expr.elems.toList(), null, indent, selfTypeName)
        is Expr.Repeat -> renderArrayOrRepeatExpr(expr, null, expr.expr to expr.len, indent, selfTypeName)
        is Expr.Struct -> renderExprStruct(expr, indent, selfTypeName)
        is Expr.Assign -> renderExprAssign(expr, indent, selfTypeName)
        is Expr.Range -> {
            val expectedRangeParsed = (currentExpectedParseTargetType ?: currentEnclosingReturnRenderedType).asKotlinRenderedType()
            val elemTy = expectedRangeParsed?.singleArgOf("RangeInclusive")
            val halfOpenRangeElemTy =
                expectedRangeParsed?.singleArgOf("Range")
                    ?: if (expectedRangeParsed?.simpleName == "Range" && expectedRangeParsed.typeArgs.isEmpty()) {
                        expr.start?.let { inferExprRenderedType(it, selfTypeName) }
                            ?: expr.end?.let { inferExprRenderedType(it, selfTypeName) }
                            ?: "Int"
                    } else {
                        null
                    }
            val exprStart = expr.start
            val exprEnd = expr.end
            val rangeBoundsElem = expectedRangeParsed?.singleArgOf("RangeBounds")
            if (rangeBoundsElem != null) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                if ("RangeBounds" !in inspector.declaredTypeNames) {
                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.range.RangeBounds")
                }
                if ("Bound" !in inspector.declaredTypeNames) {
                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.range.Bound")
                }
                val elemKind = resolveNumericKind(rangeBoundsElem)
                val savedKind = currentExpectedNumericKind
                val savedParseTarget = currentExpectedParseTargetType
                val (startRendered, endRendered) =
                    try {
                        currentExpectedNumericKind = elemKind
                        currentExpectedParseTargetType = rangeBoundsElem
                        val s = exprStart?.let { renderNarrowCoercedNumericExpr(it, elemKind, indent, selfTypeName) }
                        val e = exprEnd?.let { renderNarrowCoercedNumericExpr(it, elemKind, indent, selfTypeName) }
                        s to e
                    } finally {
                        currentExpectedNumericKind = savedKind
                        currentExpectedParseTargetType = savedParseTarget
                    }
                val startBoundExpr = if (startRendered != null) "Bound.Included(rStart)" else "Bound.Unbounded()"
                val endBoundExpr =
                    when {
                        endRendered == null -> "Bound.Unbounded()"
                        expr.limits is RangeLimits.Closed -> "Bound.Included(rEnd)"
                        else -> "Bound.Excluded(rEnd)"
                    }
                val objExpr =
                    "object : RangeBounds<$rangeBoundsElem> { override fun startBound(): Bound<$rangeBoundsElem> = $startBoundExpr; override fun endBound(): Bound<$rangeBoundsElem> = $endBoundExpr }"
                val hoistedBounds =
                    buildList {
                        startRendered?.let { add("val rStart: $rangeBoundsElem = $it") }
                        endRendered?.let { add("val rEnd: $rangeBoundsElem = $it") }
                    }
                return if (hoistedBounds.isEmpty()) objExpr else "run { ${hoistedBounds.joinToString("; ")}; $objExpr }"
            }
            if (exprStart == null && exprEnd == null && currentExpectedParseTargetType?.trim() == "RangeFull") {
                if ("RangeFull" !in inspector.declaredTypeNames) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.range.RangeFull")
                }
                return "RangeFull()"
            }
            if (expr.limits is RangeLimits.Closed &&
                elemTy != null &&
                exprStart != null &&
                exprEnd != null
            ) {
                val elemKind = resolveNumericKind(elemTy)
                val savedKind = currentExpectedNumericKind
                val savedParseTarget = currentExpectedParseTargetType
                val (startRendered, endRendered) =
                    try {
                        currentExpectedNumericKind = elemKind
                        currentExpectedParseTargetType = elemTy
                        renderNarrowCoercedNumericExpr(exprStart, elemKind, indent, selfTypeName) to
                            renderNarrowCoercedNumericExpr(exprEnd, elemKind, indent, selfTypeName)
                    } finally {
                        currentExpectedNumericKind = savedKind
                        currentExpectedParseTargetType = savedParseTarget
                    }
                if ("RangeInclusive" !in inspector.declaredTypeNames) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.range.RangeInclusive")
                }
                "RangeInclusive($startRendered, $endRendered, false)"
            } else if (expr.limits is RangeLimits.HalfOpen &&
                halfOpenRangeElemTy != null &&
                exprStart != null &&
                exprEnd != null
            ) {
                val elemKind = resolveNumericKind(halfOpenRangeElemTy)
                val savedKind = currentExpectedNumericKind
                val savedParseTarget = currentExpectedParseTargetType
                val (startRendered, endRendered) =
                    try {
                        currentExpectedNumericKind = elemKind
                        currentExpectedParseTargetType = halfOpenRangeElemTy
                        renderNarrowCoercedNumericExpr(exprStart, elemKind, indent, selfTypeName) to
                            renderNarrowCoercedNumericExpr(exprEnd, elemKind, indent, selfTypeName)
                    } finally {
                        currentExpectedNumericKind = savedKind
                        currentExpectedParseTargetType = savedParseTarget
                    }
                val rangeCtor =
                    if ("Range" in inspector.declaredTypeNames) {
                        "Range"
                    } else {
                        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                        bindOrQualifyResolvedCrossSymbol("$coreNs.ops.range.Range")
                    }
                "$rangeCtor(start = $startRendered, end = $endRendered)"
            } else {
                val startKind = exprStart?.let { inferExprNumericKind(it, selfTypeName) }
                val endKind = exprEnd?.let { inferExprNumericKind(it, selfTypeName) }
                // A range of a C number goes through the numbers of Rust's that they are, for the library has none of C's.
                (startKind ?: endKind)?.takeIf { it.isOfC }?.let { kind ->
                    val (from, to) = listOf(exprStart, exprEnd).map { bound -> bound?.let { renderTypedNumericInitializer(it, kind.inRust(activeCfgProfile), indent, selfTypeName) } }
                    if (from != null && to != null) return "$from${if (expr.limits is RangeLimits.Closed) ".." else " until "}$to"
                }
                val halfOpenWidenKind =
                    if (expr.limits is RangeLimits.HalfOpen) {
                        when (startKind ?: endKind) {
                            NumericKind.I8, NumericKind.I16 -> NumericKind.I32
                            NumericKind.U8, NumericKind.U16 -> NumericKind.U32
                            else -> null
                        }
                    } else {
                        null
                    }
                fun widenSubwordEndpoint(e: Expr, rawKind: NumericKind?, targetWiden: NumericKind): String {
                    if (rawKind == null) {
                        return renderTypedNumericInitializer(e, targetWiden, indent, selfTypeName)
                    }
                    val rendered = renderExpr(e, indent, selfTypeName)
                    if (rawKind == targetWiden) return rendered
                    return if (targetWiden == NumericKind.U32) {
                        when {
                            rendered.endsWith(".toUByte()") || rendered.endsWith(".toUShort()") ->
                                rendered.removeSuffix(".toUByte()").removeSuffix(".toUShort()")
                            rendered.endsWith(".toUInt()") -> rendered
                            else -> "${atomicRecvExpr(e, rendered)}.toUInt()"
                        }
                    } else {
                        when {
                            rendered.endsWith(".toByte()") || rendered.endsWith(".toShort()") ->
                                rendered.removeSuffix(".toByte()").removeSuffix(".toShort()")
                            rendered.endsWith(".toInt()") -> rendered
                            else -> "${atomicRecvExpr(e, rendered)}.toInt()"
                        }
                    }
                }
                val start =
                    exprStart?.let {
                        if (halfOpenWidenKind != null) {
                            widenSubwordEndpoint(it, startKind, halfOpenWidenKind)
                        } else if (startKind == null && endKind != null) {
                            renderTypedNumericInitializer(it, endKind, indent, selfTypeName)
                        } else {
                            renderExpr(it, indent, selfTypeName)
                        }
                    }
                val end =
                    exprEnd?.let {
                        if (halfOpenWidenKind != null) {
                            widenSubwordEndpoint(it, endKind, halfOpenWidenKind)
                        } else if (endKind == null && startKind != null) {
                            renderTypedNumericInitializer(it, startKind, indent, selfTypeName)
                        } else {
                            renderExpr(it, indent, selfTypeName)
                        }
                    }
                val op =
                    when (expr.limits) {
                        is RangeLimits.HalfOpen -> " until "
                        is RangeLimits.Closed -> ".."
                    }
                val zeroForEnd =
                    when (halfOpenWidenKind ?: endKind) {
                        NumericKind.U8 -> "0u.toUByte()"
                        NumericKind.U16 -> "0u.toUShort()"
                        NumericKind.U32 -> "0u"
                        NumericKind.U64, NumericKind.U128 -> "0uL"
                        NumericKind.I8 -> "0.toByte()"
                        NumericKind.I16 -> "0.toShort()"
                        NumericKind.I64, NumericKind.I128 -> "0L"
                        NumericKind.USIZE -> "0u.toUsize()"
                        NumericKind.ISIZE -> "0.toIsize()"
                        else -> "0"
                    }
                val openRange = (expectedRenderedType(expr) ?: currentExpectedParseTargetType).takeIf { end == null }?.headKotlinTypePath()?.takeIf { it.simpleKotlinTypeName() == "RangeFrom" }
                when {
                    start != null && end != null -> "$start$op$end"
                    start != null && openRange != null -> "$openRange($start)"
                    start != null && (startKind == NumericKind.USIZE || startKind == NumericKind.ISIZE) ->
                        "$start..${numericKindToPureTypeName(startKind)}.MAX"
                    start != null -> "$start${op}Int.MAX_VALUE"
                    end != null -> "$zeroForEnd$op$end"
                    else -> "0 until 0"
                }
            }
        }
        is Expr.Closure -> renderExprClosure(expr, indent, selfTypeName)
        is Expr.If -> renderExprIf(expr, indent, selfTypeName)
        is Expr.While -> renderExprWhile(expr, indent, selfTypeName)
        is Expr.ForLoop -> renderExprForLoop(expr, indent, selfTypeName)
        is Expr.Loop -> {
            val rustLabel =
                expr.label
                    ?.name
                    ?.ident
                    ?.toString()
                    ?.removePrefix("r#")
            if (loopHasValueBreak(expr.body, rustLabel)) {
                val loopLabel = "loopBlock${closureLabelCounter++}"
                val prevLoopLabel = currentLoopBreakLabel
                val prevLabeledValueLabels = currentLabeledLoopValueBreakLabels
                val prevLabeledBreakLabels = currentLabeledLoopBreakLabels
                val ktWhileLabel =
                    rustLabel?.let { "${rustValueIdentToKotlin(it)}Loop${closureLabelCounter++}" }
                currentLoopBreakLabel = loopLabel
                if (rustLabel != null) {
                    currentLabeledLoopValueBreakLabels = currentLabeledLoopValueBreakLabels + (rustLabel to loopLabel)
                    if (ktWhileLabel != null) {
                        currentLabeledLoopBreakLabels = currentLabeledLoopBreakLabels + (rustLabel to ktWhileLabel)
                    }
                }
                val body =
                    try {
                        renderBlock(expr.body, "$indent    ", selfTypeName, discardLastStmtValue = true)
                    } finally {
                        currentLoopBreakLabel = prevLoopLabel
                        currentLabeledLoopValueBreakLabels = prevLabeledValueLabels
                        currentLabeledLoopBreakLabels = prevLabeledBreakLabels
                    }
                val whileHeader = if (ktWhileLabel != null) "$ktWhileLabel@ while (true)" else "while (true)"
                "run $loopLabel@{\n$indent    $whileHeader $body\n$indent    @Suppress(\"UnreachableCode\")\n$indent    error(\"unreachable\")\n$indent}"
            } else if (rustLabel != null) {
                val ktWhileLabel = "${rustValueIdentToKotlin(rustLabel)}Loop${closureLabelCounter++}"
                val prevLabeledBreakLabels = currentLabeledLoopBreakLabels
                currentLabeledLoopBreakLabels = currentLabeledLoopBreakLabels + (rustLabel to ktWhileLabel)
                val body =
                    try {
                        renderBlock(expr.body, indent, selfTypeName, discardLastStmtValue = true)
                    } finally {
                        currentLabeledLoopBreakLabels = prevLabeledBreakLabels
                    }
                "$ktWhileLabel@ while (true) $body"
            } else {
                val body = renderBlock(expr.body, indent, selfTypeName, discardLastStmtValue = true)
                "while (true) $body"
            }
        }
        is Expr.Match -> renderExprMatch(expr, indent, selfTypeName)
        is Expr.BlockExpr -> renderBlockAsExpression(expr.block, indent, selfTypeName)
        is Expr.Unsafe -> renderBlockAsExpression(expr.block, indent, selfTypeName)
        is Expr.Async -> renderBlockAsExpression(expr.block, indent, selfTypeName)
        is Expr.Const -> renderBlockAsExpression(expr.block, indent, selfTypeName)
        is Expr.Return -> {
            val retNumKind = currentEnclosingReturnRenderedType?.let(this::resolveNumericKind)
            val valExpr =
                expr.expr?.let { retArg ->
                    val savedRetTarget = currentExpectedParseTargetType
                    val savedInLocalInit = inLocalInitializerPosition
                    inLocalInitializerPosition = false
                    if (currentExpectedParseTargetType == null &&
                        shouldPropagateEnclosingReturnAsParseTarget(retArg, currentEnclosingReturnRenderedType)
                    ) {
                        currentExpectedParseTargetType = currentEnclosingReturnRenderedType
                    }
                    val rawRendered =
                        try {
                            renderTypedNumericInitializer(retArg, retNumKind, indent, selfTypeName)
                        } finally {
                            currentExpectedParseTargetType = savedRetTarget
                            inLocalInitializerPosition = savedInLocalInit
                        }
                    val coercedTrait = coerceExprViaConditionalTraitAdapterIfNeeded(retArg, rawRendered, currentEnclosingReturnRenderedType, selfTypeName)
                    val coercedPtr = coerceRenderedExprToExpectedPointerType(retArg, coercedTrait, currentEnclosingReturnRenderedType, selfTypeName)
                    val coercedDeref = coerceExprViaDerefIfNeeded(retArg, coercedPtr, currentEnclosingReturnRenderedType, selfTypeName)
                    val coercedSelf = castTraitDefaultThisToSelfIfNeeded(coercedDeref, currentEnclosingReturnRenderedType)
                    coerceTailFmtUnitToResultOk(retArg, coercedSelf, selfTypeName, indent)
                }
            val retKw = currentClosureLabel?.let { "return@$it" } ?: "return"
            if (valExpr != null) "$retKw $valExpr" else retKw
        }
        is Expr.Break -> {
            val rustLabel =
                expr.label
                    ?.ident
                    ?.toString()
                    ?.removePrefix("r#")
            val valExpr = expr.expr?.let { renderExpr(it, indent, selfTypeName) }
            val activeLoopLabel = rustLabel?.let { currentLabeledLoopValueBreakLabels[it] } ?: currentLoopBreakLabel
            if (valExpr != null && activeLoopLabel != null) {
                "return@$activeLoopLabel $valExpr"
            } else if (rustLabel != null) {
                currentLabeledLoopBreakLabels[rustLabel]?.let { "break@$it" }
                    ?: currentLabeledLoopValueBreakLabels[rustLabel]?.let { "return@$it Unit" }
                    ?: "break"
            } else {
                "break"
            }
        }
        is Expr.Continue -> {
            val rustLabel =
                expr.label
                    ?.ident
                    ?.toString()
                    ?.removePrefix("r#")
            rustLabel?.let { currentLabeledLoopBreakLabels[it] }?.let { "continue@$it" } ?: "continue"
        }
        is Expr.Let -> renderIfLetCondition(expr.pat, expr.expr, indent, selfTypeName)
        is Expr.Macro ->
            CoreIntrinsicLowering.renderConstEvalSelectMacro(expr.mac, this, indent, selfTypeName)
                ?: renderMacroInvocationAsStmtOrExpr(expr.mac, indent, selfTypeName)
        is Expr.TryBlock -> {
            val retTp = currentEnclosingReturnRenderedType?.removeSuffix("?")?.trim()
            val fromOutputWitness =
                retTp?.let { currentTypeParamWitnessCalls[it to "from_output"] }
                    ?: currentTypeParamWitnessCalls.entries
                        .filter { it.key.second == "from_output" }
                        .map { it.value }
                        .distinct()
                        .singleOrNull()
            if (fromOutputWitness != null) {
                val innerBlock = renderBlockAsExpression(expr.block, indent, selfTypeName)
                "$fromOutputWitness($innerBlock)"
            } else {
                val tryOperands = mutableListOf<Expr>()
                object : ScopedBlockAstVisitor() {
                    override fun visitExprTry(e: Expr.Try) {
                        tryOperands += e.expr
                        super.visitExprTry(e)
                    }
                }.visitBlock(expr.block)
                val enclosingParsed = currentEnclosingReturnRenderedType.asKotlinRenderedType()
                val enclosingIsResult = enclosingParsed?.matchesSimple("Result", "RustResult") == true
                val hasNullableTryOperand =
                    tryOperands.isNotEmpty() &&
                        tryOperands.any { op ->
                            val opTy = inferExprRenderedType(op, selfTypeName)
                            opTy?.endsWith("?") == true ||
                                isKnownNullableOptionExpr(op, "", selfTypeName)
                        }
                val expectedResultTy =
                    currentExpectedParseTargetType
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.takeIf { rustResultTypeArguments(it) != null }
                val expectedResultArgs = expectedResultTy?.let(::rustResultTypeArguments)
                if (expectedResultTy != null && expectedResultArgs != null && usesTaggedCoreResult()) {
                    val tryLabel = "tryBlock${closureLabelCounter++}"
                    val prevLabel = currentClosureLabel
                    val prevRet = currentEnclosingReturnRenderedType
                    val prevParse = currentExpectedParseTargetType
                    currentClosureLabel = tryLabel
                    currentEnclosingReturnRenderedType = expectedResultTy
                    currentExpectedParseTargetType = null
                    val (okTy, errTy) = expectedResultArgs
                    val okSuffix = buildExplicitResultTypeArgsSuffix(okTy, errTy)
                    val resName = sourceResultName()
                    val renderedTryBody =
                        try {
                            val stmts = expr.block.stmts
                            val lastExpr =
                                (stmts.lastOrNull() as? Stmt.ExprStmt)?.takeIf { it.semiToken == null }?.expr
                            val bodyIndent = "$indent    "
                            if (stmts.isEmpty()) {
                                "$resName.Ok$okSuffix(Unit)"
                            } else if (lastExpr != null) {
                                val prefixLines =
                                    stmts.dropLast(1).flatMap { stmt ->
                                        renderStmt(stmt, bodyIndent, selfTypeName, isTailReturn = false)
                                            .lines()
                                            .filter(String::isNotBlank)
                                    }
                                val tailRendered = renderExpr(lastExpr, bodyIndent, selfTypeName)
                                val wrappedTail = "$resName.Ok$okSuffix($tailRendered)"
                                if (prefixLines.isEmpty()) {
                                    wrappedTail
                                } else {
                                    buildString {
                                        append("\n")
                                        prefixLines.forEach { appendLine(it) }
                                        append(bodyIndent).appendLine(wrappedTail)
                                        append(indent)
                                    }
                                }
                            } else {
                                val allLines =
                                    stmts.flatMap { stmt ->
                                        renderStmt(stmt, bodyIndent, selfTypeName, isTailReturn = false)
                                            .lines()
                                            .filter(String::isNotBlank)
                                    }
                                buildString {
                                    append("\n")
                                    allLines.forEach { appendLine(it) }
                                    append(bodyIndent).appendLine("$resName.Ok$okSuffix(Unit)")
                                    append(indent)
                                }
                            }
                        } finally {
                            currentClosureLabel = prevLabel
                            currentEnclosingReturnRenderedType = prevRet
                            currentExpectedParseTargetType = prevParse
                        }
                    "run $tryLabel@{ $renderedTryBody }"
                } else if (hasNullableTryOperand && !enclosingIsResult) {
                    val tryLabel = "tryBlock${closureLabelCounter++}"
                    val prevLabel = currentClosureLabel
                    val prevRet = currentEnclosingReturnRenderedType
                    currentClosureLabel = tryLabel
                    currentEnclosingReturnRenderedType = "Any?"
                    val bodyRendered =
                        try {
                            renderBlockAsExpression(expr.block, indent, selfTypeName)
                        } finally {
                            currentClosureLabel = prevLabel
                            currentEnclosingReturnRenderedType = prevRet
                        }
                    "run $tryLabel@{ $bodyRendered }"
                } else {
                    renderBlockAsExpression(expr.block, indent, selfTypeName)
                }
            }
        }
        is Expr.Yield -> {
            val valExpr = expr.expr?.let { renderExpr(it, indent, selfTypeName) }
            if (valExpr != null) "yield($valExpr)" else "yield()"
        }
        is Expr.Infer -> "_"
        is Expr.Verbatim -> renderVerbatimExprTokens(expr.tokens)
    }

private fun renderVerbatimExprTokens(stream: TokenStream): String {
    if (stream.isEmpty()) return ""
    return RustTokenStreamKotlinEmitter(stream.clone().toList()).render()
}

internal fun KotlinJ2KEmitter.renderBlockAsExpression(block: Block, indent: String, selfTypeName: String?): String {
    val stmts = block.stmts
    if (stmts.isEmpty()) return "Unit"
    if (stmts.size == 1) {
        val only = stmts[0]
        if (only is Stmt.ExprStmt && only.semiToken == null) {
            return renderExpr(only.expr, indent, selfTypeName)
        }
        if (only is Stmt.MacroStmt && only.semiToken == null) {
            return renderMacroInvocationAsStmtOrExpr(only.mac, indent, selfTypeName)
        }
    }
    val simplifiedOverwrite = tryExtractPureOverwrittenTailExpr(stmts)
    if (simplifiedOverwrite != null) {
        return renderExpr(simplifiedOverwrite, indent, selfTypeName)
    }
    return "run ${renderBlock(block, indent, selfTypeName)}"
}

internal fun KotlinJ2KEmitter.tryExtractPureOverwrittenTailExpr(stmts: List<Stmt>): Expr? {
    if (stmts.size < 2) return null
    val tailStmt = stmts.last() as? Stmt.ExprStmt ?: return null
    if (tailStmt.semiToken != null) return null
    val tailPath = tailStmt.expr as? Expr.Path ?: return null
    if (tailPath.qself != null || tailPath.path.segments.len() != 1) return null
    val tailIdent =
        tailPath.path.segments
            .first()
            ?.ident
            ?.toString()
            ?.removePrefix("r#") ?: return null

    var lastInitExpr: Expr? = null
    for (i in 0 until stmts.size - 1) {
        val local = stmts[i] as? Stmt.Local ?: return null
        val patIdent = local.pat as? Pat.Ident ?: return null
        if (patIdent.subpat != null) return null
        if (patIdent.ident.toString().removePrefix("r#") != tailIdent) return null
        val init = local.init ?: return null
        if (init.diverge != null) return null
        if (i < stmts.size - 2 && !isPureArithmeticOrSideEffectFreeExpr(init.expr)) {
            return null
        }
        lastInitExpr = init.expr
    }
    val finalExpr = lastInitExpr ?: return null
    if (exprReferencesIdent(finalExpr, tailIdent)) return null
    return finalExpr
}

internal fun KotlinJ2KEmitter.isPureArithmeticOrSideEffectFreeExpr(expr: Expr): Boolean =
    when (expr) {
        is Expr.Lit, is Expr.Path -> true
        is Expr.Paren -> isPureArithmeticOrSideEffectFreeExpr(expr.expr)
        is Expr.Group -> isPureArithmeticOrSideEffectFreeExpr(expr.expr)
        is Expr.Reference -> isPureArithmeticOrSideEffectFreeExpr(expr.expr)
        is Expr.Cast -> isPureArithmeticOrSideEffectFreeExpr(expr.expr)
        is Expr.Unary -> isPureArithmeticOrSideEffectFreeExpr(expr.expr)
        is Expr.Binary ->
            !isCompoundAssignOp(expr.op) &&
                isPureArithmeticOrSideEffectFreeExpr(expr.left) &&
                isPureArithmeticOrSideEffectFreeExpr(expr.right)
        else -> false
    }

internal fun KotlinJ2KEmitter.exprReferencesIdent(expr: Expr, identName: String): Boolean {
    val visitor =
        object : SynPathPredicateVisitor() {
            override fun visitExprPath(e: Expr.Path) {
                if (e.unqualifiedPath()?.singleSegment()?.cleanIdent() == identName) {
                    markMatched()
                    return
                }
                super.visitExprPath(e)
            }
        }
    visitor.visitExpr(expr)
    return visitor.matched
}

internal fun KotlinJ2KEmitter.tupleAccessMemberName(baseExpr: Expr, index: Int, selfTypeName: String?): String {
    val ownerBase = selfTypeName.asKotlinRenderedType()?.headPath
    if (baseExpr is Expr.Path && baseExpr.path.isIdent("self")) {
        if (ownerBase == "Pair") return if (index == 0) "first" else "second"
        if (ownerBase == "Triple") {
            return when (index) {
                0 -> "first"
                1 -> "second"
                else -> "third"
            }
        }
        val arity = ownerBase?.let { inspector.tupleStructArityByType[it] } ?: 1
        return tupleFieldPropertyName(index, arity)
    }
    val unwrappedBaseForTuple = unwrapParenOrGroupExpr(baseExpr)
    val baseRenderedType =
        inferExprRenderedType(baseExpr, selfTypeName)
            ?: (unwrappedBaseForTuple as? Expr.MethodCall)
                ?.takeIf { it.args.isEmpty() && it.turbofish == null && it.method.cleanIdent() == "into" }
                ?.let { inferExprRenderedType(it.receiver, selfTypeName) }
                ?.takeIf { ty ->
                    val simple = ty.asKotlinRenderedType()?.simpleName
                    simple != null && simple != "Pair" && simple != "Triple"
                }
    val derefGuardInner =
        stdlibDerefGuardTargetType(baseRenderedType)?.takeIf { inner ->
            baseRenderedType?.asKotlinRenderedType()?.simpleName in setOf("DropGuard", "Box") &&
                inner.asKotlinRenderedType()?.simpleName in setOf("Pair", "Triple")
        }
    val baseTy = (rustManuallyDropPayload(baseRenderedType) ?: derefGuardInner ?: baseRenderedType).asKotlinRenderedType()?.simpleName
    val effectiveBaseTy =
        baseTy?.let { bt ->
            inspector.typeAliasTargets[bt]
                ?.let { renderType(it, null).asKotlinRenderedType()?.simpleName }
                ?.takeIf { it.isNotEmpty() }
                ?: bt
        }
    if (effectiveBaseTy == "Pair" || effectiveBaseTy == "Triple") {
        return when (index) {
            0 -> "first"
            1 -> "second"
            2 -> "third"
            else -> "field$index"
        }
    }
    if (index == 0 && effectiveBaseTy in setOf("AssertUnwindSafe", "Wrapping", "Saturating", "Reverse", "NeverShortCircuit")) {
        return "value"
    }
    val knownArity =
        effectiveBaseTy?.let {
            inspector.tupleStructArityByType[it]
                ?: headerContext.externalCrateTupleStructArity[it]
                ?: (
                    activeLocalBlockItems
                        .filterIsInstance<Item.Struct>()
                        .firstOrNull { st -> !itemHasDocOnlyCfg(st) && rustTypeIdentToKotlin(st.ident.toString()) == it }
                        ?.fields as? Fields.Unnamed
                )?.fields?.unnamed?.size
        }
    if (knownArity != null) {
        return tupleFieldPropertyName(index, knownArity)
    }
    val hasExternalSingleTupleValueField =
        effectiveBaseTy != null &&
            (
                scopedAbiKeysForRenderedType(effectiveBaseTy).any { key ->
                    "$key.value" in headerContext.crateStructFieldTypes &&
                        "$key.field1" !in headerContext.crateStructFieldTypes
                } ||
                    headerContext.crateStructFieldTypes.keys.any { k ->
                        (k == "$effectiveBaseTy.value" || k.endsWith(".$effectiveBaseTy.value"))
                    }
            )
    val hasExternalMultiField =
        effectiveBaseTy != null &&
            (
                scopedAbiKeysForRenderedType(effectiveBaseTy).any { key ->
                    "$key.field$index" in headerContext.crateStructFieldTypes ||
                        "$key.field1" in headerContext.crateStructFieldTypes
                } ||
                    headerContext.crateStructFieldTypes.keys.any { k ->
                        k == "$effectiveBaseTy.field$index" || k.endsWith(".$effectiveBaseTy.field$index")
                    }
            )
    if (hasExternalMultiField) {
        return "field$index"
    }
    if (effectiveBaseTy == "Wrapping" ||
        hasExternalSingleTupleValueField ||
        (
            ownerBase != null &&
                inspector.tupleStructArityByType[ownerBase] == 1 &&
                baseExpr is Expr.Path &&
                baseExpr.qself == null &&
                baseExpr.path.segments.len() == 1
        )
    ) {
        return if (index == 0) "value" else "field$index"
    }
    if (index >= 1 &&
        effectiveBaseTy != null &&
        effectiveBaseTy !in setOf("Any", "List", "MutableList", "ArrayList") &&
        effectiveBaseTy !in activeTypeParamNames
    ) {
        return "field$index"
    }
    return when (index) {
        0 -> "first"
        1 -> "second"
        2 -> "third"
        else -> "field$index"
    }
}

/** `blockLen = BLOCK_LEN` for `PartialBlock::<_, BLOCK_LEN> { .. }`: the class holds its const parameters as values. */
private fun KotlinJ2KEmitter.constArgumentsOf(path: Path, ctorBase: String, indent: String, selfTypeName: String?): List<String> {
    val given = (path.segments.last()?.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
    val values = given.filterIsInstance<GenericArgument.ConstArg>()
    if (values.isEmpty()) return emptyList()
    val declared = sameFileLayoutIndex().structsByKtName[ctorBase]?.singleOrNull() ?: return emptyList()
    val names =
        declared.generics.params
            .toList()
            .filterIsInstance<GenericParam.ConstParam>()
            .map { rustValueIdentToKotlin(it.ident.cleanIdent()) }
    return names.zip(values).map { (name, value) -> "$name = ${renderConstArgument(value.expr, indent, selfTypeName)}" }
}

/** The list that [value] becomes in a field of the type parameter [parameter] of [literal], which its functions only convert to a slice. */
private fun KotlinJ2KEmitter.convertedFieldType(literal: Expr.Struct, parameter: String, value: Expr): String? {
    if (parameter in activeTypeParamNames) return null
    val generics = (expressionTypes?.itemOf(literal)?.item as? Item.Struct)?.generics ?: return null
    return if (parameter in generics.kotlinTypeParamNames()) expectedRenderedType(value)?.takeIf { it.startsWith("List<") } else null
}

internal fun KotlinJ2KEmitter.renderExprStruct(expr: Expr.Struct, indent: String, selfTypeName: String?): String {
    val pathSegs = expr.path.segments
    val allSegStrings = pathSegs.toList().map { it.ident.toString() }
    val resolvedCrossTarget = resolveCrossModulePathTarget(allSegStrings, inTypePosition = true)
    var ctorPath =
        if (resolvedCrossTarget != null) {
            val (resolvedCrossPkg, trailing) = resolvedCrossTarget
            val boundHead = bindOrQualifyResolvedCrossSymbol(resolvedCrossPkg)
            if (trailing.isEmpty()) {
                boundHead
            } else {
                (listOf(boundHead) + trailing.map(::rustTypeIdentToKotlin)).joinToString(".")
            }
        } else {
            val rawSegments =
                expr.path.segments
                    .toList()
                    .filter { it.ident.toString() !in IGNORED_PATH_PREFIXES }
            val typeSegments =
                if (rawSegments.isEmpty()) {
                    emptyList()
                } else {
                    rawSegments.dropLast(1).dropWhile {
                        val s = it.ident.toString()
                        s.isNotEmpty() &&
                            s.first().isLowerCase() &&
                            s != "self" &&
                            !scopeBuilder.isImportedModuleInScope(s) &&
                            resolveImportedUppercaseTypeBinding(s) == null
                    } + rawSegments.last()
                }
            if (typeSegments.isEmpty()) {
                selfTypeName?.headKotlinTypePath() ?: "Any"
            } else {
                val mappedSegs =
                    typeSegments.mapIndexed { idx, seg ->
                        val raw = seg.ident.toString()
                        val isLastSeg = (idx == typeSegments.lastIndex)
                        val importedTypeName = resolveImportedUppercaseTypeBinding(raw)
                        when {
                            raw == "Self" -> selfTypeName?.headKotlinTypePath() ?: "Self"
                            importedTypeName != null -> importedTypeName
                            isLastSeg || raw.first().isUpperCase() -> rustTypeIdentToKotlin(raw)
                            scopeBuilder.isImportedModuleInScope(raw) -> scopeBuilder.resolveModuleBinding(raw)?.kotlinName ?: rustModuleIdentToKotlin(raw)
                            else -> rustValueIdentToKotlin(raw)
                        }
                    }
                mappedSegs.joinToString(".")
            }
        }
    if (!ctorPath.contains('.') && activeBlockEnumGlobOwners.isNotEmpty()) {
        findActiveBlockEnumGlobOwner(ctorPath)?.let { blockOwner ->
            ctorPath = "$blockOwner.$ctorPath"
        }
    }
    val ctorBase = ctorPath.simpleKotlinTypeName()
    if (!ctorPath.contains('.') &&
        ctorBase !in inspector.declaredTypeNames &&
        headerContext.crateSymbolSubpackages.isNotEmpty()
    ) {
        val bestSubpkg = resolveBestSubpackageForSymbol(ctorBase)
        val nsPrefix = currentNamespacePrefix()
        if (bestSubpkg != null && nsPrefix != null) {
            val targetPkg = if (bestSubpkg.isEmpty()) nsPrefix else "$nsPrefix.$bestSubpkg"
            if (targetPkg.isNotEmpty() && targetPkg != headerContext.packageName) {
                val existingPkg = importedSimpleNameToPkg[ctorBase]
                if (existingPkg == null || existingPkg == targetPkg) {
                    importedSimpleNameToPkg[ctorBase] = targetPkg
                    extraTypePathImports += "import $targetPkg.$ctorBase"
                } else {
                    ctorPath = "$targetPkg.$ctorBase"
                }
            }
        }
    }
    val activeFields =
        expr.fields
            .toList()
            .filterNot { isDocOnlyCfgAttribute(it.attrs) }
            .groupBy { fv: FieldValue ->
                when (val m = fv.member) {
                    is Member.Named -> rustFieldIdentToKotlin(m.ident.toString())
                    is Member.Unnamed -> tupleFieldPropertyName(m.index.index.toInt(), expr.fields.len())
                }
            }.map { (fieldName, group) ->
                fieldName to (group.maxByOrNull { cfgAttrPreferenceScore(it.attrs) } ?: group.first())
            }
    val expectedStructTypeArgs: Map<String, String> =
        run {
            val structDecl =
                sameFileLayoutItems()
                    .filterIsInstance<Item.Struct>()
                    .singleOrNull { !itemHasDocOnlyCfg(it) && rustTypeIdentToKotlin(it.ident.cleanIdent()) == ctorBase }
                    ?: return@run emptyMap()
            val structTps =
                structDecl.generics.params
                    .toList()
                    .filterIsInstance<GenericParam.TypeParam>()
                    .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
            if (structTps.isEmpty()) return@run emptyMap()
            val candidateExpected =
                (currentExpectedParseTargetType ?: currentEnclosingReturnRenderedType)
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.asKotlinRenderedType()
                    ?.takeIf { it.headPath.simpleKotlinTypeName() == ctorBase && it.typeArgs.size == structTps.size }
                    ?: return@run emptyMap()
            structTps.zip(candidateExpected.typeArgs.map { it.trim() }).toMap()
        }
    val cellFields = escapingUnsafeCellFieldsForLiteral(expr)
    val fieldArgs =
        activeFields.mapNotNull { (fieldName, fv) ->
            cellFields[fieldName]?.let { cell ->
                renderAddressableCell(fv.expr, cell, indent, selfTypeName)?.let { return@mapNotNull "$fieldName = $it" }
            }
            val fieldSynTy = inspector.structFieldSynTypesByType[ctorBase]?.get(fieldName)
            val rawRenderedFieldTy =
                fieldSynTy?.let { renderType(it, selfTypeName) }
                    ?: scopedAbiKeysForRenderedType(ctorPath).firstNotNullOfOrNull { headerContext.crateStructFieldTypes["$it.$fieldName"] }
                    ?: headerContext.crateStructFieldTypes["$ctorBase.$fieldName"]
                    ?: expectedRenderedType(fv.expr)
            val renderedFieldTy =
                rawRenderedFieldTy?.let { ty ->
                    expectedStructTypeArgs[ty.trim()] ?: convertedFieldType(expr, ty.trim(), fv.expr) ?: ty
                }
            structFieldArray(expr, fv.member, selfTypeName)?.let { recordSliceConversion(fv.expr, it) }
            val prevFieldParseTarget = currentExpectedParseTargetType
            currentExpectedParseTargetType = renderedFieldTy
            currentCopiedRead = CopiedRead(fv.expr, isWritten = false)
            var valText =
                try {
                    if (renderedFieldTy != null && renderedFieldTy in PRIMITIVE_ARRAY_TYPES) {
                        renderStructPrimitiveArrayFieldInit(fv.expr, renderedFieldTy, indent, selfTypeName)
                    } else if (renderedFieldTy != null) {
                        renderTypedNumericInitializer(fv.expr, resolveNumericKind(renderedFieldTy), indent, selfTypeName)
                    } else {
                        renderExpr(fv.expr, indent, selfTypeName)
                    }
                } finally {
                    currentExpectedParseTargetType = prevFieldParseTarget
                    currentCopiedRead = null
                }
            if (valText == "ArrayDeque()" && fieldSynTy != null && renderedFieldTy != null) {
                val parsedFieldTy = renderedFieldTy.asKotlinRenderedType()
                val traitBase = parsedFieldTy?.headPath.orEmpty()
                val traitDecl = lookupDeclaredTraitAst(traitBase)
                val iterSpec = traitDecl?.let { extractIteratorSupertraitSpec(it.supertraits.toList(), null) }
                if (traitDecl != null && iterSpec != null) {
                    val elemTy = parsedFieldTy?.singleTypeArg ?: iterSpec.itemType
                    val methodStubs = mutableListOf<String>()
                    methodStubs += "override fun next(): $elemTy? = null"
                    if (iterSpec.hasDoubleEnded) {
                        methodStubs += "override fun nextBack(): $elemTy? = null"
                    }
                    if (iterSpec.hasExactSize) {
                        val usizeTy = bindOrQualifyResolvedCrossSymbol("${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.Usize")
                        methodStubs += "override fun len(): $usizeTy = $usizeTy.ZERO"
                    }
                    for (tItem in traitDecl.items) {
                        if (traitItemHasDocOnlyCfg(tItem)) continue
                        if (tItem is TraitItem.Fn && tItem.default == null) {
                            val mName = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
                            if (mName == "cloneBox") {
                                methodStubs += "override fun cloneBox(): $renderedFieldTy = this"
                            }
                        }
                    }
                    valText = "object : $renderedFieldTy { ${methodStubs.joinToString("; ")} }"
                }
            }
            valText = coerceRenderedExprToExpectedPointerType(fv.expr, valText, renderedFieldTy, selfTypeName)
            valText = coerceExprViaDerefIfNeeded(fv.expr, valText, renderedFieldTy, selfTypeName)
            val unwrappedFv = unwrapParenOrGroupExpr(fv.expr)
            if (unwrappedFv is Expr.Path && unwrappedFv.qself == null && unwrappedFv.path.segments.len() == 1) {
                val rawIdent =
                    unwrappedFv.path.segments
                        .first()
                        ?.cleanIdent()
                val trimmedVal = valText.trim()
                val isBareLowerIdent =
                    trimmedVal.isNotEmpty() &&
                        trimmedVal[0].isLowerCase() &&
                        trimmedVal.all { it.isLetterOrDigit() || it == '_' } &&
                        trimmedVal !in setOf("true", "false", "null", "this")
                val isKnownLocalOrConst =
                    trimmedVal in currentTypedLocals ||
                        trimmedVal in currentMutableListLocals ||
                        trimmedVal in currentNullableLocals ||
                        (rawIdent != null && rawIdent in inspector.declaredConstNames) ||
                        trimmedVal in inspector.declaredConstNames.values
                val expectsCallableField =
                    renderedFieldTy?.headKotlinTypePath()?.simpleKotlinTypeName()?.endsWith("Callback") == true ||
                        renderedFieldTy?.contains("->") == true
                val isKnownFnRef =
                    (rawIdent != null && rawIdent in inspector.declaredTopLevelFnRawNames) ||
                        trimmedVal in headerContext.crateFnReturnTypes ||
                        (trimmedVal in importedSimpleNameToPkg && rawIdent != null && !scopeBuilder.isImportedModuleInScope(rawIdent))
                if (isBareLowerIdent && !isKnownLocalOrConst && (expectsCallableField || isKnownFnRef)) {
                    valText = "::$trimmedVal"
                }
            }
            "$fieldName = $valText"
        }
    val declaration = transparentDeclaration(ctorBase)
    val layoutArgs =
        if (declaration != null && sourceTransparentField(declaration, ctorPath) != null) {
            renderTransparentFieldLayoutArg(transparentConstructionLayout(declaration, selfTypeName), declaration)
        } else {
            emptyList()
        }
    val constructorArgs = fieldArgs + layoutArgs + constArgumentsOf(expr.path, ctorBase, indent, selfTypeName)
    val restExpr = expr.rest
    return if (restExpr != null) {
        val baseText = renderExpr(restExpr, indent, selfTypeName)
        val orderedFields =
            inspector.structFieldSynTypesByType[ctorBase]
                ?.keys
                ?.toList()
                ?.takeIf { it.isNotEmpty() }
                ?: scopedAbiKeysForRenderedType(ctorPath).firstNotNullOfOrNull { headerContext.crateStructFieldNames[it] }
                ?: headerContext.crateStructFieldNames[ctorBase]
        val overriddenFields =
            fieldArgs
                .mapNotNull { arg ->
                    val eqIdx = arg.indexOf(" = ")
                    if (eqIdx > 0) arg.substring(0, eqIdx).trim() to arg else null
                }.toMap()
        if (orderedFields != null &&
            overriddenFields.size == fieldArgs.size &&
            orderedFields.containsAll(overriddenFields.keys)
        ) {
            val restTmp = "structBase${closureLabelCounter++}"
            val recvAtom = if (isAtomicPostfixReceiver(restExpr, baseText)) baseText else "($baseText)"
            val reconstructArgs = (orderedFields.map { f -> overriddenFields[f] ?: "$f = $restTmp.$f" } + layoutArgs).joinToString(", ")
            "$recvAtom.let { $restTmp -> $ctorPath($reconstructArgs) }"
        } else if (fieldArgs.isEmpty()) {
            baseText
        } else {
            "$baseText.copy(${fieldArgs.joinToString(", ")})"
        }
    } else {
        val typeArgsSuffix =
            if ('<' !in ctorPath) {
                val structItem = sameFileLayoutIndex().structsByKtName[ctorBase]?.singleOrNull()
                val structTypeParams =
                    structItem
                        ?.generics
                        ?.params
                        ?.toList()
                        ?.filterIsInstance<GenericParam.TypeParam>()
                        ?.map { rustTypeIdentToKotlin(it.ident.toString()) }
                        .orEmpty()
                val fieldTypes = inspector.structFieldSynTypesByType[ctorBase]?.values.orEmpty()
                val hasErasedTypeParam =
                    structTypeParams.isNotEmpty() &&
                        structTypeParams.any { tp -> !fieldTypes.any { synTypeReferencesIdentOutsideErased(it, tp) } }
                val isErasedElsewhere = structItem == null && (expressionTypes?.itemOf(expr)?.item as? Item.Struct)?.hasPhantomParameter() == true
                if (hasErasedTypeParam || isErasedElsewhere) {
                    val explicitAngleArgs =
                        (
                            expr.path.segments
                                .last()
                                ?.arguments as? PathArguments.AngleBracketed
                        )?.args
                            ?.toList()
                            ?.mapNotNull { (it as? GenericArgument.TypeArg)?.type?.let { ty -> renderType(ty, selfTypeName) } }
                            .orEmpty()
                    val expectedArgs =
                        (
                            currentExpectedParseTargetType
                                ?: currentEnclosingReturnRenderedType?.takeIf {
                                    callArgumentNestingDepth == 0 ||
                                        it
                                            .removeSuffix("?")
                                            .trim()
                                            .substringBefore('<')
                                            .substringAfterLast('.') == ctorBase
                                }
                        )?.removeSuffix("?")
                            ?.trim()
                            ?.takeIf {
                                it.substringBefore('<').substringAfterLast('.') == ctorBase && it.endsWith(">")
                            }?.let { target ->
                                KotlinTokenWalker
                                    .splitTopLevelCommaList(target.substringAfter('<').dropLast(1))
                                    .map { it.trim() }
                            }.orEmpty()
                    val resolvedArgs =
                        when {
                            isErasedElsewhere || explicitAngleArgs.size == structTypeParams.size -> explicitAngleArgs
                            expectedArgs.size == structTypeParams.size &&
                                expectedArgs.none { it.isEmpty() || it == "*" || it == "Any?" || it == "CVoid" } -> expectedArgs
                            structTypeParams.all { it in activeTypeParamNames } -> structTypeParams
                            else -> emptyList()
                        }
                    if (resolvedArgs.isNotEmpty()) "<${resolvedArgs.joinToString(", ")}>" else ""
                } else {
                    ""
                }
            } else {
                ""
            }
        "$ctorPath$typeArgsSuffix(${constructorArgs.joinToString(", ")})"
    }
}

private fun synTypeReferencesIdentOutsideErased(
    ty: SynType,
    identKt: String,
): Boolean {
    var found = false
    object : Visit() {
        override fun visitType(t: SynType) {
            if (found) return
            when (t) {
                is SynType.Ptr -> return
                is SynType.Path -> {
                    val last =
                        t.path.segments
                            .last()
                            ?.cleanIdent()
                    if (last == "PhantomData" || last == "NonNull") return
                }
                else -> Unit
            }
            super.visitType(t)
        }

        override fun visitPath(p: Path) {
            if (!found && p.segments.toList().any { rustTypeIdentToKotlin(it.cleanIdent()) == identKt }) {
                found = true
            }
            super.visitPath(p)
        }
    }.visitType(ty)
    return found
}

private fun KotlinJ2KEmitter.extractCompactByteHex(
    elems: List<Expr>,
    isSigned: Boolean,
    isUnsigned: Boolean,
): String? {
    val hexChars = "0123456789abcdef"
    val hexBuf = StringBuilder(elems.size * 2)
    for (elem in elems) {
        val u = unwrapParenOrGroupExpr(elem)
        val byteVal: Int =
            when {
                u is Expr.Lit && u.lit is Lit.Byte -> (u.lit as Lit.Byte).value.value().toInt() and 0xFF
                u is Expr.Lit && u.lit is Lit.Int -> {
                    val v = (u.lit as Lit.Int).value.base10Digits().toIntOrNull() ?: return null
                    if (isUnsigned && v in 0..255) {
                        v
                    } else if (isSigned && v in -128..127) {
                        v and 0xFF
                    } else {
                        return null
                    }
                }
                isSigned && u is Expr.Unary && u.op is UnOp.Neg -> {
                    val innerLit = unwrapParenOrGroupExpr(u.expr) as? Expr.Lit ?: return null
                    val intLit = innerLit.lit as? Lit.Int ?: return null
                    val v = -(intLit.value.base10Digits().toIntOrNull() ?: return null)
                    if (v in -128..127) v and 0xFF else return null
                }
                else -> return null
            }
        hexBuf.append(hexChars[(byteVal ushr 4) and 0xF])
        hexBuf.append(hexChars[byteVal and 0xF])
    }
    return hexBuf.toString()
}

private fun compactByteCtorAndConv(targetContainer: String): Pair<String, String>? =
    when (targetContainer) {
        "UByteArray" -> "UByteArray" to "toUByte"
        "ByteArray" -> "ByteArray" to "toByte"
        "List<UByte>" -> "List" to "toUByte"
        "MutableList<UByte>" -> "MutableList" to "toUByte"
        "List<Byte>" -> "List" to "toByte"
        "MutableList<Byte>" -> "MutableList" to "toByte"
        else -> null
    }

private fun KotlinJ2KEmitter.tryRenderCompactByteTableInit(
    elems: List<Expr>,
    targetContainer: String,
    indent: String,
): String? {
    if (elems.size < 128) return null
    val ctorAndConv = compactByteCtorAndConv(targetContainer) ?: return null
    val isSigned = ctorAndConv.second == "toByte"
    val hexAll = extractCompactByteHex(elems, isSigned = isSigned, isUnsigned = !isSigned) ?: return null
    val chunks = hexAll.chunked(128)
    val hexVar = "hex${closureLabelCounter++}"
    val innerIndent = "$indent    "
    val chunkIndent = "$indent        "
    return buildString {
        appendLine("run {")
        appendLine("${innerIndent}val $hexVar =")
        appendLine("${chunkIndent}arrayOf(")
        for (chunk in chunks) {
            appendLine("$chunkIndent    \"$chunk\",")
        }
        appendLine("$chunkIndent).joinToString(\"\")")
        appendLine(
            "${innerIndent}${ctorAndConv.first}($hexVar.length / 2) { i -> (($hexVar[i * 2].digitToInt(16) shl 4) or $hexVar[i * 2 + 1].digitToInt(16)).${ctorAndConv.second}() }",
        )
        append("$indent}")
    }
}

private fun KotlinJ2KEmitter.tryRenderCompact2DByteTableInit(
    rows: List<Expr>,
    isMutableOuter: Boolean,
    innerContainer: String,
    indent: String,
): String? {
    if (rows.isEmpty()) return null
    val ctorAndConv = compactByteCtorAndConv(innerContainer) ?: return null
    val isSigned = ctorAndConv.second == "toByte"
    var totalBytes = 0
    val rowHexes = ArrayList<String>(rows.size)
    for (rowExpr in rows) {
        val rowArr = unwrapParenOrGroupExpr(rowExpr) as? Expr.Array ?: return null
        val rowElems = rowArr.elems.toList()
        if (rowElems.size > 16384) return null
        totalBytes += rowElems.size
        rowHexes += extractCompactByteHex(rowElems, isSigned = isSigned, isUnsigned = !isSigned) ?: return null
    }
    if (totalBytes < 128) return null
    val rowIndent = "$indent    "
    val mutSuffix = if (isMutableOuter) ".toMutableList()" else ""
    return buildString {
        appendLine("arrayOf(")
        for (hex in rowHexes) {
            if (hex.length <= 128) {
                appendLine("$rowIndent\"$hex\",")
            } else {
                appendLine("${rowIndent}arrayOf(")
                for (chunk in hex.chunked(128)) {
                    appendLine("$rowIndent    \"$chunk\",")
                }
                appendLine("$rowIndent).joinToString(\"\"),")
            }
        }
        append(
            "$indent).map { h -> ${ctorAndConv.first}(h.length / 2) { i -> ((h[i * 2].digitToInt(16) shl 4) or h[i * 2 + 1].digitToInt(16)).${ctorAndConv.second}() } }$mutSuffix",
        )
    }
}

internal fun KotlinJ2KEmitter.renderStructPrimitiveArrayFieldInit(
    initExpr: Expr,
    arrayType: String,
    indent: String,
    selfTypeName: String?,
): String {
    val elemKind = primitiveArrayElementNumericKind(arrayType)
    return when (initExpr) {
        is Expr.Array -> {
            tryRenderCompactByteTableInit(initExpr.elems.toList(), arrayType, indent)?.let { return it }
            val fnName =
                if (arrayType in PRIMITIVE_ARRAY_TYPES) {
                    "${arrayType.removeSuffix("Array").lowercase()}ArrayOf"
                } else {
                    "listOf"
                }
            val elems =
                initExpr.elems.toList().joinToString(", ") { elem ->
                    renderTypedNumericInitializer(elem, elemKind, indent, selfTypeName)
                }
            if (fnName == "ulongArrayOf" && initExpr.elems.toList().any { mayComeBoxed(it, selfTypeName) }) {
                renderArraySetByElement(arrayType, initExpr.elems.toList(), elemKind, indent, selfTypeName)
            } else {
                "$fnName($elems)"
            }
        }
        is Expr.Repeat -> {
            val lenText = normalizeArrayLengthToIntExpr(renderTypedNumericInitializer(initExpr.len, NumericKind.I32, indent, selfTypeName), initExpr.len, selfTypeName)
            val rawElem = renderTypedNumericInitializer(initExpr.expr, elemKind, indent, selfTypeName)
            val alreadyElemKind =
                elemKind != null &&
                    (isAlreadyRenderedAsNumericKind(rawElem, elemKind) || inferExprNumericKind(initExpr.expr, selfTypeName) == elemKind)
            val elemText =
                if (alreadyElemKind) {
                    rawElem
                } else {
                    elemKind?.takeIf { it in NARROW_INTEGER_KINDS }?.let { k ->
                        NUMERIC_COERCE_SUFFIX_BY_KIND[k]?.let { s ->
                            if (rawElem.endsWith(".$s")) rawElem else "$rawElem.$s"
                        }
                    } ?: rawElem
                }
            renderRepeatCollectionExpr(
                repExpr = initExpr.expr,
                elemText = elemText,
                lenText = lenText,
                ctorName = arrayType,
            )
        }
        else -> renderExpr(initExpr, indent, selfTypeName)
    }
}

internal fun KotlinJ2KEmitter.renderExprClosure(expr: Expr.Closure, indent: String, selfTypeName: String?): String {
    val hasDirectReturn = exprContainsDirectClosureReturn(expr.body)
    val prevLabel = currentClosureLabel
    val prevLoopBreakLabel = currentLoopBreakLabel
    val prevLabeledLoopValueBreakLabels = currentLabeledLoopValueBreakLabels
    val prevLabeledLoopBreakLabels = currentLabeledLoopBreakLabels
    val prevEnclosingRet = currentEnclosingReturnRenderedType
    val prevEnclosingSynRet = currentEnclosingReturnSynType
    val prevExpectedKind = currentExpectedNumericKind
    val prevExpectedParseTarget = currentExpectedParseTargetType
    val prevTypedLocals = currentTypedLocals
    val prevTupleElemType = currentClosureTupleElemType
    val prevSingleParamType = currentClosureSingleParamType
    val prevClosureInferredParamTypes = currentClosureInferredParamTypes
    val prevClosureExpectedParamTypes = currentClosureExpectedParamTypes
    val prevClosureExpectedReturnType = currentClosureExpectedReturnType
    val prevInLocalInit = inLocalInitializerPosition
    currentClosureTupleElemType = null
    currentClosureSingleParamType = null
    currentClosureInferredParamTypes = emptyMap()
    currentClosureExpectedParamTypes = emptyMap()
    currentClosureExpectedReturnType = null
    currentLoopBreakLabel = null
    currentLabeledLoopValueBreakLabels = emptyMap()
    currentLabeledLoopBreakLabels = emptyMap()
    inLocalInitializerPosition = false
    val assignedLabel =
        if (hasDirectReturn) {
            val idx = closureLabelCounter++
            if (idx == 0) "closure" else "closure$idx"
        } else {
            null
        }
    currentClosureLabel = assignedLabel
    val explicitClosureRet = extractReturnSynType(expr.output)?.let { renderType(it, selfTypeName) }
    val inferredClosureRet = if (hasDirectReturn) expressionTypes?.resultOf(expr)?.let { renderType(it, selfTypeName) } else null
    val fallbackClosureResultRet =
        if (explicitClosureRet == null && prevClosureExpectedReturnType == null && inferredClosureRet == null && hasDirectReturn) {
            inferFallbackClosureResultReturnType(expr.body, selfTypeName)
        } else {
            null
        }
    val effectiveClosureRet = explicitClosureRet ?: prevClosureExpectedReturnType ?: inferredClosureRet ?: fallbackClosureResultRet
    val closureRetKind = effectiveClosureRet?.let(this::resolveNumericKind)
    val prevOuterEnclosingRet = outerEnclosingReturnRenderedType
    outerEnclosingReturnRenderedType = prevEnclosingRet ?: prevOuterEnclosingRet
    currentEnclosingReturnRenderedType = effectiveClosureRet
    currentEnclosingReturnSynType = extractReturnSynType(expr.output)
    currentExpectedNumericKind = null
    scopeBuilder.enterDef()
    return try {
        val hoistedDestructurings = mutableListOf<String>()
        var nestedTupleCounter = 0
        val rawInputCount = expr.inputs.toList().size
        val params =
            expr.inputs.toList().mapIndexedNotNull { idx, pat ->
                val mutIdentPat = unwrapTransparentPat(pat) as? Pat.Ident
                val rawMutIdent =
                    mutIdentPat
                        ?.takeIf { it.mutability != null && it.subpat == null }
                        ?.ident
                        ?.toString()
                        ?.removePrefix("r#")
                        ?.takeIf { it != "_" }
                val renderedParam =
                    if (rawMutIdent != null && exprReassignsIdent(expr.body, rawMutIdent)) {
                        val ktLocal = bindScopedValueIdent(rawMutIdent, mutIdentPat.ident.span(), mutable = true)
                        val initParam = "${ktLocal}Init"
                        hoistedDestructurings += "var $ktLocal = $initParam"
                        initParam
                    } else {
                        renderClosureParam(
                            pat = pat,
                            idx = idx,
                            selfTypeName = selfTypeName,
                            nestedTuple = false,
                            hoistedDestructurings = hoistedDestructurings,
                            allocateTupleTemp = { "tuple${nestedTupleCounter++}" },
                            expectedParamTypes = prevClosureExpectedParamTypes,
                            inferredParamTypes = prevClosureInferredParamTypes,
                        )
                    }.let { if (it.isEmpty() && rawInputCount > 1) "_" else it }
                        .takeIf { it.isNotEmpty() && (it != "_" || rawInputCount > 1) }
                if (prevTupleElemType != null && pat is Pat.Tuple) {
                    val boundNames =
                        pat.elems
                            .toList()
                            .mapNotNull { elemPat ->
                                (elemPat as? Pat.Ident)?.ident?.toString()?.removePrefix("r#")?.takeIf { it != "_" }?.let {
                                    scopeBuilder.resolveLocalKotlinName(it) ?: rustValueIdentToKotlin(it)
                                }
                            }
                    if (boundNames.isNotEmpty()) {
                        currentTypedLocals = currentTypedLocals + boundNames.associateWith { prevTupleElemType }
                    }
                    renderedParam
                } else if (prevSingleParamType != null && expr.inputs.size == 1 && renderedParam != null && ':' !in renderedParam) {
                    val unwrappedParamPat = unwrapTransparentPat(pat)
                    if (unwrappedParamPat is Pat.Tuple) {
                        fun bindClosureTuplePat(p: Pat, ty: String) {
                            when (val up = unwrapTransparentPat(p)) {
                                is Pat.Ident -> {
                                    val raw =
                                        up.ident
                                            .toString()
                                            .removePrefix("r#")
                                            .takeIf { it.isNotEmpty() && it != "_" } ?: return
                                    val kt = scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw)
                                    currentTypedLocals = currentTypedLocals + (kt to ty)
                                    if (ty.endsWith("?")) {
                                        currentNullableLocals = currentNullableLocals + kt
                                    } else {
                                        currentNullableLocals = currentNullableLocals - kt
                                    }
                                }
                                is Pat.Tuple -> {
                                    val elemTypes =
                                        ty
                                            .removeSuffix("?")
                                            .trim()
                                            .asKotlinRenderedType()
                                            ?.takeIf { it.headPath == "Pair" || it.headPath == "Triple" }
                                            ?.typeArgs
                                            ?: return
                                    val elems = up.elems.toList()
                                    for (i in 0 until minOf(elems.size, elemTypes.size)) {
                                        bindClosureTuplePat(elems[i], elemTypes[i].trim())
                                    }
                                }
                                else -> Unit
                            }
                        }
                        bindClosureTuplePat(unwrappedParamPat, prevSingleParamType)
                    } else {
                        currentTypedLocals = currentTypedLocals + (renderedParam to prevSingleParamType)
                        if (prevSingleParamType.endsWith("?")) {
                            currentNullableLocals = currentNullableLocals + renderedParam
                        } else {
                            currentNullableLocals = currentNullableLocals - renderedParam
                        }
                    }
                    renderedParam
                } else {
                    val inferredParamTy =
                        if (renderedParam != null && renderedParam != "_" && ':' !in renderedParam) prevClosureInferredParamTypes[idx] else null
                    val expectedParamTy =
                        if (inferredParamTy == null && renderedParam != null && renderedParam != "_" && ':' !in renderedParam) {
                            prevClosureExpectedParamTypes[idx]
                        } else {
                            null
                        }
                    val trackedParamTy = inferredParamTy ?: expectedParamTy
                    if (trackedParamTy != null) {
                        currentTypedLocals = currentTypedLocals + (renderedParam!! to trackedParamTy)
                        currentNullableLocals =
                            if (trackedParamTy.endsWith("?")) {
                                currentNullableLocals + renderedParam
                            } else {
                                currentNullableLocals - renderedParam
                            }
                    }
                    val canEmitExplicitInferredParamTy =
                        inferredParamTy != null &&
                            run {
                                val typeTokens =
                                    Regex("""\b([A-Z][A-Za-z0-9_]*)\b""")
                                        .findAll(inferredParamTy)
                                        .map { it.groupValues[1] }
                                        .toList()
                                typeTokens.all { tok ->
                                    if (tok.length == 1) {
                                        tok in activeTypeParamNames || tok in inspector.declaredTypeNames || tok in importedSimpleNameToPkg
                                    } else {
                                        val isLocalRawGenericClass =
                                            inspector.attachableGenericsByName[tok]?.kotlinTypeParamNames()?.isNotEmpty() == true
                                        !isLocalRawGenericClass || inferredParamTy.contains("$tok<")
                                    }
                                }
                            }
                    if (canEmitExplicitInferredParamTy) "$renderedParam: $inferredParamTy" else renderedParam
                }
            }
        scopeBuilder.scopeData.mutScope(scopeBuilder.topScopeId()).setParamCount(params.size)
        val body = expr.body
        val innerIndent = "$indent    "
        val bodyText =
            if (body is Expr.BlockExpr) {
                val stmts = body.block.stmts
                val prevBlockStaticConstTypedLocals = currentBlockStaticConstTypedLocals
                val prevActiveLocalBlockItems = activeLocalBlockItems
                val prevFnParamNumericKinds = currentFunctionParamNumericKinds
                val prevFnParamPointerKinds = currentFunctionParamPointerKinds
                val prevBlockUsesStackFrame = currentBlockUsesStackFrame
                val prevBlockStackFrameVar = currentBlockStackFrameVar
                val prevActiveBlockStackFrameVars = activeBlockStackFrameVars
                val closureFrameVar = allocateBlockStackFrameVarName()
                currentBlockUsesStackFrame = false
                currentBlockStackFrameVar = closureFrameVar
                activeBlockStackFrameVars = prevActiveBlockStackFrameVars + closureFrameVar
                val savedClosureLocalFnRaws = mutableListOf<String>()
                val closureLocalBlockItems = mutableListOf<Item>()
                val hoistedClosureStatics = linkedSetOf<Item.Static>()
                for (stmt in stmts) {
                    val stmtItem = (stmt as? Stmt.ItemStmt)?.item ?: continue
                    if (itemHasDocOnlyCfg(stmtItem)) continue
                    closureLocalBlockItems += stmtItem
                    when (stmtItem) {
                        is Item.Fn -> {
                            val cleanRaw = stmtItem.sig.cleanFnName()
                            if (cleanRaw !in inspector.declaredTopLevelFnRawNames) {
                                savedClosureLocalFnRaws += cleanRaw
                                inspector.declaredTopLevelFnRawNames += cleanRaw
                            }
                        }
                        is Item.ForeignMod -> registerForeignParams(stmtItem, selfTypeName)
                        is Item.Const -> {
                            val rawConst = stmtItem.ident.toString().removePrefix("r#")
                            if (rawConst != "_") {
                                val ktConst = rustConstIdentToKotlin(rawConst)
                                val renderedTy = renderType(stmtItem.ty, selfTypeName)
                                if (renderedTy.isNotEmpty()) {
                                    currentTypedLocals = currentTypedLocals + (ktConst to renderedTy)
                                    currentBlockStaticConstTypedLocals = currentBlockStaticConstTypedLocals + (ktConst to renderedTy)
                                }
                            }
                        }
                        else -> {}
                    }
                }
                if (closureLocalBlockItems.isNotEmpty()) {
                    activeLocalBlockItems = prevActiveLocalBlockItems + closureLocalBlockItems
                }
                val closureLocalStatics = closureLocalBlockItems.filterIsInstance<Item.Static>()
                if (closureLocalStatics.isNotEmpty()) {
                    val unhoistable = collectUnhoistableLocalIdents(activeLocalBlockItems).toMutableSet()
                    for (stmtItem in closureLocalStatics) {
                        val rawStatic = stmtItem.ident.toString().removePrefix("r#")
                        if (rawStatic == "_") continue
                        val hoisted = tryHoistLocalStaticItem(stmtItem, unhoistable)
                        if (hoisted != null) {
                            val (hoistedKt, renderedTy) = hoisted
                            hoistedClosureStatics += stmtItem
                            val boundKt = scopeBuilder.bindLocal(rawStatic, hoistedKt, stmtItem.ident.span()).kotlinName
                            currentTypedLocals = currentTypedLocals + (boundKt to renderedTy)
                            currentBlockStaticConstTypedLocals = currentBlockStaticConstTypedLocals + (boundKt to renderedTy)
                        } else {
                            val ktStatic = rustConstIdentToKotlin(rawStatic)
                            unhoistable += ktStatic
                            val renderedTy = renderType(stmtItem.ty, selfTypeName)
                            if (renderedTy.isNotEmpty()) {
                                currentTypedLocals = currentTypedLocals + (ktStatic to renderedTy)
                                currentBlockStaticConstTypedLocals = currentBlockStaticConstTypedLocals + (ktStatic to renderedTy)
                            }
                        }
                    }
                }
                try {
                    if (stmts.isEmpty() && hoistedDestructurings.isEmpty()) {
                        ""
                    } else {
                        val renderedStmts =
                            stmts.mapIndexedNotNull { stmtIdx, stmt ->
                                val itemInStmt = (stmt as? Stmt.ItemStmt)?.item
                                if (itemInStmt is Item.Static && itemInStmt in hoistedClosureStatics) {
                                    return@mapIndexedNotNull null
                                }
                                val isLastValueExpr =
                                    stmtIdx == stmts.lastIndex &&
                                        stmt is Stmt.ExprStmt &&
                                        stmt.semiToken == null &&
                                        !isExplicitControlFlowJump(stmt.expr)
                                currentExpectedNumericKind = if (isLastValueExpr) closureRetKind else null
                                currentExpectedParseTargetType = if (isLastValueExpr) prevExpectedParseTarget else null
                                try {
                                    renderStmt(
                                        stmt = stmt,
                                        indent = innerIndent,
                                        selfTypeName = selfTypeName,
                                        isTailReturn = false,
                                        isLastExecutableStmt = (stmtIdx == stmts.lastIndex),
                                        remainingStmts = stmts.drop(stmtIdx + 1),
                                    )
                                } finally {
                                    currentExpectedNumericKind = null
                                    currentExpectedParseTargetType = null
                                }
                            }
                        val sanitizedStmts =
                            renderedStmts.toMutableList().also { stmtsList ->
                                if (headerContext.isBatchCrateOutput || headerContext.testClassName != null) {
                                    sanitizeBatchBlockLocals(stmtsList)
                                }
                            }
                        val allLines = hoistedDestructurings.map { "$innerIndent$it" } + sanitizedStmts
                        val wrappedLines =
                            if (currentBlockUsesStackFrame && allLines.isNotEmpty()) {
                                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.withStackFrame")
                                listOf("${innerIndent}withStackFrame { $closureFrameVar ->") +
                                    allLines.map { bLine ->
                                        bLine
                                            .split('\n')
                                            .joinToString("\n") { sub -> if (sub.isEmpty()) sub else "    $sub" }
                                    } +
                                    listOf("$innerIndent}")
                            } else {
                                allLines
                            }
                        "\n" + wrappedLines.joinToString("\n") + "\n$indent"
                    }
                } finally {
                    currentBlockUsesStackFrame = prevBlockUsesStackFrame
                    currentBlockStackFrameVar = prevBlockStackFrameVar
                    activeBlockStackFrameVars = prevActiveBlockStackFrameVars
                    inspector.declaredTopLevelFnRawNames.removeAll(savedClosureLocalFnRaws.toSet())
                    currentBlockStaticConstTypedLocals = prevBlockStaticConstTypedLocals
                    activeLocalBlockItems = prevActiveLocalBlockItems
                    currentFunctionParamNumericKinds = prevFnParamNumericKinds
                    currentFunctionParamPointerKinds = prevFnParamPointerKinds
                }
            } else if (hoistedDestructurings.isEmpty() && unwrapParenOrGroupExpr(body).let { it is Expr.Tuple && it.elems.isEmpty() }) {
                // `|_| ()` gives the unit value: an empty lambda body. A written `Unit` there is an unused expression to Kotlin.
                if (params.isEmpty()) "" else " "
            } else {
                val bodyIndent = if (hoistedDestructurings.isEmpty()) indent else innerIndent
                val renderedBody =
                    if (closureRetKind != null) {
                        renderTypedNumericInitializer(body, closureRetKind, bodyIndent, selfTypeName)
                    } else {
                        renderExpr(body, bodyIndent, selfTypeName)
                    }
                if (hoistedDestructurings.isEmpty()) {
                    " $renderedBody "
                } else {
                    val allLines = hoistedDestructurings.map { "$innerIndent$it" } + "$innerIndent$renderedBody"
                    "\n" + allLines.joinToString("\n") + "\n$indent"
                }
            }
        val labelPrefix = assignedLabel?.let { "$it@" }.orEmpty()
        // To Kotlin a lambda whose last statement is a loop gives `Unit`. A function that only returns from within may end in one.
        val toldClosureRet = explicitClosureRet ?: inferredClosureRet
        if (toldClosureRet != null && endsInEndlessLoop(body) && hoistedDestructurings.isEmpty()) {
            "${labelPrefix}fun(${params.joinToString(", ")}): $toldClosureRet {$bodyText}"
        } else if (params.isEmpty()) {
            "$labelPrefix{$bodyText}"
        } else {
            "$labelPrefix{ ${params.joinToString(", ")} ->$bodyText}"
        }
    } finally {
        scopeBuilder.exitDef()
        currentClosureLabel = prevLabel
        currentLoopBreakLabel = prevLoopBreakLabel
        currentLabeledLoopValueBreakLabels = prevLabeledLoopValueBreakLabels
        currentLabeledLoopBreakLabels = prevLabeledLoopBreakLabels
        currentEnclosingReturnRenderedType = prevEnclosingRet
        outerEnclosingReturnRenderedType = prevOuterEnclosingRet
        currentEnclosingReturnSynType = prevEnclosingSynRet
        currentExpectedNumericKind = prevExpectedKind
        currentExpectedParseTargetType = prevExpectedParseTarget
        currentTypedLocals = prevTypedLocals
        currentClosureTupleElemType = prevTupleElemType
        currentClosureSingleParamType = prevSingleParamType
        currentClosureInferredParamTypes = prevClosureInferredParamTypes
        currentClosureExpectedParamTypes = prevClosureExpectedParamTypes
        currentClosureExpectedReturnType = prevClosureExpectedReturnType
        inLocalInitializerPosition = prevInLocalInit
    }
}

private fun KotlinJ2KEmitter.inferFallbackClosureResultReturnType(
    body: Expr,
    selfTypeName: String?,
): String? {
    var okTy: String? = null
    var errTy: String? = null

    fun validTy(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "*", "Nothing") }

    val visitor =
        object : ScopedBlockAstVisitor(skipNestedClosures = true) {
            override fun visitExprReturn(e: Expr.Return) {
                val retExpr = e.expr?.let(::unwrapParenOrGroupExpr) ?: return
                if (retExpr is Expr.Call && retExpr.args.len() == 1) {
                    val lastIdent = (unwrapParenOrGroupExpr(retExpr.func) as? Expr.Path)?.path?.lastIdentText()
                    val arg0 = retExpr.args.toList().first()
                    if (lastIdent == "Ok" && okTy == null) {
                        okTy =
                            validTy(inferExprRenderedType(arg0, selfTypeName))
                                ?: validTy((unwrapParenOrGroupExpr(arg0) as? Expr.Call)?.let { resolvePrimitiveFromBytesSpec(it)?.second })
                                ?: inferExprNumericKind(arg0, selfTypeName)?.let(::numericKindToPureTypeName)
                    } else if (lastIdent == "Err" && errTy == null) {
                        errTy = validTy(inferExprRenderedType(arg0, selfTypeName))
                    }
                }
                super.visitExprReturn(e)
            }

            override fun visitExprTry(e: Expr.Try) {
                if (errTy == null) {
                    val op = unwrapParenOrGroupExpr(e.expr)
                    val opTy =
                        inferExprRenderedType(op, selfTypeName)
                            ?: if (op is Expr.MethodCall && inTraitDefaultMethodBody && selfTypeName != null) {
                                val recvIsSelf = (unwrapParenOrGroupExpr(op.receiver) as? Expr.Path)?.path?.isIdent("self") == true
                                if (recvIsSelf) {
                                    val methodRaw = op.method.cleanIdent()
                                    lookupDeclaredTraitAst(selfTypeName)
                                        ?.items
                                        ?.filterIsInstance<TraitItem.Fn>()
                                        ?.firstOrNull { it.sig.cleanFnName() == methodRaw }
                                        ?.sig
                                        ?.output
                                        ?.let(::extractReturnSynType)
                                        ?.let { renderType(it, selfTypeName) }
                                } else {
                                    null
                                }
                            } else {
                                null
                            }
                    errTy = validTy(resolveEnclosingResultTypeArguments(opTy)?.second)
                }
                super.visitExprTry(e)
            }
        }
    visitor.visitExpr(body)
    val resolvedOk = okTy ?: return null
    val resolvedErr = errTy ?: return null
    return "${sourceResultName()}<$resolvedOk, $resolvedErr>"
}

internal fun KotlinJ2KEmitter.exprContainsDirectClosureReturn(body: Expr): Boolean {
    val visitor =
        object : ScopedPredicateAstVisitor(skipNestedClosures = true) {
            override fun visitExprReturn(e: Expr.Return) = markMatched()

            override fun visitExprTry(e: Expr.Try) = markMatched()

            // A macro's arguments stay tokens until the macro is lowered, and a `?` or `return` written in one
            // leaves the closure exactly as it does outside a macro: `assert_eq!(b'f', input.read_byte()?)`.
            override fun visitMacro(m: Macro) {
                val text = m.tokens.toString()
                if ('?' !in text && "return" !in text) return
                for (argument in RustTokenCursor.splitMacroCommaArgsWithComparisonFallback(m.tokens.clone())) {
                    if (matched || argument.isEmpty()) continue
                    parse2(ExprParse::parse, TokenStream.fromTokenTrees(argument)).getOrNull()?.let(::visitExpr)
                }
            }
        }
    visitor.visitExpr(body)
    return visitor.matched
}

/** Whether the last statement of [body] is a `loop` that nothing breaks out of. */
internal fun endsInEndlessLoop(body: Expr): Boolean {
    val loop = ((body as? Expr.BlockExpr)?.block?.stmts?.lastOrNull() as? Stmt.ExprStmt)?.expr as? Expr.Loop ?: return false
    val visitor =
        object : ScopedPredicateAstVisitor(skipNestedClosures = true) {
            override fun visitExprBreak(e: Expr.Break) = markMatched()
        }
    visitor.visitBlock(loop.body)
    return !visitor.matched
}

internal fun loopHasValueBreak(block: Block, loopLabel: String? = null): Boolean {
    var nestedLoopDepth = 0
    val visitor =
        object : ScopedPredicateAstVisitor(skipNestedClosures = true) {
            override fun visitExprLoop(e: Expr.Loop) {
                if (loopLabel == null) return
                nestedLoopDepth++
                try {
                    super.visitExprLoop(e)
                } finally {
                    nestedLoopDepth--
                }
            }

            override fun visitExprWhile(e: Expr.While) {
                if (loopLabel == null) return
                nestedLoopDepth++
                try {
                    super.visitExprWhile(e)
                } finally {
                    nestedLoopDepth--
                }
            }

            override fun visitExprForLoop(e: Expr.ForLoop) {
                if (loopLabel == null) return
                nestedLoopDepth++
                try {
                    super.visitExprForLoop(e)
                } finally {
                    nestedLoopDepth--
                }
            }

            override fun visitExprBreak(e: Expr.Break) {
                if (e.expr == null) return
                val breakLabel =
                    e.label
                        ?.ident
                        ?.toString()
                        ?.removePrefix("r#")
                if ((nestedLoopDepth == 0 && (breakLabel == null || breakLabel == loopLabel)) ||
                    (nestedLoopDepth > 0 && loopLabel != null && breakLabel == loopLabel)
                ) {
                    markMatched()
                }
            }
        }
    visitor.visitBlock(block)
    return visitor.matched
}

internal fun KotlinJ2KEmitter.renderClosureParam(
    pat: Pat,
    idx: Int,
    selfTypeName: String?,
    nestedTuple: Boolean = false,
    hoistedDestructurings: MutableList<String> = mutableListOf(),
    allocateTupleTemp: () -> String = { "tuple$idx" },
    expectedParamTypes: Map<Int, String> = emptyMap(),
    inferredParamTypes: Map<Int, String> = emptyMap(),
): String =
    when (pat) {
        is Pat.Ident -> {
            val raw = pat.ident.toString().removePrefix("r#")
            if (raw == "_") {
                ""
            } else {
                val assignCount = if (pat.mutability != null) AssignCount.Any else AssignCount.AtMostOnce
                scopeBuilder.bindLocal(raw, rustValueIdentToKotlin(raw), pat.ident.span(), assignCount = assignCount).kotlinName
            }
        }
        is Pat.TypeAscription -> {
            val name = renderClosureParam(pat.pat, idx, selfTypeName, nestedTuple, hoistedDestructurings, allocateTupleTemp)
            val ty =
                if (synTypeContainsInfer(pat.ty)) {
                    expectedParamTypes[idx]
                        ?: inferredParamTypes[idx]
                        ?: currentClosureExpectedParamTypes[idx]
                        ?: currentClosureInferredParamTypes[idx]
                        ?: renderType(pat.ty, selfTypeName)
                } else {
                    renderType(pat.ty, selfTypeName)
                }
            if (name.isEmpty()) "" else "$name: $ty"
        }
        is Pat.Wild -> ""
        is Pat.Tuple -> {
            val childDestructurings = mutableListOf<String>()
            val rawElems =
                pat.elems.toList().mapIndexed { i, p ->
                    renderClosureParam(
                        pat = p,
                        idx = i,
                        selfTypeName = selfTypeName,
                        nestedTuple = true,
                        hoistedDestructurings = childDestructurings,
                        allocateTupleTemp = allocateTupleTemp,
                    )
                }
            val destructuredPattern =
                if (rawElems.size >= 2 && rawElems.any { it.isNotEmpty() && it != "_" }) {
                    "(${rawElems.joinToString(", ") { if (it.isEmpty()) "_" else it }})"
                } else {
                    val inner = rawElems.filter { it.isNotEmpty() && it != "_" }
                    when (inner.size) {
                        0 -> ""
                        1 -> inner[0]
                        else -> "(${inner.joinToString(", ")})"
                    }
                }
            if (nestedTuple && destructuredPattern.startsWith("(")) {
                val tempName = allocateTupleTemp()
                hoistedDestructurings += "val $destructuredPattern = $tempName"
                hoistedDestructurings.addAll(childDestructurings)
                tempName
            } else {
                hoistedDestructurings.addAll(childDestructurings)
                destructuredPattern
            }
        }
        is Pat.Struct -> {
            val paramBaseName = if (nestedTuple) allocateTupleTemp() else "param$idx"
            val boundParam =
                scopeBuilder
                    .bindLocal("_$paramBaseName", paramBaseName, pat.span(), assignCount = AssignCount.AtMostOnce)
                    .kotlinName
            val structTy = renderPathAsType(pat.path, selfTypeName)
            val structSimple = structTy.simpleKotlinTypeName()
            if (structTy.isNotEmpty() && !nestedTuple) {
                currentTypedLocals = currentTypedLocals + (boundParam to structTy)
            }
            for (fp in pat.fields.toList()) {
                val rawMember =
                    when (val m = fp.member) {
                        is Member.Named -> m.ident.toString().removePrefix("r#")
                        is Member.Unnamed -> m.index.toString()
                    }
                val propKt = rustValueIdentToKotlin(rawMember)
                val subPat = unwrapTransparentPat(fp.pat)
                val fieldTy =
                    if (structSimple.isNotEmpty()) {
                        scopedAbiKeysForRenderedType(structSimple)
                            .firstNotNullOfOrNull { headerContext.crateStructFieldTypes["$it.$propKt"] }
                            ?: headerContext.crateStructFieldTypes["$structSimple.$propKt"]
                    } else {
                        null
                    }
                when (subPat) {
                    is Pat.Wild -> Unit
                    is Pat.Ident -> {
                        val rawIdent = subPat.ident.toString().removePrefix("r#")
                        if (rawIdent != "_") {
                            val assignCnt = if (subPat.mutability != null) AssignCount.Any else AssignCount.AtMostOnce
                            val ktLocal =
                                scopeBuilder
                                    .bindLocal(rawIdent, rustValueIdentToKotlin(rawIdent), subPat.ident.span(), assignCount = assignCnt)
                                    .kotlinName
                            if (fieldTy != null) {
                                currentTypedLocals = currentTypedLocals + (ktLocal to fieldTy)
                            }
                            val kw = if (subPat.mutability != null) "var" else "val"
                            hoistedDestructurings += "$kw $ktLocal = $boundParam.$propKt"
                        }
                    }
                    else -> {
                        val subHoisted = mutableListOf<String>()
                        val subTarget =
                            renderClosureParam(
                                pat = fp.pat,
                                idx = idx,
                                selfTypeName = selfTypeName,
                                nestedTuple = true,
                                hoistedDestructurings = subHoisted,
                                allocateTupleTemp = allocateTupleTemp,
                            )
                        if (subTarget.isNotEmpty()) {
                            hoistedDestructurings += "val $subTarget = $boundParam.$propKt"
                            hoistedDestructurings.addAll(subHoisted)
                        }
                    }
                }
            }
            if (nestedTuple) {
                boundParam
            } else if (structTy.isNotEmpty()) {
                "$boundParam: $structTy"
            } else {
                boundParam
            }
        }
        is Pat.Reference -> renderClosureParam(pat.pat, idx, selfTypeName, nestedTuple, hoistedDestructurings, allocateTupleTemp)
        is Pat.TupleStruct -> {
            val held = if (nestedTuple) allocateTupleTemp() else "param$idx"
            val elems = pat.elems.toList()
            elems.forEachIndexed { at, elem ->
                val parts = mutableListOf<String>()
                val name = renderClosureParam(elem, at, selfTypeName, nestedTuple = true, parts, allocateTupleTemp)
                if (name.isNotEmpty()) hoistedDestructurings += "val $name = $held.${if (elems.size == 1) "value" else "field$at"}"
                hoistedDestructurings += parts
            }
            held
        }
        else -> "param$idx"
    }

private class SingleSegmentRawIdentCollector : Visit() {
    private val used = linkedSetOf<String>()

    override fun visitExprPath(e: Expr.Path) {
        val seg = e.unqualifiedPath()?.singleSegment()
        if (seg != null) used += seg.cleanIdent()
        super.visitExprPath(e)
    }

    override fun visitMacro(m: Macro) {
        collectMacroTokens(m.tokens)
        super.visitMacro(m)
    }

    private fun collectMacroTokens(stream: TokenStream) {
        for (tt in stream.clone().toList()) {
            when (tt) {
                is TokenTree.Ident -> used += tt.value.toString().removePrefix("r#")
                is TokenTree.Group -> collectMacroTokens(tt.value.stream())
                is TokenTree.Literal -> collectFormatLiteralCaptures(tt.value.toString())
                else -> {}
            }
        }
    }

    private fun collectFormatLiteralCaptures(rawToken: String) {
        if ('"' !in rawToken || '{' !in rawToken) return
        val content =
            if (rawToken.startsWith('"') && rawToken.endsWith('"') && rawToken.length >= 2) {
                rawToken.substring(1, rawToken.length - 1)
            } else {
                rawToken
            }
        val parser = FormatParser(content)
        while (true) {
            val tok = parser.next().getOrNull() ?: break
            if (tok is FormatToken.Capture) {
                val selector = tok.capture.substringBefore(':').trim()
                val headIdent = selector.substringBefore('.').trim().removePrefix("r#")
                if (headIdent.isNotEmpty() && (headIdent[0] == '_' || headIdent[0].isLetter())) {
                    used += headIdent
                }
            }
        }
    }

    fun collectExpr(expr: Expr): Set<String> {
        visitExpr(expr)
        return used
    }

    fun collectBlock(block: Block): Set<String> {
        visitBlock(block)
        return used
    }
}

internal fun KotlinJ2KEmitter.collectUsedRawIdentsInExpr(expr: Expr): Set<String> =
    SingleSegmentRawIdentCollector().collectExpr(expr)

internal fun KotlinJ2KEmitter.collectUsedRawIdentsInBlock(block: Block): Set<String> =
    SingleSegmentRawIdentCollector().collectBlock(block)

/** True when [member] names a declared field of a crate-local `Ref`/`RefMut` struct, so field access must not deref the guard. */
internal fun KotlinJ2KEmitter.isDeclaredGuardOwnField(
    guardRenderedTy: String?,
    member: Member,
): Boolean {
    val owner = guardRenderedTy?.asKotlinRenderedType()?.simpleName ?: return false
    if (owner !in inspector.declaredTypeNames) return false
    val fieldName = (member as? Member.Named)?.ident?.toString()?.let(::rustFieldIdentToKotlin) ?: return false
    return fieldName in inspector.structFieldNamesByType[owner].orEmpty()
}
