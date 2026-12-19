package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PathSegment
import io.github.kotlinmania.syn.PathSegmentList
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.QSelf
import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.Visibility
import io.github.kotlinmania.syn.WhereClause
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.token.PathSep

internal val CORE_OPS_BINARY_TRAITS: Set<String>
    get() = activeRules().words("coreOpsBinaryTraits")
private val CORE_OPS_UNARY_OUTPUT_TRAITS: Set<String>
    get() = activeRules().words("coreOpsUnaryOutputTraits")

private val CORE_OPS_ASSIGN_TRAITS_MEMO =
    RegistryMemo { reg -> reg.words("coreOpsBinaryTraits").mapTo(linkedSetOf()) { "${it}Assign" } }

internal val CORE_OPS_ASSIGN_TRAITS: Set<String>
    get() = CORE_OPS_ASSIGN_TRAITS_MEMO.get()

internal val NUMERIC_SUFFIX_BY_KIND: Map<NumericKind, String>
    get() = activeRules().numericKindKeyMap("numericSuffixByKind")

private val BOXED_INT_FROM_SUFFIX_BY_KIND: Map<NumericKind, String>
    get() = activeRules().numericKindKeyMap("boxedIntFromSuffixByKind")

private val ZERO_OR_NULL_POINTER_LITERALS: Set<String>
    get() = activeRules().words("zeroOrNullPointerLiterals")

private val KOTLIN_BUILTIN_VALUE_TYPE_NAMES: Set<String>
    get() = activeRules().words("kotlinBuiltinValueTypeNames")

private val C_POINTER_WIDTH_UNSIGNED_TYPE_NAMES: Set<String>
    get() = activeRules().words("cPointerWidthUnsignedTypeNames")

private val C_POINTER_WIDTH_SIGNED_TYPE_NAMES: Set<String>
    get() = activeRules().words("cPointerWidthSignedTypeNames")

internal fun isDecimalOrHexLiteralDigits(text: String): Boolean {
    if (text.isEmpty()) return false
    if (text.all { it.isDigit() || it == '_' }) return true
    if (text.startsWith("0x") || text.startsWith("0X")) {
        val hex = text.drop(2)
        return hex.isNotEmpty() && hex.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == '_' }
    }
    return false
}

private val DECIMAL_FLOAT_LITERAL_REGEX = Regex("""^(?:\d+\.\d*|\.\d+|\d+)(?:[eE][+-]?\d+)?$""")

private fun isDecimalFloatLiteral(text: String): Boolean {
    if (text.isEmpty()) return false
    val clean = text.replace("_", "")
    if (clean.isEmpty()) return false
    return ('.' in clean || 'e' in clean || 'E' in clean) && DECIMAL_FLOAT_LITERAL_REGEX.matches(clean)
}

/**
 * Lowers Rust `as` cast expressions across `RustAny`, `ConstPtr`/`MutPtr` raw pointers,
 * integer/float/128-bit/char scalar conversions, C-ABI callback pointers, and nullable targets.
 */
internal class CastExpressionLowering(
    private val emitter: KotlinJ2KEmitter,
    private val inner: String,
    private val targetType: String,
    private val sourceExpr: Expr,
    private val selfTypeName: String?,
    private val rawRustTargetName: String? = null,
) {
    private val atomicRecv: String by lazy {
        if (emitter.isAtomicPostfixReceiver(sourceExpr, inner)) inner else "($inner)"
    }
    private val localTy: String? = emitter.currentTypedLocals[inner]
    private val isZeroOrNullLit: Boolean = inner in ZERO_OR_NULL_POINTER_LITERALS

    private fun isBooleanOrBooleanAliasType(ty: String?): Boolean {
        val clean = ty?.removeSuffix("?")?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (clean == "Boolean") return true
        val localTarget = emitter.inspector.typeAliasTargets[clean.simpleKotlinTypeName()]
        if (localTarget != null && emitter.renderType(localTarget, selfTypeName).trim() == "Boolean") {
            return true
        }
        val basePrefix =
            emitter.headerContext.projectNamespace
                ?.takeIf { it.isNotEmpty() }
                ?.let { "$it." }
        val relClean = if (basePrefix != null) clean.removePrefix(basePrefix) else clean
        if (emitter.headerContext.crateTypeAliasDefaults[relClean] == "false" ||
            emitter.headerContext.crateNumericTypeKinds[relClean] == "BOOL"
        ) {
            return true
        }
        return emitter.scopedAbiKeysForRenderedType(relClean).any {
            emitter.headerContext.crateTypeAliasDefaults[it] == "false" ||
                emitter.headerContext.crateNumericTypeKinds[it] == "BOOL"
        }
    }

    private fun isIntegerOrNumericSource(includeBitwiseNot: Boolean): Boolean =
        emitter.isKnownIntegerBitmaskExpr(sourceExpr) ||
            (sourceExpr is Expr.Unary && (sourceExpr.op is UnOp.Neg || (includeBitwiseNot && sourceExpr.op is UnOp.NotOp))) ||
            (localTy != null && emitter.resolveNumericKind(localTy) != null) ||
            emitter.inferExprNumericKind(sourceExpr, selfTypeName) != null

    fun render(): String {
        if (targetType == "RustAny") {
            return if (emitter.inferExprRenderedType(sourceExpr, selfTypeName) == "RustAny") inner else "RustAny.from($inner)"
        }
        val targetBase = targetType.removeSuffix("?").trim()
        val targetHead = targetBase.headKotlinTypePath().substringAfterLast('.')
        val aliasPtrTarget = (emitter.inspector.typeAliasTargets[targetBase] as? SynType.Ptr)?.let { emitter.renderType(it, selfTypeName) }
        val resolvedPtrTarget =
            when {
                rawPointerPointeeType(targetType) != null -> targetType
                targetHead == "ConstPtr" || targetHead == "MutPtr" -> targetBase
                else -> aliasPtrTarget
            }
        val pointerPointee =
            rawPointerPointeeType(resolvedPtrTarget)
                ?: if (resolvedPtrTarget == targetBase && (targetHead == "ConstPtr" || targetHead == "MutPtr")) "" else null
        if (pointerPointee != null) {
            return renderRawPointerTargetCast(resolvedPtrTarget, pointerPointee)
        }

        val targetNumericKind = emitter.resolveNumericKind(targetType)
        val canonicalNumericTarget =
            when (targetNumericKind) {
                NumericKind.F32 -> emitter.kotlinF32TypeName()
                null -> if (targetType == "Char" || targetType == "RustChar") targetType else null
                else -> emitter.numericKindToPureTypeName(targetNumericKind)
            }
        val sourceInferredForNum = emitter.inferExprRenderedType(sourceExpr, selfTypeName)
        val sourceHeadForNum =
            sourceInferredForNum
                ?.trim()
                ?.removeSuffix("?")
                ?.headKotlinTypePath()
                ?.substringAfterLast('.')
        val isSourceRawPtrOrAlias =
            rawPointerPointeeType(sourceInferredForNum) != null ||
                sourceHeadForNum in setOf("ConstPtr", "MutPtr", "NonNull") ||
                (
                    sourceInferredForNum != null &&
                        (
                            emitter.inspector.typeAliasTargets[sourceInferredForNum.removeSuffix("?")] is SynType.Ptr ||
                                emitter.scopedAbiKeysForRenderedType(sourceInferredForNum.removeSuffix("?")).any { it in emitter.headerContext.cratePointerTypeAliases }
                        )
                )
        if (canonicalNumericTarget != null) {
            return renderNumericTargetCast(canonicalNumericTarget, sourceInferredForNum, isSourceRawPtrOrAlias)
        }
        tryRenderCratePointerAliasCast(targetBase, isSourceRawPtrOrAlias)?.let { return it }
        tryRenderNullableTargetCast()?.let { return it }
        if (inner == "listOf()") {
            val targetParsed = targetBase.asKotlinRenderedType()
            val listElem = targetParsed?.singleArgOf("List", "MutableList")?.takeIf { it != "*" }
            if (listElem != null) {
                return "emptyList<$listElem>()"
            }
        }
        disambiguateSamFnRefCast(targetHead)?.let { typedInner ->
            return "(($typedInner as Any?) as $targetType)"
        }
        if (targetType == inner) return inner
        // Only `withWidenedImplementations` casts to a struct, and Kotlin cannot check the arguments of one.
        if (inner == "this" && '<' in targetType) return "(@Suppress(\"UNCHECKED_CAST\") (this as $targetType))"
        return "(($inner as Any?) as $targetType)"
    }

    private fun disambiguateSamFnRefCast(targetHead: String): String? {
        if (targetHead !in emitter.synthesizedSamDeclarations) return null
        val path = emitter.unwrapParenOrGroupExpr(sourceExpr) as? Expr.Path ?: return null
        val segs = path.path.segments.toList()
        if (path.qself != null) {
            val qs = path.qself!!
            if (qs.position != 0 || segs.size != 1) return null
            val methodRaw = segs[0].cleanIdent()
            if (methodRaw.isEmpty()) return null
            val ownerFull = emitter.renderType(qs.ty, selfTypeName).trim()
            val ownerSimple = ownerFull.headKotlinTypePath().simpleKotlinTypeName()
            if (ownerSimple.isEmpty() || !ownerSimple.first().isUpperCase()) return null
            val methodKt = rustFunctionIdentToKotlin(methodRaw)
            val (_, sig) = emitter.resolveMethodSignatureForOwner(ownerSimple, methodKt) ?: return null
            if (!sig.hasSelfReceiver()) return null
            val typedParams = sig.inputs.toList().filterIsInstance<FnArg.Typed>()
            val paramTypes = listOf(ownerFull) + typedParams.map { emitter.renderType(it.patType.ty, ownerFull) }
            val retType = extractReturnSynType(sig.output)?.let { emitter.renderType(it, ownerFull) } ?: "Unit"
            if (paramTypes.any { '*' in it } || '*' in retType) return null
            val argNames = (0 until paramTypes.size).map { "cbArg$it" }
            val callRest = argNames.drop(1).joinToString(", ")
            return "run<(${paramTypes.joinToString(", ")}) -> $retType> { { ${argNames.joinToString(", ")} -> cbArg0.$methodKt($callRest) } }"
        }
        if ("::" !in inner) return null
        if (segs.size < 2) return null
        val ownerRaw = segs[segs.size - 2].cleanIdent()
        val methodRaw = segs.last().cleanIdent()
        if (ownerRaw.isEmpty() || methodRaw.isEmpty() || !ownerRaw.first().isUpperCase()) return null
        val ownerKt = if (ownerRaw == "Self") selfTypeName?.headKotlinTypePath() else rustTypeIdentToKotlin(ownerRaw)
        if (ownerKt.isNullOrEmpty()) return null
        val methodKt = rustFunctionIdentToKotlin(methodRaw)
        if (!inner.trim().endsWith("::$methodKt")) return null
        val (_, sig) = emitter.resolveMethodSignatureForOwner(ownerKt, methodKt) ?: return null
        if (!sig.hasSelfReceiver()) return null
        val typedParams = sig.inputs.toList().filterIsInstance<FnArg.Typed>()
        val paramTypes = listOf(ownerKt) + typedParams.map { emitter.renderType(it.patType.ty, ownerKt) }
        val retType = extractReturnSynType(sig.output)?.let { emitter.renderType(it, ownerKt) } ?: "Unit"
        if (paramTypes.any { '*' in it } || '*' in retType) return null
        return "run<(${paramTypes.joinToString(", ")}) -> $retType> { $inner }"
    }

    private fun renderRawPointerTargetCast(resolvedPtrTarget: String?, pointerPointee: String): String {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        val targetHead =
            resolvedPtrTarget
                ?.trim()
                ?.removeSuffix("?")
                ?.headKotlinTypePath()
                ?.substringAfterLast('.')
        val isMutTarget = isMutRawPointerRenderedType(resolvedPtrTarget) || targetHead == "MutPtr"
        val ptrCtor = if (isMutTarget) "MutPtr" else "ConstPtr"
        val ptrArgs = if (pointerPointee.isEmpty()) "" else "<$pointerPointee>"
        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ptr.$ptrCtor")
        if (isZeroOrNullLit) return "$ptrCtor$ptrArgs(0L)"

        val reference = emitter.unwrapParenOrGroupExpr(sourceExpr) as? Expr.Reference
        val referencePlace = reference?.expr?.let(emitter::unwrapParenOrGroupExpr) as? Expr.Path
        val singleRefSeg = referencePlace?.takeIf { it.qself == null && it.path.segments.size == 1 }?.path
        val firstRefIdent = singleRefSeg?.segments?.first()?.ident
        val rawRefIdent = firstRefIdent?.toString()?.removePrefix("r#")
        val referenceLocal = rawRefIdent?.let { emitter.scopeBuilder.resolveLocalKotlinName(it) ?: rustValueIdentToKotlin(it) }
        val referenceStorage = referenceLocal?.let { emitter.currentAddressableLocals[it] }
        if (referenceStorage != null) {
            return "$ptrCtor$ptrArgs($referenceStorage.rawAddress)"
        }

        val sourceType = emitter.inferExprRenderedType(sourceExpr, selfTypeName)
        val sourceReceiver = emitter.unwrapParenOrGroupExpr(sourceExpr) as? Expr.Path
        val unwrappedRefReceiver = referencePlace ?: sourceReceiver
        if (unwrappedRefReceiver?.qself == null && unwrappedRefReceiver?.path?.isIdent("self") == true &&
            selfTypeName != null && emitter.currentTypedLocals["this"] == selfTypeName
        ) {
            val declaration = emitter.transparentDeclaration(selfTypeName)
            if (declaration != null && emitter.sourceTransparentField(declaration, selfTypeName) != null) {
                return "$ptrCtor$ptrArgs(this.fieldStorage.rawAddress)"
            }
            val opaqueChain = emitter.resolveOpaqueStorageFieldChain(selfTypeName)
            if (opaqueChain != null) {
                return "$ptrCtor$ptrArgs(this.$opaqueChain.rawAddress)"
            }
        }
        val exprOpaqueChain = emitter.resolveOpaqueStorageFieldChain(sourceType)
        if (exprOpaqueChain != null) {
            return "$ptrCtor$ptrArgs($atomicRecv.$exprOpaqueChain.rawAddress)"
        }
        if (mutableReferencePointeeType(sourceType) != null) {
            emitter.recordMemberResolvedCoreExt("asMutPtr")
            return "$ptrCtor$ptrArgs($atomicRecv.asMutPtr().rawAddress)"
        }
        val sourceAliasPtr =
            sourceType?.removeSuffix("?")?.trim()?.let { st ->
                (emitter.inspector.typeAliasTargets[st] as? SynType.Ptr)?.let { emitter.renderType(it, selfTypeName) }
            }
        val effectiveSourcePtrType = if (rawPointerPointeeType(sourceType) != null) sourceType else sourceAliasPtr
        val sourceHead =
            sourceType
                ?.trim()
                ?.removeSuffix("?")
                ?.headKotlinTypePath()
                ?.substringAfterLast('.')
        if (rawPointerPointeeType(effectiveSourcePtrType) != null ||
            sourceHead == "ConstPtr" ||
            sourceHead == "MutPtr" ||
            (sourceType != null && emitter.scopedAbiKeysForRenderedType(sourceType.removeSuffix("?")).any { it in emitter.headerContext.cratePointerTypeAliases })
        ) {
            if ((effectiveSourcePtrType == resolvedPtrTarget && sourceType == targetType) ||
                (pointerPointee.isEmpty() && sourceHead == ptrCtor && targetType == sourceType)
            ) {
                return inner
            }
            if (emitter.unwrapParenOrGroupExpr(sourceExpr) is Expr.Path && emitter.isAtomicPostfixReceiver(sourceExpr, inner)) {
                return "$ptrCtor$ptrArgs($inner.rawAddress, $inner.rawMeta)"
            }
            return "($inner).let { ptrSrc -> $ptrCtor$ptrArgs(ptrSrc.rawAddress, ptrSrc.rawMeta) }"
        }
        if (isIntegerOrNumericSource(includeBitwiseNot = true)) {
            val longArg = emitter.convertNumericReceiver(atomicRecv, "Long", emitter.inferExprNumericKind(sourceExpr, selfTypeName))
            return "$ptrCtor$ptrArgs($longArg)"
        }
        val castHelper = if (ptrCtor == "MutPtr") "mutPtrFromRustCast" else "constPtrFromRustCast"
        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.$castHelper")
        return "$castHelper$ptrArgs($inner)"
    }

    private fun renderNumericTargetCast(
        canonicalNumericTarget: String,
        sourceInferredForNum: String?,
        isSourceRawPtrOrAlias: Boolean,
    ): String {
        if (isSourceRawPtrOrAlias) {
            val addrExpr =
                if (sourceInferredForNum?.trim()?.endsWith("?") == true) {
                    "($atomicRecv?.rawAddress ?: 0L)"
                } else {
                    "$atomicRecv.rawAddress"
                }
            return emitter.convertNumericReceiver(addrExpr, canonicalNumericTarget, NumericKind.I64)
        }
        if (mutableReferencePointeeType(sourceInferredForNum) != null) {
            return emitter.convertNumericReceiver("$atomicRecv.pointer.rawAddress", canonicalNumericTarget, NumericKind.I64)
        }
        if (emitter.isKnownBooleanCastSource(sourceExpr) || isBooleanOrBooleanAliasType(sourceInferredForNum)) {
            return renderBooleanToNumericCast(canonicalNumericTarget)
        }
        if (!emitter.headerContext.rawAbiMode) {
            val cleanLocalBase = localTy?.removeSuffix("?")
            val isLocalNullable =
                (inner in emitter.currentNullableLocals || localTy?.endsWith("?") == true) &&
                    inner !in emitter.currentSmartCastNonNullLocals
            if (isLocalNullable) {
                val nonNullLocalKind = cleanLocalBase?.let(emitter::resolveNumericKind)
                if (nonNullLocalKind != null) {
                    return emitter.convertNumericReceiver("($atomicRecv!!)", canonicalNumericTarget, nonNullLocalKind)
                }
                if (cleanLocalBase != null && (rawPointerPointeeType(cleanLocalBase) != null || isCFnPtrType(cleanLocalBase))) {
                    return emitter.convertNumericReceiver("($atomicRecv?.rawAddress ?: 0L)", canonicalNumericTarget, NumericKind.I64)
                }
                if (cleanLocalBase != "Any") {
                    error("Cannot expose an address for $inner ($localTy): the Rust pointer requires address-bearing storage")
                }
            }
            if (cleanLocalBase != null && isCFnPtrType(cleanLocalBase)) {
                return emitter.convertNumericReceiver("$atomicRecv.rawAddress", canonicalNumericTarget, NumericKind.I64)
            }
            if (cleanLocalBase != null &&
                (cleanLocalBase.endsWith("Callback") || cleanLocalBase.endsWith("Fn") || cleanLocalBase in emitter.synthesizedSamDeclarations)
            ) {
                // A function of the port has no C address, and nothing is written that would fail in its place.
                error("Cannot expose an address for $inner ($localTy): a Kotlin function has no C function address")
            }
            val fieldTy = emitter.resolveFieldRenderedType(sourceExpr, selfTypeName)
            if (fieldTy != null && rawPointerPointeeType(fieldTy) != null) {
                val addrExpr = if (fieldTy.trim().endsWith("?")) "($atomicRecv?.rawAddress ?: 0L)" else "$atomicRecv.rawAddress"
                return emitter.convertNumericReceiver(addrExpr, canonicalNumericTarget, NumericKind.I64)
            }
            if (fieldTy != null && fieldTy.endsWith("?")) {
                val nonNullFieldKind = fieldTy.removeSuffix("?").let(emitter::resolveNumericKind)
                if (nonNullFieldKind != null) {
                    return emitter.convertNumericReceiver("($atomicRecv!!)", canonicalNumericTarget, nonNullFieldKind)
                }
                error("Cannot expose an address for $inner ($fieldTy): the Rust field requires address-bearing storage")
            }
        }
        val unwrappedSource = emitter.unwrapParenOrGroupExpr(emitter.unwrapTransparentCastExpr(sourceExpr))
        val cleanSourceCharTy = sourceInferredForNum?.removeSuffix("?")?.trim()
        val charLiteral = (unwrappedSource as? Expr.Lit)?.lit is Lit.Char
        val rustCharSource =
            cleanSourceCharTy?.let(emitter::isRuntimeRustCharType) == true || (charLiteral && emitter.headerContext.scalarChar)
        val kotlinCharSource = cleanSourceCharTy?.removePrefix("kotlin.") == "Char" || (charLiteral && !emitter.headerContext.scalarChar)
        if (rustCharSource || kotlinCharSource) {
            if (canonicalNumericTarget == if (rustCharSource) "RustChar" else "Char") return inner
            val charCode = if (rustCharSource) "$atomicRecv.value" else "$atomicRecv.code"
            val charCodeKind = if (rustCharSource) NumericKind.U32 else NumericKind.I32
            return emitter.convertNumericReceiver(charCode, canonicalNumericTarget, charCodeKind)
        }
        val sourceKind = emitter.inferExprNumericKind(sourceExpr, selfTypeName)
        if (sourceKind == null) {
            tryRenderEnumDiscriminantCast(unwrappedSource, canonicalNumericTarget)?.let { return it }
        }
        val effectiveFloatSourceKind =
            (sourceKind ?: sourceInferredForNum?.removeSuffix("?")?.trim()?.let(emitter::resolveNumericKind))
                ?.takeIf { it == NumericKind.F32 || it == NumericKind.F64 }
        if (effectiveFloatSourceKind != null &&
            rawRustTargetName in setOf("usize", "u8", "u16", "u32", "u64", "u128")
        ) {
            val isDoubleSrc = effectiveFloatSourceKind == NumericKind.F64
            val clampedRecv =
                when (rawRustTargetName) {
                    "u8" -> "$atomicRecv.coerceIn(${if (isDoubleSrc) "0.0, 255.0" else "0.0f, 255.0f"})"
                    "u16" -> "$atomicRecv.coerceIn(${if (isDoubleSrc) "0.0, 65535.0" else "0.0f, 65535.0f"})"
                    else -> "$atomicRecv.coerceAtLeast(${if (isDoubleSrc) "0.0" else "0.0f"})"
                }
            return emitter.convertNumericReceiver(clampedRecv, canonicalNumericTarget, effectiveFloatSourceKind)
        }
        val targetCastKind = emitter.canonicalNumericTargetKind(canonicalNumericTarget)
        if ((sourceKind != null && (sourceKind == targetCastKind || emitter.numericKindToPureTypeName(sourceKind) == canonicalNumericTarget)) ||
            emitter.isAlreadyRenderedAsNumericKind(inner, targetCastKind)
        ) {
            return inner
        }
        return emitter.convertNumericReceiver(atomicRecv, canonicalNumericTarget, sourceKind)
    }

    private fun renderBooleanToNumericCast(canonicalNumericTarget: String): String {
        val tmpl =
            activeRules().templates("booleanToNumericCastTemplates")[canonicalNumericTarget]
                ?: return "($inner as $targetType)"
        if (canonicalNumericTarget == "RustChar") emitter.usesRustChar = true
        val cleanCond = if (emitter.hasOuterBalancedParens(inner)) inner.substring(1, inner.length - 1) else inner
        return tmpl.render { if (it == "cond") cleanCond else null }
    }

    private fun tryRenderEnumDiscriminantCast(unwrappedSource: Expr, canonicalNumericTarget: String): String? {
        if (unwrappedSource is Expr.Path && unwrappedSource.qself == null) {
            val segs = unwrappedSource.path.segments.toList()
            if (segs.size >= 2) {
                val prevRaw = segs[segs.size - 2].ident.toString().removePrefix("r#")
                val prevKtType = rustTypeIdentToKotlin(prevRaw)
                val lastIdent = segs.last().ident.toString()
                val lastRaw = lastIdent.removePrefix("r#")
                val isPrevKnownType =
                    (
                        prevRaw.first().isUpperCase() ||
                            prevKtType in emitter.inspector.declaredTypeNames ||
                            emitter.scopedAbiKeysForRenderedType(prevKtType).any { it in emitter.headerContext.crateSymbolSubpackages }
                    ) &&
                        emitter.resolveNumericKind(prevKtType) == null
                if (isPrevKnownType &&
                    lastRaw !in setOf("MAX", "MIN", "BITS", "ZERO") &&
                    lastRaw.first().isUpperCase() &&
                    (!emitter.isScreamingSnakeIdent(lastRaw) || !prevRaw.first().isUpperCase())
                ) {
                    if (prevKtType in emitter.inspector.fieldlessEnumWithoutDiscriminantsByName &&
                        !emitter.headerContext.rawAbiMode &&
                        !emitter.headerContext.finalClasses
                    ) {
                        val variantIndex = emitter.inspector.enumVariantsByOwner[prevKtType]?.indexOf(rustTypeIdentToKotlin(lastRaw)) ?: -1
                        if (variantIndex >= 0) {
                            return emitter.convertNumericReceiver(variantIndex.toString(), canonicalNumericTarget, NumericKind.I32)
                        }
                    }
                    val sameFileEnumKind =
                        sameFileNestedItems(emitter.file.items)
                            .filterIsInstance<Item.Enum>()
                            .firstOrNull { !itemHasDocOnlyCfg(it) && rustTypeIdentToKotlin(it.ident.cleanIdent()) == prevKtType }
                            ?.let { enumDecl ->
                                val variants = enumDecl.variants.toList().filterNot { isDocOnlyCfgAttribute(it.attrs) }
                                val isSimpleEnum = variants.isNotEmpty() && variants.all { it.fields is Fields.Unit }
                                val hasVariantCollidingWithTypeName =
                                    isSimpleEnum && variants.any { rustTypeIdentToKotlin(it.ident.toString()) == prevKtType }
                                emitter.extractEnumReprKotlinType(enumDecl.attrs)?.let(emitter::canonicalNumericTargetKind)
                                    ?: if (isSimpleEnum &&
                                        enumDecl.generics.params.isEmpty() &&
                                        (emitter.headerContext.rawAbiMode || emitter.headerContext.finalClasses || hasVariantCollidingWithTypeName)
                                    ) {
                                        NumericKind.U32
                                    } else if (isSimpleEnum && variants.any { it.discriminant != null }) {
                                        NumericKind.I32
                                    } else {
                                        null
                                    }
                            }
                    val enumKind =
                        sameFileEnumKind
                            ?: emitter.scopedAbiKeysForRenderedType(prevKtType).firstNotNullOfOrNull { k ->
                                emitter.numericKindFromScannerCode(emitter.headerContext.crateNumericTypeKinds[k])
                                    ?: emitter.headerContext.crateSimpleEnumReprs[k]?.let(emitter::canonicalNumericTargetKind)
                            } ?: if (emitter.headerContext.rawAbiMode || emitter.headerContext.finalClasses) NumericKind.U32 else NumericKind.I32
                    return emitter.convertNumericReceiver("$atomicRecv.value", canonicalNumericTarget, enumKind)
                }
            }
        }
        val inferredSourceType = emitter.inferExprRenderedType(sourceExpr, selfTypeName)?.removeSuffix("?")?.trim() ?: return null
        if (emitter.resolveNumericKind(inferredSourceType) != null) return null
        val inferredEnumKind =
            emitter.scopedAbiKeysForRenderedType(inferredSourceType).firstNotNullOfOrNull {
                emitter.numericKindFromScannerCode(emitter.headerContext.crateNumericTypeKinds[it])
            } ?: NumericKind.I8.takeIf {
                (inferredSourceType == "Ordering" || inferredSourceType.endsWith(".cmp.Ordering")) &&
                    emitter.headerContext.packageName?.contains(".sync.atomic") != true
            } ?: return null
        return emitter.convertNumericReceiver("$atomicRecv.value", canonicalNumericTarget, inferredEnumKind)
    }

    private fun tryRenderCratePointerAliasCast(targetBase: String, isSourceRawPtrOrAlias: Boolean): String? {
        val targetPtrAliasKind =
            emitter
                .scopedAbiKeysForRenderedType(targetBase)
                .firstNotNullOfOrNull { emitter.headerContext.cratePointerTypeAliases[it] } ?: return null
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        val ptrCtor = if (targetPtrAliasKind.startsWith("const:")) "ConstPtr" else "MutPtr"
        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ptr.$ptrCtor")
        if (isZeroOrNullLit) return "$ptrCtor(0L)"
        if (isSourceRawPtrOrAlias) return "$ptrCtor($atomicRecv.rawAddress)"
        if (inner in emitter.currentNullableLocals) {
            error("Cannot cast $inner ($localTy) to $targetType: the Rust pointer requires address-bearing storage")
        }
        if (isIntegerOrNumericSource(includeBitwiseNot = true)) {
            val longArg = emitter.convertNumericReceiver(atomicRecv, "Long", emitter.inferExprNumericKind(sourceExpr, selfTypeName))
            return "$ptrCtor($longArg)"
        }
        return null
    }

    private fun tryRenderNullableTargetCast(): String? {
        if (!targetType.endsWith("?")) return null
        if (isZeroOrNullLit) return "null"
        val nonNullTarget = targetType.removeSuffix("?")
        val isNumericSource = emitter.isKnownBooleanCastSource(sourceExpr) || isIntegerOrNumericSource(includeBitwiseNot = false)
        if (!isNumericSource) return null
        if (emitter.resolveNumericKind(nonNullTarget) != null) {
            return emitter.renderCastExpression(inner, nonNullTarget, sourceExpr, selfTypeName, rawRustTargetName = rawRustTargetName)
        }
        return if (nonNullTarget == "String") "\"\\uFFFF\"" else "null"
    }
}

