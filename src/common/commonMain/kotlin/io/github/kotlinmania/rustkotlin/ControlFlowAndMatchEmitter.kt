package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.rustkotlin.reused.starlark.AssignCount
import io.github.kotlinmania.syn.Arm
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.RangeLimits
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.span

private inline fun <T> KotlinJ2KEmitter.withNeutralConditionContext(block: () -> T): T {
    val savedKind = currentExpectedNumericKind
    val savedTailOk = currentTailExpectsUnitResultOk
    val savedParseTarget = currentExpectedParseTargetType
    currentExpectedNumericKind = null
    currentTailExpectsUnitResultOk = false
    currentExpectedParseTargetType = null
    return try {
        block()
    } finally {
        currentExpectedNumericKind = savedKind
        currentTailExpectsUnitResultOk = savedTailOk
        currentExpectedParseTargetType = savedParseTarget
    }
}

internal inline fun <T> KotlinJ2KEmitter.withComprehensionTypedScope(block: () -> T): T {
    val prevTyped = currentTypedLocals
    val prevScrutineeSyns = currentScrutineeSynTypes
    scopeBuilder.enterCompr()
    return try {
        block()
    } finally {
        scopeBuilder.exitCompr()
        currentTypedLocals = prevTyped
        currentScrutineeSynTypes = prevScrutineeSyns
    }
}

private fun KotlinJ2KEmitter.resolveExprSourceSynType(expr: Expr, selfTypeName: String?): SynType? {
    val core = unwrapParenOrGroupExpr(expr)
    return when (core) {
        is Expr.Reference -> resolveExprSourceSynType(core.expr, selfTypeName)
        is Expr.Unsafe -> (core.block.stmts.lastOrNull() as? Stmt.ExprStmt)?.takeIf { it.semiToken == null }?.expr?.let { resolveExprSourceSynType(it, selfTypeName) }
        is Expr.BlockExpr -> (core.block.stmts.lastOrNull() as? Stmt.ExprStmt)?.takeIf { it.semiToken == null }?.expr?.let { resolveExprSourceSynType(it, selfTypeName) }
        is Expr.Path ->
            if (core.qself == null && core.path.segments.size == 1) {
                val raw = core.path.firstCleanIdent().orEmpty()
                val kt = scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw)
                currentSourceParameterTypes[kt] ?: currentScrutineeSynTypes[kt]
            } else {
                null
            }
        is Expr.MethodCall -> {
            val rawMethod = core.method.cleanIdent()
            sourceReceiverMethodReturn(core.receiver, rawMethod)?.let { return it }
            val recvOwner =
                if (unwrapParenOrGroupExpr(core.receiver).let { it is Expr.Path && it.path.isIdent("self") }) {
                    selfTypeName?.simpleKotlinTypeName()
                } else {
                    inferExprRenderedType(core.receiver, selfTypeName)?.removeSuffix("?")?.simpleKotlinTypeName()
                }
            val sig =
                recvOwner?.let { owner ->
                    sameFileUniqueImplMethod(owner, rawMethod)?.first?.sig
                        ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, owner, rawMethod)?.first
                }
            sig?.let { extractReturnSynType(it.output) }
        }
        is Expr.Call -> {
            val fnPath = (unwrapParenOrGroupExpr(core.func) as? Expr.Path)?.takeIf { it.qself == null }?.path ?: return null
            val rawFn = fnPath.lastCleanIdent() ?: return null
            val sig =
                if (fnPath.segments.size == 1) {
                    (sameFileUniqueTopFn(rawFn) ?: CrateFnAstRegistry.lookupTopFn(headerContext.crateFnAstRegistryKey, rawFn))?.sig
                } else {
                    val ownerRaw = fnPath.segments.toList()[fnPath.segments.size - 2].cleanIdent()
                    val ownerKt = if (ownerRaw == "Self") selfTypeName?.simpleKotlinTypeName() else rustTypeIdentToKotlin(ownerRaw)
                    ownerKt?.let { owner ->
                        sameFileUniqueImplMethod(owner, rawFn)?.first?.sig
                            ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, owner, rawFn)?.first
                    }
                }
            sig?.let { extractReturnSynType(it.output) }
        }
        else -> null
    }
}

private fun unwrapSynTypePathArg(synType: SynType?, expectedHead: Set<String>, argIndex: Int): SynType? {
    val u = synType?.let(::unwrapSynType) ?: return null
    val path =
        when (u) {
            is SynType.Reference -> unwrapSynType(u.elem) as? SynType.Path
            is SynType.Path -> u
            else -> null
        } ?: return null
    val lastSeg =
        path.path.segments
            .toList()
            .lastOrNull() ?: return null
    if (lastSeg.cleanIdent() !in expectedHead) return null
    val typeArgs =
        (lastSeg.arguments as? PathArguments.AngleBracketed)
            ?.args
            ?.toList()
            .orEmpty()
            .filterIsInstance<GenericArgument.TypeArg>()
            .map { it.type }
    return typeArgs.getOrNull(argIndex)
}

private inline fun <T> KotlinJ2KEmitter.withMatchScrutineeScope(
    scrutineeExpr: Expr,
    renderedSubject: String,
    bindFreshSubject: Boolean,
    selfTypeName: String?,
    block: (subjectVar: String) -> T,
): T =
    withComprehensionTypedScope {
        val subjectVar =
            if (bindFreshSubject) {
                scopeBuilder.bindLocal("_match", "matchVal", scrutineeExpr.span()).kotlinName
            } else {
                renderedSubject
            }
        inferExprRenderedType(scrutineeExpr, selfTypeName)?.let {
            currentTypedLocals = currentTypedLocals + (subjectVar to it)
        }
        resolveExprSourceSynType(scrutineeExpr, selfTypeName)?.let {
            currentScrutineeSynTypes = currentScrutineeSynTypes + (subjectVar to it)
        }
        block(subjectVar)
    }

private fun KotlinJ2KEmitter.inferScrutineeNumericKind(scrutineeExpr: Expr, selfTypeName: String?): NumericKind? {
    inferExprNumericKind(scrutineeExpr, selfTypeName)?.let { return it }
    val rendered = inferExprRenderedType(scrutineeExpr, selfTypeName) ?: return null
    return resolveNumericKind(rendered.removeSuffix("?").trim())
}

/**
 * Shared structural base class for `syn.Pat` AST inspection, condition lowering,
 * guard binding substitution, and destructuring local extraction.
 *
 * Centralizes `Option` / `Result` / `ControlFlow` variant classification, shadowed enum-variant
 * qualification, smart-cast vs explicit-cast receiver projection, `Pat.Tuple` indexed projection,
 * and `Pat.Slice` prefix / `..` rest / tail indexing so every pattern pass shares one model.
 */
internal abstract class MatchPatternTraversal(
    protected val emitter: KotlinJ2KEmitter,
    protected val selfTypeName: String? = null,
) {
    protected fun unwrapTransparent(pat: Pat): Pat = emitter.unwrapTransparentPat(pat)

    protected fun isBindingPatIdent(pat: Pat.Ident, usedBodyIdents: Set<String>? = null): Boolean {
        val raw = pat.ident.toString().removePrefix("r#")
        if (usedBodyIdents != null && raw !in usedBodyIdents) return false
        return raw != "_" &&
            raw != "None" &&
            !emitter.isScreamingSnakeIdent(raw) &&
            raw !in emitter.inspector.declaredConstNames &&
            (!raw.first().isUpperCase() || pat.subpat != null)
    }

    protected fun resultOrControlFlowInfo(pat: Pat.TupleStruct): Pair<String, String>? =
        emitter.coreResultVariantMatchInfo(pat) ?: emitter.controlFlowVariantMatchInfo(pat)

    protected fun taggedOptionPayloadAccess(
        subjectText: String,
        info: Pair<String, String>,
        alreadySmartCast: Boolean,
    ): String = emitter.taggedOptionPayloadAccess(subjectText, info, alreadySmartCast, selfTypeName)

    protected fun resultOrControlFlowPayloadAccess(
        subjectText: String,
        info: Pair<String, String>,
        alreadySmartCast: Boolean,
    ): String {
        val scrutineeTy = emitter.resolveScrutineeRenderedType(subjectText, selfTypeName, fallbackToSelf = false)
        val isCf = info.first.startsWith("ControlFlow.")
        val subjectAtom =
            if (subjectText.all { it.isLetterOrDigit() || it == '_' || it == '.' }) {
                subjectText
            } else {
                "($subjectText)"
            }
        val recv =
            if (alreadySmartCast || !isUntypedTaggedSumScrutinee(scrutineeTy, isCf)) {
                subjectAtom
            } else {
                "($subjectText as ${info.first}<*, *>)"
            }
        return "$recv.${info.second}"
    }

    protected fun qualifiedVariantType(path: Path, subjectText: String): String {
        val rawVariantType = emitter.renderPathAsType(path, selfTypeName)
        val normalizedVariantType =
            if ('.' in rawVariantType) {
                val ownerPart = rawVariantType.substringBeforeLast('.')
                val variantPart = rawVariantType.substringAfterLast('.')
                if (ownerPart in emitter.inspector.typeAliasTargets || ownerPart in emitter.headerContext.crateTypeAliasTargetOwners) {
                    val canonicalOwner = emitter.resolveTypeAliasOwnerName(ownerPart)
                    if (canonicalOwner != ownerPart) "$canonicalOwner.$variantPart" else rawVariantType
                } else {
                    rawVariantType
                }
            } else {
                rawVariantType
            }
        return emitter.qualifyShadowedPatternVariantType(
            normalizedVariantType,
            subjectText,
            selfTypeName,
        )
    }

    protected fun canSmartCastSubject(isVariantType: String, subjectText: String, allowSmartCast: Boolean): Boolean =
        allowSmartCast &&
            isStarProjectedOrPlainCheckType(isVariantType) &&
            emitter.scopeBuilder.isSmartCastableLocalKotlinName(subjectText)

    protected fun projectedVariantReceiver(
        variantType: String,
        subjectText: String,
        bypassCast: Boolean,
    ): String =
        if (bypassCast) {
            subjectText
        } else {
            "($subjectText as ${emitter.parameterizedVariantCastType(variantType, subjectText, selfTypeName)})"
        }

    protected fun variantTupleFieldTypes(variantType: String): List<String>? {
        val ownerHead = variantType.substringBeforeLast('.', "")
        val variantPkg = ownerHead.substringBeforeLast('.', "")
        val isForeignQualifiedOwner =
            variantPkg.isNotEmpty() && variantPkg != emitter.headerContext.packageName
        if (!isForeignQualifiedOwner) {
            (
                emitter.inspector.enumVariantFieldTypes[variantType]
                    ?: emitter.inspector.enumVariantFieldTypes[variantType.substringAfterLast('.')]
            )?.map { emitter.renderType(it, selfTypeName) }?.let { return it }
        }
        val resolved =
            emitter
                .scopedAbiKeysForRenderedType(variantType)
                .firstNotNullOfOrNull {
                    emitter.headerContext.crateEnumVariantTupleFieldTypes[it]
                        ?: emitter.headerContext.externalCrateFnParamSimpleTypes[it]
                }
                ?: if (isForeignQualifiedOwner) {
                    emitter.headerContext.externalCrateFnParamSimpleTypes[variantType]
                        ?: emitter.headerContext.externalCrateFnParamSimpleTypes["${ownerHead.substringAfterLast('.')}.${variantType.substringAfterLast('.')}"]
                } else {
                    null
                }
        return resolved?.map { fieldTy ->
            if (isForeignQualifiedOwner &&
                '.' !in fieldTy.headKotlinTypePath() &&
                fieldTy.simpleKotlinTypeName() in emitter.inspector.declaredTypeNames
            ) {
                "$variantPkg.$fieldTy"
            } else {
                fieldTy
            }
        }
    }

    protected fun isScrutineeEnumNoneVariant(subjectText: String): Boolean {
        val explicitScrutineeTy = emitter.resolveScrutineeRenderedType(subjectText, selfTypeName, fallbackToSelf = false)
        if (explicitScrutineeTy != null) {
            val clean = explicitScrutineeTy.trim()
            if (clean.endsWith("?")) return false
            val base = clean.simpleKotlinTypeName()
            if (base in setOf("Option", "RustOption")) return false
            if (emitter.enumOwnerContainsVariant(base, "None")) return true
            val isKnownNonNoneType =
                base.isNotEmpty() &&
                    base != "Any" &&
                    base !in emitter.activeTypeParamNames &&
                    (
                        base in
                            setOf(
                                "Int",
                                "UInt",
                                "Long",
                                "ULong",
                                "Byte",
                                "UByte",
                                "Short",
                                "UShort",
                                "Boolean",
                                "String",
                                "Char",
                                "Unit",
                                "Float",
                                "Double",
                                "Pair",
                                "Triple",
                                "List",
                                "MutableList",
                                "Set",
                                "MutableSet",
                                "Map",
                                "MutableMap",
                                "ConstPtr",
                                "MutPtr",
                                "NonNull",
                            ) ||
                            base in emitter.inspector.declaredTypeNames ||
                            base in emitter.inspector.enumTypeNames ||
                            base in emitter.headerContext.crateSymbolSubpackages ||
                            emitter.headerContext.crateStructFieldTypes.keys
                                .any { it.startsWith("$base.") }
                    )
            if (isKnownNonNoneType) return false
        }
        if (emitter.inspector.hasLocalNoneVariant) return true
        if (emitter.findActiveBlockEnumGlobOwner("None") != null) return true
        val scrutineeBase = emitter.resolveScrutineeRenderedType(subjectText, selfTypeName)?.simpleKotlinTypeName()
        return scrutineeBase != null &&
            (scrutineeBase !in setOf("Option", "RustOption") || scrutineeBase in emitter.inspector.declaredTypeNames) &&
            emitter.enumOwnerContainsVariant(scrutineeBase, "None")
    }

    protected fun renderPathMatchCondition(
        path: Path,
        subjectText: String,
        includeSubjectReceiver: Boolean,
        asCallee: Boolean,
    ): String {
        val segs = path.segments.toList()
        val isStdNonePath =
            !isScrutineeEnumNoneVariant(subjectText) &&
                MatchPatternTraversal.isStdlibOptionVariantPath(path, "None")
        if (isStdNonePath) {
            if (emitter.isTaggedOptionScrutinee(subjectText, selfTypeName)) {
                val noneCheck = "is ${emitter.taggedOptionIsVariantCheckType("${emitter.sourceOptionName()}.None", subjectText, selfTypeName)}"
                return if (includeSubjectReceiver) "$subjectText $noneCheck" else noneCheck
            }
            if (segs.size == 1 && segs[0].ident.toString() == "None") {
                return if (includeSubjectReceiver) "$subjectText == null" else "null"
            }
        }
        val patType = qualifiedVariantType(path, subjectText)
        if (segs
                .lastOrNull()
                ?.ident
                ?.toString()
                ?.removePrefix("r#")
                ?.let { rustTypeIdentToKotlin(it) in emitter.inspector.unitStructNames } == true
        ) {
            return if (includeSubjectReceiver) "true" else "else"
        }
        if (emitter.lookupEnumVariantTypeArity(patType) > 0) {
            val target = emitter.starProjectedVariantIsType(patType)
            return if (includeSubjectReceiver) "$subjectText is $target" else "is $target"
        }
        val effectiveAsCallee =
            asCallee &&
                !(segs.size >= 2 && emitter.isScreamingSnakeIdent(segs.last().cleanIdent()))
        val exprText = emitter.renderPathAsExpression(path, selfTypeName, asCallee = effectiveAsCallee)
        return if (includeSubjectReceiver) {
            renderPatternEqualityCondition(subjectText, exprText, segs.lastOrNull()?.cleanIdent())
        } else {
            exprText
        }
    }

    protected fun isArrayKotlinTypeName(ty: String?): Boolean {
        val clean = ty?.removeSuffix("?")?.trim() ?: return false
        return clean in PRIMITIVE_ARRAY_TYPES || clean.endsWith("Array") || clean.startsWith("Array<")
    }

    protected fun renderPatternEqualityCondition(
        subjectExpr: String,
        rhsExpr: String,
        rawConstName: String? = null,
    ): String {
        val subjectTy = emitter.currentTypedLocals[subjectExpr]
        val rhsTy =
            emitter.currentTypedLocals[rhsExpr]
                ?: rawConstName?.let { emitter.inspector.declaredConstTypes[it] }?.let { emitter.renderType(it, selfTypeName) }
                ?: emitter.inspector.declaredConstTypes[rhsExpr]?.let { emitter.renderType(it, selfTypeName) }
        return if (isArrayKotlinTypeName(subjectTy) || isArrayKotlinTypeName(rhsTy)) {
            "$subjectExpr.contentEquals($rhsExpr)"
        } else {
            "$subjectExpr == $rhsExpr"
        }
    }

    internal fun renderGuardWithPatternAccess(
        basePat: Pat,
        guardExpr: Expr,
        subjectText: String,
        indent: String,
        allowSmartCast: Boolean = true,
    ): String {
        val guardAccess = linkedMapOf<String, PatternGuardBinding>()
        val unwrappedGuard = emitter.unwrapParenOrGroupExpr(guardExpr)
        val guardIsOnlyEquality =
            (unwrappedGuard as? Expr.Binary)?.let { it.op is BinOp.Eq || it.op is BinOp.Ne } == true
        PatternGuardAccessCollector(
            emitter = emitter,
            selfTypeName = selfTypeName,
            forceBangOnTupleProjection = !guardIsOnlyEquality,
        ).collect(basePat, subjectText, guardAccess, allowSmartCast)
        val prevSubstitutions = emitter.activeGuardBindingSubstitutions
        val prevTypedLocals = emitter.currentTypedLocals
        val prevNullableLocals = emitter.currentNullableLocals
        val prevSmartCastLocals = emitter.currentSmartCastNonNullLocals
        val unwrappedPat = unwrapTransparent(basePat)
        val narrowsErasedSomeSubject =
            allowSmartCast &&
                unwrappedPat is Pat.TupleStruct &&
                emitter.isOptionSomeTupleStructPat(unwrappedPat) &&
                emitter.coreOptionVariantMatchInfo(unwrappedPat, subjectText, selfTypeName) == null &&
                emitter.scopeBuilder.isSmartCastableLocalKotlinName(subjectText)
        if (narrowsErasedSomeSubject) {
            emitter.currentTypedLocals[subjectText]?.takeIf { it.endsWith("?") }?.let { nullableTy ->
                emitter.currentTypedLocals = emitter.currentTypedLocals + (subjectText to nullableTy.removeSuffix("?"))
            }
            emitter.currentNullableLocals = emitter.currentNullableLocals - subjectText
            emitter.currentSmartCastNonNullLocals = emitter.currentSmartCastNonNullLocals + subjectText
        }
        emitter.activeGuardBindingSubstitutions = prevSubstitutions + guardAccess.mapValues { (_, binding) -> binding.access }
        for ((rawName, binding) in guardAccess) {
            val subjectType =
                binding.renderedType
                    ?: emitter.resolveScrutineeRenderedType(binding.access.removeSuffix("!!"), selfTypeName, fallbackToSelf = false)
                    ?: continue
            val accessType = if (binding.access.endsWith("!!")) subjectType.removeSuffix("?") else subjectType
            val kotlinName = emitter.scopeBuilder.resolveLocalKotlinName(rawName) ?: rustValueIdentToKotlin(rawName)
            emitter.currentTypedLocals =
                emitter.currentTypedLocals +
                (rawName to accessType) +
                (kotlinName to accessType)
        }
        return try {
            emitter.renderExpr(guardExpr, indent, selfTypeName)
        } finally {
            emitter.activeGuardBindingSubstitutions = prevSubstitutions
            emitter.currentTypedLocals = prevTypedLocals
            emitter.currentNullableLocals = prevNullableLocals
            emitter.currentSmartCastNonNullLocals = prevSmartCastLocals
        }
    }

    protected inline fun forEachTupleSubpattern(
        pat: Pat.Tuple,
        subjectText: String,
        action: (sub: Pat, elemAccess: String) -> Unit,
    ) {
        val elems = pat.elems.toList()
        for ((idx, sub) in elems.withIndex()) {
            if (sub is Pat.Rest) break
            action(sub, emitter.tupleIndexExpr(subjectText, idx, elems.size))
        }
    }

    protected inline fun visitPlainTupleStructPattern(
        variantType: String,
        elems: List<Pat>,
        subjectText: String,
        allowSmartCast: Boolean,
        action: (sub: Pat, access: String) -> Unit,
    ): Boolean {
        val arity = emitter.plainTupleStructPatternArity(variantType) ?: return false
        val subjectType = emitter.resolveScrutineeRenderedType(subjectText, selfTypeName, fallbackToSelf = false)
        val receiver =
            if (subjectType?.endsWith("?") == true &&
                !(allowSmartCast && emitter.scopeBuilder.isSmartCastableLocalKotlinName(subjectText))
            ) {
                "$subjectText!!"
            } else {
                subjectText
            }
        var fieldIndex = 0
        for ((patternIndex, sub) in elems.withIndex()) {
            if (sub is Pat.Rest) {
                fieldIndex = arity - (elems.size - patternIndex - 1)
            } else {
                val fieldName = tupleFieldPropertyName(fieldIndex, arity)
                action(sub, "$receiver.$fieldName")
                fieldIndex++
            }
        }
        return true
    }

    protected inline fun visitSlicePattern(
        pat: Pat.Slice,
        subjectText: String,
        isNativeSlice: Boolean = false,
        isNativeMutSlice: Boolean = false,
        onFixedLength: (Int) -> Unit = {},
        onRestMinLength: (Int) -> Unit = {},
        onRestIdent: (Pat.Ident, String) -> Unit = { _, _ -> },
        onElem: (Pat, String) -> Unit,
    ) {
        val elems = pat.elems.toList()
        val restIdx = elems.indexOfFirst { it is Pat.Rest || (it is Pat.Ident && it.subpat is Pat.Rest) }
        if (restIdx < 0) {
            onFixedLength(elems.size)
            for ((idx, sub) in elems.withIndex()) {
                onElem(sub, "$subjectText[$idx]")
            }
            return
        }
        val suffix = elems.subList(restIdx + 1, elems.size)
        onRestMinLength(restIdx + suffix.size)
        for (idx in 0 until restIdx) {
            onElem(elems[idx], "$subjectText[$idx]")
        }
        val restPat = elems[restIdx]
        if (restPat is Pat.Ident) {
            val restAccess =
                when {
                    restIdx == 0 && suffix.isEmpty() -> subjectText
                    isNativeSlice -> {
                        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.toUsize")
                        val sliceFn = if (isNativeMutSlice) "sliceMut" else "slice"
                        if (suffix.isEmpty()) {
                            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ops.range.RangeFrom")
                            "$subjectText.$sliceFn(RangeFrom(${restIdx}u.toUsize()))"
                        } else {
                            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ops.range.Range")
                            "$subjectText.$sliceFn(Range(${restIdx}u.toUsize(), $subjectText.len - ${suffix.size}u))"
                        }
                    }
                    suffix.isEmpty() -> "$subjectText.subList($restIdx, $subjectText.size)"
                    else -> "$subjectText.subList($restIdx, $subjectText.size - ${suffix.size})"
                }
            onRestIdent(restPat, restAccess)
        }
        for ((offset, sub) in suffix.withIndex()) {
            val tailOffset = suffix.size - offset
            val tailAccess =
                if (isNativeSlice) {
                    "$subjectText[$subjectText.len - ${tailOffset}u]"
                } else {
                    "$subjectText[$subjectText.size - $tailOffset]"
                }
            onElem(sub, tailAccess)
        }
    }

    companion object {
        fun isStdlibOptionVariantPath(path: Path, variantName: String): Boolean {
            val segs = path.segments.toList()
            if (segs.size == 1 && segs[0].ident.toString() == variantName) return true
            if (segs.size < 2 || segs.last().ident.toString() != variantName) return false
            return segs.dropLast(1).all {
                val prefix = it.ident.toString()
                prefix in IGNORED_PATH_PREFIXES ||
                    prefix in STDLIB_PRELUDE_REEXPORT_MODULES ||
                    prefix == "Option" ||
                    prefix == "option"
            }
        }
    }
}

/**
 * Pure structural predicate inspector over `syn.Pat` nodes (`referencesSubject`,
 * `requiresBooleanCondition`, `isDiscriminatingSubpattern`, `bindsRawIdent`, and
 * `irrefutableConstructorKey`).
 */
internal class PatternPredicateInspector(
    emitter: KotlinJ2KEmitter,
    selfTypeName: String? = null,
) : MatchPatternTraversal(emitter, selfTypeName) {
    fun referencesSubject(pat: Pat): Boolean =
        when (val u = unwrapTransparent(pat)) {
            is Pat.Ident -> isBindingPatIdent(u) || (u.subpat != null && referencesSubject(u.subpat!!))
            is Pat.TupleStruct -> u.elems.toList().isNotEmpty()
            is Pat.Struct -> u.fields.toList().isNotEmpty()
            is Pat.Tuple -> u.elems.toList().isNotEmpty()
            is Pat.Slice -> true
            is Pat.Or -> u.cases.toList().any(::referencesSubject)
            is Pat.Guard -> referencesSubject(u.pat)
            else -> false
        }

    fun requiresBooleanCondition(pat: Pat): Boolean =
        when (val u = unwrapTransparent(pat)) {
            is Pat.Wild, is Pat.Rest, is Pat.Lit, is Pat.Path -> false
            is Pat.Range -> u.start == null || u.end == null
            is Pat.Ident -> {
                val raw = u.ident.toString().removePrefix("r#")
                val isArrayConst =
                    !isBindingPatIdent(u) &&
                        isArrayKotlinTypeName(
                            emitter.currentTypedLocals[rustConstIdentToKotlin(raw)]
                                ?: emitter.inspector.declaredConstTypes[emitter.inspector.declaredConstNames[raw] ?: raw]?.let { emitter.renderType(it, selfTypeName) },
                        )
                isArrayConst || (u.subpat?.let(::requiresBooleanCondition) ?: false)
            }
            is Pat.Or -> u.cases.toList().any(::requiresBooleanCondition)
            is Pat.Tuple -> u.elems.toList().any(::isDiscriminatingSubpattern)
            is Pat.Slice ->
                u.elems.isEmpty() ||
                    u.elems.toList().any { it !is Pat.Rest && !(it is Pat.Ident && it.subpat is Pat.Rest) }
            is Pat.TupleStruct -> {
                val elems = u.elems.toList()
                when {
                    emitter.isSyntacticallyNestedSomePat(u) -> true
                    emitter.isOptionSomeTupleStructPat(u) -> elems.firstOrNull()?.let(::requiresBooleanCondition) ?: false
                    else -> elems.any(::isDiscriminatingSubpattern)
                }
            }
            is Pat.Struct -> u.fields.toList().any { isDiscriminatingSubpattern(it.pat) }
            is Pat.Guard -> true
            else -> false
        }

    fun isDiscriminatingSubpattern(pat: Pat): Boolean =
        when (val u = unwrapTransparent(pat)) {
            is Pat.Wild, is Pat.Rest -> false
            is Pat.Ident -> {
                val raw = u.ident.toString().removePrefix("r#")
                val isIrrefutableUnitStruct = u.subpat == null && rustTypeIdentToKotlin(raw) in emitter.inspector.unitStructNames
                (!isIrrefutableUnitStruct && raw != "_" && !isBindingPatIdent(u)) || (u.subpat?.let(::isDiscriminatingSubpattern) ?: false)
            }
            is Pat.Path -> {
                val last =
                    u.path.segments
                        .toList()
                        .lastOrNull()
                        ?.ident
                        ?.toString()
                        ?.removePrefix("r#")
                last == null || rustTypeIdentToKotlin(last) !in emitter.inspector.unitStructNames
            }
            is Pat.Tuple -> u.elems.toList().any(::isDiscriminatingSubpattern)
            else -> true
        }

    fun isDiscriminatingOptionInnerPattern(pat: Pat): Boolean =
        when (val u = unwrapTransparent(pat)) {
            is Pat.Wild, is Pat.Rest -> false
            is Pat.Ident -> u.subpat != null && isDiscriminatingOptionInnerPattern(u.subpat!!)
            is Pat.Tuple -> u.elems.toList().any(::isDiscriminatingOptionInnerPattern)
            is Pat.Path -> {
                val segs = u.path.segments.toList()
                val last = segs.lastOrNull()?.ident?.toString()
                last != null && rustTypeIdentToKotlin(last) !in emitter.inspector.unitStructNames
            }
            else -> true
        }

    fun bindsRawIdent(pat: Pat, rawIdent: String): Boolean =
        when (val u = unwrapTransparent(pat)) {
            is Pat.Ident ->
                u.ident.toString().removePrefix("r#") == rawIdent ||
                    (u.subpat?.let { bindsRawIdent(it, rawIdent) } == true)
            is Pat.Tuple -> u.elems.toList().any { bindsRawIdent(it, rawIdent) }
            is Pat.TupleStruct -> u.elems.toList().any { bindsRawIdent(it, rawIdent) }
            is Pat.Slice -> u.elems.toList().any { bindsRawIdent(it, rawIdent) }
            is Pat.Or -> u.cases.toList().any { bindsRawIdent(it, rawIdent) }
            is Pat.Struct -> u.fields.toList().any { bindsRawIdent(it.pat, rawIdent) }
            else -> false
        }

    fun irrefutableConstructorKey(pat: Pat): String? =
        when (val u = unwrapTransparent(pat)) {
            is Pat.TupleStruct ->
                if (u.elems.toList().any(::isDiscriminatingSubpattern)) null else emitter.joinPathIdents(u.path)
            is Pat.Struct ->
                if (u.fields.toList().any { isDiscriminatingSubpattern(it.pat) }) null else emitter.joinPathIdents(u.path)
            is Pat.Path -> emitter.joinPathIdents(u.path)
            is Pat.Wild -> "_"
            is Pat.Ident -> if (u.subpat == null && u.ident.toString() == "_") "_" else null
            else -> null
        }
}

