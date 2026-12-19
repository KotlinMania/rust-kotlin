package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.ExprParse
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.parse2

private fun <V> KotlinJ2KEmitter.lookupScopedTraitMetadata(
    ktTrait: String,
    traitPath: Path?,
    localMap: Map<String, V>,
    crateMap: Map<String, V>,
    acceptDirectCrateValue: (V) -> Boolean = { true },
): V? {
    localMap[ktTrait]?.let { return it }
    if (crateMap.isEmpty()) return null
    val rawSegs = traitPath?.cleanIdentStrings().orEmpty()
    if (rawSegs.size >= 2) {
        val subHint =
            rawSegs
                .dropLast(1)
                .filterNot { it == "crate" || it == "self" || it == "super" }
                .joinToString(".") { rustModuleIdentToKotlin(it.replace('-', '_')) }
        if (subHint.isNotEmpty()) {
            crateMap["$subHint.$ktTrait"]?.let { return it }
        }
    }
    for (k in scopedAbiKeysForRenderedType(ktTrait)) {
        crateMap[k]?.let { return it }
    }
    return crateMap[ktTrait]?.takeIf(acceptDirectCrateValue)
}

internal fun KotlinJ2KEmitter.lookupDeclaredTraitAst(ktTrait: String, traitPath: Path? = null): Item.Trait? =
    lookupScopedTraitMetadata(
        ktTrait = ktTrait,
        traitPath = traitPath,
        localMap = inspector.declaredTraitsByName,
        crateMap = CrateTraitAstRegistry.lookup(headerContext.crateTraitAstRegistryKey),
    )

internal fun KotlinJ2KEmitter.isSelfParameterizedTraitName(ktTrait: String): Boolean {
    if (ktTrait == "Copy") return false
    if (ktTrait in setOf("FusedIterator", "TrustedLen")) {
        val decl = lookupDeclaredTraitAst(ktTrait)
        if (decl == null || decl.items.isEmpty()) return false
    }
    if (ktTrait in inspector.declaredTraitsByName) {
        return ktTrait in inspector.selfParameterizedTraits
    }
    if (ktTrait in inspector.declaredTypeNames) return false
    if (hasCrateDeclaredTrait(ktTrait)) {
        val ns = currentNamespacePrefix()
        val importedPkg = importedSimpleNameToPkg[ktTrait]
        if (importedPkg == null || (ns != null && (importedPkg == ns || importedPkg.startsWith("$ns.")))) {
            return ktTrait in headerContext.crateSelfParameterizedTraits
        }
    }
    return ktTrait in inspector.selfParameterizedTraits ||
        ktTrait in headerContext.crateSelfParameterizedTraits ||
        ktTrait in KNOWN_SELF_PARAMETERIZED_TRAITS
}

private val CORE_OPS_OUTPUT_ASSOC_TRAITS: Set<String>
    get() = activeRules().words("coreOpsOutputAssocTraits")

internal val STDLIB_DEFAULTLESS_ASSOC_TYPES: Map<String, List<String>>
    get() = activeRules().stdlibDefaultlessAssocTypes

internal fun KotlinJ2KEmitter.lookupTraitDefaultlessAssocTypes(ktTrait: String, traitPath: Path? = null): List<String> {
    if (ktTrait in setOf("FusedIterator", "TrustedLen")) {
        val decl = lookupDeclaredTraitAst(ktTrait, traitPath)
        if (decl == null || decl.items.isEmpty()) return emptyList()
    }
    lookupScopedTraitMetadata(
        ktTrait = ktTrait,
        traitPath = traitPath,
        localMap = inspector.traitDefaultlessAssocTypes,
        crateMap = headerContext.crateTraitDefaultlessAssocTypes,
        acceptDirectCrateValue = List<String>::isNotEmpty,
    )?.let { return it }
    if (ktTrait !in inspector.declaredTypeNames) {
        if (ktTrait in CORE_OPS_OUTPUT_ASSOC_TRAITS) return listOf("Output")
        STDLIB_DEFAULTLESS_ASSOC_TYPES[ktTrait]?.let { return it }
    }
    return emptyList()
}

internal fun KotlinJ2KEmitter.lookupTraitResultMethodNames(ktTrait: String, traitPath: Path? = null): Set<String> {
    inspector.traitResultMethods[ktTrait]?.let { return it }
    return lookupScopedTraitMetadata(
        ktTrait = ktTrait,
        traitPath = traitPath,
        localMap = emptyMap(),
        crateMap = headerContext.crateTraitResultMethods,
    )?.toSet().orEmpty()
}

internal fun KotlinJ2KEmitter.isFmtResultSynType(ty: SynType?): Boolean {
    val rawSegs = ty?.let(::unwrapSynType)?.unqualifiedPath()?.cleanIdentStrings() ?: return false
    return rawSegs.isNotEmpty() && isStdFmtResultSegments(rewriteCrateRootAliasAndReexportSegments(rawSegs))
}

/** Resolve two Result payload types, expanding 1-arg `io::Result<T>` and 0-arg `fmt::Result` aliases when applicable. */
internal fun KotlinJ2KEmitter.resolveEnclosingResultTypeArguments(rendered: String?): Pair<String, String>? {
    rustResultTypeArguments(rendered)?.let { return it }
    val parsed = rendered.asKotlinRenderedType() ?: return null
    if (!parsed.matchesSimple("Result", "RustResult")) return null
    val singleOk = parsed.singleTypeArg
    if (singleOk != null) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        if (parsed.headPath == "$coreNs.io.error.Result") {
            return singleOk to "$coreNs.io.error.Error"
        }
        val alias =
            sameFileLayoutItems()
                .filterIsInstance<Item.ItemType>()
                .firstOrNull { rustTypeIdentToKotlin(it.ident.toString()) == "Result" }
                ?: run {
                    val key = headerContext.crateFnAstRegistryKey
                    (scopedAbiKeysForRenderedType("Result") + "Result")
                        .distinct()
                        .firstNotNullOfOrNull { CrateFnAstRegistry.lookupTypeAlias(key, it) }
                }
        val aliasTarget = alias?.ty?.let { renderType(it, null) }
        val substitutedAliasTarget =
            if (aliasTarget != null) substituteAliasArguments(aliasTarget, alias, parsed.typeArgs) else null
        val aliasPair = rustResultTypeArguments(substitutedAliasTarget)
        if (aliasPair != null) {
            return aliasPair
        }
        val resultUseLeafPrefixes =
            inspector.allUseItems
                .flatMap { useItem ->
                    buildList { collectUseLeaves(useItem.tree, emptyList(), this) }
                }.filter { leaf ->
                    leaf.alias == null &&
                        !leaf.isSelfImport &&
                        leaf.segments.lastOrNull()?.removePrefix("r#") == "Result"
                }.map { leaf ->
                    leaf.segments.dropLast(1).map { it.removePrefix("r#") }
                }
        val inCoreIoPackage = headerContext.packageName == "$coreNs.io" || headerContext.packageName?.startsWith("$coreNs.io.") == true
        val importsCoreIoErrorResult =
            importedSimpleNameToPkg["Result"] == "$coreNs.io.error" ||
                extraTypePathImports.any { it.endsWith(".io.error.Result") } ||
                resultUseLeafPrefixes.any { segs ->
                    segs.windowed(2).any { it == listOf("io", "error") } ||
                        (inCoreIoPackage && ("error" in segs || segs.lastOrNull() == "io" || segs == listOf("super")))
                }
        val importsIoResult =
            importedSimpleNameToPkg["Result"]?.let { it.endsWith(".io") || it.endsWith(".io.error") } == true ||
                extraTypePathImports.any { (".io." in it || it.endsWith(".io.Result")) && it.endsWith(".Result") } ||
                resultUseLeafPrefixes.any { segs -> "io" in segs }
        val errName =
            when {
                importsCoreIoErrorResult || importsIoResult ->
                    if (headerContext.packageName == "$coreNs.io.error") "Error" else "$coreNs.io.error.Error"
                "Error" in importedSimpleNameToPkg || "Error" in inspector.declaredTypeNames -> "Error"
                else -> return null
            }
        return singleOk to errName
    }
    if (!parsed.hasTypeArgs && parsed.nonNullText == "Result") {
        val aliasTarget = inspector.typeAliasTargets["Result"]?.let { renderType(it, null) }
        rustResultTypeArguments(aliasTarget)?.let { return it }
        if ("Error" in importedSimpleNameToPkg || "Error" in inspector.declaredTypeNames) return "Unit" to "Error"
    }
    return null
}