internal fun KotlinJ2KEmitter.renderCastExpression(
    inner: String,
    targetType: String,
    sourceExpr: Expr,
    selfTypeName: String? = null,
    rawRustTargetName: String? = null,
): String =
    CastExpressionLowering(this, inner, targetType, sourceExpr, selfTypeName, rawRustTargetName).render()

internal fun hasTopLevelOperatorOutsidePostfix(s: String): Boolean =
    KotlinTokenWalker.hasTopLevelBinaryOperator(s)

internal fun KotlinJ2KEmitter.isAlreadyRenderedAsNumericKind(rendered: String, kind: NumericKind?): Boolean {
    if (kind == null) return false
    var s = rendered.trim()
    while (true) {
        while (s.length >= 2 && s.startsWith("(") && s.endsWith(")") && hasOuterBalancedParens(s)) {
            s = s.substring(1, s.length - 1).trim()
        }
        if (s.endsWith(".inv()")) {
            s = s.removeSuffix(".inv()").trim()
        } else {
            break
        }
    }
    if (hasTopLevelOperatorOutsidePostfix(s)) {
        val shiftParts = splitTopLevelInfixWordOps(s, setOf("shl", "shr", "ushr"))
        if (shiftParts != null && shiftParts.size >= 2 && isAlreadyRenderedAsNumericKind(shiftParts[0], kind)) {
            return true
        }
        val bitParts = splitTopLevelInfixWordOps(s, setOf("or", "and", "xor"))
        if (bitParts != null && bitParts.size >= 2 && bitParts.any { isAlreadyRenderedAsNumericKind(it, kind) }) {
            return true
        }
        return (kind == NumericKind.U64 && s.endsWith("uL") && !s.contains(".to")) ||
            (kind == NumericKind.U32 && s.endsWith("u") && !s.endsWith("uL") && !s.contains(".to")) ||
            (kind == NumericKind.I64 && s.endsWith("L") && !s.endsWith("uL") && !s.contains(".to"))
    }
    val expectedSuffix = NUMERIC_SUFFIX_BY_KIND[kind] ?: return false
    val pureName = numericKindToPureTypeName(kind)
    if (s == "$pureName.MAX_VALUE" || s == "$pureName.MIN_VALUE") return true
    if (s.endsWith(expectedSuffix)) return true
    if (kind == NumericKind.F16 && (s.startsWith("F16.") || s == "F16()")) return true
    if (kind == NumericKind.F128 && (s.startsWith("F128.") || s == "F128()")) return true
    if (kind == NumericKind.I32 && (s.endsWith(".code") || s.endsWith(".size") || s.endsWith(".hashCode()"))) return true
    if (s.endsWith(".rawValue") && kind == NumericKind.I64) return true
    val withoutSign = if (s.startsWith("-")) s.drop(1).trim() else s
    if (kind == NumericKind.I32 && isDecimalOrHexLiteralDigits(withoutSign)) return true
    if (kind == NumericKind.U64 && (withoutSign.endsWith("uL") || withoutSign.endsWith("UL"))) {
        return isDecimalOrHexLiteralDigits(withoutSign.dropLast(2))
    }
    if (kind == NumericKind.U32 && (withoutSign.endsWith("u") || withoutSign.endsWith("U")) &&
        !withoutSign.endsWith("uL") && !withoutSign.endsWith("UL")
    ) {
        return isDecimalOrHexLiteralDigits(withoutSign.dropLast(1))
    }
    if (kind == NumericKind.I64 && withoutSign.endsWith("L") &&
        !withoutSign.endsWith("uL") && !withoutSign.endsWith("UL")
    ) {
        return isDecimalOrHexLiteralDigits(withoutSign.dropLast(1))
    }
    if (kind == NumericKind.F32 && (withoutSign.endsWith("f") || withoutSign.endsWith("F"))) {
        val body = withoutSign.dropLast(1)
        return isDecimalFloatLiteral(body) || isDecimalOrHexLiteralDigits(body)
    }
    if (kind == NumericKind.F64 && !withoutSign.endsWith("f") && !withoutSign.endsWith("F")) {
        return isDecimalFloatLiteral(withoutSign)
    }
    return false
}

private fun splitTopLevelInfixWordOps(
    text: String,
    allowedOps: Set<String>,
): List<String>? {
    val walker = KotlinTokenWalker(text)
    val toks = walker.tokens
    var parenDepth = 0
    var bracketDepth = 0
    var braceDepth = 0
    val splitRanges = mutableListOf<IntRange>()
    for (idx in toks.indices) {
        val tok = toks[idx]
        if (tok.interpolationDepth != 0) continue
        if (tok is KotlinLexToken.Punct) {
            when (tok.ch) {
                '(' -> parenDepth++
                ')' -> if (parenDepth > 0) parenDepth--
                '[' -> bracketDepth++
                ']' -> if (bracketDepth > 0) bracketDepth--
                '{' -> braceDepth++
                '}' -> if (braceDepth > 0) braceDepth--
                else ->
                    if (parenDepth == 0 && bracketDepth == 0 && braceDepth == 0 &&
                        tok.start > 0 && tok.ch in "+-*/%&|^=<>"
                    ) {
                        return null
                    }
            }
            continue
        }
        if (parenDepth != 0 || bracketDepth != 0 || braceDepth != 0) continue
        if (tok is KotlinLexToken.Ident && idx > 0 && idx < toks.lastIndex &&
            toks[idx - 1] is KotlinLexToken.Whitespace && toks[idx + 1] is KotlinLexToken.Whitespace
        ) {
            if (tok.rawText in allowedOps) {
                splitRanges += tok.start until tok.end
            } else if (tok.rawText in setOf("shl", "shr", "ushr", "or", "and", "xor")) {
                return null
            }
        }
    }
    if (splitRanges.isEmpty()) return null
    val parts = mutableListOf<String>()
    var cursor = 0
    for (range in splitRanges) {
        parts += text.substring(cursor, range.first).trim()
        cursor = range.last + 1
    }
    parts += text.substring(cursor).trim()
    return parts
}

private fun convertTo128BitBoxedNumeric(
    recv: String,
    targetBoxType: String,
    sourceKind: NumericKind?,
    directSelfKind: NumericKind,
    directPeerKind: NumericKind,
    directPeerMethod: String,
    floatFallbackMethod: String,
    floatFallbackCast: String,
): String {
    if (sourceKind == directSelfKind) return recv
    if (sourceKind == directPeerKind) return "$recv.$directPeerMethod()"
    BOXED_INT_FROM_SUFFIX_BY_KIND[sourceKind]?.let { suffix -> return "$targetBoxType.$suffix($recv)" }
    return when {
        sourceKind != null && PrimitiveNumericOpCatalog.isFloatKind(sourceKind) ->
            "$targetBoxType.$floatFallbackMethod($recv.$floatFallbackCast())"
        sourceKind == null ->
            when {
                recv.endsWith("uL") -> "$targetBoxType.fromULong($recv)"
                recv.endsWith("u") -> "$targetBoxType.fromUInt($recv)"
                else -> "$targetBoxType.fromLong($recv.toLong())"
            }
        else -> recv
    }
}

private fun convertToBoxedFloatNumeric(
    recv: String,
    targetBoxType: String,
    targetSelfKind: NumericKind,
    sourceKind: NumericKind?,
): String {
    if (sourceKind == targetSelfKind) return recv
    BOXED_INT_FROM_SUFFIX_BY_KIND[sourceKind]?.let { suffix -> return "$targetBoxType.$suffix($recv)" }
    return when (sourceKind) {
        NumericKind.F16 -> "$targetBoxType.fromF16($recv)"
        NumericKind.F32 -> "$targetBoxType.fromFloat($recv)"
        NumericKind.F64 -> "$targetBoxType.fromDouble($recv)"
        else -> "$targetBoxType.fromDouble($recv.toDouble())"
    }
}

internal fun KotlinJ2KEmitter.canonicalNumericTargetKind(canonical: String): NumericKind? =
    when (canonical.trim()) {
        "Byte", "kotlin.Byte" -> NumericKind.I8
        "Short", "kotlin.Short" -> NumericKind.I16
        "Int", "kotlin.Int" -> NumericKind.I32
        "Long", "kotlin.Long" -> NumericKind.I64
        "UByte", "kotlin.UByte" -> NumericKind.U8
        "UShort", "kotlin.UShort" -> NumericKind.U16
        "UInt", "kotlin.UInt" -> NumericKind.U32
        "ULong", "kotlin.ULong" -> NumericKind.U64
        "I128" -> NumericKind.I128
        "U128" -> NumericKind.U128
        "Isize" -> NumericKind.ISIZE
        "Usize" -> NumericKind.USIZE
        "Float", "kotlin.Float" -> NumericKind.F32
        "Double", "kotlin.Double" -> NumericKind.F64
        "F16" -> NumericKind.F16
        "F128" -> NumericKind.F128
        else -> resolveNumericKind(canonical)
    }

internal fun KotlinJ2KEmitter.convertNumericReceiver(
    recv: String,
    canonicalNumericTarget: String,
    sourceKind: NumericKind? = null,
): String {
    val targetKind = canonicalNumericTargetKind(canonicalNumericTarget)
    if ((sourceKind != null && (sourceKind == targetKind || numericKindToPureTypeName(sourceKind) == canonicalNumericTarget)) ||
        isAlreadyRenderedAsNumericKind(recv, targetKind)
    ) {
        return recv
    }
    return when (canonicalNumericTarget) {
        "Byte", "kotlin.Byte", "Short", "kotlin.Short", "Int", "kotlin.Int", "Long", "kotlin.Long",
        "UByte", "kotlin.UByte", "UShort", "kotlin.UShort", "UInt", "kotlin.UInt", "ULong", "kotlin.ULong",
        "Isize", "Usize", "Double", "kotlin.Double",
        -> {
            val suffix = NUMERIC_SUFFIX_BY_KIND.getValue(requireNotNull(targetKind))
            val emitted = "$recv$suffix"
            recordNumericConversionCall(suffix.removePrefix(".").removeSuffix("()"), emitted, sourceKind)
            emitted
        }
        "Float", "kotlin.Float" -> "$recv.toFloat()"
        "U128" ->
            convertTo128BitBoxedNumeric(
                recv = recv,
                targetBoxType = "U128",
                sourceKind = sourceKind,
                directSelfKind = NumericKind.U128,
                directPeerKind = NumericKind.I128,
                directPeerMethod = "toU128",
                floatFallbackMethod = "fromULong",
                floatFallbackCast = "toULong",
            )
        "I128" ->
            convertTo128BitBoxedNumeric(
                recv = recv,
                targetBoxType = "I128",
                sourceKind = sourceKind,
                directSelfKind = NumericKind.I128,
                directPeerKind = NumericKind.U128,
                directPeerMethod = "toI128",
                floatFallbackMethod = "fromLong",
                floatFallbackCast = "toLong",
            )
        "F16" -> convertToBoxedFloatNumeric(recv, "F16", NumericKind.F16, sourceKind)
        "F128" -> convertToBoxedFloatNumeric(recv, "F128", NumericKind.F128, sourceKind)
        "Char" -> "$recv.toInt().toChar()"
        "RustChar" -> {
            usesRustChar = true
            "RustChar(${convertNumericReceiver(recv, "UInt", sourceKind)})"
        }
        else ->
            if (targetKind?.isOfC == true) {
                val viaRust =
                    if (sourceKind?.isOfC == true && sourceKind != targetKind) {
                        NUMERIC_SUFFIX_BY_KIND.getValue(sourceKind.inRust(activeCfgProfile))
                    } else {
                        ""
                    }
                val suffix = NUMERIC_SUFFIX_BY_KIND.getValue(targetKind)
                val emitted = "$recv$viaRust$suffix"
                val effectiveSourceKind = if (viaRust.isEmpty()) sourceKind else sourceKind?.inRust(activeCfgProfile)
                recordNumericConversionCall(suffix.removePrefix(".").removeSuffix("()"), emitted, effectiveSourceKind)
                emitted
            } else {
                recv
            }
    }
}

internal fun KotlinJ2KEmitter.resolveFieldRenderedType(expr: Expr, selfTypeName: String? = null): String? {
    val fieldExpr = unwrapTransparentCastExpr(expr) as? Expr.Field ?: return null
    return inferExprRenderedType(fieldExpr, selfTypeName)
}

internal fun KotlinJ2KEmitter.unwrapTransparentCastExpr(expr: Expr): Expr =
    when (expr) {
        is Expr.Group -> unwrapTransparentCastExpr(expr.expr)
        is Expr.Reference -> unwrapTransparentCastExpr(expr.expr)
        is Expr.RawAddr -> unwrapTransparentCastExpr(expr.expr)
        is Expr.Await -> unwrapTransparentCastExpr(expr.base)
        is Expr.Unary -> if (expr.op is UnOp.Deref) unwrapTransparentCastExpr(expr.expr) else expr
        else -> expr
    }

internal fun KotlinJ2KEmitter.isAtomicPostfixReceiver(sourceExpr: Expr, rendered: String): Boolean {
    if (rendered.isEmpty() || rendered.first() == '-' || rendered.first() == '!') return false
    val core = unwrapTransparentCastExpr(sourceExpr)
    if (core is Expr.Paren && hasOuterBalancedParens(rendered)) return true
    return when (core) {
        is Expr.Path, is Expr.Field, is Expr.Lit ->
            rendered in activeGuardBindingSubstitutions.values ||
                (rendered.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '\'' || it == '"' } && ".." !in rendered)
        is Expr.MethodCall, is Expr.Index, is Expr.Call, is Expr.Tuple, is Expr.Array, is Expr.Paren ->
            hasNoTopLevelSpacesOrColons(rendered) || (rendered.startsWith("run {") && rendered.endsWith("}"))
        else -> false
    }
}

internal fun KotlinJ2KEmitter.hasOuterBalancedParens(text: String): Boolean =
    KotlinTokenWalker.hasOuterBalancedParens(text)

internal fun KotlinJ2KEmitter.hasNoTopLevelSpacesOrColons(text: String): Boolean =
    KotlinTokenWalker.hasNoTopLevelSpacesOrColons(text)

internal fun KotlinJ2KEmitter.renderType(ty: SynType, selfTypeName: String?): String =
    when (ty) {
        is SynType.Reference -> renderReferenceType(ty, selfTypeName)
        is SynType.Ptr -> renderPointerType(ty, selfTypeName)
        is SynType.Slice -> {
            val elemRendered = renderType(ty.elem, selfTypeName)
            if (!headerContext.rawAbiMode) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.SliceRef")
                "SliceRef<$elemRendered>"
            } else if (elemRendered.asKotlinRenderedType()?.simpleName == "MaybeUninit") {
                "MutableList<$elemRendered>"
            } else {
                "List<$elemRendered>"
            }
        }
        is SynType.Array -> renderArrayType(ty, selfTypeName)
        is SynType.Tuple -> {
            val elems = ty.elems.toList()
            val pairType = if ("Pair" in inspector.declaredTypeNames) "kotlin.Pair" else "Pair"
            val tripleType = if ("Triple" in inspector.declaredTypeNames) "kotlin.Triple" else "Triple"
            when (elems.size) {
                0 -> kotlinBuiltinTypeName("Unit")
                1 -> renderType(elems[0], selfTypeName)
                2 -> "$pairType<${renderType(elems[0], selfTypeName)}, ${renderType(elems[1], selfTypeName)}>"
                3 -> "$tripleType<${renderType(elems[0], selfTypeName)}, ${renderType(elems[1], selfTypeName)}, ${renderType(elems[2], selfTypeName)}>"
                else -> "List<Any?>"
            }
        }
        is SynType.Path -> {
            val qself = ty.qself
            if (qself != null) {
                resolveQSelfAssocType(qself = qself, path = ty.path, selfTypeName = selfTypeName)
            } else {
                renderPathAsType(ty.path, selfTypeName)
            }
        }
        is SynType.FnPtr -> {
            if (!headerContext.rawAbiMode && inspector.foreignDeclarationFnPtrTypes.any { it === ty }) {
                // Written in a foreign declaration it is the address of a C function, not a Kotlin function.
                ffiCollector.cFnPtrImport(headerContext.packageName)?.let { CoreIntrinsicLowering.registerCoreImport(this, it) }
                C_FN_PTR_TYPE
            } else {
                val prevParam = inExternParamType
                inExternParamType = false
                try {
                    synthesizeOrReuseBareFnSam(ty, selfTypeName)
                } finally {
                    inExternParamType = prevParam
                }
            }
        }
        is SynType.ImplTrait ->
            extractImplIntoTargetSynType(ty)?.let { renderType(it, selfTypeName) }
                ?: ty.bounds.toList().firstNotNullOfOrNull { renderTypeParamBound(it, selfTypeName, forImplOrTraitType = true) }
                ?: "Any"
        is SynType.TraitObject ->
            if (isStdlibDynAnyTraitObject(ty)) {
                "RustAny"
            } else {
                val renderedBound = ty.bounds.toList().firstNotNullOfOrNull { renderTypeParamBound(it, selfTypeName, forImplOrTraitType = true) }
                if (renderedBound != null) {
                    renderedBound
                } else {
                    val isFmtTrait =
                        ty.bounds.toList().any { b ->
                            val tr = (b as? TypeParamBound.Trait)?.takeIf { it.maybe == null } ?: return@any false
                            tr.path.lastCleanIdent() in activeRules().words("fmtTraitNames")
                        }
                    if (isFmtTrait) "Any?" else "Any"
                }
            }
        is SynType.Paren -> renderType(ty.elem, selfTypeName)
        is SynType.Group -> renderType(ty.elem, selfTypeName)
        is SynType.Never -> if ("Nothing" in inspector.declaredTypeNames) "kotlin.Nothing" else "Nothing"
        is SynType.Infer -> "Any?"
        is SynType.Macro -> {
            val macPath = ty.mac.path
            val macroSegs = macPath.segments.toList()
            val macroName = macroSegs.lastOrNull()?.ident?.toString()
            if (macroName == "Token") {
                RustTokenCursor.resolveSynTokenStreamTypeName(ty.mac.tokens) ?: "Token"
            } else {
                rustTypeIdentToKotlin(macroName ?: "Token")
            }
        }
        is SynType.Verbatim -> renderVerbatimTypeTokens(ty.tokens)
    }

internal fun KotlinJ2KEmitter.extractImplIntoTargetSynType(ty: SynType.ImplTrait): SynType? {
    if (inspector.declaredTraitsByName["Into"]?.items?.isNotEmpty() == true) return null
    val bounds = ty.bounds.toList()
    var intoTarget: SynType? = null
    for (bound in bounds) {
        if (bound is TypeParamBound.LifetimeBound) continue
        val traitBound = bound as? TypeParamBound.Trait ?: return null
        val lastSeg =
            traitBound.path.segments
                .toList()
                .lastOrNull() ?: return null
        val last = lastSeg.ident.cleanIdent()
        if (last == "Into") {
            val args = (lastSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
            val target = args.filterIsInstance<GenericArgument.TypeArg>().singleOrNull()?.type ?: return null
            if (intoTarget != null) return null
            intoTarget = target
        } else if (last !in IGNORED_TRAIT_BOUNDS) {
            return null
        }
    }
    return intoTarget
}

private fun renderVerbatimTypeTokens(stream: TokenStream): String {
    if (stream.isEmpty()) return "Any"
    val trees = stream.clone().toList()
    val cursor = RustTokenCursor(trees)
    if (cursor.identAt(0) == "typeof" || cursor.identAt(0) == "struct" || cursor.identAt(0) == "union") return "Any"
    val rendered = RustTokenStreamKotlinEmitter(trees).render()
    return rendered.takeIf { it.isNotEmpty() && '{' !in it && ';' !in it && '=' !in it } ?: "Any"
}

private fun KotlinJ2KEmitter.renderReferenceType(ty: SynType.Reference, selfTypeName: String?): String {
    val unwrappedElem = unwrapSynType(ty.elem)
    val mutElem =
        when {
            ty.mutability == null -> null
            // `&mut State` with `type State = [Word; 8]`: the alias names the list that is only read.
            unwrappedElem is SynType.Path -> declaredValueArray(unwrappedElem) ?: unwrappedElem
            else -> unwrappedElem
        }
    val sharedElem =
        when {
            ty.mutability != null -> null
            unwrappedElem is SynType.Path -> declaredValueArray(unwrappedElem) ?: unwrappedElem
            else -> unwrappedElem
        }
    if (!headerContext.rawAbiMode) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        if (mutElem is SynType.Slice || mutElem is SynType.Array) {
            val elem = if (mutElem is SynType.Slice) mutElem.elem else (mutElem as SynType.Array).elem
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.SliceMut")
            return "SliceMut<${renderType(elem, selfTypeName)}>"
        }
        if (sharedElem is SynType.Slice || sharedElem is SynType.Array) {
            val elem = if (sharedElem is SynType.Slice) sharedElem.elem else (sharedElem as SynType.Array).elem
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.SliceRef")
            return "SliceRef<${renderType(elem, selfTypeName)}>"
        }
    }
    return when {
        mutElem is SynType.Slice -> "MutableList<${renderType(mutElem.elem, selfTypeName)}>"
        mutElem is SynType.Array && renderType(mutElem, selfTypeName).startsWith("List<") ->
            "MutableList<${renderType(mutElem, selfTypeName).removePrefix("List<")}"
        ty.mutability == null && unwrappedElem is SynType.Slice -> "List<${renderType(unwrappedElem.elem, selfTypeName)}>"
        ty.mutability != null && shouldUseAddressBackedMutableReference(ty.elem, selfTypeName) -> {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.MutRef")
            "MutRef<${renderType(ty.elem, selfTypeName)}>"
        }
        inExternAbiSignature && ty.mutability == null && !isSliceOrStrSynType(ty.elem) -> {
            if (headerContext.rawAbiMode) {
                "Long"
            } else {
                val prevParam = inExternParamType
                inExternParamType = false
                try {
                    val pointee = renderType(ty.elem, selfTypeName)
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.ConstPtr")
                    "ConstPtr<$pointee>"
                } finally {
                    inExternParamType = prevParam
                }
            }
        }
        else -> renderType(ty.elem, selfTypeName)
    }
}