/**
 * Lowers `syn.Pat` into subject-scoped `when (subject)` arm headers and `if let` / `while let`
 * header expressions against an evaluated RHS.
 */
internal class SubjectMatchConditionEmitter(
    emitter: KotlinJ2KEmitter,
    selfTypeName: String?,
) : MatchPatternTraversal(emitter, selfTypeName) {
    private val predicates = PatternPredicateInspector(emitter, selfTypeName)

    fun renderSubjectArm(pat: Pat, subjectText: String, indent: String, isLastArm: Boolean): String =
        when (pat) {
            is Pat.Wild, is Pat.Rest, is Pat.Tuple, is Pat.Slice -> "else"
            is Pat.Or -> {
                val cases = pat.cases.toList().map { renderSubjectArm(it, subjectText, indent, isLastArm = false) }
                val nonElse = cases.filter { it.isNotEmpty() && it != "else" }
                if (nonElse.isEmpty()) "else" else nonElse.joinToString(", ")
            }
            is Pat.Range -> {
                val start = pat.start?.let { emitter.renderMatchRangeBound(it, subjectText, indent, selfTypeName) }
                val end = pat.end?.let { emitter.renderMatchRangeBound(it, subjectText, indent, selfTypeName) }
                val op = if (pat.limits is RangeLimits.HalfOpen) " until " else ".."
                when {
                    start != null && end != null -> "in $start$op$end"
                    start != null -> start
                    end != null -> end
                    else -> "else"
                }
            }
            is Pat.Lit -> emitter.renderMatchLit(pat.lit, emitter.currentTypedLocals[subjectText])
            is Pat.Path -> renderPathMatchCondition(pat.path, subjectText, includeSubjectReceiver = false, asCallee = true)
            is Pat.Ident -> renderSubjectArmIdent(pat, subjectText, indent, isLastArm)
            is Pat.TupleStruct -> {
                val taggedOptionInfo = emitter.coreOptionVariantMatchInfo(pat, subjectText, selfTypeName)
                val coreResultInfo = if (taggedOptionInfo == null) resultOrControlFlowInfo(pat) else null
                when {
                    taggedOptionInfo != null -> "is ${emitter.taggedOptionIsVariantCheckType(taggedOptionInfo.first, subjectText, selfTypeName)}"
                    emitter.isOptionSomeTupleStructPat(pat) -> {
                        val firstSub = pat.elems.toList().firstOrNull()
                        if (firstSub != null) {
                            val payloadKind =
                                emitter.currentTypedLocals[subjectText]
                                    ?.removeSuffix("?")
                                    ?.trim()
                                    ?.let(emitter::resolveNumericKind)
                            val savedKind = emitter.currentExpectedNumericKind
                            try {
                                if (payloadKind != null) emitter.currentExpectedNumericKind = payloadKind
                                renderSubjectArm(firstSub, subjectText, indent, isLastArm = false)
                            } finally {
                                emitter.currentExpectedNumericKind = savedKind
                            }
                        } else {
                            "else"
                        }
                    }
                    coreResultInfo != null ->
                        "is ${coreResultInfo.first}"
                    else -> {
                        val variantType = qualifiedVariantType(pat.path, subjectText)
                        if (emitter.plainTupleStructPatternArity(variantType) != null) {
                            "else"
                        } else {
                            "is ${emitter.starProjectedVariantIsType(variantType)}"
                        }
                    }
                }
            }
            is Pat.Struct -> {
                val variantType = qualifiedVariantType(pat.path, subjectText)
                if (emitter.isPlainStructPattern(pat, variantType)) {
                    "else"
                } else {
                    "is ${emitter.starProjectedVariantIsType(variantType)}"
                }
            }
            is Pat.Reference -> renderSubjectArm(pat.pat, subjectText, indent, isLastArm)
            is Pat.PatParen -> renderSubjectArm(pat.pat, subjectText, indent, isLastArm)
            is Pat.TypeAscription -> renderSubjectArm(pat.pat, subjectText, indent, isLastArm)
            is Pat.Guard -> renderSubjectArm(pat.pat, subjectText, indent, isLastArm)
            else -> "else"
        }

    private fun renderSubjectArmIdent(pat: Pat.Ident, subjectText: String, indent: String, isLastArm: Boolean): String {
        val raw = pat.ident.toString()
        val cleanRaw = raw.removePrefix("r#")
        val subpat = pat.subpat
        return when {
            subpat != null -> renderSubjectArm(subpat, subjectText, indent, isLastArm)
            raw == "_" -> "else"
            raw == "None" && !isScrutineeEnumNoneVariant(subjectText) ->
                if (emitter.isTaggedOptionScrutinee(subjectText, selfTypeName)) {
                    "is ${emitter.taggedOptionIsVariantCheckType("${emitter.sourceOptionName()}.None", subjectText, selfTypeName)}"
                } else {
                    "null"
                }
            cleanRaw in emitter.inspector.declaredConstNames -> emitter.inspector.declaredConstNames.getValue(cleanRaw)
            emitter.isScreamingSnakeIdent(raw) && !emitter.isKnownScreamingSnakeEnumVariant(raw) -> rustConstIdentToKotlin(raw)
            raw.first().isUpperCase() -> {
                val ktVar = emitter.qualifyShadowedPatternVariantType(rustTypeIdentToKotlin(raw), subjectText, selfTypeName)
                if (emitter.isGenericUnitEnumVariant(ktVar)) {
                    "is ${emitter.starProjectedVariantIsType(ktVar)}"
                } else {
                    ktVar
                }
            }
            else -> "else"
        }
    }

    fun renderIfLetAgainstRhs(
        pat: Pat,
        rhs: String,
        indent: String,
        subjectExpr: Expr? = null,
    ): String =
        when (pat) {
            is Pat.TupleStruct -> {
                val taggedOptionInfo = emitter.coreOptionVariantMatchInfo(pat, rhs, selfTypeName, subjectExpr)
                val coreResultInfo = if (taggedOptionInfo == null) resultOrControlFlowInfo(pat) else null
                when {
                    taggedOptionInfo != null ->
                        if (predicates.requiresBooleanCondition(pat)) {
                            PatternBooleanConditionEmitter(emitter, selfTypeName).render(pat, rhs, indent)
                        } else {
                            "$rhs is ${emitter.taggedOptionIsVariantCheckType(taggedOptionInfo.first, rhs, selfTypeName, subjectExpr)}"
                        }
                    emitter.isOptionSomeTupleStructPat(pat) -> {
                        val firstSub = pat.elems.toList().firstOrNull()
                        if (firstSub != null && predicates.isDiscriminatingOptionInnerPattern(firstSub)) {
                            val payloadKind =
                                (emitter.currentTypedLocals[rhs] ?: subjectExpr?.let { emitter.inferExprRenderedType(it, selfTypeName) })
                                    ?.removeSuffix("?")
                                    ?.trim()
                                    ?.let(emitter::resolveNumericKind)
                            val savedKind = emitter.currentExpectedNumericKind
                            try {
                                if (payloadKind != null) emitter.currentExpectedNumericKind = payloadKind
                                renderIfLetAgainstRhs(firstSub, rhs, indent, subjectExpr)
                            } finally {
                                emitter.currentExpectedNumericKind = savedKind
                            }
                        } else {
                            "$rhs != null"
                        }
                    }
                    predicates.requiresBooleanCondition(pat) ->
                        PatternBooleanConditionEmitter(emitter, selfTypeName).render(pat, rhs, indent)
                    coreResultInfo != null ->
                        "$rhs is ${coreResultInfo.first}"
                    else -> {
                        val variantType = qualifiedVariantType(pat.path, rhs)
                        if (emitter.plainTupleStructPatternArity(variantType) != null) {
                            "true"
                        } else {
                            "$rhs is ${emitter.starProjectedVariantIsType(variantType)}"
                        }
                    }
                }
            }
            is Pat.Struct -> {
                val variantType = qualifiedVariantType(pat.path, rhs)
                when {
                    predicates.requiresBooleanCondition(pat) ->
                        PatternBooleanConditionEmitter(emitter, selfTypeName).render(pat, rhs, indent)
                    emitter.isPlainStructPattern(pat, variantType) -> "true"
                    else -> "$rhs is ${emitter.starProjectedVariantIsType(variantType)}"
                }
            }
            is Pat.Path -> renderPathMatchCondition(pat.path, rhs, includeSubjectReceiver = true, asCallee = true)
            is Pat.Lit -> "$rhs == ${emitter.renderMatchLit(pat.lit, emitter.currentTypedLocals[rhs])}"
            is Pat.Range, is Pat.Slice, is Pat.Tuple -> PatternBooleanConditionEmitter(emitter, selfTypeName).render(pat, rhs, indent)
            is Pat.Or -> pat.cases.toList().joinToString(" || ") { renderIfLetAgainstRhs(it, rhs, indent) }
            is Pat.Ident -> {
                val raw = pat.ident.toString()
                val cleanRaw = raw.removePrefix("r#")
                val subpat = pat.subpat
                when {
                    subpat != null -> renderIfLetAgainstRhs(subpat, rhs, indent, subjectExpr)
                    raw == "None" && !isScrutineeEnumNoneVariant(rhs) ->
                        if (emitter.isTaggedOptionScrutinee(rhs, selfTypeName, subjectExpr)) {
                            "$rhs is ${emitter.taggedOptionIsVariantCheckType("${emitter.sourceOptionName()}.None", rhs, selfTypeName, subjectExpr)}"
                        } else {
                            "$rhs == null"
                        }
                    cleanRaw.firstOrNull()?.isUpperCase() == true &&
                        !emitter.isScreamingSnakeIdent(cleanRaw) &&
                        cleanRaw !in emitter.inspector.declaredConstNames -> {
                        val ktVar = emitter.qualifyShadowedPatternVariantType(rustTypeIdentToKotlin(cleanRaw), rhs, selfTypeName)
                        if (emitter.isGenericUnitEnumVariant(ktVar)) {
                            "$rhs is ${emitter.starProjectedVariantIsType(ktVar)}"
                        } else {
                            "$rhs != null"
                        }
                    }
                    else -> "$rhs != null"
                }
            }
            is Pat.Reference -> renderIfLetAgainstRhs(pat.pat, rhs, indent)
            is Pat.PatParen -> renderIfLetAgainstRhs(pat.pat, rhs, indent)
            else -> "$rhs != null"
        }
}

/**
 * Lowers `syn.Pat` trees into boolean Kotlin predicate expressions for subjectless `when { ... }`
 * match arms and nested discriminating `if let` / `while let` conditions.
 */
internal class PatternBooleanConditionEmitter(
    emitter: KotlinJ2KEmitter,
    selfTypeName: String?,
) : MatchPatternTraversal(emitter, selfTypeName) {
    fun render(
        pat: Pat,
        subjectExpr: String,
        indent: String,
        allowSmartCast: Boolean = true,
    ): String =
        when (val u = unwrapTransparent(pat)) {
            is Pat.Wild, is Pat.Rest -> "true"
            is Pat.Lit -> {
                val type = emitter.currentTypedLocals[subjectExpr]
                val text = if (u.lit is Lit.Str && type != null && emitter.isRenderedRustOwnedString(type.removeSuffix("?"))) ".asStr()" else ""
                "$subjectExpr$text == ${emitter.renderMatchLit(u.lit, type)}"
            }
            is Pat.Range -> renderRangeCondition(u, subjectExpr, indent)
            is Pat.Path -> renderPathMatchCondition(u.path, subjectExpr, includeSubjectReceiver = true, asCallee = false)
            is Pat.Ident -> renderIdentCondition(u, subjectExpr, indent, allowSmartCast)
            is Pat.TupleStruct -> renderTupleStructCondition(u, subjectExpr, indent, allowSmartCast)
            is Pat.Struct -> renderStructCondition(u, subjectExpr, indent, allowSmartCast)
            is Pat.Tuple -> {
                val parts = mutableListOf<String>()
                forEachTupleSubpattern(u, subjectExpr) { sub, elemAccess ->
                    parts += render(sub, elemAccess, indent, allowSmartCast)
                }
                emitter.combineAndConditions(parts)
            }
            is Pat.Slice -> {
                val sliceTy = emitter.resolveScrutineeRenderedType(subjectExpr, selfTypeName, fallbackToSelf = false)
                val sliceSimple =
                    sliceTy
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.asKotlinRenderedType()
                        ?.simpleName
                val isNativeSlice =
                    !emitter.headerContext.rawAbiMode && sliceSimple in setOf("SliceRef", "SliceMut", "RustArray")
                val isNativeMutSlice = isNativeSlice && sliceSimple in setOf("SliceMut", "RustArray")
                val lenProp = if (isNativeSlice) "$subjectExpr.len.toInt()" else "$subjectExpr.size"
                val elemKind =
                    (sliceTy ?: emitter.currentTypedLocals[subjectExpr])
                        ?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }
                        ?.let(emitter::resolveNumericKind)
                val savedKind = emitter.currentExpectedNumericKind
                val parts = mutableListOf<String>()
                try {
                    if (elemKind != null) emitter.currentExpectedNumericKind = elemKind
                    visitSlicePattern(
                        pat = u,
                        subjectText = subjectExpr,
                        isNativeSlice = isNativeSlice,
                        isNativeMutSlice = isNativeMutSlice,
                        onFixedLength = { len ->
                            parts += if (len == 0) "$subjectExpr.isEmpty()" else "$lenProp == $len"
                        },
                        onRestMinLength = { minLen ->
                            if (minLen > 0) parts += "$lenProp >= $minLen"
                        },
                        onElem = { sub, access ->
                            parts += render(sub, access, indent, allowSmartCast)
                        },
                    )
                } finally {
                    emitter.currentExpectedNumericKind = savedKind
                }
                emitter.combineAndConditions(parts)
            }
            is Pat.Or -> {
                val cases = u.cases.toList().map { render(it, subjectExpr, indent, allowSmartCast = false) }
                if (cases.any { it == "true" }) {
                    "true"
                } else {
                    cases.joinToString(" || ") { if (it.contains(" && ")) "($it)" else it }
                }
            }
            is Pat.Guard -> {
                val baseCond = render(u.pat, subjectExpr, indent, allowSmartCast)
                val guardCond = renderGuardWithPatternAccess(u.pat, u.guard, subjectExpr, indent, allowSmartCast)
                emitter.combineAndConditions(listOf(baseCond, guardCond))
            }
            else -> "true"
        }

    private fun renderRangeCondition(pat: Pat.Range, subjectExpr: String, indent: String): String {
        val start = pat.start?.let { emitter.renderMatchRangeBound(it, subjectExpr, indent, selfTypeName) }
        val end = pat.end?.let { emitter.renderMatchRangeBound(it, subjectExpr, indent, selfTypeName) }
        val isHalfOpen = pat.limits is RangeLimits.HalfOpen
        return when {
            start != null && end != null ->
                if (isHalfOpen) "$subjectExpr in $start until $end" else "$subjectExpr in $start..$end"
            start != null -> "$subjectExpr >= $start"
            end != null -> if (isHalfOpen) "$subjectExpr < $end" else "$subjectExpr <= $end"
            else -> "true"
        }
    }

    private fun renderIdentCondition(
        pat: Pat.Ident,
        subjectExpr: String,
        indent: String,
        allowSmartCast: Boolean,
    ): String {
        val raw = pat.ident.toString().removePrefix("r#")
        val selfCond =
            when {
                raw == "_" -> "true"
                raw == "None" && !isScrutineeEnumNoneVariant(subjectExpr) ->
                    if (emitter.isTaggedOptionScrutinee(subjectExpr, selfTypeName)) {
                        "$subjectExpr is ${emitter.taggedOptionIsVariantCheckType("${emitter.sourceOptionName()}.None", subjectExpr, selfTypeName)}"
                    } else {
                        "$subjectExpr == null"
                    }
                raw in emitter.inspector.declaredConstNames ->
                    renderPatternEqualityCondition(subjectExpr, emitter.inspector.declaredConstNames.getValue(raw), raw)
                emitter.isScreamingSnakeIdent(raw) && !emitter.isKnownScreamingSnakeEnumVariant(raw) ->
                    renderPatternEqualityCondition(subjectExpr, rustConstIdentToKotlin(raw), raw)
                raw.first().isUpperCase() && pat.subpat == null -> {
                    val ktType = emitter.qualifyShadowedPatternVariantType(rustTypeIdentToKotlin(raw), subjectExpr, selfTypeName)
                    when {
                        ktType in emitter.inspector.unitStructNames -> "true"
                        emitter.isGenericUnitEnumVariant(ktType) -> "$subjectExpr is ${emitter.starProjectedVariantIsType(ktType)}"
                        else -> "$subjectExpr == $ktType"
                    }
                }
                else -> "true"
            }
        val subCond = pat.subpat?.let { render(it, subjectExpr, indent, allowSmartCast) } ?: "true"
        return emitter.combineAndConditions(listOf(selfCond, subCond))
    }

    private fun renderTupleStructCondition(
        pat: Pat.TupleStruct,
        subjectExpr: String,
        indent: String,
        allowSmartCast: Boolean,
    ): String {
        val elems = pat.elems.toList()
        val taggedOptionInfo = emitter.coreOptionVariantMatchInfo(pat, subjectExpr, selfTypeName)
        if (taggedOptionInfo != null) {
            val checkType = emitter.taggedOptionIsVariantCheckType(taggedOptionInfo.first, subjectExpr, selfTypeName)
            val isSmartCastSubject = allowSmartCast && emitter.scopeBuilder.isSmartCastableLocalKotlinName(subjectExpr)
            val access = taggedOptionPayloadAccess(subjectExpr, taggedOptionInfo, isSmartCastSubject)
            val parts = mutableListOf("$subjectExpr is $checkType")
            val payloadKind =
                taggedOptionPayloadType(emitter.currentTypedLocals[subjectExpr])
                    ?.let(emitter::resolveNumericKind)
            val savedKind = emitter.currentExpectedNumericKind
            try {
                if (payloadKind != null) emitter.currentExpectedNumericKind = payloadKind
                elems.firstOrNull()?.let { sub ->
                    if (sub !is Pat.Rest) {
                        parts += render(sub, access, indent, allowSmartCast)
                    }
                }
            } finally {
                emitter.currentExpectedNumericKind = savedKind
            }
            return emitter.combineAndConditions(parts)
        }
        if (emitter.isOptionSomeTupleStructPat(pat)) {
            val payloadKind =
                emitter
                    .resolveScrutineeRenderedType(subjectExpr, selfTypeName, fallbackToSelf = false)
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.let(emitter::resolveNumericKind)
            val savedKind = emitter.currentExpectedNumericKind
            val innerCond =
                try {
                    if (payloadKind != null) emitter.currentExpectedNumericKind = payloadKind
                    elems.firstOrNull()?.let { render(it, subjectExpr, indent, allowSmartCast) } ?: "true"
                } finally {
                    emitter.currentExpectedNumericKind = savedKind
                }
            return emitter.combineAndConditions(listOf("$subjectExpr != null", innerCond))
        }
        val coreResultInfo = resultOrControlFlowInfo(pat)
        if (coreResultInfo != null) {
            val isCheckType = coreResultInfo.first
            val castType =
                if (coreResultInfo.first.startsWith("ControlFlow.") || ".ControlFlow." in coreResultInfo.first) {
                    coreResultInfo.first
                } else {
                    "${coreResultInfo.first}<*, *>"
                }
            val elemRecv =
                if (allowSmartCast && emitter.scopeBuilder.isSmartCastableLocalKotlinName(subjectExpr)) {
                    subjectExpr
                } else {
                    "($subjectExpr as $castType)"
                }
            val parts = mutableListOf("$subjectExpr is $isCheckType")
            elems.firstOrNull()?.let { sub ->
                if (sub !is Pat.Rest) {
                    parts += render(sub, "$elemRecv.${coreResultInfo.second}", indent, allowSmartCast)
                }
            }
            return emitter.combineAndConditions(parts)
        }
        val variantType = qualifiedVariantType(pat.path, subjectExpr)
        val structConditions = mutableListOf<String>()
        if (visitPlainTupleStructPattern(variantType, elems, subjectExpr, allowSmartCast) { sub, access ->
                structConditions += render(sub, access, indent, allowSmartCast)
            }
        ) {
            return emitter.combineAndConditions(structConditions)
        }
        val isVariantType = emitter.starProjectedVariantIsType(variantType)
        val smartCastPreservesTypes =
            canSmartCastSubject(isVariantType, subjectExpr, allowSmartCast) &&
                emitter.preservesConcreteTypeArgsOnSmartCast(isVariantType, subjectExpr, selfTypeName)
        val elemRecv =
            projectedVariantReceiver(
                variantType = variantType,
                subjectText = subjectExpr,
                bypassCast = smartCastPreservesTypes,
            )
        val parts = mutableListOf("$subjectExpr is $isVariantType")
        for ((idx, sub) in elems.withIndex()) {
            if (sub is Pat.Rest) break
            val propName = tupleFieldPropertyName(idx, elems.size)
            parts += render(sub, "$elemRecv.$propName", indent, allowSmartCast)
        }
        return emitter.combineAndConditions(parts)
    }

    private fun renderStructCondition(
        pat: Pat.Struct,
        subjectExpr: String,
        indent: String,
        allowSmartCast: Boolean,
    ): String {
        val variantType = qualifiedVariantType(pat.path, subjectExpr)
        val isPlainStruct = emitter.isPlainStructPattern(pat, variantType)
        val isVariantType = if (isPlainStruct) variantType else emitter.starProjectedVariantIsType(variantType)
        val parts = if (isPlainStruct) mutableListOf() else mutableListOf("$subjectExpr is $isVariantType")
        val structRecv =
            projectedVariantReceiver(
                variantType = variantType,
                subjectText = subjectExpr,
                bypassCast = isPlainStruct || canSmartCastSubject(isVariantType, subjectExpr, allowSmartCast),
            )
        for (fp in pat.fields.toList()) {
            val fieldName = emitter.renderMemberName(fp.member)
            parts += render(fp.pat, "$structRecv.$fieldName", indent, allowSmartCast)
        }
        return emitter.combineAndConditions(parts)
    }
}

/**
 * Collects raw pattern-binding identifiers mapped to inline subject field/element projection
 * expressions so `if <guard>` expressions inside Kotlin `when` headers can reference bound values
 * before arm body destructuring executes.
 */
