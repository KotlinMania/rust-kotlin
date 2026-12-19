package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.MetaParse
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.ReceiverKind
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.StaticMutability
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.Variant
import io.github.kotlinmania.syn.Visibility
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.parse2
import io.github.kotlinmania.procmacro2.Ident as PmIdent

internal data class RustPanicExpectation(
    val message: String?,
)

internal fun extractRustPanicExpectation(attrs: List<Attribute>): RustPanicExpectation? {
    val attribute = attrs.firstOrNull { it.path().isIdent("should_panic") } ?: return null
    val meta = attribute.meta
    if (meta is Meta.PathMeta) return RustPanicExpectation(null)
    val value =
        when (meta) {
            is Meta.NameValue -> meta.value
            is Meta.List -> {
                val cursor = RustTokenCursor(meta.tokens.clone().toList())
                val arguments =
                    if (cursor.size > 0 && cursor.punctCharAt(cursor.size - 1) == ',') {
                        cursor.trees.dropLast(1)
                    } else {
                        cursor.trees
                    }
                val expected = parse2(MetaParse::parse, TokenStream.fromTokenTrees(arguments)).getOrNull()
                if (expected is Meta.NameValue && expected.path.isIdent("expected")) {
                    expected.value
                } else {
                    return RustPanicExpectation(null)
                }
            }
            is Meta.PathMeta -> error("unreachable bare should_panic attribute")
        }
    val literal = (value as? Expr.Lit)?.lit as? Lit.Str ?: return RustPanicExpectation(null)
    return RustPanicExpectation(literal.value.value())
}

internal fun hasIgnoreTestAttribute(
    attrs: List<Attribute>,
    enabledCfgFlags: Set<String>,
): Boolean {
    for (attr in attrs) {
        if (attr.path().isIdent("ignore")) return true
        if (attr.path().isIdent("cfg_attr")) {
            val meta = attr.meta
            if (meta is Meta.List) {
                val cursor = RustTokenCursor(meta.tokens.clone().toList())
                val commaIdx = (0 until cursor.size).firstOrNull { cursor.punctCharAt(it) == ',' } ?: continue
                val condCursor = RustTokenCursor(cursor.trees.subList(0, commaIdx))
                if (condCursor.size != 1) continue
                val flag = condCursor.cleanIdentAt(0) ?: continue
                if (flag !in enabledCfgFlags) continue
                val payloadCursor = RustTokenCursor(cursor.trees.subList(commaIdx + 1, cursor.size))
                if (payloadCursor.size >= 1 && payloadCursor.cleanIdentAt(0) == "ignore") return true
            }
        }
    }
    return false
}

internal fun wrapRustPanicTestBody(
    body: String,
    indent: String,
    expectation: RustPanicExpectation,
): String =
    buildString {
        append("{\n")
        val expected = expectation.message
        if (expected != null) {
            append(indent).append("    val panic = kotlin.test.assertFails(block = fun() ").append(body).append(")\n")
            append(indent).append("    kotlin.test.assertTrue(panic.message?.contains(")
            append(renderKotlinDoubleQuotedString(expected)).append(") == true)\n")
        } else {
            append(indent).append("    kotlin.test.assertFails(block = fun() ").append(body).append(")\n")
        }
        append(indent).append('}')
    }

internal fun reserveUniqueSignature(
    scopeSignatures: MutableMap<String, Int>,
    key: String,
): Boolean {
    val seenCount = scopeSignatures[key] ?: 0
    scopeSignatures[key] = seenCount + 1
    return seenCount == 0
}

internal fun hasDeriveTrait(
    attrs: List<Attribute>,
    traitName: String,
): Boolean =
    attrs.any { attribute ->
        val derive = attribute.meta as? Meta.List ?: return@any false
        val lastSeg = derive.path.segments.last()
        if (lastSeg?.ident.toString() !in setOf("derive", "derive_const")) return@any false
        val cursor = RustTokenCursor(derive.tokens.clone().toList())
        (0 until cursor.size).any { cursor.identAt(it) == traitName }
    }

private fun KotlinJ2KEmitter.hasStandaloneCompanionExtensionImpl(typeName: String): Boolean {
    val itemsToCheck = TranslationSession.sharedModuleFile?.items.orEmpty() + file.items
    for (item in itemsToCheck) {
        if (item !is Item.Impl || itemHasDocOnlyCfg(item) || item.traitPath != null) continue
        if (extractAttachableDirectOwnerTypeName(item, itemsToCheck) != null) continue
        val selfPath = (unwrapSynType(item.selfType) as? SynType.Path)?.takeIf { it.qself == null && it.path.segments.len() == 1 }?.path
        val selfBase = selfPath?.firstKotlinTypeName()
        if (selfBase != typeName) continue
        if (item.items.any { m ->
                !implItemHasDocOnlyCfg(m) &&
                    ((m is ImplItem.Fn && m.sig.inputs.firstOrNull() !is FnArg.Receiver) || m is ImplItem.Const)
            }
        ) {
            return true
        }
    }
    return false
}

internal fun KotlinJ2KEmitter.beginItemHeaderAndVisibility(
    leadingTrivia: String,
    attrs: List<Attribute>,
    vis: Visibility,
    indent: String,
    isLocalItem: Boolean = false,
): Pair<StringBuilder, String> {
    val sb = StringBuilder()
    sb.append(leadingTrivia)
    sb.append(renderKDocFromAttributes(attrs, indent))
    val visStr = if (isLocalItem) "" else renderVisibility(vis)
    return sb to visStr
}

internal inline fun <R> KotlinJ2KEmitter.withSamHintScope(
    hint: String?,
    externAbi: Boolean = inExternAbiSignature,
    extraTraitAssocs: Collection<String>? = null,
    block: () -> R,
): R {
    val prevHint = currentSamNameHint
    val prevExternAbi = inExternAbiSignature
    val prevTraitAssocs = currentTraitAssocParamNames
    currentSamNameHint = hint
    inExternAbiSignature = externAbi
    if (extraTraitAssocs != null) {
        currentTraitAssocParamNames = prevTraitAssocs + extraTraitAssocs
    }
    return try {
        block()
    } finally {
        currentTraitAssocParamNames = prevTraitAssocs
        inExternAbiSignature = prevExternAbi
        currentSamNameHint = prevHint
    }
}

internal fun KotlinJ2KEmitter.renderImplSelfTypeForInspection(
    impl: Item.Impl,
    selfTypeName: String? = null,
): String =
    withSignatureInspectionDefScope {
        withGenericParamScope(impl.generics) {
            renderType(impl.selfType, selfTypeName)
        }
    }

internal inline fun <R> KotlinJ2KEmitter.withBoundedTypeScope(
    boundedType: String?,
    suppressAssocs: Boolean = suppressTraitAssocPlaceholders,
    allowStarSelfProjection: Boolean = this.allowStarSelfProjection,
    block: () -> R,
): R {
    val prevBounded = currentBoundedTypeName
    val prevSuppress = suppressTraitAssocPlaceholders
    val prevAllowStarSelf = this.allowStarSelfProjection
    currentBoundedTypeName = boundedType
    suppressTraitAssocPlaceholders = suppressAssocs
    this.allowStarSelfProjection = allowStarSelfProjection
    return try {
        block()
    } finally {
        currentBoundedTypeName = prevBounded
        suppressTraitAssocPlaceholders = prevSuppress
        this.allowStarSelfProjection = prevAllowStarSelf
    }
}

internal inline fun <R> KotlinJ2KEmitter.withOwnerSupertraitScope(
    superTraits: List<String>,
    ownerIsPublic: Boolean,
    includeReceiverlessMethods: Boolean = false,
    clearOverrides: Boolean = false,
    block: () -> R,
): R {
    val prevOverrideNames = currentStructOverrideMethodNames
    val prevOverrideArities = currentStructOverrideMethodArities
    val prevSuperTraitBases = currentAttachedStructSuperTraitBaseNames
    val prevAbstractConstSpecs = currentStructAbstractConstSpecs
    val prevAbstractReceiverlessFns = currentStructAbstractReceiverlessFnNames
    if (clearOverrides) {
        currentStructOverrideMethodNames = emptySet()
        currentStructOverrideMethodArities = emptySet()
        currentAttachedStructSuperTraitBaseNames = emptySet()
        currentStructAbstractConstSpecs = emptyMap()
        currentStructAbstractReceiverlessFnNames = emptySet()
    } else {
        val specs =
            collectLocalSupertraitMemberSpecs(
                superTraits,
                includeReceiverlessMethods = includeReceiverlessMethods,
                ownerIsPublic = ownerIsPublic,
            )
        currentStructOverrideMethodNames = specs.methodNames
        currentStructOverrideMethodArities = specs.methodArities
        currentAttachedStructSuperTraitBaseNames =
            superTraits.mapTo(linkedSetOf()) { it.simpleKotlinTypeName() }
        currentStructAbstractConstSpecs = specs.abstractConstSpecs
        currentStructAbstractReceiverlessFnNames = specs.abstractReceiverlessFnNames
    }
    return try {
        block()
    } finally {
        currentStructOverrideMethodNames = prevOverrideNames
        currentStructOverrideMethodArities = prevOverrideArities
        currentAttachedStructSuperTraitBaseNames = prevSuperTraitBases
        currentStructAbstractConstSpecs = prevAbstractConstSpecs
        currentStructAbstractReceiverlessFnNames = prevAbstractReceiverlessFns
    }
}

/** Runs [block] where the constant parameters of [generics] are in scope. */
internal inline fun <R> KotlinJ2KEmitter.withConstParamScope(generics: Generics, block: () -> R): R {
    val outer = activeConstParamNames
    activeConstParamNames = outer + collectGenericConstParamNames(generics)
    return try {
        block()
    } finally {
        activeConstParamNames = outer
    }
}

internal inline fun <R> KotlinJ2KEmitter.withGenericParamScope(
    generics: Generics,
    extraTypeParams: Collection<String> = emptySet(),
    extraTraitAssocs: Collection<String> = emptySet(),
    block: () -> R,
): R {
    val prevTypeParams = activeTypeParamNames
    val prevConstParams = activeConstParamNames
    val prevTraitAssoc = currentTraitAssocParamNames
    val prevAssocParamNameByOwner = currentAssocParamNameByOwner
    val prevBoundTraitPaths = currentTypeParamBoundTraitPaths
    activeTypeParamNames = prevTypeParams + collectGenericTypeParamNames(generics) + extraTypeParams
    activeConstParamNames = prevConstParams + collectGenericConstParamNames(generics)
    if (extraTraitAssocs.isNotEmpty()) {
        currentTraitAssocParamNames = prevTraitAssoc + extraTraitAssocs
    }
    val projectedBounds = projectedWhereTraitPaths(generics)
    if (projectedBounds.isNotEmpty()) {
        currentTypeParamBoundTraitPaths = prevBoundTraitPaths + projectedBounds
    }
    return try {
        block()
    } finally {
        activeConstParamNames = prevConstParams
        activeTypeParamNames = prevTypeParams
        currentTraitAssocParamNames = prevTraitAssoc
        currentAssocParamNameByOwner = prevAssocParamNameByOwner
        if (projectedBounds.isNotEmpty()) currentTypeParamBoundTraitPaths = prevBoundTraitPaths
    }
}

/**
 * Reusable OOP state snapshot and scope lifecycle guard for function/method AST rendering on [KotlinJ2KEmitter].
 */
internal class FunctionRenderScopeSnapshot private constructor(
    private val emitter: KotlinJ2KEmitter,
    private val updateEnclosingFunctionName: Boolean,
    private val resetHasherState: Boolean,
) {
    private val prevClosureLabel = emitter.currentClosureLabel
    private val prevLoopBreakLabel = emitter.currentLoopBreakLabel
    private val prevLabeledLoopValueBreakLabels = emitter.currentLabeledLoopValueBreakLabels
    private val prevLabeledLoopBreakLabels = emitter.currentLabeledLoopBreakLabels
    private val prevEnclosingFn = emitter.currentEnclosingFunctionName
    private val prevEnclosingRet = emitter.currentEnclosingReturnRenderedType
    private val prevEnclosingSynRet = emitter.currentEnclosingReturnSynType
    private val prevEnclosingFmtResult = emitter.currentEnclosingReturnsFmtResult
    private val prevTailExpectsUnitResultOk = emitter.currentTailExpectsUnitResultOk
    private val prevMutableListLocals = emitter.currentMutableListLocals
    private val prevVecLocals = emitter.currentVecLocals
    private val prevDequeLocals = emitter.currentDequeLocals
    private val prevIterableLocals = emitter.currentIterableLocals
    private val prevSourceParameterTypes = emitter.currentSourceParameterTypes
    private val prevTypedLocals = emitter.currentTypedLocals
    private val prevRefTypedLocals = emitter.currentRefTypedLocals
    private val prevDefaultPrimitiveLitLocals = emitter.currentDefaultPrimitiveLitLocals
    private val prevWitnessedBounds = emitter.currentWitnessedTraitBounds
    private val prevTypeParamBounds = emitter.currentTypeParamTraitBounds
    private val prevTypeParamAssocBindings = emitter.currentTypeParamAssocBindings
    private val prevTypeParamBoundTraitPaths = emitter.currentTypeParamBoundTraitPaths
    private val prevHasherState = emitter.currentHasherStateParam
    private val prevNullableLocals = emitter.currentNullableLocals
    private val prevSmartCastLocals = emitter.currentSmartCastNonNullLocals
    private val prevTypeParams = emitter.activeTypeParamNames
    private val prevConstParams = emitter.activeConstParamNames
    private val prevTraitAssoc = emitter.currentTraitAssocParamNames
    private val prevAssocParamNameByOwner = emitter.currentAssocParamNameByOwner
    private val prevSubst = emitter.substitutedTypeParamTypes
    private val prevIntoSubstTps = emitter.currentIntoSubstitutedTypeParams
    private val prevIntoSubstParams = emitter.currentIntoSubstitutedParams
    private val prevWitnesses = emitter.currentTypeParamWitnessCalls
    private val prevSharedBorrowRecv = emitter.currentReceiverIsSharedBorrow
    private val prevMutBorrowRecv = emitter.currentReceiverIsMutBorrow
    private val prevAddressableLocals = emitter.currentAddressableLocals
    private val prevStackMutRefLocals = emitter.currentStackMutRefLocals
    private val prevSlicePointerAliases = emitter.currentSlicePointerAliases
    private val prevMutListIterLocals = emitter.currentMutListIterLocals
    private val prevMutIterElemToIter = emitter.currentMutIterElemToIter
    private val prevBoxedResultLocals = emitter.currentBoxedResultLocals

    private fun activate(
        sig: Signature,
        selfTypeName: String?,
        ownerGenerics: Generics?,
        implGenerics: Generics?,
    ) {
        emitter.currentClosureLabel = null
        emitter.currentLoopBreakLabel = null
        emitter.currentLabeledLoopValueBreakLabels = emptyMap()
        emitter.currentLabeledLoopBreakLabels = emptyMap()
        if (updateEnclosingFunctionName) {
            emitter.currentEnclosingFunctionName = rustFunctionIdentToKotlin(sig.ident.toString())
        }
        emitter.currentEnclosingReturnRenderedType = null
        emitter.currentEnclosingReturnSynType = null
        val firstInput = sig.inputs.toList().firstOrNull()
        val firstReceiverRef = (firstInput as? FnArg.Receiver)?.kind as? ReceiverKind.Reference
        emitter.currentReceiverIsSharedBorrow = firstReceiverRef?.let { it.mutability == null } == true
        emitter.currentReceiverIsMutBorrow = firstReceiverRef?.let { it.mutability != null } == true
        emitter.currentRefTypedLocals = emptySet()
        emitter.currentDefaultPrimitiveLitLocals = emptySet()
        emitter.currentMutableListLocals = emptySet()
        emitter.currentVecLocals = emptySet()
        emitter.currentDequeLocals = emptySet()
        emitter.currentIterableLocals = emptySet()
        emitter.currentSourceParameterTypes = emptyMap()
        emitter.currentTypedLocals = emitter.currentBlockStaticConstTypedLocals
        emitter.currentWitnessedTraitBounds = emptyMap()
        emitter.currentTypeParamTraitBounds = emptyMap()
        emitter.currentTypeParamAssocBindings = if (emitter.currentEnclosingTraitDecl != null) prevTypeParamAssocBindings else emptyMap()
        emitter.currentTypeParamBoundTraitPaths = emptyMap()
        if (resetHasherState) emitter.currentHasherStateParam = null
        emitter.currentNullableLocals = emptySet()
        emitter.currentSmartCastNonNullLocals = emptySet()
        emitter.currentIntoSubstitutedParams = emptySet()
        val combinedTypeParams =
            prevTypeParams +
                emitter.collectGenericTypeParamNames(ownerGenerics) +
                emitter.collectGenericTypeParamNames(implGenerics) +
                emitter.collectGenericTypeParamNames(sig.generics)
        emitter.activeTypeParamNames = combinedTypeParams
        val preCombinedParams =
            mergeGenericParamsWithImplBounds(
                base = emitter.mergeGenericParams(ownerGenerics, sig.generics, includeOwnerParams = true),
                implGenerics = if (implGenerics != null && implGenerics !== ownerGenerics) implGenerics else null,
            )
        val preLiftedSpec =
            emitter.liftDisambiguatedAssocTypesFromBounds(
                combinedParams = preCombinedParams,
                ownerWhere = ownerGenerics?.whereClause,
                fnWhere = sig.generics.whereClause,
                implWhere = if (implGenerics !== ownerGenerics) implGenerics?.whereClause else null,
                ownerTypeSimpleName = selfTypeName?.simpleKotlinTypeName(),
            )
        if (preLiftedSpec.byOwnerAndAssoc.isNotEmpty()) {
            emitter.currentAssocParamNameByOwner = prevAssocParamNameByOwner + preLiftedSpec.byOwnerAndAssoc
        }
        val intoSubstTps = linkedSetOf<String>()
        val mergedSubsts =
            buildMap {
                if (implGenerics != null) {
                    putAll(
                        emitter.extractFnTraitSubstitutions(
                            implGenerics.params.toList(),
                            implGenerics.whereClause,
                            selfTypeName,
                            intoSubstTps,
                        ),
                    )
                }
                val sigGenerics = sig.generics
                putAll(
                    emitter.extractFnTraitSubstitutions(
                        sigGenerics.params.toList(),
                        sigGenerics.whereClause,
                        selfTypeName,
                        intoSubstTps,
                    ),
                )
            }
        if (mergedSubsts.isNotEmpty()) {
            emitter.substitutedTypeParamTypes = prevSubst + mergedSubsts
        }
        emitter.currentIntoSubstitutedTypeParams = prevIntoSubstTps + intoSubstTps
        emitter.activeTypeParamNames = combinedTypeParams - emitter.substitutedTypeParamTypes.keys
        emitter.activeConstParamNames =
            prevConstParams +
            emitter.collectGenericConstParamNames(ownerGenerics) +
            emitter.collectGenericConstParamNames(implGenerics) +
            emitter.collectGenericConstParamNames(sig.generics)
        emitter.scopeBuilder.enterDef()
    }

    fun restore() {
        emitter.scopeBuilder.exitDef()
        emitter.currentClosureLabel = prevClosureLabel
        emitter.currentLoopBreakLabel = prevLoopBreakLabel
        emitter.currentLabeledLoopValueBreakLabels = prevLabeledLoopValueBreakLabels
        emitter.currentLabeledLoopBreakLabels = prevLabeledLoopBreakLabels
        if (updateEnclosingFunctionName) emitter.currentEnclosingFunctionName = prevEnclosingFn
        emitter.currentEnclosingReturnRenderedType = prevEnclosingRet
        emitter.currentEnclosingReturnSynType = prevEnclosingSynRet
        emitter.currentEnclosingReturnsFmtResult = prevEnclosingFmtResult
        emitter.currentTailExpectsUnitResultOk = prevTailExpectsUnitResultOk
        emitter.currentMutableListLocals = prevMutableListLocals
        emitter.currentVecLocals = prevVecLocals
        emitter.currentDequeLocals = prevDequeLocals
        emitter.currentIterableLocals = prevIterableLocals
        emitter.currentSourceParameterTypes = prevSourceParameterTypes
        emitter.currentTypedLocals = prevTypedLocals
        emitter.currentRefTypedLocals = prevRefTypedLocals
        emitter.currentDefaultPrimitiveLitLocals = prevDefaultPrimitiveLitLocals
        emitter.currentWitnessedTraitBounds = prevWitnessedBounds
        emitter.currentTypeParamTraitBounds = prevTypeParamBounds
        emitter.currentTypeParamAssocBindings = prevTypeParamAssocBindings
        emitter.currentTypeParamBoundTraitPaths = prevTypeParamBoundTraitPaths
        if (resetHasherState) emitter.currentHasherStateParam = prevHasherState
        emitter.currentNullableLocals = prevNullableLocals
        emitter.currentSmartCastNonNullLocals = prevSmartCastLocals
        emitter.activeConstParamNames = prevConstParams
        emitter.activeTypeParamNames = prevTypeParams
        emitter.currentTraitAssocParamNames = prevTraitAssoc
        emitter.currentAssocParamNameByOwner = prevAssocParamNameByOwner
        emitter.substitutedTypeParamTypes = prevSubst
        emitter.currentIntoSubstitutedTypeParams = prevIntoSubstTps
        emitter.currentIntoSubstitutedParams = prevIntoSubstParams
        emitter.currentTypeParamWitnessCalls = prevWitnesses
        emitter.currentReceiverIsSharedBorrow = prevSharedBorrowRecv
        emitter.currentReceiverIsMutBorrow = prevMutBorrowRecv
        emitter.currentAddressableLocals = prevAddressableLocals
        emitter.currentStackMutRefLocals = prevStackMutRefLocals
        emitter.currentSlicePointerAliases = prevSlicePointerAliases
        emitter.currentMutListIterLocals = prevMutListIterLocals
        emitter.currentMutIterElemToIter = prevMutIterElemToIter
        emitter.currentBoxedResultLocals = prevBoxedResultLocals
    }

    companion object {
        fun enter(
            emitter: KotlinJ2KEmitter,
            sig: Signature,
            selfTypeName: String?,
            ownerGenerics: Generics?,
            implGenerics: Generics?,
            updateEnclosingFunctionName: Boolean,
            resetHasherState: Boolean,
        ): FunctionRenderScopeSnapshot =
            FunctionRenderScopeSnapshot(emitter, updateEnclosingFunctionName, resetHasherState).also {
                it.activate(sig, selfTypeName, ownerGenerics, implGenerics)
            }
    }
}