private fun isSliceOrStrSynType(ty: SynType): Boolean {
    val unwrapped = unwrapSynType(ty)
    if (unwrapped is SynType.Slice) return true
    return unwrapped is SynType.Path && unwrapped.qself == null && unwrapped.path.isIdent("str")
}

/** The library types whose arrays exist to be written element by element. */
private val CELLS_WRITTEN_IN_PLACE = setOf("MaybeUninit", "Wrapping")

private fun KotlinJ2KEmitter.renderArrayType(ty: SynType.Array, selfTypeName: String?): String {
    val elemRendered = renderType(ty.elem, selfTypeName)
    if (!headerContext.rawAbiMode) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
        return "RustArray<$elemRendered>"
    }
    if (elemRendered == "Boolean") return "BooleanArray"
    return when (resolveNumericKind(elemRendered)) {
        NumericKind.I8 -> "ByteArray"
        NumericKind.U8 -> "UByteArray"
        NumericKind.I16 -> "ShortArray"
        NumericKind.U16 -> "UShortArray"
        NumericKind.I32 -> "IntArray"
        NumericKind.U32 -> "UIntArray"
        NumericKind.I64 -> "LongArray"
        NumericKind.U64 -> "ULongArray"
        NumericKind.F32 -> "FloatArray"
        NumericKind.F64 -> "DoubleArray"
        else -> {
            val elemKind = resolveNumericKind(elemRendered)
            if (elemRendered.asKotlinRenderedType()?.simpleName in CELLS_WRITTEN_IN_PLACE ||
                elemRendered.startsWith("MutableList<MaybeUninit<") ||
                elemKind?.isOfC == true ||
                elemKind == NumericKind.USIZE ||
                elemKind == NumericKind.ISIZE
            ) {
                "MutableList<$elemRendered>"
            } else {
                "List<$elemRendered>"
            }
        }
    }
}

internal fun KotlinJ2KEmitter.kotlinBuiltinTypeName(simpleType: String): String {
    if (simpleType !in KOTLIN_BUILTIN_VALUE_TYPE_NAMES) return simpleType
    val shadowed =
        simpleType in inspector.declaredTypeNames ||
            simpleType in headerContext.moduleDeclaredTypeNames ||
            simpleType in activeTypeParamNames ||
            simpleType in activeEnclosingEnumVariantNames ||
            importedSimpleNameToPkg[simpleType]?.let { !it.startsWith("kotlin") } == true ||
            extraTypePathImports.any { it.endsWith(".$simpleType") || it.endsWith(" as $simpleType") }
    return if (shadowed) "kotlin.$simpleType" else simpleType
}

private val STDLIB_EARLY_RULE_OWNED_TYPES: Set<String> =
    wordSet(
        "Result Option Box Cow NoDrop " +
            "HashMap HashSet Formatter Write DebugStruct DebugTuple DebugList DebugSet DebugMap",
    )

/**
 * Shared state and trait/nominal generic-argument resolution for lowering a `syn.Path` in type position.
 */
