package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.rustkotlin.reused.starlark.AssignCount
import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.RangeLimits
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.UnOp

private val ITER_RECEIVER_METHODS: Set<String> get() = activeRules().words("iterReceiverMethods")
private val POINTER_DISTANCE_SUB_METHODS: Set<String> get() = activeRules().words("pointerDistanceSubMethods")
private val INDEXED_ITER_UNWRAP_METHODS: Set<String> get() = activeRules().words("indexedIterUnwrapMethods")
private val NUMERIC_RECEIVER_KIND_METHODS: Set<String> get() = activeRules().words("numericReceiverKindMethods")
private val U32_SHIFT_OR_EXP_METHODS: Set<String> get() = activeRules().words("u32ShiftOrExpMethods")

private val NON_ASSERTED_OPTION_FIELD_METHODS: Set<String> =
    setOf(
        "is_some",
        "is_none",
        "is_some_and",
        "is_none_or",
        "unwrap",
        "unwrap_unchecked",
        "unwrap_or",
        "unwrap_or_else",
        "unwrap_or_default",
        "expect",
        "map",
        "map_or",
        "map_or_else",
        "and_then",
        "or",
        "or_else",
        "ok_or",
        "ok_or_else",
        "as_ref",
        "as_mut",
        "as_deref",
        "as_deref_mut",
        "take",
        "replace",
        "filter",
        "cloned",
        "copied",
    )

private val DEREF_FORWARDED_SLICE_METHODS: Set<String> =
    setOf(
        "first",
        "last",
        "split_first",
        "split_last",
        "get",
        "get_unchecked",
        "chunks",
        "windows",
        "starts_with",
        "ends_with",
        "contains",
        "as_ptr",
        "as_mut_ptr",
    )

internal fun unwrapTrailingIterReceiver(expr: Expr): Expr {
    var cur = expr
    while (cur is Expr.MethodCall && cur.args.isEmpty() && cur.turbofish == null) {
        val raw = cur.method.toString().removePrefix("r#")
        if (raw == "copied" || raw == "cloned") {
            cur = cur.receiver
        } else {
            break
        }
    }
    val mc = cur as? Expr.MethodCall ?: return expr
    val rawName = mc.method.toString().removePrefix("r#")
    return if (mc.args.isEmpty() && mc.turbofish == null && rawName in ITER_RECEIVER_METHODS) mc.receiver else expr
}

private fun KotlinJ2KEmitter.unwrapIndexedCollectionIterReceiver(
    expr: Expr,
    selfTypeName: String?,
): Expr {
    val unwrapped = unwrapTrailingIterReceiver(expr)
    if (unwrapped === expr) return expr
    val unwrappedTy = inferExprRenderedType(unwrapped, selfTypeName)
    if (hasCrateDeclaredTrait("IntoIterator") && unwrappedTy?.headKotlinTypePath() in activeTypeParamNames) {
        return expr
    }
    val isIndexed =
        inferArrayElementNumericKind(unwrapped, selfTypeName) != null ||
            unwrappedTy?.let { extractIndexedElementRenderedType(it, selfTypeName) } != null ||
            (unwrapped is Expr.Index && unwrapped.index is Expr.Range)
    return if (isIndexed) unwrapped else expr
}

internal fun KotlinJ2KEmitter.unwrapRepeatSourceArg(expr: Expr): Expr? {
    val call = unwrapParenOrGroupExpr(expr) as? Expr.Call ?: return null
    val callee = unwrapParenOrGroupExpr(call.func).unqualifiedPath()?.cleanIdentStrings() ?: return null
    val first = callee.firstOrNull() ?: return null
    val binding = scopeBuilder.resolveModuleBinding(first)
    val path = (binding?.importedPath?.split('.')?.plus(callee.drop(1)) ?: callee).joinToString(".")
    val core = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val std = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
    val isCoreRepeat = path in setOf("core.iter.repeat", "std.iter.repeat", "$core.iter.repeat", "$std.iter.repeat")
    val implicitRepeat =
        binding == null && path == "repeat" &&
            "repeat" !in inspector.declaredTopLevelFnRawNames && scopeBuilder.resolveLocalKotlinName("repeat") == null
    return call.args
        .toList()
        .singleOrNull()
        ?.takeIf { isCoreRepeat || implicitRepeat }
}

private fun KotlinJ2KEmitter.tryRenderRepeatedOwnedStringCollect(expr: Expr.MethodCall, indent: String, selfTypeName: String?): String? {
    if (!expr.args.isEmpty()) return null
    val take = unwrapParenOrGroupExpr(expr.receiver) as? Expr.MethodCall ?: return null
    if (take.method.cleanIdent() != "take") return null
    val count = take.args.toList().singleOrNull() ?: return null
    val elem = unwrapRepeatSourceArg(take.receiver) ?: return null
    val explicitTarget = expr.firstTurbofishTypeArg()?.let { renderType(it, selfTypeName) }
    val target = explicitTarget ?: currentExpectedParseTargetType ?: currentEnclosingReturnRenderedType
    if (!isRenderedRustOwnedString(target)) return null
    val owner = bindOrQualifyResolvedCrossSymbol(headerContext.ownedRustStringPath())
    val element = renderExpr(elem, indent, selfTypeName)
    val text = renderRuntimeRustCharText(elem, element, selfTypeName) ?: "($element).toString()"
    val renderedCount = renderExpr(count, indent, selfTypeName)
    return "$owner.from($text.repeat($renderedCount))"
}

private fun KotlinJ2KEmitter.tryRenderStringPrimitiveParse(
    expr: Expr.MethodCall,
    receiver: String,
    targetTypeName: String?,
    selfTypeName: String?,
): String? {
    if (targetTypeName == null) return null
    val parseRecvTy = (currentTypedLocals[receiver] ?: inferExprRenderedType(expr.receiver, selfTypeName))?.removeSuffix("?")?.trim()
    val parseRecvBase = parseRecvTy?.substringAfterLast('.')?.trim()
    if (parseRecvBase == "ParseStream" || parseRecvBase == "ParseBuffer") return null
    if (isRenderedRustOwnedString(parseRecvTy)) {
        val provider = headerContext.rustIntParseProvider(targetTypeName) ?: return null
        val parser = bindOrQualifyResolvedCrossSymbol(provider)
        return "$parser(${atomicRecvExpr(expr.receiver, receiver)}.asStr(), 10u)"
    }
    val strParseMethod = STR_PRIMITIVE_PARSE_METHODS[targetTypeName] ?: return null
    val isStringLike =
        parseRecvTy == "String" ||
            parseRecvTy == "CharSequence" ||
            refCellGuardPointeeType(parseRecvTy) == "String" ||
            (parseRecvTy == null && inspector.instanceMethodsByType.values.none { "parse" in it } && "parse" !in inspector.declaredTopLevelFnRawNames)
    if (!isStringLike) return null
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    when (targetTypeName) {
        "Usize" -> {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.Usize")
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.toUsize")
        }
        "Isize" -> {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.Isize")
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.toIsize")
        }
    }
    val atom = atomicRecvExpr(expr.receiver, receiver)
    val strTarget = if (refCellGuardPointeeType(parseRecvTy) == "String") "$atom.value" else atom
    val res = sourceResultName()
    val expectedResultTy = currentExpectedParseTargetType ?: currentEnclosingReturnRenderedType
    val expectedErrTy =
        expectedResultTy
            ?.let { rustResultTypeArguments(it)?.second }
            ?.removeSuffix("?")
            ?.trim()
    return if (expectedErrTy == "ParseIntError" || expectedErrTy?.endsWith(".ParseIntError") == true) {
        if (headerContext.packageName != "$coreNs.num.error") {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.num.error.ParseIntError")
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.num.error.IntErrorKind")
        }
        val suffix = buildExplicitResultTypeArgsSuffix(targetTypeName, expectedErrTy)
        "($strTarget.$strParseMethod?.let { $res.Ok$suffix(it) } ?: $res.Err$suffix(ParseIntError(IntErrorKind.InvalidDigit)))"
    } else {
        val suffix = buildExplicitResultTypeArgsSuffix(targetTypeName, "String")
        "($strTarget.$strParseMethod?.let { $res.Ok$suffix(it) } ?: $res.Err$suffix(\"failed to parse $targetTypeName\"))"
    }
}

private fun KotlinJ2KEmitter.tryRenderStringFromStrParse(
    expr: Expr.MethodCall,
    receiver: String,
    targetTypeName: String?,
    selfTypeName: String?,
): String? {
    val cleanTarget = targetTypeName?.removeSuffix("?")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val targetBase = cleanTarget.headKotlinTypePath().simpleKotlinTypeName()
    if (targetBase.isEmpty() ||
        targetBase in STR_PRIMITIVE_PARSE_METHODS ||
        targetBase in activeTypeParamNames ||
        targetBase in KOTLIN_STDLIB_SHADOWED_IMPORTS
    ) {
        return null
    }
    val parseRecvTy = (currentTypedLocals[receiver] ?: inferExprRenderedType(expr.receiver, selfTypeName))?.removeSuffix("?")?.trim()
    val parseRecvBase = parseRecvTy?.substringAfterLast('.')?.trim()
    if (parseRecvBase == "ParseStream" || parseRecvBase == "ParseBuffer") return null
    val isStringLike =
        parseRecvTy == "String" ||
            parseRecvTy == "CharSequence" ||
            isRenderedRustOwnedString(parseRecvTy) ||
            refCellGuardPointeeType(parseRecvTy) == "String" ||
            (parseRecvTy == null && inspector.instanceMethodsByType.values.none { "parse" in it } && "parse" !in inspector.declaredTopLevelFnRawNames)
    if (!isStringLike) return null
    val strTarget =
        when {
            isRenderedRustOwnedString(parseRecvTy) -> "${atomicRecvExpr(expr.receiver, receiver)}.asStr()"
            refCellGuardPointeeType(parseRecvTy) == "String" -> "${atomicRecvExpr(expr.receiver, receiver)}.value"
            else -> receiver
        }
    val hasCompanionFromStr =
        "fromStr" in inspector.companionMethodsByType[targetBase].orEmpty() ||
            headerContext.crateFnReturnTypes.keys.any { it == "$targetBase.fromStr" || it.endsWith(".$targetBase.fromStr") } ||
            headerContext.crateCompanionFnArities.keys.any { it == "$targetBase.fromStr" || it.endsWith(".$targetBase.fromStr") } ||
            headerContext.externalCrateFnReturnTypes.keys.any { it == "$targetBase.fromStr" || it.endsWith(".$targetBase.fromStr") }
    if (hasCompanionFromStr) {
        return "$cleanTarget.fromStr($strTarget)"
    }
    val companionExtKey = "$targetBase.fromStr"
    val extPkg =
        headerContext.externalCompanionExtensionPackages[companionExtKey]?.firstOrNull()
            ?: headerContext.crateCompanionExtensionSubpackages[companionExtKey]?.firstOrNull()?.let { sub ->
                currentNamespacePrefix()?.let { ns -> if (sub.isEmpty()) ns else "$ns.$sub" }
            }
    if (!extPkg.isNullOrEmpty()) {
        registerCompanionExtensionImportIfNeeded(companionExtKey, overloadable = true)
        return "$cleanTarget.fromStr($strTarget)"
    }
    val standaloneFnName = "fromStr$targetBase"
    val standaloneCrateSub = headerContext.crateSymbolSubpackages[standaloneFnName]?.firstOrNull()
    if (standaloneCrateSub != null) {
        val ns = currentNamespacePrefix()
        val fullPkg = if (ns != null) (if (standaloneCrateSub.isEmpty()) ns else "$ns.$standaloneCrateSub") else standaloneCrateSub
        val callee = bindOrQualifyResolvedCrossSymbol(if (fullPkg.isEmpty()) standaloneFnName else "$fullPkg.$standaloneFnName")
        return "$callee($strTarget)"
    }
    val standaloneExtPkg =
        headerContext.externalCrateSymbolPackages.values.firstNotNullOfOrNull { symMap ->
            symMap[standaloneFnName]?.firstOrNull()
        }
    if (standaloneExtPkg != null) {
        val callee = bindOrQualifyResolvedCrossSymbol("$standaloneExtPkg.$standaloneFnName")
        return "$callee($strTarget)"
    }
    return null
}

private fun KotlinJ2KEmitter.tryRenderStringAppendMethod(
    expr: Expr.MethodCall,
    receiver: String,
    arg: String,
    selfTypeName: String?,
): String? {
    val recvTy = (currentTypedLocals[receiver] ?: inferExprRenderedType(expr.receiver, selfTypeName))?.removeSuffix("?")?.trim()
    return when {
        recvTy == "StringBuilder" -> "$receiver.append($arg)"
        recvTy == "String" -> "$receiver += $arg"
        refCellGuardPointeeType(recvTy) == "String" -> "${atomicRecvExpr(expr.receiver, receiver)}.value += $arg"
        else -> null
    }
}

internal fun KotlinJ2KEmitter.isFmtStringBuilderReceiver(
    recvExpr: Expr,
    renderedRecv: String,
    selfTypeName: String?,
): Boolean {
    // A transliterated `core::fmt::Formatter` is a real class with its own `write_str`/`pad`/`write_fmt`.
    val realCoreFormatter = declaredCoreFmtFormatterPath() != null
    fun isStdFmtReceiverType(ty: String?): Boolean {
        val clean = ty?.headKotlinTypePath() ?: return false
        val simple = clean.substringAfterLast('.')
        return clean == "StringBuilder" ||
            simple == "StringBuilder" ||
            ((clean == "Formatter" || clean.endsWith(".fmt.Formatter")) && "Formatter" !in inspector.declaredTypeNames && !realCoreFormatter)
    }
    val explicitLocalTy = if (renderedRecv.isNotEmpty()) currentTypedLocals[renderedRecv]?.removeSuffix("?")?.trim() else null
    val inferred = inferExprRenderedType(recvExpr, selfTypeName)?.removeSuffix("?")?.trim()
    if (isStdFmtReceiverType(explicitLocalTy) || isStdFmtReceiverType(inferred)) return true
    if (explicitLocalTy != null || inferred != null || realCoreFormatter) return false
    return renderedRecv == "f" || renderedRecv == "fmt" || renderedRecv == "formatter"
}

internal fun KotlinJ2KEmitter.isAppendableTypeParamReceiver(
    recvExpr: Expr,
    renderedRecv: String,
    selfTypeName: String?,
): Boolean {
    val explicitLocalTy = if (renderedRecv.isNotEmpty()) currentTypedLocals[renderedRecv]?.removeSuffix("?")?.trim() else null
    val inferred = inferExprRenderedType(recvExpr, selfTypeName)?.removeSuffix("?")?.trim()
    var clean = (explicitLocalTy ?: inferred)?.headKotlinTypePath()
    if (clean == null ||
        (
            clean != "Appendable" &&
                clean !in activeTypeParamNames &&
                clean !in currentTypeParamTraitBounds &&
                clean !in currentTypeParamBoundTraitPaths
        )
    ) {
        val derefTargetArg =
            if (renderedRecv.trim().removeSurrounding("(", ")").endsWith(".deref()")) {
                selfTypeName
                    ?.asKotlinRenderedType()
                    ?.typeArgs
                    ?.singleOrNull()
                    ?.trim()
                    ?.headKotlinTypePath()
            } else {
                null
            }
        if (derefTargetArg != null) clean = derefTargetArg
    }
    clean ?: return false
    if (clean == "Appendable" || "Appendable" in currentTypeParamTraitBounds[clean].orEmpty()) return true
    return currentTypeParamBoundTraitPaths[clean].orEmpty().any { bp ->
        renderType(SynType.Path(null, bp), selfTypeName = clean).headKotlinTypePath() == "Appendable"
    }
}

internal fun KotlinJ2KEmitter.renderExprMethodCall(expr: Expr.MethodCall, indent: String, selfTypeName: String?): String {
    val startedChainWrap =
        if (!inWrappingMethodChain && headerContext.isBatchCrateOutput && countMethodCallChainDepth(expr) >= 4) {
            inWrappingMethodChain = true
            true
        } else {
            false
        }
    return try {
        renderExprMethodCallImpl(expr, indent, selfTypeName)
    } finally {
        if (startedChainWrap) {
            inWrappingMethodChain = false
        }
    }
}

private fun KotlinJ2KEmitter.countMethodCallChainDepth(expr: Expr): Int {
    var depth = 0
    var cur: Expr = expr
    while (true) {
        val unwrapped = unwrapParenOrGroupExpr(cur)
        if (unwrapped is Expr.MethodCall) {
            depth++
            cur = unwrapped.receiver
        } else {
            if (unwrapped is Expr.Call) {
                val callee = unwrapParenOrGroupExpr(unwrapped.func)
                if (callee is Expr.Path && callee.path.segments.len() >= 2) {
                    depth++
                }
            }
            break
        }
    }
    return depth
}

/** The methods of a slice that write to it, or lend it to be written to. */
private val WRITING_SLICE_METHODS =
    setOf(
        "split_at_mut",
        "split_at_mut_checked",
        "split_first_mut",
        "split_last_mut",
        "first_mut",
        "last_mut",
        "iter_mut",
        "chunks_mut",
        "chunks_exact_mut",
        "fill",
        "swap",
        "reverse",
        "rotate_left",
        "rotate_right",
        "sort",
        "sort_by",
        "sort_by_key",
        "sort_unstable",
        "sort_unstable_by",
        "sort_unstable_by_key",
    )

private fun KotlinJ2KEmitter.renderExprMethodCallImpl(expr: Expr.MethodCall, indent: String, selfTypeName: String?): String {
    val rawMethod = expr.method.toString()
    val cleanMethod = rawMethod.removePrefix("r#")
    onRustNumber(expr, selfTypeName)?.let { return renderExprMethodCallImpl(it, indent, selfTypeName) }
    if (cleanMethod == "collect") tryRenderRepeatedOwnedStringCollect(expr, indent, selfTypeName)?.let { return it }
    tryRenderPreReceiverMethodCall(expr, rawMethod, cleanMethod, indent, selfTypeName)?.let { return it }
    renderIteratorCall(expr, indent, selfTypeName)?.let { return it }
    renderBoxedSlice(expr, indent, selfTypeName)?.let { return it }
    renderRangedArrayMethod(expr, indent, selfTypeName)?.let { return it }

    val methodEntryParseTarget = currentExpectedParseTargetType
    val recvExpectedTarget = computeReceiverExpectedParseTarget(cleanMethod, methodEntryParseTarget)
    val effectiveReceiverExpr =
        if (cleanMethod in INDEXED_ITER_UNWRAP_METHODS) {
            unwrapIndexedCollectionIterReceiver(expr.receiver, selfTypeName)
        } else {
            expr.receiver
        }
    val receiver =
        withExpectedTargetAndKind(recvExpectedTarget, currentExpectedNumericKind) {
            if (cleanMethod == "for_each" && expr.turbofish == null && expr.args.len() == 1) {
                ZippedForEachLoopEmitter(this, indent, selfTypeName).tryRender(expr)?.let { return it }
                renderZippedWriteForEach(expr, indent, selfTypeName)?.let { return it }
            }
            if ((cleanMethod == "as_ptr" || cleanMethod == "as_mut_ptr") && expr.args.isEmpty()) {
                val isLocal = sourceArrayLocal(expr.receiver)
                isLocal?.let { (storage, _) ->
                    val extMethod = if (cleanMethod == "as_mut_ptr") "asMutPtr" else "asPtr"
                    recordMemberResolvedCoreExt(extMethod)
                    return "$storage.$extMethod()"
                }
            }
            val writtenPart = if (cleanMethod in WRITING_SLICE_METHODS) renderWrittenPart(effectiveReceiverExpr, indent, selfTypeName) else null
            val value =
                writtenPart
                    ?: renderNarrowedRange(effectiveReceiverExpr, cleanMethod, indent, selfTypeName)
                    ?: renderExpr(effectiveReceiverExpr, indent, selfTypeName)
            val unwrappedRecv = unwrapParenOrGroupExpr(effectiveReceiverExpr)
            val isUnionNullableFieldRecv =
                unwrappedRecv is Expr.Field &&
                    !headerContext.rawAbiMode &&
                    !headerContext.finalClasses &&
                    (inferExprRenderedType(unwrappedRecv.base, selfTypeName)?.headKotlinTypePath() in inspector.unionTypeNames) &&
                    cleanMethod !in NON_ASSERTED_OPTION_FIELD_METHODS &&
                    !value.endsWith("!!")
            when {
                mutableReferencePointeeType(inferExprRenderedType(effectiveReceiverExpr, selfTypeName)) != null -> "($value).read()"
                isUnionNullableFieldRecv ->
                    if (isAtomicPostfixReceiver(effectiveReceiverExpr, value)) "$value!!" else "($value)!!"
                else -> value
            }
        }
    val allMethodArgs =
        expr.args.toList().map { arg ->
            if (cleanMethod == "zip") unwrapIndexedCollectionIterReceiver(arg, selfTypeName) else arg
        }
    val nonUnitArgs = allMethodArgs.filterNot { it is Expr.Tuple && it.elems.isEmpty() }

    val ctx =
        MethodCallLoweringContext(
            emitter = this,
            expr = expr,
            rawMethod = rawMethod,
            cleanMethod = cleanMethod,
            indent = indent,
            selfTypeName = selfTypeName,
            methodEntryParseTarget = methodEntryParseTarget,
            effectiveReceiverExpr = effectiveReceiverExpr,
            initialReceiver = receiver,
            allMethodArgs = allMethodArgs,
            nonUnitArgs = nonUnitArgs,
        )

    if (!headerContext.rawAbiMode) {
        tryEmitNativeSliceOrArrayMethod(ctx)?.let { return it }
    }
    for (rule in RECEIVER_FIRST_METHOD_RULES) {
        rule.tryRender(ctx)?.let { return it }
    }
    ctx.prepareEvaluatedCallArguments()
    ctx.renderWritableSliceMethodCall()?.let { return it }
    for (rule in POST_ARG_METHOD_RULES) {
        rule.tryRender(ctx)?.let { return it }
    }
    return ctx.renderStandardMethodCall()
}

internal fun KotlinJ2KEmitter.resolveBorrowedSliceMethod(rawMethod: String, receiverType: String?): BorrowedSliceMethodSpec? {
    val receiver = receiverType.asKotlinRenderedType() ?: return null
    if (receiver.isNullable || receiver.simpleName !in setOf("List", "SliceRef")) return null
    val element = receiver.typeArgs.singleOrNull()?.trim() ?: return null
    val crateMethods = CrateFnAstRegistry.lookupBorrowedSliceMethods(headerContext.crateFnAstRegistryKey, rawMethod)
    val candidates =
        crateMethods.ifEmpty {
            file.items.filterIsInstance<Item.Impl>().mapNotNull { impl ->
                val elementType = borrowedSliceImplElement(impl) ?: return@mapNotNull null
                val traitDecl =
                    impl.traitPath
                        ?.path
                        ?.lastKotlinTypeName()
                        ?.let { lookupDeclaredTraitAst(it, impl.traitPath?.path) }
                val specPair = borrowedSliceReceiverMethodSpecs(impl, traitDecl)[rawMethod] ?: return@mapNotNull null
                BorrowedSliceMethodSpec(elementType, currentSubpackageString(), specPair.first, specPair.second)
            }
        }
    return candidates.singleOrNull { renderType(it.elementType, selfTypeName = null) == element }
}

private fun MethodCallLoweringContext.renderWritableSliceMethodCall(): String? {
    val sourceReceiver = emitter.unwrapParenOrGroupExpr(effectiveReceiverExpr)
    val valueType = localOrInferredRecvTy ?: return null
    val spec = emitter.resolveBorrowedSliceMethod(rawMethod, valueType) ?: return null
    val namespace = emitter.currentNamespacePrefix()
    if (namespace != null) {
        val methodPackage = if (spec.subpackage.isEmpty()) namespace else "$namespace.${spec.subpackage}"
        CoreIntrinsicLowering.registerCoreImport(emitter, "$methodPackage.$method")
    }
    if (!spec.replacesReceiver) return null
    val property = emitter.renderWritableSlicePlace(sourceReceiver, receiver, valueType, indent, selfTypeName) ?: return null
    return "($property).$method$typeArgs(${renderedValueArgs.joinToString(", ")})"
}

private fun KotlinJ2KEmitter.renderWritableSlicePlace(
    source: Expr,
    value: String,
    valueType: String,
    indent: String,
    selfTypeName: String?,
): String? {
    if (mutablePlaceValueType(inferExprRenderedType(source, selfTypeName)) != null) {
        return renderExpr(source, indent, selfTypeName)
    }
    val identifiers = KotlinTokenWalker(value).collectFilteredIdentifiers().toSet()
    val property = generateSequence("borrowedSlice") { it + "_" }.first { it !in identifiers }
    return when (source) {
        is Expr.Path -> {
            val raw = singlePlainPathCleanIdent(source) ?: return null
            if (scopeBuilder.resolveLocalKotlinName(raw) != value || value == "this") return null
            val replacement = generateSequence("newSlice") { it + "_" }.first { it !in identifiers }
            "(object {\n$indent    var $property: $valueType\n$indent        get() = $value\n$indent        set($replacement) { $value = $replacement }\n$indent})::$property"
        }
        is Expr.Field -> {
            val member = source.member as? Member.Named ?: return null
            val base = renderExpr(source.base, indent, selfTypeName)
            "(${atomicRecvExpr(source.base, base)})::${rustFieldIdentToKotlin(member.ident.toString())}"
        }
        is Expr.Reference, is Expr.Call, is Expr.MethodCall, is Expr.BlockExpr -> "(object { var $property: $valueType = $value })::$property"
        else -> null
    }
}

private fun KotlinJ2KEmitter.tryRenderPreReceiverMethodCall(
    expr: Expr.MethodCall,
    rawMethod: String,
    cleanMethod: String,
    indent: String,
    selfTypeName: String?,
): String? {
    val prevRecvParseTarget = currentExpectedParseTargetType
    if (expr.turbofish == null && expr.args.len() == 1 && cleanMethod in POINTER_DISTANCE_SUB_METHODS) {
        tryRenderManagedSlicePointerDistance(expr.receiver, expr.args.toList().first(), cleanMethod, indent, selfTypeName)
            ?.let { return it }
    }
    conversionCallOf(expr)?.let { conversion ->
        if (conversion === expr) return renderSliceConversion(conversion, indent, selfTypeName)
        if (cleanMethod == "unwrap" && unwrapParenOrGroupExpr(expr.receiver) === conversion) {
            renderUnwrappedSliceConversion(conversion, indent, selfTypeName)?.let { return it }
        }
    }
    unwrapTryIntoUnwrapExpr(expr)?.let { innerTryRecv ->
        val tryIntoTargetTy = (prevRecvParseTarget ?: currentEnclosingReturnRenderedType)?.removeSuffix("?")?.trim()
        if (tryIntoTargetTy != null && tryIntoTargetTy in PRIMITIVE_ARRAY_TYPES) {
            return withExpectedTargetAndKind(null, currentExpectedNumericKind) {
                renderPrimitiveArrayTryIntoConversion(innerTryRecv, tryIntoTargetTy, indent, selfTypeName)
            }
        }
    }
    if (cleanMethod == "copy_from_slice" && expr.args.len() == 1 && expr.turbofish == null) {
        val renderedCopy =
            withExpectedTargetAndKind(null, currentExpectedNumericKind) {
                renderCopyFromSliceCall(expr.receiver, expr.args.toList()[0], indent, selfTypeName)
            }
        if (renderedCopy != null && rawMethod.isNotEmpty()) return renderedCopy
    }
    return null
}

private fun KotlinJ2KEmitter.computeReceiverExpectedParseTarget(
    cleanMethod: String,
    methodEntryParseTarget: String?,
): String? =
    when (cleanMethod) {
        "unwrap", "unwrap_unchecked", "unwrap_or", "unwrap_or_else", "unwrap_or_default", "expect", "ok" -> {
            val outerTarget = methodEntryParseTarget ?: if (callArgumentNestingDepth == 0) currentEnclosingReturnRenderedType else null
            val cleanOuter = outerTarget?.trim()
            if (usesTaggedCoreResult() &&
                !cleanOuter.isNullOrEmpty() &&
                cleanOuter != "Unit" &&
                !cleanOuter.startsWith("${sourceResultName()}<") &&
                !cleanOuter.startsWith("Result<") &&
                !cleanOuter.startsWith("kotlin.Result<")
            ) {
                val okPayload = if (cleanMethod == "ok") cleanOuter.removeSuffix("?").trim() else cleanOuter
                if (okPayload.isNotEmpty() && okPayload != "Any?" && '*' !in okPayload) {
                    "${sourceResultName()}<$okPayload, Any?>"
                } else {
                    outerTarget
                }
            } else {
                outerTarget
            }
        }
        "ok_or", "ok_or_else" -> {
            val outerTarget = methodEntryParseTarget ?: if (callArgumentNestingDepth == 0) currentEnclosingReturnRenderedType else null
            val resultArguments = rustResultTypeArguments(outerTarget)
            if (resultArguments == null && methodEntryParseTarget != null) {
                // Under `?` the target is already the payload: the type the optional value holds.
                methodEntryParseTarget
            } else {
                resultArguments?.first?.takeIf { it.isNotEmpty() && it != "*" && it != "Any?" }
            }
        }
        "map_err", "or_else", "or", "assume_init", "assume_init_read" ->
            methodEntryParseTarget ?: currentEnclosingReturnRenderedType
        "as_ref" ->
            methodEntryParseTarget?.takeIf {
                it.removeSuffix("?").trim() in setOf("List<UByte>", "MutableList<UByte>", "UByteArray")
            }
        "as_ascii" -> "List<UByte>"
        else -> null
    }

private class MethodCallLoweringContext(
    val emitter: KotlinJ2KEmitter,
    val expr: Expr.MethodCall,
    val rawMethod: String,
    val cleanMethod: String,
    val indent: String,
    val selfTypeName: String?,
    val methodEntryParseTarget: String?,
    val effectiveReceiverExpr: Expr,
    initialReceiver: String,
    val allMethodArgs: List<Expr>,
    val nonUnitArgs: List<Expr>,
) {
    private val initialReceiverType: String? =
        (emitter.currentTypedLocals[initialReceiver] ?: emitter.inferExprRenderedType(effectiveReceiverExpr, selfTypeName))?.trim()
    private val mutablePlacePointee = mutablePlaceValueType(initialReceiverType)
    private val initialRecvTyForAsRef = mutablePlacePointee ?: initialReceiverType
    val ownedStringGuardPointee =
        refCellGuardPointeeType(initialRecvTyForAsRef)?.takeIf {
            rawMethod !in setOf("deref", "deref_mut") && emitter.isRenderedRustOwnedString(it)
        }
    private val dereferencedReceiver =
        if (mutablePlacePointee != null) {
            "${emitter.atomicRecvExpr(effectiveReceiverExpr, initialReceiver)}.get()"
        } else {
            initialReceiver
        }
    private val asRefForwardingTargetTy: String? =
        if (rawMethod !in setOf("as_ref", "borrow", "clone", "fmt", "into") &&
            initialRecvTyForAsRef?.endsWith("?") != true
        ) {
            val parsed = initialRecvTyForAsRef?.asKotlinRenderedType()
            if (parsed != null && parsed.simpleName == "AsRef" && parsed.typeArgs.size == 1) {
                parsed.typeArgs[0].trim()
            } else {
                null
            }
        } else {
            null
        }

    var receiver: String =
        when {
            ownedStringGuardPointee != null -> "${emitter.atomicRecvExpr(effectiveReceiverExpr, dereferencedReceiver)}.value"
            asRefForwardingTargetTy != null -> {
                emitter.recordMemberResolvedCoreExt("asRef")
                "${emitter.atomicRecvExpr(effectiveReceiverExpr, dereferencedReceiver)}.asRef()"
            }
            else -> emitter.iteratedRange(effectiveReceiverExpr, initialRecvTyForAsRef, rawMethod, dereferencedReceiver)
        }

    val coreNs: String
        get() = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)

    val recvAtom: String
        get() = emitter.atomicRecvExpr(expr.receiver, receiver)

    val localOrInferredRecvTy: String?
        get() =
            ownedStringGuardPointee
                ?: asRefForwardingTargetTy
                ?: mutablePlacePointee
                ?: (emitter.currentTypedLocals[receiver] ?: emitter.inferExprRenderedType(expr.receiver, selfTypeName))?.removeSuffix("?")?.trim()

    val inferredRecvTy: String?
        get() =
            ownedStringGuardPointee ?: asRefForwardingTargetTy ?: mutablePlacePointee
                ?: emitter.inferExprRenderedType(expr.receiver, selfTypeName)?.removeSuffix("?")?.trim()

    val isDequeIterReceiver: Boolean =
        emitter.isDequeIterFieldExpr(expr.receiver, selfTypeName) ||
            receiver in emitter.currentDequeLocals ||
            receiver.startsWith("ArrayDeque(")

    val isVecReceiver: Boolean =
        emitter.isMutableVecExpr(expr.receiver, receiver, selfTypeName)

    var method: String = ""
    var typeArgs: String = ""
    val macroTypeArgs: MutableList<String> = mutableListOf()
    val explicitMethodConstArgs: MutableList<String> = mutableListOf()
    val methodSubslicePre: MutableList<String> = mutableListOf()
    val methodSubslicePost: MutableList<String> = mutableListOf()
    var usedMethodCallFrameVar: String? = null
    var recvNumericKindForMethod: NumericKind? = null
    var renderedValueArgs: List<String> = emptyList()

    fun registerCoreSubpkgImport(subpkg: String, symbol: String) {
        val pkg = "$coreNs.$subpkg"
        if (emitter.headerContext.packageName != pkg) {
            CoreIntrinsicLowering.registerCoreImport(emitter, "$pkg.$symbol")
        }
    }

    fun refCellInnerType(): String? = refCellGuardPointeeType(localOrInferredRecvTy)

    fun derefRefCellOrAtom(): String = if (refCellInnerType() != null) "$recvAtom.value" else recvAtom

    private fun resolveEscapedDoubleUnderscoreSelfCall(): String {
        val underlyingKt = rustMethodIdentToKotlin(rawMethod.removePrefix("__"))
        val selfKey = selfTypeName?.simpleKotlinTypeName()
        val boundTraits = if (selfKey != null) emitter.currentTypeParamTraitBounds[selfKey].orEmpty() else emptyList()
        for (boundTrait in boundTraits) {
            val impPath = emitter.scopeBuilder.resolveModuleBinding(boundTrait)?.importedPath ?: continue
            if ('.' !in impPath) continue
            val resolvedFull = emitter.resolveKotlinImportPath(impPath.split('.'), null, isSelfImport = false) ?: continue
            val targetPkg = resolvedFull.substringBeforeLast('.', missingDelimiterValue = "")
            if (targetPkg.isNotEmpty() && targetPkg != emitter.headerContext.packageName) {
                val pkgTail = targetPkg.substringAfterLast('.')
                val aliasKt = "$pkgTail${underlyingKt.replaceFirstChar { it.uppercase() }}"
                emitter.aliasedUnderlyingSelfCalls[aliasKt] = "$targetPkg.$underlyingKt"
                return aliasKt
            }
        }
        val aliasKt = "underlying${underlyingKt.replaceFirstChar { it.uppercase() }}"
        emitter.aliasedUnderlyingSelfCalls[aliasKt] = underlyingKt
        return aliasKt
    }

    fun renderOptionEagerEvaluation(
        isEager: Boolean,
        argExpr: Expr,
        argText: String,
        lazyExpr: String,
        defaultTmpPrefix: String = "optDefault",
        someExpr: (String) -> String,
        runtimeIfExpr: (String, String) -> String,
    ): String {
        if (!isEager) return lazyExpr
        if (KotlinTokenWalker(argText.trim()).isSingleSimpleIdentifierOrThis()) return lazyExpr
        if (emitter.isDirectDivergingRenderedExpr(argExpr, argText)) return "run { $receiver; $argText }"
        if (emitter.unwrapUnqualifiedOptionSomeArg(expr.receiver) != null) {
            val recvTmp = "optRecv${emitter.closureLabelCounter++}"
            return "run { val $recvTmp = $receiver; $argText; ${someExpr(recvTmp)} }"
        }
        val idx = emitter.closureLabelCounter++
        val recvTmp = "optRecv$idx"
        val argTmp = "$defaultTmpPrefix$idx"
        return "run { val $recvTmp = $receiver; val $argTmp = $argText; ${runtimeIfExpr(recvTmp, argTmp)} }"
    }

    fun prepareEvaluatedCallArguments() {
        val rawRecvTyForNull =
            (emitter.currentTypedLocals[receiver] ?: emitter.inferExprRenderedType(expr.receiver, selfTypeName))?.trim()
        val isNullableRecvForDisambig =
            !emitter.isKnownTaggedOptionExpr(expr.receiver, receiver, selfTypeName) &&
                taggedOptionPayloadType(rawRecvTyForNull) == null &&
                (
                    rawRecvTyForNull?.endsWith("?") == true ||
                        emitter.isKnownNullableOptionExpr(expr.receiver, receiver, selfTypeName)
                )
        val nullableNonNullType =
            rawRecvTyForNull?.removeSuffix("?")?.trim()?.takeIf { it.isNotEmpty() }
                ?: localOrInferredRecvTy
        val inherentMethod =
            if (!isNullableRecvForDisambig) {
                val ownerType =
                    asRefForwardingTargetTy
                        ?: mutableReferencePointeeType(rawRecvTyForNull)
                        ?: mutablePlaceValueType(rawRecvTyForNull)
                        ?: rawRecvTyForNull
                emitter.resolveLocalInherentMethod(ownerType, rawMethod)
            } else {
                null
            }
        val collidingNullableMethod =
            if (isNullableRecvForDisambig && nullableNonNullType != null) {
                emitter.resolveCollidingNullableStandaloneTraitMethod(nullableNonNullType, rawMethod)
            } else {
                null
            }
        val collidingGenericExtMethod =
            if (collidingNullableMethod == null && !isNullableRecvForDisambig && rawRecvTyForNull != null) {
                emitter.resolveCollidingSameFileGenericExtMethod(rawRecvTyForNull, rawMethod)
            } else {
                null
            }
        val isEscapedDoubleUnderscoreSelfCall =
            collidingNullableMethod == null &&
                collidingGenericExtMethod == null &&
                rawMethod.startsWith("__") &&
                rustMethodIdentToKotlin(rawMethod) == emitter.currentEnclosingFunctionName &&
                !isDequeIterReceiver &&
                inferredRecvTy?.startsWith("ArrayDeque<") != true
        method =
            when {
                inherentMethod != null -> inherentMethod.kotlinName
                collidingNullableMethod != null -> collidingNullableMethod
                collidingGenericExtMethod != null -> collidingGenericExtMethod
                isEscapedDoubleUnderscoreSelfCall -> resolveEscapedDoubleUnderscoreSelfCall()
                cleanMethod == "assume_init" -> "assumeInit"
                cleanMethod == "assume_init_read" -> "assumeInitRead"
                (cleanMethod == "as_ptr" || cleanMethod == "as_mut_ptr") &&
                    (
                        receiver.startsWith("MaybeUninit.") ||
                            unwrapMaybeUninitRenderedInner(emitter.inferExprRenderedType(effectiveReceiverExpr, selfTypeName)) != null
                    ) -> if (cleanMethod == "as_mut_ptr") "asMutPtr" else "asPtr"
                cleanMethod == "as_mut_ptr" && isNonNullReceiver() -> "asPtr"
                else -> rustMethodIdentToKotlin(rawMethod)
            }
        typeArgs =
            expr.turbofish
                ?.let { tf ->
                    val renderedArgs = mutableListOf<String>()
                    for (ga in tf.args.toList()) {
                        when (ga) {
                            is GenericArgument.ConstArg -> explicitMethodConstArgs += emitter.renderConstArgument(ga.expr, indent, selfTypeName)
                            is GenericArgument.TypeArg -> {
                                emitter.runtimeConstTypeArgument(ga)?.let { explicitMethodConstArgs += it }
                                val unwrappedMacro = unwrapSynType(ga.type) as? SynType.Macro
                                if (unwrappedMacro != null) {
                                    val renderedMac = emitter.renderMacroInvocationAsStmtOrExpr(unwrappedMacro.mac, indent, selfTypeName)
                                    macroTypeArgs +=
                                        if (rawMethod == "parse" && nonUnitArgs.isEmpty() && renderedMac.endsWith(".default()")) {
                                            "${renderedMac.removeSuffix(".default()")}::parse"
                                        } else {
                                            renderedMac
                                        }
                                } else {
                                    emitter.renderGenericArgument(ga, selfTypeName)?.let { renderedArgs += it }
                                }
                            }
                            else -> emitter.renderGenericArgument(ga, selfTypeName)?.let { renderedArgs += it }
                        }
                    }
                    if (renderedArgs.isNotEmpty()) "<${renderedArgs.joinToString(", ")}>" else ""
                }.orEmpty()
        val savedKind = emitter.currentExpectedNumericKind
        val savedTupleElemType = emitter.currentClosureTupleElemType
        val savedSingleParamType = emitter.currentClosureSingleParamType
        val zipElemType =
            if ((cleanMethod == "all" || cleanMethod == "any") &&
                effectiveReceiverExpr is Expr.MethodCall &&
                effectiveReceiverExpr.method.toString().removePrefix("r#") == "zip"
            ) {
                val zipBase = unwrapTrailingIterReceiver(effectiveReceiverExpr.receiver)
                emitter.inferExprRenderedType(zipBase, selfTypeName)?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }
            } else {
                null
            }
        val iterSingleElemType =
            if (zipElemType == null && !emitter.isKnownTaggedOptionExpr(effectiveReceiverExpr, receiver, selfTypeName)) {
                when {
                    !emitter.isKnownNullableOptionExpr(effectiveReceiverExpr, receiver, selfTypeName) &&
                        cleanMethod in setOf("filter", "map", "flat_map", "filter_map", "find", "find_map", "any", "all", "for_each", "inspect", "position", "rposition", "take_while", "skip_while", "partition") ->
                        emitter.inferExprRenderedType(effectiveReceiverExpr, selfTypeName)?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }
                    emitter.isKnownNullableOptionExpr(effectiveReceiverExpr, receiver, selfTypeName) &&
                        cleanMethod in setOf("filter", "map", "and_then", "map_or", "map_or_else", "is_some_and", "is_none_or") ->
                        emitter
                            .inferExprRenderedType(effectiveReceiverExpr, selfTypeName)
                            ?.trim()
                            ?.takeIf { it.endsWith("?") }
                            ?.removeSuffix("?")
                            ?.trim()
                    else -> null
                }
            } else {
                null
            }
        recvNumericKindForMethod =
            if (typeArgs.isEmpty() && rawMethod in NUMERIC_RECEIVER_KIND_METHODS) {
                emitter.inferExprNumericKind(expr.receiver, selfTypeName)
            } else {
                null
            }
        if (rawMethod == "clamp" && recvNumericKindForMethod?.isIntegerNumericKind() == true) {
            CoreIntrinsicLowering.registerCoreImport(emitter, "${CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)}.cmp.clamp")
        }
        emitter.currentExpectedNumericKind =
            when {
                rawMethod == "to_digit" -> NumericKind.U32
                recvNumericKindForMethod == null -> null
                rawMethod in U32_SHIFT_OR_EXP_METHODS -> NumericKind.U32
                rawMethod == "powi" -> NumericKind.I32
                else -> recvNumericKindForMethod
            }
        emitter.currentExpectedParseTargetType =
            if (cleanMethod == "and_then" || cleanMethod == "or_else") {
                methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType
            } else {
                null
            }
        emitter.currentClosureTupleElemType = zipElemType
        emitter.currentClosureSingleParamType = iterSingleElemType
        val recvOwnerSimple = inferredRecvTy?.simpleKotlinTypeName()
        if (typeArgs.isNotEmpty() && expr.turbofish != null && method.isNotEmpty()) {
            val isCrateTopLevelExtensionMethod =
                (recvOwnerSimple != null && "$recvOwnerSimple.$method" in emitter.headerContext.crateInstanceMethodKeys) ||
                    (
                        recvOwnerSimple != null &&
                            emitter.resolveTypeAliasOwnerName(recvOwnerSimple).let { resolved ->
                                resolved != recvOwnerSimple && "$resolved.$method" in emitter.headerContext.crateInstanceMethodKeys
                            }
                    ) ||
                    (recvOwnerSimple == null && emitter.headerContext.crateInstanceMethodKeys.any { it.endsWith(".$method") })
            if (isCrateTopLevelExtensionMethod) {
                val tfTypeCount =
                    expr.turbofish!!
                        .args
                        .toList()
                        .count { it is GenericArgument.TypeArg }
                val ownerKey = recvOwnerSimple?.let(emitter::resolveTypeAliasOwnerName) ?: recvOwnerSimple
                val uniqueCrateExtOwner =
                    if (ownerKey == null) {
                        emitter.headerContext.crateInstanceMethodKeys
                            .filter { it.endsWith(".$method") }
                            .map { it.substringBeforeLast('.').substringAfterLast('.') }
                            .distinct()
                            .singleOrNull()
                    } else {
                        null
                    }
                val lookupOwner = ownerKey ?: uniqueCrateExtOwner
                val crateSig =
                    if (lookupOwner != null) {
                        CrateFnAstRegistry.lookupMethod(emitter.headerContext.crateFnAstRegistryKey, lookupOwner, rawMethod)
                            ?: CrateFnAstRegistry.lookupMethod(emitter.headerContext.crateFnAstRegistryKey, lookupOwner, method)
                    } else {
                        null
                    }
                val implTpCount = crateSig?.third?.params?.count { it is GenericParam.TypeParam } ?: 0
                val fnTpCount =
                    crateSig
                        ?.first
                        ?.generics
                        ?.params
                        ?.count { it is GenericParam.TypeParam } ?: 0
                if (allMethodArgs.isNotEmpty() && implTpCount > 0 && tfTypeCount > 0 && tfTypeCount <= fnTpCount && tfTypeCount < implTpCount + fnTpCount) {
                    typeArgs = ""
                }
            }
        }
        val rawHashZeroArgDerefGuard =
            rawMethod == "hash" &&
                allMethodArgs.isEmpty() &&
                recvOwnerSimple != null &&
                recvOwnerSimple in emitter.headerContext.crateDerefTargetSpecs
        val recvOwnerHead =
            localOrInferredRecvTy
                ?.removeSuffix("?")
                ?.trim()
                ?.headKotlinTypePath()
                ?.takeIf { it.isNotEmpty() }
        if (recvOwnerSimple != null) emitter.importArchitectureMethod(recvOwnerSimple, rawMethod)
        if (recvOwnerSimple != null && method.isNotEmpty() && !rawHashZeroArgDerefGuard) {
            var matchedCompanionExt = emitter.registerCompanionExtensionImportIfNeeded("${recvOwnerHead ?: recvOwnerSimple}.$method")
            if (!matchedCompanionExt && recvOwnerSimple in emitter.activeTypeParamNames) {
                for (boundTrait in emitter.currentTypeParamTraitBounds[recvOwnerSimple].orEmpty()) {
                    if (emitter.registerCompanionExtensionImportIfNeeded("$boundTrait.$method")) {
                        matchedCompanionExt = true
                        break
                    }
                }
            }
            if (!matchedCompanionExt) {
                val resolvedOwner = emitter.resolveTypeAliasOwnerName(recvOwnerSimple)
                val hasDirectMember =
                    method in emitter.inspector.instanceMethodsByType[recvOwnerSimple].orEmpty() ||
                        method in emitter.inspector.instanceMethodsByType[resolvedOwner].orEmpty() ||
                        emitter.scopedAbiKeysForRenderedType(recvOwnerSimple).any { "$it.$method" in emitter.headerContext.crateInstanceMethodKeys } ||
                        emitter.scopedAbiKeysForRenderedType(resolvedOwner).any { "$it.$method" in emitter.headerContext.crateInstanceMethodKeys }
                if (!hasDirectMember) {
                    emitter.registerUniqueCrateExtensionImportIfNeeded(method, allMethodArgs.size, recvOwnerSimple)
                }
            }
        } else if (recvOwnerSimple == null && method.isNotEmpty()) {
            emitter.registerUniqueCrateExtensionImportIfNeeded(method, allMethodArgs.size, null)
        }
        val methodLookupKeys: List<String> =
            if (recvOwnerSimple != null && method.isNotEmpty()) {
                (
                    emitter.scopedAbiKeysForRenderedType(recvOwnerSimple).map { "$it.$method" } +
                        listOf("$recvOwnerSimple.$method")
                ).distinct()
            } else {
                emptyList()
            }
        val methodSig: Signature? =
            inherentMethod?.signature
                ?: if (methodLookupKeys.isNotEmpty()) {
                    emitter.resolveMethodSignatureForOwner(recvOwnerSimple!!, method)?.second
                } else {
                    null
                }
                ?: recvOwnerSimple
                    ?.takeIf { it in emitter.activeTypeParamNames }
                    ?.let { tp ->
                        emitter.currentTypeParamTraitBounds[tp].orEmpty().firstNotNullOfOrNull { tr ->
                            emitter
                                .lookupDeclaredTraitAst(tr)
                                ?.items
                                ?.filterIsInstance<TraitItem.Fn>()
                                ?.firstOrNull { !traitItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() && it.sig.cleanFnName() == rawMethod }
                                ?.sig
                        }
                    }
                ?: emitter.currentEnclosingTraitDecl
                    ?.takeIf { receiver == "this" || recvOwnerSimple == emitter.currentTraitSelfTypeParam }
                    ?.items
                    ?.filterIsInstance<TraitItem.Fn>()
                    ?.firstOrNull { !traitItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() && it.sig.cleanFnName() == rawMethod }
                    ?.sig
                ?: emitter.sameFileUniqueMethodSignature(rawMethod, allMethodArgs.size)
                ?: emitter.resolveBorrowedSliceMethod(rawMethod, inferredRecvTy)?.sig
        val methodTypedInputs: List<FnArg.Typed>? =
            methodSig
                ?.inputs
                ?.toList()
                ?.filterIsInstance<FnArg.Typed>()
                ?.takeIf { it.size == allMethodArgs.size }
        val methodParamPtrKinds: List<String>? =
            if (methodLookupKeys.isNotEmpty()) {
                val arity = allMethodArgs.size
                methodLookupKeys
                    .firstNotNullOfOrNull { k ->
                        emitter.currentFunctionParamPointerKinds["$k#$arity"]
                            ?: emitter.currentFunctionParamPointerKinds[k]?.takeIf { it.size == arity }
                    }?.takeIf { list -> list.any(String::isNotEmpty) }
                    ?: methodTypedInputs
                        ?.map { input ->
                            when (val u = unwrapSynType(input.patType.ty)) {
                                is SynType.Ptr -> if (u.mutability is PointerMutability.Mut) "MUT_PTR" else "CONST_PTR"
                                else -> ""
                            }
                        }?.takeIf { list -> list.any(String::isNotEmpty) }
                    ?: emitter.resolveTraitBoundMethodParamPointerKinds(recvOwnerSimple!!, rawMethod, arity)
            } else {
                null
            }
        val rawMethodParamSimpleTypes: List<String>? =
            if (methodLookupKeys.isNotEmpty()) {
                val arity = allMethodArgs.size
                methodLookupKeys.firstNotNullOfOrNull { k ->
                    emitter.headerContext.crateFnParamSimpleTypes["$k#$arity"]
                        ?: emitter.headerContext.crateFnParamSimpleTypes[k]?.takeIf { it.size == arity }
                        ?: emitter.headerContext.externalCrateFnParamSimpleTypes["$k#$arity"]
                        ?: emitter.headerContext.externalCrateFnParamSimpleTypes[k]?.takeIf { it.size == arity }
                } ?: recvOwnerSimple
                    ?.takeIf { it in emitter.activeTypeParamNames }
                    ?.let { tp ->
                        emitter.currentTypeParamTraitBounds[tp].orEmpty().firstNotNullOfOrNull { tr ->
                            val trKey = "$tr.$method"
                            emitter.headerContext.crateFnParamSimpleTypes["$trKey#$arity"]
                                ?: emitter.headerContext.crateFnParamSimpleTypes[trKey]?.takeIf { it.size == arity }
                                ?: emitter.headerContext.externalCrateFnParamSimpleTypes["$trKey#$arity"]
                                ?: emitter.headerContext.externalCrateFnParamSimpleTypes[trKey]?.takeIf { it.size == arity }
                        }
                    } ?: methodTypedInputs?.map { input ->
                    emitter.renderType(input.patType.ty, selfTypeName).trim()
                }
            } else {
                methodTypedInputs?.map { input ->
                    emitter.renderType(input.patType.ty, selfTypeName).trim()
                }
            }
        val methodParamSimpleTypes: List<String>? =
            if (rawMethodParamSimpleTypes != null && methodTypedInputs != null && rawMethodParamSimpleTypes.size == methodTypedInputs.size) {
                rawMethodParamSimpleTypes.mapIndexed { idx, scanned ->
                    if (scanned.startsWith("List<")) {
                        val exact = emitter.renderType(methodTypedInputs[idx].patType.ty, selfTypeName).trim()
                        if (exact.startsWith("MutableList<")) exact else scanned
                    } else {
                        scanned
                    }
                }
            } else {
                rawMethodParamSimpleTypes
            }
        val prevWrappingMethodChain = emitter.inWrappingMethodChain
        emitter.inWrappingMethodChain = false
        val reservedMethodCallFrameVar = emitter.allocateCallStackFrameVarName()
        val prevActiveCallStackFrameVars = emitter.activeCallStackFrameVars
        emitter.activeCallStackFrameVars = prevActiveCallStackFrameVars + reservedMethodCallFrameVar
        val allowMethodConstArrayPtr =
            !emitter.shouldSkipConstArrayPtrStackWrapping(expr, cleanMethod.replace('_', ' ').let { rustMethodIdentToKotlin(cleanMethod) }, selfTypeName) &&
                !emitter.shouldSkipConstArrayPtrStackWrapping(expr, method, selfTypeName)
        renderedValueArgs =
            try {
                val hasSourceResultCallback =
                    allMethodArgs.size == 1 && !emitter.hasDeclaredResultEnum() &&
                        rustResultOkPayloadType(rawRecvTyForNull) != null
                val sourceResultPayloads =
                    if (hasSourceResultCallback) {
                        emitter.resolveEnclosingResultTypeArguments(rawRecvTyForNull)
                    } else {
                        null
                    }
                val resultCallbackParam =
                    when (cleanMethod) {
                        "map", "and_then" -> sourceResultPayloads?.first
                        "map_err", "or_else", "unwrap_or_else" -> sourceResultPayloads?.second
                        else -> null
                    }?.takeIf { isUsableExplicitResultTypeArg(it) }
                val resultCallbackReturn =
                    if (hasSourceResultCallback && cleanMethod in setOf("map", "map_err")) {
                        if (cleanMethod == "map") {
                            rustResultOkPayloadType(methodEntryParseTarget)
                        } else {
                            emitter.resolveEnclosingResultTypeArguments(methodEntryParseTarget)?.second
                        }
                    } else {
                        null
                    }
                allMethodArgs.mapIndexed { argIdx, argExpr ->
                    if (resultCallbackReturn != null) {
                        emitter.renderSelfReturningTraitFunctionReference(argExpr, resultCallbackReturn)?.let { return@mapIndexed it }
                    }
                    val expectedMutRefParamTy =
                        methodTypedInputs?.getOrNull(argIdx)?.let { emitter.renderType(it.patType.ty, selfTypeName).trim() }
                            ?: methodParamSimpleTypes?.getOrNull(argIdx)
                    val subsliceSpec =
                        emitter.tryExtractMutableArraySubsliceArg(
                            argExpr = argExpr,
                            argIndex = argIdx,
                            expectMutableList = {
                                emitter.methodExpectsMutableListSliceParam(recvOwnerSimple, method, argIdx) ||
                                    expectedMutRefParamTy?.startsWith("MutableList<") == true
                            },
                            indent = indent,
                            selfTypeName = selfTypeName,
                            acquireCallFrameVar = {
                                usedMethodCallFrameVar = reservedMethodCallFrameVar
                                reservedMethodCallFrameVar
                            },
                            allowConstArrayPtr = allowMethodConstArrayPtr,
                        )
                            ?: emitter.tryExtractMutableSliceAsArrayArg(
                                argExpr = argExpr,
                                argIndex = argIdx,
                                parameterType =
                                    methodTypedInputs?.getOrNull(argIdx)?.patType?.ty
                                        ?: emitter.expressionTypes?.expectedOf(argExpr),
                                indent = indent,
                                selfTypeName = selfTypeName,
                            )
                            ?: emitter.tryExtractMutableReferenceWritebackArg(
                                argExpr = argExpr,
                                argIndex = argIdx,
                                expectedParamRenderedType = expectedMutRefParamTy,
                                indent = indent,
                                selfTypeName = selfTypeName,
                            )
                    if (subsliceSpec != null) {
                        methodSubslicePre += subsliceSpec.first
                        methodSubslicePost += subsliceSpec.third
                        subsliceSpec.second
                    } else {
                        val atomicOwner =
                            recvOwnerSimple
                                ?: if (rawMethod in ATOMIC_SINGLE_VALUE_METHODS || rawMethod.startsWith("compare_exchange")) {
                                    emitter.inferredRenderedType(expr.receiver, selfTypeName)?.simpleKotlinTypeName()
                                } else {
                                    null
                                }
                        val atomicArgKind = atomicOwner?.let(::atomicOwnerValueNumericKind)
                        val expectsAtomicArg =
                            atomicArgKind != null &&
                                (
                                    (rawMethod in ATOMIC_SINGLE_VALUE_METHODS && argIdx == 0) ||
                                        ((rawMethod == "compare_exchange" || rawMethod == "compare_exchange_weak") && argIdx in 0..1)
                                )
                        val closureExpectation =
                            if (!expectsAtomicArg && emitter.unwrapParenOrGroupExpr(argExpr) is Expr.Closure) {
                                when {
                                    resultCallbackParam != null -> mapOf(0 to resultCallbackParam) to resultCallbackReturn
                                    methodSig != null -> {
                                        val recvTypeArgSubst =
                                            buildMap {
                                                val parsedRecv = inferredRecvTy?.asKotlinRenderedType()
                                                if (parsedRecv != null && parsedRecv.typeArgs.isNotEmpty() && recvOwnerSimple != null) {
                                                    val implGen =
                                                        emitter.sameFileUniqueImplMethod(recvOwnerSimple, rawMethod)?.second
                                                            ?: CrateFnAstRegistry
                                                                .lookupMethod(emitter.headerContext.crateFnAstRegistryKey, recvOwnerSimple, rawMethod)
                                                                ?.third
                                                    val formalTps =
                                                        implGen
                                                            ?.params
                                                            ?.toList()
                                                            .orEmpty()
                                                            .filterIsInstance<GenericParam.TypeParam>()
                                                            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                                                    if (formalTps.size == parsedRecv.typeArgs.size) {
                                                        for ((formal, actual) in formalTps.zip(parsedRecv.typeArgs)) {
                                                            val cleanActual = actual.trim()
                                                            if (formal != cleanActual && cleanActual.isNotEmpty() && cleanActual != "*") {
                                                                put(formal, cleanActual)
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        emitter.extractClosureExpectedParamAndReturnTypes(
                                            methodSig,
                                            argIdx,
                                            recvOwnerSimple ?: selfTypeName,
                                            callExpectedResultTy = methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType,
                                            explicitTypeSubstitutions = recvTypeArgSubst,
                                        )
                                    }
                                    rawMethod in setOf("map", "filter", "filter_map", "flat_map", "for_each", "any", "all", "find", "position") &&
                                        allMethodArgs.size == 1 &&
                                        argIdx == 0 &&
                                        inferredRecvTy != null -> {
                                        val elemTy = inferredRecvTy?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }?.trim()
                                        if (!elemTy.isNullOrEmpty() && elemTy !in setOf("Any", "Any?", "*")) {
                                            mapOf(0 to elemTy) to null
                                        } else {
                                            null
                                        }
                                    }
                                    rawMethod in setOf("fold", "rfold") &&
                                        allMethodArgs.size == 2 &&
                                        argIdx == 1 &&
                                        inferredRecvTy != null -> {
                                        val elemTy = inferredRecvTy?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }?.trim()
                                        val accTy =
                                            emitter
                                                .inferExprRenderedType(allMethodArgs[0], selfTypeName)
                                                ?.removeSuffix("?")
                                                ?.trim()
                                                ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "*") }
                                        val paramMap =
                                            buildMap {
                                                if (accTy != null) put(0, accTy)
                                                if (!elemTy.isNullOrEmpty() && elemTy !in setOf("Any", "Any?", "*")) put(1, elemTy)
                                            }
                                        if (paramMap.isNotEmpty()) paramMap to accTy else null
                                    }
                                    else -> null
                                }
                            } else {
                                null
                            }
                        val sigPtrKind = methodParamPtrKinds?.getOrNull(argIdx)?.takeIf { it.isNotEmpty() }
                        val sigSimpleTy = methodParamSimpleTypes?.getOrNull(argIdx)?.takeIf { it.isNotEmpty() }
                        val unwrappedSomeArg = emitter.unwrapUnqualifiedOptionSomeArg(argExpr)
                        val litCandidate = unwrappedSomeArg ?: argExpr
                        val isLiteralArg =
                            emitter.unwrapParenOrGroupExpr(litCandidate).let { u ->
                                u is Expr.Lit || (u is Expr.Unary && u.op is UnOp.Neg && emitter.unwrapParenOrGroupExpr(u.expr) is Expr.Lit)
                            }
                        val canCoerceNumericArg = methodTypedInputs != null || isLiteralArg
                        val argNumericKind =
                            if (canCoerceNumericArg &&
                                emitter.currentExpectedNumericKind == null &&
                                rawMethod !in setOf("from", "try_from", "into", "try_into", "eq", "ne", "cmp", "partial_cmp")
                            ) {
                                if (unwrappedSomeArg != null && sigSimpleTy?.endsWith("?") == true) {
                                    emitter.resolveNumericKind(sigSimpleTy.removeSuffix("?").trim())
                                } else {
                                    sigSimpleTy?.let(emitter::resolveNumericKind)
                                        ?: if (rawMethod in setOf("fold", "rfold") && argIdx == 0 && isLiteralArg) {
                                            emitter.currentEnclosingReturnRenderedType
                                                ?.removeSuffix("?")
                                                ?.trim()
                                                ?.let(emitter::resolveNumericKind)
                                        } else if (rawMethod in PRIMITIVE_BINARY_OP_ARG_METHODS && argIdx == 0 && allMethodArgs.size == 1) {
                                            inferredRecvTy
                                                ?.removeSuffix("?")
                                                ?.trim()
                                                ?.let(emitter::resolveNumericKind)
                                                ?: emitter.inferExprNumericKind(effectiveReceiverExpr, selfTypeName)
                                        } else {
                                            null
                                        }
                                }
                            } else {
                                null
                            }
                        val rangeBoundsElemTy =
                            if (emitter.unwrapParenOrGroupExpr(argExpr) is Expr.Range) {
                                when {
                                    methodSig != null && sigSimpleTy != null ->
                                        sigSimpleTy
                                            .asKotlinRenderedType()
                                            ?.takeIf { it.simpleName == "RangeBounds" }
                                            ?.typeArgs
                                            ?.singleOrNull()
                                            ?.trim()
                                            ?: emitter
                                                .collectBoundsForNamedGenericParam(methodSig.generics, sigSimpleTy, recvOwnerSimple ?: selfTypeName)
                                                .filterIsInstance<TypeParamBound.Trait>()
                                                .firstOrNull { it.path.lastKotlinTypeName() == "RangeBounds" }
                                                ?.path
                                                ?.segments
                                                ?.last()
                                                ?.arguments
                                                ?.let { it as? PathArguments.AngleBracketed }
                                                ?.args
                                                ?.toList()
                                                ?.filterIsInstance<GenericArgument.TypeArg>()
                                                ?.firstOrNull()
                                                ?.let { emitter.renderType(it.type, selfTypeName).trim() }
                                    argIdx == 0 && rawMethod in setOf("copy_within", "drain", "splice") ->
                                        if (emitter.headerContext.rawAbiMode) "Int" else "Usize"
                                    else -> null
                                }
                            } else {
                                null
                            }
                        val fillSliceElemTarget =
                            if (rawMethod == "fill" && argIdx == 0 && allMethodArgs.size == 1) {
                                localOrInferredRecvTy
                                    ?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }
                                    ?.trim()
                                    ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "*") }
                            } else {
                                null
                            }
                        val concreteParseTarget =
                            if (!rangeBoundsElemTy.isNullOrEmpty()) {
                                "RangeBounds<$rangeBoundsElemTy>"
                            } else if (fillSliceElemTarget != null) {
                                fillSliceElemTarget
                            } else {
                                sigSimpleTy?.takeIf {
                                    it !in setOf("Any", "Any?") &&
                                        '*' !in it &&
                                        it !in emitter.activeTypeParamNames
                                }
                            }
                        val someCallInnerArg =
                            if (cleanMethod == "extend" &&
                                argIdx == 0 &&
                                allMethodArgs.size == 1 &&
                                "Some" !in emitter.inspector.declaredTypeNames &&
                                emitter.hasCrateDeclaredTrait("IntoIterator")
                            ) {
                                (emitter.unwrapParenOrGroupExpr(argExpr) as? Expr.Call)
                                    ?.takeIf { call ->
                                        call.args.len() == 1 &&
                                            (emitter.unwrapParenOrGroupExpr(call.func) as? Expr.Path)
                                                ?.takeIf { it.qself == null }
                                                ?.path
                                                ?.lastCleanIdent() == "Some"
                                    }?.args
                                    ?.first()
                            } else {
                                null
                            }
                        val renderedArg =
                            if (someCallInnerArg != null) {
                                val oncePkg = emitter.resolveCrateSubpackageTargetPkg("once")
                                val onceRef =
                                    if (oncePkg != null) {
                                        emitter.bindOrQualifyResolvedCrossSymbol("$oncePkg.once")
                                    } else {
                                        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                                        emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.iter.sources.once.once")
                                    }
                                "$onceRef(${emitter.renderExpr(someCallInnerArg, indent, selfTypeName)})"
                            } else if (cleanMethod in setOf("get_unchecked", "get_unchecked_mut") &&
                                argIdx == 0 &&
                                allMethodArgs.size == 1 &&
                                localOrInferredRecvTy?.removeSuffix("?")?.trim()?.let { it.startsWith("List<") || it.startsWith("MutableList<") } == true
                            ) {
                                val rawRenderedArg = emitter.renderExpr(argExpr, indent, selfTypeName)
                                val argTyHead = emitter.inferExprRenderedType(argExpr, selfTypeName)?.headKotlinTypePath()?.simpleKotlinTypeName()
                                if (argTyHead == "IndexRange") {
                                    val unwrappedArg = emitter.unwrapParenOrGroupExpr(argExpr)
                                    if (unwrappedArg is Expr.Path && unwrappedArg.qself == null && unwrappedArg.path.segments.len() == 1) {
                                        "$rawRenderedArg.start() until $rawRenderedArg.end()"
                                    } else {
                                        "($rawRenderedArg).let { idxRange -> idxRange.start() until idxRange.end() }"
                                    }
                                } else {
                                    rawRenderedArg
                                }
                            } else if (expectsAtomicArg) {
                                emitter.renderTypedNumericInitializer(argExpr, atomicArgKind, indent, selfTypeName)
                            } else if (closureExpectation != null) {
                                val prevClosureExpectedParamTys = emitter.currentClosureExpectedParamTypes
                                val prevClosureExpectedRetTy = emitter.currentClosureExpectedReturnType
                                try {
                                    emitter.currentClosureExpectedParamTypes = closureExpectation.first
                                    emitter.currentClosureExpectedReturnType = closureExpectation.second
                                    emitter.renderExpr(argExpr, indent, selfTypeName)
                                } finally {
                                    emitter.currentClosureExpectedParamTypes = prevClosureExpectedParamTys
                                    emitter.currentClosureExpectedReturnType = prevClosureExpectedRetTy
                                }
                            } else if (cleanMethod in setOf("map", "get_or_insert_with", "unwrap_or_else") &&
                                argIdx == 0 &&
                                emitter.unwrapParenOrGroupExpr(argExpr) is Expr.Closure &&
                                emitter.isKnownNullableOptionExpr(effectiveReceiverExpr, receiver, selfTypeName) &&
                                (
                                    (cleanMethod == "map" && !methodEntryParseTarget.isNullOrEmpty()) ||
                                        (cleanMethod != "map" && inferredRecvTy?.endsWith("?") == true)
                                )
                            ) {
                                val prevClosureExpectedRetTy = emitter.currentClosureExpectedReturnType
                                try {
                                    emitter.currentClosureExpectedReturnType =
                                        if (cleanMethod == "map") {
                                            methodEntryParseTarget!!.removeSuffix("?").trim()
                                        } else {
                                            inferredRecvTy!!.removeSuffix("?").trim()
                                        }
                                    emitter.renderExpr(argExpr, indent, selfTypeName)
                                } finally {
                                    emitter.currentClosureExpectedReturnType = prevClosureExpectedRetTy
                                }
                            } else {
                                val effectiveParseTarget =
                                    if (cleanMethod in setOf("starts_with", "ends_with", "strip_prefix", "strip_suffix") &&
                                        argIdx == 0 &&
                                        localOrInferredRecvTy?.removeSuffix("?")?.trim() in setOf("List<UByte>", "MutableList<UByte>")
                                    ) {
                                        "List<UByte>"
                                    } else {
                                        concreteParseTarget
                                    }
                                val prevParseTarget = emitter.currentExpectedParseTargetType
                                try {
                                    if (effectiveParseTarget != null) {
                                        emitter.currentExpectedParseTargetType = effectiveParseTarget
                                    }
                                    if (argNumericKind != null) {
                                        emitter.renderTypedNumericInitializer(argExpr, argNumericKind, indent, selfTypeName)
                                    } else {
                                        val rawRendered = emitter.renderExpr(argExpr, indent, selfTypeName)
                                        val argInferredParsed =
                                            if (concreteParseTarget != null &&
                                                concreteParseTarget.simpleKotlinTypeName() != "Box" &&
                                                "Box" !in emitter.inspector.declaredTypeNames
                                            ) {
                                                emitter
                                                    .inferExprRenderedType(argExpr, selfTypeName)
                                                    ?.removeSuffix("?")
                                                    ?.trim()
                                                    ?.asKotlinRenderedType()
                                            } else {
                                                null
                                            }
                                        if (argInferredParsed?.simpleName == "Box" &&
                                            argInferredParsed.typeArgs.size == 2 &&
                                            argInferredParsed.typeArgs[0].trim().simpleKotlinTypeName() == concreteParseTarget?.simpleKotlinTypeName()
                                        ) {
                                            val atom = if (emitter.isAtomicPostfixReceiver(argExpr, rawRendered)) rawRendered else "($rawRendered)"
                                            "$atom.derefMut()"
                                        } else {
                                            rawRendered
                                        }
                                    }
                                } finally {
                                    emitter.currentExpectedParseTargetType = prevParseTarget
                                }
                            }
                        val baseRenderedArg =
                            if (cleanMethod == "zip" &&
                                argExpr !== expr.args.toList().getOrNull(argIdx) &&
                                emitter.inferExprRenderedType(argExpr, selfTypeName)?.trim()?.endsWith("?") == true &&
                                !renderedArg.endsWith("!!")
                            ) {
                                if (emitter.isAtomicPostfixReceiver(argExpr, renderedArg)) "$renderedArg!!" else "($renderedArg)!!"
                            } else {
                                renderedArg
                            }
                        val methodRequiredTrait =
                            methodSig?.let { emitter.resolveSignatureRequiredTraitForArg(it, argIdx, selfTypeName) }
                        val adapterCoercedArg =
                            methodRequiredTrait
                                ?.let { req -> emitter.coerceExprViaConditionalTraitAdapterIfNeeded(argExpr, baseRenderedArg, req, selfTypeName) }
                                ?: baseRenderedArg
                        val coercedArg =
                            when {
                                sigPtrKind != null ->
                                    emitter.coerceRenderedExprToPointerKind(argExpr, adapterCoercedArg, sigPtrKind, selfTypeName)
                                recvOwnerSimple in RAW_PTR_OWNER_NAMES && isStdlibConstPtrMethodParam(rawMethod, null, argIdx) ->
                                    coerceMutPtrArgToConstPtr(adapterCoercedArg, emitter.inferExprRenderedType(argExpr, selfTypeName))
                                sigSimpleTy != null ->
                                    emitter.coerceExprViaDerefIfNeeded(
                                        argExpr,
                                        adapterCoercedArg,
                                        sigSimpleTy,
                                        selfTypeName,
                                        requiredTrait = methodRequiredTrait?.traitPath?.lastKotlinTypeName(),
                                    )
                                else -> adapterCoercedArg
                            }
                        val targetCollectionTy = sigSimpleTy ?: concreteParseTarget
                        val argInferredForRange = emitter.inferExprRenderedType(argExpr, selfTypeName)?.trim()
                        val rangeValueElem = argInferredForRange?.asKotlinRenderedType()?.singleArgOf("Range")
                        val paramExpectsRangeBoundsElem =
                            if (rangeValueElem != null && emitter.unwrapParenOrGroupExpr(argExpr) !is Expr.Range) {
                                sigSimpleTy?.asKotlinRenderedType()?.singleArgOf("RangeBounds")
                                    ?: methodSig?.let { mSig ->
                                        sigSimpleTy?.let { tpName ->
                                            emitter
                                                .collectBoundsForNamedGenericParam(mSig.generics, tpName, recvOwnerSimple ?: selfTypeName)
                                                .filterIsInstance<TypeParamBound.Trait>()
                                                .firstOrNull { it.path.lastKotlinTypeName() == "RangeBounds" }
                                                ?.path
                                                ?.segments
                                                ?.last()
                                                ?.arguments
                                                ?.let { it as? PathArguments.AngleBracketed }
                                                ?.args
                                                ?.toList()
                                                ?.filterIsInstance<GenericArgument.TypeArg>()
                                                ?.firstOrNull()
                                                ?.let { emitter.renderType(it.type, selfTypeName).trim() }
                                        }
                                    }
                            } else {
                                null
                            }
                        val rangeBoundsAdaptedArg =
                            if (paramExpectsRangeBoundsElem != null) {
                                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ops.range.RangeBounds")
                                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ops.range.Bound")
                                val rbTmp = "rbRange${emitter.closureLabelCounter++}"
                                "($coercedArg).let { $rbTmp -> object : RangeBounds<$paramExpectsRangeBoundsElem> { override fun startBound(): Bound<$paramExpectsRangeBoundsElem> = Bound.Included($rbTmp.start); override fun endBound(): Bound<$paramExpectsRangeBoundsElem> = Bound.Excluded($rbTmp.end) } }"
                            } else {
                                coercedArg
                            }
                        val iterAdaptedArg =
                            if (!emitter.hasCrateDeclaredTrait("Iterator")) {
                                val resolvedSigForIter =
                                    methodSig
                                        ?: recvOwnerSimple?.let { ownerName ->
                                            emitter.sameFileUniqueImplMethod(ownerName, rawMethod)?.first?.sig
                                                ?: (emitter.scopedAbiKeysForRenderedType(ownerName) + ownerName).firstNotNullOfOrNull { scopedKey ->
                                                    CrateFnAstRegistry.lookupMethod(emitter.headerContext.crateFnAstRegistryKey, scopedKey, rawMethod)?.first
                                                }
                                        }
                                val effectiveSigParamTy =
                                    sigSimpleTy
                                        ?: resolvedSigForIter
                                            ?.inputs
                                            ?.toList()
                                            ?.filterIsInstance<FnArg.Typed>()
                                            ?.getOrNull(argIdx)
                                            ?.let { emitter.renderType(it.patType.ty, selfTypeName).trim() }
                                val paramTraits =
                                    if (effectiveSigParamTy != null && resolvedSigForIter != null) {
                                        emitter
                                            .collectBoundsForNamedGenericParam(resolvedSigForIter.generics, effectiveSigParamTy, recvOwnerSimple ?: selfTypeName)
                                            .filterIsInstance<TypeParamBound.Trait>()
                                            .map { it.path.lastKotlinTypeName() }
                                            .toSet()
                                    } else if (rawMethod == "extend" && argIdx == 0) {
                                        setOf("IntoIterator")
                                    } else {
                                        emptySet()
                                    }
                                val argClean = argInferredForRange?.removeSuffix("?")?.trim()
                                val argHead = argClean?.headKotlinTypePath()?.substringAfterLast('.')
                                val bareArgIdent = rangeBoundsAdaptedArg.trim()
                                val argLocalIsIterable =
                                    bareArgIdent.isNotEmpty() &&
                                        bareArgIdent.all { it.isLetterOrDigit() || it == '_' } &&
                                        (
                                            emitter.currentTypedLocals[bareArgIdent]
                                                ?.removeSuffix("?")
                                                ?.trim()
                                                ?.headKotlinTypePath()
                                                ?.let { localHead ->
                                                    localHead == "Iterable" ||
                                                        emitter.currentTypeParamTraitBounds[localHead].orEmpty().any { it == "Iterable" || it == "IntoIterator" }
                                                } == true
                                        )
                                val argIsKotlinIter =
                                    !argLocalIsIterable &&
                                        (
                                            argHead == "Iterator" ||
                                                (
                                                    argHead in emitter.activeTypeParamNames &&
                                                        emitter.currentTypeParamTraitBounds[argHead].orEmpty().let { bounds ->
                                                            bounds.none { it == "Iterable" || it == "IntoIterator" } &&
                                                                bounds.any {
                                                                    it in setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator", "FusedIterator", "TrustedLen")
                                                                }
                                                        }
                                                )
                                        )
                                when {
                                    "IntoIterator" in paramTraits && argIsKotlinIter ->
                                        "Iterable { $rangeBoundsAdaptedArg }"
                                    paramTraits.any { it in setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator", "FusedIterator") } &&
                                        (argHead == "ArrayDeque" || rangeBoundsAdaptedArg in emitter.currentDequeLocals) -> {
                                        val iterBoundItemTy =
                                            if (effectiveSigParamTy != null && resolvedSigForIter != null) {
                                                emitter
                                                    .collectBoundsForNamedGenericParam(
                                                        resolvedSigForIter.generics,
                                                        effectiveSigParamTy,
                                                        recvOwnerSimple ?: selfTypeName,
                                                    ).filterIsInstance<TypeParamBound.Trait>()
                                                    .firstNotNullOfOrNull { tb ->
                                                        val lastSeg =
                                                            tb.path.segments
                                                                .toList()
                                                                .lastOrNull()
                                                        if (lastSeg?.cleanIdent() in setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator", "FusedIterator")) {
                                                            (lastSeg?.arguments as? PathArguments.AngleBracketed)
                                                                ?.args
                                                                ?.toList()
                                                                ?.filterIsInstance<GenericArgument.AssocTypeArg>()
                                                                ?.firstOrNull { it.assoc.ident.cleanIdent() == "Item" }
                                                                ?.assoc
                                                                ?.ty
                                                                ?.let { emitter.renderType(it, recvOwnerSimple ?: selfTypeName).trim() }
                                                        } else {
                                                            null
                                                        }
                                                    }?.let { rawItem ->
                                                        val recvTypeArgs = inferredRecvTy?.asKotlinRenderedType()?.typeArgs.orEmpty()
                                                        val ownerFormals =
                                                            recvOwnerSimple
                                                                ?.let { owner ->
                                                                    val ownerGenerics =
                                                                        emitter.file.findStructByKotlinName(owner)?.generics
                                                                            ?: emitter.scopedAbiKeysForRenderedType(owner).firstNotNullOfOrNull { scopedKey ->
                                                                                CrateFnAstRegistry.lookupStructGenerics(emitter.headerContext.crateFnAstRegistryKey, scopedKey)
                                                                            } ?: CrateFnAstRegistry.lookupStructGenerics(emitter.headerContext.crateFnAstRegistryKey, owner)
                                                                    ownerGenerics
                                                                        ?.params
                                                                        ?.toList()
                                                                        .orEmpty()
                                                                        .filterIsInstance<GenericParam.TypeParam>()
                                                                        .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                                                                }.orEmpty()
                                                        if (recvTypeArgs.isNotEmpty() && ownerFormals.size >= recvTypeArgs.size) {
                                                            val subst = ownerFormals.zip(recvTypeArgs).toMap()
                                                            substituteTypeParamsLexical(rawItem, subst)
                                                        } else {
                                                            rawItem
                                                        }
                                                    }?.takeIf { it.isNotEmpty() && it != "*" }
                                            } else {
                                                null
                                            }
                                        val dqElem =
                                            argClean?.asKotlinRenderedType()?.singleArgOf("ArrayDeque")
                                                ?: argClean?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }
                                                ?: iterBoundItemTy
                                                ?: "Any?"
                                        val dqTmp = "dqIt${emitter.closureLabelCounter++}"
                                        "run { val $dqTmp = $rangeBoundsAdaptedArg; object : Iterator<$dqElem> { override fun hasNext(): Boolean = $dqTmp.isNotEmpty(); override fun next(): $dqElem = $dqTmp.removeFirst() } }"
                                    }
                                    else -> rangeBoundsAdaptedArg
                                }
                            } else {
                                rangeBoundsAdaptedArg
                            }
                        emitter.coerceUByteArrayArgToCollection(
                            argExpr,
                            renderedArg = iterAdaptedArg,
                            argumentType = argInferredForRange,
                            declaredTargetTy = targetCollectionTy,
                        )
                    }
                }
            } finally {
                emitter.activeCallStackFrameVars = prevActiveCallStackFrameVars
                emitter.currentExpectedNumericKind = savedKind
                emitter.currentExpectedParseTargetType = methodEntryParseTarget
                emitter.currentClosureTupleElemType = savedTupleElemType
                emitter.currentClosureSingleParamType = savedSingleParamType
                emitter.inWrappingMethodChain = prevWrappingMethodChain
            }
    }

    private fun isNonNullReceiver(): Boolean {
        val effSimple = emitter.inferExprRenderedType(effectiveReceiverExpr, selfTypeName)?.removeSuffix("?")?.simpleKotlinTypeName()
        if (effSimple == "NonNull") return true
        val synPath = emitter.sourceInitializerType(effectiveReceiverExpr)?.let(::unwrapSynType) as? SynType.Path ?: return false
        return synPath.path.lastCleanIdent() == "NonNull"
    }

    private fun isThreadCurrentCall(): Boolean {
        val recvCore = emitter.unwrapParenOrGroupExpr(expr.receiver) as? Expr.Call ?: return false
        if (!recvCore.args.isEmpty()) return false
        val fnPath = (emitter.unwrapParenOrGroupExpr(recvCore.func) as? Expr.Path)?.takeIf { it.qself == null } ?: return false
        val segs = fnPath.path.cleanIdentStrings()
        val scope = emitter.scopeBuilder
        return segs == listOf("thread", "current") ||
            segs == listOf("std", "thread", "current") ||
            (segs == listOf("current") && scope.resolveModuleBinding("current")?.importedPath == "std.thread.current")
    }

    private fun matchesReceiverGuard(guard: String): Boolean {
        val headerCtx = emitter.headerContext
        return when (guard) {
            "any" -> true
            "fmtOrQueue" ->
                !(
                    rawMethod in setOf("pop_front", "pop_back", "push_front", "push_back", "front", "back") &&
                        inferredRecvTy?.removeSuffix("?")?.trim()?.headKotlinTypePath() == "VecDeque"
                )
            "potentialOption" ->
                !emitter.hasDeclaredOptionEnum() &&
                    !emitter.isKnownTaggedOptionExpr(expr.receiver, receiver, selfTypeName) &&
                    !emitter.isKnownNonNullableNonOptionReceiver(expr.receiver, receiver, selfTypeName)
            "nullableOption" ->
                !emitter.isKnownTaggedOptionExpr(expr.receiver, receiver, selfTypeName) &&
                    emitter.isKnownNullableOptionExpr(expr.receiver, receiver, selfTypeName)
            "erasedOption" ->
                !emitter.hasDeclaredOptionEnum() &&
                    !emitter.isKnownTaggedOptionExpr(expr.receiver, receiver, selfTypeName) &&
                    emitter.isKnownNullableOptionExpr(expr.receiver, receiver, selfTypeName) &&
                    !(rawMethod == "map" && allMethodArgs.size == 1 && emitter.isTransparentWrapperOrIdentityMapArg(allMethodArgs[0])) &&
                    !(rawMethod == "map" && allMethodArgs.size == 1 && emitter.erasedOptionMapProducesTaggedOption(this))
            "erasedOptionPlace" ->
                !emitter.hasDeclaredOptionEnum() &&
                    !emitter.isKnownTaggedOptionExpr(expr.receiver, receiver, selfTypeName) &&
                    emitter.isKnownNullableOptionExpr(expr.receiver, receiver, selfTypeName) &&
                    (
                        (
                            receiver.all { it.isLetterOrDigit() || it == '_' || it == '.' } &&
                                (expr.receiver is Expr.Field || (expr.receiver is Expr.Path && receiver != "cell"))
                        ) ||
                            (
                                expr.receiver is Expr.Field &&
                                    receiver.matches(Regex("""\(?[A-Za-z_][A-Za-z0-9_]*\)?\.deref\(\)\.[A-Za-z_][A-Za-z0-9_]*"""))
                            )
                    )
            "dequeIter" ->
                (
                    isDequeIterReceiver &&
                        inferredRecvTy
                            ?.removeSuffix("?")
                            ?.trim()
                            ?.asKotlinRenderedType()
                            ?.simpleName
                            .let { it == null || it == "ArrayDeque" }
                ) || inferredRecvTy?.removeSuffix("?")?.trim()?.startsWith("ArrayDeque<") == true
            "dequeOrIter" ->
                receiver in emitter.currentDequeLocals ||
                    isDequeIterReceiver ||
                    inferredRecvTy?.startsWith("ArrayDeque<") == true
            "vec" -> isVecReceiver
            "mutableListOnly" ->
                !isVecReceiver &&
                    (receiver in emitter.currentMutableListLocals || localOrInferredRecvTy?.startsWith("MutableList<") == true)
            "listOrIterable" ->
                !isVecReceiver &&
                    localOrInferredRecvTy?.headKotlinTypePath() in setOf("List", "MutableList", "ArrayDeque", "Set", "MutableSet", "Iterable")
            "nonVecFieldOrNullableLocal" ->
                !isVecReceiver && (expr.receiver is Expr.Field || receiver in emitter.currentNullableLocals)
            "indexedSliceOrArray" -> {
                val collTy = emitter.currentTypedLocals[receiver] ?: emitter.inferExprRenderedType(expr.receiver, selfTypeName)
                isIndexedSliceOrArrayRenderedType(collTy)
            }
            "map" -> {
                val collTy = emitter.currentTypedLocals[receiver] ?: emitter.inferExprRenderedType(expr.receiver, selfTypeName)
                isMapRenderedType(collTy)
            }
            "set" -> {
                val collTy = emitter.currentTypedLocals[receiver] ?: emitter.inferExprRenderedType(expr.receiver, selfTypeName)
                isSetRenderedType(collTy)
            }
            "charsIter" -> {
                val recvTy = localOrInferredRecvTy
                (recvTy == "Chars" || recvTy?.endsWith(".Chars") == true) &&
                    !(headerCtx.packageName == "$coreNs.str.iter" && selfTypeName == "Chars")
            }
            "fmtBuilder" -> emitter.isFmtStringBuilderReceiver(expr.receiver, receiver, selfTypeName)
            "appendable" -> emitter.isAppendableTypeParamReceiver(expr.receiver, receiver, selfTypeName)
            "stringOrUninferred" -> inferredRecvTy == null || inferredRecvTy == "String"
            "stringOrStrLit" ->
                inferredRecvTy == "String" ||
                    emitter.unwrapParenOrGroupExpr(expr.receiver).let { it is Expr.Lit && it.lit is Lit.Str }
            "stringOrCharSeq" -> {
                val ty = localOrInferredRecvTy
                ty == "String" || ty == "CharSequence"
            }
            "uninferredRecv" -> localOrInferredRecvTy == null
            "charOrCharLit" ->
                localOrInferredRecvTy == "Char" ||
                    (emitter.unwrapParenOrGroupExpr(expr.receiver) as? Expr.Lit)?.lit is Lit.Char
            "assignableStringPath" ->
                localOrInferredRecvTy == "String" &&
                    receiver.all { it.isLetterOrDigit() || it == '_' || it == '.' }
            "stringSplitRecv" -> {
                val ty = localOrInferredRecvTy
                ty == null || ty == "String" || ty == "CharSequence" || refCellInnerType() == "String"
            }
            "listOrByteSlice" -> {
                val unwrappedRecvExpr = emitter.unwrapTransparentCastExpr(expr.receiver)
                val isRangeSliceExpr = unwrappedRecvExpr is Expr.Index && unwrappedRecvExpr.index is Expr.Range
                val ty = inferredRecvTy
                ty?.startsWith("List<") == true ||
                    ty?.startsWith("MutableList<") == true ||
                    ty?.startsWith("ArrayList<") == true ||
                    isRangeSliceExpr ||
                    receiver.endsWith(".toBytes()") ||
                    receiver.endsWith(".asBytes()") ||
                    receiver.endsWith(".asSlice()")
            }
            "rustAny" -> inferredRecvTy == "RustAny"
            "intNumeric" -> emitter.inferExprNumericKind(expr.receiver, selfTypeName)?.isIntegerNumericKind() == true
            "stringLikeOrRefCell" -> (refCellInnerType() ?: localOrInferredRecvTy)?.let { it in STRING_LIKE_TYPES } == true
            "sizedCollectionOrRefCell" ->
                (refCellInnerType() ?: localOrInferredRecvTy)?.let { ty ->
                    ty in PRIMITIVE_ARRAY_TYPES || SIZED_COLLECTION_PREFIXES.any(ty::startsWith)
                } == true
            "arrayElemKind" ->
                !isVecReceiver &&
                    localOrInferredRecvTy?.let { ty ->
                        emitter.walkLocalAliasChain(ty, selfTypeName) { parsed ->
                            (parsed.nonNullText in PRIMITIVE_ARRAY_TYPES || SIZED_COLLECTION_PREFIXES.any(parsed.nonNullText::startsWith))
                                .takeIf { it }
                        } == true
                    } == true &&
                    emitter.inferArrayElementNumericKind(expr.receiver, selfTypeName) != null
            "refCellGuard" -> refCellInnerType() != null
            "refCellString" -> refCellInnerType() == "String"
            "stringBytesOrUninferred" -> {
                val ty = refCellInnerType() ?: localOrInferredRecvTy
                ty == null || ty in STRING_LIKE_TYPES
            }
            "plainStringOrUnboundAsStr" -> {
                val recvTy = localOrInferredRecvTy
                val methodSets = emitter.inspector.instanceMethodsByType
                val crateFns = emitter.headerContext.crateFnReturnTypes
                recvTy == "String" ||
                    (recvTy == null && methodSets.values.none { "asStr" in it } && crateFns.keys.none { it.endsWith(".asStr") })
            }
            "intoSubstOrStrOrList" -> {
                val recvTy = localOrInferredRecvTy
                (emitter.unwrapParenOrGroupExpr(expr.receiver) is Expr.Path && receiver in emitter.currentIntoSubstitutedParams) ||
                    recvTy == "String" ||
                    recvTy?.startsWith("List<") == true ||
                    recvTy?.startsWith("MutableList<") == true
            }
            "intoSubstParam" -> {
                val targetTy = emitter.currentExpectedParseTargetType?.removeSuffix("?")?.trim()
                receiver in emitter.currentIntoSubstitutedParams ||
                    (localOrInferredRecvTy == "String" && targetTy !in setOf("List<UByte>", "MutableList<UByte>", "UByteArray"))
            }
            "threadCurrent" ->
                receiver == "thread.current()" || receiver.endsWith(".thread.current()") || isThreadCurrentCall()
            "sharedBorrowRecv" -> {
                val unwrappedRecv = emitter.unwrapParenOrGroupExpr(expr.receiver)
                (unwrappedRecv is Expr.Reference && unwrappedRecv.mutability == null) ||
                    (
                        emitter.currentReceiverIsSharedBorrow &&
                            unwrappedRecv is Expr.Path &&
                            unwrappedRecv.qself == null &&
                            unwrappedRecv.path.isIdent("self")
                    )
            }
            else -> throw IllegalArgumentException("Unknown method receiver guard '$guard'")
        }
    }

    private fun matchesArgGuard(guard: String): Boolean =
        when (guard) {
            "arg0FmtBuilder" ->
                allMethodArgs.isNotEmpty() &&
                    renderedValueArgs.isNotEmpty() &&
                    emitter.isFmtStringBuilderReceiver(allMethodArgs[0], renderedValueArgs[0], selfTypeName)
            "nonRangeArg0" ->
                allMethodArgs.isNotEmpty() &&
                    emitter.unwrapParenOrGroupExpr(allMethodArgs[0]) !is Expr.Range &&
                    emitter.rangeValueBoundsKind(allMethodArgs[0], selfTypeName) == null
            "rangeFullArg0" ->
                allMethodArgs.size == 1 &&
                    (emitter.unwrapParenOrGroupExpr(allMethodArgs[0]) as? Expr.Range)?.let {
                        it.start == null && it.end == null
                    } == true
            "setInsertArgs" ->
                renderedValueArgs.size == 1 || (renderedValueArgs.size == 2 && renderedValueArgs[1] == "Unit")
            "charPatArg0" -> {
                val argExpr = allMethodArgs.firstOrNull() ?: return false
                val argTy = emitter.inferExprRenderedType(argExpr, selfTypeName)?.removeSuffix("?")?.trim()
                (emitter.unwrapParenOrGroupExpr(argExpr) as? Expr.Lit)?.lit is Lit.Char || argTy == "Char" || argTy == "RustChar"
            }
            "closureArg0" -> {
                val argExpr = allMethodArgs.firstOrNull() ?: return false
                emitter.unwrapParenOrGroupExpr(argExpr) is Expr.Closure
            }
            "charPatOrClosureArg0" -> matchesArgGuard("charPatArg0") || matchesArgGuard("closureArg0")
            else -> throw IllegalArgumentException("Unknown method argGuard '$guard'")
        }

    /**
     * `From::from` or `Into::into` given to `map` on an optional value, as the conversion to the type the call must
     * give. The one rule that takes a callback for `map` is the optional receiver's, whose inferred type is its payload.
     */
    private fun optionalMapConversionLambda(callback: Expr): String? {
        if (rawMethod != "map") return null
        return emitter.renderConversionPathAsLambda(callback, inferredRecvTy, methodEntryParseTarget)
    }

    fun tryRenderDeclarativeMethodRules(
        rulesByName: Map<String, List<DeclarativeMethodPatternRule>>,
        preArg: Boolean,
    ): String? {
        val candidates = rulesByName[rawMethod] ?: return null
        val argCount = if (preArg) nonUnitArgs.size else renderedValueArgs.size
        val hasTurbofish = if (preArg) expr.turbofish != null else typeArgs.isNotEmpty()
        val currentPkg = emitter.headerContext.packageName
        val currentFn = emitter.currentEnclosingFunctionName
        val currentPkgAndFn = if (currentPkg != null && currentFn != null) "$currentPkg#$currentFn" else null
        val matched =
            candidates.firstOrNull { rule ->
                rule.matches(
                    rawMethod = rawMethod,
                    argCount = argCount,
                    hasTurbofish = hasTurbofish,
                    rawAbiMode = emitter.headerContext.rawAbiMode,
                    coreNs = coreNs,
                    currentPkgAndFn = currentPkgAndFn,
                    declaredTypeNames = emitter.inspector.declaredTypeNames,
                    declaredTraitsByName = emitter.inspector.declaredTraitsByName.keys,
                    declaredTopLevelFnRawNames = emitter.inspector.declaredTopLevelFnRawNames,
                    instanceMethodSets = emitter.inspector.instanceMethodsByType.values,
                    argPredicate = ::matchesArgGuard,
                    receiverPredicate = ::matchesReceiverGuard,
                )
            } ?: return null
        val stdNs = CoreIntrinsicLowering.resolveStdNamespace(emitter.headerContext)
        val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
        return matched.action.render(
            rawAbi = emitter.headerContext.rawAbiMode,
            finalClasses = emitter.headerContext.finalClasses,
            onImport = { CoreIntrinsicLowering.registerCoreImport(emitter, it) },
        ) { key ->
            when (key) {
                "recv" -> receiver
                "recvAtom" -> recvAtom
                "derefRecv" -> derefRefCellOrAtom()
                "derefStrRecv" -> if (refCellInnerType() == "String") "$recvAtom.value" else recvAtom
                "typeArgs" -> if (preArg) "" else typeArgs
                "coreNs" -> coreNs
                "allocNs" -> allocNs
                "stdNs" -> stdNs
                "arg0" ->
                    if (preArg) {
                        null
                    } else {
                        renderedValueArgs.getOrNull(0)?.let { arg ->
                            if (rawMethod == "write_char") renderFormatterCharArgument(arg) else arg
                        }
                    }
                "arg1" -> if (preArg) null else renderedValueArgs.getOrNull(1)
                "arg0Usize" ->
                    if (preArg || renderedValueArgs.isEmpty()) {
                        null
                    } else {
                        allMethodArgs.getOrNull(0)?.let { emitter.renderUsizeArgument(it, renderedValueArgs[0], "Usize", indent, selfTypeName) }
                    }
                "listIndex0" ->
                    if (preArg) {
                        null
                    } else {
                        allMethodArgs.getOrNull(0)?.let { index ->
                            val rendered = emitter.renderUsize(index, indent, selfTypeName)
                            emitter.countedByKotlin(rendered) ?: rendered.also { emitter.importSliceFunction("getOrNull") }
                        }
                    }
                "arg0U32" ->
                    if (preArg) {
                        null
                    } else {
                        allMethodArgs.getOrNull(0)?.let { argExpr ->
                            renderedValueArgs.getOrNull(0)?.let {
                                emitter.coerceNumericArgIfNeeded(argExpr, it, NumericKind.U32, selfTypeName)
                            }
                        }
                    }
                "idx0" -> if (preArg) null else allMethodArgs.firstOrNull()?.let { emitter.renderKotlinBound(it, indent, selfTypeName) }
                "count0" -> if (preArg) null else allMethodArgs.firstOrNull()?.let { emitter.renderKotlinCount(it, indent, selfTypeName) }
                "charArg0" ->
                    if (preArg) {
                        null
                    } else {
                        allMethodArgs.getOrNull(0)?.let { argExpr ->
                            renderedValueArgs.getOrNull(0)?.let { renderedArg ->
                                val argTy = emitter.inferExprRenderedType(argExpr, selfTypeName)?.removeSuffix("?")?.trim()
                                if (argTy == "RustChar") "($renderedArg).toInt().toChar()" else renderedArg
                            }
                        }
                    }
                "cb0" ->
                    if (preArg) {
                        null
                    } else {
                        allMethodArgs.getOrNull(0)?.let { argExpr ->
                            optionalMapConversionLambda(argExpr)
                                ?: renderedValueArgs.getOrNull(0)?.let { emitter.wrapMapCallbackArg(argExpr, it) }
                        }
                    }
                "cb1" ->
                    if (preArg) {
                        null
                    } else {
                        allMethodArgs.getOrNull(1)?.let { argExpr ->
                            renderedValueArgs.getOrNull(1)?.let { emitter.wrapMapCallbackArg(argExpr, it) }
                        }
                    }
                "zeroClosure0" -> if (preArg) null else renderedValueArgs.getOrNull(0)?.let(emitter::unwrapZeroArgClosureText)
                else -> null
            }
        }
    }

    private fun renderFormatterCharArgument(arg: String): String =
        emitter.renderRuntimeRustCharText(allMethodArgs.first(), arg, selfTypeName) ?: arg

    companion object {
        private val ATOMIC_SINGLE_VALUE_METHODS: Set<String>
            get() = activeRules().words("atomicSingleValueMethods")
        private val RAW_PTR_OWNER_NAMES = wordSet("MutPtr ConstPtr")
        private val STRING_LIKE_TYPES: Set<String>
            get() = activeRules().words("stringLikeTypes")
        private val SIZED_COLLECTION_PREFIXES: List<String>
            get() = activeRules().stringList("sizedCollectionPrefixes")
    }
}

private abstract class MethodLoweringRule {
    abstract fun tryRender(ctx: MethodCallLoweringContext): String?
}

private object RawPointerMethodCallRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        val emitter = ctx.emitter
        val expr = ctx.expr
        val rawMethod = ctx.rawMethod
        val receiver = ctx.receiver
        val nonUnitArgs = ctx.nonUnitArgs
        val recvRawPtrRenderedTy = emitter.inferExprRenderedType(expr.receiver, ctx.selfTypeName)
        val recvRawPtrHead = recvRawPtrRenderedTy?.headKotlinTypePath()?.substringAfterLast('.')
        val inferredCastHelperHead =
            when {
                recvRawPtrHead == "MutPtr" || recvRawPtrHead == "ConstPtr" -> null
                ctx.recvAtom.startsWith("constPtrFromRustCast(") -> "ConstPtr"
                ctx.recvAtom.startsWith("mutPtrFromRustCast(") -> "MutPtr"
                else -> null
            }
        val effectiveRecvRawPtrHead = recvRawPtrHead ?: inferredCastHelperHead
        val sourcePointee =
            rawPointerPointeeType(recvRawPtrRenderedTy)
                ?: if (rawMethod in setOf("cast", "cast_mut", "cast_const") &&
                    (effectiveRecvRawPtrHead == "MutPtr" || effectiveRecvRawPtrHead == "ConstPtr")
                ) {
                    "*"
                } else {
                    return null
                }
        val isMutPtr =
            if (inferredCastHelperHead != null) {
                inferredCastHelperHead == "MutPtr"
            } else {
                recvRawPtrRenderedTy == "MutPtr" || isMutRawPointerRenderedType(recvRawPtrRenderedTy)
            }
        val ptrSubpkg = if (isMutPtr) "mutptr" else "constptr"
        val ptrMemberPkg = "${ctx.coreNs}.ptr.$ptrSubpkg"
        val currentPkg = emitter.headerContext.packageName
        val currentFn = emitter.currentEnclosingFunctionName
        if (nonUnitArgs.isEmpty() && expr.turbofish == null) {
            if (rawMethod == "cast_mut") {
                if (isMutPtr) return receiver
                if (currentPkg == ptrMemberPkg && currentFn == "castMut") return null
                CoreIntrinsicLowering.registerCoreImport(emitter, "$ptrMemberPkg.castMut")
                return "${ctx.recvAtom}.castMut()"
            }
            if (rawMethod == "cast_const") {
                if (!isMutPtr) return receiver
                if (currentPkg == ptrMemberPkg && currentFn == "castConst") return null
                CoreIntrinsicLowering.registerCoreImport(emitter, "$ptrMemberPkg.castConst")
                return "${ctx.recvAtom}.castConst()"
            }
        }
        if (rawMethod == "cast" && nonUnitArgs.isEmpty()) {
            val destination = expr.firstTurbofishTypeArg()
            val returnDestination =
                when (val returnType = emitter.currentEnclosingReturnSynType) {
                    is SynType.Ptr -> returnType.elem
                    is SynType.Reference -> (returnType.elem as? SynType.Slice)?.elem ?: returnType.elem
                    else -> null
                }
            val destinationPointee =
                destination?.let { emitter.renderType(it, ctx.selfTypeName) }
                    ?: rawPointerPointeeType(ctx.methodEntryParseTarget)
                    ?: rawPointerPointeeType(emitter.currentEnclosingReturnRenderedType)
                    ?: returnDestination?.let { emitter.renderType(it, ctx.selfTypeName) }
                    ?: sourcePointee
            if (sourcePointee == destinationPointee) return receiver
            if (currentPkg == ptrMemberPkg && currentFn == "cast") return null
            CoreIntrinsicLowering.registerCoreImport(emitter, "$ptrMemberPkg.cast")
            return "${ctx.recvAtom}.cast()"
        }
        val ptrRule = activeRules().rawPtrMethodRulesByName[rawMethod] ?: return null
        val ktMethod = rustMethodIdentToKotlin(rawMethod)
        val currentPkgAndFn = if (currentPkg != null && currentFn != null) "$currentPkg#$currentFn" else null
        if (!ptrRule.matches(
                rawMethod = rawMethod,
                argCount = nonUnitArgs.size,
                hasTurbofish = expr.turbofish != null,
                rawAbiMode = emitter.headerContext.rawAbiMode,
                coreNs = ctx.coreNs,
                ptrSubpkg = ptrSubpkg,
                ktMethod = ktMethod,
                currentPkgAndFn = currentPkgAndFn,
            ) { true }
        ) {
            return null
        }
        var cachedLayout: String? = null
        val renderedArgs = arrayOfNulls<String>(nonUnitArgs.size)
        val writeArgExpectedPointee =
            if (rawMethod in setOf("write", "write_unaligned", "write_volatile") &&
                sourcePointee.isNotEmpty() &&
                sourcePointee != "*" &&
                sourcePointee != "CVoid"
            ) {
                sourcePointee
            } else {
                null
            }
        fun rawArgAt(idx: Int): String {
            renderedArgs[idx]?.let { return it }
            val savedTarget = emitter.currentExpectedParseTargetType
            val rendered =
                try {
                    if (idx == 0 && writeArgExpectedPointee != null) {
                        emitter.currentExpectedParseTargetType = writeArgExpectedPointee
                        val writeNumKind = emitter.resolveNumericKind(writeArgExpectedPointee)
                        if (writeNumKind != null) {
                            emitter.renderTypedNumericInitializer(nonUnitArgs[idx], writeNumKind, ctx.indent, ctx.selfTypeName)
                        } else {
                            emitter.renderExpr(nonUnitArgs[idx], ctx.indent, ctx.selfTypeName)
                        }
                    } else {
                        emitter.renderExpr(nonUnitArgs[idx], ctx.indent, ctx.selfTypeName)
                    }
                } finally {
                    emitter.currentExpectedParseTargetType = savedTarget
                }
            renderedArgs[idx] = rendered
            return rendered
        }
        return ptrRule.action.render(
            rawAbi = emitter.headerContext.rawAbiMode,
            onImport = { CoreIntrinsicLowering.registerCoreImport(emitter, it) },
        ) { key ->
            when (key) {
                "recv" -> receiver
                "recvAtom" -> ctx.recvAtom
                "coreNs" -> ctx.coreNs
                "ptrSubpkg" -> ptrSubpkg
                "ktMethod" -> ktMethod
                "pointee" -> sourcePointee
                "pointeeLayout" ->
                    cachedLayout ?: emitter.resolveRawPointerPointeeLayout(expr.receiver, ctx.selfTypeName).also { cachedLayout = it }
                "arg0" -> rawArgAt(0)
                "arg1" -> rawArgAt(1)
                "arg0ConstPtr" -> {
                    val a0 = rawArgAt(0)
                    val a0Ty = emitter.inferExprRenderedType(nonUnitArgs[0], ctx.selfTypeName)
                    if (isMutRawPointerRenderedType(a0Ty)) {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "${ctx.coreNs}.ptr.ConstPtr")
                    }
                    coerceMutPtrArgToConstPtr(a0, a0Ty)
                }
                "arg0I32" -> emitter.coerceNumericArgIfNeeded(nonUnitArgs[0], rawArgAt(0), NumericKind.I32, ctx.selfTypeName)
                "arg0U8" -> emitter.coerceNumericArgIfNeeded(nonUnitArgs[0], rawArgAt(0), NumericKind.U8, ctx.selfTypeName)
                "arg1I32" -> emitter.coerceNumericArgIfNeeded(nonUnitArgs[1], rawArgAt(1), NumericKind.I32, ctx.selfTypeName)
                "arg0Usize" -> emitter.renderUsizeArgument(nonUnitArgs[0], rawArgAt(0), "Usize", ctx.indent, ctx.selfTypeName)
                "arg1Usize" -> emitter.renderUsizeArgument(nonUnitArgs[1], rawArgAt(1), "Usize", ctx.indent, ctx.selfTypeName)
                "offset0" -> {
                    val type = if (ktMethod.endsWith("ffset")) "Isize" else "Usize"
                    emitter.renderUsizeArgument(nonUnitArgs[0], rawArgAt(0), type, ctx.indent, ctx.selfTypeName)
                }
                else -> null
            }
        }
    }
}

private object EarlyPrimitiveAndBitsMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if (ctx.nonUnitArgs.isNotEmpty() || ctx.expr.turbofish != null) return null
        val emitter = ctx.emitter
        val expr = ctx.expr
        val rawMethod = ctx.rawMethod
        val receiver = ctx.receiver
        if (rawMethod in PRIMITIVE_ARRAY_SLICE_METHODS &&
            ctx.typeArgs.isEmpty() &&
            ctx.localOrInferredRecvTy?.let { emitter.primitiveArrayElementNumericKind(it) } != null
        ) {
            if (rawMethod == "as_mut_slice") {
                emitter.renderLiveArrayView(receiver, ctx.localOrInferredRecvTy)?.let { return it }
            }
            val suffix = if (rawMethod == "as_mut_slice") ".toMutableList()" else ".asList()"
            return "${ctx.recvAtom}$suffix"
        }
        val recvKind = emitter.inferExprNumericKind(expr.receiver, ctx.selfTypeName) ?: return null
        if (rawMethod == "to_bits") {
            emitter.renderFloatToBitsExpr(expr.receiver, receiver, recvKind)?.let { return it }
        }
        if (rawMethod == "to_be_bytes" || rawMethod == "to_le_bytes" || rawMethod == "to_ne_bytes") {
            return emitter.renderIntToBytesMethodCall(receiver, expr.receiver, recvKind, rawMethod, ctx.selfTypeName)
        }
        if (rawMethod in ENDIAN_SWAP_METHODS && recvKind.isIntegerNumericKind()) {
            return emitter.tryRenderIntegerEndianCall(
                rawMethod = rawMethod,
                primKind = recvKind,
                recvExpr = expr.receiver,
                renderedRecv = receiver,
                guardSelfRecursion = true,
                selfTypeName = ctx.selfTypeName,
            )
        }
        return null
    }

    private val ENDIAN_SWAP_METHODS: Set<String> get() = activeRules().words("endianIntMethods")
    private val PRIMITIVE_ARRAY_SLICE_METHODS: Set<String> = setOf("as_slice", "as_mut_slice")
}

private object DeclarativePreArgMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? =
        ctx.tryRenderDeclarativeMethodRules(activeRules().preArgMethodRulesByName, preArg = true)
}

private object DisambiguatedTraitArgMethodCallRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if (ctx.nonUnitArgs.isNotEmpty() || ctx.expr.turbofish != null) return null
        val emitter = ctx.emitter
        val recvSimple = ctx.inferredRecvTy?.simpleKotlinTypeName() ?: return null
        val targetRaw =
            ctx.methodEntryParseTarget
                ?: if (emitter.callArgumentNestingDepth == 0) emitter.currentEnclosingReturnRenderedType else null
        val targetSimple = targetRaw?.removeSuffix("?")?.simpleKotlinTypeName() ?: return null
        val resolvedFn = emitter.resolveDisambiguatedTraitArgMethodName(recvSimple, targetSimple, ctx.rawMethod) ?: return null
        if (resolvedFn == rustMethodIdentToKotlin(ctx.rawMethod)) return null
        return if (resolvedFn.isEmpty()) ctx.receiver else "${ctx.receiver}.$resolvedFn()"
    }
}

/** `x.convert(q)` where the type has a `convert` of `Convert<A>` and one of `Convert<B>`, and the result tells which is meant. */
private object MethodChosenByResultRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        val emitter = ctx.emitter
        val chosen = emitter.expressionTypes?.chosenMethodOf(ctx.expr)?.takeIf { it.index > 0 } ?: return null
        val trait =
            chosen.impl.item.traitPath
                ?.path ?: return null
        val self = chosen.impl.item.selfType
        val owner = emitter.renderType(self, null)
        val base = rustMethodIdentToKotlin(ctx.rawMethod)
        val name =
            if (owner.simpleKotlinTypeName() in emitter.inspector.attachableTypeNames) {
                emitter.disambiguateTraitArgCollisionFnName(base, trait)
            } else {
                emitter.disambiguateReceiverTraitImplFnName(trait, base, self, owner)
            }
        return "${ctx.recvAtom}.$name(${ctx.renderedValueArgs.joinToString(", ")})"
    }
}

private object TryIntoStdlibIntegerMethodRule : MethodLoweringRule() {
    private val STDLIB_INT_TYPES: Set<String> get() = activeRules().words("stdlibIntTypes")
    private val FROM_ONLY_TARGETS_BY_SRC: Map<String, Set<String>>
        get() = activeRules().tryIntoFromOnlyTargetsBySrc

    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        val emitter = ctx.emitter
        val headerCtx = emitter.headerContext
        val coreNs = ctx.coreNs
        if (ctx.cleanMethod != "try_into" ||
            ctx.nonUnitArgs.isNotEmpty() ||
            !emitter.usesTaggedCoreResult() ||
            !("core" in headerCtx.crateNamespaces || headerCtx.packageName?.startsWith(coreNs) == true)
        ) {
            return null
        }
        fun stripStdlibType(raw: String?): String? = raw?.removeSuffix("?")?.removePrefix("kotlin.")?.trim()

        val srcSimple =
            ctx.inferredRecvTy
                ?.removePrefix("kotlin.")
                ?.trim()
                ?.takeIf { it in STDLIB_INT_TYPES }
                ?: emitter.inferExprNumericKind(ctx.expr.receiver, ctx.selfTypeName)?.let(emitter::numericKindToPureTypeName)
        val explicitDst = ctx.expr.firstTurbofishTypeArg()?.let { stripStdlibType(emitter.renderType(it, ctx.selfTypeName)) }
        val dstSimple =
            explicitDst
                ?: stripStdlibType(emitter.expressionTypes?.payloadOf(ctx.expr)?.let { emitter.renderType(it, ctx.selfTypeName) })?.takeIf { it in STDLIB_INT_TYPES || cNumberNamed(it) != null }
                ?: stripStdlibType(rustResultTypeArguments(ctx.methodEntryParseTarget)?.first)
                ?: if (emitter.callArgumentNestingDepth == 0) {
                    stripStdlibType(
                        ctx.methodEntryParseTarget?.takeIf { stripStdlibType(it) != srcSimple }
                            ?: emitter.currentEnclosingReturnRenderedType?.let { rustResultTypeArguments(it)?.first ?: it },
                    )
                } else {
                    null
                }
        val targetTp = dstSimple ?: (ctx.methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)?.removeSuffix("?")?.trim()
        if (targetTp != null) {
            emitter.currentTypeParamWitnessCalls[targetTp to "try_from"]?.let { witnessFn ->
                return "$witnessFn(${ctx.receiver})"
            }
        }
        val ofC = dstSimple?.let(::cNumberNamed)?.takeUnless(emitter::crateHasItsOwn)
        if (ofC != null && srcSimple in STDLIB_INT_TYPES) {
            val conversion = callWith(parseRustExpr("${ofC.rustName}::try_from"), ctx.expr.receiver)
            return emitter.renderExpr(conversion, ctx.indent, ctx.selfTypeName)
        }
        if (srcSimple == null || dstSimple == null || srcSimple !in STDLIB_INT_TYPES || dstSimple !in STDLIB_INT_TYPES) {
            return null
        }
        val dstOwner = if (dstSimple == "I128" || dstSimple == "U128") dstSimple else emitter.kotlinBuiltinTypeName(dstSimple)
        val resName = emitter.sourceResultName()
        if (dstSimple in FROM_ONLY_TARGETS_BY_SRC[srcSimple].orEmpty()) {
            ctx.registerCoreSubpkgImport("convert.num", "from")
            return "$resName.Ok<$dstOwner, kotlin.Nothing>($dstOwner.from(${ctx.receiver}))"
        }
        if (srcSimple == dstSimple) {
            return "$resName.Ok<$dstOwner, kotlin.Nothing>(${ctx.receiver})"
        }
        ctx.registerCoreSubpkgImport("convert.num", "tryFrom")
        return "$dstOwner.tryFrom(${ctx.receiver})"
    }
}

private object EarlyIntoIterAndCloneWitnessRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        val emitter = ctx.emitter
        val receiver = ctx.receiver
        if (ctx.expr.turbofish == null &&
            ctx.rawMethod in setOf("cloned", "copied") &&
            ctx.allMethodArgs.isEmpty() &&
            !emitter.hasCrateDeclaredTrait("Iterator")
        ) {
            val expectedIterAdapterTarget =
                (ctx.methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)
                    ?.let { rustResultOkPayloadType(it) ?: it }
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.substringAfterLast('.')
            val wantedAdapter = if (ctx.rawMethod == "cloned") "Cloned" else "Copied"
            if (expectedIterAdapterTarget == wantedAdapter) {
                val subpkg = if (ctx.rawMethod == "cloned") "iter.adapters.cloned" else "iter.adapters.copied"
                ctx.registerCoreSubpkgImport(subpkg, wantedAdapter)
                return "$wantedAdapter($receiver)"
            }
        }
        if (receiver.endsWith(".iterator()") && ctx.expr.turbofish == null) {
            val baseIterable = receiver.removeSuffix(".iterator()")
            if (ctx.rawMethod in setOf("cloned", "copied") && ctx.allMethodArgs.isEmpty()) {
                return baseIterable
            }
            if (ctx.rawMethod == "map" && ctx.allMethodArgs.size == 1) {
                val cbArg = emitter.renderExpr(ctx.allMethodArgs[0], ctx.indent, ctx.selfTypeName)
                return "$baseIterable.map($cbArg)"
            }
        }
        if (ctx.rawMethod == "find" && ctx.allMethodArgs.size == 1 && ctx.expr.turbofish == null && !emitter.hasCrateDeclaredTrait("Iterator")) {
            val innerCall = emitter.unwrapParenOrGroupExpr(ctx.effectiveReceiverExpr) as? Expr.MethodCall
            if (innerCall != null && innerCall.method.cleanIdent() == "by_ref" && innerCall.args.isEmpty()) {
                val baseTy = emitter.inferExprRenderedType(innerCall.receiver, ctx.selfTypeName)?.removeSuffix("?")?.trim()
                val elemTy = baseTy?.asKotlinRenderedType()?.singleArgOf("ArrayDeque")?.trim()
                if (!elemTy.isNullOrEmpty() && !emitter.hasOutOfScopeTypeNames(elemTy)) {
                    val baseRendered = emitter.renderExpr(innerCall.receiver, ctx.indent, ctx.selfTypeName)
                    val baseAtom = if (emitter.isAtomicPostfixReceiver(innerCall.receiver, baseRendered)) baseRendered else "($baseRendered)"
                    val foundVar = "foundItem${emitter.closureLabelCounter++}"
                    val curVar = "curItem${emitter.closureLabelCounter++}"
                    val prevClosureInferred = emitter.currentClosureInferredParamTypes
                    val predExpr =
                        try {
                            emitter.currentClosureInferredParamTypes = mapOf(0 to elemTy)
                            emitter.renderExpr(ctx.allMethodArgs[0], ctx.indent, ctx.selfTypeName)
                        } finally {
                            emitter.currentClosureInferredParamTypes = prevClosureInferred
                        }
                    return "run { var $foundVar: $elemTy? = null; while ($baseAtom.isNotEmpty()) { val $curVar = $baseAtom.removeFirst(); if (($predExpr)($curVar)) { $foundVar = $curVar; break } }; $foundVar }"
                }
            }
        }
        if (ctx.nonUnitArgs.isNotEmpty() || ctx.expr.turbofish != null) return null
        if (ctx.rawMethod == "enumerate") {
            val recvHead =
                ctx.inferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.substringAfterLast('.')
            val isKotlinStdIterator =
                recvHead in setOf("Iterator", "MutableIterator", "ListIterator", "MutableListIterator") &&
                    (
                        ctx.inferredRecvTy?.startsWith("kotlin.collections.") == true ||
                            ("Iterator" !in emitter.inspector.declaredTraitsByName && !emitter.hasCrateDeclaredTrait("Iterator"))
                    )
            if (isKotlinStdIterator) {
                return "${ctx.recvAtom}.asSequence().mapIndexed { index, item -> Pair(index, item) }"
            }
        }
        if (ctx.rawMethod == "next") {
            val recvHead =
                ctx.inferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.substringAfterLast('.')
            val isRustCoreIteratorTrait =
                recvHead == "Iterator" &&
                    ctx.inferredRecvTy?.startsWith("kotlin.collections.") != true &&
                    ("Iterator" in emitter.inspector.declaredTraitsByName || emitter.hasCrateDeclaredTrait("Iterator"))
            val isKotlinIteratorTypeParam =
                !emitter.hasCrateDeclaredTrait("Iterator") &&
                    recvHead != null &&
                    recvHead in emitter.activeTypeParamNames &&
                    recvHead != "IntoIter" &&
                    recvHead !in emitter.currentTraitAssocParamNames &&
                    emitter.currentTypeParamTraitBounds[recvHead].orEmpty().any {
                        it in setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator", "FusedIterator", "TrustedLen")
                    }
            if ((recvHead in setOf("Iterator", "MutableIterator", "ListIterator", "MutableListIterator") && !isRustCoreIteratorTrait) ||
                isKotlinIteratorTypeParam ||
                ctx.receiver in emitter.currentMutListIterLocals
            ) {
                val unwrappedRecv = emitter.unwrapParenOrGroupExpr(ctx.expr.receiver)
                val recvAtom = ctx.recvAtom
                return if (unwrappedRecv is Expr.Path || unwrappedRecv is Expr.Field) {
                    "if ($recvAtom.hasNext()) $recvAtom.next() else null"
                } else {
                    "$recvAtom.let { if (it.hasNext()) it.next() else null }"
                }
            }
        }
        if (ctx.rawMethod == "into_iter") {
            if (receiver in emitter.currentIterableLocals) return "$receiver.iterator()"
            if (!emitter.isKnownNullableOptionExpr(ctx.expr.receiver, receiver, ctx.selfTypeName) &&
                !emitter.hasDeclaredOptionEnum() &&
                "IntoIterator" !in emitter.inspector.declaredTraitsByName &&
                !emitter.hasCrateDeclaredTrait("IntoIterator")
            ) {
                val recvTy = ctx.inferredRecvTy
                if (recvTy != null &&
                    (
                        recvTy == "TokenStream" ||
                            recvTy.endsWith(".TokenStream") ||
                            recvTy.endsWith("Array") ||
                            INTO_ITER_COLLECTION_PREFIXES.any(recvTy::startsWith)
                    )
                ) {
                    return "ArrayDeque(($receiver).toList())"
                }
                if (
                    (
                        recvTy?.headKotlinTypePath()?.simpleKotlinTypeName() == "Vec" ||
                            receiver.startsWith("Vec.") ||
                            receiver.startsWith("fromIteratorFromIterVecT(") ||
                            ctx.isVecReceiver
                    ) &&
                    "Vec" !in emitter.inspector.declaredTypeNames
                ) {
                    val expectedCandidates = listOfNotNull(ctx.methodEntryParseTarget, emitter.currentEnclosingReturnRenderedType)
                    val wantsArrayDeque =
                        expectedCandidates.any { cand ->
                            val cleanCand = cand.removeSuffix("?").trim()
                            cleanCand.startsWith("ArrayDeque<") ||
                                rustResultTypeArguments(cleanCand)?.first?.trim()?.startsWith("ArrayDeque<") == true
                        }
                    if (wantsArrayDeque) {
                        return "ArrayDeque(($receiver).asSlice())"
                    }
                }
            }
        }
        if (ctx.rawMethod in setOf("iter", "iter_mut") && ctx.allMethodArgs.isEmpty() && ctx.expr.turbofish == null) {
            val recvTy = ctx.inferredRecvTy?.removePrefix("kotlin.")?.trim()
            if (recvTy != null && (recvTy in PRIMITIVE_ARRAY_TYPES || recvTy.endsWith("Array"))) {
                return "ArrayDeque(($receiver).toList())"
            }
            if (recvTy != null &&
                !recvTy.endsWith("Array") &&
                INTO_ITER_COLLECTION_PREFIXES.none(recvTy::startsWith)
            ) {
                val ownerSimple = recvTy.simpleKotlinTypeName()
                val methodKt = rustFunctionIdentToKotlin(ctx.rawMethod)
                val hasDirectIter =
                    methodKt in emitter.inspector.instanceMethodsByType[ownerSimple].orEmpty() ||
                        emitter
                            .sameFileUniqueImplMethod(ownerSimple, ctx.rawMethod)
                            ?.first
                            ?.sig
                            ?.hasSelfReceiver() == true ||
                        emitter.hasCrossFileDirectReceiverMethod(ownerSimple, methodKt, ctx.rawMethod)
                if (!hasDirectIter) {
                    val derefTarget = emitter.resolveDirectDerefTarget(recvTy)
                    if (derefTarget != null &&
                        (derefTarget.endsWith("Array") || INTO_ITER_COLLECTION_PREFIXES.any(derefTarget::startsWith))
                    ) {
                        return "ArrayDeque(($receiver).deref().toList())"
                    }
                }
            }
        }
        if (ctx.rawMethod == "clone" && ctx.nonUnitArgs.isEmpty()) {
            emitter.currentTypedLocals[receiver]?.let { recvTy ->
                emitter.currentTypeParamWitnessCalls[recvTy to "clone"]?.let { return "$it($receiver)" }
            }
            val recvOwner =
                ctx.localOrInferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
            if (recvOwner in STDLIB_SINGLE_ARG_DEREF_GUARDS && recvOwner !in emitter.inspector.declaredTypeNames) {
                return "$receiver.deref().clone()"
            }
        }
        return null
    }

    private val INTO_ITER_COLLECTION_PREFIXES: List<String>
        get() = activeRules().stringList("intoIterCollectionPrefixes")
}

private object SynAndStringParseMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if (ctx.rawMethod != "parse" || ctx.nonUnitArgs.isNotEmpty()) return null
        val emitter = ctx.emitter
        val expr = ctx.expr
        val receiver = ctx.receiver
        val turbofish = expr.turbofish
        if (turbofish != null && turbofish.args.size == 1) {
            val tfType = expr.firstTurbofishTypeArg() ?: return null
            val renderedTfTy = emitter.renderType(tfType, ctx.selfTypeName).trim()
            emitter.tryRenderStringPrimitiveParse(expr, receiver, renderedTfTy, ctx.selfTypeName)?.let { return it }
            emitter.tryRenderStringFromStrParse(expr, receiver, renderedTfTy, ctx.selfTypeName)?.let { return it }
            if (renderedTfTy.endsWith("?")) {
                return tryRenderOptionalSynParse(ctx, renderedTfTy)
            }
            val localRecvTy = ctx.localOrInferredRecvTy
            val recvTyBase = localRecvTy?.substringAfterLast('.')?.trim()
            if ((recvTyBase == "ParseStream" || recvTyBase == "ParseBuffer") && isConcreteSynParseTarget(emitter, renderedTfTy)) {
                return "$receiver.parse($renderedTfTy::parse)"
            }
            return null
        }
        if (turbofish == null) {
            val inferredPrimitiveTarget =
                (ctx.methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)
                    ?.let { rustResultOkPayloadType(it) ?: it }
                    ?.removeSuffix("?")
                    ?.trim()
            emitter.tryRenderStringPrimitiveParse(expr, receiver, inferredPrimitiveTarget, ctx.selfTypeName)?.let { return it }
            emitter.tryRenderStringFromStrParse(expr, receiver, inferredPrimitiveTarget, ctx.selfTypeName)?.let { return it }
            val containerElemTarget =
                inferredPrimitiveTarget
                    ?.asKotlinRenderedType()
                    ?.takeIf { it.simpleName in setOf("ArrayDeque", "List", "MutableList", "Vec", "Iterator") && it.typeArgs.isNotEmpty() }
                    ?.typeArgs
                    ?.firstOrNull()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it != "*" }
            if (containerElemTarget != null) {
                emitter.tryRenderStringFromStrParse(expr, receiver, containerElemTarget, ctx.selfTypeName)?.let { return it }
            }
            if (ctx.methodEntryParseTarget?.endsWith("?") == true) {
                tryRenderOptionalSynParse(ctx, ctx.methodEntryParseTarget)?.let { return it }
            }
            val nonNullParseTarget = ctx.methodEntryParseTarget?.takeIf { !it.endsWith("?") }
            val matchedParseWitness =
                (nonNullParseTarget?.let { emitter.currentTypeParamWitnessCalls[it to "parse"] })
                    ?: emitter.currentTypeParamWitnessCalls.entries
                        .mapNotNull { if (it.key.second == "parse") it.value else null }
                        .distinct()
                        .singleOrNull()
            if (matchedParseWitness != null) return "$receiver.parse($matchedParseWitness)"
            val concreteTarget = nonNullParseTarget?.takeIf { isConcreteSynParseTarget(emitter, it) }
            if (concreteTarget != null) return "$receiver.parse($concreteTarget::parse)"
        }
        return null
    }

    private fun tryRenderOptionalSynParse(ctx: MethodCallLoweringContext, optionalTarget: String): String? {
        val emitter = ctx.emitter
        val optInner = optionalTarget.removeSuffix("?").trim()
        val peekTok = emitter.resolveOptionalSynParsePeekToken(optInner) ?: return null
        if (optInner in emitter.activeTypeParamNames || optInner in KOTLIN_STDLIB_SHADOWED_IMPORTS) return null
        return emitter.renderOptionalSynParseExpr(ctx.receiver, peekTok, optInner)
    }

    private fun isConcreteSynParseTarget(emitter: KotlinJ2KEmitter, target: String): Boolean =
        target.isNotEmpty() &&
            target != "TokenStream" &&
            target !in emitter.activeTypeParamNames &&
            target !in KOTLIN_STDLIB_SHADOWED_IMPORTS &&
            target.all { it.isLetterOrDigit() || it == '_' || it == '.' }
}

private object TaggedOptionMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        val emitter = ctx.emitter
        if (emitter.hasDeclaredOptionEnum() || ctx.expr.turbofish != null) return null
        val receiver = ctx.receiver
        if (!emitter.isKnownTaggedOptionExpr(ctx.expr.receiver, receiver, ctx.selfTypeName)) return null
        val recvTy =
            (emitter.currentTypedLocals[receiver] ?: emitter.inferExprRenderedType(ctx.expr.receiver, ctx.selfTypeName))?.trim()
        val payloadTy = taggedOptionPayloadType(recvTy)
        val rawMethod = ctx.rawMethod
        val args = ctx.allMethodArgs
        val recvAtom = ctx.recvAtom
        val optName = emitter.sourceOptionName()
        val isPlace =
            receiver.all { it.isLetterOrDigit() || it == '_' || it == '.' } &&
                (ctx.expr.receiver is Expr.Field || (ctx.expr.receiver is Expr.Path && receiver != "cell"))

        fun renderArgWithTarget(argExpr: Expr, targetTy: String?): String =
            emitter.withExpectedTargetAndKind(targetTy, targetTy?.removeSuffix("?")?.let(emitter::resolveNumericKind)) {
                emitter.renderExpr(argExpr, ctx.indent, ctx.selfTypeName)
            }

        fun renderClosureWithPayloadBinding(argExpr: Expr, targetTy: String? = null): String {
            val unwrapped = emitter.unwrapParenOrGroupExpr(argExpr)
            if (unwrapped is Expr.Closure && payloadTy != null) {
                val singlePat =
                    unwrapped.inputs
                        .toList()
                        .singleOrNull()
                        ?.let(emitter::unwrapTransparentPat) as? Pat.Ident
                val rawParam =
                    singlePat
                        ?.ident
                        ?.toString()
                        ?.removePrefix("r#")
                        ?.takeIf { it.isNotEmpty() && it != "_" }
                if (rawParam != null) {
                    val ktParam = rustValueIdentToKotlin(rawParam)
                    val prevTyped = emitter.currentTypedLocals
                    val prevNullable = emitter.currentNullableLocals
                    emitter.currentTypedLocals = prevTyped + (ktParam to payloadTy)
                    if (payloadTy.endsWith("?")) {
                        emitter.currentNullableLocals = prevNullable + ktParam
                    }
                    return try {
                        renderArgWithTarget(argExpr, targetTy)
                    } finally {
                        emitter.currentTypedLocals = prevTyped
                        emitter.currentNullableLocals = prevNullable
                    }
                }
            }
            val rawRendered = renderArgWithTarget(argExpr, targetTy)
            return emitter.wrapMapCallbackArg(argExpr, rawRendered)
        }

        return when {
            rawMethod == "is_some" && args.isEmpty() -> "$recvAtom.isSome()"
            rawMethod == "is_none" && args.isEmpty() -> "$recvAtom.isNone()"
            rawMethod == "is_some_and" && args.size == 1 -> "$recvAtom.isSomeAnd(${renderClosureWithPayloadBinding(args[0], "Boolean")})"
            rawMethod == "is_none_or" && args.size == 1 -> "$recvAtom.isNoneOr(${renderClosureWithPayloadBinding(args[0], "Boolean")})"
            rawMethod == "unwrap" && args.isEmpty() -> "$recvAtom.unwrap()"
            rawMethod == "unwrap_unchecked" && args.isEmpty() -> "$recvAtom.unwrapUnchecked()"
            rawMethod == "expect" && args.size == 1 -> "$recvAtom.expect(${renderArgWithTarget(args[0], "String")})"
            rawMethod == "unwrap_or" && args.size == 1 -> "$recvAtom.unwrapOr(${renderArgWithTarget(args[0], payloadTy)})"
            rawMethod == "unwrap_or_else" && args.size == 1 -> "$recvAtom.unwrapOrElse(${renderArgWithTarget(args[0], payloadTy)})"
            rawMethod == "unwrap_or_default" && args.isEmpty() -> {
                val targetPayload = payloadTy ?: ctx.methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType
                val defaultExpr = emitter.resolveDefaultTraitExpr(targetPayload)
                if (defaultExpr != null) "$recvAtom.unwrapOr($defaultExpr)" else "$recvAtom.unwrapOrDefault()"
            }
            (rawMethod == "or" || rawMethod == "xor" || rawMethod == "and") && args.size == 1 ->
                "$recvAtom.$rawMethod(${renderArgWithTarget(args[0], recvTy)})"
            rawMethod == "or_else" && args.size == 1 -> "$recvAtom.orElse(${renderArgWithTarget(args[0], recvTy)})"
            rawMethod == "filter" && args.size == 1 -> "$recvAtom.filter(${renderClosureWithPayloadBinding(args[0], "Boolean")})"
            rawMethod == "as_ref" && args.isEmpty() -> {
                emitter.recordMemberResolvedCoreExt("asRef")
                "$recvAtom.asRef()"
            }
            rawMethod == "as_mut" && args.isEmpty() -> "$recvAtom.asMut()"
            (rawMethod == "cloned" || rawMethod == "clone") && args.isEmpty() && emitter.isRenderedRustOwnedString(payloadTy) -> {
                emitter.recordMemberResolvedCoreExt("clone")
                "$recvAtom.map { it.clone() }"
            }
            (rawMethod == "copied" || rawMethod == "cloned" || rawMethod == "clone") && args.isEmpty() -> recvAtom
            rawMethod == "take" && args.isEmpty() -> {
                val noneTypeArg = if (payloadTy != null && isUsableExplicitResultTypeArg(payloadTy)) "<$payloadTy>" else ""
                if (isPlace) "$receiver.also { $receiver = $optName.None$noneTypeArg() }" else "$recvAtom.take()"
            }
            rawMethod == "replace" && args.size == 1 -> {
                val renderedVal = renderArgWithTarget(args[0], payloadTy)
                val someTypeArg =
                    if (payloadTy != null && isUsableExplicitResultTypeArg(payloadTy)) {
                        "<$payloadTy>"
                    } else if (renderedVal == "null") {
                        "<Any?>"
                    } else {
                        ""
                    }
                if (isPlace) "$receiver.also { $receiver = $optName.Some$someTypeArg($renderedVal) }" else "$recvAtom.replace($renderedVal)"
            }
            rawMethod == "flatten" && args.isEmpty() -> {
                if (isTaggedCoreOptionRenderedType(payloadTy)) {
                    val innerPayload = taggedOptionPayloadType(payloadTy)
                    val innerArg = if (innerPayload != null && isUsableExplicitResultTypeArg(innerPayload)) "<$innerPayload>" else ""
                    "$recvAtom.unwrapOr($optName.None$innerArg())"
                } else {
                    "$recvAtom.unwrapOr(null)"
                }
            }
            rawMethod == "map" && args.size == 1 -> {
                val expectedOuter = ctx.methodEntryParseTarget
                val expectedCbTarget = taggedOptionPayloadType(expectedOuter)
                val cb = renderClosureWithPayloadBinding(args[0], expectedCbTarget)
                val closureExpr = emitter.unwrapParenOrGroupExpr(args[0]) as? Expr.Closure
                val inferredCbTy =
                    if (closureExpr != null && payloadTy != null) {
                        emitter.inferTaggedOptionClosureReturnType(closureExpr, payloadTy, ctx.selfTypeName)
                    } else {
                        null
                    }
                val keepsTaggedOption =
                    expectedCbTarget != null ||
                        (inferredCbTy != null && emitter.requiresTaggedOptionForInnerType(inferredCbTy))
                if (keepsTaggedOption) {
                    "$recvAtom.map($cb)"
                } else {
                    "$recvAtom.mapOr(null, $cb)"
                }
            }
            rawMethod == "and_then" && args.size == 1 -> {
                val expectedOuter = ctx.methodEntryParseTarget
                val cb = renderClosureWithPayloadBinding(args[0], expectedOuter)
                val closureExpr = emitter.unwrapParenOrGroupExpr(args[0]) as? Expr.Closure
                val inferredCbTy =
                    if (closureExpr != null && payloadTy != null) {
                        emitter.inferTaggedOptionClosureReturnType(closureExpr, payloadTy, ctx.selfTypeName)
                    } else {
                        null
                    }
                if (isTaggedCoreOptionRenderedType(expectedOuter) || isTaggedCoreOptionRenderedType(inferredCbTy)) {
                    "$recvAtom.andThen($cb)"
                } else {
                    "$recvAtom.mapOr(null, $cb)"
                }
            }
            rawMethod == "map_or" && args.size == 2 -> {
                val defText = renderArgWithTarget(args[0], ctx.methodEntryParseTarget)
                val cb = renderClosureWithPayloadBinding(args[1], ctx.methodEntryParseTarget)
                "$recvAtom.mapOr($defText, $cb)"
            }
            rawMethod == "map_or_else" && args.size == 2 -> {
                val defFn = renderArgWithTarget(args[0], ctx.methodEntryParseTarget)
                val cb = renderClosureWithPayloadBinding(args[1], ctx.methodEntryParseTarget)
                "$recvAtom.mapOrElse($defFn, $cb)"
            }
            rawMethod == "ok_or" && args.size == 1 && emitter.usesTaggedCoreResult() -> {
                val expectedErr = emitter.resolveEnclosingResultTypeArguments(ctx.methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)?.second
                "$recvAtom.okOr(${renderArgWithTarget(args[0], expectedErr)})"
            }
            rawMethod == "ok_or_else" && args.size == 1 && emitter.usesTaggedCoreResult() -> {
                val expectedErr = emitter.resolveEnclosingResultTypeArguments(ctx.methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)?.second
                "$recvAtom.okOrElse(${renderArgWithTarget(args[0], expectedErr)})"
            }
            else -> null
        }
    }
}

private object StringProviderMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        val emitter = ctx.emitter
        val receiverType = ctx.localOrInferredRecvTy
        val ownedString = emitter.isRenderedRustOwnedString(receiverType)
        if (ctx.nonUnitArgs.isEmpty() && ctx.expr.turbofish == null &&
            emitter.isStdOsStringCopy(receiverType, ctx.cleanMethod)
        ) {
            return "${ctx.recvAtom}.toOsString()"
        }
        if (ownedString && ctx.cleanMethod == "cloned" && ctx.nonUnitArgs.isEmpty() &&
            ctx.expr.turbofish == null && emitter.isKnownNullableOptionExpr(ctx.expr.receiver, ctx.receiver, ctx.selfTypeName)
        ) {
            return "${ctx.recvAtom}?.clone()"
        }
        if (ctx.cleanMethod == "into_string" && ctx.nonUnitArgs.isEmpty() && ctx.expr.turbofish == null &&
            emitter.isRenderedStdOsType(receiverType, "OsString")
        ) {
            val owner = emitter.bindOrQualifyResolvedCrossSymbol(emitter.headerContext.ownedRustStringPath())
            return "${ctx.recvAtom}.intoString().map { text -> $owner.from(text) }"
        }
        if (ctx.cleanMethod == "push" && ownedString) {
            val argument = ctx.nonUnitArgs.singleOrNull() ?: return null
            val rendered = emitter.renderExpr(argument, ctx.indent, ctx.selfTypeName)
            val text = emitter.renderRuntimeRustCharText(argument, rendered, ctx.selfTypeName)
            if (text != null) return "${ctx.recvAtom}.pushStr($text)"
        }
        if (ctx.cleanMethod == "get" && ctx.expr.turbofish == null) {
            val map = receiverType.asKotlinRenderedType()
            val key = ctx.nonUnitArgs.singleOrNull()
            if (map?.headPath in setOf("Map", "MutableMap", "kotlin.collections.Map", "kotlin.collections.MutableMap") &&
                emitter.isRenderedRustOwnedString(map?.typeArgs?.firstOrNull()) && key != null &&
                emitter.isRenderedRustStr(emitter.inferExprRenderedType(key, ctx.selfTypeName))
            ) {
                val owner = emitter.bindOrQualifyResolvedCrossSymbol(emitter.headerContext.ownedRustStringPath())
                return "${ctx.recvAtom}.get($owner.from(${emitter.renderExpr(key, ctx.indent, ctx.selfTypeName)}))"
            }
        }
        if (ctx.nonUnitArgs.isEmpty() && ctx.expr.turbofish == null && (ownedString || emitter.isRenderedRustStr(receiverType))) {
            val text = if (ownedString) "${ctx.recvAtom}.asStr()" else ctx.recvAtom
            if (ownedString && ctx.cleanMethod in RUST_STR_BORROWED_TRIM_METHODS) {
                return "$text.${rustFunctionIdentToKotlin(ctx.cleanMethod)}()"
            }
            val kotlinCaseMethod = RUST_STR_OWNED_CASE_METHODS[ctx.cleanMethod]
            if (kotlinCaseMethod != null) {
                val owner = emitter.bindOrQualifyResolvedCrossSymbol(emitter.headerContext.ownedRustStringPath())
                return "$owner.from($text.$kotlinCaseMethod())"
            }
        }
        if ((ctx.cleanMethod == "to_string" || ctx.cleanMethod == "to_owned") &&
            ctx.nonUnitArgs.isEmpty() &&
            ctx.expr.turbofish == null
        ) {
            emitter.renderRustStringCopy(ctx.expr.receiver, ctx.receiver, receiverType, ctx.cleanMethod)?.let { return it }
            if (ctx.cleanMethod == "to_string" && emitter.isRenderedRustParseIntError(receiverType)) {
                val owner = emitter.bindOrQualifyResolvedCrossSymbol(emitter.headerContext.ownedRustStringPath())
                return "$owner.from(buildString { ${ctx.recvAtom}.fmt(this) })"
            }
            if (ctx.cleanMethod == "to_string" &&
                (
                    emitter.hasRustToStringReceiver(receiverType) ||
                        emitter.isRustOwnedStringType(emitter.sourceReceiverMethodReturn(ctx.expr.receiver, ctx.cleanMethod))
                )
            ) {
                return "${ctx.recvAtom}.$RUST_TO_STRING_METHOD()"
            }
        }
        if (ctx.cleanMethod != "as_ptr" || ctx.nonUnitArgs.isNotEmpty() || ctx.expr.turbofish != null) return null
        val recvTy = ctx.inferredRecvTy?.removePrefix("kotlin.")?.trim() ?: return null
        return when (recvTy) {
            "String" -> {
                ctx.registerCoreSubpkgImport("mem", "asPtr")
                ctx.emitter.recordCoreExtTargetPkg("asPtr", "${ctx.coreNs}.mem")
                "${ctx.recvAtom}.encodeToByteArray().asPtr()"
            }
            "ByteArray", "UByteArray" -> {
                ctx.registerCoreSubpkgImport("mem", "asPtr")
                ctx.emitter.recordCoreExtTargetPkg("asPtr", "${ctx.coreNs}.mem")
                "${ctx.recvAtom}.asPtr()"
            }
            else -> null
        }
    }
}

private object NullableOptionAsDerefRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if (ctx.cleanMethod !in setOf("as_deref", "as_deref_mut") ||
            ctx.nonUnitArgs.isNotEmpty() ||
            ctx.expr.turbofish != null ||
            ctx.emitter.hasDeclaredOptionEnum()
        ) {
            return null
        }
        if (ctx.emitter.expressionTypes?.isOptionalSlice(ctx.expr.receiver) == true) return ctx.receiver
        if (ctx.cleanMethod == "as_deref" && "Vec" !in ctx.emitter.inspector.declaredTypeNames && ctx.emitter.expressionTypes?.isOptionalVec(ctx.expr.receiver) == true) {
            return "${ctx.recvAtom}?.asSlice()"
        }
        val rawRecvTy = ctx.emitter.inferExprRenderedType(ctx.expr.receiver, ctx.selfTypeName)?.trim()
        val isNullableRecv =
            rawRecvTy?.endsWith("?") == true ||
                ctx.emitter.isKnownNullableOptionExpr(ctx.expr.receiver, ctx.receiver, ctx.selfTypeName)
        if (!isNullableRecv || taggedOptionPayloadType(rawRecvTy) != null) return null
        val innerTy = ctx.inferredRecvTy?.trim() ?: return null
        if (innerTy.headKotlinTypePath() == "CString") return null
        if (isArrayOrListType(innerTy)) return ctx.receiver
        return ctx.emitter.resolveDirectDerefTarget(innerTy)?.let { "${ctx.recvAtom}?.deref()" }
    }
}

private val RECEIVER_FIRST_METHOD_RULES: List<MethodLoweringRule> =
    listOf(
        RawPointerMethodCallRule,
        StringProviderMethodRule,
        EarlyPrimitiveAndBitsMethodRule,
        TaggedOptionMethodRule,
        NullableOptionAsDerefRule,
        DeclarativePreArgMethodRule,
        DisambiguatedTraitArgMethodCallRule,
        TryIntoStdlibIntegerMethodRule,
        EarlyIntoIterAndCloneWitnessRule,
        SynAndStringParseMethodRule,
    )

private object PostArgArithmeticAndHashRule : MethodLoweringRule() {
    private val HASHER_WRITE_METHODS =
        wordSet("write write_u8 write_u16 write_u32 write_u64 write_u128 write_usize write_i8 write_i16 write_i32 write_i64 write_i128 write_isize write_str write_length_prefix")

    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        val hasherState = ctx.emitter.currentHasherStateParam
        if (hasherState != null &&
            (ctx.rawMethod == "hash" || (ctx.receiver == hasherState && ctx.rawMethod in HASHER_WRITE_METHODS)) &&
            ctx.renderedValueArgs.size == 1 &&
            (ctx.rawMethod != "hash" || ctx.renderedValueArgs[0] == hasherState) &&
            ctx.typeArgs.isEmpty()
        ) {
            val hashedArg = if (ctx.rawMethod == "hash") ctx.receiver else ctx.renderedValueArgs[0]
            return "$hasherState = 31 * $hasherState + ($hashedArg).hashCode()"
        }
        if (hasherState == null &&
            ctx.rawMethod == "hash" &&
            ctx.renderedValueArgs.size == 1 &&
            ctx.typeArgs.isEmpty()
        ) {
            if (ctx.emitter.currentStandaloneImplTraitPath?.lastIdentText() == "Hash") {
                return "(${ctx.receiver}).hashCode()"
            }
            val cleanRecv = ctx.localOrInferredRecvTy?.removeSuffix("?")?.trim()
            val unwrappedRecvExpr = ctx.emitter.unwrapParenOrGroupExpr(ctx.expr.receiver)
            val isLiteralRecv =
                (unwrappedRecvExpr as? Expr.Lit)?.lit?.let { lit ->
                    lit is Lit.Int || lit is Lit.Float || lit is Lit.Char
                } == true
            val recvLocalName = ctx.emitter.extractSingleSegmentLocalKotlinName(unwrappedRecvExpr)
            val hasBuiltinCoreHash =
                ctx.emitter.inferExprNumericKind(ctx.expr.receiver, ctx.selfTypeName) != null ||
                    cleanRecv?.let(ctx.emitter::resolveNumericKind) != null ||
                    cleanRecv?.headKotlinTypePath() in setOf("Boolean", "Char", "String", "Unit", "ConstPtr", "MutPtr", "U128", "I128", "Pair", "Triple", "List", "MutableList") ||
                    isLiteralRecv ||
                    (recvLocalName != null && recvLocalName in ctx.emitter.currentDefaultPrimitiveLitLocals) ||
                    (cleanRecv == null && ctx.emitter.importedSimpleNameToPkg["Hash"]?.endsWith(".hash") == true)
            if (hasBuiltinCoreHash) {
                CoreIntrinsicLowering.registerCoreImport(ctx.emitter, "${ctx.coreNs}.hash.hash")
                return null
            }
        }
        return null
    }
}

private object ConcreteNumericDispatchMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? =
        ctx.emitter.renderConcreteNumericMethodCall(
            expr = ctx.expr,
            receiver = ctx.receiver,
            rawMethod = ctx.rawMethod,
            nonUnitArgs = ctx.allMethodArgs,
            renderedValueArgs = ctx.renderedValueArgs,
            typeArgs = ctx.typeArgs,
            indent = ctx.indent,
            selfTypeName = ctx.selfTypeName,
        )
}

private object DeclarativePostArgMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        val emitter = ctx.emitter
        val args = ctx.renderedValueArgs
        val receiver = ctx.receiver
        val noTypeArgs = ctx.typeArgs.isEmpty()
        if (ctx.rawMethod in setOf("wrapping_add_signed", "wrapping_sub_signed") &&
            args.size == 1 &&
            noTypeArgs &&
            emitter.headerContext.packageName?.startsWith("${ctx.coreNs}.num") != true
        ) {
            val recvKind =
                ctx.inferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.let(emitter::resolveNumericKind)
                    ?: emitter.inferExprNumericKind(ctx.effectiveReceiverExpr, ctx.selfTypeName)
            val argKind =
                ctx.allMethodArgs.firstOrNull()?.let { emitter.inferExprNumericKind(it, ctx.selfTypeName) }
            val effectiveKind =
                recvKind ?: when (argKind) {
                    NumericKind.I8 -> NumericKind.U8
                    NumericKind.I16 -> NumericKind.U16
                    NumericKind.I32 -> NumericKind.I32
                    NumericKind.I64 -> NumericKind.U64
                    NumericKind.ISIZE -> NumericKind.USIZE
                    else -> null
                }
            if (effectiveKind != null && effectiveKind.isIntegerNumericKind()) {
                val op = if (ctx.rawMethod == "wrapping_add_signed") "+" else "-"
                val a0 = args[0]
                return when (effectiveKind) {
                    NumericKind.I32, NumericKind.I64 -> "(${ctx.recvAtom} $op ($a0))"
                    NumericKind.U32 -> "(${ctx.recvAtom} $op ($a0).toUInt())"
                    NumericKind.U64 -> "(${ctx.recvAtom} $op ($a0).toULong())"
                    NumericKind.USIZE -> "(${ctx.recvAtom} $op ($a0).toUsize())"
                    NumericKind.U8 -> "((${ctx.recvAtom}.toInt() $op ($a0).toInt()).toUByte())"
                    NumericKind.U16 -> "((${ctx.recvAtom}.toInt() $op ($a0).toInt()).toUShort())"
                    NumericKind.I8 -> "((${ctx.recvAtom}.toInt() $op ($a0).toInt()).toByte())"
                    NumericKind.I16 -> "((${ctx.recvAtom}.toInt() $op ($a0).toInt()).toShort())"
                    else -> "(${ctx.recvAtom} $op ($a0))"
                }
            }
        }
        if (noTypeArgs && args.isEmpty() && ctx.rawMethod == "chars" && emitter.headerContext.scalarChar &&
            ctx.inferredRecvTy?.removeSuffix("?")?.trim() in setOf("String", "CharSequence")
        ) {
            CoreIntrinsicLowering.registerCoreImport(emitter, "${ctx.coreNs}.char.RustChar")
            val sTmp = "scStr${emitter.closureLabelCounter++}"
            val outTmp = "scOut${emitter.closureLabelCounter++}"
            val iTmp = "scIdx${emitter.closureLabelCounter++}"
            val hiTmp = "scHi${emitter.closureLabelCounter++}"
            val loTmp = "scLo${emitter.closureLabelCounter++}"
            val i0 = ctx.indent
            val i1 = "$i0    "
            val i2 = "$i1    "
            val i3 = "$i2    "
            return buildString {
                append("run {\n")
                append("${i1}val $sTmp = $receiver\n")
                append("${i1}val $outTmp = ArrayDeque<RustChar>($sTmp.length)\n")
                append("${i1}var $iTmp = 0\n")
                append("${i1}while ($iTmp < $sTmp.length) {\n")
                append("${i2}val $hiTmp = $sTmp[$iTmp].code\n")
                append("${i2}if ($hiTmp in 0xD800..0xDBFF && $iTmp + 1 < $sTmp.length && $sTmp[$iTmp + 1].code in 0xDC00..0xDFFF) {\n")
                append("${i3}val $loTmp = $sTmp[$iTmp + 1].code\n")
                append("$i3$outTmp.addLast(RustChar((0x10000 + (($hiTmp - 0xD800) shl 10) + ($loTmp - 0xDC00)).toUInt()))\n")
                append("$i3$iTmp += 2\n")
                append("$i2} else {\n")
                append("$i3$outTmp.addLast(RustChar($hiTmp.toUInt()))\n")
                append("$i3$iTmp += 1\n")
                append("$i2}\n")
                append("$i1}\n")
                append("$i1$outTmp\n")
                append("$i0}")
            }
        }
        if (noTypeArgs && args.isEmpty() && ctx.rawMethod == "char_indices" &&
            ctx.inferredRecvTy?.removeSuffix("?")?.trim() in setOf("String", "CharSequence")
        ) {
            val sTmp = "ciStr${emitter.closureLabelCounter++}"
            val outTmp = "ciOut${emitter.closureLabelCounter++}"
            val iTmp = "ciIdx${emitter.closureLabelCounter++}"
            val bTmp = "ciByte${emitter.closureLabelCounter++}"
            val hiTmp = "ciHi${emitter.closureLabelCounter++}"
            val chTmp = "ciCh${emitter.closureLabelCounter++}"
            val i0 = ctx.indent
            val i1 = "$i0    "
            val i2 = "$i1    "
            val i3 = "$i2    "
            return if (emitter.headerContext.scalarChar) {
                CoreIntrinsicLowering.registerCoreImport(emitter, "${ctx.coreNs}.char.RustChar")
                buildString {
                    append("run {\n")
                    append("${i1}val $sTmp = $receiver\n")
                    append("${i1}val $outTmp = ArrayDeque<Pair<Usize, RustChar>>($sTmp.length)\n")
                    append("${i1}var $iTmp = 0\n")
                    append("${i1}var $bTmp = 0u.toUsize()\n")
                    append("${i1}while ($iTmp < $sTmp.length) {\n")
                    append("${i2}val $hiTmp = $sTmp[$iTmp].code\n")
                    append("${i2}val $chTmp =\n")
                    append("${i3}if ($hiTmp in 0xD800..0xDBFF && $iTmp + 1 < $sTmp.length && $sTmp[$iTmp + 1].code in 0xDC00..0xDFFF) {\n")
                    append("$i3    val cp = 0x10000 + (($hiTmp - 0xD800) shl 10) + ($sTmp[$iTmp + 1].code - 0xDC00)\n")
                    append("$i3    $iTmp += 2\n")
                    append("$i3    RustChar(cp.toUInt())\n")
                    append("$i3} else {\n")
                    append("$i3    $iTmp += 1\n")
                    append("$i3    RustChar($hiTmp.toUInt())\n")
                    append("$i3}\n")
                    append("$i2$outTmp.addLast(Pair($bTmp, $chTmp))\n")
                    append("$i2$bTmp += $chTmp.lenUtf8()\n")
                    append("$i1}\n")
                    append("$i1$outTmp\n")
                    append("$i0}")
                }
            } else {
                buildString {
                    append("run {\n")
                    append("${i1}val $sTmp = $receiver\n")
                    append("${i1}val $outTmp = ArrayDeque<Pair<Usize, Char>>($sTmp.length)\n")
                    append("${i1}var $iTmp = 0\n")
                    append("${i1}var $bTmp = 0\n")
                    append("${i1}while ($iTmp < $sTmp.length) {\n")
                    append("${i2}val $chTmp = $sTmp[$iTmp]\n")
                    append("$i2$outTmp.addLast(Pair($bTmp.toUsize(), $chTmp))\n")
                    append("${i2}val cCode = $chTmp.code\n")
                    append("$i2$bTmp += if (cCode < 0x80) 1 else if (cCode < 0x800) 2 else 3\n")
                    append("$i2$iTmp += 1\n")
                    append("$i1}\n")
                    append("$i1$outTmp\n")
                    append("$i0}")
                }
            }
        }
        val recvSeqHead =
            ctx.inferredRecvTy
                ?.removeSuffix("?")
                ?.trim()
                ?.headKotlinTypePath()
                ?.substringAfterLast('.')
        val isSequenceRecv =
            !emitter.hasCrateDeclaredTrait("Iterator") &&
                (recvSeqHead == "Sequence" || receiver.endsWith(".rustChars()"))
        if (isSequenceRecv && noTypeArgs) {
            when {
                ctx.rawMethod == "next" && args.isEmpty() -> return "${ctx.recvAtom}.firstOrNull()"
                ctx.rawMethod == "next_back" && args.isEmpty() -> return "${ctx.recvAtom}.lastOrNull()"
                ctx.rawMethod == "rev" && args.isEmpty() -> return "${ctx.recvAtom}.toList().asReversed()"
                ctx.rawMethod == "rfold" && args.size == 2 -> return "${ctx.recvAtom}.toList().asReversed().fold(${args[0]}, ${args[1]})"
            }
        }
        val isKotlinIterableRecv =
            !emitter.hasCrateDeclaredTrait("Iterator") &&
                (
                    recvSeqHead == "Iterable" ||
                        (
                            recvSeqHead != null &&
                                recvSeqHead in emitter.activeTypeParamNames &&
                                emitter.currentTypeParamTraitBounds[recvSeqHead].orEmpty().any { it.startsWith("Iterable<") } &&
                                emitter.currentTypeParamTraitBounds[recvSeqHead].orEmpty().none { it.startsWith("Iterator<") }
                        )
                )
        if (isKotlinIterableRecv && noTypeArgs && ctx.rawMethod == "next" && args.isEmpty()) {
            return "${ctx.recvAtom}.firstOrNull()"
        }
        return ctx.tryRenderDeclarativeMethodRules(activeRules().postArgMethodRulesByName, preArg = false)
    }
}

private object FmtAndCollectionTransformRule : MethodLoweringRule() {
    private val RAW_ABI_BYTE_OFFSET_METHODS: Set<String>
        get() = activeRules().words("rawAbiByteOffsetMethods")

    private val LIBRARY_NUMBERS: Set<String> = wordSet("Usize Isize")

    private val COMPARABLE_SCALAR_ELEM_TYPES: Set<String> =
        wordSet("Int UInt Long ULong Byte UByte Short UShort Isize Usize Float Double Char String")

    /** A sum of numbers in a Kotlin collection that are of no type of Kotlin's own, which its `sum()` is for. */
    private fun renderSumOfLibraryNumbers(ctx: MethodCallLoweringContext): String? {
        if (ctx.emitter.headerContext.rawAbiMode || ctx.emitter.hasCrateDeclaredTrait("Iterator")) return null
        val element = ctx.inferredRecvTy?.let { ctx.emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }?.trim()
        val written = ctx.typeArgs.removeSurrounding("<", ">").trim()
        val type = listOf(written, element).firstOrNull { it in LIBRARY_NUMBERS || it?.let(::cNumberNamed)?.takeUnless(ctx.emitter::crateHasItsOwn) != null } ?: return null
        return "${ctx.recvAtom}.fold($type.ZERO) { sum, item -> sum + item }"
    }

    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if (ctx.rawMethod == "collect" && ctx.renderedValueArgs.isEmpty()) return tryRenderCollect(ctx)
        if (ctx.rawMethod == "sum" && ctx.renderedValueArgs.isEmpty()) renderSumOfLibraryNumbers(ctx)?.let { return it }
        if (ctx.rawMethod == "sum" && ctx.renderedValueArgs.isEmpty() && ctx.typeArgs.isNotEmpty()) {
            val recvHead =
                ctx.inferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
            val innerArg =
                ctx.typeArgs
                    .removePrefix("<")
                    .removeSuffix(">")
                    .trim()
            if (innerArg in setOf("Int", "Long", "UInt", "ULong", "Float", "Double") &&
                (recvHead in setOf("List", "MutableList", "Iterable", "Collection", "ArrayDeque") || ctx.receiver.endsWith(")"))
            ) {
                val recvIsKotlinIterable =
                    recvHead in setOf("List", "MutableList", "Iterable", "Collection", "ArrayDeque") ||
                        (ctx.expr.receiver as? Expr.MethodCall)?.method?.cleanIdent() in setOf("map", "filter", "filter_map", "flat_map", "copied", "cloned")
                if (recvIsKotlinIterable) return "${ctx.recvAtom}.sum()"
            }
        }
        if (ctx.typeArgs.isNotEmpty()) return null
        val emitter = ctx.emitter
        val expr = ctx.expr
        val rawMethod = ctx.rawMethod
        val receiver = ctx.receiver
        val args = ctx.renderedValueArgs
        if (rawMethod == "sum" && args.isEmpty()) {
            val elemTy = ctx.inferredRecvTy?.let { emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }?.trim()
            if (elemTy in setOf("Int?", "UInt?", "Long?", "ULong?", "Double?")) {
                return "(${ctx.recvAtom}).let { optElems -> if (optElems.any { it == null }) null else optElems.sumOf { it!! } }"
            }
            val type = elemTy?.takeIf { it.endsWith("?") }?.removeSuffix("?")
            val ofC = type?.let(::cNumberNamed)?.takeUnless(emitter::crateHasItsOwn)
            if (type != null && (type in LIBRARY_NUMBERS || ofC != null)) {
                val owner = if (ofC == null) "" else ".ffi.primitives"
                CoreIntrinsicLowering.registerCoreImport(emitter, "${CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)}$owner.$type")
                return "(${ctx.recvAtom}).let { optElems -> if (optElems.any { it == null }) null else optElems.fold($type.ZERO) { sum, item -> sum + item!! } }"
            }
        }
        if ((rawMethod == "max" || rawMethod == "min") && args.isEmpty()) {
            val elemTy = ctx.inferredRecvTy?.let { emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }?.trim()
            if (elemTy != null) {
                val kotlinFn = if (rawMethod == "max") "maxOrNull" else "minOrNull"
                val baseElemTy = elemTy.removeSuffix("?").trim()
                if (baseElemTy in COMPARABLE_SCALAR_ELEM_TYPES) {
                    return if (elemTy.endsWith("?")) {
                        "(${ctx.recvAtom}).filterNotNull().$kotlinFn()"
                    } else {
                        "(${ctx.recvAtom}).$kotlinFn()"
                    }
                }
            }
        }
        if ((rawMethod == "max" || rawMethod == "min") && args.size == 1) {
            val numericRecvKind =
                ctx.recvNumericKindForMethod
                    ?: emitter.inferExprNumericKind(ctx.expr.receiver, ctx.selfTypeName)
                    ?: ctx.allMethodArgs
                        .singleOrNull()
                        ?.takeIf { emitter.unwrapParenOrGroupExpr(ctx.expr.receiver) is Expr.Lit }
                        ?.let { emitter.inferExprNumericKind(it, ctx.selfTypeName) }
                    ?: emitter.inferredRenderedType(ctx.expr.receiver, ctx.selfTypeName)?.let(emitter::resolveNumericKind)
            if (numericRecvKind != null && numericRecvKind !in setOf(NumericKind.I128, NumericKind.U128, NumericKind.F16, NumericKind.F128)) {
                val helper = if (rawMethod == "max") "maxOf" else "minOf"
                val other = emitter.renderTypedNumericInitializer(ctx.allMethodArgs[0], numericRecvKind, ctx.indent, ctx.selfTypeName)
                return "$helper($receiver, $other)"
            }
        }
        if ((rawMethod == "max" || rawMethod == "min") && args.size == 1 && ctx.recvNumericKindForMethod == null) {
            val recvSimple =
                ctx.localOrInferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.simpleKotlinTypeName()
            val hasDeclaredMaxMin =
                emitter.inspector.instanceMethodsByType.values
                    .any { rawMethod in it } ||
                    emitter.headerContext.crateInstanceMethodKeys.any { it.endsWith(".$rawMethod") }
            if ((recvSimple in emitter.activeTypeParamNames || (recvSimple == null && emitter.activeTypeParamNames.isNotEmpty() && !hasDeclaredMaxMin)) &&
                !emitter.headerContext.rawAbiMode
            ) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.kmCompareValues")
                val arg0 = args[0]
                val op = if (rawMethod == "max") ">=" else "<="
                return "(if (kmCompareValues($receiver, $arg0) $op 0) $receiver else $arg0)"
            }
        }
        if (rawMethod in setOf("lt", "le", "gt", "ge") && args.size == 1 && ctx.recvNumericKindForMethod == null) {
            val recvSimple =
                ctx.localOrInferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.simpleKotlinTypeName()
            val hasDeclaredRelMethod =
                emitter.inspector.instanceMethodsByType.values
                    .any { rawMethod in it } ||
                    emitter.headerContext.crateInstanceMethodKeys.any { it.endsWith(".$rawMethod") }
            if ((recvSimple in emitter.activeTypeParamNames || (recvSimple == null && emitter.activeTypeParamNames.isNotEmpty() && !hasDeclaredRelMethod)) &&
                !emitter.headerContext.rawAbiMode
            ) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.kmCompareValues")
                val op =
                    when (rawMethod) {
                        "lt" -> "<"
                        "le" -> "<="
                        "gt" -> ">"
                        else -> ">="
                    }
                return "(kmCompareValues($receiver, ${args[0]}) $op 0)"
            }
        }
        if (rawMethod == "get_unchecked_mut" &&
            args.isEmpty() &&
            receiver == "this" &&
            ctx.selfTypeName?.headKotlinTypePath()?.simpleKotlinTypeName() != "Pin"
        ) {
            return "this"
        }
        if (rawMethod in setOf("get_unchecked", "get_unchecked_mut") && ctx.allMethodArgs.size == 1) {
            val recvListTy = ctx.localOrInferredRecvTy?.removeSuffix("?")?.trim()
            val arg0Unwrapped = emitter.unwrapParenOrGroupExpr(ctx.allMethodArgs[0])
            val ptrListPointee = rawPointerPointeeType(recvListTy)?.trim()
            if (ptrListPointee != null &&
                (ptrListPointee.startsWith("List<") || ptrListPointee.startsWith("MutableList<")) &&
                arg0Unwrapped !is Expr.Range &&
                args.size == 1
            ) {
                val idxKind = emitter.inferExprNumericKind(ctx.allMethodArgs[0], ctx.selfTypeName)
                if (idxKind != null && idxKind !in setOf(NumericKind.F16, NumericKind.F32, NumericKind.F64, NumericKind.F128)) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.rustDerefPtr")
                    val idxExpr = emitter.renderIndexOf(ctx.allMethodArgs[0], ptrListPointee, ctx.indent, ctx.selfTypeName)
                    return "(rustDerefPtr<$ptrListPointee>(${ctx.recvAtom}))[$idxExpr]"
                }
            }
            val isVecUncheckedRecv =
                recvListTy != null &&
                    recvListTy.asKotlinRenderedType()?.simpleName == "Vec" &&
                    "Vec" !in emitter.inspector.declaredTypeNames
            if (isVecUncheckedRecv && arg0Unwrapped is Expr.Range) {
                if (!emitter.headerContext.rawAbiMode) {
                    val rangeObj = emitter.renderUsizeRangeObject(arg0Unwrapped, ctx.indent, ctx.selfTypeName)
                    return "${ctx.recvAtom}.asSliceRef().getChecked($rangeObj)"
                }
                val startStr = arg0Unwrapped.start?.let { emitter.renderKotlinBound(it, ctx.indent, ctx.selfTypeName) }
                val endStr = arg0Unwrapped.end?.let { emitter.renderKotlinBound(it, ctx.indent, ctx.selfTypeName) }
                val isClosed = arg0Unwrapped.limits is io.github.kotlinmania.syn.RangeLimits.Closed
                return when {
                    startStr == null && endStr == null -> "${ctx.recvAtom}.asSlice()"
                    startStr != null && endStr == null -> {
                        emitter.recordMemberResolvedCoreExt("len")
                        "${ctx.recvAtom}.asSlice().subList($startStr, ${ctx.recvAtom}.len().toIndex())"
                    }
                    startStr == null && endStr != null -> {
                        val endExpr = if (isClosed) "($endStr) + 1" else endStr
                        "${ctx.recvAtom}.asSlice().subList(0, $endExpr)"
                    }
                    else -> {
                        val endExpr = if (isClosed) "($endStr) + 1" else endStr
                        "${ctx.recvAtom}.asSlice().subList($startStr, $endExpr)"
                    }
                }
            }
            if (recvListTy != null && (recvListTy.startsWith("List<") || recvListTy.startsWith("MutableList<"))) {
                if (arg0Unwrapped is Expr.Range) {
                    val startStr = arg0Unwrapped.start?.let { emitter.renderKotlinBound(it, ctx.indent, ctx.selfTypeName) }
                    val endStr = arg0Unwrapped.end?.let { emitter.renderKotlinBound(it, ctx.indent, ctx.selfTypeName) }
                    val isClosed = arg0Unwrapped.limits is io.github.kotlinmania.syn.RangeLimits.Closed
                    return when {
                        startStr == null && endStr == null -> receiver
                        startStr != null && endStr == null -> "${ctx.recvAtom}.subList($startStr, ${ctx.recvAtom}.size)"
                        startStr == null && endStr != null -> {
                            val endExpr = if (isClosed) "($endStr) + 1" else endStr
                            "${ctx.recvAtom}.subList(0, $endExpr)"
                        }
                        else -> {
                            val endExpr = if (isClosed) "($endStr) + 1" else endStr
                            "${ctx.recvAtom}.subList($startStr, $endExpr)"
                        }
                    }
                }
                val idxKind = emitter.inferExprNumericKind(ctx.allMethodArgs[0], ctx.selfTypeName)
                if (idxKind != null &&
                    idxKind !in setOf(NumericKind.F16, NumericKind.F32, NumericKind.F64, NumericKind.F128) &&
                    args.size == 1
                ) {
                    return "${ctx.recvAtom}[${emitter.renderIndexOf(ctx.allMethodArgs[0], recvListTy, ctx.indent, ctx.selfTypeName)}]"
                }
            }
        }
        if (rawMethod == "clone" && args.isEmpty()) {
            val unwrappedRecv = emitter.unwrapParenOrGroupExpr(ctx.expr.receiver)
            if (unwrappedRecv is Expr.Unary && unwrappedRecv.op is UnOp.Deref) {
                val innerTy = emitter.inferExprRenderedType(unwrappedRecv.expr, ctx.selfTypeName)?.removeSuffix("?")?.trim()
                val mdPayload = emitter.rustManuallyDropPayload(innerTy)?.removeSuffix("?")?.trim()
                if (mdPayload != null) {
                    val alreadyDerefed = receiver.trim().removeSurrounding("(", ")").endsWith(".deref()")
                    val derefRecv =
                        if (alreadyDerefed) {
                            receiver
                        } else {
                            "${ctx.recvAtom}.deref()"
                        }
                    val cloneWitness = emitter.currentTypeParamWitnessCalls[mdPayload to "clone"]
                    return if (cloneWitness != null) "$cloneWitness($derefRecv)" else "$derefRecv.clone()"
                }
            }
        }
        val isOwnInto = rawMethod == "into" && emitter.hasOwnMethod(ctx.localOrInferredRecvTy, rawMethod)
        if (rawMethod == "into" && args.isEmpty() && !isOwnInto) {
            val expectedType =
                ctx.methodEntryParseTarget
                    ?: emitter.inferredRenderedType(expr, ctx.selfTypeName)
                    ?: emitter.currentEnclosingReturnRenderedType
            val targetTy = expectedType?.removeSuffix("?")?.trim()
            val recvRendered = ctx.localOrInferredRecvTy?.removeSuffix("?")?.trim()
            if (recvRendered?.headKotlinTypePath()?.simpleKotlinTypeName() == "NonZero") return "$receiver.get()"
            val nonZeroKind = emitter.nonZeroPrimitiveKind(recvRendered?.simpleKotlinTypeName())
            if (nonZeroKind != null && targetTy != null && emitter.resolveNumericKind(targetTy) != null) {
                return emitter.convertNumericReceiver("${ctx.recvAtom}.get()", targetTy, nonZeroKind)
            }
            if (emitter.isRenderedRustOwnedString(recvRendered) && emitter.isRenderedRustOwnedString(targetTy)) return receiver
            if (expectedType != null) {
                emitter.tryResolveRustPathDependencyFromIntoCall(expr.receiver, expectedType, ctx.recvAtom, ctx.selfTypeName)?.let { return it }
            }
            emitter.implementedFunction(expr)?.let { return "${emitter.bindOrQualifyResolvedCrossSymbol(it)}($receiver)" }
            if (recvRendered != null && targetTy != null) {
                emitter.renderKnownIntoConversion(recvRendered, targetTy, receiver, ctx.recvAtom)?.let { return it }
            }
        }
        if (rawMethod in setOf("into", "try_into") && args.isEmpty() && !isOwnInto) {
            emitter.implementedFunction(expr)?.let { return "${emitter.bindOrQualifyResolvedCrossSymbol(it)}($receiver)" }
            emitter.renderNonZeroConversion(expr, ctx.recvAtom)?.let { return it }
        }
        if (rawMethod == "take" && args.size == 1) {
            emitter.unwrapRepeatSourceArg(expr.receiver)?.let { repArg ->
                return "List(${emitter.renderKotlinBound(ctx.allMethodArgs[0], ctx.indent, ctx.selfTypeName)}) { ${emitter.renderExpr(repArg, ctx.indent, ctx.selfTypeName)} }"
            }
            if (!emitter.hasCrateDeclaredTrait("Iterator")) {
                val recvCall = emitter.unwrapParenOrGroupExpr(expr.receiver) as? Expr.Call
                val recvCallPath = (recvCall?.func?.let(emitter::unwrapParenOrGroupExpr) as? Expr.Path)?.takeIf { it.qself == null }?.path
                val recvCallLast = recvCallPath?.lastCleanIdent()
                if (recvCall != null && recvCallLast == "repeat_with" && recvCall.args.len() == 1) {
                    val genRendered = emitter.renderExpr(recvCall.args.toList()[0], ctx.indent, ctx.selfTypeName)
                    val genAtom = emitter.atomicRecvExpr(recvCall.args.toList()[0], genRendered)
                    return "List(${emitter.renderKotlinBound(ctx.allMethodArgs[0], ctx.indent, ctx.selfTypeName)}) { $genAtom() }"
                }
                if (recvCall != null && recvCallLast == "ByRefSized" && recvCall.args.len() == 1) {
                    val innerArg = recvCall.args.toList()[0]
                    val innerTy = emitter.inferExprRenderedType(innerArg, ctx.selfTypeName)?.removeSuffix("?")?.trim()
                    val innerElem = innerTy?.asKotlinRenderedType()?.singleArgOf("Iterator")
                    if (innerElem != null) {
                        val innerRendered = emitter.renderExpr(innerArg, ctx.indent, ctx.selfTypeName)
                        val itTmp = "takeIt${emitter.closureLabelCounter++}"
                        val remTmp = "takeRem${emitter.closureLabelCounter++}"
                        return "run { val $itTmp = $innerRendered; var $remTmp = ${emitter.renderKotlinBound(ctx.allMethodArgs[0], ctx.indent, ctx.selfTypeName)}; object : Iterator<$innerElem> { override fun hasNext(): Boolean = $remTmp > 0 && $itTmp.hasNext(); override fun next(): $innerElem { $remTmp--; return $itTmp.next() } } }"
                    }
                }
            }
        }
        val recvParsedForBox = ctx.inferredRecvTy?.asKotlinRenderedType()
        if (recvParsedForBox?.simpleName == "Box" && "Box" !in emitter.inspector.declaredTypeNames && args.isEmpty()) {
            val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
            if (rawMethod == "as_mut_ptr" || rawMethod == "as_ptr") {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.boxed.Box")
                return "Box.${ctx.method}($receiver)"
            }
            if (rawMethod == "assume_init") {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.boxed.assumeInit")
                return "${ctx.recvAtom}.assumeInit()"
            }
        }
        if (rawMethod == "sum" && args.isEmpty() && ctx.typeArgs.isEmpty()) {
            val unwrappedRecv = emitter.unwrapParenOrGroupExpr(ctx.effectiveReceiverExpr)
            if (unwrappedRecv is Expr.MethodCall &&
                unwrappedRecv.method.cleanIdent() == "map" &&
                unwrappedRecv.args.size == 1 &&
                (emitter.hasCrateDeclaredTrait("Iterator") || "Iterator" in emitter.inspector.declaredTraitsByName)
            ) {
                val mapFnArg = unwrappedRecv.args.first()
                val mapFnTy = mapFnArg?.let { emitter.inferExprRenderedType(it, ctx.selfTypeName) }?.trim()
                val mapRetTy = mapFnTy?.substringAfterLast("->", missingDelimiterValue = "")?.trim()
                val sumZero =
                    when (mapRetTy) {
                        "Int" -> "0"
                        "Long" -> "0L"
                        "UInt" -> "0u"
                        "ULong" -> "0uL"
                        "Usize", "Isize" -> "$mapRetTy.ZERO"
                        "Float" -> "0.0f"
                        "Double" -> "0.0"
                        else -> null
                    }
                if (sumZero != null) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                    if (emitter.headerContext.packageName != "$coreNs.iter.adapters.map") {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.iter.adapters.map.fold")
                    }
                    return "${ctx.recvAtom}.fold($sumZero, { acc, x -> acc + x })"
                }
            }
        }
        if (rawMethod == "assume_init" && args.isEmpty() && ctx.typeArgs.isEmpty()) {
            val innerCall = emitter.unwrapParenOrGroupExpr(ctx.effectiveReceiverExpr) as? Expr.MethodCall
            if (innerCall != null && innerCall.method.cleanIdent() == "transpose" && innerCall.args.isEmpty()) {
                val baseTy = emitter.inferExprRenderedType(innerCall.receiver, ctx.selfTypeName)?.removeSuffix("?")?.trim()
                val elemHead =
                    baseTy
                        ?.let { emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }
                        ?.headKotlinTypePath()
                        ?.simpleKotlinTypeName()
                if (elemHead == "MaybeUninit") {
                    val baseRendered = emitter.renderExpr(innerCall.receiver, ctx.indent, ctx.selfTypeName)
                    val baseAtom = if (emitter.isAtomicPostfixReceiver(innerCall.receiver, baseRendered)) baseRendered else "($baseRendered)"
                    return "$baseAtom.map { it.assumeInit() }"
                }
            }
        }
        if (rawMethod == "write_filled" && args.size == 1 && ctx.typeArgs.isEmpty()) {
            val elemInner =
                ctx.localOrInferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.let { emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }
                    ?.let(::unwrapMaybeUninitRenderedInner)
                    ?.trim()
            if (!elemInner.isNullOrEmpty() && !emitter.hasOutOfScopeTypeNames(elemInner)) {
                val fillKind = emitter.resolveNumericKind(elemInner)
                val fillArg =
                    if (fillKind != null) {
                        emitter.renderTypedNumericInitializer(ctx.allMethodArgs[0], fillKind, ctx.indent, ctx.selfTypeName)
                    } else {
                        args[0]
                    }
                val slotVar = "fillSlot${emitter.closureLabelCounter++}"
                val valVar = "fillVal${emitter.closureLabelCounter++}"
                return "run { val $valVar: $elemInner = $fillArg; for ($slotVar in ${ctx.recvAtom}) $slotVar.write($valVar) }"
            }
        }
        if (rawMethod == "as_mut_slice" && args.isEmpty() && ctx.typeArgs.isEmpty() && ctx.isVecReceiver && "Vec" !in emitter.inspector.declaredTypeNames) {
            if (!emitter.headerContext.rawAbiMode) return "${ctx.recvAtom}.asSliceMut()"
            val elem = emitter.inferredVecElement(ctx.expr.receiver, ctx.selfTypeName) ?: return "${ctx.recvAtom}.asSlice()"
            return emitter.renderVecView(ctx.receiver, elem)
        }
        if (rawMethod == "as_slice" && args.isEmpty() && ctx.typeArgs.isEmpty() && ctx.isVecReceiver && "Vec" !in emitter.inspector.declaredTypeNames && !emitter.headerContext.rawAbiMode) {
            return "${ctx.recvAtom}.asSliceRef()"
        }
        if (rawMethod == "spare_capacity_mut" && args.isEmpty() && ctx.typeArgs.isEmpty() && ctx.isVecReceiver && "Vec" !in emitter.inspector.declaredTypeNames && !emitter.headerContext.rawAbiMode) {
            return "${ctx.recvAtom}.spareCapacitySliceMut()"
        }
        if (rawMethod == "extend_from_slice" &&
            args.size == 1 &&
            ctx.typeArgs.isEmpty() &&
            ctx.isVecReceiver &&
            "Vec" !in emitter.inspector.declaredTypeNames &&
            !emitter.headerContext.rawAbiMode
        ) {
            return "${ctx.recvAtom}.extendFromSliceRef(${args[0]})"
        }
        if (rawMethod in setOf("as_mut_slice", "as_slice") &&
            args.isEmpty() &&
            ctx.typeArgs.isEmpty() &&
            ctx.inferredRecvTy
                ?.removeSuffix("?")
                ?.trim()
                ?.let { it.startsWith("MutableList<") && it.endsWith(">") } == true
        ) {
            return ctx.receiver
        }
        if (rawMethod in setOf("assume_init_drop", "assume_init_ref", "assume_init_mut") &&
            args.isEmpty() &&
            ctx.typeArgs.isEmpty()
        ) {
            val elemHead =
                ctx.localOrInferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.let { emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }
                    ?.headKotlinTypePath()
                    ?.simpleKotlinTypeName()
            if (elemHead == "MaybeUninit") {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.maybeuninit.${ctx.method}")
                return "${ctx.recvAtom}.${ctx.method}()"
            }
        }
        if (rawMethod == "borrow" &&
            args.isEmpty() &&
            ctx.typeArgs.isEmpty() &&
            !emitter.hasCrateDeclaredTrait("Borrow") &&
            "Borrow" !in emitter.inspector.declaredTypeNames
        ) {
            val recvTp =
                ctx.localOrInferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.takeIf { it in emitter.activeTypeParamNames }
            val borrowTargetTy =
                recvTp?.let { tp ->
                    emitter.currentTypeParamBoundTraitPaths[tp]
                        .orEmpty()
                        .firstNotNullOfOrNull { bp ->
                            val lastSeg = bp.segments.toList().lastOrNull()
                            if (lastSeg?.cleanIdent() == "Borrow") {
                                (lastSeg.arguments as? PathArguments.AngleBracketed)
                                    ?.args
                                    ?.toList()
                                    ?.filterIsInstance<GenericArgument.TypeArg>()
                                    ?.singleOrNull()
                                    ?.type
                                    ?.let { emitter.renderType(it, ctx.selfTypeName) }
                            } else {
                                null
                            }
                        }
                }
            if (borrowTargetTy != null && borrowTargetTy.isNotEmpty()) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.borrow.Borrow")
                return "run { val borrowSrc = ${ctx.recvAtom}; @Suppress(\"UNCHECKED_CAST\") ((if (borrowSrc is Borrow<*>) borrowSrc.borrow() else borrowSrc) as $borrowTargetTy) }"
            }
        }
        if ((rawMethod == "sort" || rawMethod == "sort_unstable") &&
            args.isEmpty() &&
            ctx.typeArgs.isEmpty() &&
            !ctx.isVecReceiver &&
            (
                ctx.receiver in emitter.currentMutableListLocals ||
                    ctx.localOrInferredRecvTy
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.startsWith("MutableList<") == true ||
                    ctx.localOrInferredRecvTy
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.startsWith("List<") == true
            )
        ) {
            val elemTy =
                ctx.localOrInferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.let { emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }
                    ?.removeSuffix("?")
                    ?.trim()
            if (elemTy != null && elemTy in emitter.activeTypeParamNames && "Comparable" !in emitter.currentTypeParamTraitBounds[elemTy].orEmpty()) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.kmCompareValues")
                return "${ctx.recvAtom}.sortWith(Comparator { a, b -> kmCompareValues(a, b) })"
            }
        }
        if (rawMethod == "sort_by" &&
            args.size == 1 &&
            ctx.typeArgs.isEmpty() &&
            !ctx.isVecReceiver &&
            (
                ctx.receiver in emitter.currentMutableListLocals ||
                    ctx.localOrInferredRecvTy?.startsWith("MutableList<") == true
            )
        ) {
            val cbClosure = emitter.unwrapParenOrGroupExpr(ctx.allMethodArgs[0]) as? Expr.Closure
            if (cbClosure != null && cbClosure.inputs.size == 2) {
                val elemTy =
                    ctx.localOrInferredRecvTy
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.asKotlinRenderedType()
                        ?.takeIf { it.simpleName in setOf("MutableList", "List") && it.typeArgs.size == 1 }
                        ?.typeArgs
                        ?.first()
                        ?.trim()
                val renderedCb =
                    if (!elemTy.isNullOrEmpty()) {
                        val cbInputs = cbClosure.inputs.toList()
                        val p0Raw = emitter.extractRawParamIdent(cbInputs[0])
                        val p1Raw = emitter.extractRawParamIdent(cbInputs[1])
                        if (p0Raw != null && p1Raw != null) {
                            emitter.withComprehensionTypedScope {
                                val extra = linkedMapOf<String, String>()
                                if (p0Raw != "_") extra[rustValueIdentToKotlin(p0Raw)] = elemTy
                                if (p1Raw != "_") extra[rustValueIdentToKotlin(p1Raw)] = elemTy
                                emitter.currentTypedLocals = emitter.currentTypedLocals + extra
                                val prevInlineCmp = emitter.inInlineComparatorClosure
                                emitter.inInlineComparatorClosure = true
                                try {
                                    emitter.renderExpr(cbClosure, ctx.indent, ctx.selfTypeName).trim()
                                } finally {
                                    emitter.inInlineComparatorClosure = prevInlineCmp
                                }
                            }
                        } else {
                            args[0].trim()
                        }
                    } else {
                        args[0].trim()
                    }
                if (renderedCb.startsWith("{") && renderedCb.endsWith("}") && "->" in renderedCb) {
                    val arrowIdx = renderedCb.indexOf("->")
                    val paramsHead = renderedCb.substring(1, arrowIdx).trim()
                    val bodyTail = renderedCb.substring(arrowIdx + 2, renderedCb.length - 1).trim()
                    if (bodyTail.isNotEmpty() && !bodyTail.contains('\n')) {
                        return "${ctx.recvAtom}.sortWith(Comparator { $paramsHead -> ($bodyTail).toInt() })"
                    }
                }
            }
        }
        if (rawMethod == "for_each" && ctx.typeArgs.isEmpty() && args.size == 1) {
            val recvOwnerSimple =
                ctx.localOrInferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.simpleKotlinTypeName()
            if (recvOwnerSimple != null &&
                recvOwnerSimple in emitter.inspector.declaredTypeNames &&
                recvOwnerSimple !in setOf("List", "MutableList", "Array", "ArrayDeque", "Iterable", "Iterator", "Sequence", "Set", "MutableSet", "Map", "MutableMap")
            ) {
                val hasStandaloneIterImpl =
                    "forEach" !in emitter.inspector.instanceMethodsByType[recvOwnerSimple].orEmpty() &&
                        emitter.file.items.any { item ->
                            item is Item.Impl &&
                                !itemHasDocOnlyCfg(item) &&
                                item.traitPath?.path?.lastKotlinTypeName() == "Iterator" &&
                                emitter.renderImplSelfTypeForInspection(item).headKotlinTypePath().simpleKotlinTypeName() == recvOwnerSimple &&
                                emitter.extractAttachableDirectOwnerTypeName(item) == null
                        }
                if (hasStandaloneIterImpl) {
                    return "${ctx.recvAtom}.let { iter0 -> while (true) { val item0 = iter0.next() ?: break; item0.let(${args[0]}) } }"
                }
            }
        }
        if ((rawMethod == "push_str" || (rawMethod == "push" && !ctx.isVecReceiver)) && args.size == 1) {
            emitter.tryRenderStringAppendMethod(expr, receiver, args[0], ctx.selfTypeName)?.let { return it }
        }
        if (rawMethod in RAW_ABI_BYTE_OFFSET_METHODS && args.size == 1 && emitter.headerContext.rawAbiMode) {
            val deltaSign = if (rawMethod.endsWith("sub")) "-" else "+"
            val deltaRecv = emitter.atomicRecvExpr(ctx.allMethodArgs[0], args[0])
            val deltaExpr = emitter.convertNumericReceiver(deltaRecv, "Long", emitter.inferExprNumericKind(ctx.allMethodArgs[0], ctx.selfTypeName))
            return "($receiver $deltaSign $deltaExpr)"
        }
        return null
    }

    private fun tryRenderCollect(ctx: MethodCallLoweringContext): String? {
        val emitter = ctx.emitter
        val rawTypeArgs = ctx.typeArgs
        val explicitCollectTarget = rawTypeArgs.removePrefix("<").removeSuffix(">").trim()
        val fallbackTarget = (ctx.methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)?.trim().orEmpty()
        val effectiveCollectTarget = explicitCollectTarget.ifEmpty { fallbackTarget }
        val rawRecvAtom = ctx.recvAtom
        val recvAtom =
            if (rawRecvAtom.endsWith(".iterator()")) {
                rawRecvAtom.removeSuffix(".iterator()")
            } else {
                rawRecvAtom
            }
        if (emitter.isRenderedRustOwnedString(effectiveCollectTarget)) {
            val owner = emitter.bindOrQualifyResolvedCrossSymbol(emitter.headerContext.ownedRustStringPath())
            val elementType = ctx.inferredRecvTy?.let { emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }
            if (elementType == "Char" || emitter.isRenderedRustStr(elementType) || emitter.isRenderedRustOwnedString(elementType)) {
                return "$owner.from($recvAtom.joinToString(\"\"))"
            }
            if (elementType?.let(emitter::isRuntimeRustCharType) == true) {
                return "$owner.from($recvAtom.joinToString(\"\") { ${emitter.renderRustCharScalarText("it")} })"
            }
        }
        if (explicitCollectTarget == "Vec" || explicitCollectTarget.startsWith("Vec<") || effectiveCollectTarget.startsWith("Vec<")) {
            val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.Vec")
            val rawRecvHead =
                ctx.inferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.substringAfterLast('.')
            val recvIsKotlinIter =
                !emitter.hasCrateDeclaredTrait("Iterator") &&
                    (
                        rawRecvHead in setOf("Iterator", "MutableIterator", "ListIterator", "MutableListIterator") ||
                            (
                                rawRecvHead != null &&
                                    rawRecvHead in emitter.activeTypeParamNames &&
                                    rawRecvHead != "IntoIter" &&
                                    rawRecvHead !in emitter.currentTraitAssocParamNames &&
                                    emitter.currentTypeParamTraitBounds[rawRecvHead].orEmpty().any {
                                        it in setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator", "FusedIterator", "TrustedLen")
                                    }
                            )
                    )
            val collectVecElemTy =
                effectiveCollectTarget
                    .asKotlinRenderedType()
                    ?.typeArgs
                    ?.firstOrNull()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "Nothing", "*") && !emitter.hasOutOfScopeTypeNames(it) }
                    ?: ctx.inferredRecvTy
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.let { emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }
                        ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "Nothing", "*") && !emitter.hasOutOfScopeTypeNames(it) }
            val layoutSuffix = collectVecElemTy?.let { ", ${emitter.resolveRenderedTypeLayoutExpr(it)}" }.orEmpty()
            val narrowed = narrowedRangeItem(emitter, ctx.expr.receiver, collectVecElemTy)
            return if (recvIsKotlinIter) {
                "Vec.from($recvAtom.asSequence().toList()$layoutSuffix)"
            } else if (narrowed != null) {
                "Vec.from($recvAtom.map { $narrowed }$layoutSuffix)"
            } else {
                "Vec.from($recvAtom.toList()$layoutSuffix)"
            }
        }
        if (explicitCollectTarget == "List<*>" ||
            effectiveCollectTarget.startsWith("List<") ||
            effectiveCollectTarget.startsWith("MutableList<") ||
            (rawRecvAtom.endsWith(".iterator()") && effectiveCollectTarget.isEmpty())
        ) {
            return "$recvAtom.toMutableList()"
        }
        if (isMapRenderedType(effectiveCollectTarget)) return "$recvAtom.toMap(LinkedHashMap())"
        if (isSetRenderedType(effectiveCollectTarget)) return "$recvAtom.toMutableSet()"
        if (effectiveCollectTarget == "Result" || effectiveCollectTarget.startsWith("Result<")) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            val resName = emitter.sourceResultName()
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.result.$resName")
            val rawRecvTy = ctx.inferredRecvTy ?: emitter.inferExprRenderedType(ctx.expr.receiver, ctx.selfTypeName)
            val recvClean = rawRecvTy?.removeSuffix("?")?.trim()
            val recvOwnerSimple = recvClean?.simpleKotlinTypeName()?.takeIf { it.isNotEmpty() }
            val elemTyFromContainer = recvClean?.let { emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }
            val nextRetTy =
                if (elemTyFromContainer == null && recvOwnerSimple != null) {
                    val assocItemTy =
                        (
                            emitter.inspector.ownerAssocTypes[recvOwnerSimple]
                                ?.get("Item")
                                ?.let { emitter.renderType(it, rawRecvTy) }
                                ?: run {
                                    val matchingImpls =
                                        (emitter.file.items + TranslationSession.sharedModuleFile?.items.orEmpty())
                                            .filterIsInstance<Item.Impl>()
                                            .filter {
                                                emitter.renderType(it.selfType, rawRecvTy).headKotlinTypePath().simpleKotlinTypeName() ==
                                                    recvOwnerSimple
                                            }
                                    emitter.extractDirectIteratorItemRenderedType(
                                        matchingImpls,
                                        "Iterator",
                                        rawRecvTy,
                                        requireOwnedSelf = false,
                                    )
                                }
                        )?.trim()?.removeSuffix("?")?.trim()
                    val sigRet =
                        emitter
                            .resolveMethodSignatureForOwner(recvOwnerSimple, "next")
                            ?.second
                            ?.let { extractReturnSynType(it.output) }
                            ?.let { emitter.renderType(it, rawRecvTy) }
                            ?.trim()
                            ?.removeSuffix("?")
                            ?.trim()
                            ?.takeIf { rustResultTypeArguments(it) != null }
                            ?: emitter.headerContext.crateFnReturnTypes["$recvOwnerSimple.next"]
                                ?.trim()
                                ?.removeSuffix("?")
                                ?.trim()
                    assocItemTy?.takeIf { rustResultTypeArguments(it) != null } ?: sigRet
                } else {
                    null
                }
            val itemTy = elemTyFromContainer ?: nextRetTy
            val resultPair = rustResultTypeArguments(itemTy)
            if (resultPair != null) {
                val (okTy, errTy) = resultPair
                val upperIdentRegex = Regex("[A-Z][A-Za-z0-9_]*")
                upperIdentRegex.findAll(okTy).forEach { emitter.ensureCrateSubpackageTypeImport(it.value) }
                upperIdentRegex.findAll(errTy).forEach { emitter.ensureCrateSubpackageTypeImport(it.value) }
                val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.Vec")
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.new")
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.alloc.Global")
                val okLayout = emitter.resolveRenderedTypeLayoutExpr(okTy)
                return "run<$resName<Vec<$okTy, Global>, $errTy>> { val collectAcc = Vec.new<$okTy>($okLayout); for (collectItem in $recvAtom) { when (collectItem) { is $resName.Ok<*, *> -> collectAcc.push(collectItem.okValue()); is $resName.Err<*, *> -> return@run $resName.Err<Vec<$okTy, Global>, $errTy>(collectItem.errValue()) } }; $resName.Ok<Vec<$okTy, Global>, $errTy>(collectAcc) }"
            }
        }
        val parsedCollectTarget = effectiveCollectTarget.removeSuffix("?").trim().asKotlinRenderedType()
        if (parsedCollectTarget != null && parsedCollectTarget.typeArgs.isNotEmpty()) {
            val targetBase = parsedCollectTarget.simpleName
            val picked =
                CrateFnAstRegistry
                    .lookupStandaloneFromIterFns(emitter.headerContext.crateFnAstRegistryKey)
                    .singleOrNull { (_, spec) ->
                        emitter.renderType(spec.implSelfType, null).simpleKotlinTypeName() == targetBase
                    }
            if (picked != null) {
                val (fnName, spec) = picked
                val calleeSelf = emitter.renderType(spec.implSelfType, null)
                val combinedSig = spec.sig.copy(generics = emitter.mergeGenerics(spec.implGenerics, spec.sig.generics))
                val witnessArgs =
                    emitter.resolveForwardedWitnessArgsForSignature(
                        calleeSig = combinedSig,
                        calleeBlock = spec.block,
                        explicitTypeArgs = emptyList(),
                        renderedExistingArgs = listOf(recvAtom),
                        selfTypeName = ctx.selfTypeName,
                        rawCallArgs = listOf(ctx.expr.receiver),
                        calleeSelfTypeName = calleeSelf,
                        expectedReturnRenderedType = effectiveCollectTarget,
                    )
                val nsPrefix = emitter.currentNamespacePrefix()
                val fnCall =
                    if (nsPrefix != null && spec.sourceSubpkg != emitter.currentSubpackageString()) {
                        val targetPkg = if (spec.sourceSubpkg.isEmpty()) nsPrefix else "$nsPrefix.${spec.sourceSubpkg}"
                        emitter.bindOrQualifyResolvedCrossSymbol("$targetPkg.$fnName")
                    } else {
                        fnName
                    }
                val callArgsText = (listOf(recvAtom) + witnessArgs).joinToString(", ")
                return "$fnCall($callArgsText)"
            }
        }
        if (rawRecvAtom.endsWith(".iterator()")) {
            return "$recvAtom.toMutableList()"
        }
        return null
    }
}

private object DefaultWitnessAndDequeMapMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        val emitter = ctx.emitter
        val rawMethod = ctx.rawMethod
        val receiver = ctx.receiver
        val args = ctx.renderedValueArgs
        val noTypeArgs = ctx.typeArgs.isEmpty()
        val recvSimple =
            (emitter.currentTypedLocals[receiver] ?: ctx.inferredRecvTy)
                ?.removeSuffix("?")
                ?.simpleKotlinTypeName()
        val isExtendTraitReceiver =
            rawMethod == "extend" &&
                recvSimple != null &&
                "Extend" in emitter.currentTypeParamTraitBounds[recvSimple].orEmpty()
        if ((rawMethod == "push" || rawMethod == "extend") && !ctx.isVecReceiver && !isExtendTraitReceiver && args.size == 1 && noTypeArgs) {
            val defaultWitness =
                emitter.currentTypeParamWitnessCalls.entries
                    .mapNotNull { if (it.key.second == "default" && it.value !in args) it.value else null }
                    .distinct()
                    .singleOrNull()
            if (defaultWitness != null) return "$receiver.${ctx.method}(${args[0]}, $defaultWitness)"
        }
        if (rawMethod == "write_default" && args.isEmpty() && noTypeArgs) {
            val defaultWitness =
                emitter.currentTypeParamWitnessCalls.entries
                    .mapNotNull { if (it.key.second == "default") it.value else null }
                    .distinct()
                    .singleOrNull()
            if (defaultWitness != null) return "$receiver.${ctx.method}($defaultWitness)"
        }
        if (noTypeArgs && recvSimple != null) {
            val extParamShape = emitter.headerContext.externalCrateFnConstParams["$recvSimple.${ctx.method}"]
            val trailingParam = extParamShape?.second?.lastOrNull()
            if (extParamShape != null &&
                extParamShape.first == args.size + 1 &&
                trailingParam != null &&
                trailingParam.startsWith("default") &&
                trailingParam.endsWith("Fn") &&
                trailingParam.length > "defaultFn".length
            ) {
                val tpName = trailingParam.removePrefix("default").removeSuffix("Fn")
                val recvRendered = (emitter.currentTypedLocals[receiver] ?: ctx.inferredRecvTy)?.removeSuffix("?")?.trim()
                val recvTypeArgs = recvRendered?.asKotlinRenderedType()?.typeArgs.orEmpty()
                val classTps = emitter.headerContext.externalCrateClassTypeParams[recvSimple].orEmpty()
                val tpIdx = classTps.indexOf(tpName)
                val actualTy =
                    recvTypeArgs.getOrNull(if (tpIdx >= 0) tpIdx else 0)?.trim()
                val witnessArg =
                    if (actualTy != null && actualTy in emitter.activeTypeParamNames) {
                        emitter.currentTypeParamWitnessCalls[actualTy to "default"]
                    } else {
                        val defExpr =
                            when (actualTy) {
                                "UByte" -> "0u.toUByte()"
                                "UShort" -> "0u.toUShort()"
                                "Byte" -> "0.toByte()"
                                "Short" -> "0.toShort()"
                                else -> actualTy?.let { emitter.resolveDefaultTraitExpr(it) }
                            }
                        defExpr?.let { "$trailingParam = { $it }" }
                    }
                if (witnessArg != null) {
                    val allArgs = (args + witnessArg).joinToString(", ")
                    return "$receiver.${ctx.method}($allArgs)"
                }
            }
        }
        if (rawMethod == "map" && ctx.allMethodArgs.size == 1 && args.size == 1) {
            if (emitter.isTransparentWrapperOrIdentityMapArg(ctx.allMethodArgs[0])) return receiver
            if (!emitter.headerContext.rawAbiMode &&
                noTypeArgs &&
                isIdentityLambdaText(args[0]) &&
                ctx.inferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.asKotlinRenderedType()
                    ?.simpleName == "RustArray"
            ) {
                return "${ctx.recvAtom}.copy()"
            }
            if (noTypeArgs && emitter.expressionTypes?.typeOf(ctx.expr.receiver) is SynType.Array) {
                val array = (emitter.expressionTypes?.typeOf(ctx.expr) as? SynType.Array)?.let { emitter.renderType(it, ctx.selfTypeName) }
                if (array in PRIMITIVE_ARRAY_TYPES) {
                    return if (isIdentityLambdaText(args[0])) {
                        "${ctx.recvAtom}.to$array()"
                    } else {
                        "${ctx.recvAtom}.map(${args[0]}).to$array()"
                    }
                }
            }
            if (noTypeArgs && (receiver.startsWith("ArrayDeque(") || ctx.isDequeIterReceiver)) {
                val wrappedCb = emitter.wrapMapCallbackArg(ctx.allMethodArgs[0], args[0])
                return if (isIdentityLambdaText(wrappedCb)) {
                    if (receiver.startsWith("ArrayDeque(")) receiver else "ArrayDeque($receiver)"
                } else {
                    "ArrayDeque(($receiver).map($wrappedCb))"
                }
            }
        }
        val isArrayDequeRecv =
            ctx.isDequeIterReceiver ||
                ctx.inferredRecvTy?.startsWith("ArrayDeque<") == true ||
                (receiver == "this" && ctx.selfTypeName?.startsWith("ArrayDeque<") == true)
        if (isArrayDequeRecv && noTypeArgs && rawMethod in setOf("advance_by", "advance_back_by") && args.size == 1) {
            val removeOp = if (rawMethod == "advance_back_by") "removeLast()" else "removeFirst()"
            val isDiscardedDirectStmt =
                emitter.currentDirectStmtExpr === ctx.expr &&
                    emitter.currentDirectTailReturnExpr !== ctx.expr
            return if (isDiscardedDirectStmt) {
                "repeat(minOf(${emitter.renderKotlinCount(ctx.allMethodArgs[0], ctx.indent, ctx.selfTypeName)}, ${ctx.recvAtom}.size)) { ${ctx.recvAtom}.$removeOp }"
            } else {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.result.Result")
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.num.nonzero.NonZero")
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.num.nonzero.NonZeroUsizeInner")
                val advN = "advN${emitter.closureLabelCounter++}"
                val advAvail = "advAvail${emitter.closureLabelCounter++}"
                "run { val $advN = ${emitter.renderUsize(ctx.allMethodArgs[0], ctx.indent, ctx.selfTypeName)}; val $advAvail = ${ctx.recvAtom}.size.toUsize(); repeat(minOf($advN, $advAvail).toIndex()) { ${ctx.recvAtom}.$removeOp }; if ($advN <= $advAvail) Result.Ok<Unit, NonZero<Usize, NonZeroUsizeInner>>(Unit) else Result.Err<Unit, NonZero<Usize, NonZeroUsizeInner>>(NonZero.newUnchecked($advN - $advAvail)) }"
            }
        }
        if (noTypeArgs && rawMethod in setOf("ends_with", "starts_with") && args.size == 1 && emitter.isRenderedRustOwnedString(ctx.inferredRecvTy)) {
            val ktMethod = if (rawMethod == "ends_with") "endsWith" else "startsWith"
            return "${ctx.recvAtom}.asStr().$ktMethod(${args[0]})"
        }
        val recvSliceClean = ctx.inferredRecvTy?.removeSuffix("?")?.trim()
        if (noTypeArgs &&
            rawMethod in setOf("ends_with", "starts_with") &&
            args.size == 1 &&
            recvSliceClean != null &&
            (recvSliceClean.startsWith("List<") || recvSliceClean.startsWith("MutableList<"))
        ) {
            val ktMethod = if (rawMethod == "ends_with") "endsWith" else "startsWith"
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.slice.$ktMethod")
            val arg0 =
                if (recvSliceClean in setOf("List<UByte>", "MutableList<UByte>") && args[0].endsWith(".encodeToByteArray()")) {
                    "${args[0]}.map { it.toUByte() }"
                } else {
                    args[0]
                }
            return "${ctx.recvAtom}.$ktMethod($arg0)"
        }
        if (rawMethod == "is" && args.isEmpty() && ctx.expr.turbofish != null &&
            "Any" !in emitter.inspector.declaredTraitsByName &&
            "Error" !in emitter.inspector.declaredTraitsByName
        ) {
            val targetSyn =
                ctx.expr.turbofish!!
                    .args
                    .toList()
                    .filterIsInstance<GenericArgument.TypeArg>()
                    .singleOrNull()
                    ?.type
            val recvClean = ctx.inferredRecvTy?.removeSuffix("?")?.trim()
            val recvIsTypeCheckable =
                recvClean == null ||
                    recvClean.endsWith(".core.error.Error") ||
                    recvClean.simpleKotlinTypeName() in setOf("Any", "RustAny", "Error")
            if (targetSyn != null && recvIsTypeCheckable) {
                val targetKt = emitter.renderType(targetSyn, ctx.selfTypeName).trim()
                return "(${ctx.recvAtom} is $targetKt)"
            }
        }
        if (rawMethod == "downcast" && args.isEmpty() && ctx.expr.turbofish != null) {
            val targetSyn =
                ctx.expr.turbofish!!
                    .args
                    .toList()
                    .filterIsInstance<GenericArgument.TypeArg>()
                    .singleOrNull()
                    ?.type
            val recvClean = ctx.inferredRecvTy?.removeSuffix("?")?.trim()
            val recvIsCoreError =
                recvClean != null &&
                    (recvClean.endsWith(".core.error.Error") || (recvClean == "Error" && "Error" !in emitter.inspector.declaredTypeNames))
            if (targetSyn != null && recvIsCoreError) {
                val targetKt = emitter.renderType(targetSyn, ctx.selfTypeName).trim()
                val resName = emitter.sourceResultName()
                val dcTmp = "downcastVal${emitter.closureLabelCounter++}"
                return "run { val $dcTmp = $receiver; if ($dcTmp is $targetKt) $resName.Ok<$targetKt, $recvClean>($dcTmp) else $resName.Err<$targetKt, $recvClean>($dcTmp) }"
            }
        }
        if (noTypeArgs &&
            rawMethod in setOf("read", "read_exact", "read_buf", "read_buf_exact", "read_to_end", "read_to_string", "consume") &&
            ctx.inferredRecvTy?.removeSuffix("?")?.trim() == "List<UByte>" &&
            receiver.trim() != "this"
        ) {
            val ktMethod = rustMethodIdentToKotlin(rawMethod)
            val hasSameFileSliceMutPlaceExt =
                sameFileNestedItems(emitter.file.items).filterIsInstance<Item.Impl>().any { imp ->
                    !itemHasDocOnlyCfg(imp) &&
                        (unwrapSynType(imp.selfType) as? SynType.Reference)?.let { refTy ->
                            refTy.mutability == null &&
                                unwrapSynType(refTy.elem).let { el ->
                                    el is SynType.Slice && emitter.renderType(el.elem, null) == "UByte"
                                }
                        } == true &&
                        imp.items.filterIsInstance<ImplItem.Fn>().any { fn ->
                            !implItemHasDocOnlyCfg(fn) &&
                                fn.sig.hasSelfReceiver() &&
                                (fn.sig.cleanFnName() == rawMethod || rustMethodIdentToKotlin(fn.sig.cleanFnName()) == ktMethod)
                        }
                }
            val crateSliceExtSubpkg =
                if (!hasSameFileSliceMutPlaceExt) {
                    CrateFnAstRegistry.lookupWritableByteSliceExtMethodSubpkg(emitter.headerContext.crateFnAstRegistryKey, ktMethod)
                } else {
                    null
                }
            if (hasSameFileSliceMutPlaceExt || crateSliceExtSubpkg != null) {
                if (crateSliceExtSubpkg != null) {
                    val ns = emitter.currentNamespacePrefix()
                    val fq =
                        when {
                            ns == null -> crateSliceExtSubpkg
                            crateSliceExtSubpkg.isEmpty() -> "$ns.$ktMethod"
                            else -> "$ns.$crateSliceExtSubpkg.$ktMethod"
                        }
                    if (fq.substringBeforeLast('.', "") != emitter.headerContext.packageName) {
                        CoreIntrinsicLowering.registerCoreImport(emitter, fq)
                        emitter.overloadableExtensionImports += "import $fq"
                    }
                }
                val initTmp = "mutSliceInit${emitter.closureLabelCounter++}"
                val boxTmp = "mutSliceRef${emitter.closureLabelCounter++}"
                val resTmp = "mutSliceRes${emitter.closureLabelCounter++}"
                val callArgs = args.joinToString(", ")
                val cleanRecv = receiver.trim()
                return if (KotlinTokenWalker(cleanRecv).isSingleSimpleIdentifierOrThis() && cleanRecv != "this") {
                    "run { val $boxTmp = object { var value: List<UByte> = $cleanRecv }; val $resTmp = $boxTmp::value.$ktMethod($callArgs); $cleanRecv = $boxTmp.value; $resTmp }"
                } else {
                    "run { val $initTmp = $receiver; val $boxTmp = object { var value: List<UByte> = $initTmp }; $boxTmp::value.$ktMethod($callArgs) }"
                }
            }
        }
        if (isArrayDequeRecv && noTypeArgs && rawMethod == "__iterator_get_unchecked" && args.size == 1) {
            return "${ctx.recvAtom}[${emitter.renderIndexOf(ctx.allMethodArgs[0], "ArrayDeque", ctx.indent, ctx.selfTypeName)}]"
        }
        if (isArrayDequeRecv && noTypeArgs && rawMethod == "rfold" && args.size == 2) {
            if ('\n' in ctx.recvAtom) {
                val chainIndent = "${ctx.indent}    "
                val indentedArg1 = args[1].replace("\n", "\n    ")
                val asRevJoin = if (ctx.recvAtom.trimEnd().endsWith("}")) ".asReversed()" else "\n$chainIndent.asReversed()"
                return "${ctx.recvAtom}$asRevJoin\n$chainIndent.fold(${args[0]}, $indentedArg1)"
            }
            return "${ctx.recvAtom}.asReversed().fold(${args[0]}, ${args[1]})"
        }
        if (isArrayDequeRecv && noTypeArgs && rawMethod == "as_mut_slice" && args.isEmpty()) {
            return ctx.receiver
        }
        if (isArrayDequeRecv && noTypeArgs && rawMethod == "into_slice" && args.isEmpty()) {
            return "${ctx.recvAtom}.toMutableList()"
        }
        if (isArrayDequeRecv && noTypeArgs && rawMethod in setOf("as_ref", "as_slice") && args.isEmpty()) {
            return "${ctx.recvAtom}.toList()"
        }
        if (isArrayDequeRecv && noTypeArgs && rawMethod == "forget_remaining_elements_and_dealloc" && args.isEmpty()) {
            return "${ctx.recvAtom}.clear()"
        }
        if (isArrayDequeRecv && noTypeArgs && rawMethod == "into_vecdeque" && args.isEmpty()) {
            val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.Vec")
            val fromVdPkg = emitter.resolveCrateSubpackageTargetPkg("fromVecDequeTA") ?: "$allocNs.collections.vecdeque"
            val fromVdRef = emitter.bindOrQualifyResolvedCrossSymbol("$fromVdPkg.fromVecDequeTA")
            return "$fromVdRef(Vec.from(${ctx.recvAtom}.toList()))"
        }
        if (noTypeArgs && rawMethod == "by_ref" && args.isEmpty()) {
            val recvHead =
                ctx.inferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.substringAfterLast('.')
            val isIterLikeRecv =
                isArrayDequeRecv ||
                    (
                        !emitter.hasCrateDeclaredTrait("Iterator") &&
                            (
                                recvHead in setOf("Iterator", "MutableIterator", "ListIterator", "MutableListIterator", "Drain", "Iter", "IterMut", "IntoIter", "Splice") ||
                                    (
                                        recvHead != null &&
                                            recvHead in emitter.activeTypeParamNames &&
                                            "Read" !in emitter.currentTypeParamTraitBounds[recvHead].orEmpty() &&
                                            emitter.currentTypeParamTraitBounds[recvHead].orEmpty().any {
                                                it in setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator", "FusedIterator", "TrustedLen")
                                            }
                                    )
                            )
                    )
            if (isIterLikeRecv) {
                return ctx.recvAtom
            }
        }
        if (noTypeArgs && rawMethod == "checked_next_multiple_of" && args.size == 1) {
            val recvKind =
                ctx.inferredRecvTy?.let(emitter::resolveNumericKind)
                    ?: emitter.inferExprNumericKind(ctx.effectiveReceiverExpr, ctx.selfTypeName)
            val zeroLit =
                when (recvKind) {
                    NumericKind.I8 -> "0.toByte()"
                    NumericKind.I16 -> "0.toShort()"
                    NumericKind.I32 -> "0"
                    NumericKind.I64 -> "0L"
                    NumericKind.U8 -> "0u.toUByte()"
                    NumericKind.U16 -> "0u.toUShort()"
                    NumericKind.U32 -> "0u"
                    NumericKind.U64 -> "0uL"
                    NumericKind.USIZE -> "Usize.ZERO"
                    NumericKind.ISIZE -> "Isize.ZERO"
                    else -> null
                }
            if (zeroLit != null) {
                val lhsTmp = "mulLhs${emitter.closureLabelCounter++}"
                val rhsTmp = "mulRhs${emitter.closureLabelCounter++}"
                val remTmp = "mulRem${emitter.closureLabelCounter++}"
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.num.checkedAdd")
                return "run { val $lhsTmp = ${ctx.recvAtom}; val $rhsTmp = ${args[0]}; if ($rhsTmp == $zeroLit) null else { val $remTmp = $lhsTmp % $rhsTmp; if ($remTmp == $zeroLit) $lhsTmp else $lhsTmp.checkedAdd(($rhsTmp - $remTmp)) } }"
            }
        }
        if (noTypeArgs && rawMethod in setOf("partial_cmp", "cmp") && args.size == 1 && !emitter.hasCrateDeclaredTrait("Iterator")) {
            val recvHead =
                ctx.inferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.substringAfterLast('.')
            val isCrateIterWithoutCmp =
                recvHead in setOf("Iter", "IterMut", "IntoIter", "Drain") &&
                    ctx.inferredRecvTy?.endsWith("?") != true &&
                    rustMethodIdentToKotlin(rawMethod) !in emitter.inspector.instanceMethodsByType[recvHead].orEmpty()
            if (isCrateIterWithoutCmp) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                val ordName = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.cmp.Ordering")
                val lhsIt = "cmpLhs${emitter.closureLabelCounter++}"
                val rhsIt = "cmpRhs${emitter.closureLabelCounter++}"
                val cmpRes = "cmpOrd${emitter.closureLabelCounter++}"
                return if (rawMethod == "partial_cmp") {
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.kmPartialCompareValues")
                    "run { val $lhsIt = ${ctx.recvAtom}.iterator(); val $rhsIt = (${args[0]}).iterator(); var $cmpRes: $ordName? = $ordName.Equal; while ($lhsIt.hasNext() && $rhsIt.hasNext()) { val c = kmPartialCompareValues($lhsIt.next(), $rhsIt.next()); if (c == null) { $cmpRes = null; break } else if (c < 0) { $cmpRes = $ordName.Less; break } else if (c > 0) { $cmpRes = $ordName.Greater; break } }; if ($cmpRes == $ordName.Equal) when { $lhsIt.hasNext() -> $ordName.Greater; $rhsIt.hasNext() -> $ordName.Less; else -> $ordName.Equal } else $cmpRes }"
                } else {
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.kmCompareValues")
                    "run { val $lhsIt = ${ctx.recvAtom}.iterator(); val $rhsIt = (${args[0]}).iterator(); var $cmpRes: $ordName = $ordName.Equal; while ($lhsIt.hasNext() && $rhsIt.hasNext()) { val c = kmCompareValues($lhsIt.next(), $rhsIt.next()); if (c < 0) { $cmpRes = $ordName.Less; break } else if (c > 0) { $cmpRes = $ordName.Greater; break } }; if ($cmpRes == $ordName.Equal) when { $lhsIt.hasNext() -> $ordName.Greater; $rhsIt.hasNext() -> $ordName.Less; else -> $ordName.Equal } else $cmpRes }"
                }
            }
        }
        if (noTypeArgs && rawMethod == "deref" && args.isEmpty() && ctx.inferredRecvTy?.removeSuffix("?")?.trim() == "String") {
            return ctx.receiver
        }
        if (noTypeArgs && rawMethod == "len" && args.isEmpty()) {
            val cleanRecv = ctx.inferredRecvTy?.removeSuffix("?")?.trim()
            val rangeElem = cleanRecv?.asKotlinRenderedType()?.singleArgOf("Range")
            val isRange = rangeElem == "Usize" || rangeElem == "Int" || isPointerSizedRange(cleanRecv)
            val rTmp = if (isRange) "rngLen${emitter.closureLabelCounter++}" else ""
            if (rangeElem == "Usize") {
                return "run { val $rTmp = ${ctx.recvAtom}; if ($rTmp.start < $rTmp.end) $rTmp.end - $rTmp.start else Usize.ZERO }"
            }
            if (rangeElem == "Int") return "run { val $rTmp = ${ctx.recvAtom}; ($rTmp.end - $rTmp.start).coerceAtLeast(0).toUsize() }"
            if (isPointerSizedRange(cleanRecv)) {
                return "run { val $rTmp = ${ctx.recvAtom}; if ($rTmp.isEmpty()) Usize.ZERO else ($rTmp.endInclusive - $rTmp.start).toUsize() + 1u }"
            }
        }
        if (noTypeArgs && rawMethod == "as_mut" && args.isEmpty() && !emitter.hasCrateDeclaredTrait("AsMut")) {
            val type = ctx.inferredRecvTy?.trim().orEmpty()
            if (type.startsWith("MutableList<")) return ctx.receiver
            emitter.renderLiveArrayView(ctx.receiver, type)?.let { return it }
        }
        if (noTypeArgs && rawMethod == "as_ref" && args.isEmpty() && !emitter.hasCrateDeclaredTrait("AsRef")) {
            val type =
                ctx.inferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    .orEmpty()
            if (type in PRIMITIVE_ARRAY_TYPES || type.startsWith("List<") || type.startsWith("MutableList<")) return ctx.receiver
        }
        if (noTypeArgs && rawMethod == "to_vec" && args.isEmpty() && "Vec" !in emitter.inspector.declaredTypeNames) {
            val cleanRecv = ctx.inferredRecvTy?.removeSuffix("?")?.trim()
            val unwrappedRecvExpr = emitter.unwrapTransparentCastExpr(ctx.expr.receiver)
            val isRangeSliceExpr = unwrappedRecvExpr is Expr.Index && unwrappedRecvExpr.index is Expr.Range
            val isListLike =
                cleanRecv?.startsWith("List<") == true ||
                    cleanRecv?.startsWith("MutableList<") == true ||
                    cleanRecv?.startsWith("ArrayList<") == true ||
                    isRangeSliceExpr ||
                    ctx.receiver.endsWith(".toBytes()") ||
                    ctx.receiver.endsWith(".asBytes()") ||
                    ctx.receiver.endsWith(".asSlice()")
            val elemTy =
                cleanRecv
                    ?.let { emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "Nothing", "*") && !emitter.hasOutOfScopeTypeNames(it) }
            if (cleanRecv in PRIMITIVE_ARRAY_TYPES) {
                val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.Vec")
                val layoutSuffix = elemTy?.let { ", ${emitter.resolveRenderedTypeLayoutExpr(it)}" }.orEmpty()
                return "Vec.from(${ctx.recvAtom}.toList()$layoutSuffix)"
            }
            if (isListLike && elemTy != null) {
                val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.Vec")
                val layoutSuffix = ", ${emitter.resolveRenderedTypeLayoutExpr(elemTy)}"
                return "Vec.from(${ctx.recvAtom}$layoutSuffix)"
            }
        }
        if (noTypeArgs && rawMethod == "extend" && args.size == 1 && ctx.inferredRecvTy in emitter.activeTypeParamNames) {
            val elements = ctx.allMethodArgs.single()
            if (isArrayOrListType(emitter.inferExprRenderedType(elements, ctx.selfTypeName))) {
                return "${emitter.atomicRecvExpr(elements, args.single())}.forEach { ${ctx.receiver}.extendOne(it) }"
            }
        }
        if (noTypeArgs && rawMethod == "into" && args.isEmpty()) {
            renderArrayIntoItself(ctx.recvAtom, ctx.inferredRecvTy, ctx.methodEntryParseTarget)?.let { return it }
        }
        if (noTypeArgs && rawMethod == "step_by" && args.size == 1 && emitter.unwrapParenOrGroupExpr(ctx.expr.receiver) is Expr.Range) {
            when (
                ctx.inferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
            ) {
                "IntRange", "UIntRange" ->
                    return "${ctx.recvAtom}.step(${emitter.renderKotlinBound(ctx.allMethodArgs[0], ctx.indent, ctx.selfTypeName)})"
                "LongRange", "ULongRange" -> return "${ctx.recvAtom}.step((${args[0]}).toLong())"
                "UsizeRange", "IsizeRange" ->
                    return "${ctx.recvAtom}.step(${emitter.asRightOperand(ctx.allMethodArgs[0], emitter.renderUsize(ctx.allMethodArgs[0], ctx.indent, ctx.selfTypeName), NumericKind.USIZE)})"
            }
        }
        if (noTypeArgs && rawMethod == "rev" && args.isEmpty() && !emitter.hasCrateDeclaredTrait("Iterator")) {
            if (!emitter.headerContext.rawAbiMode) {
                val innerIterCall = emitter.unwrapParenOrGroupExpr(ctx.expr.receiver) as? Expr.MethodCall
                if (innerIterCall != null &&
                    innerIterCall.method.cleanIdent() == "iter" &&
                    innerIterCall.args.isEmpty() &&
                    innerIterCall.turbofish == null
                ) {
                    val baseSimple =
                        emitter
                            .inferExprRenderedType(innerIterCall.receiver, ctx.selfTypeName)
                            ?.removeSuffix("?")
                            ?.trim()
                            ?.asKotlinRenderedType()
                            ?.simpleName
                    val expectedSimple =
                        (ctx.methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)
                            ?.let { rustResultOkPayloadType(it) ?: it }
                            ?.removeSuffix("?")
                            ?.trim()
                            ?.headKotlinTypePath()
                            ?.substringAfterLast('.')
                    if (baseSimple in setOf("SliceRef", "SliceMut", "RustArray") && expectedSimple != "Rev") {
                        ctx.registerCoreSubpkgImport("slice", "iter")
                        val sliceExpr =
                            emitter.atomicRecvExpr(
                                innerIterCall.receiver,
                                emitter.renderExpr(innerIterCall.receiver, ctx.indent, ctx.selfTypeName),
                            )
                        return "$sliceExpr.toList().asReversed().iter()"
                    }
                }
            }
            val cleanRecv = ctx.inferredRecvTy?.removeSuffix("?")?.trim()
            val recvHead = cleanRecv?.headKotlinTypePath()
            when {
                isPointerSizedRange(cleanRecv) -> return "ArrayDeque(${ctx.recvAtom}.reversed())"
                emitter.unwrapParenOrGroupExpr(ctx.expr.receiver) is Expr.Range ||
                    recvHead in setOf("IntRange", "LongRange", "UIntRange", "ULongRange", "IntProgression", "LongProgression", "UIntProgression", "ULongProgression") ->
                    return "ArrayDeque(${ctx.recvAtom}.reversed().toList())"
                recvHead in setOf("List", "MutableList", "ArrayDeque") -> {
                    val unwrapped = if (recvHead == "ArrayDeque") emitter.unwrapIndexedCollectionIterReceiver(ctx.expr.receiver, ctx.selfTypeName) else ctx.expr.receiver
                    val targetExpr =
                        if (unwrapped !== ctx.expr.receiver) {
                            emitter.atomicRecvExpr(unwrapped, emitter.renderExpr(unwrapped, ctx.indent, ctx.selfTypeName))
                        } else {
                            ctx.recvAtom
                        }
                    return "$targetExpr.asReversed()"
                }
                recvHead == "Iterator" -> return "${ctx.recvAtom}.asSequence().toList().asReversed()"
                recvHead == "Sequence" -> return "${ctx.recvAtom}.toList().asReversed()"
            }
        }
        if (noTypeArgs && rawMethod == "find_map" && args.size == 1 && !emitter.hasCrateDeclaredTrait("Iterator")) {
            val cleanRecv = ctx.inferredRecvTy?.removeSuffix("?")?.trim()
            val recvHead = cleanRecv?.headKotlinTypePath()
            if (recvHead in setOf("List", "MutableList", "ArrayDeque", "Iterable", "Sequence")) {
                return "${ctx.recvAtom}.firstNotNullOfOrNull(${args[0]})"
            }
        }
        if (noTypeArgs && rawMethod in setOf("cloned", "copied") && args.isEmpty() && !emitter.hasCrateDeclaredTrait("Iterator")) {
            val expectedIterAdapterTarget =
                (ctx.methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)
                    ?.let { rustResultOkPayloadType(it) ?: it }
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.substringAfterLast('.')
            val wantedAdapter = if (rawMethod == "cloned") "Cloned" else "Copied"
            if (expectedIterAdapterTarget == wantedAdapter) {
                val subpkg = if (rawMethod == "cloned") "iter.adapters.cloned" else "iter.adapters.copied"
                ctx.registerCoreSubpkgImport(subpkg, wantedAdapter)
                return "$wantedAdapter(${ctx.receiver})"
            }
            val recvHead =
                ctx.inferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.substringAfterLast('.')
            if (rawMethod == "copied" && recvHead == "Rev") {
                ctx.registerCoreSubpkgImport("iter.adapters.rev", "copied")
                return "${ctx.recvAtom}.copied()"
            }
            if (!emitter.headerContext.rawAbiMode &&
                rawMethod == "copied" &&
                recvHead == "Iter" &&
                "Iter" !in emitter.inspector.declaredTypeNames &&
                ctx.inferredRecvTy?.endsWith("?") != true
            ) {
                return ctx.recvAtom
            }
            val isCrateIterableIter =
                recvHead in setOf("Iter", "IterMut", "IntoIter", "Drain", "Values", "Keys", "Chunks", "ChunksMut", "ChunksExact", "ChunksExactMut", "Windows") &&
                    ctx.inferredRecvTy?.endsWith("?") != true &&
                    rawMethod !in emitter.inspector.instanceMethodsByType[recvHead].orEmpty()
            if (isCrateIterableIter) {
                return if (rawMethod == "cloned") {
                    ctx.registerCoreSubpkgImport("clone", "clone")
                    "${ctx.recvAtom}.map { it.clone() }"
                } else {
                    "${ctx.recvAtom}.toList()"
                }
            }
            if (recvHead in setOf("List", "MutableList", "ArrayDeque") &&
                ctx.inferredRecvTy?.endsWith("?") != true &&
                rawMethod !in emitter.inspector.instanceMethodsByType[recvHead].orEmpty()
            ) {
                return if (rawMethod == "cloned") {
                    ctx.registerCoreSubpkgImport("clone", "clone")
                    "${ctx.recvAtom}.map { it.clone() }"
                } else {
                    ctx.recvAtom
                }
            }
        }
        if (noTypeArgs && !ctx.isVecReceiver && rawMethod in setOf("get_unchecked", "get_unchecked_mut") && args.size == 1 && ctx.allMethodArgs.size == 1) {
            val cleanRecvTy = ctx.inferredRecvTy?.removeSuffix("?")?.trim()
            if (cleanRecvTy?.headKotlinTypePath() in PRIMITIVE_ARRAY_TYPES) {
                val arg0 = emitter.unwrapParenOrGroupExpr(ctx.allMethodArgs[0])
                if (arg0 !is Expr.Range) {
                    val idxText =
                        if (emitter.headerContext.rawAbiMode) {
                            emitter.normalizeArrayLengthToIntExpr(args[0], arg0, ctx.selfTypeName)
                        } else {
                            emitter.renderIndexOf(arg0, cleanRecvTy, ctx.indent, ctx.selfTypeName)
                        }
                    return "${ctx.recvAtom}[$idxText]"
                }
            }
        }
        if (noTypeArgs && !ctx.isVecReceiver && rawMethod in setOf("get", "get_mut") && args.size == 1 && ctx.allMethodArgs.size == 1) {
            val cleanRecvTy = ctx.inferredRecvTy?.removeSuffix("?")?.trim()
            val isListOrMutList =
                cleanRecvTy != null && (cleanRecvTy.startsWith("List<") || cleanRecvTy.startsWith("MutableList<"))
            if (cleanRecvTy in PRIMITIVE_ARRAY_TYPES && emitter.unwrapParenOrGroupExpr(ctx.allMethodArgs[0]) is Expr.Range) {
                renderArrayRange(ctx)?.let { return it }
            }
            val recvSimple = cleanRecvTy?.headKotlinTypePath()?.simpleKotlinTypeName()
            if (!emitter.headerContext.rawAbiMode && recvSimple in setOf("IoSlice", "IoSliceMut")) {
                val sliceMethod = if (rawMethod == "get_mut") "asSliceMut" else "asSliceRef"
                val arg0 = emitter.unwrapParenOrGroupExpr(ctx.allMethodArgs[0])
                if (arg0 is Expr.Range) {
                    if (arg0.start == null && arg0.end == null) return "${ctx.recvAtom}.$sliceMethod()"
                    val getMethod = if (rawMethod == "get_mut") "getMutChecked" else "getChecked"
                    return "${ctx.recvAtom}.$sliceMethod().$getMethod(${emitter.renderUsizeRangeObject(arg0, ctx.indent, ctx.selfTypeName)})"
                }
                val idxExpr = emitter.renderTypedNumericInitializer(ctx.allMethodArgs[0], NumericKind.USIZE, ctx.indent, ctx.selfTypeName)
                val getMethod = if (rawMethod == "get_mut") "mutRefAt" else "getChecked"
                return "${ctx.recvAtom}.$sliceMethod().$getMethod($idxExpr)"
            }
            val isDerefToList =
                !isListOrMutList &&
                    cleanRecvTy != null &&
                    recvSimple != null &&
                    ctx.method !in emitter.inspector.instanceMethodsByType[recvSimple].orEmpty() &&
                    "$recvSimple.${ctx.method}" !in emitter.headerContext.crateInstanceMethodKeys &&
                    emitter.resolveDirectDerefTarget(cleanRecvTy)?.removeSuffix("?")?.trim()?.let {
                        it.startsWith("List<") || it.startsWith("MutableList<")
                    } == true
            if (isListOrMutList || isDerefToList) {
                val sliceRecv =
                    when {
                        isListOrMutList || ctx.recvAtom.endsWith(".deref()") || ctx.recvAtom.endsWith(".derefMut()") -> ctx.recvAtom
                        rawMethod == "get_mut" && recvSimple == "IoSliceMut" ->
                            if (emitter.headerContext.rawAbiMode) "${ctx.recvAtom}.derefMut()" else "${ctx.recvAtom}.asSliceMut()"
                        else -> {
                            emitter.registerCompanionExtensionImportIfNeeded("${cleanRecvTy.headKotlinTypePath()}.deref")
                            "${ctx.recvAtom}.deref()"
                        }
                    }
                val arg0 = emitter.unwrapParenOrGroupExpr(ctx.allMethodArgs[0])
                if (arg0 is Expr.Range) {
                    if (arg0.start == null && arg0.end == null) return sliceRecv
                    return emitter.renderCheckedPart(sliceRecv, arg0, ctx.indent, ctx.selfTypeName)
                }
                // A range held in a value is the runtime's range object: its bounds are read once and checked as Rust checks them.
                when (emitter.rangeValueBoundsKind(arg0, ctx.selfTypeName)) {
                    RangeValueBounds.START_END ->
                        return "run { val rRecv = $sliceRecv; val rArg = ${args[0]}; val rStart = rArg.start; val rEnd = rArg.end; " +
                            "if (rStart <= rEnd && rEnd <= rRecv.size.toUsize()) rRecv.subList(rStart.toIndex(), rEnd.toIndex()) else null }"
                    RangeValueBounds.START ->
                        return "run { val rRecv = $sliceRecv; val rStart = ${emitter.atomicRecvExpr(arg0, args[0])}.start; " +
                            "if (rStart <= rRecv.size.toUsize()) rRecv.subList(rStart.toIndex(), rRecv.size) else null }"
                    RangeValueBounds.END ->
                        return "run { val rRecv = $sliceRecv; val rEnd = ${emitter.atomicRecvExpr(arg0, args[0])}.end; " +
                            "if (rEnd <= rRecv.size.toUsize()) rRecv.subList(0, rEnd.toIndex()) else null }"
                    null -> Unit
                }
            }
        }
        if (rawMethod == "size_hint" && args.isEmpty() && noTypeArgs) {
            val parsedRecv =
                ctx.inferredRecvTy
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.asKotlinRenderedType()
            val recvSimple = parsedRecv?.simpleName
            if (!emitter.hasCrateDeclaredTrait("Iterator") &&
                (
                    recvSimple in setOf("Iterator", "MutableIterator", "ListIterator", "MutableListIterator") ||
                        (
                            recvSimple != null &&
                                recvSimple in emitter.activeTypeParamNames &&
                                recvSimple != "IntoIter" &&
                                recvSimple !in emitter.currentTraitAssocParamNames &&
                                emitter.currentTypeParamTraitBounds[recvSimple].orEmpty().any {
                                    it in setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator", "FusedIterator", "TrustedLen")
                                }
                        )
                )
            ) {
                return "Pair(Usize.ZERO, null)"
            }
            if (parsedRecv != null && parsedRecv.simpleName in setOf("Range", "RangeIter") && parsedRecv.typeArgs.size == 1) {
                val elemTy = parsedRecv.typeArgs[0].trim().removeSuffix("?")
                val elemKind = emitter.resolveNumericKind(elemTy)
                val is128Bit = elemKind == NumericKind.I128 || elemKind == NumericKind.U128
                if (elemKind?.isIntegerNumericKind() == true && !is128Bit) {
                    val rangeExpr = if (parsedRecv.simpleName == "RangeIter") "${ctx.recvAtom}.value" else ctx.recvAtom
                    val tmpR = "rangeHint${emitter.closureLabelCounter++}"
                    val (start, end) = if (elemKind == NumericKind.USIZE) "start" to "end" else "start.toLong()" to "end.toLong()"
                    val count = if (elemKind == NumericKind.USIZE) "$tmpR.$end - $tmpR.$start" else "($tmpR.$end - $tmpR.$start).toUsize()"
                    return "run { val $tmpR = $rangeExpr; val count = if ($tmpR.start < $tmpR.end) $count else Usize.ZERO; Pair(count, count) }"
                }
            }
        }
        return null
    }
}

/**
 * [vec] as a mutable list over its own elements: what `&mut vec` is as a `&mut [T]`. The `Vec` of the library lends its
 * elements to be read only as a copy of them.
 */
internal fun KotlinJ2KEmitter.renderVecView(vec: String, elem: String): String {
    recordMemberResolvedCoreExt("len")
    val fixed = "throw UnsupportedOperationException(\"a slice has a fixed length\")"
    val members =
        listOf(
            "override val size: Int get() = lentVec.len().toIndex()",
            "override fun get(index: Int): $elem = lentVec.get(index.toUsize())",
            "override fun set(index: Int, element: $elem): $elem = lentVec.set(index.toUsize(), element)",
            "override fun add(index: Int, element: $elem): Unit = $fixed",
            "override fun removeAt(index: Int): $elem = $fixed",
        )
    return "run { val lentVec = $vec; object : AbstractMutableList<$elem>() { ${members.joinToString("; ")} } }"
}

/** The primitive [array] as a mutable list over its own elements, for the types that the library has no such view of. */
internal fun renderOwnArrayView(array: String, type: String, indent: String): String {
    val elem = PrimitiveArrayTypeCatalog.elemType(type, "Float")
    val fixed = "throw UnsupportedOperationException(\"a slice has a fixed length\")"
    return """
        run {
            val array = $array
            object : AbstractMutableList<$elem>() {
                override val size: Int get() = array.size
                override fun get(index: Int): $elem = array[index]
                override fun set(index: Int, element: $elem): $elem = array[index].also { array[index] = element }
                override fun add(index: Int, element: $elem): Unit = $fixed
                override fun removeAt(index: Int): $elem = $fixed
            }
        }
        """.trimIndent().replace("\n", "\n$indent")
}

/** `array.get(range)` and `array.get_mut(range)` of a primitive array: the part of it as a list over its own elements. */
private fun renderArrayRange(ctx: MethodCallLoweringContext): String? {
    val emitter = ctx.emitter
    val type = ctx.inferredRecvTy?.removeSuffix("?")?.trim()
    val range = emitter.unwrapParenOrGroupExpr(ctx.allMethodArgs[0]) as Expr.Range
    val list =
        when (ctx.rawMethod) {
            "get" -> "${ctx.recvAtom}.asList()"
            else -> emitter.renderLiveArrayView(ctx.receiver, type) ?: renderOwnArrayView(ctx.receiver, type ?: return null, ctx.indent)
        }
    return emitter.renderCheckedPart(list, range, ctx.indent, ctx.selfTypeName)
}

private object UncheckedShiftAndUnconstrainedCmpRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if (ctx.typeArgs.isNotEmpty() || ctx.renderedValueArgs.size != 1) return null
        val emitter = ctx.emitter
        val cleanRecvForCmp =
            ctx.inferredRecvTy ?: emitter.inferExprRenderedType(ctx.effectiveReceiverExpr, ctx.selfTypeName)?.removeSuffix("?")?.trim()
        return emitter.tryRenderUnconstrainedCmpLowering(ctx.rawMethod, cleanRecvForCmp, ctx.receiver, ctx.renderedValueArgs[0], indent = ctx.indent)
    }
}

private object ErasedOptionCombinatorMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        val emitter = ctx.emitter
        val receiver = ctx.receiver
        if (ctx.typeArgs.isNotEmpty() ||
            emitter.hasDeclaredOptionEnum() ||
            !emitter.isKnownNullableOptionExpr(ctx.expr.receiver, receiver, ctx.selfTypeName)
        ) {
            return null
        }
        val rawMethod = ctx.rawMethod
        val args = ctx.renderedValueArgs
        val atomicRecv = ctx.recvAtom
        return when {
            rawMethod == "map" && args.size == 1 && emitter.erasedOptionMapProducesTaggedOption(ctx) -> {
                val optName = emitter.sourceOptionName()
                val argExpr = ctx.allMethodArgs[0]
                val expectedOuter = ctx.methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType
                val expectedPayload =
                    taggedOptionPayloadType(expectedOuter)
                        ?: run {
                            val closureExpr = emitter.unwrapParenOrGroupExpr(argExpr) as? Expr.Closure
                            val recvPayload =
                                ctx.inferredRecvTy
                                    ?.removeSuffix("?")
                                    ?.trim()
                                    ?.takeIf { it.isNotEmpty() }
                            closureExpr?.let {
                                if (recvPayload != null) {
                                    emitter.inferTaggedOptionClosureReturnType(it, recvPayload, ctx.selfTypeName)
                                } else {
                                    emitter.inferExprRenderedType(it.body, ctx.selfTypeName)?.trim()
                                }
                            }
                        }
                        ?: ctx.inferredRecvTy?.let { "$it?" }
                val typeSuffix = if (expectedPayload != null && isUsableExplicitResultTypeArg(expectedPayload)) "<$expectedPayload>" else ""
                val argPathLast =
                    (emitter.unwrapParenOrGroupExpr(argExpr) as? Expr.Path)
                        ?.takeIf { it.qself == null }
                        ?.path
                        ?.lastCleanIdent()
                if (argPathLast == "Some" && "Some" !in emitter.inspector.declaredTypeNames) {
                    val idx = emitter.closureLabelCounter++
                    val recvTmp = "optRecv$idx"
                    "run { val $recvTmp = $receiver; if ($recvTmp != null) $optName.Some$typeSuffix($recvTmp) else $optName.None$typeSuffix() }"
                } else {
                    val callback = emitter.wrapMapCallbackArg(argExpr, args[0])
                    val idx = emitter.closureLabelCounter++
                    val recvTmp = "optRecv$idx"
                    "run { val $recvTmp = $receiver; if ($recvTmp != null) $optName.Some$typeSuffix($recvTmp.let($callback)) else $optName.None$typeSuffix() }"
                }
            }
            (rawMethod == "ok_or" || rawMethod == "ok_or_else") && args.size == 1 -> renderOkOr(ctx)
            rawMethod == "map_or" && args.size == 2 -> {
                val callbackArgExpr = ctx.allMethodArgs[1]
                val callback = emitter.wrapMapCallbackArg(callbackArgExpr, args[1])
                val defaultExpr = ctx.allMethodArgs[0]
                val defaultArg = args[0]
                val defaultTy = emitter.inferExprRenderedType(defaultExpr, ctx.selfTypeName)?.removeSuffix("?")?.trim()
                val wantsConstPtr = defaultTy == "ConstPtr" || defaultArg == "ConstPtr(0L)"
                val wantsMutPtr = defaultTy == "MutPtr" || defaultArg == "MutPtr(0L)"
                val elemSimple = ctx.inferredRecvTy?.removeSuffix("?")?.simpleKotlinTypeName()
                val elemFull = ctx.inferredRecvTy?.removeSuffix("?")?.trim()
                val unwrappedCb = emitter.unwrapParenOrGroupExpr(callbackArgExpr) as? Expr.Closure
                val closureRetRenderedTy =
                    unwrappedCb?.let { cl ->
                        if (emitter.isTransparentWrapperOrIdentityMapArg(cl)) {
                            elemFull
                        } else {
                            val clParams = cl.inputs.toList()
                            val singleParamPat = clParams.singleOrNull()?.let { emitter.unwrapTransparentPat(it) } as? Pat.Ident
                            if (singleParamPat != null && !elemFull.isNullOrEmpty()) {
                                val paramRaw = singleParamPat.ident.toString().removePrefix("r#")
                                val paramKt = rustValueIdentToKotlin(paramRaw)
                                emitter.withComprehensionTypedScope {
                                    emitter.currentTypedLocals = emitter.currentTypedLocals + (paramKt to elemFull)
                                    emitter.inferExprRenderedType(cl.body, ctx.selfTypeName)
                                }
                            } else {
                                emitter.inferExprRenderedType(cl.body, ctx.selfTypeName)
                            }
                        }
                    }
                val closureRetSimple = closureRetRenderedTy?.simpleKotlinTypeName()
                val effectiveDefaultArg =
                    if (defaultArg == "listOf()" || defaultArg == "mutableListOf()") {
                        val targetListTy =
                            ctx.methodEntryParseTarget?.removeSuffix("?")?.trim()
                                ?: closureRetRenderedTy?.removeSuffix("?")?.trim()
                        val elemTy =
                            if (targetListTy != null &&
                                (targetListTy.startsWith("List<") || targetListTy.startsWith("MutableList<")) &&
                                targetListTy.endsWith(">")
                            ) {
                                targetListTy
                                    .substringAfter('<')
                                    .dropLast(1)
                                    .trim()
                                    .takeIf { it.isNotEmpty() }
                            } else {
                                null
                            }
                        if (elemTy != null) {
                            if (defaultArg == "mutableListOf()") "mutableListOf<$elemTy>()" else "listOf<$elemTy>()"
                        } else {
                            defaultArg
                        }
                    } else {
                        defaultArg
                    }
                val needsRawPtrFromRef =
                    (wantsConstPtr || wantsMutPtr) &&
                        !emitter.headerContext.rawAbiMode &&
                        closureRetSimple !in setOf("ConstPtr", "MutPtr", "NonNull") &&
                        elemSimple !in setOf("ConstPtr", "MutPtr", "NonNull")
                val isIdentity = emitter.isTransparentWrapperOrIdentityMapArg(callbackArgExpr)
                if (needsRawPtrFromRef) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ptr.nonnull.NonNull")
                    emitter.recordMemberResolvedCoreExt("asPtr")
                    val toPtrSuffix = if (wantsConstPtr) ".asPtr().asConstPtr()" else ".asPtr()"
                    fun wrapSome(recvTmp: String): String =
                        if (isIdentity) {
                            "NonNull.from($recvTmp)$toPtrSuffix"
                        } else {
                            "NonNull.from($recvTmp.let($callback))$toPtrSuffix"
                        }
                    ctx.renderOptionEagerEvaluation(
                        isEager = !emitter.isSideEffectFreeExpr(defaultExpr),
                        argExpr = defaultExpr,
                        argText = effectiveDefaultArg,
                        lazyExpr = "($atomicRecv?.let { ${wrapSome("it")} } ?: $effectiveDefaultArg)",
                        someExpr = { recvTmp -> wrapSome(recvTmp) },
                        runtimeIfExpr = { recvTmp, defTmp -> "if ($recvTmp != null) ${wrapSome(recvTmp)} else $defTmp" },
                    )
                } else {
                    ctx.renderOptionEagerEvaluation(
                        isEager = !emitter.isSideEffectFreeExpr(defaultExpr),
                        argExpr = defaultExpr,
                        argText = effectiveDefaultArg,
                        lazyExpr = "($atomicRecv?.let($callback) ?: $effectiveDefaultArg)",
                        someExpr = { recvTmp -> "$recvTmp.let($callback)" },
                        runtimeIfExpr = { recvTmp, defTmp -> "if ($recvTmp != null) $recvTmp.let($callback) else $defTmp" },
                    )
                }
            }
            (rawMethod == "or_else" || rawMethod == "unwrap_or_else") && args.size == 1 -> {
                val renderedClosure = renderWithOptionElemKind(ctx, ctx.allMethodArgs[0], args[0], asTypedInitializer = false)
                "($receiver ?: ${emitter.unwrapZeroArgClosureText(renderedClosure)})"
            }
            rawMethod == "get_or_insert_with" && args.size == 1 -> {
                val renderedClosure = renderWithOptionElemKind(ctx, ctx.allMethodArgs[0], args[0], asTypedInitializer = false)
                val initExpr = emitter.unwrapZeroArgClosureText(renderedClosure)
                val unwrappedRecv = emitter.unwrapParenOrGroupExpr(ctx.expr.receiver)
                val isAssignableRecv = unwrappedRecv is Expr.Path || unwrappedRecv is Expr.Field
                if (isAssignableRecv) {
                    "($receiver ?: ($initExpr).also { $receiver = it })"
                } else {
                    "($receiver ?: $initExpr)"
                }
            }
            rawMethod == "insert" && args.size == 1 -> {
                val initExpr = renderWithOptionElemKind(ctx, ctx.allMethodArgs[0], args[0], asTypedInitializer = true)
                val unwrappedRecv = emitter.unwrapParenOrGroupExpr(ctx.expr.receiver)
                val isAssignableRecv = unwrappedRecv is Expr.Path || unwrappedRecv is Expr.Field
                if (isAssignableRecv) {
                    "($initExpr).also { $receiver = it }"
                } else {
                    initExpr
                }
            }
            rawMethod == "as_mut" && args.isEmpty() -> receiver
            rawMethod == "get_or_insert" && args.size == 1 -> {
                val initExpr = renderWithOptionElemKind(ctx, ctx.allMethodArgs[0], args[0], asTypedInitializer = true)
                val unwrappedRecv = emitter.unwrapParenOrGroupExpr(ctx.expr.receiver)
                val isAssignableRecv = unwrappedRecv is Expr.Path || unwrappedRecv is Expr.Field
                if (isAssignableRecv) {
                    "($receiver ?: ($initExpr).also { $receiver = it })"
                } else {
                    "($receiver ?: $initExpr)"
                }
            }
            rawMethod == "is_some_and" && args.size == 1 ->
                "($atomicRecv?.let(${emitter.wrapMapCallbackArg(ctx.allMethodArgs[0], args[0])}) == true)"
            rawMethod == "is_none_or" && args.size == 1 ->
                "($atomicRecv?.let(${emitter.wrapMapCallbackArg(ctx.allMethodArgs[0], args[0])}) != false)"
            rawMethod == "expect" && args.size == 1 -> "($receiver ?: error(${args[0]}))"
            rawMethod == "unwrap_or_default" && args.isEmpty() -> {
                val elemTy =
                    listOf(ctx.inferredRecvTy, ctx.methodEntryParseTarget, emitter.currentEnclosingReturnRenderedType)
                        .firstNotNullOfOrNull { candidate ->
                            candidate?.removeSuffix("?")?.trim()?.takeIf { it.isNotEmpty() && it != "Any" && it != "*" && it != "Nothing" }
                        }
                val defaultExpr = emitter.resolveDefaultTraitExpr(elemTy) ?: return null
                "($receiver ?: $defaultExpr)"
            }
            (rawMethod == "unwrap" || rawMethod == "unwrap_unchecked") && args.isEmpty() ->
                if (atomicRecv == receiver) "$receiver!!" else "($atomicRecv)!!"
            rawMethod == "and" && args.size == 1 -> {
                val argExpr = ctx.allMethodArgs[0]
                ctx.renderOptionEagerEvaluation(
                    isEager = !emitter.isSideEffectFreeExpr(argExpr),
                    argExpr = argExpr,
                    argText = args[0],
                    lazyExpr = "(if ($receiver != null) ${args[0]} else null)",
                    someExpr = { _ -> args[0] },
                    runtimeIfExpr = { recvTmp, argTmp -> "(if ($recvTmp != null) $argTmp else null)" },
                )
            }
            (rawMethod == "unwrap_or" || rawMethod == "or") && args.size == 1 -> {
                val argExpr = ctx.allMethodArgs[0]
                val fallbackArg = renderWithOptionElemKind(ctx, argExpr, args[0], asTypedInitializer = rawMethod == "unwrap_or")
                ctx.renderOptionEagerEvaluation(
                    isEager = !emitter.isSideEffectFreeExpr(argExpr),
                    argExpr = argExpr,
                    argText = fallbackArg,
                    lazyExpr = "($receiver ?: $fallbackArg)",
                    someExpr = { recvTmp -> recvTmp },
                    runtimeIfExpr = { recvTmp, defTmp -> "$recvTmp ?: $defTmp" },
                )
            }
            else -> null
        }
    }

    private fun renderOkOr(ctx: MethodCallLoweringContext): String {
        val emitter = ctx.emitter
        val arg0Expr = ctx.allMethodArgs[0]
        val arg0Rendered = ctx.renderedValueArgs[0]
        val errExprText = if (ctx.rawMethod == "ok_or_else") emitter.unwrapZeroArgClosureText(arg0Rendered) else arg0Rendered
        val isEager = ctx.rawMethod == "ok_or" && !emitter.isSideEffectFreeExpr(arg0Expr)
        val res = emitter.sourceResultName()
        val parseTargetRes = rustResultTypeArguments(emitter.currentExpectedParseTargetType)
        val enclosingRes = rustResultTypeArguments(emitter.currentEnclosingReturnRenderedType)
        val expectedRes = parseTargetRes ?: enclosingRes
        val rawOkTy =
            ctx.inferredRecvTy
                ?.removeSuffix("?")
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != "*" && it != "Nothing" && it != "Any?" }
                ?: emitter.inferExprNumericKind(ctx.expr.receiver, ctx.selfTypeName)?.let(emitter::numericKindToPureTypeName)
                ?: (emitter.unwrapParenOrGroupExpr(ctx.expr.receiver) as? Expr.MethodCall)
                    ?.takeIf { mc ->
                        mc.method.cleanIdent() in setOf("checked_add", "checked_sub", "checked_mul", "checked_div", "checked_rem", "checked_shl", "checked_shr", "checked_neg", "checked_abs", "checked_pow")
                    }?.let { mc ->
                        emitter.inferExprNumericKind(mc.receiver, ctx.selfTypeName)?.let(emitter::numericKindToPureTypeName)
                    }
        // Under `?` the target is the payload itself; it names the type when the receiver's own type is not known.
        val payloadTarget =
            ctx.methodEntryParseTarget
                ?.trim()
                ?.takeIf { parseTargetRes == null && isUsableExplicitResultTypeArg(it) && it !in setOf("Any", "Any?", "Unit") }
        val okTy =
            when {
                payloadTarget != null && (rawOkTy == null || rawOkTy == "Any") -> payloadTarget
                rawOkTy != null &&
                    '<' !in rawOkTy &&
                    expectedRes?.first != null &&
                    '<' in expectedRes.first &&
                    expectedRes.first.headKotlinTypePath().simpleKotlinTypeName() == rawOkTy.headKotlinTypePath().simpleKotlinTypeName() ->
                    expectedRes.first
                rawOkTy != null -> rawOkTy
                else -> parseTargetRes?.first ?: expectedRes?.first
            }
        val rawErrArg =
            if (ctx.rawMethod == "ok_or_else") {
                (emitter.unwrapParenOrGroupExpr(arg0Expr) as? Expr.Closure)?.body ?: arg0Expr
            } else {
                arg0Expr
            }
        val inferredErr = emitter.inferExprRenderedType(rawErrArg, ctx.selfTypeName)?.trim()
        val rawErrTy = inferredErr?.takeIf { it.isNotEmpty() && it != "*" && it != "Nothing" && it != "Any?" }
        val errTy =
            when {
                rawErrTy != null &&
                    '<' !in rawErrTy &&
                    expectedRes?.second != null &&
                    '<' in expectedRes.second &&
                    expectedRes.second.headKotlinTypePath().simpleKotlinTypeName() == rawErrTy.headKotlinTypePath().simpleKotlinTypeName() ->
                    expectedRes.second
                rawErrTy != null -> rawErrTy
                else -> expectedRes?.second
            }
        val resSuffix = buildExplicitResultTypeArgsSuffix(okTy, errTy)
        return ctx.renderOptionEagerEvaluation(
            isEager = isEager,
            argExpr = arg0Expr,
            argText = errExprText,
            lazyExpr = "(${ctx.recvAtom}?.let { $res.Ok$resSuffix(it) } ?: $res.Err$resSuffix($errExprText))",
            defaultTmpPrefix = "optErr",
            someExpr = { recvTmp -> "$res.Ok$resSuffix($recvTmp)" },
            runtimeIfExpr = { recvTmp, errTmp -> "if ($recvTmp != null) $res.Ok$resSuffix($recvTmp) else $res.Err$resSuffix($errTmp)" },
        )
    }

    private fun renderWithOptionElemKind(
        ctx: MethodCallLoweringContext,
        argExpr: Expr,
        preRendered: String,
        asTypedInitializer: Boolean,
    ): String {
        val emitter = ctx.emitter
        val optionElemTy =
            ctx.inferredRecvTy
                ?.removeSuffix("?")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        val optionElemKind = optionElemTy?.let(emitter::resolveNumericKind)
        if (optionElemKind != null) {
            if (asTypedInitializer) {
                return emitter.renderTypedNumericInitializer(argExpr, optionElemKind, ctx.indent, ctx.selfTypeName)
            }
            return emitter.withExpectedTargetAndKind(emitter.currentExpectedParseTargetType, optionElemKind) {
                emitter.renderExpr(argExpr, ctx.indent, ctx.selfTypeName)
            }
        }
        if (optionElemTy != null &&
            '<' in optionElemTy &&
            (ctx.rawMethod == "get_or_insert_with" || ctx.rawMethod == "unwrap_or_else" || ctx.rawMethod == "or_else")
        ) {
            val prevDepth = emitter.callArgumentNestingDepth
            emitter.callArgumentNestingDepth = prevDepth + 1
            return try {
                emitter.withExpectedTargetAndKind(optionElemTy, null) {
                    emitter.renderExpr(argExpr, ctx.indent, ctx.selfTypeName)
                }
            } finally {
                emitter.callArgumentNestingDepth = prevDepth
            }
        }
        return preRendered
    }
}

private object NullAccumulatorFoldMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if ((ctx.cleanMethod != "fold" && ctx.cleanMethod != "rfold") ||
            ctx.typeArgs.isNotEmpty() ||
            ctx.allMethodArgs.size != 2 ||
            ctx.renderedValueArgs.size != 2 ||
            ctx.renderedValueArgs[0] != "null"
        ) {
            return null
        }
        val emitter = ctx.emitter
        val atomicRecv = ctx.recvAtom
        val closureExpr = ctx.allMethodArgs[1] as? Expr.Closure
        val inferredBodyTy =
            closureExpr
                ?.let { emitter.inferExprRenderedType(it.body, ctx.selfTypeName) }
                ?.removeSuffix("?")
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != "Nothing" && it != "Any" && !it.startsWith("Pair<Nothing") }
        val recvRenderedTy = emitter.inferExprRenderedType(ctx.effectiveReceiverExpr, ctx.selfTypeName)
        val inferredRecvElemTy =
            recvRenderedTy
                ?.let { emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }
                ?.removeSuffix("?")
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != "Nothing" && it != "Any" }
        val renderedClosure = ctx.renderedValueArgs[1].trim()
        if (renderedClosure.startsWith("{") && renderedClosure.endsWith("}") && "->" in renderedClosure) {
            val innerClosure = renderedClosure.substring(1, renderedClosure.length - 1).trim()
            val header = innerClosure.substringBefore("->").trim()
            val body = innerClosure.substringAfter("->").trim()
            if ('<' !in header && ':' !in header && '{' !in header && '(' !in header) {
                val headerParams = header.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (headerParams.size == 2) {
                    val accParam = headerParams[0]
                    val itemParam = headerParams[1]
                    val accUsed = accParam != "_" && KotlinTokenWalker(body).containsIdentifier(accParam)
                    if (!accUsed) {
                        if (body == itemParam) {
                            return if (ctx.cleanMethod == "fold") "$atomicRecv.lastOrNull()" else "$atomicRecv.firstOrNull()"
                        }
                        if (inferredBodyTy == null) {
                            return if (ctx.cleanMethod == "fold") {
                                "$atomicRecv.map({ $itemParam -> $body }).lastOrNull()"
                            } else {
                                "$atomicRecv.asReversed().map({ $itemParam -> $body }).lastOrNull()"
                            }
                        }
                    }
                }
            }
        }
        val accTy = inferredBodyTy ?: inferredRecvElemTy ?: return null
        val typedArgs = (ctx.macroTypeArgs + listOf("null as $accTy?", ctx.renderedValueArgs[1])).joinToString(", ")
        return "${ctx.receiver}.${ctx.method}($typedArgs)"
    }
}

private object PointerAsRefMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if (ctx.rawMethod !in setOf("as_ref", "as_mut") || ctx.renderedValueArgs.isNotEmpty() || ctx.typeArgs.isNotEmpty()) return null
        val emitter = ctx.emitter
        val recvTy = ctx.inferredRecvTy?.trim() ?: return null
        val wrapperBase = recvTy.headKotlinTypePath()
        if (wrapperBase !in setOf("ConstPtr", "MutPtr", "NonNull")) return null
        val recvPointee =
            rawPointerPointeeType(recvTy)
                ?: recvTy.asKotlinRenderedType()?.singleArgOf("NonNull")
                ?: if (wrapperBase == "NonNull") {
                    val fieldExpr = emitter.unwrapParenOrGroupExpr(ctx.effectiveReceiverExpr) as? Expr.Field
                    val baseOwner = fieldExpr?.base?.let { emitter.inferExprRenderedType(it, ctx.selfTypeName) }?.simpleKotlinTypeName()
                    val fieldName = (fieldExpr?.member as? Member.Named)?.ident?.toString()?.let(::rustFieldIdentToKotlin)
                    val fieldSyn =
                        if (baseOwner != null && fieldName != null) {
                            emitter.inspector.structFieldSynTypesByType[baseOwner]?.get(fieldName)
                                ?: emitter.scopedAbiKeysForRenderedType(baseOwner).firstNotNullOfOrNull { scopedKey ->
                                    CrateFnAstRegistry.lookupStructFieldSynType(emitter.headerContext.crateFnAstRegistryKey, scopedKey, fieldName)
                                }
                                ?: CrateFnAstRegistry.lookupStructFieldSynType(emitter.headerContext.crateFnAstRegistryKey, baseOwner, fieldName)
                        } else {
                            null
                        }
                    val nnArg =
                        (
                            fieldSyn
                                ?.let(::unwrapSynType)
                                ?.unqualifiedPath()
                                ?.segments
                                ?.last()
                                ?.arguments as? PathArguments.AngleBracketed
                        )?.args
                            ?.toList()
                            ?.filterIsInstance<GenericArgument.TypeArg>()
                            ?.firstOrNull()
                            ?.type
                    nnArg?.let { emitter.renderType(it, ctx.selfTypeName).trim() }
                } else {
                    null
                }
        fun isConcreteTarget(ty: String?): Boolean {
            val clean = ty?.removeSuffix("?")?.trim() ?: return false
            if (clean.isEmpty() || clean in setOf("Any", "Nothing", "CVoid", "Unit", "*")) return false
            if (clean.contains("->") || clean.startsWith("Result<") || clean.startsWith("RustResult<")) return false
            return true
        }
        val targetTy =
            when {
                isConcreteTarget(recvPointee) -> recvPointee!!.removeSuffix("?").trim()
                else -> {
                    val expected =
                        ctx.methodEntryParseTarget
                            ?: emitter.currentExpectedParseTargetType
                            ?: emitter.currentEnclosingReturnRenderedType
                    expected?.takeIf(::isConcreteTarget)?.removeSuffix("?")?.trim()
                }
            } ?: return null
        val layoutExpr = emitter.resolveRenderedTypeLayoutExpr(targetTy)
        return if (!layoutExpr.startsWith("NativeHandleTypeLayout")) {
            "${ctx.recvAtom}.${ctx.method}<$targetTy>(typeLayoutT = $layoutExpr)"
        } else {
            "${ctx.recvAtom}.${ctx.method}<$targetTy>()"
        }
    }
}

private object AddressableLocalGetMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if (ctx.rawMethod != "get" || ctx.renderedValueArgs.isNotEmpty() || ctx.expr.turbofish != null) return null
        val recvTy = ctx.inferredRecvTy?.removeSuffix("?")?.trim() ?: return null
        if (recvTy.headKotlinTypePath() != "AddressableLocal") return null
        ctx.emitter.recordMemberResolvedCoreExt("asMutPtr")
        return "${ctx.recvAtom}.asMutPtr()"
    }
}

private object UnsafeCellGetPointerRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if (ctx.rawMethod != "get" || ctx.renderedValueArgs.isNotEmpty() || ctx.expr.turbofish != null) return null
        val emitter = ctx.emitter
        if ("UnsafeCell" in emitter.inspector.declaredTypeNames) return null
        val recvHead =
            ctx.inferredRecvTy
                ?.removeSuffix("?")
                ?.trim()
                ?.headKotlinTypePath() ?: return null
        if (recvHead != "UnsafeCell") return null
        val expected = (ctx.methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)?.removeSuffix("?")?.trim() ?: return null
        val expectedHead = expected.headKotlinTypePath()
        val expectsPtr = expectedHead in setOf("MutPtr", "ConstPtr") || rawPointerPointeeType(expected) != null
        if (!expectsPtr) return null
        val wantsConst = expectedHead == "ConstPtr" || (rawPointerPointeeType(expected) != null && !isMutRawPointerRenderedType(expected))
        return if (wantsConst) "${ctx.recvAtom}.fieldStorage.asConstPtr()" else "${ctx.recvAtom}.fieldStorage"
    }
}

private object WriteMacroUnwrapMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if ((ctx.rawMethod == "unwrap" || ctx.rawMethod == "unwrap_unchecked" || ctx.rawMethod == "expect") &&
            ctx.typeArgs.isEmpty() &&
            ctx.emitter.isFmtWriteOrUnitExpr(ctx.expr.receiver, ctx.selfTypeName)
        ) {
            return ctx.receiver
        }
        return null
    }
}

private object MutexGuardUnwrapMethodRule : MethodLoweringRule() {
    private val GUARD_OWNERS =
        wordSet("MutexGuard RwLockReadGuard RwLockWriteGuard ReentrantLockGuard MappedMutexGuard MappedRwLockReadGuard MappedRwLockWriteGuard")

    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if (ctx.typeArgs.isNotEmpty()) return null
        val isUnwrap =
            (ctx.rawMethod in setOf("unwrap", "unwrap_unchecked") && ctx.renderedValueArgs.isEmpty()) ||
                (ctx.rawMethod == "expect" && ctx.renderedValueArgs.size == 1)
        if (!isUnwrap) return null
        val recvHead =
            ctx.inferredRecvTy
                ?.removeSuffix("?")
                ?.trim()
                ?.headKotlinTypePath()
                ?.substringAfterLast('.')
        if (recvHead in GUARD_OWNERS && !isStdPoisonLockCall(ctx)) return ctx.receiver
        return null
    }

    /** `std::sync` poisoning locks return `LockResult`, so `lock()/read()/write()` keep the Rust `.unwrap()`. */
    private fun isStdPoisonLockCall(ctx: MethodCallLoweringContext): Boolean {
        val recvCall = ctx.emitter.unwrapParenOrGroupExpr(ctx.expr.receiver) as? Expr.MethodCall ?: return false
        if (!recvCall.args.isEmpty() || recvCall.turbofish != null) return false
        val lockType =
            when (recvCall.method.toString().removePrefix("r#")) {
                "lock" -> "Mutex"
                "read", "write" -> "RwLock"
                else -> return false
            }
        val ownerHead =
            ctx.emitter
                .inferExprRenderedType(recvCall.receiver, ctx.selfTypeName)
                ?.removeSuffix("?")
                ?.trim()
                ?.headKotlinTypePath()
                ?.substringAfterLast('.')
        return ownerHead == lockType && ctx.emitter.isStdPoisonLockContext(lockType)
    }
}

private object ThreadLocalKeyMethodRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if (ctx.typeArgs.isNotEmpty() || ctx.renderedValueArgs.size != 1) return null
        if (ctx.rawMethod != "with" && ctx.rawMethod != "try_with") return null
        val recvIdent = (ctx.emitter.unwrapParenOrGroupExpr(ctx.expr.receiver) as? Expr.Path)?.takeIf { it.qself == null && it.path.segments.size == 1 }?.path?.firstCleanIdent() ?: return null
        if (recvIdent !in ctx.emitter.inspector.threadLocalStaticNames && ctx.receiver !in ctx.emitter.inspector.threadLocalStaticNames) {
            return null
        }
        val renderedClosureArg =
            ctx.allMethodArgs.singleOrNull()?.let { argExpr ->
                val cleanRecvTy = ctx.localOrInferredRecvTy?.removeSuffix("?")?.trim()
                if (cleanRecvTy != null && ctx.emitter.unwrapParenOrGroupExpr(argExpr) is Expr.Closure) {
                    val prevClosureExpected = ctx.emitter.currentClosureExpectedParamTypes
                    ctx.emitter.currentClosureExpectedParamTypes = mapOf(0 to cleanRecvTy)
                    try {
                        ctx.emitter.renderExpr(argExpr, ctx.indent, ctx.selfTypeName)
                    } finally {
                        ctx.emitter.currentClosureExpectedParamTypes = prevClosureExpected
                    }
                } else {
                    ctx.renderedValueArgs[0]
                }
            } ?: ctx.renderedValueArgs[0]
        val bodyExpr = "${ctx.receiver}.let($renderedClosureArg)"
        return if (ctx.rawMethod == "try_with") {
            val resName = ctx.emitter.sourceResultName()
            val expectedPair =
                ctx.emitter.resolveEnclosingResultTypeArguments(ctx.methodEntryParseTarget)
                    ?: ctx.emitter.resolveEnclosingResultTypeArguments(ctx.emitter.currentEnclosingReturnRenderedType)
            val suffix =
                if (ctx.emitter.usesTaggedCoreResult()) {
                    if (expectedPair != null) {
                        buildExplicitResultTypeArgsSuffix(expectedPair.first, expectedPair.second)
                    } else {
                        val closureArgExpr = ctx.allMethodArgs.firstOrNull()?.let(ctx.emitter::unwrapParenOrGroupExpr) as? Expr.Closure
                        val inferredOk =
                            closureArgExpr
                                ?.body
                                ?.let { ctx.emitter.inferExprRenderedType(it, ctx.selfTypeName) }
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() && '*' !in it }
                                ?: "Unit?"
                        buildExplicitResultTypeArgsSuffix(inferredOk, "Any?")
                    }
                } else {
                    ""
                }
            "$resName.Ok$suffix($bodyExpr)"
        } else {
            bodyExpr
        }
    }
}

private object TypeParamWitnessMethodDispatchRule : MethodLoweringRule() {
    override fun tryRender(ctx: MethodCallLoweringContext): String? {
        if (ctx.typeArgs.isNotEmpty() || ctx.emitter.currentTypeParamWitnessCalls.isEmpty()) return null
        val emitter = ctx.emitter
        val recvTy =
            (emitter.currentTypedLocals[ctx.receiver] ?: ctx.localOrInferredRecvTy)
                ?.removeSuffix("?")
                ?.trim()
                ?: return null
        val witnessFn = emitter.currentTypeParamWitnessCalls[recvTy to ctx.rawMethod] ?: return null
        val traitParamSynTypes =
            emitter.currentTypeParamTraitBounds[recvTy]
                .orEmpty()
                .firstNotNullOfOrNull { tr ->
                    (emitter.lookupDeclaredTraitAst(tr) ?: emitter.inspector.declaredTraitsByName[tr])
                        ?.items
                        ?.firstOrNull { item -> item is TraitItem.Fn && item.sig.cleanFnName() == ctx.rawMethod }
                        ?.let { item ->
                            (item as TraitItem.Fn)
                                .sig.inputs
                                .toList()
                                .filterIsInstance<FnArg.Typed>()
                                .map { param -> param.patType.ty }
                        }
                }
        val callArgs =
            ctx.renderedValueArgs.mapIndexed { idx, renderedArg ->
                val argExpr = ctx.allMethodArgs.getOrNull(idx)
                val paramKind =
                    traitParamSynTypes
                        ?.getOrNull(idx)
                        ?.let { paramTy -> emitter.renderType(paramTy, recvTy) }
                        ?.let(emitter::resolveNumericKind)
                if (argExpr != null &&
                    paramKind != null &&
                    emitter.unwrapParenOrGroupExpr(argExpr).let { unwrappedArg ->
                        unwrappedArg is Expr.Lit ||
                            (unwrappedArg is Expr.Unary && unwrappedArg.op is UnOp.Neg && emitter.unwrapParenOrGroupExpr(unwrappedArg.expr) is Expr.Lit)
                    }
                ) {
                    emitter.renderTypedNumericInitializer(argExpr, paramKind, ctx.indent, ctx.selfTypeName)
                } else {
                    renderedArg
                }
            }
        return if (callArgs.isEmpty()) "$witnessFn(${ctx.receiver})" else "$witnessFn(${ctx.receiver}, ${callArgs.joinToString(", ")})"
    }
}

private val POST_ARG_METHOD_RULES: List<MethodLoweringRule> =
    listOf(
        MethodChosenByResultRule,
        WriteMacroUnwrapMethodRule,
        MutexGuardUnwrapMethodRule,
        ThreadLocalKeyMethodRule,
        TypeParamWitnessMethodDispatchRule,
        AddressableLocalGetMethodRule,
        UnsafeCellGetPointerRule,
        PostArgArithmeticAndHashRule,
        ConcreteNumericDispatchMethodRule,
        FmtAndCollectionTransformRule,
        DeclarativePostArgMethodRule,
        DefaultWitnessAndDequeMapMethodRule,
        UncheckedShiftAndUnconstrainedCmpRule,
        ErasedOptionCombinatorMethodRule,
        PointerAsRefMethodRule,
        NullAccumulatorFoldMethodRule,
    )

/** The slice methods the library has for a list and not for a primitive array. */
private val LIST_ONLY_SLICE_METHODS: Set<String> =
    wordSet(
        "binarySearch binarySearchBy binarySearchByKey partitionPoint splitAt splitAtMut splitAtChecked splitAtMutChecked " +
            "splitAtUnchecked splitAtMutUnchecked rotateLeft rotateRight swapWithSlice",
    )

private val CORE_SLICE_OR_PTR_METHODS: Set<String>
    get() = activeRules().words("coreSliceOrPtrMethods")
private val NON_SLICE_CORE_OWNER_TYPES: Set<String>
    get() = activeRules().words("nonSliceCoreOwnerTypes")
private val PEEK_MACRO_METHODS: Set<String>
    get() = activeRules().words("peekMacroMethods")
private val CALLBACK_WRAP_METHODS: Set<String>
    get() = activeRules().words("callbackWrapMethods")

private fun MethodCallLoweringContext.renderStandardMethodCall(): String {
    val adjustedRenderedValueArgs =
        when {
            rawMethod in PEEK_MACRO_METHODS && allMethodArgs.size == 1 && allMethodArgs[0] is Expr.Macro && renderedValueArgs.size == 1 ->
                listOf(renderedValueArgs[0].removeSuffix(".default()"))
            rawMethod in CALLBACK_WRAP_METHODS && allMethodArgs.size == 1 && renderedValueArgs.size == 1 ->
                listOf(emitter.wrapMapCallbackArg(allMethodArgs[0], renderedValueArgs[0]))
            else -> renderedValueArgs
        }
    val enclosingTupleSelf = emitter.currentStandaloneImplSelfSynType?.let(::unwrapSynType) as? SynType.Tuple
    if (enclosingTupleSelf != null &&
        enclosingTupleSelf.elems.size >= 4 &&
        localOrInferredRecvTy?.trim() == "List<Any?>" &&
        expr.turbofish == null &&
        typeArgs.isEmpty()
    ) {
        val targetArity = enclosingTupleSelf.elems.size
        val matchingTupleImpls =
            sameFileNestedItems(emitter.file.items)
                .filterIsInstance<Item.Impl>()
                .filter { imp ->
                    !itemHasDocOnlyCfg(imp) &&
                        imp.traitPath != null &&
                        (unwrapSynType(imp.selfType) as? SynType.Tuple)?.elems?.size?.let { it >= 4 } == true &&
                        imp.items.any { m ->
                            m is ImplItem.Fn && !implItemHasDocOnlyCfg(m) && m.sig.cleanFnName() == rawMethod && m.sig.hasSelfReceiver()
                        }
                }
        val matchedIdx = matchingTupleImpls.indexOfFirst { (unwrapSynType(it.selfType) as SynType.Tuple).elems.size == targetArity }
        if (matchedIdx >= 0) {
            val matchedImpl = matchingTupleImpls[matchedIdx]
            val matchedFn =
                matchedImpl.items
                    .filterIsInstance<ImplItem.Fn>()
                    .first { !implItemHasDocOnlyCfg(it) && it.sig.cleanFnName() == rawMethod && it.sig.hasSelfReceiver() }
            val resolvedMethodName =
                if (matchedIdx == 0) {
                    method
                } else {
                    emitter.disambiguateReceiverTraitImplFnName(matchedImpl.traitPath!!.path, method, matchedImpl.selfType, "List<Any?>")
                }
            val targetCombined =
                matchedImpl.generics.params.toList() +
                    matchedFn.sig.generics.params
                        .toList()
            val targetLifted =
                emitter
                    .liftDisambiguatedAssocTypesFromBounds(
                        combinedParams = targetCombined,
                        ownerWhere = matchedImpl.generics.whereClause,
                        fnWhere = matchedFn.sig.generics.whereClause,
                    ).orderedNames
            val fnOnlyParams =
                matchedFn.sig.generics.params
                    .toList()
                    .filterIsInstance<GenericParam.TypeParam>()
                    .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
            val arg0Inferred = allMethodArgs.firstOrNull()?.let { emitter.inferExprRenderedType(it, selfTypeName)?.trim() }
            val targetExplicitTps =
                (
                    targetLifted +
                        targetCombined
                            .filterIsInstance<GenericParam.TypeParam>()
                            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                ).distinct()
                    .map { tp ->
                        if (tp in emitter.activeTypeParamNames) {
                            tp
                        } else if (fnOnlyParams.size == 1 && tp == fnOnlyParams[0] && !arg0Inferred.isNullOrEmpty() && !emitter.hasOutOfScopeTypeNames(arg0Inferred)) {
                            arg0Inferred
                        } else {
                            tp
                        }
                    }
            val explicitArgSuffix =
                if (targetExplicitTps.isNotEmpty() && targetExplicitTps.all { !emitter.hasOutOfScopeTypeNames(it) }) {
                    "<${targetExplicitTps.joinToString(", ")}>"
                } else {
                    ""
                }
            return "$recvAtom.$resolvedMethodName$explicitArgSuffix(${adjustedRenderedValueArgs.joinToString(", ")})"
        }
    }
    if (emitter.unwrapParenOrGroupExpr(expr.receiver).let { it is Expr.Path && it.qself == null && it.path.isIdent("self") } &&
        rawMethod in setOf("next", "next_back") &&
        adjustedRenderedValueArgs.isEmpty() &&
        typeArgs.isEmpty() &&
        emitter.currentStandaloneImplTraitPath != null &&
        emitter.currentStandaloneImplSelfSynType != null
    ) {
        val activeTraitPath = emitter.currentStandaloneImplTraitPath!!
        val activeSelfSyn = emitter.currentStandaloneImplSelfSynType!!
        val specRawMethod = "spec_$rawMethod"
        val matchingSpecImpl =
            sameFileNestedItems(emitter.file.items)
                .filterIsInstance<Item.Impl>()
                .firstOrNull { imp ->
                    !itemHasDocOnlyCfg(imp) &&
                        imp.generics.params.none { it is GenericParam.TypeParam } &&
                        imp.traitPath?.path == activeTraitPath &&
                        imp.selfType == activeSelfSyn &&
                        imp.items.any { m ->
                            m is ImplItem.Fn && !implItemHasDocOnlyCfg(m) && m.sig.cleanFnName() == specRawMethod && m.sig.hasSelfReceiver()
                        }
                }
        if (matchingSpecImpl != null) {
            val specKtMethod = rustMethodIdentToKotlin(specRawMethod)
            val selfOwnerHead = selfTypeName?.headKotlinTypePath().orEmpty()
            val allSpecImplsForOwner =
                sameFileNestedItems(emitter.file.items)
                    .filterIsInstance<Item.Impl>()
                    .filter { imp ->
                        !itemHasDocOnlyCfg(imp) &&
                            imp.traitPath != null &&
                            emitter.renderImplSelfTypeForInspection(imp).headKotlinTypePath() == selfOwnerHead &&
                            imp.items.any { m ->
                                m is ImplItem.Fn && !implItemHasDocOnlyCfg(m) && m.sig.cleanFnName() == specRawMethod && m.sig.hasSelfReceiver()
                            }
                    }
            val isFirstSpecImpl = allSpecImplsForOwner.firstOrNull() === matchingSpecImpl
            val resolvedSpecMethod =
                if (isFirstSpecImpl) {
                    specKtMethod
                } else {
                    emitter.disambiguateReceiverTraitImplFnName(activeTraitPath, specKtMethod, activeSelfSyn, selfTypeName)
                }
            return "$recvAtom.$resolvedSpecMethod()"
        }
    }
    if (emitter.unwrapParenOrGroupExpr(expr.receiver).let { it is Expr.Path && it.qself == null && it.path.isIdent("self") } &&
        rawMethod in setOf("advance_by", "advance_back_by") &&
        adjustedRenderedValueArgs.size == 1 &&
        typeArgs.isEmpty() &&
        emitter.currentStandaloneImplTraitPath != null &&
        emitter.currentStandaloneImplSelfSynType != null
    ) {
        val activeTraitPath = emitter.currentStandaloneImplTraitPath!!
        val activeSelfSyn = emitter.currentStandaloneImplSelfSynType!!
        val specRawMethod = if (rawMethod == "advance_by") "spec_next" else "spec_next_back"
        val matchingSpecImpl =
            sameFileNestedItems(emitter.file.items)
                .filterIsInstance<Item.Impl>()
                .firstOrNull { imp ->
                    !itemHasDocOnlyCfg(imp) &&
                        imp.generics.params.none { it is GenericParam.TypeParam } &&
                        imp.traitPath?.path == activeTraitPath &&
                        imp.selfType == activeSelfSyn &&
                        imp.items.any { m ->
                            m is ImplItem.Fn && !implItemHasDocOnlyCfg(m) && m.sig.cleanFnName() == specRawMethod && m.sig.hasSelfReceiver()
                        }
                }
        if (matchingSpecImpl != null) {
            val specKtMethod = rustMethodIdentToKotlin(specRawMethod)
            val selfOwnerHead = selfTypeName?.headKotlinTypePath().orEmpty()
            val allSpecImplsForOwner =
                sameFileNestedItems(emitter.file.items)
                    .filterIsInstance<Item.Impl>()
                    .filter { imp ->
                        !itemHasDocOnlyCfg(imp) &&
                            imp.traitPath != null &&
                            emitter.renderImplSelfTypeForInspection(imp).headKotlinTypePath() == selfOwnerHead &&
                            imp.items.any { m ->
                                m is ImplItem.Fn && !implItemHasDocOnlyCfg(m) && m.sig.cleanFnName() == specRawMethod && m.sig.hasSelfReceiver()
                            }
                    }
            val isFirstSpecImpl = allSpecImplsForOwner.firstOrNull() === matchingSpecImpl
            val resolvedSpecMethod =
                if (isFirstSpecImpl) {
                    specKtMethod
                } else {
                    emitter.disambiguateReceiverTraitImplFnName(activeTraitPath, specKtMethod, activeSelfSyn, selfTypeName)
                }
            val resName = emitter.sourceResultName()
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.num.nonzero.NonZero")
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.num.nichetypes.NonZeroUsizeInner")
            val lbl = "advBlock${emitter.closureLabelCounter++}"
            val nTmp = "advN${emitter.closureLabelCounter++}"
            val iTmp = "advI${emitter.closureLabelCounter++}"
            return "run $lbl@{ val $nTmp = ${adjustedRenderedValueArgs[0]}; for ($iTmp in 0 until $nTmp) { if ($recvAtom.$resolvedSpecMethod() == null) return@$lbl $resName.Err<Unit, NonZero<Usize, NonZeroUsizeInner>>(NonZero.newUnchecked<NonZeroUsizeInner, Int>($nTmp - $iTmp)) }; $resName.Ok<Unit, NonZero<Usize, NonZeroUsizeInner>>(Unit) }"
        }
    }
    val inferredRecvOwnerSimple =
        (
            if (emitter.unwrapParenOrGroupExpr(expr.receiver).let { it is Expr.Path && it.path.isIdent("self") }) {
                selfTypeName
            } else {
                emitter.currentTypedLocals[receiver] ?: emitter.inferExprRenderedType(expr.receiver, selfTypeName)
            }
        )?.removeSuffix("?")?.simpleKotlinTypeName()
    val methodConstEntry =
        inferredRecvOwnerSimple?.let { owner ->
            if (owner in emitter.inspector.declaredTypeNames) {
                emitter.inspector.methodConstParamNames["$owner.$method"]
            } else {
                emitter.inspector.methodConstParamNames["$owner.$method"]
                    ?: emitter.headerContext.crateFnConstParamNames["$owner.$method"]
                    ?: emitter.scopedAbiKeysForRenderedType("$owner.$method").firstNotNullOfOrNull { emitter.headerContext.crateFnConstParamNames[it] }
                    ?: emitter.headerContext.externalCrateFnConstParams["$owner.$method"]
            }
        }
    val methodArrayBindings =
        (
            inferredRecvOwnerSimple?.let { owner ->
                emitter.inspector.methodConstArrayParamBindings["$owner.$method"]
                    ?: emitter.headerContext.crateFnConstArrayParamBindings["$owner.$method"]
                    ?: emitter.scopedAbiKeysForRenderedType("$owner.$method").firstNotNullOfOrNull {
                        emitter.headerContext.crateFnConstArrayParamBindings[it]
                    }
            }
        ).orEmpty()
    val forwardedMethodConstArgs =
        if (explicitMethodConstArgs.isEmpty() &&
            methodConstEntry != null &&
            methodConstEntry.first == allMethodArgs.size
        ) {
            emitter.resolveCalleeConstParamArgs(methodConstEntry.second, methodArrayBindings, allMethodArgs, indent, selfTypeName)
        } else {
            emptyList()
        }
    val explicitMethodSynTypeArgs =
        expr.turbofish
            ?.args
            ?.toList()
            ?.filterIsInstance<GenericArgument.TypeArg>()
            ?.map { it.type }
            .orEmpty()
    val methodWitnessTarget =
        if (inferredRecvOwnerSimple != null && inferredRecvOwnerSimple in emitter.activeTypeParamNames) {
            emitter.currentTypeParamTraitBounds[inferredRecvOwnerSimple].orEmpty().firstNotNullOfOrNull { tr ->
                emitter.crossFileTraitMethodWitnessTarget(tr, rawMethod)
            }
        } else {
            emitter.sameFileUniqueMethodWitnessTarget(inferredRecvOwnerSimple, rawMethod)
                ?: inferredRecvOwnerSimple?.takeIf { it == "ControlFlow" || rawMethod == "into_try" }?.let { owner ->
                    CrateFnAstRegistry.lookupMethod(emitter.headerContext.crateFnAstRegistryKey, owner, rawMethod)
                }
                ?: inferredRecvOwnerSimple
                    ?.takeIf { emitter.resolveConditionalTraitAdapterMethod(it, "Iterator") == "asIterator" }
                    ?.let { emitter.crossFileTraitMethodWitnessTarget("Iterator", rawMethod) }
        }
    val methodLiftingSpec =
        inferredRecvOwnerSimple?.let { emitter.resolveFnGenericLiftingSpec("$it.$method", selfTypeName) }
    val inferredNoTurbofishMethodTypeArgs: List<Pair<String, SynType>> =
        if (explicitMethodSynTypeArgs.isEmpty() &&
            typeArgs.isEmpty() &&
            inferredRecvOwnerSimple != null &&
            methodLiftingSpec != null &&
            methodLiftingSpec.liftedAssocs.isNotEmpty() &&
            methodLiftingSpec.formalTypeParams.isNotEmpty()
        ) {
            val expectedRet = methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType
            val outSyn =
                methodWitnessTarget?.first?.let { extractReturnSynType(it.output) }
                    ?: emitter.resolveMethodSignatureForOwner(inferredRecvOwnerSimple, method)?.second?.let { extractReturnSynType(it.output) }
            val calleeOutRendered = outSyn?.let { emitter.renderType(it, inferredRecvOwnerSimple) }
            if (expectedRet != null && calleeOutRendered != null) {
                val bindings = linkedMapOf<String, String>()
                emitter.extractExpectedTypeParamBindings(
                    templateTy = calleeOutRendered,
                    expectedTy = expectedRet,
                    calleeTypeParams = methodLiftingSpec.formalTypeParams.toSet(),
                    out = bindings,
                )
                val resolved =
                    methodLiftingSpec.formalTypeParams.mapNotNull { tp ->
                        val bound = bindings[tp] ?: return@mapNotNull null
                        val syn = renderedKotlinTypeToSynType(bound) ?: return@mapNotNull null
                        bound to syn
                    }
                if (resolved.size == methodLiftingSpec.formalTypeParams.size) resolved else emptyList()
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }
    val effectiveMethodSynTypeArgs =
        explicitMethodSynTypeArgs.ifEmpty { inferredNoTurbofishMethodTypeArgs.map { it.second } }
    val rawForwardedMethodWitnessArgs =
        if (methodWitnessTarget != null) {
            emitter.resolveForwardedWitnessArgsForSignature(
                calleeSig = methodWitnessTarget.first,
                calleeBlock = methodWitnessTarget.second,
                explicitTypeArgs = effectiveMethodSynTypeArgs,
                renderedExistingArgs = adjustedRenderedValueArgs,
                selfTypeName = selfTypeName,
                rawCallArgs = allMethodArgs,
                ownerGenerics = methodWitnessTarget.third,
                calleeSelfTypeName = inferredRecvOwnerSimple,
                receiverRenderedType = inferredRecvTy,
                expectedReturnRenderedType = methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType,
            )
        } else {
            emptyList()
        }
    val forwardedMethodWitnessArgs =
        rawForwardedMethodWitnessArgs.ifEmpty {
            when {
                rawMethod in setOf("try_fold", "try_rfold", "spec_try_fold", "spec_try_rfold", "iter_try_fold", "iter_try_rfold") && allMethodArgs.size == 2 -> {
                    val foldArgUnwrapped = emitter.unwrapParenOrGroupExpr(allMethodArgs[1])
                    val foldArgRet =
                        emitter
                            .inferExprRenderedType(allMethodArgs[1], selfTypeName)
                            ?.trim()
                            ?.takeIf { "->" in it }
                            ?.substringAfterLast("->")
                            ?.trim()
                            ?.removeSuffix("?")
                            ?.trim()
                            ?: (foldArgUnwrapped as? Expr.Closure)?.let { cl ->
                                val bodyTy = emitter.inferExprRenderedType(cl.body, selfTypeName)?.trim()
                                when {
                                    bodyTy?.headKotlinTypePath() == "ControlFlow" -> "ControlFlow"
                                    emitter.exprMentionsControlFlowConstructor(cl.body) -> "ControlFlow"
                                    else -> bodyTy
                                }
                            }
                    val retTp =
                        foldArgRet
                            ?: (methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)
                                ?.removeSuffix("?")
                                ?.trim()
                    if (retTp?.headKotlinTypePath() == "ControlFlow") {
                        val cfPair = retTp.asKotlinRenderedType()?.pairArgsOf("ControlFlow")
                        val cfBreak = cfPair?.first?.takeIf { it.isNotEmpty() && it != "*" && !emitter.hasOutOfScopeTypeNames(it) }
                        val cfCont =
                            cfPair?.second?.takeIf { it.isNotEmpty() && it != "*" && !emitter.hasOutOfScopeTypeNames(it) }
                                ?: emitter
                                    .inferExprRenderedType(allMethodArgs[0], selfTypeName)
                                    ?.removeSuffix("?")
                                    ?.trim()
                                    ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "*") }
                        if (cfBreak != null && cfCont != null) {
                            listOf(
                                "{ wArg0: $cfCont -> ControlFlow.fromOutput<$cfBreak, $cfCont>(wArg0) }",
                                "{ wArg0: ControlFlow<$cfBreak, Nothing> -> ControlFlow.fromResidual<$cfBreak, $cfCont>(wArg0) }",
                            )
                        } else {
                            listOf("{ wArg0 -> ControlFlow.fromOutput(wArg0) }", "{ wArg0 -> ControlFlow.fromResidual(wArg0) }")
                        }
                    } else if (retTp?.headKotlinTypePath() == "Result") {
                        val resPair = retTp.asKotlinRenderedType()?.pairArgsOf("Result")
                        val okTy =
                            resPair?.first?.takeIf { it.isNotEmpty() && it != "*" && !emitter.hasOutOfScopeTypeNames(it) }
                                ?: emitter
                                    .inferExprRenderedType(allMethodArgs[0], selfTypeName)
                                    ?.removeSuffix("?")
                                    ?.trim()
                                    ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "*") }
                        val errTy = resPair?.second?.takeIf { it.isNotEmpty() && it != "*" && !emitter.hasOutOfScopeTypeNames(it) }
                        if (okTy != null && errTy != null) {
                            listOf(
                                "{ wArg0: $okTy -> Result.fromOutput<$okTy, $errTy>(wArg0) }",
                                "{ wArg0: Result<Nothing, $errTy> -> Result.fromResidual<$okTy, $errTy>(wArg0) }",
                            )
                        } else {
                            listOf("{ wArg0 -> Result.fromOutput(wArg0) }", "{ wArg0 -> Result.fromResidual(wArg0) }")
                        }
                    } else {
                        val fromOut = retTp?.let { emitter.currentTypeParamWitnessCalls[it to "from_output"] }
                        val fromRes = retTp?.let { emitter.currentTypeParamWitnessCalls[it to "from_residual"] }
                        if (fromOut != null && fromRes != null) listOf(fromOut, fromRes) else emptyList()
                    }
                }
                rawMethod == "try_map" && allMethodArgs.size == 1 -> {
                    val fnArgUnwrapped = emitter.unwrapParenOrGroupExpr(allMethodArgs[0]) as? Expr.Call
                    val wrapSegs = (fnArgUnwrapped?.func?.let(emitter::unwrapParenOrGroupExpr) as? Expr.Path)?.path?.cleanIdentStrings()
                    if (wrapSegs != null &&
                        wrapSegs.takeLast(2) in setOf(listOf("NeverShortCircuit", "wrap_mut_1"), listOf("NeverShortCircuit", "wrap_mut_2"))
                    ) {
                        val outTy =
                            (methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)
                                ?.removeSuffix("?")
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "*") && !emitter.hasOutOfScopeTypeNames(it) }
                        if (outTy != null) {
                            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ops.trytrait.NeverShortCircuitResidual")
                            listOf(
                                "{ wArg0: $outTy -> NeverShortCircuit.fromOutput(wArg0) }",
                                "{ wArg0: NeverShortCircuitResidual -> NeverShortCircuit.fromResidual<$outTy>(wArg0) }",
                            )
                        } else {
                            listOf(
                                "{ wArg0 -> NeverShortCircuit.fromOutput(wArg0) }",
                                "{ wArg0 -> NeverShortCircuit.fromResidual(wArg0) }",
                            )
                        }
                    } else {
                        val retTp =
                            (methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)
                                ?.removeSuffix("?")
                                ?.trim()
                        val fromOut = retTp?.let { emitter.currentTypeParamWitnessCalls[it to "from_output"] }
                        val fromRes = retTp?.let { emitter.currentTypeParamWitnessCalls[it to "from_residual"] }
                        if (fromOut != null && fromRes != null) listOf(fromOut, fromRes) else emptyList()
                    }
                }
                rawMethod == "try_for_each" && allMethodArgs.size == 1 -> {
                    val fnArgUnwrapped = emitter.unwrapParenOrGroupExpr(allMethodArgs[0])
                    val fnArgRet =
                        emitter
                            .inferExprRenderedType(allMethodArgs[0], selfTypeName)
                            ?.trim()
                            ?.takeIf { "->" in it }
                            ?.substringAfterLast("->")
                            ?.trim()
                            ?.removeSuffix("?")
                            ?.trim()
                            ?: (fnArgUnwrapped as? Expr.Closure)?.let { cl ->
                                val bodyTy = emitter.inferExprRenderedType(cl.body, selfTypeName)?.trim()
                                when {
                                    bodyTy?.headKotlinTypePath() == "ControlFlow" -> bodyTy
                                    emitter.exprMentionsControlFlowConstructor(cl.body) -> "ControlFlow"
                                    else -> bodyTy
                                }
                            }
                    val retTp =
                        fnArgRet
                            ?: (methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)
                                ?.removeSuffix("?")
                                ?.trim()
                    if (retTp?.headKotlinTypePath() == "ControlFlow") {
                        val cfPair = retTp.asKotlinRenderedType()?.pairArgsOf("ControlFlow")
                        val cfBreak = cfPair?.first?.takeIf { it.isNotEmpty() && it != "*" && !emitter.hasOutOfScopeTypeNames(it) } ?: "Unit"
                        val cfCont = cfPair?.second?.takeIf { it.isNotEmpty() && it != "*" && !emitter.hasOutOfScopeTypeNames(it) } ?: "Unit"
                        listOf(
                            "{ wArg0: $cfCont -> ControlFlow.fromOutput<$cfBreak, $cfCont>(wArg0) }",
                            "{ wArg0: ControlFlow<$cfBreak, Nothing> -> ControlFlow.fromResidual<$cfBreak, $cfCont>(wArg0) }",
                        )
                    } else {
                        val fromOut = retTp?.let { emitter.currentTypeParamWitnessCalls[it to "from_output"] }
                        val fromRes = retTp?.let { emitter.currentTypeParamWitnessCalls[it to "from_residual"] }
                        if (fromOut != null && fromRes != null) listOf(fromOut, fromRes) else emptyList()
                    }
                }
                rawMethod == "into_try" && allMethodArgs.isEmpty() -> {
                    val retTp =
                        (methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)
                            ?.removeSuffix("?")
                            ?.trim()
                    val fromOut =
                        retTp?.let { emitter.currentTypeParamWitnessCalls[it to "from_output"] }
                            ?: emitter.currentTypeParamWitnessCalls.entries
                                .filter { it.key.second == "from_output" }
                                .map { it.value }
                                .distinct()
                                .singleOrNull()
                    if (fromOut != null) listOf(fromOut) else emptyList()
                }
                else -> emptyList()
            }
        }
    val nullableOptionTryFoldInner: String? =
        if (rawMethod in setOf("try_fold", "try_rfold") &&
            allMethodArgs.size == 2 &&
            adjustedRenderedValueArgs.size == 2 &&
            emitter.hasCrateDeclaredTrait("Try") &&
            ("core" in emitter.headerContext.crateNamespaces || emitter.headerContext.packageName?.startsWith(CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)) == true) &&
            !emitter.hasDeclaredOptionEnum()
        ) {
            val fRawTy = emitter.inferExprRenderedType(allMethodArgs[1], selfTypeName)?.trim()
            val fRetRaw =
                fRawTy
                    ?.takeIf { "->" in it }
                    ?.substringAfterLast("->")
                    ?.trim()
            if (fRetRaw != null && fRetRaw.endsWith("?")) {
                fRetRaw.removeSuffix("?").trim().takeIf { it.isNotEmpty() && !emitter.hasOutOfScopeTypeNames(it) }
            } else {
                null
            }
        } else {
            null
        }
    val effectiveAdjustedValueArgs =
        if (nullableOptionTryFoldInner != null) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.option.Option")
            val fAtom = if (emitter.isAtomicPostfixReceiver(allMethodArgs[1], adjustedRenderedValueArgs[1])) adjustedRenderedValueArgs[1] else "(${adjustedRenderedValueArgs[1]})"
            listOf(
                adjustedRenderedValueArgs[0],
                "{ wAcc, wItem -> $fAtom(wAcc, wItem)?.let { Option.Some(it) } ?: Option.None() }",
            )
        } else {
            adjustedRenderedValueArgs
        }
    val effectiveForwardedWitnessArgs =
        if (nullableOptionTryFoldInner != null) {
            val inner = nullableOptionTryFoldInner
            if (forwardedMethodWitnessArgs.size == 3) {
                listOf(
                    "{ wArg0: Option<$inner> -> wArg0.branch() }",
                    "{ wArg0: $inner -> Option.fromOutput(wArg0) }",
                    "{ wArg0: Option<Nothing> -> Option.fromResidual<$inner>(wArg0) }",
                )
            } else {
                listOf(
                    "{ wArg0: $inner -> Option.fromOutput(wArg0) }",
                    "{ wArg0: Option<Nothing> -> Option.fromResidual<$inner>(wArg0) }",
                )
            }
        } else {
            forwardedMethodWitnessArgs
        }
    val valueArgs =
        macroTypeArgs +
            effectiveAdjustedValueArgs +
            explicitMethodConstArgs.ifEmpty { forwardedMethodConstArgs } +
            effectiveForwardedWitnessArgs
    if (typeArgs.isEmpty() &&
        rawMethod in setOf("try_fold", "try_rfold") &&
        allMethodArgs.size == 2 &&
        effectiveAdjustedValueArgs.size == 2 &&
        effectiveForwardedWitnessArgs.size == 2 &&
        inferredRecvTy?.removeSuffix("?")?.trim()?.let {
            it.startsWith("List<") || it.startsWith("MutableList<") || it.startsWith("ArrayDeque<")
        } == true
    ) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ops.controlflow.ControlFlow")
        val seqExpr = if (rawMethod == "try_rfold") "$recvAtom.asReversed()" else recvAtom
        val accVar = "tryFoldAcc${emitter.closureLabelCounter++}"
        val itemVar = "tryFoldItem${emitter.closureLabelCounter++}"
        val brVar = "tryBranch${emitter.closureLabelCounter++}"
        val initExprStr = effectiveAdjustedValueArgs[0]
        val fStr = effectiveAdjustedValueArgs[1]
        val fAtom = if (emitter.isAtomicPostfixReceiver(allMethodArgs[1], fStr)) fStr else "($fStr)"
        val outFn = effectiveForwardedWitnessArgs[0]
        val resFn = effectiveForwardedWitnessArgs[1]
        val runTypeArg =
            (
                emitter.currentTypedLocals[outFn]?.substringAfterLast("->", "")?.trim()
                    ?: outFn
                        .takeIf { it.startsWith("fromOutput") && it.endsWith("Fn") }
                        ?.removePrefix("fromOutput")
                        ?.removeSuffix("Fn")
                        ?.takeIf { it in emitter.activeTypeParamNames }
            )?.takeIf { it.isNotEmpty() && !emitter.hasOutOfScopeTypeNames(it) }
                ?.let { "<$it>" }
                .orEmpty()
        return "run$runTypeArg { var $accVar = $initExprStr; for ($itemVar in $seqExpr) { $accVar = when (val $brVar = $fAtom($accVar, $itemVar).branch()) { is ControlFlow.Continue<*, *> -> $brVar.value; is ControlFlow.Break<*, *> -> return@run ($resFn)($brVar.value) } }; ($outFn)($accVar) }"
    }
    val args = valueArgs.joinToString(", ")
    if (typeArgs.isEmpty() && method in CORE_SLICE_OR_PTR_METHODS) {
        val recvCheckExpr =
            (emitter.unwrapParenOrGroupExpr(expr.receiver) as? Expr.Reference)?.let { emitter.unwrapParenOrGroupExpr(it.expr) }
                ?: expr.receiver
        val recvType = emitter.inferExprRenderedType(recvCheckExpr, selfTypeName)?.removeSuffix("?")?.trim()
        val recvOwnerSimple = recvType?.simpleKotlinTypeName()
        val hasUserMethod = recvOwnerSimple != null && method in emitter.inspector.instanceMethodsByType[recvOwnerSimple].orEmpty()
        val isStorageOrMaybeUninit =
            receiver.startsWith("MaybeUninit.") ||
                recvType?.asKotlinRenderedType()?.simpleName == "MaybeUninit" ||
                receiver in emitter.currentAddressableLocals.values
        val isPrimitiveArrayReceiver = recvOwnerSimple in PRIMITIVE_ARRAY_TYPES
        val isKnownSliceOrArrayType =
            recvType != null &&
                (
                    recvType.startsWith("List<") ||
                        recvType.startsWith("MutableList<") ||
                        recvType.startsWith("Slice<") ||
                        isPrimitiveArrayReceiver ||
                        recvOwnerSimple?.endsWith("Slice") == true
                )
        if (!isStorageOrMaybeUninit && !hasUserMethod && recvOwnerSimple !in NON_SLICE_CORE_OWNER_TYPES && (recvType == null || isKnownSliceOrArrayType)) {
            val isPointer = method == "asPtr" || method == "asMutPtr"
            registerCoreSubpkgImport(if (isPrimitiveArrayReceiver && isPointer) "mem" else "slice", method)
            if (isPrimitiveArrayReceiver && method in LIST_ONLY_SLICE_METHODS) {
                val list = emitter.renderLiveArrayView(receiver, recvType) ?: "$receiver.toList()".takeIf { "Mut" !in method }
                if (list != null) return "$list.$method($args)"
            }
        }
    }
    if ((rawMethod == "then" || rawMethod == "then_some") &&
        typeArgs.isEmpty() &&
        adjustedRenderedValueArgs.size == 1 &&
        (emitter.currentTypedLocals[receiver] ?: inferredRecvTy)?.removeSuffix("?")?.trim() == "Boolean"
    ) {
        val recvAtom = if (emitter.isAtomicPostfixReceiver(expr.receiver, receiver)) receiver else "($receiver)"
        return if (rawMethod == "then") {
            "if ($recvAtom) (${adjustedRenderedValueArgs[0]})() else null"
        } else {
            "if ($recvAtom) (${adjustedRenderedValueArgs[0]}) else null"
        }
    }
    if (rawMethod in setOf("copied", "cloned") &&
        allMethodArgs.isEmpty() &&
        typeArgs.isEmpty() &&
        emitter.usesTaggedCoreResult() &&
        (
            rustResultTypeArguments(inferredRecvTy) != null ||
                (inferredRecvTy == null && emitter.currentEnclosingReturnRenderedType?.let(::rustResultTypeArguments) != null)
        )
    ) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        val fq = "$coreNs.result.$method"
        CoreIntrinsicLowering.registerCoreImport(emitter, fq)
        emitter.overloadableExtensionImports += "import $fq"
    }
    if (method == "toStringLossy" &&
        valueArgs.isEmpty() &&
        "toStringLossy" !in emitter.inspector.declaredTopLevelFnRawNames
    ) {
        val allocLossyPkg =
            emitter.headerContext.externalCrateSymbolPackages["alloc"]
                ?.get("toStringLossy")
                ?.firstOrNull()
                ?: "${CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)}.ffi.cstr"
        CoreIntrinsicLowering.registerCoreImport(emitter, "$allocLossyPkg.toStringLossy")
    }
    val callRendered =
        run {
            if (rawMethod == "as_ref" && allMethodArgs.isEmpty() && typeArgs.isEmpty() && inferredRecvOwnerSimple != null) {
                val expectedAsRefTargetSimple =
                    (methodEntryParseTarget ?: emitter.currentEnclosingReturnRenderedType)
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.simpleKotlinTypeName()
                        ?.takeIf { it.isNotEmpty() }
                if (expectedAsRefTargetSimple != null) {
                    val disambig = "asRef$expectedAsRefTargetSimple"
                    val hasDisambig =
                        disambig in emitter.inspector.instanceMethodsByType[inferredRecvOwnerSimple].orEmpty() ||
                            "$inferredRecvOwnerSimple.$disambig" in emitter.headerContext.crateInstanceMethodKeys ||
                            "$inferredRecvOwnerSimple.$disambig" in emitter.headerContext.crateFnReturnTypes ||
                            emitter.scopedAbiKeysForRenderedType(inferredRecvOwnerSimple).any {
                                "$it.$disambig" in emitter.headerContext.crateInstanceMethodKeys ||
                                    "$it.$disambig" in emitter.headerContext.crateFnReturnTypes
                            }
                    if (hasDisambig) {
                        method = disambig
                    } else if (inferredRecvOwnerSimple == "Path" &&
                        expectedAsRefTargetSimple == "OsStr" &&
                        emitter.hasCrossFileDirectReceiverMethod("Path", "asOsStr", "as_os_str", 0)
                    ) {
                        method = "asOsStr"
                    }
                }
            }
            val zeroArgHashPrefersDeref =
                rawMethod == "hash" &&
                    allMethodArgs.isEmpty() &&
                    inferredRecvOwnerSimple != null &&
                    inferredRecvOwnerSimple in emitter.headerContext.crateDerefTargetSpecs
            val resolvedSigForOwner =
                if (!zeroArgHashPrefersDeref && inferredRecvOwnerSimple != null) {
                    emitter.resolveMethodSignatureForOwner(inferredRecvOwnerSimple, method)?.second
                } else {
                    null
                }
            val directReceiverMethod =
                inferredRecvOwnerSimple != null &&
                    (
                        method in emitter.inspector.instanceMethodsByType[inferredRecvOwnerSimple].orEmpty() ||
                            emitter
                                .sameFileUniqueImplMethod(inferredRecvOwnerSimple, rawMethod)
                                ?.first
                                ?.sig
                                ?.hasSelfReceiver() == true ||
                            resolvedSigForOwner?.hasSelfReceiver() == true ||
                            emitter.hasCrossFileDirectReceiverMethod(inferredRecvOwnerSimple, method, rawMethod, allMethodArgs.size) ||
                            emitter.ownerImplementsTraitDeclaringMethod(inferredRecvOwnerSimple, rawMethod)
                    )
            val recvFullTy =
                if (emitter.unwrapParenOrGroupExpr(expr.receiver).let { it is Expr.Path && it.path.isIdent("self") }) {
                    selfTypeName
                } else {
                    emitter.currentTypedLocals[receiver] ?: emitter.inferExprRenderedType(expr.receiver, selfTypeName)
                }?.removeSuffix("?")?.trim()
            val manuallyDropped = emitter.rustManuallyDropPayload(recvFullTy) != null
            val manuallyDropOwnMethod = manuallyDropped && rawMethod in setOf("deref", "deref_mut", "clone")
            val derefTarget =
                if (ownedStringGuardPointee == null &&
                    (!directReceiverMethod || (manuallyDropped && !manuallyDropOwnMethod)) &&
                    !manuallyDropOwnMethod &&
                    inferredRecvOwnerSimple != null
                ) {
                    recvFullTy?.let { emitter.resolveDirectDerefTarget(it) }?.removeSuffix("?")?.trim()
                } else {
                    null
                }
            val derefTp = derefTarget?.headKotlinTypePath()?.takeIf { it in emitter.activeTypeParamNames || it in emitter.currentTypeParamTraitBounds }
            val derefTraitHasMethod =
                if (derefTp != null) {
                    val visited = linkedSetOf<String>()
                    val queue = ArrayDeque(emitter.currentTypeParamTraitBounds[derefTp].orEmpty())
                    var matched = false
                    while (queue.isNotEmpty()) {
                        val tr = queue.removeFirst()
                        if (!visited.add(tr)) continue
                        val decl = emitter.lookupDeclaredTraitAst(tr) ?: continue
                        if (decl.items.any { tItem -> tItem is TraitItem.Fn && tItem.sig.cleanFnName() == rawMethod && tItem.sig.hasSelfReceiver() }) {
                            matched = true
                            break
                        }
                        for (sup in decl.supertraits.toList()) {
                            if (sup is TypeParamBound.Trait && sup.maybe == null) {
                                sup.path.lastKotlinTypeName()?.let(queue::addLast)
                            }
                        }
                    }
                    matched
                } else {
                    false
                }
            var derefMatchedTargetSimple: String? = null
            var derefMatchedTargetRaw: String? = null
            val derefHopAccessors = mutableListOf<String>()
            val derefConcreteHops: Int =
                if (!derefTraitHasMethod && derefTarget != null && derefTp == null) {
                    var matchedHops = 0
                    var curTy: String? = derefTarget
                    var prevOwnerSimple: String? = inferredRecvOwnerSimple
                    val visitedTargets = hashSetOf<String>()
                    if (inferredRecvOwnerSimple != null) visitedTargets += inferredRecvOwnerSimple
                    for (hop in 1..4) {
                        val hopTy = curTy ?: break
                        val targetOwner = hopTy.headKotlinTypePath()
                        val targetSimple = targetOwner.simpleKotlinTypeName()
                        val resolvedTargetSimple = emitter.resolveTypeAliasOwnerName(targetSimple)
                        if (targetOwner.isEmpty() || !visitedTargets.add(hopTy)) break
                        val hopAccessor =
                            if (prevOwnerSimple in setOf("Ref", "RefMut") && prevOwnerSimple !in emitter.inspector.declaredTypeNames) {
                                ".value"
                            } else {
                                ".deref()"
                            }
                        derefHopAccessors += hopAccessor
                        val hasDirectTargetMethod =
                            method in emitter.inspector.instanceMethodsByType[targetOwner].orEmpty() ||
                                method in emitter.inspector.instanceMethodsByType[targetSimple].orEmpty() ||
                                method in emitter.inspector.instanceMethodsByType[resolvedTargetSimple].orEmpty() ||
                                emitter
                                    .sameFileUniqueImplMethod(targetOwner, rawMethod)
                                    ?.first
                                    ?.sig
                                    ?.hasSelfReceiver() == true ||
                                emitter
                                    .sameFileUniqueImplMethod(targetSimple, rawMethod)
                                    ?.first
                                    ?.sig
                                    ?.hasSelfReceiver() == true ||
                                (
                                    resolvedTargetSimple != targetSimple &&
                                        emitter
                                            .sameFileUniqueImplMethod(resolvedTargetSimple, rawMethod)
                                            ?.first
                                            ?.sig
                                            ?.hasSelfReceiver() == true
                                ) ||
                                emitter.hasCrossFileDirectReceiverMethod(targetOwner, method, rawMethod) ||
                                emitter.hasCrossFileDirectReceiverMethod(targetSimple, method, rawMethod) ||
                                (resolvedTargetSimple != targetSimple && emitter.hasCrossFileDirectReceiverMethod(resolvedTargetSimple, method, rawMethod)) ||
                                "$targetSimple.$method" in emitter.headerContext.externalCrateFnParamSimpleTypes ||
                                (resolvedTargetSimple != targetSimple && "$resolvedTargetSimple.$method" in emitter.headerContext.externalCrateFnParamSimpleTypes) ||
                                (inferredRecvOwnerSimple == "Box" && "Box" !in emitter.inspector.declaredTypeNames && rawMethod !in setOf("deref", "deref_mut", "clone", "drop")) ||
                                (
                                    (manuallyDropped || inferredRecvOwnerSimple in STDLIB_SINGLE_ARG_DEREF_GUARDS) &&
                                        inferredRecvOwnerSimple !in emitter.inspector.declaredTypeNames &&
                                        rawMethod !in
                                        setOf(
                                            "deref",
                                            "deref_mut",
                                            "clone",
                                            "drop",
                                            "map",
                                            "filter_map",
                                            "split",
                                            "map_split",
                                            "leak",
                                            "clone_into",
                                            "value",
                                            "unwrap",
                                            "unwrap_or",
                                            "unwrap_or_else",
                                            "unwrap_or_default",
                                            "expect",
                                            "is_ok",
                                            "is_err",
                                            "map_err",
                                            "ok",
                                            "err",
                                        )
                                ) ||
                                (manuallyDropped && emitter.hasSourceProviderInstanceMethod(hopTy, method)) ||
                                emitter.headerContext.externalCrateFnReturnTypes.containsKey("$targetSimple.$method") ||
                                (
                                    targetSimple.startsWith("Atomic") &&
                                        method in setOf("load", "store", "swap", "compareExchange", "compareExchangeWeak", "fetchAdd", "fetchSub", "fetchAnd", "fetchOr", "fetchXor", "fetchUpdate", "intoInner", "getMut")
                                )
                        val implTraitsToCheck = linkedSetOf<Pair<String, Path?>>()
                        for (implItem in sameFileNestedItems(emitter.file.items).filterIsInstance<Item.Impl>()) {
                            if (!itemHasDocOnlyCfg(implItem) &&
                                implItem.traitPath != null &&
                                emitter.extractDirectOwnerTypeName(implItem.selfType, implItem.generics).let { it == targetSimple || it == resolvedTargetSimple }
                            ) {
                                implItem.traitPath!!.path.lastKotlinTypeName()?.let { trKt ->
                                    implTraitsToCheck += trKt to (implItem.traitPath!!.path as Path?)
                                }
                            }
                        }
                        for (scopedKey in (emitter.scopedAbiKeysForRenderedType(hopTy) + listOfNotNull(targetSimple.takeIf { it.isNotEmpty() }, resolvedTargetSimple.takeIf { it.isNotEmpty() })).distinct()) {
                            for (trKt in emitter.headerContext.crateOwnerImplementedTraits[scopedKey].orEmpty()) {
                                implTraitsToCheck += trKt to null
                            }
                        }
                        val hasTraitMethod =
                            run {
                                val visitedTraits = hashSetOf<String>()
                                val queue = ArrayDeque(implTraitsToCheck.toList())
                                var found = false
                                while (queue.isNotEmpty()) {
                                    val (curTr, curPath) = queue.removeFirst()
                                    if (!visitedTraits.add(curTr)) continue
                                    val decl = emitter.lookupDeclaredTraitAst(curTr, curPath) ?: continue
                                    if (decl.items.any { tItem ->
                                            tItem is TraitItem.Fn && tItem.sig.cleanFnName() == rawMethod && tItem.sig.hasSelfReceiver()
                                        }
                                    ) {
                                        found = true
                                        break
                                    }
                                    for (sup in decl.supertraits.toList()) {
                                        if (sup is TypeParamBound.Trait && sup.maybe == null) {
                                            sup.path.lastKotlinTypeName()?.let { queue.addLast(it to sup.path) }
                                        }
                                    }
                                }
                                found
                            }
                        if (hasDirectTargetMethod || hasTraitMethod) {
                            matchedHops = hop
                            derefMatchedTargetSimple = targetSimple
                            derefMatchedTargetRaw = hopTy
                            break
                        }
                        prevOwnerSimple = targetSimple
                        curTy = emitter.resolveDirectDerefTarget(hopTy)?.removeSuffix("?")?.trim()
                    }
                    matchedHops
                } else {
                    0
                }
            val defaultSingleDerefAccessor =
                if (inferredRecvOwnerSimple in setOf("Ref", "RefMut") && inferredRecvOwnerSimple !in emitter.inspector.declaredTypeNames) {
                    ".value"
                } else {
                    ".deref()"
                }
            val derefConcreteHasMethod = derefConcreteHops > 0
            val derefSliceOrStringProp =
                if (!derefTraitHasMethod && !derefConcreteHasMethod && derefTarget != null && derefTp == null) {
                    val targetOwner = derefTarget.headKotlinTypePath()
                    val isSliceLike = targetOwner in setOf("List", "MutableList") || derefTarget in PRIMITIVE_ARRAY_TYPES
                    when {
                        targetOwner == "String" && rawMethod == "len" && valueArgs.isEmpty() && typeArgs.isEmpty() ->
                            "$receiver$defaultSingleDerefAccessor.length${if (emitter.headerContext.rawAbiMode) "" else ".toUsize()"}"
                        isSliceLike && rawMethod == "len" && valueArgs.isEmpty() && typeArgs.isEmpty() ->
                            "$receiver$defaultSingleDerefAccessor.size${if (emitter.headerContext.rawAbiMode) "" else ".toUsize()"}"
                        (isSliceLike || targetOwner == "String") && rawMethod == "is_empty" && valueArgs.isEmpty() && typeArgs.isEmpty() ->
                            "$receiver$defaultSingleDerefAccessor.isEmpty()"
                        else -> null
                    }
                } else {
                    null
                }
            val derefSliceExtMethod =
                !derefTraitHasMethod &&
                    !derefConcreteHasMethod &&
                    derefSliceOrStringProp == null &&
                    derefTarget != null &&
                    derefTarget.headKotlinTypePath() in setOf("List", "MutableList") &&
                    rawMethod in DEREF_FORWARDED_SLICE_METHODS
            val derefMutableListMethod =
                if (!derefTraitHasMethod &&
                    !derefConcreteHasMethod &&
                    derefSliceOrStringProp == null &&
                    derefTarget != null &&
                    (manuallyDropped || inferredRecvOwnerSimple in STDLIB_SINGLE_ARG_DEREF_GUARDS) &&
                    typeArgs.isEmpty()
                ) {
                    val targetHead = derefTarget.headKotlinTypePath()
                    when {
                        targetHead == "Vec" && "Vec" !in emitter.inspector.declaredTypeNames ->
                            when {
                                rawMethod == "push" && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.push($args)"
                                rawMethod == "clear" && valueArgs.isEmpty() -> "$receiver$defaultSingleDerefAccessor.clear()"
                                rawMethod == "pop" && valueArgs.isEmpty() -> "$receiver$defaultSingleDerefAccessor.pop()"
                                rawMethod == "len" && valueArgs.isEmpty() -> {
                                    emitter.recordMemberResolvedCoreExt("len")
                                    "$receiver$defaultSingleDerefAccessor.len()"
                                }
                                rawMethod == "capacity" && valueArgs.isEmpty() -> "$receiver$defaultSingleDerefAccessor.capacity()"
                                rawMethod == "set_len" && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.setLen($args)"
                                rawMethod == "reserve_exact" && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.reserveExact($args)"
                                rawMethod == "as_mut_ptr" && valueArgs.isEmpty() -> "$receiver$defaultSingleDerefAccessor.asMutPtr()"
                                rawMethod == "as_ptr" && valueArgs.isEmpty() -> "$receiver$defaultSingleDerefAccessor.asPtr()"
                                rawMethod == "as_mut_slice" && valueArgs.isEmpty() ->
                                    if (emitter.headerContext.rawAbiMode) "$receiver$defaultSingleDerefAccessor.asMutSlice()" else "$receiver$defaultSingleDerefAccessor.asSliceMut()"
                                rawMethod == "spare_capacity_mut" && valueArgs.isEmpty() && !emitter.headerContext.rawAbiMode ->
                                    "$receiver$defaultSingleDerefAccessor.spareCapacitySliceMut()"
                                rawMethod == "is_empty" && valueArgs.isEmpty() -> "$receiver$defaultSingleDerefAccessor.isEmpty()"
                                rawMethod == "extend" && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.extend($args)"
                                rawMethod == "extend_from_slice" && valueArgs.size == 1 ->
                                    if (emitter.headerContext.rawAbiMode) "$receiver$defaultSingleDerefAccessor.extendFromSlice($args)" else "$receiver$defaultSingleDerefAccessor.extendFromSliceRef($args)"
                                rawMethod == "retain" && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.retain($args)"
                                rawMethod == "resize" && valueArgs.size == 2 -> "$receiver$defaultSingleDerefAccessor.resize($args)"
                                rawMethod == "truncate" && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.truncate($args)"
                                rawMethod == "reserve" && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.reserve($args)"
                                rawMethod == "insert" && valueArgs.size == 2 -> "$receiver$defaultSingleDerefAccessor.insert($args)"
                                rawMethod == "remove" && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.remove($args)"
                                rawMethod == "swap_remove" && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.swapRemove($args)"
                                rawMethod == "as_slice" && valueArgs.isEmpty() ->
                                    if (emitter.headerContext.rawAbiMode) "$receiver$defaultSingleDerefAccessor.asSlice()" else "$receiver$defaultSingleDerefAccessor.asSliceRef()"
                                rawMethod in setOf("first", "first_mut") && valueArgs.isEmpty() -> "$receiver$defaultSingleDerefAccessor.first()"
                                rawMethod in setOf("last", "last_mut") && valueArgs.isEmpty() -> "$receiver$defaultSingleDerefAccessor.last()"
                                rawMethod in setOf("get", "get_mut") && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.getChecked($args)"
                                rawMethod == "clone" && valueArgs.isEmpty() -> "$receiver$defaultSingleDerefAccessor.clone()"
                                else -> null
                            }
                        targetHead == "MutableList" ->
                            when {
                                rawMethod == "push" && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.add($args)"
                                rawMethod == "clear" && valueArgs.isEmpty() -> "$receiver$defaultSingleDerefAccessor.clear()"
                                rawMethod == "pop" && valueArgs.isEmpty() -> "$receiver$defaultSingleDerefAccessor.removeLastOrNull()"
                                rawMethod == "extend" && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.addAll($args)"
                                rawMethod == "retain" && valueArgs.size == 1 -> "$receiver$defaultSingleDerefAccessor.retainAll($args)"
                                else -> null
                            }
                        else -> null
                    }
                } else {
                    null
                }
            val effectiveTypeArgs =
                when {
                    typeArgs.isNotEmpty() && inferredRecvOwnerSimple != null -> {
                        if (methodLiftingSpec != null &&
                            (methodLiftingSpec.strippedOrphanTypeParams.isNotEmpty() || methodLiftingSpec.liftedAssocs.isNotEmpty())
                        ) {
                            emitter.augmentCalleeGenericTypeArgs(
                                plainCalleeBase = "$inferredRecvOwnerSimple.$method",
                                explicitGenericArgs =
                                    expr.turbofish
                                        ?.args
                                        ?.toList()
                                        .orEmpty(),
                                rawArgs = allMethodArgs,
                                currentTypeArgsSuffix = typeArgs,
                                selfTypeName = selfTypeName,
                            )
                        } else {
                            typeArgs
                        }
                    }
                    inferredNoTurbofishMethodTypeArgs.isNotEmpty() && inferredRecvOwnerSimple != null -> {
                        val syntheticSuffix = "<${inferredNoTurbofishMethodTypeArgs.joinToString(", ") { it.first }}>"
                        emitter.augmentCalleeGenericTypeArgs(
                            plainCalleeBase = "$inferredRecvOwnerSimple.$method",
                            explicitGenericArgs =
                                inferredNoTurbofishMethodTypeArgs.map { (_, synTy) ->
                                    GenericArgument.TypeArg(type = synTy)
                                },
                            rawArgs = allMethodArgs,
                            currentTypeArgsSuffix = syntheticSuffix,
                            selfTypeName = selfTypeName,
                        )
                    }
                    else -> typeArgs
                }
            val derefSuffix =
                if (derefConcreteHops > 0 && derefHopAccessors.size >= derefConcreteHops) {
                    derefHopAccessors.take(derefConcreteHops).joinToString("")
                } else if (derefConcreteHops > 0) {
                    ".deref()".repeat(derefConcreteHops)
                } else {
                    defaultSingleDerefAccessor
                }
            when {
                derefSliceOrStringProp != null -> derefSliceOrStringProp
                derefMutableListMethod != null -> derefMutableListMethod
                derefTraitHasMethod || derefConcreteHasMethod || derefSliceExtMethod -> {
                    val postDerefOwnerRaw = (derefMatchedTargetRaw ?: derefTarget)?.removeSuffix("?")?.trim()
                    val postDerefTarget = derefMatchedTargetSimple ?: derefTarget?.headKotlinTypePath()?.simpleKotlinTypeName()
                    if (!postDerefTarget.isNullOrEmpty() && postDerefTarget != inferredRecvOwnerSimple) {
                        emitter.registerCompanionExtensionImportIfNeeded("$postDerefTarget.$method", overloadable = true)
                    }
                    if (method in TranslationSession.returnDispatchedTraits.extensionMethodKotlinNames()) {
                        emitter.calledReturnDispatchedReceivers.getOrPut(method) { linkedSetOf() } += (postDerefTarget ?: "*")
                    }
                    if (effectiveTypeArgs.isEmpty() && method in TRACKED_METHOD_CALL_CORE_EXTS) {
                        recordTrackedCoreExtMethodCall(emitter, method, args, postDerefOwnerRaw)
                    }
                    "$receiver$derefSuffix.$method$effectiveTypeArgs($args)"
                }
                else -> {
                    val enclTrait = emitter.currentEnclosingTraitDecl
                    val enclName = enclTrait?.ident?.toString()?.let(::rustTypeIdentToKotlin)
                    val recvTrimmed = receiver.trim()
                    val recvCleanTy =
                        (emitter.currentTypedLocals[recvTrimmed] ?: emitter.inferExprRenderedType(expr.receiver, selfTypeName))
                            ?.removeSuffix("?")
                            ?.trim()
                    val isLocalGenericExtOnSelf =
                        emitter.inTraitDefaultMethodBody &&
                            emitter.currentTraitSelfTypeParam != null &&
                            recvTrimmed == "this" &&
                            rawMethod !in emitter.currentTraitMethodRawNames &&
                            (emitter.activeLocalBlockItems + emitter.file.items).any { item ->
                                item is Item.Impl &&
                                    !itemHasDocOnlyCfg(item) &&
                                    item.generics.params
                                        .toList()
                                        .any { it is GenericParam.TypeParam } &&
                                    item.items.any { m -> m is ImplItem.Fn && m.sig.cleanFnName() == rawMethod }
                            }
                    val extraSelfBoundTarget =
                        if (emitter.inTraitDefaultMethodBody &&
                            recvTrimmed == "this" &&
                            rawMethod !in emitter.currentTraitMethodRawNames &&
                            emitter.currentTraitMethodExtraSelfBounds.isNotEmpty()
                        ) {
                            emitter.currentTraitMethodExtraSelfBounds
                                .firstOrNull { (subTraitKt, _) ->
                                    val trDecl = emitter.lookupDeclaredTraitAst(subTraitKt)
                                    trDecl?.items?.any { ti ->
                                        ti is TraitItem.Fn && !traitItemHasDocOnlyCfg(ti) && ti.sig.hasSelfReceiver() && ti.sig.cleanFnName() == rawMethod
                                    } == true
                                }?.second
                        } else {
                            null
                        }
                    val extraAssocBoundTarget =
                        if (extraSelfBoundTarget == null &&
                            emitter.inTraitDefaultMethodBody &&
                            recvTrimmed != "this" &&
                            recvCleanTy != null &&
                            emitter.currentTraitMethodExtraAssocBounds.isNotEmpty()
                        ) {
                            emitter.currentTraitMethodExtraAssocBounds[recvCleanTy]
                                .orEmpty()
                                .firstOrNull { (subTraitKt, _) ->
                                    val trDecl = emitter.lookupDeclaredTraitAst(subTraitKt)
                                    trDecl?.items?.any { ti ->
                                        ti is TraitItem.Fn && !traitItemHasDocOnlyCfg(ti) && ti.sig.hasSelfReceiver() && ti.sig.cleanFnName() == rawMethod
                                    } == true
                                }?.second
                        } else {
                            null
                        }
                    val recvOwnerSimple = recvCleanTy?.headKotlinTypePath()?.simpleKotlinTypeName()?.takeIf(String::isNotEmpty)
                    val needsConditionalIterAdapter =
                        recvOwnerSimple != null &&
                            recvTrimmed != "this" &&
                            recvOwnerSimple !in emitter.activeTypeParamNames &&
                            method !in emitter.inspector.instanceMethodsByType[recvOwnerSimple].orEmpty() &&
                            emitter.scopedAbiKeysForRenderedType(recvOwnerSimple).none { "$it.$method" in emitter.headerContext.crateInstanceMethodKeys } &&
                            "$recvOwnerSimple.$method" !in emitter.headerContext.crateCompanionExtensionSubpackages &&
                            emitter.resolveConditionalTraitAdapterMethod(recvOwnerSimple, "Iterator") == "asIterator" &&
                            emitter.lookupDeclaredTraitAst("Iterator")?.items?.any { ti ->
                                ti is TraitItem.Fn &&
                                    !traitItemHasDocOnlyCfg(ti) &&
                                    ti.sig.hasSelfReceiver() &&
                                    ti.default != null &&
                                    ti.sig.cleanFnName() == rawMethod
                            } == true
                    val specializedWrapperIterAdapterCall: String? =
                        run {
                            val effectiveRecvTy =
                                if (recvTrimmed == "this" && emitter.currentStandaloneImplSelfSynType != null) {
                                    selfTypeName?.removeSuffix("?")?.trim()
                                } else {
                                    inferredRecvTy?.removeSuffix("?")?.trim()
                                }
                            val parsedRecv = effectiveRecvTy?.asKotlinRenderedType()
                            val wrapperSimple = parsedRecv?.simpleName
                            val wrapperStruct =
                                wrapperSimple?.let { emitter.file.findStructByKotlinName(it) }
                            val wrapperTps = wrapperStruct?.generics?.kotlinTypeParamNames().orEmpty()
                            val namedFields =
                                (wrapperStruct?.fields as? Fields.Named)
                                    ?.fields
                                    ?.named
                                    ?.toList()
                                    .orEmpty()
                            if (wrapperSimple != null &&
                                wrapperStruct != null &&
                                wrapperTps.isNotEmpty() &&
                                parsedRecv.typeArgs.size == wrapperTps.size &&
                                namedFields.isNotEmpty()
                            ) {
                                val matchingImpl =
                                    emitter.file.items.firstOrNull { itItem ->
                                        itItem is Item.Impl &&
                                            !itemHasDocOnlyCfg(itItem) &&
                                            itItem.traitPath != null &&
                                            emitter.extractDirectOwnerTypeName(itItem.selfType, itItem.generics) == wrapperSimple &&
                                            declaresExtraNonImplicitImplTraitBounds(
                                                itItem,
                                                wrapperStruct.generics,
                                                emitter::isImplicitStdlibSupertraitPath,
                                            ) &&
                                            itItem.items.any { m ->
                                                m is ImplItem.Fn &&
                                                    !implItemHasDocOnlyCfg(m) &&
                                                    m.sig.hasSelfReceiver() &&
                                                    m.sig.cleanFnName() == rawMethod
                                            }
                                    } as? Item.Impl
                                if (matchingImpl != null) {
                                    val candidateAdapters =
                                        wrapperTps.indices.mapNotNull { tpIdx ->
                                            val wrapperTp = wrapperTps[tpIdx]
                                            val innerArg = parsedRecv.typeArgs[tpIdx].trim()
                                            val innerSimple = innerArg.headKotlinTypePath().simpleKotlinTypeName()
                                            if (innerSimple.isEmpty() || innerSimple in emitter.activeTypeParamNames) return@mapNotNull null
                                            val innerParsed = innerArg.asKotlinRenderedType()
                                            val innerHasPrimitiveTypeArg =
                                                innerParsed?.typeArgs.orEmpty().any { ta ->
                                                    val cleanTa = ta.trim().removeSuffix("?")
                                                    emitter.resolveNumericKind(cleanTa) != null || cleanTa in setOf("Boolean", "Char")
                                                }
                                            if (innerHasPrimitiveTypeArg) return@mapNotNull null
                                            val tpBounds =
                                                emitter
                                                    .collectBoundsForNamedGenericParam(matchingImpl.generics, wrapperTp)
                                                    .filterIsInstance<TypeParamBound.Trait>()
                                                    .filter { it.maybe == null }
                                                    .mapNotNull { it.path.lastKotlinTypeName() }
                                            val adapterMethod =
                                                when {
                                                    "DoubleEndedIterator" in tpBounds ->
                                                        emitter.resolveConditionalTraitAdapterMethod(innerSimple, "DoubleEndedIterator")
                                                    "Iterator" in tpBounds ->
                                                        emitter.resolveConditionalTraitAdapterMethod(innerSimple, "Iterator")
                                                    else -> null
                                                } ?: return@mapNotNull null
                                            Triple(wrapperTp, adapterMethod, innerSimple)
                                        }
                                    val chosen = candidateAdapters.singleOrNull()
                                    if (chosen != null) {
                                        val (wrapperTp, adapterMethod, _) = chosen
                                        val fieldKinds =
                                            namedFields.map { f ->
                                                val fKt = rustFieldIdentToKotlin(f.ident.toString())
                                                val uTy = unwrapSynType(f.ty)
                                                val directTp = singleUnqualifiedPathIdent(uTy)?.let(::rustTypeIdentToKotlin)
                                                if (directTp == wrapperTp) {
                                                    Triple(fKt, "", "")
                                                } else {
                                                    val pSeg = (uTy as? SynType.Path)?.path?.segments?.last()
                                                    val wrapSimple = pSeg?.cleanIdent()?.let(::rustTypeIdentToKotlin)
                                                    val wrapArg =
                                                        (pSeg?.arguments as? PathArguments.AngleBracketed)
                                                            ?.args
                                                            ?.toList()
                                                            ?.filterIsInstance<GenericArgument.TypeArg>()
                                                            ?.singleOrNull()
                                                            ?.type
                                                            ?.let(::unwrapSynType)
                                                            ?.let(::singleUnqualifiedPathIdent)
                                                            ?.let(::rustTypeIdentToKotlin)
                                                    val wrapInnerField =
                                                        if (wrapSimple != null && wrapArg == wrapperTp) {
                                                            emitter.resolveSingleNullableWrapperField(wrapSimple)
                                                        } else {
                                                            null
                                                        }
                                                    if (wrapSimple != null && wrapInnerField != null) {
                                                        Triple(fKt, wrapSimple, wrapInnerField)
                                                    } else {
                                                        Triple(fKt, null, null)
                                                    }
                                                }
                                            }
                                        val adaptedFields = fieldKinds.filter { it.second != null }
                                        if (adaptedFields.size == 1) {
                                            val isThisRecv = recvTrimmed == "this"
                                            val recvBinding = if (isThisRecv) "this" else "recv${emitter.closureLabelCounter++}"
                                            val tmpName = "adapted${emitter.closureLabelCounter++}"
                                            val ctorArgs =
                                                fieldKinds.joinToString(", ") { (fKt, wrapSimple, wrapField) ->
                                                    when {
                                                        wrapSimple == null -> "$recvBinding.$fKt"
                                                        wrapSimple.isEmpty() -> "$recvBinding.$fKt.$adapterMethod()"
                                                        else -> "$wrapSimple($recvBinding.$fKt.$wrapField?.$adapterMethod())"
                                                    }
                                                }
                                            val writebacks =
                                                fieldKinds.mapNotNull { (fKt, wrapSimple, wrapField) ->
                                                    when {
                                                        wrapSimple == null -> "$recvBinding.$fKt = $tmpName.$fKt"
                                                        wrapSimple.isEmpty() -> null
                                                        else -> "$recvBinding.$fKt.$wrapField = $tmpName.$fKt.$wrapField?.value"
                                                    }
                                                }
                                            if (isThisRecv && writebacks.isEmpty()) {
                                                "$wrapperSimple($ctorArgs).$method$effectiveTypeArgs($args)"
                                            } else {
                                                val recvPrefix = if (isThisRecv) "" else "val $recvBinding = $receiver; "
                                                val wbStr = writebacks.joinToString("; ")
                                                if (wbStr.isEmpty()) {
                                                    "run { ${recvPrefix}val $tmpName = $wrapperSimple($ctorArgs); $tmpName.$method$effectiveTypeArgs($args) }"
                                                } else {
                                                    "run { ${recvPrefix}val $tmpName = $wrapperSimple($ctorArgs); try { $tmpName.$method$effectiveTypeArgs($args) } finally { $wbStr } }"
                                                }
                                            }
                                        } else {
                                            null
                                        }
                                    } else {
                                        null
                                    }
                                } else {
                                    null
                                }
                            } else if (args.isEmpty() && effectiveTypeArgs.isEmpty()) {
                                emitter.tryRenderNullableWrapperTraitAdapterCall(
                                    effectiveRecvTy = effectiveRecvTy,
                                    recvAtom = recvAtom,
                                    rawMethod = rawMethod,
                                    method = method,
                                )
                            } else {
                                null
                            }
                        }
                    val renderedCall =
                        if (isLocalGenericExtOnSelf) {
                            emitter.currentTraitDefaultMethodNeedsUncheckedCastSuppress = true
                            "(this as ${emitter.currentTraitSelfTypeParam}).$method$effectiveTypeArgs($args)"
                        } else if (extraSelfBoundTarget != null) {
                            emitter.currentTraitDefaultMethodNeedsUncheckedCastSuppress = true
                            "(this as $extraSelfBoundTarget).$method$effectiveTypeArgs($args)"
                        } else if (extraAssocBoundTarget != null) {
                            emitter.currentTraitDefaultMethodNeedsUncheckedCastSuppress = true
                            "($receiver as $extraAssocBoundTarget).$method$effectiveTypeArgs($args)"
                        } else if (specializedWrapperIterAdapterCall != null) {
                            specializedWrapperIterAdapterCall
                        } else if (needsConditionalIterAdapter) {
                            if (emitter.inWrappingMethodChain && '\n' !in args) {
                                formatWrappingChainedCall(receiver, indent, "asIterator()\n$indent    .$method$effectiveTypeArgs($args)")
                            } else {
                                val recvAtom = if (emitter.isAtomicPostfixReceiver(expr.receiver, receiver)) receiver else "($receiver)"
                                "$recvAtom.asIterator().$method$effectiveTypeArgs($args)"
                            }
                        } else if (emitter.inTraitDefaultMethodBody &&
                            emitter.currentTraitSelfTypeParam != null &&
                            recvTrimmed != "this" &&
                            rawMethod in emitter.currentTraitMethodRawNames &&
                            enclTrait != null &&
                            enclName != null &&
                            emitter.isStarProjectableSelfBoundTrait(enclName, enclTrait) &&
                            recvCleanTy == emitter.currentTraitSelfTypeParam
                        ) {
                            val starArity =
                                1 +
                                    enclTrait.generics.params
                                        .toList()
                                        .count { it is GenericParam.TypeParam } + emitter.currentTraitAssocParamNames.size
                            "($receiver as $enclName<${List(starArity) { "*" }.joinToString(", ")}>).$method$effectiveTypeArgs($args)"
                        } else {
                            if (method in TranslationSession.returnDispatchedTraits.extensionMethodKotlinNames()) {
                                val recvOwnerSimple =
                                    (if (recvTrimmed == "this") selfTypeName else recvCleanTy)
                                        ?.removeSuffix("?")
                                        ?.trim()
                                        ?.simpleKotlinTypeName()
                                emitter.calledReturnDispatchedReceivers.getOrPut(method) { linkedSetOf() } += (recvOwnerSimple ?: "*")
                            }
                            if (effectiveTypeArgs.isEmpty() && method in TRACKED_METHOD_CALL_CORE_EXTS) {
                                val rawBaseOwner =
                                    (if (recvTrimmed == "this") selfTypeName else recvCleanTy)
                                        ?.removeSuffix("?")
                                        ?.trim()
                                val ownerRaw =
                                    if (rawBaseOwner != null && (recvTrimmed.endsWith(".deref()") || recvTrimmed.endsWith(".derefMut()"))) {
                                        emitter.resolveDirectDerefTarget(rawBaseOwner)?.removeSuffix("?")?.trim() ?: rawBaseOwner
                                    } else {
                                        rawBaseOwner
                                    }
                                recordTrackedCoreExtMethodCall(emitter, method, args, ownerRaw)
                            }
                            if (emitter.inWrappingMethodChain && '\n' !in args) {
                                formatWrappingChainedCall(receiver, indent, "$method$effectiveTypeArgs($args)")
                            } else if (!emitter.inWrappingMethodChain &&
                                emitter.headerContext.isBatchCrateOutput &&
                                '\n' in args &&
                                allMethodArgs.size == 1 &&
                                !args.trimStart().startsWith("{")
                            ) {
                                "$receiver.$method$effectiveTypeArgs(\n$indent    ${args.replace("\n", "\n    ")},\n$indent)"
                            } else if ('\n' in receiver && args.isEmpty() && effectiveTypeArgs.isEmpty()) {
                                formatMultilineReceiverChainedCall(receiver, indent, method)
                            } else {
                                "$receiver.$method$effectiveTypeArgs($args)"
                            }
                        }
                    if (nullableOptionTryFoldInner != null && emitter.currentDirectStmtExpr !== expr) {
                        "$renderedCall.let { if (it is Option.Some) it.value else null }"
                    } else {
                        renderedCall
                    }
                }
            }
        }
    val finalMethodCall = if (method == "zip") "($callRendered)" else callRendered
    return emitter.wrapCallWithSubsliceStmts(finalMethodCall, methodSubslicePre, methodSubslicePost, usedMethodCallFrameVar)
}

private fun KotlinJ2KEmitter.resolveCollidingNullableStandaloneTraitMethod(
    recvNonNullRenderedType: String,
    rawMethod: String,
): String? {
    val recvNonNullHead =
        recvNonNullRenderedType
            .trim()
            .removeSuffix("?")
            .trim()
            .headKotlinTypePath()
    if (recvNonNullHead.isEmpty() || recvNonNullHead in inspector.attachableTypeNames) return null
    val ktMethod = rustMethodIdentToKotlin(rawMethod)
    var seenNonNull = false
    for (item in file.items) {
        val impl = item as? Item.Impl ?: continue
        val traitPath = impl.traitPath?.path ?: continue
        val hasMatchingFn =
            impl.items.any { implItem ->
                implItem is ImplItem.Fn &&
                    implItem.sig.hasSelfReceiver() &&
                    rustMethodIdentToKotlin(
                        implItem.sig.ident
                            .toString()
                            .removePrefix("r#"),
                    ) == ktMethod
            }
        if (!hasMatchingFn) continue
        val renderedSelf = renderImplSelfTypeForInspection(impl).trim()
        if (renderedSelf.removeSuffix("?").trim().headKotlinTypePath() != recvNonNullHead) continue
        if (!renderedSelf.endsWith("?")) {
            seenNonNull = true
        } else if (seenNonNull) {
            return disambiguateReceiverTraitImplFnName(traitPath, ktMethod, impl.selfType, renderedSelf)
        }
    }
    return null
}

private fun formatMultilineReceiverChainedCall(
    receiver: String,
    indent: String,
    method: String,
): String {
    val chainIndent = "$indent    "
    val nlIdx = receiver.indexOf('\n')
    val firstLine = if (nlIdx >= 0) receiver.substring(0, nlIdx) else receiver
    val dotIdx = firstLine.indexOf('.')
    val parenIdx = firstLine.indexOf('(')
    if (dotIdx > 0 && parenIdx > dotIdx) {
        val headIdent = firstLine.substring(0, dotIdx)
        if (headIdent.all { it.isLetterOrDigit() || it == '_' }) {
            val afterHead = receiver.substring(dotIdx)
            val reindentedRest = afterHead.replace("\n", "\n    ")
            return "$headIdent\n$chainIndent$reindentedRest\n$chainIndent.$method()"
        }
    }
    return "$receiver\n$chainIndent.$method()"
}

private fun formatWrappingChainedCall(
    receiver: String,
    indent: String,
    callSuffix: String,
): String {
    val chainIndent = "$indent    "
    if ('\n' !in receiver) {
        val dotIdx = receiver.indexOf('.')
        val parenIdx = receiver.indexOf('(')
        if (dotIdx > 0 && parenIdx > dotIdx) {
            val headIdent = receiver.substring(0, dotIdx)
            if (headIdent.all { it.isLetterOrDigit() || it == '_' }) {
                val afterHead = receiver.substring(dotIdx)
                return "$headIdent\n$chainIndent$afterHead\n$chainIndent.$callSuffix"
            }
        }
    }
    return "$receiver\n$chainIndent.$callSuffix"
}

private fun KotlinJ2KEmitter.resolveCollidingSameFileGenericExtMethod(
    recvRenderedType: String,
    rawMethod: String,
): String? {
    val cleanRecv = recvRenderedType.trim().removeSuffix("?").trim()
    val parsedRecv = cleanRecv.asKotlinRenderedType() ?: return null
    if (parsedRecv.typeArgs.isEmpty()) return null
    val recvHead = parsedRecv.headPath
    if (recvHead.isEmpty() || recvHead in inspector.attachableTypeNames) return null
    val ktMethod = rustMethodIdentToKotlin(rawMethod)
    var seenForHead = 0
    for (item in file.items) {
        val impl = item as? Item.Impl ?: continue
        if (itemHasDocOnlyCfg(impl)) continue
        val traitPath = impl.traitPath?.path ?: continue
        val hasMatchingFn =
            impl.items.any { implItem ->
                implItem is ImplItem.Fn &&
                    !implItemHasDocOnlyCfg(implItem) &&
                    implItem.sig.hasSelfReceiver() &&
                    rustMethodIdentToKotlin(implItem.sig.cleanFnName()) == ktMethod
            }
        if (!hasMatchingFn) continue
        val renderedSelf = renderImplSelfTypeForInspection(impl).trim()
        if (renderedSelf.endsWith("?")) continue
        val selfHead = renderedSelf.headKotlinTypePath()
        if (selfHead != recvHead) continue
        if (renderedSelf == cleanRecv) {
            return if (seenForHead > 0) {
                disambiguateReceiverTraitImplFnName(traitPath, ktMethod, impl.selfType, renderedSelf)
            } else {
                null
            }
        }
        seenForHead++
    }
    return null
}

internal fun KotlinJ2KEmitter.hasCrossFileDirectReceiverMethod(
    ownerSimple: String,
    methodKt: String,
    rawMethod: String,
    valueArity: Int = -1,
): Boolean {
    if (rawMethod == "hash" && valueArity == 0 && ownerSimple in headerContext.crateDerefTargetSpecs) {
        return false
    }
    val recvKeys = (scopedAbiKeysForRenderedType(ownerSimple) + ownerSimple).distinct()
    if (recvKeys.any { "$it.$methodKt" in headerContext.crateInstanceMethodKeys }) {
        return true
    }
    val traitNames =
        (
            recvKeys.flatMap { headerContext.crateOwnerImplementedTraits[it].orEmpty() } +
                recvKeys.flatMap { headerContext.crateCrossFileTraitImpls[it].orEmpty() }.map { it.traitSimpleName } +
                headerContext.crateCrossFileTraitImpls.values
                    .flatten()
                    .filter { it.ownerSimpleName == ownerSimple }
                    .map { it.traitSimpleName }
        ).distinct()
    if (traitNames.isEmpty()) return false
    val visited = hashSetOf<String>()
    val queue = ArrayDeque(traitNames.map { it to (null as Path?) })
    while (queue.isNotEmpty()) {
        val (trName, trPath) = queue.removeFirst()
        if (!visited.add(trName)) continue
        val decl = lookupDeclaredTraitAst(trName, trPath) ?: continue
        if (decl.items.any { tItem -> tItem is TraitItem.Fn && tItem.sig.cleanFnName() == rawMethod && tItem.sig.hasSelfReceiver() }) {
            return true
        }
        for (sup in decl.supertraits.toList()) {
            val supPath = (sup as? TypeParamBound.Trait)?.path ?: continue
            val supName = supPath.lastKotlinTypeName() ?: continue
            queue.addLast(supName to supPath)
        }
    }
    return false
}

internal fun KotlinJ2KEmitter.dependencyNominalTypePath(renderedType: String): String? {
    val head = renderedType.headKotlinTypePath()
    if (head != renderedType.trim() || head.isEmpty()) return null
    if ('.' in head) return head
    val bindingPath = scopeBuilder.resolveModuleBinding(head)?.takeUnless { it.isModuleImport }?.importedPath
    val importPackage = importedSimpleNameToPkg[head]
    if (importPackage != null) return "$importPackage.${bindingPath?.substringAfterLast('.') ?: head}"
    if (bindingPath != null) return bindingPath
    if (head in inspector.declaredTypeNames || head in activeTypeParamNames) return null
    return extraTypePathImports
        .asSequence()
        .map { it.removePrefix("import ").trim() }
        .filter { it.substringAfterLast('.') == head }
        .distinct()
        .singleOrNull()
}

private fun KotlinJ2KEmitter.tryResolveRustPathDependencyFromIntoCall(
    sourceExpr: Expr,
    expectedType: String,
    receiver: String,
    selfTypeName: String?,
): String? {
    val target = dependencyNominalTypePath(expectedType) ?: return null
    val (namespace, provider) = lookupRustPathDependencyAbi(target) ?: return null
    if (provider.nominalCompanionFromPairs.isEmpty()) return null

    val sourceType = currentTypedLocals[receiver] ?: inferExprRenderedType(sourceExpr, selfTypeName)
    val source =
        sourceType?.let(::dependencyNominalTypePath) ?: run {
            val path = unwrapParenOrGroupExpr(sourceExpr).unqualifiedPath() ?: return null
            val parts = path.segments.toList()
            if (parts.size < 2 || parts.any { it.arguments !is PathArguments.None }) return null
            val ownerParts = parts.dropLast(1).map { it.cleanIdent() }
            val owner =
                if (ownerParts.size == 1) {
                    dependencyNominalTypePath(rustTypeIdentToKotlin(ownerParts.single()))
                } else {
                    resolveCrossModulePathTarget(ownerParts, inTypePosition = true)?.takeIf { it.second.isEmpty() }?.first
                        ?: resolveKotlinImportPath(ownerParts, forceTypeLeaf = true)
                } ?: return null
            if (!owner.startsWith("$namespace.")) return null
            val variant = rustTypeIdentToKotlin(parts.last().cleanIdent())
            val variantOwner = provider.declaredUnitVariantOwners["${owner.removePrefix("$namespace.")}.$variant"] ?: return null
            "$namespace.$variantOwner"
        }
    if (!source.startsWith("$namespace.")) return null
    val pair = target.removePrefix("$namespace.") to source.removePrefix("$namespace.")
    if (pair !in provider.nominalCompanionFromPairs) return null
    val targetOwner = bindOrQualifyResolvedCrossSymbol(target)
    registerCompanionExtensionImportIfNeeded("$targetOwner.from", overloadable = true)
    return "$targetOwner.from($receiver)"
}

private fun matchStandaloneFromTypePattern(
    pattern: String,
    concrete: String,
    typeVars: Set<String>,
    bindings: MutableMap<String, String>,
    qualifyHead: (String) -> String = { it },
): Int? {
    val pTrim = pattern.trim()
    val cTrim = concrete.trim()
    val pNullable = pTrim.endsWith("?")
    val cNullable = cTrim.endsWith("?")
    if (pTrim !in typeVars && pNullable != cNullable) return null
    val pClean = if (pNullable && pTrim !in typeVars) pTrim.dropLast(1).trim() else pTrim
    val cClean = if (cNullable && pTrim !in typeVars) cTrim.dropLast(1).trim() else cTrim
    if (pClean in typeVars) {
        val existing = bindings[pClean]
        if (existing != null && existing != cClean) return null
        bindings[pClean] = cClean
        return 0
    }
    val pHasArgs = pClean.endsWith(">") && '<' in pClean
    val cHasArgs = cClean.endsWith(">") && '<' in cClean
    val pHead = pClean.headKotlinTypePath()
    val cHead = cClean.headKotlinTypePath()
    if (pHead.simpleKotlinTypeName() != cHead.simpleKotlinTypeName()) return null
    val pQual = qualifyHead(pHead)
    val cQual = qualifyHead(cHead)
    if ('.' in pQual && '.' in cQual && pQual != cQual) return null
    val pArgs =
        if (pHasArgs) {
            KotlinTokenWalker.splitTopLevelCommaList(pClean.substringAfter('<').dropLast(1)).map { it.trim() }
        } else {
            emptyList()
        }
    val cArgs =
        if (cHasArgs) {
            KotlinTokenWalker.splitTopLevelCommaList(cClean.substringAfter('<').dropLast(1)).map { it.trim() }
        } else {
            emptyList()
        }
    if (pArgs.size != cArgs.size) return null
    var score = if (pQual == cQual && '.' in pQual) 2 else 1
    for (i in pArgs.indices) {
        val subScore = matchStandaloneFromTypePattern(pArgs[i], cArgs[i], typeVars, bindings, qualifyHead) ?: return null
        score += subScore
    }
    return score
}

/**
 * The Kotlin for `value.into()` where the value's type and the target type are both known: the value itself when
 * they are the same type, a numeric conversion, or the target's `from` where the crate has that `From`. Null when
 * no conversion between the two is known.
 */
internal fun KotlinJ2KEmitter.renderKnownIntoConversion(
    recvRendered: String,
    targetTy: String,
    receiver: String,
    recvAtom: String,
): String? {
    val recvSimple = recvRendered.simpleKotlinTypeName().takeIf { it.isNotEmpty() } ?: return null
    val targetSimple = targetTy.simpleKotlinTypeName().takeIf { it.isNotEmpty() } ?: return null
    fun qualifyTypeHead(ty: String): String {
        val head = ty.headKotlinTypePath()
        if ('.' in head) return head
        if (head in inspector.declaredTypeNames) {
            return headerContext.packageName?.let { "$it.$head" } ?: head
        }
        val importedPkg = importedSimpleNameToPkg[head] ?: return head
        return "$importedPkg.$head"
    }
    val qualifiedRecvHead = qualifyTypeHead(recvRendered)
    val qualifiedTargetHead = qualifyTypeHead(targetTy)
    val rangeConvNames = setOf("Range", "RangeInclusive", "RangeFrom", "RangeToInclusive")
    fun resolveFromOwner(): String {
        val targetHead = targetTy.headKotlinTypePath()
        val targetPkg = targetHead.substringBeforeLast('.', "")
        return if ('.' in targetHead &&
            (targetSimple in inspector.declaredTypeNames || importedSimpleNameToPkg[targetSimple] != targetPkg)
        ) {
            targetHead
        } else {
            targetSimple
        }
    }
    when {
        // A `Box<[T]>` made of a lent slice is a copy of it. Kotlin has both as a list.
        targetSimple == "List" && recvSimple in setOf("List", "MutableList") -> return "$recvAtom.toList()"
        recvRendered == targetTy && qualifiedRecvHead == qualifiedTargetHead ->
            return receiver
        recvSimple == targetSimple && recvSimple in rangeConvNames && qualifiedRecvHead != qualifiedTargetHead -> {
            val fnName = "from${recvSimple}T"
            CoreIntrinsicLowering.registerCoreImport(this, "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.range.$fnName")
            return "$fnName($recvAtom)"
        }
        recvSimple == "CString" && targetSimple == "CStr" ->
            return "$recvAtom.asCStr()"
        recvSimple == "RustChar" && targetSimple == "UInt" ->
            return "$recvAtom.value"
        recvSimple == "Boolean" && resolveNumericKind(targetSimple)?.isIntegerNumericKind() == true -> {
            val integer = numericKindToPureTypeName(requireNotNull(resolveNumericKind(targetSimple)))
            val one = convertNumericReceiver("1", integer, NumericKind.I32)
            return "(if ($receiver) $one else ${convertNumericReceiver("0", integer, NumericKind.I32)})"
        }
        resolveNumericKind(recvSimple) != null && resolveNumericKind(targetSimple) != null ->
            return convertNumericReceiver(recvAtom, targetSimple, resolveNumericKind(recvSimple))
        else -> {
            tryResolveStandaloneFromIntoCall(recvRendered, targetTy, recvAtom)?.let { return it }
            val matchesBorrowedBuf = targetSimple == "BorrowedBuf" && recvSimple in setOf("MutableList", "BorrowedCursor")

            fun hasFrom(source: String): Boolean =
                hasMatchingFromImplInFile(targetSimple, source) || (targetSimple to source) in headerContext.crateFromImplPairs
            if (recvSimple in PRIMITIVE_ARRAY_TYPES && !hasFrom(recvSimple)) {
                // A conversion from any `[T; N]` or `[T]` takes a list: the array is lent to it as one.
                if (hasFrom("List")) return "${resolveFromOwner()}.from($recvAtom.asList())"
                if (hasFrom("MutableList")) renderLiveArrayView(recvAtom, recvSimple)?.let { return "${resolveFromOwner()}.from($it)" }
            }
            if (hasFrom(recvSimple) || matchesBorrowedBuf) {
                return "${resolveFromOwner()}.from($recvAtom)"
            }
            externalCrateFromFunction(recvRendered, recvSimple, listOf(targetSimple, qualifiedTargetHead))?.let {
                return "${resolveFromOwner()}.$it($recvAtom)"
            }
            val listElemTy =
                when {
                    recvRendered.startsWith("MutableList<") && recvRendered.endsWith(">") ->
                        recvRendered.removePrefix("MutableList<").dropLast(1).trim()
                    recvRendered.startsWith("List<") && recvRendered.endsWith(">") ->
                        recvRendered.removePrefix("List<").dropLast(1).trim()
                    else -> null
                }
            val primArr = PrimitiveArrayTypeCatalog.arrayTypeForElem(listElemTy)
            val toArrMethod = primArr?.let(PrimitiveArrayTypeCatalog::toArrayMethodName)
            if (primArr != null &&
                toArrMethod != null &&
                (
                    hasMatchingFromImplInFile(targetSimple, primArr) ||
                        (targetSimple to primArr) in headerContext.crateFromImplPairs
                )
            ) {
                return "${resolveFromOwner()}.from($recvAtom.$toArrMethod())"
            }
        }
    }
    return null
}

/**
 * The name of the function of another crate's type that is its `From` for a value of [recvRendered], or null when
 * that crate has none. A `From` impl whose `from` would collide with an inherent `from` of the same parameter is
 * written `from<Type>` in its own crate (`fromUByteSlice` for `From<&[u8]>`); that function is the conversion and
 * the inherent one is not, so it is looked for first.
 */
private fun KotlinJ2KEmitter.externalCrateFromFunction(
    recvRendered: String,
    recvSimple: String,
    targetOwners: List<String>,
): String? {
    val table = headerContext.externalCrateFnParamSimpleTypes

    fun takesReceiver(key: String): Boolean =
        table[key]?.singleOrNull()?.let { it == recvSimple || it.removeSuffix("?").trim() == recvRendered } == true
    val sliceElement =
        recvRendered
            .asKotlinRenderedType()
            ?.singleArgOf("List", "MutableList")
            ?.trim()
            ?.takeIf { element -> element.all { it.isLetterOrDigit() || it == '_' } }
    val renamed = sliceElement?.let { "from${it}Slice" }
    if (renamed != null && targetOwners.any { owner -> takesReceiver("$owner.$renamed#1") }) return renamed
    return "from".takeIf { targetOwners.any { owner -> takesReceiver("$owner.from#1") } }
}

internal fun KotlinJ2KEmitter.tryResolveStandaloneFromIntoCall(
    recvRendered: String,
    targetTy: String,
    recvAtom: String,
): String? {
    // Every one of them: two modules may each have a `From` for `usize`, and the types tell which is meant.
    val candidates = CrateFnAstRegistry.lookupScopedStandaloneFromFns(headerContext.crateFnAstRegistryKey)
    if (candidates.isEmpty()) return null
    fun qualifyHead(head: String): String {
        if ('.' in head) return head
        if (head in inspector.declaredTypeNames) {
            return headerContext.packageName?.let { "$it.$head" } ?: head
        }
        val importedPkg = importedSimpleNameToPkg[head] ?: return head
        return "$importedPkg.$head"
    }
    val matches = mutableListOf<Triple<Int, String, CrateStandaloneTraitFnSpec>>()
    for ((fnName, spec) in candidates) {
        val paramSyn =
            (
                spec.sig.inputs
                    .toList()
                    .singleOrNull() as? FnArg.Typed
            )?.patType?.ty ?: continue
        val typeVars =
            (
                spec.implGenerics.params.toList() +
                    spec.sig.generics.params
                        .toList()
            ).filterIsInstance<GenericParam.TypeParam>()
                .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                .toSet()
        val paramPattern = renderType(paramSyn, selfTypeName = null).trim()
        val retPattern = renderType(spec.implSelfType, selfTypeName = null).trim()
        val bindings = linkedMapOf<String, String>()
        val pScore = matchStandaloneFromTypePattern(paramPattern, recvRendered, typeVars, bindings, ::qualifyHead) ?: continue
        val rScore = matchStandaloneFromTypePattern(retPattern, targetTy, typeVars, bindings, ::qualifyHead) ?: continue
        if (paramPattern in typeVars) {
            val boundAsAsRef =
                (
                    spec.implGenerics.params.toList() +
                        spec.sig.generics.params
                            .toList()
                ).filterIsInstance<GenericParam.TypeParam>()
                    .any { tp ->
                        rustTypeIdentToKotlin(tp.ident.cleanIdent()) == paramPattern &&
                            tp.bounds.toList().any { b ->
                                (b as? TypeParamBound.Trait)?.path?.lastIdentText() == "AsRef"
                            }
                    }
            if (boundAsAsRef && recvRendered.simpleKotlinTypeName() == targetTy.simpleKotlinTypeName()) {
                val recvOwner = recvRendered.simpleKotlinTypeName()
                val ownerTraits =
                    scopedAbiKeysForRenderedType(recvOwner).flatMap { headerContext.crateOwnerImplementedTraits[it].orEmpty() } +
                        headerContext.crateOwnerImplementedTraits[recvOwner].orEmpty()
                if ("AsRef" !in ownerTraits) continue
            }
        }
        matches += Triple(pScore + rScore, fnName, spec)
    }
    if (matches.isEmpty()) return null
    val bestScore = matches.maxOf { it.first }
    val winners = matches.filter { it.first == bestScore }
    val (_, registryName, bestSpec) = winners.singleOrNull() ?: return null
    val fnName = standaloneFromOverloadName(registryName, bestSpec, candidates, ::standaloneFromInputSignature)
    val namespace = currentNamespacePrefix()
    val targetPkg = namespace?.let { if (bestSpec.sourceSubpkg.isEmpty()) it else "$it.${bestSpec.sourceSubpkg}" }
    val builtin = renderType(bestSpec.implSelfType, selfTypeName = null).trim().removePrefix("kotlin.")
    if (builtin in COMPANION_CAPABLE_VALUE_TYPES) {
        // The implementation is written as `Int.Companion.from`, which each module that calls it imports.
        if (targetPkg != null && targetPkg != headerContext.packageName) {
            overloadableExtensionImports += "import $targetPkg.from"
            extraTypePathImports += "import $targetPkg.from"
        }
        return "$builtin.from($recvAtom)"
    }
    val call = targetPkg?.let { bindOrQualifyResolvedCrossSymbol("$it.$fnName") } ?: fnName
    return "$call($recvAtom)"
}

private fun KotlinJ2KEmitter.standaloneFromInputSignature(spec: CrateStandaloneTraitFnSpec): String? =
    spec.sig.typedParamSynTypeAt(0)?.let { eraseTypeForSignatureKey(renderType(it, selfTypeName = null)) }

private fun KotlinJ2KEmitter.standaloneFromOverloadName(
    registryName: String,
    selected: CrateStandaloneTraitFnSpec,
    candidates: List<Pair<String, CrateStandaloneTraitFnSpec>>,
    inputSignature: (CrateStandaloneTraitFnSpec) -> String?,
): String {
    val overloadName = "from${describeSynTypeForDisambiguation(selected.implSelfType)}"
    if (registryName == overloadName) return overloadName
    // The scanner indexes overloads separately even when the emitted Kotlin names coincide.
    val erasedInput = inputSignature(selected)
    val collides =
        candidates.any { (name, spec) ->
            name == overloadName && spec.sourceSubpkg == selected.sourceSubpkg && inputSignature(spec) == erasedInput
        }
    return if (collides) registryName else overloadName
}

internal fun KotlinJ2KEmitter.tryResolvePathDependencyStandaloneFromCall(sourceType: String, targetType: String, payload: String): String? {
    val source = dependencyNominalTypePath(sourceType) ?: return null
    val target = dependencyNominalTypePath(targetType) ?: return null
    val providers = listOfNotNull(lookupRustPathDependencyAbi(source), lookupRustPathDependencyAbi(target)).distinctBy { it.first }
    val matches =
        buildList {
            for ((namespace, provider) in providers) {
                val candidates = CrateFnAstRegistry.lookupScopedStandaloneFromFns(provider.registryKey)
                for ((registryName, spec) in candidates) {
                    val (sourcePath, targetPath) = spec.nominalFromEndpoints ?: continue
                    if (resolveRustPathDependencyNominalType(namespace, sourcePath) != source ||
                        resolveRustPathDependencyNominalType(namespace, targetPath) != target
                    ) {
                        continue
                    }
                    val fnName =
                        standaloneFromOverloadName(registryName, spec, candidates) { overload ->
                            overload.nominalFromEndpoints?.first?.let { resolveRustPathDependencyNominalType(namespace, it) }
                                ?: standaloneFromInputSignature(overload)
                        }
                    val pkg = if (spec.sourceSubpkg.isEmpty()) namespace else "$namespace.${spec.sourceSubpkg}"
                    add("$pkg.$fnName")
                }
            }
        }
    val call = matches.singleOrNull()?.let(::bindOrQualifyResolvedCrossSymbol) ?: return null
    return "$call($payload)"
}

private fun KotlinJ2KEmitter.ownerImplementsTraitDeclaringMethod(
    ownerSimple: String,
    rawMethod: String,
): Boolean {
    if (ownerSimple.isEmpty()) return false
    val resolvedSimple = resolveTypeAliasOwnerName(ownerSimple)
    val implTraitsToCheck = linkedSetOf<Pair<String, Path?>>()
    for (implItem in sameFileNestedItems(file.items).filterIsInstance<Item.Impl>()) {
        if (!itemHasDocOnlyCfg(implItem) &&
            implItem.traitPath != null &&
            extractDirectOwnerTypeName(implItem.selfType, implItem.generics).let { it == ownerSimple || it == resolvedSimple }
        ) {
            implItem.traitPath!!.path.lastKotlinTypeName()?.let { trKt ->
                implTraitsToCheck += trKt to (implItem.traitPath!!.path as Path?)
            }
        }
    }
    for (scopedKey in (scopedAbiKeysForRenderedType(ownerSimple) + listOfNotNull(ownerSimple, resolvedSimple.takeIf { it.isNotEmpty() })).distinct()) {
        for (trKt in headerContext.crateOwnerImplementedTraits[scopedKey].orEmpty()) {
            implTraitsToCheck += trKt to null
        }
    }
    val visitedTraits = hashSetOf<String>()
    val queue = ArrayDeque(implTraitsToCheck.toList())
    while (queue.isNotEmpty()) {
        val (curTr, curPath) = queue.removeFirst()
        if (!visitedTraits.add(curTr)) continue
        val ktMethod = rustMethodIdentToKotlin(rawMethod)
        if ("$curTr.$ktMethod" in headerContext.crateInstanceMethodKeys ||
            "$curTr.$ktMethod" in headerContext.crateFnReturnTypes ||
            scopedAbiKeysForRenderedType(curTr).any { key ->
                "$key.$ktMethod" in headerContext.crateInstanceMethodKeys ||
                    "$key.$ktMethod" in headerContext.crateFnReturnTypes
            }
        ) {
            return true
        }
        val decl = lookupDeclaredTraitAst(curTr, curPath) ?: lookupDeclaredTraitAst(curTr, null) ?: continue
        if (decl.items.any { tItem ->
                tItem is TraitItem.Fn && tItem.sig.cleanFnName() == rawMethod && tItem.sig.hasSelfReceiver()
            }
        ) {
            return true
        }
        for (sup in decl.supertraits.toList()) {
            if (sup is TypeParamBound.Trait && sup.maybe == null) {
                sup.path.lastKotlinTypeName()?.let { supKt -> queue.addLast(supKt to sup.path) }
            }
        }
    }
    return false
}

internal fun KotlinJ2KEmitter.renderIntToBytesMethodCall(
    receiver: String,
    sourceReceiver: Expr,
    recvKind: NumericKind,
    rawMethod: String,
    selfTypeName: String? = null,
): String {
    val isBigEndian = rawMethod == "to_be_bytes" || (rawMethod == "to_ne_bytes" && activeCfgProfile.targetEndian == "big")
    if (recvKind == NumericKind.F32 || recvKind == NumericKind.F64) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val floatSubpkg = PrimitiveNumericOpCatalog.floatSubpackage(recvKind)
        val fPkg = "$coreNs.num.$floatSubpkg"
        val fn =
            when (rawMethod) {
                "to_be_bytes" -> "toBeBytes"
                "to_le_bytes" -> "toLeBytes"
                else -> "toNeBytes"
            }
        if (headerContext.packageName != fPkg || currentEnclosingFunctionName != fn) {
            if (headerContext.packageName != fPkg) {
                CoreIntrinsicLowering.registerCoreImport(this, "$fPkg.$fn")
            }
            val recvAtom = if (isAtomicPostfixReceiver(sourceReceiver, receiver)) receiver else "($receiver)"
            return "$recvAtom.$fn()"
        }
    }
    if (recvKind.isLibraryType) {
        val recvAtom = if (isAtomicPostfixReceiver(sourceReceiver, receiver)) receiver else "($receiver)"
        val fn = if (isBigEndian) "toBeBytes" else "toLeBytes"
        if (recvKind == NumericKind.USIZE || recvKind == NumericKind.ISIZE) {
            CoreIntrinsicLowering.registerCoreImport(this, "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.num.$fn")
        }
        return "$recvAtom.$fn()"
    }
    val inferredReceiverType = inferExprRenderedType(sourceReceiver, selfTypeName)
    return when (recvKind) {
        NumericKind.U8, NumericKind.I8 -> {
            val byteExpr = if (inferredReceiverType == "UByte") receiver else coerceRenderedNumericExpr(sourceReceiver, receiver, NumericKind.U8)
            if (!headerContext.rawAbiMode) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.PrimitiveLayouts")
                "RustArray.of(PrimitiveLayouts.U8, $byteExpr)"
            } else {
                "ubyteArrayOf($byteExpr)"
            }
        }
        else -> {
            val rawBitsExpr =
                when (recvKind) {
                    NumericKind.U16, NumericKind.I16 -> coerceRenderedNumericExpr(sourceReceiver, receiver, NumericKind.U32)
                    NumericKind.U32, NumericKind.I32 ->
                        if (inferredReceiverType == "UInt") receiver else coerceRenderedNumericExpr(sourceReceiver, receiver, NumericKind.U32)
                    NumericKind.U64, NumericKind.I64 ->
                        if (inferredReceiverType == "ULong") receiver else coerceRenderedNumericExpr(sourceReceiver, receiver, NumericKind.U64)
                    NumericKind.F32 -> "($receiver).toRawBits().toUInt()"
                    NumericKind.F64 -> "($receiver).toRawBits().toULong()"
                    else -> error("$recvKind writes its own bytes")
                }
            val bitWidths =
                when (recvKind) {
                    NumericKind.U16, NumericKind.I16 -> listOf(8, 0)
                    NumericKind.U32, NumericKind.I32, NumericKind.F32 -> listOf(24, 16, 8, 0)
                    else -> listOf(56, 48, 40, 32, 24, 16, 8, 0)
                }
            val shifts = if (isBigEndian) bitWidths else bitWidths.reversed()
            val elems = shifts.joinToString(", ") { s -> if (s == 0) "rawBits.toUByte()" else "(rawBits shr $s).toUByte()" }
            if (!headerContext.rawAbiMode) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.PrimitiveLayouts")
                "run { val rawBits = $rawBitsExpr; RustArray.of(PrimitiveLayouts.U8, $elems) }"
            } else {
                "run { val rawBits = $rawBitsExpr; ubyteArrayOf($elems) }"
            }
        }
    }
}

private class ZippedForEachLoopEmitter(
    private val emitter: KotlinJ2KEmitter,
    private val indent: String,
    private val selfTypeName: String?,
) {
    private data class ZippedSliceLeaf(
        val sliceExpr: Expr,
        val rawIdent: String?,
        val patIdent: Ident?,
    )

    fun tryRender(expr: Expr.MethodCall): String? {
        val rawFirstArg = expr.args.first() ?: return null
        val closure = emitter.unwrapParenOrGroupExpr(rawFirstArg) as? Expr.Closure ?: return null
        val closureInputs = closure.inputs.toList()
        if (closureInputs.size != 1) return null
        val leaves = mutableListOf<ZippedSliceLeaf>()
        if (!collectLeaves(expr.receiver, closureInputs[0], leaves) || leaves.size < 2) return null
        val bodyExpr = unwrapSingleExprClosureBody(closure.body)
        val derefAssignTargetRaw =
            when (bodyExpr) {
                is Expr.Assign -> extractDerefPathTargetIdent(bodyExpr.left)
                is Expr.Binary -> if (isCompoundAssignOp(bodyExpr.op)) extractDerefPathTargetIdent(bodyExpr.left) else null
                else -> null
            }
        val leafIdents = leaves.mapNotNullTo(linkedSetOf()) { it.rawIdent }
        val mutatesZippedLeaf = derefAssignTargetRaw != null && derefAssignTargetRaw in leafIdents
        if (leaves.size < 3 && !mutatesZippedLeaf) return null
        // What is only an `Iterable` or a `Sequence` has no index: such a loop is written by [renderZippedWriteForEach].
        val types = leaves.map { emitter.inferExprRenderedType(it.sliceExpr, selfTypeName).orEmpty() }
        if (types.any { it.startsWith("Iterable<") || it.startsWith("Sequence<") }) return null

        val prepLines = mutableListOf<String>()
        val sliceRefs =
            leaves.mapIndexed { idx, leaf ->
                val sliceNode = leaf.sliceExpr
                val isWritten = mutatesZippedLeaf && leaf.rawIdent == derefAssignTargetRaw
                val rendered =
                    (if (isWritten) emitter.renderWrittenPart(sliceNode, indent, selfTypeName) else null)
                        ?: emitter.renderExpr(sliceNode, indent, selfTypeName)
                if (rendered.contains(".asSequence()") || rendered.contains("generateSequence")) return null
                val isReusablePath = sliceNode is Expr.Path && sliceNode.qself == null && sliceNode.path.segments.len() == 1
                if (isReusablePath) {
                    rendered
                } else {
                    val tmp = "zipSlice$idx"
                    prepLines += "val $tmp = $rendered"
                    tmp
                }
            }
        val idxVar =
            listOf("i", "zipIdx", "zipIndex").firstOrNull { cand ->
                cand !in leafIdents && emitter.scopeBuilder.resolveLocalKotlinName(cand) == null
            } ?: "zipIdx0"
        val bodyIndent = "$indent    "
        emitter.scopeBuilder.enterDef()
        val loopLines =
            try {
                val stmts = mutableListOf<String>()
                var targetSliceRef: String? = null
                for ((idx, leaf) in leaves.withIndex()) {
                    val raw = leaf.rawIdent ?: continue
                    val patIdent = leaf.patIdent ?: continue
                    if (mutatesZippedLeaf && raw == derefAssignTargetRaw) {
                        targetSliceRef = sliceRefs[idx]
                        continue
                    }
                    val ktLocal =
                        emitter.scopeBuilder
                            .bindLocal(raw, rustValueIdentToKotlin(raw), patIdent.span(), assignCount = AssignCount.AtMostOnce)
                            .kotlinName
                    stmts += "${bodyIndent}val $ktLocal = ${sliceRefs[idx]}[$idxVar]"
                }
                if (mutatesZippedLeaf && targetSliceRef != null) {
                    when (bodyExpr) {
                        is Expr.Assign -> stmts += "$bodyIndent$targetSliceRef[$idxVar] = ${emitter.renderExpr(bodyExpr.right, bodyIndent, selfTypeName)}"
                        is Expr.Binary -> {
                            val rhs = emitter.renderExpr(bodyExpr.right, bodyIndent, selfTypeName)
                            when (val op = bodyExpr.op) {
                                is BinOp.BitAndAssign, is BinOp.BitOrAssign, is BinOp.BitXorAssign -> {
                                    val bitOp =
                                        when (op) {
                                            is BinOp.BitAndAssign -> "and"
                                            is BinOp.BitOrAssign -> "or"
                                            else -> "xor"
                                        }
                                    val rhsKind = emitter.inferExprNumericKind(bodyExpr.right, selfTypeName)
                                    emitter.recordExperimentalBitwiseOpIfNeeded(bitOp, rhsKind, selfTypeName = selfTypeName, operandExpr = bodyExpr.right)
                                    stmts += "$bodyIndent$targetSliceRef[$idxVar] = $targetSliceRef[$idxVar] $bitOp ($rhs)"
                                }
                                else -> stmts += "$bodyIndent$targetSliceRef[$idxVar] ${emitter.renderBinOp(op)} $rhs"
                            }
                        }
                        else -> Unit
                    }
                } else {
                    stmts += "$bodyIndent${emitter.renderExpr(closure.body, bodyIndent, selfTypeName)}"
                }
                stmts
            } finally {
                emitter.scopeBuilder.exitDef()
            }
        val sizeArgs =
            sliceRefs.withIndex().joinToString(", ") { (idx, ref) ->
                val isNative =
                    !emitter.headerContext.rawAbiMode &&
                        types[idx]
                            .removeSuffix("?")
                            .trim()
                            .asKotlinRenderedType()
                            ?.simpleName in setOf("SliceRef", "SliceMut", "RustArray")
                if (isNative) "$ref.len.toInt()" else "$ref.size"
            }
        val forBlock = "for ($idxVar in 0 until minOf($sizeArgs)) {\n${loopLines.joinToString("\n")}\n$indent}"
        if (prepLines.isEmpty()) return forBlock
        return buildString {
            append("run {\n")
            for (p in prepLines) append(bodyIndent).append(p).append('\n')
            append(bodyIndent).append(forBlock.replace("\n$indent", "\n$bodyIndent")).append('\n')
            append(indent).append('}')
        }
    }

    private fun stripSliceIterMethodCall(expr: Expr): Expr {
        val unwrapped = emitter.unwrapParenOrGroupExpr(expr)
        val stripped = unwrapTrailingIterReceiver(unwrapped)
        return if (stripped !== unwrapped) emitter.unwrapParenOrGroupExpr(stripped) else unwrapped
    }

    private fun unwrapTupleClosurePat(pat: Pat): Pat =
        when (pat) {
            is Pat.Reference -> unwrapTupleClosurePat(pat.pat)
            is Pat.TypeAscription -> unwrapTupleClosurePat(pat.pat)
            else -> pat
        }

    private fun collectLeaves(chainExpr: Expr, pat: Pat, out: MutableList<ZippedSliceLeaf>): Boolean {
        val cleanChain = stripSliceIterMethodCall(chainExpr)
        val cleanPat = unwrapTupleClosurePat(pat)
        if (cleanChain is Expr.MethodCall &&
            cleanChain.method.toString().removePrefix("r#") == "zip" &&
            cleanChain.turbofish == null &&
            cleanChain.args.len() == 1 &&
            cleanPat is Pat.Tuple &&
            cleanPat.elems.len() == 2
        ) {
            val patElems = cleanPat.elems.toList()
            val rhsArg = cleanChain.args.first() ?: return false
            return collectLeaves(cleanChain.receiver, patElems[0], out) && collectLeaves(rhsArg, patElems[1], out)
        }
        return when (cleanPat) {
            is Pat.Ident -> {
                if (cleanPat.subpat != null) return false
                out += ZippedSliceLeaf(cleanChain, cleanPat.ident.toString().removePrefix("r#"), cleanPat.ident)
                true
            }
            is Pat.Wild -> {
                out += ZippedSliceLeaf(cleanChain, null, null)
                true
            }
            else -> false
        }
    }

    private fun unwrapSingleExprClosureBody(body: Expr): Expr {
        val unwrapped = emitter.unwrapParenOrGroupExpr(body)
        if (unwrapped is Expr.BlockExpr && unwrapped.label == null && unwrapped.block.stmts.size == 1) {
            val single = unwrapped.block.stmts[0]
            if (single is Stmt.ExprStmt && single.semiToken == null) return unwrapSingleExprClosureBody(single.expr)
        }
        return unwrapped
    }

    private fun extractDerefPathTargetIdent(lhs: Expr): String? {
        val u = emitter.unwrapParenOrGroupExpr(lhs) as? Expr.Unary ?: return null
        if (u.op !is UnOp.Deref) return null
        val inner = emitter.unwrapParenOrGroupExpr(u.expr) as? Expr.Path ?: return null
        return if (inner.qself == null && inner.path.segments.len() == 1) inner.path.firstCleanIdent() else null
    }

    private fun isCompoundAssignOp(op: BinOp): Boolean =
        op is BinOp.AddAssign ||
            op is BinOp.SubAssign ||
            op is BinOp.MulAssign ||
            op is BinOp.DivAssign ||
            op is BinOp.RemAssign ||
            op is BinOp.BitAndAssign ||
            op is BinOp.BitOrAssign ||
            op is BinOp.BitXorAssign
}

private fun KotlinJ2KEmitter.renderPrimitiveArrayTryIntoConversion(
    innerExpr: Expr,
    targetArrayType: String,
    indent: String,
    selfTypeName: String?,
): String {
    val innerTy = inferExprRenderedType(innerExpr, selfTypeName)?.removeSuffix("?")?.trim()
    val rendered = renderExpr(innerExpr, indent, selfTypeName)
    if (innerTy == targetArrayType) return rendered
    val convFn = PrimitiveArrayTypeCatalog.toArrayMethodName(targetArrayType) ?: return rendered
    val atom = if (isAtomicPostfixReceiver(innerExpr, rendered)) rendered else "($rendered)"
    return "$atom.$convFn()"
}

private fun KotlinJ2KEmitter.renderCopyFromSliceCall(
    receiverExpr: Expr,
    rawArgExpr: Expr,
    indent: String,
    selfTypeName: String?,
): String? {
    fun unwrapRefOrParens(node: Expr): Expr {
        val u = unwrapParenOrGroupExpr(node)
        return (u as? Expr.Reference)?.let { unwrapParenOrGroupExpr(it.expr) } ?: u
    }

    val srcExpr = unwrapRefOrParens(rawArgExpr)
    val recvUnwrapped = unwrapRefOrParens(receiverExpr)
    val rangePlace = recvUnwrapped as? Expr.Index
    val rangeExpr = rangePlace?.let { unwrapParenOrGroupExpr(it.index) as? Expr.Range }
    val dstExpr = if (rangeExpr != null) rangePlace.expr else recvUnwrapped
    val dstTy = inferExprRenderedType(dstExpr, selfTypeName)?.removeSuffix("?")?.trim()
    val dstIsPrimArray = dstTy in PRIMITIVE_ARRAY_TYPES
    val dstIsListLike = dstTy?.startsWith("MutableList<") == true || dstTy?.startsWith("List<") == true
    val dstRendered = renderExpr(dstExpr, indent, selfTypeName)
    val dstAtom = if (isAtomicPostfixReceiver(dstExpr, dstRendered)) dstRendered else "($dstRendered)"
    val srcRendered =
        withExpectedTargetAndKind(if (dstIsPrimArray) dstTy else currentExpectedParseTargetType, currentExpectedNumericKind) {
            renderExpr(srcExpr, indent, selfTypeName)
        }
    val srcTy =
        inferExprRenderedType(srcExpr, selfTypeName)?.removeSuffix("?")?.trim()
            ?: if (dstIsPrimArray && unwrapParenOrGroupExpr(srcExpr).let { it is Expr.Array || it is Expr.Repeat }) dstTy else null
    val srcIsPrimArray = srcTy in PRIMITIVE_ARRAY_TYPES
    val isVec =
        "Vec" !in inspector.declaredTypeNames &&
            (if (srcTy == null) inferredVecElement(srcExpr, selfTypeName) != null else srcTy.asKotlinRenderedType()?.simpleName == "Vec")
    val srcAtom =
        (if (isAtomicPostfixReceiver(srcExpr, srcRendered)) srcRendered else "($srcRendered)") +
            if (isVec) {
                if (headerContext.rawAbiMode) ".asSlice()" else ".asSliceRef()"
            } else {
                ""
            }
    val dstIsVec = "Vec" !in inspector.declaredTypeNames && dstTy?.asKotlinRenderedType()?.simpleName == "Vec"
    val dstSimple =
        dstTy?.let {
            (expandValueAlias(it) ?: it)
                .removeSuffix("?")
                .trim()
                .asKotlinRenderedType()
                ?.simpleName
        }
    val dstIsNativeMut = dstSimple in setOf("SliceMut", "RustArray")
    if (!headerContext.rawAbiMode && (dstIsNativeMut || dstIsVec || dstIsPrimArray || (!dstIsListLike && dstTy == null))) {
        val targetMut = if (dstIsVec) "$dstAtom.asSliceMut()" else dstAtom
        val slicedTarget =
            if (rangeExpr != null) {
                "$targetMut.sliceMut(${renderUsizeRangeObject(rangeExpr, indent, selfTypeName)})"
            } else {
                targetMut
            }
        return "$slicedTarget.copyFromSlice($srcAtom)"
    }
    if (!dstIsPrimArray && !dstIsListLike && !dstIsVec && (rangeExpr == null || dstTy != null)) {
        return null
    }
    val dstIsPlain = dstAtom.all { it.isLetterOrDigit() || it == '_' || it == '.' }
    val suffix = closureLabelCounter++
    val dstRef = if (dstIsPlain) dstAtom else "dstTmp$suffix"
    val dstInit = if (dstIsPlain) "" else "val $dstRef = $dstAtom; "
    val srcVar = "srcTmp$suffix"
    val dstLenExpr =
        if (dstIsVec) {
            recordMemberResolvedCoreExt("len")
            "$dstRef.len().toIndex()"
        } else {
            "$dstRef.size"
        }
    val startOffset: String?
    val prepAndCheck: String
    if (rangeExpr != null) {
        val startRaw = rangeExpr.start?.let { renderKotlinBound(it, indent, selfTypeName) } ?: "0"
        val startIsSimple = startRaw == "0" || startRaw.all { it.isDigit() }
        val startVar = if (startIsSimple) startRaw else "copyStart$suffix"
        val startInit = if (startIsSimple) "" else "val $startVar = $startRaw; "
        val endRaw =
            rangeExpr.end?.let {
                val renderedEnd = renderKotlinBound(it, indent, selfTypeName)
                if (rangeExpr.limits is RangeLimits.Closed) "($renderedEnd) + 1" else renderedEnd
            }
        val lenVar = "copyLen$suffix"
        val lenInit = "val $lenVar = $dstLenExpr; "
        val endVar =
            if (endRaw == null) {
                lenVar
            } else if (endRaw.all { it.isDigit() }) {
                endRaw
            } else {
                "copyEnd$suffix"
            }
        val endInit = if (endRaw == null || endRaw.all { it.isDigit() }) "" else "val $endVar = $endRaw; "
        val msg = "source slice length (\${$srcVar.size}) does not match destination slice length (\${$endVar - $startVar})"
        val boundsClause = if (endRaw == null) "$startVar in 0..$endVar" else "$startVar in 0..$endVar && $endVar <= $lenVar"
        val checkStmt = "check($boundsClause && $srcVar.size == $endVar - $startVar) { \"$msg\" }"
        startOffset = startVar
        prepAndCheck = "$dstInit$startInit$lenInit${endInit}val $srcVar = $srcAtom; $checkStmt"
    } else {
        val msg = "source slice length (\${$srcVar.size}) does not match destination slice length (\${$dstLenExpr})"
        startOffset = null
        prepAndCheck = "${dstInit}val $srcVar = $srcAtom; check($srcVar.size == $dstLenExpr) { \"$msg\" }"
    }
    if (dstIsPrimArray && srcIsPrimArray) {
        val copyCall =
            if (startOffset != null) {
                "$srcVar.copyInto($dstRef, destinationOffset = $startOffset)"
            } else {
                "$srcVar.copyInto($dstRef)"
            }
        return "run { $prepAndCheck; $copyCall }"
    }
    if (startOffset != null || dstIsPrimArray || dstIsListLike) {
        val idxVar = "idxTmp$suffix"
        val offsetPlusIdx = if (startOffset == null || startOffset == "0") idxVar else "($startOffset) + $idxVar"
        val destIdx = if (dstIsVec) (if (startOffset == null || startOffset == "0") "$idxVar.toUsize()" else "($offsetPlusIdx).toUsize()") else offsetPlusIdx
        return "run { $prepAndCheck; for ($idxVar in $srcVar.indices) $dstRef[$destIdx] = $srcVar[$idxVar] }"
    }
    return null
}

private val KOTLIN_BUILTIN_CMP_TYPES: Set<String> =
    wordSet("Any Boolean Char String Byte UByte Short UShort Int UInt Long ULong Float Double")

private fun stripUncheckedTypeParamCast(exprText: String, activeTypeParams: Set<String>): String {
    if (activeTypeParams.isEmpty()) return exprText
    var cur = exprText.trim()
    while (cur.startsWith("(") && cur.endsWith(")") && hasBalancedOuterParens(cur)) {
        cur = cur.substring(1, cur.length - 1).trim()
    }
    var parenDepth = 0
    var bracketDepth = 0
    var angleDepth = 0
    var lastTopAsIdx = -1
    var i = 0
    while (i + 4 <= cur.length) {
        when (cur[i]) {
            '(' -> parenDepth++
            ')' -> parenDepth = (parenDepth - 1).coerceAtLeast(0)
            '[' -> bracketDepth++
            ']' -> bracketDepth = (bracketDepth - 1).coerceAtLeast(0)
            '<' -> angleDepth++
            '>' -> angleDepth = (angleDepth - 1).coerceAtLeast(0)
        }
        if (parenDepth == 0 && bracketDepth == 0 && angleDepth == 0 && cur.startsWith(" as ", i)) {
            lastTopAsIdx = i
        }
        i++
    }
    if (lastTopAsIdx <= 0) return exprText
    val lhs = cur.substring(0, lastTopAsIdx).trim()
    val rhs = cur.substring(lastTopAsIdx + 4).trim()
    return if (rhs in activeTypeParams && rhs !in setOf("Any", "Unit", "Nothing")) {
        lhs
    } else {
        exprText
    }
}

private fun hasBalancedOuterParens(text: String): Boolean {
    if (text.length < 2 || text.first() != '(' || text.last() != ')') return false
    var depth = 0
    for (idx in text.indices) {
        when (text[idx]) {
            '(' -> depth++
            ')' -> {
                depth--
                if (depth == 0 && idx < text.lastIndex) return false
            }
        }
    }
    return depth == 0
}

internal fun KotlinJ2KEmitter.tryRenderUnconstrainedCmpLowering(
    rawMethod: String,
    cleanRecvTy: String?,
    recvRendered: String,
    argRendered: String,
    allowWhenRecvUninferred: Boolean = false,
    indent: String = "",
): String? {
    val rule = activeRules().unconstrainedCmpRulesByName[rawMethod] ?: return null
    val recvBase = cleanRecvTy?.simpleKotlinTypeName()
    val isEqMethod = rawMethod == "eq" || rawMethod == "ne"
    if (isEqMethod) {
        if ("PartialEq" in inspector.declaredTypeNames || "Eq" in inspector.declaredTypeNames) {
            return null
        }
    } else if ("PartialOrd" in inspector.declaredTypeNames || "Ord" in inspector.declaredTypeNames) {
        return null
    }
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val isEligibleRecv =
        (recvBase != null && recvBase in activeTypeParamNames && currentTypeParamWitnessCalls[recvBase to rawMethod] == null) ||
            cleanRecvTy in KOTLIN_BUILTIN_CMP_TYPES ||
            (allowWhenRecvUninferred && cleanRecvTy == null)
    if (!isEligibleRecv) return null

    val strippedRecv = stripUncheckedTypeParamCast(recvRendered, activeTypeParamNames)
    val strippedArg = stripUncheckedTypeParamCast(argRendered, activeTypeParamNames)
    if (headerContext.isBatchCrateOutput && !inInlineComparatorClosure && rawMethod in setOf("cmp", "partial_cmp", "partialCmp")) {
        val isPartial = rawMethod != "cmp"
        val cmpHelper = if (isPartial) "kmPartialCompareValues" else "kmCompareValues"
        val letOp = if (isPartial) "?.let" else ".let"
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.$cmpHelper")
        val ordRef = bindOrQualifyResolvedCrossSymbol("$coreNs.cmp.Ordering")
        val i1 = "$indent    "
        val i2 = "$indent        "
        return "$cmpHelper($strippedRecv, $strippedArg)$letOp { cmpSign ->\n" +
            "${i1}when {\n" +
            "${i2}cmpSign < 0 -> $ordRef.Less\n" +
            "${i2}cmpSign > 0 -> $ordRef.Greater\n" +
            "${i2}else -> $ordRef.Equal\n" +
            "$i1}\n" +
            "$indent}"
    }
    var cachedOrdRef: String? = null
    var cachedCfRef: String? = null
    return rule.action.render(
        rawAbi = headerContext.rawAbiMode,
        onImport = { CoreIntrinsicLowering.registerCoreImport(this, it) },
    ) { key ->
        when (key) {
            "coreNs" -> coreNs
            "recv" -> strippedRecv
            "arg0" -> strippedArg
            "ordRef" -> cachedOrdRef ?: bindOrQualifyResolvedCrossSymbol("$coreNs.cmp.Ordering").also { cachedOrdRef = it }
            "cfRef" -> cachedCfRef ?: bindOrQualifyResolvedCrossSymbol("$coreNs.ops.controlflow.ControlFlow").also { cachedCfRef = it }
            else -> null
        }
    }
}

private fun KotlinJ2KEmitter.erasedOptionMapProducesTaggedOption(ctx: MethodCallLoweringContext): Boolean {
    if (ctx.allMethodArgs.size != 1) return false
    val expectedOuter = ctx.methodEntryParseTarget
    if (taggedOptionPayloadType(expectedOuter) != null) return true
    val arg0 = unwrapParenOrGroupExpr(ctx.allMethodArgs[0])
    if (arg0 is Expr.Path && arg0.qself == null && arg0.path.lastCleanIdent() == "Some" && "Some" !in inspector.declaredTypeNames) {
        return true
    }
    if (arg0 is Expr.Closure) {
        val cbTy = inferExprRenderedType(arg0.body, ctx.selfTypeName)?.trim()
        if (cbTy != null && cbTy !in setOf("Any?", "Nothing?") && requiresTaggedOptionForInnerType(cbTy)) {
            return true
        }
        if (isStdlibOptionNoneExpr(arg0.body, inspector.hasLocalNoneVariant) || isStdlibOptionSomeCallExpr(arg0.body) != null) {
            return true
        }
    }
    return false
}

private fun findFnTraitParenthesizedArgs(bounds: List<TypeParamBound>): PathArguments.Parenthesized? {
    for (bound in bounds) {
        if (bound !is TypeParamBound.Trait || bound.maybe != null) continue
        val lastSeg = bound.path.segments.last() ?: continue
        val rawName = lastSeg.ident.toString().removePrefix("r#")
        if ((rawName == "Fn" || rawName == "FnMut" || rawName == "FnOnce") &&
            lastSeg.arguments is PathArguments.Parenthesized
        ) {
            return lastSeg.arguments as PathArguments.Parenthesized
        }
    }
    return null
}

internal fun KotlinJ2KEmitter.extractClosureExpectedParamAndReturnTypes(
    sig: Signature,
    paramIndex: Int,
    selfTypeName: String?,
    callExpectedResultTy: String? = null,
    explicitTypeSubstitutions: Map<String, String> = emptyMap(),
): Pair<Map<Int, String>, String?>? {
    val typedInputs = sig.inputs.toList().filterIsInstance<FnArg.Typed>()
    val paramTy =
        typedInputs
            .getOrNull(paramIndex)
            ?.patType
            ?.ty
            ?.let(::unwrapSynType) ?: return null
    val parenArgs =
        when (paramTy) {
            is SynType.ImplTrait -> findFnTraitParenthesizedArgs(paramTy.bounds.toList())
            is SynType.TraitObject -> findFnTraitParenthesizedArgs(paramTy.bounds.toList())
            is SynType.Path -> {
                val segs = paramTy.path.segments.toList()
                val lastSeg = segs.lastOrNull()
                val rawName = lastSeg?.ident?.toString()?.removePrefix("r#")
                if (lastSeg != null &&
                    (rawName == "Fn" || rawName == "FnMut" || rawName == "FnOnce") &&
                    lastSeg.arguments is PathArguments.Parenthesized
                ) {
                    lastSeg.arguments as PathArguments.Parenthesized
                } else if (paramTy.qself == null && segs.size == 1 && lastSeg != null && lastSeg.arguments is PathArguments.None) {
                    val tpName = rustTypeIdentToKotlin(lastSeg.ident.toString())
                    findFnTraitParenthesizedArgs(collectBoundsForNamedGenericParam(sig.generics, tpName, selfTypeName))
                } else {
                    null
                }
            }
            else -> null
        } ?: return null
    fun substTypeParamMap(ty: String): String =
        if (explicitTypeSubstitutions.isEmpty()) {
            ty
        } else {
            substituteTypeParamsLexical(ty, explicitTypeSubstitutions)
        }

    val paramTypes =
        parenArgs.inputs
            .toList()
            .mapIndexed { i, input ->
                val raw = renderType(input.ty, selfTypeName).trim()
                val substituted = substTypeParamMap(raw)
                val erased =
                    if (rawPointerPointeeType(substituted) != null) {
                        substituted.headKotlinTypePath().substringAfterLast('.')
                    } else {
                        substituted
                    }
                i to erased
            }.toMap()
    val sigTypeParams =
        sig.generics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
            .mapTo(linkedSetOf()) { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
    val sigRetRendered = extractReturnSynType(sig.output)?.let { substTypeParamMap(renderType(it, selfTypeName).trim()) }
    var retType = extractReturnSynType(parenArgs.output)?.let { substTypeParamMap(renderType(it, selfTypeName).trim()) }
    if (retType != null && sigRetRendered != null && callExpectedResultTy != null) {
        val expectedTrimmed = callExpectedResultTy.trim()
        val expectedParsed = expectedTrimmed.removeSuffix("?").trim().asKotlinRenderedType()
        val sigRetParsed = sigRetRendered.removeSuffix("?").trim().asKotlinRenderedType()
        val retBase = retType.removeSuffix("?").trim()
        if (retType == sigRetRendered) {
            retType = expectedTrimmed
        } else if (expectedParsed != null &&
            sigRetParsed != null &&
            expectedParsed.headPath == sigRetParsed.headPath &&
            sigRetParsed.arity == 1 &&
            expectedParsed.arity == 1 &&
            sigRetParsed.typeArgs.first().trim() == retBase
        ) {
            val concreteInner = expectedParsed.typeArgs.first().trim()
            retType = if (retType.endsWith("?")) "$concreteInner?" else concreteInner
        } else {
            val sigRetBase = sigRetRendered.removeSuffix("?").trim()
            if (sigRetBase in sigTypeParams && retBase == sigRetBase) {
                val concreteInner = expectedTrimmed.removeSuffix("?").trim()
                retType = if (retType.endsWith("?")) "$concreteInner?" else concreteInner
            }
        }
    }
    if (retType?.removeSuffix("?")?.trim().let { base -> base in sigTypeParams && base !in activeTypeParamNames }) {
        retType = null
    }
    return paramTypes to retType
}

internal fun isIdentityLambdaText(rendered: String): Boolean {
    val trimmed = rendered.trim()
    if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return false
    val inner = trimmed.substring(1, trimmed.length - 1).trim()
    if (inner == "it") return true
    val arrowIdx = inner.lastIndexOf("->")
    if (arrowIdx < 0) return false
    val lhs = inner.substring(0, arrowIdx).trim()
    val rhs = inner.substring(arrowIdx + 2).trim()
    val paramName = lhs.substringBefore(':').trim()
    return paramName.isNotEmpty() &&
        paramName.all { it.isLetterOrDigit() || it == '_' } &&
        rhs == paramName
}

private val TRACKED_METHOD_CALL_CORE_EXTS =
    setOf(
        "clone",
        "len",
        "peekable",
        "asRef",
        "asPtr",
        "asMutPtr",
        "chunksMut",
        "splitFirstChunk",
        "splitFirstChunkMut",
        "chunks",
        "chunksExact",
        "chunksExactMut",
        "splitAt",
        "splitAtMut",
        "copyFromSlice",
        "cloneFromSlice",
        "getUnchecked",
        "getUncheckedMut",
    )

private val CONST_PTR_EXT_METHODS =
    setOf("len", "asRef", "asPtr")

private val MUT_PTR_EXT_METHODS =
    setOf("len", "asRef", "asMutPtr", "splitAtMut")

private val STR_EXT_METHODS =
    setOf("len")

private val SLICE_EXT_METHODS =
    setOf("len", "splitAt", "splitAtMut", "splitFirstChunk", "splitFirstChunkMut", "chunks", "chunksExact", "chunksExactMut", "chunksMut", "asPtr", "asMutPtr")

private val SLICE_OR_ARRAY_EXT_RECEIVER_NAMES =
    setOf(
        "List",
        "MutableList",
        "Collection",
        "MutableCollection",
        "Array",
        "ByteArray",
        "UByteArray",
        "ShortArray",
        "UShortArray",
        "IntArray",
        "UIntArray",
        "LongArray",
        "ULongArray",
        "FloatArray",
        "DoubleArray",
        "BooleanArray",
        "CharArray",
    )

private val PRIMITIVE_CLONE_SIMPLE_NAMES =
    setOf(
        "Boolean",
        "Char",
        "RustChar",
        "Byte",
        "UByte",
        "Short",
        "UShort",
        "Int",
        "UInt",
        "Long",
        "ULong",
        "U128",
        "I128",
        "Usize",
        "Isize",
        "Float",
        "Double",
        "F16",
        "F128",
        "Unit",
    )

private val NON_MEMBER_CORE_OR_PRIM_SIMPLE_NAMES =
    SLICE_OR_ARRAY_EXT_RECEIVER_NAMES + PRIMITIVE_CLONE_SIMPLE_NAMES + setOf("String", "ConstPtr", "MutPtr", "Any", "*")

private val STDLIB_KNOWN_MEMBER_OWNERS_BY_METHOD =
    mapOf(
        "len" to setOf("Vec", "VecDeque", "BTreeMap", "BTreeSet", "RustAllocString", "SliceRef", "SliceMut", "ExactSizeIterator", "DoubleEndedIterator", "Iter", "IterMut", "Chunks", "ChunksExact", "ChunksMut", "ChunksExactMut", "Windows"),
        "peekable" to setOf("Iterator", "ExactSizeIterator", "DoubleEndedIterator", "Iter", "IterMut", "Chunks", "ChunksExact", "ChunksMut", "ChunksExactMut", "Windows", "Peekable"),
        "clone" to setOf("Vec", "VecDeque", "BTreeMap", "BTreeSet", "RustAllocString", "Range", "RangeFrom", "RangeInclusive", "RangeTo", "RangeFull", "NonNull", "SliceRef", "SliceMut", "LocalStorage", "Peekable"),
        "asPtr" to setOf("Vec", "VecDeque", "RustAllocString", "SliceRef", "SliceMut", "MaybeUninit", "NonNull", "LocalStorage", "NativeCell", "NativeSliceAllocation", "NativeAllocation"),
        "asMutPtr" to setOf("Vec", "VecDeque", "RustAllocString", "SliceMut", "MaybeUninit", "NonNull", "LocalStorage", "NativeCell", "NativeSliceAllocation", "NativeAllocation", "AddressableLocal"),
        "asRef" to setOf("Vec", "RustAllocString", "SliceRef", "SliceMut", "NonNull", "Option"),
    )

private fun hasDeriveCloneOnType(emitter: KotlinJ2KEmitter, ownerSimple: String): Boolean =
    emitter.file.items.any { item ->
        (item is Item.Struct && rustTypeIdentToKotlin(item.ident.cleanIdent()) == ownerSimple && hasDeriveTrait(item.attrs, "Clone")) ||
            (item is Item.Enum && rustTypeIdentToKotlin(item.ident.cleanIdent()) == ownerSimple && hasDeriveTrait(item.attrs, "Clone"))
    }

/** Classifies a core-extension method call by receiver type so only needed extension imports are emitted. */
private fun recordTrackedCoreExtMethodCall(
    emitter: KotlinJ2KEmitter,
    method: String,
    args: String,
    ownerRaw: String?,
) {
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
    val ownerSimple = ownerRaw?.simpleKotlinTypeName()
    val isClassified =
        when {
            ownerSimple == "ConstPtr" && method in CONST_PTR_EXT_METHODS -> {
                emitter.recordCoreExtTargetPkg(method, "$coreNs.ptr.constptr")
                true
            }
            ownerSimple == "MutPtr" && method in MUT_PTR_EXT_METHODS -> {
                emitter.recordCoreExtTargetPkg(method, "$coreNs.ptr.mutptr")
                true
            }
            ownerSimple == "String" && method in STR_EXT_METHODS -> {
                emitter.recordCoreExtTargetPkg(method, "$coreNs.str")
                true
            }
            ownerSimple in SLICE_OR_ARRAY_EXT_RECEIVER_NAMES && method in SLICE_EXT_METHODS -> {
                emitter.recordCoreExtTargetPkg(method, "$coreNs.slice")
                true
            }
            ownerSimple in SLICE_OR_ARRAY_EXT_RECEIVER_NAMES && method == "clone" -> {
                emitter.recordCoreExtTargetPkg(method, "$coreNs.clone")
                true
            }
            ownerSimple == "String" && method == "clone" -> {
                emitter.recordCoreExtTargetPkg(method, "$coreNs.clone")
                true
            }
            else -> false
        }
    if (isClassified) return

    val cloneTraitRequested = method == "clone"
    val resolvedOwner = ownerSimple?.let(emitter::resolveTypeAliasOwnerName)
    val ownerAliases = listOfNotNull(ownerSimple, resolvedOwner).distinct()
    val ownerScopedKeys =
        (
            ownerRaw?.let(emitter::scopedAbiKeysForRenderedType).orEmpty() +
                ownerAliases.flatMap { alias ->
                    emitter.scopedAbiKeysForRenderedType(alias) +
                        listOfNotNull(
                            emitter.resolveBestSubpackageForSymbol(alias)?.let { sub ->
                                if (sub.isEmpty()) alias else "$sub.$alias"
                            },
                        )
                }
        ).distinct()
    val hasTypeParamMemberBound =
        ownerSimple != null &&
            ownerSimple in emitter.activeTypeParamNames &&
            emitter.currentTypeParamBoundTraitPaths[ownerSimple].orEmpty().any { boundPath ->
                val boundSimple = boundPath.lastKotlinTypeName()
                when (method) {
                    "len" -> boundSimple in setOf("ExactSizeIterator", "DoubleEndedIterator")
                    "peekable" -> boundSimple in setOf("Iterator", "ExactSizeIterator", "DoubleEndedIterator")
                    "clone" -> boundSimple == "Clone"
                    "asRef" -> boundSimple == "AsRef"
                    else -> false
                }
            }
    val ownerImplementedTraits =
        ownerAliases.flatMapTo(linkedSetOf()) { alias ->
            emitter.headerContext.crateOwnerImplementedTraits[alias].orEmpty() +
                emitter.getMethodLookupIndex().implTraitsByOwner[alias].orEmpty()
        } +
            ownerScopedKeys.flatMap { key ->
                emitter.headerContext.crateOwnerImplementedTraits[key].orEmpty()
            }
    val hasKnownExternalMember =
        ownerRaw != null &&
            ownerSimple != null &&
            ownerAliases.any { it !in NON_MEMBER_CORE_OR_PRIM_SIMPLE_NAMES } &&
            (
                ownerAliases.any { "$it.$method" in emitter.headerContext.externalCrateFnReturnTypes } ||
                    ownerScopedKeys.any { "$it.$method" in emitter.headerContext.externalCrateFnReturnTypes } ||
                    ownerAliases.any { it in STDLIB_KNOWN_MEMBER_OWNERS_BY_METHOD[method].orEmpty() } ||
                    (method == "len" && ownerImplementedTraits.any { it in setOf("ExactSizeIterator", "DoubleEndedIterator") })
            )
    val isDeclaredOwner =
        ownerRaw != null &&
            ownerSimple != null &&
            (
                ownerAliases.any { it in emitter.inspector.declaredTypeNames } ||
                    ownerAliases.any { alias ->
                        emitter.headerContext.crateInstanceMethodKeys.any { it.endsWith(".$alias.$method") } ||
                            "$alias.$method" in emitter.headerContext.crateInstanceMethodKeys
                    } ||
                    ownerScopedKeys.any { "$it.$method" in emitter.headerContext.crateInstanceMethodKeys } ||
                    (
                        cloneTraitRequested &&
                            (
                                "Clone" in ownerImplementedTraits ||
                                    ownerAliases.any { it in emitter.inspector.declaredTypeNames && hasDeriveCloneOnType(emitter, it) }
                            )
                    )
            )
    val hasDeclaredMember =
        ownerRaw != null &&
            ownerSimple != null &&
            isDeclaredOwner &&
            (
                ownerAliases.any { method in emitter.inspector.instanceMethodsByType[it].orEmpty() } ||
                    ownerAliases.any { alias ->
                        "$alias.$method" in emitter.headerContext.crateInstanceMethodKeys ||
                            emitter.headerContext.crateInstanceMethodKeys.any { it.endsWith(".$alias.$method") }
                    } ||
                    ownerScopedKeys.any { "$it.$method" in emitter.headerContext.crateInstanceMethodKeys } ||
                    (method == "len" && ownerImplementedTraits.any { it in setOf("ExactSizeIterator", "DoubleEndedIterator") }) ||
                    (
                        cloneTraitRequested &&
                            (
                                "Clone" in ownerImplementedTraits ||
                                    ownerAliases.any { hasDeriveCloneOnType(emitter, it) }
                            )
                    )
            )
    if (hasDeclaredMember || hasKnownExternalMember || hasTypeParamMemberBound) {
        emitter.recordMemberResolvedCoreExt(method)
        if (args.isEmpty()) {
            if (cloneTraitRequested) {
                emitter.memberResolvedCloneCallCount++
            } else if (method == "len") {
                emitter.memberResolvedLenCallCount++
            }
        }
    } else if (cloneTraitRequested &&
        ownerSimple != null &&
        (
            emitter.aliasedPrimitiveKind(ownerSimple) != null ||
                emitter.resolveNumericKind(ownerSimple) != null ||
                ownerSimple in PRIMITIVE_CLONE_SIMPLE_NAMES
        )
    ) {
        emitter.recordCoreExtTargetPkg("clone", "$coreNs.clone")
    } else {
        emitter.recordUnclassifiedCoreExt(method)
    }
}

private val NATIVE_SLICE_EXT_METHODS: Set<String> =
    setOf(
        "split_at",
        "split_at_mut",
        "split_first",
        "split_first_mut",
        "split_last",
        "split_last_mut",
        "chunks",
        "chunks_mut",
        "chunks_exact",
        "chunks_exact_mut",
        "windows",
        "rchunks",
        "fill",
        "fill_with",
        "swap",
        "reverse",
        "rotate_left",
        "rotate_right",
        "copy_within",
        "binary_search_by",
        "partition_point",
        "align_to",
        "align_to_mut",
        "to_vec",
        "is_ascii",
        "as_ascii",
    )

private val NATIVE_SLICE_MEMBER_METHODS: Set<String> =
    setOf(
        "is_empty",
        "first",
        "last",
        "contains",
        "starts_with",
        "ends_with",
        "strip_prefix",
        "strip_suffix",
        "as_ptr",
        "as_mut_ptr",
        "as_ptr_range",
        "as_mut_ptr_range",
        "as_slice",
        "as_mut_slice",
        "copy_from_slice",
        "clone_from_slice",
        "get_unchecked",
        "get_unchecked_mut",
    )

private fun KotlinJ2KEmitter.tryEmitNativeSliceOrArrayMethod(ctx: MethodCallLoweringContext): String? {
    if (ctx.expr.turbofish != null) return null
    val directRecvTy = ctx.inferredRecvTy?.removeSuffix("?")?.trim()
    val recvSimple =
        directRecvTy
            ?.let {
                (expandValueAlias(it) ?: it)
                    .removeSuffix("?")
                    .trim()
                    .headKotlinTypePath()
                    .simpleKotlinTypeName()
            }
            ?: run {
                val unwrapped = unwrapParenOrGroupExpr(ctx.expr.receiver)
                if (unwrapped is Expr.Index) {
                    val baseTy = inferExprRenderedType(unwrapped.expr, ctx.selfTypeName)?.removeSuffix("?")?.trim()
                    val baseSimple = baseTy?.let { (expandValueAlias(it) ?: it).headKotlinTypePath().simpleKotlinTypeName() }
                    baseSimple?.takeIf { it in setOf("SliceRef", "SliceMut", "RustArray") }
                } else {
                    null
                }
            }
            ?: return null
    if (recvSimple !in setOf("SliceRef", "SliceMut", "RustArray")) return null
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val rawMethod = ctx.rawMethod
    val args = ctx.allMethodArgs
    val recvAtom = ctx.recvAtom
    return when {
        rawMethod == "len" && args.isEmpty() -> {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.slice.len")
            "$recvAtom.len()"
        }
        rawMethod == "iter" && args.isEmpty() -> "$recvAtom.iter()"
        rawMethod == "iter_mut" && args.isEmpty() -> "$recvAtom.iterMut()"
        rawMethod == "get" && args.size == 1 -> {
            val arg0 = unwrapParenOrGroupExpr(args[0])
            val argText =
                if (arg0 is Expr.Range) {
                    renderUsizeRangeObject(arg0, ctx.indent, ctx.selfTypeName)
                } else {
                    renderTypedNumericInitializer(args[0], NumericKind.USIZE, ctx.indent, ctx.selfTypeName)
                }
            "$recvAtom.getChecked($argText)"
        }
        rawMethod == "get_mut" && args.size == 1 -> {
            val arg0 = unwrapParenOrGroupExpr(args[0])
            if (arg0 is Expr.Range) {
                "$recvAtom.getMutChecked(${renderUsizeRangeObject(arg0, ctx.indent, ctx.selfTypeName)})"
            } else {
                "$recvAtom.mutRefAt(${renderTypedNumericInitializer(args[0], NumericKind.USIZE, ctx.indent, ctx.selfTypeName)})"
            }
        }
        rawMethod in NATIVE_SLICE_MEMBER_METHODS -> {
            val ktMethod = rustMethodIdentToKotlin(rawMethod)
            recordMemberResolvedCoreExt(ktMethod)
            val renderedArgs =
                args.mapIndexed { idx, arg ->
                    if (rawMethod in setOf("get_unchecked", "get_unchecked_mut") && idx == 0) {
                        renderTypedNumericInitializer(arg, NumericKind.USIZE, ctx.indent, ctx.selfTypeName)
                    } else {
                        renderExpr(arg, ctx.indent, ctx.selfTypeName)
                    }
                }
            "$recvAtom.$ktMethod(${renderedArgs.joinToString(", ")})"
        }
        rawMethod in NATIVE_SLICE_EXT_METHODS -> {
            val ktMethod = rustMethodIdentToKotlin(rawMethod)
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.slice.$ktMethod")
            val renderedArgs =
                args.mapIndexed { idx, arg ->
                    if (rawMethod in setOf("split_at", "split_at_mut", "chunks", "chunks_mut", "chunks_exact", "chunks_exact_mut", "windows", "rchunks", "rotate_left", "rotate_right", "swap") &&
                        (idx == 0 || (rawMethod == "swap" && idx == 1))
                    ) {
                        renderTypedNumericInitializer(arg, NumericKind.USIZE, ctx.indent, ctx.selfTypeName)
                    } else {
                        renderExpr(arg, ctx.indent, ctx.selfTypeName)
                    }
                }
            "$recvAtom.$ktMethod(${renderedArgs.joinToString(", ")})"
        }
        else -> null
    }
}