internal inline fun <R> KotlinJ2KEmitter.withFunctionRenderScope(
    sig: Signature,
    selfTypeName: String?,
    ownerGenerics: Generics? = null,
    implGenerics: Generics? = null,
    updateEnclosingFunctionName: Boolean = true,
    resetHasherState: Boolean = false,
    block: () -> R,
): R {
    val snapshot =
        FunctionRenderScopeSnapshot.enter(
            emitter = this,
            sig = sig,
            selfTypeName = selfTypeName,
            ownerGenerics = ownerGenerics,
            implGenerics = implGenerics,
            updateEnclosingFunctionName = updateEnclosingFunctionName,
            resetHasherState = resetHasherState,
        )
    return try {
        block()
    } finally {
        snapshot.restore()
    }
}

/** Whether the constant or static [rawName] is in one of the files that need each other while they are initialized. */
internal fun KotlinJ2KEmitter.isInInitializationCycle(
    rawName: String,
    value: Expr,
): Boolean = value !is Expr.Lit && expressionTypes?.isInInitializationCycle(rawName) == true

internal fun KotlinJ2KEmitter.shouldEmitConstAsComputedGetter(renderedType: String): Boolean {
    val head =
        renderedType
            .removeSuffix("?")
            .trim()
            .headKotlinTypePath()
            .simpleKotlinTypeName()
    if (head.isEmpty() || head in inspector.enumTypeNames || head in inspector.declaredTraitsByName) return false
    if (head.startsWith("Atomic") || head == "LocalKey" || head == "OnceLock") return false
    val localStructFields = inspector.structFieldNamesByType[head]
    return localStructFields != null && localStructFields.isNotEmpty()
}

private fun KotlinJ2KEmitter.renderConstOrStaticItem(
    leadingTrivia: String,
    attrs: List<Attribute>,
    vis: Visibility,
    rawIdent: String,
    ty: SynType,
    expr: Expr,
    declKeyword: String,
    indent: String,
    scopeSignatures: MutableMap<String, Int>,
    isLocalItem: Boolean,
    isConstItem: Boolean = false,
): String {
    val (headerSb, visStr) = beginItemHeaderAndVisibility(leadingTrivia, attrs, vis, indent, isLocalItem)
    val cleanRaw = rawIdent.removePrefix("r#")
    val baseName =
        if (!isLocalItem) {
            inspector.declaredConstNames[cleanRaw] ?: rustConstIdentToKotlin(rawIdent)
        } else {
            rustConstIdentToKotlin(rawIdent)
        }
    val renderedTy = renderType(ty, selfTypeName = null)
    val numKind = resolveNumericKind(renderedTy)
    val prevParseTarget = currentExpectedParseTargetType
    val prevInConstItemInit = inConstItemInit
    currentExpectedParseTargetType = renderedTy
    if (isConstItem) inConstItemInit = true
    scopeBuilder.enterDef()
    val initExpr =
        try {
            renderTypedNumericInitializer(expr, numKind, indent, selfTypeName = null)
        } finally {
            scopeBuilder.exitDef()
            inConstItemInit = prevInConstItemInit
            currentExpectedParseTargetType = prevParseTarget
        }
    val name =
        if (isLocalItem) {
            val resolved =
                scopeBuilder.resolveLocalKotlinName(cleanRaw)
                    ?: disambiguateName(baseName, scopeSignatures)
            currentTypedLocals = currentTypedLocals + (resolved to renderedTy)
            resolved
        } else {
            disambiguateName(baseName, scopeSignatures)
        }
    return KotlinDeclarationEmitter(baseIndent = indent)
        .emitPropertyOrConst(
            leadingHeader = headerSb.toString(),
            visibilityPrefix = visStr,
            declKeyword = declKeyword,
            name = name,
            typeText = renderedTy,
            initializerExpr = initExpr,
            multilineBatchIndent = headerContext.isBatchCrateOutput,
            // A constant that is another module's one of the same name is read there, where it is read.
            useComputedGetter = isConstItem && !isLocalItem && ((expr as? Expr.Path)?.path?.lastCleanIdent() == cleanRaw || shouldEmitConstAsComputedGetter(renderedTy)),
            isLazy = declKeyword == "val " && !isLocalItem && renderedTy != "Unit" && isInInitializationCycle(cleanRaw, expr),
        ).render()
}

internal fun KotlinJ2KEmitter.renderItemConst(
    item: Item.Const,
    indent: String,
    scopeSignatures: MutableMap<String, Int>,
    isLocalItem: Boolean = false,
): String {
    val rawIdent = item.ident.toString()
    if (rawIdent == "_") {
        val expr = item.expr
        val renderedTy = renderType(item.ty, selfTypeName = null).ifBlank { "Unit" }
        if (expr is Expr.BlockExpr) {
            val blockStmts = expr.block.stmts
            val itemParts =
                blockStmts.mapNotNull { stmt ->
                    if (stmt is Stmt.ItemStmt) {
                        val rendered = renderItem(stmt.item, indent, emptyMap(), isLocalItem = isLocalItem, scopeSignatures = scopeSignatures)
                        rendered.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                }
            val nonItemStmts = blockStmts.filter { it !is Stmt.ItemStmt }
            val nonItemRendered =
                if (nonItemStmts.isNotEmpty()) {
                    val innerIndent = if (isLocalItem) indent else "$indent    "
                    nonItemStmts.mapNotNull { stmt ->
                        renderStmt(stmt, indent = innerIndent, selfTypeName = null, isTailReturn = false).takeIf { it.isNotBlank() }
                    }
                } else {
                    emptyList()
                }
            val nonItemPart =
                if (nonItemRendered.isEmpty()) {
                    null
                } else if (isLocalItem) {
                    nonItemRendered.joinToString("\n")
                } else {
                    val start = item.ident.span().start()
                    val checkName = disambiguateName("constCheckL${start.line}C${start.column}", scopeSignatures)
                    val bodyLines = nonItemRendered.joinToString("\n")
                    "${indent}private val $checkName: $renderedTy =\n$indent    run {\n$bodyLines\n$indent    }"
                }
            return (itemParts + listOfNotNull(nonItemPart)).joinToString("\n\n")
        }
        if (unwrapParenOrGroupExpr(expr).let { it is Expr.Tuple && it.elems.isEmpty() }) {
            return ""
        }
        val numKind = resolveNumericKind(renderedTy)
        val prevParseTarget = currentExpectedParseTargetType
        val prevInConstItemInit = inConstItemInit
        currentExpectedParseTargetType = renderedTy
        inConstItemInit = true
        scopeBuilder.enterDef()
        val renderedExpr =
            try {
                renderTypedNumericInitializer(expr, numKind, indent, selfTypeName = null).trim()
            } finally {
                scopeBuilder.exitDef()
                inConstItemInit = prevInConstItemInit
                currentExpectedParseTargetType = prevParseTarget
            }
        if (renderedExpr.isBlank() || renderedExpr == "Unit") return ""
        return if (isLocalItem) {
            "$indent$renderedExpr"
        } else {
            val start = item.ident.span().start()
            val checkName = disambiguateName("constCheckL${start.line}C${start.column}", scopeSignatures)
            "${indent}private val $checkName: $renderedTy = $renderedExpr"
        }
    }
    return renderConstOrStaticItem(
        leadingTrivia = renderLeadingTrivia(item, indent),
        attrs = item.attrs,
        vis = item.vis,
        rawIdent = rawIdent,
        ty = item.ty,
        expr = item.expr,
        declKeyword = "val ",
        indent = indent,
        scopeSignatures = scopeSignatures,
        isLocalItem = isLocalItem,
        isConstItem = true,
    )
}

internal fun KotlinJ2KEmitter.collectUnhoistableLocalIdents(
    localItems: Collection<Item>,
    extraExcludedIdents: Set<String> = emptySet(),
): Set<String> {
    val out = linkedSetOf<String>()
    out.addAll(activeTypeParamNames)
    out.addAll(extraExcludedIdents)
    for (localName in currentTypedLocals.keys) {
        if (localName !in currentBlockStaticConstTypedLocals && localName !in inspector.declaredConstNames.values) {
            out += localName
        }
    }
    for (item in localItems) {
        when (item) {
            is Item.Struct -> out += rustTypeIdentToKotlin(item.ident.toString())
            is Item.Enum -> out += rustTypeIdentToKotlin(item.ident.toString())
            is Item.Union -> out += rustTypeIdentToKotlin(item.ident.toString())
            is Item.ItemType -> out += rustTypeIdentToKotlin(item.ident.toString())
            is Item.Fn -> out += rustFunctionIdentToKotlin(item.sig.ident.toString())
            is Item.Const -> {
                val raw = item.ident.toString().removePrefix("r#")
                if (raw != "_") out += rustConstIdentToKotlin(raw)
            }
            else -> {}
        }
    }
    return out
}

internal fun KotlinJ2KEmitter.tryHoistLocalStaticItem(
    item: Item.Static,
    unhoistableLocalIdents: Set<String>,
): Pair<String, String>? {
    val rawIdent = item.ident.toString()
    val cleanRaw = rawIdent.removePrefix("r#")
    if (cleanRaw == "_") return null
    val renderedTy = renderType(item.ty, selfTypeName = null)
    if (renderedTy.isBlank()) return null
    val numKind = resolveNumericKind(renderedTy)
    val prevParseTarget = currentExpectedParseTargetType
    currentExpectedParseTargetType = renderedTy
    scopeBuilder.enterDef()
    val initExpr =
        try {
            renderTypedNumericInitializer(item.expr, numKind, indent = "", selfTypeName = null)
        } finally {
            scopeBuilder.exitDef()
            currentExpectedParseTargetType = prevParseTarget
        }
    val usedIdents = KotlinTokenWalker("$renderedTy\n$initExpr").collectFilteredIdentifiers()
    if (usedIdents.any { it in unhoistableLocalIdents }) return null
    val baseName = rustConstIdentToKotlin(rawIdent)
    val reservedTopLevel =
        buildSet {
            addAll(inspector.declaredConstNames.values)
            addAll(inspector.declaredTypeNames)
            addAll(synthesizedSamDeclarations.keys)
        }
    val ktName =
        if (baseName !in reservedTopLevel && (topLevelSignatureCounts[baseName] ?: 0) == 0) {
            topLevelSignatureCounts[baseName] = 1
            baseName
        } else {
            val start = item.ident.span().start()
            var candidate = "${baseName}L${start.line}C${start.column}"
            while (candidate in reservedTopLevel || (topLevelSignatureCounts[candidate] ?: 0) > 0) {
                candidate = disambiguateName(candidate, topLevelSignatureCounts)
            }
            topLevelSignatureCounts[candidate] = 1
            candidate
        }
    val declKeyword = if (item.mutability is StaticMutability.Mut) "var " else "val "
    val declText =
        KotlinDeclarationEmitter(baseIndent = "")
            .emitPropertyOrConst(
                leadingHeader = renderLeadingTrivia(item, "") + renderKDocFromAttributes(item.attrs, ""),
                visibilityPrefix = "private ",
                declKeyword = declKeyword,
                name = ktName,
                typeText = renderedTy,
                initializerExpr = initExpr,
                multilineBatchIndent = headerContext.isBatchCrateOutput,
                useComputedGetter = false,
                isLazy = declKeyword == "val " && renderedTy != "Unit" && isInInitializationCycle(cleanRaw, item.expr),
            ).render()
    synthesizedSamDeclarations["localStatic:$ktName"] = declText
    return ktName to renderedTy
}

internal fun KotlinJ2KEmitter.renderItemStatic(
    item: Item.Static,
    indent: String,
    scopeSignatures: MutableMap<String, Int>,
    isLocalItem: Boolean = false,
): String =
    renderConstOrStaticItem(
        leadingTrivia = renderLeadingTrivia(item, indent),
        attrs = item.attrs,
        vis = item.vis,
        rawIdent = item.ident.toString(),
        ty = item.ty,
        expr = item.expr,
        declKeyword = if (item.mutability is StaticMutability.Mut) "var " else "val ",
        indent = indent,
        scopeSignatures = scopeSignatures,
        isLocalItem = isLocalItem,
        isConstItem = false,
    )

internal fun KotlinJ2KEmitter.renderItemType(
    item: Item.ItemType,
    indent: String,
    scopeSignatures: MutableMap<String, Int>,
    isLocalItem: Boolean = false,
): String {
    if (isLocalItem || isExternalIdentityTypeReexportAlias(item, headerContext.selfCrateAliases, inspector.localInlineModuleNames)) {
        return ""
    }
    // The associated target depends on the applied Rust type argument. Each use
    // specializes the alias to its concrete Kotlin type.
    if (item.projectedTypeAliasSpec() != null) return ""
    val name = rustTypeIdentToKotlin(item.ident.toString())
    if (!reserveUniqueSignature(scopeSignatures, "typealias:$name")) return ""

    val sb = StringBuilder()
    sb.append(renderLeadingTrivia(item, indent))
    sb.append(renderKDocFromAttributes(item.attrs, indent))
    val vis = if (headerContext.rawAbiMode || headerContext.finalClasses) "public " else renderVisibility(item.vis)
    val typeParams = renderTypeParameters(item.generics, selfTypeName = name)
    sourceStorageAlias(item)?.let { declaration ->
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        for (sym in listOf("$coreNs.ptr.MutPtr", "$coreNs.mem.TypeLayout", "$coreNs.mem.allocateNativeCell")) {
            CoreIntrinsicLowering.registerCoreImport(this, sym)
        }
        val field = requireNotNull(sourceTransparentField(declaration, declaration.ident.toString()))
        val fieldType = renderType(sourceStorageAliasField(item, declaration), name)
        val target = renderType(item.ty, name)
        val aliasDefaultLayout =
            primitiveTypeLayoutExpression(fieldType) ?: run {
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.NativeHandleTypeLayout")
                "NativeHandleTypeLayout()"
            }
        sb.append("${indent}${vis}class $name$typeParams(fieldStorage: MutPtr<$fieldType>, fieldLayout: TypeLayout<$fieldType> = $aliasDefaultLayout) : $target(fieldStorage, fieldLayout) {\n")
        sb.append("$indent    public constructor(${field.first}: $fieldType, fieldLayout: TypeLayout<$fieldType> = $aliasDefaultLayout) : this(allocateNativeCell(${field.first}, fieldLayout), fieldLayout)\n")
        sb.append("$indent    public companion object\n$indent}")
        return sb.toString()
    }
    if (typeParams.isEmpty() && indent.isEmpty()) {
        val unwrappedTy = unwrapSynType(item.ty)
        if (unwrappedTy is SynType.FnPtr) {
            sb.append(renderBareFnSamInterface(vis, name, unwrappedTy, indent))
            return sb.toString()
        }
        val optionBareFn = extractOptionBareFn(unwrappedTy)
        if (optionBareFn != null) {
            val samName = "${name}Fn"
            if (samName !in inspector.declaredTypeNames && samName !in synthesizedSamDeclarations) {
                inspector.declaredTypeNames += samName
                sb.append(renderBareFnSamInterface(vis, samName, optionBareFn, indent)).append("\n\n")
            }
            sb.append("${indent}${vis}typealias $name = $samName?")
            return sb.toString()
        }
    }
    val rawIdent = item.ident.toString().removePrefix("r#")
    val rhs = renderTypeAliasRhs(rawIdent = rawIdent, ktName = name, ty = item.ty, hasTypeParams = typeParams.isNotEmpty())
    val aliasTpNames = item.generics.kotlinTypeParamNames().toSet()
    val rhsProjectsTypeParam = '.' in rhs && rhs.substringBefore('.').trim() in aliasTpNames
    if (rhs.isEmpty() || rhs == name || rhs == "$name$typeParams" || rhsProjectsTypeParam) {
        inspector.declaredTypeNames.remove(name)
        return ""
    }
    return KotlinDeclarationEmitter(baseIndent = indent)
        .emitTypeAliasDeclaration(
            leadingHeader = sb.toString(),
            visibilityPrefix = vis,
            name = name,
            typeParamsSuffix = typeParams,
            rhsType = rhs,
        ).render()
}

private val LIBC_C_PRIMITIVE_RAW_NAMES =
    setOf(
        "c_char",
        "c_schar",
        "c_uchar",
        "c_short",
        "c_ushort",
        "c_int",
        "c_uint",
        "c_long",
        "c_ulong",
        "c_longlong",
        "c_ulonglong",
        "c_float",
        "c_double",
    )

internal fun KotlinJ2KEmitter.renderTypeAliasRhs(
    rawIdent: String,
    ktName: String,
    ty: SynType,
    hasTypeParams: Boolean,
): String {
    if (!headerContext.rawAbiMode &&
        !hasTypeParams &&
        headerContext.projectNamespace == FfiInteropCollector.resolveLibcNamespace(headerContext) &&
        rawIdent in LIBC_C_PRIMITIVE_RAW_NAMES &&
        singleUnqualifiedPathIdent(unwrapSynType(ty)) in PRIMITIVE_TYPE_NAMES
    ) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        return "$coreNs.ffi.primitives.$ktName"
    }
    val isFfiAlias =
        headerContext.rawAbiMode ||
            ktName in inspector.ffiReferencedTypeNames ||
            rawIdent in inspector.ffiReferencedTypeNames
    return withSamHintScope(hint = "${ktName}Callback", externAbi = inExternAbiSignature || isFfiAlias) {
        renderType(ty, selfTypeName = ktName)
    }
}