/** Keep both Rust alternatives and their independent payload types when tagged Result is active. */
internal fun rustResultTypeArguments(rendered: String?): Pair<String, String>? =
    rendered.asKotlinRenderedType()?.takeIf { !it.isNullable }?.pairArgsOf("Result", "RustResult")

internal fun rustResultOkPayloadType(rendered: String?): String? =
    rendered
        .asKotlinRenderedType()
        ?.takeIf { !it.isNullable && it.matchesSimple("Result", "RustResult") }
        ?.typeArgs
        ?.firstOrNull()

internal fun KotlinJ2KEmitter.usesTaggedCoreResult(): Boolean = true

internal fun KotlinJ2KEmitter.hasConflictingResultBinding(): Boolean {
    if (hasDeclaredResultEnum()) return false
    if ("Result" in inspector.declaredTypeNames || "Result" in inspector.typeAliasTargets) {
        return true
    }
    importedSimpleNameToPkg["Result"]?.let { pkg ->
        if (!pkg.endsWith(".result")) return true
    }
    for (useItem in inspector.allUseItems) {
        val leaves = mutableListOf<UseLeaf>()
        collectUseLeaves(useItem.tree, emptyList(), leaves)
        for (leaf in leaves) {
            val bound = (leaf.alias ?: leaf.segments.lastOrNull())?.removePrefix("r#")
            if (bound == "Result") {
                val cleanSegs = leaf.segments.map { it.removePrefix("r#") }
                val tail2 = cleanSegs.takeLast(2)
                if (tail2 != listOf("result", "Result") && cleanSegs != listOf("Result")) {
                    return true
                }
            }
        }
    }
    return false
}

internal fun KotlinJ2KEmitter.sourceResultName(): String {
    if (!hasDeclaredResultEnum() && usesTaggedCoreResult()) usesSourceResult = true
    return if (hasConflictingResultBinding()) {
        "RustResult"
    } else {
        if (!hasDeclaredResultEnum() && "Result" !in importedSimpleNameToPkg) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            importedSimpleNameToPkg["Result"] = "$coreNs.result"
        }
        "Result"
    }
}

internal fun KotlinJ2KEmitter.isSourceResultConstructor(expression: Expr): Boolean {
    if (!usesTaggedCoreResult()) return false
    val call = unwrapParenOrGroupExpr(expression) as? Expr.Call ?: return false
    val path = (call.func as? Expr.Path)?.takeIf { it.qself == null }?.path ?: return false
    val parts = path.segments.toList().map { it.ident.toString() }
    return parts.lastOrNull() in setOf("Ok", "Err") && (parts.size == 1 || parts[parts.lastIndex - 1] == "Result") &&
        parts.last() !in inspector.declaredTypeNames
}

internal fun KotlinJ2KEmitter.renderSourceResultConstructor(call: Expr.Call, variant: String, indent: String, selfType: String?): String {
    val rawArgs = call.args.toList()
    val nonUnitArgs = rawArgs.filter { !(it is Expr.Tuple && it.elems.isEmpty()) }
    if (variant == "Ok" &&
        nonUnitArgs.isEmpty() &&
        currentEnclosingReturnsFmtResult &&
        currentExpectedParseTargetType == null
    ) {
        return "Unit"
    }
    val path = call.func as Expr.Path
    val explicit =
        (
            path.path.segments
                .last()
                ?.arguments as? PathArguments.AngleBracketed
        )?.args
            ?.toList()
            .orEmpty()
            .filterIsInstance<GenericArgument.TypeArg>()
            .map { renderType(it.type, selfType) }
    val expectedFromTarget = resolveEnclosingResultTypeArguments(currentExpectedParseTargetType)
    val expectedFromReturn = resolveEnclosingResultTypeArguments(currentEnclosingReturnRenderedType)
    val expectedFromOuter =
        if (expectedFromTarget == null && expectedFromReturn == null) {
            resolveEnclosingResultTypeArguments(outerEnclosingReturnRenderedType)
        } else {
            null
        }
    val payload = rawArgs.singleOrNull()
    val inferredUnitPayload = payload == null || (payload is Expr.Tuple && payload.elems.isEmpty())
    val expected =
        if (expectedFromTarget != null && expectedFromReturn != null) {
            fun preferMoreSpecific(targetTy: String, returnTy: String): String =
                when {
                    '*' in targetTy && '*' !in returnTy -> returnTy
                    "<Any?>" in targetTy && "Any?" !in returnTy -> returnTy
                    '<' !in targetTy && '<' in returnTy && targetTy.trim() == returnTy.headKotlinTypePath().trim() -> returnTy
                    else -> targetTy
                }
            preferMoreSpecific(expectedFromTarget.first, expectedFromReturn.first) to
                preferMoreSpecific(expectedFromTarget.second, expectedFromReturn.second)
        } else if (expectedFromTarget != null || expectedFromReturn != null) {
            expectedFromTarget ?: expectedFromReturn
        } else if (expectedFromOuter != null && variant == "Ok") {
            val inferredOk =
                if (inferredUnitPayload) {
                    "Unit"
                } else {
                    inferExprRenderedType(payload, selfType)?.trim()?.takeIf { it.isNotEmpty() && '*' !in it }
                        ?: expectedFromOuter.first
                }
            inferredOk to expectedFromOuter.second
        } else if (variant == "Ok" &&
            inferredUnitPayload &&
            usesTaggedCoreResult() &&
            currentEnclosingReturnRenderedType?.headKotlinTypePath()?.simpleKotlinTypeName() !in setOf("Result", "RustResult", "LockResult") &&
            currentExpectedParseTargetType?.headKotlinTypePath()?.simpleKotlinTypeName() !in setOf("Result", "RustResult", "LockResult")
        ) {
            "Unit" to "Any?"
        } else {
            null
        }
    val typeArguments =
        when {
            explicit.size == 2 ->
                buildExplicitResultTypeArgsSuffix(
                    explicit[0].takeUnless { it.trim() == "_" } ?: expected?.first,
                    explicit[1].takeUnless { it.trim() == "_" } ?: expected?.second,
                )
            explicit.size == 1 ->
                if (variant == "Ok") {
                    buildExplicitResultTypeArgsSuffix(explicit[0].takeUnless { it.trim() == "_" } ?: expected?.first, expected?.second)
                } else {
                    buildExplicitResultTypeArgsSuffix(expected?.first, explicit[0].takeUnless { it.trim() == "_" } ?: expected?.second)
                }
            else -> buildExplicitResultTypeArgsSuffix(expected?.first, expected?.second)
        }
    val expectedPayload = expected?.let { if (variant == "Ok") it.first else it.second }
    val previousExpected = currentExpectedParseTargetType
    currentExpectedParseTargetType = expectedPayload
    val value =
        try {
            if (payload == null || (payload is Expr.Tuple && payload.elems.isEmpty())) {
                "Unit"
            } else {
                val renderedPayload = renderTypedNumericInitializer(payload, expectedPayload?.let { resolveNumericKind(it) } ?: currentExpectedNumericKind, indent, selfType)
                val cleanExpectedPayload = expectedPayload?.removeSuffix("?")?.trim()
                if (cleanExpectedPayload == "UByteArray" && !renderedPayload.endsWith(".toUByteArray()")) {
                    val inferredPayloadTy = inferExprRenderedType(payload, selfType)?.removeSuffix("?")?.trim()
                    val returnsListUByte =
                        inferredPayloadTy in setOf("List<UByte>", "MutableList<UByte>") ||
                            renderedPayload.startsWith("MaybeUninit.arrayAssumeInit(")
                    if (returnsListUByte) {
                        "${atomicRecvExpr(payload, renderedPayload)}.toUByteArray()"
                    } else {
                        renderedPayload
                    }
                } else {
                    renderedPayload
                }
            }
        } finally {
            currentExpectedParseTargetType = previousExpected
        }
    return "${sourceResultName()}.$variant$typeArguments($value)"
}

internal fun KotlinJ2KEmitter.hasMatchingFromImplInFile(
    targetSimple: String,
    sourceSimple: String,
): Boolean {
    val srcHead = sourceSimple.substringBefore('.')
    for (item in file.items) {
        val impl = item as? Item.Impl ?: continue
        if (itemHasDocOnlyCfg(impl)) continue
        val traitSeg =
            impl.traitPath
                ?.path
                ?.segments
                ?.last() ?: continue
        if (traitSeg.ident.toString().removePrefix("r#") != "From") continue
        val ownerKt = extractDirectOwnerTypeName(impl.selfType, impl.generics) ?: continue
        if (ownerKt != targetSimple) continue
        val angle = traitSeg.arguments as? PathArguments.AngleBracketed ?: continue
        val fromTy =
            angle.args
                .toList()
                .filterIsInstance<GenericArgument.TypeArg>()
                .firstOrNull()
                ?.type ?: continue
        val fromKtSimple = renderType(fromTy, ownerKt).simpleKotlinTypeName()
        if (fromKtSimple == sourceSimple || fromKtSimple == srcHead) return true
    }
    return false
}

