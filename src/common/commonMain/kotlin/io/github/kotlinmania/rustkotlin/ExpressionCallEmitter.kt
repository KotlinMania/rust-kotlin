package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.procmacro2.Span
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PathSegment
import io.github.kotlinmania.syn.PathSegmentList
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.RangeLimits
import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.token.PathSep

private val HOMOGENEOUS_BINARY_SIMD_INTRINSICS: Set<String>
    get() = activeRules().words("homogeneousBinarySimdIntrinsics")

private val COMPANION_CONVERT_PRIMITIVES: Set<String>
    get() = activeRules().unionWords("integerCompanionMinMaxOwners", "companionConvertPrimitivesExtra")

private val KNOWN_STD_UFCS_RECEIVER_METHODS: Set<String>
    get() = activeRules().words("knownStdUfcsReceiverMethods")

internal val PRIMITIVE_BINARY_OP_ARG_METHODS: Set<String> =
    setOf(
        "checked_add",
        "checked_sub",
        "checked_mul",
        "checked_div",
        "checked_rem",
        "wrapping_add",
        "wrapping_sub",
        "wrapping_mul",
        "saturating_add",
        "saturating_sub",
        "saturating_mul",
        "overflowing_add",
        "overflowing_sub",
        "overflowing_mul",
    )

private val STD_ENV_OS_STR_PARAMETERS = mapOf("variable" to 1, "varOs" to 1, "setVar" to 2, "removeVar" to 1)

private fun isFmtTraitMethodCallee(calleeBase: String): Boolean {
    if (!calleeBase.endsWith(".fmt")) return false
    val owner = calleeBase.removeSuffix(".fmt").substringAfterLast('.')
    return owner in FMT_TRAIT_NAMES
}

internal fun KotlinJ2KEmitter.sourceFormatterTraitName(sourcePath: List<String>): String? {
    val first = sourcePath.firstOrNull() ?: return null
    val importPath = scopeBuilder.resolveModuleBinding(first)?.importedPath
    val path =
        if (importPath != null) {
            importPath.replace("::", ".").split('.') + sourcePath.drop(1)
        } else {
            rewriteCrateRootAliasAndReexportSegments(sourcePath)
        }
    val trait = path.lastOrNull()?.takeIf { it in FMT_TRAIT_NAMES } ?: return null
    val core = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val std = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
    val currentPackage = headerContext.packageName.orEmpty()
    return when (path.dropLast(1).joinToString(".")) {
        "core.fmt", "std.fmt", "$core.fmt", "$std.fmt" -> trait
        "crate.fmt" -> trait.takeIf { currentPackage.startsWith("$core.") || currentPackage.startsWith("$std.") }
        "fmt" ->
            trait.takeIf {
                "fmt" !in inspector.localInlineModuleNames && "fmt" !in inspector.localExternalModuleNames &&
                    (currentPackage.startsWith("$core.") || currentPackage.startsWith("$std."))
            }
        "" -> trait.takeIf { currentPackage == "$core.fmt" }
        else -> null
    }
}

internal data class SourceFormatterDispatch(
    val method: String,
    val providerPackage: String? = null,
    val receiverGenericArguments: List<GenericArgument> = emptyList(),
)

internal fun KotlinJ2KEmitter.resolveSourceFormatterDispatch(
    call: Expr.Call,
    selfTypeName: String?,
): SourceFormatterDispatch? {
    if (!headerContext.scalarChar || call.args.size != 2) return null
    val func = unwrapParenOrGroupExpr(call.func) as? Expr.Path ?: return null
    val segments = func.path.cleanIdentStrings()
    if (segments.lastOrNull() != "fmt") return null
    val trait = sourceFormatterTraitName(segments.take(func.qself?.position ?: segments.lastIndex)) ?: return null
    val receiver = call.args[0]
    val sourceType = func.qself?.ty?.takeUnless { unwrapSynType(it) is SynType.Infer } ?: sourceInitializerType(receiver)
    val pointee = sourceType?.let(::unwrapSynType)?.let { if (it is SynType.Reference) unwrapSynType(it.elem) else it }
    val renderedType = pointee?.let { renderType(it, selfTypeName) } ?: inferExprRenderedType(receiver, selfTypeName) ?: return null
    if (isRuntimeRustCharType(renderedType)) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        return SourceFormatterDispatch(sourceFormatterExtensionName(trait, pointee), "$coreNs.fmt")
    }
    val receiverType = pointee ?: renderedKotlinTypeToSynType(renderedType) ?: return null
    val receiverDesc = describeSourceFormatterReceiver(receiverType)
    val subpackage = headerContext.crateStandaloneTraitImplSubpackages[trait to receiverDesc]
    if (subpackage != null && Triple(trait, receiverDesc, "fmt") in headerContext.crateStandaloneTraitImplReceiverMethods) {
        val root = currentNamespacePrefix() ?: return null
        val provider = if (subpackage.isEmpty()) root else "$root.$subpackage"
        val args =
            (receiverType as? SynType.Path)
                ?.path
                ?.segments
                ?.last()
                ?.arguments as? PathArguments.AngleBracketed
        return SourceFormatterDispatch(sourceFormatterExtensionName(trait, receiverType), provider, args?.args?.toList().orEmpty())
    }
    val owner = renderedType.simpleKotlinTypeName()
    val localMember = owner in inspector.attachableTypeNames && "fmt" in inspector.instanceMethodsByType[owner].orEmpty()
    return SourceFormatterDispatch("fmt").takeIf { localMember || hasCrossFileDirectReceiverMethod(owner, "fmt", "fmt", 1) }
}

/**
 * Shared state and argument/callee lowering operations for a single `syn.Expr.Call` emission.
 */
internal class CallLoweringContext(
    val emitter: KotlinJ2KEmitter,
    val expr: Expr.Call,
    val indent: String,
    val selfTypeName: String?,
) {
    val rawArgs: List<Expr> = expr.args.toList()
    val nonUnitArgs: List<Expr> = rawArgs.filterNot { it is Expr.Tuple && it.elems.isEmpty() }
    val plainFuncPath: Expr.Path? = (expr.func as? Expr.Path)?.takeIf { it.qself == null }
    val rawFuncPathSegs: List<String> =
        run {
            val path = plainFuncPath?.path ?: return@run emptyList()
            path.segments.toList().map { it.ident.toString().removePrefix("r#") }
        }
    var callee: String = ""
        set(value) {
            field = value
            calleeShape = KotlinCalleeShape.parse(value)
        }
    var calleeShape: KotlinCalleeShape = KotlinCalleeShape.parse("")
        private set
    val calleeBase: String
        get() = calleeShape.erasedBasePath

    val turbofishSuffix: String
        get() = calleeShape.typeArgsSuffix

    fun renderArg(idx: Int): String = emitter.renderExpr(nonUnitArgs[idx], indent, selfTypeName)

    fun renderNeutralArg(argExpr: Expr): String {
        val savedKind = emitter.currentExpectedNumericKind
        val savedParseTarget = emitter.currentExpectedParseTargetType
        emitter.currentExpectedNumericKind = null
        emitter.currentExpectedParseTargetType = null
        return try {
            emitter.renderExpr(argExpr, indent, selfTypeName)
        } finally {
            emitter.currentExpectedNumericKind = savedKind
            emitter.currentExpectedParseTargetType = savedParseTarget
        }
    }

    fun matchesCalleeOrSuffix(target: String): Boolean =
        calleeBase == target || calleeBase.endsWith(".$target")

    fun renderStandardCall(): String {
        emitter.renderStaticPrimitiveCall(expr, nonUnitArgs, indent, selfTypeName)?.let { return it }
        (emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path)
            ?.takeIf { it.qself != null }
            ?.let { qCallPath ->
                val qs = qCallPath.qself!!
                val allSegs = qCallPath.path.segments.toList()
                if (qs.position > 0 && qs.position < allSegs.size && nonUnitArgs.isNotEmpty()) {
                    val traitKt = rustTypeIdentToKotlin(allSegs[qs.position - 1].ident.toString())
                    val fnKt = rustFunctionIdentToKotlin(allSegs.last().ident.toString())
                    val selfDesc = emitter.describeSynTypeForDisambiguation(qs.ty)
                    val directSubpkg = emitter.headerContext.crateStandaloneTraitImplSubpackages[traitKt to selfDesc]
                    val blanketSubpkg =
                        if (directSubpkg == null) {
                            emitter.headerContext.crateStandaloneTraitImplSubpackages[traitKt to "T"]
                        } else {
                            null
                        }
                    val matchedSelfDesc =
                        when {
                            directSubpkg != null -> selfDesc
                            blanketSubpkg != null -> "T"
                            else -> selfDesc
                        }
                    val targetSubpkg = directSubpkg ?: blanketSubpkg
                    val qsOwnerKt =
                        if ((unwrapSynType(qs.ty) as? SynType.Path)?.path?.isIdent("Self") == true) {
                            selfTypeName?.headKotlinTypePath()?.simpleKotlinTypeName()
                        } else {
                            emitter.renderType(qs.ty, selfTypeName).headKotlinTypePath().simpleKotlinTypeName()
                        }
                    val hasSameFileSelfTraitReceiver =
                        qsOwnerKt != null &&
                            sameFileNestedItems(emitter.file.items).filterIsInstance<Item.Impl>().any { imp ->
                                !itemHasDocOnlyCfg(imp) &&
                                    imp.traitPath?.path?.lastKotlinTypeName() == traitKt &&
                                    emitter.renderType(imp.selfType, null).headKotlinTypePath().simpleKotlinTypeName() == qsOwnerKt &&
                                    imp.items.filterIsInstance<ImplItem.Fn>().any { fn ->
                                        !implItemHasDocOnlyCfg(fn) &&
                                            fn.sig.hasSelfReceiver() &&
                                            rustFunctionIdentToKotlin(fn.sig.cleanFnName()) == fnKt
                                    }
                            }
                    if (hasSameFileSelfTraitReceiver ||
                        (
                            targetSubpkg != null &&
                                Triple(traitKt, matchedSelfDesc, fnKt) in emitter.headerContext.crateStandaloneTraitImplReceiverMethods
                        )
                    ) {
                        val traitPreStmts = mutableListOf<String>()
                        val traitPostStmts = mutableListOf<String>()
                        val prevUsedCallFrameVar = usedCallFrameVar
                        usedCallFrameVar = null
                        val renderedReceiverArgs = renderCallArguments(calleeShape.basePath, null, traitPreStmts, traitPostStmts)
                        val traitCallFrameVar = usedCallFrameVar
                        usedCallFrameVar = prevUsedCallFrameVar
                        if (renderedReceiverArgs.isNotEmpty()) {
                            if (!hasSameFileSelfTraitReceiver && targetSubpkg != null) {
                                val nsPrefix = emitter.currentNamespacePrefix()
                                if (nsPrefix != null) {
                                    val targetPkg = if (targetSubpkg.isEmpty()) nsPrefix else "$nsPrefix.$targetSubpkg"
                                    if (emitter.headerContext.packageName != targetPkg) {
                                        CoreIntrinsicLowering.registerCoreImport(emitter, "$targetPkg.$fnKt")
                                    }
                                }
                            }
                            val recvRendered = renderedReceiverArgs[0].trim()
                            val recvAtom = if (emitter.isAtomicPostfixReceiver(rawArgs[0], recvRendered)) recvRendered else "($recvRendered)"
                            val rest = renderedReceiverArgs.drop(1).joinToString(", ")
                            return emitter.wrapCallWithSubsliceStmts("$recvAtom.$fnKt($rest)", traitPreStmts, traitPostStmts, traitCallFrameVar)
                        }
                    }
                }
            }
        val resolvedStandaloneStatic = resolveStandaloneStaticTraitCall()
        resolvedStandaloneStatic?.let { callee = emitter.bindOrQualifyResolvedCrossSymbol(it.kotlinFunction) }
        resolveLocalStructStaticCall()?.let { callee = it }
        val plainCalleeBase = calleeShape.basePath
        emitter.registerCompanionExtensionImportIfNeeded(plainCalleeBase)
        val calleeParamNumericKinds = resolveCalleeParamNumericKinds(plainCalleeBase)
        val subslicePreStmts = mutableListOf<String>()
        val subslicePostStmts = mutableListOf<String>()
        val savedParseTarget = emitter.currentExpectedParseTargetType
        usedCallFrameVar = null
        val rawArgList =
            renderCallArguments(plainCalleeBase, calleeParamNumericKinds, subslicePreStmts, subslicePostStmts).mapIndexed { idx, rendered ->
                if (resolvedStandaloneStatic != null &&
                    !emitter.hasCrateDeclaredTrait("Iterator") &&
                    rendered.endsWith(".iterator()") &&
                    idx == 0 &&
                    (plainCalleeBase.contains("FromIter") || plainCalleeBase.contains("fromIter")) &&
                    !plainCalleeBase.contains("specFromIter") &&
                    !plainCalleeBase.contains("SpecFromIter")
                ) {
                    rendered.removeSuffix(".iterator()")
                } else {
                    rendered
                }
            }

        tryRenderSelfOrUfcsTraitCall(plainCalleeBase, rawArgList)?.let {
            return emitter.wrapCallWithSubsliceStmts(it, subslicePreStmts, subslicePostStmts, usedCallFrameVar)
        }

        plainFuncPath?.let { fp ->
            emitter.resolveLocalDeriveDefaultStructCall(fp, rawArgs.size)?.let { (ownerKt, structItem) ->
                val fieldItems =
                    when (val fields = structItem.fields) {
                        is Fields.Named -> fields.fields.named.toList()
                        is Fields.Unnamed -> fields.fields.unnamed.toList()
                        is Fields.Unit -> return ownerKt
                    }
                val defaultArgs =
                    fieldItems
                        .filterNot { isDocOnlyCfgAttribute(it.attrs) }
                        .joinToString(", ") { field ->
                            val ft = emitter.renderType(field.ty, ownerKt)
                            emitter.renderStructFieldDefault(field.ty, ft, ownerKt)
                        }
                return "$ownerKt($defaultArgs)"
            }
        }

        val methodKt = calleeShape.memberName
        if (methodKt.isNotEmpty() &&
            (plainCalleeBase == "Step.$methodKt" || plainCalleeBase.endsWith(".Step.$methodKt")) &&
            rawArgs.isNotEmpty()
        ) {
            val rawMethod =
                plainFuncPath
                    ?.path
                    ?.segments
                    ?.toList()
                    ?.lastOrNull()
                    ?.cleanIdent() ?: methodKt
            val arg0Ty = emitter.inferExprRenderedType(rawArgs[0], selfTypeName)?.removeSuffix("?")?.trim()
            if (arg0Ty != null && arg0Ty in COMPANION_CAPABLE_VALUE_TYPES) {
                return "$arg0Ty.$methodKt(${rawArgList.joinToString(", ")})"
            }
            if (emitter.currentStandaloneImplTraitPath?.lastCleanIdent() == "Step" &&
                arg0Ty != null &&
                selfTypeName != null &&
                arg0Ty == selfTypeName.removeSuffix("?").trim()
            ) {
                emitter.currentStandaloneImplReceiverlessFnTargets[rawMethod]?.let { target ->
                    return "$target(${rawArgList.joinToString(", ")})"
                }
            }
        }
        if (rawArgs.isNotEmpty() && '.' in plainCalleeBase && methodKt.isNotEmpty()) {
            val ownerSimple = plainCalleeBase.substringBeforeLast('.').substringAfterLast('.').trim()
            val arg0Ty = emitter.inferExprRenderedType(rawArgs[0], selfTypeName)?.removeSuffix("?")?.trim()
            if (arg0Ty == null || arg0Ty !in COMPANION_CAPABLE_VALUE_TYPES) {
                val traitDecl = emitter.lookupDeclaredTraitAst(ownerSimple)
                val matchesTraitSelfFirst =
                    if (traitDecl != null && emitter.isSelfParameterizedTraitName(ownerSimple)) {
                        traitDecl.items.any { tItem ->
                            if (tItem !is TraitItem.Fn || traitItemHasDocOnlyCfg(tItem) || tItem.sig.hasSelfReceiver()) {
                                false
                            } else {
                                val inputs = tItem.sig.inputs.toList()
                                val firstTyped = inputs.firstOrNull() as? FnArg.Typed
                                val unwrappedFirst =
                                    firstTyped?.patType?.ty?.let { ty ->
                                        var cur: SynType = ty
                                        while (true) {
                                            cur =
                                                when (cur) {
                                                    is SynType.Group -> cur.elem
                                                    is SynType.Paren -> cur.elem
                                                    is SynType.Reference -> cur.elem
                                                    else -> break
                                                }
                                        }
                                        cur
                                    }
                                rustFunctionIdentToKotlin(tItem.sig.ident.toString()) == methodKt &&
                                    inputs.size == rawArgList.size &&
                                    (unwrappedFirst as? SynType.Path)
                                        ?.takeIf { it.qself == null }
                                        ?.path
                                        ?.singleSegment()
                                        ?.cleanIdent() == "Self"
                            }
                        }
                    } else {
                        traitDecl == null &&
                            ownerSimple == "Step" &&
                            arg0Ty != null &&
                            arg0Ty in emitter.activeTypeParamNames &&
                            ownerSimple in emitter.currentTypeParamTraitBounds[arg0Ty].orEmpty()
                    }
                if (matchesTraitSelfFirst) {
                    val arg0Rendered = rawArgList[0].trim()
                    val restArgs = rawArgList.drop(1)
                    val methodPart = calleeShape.memberName + calleeShape.typeArgsSuffix
                    val isSimpleSideEffectFree =
                        KotlinTokenWalker(arg0Rendered).isSingleSimpleIdentifierOrThis() ||
                            (
                                arg0Rendered.startsWith("this.") &&
                                    KotlinTokenWalker(arg0Rendered.removePrefix("this.")).isSingleSimpleIdentifierOrThis()
                            )
                    if (isSimpleSideEffectFree) {
                        val restSuffix = if (restArgs.isEmpty()) "" else ", ${restArgs.joinToString(", ")}"
                        return "$arg0Rendered.$methodPart($arg0Rendered$restSuffix)"
                    }
                    val recvAtom = if (emitter.isAtomicPostfixReceiver(rawArgs[0], arg0Rendered)) arg0Rendered else "($arg0Rendered)"
                    val recvTmp = "traitRecv${emitter.closureLabelCounter++}"
                    val callArgs = (listOf(recvTmp) + restArgs).joinToString(", ")
                    return "$recvAtom.let { $recvTmp -> $recvTmp.$methodPart($callArgs) }"
                }
            }
        }

        val renderedArgList =
            if (emitter.inTraitDefaultMethodBody && emitter.currentTraitSelfTypeParam != null && rawArgList.any { it.trim() == "this" }) {
                rawArgList.mapIndexed { idx, arg ->
                    if (arg.trim() != "this") {
                        arg
                    } else {
                        val paramSynTy = emitter.resolveCalleeExprParamSynType(expr.func, idx, selfTypeName)
                        var unwrappedParam = paramSynTy
                        while (unwrappedParam is SynType.Reference || unwrappedParam is SynType.Paren || unwrappedParam is SynType.Group) {
                            unwrappedParam =
                                when (unwrappedParam) {
                                    is SynType.Reference -> unwrappedParam.elem
                                    is SynType.Paren -> unwrappedParam.elem
                                    is SynType.Group -> unwrappedParam.elem
                                }
                        }
                        if (unwrappedParam is SynType.ImplTrait) {
                            emitter.currentTraitDefaultMethodNeedsUncheckedCastSuppress = true
                            "(this as ${emitter.currentTraitSelfTypeParam})"
                        } else {
                            val expectedSimple =
                                (
                                    paramSynTy?.let { emitter.renderType(it, selfTypeName) }
                                        ?: resolveCalleeParamSimpleTypes(plainCalleeBase)?.getOrNull(idx)
                                )?.takeIf { it.isNotEmpty() }
                            val selfTp = emitter.currentTraitSelfTypeParam!!
                            val enclRetMentionsSelfTp =
                                emitter.currentEnclosingReturnRenderedType?.let { KotlinTokenWalker(it).containsIdentifier(selfTp) } == true
                            if (expectedSimple == null &&
                                (plainCalleeBase.firstOrNull()?.isUpperCase() == true || enclRetMentionsSelfTp) &&
                                '.' !in plainCalleeBase
                            ) {
                                emitter.currentTraitDefaultMethodNeedsUncheckedCastSuppress = true
                                "(this as $selfTp)"
                            } else {
                                emitter.castTraitDefaultThisToSelfIfNeeded(arg, expectedSimple, allowTypeParamTarget = true)
                            }
                        }
                    }
                }
            } else {
                rawArgList
            }
        val args = renderedArgList.joinToString(", ")

        val forwardedWitnesses = resolveForwardedSynWitnesses(renderedArgList, plainCalleeBase)
        val funcLastSeg = plainFuncPath?.path?.segments?.last()
        val explicitGenericArgs = (funcLastSeg?.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
        val constValueArgs = resolveConstGenericValueArgs(plainCalleeBase, plainFuncPath?.path?.ownerConstArguments().orEmpty() + explicitGenericArgs)
        val layoutArgs = resolveTransparentFieldLayoutArgs(plainCalleeBase)
        val positionalExplicitArgs =
            listOf(args).filter(String::isNotEmpty) +
                constValueArgs +
                layoutArgs
        val namedTrailingLayoutArgs =
            CoreIntrinsicLowering.coreIntrinsicCallArguments(expr, selfTypeName, emitter) +
                emitter.genericFactoryCallArguments(expr, selfTypeName) +
                resolveWrapperDefaultFnArgs(plainCalleeBase, explicitGenericArgs, savedParseTarget)
        tryRenderBlanketTraitDefaultStaticCall(plainCalleeBase, explicitGenericArgs, renderedArgList)?.let { return it }
        tryRenderStandaloneCompanionTraitStaticCall(plainCalleeBase, explicitGenericArgs, renderedArgList)?.let { return it }
        val fullArgs =
            if (renderedArgList.size == 1 &&
                positionalExplicitArgs.size == 1 &&
                forwardedWitnesses.isEmpty() &&
                namedTrailingLayoutArgs.isEmpty() &&
                "\n" in args &&
                ".digitToInt(16)" in args
            ) {
                "\n${args.prependIndent("    ")},\n$indent"
            } else {
                (positionalExplicitArgs + forwardedWitnesses + namedTrailingLayoutArgs).joinToString(", ")
            }
        if (plainFuncPath != null &&
            plainFuncPath.qself == null &&
            plainFuncPath.path.segments.len() == 2 &&
            nonUnitArgs.isNotEmpty() &&
            renderedArgList.isNotEmpty()
        ) {
            val localTraitKt =
                rustTypeIdentToKotlin(
                    plainFuncPath.path.segments
                        .first()!!
                        .cleanIdent(),
                )
            val localMethodRaw =
                plainFuncPath.path.segments
                    .last()!!
                    .cleanIdent()
            val localTraitDecl =
                emitter.activeLocalBlockItems
                    .filterIsInstance<Item.Trait>()
                    .lastOrNull { rustTypeIdentToKotlin(it.ident.cleanIdent()) == localTraitKt }
            val localTraitMethod =
                localTraitDecl
                    ?.items
                    ?.filterIsInstance<TraitItem.Fn>()
                    ?.firstOrNull { it.sig.cleanFnName() == localMethodRaw && it.sig.hasSelfReceiver() }
            if (localTraitMethod != null) {
                val recvExpr = renderedArgList[0]
                val recvAtom = emitter.atomicRecvExpr(nonUnitArgs[0], recvExpr)
                val restArgs = (renderedArgList.drop(1) + forwardedWitnesses + namedTrailingLayoutArgs).joinToString(", ")
                return "$recvAtom.${rustFunctionIdentToKotlin(localMethodRaw)}($restArgs)"
            }
        }
        if (plainCalleeBase == "Try.fromOutput" || plainCalleeBase.endsWith(".Try.fromOutput")) {
            val retKey = emitter.currentEnclosingReturnRenderedType?.trim()
            val witness =
                retKey?.let { emitter.currentTypeParamWitnessCalls[it to "from_output"] }
                    ?: emitter.currentTypeParamWitnessCalls.entries
                        .singleOrNull { it.key.second == "from_output" }
                        ?.value
            if (witness != null) return "$witness($fullArgs)"
        }
        if (plainCalleeBase == "FromResidual.fromResidual" || plainCalleeBase.endsWith(".FromResidual.fromResidual")) {
            val retKey = emitter.currentEnclosingReturnRenderedType?.trim()
            val witness =
                retKey?.let { emitter.currentTypeParamWitnessCalls[it to "from_residual"] }
                    ?: emitter.currentTypeParamWitnessCalls.entries
                        .singleOrNull { it.key.second == "from_residual" }
                        ?.value
            if (witness != null) return "$witness($fullArgs)"
        }
        if (plainCalleeBase == "Sum.sum" || plainCalleeBase.endsWith(".Sum.sum")) {
            val retKey = emitter.currentEnclosingReturnRenderedType?.trim()
            val witness =
                retKey?.let { emitter.currentTypeParamWitnessCalls[it to "sum"] }
                    ?: emitter.currentTypeParamWitnessCalls.entries
                        .singleOrNull { it.key.second == "sum" }
                        ?.value
            if (witness != null) return "$witness($fullArgs)"
        }
        if (plainCalleeBase == "Product.product" || plainCalleeBase.endsWith(".Product.product")) {
            val retKey = emitter.currentEnclosingReturnRenderedType?.trim()
            val witness =
                retKey?.let { emitter.currentTypeParamWitnessCalls[it to "product"] }
                    ?: emitter.currentTypeParamWitnessCalls.entries
                        .singleOrNull { it.key.second == "product" }
                        ?.value
            if (witness != null) return "$witness($fullArgs)"
        }
        if (!emitter.hasCrateDeclaredTrait("Iterator") &&
            (plainCalleeBase == "repeatN" || plainCalleeBase.endsWith(".repeatN")) &&
            nonUnitArgs.size == 2 &&
            renderedArgList.size == 2 &&
            "repeatN" !in emitter.inspector.declaredTopLevelFnRawNames
        ) {
            val valTy = emitter.inferExprRenderedType(nonUnitArgs[0], selfTypeName)?.removeSuffix("?")?.trim()
            val ownerSimple = selfTypeName?.simpleKotlinTypeName()
            val ownerStructGen =
                ownerSimple?.let {
                    emitter.file.findStructByKotlinName(it)?.generics
                        ?: emitter.file.items
                            .filterIsInstance<Item.Enum>()
                            .firstOrNull { e -> rustTypeIdentToKotlin(e.ident.cleanIdent()) == it }
                            ?.generics
                }
            val ownerClassTpHasClone =
                if (valTy != null && ownerStructGen != null && valTy in ownerStructGen.typeParamIdentNames().map(::rustTypeIdentToKotlin)) {
                    emitter.collectBoundsForNamedGenericParam(ownerStructGen, valTy, ownerSimple).any { b ->
                        b is TypeParamBound.Trait && b.maybe == null && b.path.lastKotlinTypeName() == "Clone"
                    }
                } else {
                    null
                }
            val lacksKotlinCloneBound =
                valTy != null &&
                    valTy in emitter.activeTypeParamNames &&
                    (
                        "Clone" !in emitter.currentTypeParamTraitBounds[valTy].orEmpty() ||
                            ownerClassTpHasClone == false
                    )
            if (lacksKotlinCloneBound) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.clone.clone")
                val valAtom = emitter.atomicRecvExpr(nonUnitArgs[0], renderedArgList[0])
                return "List(${renderedArgList[1]}) { $valAtom.clone() }"
            }
        }
        if ((
                plainCalleeBase in setOf("Box.intoNonNull", "Box.intoRaw", "Box.leak") ||
                    plainCalleeBase.endsWith(".Box.intoNonNull") ||
                    plainCalleeBase.endsWith(".Box.intoRaw") ||
                    plainCalleeBase.endsWith(".Box.leak")
            ) &&
            nonUnitArgs.size == 1 &&
            renderedArgList.size == 1 &&
            "Box" !in emitter.inspector.declaredTypeNames
        ) {
            val arg0Unwrapped = emitter.unwrapParenOrGroupExpr(nonUnitArgs[0])
            val arg0IsUnboxedBoxNew =
                arg0Unwrapped is Expr.Call &&
                    !renderedArgList[0].trimStart().startsWith("Box.") &&
                    (emitter.unwrapParenOrGroupExpr(arg0Unwrapped.func) as? Expr.Path)
                        ?.takeIf { it.qself == null }
                        ?.path
                        ?.cleanIdentStrings()
                        ?.takeLast(2) == listOf("Box", "new")
            val innerArgForType =
                if (arg0IsUnboxedBoxNew && arg0Unwrapped.args.size == 1) {
                    arg0Unwrapped.args[0]
                } else {
                    nonUnitArgs[0]
                }
            val arg0Ty = emitter.inferExprRenderedType(innerArgForType, selfTypeName)?.removeSuffix("?")?.trim()
            val arg0IsBox = !arg0IsUnboxedBoxNew && arg0Ty?.asKotlinRenderedType()?.simpleName == "Box"
            if (!arg0IsBox) {
                val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.boxed.Box")
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.boxed.new")
                val arg0Layout =
                    arg0Ty
                        ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "Nothing", "*") }
                        ?.let { emitter.resolveRenderedTypeLayoutExpr(it) }
                val boxNewArg = if (arg0Layout != null) "Box.new(${renderedArgList[0]}, $arg0Layout)" else "Box.new(${renderedArgList[0]})"
                return "$plainCalleeBase$turbofishSuffix($boxNewArg)"
            }
        }
        if ((plainCalleeBase == "Box.fromRaw" || plainCalleeBase.endsWith(".Box.fromRaw")) &&
            nonUnitArgs.size == 1 &&
            renderedArgList.size == 1 &&
            "Box" !in emitter.inspector.declaredTypeNames
        ) {
            val expectedTarget =
                (savedParseTarget ?: emitter.currentEnclosingReturnRenderedType.takeIf { !emitter.inLocalInitializerPosition && emitter.callArgumentNestingDepth == 0 })
                    ?.removeSuffix("?")
                    ?.trim()
            val ownerTypeArgs =
                (
                    plainFuncPath
                        ?.path
                        ?.segments
                        ?.toList()
                        ?.dropLast(1)
                        ?.lastOrNull()
                        ?.arguments as? PathArguments.AngleBracketed
                )?.args
                    ?.toList()
                    .orEmpty()
            val explicitBoxTy =
                explicitGenericArgs
                    .ifEmpty { ownerTypeArgs }
                    .filterIsInstance<GenericArgument.TypeArg>()
                    .firstOrNull()
                    ?.type
                    ?.takeUnless { it is SynType.Infer }
                    ?.let { emitter.renderType(it, selfTypeName).removeSuffix("?").trim() }
                    ?.takeIf { it.isNotEmpty() && it != "*" }
            val inferredPointeeTy =
                emitter.expressionTypes
                    ?.pointeeOf(nonUnitArgs[0])
                    ?.element
                    ?.let { emitter.renderType(it, selfTypeName).removeSuffix("?").trim() }
                    ?: (emitter.sourceInitializerType(nonUnitArgs[0]) as? SynType.Ptr)
                        ?.elem
                        ?.let { emitter.renderType(it, selfTypeName).removeSuffix("?").trim() }
            val pointeeTy =
                (explicitBoxTy ?: inferredPointeeTy ?: expectedTarget)
                    ?.takeIf {
                        it.isNotEmpty() &&
                            it !in setOf("Unit", "Any", "Any?", "*", "Nothing") &&
                            it.asKotlinRenderedType()?.simpleName !in setOf("Box", "Result", "RustResult", "Option")
                    }
            val targetIsNonBox =
                turbofishSuffix.isEmpty() &&
                    !expectedTarget.isNullOrEmpty() &&
                    pointeeTy != null &&
                    expectedTarget.simpleKotlinTypeName() == pointeeTy.simpleKotlinTypeName() &&
                    expectedTarget !in setOf("Unit", "Any", "Any?", "*", "Nothing") &&
                    expectedTarget.asKotlinRenderedType()?.simpleName !in setOf("Box", "Result", "RustResult", "Option")
            if (pointeeTy != null) {
                val layoutArg = emitter.resolveRenderedTypeLayoutExpr(pointeeTy)
                val suffix = if (targetIsNonBox) ".deref()" else ""
                return "$plainCalleeBase<$pointeeTy>($fullArgs, $layoutArg)$suffix"
            }
        }
        if ((plainCalleeBase == "Vec.fromIter" || plainCalleeBase.endsWith(".Vec.fromIter")) &&
            nonUnitArgs.size == 1 &&
            renderedArgList.size == 1 &&
            "Vec" !in emitter.inspector.declaredTypeNames
        ) {
            val fromIterPkg =
                emitter.resolveCrateSubpackageTargetPkg("fromIteratorFromIterVecT")
                    ?: emitter.headerContext.externalCrateSymbolPackages.values
                        .asSequence()
                        .mapNotNull { it["fromIteratorFromIterVecT"]?.firstOrNull() }
                        .firstOrNull()
            if (fromIterPkg != null) {
                val fnRef = emitter.bindOrQualifyResolvedCrossSymbol("$fromIterPkg.fromIteratorFromIterVecT")
                val arg0Ty = emitter.inferExprRenderedType(nonUnitArgs[0], selfTypeName)?.removeSuffix("?")?.trim()
                val arg0Head = arg0Ty?.headKotlinTypePath()?.substringAfterLast('.')
                val arg0IsKotlinIter =
                    !emitter.hasCrateDeclaredTrait("Iterator") &&
                        (
                            arg0Head == "Iterator" ||
                                (
                                    arg0Head != null &&
                                        arg0Head in emitter.activeTypeParamNames &&
                                        emitter.currentTypeParamTraitBounds[arg0Head].orEmpty().any {
                                            it in setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator", "FusedIterator", "TrustedLen")
                                        }
                                )
                        )
                val adaptedArg0 = if (arg0IsKotlinIter) "Iterable { ${renderedArgList[0]} }" else renderedArgList[0]
                val inferredElem =
                    emitter.inferredVecElement(expr, selfTypeName)
                        ?: arg0Ty?.let { ty ->
                            val parsed = ty.asKotlinRenderedType()
                            if (parsed?.simpleName in setOf("Iterable", "Iterator")) {
                                parsed?.typeArgs?.singleOrNull()?.trim()
                            } else {
                                null
                            }
                        }
                        ?: arg0Head?.takeIf { it in emitter.activeTypeParamNames }?.let { tp ->
                            emitter.currentTypeParamTraitBounds[tp].orEmpty().firstNotNullOfOrNull { bound ->
                                bound
                                    .asKotlinRenderedType()
                                    ?.takeIf { it.simpleName in setOf("Iterable", "Iterator") }
                                    ?.typeArgs
                                    ?.singleOrNull()
                                    ?.trim()
                            }
                                ?: emitter.currentTypeParamBoundTraitPaths[tp].orEmpty().firstNotNullOfOrNull { bp ->
                                    (
                                        bp.segments
                                            .toList()
                                            .lastOrNull()
                                            ?.arguments as? PathArguments.AngleBracketed
                                    )?.args
                                        ?.toList()
                                        ?.filterIsInstance<GenericArgument.AssocTypeArg>()
                                        ?.firstOrNull { it.assoc.ident.cleanIdent() == "Item" }
                                        ?.assoc
                                        ?.ty
                                        ?.let { emitter.renderType(it, selfTypeName).trim() }
                                }
                        }
                val layout =
                    inferredElem
                        ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "Nothing", "*") && !emitter.hasOutOfScopeTypeNames(it) }
                        ?.let { ", ${emitter.resolveRenderedTypeLayoutExpr(it)}" }
                        .orEmpty()
                return "$fnRef($adaptedArg0$layout)"
            }
        }
        if (plainCalleeBase == "FromIterator.fromIter" || plainCalleeBase.endsWith(".FromIterator.fromIter")) {
            val retKey = emitter.currentEnclosingReturnRenderedType?.trim()
            val witness =
                retKey?.let { emitter.currentTypeParamWitnessCalls[it to "from_iter"] }
                    ?: emitter.currentTypeParamWitnessCalls.entries
                        .singleOrNull { it.key.second == "from_iter" }
                        ?.value
            if (witness != null) return "$witness($fullArgs)"
        }
        if ((plainCalleeBase == "zip" || plainCalleeBase.endsWith(".zip")) &&
            explicitGenericArgs.isEmpty() &&
            nonUnitArgs.size == 2 &&
            renderedArgList.size == 2
        ) {
            val arg0Head =
                emitter
                    .inferExprRenderedType(nonUnitArgs[0], selfTypeName)
                    ?.removeSuffix("?")
                    ?.headKotlinTypePath()
                    ?.simpleKotlinTypeName()
            val arg1Head =
                emitter
                    .inferExprRenderedType(nonUnitArgs[1], selfTypeName)
                    ?.removeSuffix("?")
                    ?.headKotlinTypePath()
                    ?.simpleKotlinTypeName()
            val kotlinIterableHeads =
                setOf(
                    "List",
                    "MutableList",
                    "Iterable",
                    "MutableIterable",
                    "Array",
                    "ArrayDeque",
                    "ByteArray",
                    "IntArray",
                    "LongArray",
                    "UByteArray",
                    "UIntArray",
                    "ULongArray",
                )
            if (arg0Head in kotlinIterableHeads && arg1Head in kotlinIterableHeads) {
                val lhsAtom = emitter.atomicRecvExpr(nonUnitArgs[0], renderedArgList[0])
                return "$lhsAtom.zip(${renderedArgList[1]})"
            }
        }
        if (explicitGenericArgs.isEmpty() &&
            nonUnitArgs.size == 1 &&
            '<' !in callee &&
            (
                (plainCalleeBase == "read" && emitter.importedSimpleNameToPkg["read"]?.endsWith(".ptr") == true) ||
                    plainCalleeBase == "ptr.read" ||
                    plainCalleeBase.endsWith(".ptr.read")
            )
        ) {
            val rawArg0 = emitter.unwrapParenOrGroupExpr(nonUnitArgs[0])
            val rawInferredPointee =
                when (rawArg0) {
                    is Expr.Reference -> emitter.inferExprRenderedType(rawArg0.expr, selfTypeName)
                    is Expr.Cast -> (unwrapSynType(rawArg0.ty) as? SynType.Ptr)?.let { emitter.renderType(it.elem, selfTypeName) }
                    else -> emitter.inferExprRenderedType(rawArg0, selfTypeName)
                }?.trim()
            val inferredPointee =
                if (rawArg0 is Expr.Reference && rawInferredPointee != null && rawInferredPointee.endsWith("?")) {
                    rawInferredPointee
                } else {
                    rawInferredPointee?.removeSuffix("?")?.trim()
                }
            val pointeeHead = inferredPointee?.headKotlinTypePath()?.simpleKotlinTypeName()
            if (rawArg0 !is Expr.Reference &&
                rawArg0 !is Expr.Cast &&
                !inferredPointee.isNullOrEmpty() &&
                pointeeHead !in setOf("ConstPtr", "MutPtr", "NonNull", "RustMutableReference", "Ref", "MutRef", "SliceRef", "SliceMut", "Any", "Nothing", "Unit") &&
                renderedArgList.size == 1 &&
                !renderedArgList[0].endsWith("Ptr()") &&
                !renderedArgList[0].contains(".asPtr()") &&
                !renderedArgList[0].contains(".asConstPtr()") &&
                !renderedArgList[0].contains(".asMutPtr()") &&
                !renderedArgList[0].startsWith("ConstPtr(") &&
                !renderedArgList[0].startsWith("MutPtr(")
            ) {
                return renderedArgList[0]
            }
            if (!inferredPointee.isNullOrEmpty() &&
                pointeeHead !in setOf("ConstPtr", "MutPtr", "NonNull", "Any", "Nothing", "Unit") &&
                !emitter.hasOutOfScopeTypeNames(inferredPointee)
            ) {
                callee = "$callee<$inferredPointee>"
            }
        }
        if (explicitGenericArgs.isEmpty() &&
            nonUnitArgs.size == 2 &&
            renderedArgList.size == 2 &&
            plainFuncPath?.qself == null &&
            plainFuncPath?.path?.cleanIdentStrings()?.takeLast(2) == listOf("slice", "range")
        ) {
            val boundArg = emitter.unwrapParenOrGroupExpr(nonUnitArgs[1])
            val boundEndExpr =
                if (boundArg is Expr.Range && boundArg.start == null && boundArg.end != null && boundArg.limits is RangeLimits.HalfOpen) {
                    emitter.renderTypedNumericInitializer(boundArg.end!!, NumericKind.I32, indent, selfTypeName)
                } else {
                    "(${renderedArgList[1]}).last + 1"
                }
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ops.range.Bound")
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ops.range.Range")
            val rArg = renderedArgList[0]
            return "run { val sliceBoundEnd = $boundEndExpr; val sliceStart = when (val sb = ($rArg).startBound()) { is Bound.Included -> sb.value; is Bound.Excluded -> sb.value + 1; is Bound.Unbounded -> 0 }; val sliceEnd = when (val eb = ($rArg).endBound()) { is Bound.Included -> eb.value + 1; is Bound.Excluded -> eb.value; is Bound.Unbounded -> sliceBoundEnd }; check(sliceStart <= sliceEnd && sliceEnd <= sliceBoundEnd); Range(sliceStart, sliceEnd) }"
        }
        if (explicitGenericArgs.isEmpty() &&
            renderedArgList.size == 1 &&
            '<' !in callee &&
            (plainCalleeBase in setOf("ControlFlow.Break", "ControlFlow.Continue") || plainCalleeBase.endsWith(".ControlFlow.Break") || plainCalleeBase.endsWith(".ControlFlow.Continue"))
        ) {
            val expectedCf =
                listOfNotNull(savedParseTarget, emitter.currentClosureExpectedReturnType, emitter.currentEnclosingReturnRenderedType)
                    .firstNotNullOfOrNull { ty ->
                        ty
                            .removeSuffix("?")
                            .trim()
                            .asKotlinRenderedType()
                            ?.pairArgsOf("ControlFlow")
                    }
            if (expectedCf != null) {
                val suffix = buildExplicitResultTypeArgsSuffix(expectedCf.first, expectedCf.second)
                if (suffix.isNotEmpty()) {
                    callee = "$callee$suffix"
                }
            }
        }
        if (explicitGenericArgs.isEmpty() &&
            nonUnitArgs.size == 1 &&
            renderedArgList.size == 1 &&
            '<' !in callee &&
            "Box" !in emitter.inspector.declaredTypeNames &&
            plainCalleeBase in setOf("Box.newUninitSlice", "Box.tryNewUninitSlice")
        ) {
            fun extractMaybeUninitSliceElem(ty: String?): String? {
                val clean = ty?.removeSuffix("?")?.trim() ?: return null
                val unwrappedRes = rustResultOkPayloadType(clean) ?: clean
                val parsed = unwrappedRes.asKotlinRenderedType() ?: return null
                val inner = parsed.singleArgOf("MutableList", "List") ?: return null
                return unwrapMaybeUninitRenderedInner(inner)?.trim()?.takeIf { it.isNotEmpty() && it != "*" }
            }
            val inferredBoxElem =
                extractMaybeUninitSliceElem(savedParseTarget)
                    ?: selfTypeName
                        ?.headKotlinTypePath()
                        ?.let { owner -> emitter.inspector.structFieldSynTypesByType[owner]?.values }
                        ?.firstNotNullOfOrNull { fSyn -> extractMaybeUninitSliceElem(emitter.renderType(fSyn, selfTypeName)) }
            if (inferredBoxElem != null && !emitter.hasOutOfScopeTypeNames(inferredBoxElem)) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                val layoutArg =
                    emitter.resolveNumericKind(inferredBoxElem)?.let {
                        layoutExprForNumericKind(it, coreNs, "$coreNs.mem", emitter)
                    } ?: emitter.resolveRenderedTypeLayoutExpr(inferredBoxElem)
                return if (plainCalleeBase == "Box.newUninitSlice") {
                    "Box.newUninitSlice<$inferredBoxElem>(${renderedArgList[0]}, $layoutArg).deref().toMutableList()"
                } else {
                    "Box.tryNewUninitSlice<$inferredBoxElem>(${renderedArgList[0]}, $layoutArg).map { boxSlice -> boxSlice.deref().toMutableList() }"
                }
            }
        }
        if (explicitGenericArgs.isEmpty() && '<' !in callee) {
            val ptrGenericLeaf = plainCalleeBase.substringAfterLast('.')
            val isPtrGenericIntrinsic =
                ptrGenericLeaf in setOf("copy", "copyNonoverlapping", "write", "writeUnaligned", "writeVolatile", "dropInPlace", "swap", "swapNonoverlapping") &&
                    (
                        (plainCalleeBase == ptrGenericLeaf && emitter.importedSimpleNameToPkg[ptrGenericLeaf]?.endsWith(".ptr") == true) ||
                            plainCalleeBase == "ptr.$ptrGenericLeaf" ||
                            plainCalleeBase.endsWith(".ptr.$ptrGenericLeaf")
                    )
            if (isPtrGenericIntrinsic) {
                val inferredElemTy =
                    when {
                        ptrGenericLeaf in setOf("write", "writeUnaligned", "writeVolatile") && nonUnitArgs.size == 2 && renderedArgList.size == 2 ->
                            emitter
                                .inferExprRenderedType(nonUnitArgs[1], selfTypeName)
                                ?.removeSuffix("?")
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Nothing", "Unit") && !emitter.hasOutOfScopeTypeNames(it) }
                                ?: inferPtrArgElemType(nonUnitArgs[0], renderedArgList[0])
                        ptrGenericLeaf == "swap" && nonUnitArgs.size == 2 && renderedArgList.size == 2 ->
                            inferPtrArgElemType(nonUnitArgs[0], renderedArgList[0])
                                ?: inferPtrArgElemType(nonUnitArgs[1], renderedArgList[1])
                        ptrGenericLeaf in setOf("copy", "copyNonoverlapping", "swapNonoverlapping") && nonUnitArgs.size == 3 && renderedArgList.size == 3 ->
                            inferPtrArgElemType(nonUnitArgs[0], renderedArgList[0])
                                ?: inferPtrArgElemType(nonUnitArgs[1], renderedArgList[1])
                                ?: selfTypeName
                                    ?.asKotlinRenderedType()
                                    ?.typeArgs
                                    ?.firstOrNull()
                                    ?.trim()
                                    ?.takeIf { it in emitter.activeTypeParamNames }
                        ptrGenericLeaf == "dropInPlace" && nonUnitArgs.size == 1 && renderedArgList.size == 1 ->
                            inferPtrArgElemType(nonUnitArgs[0], renderedArgList[0])
                        else -> null
                    }
                if (inferredElemTy != null) {
                    callee = "$callee<$inferredElemTy>"
                }
            } else if ('.' !in plainCalleeBase && nonUnitArgs.isNotEmpty() && nonUnitArgs.size == renderedArgList.size) {
                val fnRaw = plainFuncPath?.takeIf { it.qself == null }?.path?.lastCleanIdent() ?: plainCalleeBase
                val localSig =
                    emitter.activeLocalBlockItems
                        .filterIsInstance<Item.Fn>()
                        .firstOrNull { !itemHasDocOnlyCfg(it) && (it.sig.cleanFnName() == fnRaw || rustFunctionIdentToKotlin(it.sig.cleanFnName()) == plainCalleeBase) }
                        ?.sig
                val matchingSigsWithGenerics: List<Pair<Signature, List<String>>> =
                    if (localSig != null) {
                        listOf(localSig to localSig.generics.kotlinTypeParamNames())
                    } else {
                        emitter.file.items
                            .filterIsInstance<Item.Fn>()
                            .filter { !itemHasDocOnlyCfg(it) && rustFunctionIdentToKotlin(it.sig.cleanFnName()) == plainCalleeBase }
                            .map { it.sig to it.sig.generics.kotlinTypeParamNames() }
                            .ifEmpty {
                                emitter.getFnLookupIndex().entriesByKey[fnRaw].orEmpty().mapNotNull { entry ->
                                    entry.sig?.let { it to it.generics.kotlinTypeParamNames() }
                                }
                            }.ifEmpty {
                                listOfNotNull(
                                    CrateFnAstRegistry.lookupTopFn(emitter.headerContext.crateFnAstRegistryKey, fnRaw)?.sig?.let {
                                        it to it.generics.kotlinTypeParamNames()
                                    },
                                )
                            }
                    }
                val ptrErasedTarget =
                    matchingSigsWithGenerics
                        .filter { (sig, tps) ->
                            val typedParams = sig.inputs.toList().filterIsInstance<FnArg.Typed>()
                            typedParams.size == nonUnitArgs.size &&
                                tps.isNotEmpty() &&
                                typedParams.any { unwrapSynType(it.patType.ty) is SynType.Ptr }
                        }.maxByOrNull { it.second.size }
                if (ptrErasedTarget != null) {
                    inferErasedPointerCallTypeArgs(ptrErasedTarget.first, ptrErasedTarget.second, renderedArgList)?.let { typeArgSuffix ->
                        callee = "$callee$typeArgSuffix"
                    }
                }
            }
        }
        if (explicitGenericArgs.isEmpty() &&
            nonUnitArgs.size == 1 &&
            renderedArgList.size == 1 &&
            '<' !in callee &&
            plainFuncPath != null &&
            plainFuncPath.qself == null &&
            '.' in plainCalleeBase
        ) {
            val ownerSimple = plainCalleeBase.substringBeforeLast('.').substringAfterLast('.')
            val rawCallMethod = plainFuncPath.path.lastCleanIdent()
            val ownerStruct = emitter.file.findStructByKotlinName(ownerSimple)
            val ownerStructTps = ownerStruct?.generics?.kotlinTypeParamNames().orEmpty()
            val namedFields =
                (ownerStruct?.fields as? Fields.Named)
                    ?.fields
                    ?.named
                    ?.toList()
                    .orEmpty()
            val arg0OwnerSimple =
                emitter
                    .inferExprRenderedType(nonUnitArgs[0], selfTypeName)
                    ?.removeSuffix("?")
                    ?.simpleKotlinTypeName()
            if (ownerStruct != null &&
                rawCallMethod != null &&
                ownerStructTps.isNotEmpty() &&
                namedFields.isNotEmpty() &&
                arg0OwnerSimple != null &&
                arg0OwnerSimple !in emitter.activeTypeParamNames
            ) {
                val implMethod =
                    emitter
                        .sameFileUniqueImplMethod(ownerSimple, rawCallMethod)
                        ?.takeIf { !it.first.sig.hasSelfReceiver() }
                if (implMethod != null) {
                    val (fnItem, implGen) = implMethod
                    val mergedGen = emitter.mergeGenerics(implGen, fnItem.sig.generics)
                    val param0Ident =
                        fnItem.sig
                            .typedParamSynTypeAt(0)
                            ?.let(::unwrapSynType)
                            ?.let(::singleUnqualifiedPathIdent)
                            ?.let(::rustTypeIdentToKotlin)
                    val param0Bounds =
                        if (param0Ident != null && param0Ident in ownerStructTps) {
                            emitter
                                .collectBoundsForNamedGenericParam(mergedGen, param0Ident)
                                .filterIsInstance<TypeParamBound.Trait>()
                                .filter { it.maybe == null }
                                .mapNotNull { it.path.lastKotlinTypeName() }
                        } else {
                            emptyList()
                        }
                    val reqAdapter =
                        when {
                            "DoubleEndedIterator" in param0Bounds ->
                                emitter.resolveConditionalTraitAdapterMethod(arg0OwnerSimple, "DoubleEndedIterator")
                            "Iterator" in param0Bounds ->
                                emitter.resolveConditionalTraitAdapterMethod(arg0OwnerSimple, "Iterator")
                            else -> null
                        }
                    if (param0Ident != null && reqAdapter != null) {
                        val fieldKinds =
                            namedFields.map { f ->
                                val fKt = rustFieldIdentToKotlin(f.ident.toString())
                                val uTy = unwrapSynType(f.ty)
                                val directTp = singleUnqualifiedPathIdent(uTy)?.let(::rustTypeIdentToKotlin)
                                if (directTp == param0Ident) {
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
                                        if (wrapSimple != null && wrapArg == param0Ident) {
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
                            val expectedParsed =
                                savedParseTarget
                                    ?.removeSuffix("?")
                                    ?.trim()
                                    ?.asKotlinRenderedType()
                                    ?.takeIf { it.simpleName == ownerSimple && it.typeArgs.size == ownerStructTps.size }
                            val liftedSpec =
                                emitter.liftDisambiguatedAssocTypesFromBounds(
                                    combinedParams = mergedGen.params.toList(),
                                    ownerWhere = mergedGen.whereClause,
                                    fnWhere = null,
                                )
                            val mergedTpNames = mergedGen.kotlinTypeParamNames()
                            val explicitTpParts =
                                if (expectedParsed != null && mergedTpNames.size > 1) {
                                    val expectedByTp = ownerStructTps.zip(expectedParsed.typeArgs.map(String::trim)).toMap()
                                    val liftedPlaceholders = List(liftedSpec.orderedNames.size) { "_" }
                                    val tpArgs =
                                        mergedTpNames.map { tp ->
                                            if (tp == param0Ident) "_" else (expectedByTp[tp] ?: "_")
                                        }
                                    (liftedPlaceholders + tpArgs).joinToString(", ", prefix = "<", postfix = ">")
                                } else {
                                    ""
                                }
                            val arg0Atom = emitter.atomicRecvExpr(nonUnitArgs[0], renderedArgList[0])
                            val extraArgs =
                                (constValueArgs + layoutArgs + forwardedWitnesses + namedTrailingLayoutArgs)
                                    .filter(String::isNotEmpty)
                            val callArgs = (listOf("$arg0Atom.$reqAdapter()") + extraArgs).joinToString(", ")
                            val tmp = "adapted${emitter.closureLabelCounter++}"
                            val ctorArgs =
                                fieldKinds.joinToString(", ") { (fKt, wrapSimple, wrapField) ->
                                    when {
                                        wrapSimple == null -> "$tmp.$fKt"
                                        wrapSimple.isEmpty() -> "$tmp.$fKt.value"
                                        else -> "$wrapSimple($tmp.$fKt.$wrapField?.value)"
                                    }
                                }
                            return "$callee$explicitTpParts($callArgs).let { $tmp -> $ownerSimple($ctorArgs) }"
                        }
                    }
                }
            }
        }
        if (explicitGenericArgs.isEmpty() &&
            '<' !in callee &&
            plainFuncPath != null &&
            plainFuncPath.qself == null &&
            '.' in plainCalleeBase &&
            plainCalleeBase
                .substringBeforeLast('.')
                .substringAfterLast('.')
                .firstOrNull()
                ?.isUpperCase() == true
        ) {
            val ownerSimple = plainCalleeBase.substringBeforeLast('.').substringAfterLast('.')
            val rawPathOwner =
                plainFuncPath.path.segments
                    .toList()
                    .dropLast(1)
                    .lastOrNull()
                    ?.cleanIdent()
                    ?.takeIf { it.firstOrNull()?.isUpperCase() == true }
                    ?.let(::rustTypeIdentToKotlin)
            val canonicalOwner = emitter.resolveTypeAliasOwnerName(ownerSimple)
            val rawCallMethod = plainFuncPath.path.lastCleanIdent()
            if (rawCallMethod != null && canonicalOwner !in setOf("Option", "Result", "ControlFlow", "Vec", "Box", "NonNull", "MaybeUninit", "ManuallyDrop", "PhantomData")) {
                val candidateOwners = listOfNotNull(rawPathOwner, ownerSimple, canonicalOwner).distinct()
                val targetPair: Pair<Signature, Generics?>? =
                    candidateOwners
                        .firstNotNullOfOrNull { owner ->
                            emitter
                                .sameFileUniqueImplMethod(owner, rawCallMethod)
                                ?.takeIf { !it.first.sig.hasSelfReceiver() }
                                ?.let { it.first.sig to it.second }
                        }
                        ?: candidateOwners.firstNotNullOfOrNull { owner ->
                            CrateFnAstRegistry
                                .lookupMethod(emitter.headerContext.crateFnAstRegistryKey, owner, rawCallMethod)
                                ?.takeIf { !it.first.hasSelfReceiver() }
                                ?.let { it.first to it.third }
                        }
                if (targetPair != null) {
                    val (calleeSig, calleeOwnerGen) = targetPair
                    val combinedRawParams = calleeOwnerGen?.params?.toList().orEmpty() + calleeSig.generics.params.toList()
                    val hasDefaultedOrConstParam =
                        combinedRawParams.any { p ->
                            (p is GenericParam.TypeParam && p.default != null) || p is GenericParam.ConstParam
                        }
                    val formalTps =
                        combinedRawParams
                            .filterIsInstance<GenericParam.TypeParam>()
                            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                            .distinct()
                    if (formalTps.isNotEmpty() && !hasDefaultedOrConstParam) {
                        val typedInputs = calleeSig.inputs.toList().filterIsInstance<FnArg.Typed>()
                        val paramRenderedTypes = typedInputs.map { emitter.renderType(it.patType.ty, selfTypeName = null) }
                        val paramIdents =
                            paramRenderedTypes.flatMapTo(hashSetOf()) { KotlinTokenWalker(it).collectFilteredIdentifiers() }
                        val retSyn = extractReturnSynType(calleeSig.output)
                        val ownerTps =
                            calleeOwnerGen
                                ?.params
                                ?.toList()
                                .orEmpty()
                                .filterIsInstance<GenericParam.TypeParam>()
                                .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                        val ownerSelfTpl =
                            if (ownerTps.isEmpty()) canonicalOwner else "$canonicalOwner<${ownerTps.joinToString(", ")}>"
                        val rawRetTpl = retSyn?.let { emitter.renderType(it, selfTypeName = ownerSelfTpl) }
                        val retIdents =
                            buildSet {
                                rawRetTpl?.let { addAll(KotlinTokenWalker(it).collectFilteredIdentifiers()) }
                                if (rawRetTpl == "Self" || rawRetTpl == ownerSelfTpl) {
                                    addAll(ownerTps)
                                }
                            }
                        // What the path itself says is written below, and is no matter for a guess: `BoxedLimbs::<L>::zero(n)` in an `impl<M>`.
                        val isTold = plainFuncPath.tellsOwnerTypes(ownerTps.size)
                        val hasUninferableTp = !isTold && formalTps.any { it !in paramIdents && it in retIdents }
                        val directBindings = linkedMapOf<String, String>()
                        val formalSet = formalTps.toSet()
                        val rawKotlinExpectedRet =
                            savedParseTarget
                                ?: emitter.currentEnclosingReturnRenderedType?.takeIf {
                                    emitter.currentDirectTailReturnExpr === expr || emitter.currentEnclosingReturnSynType == null
                                }
                        val expectedAliasParsed = rawKotlinExpectedRet?.removeSuffix("?")?.trim()?.asKotlinRenderedType()
                        val expectedAliasOwner = expectedAliasParsed?.simpleName?.let { emitter.resolveTypeAliasOwnerName(it) }
                        val kotlinExpectedRet =
                            if (expectedAliasParsed != null &&
                                expectedAliasOwner != null &&
                                expectedAliasOwner != expectedAliasParsed.simpleName &&
                                expectedAliasOwner == canonicalOwner
                            ) {
                                emitter.inspector.typeAliasTargets[expectedAliasParsed.simpleName]
                                    ?.let { emitter.renderType(it, selfTypeName) }
                                    ?: rawKotlinExpectedRet
                            } else {
                                rawKotlinExpectedRet
                            }
                        if (hasUninferableTp) {
                            for (i in 0 until minOf(nonUnitArgs.size, paramRenderedTypes.size)) {
                                val argTy =
                                    emitter.inferExprRenderedType(nonUnitArgs[i], selfTypeName)?.removeSuffix("?")?.trim()
                                        ?: continue
                                emitter.extractExpectedTypeParamBindings(paramRenderedTypes[i], argTy, formalSet, directBindings)
                            }
                            if (kotlinExpectedRet != null && rawRetTpl != null) {
                                emitter.extractExpectedTypeParamBindings(rawRetTpl, kotlinExpectedRet, formalSet, directBindings)
                            }
                            if (expectedAliasParsed != null &&
                                expectedAliasOwner == canonicalOwner &&
                                expectedAliasParsed.typeArgs.size == ownerTps.size
                            ) {
                                ownerTps.zip(expectedAliasParsed.typeArgs).forEach { (tp, arg) ->
                                    val cleanArg = arg.trim()
                                    if (tp !in directBindings && cleanArg.isNotEmpty() && cleanArg != "*") {
                                        directBindings[tp] = cleanArg
                                    }
                                }
                            }
                        }
                        val directHeadMatches =
                            kotlinExpectedRet != null &&
                                rawRetTpl != null &&
                                kotlinExpectedRet
                                    .removeSuffix("?")
                                    .trim()
                                    .headKotlinTypePath()
                                    .simpleKotlinTypeName() ==
                                rawRetTpl
                                    .removeSuffix("?")
                                    .trim()
                                    .headKotlinTypePath()
                                    .simpleKotlinTypeName()
                        val isTypeAliasTarget =
                            expectedAliasParsed != null &&
                                expectedAliasOwner != null &&
                                expectedAliasOwner != expectedAliasParsed.simpleName
                        val alreadyKotlinInferable =
                            (
                                (savedParseTarget == null && emitter.currentDirectTailReturnExpr === expr) ||
                                    (directHeadMatches && !isTypeAliasTarget && emitter.callArgumentNestingDepth == 0)
                            ) &&
                                kotlinExpectedRet != null &&
                                formalTps.all { tp ->
                                    tp in paramIdents ||
                                        tp in directBindings ||
                                        (directHeadMatches && tp in retIdents)
                                }
                        if (hasUninferableTp && !alreadyKotlinInferable) {
                            val bindings = linkedMapOf<String, String>()
                            bindings.putAll(directBindings)
                            val expectedRet = savedParseTarget ?: emitter.currentEnclosingReturnRenderedType
                            if (expectedRet != null && rawRetTpl != null) {
                                emitter.extractExpectedTypeParamBindings(rawRetTpl, expectedRet, formalSet, bindings)
                            }
                            for (tp in formalTps) {
                                if (tp !in bindings && tp in emitter.activeTypeParamNames) {
                                    bindings[tp] = tp
                                }
                            }
                            val resolvedArgs =
                                formalTps.mapNotNull { tp ->
                                    bindings[tp]?.takeIf { b -> b.isNotEmpty() && b !in setOf("*", "Any", "Any?", "Nothing") }
                                }
                            if (resolvedArgs.size == formalTps.size) {
                                callee = "$callee<${resolvedArgs.joinToString(", ")}>"
                            }
                        }
                    }
                }
            }
        }
        registerPrimitiveConvertImportIfNeeded(plainCalleeBase)
        return renderFinalCallWithAdapters(plainCalleeBase, explicitGenericArgs, fullArgs, savedParseTarget, subslicePreStmts, subslicePostStmts)
    }

    private fun registerPrimitiveConvertImportIfNeeded(plainCalleeBase: String) {
        if (nonUnitArgs.size != 1) return
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        val cbParts = plainCalleeBase.split('.')
        val matchedPrimParts =
            when {
                cbParts.size == 2 -> cbParts[0] to cbParts[1]
                cbParts.size == 3 && cbParts[0] == "kotlin" -> cbParts[1] to cbParts[2]
                else -> null
            } ?: return
        // `Limb::try_from` of a `type Limb = u64` is the conversion of the `u64`.
        val isOfAlias = matchedPrimParts.second == "tryFrom" && emitter.aliasedPrimitiveKind(matchedPrimParts.first)?.isIntegerNumericKind() == true
        val isOfPrimitive = matchedPrimParts.first in COMPANION_CONVERT_PRIMITIVES && (cbParts.size == 3 || matchedPrimParts.first !in emitter.inspector.declaredTypeNames)
        if ((isOfPrimitive || isOfAlias) &&
            matchedPrimParts.second in setOf("from", "tryFrom") &&
            emitter.headerContext.packageName != "$coreNs.convert.num"
        ) {
            val skipNonPrimitiveFrom =
                matchedPrimParts.second == "from" &&
                    run {
                        val arg0 = nonUnitArgs.singleOrNull()
                        val argRendered = arg0?.let { emitter.inferExprRenderedType(it, selfTypeName) }?.trim()?.removeSuffix("?")
                        val argSimple = argRendered?.simpleKotlinTypeName()
                        val argKind = arg0?.let { emitter.inferExprNumericKind(it, selfTypeName) } ?: argRendered?.let(emitter::resolveNumericKind)
                        val isScalarFrom =
                            matchedPrimParts.first in PRIMITIVE_SCALAR_FROM_TYPES ||
                                (
                                    emitter.aliasedPrimitiveKind(matchedPrimParts.first)?.isIntegerNumericKind() == true &&
                                        '.' !in plainCalleeBase.removeSuffix(".from")
                                )
                        (isScalarFrom && (argKind != null || argRendered == "Boolean")) ||
                            (
                                argSimple != null &&
                                    argSimple !in PRIMITIVE_CONVERT_ARG_SIMPLE_TYPES &&
                                    !argSimple.startsWith("NonZero")
                            )
                    }
            if (!skipNonPrimitiveFrom) {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.convert.num.${matchedPrimParts.second}")
            }
        }
    }

    private fun resolveCalleePackageAndKeys(plainCalleeBase: String): Pair<Boolean, List<String>> {
        val calleeParts = plainCalleeBase.split('.')
        val leadingPkgSegs = calleeParts.dropLast(1).takeWhile { seg -> seg.firstOrNull()?.isLowerCase() == true }
        val resolvedCalleePkg =
            if (leadingPkgSegs.isNotEmpty()) {
                leadingPkgSegs.joinToString(".")
            } else {
                val rawFirstSeg =
                    (emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path)
                        ?.takeIf { it.qself == null }
                        ?.path
                        ?.segments
                        ?.toList()
                        ?.firstOrNull()
                        ?.cleanIdent()
                emitter.importedSimpleNameToPkg[calleeParts.first()]
                    ?: emitter.scopeBuilder
                        .resolveModuleBinding(calleeParts.first())
                        ?.takeIf { !it.isModuleImport }
                        ?.importedPath
                        ?.substringBeforeLast('.', missingDelimiterValue = "")
                        ?.takeIf { it.isNotEmpty() }
                    ?: rawFirstSeg?.let { rf ->
                        emitter.scopeBuilder
                            .resolveModuleBinding(rf)
                            ?.takeIf { !it.isModuleImport }
                            ?.importedPath
                            ?.substringBeforeLast('.', missingDelimiterValue = "")
                            ?.takeIf { it.isNotEmpty() }
                    }
            }
        val selfNsPrefix = emitter.currentNamespacePrefix()
        val isExternalCalleePkg =
            !resolvedCalleePkg.isNullOrEmpty() &&
                (selfNsPrefix == null || (resolvedCalleePkg != selfNsPrefix && !resolvedCalleePkg.startsWith("$selfNsPrefix.")))
        val keys =
            buildList {
                if (isExternalCalleePkg) add("$resolvedCalleePkg.${calleeParts.last()}")
                for (cand in listOf(callee, plainCalleeBase).distinct()) {
                    add(cand)
                    addAll(emitter.scopedAbiKeysForRenderedType(cand))
                    if (selfNsPrefix != null && cand.startsWith("$selfNsPrefix.")) {
                        add(cand.removePrefix("$selfNsPrefix."))
                    }
                    val parts = cand.split('.')
                    if (parts.size >= 2) {
                        add("${parts[parts.size - 2]}.${parts.last()}")
                    }
                    if (parts.isNotEmpty()) {
                        val curSub = emitter.currentSubpackageString()
                        if (curSub.isNotEmpty()) {
                            add("$curSub.$cand")
                        }
                    }
                }
                if (selfNsPrefix != null && resolvedCalleePkg != null && resolvedCalleePkg.startsWith("$selfNsPrefix.")) {
                    val relPkg = resolvedCalleePkg.removePrefix("$selfNsPrefix.")
                    if (relPkg.isNotEmpty()) {
                        add("$relPkg.${calleeParts.last()}")
                        if (calleeParts.size >= 2) {
                            add("$relPkg.$plainCalleeBase")
                        }
                    }
                }
            }.distinct()
        return isExternalCalleePkg to keys
    }

    private fun resolveCalleeParamNumericKinds(plainCalleeBase: String): List<NumericKind?>? {
        val cbParts = plainCalleeBase.split('.')
        if (cbParts.size == 2 && cbParts[1] == "tryFrom" && cbParts[0] in COMPANION_CONVERT_PRIMITIVES) {
            // `tryFrom` is overloaded across every numeric width; a single-key map lookup picks an arbitrary overload (e.g. Byte).
            return null
        }
        val (isExternalCalleePkg, calleeLookupKeys) = resolveCalleePackageAndKeys(plainCalleeBase)
        if (!isExternalCalleePkg) {
            calleeLookupKeys
                .firstNotNullOfOrNull { k ->
                    emitter.currentFunctionParamNumericKinds["$k#${rawArgs.size}"]
                        ?: emitter.currentFunctionParamNumericKinds[k]?.takeIf { it.size == rawArgs.size }
                }?.let { return it }
        }
        calleeLookupKeys
            .firstNotNullOfOrNull { k ->
                val paramTypes =
                    emitter.headerContext.crateFnParamSimpleTypes["$k#${rawArgs.size}"]
                        ?: emitter.headerContext.crateFnParamSimpleTypes[k]?.takeIf { it.size == rawArgs.size }
                        ?: emitter.headerContext.crateEnumVariantTupleFieldTypes[k]?.takeIf { it.size == rawArgs.size }
                        ?: emitter.headerContext.externalCrateFnParamSimpleTypes["$k#${rawArgs.size}"]
                        ?: emitter.headerContext.externalCrateFnParamSimpleTypes[k]?.takeIf { it.size == rawArgs.size }
                paramTypes
                    ?.map { fieldTy -> emitter.resolveNumericKind(fieldTy.removeSuffix("?").trim()) }
                    ?.takeIf { kinds -> kinds.any { it != null } }
            }?.let { return it }
        val simpleCallee = plainCalleeBase.simpleKotlinTypeName()
        emitter.inspector.structFieldNamesByType[simpleCallee]
            ?.takeIf { it.size == rawArgs.size }
            ?.let { fieldNames ->
                val synMap = emitter.inspector.structFieldSynTypesByType[simpleCallee].orEmpty()
                val kinds =
                    fieldNames.map { fName ->
                        synMap[fName]?.let { fSyn ->
                            emitter.resolveNumericKind(emitter.renderType(fSyn, selfTypeName).removeSuffix("?").trim())
                        }
                    }
                if (kinds.any { it != null }) return kinds
            }
        (calleeLookupKeys + simpleCallee)
            .distinct()
            .firstNotNullOfOrNull { k ->
                val fieldNames =
                    emitter.headerContext.crateStructFieldNames[k]
                        ?.takeIf { it.size == rawArgs.size }
                        ?: return@firstNotNullOfOrNull null
                val kinds =
                    fieldNames.map { fName ->
                        val fTy =
                            emitter.headerContext.crateStructFieldTypes["$k.$fName"]
                                ?: emitter.headerContext.crateStructFieldTypes["$simpleCallee.$fName"]
                        fTy?.let { emitter.resolveNumericKind(it.removeSuffix("?").trim()) }
                    }
                kinds.takeIf { it.any { kind -> kind != null } }
            }?.let { return it }
        if (isExternalCalleePkg) return null
        val rawIdent =
            (emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path)
                ?.takeIf { it.qself == null }
                ?.path
                ?.singleSegment()
                ?.cleanIdent()
        val localKt = rawIdent?.let { emitter.scopeBuilder.resolveLocalKotlinName(it) } ?: plainCalleeBase
        val fnPtr =
            emitter.currentTypedLocals[localKt]
                ?.removeSuffix("?")
                ?.trim()
                ?.let { emitter.synthesizedSamFnPtrByName[it] }
                ?: return null
        val inputs = fnPtr.inputs.toList()
        if (inputs.size != rawArgs.size) return null
        val prevExtern = emitter.inExternAbiSignature
        if (fnPtr.abi != null) emitter.inExternAbiSignature = true
        return try {
            inputs.map { arg -> emitter.resolveNumericKind(emitter.renderType(arg.ty, selfTypeName)) }
        } finally {
            emitter.inExternAbiSignature = prevExtern
        }
    }

    private fun resolveCalleeParamList(
        plainCalleeBase: String,
        byFn: Map<String, List<String>>,
    ): List<String>? {
        val (isExternalCalleePkg, calleeLookupKeys) = resolveCalleePackageAndKeys(plainCalleeBase)
        if (isExternalCalleePkg) return null
        return calleeLookupKeys.firstNotNullOfOrNull { k ->
            byFn["$k#${rawArgs.size}"] ?: byFn[k]?.takeIf { it.size == rawArgs.size }
        }
    }

    private fun resolveCalleeParamPointerKinds(plainCalleeBase: String): List<String>? {
        val ownerHead = plainCalleeBase.substringBeforeLast('.', "").substringAfterLast('.').trim()
        if (ownerHead.isNotEmpty() &&
            (
                ownerHead in emitter.inspector.declaredTraitsByName ||
                    ownerHead in emitter.headerContext.crateTraitSupertraits ||
                    ownerHead == "Hash"
            )
        ) {
            return null
        }
        val pointerKinds = emitter.currentFunctionParamPointerKinds
        val namespace = emitter.currentNamespacePrefix()
        if (namespace != null && plainCalleeBase.startsWith("$namespace.")) {
            val qualified = plainCalleeBase.removePrefix("$namespace.")
            val arityKey = "$qualified#${rawArgs.size}"
            val parameterTypes = emitter.headerContext.crateFnParamSimpleTypes
            if (arityKey in parameterTypes || parameterTypes[qualified]?.size == rawArgs.size) {
                // The qualified function has its own signature. A same-named function must not supply its pointer ABI.
                return pointerKinds[arityKey] ?: pointerKinds[qualified]?.takeIf { it.size == rawArgs.size }
            }
        }
        if (ownerHead.isNotEmpty() && ownerHead[0].isUpperCase()) {
            val (isExternalCalleePkg, calleeLookupKeys) = resolveCalleePackageAndKeys(plainCalleeBase)
            if (isExternalCalleePkg) return null
            val ownerScopedKeys = calleeLookupKeys.filter { key -> ".$ownerHead." in key || key.startsWith("$ownerHead.") }
            return ownerScopedKeys.firstNotNullOfOrNull { k ->
                pointerKinds["$k#${rawArgs.size}"] ?: pointerKinds[k]?.takeIf { it.size == rawArgs.size }
            }
        }
        return resolveCalleeParamList(plainCalleeBase, pointerKinds)
    }

    private fun resolveCalleeEnumVariantTupleFieldType(
        plainCalleeBase: String,
        argIdx: Int,
        callExpectedResultTy: String? = null,
    ): String? {
        val (_, calleeLookupKeys) = resolveCalleePackageAndKeys(plainCalleeBase)
        val rawFieldTy =
            calleeLookupKeys
                .firstNotNullOfOrNull { k ->
                    emitter.inspector.enumVariantFieldTypes[k]
                        ?.getOrNull(argIdx)
                        ?.let { emitter.renderType(it, selfTypeName) }
                        ?.takeIf { it.isNotEmpty() }
                }
                ?: calleeLookupKeys.firstNotNullOfOrNull { k ->
                    (emitter.headerContext.crateEnumVariantTupleFieldTypes[k] ?: emitter.headerContext.externalCrateFnParamSimpleTypes[k])
                        ?.getOrNull(argIdx)
                        ?.takeIf { it.isNotEmpty() }
                }
                ?: return null
        if (callExpectedResultTy != null) {
            val parsedExpected = callExpectedResultTy.removeSuffix("?").trim().asKotlinRenderedType()
            val ownerSimple = plainCalleeBase.substringBeforeLast('.', "").substringAfterLast('.')
            val resolvedOwner = ownerSimple.takeIf { it.isNotEmpty() }?.let(emitter::resolveTypeAliasOwnerName)
            if (parsedExpected != null &&
                parsedExpected.typeArgs.isNotEmpty() &&
                ownerSimple.isNotEmpty() &&
                (parsedExpected.simpleName == ownerSimple || parsedExpected.simpleName == resolvedOwner)
            ) {
                val enumGenerics =
                    emitter.file.items
                        .filterIsInstance<Item.Enum>()
                        .firstOrNull {
                            val name = rustTypeIdentToKotlin(it.ident.toString())
                            name == ownerSimple || name == resolvedOwner
                        }?.generics
                        ?: emitter
                            .scopedAbiKeysForRenderedType(ownerSimple)
                            .plus(listOfNotNull(ownerSimple, resolvedOwner))
                            .distinct()
                            .firstNotNullOfOrNull { key ->
                                CrateFnAstRegistry.lookupStructGenerics(emitter.headerContext.crateFnAstRegistryKey, key)
                            }
                val formalTypeParams =
                    enumGenerics
                        ?.params
                        ?.toList()
                        ?.filterIsInstance<GenericParam.TypeParam>()
                        ?.map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                        .orEmpty()
                if (formalTypeParams.size == parsedExpected.typeArgs.size) {
                    val subst = formalTypeParams.zip(parsedExpected.typeArgs).toMap()
                    return substituteTypeParamsLexical(rawFieldTy, subst)
                }
            }
        }
        return rawFieldTy
    }

    private fun hasDirectOrCrossFileCompanionMethod(
        ownerSimple: String,
        ktMethod: String,
        arity: Int,
    ): Boolean {
        val hasDirectSameFileCompanion =
            if (ownerSimple in emitter.inspector.companionMethodAritiesByType) {
                (ktMethod to arity) in emitter.inspector.companionMethodAritiesByType[ownerSimple].orEmpty()
            } else {
                ktMethod in emitter.inspector.companionMethodsByType[ownerSimple].orEmpty()
            }
        val ownerKeys = emitter.scopedAbiKeysForRenderedType(ownerSimple).map { "$it.$ktMethod" } + "$ownerSimple.$ktMethod"
        val hasCrossFileCompanion =
            ownerKeys.any { key ->
                val knownArities = emitter.headerContext.crateCompanionFnArities[key]
                if (knownArities != null) {
                    arity in knownArities
                } else {
                    key in emitter.headerContext.crateFnReturnTypes ||
                        key in emitter.headerContext.crateCompanionExtensionSubpackages
                }
            }
        return hasDirectSameFileCompanion || hasCrossFileCompanion
    }

    private fun tryRenderBlanketTraitDefaultStaticCall(
        plainCalleeBase: String,
        explicitGenericArgs: List<GenericArgument>,
        renderedArgList: List<String>,
    ): String? {
        val fp = plainFuncPath ?: return null
        if (fp.qself != null || '.' !in plainCalleeBase) return null
        val dotIdx = plainCalleeBase.lastIndexOf('.')
        val ownerPart = plainCalleeBase.substring(0, dotIdx).trim()
        val ktMethod = plainCalleeBase.substring(dotIdx + 1).trim()
        val ownerSimple = ownerPart.headKotlinTypePath().simpleKotlinTypeName()
        if (ownerSimple.isEmpty() || ownerSimple.first().isLowerCase()) return null
        if (ownerSimple in emitter.inspector.declaredTraitsByName ||
            ownerSimple in emitter.headerContext.crateTraitSupertraits ||
            ownerSimple in emitter.activeTypeParamNames ||
            ownerSimple in COMPANION_CAPABLE_VALUE_TYPES
        ) {
            return null
        }
        val arity = renderedArgList.size
        if (hasDirectOrCrossFileCompanionMethod(ownerSimple, ktMethod, arity)) return null
        val matchedSpec =
            emitter.selectBlanketTraitDefaultSpec(ownerSimple, ktMethod, arity, selfTypeName)
                ?: return null
        val ownerPathSegs = ownerPart.headKotlinTypePath().split('.').filter(String::isNotEmpty)
        val ownerIdentSeg =
            if (ownerPathSegs.size == 1) {
                Path.from(Ident.new(ownerPathSegs[0], Span.callSite()))
            } else {
                Path(
                    leadingColon = null,
                    segments =
                        PathSegmentList().apply {
                            for (segName in ownerPathSegs) {
                                push(PathSegment(Ident.new(segName, Span.callSite()), PathArguments.None)) { PathSep.default() }
                            }
                        },
                )
            }
        val ownerSyn = SynType.Path(null, ownerIdentSeg)
        val extraTypeArgs =
            explicitGenericArgs
                .filterIsInstance<GenericArgument.TypeArg>()
                .map { emitter.renderType(it.type, selfTypeName) }
        val explicitSyns = listOf(ownerSyn) + explicitGenericArgs.filterIsInstance<GenericArgument.TypeArg>().map { it.type }
        val forwardedWitnesses =
            emitter.resolveForwardedWitnessArgsForSignature(
                calleeSig = matchedSpec.sig,
                calleeBlock = matchedSpec.block,
                explicitTypeArgs = explicitSyns,
                renderedExistingArgs = renderedArgList,
                selfTypeName = selfTypeName,
                rawCallArgs = nonUnitArgs,
                calleeSelfTypeName = matchedSpec.selfTypeParamKt,
                expectedReturnRenderedType = emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType,
            )
        val helperSym =
            matchedSpec.sourceSubpkg?.let { sub ->
                emitter.currentNamespacePrefix()?.let { ns ->
                    val pkg = if (sub.isEmpty()) ns else "$ns.$sub"
                    emitter.bindOrQualifyResolvedCrossSymbol("$pkg.${matchedSpec.helperFnName}")
                }
            } ?: matchedSpec.helperFnName
        val allTypeArgs = (listOf(ownerPart) + extraTypeArgs).joinToString(", ")
        val allCallArgs = (renderedArgList + forwardedWitnesses).joinToString(", ")
        return "$helperSym<$allTypeArgs>($allCallArgs)"
    }

    private fun tryRenderStandaloneCompanionTraitStaticCall(
        plainCalleeBase: String,
        explicitGenericArgs: List<GenericArgument>,
        renderedArgList: List<String>,
    ): String? {
        val fp = plainFuncPath ?: return null
        if (fp.qself != null || '.' !in plainCalleeBase) return null
        val dotIdx = plainCalleeBase.lastIndexOf('.')
        val ownerPart = plainCalleeBase.substring(0, dotIdx).trim()
        val ktMethod = plainCalleeBase.substring(dotIdx + 1).trim()
        if (ktMethod !in setOf("from", "tryFrom", "fromStr", "default")) return null
        val ownerSimple = ownerPart.headKotlinTypePath().simpleKotlinTypeName()
        if (ownerSimple.isEmpty() || ownerSimple.first().isLowerCase()) return null
        if (ownerSimple in COMPANION_CAPABLE_VALUE_TYPES && ktMethod == "from" && nonUnitArgs.size == 1 && renderedArgList.size == 1) {
            val given = emitter.inferExprRenderedType(nonUnitArgs[0], selfTypeName)?.removeSuffix("?")?.trim()
            return given?.let { emitter.tryResolveStandaloneFromIntoCall(it, ownerPart, renderedArgList[0]) }
        }
        if (ownerSimple in emitter.inspector.declaredTraitsByName ||
            ownerSimple in emitter.headerContext.crateTraitSupertraits ||
            ownerSimple in emitter.activeTypeParamNames ||
            ownerSimple in COMPANION_CAPABLE_VALUE_TYPES
        ) {
            return null
        }
        val ownerPkg = ownerPart.headKotlinTypePath().substringBeforeLast('.', "")
        val isForeignQualifiedOwner = ownerPkg.isNotEmpty() && ownerPkg != emitter.headerContext.packageName
        val hasDirectSameFileCompanion =
            !isForeignQualifiedOwner &&
                if (ownerSimple in emitter.inspector.companionMethodAritiesByType) {
                    (ktMethod to renderedArgList.size) in emitter.inspector.companionMethodAritiesByType[ownerSimple].orEmpty()
                } else {
                    ktMethod in emitter.inspector.companionMethodsByType[ownerSimple].orEmpty()
                }
        if (hasDirectSameFileCompanion) return null
        if (ktMethod == "from" && nonUnitArgs.size == 1 && renderedArgList.size == 1) {
            val arg0Ty = emitter.inferExprRenderedType(nonUnitArgs[0], selfTypeName)?.removeSuffix("?")?.trim()
            if (arg0Ty != null) {
                emitter.tryResolveStandaloneFromIntoCall(arg0Ty, ownerPart, renderedArgList[0])?.let { return it }
            }
        }
        val standaloneCand = "$ktMethod${ownerSimple}T"
        val standaloneSpec = CrateFnAstRegistry.lookupStandaloneTraitFn(emitter.headerContext.crateFnAstRegistryKey, standaloneCand)
        val knownSameFile = standaloneCand in emitter.inspector.declaredTopLevelFnRawNames.map(::rustFunctionIdentToKotlin)
        val knownCrateSubpkg = emitter.resolveCrateSubpackageTargetPkg(standaloneCand)
        if (standaloneSpec == null && !knownSameFile && knownCrateSubpkg == null) return null
        if (ktMethod == "from" && nonUnitArgs.size == 1) {
            val arg0Head =
                emitter
                    .inferExprRenderedType(nonUnitArgs[0], selfTypeName)
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.simpleKotlinTypeName()
            val formalParam0Head =
                standaloneSpec
                    ?.sig
                    ?.typedParamSynTypeAt(0)
                    ?.let { emitter.renderType(it, selfTypeName) }
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.simpleKotlinTypeName()
            val specTps =
                standaloneSpec
                    ?.sig
                    ?.generics
                    ?.kotlinTypeParamNames()
                    .orEmpty()
                    .toSet()
            if (formalParam0Head != null &&
                formalParam0Head !in specTps &&
                arg0Head != null &&
                arg0Head != formalParam0Head
            ) {
                return null
            }
            if (ownerSimple == "NonNull" && arg0Head != "Box") {
                return null
            }
        }
        val targetCall =
            if (knownCrateSubpkg != null) {
                emitter.registerCrateSubpackageSymbolImport(standaloneCand, knownCrateSubpkg, qualifyOnCollision = true)
            } else {
                standaloneCand
            }
        val ownerTypeArgs =
            (
                fp.path.segments
                    .toList()
                    .dropLast(1)
                    .lastOrNull()
                    ?.arguments as? PathArguments.AngleBracketed
            )?.args
                ?.toList()
                .orEmpty()
                .filterIsInstance<GenericArgument.TypeArg>()
                .filterNot { it.type is SynType.Infer }
        val explicitArgsSuffix =
            explicitGenericArgs
                .filterIsInstance<GenericArgument.TypeArg>()
                .filterNot { it.type is SynType.Infer }
                .takeIf { it.isNotEmpty() }
                ?.joinToString(", ", prefix = "<", postfix = ">") { emitter.renderType(it.type, selfTypeName) }
                ?: calleeShape.typeArgsSuffix.takeIf { it.isNotEmpty() }
                ?: ownerTypeArgs
                    .takeIf { it.isNotEmpty() }
                    ?.joinToString(", ", prefix = "<", postfix = ">") { emitter.renderType(it.type, selfTypeName) }
                    .orEmpty()
        return "$targetCall$explicitArgsSuffix(${renderedArgList.joinToString(", ")})"
    }

    internal data class ResolvedStaticTraitCall(
        val kotlinFunction: String,
        val nominalReturnType: String?,
    )

    fun resolveStandaloneStaticTraitCall(): ResolvedStaticTraitCall? =
        declaredStandaloneStaticTraitCall()
            ?: emitter.implementedFunction(emitter.unwrapParenOrGroupExpr(expr.func))?.let { fnFq ->
                val rawPath = emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path
                val isFromSingleArg = rawPath?.path?.lastCleanIdent() == "from" && rawArgs.size == 1
                if (isFromSingleArg) {
                    val fnSimple = fnFq.substringAfterLast('.')
                    val arg0Ty = emitter.inferExprRenderedType(rawArgs[0], selfTypeName)?.removeSuffix("?")?.trim()
                    val arg0Head = arg0Ty?.headKotlinTypePath()?.simpleKotlinTypeName()
                    val candSpec = CrateFnAstRegistry.lookupStandaloneTraitFn(emitter.headerContext.crateFnAstRegistryKey, fnSimple)
                    val candParamHead =
                        candSpec
                            ?.sig
                            ?.typedParamSynTypeAt(0)
                            ?.let {
                                emitter
                                    .renderType(it, selfTypeName = null)
                                    .removeSuffix("?")
                                    .trim()
                                    .headKotlinTypePath()
                                    .simpleKotlinTypeName()
                            }
                    if (!arg0Head.isNullOrEmpty() &&
                        !candParamHead.isNullOrEmpty() &&
                        arg0Head != candParamHead &&
                        candParamHead !in setOf("Any", "T", "U")
                    ) {
                        return@let null
                    }
                }
                ResolvedStaticTraitCall(fnFq, nominalReturnType = null)
            }

    private fun declaredStandaloneStaticTraitCall(): ResolvedStaticTraitCall? {
        val path = emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path ?: return null
        val segments = path.path.segments.toList()
        val hasDisallowedArgs =
            if (path.qself != null && path.qself!!.position > 0) {
                segments.drop(path.qself!!.position).any { it.arguments !is PathArguments.None }
            } else {
                segments.any { it.arguments !is PathArguments.None }
            }
        if (segments.isEmpty() || hasDisallowedArgs || nonUnitArgs.size != rawArgs.size) return null
        val method = segments.last().cleanIdent()
        val qself = path.qself
        val owners =
            if (qself == null) {
                segments.dropLast(1).map { it.cleanIdent() }
            } else {
                val qPath = unwrapSynType(qself.ty).unqualifiedPath() ?: return null
                val rawSegs = qPath.cleanIdentStrings()
                if (rawSegs == listOf("Self") && selfTypeName != null) {
                    listOf(selfTypeName.headKotlinTypePath())
                } else {
                    rawSegs
                }
            }
        val owner = resolveStaticCallType(owners) ?: return null
        val explicitTrait =
            if (qself != null && qself.position > 0) {
                if (qself.position != segments.lastIndex) return null
                resolveStaticCallType(segments.take(qself.position).map { it.cleanIdent() }) ?: return null
            } else {
                null
            }
        val header = emitter.headerContext
        val importedTypes by lazy(LazyThreadSafetyMode.NONE) {
            emitter.scopeBuilder.moduleBindings.keys
                .mapNotNull { name ->
                    emitter.scopeBuilder
                        .resolveModuleBinding(name)
                        ?.takeUnless { it.isModuleImport }
                        ?.importedPath
                }.toSet()
        }
        val visibleItems by lazy(LazyThreadSafetyMode.NONE) { emitter.file.items.toList() + emitter.activeLocalBlockItems }
        val wildcardUses by lazy(LazyThreadSafetyMode.NONE) {
            buildList {
                for (item in visibleItems.filterIsInstance<Item.Use>()) {
                    if (!itemHasDocOnlyCfg(item)) collectUseLeaves(item.tree, emptyList(), this)
                }
            }.filter { it.segments.lastOrNull() == "*" }
        }
        val current = emitter.currentNamespacePrefix()
        val std = CoreIntrinsicLowering.resolveStdNamespace(header)
        val (namespace, registry) =
            if (current != null && owner.startsWith("$current.")) {
                current to header.crateFnAstRegistryKey
            } else {
                emitter.lookupRustPathDependencyAbi(owner)?.let { (provider, abi) -> provider to abi.registryKey }
                    ?: run {
                        if (!owner.startsWith("$std.")) return null
                        if (explicitTrait == null && importedTypes.none { it != owner && it.startsWith("$std.") } && wildcardUses.isEmpty()) return null
                        val stdAbi = header.rustStdStaticTraitAbi?.invoke() ?: return null
                        std to stdAbi.registryKey
                    }
            }
        val relativeOwner = owner.removePrefix("$namespace.")
        if (explicitTrait == null && CrateFnAstRegistry.hasInherentStaticMethod(registry, relativeOwner, method)) return null
        fun selectCandidate(
            candidateRelativeOwner: String,
            candidateExplicitTrait: String?,
        ): CrateStandaloneStaticTraitMethod? =
            CrateFnAstRegistry
                .lookupStandaloneStaticTraitMethods(registry, candidateRelativeOwner, method)
                .filter { candidate ->
                    if (candidate.arity != rawArgs.size) return@filter false
                    if (method == "from" && rawArgs.size == 1) {
                        val arg0Ty = emitter.inferExprRenderedType(rawArgs[0], selfTypeName)?.removeSuffix("?")?.trim()
                        val arg0Head = arg0Ty?.headKotlinTypePath()?.simpleKotlinTypeName()
                        val candSpec = CrateFnAstRegistry.lookupStandaloneTraitFn(registry, candidate.kotlinName)
                        val candParamHead =
                            candSpec
                                ?.sig
                                ?.typedParamSynTypeAt(0)
                                ?.let {
                                    emitter
                                        .renderType(it, selfTypeName = null)
                                        .removeSuffix("?")
                                        .trim()
                                        .headKotlinTypePath()
                                        .simpleKotlinTypeName()
                                }
                        if (!arg0Head.isNullOrEmpty() &&
                            !candParamHead.isNullOrEmpty() &&
                            arg0Head != candParamHead &&
                            candParamHead !in setOf("Any", "T", "U")
                        ) {
                            return@filter false
                        }
                    }
                    val trait = "$namespace.${candidate.trait}"
                    if (candidateExplicitTrait != null) return@filter candidateExplicitTrait == trait
                    val locallyDeclared =
                        trait.substringBeforeLast('.') == header.packageName &&
                            visibleItems.any {
                                it is Item.Trait && !itemHasDocOnlyCfg(it) && rustTypeIdentToKotlin(it.ident.cleanIdent()) == trait.substringAfterLast('.')
                            }
                    trait in importedTypes || locallyDeclared ||
                        wildcardUses.any { use ->
                            val aliasedPath = use.segments.dropLast(1) + trait.substringAfterLast('.')
                            emitter.resolveKotlinImportPath(aliasedPath, forceTypeLeaf = true) == trait
                        }
                }.distinctBy { it.sourceSubpkg to it.kotlinName }
                .singleOrNull()
        val selected =
            selectCandidate(relativeOwner, explicitTrait)
                ?: if (explicitTrait == null &&
                    method != "default" &&
                    emitter.callArgumentNestingDepth == 0
                ) {
                    val inferredOwnerNames =
                        listOfNotNull(
                            emitter.currentExpectedParseTargetType?.headKotlinTypePath()?.takeIf { it.isNotEmpty() },
                            emitter.currentEnclosingReturnRenderedType?.headKotlinTypePath()?.takeIf { it.isNotEmpty() },
                            selfTypeName?.headKotlinTypePath()?.takeIf { it.isNotEmpty() },
                        ).distinct()
                    inferredOwnerNames.firstNotNullOfOrNull { ownerSimple ->
                        val resolvedTarget = resolveStaticCallType(listOf(ownerSimple))
                        if (resolvedTarget != null && resolvedTarget.startsWith("$namespace.")) {
                            selectCandidate(resolvedTarget.removePrefix("$namespace."), owner)
                                ?.takeIf { it.kotlinName != emitter.currentEnclosingFunctionName }
                        } else {
                            null
                        }
                    }
                } else {
                    null
                }
                ?: return null
        val pkg = if (selected.sourceSubpkg.isEmpty()) namespace else "$namespace.${selected.sourceSubpkg}"
        return ResolvedStaticTraitCall("$pkg.${selected.kotlinName}", selected.nominalReturnType?.let { "$namespace.$it" })
    }

    private fun resolveStaticCallType(segments: List<String>): String? {
        val raw = segments.singleOrNull()
        if (raw == null) {
            if (segments.isEmpty()) return null
            return emitter.resolveCrossModulePathTarget(segments, inTypePosition = true)?.takeIf { it.second.isEmpty() }?.first
        }
        val type = rustTypeIdentToKotlin(raw)
        if (type in emitter.activeTypeParamNames) return null
        val imported =
            emitter.scopeBuilder
                .resolveModuleBinding(raw)
                ?.takeUnless { it.isModuleImport }
                ?.importedPath
        if (imported != null) return imported
        val pkg = emitter.headerContext.packageName ?: return null
        return "$pkg.$type".takeIf { type in emitter.inspector.declaredTypeNames || type in emitter.inspector.declaredTraitsByName }
    }

    private fun resolveCalleeParamSimpleTypes(plainCalleeBase: String): List<String>? {
        val (isExternalCalleePkg, calleeLookupKeys) = resolveCalleePackageAndKeys(plainCalleeBase)
        fun lookupIn(byFn: Map<String, List<String>>): List<String>? =
            calleeLookupKeys.firstNotNullOfOrNull { k ->
                byFn["$k#${rawArgs.size}"]
                    ?: byFn[k]?.takeIf { it.size == rawArgs.size }
                    ?: byFn[k]?.takeIf { it.size > rawArgs.size && it.drop(rawArgs.size).all { p -> p == "Usize" } }?.take(rawArgs.size)
            }
        return if (isExternalCalleePkg) {
            lookupIn(emitter.headerContext.externalCrateFnParamSimpleTypes)
        } else {
            lookupIn(emitter.headerContext.crateFnParamSimpleTypes)
                ?: lookupIn(emitter.headerContext.externalCrateFnParamSimpleTypes)
        }
    }

    private fun resolveCalleeReturnRenderedType(plainCalleeBase: String): String? {
        if ('.' !in plainCalleeBase) {
            val synRet =
                emitter.inspector.topLevelFnReturnSynTypes[plainCalleeBase]
                    ?: emitter.sameFileUniqueTopFn(plainCalleeBase)?.sig?.output?.let { out ->
                        (out as? ReturnType.TypeReturn)?.ty
                    }
            if (synRet != null) {
                val prevExtern = emitter.inExternAbiSignature
                if (plainCalleeBase in emitter.inspector.externFnKotlinNames) emitter.inExternAbiSignature = true
                return try {
                    emitter.renderType(synRet, selfTypeName)
                } finally {
                    emitter.inExternAbiSignature = prevExtern
                }
            }
        }
        val (isExternalCalleePkg, calleeLookupKeys) = resolveCalleePackageAndKeys(plainCalleeBase)
        if (isExternalCalleePkg) return null
        return calleeLookupKeys.firstNotNullOfOrNull { k ->
            emitter.headerContext.crateFnReturnTypes[k]?.takeIf { it.isNotEmpty() }
        }
    }

    private fun renderCallArguments(
        plainCalleeBase: String,
        calleeParamNumericKinds: List<NumericKind?>?,
        subslicePreStmts: MutableList<String>,
        subslicePostStmts: MutableList<String>,
    ): List<String> {
        val savedKind = emitter.currentExpectedNumericKind
        val savedParseTarget = emitter.currentExpectedParseTargetType
        emitter.currentExpectedNumericKind = null
        emitter.currentExpectedParseTargetType = null
        emitter.callArgumentNestingDepth++
        val reservedCallFrameVar = emitter.allocateCallStackFrameVarName()
        val prevActiveCallStackFrameVars = emitter.activeCallStackFrameVars
        emitter.activeCallStackFrameVars = prevActiveCallStackFrameVars + reservedCallFrameVar
        val allowConstArrayPtr =
            !emitter.shouldSkipConstArrayPtrStackWrapping(
                expr,
                plainCalleeBase.split('.').takeLast(2).joinToString("."),
                selfTypeName,
            ) &&
                !emitter.shouldSkipConstArrayPtrStackWrapping(
                    expr,
                    plainCalleeBase.substringAfterLast('.'),
                    selfTypeName,
                )
        val unwrappedFuncPath = (emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path)?.takeIf { it.qself == null }
        val rawCallSegs =
            run {
                val path = unwrappedFuncPath?.path ?: return@run emptyList()
                path.segments.toList().map { it.ident.toString().removePrefix("r#") }
            }
        val calleeParamPointerKinds = resolveCalleeParamPointerKinds(plainCalleeBase)
        val calleeParamSimpleTypes = resolveCalleeParamSimpleTypes(plainCalleeBase)
        val calleeTypedInputs: List<FnArg.Typed>? =
            run {
                val dotIdx = plainCalleeBase.lastIndexOf('.')
                val calleeSig =
                    if (dotIdx > 0) {
                        val ownerKt = plainCalleeBase.substring(0, dotIdx).substringAfterLast('.')
                        val methodRaw = rawCallSegs.lastOrNull() ?: plainCalleeBase.substring(dotIdx + 1)
                        emitter.sameFileUniqueImplMethod(ownerKt, methodRaw)?.first?.sig
                            ?: CrateFnAstRegistry.lookupMethod(emitter.headerContext.crateFnAstRegistryKey, ownerKt, methodRaw)?.first
                    } else {
                        val fnRaw = rawCallSegs.lastOrNull() ?: plainCalleeBase
                        emitter
                            .getFnLookupIndex()
                            .entriesByKey[fnRaw]
                            ?.singleOrNull()
                            ?.sig
                            ?: CrateFnAstRegistry.lookupTopFn(emitter.headerContext.crateFnAstRegistryKey, fnRaw)?.sig
                    }
                calleeSig
                    ?.inputs
                    ?.toList()
                    ?.filterIsInstance<FnArg.Typed>()
                    ?.takeIf { it.size == rawArgs.size }
            }
        val callExpectedResultTy =
            savedParseTarget
                ?: savedKind?.let(emitter::numericKindToPureTypeName)
                ?: emitter.currentEnclosingReturnRenderedType
        val qselfFuncPath = (emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path)?.takeIf { it.qself != null }
        val qselfNumericKind =
            qselfFuncPath?.qself?.ty?.let { qTy ->
                emitter.resolveNumericKind(emitter.renderType(qTy, selfTypeName).removeSuffix("?").trim())
            }
        val qselfTraitMethodSig =
            qselfFuncPath?.let { qPath ->
                val qs = qPath.qself!!
                val segs = qPath.path.segments.toList()
                val rawFnIdent = segs.lastOrNull()?.cleanIdent()
                val qTraitKt = if (qs.position > 0 && qs.position < segs.size) rustTypeIdentToKotlin(segs[qs.position - 1].cleanIdent()) else null
                if (qTraitKt != null && rawFnIdent != null) {
                    emitter
                        .lookupDeclaredTraitAst(qTraitKt)
                        ?.items
                        ?.filterIsInstance<TraitItem.Fn>()
                        ?.firstOrNull { !traitItemHasDocOnlyCfg(it) && it.sig.cleanFnName() == rawFnIdent }
                        ?.sig
                } else {
                    null
                }
            }
        return try {
            rawArgs.mapIndexed { argIdx, argExpr ->
                val expectedMutRefParamTy =
                    calleeTypedInputs?.getOrNull(argIdx)?.let { emitter.renderType(it.patType.ty, selfTypeName).trim() }
                        ?: calleeParamSimpleTypes?.getOrNull(argIdx)
                val subsliceSpec =
                    emitter.tryExtractMutableArraySubsliceArg(
                        argExpr = argExpr,
                        argIndex = argIdx,
                        expectMutableList = {
                            emitter.calleeExpectsMutableListSliceParam(plainCalleeBase, argIdx) ||
                                expectedMutRefParamTy?.startsWith("MutableList<") == true ||
                                emitter.expectedRenderedType(argExpr)?.startsWith("MutableList<") == true ||
                                emitter
                                    .resolveCallArgExpectedCollectionOrArrayType(expr.func, argIdx, rawArgs.size, selfTypeName)
                                    ?.startsWith("MutableList<") == true
                        },
                        indent = indent,
                        selfTypeName = selfTypeName,
                        acquireCallFrameVar = {
                            usedCallFrameVar = reservedCallFrameVar
                            reservedCallFrameVar
                        },
                        allowConstArrayPtr = allowConstArrayPtr,
                    )
                        ?: emitter.tryExtractMutableSliceAsArrayArg(
                            argExpr = argExpr,
                            argIndex = argIdx,
                            parameterType = emitter.resolveCalleeExprParamSynType(expr.func, argIdx, selfTypeName),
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
                    subslicePreStmts += subsliceSpec.first
                    subslicePostStmts += subsliceSpec.third
                    val isVariadicSysArg =
                        callee == "syscall" ||
                            callee.endsWith(".syscall") ||
                            ((callee == "ioctl" || callee.endsWith(".ioctl")) && argIdx >= 2)
                    return@mapIndexed if (isVariadicSysArg) "${subsliceSpec.second}.rawAddress" else subsliceSpec.second
                }
                emitter.renderArgumentOfKnownForm(expr.func, argIdx, argExpr, indent, selfTypeName)?.let { return@mapIndexed it }
                val knownNonPointerAstParam =
                    calleeTypedInputs?.getOrNull(argIdx)?.patType?.ty?.let { paramTy ->
                        val unwrappedParam = unwrapSynType(paramTy)
                        unwrappedParam !is SynType.Ptr &&
                            emitter
                                .renderType(paramTy, selfTypeName)
                                .trim()
                                .removeSuffix("?")
                                .headKotlinTypePath()
                                .simpleKotlinTypeName() !in
                            setOf("ConstPtr", "MutPtr", "NonNull")
                    } == true
                val expectedPointerKind =
                    if (knownNonPointerAstParam) {
                        null
                    } else {
                        calleeParamPointerKinds?.getOrNull(argIdx)?.takeIf { it.isNotEmpty() }
                            ?: (emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path)
                                ?.let { emitter.dependencyPointerKind(it, argIdx, rawArgs.size) }
                    }
                val expectedParamSimpleType = calleeParamSimpleTypes?.getOrNull(argIdx)?.takeIf { it.isNotEmpty() }
                val qselfParamNumericKind =
                    if (qselfNumericKind != null) {
                        val isGenericOrSelfSimple =
                            expectedParamSimpleType?.removeSuffix("?")?.trim() in setOf("T", "Self")
                        val calleeLeaf = plainCalleeBase.substringAfterLast('.')
                        val topSig =
                            CrateFnAstRegistry.lookupTopFn(emitter.headerContext.crateFnAstRegistryKey, calleeLeaf)?.sig
                                ?: emitter
                                    .getFnLookupIndex()
                                    .entriesByKey[calleeLeaf]
                                    ?.firstOrNull()
                                    ?.sig
                        val isTopFnTypeParamArg =
                            topSig?.let { sig ->
                                val paramTy = sig.typedParamSynTypeAt(argIdx)?.let(::unwrapSynType) as? SynType.Path
                                val tpNames =
                                    sig.generics.params
                                        .toList()
                                        .filterIsInstance<GenericParam.TypeParam>()
                                        .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                                        .toSet()
                                val firstIdent = paramTy?.path?.firstCleanIdent()
                                paramTy != null &&
                                    paramTy.qself == null &&
                                    paramTy.path.segments.len() == 1 &&
                                    firstIdent != null &&
                                    rustTypeIdentToKotlin(firstIdent) in tpNames
                            } == true
                        val isTraitSelfParamArg =
                            qselfTraitMethodSig?.let { sig ->
                                val typedIdx = if (sig.hasSelfReceiver()) argIdx - 1 else argIdx
                                if (typedIdx < 0) {
                                    true
                                } else {
                                    val pTy = sig.typedParamSynTypeAt(typedIdx)?.let(::unwrapSynType) as? SynType.Path
                                    val firstSeg =
                                        pTy
                                            ?.path
                                            ?.segments
                                            ?.toList()
                                            ?.firstOrNull()
                                            ?.cleanIdent()
                                    firstSeg == "Self"
                                }
                            } == true
                        if (isGenericOrSelfSimple || isTopFnTypeParamArg || isTraitSelfParamArg) qselfNumericKind else null
                    } else {
                        null
                    }
                val paramKind =
                    calleeParamNumericKinds?.get(argIdx)
                        ?: if (argIdx == 0 && rawArgs.size == 1 && plainCalleeBase.substringAfterLast('.') == "new") {
                            val atomicOwner = plainCalleeBase.substringBeforeLast('.').substringAfterLast('.').trim()
                            atomicOwnerValueNumericKind(atomicOwner)
                        } else {
                            qselfParamNumericKind
                        }
                when {
                    (callee == "ioctl" || callee.endsWith(".ioctl")) && argIdx >= 2 ->
                        renderVariadicI64OrPtrArg(argExpr, allowAddressablePtr = true, preferI64Init = false)
                    (callee == "syscall" || callee.endsWith(".syscall")) && argIdx == 0 ->
                        emitter.renderTypedNumericInitializer(
                            argExpr,
                            paramKind ?: if (emitter.headerContext.rawAbiMode) NumericKind.I64 else NumericKind.C_LONG,
                            indent,
                            selfTypeName,
                        )
                    (callee == "syscall" || callee.endsWith(".syscall")) && argIdx >= 1 ->
                        renderVariadicI64OrPtrArg(argExpr, allowAddressablePtr = true, preferI64Init = false)
                    paramKind != null -> {
                        emitter.currentExpectedParseTargetType = expectedParamSimpleType ?: emitter.numericKindToPureTypeName(paramKind)
                        try {
                            emitter.renderTypedNumericInitializer(argExpr, paramKind, indent, selfTypeName)
                        } finally {
                            emitter.currentExpectedParseTargetType = null
                        }
                    }
                    else -> {
                        val expectedSimpleHead =
                            expectedParamSimpleType
                                ?.removeSuffix("?")
                                ?.trim()
                                ?.headKotlinTypePath()
                                ?.simpleKotlinTypeName()
                        val prevTarget = emitter.currentExpectedParseTargetType
                        if (expectedSimpleHead == "Arguments") {
                            emitter.currentExpectedParseTargetType = "Arguments"
                        }
                        try {
                            renderGeneralCallArgument(argIdx, argExpr, rawCallSegs, expectedPointerKind, expectedParamSimpleType, callExpectedResultTy)
                                .let { renderedArg ->
                                    // Rust coerces `*mut T` to a `*const T` parameter implicitly.
                                    val takesConstPtr = (expectedSimpleHead ?: emitter.expectedRenderedType(argExpr)?.headKotlinTypePath()) == "ConstPtr"
                                    if (expectedPointerKind == null && takesConstPtr) {
                                        coerceMutPtrArgToConstPtr(renderedArg, emitter.inferExprRenderedType(argExpr, selfTypeName))
                                    } else {
                                        renderedArg
                                    }
                                }
                        } finally {
                            emitter.currentExpectedParseTargetType = prevTarget
                        }
                    }
                }
            }
        } finally {
            emitter.activeCallStackFrameVars = prevActiveCallStackFrameVars
            emitter.callArgumentNestingDepth--
            emitter.currentExpectedNumericKind = savedKind
            emitter.currentExpectedParseTargetType = savedParseTarget
        }
    }

    private fun renderVariadicI64OrPtrArg(
        argExpr: Expr,
        allowAddressablePtr: Boolean,
        preferI64Init: Boolean,
    ): String {
        val isIntLitArg = (emitter.unwrapParenOrGroupExpr(argExpr) as? Expr.Lit)?.lit is Lit.Int
        val unwrappedRefArg = emitter.unwrapParenOrGroupExpr(argExpr) as? Expr.Reference
        val refArgLocal = unwrappedRefArg?.expr?.let(emitter::extractSingleSegmentLocalKotlinName)
        val refArgStorage = refArgLocal?.let { emitter.currentAddressableLocals[it] }
        return when {
            allowAddressablePtr && unwrappedRefArg != null && refArgStorage != null -> "$refArgStorage.rawAddress"
            preferI64Init || isIntLitArg || emitter.inferExprNumericKind(argExpr, selfTypeName) != null ->
                emitter.renderTypedNumericInitializer(argExpr, NumericKind.I64, indent, selfTypeName)
            else -> {
                emitter.currentExpectedNumericKind = null
                val r = emitter.renderExpr(argExpr, indent, selfTypeName)
                emitter.renderCastExpression(r, "Long", argExpr, selfTypeName)
            }
        }
    }

    private fun resolveClosureArgExpectationForCall(
        argIdx: Int,
        paramSynTy: SynType?,
        rawCallSegs: List<String>,
        callExpectedResultTy: String?,
    ): Pair<Map<Int, String>, String?>? {
        if (paramSynTy == null || rawCallSegs.isEmpty()) return null
        val sig =
            if (rawCallSegs.size == 1) {
                val rawIdent = rawCallSegs[0]
                val ktIdent = rustFunctionIdentToKotlin(rawIdent)
                sameFileNestedItems(emitter.file.items)
                    .filterIsInstance<Item.Fn>()
                    .firstOrNull { !itemHasDocOnlyCfg(it) && (it.sig.cleanFnName() == rawIdent || rustFunctionIdentToKotlin(it.sig.cleanFnName()) == ktIdent) }
                    ?.sig
                    ?: CrateFnAstRegistry.lookupTopFn(emitter.headerContext.crateFnAstRegistryKey, rawIdent)?.sig
            } else {
                val ownerRaw = rawCallSegs[rawCallSegs.size - 2]
                val ownerKt = if (ownerRaw == "Self") selfTypeName?.headKotlinTypePath() else rustTypeIdentToKotlin(ownerRaw)
                val methodKt = rustFunctionIdentToKotlin(rawCallSegs.last())
                ownerKt?.let { emitter.resolveMethodSignatureForOwner(it, methodKt)?.second }
                    ?: CrateFnAstRegistry.lookupTopFn(emitter.headerContext.crateFnAstRegistryKey, rawCallSegs.last())?.sig
            } ?: return null
        val explicitTypeArgsRendered =
            (
                (
                    plainFuncPath
                        ?.path
                        ?.segments
                        ?.last()
                        ?.arguments as? PathArguments.AngleBracketed
                )?.args
                    ?.toList()
                    .orEmpty()
            ).filterIsInstance<GenericArgument.TypeArg>()
                .map { emitter.renderType(it.type, selfTypeName).trim() }
        val formalTypeParamNames =
            sig.generics.params
                .toList()
                .filterIsInstance<GenericParam.TypeParam>()
                .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
        val explicitSubstitutions =
            formalTypeParamNames
                .zip(explicitTypeArgsRendered)
                .toMap()
                .toMutableMap()
        if (explicitSubstitutions.size < formalTypeParamNames.size) {
            val formalSet = formalTypeParamNames.toSet()
            val typedInputs = sig.inputs.toList().filterIsInstance<FnArg.Typed>()
            for ((otherIdx, otherInput) in typedInputs.withIndex()) {
                if (otherIdx == argIdx || otherIdx >= rawArgs.size) continue
                val otherUnwrapped =
                    unwrapSynType(otherInput.patType.ty).let { u ->
                        if (u is SynType.Reference) unwrapSynType(u.elem) else u
                    }
                val otherTp =
                    (otherUnwrapped as? SynType.Path)
                        ?.takeIf { it.qself == null && it.path.segments.size == 1 }
                        ?.path
                        ?.lastKotlinTypeName()
                if (otherTp != null && otherTp in formalSet && otherTp !in explicitSubstitutions) {
                    val inferredArg =
                        emitter
                            .inferExprRenderedType(rawArgs[otherIdx], selfTypeName)
                            ?.removeSuffix("?")
                            ?.trim()
                    if (!inferredArg.isNullOrEmpty() && inferredArg !in setOf("Any", "Any?", "*")) {
                        explicitSubstitutions[otherTp] = inferredArg
                    }
                }
            }
        }
        return emitter.extractClosureExpectedParamAndReturnTypes(
            sig = sig,
            paramIndex = argIdx,
            selfTypeName = selfTypeName,
            callExpectedResultTy = callExpectedResultTy,
            explicitTypeSubstitutions = explicitSubstitutions,
        )
    }

    private fun renderGeneralCallArgument(
        argIdx: Int,
        argExpr: Expr,
        rawCallSegs: List<String>,
        expectedPointerKind: String? = null,
        expectedParamSimpleType: String? = null,
        callExpectedResultTy: String? = null,
    ): String {
        emitter.currentExpectedNumericKind = null
        val paramSynTy = emitter.resolveCalleeExprParamSynType(expr.func, argIdx, selfTypeName)
        val unwrappedArg = emitter.unwrapParenOrGroupExpr(argExpr)
        emitter.recordSliceConversion(argExpr, paramSynTy, selfTypeName)
        emitter.renderBoundCFunctionArgument(expr.func, paramSynTy, unwrappedArg)?.let { return it }
        emitter.renderFunctionGivingLists(unwrappedArg, indent, selfTypeName)?.let { return it }
        emitter.renderCallbackForOtherFile(expr.func, paramSynTy, unwrappedArg, indent, selfTypeName)?.let { return it }
        if (unwrappedArg is Expr.Path && unwrappedArg.qself == null && unwrappedArg.path.segments.size >= 2) {
            val pathSegs = unwrappedArg.path.segments.toList()
            val ownerRaw = pathSegs[pathSegs.size - 2].cleanIdent()
            val leafRaw = pathSegs.last().cleanIdent()
            val ownerKt = rustTypeIdentToKotlin(ownerRaw)
            val isTraitOrPrimOwner =
                emitter.rustPrimitivePathNameToKind(ownerRaw) != null ||
                    ownerKt in setOf("PartialOrd", "Ord", "PartialEq", "Eq") ||
                    ownerKt in emitter.inspector.declaredTraitsByName ||
                    emitter.hasCrateDeclaredTrait(ownerKt)
            if (isTraitOrPrimOwner && leafRaw.trimStart('_').firstOrNull()?.isLowerCase() == true) {
                val expectedParams =
                    resolveClosureArgExpectationForCall(argIdx, paramSynTy, rawCallSegs, callExpectedResultTy)?.first
                val arity = expectedParams?.keys?.maxOrNull()?.plus(1) ?: expectedParams?.size ?: 0
                if (!expectedParams.isNullOrEmpty() && arity >= 2) {
                    val ktMethod = rustMethodIdentToKotlin(leafRaw)
                    if (ktMethod in setOf("chainingLess", "chainingGreater", "partialCmp", "cmp")) {
                        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.cmp.$ktMethod")
                    }
                    val paramDecls =
                        (0 until arity).map { i ->
                            val ty = expectedParams[i]?.takeIf { !emitter.hasOutOfScopeTypeNames(it) }
                            if (ty != null) "p$i: $ty" else "p$i"
                        }
                    val forwardArgs = (1 until arity).joinToString(", ") { "p$it" }
                    return "{ ${paramDecls.joinToString(", ")} -> p0.$ktMethod($forwardArgs) }"
                }
            }
        }
        renderAddressableRawPointerArgument(paramSynTy, expectedPointerKind, unwrappedArg)?.let { return it }
        val innerArgFuncPath = (unwrappedArg as? Expr.Call)?.let { emitter.unwrapParenOrGroupExpr(it.func) as? Expr.Path }
        val innerArgPath = innerArgFuncPath?.path
        val innerArgLastSeg = innerArgPath?.segments?.toList()?.lastOrNull()
        val innerArgLeaf = innerArgLastSeg?.ident?.toString()?.removePrefix("r#")
        val isTransmuteOrDefaultCall = innerArgLeaf in setOf("transmute", "transmute_unchecked", "default")
        val isConversionMethodArg =
            unwrappedArg is Expr.MethodCall &&
                run {
                    val mName = unwrappedArg.method.toString().removePrefix("r#")
                    mName in setOf("into", "try_into") ||
                        (unwrappedArg.args.isEmpty() && emitter.hasCollidingParameterizedTraitImpls(mName))
                }
        val isTransmuteOrConversionArg = isTransmuteOrDefaultCall || isConversionMethodArg
        val primBinaryOpTarget =
            if (argIdx == 1 && rawCallSegs.size == 2 && rawCallSegs[1] in PRIMITIVE_BINARY_OP_ARG_METHODS) {
                val primOwner =
                    if (rawCallSegs[0] == "Self") {
                        selfTypeName?.simpleKotlinTypeName()
                    } else {
                        emitter.rustPrimitivePathNameToKind(rawCallSegs[0])?.let(emitter::numericKindToPureTypeName)
                    }
                primOwner?.takeIf { emitter.resolveNumericKind(it) != null }
            } else {
                null
            }
        val containerNewInnerTarget =
            if (argIdx == 0 && callExpectedResultTy != null) {
                val cleanTarget = callExpectedResultTy.removeSuffix("?").trim()
                val parsedTarget = cleanTarget.asKotlinRenderedType()
                val targetOwner = parsedTarget?.headPath?.simpleKotlinTypeName()
                val lastCallSeg = rawCallSegs.lastOrNull()
                if (lastCallSeg == "new" || lastCallSeg == "new_unchecked") {
                    val calleeOwner = if (rawCallSegs.size >= 2) rawCallSegs[rawCallSegs.size - 2] else null
                    if (lastCallSeg == "new" &&
                        calleeOwner == "Box" &&
                        "Box" !in emitter.inspector.declaredTypeNames &&
                        targetOwner != "Box"
                    ) {
                        cleanTarget
                    } else if (targetOwner == "NonZero" &&
                        (calleeOwner == null || calleeOwner == "NonZero")
                    ) {
                        parsedTarget
                            .typeArgs
                            .firstOrNull()
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() && it != "*" }
                    } else if (lastCallSeg == "new" &&
                        targetOwner in setOf("SyncUnsafeCell", "UnsafeCell", "Cell", "RefCell", "Mutex", "RwLock", "ManuallyDrop", "Box", "MaybeUninit") &&
                        (calleeOwner == null || calleeOwner == targetOwner)
                    ) {
                        parsedTarget
                            ?.typeArgs
                            ?.singleOrNull()
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() && it != "*" }
                    } else {
                        null
                    }
                } else if (rawArgs.size == 1 &&
                    lastCallSeg != null &&
                    targetOwner != null &&
                    rustTypeIdentToKotlin(lastCallSeg) == targetOwner &&
                    parsedTarget.typeArgs.size == 1 &&
                    (
                        emitter.inspector.tupleStructArityByType[targetOwner] == 1 ||
                            emitter.headerContext.externalCrateTupleStructArity[targetOwner] == 1 ||
                            emitter.scopedAbiKeysForRenderedType(targetOwner).any { k ->
                                "$k.value" in emitter.headerContext.crateStructFieldTypes &&
                                    "$k.field1" !in emitter.headerContext.crateStructFieldTypes
                            }
                    )
                ) {
                    parsedTarget.typeArgs
                        .single()
                        .trim()
                        .takeIf { it.isNotEmpty() && it != "*" }
                } else if (rawArgs.size == 1 && lastCallSeg != null) {
                    val ownerName =
                        if (lastCallSeg == "Self") {
                            selfTypeName?.headKotlinTypePath()
                        } else {
                            rustTypeIdentToKotlin(lastCallSeg)
                        }
                    if (ownerName != null && emitter.inspector.tupleStructArityByType[ownerName] == 1) {
                        emitter.inspector.structFieldSynTypesByType[ownerName]
                            ?.values
                            ?.singleOrNull()
                            ?.let { fSyn -> emitter.renderType(fSyn, selfTypeName).trim() }
                            ?.takeIf { it.isNotEmpty() && it != "*" }
                    } else {
                        null
                    }
                } else {
                    null
                }
            } else {
                null
            }
        val calleeRetSyn =
            if (paramSynTy is SynType.Path &&
                paramSynTy.qself == null &&
                paramSynTy.path.segments.len() == 1
            ) {
                emitter.resolveCalleeExprReturnSynType(expr.func, selfTypeName)
            } else {
                null
            }
        val matchesIdentityTypeParam =
            calleeRetSyn is SynType.Path &&
                calleeRetSyn.qself == null &&
                calleeRetSyn.path.segments.len() == 1 &&
                paramSynTy is SynType.Path &&
                calleeRetSyn.path.lastCleanIdent() == paramSynTy.path.lastCleanIdent()
        val identityReturnTarget =
            if (matchesIdentityTypeParam && expectedParamSimpleType == null && callExpectedResultTy != null) {
                callExpectedResultTy.removeSuffix("?").trim().takeIf { emitter.resolveNumericKind(it) != null }
            } else {
                null
            }
        val paramParseTarget =
            resolveExplicitParamParseTarget(paramSynTy, unwrappedArg, rawCallSegs, isTransmuteOrConversionArg)
                ?: emitter.resolveCallArgExpectedCollectionOrArrayType(
                    func = expr.func,
                    argIdx = argIdx,
                    totalArgs = rawArgs.size,
                    selfTypeName = selfTypeName,
                )
                ?: resolveCalleeEnumVariantTupleFieldType(calleeShape.basePath, argIdx, callExpectedResultTy)
                ?: expectedParamSimpleType?.takeIf {
                    val clean = it.removeSuffix("?").trim()
                    clean.startsWith("Pair<") ||
                        clean.startsWith("Triple<") ||
                        (
                            unwrappedArg is Expr.Range &&
                                clean.headKotlinTypePath() in setOf("Range", "RangeInclusive", "RangeFrom", "RangeTo", "RangeToInclusive", "RangeFull", "RangeBounds")
                        ) ||
                        (isTransmuteOrDefaultCall && clean in emitter.activeTypeParamNames)
                }
                ?: identityReturnTarget
                ?: resolveSimdPeerParseTarget(argIdx, rawCallSegs, isTransmuteOrConversionArg)
                ?: primBinaryOpTarget
                ?: containerNewInnerTarget
        emitter.currentExpectedParseTargetType = paramParseTarget
        val closureExpectation =
            if (unwrappedArg is Expr.Closure) {
                resolveClosureArgExpectationForCall(argIdx, paramSynTy, rawCallSegs, callExpectedResultTy)
            } else {
                null
            }
        val isImplOrTraitClosureParam =
            paramSynTy?.let(::unwrapSynType).let { it is SynType.ImplTrait || it is SynType.TraitObject }
        val prevClosureInferredParams = emitter.currentClosureInferredParamTypes
        val prevClosureExpectedParams = emitter.currentClosureExpectedParamTypes
        val prevClosureExpectedRet = emitter.currentClosureExpectedReturnType
        val renderedArg =
            try {
                if (closureExpectation != null) {
                    if (closureExpectation.first.isNotEmpty()) {
                        if (isImplOrTraitClosureParam) {
                            emitter.currentClosureExpectedParamTypes = closureExpectation.first
                        } else {
                            emitter.currentClosureInferredParamTypes = closureExpectation.first
                        }
                    }
                    if (closureExpectation.second != null) {
                        emitter.currentClosureExpectedReturnType = closureExpectation.second
                    }
                }
                // The parameter is of no number's type itself: what `2` is in `expand(My(2))`, only the inference knows. What a
                // function of another crate takes, its port says.
                val literalType =
                    if (emitter.isNumericLiteralOperand(argExpr)) {
                        emitter.inferredRenderedType(argExpr, selfTypeName) ?: expectedParamSimpleType?.removeSuffix("?")?.trim()
                    } else {
                        null
                    }
                val numKind =
                    (
                        identityReturnTarget
                            ?: literalType
                            ?: paramParseTarget.takeIf { emitter.isNumericLiteralOperand(argExpr) }
                    )?.let(emitter::resolveNumericKind)
                if (numKind != null) {
                    emitter.renderTypedNumericInitializer(argExpr, numKind, indent, selfTypeName)
                } else {
                    emitter.renderExpr(argExpr, indent, selfTypeName)
                }
            } finally {
                emitter.currentClosureInferredParamTypes = prevClosureInferredParams
                emitter.currentClosureExpectedParamTypes = prevClosureExpectedParams
                emitter.currentClosureExpectedReturnType = prevClosureExpectedRet
                emitter.currentExpectedParseTargetType = null
            }
        val requiredTrait = emitter.resolveCalleeRequiredTraitForArg(expr.func, argIdx, selfTypeName)
        val rawAdapterCoerced =
            if (requiredTrait != null) {
                if (renderedArg.trim() == "this" && emitter.currentStandaloneImplItem != null) {
                    emitter.renderInlineStandaloneTraitSelfAdapter(requiredTrait, selfTypeName)
                        ?: emitter.coerceExprViaConditionalTraitAdapterIfNeeded(argExpr, renderedArg, requiredTrait, selfTypeName)
                } else {
                    emitter.coerceExprViaConditionalTraitAdapterIfNeeded(argExpr, renderedArg, requiredTrait, selfTypeName)
                }
            } else {
                renderedArg
            }
        val iterTraitNames = setOf("ExactSizeIterator", "Iterator", "DoubleEndedIterator")
        val requiresRustIteratorArg =
            !emitter.hasCrateDeclaredTrait("Iterator") &&
                (
                    requiredTrait?.traitPath?.lastKotlinTypeName() in iterTraitNames ||
                        expectedParamSimpleType?.headKotlinTypePath()?.simpleKotlinTypeName() in iterTraitNames
                )
        val adapterCoerced =
            if (requiresRustIteratorArg &&
                !rawAdapterCoerced.endsWith(".iter()") &&
                !rawAdapterCoerced.endsWith(".iterMut()")
            ) {
                val argHead =
                    emitter
                        .inferExprRenderedType(argExpr, selfTypeName)
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.headKotlinTypePath()
                        ?.simpleKotlinTypeName()
                val needsSliceIter =
                    argHead in setOf("List", "MutableList", "ArrayList", "ArrayDeque") ||
                        argHead in PRIMITIVE_ARRAY_TYPES ||
                        rawAdapterCoerced.startsWith("listOf(") ||
                        rawAdapterCoerced.startsWith("ArrayDeque(") ||
                        rawAdapterCoerced.endsWith(".asReversed()")
                if (needsSliceIter) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.slice.iter")
                    "${emitter.atomicRecvExpr(argExpr, rawAdapterCoerced)}.iter()"
                } else {
                    rawAdapterCoerced
                }
            } else {
                rawAdapterCoerced
            }
        // A local of the function shadows a standard-library function of the same name.
        val stdlibCallSegs = if (emitter.calleeIsLocalBinding(expr.func)) emptyList() else rawCallSegs
        val effectivePtrKind =
            expectedPointerKind
                ?: if (
                    isStdlibConstPtrCallParam(stdlibCallSegs, paramSynTy, argIdx) ||
                    (
                        argIdx in 0..1 &&
                            stdlibCallSegs.size == 1 &&
                            stdlibCallSegs[0] in setOf("eq", "addr_eq") &&
                            emitter.importedSimpleNameToPkg[rustFunctionIdentToKotlin(stdlibCallSegs[0])]?.endsWith(".ptr") == true
                    )
                ) {
                    "CONST_PTR"
                } else if (
                    isStdlibMutPtrCallParam(stdlibCallSegs, paramSynTy, argIdx) ||
                    (
                        argIdx == 0 &&
                            stdlibCallSegs.size == 1 &&
                            stdlibCallSegs[0] in setOf("write", "write_unaligned", "write_volatile", "write_bytes", "replace", "drop_in_place") &&
                            emitter.importedSimpleNameToPkg[rustFunctionIdentToKotlin(stdlibCallSegs[0])]?.endsWith(".ptr") == true
                    )
                ) {
                    "MUT_PTR"
                } else {
                    val unwrappedParam = paramSynTy?.let(::unwrapSynType)
                    when {
                        unwrappedParam is SynType.Ptr ->
                            if (unwrappedParam.mutability is PointerMutability.Mut) "MUT_PTR" else "CONST_PTR"
                        else ->
                            when (paramSynTy?.let { emitter.renderType(it, selfTypeName).removeSuffix("?").trim() }) {
                                "MutPtr" -> "MUT_PTR"
                                "ConstPtr" -> "CONST_PTR"
                                else -> null
                            }
                    }
                }
        val coerced =
            if (effectivePtrKind != null) {
                emitter.coerceRenderedExprToPointerKind(argExpr, adapterCoerced, effectivePtrKind, selfTypeName)
            } else {
                adapterCoerced
            }
        val stdlibCollectionParamFallback =
            if (argIdx == 0) {
                when (rawCallSegs.lastOrNull()) {
                    "from_utf8", "from_utf8_unchecked" -> "List<UByte>"
                    "from_utf8_mut", "from_utf8_unchecked_mut" -> "MutableList<UByte>"
                    else -> null
                }
            } else {
                null
            }
        val calleeOwnerSelf =
            calleeBase
                .substringBeforeLast('.', "")
                .trim()
                .takeIf {
                    it.isNotEmpty() &&
                        it.simpleKotlinTypeName().firstOrNull()?.isUpperCase() == true &&
                        it.simpleKotlinTypeName() != "Self"
                } ?: selfTypeName
        val localFnParamFallback =
            if ('.' !in calleeBase) {
                emitter.currentTypedLocals[calleeBase]
                    ?.trim()
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.let { fnTy ->
                        val unwrapped =
                            if (fnTy.startsWith("((") && fnTy.endsWith(")")) {
                                fnTy.substring(1, fnTy.length - 1).trim()
                            } else {
                                fnTy
                            }
                        if (unwrapped.startsWith("(")) {
                            var depth = 0
                            var closeIdx = -1
                            for (i in unwrapped.indices) {
                                when (unwrapped[i]) {
                                    '(', '<' -> depth++
                                    ')', '>' -> {
                                        depth--
                                        if (depth == 0 && unwrapped[i] == ')') {
                                            closeIdx = i
                                            break
                                        }
                                    }
                                }
                            }
                            if (closeIdx > 0 && unwrapped.substring(closeIdx + 1).trimStart().startsWith("->")) {
                                val paramList = unwrapped.substring(1, closeIdx).trim()
                                if (paramList.isEmpty()) {
                                    emptyList()
                                } else {
                                    KotlinTokenWalker.splitTopLevelCommaList(paramList).map { it.trim() }
                                }
                            } else {
                                null
                            }
                        } else {
                            null
                        }
                    }?.getOrNull(argIdx)
                    ?.takeIf { it.isNotEmpty() }
                    ?: emitter.expectedRenderedType(argExpr).takeIf { paramSynTy == null && emitter.extractSingleSegmentLocalKotlinName(expr.func) == calleeBase }
            } else {
                null
            }
        val toldDerefTargetTy =
            paramSynTy?.let { emitter.renderType(it, calleeOwnerSelf).trim() }
                ?: expectedParamSimpleType
                ?: stdlibCollectionParamFallback
                ?: localFnParamFallback
        // `Aad::from(aad: A)`, where the functions of `Aad<A>` only turn an `A` into a slice, takes the slice in Kotlin.
        val inferredListTy =
            emitter.expectedRenderedType(argExpr)?.takeIf { toldDerefTargetTy != null && '<' !in toldDerefTargetTy && toldDerefTargetTy !in PRIMITIVE_ARRAY_TYPES && it.startsWith("List<") }
        val rawDerefTargetTy = inferredListTy ?: toldDerefTargetTy
        val explicitCallTypeArgs =
            (
                (emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path)
                    ?.path
                    ?.segments
                    ?.toList()
                    ?.lastOrNull()
                    ?.arguments as? PathArguments.AngleBracketed
            )?.args
                ?.toList()
                ?.filterIsInstance<GenericArgument.TypeArg>()
                .orEmpty()
        val derefTargetTy =
            if (rawDerefTargetTy != null && explicitCallTypeArgs.isNotEmpty() && paramSynTy != null) {
                val formalNames = emitter.resolveCalleeFormalTypeParamNames(expr.func, selfTypeName)
                if (formalNames.isNotEmpty() && explicitCallTypeArgs.size <= formalNames.size) {
                    val subst =
                        formalNames
                            .zip(explicitCallTypeArgs)
                            .mapNotNull { (tp, arg) ->
                                arg.type.takeUnless { it is SynType.Infer }?.let { ty ->
                                    tp to emitter.renderType(ty, selfTypeName).trim()
                                }
                            }.toMap()
                    if (subst.isNotEmpty()) {
                        substituteKotlinTypeIdent(rawDerefTargetTy, subst)
                    } else {
                        rawDerefTargetTy
                    }
                } else {
                    rawDerefTargetTy
                }
            } else {
                rawDerefTargetTy
            }
        val finalCoerced =
            if (derefTargetTy != null && effectivePtrKind == null && adapterCoerced == renderedArg) {
                emitter.coerceExprViaDerefIfNeeded(
                    argExpr,
                    coerced,
                    derefTargetTy,
                    selfTypeName,
                    requiredTrait = requiredTrait?.traitPath?.lastKotlinTypeName(),
                )
            } else {
                coerced
            }
        val argInferredTy = emitter.inferExprRenderedType(argExpr, selfTypeName)?.trim()
        val derefTargetSimple =
            derefTargetTy
                ?.removeSuffix("?")
                ?.trim()
                ?.asKotlinRenderedType()
                ?.simpleName
        val argInferredSimple =
            argInferredTy
                ?.removeSuffix("?")
                ?.trim()
                ?.asKotlinRenderedType()
                ?.simpleName
        if (derefTargetSimple == "MutRef" &&
            (argInferredSimple == "RustMutableReference" || finalCoerced.trimEnd().endsWith(".getMut()"))
        ) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ptr.MutRef")
            return "($finalCoerced).let { ref -> MutRef(ref.pointer.rawAddress, ref.layout) }"
        }
        if (emitter.isRenderedStdOsType(derefTargetTy, "OsStr") || stdEnvExpectsOsStr(rawCallSegs, argIdx)) {
            emitter.renderStringAsOsStr(argExpr, finalCoerced, argInferredTy)?.let { return it }
        }
        if (rawCallSegs.takeLast(2) == listOf("CString", "new") && emitter.isRenderedRustOwnedString(argInferredTy) &&
            !finalCoerced.endsWith(".asStr()")
        ) {
            return "${emitter.atomicRecvExpr(argExpr, finalCoerced)}.asStr()"
        }
        val expectsStringFromBuilder =
            derefTargetTy in setOf("String", "CharSequence", "List<UByte>") ||
                rawCallSegs.takeLast(2) == listOf("CString", "new") ||
                rawCallSegs.takeLast(2) == listOf("CString", "from_vec_unchecked")
        if (argInferredTy == "StringBuilder" && expectsStringFromBuilder && !finalCoerced.endsWith(".toString()")) {
            return "$finalCoerced.toString()"
        }
        if (finalCoerced.endsWith(".iterator()") &&
            !emitter.hasCrateDeclaredTrait("Iterator") &&
            (
                derefTargetTy?.startsWith("Iterable<") == true ||
                    requiredTrait?.traitPath?.lastKotlinTypeName() == "Iterator"
            )
        ) {
            val baseIterExpr = finalCoerced.removeSuffix(".iterator()")
            val srcIntoIter =
                (emitter.unwrapParenOrGroupExpr(argExpr) as? Expr.MethodCall)?.takeIf {
                    it.args.isEmpty() && it.method.cleanIdent() == "into_iter"
                }
            if (srcIntoIter != null && baseIterExpr in emitter.currentIterableLocals) {
                return baseIterExpr
            }
        }
        if (derefTargetTy?.startsWith("MutableList<") == true &&
            !finalCoerced.endsWith(".toMutableList()") &&
            !finalCoerced.startsWith("mutableListOf(") &&
            !finalCoerced.startsWith("MutableList(") &&
            (
                finalCoerced.trim() in emitter.currentAddressableLocals ||
                    (argInferredTy?.startsWith("List<") == true && !emitter.isLentForWriting(argExpr, paramSynTy))
            )
        ) {
            return "${emitter.atomicRecvExpr(argExpr, finalCoerced)}.toMutableList()"
        }
        val expectsFnFromCalleeBound =
            paramSynTy != null &&
                run {
                    val paramIdent = singleUnqualifiedPathIdent(unwrapSynType(paramSynTy))?.let(::rustTypeIdentToKotlin)
                    if (paramIdent == null) {
                        false
                    } else {
                        val rawFnName = rawCallSegs.lastOrNull()
                        val targetFn =
                            rawFnName?.let { fnName ->
                                emitter.sameFileUniqueTopFn(fnName)
                                    ?: CrateFnAstRegistry.lookupTopFn(emitter.headerContext.crateFnAstRegistryKey, fnName)
                            }
                        targetFn != null &&
                            paramIdent in
                            emitter.extractFnTraitSubstitutions(
                                targetFn.sig.generics.params
                                    .toList(),
                                targetFn.sig.generics.whereClause,
                                null,
                            )
                    }
                }
        val effectiveArgTy =
            (
                finalCoerced
                    .takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c == '_' } }
                    ?.let { emitter.currentTypedLocals[it] }
                    ?: argInferredTy
            )?.trim()
        if (((derefTargetTy != null && "->" in derefTargetTy) || expectsFnFromCalleeBound) &&
            effectiveArgTy != null &&
            "->" !in effectiveArgTy
        ) {
            val argHead = effectiveArgTy.headKotlinTypePath().simpleKotlinTypeName()
            val hasCallMut =
                argHead.isNotEmpty() &&
                    (
                        "callMut" in emitter.inspector.instanceMethodsByType[argHead].orEmpty() ||
                            "$argHead.callMut" in emitter.headerContext.crateCompanionExtensionSubpackages ||
                            "$argHead.callMut" in emitter.headerContext.crateInstanceMethodKeys
                    )
            if (hasCallMut) {
                emitter.registerCompanionExtensionImportIfNeeded("$argHead.callMut")
                val atom = emitter.atomicRecvExpr(argExpr, finalCoerced)
                return "{ fnArg0 -> $atom.callMut(fnArg0) }"
            }
        }
        return emitter.coerceUByteArrayArgToCollection(argExpr, finalCoerced, effectiveArgTy, derefTargetTy, paramSynTy)
    }

    private fun stdEnvExpectsOsStr(rawPath: List<String>, argIdx: Int): Boolean {
        if (argIdx > 1 || rawPath.isEmpty()) return false
        val (sourceName, target) =
            if (rawPath.size == 1) {
                val name = rawPath.single()
                if (emitter.isDeclaredTopLevelFnKotlinName(rustFunctionIdentToKotlin(name))) return false
                val imported = emitter.scopeBuilder.resolveModuleBinding(name)?.importedPath ?: return false
                imported.substringAfterLast('.') to imported
            } else {
                val name = rustFunctionIdentToKotlin(rawPath.last())
                if (name !in STD_ENV_OS_STR_PARAMETERS) return false
                name to emitter.resolveKotlinImportPath(rawPath)
            }
        val arity = STD_ENV_OS_STR_PARAMETERS[sourceName] ?: return false
        val stdPackage = CoreIntrinsicLowering.resolveStdNamespace(emitter.headerContext)
        return argIdx < arity && target == "$stdPackage.env.$sourceName"
    }

    private fun renderAddressableRawPointerArgument(
        paramSynTy: SynType?,
        expectedPointerKind: String?,
        arg: Expr,
    ): String? {
        val wantsMut =
            when {
                paramSynTy is SynType.Ptr -> paramSynTy.mutability is PointerMutability.Mut
                expectedPointerKind == "MUT_PTR" -> true
                expectedPointerKind == "CONST_PTR" -> false
                else -> return null
            }
        val reference = arg as? Expr.Reference ?: return null
        if (wantsMut && reference.mutability == null) return null
        val local = emitter.extractSingleSegmentLocalKotlinName(reference.expr) ?: return null
        val storage = emitter.currentAddressableLocals[local] ?: return null
        return when {
            wantsMut -> {
                emitter.recordMemberResolvedCoreExt("asMutPtr")
                "$storage.asMutPtr()"
            }
            local in emitter.currentAddressableArrayElementTypes -> {
                emitter.recordMemberResolvedCoreExt("asPtr")
                "$storage.asPtr()"
            }
            else -> "$storage.asConstPtr()"
        }
    }

    private fun resolveExplicitParamParseTarget(
        paramSynTy: SynType?,
        unwrappedArg: Expr,
        rawCallSegs: List<String>,
        isTransmuteOrConversionArg: Boolean,
    ): String? {
        if (paramSynTy == null) return null
        val fullRenderedParamTy = emitter.renderType(paramSynTy, selfTypeName).trim()
        if (containsTaggedCoreOptionType(fullRenderedParamTy)) {
            return fullRenderedParamTy
        }
        val renderedParamTy = fullRenderedParamTy.removeSuffix("?").trim()
        val castTy = (unwrappedArg as? Expr.Cast)?.ty
        val isInferCastArg = castTy is SynType.Infer || (castTy is SynType.Ptr && castTy.elem is SynType.Infer)
        val isCalleeGenericPlaceholder =
            rawCallSegs.lastOrNull() in HOMOGENEOUS_BINARY_SIMD_INTRINSICS ||
                (
                    renderedParamTy.length == 1 &&
                        renderedParamTy[0] in 'A'..'Z' &&
                        renderedParamTy !in emitter.inspector.declaredTypeNames &&
                        renderedParamTy !in emitter.importedSimpleNameToPkg
                )
        val isConcreteConvTarget =
            isTransmuteOrConversionArg &&
                isConcreteNonErasedTargetType(renderedParamTy) &&
                !isCalleeGenericPlaceholder
        val eligible =
            renderedParamTy.startsWith("List<") ||
                renderedParamTy.startsWith("MutableList<") ||
                renderedParamTy.startsWith("Pair<") ||
                renderedParamTy.startsWith("kotlin.Pair<") ||
                renderedParamTy.startsWith("Triple<") ||
                renderedParamTy.startsWith("kotlin.Triple<") ||
                renderedParamTy in PRIMITIVE_ARRAY_TYPES ||
                renderedParamTy.startsWith("Range<") ||
                renderedParamTy.startsWith("RangeInclusive<") ||
                (renderedParamTy != "Unit" && isInferCastArg) ||
                isConcreteConvTarget
        return if (eligible) renderedParamTy else null
    }

    private fun resolveSimdPeerParseTarget(
        argIdx: Int,
        rawCallSegs: List<String>,
        isTransmuteOrConversionArg: Boolean,
    ): String? {
        if (!isTransmuteOrConversionArg || rawArgs.size != 2 || rawCallSegs.lastOrNull() !in HOMOGENEOUS_BINARY_SIMD_INTRINSICS) {
            return null
        }
        val rawPeer = emitter.inferExprRenderedType(rawArgs[1 - argIdx], selfTypeName) ?: return null
        val peerTy = rawPeer.removeSuffix("?").trim()
        return peerTy.takeIf(::isConcreteNonErasedTargetType)
    }

    private fun isConcreteNonErasedTargetType(ty: String): Boolean =
        ty.isNotEmpty() &&
            ty != "Unit" &&
            ty != "Any" &&
            ty != "Any?" &&
            '*' !in ty &&
            ty !in emitter.activeTypeParamNames

    private fun tryRenderSelfOrUfcsTraitCall(plainCalleeBase: String, renderedArgList: List<String>): String? {
        val qselfPath = (emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path)?.takeIf { it.qself != null }
        if (qselfPath != null && renderedArgList.size == 2) {
            val segs = qselfPath.path.segments.toList()
            val pos = qselfPath.qself!!.position
            val traitIdent = if (pos > 0) segs.getOrNull(pos - 1)?.cleanIdent() else null
            val methodIdent = segs.lastOrNull()?.cleanIdent()
            if (traitIdent == "RangeBounds" && methodIdent == "contains") {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ops.range.Bound")
                emitter.registerCoreMemberImport("mem", "kmCompareValues")
                val recvAtom = if (emitter.isAtomicPostfixReceiver(rawArgs[0], renderedArgList[0])) renderedArgList[0] else "(${renderedArgList[0]})"
                val itemArg = renderedArgList[1]
                return "(when (val startBound0 = $recvAtom.startBound()) { " +
                    "is Bound.Included<*> -> kmCompareValues(startBound0.value, $itemArg) <= 0; " +
                    "is Bound.Excluded<*> -> kmCompareValues(startBound0.value, $itemArg) < 0; " +
                    "is Bound.Unbounded<*> -> true }) && " +
                    "(when (val endBound0 = $recvAtom.endBound()) { " +
                    "is Bound.Included<*> -> kmCompareValues($itemArg, endBound0.value) <= 0; " +
                    "is Bound.Excluded<*> -> kmCompareValues($itemArg, endBound0.value) < 0; " +
                    "is Bound.Unbounded<*> -> true })"
            }
        }
        if (qselfPath != null && qselfPath.qself!!.position == 0 && calleeShape.memberName == "tryFrom" && renderedArgList.size == 1) {
            val activeSelf = emitter.currentStandaloneImplSelfSynType
            if (activeSelf != null && unwrapSynType(activeSelf) is SynType.Array) {
                val qTy = qselfPath.qself!!.ty
                val isSelfTarget = singleUnqualifiedPathIdent(unwrapSynType(qTy)) == "Self"
                val isSharedRefSelfTarget =
                    (qTy as? SynType.Reference)?.let { ref ->
                        ref.mutability == null && singleUnqualifiedPathIdent(unwrapSynType(ref.elem)) == "Self"
                    } == true
                if (isSelfTarget || isSharedRefSelfTarget) {
                    val isSharedArgRef =
                        (emitter.unwrapParenOrGroupExpr(rawArgs[0]) as? Expr.Reference)?.mutability == null
                    val matchImpl =
                        sameFileNestedItems(emitter.file.items)
                            .filterIsInstance<Item.Impl>()
                            .firstOrNull { imp ->
                                val tPath = imp.traitPath?.path ?: return@firstOrNull false
                                if (itemHasDocOnlyCfg(imp) || tPath.lastKotlinTypeName() != "TryFrom") return@firstOrNull false
                                val selfMatches =
                                    if (isSharedRefSelfTarget) {
                                        val sRef = imp.selfType as? SynType.Reference
                                        sRef != null && sRef.mutability == null && unwrapSynType(sRef.elem) is SynType.Array
                                    } else {
                                        unwrapSynType(imp.selfType) is SynType.Array
                                    }
                                if (!selfMatches) return@firstOrNull false
                                val fn =
                                    imp.items
                                        .filterIsInstance<ImplItem.Fn>()
                                        .firstOrNull { !implItemHasDocOnlyCfg(it) && !it.sig.hasSelfReceiver() && it.sig.cleanFnName() == "try_from" }
                                        ?: return@firstOrNull false
                                val param0Ref = fn.sig.typedParamSynTypeAt(0) as? SynType.Reference ?: return@firstOrNull false
                                unwrapSynType(param0Ref.elem) is SynType.Slice &&
                                    (if (isSharedRefSelfTarget || isSharedArgRef) param0Ref.mutability == null else param0Ref.mutability != null)
                            }
                    if (matchImpl != null) {
                        val baseTargetFn =
                            emitter.disambiguateReceiverlessTraitImplFnName(
                                matchImpl.traitPath!!.path,
                                "tryFrom",
                                matchImpl.selfType,
                            )
                        val collidesWithEarlierImpl =
                            isSharedRefSelfTarget &&
                                sameFileNestedItems(emitter.file.items)
                                    .filterIsInstance<Item.Impl>()
                                    .takeWhile { it !== matchImpl }
                                    .any { prev ->
                                        val pPath = prev.traitPath?.path ?: return@any false
                                        if (itemHasDocOnlyCfg(prev) || pPath.lastKotlinTypeName() != "TryFrom") return@any false
                                        val prevFn =
                                            prev.items
                                                .filterIsInstance<ImplItem.Fn>()
                                                .firstOrNull { !implItemHasDocOnlyCfg(it) && !it.sig.hasSelfReceiver() && it.sig.cleanFnName() == "try_from" }
                                                ?: return@any false
                                        val prevParamRef = prevFn.sig.typedParamSynTypeAt(0) as? SynType.Reference ?: return@any false
                                        unwrapSynType(prevParamRef.elem) is SynType.Slice &&
                                            prevParamRef.mutability == null &&
                                            emitter.disambiguateReceiverlessTraitImplFnName(pPath, "tryFrom", prev.selfType) == baseTargetFn
                                    }
                        val targetFn =
                            if (collidesWithEarlierImpl) {
                                emitter.disambiguateTraitArgCollisionFnName(baseTargetFn, matchImpl.traitPath!!.path)
                            } else {
                                baseTargetFn
                            }
                        val constFwd =
                            matchImpl.generics.params
                                .toList()
                                .filterIsInstance<GenericParam.ConstParam>()
                                .mapNotNull { cp ->
                                    val ktConst = rustFieldIdentToKotlin(cp.ident.cleanIdent())
                                    ktConst.takeIf { cp.ident.cleanIdent() in emitter.activeConstParamNames || ktConst in emitter.activeConstParamNames }
                                }
                        val arg0Rendered =
                            if (isSelfTarget && isSharedArgRef) {
                                val arg0Ty = emitter.inferExprRenderedType(rawArgs[0], selfTypeName)?.removeSuffix("?")?.trim()
                                val mutElem = arg0Ty?.asKotlinRenderedType()?.singleArgOf("MutableList")
                                if (mutElem != null) "(${renderedArgList[0]} as List<$mutElem>)" else renderedArgList[0]
                            } else {
                                renderedArgList[0]
                            }
                        val allArgs = (listOf(arg0Rendered) + constFwd).joinToString(", ")
                        return "$targetFn($allArgs)"
                    }
                }
            }
        }
        if (qselfPath != null && renderedArgList.isNotEmpty()) {
            val segs = qselfPath.path.segments.toList()
            val pos = qselfPath.qself!!.position
            val methodBase = calleeShape.memberName
            val methodPart = methodBase + calleeShape.typeArgsSuffix
            if (pos > 0 && pos < segs.size) {
                val rawQselfMethod = segs.last().cleanIdent()
                val unwrappedQselfTy = unwrapSynType(qselfPath.qself!!.ty)
                val qselfTp =
                    if (unwrappedQselfTy is SynType.Infer) {
                        rawArgs.firstOrNull()?.let { inferPointeeNormalizedType(it)?.headKotlinTypePath()?.simpleKotlinTypeName() }
                            ?: emitter.currentTypeParamWitnessCalls.keys
                                .singleOrNull { it.second == rawQselfMethod }
                                ?.first
                    } else {
                        singleUnqualifiedPathIdent(unwrappedQselfTy)?.let(::rustTypeIdentToKotlin)
                    }
                val witnessFn = qselfTp?.let { emitter.currentTypeParamWitnessCalls[it to rawQselfMethod] }
                if (witnessFn != null) {
                    return "$witnessFn(${renderedArgList.joinToString(", ")})"
                }
                val qTraitKt = rustTypeIdentToKotlin(segs[pos - 1].ident.toString())
                if (traitDeclHasReceiverMethodTransitive(qTraitKt, methodBase, renderedArgList.size)) {
                    val recvAtom = if (emitter.isAtomicPostfixReceiver(rawArgs[0], renderedArgList[0])) renderedArgList[0] else "(${renderedArgList[0]})"
                    val rest = renderedArgList.drop(1).joinToString(", ")
                    return "$recvAtom.$methodPart($rest)"
                }
                if (qTraitKt == "Hash" && "Hash" !in emitter.inspector.declaredTypeNames && methodBase == "hash" && renderedArgList.size == 2) {
                    val recvAtom = if (emitter.isAtomicPostfixReceiver(rawArgs[0], renderedArgList[0])) renderedArgList[0] else "(${renderedArgList[0]})"
                    val recvOwnerSimple = inferPointeeNormalizedType(rawArgs[0])?.simpleKotlinTypeName()
                    if (recvOwnerSimple != null &&
                        (
                            "hashHash" in emitter.inspector.instanceMethodsByType[recvOwnerSimple].orEmpty() ||
                                "$recvOwnerSimple.hashHash" in emitter.headerContext.crateInstanceMethodKeys ||
                                "$recvOwnerSimple.hashHash" in emitter.headerContext.crateCompanionExtensionSubpackages
                        )
                    ) {
                        emitter.registerCompanionExtensionImportIfNeeded("$recvOwnerSimple.hashHash")
                        return "$recvAtom.hashHash(${renderedArgList[1]})"
                    }
                    val recvClean = emitter.inferExprRenderedType(rawArgs[0], selfTypeName)?.removeSuffix("?")?.trim()
                    if (recvOwnerSimple == "List" &&
                        recvClean != "List<Any?>" &&
                        (
                            "List.hashFromTSlice" in emitter.headerContext.crateCompanionExtensionSubpackages ||
                                "hashFromTSlice" in emitter.headerContext.crateSymbolSubpackages
                        )
                    ) {
                        if ("List.hashFromTSlice" in emitter.headerContext.crateCompanionExtensionSubpackages) {
                            emitter.registerCompanionExtensionImportIfNeeded("List.hashFromTSlice")
                        } else {
                            emitter.resolveCrateSubpackageTargetPkg("hashFromTSlice")?.let { sub ->
                                emitter.registerCrateSubpackageSymbolImport("hashFromTSlice", sub)
                            }
                        }
                        return "$recvAtom.hashFromTSlice(${renderedArgList[1]})"
                    }
                    if (emitter.inferExprNumericKind(rawArgs[0], selfTypeName) != null ||
                        recvClean?.let(emitter::resolveNumericKind) != null ||
                        recvClean in setOf("Boolean", "Char", "String", "Unit", "ConstPtr", "MutPtr", "U128", "I128")
                    ) {
                        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.hash.hash")
                    } else if (recvOwnerSimple != null) {
                        emitter.registerCompanionExtensionImportIfNeeded("$recvOwnerSimple.hash")
                    }
                    return "$recvAtom.hash(${renderedArgList[1]})"
                }
            }
        }
        if (renderedArgList.size == 1 && renderedArgList[0] == "this" && '.' in callee) {
            val ownerPart = callee.substringBeforeLast('.')
            val methodPart = callee.substringAfterLast('.')
            if (ownerPart in emitter.inspector.attachableTypeNames &&
                methodPart in emitter.inspector.instanceMethodsByType[ownerPart].orEmpty()
            ) {
                return "this.$methodPart()"
            }
        }
        if (renderedArgList.isEmpty()) return null
        val rawTwoSegTpOwner =
            if ('.' !in plainCalleeBase) {
                plainFuncPath
                    ?.takeIf { it.qself == null && it.path.segments.size == 2 }
                    ?.path
                    ?.segments
                    ?.toList()
                    ?.firstOrNull()
                    ?.cleanIdent()
                    ?.let(::rustTypeIdentToKotlin)
                    ?.takeIf { it in emitter.activeTypeParamNames }
            } else {
                null
            }
        if ('.' !in plainCalleeBase && rawTwoSegTpOwner == null) return null
        val ownerSimple = rawTwoSegTpOwner ?: plainCalleeBase.substringBeforeLast('.').substringAfterLast('.').trim()
        val methodPart = if (rawTwoSegTpOwner != null) calleeShape.basePath + calleeShape.typeArgsSuffix else calleeShape.memberName + calleeShape.typeArgsSuffix
        val methodBase = if (rawTwoSegTpOwner != null) calleeShape.basePath else calleeShape.memberName
        val traitDecl = emitter.lookupDeclaredTraitAst(ownerSimple)
        val isUfcsTraitReceiverCall =
            when {
                traitDecl != null -> traitDeclHasReceiverMethod(traitDecl, methodBase, renderedArgList.size)
                ownerSimple in emitter.activeTypeParamNames -> {
                    val boundTraits = emitter.currentTypeParamTraitBounds[ownerSimple].orEmpty()
                    val traitHasReceiverMethod =
                        boundTraits.any { tName ->
                            traitDeclHasReceiverMethodTransitive(tName, methodBase, renderedArgList.size)
                        }
                    (traitHasReceiverMethod || methodBase in KNOWN_STD_UFCS_RECEIVER_METHODS) &&
                        emitter.currentTypeParamWitnessCalls.none {
                            it.key.first == ownerSimple && rustFunctionIdentToKotlin(it.key.second) == methodBase
                        }
                }
                else -> {
                    val arg0Ty = inferPointeeNormalizedType(rawArgs[0])
                    // `Display::fmt(x, f)` against the transliterated `core::fmt::Formatter` dispatches on `x`.
                    val isCoreFormatterTraitFmt =
                        methodBase == "fmt" &&
                            ownerSimple in FMT_TRAIT_NAMES &&
                            rawArgs.size == 2 &&
                            emitter.isCoreFormatterExpr(rawArgs[1], selfTypeName)
                    isCoreFormatterTraitFmt ||
                        (
                            arg0Ty != null &&
                                ownerSimple in emitter.currentTypeParamTraitBounds[arg0Ty].orEmpty() &&
                                emitter.currentTypeParamWitnessCalls.none {
                                    it.key.first == arg0Ty && rustFunctionIdentToKotlin(it.key.second) == methodBase
                                }
                        )
                }
            }
        if (ownerSimple == "PartialEq" && "PartialEq" !in emitter.inspector.declaredTypeNames && renderedArgList.size == 2) {
            when (methodBase) {
                "eq" -> return "(${renderedArgList[0]} == ${renderedArgList[1]})"
                "ne" -> return "(${renderedArgList[0]} != ${renderedArgList[1]})"
            }
        }
        if (ownerSimple == "Hash" &&
            "Hash" !in emitter.inspector.declaredTypeNames &&
            methodBase == "hash" &&
            renderedArgList.size == 2
        ) {
            val recvAtom =
                if (emitter.isAtomicPostfixReceiver(rawArgs[0], renderedArgList[0])) {
                    renderedArgList[0]
                } else {
                    "(${renderedArgList[0]})"
                }
            val hasherState = emitter.currentHasherStateParam
            if (hasherState != null && renderedArgList[1] == hasherState) {
                return "$hasherState = 31 * $hasherState + $recvAtom.hashCode()"
            }
            val recvClean = inferPointeeNormalizedType(rawArgs[0])
            val recvOwnerSimple = recvClean?.simpleKotlinTypeName()
            if (recvOwnerSimple != null &&
                (
                    "hashHash" in emitter.inspector.instanceMethodsByType[recvOwnerSimple].orEmpty() ||
                        "$recvOwnerSimple.hashHash" in emitter.headerContext.crateInstanceMethodKeys ||
                        "$recvOwnerSimple.hashHash" in emitter.headerContext.crateCompanionExtensionSubpackages
                )
            ) {
                emitter.registerCompanionExtensionImportIfNeeded("$recvOwnerSimple.hashHash")
                return "$recvAtom.hashHash(${renderedArgList[1]})"
            }
            if (recvOwnerSimple == "List" &&
                recvClean != "List<Any?>" &&
                (
                    "List.hashFromTSlice" in emitter.headerContext.crateCompanionExtensionSubpackages ||
                        "hashFromTSlice" in emitter.headerContext.crateSymbolSubpackages
                )
            ) {
                if ("List.hashFromTSlice" in emitter.headerContext.crateCompanionExtensionSubpackages) {
                    emitter.registerCompanionExtensionImportIfNeeded("List.hashFromTSlice")
                } else {
                    emitter.resolveCrateSubpackageTargetPkg("hashFromTSlice")?.let { sub ->
                        emitter.registerCrateSubpackageSymbolImport("hashFromTSlice", sub)
                    }
                }
                return "$recvAtom.hashFromTSlice(${renderedArgList[1]})"
            }
            if (emitter.inferExprNumericKind(rawArgs[0], selfTypeName) != null ||
                recvClean?.let(emitter::resolveNumericKind) != null ||
                recvClean in setOf("Boolean", "Char", "String", "Unit", "ConstPtr", "MutPtr", "U128", "I128")
            ) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.hash.hash")
            } else if (recvOwnerSimple != null) {
                emitter.registerCompanionExtensionImportIfNeeded("$recvOwnerSimple.hash")
            }
            return "$recvAtom.hash(${renderedArgList[1]})"
        }
        if (ownerSimple == "IntoIterator" &&
            methodBase == "intoIter" &&
            renderedArgList.size == 1 &&
            "IntoIterator" !in emitter.inspector.declaredTypeNames &&
            !emitter.hasCrateDeclaredTrait("IntoIterator")
        ) {
            return "ArrayDeque(${renderedArgList[0]})"
        }
        if ((
                ownerSimple in setOf("PartialOrd", "Ord") ||
                    (
                        ownerSimple in COMPARED_BY_KOTLIN && methodBase in setOf("cmp", "partialCmp", "lt", "le", "gt", "ge")
                    ) ||
                    (
                        ownerSimple in emitter.activeTypeParamNames &&
                            methodBase in setOf("cmp", "partialCmp", "lt", "le", "gt", "ge") &&
                            "Ord" !in emitter.inspector.declaredTypeNames &&
                            !emitter.hasCrateDeclaredTrait("Ord")
                    )
            ) &&
            renderedArgList.size == 2
        ) {
            if (ownerSimple == "Ord" && (methodBase == "max" || methodBase == "min") && !emitter.headerContext.rawAbiMode) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.kmCompareValues")
                val op = if (methodBase == "max") ">=" else "<="
                val a0 = renderedArgList[0]
                val a1 = renderedArgList[1]
                return "(if (kmCompareValues($a0, $a1) $op 0) $a0 else $a1)"
            }
            val loweredCmp =
                emitter.tryRenderUnconstrainedCmpLowering(
                    rawMethod = methodBase,
                    cleanRecvTy = inferPointeeNormalizedType(rawArgs[0]),
                    recvRendered = renderedArgList[0],
                    argRendered = renderedArgList[1],
                    allowWhenRecvUninferred = true,
                    indent = indent,
                )
            if (loweredCmp != null) return loweredCmp
        }
        if (isUfcsTraitReceiverCall) {
            val unwrappedRefArg0 = (emitter.unwrapParenOrGroupExpr(rawArgs[0]) as? Expr.Reference)?.expr ?: rawArgs[0]
            val unwrappedDerefArg0 = emitter.unwrapParenOrGroupExpr(unwrappedRefArg0)
            val rawRecvTy = inferPointeeNormalizedType(rawArgs[0])
            val derefRecvTarget =
                if (unwrappedDerefArg0 is Expr.Unary &&
                    unwrappedDerefArg0.op is UnOp.Deref &&
                    !renderedArgList[0].endsWith(".deref()") &&
                    rawRecvTy != null
                ) {
                    val innerDerefTy = emitter.inferExprRenderedType(unwrappedDerefArg0.expr, selfTypeName)?.removeSuffix("?")?.trim()
                    innerDerefTy?.let { emitter.resolveDirectDerefTarget(it) }?.removeSuffix("?")?.trim()
                } else {
                    null
                }
            val needsUfcsDeref =
                derefRecvTarget != null &&
                    rawRecvTy != null &&
                    methodBase !in emitter.inspector.instanceMethodsByType[rawRecvTy.simpleKotlinTypeName()].orEmpty()
            val effectiveRecvRendered =
                if (needsUfcsDeref) {
                    if (emitter.isAtomicPostfixReceiver(rawArgs[0], renderedArgList[0])) {
                        "${renderedArgList[0]}.deref()"
                    } else {
                        "(${renderedArgList[0]}).deref()"
                    }
                } else if (renderedArgList[0].trim() == "this" &&
                    emitter.inTraitDefaultMethodBody &&
                    emitter.currentTraitSelfTypeParam != null &&
                    ownerSimple !=
                    emitter.currentEnclosingTraitDecl
                        ?.ident
                        ?.cleanIdent()
                        ?.let(::rustTypeIdentToKotlin)
                ) {
                    emitter.currentTraitDefaultMethodNeedsUncheckedCastSuppress = true
                    "(this as ${emitter.currentTraitSelfTypeParam})"
                } else {
                    renderedArgList[0]
                }
            val recvAtom =
                if (needsUfcsDeref ||
                    (effectiveRecvRendered.startsWith("(") && effectiveRecvRendered.endsWith(")")) ||
                    emitter.isAtomicPostfixReceiver(rawArgs[0], effectiveRecvRendered)
                ) {
                    effectiveRecvRendered
                } else {
                    "($effectiveRecvRendered)"
                }
            val effectiveRecvTyForUfcs = if (needsUfcsDeref) derefRecvTarget else rawRecvTy
            val recvOwnerSimple = effectiveRecvTyForUfcs?.simpleKotlinTypeName()
            if (renderedArgList.size == 1 && calleeShape.typeArgsSuffix.isEmpty() && methodBase.isNotEmpty()) {
                val rawUfcsMethod =
                    plainFuncPath?.path?.lastCleanIdent()
                        ?: methodBase
                emitter
                    .tryRenderNullableWrapperTraitAdapterCall(
                        effectiveRecvTy = effectiveRecvTyForUfcs,
                        recvAtom = recvAtom,
                        rawMethod = rawUfcsMethod,
                        method = methodBase,
                    )?.let { return it }
            }
            if (recvOwnerSimple != null && methodBase.isNotEmpty()) {
                emitter.registerCompanionExtensionImportIfNeeded("$recvOwnerSimple.$methodBase")
            }
            val ownerPkg =
                emitter.importedSimpleNameToPkg[ownerSimple]
                    ?: emitter.scopeBuilder
                        .resolveModuleBinding(ownerSimple)
                        ?.takeIf { !it.isModuleImport }
                        ?.importedPath
                        ?.substringBeforeLast('.', missingDelimiterValue = "")
                        ?.takeIf { it.isNotEmpty() }
                    ?: emitter.resolveCrateSubpackageTargetPkg(ownerSimple)
                    ?: emitter.headerContext.externalCrateSymbolPackages.values
                        .firstNotNullOfOrNull { symMap -> symMap[ownerSimple]?.singleOrNull() }
                    ?: emitter.headerContext.crateStandaloneTraitImplSubpackages.entries
                        .firstOrNull { (k, _) -> k.first == ownerSimple }
                        ?.value
                        ?.let { sub ->
                            val ns = emitter.currentNamespacePrefix()
                            if (ns == null || sub.isEmpty()) ns else "$ns.$sub"
                        }
            val hasStandaloneExtensionImpl =
                emitter.headerContext.crateStandaloneTraitImplSubpackages.keys
                    .any { it.first == ownerSimple }
            val isUnconstrainedBlanketTraitUfcs =
                recvOwnerSimple in emitter.activeTypeParamNames &&
                    recvOwnerSimple !in emitter.currentTraitAssocParamNames &&
                    ownerSimple !in emitter.currentTypeParamTraitBounds[recvOwnerSimple].orEmpty()
            val isCrossNominalTrait =
                emitter.hasCrateDeclaredTrait(ownerSimple) && !emitter.isNonNominalOnlyTrait(ownerSimple)
            val ownerPkgIsExternalWithoutTopLevelMethod =
                ownerPkg != null &&
                    emitter.headerContext.crateNamespaces.entries.any { (crateKey, ns) ->
                        val cleanNs = ns.trim().removeSuffix(".")
                        cleanNs.isNotEmpty() &&
                            (ownerPkg == cleanNs || ownerPkg.startsWith("$cleanNs.")) &&
                            emitter.headerContext.externalCrateSymbolPackages[crateKey]?.let { symMap ->
                                ownerPkg !in symMap[methodBase].orEmpty()
                            } == true
                    }
            if (ownerPkg != null &&
                ownerPkg != emitter.headerContext.packageName &&
                methodBase.isNotEmpty() &&
                !ownerPkgIsExternalWithoutTopLevelMethod &&
                (!isCrossNominalTrait || isUnconstrainedBlanketTraitUfcs) &&
                (
                    recvOwnerSimple == null ||
                        hasStandaloneExtensionImpl ||
                        isUnconstrainedBlanketTraitUfcs
                )
            ) {
                val fullMethodImport = "$ownerPkg.$methodBase"
                CoreIntrinsicLowering.registerCoreImport(emitter, fullMethodImport)
                if (isUnconstrainedBlanketTraitUfcs) {
                    emitter.overloadableExtensionImports += "import $fullMethodImport"
                }
            }
            val rawMethodName =
                plainFuncPath
                    ?.path
                    ?.segments
                    ?.last()
                    ?.cleanIdent() ?: methodBase
            val explicitMethodSynTypeArgs =
                (
                    plainFuncPath
                        ?.path
                        ?.segments
                        ?.last()
                        ?.arguments as? PathArguments.AngleBracketed
                )?.args
                    ?.toList()
                    ?.filterIsInstance<GenericArgument.TypeArg>()
                    ?.map { it.type }
                    .orEmpty()
            val sameFileTraitImplsForRecv =
                if (recvOwnerSimple != null) {
                    emitter.file.items.filterIsInstance<Item.Impl>().filter { impl ->
                        !itemHasDocOnlyCfg(impl) &&
                            (
                                ownerSimple in emitter.inspector.declaredTraitsByName ||
                                    impl.traitPath?.path?.lastKotlinTypeName() == ownerSimple
                            ) &&
                            emitter.renderImplSelfTypeForInspection(impl).headKotlinTypePath().simpleKotlinTypeName() == recvOwnerSimple &&
                            impl.items.any { m -> m is ImplItem.Fn && !implItemHasDocOnlyCfg(m) && m.sig.cleanFnName() == rawMethodName }
                    }
                } else {
                    emptyList()
                }
            val matchingSpecTraitImpl =
                sameFileTraitImplsForRecv.firstOrNull { impl ->
                    impl.traitPath?.path?.lastKotlinTypeName() == ownerSimple
                }
            val specImplIndex = if (matchingSpecTraitImpl != null) sameFileTraitImplsForRecv.indexOf(matchingSpecTraitImpl) else -1
            val isSameFileArrayTraitImpl =
                matchingSpecTraitImpl != null &&
                    unwrapSynType(matchingSpecTraitImpl.selfType) is SynType.Array
            val disambiguatedSpecMethod =
                if (matchingSpecTraitImpl != null && (specImplIndex > 0 || isSameFileArrayTraitImpl)) {
                    val renamed =
                        emitter.disambiguateReceiverTraitImplFnName(
                            traitPath = matchingSpecTraitImpl.traitPath!!.path,
                            fnName = methodBase,
                            selfSynType = matchingSpecTraitImpl.selfType,
                            selfTypeName = selfTypeName,
                        )
                    renamed.takeIf { it != methodBase }
                } else {
                    null
                }
            val specTraitFnTarget =
                if (disambiguatedSpecMethod != null && matchingSpecTraitImpl != null) {
                    val fnItem =
                        matchingSpecTraitImpl.items.firstOrNull { m ->
                            m is ImplItem.Fn && !implItemHasDocOnlyCfg(m) && m.sig.cleanFnName() == rawMethodName
                        } as? ImplItem.Fn
                    fnItem?.let { Triple(it.sig, it.block, matchingSpecTraitImpl.generics) }
                } else {
                    null
                }
            val methodWitnessTarget =
                specTraitFnTarget
                    ?: if (ownerSimple in emitter.activeTypeParamNames) {
                        emitter.currentTypeParamTraitBounds[ownerSimple].orEmpty().firstNotNullOfOrNull { tr ->
                            emitter.crossFileTraitMethodWitnessTarget(tr, rawMethodName)
                        }
                    } else {
                        recvOwnerSimple?.let { emitter.sameFileUniqueMethodWitnessTarget(it, rawMethodName) }
                            ?: emitter.sameFileUniqueMethodWitnessTarget(ownerSimple, rawMethodName)
                    }
            val restRenderedArgs = renderedArgList.drop(1)
            val forwardedWitnessArgs =
                if (methodWitnessTarget != null) {
                    emitter.resolveForwardedWitnessArgsForSignature(
                        calleeSig = methodWitnessTarget.first,
                        calleeBlock = methodWitnessTarget.second,
                        explicitTypeArgs = explicitMethodSynTypeArgs,
                        renderedExistingArgs = restRenderedArgs,
                        selfTypeName = selfTypeName,
                        rawCallArgs = rawArgs.drop(1),
                        ownerGenerics = methodWitnessTarget.third,
                        calleeSelfTypeName = recvOwnerSimple,
                        receiverRenderedType = rawArgs.firstOrNull()?.let { emitter.inferExprRenderedType(it, selfTypeName) },
                        expectedReturnRenderedType = emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType,
                    )
                } else {
                    emptyList()
                }
            val arrayConstArgs =
                if (isSameFileArrayTraitImpl) {
                    matchingSpecTraitImpl.generics.kotlinConstParamNames().filter { it in emitter.activeConstParamNames }
                } else {
                    emptyList()
                }
            val restArgs = (restRenderedArgs + arrayConstArgs + forwardedWitnessArgs).joinToString(", ")
            val effectiveMethodPart =
                if (disambiguatedSpecMethod != null) {
                    disambiguatedSpecMethod + calleeShape.typeArgsSuffix
                } else {
                    methodPart
                }
            if (effectiveRecvTyForUfcs?.removeSuffix("?")?.trim() == "List<UByte>" &&
                methodBase in setOf("read", "readExact", "readBuf", "readBufExact", "readToEnd", "readToString", "consume") &&
                calleeShape.typeArgsSuffix.isEmpty()
            ) {
                val hasSameFileSliceExt =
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
                                    (fn.sig.cleanFnName() == rawMethodName || rustMethodIdentToKotlin(fn.sig.cleanFnName()) == methodBase)
                            }
                    }
                val crateSliceExtSubpkg =
                    if (!hasSameFileSliceExt) {
                        CrateFnAstRegistry.lookupWritableByteSliceExtMethodSubpkg(emitter.headerContext.crateFnAstRegistryKey, methodBase)
                    } else {
                        null
                    }
                if (hasSameFileSliceExt || crateSliceExtSubpkg != null) {
                    if (crateSliceExtSubpkg != null) {
                        val ns = emitter.currentNamespacePrefix()
                        val fq =
                            when {
                                ns == null -> crateSliceExtSubpkg
                                crateSliceExtSubpkg.isEmpty() -> "$ns.$methodBase"
                                else -> "$ns.$crateSliceExtSubpkg.$methodBase"
                            }
                        if (fq.substringBeforeLast('.', "") != emitter.headerContext.packageName) {
                            CoreIntrinsicLowering.registerCoreImport(emitter, fq)
                            emitter.overloadableExtensionImports += "import $fq"
                        }
                    }
                    val initTmp = "mutSliceInit${emitter.closureLabelCounter++}"
                    val boxTmp = "mutSliceRef${emitter.closureLabelCounter++}"
                    val resTmp = "mutSliceRes${emitter.closureLabelCounter++}"
                    val cleanRecv = recvAtom.trim()
                    return if (KotlinTokenWalker(cleanRecv).isSingleSimpleIdentifierOrThis() && cleanRecv != "this") {
                        "run { val $boxTmp = object { var value: List<UByte> = $cleanRecv }; val $resTmp = $boxTmp::value.$effectiveMethodPart($restArgs); $cleanRecv = $boxTmp.value; $resTmp }"
                    } else {
                        "run { val $initTmp = $recvAtom; val $boxTmp = object { var value: List<UByte> = $initTmp }; $boxTmp::value.$effectiveMethodPart($restArgs) }"
                    }
                }
            }
            return "$recvAtom.$effectiveMethodPart($restArgs)"
        }
        if (traitDecl != null &&
            ownerSimple in emitter.inspector.declaredTraitsByName &&
            ownerSimple !in setOf("From", "TryFrom", "Step") &&
            traitDecl.items.any { tItem ->
                tItem is TraitItem.Fn &&
                    rustFunctionIdentToKotlin(tItem.sig.ident.toString()) == methodBase &&
                    tItem.sig.inputs.firstOrNull() !is FnArg.Receiver &&
                    tItem.sig.inputs.size == renderedArgList.size
            }
        ) {
            val staticImpls =
                emitter.file.items.filterIsInstance<Item.Impl>().filter { impl ->
                    !itemHasDocOnlyCfg(impl) &&
                        impl.traitPath?.path?.lastKotlinTypeName() == ownerSimple &&
                        impl.items.any { m ->
                            m is ImplItem.Fn &&
                                !implItemHasDocOnlyCfg(m) &&
                                rustFunctionIdentToKotlin(m.sig.ident.toString()) == methodBase &&
                                m.sig.inputs.firstOrNull() !is FnArg.Receiver &&
                                m.sig.inputs.size == renderedArgList.size
                        }
                }
            val expectedOwnerHead =
                (emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType ?: selfTypeName)
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.simpleKotlinTypeName()
            val matchingStaticImpl =
                staticImpls.firstOrNull { impl ->
                    expectedOwnerHead != null &&
                        emitter.renderImplSelfTypeForInspection(impl).headKotlinTypePath().simpleKotlinTypeName() == expectedOwnerHead
                } ?: staticImpls.singleOrNull()
                    ?: staticImpls.firstOrNull { impl ->
                        singleUnqualifiedPathIdent(unwrapSynType(impl.selfType))
                            ?.let(::rustTypeIdentToKotlin)
                            ?.let { tp -> tp in impl.generics.kotlinTypeParamNames() } == true
                    }
            if (matchingStaticImpl != null) {
                val disambiguated =
                    emitter.disambiguateReceiverlessTraitImplFnName(
                        traitPath = matchingStaticImpl.traitPath!!.path,
                        fnName = methodBase,
                        selfSynType = matchingStaticImpl.selfType,
                    )
                val staticFn =
                    matchingStaticImpl.items
                        .filterIsInstance<ImplItem.Fn>()
                        .firstOrNull { !implItemHasDocOnlyCfg(it) && rustMethodIdentToKotlin(it.sig.cleanFnName()) == methodBase }
                val typeArgSuffix =
                    if (staticFn != null) {
                        val allTps = (matchingStaticImpl.generics.kotlinTypeParamNames() + staticFn.sig.generics.kotlinTypeParamNames()).distinct()
                        inferErasedPointerCallTypeArgs(staticFn.sig, allTps, renderedArgList).orEmpty()
                    } else {
                        ""
                    }
                val constArgs =
                    matchingStaticImpl.generics.kotlinConstParamNames().filter { it in emitter.activeConstParamNames }
                val allArgs = (renderedArgList + constArgs).joinToString(", ")
                return "$disambiguated$typeArgSuffix($allArgs)"
            }
        }
        return null
    }

    private fun inferErasedPointerCallTypeArgs(
        sig: Signature,
        tps: List<String>,
        renderedArgList: List<String>,
    ): String? {
        if (tps.isEmpty() || nonUnitArgs.size != renderedArgList.size) return null
        val typedParams = sig.inputs.toList().filterIsInstance<FnArg.Typed>()
        if (typedParams.size != nonUnitArgs.size || typedParams.none { unwrapSynType(it.patType.ty) is SynType.Ptr }) return null
        val tpBindings = linkedMapOf<String, String>()
        for ((pIdx, p) in typedParams.withIndex()) {
            val uTy = unwrapSynType(p.patType.ty)
            if (uTy is SynType.Ptr) {
                val elemPath = (unwrapSynType(uTy.elem) as? SynType.Path)?.takeIf { it.qself == null && it.path.segments.len() == 1 }
                val elemKt = elemPath?.path?.lastKotlinTypeName()
                val effectiveElemKt = if (elemKt == "Self" && tps.isNotEmpty()) tps.first() else elemKt
                if (effectiveElemKt != null && effectiveElemKt in tps && effectiveElemKt !in tpBindings) {
                    inferPtrArgElemType(nonUnitArgs[pIdx], renderedArgList[pIdx])?.let { tpBindings[effectiveElemKt] = it }
                }
            } else {
                val renderedParam = emitter.renderType(uTy, selfTypeName)
                if (tps.any { tp -> KotlinTokenWalker(renderedParam).containsIdentifier(tp) }) {
                    return null
                }
            }
        }
        if (!tps.all { it in tpBindings }) return null
        return "<${tps.joinToString(", ") { tpBindings.getValue(it) }}>"
    }

    private fun inferPtrArgElemType(arg: Expr, rendered: String): String? {
        val uArg = emitter.unwrapParenOrGroupExpr(arg)
        val direct =
            when (uArg) {
                is Expr.Reference -> emitter.inferExprRenderedType(uArg.expr, selfTypeName)
                is Expr.Cast -> (unwrapSynType(uArg.ty) as? SynType.Ptr)?.let { emitter.renderType(it.elem, selfTypeName) }
                is Expr.MethodCall -> {
                    val rm = uArg.method.cleanIdent()
                    if (rm in setOf("as_ptr", "as_mut_ptr", "as_const_ptr")) {
                        val rTy = emitter.inferExprRenderedType(uArg.receiver, selfTypeName)?.removeSuffix("?")?.trim()
                        val rParsed = rTy?.asKotlinRenderedType()
                        rParsed?.singleArgOf("List", "MutableList", "Vec", "NonNull", "MutPtr", "ConstPtr")
                            ?: rTy?.let { emitter.primitiveArrayElementNumericKind(it)?.let(emitter::numericKindToPureTypeName) }
                            ?: if (rTy == "String") "UByte" else null
                    } else {
                        emitter.inferExprRenderedType(uArg, selfTypeName)
                    }
                }
                else -> emitter.inferExprRenderedType(uArg, selfTypeName)
            }?.removeSuffix("?")?.trim()
        val unwrappedDirect =
            direct?.let { rawPointerPointeeType(it) ?: it.asKotlinRenderedType()?.singleArgOf("NonNull") ?: it }
        val layoutRegex = Regex("""NativeHandleTypeLayout<([^<>]+(?:<[^<>]+>)?)>\(\)""")
        val fromLayout =
            layoutRegex
                .find(rendered)
                ?.groupValues
                ?.getOrNull(1)
                ?.trim()
        return listOfNotNull(unwrappedDirect, fromLayout).firstOrNull { cand ->
            val head = cand.headKotlinTypePath().simpleKotlinTypeName()
            cand.isNotEmpty() &&
                head !in setOf("ConstPtr", "MutPtr", "NonNull", "Any", "Nothing", "Unit", "Int", "Long", "Usize", "Isize", "Boolean") &&
                !emitter.hasOutOfScopeTypeNames(cand)
        } ?: listOfNotNull(unwrappedDirect, fromLayout).firstOrNull { cand ->
            val head = cand.headKotlinTypePath().simpleKotlinTypeName()
            cand.isNotEmpty() &&
                head !in setOf("ConstPtr", "MutPtr", "NonNull", "Any", "Nothing", "Unit") &&
                !emitter.hasOutOfScopeTypeNames(cand)
        }
    }

    private fun traitDeclHasReceiverMethodTransitive(traitKt: String, methodBase: String, argCount: Int): Boolean {
        val visited = hashSetOf<String>()
        val queue = ArrayDeque<String>()
        queue.addLast(traitKt)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!visited.add(cur)) continue
            val decl = emitter.lookupDeclaredTraitAst(cur) ?: continue
            if (traitDeclHasReceiverMethod(decl, methodBase, argCount)) return true
            for (sup in decl.supertraits.toList()) {
                if (sup is TypeParamBound.Trait && sup.maybe == null) {
                    sup.path.lastKotlinTypeName()?.let(queue::addLast)
                }
            }
        }
        return false
    }

    private fun traitDeclHasReceiverMethod(traitDecl: Item.Trait, methodBase: String, argCount: Int): Boolean =
        traitDecl.items.any { tItem ->
            tItem is TraitItem.Fn &&
                rustFunctionIdentToKotlin(tItem.sig.ident.toString()) == methodBase &&
                tItem.sig.inputs.firstOrNull() is FnArg.Receiver &&
                tItem.sig.inputs.size == argCount
        }

    private fun inferPointeeNormalizedType(argExpr: Expr): String? {
        val rawTy = emitter.inferExprRenderedType(argExpr, selfTypeName) ?: return null
        val pointeeOrSelf = mutableReferencePointeeType(rawTy) ?: rawTy
        return pointeeOrSelf.removeSuffix("?").trim()
    }

    private fun resolveForwardedSynWitnesses(
        renderedArgList: List<String>,
        plainCalleeBase: String,
    ): List<String> {
        for (rule in activeRules().synForwardedWitnessRules) {
            if (callee.endsWith(rule.calleeSuffix) && renderedArgList.size == rule.arity) {
                if (rule.forwardAllWitnesses) {
                    return emitter.currentTypeParamWitnessCalls.values
                        .filter { it !in renderedArgList }
                        .distinct()
                }
                return rule.witnessMethods.flatMap { collectForwardedWitnesses(it, renderedArgList) }
            }
        }
        val segs =
            plainFuncPath
                ?.path
                ?.segments
                ?.toList()
                .orEmpty()
        val targetSeg =
            when {
                segs.size == 1 -> segs[0]
                segs.size >= 2 && segs[segs.lastIndex - 1].cleanIdent().firstOrNull()?.isUpperCase() != true -> segs.last()
                else -> null
            }
        val rawTargetFn = targetSeg?.cleanIdent()
        val resolvedFn =
            rawTargetFn?.let { fnName ->
                emitter.activeLocalBlockItems
                    .filterIsInstance<Item.Fn>()
                    .lastOrNull { it.sig.cleanFnName() == fnName && !itemHasDocOnlyCfg(it) }
                    ?: emitter.sameFileUniqueTopFn(fnName)
                    ?: CrateFnAstRegistry.lookupTopFn(emitter.headerContext.crateFnAstRegistryKey, fnName)
            }
        if (resolvedFn != null) {
            val explicitTypeArgs =
                (targetSeg.arguments as? PathArguments.AngleBracketed)
                    ?.args
                    ?.toList()
                    ?.filterIsInstance<GenericArgument.TypeArg>()
                    ?.map { it.type }
                    .orEmpty()
            return emitter.resolveForwardedWitnessArgsForSignature(
                calleeSig = resolvedFn.sig,
                calleeBlock = resolvedFn.block,
                explicitTypeArgs = explicitTypeArgs,
                renderedExistingArgs = renderedArgList,
                selfTypeName = selfTypeName,
                rawCallArgs = nonUnitArgs,
                expectedReturnRenderedType = emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType,
            )
        }
        if (segs.size >= 2) {
            val penultRaw = segs[segs.size - 2].cleanIdent()
            val ownerKt =
                when {
                    penultRaw == "Self" -> selfTypeName?.headKotlinTypePath()
                    penultRaw.firstOrNull()?.isUpperCase() == true -> rustTypeIdentToKotlin(penultRaw)
                    else -> null
                }
            if (ownerKt != null) {
                val rawMethod = segs.last().cleanIdent()
                val ktMethod = rustFunctionIdentToKotlin(rawMethod)
                val methodTuple =
                    CrateFnAstRegistry.lookupMethod(emitter.headerContext.crateFnAstRegistryKey, ownerKt, rawMethod)
                        ?: CrateFnAstRegistry.lookupMethod(emitter.headerContext.crateFnAstRegistryKey, ownerKt, ktMethod)
                if (methodTuple != null && !methodTuple.first.hasSelfReceiver()) {
                    val explicitTypeArgs =
                        (segs.last().arguments as? PathArguments.AngleBracketed)
                            ?.args
                            ?.toList()
                            ?.filterIsInstance<GenericArgument.TypeArg>()
                            ?.map { it.type }
                            .orEmpty()
                    return emitter.resolveForwardedWitnessArgsForSignature(
                        calleeSig = methodTuple.first,
                        calleeBlock = methodTuple.second,
                        explicitTypeArgs = explicitTypeArgs,
                        renderedExistingArgs = renderedArgList,
                        selfTypeName = selfTypeName,
                        rawCallArgs = nonUnitArgs,
                        ownerGenerics = methodTuple.third,
                        calleeSelfTypeName = ownerKt,
                        expectedReturnRenderedType = emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType,
                    )
                }
            }
        }
        val simpleKtCallee = plainCalleeBase.substringAfterLast('.')
        val standaloneSpec = CrateFnAstRegistry.lookupStandaloneTraitFn(emitter.headerContext.crateFnAstRegistryKey, simpleKtCallee)
        if (standaloneSpec != null) {
            val combinedSig =
                standaloneSpec.sig.copy(
                    generics = emitter.mergeGenerics(standaloneSpec.implGenerics, standaloneSpec.sig.generics),
                )
            val explicitTypeArgs =
                (targetSeg?.arguments as? PathArguments.AngleBracketed)
                    ?.args
                    ?.toList()
                    ?.filterIsInstance<GenericArgument.TypeArg>()
                    ?.map { it.type }
                    .orEmpty()
            return emitter.resolveForwardedWitnessArgsForSignature(
                calleeSig = combinedSig,
                calleeBlock = standaloneSpec.block,
                explicitTypeArgs = explicitTypeArgs,
                renderedExistingArgs = renderedArgList,
                selfTypeName = selfTypeName,
                rawCallArgs = nonUnitArgs,
                calleeSelfTypeName = emitter.renderType(standaloneSpec.implSelfType, selfTypeName),
                expectedReturnRenderedType = emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType,
            )
        }
        return emptyList()
    }

    private fun resolveWrapperDefaultFnArgs(
        plainCalleeBase: String,
        explicitGenericArgs: List<GenericArgument>,
        savedParseTarget: String?,
    ): List<String> {
        if (nonUnitArgs.isNotEmpty() || '.' !in plainCalleeBase) return emptyList()
        val ownerSimple = plainCalleeBase.substringBeforeLast('.').substringAfterLast('.').trim()
        val memberKt = plainCalleeBase.substringAfterLast('.').trim()
        if (memberKt != "default" ||
            ownerSimple !in DEFAULT_TFN_WRAPPER_TYPES ||
            ownerSimple in emitter.inspector.declaredTypeNames
        ) {
            return emptyList()
        }
        val pathSegs =
            (emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path)
                ?.path
                ?.segments
                ?.toList()
                .orEmpty()
        val penultTypeArg =
            pathSegs
                .getOrNull(pathSegs.lastIndex - 1)
                ?.let {
                    (it.arguments as? PathArguments.AngleBracketed)
                        ?.args
                        ?.toList()
                        ?.filterIsInstance<GenericArgument.TypeArg>()
                        ?.firstOrNull()
                        ?.type
                }
        val innerTy =
            penultTypeArg?.let { emitter.renderType(it, selfTypeName) }
                ?: explicitGenericArgs
                    .filterIsInstance<GenericArgument.TypeArg>()
                    .firstOrNull()
                    ?.type
                    ?.let { emitter.renderType(it, selfTypeName) }
                ?: savedParseTarget
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.asKotlinRenderedType()
                    ?.singleArgOf(ownerSimple)
                ?: return emptyList()
        val defExpr = emitter.resolveDefaultTraitExpr(innerTy) ?: return emptyList()
        return listOf("defaultTFn = { $defExpr }")
    }

    private fun collectForwardedWitnesses(methodKey: String, renderedArgList: List<String>): List<String> =
        emitter.currentTypeParamWitnessCalls.entries
            .filter { it.key.second == methodKey && it.value !in renderedArgList }
            .map { it.value }
            .distinct()

    fun renderExplicitConstValueArgs(genericArgs: List<GenericArgument>): List<String> =
        genericArgs.mapNotNull { arg ->
            when (arg) {
                is GenericArgument.ConstArg -> emitter.renderConstArgument(arg.expr, indent, selfTypeName)
                is GenericArgument.TypeArg -> emitter.runtimeConstTypeArgument(arg)
                else -> null
            }
        }

    private fun resolveConstGenericValueArgs(
        plainCalleeBase: String,
        explicitGenericArgs: List<GenericArgument>,
    ): List<String> {
        val explicitConstValueArgs = renderExplicitConstValueArgs(explicitGenericArgs)
        if (explicitConstValueArgs.isNotEmpty()) {
            return explicitConstValueArgs
        }
        val calleeSimple = plainCalleeBase.substringAfterLast('.')
        val calleeShape =
            (
                emitter.inspector.fnConstParamNames[plainCalleeBase]
                    ?: emitter.inspector.fnConstParamNames[calleeSimple]
                    ?: emitter.headerContext.crateFnConstParamNames[plainCalleeBase]
                    ?: emitter.headerContext.crateFnConstParamNames[calleeSimple]
            )?.takeIf { (arity, _) -> arity == rawArgs.size }
        if (calleeShape != null) {
            val arrayBindings =
                (
                    emitter.inspector.fnConstArrayParamBindings[plainCalleeBase]
                        ?: emitter.inspector.fnConstArrayParamBindings[calleeSimple]
                        ?: emitter.headerContext.crateFnConstArrayParamBindings[plainCalleeBase]
                        ?: emitter.headerContext.crateFnConstArrayParamBindings[calleeSimple]
                ).orEmpty()
            val resolved = emitter.resolveCalleeConstParamArgs(calleeShape.second, arrayBindings, rawArgs, indent, selfTypeName)
            if (resolved.isNotEmpty()) return resolved
        }
        if (emitter.activeConstParamNames.isEmpty()) {
            return emptyList()
        }
        val extKeys =
            buildList {
                if ('.' in plainCalleeBase) {
                    val ownerPart = plainCalleeBase.substringBeforeLast('.')
                    val fnPart = plainCalleeBase.substringAfterLast('.')
                    emitter.importedSimpleNameToPkg[ownerPart]?.let { add("$it.$ownerPart.$fnPart") }
                    add(plainCalleeBase)
                } else {
                    emitter.importedSimpleNameToPkg[plainCalleeBase]?.let { add("$it.$plainCalleeBase") }
                    add(plainCalleeBase)
                }
            }
        return extKeys
            .firstNotNullOfOrNull { key ->
                val shape = emitter.headerContext.externalCrateFnConstParams[key] ?: return@firstNotNullOfOrNull null
                val needed = shape.first - rawArgs.size
                if (needed <= 0 || needed > shape.second.size) return@firstNotNullOfOrNull null
                shape.second.takeLast(needed).takeIf { it.all { c -> c in emitter.activeConstParamNames } }
            }.orEmpty()
    }

    /** `N` of `Chunks::<_, N>::new`: what the type is given, the functions of its companion are given. */
    private fun Path.ownerConstArguments(): List<GenericArgument> {
        val owner =
            segments
                .toList()
                .dropLast(1)
                .lastOrNull()
                ?.arguments as? PathArguments.AngleBracketed ?: return emptyList()
        return owner.args.toList().filter { it is GenericArgument.ConstArg || (it is GenericArgument.TypeArg && emitter.runtimeConstTypeArgument(it) != null) }
    }

    private fun resolveTransparentFieldLayoutArgs(plainCalleeBase: String): List<String> {
        val callOwner = plainCalleeBase.substringBeforeLast('.', missingDelimiterValue = plainCalleeBase)
        val declaration = emitter.transparentDeclaration(callOwner) ?: return emptyList()
        if (emitter.sourceTransparentField(declaration, callOwner) == null) return emptyList()
        val isCtorOrFactory =
            plainCalleeBase == callOwner ||
                emitter.file.items.filterIsInstance<Item.Impl>().any { implementation ->
                    emitter.renderImplSelfTypeForInspection(implementation, selfTypeName).headKotlinTypePath() == callOwner &&
                        implementation.items.filterIsInstance<ImplItem.Fn>().any { function ->
                            rustFunctionIdentToKotlin(function.sig.ident.toString()) == plainCalleeBase.substringAfterLast('.') &&
                                function.sig.inputs.firstOrNull() !is FnArg.Receiver &&
                                emitter.transparentConstructorField(callOwner + emitter.renderTypeArgumentsFromGenerics(declaration.generics), function.block) != null
                        }
                }
        if (!isCtorOrFactory) return emptyList()
        val layoutExpr =
            if (plainCalleeBase == callOwner) {
                emitter.transparentConstructionLayout(declaration, selfTypeName)
            } else {
                emitter.sourceFactoryCallLayout(expr, declaration, selfTypeName)
            }
        return emitter.renderTransparentFieldLayoutArg(layoutExpr, declaration)
    }

    private fun renderFinalCallWithAdapters(
        plainCalleeBase: String,
        explicitGenericArgs: List<GenericArgument>,
        fullArgs: String,
        savedParseTarget: String?,
        subslicePreStmts: List<String>,
        subslicePostStmts: List<String>,
    ): String {
        val rewrittenTraitElemCallee = emitter.resolveContainerElementTraitCallee(callee)
        val nonZeroTail = plainCalleeBase.split('.').takeLast(2).joinToString(".")
        val nonZeroTypeArgs =
            if (rewrittenTraitElemCallee == null &&
                explicitGenericArgs.isEmpty() &&
                '<' !in callee &&
                rawArgs.size == 1 &&
                nonZeroTail in setOf("NonZero.new", "NonZero.newUnchecked")
            ) {
                emitter.resolveNonZeroNewExplicitTypeArgs(nonZeroTail, rawArgs, selfTypeName, plainFuncPath)
            } else {
                null
            }
        val erasedPtrNoTypeArgCall =
            rewrittenTraitElemCallee == null &&
                nonZeroTail in setOf("NonNull.newUnchecked", "NonNull.new", "AtomicPtr.new", "Unique.newUnchecked", "Unique.new")
        val atomicOwner = nonZeroTail.substringBefore('.')
        if (!emitter.headerContext.rawAbiMode &&
            rewrittenTraitElemCallee == null &&
            nonZeroTail.substringAfter('.') == "new" &&
            atomicOwner in STDLIB_ATOMIC_COMPANION_NEW_OWNERS &&
            atomicOwner !in emitter.inspector.declaredTypeNames
        ) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            if (emitter.headerContext.packageName != "$coreNs.sync.atomic") {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.sync.atomic.new")
            }
        }
        val callExpr =
            when {
                rewrittenTraitElemCallee != null -> "$rewrittenTraitElemCallee($fullArgs)"
                callee.endsWith(".default()") && rawArgs.isNotEmpty() -> "${callee.removeSuffix(".default()")}.from($fullArgs)"
                nonZeroTypeArgs != null -> "$callee<${nonZeroTypeArgs.first}, ${nonZeroTypeArgs.second}>($fullArgs)"
                erasedPtrNoTypeArgCall -> "${calleeShape.basePath}($fullArgs)"
                else -> {
                    val augmentedTypeArgs =
                        emitter.augmentCalleeGenericTypeArgs(
                            plainCalleeBase = plainCalleeBase,
                            explicitGenericArgs = explicitGenericArgs,
                            rawArgs = rawArgs,
                            currentTypeArgsSuffix = calleeShape.typeArgsSuffix,
                            selfTypeName = selfTypeName,
                        )
                    val effectiveTypeArgs =
                        if (augmentedTypeArgs.isEmpty() && calleeShape.typeArgsSuffix.isEmpty() && plainFuncPath != null) {
                            val pathSegs = plainFuncPath.path.segments.toList()
                            val penultTypeArgs =
                                if (pathSegs.size >= 2) {
                                    (pathSegs[pathSegs.size - 2].arguments as? PathArguments.AngleBracketed)
                                        ?.args
                                        ?.toList()
                                        ?.filterIsInstance<GenericArgument.TypeArg>()
                                        ?.takeIf { list -> list.isNotEmpty() && list.none { it.type is SynType.Infer } }
                                } else {
                                    null
                                }
                            val liftSpec =
                                if (penultTypeArgs != null) {
                                    emitter.resolveFnGenericLiftingSpec(plainCalleeBase, selfTypeName)
                                } else {
                                    null
                                }
                            if (penultTypeArgs != null &&
                                liftSpec != null &&
                                liftSpec.prependedOwnerTypeParams.size == penultTypeArgs.size &&
                                liftSpec.formalTypeParams.size >= penultTypeArgs.size &&
                                liftSpec.liftedAssocs.isEmpty()
                            ) {
                                val ownerRawForImpl = pathSegs[pathSegs.size - 2].cleanIdent()
                                val ownerKtForImpl =
                                    if (ownerRawForImpl == "Self") {
                                        selfTypeName?.simpleKotlinTypeName()
                                    } else {
                                        emitter.resolveTypeAliasOwnerName(rustTypeIdentToKotlin(ownerRawForImpl))
                                    }
                                val rawMethodForImpl = pathSegs.last().cleanIdent()
                                val matchedImplForPenult =
                                    ownerKtForImpl?.let { oKt ->
                                        emitter.file.items.filterIsInstance<Item.Impl>().firstOrNull { impl ->
                                            !itemHasDocOnlyCfg(impl) &&
                                                impl.traitPath == null &&
                                                (unwrapSynType(impl.selfType) as? SynType.Path)
                                                    ?.takeIf { it.qself == null }
                                                    ?.path
                                                    ?.lastKotlinTypeName() == oKt &&
                                                impl.items.any { m ->
                                                    m is ImplItem.Fn &&
                                                        !implItemHasDocOnlyCfg(m) &&
                                                        !m.sig.hasSelfReceiver() &&
                                                        m.sig.cleanFnName() == rawMethodForImpl
                                                }
                                        }
                                    }
                                val implSelfAngleArgs =
                                    (matchedImplForPenult?.selfType?.let(::unwrapSynType) as? SynType.Path)
                                        ?.path
                                        ?.segments
                                        ?.last()
                                        ?.arguments
                                        ?.let { it as? PathArguments.AngleBracketed }
                                        ?.args
                                        ?.toList()
                                        ?.filterIsInstance<GenericArgument.TypeArg>()
                                        ?.map { it.type }
                                        .orEmpty()
                                val unifiedPenultRendered: List<String>? =
                                    if (implSelfAngleArgs.size == penultTypeArgs.size &&
                                        implSelfAngleArgs.any { singleUnqualifiedPathIdent(unwrapSynType(it)) == null }
                                    ) {
                                        val implParamSet = liftSpec.prependedOwnerTypeParams.toSet()
                                        val bindings = linkedMapOf<String, SynType>()
                                        fun unifyPat(pat: SynType, act: SynType) {
                                            val p = unwrapSynType(pat)
                                            val a = unwrapSynType(act)
                                            val pIdent = singleUnqualifiedPathIdent(p)?.let(::rustTypeIdentToKotlin)
                                            if (pIdent != null && pIdent in implParamSet && pIdent !in bindings) {
                                                bindings[pIdent] = a
                                                return
                                            }
                                            when {
                                                p is SynType.Array && a is SynType.Array -> unifyPat(p.elem, a.elem)
                                                p is SynType.Slice && a is SynType.Slice -> unifyPat(p.elem, a.elem)
                                                p is SynType.Reference && a is SynType.Reference -> unifyPat(p.elem, a.elem)
                                                p is SynType.Path && a is SynType.Path && p.qself == null && a.qself == null -> {
                                                    val pArgs =
                                                        (
                                                            p.path.segments
                                                                .last()
                                                                ?.arguments as? PathArguments.AngleBracketed
                                                        )?.args?.toList()?.filterIsInstance<GenericArgument.TypeArg>().orEmpty()
                                                    val aArgs =
                                                        (
                                                            a.path.segments
                                                                .last()
                                                                ?.arguments as? PathArguments.AngleBracketed
                                                        )?.args?.toList()?.filterIsInstance<GenericArgument.TypeArg>().orEmpty()
                                                    if (pArgs.size == aArgs.size) {
                                                        pArgs.zip(aArgs).forEach { (pa, aa) -> unifyPat(pa.type, aa.type) }
                                                    }
                                                }
                                            }
                                        }
                                        implSelfAngleArgs.zip(penultTypeArgs).forEach { (pat, act) -> unifyPat(pat, act.type) }
                                        if (liftSpec.prependedOwnerTypeParams.all { it in bindings }) {
                                            liftSpec.prependedOwnerTypeParams.map { tp ->
                                                emitter.renderType(bindings.getValue(tp), selfTypeName).trim()
                                            }
                                        } else {
                                            null
                                        }
                                    } else {
                                        null
                                    }
                                val penultRendered =
                                    unifiedPenultRendered
                                        ?: penultTypeArgs.map { emitter.renderType(it.type, selfTypeName).trim() }
                                if (penultRendered.none { it.isEmpty() || it == "*" || it == "Any?" }) {
                                    val functions = emitter.functionTypeParams(rustTypeIdentToKotlin(pathSegs[pathSegs.size - 2].cleanIdent()), pathSegs.last().cleanIdent())
                                    val trailingWildcards =
                                        liftSpec.formalTypeParams
                                            .drop(penultRendered.size)
                                            .filter { it !in functions }
                                            .map { "_" }
                                    "<${(penultRendered + trailingWildcards).joinToString(", ")}>"
                                } else {
                                    ""
                                }
                            } else if (pathSegs.size >= 2) {
                                val rawMethod = pathSegs.last().cleanIdent()
                                val ownerRaw = pathSegs[pathSegs.size - 2].cleanIdent()
                                val ownerKt =
                                    if (ownerRaw == "Self") {
                                        selfTypeName?.simpleKotlinTypeName()
                                    } else {
                                        emitter.resolveTypeAliasOwnerName(rustTypeIdentToKotlin(ownerRaw))
                                    }
                                val sameFileCompanion =
                                    ownerKt
                                        ?.let { emitter.sameFileUniqueImplMethod(it, rawMethod) }
                                        ?.takeIf { !it.first.sig.hasSelfReceiver() && extractReturnSynType(it.first.sig.output) == null }
                                val crossFileZeroArgCompanion =
                                    if (sameFileCompanion == null && ownerKt != null && rawArgs.isEmpty()) {
                                        val ktMethod = rustFunctionIdentToKotlin(rawMethod)
                                        (
                                            CrateFnAstRegistry.lookupMethod(emitter.headerContext.crateFnAstRegistryKey, ownerKt, rawMethod)
                                                ?: CrateFnAstRegistry.lookupMethod(emitter.headerContext.crateFnAstRegistryKey, ownerKt, ktMethod)
                                        )?.takeIf { !it.first.hasSelfReceiver() }
                                    } else {
                                        null
                                    }
                                if (sameFileCompanion != null) {
                                    val allTps =
                                        (
                                            sameFileCompanion.second.params.toList() +
                                                sameFileCompanion.first.sig.generics.params
                                                    .toList()
                                        ).filterIsInstance<GenericParam.TypeParam>()
                                            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                                            .distinct()
                                    val paramText =
                                        sameFileCompanion.first.sig.inputs
                                            .toList()
                                            .filterIsInstance<FnArg.Typed>()
                                            .joinToString(" ") { emitter.renderType(it.patType.ty, ownerKt) }
                                    val paramIdents = KotlinTokenWalker(paramText).collectFilteredIdentifiers().toSet()
                                    if (allTps.isNotEmpty() &&
                                        allTps.all { it in emitter.activeTypeParamNames } &&
                                        allTps.any { it !in paramIdents }
                                    ) {
                                        "<${allTps.joinToString(", ")}>"
                                    } else {
                                        ""
                                    }
                                } else if (crossFileZeroArgCompanion != null) {
                                    val allTps =
                                        (
                                            crossFileZeroArgCompanion.third.params.toList() +
                                                crossFileZeroArgCompanion.first.generics.params
                                                    .toList()
                                        ).filterIsInstance<GenericParam.TypeParam>()
                                            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                                            .distinct()
                                    val aliasTypeParams =
                                        if (ownerRaw != "Self") {
                                            val aliasKt = rustTypeIdentToKotlin(ownerRaw)
                                            emitter.file.items
                                                .filterIsInstance<Item.ItemType>()
                                                .firstOrNull { rustTypeIdentToKotlin(it.ident.cleanIdent()) == aliasKt }
                                                ?.generics
                                                ?.kotlinTypeParamNames()
                                        } else {
                                            null
                                        }
                                    val effectiveTps =
                                        if (aliasTypeParams != null && aliasTypeParams.size == allTps.size && aliasTypeParams.all { it in emitter.activeTypeParamNames }) {
                                            aliasTypeParams
                                        } else {
                                            allTps
                                        }
                                    if (effectiveTps.isNotEmpty() && effectiveTps.all { it in emitter.activeTypeParamNames }) {
                                        "<${effectiveTps.joinToString(", ")}>"
                                    } else {
                                        ""
                                    }
                                } else {
                                    ""
                                }
                            } else {
                                ""
                            }
                        } else {
                            if (augmentedTypeArgs.startsWith("<") && augmentedTypeArgs.endsWith(">") && plainFuncPath != null) {
                                val rawCalleeName = plainFuncPath.path.lastCleanIdent()
                                val targetTopFn =
                                    rawCalleeName?.let { fnName ->
                                        emitter.sameFileUniqueTopFn(fnName)
                                            ?: CrateFnAstRegistry.lookupTopFn(emitter.headerContext.crateFnAstRegistryKey, fnName)
                                    }
                                val apitCount =
                                    targetTopFn?.let { emitter.desugarSelfParamImplTraitArgs(it.sig).second.size } ?: 0
                                val origTpCount =
                                    targetTopFn
                                        ?.sig
                                        ?.generics
                                        ?.params
                                        ?.toList()
                                        ?.count { it is GenericParam.TypeParam } ?: 0
                                val explicitArgCount =
                                    KotlinTokenWalker.splitTopLevelCommaList(augmentedTypeArgs.removePrefix("<").removeSuffix(">")).size
                                if (apitCount > 0 && explicitArgCount == origTpCount) {
                                    val extraUnderscores = List(apitCount) { "_" }.joinToString(", ")
                                    "<${augmentedTypeArgs.removePrefix("<").removeSuffix(">")}, $extraUnderscores>"
                                } else {
                                    augmentedTypeArgs
                                }
                            } else {
                                augmentedTypeArgs
                            }
                        }
                    val pkgShadowQual =
                        if ('.' !in plainCalleeBase &&
                            (emitter.inTopLevelExtensionImpl || !selfTypeName.isNullOrEmpty()) &&
                            plainCalleeBase == emitter.currentEnclosingFunctionName &&
                            !emitter.headerContext.packageName.isNullOrEmpty() &&
                            plainFuncPath != null
                        ) {
                            val rawCalleeIdent = plainFuncPath.path.lastCleanIdent()
                            if (rawCalleeIdent != null &&
                                (rawCalleeIdent in emitter.inspector.declaredTopLevelFnRawNames || emitter.sameFileUniqueTopFn(rawCalleeIdent) != null)
                            ) {
                                "${emitter.headerContext.packageName}."
                            } else {
                                ""
                            }
                        } else {
                            ""
                        }
                    if (effectiveTypeArgs != calleeShape.typeArgsSuffix) {
                        "$pkgShadowQual${calleeShape.basePath}$effectiveTypeArgs($fullArgs)"
                    } else {
                        "$pkgShadowQual$callee($fullArgs)"
                    }
                }
            }
        val calleeReturnRendered = resolveCalleeReturnRenderedType(plainCalleeBase)
        val expectsInt32 =
            emitter.currentExpectedNumericKind == NumericKind.I32 ||
                ((callee == "strlen" || callee.endsWith(".strlen")) && emitter.currentEnclosingReturnRenderedType == "Int")
        val finalCallExpr =
            if (expectsInt32 && (callee == "strlen" || callee.endsWith(".strlen") || calleeReturnRendered == "Long" || calleeReturnRendered == "ULong")) {
                "$callExpr.toInt()"
            } else {
                callExpr
            }
        val resolvedFullCallee =
            if ('.' in plainCalleeBase) {
                plainCalleeBase
            } else {
                emitter.importedSimpleNameToPkg[plainCalleeBase]?.let { "$it.$plainCalleeBase" } ?: plainCalleeBase
            }
        val expectsTwoElemTuple =
            (emitter.currentEnclosingReturnSynType as? SynType.Tuple)?.elems?.len() == 2 ||
                emitter.currentEnclosingReturnRenderedType?.let { it.startsWith("Pair<") || it.startsWith("kotlin.Pair<") } == true ||
                savedParseTarget?.let { it.startsWith("Pair<") || it.startsWith("kotlin.Pair<") } == true
        val pairWrappedCallExpr =
            if (resolvedFullCallee in emitter.headerContext.externalCrateTwoFieldResultFns && expectsTwoElemTuple) {
                val pairCtor = if ("Pair" in emitter.inspector.declaredTypeNames) "kotlin.Pair" else "Pair"
                "($finalCallExpr).let { pairRes0 -> $pairCtor(pairRes0.component1(), pairRes0.component2()) }"
            } else {
                finalCallExpr
            }
        return emitter.wrapCallWithSubsliceStmts(pairWrappedCallExpr, subslicePreStmts, subslicePostStmts, usedCallFrameVar)
    }

    private var usedCallFrameVar: String? = null

    private fun resolveLocalStructStaticCall(): String? {
        val base = calleeShape.basePath
        val dotIdx = base.indexOf('.')
        if (dotIdx <= 0 || base.indexOf('.', dotIdx + 1) >= 0) return null
        val ownerKt = base.substring(0, dotIdx)
        val methodKt = base.substring(dotIdx + 1)
        val hasLocalStruct =
            emitter.activeLocalBlockItems.any { item ->
                item is Item.Struct && !itemHasDocOnlyCfg(item) && rustTypeIdentToKotlin(item.ident.toString()) == ownerKt
            }
        if (!hasLocalStruct) return null
        val hasLocalStaticMethod =
            emitter.activeLocalBlockItems.any { item ->
                item is Item.Impl &&
                    !itemHasDocOnlyCfg(item) &&
                    emitter.renderType(item.selfType, null).headKotlinTypePath() == ownerKt &&
                    item.items.any { implItem ->
                        implItem is ImplItem.Fn &&
                            implItem.sig.inputs.firstOrNull() !is FnArg.Receiver &&
                            rustMethodIdentToKotlin(implItem.sig.cleanFnName()) == methodKt
                    }
            }
        if (!hasLocalStaticMethod) return null
        val fnName = localStructStaticFnName(ownerKt, methodKt)
        return fnName + calleeShape.typeArgsSuffix
    }
}

internal fun localStructStaticFnName(ownerKt: String, methodKt: String): String =
    ownerKt.replaceFirstChar { it.lowercase() } + methodKt.replaceFirstChar { it.uppercase() }

internal fun KotlinJ2KEmitter.resolveCalleeExprPointerKind(
    calleeExpr: Expr,
    argIdx: Int,
    arity: Int,
    selfTypeName: String?,
): String? {
    if (currentFunctionParamPointerKinds.isEmpty()) return null
    val pathExpr = unwrapParenOrGroupExpr(calleeExpr) as? Expr.Path ?: return null
    if (pathExpr.qself != null) return null
    val segs = pathExpr.path.segments.toList()
    if (segs.isEmpty()) return null
    val fnKt = rustFunctionIdentToKotlin(segs.last().cleanIdent())
    val rawLeaf = segs.last().cleanIdent()
    val candidates =
        buildList {
            if (segs.size >= 2) {
                val penultRaw = segs[segs.size - 2].cleanIdent()
                if (penultRaw == "Self" && selfTypeName != null) {
                    val owner = selfTypeName.headKotlinTypePath()
                    add("$owner.$fnKt")
                    addAll(scopedAbiKeysForRenderedType("$owner.$fnKt"))
                } else if (penultRaw.firstOrNull()?.isUpperCase() == true) {
                    val owner = rustTypeIdentToKotlin(penultRaw)
                    add("$owner.$fnKt")
                    addAll(scopedAbiKeysForRenderedType("$owner.$fnKt"))
                } else {
                    val modSub = rustModuleIdentToKotlin(penultRaw)
                    if (modSub.isNotEmpty()) add("$modSub.$fnKt")
                }
            }
            val importedPkg = importedSimpleNameToPkg[fnKt]
            val nsPrefix = currentNamespacePrefix()
            if (nsPrefix != null && importedPkg != null && importedPkg.startsWith("$nsPrefix.")) {
                val rel = importedPkg.removePrefix("$nsPrefix.")
                if (rel.isNotEmpty()) add("$rel.$fnKt")
            }
            val curSub = currentSubpackageString()
            if (curSub.isNotEmpty()) add("$curSub.$fnKt")
            add(fnKt)
            if (rawLeaf != fnKt) add(rawLeaf)
        }.distinct()
    return candidates.firstNotNullOfOrNull { k ->
        (currentFunctionParamPointerKinds["$k#$arity"] ?: currentFunctionParamPointerKinds[k]?.takeIf { it.size == arity })
            ?.getOrNull(argIdx)
            ?.takeIf { it.isNotEmpty() }
    } ?: dependencyPointerKind(pathExpr, argIdx, arity)
}

/** The kind of pointer that a function of a dependency takes at [argIdx], by the dependency's own Kotlin. */
private fun KotlinJ2KEmitter.dependencyPointerKind(
    callee: Expr.Path,
    argIdx: Int,
    arity: Int,
): String? {
    val names = callee.path.cleanIdentStrings()
    if (names.size < 2 || names[names.size - 2].first().isUpperCase()) return null
    val function = resolveKotlinImportPath(names) ?: return null
    return when (headerContext.externalCrateFnParamSimpleTypes["$function#$arity"]?.getOrNull(argIdx)) {
        "MutPtr" -> "MUT_PTR"
        "ConstPtr" -> "CONST_PTR"
        else -> null
    }
}

private fun KotlinJ2KEmitter.resolveCalleeFormalTypeParamNames(
    funcExpr: Expr,
    selfTypeName: String?,
): List<String> {
    val fnPath = unwrapParenOrGroupExpr(funcExpr) as? Expr.Path ?: return emptyList()
    if (fnPath.qself != null) return emptyList()
    val segs = fnPath.path.segments.toList()
    val lastSeg = segs.lastOrNull() ?: return emptyList()
    val rawName = lastSeg.cleanIdent()
    val ktName = rustFunctionIdentToKotlin(rawName)
    if (segs.size == 1) {
        val localFn =
            activeLocalBlockItems
                .filterIsInstance<Item.Fn>()
                .firstOrNull { !itemHasDocOnlyCfg(it) && it.sig.cleanFnName() == rawName }
        val resolvedSig =
            localFn?.sig
                ?: getFnLookupIndex().entriesByKey[rawName]?.firstOrNull { !it.isForeign }?.sig
                ?: getFnLookupIndex().nonForeignByKtName[ktName]?.firstOrNull()?.sig
        if (resolvedSig != null) {
            return resolvedSig.generics.params
                .toList()
                .filterIsInstance<GenericParam.TypeParam>()
                .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
        }
    } else if (segs.size >= 2) {
        val penultRaw = segs[segs.size - 2].cleanIdent()
        val ownerKt =
            when {
                penultRaw == "Self" -> selfTypeName?.headKotlinTypePath()
                penultRaw.firstOrNull()?.isUpperCase() == true -> rustTypeIdentToKotlin(penultRaw)
                else -> null
            }
        if (ownerKt != null) {
            resolveFnGenericLiftingSpec("$ownerKt.$ktName", selfTypeName)?.let { return it.formalTypeParams }
        }
    }
    return emptyList()
}

internal fun KotlinJ2KEmitter.registerCompanionExtensionImportIfNeeded(
    plainCalleeBase: String,
    overloadable: Boolean = false,
): Boolean {
    if ('.' !in plainCalleeBase) return false
    val ownerPart = plainCalleeBase.substringBeforeLast('.')
    val methodPart = plainCalleeBase.substringAfterLast('.')
    if (methodPart.isEmpty() || !methodPart.all { it.isLetterOrDigit() || it == '_' }) return false
    val ownerSimple = ownerPart.simpleKotlinTypeName()
    if (ownerSimple.isEmpty()) return false
    val resolvedOwnerSimple = resolveTypeAliasOwnerName(ownerSimple)
    val extKey = "$ownerSimple.$methodPart"
    val resolvedExtKey = "$resolvedOwnerSimple.$methodPart"
    if (ownerSimple in inspector.declaredTraitsByName) {
        return false
    }
    if (hasCrateDeclaredTrait(ownerSimple) && !isNonNominalOnlyTrait(ownerSimple)) {
        val nsPrefix = currentNamespacePrefix()
        val ownerPkg =
            if ('.' in ownerPart) {
                ownerPart.substringBeforeLast('.')
            } else {
                importedSimpleNameToPkg[ownerSimple]
            }
        val ownerSub =
            if (nsPrefix != null && ownerPkg != null) {
                when {
                    ownerPkg == nsPrefix -> ""
                    ownerPkg.startsWith("$nsPrefix.") -> ownerPkg.removePrefix("$nsPrefix.")
                    else -> null
                }
            } else {
                null
            }
        if (ownerSub == null || ownerSub !in headerContext.crateCompanionExtensionSubpackages[extKey].orEmpty()) {
            return false
        }
    }
    val effectiveOwnerSimple =
        if (extKey in headerContext.crateCompanionExtensionSubpackages) {
            ownerSimple
        } else if (resolvedOwnerSimple != ownerSimple && resolvedExtKey in headerContext.crateCompanionExtensionSubpackages) {
            resolvedOwnerSimple
        } else {
            ownerSimple
        }
    val extSubpkgs = headerContext.crateCompanionExtensionSubpackages["$effectiveOwnerSimple.$methodPart"]
    if (extSubpkgs != null) {
        val nsPrefix = currentNamespacePrefix() ?: return false
        val curSub = currentSubpackageString()
        val ownerPkg =
            if ('.' in ownerPart && effectiveOwnerSimple == ownerSimple) {
                ownerPart.substringBeforeLast('.')
            } else {
                importedSimpleNameToPkg[effectiveOwnerSimple] ?: importedSimpleNameToPkg[ownerSimple]
            }
        val targetSubpkg: String? =
            if (ownerPkg != null) {
                val ownerSub =
                    when {
                        ownerPkg == nsPrefix -> ""
                        ownerPkg.startsWith("$nsPrefix.") -> ownerPkg.removePrefix("$nsPrefix.")
                        else -> null
                    }
                if (ownerSub != null && ownerSub in extSubpkgs) {
                    ownerSub
                } else if (ownerSub != null && "$ownerSub.$effectiveOwnerSimple.$methodPart" in headerContext.crateInstanceMethodKeys) {
                    return true
                } else {
                    extSubpkgs.singleOrNull()
                }
            } else if (effectiveOwnerSimple in inspector.declaredTypeNames) {
                if (curSub in extSubpkgs) {
                    curSub
                } else if (
                    methodPart in inspector.instanceMethodsByType[effectiveOwnerSimple].orEmpty() ||
                    "$curSub.$effectiveOwnerSimple.$methodPart" in headerContext.crateInstanceMethodKeys ||
                    (curSub.isEmpty() && "$effectiveOwnerSimple.$methodPart" in headerContext.crateInstanceMethodKeys)
                ) {
                    return true
                } else {
                    extSubpkgs.singleOrNull()
                }
            } else {
                extSubpkgs.singleOrNull()
            }
        if (targetSubpkg == "ascii" &&
            methodPart in setOf("isAscii", "eqIgnoreAsciiCase", "makeAsciiLowercase", "makeAsciiUppercase", "toAsciiLowercase", "toAsciiUppercase") &&
            effectiveOwnerSimple in setOf("UByte", "Char", "String", "List", "MutableList")
        ) {
            return false
        }
        val effectiveSubpkg =
            if (targetSubpkg == "num" &&
                nsPrefix == CoreIntrinsicLowering.resolveCoreNamespace(headerContext) &&
                activeRules().coreImportRoutes("coreAutoImportRoutes").any { it.subpkg == "char.methods" && methodPart in it.symbols }
            ) {
                "char.methods"
            } else {
                targetSubpkg
            }
        if (effectiveSubpkg != null && effectiveSubpkg != curSub) {
            val fq = if (effectiveSubpkg.isEmpty()) "$nsPrefix.$methodPart" else "$nsPrefix.$effectiveSubpkg.$methodPart"
            CoreIntrinsicLowering.registerCoreImport(this, fq)
            // Methods of one name on two types, each written in a file of its own: Kotlin tells them apart by the receiver.
            if (overloadable || "$effectiveOwnerSimple.$methodPart" in headerContext.crateInstanceMethodKeys) {
                overloadableExtensionImports += "import $fq"
            }
        }
        return true
    }
    if (ownerSimple in inspector.declaredTypeNames || resolvedOwnerSimple in inspector.declaredTypeNames) {
        return false
    }
    val externalPkgs =
        headerContext.externalCompanionExtensionPackages[extKey]
            ?: (if (resolvedOwnerSimple != ownerSimple) headerContext.externalCompanionExtensionPackages[resolvedExtKey] else null)
            ?: return false
    val ownerPkg =
        if ('.' in ownerPart) {
            ownerPart.substringBeforeLast('.')
        } else {
            importedSimpleNameToPkg[ownerSimple]
                ?: importedSimpleNameToPkg[resolvedOwnerSimple]
                ?: scopeBuilder
                    .resolveModuleBinding(ownerSimple)
                    ?.takeIf { !it.isModuleImport }
                    ?.importedPath
                    ?.substringBeforeLast('.', missingDelimiterValue = "")
                    ?.takeIf { it.isNotEmpty() }
                ?: extraTypePathImports
                    .firstOrNull { it.endsWith(".$ownerSimple") }
                    ?.removePrefix("import ")
                    ?.substringBeforeLast('.', missingDelimiterValue = "")
                    ?.takeIf { it.isNotEmpty() }
        }
    val targetExtPkg =
        if (ownerPkg != null) {
            if (ownerPkg in externalPkgs) {
                ownerPkg
            } else {
                val ownerStdFamily = normalizeRustlangStdlibPackageFamily(ownerPkg)
                if (ownerStdFamily != null) {
                    externalPkgs.firstOrNull { normalizeRustlangStdlibPackageFamily(it) == ownerStdFamily }
                } else {
                    null
                }
            }
        } else {
            externalPkgs.singleOrNull()
        } ?: return false
    if (targetExtPkg == headerContext.packageName) return true
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    if (targetExtPkg == "$coreNs.convert.num" &&
        methodPart in setOf("from", "tryFrom") &&
        (ownerSimple in COMPANION_CONVERT_PRIMITIVES || aliasedPrimitiveKind(ownerSimple)?.isIntegerNumericKind() == true)
    ) {
        return false
    }
    val fqExt = "$targetExtPkg.$methodPart"
    CoreIntrinsicLowering.registerCoreImport(this, fqExt)
    if (overloadable) {
        overloadableExtensionImports += "import $fqExt"
    }
    return true
}

private fun normalizeRustlangStdlibPackageFamily(pkg: String): String? {
    val markers = listOf(".rustlang.core.", ".rustlang.alloc.", ".rustlang.std.")
    for (marker in markers) {
        val idx = pkg.indexOf(marker)
        if (idx >= 0) {
            return pkg.substring(0, idx) + ".rustlang.*." + pkg.substring(idx + marker.length)
        }
    }
    return null
}

private val COMMON_UNINFERRED_EXTENSION_SKIP_NAMES =
    setOf(
        "clone",
        "copy",
        "toString",
        "equals",
        "hashCode",
        "get",
        "set",
        "len",
        "isEmpty",
        "iter",
        "iterMut",
        "intoIter",
        "next",
        "nextBack",
        "unwrap",
        "expect",
        "ok",
        "err",
        "isSome",
        "isNone",
        "isOk",
        "isErr",
        "map",
        "filter",
        "flatMap",
        "fold",
        "collect",
        "asRef",
        "asMut",
        "deref",
        "derefMut",
        "from",
        "into",
        "tryFrom",
        "tryInto",
        "default",
        "drop",
        "cmp",
        "partialCmp",
        "eq",
        "ne",
        "lt",
        "le",
        "gt",
        "ge",
        "hash",
        "fmt",
        "add",
        "sub",
        "mul",
        "div",
        "rem",
        "neg",
        "not",
        "bitand",
        "bitor",
        "bitxor",
        "shl",
        "shr",
        "index",
        "indexMut",
        "push",
        "pop",
        "clear",
        "contains",
        "insert",
        "remove",
        "take",
        "replace",
        "swap",
        "first",
        "last",
        "split",
        "extend",
        "write",
        "read",
        "flush",
        "new",
        "size",
        "count",
        "min",
        "max",
        "sum",
        "any",
        "all",
        "find",
        "position",
        "zip",
        "chain",
        "enumerate",
        "rev",
        "skip",
        "stepBy",
        "cloned",
        "copied",
        "peek",
        "peekable",
    )

internal fun KotlinJ2KEmitter.registerUniqueCrateExtensionImportIfNeeded(
    methodPart: String,
    argCount: Int = -1,
    recvOwnerSimple: String? = null,
) {
    if (methodPart.isEmpty() || !methodPart.all { it.isLetterOrDigit() || it == '_' }) return
    if (methodPart in COMMON_UNINFERRED_EXTENSION_SKIP_NAMES && !(methodPart == "push" && argCount >= 2)) return
    if (methodPart in setOf("isAscii", "eqIgnoreAsciiCase", "makeAsciiLowercase", "makeAsciiUppercase", "toAsciiLowercase", "toAsciiUppercase") &&
        recvOwnerSimple in setOf("UByte", "Char", "String", "List", "MutableList")
    ) {
        return
    }
    if (methodPart in importedSimpleNameToPkg) return
    if (inspector.declaredTopLevelFnRawNames.any { rustFunctionIdentToKotlin(it) == methodPart }) return
    val inScopeNominalTraits =
        (importedSimpleNameToPkg.keys + currentTypeParamTraitBounds.values.flatten() + inspector.declaredTraitsByName.keys)
            .filter { hasCrateDeclaredTrait(it) && !isNonNominalOnlyTrait(it) }
    if (inScopeNominalTraits.any { tr ->
            lookupDeclaredTraitAst(tr)?.items?.any { tItem ->
                tItem is TraitItem.Fn &&
                    !traitItemHasDocOnlyCfg(tItem) &&
                    tItem.sig.hasSelfReceiver() &&
                    rustFunctionIdentToKotlin(tItem.sig.ident.toString()) == methodPart
            } == true
        }
    ) {
        return
    }
    val nsPrefix = currentNamespacePrefix() ?: return
    val curSub = currentSubpackageString()
    val suffix = ".$methodPart"
    val concreteRecv = recvOwnerSimple?.takeIf { it.isNotEmpty() && it !in activeTypeParamNames && it != "Any" }
    val resolvedConcreteRecv = concreteRecv?.let(::resolveTypeAliasOwnerName)
    val matchingSubpkgs = linkedSetOf<String>()
    val unfilteredSubpkgs = linkedSetOf<String>()
    for ((extKey, subpkgs) in headerContext.crateCompanionExtensionSubpackages) {
        if (!extKey.endsWith(suffix)) continue
        if (extKey !in headerContext.crateInstanceMethodKeys) continue
        val extOwner = extKey.substringBeforeLast('.').substringAfterLast('.')
        if (extOwner.isNotEmpty() &&
            hasCrateDeclaredTrait(extOwner) &&
            !isNonNominalOnlyTrait(extOwner) &&
            lookupDeclaredTraitAst(extOwner)?.items?.any { tItem ->
                tItem is TraitItem.Fn &&
                    !traitItemHasDocOnlyCfg(tItem) &&
                    tItem.sig.hasSelfReceiver() &&
                    rustFunctionIdentToKotlin(tItem.sig.ident.toString()) == methodPart
            } == true
        ) {
            return
        }
        val isKnownOwner =
            extOwner.isEmpty() ||
                hasCrateDeclaredTrait(extOwner) ||
                extOwner in inspector.declaredTypeNames ||
                extOwner in importedSimpleNameToPkg ||
                extOwner in headerContext.crateSymbolSubpackages ||
                extOwner in KOTLIN_COLLECTION_INTERFACES ||
                extOwner in COMPANION_CAPABLE_VALUE_TYPES
        if (isKnownOwner) {
            unfilteredSubpkgs.addAll(subpkgs)
        }
        if (extOwner.isNotEmpty() && !hasCrateDeclaredTrait(extOwner)) {
            if (concreteRecv != null) {
                if (extOwner != concreteRecv && extOwner != resolvedConcreteRecv) continue
            } else if (!isKnownOwner) {
                continue
            }
        }
        matchingSubpkgs.addAll(subpkgs)
        if (matchingSubpkgs.size > 1) return
    }
    val allowUnfilteredFallback =
        concreteRecv == null ||
            (
                concreteRecv !in KOTLIN_COLLECTION_INTERFACES &&
                    concreteRecv !in PRIMITIVE_ARRAY_TYPES &&
                    concreteRecv !in KOTLIN_STDLIB_SHADOWED_IMPORTS &&
                    concreteRecv !in setOf("Slice", "RustChar")
            )
    val targetSubpkg =
        matchingSubpkgs.singleOrNull()
            ?: unfilteredSubpkgs.takeIf { matchingSubpkgs.isEmpty() && allowUnfilteredFallback }?.singleOrNull()
            ?: return
    if (targetSubpkg == curSub) return
    if (methodPart in setOf("asArray", "asMutArray") && targetSubpkg in setOf("ptr.constptr", "ptr.mutptr")) return
    val fq = if (targetSubpkg.isEmpty()) "$nsPrefix.$methodPart" else "$nsPrefix.$targetSubpkg.$methodPart"
    CoreIntrinsicLowering.registerCoreImport(this, fq)
}

internal abstract class PreCalleeCallRule {
    abstract fun tryRender(ctx: CallLoweringContext): String?
}

private object CoreAndPlacePreCallRule : PreCalleeCallRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val emitter = ctx.emitter
        CoreIntrinsicLowering.renderCoreIntrinsicCall(ctx.expr, emitter, ctx.indent, ctx.selfTypeName)?.let { return it }
        emitter.renderPlaceOperation(ctx.expr, ctx.indent, ctx.selfTypeName)?.let { return it }
        conservativeNeedsDropCall(ctx.expr, emitter.inspector.declaredTypeNames, emitter.inspector.declaredTopLevelFnRawNames)?.let {
            return it.toString()
        }
        val rawSegs = ctx.rawFuncPathSegs
        if (ctx.nonUnitArgs.isEmpty() &&
            rawSegs.lastOrNull() == "type_id" &&
            "type_id" !in emitter.inspector.declaredTopLevelFnRawNames &&
            "TypeId" !in emitter.inspector.declaredTypeNames
        ) {
            val explicitTypes =
                (
                    ctx.plainFuncPath
                        ?.path
                        ?.segments
                        ?.last()
                        ?.arguments as? PathArguments.AngleBracketed
                )?.args
                    ?.toList()
                    ?.filterIsInstance<GenericArgument.TypeArg>()
                    ?.map { it.type }
                    .orEmpty()
            val isIntrinsicsTypeId =
                "intrinsics" in rawSegs ||
                    emitter.inspector.allUseItems.any { useItem ->
                        val leaves = mutableListOf<UseLeaf>()
                        collectUseLeaves(useItem.tree, emptyList(), leaves)
                        leaves.any { leaf ->
                            (leaf.alias ?: leaf.segments.lastOrNull()) == "type_id" && "intrinsics" in leaf.segments
                        }
                    }
            if (explicitTypes.size == 1 && isIntrinsicsTypeId) {
                val targetArg = emitter.renderType(explicitTypes[0], ctx.selfTypeName)
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.RustTypeId")
                return "RustTypeId.of<$targetArg>()"
            }
        }
        if (ctx.nonUnitArgs.size == 1 && rawSegs.isNotEmpty()) {
            val leafFn = rawSegs.last()
            val isSliceSingleElemFn =
                (rawSegs.size >= 2 && rawSegs[rawSegs.size - 2] == "slice" && leafFn in setOf("from_ref", "from_mut")) ||
                    (
                        rawSegs.size == 1 &&
                            leafFn in setOf("from_ref", "from_mut") &&
                            (
                                emitter.scopeBuilder.resolveModuleBinding(leafFn)?.importedPath?.let {
                                    it.endsWith(".slice.$leafFn") || it == "slice.$leafFn"
                                } == true ||
                                    emitter.importedSimpleNameToPkg[rustFunctionIdentToKotlin(leafFn)]?.endsWith(".slice") == true
                            )
                    )
            if (isSliceSingleElemFn) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                if (leafFn == "from_mut") {
                    val unwrappedArg0 = emitter.unwrapParenOrGroupExpr(ctx.nonUnitArgs[0])
                    val refTarget = (unwrappedArg0 as? Expr.Reference)?.expr?.let(emitter::singlePlainPathCleanIdent)
                    val localKt = refTarget?.let { emitter.scopeBuilder.resolveLocalKotlinName(it) ?: rustValueIdentToKotlin(it) }
                    val storage = localKt?.let { emitter.currentAddressableLocals[it] }
                    if (storage != null) {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.linearMutSliceView")
                        emitter.recordMemberResolvedCoreExt("asMutPtr")
                        return "linearMutSliceView($storage.asMutPtr(), 1, $storage.layout)"
                    }
                }
                val fnName = if (leafFn == "from_mut") "fromMut" else "fromRef"
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.slice.raw.$fnName")
                return "$fnName(${ctx.renderArg(0)})"
            }
            val isPtrSingleElemFn =
                (rawSegs.size >= 2 && rawSegs[rawSegs.size - 2] == "ptr" && leafFn in setOf("from_ref", "from_mut")) ||
                    (
                        rawSegs.size == 1 &&
                            leafFn in setOf("from_ref", "from_mut") &&
                            (
                                emitter.scopeBuilder.resolveModuleBinding(leafFn)?.importedPath?.let {
                                    it.endsWith(".ptr.$leafFn") || it == "ptr.$leafFn"
                                } == true ||
                                    emitter.importedSimpleNameToPkg[rustFunctionIdentToKotlin(leafFn)]?.endsWith(".ptr") == true
                            )
                    )
            if (isPtrSingleElemFn) {
                val unwrappedArg0 = emitter.unwrapParenOrGroupExpr(ctx.nonUnitArgs[0])
                val local = (unwrappedArg0 as? Expr.Reference)?.expr?.let(emitter::extractSingleSegmentLocalKotlinName)
                emitter.currentAddressableLocals[local]?.let { storage ->
                    emitter.recordMemberResolvedCoreExt("asMutPtr")
                    return if (leafFn == "from_mut") "$storage.asMutPtr()" else "$storage.asMutPtr().asConstPtr()"
                }
                val isSelfArg = unwrappedArg0 is Expr.Path && unwrappedArg0.qself == null && unwrappedArg0.path.isIdent("self")
                val ownerName =
                    if (isSelfArg) {
                        ctx.selfTypeName?.headKotlinTypePath()?.simpleKotlinTypeName()
                    } else {
                        emitter.inferExprRenderedType(ctx.nonUnitArgs[0], ctx.selfTypeName)?.headKotlinTypePath()?.simpleKotlinTypeName()
                    }
                val ownerStruct =
                    ownerName?.let { name ->
                        sameFileNestedItems(emitter.file.items)
                            .filterIsInstance<Item.Struct>()
                            .firstOrNull { !itemHasDocOnlyCfg(it) && rustTypeIdentToKotlin(it.ident.toString()) == name }
                    }
                val transparentBacking =
                    if (ownerStruct != null) {
                        emitter.sourceTransparentField(ownerStruct, ctx.selfTypeName ?: ownerName)
                    } else {
                        null
                    }
                if (transparentBacking != null) {
                    val renderedArg0 = ctx.renderArg(0)
                    val argAtom = emitter.atomicRecvExpr(ctx.nonUnitArgs[0], renderedArg0)
                    return if (leafFn == "from_mut") {
                        "$argAtom.fieldStorage"
                    } else {
                        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ptr.ConstPtr")
                        "ConstPtr($argAtom.fieldStorage.rawAddress)"
                    }
                }
                if (!emitter.headerContext.rawAbiMode &&
                    isSelfArg &&
                    ownerName != null &&
                    ownerName !in setOf("ConstPtr", "MutPtr", "NonNull", "MutRef", "Ref", "SliceRef", "SliceMut", "RustMutableReference") &&
                    (
                        ownerStruct != null ||
                            ownerName in emitter.headerContext.moduleDeclaredTypeNames ||
                            (
                                ownerName !in setOf("Unit", "Boolean", "Char", "String", "Any") &&
                                    emitter.resolveNumericKind(ownerName) == null
                            )
                    )
                ) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                    val castFn = if (leafFn == "from_mut") "mutPtrFromRustCast" else "constPtrFromRustCast"
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.$castFn")
                    return "$castFn(${ctx.renderArg(0)})"
                }
            }
        }
        emitter.tryRenderSimdLaneVectorStaticCall(ctx.expr, ctx.rawArgs, ctx.indent, ctx.selfTypeName)?.let { return it }
        return null
    }
}

private object DeclarativePreCalleeDispatchRule : PreCalleeCallRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val segs = ctx.rawFuncPathSegs
        if (segs.isEmpty()) return null
        val pathText = segs.joinToString(".")
        return tryRenderDeclarativeCalleeRules(
            ctx = ctx,
            rules = activeRules().preCalleeRules,
            callee = pathText,
            calleeBase = pathText,
        )
    }
}

private object BytesAndTransmutePreCallRule : PreCalleeCallRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        if (ctx.nonUnitArgs.size != 1) return null
        val emitter = ctx.emitter
        val arg0 = ctx.nonUnitArgs[0]
        emitter.renderPrimitiveFromBytesCall(ctx.expr, arg0, ctx.indent, ctx.selfTypeName)?.let { return it }
        val funcPath = ctx.plainFuncPath?.path ?: return null
        val lastFuncSeg = funcPath.segments.last() ?: return null
        val rawTransmuteIdent = lastFuncSeg.ident.toString()
        if (rawTransmuteIdent == "transmute" || rawTransmuteIdent == "transmute_unchecked") {
            val angleArgs = (lastFuncSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
            val explicitTypes = angleArgs.filterIsInstance<GenericArgument.TypeArg>().map { it.type }
            return CoreIntrinsicLowering.renderTransmuteCall(
                rawTransmuteIdent = rawTransmuteIdent,
                explicitTypes = explicitTypes,
                argExpr = arg0,
                indent = ctx.indent,
                selfTypeName = ctx.selfTypeName,
                emitter = emitter,
            )
        }
        return null
    }
}

private object DefaultHasherAndCatchUnwindPreCallRule : PreCalleeCallRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val emitter = ctx.emitter
        val segs = ctx.rawFuncPathSegs
        if (segs.size >= 2) {
            val tail2 = segs.takeLast(2)
            if (tail2[0] == "DefaultHasher" &&
                tail2[1] in setOf("new", "default") &&
                ctx.nonUnitArgs.isEmpty() &&
                "DefaultHasher" !in emitter.inspector.declaredTypeNames &&
                emitter.headerContext.externalCrateSymbolPackages.values
                    .none { "DefaultHasher" in it }
            ) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.hash.Hasher")
                return "object : Hasher { " +
                    "private var state: ULong = 0xcbf29ce484222325uL; " +
                    "override fun finish(): ULong = state; " +
                    "override fun write(bytes: List<UByte>) { " +
                    "for (b in bytes) { state = (state xor b.toULong()) * 0x100000001b3uL } " +
                    "} }"
            }
        }
        val isProcessAbort =
            ctx.nonUnitArgs.isEmpty() &&
                !emitter.headerContext.rawAbiMode &&
                (
                    segs.takeLast(2) == listOf("process", "abort") ||
                        (
                            segs == listOf("abort") &&
                                emitter.importedSimpleNameToPkg["abort"]?.endsWith(".process") == true &&
                                "abort" !in emitter.inspector.declaredTopLevelFnRawNames
                        )
                ) &&
                emitter.headerContext.externalCrateSymbolPackages.values
                    .none { "abort" in it }
        if (isProcessAbort) {
            return "error(\"process aborted\")"
        }
        val isCatchUnwind =
            (segs == listOf("catch_unwind") || segs.takeLast(2) == listOf("panic", "catch_unwind")) &&
                "catch_unwind" !in emitter.inspector.declaredTopLevelFnRawNames &&
                emitter.headerContext.externalCrateSymbolPackages.values
                    .none { "catchUnwind" in it }
        if (isCatchUnwind && ctx.nonUnitArgs.size == 1) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            val resName = emitter.sourceResultName()
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.result.$resName")
            val arg0 = ctx.nonUnitArgs[0]
            val unwrapped = emitter.unwrapParenOrGroupExpr(arg0)
            val okBody =
                if (unwrapped is Expr.Closure && unwrapped.inputs.isEmpty()) {
                    emitter.renderExpr(unwrapped.body, ctx.indent, ctx.selfTypeName)
                } else {
                    "(${ctx.renderArg(0)})()"
                }
            val rawOkTy =
                if (unwrapped is Expr.Closure && unwrapped.inputs.isEmpty()) {
                    val bodyExpr = emitter.unwrapParenOrGroupExpr(unwrapped.body)
                    if (bodyExpr is Expr.BlockExpr) {
                        val lastStmt = bodyExpr.block.stmts.lastOrNull()
                        if (lastStmt == null || (lastStmt is Stmt.ExprStmt && lastStmt.semiToken != null) || lastStmt !is Stmt.ExprStmt) {
                            "Unit"
                        } else {
                            emitter.inferExprRenderedType(lastStmt.expr, ctx.selfTypeName)
                                ?: emitter.inferExprNumericKind(lastStmt.expr, ctx.selfTypeName)?.let(emitter::numericKindToPureTypeName)
                        }
                    } else {
                        emitter.inferExprRenderedType(unwrapped.body, ctx.selfTypeName)
                            ?: emitter.inferExprNumericKind(unwrapped.body, ctx.selfTypeName)?.let(emitter::numericKindToPureTypeName)
                    }
                } else {
                    null
                }
            val okTy =
                rawOkTy?.takeIf { it.isNotEmpty() && '*' !in it }
                    ?: if (okBody.isEmpty()) "Unit" else "Any?"
            return "try { $resName.Ok<$okTy, Throwable>($okBody) } catch (e: Throwable) { $resName.Err<$okTy, Throwable>(e) }"
        }
        return null
    }
}

private object IntoUfcsPreCallRule : PreCalleeCallRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        if (ctx.nonUnitArgs.size != 1 || "Into" in ctx.emitter.inspector.declaredTypeNames) return null
        val path = ctx.plainFuncPath?.path ?: return null
        val segs = path.segments.toList()
        if (segs.size < 2 || segs.size > 4) return null
        val tail = segs.takeLast(2).map { it.cleanIdent() }
        if (tail != listOf("Into", "into")) return null
        val prefix = segs.dropLast(2).map { it.cleanIdent() }
        if (prefix.any { it !in setOf("core", "std", "convert") }) return null
        val syntheticCall =
            Expr.MethodCall(
                attrs = emptyList(),
                receiver = ctx.nonUnitArgs[0],
                dotToken =
                    io.github.kotlinmania.syn.token.Dot
                        .default(),
                method = Ident.new("into", Span.callSite()),
                turbofish = null,
                parenToken =
                    io.github.kotlinmania.syn.token.Paren
                        .default(),
                args =
                    io.github.kotlinmania.syn
                        .ExprList(),
            )
        return ctx.emitter.renderExprMethodCall(syntheticCall, ctx.indent, ctx.selfTypeName)
    }
}

private object UfcsNominalReceiverPreCallRule : PreCalleeCallRule() {
    private val KNOWN_STD_TRAIT_NAMES =
        setOf(
            "Hash",
            "Clone",
            "Copy",
            "Debug",
            "Display",
            "PartialEq",
            "Eq",
            "PartialOrd",
            "Ord",
            "Default",
            "Deref",
            "DerefMut",
            "AsRef",
            "AsMut",
            "Borrow",
            "BorrowMut",
            "From",
            "TryFrom",
            "Into",
            "TryInto",
            "Drop",
            "Iterator",
            "IntoIterator",
            "ExactSizeIterator",
            "DoubleEndedIterator",
            "FusedIterator",
        )

    private val NON_STRUCT_BUILTIN_OWNERS: Set<String>
        get() =
            activeRules().words("stdlibIntTypes") +
                setOf("Boolean", "Char", "String", "Float", "Double", "Unit", "List", "MutableList", "Map", "MutableMap", "Set", "MutableSet")

    override fun tryRender(ctx: CallLoweringContext): String? {
        if (ctx.nonUnitArgs.isEmpty()) return null
        val emitter = ctx.emitter
        val path = ctx.plainFuncPath?.path ?: return null
        val segs = path.segments.toList()
        if (segs.size < 2) return null
        val ownerSeg = segs[segs.size - 2]
        val methodSeg = segs.last()
        val ownerRaw = ownerSeg.cleanIdent()
        val methodRaw = methodSeg.cleanIdent()
        if (ownerRaw.isEmpty() || methodRaw.isEmpty() || !ownerRaw.first().isUpperCase()) return null
        val ownerKt = if (ownerRaw == "Self") ctx.selfTypeName?.headKotlinTypePath() else rustTypeIdentToKotlin(ownerRaw)
        if (ownerKt.isNullOrEmpty() || ownerKt == "Box" || ownerKt == "Option" || ownerKt == "Result") return null
        val methodKt = rustFunctionIdentToKotlin(methodRaw)
        val hasSameFileImplReceiverMethod =
            sameFileNestedItems(emitter.file.items).filterIsInstance<Item.Impl>().any { imp ->
                !itemHasDocOnlyCfg(imp) &&
                    emitter.renderType(imp.selfType, null).headKotlinTypePath().simpleKotlinTypeName() == ownerKt &&
                    imp.items.filterIsInstance<ImplItem.Fn>().any { fn ->
                        !implItemHasDocOnlyCfg(fn) &&
                            fn.sig.hasSelfReceiver() &&
                            (fn.sig.cleanFnName() == methodRaw || rustMethodIdentToKotlin(fn.sig.cleanFnName()) == methodKt)
                    }
            }
        if (ownerKt in NON_STRUCT_BUILTIN_OWNERS &&
            !(hasSameFileImplReceiverMethod && ownerKt !in KOTLIN_JVM_VALUE_TYPES)
        ) {
            return null
        }
        if (ownerKt in KNOWN_STD_TRAIT_NAMES ||
            ownerKt in emitter.inspector.declaredTraitsByName ||
            emitter.lookupDeclaredTraitAst(ownerKt, path) != null
        ) {
            return null
        }
        if (ownerKt == "SizeHint" && methodKt == "sizeHint" && ctx.nonUnitArgs.size == 1) {
            val externalSizeHintPkg =
                emitter.headerContext.externalCrateSymbolPackages.values
                    .firstNotNullOfOrNull { symMap -> symMap["SizeHint"]?.singleOrNull() }
                    ?: "${CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)}.io.sizehint"
            val hasTopLevelSizeHint =
                emitter.headerContext.externalCrateSymbolPackages.values.any { symMap ->
                    externalSizeHintPkg in symMap["sizeHint"].orEmpty()
                }
            if (!hasTopLevelSizeHint && externalSizeHintPkg != emitter.headerContext.packageName) {
                val lbFq = "$externalSizeHintPkg.lowerBound"
                val ubFq = "$externalSizeHintPkg.upperBound"
                CoreIntrinsicLowering.registerCoreImport(emitter, lbFq)
                CoreIntrinsicLowering.registerCoreImport(emitter, ubFq)
                emitter.overloadableExtensionImports += "import $lbFq"
                emitter.overloadableExtensionImports += "import $ubFq"
                val recvRendered = ctx.renderArg(0)
                val recvAtom = emitter.atomicRecvExpr(ctx.nonUnitArgs[0], recvRendered)
                return "Pair($recvAtom.lowerBound(), $recvAtom.upperBound())"
            }
        }
        val hasCompanionArity =
            if (ownerKt in emitter.inspector.companionMethodAritiesByType) {
                (methodKt to ctx.rawArgs.size) in emitter.inspector.companionMethodAritiesByType[ownerKt].orEmpty()
            } else {
                val ownerKeys = emitter.scopedAbiKeysForRenderedType(ownerKt).map { "$it.$methodKt" } + "$ownerKt.$methodKt"
                ownerKeys.any { ctx.rawArgs.size in emitter.headerContext.crateCompanionFnArities[it].orEmpty() }
            }
        if (hasCompanionArity) return null
        val firstArgTy =
            if (ctx.nonUnitArgs.isNotEmpty()) {
                emitter.inferExprRenderedType(ctx.nonUnitArgs[0], ctx.selfTypeName)?.removeSuffix("?")?.trim()
            } else {
                null
            }
        val firstArgMatchesOwner =
            firstArgTy != null &&
                (
                    firstArgTy.headKotlinTypePath().simpleKotlinTypeName() == ownerKt ||
                        emitter
                            .resolveDirectDerefTarget(firstArgTy)
                            ?.headKotlinTypePath()
                            ?.simpleKotlinTypeName() == ownerKt
                )
        val isExternalExtensionReceiverMethod =
            "$ownerKt.$methodKt" in emitter.headerContext.externalCompanionExtensionPackages &&
                ctx.nonUnitArgs.isNotEmpty() &&
                firstArgMatchesOwner
        val isKnownInstanceMethod =
            methodKt in emitter.inspector.instanceMethodsByType[ownerKt].orEmpty() ||
                hasSameFileImplReceiverMethod ||
                emitter
                    .sameFileUniqueImplMethod(ownerKt, methodRaw)
                    ?.first
                    ?.sig
                    ?.hasSelfReceiver() == true ||
                emitter.hasCrossFileDirectReceiverMethod(ownerKt, methodKt, methodRaw) ||
                isExternalExtensionReceiverMethod
        if (!isKnownInstanceMethod) return null
        val restExprs = ctx.nonUnitArgs.drop(1)
        val argList =
            io.github.kotlinmania.syn
                .ExprList()
        for (idx in restExprs.indices) {
            argList.pushValue(restExprs[idx])
            if (idx < restExprs.lastIndex) {
                argList.pushPunct(
                    io.github.kotlinmania.syn.token.Comma
                        .default(),
                )
            }
        }
        val externalTraitPkg =
            emitter.headerContext.externalCompanionExtensionPackages["$ownerKt.$methodKt"]?.firstOrNull()
                ?: emitter.headerContext.externalCrateSymbolPackages.values
                    .firstNotNullOfOrNull { symMap -> symMap[ownerKt]?.singleOrNull() }
        val isExternalMemberNotTopLevelExt =
            "$ownerKt.$methodKt" !in emitter.headerContext.externalCompanionExtensionPackages &&
                (
                    "$ownerKt.$methodKt" in emitter.headerContext.externalCrateFnReturnTypes ||
                        emitter.headerContext.externalCrateFnReturnTypes.keys
                            .any { it.endsWith(".$ownerKt.$methodKt") }
                ) &&
                emitter.headerContext.externalCrateSymbolPackages.values
                    .none { externalTraitPkg in it[methodKt].orEmpty() }
        if (externalTraitPkg != null && !isExternalMemberNotTopLevelExt && externalTraitPkg != emitter.headerContext.packageName) {
            val fqExtMethod = "$externalTraitPkg.$methodKt"
            CoreIntrinsicLowering.registerCoreImport(emitter, fqExtMethod)
            emitter.overloadableExtensionImports += "import $fqExtMethod"
        }
        val syntheticRecv =
            if (firstArgTy != null && firstArgTy.headKotlinTypePath().simpleKotlinTypeName() != ownerKt) {
                val unwrappedRef = (emitter.unwrapParenOrGroupExpr(ctx.nonUnitArgs[0]) as? Expr.Reference)?.expr ?: ctx.nonUnitArgs[0]
                val unwrappedDeref = emitter.unwrapParenOrGroupExpr(unwrappedRef)
                if (unwrappedDeref is Expr.Unary && unwrappedDeref.op is UnOp.Deref) {
                    unwrappedDeref.expr
                } else {
                    ctx.nonUnitArgs[0]
                }
            } else {
                ctx.nonUnitArgs[0]
            }
        val syntheticCall =
            Expr.MethodCall(
                attrs = emptyList(),
                receiver = syntheticRecv,
                dotToken =
                    io.github.kotlinmania.syn.token.Dot
                        .default(),
                method = Ident.new(methodRaw, Span.callSite()),
                turbofish = methodSeg.arguments as? PathArguments.AngleBracketed,
                parenToken =
                    io.github.kotlinmania.syn.token.Paren
                        .default(),
                args = argList,
            )
        return emitter.renderExprMethodCall(syntheticCall, ctx.indent, ctx.selfTypeName)
    }
}

private object RustStringCallRule : PreCalleeCallRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val path = (ctx.expr.func as? Expr.Path)?.path?.cleanIdentStrings() ?: return null
        val argument = ctx.nonUnitArgs.singleOrNull() ?: return null
        val emitter = ctx.emitter
        val owner = path.dropLast(1)
        if (path.lastOrNull() == "from_utf8" && emitter.resolveRustOwnedStringType(owner) != null) {
            val alloc = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
            val fromUtf8 = emitter.bindOrQualifyResolvedCrossSymbol("$alloc.string.fromUtf8String")
            return "$fromUtf8(${ctx.renderNeutralArg(argument)})"
        }
        if (path.lastOrNull() != "to_string" || emitter.resolveRustToStringTrait(owner) == null) return null
        val argumentType = emitter.inferExprRenderedType(argument, ctx.selfTypeName)
        val rendered = ctx.renderNeutralArg(argument)
        return emitter.renderRustStringCopy(argument, rendered, argumentType, "to_string")
            ?: "${emitter.atomicRecvExpr(argument, rendered)}.$RUST_TO_STRING_METHOD()"
    }
}

private val PRE_CALLEE_CALL_RULES: List<PreCalleeCallRule> =
    listOf(
        CoreAndPlacePreCallRule,
        DefaultHasherAndCatchUnwindPreCallRule,
        IntoUfcsPreCallRule,
        SourceFormatterCallRule,
        RustStringCallRule,
        DeclarativePreCalleeDispatchRule,
        UfcsNominalReceiverPreCallRule,
        BytesAndTransmutePreCallRule,
    )

private object SourceFormatterCallRule : PreCalleeCallRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val emitter = ctx.emitter
        val fmt = emitter.resolveSourceFormatterDispatch(ctx.expr, ctx.selfTypeName) ?: return null
        fmt.providerPackage?.let { CoreIntrinsicLowering.registerCoreImport(emitter, "$it.${fmt.method}") }
        val receiver = ctx.renderArg(0)
        val atom = if (emitter.isAtomicPostfixReceiver(ctx.nonUnitArgs[0], receiver)) receiver else "($receiver)"
        val args = listOf(ctx.renderArg(1)) + ctx.renderExplicitConstValueArgs(fmt.receiverGenericArguments)
        return "$atom.${fmt.method}(${args.joinToString(", ")})"
    }
}

internal abstract class CalleeDispatchRule {
    abstract fun tryRender(ctx: CallLoweringContext): String?
}

private val DEFAULT_TFN_WRAPPER_TYPES: Set<String> =
    setOf("Cell", "RefCell", "UnsafeCell", "SyncUnsafeCell", "Mutex", "RwLock", "ReentrantLock", "AssertUnwindSafe")

internal fun KotlinJ2KEmitter.selectBlanketTraitDefaultSpec(
    ownerSimple: String,
    ktMethod: String,
    arity: Int,
    selfTypeName: String?,
): BlanketTraitDefaultFnSpec? {
    val specs = CrateFnAstRegistry.lookupBlanketTraitDefaultFns(headerContext.crateFnAstRegistryKey, ktMethod, arity)
    if (specs.isEmpty()) return null
    if (specs.size == 1) return specs.single()
    val threadKindHint = resolveOwnerAssocTypeForLifting(ownerSimple, "ThreadKind", selfTypeName)?.headKotlinTypePath()
    return specs.firstOrNull { it.traitKt == threadKindHint } ?: specs.first()
}

internal fun KotlinJ2KEmitter.resolveDefaultTraitExpr(
    targetTyRaw: String?,
    rawCalleeFallback: String? = null,
): String? {
    val trimmedRaw = targetTyRaw?.trim()
    if (trimmedRaw.isNullOrEmpty()) return rawCalleeFallback?.let { "$it()" }
    if (trimmedRaw.endsWith("?")) return "null"
    val targetTy = trimmedRaw
    currentTypeParamWitnessCalls[targetTy to "default"]?.let { return "$it()" }
    val parsedTarget = targetTy.asKotlinRenderedType()
    val targetBase = targetTy.simpleKotlinTypeName()
    if (targetBase == "Unit") return "Unit"
    if (parsedTarget != null && parsedTarget.simpleName == "Pair" && parsedTarget.typeArgs.size == 2) {
        val d0 = resolveDefaultTraitExpr(parsedTarget.typeArgs[0])
        val d1 = resolveDefaultTraitExpr(parsedTarget.typeArgs[1])
        if (d0 != null && d1 != null) return "Pair($d0, $d1)"
    }
    if (parsedTarget != null && parsedTarget.simpleName == "Triple" && parsedTarget.typeArgs.size == 3) {
        val d0 = resolveDefaultTraitExpr(parsedTarget.typeArgs[0])
        val d1 = resolveDefaultTraitExpr(parsedTarget.typeArgs[1])
        val d2 = resolveDefaultTraitExpr(parsedTarget.typeArgs[2])
        if (d0 != null && d1 != null && d2 != null) return "Triple($d0, $d1, $d2)"
    }
    if (parsedTarget != null && parsedTarget.simpleName == "List" && parsedTarget.typeArgs.singleOrNull()?.trim() == "Any?") {
        val selfTuple = currentStandaloneImplSelfSynType?.let(::unwrapSynType) as? SynType.Tuple
        if (selfTuple != null && selfTuple.elems.size >= 4) {
            val elemDefaults =
                selfTuple.elems.toList().mapNotNull { elemSyn ->
                    resolveDefaultTraitExpr(renderType(elemSyn, null))
                }
            if (elemDefaults.size == selfTuple.elems.size) {
                return "listOf(${elemDefaults.joinToString(", ")})"
            }
        }
    }
    if (parsedTarget != null && parsedTarget.simpleName == "Vec" && "Vec" !in inspector.declaredTypeNames) {
        val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$allocNs.vec.Vec")
        CoreIntrinsicLowering.registerCoreImport(this, "$allocNs.vec.new")
        val elemTy =
            parsedTarget.typeArgs
                .firstOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "Nothing", "*") && !hasOutOfScopeTypeNames(it) }
        return if (elemTy != null) {
            "Vec.new<$elemTy>(${resolveRenderedTypeLayoutExpr(elemTy)})"
        } else {
            "Vec.new()"
        }
    }
    if (targetBase in DEFAULT_TFN_WRAPPER_TYPES && targetBase !in inspector.declaredTypeNames) {
        val innerTy = parsedTarget?.singleArgOf(targetBase)
        if (!innerTy.isNullOrBlank()) {
            val innerDef = resolveDefaultTraitExpr(innerTy)
            if (!innerDef.isNullOrBlank()) return "$targetBase.default(defaultTFn = { $innerDef })"
        }
    }
    if (parsedTarget != null && parsedTarget.typeArgs.isNotEmpty()) {
        val picked =
            CrateFnAstRegistry
                .lookupStandaloneDefaultFns(headerContext.crateFnAstRegistryKey)
                .singleOrNull { (_, spec) ->
                    renderType(spec.implSelfType, null).simpleKotlinTypeName() == targetBase
                }
        if (picked != null) {
            val (fnName, spec) = picked
            val explicitTypeSyns = parsedTarget.typeArgs.mapNotNull(::renderedKotlinTypeToSynType)
            if (explicitTypeSyns.size == parsedTarget.typeArgs.size) {
                val combinedSig = spec.sig.copy(generics = mergeGenerics(spec.implGenerics, spec.sig.generics))
                val witnessArgs =
                    resolveForwardedWitnessArgsForSignature(
                        calleeSig = combinedSig,
                        calleeBlock = spec.block,
                        explicitTypeArgs = explicitTypeSyns,
                        renderedExistingArgs = emptyList(),
                        selfTypeName = null,
                        expectedReturnRenderedType = targetTy,
                    )
                val nsPrefix = currentNamespacePrefix()
                val fnCall =
                    if (nsPrefix != null && spec.sourceSubpkg != currentSubpackageString()) {
                        val targetPkg = if (spec.sourceSubpkg.isEmpty()) nsPrefix else "$nsPrefix.${spec.sourceSubpkg}"
                        bindOrQualifyResolvedCrossSymbol("$targetPkg.$fnName")
                    } else {
                        fnName
                    }
                return "$fnCall(${witnessArgs.joinToString(", ")})"
            }
        }
    }
    if (targetBase.isNotEmpty() &&
        targetBase !in setOf("Any", "RustAny", "Unit", "Nothing") &&
        targetBase !in activeTypeParamNames
    ) {
        val isQualifiedTarget = parsedTarget != null && '.' in parsedTarget.headPath
        val companionDefaultTarget =
            (
                if (!isQualifiedTarget) {
                    sameFileUniqueImplMethod(targetBase, "default")
                        ?.takeIf {
                            !it.first.sig.hasSelfReceiver() &&
                                it.first.sig.inputs
                                    .isEmpty()
                        }?.let { Triple(it.first.sig, it.first.block, it.second) }
                } else {
                    null
                }
            )
                ?: CrateFnAstRegistry
                    .lookupMethod(headerContext.crateFnAstRegistryKey, targetBase, "default")
                    ?.takeIf { !it.first.hasSelfReceiver() && it.first.inputs.isEmpty() }
        if (companionDefaultTarget != null && parsedTarget != null) {
            val explicitTypeSyns = parsedTarget.typeArgs.mapNotNull(::renderedKotlinTypeToSynType)
            val implTpCount =
                companionDefaultTarget.third.params
                    .toList()
                    .count { it is GenericParam.TypeParam }
            val witnessArgs =
                if (explicitTypeSyns.size == parsedTarget.typeArgs.size &&
                    (implTpCount == 0 || implTpCount == explicitTypeSyns.size)
                ) {
                    val combinedSig =
                        companionDefaultTarget.first.copy(
                            generics = mergeGenerics(companionDefaultTarget.third, companionDefaultTarget.first.generics),
                        )
                    resolveForwardedWitnessArgsForSignature(
                        calleeSig = combinedSig,
                        calleeBlock = companionDefaultTarget.second,
                        explicitTypeArgs = explicitTypeSyns,
                        renderedExistingArgs = emptyList(),
                        selfTypeName = targetBase,
                        expectedReturnRenderedType = targetTy,
                    )
                } else if (isQualifiedTarget) {
                    val allocDefaultWitness =
                        parsedTarget.typeArgs.lastOrNull()?.trim()?.let { lastArg ->
                            currentTypeParamWitnessCalls[lastArg to "default"]
                        }
                    listOfNotNull(allocDefaultWitness)
                } else {
                    emptyList()
                }
            if (witnessArgs.isNotEmpty() || '.' in parsedTarget.headPath) {
                val ownerPrefix = parsedTarget.headPath.ifEmpty { targetBase }
                return "$ownerPrefix.default(${witnessArgs.joinToString(", ")})"
            }
        } else if (isQualifiedTarget) {
            val allocDefaultWitness =
                parsedTarget.typeArgs.lastOrNull()?.trim()?.let { lastArg ->
                    currentTypeParamWitnessCalls[lastArg to "default"]
                }
            if (allocDefaultWitness != null) {
                val ownerPrefix = parsedTarget.headPath.ifEmpty { targetBase }
                return "$ownerPrefix.default($allocDefaultWitness)"
            }
        }
    }
    val init = defaultOfType(targetTy)
    val qualifiedOwnerPrefix = parsedTarget?.headPath?.takeIf { it.isNotEmpty() } ?: targetBase
    return when {
        init != "null as $targetTy" &&
            init != "$targetTy()" &&
            init in setOf("ArrayDeque()", "I128()", "U128()", "F16()", "F128()") -> init
        init != "null as $targetTy" &&
            init != "$targetTy()" &&
            !init.startsWith("$targetTy(") -> init
        targetBase.isNotEmpty() &&
            targetBase !in setOf("Any", "RustAny", "Unit", "Nothing") &&
            targetBase !in activeTypeParamNames &&
            (
                targetBase in inspector.declaredTypeNames ||
                    targetBase in headerContext.crateSymbolSubpackages ||
                    headerContext.externalCrateSymbolPackages
                        .values
                        .any { targetBase in it }
            ) -> "$qualifiedOwnerPrefix.default()"
        else -> rawCalleeFallback?.let { "$it()" }
    }
}

private object DefaultTraitCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        if (ctx.nonUnitArgs.isNotEmpty() ||
            (!ctx.matchesCalleeOrSuffix("Default.default") && ctx.callee !in setOf("Pair.default", "Triple.default", "List.default"))
        ) {
            return null
        }
        val emitter = ctx.emitter
        val expectedTarget = emitter.currentExpectedParseTargetType?.trim()?.takeIf { it.isNotEmpty() }
        if (expectedTarget != null) {
            emitter.currentTypeParamWitnessCalls[expectedTarget to "default"]?.let { return "$it()" }
            if (expectedTarget.headKotlinTypePath() !in emitter.activeTypeParamNames) {
                emitter.resolveDefaultTraitExpr(expectedTarget, null)?.let { resolved ->
                    if (resolved != "Default.default()") return resolved
                }
            }
        }
        if (expectedTarget == null || expectedTarget.headKotlinTypePath() in emitter.activeTypeParamNames) {
            emitter.currentTypeParamWitnessCalls["*" to "default"]?.let { return "$it()" }
        }
        val targetTy = expectedTarget ?: emitter.currentEnclosingReturnRenderedType
        return emitter.resolveDefaultTraitExpr(targetTy, ctx.callee) ?: "${ctx.callee}()"
    }
}

private object MemTakeCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        if (ctx.nonUnitArgs.size != 1) return null
        val emitter = ctx.emitter
        val segs =
            ctx.plainFuncPath
                ?.takeIf { it.qself == null }
                ?.path
                ?.segments
                ?.toList()
                .orEmpty()
        if (segs.lastOrNull()?.cleanIdent() != "take") return null
        val importedPkg = emitter.importedSimpleNameToPkg["take"]
        val resolvedBinding = emitter.scopeBuilder.resolveModuleBinding("take")?.importedPath
        val isMemTake =
            (segs.size >= 2 && segs[segs.lastIndex - 1].cleanIdent() == "mem") ||
                (
                    segs.size == 1 &&
                        ctx.calleeBase == "take" &&
                        (
                            importedPkg?.let { it.endsWith(".core.mem") || it.endsWith(".mem") || it == "mem" } == true ||
                                resolvedBinding?.let { it.endsWith(".mem.take") || it == "mem.take" } == true ||
                                emitter.extraTypePathImports.any { it.endsWith(".core.mem.take") || it.endsWith(".mem.take") } ||
                                emitter.headerContext.packageName?.endsWith(".core.mem") == true
                        )
                )
        if (!isMemTake) return null
        val rawArg0 = ctx.nonUnitArgs[0]
        val inferredRaw =
            emitter.inferExprRenderedType(rawArg0, ctx.selfTypeName)
                ?: (emitter.unwrapParenOrGroupExpr(rawArg0) as? Expr.Reference)?.let {
                    emitter.inferExprRenderedType(it.expr, ctx.selfTypeName)
                }
        val unwrappedArgTy =
            inferredRaw
                ?.let { mutableReferencePointeeType(it) ?: it }
                ?.removeSuffix("?")
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != "Any" && it != "Unit" }
                ?: return null
        val witnessDefaultFn = emitter.currentTypeParamWitnessCalls[unwrappedArgTy to "default"]
        val directDefaultExpr =
            if (witnessDefaultFn == null) {
                when (unwrappedArgTy) {
                    "Byte" -> "0.toByte()"
                    "Short" -> "0.toShort()"
                    "UByte" -> "0u.toUByte()"
                    "UShort" -> "0u.toUShort()"
                    else -> emitter.resolveDefaultTraitExpr(unwrappedArgTy)
                }
            } else {
                null
            }
        val defaultArg = witnessDefaultFn ?: directDefaultExpr?.let { "{ $it }" } ?: return null
        val mutRefTarget =
            (emitter.unwrapParenOrGroupExpr(rawArg0) as? Expr.Reference)
                ?.takeIf { it.mutability != null }
                ?.expr
                ?.let(emitter::unwrapParenOrGroupExpr)
        val isSimpleAssignablePlace =
            mutRefTarget is Expr.Path ||
                (
                    mutRefTarget is Expr.Field &&
                        emitter.unwrapParenOrGroupExpr(mutRefTarget.base).let { b ->
                            b is Expr.Path || b is Expr.Field
                        }
                )
        if (isSimpleAssignablePlace) {
            val renderedPlace = emitter.renderExpr(mutRefTarget, ctx.indent, ctx.selfTypeName)
            val resetValue = witnessDefaultFn?.let { "$it()" } ?: directDefaultExpr
            val placeTy = emitter.inferExprRenderedType(mutRefTarget, ctx.selfTypeName)
            if (resetValue != null && mutableReferencePointeeType(placeTy) != null) {
                return "($renderedPlace.read()).also { $renderedPlace.write($resetValue) }"
            }
            if (resetValue != null && !renderedPlace.startsWith("MutRef(") && !renderedPlace.startsWith("RustMutableReference(")) {
                return "($renderedPlace).also { $renderedPlace = $resetValue }"
            }
        }
        val renderedArg0 = ctx.renderArg(0)
        val resetValue = witnessDefaultFn?.let { "$it()" } ?: directDefaultExpr
        if (resetValue != null && mutableReferencePointeeType(emitter.inferExprRenderedType(rawArg0, ctx.selfTypeName)) != null) {
            return if (emitter.isSideEffectFreeExpr(rawArg0)) {
                "(($renderedArg0).read()).also { ($renderedArg0).write($resetValue) }"
            } else {
                val refTmp = "takeRef${emitter.closureLabelCounter++}"
                "run { val $refTmp = $renderedArg0; ($refTmp.read()).also { $refTmp.write($resetValue) } }"
            }
        }
        return "${ctx.callee}($renderedArg0, $defaultArg)"
    }
}

private object MemReplaceCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        if (ctx.nonUnitArgs.size != 2) return null
        val emitter = ctx.emitter
        val segs =
            ctx.plainFuncPath
                ?.takeIf { it.qself == null }
                ?.path
                ?.segments
                ?.toList()
                .orEmpty()
        if (segs.lastOrNull()?.cleanIdent() != "replace") return null
        val importedPkg = emitter.importedSimpleNameToPkg["replace"]
        val resolvedBinding = emitter.scopeBuilder.resolveModuleBinding("replace")?.importedPath
        val isMemReplace =
            (segs.size >= 2 && segs[segs.lastIndex - 1].cleanIdent() == "mem") ||
                (
                    segs.size == 1 &&
                        ctx.calleeBase == "replace" &&
                        (
                            importedPkg?.let { it.endsWith(".core.mem") || it.endsWith(".mem") || it == "mem" } == true ||
                                resolvedBinding?.let { it.endsWith(".mem.replace") || it == "mem.replace" } == true ||
                                emitter.extraTypePathImports.any { it.endsWith(".core.mem.replace") || it.endsWith(".mem.replace") } ||
                                emitter.headerContext.packageName?.endsWith(".core.mem") == true
                        )
                )
        if (!isMemReplace) return null
        val rawArg0 = ctx.nonUnitArgs[0]
        val mutRefTarget =
            (emitter.unwrapParenOrGroupExpr(rawArg0) as? Expr.Reference)
                ?.takeIf { it.mutability != null }
                ?.expr
                ?.let(emitter::unwrapParenOrGroupExpr)
                ?: return null
        val isSimpleAssignablePlace =
            mutRefTarget is Expr.Path ||
                (
                    mutRefTarget is Expr.Field &&
                        emitter.unwrapParenOrGroupExpr(mutRefTarget.base).let { b ->
                            b is Expr.Path || b is Expr.Field
                        }
                )
        if (!isSimpleAssignablePlace) return null
        val renderedPlace = emitter.renderExpr(mutRefTarget, ctx.indent, ctx.selfTypeName)
        if (renderedPlace.startsWith("MutRef(") || renderedPlace.startsWith("RustMutableReference(")) return null
        val placeTy = emitter.inferExprRenderedType(mutRefTarget, ctx.selfTypeName)?.trim()
        val placeKind = placeTy?.removeSuffix("?")?.trim()?.let(emitter::resolveNumericKind)
        val renderedNewVal =
            emitter.withExpectedTargetAndKind(placeTy ?: emitter.currentExpectedParseTargetType, placeKind) {
                emitter.renderExpr(ctx.nonUnitArgs[1], ctx.indent, ctx.selfTypeName)
            }
        return "($renderedPlace).also { $renderedPlace = $renderedNewVal }"
    }
}

private object MemSwapCallRule : CalleeDispatchRule() {
    private data class SwapPlace(
        val prep: String?,
        val readExpr: String,
        val writeExpr: (String) -> String,
    )

    override fun tryRender(ctx: CallLoweringContext): String? {
        if (ctx.nonUnitArgs.size != 2) return null
        val emitter = ctx.emitter
        val segs =
            ctx.plainFuncPath
                ?.takeIf { it.qself == null }
                ?.path
                ?.segments
                ?.toList()
                .orEmpty()
        if (segs.lastOrNull()?.cleanIdent() != "swap") return null
        val importedPkg = emitter.importedSimpleNameToPkg["swap"]
        val resolvedBinding = emitter.scopeBuilder.resolveModuleBinding("swap")?.importedPath
        val isMemSwap =
            (segs.size >= 2 && segs[segs.lastIndex - 1].cleanIdent() == "mem") ||
                (
                    segs.size == 1 &&
                        ctx.calleeBase == "swap" &&
                        (
                            importedPkg?.let { it.endsWith(".core.mem") || it.endsWith(".mem") || it == "mem" } == true ||
                                resolvedBinding?.let { it.endsWith(".mem.swap") || it == "mem.swap" } == true ||
                                emitter.extraTypePathImports.any { it.endsWith(".core.mem.swap") || it.endsWith(".mem.swap") } ||
                                emitter.headerContext.packageName?.endsWith(".core.mem") == true
                        )
                )
        if (!isMemSwap) return null

        fun resolveSwapPlace(rawArg: Expr, slotIdx: Int): SwapPlace? {
            val unwrapped = emitter.unwrapParenOrGroupExpr(rawArg)
            val unwrappedTy = emitter.inferExprRenderedType(unwrapped, ctx.selfTypeName)
            if (mutableReferencePointeeType(unwrappedTy) != null) {
                val renderedRef = emitter.renderExpr(unwrapped, ctx.indent, ctx.selfTypeName)
                val isSimpleRef = renderedRef.all { it.isLetterOrDigit() || it == '_' || it == '.' }
                return if (isSimpleRef) {
                    SwapPlace(null, "$renderedRef.read()", { v -> "$renderedRef.write($v)" })
                } else {
                    val refVar = "swapRef${emitter.closureLabelCounter++}_$slotIdx"
                    SwapPlace("val $refVar = $renderedRef", "$refVar.read()", { v -> "$refVar.write($v)" })
                }
            }
            val refExpr = unwrapped as? Expr.Reference ?: return null
            if (refExpr.mutability == null) return null
            val target = emitter.unwrapParenOrGroupExpr(refExpr.expr)
            if (target is Expr.Unary && target.op is UnOp.Deref) {
                val innerTy = emitter.inferExprRenderedType(target.expr, ctx.selfTypeName)
                if (mutableReferencePointeeType(innerTy) != null) {
                    val renderedRef = emitter.renderExpr(target.expr, ctx.indent, ctx.selfTypeName)
                    val isSimpleRef = renderedRef.all { it.isLetterOrDigit() || it == '_' || it == '.' }
                    return if (isSimpleRef) {
                        SwapPlace(null, "$renderedRef.read()", { v -> "$renderedRef.write($v)" })
                    } else {
                        val refVar = "swapRef${emitter.closureLabelCounter++}_$slotIdx"
                        SwapPlace("val $refVar = $renderedRef", "$refVar.read()", { v -> "$refVar.write($v)" })
                    }
                }
                return null
            }
            val isSimpleAssignablePlace =
                target is Expr.Path ||
                    (
                        target is Expr.Field &&
                            emitter.unwrapParenOrGroupExpr(target.base).let { b ->
                                b is Expr.Path || b is Expr.Field
                            }
                    )
            if (!isSimpleAssignablePlace) return null
            val renderedPlace = emitter.renderExpr(target, ctx.indent, ctx.selfTypeName)
            if (renderedPlace.startsWith("MutRef(") || renderedPlace.startsWith("RustMutableReference(")) return null
            return SwapPlace(null, renderedPlace, { v -> "$renderedPlace = $v" })
        }

        val left = resolveSwapPlace(ctx.nonUnitArgs[0], 0) ?: return null
        val right = resolveSwapPlace(ctx.nonUnitArgs[1], 1) ?: return null
        val tmp = "swapTmp${emitter.closureLabelCounter++}"
        val preps = listOfNotNull(left.prep, right.prep).joinToString("; ")
        val prepPrefix = if (preps.isEmpty()) "" else "$preps; "
        return "run { ${prepPrefix}val $tmp = ${left.readExpr}; ${left.writeExpr(right.readExpr)}; ${right.writeExpr(tmp)} }"
    }
}

private object KernelContainerFactoryCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val emitter = ctx.emitter
        val base = ctx.calleeBase
        val owner = base.substringBefore('.')
        val method = base.substringAfter('.', "")
        if (!emitter.headerContext.rawAbiMode &&
            owner in setOf("IoSlice", "IoSliceMut") &&
            method == "new" &&
            ctx.nonUnitArgs.size == 1 &&
            owner !in emitter.inspector.declaredTypeNames
        ) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.io.ioslice.$owner")
            val factory = if (owner == "IoSlice") "fromSliceRef" else "fromSliceMut"
            return "$owner.$factory(${ctx.renderArg(0)})"
        }
        if (owner !in setOf("Vec", "RawVec", "VecDeque") || owner in emitter.inspector.declaredTypeNames) return null
        if (method !in setOf("new", "withCapacity", "tryWithCapacity", "from", "default", "fromRawParts")) return null
        val customYamlOverride =
            activeRules().calleeRules.any { rule ->
                if (base !in rule.exactCallees) return@any false
                val renderedPreview = rule.action.render(lookup = { "" })
                !renderedPreview.startsWith("$owner.") && !renderedPreview.startsWith("fromVec")
            }
        if (customYamlOverride) return null

        val expectedContainerElem: String? =
            listOfNotNull(emitter.currentExpectedParseTargetType, emitter.currentEnclosingReturnRenderedType)
                .firstNotNullOfOrNull { raw ->
                    val unwrapped = rustResultOkPayloadType(raw.removeSuffix("?").trim()) ?: raw.removeSuffix("?").trim()
                    val parsed = unwrapped.asKotlinRenderedType() ?: return@firstNotNullOfOrNull null
                    if (parsed.simpleName == owner) parsed.typeArgs.firstOrNull()?.trim() else null
                }
        val explicitElem =
            ctx.callee
                .substringAfter('<', "")
                .takeIf { it.isNotEmpty() && ctx.callee.endsWith(">") }
                ?.let { rawArgs ->
                    KotlinTokenWalker.splitTopLevelCommaList(rawArgs.dropLast(1)).firstOrNull()?.trim()
                }
        val arg0Elem: String? =
            if (method == "from" && ctx.nonUnitArgs.size == 1) {
                val unwrappedArg0 = emitter.unwrapTransparentCastExpr(ctx.nonUnitArgs[0])
                val isStrArg =
                    (unwrappedArg0 as? Expr.Lit)?.lit is Lit.Str ||
                        emitter.inferExprRenderedType(unwrappedArg0, ctx.selfTypeName)?.removeSuffix("?")?.trim() == "String" ||
                        (
                            (unwrappedArg0 as? Expr.MethodCall)?.method?.toString()?.removePrefix("r#") == "to_string_lossy" &&
                                unwrappedArg0.args.isEmpty()
                        )
                if (isStrArg && owner == "Vec") return null
                val arg0Ty = emitter.inferExprRenderedType(unwrappedArg0, ctx.selfTypeName)?.removeSuffix("?")?.trim()
                arg0Ty?.let { emitter.extractIndexedElementRenderedType(it, ctx.selfTypeName) }
            } else {
                null
            }
        val elemTy =
            (explicitElem ?: (if (owner == "Vec") emitter.inferredVecElement(ctx.expr, ctx.selfTypeName) else null) ?: expectedContainerElem ?: arg0Elem)
                ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "Nothing", "*") && !emitter.hasOutOfScopeTypeNames(it) }
                ?: return null
        val elemLayout = emitter.resolveRenderedTypeLayoutExpr(elemTy)
        val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
        val inRawAlloc =
            emitter.headerContext.packageName?.let { it == allocNs || it.startsWith("$allocNs.") } == true &&
                owner in emitter.headerContext.crateSymbolSubpackages
        val externalRawAlloc = emitter.headerContext.externalCrateSymbolPackages["alloc"]?.containsKey(owner) == true
        val usesLayoutParam =
            if (!inRawAlloc && !externalRawAlloc) {
                true
            } else {
                val paramMap =
                    if (inRawAlloc) {
                        emitter.headerContext.crateFnParamSimpleTypes
                    } else {
                        emitter.headerContext.externalCrateFnParamSimpleTypes
                    }
                val expectedBaseArity =
                    when (method) {
                        "new", "default" -> 0
                        "fromRawParts" -> 3
                        else -> 1
                    }
                val matchingKey =
                    paramMap.keys.firstOrNull { k ->
                        val baseKey = k.substringBefore('#')
                        baseKey == "$owner.$method" || baseKey.endsWith(".$owner.$method")
                    }
                val scannedParams = matchingKey?.let { paramMap[it] }
                scannedParams == null || scannedParams.size > expectedBaseArity
            }
        val optLayoutArg = if (usesLayoutParam) elemLayout else ""
        val optTrailingLayout = if (usesLayoutParam) ", $elemLayout" else ""
        return when {
            owner == "Vec" && method == "new" && ctx.nonUnitArgs.isEmpty() -> {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.Vec")
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.new")
                "Vec.new<$elemTy>($optLayoutArg)"
            }
            owner == "Vec" && method == "default" && ctx.nonUnitArgs.isEmpty() -> {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.Vec")
                "Vec.default<$elemTy>($optLayoutArg)"
            }
            owner == "Vec" && method in setOf("withCapacity", "tryWithCapacity") && ctx.nonUnitArgs.size == 1 -> {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.Vec")
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.$method")
                val capArg = emitter.renderUsizeArgument(ctx.nonUnitArgs[0], ctx.renderArg(0), "Usize", ctx.indent, ctx.selfTypeName)
                "Vec.$method<$elemTy>($capArg$optTrailingLayout)"
            }
            owner == "Vec" && method == "from" && ctx.nonUnitArgs.size == 1 -> {
                val rawArg = ctx.renderArg(0)
                val argTy = emitter.comparedType(ctx.nonUnitArgs[0], rawArg, ctx.selfTypeName)
                if (!emitter.headerContext.rawAbiMode &&
                    (rawArg.trim().startsWith("Vec.from(") || argTy?.asKotlinRenderedType()?.simpleName == "Vec")
                ) {
                    return rawArg
                }
                if (!emitter.headerContext.rawAbiMode && argTy != null) {
                    val vecTarget = if (elemTy.isNotEmpty() && elemTy != "*") "Vec<$elemTy>" else "Vec<UByte>"
                    emitter.tryResolveStandaloneFromIntoCall(argTy, vecTarget, rawArg)?.let { return it }
                }
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.Vec")
                val coercedArg =
                    if (argTy != null && argTy in PRIMITIVE_ARRAY_TYPES && !rawArg.endsWith(".asList()")) {
                        "${emitter.atomicRecvExpr(ctx.nonUnitArgs[0], rawArg)}.asList()"
                    } else {
                        rawArg
                    }
                "Vec.from($coercedArg$optTrailingLayout)"
            }
            owner == "Vec" && method == "fromRawParts" && ctx.nonUnitArgs.size == 3 -> {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.Vec")
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.fromRawParts")
                val ptrArg = ctx.renderArg(0)
                val lenArg = emitter.renderUsizeArgument(ctx.nonUnitArgs[1], ctx.renderArg(1), "Usize", ctx.indent, ctx.selfTypeName)
                val capArg = emitter.renderUsizeArgument(ctx.nonUnitArgs[2], ctx.renderArg(2), "Usize", ctx.indent, ctx.selfTypeName)
                "Vec.fromRawParts<$elemTy>($ptrArg, $lenArg, $capArg$optTrailingLayout)"
            }
            owner == "RawVec" && method == "new" && ctx.nonUnitArgs.isEmpty() -> {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.rawvec.RawVec")
                "RawVec.new<$elemTy>($optLayoutArg)"
            }
            owner == "RawVec" && method == "withCapacity" && ctx.nonUnitArgs.size == 1 -> {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.rawvec.RawVec")
                val capArg = emitter.renderUsizeArgument(ctx.nonUnitArgs[0], ctx.renderArg(0), "Usize", ctx.indent, ctx.selfTypeName)
                "RawVec.withCapacity<$elemTy>($capArg$optTrailingLayout)"
            }
            owner == "VecDeque" && method == "new" && ctx.nonUnitArgs.isEmpty() -> {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.collections.vecdeque.VecDeque")
                "VecDeque.new<$elemTy>($optLayoutArg)"
            }
            owner == "VecDeque" && method == "withCapacity" && ctx.nonUnitArgs.size == 1 -> {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.collections.vecdeque.VecDeque")
                val capArg = emitter.renderUsizeArgument(ctx.nonUnitArgs[0], ctx.renderArg(0), "Usize", ctx.indent, ctx.selfTypeName)
                "VecDeque.withCapacity<$elemTy>($capArg$optTrailingLayout)"
            }
            else -> null
        }
    }
}

private object YamlCalleePatternDispatchRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? =
        tryRenderDeclarativeCalleeRules(
            ctx = ctx,
            rules = activeRules().calleeRules,
            callee = ctx.callee,
            calleeBase = ctx.calleeBase,
        )
}

private fun tryRenderDeclarativeCalleeRules(
    ctx: CallLoweringContext,
    rules: List<DeclarativeCalleePatternRule>,
    callee: String,
    calleeBase: String,
): String? {
    val emitter = ctx.emitter
    val argCount = ctx.nonUnitArgs.size
    val renderedArgs = arrayOfNulls<String>(argCount)
    val neutralArgs = arrayOfNulls<String>(argCount)
    val rawRenderedArgs = arrayOfNulls<String>(ctx.rawArgs.size)

    fun arg(idx: Int): String =
        renderedArgs[idx] ?: ctx.renderArg(idx).also { renderedArgs[idx] = it }

    fun neutralArg(idx: Int): String =
        neutralArgs[idx] ?: ctx.renderNeutralArg(ctx.nonUnitArgs[idx]).also { neutralArgs[idx] = it }

    fun rawArg(idx: Int): String =
        rawRenderedArgs[idx] ?: emitter.renderExpr(ctx.rawArgs[idx], ctx.indent, ctx.selfTypeName).also { rawRenderedArgs[idx] = it }

    fun checkGuard(guard: String): Boolean =
        when (guard) {
            "taggedCoreResult" -> emitter.usesTaggedCoreResult()
            "fmtStringBuilderArg0" ->
                argCount > 0 && emitter.isFmtStringBuilderReceiver(ctx.nonUnitArgs[0], neutralArg(0), ctx.selfTypeName)
            "noCalleeTypeArgs" -> '<' !in callee
            "strArg0" -> {
                if (argCount <= 0) {
                    false
                } else {
                    val unwrappedArg = emitter.unwrapTransparentCastExpr(ctx.nonUnitArgs[0])
                    (unwrappedArg as? Expr.Lit)?.lit is Lit.Str ||
                        emitter.inferExprRenderedType(unwrappedArg, ctx.selfTypeName)?.removeSuffix("?")?.trim() == "String" ||
                        (
                            (unwrappedArg as? Expr.MethodCall)?.method?.toString()?.removePrefix("r#") == "to_string_lossy" &&
                                unwrappedArg.args.isEmpty()
                        )
                }
            }
            "fmtArg1StringBuilder" ->
                argCount > 1 && emitter.isFmtStringBuilderReceiver(ctx.nonUnitArgs[1], neutralArg(1), ctx.selfTypeName)
            "fmtDisplayOwnedString" ->
                checkGuard("fmtArg1StringBuilder") &&
                    ctx.rawFuncPathSegs.lastOrNull() == "fmt" &&
                    emitter.sourceFormatterTraitName(ctx.rawFuncPathSegs.dropLast(1)) == "Display" &&
                    ctx.nonUnitArgs.firstOrNull()?.let { emitter.isRenderedRustOwnedString(emitter.inferExprRenderedType(it, ctx.selfTypeName)) } == true
            "fmtTraitMethodStrArg0" -> isFmtTraitMethodCallee(calleeBase) && checkGuard("strArg0") && checkGuard("fmtArg1StringBuilder")
            "fmtTraitMethod" -> isFmtTraitMethodCallee(calleeBase) && checkGuard("fmtArg1StringBuilder")
            "notPtrFromRawParts" -> ctx.rawFuncPathSegs.takeLast(2) !in setOf(listOf("ptr", "from_raw_parts"), listOf("ptr", "from_raw_parts_mut"))
            "isStdIterCall" ->
                ctx.rawFuncPathSegs.getOrNull(ctx.rawFuncPathSegs.size - 2)?.let { modSeg ->
                    modSeg == "iter" && modSeg !in emitter.inspector.localInlineModuleNames
                } ?: (
                    ctx.rawFuncPathSegs.size == 1 &&
                        emitter.isBareStdlibFunctionInScope(ctx.rawFuncPathSegs[0], setOf(".iter"))
                )
            else -> throw IllegalArgumentException("Unknown calleeGuard '$guard'")
        }

    for (rule in rules) {
        if (rule.matches(
                callee = callee,
                calleeBase = calleeBase,
                argCount = argCount,
                declaredTypeNames = emitter.inspector.declaredTypeNames,
                declaredTopLevelFnRawNames = emitter.inspector.declaredTopLevelFnRawNames,
                topLevelSignatureCounts = emitter.topLevelSignatureCounts,
                crateDeclaredTypes = emitter.headerContext.crateSymbolSubpackages.keys,
                guardPredicate = ::checkGuard,
            )
        ) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
            return rule.action.render(
                rawAbi = emitter.headerContext.rawAbiMode,
                finalClasses = emitter.headerContext.finalClasses,
                onImport = { CoreIntrinsicLowering.registerCoreImport(emitter, it) },
            ) { key ->
                when (key) {
                    "callee" -> callee
                    "turbofish" -> ctx.turbofishSuffix
                    "coreNs" -> coreNs
                    "allocNs" -> allocNs
                    "resName" -> emitter.sourceResultName()
                    "fmtErr" -> emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.fmt.Error")
                    "arg0" -> {
                        val baseArg0 = arg(0)
                        if (callee.endsWith("MaybeUninit.new") && ctx.nonUnitArgs.isNotEmpty()) {
                            val expectedElemTy =
                                emitter.resolveMaybeUninitElementRenderedType(ctx.expr, callee, ctx.selfTypeName)
                            val elemNumKind = emitter.resolveNumericKind(expectedElemTy.removeSuffix("?").trim())
                            if (elemNumKind != null) {
                                emitter.renderTypedNumericInitializer(ctx.nonUnitArgs[0], elemNumKind, ctx.indent, ctx.selfTypeName)
                            } else {
                                baseArg0
                            }
                        } else {
                            baseArg0
                        }
                    }
                    "arg1" -> arg(1)
                    "arg2" -> arg(2)
                    "rawArg0" -> rawArg(0)
                    "rawArg1" -> rawArg(1)
                    "rawArg2" -> rawArg(2)
                    "neutralArg0" -> neutralArg(0)
                    "neutralArg1" -> neutralArg(1)
                    "neutralAtom0" -> {
                        val n0 = neutralArg(0)
                        if (emitter.isAtomicPostfixReceiver(ctx.nonUnitArgs[0], n0)) n0 else "($n0)"
                    }
                    "arg0I32" -> emitter.coerceNumericArgIfNeeded(ctx.nonUnitArgs[0], arg(0), NumericKind.I32, ctx.selfTypeName)
                    "arg1I32" -> emitter.coerceNumericArgIfNeeded(ctx.nonUnitArgs[1], arg(1), NumericKind.I32, ctx.selfTypeName)
                    "arg0Usize" -> emitter.renderUsizeArgument(ctx.nonUnitArgs[0], arg(0), "Usize", ctx.indent, ctx.selfTypeName)
                    "arg1Usize" -> emitter.renderUsizeArgument(ctx.nonUnitArgs[1], arg(1), "Usize", ctx.indent, ctx.selfTypeName)
                    "arg0PointeeLayout" -> {
                        val rawPointeeLayout = emitter.resolveRawPointerPointeeLayout(ctx.nonUnitArgs[0], ctx.selfTypeName)
                        val expectedContainer =
                            (emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType)
                                ?.removeSuffix("?")
                                ?.trim()
                                ?.asKotlinRenderedType()
                        val expectedSliceElem = expectedContainer?.singleArgOf("List", "MutableList")?.trim()
                        val unwrappedArg0 = emitter.unwrapParenOrGroupExpr(ctx.nonUnitArgs[0])
                        val isUntypedCastCall =
                            unwrappedArg0 is Expr.MethodCall &&
                                unwrappedArg0.method.cleanIdent() == "cast" &&
                                unwrappedArg0.args.isEmpty() &&
                                unwrappedArg0.turbofish == null
                        when {
                            isUntypedCastCall &&
                                !expectedSliceElem.isNullOrEmpty() &&
                                expectedSliceElem !in setOf("Any", "Any?", "*", "Nothing") ->
                                emitter.resolveRenderedTypeLayoutExpr(expectedSliceElem)
                            expectedSliceElem != null &&
                                rawPointeeLayout == "PrimitiveLayouts.C_UCHAR" &&
                                expectedSliceElem == "UByte" ->
                                "PrimitiveLayouts.U8"
                            else -> rawPointeeLayout
                        }
                    }
                    "maybeUninitCallLayout" ->
                        emitter.uninitArrayLayout(ctx.expr, ctx.selfTypeName)
                            ?: emitter.resolveRenderedTypeLayoutExpr(
                                emitter.resolveMaybeUninitElementRenderedType(ctx.expr, callee, ctx.selfTypeName),
                            )
                    "maybeUninitArg0Layout" -> {
                        val elemTy =
                            emitter.inferExprRenderedType(ctx.nonUnitArgs[0], ctx.selfTypeName)?.takeIf { it.isNotEmpty() && it != "Any?" }
                                ?: emitter.resolveMaybeUninitElementRenderedType(ctx.expr, callee, ctx.selfTypeName)
                        emitter.resolveRenderedTypeLayoutExpr(elemTy)
                    }
                    "quotedSelfType" -> renderKotlinDoubleQuotedString(ctx.selfTypeName?.headKotlinTypePath() ?: "Any")
                    "nullPtrCtor" -> {
                        val wantMut =
                            "Mut" in calleeBase ||
                                "mut" in calleeBase ||
                                isMutRawPointerRenderedType(
                                    emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType,
                                )
                        if (wantMut) "MutPtr" else "ConstPtr"
                    }
                    "derefRefArg0" -> {
                        val innerArg = emitter.unwrapParenOrGroupExpr(ctx.nonUnitArgs[0])
                        val targetArg = if (innerArg is Expr.Reference) innerArg.expr else ctx.nonUnitArgs[0]
                        emitter.renderExpr(targetArg, ctx.indent, ctx.selfTypeName)
                    }
                    else -> null
                }
            }
        }
    }
    return null
}

private object ZeroedAndPaddingCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val emitter = ctx.emitter
        val cb = ctx.calleeBase
        val args = ctx.nonUnitArgs
        return when {
            args.isEmpty() && (cb == "zeroed" || ctx.matchesCalleeOrSuffix("mem.zeroed")) ->
                renderMemZeroedCall(emitter)
            args.isEmpty() && ctx.matchesCalleeOrSuffix("Padding.uninit") -> {
                val target = emitter.currentExpectedParseTargetType?.trim()?.removeSuffix("?")
                when {
                    target in PRIMITIVE_ARRAY_TYPES -> "$target(0)"
                    target?.startsWith("RustArray<") == true && target.endsWith(">") -> {
                        val elemTy = target.removePrefix("RustArray<").removeSuffix(">").trim()
                        val layoutExpr = emitter.resolveRustArrayElementLayoutExpr(null, elemTy, ctx.selfTypeName)
                        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.array.RustArray")
                        "RustArray.zeroed(0, $layoutExpr)"
                    }
                    target?.startsWith("MutableList<") == true -> "mutableListOf()"
                    target?.startsWith("List<") == true -> "emptyList()"
                    else -> emitter.renderIntLiteral("0", "")
                }
            }
            args.size == 1 && ctx.matchesCalleeOrSuffix("Padding.new") ->
                if (emitter.currentExpectedParseTargetType != null && emitter.currentExpectedParseTargetType in PRIMITIVE_ARRAY_TYPES) {
                    emitter.renderStructPrimitiveArrayFieldInit(args[0], emitter.currentExpectedParseTargetType!!, ctx.indent, ctx.selfTypeName)
                } else {
                    emitter.renderTypedNumericInitializer(args[0], emitter.currentExpectedNumericKind, ctx.indent, ctx.selfTypeName)
                }
            else -> null
        }
    }

    private fun renderMemZeroedCall(emitter: KotlinJ2KEmitter): String {
        if (emitter.headerContext.rawAbiMode) {
            val retT = emitter.currentEnclosingReturnRenderedType
            return if (retT != null) emitter.renderFallbackDefaultForRenderedType(retT) else "0L"
        }
        val rawCandidate = emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType
        val targetType = rawCandidate?.trim()?.removeSuffix("?")?.takeIf { it.isNotEmpty() && it != "Any" && it != "Unit" } ?: return "null"
        val fallback = emitter.renderFallbackDefaultForRenderedType(targetType)
        if (!fallback.startsWith("null as ") && fallback != "null" && !fallback.startsWith("error(")) {
            return fallback
        }
        val baseSimple = targetType.simpleKotlinTypeName()
        val impPkg = emitter.importedSimpleNameToPkg[baseSimple]
        val libcNs = FfiInteropCollector.resolveLibcNamespace(emitter.headerContext)
        val structDecl = emitter.sameFileUniqueSimpleStruct(baseSimple)
        val computedLayout = structDecl?.let { StructLayoutComputer.computeStructLayout(it, emitter) }
        val isExternalFfiStruct =
            (targetType.startsWith("$libcNs.") || impPkg == libcNs || impPkg?.startsWith("$libcNs.") == true) ||
                impPkg?.contains(".libc") == true ||
                impPkg?.contains(".wasip1") == true ||
                impPkg?.contains(".windowssys") == true ||
                targetType in emitter.inspector.declaredTypeNames ||
                computedLayout?.requiredTypeLayoutParams?.isNotEmpty() == false
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        return when {
            computedLayout != null && computedLayout.requiredTypeLayoutParams.isEmpty() ->
                CoreIntrinsicLowering.renderZeroedLayoutReadExpression("$baseSimple.typeLayout()", "$coreNs.intrinsics", emitter)
            isExternalFfiStruct && '<' !in targetType -> "$targetType()"
            else -> {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.maybeuninit.MaybeUninit")
                "MaybeUninit.zeroed(${emitter.resolveRenderedTypeLayoutExpr(targetType)}).assumeInit()"
            }
        }
    }
}

private object OptionAndResultCtorCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val emitter = ctx.emitter
        val callee = ctx.callee
        val args = ctx.nonUnitArgs
        if (callee in setOf("Some", "Option.Some", "RustOption.Some") &&
            "Some" !in emitter.inspector.declaredTypeNames &&
            !emitter.hasDeclaredOptionEnum()
        ) {
            if (args.size == 1) {
                if (emitter.shouldRenderTaggedOptionSome(ctx.expr, args[0], ctx.selfTypeName)) {
                    return emitter.renderTaggedOptionSomeConstructor(ctx.expr, args[0], ctx.indent, ctx.selfTypeName)
                }
                val expectedOpt =
                    emitter.currentExpectedParseTargetType?.takeIf { it.endsWith("?") }?.removeSuffix("?")
                        ?: if (emitter.callArgumentNestingDepth == 0) {
                            emitter.currentEnclosingReturnRenderedType?.takeIf { it.endsWith("?") }?.removeSuffix("?")
                        } else {
                            null
                        }
                val optKind = expectedOpt?.let(emitter::resolveNumericKind) ?: emitter.currentExpectedNumericKind
                val savedParseTarget = emitter.currentExpectedParseTargetType
                emitter.currentExpectedParseTargetType = savedParseTarget?.removeSuffix("?")
                return try {
                    emitter.renderTypedNumericInitializer(args[0], optKind, ctx.indent, ctx.selfTypeName)
                } finally {
                    emitter.currentExpectedParseTargetType = savedParseTarget
                }
            }
            if (ctx.rawArgs.size == 1 && args.isEmpty()) {
                return if (taggedOptionPayloadType(emitter.currentExpectedParseTargetType) != null) {
                    "${emitter.sourceOptionName()}.Some(Unit)"
                } else {
                    "Unit"
                }
            }
        }
        val calleeTail = callee.substringAfterLast('.')
        if (callee in setOf("Ok", "Result.Ok", "RustResult.Ok", "Err", "Result.Err", "RustResult.Err") &&
            !emitter.hasDeclaredResultEnum() &&
            calleeTail !in emitter.inspector.declaredTypeNames &&
            ctx.rawArgs.size == 1
        ) {
            return emitter.renderSourceResultConstructor(ctx.expr, calleeTail, ctx.indent, ctx.selfTypeName)
        }
        if ((callee == "Ok" || callee.endsWith(".Ok")) && ctx.rawArgs.size == 1 && args.isEmpty()) {
            val returnsUnit =
                emitter.currentEnclosingReturnsFmtResult && emitter.currentExpectedParseTargetType == null
            return if (returnsUnit) "Unit" else "$callee(Unit)"
        }
        return null
    }
}

private object StdlibCollectionFactoryCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val args = ctx.nonUnitArgs
        if (args.size != 1) return null
        val emitter = ctx.emitter
        val cb = ctx.calleeBase
        if (cb == "HashMap.from" && "HashMap" !in emitter.inspector.declaredTypeNames) {
            return renderMapFromArg(ctx, args[0])
        }
        if (cb == "HashSet.from" && "HashSet" !in emitter.inspector.declaredTypeNames) {
            val arrExpr = emitter.unwrapParenOrGroupExpr(args[0]) as? Expr.Array
            return if (arrExpr != null) {
                val elems = arrExpr.elems.toList().joinToString(", ") { emitter.renderExpr(it, ctx.indent, ctx.selfTypeName) }
                "mutableSetOf${ctx.turbofishSuffix}($elems)"
            } else {
                "(${ctx.renderArg(0)}).toMutableSet()"
            }
        }
        return null
    }

    private fun renderMapFromArg(ctx: CallLoweringContext, argExpr: Expr): String {
        val emitter = ctx.emitter
        val arrExpr = emitter.unwrapParenOrGroupExpr(argExpr) as? Expr.Array
        val arrElems = arrExpr?.elems?.toList()
        val pairEntries =
            arrElems?.mapNotNull { elem ->
                val tup = emitter.unwrapParenOrGroupExpr(elem) as? Expr.Tuple
                val parts = tup?.elems?.toList().orEmpty()
                if (parts.size == 2) parts[0] to parts[1] else null
            }
        if (arrElems != null && pairEntries != null && pairEntries.size == arrElems.size) {
            val entries =
                pairEntries.joinToString(", ") { (kExpr, vExpr) ->
                    "${emitter.renderExpr(kExpr, ctx.indent, ctx.selfTypeName)} to ${emitter.renderExpr(vExpr, ctx.indent, ctx.selfTypeName)}"
                }
            return "mutableMapOf${ctx.turbofishSuffix}($entries)"
        }
        return "(${ctx.renderArg(0)}).toMap(LinkedHashMap())"
    }
}

private object ScalarCharConversionCallRule : CalleeDispatchRule() {
    /** The integer type behind the owner of `Limb::from`, where `Limb` is another name for it. */
    private fun aliasedIntegerOwner(emitter: KotlinJ2KEmitter, callee: String): String? {
        val owner = callee.removeSuffix(".from").takeIf { it != callee && '.' !in it } ?: return null
        val kind = emitter.aliasedPrimitiveKind(owner)?.takeIf { it.isIntegerNumericKind() } ?: return null
        return emitter.numericKindToPureTypeName(kind)
    }

    override fun tryRender(ctx: CallLoweringContext): String? {
        val emitter = ctx.emitter
        if (ctx.nonUnitArgs.size != 1) return null
        val arg0 = ctx.nonUnitArgs[0]
        val cb = ctx.calleeBase
        val argRenderedTy = emitter.inferExprRenderedType(arg0, ctx.selfTypeName)?.removeSuffix("?")?.trim()
        val primitiveFromTarget =
            when (cb) {
                "Byte.from" -> "Byte"
                "Short.from" -> "Short"
                "Int.from" -> "Int"
                "Long.from" -> "Long"
                "UByte.from" -> "UByte"
                "UShort.from" -> "UShort"
                "UInt.from" -> "UInt"
                "ULong.from" -> "ULong"
                "Isize.from" -> "Isize"
                "Usize.from" -> "Usize"
                "Float.from" -> "Float"
                "Double.from" -> "Double"
                else -> aliasedIntegerOwner(emitter, cb)
            }
        if (primitiveFromTarget != null) {
            val argKind = emitter.inferExprNumericKind(arg0, ctx.selfTypeName) ?: argRenderedTy?.let(emitter::resolveNumericKind)
            if (argKind != null || argRenderedTy == "Boolean") {
                val rendered =
                    if (argKind != null) {
                        emitter.renderTypedNumericInitializer(arg0, argKind, ctx.indent, ctx.selfTypeName)
                    } else {
                        ctx.renderArg(0)
                    }
                val argAtom = if (emitter.isAtomicPostfixReceiver(arg0, rendered)) rendered else "($rendered)"
                return if (argRenderedTy == "Boolean") {
                    val oneLit = emitter.convertNumericReceiver("1", primitiveFromTarget, NumericKind.I32)
                    val zeroLit = emitter.convertNumericReceiver("0", primitiveFromTarget, NumericKind.I32)
                    "(if ($rendered) $oneLit else $zeroLit)"
                } else {
                    emitter.convertNumericReceiver(argAtom, primitiveFromTarget, argKind)
                }
            }
        }
        val cbParts = cb.split('.')
        if (cbParts.size == 2 && cbParts[1] == "tryFrom" && cbParts[0] in COMPANION_CONVERT_PRIMITIVES) {
            val targetKind = emitter.resolveNumericKind(cbParts[0])
            val argKind =
                emitter.inferExprNumericKind(arg0, ctx.selfTypeName)
                    ?: (emitter.unwrapParenOrGroupExpr(arg0) as? Expr.MethodCall)
                        ?.takeIf { it.method.cleanIdent() == "get" && it.args.isEmpty() }
                        ?.let { getCall ->
                            emitter
                                .inferExprRenderedType(getCall.receiver, ctx.selfTypeName)
                                ?.removeSuffix("?")
                                ?.trim()
                                ?.asKotlinRenderedType()
                                ?.takeIf { it.headPath.simpleKotlinTypeName() == "NonZero" }
                                ?.typeArgs
                                ?.firstOrNull()
                                ?.let(emitter::resolveNumericKind)
                        }
            if (targetKind != null && argKind == targetKind) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                if (emitter.usesTaggedCoreResult()) {
                    val resName = emitter.sourceResultName()
                    return "$resName.Ok<${cbParts[0]}, Nothing>(${ctx.renderArg(0)})"
                }
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.result.Result")
                return "Result.Ok<${cbParts[0]}, Nothing>(${ctx.renderArg(0)})"
            }
        }
        if (!emitter.headerContext.scalarChar) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            if ("Char" !in emitter.inspector.declaredTypeNames &&
                emitter.headerContext.packageName != "$coreNs.char"
            ) {
                if (cb == "Char.fromU32Unchecked") {
                    val u32Arg = emitter.renderTypedNumericInitializer(arg0, NumericKind.U32, ctx.indent, ctx.selfTypeName)
                    val argAtom = if (emitter.isAtomicPostfixReceiver(arg0, u32Arg)) u32Arg else "($u32Arg)"
                    return "$argAtom.toInt().toChar()"
                }
                if (cb == "Char.from" && emitter.inferExprNumericKind(arg0, ctx.selfTypeName) == NumericKind.U8) {
                    val u8Arg = ctx.renderArg(0)
                    val argAtom = if (emitter.isAtomicPostfixReceiver(arg0, u8Arg)) u8Arg else "($u8Arg)"
                    return "$argAtom.toInt().toChar()"
                }
            }
            return null
        }
        if ("Char" !in emitter.inspector.declaredTypeNames && "RustChar" !in emitter.inspector.declaredTypeNames) {
            val charMethod =
                when (cb) {
                    "Char.fromU32", "RustChar.fromU32" -> "fromU32"
                    "Char.fromU32Unchecked", "RustChar.fromU32Unchecked" -> "fromU32Unchecked"
                    "Char.from", "RustChar.from" -> "from"
                    "Char.tryFrom", "RustChar.tryFrom" -> "tryFrom"
                    else -> null
                }
            if (charMethod != null) {
                emitter.usesRustChar = true
                return when (charMethod) {
                    "fromU32", "fromU32Unchecked" ->
                        "RustChar.$charMethod(${emitter.renderTypedNumericInitializer(arg0, NumericKind.U32, ctx.indent, ctx.selfTypeName)})"
                    "from" ->
                        "RustChar.fromU32Unchecked(${emitter.renderTypedNumericInitializer(arg0, NumericKind.U32, ctx.indent, ctx.selfTypeName)})"
                    else -> {
                        val isU8 = emitter.inferExprNumericKind(arg0, ctx.selfTypeName) == NumericKind.U8
                        val targetKind = if (isU8) NumericKind.U8 else NumericKind.U32
                        "RustChar.tryFrom(${emitter.renderTypedNumericInitializer(arg0, targetKind, ctx.indent, ctx.selfTypeName)})"
                    }
                }
            }
        }
        if (cb == "UInt.from" &&
            (argRenderedTy?.let(emitter::isRuntimeRustCharType) == true || (emitter.unwrapParenOrGroupExpr(arg0) as? Expr.Lit)?.lit is Lit.Char)
        ) {
            emitter.usesRustChar = true
            return "(${ctx.renderArg(0)}).value"
        }
        if (cb == "UByte.tryFrom" && argRenderedTy == "RustChar") {
            emitter.usesRustChar = true
            return "(${ctx.renderArg(0)}).tryToUByte()"
        }
        return null
    }
}

private object TransparentBoxNewCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        if (ctx.nonUnitArgs.size != 1) return null
        val segs = ctx.rawFuncPathSegs
        if (segs.size >= 2 &&
            segs[segs.lastIndex - 1] == "Box" &&
            segs.last() in setOf("new_uninit_in", "try_new_uninit_in") &&
            segs.dropLast(2).all { it in setOf("std", "alloc", "boxed") } &&
            "Box" !in ctx.emitter.inspector.declaredTypeNames
        ) {
            val emitter = ctx.emitter
            val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.boxed.Box")
            val ktMethod = rustFunctionIdentToKotlin(segs.last())
            val explicitTypeArgs =
                (
                    ctx.plainFuncPath
                        ?.path
                        ?.segments
                        ?.last()
                        ?.arguments as? PathArguments.AngleBracketed
                )?.args
                    ?.toList()
                    ?.filterIsInstance<GenericArgument.TypeArg>()
                    ?.map { emitter.renderType(it.type, ctx.selfTypeName) }
                    ?.takeIf { it.isNotEmpty() }
                    ?: run {
                        val candidateTarget =
                            emitter.currentExpectedParseTargetType
                                ?: emitter.currentEnclosingReturnRenderedType
                        val unwrapped =
                            candidateTarget?.trim()?.let { raw ->
                                rustResultOkPayloadType(raw) ?: raw
                            }
                        val parsedBox = unwrapped?.asKotlinRenderedType()?.takeIf { it.simpleName == "Box" }
                        val boxArgs = parsedBox?.typeArgs.orEmpty()
                        if (boxArgs.size == 2 && boxArgs.none { it.isBlank() || it == "*" || it == "Any?" }) {
                            val elemArg =
                                boxArgs[0]
                                    .asKotlinRenderedType()
                                    ?.takeIf { it.simpleName == "MaybeUninit" && it.typeArgs.size == 1 }
                                    ?.typeArgs
                                    ?.first()
                                    ?: boxArgs[0]
                            listOf(elemArg, boxArgs[1])
                        } else {
                            null
                        }
                    }
            val typeArgSuffix = explicitTypeArgs?.let { "<${it.joinToString(", ")}>" }.orEmpty()
            return "Box.$ktMethod$typeArgSuffix(${ctx.renderArg(0)})"
        }
        val isBoxNew =
            segs.size >= 2 &&
                segs[segs.lastIndex - 1] == "Box" &&
                segs.last() == "new" &&
                segs.dropLast(2).all { it in setOf("std", "alloc", "boxed") }
        if (!isBoxNew || "Box" in ctx.emitter.inspector.declaredTypeNames) return null
        val emitter = ctx.emitter
        val savedParseTarget = emitter.currentExpectedParseTargetType
        val savedReturnTarget = emitter.currentEnclosingReturnRenderedType
        val unwrappedParseTarget = savedParseTarget?.let(::unwrapBoxRenderedType)
        val unwrappedReturnTarget = savedReturnTarget?.let(::unwrapBoxRenderedType)
        emitter.currentExpectedParseTargetType = unwrappedParseTarget
        emitter.currentEnclosingReturnRenderedType = unwrappedReturnTarget
        return try {
            ctx.renderArg(0)
        } finally {
            emitter.currentExpectedParseTargetType = savedParseTarget
            emitter.currentEnclosingReturnRenderedType = savedReturnTarget
        }
    }

    private fun unwrapBoxRenderedType(ty: String): String {
        val trimmed = ty.trim()
        val isNullable = trimmed.endsWith("?")
        val clean = if (isNullable) trimmed.dropLast(1).trim() else trimmed
        val parsed = clean.asKotlinRenderedType() ?: return ty
        val inner = parsed.singleArgOf("Box") ?: return ty
        return if (isNullable && !inner.endsWith("?")) "$inner?" else inner
    }
}

private object RustManuallyDropCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val rawArg = ctx.rawArgs.singleOrNull() ?: return null
        val (owner, explicitPayload) = ctx.emitter.resolveRustManuallyDropConstructor(ctx.plainFuncPath) ?: return null
        val name = ctx.emitter.bindOrQualifyResolvedCrossSymbol(owner)
        val typeArgs = explicitPayload?.let { "<${ctx.emitter.renderType(it, ctx.selfTypeName)}>" }.orEmpty()
        return "$name.new$typeArgs(${ctx.emitter.renderExpr(rawArg, ctx.indent, ctx.selfTypeName)})"
    }
}

private object PrimitiveCmpMinMaxCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val emitter = ctx.emitter
        if (emitter.headerContext.rawAbiMode || ctx.rawArgs.size != 2) return null
        val base = ctx.calleeBase
        val isMin = base == "min" || base == "cmp.min" || base.endsWith(".cmp.min")
        val isMax = base == "max" || base == "cmp.max" || base.endsWith(".cmp.max")
        if (!isMin && !isMax) return null
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        if (emitter.headerContext.packageName == "$coreNs.cmp") return null
        val k0 = emitter.inferExprNumericKind(ctx.rawArgs[0], ctx.selfTypeName)
        val k1 = emitter.inferExprNumericKind(ctx.rawArgs[1], ctx.selfTypeName)
        val lit0 = (emitter.unwrapParenOrGroupExpr(ctx.rawArgs[0]) as? Expr.Lit)?.lit is Lit.Int
        val lit1 = (emitter.unwrapParenOrGroupExpr(ctx.rawArgs[1]) as? Expr.Lit)?.lit is Lit.Int
        if (k0 == null && k1 == null && !lit0 && !lit1) return null
        if (k0 in setOf(NumericKind.F16, NumericKind.F128) || k1 in setOf(NumericKind.F16, NumericKind.F128)) return null
        val helper = if (isMax) "maxOf" else "minOf"
        val a0 = emitter.renderExpr(ctx.rawArgs[0], ctx.indent, ctx.selfTypeName)
        val a1 = emitter.renderExpr(ctx.rawArgs[1], ctx.indent, ctx.selfTypeName)
        return "$helper($a0, $a1)"
    }
}

private object PhantomPointerDanglingCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val emitter = ctx.emitter
        if (emitter.headerContext.rawAbiMode || ctx.rawArgs.isNotEmpty()) return null
        val base = ctx.calleeBase
        if (base != "Unique.dangling") return null
        if ('<' in ctx.callee) return null
        val inferredT =
            emitter.currentExpectedParseTargetType
                ?.removeSuffix("?")
                ?.trim()
                ?.asKotlinRenderedType()
                ?.typeArgs
                ?.firstOrNull()
                ?.takeIf { it.isNotEmpty() && it != "*" }
                ?: "Any"
        return "${ctx.callee}<$inferredT>()"
    }
}

private object WrappingSaturatingLiteralCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val emitter = ctx.emitter
        if (emitter.headerContext.rawAbiMode || ctx.rawArgs.size != 1) return null
        val base = ctx.calleeBase
        if (base !in setOf("Wrapping", "Saturating")) return null
        val arg0 = ctx.rawArgs[0]
        val isLit =
            emitter.unwrapParenOrGroupExpr(arg0).let { u ->
                u is Expr.Lit || (u is Expr.Unary && u.op is UnOp.Neg && emitter.unwrapParenOrGroupExpr(u.expr) is Expr.Lit)
            }
        val argumentKind = if (isLit) null else emitter.inferExprNumericKind(arg0, ctx.selfTypeName) ?: return null
        val parsed =
            listOfNotNull(emitter.currentExpectedParseTargetType, emitter.currentEnclosingReturnRenderedType.takeIf { isLit })
                .mapNotNull { emitter.expandValueAlias(it.removeSuffix("?").trim()).asKotlinRenderedType() }
                .firstOrNull { it.simpleName == base }
                ?: return null
        val innerKind =
            parsed.typeArgs
                .firstOrNull()
                ?.trim()
                ?.let(emitter::resolveNumericKind) ?: return null
        // `Wrapping(LIMB_BITS - n)` for a `Wrapping<c::size_t>`: a `usize` in Rust, but another integer in Kotlin.
        if (argumentKind != null) {
            if (argumentKind == innerKind) return null
            return "${ctx.callee}(${emitter.convertNumericReceiver("(${emitter.renderExpr(arg0, ctx.indent, ctx.selfTypeName)})", emitter.numericKindToPureTypeName(innerKind), argumentKind)})"
        }
        val savedKind = emitter.currentExpectedNumericKind
        val renderedArg =
            try {
                emitter.currentExpectedNumericKind = innerKind
                emitter.renderExpr(arg0, ctx.indent, ctx.selfTypeName)
            } finally {
                emitter.currentExpectedNumericKind = savedKind
            }
        return "${ctx.callee}($renderedArg)"
    }
}

private object StdFromNumericCallRule : CalleeDispatchRule() {
    override fun tryRender(ctx: CallLoweringContext): String? {
        val emitter = ctx.emitter
        if (emitter.headerContext.rawAbiMode || ctx.rawArgs.size != 1) return null
        if (ctx.calleeBase != "From.from") return null
        val targetKind =
            emitter.currentExpectedNumericKind
                ?: emitter.currentExpectedParseTargetType
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.let(emitter::resolveNumericKind)
                ?: emitter.currentEnclosingReturnRenderedType?.removeSuffix("?")?.trim()?.let { ret ->
                    val parsed = ret.asKotlinRenderedType()
                    if (parsed?.simpleName == "NonZero") {
                        parsed.typeArgs
                            .firstOrNull()
                            ?.trim()
                            ?.let(emitter::resolveNumericKind)
                    } else {
                        emitter.resolveNumericKind(ret)
                    }
                }
                ?: return null
        val renderedArg = emitter.renderExpr(ctx.rawArgs[0], ctx.indent, ctx.selfTypeName)
        return emitter.coerceNumericArgIfNeeded(ctx.rawArgs[0], renderedArg, targetKind, ctx.selfTypeName)
    }
}

private val STDLIB_ATOMIC_COMPANION_NEW_OWNERS: Set<String> =
    setOf(
        "AtomicBool",
        "AtomicI8",
        "AtomicU8",
        "AtomicI16",
        "AtomicU16",
        "AtomicI32",
        "AtomicU32",
        "AtomicI64",
        "AtomicU64",
        "AtomicI128",
        "AtomicU128",
        "AtomicIsize",
        "AtomicUsize",
        "AtomicPtr",
    )

private val CALLEE_DISPATCH_RULES: List<CalleeDispatchRule> =
    listOf(
        DefaultTraitCallRule,
        MemTakeCallRule,
        MemReplaceCallRule,
        MemSwapCallRule,
        TransparentBoxNewCallRule,
        RustManuallyDropCallRule,
        PrimitiveCmpMinMaxCallRule,
        PhantomPointerDanglingCallRule,
        WrappingSaturatingLiteralCallRule,
        StdFromNumericCallRule,
        KernelContainerFactoryCallRule,
        YamlCalleePatternDispatchRule,
        ZeroedAndPaddingCallRule,
        OptionAndResultCtorCallRule,
        StdlibCollectionFactoryCallRule,
        ScalarCharConversionCallRule,
    )

/** `ULongArray(4) { i -> .. }` for `array::from_fn(|i| ..)`, whose length its type tells. */
private fun KotlinJ2KEmitter.renderArrayFromFunction(call: Expr.Call, indent: String, selfTypeName: String?): String? {
    val path = (unwrapParenOrGroupExpr(call.func) as? Expr.Path)?.takeIf { it.qself == null }?.path?.cleanIdentStrings() ?: return null
    val element = call.args.toList().singleOrNull()
    if (path.takeLast(2) != listOf("array", "from_fn") || element == null || headerContext.rawAbiMode) return null
    val type = expressionTypes?.typeOf(call) as? SynType.Array ?: return null
    val length = normalizeArrayLengthToIntExpr(renderTypedNumericInitializer(type.len, NumericKind.I32, indent, selfTypeName), type.len, selfTypeName)
    val elemRendered = renderType(type.elem, selfTypeName).trim()
    val layoutExpr = resolveRustArrayElementLayoutExpr(type.elem, elemRendered, selfTypeName)
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
    return "RustArray.allocate($length, $layoutExpr) ${countedFromInt(renderExpr(element, indent, selfTypeName))}"
}

internal fun KotlinJ2KEmitter.renderExprCall(expr: Expr.Call, indent: String, selfTypeName: String?): String {
    onRustNumber(expr, selfTypeName)?.let { return renderExpr(it, indent, selfTypeName) }
    renderArrayFromFunction(expr, indent, selfTypeName)?.let { return it }
    renderLeakedSlice(expr, indent, selfTypeName)?.let { return it }
    renderNonZeroTryFrom(expr, indent, selfTypeName)?.let { return it }
    val ctx = CallLoweringContext(this, expr, indent, selfTypeName)
    for (rule in PRE_CALLEE_CALL_RULES) {
        rule.tryRender(ctx)?.let { return it }
    }
    val unwrappedFunc = unwrapParenOrGroupExpr(expr.func)
    val effectiveFunc = if (unwrappedFunc is Expr.Path) unwrappedFunc else expr.func
    val rawCallee = renderCalleeExpr(effectiveFunc, indent, selfTypeName)
    ctx.callee = if (rawCallee.trim().startsWith("{") && rawCallee.trim().endsWith("}")) "($rawCallee)" else rawCallee
    for (rule in CALLEE_DISPATCH_RULES) {
        rule.tryRender(ctx)?.let { return it }
    }
    return ctx.renderStandardCall()
}

/** The type parameters of [owner]'s function [method] that Kotlin has none for: an `F: Fn(T) -> U` is written `(T) -> U`. */
private fun KotlinJ2KEmitter.functionTypeParams(owner: String, method: String): Set<String> {
    val (sig, _, generics) = CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, owner, method) ?: return emptySet()
    return listOf(generics, sig.generics)
        .flatMap { own -> own.parameterNames().filter { name -> own.boundsOf(name).any { it.lastCleanIdent() in FUNCTION_TRAITS } } }
        .mapTo(hashSetOf(), ::rustTypeIdentToKotlin)
}

private val FUNCTION_TRAITS = setOf("Fn", "FnMut", "FnOnce")

/** Whether a path gives all [count] types of the type whose function it names, as `BoxedLimbs::<L>::zero` does. */
private fun Expr.Path.tellsOwnerTypes(count: Int): Boolean {
    val owner =
        path.segments
            .toList()
            .dropLast(1)
            .lastOrNull() ?: return false
    val arguments = (owner.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
    val types = arguments.filterIsInstance<GenericArgument.TypeArg>().map { it.type }
    return types.size == count && types.none { it is SynType.Infer }
}

internal fun KotlinJ2KEmitter.renderPlaceOperation(expr: Expr.Call, indent: String, selfTypeName: String?): String? {
    val path = expr.func as? Expr.Path ?: return null
    if (path.qself != null || expr.args.size != 2) return null
    val rawSegs = path.path.segments.toList()
    val segments = rawSegs.map { it.ident.toString() }
    val operation = segments.lastOrNull()
    if (operation !in setOf("replace", "swap") || segments.size < 2) return null
    val module = segments[segments.lastIndex - 1]
    if (module !in setOf("mem", "ptr") || module in inspector.localInlineModuleNames) return null
    if (segments.dropLast(2).any { it !in setOf("crate", "core", "std") }) return null
    val args = expr.args.toList()
    val (receiver, fields) = borrowedPlaceProjection(args[0], selfTypeName, addressArgument = true) ?: return null
    val receiverText =
        "(${renderExpr(receiver, indent, selfTypeName)})" +
            fields.dropLast(1).joinToString(separator = "", transform = { ".$it" })
    val place = "placeReceiver.${fields.last()}"
    if (operation == "swap") {
        val (otherReceiver, otherFields) = borrowedPlaceProjection(args[1], selfTypeName, addressArgument = true) ?: return null
        val otherReceiverText =
            "(${renderExpr(otherReceiver, indent, selfTypeName)})" +
                otherFields.dropLast(1).joinToString(separator = "", transform = { ".$it" })
        val otherPlace = "placeOther.${otherFields.last()}"
        return "kotlin.Pair($receiverText, $otherReceiverText).let { (placeReceiver, placeOther) -> " +
            "val placePrevious = $place; $place = $otherPlace; $otherPlace = placePrevious }"
    }
    val valueText = renderExpr(args[1], indent, selfTypeName)
    return "kotlin.Pair($receiverText, $valueText).let { (placeReceiver, placeValue) -> " +
        "val placePrevious = $place; $place = placeValue; placePrevious }"
}

/** A proven address-of-storage accessor can escape as a Kotlin property reference.
 * This is deliberately narrower than raw-pointer lowering: no offset, allocation,
 * nullable address, or reinterpretation semantics are inferred here.
 */

internal fun KotlinJ2KEmitter.renderOptionalSynParseExpr(receiver: String, peekTok: String, innerTarget: String): String {
    val noneResult = "${sourceResultName()}.Ok(null)"
    val isSimpleReceiver = receiver.all { it.isLetterOrDigit() || it == '_' }
    return if (isSimpleReceiver) {
        "(if ($receiver.peek($peekTok)) $receiver.parse($innerTarget::parse) else $noneResult)"
    } else {
        "$receiver.let { s -> if (s.peek($peekTok)) s.parse($innerTarget::parse) else $noneResult }"
    }
}

internal fun KotlinJ2KEmitter.resolveOptionalSynParsePeekToken(innerTarget: String): String? {
    if (innerTarget.isEmpty() || !innerTarget.all { it.isLetterOrDigit() || it == '_' || it == '.' }) {
        return null
    }
    val rules = activeRules()
    rules.map("synOptionalParsePeekTokenAliases")[innerTarget]?.let { return it }
    if (innerTarget in rules.words("synSelfPeekingTokenClasses") ||
        innerTarget in SYN_PUNCT_TOKEN_CLASS_NAMES ||
        innerTarget in SYN_KEYWORD_TOKEN_CLASS_NAMES ||
        innerTarget.startsWith("token.") ||
        innerTarget.startsWith("kw.")
    ) {
        return innerTarget
    }
    return null
}

internal fun KotlinJ2KEmitter.resolvePrimitiveFromBytesSpec(expr: Expr.Call): Triple<String, String, Boolean>? {
    val funcPath = unwrapParenOrGroupExpr(expr.func) as? Expr.Path ?: return null
    val segs = funcPath.path.segments.toList()
    if (segs.isEmpty()) return null
    val lastSeg = segs.last()
    if (lastSeg.arguments !is PathArguments.None) return null
    val methodRaw = lastSeg.ident.toString().removePrefix("r#")
    val isBigEndian =
        when (methodRaw) {
            "from_be_bytes" -> true
            "from_le_bytes" -> false
            "from_ne_bytes" -> activeCfgProfile.targetEndian == "big"
            else -> return null
        }
    val ownerRaw =
        PrimitiveNumericOpCatalog.extractPrimitiveOwnerRawName(
            path = funcPath.path,
            qself = funcPath.qself,
            extraAllowedPrefixes = setOf("half"),
            requirePlainQSelfArgs = true,
        ) ?: segs.getOrNull(segs.size - 2)?.cleanIdent()?.takeIf { segs.size > 2 && aliasedPrimitiveKind(it) != null } ?: return null
    val primRaw = if (ownerRaw in PRIMITIVE_TYPE_NAMES) ownerRaw else rustPrimitivePathNameToKind(ownerRaw)?.let(::primitiveRawName) ?: ownerRaw
    val ktReturnType =
        when (primRaw) {
            "u8" -> "UByte"
            "i8" -> "Byte"
            "u16" -> "UShort"
            "i16" -> "Short"
            "u32" -> "UInt"
            "i32" -> "Int"
            "u64" -> "ULong"
            "i64" -> "Long"
            "f32" -> kotlinF32TypeName()
            "f64" -> "Double"
            "f16", "F16" -> "F16"
            "f128", "F128" -> "F128"
            "u128", "U128" -> "U128"
            "i128", "I128" -> "I128"
            "usize" -> numericKindToPureTypeName(resolvePointerSizedNumericKind(signed = false))
            "isize" -> numericKindToPureTypeName(resolvePointerSizedNumericKind(signed = true))
            else -> return null
        }
    return Triple(primRaw, ktReturnType, isBigEndian)
}

internal fun KotlinJ2KEmitter.renderPrimitiveFromBytesCall(
    expr: Expr.Call,
    argExpr: Expr,
    indent: String,
    selfTypeName: String?,
): String? {
    val (primRaw, _, isBigEndian) = resolvePrimitiveFromBytesSpec(expr) ?: return null
    val savedParseTarget = currentExpectedParseTargetType
    fun renderUByteArrayArg(target: Expr): String {
        currentExpectedParseTargetType = if (headerContext.rawAbiMode) "UByteArray" else "SliceRef<UByte>"
        return try {
            renderExpr(target, indent, selfTypeName)
        } finally {
            currentExpectedParseTargetType = savedParseTarget
        }
    }
    if (primRaw == "f32" || primRaw == "f64") {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val fPkg = "$coreNs.num.$primRaw"
        val rawCallMethod =
            (unwrapParenOrGroupExpr(expr.func) as? Expr.Path)
                ?.path
                ?.segments
                ?.last()
                ?.ident
                ?.toString()
                ?.removePrefix("r#")
        val fn =
            when (rawCallMethod) {
                "from_be_bytes" -> "${primRaw}FromBeBytes"
                "from_le_bytes" -> "${primRaw}FromLeBytes"
                else -> "${primRaw}FromNeBytes"
            }
        if (headerContext.packageName != fPkg || currentEnclosingFunctionName != fn) {
            if (headerContext.packageName != fPkg) {
                CoreIntrinsicLowering.registerCoreImport(this, "$fPkg.$fn")
            }
            val argRendered = renderUByteArrayArg(argExpr)
            return "$fn($argRendered)"
        }
    }
    val isLibraryPointerSized = primRaw in setOf("usize", "isize") && !headerContext.rawAbiMode && !inExternAbiSignature
    if (isLibraryPointerSized || primRaw in setOf("u128", "U128", "i128", "I128", "f16", "F16", "f128", "F128")) {
        val argRendered = renderUByteArrayArg(argExpr)
        val fn = if (isBigEndian) "fromBeBytes" else "fromLeBytes"
        val owner =
            when (primRaw) {
                "u128", "U128" -> "U128"
                "i128", "I128" -> "I128"
                "f128", "F128" -> "F128"
                "usize" -> "Usize"
                "isize" -> "Isize"
                else -> "F16"
            }
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.$owner")
        if (isLibraryPointerSized) CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.num.$fn")
        return "$owner.$fn($argRendered)"
    }
    val effectiveArg = unwrapTryIntoUnwrapExpr(argExpr) ?: argExpr
    val bytesRendered = renderUByteArrayArg(effectiveArg)
    val effectivePrim =
        if (primRaw == "usize" || primRaw == "isize") {
            val prefix = if (primRaw == "usize") "u" else "i"
            when (activeCfgProfile.pointerWidth) {
                16 -> "${prefix}16"
                32 -> "${prefix}32"
                else -> "${prefix}64"
            }
        } else {
            primRaw
        }
    if (effectivePrim == "u8" || effectivePrim == "i8") {
        val atom = if (isAtomicPostfixReceiver(effectiveArg, bytesRendered)) bytesRendered else "($bytesRendered)"
        return if (effectivePrim == "u8") "$atom[0]" else "$atom[0].toByte()"
    }
    val suffix = closureLabelCounter++
    val tmp = "bytesTmp$suffix"
    val bodyIndent = "$indent    "
    fun runBytesBlock(vararg lines: String): String =
        buildString {
            append("run {\n")
            for (line in lines) {
                append(bodyIndent).append(line).append('\n')
            }
            append(indent).append('}')
        }
    val value = primitiveFromBytesText(effectivePrim, isBigEndian, tmp) ?: return null
    return runBytesBlock("val $tmp = $bytesRendered", value)
}

private fun primitiveRawName(kind: NumericKind): String = kind.name.lowercase()

/**
 * The value of the primitive [prim] held in the array named [bytes], or `null` where [prim] is not one of fixed width.
 */
internal fun KotlinJ2KEmitter.primitiveFromBytesText(prim: String, isBigEndian: Boolean, bytes: String): String? {
    val width = prim.drop(1).toIntOrNull()?.div(8) ?: return null
    val order = if (isBigEndian) (0 until width).toList() else (width - 1 downTo 0).toList()

    fun bits(conversion: String): String =
        order
            .mapIndexed { position, index ->
                val shift = (width - 1 - position) * 8
                if (shift == 0) "$bytes[$index].$conversion()" else "($bytes[$index].$conversion() shl $shift)"
            }.joinToString(" or ", "(", ")")
    return when (prim) {
        "u8" -> "$bytes[0]"
        "i8" -> "$bytes[0].toByte()"
        "u16" -> "${bits("toInt")}.toUShort()"
        "i16" -> "${bits("toInt")}.toShort()"
        "u32" -> bits("toUInt")
        "i32" -> bits("toInt")
        "f32" -> "${kotlinF32TypeName()}.fromBits(${bits("toInt")})"
        "u64" -> bits("toULong")
        "i64" -> bits("toLong")
        "f64" -> "Double.fromBits${bits("toLong")}"
        else -> null
    }
}

internal fun KotlinJ2KEmitter.wrapMapCallbackArg(
    argExpr: Expr,
    renderedArg: String,
): String {
    val trimmed = renderedArg.trim()
    if (trimmed == "NonZero::new" ||
        trimmed == "NonZero::newUnchecked" ||
        trimmed.endsWith(".NonZero::new") ||
        trimmed.endsWith(".NonZero::newUnchecked")
    ) {
        val hintCandidates = listOfNotNull(currentExpectedParseTargetType, currentEnclosingReturnRenderedType)
        val hintParsed =
            hintCandidates.firstNotNullOfOrNull { candidate ->
                KotlinTokenWalker(candidate).firstGenericApplication { owner, topArgs ->
                    val secondArg = topArgs.getOrNull(1)?.substringAfterLast('.')
                    if (owner == "NonZero" &&
                        topArgs.size == 2 &&
                        secondArg != null &&
                        secondArg.startsWith("NonZero") &&
                        secondArg.endsWith("Inner")
                    ) {
                        topArgs[1] to topArgs[0]
                    } else {
                        null
                    }
                }
            }
        if (hintParsed != null) {
            return "{ ${trimmed.replace("::", ".")}<${hintParsed.first}, ${hintParsed.second}>(it) }"
        }
    }
    if ("::" in trimmed && !trimmed.startsWith("::") && !trimmed.startsWith("{") && "->" !in trimmed) {
        val ownerPart = trimmed.substringBefore("::").trim()
        val methodPart = trimmed.substringAfter("::").trim()
        if (ownerPart.isNotEmpty() &&
            methodPart.isNotEmpty() &&
            methodPart.all { it.isLetterOrDigit() || it == '_' } &&
            methodPart.first().isLowerCase()
        ) {
            val ownerSimple = ownerPart.simpleKotlinTypeName()
            if (ownerSimple.firstOrNull()?.isUpperCase() == true) {
                val isInstanceMethod =
                    methodPart in inspector.instanceMethodsByType[ownerSimple].orEmpty() ||
                        scopedAbiKeysForRenderedType(ownerPart).any { "$it.$methodPart" in headerContext.crateInstanceMethodKeys } ||
                        "$ownerSimple.$methodPart" in headerContext.crateInstanceMethodKeys
                val isCompanionFn =
                    !isInstanceMethod &&
                        (
                            scopedAbiKeysForRenderedType(ownerPart).any { "$it.$methodPart" in headerContext.crateFnReturnTypes } ||
                                "$ownerSimple.$methodPart" in headerContext.crateFnReturnTypes ||
                                "$ownerSimple.$methodPart" in headerContext.crateCompanionExtensionSubpackages ||
                                methodPart in setOf("fromBits", "fromU8", "fromU16", "fromU32", "fromU64", "from", "tryFrom", "new", "newUnchecked")
                        )
                val matchedMethodSig =
                    sameFileUniqueMethodWitnessTarget(ownerSimple, methodPart)?.first
                        ?: resolveMethodSignatureForOwner(ownerSimple, methodPart)?.second
                val takesExtraTypedParams = matchedMethodSig?.inputs?.any { it is FnArg.Typed } == true
                if (isCompanionFn || takesExtraTypedParams) {
                    return if (isCompanionFn) "{ $ownerPart.$methodPart(it) }" else renderedArg
                }
                if (isInstanceMethod) {
                    return "{ it.$methodPart() }"
                }
            }
        }
    }
    if (trimmed.startsWith("{") || "::" in trimmed || trimmed.startsWith("it ->") || "->" in trimmed) {
        return renderedArg
    }
    val unwrapped = unwrapParenOrGroupExpr(argExpr) as? Expr.Path ?: return renderedArg
    if (unwrapped.qself != null || unwrapped.path.segments.isEmpty()) return renderedArg
    val rawSegs = unwrapped.path.segments.toList()
    val segNames = rawSegs.map { it.ident.toString().removePrefix("r#") }
    if ((segNames == listOf("drop") || segNames == listOf("mem", "drop") || segNames == listOf("core", "mem", "drop") || segNames == listOf("std", "mem", "drop")) &&
        scopeBuilder.resolveLocalKotlinName("drop") == null
    ) {
        return "{ Unit }"
    }
    val rawLast = segNames.lastOrNull() ?: return renderedArg
    if (rawLast.isEmpty()) return renderedArg
    if (rawLast.first().isLowerCase()) {
        val isLocalBinding =
            segNames.size == 1 &&
                (scopeBuilder.resolveLocalKotlinName(rawLast) != null || trimmed in currentTypedLocals)
        val isKnownConst = rawLast in inspector.declaredConstNames
        val isKnownTopFn =
            !isLocalBinding &&
                !isKnownConst &&
                !trimmed.contains('(') &&
                (
                    rawLast in inspector.declaredTopLevelFnRawNames ||
                        (segNames.size == 1 && trimmed in importedSimpleNameToPkg && trimmed.first().isLowerCase()) ||
                        trimmed in headerContext.crateFnReturnTypes ||
                        trimmed in headerContext.crateFnParamSimpleTypes ||
                        segNames.size >= 2
                )
        return if (isKnownTopFn) "{ $trimmed(it) }" else renderedArg
    }
    if (!rawLast.first().isUpperCase()) return renderedArg
    if (rawLast in inspector.declaredConstNames || rawLast in inspector.unitStructNames) return renderedArg
    val isQualifiedEnumTupleVariant =
        segNames.size >= 2 &&
            segNames[segNames.lastIndex - 1].firstOrNull()?.isUpperCase() == true &&
            '_' !in rawLast &&
            rawLast !in inspector.declaredConstNames &&
            run {
                val ownerKt = rustTypeIdentToKotlin(segNames[segNames.lastIndex - 1])
                val variantKt = rustTypeIdentToKotlin(rawLast)
                val fullKey = "$ownerKt.$variantKt"
                val isKnownUnit =
                    variantKt in inspector.genericUnitEnumVariants ||
                        scopedAbiKeysForRenderedType(fullKey).any { it in headerContext.crateUnitEnumVariants } ||
                        fullKey in headerContext.crateUnitEnumVariants
                val isKnownTuple =
                    (ownerKt to variantKt) in inspector.tupleEnumVariantArity ||
                        scopedAbiKeysForRenderedType(fullKey).any { it in headerContext.crateEnumVariantTupleFieldTypes } ||
                        fullKey in headerContext.crateEnumVariantTupleFieldTypes ||
                        (!isKnownUnit && rawLast.length <= 4 && rawLast.any { it.isDigit() })
                isKnownTuple && !isKnownUnit
            }
    if (!isQualifiedEnumTupleVariant && KotlinNamingPolicy.Default.isScreamingSnakeCase(rawLast)) return renderedArg
    if (!hasDeclaredOptionEnum() && rawLast in setOf("Some", "None")) {
        if (rawLast == "Some") {
            return if (taggedOptionPayloadType(currentExpectedParseTargetType) != null) {
                "{ ${sourceOptionName()}.Some(it) }"
            } else {
                "{ it }"
            }
        }
        return renderedArg
    }
    val resName = sourceResultName()
    if (trimmed == "$resName.Ok" || trimmed == "$resName.Err") {
        val resultArgs = rustResultTypeArguments(currentExpectedParseTargetType ?: currentEnclosingReturnRenderedType)
        if (resultArgs != null &&
            isUsableExplicitResultTypeArg(resultArgs.first) &&
            isUsableExplicitResultTypeArg(resultArgs.second)
        ) {
            return "{ $trimmed<${resultArgs.first}, ${resultArgs.second}>(it) }"
        }
    }
    return "{ $trimmed(it) }"
}

private fun KotlinJ2KEmitter.isTryIntoUnwrapOrOkExpr(expr: Expr): Boolean {
    var cur = unwrapParenOrGroupExpr(expr)
    if (cur is Expr.Try) cur = unwrapParenOrGroupExpr(cur.expr)
    if (cur is Expr.MethodCall) {
        val outerMethod = cur.method.toString().removePrefix("r#")
        if ((outerMethod == "ok" && cur.args.isEmpty()) ||
            (outerMethod == "unwrap" && cur.args.isEmpty()) ||
            (outerMethod == "expect" && cur.args.size == 1)
        ) {
            cur = unwrapParenOrGroupExpr(cur.receiver)
        }
    }
    val innerCall = cur as? Expr.MethodCall ?: return false
    return innerCall.method.toString().removePrefix("r#") == "try_into" && innerCall.args.isEmpty()
}

internal fun KotlinJ2KEmitter.coerceNumericArgIfNeeded(
    argExpr: Expr,
    renderedArg: String,
    targetKind: NumericKind,
    selfTypeName: String?,
): String {
    if (inferExprNumericKind(argExpr, selfTypeName) == targetKind) return renderedArg
    if (currentExpectedParseTargetType == null && isTryIntoUnwrapOrOkExpr(argExpr)) {
        val prevTarget = currentExpectedParseTargetType
        currentExpectedParseTargetType = numericKindToPureTypeName(targetKind)
        val inferredWithTarget =
            try {
                inferExprNumericKind(argExpr, selfTypeName)
            } finally {
                currentExpectedParseTargetType = prevTarget
            }
        if (inferredWithTarget == targetKind) return renderedArg
    }
    return coerceRenderedNumericExpr(argExpr, renderedArg, targetKind)
}

internal data class SimdLaneVectorSpec(
    val wrapperName: String,
    val elemTy: String,
    val elemKind: NumericKind?,
    val lanes: Int,
)

/**
 * Lexical recognizer for Rust portable-SIMD vector type identifiers (`i32x4`, `u8x16`, `f64x2`, `msizex8`).
 */
internal object SimdVectorIdentLexer {
    private val WIDTH_TOKENS: List<String> = listOf("128", "64", "32", "16", "8", "size")

    data class ParsedSimdIdent(
        val kindChar: Char,
        val widthToken: String,
        val lanes: Int,
    )

    fun parse(ident: String): ParsedSimdIdent? {
        if (ident.length < 4) return null
        val kindCh = ident[0].lowercaseChar()
        if (kindCh != 'i' && kindCh != 'u' && kindCh != 'f' && kindCh != 'm') return null
        val lowerRest = ident.substring(1).lowercase()
        val width = WIDTH_TOKENS.firstOrNull { lowerRest.startsWith("${it}x") } ?: return null
        val lanesSlice = lowerRest.substring(width.length + 1)
        if (lanesSlice.isEmpty() || !lanesSlice.all { it in '0'..'9' }) return null
        val lanes = lanesSlice.toIntOrNull()?.takeIf { it > 0 } ?: return null
        return ParsedSimdIdent(kindChar = kindCh, widthToken = width, lanes = lanes)
    }
}

internal fun parseSimdLaneVectorSpec(
    rawOwner: String,
    emitter: KotlinJ2KEmitter,
    visited: MutableSet<String> = hashSetOf(),
): SimdLaneVectorSpec? {
    val clean = rawOwner.removePrefix("r#").trim()
    val direct = SimdVectorIdentLexer.parse(clean)
    if (direct != null) {
        val kindCh = direct.kindChar
        val bits = direct.widthToken
        val lanes = direct.lanes
        val wrapperName = if (kindCh == 'm') "SimdM" else "Simd"
        val elemKind =
            when (kindCh) {
                'f' -> emitter.rustPrimitivePathNameToKind("f$bits")
                'u' -> emitter.rustPrimitivePathNameToKind("u$bits")
                else -> emitter.rustPrimitivePathNameToKind("i$bits")
            } ?: return null
        val elemTy = emitter.numericKindToPureTypeName(elemKind)
        return SimdLaneVectorSpec(wrapperName = wrapperName, elemTy = elemTy, elemKind = elemKind, lanes = lanes)
    }
    if (!visited.add(clean)) return null
    val kt = rustTypeIdentToKotlin(clean)
    val aliasTarget = emitter.inspector.typeAliasTargets[kt] ?: emitter.inspector.typeAliasTargets[clean] ?: return null
    val pathTy = unwrapSynType(aliasTarget) as? SynType.Path ?: return null
    val lastSeg = pathTy.path.segments.last() ?: return null
    val segRaw = lastSeg.ident.toString().removePrefix("r#")
    if ((segRaw == "Simd" || segRaw == "SimdM") && lastSeg.arguments is PathArguments.AngleBracketed) {
        val args = (lastSeg.arguments as PathArguments.AngleBracketed).args.toList()
        if (args.size >= 2) {
            val elemSyn = (args[0] as? GenericArgument.TypeArg)?.type ?: return null
            val laneLit = ((args[1] as? GenericArgument.ConstArg)?.expr as? Expr.Lit)?.lit as? Lit.Int ?: return null
            val laneDigits = laneLit.value.base10Digits()
            val lanes = laneDigits.toIntOrNull()?.takeIf { it > 0 } ?: return null
            val elemTy = emitter.renderType(elemSyn, null)
            return SimdLaneVectorSpec(
                wrapperName = segRaw,
                elemTy = elemTy,
                elemKind = emitter.resolveNumericKind(elemTy),
                lanes = lanes,
            )
        }
    }
    if (lastSeg.arguments is PathArguments.None) {
        return parseSimdLaneVectorSpec(segRaw, emitter, visited)
    }
    return null
}

internal fun registerSimdWrapperImport(emitter: KotlinJ2KEmitter, wrapperName: String) {
    if (wrapperName in emitter.inspector.declaredTypeNames) return
    if (emitter.resolveBestSubpackageForSymbol(wrapperName) != "simd") return
    val ns = emitter.currentNamespacePrefix() ?: return
    val targetPkg = "$ns.simd"
    if (emitter.headerContext.packageName != targetPkg && wrapperName !in emitter.importedSimpleNameToPkg) {
        emitter.importedSimpleNameToPkg[wrapperName] = targetPkg
        emitter.extraTypePathImports += "import $targetPkg.$wrapperName"
    }
}

internal fun simdZeroLiteralExpr(elemTy: String, elemKind: NumericKind?, emitter: KotlinJ2KEmitter): String =
    when (elemKind) {
        NumericKind.I8 -> "0.toByte()"
        NumericKind.U8 -> "0u.toUByte()"
        NumericKind.I16 -> "0.toShort()"
        NumericKind.U16 -> "0u.toUShort()"
        NumericKind.I32 -> "0"
        NumericKind.U32 -> "0u"
        NumericKind.I64 -> "0L"
        NumericKind.U64 -> "0uL"
        NumericKind.I128 -> "I128.ZERO"
        NumericKind.U128 -> "U128.ZERO"
        NumericKind.ISIZE -> "Isize.ZERO"
        NumericKind.USIZE -> "Usize.ZERO"
        NumericKind.F16 -> {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.F16")
            "F16.fromFloat(0.0f)"
        }
        NumericKind.F32 -> "0.0f"
        NumericKind.F64 -> "0.0"
        NumericKind.F128 -> {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.F128")
            "F128.fromFloat(0.0f)"
        }
        else -> emitter.defaultOfType(elemTy)
    }

private fun simdMaskAllOnesLiteral(elemKind: NumericKind?): String =
    when (elemKind) {
        NumericKind.I8 -> "(-1).toByte()"
        NumericKind.I16 -> "(-1).toShort()"
        NumericKind.I64 -> "-1L"
        else -> "-1"
    }

internal fun KotlinJ2KEmitter.tryRenderSimdLaneVectorStaticCall(
    expr: Expr.Call,
    rawArgs: List<Expr>,
    indent: String,
    selfTypeName: String?,
): String? {
    val fnPath = (expr.func as? Expr.Path)?.takeIf { it.qself == null } ?: return null
    val pathSegs = fnPath.path.segments.toList()
    val segs = pathSegs.map { it.ident.toString().removePrefix("r#") }
    if (segs.size < 2) return null
    val methodName = segs.last()
    if (methodName !in setOf("new", "splat", "from_array")) return null
    val ownerRaw = segs[segs.lastIndex - 1]
    val spec = parseSimdLaneVectorSpec(ownerRaw, this) ?: return null
    registerSimdWrapperImport(this, spec.wrapperName)
    fun renderElem(argExpr: Expr): String {
        val kind = spec.elemKind ?: return renderExpr(argExpr, indent, selfTypeName)
        val rawRendered = renderTypedNumericInitializer(argExpr, kind, indent, selfTypeName)
        return coerceNumericArgIfNeeded(argExpr, rawRendered, kind, selfTypeName)
    }
    return when {
        methodName == "new" && rawArgs.isNotEmpty() -> {
            val argsText = rawArgs.joinToString(", ") { renderElem(it) }
            "${spec.wrapperName}<${spec.elemTy}>(listOf($argsText))"
        }
        methodName == "splat" && rawArgs.size == 1 -> {
            if (spec.wrapperName == "SimdM") {
                val cond = renderExpr(rawArgs[0], indent, selfTypeName)
                val ones = simdMaskAllOnesLiteral(spec.elemKind)
                val zero = simdZeroLiteralExpr(spec.elemTy, spec.elemKind, this)
                "SimdM<${spec.elemTy}>(List(${spec.lanes}) { if ($cond) $ones else $zero })"
            } else {
                val elem = renderElem(rawArgs[0])
                "Simd<${spec.elemTy}>(List(${spec.lanes}) { $elem })"
            }
        }
        methodName == "from_array" && rawArgs.size == 1 -> {
            val arr = renderExpr(rawArgs[0], indent, selfTypeName)
            "${spec.wrapperName}<${spec.elemTy}>(($arr).toList())"
        }
        else -> null
    }
}

internal fun KotlinJ2KEmitter.hasCollidingParameterizedTraitImpls(rawMethod: String): Boolean {
    val owners = HashMap<String, Int>()
    for (item in file.items) {
        val impl = item as? Item.Impl ?: continue
        val traitPath = impl.traitPath?.path ?: continue
        val lastSeg = traitPath.segments.last() ?: continue
        if (lastSeg.arguments !is PathArguments.AngleBracketed) continue
        val hasMethod =
            impl.items.any { implItem ->
                implItem is ImplItem.Fn &&
                    implItem.sig.ident
                        .toString()
                        .removePrefix("r#") == rawMethod &&
                    implItem.sig.inputs.size == 1 &&
                    implItem.sig.inputs.first() is FnArg.Receiver
            }
        if (!hasMethod) continue
        val owner = renderImplSelfTypeForInspection(impl).headKotlinTypePath()
        val count = (owners[owner] ?: 0) + 1
        if (count >= 2) return true
        owners[owner] = count
    }
    return false
}

internal fun KotlinJ2KEmitter.resolveDisambiguatedTraitArgMethodName(
    recvSimple: String,
    targetSimple: String,
    rawMethod: String,
): String? {
    if (recvSimple !in inspector.attachableTypeNames) return null
    val matching = ArrayList<Pair<io.github.kotlinmania.syn.Path, ImplItem.Fn>>()
    for (item in file.items) {
        val impl = item as? Item.Impl ?: continue
        val traitPath = impl.traitPath?.path ?: continue
        if (renderImplSelfTypeForInspection(impl).headKotlinTypePath() != recvSimple) continue
        val fnItem =
            impl.items.firstOrNull { implItem ->
                implItem is ImplItem.Fn &&
                    implItem.sig.ident
                        .toString()
                        .removePrefix("r#") == rawMethod &&
                    implItem.sig.inputs.size == 1 &&
                    implItem.sig.inputs.first() is FnArg.Receiver
            } as? ImplItem.Fn ?: continue
        matching += (traitPath to fnItem)
    }
    if (matching.size < 2) return null
    val baseFn = rustMethodIdentToKotlin(rawMethod)
    for ((idx, entry) in matching.withIndex()) {
        val (traitPath, fnItem) = entry
        val retSimple =
            extractReturnSynType(fnItem.sig.output)
                ?.let { renderType(it, recvSimple) }
                ?.removeSuffix("?")
                ?.simpleKotlinTypeName()
        if (retSimple == targetSimple) {
            return if (idx == 0) baseFn else disambiguateTraitArgCollisionFnName(baseFn, traitPath)
        }
    }
    return if (recvSimple == targetSimple) "" else null
}

internal fun KotlinJ2KEmitter.resolveCalleeConstParamArgs(
    constNames: List<String>,
    arrayBindings: Map<String, Pair<Int, String>>,
    callArgs: List<Expr>,
    indent: String,
    selfTypeName: String?,
): List<String> {
    if (constNames.isEmpty()) return emptyList()
    val resolved = mutableListOf<String>()
    for (cName in constNames) {
        val binding = arrayBindings[cName]
        val fromArray =
            if (binding != null && binding.first in callArgs.indices) {
                inferFixedArrayLengthArgForConstParam(callArgs[binding.first], binding.second, indent, selfTypeName)
            } else {
                null
            }
        when {
            fromArray != null -> resolved += fromArray
            cName in activeConstParamNames -> resolved += cName
            else -> break
        }
    }
    return resolved
}

private fun KotlinJ2KEmitter.unwrapReferenceAndParenArgExpr(expr: Expr): Expr {
    var cur = unwrapParenOrGroupExpr(expr)
    while (cur is Expr.Reference) {
        cur = unwrapParenOrGroupExpr(cur.expr)
    }
    return cur
}

private val COMPARED_BY_KOTLIN =
    setOf("Byte", "Short", "Int", "Long", "UByte", "UShort", "UInt", "ULong", "Usize", "Isize", "Float", "Double", "Char", "Boolean")

private fun KotlinJ2KEmitter.lookupDeclaredConstSynType(expr: Expr): SynType? {
    val core = unwrapParenOrGroupExpr(expr) as? Expr.Path ?: return null
    if (core.qself != null) return null
    val rawLast = core.path.lastIdentText()?.removePrefix("r#") ?: return null
    val ktConst = KotlinNamingPolicy.Default.toConstIdentifier(rawLast)
    return inspector.declaredConstTypes[rawLast] ?: inspector.declaredConstTypes[ktConst]
}

internal fun KotlinJ2KEmitter.inferFixedArrayLengthArgForConstParam(
    argExpr: Expr,
    constRustScalarIdent: String,
    indent: String,
    selfTypeName: String?,
): String? {
    val targetNumKind = resolveNumericKind(constRustScalarIdent)
    val targetKtType = targetNumKind?.let(this::numericKindToPureTypeName) ?: "Int"
    val unwrappedVal = unwrapReferenceAndParenArgExpr(argExpr)
    when (unwrappedVal) {
        is Expr.Repeat -> return renderTypedNumericInitializer(unwrappedVal.len, targetNumKind, indent, selfTypeName)
        is Expr.Array -> return convertKotlinIntExprToScalarType(unwrappedVal.elems.size.toString(), targetKtType)
        is Expr.Lit -> {
            val byteStr = unwrappedVal.lit as? Lit.ByteStr
            if (byteStr != null) {
                val rawBytes = byteStr.value.value()
                return convertKotlinIntExprToScalarType(rawBytes.size.toString(), targetKtType)
            }
        }
        else -> {}
    }
    val synTy =
        sourceInitializerType(argExpr)
            ?: sourceInitializerType(unwrappedVal)
            ?: lookupDeclaredConstSynType(unwrappedVal)
            ?: return null
    val lenExpr = extractDirectArrayLengthExprFromSynType(synTy, inspector.typeAliasTargets) ?: return null
    return renderTypedNumericInitializer(lenExpr, targetNumKind, indent, selfTypeName)
}

internal fun KotlinJ2KEmitter.coerceUByteArrayArgToCollection(
    argExpr: Expr,
    renderedArg: String,
    argumentType: String?,
    declaredTargetTy: String?,
    parameter: SynType? = null,
): String {
    val argInferredTy = expandValueAlias(argumentType)
    if (argInferredTy in PRIMITIVE_ARRAY_TYPES && expressionTypes?.isTakenAsArray(argExpr) == true) return renderedArg
    val trimmed = renderedArg.trim()
    val targetCollectionTy =
        if (argInferredTy in PRIMITIVE_ARRAY_TYPES && isOfGenericElement(declaredTargetTy)) {
            listOfArrayElements(declaredTargetTy, requireNotNull(argInferredTy), expectedRenderedType(argExpr))
        } else {
            declaredTargetTy
        }
    val cleanTarget = targetCollectionTy?.removeSuffix("?")?.trim()
    val cleanArgTy = argInferredTy?.removeSuffix("?")?.trim()
    if (cleanTarget != null &&
        cleanTarget.startsWith("MutableList<") &&
        cleanTarget.endsWith(">") &&
        cleanArgTy != null &&
        !trimmed.endsWith(".derefMut()") &&
        !trimmed.endsWith("as $cleanTarget)")
    ) {
        val parsedBox = cleanArgTy.asKotlinRenderedType()?.takeIf { it.simpleName == "Box" && it.typeArgs.isNotEmpty() }
        val boxInner = parsedBox?.typeArgs?.firstOrNull()?.trim()
        if (boxInner == cleanTarget) {
            return "($renderedArg).derefMut()"
        }
        val targetElem = cleanTarget.removePrefix("MutableList<").removeSuffix(">").trim()
        if (boxInner == "List<$targetElem>") {
            return "(($renderedArg).derefMut() as $cleanTarget)"
        }
    }
    if (argInferredTy == "UByteArray" &&
        !trimmed.endsWith(".asList()") &&
        !trimmed.endsWith(".toList()") &&
        !trimmed.endsWith(".toMutableList()") &&
        !trimmed.endsWith(".map { it.toUByte() }") &&
        !trimmed.startsWith("List(") &&
        !trimmed.startsWith("listOf(") &&
        !trimmed.startsWith("MutableList(") &&
        !trimmed.startsWith("mutableListOf(")
    ) {
        return when (targetCollectionTy) {
            "List<UByte>", "Iterable<UByte>", "Collection<UByte>" -> "$renderedArg.toList()"
            "MutableList<UByte>" ->
                renderLiveArrayView(renderedArg, argInferredTy).takeIf { isLentForWriting(argExpr, parameter) } ?: "$renderedArg.toMutableList()"
            else -> renderedArg
        }
    }
    return coercePrimitiveArrayToList(trimmed, cleanArgTy, cleanTarget, isLentForWriting(argExpr, parameter)) ?: renderedArg
}

/** Whether [type] is unknown, or a collection of what is no number: of `T`, which a call gives a number for. */
private fun KotlinJ2KEmitter.isOfGenericElement(type: String?): Boolean {
    val element =
        type
            ?.removeSuffix("?")
            ?.trim()
            ?.asKotlinRenderedType()
            ?.singleTypeArg
            ?.trim()
    return type == null || (element != null && resolveNumericKind(element) == null)
}

/** [declared], a list of `T`, with the element that `T` stands for in a call that gives it an [array]. */
private fun listOfArrayElements(declared: String?, array: String, expected: String?): String? {
    if (declared == null || expected == null) return expected ?: declared
    val element = PrimitiveArrayTypeCatalog.elemType(array, "Float")
    val isOfElement = expected == array || expected.asKotlinRenderedType()?.singleTypeArg?.trim() == element
    return if (isOfElement) "${declared.substringBefore('<')}<$element>" else declared
}

/** A primitive array where a list of its elements is expected: the list that shows the array, or one to write in. */
private fun KotlinJ2KEmitter.coercePrimitiveArrayToList(
    renderedArg: String,
    arrayType: String?,
    targetType: String?,
    isLentForWriting: Boolean,
): String? {
    if (arrayType == null || arrayType == "UByteArray" || arrayType !in PRIMITIVE_ARRAY_TYPES) return null
    val element = PrimitiveArrayTypeCatalog.elemType(arrayType, "Float")
    if (LIST_VIEW_SUFFIXES.any(renderedArg::endsWith) || LIST_FACTORIES.any(renderedArg::startsWith)) return null
    val target = targetType?.asKotlinRenderedType() ?: return null
    if (target.singleTypeArg?.trim()?.let(::aliasedElementType) != element) return null
    return when (target.simpleName) {
        "List", "Iterable", "Collection" -> "$renderedArg.asList()"
        "MutableList" ->
            if (isLentForWriting) {
                renderLiveArrayView(renderedArg, arrayType) ?: renderOwnArrayView(renderedArg, arrayType, "")
            } else {
                "$renderedArg.toMutableList()"
            }
        else -> null
    }
}

private val LIST_VIEW_SUFFIXES = listOf(".asList()", ".toList()", ".toMutableList()", ".intoRemainder()")
private val LIST_FACTORIES = listOf("List(", "listOf(", "MutableList(", "mutableListOf(", "run ")
private val PRIMITIVE_SCALAR_FROM_TYPES =
    setOf(
        "Byte",
        "Short",
        "Int",
        "Long",
        "UByte",
        "UShort",
        "UInt",
        "ULong",
        "Isize",
        "Usize",
        "Float",
        "Double",
    )

private val PRIMITIVE_CONVERT_ARG_SIMPLE_TYPES =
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
        "CChar",
        "CSchar",
        "CUchar",
        "CShort",
        "CUshort",
        "CInt",
        "CUint",
        "CLong",
        "CUlong",
        "CLonglong",
        "CUlonglong",
        "CFloat",
        "CDouble",
        "CSizeT",
        "CPtrdiffT",
        "CSsizeT",
    )