internal fun KotlinJ2KEmitter.renderItemFn(
    item: Item.Fn,
    indent: String,
    scopeSignatures: MutableMap<String, Int>,
    isLocalItem: Boolean = false,
): String {
    val isTest = !isLocalItem && hasTestAttribute(item.attrs)
    val platform = cfgModuleEmission?.takeIf { !isLocalItem && item.sig.cleanFnName() in it.dispatcher.functions }
    if (!isLocalItem && !isTest && platform !is CfgModuleEmission.Common) recordFunctionCalledByC(item)
    val vis =
        when {
            isLocalItem -> ""
            isTest -> "public "
            item.vis is Visibility.Inherited -> "internal "
            else -> renderVisibility(item.vis)
        }
    return withFunctionRenderScope(sig = item.sig, selfTypeName = null) {
        val sigHeader =
            renderFunctionSignature(
                sig = item.sig,
                visPrefix =
                    vis +
                        when (platform) {
                            is CfgModuleEmission.Common -> "expect "
                            is CfgModuleEmission.Actual -> "actual "
                            null -> ""
                        },
                openPrefix = "",
                selfTypeName = null,
                ownerGenerics = null,
                scopeSignatures = scopeSignatures,
                isInterfaceMethod = false,
                fnBlock = item.block,
            ) ?: return@withFunctionRenderScope ""
        val sb = StringBuilder()
        sb.append(renderLeadingTrivia(item, indent))
        sb.append(renderKDocFromAttributes(item.attrs, indent))
        if (isTest) {
            if (hasIgnoreTestAttribute(item.attrs, headerContext.cfgTargetProfile?.enabledCfgFlags.orEmpty())) {
                sb.append(indent).append("// Rust #[ignore]: omitted from default test execution\n")
            } else {
                sb.append(indent).append("@kotlin.test.Test\n")
            }
        }
        val returnedByTest = currentEnclosingReturnRenderedType.takeIf { isTest && usesTaggedCoreResult() && it !in setOf(null, "Unit", "Nothing") }
        if (returnedByTest == null) sb.append(indent).append(sigHeader)
        if (platform is CfgModuleEmission.Common) return@withFunctionRenderScope sb.toString()
        val fnBlock = item.block
        val retType = extractReturnSynType(item.sig.output)
        val panicExpectation = if (isTest) extractRustPanicExpectation(item.attrs) else null
        val bodyIndent = if (panicExpectation == null && returnedByTest == null) indent else "$indent    "
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val rawFnIdent = item.sig.cleanFnName()
        val canHoistScopeObject =
            allowScopeObjectHoisting &&
                !headerContext.isDocExample &&
                !isLocalItem &&
                item.sig.generics.params
                    .none { it is GenericParam.TypeParam } &&
                item.sig.inputs.none { it is FnArg.Receiver } &&
                (
                    (
                        indent.isEmpty() &&
                            blockHasHoistableTypeOrImplDecls(fnBlock) &&
                            (
                                isTest ||
                                    headerContext.portLintDirective == "tests" ||
                                    fnBlock.stmts.any { s ->
                                        s is Stmt.ItemStmt &&
                                            !itemHasDocOnlyCfg(s.item) &&
                                            (s.item is Item.Enum || s.item is Item.Trait)
                                    }
                            )
                    ) ||
                        blockHasLocalReifiedInlineFn(fnBlock, collectSignatureRawParamNames(item.sig))
                )
        val memHookParam =
            if (!isLocalItem &&
                !headerContext.rawAbiMode &&
                headerContext.packageName == "$coreNs.mem" &&
                item.sig.inputs.len() == 1 &&
                retType == null &&
                rawFnIdent in setOf("drop", "forget")
            ) {
                sigHeader.substringAfterLast('(').substringBefore(':').trim().takeIf {
                    it.isNotEmpty() && it.all { ch -> ch.isLetterOrDigit() || ch == '_' }
                }
            } else {
                null
            }
        val body =
            if (canHoistScopeObject) {
                val outerParamRaws = collectSignatureRawParamNames(item.sig)
                val hoistedItems = mutableListOf<Item>()
                val bodyStmts = mutableListOf<Stmt>()
                for (stmt in fnBlock.stmts) {
                    if (stmt is Stmt.ItemStmt && !itemHasDocOnlyCfg(stmt.item)) {
                        val innerItem = stmt.item
                        if (innerItem is Item.Fn && blockReferencesAnyRawIdent(innerItem.block, outerParamRaws)) {
                            bodyStmts += stmt
                        } else {
                            hoistedItems += innerItem
                        }
                    } else {
                        bodyStmts += stmt
                    }
                }
                val usedHoistedRawNames =
                    hoistedItems.mapNotNullTo(hashSetOf()) { inner ->
                        when (inner) {
                            is Item.Fn -> inner.sig.cleanFnName()
                            is Item.Const -> inner.ident.toString().removePrefix("r#")
                            is Item.Static -> inner.ident.toString().removePrefix("r#")
                            else -> null
                        }
                    }
                val runFnName = if ("run" in usedHoistedRawNames) "kmScopeRun" else "run"
                val baseScope = "${KotlinNamingPolicy.Default.toTypeIdentifier(rawFnIdent, allowRawAbi = false)}Scope"
                var scopeName = baseScope
                var suffix = 2
                while (scopeName in inspector.declaredTypeNames || !reserveUniqueSignature(topLevelSignatureCounts, "scopeobject:$scopeName")) {
                    scopeName = "$baseScope$suffix"
                    suffix++
                }
                inspector.declaredTypeNames += scopeName
                val runFn =
                    item.copy(
                        attrs = emptyList(),
                        vis = Visibility.Inherited,
                        sig = item.sig.copy(ident = PmIdent.new(runFnName, item.sig.ident.span())),
                        block = fnBlock.copy(stmts = bodyStmts),
                    )
                emitHoistedFunctionScopeObject(scopeName, hoistedItems, runFn)
                val paramNames = extractParamNamesFromKotlinSignatureHeader(sigHeader)
                val callExpr = "$scopeName.$runFnName(${paramNames.joinToString(", ")})"
                val callLine = if (retType != null && currentEnclosingReturnRenderedType != "Unit") "return $callExpr" else callExpr
                "{\n$bodyIndent    $callLine\n$bodyIndent}"
            } else if (memHookParam != null) {
                if (rawFnIdent == "drop") {
                    "{\n$bodyIndent    if ($memHookParam is AutoCloseable) $memHookParam.close()\n$bodyIndent}"
                } else {
                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.intrinsics.KmForgettableResource")
                    "{\n$bodyIndent    if ($memHookParam is KmForgettableResource) $memHookParam.disarmCleaner()\n$bodyIndent}"
                }
            } else {
                val externBody =
                    if (fnBlock.stmts.isEmpty()) {
                        renderRuleDrivenExternMethodBody(item.attrs, item.sig, fnBlock, selfTypeName = null, bodyIndent = bodyIndent)
                    } else {
                        null
                    }
                if (externBody != null) {
                    externBody
                } else {
                    val shadows = computeReassignedParamShadows(item.sig, fnBlock, "$bodyIndent    ", selfTypeName = null)
                    val heldParts = writtenHeldParts(item.sig, null)
                    val rendered =
                        renderBlock(
                            fnBlock,
                            bodyIndent,
                            selfTypeName = null,
                            returnType = retType,
                            leadingInjectedLines = shadows,
                            allowExpressionBody = panicExpectation == null && heldParts.isEmpty(),
                        )
                    putBackHeldParts(rendered, shadows, heldParts, fnBlock, bodyIndent)
                }
            }
        if (returnedByTest != null) {
            // Kotlin's test functions return nothing: a Rust test fails with the `Err` that it returns.
            val name = sigHeader.substringBefore('(').substringAfterLast(' ')
            sb.append(indent).append(sigHeader.substringBefore('(')).append("() {\n")
            sb
                .append(bodyIndent)
                .append(sigHeader.removePrefix(vis))
                .append(' ')
                .append(body)
            sb
                .append("\n")
                .append(bodyIndent)
                .append(name)
                .append("().unwrap()\n")
                .append(indent)
                .append('}')
            return@withFunctionRenderScope sb.toString()
        }
        sb.append(" ")
        sb.append(if (panicExpectation == null) body else wrapRustPanicTestBody(body, indent, panicExpectation))
        sb.toString()
    }
}

private fun KotlinJ2KEmitter.blockHasHoistableTypeOrImplDecls(block: Block): Boolean =
    block.stmts.any { stmt ->
        stmt is Stmt.ItemStmt &&
            !itemHasDocOnlyCfg(stmt.item) &&
            (
                stmt.item is Item.Struct ||
                    stmt.item is Item.Enum ||
                    stmt.item is Item.Union ||
                    stmt.item is Item.Trait ||
                    stmt.item is Item.Impl
            )
    }

private fun KotlinJ2KEmitter.blockHasLocalReifiedInlineFn(
    block: Block,
    outerParamRaws: Set<String>,
): Boolean =
    block.stmts.any { stmt ->
        val innerFn = (stmt as? Stmt.ItemStmt)?.item as? Item.Fn ?: return@any false
        if (itemHasDocOnlyCfg(innerFn) || blockReferencesAnyRawIdent(innerFn.block, outerParamRaws)) {
            return@any false
        }
        val tpNames =
            innerFn.sig.generics.params
                .toList()
                .filterIsInstance<GenericParam.TypeParam>()
                .mapTo(linkedSetOf()) { rustTypeIdentToKotlin(it.ident.toString()) }
        if (tpNames.isEmpty()) return@any false
        if (collectBodyReifiedTypeParams(innerFn.block, tpNames).isNotEmpty()) return@any true
        val retKt = extractReturnSynType(innerFn.sig.output)?.let { renderType(it, null).removeSuffix("?").trim() }
        tpNames.size == 1 && retKt in tpNames
    }

private fun collectSignatureRawParamNames(sig: Signature): Set<String> {
    val out = linkedSetOf<String>()
    val walker =
        object : Visit() {
            override fun visitPatIdent(p: io.github.kotlinmania.syn.Pat.Ident) {
                out += p.ident.toString().removePrefix("r#")
                super.visitPatIdent(p)
            }
        }
    sig.inputs
        .toList()
        .filterIsInstance<FnArg.Typed>()
        .forEach { walker.visitPat(it.patType.pat) }
    return out
}

private fun blockReferencesAnyRawIdent(block: Block, targets: Set<String>): Boolean {
    if (targets.isEmpty()) return false
    var found = false
    object : Visit() {
        override fun visitPath(p: Path) {
            if (found) return
            val first =
                p.segments
                    .toList()
                    .firstOrNull()
                    ?.ident
                    ?.toString()
                    ?.removePrefix("r#")
            if (first != null && first in targets) found = true
            super.visitPath(p)
        }
    }.visitBlock(block)
    return found
}

private fun extractParamNamesFromKotlinSignatureHeader(sigHeader: String): List<String> {
    val openIdx = sigHeader.indexOf('(')
    if (openIdx < 0) return emptyList()
    var depth = 0
    var closeIdx = -1
    for (i in openIdx until sigHeader.length) {
        when (sigHeader[i]) {
            '(' -> depth++
            ')' -> {
                depth--
                if (depth == 0) {
                    closeIdx = i
                    break
                }
            }
        }
    }
    if (closeIdx <= openIdx + 1) return emptyList()
    val inner = sigHeader.substring(openIdx + 1, closeIdx)
    return KotlinTokenWalker
        .splitTopLevelCommaList(inner)
        .mapNotNull { param ->
            param
                .substringBefore(':')
                .trim()
                .removePrefix("vararg ")
                .trim()
                .takeIf { it.isNotEmpty() }
        }
}

internal fun KotlinJ2KEmitter.unwrapPaddingSynType(ty: SynType): SynType {
    val u = unwrapSynType(ty)
    if (u is SynType.Path && u.qself == null && "Padding" !in inspector.declaredTypeNames) {
        val segs = u.path.segments.toList()
        val last = segs.lastOrNull()
        if (last?.ident?.toString() == "Padding") {
            val angle = last.arguments as? PathArguments.AngleBracketed
            val inner = angle?.args?.toList()?.firstNotNullOfOrNull { (it as? GenericArgument.TypeArg)?.type }
            if (inner != null) return unwrapPaddingSynType(inner)
        }
    }
    return u
}

internal fun KotlinJ2KEmitter.registerPtrDefaultImportIfNeeded(defaultExpr: String): String {
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    when {
        defaultExpr.startsWith("ConstPtr(") -> CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.ConstPtr")
        defaultExpr.startsWith("MutPtr(") -> CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.MutPtr")
    }
    return defaultExpr
}

internal fun KotlinJ2KEmitter.renderFallbackDefaultForRenderedType(renderedType: String): String {
    val clean = renderedType.trim()
    val simpleClean = clean.substringAfterLast('.')
    val aliasTarget = inspector.typeAliasTargets[simpleClean]?.let(this::unwrapPaddingSynType)
    if (aliasTarget is SynType.Array) {
        return renderStructFieldDefault(aliasTarget, renderType(aliasTarget, null), null)
    }
    if (!headerContext.rawAbiMode && aliasTarget is SynType.Ptr) {
        val ptrClass = if (aliasTarget.mutability is PointerMutability.Mut) "MutPtr" else "ConstPtr"
        return registerPtrDefaultImportIfNeeded("$ptrClass(0L)")
    }
    val scopedKeys = scopedAbiKeysForRenderedType(clean)
    if (isAlreadyNullableRenderedType(clean)) return "null"
    if (!headerContext.rawAbiMode && isCFnPtrType(clean)) {
        ffiCollector.cFnPtrImport(headerContext.packageName)?.let { CoreIntrinsicLowering.registerCoreImport(this, it) }
        return "$C_FN_PTR_TYPE.fromRawAddress(0L)"
    }
    when (clean.removePrefix("kotlin.")) {
        "Boolean" -> return "false"
        "Char" -> return "'\\u0000'"
        "String" -> return "\"\""
        "Unit" -> return "Unit"
    }
    when (resolveNumericKind(clean)) {
        NumericKind.I8, NumericKind.I16, NumericKind.I32 -> return "0"
        NumericKind.I64 -> return "0L"
        NumericKind.I128 -> return "I128()"
        NumericKind.U8, NumericKind.U16, NumericKind.U32 -> return "0u"
        NumericKind.U64 -> return "0uL"
        NumericKind.U128 -> return "U128()"
        NumericKind.ISIZE -> return "0.toIsize()"
        NumericKind.USIZE -> return "0u.toUsize()"
        NumericKind.F16 -> return "F16()"
        NumericKind.F32 -> return "0.0f"
        NumericKind.F64 -> return "0.0"
        NumericKind.F128 -> return "F128()"
        null -> {}
        else -> return requireNotNull(resolveNumericKind(clean)?.cNumber).zero
    }
    synthesizedSamDefaultsByName[clean]?.let { return it }
    val isLocallyDeclaredNominal =
        '.' !in clean &&
            (
                simpleClean in headerContext.moduleDeclaredNominalTypeNames ||
                    (simpleClean in inspector.declaredTypeNames && simpleClean !in inspector.typeAliasTargets)
            )
    if (!isLocallyDeclaredNominal) {
        for (key in scopedKeys) {
            headerContext.crateTypeAliasDefaults[key]?.let { def ->
                val resolved =
                    when {
                        '.' in clean && def == "$simpleClean()" -> "$clean()"
                        '.' in clean && def == "$simpleClean.default()" -> "$clean.default()"
                        else -> def
                    }
                return registerPtrDefaultImportIfNeeded(resolved)
            }
        }
    }
    val parsed = clean.asKotlinRenderedType()
    if (parsed != null && !parsed.isNullable) {
        if ((parsed.headPath == "Pair" || parsed.headPath == "kotlin.Pair") && parsed.arity == 2) {
            val (a, b) = parsed.typeArgs.map(::renderFallbackDefaultForRenderedType)
            return "$clean($a, $b)"
        }
        if ((parsed.headPath == "Triple" || parsed.headPath == "kotlin.Triple") && parsed.arity == 3) {
            val (a, b, c) = parsed.typeArgs.map(::renderFallbackDefaultForRenderedType)
            return "$clean($a, $b, $c)"
        }
        val maybeInner = parsed.singleArgOf("MaybeUninit")
        if (maybeInner != null) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.maybeuninit.MaybeUninit")
            return "MaybeUninit.uninit(${resolveRenderedTypeLayoutExpr(maybeInner)})"
        }
        if (parsed.simpleName == "Vec" && parsed.typeArgs.isNotEmpty() && "Vec" !in inspector.declaredTypeNames) {
            val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
            CoreIntrinsicLowering.registerCoreImport(this, "$allocNs.vec.Vec")
            CoreIntrinsicLowering.registerCoreImport(this, "$allocNs.vec.new")
            return "Vec.new()"
        }
        if (parsed.simpleName in setOf("BTreeMap", "BTreeSet", "HashMap", "HashSet", "VecDeque") &&
            parsed.typeArgs.isNotEmpty() &&
            parsed.simpleName !in inspector.declaredTypeNames
        ) {
            val newArity = if (parsed.simpleName in setOf("BTreeMap", "HashMap")) 2 else 1
            val ctorArgs =
                if (parsed.typeArgs.size == newArity + 1 && parsed.typeArgs
                        .last()
                        .trim()
                        .substringAfterLast('.') == "Global"
                ) {
                    parsed.typeArgs.dropLast(1)
                } else {
                    parsed.typeArgs
                }
            val typeArgsSuffix =
                if (ctorArgs.size == newArity && ctorArgs.none { it.trim() == "*" }) {
                    ctorArgs.joinToString(", ", "<", ">") { it.trim() }
                } else {
                    ""
                }
            return "${parsed.headPath}.new$typeArgsSuffix()"
        }
        for (wrapperName in listOf("Cell", "RefCell", "UnsafeCell", "ManuallyDrop")) {
            val inner = parsed.singleArgOf(wrapperName) ?: continue
            val innerDefault = renderFallbackDefaultForRenderedType(inner)
            if (!innerDefault.startsWith("null as ")) {
                return "$wrapperName.new($innerDefault)"
            }
        }
        val retainedInner = parsed.singleArgOf("Retained")
        if (retainedInner != null && supportsDefaultRetained(retainedInner)) {
            return "$retainedInner.defaultRetained()"
        }
    }
    if (!headerContext.rawAbiMode &&
        !headerContext.finalClasses &&
        parsed != null &&
        !parsed.isNullable &&
        parsed.arity == 0 &&
        supportsCompanionDefault(clean)
    ) {
        return "$clean.default()"
    }
    if (isLocallyDeclaredNominal && !headerContext.rawAbiMode && !headerContext.finalClasses) {
        return "null as $clean"
    }
    return registerPtrDefaultImportIfNeeded(defaultOfType(clean))
}

private fun KotlinJ2KEmitter.supportsCompanionDefault(renderedType: String): Boolean {
    val cleanInner = renderedType.trim().removeSuffix("?")
    val simpleInner = cleanInner.simpleKotlinTypeName()
    if (simpleInner in inspector.declaredTypeNames &&
        inspector.companionMethodAritiesByType[simpleInner]?.contains("default" to 0) == true
    ) {
        return true
    }
    val candidateKeys = scopedAbiKeysForRenderedType(cleanInner) + listOfNotNull(simpleInner.takeIf { it.isNotEmpty() })
    return candidateKeys.any { key ->
        headerContext.crateOwnerImplementedTraits[key]?.contains("Default") == true ||
            headerContext.crateCompanionFnArities["$key.default"]?.contains(0) == true
    }
}

private fun KotlinJ2KEmitter.supportsDefaultRetained(retainedInner: String): Boolean {
    val cleanInner = retainedInner.trim().removeSuffix("?")
    val simpleInner = cleanInner.simpleKotlinTypeName()
    if (simpleInner in inspector.declaredTypeNames &&
        inspector.companionMethodAritiesByType[simpleInner]?.contains("defaultRetained" to 0) == true
    ) {
        return true
    }
    val candidateKeys = scopedAbiKeysForRenderedType(cleanInner) + listOfNotNull(simpleInner.takeIf { it.isNotEmpty() })
    return candidateKeys.any { key ->
        headerContext.crateOwnerImplementedTraits[key]?.contains("DefaultRetained") == true ||
            headerContext.crateCompanionFnArities["$key.defaultRetained"]?.contains(0) == true
    }
}

internal fun KotlinJ2KEmitter.normalizeArrayLengthToIntExpr(
    rawLen: String,
    lenExpr: Expr? = null,
    selfTypeName: String? = null,
): String {
    val trimmed = rawLen.trim()
    if (lenExpr != null && isPointerSized(lenExpr, selfTypeName)) return asKotlinIndex(lenExpr, trimmed)
    val unsignedStripped =
        when {
            trimmed.endsWith("uL") || trimmed.endsWith("UL") -> trimmed.dropLast(2)
            trimmed.endsWith("u") || trimmed.endsWith("U") || trimmed.endsWith("L") -> trimmed.dropLast(1)
            else -> null
        }
    if (unsignedStripped != null && isDecimalOrHexLiteralDigits(unsignedStripped)) return unsignedStripped
    if (isDecimalOrHexLiteralDigits(trimmed)) return trimmed
    if (trimmed.endsWith(".toInt()") ||
        isAlreadyRenderedAsNumericKind(trimmed, NumericKind.I32) ||
        (lenExpr != null && (inferExprNumericKind(lenExpr, selfTypeName) == NumericKind.I32 || expressionTypes?.isUsizeConstant(lenExpr, activeConstParamNames) == true))
    ) {
        return trimmed
    }
    return "($trimmed).toInt()"
}

internal fun KotlinJ2KEmitter.isPrimitiveArrayRenderedType(renderedType: String): Boolean {
    val clean = renderedType.trim().removeSuffix("?")
    if (clean in PRIMITIVE_ARRAY_TYPES) return true
    val simpleClean = clean.substringAfterLast('.')
    if (simpleClean in PRIMITIVE_ARRAY_TYPES) return true
    val aliasTarget = inspector.typeAliasTargets[simpleClean]?.let(this::unwrapPaddingSynType)
    if (aliasTarget != null) {
        return renderType(aliasTarget, null).trim().removeSuffix("?") in PRIMITIVE_ARRAY_TYPES
    }
    if ('.' !in clean && simpleClean in inspector.declaredTypeNames) return false
    for (key in scopedAbiKeysForRenderedType(clean)) {
        val def = headerContext.crateTypeAliasDefaults[key]?.trim() ?: continue
        return PRIMITIVE_ARRAY_TYPES.any { def.startsWith("$it(") }
    }
    return false
}