internal fun renderTaggedTwoArmTry(
    scrutineeExpr: String,
    returnKeyword: String,
    sumTypeName: String,
    continueArmSimple: String,
    continueAccessor: String,
    earlyReturnArmSimple: String,
    earlyReturnAccessor: String,
    earlyReturnTypeArgs: String,
    castEarlyPayloadTo: String?,
    isUntypedScrutinee: Boolean,
    useStarTypeArgs: Boolean = isUntypedScrutinee,
    convertEarlyPayload: (String) -> String = { it },
    multilineIndent: String? = null,
): String {
    val rawPayload =
        if (isUntypedScrutinee && castEarlyPayloadTo != null) {
            "(tryResult.$earlyReturnAccessor as $castEarlyPayloadTo)"
        } else {
            "tryResult.$earlyReturnAccessor"
        }
    val payloadExpr = convertEarlyPayload(rawPayload)
    val starArgs = if (!useStarTypeArgs) "" else "<*, *>"
    val hasVarDecl = "var" in scrutineeExpr && KotlinTokenWalker(scrutineeExpr).tokens.any { it is KotlinLexToken.Ident && it.rawText == "var" }
    if (multilineIndent != null && !hasVarDecl) {
        val armIndent = "$multilineIndent    "
        val elseLine =
            if (isUntypedScrutinee) {
                "\n${armIndent}else -> error(\"Unexpected $sumTypeName variant: \$tryResult\")"
            } else {
                ""
            }
        return "when (val tryResult = $scrutineeExpr) {\n" +
            "${armIndent}is $sumTypeName.$continueArmSimple$starArgs -> tryResult.$continueAccessor\n" +
            "${armIndent}is $sumTypeName.$earlyReturnArmSimple$starArgs -> $returnKeyword $sumTypeName.$earlyReturnArmSimple$earlyReturnTypeArgs($payloadExpr)$elseLine\n" +
            "$multilineIndent}"
    }
    val elseArm =
        if (isUntypedScrutinee) {
            "; else -> error(\"Unexpected $sumTypeName variant: \$tryResult\")"
        } else {
            ""
        }
    val arms =
        "is $sumTypeName.$continueArmSimple$starArgs -> tryResult.$continueAccessor; " +
            "is $sumTypeName.$earlyReturnArmSimple$starArgs -> $returnKeyword $sumTypeName.$earlyReturnArmSimple$earlyReturnTypeArgs($payloadExpr)$elseArm"
    // A when subject declaration cannot contain the writable property used for some Rust borrows.
    return if (hasVarDecl) {
        "kotlin.run { val tryResult = $scrutineeExpr; when (tryResult) { $arms } }"
    } else {
        "when (val tryResult = $scrutineeExpr) { $arms }"
    }
}

/** Lower Rust `?` propagation according to whether tagged core Result or Kotlin Result is active. */
internal fun KotlinJ2KEmitter.renderSourceResultTry(
    expression: String,
    returnKeyword: String,
    sourceType: String? = null,
    operand: Expr? = null,
    selfType: String? = null,
    multilineIndent: String? = null,
): String {
    val cleanSrc = sourceType?.removeSuffix("?")?.trim()
    if (cleanSrc == "Unit" || cleanSrc == "StringBuilder" || cleanSrc == "Appendable") {
        return expression
    }
    val enclosingPair =
        if (returnKeyword.startsWith("return")) {
            resolveEnclosingResultTypeArguments(currentEnclosingReturnRenderedType)
        } else {
            null
        }
    val targetErr = enclosingPair?.second
    val inferredError = resolveEnclosingResultTypeArguments(sourceType)?.second
    val sourceErr =
        if (targetErr != null && operand != null) dependencyMethodResultError(operand, selfType) ?: inferredError else inferredError
    return renderTaggedTwoArmTry(
        scrutineeExpr = expression,
        returnKeyword = returnKeyword,
        sumTypeName = sourceResultName(),
        continueArmSimple = "Ok",
        continueAccessor = "okValue()",
        earlyReturnArmSimple = "Err",
        earlyReturnAccessor = "errValue()",
        earlyReturnTypeArgs = buildExplicitResultTypeArgsSuffix(enclosingPair?.first, targetErr),
        castEarlyPayloadTo = (sourceErr ?: targetErr)?.takeIf(::isUsableExplicitResultTypeArg),
        isUntypedScrutinee = sourceType != null && isUntypedResultScrutinee(sourceType),
        useStarTypeArgs = !resultPayloadIsTypeParameter(sourceType),
        convertEarlyPayload = { payload ->
            if (sourceErr == null || targetErr == null) payload else renderResultResidualConversion(sourceErr, targetErr, payload)
        },
        multilineIndent = multilineIndent,
    )
}

/**
 * True when the Ok or the Err type of a Result is a type parameter in scope. Kotlin gives the payload read through
 * a star-projected `is Result.Ok<*, *>` the type `R?` there, which is not `R`; the arms are then written bare, so
 * the smart cast keeps the scrutinee's own type arguments.
 */
private fun KotlinJ2KEmitter.resultPayloadIsTypeParameter(resultType: String?): Boolean {
    if (resultType == null || isUntypedResultScrutinee(resultType)) return false
    val (ok, err) = rustResultTypeArguments(resultType) ?: return false
    return ok.trim() in activeTypeParamNames || err.trim() in activeTypeParamNames
}

private fun KotlinJ2KEmitter.dependencyMethodResultError(operand: Expr, selfType: String?): String? {
    if (headerContext.rustPathDependencyAbis.isEmpty()) return null
    val method = unwrapParenOrGroupExpr(operand) as? Expr.MethodCall ?: return null
    val recvType = inferExprRenderedType(method.receiver, selfType) ?: return null
    val ownerType = (mutableReferencePointeeType(recvType) ?: recvType).headKotlinTypePath()
    val owner = dependencyNominalTypePath(ownerType) ?: return null
    val (namespace, provider) = lookupRustPathDependencyAbi(owner) ?: return null
    val scopedOwner = owner.removePrefix("$namespace.")
    val path = CrateFnAstRegistry.lookupMethodResultErrorPath(provider.registryKey, scopedOwner, method.method.cleanIdent()) ?: return null
    return resolveRustPathDependencyNominalType(namespace, path)
}

private fun KotlinJ2KEmitter.renderResultResidualConversion(source: String, target: String, payload: String): String {
    val sourceType = qualifyResultErrorType(source)
    val targetType = qualifyResultErrorType(target)
    if (sourceType == targetType) return payload

    tryResolvePathDependencyStandaloneFromCall(sourceType, targetType, payload)?.let { return it }
    tryResolveStandaloneFromIntoCall(sourceType, targetType, payload)?.let { return it }
    val sourceName = sourceType.simpleKotlinTypeName()
    val targetName = targetType.simpleKotlinTypeName()
    if (sourceName.isEmpty() || targetName.isEmpty()) return payload
    if (sourceName == "TryReserveError" && targetType.endsWith(".io.error.Error")) {
        val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
        val fromErr = bindOrQualifyResolvedCrossSymbol("$allocNs.io.error.fromError")
        return "$fromErr($payload)"
    }
    if (!hasMatchingFromImplInFile(targetName, sourceName) && (targetName to sourceName) !in headerContext.crateFromImplPairs) return payload

    val owner = target.headKotlinTypePath()
    val importedOwner = importedSimpleNameToPkg[targetName]
    val call = if (owner == "$importedOwner.$targetName") "$targetName.from" else "$owner.from"
    registerCompanionExtensionImportIfNeeded(call)
    return "$call($payload)"
}

private fun KotlinJ2KEmitter.qualifyResultErrorType(type: String): String {
    dependencyNominalTypePath(type)?.let { return it }
    val head = type.headKotlinTypePath()
    val pkg = importedSimpleNameToPkg[head] ?: return type.trim()
    return "$pkg.${type.trim()}"
}

/**
 * The type of [expr], which is compared with [other]. A bare `0` in a tuple tells nothing of its type, so that is the type
 * of what stands at its place in the other tuple: `(at, rest.len()) == (block_len, 0)` is of two `usize`.
 */