private class PatternGuardAccessCollector(
    emitter: KotlinJ2KEmitter,
    selfTypeName: String?,
    private val forceBangOnTupleProjection: Boolean = false,
) : MatchPatternTraversal(emitter, selfTypeName) {
    fun collect(
        pat: Pat,
        subjectText: String,
        out: MutableMap<String, PatternGuardBinding>,
        allowSmartCast: Boolean = true,
        subjectType: String? = null,
    ) {
        when (val u = unwrapTransparent(pat)) {
            is Pat.Ident -> {
                if (isBindingPatIdent(u)) {
                    out[u.ident.toString().removePrefix("r#")] = PatternGuardBinding(subjectText, subjectType)
                }
                u.subpat?.let { collect(it, subjectText, out, allowSmartCast, subjectType) }
            }
            is Pat.TupleStruct -> collectTupleStruct(u, subjectText, out, allowSmartCast, subjectType)
            is Pat.Struct -> {
                val variantType = qualifiedVariantType(u.path, subjectText)
                val isPlainStruct = emitter.isPlainStructPattern(u, variantType)
                val isVariantType = if (isPlainStruct) variantType else emitter.starProjectedVariantIsType(variantType)
                val structRecv =
                    projectedVariantReceiver(
                        variantType = variantType,
                        subjectText = subjectText,
                        bypassCast = isPlainStruct || canSmartCastSubject(isVariantType, subjectText, allowSmartCast),
                    )
                for (fp in u.fields.toList()) {
                    val fieldName = emitter.renderMemberName(fp.member)
                    collect(fp.pat, "$structRecv.$fieldName", out, allowSmartCast)
                }
            }
            is Pat.Tuple ->
                forEachTupleSubpattern(u, subjectText) { sub, elemAccess ->
                    collect(sub, elemAccess, out, allowSmartCast)
                }
            is Pat.Slice -> {
                val sliceSimple =
                    subjectType
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.asKotlinRenderedType()
                        ?.simpleName
                val isNativeSlice =
                    !emitter.headerContext.rawAbiMode && sliceSimple in setOf("SliceRef", "SliceMut", "RustArray")
                val isNativeMutSlice = isNativeSlice && sliceSimple in setOf("SliceMut", "RustArray")
                visitSlicePattern(
                    pat = u,
                    subjectText = subjectText,
                    isNativeSlice = isNativeSlice,
                    isNativeMutSlice = isNativeMutSlice,
                    onRestIdent = { restIdent, access -> collect(restIdent, access, out, allowSmartCast) },
                    onElem = { sub, access -> collect(sub, access, out, allowSmartCast) },
                )
            }
            is Pat.Or -> {
                val cases = u.cases.toList()
                val caseMaps =
                    cases.map { c ->
                        linkedMapOf<String, PatternGuardBinding>().also { m ->
                            collect(c, subjectText, m, allowSmartCast = false, subjectType = subjectType)
                        }
                    }
                val firstMap = caseMaps.firstOrNull()
                if (firstMap != null) {
                    val effectiveSubjTy =
                        subjectType?.takeIf { it.isNotEmpty() }
                            ?: emitter.resolveScrutineeRenderedType(subjectText, selfTypeName, fallbackToSelf = false)
                    val inferredElemFromSubject =
                        effectiveSubjTy
                            ?.removeSuffix("?")
                            ?.trim()
                            ?.asKotlinRenderedType()
                            ?.typeArgs
                            ?.singleOrNull()
                            ?.takeIf { it.isNotEmpty() && it != "*" }
                    for ((rawName, firstBinding) in firstMap) {
                        val allAccesses = caseMaps.mapNotNull { it[rawName]?.access }.distinct()
                        val safeAccess =
                            if (allAccesses.size > 1 && allAccesses.all { it.startsWith("($subjectText as ") && ")!!" !in it }) {
                                val chain =
                                    allAccesses.mapIndexed { idx, acc ->
                                        if (idx < allAccesses.lastIndex) {
                                            val closeIdx = acc.indexOf(')')
                                            if (closeIdx > 0) {
                                                val castHead = acc.substring(0, closeIdx).replaceFirst(" as ", " as? ")
                                                val suffix = acc.substring(closeIdx + 1)
                                                "$castHead)?$suffix"
                                            } else {
                                                acc
                                            }
                                        } else {
                                            acc
                                        }
                                    }
                                "(${chain.joinToString(" ?: ")})"
                            } else {
                                firstBinding.access
                            }
                        out[rawName] =
                            PatternGuardBinding(
                                access = safeAccess,
                                renderedType = firstBinding.renderedType ?: inferredElemFromSubject,
                            )
                    }
                }
            }
            is Pat.Guard -> collect(u.pat, subjectText, out, allowSmartCast, subjectType)
            else -> {}
        }
    }

    private fun collectTupleStruct(
        pat: Pat.TupleStruct,
        subjectText: String,
        out: MutableMap<String, PatternGuardBinding>,
        allowSmartCast: Boolean,
        subjectType: String?,
    ) {
        val elems = pat.elems.toList()
        val taggedOptionInfo = emitter.coreOptionVariantMatchInfo(pat, subjectText, selfTypeName)
        if (taggedOptionInfo != null && elems.size == 1 && elems[0] !is Pat.Rest) {
            val isSmartCastSubject = allowSmartCast && emitter.scopeBuilder.isSmartCastableLocalKotlinName(subjectText)
            val access = taggedOptionPayloadAccess(subjectText, taggedOptionInfo, isSmartCastSubject)
            collect(elems[0], access, out, allowSmartCast)
            return
        }
        if (emitter.isOptionSomeTupleStructPat(pat) && elems.size == 1) {
            val needsBang =
                !allowSmartCast ||
                    subjectText.endsWith(".value") ||
                    (
                        forceBangOnTupleProjection &&
                            (
                                subjectText.endsWith(".first") ||
                                    subjectText.endsWith(".second") ||
                                    subjectText.endsWith(".third")
                            )
                    )
            val erasedAccess =
                if (!needsBang || subjectText.endsWith("!!")) {
                    subjectText
                } else if (subjectText.all { it.isLetterOrDigit() || it == '_' || it == '.' }) {
                    "$subjectText!!"
                } else {
                    "($subjectText)!!"
                }
            collect(elems[0], erasedAccess, out, allowSmartCast, subjectType?.removeSuffix("?"))
            return
        }
        val coreResultInfo = resultOrControlFlowInfo(pat)
        if (coreResultInfo != null && elems.size == 1 && elems[0] !is Pat.Rest) {
            val isSmartCastSubject = allowSmartCast && emitter.scopeBuilder.isSmartCastableLocalKotlinName(subjectText)
            val access = resultOrControlFlowPayloadAccess(subjectText, coreResultInfo, isSmartCastSubject)
            collect(elems[0], access, out, allowSmartCast)
            return
        }
        val variantType = qualifiedVariantType(pat.path, subjectText)
        if (visitPlainTupleStructPattern(variantType, elems, subjectText, allowSmartCast) { sub, access ->
                collect(sub, access, out, allowSmartCast)
            }
        ) {
            return
        }
        val isVariantType = emitter.starProjectedVariantIsType(variantType)
        val recv =
            projectedVariantReceiver(
                variantType = variantType,
                subjectText = subjectText,
                bypassCast = canSmartCastSubject(isVariantType, subjectText, allowSmartCast),
            )
        val fieldTypes = variantTupleFieldTypes(variantType)
        for ((idx, sub) in elems.withIndex()) {
            if (sub is Pat.Rest) break
            val propName = tupleFieldPropertyName(idx, elems.size)
            collect(sub, "$recv.$propName", out, allowSmartCast, fieldTypes?.getOrNull(idx))
        }
    }
}

private data class PatternGuardBinding(
    val access: String,
    val renderedType: String?,
)

/**
 * Emits local `val` / `var` binding declarations (and optional `&mut` enum-variant writeback
 * assignments) for `match`, `if let`, and `while let` arm bodies.
 */
internal class MatchArmBindingExtractor(
    emitter: KotlinJ2KEmitter,
    selfTypeName: String?,
    private val bindToScope: Boolean,
    private val usedBodyIdents: Set<String>?,
    private val armBody: Expr? = null,
    private val checkedBooleanCond: String? = null,
    private val finallyWritebackLinesOut: MutableList<String>? = null,
) : MatchPatternTraversal(emitter, selfTypeName) {
    fun extract(
        pat: Pat,
        subjectText: String,
        indent: String,
        subjectAlreadySmartCast: Boolean = false,
        mutRefWritebackTarget: String? = null,
        writebackLinesOut: MutableList<String>? = null,
        knownSubjectType: String? = null,
        knownSubjectSynType: SynType? = null,
    ): List<String> =
        when (val u = unwrapTransparent(pat)) {
            is Pat.Ident -> extractIdent(u, subjectText, indent, subjectAlreadySmartCast, knownSubjectType)
            is Pat.TupleStruct ->
                extractTupleStruct(
                    pat = u,
                    subjectText = subjectText,
                    indent = indent,
                    subjectAlreadySmartCast = subjectAlreadySmartCast,
                    mutRefWritebackTarget = mutRefWritebackTarget,
                    writebackLinesOut = writebackLinesOut,
                    knownSubjectType = knownSubjectType,
                    knownSubjectSynType = knownSubjectSynType,
                )
            is Pat.Struct -> {
                val variantType = qualifiedVariantType(u.path, subjectText)
                val isPlainStruct = emitter.isPlainStructPattern(u, variantType)
                val structRecv = projectedVariantReceiver(variantType, subjectText, bypassCast = subjectAlreadySmartCast || isPlainStruct)
                val lines = mutableListOf<String>()
                for (fp in u.fields.toList()) {
                    val fieldName = emitter.renderMemberName(fp.member)
                    lines += extract(fp.pat, "$structRecv.$fieldName", indent, subjectAlreadySmartCast = false)
                }
                lines
            }
            is Pat.Tuple -> {
                val lines = mutableListOf<String>()
                val rawTupleElems = u.elems.toList()
                val sourceTupleSynElems =
                    if (rawTupleElems.size >= 4 && rawTupleElems.none { it is Pat.Rest }) {
                        val syn = knownSubjectSynType ?: emitter.currentScrutineeSynTypes[subjectText]
                        val tupleSyn =
                            syn?.let(::unwrapSynType)?.let { unwrapped ->
                                if (unwrapped is SynType.Reference) unwrapSynType(unwrapped.elem) else unwrapped
                            } as? SynType.Tuple
                        tupleSyn?.elems?.toList()?.takeIf { it.size == rawTupleElems.size }
                    } else {
                        null
                    }
                var elemIdx = 0
                forEachTupleSubpattern(u, subjectText) { sub, elemAccess ->
                    val elemSyn = sourceTupleSynElems?.getOrNull(elemIdx)
                    elemIdx++
                    val elemKt =
                        elemSyn
                            ?.let { emitter.renderType(it, selfTypeName).trim() }
                            ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "*") && '*' !in it }
                    val typedAccess =
                        if (elemKt != null) {
                            if (unwrapTransparent(sub) is Pat.Ident) "$elemAccess as $elemKt" else "($elemAccess as $elemKt)"
                        } else {
                            elemAccess
                        }
                    lines += extract(sub, typedAccess, indent, subjectAlreadySmartCast = false, knownSubjectType = elemKt, knownSubjectSynType = elemSyn)
                }
                lines
            }
            is Pat.Slice -> {
                val sliceTy =
                    knownSubjectType?.takeIf { it.isNotEmpty() }
                        ?: emitter.resolveScrutineeRenderedType(subjectText, selfTypeName, fallbackToSelf = false)
                val sliceSimple =
                    sliceTy
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.asKotlinRenderedType()
                        ?.simpleName
                val isNativeSlice =
                    !emitter.headerContext.rawAbiMode && sliceSimple in setOf("SliceRef", "SliceMut", "RustArray")
                val isNativeMutSlice = isNativeSlice && sliceSimple in setOf("SliceMut", "RustArray")
                val elemTy = sliceTy?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }
                val restTy =
                    elemTy?.let {
                        when {
                            isNativeMutSlice -> "SliceMut<$it>"
                            isNativeSlice -> "SliceRef<$it>"
                            else -> "List<$it>"
                        }
                    }
                val lines = mutableListOf<String>()
                visitSlicePattern(
                    pat = u,
                    subjectText = subjectText,
                    isNativeSlice = isNativeSlice,
                    isNativeMutSlice = isNativeMutSlice,
                    onRestIdent = { restIdent, access ->
                        lines += extract(restIdent, access, indent, subjectAlreadySmartCast = false, knownSubjectType = restTy)
                    },
                    onElem = { sub, access ->
                        val elemLines = extract(sub, access, indent, subjectAlreadySmartCast = false, knownSubjectType = elemTy)
                        lines += elemLines
                        // `[first, ..] => *first = 1` writes the element, and the Kotlin name holds a copy of it.
                        val written = (unwrapTransparent(sub) as? Pat.Ident)?.ident?.cleanIdent()
                        val local =
                            elemLines
                                .singleOrNull()
                                ?.trim()
                                ?.takeIf { it.startsWith("var ") }
                                ?.removePrefix("var ")
                                ?.substringBefore(" = ")
                        if (written != null && local != null && armBody != null && emitter.armBodyMutatesBinding(armBody, written)) {
                            finallyWritebackLinesOut?.add("$indent$access = $local")
                        }
                    },
                )
                lines
            }
            is Pat.Or -> {
                val cases = u.cases.toList()
                val firstCase = cases.firstOrNull()
                if (firstCase == null) {
                    emptyList()
                } else if (cases.size > 1) {
                    val safeBindings = linkedMapOf<String, PatternGuardBinding>()
                    PatternGuardAccessCollector(emitter, selfTypeName).collect(
                        pat = u,
                        subjectText = subjectText,
                        out = safeBindings,
                        allowSmartCast = false,
                        subjectType = knownSubjectType,
                    )
                    val multiVariantBindings = safeBindings.filterValues { " ?: " in it.access }
                    val rawLines = extract(firstCase, subjectText, indent, subjectAlreadySmartCast, knownSubjectType = knownSubjectType)
                    if (multiVariantBindings.isNotEmpty()) {
                        val firstCaseBindings = linkedMapOf<String, PatternGuardBinding>()
                        PatternGuardAccessCollector(emitter, selfTypeName).collect(
                            pat = firstCase,
                            subjectText = subjectText,
                            out = firstCaseBindings,
                            allowSmartCast = false,
                            subjectType = knownSubjectType,
                        )
                        rawLines.map { line ->
                            var updated = line
                            for ((rawName, safeBinding) in multiVariantBindings) {
                                val unsafeAccess = firstCaseBindings[rawName]?.access ?: continue
                                if (unsafeAccess != safeBinding.access && updated.endsWith(" = $unsafeAccess")) {
                                    updated = updated.removeSuffix(" = $unsafeAccess") + " = ${safeBinding.access}"
                                }
                            }
                            updated
                        }
                    } else {
                        rawLines
                    }
                } else {
                    extract(firstCase, subjectText, indent, subjectAlreadySmartCast, knownSubjectType = knownSubjectType)
                }
            }
            is Pat.Guard -> extract(u.pat, subjectText, indent, subjectAlreadySmartCast, knownSubjectType = knownSubjectType)
            else -> emptyList()
        }

    private fun extractIdent(
        pat: Pat.Ident,
        subjectText: String,
        indent: String,
        subjectAlreadySmartCast: Boolean,
        knownSubjectType: String? = null,
    ): List<String> {
        val raw = pat.ident.toString().removePrefix("r#")
        val selfLine =
            if (isBindingPatIdent(pat, usedBodyIdents)) {
                val assignCount = if (pat.mutability != null) AssignCount.Any else AssignCount.AtMostOnce
                val ktName =
                    if (bindToScope) {
                        emitter.scopeBuilder.bindLocal(raw, rustValueIdentToKotlin(raw), pat.ident.span(), assignCount = assignCount).kotlinName
                    } else {
                        rustValueIdentToKotlin(raw)
                    }
                if (bindToScope) {
                    val cleanSubjectKey = subjectText.removeSuffix("!!")
                    val resolvedSubjectTy =
                        knownSubjectType?.takeIf { it.isNotEmpty() }
                            ?: emitter.resolveScrutineeRenderedType(cleanSubjectKey, selfTypeName, fallbackToSelf = false)
                    if (resolvedSubjectTy != null) {
                        val boundTy =
                            if (subjectText.endsWith("!!") || (cleanSubjectKey == subjectText && '.' !in subjectText && !subjectText.startsWith("("))) {
                                resolvedSubjectTy.removeSuffix("?")
                            } else {
                                resolvedSubjectTy
                            }
                        emitter.currentTypedLocals = emitter.currentTypedLocals + (ktName to boundTy)
                        if (boundTy.endsWith("?")) {
                            emitter.currentNullableLocals = emitter.currentNullableLocals + ktName
                        } else {
                            emitter.currentNullableLocals = emitter.currentNullableLocals - ktName
                        }
                    }
                }
                val isReassigned = pat.mutability != null || (armBody != null && emitter.exprReassignsIdent(armBody, raw))
                val kw = if (isReassigned) "var" else "val"
                if (isReassigned &&
                    finallyWritebackLinesOut != null &&
                    ktName != subjectText &&
                    subjectText.endsWith(".value") &&
                    subjectText.all { it.isLetterOrDigit() || it == '_' || it == '.' }
                ) {
                    finallyWritebackLinesOut += "$subjectText = $ktName"
                }
                if (ktName == subjectText) emptyList() else listOf("$indent$kw $ktName = $subjectText")
            } else {
                emptyList()
            }
        val subLines = pat.subpat?.let { extract(it, subjectText, indent, subjectAlreadySmartCast, knownSubjectType = knownSubjectType) }.orEmpty()
        return selfLine + subLines
    }

    private fun extractTupleStruct(
        pat: Pat.TupleStruct,
        subjectText: String,
        indent: String,
        subjectAlreadySmartCast: Boolean,
        mutRefWritebackTarget: String?,
        writebackLinesOut: MutableList<String>?,
        knownSubjectType: String? = null,
        knownSubjectSynType: SynType? = null,
    ): List<String> {
        val elems = pat.elems.toList()
        val effectiveSubjectSyn = knownSubjectSynType ?: emitter.currentScrutineeSynTypes[subjectText]
        val taggedOptionInfo = emitter.coreOptionVariantMatchInfo(pat, subjectText, selfTypeName)
        if (taggedOptionInfo != null && elems.size == 1) {
            val access = taggedOptionPayloadAccess(subjectText, taggedOptionInfo, subjectAlreadySmartCast)
            val someSyn = unwrapSynTypePathArg(effectiveSubjectSyn, setOf("Option"), 0)
            return extract(elems[0], access, indent, subjectAlreadySmartCast = false, knownSubjectSynType = someSyn)
        }
        if (emitter.isOptionSomeTupleStructPat(pat) && elems.size == 1) {
            val erasedAccess =
                if (subjectAlreadySmartCast || emitter.scopeBuilder.isSmartCastableLocalKotlinName(subjectText) || subjectText.endsWith("!!")) {
                    subjectText
                } else if (subjectText.all { it.isLetterOrDigit() || it == '_' || it == '.' }) {
                    "$subjectText!!"
                } else {
                    "($subjectText)!!"
                }
            val someSyn = unwrapSynTypePathArg(effectiveSubjectSyn, setOf("Option"), 0)
            val someRenderedTy =
                (knownSubjectType ?: emitter.resolveScrutineeRenderedType(subjectText, selfTypeName, fallbackToSelf = false))
                    ?.trim()
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "*") }
            return extract(
                elems[0],
                erasedAccess,
                indent,
                subjectAlreadySmartCast = subjectAlreadySmartCast && erasedAccess == subjectText,
                knownSubjectType = someRenderedTy,
                knownSubjectSynType = someSyn,
            )
        }
        val coreResultInfo = resultOrControlFlowInfo(pat)
        if (coreResultInfo != null && elems.size == 1) {
            val payloadSyn =
                when (pat.path.lastCleanIdent()) {
                    "Ok" -> unwrapSynTypePathArg(effectiveSubjectSyn, setOf("Result"), 0)
                    "Err" -> unwrapSynTypePathArg(effectiveSubjectSyn, setOf("Result"), 1)
                    "Break" -> unwrapSynTypePathArg(effectiveSubjectSyn, setOf("ControlFlow"), 0)
                    "Continue" -> unwrapSynTypePathArg(effectiveSubjectSyn, setOf("ControlFlow"), 1)
                    else -> null
                }
            return extractResultOrControlFlowPayload(elems[0], subjectText, indent, subjectAlreadySmartCast, coreResultInfo, payloadSyn)
        }
        val variantType = qualifiedVariantType(pat.path, subjectText)
        val structBindings = mutableListOf<String>()
        if (visitPlainTupleStructPattern(variantType, elems, subjectText, subjectAlreadySmartCast) { sub, access ->
                structBindings += extract(sub, access, indent)
            }
        ) {
            return structBindings
        }
        val castVariantType = emitter.parameterizedVariantCastType(variantType, subjectText, selfTypeName)
        val variantFieldRenderedTys = variantTupleFieldTypes(variantType)
        val mutableVariantWriteback = mutRefWritebackTarget != null && writebackLinesOut != null
        val inPlaceFieldWriteback =
            !mutableVariantWriteback &&
                armBody != null &&
                finallyWritebackLinesOut != null &&
                elems.any { sub ->
                    val rawSub = emitter.extractRawParamIdent(sub)
                    rawSub != null && rawSub != "_" && emitter.armBodyMutatesBinding(armBody, rawSub)
                }
        val names =
            elems.mapIndexed { idx, sub ->
                val rawSubIdent = emitter.extractRawParamIdent(sub)
                val isUnusedSub =
                    (
                        rawSubIdent != null &&
                            usedBodyIdents != null &&
                            rawSubIdent !in usedBodyIdents
                    ) || (rawSubIdent == "None" && !isScrutineeEnumNoneVariant(subjectText))
                if (!isUnusedSub && (sub is Pat.Ident || sub is Pat.Reference || sub is Pat.TypeAscription)) {
                    val subNames =
                        if ((mutableVariantWriteback || inPlaceFieldWriteback) && bindToScope && rawSubIdent != null && rawSubIdent != "_" && !rawSubIdent.first().isUpperCase()) {
                            listOf(
                                emitter.scopeBuilder
                                    .bindLocal(
                                        rawSubIdent,
                                        rustValueIdentToKotlin(rawSubIdent),
                                        sub.span(),
                                        assignCount = AssignCount.Any,
                                    ).kotlinName,
                            )
                        } else {
                            emitter.extractPatternBindingNames(sub, selfTypeName, includeCtorInTupleStruct = false, bindToScope = bindToScope)
                        }
                    if (subNames.size == 1) {
                        val boundName = subNames[0]
                        val inferredFieldTy =
                            variantFieldRenderedTys?.getOrNull(idx)?.takeIf { it.isNotEmpty() }
                                ?: if (elems.size == 1) {
                                    castVariantType
                                        .asKotlinRenderedType()
                                        ?.typeArgs
                                        ?.singleOrNull()
                                        ?.takeIf { it.isNotEmpty() && it != "*" }
                                } else {
                                    null
                                }
                        inferredFieldTy?.let { renderedFieldTy ->
                            emitter.currentTypedLocals = emitter.currentTypedLocals + (boundName to renderedFieldTy)
                        }
                        boundName
                    } else {
                        "_"
                    }
                } else {
                    "_"
                }
            }
        val nonWild = names.filter { it != "_" }
        val isVariantType = emitter.starProjectedVariantIsType(variantType)
        val castHasUnresolvedArg =
            '<' !in castVariantType ||
                "<*" in castVariantType ||
                KotlinTokenWalker(castVariantType.substringAfter('<').substringBeforeLast('>'))
                    .collectFilteredIdentifiers()
                    .any { id ->
                        id.firstOrNull()?.isUpperCase() == true &&
                            id !in emitter.activeTypeParamNames &&
                            id !in emitter.inspector.declaredTypeNames &&
                            id !in emitter.importedSimpleNameToPkg &&
                            id !in
                            setOf(
                                "Any",
                                "Unit",
                                "Nothing",
                                "Boolean",
                                "Byte",
                                "Short",
                                "Int",
                                "Long",
                                "UByte",
                                "UShort",
                                "UInt",
                                "ULong",
                                "Float",
                                "Double",
                                "Char",
                                "String",
                                "Pair",
                                "Triple",
                                "List",
                                "MutableList",
                                "Map",
                                "MutableMap",
                                "Set",
                                "MutableSet",
                                "Result",
                                "Option",
                                "ControlFlow",
                                "Bound",
                            )
                    }
        val effectiveSmartCast =
            (subjectAlreadySmartCast && !('.' in subjectText && castHasUnresolvedArg)) ||
                (
                    "<*" in castVariantType &&
                        checkedBooleanCond != null &&
                        !checkedBooleanCond.contains(" || ") &&
                        emitter.isSmartCastableMatchSubject(subjectText) &&
                        '.' !in subjectText &&
                        checkedBooleanCond.contains("$subjectText is $isVariantType")
                )
        val useCheckSmartCast =
            !effectiveSmartCast &&
                nonWild.isNotEmpty() &&
                "<*" in castVariantType &&
                emitter.isSmartCastableMatchSubject(subjectText) &&
                '.' !in subjectText
        val useHoistedCheckSmartCast =
            !effectiveSmartCast &&
                !useCheckSmartCast &&
                nonWild.isNotEmpty() &&
                emitter.lookupEnumVariantTypeArity(variantType) > 0 &&
                '.' in subjectText &&
                checkedBooleanCond != null &&
                !checkedBooleanCond.contains(" || ") &&
                checkedBooleanCond.contains("$subjectText is $isVariantType")
        val hoistedSubjectLocal =
            if (useHoistedCheckSmartCast) {
                "matchElem${emitter.closureLabelCounter++}"
            } else {
                null
            }
        val castTargetExpr =
            when {
                effectiveSmartCast || useCheckSmartCast -> subjectText
                hoistedSubjectLocal != null -> hoistedSubjectLocal
                else -> "$subjectText as $castVariantType"
            }
        val nestedSubjectExpr =
            if (hoistedSubjectLocal != null) {
                hoistedSubjectLocal
            } else {
                projectedVariantReceiver(variantType, subjectText, bypassCast = effectiveSmartCast || useCheckSmartCast)
            }
        val bindingKeyword = if (mutableVariantWriteback || inPlaceFieldWriteback) "var" else "val"
        val directDestructure =
            if (nonWild.isNotEmpty()) {
                buildList {
                    if (useCheckSmartCast) {
                        add("${indent}check($subjectText is $isVariantType)")
                    } else if (hoistedSubjectLocal != null) {
                        add("${indent}val $hoistedSubjectLocal = $subjectText")
                        add("${indent}check($hoistedSubjectLocal is $isVariantType)")
                    }
                    add("${indent}$bindingKeyword (${names.joinToString(", ")}) = $castTargetExpr")
                }
            } else {
                emptyList()
            }
        if (directDestructure.isNotEmpty() && bindToScope && names.size == 1 && names[0] != "_") {
            val vLastTwo = variantType.split('.').takeLast(2).joinToString(".")
            if (vLastTwo == "Bound.Included" || vLastTwo == "Bound.Excluded") {
                val boundTy =
                    (knownSubjectType ?: emitter.resolveScrutineeRenderedType(subjectText, selfTypeName, fallbackToSelf = false))
                        ?.removeSuffix("?")
                        ?.trim()
                val boundElem =
                    boundTy
                        ?.asKotlinRenderedType()
                        ?.takeIf { it.simpleName == "Bound" && it.typeArgs.size == 1 }
                        ?.typeArgs
                        ?.first()
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() && it != "*" && it != "Any" && it != "Any?" }
                if (boundElem != null) {
                    emitter.currentTypedLocals = emitter.currentTypedLocals + (names[0] to boundElem)
                    val rawSub = elems.firstOrNull()?.let(emitter::extractRawParamIdent)
                    if (rawSub != null && rawSub != "_") {
                        emitter.currentTypedLocals = emitter.currentTypedLocals + (rawSub to boundElem)
                    }
                }
            }
        }
        if (mutableVariantWriteback && nonWild.isNotEmpty()) {
            val writebackArgs =
                names.mapIndexed { idx, bound ->
                    if (bound != "_") bound else "$nestedSubjectExpr.${tupleFieldPropertyName(idx, elems.size)}"
                }
            writebackLinesOut += "${indent}$mutRefWritebackTarget = $variantType(${writebackArgs.joinToString(", ")})"
        } else if (inPlaceFieldWriteback && nonWild.isNotEmpty()) {
            names.forEachIndexed { idx, bound ->
                val rawSub = elems.getOrNull(idx)?.let(emitter::extractRawParamIdent)
                if (bound != "_" && rawSub != null && emitter.armBodyMutatesBinding(armBody, rawSub)) {
                    finallyWritebackLinesOut += "${indent}$nestedSubjectExpr.${tupleFieldPropertyName(idx, elems.size)} = $bound"
                }
            }
        }
        val nestedLines =
            elems.flatMapIndexed { idx, sub ->
                if (sub is Pat.TupleStruct || sub is Pat.Struct || sub is Pat.Tuple || sub is Pat.Slice) {
                    val propName = tupleFieldPropertyName(idx, elems.size)
                    extract(sub, "$nestedSubjectExpr.$propName", indent, subjectAlreadySmartCast = false)
                } else {
                    emptyList()
                }
            }
        return directDestructure + nestedLines
    }

    private fun extractResultOrControlFlowPayload(
        sub: Pat,
        subjectText: String,
        indent: String,
        subjectAlreadySmartCast: Boolean,
        coreResultInfo: Pair<String, String>,
        payloadSynType: SynType? = null,
    ): List<String> {
        val rawSubIdent = emitter.extractRawParamIdent(sub)
        val isUnusedSub =
            rawSubIdent != null &&
                usedBodyIdents != null &&
                rawSubIdent !in usedBodyIdents
        val lines = mutableListOf<String>()
        val accessTarget = resultOrControlFlowPayloadAccess(subjectText, coreResultInfo, subjectAlreadySmartCast)
        val unwrappedSubForConst = unwrapTransparent(sub)
        val isNonBindingConstIdent = unwrappedSubForConst is Pat.Ident && !isBindingPatIdent(unwrappedSubForConst)
        if (!isUnusedSub && !isNonBindingConstIdent && rawSubIdent != null && rawSubIdent != "_" && (sub is Pat.Ident || sub is Pat.Reference || sub is Pat.TypeAscription)) {
            val subNames = emitter.extractPatternBindingNames(sub, selfTypeName, includeCtorInTupleStruct = false, bindToScope = bindToScope)
            val boundName = subNames.singleOrNull()
            if (boundName != null && boundName != "_") {
                if (bindToScope) {
                    val resolvedPayloadTy =
                        emitter
                            .resolveScrutineeRenderedType(accessTarget, selfTypeName, fallbackToSelf = false)
                            ?.takeIf { it.isNotEmpty() }
                    if (resolvedPayloadTy != null) {
                        emitter.currentTypedLocals = emitter.currentTypedLocals + (boundName to resolvedPayloadTy)
                        if (resolvedPayloadTy.endsWith("?")) {
                            emitter.currentNullableLocals = emitter.currentNullableLocals + boundName
                        } else {
                            emitter.currentNullableLocals = emitter.currentNullableLocals - boundName
                        }
                    }
                }
                lines += "${indent}val $boundName = $accessTarget"
            }
        } else if (!isUnusedSub && !isNonBindingConstIdent && rawSubIdent != "_" && sub !is Pat.Wild && sub !is Pat.Rest) {
            val cleanProp = coreResultInfo.second.removeSuffix("()")
            val innerHolder =
                if (bindToScope) {
                    emitter.scopeBuilder
                        .bindLocal(
                            rawName = "__res_$cleanProp",
                            baseKotlinName = "${cleanProp}Val",
                            span = sub.span(),
                            assignCount = AssignCount.AtMostOnce,
                        ).kotlinName
                } else {
                    "${cleanProp}Val"
                }
            val nestedLines = extract(sub, innerHolder, indent, subjectAlreadySmartCast = false, knownSubjectSynType = payloadSynType)
            if (nestedLines.isNotEmpty()) {
                val unwrappedSub = unwrapTransparent(sub)
                val needsNonNullAssert =
                    unwrappedSub is Pat.TupleStruct &&
                        emitter.isOptionSomeTupleStructPat(unwrappedSub) &&
                        !accessTarget.endsWith("!!")
                val rhsAccess = if (needsNonNullAssert) "$accessTarget!!" else accessTarget
                lines += "${indent}val $innerHolder = $rhsAccess"
                lines += nestedLines
            }
        }
        return lines
    }
}