private fun KotlinJ2KEmitter.isErasedConstParamArray(arr: SynType.Array): Boolean =
    !(headerContext.rawAbiMode || headerContext.finalClasses) &&
        activeConstParamNames.isNotEmpty() &&
        collectUsedRawIdentsInExpr(arr.len).any {
            it in activeConstParamNames || rustValueIdentToKotlin(it) in activeConstParamNames
        }

private fun KotlinJ2KEmitter.isFnPtrArrayElement(elemSyn: SynType, renderedElemTy: String): Boolean {
    val unwrappedElem = unwrapSynType(elemSyn)
    return unwrappedElem is SynType.FnPtr ||
        extractOptionBareFn(unwrappedElem) != null ||
        (renderedElemTy.endsWith("Fn") && isOptionFnTypeAliasRenderedType(renderedElemTy.removeSuffix("Fn")))
}

internal fun KotlinJ2KEmitter.renderStructFieldDefault(
    fieldSynTy: SynType,
    renderedType: String,
    selfTypeName: String?,
): String {
    val cleanType = renderedType.trim()
    val unwrapped = unwrapPaddingSynType(fieldSynTy)
    if (unwrapped is SynType.Array) {
        if (isErasedConstParamArray(unwrapped)) {
            if (cleanType in PRIMITIVE_ARRAY_TYPES) return "$cleanType(0)"
            if (cleanType.startsWith("List<") && cleanType.endsWith(">")) return "emptyList()"
        }
        val rawLen = renderTypedNumericInitializer(unwrapped.len, NumericKind.I32, "", selfTypeName)
        val lenInt = normalizeArrayLengthToIntExpr(rawLen, unwrapped.len, selfTypeName)
        if (cleanType in PRIMITIVE_ARRAY_TYPES) return "$cleanType($lenInt)"
        if (cleanType.startsWith("RustArray<") && cleanType.endsWith(">")) {
            val elemTy = cleanType.removePrefix("RustArray<").removeSuffix(">").trim()
            val layoutExpr = resolveRustArrayElementLayoutExpr(unwrapped.elem, elemTy, selfTypeName)
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
            if (isErasedConstParamArray(unwrapped) || isFnPtrArrayElement(unwrapped.elem, elemTy)) {
                return "RustArray.zeroed(0, $layoutExpr)"
            }
            if (resolveNumericKind(elemTy) != null || elemTy == "Boolean") {
                return "RustArray.zeroed($lenInt, $layoutExpr)"
            }
            val elemDef = renderFallbackDefaultForRenderedType(elemTy)
            return if (!elemDef.startsWith("null as ")) {
                "RustArray.allocate($lenInt, $layoutExpr) { $elemDef }"
            } else {
                "RustArray.zeroed($lenInt, $layoutExpr)"
            }
        }
        if (cleanType.startsWith("List<") && cleanType.endsWith(">")) {
            val elemTy = cleanType.removePrefix("List<").removeSuffix(">").trim()
            if (isFnPtrArrayElement(unwrapped.elem, elemTy)) return "emptyList()"
            return "List($lenInt) { ${renderFallbackDefaultForRenderedType(elemTy)} }"
        }
    }
    return renderFallbackDefaultForRenderedType(cleanType)
}

internal fun KotlinJ2KEmitter.renderStructFieldDefaultOrNull(
    fieldSynTy: SynType,
    renderedType: String,
    selfTypeName: String?,
): String? {
    val cleanType = renderedType.trim()
    if (cleanType.isEmpty()) return null
    if (isAlreadyNullableRenderedType(cleanType)) return "null"
    if (cleanType.contains("->") || cleanType in activeTypeParamNames) return null
    if ('.' in cleanType) {
        val prefix = cleanType.substringBefore('.').trim()
        if (prefix in activeTypeParamNames || prefix == "Self") return null
    }
    val unwrapped = unwrapPaddingSynType(fieldSynTy)
    if (unwrapped is SynType.Array && !isErasedConstParamArray(unwrapped) && cleanType.startsWith("List<") && cleanType.endsWith(">")) {
        val elemTy = cleanType.removePrefix("List<").removeSuffix(">").trim()
        if (!isFnPtrArrayElement(unwrapped.elem, elemTy) && renderStructFieldDefaultOrNull(unwrapped.elem, elemTy, selfTypeName) == null) {
            return null
        }
    }
    val rawBase = cleanType.simpleKotlinTypeName()
    val selfBase = selfTypeName?.simpleKotlinTypeName()
    if (rawBase.isEmpty() || rawBase == "Self" || rawBase == selfBase) return null
    if (rawBase in inspector.declaredTraitsByName ||
        rawBase in setOf("Iterator", "Iterable", "Sequence", "CharSequence", "Comparable", "AutoCloseable")
    ) {
        return null
    }
    return renderStructFieldDefault(fieldSynTy, renderedType, selfTypeName)
}

private fun KotlinJ2KEmitter.buildFieldEqualsAndHashCodeMethods(
    typeCheckTarget: String,
    fields: List<Pair<String, String>>,
    memberIndent: String,
): List<String> {
    val eqMethod =
        if (fields.isEmpty()) {
            "${memberIndent}override fun equals(other: Any?): Boolean = other is $typeCheckTarget"
        } else {
            val eqLines = mutableListOf<String>()
            eqLines += "${memberIndent}override fun equals(other: Any?): Boolean {"
            eqLines += "$memberIndent    if (this === other) return true"
            eqLines += "$memberIndent    if (other !is $typeCheckTarget) return false"
            for ((fName, fType) in fields) {
                val cond = if (isPrimitiveArrayRenderedType(fType)) "!this.$fName.contentEquals(other.$fName)" else "this.$fName != other.$fName"
                eqLines += "$memberIndent    if ($cond) return false"
            }
            eqLines += "$memberIndent    return true"
            eqLines += "$memberIndent}"
            eqLines.joinToString("\n")
        }

    fun fieldHashExpr(fName: String, fType: String): String =
        when {
            isPrimitiveArrayRenderedType(fType) -> "this.$fName.contentHashCode()"
            fType.trim().endsWith("?") -> "(this.$fName?.hashCode() ?: 0)"
            else -> "this.$fName.hashCode()"
        }

    val hashMethod =
        when (fields.size) {
            0 -> "${memberIndent}override fun hashCode(): Int = 0"
            1 -> "${memberIndent}override fun hashCode(): Int = ${fieldHashExpr(fields[0].first, fields[0].second)}"
            else ->
                buildString {
                    append("${memberIndent}override fun hashCode(): Int {\n")
                    append("$memberIndent    var result = ${fieldHashExpr(fields[0].first, fields[0].second)}\n")
                    for (i in 1 until fields.size) {
                        append("$memberIndent    result = 31 * result + ${fieldHashExpr(fields[i].first, fields[i].second)}\n")
                    }
                    append("$memberIndent    return result\n$memberIndent}")
                }
        }
    return listOf(eqMethod, hashMethod)
}

internal fun KotlinJ2KEmitter.buildArrayAwareDataClassMethods(
    typeName: String,
    fields: List<Pair<String, String>>,
    memberIndent: String,
): List<String> = buildFieldEqualsAndHashCodeMethods(typeName, fields, memberIndent)

internal data class SwiftSafeFieldSpec(
    val name: String,
    val renderedType: String,
    val vis: String,
    val defaultExpr: String?,
    val leadingHeader: String,
    val docPrefix: String,
    val isConcreteGenericForSwift: Boolean,
    val jvmAccessorAnnotations: String = "",
    val keyword: String = "var",
) {
    val ctorParamKey: String
        get() = if (vis == "public " && isConcreteGenericForSwift) "${name}CtorArg" else name
}

internal fun hasEmittedKotlinTraitBound(bounds: List<TypeParamBound>): Boolean =
    bounds.any { b ->
        b is TypeParamBound.Trait && b.maybe == null && b.path.lastIdentText() !in IGNORED_TRAIT_BOUNDS
    }

internal fun collectUnboundedGenericTypeParamNames(
    generics: Generics,
    renamedParams: Map<String, String> = emptyMap(),
): Set<String> {
    val boundedInWhere = hashSetOf<String>()
    for (pred in generics.wherePredicatesList()) {
        if (pred is WherePredicate.TypePredicate && hasEmittedKotlinTraitBound(pred.bounds.toList())) {
            val ty = pred.boundedTy
            if (ty is SynType.Path && ty.qself == null && ty.path.segments.size == 1) {
                val firstSeg = ty.path.segments.first()
                firstSeg?.ident?.toString()?.let {
                    val ktName = rustTypeIdentToKotlin(it)
                    boundedInWhere += (renamedParams[ktName] ?: ktName)
                }
            }
        }
    }
    val genericParamList = generics.params.toList()
    return genericParamList
        .mapNotNull { gp ->
            if (gp is GenericParam.TypeParam && !hasEmittedKotlinTraitBound(gp.bounds.toList())) {
                val rawKtName = rustTypeIdentToKotlin(gp.ident.toString())
                val ktName = renamedParams[rawKtName] ?: rawKtName
                ktName.takeIf { it !in boundedInWhere }
            } else {
                null
            }
        }.toSet()
}

private val STDLIB_COLLECTION_NAMES_FOR_SWIFT_CHECK =
    "List Set Map MutableList MutableSet MutableMap Collection MutableCollection Iterable MutableIterable ArrayDeque Pair Triple"
        .split(' ')
        .toSet()

internal fun KotlinJ2KEmitter.isConcreteGenericTypeForSwiftExport(
    renderedType: String,
    unboundedOwnerTypeParams: Set<String>,
    visitedAliases: Set<String> = emptySet(),
): Boolean {
    val base = renderedType.trim().removeSuffix("?").trim()
    if (base.isEmpty()) return false
    if (scopedAbiKeysForRenderedType(base).any { it in headerContext.cratePointerTypeAliases }) return true
    if (scopedAbiKeysForRenderedType(base).any { key ->
            val def = headerContext.crateTypeAliasDefaults[key]?.trim().orEmpty()
            def.startsWith("MutPtr(") || def.startsWith("ConstPtr(") || def.startsWith("nullMut(") || def.startsWith("nullConst(")
        }
    ) {
        return true
    }
    if ('<' !in base) {
        if (base !in visitedAliases) {
            val origItems = originalFile.items.toList()
            val localAlias =
                origItems
                    .filterIsInstance<Item.ItemType>()
                    .firstOrNull { it.generics.params.isEmpty() && rustTypeIdentToKotlin(it.ident.toString()) == base }
            if (localAlias != null) {
                val expanded = renderType(localAlias.ty, selfTypeName = null)
                return isConcreteGenericTypeForSwiftExport(expanded, unboundedOwnerTypeParams, visitedAliases + base)
            }
        }
        return false
    }
    return KotlinTokenWalker(base).anyGenericApplication { rawIdent, topArgs ->
        if (rawIdent.isNotEmpty() && rawIdent !in STDLIB_COLLECTION_NAMES_FOR_SWIFT_CHECK) {
            val hasConcreteArg =
                topArgs.any { rawArg ->
                    val withoutVariance = rawArg.removePrefix("out ").removePrefix("in ").trim()
                    val cleanArg = withoutVariance.removeSuffix("?").trim()
                    cleanArg.isNotEmpty() && cleanArg != "*" && cleanArg != "Any" && cleanArg != "kotlin.Any" && cleanArg !in unboundedOwnerTypeParams
                }
            if (hasConcreteArg) return@anyGenericApplication true
        }
        topArgs.any { isConcreteGenericTypeForSwiftExport(it, unboundedOwnerTypeParams, visitedAliases) }
    }
}

internal fun attachedImplDefinesInstanceMethod(
    attachedImpls: List<Item.Impl>,
    methodName: String,
): Boolean =
    attachedImpls.any { impl ->
        impl.items.any { sub ->
            sub is ImplItem.Fn &&
                sub.sig.hasSelfReceiver() &&
                rustFunctionIdentToKotlin(sub.sig.ident.toString()) == methodName
        }
    }

internal fun KotlinJ2KEmitter.buildSwiftSafeSyntheticDataMethods(
    typeName: String,
    typeParamCount: Int,
    selfTypeWithGenerics: String,
    specs: List<SwiftSafeFieldSpec>,
    includeCopyAndComponents: Boolean,
    hasCopyCollision: Boolean,
    memberIndent: String,
): List<String> {
    val result = mutableListOf<String>()
    if (includeCopyAndComponents) {
        for ((idx, spec) in specs.withIndex()) {
            result += "${memberIndent}${spec.vis}operator fun component${idx + 1}(): ${spec.renderedType} = this.${spec.name}"
        }
        if (!hasCopyCollision && specs.isNotEmpty() && specs.all { it.vis == "public " }) {
            val copyParams = specs.joinToString(", ") { "${it.name}: ${it.renderedType} = this.${it.name}" }
            val copyArgs = specs.joinToString(", ") { "${it.ctorParamKey} = ${it.name}" }
            result += "${memberIndent}public fun copy($copyParams): $selfTypeWithGenerics = $selfTypeWithGenerics($copyArgs)"
        }
    }
    val starSuffix = if (typeParamCount > 0) "<" + List(typeParamCount) { "*" }.joinToString(", ") + ">" else ""
    result.addAll(
        buildFieldEqualsAndHashCodeMethods(
            typeCheckTarget = "$typeName$starSuffix",
            fields = specs.map { it.name to it.renderedType },
            memberIndent = memberIndent,
        ),
    )
    return result
}

private fun KotlinJ2KEmitter.populateSwiftSafeCtorAndDataMethods(
    specs: List<SwiftSafeFieldSpec>,
    ctorParams: MutableList<String>,
    swiftSafePropsOut: MutableList<String>,
    extraMembersOut: MutableList<String>,
    extraCompanionMembersOut: MutableList<String>,
    attachedImpls: List<Item.Impl>,
    typeName: String,
    typeParamCount: Int,
    typeParams: String,
    selfTypeWithGenerics: String,
    wouldHaveBeenDataClass: Boolean,
    indent: String,
    whereClause: String = "",
) {
    ctorParams.clear()
    for (spec in specs) {
        if (spec.vis == "public " && spec.isConcreteGenericForSwift) {
            ctorParams += "${spec.name}CtorArg: ${spec.renderedType}"
            val jvmAnnotPrefix = if (spec.jvmAccessorAnnotations.isNotEmpty()) "${spec.jvmAccessorAnnotations.trimEnd()}\n$indent    " else ""
            swiftSafePropsOut +=
                "${spec.leadingHeader}$indent    ${jvmAnnotPrefix}public var ${spec.name}: ${spec.renderedType} = ${spec.name}CtorArg\n$indent        internal set"
        } else {
            val jvmAnnot = spec.jvmAccessorAnnotations
            ctorParams += "${spec.docPrefix}$jvmAnnot${spec.vis}${spec.keyword} ${spec.name}: ${spec.renderedType}"
        }
    }
    if (specs.isNotEmpty() && specs.all { it.defaultExpr != null }) {
        val defaultCtorArgs = specs.joinToString(",\n") { "$indent        ${it.ctorParamKey} = ${it.defaultExpr}" }
        extraMembersOut += "$indent    public constructor() : this(\n$defaultCtorArgs,\n$indent    )"
    }
    extraCompanionMembersOut += renderSwiftSafeCompanionInvoke(typeParams, selfTypeWithGenerics, specs, "$indent    ", whereClause = whereClause)
    if (wouldHaveBeenDataClass) {
        extraMembersOut.addAll(
            buildSwiftSafeSyntheticDataMethods(
                typeName = typeName,
                typeParamCount = typeParamCount,
                selfTypeWithGenerics = selfTypeWithGenerics,
                specs = specs,
                includeCopyAndComponents = true,
                hasCopyCollision = attachedImplDefinesInstanceMethod(attachedImpls, "copy"),
                memberIndent = "$indent    ",
            ),
        )
    }
}

private fun KotlinJ2KEmitter.appendFormattedCtorParams(
    sb: StringBuilder,
    indent: String,
    ctorHeaderPrefix: String,
    ctorParams: List<String>,
) {
    if (headerContext.isBatchCrateOutput || ctorParams.any { it.contains('\n') } || ctorParams.size > 2) {
        sb.append(ctorHeaderPrefix).append("(\n")
        for (p in ctorParams) {
            if (p.startsWith('\n')) {
                sb.append(p.removePrefix("\n")).append(",\n")
            } else {
                sb.append("$indent    $p,\n")
            }
        }
        sb.append(indent).append(")")
    } else {
        sb.append("$ctorHeaderPrefix(${ctorParams.joinToString(", ")})")
    }
}

internal fun renderSwiftSafeCompanionInvoke(
    typeParams: String,
    selfTypeWithGenerics: String,
    specs: List<SwiftSafeFieldSpec>,
    memberIndent: String,
    whereClause: String = "",
): String {
    val fnTypeParams = if (typeParams.isNotEmpty()) "$typeParams " else ""
    val invokeParams =
        specs.joinToString(",\n") { spec ->
            val defPart = spec.defaultExpr?.let { " = $it" }.orEmpty()
            "$memberIndent        ${spec.name}: ${spec.renderedType}$defPart"
        }
    val ctorArgs = specs.joinToString(",\n") { "$memberIndent        ${it.ctorParamKey} = ${it.name}" }
    return "$memberIndent    public operator fun ${fnTypeParams}invoke(\n$invokeParams,\n$memberIndent    ): $selfTypeWithGenerics$whereClause = $selfTypeWithGenerics(\n$ctorArgs,\n$memberIndent    )"
}

/**
 * Shared base class for nominal Rust aggregate declarations (`struct`, `union`, and `enum`),
 * centralizing generic parameter metadata, field-level Swift-export concrete-generic checks,
 * `SwiftSafeFieldSpec` + constructor/body property accumulation, and class header/body assembly.
 */
private abstract class NominalTypeDeclarationEmitter(
    protected val emitter: KotlinJ2KEmitter,
    protected val typeName: String,
    protected val generics: Generics,
    protected val indent: String,
    protected val isLocalItem: Boolean,
    protected val vis: String,
    ownerSimpleNameForTypeArgs: String? = typeName,
    renamedParamsForUnbounded: Map<String, String> = emptyMap(),
) {
    protected val useFinalAbiLayout: Boolean = emitter.headerContext.rawAbiMode || emitter.headerContext.finalClasses
    protected val typeParamCount: Int = generics.params.toList().count { it is GenericParam.TypeParam }
    protected val selfTypeWithGenerics: String =
        typeName + emitter.renderTypeArgumentsFromGenerics(generics, ownerTypeSimpleName = ownerSimpleNameForTypeArgs)
    protected val unboundedOwnerTypeParams: Set<String> =
        collectUnboundedGenericTypeParamNames(generics, renamedParamsForUnbounded)
    protected val ctorParams = mutableListOf<String>()
    protected val bodyFieldProps = mutableListOf<String>()
    protected val fieldNameAndTypes = mutableListOf<Pair<String, String>>()
    protected val fieldSpecs = mutableListOf<SwiftSafeFieldSpec>()

    protected fun isFieldConcreteGeneric(renderedType: String): Boolean =
        !isLocalItem && vis == "public " && emitter.isConcreteGenericTypeForSwiftExport(renderedType, unboundedOwnerTypeParams)

    protected fun recordField(
        fName: String,
        fType: String,
        fVis: String,
        defExpr: String?,
        combinedHeader: String,
        docPrefix: String,
        recordBodyPropertyAndNameType: Boolean = true,
    ) {
        val defaultSuffix = defExpr?.let { " = $it" }.orEmpty()
        val isConcreteGen = isFieldConcreteGeneric(fType)
        val instanceMethods = emitter.inspector.instanceMethodsByType[typeName].orEmpty()
        // Swift rejects a stored property (`var x`) alongside a zero-arg method (`func x()`) on the same class.
        val effectiveFVis = if (fVis == "public " && !isLocalItem && fName in instanceMethods) "internal " else fVis
        val capName = fName.replaceFirstChar { it.uppercaseChar() }
        val hasGetConflict = effectiveFVis == "public " && "get$capName" in instanceMethods
        val hasSetConflict = effectiveFVis == "public " && "set$capName" in instanceMethods && !isConcreteGen
        val jvmAccessorAnnotations =
            if (allowsOptionalJvmAnnotations(emitter.headerContext)) {
                buildString {
                    if (hasGetConflict) append("@get:kotlin.jvm.JvmName(\"${fName}Field\") ")
                    if (hasSetConflict) append("@set:kotlin.jvm.JvmName(\"assign${capName}Field\") ")
                }
            } else {
                ""
            }
        ctorParams += "$docPrefix$jvmAccessorAnnotations$effectiveFVis" + "var $fName: $fType$defaultSuffix"
        if (recordBodyPropertyAndNameType) {
            val setterLine = if (effectiveFVis == "public " && isConcreteGen) "\n$indent        internal set" else ""
            bodyFieldProps += "$combinedHeader$indent    $jvmAccessorAnnotations$effectiveFVis" + "var $fName: $fType$defaultSuffix$setterLine"
            fieldNameAndTypes += fName to fType
        }
        fieldSpecs += SwiftSafeFieldSpec(fName, fType, effectiveFVis, defExpr, combinedHeader, docPrefix, isConcreteGen, jvmAccessorAnnotations)
    }

    protected fun renderFieldTypeWithCallbackHint(
        fieldTy: SynType,
        callbackSuffix: String,
        extraTraitAssocs: Collection<String>? = null,
        isReprC: Boolean = false,
    ): String {
        if (isReprC) {
            emitter.renderReprCFieldFnPtrTypeOrNull(fieldTy)?.let { return it }
        }
        return emitter.withSamHintScope(hint = "$typeName$callbackSuffix", extraTraitAssocs = extraTraitAssocs) {
            emitter.renderType(fieldTy, selfTypeName = selfTypeWithGenerics)
        }
    }
}