private fun KotlinJ2KEmitter.typeBeside(expr: Expr, other: Expr, selfType: String?): String? {
    val type = inferExprRenderedType(expr, selfType)
    val elements = (unwrapParenOrGroupExpr(expr) as? Expr.Tuple)?.elems?.toList() ?: return type
    val others = (unwrapParenOrGroupExpr(other) as? Expr.Tuple)?.elems?.toList()?.takeIf { it.size == elements.size } ?: return type
    if (type == null || elements.none(::isNumericLiteralOperand)) return type
    val types =
        elements.zip(others) { own, beside ->
            val telling = if (isNumericLiteralOperand(own) && !isNumericLiteralOperand(beside)) beside else own
            inferExprNumericKind(telling, selfType)?.let(::numericKindToPureTypeName) ?: inferExprRenderedType(telling, selfType) ?: return type
        }
    return "${type.substringBefore('<')}<${types.joinToString(", ")}>"
}

/** The typed derived-equality method preserves Rust's equality type constraints.
 * Kotlin's Any?.equals context would otherwise erase an Ok/Err constructor's
 * other generic parameter before the compiler can infer it from the left side.
 */
internal fun KotlinJ2KEmitter.renderSourceEquality(left: Expr, right: Expr, negate: Boolean, indent: String, selfType: String?): String {
    val leftType = typeBeside(left, right, selfType)
    val rightType = typeBeside(right, left, selfType)
    val resultEquality =
        usesTaggedCoreResult() && (
            isSourceResultConstructor(left) || isSourceResultConstructor(right) ||
                rustResultTypeArguments(leftType) != null || rustResultTypeArguments(rightType) != null
        )
    if (resultEquality) {
        val lhs =
            withExpectedTargetIfUnconstrained(left, rightType) {
                renderExpr(left, indent, selfType)
            }
        val rhs =
            withExpectedTargetIfUnconstrained(right, leftType) {
                renderExpr(right, indent, selfType)
            }
        sourceResultName()
        val equality = "($lhs).rustEquals($rhs)"
        return if (negate) "!$equality" else equality
    }
    val taggedOptionEquality =
        !hasDeclaredOptionEnum() &&
            (isTaggedCoreOptionRenderedType(leftType) || isTaggedCoreOptionRenderedType(rightType))
    if (taggedOptionEquality) {
        val lhs =
            withExpectedTargetIfUnconstrained(left, rightType) {
                renderExpr(left, indent, selfType)
            }
        val rhs =
            withExpectedTargetIfUnconstrained(right, leftType) {
                renderExpr(right, indent, selfType)
            }
        sourceOptionName()
        val equality = "($lhs).eq($rhs)"
        return if (negate) "!$equality" else equality
    }
    val leftKind = inferExprNumericKind(left, selfType) ?: leftType?.let(this::resolveNumericKind)
    val rightKind = inferExprNumericKind(right, selfType) ?: rightType?.let(this::resolveNumericKind)
    val leftSomeArg = unwrapUnqualifiedOptionSomeArg(left)
    val rightSomeArg = unwrapUnqualifiedOptionSomeArg(right)
    val leftOptElemKind =
        leftType?.takeIf { it.endsWith("?") }?.removeSuffix("?")?.let(this::resolveNumericKind)
            ?: leftSomeArg?.let { inferExprNumericKind(it, selfType) }
    val rightOptElemKind =
        rightType?.takeIf { it.endsWith("?") }?.removeSuffix("?")?.let(this::resolveNumericKind)
            ?: rightSomeArg?.let { inferExprNumericKind(it, selfType) }
    fun renderEqualitySide(
        expr: Expr,
        ownKind: NumericKind?,
        ownSomeArg: Expr?,
        otherType: String?,
        otherKind: NumericKind?,
        otherOptElemKind: NumericKind?,
    ): String =
        when {
            ownKind == null && otherKind != null -> {
                val effectiveOtherType = otherType ?: numericKindToPureTypeName(otherKind)
                val raw =
                    withExpectedNumericKind(otherKind) {
                        withExpectedTargetIfUnconstrained(expr, effectiveOtherType) { renderExpr(expr, indent, selfType) }
                    }
                if (raw != "null" && isNumericLiteralOperand(expr)) coerceRenderedNumericExpr(expr, raw, otherKind) else raw
            }
            ownSomeArg != null && inferExprNumericKind(ownSomeArg, selfType) == null && otherOptElemKind != null -> {
                val raw =
                    withExpectedNumericKind(otherOptElemKind) {
                        withExpectedTargetIfUnconstrained(expr, otherType) { renderExpr(expr, indent, selfType) }
                    }
                if (raw != "null" && isNumericLiteralOperand(ownSomeArg)) {
                    coerceRenderedNumericExpr(ownSomeArg, raw, otherOptElemKind)
                } else {
                    raw
                }
            }
            // The elements of a tuple are numbers of the types that those beside them have.
            otherType != null && unwrapParenOrGroupExpr(expr) is Expr.Tuple -> {
                val outer = currentExpectedParseTargetType
                currentExpectedParseTargetType = otherType
                try {
                    renderExpr(expr, indent, selfType)
                } finally {
                    currentExpectedParseTargetType = outer
                }
            }
            else -> withExpectedTargetIfUnconstrained(expr, otherType) { renderExpr(expr, indent, selfType) }
        }

    val rawLhs = renderEqualitySide(left, leftKind, leftSomeArg, rightType, rightKind, rightOptElemKind)
    val rawRhs = acrossC(right, renderEqualitySide(right, rightKind, rightSomeArg, leftType, leftKind, leftOptElemKind), leftKind, selfType)
    val cleanLeftType = leftType?.removeSuffix("?")?.trim()
    val cleanRightType = rightType?.removeSuffix("?")?.trim()
    val effectiveLeftType =
        if (rawLhs.endsWith(".deref()") && cleanLeftType != null) {
            resolveDirectDerefTarget(cleanLeftType)?.removeSuffix("?")?.trim() ?: cleanLeftType
        } else {
            cleanLeftType
        }
    val effectiveRightType =
        if (rawRhs.endsWith(".deref()") && cleanRightType != null) {
            resolveDirectDerefTarget(cleanRightType)?.removeSuffix("?")?.trim() ?: cleanRightType
        } else {
            cleanRightType
        }
    val rawRewrittenLhs = rewriteEmptyListEqualitySide(rawLhs, effectiveRightType)
    val rawRewrittenRhs = rewriteEmptyListEqualitySide(rawRhs, effectiveLeftType)
    val leftIsStdVec = effectiveLeftType?.asKotlinRenderedType()?.simpleName == "Vec" && "Vec" !in inspector.declaredTypeNames
    val rightIsStdVec = effectiveRightType?.asKotlinRenderedType()?.simpleName == "Vec" && "Vec" !in inspector.declaredTypeNames
    val leftIsNativeSlice =
        !headerContext.rawAbiMode &&
            cleanLeftType?.asKotlinRenderedType()?.simpleName in setOf("SliceRef", "SliceMut", "RustArray")
    val rightIsNativeSlice =
        !headerContext.rawAbiMode &&
            cleanRightType?.asKotlinRenderedType()?.simpleName in setOf("SliceRef", "SliceMut", "RustArray")
    val leftIsListLike =
        cleanLeftType?.asKotlinRenderedType()?.simpleName in setOf("List", "MutableList") ||
            rawRewrittenLhs.startsWith("listOf(") ||
            rawRewrittenLhs.startsWith("emptyList<") ||
            rawRewrittenLhs == "emptyList()"
    val rightIsListLike =
        cleanRightType?.asKotlinRenderedType()?.simpleName in setOf("List", "MutableList") ||
            rawRewrittenRhs.startsWith("listOf(") ||
            rawRewrittenRhs.startsWith("emptyList<") ||
            rawRewrittenRhs == "emptyList()"
    val lhs =
        when {
            leftIsStdVec && rightIsNativeSlice && !rawRewrittenLhs.endsWith(".asSliceRef()") -> {
                val atom =
                    if (rawRewrittenLhs.endsWith(".deref()") || isAtomicPostfixReceiver(left, rawRewrittenLhs)) {
                        rawRewrittenLhs
                    } else {
                        "($rawRewrittenLhs)"
                    }
                "$atom.asSliceRef()"
            }
            leftIsStdVec && rightIsListLike && !rawRewrittenLhs.endsWith(".asSlice()") -> {
                val atom =
                    if (rawRewrittenLhs.endsWith(".deref()") || isAtomicPostfixReceiver(left, rawRewrittenLhs)) {
                        rawRewrittenLhs
                    } else {
                        "($rawRewrittenLhs)"
                    }
                "$atom.asSlice()"
            }
            else -> rawRewrittenLhs
        }
    val rhs =
        when {
            rightIsStdVec && leftIsNativeSlice && !rawRewrittenRhs.endsWith(".asSliceRef()") -> {
                val atom =
                    if (rawRewrittenRhs.endsWith(".deref()") || isAtomicPostfixReceiver(right, rawRewrittenRhs)) {
                        rawRewrittenRhs
                    } else {
                        "($rawRewrittenRhs)"
                    }
                "$atom.asSliceRef()"
            }
            rightIsStdVec && leftIsListLike && !rawRewrittenRhs.endsWith(".asSlice()") -> {
                val atom =
                    if (rawRewrittenRhs.endsWith(".deref()") || isAtomicPostfixReceiver(right, rawRewrittenRhs)) {
                        rawRewrittenRhs
                    } else {
                        "($rawRewrittenRhs)"
                    }
                "$atom.asSlice()"
            }
            else -> rawRewrittenRhs
        }
    renderSequenceEquality(left to lhs, comparedType(left, lhs, selfType), right to rhs, comparedType(right, rhs, selfType), negate)?.let { return it }
    renderNullLiteralEqualityFold(lhs, rhs, negate)?.let { return it }
    renderOwnedStringToStrEquality(left, lhs, leftType, right, rhs, rightType, negate)?.let { return it }
    fun needsEqParens(e: Expr, rendered: String): Boolean =
        when (val compared = unwrapParenOrGroupExpr(e)) {
            // `assert_eq!(x, a && b)` compares with the whole of `a && b`.
            is Expr.Binary ->
                (compared.op is BinOp.Eq || compared.op is BinOp.Ne || compared.op is BinOp.And || compared.op is BinOp.Or) &&
                    !KotlinTokenWalker.hasOuterBalancedParens(rendered)
            // `if (a) b else c == d` compares only `c`.
            is Expr.If -> e === left && !KotlinTokenWalker.hasOuterBalancedParens(rendered)
            // `x.is_none()` is `x == null`.
            is Expr.MethodCall -> rendered.endsWith(" == null") || rendered.endsWith(" != null")
            else -> false
        }
    val l = if (needsEqParens(left, lhs)) "($lhs)" else lhs
    val r = if (needsEqParens(right, rhs)) "($rhs)" else rhs
    return "$l ${if (negate) "!=" else "=="} $r"
}