private class DerefedIdentMutationVisitor(
    private val emitter: KotlinJ2KEmitter,
    private val rawIdent: String,
) : ScopedBlockAstVisitor(skipNestedClosures = true) {
    private val predicates = PatternPredicateInspector(emitter)
    private var mutates = false
    private var shadowed = false

    fun check(block: Block): Boolean {
        visitBlock(block)
        return mutates && !shadowed
    }

    override fun visitItem(i: Item) {}

    override fun onActiveStmt(s: Stmt) {
        super.onActiveStmt(s)
        if (s is Stmt.Local && predicates.bindsRawIdent(s.pat, rawIdent)) {
            shadowed = true
        }
    }

    override fun visitExprForLoop(e: Expr.ForLoop) {
        visitExpr(e.expr)
        if (!predicates.bindsRawIdent(e.pat, rawIdent)) {
            visitBlock(e.body)
        }
    }

    override fun visitExprAssign(e: Expr.Assign) {
        checkMutationTarget(e.left)
        super.visitExprAssign(e)
    }

    override fun visitExprBinary(e: Expr.Binary) {
        if (emitter.isCompoundAssignOp(e.op)) {
            checkMutationTarget(e.left)
        }
        super.visitExprBinary(e)
    }

    private fun checkMutationTarget(target: Expr) {
        if (shadowed) return
        val lhs = emitter.unwrapParenOrGroupExpr(target)
        if (lhs is Expr.Unary && lhs.op is UnOp.Deref && emitter.isDerefedSingleIdent(lhs.expr, rawIdent)) {
            mutates = true
        }
    }
}

internal fun KotlinJ2KEmitter.renderExprIf(expr: Expr.If, indent: String, selfTypeName: String?): String {
    val cond = expr.cond
    if (cond !is Expr.Let) {
        val chain = flattenAndChain(cond)
        if (chain.any { it is Expr.Let }) return renderAndLetChainIf(expr, chain, indent, selfTypeName)
    }
    if (cond is Expr.Let) {
        tryRenderMutableSliceGetMutIfLet(expr, cond, indent, selfTypeName)?.let { return it }
        val pattern = unwrapTransparentPat(cond.pat)
        val bound =
            (pattern as? Pat.TupleStruct)
                ?.elems
                ?.toList()
                ?.singleOrNull()
                ?.let(::unwrapTransparentPat) as? Pat.Ident
        recordSliceConversionFromUse(cond.expr, bound?.ident?.cleanIdent(), expr.thenBranch.stmts, selfTypeName)
        val refutableTuple = pattern is Pat.Tuple && patRequiresBooleanCondition(pattern)
        if ((refutableTuple || !isSideEffectFreeExpr(cond.expr) || unwrapTransparentCastExpr(cond.expr) is Expr.Field) &&
            armReferencesSubject(pattern)
        ) {
            tryRenderSingleEvalIfLet(expr, cond, indent, selfTypeName)?.let { return it }
        }
        val (patHeader, rhsText) =
            withNeutralConditionContext {
                renderIfLetCondition(cond.pat, cond.expr, indent, selfTypeName) to
                    renderExpr(cond.expr, "$indent    ", selfTypeName)
            }
        val isSimpleSmartCast =
            !patHeader.contains(" || ") &&
                patHeader.startsWith("$rhsText is ") &&
                isStarProjectedOrPlainCheckType(patHeader.removePrefix("$rhsText is ").substringBefore(" && ").trim()) &&
                ((!rhsText.contains('.') && !patHeader.contains(" && ")) || scopeBuilder.isSmartCastableLocalKotlinName(rhsText))
        val usedInThen = collectUsedRawIdentsInBlock(expr.thenBranch)
        val thenBlock =
            withComprehensionTypedScope {
                val bindingLines =
                    extractMatchArmBindings(
                        cond.pat,
                        rhsText,
                        "$indent    ",
                        selfTypeName,
                        bindToScope = true,
                        subjectAlreadySmartCast = isSimpleSmartCast,
                        usedBodyIdents = usedInThen,
                    )
                recordOptionLetPatternLocalTypes(cond.pat, cond.expr, selfTypeName)
                renderBlock(
                    block = expr.thenBranch,
                    indent = indent,
                    selfTypeName = selfTypeName,
                    leadingInjectedLines = bindingLines,
                    discardLastStmtValue = expr.elseBranch == null || (currentDirectStmtExpr === expr && currentDirectTailReturnExpr !== expr),
                )
            }
        val isDiscardedIf = expr.elseBranch == null || (currentDirectStmtExpr === expr && currentDirectTailReturnExpr !== expr)
        val elseSuffix = renderElseBranchSuffix(expr, indent, selfTypeName, discardLastStmtValue = isDiscardedIf)
        return "if ($patHeader) $thenBlock$elseSuffix"
    }
    val savedParseTargetBeforeIf = currentExpectedParseTargetType
    val savedNumericKindBeforeIf = currentExpectedNumericKind
    val jointIfResultTarget =
        if (savedParseTargetBeforeIf == null && expr.elseBranch != null && usesTaggedCoreResult()) {
            inferJointIfBranchResultType(expr, selfTypeName)
        } else {
            null
        }
    val jointIfNumericKind =
        if (savedParseTargetBeforeIf == null &&
            expr.elseBranch != null &&
            savedNumericKindBeforeIf == null &&
            jointIfResultTarget == null
        ) {
            inferJointIfBranchNumericKind(expr, selfTypeName)
        } else {
            null
        }
    if (jointIfResultTarget != null) {
        currentExpectedParseTargetType = jointIfResultTarget
    }
    if (jointIfNumericKind != null) {
        currentExpectedNumericKind = jointIfNumericKind
    }
    return try {
        val condTextRaw = withNeutralConditionContext { renderExpr(cond, indent, selfTypeName) }
        val condTextNormalized =
            if ('\n' in condTextRaw) {
                stripBalancedOuterParens(condTextRaw.trim())
            } else {
                condTextRaw
            }
        val condText =
            if ('\n' in condTextNormalized) {
                "\n$indent    ${condTextNormalized.replace("\n", "\n    ")}\n$indent"
            } else {
                condTextNormalized
            }
        val postCondSmartCast = currentSmartCastNonNullLocals
        val nullChecked = extractNullCheckedIdent(condTextRaw)
        if (nullChecked != null && !nullChecked.second) {
            currentSmartCastNonNullLocals = postCondSmartCast + nullChecked.first
        }
        val isDiscardedIf = expr.elseBranch == null || (currentDirectStmtExpr === expr && currentDirectTailReturnExpr !== expr)
        val thenText =
            try {
                renderBlock(expr.thenBranch, indent, selfTypeName, discardLastStmtValue = isDiscardedIf)
            } finally {
                currentSmartCastNonNullLocals = postCondSmartCast
            }
        if (nullChecked != null && nullChecked.second) {
            currentSmartCastNonNullLocals = postCondSmartCast + nullChecked.first
        }
        val elseSuffix =
            try {
                renderElseBranchSuffix(expr, indent, selfTypeName, discardLastStmtValue = isDiscardedIf)
            } finally {
                currentSmartCastNonNullLocals =
                    if (nullChecked != null && nullChecked.second && expr.elseBranch == null && blockAlwaysDiverges(expr.thenBranch)) {
                        postCondSmartCast + nullChecked.first
                    } else {
                        postCondSmartCast
                    }
            }
        "if ($condText) $thenText$elseSuffix"
    } finally {
        currentExpectedParseTargetType = savedParseTargetBeforeIf
        currentExpectedNumericKind = savedNumericKindBeforeIf
    }
}

private fun isUnsuffixedIntTailExpr(expr: Expr): Boolean =
    when (val u = unwrapExprParens(expr)) {
        is Expr.Lit -> (u.lit as? Lit.Int)?.value?.suffix()?.isEmpty() == true
        is Expr.Unary ->
            (u.op is UnOp.Neg || u.op is UnOp.NotOp) &&
                ((unwrapExprParens(u.expr) as? Expr.Lit)?.lit as? Lit.Int)?.value?.suffix()?.isEmpty() == true
        else -> false
    }

private fun KotlinJ2KEmitter.inferJointIfBranchNumericKind(
    expr: Expr.If,
    selfTypeName: String?,
): NumericKind? {
    val branchTailExprs = mutableListOf<Expr>()
    fun collectTails(e: Expr?) {
        when (val u = e?.let(::unwrapParenOrGroupExpr)) {
            is Expr.If -> {
                collectBranchTailsFromBlock(u.thenBranch, branchTailExprs)
                u.elseBranch?.expr?.let(::collectTails)
            }
            is Expr.BlockExpr -> collectBranchTailsFromBlock(u.block, branchTailExprs)
            null -> {}
            else -> branchTailExprs += u
        }
    }
    collectTails(expr)
    if (branchTailExprs.size < 2) return null
    if (branchTailExprs.none(::isUnsuffixedIntTailExpr)) return null
    val concreteKinds =
        branchTailExprs
            .filterNot(::isUnsuffixedIntTailExpr)
            .map { tail -> inferExprNumericKind(tail, selfTypeName) ?: return null }
            .distinct()
    val onlyKind = concreteKinds.singleOrNull() ?: return null
    return onlyKind.takeIf { it != NumericKind.I32 }
}

internal fun KotlinJ2KEmitter.inferJointIfBranchResultType(
    expr: Expr.If,
    selfTypeName: String?,
): String? {
    val branchTailExprs = mutableListOf<Expr>()
    fun collectBranchTails(e: Expr?) {
        when (val u = e?.let(::unwrapParenOrGroupExpr)) {
            is Expr.If -> {
                collectBranchTailsFromBlock(u.thenBranch, branchTailExprs)
                u.elseBranch?.expr?.let(::collectBranchTails)
            }
            is Expr.BlockExpr -> collectBranchTailsFromBlock(u.block, branchTailExprs)
            null -> {}
            else -> branchTailExprs += u
        }
    }
    collectBranchTails(expr)
    if (branchTailExprs.isEmpty()) return null
    var inferredOk: String? = null
    var inferredErr: String? = null
    var sawResultVariant = false
    for (tail in branchTailExprs) {
        if (!isSourceResultConstructor(tail)) continue
        val call = unwrapParenOrGroupExpr(tail) as? Expr.Call ?: continue
        val path = (unwrapParenOrGroupExpr(call.func) as? Expr.Path)?.takeIf { it.qself == null }?.path ?: continue
        val variant =
            path.segments
                .toList()
                .lastOrNull()
                ?.ident
                ?.toString() ?: continue
        sawResultVariant = true
        val rawArg = call.args.toList().singleOrNull()
        val payloadTy =
            when {
                rawArg == null || (rawArg is Expr.Tuple && rawArg.elems.isEmpty()) -> "Unit"
                else -> inferExprRenderedType(rawArg, selfTypeName)?.takeUnless { it == "Any?" || it == "*" }
            }
        if (variant == "Ok" && inferredOk == null && payloadTy != null) {
            inferredOk = payloadTy
        } else if (variant == "Err" && inferredErr == null && payloadTy != null) {
            inferredErr = payloadTy
        }
    }
    if (!sawResultVariant || (inferredOk == null && inferredErr == null)) {
        if (!sawResultVariant) {
            fun isNonePathExpr(candidate: Expr): Boolean {
                val p = (unwrapParenOrGroupExpr(candidate) as? Expr.Path)?.takeIf { it.qself == null } ?: return false
                val idents = p.path.cleanIdentStrings()
                return idents == listOf("None") || idents.takeLast(2) == listOf("Option", "None")
            }
            if (branchTailExprs.any(::isNonePathExpr)) {
                val nonNoneTy =
                    branchTailExprs
                        .filterNot(::isNonePathExpr)
                        .firstNotNullOfOrNull { tail ->
                            inferExprRenderedType(tail, selfTypeName)?.trim()?.takeIf {
                                it.isNotEmpty() && it !in setOf("Any", "Any?", "*", "Unit", "Nothing")
                            }
                        }
                if (nonNoneTy != null) {
                    return if (nonNoneTy.endsWith("?")) nonNoneTy else "$nonNoneTy?"
                }
            }
        }
        return null
    }
    return "${sourceResultName()}<${inferredOk ?: "*"}, ${inferredErr ?: "*"}>"
}

private fun collectBranchTailsFromBlock(
    block: Block,
    out: MutableList<Expr>,
) {
    val tailStmt = block.stmts.lastOrNull { it !is Stmt.ItemStmt } as? Stmt.ExprStmt ?: return
    if (tailStmt.semiToken != null) return
    val tail = tailStmt.expr
    if (tail is Expr.If) {
        collectBranchTailsFromBlock(tail.thenBranch, out)
        tail.elseBranch?.expr?.let { elseExpr ->
            when (elseExpr) {
                is Expr.BlockExpr -> collectBranchTailsFromBlock(elseExpr.block, out)
                is Expr.If -> {
                    collectBranchTailsFromBlock(elseExpr.thenBranch, out)
                    elseExpr.elseBranch?.expr?.let { out += it }
                }
                else -> out += elseExpr
            }
        }
    } else {
        out += tail
    }
}

internal fun KotlinJ2KEmitter.extractNullCheckedIdent(condText: String): Pair<String, Boolean>? {
    var s = condText.trim()
    var negated = false
    while (true) {
        if (s.length >= 2 && s.startsWith("(") && s.endsWith(")") && hasOuterBalancedParens(s)) {
            s = s.substring(1, s.length - 1).trim()
            continue
        }
        if (s.startsWith("!")) {
            negated = !negated
            s = s.drop(1).trim()
            continue
        }
        break
    }
    val isEqNull =
        when {
            s.endsWith(" == null") -> true
            s.endsWith(" != null") -> false
            else -> return null
        }
    val rawId = s.substringBefore(" ").trim()
    if (rawId.isEmpty() || !rawId.all { it.isLetterOrDigit() || it == '_' }) return null
    return rawId to (if (negated) !isEqNull else isEqNull)
}

internal fun KotlinJ2KEmitter.blockAlwaysDiverges(block: Block): Boolean {
    val lastStmt = block.stmts.lastOrNull() as? Stmt.ExprStmt ?: return false
    return when (unwrapParenOrGroupExpr(lastStmt.expr)) {
        is Expr.Return, is Expr.Break, is Expr.Continue -> true
        else -> false
    }
}

internal fun KotlinJ2KEmitter.tryRenderSingleEvalIfLet(
    ifExpr: Expr.If,
    cond: Expr.Let,
    indent: String,
    selfTypeName: String?,
): String? =
    tryRenderLetCondIf(
        ifExpr = ifExpr,
        cond = cond,
        indent = indent,
        selfTypeName = selfTypeName,
    )

private fun KotlinJ2KEmitter.flattenAndChain(expr: Expr): List<Expr> {
    val u = unwrapParenOrGroupExpr(expr)
    return if (u is Expr.Binary && u.op is BinOp.And) {
        flattenAndChain(u.left) + flattenAndChain(u.right)
    } else {
        listOf(u)
    }
}

private fun KotlinJ2KEmitter.renderAndLetChainIf(
    ifExpr: Expr.If,
    chain: List<Expr>,
    indent: String,
    selfTypeName: String?,
): String {
    val savedParseTarget = currentExpectedParseTargetType
    val savedNullableLocals = currentNullableLocals
    val savedSmartCasts = currentSmartCastNonNullLocals
    if (savedParseTarget == null && ifExpr.elseBranch != null && usesTaggedCoreResult()) {
        currentExpectedParseTargetType = inferJointIfBranchResultType(ifExpr, selfTypeName)
    }
    return try {
        // Each failure exits the whole chain. Render its branch outside all pattern scopes.
        var placement = indent
        val failureBranches =
            chain.map { part ->
                if (part is Expr.Let) placement += "    "
                renderElseBranchSuffix(ifExpr, placement, selfTypeName).also { placement += "    " }
            }
        var usedAfter = collectUsedRawIdentsInBlock(ifExpr.thenBranch)
        val subsequentUses =
            chain
                .asReversed()
                .map { part ->
                    usedAfter.also { usedAfter = it + collectUsedRawIdentsInExpr(part) }
                }.asReversed()

        fun renderStep(index: Int, stepIndent: String): String {
            val part = chain[index]
            val branchIndent = if (part is Expr.Let) "$stepIndent    " else stepIndent
            val bodyIndent = "$branchIndent    "

            fun renderSuccess(bindings: List<String> = emptyList()): String =
                if (index == chain.lastIndex) {
                    renderBlock(ifExpr.thenBranch, branchIndent, selfTypeName, leadingInjectedLines = bindings)
                } else {
                    buildString {
                        append("{\n")
                        bindings.forEach { appendLine(it) }
                        append(bodyIndent).appendLine(renderStep(index + 1, bodyIndent))
                        append(branchIndent).append('}')
                    }
                }

            val failure = failureBranches[index]
            if (part !is Expr.Let) {
                val condition = withNeutralConditionContext { renderExpr(part, stepIndent, selfTypeName) }
                val nullCheck = extractNullCheckedIdent(condition)
                if (nullCheck != null && !nullCheck.second) {
                    currentSmartCastNonNullLocals = currentSmartCastNonNullLocals + nullCheck.first
                }
                return "if ($condition) ${renderSuccess()}$failure"
            }

            val rhs = withNeutralConditionContext { renderExpr(part.expr, branchIndent, selfTypeName) }
            return withMatchScrutineeScope(part.expr, rhs, bindFreshSubject = true, selfTypeName = selfTypeName) { subject ->
                val check = withNeutralConditionContext { renderPatternBooleanCondition(part.pat, subject, branchIndent, selfTypeName) }
                val checkType = check.removePrefix("$subject is ").substringBefore(" && ")
                val smartCast = check.startsWith("$subject is ") && " || " !in check && isStarProjectedOrPlainCheckType(checkType)
                val bindings =
                    extractMatchArmBindings(
                        part.pat,
                        subject,
                        bodyIndent,
                        selfTypeName,
                        bindToScope = true,
                        subjectAlreadySmartCast = smartCast,
                        usedBodyIdents = subsequentUses[index],
                    )
                recordOptionLetPatternLocalTypes(part.pat, part.expr, selfTypeName)
                val trailingUnit = if (failure.isEmpty()) "\n${branchIndent}Unit" else ""
                "run {\n${branchIndent}val $subject = $rhs\n${branchIndent}if ($check) ${renderSuccess(bindings)}$failure$trailingUnit\n$stepIndent}"
            }
        }

        renderStep(0, indent)
    } finally {
        currentExpectedParseTargetType = savedParseTarget
        currentNullableLocals = savedNullableLocals
        currentSmartCastNonNullLocals = savedSmartCasts
    }
}

private fun KotlinJ2KEmitter.tryRenderLetCondIf(
    ifExpr: Expr.If,
    cond: Expr.Let,
    indent: String,
    selfTypeName: String?,
): String? {
    val unwrappedPat = unwrapTransparentPat(cond.pat)
    val firstTupleSub = (unwrappedPat as? Pat.TupleStruct)?.elems?.toList()?.firstOrNull()
    val taggedOptionInfo =
        if (unwrappedPat is Pat.TupleStruct) {
            coreOptionVariantMatchInfo(unwrappedPat, null, selfTypeName, cond.expr)
        } else {
            null
        }
    val isPlainSome =
        taggedOptionInfo == null &&
            unwrappedPat is Pat.TupleStruct &&
            isOptionSomeTupleStructPat(unwrappedPat) &&
            firstTupleSub?.let { !isDiscriminatingOptionInnerPattern(it) } != false
    val coreResultInfo =
        if (unwrappedPat is Pat.TupleStruct && taggedOptionInfo == null) {
            coreResultVariantMatchInfo(unwrappedPat) ?: controlFlowVariantMatchInfo(unwrappedPat)
        } else {
            null
        }
    val requiresBoolCond =
        !isPlainSome &&
            (
                patRequiresBooleanCondition(unwrappedPat) ||
                    (taggedOptionInfo != null && firstTupleSub != null && isDiscriminatingSubpattern(firstTupleSub))
            )
    val isSupportedPat =
        isPlainSome ||
            taggedOptionInfo != null ||
            coreResultInfo != null ||
            unwrappedPat is Pat.TupleStruct ||
            unwrappedPat is Pat.Struct ||
            unwrappedPat is Pat.Slice ||
            (unwrappedPat is Pat.Tuple && requiresBoolCond)
    if (!isSupportedPat) return null

    val savedTailOk = currentTailExpectsUnitResultOk
    val rhsText = withNeutralConditionContext { renderExpr(cond.expr, indent, selfTypeName) }
    val armIndent = "$indent    "
    val elseBody =
        when (val elseBr = ifExpr.elseBranch) {
            null -> "{}"
            else ->
                when (val elseTarget = elseBr.expr) {
                    is Expr.BlockExpr -> renderBlock(elseTarget.block, armIndent, selfTypeName)
                    is Expr.If -> "{\n$armIndent    ${renderExprIf(elseTarget, "$armIndent    ", selfTypeName)}\n$armIndent}"
                    else -> {
                        val rendered = renderExpr(elseTarget, armIndent, selfTypeName)
                        if (savedTailOk) coerceTailFmtUnitToResultOk(elseTarget, rendered, selfTypeName, armIndent) else rendered
                    }
                }
        }

    val usedInThen = collectUsedRawIdentsInBlock(ifExpr.thenBranch)
    return withMatchScrutineeScope(cond.expr, rhsText, bindFreshSubject = true, selfTypeName = selfTypeName) { subjectVar ->
        val typeCheckTarget =
            when {
                isPlainSome -> null
                taggedOptionInfo == null && unwrappedPat is Pat.TupleStruct && isOptionSomeTupleStructPat(unwrappedPat) -> {
                    when (val inner = firstTupleSub?.let(::unwrapTransparentPat)) {
                        is Pat.TupleStruct -> {
                            val innerVt = qualifyShadowedPatternVariantType(renderPathAsType(inner.path, selfTypeName), subjectVar, selfTypeName)
                            if (plainTupleStructPatternArity(innerVt) == null) starProjectedVariantIsType(innerVt) else null
                        }
                        is Pat.Struct -> {
                            val innerVt = qualifyShadowedPatternVariantType(renderPathAsType(inner.path, selfTypeName), subjectVar, selfTypeName)
                            if (isPlainStructPattern(inner, innerVt)) null else starProjectedVariantIsType(innerVt)
                        }
                        else -> null
                    }
                }
                taggedOptionInfo != null -> taggedOptionIsVariantCheckType(taggedOptionInfo.first, subjectVar, selfTypeName, cond.expr)
                coreResultInfo != null -> coreResultInfo.first
                unwrappedPat is Pat.TupleStruct -> {
                    val variantType = qualifyShadowedPatternVariantType(renderPathAsType(unwrappedPat.path, selfTypeName), subjectVar, selfTypeName)
                    if (plainTupleStructPatternArity(variantType) == null) starProjectedVariantIsType(variantType) else null
                }
                unwrappedPat is Pat.Struct -> {
                    val vt = qualifyShadowedPatternVariantType(renderPathAsType(unwrappedPat.path, selfTypeName), subjectVar, selfTypeName)
                    if (isPlainStructPattern(unwrappedPat, vt)) null else starProjectedVariantIsType(vt)
                }
                else -> null
            }
        val boolCond =
            if (requiresBoolCond) {
                val savedBoolKind = currentExpectedNumericKind
                try {
                    currentExpectedNumericKind = null
                    renderPatternBooleanCondition(cond.pat, subjectVar, armIndent, selfTypeName)
                } finally {
                    currentExpectedNumericKind = savedBoolKind
                }
            } else {
                null
            }
        val smartCastInThen =
            typeCheckTarget != null &&
                isStarProjectedOrPlainCheckType(typeCheckTarget) &&
                (boolCond == null || !boolCond.contains(" || "))
        val thenBlock =
            withComprehensionTypedScope {
                val bindingLines =
                    extractMatchArmBindings(
                        cond.pat,
                        subjectVar,
                        "$armIndent    ",
                        selfTypeName,
                        bindToScope = true,
                        subjectAlreadySmartCast = smartCastInThen,
                        usedBodyIdents = usedInThen,
                    )
                recordOptionLetPatternLocalTypes(cond.pat, cond.expr, selfTypeName)
                renderBlock(
                    block = ifExpr.thenBranch,
                    indent = armIndent,
                    selfTypeName = selfTypeName,
                    leadingInjectedLines = bindingLines,
                )
            }
        val elsePart = if (ifExpr.elseBranch == null) "" else " else $elseBody"
        val subjectHasVar = rhsText.contains("var ")
        when {
            isPlainSome ->
                if (subjectHasVar) {
                    "run {\n${armIndent}val $subjectVar = $rhsText\n${armIndent}when ($subjectVar) {\n$armIndent    null -> $elseBody\n$armIndent    else -> $thenBlock\n$armIndent}\n$indent}"
                } else {
                    "when (val $subjectVar = $rhsText) {\n${armIndent}null -> $elseBody\n${armIndent}else -> $thenBlock\n$indent}"
                }
            boolCond != null -> {
                val trailingUnit = if (ifExpr.elseBranch == null && unwrappedPat is Pat.Tuple) "\n${armIndent}Unit" else ""
                "run {\n${armIndent}val $subjectVar = $rhsText\n${armIndent}if ($boolCond) $thenBlock$elsePart$trailingUnit\n$indent}"
            }
            typeCheckTarget != null ->
                if (subjectHasVar) {
                    "run {\n${armIndent}val $subjectVar = $rhsText\n${armIndent}when ($subjectVar) {\n$armIndent    is $typeCheckTarget -> $thenBlock\n$armIndent    else -> $elseBody\n$armIndent}\n$indent}"
                } else {
                    "when (val $subjectVar = $rhsText) {\n${armIndent}is $typeCheckTarget -> $thenBlock\n${armIndent}else -> $elseBody\n$indent}"
                }
            else -> {
                "run {\n${armIndent}val $subjectVar = $rhsText\n${armIndent}if (true) $thenBlock$elsePart\n$indent}"
            }
        }
    }
}