internal fun KotlinJ2KEmitter.renderReprCFieldFnPtrTypeOrNull(fieldTy: SynType): String? {
    if (headerContext.rawAbiMode) return null
    val unwrapped = unwrapPaddingSynType(fieldTy)
    val nullable = ffiCollector.explicitExternFnPtrNullability(unwrapped) ?: return null
    ffiCollector.cFnPtrImport(headerContext.packageName)?.let { CoreIntrinsicLowering.registerCoreImport(this, it) }
    return if (nullable) "$C_FN_PTR_TYPE?" else C_FN_PTR_TYPE
}

private class StructDeclarationEmitter(
    emitter: KotlinJ2KEmitter,
    private val item: Item.Struct,
    private val attachedImpls: List<Item.Impl>,
    indent: String,
    isLocalItem: Boolean,
    private val sb: StringBuilder,
    vis: String,
    typeName: String,
) : NominalTypeDeclarationEmitter(emitter, typeName, item.generics, indent, isLocalItem, vis) {
    fun emit(): String {
        val effectiveAttachedImpls =
            if (useFinalAbiLayout && typeParamCount == 0) {
                attachedImpls.filterNot { it.traitPath?.path?.lastIdentText() == "Default" }
            } else {
                attachedImpls
            }
        val structAssocs = emitter.sourceAssociatedParameters(item.generics, typeName).map { it.associated }
        return emitter.withGenericParamScope(item.generics, extraTraitAssocs = structAssocs) {
            val typeParams = emitter.renderTypeParameters(item.generics, selfTypeName = selfTypeWithGenerics, allowFnTypeBounds = true)
            val whereClause =
                emitter.renderWhereClause(
                    item.generics.whereClause,
                    selfTypeName = selfTypeWithGenerics,
                    ownerGenerics = item.generics,
                    allowFnTypeBounds = true,
                )
            val superTraits = mutableListOf<String>()
            val extraMembers = mutableListOf<String>()
            val ruleSuperSpec = extractRuleDrivenSuperClass(item.attrs, emitter)
            if (ruleSuperSpec != null) {
                superTraits += ruleSuperSpec.first
            }
            superTraits.addAll(emitter.renderDistinctSuperTraits(effectiveAttachedImpls, selfTypeWithGenerics, ownerIsPublic = (vis == "public ")))
            if (!emitter.headerContext.rawAbiMode &&
                hasDeriveTrait(item.attrs, "Copy") &&
                superTraits.none { it.simpleKotlinTypeName() == "Copy" } &&
                "Copy" !in emitter.inspector.declaredTypeNames &&
                (emitter.hasCrateDeclaredTrait("Copy") || emitter.headerContext.packageName?.startsWith(CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)) == true)
            ) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.marker.Copy")
                superTraits += "Copy"
            }
            if (!isLocalItem) {
                emitter.applyCrossFileTraitImpls(
                    typeName = typeName,
                    selfTypeWithGenerics = selfTypeWithGenerics,
                    ownerGenerics = item.generics,
                    attachedImpls = effectiveAttachedImpls,
                    indent = "$indent    ",
                    superTraitsOut = superTraits,
                    bridgeMembersOut = extraMembers,
                )
            }
            appendIteratorSupertraitIfApplicable(effectiveAttachedImpls, superTraits, extraMembers)
            extraMembers += emitter.renderSharedBorrowDefaultOverrides(effectiveAttachedImpls, superTraits, selfTypeWithGenerics, "$indent    ")
            val isOpaqueHandle = !emitter.headerContext.rawAbiMode && isOpaqueFfiHandleStruct(item)
            if (isOpaqueHandle) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ptr.MutPtr")
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.TypeLayout")
                ctorParams += "public val fieldStorage: MutPtr"
                fieldNameAndTypes += "fieldStorage" to "MutPtr"
            } else {
                collectStructFields(effectiveAttachedImpls)
            }

            val liveField = if (isOpaqueHandle) null else emitter.sourceTransparentField(item, selfTypeWithGenerics)
            val extraCompanionMembers = mutableListOf<String>()
            var localLayoutFunction: String? = null
            var forceInternalPrimaryCtor = false
            val swiftSafeBodyProps = mutableListOf<String>()
            val useBodyPropertiesForLargeStruct =
                !isOpaqueHandle && liveField == null && useFinalAbiLayout && ctorParams.size > 64 && fieldSpecs.all { it.defaultExpr != null }
            val constSpecs = if (isOpaqueHandle || liveField != null || useBodyPropertiesForLargeStruct) emptyList() else constParameterSpecs()
            val constsToPass = constSpecs.filter { it.defaultExpr == null }.map { it.name }

            if (isOpaqueHandle) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                extraCompanionMembers +=
                    "$indent        public fun fromFieldStorage(fieldStorage: MutPtr): $selfTypeWithGenerics = " +
                    "$selfTypeWithGenerics(fieldStorage)"
                extraCompanionMembers +=
                    StructLayoutComputer.renderOpaqueHandleTypeLayoutMethod(
                        structKotlinName = typeName,
                        selfTypeWithGenerics = selfTypeWithGenerics,
                        coreNamespace = coreNs,
                        indent = "$indent    ",
                        emitter = emitter,
                    )
            } else if (liveField != null) {
                forceInternalPrimaryCtor = configureTransparentStructWrapper(liveField, typeParams, whereClause, extraMembers, extraCompanionMembers)
            } else if (ruleSuperSpec == null && !emitter.headerContext.rawAbiMode &&
                (!isLocalItem || StructLayoutComputer.parseStructRepr(item.attrs).isReprC)
            ) {
                emitter.withConstParamScope(item.generics) { StructLayoutComputer.computeStructLayout(item, emitter) }?.let { computedStructLayout ->
                    if (!isLocalItem) {
                        emitter.ffiCollector.recordReprCStruct(computedStructLayout, emitter)
                    }
                    val layoutFunction =
                        StructLayoutComputer.renderStructTypeLayoutMethod(
                            layout = computedStructLayout,
                            genericTypeParamsRendered = typeParams,
                            selfTypeWithGenerics = selfTypeWithGenerics,
                            coreNamespace = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext),
                            indent = if (isLocalItem) indent else "$indent    ",
                            emittedFieldTypesByName = fieldNameAndTypes.toMap(),
                            useBodyPropertiesCtor = useBodyPropertiesForLargeStruct,
                            emitter = emitter,
                            localFunctionName = if (isLocalItem) item.localTypeLayoutName() else null,
                            whereClause = if (isLocalItem) whereClause else "",
                            constructorConsts = constsToPass,
                        )
                    if (isLocalItem) localLayoutFunction = layoutFunction else extraCompanionMembers += layoutFunction
                }
            }

            val transparentPtrField = liveField ?: fieldNameAndTypes.singleOrNull()
            val ptrSimpleType = transparentPtrField?.second?.simpleKotlinTypeName()
            if (typeName == "NonNull" && transparentPtrField != null && ptrSimpleType in setOf("ConstPtr", "MutPtr")) {
                val ptrFieldName = transparentPtrField.first
                extraMembers += "$indent    public val rawAddress: Long\n$indent        get() = $ptrFieldName.rawAddress"
                extraMembers += "$indent    public val rawMeta: Long\n$indent        get() = $ptrFieldName.rawMeta"
            }

            val needsSwiftSafeStructCtor =
                !isOpaqueHandle &&
                    liveField == null &&
                    !useBodyPropertiesForLargeStruct &&
                    !isLocalItem &&
                    vis == "public " &&
                    fieldSpecs.any { it.vis == "public " && it.isConcreteGenericForSwift }
            val forceOpenFromRule = ruleSuperSpec?.second == true
            val wouldHaveBeenDataClass =
                !isOpaqueHandle &&
                    !forceOpenFromRule &&
                    liveField == null &&
                    useFinalAbiLayout &&
                    ctorParams.size in 1..16 &&
                    superTraits.isEmpty() &&
                    extraMembers.isEmpty() &&
                    typeParams.isEmpty()

            constSpecs.mapTo(ctorParams) { spec -> "${spec.vis}${spec.keyword} ${spec.name}: ${spec.renderedType}${spec.defaultExpr?.let { " = $it" }.orEmpty()}" }
            if (needsSwiftSafeStructCtor) {
                forceInternalPrimaryCtor = true
                emitter.populateSwiftSafeCtorAndDataMethods(
                    specs = fieldSpecs + constSpecs,
                    ctorParams = ctorParams,
                    swiftSafePropsOut = swiftSafeBodyProps,
                    extraMembersOut = extraMembers,
                    extraCompanionMembersOut = extraCompanionMembers,
                    attachedImpls = effectiveAttachedImpls,
                    typeName = typeName,
                    typeParamCount = typeParamCount,
                    typeParams = typeParams,
                    selfTypeWithGenerics = selfTypeWithGenerics,
                    wouldHaveBeenDataClass = wouldHaveBeenDataClass,
                    indent = indent,
                    whereClause = whereClause,
                )
            }

            val isDataClass = wouldHaveBeenDataClass && !needsSwiftSafeStructCtor
            if (isDataClass && fieldNameAndTypes.any { emitter.isPrimitiveArrayRenderedType(it.second) }) {
                extraMembers.addAll(emitter.buildArrayAwareDataClassMethods(typeName, fieldNameAndTypes, "$indent    "))
            }
            if (!isDataClass &&
                !useBodyPropertiesForLargeStruct &&
                !attachedImplDefinesInstanceMethod(effectiveAttachedImpls, "clone") &&
                hasDeriveTrait(item.attrs, "Clone")
            ) {
                val cloneMod =
                    if (superTraits.any { it.simpleKotlinTypeName() in setOf("Clone", "Copy", "AllocatorClone", "TrivialClone", "UseCloned") }) {
                        "override "
                    } else if (useFinalAbiLayout) {
                        ""
                    } else {
                        "open "
                    }
                extraMembers +=
                    if (liveField != null) {
                        "$indent    public ${cloneMod}fun clone(): $selfTypeWithGenerics = $selfTypeWithGenerics(${liveField.first}, fieldLayout)"
                    } else {
                        val declared = item.fieldsByKotlinName()
                        "$indent    public ${cloneMod}fun clone(): $selfTypeWithGenerics = " +
                            "$typeName(${(fieldNameAndTypes.map { (name, type) -> emitter.cloneFieldText(name, type, declared[name]?.ty) } + constsToPass).joinToString(", ")})"
                    }
            }
            if (!isDataClass && !isOpaqueHandle && liveField == null) {
                val starSuffix = if (typeParamCount > 0) "<" + List(typeParamCount) { "*" }.joinToString(", ") + ">" else ""
                val derivesEqOrHash =
                    hasDeriveTrait(item.attrs, "PartialEq") ||
                        hasDeriveTrait(item.attrs, "Eq") ||
                        hasDeriveTrait(item.attrs, "Hash")
                if (derivesEqOrHash &&
                    extraMembers.none { it.trimStart().startsWith("override fun equals(") } &&
                    !attachedImplDefinesInstanceMethod(effectiveAttachedImpls, "equals") &&
                    !attachedImplDefinesInstanceMethod(effectiveAttachedImpls, "hashCode")
                ) {
                    extraMembers.addAll(
                        emitter.buildFieldEqualsAndHashCodeMethods(
                            typeCheckTarget = "$typeName$starSuffix",
                            fields = fieldNameAndTypes,
                            memberIndent = "$indent    ",
                        ),
                    )
                }
                val hasDisplayImpl =
                    effectiveAttachedImpls.any { impl ->
                        !isDocOnlyCfgAttribute(impl.attrs) &&
                            unwrapSynType(impl.selfType) !is SynType.Reference &&
                            impl.traitPath?.path?.lastIdentText() == "Display" &&
                            impl.items.any { fn ->
                                fn is ImplItem.Fn &&
                                    !implItemHasDocOnlyCfg(fn) &&
                                    fn.sig.cleanFnName() == "fmt" &&
                                    fn.sig.inputs.len() == 2 &&
                                    fn.sig.generics.params
                                        .isEmpty()
                            }
                    }
                if (hasDeriveTrait(item.attrs, "Debug") &&
                    !hasDisplayImpl &&
                    extraMembers.none { it.trimStart().startsWith("override fun toString(") } &&
                    !attachedImplDefinesInstanceMethod(effectiveAttachedImpls, "toString")
                ) {
                    extraMembers += "$indent    override fun toString(): String = \"${emitter.renderDerivedDebugText(item, fieldNameAndTypes)}\""
                }
                if (!isLocalItem && typeParamCount > 0 && extraMembers.none { "override fun toString(" in it }) {
                    emitter.renderTextOfInstance(item, effectiveAttachedImpls, "$indent    ")?.let { extraMembers += it }
                }
            }
            appendAutoCloseableDropBridgeIfEligible(effectiveAttachedImpls, liveField, isDataClass, useBodyPropertiesForLargeStruct, superTraits, extraMembers)
            appendAppendableWriteBridgesIfEligible(effectiveAttachedImpls, useFinalAbiLayout, superTraits, extraMembers)

            val hasOwnOrder = effectiveAttachedImpls.any { it.traitPath?.path?.lastIdentText() in setOf("PartialOrd", "Ord") }
            val derivedOrder =
                if (!derivesOrder(item) || hasOwnOrder || isLocalItem || isOpaqueHandle || liveField != null) {
                    null
                } else {
                    val isMember = item.generics.parameterNames().isEmpty()
                    val modifiers = if (isMember && !isDataClass && !useFinalAbiLayout) "${vis}open " else vis
                    renderDerivedOrder(item, typeName, fieldNameAndTypes, modifiers.replace("private ", "internal "), if (isMember) "$indent    " else indent)
                }
            if (derivedOrder != null && typeParamCount == 0) extraMembers += derivedOrder
            val classKeyword =
                when {
                    isDataClass -> "data class "
                    forceOpenFromRule -> "open class "
                    useFinalAbiLayout -> "class "
                    else -> "open class "
                }
            sb.append("$indent$vis$classKeyword$typeName$typeParams")
            var hasMultilineCtor = false
            if (ctorParams.isNotEmpty() && !useBodyPropertiesForLargeStruct) {
                hasMultilineCtor = emitter.headerContext.isBatchCrateOutput || ctorParams.any { it.contains('\n') } || ctorParams.size > 2
                emitter.appendFormattedCtorParams(sb, indent, if (forceInternalPrimaryCtor) " internal constructor" else "", ctorParams)
            }
            if (superTraits.isNotEmpty()) {
                if (hasMultilineCtor && superTraits.size >= 2) {
                    sb.append(" : ").append(superTraits.first())
                    for (st in superTraits.drop(1)) {
                        sb.append(",\n").append("$indent    $st")
                    }
                } else {
                    sb.append(" : ").append(superTraits.joinToString(", "))
                }
            }
            sb.append(whereClause)

            val constGenericProps = if (constSpecs.isEmpty()) collectConstGenericProperties() else emptyList()
            val tupleAliases = if (isOpaqueHandle) emptyList() else emitter.buildTupleStructAliasProperties(item.fields, selfTypeWithGenerics, "$indent    ")
            val extraProps =
                when {
                    useBodyPropertiesForLargeStruct -> bodyFieldProps + tupleAliases
                    swiftSafeBodyProps.isNotEmpty() -> swiftSafeBodyProps + tupleAliases
                    else -> tupleAliases
                } + constGenericProps
            val isMultiFileCrate = emitter.headerContext.isBatchCrateOutput || emitter.headerContext.crateSymbolSubpackages.isNotEmpty()
            val hasExplicitDefaultImplOrStatic =
                effectiveAttachedImpls.any { impl ->
                    impl.traitPath?.path?.lastIdentText() == "Default" ||
                        impl.items.any { it is ImplItem.Fn && !implItemHasDocOnlyCfg(it) && it.sig.cleanFnName() == "default" && !it.sig.hasSelfReceiver() }
                }
            if (!isLocalItem && !isOpaqueHandle && typeParamCount == 0 && !hasExplicitDefaultImplOrStatic && hasDeriveTrait(item.attrs, "Default")) {
                val fieldTypeByName = fieldNameAndTypes.toMap()
                val defaultArgs =
                    when (val fields = item.fields) {
                        is Fields.Named ->
                            fields.fields.named
                                .toList()
                                .filterNot { isDocOnlyCfgAttribute(it.attrs) }
                                .mapIndexed { idx, field ->
                                    val fName = rustFieldIdentToKotlin(field.ident?.toString() ?: "field$idx")
                                    val ft = fieldTypeByName[fName] ?: emitter.renderType(field.ty, typeName)
                                    emitter.renderStructFieldDefault(field.ty, ft, typeName)
                                }.joinToString(", ")
                        is Fields.Unnamed -> {
                            val unnamedList =
                                fields.fields.unnamed
                                    .toList()
                                    .filterNot { isDocOnlyCfgAttribute(it.attrs) }
                            unnamedList
                                .mapIndexed { idx, field ->
                                    val fName = tupleFieldPropertyName(idx, unnamedList.size)
                                    val ft = fieldTypeByName[fName] ?: emitter.renderType(field.ty, typeName)
                                    emitter.renderStructFieldDefault(field.ty, ft, typeName)
                                }.joinToString(", ")
                        }
                        is Fields.Unit -> ""
                    }
                val constParams = constSpecs.filter { it.defaultExpr == null }.joinToString(", ") { "${it.name}: ${it.renderedType}" }
                val arguments = (listOf(defaultArgs).filter(String::isNotEmpty) + constsToPass).joinToString(", ")
                extraCompanionMembers += "$indent        public fun default($constParams): $typeName = $typeName($arguments)"
            }
            val localStaticMembers = mutableListOf<String>()
            val memberLines =
                emitter.withOwnerSupertraitScope(superTraits, ownerIsPublic = (vis == "public ")) {
                    emitter.renderAttachedImplMembers(
                        typeName = selfTypeWithGenerics,
                        ownerGenerics = item.generics,
                        attachedImpls = effectiveAttachedImpls,
                        indent = "$indent    ",
                        extraProperties = extraProps,
                        extraMembers = extraMembers,
                        extraCompanionMembers = extraCompanionMembers,
                        isLocalClass = isLocalItem,
                        structFieldNames = fieldNameAndTypes.mapTo(linkedSetOf()) { it.first },
                        isFinalClass = isDataClass || !classKeyword.startsWith("open "),
                        isDataClass = isDataClass,
                        emitEmptyCompanion =
                            (!isLocalItem && !isDataClass && !useFinalAbiLayout && vis != "private " && isMultiFileCrate) ||
                                emitter.hasStandaloneCompanionExtensionImpl(typeName),
                        localStaticMembersOut = if (isLocalItem) localStaticMembers else null,
                        localOuterIndent = indent,
                    )
                }
            if (memberLines.isNotEmpty()) {
                sb.append(" {\n").append(memberLines)
                if (!memberLines.endsWith('\n')) sb.append('\n')
                sb.append(indent).append("}")
            }
            localLayoutFunction?.let { sb.append('\n').append(it) }
            if (derivedOrder != null && typeParamCount != 0) sb.append("\n\n").append(derivedOrder)
            for (localStatic in localStaticMembers) {
                sb.append('\n').append(localStatic)
            }
            sb.toString()
        }
    }

    private fun appendIteratorSupertraitIfApplicable(
        effectiveAttachedImpls: List<Item.Impl>,
        superTraits: MutableList<String>,
        extraMembers: MutableList<String>,
    ) {
        val iterElemTy = emitter.extractDirectIteratorItemRenderedType(effectiveAttachedImpls, "Iterator", selfTypeWithGenerics, requireOwnedSelf = false)
        val intoIterElemTy =
            if (iterElemTy == null) {
                emitter.extractDirectIteratorItemRenderedType(effectiveAttachedImpls, "IntoIterator", selfTypeWithGenerics, requireOwnedSelf = true)
            } else {
                null
            }
        val iterableElem = iterElemTy ?: intoIterElemTy ?: return
        val hasExactSize =
            iterElemTy != null &&
                !emitter.hasCrateDeclaredTrait("Iterator") &&
                !emitter.hasCrateDeclaredTrait("ExactSizeIterator") &&
                effectiveAttachedImpls.any { !isDocOnlyCfgAttribute(it.attrs) && it.traitPath?.path?.lastCleanIdent() == "ExactSizeIterator" }
        val mIndent = "$indent    "
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        if (hasExactSize) {
            if (superTraits.none { it.simpleKotlinTypeName() == "ExactSizeIterator" }) {
                val exactSizeName = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.iter.traits.exactsize.ExactSizeIterator")
                superTraits.removeAll { it.headKotlinTypePath() == "Iterable" }
                superTraits += "$exactSizeName<$selfTypeWithGenerics, $iterElemTy>"
            }
            val clonesValue =
                hasDeriveTrait(item.attrs, "Clone") ||
                    effectiveAttachedImpls.any { !isDocOnlyCfgAttribute(it.attrs) && it.traitPath?.path?.lastIdentText() == "Clone" }
            if (clonesValue && superTraits.none { it.simpleKotlinTypeName() == "Clone" }) {
                val cloneName = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.clone.Clone")
                superTraits += "$cloneName<$selfTypeWithGenerics>"
            }
            return
        }
        if (superTraits.any { it.headKotlinTypePath() == "Iterable" || it.simpleKotlinTypeName() == "ExactSizeIterator" }) return
        superTraits += "Iterable<$iterableElem>"
        val kotlinIteratorTy = emitter.stdlibIteratorTypeName()
        extraMembers +=
            if (iterElemTy != null) {
                "${mIndent}override fun iterator(): $kotlinIteratorTy<$iterElemTy> =\n" +
                    "$mIndent    object : AbstractIterator<$iterElemTy>() {\n" +
                    "$mIndent        override fun computeNext() {\n" +
                    "$mIndent            when (val v = this@$typeName.next()) {\n" +
                    "$mIndent                null -> done()\n" +
                    "$mIndent                else -> setNext(v)\n" +
                    "$mIndent            }\n" +
                    "$mIndent        }\n" +
                    "$mIndent    }"
            } else {
                val intoIterRetSimple =
                    effectiveAttachedImpls
                        .filter { !isDocOnlyCfgAttribute(it.attrs) }
                        .firstNotNullOfOrNull { impl ->
                            impl.items
                                .filterIsInstance<ImplItem.Fn>()
                                .firstOrNull { !implItemHasDocOnlyCfg(it) && it.sig.cleanFnName() == "into_iter" }
                                ?.sig
                                ?.output
                                ?.let(::extractReturnSynType)
                                ?.let { emitter.renderType(it, typeName).simpleKotlinTypeName() }
                                ?.takeIf { it.isNotEmpty() }
                        }
                if (intoIterRetSimple != null && "$intoIterRetSimple.next" in emitter.headerContext.crateCompanionExtensionSubpackages) {
                    emitter.registerCompanionExtensionImportIfNeeded("$intoIterRetSimple.next", overloadable = true)
                    "${mIndent}override fun iterator(): $kotlinIteratorTy<$intoIterElemTy> =\n" +
                        "$mIndent    object : AbstractIterator<$intoIterElemTy>() {\n" +
                        "$mIndent        private val iter = this@$typeName.intoIter()\n" +
                        "$mIndent        override fun computeNext() {\n" +
                        "$mIndent            when (val v = iter.next()) {\n" +
                        "$mIndent                null -> done()\n" +
                        "$mIndent                else -> setNext(v)\n" +
                        "$mIndent            }\n" +
                        "$mIndent        }\n" +
                        "$mIndent    }"
                } else {
                    "${mIndent}override fun iterator(): $kotlinIteratorTy<$intoIterElemTy> = this.intoIter().iterator()"
                }
            }
        if (iterElemTy != null &&
            !attachedImplDefinesInstanceMethod(effectiveAttachedImpls, "sizeHint") &&
            "sizeHint" !in emitter.inspector.instanceMethodsByType[typeName].orEmpty() &&
            superTraits.none { it.headKotlinTypePath() == "Iterator" }
        ) {
            val openMod = if (useFinalAbiLayout) "" else "open "
            val usizeTy = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.Usize")
            extraMembers += "${mIndent}public ${openMod}fun sizeHint(): Pair<$usizeTy, $usizeTy?> = Pair($usizeTy.ZERO, null)"
        }
    }

    private fun collectStructFields(effectiveAttachedImpls: List<Item.Impl>) {
        val includeDefaults = useFinalAbiLayout || emitter.hasReprSimdAttr(item.attrs)
        val escapingUnsafeCells = emitter.escapingUnsafeCellFieldsForStruct(typeName)
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        when (val fields = item.fields) {
            is Fields.Named -> {
                val seenFieldNames = hashSetOf<String>()
                val namedList = fields.fields.named.toList()
                for ((idx, field) in namedList.withIndex()) {
                    if (isDocOnlyCfgAttribute(field.attrs)) continue
                    val rawFieldIdent = field.ident?.toString()?.removePrefix("r#") ?: "field$idx"
                    val fName = rustFieldIdentToKotlin(field.ident?.toString() ?: "field$idx")
                    if (!seenFieldNames.add(fName)) continue
                    val combinedFieldHeader = emitter.renderLeadingTrivia(field, "$indent    ") + emitter.renderKDocFromAttributes(field.attrs, "$indent    ")
                    val docPrefix = if (combinedFieldHeader.isNotEmpty()) "\n$combinedFieldHeader$indent    " else ""
                    val fVis = emitter.renderVisibility(field.vis)
                    val escapingSpec = escapingUnsafeCells[fName]
                    if (escapingSpec != null) {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.AddressableLocal")
                        val fType = "AddressableLocal<${escapingSpec.innerRenderedType}>"
                        val defExpr =
                            if (includeDefaults) {
                                emitter.renderStructFieldDefaultOrNull(escapingSpec.innerSynType, escapingSpec.innerRenderedType, selfTypeWithGenerics)?.let { innerDef ->
                                    "AddressableLocal<${escapingSpec.innerRenderedType}>($innerDef, ${escapingSpec.layoutExpr})"
                                }
                            } else {
                                null
                            }
                        recordField(fName, fType, fVis, defExpr, combinedFieldHeader, docPrefix)
                        continue
                    }
                    val unwrappedFieldTy = emitter.unwrapPaddingSynType(field.ty)
                    if (useFinalAbiLayout && unwrappedFieldTy is SynType.Tuple && unwrappedFieldTy.elems.len() >= 2) {
                        for ((tIdx, elemTy) in unwrappedFieldTy.elems.toList().withIndex()) {
                            val subName = "$fName$tIdx"
                            if (!seenFieldNames.add(subName)) continue
                            val subType = emitter.renderType(elemTy, selfTypeName = selfTypeWithGenerics)
                            val subDefExpr = emitter.renderStructFieldDefaultOrNull(elemTy, subType, selfTypeWithGenerics)
                            recordField(subName, subType, fVis, subDefExpr, if (tIdx == 0) combinedFieldHeader else "", if (tIdx == 0) docPrefix else "")
                        }
                        continue
                    }
                    val isReprCStruct = StructLayoutComputer.parseStructRepr(item.attrs).isReprC
                    var fType =
                        renderFieldTypeWithCallbackHint(
                            field.ty,
                            "${fName.replaceFirstChar { it.uppercase() }}Callback",
                            isReprC = isReprCStruct,
                        )
                    if (field.vis !is Visibility.Public && fType.startsWith("List<") && emitter.structImplsMutateField(effectiveAttachedImpls, rawFieldIdent)) {
                        fType = "Mutable$fType"
                    }
                    val defExpr = if (includeDefaults) emitter.renderStructFieldDefaultOrNull(field.ty, fType, selfTypeWithGenerics) else null
                    recordField(fName, fType, fVis, defExpr, combinedFieldHeader, docPrefix)
                }
            }
            is Fields.Unnamed -> {
                val rawUnnamed = fields.fields.unnamed.toList()
                val fieldList = rawUnnamed.filterNot { isDocOnlyCfgAttribute(it.attrs) }
                val unnamedAssocs = emitter.sourceAssociatedParameters(item.generics).map { it.associated }
                for ((idx, field) in fieldList.withIndex()) {
                    val fVis = emitter.renderVisibility(field.vis)
                    val propName = tupleFieldPropertyName(idx, fieldList.size)
                    val escapingSpec = escapingUnsafeCells[propName]
                    if (escapingSpec != null) {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.AddressableLocal")
                        val fType = "AddressableLocal<${escapingSpec.innerRenderedType}>"
                        val defExpr =
                            if (includeDefaults) {
                                emitter.renderStructFieldDefaultOrNull(escapingSpec.innerSynType, escapingSpec.innerRenderedType, selfTypeWithGenerics)?.let { innerDef ->
                                    "AddressableLocal<${escapingSpec.innerRenderedType}>($innerDef, ${escapingSpec.layoutExpr})"
                                }
                            } else {
                                null
                            }
                        recordField(propName, fType, fVis, defExpr, "", "")
                        continue
                    }
                    val isReprCStruct = StructLayoutComputer.parseStructRepr(item.attrs).isReprC
                    val fType =
                        renderFieldTypeWithCallbackHint(
                            field.ty,
                            "Field${idx}Callback",
                            extraTraitAssocs = unnamedAssocs,
                            isReprC = isReprCStruct,
                        )
                    val defExpr = if (includeDefaults) emitter.renderStructFieldDefaultOrNull(field.ty, fType, selfTypeWithGenerics) else null
                    recordField(propName, fType, fVis, defExpr, "", "")
                }
            }
            is Fields.Unit -> {}
        }
    }

    private fun configureTransparentStructWrapper(
        liveField: Pair<String, String>,
        typeParams: String,
        whereClause: String,
        extraMembers: MutableList<String>,
        extraCompanionMembers: MutableList<String>,
    ): Boolean {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        for (sym in listOf("$coreNs.ptr.MutPtr", "$coreNs.mem.TypeLayout", "$coreNs.mem.TransparentTypeLayout", "$coreNs.mem.allocateNativeCell")) {
            CoreIntrinsicLowering.registerCoreImport(emitter, sym)
        }
        val (fieldName, fieldType) = liveField
        val fieldLayoutDefault =
            emitter.primitiveTypeLayoutExpression(fieldType)
                ?: if (emitter.headerContext.rustPathDependencyAbis.isNotEmpty()) {
                    val fieldSource = requireNotNull(sourceSingleField(item)).ty
                    val resolved = emitter.resolveLayoutType(fieldSource, emptyMap())
                    emitter.rustPathDependencyScalarLayout(resolved, emitter.renderType(resolved, selfTypeWithGenerics))
                } else {
                    null
                }
                ?: StructLayoutComputer.nativeWrapperFieldLayoutExpr(item, emitter)
                ?: run {
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.NativeHandleTypeLayout")
                    "NativeHandleTypeLayout()"
                }
        val transparentConcreteForSwift = !isLocalItem && vis == "public " && fieldType.trim() !in unboundedOwnerTypeParams
        val fieldIsConcreteGeneric = isFieldConcreteGeneric(fieldType)
        ctorParams.clear()
        ctorParams += "public val fieldStorage: MutPtr<$fieldType>"
        ctorParams += "public val fieldLayout: TypeLayout<$fieldType> = $fieldLayoutDefault"
        bodyFieldProps.clear()
        val setterPrefix = if (fieldIsConcreteGeneric) "internal set" else "set"
        extraMembers +=
            "$indent    public var $fieldName: $fieldType\n" +
            "$indent        get() = fieldLayout.readNative(fieldStorage.rawAddress)\n" +
            "$indent        $setterPrefix(value) { fieldLayout.writeNative(fieldStorage.rawAddress, value) }"
        val alignedFieldLayout =
            sourceStorageAlignment(item)?.let {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.AlignedTypeLayout")
                "AlignedTypeLayout(fieldLayout, ${it}L)"
            } ?: "fieldLayout"
        val secCtorVis = if (transparentConcreteForSwift) "internal" else "public"
        extraMembers +=
            "$indent    $secCtorVis constructor($fieldName: $fieldType, fieldLayout: TypeLayout<$fieldType> = $fieldLayoutDefault) : " +
            "this(allocateNativeCell($fieldName, $alignedFieldLayout), $alignedFieldLayout)"
        val pointerLayout = "TransparentTypeLayout(fieldLayout, { ptr, layout -> $selfTypeWithGenerics(ptr, layout) }, { it.$fieldName })"
        extraMembers += "$indent    public fun pointerLayout(): TypeLayout<$selfTypeWithGenerics> = $pointerLayout"
        if (transparentConcreteForSwift) {
            val fnTypeParams = if (typeParams.isNotEmpty()) "$typeParams " else ""
            extraCompanionMembers +=
                "$indent        public operator fun ${fnTypeParams}invoke($fieldName: $fieldType, fieldLayout: TypeLayout<$fieldType> = $fieldLayoutDefault): $selfTypeWithGenerics$whereClause = " +
                "$selfTypeWithGenerics($fieldName, fieldLayout)"
            extraCompanionMembers +=
                "$indent        public fun ${fnTypeParams}fromFieldStorage(fieldStorage: MutPtr<$fieldType>, fieldLayout: TypeLayout<$fieldType> = $fieldLayoutDefault): $selfTypeWithGenerics$whereClause = " +
                "$selfTypeWithGenerics(fieldStorage, fieldLayout)"
            if (hasConcreteScalarTransparentLayout(item)) {
                extraCompanionMembers +=
                    "$indent        public fun typeLayout(fieldLayout: TypeLayout<$fieldType> = $fieldLayoutDefault): TypeLayout<$selfTypeWithGenerics> = $pointerLayout"
            }
        }
        // The layout of the struct as C sees it: the field's own layout, whatever layout an instance was
        // built with. A value is written to and read from foreign memory through this.
        val declaresScalarTypeLayout = transparentConcreteForSwift && hasConcreteScalarTransparentLayout(item)
        if (!isLocalItem && !declaresScalarTypeLayout) {
            StructLayoutComputer.nativeWrapperStorageLayoutExpr(item, emitter)?.let { storageLayout ->
                extraCompanionMembers +=
                    "$indent        public fun typeLayout(): TypeLayout<$selfTypeWithGenerics> = " +
                    "TransparentTypeLayout($storageLayout, { ptr, layout -> $selfTypeWithGenerics(ptr, layout) }, { it.$fieldName })"
            }
        }
        return transparentConcreteForSwift
    }

    private fun appendAppendableWriteBridgesIfEligible(
        effectiveAttachedImpls: List<Item.Impl>,
        useFinalAbiLayout: Boolean,
        superTraits: List<String>,
        extraMembers: MutableList<String>,
    ) {
        val hasReadSuper = superTraits.any { it.headKotlinTypePath().simpleKotlinTypeName() == "Read" }
        val hasWriteSuper = superTraits.any { it.headKotlinTypePath().simpleKotlinTypeName() == "Write" }
        if (hasReadSuper && hasWriteSuper && !attachedImplDefinesInstanceMethod(effectiveAttachedImpls, "byRef")) {
            extraMembers += "$indent    public override fun byRef(): $selfTypeWithGenerics = this"
        }
        if (superTraits.none { it.headKotlinTypePath() == "Appendable" }) return
        if (!attachedImplDefinesInstanceMethod(effectiveAttachedImpls, "writeStr")) return
        val mIndent = "$indent    "
        val openMod = if (useFinalAbiLayout) "" else "open "
        if (!attachedImplDefinesInstanceMethod(effectiveAttachedImpls, "append")) {
            extraMembers += "${mIndent}public override fun append(value: CharSequence?): Appendable { this.writeStr(value?.toString() ?: \"null\"); return this }"
            extraMembers += "${mIndent}public override fun append(value: CharSequence?, startIndex: Int, endIndex: Int): Appendable { this.writeStr((value ?: \"null\").subSequence(startIndex, endIndex).toString()); return this }"
            extraMembers += "${mIndent}public override fun append(value: Char): Appendable { this.writeStr(value.toString()); return this }"
        }
        if (!attachedImplDefinesInstanceMethod(effectiveAttachedImpls, "writeFmt")) {
            val isRustLangTagged =
                emitter.headerContext.packageName?.startsWith("io.github.kotlinmania.rustlang.") == true &&
                    emitter.usesTaggedCoreResult()
            if (isRustLangTagged) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                val errRef = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.fmt.Error")
                val resName =
                    when {
                        emitter.hasDeclaredResultEnum() -> "Result"
                        "Result" in emitter.inspector.declaredTypeNames -> "$coreNs.result.Result"
                        else -> emitter.sourceResultName()
                    }
                extraMembers += "${mIndent}public ${openMod}fun writeFmt(s: String): $resName<Unit, $errRef> = this.writeStr(s)"
            } else {
                extraMembers += "${mIndent}public ${openMod}fun writeFmt(s: String) { this.writeStr(s) }"
            }
        }
    }

    private fun appendAutoCloseableDropBridgeIfEligible(
        effectiveAttachedImpls: List<Item.Impl>,
        liveField: Pair<String, String>?,
        isDataClass: Boolean,
        useBodyPropertiesForLargeStruct: Boolean,
        superTraits: MutableList<String>,
        extraMembers: MutableList<String>,
    ) {
        val dropImplEntry =
            effectiveAttachedImpls.firstNotNullOfOrNull { impl ->
                if (isDocOnlyCfgAttribute(impl.attrs)) return@firstNotNullOfOrNull null
                if (impl.traitPath?.path?.lastCleanIdent() != "Drop") return@firstNotNullOfOrNull null
                val dropFn =
                    impl.items.filterIsInstance<ImplItem.Fn>().firstOrNull { fn ->
                        val fnGenericParams = fn.sig.generics.params
                        !isDocOnlyCfgAttribute(fn.attrs) &&
                            fn.sig.hasSelfReceiver() &&
                            fn.sig.inputs.len() == 1 &&
                            fnGenericParams.isEmpty() &&
                            rustFunctionIdentToKotlin(fn.sig.ident.toString()) == "drop"
                    } ?: return@firstNotNullOfOrNull null
                impl to dropFn
            } ?: return
        val (dropImpl, dropFn) = dropImplEntry
        val allParamsForDrop =
            buildList {
                addAll(emitter.mergeGenericParams(item.generics, dropFn.sig.generics, includeOwnerParams = true))
                if (dropImpl.generics !== item.generics) addAll(dropImpl.generics.params.toList())
            }
        val dropWitnessSpecs =
            emitter.collectTypeParamWitnessSpecs(
                sig = dropFn.sig,
                combinedParams = allParamsForDrop,
                ownerWhere = item.generics.whereClause,
                implWhere = if (dropImpl.generics !== item.generics) dropImpl.generics.whereClause else null,
                fnWhere = dropFn.sig.generics.whereClause,
                block = dropFn.block,
                selfTypeName = selfTypeWithGenerics,
                suppressedBoundsOut = linkedMapOf(),
            )
        val hasWitnessedOwnerOrImplBounds = dropWitnessSpecs.isNotEmpty()
        if (!hasWitnessedOwnerOrImplBounds &&
            !isLocalItem &&
            liveField == null &&
            !useFinalAbiLayout &&
            !isDataClass &&
            !useBodyPropertiesForLargeStruct &&
            fieldNameAndTypes.none { it.first == "close" } &&
            !attachedImplDefinesInstanceMethod(effectiveAttachedImpls, "close") &&
            superTraits.none { it.simpleKotlinTypeName() == "AutoCloseable" }
        ) {
            superTraits += "AutoCloseable"
            extraMembers += "$indent    override fun close() {\n$indent        this.drop()\n$indent    }"
        }
    }

    /** The const parameters as values that the constructor is given, or that the length of an array tells: Kotlin's types have none. */
    private fun constParameterSpecs(): List<SwiftSafeFieldSpec> {
        if (isLocalItem) return emptyList()
        val seen = fieldNameAndTypes.mapTo(hashSetOf()) { it.first }
        val fields = item.fields.toList().filterNot { isDocOnlyCfgAttribute(it.attrs) }
        return item.generics.params.toList().filterIsInstance<GenericParam.ConstParam>().mapNotNull { parameter ->
            val raw = parameter.ident.cleanIdent()
            val name = rustValueIdentToKotlin(raw)
            if (!seen.add(name)) return@mapNotNull null
            val type = emitter.renderType(parameter.ty, selfTypeWithGenerics)
            val default =
                parameter.default?.expr?.let { emitter.renderExpr(it, "", selfTypeWithGenerics) }
                    ?: fields.withIndex().firstNotNullOfOrNull { (at, field) ->
                        if (extractDirectArrayLengthIdentFromSynType(field.ty, emitter.inspector.typeAliasTargets) != raw) return@firstNotNullOfOrNull null
                        fieldNameAndTypes.getOrNull(at)?.let { (array, arrayType) -> renderSizedParamLengthExpr(array, arrayType, type) }
                    }
            SwiftSafeFieldSpec(name, type, "public ", default, leadingHeader = "", docPrefix = "", isConcreteGenericForSwift = false, keyword = "val")
        }
    }

    private fun collectConstGenericProperties(): List<String> {
        if (isLocalItem) return emptyList()
        return buildList {
            val seenConstProps = fieldNameAndTypes.mapTo(hashSetOf()) { it.first }
            for (gp in item.generics.params.toList()) {
                if (gp !is GenericParam.ConstParam) continue
                val cName = rustValueIdentToKotlin(gp.ident.toString().removePrefix("r#"))
                if (!seenConstProps.add(cName)) continue
                val cType = emitter.renderType(gp.ty, selfTypeWithGenerics)
                val defVal = gp.default?.expr?.let { emitter.renderExpr(it, "", selfTypeWithGenerics) } ?: emitter.defaultOfType(cType)
                add("$indent    public val $cName: $cType = $defVal")
            }
        }
    }
}