/**
 * Rust compares arrays, slices and vectors with each other by their elements. Two Kotlin arrays have a function for it, and
 * anything else is compared as lists. Null where one side is none of these, or where both are lists.
 */
internal fun KotlinJ2KEmitter.renderSequenceEquality(
    left: Pair<Expr, String>,
    leftType: String?,
    right: Pair<Expr, String>,
    rightType: String?,
    negate: Boolean,
): String? {
    val (leftForm, rightForm) =
        listOf(left to leftType, right to rightType).map { (side, type) ->
            val form = type?.let(::sequenceFormOf) ?: return null
            if (side.second.startsWith("listOf(") && KotlinTokenWalker.hasOuterBalancedParens(side.second.removePrefix("listOf"))) SequenceForm.LIST else form
        }

    fun atom(side: Pair<Expr, String>): String = if (isAtomicPostfixReceiver(side.first, side.second)) side.second else "(${side.second})"
    if (leftForm == SequenceForm.ARRAY && rightForm == SequenceForm.ARRAY) {
        val equality = "(${left.second}).contentEquals(${right.second})"
        return if (negate) "!$equality" else equality
    }
    if (leftForm == rightForm &&
        (leftForm != SequenceForm.DEREF_LIST || leftType?.simpleKotlinTypeName() == rightType?.simpleKotlinTypeName())
    ) {
        return null
    }

    fun asList(side: Pair<Expr, String>, form: SequenceForm): String =
        when {
            form == SequenceForm.ARRAY && !side.second.endsWith(".asList()") -> "${atom(side)}.asList()"
            form == SequenceForm.VEC && !side.second.endsWith(".asSlice()") -> "${atom(side)}.asSlice()"
            form == SequenceForm.DEREF_LIST && !side.second.endsWith(".deref()") -> "${atom(side)}.deref()"
            else -> side.second
        }
    return "${asList(left, leftForm)} ${if (negate) "!=" else "=="} ${asList(right, rightForm)}"
}

/** The Kotlin type of [expr], which is written as [rendered]: what makes an array or a `Vec` of it tells one that is not known otherwise. */
internal fun KotlinJ2KEmitter.comparedType(expr: Expr, rendered: String, selfTypeName: String?): String? {
    madeArrayType(rendered)?.let { return it }
    if (rendered.endsWith(".encodeToByteArray().map { it.toUByte() }")) return "List<UByte>"
    if (rendered.endsWith(".encodeToByteArray().toUByteArray()")) return "UByteArray"
    // The library's `asRef()` of a `Vec` is that `Vec`, where Rust has a slice.
    val borrowed = (unwrapTransparentCastExpr(unwrapParenOrGroupExpr(expr)) as? Expr.MethodCall)?.takeIf { it.method.cleanIdent() == "as_ref" && rendered.endsWith(".asRef()") }?.receiver
    borrowed?.let { comparedType(it, "", selfTypeName) }?.takeIf { it.asKotlinRenderedType()?.simpleName == "Vec" }?.let { return it }
    inferExprRenderedType(expr, selfTypeName)?.let { return it }
    return expressionTypes?.typeOf(expr)?.let { renderType(it, selfTypeName) }?.takeIf { it.asKotlinRenderedType()?.simpleName == "Vec" }
}

/** The array that [rendered] makes, where all of it is a `ubyteArrayOf(…)` or another such call. */
internal fun madeArrayType(rendered: String): String? {
    val made = rendered.substringBefore('(').takeIf { it.endsWith("ArrayOf") && KotlinTokenWalker.hasOuterBalancedParens(rendered.removePrefix(it)) }?.removeSuffix("Of")
    return PRIMITIVE_ARRAY_TYPES.firstOrNull { it.equals(made, ignoreCase = true) }
}

private enum class SequenceForm { ARRAY, VEC, LIST, DEREF_LIST }

private fun KotlinJ2KEmitter.sequenceFormOf(type: String): SequenceForm? {
    if (type.trim().endsWith("?")) return null
    if (isPrimitiveArrayRenderedType(type)) return SequenceForm.ARRAY
    when (type.asKotlinRenderedType()?.simpleName) {
        "Vec" -> return SequenceForm.VEC.takeIf { "Vec" !in inspector.declaredTypeNames }
        "List", "MutableList" -> return SequenceForm.LIST
        else -> Unit
    }
    val deref = resolveDirectDerefTarget(type)?.removeSuffix("?")?.trim()
    return if (deref?.asKotlinRenderedType()?.simpleName in setOf("List", "MutableList")) SequenceForm.DEREF_LIST else null
}

/**
 * Rust compares an owned `String` with a `str` through `impl PartialEq<str> for String` and its mirror images,
 * by their text. The owned string is its own Kotlin class, so the comparison is made on its `asStr()`.
 */
private fun KotlinJ2KEmitter.renderOwnedStringToStrEquality(
    left: Expr,
    lhs: String,
    leftType: String?,
    right: Expr,
    rhs: String,
    rightType: String?,
    negate: Boolean,
): String? {
    val ownedName = headerContext.ownedRustStringPath().substringAfterLast('.')
    if (ownedName in inspector.declaredTypeNames) return null

    fun isOwned(type: String?): Boolean = type?.trim()?.let { !it.endsWith("?") && it.simpleKotlinTypeName() == ownedName } == true

    fun isStr(type: String?): Boolean = type?.trim()?.removePrefix("kotlin.") == "String"

    fun asStr(expr: Expr, rendered: String): String = "${if (isAtomicPostfixReceiver(expr, rendered)) rendered else "($rendered)"}.asStr()"
    val op = if (negate) "!=" else "=="
    return when {
        isOwned(leftType) && isStr(rightType) -> "${asStr(left, lhs)} $op $rhs"
        isStr(leftType) && isOwned(rightType) -> "$lhs $op ${asStr(right, rhs)}"
        else -> null
    }
}

internal fun rewriteEmptyListEqualitySide(
    renderedSide: String,
    peerRenderedType: String?,
): String {
    if (renderedSide != "listOf()") return renderedSide
    val parsedPeer =
        peerRenderedType
            ?.removeSuffix("?")
            ?.trim()
            .asKotlinRenderedType()
    val elemTy =
        (
            parsedPeer?.singleArgOf("List", "MutableList")
                ?: parsedPeer
                    ?.takeIf { it.simpleName == "Vec" && it.typeArgs.isNotEmpty() }
                    ?.typeArgs
                    ?.first()
                    ?.trim()
        )?.takeIf { it != "*" }
            ?: return renderedSide
    return "emptyList<$elemTy>()"
}