internal fun KotlinJ2KEmitter.unwrapTransparentPat(pat: Pat): Pat =
    when (pat) {
        is Pat.Reference -> unwrapTransparentPat(pat.pat)
        is Pat.PatParen -> unwrapTransparentPat(pat.pat)
        is Pat.TypeAscription -> unwrapTransparentPat(pat.pat)
        else -> pat
    }

internal fun KotlinJ2KEmitter.renderElseBranchSuffix(
    expr: Expr.If,
    indent: String,
    selfTypeName: String?,
    discardLastStmtValue: Boolean = false,
): String =
    when (val elseBr = expr.elseBranch) {
        null -> ""
        else ->
            when (val elseTarget = elseBr.expr) {
                is Expr.BlockExpr -> " else ${renderBlock(elseTarget.block, indent, selfTypeName, discardLastStmtValue = discardLastStmtValue)}"
                is Expr.If -> {
                    val prevDirect = currentDirectStmtExpr
                    if (discardLastStmtValue) currentDirectStmtExpr = elseTarget
                    try {
                        " else ${renderExprIf(elseTarget, indent, selfTypeName)}"
                    } finally {
                        currentDirectStmtExpr = prevDirect
                    }
                }
                else -> {
                    val rendered = renderExpr(elseTarget, indent, selfTypeName)
                    val coerced =
                        if (currentTailExpectsUnitResultOk) {
                            coerceTailFmtUnitToResultOk(elseTarget, rendered, selfTypeName, indent)
                        } else {
                            rendered
                        }
                    " else $coerced"
                }
            }
    }

internal fun KotlinJ2KEmitter.renderExprWhile(expr: Expr.While, indent: String, selfTypeName: String?): String {
    val cond = expr.cond
    if (cond is Expr.Let) {
        if (!isSideEffectFreeExpr(cond.expr) && armReferencesSubject(cond.pat)) {
            val innerIndent = "$indent    "
            val rhsText = renderExpr(cond.expr, innerIndent, selfTypeName)
            val bodyBlock =
                withMatchScrutineeScope(cond.expr, rhsText, bindFreshSubject = true, selfTypeName = selfTypeName) { subjectVar ->
                    val condCheck = renderIfLetPatternAgainstRhs(cond.pat, subjectVar, innerIndent, selfTypeName, cond.expr)
                    val breakLine =
                        when {
                            condCheck == "$subjectVar != null" -> "${innerIndent}if ($subjectVar == null) break"
                            condCheck.startsWith("$subjectVar is ") && !condCheck.contains(" && ") && !condCheck.contains(" || ") ->
                                "${innerIndent}if ($subjectVar !is ${condCheck.removePrefix("$subjectVar is ")}) break"
                            else -> "${innerIndent}if (!($condCheck)) break"
                        }
                    val isWhileSmartCast =
                        condCheck.startsWith("$subjectVar is ") &&
                            !condCheck.contains(" && ") &&
                            !condCheck.contains(" || ") &&
                            isStarProjectedOrPlainCheckType(condCheck.removePrefix("$subjectVar is ").trim())
                    val bindingLines =
                        listOf("${innerIndent}val $subjectVar = $rhsText", breakLine) +
                            extractMatchArmBindings(
                                cond.pat,
                                subjectVar,
                                innerIndent,
                                selfTypeName,
                                bindToScope = true,
                                subjectAlreadySmartCast = isWhileSmartCast,
                            )
                    recordOptionLetPatternLocalTypes(cond.pat, cond.expr, selfTypeName)
                    renderBlock(
                        block = expr.body,
                        indent = indent,
                        selfTypeName = selfTypeName,
                        leadingInjectedLines = bindingLines,
                        discardLastStmtValue = true,
                    )
                }
            return "while (true) $bodyBlock"
        }
        val patHeader = renderIfLetCondition(cond.pat, cond.expr, indent, selfTypeName)
        val rhsText = renderExpr(cond.expr, "$indent    ", selfTypeName)
        val bodyBlock =
            withComprehensionTypedScope {
                val bindingLines = extractMatchArmBindings(cond.pat, rhsText, "$indent    ", selfTypeName, bindToScope = true)
                recordOptionLetPatternLocalTypes(cond.pat, cond.expr, selfTypeName)
                renderBlock(
                    block = expr.body,
                    indent = indent,
                    selfTypeName = selfTypeName,
                    leadingInjectedLines = bindingLines,
                    discardLastStmtValue = true,
                )
            }
        return "while ($patHeader) $bodyBlock"
    }
    val condText = renderExpr(cond, indent, selfTypeName)
    val prevSmart = currentSmartCastNonNullLocals
    val bodyText =
        try {
            renderBlock(expr.body, indent, selfTypeName, discardLastStmtValue = true)
        } finally {
            currentSmartCastNonNullLocals = prevSmart
        }
    return "while ($condText) $bodyText"
}

internal fun KotlinJ2KEmitter.renderIfLetCondition(pat: Pat, expr: Expr, indent: String, selfTypeName: String?): String {
    val rhs = renderExpr(expr, indent, selfTypeName)
    return renderIfLetPatternAgainstRhs(pat, rhs, indent, selfTypeName, expr)
}

internal fun KotlinJ2KEmitter.recordOptionLetPatternLocalTypes(pat: Pat, expr: Expr, selfTypeName: String?) {
    val tupleStruct = unwrapTransparentPat(pat) as? Pat.TupleStruct ?: return
    if (!isOptionSomeTupleStructPat(tupleStruct)) return
    val tupleElems = tupleStruct.elems.toList()
    val firstSub = tupleElems.firstOrNull()?.let(this::unwrapTransparentPat) ?: return
    fun recordFromRenderedInner(innerRendered: String) {
        val cleanInner = innerRendered.trim()
        if (cleanInner.isEmpty() || cleanInner in setOf("Any", "Any?", "*")) return
        when (firstSub) {
            is Pat.Ident -> {
                val rawName = firstSub.ident.toString().removePrefix("r#")
                val ktLocal = scopeBuilder.resolveLocalKotlinName(rawName) ?: rustValueIdentToKotlin(firstSub.ident.toString())
                currentTypedLocals = currentTypedLocals + (ktLocal to cleanInner)
            }
            is Pat.Tuple -> {
                val parsed = cleanInner.asKotlinRenderedType()
                val tyArgs =
                    parsed?.takeIf { it.headPath == "Pair" || it.headPath == "Triple" }?.typeArgs
                        ?: return
                val patElems = firstSub.elems.toList()
                val limit = minOf(patElems.size, tyArgs.size)
                for (idx in 0 until limit) {
                    val subIdent = unwrapTransparentPat(patElems[idx]) as? Pat.Ident ?: continue
                    val rawName = subIdent.ident.toString().removePrefix("r#")
                    val ktLocal = scopeBuilder.resolveLocalKotlinName(rawName) ?: rustValueIdentToKotlin(subIdent.ident.toString())
                    val elemTy = tyArgs[idx].trim()
                    if (elemTy.isNotEmpty() && elemTy !in setOf("Any", "Any?", "*")) {
                        currentTypedLocals = currentTypedLocals + (ktLocal to elemTy)
                    }
                }
            }
            else -> {}
        }
    }
    val callExpr = unwrapTransparentCastExpr(expr) as? Expr.Call
    val innerSyn =
        callExpr
            ?.let { (it.func as? Expr.Path)?.takeIf { p -> p.qself == null }?.path }
            ?.segments
            ?.toList()
            ?.lastOrNull()
            ?.ident
            ?.toString()
            ?.let(::rustFunctionIdentToKotlin)
            ?.let { inspector.topLevelFnReturnSynTypes[it]?.let(::unwrapSynType) }
            ?.let { (it as? SynType.Path)?.takeIf { p -> p.qself == null }?.path }
            ?.segments
            ?.toList()
            ?.lastOrNull()
            ?.takeIf { it.ident.toString() == "Option" }
            ?.arguments
            ?.let { it as? PathArguments.AngleBracketed }
            ?.args
            ?.toList()
            ?.firstNotNullOfOrNull { (it as? GenericArgument.TypeArg)?.type }
            ?.let(::unwrapSynType)
    if (innerSyn == null) {
        val inferred =
            inferExprRenderedType(expr, selfTypeName)?.trim()?.let { ty ->
                taggedOptionPayloadType(ty)
                    ?: ty.takeIf { it.endsWith("?") }?.removeSuffix("?")?.trim()
            }
        if (inferred != null) {
            recordFromRenderedInner(inferred)
        }
        return
    }
    when (firstSub) {
        is Pat.Ident -> {
            val rawName = firstSub.ident.toString().removePrefix("r#")
            val ktLocal = scopeBuilder.resolveLocalKotlinName(rawName) ?: rustValueIdentToKotlin(firstSub.ident.toString())
            currentTypedLocals = currentTypedLocals + (ktLocal to renderType(innerSyn, selfTypeName))
        }
        is Pat.Tuple -> {
            if (innerSyn is SynType.Tuple) {
                val patElems = firstSub.elems.toList()
                val tyElems = innerSyn.elems.toList()
                val limit = minOf(patElems.size, tyElems.size)
                for (idx in 0 until limit) {
                    val subIdent = unwrapTransparentPat(patElems[idx]) as? Pat.Ident ?: continue
                    val rawName = subIdent.ident.toString().removePrefix("r#")
                    val ktLocal = scopeBuilder.resolveLocalKotlinName(rawName) ?: rustValueIdentToKotlin(subIdent.ident.toString())
                    currentTypedLocals = currentTypedLocals + (ktLocal to renderType(tyElems[idx], selfTypeName))
                }
            }
        }
        else -> {}
    }
}

internal fun KotlinJ2KEmitter.isSyntacticallyNestedSomePat(pat: Pat.TupleStruct): Boolean {
    if ("Some" in inspector.declaredTypeNames || hasDeclaredOptionEnum()) return false
    if (!MatchPatternTraversal.isStdlibOptionVariantPath(pat.path, "Some")) return false
    val firstSub =
        pat.elems
            .toList()
            .singleOrNull()
            ?.let(this::unwrapTransparentPat) ?: return false
    return isOptionNonePat(firstSub) ||
        (firstSub is Pat.TupleStruct && MatchPatternTraversal.isStdlibOptionVariantPath(firstSub.path, "Some"))
}

internal fun KotlinJ2KEmitter.isTaggedOptionScrutinee(
    subjectText: String?,
    selfTypeName: String?,
    subjectExpr: Expr? = null,
): Boolean {
    if (hasDeclaredOptionEnum()) return false
    if (!subjectText.isNullOrEmpty()) {
        val resolved = resolveScrutineeRenderedType(subjectText, selfTypeName, fallbackToSelf = false)
        if (isTaggedCoreOptionRenderedType(resolved)) return true
    }
    if (subjectExpr != null) {
        if (isKnownTaggedOptionExpr(subjectExpr, subjectText.orEmpty(), selfTypeName)) return true
    }
    return false
}

internal fun KotlinJ2KEmitter.coreOptionVariantMatchInfo(
    pat: Pat.TupleStruct,
    subjectText: String?,
    selfTypeName: String?,
    subjectExpr: Expr? = null,
): Pair<String, String>? {
    if ("Some" in inspector.declaredTypeNames || hasDeclaredOptionEnum()) return null
    if (!MatchPatternTraversal.isStdlibOptionVariantPath(pat.path, "Some")) return null
    val isTagged = isTaggedOptionScrutinee(subjectText, selfTypeName, subjectExpr) || isSyntacticallyNestedSomePat(pat)
    if (!isTagged) return null
    return "${sourceOptionName()}.Some" to "value"
}

internal fun KotlinJ2KEmitter.coreResultVariantMatchInfo(pat: Pat.TupleStruct): Pair<String, String>? {
    if (!usesTaggedCoreResult()) return null
    if ("Ok" in inspector.declaredTypeNames || "Err" in inspector.declaredTypeNames) return null
    val pathSegs = pat.path.segments.toList()
    val segs = pathSegs.map { it.ident.toString() }
    val variant = segs.lastOrNull() ?: return null
    if (variant != "Ok" && variant != "Err") return null
    val isCoreResultPath =
        segs.size == 1 ||
            (segs.size == 2 && segs[0] == "Result") ||
            (segs.size >= 3 && segs[segs.size - 2] == "Result" && segs.dropLast(2).all { it in STDLIB_TYPE_PATH_PREFIXES || it == "result" })
    if (!isCoreResultPath) return null
    val prop = if (variant == "Ok") "okValue()" else "errValue()"
    return "${sourceResultName()}.$variant" to prop
}

internal fun KotlinJ2KEmitter.controlFlowVariantMatchInfo(pat: Pat.TupleStruct): Pair<String, String>? {
    if ("Break" in inspector.declaredTypeNames || "Continue" in inspector.declaredTypeNames) return null
    val pathSegs = pat.path.segments.toList()
    val segs = pathSegs.map { it.ident.toString().removePrefix("r#") }
    val variant = segs.lastOrNull() ?: return null
    if (variant != "Break" && variant != "Continue") return null
    val isCfPath =
        segs.size == 1 ||
            (segs.size == 2 && segs[0] == "ControlFlow") ||
            (segs.size >= 3 && segs[segs.size - 2] == "ControlFlow")
    if (!isCfPath) return null
    if ("ControlFlow" !in inspector.declaredTypeNames) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.controlflow.ControlFlow")
    }
    val prop = if (variant == "Break") "cfBreakValue()" else "cfContinueValue()"
    return "ControlFlow.$variant" to prop
}

internal fun KotlinJ2KEmitter.renderMatchLit(lit: Lit, subjectType: String? = null): String {
    if ((lit as? Lit.Int)?.value?.suffix() == "" && currentExpectedNumericKind == null) {
        val kind = expressionTypes?.comparedWith(lit)?.let { resolveNumericKind(renderType(it, null)) }
        if (kind != null) return withExpectedNumericKind(kind) { renderLit(lit) }
    }
    val cleanSubjectType = subjectType?.removeSuffix("?")?.trim()
    val savedParseTarget = currentExpectedParseTargetType
    val base =
        try {
            if (lit is Lit.ByteStr && cleanSubjectType in setOf("List<UByte>", "MutableList<UByte>", "UByteArray", "SliceRef<UByte>", "SliceMut<UByte>", "RustArray<UByte>")) {
                currentExpectedParseTargetType = cleanSubjectType
            }
            renderLit(lit)
        } finally {
            currentExpectedParseTargetType = savedParseTarget
        }
    if (lit is Lit.Int) {
        val kind = currentExpectedNumericKind
        if (kind != null && (kind == NumericKind.U8 || kind == NumericKind.U16 || kind == NumericKind.I8 || kind == NumericKind.I16)) {
            val suffix = ".${NUMERIC_COERCE_SUFFIX_BY_KIND.getValue(kind)}"
            if (!base.endsWith(suffix)) {
                return "$base$suffix"
            }
        }
    }
    return base
}

internal fun KotlinJ2KEmitter.renderMatchRangeBound(
    boundExpr: Expr,
    subject: String,
    indent: String,
    selfTypeName: String?,
): String {
    val u = unwrapParenOrGroupExpr(boundExpr)
    val kind = currentTypedLocals[subject]?.let(::resolveNumericKind)
    if (kind != null && isNumericLiteralOperand(u)) {
        return renderTypedNumericInitializer(boundExpr, kind, indent, selfTypeName)
    }
    return if (u is Expr.Lit && u.lit is Lit.Int) {
        renderMatchLit(u.lit)
    } else {
        renderExpr(boundExpr, indent, selfTypeName)
    }
}

internal fun KotlinJ2KEmitter.renderIfLetPatternAgainstRhs(
    pat: Pat,
    rhs: String,
    indent: String,
    selfTypeName: String?,
    subjectExpr: Expr? = null,
): String =
    SubjectMatchConditionEmitter(this, selfTypeName).renderIfLetAgainstRhs(pat, rhs, indent, subjectExpr)

internal fun KotlinJ2KEmitter.isDiscriminatingOptionInnerPattern(pat: Pat): Boolean =
    PatternPredicateInspector(this).isDiscriminatingOptionInnerPattern(pat)

internal fun KotlinJ2KEmitter.inferForLoopElementRenderedType(iter: Expr, selfTypeName: String?): String? {
    val range = unwrapParenOrGroupExpr(iter) as? Expr.Range
    if (range == null) {
        return inferExprRenderedType(iter, selfTypeName)?.let { extractIndexedElementRenderedType(it, selfTypeName) }
            ?: zippedElementType(iter, selfTypeName)
    }
    val endpoints = listOfNotNull(range.start, range.end)
    return endpoints.firstNotNullOfOrNull { inferExprNumericKind(it, selfTypeName)?.let(::numericKindToPureTypeName) }
        ?: endpoints.firstNotNullOfOrNull { inferExprRenderedType(it, selfTypeName) ?: inferredRenderedType(it, selfTypeName) }
        ?: "Int".takeIf { endpoints.any { ep -> (unwrapParenOrGroupExpr(ep) as? Expr.Lit)?.lit is Lit.Int } }
}

private fun atomicBound(bound: String): String = if (bound.all { it.isLetterOrDigit() || it == '.' || it == '_' }) bound else "($bound)"

/** Whether [body] assigns to `*rawName`, the place a loop variable refers to. */
internal fun KotlinJ2KEmitter.writesThroughReference(rawName: String, body: Block): Boolean = DerefedIdentMutationVisitor(this, rawName).check(body)