private class UnionDeclarationEmitter(
    emitter: KotlinJ2KEmitter,
    private val item: Item.Union,
    private val attachedImpls: List<Item.Impl>,
    indent: String,
    isLocalItem: Boolean,
    private val sb: StringBuilder,
    vis: String,
    typeName: String,
) : NominalTypeDeclarationEmitter(emitter, typeName, item.generics, indent, isLocalItem, vis, ownerSimpleNameForTypeArgs = null) {
    fun emit(): String {
        val typeParams = emitter.renderTypeParameters(item.generics, selfTypeName = selfTypeWithGenerics)
        val seenFieldNames = hashSetOf<String>()
        val unionFields = item.fields.named.toList()
        val isReprCUnion = StructLayoutComputer.parseStructRepr(item.attrs).isReprC
        for ((idx, field) in unionFields.withIndex()) {
            if (isDocOnlyCfgAttribute(field.attrs)) continue
            val fName = rustFieldIdentToKotlin(field.ident?.toString() ?: "field$idx")
            if (!seenFieldNames.add(fName)) continue
            val combinedHeader = emitter.renderLeadingTrivia(field, "$indent    ") + emitter.renderKDocFromAttributes(field.attrs, "$indent    ")
            val docPrefix = if (combinedHeader.isNotEmpty()) "\n$combinedHeader$indent    " else ""
            val fVis = emitter.renderVisibility(field.vis)
            val fType =
                renderFieldTypeWithCallbackHint(
                    field.ty,
                    "${fName.replaceFirstChar { it.uppercase() }}Callback",
                    isReprC = isReprCUnion,
                )
            if (useFinalAbiLayout) {
                val defVal = emitter.renderStructFieldDefault(field.ty, fType, selfTypeWithGenerics)
                recordField(fName, fType, fVis, defVal, combinedHeader, docPrefix)
            } else {
                val nullableType = if (emitter.isAlreadyNullableRenderedType(fType)) fType else "$fType?"
                recordField(fName, nullableType, fVis, "null", combinedHeader, docPrefix, recordBodyPropertyAndNameType = false)
            }
        }
        val useBodyPropertiesForLargeUnion = useFinalAbiLayout && ctorParams.size > 64
        val needsSwiftSafeUnionCtor =
            !useBodyPropertiesForLargeUnion &&
                !isLocalItem &&
                vis == "public " &&
                fieldSpecs.any { it.vis == "public " && it.isConcreteGenericForSwift }
        val wouldHaveBeenDataClass = useFinalAbiLayout && ctorParams.size in 1..16 && typeParams.isEmpty()
        val swiftSafeUnionProps = mutableListOf<String>()
        val extraUnionMembers = mutableListOf<String>()
        val extraUnionCompanionMembers = mutableListOf<String>()
        val hasExplicitDebug = emitter.hasExplicitOriginalDebugImpl(emitter.originalFile.items, typeName)
        val filteredImpls =
            attachedImpls.filterNot { impl ->
                val traitIdent = impl.traitPath?.path?.lastIdentText()
                (!hasExplicitDebug && traitIdent == "Debug") || (useFinalAbiLayout && traitIdent == "Default")
            }
        if (needsSwiftSafeUnionCtor) {
            emitter.populateSwiftSafeCtorAndDataMethods(
                specs = fieldSpecs,
                ctorParams = ctorParams,
                swiftSafePropsOut = swiftSafeUnionProps,
                extraMembersOut = extraUnionMembers,
                extraCompanionMembersOut = extraUnionCompanionMembers,
                attachedImpls = filteredImpls,
                typeName = typeName,
                typeParamCount = typeParamCount,
                typeParams = typeParams,
                selfTypeWithGenerics = selfTypeWithGenerics,
                wouldHaveBeenDataClass = wouldHaveBeenDataClass,
                indent = indent,
            )
        }
        val isDataClass = wouldHaveBeenDataClass && !needsSwiftSafeUnionCtor
        if (isDataClass && fieldNameAndTypes.any { emitter.isPrimitiveArrayRenderedType(it.second) }) {
            extraUnionMembers.addAll(emitter.buildArrayAwareDataClassMethods(typeName, fieldNameAndTypes, "$indent    "))
        }
        if (!isLocalItem) {
            StructLayoutComputer.computeUnionLayout(item, emitter)?.let { unionLayout ->
                extraUnionCompanionMembers +=
                    StructLayoutComputer.renderUnionTypeLayoutMethod(
                        layout = unionLayout,
                        genericTypeParamsRendered = typeParams,
                        selfTypeWithGenerics = selfTypeWithGenerics,
                        indent = "$indent    ",
                        emitter = emitter,
                        usePositionalCtor = needsSwiftSafeUnionCtor,
                    )
            }
        }
        val classKeyword =
            when {
                isDataClass -> "data class "
                useFinalAbiLayout || needsSwiftSafeUnionCtor -> "class "
                else -> "open class "
            }
        sb.append("$indent$vis$classKeyword$typeName$typeParams")
        if (ctorParams.isNotEmpty() && !useBodyPropertiesForLargeUnion) {
            emitter.appendFormattedCtorParams(sb, indent, if (needsSwiftSafeUnionCtor) " internal constructor" else "", ctorParams)
        }
        val memberLines =
            emitter.renderAttachedImplMembers(
                selfTypeWithGenerics,
                item.generics,
                filteredImpls,
                "$indent    ",
                extraProperties =
                    when {
                        useBodyPropertiesForLargeUnion -> bodyFieldProps
                        swiftSafeUnionProps.isNotEmpty() -> swiftSafeUnionProps
                        else -> emptyList()
                    },
                extraMembers = extraUnionMembers,
                extraCompanionMembers = extraUnionCompanionMembers,
                isLocalClass = isLocalItem,
                structFieldNames = fieldNameAndTypes.mapTo(linkedSetOf()) { it.first },
                isFinalClass = isDataClass || !classKeyword.startsWith("open "),
            )
        if (memberLines.isNotEmpty()) {
            sb.append(" {\n$memberLines\n$indent}")
        }
        return sb.toString()
    }
}