internal fun renderNullLiteralEqualityFold(
    lhs: String,
    rhs: String,
    negate: Boolean,
): String? {
    val l = lhs.trim()
    val r = rhs.trim()
    val compared =
        when {
            l == "null" -> r
            r == "null" -> l
            else -> return null
        }
    if (!isObviouslyNonNullKotlinLiteral(compared)) return null
    return if (negate) "true" else "false"
}

private fun isObviouslyNonNullKotlinLiteral(expr: String): Boolean {
    var s = expr.trim()
    while (s.length >= 2 && s.startsWith("(") && s.endsWith(")") && KotlinTokenWalker.hasOuterBalancedParens(s)) {
        s = s.substring(1, s.length - 1).trim()
    }
    if (s == "true" || s == "false") return true
    if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
        var i = 1
        var valid = true
        while (i < s.length - 1) {
            val ch = s[i]
            if (ch == '\\') {
                if (i + 1 >= s.length - 1) {
                    valid = false
                    break
                }
                i += 2
                continue
            }
            if (ch == '"') {
                valid = false
                break
            }
            i++
        }
        if (valid) return true
    }
    if (s.length >= 3 && s.startsWith("'") && s.endsWith("'")) return true
    val unsignedOrLong = s.removePrefix("-").trim()
    return unsignedOrLong.isNotEmpty() &&
        unsignedOrLong.first().isDigit() &&
        unsignedOrLong.all { it.isLetterOrDigit() || it == '_' || it == '.' }
}

internal fun KotlinJ2KEmitter.isNumericLiteralOperand(expression: Expr): Boolean {
    val core = unwrapParenOrGroupExpr(expression)
    if (core is Expr.Lit) {
        return core.lit is Lit.Int || core.lit is Lit.Float
    }
    if (core is Expr.Unary && (core.op is UnOp.Neg || core.op is UnOp.NotOp)) {
        val inner = unwrapParenOrGroupExpr(core.expr)
        return inner is Expr.Lit && (inner.lit is Lit.Int || inner.lit is Lit.Float)
    }
    return false
}

internal inline fun KotlinJ2KEmitter.withExpectedNumericKind(
    kind: NumericKind?,
    render: () -> String,
): String {
    val savedKind = currentExpectedNumericKind
    currentExpectedNumericKind = kind
    return try {
        render()
    } finally {
        currentExpectedNumericKind = savedKind
    }
}

internal fun KotlinJ2KEmitter.unwrapUnqualifiedOptionSomeArg(expression: Expr): Expr? {
    if ("Some" in inspector.declaredTypeNames || hasDeclaredOptionEnum()) return null
    val call = unwrapParenOrGroupExpr(expression) as? Expr.Call ?: return null
    val path = (call.func as? Expr.Path)?.takeIf { it.qself == null }?.path ?: return null
    val parts = path.segments.toList().map { it.ident.toString().removePrefix("r#") }
    if (parts != listOf("Some") &&
        parts != listOf("Option", "Some") &&
        parts != listOf("core", "option", "Option", "Some") &&
        parts != listOf("std", "option", "Option", "Some")
    ) {
        return null
    }
    return call.args.toList().singleOrNull { !(it is Expr.Tuple && it.elems.isEmpty()) }
}

private inline fun KotlinJ2KEmitter.withExpectedTargetIfUnconstrained(
    expr: Expr,
    otherRenderedType: String?,
    render: () -> String,
): String {
    if (otherRenderedType == null) return render()
    val core =
        unwrapParenOrGroupExpr(expr).let {
            if (it is Expr.Reference) unwrapParenOrGroupExpr(it.expr) else it
        }
    if (core !is Expr.Array &&
        core !is Expr.Repeat &&
        (core as? Expr.Lit)?.lit !is Lit.ByteStr &&
        !(core is Expr.MethodCall && core.method.cleanIdent() == "parse" && core.args.isEmpty()) &&
        !isSourceResultConstructor(core) &&
        unwrapUnqualifiedOptionSomeArg(core) == null &&
        !isStdlibOptionNoneExpr(core, inspector.hasLocalNoneVariant)
    ) {
        return render()
    }
    val savedTarget = currentExpectedParseTargetType
    currentExpectedParseTargetType = otherRenderedType
    return try {
        render()
    } finally {
        currentExpectedParseTargetType = savedTarget
    }
}

private val DEBUG_BUILDER_FACTORIES: Set<String> =
    setOf("debug_struct", "debug_tuple", "debug_list", "debug_set", "debug_map")

private val DEBUG_BUILDER_TYPES: Set<String> =
    setOf("DebugStruct", "DebugTuple", "DebugList", "DebugSet", "DebugMap")

private fun KotlinJ2KEmitter.isSynthesizedDebugFinishCall(call: Expr.MethodCall, selfTypeName: String?): Boolean {
    val rawMethod = call.method.toString().removePrefix("r#")
    if (rawMethod != "finish" && rawMethod != "finish_non_exhaustive") return false
    var recv = unwrapParenOrGroupExpr(call.receiver)
    while (recv is Expr.MethodCall) {
        if (recv.method.toString().removePrefix("r#") in DEBUG_BUILDER_FACTORIES) {
            return true
        }
        recv = unwrapParenOrGroupExpr(recv.receiver)
    }
    val recvTypeBase =
        inferExprRenderedType(call.receiver, selfTypeName)?.simpleKotlinTypeName()
    return recvTypeBase in DEBUG_BUILDER_TYPES
}

private fun KotlinJ2KEmitter.singleUnqualifiedCleanIdent(expr: Expr): String {
    val path = unwrapParenOrGroupExpr(expr).unqualifiedPath() ?: return ""
    return path.singleSegment()?.cleanIdent().orEmpty()
}

/** True when a Rust expression renders as Unit, Appendable, or StringBuilder in fmt::Write/fmt::Result positions. */

/** True when [expr] is typed as the transliterated `core::fmt::Formatter` class (whose writes return `fmt::Result`). */
internal fun KotlinJ2KEmitter.isCoreFormatterExpr(expr: Expr, selfTypeName: String?): Boolean {
    if (declaredCoreFmtFormatterPath() == null) return false
    val inferred =
        inferExprRenderedType(expr, selfTypeName)
            ?.removeSuffix("?")
            ?.trim()
            ?.headKotlinTypePath()
            ?.substringAfterLast('.')
    return inferred == "Formatter"
}

internal fun KotlinJ2KEmitter.isFmtWriteOrUnitExpr(expr: Expr, selfTypeName: String?): Boolean {
    val core = unwrapParenOrGroupExpr(expr)
    if (core is Expr.Try) {
        return isFmtWriteOrUnitExpr(core.expr, selfTypeName)
    }
    if (core is Expr.BlockExpr && core.block.stmts.isEmpty()) {
        return true
    }
    if (core is Expr.MethodCall) {
        val rawMethod = core.method.toString().removePrefix("r#")
        if (rawMethod in setOf("write_str", "write_char", "pad") && core.args.size == 1 && core.turbofish == null &&
            (
                !headerContext.scalarChar ||
                    isFmtStringBuilderReceiver(core.receiver, singleUnqualifiedCleanIdent(core.receiver), selfTypeName) ||
                    isAppendableTypeParamReceiver(core.receiver, singleUnqualifiedCleanIdent(core.receiver), selfTypeName)
            )
        ) {
            return true
        }
        if (rawMethod == "write_fmt" && core.args.size == 1 && core.turbofish == null) {
            if (isFmtStringBuilderReceiver(core.receiver, singleUnqualifiedCleanIdent(core.receiver), selfTypeName)) {
                return true
            }
        }
        if (rawMethod == "fmt" && core.args.size == 1 && core.turbofish == null) {
            val isStrRecv =
                unwrapParenOrGroupExpr(core.receiver).let { it is Expr.Lit && it.lit is Lit.Str } ||
                    inferExprRenderedType(core.receiver, selfTypeName)?.removeSuffix("?")?.trim() == "String"
            if (isStrRecv) {
                val arg0 = core.args[0]
                if (isFmtStringBuilderReceiver(arg0, singleUnqualifiedCleanIdent(arg0), selfTypeName)) {
                    return true
                }
            }
        }
        if (isSynthesizedDebugFinishCall(core, selfTypeName)) {
            return true
        }
    }
    if (core is Expr.Macro) {
        if (core.mac.path.lastCleanIdent() in setOf("write", "writeln")) {
            val destination =
                RustTokenCursor
                    .splitMacroArguments(core.mac.tokens.clone())
                    .firstOrNull()
                    ?.let { parse2(ExprParse::parse, TokenStream.fromTokenTrees(it)).getOrNull() }
            return destination == null || !isCoreFormatterExpr(destination, selfTypeName)
        }
    }
    val callPath = (core as? Expr.Call)?.func?.unqualifiedPath()
    if (core is Expr.Call && callPath != null) {
        if (resolveSourceFormatterDispatch(core, selfTypeName) != null) return false
        val segs = callPath.cleanIdentStrings()
        val tailPair = if (segs.size >= 2) "${segs[segs.lastIndex - 1]}.${segs.last()}" else segs.lastOrNull()
        if (tailPair != null && tailPair.endsWith(".fmt") && tailPair.removeSuffix(".fmt") in FMT_TRAIT_NAMES &&
            core.args.size == 2 &&
            !isCoreFormatterExpr(core.args.toList()[1], selfTypeName)
        ) {
            return true
        }
        if (tailPair == "Write.write_fmt" && core.args.size == 2) {
            val targetArg = core.args[0]
            if (isFmtStringBuilderReceiver(targetArg, singleUnqualifiedCleanIdent(targetArg), selfTypeName)) {
                return true
            }
        }
    }
    val inferred = inferExprRenderedType(core, selfTypeName)?.trim()
    return inferred in setOf("Unit", "Appendable", "StringBuilder")
}