internal fun KotlinJ2KEmitter.renderExprForLoop(expr: Expr.ForLoop, indent: String, selfTypeName: String?): String {
    renderZippedWriteLoop(expr, indent, selfTypeName)?.let { return it }
    val loopIterExpr = expr.expr
    val loopPat = unwrapTransparentPat(expr.pat)
    val singleStmt = expr.body.stmts.singleOrNull() as? Stmt.ExprStmt
    val singleAssign = singleStmt?.expr as? Expr.Assign
    val rawPatIdent = (loopPat as? Pat.Ident)?.ident?.toString()?.removePrefix("r#")
    val mutatesDerefedPat = rawPatIdent != null && DerefedIdentMutationVisitor(this, rawPatIdent).check(expr.body)
    val mutIterTargetExpr =
        when {
            loopIterExpr is Expr.Reference && loopIterExpr.mutability != null -> loopIterExpr.expr
            loopIterExpr is Expr.MethodCall &&
                loopIterExpr.method.toString().removePrefix("r#") == "iter_mut" &&
                loopIterExpr.args.isEmpty() -> loopIterExpr.receiver
            mutatesDerefedPat &&
                (
                    inferArrayElementNumericKind(loopIterExpr, selfTypeName) != null ||
                        isIndexableMutableSeqRenderedType(inferExprRenderedType(loopIterExpr, selfTypeName))
                ) -> loopIterExpr
            else -> null
        }
    val mutEnumTuplePat = loopPat as? Pat.Tuple
    val mutEnumElems = mutEnumTuplePat?.elems?.toList()
    val mutEnumCall = loopIterExpr as? Expr.MethodCall
    val mutEnumIdxPat = mutEnumElems?.getOrNull(0)?.let(::unwrapTransparentPat) as? Pat.Ident
    val mutEnumValPat = mutEnumElems?.getOrNull(1)?.let(::unwrapTransparentPat) as? Pat.Ident
    val rawEnumIdxIdent = mutEnumIdxPat?.ident?.toString()?.removePrefix("r#")
    val rawEnumValIdent = mutEnumValPat?.ident?.toString()?.removePrefix("r#")
    val mutatesEnumVal = rawEnumValIdent != null && DerefedIdentMutationVisitor(this, rawEnumValIdent).check(expr.body)
    val mutEnumTargetExpr =
        if (mutEnumElems?.size == 2 &&
            rawEnumIdxIdent != null &&
            mutatesEnumVal &&
            mutEnumCall != null &&
            mutEnumCall.method.toString().removePrefix("r#") == "enumerate" &&
            mutEnumCall.args.isEmpty() &&
            mutEnumCall.turbofish == null
        ) {
            val enumRecv = mutEnumCall.receiver
            when {
                enumRecv is Expr.MethodCall &&
                    enumRecv.method.toString().removePrefix("r#") == "iter_mut" &&
                    enumRecv.args.isEmpty() -> enumRecv.receiver
                enumRecv is Expr.Reference && enumRecv.mutability != null -> enumRecv.expr
                inferArrayElementNumericKind(enumRecv, selfTypeName) != null ||
                    isIndexableMutableSeqRenderedType(inferExprRenderedType(enumRecv, selfTypeName)) -> enumRecv
                else -> null
            }
        } else {
            null
        }
    if (mutEnumTargetExpr != null && mutEnumIdxPat != null && rawEnumIdxIdent != null && rawEnumValIdent != null) {
        val iterText = renderExpr(mutEnumTargetExpr, indent, selfTypeName)
        val elemRenderedTy =
            inferExprRenderedType(mutEnumTargetExpr, selfTypeName)
                ?.let { extractIndexedElementRenderedType(it, selfTypeName) }
                ?: inferArrayElementNumericKind(mutEnumTargetExpr, selfTypeName)?.let(::numericKindToPureTypeName)
        val safeIter = if (isAtomicPostfixReceiver(mutEnumTargetExpr, iterText)) iterText else "($iterText)"
        val bodyIter = safeIter.replace("!!.", ".")
        val part = arrayRange(mutEnumTargetExpr, indent, selfTypeName)
        val prevSubs = activeGuardBindingSubstitutions
        return withComprehensionTypedScope {
            try {
                val idxVar =
                    scopeBuilder
                        .bindLocal(
                            rawEnumIdxIdent,
                            rustValueIdentToKotlin(rawEnumIdxIdent),
                            mutEnumIdxPat.ident.span(),
                        ).kotlinName
                val at = scopeBuilder.bindLocal("_at", "at", mutEnumValPat.ident.span()).kotlinName
                val slotAccess = "${part?.array ?: bodyIter}[$at]"
                activeGuardBindingSubstitutions = prevSubs + (rawEnumValIdent to slotAccess)
                currentTypedLocals = currentTypedLocals + (idxVar to "Usize")
                currentNullableLocals = currentNullableLocals - idxVar
                if (elemRenderedTy != null) {
                    val ktPatLocal = rustValueIdentToKotlin(rawEnumValIdent)
                    currentTypedLocals = currentTypedLocals + (ktPatLocal to elemRenderedTy) + (slotAccess to elemRenderedTy)
                }
                val bodyText = renderBlock(expr.body, indent, selfTypeName, discardLastStmtValue = true)
                val indices = part?.indices ?: indicesOf(mutEnumTargetExpr, safeIter, selfTypeName)
                if (Regex("\\b${Regex.escape(idxVar)}\\b") !in bodyText) {
                    "for ($at in $indices) $bodyText"
                } else {
                    val targetTy = inferExprRenderedType(part?.base ?: mutEnumTargetExpr, selfTypeName)
                    val isNativeSliceOrVec =
                        isLibraryVec(targetTy) ||
                            (
                                !headerContext.rawAbiMode &&
                                    targetTy
                                        ?.removeSuffix("?")
                                        ?.trim()
                                        ?.asKotlinRenderedType()
                                        ?.simpleName in setOf("SliceRef", "SliceMut", "RustArray")
                            )
                    val isCounted = !isNativeSliceOrVec
                    val count = if (part == null || part.start == "0") at else "$at - ${atomicBound(part.first)}"
                    val number = if (isCounted) "${if (count == at) at else "($count)"}.toUsize()" else count
                    "for ($at in $indices) ${bodyText.replaceFirst("{", "{\n$indent    val $idxVar = $number")}"
                }
            } finally {
                activeGuardBindingSubstitutions = prevSubs
            }
        }
    }
    if (mutIterTargetExpr != null && loopPat is Pat.Ident && rawPatIdent != null && mutatesDerefedPat) {
        val iterText = renderExpr(mutIterTargetExpr, indent, selfTypeName)
        val elemKind = inferArrayElementNumericKind(mutIterTargetExpr, selfTypeName)
        val elemRenderedTy =
            inferExprRenderedType(mutIterTargetExpr, selfTypeName)
                ?.let { extractIndexedElementRenderedType(it, selfTypeName) }
                ?: elemKind?.let(::numericKindToPureTypeName)
        val safeIter = if (isAtomicPostfixReceiver(mutIterTargetExpr, iterText)) iterText else "($iterText)"
        val bodyIter = safeIter.replace("!!.", ".")
        val part = arrayRange(mutIterTargetExpr, indent, selfTypeName)
        val indices = part?.indices ?: indicesOf(mutIterTargetExpr, safeIter, selfTypeName)
        val prevSubs = activeGuardBindingSubstitutions
        return withComprehensionTypedScope {
            try {
                val idxVar = scopeBuilder.bindLocal("_idx", "idx", loopPat.ident.span()).kotlinName
                val slotAccess = "${part?.array ?: bodyIter}[$idxVar]"
                activeGuardBindingSubstitutions = prevSubs + (rawPatIdent to slotAccess)
                if (elemRenderedTy != null) {
                    val ktPatLocal = rustValueIdentToKotlin(rawPatIdent)
                    currentTypedLocals = currentTypedLocals + (ktPatLocal to elemRenderedTy) + (slotAccess to elemRenderedTy)
                }
                if (singleAssign != null &&
                    singleAssign.left is Expr.Unary &&
                    (singleAssign.left as Expr.Unary).op is UnOp.Deref &&
                    isDerefedSingleIdent((singleAssign.left as Expr.Unary).expr, rawPatIdent)
                ) {
                    val valRendered = renderTypedNumericInitializer(singleAssign.right, elemKind, "$indent    ", selfTypeName)
                    "for ($idxVar in $indices) {\n$indent    $slotAccess = $valRendered\n$indent}"
                } else {
                    val bodyText = renderBlock(expr.body, indent, selfTypeName, discardLastStmtValue = true)
                    "for ($idxVar in $indices) $bodyText"
                }
            } finally {
                activeGuardBindingSubstitutions = prevSubs
            }
        }
    }
    val effectiveIterExpr =
        if (loopIterExpr is Expr.MethodCall &&
            loopIterExpr.args.isEmpty() &&
            loopIterExpr.turbofish == null &&
            loopIterExpr.method.toString().removePrefix("r#") in setOf("iter", "iter_mut", "into_iter") &&
            inferArrayElementNumericKind(loopIterExpr.receiver, selfTypeName) != null
        ) {
            loopIterExpr.receiver
        } else {
            loopIterExpr
        }
    val rawIterText = renderReversedRange(effectiveIterExpr, indent, selfTypeName) ?: renderExpr(effectiveIterExpr, indent, selfTypeName)
    var iterText =
        if (effectiveIterExpr !== loopIterExpr && inferExprRenderedType(effectiveIterExpr, selfTypeName)?.endsWith("?") == true && !rawIterText.endsWith("!!")) {
            "$rawIterText!!"
        } else {
            rawIterText
        }
    val iterSourceTy = inferExprRenderedType(effectiveIterExpr, selfTypeName)?.removeSuffix("?")?.trim()
    val iterSourceHead = iterSourceTy?.simpleKotlinTypeName()
    val knownKotlinIterableHeads =
        setOf(
            "List",
            "MutableList",
            "ArrayList",
            "Set",
            "MutableSet",
            "HashSet",
            "LinkedHashSet",
            "Map",
            "MutableMap",
            "HashMap",
            "LinkedHashMap",
            "ArrayDeque",
            "Iterable",
            "Iterator",
            "Sequence",
            "IntRange",
            "LongRange",
            "UIntRange",
            "ULongRange",
            "UsizeRange",
            "IsizeRange",
            "CharRange",
            "IntProgression",
            "LongProgression",
            "UIntProgression",
            "ULongProgression",
            "UsizeProgression",
            "IsizeProgression",
            "String",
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
    if (iterSourceTy != null &&
        iterSourceHead != null &&
        iterSourceHead !in knownKotlinIterableHeads &&
        unwrapParenOrGroupExpr(effectiveIterExpr) !is Expr.Range &&
        effectiveIterExpr === loopIterExpr
    ) {
        val unwrappedLoop = unwrapParenOrGroupExpr(effectiveIterExpr)
        val innerDerefTarget =
            (unwrappedLoop as? Expr.Reference)
                ?.let { unwrapParenOrGroupExpr(it.expr) }
                ?.let { refInner ->
                    if (refInner is Expr.Unary && refInner.op is UnOp.Deref) {
                        val baseTy = inferExprRenderedType(refInner.expr, selfTypeName)?.removeSuffix("?")?.trim()
                        val targetTy = baseTy?.let { resolveDirectDerefTarget(it) }
                        if (baseTy != null && targetTy != null) baseTy to targetTy else null
                    } else {
                        null
                    }
                }
        val recvAtom = if (isAtomicPostfixReceiver(effectiveIterExpr, iterText)) iterText else "($iterText)"
        if (innerDerefTarget != null && !iterText.endsWith(".deref()")) {
            val (baseTy, derefTy) = innerDerefTarget
            val derefOwner = derefTy.simpleKotlinTypeName()
            if (derefOwner.isNotEmpty() &&
                (
                    "intoIter" in inspector.instanceMethodsByType[derefOwner].orEmpty() ||
                        "$derefOwner.intoIter" in headerContext.crateInstanceMethodKeys ||
                        "$derefOwner.intoIter" in headerContext.crateCompanionExtensionSubpackages
                )
            ) {
                registerCompanionExtensionImportIfNeeded("${baseTy.headKotlinTypePath()}.deref")
                registerCompanionExtensionImportIfNeeded("$derefOwner.intoIter")
                iterText = "$recvAtom.deref().intoIter()"
            }
        } else if (
            "intoIter" in inspector.instanceMethodsByType[iterSourceHead].orEmpty() ||
            "$iterSourceHead.intoIter" in headerContext.crateInstanceMethodKeys ||
            "$iterSourceHead.intoIter" in headerContext.crateCompanionExtensionSubpackages
        ) {
            registerCompanionExtensionImportIfNeeded("$iterSourceHead.intoIter")
            val methodTuple: Triple<Signature, Block?, Generics?>? =
                CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, iterSourceHead, "into_iter")
                    ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, iterSourceHead, "intoIter")
                    ?: resolveMethodSignatureForOwner(iterSourceHead, "intoIter")?.let { Triple(it.second, null, null) }
            val witnessArgs =
                if (methodTuple != null) {
                    val recvTypeArgSyns =
                        iterSourceTy
                            .asKotlinRenderedType()
                            ?.typeArgs
                            ?.mapNotNull(::renderedKotlinTypeToSynType)
                            .orEmpty()
                    val sigToInspect =
                        methodTuple.third?.let { ownerGen ->
                            if (methodTuple.first.generics.params
                                    .isEmpty() && !ownerGen.params.isEmpty()
                            ) {
                                methodTuple.first.copy(generics = ownerGen)
                            } else {
                                methodTuple.first
                            }
                        } ?: methodTuple.first
                    resolveForwardedWitnessArgsForSignature(
                        calleeSig = sigToInspect,
                        calleeBlock = methodTuple.second,
                        explicitTypeArgs = recvTypeArgSyns,
                        renderedExistingArgs = emptyList(),
                        selfTypeName = selfTypeName,
                        ownerGenerics = methodTuple.third,
                        calleeSelfTypeName = iterSourceTy,
                        receiverRenderedType = iterSourceTy,
                    )
                } else {
                    emptyList()
                }
            iterText = "$recvAtom.intoIter(${witnessArgs.joinToString(", ")})"
        }
    }
    val prevSmart = currentSmartCastNonNullLocals
    val prevTyped = currentTypedLocals
    val prevNullable = currentNullableLocals
    val iterElemTy =
        inferForLoopElementRenderedType(effectiveIterExpr, selfTypeName)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    val enumElemTy =
        if (mutEnumCall != null &&
            mutEnumCall.method.toString().removePrefix("r#") == "enumerate" &&
            mutEnumCall.args.isEmpty() &&
            mutEnumCall.turbofish == null &&
            loopPat is Pat.Tuple &&
            loopPat.elems.size == 2
        ) {
            val enumRecv = mutEnumCall.receiver
            val enumBaseExpr =
                if (enumRecv is Expr.MethodCall &&
                    enumRecv.args.isEmpty() &&
                    enumRecv.turbofish == null &&
                    enumRecv.method.toString().removePrefix("r#") in setOf("iter", "iter_mut", "into_iter")
                ) {
                    enumRecv.receiver
                } else {
                    enumRecv
                }
            inferExprRenderedType(enumBaseExpr, selfTypeName)
                ?.let { extractIndexedElementRenderedType(it, selfTypeName) }
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
    scopeBuilder.enterCompr()
    return try {
        val bindings =
            extractPatternBindingNames(
                pat = expr.pat,
                selfTypeName = selfTypeName,
                includeCtorInTupleStruct = false,
                bindToScope = true,
            )
        if (enumElemTy != null && bindings.size == 2) {
            val idxVar = bindings[0]
            val elemVar = bindings[1]
            currentTypedLocals = currentTypedLocals + (idxVar to "Usize") + (elemVar to enumElemTy)
            currentNullableLocals = currentNullableLocals - idxVar
            currentNullableLocals =
                if (enumElemTy.endsWith("?")) {
                    currentNullableLocals + elemVar
                } else {
                    currentNullableLocals - elemVar
                }
        } else if (iterElemTy != null && bindings.size == 1 && unwrapTransparentPat(expr.pat) is Pat.Ident) {
            val loopVar = bindings[0]
            currentTypedLocals = currentTypedLocals + (loopVar to iterElemTy)
            currentNullableLocals =
                if (iterElemTy.endsWith("?")) {
                    currentNullableLocals + loopVar
                } else {
                    currentNullableLocals - loopVar
                }
        } else if (iterElemTy != null && loopPat is Pat.Tuple && bindings.size in 2..3) {
            val parsedElem = iterElemTy.removeSuffix("?").trim().asKotlinRenderedType()
            val tupleSlotTypes =
                parsedElem
                    ?.takeIf {
                        (bindings.size == 2 && it.simpleName == "Pair" && it.typeArgs.size == 2) ||
                            (bindings.size == 3 && it.simpleName == "Triple" && it.typeArgs.size == 3)
                    }?.typeArgs
            if (tupleSlotTypes != null) {
                val extraTyped = linkedMapOf<String, String>()
                var nextNullable = currentNullableLocals
                for ((idx, bVar) in bindings.withIndex()) {
                    val slotTy = tupleSlotTypes[idx].trim()
                    if (slotTy.isNotEmpty()) {
                        extraTyped[bVar] = slotTy
                        nextNullable = if (slotTy.endsWith("?")) nextNullable + bVar else nextNullable - bVar
                    }
                }
                currentTypedLocals = currentTypedLocals + extraTyped
                currentNullableLocals = nextNullable
            }
        }
        val loopHeader =
            when {
                bindings.isEmpty() ->
                    if (activeIgnoredForLoopDepth == 0) "ignored" else "ignored$activeIgnoredForLoopDepth"
                bindings.size == 1 -> bindings[0]
                else -> "(${bindings.joinToString(", ")})"
            }
        val bodyText =
            if (bindings.isEmpty()) {
                activeIgnoredForLoopDepth += 1
                try {
                    renderBlock(expr.body, indent, selfTypeName, discardLastStmtValue = true)
                } finally {
                    activeIgnoredForLoopDepth -= 1
                }
            } else {
                renderBlock(expr.body, indent, selfTypeName, discardLastStmtValue = true)
            }
        val effectiveLoopHeader =
            if (bindings.size > 1) {
                val bodyWalker = KotlinTokenWalker(bodyText)
                val sanitized =
                    bindings.map { binding ->
                        if (binding != "_" && binding != "ignored" && !bodyWalker.containsIdentifier(binding)) "_" else binding
                    }
                "(${sanitized.joinToString(", ")})"
            } else {
                loopHeader
            }
        val narrowed = narrowedRangeItem(this, effectiveIterExpr, iterElemTy)?.removePrefix("it")
        if (narrowed != null && bindings.size == 1 && Regex("\\b${Regex.escape(effectiveLoopHeader)}\\b") in bodyText) {
            val at = scopeBuilder.bindLocal("_at", "at", expr.pat.span()).kotlinName
            "for ($at in $iterText) ${bodyText.replaceFirst("{", "{\n$indent    val $effectiveLoopHeader = $at$narrowed")}"
        } else {
            "for ($effectiveLoopHeader in $iterText) $bodyText"
        }
    } finally {
        scopeBuilder.exitCompr()
        currentSmartCastNonNullLocals = prevSmart
        currentTypedLocals = prevTyped
        currentNullableLocals = prevNullable
    }
}

internal fun KotlinJ2KEmitter.isDerefedSingleIdent(expr: Expr, rawIdent: String): Boolean {
    val unwrapped = unwrapParenOrGroupExpr(expr)
    if (unwrapped !is Expr.Path || unwrapped.qself != null || unwrapped.path.segments.size != 1) return false
    val firstSeg = unwrapped.path.segments.first() ?: return false
    return firstSeg.ident.toString().removePrefix("r#") == rawIdent
}

private fun isIndexableMutableSeqRenderedType(renderedType: String?): Boolean {
    val clean = renderedType?.removeSuffix("?")?.trim() ?: return false
    return clean in PRIMITIVE_ARRAY_TYPES ||
        clean == "CharArray" ||
        clean == "U128Array" ||
        clean == "I128Array" ||
        clean.startsWith("Array<") ||
        clean.startsWith("MutableList<") ||
        clean.startsWith("ArrayList<") ||
        clean.startsWith("SliceMut<") ||
        clean.startsWith("RustArray<")
}

private fun KotlinJ2KEmitter.inferJointTupleMatchArmType(
    arms: List<Arm>,
    selfTypeName: String?,
): String? {
    val tupleArms = mutableListOf<Pair<Arm, Expr.Tuple>>()
    for (arm in arms) {
        val rawBody = unwrapParenOrGroupExpr(arm.body)
        if (rawBody is Expr.Continue || rawBody is Expr.Break || rawBody is Expr.Return) continue
        if (rawBody is Expr.BlockExpr && blockAlwaysDiverges(rawBody.block)) continue
        val unwrapped =
            if (rawBody is Expr.BlockExpr && rawBody.block.stmts.size == 1) {
                (rawBody.block.stmts.first() as? Stmt.ExprStmt)
                    ?.takeIf { it.semiToken == null }
                    ?.expr
                    ?.let(::unwrapParenOrGroupExpr)
                    ?: rawBody
            } else {
                rawBody
            }
        if (unwrapped is Expr.Continue || unwrapped is Expr.Break || unwrapped is Expr.Return) continue
        val tuple = unwrapped as? Expr.Tuple ?: return null
        tupleArms += arm to tuple
    }
    if (tupleArms.size < 2) return null
    val arity =
        tupleArms
            .first()
            .second.elems.size
    if (arity !in 2..3 || tupleArms.any { it.second.elems.size != arity }) return null

    val slotCandidates = Array(arity) { linkedSetOf<String>() }
    val slotHasUnsuffixedIntLit = BooleanArray(arity)
    val slotHasUnsuffixedFloatLit = BooleanArray(arity)
    val savedLocals = currentTypedLocals
    try {
        for ((arm, tuple) in tupleArms) {
            val armLocals = linkedMapOf<String, String>()
            val pat = unwrapTransparentPat(armPattern(arm))
            if (pat is Pat.TupleStruct) {
                val pathStr =
                    pat.path.segments
                        .toList()
                        .joinToString(".") { rustTypeIdentToKotlin(it.cleanIdent()) }
                val lastKt = pat.path.lastKotlinTypeName()
                val fieldSyns: List<SynType>? =
                    inspector.enumVariantFieldTypes[pathStr]
                        ?: lastKt?.let { inspector.enumVariantFieldTypes[it] }
                        ?: lastKt?.let { owner ->
                            val fields = inspector.structFieldSynTypesByType[owner]
                            when {
                                fields == null -> null
                                fields.size == 1 && "value" in fields -> listOf(fields.getValue("value"))
                                else -> (0 until pat.elems.size).mapNotNull { i -> fields["field$i"] }.takeIf { it.size == pat.elems.size }
                            }
                        }
                if (fieldSyns != null) {
                    for ((idx, subPat) in pat.elems.toList().withIndex()) {
                        val identPat = unwrapTransparentPat(subPat) as? Pat.Ident ?: continue
                        val synTy = fieldSyns.getOrNull(idx) ?: continue
                        val ktName = rustValueIdentToKotlin(identPat.ident.cleanIdent())
                        armLocals[ktName] = renderType(synTy, selfTypeName).trim()
                    }
                }
            }
            currentTypedLocals = savedLocals + armLocals
            for ((idx, rawElem) in tuple.elems.toList().withIndex()) {
                val elem = unwrapParenOrGroupExpr(rawElem)
                if (elem is Expr.Lit) {
                    val lit = elem.lit
                    if (lit is Lit.Int && lit.value.suffix().isEmpty()) {
                        slotHasUnsuffixedIntLit[idx] = true
                        continue
                    }
                    if (lit is Lit.Float && lit.value.suffix().isEmpty()) {
                        slotHasUnsuffixedFloatLit[idx] = true
                        continue
                    }
                }
                val inferred =
                    inferExprRenderedType(elem, selfTypeName)?.trim()
                        ?: inferExprNumericKind(elem, selfTypeName)?.let(::numericKindToPureTypeName)
                if (!inferred.isNullOrEmpty() && inferred !in setOf("Any", "Any?", "*")) {
                    slotCandidates[idx] += inferred
                }
            }
        }
    } finally {
        currentTypedLocals = savedLocals
    }

    var needsCoercion = false
    val resolvedSlots =
        (0 until arity).map { idx ->
            val unique = slotCandidates[idx].singleOrNull()
            when {
                unique != null -> {
                    val nk = resolveNumericKind(unique.removeSuffix("?"))
                    if ((slotHasUnsuffixedIntLit[idx] && nk != null && nk != NumericKind.I32) ||
                        (slotHasUnsuffixedFloatLit[idx] && nk != null && nk != NumericKind.F64)
                    ) {
                        needsCoercion = true
                    }
                    unique
                }
                slotCandidates[idx].isEmpty() && slotHasUnsuffixedIntLit[idx] -> "Int"
                slotCandidates[idx].isEmpty() && slotHasUnsuffixedFloatLit[idx] -> "Double"
                else -> return null
            }
        }
    if (!needsCoercion) return null
    val wrapper = if (arity == 2) "Pair" else "Triple"
    return "$wrapper<${resolvedSlots.joinToString(", ")}>"
}

internal fun KotlinJ2KEmitter.renderExprMatch(expr: Expr.Match, indent: String, selfTypeName: String?): String {
    val savedKind = currentExpectedNumericKind
    val subject = withNeutralConditionContext { renderExpr(expr.expr, indent, selfTypeName) }
    val arms = deduplicateComplementaryCfgArms(expr.arms)
    if (arms.isEmpty()) {
        return if (subject.all { it.isLetterOrDigit() || it == '_' }) {
            "error(\"unreachable\")"
        } else {
            "run { $subject; error(\"unreachable\") }"
        }
    }
    tryRenderMutableSliceGetMutMatch(expr, arms, indent, selfTypeName)?.let { return it }
    val isSimpleSubject = subject.all { it.isLetterOrDigit() || it == '_' }
    tryRenderStdlibResultMatch(expr, subject, isSimpleSubject, indent, selfTypeName)?.let { return it }
    val hasNestedOptionArmPat =
        arms.any { arm ->
            val p = unwrapTransparentPat(armPattern(arm))
            p is Pat.TupleStruct && isSyntacticallyNestedSomePat(p)
        }
    val isTaggedScrutinee =
        isTaggedCoreOptionRenderedType(inferExprRenderedType(expr.expr, selfTypeName)) || hasNestedOptionArmPat
    val reorderedOptionArms =
        if (!isTaggedScrutinee &&
            arms.size == 2 &&
            arms.all { armGuardExpr(it) == null } &&
            isPlainIrrefutableSomePat(armPattern(arms[0])) &&
            isOptionNonePat(armPattern(arms[1]))
        ) {
            listOf(arms[1], arms[0])
        } else {
            arms
        }
    val useBooleanWhen =
        reorderedOptionArms.any { arm ->
            val p = unwrapTransparentPat(armPattern(arm))
            armGuardExpr(arm) != null ||
                patRequiresBooleanCondition(p) ||
                (
                    isTaggedScrutinee &&
                        p is Pat.TupleStruct &&
                        MatchPatternTraversal.isStdlibOptionVariantPath(p.path, "Some") &&
                        p.elems.toList().any(::isDiscriminatingSubpattern)
                )
        } ||
            (!isTaggedScrutinee && reorderedOptionArms.dropLast(1).any { isPlainIrrefutableSomePat(armPattern(it)) })
    if (useBooleanWhen) {
        return renderBooleanExprMatch(expr, subject, isSimpleSubject, indent, selfTypeName, forceTaggedOptionScrutinee = isTaggedScrutinee)
    }

    val isDiscardedMatchStmt = currentDirectStmtExpr === expr && currentDirectTailReturnExpr !== expr
    val effectiveArms = expandOrArmsWithBindings(reorderedOptionArms)
    val unwrappedSubjExpr = unwrapParenOrGroupExpr(expr.expr)
    val mutRefWritebackTarget =
        if (unwrappedSubjExpr is Expr.Reference &&
            unwrappedSubjExpr.mutability != null &&
            isSimpleSubject &&
            effectiveArms.any { matchArmMutatesTupleVariantBinding(it) }
        ) {
            subject
        } else {
            null
        }
    val needsSubjectVar =
        mutRefWritebackTarget != null ||
            (!isSimpleSubject && effectiveArms.any { armReferencesSubject(armPattern(it)) })
    return withMatchScrutineeScope(expr.expr, subject, bindFreshSubject = needsSubjectVar, selfTypeName = selfTypeName) { subjectVar ->
        val armIndent = "$indent    "
        val condEmitter = SubjectMatchConditionEmitter(this, selfTypeName)
        val patConditions =
            try {
                currentExpectedNumericKind = inferScrutineeNumericKind(expr.expr, selfTypeName)
                effectiveArms.mapIndexed { idx, arm ->
                    condEmitter.renderSubjectArm(
                        armPattern(arm),
                        subjectVar,
                        armIndent,
                        isLastArm = idx == effectiveArms.lastIndex,
                    )
                }
            } finally {
                currentExpectedNumericKind = savedKind
            }

        val savedMatchParseTarget = currentExpectedParseTargetType
        if (savedMatchParseTarget == null) {
            inferJointTupleMatchArmType(effectiveArms, selfTypeName)?.let {
                currentExpectedParseTargetType = it
            }
        }
        val renderedArms =
            try {
                effectiveArms.mapIndexed { idx, arm ->
                    val nextCond = patConditions.getOrNull(idx + 1)
                    val nextStartsWithIn = nextCond != null && (nextCond.startsWith("in ") || nextCond.startsWith("!in "))
                    renderSubjectMatchArm(
                        arm = arm,
                        patCond = patConditions[idx],
                        subjectText = subjectVar,
                        indent = armIndent,
                        selfTypeName = selfTypeName,
                        wrapBodyBeforeInArm = nextStartsWithIn,
                        mutRefWritebackTarget = mutRefWritebackTarget,
                        discardPureArmBody = isDiscardedMatchStmt,
                    )
                }
            } finally {
                currentExpectedParseTargetType = savedMatchParseTarget
            }
        val subjectVarUsed =
            needsSubjectVar &&
                (
                    patConditions.any { KotlinCodeTokenIndex(it).hasIdent(subjectVar) } ||
                        renderedArms.any { KotlinCodeTokenIndex(it).hasIdent(subjectVar) }
                )
        val hoistVarSubject = subjectVarUsed && subject.contains("var ")
        val whenHeader =
            when {
                hoistVarSubject -> subjectVar
                subjectVarUsed -> "val $subjectVar = $subject"
                else -> subject
            }
        val sb = StringBuilder()
        if (hoistVarSubject) {
            sb
                .append("run {\n")
                .append(armIndent)
                .append("val ")
                .append(subjectVar)
                .append(" = ")
                .append(subject)
                .append('\n')
                .append(armIndent)
        }
        sb.append("when (").append(whenHeader).append(") {\n")
        for (renderedArm in renderedArms) {
            sb.append(renderedArm).append('\n')
        }
        val singleArmCond = patConditions.singleOrNull()?.trim()
        val needsRangeElse =
            patConditions.isNotEmpty() &&
                patConditions.none { it.trim() == "else" } &&
                patConditions.any { cond ->
                    cond.split(',').any { it.trim().startsWith("in ") }
                }
        if (needsRangeElse ||
            (
                singleArmCond != null &&
                    (
                        singleArmCond.endsWith(".Ok") ||
                            singleArmCond.endsWith(".Err") ||
                            singleArmCond.endsWith(".Continue") ||
                            singleArmCond.endsWith(".Break")
                    ) &&
                    singleArmCond.startsWith("is ")
            )
        ) {
            sb.append(armIndent).append("else -> error(\"unreachable\")\n")
        }
        sb.append(indent).append("}")
        if (hoistVarSubject) {
            sb.append('\n').append(indent).append('}')
        }
        sb.toString()
    }
}

internal fun KotlinJ2KEmitter.armPattern(arm: Arm): Pat =
    (arm.pat as? Pat.Guard)?.pat ?: arm.pat

internal fun KotlinJ2KEmitter.armGuardExpr(arm: Arm): Expr? =
    (arm.pat as? Pat.Guard)?.guard

internal fun KotlinJ2KEmitter.tryRenderStdlibResultMatch(
    expr: Expr.Match,
    subject: String,
    isSimpleSubject: Boolean,
    indent: String,
    selfTypeName: String?,
): String? {
    if ("Ok" in inspector.declaredTypeNames || "Err" in inspector.declaredTypeNames) return null
    val arms = expr.arms
    if (arms.size != 2 || arms.any { armGuardExpr(it) != null }) return null
    val p0 = unwrapTransparentPat(armPattern(arms[0]))
    val p1 = unwrapTransparentPat(armPattern(arms[1]))
    val (okArm, errArm) =
        when {
            isStdlibResultArmPat(p0, "Ok") && (isStdlibResultArmPat(p1, "Err") || p1 is Pat.Wild) -> arms[0] to arms[1]
            isStdlibResultArmPat(p1, "Ok") && (isStdlibResultArmPat(p0, "Err") || p0 is Pat.Wild) -> arms[1] to arms[0]
            else -> return null
        }
    val wrapInRun = !isSimpleSubject
    return withMatchScrutineeScope(expr.expr, subject, bindFreshSubject = wrapInRun, selfTypeName = selfTypeName) { subjectVar ->
        val ifIndent = if (wrapInRun) "$indent    " else indent
        val okSubPat = (unwrapTransparentPat(armPattern(okArm)) as Pat.TupleStruct).elems.toList().firstOrNull()
        val errSubPat = (unwrapTransparentPat(armPattern(errArm)) as? Pat.TupleStruct)?.elems?.toList()?.firstOrNull()
        val okValueExpr = "$subjectVar.okValue()"
        val errValueExpr = "$subjectVar.errValue()"

        val okBranch =
            withComprehensionTypedScope {
                val bindings = mutableListOf<String>()
                if (okSubPat != null && armReferencesSubject(okSubPat)) {
                    if (unwrapTransparentPat(okSubPat) is Pat.Ident) {
                        bindings += extractMatchArmBindings(okSubPat, okValueExpr, "$ifIndent    ", selfTypeName, bindToScope = true)
                    } else {
                        val okTmp = scopeBuilder.bindLocal("_okVal", "okVal", okSubPat.span()).kotlinName
                        unwrapSynTypePathArg(currentScrutineeSynTypes[subjectVar], setOf("Result"), 0)?.let { okSyn ->
                            currentScrutineeSynTypes = currentScrutineeSynTypes + (okTmp to okSyn)
                        }
                        bindings += "$ifIndent    val $okTmp = $okValueExpr"
                        bindings += extractMatchArmBindings(okSubPat, okTmp, "$ifIndent    ", selfTypeName, bindToScope = true)
                    }
                }
                renderResultBranchBlock(okArm.body, bindings, ifIndent, selfTypeName)
            }
        val errBranch =
            withComprehensionTypedScope {
                val bindings =
                    if (errSubPat != null && armReferencesSubject(errSubPat)) {
                        extractMatchArmBindings(errSubPat, errValueExpr, "$ifIndent    ", selfTypeName, bindToScope = true)
                    } else {
                        emptyList()
                    }
                renderResultBranchBlock(errArm.body, bindings, ifIndent, selfTypeName)
            }

        val result = sourceResultName()
        val ifText = "when ($subjectVar) { is $result.Ok<*, *> -> $okBranch; is $result.Err<*, *> -> $errBranch }"
        if (wrapInRun) {
            "run {\n${ifIndent}val $subjectVar = $subject\n$ifIndent$ifText\n$indent}"
        } else {
            ifText
        }
    }
}

internal fun KotlinJ2KEmitter.tryRenderMutableSliceGetMutMatch(
    expr: Expr.Match,
    arms: List<Arm>,
    indent: String,
    selfTypeName: String?,
): String? {
    if ("Some" in inspector.declaredTypeNames || "None" in inspector.declaredTypeNames) return null
    if (arms.size != 2 || arms.any { armGuardExpr(it) != null }) return null
    val p0 = unwrapTransparentPat(armPattern(arms[0]))
    val p1 = unwrapTransparentPat(armPattern(arms[1]))
    val (someArm, noneArm) =
        when {
            (p0 as? Pat.TupleStruct)?.let(::isOptionSomeTupleStructPat) == true &&
                (isOptionNonePat(p1) || p1 is Pat.Wild) -> arms[0] to arms[1]
            (p1 as? Pat.TupleStruct)?.let(::isOptionSomeTupleStructPat) == true &&
                (isOptionNonePat(p0) || p0 is Pat.Wild) -> arms[1] to arms[0]
            else -> return null
        }
    val somePat = unwrapTransparentPat(armPattern(someArm)) as? Pat.TupleStruct ?: return null
    val elemIdentPat = unwrapTransparentPat(somePat.elems.toList().singleOrNull() ?: return null) as? Pat.Ident ?: return null
    val rawV =
        elemIdentPat.ident
            .toString()
            .removePrefix("r#")
            .takeIf { it != "_" } ?: return null
    return tryRenderMutableSliceGetMutBranch(
        rootExpr = expr,
        scrutineeExpr = expr.expr,
        rawV = rawV,
        vSpan = elemIdentPat.ident.span(),
        someBodyExpr = someArm.body,
        noneBodyExpr = noneArm.body,
        indent = indent,
        selfTypeName = selfTypeName,
    )
}

internal fun KotlinJ2KEmitter.tryRenderMutableSliceGetMutIfLet(
    expr: Expr.If,
    cond: Expr.Let,
    indent: String,
    selfTypeName: String?,
): String? {
    if ("Some" in inspector.declaredTypeNames) return null
    val unwrappedPat = unwrapTransparentPat(cond.pat) as? Pat.TupleStruct ?: return null
    if (!isOptionSomeTupleStructPat(unwrappedPat)) return null
    val elemIdentPat = unwrapTransparentPat(unwrappedPat.elems.toList().singleOrNull() ?: return null) as? Pat.Ident ?: return null
    val rawV =
        elemIdentPat.ident
            .toString()
            .removePrefix("r#")
            .takeIf { it != "_" } ?: return null
    val thenBlockExpr =
        Expr.BlockExpr(
            attrs = emptyList(),
            label = null,
            block = expr.thenBranch,
        )
    return tryRenderMutableSliceGetMutBranch(
        rootExpr = expr,
        scrutineeExpr = cond.expr,
        rawV = rawV,
        vSpan = elemIdentPat.ident.span(),
        someBodyExpr = thenBlockExpr,
        noneBodyExpr = expr.elseBranch?.expr,
        indent = indent,
        selfTypeName = selfTypeName,
    )
}

private fun KotlinJ2KEmitter.unwrapSingleGetMutStmtExpr(expr: Expr): Expr {
    var cur = unwrapParenOrGroupExpr(expr)
    while (cur is Expr.BlockExpr && cur.label == null) {
        val stmts = cur.block.stmts.filterNot { it is Stmt.ItemStmt }
        val onlyStmt = stmts.singleOrNull() as? Stmt.ExprStmt ?: break
        cur = unwrapParenOrGroupExpr(onlyStmt.expr)
    }
    return cur
}

private fun directCompoundAssignOperator(op: BinOp): String? =
    when (op) {
        is BinOp.AddAssign -> "+="
        is BinOp.SubAssign -> "-="
        is BinOp.MulAssign -> "*="
        is BinOp.DivAssign -> "/="
        is BinOp.RemAssign -> "%="
        else -> null
    }

private fun KotlinJ2KEmitter.isDerefRawIdentExpr(
    lhs: Expr,
    rawV: String,
): Boolean {
    val u = unwrapParenOrGroupExpr(lhs) as? Expr.Unary ?: return false
    if (u.op !is UnOp.Deref) return false
    val inner = unwrapParenOrGroupExpr(u.expr) as? Expr.Path ?: return false
    return inner.qself == null && inner.path.segments.len() == 1 && inner.path.firstCleanIdent() == rawV
}

private fun KotlinJ2KEmitter.tryRenderMutableSliceGetMutBranch(
    rootExpr: Expr,
    scrutineeExpr: Expr,
    rawV: String,
    vSpan: io.github.kotlinmania.procmacro2.Span,
    someBodyExpr: Expr,
    noneBodyExpr: Expr?,
    indent: String,
    selfTypeName: String?,
): String? {
    val uScrut = unwrapParenOrGroupExpr(scrutineeExpr) as? Expr.MethodCall ?: return null
    if (uScrut.method.toString().removePrefix("r#") != "get_mut" ||
        uScrut.turbofish != null ||
        uScrut.args.len() != 1
    ) {
        return null
    }
    val idxExpr = uScrut.args.toList().single()
    val unwrappedIdxExpr = unwrapParenOrGroupExpr(idxExpr)
    if (unwrappedIdxExpr is Expr.Range) return null

    val recvTy = inferExprRenderedType(uScrut.receiver, selfTypeName)?.removeSuffix("?")?.trim()
    val recvHead = recvTy?.headKotlinTypePath()?.substringAfterLast('.')
    if (recvHead != null &&
        recvHead !in
        setOf(
            "MutableList",
            "ArrayList",
            "List",
            "Array",
            "Vec",
            "SliceMut",
            "RustArray",
            "ByteArray",
            "ShortArray",
            "IntArray",
            "LongArray",
            "FloatArray",
            "DoubleArray",
            "BooleanArray",
            "CharArray",
            "UByteArray",
            "UShortArray",
            "UIntArray",
            "ULongArray",
        )
    ) {
        return null
    }
    if (!armBodyMutatesBinding(someBodyExpr, rawV)) return null

    val elemTy = recvTy?.let { extractIndexedElementRenderedType(it, selfTypeName) }
    val elemKind = elemTy?.let(::resolveNumericKind)
    val recvStr = renderExpr(uScrut.receiver, indent, selfTypeName)
    val recvAtom = if (isAtomicPostfixReceiver(uScrut.receiver, recvStr)) recvStr else "($recvStr)"
    val isVecRecv = recvHead == "Vec" || isMutableVecExpr(uScrut.receiver, recvStr, selfTypeName)

    val normalizedIdx = if (isVecRecv) renderVecIndex(idxExpr, indent, selfTypeName) else renderIndexOf(idxExpr, recvTy, indent, selfTypeName)
    val isSimpleLocalIdx =
        unwrappedIdxExpr is Expr.Path &&
            unwrappedIdxExpr.qself == null &&
            unwrappedIdxExpr.path.segments.len() == 1 &&
            isAtomicPostfixReceiver(idxExpr, normalizedIdx)

    val isDirectStmt = rootExpr === currentDirectStmtExpr
    val hoistIdx = !isSimpleLocalIdx
    val idxSlot =
        if (hoistIdx) {
            scopeBuilder.bindLocal("_mutIdx", "mutIdx", uScrut.span()).kotlinName
        } else {
            normalizedIdx
        }
    val needsRunWrap = hoistIdx && !isDirectStmt
    val ifIndent = if (needsRunWrap) "$indent    " else indent
    val branchIndent = "$ifIndent    "

    val directSingleStmt = unwrapSingleGetMutStmtExpr(someBodyExpr)
    val directAssignParts: Triple<String, Expr, Boolean>? =
        when (directSingleStmt) {
            is Expr.Binary -> {
                val assignOp = directCompoundAssignOperator(directSingleStmt.op)
                if (assignOp != null &&
                    isDerefRawIdentExpr(directSingleStmt.left, rawV) &&
                    rawV !in collectUsedRawIdentsInExpr(directSingleStmt.right)
                ) {
                    Triple(assignOp, directSingleStmt.right, false)
                } else {
                    null
                }
            }
            is Expr.Assign -> {
                if (isDerefRawIdentExpr(directSingleStmt.left, rawV) &&
                    rawV !in collectUsedRawIdentsInExpr(directSingleStmt.right)
                ) {
                    Triple("=", directSingleStmt.right, true)
                } else {
                    null
                }
            }
            else -> null
        }

    val thenBlockText =
        if (directAssignParts != null) {
            val (opStr, rhsExpr, isPlainAssign) = directAssignParts
            val renderedRhs =
                if (elemKind != null) {
                    renderTypedNumericInitializer(rhsExpr, elemKind, branchIndent, selfTypeName)
                } else {
                    renderExpr(rhsExpr, branchIndent, selfTypeName)
                }
            val updateLine =
                if (isVecRecv) {
                    if (isPlainAssign) {
                        "$recvAtom.set($idxSlot, $renderedRhs)"
                    } else {
                        val plainOp = opStr.removeSuffix("=")
                        "$recvAtom.set($idxSlot, $recvAtom.get($idxSlot) $plainOp ($renderedRhs))"
                    }
                } else {
                    "$recvAtom[$idxSlot] $opStr $renderedRhs"
                }
            "{\n$branchIndent$updateLine\n$ifIndent}"
        } else {
            withComprehensionTypedScope {
                val vKt =
                    scopeBuilder
                        .bindLocal(
                            rawV,
                            rustValueIdentToKotlin(rawV),
                            vSpan,
                            assignCount = AssignCount.Any,
                        ).kotlinName
                val prevTyped = currentTypedLocals
                if (elemTy != null) {
                    currentTypedLocals = currentTypedLocals + (vKt to elemTy)
                }
                try {
                    val tryIndent = "$branchIndent    "
                    val innerLines = mutableListOf<String>()
                    if (someBodyExpr is Expr.BlockExpr) {
                        val localSigs = linkedMapOf<String, Int>()
                        val stmts = someBodyExpr.block.stmts
                        for ((idx, s) in stmts.withIndex()) {
                            val rendered = renderStmt(s, tryIndent, selfTypeName, isTailReturn = false, isLastExecutableStmt = idx == stmts.lastIndex, localSignatures = localSigs)
                            if (rendered.isNotBlank()) innerLines += rendered
                        }
                    } else {
                        innerLines += "$tryIndent${renderExpr(someBodyExpr, tryIndent, selfTypeName)}"
                    }
                    val tryBody =
                        if (innerLines.isEmpty()) {
                            "{}"
                        } else {
                            "{\n${innerLines.joinToString("\n")}\n$branchIndent}"
                        }
                    buildString {
                        append("{\n")
                        append(branchIndent)
                            .append("var ")
                            .append(vKt)
                            .append(" = ")
                            .append(if (isVecRecv) "$recvAtom.get($idxSlot)" else "$recvAtom[$idxSlot]")
                            .append('\n')
                        append(branchIndent).append("try ").append(tryBody).append(" finally {\n")
                        append(tryIndent)
                            .append(if (isVecRecv) "$recvAtom.set($idxSlot, $vKt)" else "$recvAtom[$idxSlot] = $vKt")
                            .append('\n')
                        append(branchIndent).append("}\n")
                        append(ifIndent).append("}")
                    }
                } finally {
                    currentTypedLocals = prevTyped
                }
            }
        }

    val noneIsEmpty =
        noneBodyExpr == null ||
            (noneBodyExpr is Expr.BlockExpr && noneBodyExpr.block.stmts.isEmpty()) ||
            (unwrapParenOrGroupExpr(noneBodyExpr) is Expr.Tuple && (unwrapParenOrGroupExpr(noneBodyExpr) as Expr.Tuple).elems.isEmpty())
    val elseSuffix =
        if (noneIsEmpty) {
            ""
        } else {
            val elseBlock =
                withComprehensionTypedScope {
                    renderResultBranchBlock(noneBodyExpr, emptyList(), ifIndent, selfTypeName)
                }
            " else $elseBlock"
        }

    val isNativeSliceRecv = !headerContext.rawAbiMode && recvHead in setOf("SliceMut", "RustArray")
    val isCounted = headerContext.rawAbiMode || countedByKotlin(normalizedIdx) != null || !isPointerSized(idxExpr, selfTypeName)
    val boundsCheck =
        when {
            isVecRecv -> if (headerContext.rawAbiMode) "$idxSlot in 0 until $recvAtom.len()" else "$idxSlot < $recvAtom.len()"
            isNativeSliceRecv -> if (isCounted) "$idxSlot in 0 until $recvAtom.len.toInt()" else "$idxSlot < $recvAtom.len"
            isCounted -> "$idxSlot in $recvAtom.indices"
            else -> "$idxSlot < $recvAtom.size.toUsize()"
        }
    val ifText = "if ($boundsCheck) $thenBlockText$elseSuffix"
    return when {
        !hoistIdx -> ifText
        isDirectStmt -> "val $idxSlot = $normalizedIdx\n$indent$ifText"
        else -> "run {\n${ifIndent}val $idxSlot = $normalizedIdx\n$ifIndent$ifText\n$indent}"
    }
}

internal fun KotlinJ2KEmitter.renderResultBranchBlock(
    bodyExpr: Expr,
    bindings: List<String>,
    indent: String,
    selfTypeName: String?,
): String {
    val blockLines = mutableListOf<String>()
    blockLines.addAll(bindings)
    if (bodyExpr is Expr.BlockExpr) {
        val localSigs = linkedMapOf<String, Int>()
        val stmts = bodyExpr.block.stmts
        for ((idx, s) in stmts.withIndex()) {
            val r = renderStmt(s, "$indent    ", selfTypeName, isTailReturn = false, isLastExecutableStmt = idx == stmts.lastIndex, localSignatures = localSigs)
            if (r.isNotBlank()) blockLines += r
        }
        val lastStmtExpr = (bodyExpr.block.stmts.lastOrNull() as? Stmt.ExprStmt)?.expr?.let(::unwrapParenOrGroupExpr)
        if (lastStmtExpr is Expr.Loop && !loopHasAnyOwnBreak(lastStmtExpr.body)) {
            blockLines += "$indent    error(\"unreachable\")"
        }
    } else {
        blockLines += "$indent    ${renderExpr(bodyExpr, "$indent    ", selfTypeName)}"
    }
    return if (blockLines.isEmpty()) "{}" else "{\n${blockLines.joinToString("\n")}\n$indent}"
}

private fun loopHasAnyOwnBreak(block: Block): Boolean {
    var hasBreak = false
    val visitor =
        object : ScopedBlockAstVisitor(skipNestedClosures = true) {
            override fun visitExprLoop(e: Expr.Loop) {}

            override fun visitExprWhile(e: Expr.While) {}

            override fun visitExprForLoop(e: Expr.ForLoop) {}

            override fun visitExprBreak(e: Expr.Break) {
                hasBreak = true
            }
        }
    visitor.visitBlock(block)
    return hasBreak
}

internal fun KotlinJ2KEmitter.expandOrArmsWithBindings(arms: List<Arm>): List<Arm> =
    arms.flatMap { arm ->
        val guardWrapper = arm.pat as? Pat.Guard
        val unwrapped = unwrapTransparentPat(guardWrapper?.pat ?: arm.pat)
        if (unwrapped is Pat.Or && armReferencesSubject(unwrapped)) {
            unwrapped.cases.toList().map { subCase ->
                val rebuiltPat =
                    if (guardWrapper != null) {
                        Pat.Guard(
                            attrs = guardWrapper.attrs,
                            pat = subCase,
                            ifToken = guardWrapper.ifToken,
                            guard = guardWrapper.guard,
                        )
                    } else {
                        subCase
                    }
                Arm(
                    attrs = arm.attrs,
                    pat = rebuiltPat,
                    fatArrowToken = arm.fatArrowToken,
                    body = arm.body,
                    comma = arm.comma,
                )
            }
        } else {
            listOf(arm)
        }
    }

internal fun KotlinJ2KEmitter.isOptionSomeTupleStructPat(pat: Pat.TupleStruct): Boolean {
    if ("Some" in inspector.declaredTypeNames || hasDeclaredOptionEnum()) return false
    return MatchPatternTraversal.isStdlibOptionVariantPath(pat.path, "Some")
}

internal fun KotlinJ2KEmitter.isPlainIrrefutableSomePat(pat: Pat): Boolean {
    val u = unwrapTransparentPat(pat)
    if (u !is Pat.TupleStruct || !isOptionSomeTupleStructPat(u)) return false
    val sub = u.elems.toList().firstOrNull() ?: return true
    val struct = unwrapTransparentPat(sub) as? Pat.Struct
    val isStruct = struct?.path?.singleSegment()?.let { isPlainStructPattern(struct, rustTypeIdentToKotlin(it.cleanIdent())) } == true
    return (isStruct || !isDiscriminatingSubpattern(sub)) && !patRequiresBooleanCondition(sub)
}

internal fun KotlinJ2KEmitter.isOptionNonePat(pat: Pat): Boolean {
    if (inspector.hasLocalNoneVariant) return false
    return when (val u = unwrapTransparentPat(pat)) {
        is Pat.Path -> MatchPatternTraversal.isStdlibOptionVariantPath(u.path, "None")
        is Pat.Ident -> u.subpat == null && u.ident.toString() == "None"
        else -> false
    }
}

internal fun KotlinJ2KEmitter.deduplicateComplementaryCfgArms(arms: List<Arm>): List<Arm> {
    val activeArms = arms.filterNot { isDocOnlyCfgAttribute(it.attrs) }
    if (activeArms.size < 2) return activeArms
    val seenCfgByPatAndPred = linkedMapOf<Pair<String, String>, Pair<Boolean, Int>>()
    val result = ArrayList<Arm>(activeArms.size)
    val predicates = PatternPredicateInspector(this)
    for (arm in activeArms) {
        if (armGuardExpr(arm) == null) {
            val cfgSig = extractArmCfgSignature(arm.attrs)
            val patKey = predicates.irrefutableConstructorKey(armPattern(arm))
            if (cfgSig != null && patKey != null) {
                val key = patKey to cfgSig.first
                val prev = seenCfgByPatAndPred[key]
                if (prev != null && prev.first != cfgSig.second) {
                    if (!cfgSig.second) {
                        result[prev.second] = arm
                        seenCfgByPatAndPred[key] = cfgSig.second to prev.second
                    }
                    continue
                }
                seenCfgByPatAndPred[key] = cfgSig.second to result.size
            }
        }
        result += arm
    }
    return result
}

internal fun KotlinJ2KEmitter.extractArmCfgSignature(attrs: List<Attribute>): Pair<String, Boolean>? =
    extractCfgComplementSignature(attrs)

internal fun KotlinJ2KEmitter.joinPathIdents(path: Path): String =
    path.segments.toList().joinToString("::") { it.ident.toString() }

internal fun KotlinJ2KEmitter.armIrrefutableConstructorKey(pat: Pat): String? =
    PatternPredicateInspector(this).irrefutableConstructorKey(pat)

internal fun KotlinJ2KEmitter.renderBooleanExprMatch(
    expr: Expr.Match,
    subject: String,
    isSimpleSubject: Boolean,
    indent: String,
    selfTypeName: String?,
    forceTaggedOptionScrutinee: Boolean = false,
): String {
    val isDiscardedMatchStmt = currentDirectStmtExpr === expr && currentDirectTailReturnExpr !== expr
    val arms = expandOrArmsWithBindings(deduplicateComplementaryCfgArms(expr.arms))
    val wrapInRun = !isSimpleSubject
    return withMatchScrutineeScope(expr.expr, subject, bindFreshSubject = wrapInRun, selfTypeName = selfTypeName) { subjectVar ->
        if (forceTaggedOptionScrutinee && currentTypedLocals[subjectVar] == null) {
            currentTypedLocals = currentTypedLocals + (subjectVar to "${sourceOptionName()}<Any?>")
        }
        val whenIndent = if (wrapInRun) "$indent    " else indent
        val armIndent = "$whenIndent    "

        val sb = StringBuilder()
        if (wrapInRun) {
            sb.append("run {\n")
            sb.append(whenIndent).append("val ").append(subjectVar)
            sb.append(" = ").append(subject).append('\n')
            sb.append(whenIndent).append("when {\n")
        } else {
            sb.append("when {\n")
        }

        val scrutineeNumericKind = inferScrutineeNumericKind(expr.expr, selfTypeName)
        var hasElseArm = false
        var seenCatchAllNotNull = false
        var seenNull = false
        for ((idx, arm) in arms.withIndex()) {
            val armResult =
                renderBooleanMatchArm(
                    arm = arm,
                    subjectText = subjectVar,
                    indent = armIndent,
                    selfTypeName = selfTypeName,
                    isLastArm = idx == arms.lastIndex,
                    scrutineeNumericKind = scrutineeNumericKind,
                    seenCatchAllNotNull = seenCatchAllNotNull,
                    seenNull = seenNull,
                    discardPureArmBody = isDiscardedMatchStmt,
                )
            seenNull = seenNull || armResult.isNull
            if (armResult.isElse) {
                hasElseArm = true
            }
            if (armResult.isCatchAllNotNull) {
                seenCatchAllNotNull = true
            }
            sb.append(armResult.text).append('\n')
        }
        if (!hasElseArm) {
            sb.append(armIndent).append("else -> error(\"unreachable\")\n")
        }
        sb.append(whenIndent).append("}")
        if (wrapInRun) {
            sb.append('\n').append(indent).append("}")
        }
        sb.toString()
    }
}

internal fun KotlinJ2KEmitter.armReferencesSubject(pat: Pat): Boolean =
    PatternPredicateInspector(this).referencesSubject(pat)

internal fun isStarProjectedOrPlainCheckType(typeTarget: String): Boolean =
    typeTarget.asKotlinRenderedType()?.takeIf { !it.isNullable }?.isStarProjectedOrPlain() ?: false

private fun hasTopLevelCommaOutsideGenerics(text: String): Boolean =
    KotlinTokenWalker.findTopLevelCommaIndex(text, trackParens = true) >= 0

internal fun KotlinJ2KEmitter.lookupEnumVariantTypeArity(variantType: String): Int {
    if ('<' in variantType) return 0
    inspector.enumTypeParamsByVariant[variantType]?.let { return it.size }
    val simple = variantType.substringAfterLast('.')
    if ('.' in variantType) {
        val parts = variantType.split('.')
        val enumSimple = parts[parts.size - 2]
        val lastTwo = "$enumSimple.$simple"
        if (parts.size >= 3) {
            val explicitPkg = parts.dropLast(2).joinToString(".")
            val ns = currentNamespacePrefix()
            val explicitSub =
                when {
                    ns != null && explicitPkg == ns -> ""
                    ns != null && explicitPkg.startsWith("$ns.") -> explicitPkg.removePrefix("$ns.")
                    else -> explicitPkg
                }
            if (explicitSub.isNotEmpty()) {
                headerContext.crateEnumVariantTypeArity["$explicitSub.$lastTwo"]?.takeIf { it >= 0 }?.let { return it }
            }
            headerContext.externalEnumVariantTypeArity["$explicitPkg.$lastTwo"]?.takeIf { it >= 0 }?.let { return it }
        }
        inspector.enumTypeParamsByVariant[lastTwo]?.let { return it.size }
        importedSimpleNameToPkg[enumSimple]?.let { pkg ->
            val ns = currentNamespacePrefix()
            val sub = if (ns != null && pkg.startsWith("$ns.")) pkg.removePrefix("$ns.") else pkg.substringAfterLast('.')
            if (sub.isNotEmpty()) {
                headerContext.crateEnumVariantTypeArity["$sub.$lastTwo"]?.let { return it }
            }
        }
        headerContext.crateEnumVariantTypeArity[lastTwo]?.takeIf { it >= 0 }?.let { return it }
        for (scoped in scopedAbiKeysForRenderedType(lastTwo)) {
            headerContext.crateEnumVariantTypeArity[scoped]?.takeIf { it >= 0 }?.let { return it }
        }
        headerContext.externalEnumVariantTypeArity[lastTwo]?.takeIf { it >= 0 }?.let { return it }
        if (lastTwo == "Bound.Unbounded") return 1
        if (enumSimple in inspector.enumTypeNames) {
            return inspector.enumTypeParamsByVariant[lastTwo]?.size ?: 0
        }
        return 0
    }
    inspector.enumTypeParamsByVariant[simple]?.let { return it.size }
    headerContext.crateEnumVariantTypeArity[simple]?.takeIf { it >= 0 }?.let { return it }
    headerContext.externalEnumVariantTypeArity[simple]?.takeIf { it > 0 }?.let { return it }
    return 0
}

internal fun KotlinJ2KEmitter.isGenericUnitEnumVariant(variantType: String): Boolean {
    val parsed = variantType.asKotlinRenderedType() ?: return false
    if (parsed.hasTypeArgs) return isGenericUnitEnumVariant(parsed.headPath)
    if (lookupEnumVariantTypeArity(variantType) <= 0) return false
    if ('.' in variantType) {
        val parts = variantType.split('.')
        if (parts.size < 2) return false
        val lastTwo = "${parts[parts.size - 2]}.${parts.last()}"
        return lastTwo in inspector.genericUnitEnumVariants ||
            lastTwo in headerContext.crateUnitEnumVariants ||
            lastTwo in headerContext.externalUnitEnumVariants ||
            lastTwo == "Bound.Unbounded" ||
            scopedAbiKeysForRenderedType(lastTwo).any { it in headerContext.crateUnitEnumVariants }
    }
    if (variantType in activeTypeParamNames) return false
    return variantType in inspector.genericUnitEnumVariants ||
        (variantType in headerContext.crateUnitEnumVariants && (headerContext.crateEnumVariantTypeArity[variantType] ?: 0) > 0) ||
        (variantType in headerContext.externalUnitEnumVariants && (headerContext.externalEnumVariantTypeArity[variantType] ?: 0) > 0)
}

internal fun KotlinJ2KEmitter.starProjectedVariantIsType(variantType: String): String {
    val parsed = variantType.asKotlinRenderedType() ?: return variantType
    if (parsed.hasTypeArgs) return variantType
    val head = parsed.headPath
    if (head in setOf("Cow.Borrowed", "Cow.Owned", "Result.Ok", "Result.Err", "RustResult.Ok", "RustResult.Err", "ControlFlow.Continue", "ControlFlow.Break")) {
        return "$head<*, *>"
    }
    if ('.' in head) {
        val lastTwo = head.split('.').takeLast(2).joinToString(".")
        val arity =
            headerContext.crateEnumVariantTypeArity[lastTwo]
                ?: headerContext.externalEnumVariantTypeArity[lastTwo]
                ?: run {
                    val ownerName = head.substringBeforeLast('.').substringAfterLast('.')
                    file.items
                        .filterIsInstance<Item.Enum>()
                        .firstOrNull { rustTypeIdentToKotlin(it.ident.toString()) == ownerName }
                        ?.generics
                        ?.kotlinTypeParamNames()
                        ?.size
                }
                ?: 0
        if (arity >= 2) {
            return "$head<${List(arity) { "*" }.joinToString(", ")}>"
        }
    }
    return head
}

internal fun KotlinJ2KEmitter.parameterizedVariantCastType(
    variantType: String,
    subjectText: String? = null,
    selfTypeName: String? = null,
): String {
    val parsed = variantType.asKotlinRenderedType() ?: return variantType
    if (parsed.hasTypeArgs) return variantType
    val tps =
        inspector.enumTypeParamsByVariant[variantType]
            ?: if ('.' in variantType) {
                val parts = variantType.split('.')
                inspector.enumTypeParamsByVariant["${parts[parts.size - 2]}.${parts.last()}"]
            } else {
                inspector.enumTypeParamsByVariant[parsed.simpleName]
            }
    val effectiveArity =
        if (!tps.isNullOrEmpty()) {
            tps.size
        } else {
            lookupEnumVariantTypeArity(variantType)
        }
    if (effectiveArity > 0) {
        var resolvedScrutinee =
            subjectText
                ?.let { resolveScrutineeRenderedType(it, selfTypeName, fallbackToSelf = (it == "this")) }
                ?.removeSuffix("?")
                ?.trim()
        if (resolvedScrutinee != null) {
            val visited = hashSetOf<String>()
            var steps = 0
            while (steps++ < 6) {
                val curParsed = resolvedScrutinee?.asKotlinRenderedType() ?: break
                if (curParsed.typeArgs.size == effectiveArity && curParsed.typeArgs.none { arg -> arg == "*" }) break
                val key = curParsed.simpleName
                if (!visited.add(key)) break
                val targetSyn = inspector.typeAliasTargets[key] ?: break
                resolvedScrutinee = renderType(targetSyn, selfTypeName).removeSuffix("?").trim()
            }
        }
        val scrutineeParsed = resolvedScrutinee?.asKotlinRenderedType()
        if (scrutineeParsed != null &&
            scrutineeParsed.typeArgs.size == effectiveArity &&
            scrutineeParsed.typeArgs.none { it == "*" } &&
            !hasOutOfScopeTypeNames(resolvedScrutinee)
        ) {
            return "${parsed.headPath}<${scrutineeParsed.typeArgs.joinToString(", ")}>"
        }
        if (!tps.isNullOrEmpty()) {
            val args = if (tps.all { it in activeTypeParamNames }) tps else List(tps.size) { "*" }
            return "${parsed.headPath}<${args.joinToString(", ")}>"
        }
        return "${parsed.headPath}<${List(effectiveArity) { "*" }.joinToString(", ")}>"
    }
    return starProjectedVariantIsType(variantType)
}

private fun KotlinJ2KEmitter.preservesConcreteTypeArgsOnSmartCast(
    checkType: String,
    subjectText: String,
    selfTypeName: String?,
): Boolean {
    if ("<*" !in checkType) return true
    val bareVariant = checkType.substringBefore('<').trim()
    val castType = parameterizedVariantCastType(bareVariant, subjectText, selfTypeName)
    return '<' !in castType || "<*" in castType
}

internal fun isPureDiscardedMatchArmBody(body: Expr): Boolean {
    var cur = body
    while (cur is Expr.Paren || cur is Expr.Group) {
        cur = if (cur is Expr.Paren) cur.expr else (cur as Expr.Group).expr
    }
    return (cur is Expr.Path && cur.qself == null) ||
        cur is Expr.Lit ||
        (cur is Expr.Tuple && cur.elems.isEmpty())
}

internal fun KotlinJ2KEmitter.renderSubjectMatchArm(
    arm: Arm,
    patCond: String,
    subjectText: String,
    indent: String,
    selfTypeName: String?,
    wrapBodyBeforeInArm: Boolean,
    mutRefWritebackTarget: String? = null,
    discardPureArmBody: Boolean = false,
): String {
    val triviaPrefix = renderLeadingTriviaForSpan(arm.span(), indent)
    if (discardPureArmBody && isPureDiscardedMatchArmBody(arm.body)) {
        return "$triviaPrefix$indent$patCond -> {}"
    }
    val checkType = patCond.removePrefix("is ").trim()
    val isSingleSmartCast =
        patCond.startsWith("is ") &&
            !hasTopLevelCommaOutsideGenerics(patCond) &&
            isStarProjectedOrPlainCheckType(checkType) &&
            preservesConcreteTypeArgsOnSmartCast(checkType, subjectText, selfTypeName) &&
            (subjectText == "this" || scopeBuilder.isSmartCastableLocalKotlinName(subjectText))
    val usedIdents = collectUsedRawIdentsInExpr(arm.body)
    val needsWriteback = mutRefWritebackTarget != null && matchArmMutatesTupleVariantBinding(arm)
    val trailingLines = mutableListOf<String>()
    val finallyWritebackLines = mutableListOf<String>()
    return withComprehensionTypedScope {
        val bindings =
            extractMatchArmBindings(
                armPattern(arm),
                subjectText,
                "$indent    ",
                selfTypeName,
                bindToScope = true,
                subjectAlreadySmartCast = isSingleSmartCast,
                usedBodyIdents = usedIdents,
                mutRefWritebackTarget = if (needsWriteback) mutRefWritebackTarget else null,
                writebackLinesOut = trailingLines,
                armBody = arm.body,
                finallyWritebackLinesOut = finallyWritebackLines,
            )
        val renderedBody =
            renderMatchArmBody(
                arm.body,
                bindings,
                indent,
                selfTypeName,
                wrapBodyBeforeInArm,
                trailingLines = trailingLines,
                finallyWritebackLines = finallyWritebackLines,
                discardValue = discardPureArmBody,
            )
        "$triviaPrefix$indent$patCond -> $renderedBody"
    }
}

internal data class RenderedBooleanMatchArm(
    val text: String,
    val isElse: Boolean,
    val isCatchAllNotNull: Boolean,
    /** Whether the arm is for null, with no guard: the subject is known not to be null in those after it. */
    val isNull: Boolean,
)

internal fun KotlinJ2KEmitter.renderBooleanMatchArm(
    arm: Arm,
    subjectText: String,
    indent: String,
    selfTypeName: String?,
    isLastArm: Boolean,
    scrutineeNumericKind: NumericKind? = null,
    seenCatchAllNotNull: Boolean = false,
    seenNull: Boolean = false,
    discardPureArmBody: Boolean = false,
): RenderedBooleanMatchArm {
    val triviaPrefix = renderLeadingTriviaForSpan(arm.span(), indent)
    val basePat = armPattern(arm)
    val usedIdents = collectUsedRawIdentsInExpr(arm.body)
    val savedKind = currentExpectedNumericKind
    val savedTailOk = currentTailExpectsUnitResultOk
    val boolEmitter = PatternBooleanConditionEmitter(this, selfTypeName)
    return withComprehensionTypedScope {
        val (patCond, guardText) =
            try {
                currentExpectedNumericKind = scrutineeNumericKind
                currentTailExpectsUnitResultOk = false
                val condPart = boolEmitter.render(basePat, subjectText, indent)
                currentExpectedNumericKind = null
                val guardPart =
                    armGuardExpr(arm)?.let { guardExpr ->
                        boolEmitter.renderGuardWithPatternAccess(basePat, guardExpr, subjectText, indent)
                    }
                condPart to guardPart
            } finally {
                currentExpectedNumericKind = savedKind
                currentTailExpectsUnitResultOk = savedTailOk
            }
        val singleCheckType = patCond.removePrefix("$subjectText is ").substringBefore(" && ").trim()
        val bareVariantForCast = singleCheckType.substringBefore('<').trim()
        val concreteCastType = parameterizedVariantCastType(bareVariantForCast, subjectText, selfTypeName)
        val conditionAlreadyCastsToConcrete =
            patCond.contains("($subjectText as $concreteCastType)") &&
                (subjectText == "this" || scopeBuilder.isSmartCastableLocalKotlinName(subjectText))
        val preserveLastArmSmartCast =
            isLastArm &&
                guardText == null &&
                patCond.startsWith("$subjectText is ") &&
                !patCond.contains(" || ") &&
                armReferencesSubject(basePat)
        val collapseLastArmToElse = isLastArm && guardText == null && !preserveLastArmSmartCast
        val isSingleSmartCast =
            !collapseLastArmToElse &&
                guardText?.contains(" || ") != true &&
                !patCond.contains(" || ") &&
                patCond.startsWith("$subjectText is ") &&
                isStarProjectedOrPlainCheckType(singleCheckType) &&
                (preservesConcreteTypeArgsOnSmartCast(singleCheckType, subjectText, selfTypeName) || conditionAlreadyCastsToConcrete) &&
                ((guardText == null && !patCond.contains(" && ")) || subjectText == "this" || scopeBuilder.isSmartCastableLocalKotlinName(subjectText))
        val finallyWritebackLines = mutableListOf<String>()
        val bindings =
            extractMatchArmBindings(
                basePat,
                subjectText,
                "$indent    ",
                selfTypeName,
                bindToScope = true,
                subjectAlreadySmartCast = isSingleSmartCast,
                usedBodyIdents = usedIdents,
                armBody = arm.body,
                checkedBooleanCond = if (collapseLastArmToElse) null else patCond,
                finallyWritebackLinesOut = finallyWritebackLines,
            )
        val renderedBody =
            if (discardPureArmBody && isPureDiscardedMatchArmBody(arm.body)) {
                "{}"
            } else {
                renderMatchArmBody(
                    arm.body,
                    bindings,
                    indent,
                    selfTypeName,
                    wrapBodyBeforeInArm = false,
                    finallyWritebackLines = finallyWritebackLines,
                    discardValue = discardPureArmBody,
                )
            }

        val fullCond =
            when {
                collapseLastArmToElse -> "else"
                patCond == "true" && guardText == null -> "true"
                patCond == "true" && guardText != null -> guardText
                seenCatchAllNotNull && patCond == "$subjectText == null" && guardText != null -> guardText
                guardText == null -> patCond
                else -> {
                    val lhs = if (patCond.contains(" || ")) "($patCond)" else patCond
                    val rhs = if (guardText.contains(" || ")) "($guardText)" else guardText
                    "$lhs && $rhs"
                }
            }

        RenderedBooleanMatchArm(
            text = "$triviaPrefix$indent${if (seenNull) fullCond.removePrefix("$subjectText != null && ") else fullCond} -> $renderedBody",
            isElse = fullCond == "else",
            isCatchAllNotNull = guardText == null && patCond == "$subjectText != null",
            isNull = guardText == null && patCond == "$subjectText == null",
        )
    }
}

internal fun KotlinJ2KEmitter.renderMatchArmBody(
    bodyExpr: Expr,
    bindings: List<String>,
    indent: String,
    selfTypeName: String?,
    wrapBodyBeforeInArm: Boolean,
    trailingLines: List<String> = emptyList(),
    finallyWritebackLines: List<String> = emptyList(),
    discardValue: Boolean = false,
): String {
    if (bindings.isNotEmpty() || trailingLines.isNotEmpty() || finallyWritebackLines.isNotEmpty()) {
        val savedTailOk = currentTailExpectsUnitResultOk
        val blockLines = mutableListOf<String>()
        blockLines.addAll(bindings)
        val bodyLines = mutableListOf<String>()
        val bodyIndent = if (finallyWritebackLines.isNotEmpty()) "$indent        " else "$indent    "
        var endsInJump = false
        if (bodyExpr is Expr.BlockExpr) {
            val localSigs = linkedMapOf<String, Int>()
            val stmts = bodyExpr.block.stmts
            for ((idx, s) in stmts.withIndex()) {
                val isTailStmt = (idx == stmts.lastIndex) && trailingLines.isEmpty()
                val r =
                    try {
                        currentTailExpectsUnitResultOk = isTailStmt && savedTailOk
                        renderStmt(
                            s,
                            bodyIndent,
                            selfTypeName,
                            isTailReturn = false,
                            isLastExecutableStmt = isTailStmt,
                            localSignatures = localSigs,
                            discardValue = discardValue && isTailStmt,
                        )
                    } finally {
                        currentTailExpectsUnitResultOk = savedTailOk
                    }
                if (r.isNotBlank()) bodyLines += r
            }
            val lastStmt = stmts.lastOrNull()
            if (lastStmt is Stmt.ExprStmt &&
                (lastStmt.expr is Expr.Return || lastStmt.expr is Expr.Break || lastStmt.expr is Expr.Continue)
            ) {
                endsInJump = true
            }
        } else {
            val rawLeaf = renderExpr(bodyExpr, bodyIndent, selfTypeName)
            val renderedLeaf =
                if (savedTailOk && trailingLines.isEmpty()) {
                    coerceTailFmtUnitToResultOk(bodyExpr, rawLeaf, selfTypeName, bodyIndent)
                } else {
                    rawLeaf
                }
            bodyLines += "$bodyIndent$renderedLeaf"
            if (bodyExpr is Expr.Return || bodyExpr is Expr.Break || bodyExpr is Expr.Continue) {
                endsInJump = true
            }
        }
        if (finallyWritebackLines.isNotEmpty()) {
            blockLines += "$indent    try {"
            blockLines.addAll(bodyLines)
            blockLines += "$indent    } finally {"
            for (wb in finallyWritebackLines) {
                blockLines += "$indent        $wb"
            }
            blockLines += "$indent    }"
        } else {
            blockLines.addAll(bodyLines)
        }
        if (!endsInJump) {
            blockLines.addAll(trailingLines)
        }
        if ((headerContext.isBatchCrateOutput || headerContext.testClassName != null) && finallyWritebackLines.isEmpty()) {
            sanitizeBatchBlockLocals(blockLines)
        }
        return "{\n${blockLines.joinToString("\n")}\n$indent}"
    }
    if (bodyExpr is Expr.BlockExpr) {
        return renderBlock(bodyExpr.block, indent, selfTypeName, discardLastStmtValue = discardValue)
    }
    val prevDirectStmtExpr = currentDirectStmtExpr
    if (discardValue) currentDirectStmtExpr = unwrapDiscardedStmtTarget(bodyExpr)
    val rawRendered =
        try {
            renderExpr(bodyExpr, indent, selfTypeName)
        } finally {
            currentDirectStmtExpr = prevDirectStmtExpr
        }
    val isJumpExpr = bodyExpr is Expr.Return || bodyExpr is Expr.Break || bodyExpr is Expr.Continue
    val rendered =
        if (currentTailExpectsUnitResultOk && !isJumpExpr) {
            coerceTailFmtUnitToResultOk(bodyExpr, rawRendered, selfTypeName, indent)
        } else {
            rawRendered
        }
    if (!wrapBodyBeforeInArm && !isJumpExpr) {
        return rendered
    }
    return "{\n$indent    $rendered\n$indent}"
}

internal fun KotlinJ2KEmitter.isPlainStructPattern(pat: Pat.Struct, variantType: String): Boolean {
    if (variantType in inspector.structFieldNamesByType) return true
    val segs = pat.path.segments.toList()
    if (segs.size != 1 || '.' in variantType) return false
    val rawSeg = segs[0].ident.toString().removePrefix("r#")
    val importedPath = scopeBuilder.resolveModuleBinding(rawSeg)?.importedPath
    if (importedPath != null) {
        val parentPkg = importedPath.substringBeforeLast('.', missingDelimiterValue = "")
        val importedOwner = parentPkg.substringAfterLast('.')
        if (importedOwner.isNotEmpty()) {
            return !importedOwner.first().isUpperCase()
        }
    }
    if (inspector.hasImportedEnumGlob) return false
    return variantType !in inspector.enumVariantSimpleNames &&
        variantType !in inspector.importedEnumVariantSimpleNames
}

private fun KotlinJ2KEmitter.plainTupleStructPatternArity(variantType: String): Int? {
    inspector.tupleStructArityByType[variantType]?.let { return it }
    if (variantType in inspector.enumVariantFieldTypes ||
        variantType in headerContext.crateEnumVariantTupleFieldTypes ||
        variantType in headerContext.externalEnumVariantTypeArity
    ) {
        return null
    }
    val fields = headerContext.crateStructFieldTypes
    for (key in scopedAbiKeysForRenderedType(variantType)) {
        if ("$key.value" in fields && "$key.field0" !in fields) return 1
        if ("$key.field0" in fields && "$key.field1" in fields) {
            var arity = 2
            while ("$key.field$arity" in fields) arity++
            return arity
        }
    }
    return headerContext.externalCrateTupleStructArity[variantType]
}

internal fun KotlinJ2KEmitter.patRequiresBooleanCondition(pat: Pat): Boolean =
    PatternPredicateInspector(this).requiresBooleanCondition(pat)

internal fun KotlinJ2KEmitter.isDiscriminatingSubpattern(pat: Pat): Boolean =
    PatternPredicateInspector(this).isDiscriminatingSubpattern(pat)

internal fun KotlinJ2KEmitter.renderPatternBooleanCondition(
    pat: Pat,
    subjectExpr: String,
    indent: String,
    selfTypeName: String?,
    allowSmartCast: Boolean = true,
): String =
    PatternBooleanConditionEmitter(this, selfTypeName).render(pat, subjectExpr, indent, allowSmartCast)

internal fun KotlinJ2KEmitter.combineAndConditions(parts: List<String>): String {
    val active = parts.filter { it.isNotEmpty() && it != "true" }
    if (active.isEmpty()) return "true"
    if (active.size == 1) return active[0]
    return active.joinToString(" && ") { if (it.contains(" || ")) "($it)" else it }
}

internal fun KotlinJ2KEmitter.isSmartCastableMatchSubject(subjectText: String): Boolean {
    if (subjectText.isEmpty()) return false
    if (subjectText == "this") return false
    if (subjectText.all { it.isLetterOrDigit() || it == '_' }) {
        return scopeBuilder.isSmartCastableLocalKotlinName(subjectText) ||
            subjectText.startsWith("matchVal") ||
            subjectText.startsWith("okValueVal") ||
            subjectText.startsWith("errValueVal") ||
            subjectText.startsWith("someVal")
    }
    val dotIdx = subjectText.lastIndexOf('.')
    if (dotIdx > 0) {
        val base = subjectText.substring(0, dotIdx)
        val prop = subjectText.substring(dotIdx + 1)
        if (prop in setOf("first", "second", "third")) {
            return isSmartCastableMatchSubject(base)
        }
    }
    return false
}

internal fun KotlinJ2KEmitter.extractMatchArmBindings(
    pat: Pat,
    subjectText: String,
    indent: String,
    selfTypeName: String?,
    bindToScope: Boolean = false,
    subjectAlreadySmartCast: Boolean = false,
    usedBodyIdents: Set<String>? = null,
    mutRefWritebackTarget: String? = null,
    writebackLinesOut: MutableList<String>? = null,
    armBody: Expr? = null,
    checkedBooleanCond: String? = null,
    finallyWritebackLinesOut: MutableList<String>? = null,
): List<String> =
    MatchArmBindingExtractor(
        emitter = this,
        selfTypeName = selfTypeName,
        bindToScope = bindToScope,
        usedBodyIdents = usedBodyIdents,
        armBody = armBody,
        checkedBooleanCond = checkedBooleanCond,
        finallyWritebackLinesOut = finallyWritebackLinesOut,
    ).extract(
        pat = pat,
        subjectText = subjectText,
        indent = indent,
        subjectAlreadySmartCast = subjectAlreadySmartCast,
        mutRefWritebackTarget = mutRefWritebackTarget,
        writebackLinesOut = writebackLinesOut,
    )

internal fun KotlinJ2KEmitter.tupleIndexExpr(subjectText: String, idx: Int, arity: Int): String =
    when {
        arity <= 3 && idx == 0 -> "$subjectText.first"
        arity <= 3 && idx == 1 -> "$subjectText.second"
        arity == 3 && idx == 2 -> "$subjectText.third"
        else -> "$subjectText[$idx]"
    }

internal fun KotlinJ2KEmitter.resolveScrutineeRenderedType(
    subjectText: String,
    selfTypeName: String?,
    fallbackToSelf: Boolean = true,
): String? {
    currentTypedLocals[subjectText]?.let { return it }
    if (subjectText.endsWith("]") && !subjectText.startsWith("(")) {
        val bracketIdx = subjectText.lastIndexOf('[')
        if (bracketIdx > 0) {
            val baseName = subjectText.substring(0, bracketIdx).trim()
            val baseType = resolveScrutineeRenderedType(baseName, selfTypeName, fallbackToSelf = false)
            if (baseType != null) {
                extractIndexedElementRenderedType(baseType, selfTypeName)?.let { return it }
            }
        }
    }
    val dotIdx = subjectText.lastIndexOf('.')
    if (dotIdx > 0) {
        val baseName = subjectText.substring(0, dotIdx)
        val memberName = subjectText.substring(dotIdx + 1)
        if (memberName == "okValue()" || memberName == "errValue()") {
            val baseType = resolveScrutineeRenderedType(baseName, selfTypeName, fallbackToSelf = false)
            val resArgs = resolveEnclosingResultTypeArguments(baseType)
            if (resArgs != null) {
                val payload = if (memberName == "okValue()") resArgs.first else resArgs.second
                if (payload.isNotEmpty() && payload != "*") return payload
            }
        }
        if (memberName == "value" || memberName == "unwrap()") {
            val unwrappedBase =
                if (baseName.startsWith("(") && baseName.endsWith(")") && " as " in baseName) {
                    baseName.removePrefix("(").substringBefore(" as ").trim()
                } else {
                    baseName
                }
            val baseType = resolveScrutineeRenderedType(unwrappedBase, selfTypeName, fallbackToSelf = false)
            taggedOptionPayloadType(baseType)?.let { return it }
        }
        if (memberName == "okValue()" || memberName == "errValue()") {
            val baseType = resolveScrutineeRenderedType(baseName, selfTypeName, fallbackToSelf = false)
            val resArgs = rustResultTypeArguments(baseType)
            if (resArgs != null) {
                return if (memberName == "okValue()") resArgs.first else resArgs.second
            }
        }
        val compIdx =
            when (memberName) {
                "first" -> 0
                "second" -> 1
                "third" -> 2
                else -> -1
            }
        val ownerType = resolveScrutineeRenderedType(baseName.removeSuffix("!!"), selfTypeName, fallbackToSelf = false)
        if (ownerType != null) {
            if (compIdx >= 0) {
                val tupleType = ownerType.asKotlinRenderedType()
                if (tupleType != null && tupleType.headPath in setOf("Pair", "kotlin.Pair", "Triple", "kotlin.Triple")) {
                    tupleType.typeArgs.getOrNull(compIdx)?.let { return it }
                }
            }
            resolveDeclaredOrCrateStructFieldType(ownerType.headKotlinTypePath(), memberName, selfTypeName)?.let { return it }
        }
    }
    if (subjectText == "this") {
        return currentTypedLocals["this"] ?: selfTypeName
    }
    return if (fallbackToSelf) selfTypeName else null
}

internal fun KotlinJ2KEmitter.enumOwnerContainsVariant(
    ownerEnumKt: String,
    variantKt: String,
): Boolean =
    inspector.enumVariantsByOwner[ownerEnumKt]?.contains(variantKt) == true ||
        "$ownerEnumKt.$variantKt" in inspector.enumVariantFieldTypes ||
        "$ownerEnumKt.$variantKt" in headerContext.crateEnumVariantTypeArity ||
        scopedAbiKeysForRenderedType(ownerEnumKt).any { "$it.$variantKt" in headerContext.crateEnumVariantTypeArity } ||
        "$ownerEnumKt.$variantKt" in headerContext.externalEnumVariantTypeArity

internal fun KotlinJ2KEmitter.findActiveBlockEnumGlobOwner(variantKt: String): String? =
    activeBlockEnumGlobOwners.asReversed().firstOrNull { owner ->
        enumOwnerContainsVariant(owner, variantKt)
    }

internal fun KotlinJ2KEmitter.isKnownScreamingSnakeEnumVariant(rawIdent: String): Boolean {
    val clean = rawIdent.removePrefix("r#").trim()
    if (clean.isEmpty() || clean in inspector.declaredConstNames) return false
    val varKt = rustTypeIdentToKotlin(clean)
    if (varKt in inspector.enumVariantSimpleNames || varKt in inspector.importedEnumVariantSimpleNames) return true
    if (activeBlockEnumGlobOwners.isNotEmpty() && findActiveBlockEnumGlobOwner(varKt) != null) return true
    return false
}

internal fun KotlinJ2KEmitter.qualifyShadowedPatternVariantType(
    variantType: String,
    subjectText: String,
    selfTypeName: String?,
): String {
    if ('.' in variantType) return variantType
    if (activeBlockEnumGlobOwners.isNotEmpty()) {
        findActiveBlockEnumGlobOwner(variantType)?.let { blockOwner ->
            return "$blockOwner.$variantType"
        }
    }
    val scrutineeBase =
        resolveScrutineeRenderedType(subjectText, selfTypeName)
            ?.simpleKotlinTypeName()
            ?.takeIf { it.isNotEmpty() && it !in activeTypeParamNames }
    if (variantType in activeTypeParamNames) {
        val ownerEnum =
            scrutineeBase?.takeIf {
                "$it.$variantType" in inspector.enumVariantFieldTypes || variantType in inspector.enumVariantSimpleNames
            }
                ?: inspector.enumVariantFieldTypes.keys
                    .firstOrNull { it.endsWith(".$variantType") && '.' in it }
                    ?.substringBeforeLast('.')
        return if (ownerEnum != null) "$ownerEnum.$variantType" else variantType
    }
    val shouldQualifyOwner =
        scrutineeBase != null &&
            (
                scrutineeBase !in inspector.enumTypeNames ||
                    inTopLevelExtensionImpl ||
                    scrutineeBase != selfTypeName?.headKotlinTypePath() ||
                    variantType in inspector.declaredTypeNames ||
                    variantType in importedSimpleNameToPkg
            )
    if (shouldQualifyOwner && enumOwnerContainsVariant(scrutineeBase, variantType)) {
        val resolvedOwner =
            if (scrutineeBase in inspector.declaredTypeNames ||
                scrutineeBase in inspector.enumTypeNames ||
                scrutineeBase in importedSimpleNameToPkg
            ) {
                scrutineeBase
            } else {
                val sub = resolveBestSubpackageForSymbol(scrutineeBase)
                val ns = currentNamespacePrefix()
                val pkg =
                    if (sub != null && ns != null) {
                        if (sub.isEmpty()) ns else "$ns.$sub"
                    } else {
                        headerContext.externalCrateSymbolPackages.values
                            .firstNotNullOfOrNull { it[scrutineeBase]?.firstOrNull() }
                    }
                if (pkg != null) bindOrQualifyResolvedCrossSymbol("$pkg.$scrutineeBase") else scrutineeBase
            }
        return "$resolvedOwner.$variantType"
    }
    if ((variantType in importedSimpleNameToPkg || variantType in inspector.declaredTypeNames) &&
        inspector.importedEnumGlobOwners.isNotEmpty()
    ) {
        val globOwner = inspector.importedEnumGlobOwners.firstOrNull { enumOwnerContainsVariant(it, variantType) }
        if (globOwner != null) {
            val resolvedOwner =
                if (globOwner in inspector.declaredTypeNames ||
                    globOwner in inspector.enumTypeNames ||
                    globOwner in importedSimpleNameToPkg
                ) {
                    globOwner
                } else {
                    val sub = resolveBestSubpackageForSymbol(globOwner)
                    val ns = currentNamespacePrefix()
                    val pkg =
                        if (sub != null && ns != null) {
                            if (sub.isEmpty()) ns else "$ns.$sub"
                        } else {
                            headerContext.externalCrateSymbolPackages.values
                                .firstNotNullOfOrNull { it[globOwner]?.firstOrNull() }
                        }
                    if (pkg != null) bindOrQualifyResolvedCrossSymbol("$pkg.$globOwner") else globOwner
                }
            return "$resolvedOwner.$variantType"
        }
    }
    return variantType
}

internal fun KotlinJ2KEmitter.taggedOptionIsVariantCheckType(
    variantFq: String,
    subjectText: String,
    selfTypeName: String?,
    subjectExpr: Expr? = null,
): String {
    val scrutineeTy =
        resolveScrutineeRenderedType(subjectText, selfTypeName, fallbackToSelf = false)
            ?: subjectExpr?.let { inferExprRenderedType(it, selfTypeName) }
    val payloadTy = taggedOptionPayloadType(scrutineeTy)
    return if (payloadTy != null && payloadTy != "*" && payloadTy != "out Any?") {
        variantFq
    } else {
        "$variantFq<*>"
    }
}

internal fun KotlinJ2KEmitter.taggedOptionPayloadAccess(
    subjectText: String,
    variantInfo: Pair<String, String>,
    alreadySmartCast: Boolean,
    selfTypeName: String?,
): String {
    val scrutineeTy = resolveScrutineeRenderedType(subjectText, selfTypeName, fallbackToSelf = false)
    val payloadTy = taggedOptionPayloadType(scrutineeTy)
    val subjectAtom =
        if (subjectText.all { it.isLetterOrDigit() || it == '_' || it == '.' }) {
            subjectText
        } else {
            "($subjectText)"
        }
    return when {
        alreadySmartCast &&
            scopeBuilder.isSmartCastableLocalKotlinName(subjectText) &&
            payloadTy != null &&
            payloadTy != "*" &&
            payloadTy != "out Any?" -> "$subjectAtom.${variantInfo.second}"
        payloadTy != null -> "$subjectAtom.unwrap()"
        else -> "($subjectText as ${variantInfo.first}<*>).${variantInfo.second}"
    }
}

private fun stripBalancedOuterParens(text: String): String {
    var cur = text.trim()
    while (cur.startsWith("(") && cur.endsWith(")")) {
        var depth = 0
        var inStr = false
        var inChar = false
        var escaped = false
        var closesAtEnd = true
        for (i in 0 until cur.length - 1) {
            val ch = cur[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (inStr) {
                if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inStr = false
                }
                continue
            }
            if (inChar) {
                if (ch == '\\') {
                    escaped = true
                } else if (ch == '\'') {
                    inChar = false
                }
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '\'' -> inChar = true
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) {
                        closesAtEnd = false
                        break
                    }
                }
            }
        }
        if (!closesAtEnd || depth != 1) break
        cur = cur.substring(1, cur.length - 1).trim()
    }
    return cur
}

internal fun KotlinJ2KEmitter.renderMatchPatternCondition(
    pat: Pat,
    subjectText: String,
    indent: String,
    selfTypeName: String?,
    isLastArm: Boolean,
): String =
    SubjectMatchConditionEmitter(this, selfTypeName).renderSubjectArm(pat, subjectText, indent, isLastArm)