internal fun KotlinJ2KEmitter.renderItemStruct(
    item: Item.Struct,
    attachedImpls: List<Item.Impl>,
    indent: String,
    scopeSignatures: MutableMap<String, Int> = topLevelSignatureCounts,
    isLocalItem: Boolean = false,
): String {
    val typeName = effectiveStructKotlinName(rustTypeIdentToKotlin(item.ident.toString()))
    if (!reserveUniqueSignature(scopeSignatures, "type:$typeName")) return ""
    val (sb, vis) = beginItemHeaderAndVisibility(renderLeadingTrivia(item, indent), item.attrs, item.vis, indent, isLocalItem)
    return StructDeclarationEmitter(this, item, attachedImpls, indent, isLocalItem, sb, vis, typeName).emit()
}

internal fun KotlinJ2KEmitter.renderItemUnion(
    item: Item.Union,
    attachedImpls: List<Item.Impl>,
    indent: String,
    scopeSignatures: MutableMap<String, Int> = topLevelSignatureCounts,
    isLocalItem: Boolean = false,
): String {
    val typeName = rustTypeIdentToKotlin(item.ident.toString())
    if (!reserveUniqueSignature(scopeSignatures, "type:$typeName")) return ""
    val (sb, vis) = beginItemHeaderAndVisibility(renderLeadingTrivia(item, indent), item.attrs, item.vis, indent, isLocalItem)
    return UnionDeclarationEmitter(this, item, attachedImpls, indent, isLocalItem, sb, vis, typeName).emit()
}

internal fun KotlinJ2KEmitter.hasExplicitOriginalDebugImpl(items: List<Item>, ownerTypeName: String): Boolean {
    for (sub in items) {
        when (sub) {
            is Item.Impl -> {
                if (sub.traitPath?.path?.lastIdentText() == "Debug" &&
                    extractDirectOwnerTypeName(sub.selfType, sub.generics) == ownerTypeName
                ) {
                    return true
                }
            }
            is Item.Mod -> {
                val content = sub.content
                if (content is ModContent.Inline && hasExplicitOriginalDebugImpl(content.items, ownerTypeName)) {
                    return true
                }
            }
            else -> {}
        }
    }
    return false
}

internal fun KotlinJ2KEmitter.formatEnumOffsetLiteral(offset: Int, reprNumKind: NumericKind?): String {
    val tmpl =
        activeRules().numericKindTemplates("enumOffsetLiteralTemplates")[reprNumKind ?: NumericKind.I32]
            ?: return "$offset"
    return tmpl.render { if (it == "offset") "$offset" else null }
}

internal fun KotlinJ2KEmitter.formatEnumSteppedDiscriminant(
    baseExpr: String?,
    offset: Int,
    reprNumKind: NumericKind?,
): String {
    if (baseExpr == null) return formatEnumOffsetLiteral(offset, reprNumKind)
    if (offset == 0) return baseExpr
    val stepLit =
        when (reprNumKind) {
            NumericKind.U8, NumericKind.U16, NumericKind.U32, NumericKind.USIZE -> "${offset}u"
            NumericKind.U64 -> "${offset}uL"
            NumericKind.I64 -> "${offset}L"
            else -> "$offset"
        }
    val sumExpr =
        when (reprNumKind) {
            NumericKind.U8, NumericKind.U16 -> "(($baseExpr).toUInt() + $stepLit)"
            NumericKind.I8, NumericKind.I16 -> "(($baseExpr).toInt() + $stepLit)"
            else -> "(($baseExpr) + $stepLit)"
        }
    return when (reprNumKind) {
        NumericKind.U8 -> "$sumExpr.toUByte()"
        NumericKind.U16 -> "$sumExpr.toUShort()"
        NumericKind.I8 -> "$sumExpr.toByte()"
        NumericKind.I16 -> "$sumExpr.toShort()"
        else -> sumExpr
    }
}

private val ENUM_SCALAR_CONVERSION_SPECS =
    listOf(
        "toByte" to "Byte",
        "toUByte" to "UByte",
        "toShort" to "Short",
        "toUShort" to "UShort",
        "toInt" to "Int",
        "toUInt" to "UInt",
        "toLong" to "Long",
        "toULong" to "ULong",
        "toIsize" to "Isize",
        "toUsize" to "Usize",
    )

internal fun KotlinJ2KEmitter.applyCrossFileTraitImpls(
    typeName: String,
    selfTypeWithGenerics: String,
    ownerGenerics: Generics,
    attachedImpls: List<Item.Impl>,
    indent: String,
    superTraitsOut: MutableList<String>,
    bridgeMembersOut: MutableList<String>,
) {
    if (headerContext.rawAbiMode || headerContext.crateCrossFileTraitImpls.isEmpty()) return
    val curSub = currentSubpackageString()
    val scopedSpecs =
        if (curSub.isNotEmpty()) {
            headerContext.crateCrossFileTraitImpls["$curSub.$typeName"].orEmpty()
        } else {
            emptyList()
        }
    val specs =
        scopedSpecs
            .ifEmpty { headerContext.crateCrossFileTraitImpls[typeName].orEmpty() }
            .filter { it.ownerSubpkg == curSub }
            .distinct()
    if (specs.isEmpty()) return

    val traitAsts = CrateTraitAstRegistry.lookup(headerContext.crateTraitAstRegistryKey)
    if (traitAsts.isEmpty()) return
    val existingSuperBases = superTraitsOut.mapTo(hashSetOf()) { it.headKotlinTypePath() }
    val attachedFnNames =
        attachedImpls.flatMapTo(hashSetOf()) { impl ->
            impl.items.filterIsInstance<ImplItem.Fn>().map { rustFunctionIdentToKotlin(it.sig.ident.toString()) }
        }
    val bridgeSignatures = linkedMapOf<String, Int>()
    val ns = currentNamespacePrefix()

    for (spec in specs) {
        if (spec.traitSimpleName in existingSuperBases || spec.traitSimpleName in inspector.declaredTraitsByName) continue
        val traitDecl =
            traitAsts["${spec.traitSubpkg}.${spec.traitSimpleName}"]
                ?: traitAsts[spec.traitSimpleName]
                ?: continue
        val traitFqcn =
            when {
                ns.isNullOrEmpty() -> spec.traitSimpleName
                spec.traitSubpkg.isEmpty() -> "$ns.${spec.traitSimpleName}"
                else -> "$ns.${spec.traitSubpkg}.${spec.traitSimpleName}"
            }
        val traitRef =
            if (spec.traitSubpkg == curSub) {
                spec.traitSimpleName
            } else {
                bindOrQualifyResolvedCrossSymbol(traitFqcn)
            }
        val isSelfParam =
            spec.traitSimpleName in headerContext.crateSelfParameterizedTraits ||
                "${spec.traitSubpkg}.${spec.traitSimpleName}" in headerContext.crateSelfParameterizedTraits
        existingSuperBases += spec.traitSimpleName
        superTraitsOut += if (isSelfParam) "$traitRef<$selfTypeWithGenerics>" else traitRef

        for (tItem in traitDecl.items) {
            if (tItem !is TraitItem.Fn || traitItemHasDocOnlyCfg(tItem) || !tItem.sig.hasSelfReceiver()) continue
            val methodKt = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
            if (methodKt in attachedFnNames) continue
            val bridgeFn = crossFileTraitImplMethodBridgeName(spec.traitSimpleName, methodKt)
            if (spec.implSubpkg != curSub && !ns.isNullOrEmpty()) {
                val implPkg = if (spec.implSubpkg.isEmpty()) ns else "$ns.${spec.implSubpkg}"
                if (implPkg != headerContext.packageName) {
                    extraTypePathImports += "import $implPkg.$bridgeFn"
                }
            }
            val sigHeader =
                withGenericParamScope(tItem.sig.generics) {
                    withSignatureInspectionDefScope {
                        renderFunctionSignature(
                            sig = tItem.sig,
                            visPrefix = "public ",
                            openPrefix = "override ",
                            selfTypeName = selfTypeWithGenerics,
                            ownerGenerics = ownerGenerics,
                            implGenerics = null,
                            scopeSignatures = bridgeSignatures,
                            isInterfaceMethod = false,
                            asTopLevelExtension = false,
                            isCompanionMember = false,
                            fnBlock = null,
                        )
                    }
                } ?: continue
            val forwardArgs = extractSigHeaderForwardArgs(sigHeader)
            bridgeMembersOut += "$indent$sigHeader = this.$bridgeFn(${forwardArgs.joinToString(", ")})"
        }
    }
}