internal fun KotlinJ2KEmitter.enclosingUnitResultOkExpr(): String? {
    val enclosingPair = resolveEnclosingResultTypeArguments(currentEnclosingReturnRenderedType)
    val okPayload = enclosingPair?.first ?: rustResultOkPayloadType(currentEnclosingReturnRenderedType)
    if (okPayload != "Unit") return null
    val okTypeArgs = buildExplicitResultTypeArgsSuffix("Unit", enclosingPair?.second)
    return "${sourceResultName()}.Ok$okTypeArgs(Unit)"
}

/** Coerce a Unit/Appendable/StringBuilder tail expression to Result.Ok(Unit) when returning Result<Unit, E>. */
internal fun KotlinJ2KEmitter.coerceTailFmtUnitToResultOk(
    expr: Expr,
    rendered: String,
    selfTypeName: String?,
    indent: String = "",
): String {
    val okVal = enclosingUnitResultOkExpr() ?: return rendered
    if (isSourceResultConstructor(expr)) {
        return rendered
    }
    val core = unwrapParenOrGroupExpr(expr)
    if (core is Expr.Return || core is Expr.Break || core is Expr.Continue || core is Expr.Match || core is Expr.If) {
        return rendered
    }
    if (!isFmtWriteOrUnitExpr(expr, selfTypeName)) {
        return rendered
    }
    val clean = rendered.trim()
    val bodyIndent = "$indent    "
    return when {
        clean == "Unit" || clean == "{}" -> okVal
        clean.contains('\n') ->
            if (headerContext.isBatchCrateOutput) {
                val reindented = clean.replace("\n", "\n    ")
                "run {\n$bodyIndent$reindented\n$bodyIndent$okVal\n$indent}"
            } else {
                "run {\n$rendered\n$okVal\n}"
            }
        headerContext.isBatchCrateOutput -> "run {\n$bodyIndent$clean\n$bodyIndent$okVal\n$indent}"
        else -> "run { $clean; $okVal }"
    }
}

internal fun KotlinJ2KEmitter.hasConflictingOptionBinding(): Boolean {
    if (hasDeclaredOptionEnum()) return false
    if ("Option" in inspector.declaredTypeNames || "Option" in inspector.typeAliasTargets) {
        return true
    }
    importedSimpleNameToPkg["Option"]?.let { pkg ->
        if (!pkg.endsWith(".option")) return true
    }
    for (useItem in inspector.allUseItems) {
        val leaves = mutableListOf<UseLeaf>()
        collectUseLeaves(useItem.tree, emptyList(), leaves)
        for (leaf in leaves) {
            val bound = (leaf.alias ?: leaf.segments.lastOrNull())?.removePrefix("r#")
            if (bound == "Option") {
                val cleanSegs = leaf.segments.map { it.removePrefix("r#") }
                val tail2 = cleanSegs.takeLast(2)
                if (tail2 != listOf("option", "Option") && cleanSegs != listOf("Option")) {
                    return true
                }
            }
        }
    }
    return false
}

internal fun KotlinJ2KEmitter.peekSourceOptionName(): String =
    if (hasConflictingOptionBinding()) "RustOption" else "Option"

internal fun KotlinJ2KEmitter.sourceOptionName(): String {
    if (!hasDeclaredOptionEnum()) usesSourceOption = true
    return peekSourceOptionName()
}

internal fun isTaggedCoreOptionRenderedType(rendered: String?): Boolean {
    val parsed = rendered.asKotlinRenderedType()?.takeIf { !it.isNullable } ?: return false
    return parsed.arity == 1 &&
        (parsed.matchesSimple("Option", "RustOption") || parsed.headPath.endsWith(".option.Option"))
}

internal fun taggedOptionPayloadType(rendered: String?): String? {
    val parsed = rendered.asKotlinRenderedType()?.takeIf { !it.isNullable } ?: return null
    return if (parsed.arity == 1 &&
        (parsed.matchesSimple("Option", "RustOption") || parsed.headPath.endsWith(".option.Option"))
    ) {
        parsed.singleTypeArg
    } else {
        null
    }
}

internal fun containsTaggedCoreOptionType(rendered: String?): Boolean {
    if (rendered.isNullOrBlank()) return false
    if (isTaggedCoreOptionRenderedType(rendered)) return true
    val parsed = rendered.asKotlinRenderedType() ?: return false
    return parsed.typeArgs.any(::containsTaggedCoreOptionType)
}

internal fun KotlinJ2KEmitter.requiresTaggedOptionForInnerType(
    innerRendered: String,
    visitedAliases: Set<String> = emptySet(),
): Boolean {
    val clean = innerRendered.trim()
    if (clean.isEmpty()) return false
    if (isAlreadyNullableRenderedType(clean) || isTaggedCoreOptionRenderedType(clean)) {
        return true
    }
    if (clean !in visitedAliases) {
        val aliasSyn = inspector.typeAliasTargets[clean]
        if (aliasSyn != null) {
            val resolved = renderType(aliasSyn, null).trim()
            if (resolved.isNotEmpty() && resolved != clean) {
                return requiresTaggedOptionForInnerType(resolved, visitedAliases + clean)
            }
        }
    }
    return false
}

internal fun isStdlibOptionNoneExpr(expr: Expr, hasLocalNoneVariant: Boolean = false): Boolean {
    val pathExpr =
        when (expr) {
            is Expr.Paren -> return isStdlibOptionNoneExpr(expr.expr, hasLocalNoneVariant)
            is Expr.Group -> return isStdlibOptionNoneExpr(expr.expr, hasLocalNoneVariant)
            is Expr.Path -> expr
            else -> return false
        }
    if (pathExpr.qself != null) return false
    val parts =
        pathExpr.path.segments
            .toList()
            .map { it.ident.toString().removePrefix("r#") }
    return (!hasLocalNoneVariant && parts == listOf("None")) ||
        parts == listOf("Option", "None") ||
        parts == listOf("core", "option", "Option", "None") ||
        parts == listOf("std", "option", "Option", "None")
}

internal fun KotlinJ2KEmitter.isStdlibOptionSomeCallExpr(expr: Expr): Expr.Call? {
    if ("Some" in inspector.declaredTypeNames || hasDeclaredOptionEnum()) return null
    val call = unwrapParenOrGroupExpr(expr) as? Expr.Call ?: return null
    val path = (unwrapParenOrGroupExpr(call.func) as? Expr.Path)?.takeIf { it.qself == null }?.path ?: return null
    val parts = path.segments.toList().map { it.ident.toString().removePrefix("r#") }
    val matches =
        parts == listOf("Some") ||
            parts == listOf("Option", "Some") ||
            parts == listOf("core", "option", "Option", "Some") ||
            parts == listOf("std", "option", "Option", "Some")
    return call.takeIf { matches && call.args.size == 1 }
}

internal fun KotlinJ2KEmitter.explicitOptionTurbofishInnerType(path: Path, selfTypeName: String?): String? {
    for (seg in path.segments.toList()) {
        val clean = seg.ident.toString().removePrefix("r#")
        if (clean == "Option" || clean == "Some" || clean == "None") {
            val angle = seg.arguments as? PathArguments.AngleBracketed ?: continue
            val typeArg =
                angle.args
                    .toList()
                    .filterIsInstance<GenericArgument.TypeArg>()
                    .singleOrNull()
                    ?.type ?: continue
            val rendered = renderType(typeArg, selfTypeName).trim()
            if (rendered.isNotEmpty() && rendered != "_") return rendered
        }
    }
    return null
}