internal class TypePathLoweringContext(
    val emitter: KotlinJ2KEmitter,
    val path: Path,
    val rawSegments: List<PathSegment>,
    val selfTypeName: String?,
    private val projectedAssociatedNames: Set<String> = emptySet(),
) {
    val lastSeg: PathSegment = rawSegments.last()
    val rawName: String = lastSeg.ident.toString()
    val rewrittenCleanSegs: List<String> by lazy {
        emitter.rewriteCrateRootAliasAndReexportSegments(
            rawSegments.map { it.ident.toString().removePrefix("r#") },
        )
    }
    private val cachedRenderedAngleArgs: List<String> by lazy {
        val angle = lastSeg.arguments as? PathArguments.AngleBracketed ?: return@lazy emptyList()
        val isPureTypeContainer =
            rawName == "Option" ||
                rawName == "Result" ||
                rawName in activeRules().typeRulesByName
        val rawArgsList = angle.args.toList()
        rawArgsList.mapNotNull {
            emitter.renderGenericArgument(it, selfTypeName, allowConstArgDrop = !isPureTypeContainer)
        }
    }
    var externalQualifiedOverride: String? = null
    var prefixQualifier: String = ""

    val isPrimitivePrefix: Boolean =
        rawSegments.size == 1 ||
            rawSegments.dropLast(1).all {
                val p = it.ident.toString()
                p in IGNORED_PATH_PREFIXES || p == "primitive"
            }

    fun renderedAngleTypeArgs(): List<String> = cachedRenderedAngleArgs

    fun resolvePrefixAndQualification() {
        val firstClean =
            rawSegments
                .firstOrNull()
                ?.ident
                ?.toString()
                ?.removePrefix("r#")
        val skipStdlibCrossLookup =
            firstClean in STDLIB_CRATE_ROOTS &&
                rawName in STDLIB_EARLY_RULE_OWNED_TYPES
        val crossTarget =
            if (!skipStdlibCrossLookup && rawSegments.size >= 2 && rawSegments.dropLast(1).all { it.arguments is PathArguments.None }) {
                emitter.resolveCrossModulePathTarget(rawSegments.map { it.ident.toString() }, inTypePosition = true)
            } else {
                null
            }
        if (crossTarget != null) {
            val (resolvedSym, trailing) = crossTarget
            val boundHead = emitter.bindOrQualifyResolvedCrossSymbol(resolvedSym)
            if (trailing.isEmpty()) {
                externalQualifiedOverride = boundHead
                prefixQualifier = ""
            } else {
                val midPrefix = trailing.dropLast(1).map(::rustTypeIdentToKotlin)
                prefixQualifier = (listOf(boundHead) + midPrefix).joinToString(".") + "."
            }
            return
        }
        val prefixSegments =
            rawSegments
                .dropLast(1)
                .map { it.ident.toString() }
                .filter {
                    it !in IGNORED_PATH_PREFIXES &&
                        it !in STDLIB_PRELUDE_REEXPORT_MODULES &&
                        it !in emitter.inspector.localInlineModuleNames &&
                        (it.first().isUpperCase() || (emitter.scopeBuilder.isImportedModuleInScope(it) && !emitter.isSuppressedStdlibModuleAlias(it)))
                }.map {
                    if (it.first().isUpperCase()) {
                        rustTypeIdentToKotlin(it)
                    } else {
                        emitter.scopeBuilder.resolveModuleBinding(it)?.kotlinName ?: rustModuleIdentToKotlin(it)
                    }
                }
        prefixQualifier = if (prefixSegments.isNotEmpty()) prefixSegments.joinToString(".") + "." else ""
    }

    fun renderNominalOrTraitTypePath(): String {
        val mappedRawBaseIdent = rustTypeIdentToKotlin(rawName)
        val ktBaseIdent =
            if (rawSegments.size == 1 && prefixQualifier.isEmpty() && externalQualifiedOverride == null) {
                emitter.samePackageUseRenames[mappedRawBaseIdent] ?: mappedRawBaseIdent
            } else {
                mappedRawBaseIdent
            }
        if (ktBaseIdent !in emitter.inspector.declaredTypeNames) {
            emitter.headerContext.crateAssocProjectingTypeAliases[ktBaseIdent]?.let { assocTarget ->
                return assocTarget
            }
        }
        if (rawSegments.size == 1 &&
            prefixQualifier.isEmpty() &&
            externalQualifiedOverride == null &&
            ktBaseIdent in KOTLIN_STDLIB_SHADOWED_IMPORTS &&
            ktBaseIdent !in emitter.inspector.declaredTypeNames &&
            lastSeg.arguments is PathArguments.None
        ) {
            val shadowedAliasTarget = emitter.inspector.typeAliasTargets[ktBaseIdent]
            val targetLeaf = (shadowedAliasTarget?.let(::unwrapSynType) as? SynType.Path)?.path?.lastKotlinTypeName()
            if (shadowedAliasTarget != null && targetLeaf != ktBaseIdent) {
                return emitter.renderType(shadowedAliasTarget, selfTypeName)
            }
        }
        qualifyEnumVariantShadowedOuterTypeIfNeeded(ktBaseIdent)
        bindSameCrateSubpackageSymbolIfNeeded(ktBaseIdent)

        val traitDecl = emitter.lookupDeclaredTraitAst(ktBaseIdent, path)
        val crateTraitPkg =
            if (traitDecl != null && prefixQualifier.isEmpty() && externalQualifiedOverride == null) {
                emitter.importedSimpleNameToPkg[ktBaseIdent]?.takeUnless { it.startsWith("kotlin") }
                    ?: emitter.resolveCrateSubpackageTargetPkg(ktBaseIdent)
            } else {
                null
            }
        val mappedBase =
            when {
                rawName == "Self" -> selfTypeName ?: "Any"
                externalQualifiedOverride != null -> externalQualifiedOverride!!
                traitDecl != null &&
                    prefixQualifier.isEmpty() &&
                    ktBaseIdent in KOTLIN_BUILTIN_VALUE_TYPE_NAMES &&
                    ktBaseIdent !in emitter.inspector.declaredTypeNames ->
                    if (emitter.currentBoundedTypeName != null && ktBaseIdent in emitter.activeTypeParamNames && crateTraitPkg != null) {
                        "$crateTraitPkg.$ktBaseIdent"
                    } else {
                        ktBaseIdent
                    }
                prefixQualifier.isEmpty() && ktBaseIdent in KOTLIN_BUILTIN_VALUE_TYPE_NAMES && ktBaseIdent !in emitter.inspector.declaredTypeNames ->
                    emitter.kotlinBuiltinTypeName(ktBaseIdent)
                else -> prefixQualifier + ktBaseIdent
            }
        val isCoreOpsName =
            ktBaseIdent in CORE_OPS_BINARY_TRAITS ||
                ktBaseIdent in CORE_OPS_UNARY_OUTPUT_TRAITS ||
                ktBaseIdent in CORE_OPS_ASSIGN_TRAITS
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        val selfOpsSubpkg = emitter.resolveBestSubpackageForSymbol(ktBaseIdent)
        val isExternalCoreOps =
            traitDecl == null &&
                ktBaseIdent !in emitter.inspector.declaredTypeNames &&
                isCoreOpsName &&
                (
                    (prefixQualifier.isEmpty() && externalQualifiedOverride == null && (selfOpsSubpkg == null || selfOpsSubpkg.startsWith("ops"))) ||
                        emitter.importedSimpleNameToPkg[ktBaseIdent]?.startsWith("$coreNs.ops") == true ||
                        prefixQualifier == "ops." ||
                        prefixQualifier.endsWith(".ops.")
                )
        val bounded = emitter.currentBoundedTypeName
        val opsDefaultRhs = bounded ?: selfTypeName ?: "Any?"
        val traitGenerics = traitDecl?.generics
        val rawTraitParams = traitGenerics?.params?.toList().orEmpty()
        val declaredTypeParams = rawTraitParams.filterIsInstance<GenericParam.TypeParam>()
        val lookupAssocs = emitter.lookupTraitDefaultlessAssocTypes(ktBaseIdent, path)
        val effectiveLookupAssocs =
            when {
                lookupAssocs.isNotEmpty() -> lookupAssocs
                isExternalCoreOps && (ktBaseIdent in CORE_OPS_BINARY_TRAITS || ktBaseIdent in CORE_OPS_UNARY_OUTPUT_TRAITS) -> listOf("Output")
                else -> emptyList()
            }
        if (isExternalCoreOps &&
            prefixQualifier.isEmpty() &&
            externalQualifiedOverride == null &&
            ktBaseIdent !in emitter.importedSimpleNameToPkg &&
            !emitter.headerContext.rawAbiMode &&
            "core" in emitter.headerContext.crateNamespaces
        ) {
            val coreExtPkgs = emitter.headerContext.externalCrateSymbolPackages["core"]
            val extCoreOpsPkg = coreExtPkgs?.get(ktBaseIdent)?.firstOrNull()
            val selfCoreOpsPkg = selfOpsSubpkg?.let { if (it.isEmpty()) coreNs else "$coreNs.$it" }
            val opsFqcn =
                when {
                    extCoreOpsPkg != null -> "$extCoreOpsPkg.$ktBaseIdent"
                    selfCoreOpsPkg != null -> "$selfCoreOpsPkg.$ktBaseIdent"
                    else -> "$coreNs.ops.$ktBaseIdent"
                }
            CoreIntrinsicLowering.registerCoreImport(emitter, opsFqcn)
        }
        if (prefixQualifier.isEmpty() && externalQualifiedOverride == null) {
            emitter.tryRegisterExternalStdSymbolImport(ktBaseIdent)
        }

        return when (val args = lastSeg.arguments) {
            is PathArguments.None ->
                renderUnparameterizedPathArgs(mappedBase, ktBaseIdent, traitDecl, isExternalCoreOps, opsDefaultRhs, bounded, declaredTypeParams, effectiveLookupAssocs)
            is PathArguments.AngleBracketed ->
                renderAngleBracketedPathArgs(args, mappedBase, ktBaseIdent, coreNs, traitDecl, isExternalCoreOps, opsDefaultRhs, bounded, declaredTypeParams, effectiveLookupAssocs)
            is PathArguments.Parenthesized -> {
                val inputs = args.inputs.toList().joinToString(", ") { emitter.renderType(it.ty, selfTypeName) }
                val out = extractReturnSynType(args.output)?.let { emitter.renderType(it, selfTypeName) } ?: "Unit"
                "($inputs) -> $out"
            }
        }
    }

    private fun qualifyEnumVariantShadowedOuterTypeIfNeeded(ktBaseIdent: String) {
        if (rawSegments.size != 1 ||
            prefixQualifier.isNotEmpty() ||
            externalQualifiedOverride != null ||
            rawName == "Self" ||
            ktBaseIdent == selfTypeName?.headKotlinTypePath() ||
            ktBaseIdent !in emitter.activeEnclosingEnumVariantNames ||
            ktBaseIdent in emitter.activeTypeParamNames ||
            rawName in PRIMITIVE_TYPE_NAMES
        ) {
            return
        }
        val outerPkg =
            emitter.importedSimpleNameToPkg[ktBaseIdent]
                ?: emitter.scopeBuilder
                    .resolveModuleBinding(rawName)
                    ?.takeIf { !it.isModuleImport }
                    ?.importedPath
                    ?.substringBeforeLast('.', missingDelimiterValue = "")
                    ?.takeIf { it.isNotEmpty() }
                ?: emitter.headerContext.packageName?.takeIf {
                    it.isNotEmpty() &&
                        (ktBaseIdent in emitter.inspector.declaredTypeNames || ktBaseIdent in emitter.headerContext.moduleDeclaredTypeNames)
                }
                ?: emitter.resolveBestSubpackageForSymbol(ktBaseIdent)?.let { sub ->
                    emitter.currentNamespacePrefix()?.let { ns -> if (sub.isEmpty()) ns else "$ns.$sub" }
                }
                ?: emitter.headerContext.externalCrateSymbolPackages.values.firstNotNullOfOrNull { symMap ->
                    symMap[ktBaseIdent]?.firstOrNull()
                }
        val normalizedOuterPkg =
            if (ktBaseIdent == "String" &&
                outerPkg != null &&
                (outerPkg == "alloc.string" || outerPkg == "std.string" || outerPkg.endsWith(".alloc.string") || outerPkg.endsWith(".std.string"))
            ) {
                "kotlin"
            } else {
                outerPkg
            }
        if (!normalizedOuterPkg.isNullOrEmpty()) {
            externalQualifiedOverride = "$normalizedOuterPkg.$ktBaseIdent"
        }
    }

    private fun bindSameCrateSubpackageSymbolIfNeeded(ktBaseIdent: String) {
        val twoSegModulePrefix =
            if (rawSegments.size == 2) {
                val modRaw = rawSegments[0].identText()
                if (modRaw.firstOrNull()?.isLowerCase() == true) {
                    rustModuleIdentToKotlin(modRaw)
                } else {
                    null
                }
            } else {
                null
            }
        if (prefixQualifier.isNotEmpty() ||
            externalQualifiedOverride != null ||
            rawSegments.size > 2 ||
            rawName == "Self" ||
            (!isPrimitivePrefix && twoSegModulePrefix == null) ||
            ktBaseIdent in emitter.inspector.declaredTypeNames ||
            ktBaseIdent in emitter.activeTypeParamNames ||
            ktBaseIdent in emitter.inspector.enumVariantSimpleNames ||
            ktBaseIdent in emitter.inspector.importedEnumVariantSimpleNames ||
            (ktBaseIdent in KOTLIN_STDLIB_SHADOWED_IMPORTS && rawName != "Float" && !(ktBaseIdent == "Iterator" && emitter.hasCrateDeclaredTrait("Iterator"))) ||
            emitter.headerContext.crateSymbolSubpackages.isEmpty()
        ) {
            return
        }
        val nsPrefix = emitter.currentNamespacePrefix() ?: return
        val globBoundSubpkg = if (rawSegments.size == 1) emitter.resolveGlobImportedSubpackage(rawName, ktBaseIdent) else null
        // A lone capital that no import brings in is a type parameter, not whichever crate type shares its name.
        if (globBoundSubpkg == null && ktBaseIdent.length == 1 && ktBaseIdent[0] in 'A'..'Z') return
        val explicitBoundPkg =
            if (rawSegments.size == 1) {
                emitter.scopeBuilder
                    .resolveModuleBinding(rawName)
                    ?.takeIf { !it.isModuleImport }
                    ?.importedPath
                    ?.substringBeforeLast('.', missingDelimiterValue = "")
                    ?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
        // A lexical import from another crate wins over an unqualified name in this crate's index.
        if (explicitBoundPkg != null && explicitBoundPkg != nsPrefix && !explicitBoundPkg.startsWith("$nsPrefix.")) return
        val existingImportedPkg = emitter.importedSimpleNameToPkg[ktBaseIdent]
        if (rawSegments.size == 1 &&
            existingImportedPkg != null &&
            existingImportedPkg != nsPrefix &&
            !existingImportedPkg.startsWith("$nsPrefix.")
        ) {
            return
        }
        val targetPkg =
            explicitBoundPkg ?: run {
                val bestSubpkg =
                    if (twoSegModulePrefix != null) {
                        val cands = emitter.headerContext.crateSymbolSubpackages[ktBaseIdent].orEmpty()
                        emitter.resolveBestSubpackageAmong(
                            cands.filter { it == twoSegModulePrefix || it.startsWith("$twoSegModulePrefix.") },
                        ) ?: emitter.resolveBestSubpackageForSymbol(ktBaseIdent)
                    } else {
                        globBoundSubpkg ?: emitter.resolveBestSubpackageForSymbol(ktBaseIdent)
                    } ?: return
                if (bestSubpkg.isEmpty()) nsPrefix else "$nsPrefix.$bestSubpkg"
            }
        if (targetPkg.isEmpty() || targetPkg == emitter.headerContext.packageName) return
        val collidedPkg = emitter.importedSimpleNameToPkg[ktBaseIdent]
        if (collidedPkg != null && collidedPkg != targetPkg) {
            externalQualifiedOverride = "$targetPkg.$ktBaseIdent"
        } else {
            emitter.importedSimpleNameToPkg[ktBaseIdent] = targetPkg
            emitter.extraTypePathImports += "import $targetPkg.$ktBaseIdent"
        }
    }

    private fun renderUnparameterizedPathArgs(
        mappedBase: String,
        ktBaseIdent: String,
        traitDecl: Item.Trait?,
        isExternalCoreOps: Boolean,
        opsDefaultRhs: String,
        bounded: String?,
        declaredTypeParams: List<GenericParam.TypeParam>,
        effectiveLookupAssocs: List<String>,
    ): String {
        if (isExternalCoreOps) {
            when (ktBaseIdent) {
                in CORE_OPS_BINARY_TRAITS ->
                    return if (emitter.suppressTraitAssocPlaceholders) "$mappedBase<$opsDefaultRhs>" else "$mappedBase<$opsDefaultRhs, Any?>"
                in CORE_OPS_UNARY_OUTPUT_TRAITS ->
                    return if (emitter.suppressTraitAssocPlaceholders) mappedBase else "$mappedBase<Any?>"
                in CORE_OPS_ASSIGN_TRAITS ->
                    return "$mappedBase<$opsDefaultRhs>"
            }
        }
        val isSameCrateForDefaults =
            prefixQualifier.isEmpty() &&
                (
                    externalQualifiedOverride == null ||
                        run {
                            val ext = externalQualifiedOverride!!
                            val ns = emitter.currentNamespacePrefix()
                            if ('.' in ext) {
                                ns != null && ext.startsWith("$ns.")
                            } else {
                                val pkg = emitter.importedSimpleNameToPkg[ext]
                                pkg == null || ns == null || pkg == ns || pkg.startsWith("$ns.")
                            }
                        }
                )
        val sameFileOwnerDefaults =
            if (traitDecl == null &&
                isSameCrateForDefaults &&
                declaredTypeParams.isEmpty() &&
                ktBaseIdent != selfTypeName?.headKotlinTypePath() &&
                ktBaseIdent in emitter.inspector.attachableGenericsByName
            ) {
                val ownerTypeParams =
                    emitter.inspector.attachableGenericsByName[ktBaseIdent]
                        ?.params
                        ?.toList()
                        .orEmpty()
                        .filterIsInstance<GenericParam.TypeParam>()
                if (ownerTypeParams.isNotEmpty() && ownerTypeParams.all { it.default != null }) {
                    ownerTypeParams.mapNotNull { gp ->
                        gp.default?.type?.let { emitter.renderType(it, selfTypeName = bounded ?: selfTypeName) }
                    }
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }
        val defaultedParams =
            declaredTypeParams
                .mapNotNull { gp ->
                    gp.default?.type?.let { emitter.renderType(it, selfTypeName = bounded ?: selfTypeName) }
                }.ifEmpty {
                    sameFileOwnerDefaults
                }.ifEmpty {
                    if (traitDecl == null &&
                        isSameCrateForDefaults &&
                        ktBaseIdent !in emitter.activeTypeParamNames &&
                        !emitter.hasCrateDeclaredTrait(ktBaseIdent)
                    ) {
                        emitter.resolveCrateOwnerDefaultTypeArgs(externalQualifiedOverride ?: ktBaseIdent, emptyList()).orEmpty()
                    } else {
                        emptyList()
                    }
                }
        val typeArgs =
            buildList {
                addAll(defaultedParams)
                if (bounded != null && emitter.isSelfParameterizedTraitName(ktBaseIdent)) {
                    val useStarSelf =
                        emitter.allowStarSelfProjection &&
                            bounded in emitter.activeTypeParamNames &&
                            emitter.isStarProjectableSelfBoundTrait(ktBaseIdent, traitDecl)
                    add(if (useStarSelf) "*" else bounded)
                } else if (bounded == null &&
                    !emitter.suppressTraitAssocPlaceholders &&
                    emitter.isSelfParameterizedTraitName(ktBaseIdent) &&
                    defaultedParams.isEmpty() &&
                    effectiveLookupAssocs.isEmpty() &&
                    ktBaseIdent !in emitter.activeTypeParamNames
                ) {
                    add("*")
                }
                for (assocKt in effectiveLookupAssocs) {
                    val boundAssocOverride =
                        bounded?.let { tp ->
                            val syn = emitter.currentTypeParamAssocBindings[tp]?.get(assocKt)
                            val singleRaw = syn?.let { singleUnqualifiedPathIdent(unwrapSynType(it)) }
                            val singleKt = singleRaw?.let(::rustTypeIdentToKotlin)
                            if (singleKt != null && singleKt in emitter.activeTypeParamNames && singleKt != assocKt) {
                                singleKt
                            } else {
                                null
                            }
                        }
                    val resolvedAssoc = boundAssocOverride ?: emitter.resolveLiftedAssocParamName(bounded, assocKt)
                    if (boundAssocOverride != null) {
                        add(boundAssocOverride)
                    } else if (shouldStarProjectAssociatedArgument(bounded, resolvedAssoc ?: assocKt)) {
                        add("*")
                    } else if (resolvedAssoc != null && !emitter.suppressTraitAssocPlaceholders) {
                        add(resolvedAssoc)
                    } else if (bounded != null && !emitter.suppressTraitAssocPlaceholders) {
                        add("Any?")
                    }
                }
            }
        return if (typeArgs.isEmpty()) mappedBase else "$mappedBase<${typeArgs.joinToString(", ")}>"
    }

    private fun renderAngleBracketedPathArgs(
        args: PathArguments.AngleBracketed,
        mappedBase: String,
        ktBaseIdent: String,
        coreNs: String,
        traitDecl: Item.Trait?,
        isExternalCoreOps: Boolean,
        opsDefaultRhs: String,
        bounded: String?,
        declaredTypeParams: List<GenericParam.TypeParam>,
        effectiveLookupAssocs: List<String>,
    ): String {
        val declaredTraitAssocs =
            if (effectiveLookupAssocs.isNotEmpty() || ktBaseIdent in emitter.inspector.declaredTypeNames || isExternalCoreOps) {
                effectiveLookupAssocs
            } else {
                null
            }
        val rawArgList = args.args.toList()
        if (traitDecl != null ||
            isExternalCoreOps ||
            (bounded != null && emitter.isSelfParameterizedTraitName(ktBaseIdent) && effectiveLookupAssocs.isNotEmpty())
        ) {
            val explicitPositionalArgs =
                rawArgList
                    .filter { it !is GenericArgument.AssocTypeArg && it !is GenericArgument.LifetimeArg }
                    .mapNotNull { emitter.renderGenericArgument(it, selfTypeName) }
                    .toMutableList()
            val explicitAssocByName = linkedMapOf<String, String>()
            for (ga in rawArgList) {
                if (ga is GenericArgument.AssocTypeArg) {
                    val assocKt = rustTypeIdentToKotlin(ga.assoc.ident.toString())
                    if (declaredTraitAssocs == null || assocKt in declaredTraitAssocs) {
                        explicitAssocByName[assocKt] = emitter.renderType(ga.assoc.ty, selfTypeName)
                    }
                }
            }
            if (isExternalCoreOps) {
                if ((ktBaseIdent in CORE_OPS_BINARY_TRAITS || ktBaseIdent in CORE_OPS_ASSIGN_TRAITS) && explicitPositionalArgs.isEmpty()) {
                    explicitPositionalArgs += opsDefaultRhs
                }
            } else if (declaredTypeParams.isNotEmpty() && explicitPositionalArgs.size < declaredTypeParams.size) {
                for (idx in explicitPositionalArgs.size until declaredTypeParams.size) {
                    val defTy = declaredTypeParams[idx].default?.type ?: break
                    val given = declaredTypeParams.map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }.zip(explicitPositionalArgs).toMap()
                    explicitPositionalArgs += substituteTypeParamsLexical(emitter.renderType(defTy, selfTypeName = bounded ?: selfTypeName), given)
                }
            }
            val finalAssocs =
                effectiveLookupAssocs.mapNotNull { assocKt ->
                    explicitAssocByName[assocKt]
                        ?: run {
                            val resolvedAssoc = emitter.resolveLiftedAssocParamName(bounded, assocKt)
                            when {
                                shouldStarProjectAssociatedArgument(bounded, resolvedAssoc ?: assocKt) -> "*"
                                resolvedAssoc != null && !emitter.suppressTraitAssocPlaceholders -> resolvedAssoc
                                !emitter.suppressTraitAssocPlaceholders && (bounded != null || isExternalCoreOps) -> "Any?"
                                else -> null
                            }
                        }
                }
            val typeArgs =
                buildList {
                    addAll(explicitPositionalArgs)
                    if (bounded != null && emitter.isSelfParameterizedTraitName(ktBaseIdent)) {
                        val useStarSelf =
                            emitter.allowStarSelfProjection &&
                                bounded in emitter.activeTypeParamNames &&
                                emitter.isStarProjectableSelfBoundTrait(ktBaseIdent, traitDecl)
                        add(if (useStarSelf) "*" else bounded)
                    } else if (bounded == null &&
                        !emitter.suppressTraitAssocPlaceholders &&
                        emitter.isSelfParameterizedTraitName(ktBaseIdent) &&
                        ktBaseIdent !in emitter.activeTypeParamNames
                    ) {
                        add("*")
                    }
                    addAll(finalAssocs)
                    addAll(emitter.sourceAssociatedArguments(path, selfTypeName))
                }
            return if (typeArgs.isEmpty()) mappedBase else "$mappedBase<${typeArgs.joinToString(", ")}>"
        }

        val filteredArgs =
            rawArgList.filter { ga ->
                ga !is GenericArgument.AssocTypeArg ||
                    (declaredTraitAssocs == null && ktBaseIdent !in setOf("TrustedLen", "FusedIterator")) ||
                    (declaredTraitAssocs != null && rustTypeIdentToKotlin(ga.assoc.ident.toString()) in declaredTraitAssocs)
            }
        val rawSegNames = rawSegments.map { it.ident.toString().removePrefix("r#") }
        val explicitArgs = filteredArgs.mapNotNull { emitter.renderGenericArgument(it, selfTypeName) }
        val rawTypeArgs = rawArgList.filterIsInstance<GenericArgument.TypeArg>()
        if (ktBaseIdent == "Atomic" &&
            "Atomic" !in emitter.inspector.declaredTypeNames &&
            !emitter.headerContext.rawAbiMode &&
            "core" in emitter.headerContext.crateNamespaces &&
            rawTypeArgs.size == 1
        ) {
            resolveConcreteStdlibAtomicSimpleName(rawTypeArgs[0].type, explicitArgs.firstOrNull())?.let {
                return emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.sync.atomic.$it")
            }
        }
        val explicitAssocNames =
            rawArgList
                .filterIsInstance<GenericArgument.AssocTypeArg>()
                .mapTo(hashSetOf()) { rustTypeIdentToKotlin(it.assoc.ident.toString()) }
        val defaultedArgs = emitter.appendStdlibDefaultTypeArgsIfNeeded(mappedBase, rawName, rawSegNames, explicitArgs, selfTypeName)
        val extraAssocs =
            emitter
                .lookupTraitDefaultlessAssocTypes(ktBaseIdent, path)
                .mapNotNull { assocKt ->
                    if (assocKt in explicitAssocNames) return@mapNotNull null
                    val resolved = emitter.resolveLiftedAssocParamName(bounded, assocKt) ?: return@mapNotNull null
                    resolved.takeIf { it !in explicitArgs }
                }
        val typeArgs = defaultedArgs + extraAssocs + emitter.sourceAssociatedArguments(path, selfTypeName)
        return if (typeArgs.isEmpty()) mappedBase else "$mappedBase<${typeArgs.joinToString(", ")}>"
    }

    private fun shouldStarProjectAssociatedArgument(bounded: String?, associated: String): Boolean {
        if (bounded == null) return false
        if (bounded == associated) return true
        if (bounded in emitter.currentTraitAssocParamNames && associated !in projectedAssociatedNames) {
            val ownedByBounded =
                emitter.currentAssocParamNameByOwner.entries.any { (key, liftedName) ->
                    liftedName == associated && key.first == bounded
                }
            val ownedByOtherParam =
                !ownedByBounded &&
                    emitter.currentAssocParamNameByOwner.entries.any { (key, liftedName) ->
                        liftedName == associated && key.first != bounded
                    }
            if ((associated !in emitter.activeTypeParamNames && associated !in emitter.currentTraitAssocParamNames) || ownedByOtherParam) {
                return true
            }
        }
        return false
    }
}

internal abstract class TypePathLoweringRule {
    abstract fun tryRender(ctx: TypePathLoweringContext): String?
}

private object SelfAndTypeParamPathRule : TypePathLoweringRule() {
    override fun tryRender(ctx: TypePathLoweringContext): String? {
        val emitter = ctx.emitter
        val segs = ctx.rawSegments
        if (segs.size >= 2 && segs[0].ident.toString() == "Self") {
            val assocIdent = segs.last().ident.toString()
            val assocTy = emitter.currentImplAssocTypes[assocIdent]
            if (assocTy != null) {
                val prev = emitter.currentImplAssocTypes
                emitter.currentImplAssocTypes = prev - assocIdent
                return try {
                    emitter.renderType(assocTy, ctx.selfTypeName)
                } finally {
                    emitter.currentImplAssocTypes = prev
                }
            }
            val assocKt = rustTypeIdentToKotlin(assocIdent)
            val selfBase = ctx.selfTypeName?.headKotlinTypePath()
            if (selfBase != null &&
                selfBase !in emitter.inspector.declaredTraitsByName &&
                selfBase !in emitter.activeTypeParamNames &&
                assocKt !in emitter.activeTypeParamNames &&
                assocKt !in emitter.currentTraitAssocParamNames
            ) {
                emitter.inspector.ownerAssocTypes[selfBase]?.let { map ->
                    (map[assocKt] ?: map[assocIdent])?.let { ownerAssocSyn ->
                        val cycleKey = selfBase to assocKt
                        if (emitter.activeQSelfAssocResolutions.add(cycleKey)) {
                            val prevAssoc = emitter.currentImplAssocTypes
                            emitter.currentImplAssocTypes = emptyMap()
                            return try {
                                val selfParsedArgs =
                                    ctx.selfTypeName
                                        .removeSuffix("?")
                                        .trim()
                                        .asKotlinRenderedType()
                                        ?.typeArgs
                                        .orEmpty()
                                val selfFormalParams =
                                    if (selfParsedArgs.isNotEmpty()) {
                                        emitter.file.items
                                            .firstNotNullOfOrNull { item ->
                                                when (item) {
                                                    is Item.Struct if rustTypeIdentToKotlin(item.ident.cleanIdent()) == selfBase ->
                                                        item.generics.params.toList()
                                                    is Item.Enum if rustTypeIdentToKotlin(item.ident.cleanIdent()) == selfBase ->
                                                        item.generics.params.toList()
                                                    else -> null
                                                }
                                            }?.filterIsInstance<GenericParam.TypeParam>()
                                            ?.map { it.ident.cleanIdent() }
                                            .orEmpty()
                                    } else {
                                        emptyList()
                                    }
                                val formalToActualRendered =
                                    if (selfFormalParams.size == selfParsedArgs.size && selfFormalParams.isNotEmpty()) {
                                        selfFormalParams.zip(selfParsedArgs).toMap()
                                    } else {
                                        emptyMap()
                                    }
                                val unwrappedOwnerAssoc = unwrapSynType(ownerAssocSyn)
                                val projectedOwnerAndAssoc: Pair<String, String>? =
                                    if (formalToActualRendered.isNotEmpty() && unwrappedOwnerAssoc is SynType.Path) {
                                        val qself = unwrappedOwnerAssoc.qself
                                        val assocSegs = unwrappedOwnerAssoc.path.segments.toList()
                                        when {
                                            qself == null && assocSegs.size == 2 ->
                                                assocSegs[0].cleanIdent() to assocSegs[1].cleanIdent()
                                            qself != null && assocSegs.isNotEmpty() ->
                                                singleUnqualifiedPathIdent(unwrapSynType(qself.ty))?.let { it to assocSegs.last().cleanIdent() }
                                            else -> null
                                        }
                                    } else {
                                        null
                                    }
                                val resolvedDirectProjected =
                                    if (projectedOwnerAndAssoc != null) {
                                        val (rawFormalOwner, rawProjAssoc) = projectedOwnerAndAssoc
                                        val actualOwnerRendered = formalToActualRendered[rawFormalOwner]?.trim()
                                        val projAssocKt = rustTypeIdentToKotlin(rawProjAssoc)
                                        if (actualOwnerRendered != null && actualOwnerRendered.isNotEmpty()) {
                                            val projOwnerHead = actualOwnerRendered.headKotlinTypePath().simpleKotlinTypeName()
                                            if (projOwnerHead !in emitter.activeTypeParamNames) {
                                                val fromSourceAssoc =
                                                    renderedKotlinTypeToSynType(actualOwnerRendered)
                                                        ?.let { emitter.sourceAssociatedBinding(it, rawProjAssoc) }
                                                        ?.let { emitter.renderType(it, ctx.selfTypeName) }
                                                fromSourceAssoc ?: run {
                                                    val target =
                                                        emitter.scopedAbiKeysForRenderedType(projOwnerHead).firstNotNullOfOrNull {
                                                            emitter.headerContext.crateOwnerAssocTypeTargets[it]?.get(projAssocKt)
                                                        } ?: emitter.headerContext.crateOwnerAssocTypeTargets[projOwnerHead]?.get(projAssocKt)
                                                    target?.let { emitter.renderAssociatedTypeTarget(it, actualOwnerRendered) }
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
                                val substitutedSyn =
                                    if (resolvedDirectProjected == null && formalToActualRendered.isNotEmpty()) {
                                        val argMap =
                                            formalToActualRendered.entries
                                                .mapNotNull { (formal, actual) ->
                                                    renderedKotlinTypeToSynType(actual)?.let { formal to it }
                                                }.toMap()
                                        if (argMap.isNotEmpty()) substituteSourceType(ownerAssocSyn, argMap) else ownerAssocSyn
                                    } else {
                                        ownerAssocSyn
                                    }
                                resolvedDirectProjected ?: emitter.renderType(substitutedSyn, ctx.selfTypeName)
                            } finally {
                                emitter.currentImplAssocTypes = prevAssoc
                                emitter.activeQSelfAssocResolutions.remove(cycleKey)
                            }
                        }
                    }
                }
            }
            if (selfBase != null && emitter.enumOwnerContainsVariant(selfBase, assocKt)) {
                return "$selfBase.$assocKt"
            }
            return selfBase?.let { emitter.currentAssocParamNameByOwner[it to assocKt] } ?: assocKt
        }
        if (segs.size == 1 && segs[0].arguments is PathArguments.None) {
            val singleKt = rustTypeIdentToKotlin(segs[0].ident.toString())
            emitter.substitutedTypeParamTypes[singleKt]?.let { return it }
            emitter.renamedTypeParamIdentifiers[singleKt]?.let { return it }
        }
        if (segs.size == 2 &&
            segs[0].arguments is PathArguments.None &&
            rustTypeIdentToKotlin(segs[0].ident.toString()) in emitter.activeTypeParamNames
        ) {
            val ownerKt = rustTypeIdentToKotlin(segs[0].ident.toString())
            val assocKt = rustTypeIdentToKotlin(segs[1].ident.toString())
            if (assocKt == "IntoIter" &&
                !emitter.hasCrateDeclaredTrait("IntoIterator") &&
                (ownerKt to assocKt) !in emitter.currentAssocParamNameByOwner
            ) {
                val itemTy =
                    emitter.currentTypeParamBoundTraitPaths[ownerKt].orEmpty().firstNotNullOfOrNull { bp ->
                        val lastSeg = bp.segments.toList().lastOrNull()
                        if (lastSeg?.cleanIdent() == "IntoIterator") {
                            (lastSeg.arguments as? PathArguments.AngleBracketed)
                                ?.args
                                ?.toList()
                                ?.filterIsInstance<GenericArgument.AssocTypeArg>()
                                ?.firstOrNull { it.assoc.ident.cleanIdent() == "Item" }
                                ?.assoc
                                ?.ty
                                ?.let { emitter.renderType(it, ctx.selfTypeName).trim() }
                        } else {
                            null
                        }
                    }
                if (!itemTy.isNullOrEmpty()) return "Iterator<$itemTy>"
            }
            return emitter.currentAssocParamNameByOwner[ownerKt to assocKt] ?: assocKt
        }
        if (ctx.rawName == "PhantomData" && "PhantomData" !in emitter.inspector.declaredTypeNames) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            val bound = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.marker.PhantomData")
            val args = ctx.renderedAngleTypeArgs()
            return if (args.isNotEmpty()) "$bound<${args.joinToString(", ")}>" else "$bound<Unit>"
        }
        return null
    }
}

/**
 * Returns the fully-qualified `core::fmt::Formatter` class path when the transliterated `core` crate declares it
 * (either in the current crate or in scanned sibling `core` metadata), so `fmt::Formatter` resolves to the real
 * declaration instead of the `StringBuilder` lowering used against runtimes that do not declare it.
 */
internal fun KotlinJ2KEmitter.declaredCoreFmtFormatterPath(): String? {
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val inCoreCrate = headerContext.packageName?.let { it == coreNs || it.startsWith("$coreNs.") } == true
    val declaredHere = inCoreCrate && headerContext.crateSymbolSubpackages["Formatter"]?.contains("fmt") == true
    val declaredExternally = externalCrateSymbolPackages("core", "Formatter").any { it == "$coreNs.fmt" }
    return if (declaredHere || declaredExternally) "$coreNs.fmt.Formatter" else null
}

private fun KotlinJ2KEmitter.externalCrateSymbolPackages(crate: String, symbol: String): List<String> =
    headerContext.externalCrateSymbolPackages[crate]
        ?.get(symbol)
        ?.toList()
        .orEmpty()

private object StdlibFmtAndFfiTypePathRule : TypePathLoweringRule() {
    private val FMT_DEBUG_BUILDER_TYPES: Set<String>
        get() = activeRules().map("fmtDebugBuilderReturns").values.toSet()

    override fun tryRender(ctx: TypePathLoweringContext): String? {
        val emitter = ctx.emitter
        val rawName = ctx.rawName
        val fmtSegNames = ctx.rewrittenCleanSegs
        val attachedTraitSegs = emitter.currentAttachedImplTraitPath?.segments?.toList()
        val attachedTraitLast = attachedTraitSegs?.lastOrNull()?.ident?.toString()
        val isStdlibFmtModule =
            (
                fmtSegNames.size >= 3 &&
                    (
                        fmtSegNames[0] in STDLIB_CRATE_ROOTS ||
                            (
                                fmtSegNames[0] == "crate" &&
                                    emitter.headerContext.packageName?.startsWith("io.github.kotlinmania.rustlang.core") == true &&
                                    emitter.headerContext.packageName != "io.github.kotlinmania.rustlang.core.fmt"
                            )
                    ) &&
                    fmtSegNames[1] == "fmt"
            ) ||
                (
                    fmtSegNames.size == 2 &&
                        fmtSegNames[0] == "fmt" &&
                        (
                            emitter.scopeBuilder.resolveModuleBinding("fmt") != null ||
                                emitter.headerContext.rawAbiMode ||
                                emitter.headerContext.finalClasses ||
                                attachedTraitLast in FMT_TRAIT_NAMES
                        )
                )
        val coreFmtFormatter = emitter.declaredCoreFmtFormatterPath()
        if (isStdlibFmtModule) {
            when {
                rawName == "Formatter" -> return coreFmtFormatter?.let(emitter::bindOrQualifyResolvedCrossSymbol) ?: "StringBuilder"
                rawName == "Write" -> return "Appendable"
                rawName == "Error" -> {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                    return emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.fmt.Error")
                }
                rawName in FMT_DEBUG_BUILDER_TYPES && rawName !in emitter.inspector.declaredTypeNames ->
                    return rawName
            }
        }
        if (ctx.rawSegments.size == 1 && rawName == "Formatter" && "Formatter" !in emitter.inspector.declaredTypeNames) {
            val fmtImported =
                emitter.importedSimpleNameToPkg["Formatter"]?.endsWith(".fmt") == true ||
                    emitter.scopeBuilder.resolveModuleBinding("Formatter")?.importedPath?.let {
                        it.endsWith(".fmt.Formatter") || it == "fmt.Formatter"
                    } == true
            if (fmtImported) return coreFmtFormatter?.let(emitter::bindOrQualifyResolvedCrossSymbol) ?: "StringBuilder"
        }
        if (ctx.rawSegments.size == 1 && ctx.lastSeg.arguments is PathArguments.None) {
            if (rawName in FMT_DEBUG_BUILDER_TYPES && rawName !in emitter.inspector.declaredTypeNames) {
                return rawName
            }
        }
        if (!emitter.headerContext.rawAbiMode &&
            ctx.lastSeg.arguments is PathArguments.None &&
            rawName == "ThreadId" &&
            "ThreadId" !in emitter.inspector.declaredTypeNames
        ) {
            val stdNs = CoreIntrinsicLowering.resolveStdNamespace(emitter.headerContext)
            return emitter.bindOrQualifyResolvedCrossSymbol("$stdNs.thread.id.ThreadId")
        }
        if (emitter.headerContext.rawAbiMode || ctx.lastSeg.arguments !is PathArguments.None) return null

        val rawSegNames = ctx.rewrittenCleanSegs
        val symLeaf = rawSegNames.last()
        val isStdlibFfiModule =
            (rawSegNames.size == 3 && rawSegNames[0] in setOf("core", "std") && rawSegNames[1] == "ffi") ||
                (rawSegNames.size == 4 && rawSegNames[0] == "std" && rawSegNames[1] == "os" && rawSegNames[2] == "raw") ||
                (
                    rawSegNames.size == 2 && rawSegNames[0] in setOf("ffi", "raw") &&
                        run {
                            val imp = emitter.scopeBuilder.resolveModuleBinding(rawSegNames[0])?.importedPath
                            imp == null || imp.startsWith("core.") || imp.startsWith("std.") || imp.startsWith("alloc.")
                        }
                )
        val isAllocFfiCString = rawSegNames.size == 3 && rawSegNames[0] == "alloc" && rawSegNames[1] == "ffi" && symLeaf == "CString"
        val resolvedFfiImport =
            when {
                isAllocFfiCString || (isStdlibFfiModule && symLeaf == "CString") ->
                    emitter.resolveStdlibFfiSymbolImport("CString", isAllocCString = true)
                isStdlibFfiModule && symLeaf in CoreIntrinsicLowering.STDLIB_CORE_FFI_SYMBOLS ->
                    emitter.resolveStdlibFfiSymbolImport(symLeaf)
                else -> null
            } ?: return null
        return emitter.bindOrQualifyResolvedCrossSymbol(resolvedFfiImport)
    }
}

private object StdlibResultTypePathRule : TypePathLoweringRule() {
    override fun tryRender(ctx: TypePathLoweringContext): String? {
        val emitter = ctx.emitter
        if (emitter.headerContext.rawAbiMode || ctx.rawName != "Result") return null
        val rawSegNames = ctx.rewrittenCleanSegs
        val modHead = rawSegNames.getOrNull(rawSegNames.size - 2)
        val resolvedModImp = if (rawSegNames.size == 2 && modHead != null) emitter.scopeBuilder.resolveModuleBinding(modHead)?.importedPath else null
        if ("Ok" !in emitter.inspector.declaredTypeNames) {
            fun matchesCoreOrStdMod(expected: String): Boolean {
                val modIdx = rawSegNames.size - 2
                return (modIdx >= 0 && rawSegNames[modIdx] == expected && (modIdx == 0 || rawSegNames[modIdx - 1] in setOf("core", "std", "alloc", "crate"))) ||
                    resolvedModImp == expected ||
                    resolvedModImp == "core.$expected" ||
                    resolvedModImp == "std.$expected" ||
                    resolvedModImp == "alloc.$expected" ||
                    resolvedModImp == "crate.$expected" ||
                    resolvedModImp?.endsWith(".rustlang.core.$expected") == true ||
                    resolvedModImp?.endsWith(".rustlang.std.$expected") == true
            }
            val hasUnqualifiedFmtResultUse =
                rawSegNames == listOf("Result") &&
                    (
                        emitter.importedSimpleNameToPkg["Result"]?.endsWith(".fmt") == true ||
                            emitter.inspector.allUseItems.any { useItem ->
                                val leaves = mutableListOf<UseLeaf>()
                                collectUseLeaves(useItem.tree, emptyList(), leaves)
                                leaves.any { leaf ->
                                    leaf.alias == null &&
                                        !leaf.isSelfImport &&
                                        leaf.segments.lastOrNull()?.removePrefix("r#") == "Result" &&
                                        leaf.segments
                                            .dropLast(1)
                                            .lastOrNull()
                                            ?.removePrefix("r#") == "fmt"
                                }
                            }
                    )
            if (ctx.lastSeg.arguments is PathArguments.None &&
                (
                    (
                        rawSegNames.size >= 2 &&
                            matchesCoreOrStdMod("fmt") &&
                            ("Result" !in emitter.inspector.declaredTypeNames || rawSegNames.dropLast(1).lastOrNull() == "fmt" || resolvedModImp != null)
                    ) ||
                        (hasUnqualifiedFmtResultUse && "Result" !in emitter.inspector.declaredTypeNames)
                )
            ) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                val errRef = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.fmt.Error")
                val resName =
                    when {
                        emitter.hasDeclaredResultEnum() -> "Result"
                        "Result" in emitter.inspector.declaredTypeNames -> "$coreNs.result.Result"
                        else -> emitter.sourceResultName()
                    }
                return "$resName<Unit, $errRef>"
            }
            if (!emitter.hasDeclaredResultEnum() && ctx.lastSeg.arguments is PathArguments.AngleBracketed) {
                val isStdOrCoreResult = rawSegNames.size == 1 || matchesCoreOrStdMod("result") || (rawSegNames.size == 2 && modHead == "result")
                val argsList = ctx.renderedAngleTypeArgs()
                if (isStdOrCoreResult && argsList.size == 2 && (rawSegNames.size >= 2 || "Result" !in emitter.inspector.declaredTypeNames)) {
                    return if ("Result" in emitter.inspector.declaredTypeNames) {
                        "${CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)}.result.Result<${argsList.joinToString(", ")}>"
                    } else {
                        "${emitter.sourceResultName()}<${argsList.joinToString(", ")}>"
                    }
                }
            }
        }
        if ("Result" !in emitter.inspector.declaredTypeNames &&
            !emitter.hasDeclaredResultEnum() &&
            ctx.lastSeg.arguments is PathArguments.AngleBracketed
        ) {
            val typeArgs = ctx.renderedAngleTypeArgs()
            if (typeArgs.size == 1) {
                fun matchesStdCrateMod(expected: String): Boolean =
                    modHead == expected &&
                        (
                            (rawSegNames.size == 3 && rawSegNames[0] in setOf("std", "crate")) ||
                                (
                                    rawSegNames.size == 2 &&
                                        (
                                            resolvedModImp == null ||
                                                resolvedModImp.startsWith("std.") ||
                                                resolvedModImp.startsWith("crate.") ||
                                                resolvedModImp.endsWith(".rustlang.std.$expected") ||
                                                resolvedModImp.endsWith(".rustlang.core.$expected") ||
                                                emitter.headerContext.packageName?.startsWith("io.github.kotlinmania.rustlang.std") == true
                                        )
                                )
                        )
                val resName = emitter.sourceResultName()
                if (matchesStdCrateMod("io")) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                    val ioErr = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.io.error.Error")
                    return "$resName<${typeArgs[0]}, $ioErr>"
                }
                if (matchesStdCrateMod("thread")) {
                    return "$resName<${typeArgs[0]}, RustAny>"
                }
            }
        }
        return null
    }
}

private object StdlibContainerAndPrimitiveTypePathRule : TypePathLoweringRule() {
    private val builtinScalarMap: Map<String, String>
        get() = activeRules().map("builtinScalarTypes")

    override fun tryRender(ctx: TypePathLoweringContext): String? {
        val emitter = ctx.emitter
        val rawName = ctx.rawName
        val rawSegments = ctx.rawSegments
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
        val isAllocVecIntoIter =
            rawSegments.size >= 2 &&
                rawSegments.first().ident.toString() == "crate" &&
                (emitter.headerContext.packageName == allocNs || emitter.headerContext.packageName?.startsWith("$allocNs.") == true) &&
                rawName == "IntoIter" &&
                rawSegments.any { it.ident.toString() == "vec" } &&
                rawName !in emitter.inspector.declaredTypeNames
        val isCrateInsideCore =
            isAllocVecIntoIter ||
                (
                    rawSegments.size >= 2 &&
                        rawSegments.first().ident.toString() == "crate" &&
                        (emitter.headerContext.packageName == coreNs || emitter.headerContext.packageName?.startsWith("$coreNs.") == true) &&
                        rawSegments.drop(1).dropLast(1).all { it.ident.toString() in STDLIB_TYPE_PATH_PREFIXES } &&
                        rawName !in emitter.inspector.declaredTypeNames &&
                        emitter.headerContext.crateSymbolSubpackages[rustTypeIdentToKotlin(rawName)]
                            ?.none { pkg -> pkg.endsWith(".${rawSegments[rawSegments.size - 2].ident}") || pkg == "${rawSegments[rawSegments.size - 2].ident}.intoiter" } != false
                )
        if (!emitter.hasCrateDeclaredTrait("Iterator") &&
            rawName !in emitter.inspector.declaredTypeNames &&
            ctx.lastSeg.arguments is PathArguments.AngleBracketed &&
            (
                rawSegments.size == 1 ||
                    rawSegments.first().ident.toString() in STDLIB_CRATE_ROOTS ||
                    (rawSegments.size >= 2 && rawSegments[rawSegments.size - 2].ident.toString() == "iter")
            )
        ) {
            val rawAngleArgs = (ctx.lastSeg.arguments as PathArguments.AngleBracketed).args.toList()
            if (rawName == "Peekable" && rawAngleArgs.size == 2) {
                val firstTy = (rawAngleArgs[0] as? GenericArgument.TypeArg)?.type?.let(::unwrapSynType)
                val secondTy = (rawAngleArgs[1] as? GenericArgument.TypeArg)?.type
                if (firstTy is SynType.Infer && secondTy != null) {
                    val peekableName = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.iter.adapters.peekable.Peekable")
                    return "$peekableName<*, ${emitter.renderType(secondTy, ctx.selfTypeName)}>"
                }
            }
            if (rawName == "FlatMap" && rawAngleArgs.size == 3) {
                val firstTy = (rawAngleArgs[0] as? GenericArgument.TypeArg)?.type?.let(::unwrapSynType)
                val secondTy = (rawAngleArgs[1] as? GenericArgument.TypeArg)?.type?.let(::unwrapSynType)
                val thirdTy = (rawAngleArgs[2] as? GenericArgument.TypeArg)?.type
                if (firstTy is SynType.Infer && secondTy is SynType.Infer && thirdTy != null) {
                    val flatMapName = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.iter.adapters.flatten.FlatMap")
                    return "$flatMapName<*, *, ${emitter.renderType(thirdTy, ctx.selfTypeName)}>"
                }
            }
        }
        val isStdlibUnqualified =
            (ctx.prefixQualifier.isEmpty() && ctx.externalQualifiedOverride == null) ||
                rawSegments.dropLast(1).all { it.ident.toString() in STDLIB_TYPE_PATH_PREFIXES } ||
                isCrateInsideCore
        if (isStdlibUnqualified && ctx.lastSeg.arguments is PathArguments.AngleBracketed) {
            renderStdlibGenericType(ctx, emitter, rawName, rawSegments)?.let { return it }
        } else if (isStdlibUnqualified && ctx.lastSeg.arguments is PathArguments.None && rawName == "Vec" && rawName !in emitter.inspector.declaredTypeNames) {
            val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.Vec")
            CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.alloc.Global")
            return "Vec<*, Global>"
        }

        if (rawName == "TypeId" &&
            ctx.lastSeg.arguments is PathArguments.None &&
            "TypeId" !in emitter.inspector.declaredTypeNames &&
            emitter.isStdlibAnyPathSegments(rawSegments.map { it.ident.toString() })
        ) {
            return "RustTypeId"
        }

        if (!ctx.isPrimitivePrefix || ctx.lastSeg.arguments !is PathArguments.None) return null
        when {
            rawName == "f16" -> return "F16"
            rawName == "f32" -> return emitter.kotlinF32TypeName()
            rawName == "f128" -> return "F128"
            rawName == "char" && emitter.headerContext.scalarChar && "Char" !in emitter.inspector.declaredTypeNames -> {
                emitter.usesRustChar = true
                return "RustChar"
            }
        }
        if (rawName == "AnyObject" && emitter.isDeclaredInCurrentFileOrCrate(rawName)) return null
        builtinScalarMap[rawName]?.let { return emitter.kotlinBuiltinTypeName(it) }
        if (rawName == "c_void" &&
            !emitter.headerContext.rawAbiMode &&
            "CVoid" !in emitter.inspector.declaredTypeNames &&
            "CVoid" !in emitter.importedSimpleNameToPkg &&
            emitter.resolveBestSubpackageForSymbol("CVoid") == null
        ) {
            emitter.resolveStdlibFfiSymbolImport("c_void")?.let {
                CoreIntrinsicLowering.registerCoreImport(emitter, it)
            }
        }
        return null
    }

    private fun renderStdlibGenericType(
        ctx: TypePathLoweringContext,
        emitter: KotlinJ2KEmitter,
        rawName: String,
        rawSegments: List<PathSegment>,
    ): String? {
        val typeArgs = ctx.renderedAngleTypeArgs()
        if (rawName == "Option" && !emitter.hasDeclaredOptionEnum() && typeArgs.size == 1) {
            val inner = typeArgs[0]
            return if (emitter.requiresTaggedOptionForInnerType(inner)) {
                "${emitter.sourceOptionName()}<$inner>"
            } else {
                "$inner?"
            }
        }
        val segmentIdents = rawSegments.map { it.ident.toString() }
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
        val crateDeclaredTypes = emitter.headerContext.crateSymbolSubpackages.keys
        for (rule in activeRules().typeRulesByName[rawName].orEmpty()) {
            val rendered =
                rule.tryMatchAndRender(
                    rawName = rawName,
                    segmentIdents = segmentIdents,
                    typeArgs = typeArgs,
                    declaredTypeNames = emitter.inspector.declaredTypeNames,
                    crateDeclaredTypes = crateDeclaredTypes,
                    coreNs = coreNs,
                    allocNs = allocNs,
                    onImport = { CoreIntrinsicLowering.registerCoreImport(emitter, it) },
                )
            if (rendered != null) return rendered
        }
        val isExplicitStdResultPath =
            rawName == "Result" &&
                rawSegments.size >= 3 &&
                rawSegments[rawSegments.size - 3].ident.toString() in setOf("std", "core") &&
                rawSegments[rawSegments.size - 2].ident.toString() == "result"
        if (isExplicitStdResultPath && rawName in emitter.inspector.declaredTypeNames && typeArgs.size == 2) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            return "$coreNs.result.Result<${typeArgs.joinToString(", ")}>"
        }
        if (rawName in emitter.inspector.declaredTypeNames) return null
        return when {
            rawName == "Result" && "Ok" !in emitter.inspector.declaredTypeNames && !emitter.hasDeclaredResultEnum() && typeArgs.size == 2 ->
                "${emitter.sourceResultName()}<${typeArgs.joinToString(", ")}>"
            else -> null
        }
    }
}

private val EARLY_TYPE_PATH_RULES: List<TypePathLoweringRule> =
    listOf(
        SelfAndTypeParamPathRule,
        StdlibFmtAndFfiTypePathRule,
        StdlibResultTypePathRule,
    )

internal fun KotlinJ2KEmitter.isDeclaredInCurrentFileOrCrate(rawName: String): Boolean =
    rawName in inspector.declaredTypeNames ||
        rustTypeIdentToKotlin(rawName) in headerContext.crateSymbolSubpackages

private val STDLIB_AUTO_IMPORT_EXT_SYMBOLS: Set<String> =
    KotlinCodeTokenIndex.ATOMIC_TYPE_IDENT_NAMES + setOf("AsRef", "AsMut", "Borrow", "BorrowMut", "ToOwned", "Hasher", "Write", "Seek", "Read", "Extend")

internal fun KotlinJ2KEmitter.tryRegisterExternalStdSymbolImport(ktName: String) {
    if (headerContext.rawAbiMode || ktName in inspector.declaredTypeNames || ktName in importedSimpleNameToPkg) return
    if (ktName !in STDLIB_AUTO_IMPORT_EXT_SYMBOLS) return
    val coreExtPkg = headerContext.externalCrateSymbolPackages["core"]?.get(ktName)?.firstOrNull()
    val allocExtPkg =
        if (coreExtPkg == null && ktName == "ToOwned") {
            headerContext.externalCrateSymbolPackages["alloc"]?.get(ktName)?.firstOrNull()
        } else {
            null
        }
    val targetPkg = coreExtPkg ?: allocExtPkg ?: return
    CoreIntrinsicLowering.registerCoreImport(this, "$targetPkg.$ktName")
}

private fun KotlinJ2KEmitter.resolveQSelfAssocType(
    qself: QSelf,
    path: Path,
    selfTypeName: String?,
): String {
    val pathSegs = path.segments.toList()
    val lastRaw =
        pathSegs
            .lastOrNull()
            ?.ident
            ?.toString()
            ?.removePrefix("r#")
    val qselfRenderedFull = renderType(qself.ty, selfTypeName).trim()
    val qselfRendered = qselfRenderedFull.removeSuffix("?").trim()
    if (lastRaw == null || lastRaw == "Self") return qselfRenderedFull
    val assocKt = rustTypeIdentToKotlin(lastRaw)
    val qselfHead = qselfRendered.headKotlinTypePath()
    val traitKt =
        pathSegs
            .dropLast(1)
            .lastOrNull()
            ?.cleanIdent()
            ?.let(::rustTypeIdentToKotlin)

    val cycleOwner = if (qselfHead == "Self") selfTypeName?.headKotlinTypePath() ?: "Self" else qselfHead
    val cycleKey = cycleOwner to assocKt
    if (!activeQSelfAssocResolutions.add(cycleKey)) return assocKt
    return try {
        val selfSimple = selfTypeName?.headKotlinTypePath()
        if (qselfHead == "Self" || (selfSimple != null && qselfHead == selfSimple)) {
            currentImplAssocTypes[lastRaw]?.let { assocSyn ->
                val prevAssoc = currentImplAssocTypes
                currentImplAssocTypes = prevAssoc - lastRaw
                return try {
                    renderType(assocSyn, selfTypeName)
                } finally {
                    currentImplAssocTypes = prevAssoc
                }
            }
            if (selfSimple != null) {
                inspector.ownerAssocTypes[selfSimple]?.let { map ->
                    (map[assocKt] ?: map[lastRaw])?.let { assocSyn ->
                        val prevAssoc = currentImplAssocTypes
                        currentImplAssocTypes = emptyMap()
                        return try {
                            renderType(assocSyn, if (qselfHead == "Self") selfSimple else qselfRendered)
                        } finally {
                            currentImplAssocTypes = prevAssoc
                        }
                    }
                }
            }
        }
        currentTypeParamAssocBindings[qselfHead]?.get(assocKt)?.let { assocSyn ->
            return renderType(assocSyn, selfTypeName)
        }
        inspector.ownerAssocTypes[qselfHead]?.let { map ->
            (map[assocKt] ?: map[lastRaw])?.let { assocSyn ->
                val prevAssoc = currentImplAssocTypes
                currentImplAssocTypes = emptyMap()
                return try {
                    renderType(assocSyn, qselfRendered)
                } finally {
                    currentImplAssocTypes = prevAssoc
                }
            }
        }

        val rawSelfKeys = buildQSelfLookupKeys(qself.ty, qselfHead)
        var crossMatch: Pair<String, String?>? = null
        if (traitKt != null) {
            for (selfKey in rawSelfKeys) {
                crossMatch = headerContext.crateTraitImplAssocTypeTargets["$traitKt::$selfKey::$assocKt"]
                if (crossMatch != null) break
            }
        }
        if (crossMatch == null &&
            traitKt != null &&
            (traitKt to assocKt) in headerContext.crateBlanketSelfAssocTraits &&
            !(
                (qselfHead in activeTypeParamNames || qselfHead in currentTraitAssocParamNames) &&
                    (
                        assocKt in activeTypeParamNames ||
                            assocKt in currentTraitAssocParamNames ||
                            (qselfHead to assocKt) in currentAssocParamNameByOwner
                    )
            )
        ) {
            return qselfRenderedFull
        }
        if (crossMatch == null) {
            for (selfKey in rawSelfKeys) {
                for (scoped in scopedAbiKeysForRenderedType(selfKey)) {
                    crossMatch = headerContext.crateOwnerAssocTypeTargets[scoped]?.get(assocKt)
                    if (crossMatch != null) break
                }
                if (crossMatch == null) {
                    crossMatch = headerContext.crateOwnerAssocTypeTargets[selfKey]?.get(assocKt)
                }
                if (crossMatch != null) break
            }
        }
        if (crossMatch != null) {
            return renderAssociatedTypeTarget(crossMatch, qselfRenderedFull)
        }
        currentAssocParamNameByOwner[qselfHead to assocKt] ?: assocKt
    } finally {
        activeQSelfAssocResolutions.remove(cycleKey)
    }
}

internal fun KotlinJ2KEmitter.resolveLiftedAssocParamName(
    ownerKey: String?,
    assocKt: String,
): String? {
    if (ownerKey != null) {
        currentAssocParamNameByOwner[ownerKey to assocKt]?.let { return it }
    }
    return assocKt.takeIf { it in currentTraitAssocParamNames }
}

private fun KotlinJ2KEmitter.renderAssociatedTypeTarget(
    target: Pair<String, String?>,
    selfType: String,
    providerNamespace: String? = null,
): String {
    val (targetSimple, targetSubpkg) = target
    if (targetSimple == "Self") return selfType
    val namespace = providerNamespace ?: currentNamespacePrefix()
    val resolved =
        if (targetSubpkg != null && namespace != null && (providerNamespace != null || targetSimple !in inspector.declaredTypeNames)) {
            val targetPkg = if (targetSubpkg.isEmpty()) namespace else "$namespace.$targetSubpkg"
            bindOrQualifyResolvedCrossSymbol("$targetPkg.$targetSimple")
        } else {
            targetSimple
        }
    if (providerNamespace != null) return resolved
    return appendTraitWildcardsIfGenericTrait(resolved, targetSimple, targetSubpkg)
}

internal fun KotlinJ2KEmitter.appendTraitWildcardsIfGenericTrait(
    resolved: String,
    targetSimple: String,
    targetSubpkg: String?,
): String {
    if ('<' in resolved) return resolved
    val isSelfParamTrait =
        targetSimple in inspector.selfParameterizedTraits ||
            targetSimple in headerContext.crateSelfParameterizedTraits ||
            (targetSubpkg != null && "$targetSubpkg.$targetSimple" in headerContext.crateSelfParameterizedTraits)
    val defaultlessAssocs =
        inspector.traitDefaultlessAssocTypes[targetSimple]
            ?: (targetSubpkg?.let { headerContext.crateTraitDefaultlessAssocTypes["$it.$targetSimple"] })
            ?: headerContext.crateTraitDefaultlessAssocTypes[targetSimple]
    val starCount = (if (isSelfParamTrait) 1 else 0) + defaultlessAssocs.orEmpty().size
    return if (starCount > 0) {
        "$resolved<${List(starCount) { "*" }.joinToString(", ")}>"
    } else {
        resolved
    }
}

private fun buildQSelfLookupKeys(
    qselfSyn: SynType,
    qselfHead: String,
): List<String> {
    val keys = linkedSetOf<String>()
    val u = unwrapSynType(qselfSyn)
    if (u is SynType.Path && u.qself == null) {
        val last =
            u.path.segments
                .toList()
                .lastOrNull()
        val lastRaw = last?.cleanIdent()
        if (lastRaw == "Option") {
            val inner =
                (last.arguments as? PathArguments.AngleBracketed)
                    ?.args
                    ?.toList()
                    ?.firstNotNullOfOrNull { (it as? GenericArgument.TypeArg)?.type }
                    ?.let(::unwrapSynType) as? SynType.Path
            val innerLast =
                inner
                    ?.path
                    ?.segments
                    ?.toList()
                    ?.lastOrNull()
                    ?.cleanIdent()
            if (innerLast != null) {
                keys += "Option<${rustTypeIdentToKotlin(innerLast)}>"
            }
            keys += "Option"
        }
    }
    if (qselfHead.isNotEmpty()) keys += qselfHead
    return keys.toList()
}

/**
 * [path] with the lists that its Kotlin type has: `AsMut<&mut [u8]>` for `AsMut<[u8]>`, whose `as_mut` gives a slice to
 * write, and `Aad<&[u8]>` for `Aad<[u8; 0]>` where the functions of `Aad<A>` only ask `A` for a slice.
 */
private fun KotlinJ2KEmitter.withListArguments(path: Path): Path? {
    val last = path.segments.last() ?: return null
    val written = (last.arguments as? PathArguments.AngleBracketed)?.args?.toList()?.filterIsInstance<GenericArgument.TypeArg>() ?: return null
    val lists =
        when {
            written.isEmpty() || (last.cleanIdent() == "AsMut" && written.none { it.type is SynType.Slice }) -> return null
            last.cleanIdent() == "AsMut" -> written.map { argument -> (argument.type as? SynType.Slice)?.let { "&mut [${it.elem.toTokenStream()}]" } }
            else -> {
                val converted = expressionTypes?.convertedArguments(path).orEmpty()
                written.mapIndexed { at, argument ->
                    val array = argument.type as? SynType.Array
                    val vec =
                        (argument.type as? SynType.Path)
                            ?.path
                            ?.segments
                            ?.last()
                            ?.takeIf { it.cleanIdent() == "Vec" }
                            ?.arguments
                            ?.firstAngleTypeArg()
                    (array?.elem ?: vec)?.takeIf { at in converted }?.let { "&[${it.toTokenStream()}]" }
                }
            }
        }
    if (lists.all { it == null }) return null
    val arguments = written.zip(lists) { argument, list -> list ?: argument.type.toTokenStream().toString() }.joinToString(", ")
    val names = path.cleanIdentStrings().joinToString("::")
    return (parseRustTypeOrNull("$names<$arguments>") as? SynType.Path)?.path
}

internal fun KotlinJ2KEmitter.renderPathAsType(
    path: Path,
    selfTypeName: String?,
    projectedAssociatedNames: Set<String> = emptySet(),
): String {
    val rawSegments = path.segments.toList()
    if (rawSegments.isEmpty()) return "Any"
    withListArguments(path)?.let { return renderPathAsType(it, selfTypeName, projectedAssociatedNames) }
    renderProjectedTypeAlias(path, selfTypeName)?.let { return it }
    if (rawSegments.all { it.arguments is PathArguments.None }) {
        val segments = rawSegments.map { it.cleanIdent() }
        val stringSymbol = resolveRustOwnedStringType(segments) ?: resolveRustToStringTrait(segments)
        stringSymbol?.let { return bindOrQualifyResolvedCrossSymbol(it) }
        if (path.isIdent("String") && "String" !in activeTypeParamNames && "String" !in inspector.declaredTypeNames) {
            val bound = scopeBuilder.resolveModuleBinding("String")?.takeUnless { it.isModuleImport }
            bound?.importedPath?.let { return bindOrQualifyResolvedCrossSymbol(it) }
        }
    }
    val ctx = TypePathLoweringContext(this, path, rawSegments, selfTypeName, projectedAssociatedNames)
    for (rule in EARLY_TYPE_PATH_RULES) {
        rule.tryRender(ctx)?.let { return it }
    }
    ctx.resolvePrefixAndQualification()
    StdlibContainerAndPrimitiveTypePathRule.tryRender(ctx)?.let { return it }
    return ctx.renderNominalOrTraitTypePath()
}

internal fun CrateRawAbiMetadata.rustPathDependencyAbi(): RustPathDependencyAbi =
    RustPathDependencyAbi(
        fnAstRegistryKey,
        traitAstRegistryKey,
        traitImplAssocTypeTargets,
        symbolSubpackages.filterValues { it.size > 1 }.keys,
        nominalCompanionFromPairs,
        declaredUnitVariantOwners,
        concreteScalarTransparentLayoutOwners,
        externallyVisibleUseReexports,
        rootExternalModuleReexports,
        declaredNominalTypes,
        pubUseReexports,
        instanceMethodKeys.filterTo(linkedSetOf()) { it.substringBeforeLast('.') in declaredNominalTypes },
    )

/**
 * True when [renderedType] names a unit struct declared by another crate of the project, such as the library a
 * test target is written against: the value of such a path is `Type()`, and the bare name is its companion.
 */
internal fun KotlinJ2KEmitter.isExternalCrateUnitStruct(renderedType: String): Boolean {
    val simple = renderedType.substringAfterLast('.')
    if (simple !in headerContext.externalCrateUnitStructs || simple in inspector.declaredTypeNames) return false
    return dependencyNominalTypePath(renderedType) != null
}

internal fun KotlinJ2KEmitter.lookupRustPathDependencyAbi(qualifiedName: String): Pair<String, RustPathDependencyAbi>? {
    val (namespace, resolveAbi) =
        headerContext.rustPathDependencyAbis.entries
            .filter { (candidate, _) -> qualifiedName.startsWith("$candidate.") }
            .maxByOrNull { it.key.length } ?: return null
    return namespace to resolveAbi()
}

internal fun KotlinJ2KEmitter.hasSourceProviderInstanceMethod(renderedOwner: String, method: String): Boolean {
    val owner = dependencyNominalTypePath(renderedOwner.headKotlinTypePath()) ?: return false
    val (namespace, abi) =
        lookupRustPathDependencyAbi(owner) ?: run {
            val std = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
            if (!owner.startsWith("$std.")) return false
            std to (headerContext.rustStdStaticTraitAbi?.invoke() ?: return false)
        }
    return "${owner.removePrefix("$namespace.")}.$method" in abi.scopedInstanceMethodKeys
}

private data class ResolvedProjectedTypeAlias(
    val spec: ProjectedTypeAliasSpec,
    val providerNamespace: String? = null,
    val provider: RustPathDependencyAbi? = null,
)

private fun KotlinJ2KEmitter.lookupProjectedTypeAlias(qualifiedName: String): ResolvedProjectedTypeAlias? {
    val namespace = currentNamespacePrefix()
    if (namespace != null && qualifiedName.startsWith("$namespace.")) {
        CrateFnAstRegistry.lookupProjectedTypeAlias(headerContext.crateFnAstRegistryKey, qualifiedName.removePrefix("$namespace."))?.let {
            return ResolvedProjectedTypeAlias(it)
        }
    }

    val (providerNamespace, provider) = lookupRustPathDependencyAbi(qualifiedName) ?: return null
    val alias =
        CrateFnAstRegistry.lookupProjectedTypeAlias(provider.registryKey, qualifiedName.removePrefix("$providerNamespace.")) ?: return null
    return ResolvedProjectedTypeAlias(alias, providerNamespace, provider)
}

internal fun KotlinJ2KEmitter.isProjectedTypeAliasImport(qualifiedName: String): Boolean =
    lookupProjectedTypeAlias(qualifiedName) != null

private fun KotlinJ2KEmitter.findProjectedTypeAlias(path: Path): ResolvedProjectedTypeAlias? {
    val segments = path.segments.toList()
    val raw = segments.lastOrNull()?.identText() ?: return null
    val name = rustTypeIdentToKotlin(raw)
    val unqualified = segments.size == 1 && path.leadingColon == null
    if (unqualified) {
        val declarations = sameFileLayoutIndex().typeAliasesByIdent[raw].orEmpty()
        if (declarations.isNotEmpty()) {
            return declarations.singleOrNull()?.projectedTypeAliasSpec()?.let { ResolvedProjectedTypeAlias(it) }
        }
        if (name in activeTypeParamNames || name in inspector.declaredTypeNames) return null
    }

    val qualifiedName =
        if (unqualified) {
            scopeBuilder.resolveModuleBinding(raw)?.takeUnless { it.isModuleImport }?.importedPath
                ?: importedSimpleNameToPkg[name]?.let { "$it.$name" }
                ?: headerContext.packageName?.let { "$it.$name" }
        } else {
            val rawSegments = segments.map { it.identText() }
            resolveCrossModulePathTarget(rawSegments, inTypePosition = true)?.takeIf { it.second.isEmpty() }?.first
                ?: resolveKotlinImportPath(rawSegments, forceTypeLeaf = true)
        } ?: return null
    return lookupProjectedTypeAlias(qualifiedName)
}

private fun KotlinJ2KEmitter.instantiateProjectedTypeAlias(path: Path): Pair<SynType.Path, ResolvedProjectedTypeAlias>? {
    val rawArgs = (path.segments.last()?.arguments as? PathArguments.AngleBracketed)?.args ?: return null
    val resolved = findProjectedTypeAlias(path) ?: return null
    val args = rawArgs.filterIsInstance<GenericArgument.TypeArg>().map { it.type }
    val alias = resolved.spec
    if (args.size != rawArgs.size || args.size != alias.typeParameters.size) return null
    val applied = substituteSourceType(alias.projection, alias.typeParameters.zip(args).toMap()) as SynType.Path
    return applied to resolved
}

internal fun KotlinJ2KEmitter.genericProjectedTypeAliasName(ty: SynType): String? {
    val path = unwrapSynType(ty).unqualifiedPath() ?: return null
    val applied = instantiateProjectedTypeAlias(path)?.first ?: return null
    val ownerPath =
        applied.qself
            ?.ty
            ?.let(::unwrapSynType)
            ?.unqualifiedPath() ?: return null
    return extractAssocProjectionNameFromType(applied).takeIf { ownerPath.firstKotlinTypeName() in activeTypeParamNames }
}

internal fun KotlinJ2KEmitter.sourceAssociatedProjectionName(ty: SynType): String? =
    genericProjectedTypeAliasName(ty) ?: extractAssocProjectionNameFromType(ty)

internal fun KotlinJ2KEmitter.renderProjectedTypeAlias(path: Path, selfTypeName: String?): String? {
    val (applied, resolved) = instantiateProjectedTypeAlias(path) ?: return null
    val (_, providerNamespace, provider) = resolved
    val qself = requireNotNull(applied.qself)
    val segments = applied.path.segments.toList()
    val trait = segments[qself.position - 1].cleanIdent()
    val associated = segments[qself.position].cleanIdent()
    val owner = resolveLayoutType(qself.ty, emptyMap())
    val renderedOwner = renderType(owner, selfTypeName)
    val traitKt = rustTypeIdentToKotlin(trait)
    val hasAmbiguousTrait =
        provider?.let { traitKt in it.ambiguousSymbols }
            ?: (headerContext.crateSymbolSubpackages[traitKt].orEmpty().size > 1)
    if (!hasAmbiguousTrait) {
        val ownerHead = renderedOwner.headKotlinTypePath()
        val ownerKeys = buildQSelfLookupKeys(owner, ownerHead) + listOfNotNull(resolveNumericKind(ownerHead)?.let(::numericKindToPureTypeName))
        val assocKt = rustTypeIdentToKotlin(associated)
        val assocTargets = provider?.traitImplAssocTypeTargets ?: headerContext.crateTraitImplAssocTypeTargets
        ownerKeys.firstNotNullOfOrNull { assocTargets["$traitKt::$it::$assocKt"] }?.let {
            return renderAssociatedTypeTarget(it, renderedOwner, providerNamespace)
        }
        if (provider == null) {
            sourceAssociatedBinding(owner, associated, trait)?.let { return renderType(it, selfTypeName) }
            val traitSegments = PathSegmentList()
            for (segment in segments.take(qself.position)) traitSegments.push(segment) { PathSep.default() }
            val traitPath = Path(applied.path.leadingColon, traitSegments)
            val ownerPath = unwrapSynType(qself.ty).unqualifiedPath()
            if (ownerPath?.firstKotlinTypeName() in activeTypeParamNames ||
                ownerHead in activeTypeParamNames ||
                ownerHead in currentTraitAssocParamNames
            ) {
                val declaration = lookupDeclaredTraitAst(traitKt, traitPath)
                val subjectNames = listOfNotNull(ownerHead, extractAssocProjectionNameFromType(qself.ty)).distinct()
                val bound =
                    subjectNames.flatMap { currentTypeParamBoundTraitPaths[it].orEmpty() }.firstOrNull { candidate ->
                        declaration != null && candidate.lastKotlinTypeName() == traitKt && lookupDeclaredTraitAst(traitKt, candidate) == declaration
                    }
                if (bound != null) {
                    val boundArgs = (bound.segments.last()?.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
                    boundArgs
                        .filterIsInstance<GenericArgument.AssocTypeArg>()
                        .firstOrNull { it.assoc.ident.cleanIdent() == associated }
                        ?.let { return renderType(it.assoc.ty, selfTypeName) }
                    if (assocKt in currentTraitAssocParamNames && assocKt in lookupTraitDefaultlessAssocTypes(traitKt, traitPath)) {
                        return assocKt
                    }
                }
                if (assocKt in currentTraitAssocParamNames && assocKt in lookupTraitDefaultlessAssocTypes(traitKt, traitPath)) {
                    return assocKt
                }
            }
        }
    }
    error("Cannot resolve the Rust associated type <$renderedOwner as $trait>::$associated for ${path.toTokenStream()}")
}

internal fun KotlinJ2KEmitter.runtimeConstTypeArgument(arg: GenericArgument.TypeArg): String? {
    val ty = arg.type as? SynType.Path ?: return null
    if (ty.qself != null) return null
    val segments = ty.path.segments.toList()
    if (segments.size != 1 || segments[0].arguments !is PathArguments.None) return null
    val raw = segments[0].ident.toString().removePrefix("r#")
    val typeName = rustTypeIdentToKotlin(raw)
    if (typeName in activeTypeParamNames) return null
    // `BLOCK_LEN` and `BlockLen` have one Kotlin type name: a constant of the Rust name is the constant.
    if (typeName in inspector.declaredTypeNames && raw !in inspector.declaredConstNames) return null
    if (raw in activeConstParamNames || rustValueIdentToKotlin(raw) in activeConstParamNames) {
        return rustValueIdentToKotlin(raw)
    }
    scopeBuilder.resolveLocalKotlinName(raw)?.let { return it }
    inspector.declaredConstNames[raw]?.let { return it }
    if (CrateFnAstRegistry.declaresType(headerContext.crateFnAstRegistryKey, raw)) return null
    if (raw.length >= 2 && isScreamingSnakeIdent(raw)) {
        val constKt = rustConstIdentToKotlin(raw)
        if (constKt !in inspector.declaredTypeNames &&
            constKt !in importedSimpleNameToPkg &&
            headerContext.crateSymbolSubpackages.isNotEmpty()
        ) {
            val sub = resolveBestSubpackageForSymbol(constKt)
            val ns = currentNamespacePrefix()
            if (sub != null && ns != null) {
                val pkg = if (sub.isEmpty()) ns else "$ns.$sub"
                if (pkg != headerContext.packageName) {
                    importedSimpleNameToPkg[constKt] = pkg
                    extraTypePathImports += "import $pkg.$constKt"
                }
            }
        }
        return constKt
    }
    return null
}

internal fun KotlinJ2KEmitter.renderGenericArgument(
    arg: GenericArgument,
    selfTypeName: String?,
    allowConstArgDrop: Boolean = true,
): String? =
    when (arg) {
        is GenericArgument.LifetimeArg -> null
        is GenericArgument.TypeArg -> if (arg.type is SynType.Infer || (allowConstArgDrop && runtimeConstTypeArgument(arg) != null)) null else renderType(arg.type, selfTypeName)
        is GenericArgument.ConstArg -> null
        is GenericArgument.AssocTypeArg -> renderType(arg.assoc.ty, selfTypeName)
        is GenericArgument.AssocConstArg -> null
        is GenericArgument.ConstraintArg -> null
    }

/**
 * Emits Kotlin generic type parameter declarations (`<T : Bound>`), type argument lists (`<T, Assoc>`),
 * trait bounds, and merged `where` clauses from Rust `syn.Generics` and `WhereClause` ASTs.
 */
internal class TypeParameterClauseEmitter(
    private val emitter: KotlinJ2KEmitter,
    private val selfTypeName: String?,
    private val allowFnTypeBounds: Boolean = false,
) {
    fun renderTypeParameters(generics: Generics, excludeNames: Set<String> = emptySet()): String {
        val ownerSimple = selfTypeName?.simpleKotlinTypeName()
        val declared =
            renderTypeParametersFromParams(
                params = generics.params.toList(),
                excludeNames = excludeNames,
                whereClauses = listOfNotNull(generics.whereClause),
            ).removePrefix("<").removeSuffix(">")
        val declaredParamNames =
            KotlinTokenWalker
                .splitTopLevelCommaList(declared)
                .map {
                    it
                        .substringBefore(':')
                        .trim()
                        .removePrefix("out ")
                        .removePrefix("in ")
                        .removePrefix("reified ")
                        .trim()
                }.filter(String::isNotEmpty)
                .toSet()
        val associated =
            emitter
                .sourceAssociatedParameters(generics, ownerSimple)
                .map { it.associated }
                .distinct()
                .filter { it !in excludeNames && it !in declaredParamNames }
        val parts = listOf(declared).filter(String::isNotEmpty) + associated
        return if (parts.isEmpty()) "" else "<${parts.joinToString(", ")}>"
    }

    fun renderTypeParametersFromParams(
        params: List<GenericParam>,
        excludeNames: Set<String> = emptySet(),
        whereClauses: List<WhereClause> = emptyList(),
        prunedBoundArgNames: Set<String> = emptySet(),
    ): String {
        val whereBoundedParams = collectWhereBoundedParamNames(whereClauses, params, excludeNames, prunedBoundArgNames)
        val rendered = mutableListOf<String>()
        val seenNames = hashSetOf<String>()
        for (param in params) {
            if (param is GenericParam.TypeParam) {
                val rawTpName = rustTypeIdentToKotlin(param.ident.toString())
                val name = emitter.renamedTypeParamIdentifiers[rawTpName] ?: rawTpName
                if (rawTpName in excludeNames || name in excludeNames || !seenNames.add(name)) continue
                val bounds = collectRenderedBoundsForTypeParam(param, name, excludeSimdElement = true, prunedBoundArgNames = prunedBoundArgNames)
                rendered += if (bounds.size == 1 && name !in whereBoundedParams) "$name : ${bounds[0]}" else name
            }
        }
        return if (rendered.isEmpty()) "" else "<${rendered.joinToString(", ")}>"
    }

    private fun boundMentionsPrunedName(
        renderedBound: String,
        prunedBoundArgNames: Set<String>,
    ): Boolean =
        prunedBoundArgNames.isNotEmpty() &&
            KotlinTokenWalker(renderedBound).collectFilteredIdentifiers().any { it in prunedBoundArgNames }

    private fun collectWhereBoundedParamNames(
        whereClauses: List<WhereClause>,
        params: List<GenericParam>,
        excludeNames: Set<String>,
        prunedBoundArgNames: Set<String> = emptySet(),
    ): Set<String> {
        if (whereClauses.isEmpty()) return emptySet()
        val declared =
            params
                .mapNotNull { (it as? GenericParam.TypeParam)?.ident?.toString()?.let(::rustTypeIdentToKotlin) }
                .filter { it !in excludeNames }
                .mapTo(hashSetOf()) { emitter.renamedTypeParamIdentifiers[it] ?: it }
        val result = hashSetOf<String>()
        for (wc in whereClauses) {
            for (pred in wc.predicates.toList()) {
                if (pred is WherePredicate.TypePredicate && emitter.isSimpleTypeParamWhereTarget(pred.boundedTy)) {
                    val boundedTy = emitter.renderType(pred.boundedTy, selfTypeName)
                    if (boundedTy !in declared) continue
                    val prevBounded = emitter.currentBoundedTypeName
                    emitter.currentBoundedTypeName = boundedTy
                    try {
                        val hasValid =
                            pred.bounds.toList().any { bound ->
                                val b = renderTypeParamBound(bound)
                                b != null && b != "Any" && b != boundedTy &&
                                    !boundMentionsPrunedName(b, prunedBoundArgNames) &&
                                    (allowFnTypeBounds || !b.contains("->")) &&
                                    !b.startsWith("SimdElement")
                            }
                        if (hasValid) result += boundedTy
                    } finally {
                        emitter.currentBoundedTypeName = prevBounded
                    }
                }
            }
        }
        return result
    }

    fun renderCombinedWhereClause(
        ownerWhere: WhereClause?,
        fnWhere: WhereClause?,
        params: List<GenericParam>,
        excludeNames: Set<String> = emptySet(),
        extraDeclaredNames: Set<String> = emptySet(),
        implWhere: WhereClause? = null,
        prunedBoundArgNames: Set<String> = emptySet(),
    ): String {
        val declaredFromParams =
            params
                .mapNotNull { (it as? GenericParam.TypeParam)?.ident?.toString()?.let(::rustTypeIdentToKotlin) }
                .filter { it !in excludeNames }
                .map { emitter.renamedTypeParamIdentifiers[it] ?: it }
                .filter { it !in excludeNames }
        val declaredTypeParamNames = (declaredFromParams + extraDeclaredNames.filter { it !in excludeNames }).toSet()
        if (declaredTypeParamNames.isEmpty()) return ""
        val whereClauses = listOfNotNull(ownerWhere, implWhere, fnWhere)
        val whereBoundedParams = collectWhereBoundedParamNames(whereClauses, params, excludeNames, prunedBoundArgNames)
        val clauses = mutableListOf<String>()
        val seenParamNames = hashSetOf<String>()
        for (param in params) {
            if (param is GenericParam.TypeParam) {
                val rawTpName = rustTypeIdentToKotlin(param.ident.toString())
                val name = emitter.renamedTypeParamIdentifiers[rawTpName] ?: rawTpName
                if (rawTpName in excludeNames || name in excludeNames || !seenParamNames.add(name)) continue
                val bounds = collectRenderedBoundsForTypeParam(param, name, excludeSimdElement = false, prunedBoundArgNames = prunedBoundArgNames)
                if (bounds.size > 1 || (bounds.size == 1 && name in whereBoundedParams)) {
                    bounds.forEach { clauses += "$name : $it" }
                }
            }
        }
        val predicates =
            buildList {
                ownerWhere?.predicates?.let { addAll(it.toList()) }
                implWhere?.predicates?.let { addAll(it.toList()) }
                fnWhere?.predicates?.let { addAll(it.toList()) }
            }
        val associatedOwners by lazy(LazyThreadSafetyMode.NONE) { collectAssociatedOwners(params, predicates) }
        fun qualifyShadowedTraitBound(renderedBound: String): String {
            val head = renderedBound.headKotlinTypePath()
            if (head.isEmpty() || '.' in head || head !in declaredTypeParamNames) return renderedBound
            val pkg =
                emitter.importedSimpleNameToPkg[head]
                    ?: emitter.resolveCrateSubpackageTargetPkg(head)
                    ?: emitter.headerContext.packageName?.takeIf { head in emitter.inspector.declaredTraitsByName }
                    ?: return renderedBound
            return "$pkg.$renderedBound"
        }
        for (pred in predicates) {
            if (pred is WherePredicate.TypePredicate) {
                val assocTarget =
                    if (!emitter.isSimpleTypeParamWhereTarget(pred.boundedTy)) {
                        emitter.sourceAssociatedProjectionName(pred.boundedTy)
                    } else {
                        null
                    }
                if (assocTarget == null && !emitter.isSimpleTypeParamWhereTarget(pred.boundedTy)) continue
                val boundedTy = assocTarget ?: emitter.renderType(pred.boundedTy, selfTypeName)
                if (boundedTy in excludeNames || !emitter.isValidKotlinIdentifierText(boundedTy)) continue
                if (boundedTy !in declaredTypeParamNames) continue
                val prevBounded = emitter.currentBoundedTypeName
                emitter.currentBoundedTypeName = boundedTy
                try {
                    val projectedAssociatedNames =
                        if (assocTarget != null) {
                            val owner = associatedOwnerKey(pred.boundedTy)
                            associatedOwners.filterValues { it.singleOrNull() == owner }.keys
                        } else {
                            emptySet()
                        }
                    for (bound in pred.bounds.toList()) {
                        val b = renderTypeParamBound(bound, projectedAssociatedNames = projectedAssociatedNames)?.let(::qualifyShadowedTraitBound)
                        if (b != null && b != "Any" && b != boundedTy &&
                            !boundMentionsPrunedName(b, prunedBoundArgNames) &&
                            (allowFnTypeBounds || !b.contains("->")) &&
                            !b.startsWith("SimdElement")
                        ) {
                            clauses += "$boundedTy : $b"
                            if (bound is TypeParamBound.Trait &&
                                bound.maybe == null &&
                                bound.path.lastKotlinTypeName() in setOf("TrustedLen", "FusedIterator")
                            ) {
                                val itemAssocTy =
                                    (
                                        bound.path.segments
                                            .last()
                                            ?.arguments as? PathArguments.AngleBracketed
                                    )?.args
                                        ?.toList()
                                        ?.filterIsInstance<GenericArgument.AssocTypeArg>()
                                        ?.firstOrNull { rustTypeIdentToKotlin(it.assoc.ident.cleanIdent()) == "Item" }
                                        ?.assoc
                                        ?.ty
                                if (itemAssocTy != null) {
                                    val renderedItem = emitter.renderType(itemAssocTy, selfTypeName).trim()
                                    if (renderedItem.isNotEmpty() && !boundMentionsPrunedName(renderedItem, prunedBoundArgNames)) {
                                        if (emitter.hasCrateDeclaredTrait("Iterator")) {
                                            val iterRef =
                                                emitter
                                                    .resolveCrateSubpackageTargetPkg("Iterator")
                                                    ?.let { pkg -> emitter.bindOrQualifyResolvedCrossSymbol("$pkg.Iterator") }
                                                    ?: "Iterator"
                                            clauses += "$boundedTy : $iterRef<$boundedTy, $renderedItem>"
                                        } else {
                                            clauses += "$boundedTy : Iterator<$renderedItem>"
                                        }
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    emitter.currentBoundedTypeName = prevBounded
                }
            }
        }
        fun collectConstraintArgClauses(ownerTp: String?, bounds: Iterable<TypeParamBound>) {
            for (bound in bounds) {
                if (bound !is TypeParamBound.Trait || bound.maybe != null) continue
                val angle =
                    bound.path.segments
                        .last()
                        ?.arguments as? PathArguments.AngleBracketed ?: continue
                for (ga in angle.args.toList()) {
                    if (ga !is GenericArgument.ConstraintArg) continue
                    val rawAssocKt = rustTypeIdentToKotlin(ga.constraint.ident.cleanIdent())
                    val targetAssoc = emitter.resolveLiftedAssocParamName(ownerTp, rawAssocKt) ?: rawAssocKt
                    if (targetAssoc in declaredTypeParamNames && targetAssoc !in excludeNames) {
                        val prevBounded = emitter.currentBoundedTypeName
                        emitter.currentBoundedTypeName = targetAssoc
                        try {
                            for (cb in ga.constraint.bounds.toList()) {
                                val rendered = renderTypeParamBound(cb)?.let(::qualifyShadowedTraitBound)
                                if (rendered != null && rendered != "Any" && rendered != targetAssoc &&
                                    !boundMentionsPrunedName(rendered, prunedBoundArgNames) &&
                                    (allowFnTypeBounds || !rendered.contains("->")) &&
                                    !rendered.startsWith("SimdElement")
                                ) {
                                    clauses += "$targetAssoc : $rendered"
                                }
                            }
                        } finally {
                            emitter.currentBoundedTypeName = prevBounded
                        }
                    }
                    collectConstraintArgClauses(targetAssoc, ga.constraint.bounds.toList())
                }
            }
        }
        for (param in params) {
            if (param is GenericParam.TypeParam) {
                val rawTpName = rustTypeIdentToKotlin(param.ident.toString())
                val name = emitter.renamedTypeParamIdentifiers[rawTpName] ?: rawTpName
                if (rawTpName !in excludeNames && name !in excludeNames) {
                    collectConstraintArgClauses(name, param.bounds.toList())
                }
            }
        }
        for (pred in predicates) {
            if (pred is WherePredicate.TypePredicate) {
                val predOwner =
                    singleUnqualifiedPathIdent(unwrapSynType(pred.boundedTy))?.let(::rustTypeIdentToKotlin)
                        ?: emitter.sourceAssociatedProjectionName(pred.boundedTy)
                collectConstraintArgClauses(predOwner, pred.bounds.toList())
            }
        }
        val distinct = clauses.distinct()
        return if (distinct.isEmpty()) "" else " where ${distinct.joinToString(", ")}"
    }

    private fun associatedOwnerKey(type: SynType): String {
        val unwrapped = unwrapSynType(type)
        return unwrapped.unqualifiedPath()?.singleSegment()?.cleanIdent() ?: unwrapped.toTokenStream().toString()
    }

    private fun collectAssociatedOwners(
        params: List<GenericParam>,
        predicates: List<WherePredicate>,
    ): Map<String, Set<String>> {
        // Each unbound trait slot belongs to its Rust subject. A flat Kotlin type parameter name
        // can stand for a projected subject's slot only if no other subject already owns it.
        val owners = linkedMapOf<String, MutableSet<String>>()
        fun record(subject: String, bounds: Iterable<TypeParamBound>) {
            for (bound in bounds) {
                if (bound !is TypeParamBound.Trait || bound.maybe != null) continue
                val trait = bound.path.lastKotlinTypeName() ?: continue
                val angle =
                    bound.path.segments
                        .last()
                        ?.arguments as? PathArguments.AngleBracketed
                val explicit =
                    angle
                        ?.args
                        ?.filterIsInstance<GenericArgument.AssocTypeArg>()
                        ?.mapTo(hashSetOf()) { rustTypeIdentToKotlin(it.assoc.ident.cleanIdent()) }
                        .orEmpty()
                for (associated in emitter.lookupTraitDefaultlessAssocTypes(trait, bound.path)) {
                    if (associated !in explicit) owners.getOrPut(associated, ::linkedSetOf).add(subject)
                }
            }
        }
        for (param in params.filterIsInstance<GenericParam.TypeParam>()) {
            record(param.ident.cleanIdent(), param.bounds.toList())
        }
        for (predicate in predicates.filterIsInstance<WherePredicate.TypePredicate>()) {
            record(associatedOwnerKey(predicate.boundedTy), predicate.bounds.toList())
        }
        return owners
    }

    fun renderTypeParamBound(
        bound: TypeParamBound,
        forImplOrTraitType: Boolean = false,
        projectedAssociatedNames: Set<String> = emptySet(),
    ): String? = renderTypeParamBound(bound, forImplOrTraitType, projectedAssociatedNames, expandingTraits = emptyList())

    private fun renderTypeParamBound(
        bound: TypeParamBound,
        forImplOrTraitType: Boolean,
        projectedAssociatedNames: Set<String>,
        expandingTraits: List<Item.Trait>,
    ): String? {
        if (bound !is TypeParamBound.Trait || bound.maybe != null) return null
        val segs = bound.path.segments.toList()
        val lastSeg = segs.lastOrNull() ?: return null
        val last = lastSeg.ident.toString()
        val ktTrait = rustTypeIdentToKotlin(last)
        val boundedTp = emitter.currentBoundedTypeName
        val isPrivateSealedBound = isSealedMarkerPath(bound.path)
        val isHasherMappedToCore =
            last == "Hasher" &&
                "core" in emitter.headerContext.crateNamespaces &&
                !emitter.headerContext.rawAbiMode
        val isZeroMethodTypeLevelResidual =
            ktTrait == "Residual" &&
                (
                    emitter.inspector.declaredTraitsByName[ktTrait]
                        ?: CrateTraitAstRegistry.lookup(emitter.headerContext.crateTraitAstRegistryKey)[ktTrait]
                )?.items?.none { it is TraitItem.Fn } == true
        if (!forImplOrTraitType && ktTrait in emitter.headerContext.crateNonNominalOnlyTraits) {
            val traitAst = emitter.lookupDeclaredTraitAst(ktTrait, bound.path)
            // Rust rejects a trait that is its own supertrait, so a declaration reached while it is already being
            // expanded was named by a different trait sharing its simple name (`trait X: sealed::X`). Trait
            // declarations are keyed by simple name, so that other trait has no declaration of its own to expand
            // and contributes no bound. Removable once declarations are keyed by module path.
            if (traitAst != null && expandingTraits.any { it === traitAst }) return null
            val superTraits =
                traitAst
                    ?.supertraits
                    ?.toList()
                    .orEmpty()
            val formalTraitParams =
                traitAst
                    ?.generics
                    ?.params
                    ?.toList()
                    .orEmpty()
                    .filterIsInstance<GenericParam.TypeParam>()
            val actualBoundTypeArgs =
                (lastSeg.arguments as? PathArguments.AngleBracketed)
                    ?.args
                    ?.toList()
                    .orEmpty()
                    .filterIsInstance<GenericArgument.TypeArg>()
                    .map { emitter.renderType(it.type, selfTypeName) }
            val superSubst =
                buildMap<String, String> {
                    for ((idx, tp) in formalTraitParams.withIndex()) {
                        val formalName = rustTypeIdentToKotlin(tp.ident.cleanIdent())
                        val actual =
                            actualBoundTypeArgs.getOrNull(idx)
                                ?: tp.default?.let { defSyn ->
                                    val renderedDef = emitter.renderType(defSyn.type, selfTypeName)
                                    if (renderedDef == "Self" && boundedTp != null) boundedTp else renderedDef
                                }
                                ?: boundedTp
                        if (actual != null && actual.isNotEmpty() && actual != formalName) {
                            put(formalName, actual)
                        }
                    }
                    if (boundedTp != null) put("Self", boundedTp)
                }
            val expandingWithThis = if (traitAst != null) expandingTraits + traitAst else expandingTraits
            for (sup in superTraits) {
                val renderedSup =
                    renderTypeParamBound(
                        sup,
                        forImplOrTraitType = false,
                        projectedAssociatedNames = projectedAssociatedNames,
                        expandingTraits = expandingWithThis,
                    )
                if (renderedSup != null) {
                    return if (superSubst.isNotEmpty()) substituteTypeParamsLexical(renderedSup, superSubst) else renderedSup
                }
            }
            return null
        }
        if (isPrivateSealedBound ||
            (
                last in IGNORED_TRAIT_BOUNDS &&
                    !isHasherMappedToCore &&
                    emitter.inspector.declaredTraitsByName[ktTrait]
                        ?.items
                        ?.isNotEmpty() != true
            ) ||
            isFixedScalarCodecAssocTrait(last, ktTrait, bound.path) ||
            isDocHiddenUnitMarkerTrait(ktTrait, bound.path) ||
            isZeroMethodTypeLevelResidual ||
            (boundedTp != null && ktTrait in emitter.currentWitnessedTraitBounds[boundedTp].orEmpty())
        ) {
            return null
        }
        if ((boundedTp != null || forImplOrTraitType) &&
            (last == "IntoIterator" || last in setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator", "FusedIterator")) &&
            ktTrait !in emitter.inspector.declaredTypeNames &&
            !emitter.hasCrateDeclaredTrait(ktTrait)
        ) {
            val angleArgs = (lastSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList()
            val itemTy =
                angleArgs?.firstNotNullOfOrNull { ga ->
                    if (ga is GenericArgument.AssocTypeArg && ga.assoc.ident.toString() == "Item") {
                        emitter.renderType(ga.assoc.ty, selfTypeName)
                    } else {
                        null
                    }
                }
            if (last == "ExactSizeIterator") {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                val exactSizeName = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.iter.traits.exactsize.ExactSizeIterator")
                val resolvedItem =
                    itemTy
                        ?: if ("Item" in emitter.activeTypeParamNames || "Item" in emitter.currentTraitAssocParamNames) "Item" else "*"
                return "$exactSizeName<*, $resolvedItem>"
            }
            val iterTypeHead =
                if (last != "IntoIterator" &&
                    (
                        (forImplOrTraitType && boundedTp == null) ||
                            (boundedTp != null && boundedTp != "IntoIter" && boundedTp !in emitter.currentTraitAssocParamNames)
                    )
                ) {
                    "Iterator"
                } else {
                    "Iterable"
                }
            return when {
                itemTy != null -> "$iterTypeHead<$itemTy>"
                last != "IntoIterator" && ("Item" in emitter.activeTypeParamNames || "Item" in emitter.currentTraitAssocParamNames) -> "$iterTypeHead<Item>"
                else -> null
            }
        }
        if (emitter.isImplicitStdlibSupertraitPath(bound.path)) return null
        return emitter.renderPathAsType(bound.path, selfTypeName, projectedAssociatedNames)
    }

    private fun isDocHiddenUnitMarkerTrait(ktTrait: String, boundPath: Path): Boolean {
        val traitDecl = emitter.lookupDeclaredTraitAst(ktTrait, boundPath) ?: return false
        if (traitDecl.supertraits.toList().isNotEmpty() || traitDecl.items.isEmpty()) return false
        return traitDecl.items.all { tItem ->
            tItem is TraitItem.Const &&
                (unwrapSynType(tItem.ty) as? SynType.Tuple)?.elems?.isEmpty() == true &&
                tItem.attrs.any { attr ->
                    attr.path().isIdent("doc") &&
                        (attr.meta as? Meta.List)
                            ?.tokens
                            ?.clone()
                            ?.toString()
                            ?.contains("hidden") == true
                }
        }
    }

    private fun isFixedScalarCodecAssocTrait(last: String, ktTrait: String, boundPath: Path): Boolean {
        if (emitter.lookupTraitDefaultlessAssocTypes(ktTrait, boundPath).isEmpty()) return false
        val traitDecl = emitter.lookupDeclaredTraitAst(ktTrait, boundPath)
        if (traitDecl != null && traitDecl.items.any { it is TraitItem.Fn && it.sig.hasSelfReceiver() }) {
            return false
        }
        return sameFileNestedItems(emitter.file.items).filterIsInstance<Item.Impl>().any { implItem ->
            val traitPath = implItem.traitPath?.path
            val traitSegs = traitPath?.segments?.toList()
            traitSegs?.lastOrNull()?.ident?.toString() == last && fixedScalarPointerCodec(implItem.selfType) != null
        }
    }

    private fun collectRenderedBoundsForTypeParam(
        param: GenericParam.TypeParam,
        boundedName: String,
        excludeSimdElement: Boolean,
        prunedBoundArgNames: Set<String> = emptySet(),
    ): List<String> {
        val prevBounded = emitter.currentBoundedTypeName
        emitter.currentBoundedTypeName = boundedName
        return try {
            val out = mutableListOf<String>()
            for (bound in param.bounds.toList()) {
                val rendered = renderTypeParamBound(bound)
                if (rendered != null &&
                    rendered != "Any" &&
                    rendered != boundedName &&
                    !boundMentionsPrunedName(rendered, prunedBoundArgNames) &&
                    (allowFnTypeBounds || !rendered.contains("->")) &&
                    (!excludeSimdElement || !rendered.startsWith("SimdElement"))
                ) {
                    out += rendered
                }
                if (bound is TypeParamBound.Trait &&
                    bound.maybe == null &&
                    bound.path.lastKotlinTypeName() in setOf("TrustedLen", "FusedIterator")
                ) {
                    val itemAssocTy =
                        (
                            bound.path.segments
                                .last()
                                ?.arguments as? PathArguments.AngleBracketed
                        )?.args
                            ?.toList()
                            ?.filterIsInstance<GenericArgument.AssocTypeArg>()
                            ?.firstOrNull { rustTypeIdentToKotlin(it.assoc.ident.cleanIdent()) == "Item" }
                            ?.assoc
                            ?.ty
                    if (itemAssocTy != null) {
                        val renderedItem = emitter.renderType(itemAssocTy, selfTypeName).trim()
                        if (renderedItem.isNotEmpty() && !boundMentionsPrunedName(renderedItem, prunedBoundArgNames)) {
                            out +=
                                if (emitter.hasCrateDeclaredTrait("Iterator")) {
                                    val iterRef =
                                        emitter
                                            .resolveCrateSubpackageTargetPkg("Iterator")
                                            ?.let { pkg -> emitter.bindOrQualifyResolvedCrossSymbol("$pkg.Iterator") }
                                            ?: "Iterator"
                                    "$iterRef<$boundedName, $renderedItem>"
                                } else {
                                    "Iterator<$renderedItem>"
                                }
                        }
                    }
                }
            }
            out.distinct()
        } finally {
            emitter.currentBoundedTypeName = prevBounded
        }
    }
}

internal fun KotlinJ2KEmitter.renderTypeParameters(
    generics: Generics,
    selfTypeName: String?,
    excludeNames: Set<String> = emptySet(),
    allowFnTypeBounds: Boolean = false,
): String =
    TypeParameterClauseEmitter(this, selfTypeName, allowFnTypeBounds).renderTypeParameters(generics, excludeNames)

internal fun KotlinJ2KEmitter.renderTypeParametersFromParams(
    params: List<GenericParam>,
    selfTypeName: String?,
    excludeNames: Set<String> = emptySet(),
    whereClauses: List<WhereClause> = emptyList(),
    prunedBoundArgNames: Set<String> = emptySet(),
): String =
    TypeParameterClauseEmitter(this, selfTypeName).renderTypeParametersFromParams(
        params,
        excludeNames,
        whereClauses,
        prunedBoundArgNames,
    )

internal fun KotlinJ2KEmitter.renderTypeArgumentsFromGenerics(
    generics: Generics,
    ownerTypeSimpleName: String? = null,
): String {
    val names =
        generics.params.toList().mapNotNull { param ->
            val rawIdent = (param as? GenericParam.TypeParam)?.ident?.toString() ?: return@mapNotNull null
            val rawTp = rustTypeIdentToKotlin(rawIdent)
            renamedTypeParamIdentifiers[rawTp] ?: rawTp
        }
    val allNames = (names + sourceAssociatedParameters(generics, ownerTypeSimpleName).map { it.associated }).distinct()
    return if (allNames.isEmpty()) "" else "<${allNames.joinToString(", ")}>"
}

internal fun KotlinJ2KEmitter.renderWhereClause(
    whereClause: WhereClause?,
    selfTypeName: String?,
    ownerGenerics: Generics? = null,
    extraDeclaredNames: Set<String> = emptySet(),
    allowFnTypeBounds: Boolean = false,
): String {
    val ownerSimple = selfTypeName?.simpleKotlinTypeName()
    val assocDeclared = ownerGenerics?.let { sourceAssociatedParameters(it, ownerSimple).map { a -> a.associated } }.orEmpty()
    return renderCombinedWhereClause(
        ownerWhere = null,
        fnWhere = whereClause,
        params = ownerGenerics?.params?.toList().orEmpty(),
        selfTypeName = selfTypeName,
        extraDeclaredNames = extraDeclaredNames + assocDeclared,
        allowFnTypeBounds = allowFnTypeBounds,
    )
}

internal fun KotlinJ2KEmitter.renderCombinedWhereClause(
    ownerWhere: WhereClause?,
    fnWhere: WhereClause?,
    params: List<GenericParam>,
    selfTypeName: String?,
    excludeNames: Set<String> = emptySet(),
    extraDeclaredNames: Set<String> = emptySet(),
    implWhere: WhereClause? = null,
    allowFnTypeBounds: Boolean = false,
    prunedBoundArgNames: Set<String> = emptySet(),
): String =
    TypeParameterClauseEmitter(this, selfTypeName, allowFnTypeBounds).renderCombinedWhereClause(
        ownerWhere,
        fnWhere,
        params,
        excludeNames,
        extraDeclaredNames,
        implWhere,
        prunedBoundArgNames,
    )

internal fun KotlinJ2KEmitter.renderTypeParamBound(bound: TypeParamBound, selfTypeName: String?, forImplOrTraitType: Boolean = false): String? =
    TypeParameterClauseEmitter(this, selfTypeName).renderTypeParamBound(bound, forImplOrTraitType)

internal fun KotlinJ2KEmitter.renderVisibility(vis: Visibility): String =
    when (vis) {
        is Visibility.Public -> "public "
        is Visibility.Restricted -> if (headerContext.isBatchCrateOutput) "public " else "internal "
        is Visibility.Inherited -> "public "
    }

internal fun KotlinJ2KEmitter.hasTestAttribute(attrs: List<Attribute>): Boolean {
    for (attr in attrs) {
        val path = attr.path()
        if (path.isIdent("test")) return true
        val segs = path.segments.toList()
        if (segs.lastOrNull()?.ident?.toString() == "test") return true
    }
    return false
}

internal fun KotlinJ2KEmitter.containsPositiveCfgTestIdent(stream: TokenStream): Boolean {
    val cursor = RustTokenCursor(stream.clone().toList())
    var idx = 0
    while (idx < cursor.size) {
        val word = cursor.identAt(idx)
        if (word == "not" && cursor.groupAt(idx + 1) != null) {
            idx += 2
            continue
        }
        if (word == "test") return true
        if (cursor.groupAt(idx)?.let { containsPositiveCfgTestIdent(it.stream()) } == true) return true
        idx++
    }
    return false
}

internal fun KotlinJ2KEmitter.isTransparentWrapperPath(path: Path): Boolean {
    val segs = path.segments.toList()
    if (segs.size != 2) return false
    val owner = segs[0].ident.toString()
    val member = segs[1].ident.toString()
    return (owner in setOf("Box", "Rc", "Arc", "NoDrop") && member == "new") ||
        (owner == "Box" && (member == "as_ref" || member == "as_mut")) ||
        ((owner == "Rc" || owner == "Arc") && member == "as_ref")
}

internal fun KotlinJ2KEmitter.isTransparentIdentityExpr(body: Expr, rawParamName: String): Boolean =
    when (body) {
        is Expr.Path -> {
            val pathSegs = body.path.segments
            val identText = pathSegs.first()?.ident?.toString()
            body.qself == null &&
                pathSegs.size == 1 &&
                identText?.removePrefix("r#") == rawParamName
        }
        is Expr.Paren -> isTransparentIdentityExpr(body.expr, rawParamName)
        is Expr.Group -> isTransparentIdentityExpr(body.expr, rawParamName)
        is Expr.Reference -> isTransparentIdentityExpr(body.expr, rawParamName)
        is Expr.BlockExpr -> {
            val single = body.block.stmts.singleOrNull() as? Stmt.ExprStmt
            single != null && single.semiToken == null && isTransparentIdentityExpr(single.expr, rawParamName)
        }
        is Expr.Call -> {
            val fnPath = (body.func as? Expr.Path)?.takeIf { it.qself == null }?.path
            val singleArg = body.args.toList().singleOrNull()
            fnPath != null && singleArg != null && isTransparentWrapperPath(fnPath) && isTransparentIdentityExpr(singleArg, rawParamName)
        }
        else -> false
    }

internal fun KotlinJ2KEmitter.isTransparentWrapperOrIdentityMapArg(argExpr: Expr): Boolean =
    when (argExpr) {
        is Expr.Path -> argExpr.qself == null && isTransparentWrapperPath(argExpr.path)
        is Expr.Closure -> {
            val singleInput = argExpr.inputs.toList().singleOrNull()
            val rawParam = (singleInput?.let(this::unwrapTransparentPat) as? Pat.Ident)?.ident?.toString()?.removePrefix("r#")
            rawParam != null && isTransparentIdentityExpr(argExpr.body, rawParam)
        }
        is Expr.Paren -> isTransparentWrapperOrIdentityMapArg(argExpr.expr)
        is Expr.Group -> isTransparentWrapperOrIdentityMapArg(argExpr.expr)
        else -> false
    }

internal fun KotlinJ2KEmitter.isSimpleTypeParamWhereTarget(ty: SynType): Boolean {
    val core = unwrapSynType(ty)
    val targetTy = if (core is SynType.Reference) unwrapSynType(core.elem) else core
    val pathTy = targetTy as? SynType.Path ?: return false
    if (pathTy.qself != null || pathTy.path.leadingColon != null) return false
    val pathSegs = pathTy.path.segments
    val singleSeg = pathSegs.toList().singleOrNull() ?: return false
    return singleSeg.arguments is PathArguments.None
}

internal fun KotlinJ2KEmitter.isValidKotlinIdentifierText(text: String): Boolean {
    if (text.isEmpty()) return false
    val first = text[0]
    if (!first.isLetter() && first != '_') return false
    return text.all { it.isLetterOrDigit() || it == '_' }
}

internal fun KotlinJ2KEmitter.extractLocalTypeAnnotation(pat: Pat, selfTypeName: String?): String? =
    when (pat) {
        is Pat.TypeAscription -> if (pat.ty is SynType.Infer) null else renderType(pat.ty, selfTypeName)
        is Pat.Reference -> extractLocalTypeAnnotation(pat.pat, selfTypeName)
        is Pat.PatParen -> extractLocalTypeAnnotation(pat.pat, selfTypeName)
        else -> null
    }

internal fun KotlinJ2KEmitter.collectGenericTypeParamNames(generics: Generics?): Set<String> {
    if (generics == null) return emptySet()
    return generics.params
        .toList()
        .mapNotNull { (it as? GenericParam.TypeParam)?.ident?.toString()?.let(::rustTypeIdentToKotlin) }
        .toSet()
}

internal fun KotlinJ2KEmitter.collectGenericConstParamNames(generics: Generics?): Set<String> {
    if (generics == null) return emptySet()
    return generics.params
        .toList()
        .mapNotNull { (it as? GenericParam.ConstParam)?.ident?.toString()?.let(::rustValueIdentToKotlin) }
        .toSet()
}

internal fun isCPointerWidthUnsignedTypeName(name: String): Boolean =
    name in C_POINTER_WIDTH_UNSIGNED_TYPE_NAMES

internal fun isCPointerWidthSignedTypeName(name: String): Boolean =
    name in C_POINTER_WIDTH_SIGNED_TYPE_NAMES

internal fun extractSinglePrimitiveTargetIdent(ty: SynType): String? {
    val pathTy = unwrapSynType(ty) as? SynType.Path ?: return null
    if (pathTy.qself != null) return null
    val segs = pathTy.path.segments.toList()
    if (segs.isEmpty()) return null
    val last = segs.last()
    if (last.arguments !is PathArguments.None) return null
    val validPrefix =
        segs.dropLast(1).all { seg ->
            val p = seg.ident.toString().removePrefix("r#")
            seg.arguments is PathArguments.None && (p in IGNORED_PATH_PREFIXES || p == "primitive")
        }
    return if (validPrefix) last.ident.toString().removePrefix("r#") else null
}

internal fun KotlinJ2KEmitter.resolveNumericKind(kotlinType: String, depth: Int = 0): NumericKind? {
    val base = kotlinType.trim()
    if (base.endsWith("?")) return null
    fun isUnqualifiedBuiltinShadowed(name: String): Boolean =
        name in inspector.typeAliasTargets ||
            name in inspector.declaredTypeNames ||
            name in headerContext.moduleDeclaredTypeNames ||
            importedSimpleNameToPkg[name]?.let { !it.startsWith("kotlin") } == true ||
            currentSubpackageString().let { sub -> sub.isNotEmpty() && "$sub.$name" in headerContext.crateNumericTypeKinds }
    when (base) {
        "Boolean", "kotlin.Boolean", "Char", "kotlin.Char", "String", "kotlin.String" -> return null
        "Unit", "kotlin.Unit", "Any", "kotlin.Any", "Nothing", "kotlin.Nothing" -> return null
        "kotlin.Byte" -> return NumericKind.I8
        "kotlin.Short" -> return NumericKind.I16
        "kotlin.Int" -> return NumericKind.I32
        "kotlin.Long" -> return NumericKind.I64
        "kotlin.UByte" -> return NumericKind.U8
        "kotlin.UShort" -> return NumericKind.U16
        "kotlin.UInt" -> return NumericKind.U32
        "kotlin.ULong" -> return NumericKind.U64
        "kotlin.Float" -> return NumericKind.F32
        "kotlin.Double" -> return NumericKind.F64
        "Byte" -> if (!isUnqualifiedBuiltinShadowed(base)) return NumericKind.I8
        "Short" -> if (!isUnqualifiedBuiltinShadowed(base)) return NumericKind.I16
        "Int" -> if (!isUnqualifiedBuiltinShadowed(base)) return NumericKind.I32
        "Long" -> if (!isUnqualifiedBuiltinShadowed(base)) return NumericKind.I64
        "UByte" -> if (!isUnqualifiedBuiltinShadowed(base)) return NumericKind.U8
        "UShort" -> if (!isUnqualifiedBuiltinShadowed(base)) return NumericKind.U16
        "UInt" -> if (!isUnqualifiedBuiltinShadowed(base)) return NumericKind.U32
        "ULong" -> if (!isUnqualifiedBuiltinShadowed(base)) return NumericKind.U64
        "Float" -> return if (isKotlinFloatShadowed()) null else NumericKind.F32
        "Double" -> if (!isUnqualifiedBuiltinShadowed(base)) return NumericKind.F64
        "I128" -> return NumericKind.I128
        "U128" -> return NumericKind.U128
        "Isize" -> return NumericKind.ISIZE
        "Usize" -> return NumericKind.USIZE
        "F16" -> return NumericKind.F16
        "F128" -> return NumericKind.F128
    }
    val simpleBase = base.substringAfterLast('.')
    val samePkgOrUnqualified = '.' !in base || base.substringBeforeLast('.') == headerContext.packageName

    if (depth < 8 && samePkgOrUnqualified) {
        val aliasTarget =
            inspector.typeAliasTargets[base]
                ?: inspector.typeAliasTargets[simpleBase]
                ?: inspector.typeAliasTargets[rustTypeIdentToKotlin(simpleBase)]
        if (aliasTarget != null) {
            if (!headerContext.rawAbiMode && unwrapSynType(aliasTarget) is SynType.Ptr) return null
            val primTarget = extractSinglePrimitiveTargetIdent(aliasTarget)
            if (primTarget == "usize") return NumericKind.USIZE
            if (primTarget == "isize") return NumericKind.ISIZE
            val prevParam = inExternParamType
            inExternParamType = false
            val renderedAlias =
                try {
                    renderType(aliasTarget, selfTypeName = null)
                } finally {
                    inExternParamType = prevParam
                }
            if (renderedAlias != base) {
                resolveNumericKind(renderedAlias, depth + 1)?.let { return it }
            }
        }
    }
    if (samePkgOrUnqualified &&
        (
            (simpleBase in inspector.declaredTypeNames && simpleBase !in inspector.typeAliasTargets) ||
                simpleBase in headerContext.moduleDeclaredNominalTypeNames
        ) &&
        simpleBase !in setOf("U128", "I128", "Usize", "Isize", "F16", "F128")
    ) {
        return null
    }
    val ofC = cNumberNamed(simpleBase)
    if (ofC != null && !crateHasItsOwn(ofC)) return ofC.kind
    if (ofC?.isLong == true) {
        val curSub = currentSubpackageString()
        if (curSub.isNotEmpty()) {
            numericKindFromScannerCode(headerContext.crateNumericTypeKinds["$curSub.$simpleBase"])?.let { return it }
        }
        return ofC.rustKindOn(activeCfgProfile)
    }
    for (variant in distinctBaseAndSimpleKeys(base, simpleBase)) {
        for (key in scopedAbiKeysForRenderedType(variant)) {
            if (isNonNumericScopedAbiKey(key)) return null
            numericKindFromScannerCode(headerContext.crateNumericTypeKinds[key])?.let { return it }
        }
    }
    if (isCPointerWidthSignedTypeName(simpleBase)) return NumericKind.ISIZE
    if (isCPointerWidthUnsignedTypeName(simpleBase)) return NumericKind.USIZE
    if (ofC != null) return ofC.rustKindOn(activeCfgProfile)
    return when (simpleBase) {
        "Int8T", "int8_t" -> NumericKind.I8
        "Int16T", "int16_t" -> NumericKind.I16
        "Int32T", "int32_t", "PidT", "pid_t", "ClockidT", "clockid_t", "WcharT", "wchar_t",
        "KeyT", "key_t", "IdT", "id_t", "SusecondsT", "suseconds_t",
        -> NumericKind.I32
        "Int64T", "int64_t", "OffT", "off_t", "Off64T", "off64_t",
        "TimeT", "time_t", "BlkcntT", "blkcnt_t", "BlksizeT", "blksize_t",
        -> NumericKind.I64
        "Uint8T", "uint8_t" -> NumericKind.U8
        "Uint16T", "uint16_t", "SaFamilyT", "sa_family_t", "InPortT", "in_port_t" ->
            NumericKind.U16
        "Uint32T", "uint32_t", "CanidT", "canid_t", "UidT", "uid_t", "GidT", "gid_t",
        "ModeT", "mode_t", "SocklenT", "socklen_t", "InAddrT", "in_addr_t",
        -> NumericKind.U32
        "Uint64T", "uint64_t" -> NumericKind.U64
        else -> null
    }
}

internal fun KotlinJ2KEmitter.renderTypedNumericInitializer(
    expr: Expr,
    kind: NumericKind?,
    indent: String,
    selfTypeName: String?,
): String {
    if (kind == NumericKind.I32 && !isNumericLiteralOperand(expr) && isPointerSized(expr, selfTypeName)) return renderKotlinIndex(expr, indent, selfTypeName)
    if (kind != null) withEndsAcrossC(expr, kind, selfTypeName)?.let { return renderTypedNumericInitializer(it, kind, indent, selfTypeName) }
    val prev = currentExpectedNumericKind
    currentExpectedNumericKind = kind
    val rendered =
        try {
            renderExpr(expr, indent, selfTypeName)
        } finally {
            currentExpectedNumericKind = prev
        }
    if (kind == null) return rendered
    val core = unwrapParenOrGroupExpr(unwrapTransparentCastExpr(expr))
    val isCompound = core is Expr.Binary || (core is Expr.Unary && (core.op is UnOp.NotOp || core.op is UnOp.Neg))
    if (!hasTopLevelOperatorOutsidePostfix(rendered) && isAlreadyRenderedAsNumericKind(rendered, kind)) return rendered
    val recv = if (isAtomicPostfixReceiver(expr, rendered)) rendered else "($rendered)"
    if (!isCompound) {
        if (core is Expr.Lit) return rendered
        val inferred = inferExprNumericKind(expr, selfTypeName)
        if (inferred == null || inferred == kind) return rendered
        return when (kind) {
            NumericKind.F16 -> convertNumericReceiver(recv, "F16", inferred)
            NumericKind.F128 -> convertNumericReceiver(recv, "F128", inferred)
            NumericKind.I128, NumericKind.U128 -> rendered
            else -> {
                val suffix = NUMERIC_SUFFIX_BY_KIND.getValue(kind)
                if (rendered.endsWith(suffix)) {
                    rendered
                } else {
                    val emitted = "$recv$suffix"
                    recordNumericConversionCall(suffix.removePrefix(".").removeSuffix("()"), emitted, inferred)
                    emitted
                }
            }
        }
    }
    val isBitwiseCompound =
        (
            core is Expr.Binary &&
                (core.op is BinOp.BitAnd || core.op is BinOp.BitOr || core.op is BinOp.BitXor || core.op is BinOp.Shl || core.op is BinOp.Shr)
        ) ||
            (core is Expr.Unary && core.op is UnOp.NotOp)
    if ((kind == NumericKind.U8 || kind == NumericKind.U16) && isBitwiseCompound && inferExprNumericKind(core, selfTypeName) == kind) {
        return rendered
    }
    if (kind == NumericKind.U8 || kind == NumericKind.U16 || kind == NumericKind.I8 || kind == NumericKind.I16) {
        val suffix = NUMERIC_SUFFIX_BY_KIND.getValue(kind)
        return if (!hasTopLevelOperatorOutsidePostfix(rendered) && rendered.endsWith(suffix)) rendered else "$recv$suffix"
    }
    if (!isAlreadyRenderedAsNumericKind(rendered, kind) &&
        kind !in setOf(NumericKind.I128, NumericKind.U128, NumericKind.F16, NumericKind.F128)
    ) {
        val inferred = inferExprNumericKind(core, selfTypeName)
        if (inferred != null && inferred != kind) {
            val suffix = NUMERIC_SUFFIX_BY_KIND.getValue(kind)
            return if (!hasTopLevelOperatorOutsidePostfix(rendered) && rendered.endsWith(suffix)) {
                rendered
            } else {
                val emitted = "$recv$suffix"
                recordNumericConversionCall(suffix.removePrefix(".").removeSuffix("()"), emitted, inferred)
                emitted
            }
        }
    }
    return rendered
}

internal fun KotlinJ2KEmitter.renderPointerType(ptr: SynType.Ptr, selfTypeName: String?): String {
    if (headerContext.rawAbiMode) return "Long"
    val prevParam = inExternParamType
    inExternParamType = false
    return try {
        val rawPointee = renderType(ptr.elem, selfTypeName)
        val pointee =
            if (ptr.mutability is PointerMutability.Mut && rawPointee.startsWith("List<")) {
                "MutableList<${rawPointee.removePrefix("List<")}"
            } else {
                rawPointee
            }
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val ptrClass = if (ptr.mutability is PointerMutability.Mut) "MutPtr" else "ConstPtr"
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.$ptrClass")
        "$ptrClass<$pointee>"
    } finally {
        inExternParamType = prevParam
    }
}

internal fun KotlinJ2KEmitter.isAlreadyNullableRenderedType(rendered: String): Boolean =
    rendered.trim().endsWith("?") || isOptionFnTypeAliasRenderedType(rendered)

internal fun KotlinJ2KEmitter.isOptionFnTypeAliasRenderedType(rendered: String): Boolean {
    val trimmed = rendered.trim().removeSuffix("?")
    val simple = trimmed.substringAfterLast('.')
    if (inspector.typeAliasTargets[simple]?.let(::unwrapSynType)?.let(::extractOptionBareFn) != null) {
        return true
    }
    return scopedAbiKeysForRenderedType(trimmed).any { it in headerContext.crateOptionFnTypes }
}

internal fun KotlinJ2KEmitter.extractOptionBareFn(ty: SynType): SynType.FnPtr? {
    val pathTy = unwrapSynType(ty) as? SynType.Path ?: return null
    if (pathTy.qself != null) return null
    val segs = pathTy.path.segments.toList()
    if (segs.isEmpty()) return null
    val last = segs.last()
    if (last.ident.toString() != "Option") return null
    if (segs.dropLast(1).any { it.ident.toString() !in STDLIB_TYPE_PATH_PREFIXES }) return null
    val angle = last.arguments as? PathArguments.AngleBracketed ?: return null
    val args = angle.args.toList()
    if (args.size != 1) return null
    val inner = (args[0] as? GenericArgument.TypeArg)?.type?.let(::unwrapSynType) ?: return null
    return inner as? SynType.FnPtr
}

/**
 * The type of one parameter of a function-pointer type. Where the pointer has a C ABI, the parameter is what the
 * same parameter of a foreign function declaration is, so that a bound C function is a value of the type.
 */
private fun KotlinJ2KEmitter.renderBareFnInputType(
    ty: SynType,
    paramName: String,
    selfTypeName: String?,
    hasAbi: Boolean,
): String {
    if (!hasAbi || headerContext.rawAbiMode) return renderType(ty, selfTypeName)
    val prevParam = inExternParamType
    inExternParamType = true
    return try {
        foreignSharedReferenceAsObject(ty, paramName)?.first ?: renderType(ty, selfTypeName)
    } finally {
        inExternParamType = prevParam
    }
}

internal fun KotlinJ2KEmitter.synthesizeOrReuseBareFnSam(ty: SynType.FnPtr, selfTypeName: String?): String {
    val prevHint = currentSamNameHint
    val prevExternAbi = inExternAbiSignature
    currentSamNameHint = null
    inExternAbiSignature = prevExternAbi || (ty.abi != null)
    val (inputTypes, outType) =
        try {
            val ins = ty.inputs.toList().mapIndexed { idx, arg -> renderBareFnInputType(arg.ty, "arg$idx", selfTypeName, hasAbi = ty.abi != null) }
            val out = extractReturnSynType(ty.output)?.let { renderType(it, selfTypeName) } ?: "Unit"
            ins to out
        } finally {
            currentSamNameHint = prevHint
            inExternAbiSignature = prevExternAbi
        }
    val referencedIds =
        buildSet {
            for (inTy in inputTypes) addAll(KotlinTokenWalker(inTy).collectFilteredIdentifiers())
            addAll(KotlinTokenWalker(outType).collectFilteredIdentifiers())
        }
    val referencesGeneric = activeTypeParamNames.any { it in referencedIds }
    val hasUnboundSingleUpperParam =
        referencedIds.any { id ->
            id.length == 1 &&
                id[0].isUpperCase() &&
                id !in inspector.declaredTypeNames &&
                id !in importedSimpleNameToPkg
        }
    if (referencesGeneric || hasUnboundSingleUpperParam || inSignatureInspectionDefScope) {
        return "(${inputTypes.joinToString(", ")}) -> $outType"
    }
    val shapeKey = "(${inputTypes.joinToString(", ")})->$outType"
    synthesizedSamNamesByShape[shapeKey]?.let { return it }
    val testCallbacks = TranslationSession.testCallbacks
    testCallbacks?.byShape?.get(shapeKey)?.let { return it }

    val defaultSamBase =
        if (currentSamNameHint == null) {
            val fileStem = headerContext.portLintSourcePath?.substringAfterLast('/')?.removeSuffix(".rs")
            val modStem = fileStem?.let { rustModuleIdentToKotlin(it.replace('-', '_')) }
            val pkg = headerContext.packageName.orEmpty()
            if (fileStem != null &&
                modStem != null &&
                fileStem !in setOf("mod", "lib", "main") &&
                pkg.isNotEmpty() &&
                pkg != modStem &&
                !pkg.endsWith(".$modStem")
            ) {
                "${rustTypeIdentToKotlin(fileStem)}FnCallback"
            } else {
                "FnCallback"
            }
        } else {
            currentSamNameHint!!
        }
    val rawCandidate = rustTypeIdentToKotlin(defaultSamBase)
    var candidate = rawCandidate
    var suffixIdx = 1
    while (candidate in inspector.declaredTypeNames || candidate in synthesizedSamDeclarations || testCallbacks?.byShape?.containsValue(candidate) == true) {
        candidate = "$rawCandidate$suffixIdx"
        suffixIdx++
    }
    inspector.declaredTypeNames += candidate
    synthesizedSamNamesByShape[shapeKey] = candidate
    testCallbacks?.declare(shapeKey, candidate)
    synthesizedSamDeclarations[candidate] = renderBareFnSamInterface("public ", candidate, ty, "")
    return candidate
}

internal fun KotlinJ2KEmitter.renderBareFnSamInterface(
    vis: String,
    samName: String,
    bareFn: SynType.FnPtr,
    indent: String,
): String {
    val prevHint = currentSamNameHint
    val prevExternAbi = inExternAbiSignature
    currentSamNameHint = null
    inExternAbiSignature = prevExternAbi || (bareFn.abi != null)
    return try {
        val usedNames = hashSetOf<String>()
        val paramTypes = mutableListOf<String>()
        val params =
            bareFn.inputs.toList().mapIndexed { idx, arg ->
                val argIdent = arg.name?.ident
                val rawIdent = argIdent?.toString()?.removePrefix("r#")
                val rawName = rawIdent?.takeIf { it.isNotEmpty() && it != "_" }
                val rawBase = rawName?.let(::rustValueIdentToKotlin) ?: "arg$idx"
                val baseName = if (rawBase == "errno") "errnum" else rawBase
                val pName = if (usedNames.add(baseName)) baseName else "${baseName}$idx"
                usedNames.add(pName)
                val pType = renderBareFnInputType(arg.ty, pName, selfTypeName = null, hasAbi = bareFn.abi != null)
                paramTypes += pType
                "$pName: $pType"
            }
        val retType = extractReturnSynType(bareFn.output)?.let { renderType(it, selfTypeName = null) } ?: "Unit"
        val shapeKey = "(${paramTypes.joinToString(", ")})->$retType"
        if (shapeKey !in synthesizedSamNamesByShape) {
            synthesizedSamNamesByShape[shapeKey] = samName
        }
        if (samName !in synthesizedSamFnPtrByName) {
            synthesizedSamFnPtrByName[samName] = bareFn
        }
        if (samName !in synthesizedSamDefaultsByName) {
            val retDefault = if (retType == "Unit") "" else renderFallbackDefaultForRenderedType(retType)
            val lambdaParams = if (paramTypes.isEmpty()) "" else paramTypes.indices.joinToString(", ") { "_" } + " -> "
            synthesizedSamDefaultsByName[samName] =
                if (lambdaParams.isEmpty() && retDefault.isEmpty()) {
                    "$samName {}"
                } else {
                    "$samName { ${(lambdaParams + retDefault).trim()} }"
                }
        }
        val retSuffix = if (retType == "Unit") "" else ": $retType"
        val joinedParams = params.joinToString(", ")
        "$indent${vis}fun interface $samName {\n$indent    public operator fun invoke($joinedParams)$retSuffix\n$indent}"
    } finally {
        currentSamNameHint = prevHint
        inExternAbiSignature = prevExternAbi
    }
}

internal fun KotlinJ2KEmitter.extractEnumReprKotlinType(attrs: List<Attribute>): String? =
    extractEnumReprRustIdent(attrs)?.let(::rustTypeIdentToKotlin)

internal fun extractEnumReprRustIdent(attrs: List<Attribute>): String? {
    for (attr in attrs) {
        val meta = attr.meta
        if (meta is Meta.List && meta.path.isIdent("repr")) {
            val cursor = RustTokenCursor(meta.tokens.clone().toList())
            for (idx in 0 until cursor.size) {
                val ident = cursor.identAt(idx) ?: continue
                if (ident != "C" && ident != "transparent" && ident != "packed" && ident != "align") {
                    return ident
                }
            }
        }
    }
    return null
}

internal fun KotlinJ2KEmitter.hasReprSimdAttr(attrs: List<Attribute>): Boolean =
    attrs.any { attr ->
        val meta = attr.meta as? Meta.List ?: return@any false
        if (!meta.path.isIdent("repr")) return@any false
        val cursor = RustTokenCursor(meta.tokens.clone().toList())
        (0 until cursor.size).any { cursor.identAt(it) == "simd" }
    }

internal fun KotlinJ2KEmitter.isStdlibAnyPathSegments(segNames: List<String>): Boolean {
    if (segNames.isEmpty()) return false
    val last = segNames.last()
    if (last != "Any" && last != "TypeId") return false
    if ("Any" in inspector.declaredTraitsByName || "TypeId" in inspector.declaredTypeNames) return false
    if (segNames.size == 1) return true
    val prefix = segNames.dropLast(1)
    return prefix == listOf("any") ||
        prefix == listOf("std", "any") ||
        prefix == listOf("core", "any")
}

internal fun KotlinJ2KEmitter.isStdlibDynAnyTraitObject(ty: SynType.TraitObject): Boolean {
    if ("Any" in inspector.declaredTraitsByName || "TypeId" in inspector.declaredTypeNames) return false
    var sawStdlibAny = false
    for (bound in ty.bounds.toList()) {
        when (bound) {
            is TypeParamBound.LifetimeBound -> continue
            is TypeParamBound.Trait -> {
                if (bound.maybe != null) continue
                val segs = bound.path.segments.toList()
                val segNames = segs.map { it.ident.toString() }
                val last = segNames.lastOrNull() ?: return false
                if (last in setOf("Send", "Sync", "Unpin")) continue
                if (last == "Any" && isStdlibAnyPathSegments(segNames)) {
                    sawStdlibAny = true
                } else {
                    return false
                }
            }
            else -> return false
        }
    }
    return sawStdlibAny
}

internal fun KotlinJ2KEmitter.isSuppressedStdlibModuleAlias(id: String): Boolean {
    val imp = scopeBuilder.resolveModuleBinding(id)?.importedPath ?: return false
    val segs = imp.split('.')
    val modLeaf = segs.lastOrNull()?.removePrefix("r#") ?: return false
    if (modLeaf !in STDLIB_UNIMPORTED_SUBMODULES) return false
    if (segs.size == 2) {
        val isStdCrate =
            segs[0] in STDLIB_CRATE_ROOTS ||
                (segs[0] == "crate" && headerContext.packageName?.startsWith("io.github.kotlinmania.rustlang.") == true)
        if (isStdCrate && segs[1].firstOrNull()?.isLowerCase() == true && !isKnownFunctionLeafIdent(segs[1])) {
            return true
        }
    }
    return segs.size == 6 &&
        segs[0] == "io" &&
        segs[1] == "github" &&
        segs[2] == "kotlinmania" &&
        segs[3] == "rustlang" &&
        segs[5].firstOrNull()?.isLowerCase() == true &&
        !isKnownFunctionLeafIdent(segs[5])
}

private fun distinctBaseAndSimpleKeys(base: String, simpleBase: String): List<String> =
    if (simpleBase != base) listOf(base, simpleBase) else listOf(base)

internal fun KotlinJ2KEmitter.isNonNominalOnlyTrait(ktTrait: String): Boolean =
    isPrimitiveOnlyLocalTrait(ktTrait) || ktTrait in headerContext.crateNonNominalOnlyTraits

internal fun KotlinJ2KEmitter.isPrimitiveOnlyLocalTrait(ktTrait: String): Boolean {
    val traitDecl = inspector.declaredTraitsByName[ktTrait] ?: return false
    if (traitDecl.vis !is Visibility.Inherited) return false
    val usedAsSupertrait =
        inspector.declaredTraitsByName.values.any { other ->
            other.supertraits.toList().any { sup ->
                (sup as? TypeParamBound.Trait)?.path?.lastKotlinTypeName() == ktTrait
            }
        }
    if (usedAsSupertrait) return false
    val traitImpls =
        sameFileNestedItems(file.items).filterIsInstance<Item.Impl>().filter { implItem ->
            implItem.traitPath?.path?.lastKotlinTypeName() == ktTrait
        }
    return traitImpls.isNotEmpty() &&
        traitImpls.all { implItem ->
            val selfKt = renderImplSelfTypeForInspection(implItem).removeSuffix("?").trim()
            selfKt in KOTLIN_JVM_VALUE_TYPES || resolveNumericKind(selfKt) != null
        }
}

internal fun synTypeHasSelfInsideInvariantTypeArg(ty: SynType): Boolean =
    when (val u = unwrapSynType(ty)) {
        is SynType.Reference -> synTypeHasSelfInsideInvariantTypeArg(u.elem)
        is SynType.Ptr -> synTypeHasSelfInsideInvariantTypeArg(u.elem)
        is SynType.Slice -> synTypeHasSelfInsideInvariantTypeArg(u.elem)
        is SynType.Array -> synTypeHasSelfInsideInvariantTypeArg(u.elem)
        is SynType.Tuple -> u.elems.toList().any(::synTypeHasSelfInsideInvariantTypeArg)
        is SynType.Path -> {
            val lastSeg = u.path.segments.last()
            val lastName = lastSeg?.ident?.toString()?.removePrefix("r#")
            val angle = lastSeg?.arguments as? PathArguments.AngleBracketed
            if (angle != null) {
                val typeArgs = angle.args.toList().filterIsInstance<GenericArgument.TypeArg>()
                if (lastName == "Option") {
                    typeArgs.any { synTypeHasSelfInsideInvariantTypeArg(it.type) }
                } else {
                    typeArgs.any { synTypeReferencesDirectSelf(it.type) }
                }
            } else {
                false
            }
        }
        else -> false
    }

internal fun KotlinJ2KEmitter.isStarProjectableSelfBoundTrait(
    ktTrait: String,
    resolvedDecl: Item.Trait?,
    visited: MutableSet<String> = linkedSetOf(),
): Boolean {
    if (!visited.add(ktTrait)) return false
    val decl = resolvedDecl ?: lookupDeclaredTraitAst(ktTrait) ?: return false
    for (member in decl.items) {
        if (traitItemHasDocOnlyCfg(member)) continue
        when (member) {
            is TraitItem.Const -> {
                if (synTypeReferencesDirectSelf(member.ty)) return false
            }
            is TraitItem.Fn -> {
                val retTy =
                    when (val out = member.sig.output) {
                        is ReturnType.Default -> null
                        is ReturnType.TypeReturn -> out.ty
                    }
                if (member.default != null) {
                    if (retTy != null && synTypeHasSelfInsideInvariantTypeArg(retTy)) return false
                    continue
                }
                for (arg in member.sig.inputs.toList()) {
                    if (arg is FnArg.Typed && synTypeReferencesDirectSelf(arg.patType.ty)) {
                        return false
                    }
                }
                if (retTy != null && synTypeReferencesDirectSelf(retTy)) return false
            }
            else -> {}
        }
    }
    for (sup in decl.supertraits.toList()) {
        val superTrait = (sup as? TypeParamBound.Trait)?.takeIf { it.maybe == null } ?: continue
        val superKt = superTrait.path.lastKotlinTypeName() ?: continue
        if (isSelfParameterizedTraitName(superKt) && !isStarProjectableSelfBoundTrait(superKt, null, visited)) {
            return false
        }
    }
    return true
}

private fun KotlinJ2KEmitter.isNonNumericScopedAbiKey(key: String): Boolean {
    val scopedDef = headerContext.crateTypeAliasDefaults[key]
    return key in headerContext.cratePointerTypeAliases ||
        key in headerContext.crateOptionFnTypes ||
        key in headerContext.crateStructFieldNames ||
        (
            scopedDef != null &&
                // `0u.toUsize()` is a number.
                !scopedDef.first().isDigit() &&
                scopedDef !in setOf("I128()", "U128()", "F16()", "F128()") &&
                (scopedDef.endsWith("()") || scopedDef.endsWith("(0)") || scopedDef == "emptyList()" || (!headerContext.rawAbiMode && scopedDef == "null"))
        )
}

internal fun KotlinJ2KEmitter.resolveOwnerAssocTypeForLifting(
    ownerRendered: String,
    assocKt: String,
    currentSelfTypeName: String?,
): String? {
    val ownerSimple = ownerRendered.headKotlinTypePath()
    inspector.ownerAssocTypes[ownerSimple]?.let { ownerAssocs ->
        val assocSyn =
            ownerAssocs[assocKt]
                ?: ownerAssocs.entries.firstOrNull { rustTypeIdentToKotlin(it.key) == assocKt }?.value
        if (assocSyn != null) {
            return if (ownerSimple != currentSelfTypeName?.headKotlinTypePath()) {
                val prevAssoc = currentImplAssocTypes
                currentImplAssocTypes = emptyMap()
                try {
                    renderType(assocSyn, ownerRendered)
                } finally {
                    currentImplAssocTypes = prevAssoc
                }
            } else {
                renderType(assocSyn, ownerRendered)
            }
        }
    }
    var crossMatch: Pair<String, String?>? = null
    for (scoped in scopedAbiKeysForRenderedType(ownerSimple)) {
        crossMatch = headerContext.crateOwnerAssocTypeTargets[scoped]?.get(assocKt)
        if (crossMatch != null) break
    }
    if (crossMatch == null) {
        crossMatch = headerContext.crateOwnerAssocTypeTargets[ownerSimple]?.get(assocKt)
    }
    val (targetSimple, targetSubpkg) = crossMatch ?: return null
    if (targetSimple == "Self") return ownerRendered
    val resolved =
        if (targetSubpkg != null && targetSimple !in inspector.declaredTypeNames) {
            val nsPrefix = currentNamespacePrefix()
            if (nsPrefix != null) {
                val targetPkg = if (targetSubpkg.isEmpty()) nsPrefix else "$nsPrefix.$targetSubpkg"
                bindOrQualifyResolvedCrossSymbol("$targetPkg.$targetSimple")
            } else {
                targetSimple
            }
        } else {
            targetSimple
        }
    return appendTraitWildcardsIfGenericTrait(resolved, targetSimple, targetSubpkg)
}