internal fun KotlinJ2KEmitter.renderItemEnum(
    item: Item.Enum,
    attachedImpls: List<Item.Impl>,
    indent: String,
    scopeSignatures: MutableMap<String, Int> = topLevelSignatureCounts,
    isLocalItem: Boolean = false,
): String {
    val typeName = rustTypeIdentToKotlin(item.ident.toString())
    if (!reserveUniqueSignature(scopeSignatures, "type:$typeName")) return ""
    val useFinalAbiLayout = headerContext.rawAbiMode || headerContext.finalClasses
    val multilineHeader = useFinalAbiLayout || headerContext.isBatchCrateOutput
    val (sb, vis) = beginItemHeaderAndVisibility(renderLeadingTrivia(item, indent), item.attrs, item.vis, indent, isLocalItem)
    val variants = item.variants.toList().filterNot { isDocOnlyCfgAttribute(it.attrs) }
    val variantKotlinNames = variants.mapTo(linkedSetOf()) { rustTypeIdentToKotlin(it.ident.toString()) }
    val declaredEnumTpNames = collectGenericTypeParamNames(item.generics)
    val usedTpNames = (declaredEnumTpNames + variantKotlinNames + typeName).toMutableSet()
    val enumParamRenames = linkedMapOf<String, String>()
    for (tp in declaredEnumTpNames) {
        if (tp in variantKotlinNames || tp == typeName) {
            var candidate = "${tp}Param"
            var suffix = 0
            while (!usedTpNames.add(candidate)) candidate = "${tp}Param${suffix++}"
            enumParamRenames[tp] = candidate
        }
    }
    val prevRenamedParams = renamedTypeParamIdentifiers
    val prevEnclosingVariants = activeEnclosingEnumVariantNames
    renamedTypeParamIdentifiers = prevRenamedParams + enumParamRenames
    activeEnclosingEnumVariantNames = prevEnclosingVariants + variantKotlinNames
    return try {
        val typeArgsUse = renderTypeArgumentsFromGenerics(item.generics, ownerTypeSimpleName = typeName)
        val selfTypeWithGenerics = typeName + typeArgsUse
        val namedEnumAssocs = sourceAssociatedParameters(item.generics, typeName).map { it.associated }
        val (typeParams, rawSuperTraits) =
            withGenericParamScope(item.generics, extraTypeParams = enumParamRenames.values + namedEnumAssocs) {
                renderTypeParameters(item.generics, selfTypeName = selfTypeWithGenerics, allowFnTypeBounds = true) to
                    renderDistinctSuperTraits(attachedImpls, selfTypeWithGenerics, ownerIsPublic = (vis == "public "))
            }
        val superTraits = rawSuperTraits.toMutableList()
        val crossFileBridgeMembers = mutableListOf<String>()
        if (!isLocalItem) {
            withGenericParamScope(item.generics, extraTypeParams = enumParamRenames.values + namedEnumAssocs) {
                applyCrossFileTraitImpls(
                    typeName = typeName,
                    selfTypeWithGenerics = selfTypeWithGenerics,
                    ownerGenerics = item.generics,
                    attachedImpls = attachedImpls,
                    indent = "$indent    ",
                    superTraitsOut = superTraits,
                    bridgeMembersOut = crossFileBridgeMembers,
                )
            }
        }
        if (variants.isEmpty() && typeParams.isEmpty() && superTraits.isEmpty() && attachedImpls.isEmpty()) {
            val emptyClassKw = if (useFinalAbiLayout) "class " else "open class "
            val ctorSig = if (multilineHeader) "(\n$indent    public val handle: Long = -1L,\n$indent)" else "(public val handle: Long = -1L)"
            sb.append("${indent}${vis}${emptyClassKw}$typeName$ctorSig {\n$indent    public val ptr: Long get() = handle\n$indent}")
            return sb.toString()
        }
        if (variants.isEmpty() && typeParams.isEmpty()) {
            val attachedMembers =
                withOwnerSupertraitScope(superTraits, ownerIsPublic = (vis == "public "), includeReceiverlessMethods = true) {
                    renderAttachedImplMembers(
                        typeName = selfTypeWithGenerics,
                        ownerGenerics = item.generics,
                        attachedImpls = attachedImpls,
                        indent = "$indent    ",
                        extraMembers = crossFileBridgeMembers,
                        isLocalClass = isLocalItem,
                        isObjectOwner = true,
                    )
                }
            sb.append("${indent}${vis}object $typeName")
            if (superTraits.isNotEmpty()) sb.append(" : ").append(superTraits.joinToString(", "))
            if (attachedMembers.isNotBlank()) sb.append(" {\n$attachedMembers\n$indent}")
            return sb.toString()
        }
        val isSimpleEnum = variants.isNotEmpty() && variants.all { it.fields is Fields.Unit }
        val fixedWidthReprType = if (isLocalItem) null else fixedWidthFieldlessEnumReprType(item)
        val hasVariantCollidingWithTypeName = isSimpleEnum && variants.any { rustTypeIdentToKotlin(it.ident.toString()) == typeName }
        if ((useFinalAbiLayout || hasVariantCollidingWithTypeName) && isSimpleEnum && typeParams.isEmpty() && superTraits.isEmpty()) {
            return renderReprKotlinEnumClass(
                sb,
                item,
                variants,
                attachedImpls,
                typeName,
                selfTypeWithGenerics,
                vis,
                indent,
                isLocalItem,
                multilineHeader,
                fixedWidthReprType,
            )
        }

        val enumLayoutMembers =
            fixedWidthReprType
                ?.let { reprType ->
                    listOf(renderFixedWidthEnumLayoutMember(typeName, reprType, variantKotlinNames.toList(), "$indent        "))
                }.orEmpty()
        val enumAssocTypeParamNames = sourceAssociatedParameters(item.generics).map { it.associated }
        val attachedMembers =
            withOwnerSupertraitScope(superTraits, ownerIsPublic = (vis == "public ")) {
                withGenericParamScope(item.generics, extraTypeParams = enumParamRenames.values + enumAssocTypeParamNames) {
                    renderAttachedImplMembers(
                        selfTypeWithGenerics,
                        item.generics,
                        attachedImpls,
                        "$indent    ",
                        extraMembers = crossFileBridgeMembers,
                        extraCompanionMembers = enumLayoutMembers,
                        isLocalClass = isLocalItem,
                        emitEmptyCompanion = hasStandaloneCompanionExtensionImpl(typeName),
                        isSealedClass = true,
                        isSimpleSealedEnum = isSimpleEnum,
                    )
                }
            }
        val hasDiscriminants = isSimpleEnum && typeParams.isEmpty() && variants.any { it.discriminant != null }
        val reprKotlinType = fixedWidthReprType ?: if (hasDiscriminants) (extractEnumReprKotlinType(item.attrs) ?: "Int") else null
        val reprNumKind = reprKotlinType?.let(this::resolveNumericKind)

        sb.append("${indent}${vis}sealed class $typeName$typeParams")
        if (reprKotlinType != null) {
            sb.append(
                if (multilineHeader) {
                    "(\n$indent    public val value: $reprKotlinType,\n$indent)"
                } else {
                    "(public val value: $reprKotlinType)"
                },
            )
        }
        if (superTraits.isNotEmpty()) {
            if (reprKotlinType != null && multilineHeader && superTraits.size >= 2) {
                sb.append(" : ").append(superTraits.first())
                for (st in superTraits.drop(1)) {
                    sb.append(",\n").append("$indent    $st")
                }
            } else {
                sb.append(" : ").append(superTraits.joinToString(", "))
            }
        }
        sb.append(" {\n")

        withGenericParamScope(item.generics, extraTypeParams = enumParamRenames.values + enumAssocTypeParamNames) {
            var prevVariantName: String? = null
            for (v in variants) {
                val vName = rustTypeIdentToKotlin(v.ident.toString())
                val discArg =
                    if (reprKotlinType != null) {
                        val explicitExpr = v.discriminant?.expr
                        when {
                            explicitExpr != null ->
                                renderTypedNumericInitializer(explicitExpr, reprNumKind, "$indent    ", selfTypeName = selfTypeWithGenerics)
                            prevVariantName != null -> formatSealedVariantStep("$prevVariantName.value", reprNumKind)
                            else -> defaultOfType(reprKotlinType)
                        }
                    } else {
                        null
                    }
                val renderedVariant =
                    renderEnumVariantClass(
                        variant = v,
                        enumName = typeName,
                        enumGenerics = item.generics,
                        enumTypeParams = typeParams,
                        enumTypeArgsUse = typeArgsUse,
                        indent = "$indent    ",
                        discriminantArg = discArg,
                        isPublicEnum = !isLocalItem && vis == "public ",
                    )
                val trimmedVariant = renderedVariant.trimStart()
                if (prevVariantName != null && (trimmedVariant.startsWith("/**") || trimmedVariant.startsWith("//"))) {
                    sb.append('\n')
                }
                sb.append(renderedVariant).append('\n')
                prevVariantName = vName
            }
        }

        val enumTypeParamNamesList = declaredEnumTpNames.map { enumParamRenames[it] ?: it }
        val variantRawNames = variants.mapTo(hashSetOf()) { it.ident.toString().removePrefix("r#") }
        if (enumTypeParamNamesList.size == 2) {
            val (firstTp, secondTp) = enumTypeParamNamesList[0] to enumTypeParamNamesList[1]
            if (typeName in setOf("Result", "RustResult") && "Ok" in variantRawNames && "Err" in variantRawNames) {
                appendTwoVariantAccessorPair(sb, indent, "okValue", "Ok", firstTp, "errValue", "Err", secondTp)
            } else if (typeName == "ControlFlow" && "Break" in variantRawNames && "Continue" in variantRawNames) {
                appendTwoVariantAccessorPair(sb, indent, "cfBreakValue", "Break", firstTp, "cfContinueValue", "Continue", secondTp)
            }
        }
        if (hasDeriveTrait(item.attrs, "PartialEq")) {
            sb.append("\n$indent    public fun rustEquals(other: $selfTypeWithGenerics): ${kotlinBuiltinTypeName("Boolean")} = this == other\n")
        }
        if (isSimpleEnum && typeParams.isEmpty() && variants.isNotEmpty()) {
            if (reprKotlinType != null) {
                appendDiscriminantConversionMethods(sb, indent, attachedMembers, "value", reprKotlinType)
            } else {
                val intRetType = kotlinBuiltinTypeName("Int")
                val variantBranches = variants.mapIndexed { idx, v -> "$indent            ${rustTypeIdentToKotlin(v.ident.toString())} -> $idx" }
                sb.append("\n$indent    private fun kmDiscriminant(): $intRetType =\n$indent        when (this) {\n${variantBranches.joinToString("\n")}\n$indent        }\n")
                appendDiscriminantConversionMethods(sb, indent, attachedMembers, "kmDiscriminant()", intRetType)
            }
        }
        if (typeParams.isEmpty()) enumCloneText(item, typeName, "$indent    ")?.let { sb.append('\n').append(it).append('\n') }
        if (hasDeriveTrait(item.attrs, "Debug") && !useFinalAbiLayout && "fun toString(" !in attachedMembers) {
            withGenericParamScope(item.generics, extraTypeParams = enumParamRenames.values + enumAssocTypeParamNames) {
                renderDerivedDebug(item, selfTypeWithGenerics, "$indent    ")
            }?.let { sb.append('\n').append(it).append('\n') }
        }
        if (attachedMembers.isNotEmpty()) sb.append('\n').append(attachedMembers).append('\n')
        sb.append(indent).append("}")
        sb.toString()
    } finally {
        activeEnclosingEnumVariantNames = prevEnclosingVariants
        renamedTypeParamIdentifiers = prevRenamedParams
    }
}

private fun KotlinJ2KEmitter.renderReprKotlinEnumClass(
    sb: StringBuilder,
    item: Item.Enum,
    variants: List<Variant>,
    attachedImpls: List<Item.Impl>,
    typeName: String,
    selfTypeWithGenerics: String,
    vis: String,
    indent: String,
    isLocalItem: Boolean,
    multilineHeader: Boolean,
    fixedWidthReprType: String?,
): String {
    val reprKotlinType = fixedWidthReprType ?: extractEnumReprKotlinType(item.attrs) ?: "UInt"
    val reprNumKind = resolveNumericKind(reprKotlinType) ?: NumericKind.U32
    val entries = variants.map { reprKotlinEnumEntryName(it, typeName) }.distinct()
    val enumLayoutMembers =
        if (fixedWidthReprType != null) {
            listOf(renderFixedWidthEnumLayoutMember(typeName, fixedWidthReprType, entries, "$indent        "))
        } else if (entries.isNotEmpty()) {
            listOf(renderEnumFromValueMember(typeName, reprKotlinType, entries, "$indent        "))
        } else {
            emptyList()
        }
    val enumFilteredImpls =
        attachedImpls.filterNot { it.traitPath?.path?.lastIdentText() in setOf("Clone", "Default") }
    val attachedMembers =
        withOwnerSupertraitScope(emptyList(), ownerIsPublic = (vis == "public "), clearOverrides = true) {
            renderAttachedImplMembers(
                selfTypeWithGenerics,
                item.generics,
                enumFilteredImpls,
                "$indent    ",
                extraCompanionMembers = enumLayoutMembers,
                isLocalClass = isLocalItem,
                isEnumClass = true,
                emitEmptyCompanion = hasStandaloneCompanionExtensionImpl(typeName),
            )
        }
    val ctorSig = if (multilineHeader) "(\n$indent    public val value: $reprKotlinType,\n$indent)" else "(public val value: $reprKotlinType)"
    sb.append("${indent}${vis}enum class $typeName$ctorSig {\n")
    var baseDiscExpr: String? = null
    var stepOffset = 0
    val seenEntryNames = hashSetOf<String>()
    val entryLines = mutableListOf<String>()
    for (v in variants) {
        val entryName = reprKotlinEnumEntryName(v, typeName)
        if (!seenEntryNames.add(entryName)) continue
        val vHeader = renderLeadingTrivia(v, "$indent    ") + renderKDocFromAttributes(v.attrs, "$indent    ")
        val explicitExpr = v.discriminant?.expr
        val discArg =
            if (explicitExpr != null) {
                val rendered = renderTypedNumericInitializer(explicitExpr, reprNumKind, "$indent    ", selfTypeName = selfTypeWithGenerics)
                baseDiscExpr = rendered
                stepOffset = 1
                rendered
            } else {
                formatEnumSteppedDiscriminant(baseDiscExpr, stepOffset++, reprNumKind)
            }
        entryLines += "$vHeader$indent    $entryName($discArg)"
    }
    if (attachedMembers.isNotEmpty()) {
        sb.append(entryLines.joinToString(",\n")).append(";\n")
        if (fixedWidthReprType != null) {
            appendDiscriminantConversionMethods(sb, indent, attachedMembers, "value", reprKotlinType)
        }
        sb.append('\n').append(attachedMembers).append('\n')
    } else {
        sb.append(entryLines.joinToString(",\n")).append(",\n")
    }
    sb.append(indent).append("}")
    return sb.toString()
}

private val FIXED_WIDTH_ENUM_REPRS = setOf("i8", "u8", "i16", "u16", "i32", "u32", "i64", "u64")

internal fun KotlinJ2KEmitter.fixedWidthFieldlessEnumReprType(item: Item.Enum): String? {
    val repr = extractEnumReprRustIdent(item.attrs)?.takeIf { it in FIXED_WIDTH_ENUM_REPRS } ?: return null
    val variants = item.variants.toList().filterNot { isDocOnlyCfgAttribute(it.attrs) }
    if (!item.generics.params.isEmpty() || variants.isEmpty() || variants.any { it.fields !is Fields.Unit }) return null
    return kotlinBuiltinTypeName(rustTypeIdentToKotlin(repr))
}

private fun KotlinJ2KEmitter.reprKotlinEnumEntryName(variant: Variant, typeName: String): String {
    val rawName = variant.ident.cleanIdent()
    val name = if (isScreamingSnakeIdent(rawName)) rustConstIdentToKotlin(rawName) else rustTypeIdentToKotlin(rawName)
    return if (name == typeName) "${name}Variant" else name
}

private fun renderEnumFromValueMember(
    typeName: String,
    reprType: String,
    variantNames: List<String>,
    indent: String,
): String =
    buildString {
        appendLine("${indent}public fun fromValue(value: $reprType): $typeName =")
        appendLine("$indent    when (value) {")
        for (variant in variantNames) {
            appendLine("$indent        $typeName.$variant.value -> $typeName.$variant")
        }
        appendLine("$indent        else -> throw IllegalArgumentException(\"Invalid $typeName discriminant: \" + value)")
        append("$indent    }")
    }

private fun KotlinJ2KEmitter.renderFixedWidthEnumLayoutMember(
    typeName: String,
    reprType: String,
    variantNames: List<String>,
    indent: String,
): String {
    val memPkg = "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.mem"
    val typeLayout = bindOrQualifyResolvedCrossSymbol("$memPkg.TypeLayout")
    val transparentLayout = bindOrQualifyResolvedCrossSymbol("$memPkg.TransparentTypeLayout")
    val primitiveLayout = requireNotNull(primitiveTypeLayoutExpression(reprType))
    return buildString {
        appendLine(renderEnumFromValueMember(typeName, reprType, variantNames, indent))
        appendLine()
        appendLine("${indent}public fun typeLayout(): $typeLayout<$typeName> =")
        append("$indent    $transparentLayout<$typeName, $reprType>($primitiveLayout, ::fromValue, { it.value })")
    }
}

private fun formatSealedVariantStep(prevValueExpr: String, reprNumKind: NumericKind?): String {
    val stepOne =
        when (reprNumKind) {
            NumericKind.U8, NumericKind.U16, NumericKind.U32, NumericKind.USIZE -> "1u"
            NumericKind.U64 -> "1uL"
            NumericKind.I64 -> "1L"
            else -> "1"
        }
    val rawStep = "$prevValueExpr + $stepOne"
    return when (reprNumKind) {
        NumericKind.U8 -> "($rawStep).toUByte()"
        NumericKind.U16 -> "($rawStep).toUShort()"
        NumericKind.I8 -> "($rawStep).toByte()"
        NumericKind.I16 -> "($rawStep).toShort()"
        else -> rawStep
    }
}

private fun appendTwoVariantAccessorPair(
    sb: StringBuilder,
    indent: String,
    firstFn: String,
    firstVariant: String,
    firstTp: String,
    secondFn: String,
    secondVariant: String,
    secondTp: String,
) {
    sb.append("\n$indent    public fun $firstFn(): $firstTp = when (this) { is $firstVariant -> value; is $secondVariant -> error(\"not $firstVariant\") }\n")
    sb.append("$indent    public fun $secondFn(): $secondTp = when (this) { is $secondVariant -> value; is $firstVariant -> error(\"not $secondVariant\") }\n")
}

private fun KotlinJ2KEmitter.appendDiscriminantConversionMethods(
    sb: StringBuilder,
    indent: String,
    attachedMembers: String,
    sourceExpr: String,
    directType: String,
) {
    val memberWalker = KotlinTokenWalker(attachedMembers)
    for ((fnName, retType) in ENUM_SCALAR_CONVERSION_SPECS) {
        if (headerContext.rawAbiMode && retType.endsWith("size")) continue
        if (!memberWalker.declaresFunctionNamed(fnName)) {
            val renderedRet = kotlinBuiltinTypeName(retType)
            val bodyExpr = if (renderedRet == directType) sourceExpr else "$sourceExpr.$fnName()"
            sb.append("\n$indent    public fun $fnName(): $renderedRet = $bodyExpr\n")
        }
    }
}

internal fun KotlinJ2KEmitter.renderEnumVariantClass(
    variant: Variant,
    enumName: String,
    enumGenerics: Generics,
    enumTypeParams: String,
    enumTypeArgsUse: String,
    indent: String,
    discriminantArg: String? = null,
    isPublicEnum: Boolean = true,
): String {
    val sb = StringBuilder()
    sb.append(renderLeadingTrivia(variant, indent))
    sb.append(renderKDocFromAttributes(variant.attrs, indent))
    val vName = rustTypeIdentToKotlin(variant.ident.toString())
    val enumSelfType = enumName + enumTypeArgsUse
    val variantSelfType = vName + enumTypeArgsUse
    val unboundedEnumTypeParams = collectUnboundedGenericTypeParamNames(enumGenerics, renamedTypeParamIdentifiers)
    val typeParamCount = enumGenerics.params.toList().count { it is GenericParam.TypeParam }
    val superCallArgs = discriminantArg.orEmpty()
    when (val fields = variant.fields) {
        is Fields.Unit -> {
            if (enumTypeParams.isEmpty()) {
                sb.append("${indent}public data object $vName : $enumName($superCallArgs)")
            } else {
                val starArgs = (1..typeParamCount).joinToString(", ") { "*" }
                val typeCheck = if (starArgs.isEmpty()) vName else "$vName<$starArgs>"
                sb.append("${indent}public class $vName$enumTypeParams() : $enumName$enumTypeArgsUse($superCallArgs) {\n")
                sb.append("$indent    override fun equals(other: Any?): Boolean = other is $typeCheck\n")
                sb.append("$indent    override fun hashCode(): Int = \"$enumName::$vName\".hashCode()\n")
                sb.append("$indent}")
            }
            return sb.toString()
        }
        is Fields.Unnamed -> {
            val list = fields.fields.unnamed.toList()
            val specs =
                list.mapIndexed { idx, f ->
                    val pName = tupleFieldPropertyName(idx, list.size)
                    val pType = renderType(f.ty, selfTypeName = enumSelfType)
                    SwiftSafeFieldSpec(pName, pType, "public ", null, "", "", isPublicEnum && isConcreteGenericTypeForSwiftExport(pType, unboundedEnumTypeParams))
                }
            appendEnumVariantWithFields(sb, vName, variantSelfType, enumName, enumTypeParams, enumTypeArgsUse, typeParamCount, superCallArgs, specs, indent)
        }
        is Fields.Named -> {
            val seenFieldNames = hashSetOf<String>()
            val namedVariantFields = fields.fields.named.toList()
            val specs =
                namedVariantFields.mapIndexedNotNull { idx, f ->
                    if (isDocOnlyCfgAttribute(f.attrs)) return@mapIndexedNotNull null
                    val pName = rustFieldIdentToKotlin(f.ident?.toString() ?: "field$idx")
                    if (!seenFieldNames.add(pName)) return@mapIndexedNotNull null
                    val pType = renderType(f.ty, selfTypeName = enumSelfType)
                    SwiftSafeFieldSpec(pName, pType, "public ", null, "", "", isPublicEnum && isConcreteGenericTypeForSwiftExport(pType, unboundedEnumTypeParams))
                }
            appendEnumVariantWithFields(sb, vName, variantSelfType, enumName, enumTypeParams, enumTypeArgsUse, typeParamCount, superCallArgs, specs, indent)
        }
    }
    return sb.toString()
}

private fun KotlinJ2KEmitter.appendEnumVariantWithFields(
    sb: StringBuilder,
    vName: String,
    variantSelfType: String,
    enumName: String,
    enumTypeParams: String,
    enumTypeArgsUse: String,
    typeParamCount: Int,
    superCallArgs: String,
    specs: List<SwiftSafeFieldSpec>,
    indent: String,
) {
    val addErrAlias =
        enumName in setOf("Result", "RustResult") &&
            typeParamCount == 2 &&
            specs.size == 1 &&
            specs[0].name == "value" &&
            vName == "Err"
    if (specs.none { it.isConcreteGenericForSwift }) {
        if (headerContext.isBatchCrateOutput && specs.isNotEmpty()) {
            val multilineParams = specs.joinToString("\n") { "$indent    public var ${it.name}: ${it.renderedType}," }
            sb.append("${indent}public data class $vName$enumTypeParams(\n$multilineParams\n$indent) : $enumName$enumTypeArgsUse($superCallArgs)")
        } else {
            val params = specs.joinToString(", ") { "public var ${it.name}: ${it.renderedType}" }
            sb.append("${indent}public data class $vName$enumTypeParams($params) : $enumName$enumTypeArgsUse($superCallArgs)")
        }
        if (addErrAlias) {
            sb.append(" {\n$indent    public val error: ${specs[0].renderedType} get() = value\n$indent}")
        }
        return
    }
    val ctorParams =
        specs.joinToString(", ") { spec ->
            if (spec.isConcreteGenericForSwift) "${spec.name}CtorArg: ${spec.renderedType}" else "public var ${spec.name}: ${spec.renderedType}"
        }
    sb.append("${indent}public class $vName$enumTypeParams internal constructor($ctorParams) : $enumName$enumTypeArgsUse($superCallArgs) {\n")
    for (spec in specs) {
        if (spec.isConcreteGenericForSwift) {
            sb.append("$indent    public var ${spec.name}: ${spec.renderedType} = ${spec.name}CtorArg\n$indent        internal set\n")
        }
    }
    if (addErrAlias) {
        sb.append("\n$indent    public val error: ${specs[0].renderedType} get() = value\n")
    }
    for (m in buildSwiftSafeSyntheticDataMethods(vName, typeParamCount, variantSelfType, specs, includeCopyAndComponents = true, hasCopyCollision = false, memberIndent = "$indent    ")) {
        sb.append('\n').append(m).append('\n')
    }
    val companionInvoke = renderSwiftSafeCompanionInvoke(enumTypeParams, variantSelfType, specs, "$indent    ")
    sb.append("\n$indent    public companion object {\n$companionInvoke\n$indent    }\n$indent}")
}