internal fun KotlinJ2KEmitter.shouldRenderTaggedOptionSome(
    callExpr: Expr.Call,
    argExpr: Expr,
    selfTypeName: String?,
): Boolean {
    if ("Some" in inspector.declaredTypeNames || hasDeclaredOptionEnum()) return false
    val callPath = (unwrapParenOrGroupExpr(callExpr.func) as? Expr.Path)?.takeIf { it.qself == null }?.path
    val explicitInner = callPath?.let { explicitOptionTurbofishInnerType(it, selfTypeName) }
    if (explicitInner != null) {
        return requiresTaggedOptionForInnerType(explicitInner)
    }
    val expected = currentExpectedParseTargetType?.trim()
    if (expected != null) {
        if (taggedOptionPayloadType(expected) != null) return true
        if (isAlreadyNullableRenderedType(expected) && !isTaggedCoreOptionRenderedType(expected)) return false
    }
    if (isStdlibOptionNoneExpr(argExpr, inspector.hasLocalNoneVariant)) return true
    if (isStdlibOptionSomeCallExpr(argExpr) != null) return true
    val argTy = inferExprRenderedType(argExpr, selfTypeName)?.trim()
    if (argTy != null && argTy !in setOf("Any?", "Nothing?") && requiresTaggedOptionForInnerType(argTy)) {
        return true
    }
    return isKnownNullableOptionExpr(argExpr, "", selfTypeName)
}

internal fun KotlinJ2KEmitter.renderTaggedOptionSomeConstructor(
    callExpr: Expr.Call,
    argExpr: Expr,
    indent: String,
    selfTypeName: String?,
): String {
    val callPath = (unwrapParenOrGroupExpr(callExpr.func) as? Expr.Path)?.takeIf { it.qself == null }?.path
    val explicitInner = callPath?.let { explicitOptionTurbofishInnerType(it, selfTypeName) }
    val inferredArgType =
        inferExprRenderedType(argExpr, selfTypeName)
            ?.trim()
            ?.takeIf { it !in setOf("Any?", "Nothing?", "Any", "Nothing") }
    val expectedPayload = explicitInner ?: taggedOptionPayloadType(currentExpectedParseTargetType) ?: inferredArgType
    val payloadKind = expectedPayload?.removeSuffix("?")?.let(this::resolveNumericKind) ?: currentExpectedNumericKind
    val savedParseTarget = currentExpectedParseTargetType
    currentExpectedParseTargetType = expectedPayload
    val renderedPayload =
        try {
            if (argExpr is Expr.Tuple && argExpr.elems.isEmpty()) {
                "Unit"
            } else {
                renderTypedNumericInitializer(argExpr, payloadKind, indent, selfTypeName)
            }
        } finally {
            currentExpectedParseTargetType = savedParseTarget
        }
    val optName = sourceOptionName()
    val explicitTypeSuffix =
        when {
            expectedPayload != null && isUsableExplicitResultTypeArg(expectedPayload) -> "<$expectedPayload>"
            renderedPayload == "null" -> "<Any?>"
            else -> ""
        }
    return "$optName.Some$explicitTypeSuffix($renderedPayload)"
}

internal fun KotlinJ2KEmitter.inferTaggedOptionSiblingElementType(
    elems: List<Expr>,
    selfTypeName: String?,
): String? {
    var fallbackTagged: String? = null
    for (elem in elems) {
        val ty = inferExprRenderedType(elem, selfTypeName)?.trim() ?: continue
        if (isTaggedCoreOptionRenderedType(ty)) {
            val payload = taggedOptionPayloadType(ty)
            if (payload != null && payload !in setOf("Any?", "Nothing?", "Any", "Nothing")) {
                return ty
            }
            if (fallbackTagged == null) fallbackTagged = ty
        }
    }
    return fallbackTagged
}

internal fun KotlinJ2KEmitter.inferUnifiedResultSiblingElementType(
    elems: List<Expr>,
    selfTypeName: String?,
): String? {
    if (elems.size < 2) return null
    val invalidTypes = setOf("Any?", "Any", "Nothing", "Nothing?", "*")
    fun unifyResultAcross(candidates: List<Expr>): String? {
        var okTy: String? = null
        var errTy: String? = null
        var sawUnconstrainedResultCtor = false
        for (raw in candidates) {
            val u = unwrapParenOrGroupExpr(raw)
            val ctorVariant =
                (u as? Expr.Call)
                    ?.takeIf { isSourceResultConstructor(it) && it.args.size == 1 }
                    ?.let { call ->
                        val leaf = (unwrapParenOrGroupExpr(call.func) as? Expr.Path)?.path?.lastCleanIdent()
                        leaf to call.args.first()
                    }
            if (ctorVariant != null) {
                sawUnconstrainedResultCtor = true
                val (variant, argExpr) = ctorVariant
                val argTy =
                    argExpr
                        ?.let { inferExprRenderedType(it, selfTypeName) }
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() && it !in invalidTypes }
                if (variant == "Ok" && okTy == null && argTy != null) {
                    okTy = argTy
                } else if (variant == "Err" && errTy == null && argTy != null) {
                    errTy = argTy
                }
            } else {
                val inferred = inferExprRenderedType(u, selfTypeName)?.trim()
                val resArgs = inferred?.let(::rustResultTypeArguments)
                if (resArgs != null) {
                    val (rOk, rErr) = resArgs
                    if (okTy == null && rOk.trim() !in invalidTypes) okTy = rOk.trim()
                    if (errTy == null && rErr.trim() !in invalidTypes) errTy = rErr.trim()
                }
            }
        }
        if (!sawUnconstrainedResultCtor || okTy == null || errTy == null) return null
        return "${sourceResultName()}<$okTy, $errTy>"
    }

    unifyResultAcross(elems)?.let { return it }

    val tuples = elems.map { unwrapParenOrGroupExpr(it) as? Expr.Tuple ?: return null }
    val arity = tuples.first().elems.size
    if (arity !in 2..3 || tuples.any { it.elems.size != arity }) return null
    var unifiedAnySlot = false
    val slotTypes =
        (0 until arity).map { slotIdx ->
            val slotExprs = tuples.map { it.elems.toList()[slotIdx] }
            val unifiedRes = unifyResultAcross(slotExprs)
            if (unifiedRes != null) {
                unifiedAnySlot = true
                unifiedRes
            } else {
                slotExprs.firstNotNullOfOrNull { e ->
                    inferExprRenderedType(e, selfTypeName)?.trim()?.takeIf { it.isNotEmpty() && it !in invalidTypes }
                } ?: return null
            }
        }
    if (!unifiedAnySlot) return null
    return when (arity) {
        2 -> {
            val pairCtor = if ("Pair" in inspector.declaredTypeNames) "kotlin.Pair" else "Pair"
            "$pairCtor<${slotTypes[0]}, ${slotTypes[1]}>"
        }
        else -> {
            val tripleCtor = if ("Triple" in inspector.declaredTypeNames) "kotlin.Triple" else "Triple"
            "$tripleCtor<${slotTypes[0]}, ${slotTypes[1]}, ${slotTypes[2]}>"
        }
    }
}

internal fun KotlinJ2KEmitter.renderTaggedOptionTry(
    expression: String,
    returnKeyword: String,
    sourceType: String?,
    enclosingRet: String?,
): String {
    val optName = sourceOptionName()
    val enclosingPayload = taggedOptionPayloadType(enclosingRet)
    val noneReturnExpr =
        if (enclosingPayload != null || isTaggedCoreOptionRenderedType(enclosingRet)) {
            val typeArg = if (enclosingPayload != null && isUsableExplicitResultTypeArg(enclosingPayload)) "<$enclosingPayload>" else ""
            "$optName.None$typeArg()"
        } else {
            "null"
        }
    if (!isTaggedCoreOptionRenderedType(sourceType)) {
        return "($expression ?: $returnKeyword $noneReturnExpr)"
    }
    val payloadTy = taggedOptionPayloadType(sourceType)
    val checkSuffix = if (payloadTy != null && payloadTy != "*" && payloadTy != "out Any?") "" else "<*>"
    val valueAccess = if (checkSuffix.isEmpty()) "tryResult.value" else "tryResult.unwrap()"
    return "when (val tryResult = $expression) { is $optName.Some$checkSuffix -> $valueAccess; is $optName.None$checkSuffix -> $returnKeyword $noneReturnExpr }"
}
