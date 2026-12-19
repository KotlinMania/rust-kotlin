package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.procmacro2.Span
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.rustkotlin.reused.starlark.AssignCount
import io.github.kotlinmania.syn.Arm
import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.FnArgList
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.GenericParamList
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.ReceiverKind
import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.SynTypeList
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.TypeParamBoundList
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.WhereClause
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.WherePredicateList
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.span
import io.github.kotlinmania.syn.token.Colon
import io.github.kotlinmania.syn.token.Comma
import io.github.kotlinmania.syn.token.Paren
import io.github.kotlinmania.syn.token.Plus

internal data class TypeParamWitnessSpec(
    val keyTp: String,
    val actualTp: String,
    val rawMethodName: String,
    val paramName: String,
    val kotlinFnType: String,
    val defaultExpr: String? = null,
    val isInstanceMethod: Boolean = false,
)

internal val COMPANION_CAPABLE_VALUE_TYPES: Set<String>
    get() = activeRules().words("companionCapableValueTypes")

internal val ITERATOR_ASSOC_TRAITS: Set<String>
    get() = activeRules().words("iteratorAssocTraits")

private val WITNESS_MUT_REF_SCALARS: Set<String>
    get() = activeRules().words("witnessMutRefScalars")

private val ZERO_ARG_SELF_PRODUCER_METHODS: Set<String>
    get() = activeRules().words("zeroArgSelfProducerMethods")

private val EXTERNAL_OVERRIDABLE_STDLIB_TRAITS: Set<String>
    get() = activeRules().words("externalOverridableStdlibTraits")

private val CORE_OPS_FORWARD_REF_TRAITS: Set<String>
    get() = activeRules().words("coreOpsForwardRefTraits")

private val KOTLIN_BUILTIN_ARITH_TYPES: Set<String>
    get() = activeRules().words("kotlinBuiltinArithTypes")

internal fun collectCombinedWherePredicates(
    ownerWhere: WhereClause?,
    implWhere: WhereClause?,
    fnWhere: WhereClause?,
): List<WherePredicate> =
    listOfNotNull(ownerWhere, implWhere, fnWhere).flatMap { it.predicates.toList() }

private fun GenericParam.asKotlinTypeParamName(): String? =
    (this as? GenericParam.TypeParam)?.let { rustTypeIdentToKotlin(it.ident.toString()) }

internal fun KotlinJ2KEmitter.bindScopedValueIdent(
    rawName: String,
    span: Span,
    mutable: Boolean,
    baseKotlinName: String = rustValueIdentToKotlin(rawName),
): String =
    scopeBuilder
        .bindLocal(
            rawName = rawName,
            baseKotlinName = baseKotlinName,
            span = span,
            assignCount = if (mutable) AssignCount.Any else AssignCount.AtMostOnce,
        ).kotlinName

internal data class LiftedAssocSpec(
    val orderedNames: List<String>,
    val byOwnerAndAssoc: Map<Pair<String, String>, String>,
    val ownerByLiftedName: Map<String, Pair<String, String>>,
)

internal fun collectDisambiguatedAssocTypesFromBounds(
    combinedParams: List<GenericParam>,
    ownerWhere: WhereClause?,
    fnWhere: WhereClause?,
    implWhere: WhereClause? = null,
    ownerTypeSimpleName: String? = null,
    declaredTraitNames: Set<String> = emptySet(),
    isIgnoredTraitBound: (rawIdent: String, ktTrait: String, path: Path) -> Boolean,
    lookupDefaultlessAssocs: (ktTrait: String, path: Path) -> List<String>,
): LiftedAssocSpec {
    val existingParams = combinedParams.mapNotNull(GenericParam::asKotlinTypeParamName).toSet()
    val occurrences = mutableListOf<Pair<String?, String>>()
    val intoIterOwnerByConstraint = mutableListOf<Pair<String?, String>>()
    val constraintOwnerBridge = mutableListOf<Triple<String?, String, String>>()

    fun inspectBounds(ownerTp: String?, bounds: List<TypeParamBound>, skipAssocs: Set<String> = emptySet()) {
        val allBoundAssocs = linkedSetOf<String>()
        for (b in bounds) {
            if (b is TypeParamBound.Trait) {
                val lastSeg = b.path.segments.last()
                val args = lastSeg?.arguments
                if (args is PathArguments.AngleBracketed) {
                    val gaList = args.args.toList()
                    gaList.filterIsInstance<GenericArgument.AssocTypeArg>().forEach {
                        allBoundAssocs += rustTypeIdentToKotlin(it.assoc.ident.toString())
                    }
                }
            }
        }
        for (b in bounds) {
            if (b is TypeParamBound.Trait) {
                val lastSeg = b.path.segments.last() ?: continue
                val rawIdent = lastSeg.ident.toString().removePrefix("r#")
                val ktTrait = rustTypeIdentToKotlin(rawIdent)
                if ((rawIdent in IGNORED_TRAIT_BOUNDS && ktTrait !in declaredTraitNames) || rawIdent == "MaskElement") continue
                if (isIgnoredTraitBound(rawIdent, ktTrait, b.path)) continue
                val boundAssocs =
                    when (val args = lastSeg.arguments) {
                        is PathArguments.None -> allBoundAssocs
                        is PathArguments.AngleBracketed -> {
                            val gaList = args.args.toList()
                            allBoundAssocs +
                                gaList.filterIsInstance<GenericArgument.AssocTypeArg>().map {
                                    rustTypeIdentToKotlin(it.assoc.ident.toString())
                                }
                        }
                        else -> continue
                    }
                for (assoc in lookupDefaultlessAssocs(ktTrait, b.path)) {
                    if (assoc !in boundAssocs && assoc !in skipAssocs && assoc != ownerTypeSimpleName && assoc !in existingParams) {
                        occurrences += ownerTp to assoc
                    }
                }
                val constraintAngle = lastSeg.arguments as? PathArguments.AngleBracketed
                if (constraintAngle != null) {
                    for (ga in constraintAngle.args.toList()) {
                        if (ga is GenericArgument.ConstraintArg) {
                            val caAssocKt = rustTypeIdentToKotlin(ga.constraint.ident.cleanIdent())
                            val childSkip =
                                if (ktTrait == "IntoIterator" && caAssocKt == "IntoIter") {
                                    intoIterOwnerByConstraint += ownerTp to caAssocKt
                                    skipAssocs + "Item"
                                } else {
                                    skipAssocs
                                }
                            val constraintChildOwner =
                                ga.constraint.bounds
                                    .toList()
                                    .filterIsInstance<TypeParamBound.Trait>()
                                    .firstNotNullOfOrNull { cb ->
                                        val cbArgs =
                                            (
                                                cb.path.segments
                                                    .last()
                                                    ?.arguments as? PathArguments.AngleBracketed
                                            )?.args?.toList().orEmpty()
                                        cbArgs
                                            .filterIsInstance<GenericArgument.AssocTypeArg>()
                                            .firstOrNull { it.assoc.ident.cleanIdent() == "IntoIter" }
                                            ?.assoc
                                            ?.ty
                                            ?.let { singleUnqualifiedPathIdent(unwrapSynType(it)) }
                                            ?.let(::rustTypeIdentToKotlin)
                                            ?.takeIf { it in existingParams }
                                    }
                            if (constraintChildOwner != null) {
                                constraintOwnerBridge += Triple(ownerTp, caAssocKt, constraintChildOwner)
                            }
                            inspectBounds(constraintChildOwner, ga.constraint.bounds.toList(), skipAssocs = childSkip)
                        }
                    }
                }
            }
        }
    }
    for (gp in combinedParams) {
        if (gp is GenericParam.TypeParam) {
            inspectBounds(rustTypeIdentToKotlin(gp.ident.toString()), gp.bounds.toList())
        }
    }
    for (pred in collectCombinedWherePredicates(ownerWhere, implWhere, fnWhere)) {
        if (pred is WherePredicate.TypePredicate) {
            val ownerTp = singleUnqualifiedPathIdent(unwrapSynType(pred.boundedTy))?.let(::rustTypeIdentToKotlin)
            inspectBounds(ownerTp, pred.bounds.toList())
        }
    }

    val directOwnersByAssoc = linkedMapOf<String, LinkedHashSet<String>>()
    for ((ownerTp, assoc) in occurrences) {
        if (ownerTp != null) {
            directOwnersByAssoc.getOrPut(assoc, ::linkedSetOf).add(ownerTp)
        }
    }

    val lifted = mutableListOf<String>()
    val byOwnerAndAssoc = linkedMapOf<Pair<String, String>, String>()
    val ownerByLiftedName = linkedMapOf<String, Pair<String, String>>()
    for ((ownerTp, assoc) in occurrences) {
        val multiOwner = (directOwnersByAssoc[assoc]?.size ?: 0) > 1
        val targetName =
            if (multiOwner && ownerTp != null) {
                val candidate = "$assoc$ownerTp"
                if (candidate !in existingParams && candidate != ownerTypeSimpleName) candidate else assoc
            } else {
                assoc
            }
        if (ownerTp != null) {
            if ((ownerTp to assoc) !in byOwnerAndAssoc) byOwnerAndAssoc[ownerTp to assoc] = targetName
            if (targetName !in ownerByLiftedName) ownerByLiftedName[targetName] = ownerTp to assoc
        }
        if (targetName !in lifted) {
            lifted += targetName
        }
    }
    for ((ownerTp, caAssocKt) in intoIterOwnerByConstraint) {
        if (ownerTp != null) {
            val ownerItemName = byOwnerAndAssoc[ownerTp to "Item"]
            val liftedIntoIterName = byOwnerAndAssoc[ownerTp to caAssocKt] ?: caAssocKt
            if (ownerItemName != null && (liftedIntoIterName to "Item") !in byOwnerAndAssoc) {
                byOwnerAndAssoc[liftedIntoIterName to "Item"] = ownerItemName
            }
        }
    }
    for ((outerOwnerTp, caAssocKt, innerOwnerTp) in constraintOwnerBridge) {
        val liftedOuterName = outerOwnerTp?.let { byOwnerAndAssoc[it to caAssocKt] } ?: caAssocKt
        val innerItemName = byOwnerAndAssoc[innerOwnerTp to "Item"]
        if (innerItemName != null && (liftedOuterName to "Item") !in byOwnerAndAssoc) {
            byOwnerAndAssoc[liftedOuterName to "Item"] = innerItemName
        }
    }
    return LiftedAssocSpec(lifted, byOwnerAndAssoc, ownerByLiftedName)
}

internal fun collectDefaultlessAssocTypesFromBounds(
    combinedParams: List<GenericParam>,
    ownerWhere: WhereClause?,
    fnWhere: WhereClause?,
    implWhere: WhereClause? = null,
    ownerTypeSimpleName: String? = null,
    declaredTraitNames: Set<String> = emptySet(),
    isIgnoredTraitBound: (rawIdent: String, ktTrait: String, path: Path) -> Boolean,
    lookupDefaultlessAssocs: (ktTrait: String, path: Path) -> List<String>,
): List<String> =
    collectDisambiguatedAssocTypesFromBounds(
        combinedParams = combinedParams,
        ownerWhere = ownerWhere,
        fnWhere = fnWhere,
        implWhere = implWhere,
        ownerTypeSimpleName = ownerTypeSimpleName,
        declaredTraitNames = declaredTraitNames,
        isIgnoredTraitBound = isIgnoredTraitBound,
        lookupDefaultlessAssocs = lookupDefaultlessAssocs,
    ).orderedNames

internal fun crossFileTraitImplMethodBridgeName(
    traitKt: String,
    fnKt: String,
): String = "km$traitKt${fnKt.replaceFirstChar { it.uppercase() }}"

internal fun describeFormatterReceiver(
    receiver: SynType?,
    isNamedConst: (GenericArgument.TypeArg) -> Boolean,
    describeType: (SynType?) -> String,
): String {
    val segment = (receiver?.let(::unwrapSynType) as? SynType.Path)?.path?.segments?.last()
    val args = segment?.arguments as? PathArguments.AngleBracketed ?: return describeType(receiver)
    val owner = describeType(SynType.Path(null, Path.from(segment.ident)))
    val typeArguments =
        args.args
            .toList()
            .filterIsInstance<GenericArgument.TypeArg>()
            .filterNot(isNamedConst)
    return owner + typeArguments.joinToString("") { describeFormatterReceiver(it.type, isNamedConst, describeType) }
}

internal fun KotlinJ2KEmitter.describeSourceFormatterReceiver(receiver: SynType?): String =
    describeFormatterReceiver(receiver, { runtimeConstTypeArgument(it) != null }, ::describeSynTypeForDisambiguation)

internal fun KotlinJ2KEmitter.sourceFormatterExtensionName(traitName: String, receiver: SynType?): String {
    val base = crossFileTraitImplMethodBridgeName(traitName, "fmt")
    val receiverPath = receiver?.let(::unwrapSynType) as? SynType.Path
    val receiverArgs =
        receiverPath
            ?.path
            ?.segments
            ?.last()
            ?.arguments as? PathArguments.AngleBracketed
    return if (receiverArgs?.args?.any { it is GenericArgument.TypeArg && runtimeConstTypeArgument(it) == null } == true) {
        base + describeSourceFormatterReceiver(receiver)
    } else {
        base
    }
}

private val PHANTOM_RAW_PTR_TYPE_NAMES: Set<String> =
    setOf("ConstPtr", "MutPtr", "NonNull", "Unique", "AtomicPtr")

internal fun extractGenericTypeParamsReferencedInSelfType(
    selfType: SynType,
    implGenerics: Generics,
): List<String> {
    val declaredTps =
        implGenerics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
            .map { rustTypeIdentToKotlin(it.ident.toString()) }
    if (declaredTps.isEmpty()) return emptyList()
    val referencedInSelf = hashSetOf<String>()
    object : Visit() {
        override fun visitPath(p: Path) {
            if (p.segments.len() == 1 && p.segments.first()?.arguments is PathArguments.None) {
                val kt =
                    rustTypeIdentToKotlin(
                        p.segments
                            .first()!!
                            .ident
                            .toString(),
                    )
                if (kt in declaredTps) referencedInSelf += kt
            }
            super.visitPath(p)
        }
    }.visitType(selfType)
    return declaredTps.filter { it in referencedInSelf }
}

/**
 * The type parameters of [sig] that its Kotlin function does not have, because each is only asked to be turned into
 * one type, and that type is written for it: `I` of `fn f<I: Into<Overlapping>>(in_out: I)`.
 */
internal fun extractConvertedTypeParams(sig: Signature): Set<String> = sig.generics.convertedParameters().mapTo(hashSetOf(), ::rustTypeIdentToKotlin)

internal fun Generics.convertedParameters(): Set<String> = parameterNames().filterTo(hashSetOf()) { conversionOf(it) != null }

/** The one type that the type parameter [name] is only asked to be turned into, or to be shown: `[u8]` for `A: AsRef<[u8]> + Debug`. */
internal fun Generics.conversionOf(name: String): SynType? {
    val bound =
        boundsOf(name)
            .singleOrNull { it.lastCleanIdent() !in IGNORED_TRAIT_BOUNDS && it.lastCleanIdent() !in FMT_TRAIT_NAMES }
            ?.segments
            ?.last() ?: return null
    if (bound.cleanIdent() !in CONVERTING_TRAITS) return null
    val targets = (bound.arguments as? PathArguments.AngleBracketed)?.args?.toList()?.filterIsInstance<GenericArgument.TypeArg>()
    return targets?.singleOrNull()?.type?.takeIf { !it.toTokenStream().hasAnyIdent(parameterNames().toSet()) }
}

private val CONVERTING_TRAITS = setOf("AsRef", "Into", "Borrow")

internal fun extractStrippedOrphanTypeParams(
    sig: Signature,
    block: Block?,
): Set<String> {
    val bounded = hashSetOf<String>()
    val candidates = linkedSetOf<String>()
    for (gp in sig.generics.params.toList()) {
        if (gp is GenericParam.TypeParam) {
            val kt = rustTypeIdentToKotlin(gp.ident.toString())
            if (gp.bounds.isEmpty()) candidates += kt else bounded += kt
        }
    }
    if (candidates.isEmpty()) return emptySet()
    for (pred in sig.generics.whereClause
        ?.predicates
        ?.toList()
        .orEmpty()) {
        if (pred is WherePredicate.TypePredicate && !pred.bounds.isEmpty()) {
            unwrapSynType(pred.boundedTy).unqualifiedPath()?.singleSegment()?.ident?.toString()?.let { raw ->
                bounded += rustTypeIdentToKotlin(raw)
            }
        }
    }
    val nonPhantomUsed = hashSetOf<String>()
    fun visitNonPhantomType(ty: SynType, insidePhantom: Boolean) {
        when (val u = unwrapSynType(ty)) {
            is SynType.Ptr -> visitNonPhantomType(u.elem, insidePhantom = true)
            is SynType.Reference -> visitNonPhantomType(u.elem, insidePhantom = insidePhantom)
            is SynType.Path -> {
                val segs = u.path.segments.toList()
                if (u.qself == null && segs.size == 1 && segs[0].arguments is PathArguments.None) {
                    val kt = rustTypeIdentToKotlin(segs[0].cleanIdent())
                    if (!insidePhantom && kt in candidates) nonPhantomUsed += kt
                    return
                }
                val last = segs.lastOrNull()
                val childPhantom = insidePhantom || (last?.cleanIdent() in PHANTOM_RAW_PTR_TYPE_NAMES)
                for (seg in segs) {
                    val angle = seg.arguments as? PathArguments.AngleBracketed ?: continue
                    for (arg in angle.args.toList()) {
                        if (arg is GenericArgument.TypeArg) visitNonPhantomType(arg.type, childPhantom)
                    }
                }
                u.qself?.let { visitNonPhantomType(it.ty, insidePhantom) }
            }
            is SynType.Slice -> visitNonPhantomType(u.elem, insidePhantom)
            is SynType.Array -> visitNonPhantomType(u.elem, insidePhantom)
            is SynType.Tuple -> u.elems.toList().forEach { visitNonPhantomType(it, insidePhantom) }
            else -> {}
        }
    }
    for (arg in sig.inputs.toList()) {
        if (arg is FnArg.Typed) visitNonPhantomType(arg.patType.ty, insidePhantom = false)
    }
    extractReturnSynType(sig.output)?.let { visitNonPhantomType(it, insidePhantom = false) }
    if (block != null) {
        object : Visit() {
            private var inPhantomArgs = false

            override fun visitType(t: SynType) {
                visitNonPhantomType(t, insidePhantom = inPhantomArgs)
            }

            override fun visitExprMethodCall(e: Expr.MethodCall) {
                visitExpr(e.receiver)
                e.args.toList().forEach(::visitExpr)
                val prev = inPhantomArgs
                if (e.method.toString() == "cast" && e.args.isEmpty()) inPhantomArgs = true
                try {
                    e.turbofish?.args?.toList()?.forEach { arg ->
                        if (arg is GenericArgument.TypeArg) visitType(arg.type)
                    }
                } finally {
                    inPhantomArgs = prev
                }
            }

            override fun visitPath(p: Path) {
                val segs = p.segments.toList()
                val isPhantomPath =
                    segs.lastOrNull()?.cleanIdent() in
                        setOf(
                            "ConstPtr",
                            "MutPtr",
                            "NonNull",
                            "Unique",
                            "AtomicPtr",
                            "const_ptr_layout",
                            "mut_ptr_layout",
                            "null_ptr",
                            "null_mut",
                            "null",
                        )
                for (seg in segs) {
                    val kt = rustTypeIdentToKotlin(seg.cleanIdent())
                    if (!inPhantomArgs && seg.arguments is PathArguments.None && kt in candidates) {
                        nonPhantomUsed += kt
                    }
                    val angle = seg.arguments as? PathArguments.AngleBracketed
                    if (angle != null) {
                        val prev = inPhantomArgs
                        if (isPhantomPath) inPhantomArgs = true
                        try {
                            angle.args.toList().forEach { arg ->
                                if (arg is GenericArgument.TypeArg) visitType(arg.type)
                            }
                        } finally {
                            inPhantomArgs = prev
                        }
                    }
                }
            }
        }.visitBlock(block)
    }
    return candidates.filterTo(linkedSetOf()) { it !in bounded && it !in nonPhantomUsed }
}

private fun buildWitnessTraitMethodNames(traits: Collection<Item.Trait>): Map<String, Set<String>> =
    buildMap<String, MutableSet<String>> {
        for (traitDecl in traits) {
            val traitKt = rustTypeIdentToKotlin(traitDecl.ident.toString().removePrefix("r#"))
            for (tItem in traitDecl.items) {
                if (tItem is TraitItem.Fn && !traitItemHasDocOnlyCfg(tItem) && !tItem.sig.hasSelfReceiver()) {
                    getOrPut(traitKt) { linkedSetOf() } += tItem.sig.cleanFnName()
                }
            }
        }
    }

internal fun extractDeadPrunedNonNominalTypeParams(
    sig: Signature,
    block: Block?,
    nonNominalOnlyTraits: Set<String>,
    ownerGenerics: Generics? = null,
    witnessTraitMethodsByTrait: Map<String, Set<String>> = emptyMap(),
): Set<String> {
    if (block == null || nonNominalOnlyTraits.isEmpty()) return emptySet()
    val sigParams = sig.generics.params.toList()
    val combinedParams =
        if (ownerGenerics != null) {
            ownerGenerics.params.toList() + sigParams
        } else {
            sigParams
        }
    val allWherePreds = collectCombinedWherePredicates(ownerGenerics?.whereClause, null, sig.generics.whereClause)
    val tpTraitBounds = linkedMapOf<String, MutableSet<String>>()
    for (gp in combinedParams) {
        if (gp is GenericParam.TypeParam) {
            val tp = rustTypeIdentToKotlin(gp.ident.toString())
            for (b in gp.bounds.toList()) {
                (b as? TypeParamBound.Trait)?.path?.lastKotlinTypeName()?.let {
                    tpTraitBounds.getOrPut(tp) { linkedSetOf() } += it
                }
            }
        }
    }
    for (pred in allWherePreds) {
        if (pred is WherePredicate.TypePredicate) {
            val tp =
                unwrapSynType(pred.boundedTy)
                    .unqualifiedPath()
                    ?.singleSegment()
                    ?.ident
                    ?.toString()
                    ?.let(::rustTypeIdentToKotlin) ?: continue
            for (b in pred.bounds.toList()) {
                (b as? TypeParamBound.Trait)?.path?.lastKotlinTypeName()?.let {
                    tpTraitBounds.getOrPut(tp) { linkedSetOf() } += it
                }
            }
        }
    }
    val hasPrunableTraitBound =
        tpTraitBounds.values.any { bounds ->
            bounds.any { tr -> tr in nonNominalOnlyTraits }
        }
    if (!hasPrunableTraitBound) return emptySet()

    val directUsedIdents = linkedSetOf<String>()
    val walker =
        object : Visit() {
            override fun visitPath(p: Path) {
                val segs = p.segments.toList()
                // Ignore pure `T::ASSOC::CONST` witness paths and `T::assoc_fn()` witness calls lifted into parameters.
                val firstKt = segs.firstOrNull()?.cleanIdent()?.let(::rustTypeIdentToKotlin)
                val lastRaw = segs.lastOrNull()?.cleanIdent()
                val isWitnessConst = lastRaw != null && isScreamingSnakeName(lastRaw) && segs.size >= 2
                val isWitnessTraitFn =
                    segs.size == 2 &&
                        firstKt != null &&
                        lastRaw != null &&
                        tpTraitBounds[firstKt].orEmpty().any { tr -> tr in nonNominalOnlyTraits && lastRaw in witnessTraitMethodsByTrait[tr].orEmpty() }
                if (!isWitnessConst && !isWitnessTraitFn) {
                    for (seg in segs) {
                        val rawSeg = seg.cleanIdent()
                        if (rawSeg.firstOrNull()?.isUpperCase() == true) {
                            directUsedIdents += rustTypeIdentToKotlin(rawSeg)
                        }
                    }
                }
                super.visitPath(p)
            }

            override fun visitType(t: SynType) {
                when (val u = unwrapSynType(t)) {
                    is SynType.Path -> {
                        for (seg in u.path.segments.toList()) {
                            directUsedIdents += rustTypeIdentToKotlin(seg.cleanIdent())
                        }
                    }
                    else -> {}
                }
                super.visitType(t)
            }
        }
    for (arg in sig.inputs.toList()) {
        if (arg is FnArg.Typed) walker.visitType(arg.patType.ty)
    }
    extractReturnSynType(sig.output)?.let(walker::visitType)
    walker.visitBlock(block)

    return sigParams
        .filterIsInstance<GenericParam.TypeParam>()
        .map { rustTypeIdentToKotlin(it.ident.toString()) }
        .filterTo(linkedSetOf()) { it !in directUsedIdents }
}

internal fun extractStrippedPointerParamTypeParams(
    sig: Signature,
    extraOwnerTypeParams: List<String> = emptyList(),
): List<Pair<Int, String>> {
    val formalSet =
        (
            sig.generics.params
                .toList()
                .filterIsInstance<GenericParam.TypeParam>()
                .map { rustTypeIdentToKotlin(it.ident.toString()) } +
                extraOwnerTypeParams
        ).toSet()
    if (formalSet.isEmpty()) return emptyList()
    val out = mutableListOf<Pair<Int, String>>()
    sig.inputs.toList().filterIsInstance<FnArg.Typed>().forEachIndexed { idx, arg ->
        var inner: SynType = unwrapSynType(arg.patType.ty)
        while (inner is SynType.Reference) inner = unwrapSynType(inner.elem)
        val candidateIdent =
            when (inner) {
                is SynType.Ptr ->
                    unwrapSynType(inner.elem)
                        .unqualifiedPath()
                        ?.singleSegment()
                        ?.ident
                        ?.toString()
                        ?.let(::rustTypeIdentToKotlin)
                is SynType.Path -> {
                    val last = inner.path.segments.last()
                    if (last?.cleanIdent() in setOf("NonNull", "PhantomData")) {
                        (last?.arguments as? PathArguments.AngleBracketed)
                            ?.args
                            ?.toList()
                            ?.singleOrNull()
                            ?.let { (it as? GenericArgument.TypeArg)?.type }
                            ?.let(::unwrapSynType)
                            ?.unqualifiedPath()
                            ?.singleSegment()
                            ?.ident
                            ?.toString()
                            ?.let(::rustTypeIdentToKotlin)
                    } else {
                        null
                    }
                }
                else -> null
            }
        if (candidateIdent != null && candidateIdent in formalSet) {
            out += idx to candidateIdent
        }
    }
    return out
}

internal fun KotlinJ2KEmitter.liftDisambiguatedAssocTypesFromBounds(
    combinedParams: List<GenericParam>,
    ownerWhere: WhereClause?,
    fnWhere: WhereClause?,
    implWhere: WhereClause? = null,
    ownerTypeSimpleName: String? = null,
): LiftedAssocSpec =
    collectDisambiguatedAssocTypesFromBounds(
        combinedParams = combinedParams.filter { it.asKotlinTypeParamName() !in substitutedTypeParamTypes },
        ownerWhere = ownerWhere,
        fnWhere = fnWhere,
        implWhere = implWhere,
        ownerTypeSimpleName = ownerTypeSimpleName ?: currentBoundedTypeName?.headKotlinTypePath(),
        declaredTraitNames = inspector.declaredTraitsByName.filterValues { it.items.isNotEmpty() }.keys,
        isIgnoredTraitBound = { rawIdent, ktTrait, path ->
            ktTrait !in inspector.declaredTypeNames &&
                !hasCrateDeclaredTrait(ktTrait) &&
                rawIdent !in ITERATOR_ASSOC_TRAITS &&
                (rawIdent == "IntoIterator" || isImplicitStdlibSupertraitPath(path))
        },
        lookupDefaultlessAssocs = ::lookupTraitDefaultlessAssocTypes,
    )

internal fun KotlinJ2KEmitter.liftDefaultlessAssocTypesFromBounds(
    combinedParams: List<GenericParam>,
    ownerWhere: WhereClause?,
    fnWhere: WhereClause?,
    implWhere: WhereClause? = null,
    ownerTypeSimpleName: String? = null,
): List<String> =
    liftDisambiguatedAssocTypesFromBounds(
        combinedParams = combinedParams,
        ownerWhere = ownerWhere,
        fnWhere = fnWhere,
        implWhere = implWhere,
        ownerTypeSimpleName = ownerTypeSimpleName,
    ).orderedNames

internal fun KotlinJ2KEmitter.resolveFnGenericLiftingSpec(
    plainCalleeBase: String,
    selfTypeName: String? = null,
): FnGenericLiftingSpec? {
    val simple = plainCalleeBase.substringAfterLast('.')
    if (simple.isEmpty()) return null
    val qualifier = if ('.' in plainCalleeBase) plainCalleeBase.substringBeforeLast('.') else null
    if (qualifier != null) {
        val rawOwner = qualifier.substringAfterLast('.')
        val ownerSimple = if (rawOwner == "Self") selfTypeName?.headKotlinTypePath() else rawOwner
        if (ownerSimple != null) {
            for (impl in file.items.filterIsInstance<Item.Impl>()) {
                if (itemHasDocOnlyCfg(impl)) continue
                val directOwner = extractDirectOwnerTypeName(impl.selfType, impl.generics) ?: continue
                if (directOwner != ownerSimple) continue
                for (implItem in impl.items) {
                    if (implItem !is ImplItem.Fn || implItemHasDocOnlyCfg(implItem)) continue
                    val raw =
                        implItem.sig.ident
                            .toString()
                            .removePrefix("r#")
                    if (raw != simple && rustFunctionIdentToKotlin(raw) != simple) continue
                    val ownerTps =
                        if (!implItem.sig.hasSelfReceiver()) {
                            extractGenericTypeParamsReferencedInSelfType(impl.selfType, impl.generics)
                        } else {
                            emptyList()
                        }
                    val fnTps =
                        implItem.sig.generics.params
                            .toList()
                            .filterIsInstance<GenericParam.TypeParam>()
                            .map { rustTypeIdentToKotlin(it.ident.toString()) }
                    val formalTypeParams = ownerTps + fnTps
                    val liftedAssocs =
                        liftDefaultlessAssocTypesFromBounds(
                            combinedParams =
                                implItem.sig.generics.params
                                    .toList(),
                            ownerWhere = null,
                            fnWhere = implItem.sig.generics.whereClause,
                        )
                    val strippedPtrs = extractStrippedPointerParamTypeParams(implItem.sig, ownerTps)
                    val witnessTraitFns = buildWitnessTraitMethodNames(inspector.declaredTraitsByName.values)
                    val strippedOrphans =
                        extractConvertedTypeParams(implItem.sig) +
                            extractStrippedOrphanTypeParams(implItem.sig, implItem.block) +
                            extractDeadPrunedNonNominalTypeParams(
                                sig = implItem.sig,
                                block = implItem.block,
                                nonNominalOnlyTraits = headerContext.crateNonNominalOnlyTraits,
                                ownerGenerics = impl.generics,
                                witnessTraitMethodsByTrait = witnessTraitFns,
                            )
                    val valueArity = implItem.sig.inputs.count { it is FnArg.Typed }
                    if (formalTypeParams.isNotEmpty() || liftedAssocs.isNotEmpty() || strippedPtrs.isNotEmpty() || strippedOrphans.isNotEmpty()) {
                        return FnGenericLiftingSpec(
                            formalTypeParams = formalTypeParams,
                            liftedAssocs = liftedAssocs,
                            valueArity = valueArity,
                            strippedPointerParamTypeParams = strippedPtrs,
                            prependedOwnerTypeParams = ownerTps,
                            strippedOrphanTypeParams = strippedOrphans,
                        )
                    }
                }
            }
        }
    }
    file.items
        .filterIsInstance<Item.Fn>()
        .firstOrNull { fn ->
            val raw =
                fn.sig.ident
                    .toString()
                    .removePrefix("r#")
            raw == simple || rustFunctionIdentToKotlin(raw) == simple
        }?.let { localFn ->
            val formalTypeParams =
                localFn.sig.generics.params
                    .toList()
                    .filterIsInstance<GenericParam.TypeParam>()
                    .map { rustTypeIdentToKotlin(it.ident.toString()) }
            val liftedAssocs =
                liftDefaultlessAssocTypesFromBounds(
                    combinedParams =
                        localFn.sig.generics.params
                            .toList(),
                    ownerWhere = null,
                    fnWhere = localFn.sig.generics.whereClause,
                )
            val strippedPtrs = extractStrippedPointerParamTypeParams(localFn.sig)
            val witnessTraitFns = buildWitnessTraitMethodNames(inspector.declaredTraitsByName.values)
            val strippedOrphans =
                extractConvertedTypeParams(localFn.sig) +
                    extractStrippedOrphanTypeParams(localFn.sig, localFn.block) +
                    extractDeadPrunedNonNominalTypeParams(
                        sig = localFn.sig,
                        block = localFn.block,
                        nonNominalOnlyTraits = headerContext.crateNonNominalOnlyTraits,
                        witnessTraitMethodsByTrait = witnessTraitFns,
                    )
            val valueArity = localFn.sig.inputs.count { it is FnArg.Typed }
            if (formalTypeParams.isNotEmpty() || liftedAssocs.isNotEmpty() || strippedPtrs.isNotEmpty() || strippedOrphans.isNotEmpty()) {
                return FnGenericLiftingSpec(
                    formalTypeParams = formalTypeParams,
                    liftedAssocs = liftedAssocs,
                    valueArity = valueArity,
                    strippedPointerParamTypeParams = strippedPtrs,
                    strippedOrphanTypeParams = strippedOrphans,
                )
            }
        }
    if (qualifier != null) {
        val rawOwner = qualifier.substringAfterLast('.')
        val ownerSimple = if (rawOwner == "Self") selfTypeName?.headKotlinTypePath() else rawOwner
        if ('.' in qualifier) {
            // A whole path tells the type from the others of its name.
            for (ownerKey in scopedAbiKeysForRenderedType(qualifier)) {
                headerContext.crateFnGenericLiftingSpecs["$ownerKey.$simple"]?.let { return it }
            }
        }
        if (ownerSimple != null) {
            for (ownerKey in scopedAbiKeysForRenderedType(ownerSimple)) {
                headerContext.crateFnGenericLiftingSpecs["$ownerKey.$simple"]?.let { return it }
            }
            headerContext.crateFnGenericLiftingSpecs["$ownerSimple.$simple"]?.let { return it }
        }
    }
    for (key in scopedAbiKeysForRenderedType(plainCalleeBase)) {
        headerContext.crateFnGenericLiftingSpecs[key]?.let { return it }
    }
    importedSimpleNameToPkg[simple]?.let { pkg ->
        headerContext.crateFnGenericLiftingSpecs["$pkg.$simple"]?.let { return it }
    }
    return headerContext.crateFnGenericLiftingSpecs[simple]
}

internal fun KotlinJ2KEmitter.resolveInferredFnPtrCastType(
    castExpr: Expr.Cast,
    selfTypeName: String?,
): SynType.FnPtr? {
    val fnPtr = unwrapSynType(castExpr.ty) as? SynType.FnPtr ?: return null
    val inputsList = fnPtr.inputs.toList()
    val hasInferredInput = inputsList.any { unwrapSynType(it.ty) is SynType.Infer }
    val outReturn = fnPtr.output
    val hasInferredOutput = outReturn is ReturnType.TypeReturn && unwrapSynType(outReturn.ty) is SynType.Infer
    if (!hasInferredInput && !hasInferredOutput) return fnPtr

    val effectiveSelfKt =
        selfTypeName?.headKotlinTypePath()?.takeIf { it.isNotEmpty() }
            ?: (currentStandaloneImplSelfSynType ?: currentAttachedImplSelfSynType)?.let { renderType(it, null).headKotlinTypePath() }
    val targetPathExpr = unwrapParenOrGroupExpr(castExpr.expr) as? Expr.Path ?: return null
    val resolved: Pair<String?, Signature>? =
        if (targetPathExpr.qself != null) {
            val qOwnerKt = renderType(targetPathExpr.qself!!.ty, selfTypeName).headKotlinTypePath()
            val lastSeg = targetPathExpr.path.segments.last()
            lastSeg?.cleanIdent()?.let { rawM ->
                val ktM = rustFunctionIdentToKotlin(rawM)
                resolveMethodSignatureForOwner(qOwnerKt, ktM)
                    ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, qOwnerKt, rawM)?.let { qOwnerKt to it.first }
            }
        } else {
            val segs = targetPathExpr.path.segments.toList()
            when {
                segs.size == 1 -> {
                    val raw = segs[0].cleanIdent()
                    val kt = rustFunctionIdentToKotlin(raw)
                    val localFn =
                        activeLocalBlockItems
                            .filterIsInstance<Item.Fn>()
                            .firstOrNull { !itemHasDocOnlyCfg(it) && (it.sig.cleanFnName() == raw || rustFunctionIdentToKotlin(it.sig.ident.toString()) == kt) }
                            ?: sameFileUniqueTopFn(raw)
                            ?: sameFileUniqueTopFn(kt)
                            ?: CrateFnAstRegistry.lookupTopFn(headerContext.crateFnAstRegistryKey, raw)
                    localFn?.let { null to it.sig }
                }
                segs.size >= 2 -> {
                    val penultRaw = segs[segs.size - 2].cleanIdent()
                    val lastRaw = segs.last().cleanIdent()
                    val lastKt = rustFunctionIdentToKotlin(lastRaw)
                    if (penultRaw == "Self" || penultRaw.firstOrNull()?.isUpperCase() == true) {
                        val ownerKt = if (penultRaw == "Self") effectiveSelfKt else rustTypeIdentToKotlin(penultRaw)
                        ownerKt?.let { ok ->
                            resolveMethodSignatureForOwner(ok, lastKt)
                                ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, ok, lastRaw)?.let { ok to it.first }
                        }
                    } else {
                        val fn = sameFileUniqueTopFn(lastRaw) ?: CrateFnAstRegistry.lookupTopFn(headerContext.crateFnAstRegistryKey, lastRaw)
                        fn?.let { null to it.sig }
                    }
                }
                else -> null
            }
        }
    val (resolvedOwnerKt, sig) = resolved ?: return null
    val ownerReplacementSyn =
        resolvedOwnerKt?.takeIf { it.isNotEmpty() }?.let { ok ->
            SynType.Path(null, Path.from(Ident.new(ok, castExpr.ty.span())))
        }
    val concreteParamTypes =
        sig.inputs.toList().mapNotNull { arg ->
            when (arg) {
                is FnArg.Receiver -> {
                    val baseSelf = ownerReplacementSyn ?: return@mapNotNull null
                    when (val rk = arg.kind) {
                        ReceiverKind.Value -> baseSelf
                        is ReceiverKind.Reference -> SynType.Reference(rk.andToken, rk.lifetime, rk.mutability, baseSelf)
                        is ReceiverKind.Typed -> replaceSelfSynTypeInSig(rk.ty, ownerReplacementSyn)
                    }
                }
                is FnArg.Typed -> replaceSelfSynTypeInSig(arg.patType.ty, ownerReplacementSyn)
            }
        }
    var changed = false
    var nextIdx = 0
    val updatedInputs =
        fnPtr.inputs.copy(
            copyValue = { bareArg ->
                val idx = nextIdx++
                if (unwrapSynType(bareArg.ty) is SynType.Infer) {
                    val rep = concreteParamTypes.getOrNull(idx)
                    if (rep != null) {
                        changed = true
                        bareArg.copy(ty = rep)
                    } else {
                        bareArg
                    }
                } else {
                    bareArg
                }
            },
        )
    val updatedOutput =
        if (hasInferredOutput) {
            when (val sigOut = sig.output) {
                is ReturnType.TypeReturn -> {
                    changed = true
                    sigOut.copy(ty = replaceSelfSynTypeInSig(sigOut.ty, ownerReplacementSyn))
                }
                is ReturnType.Default -> {
                    changed = true
                    sigOut
                }
            }
        } else {
            fnPtr.output
        }
    return if (changed) fnPtr.copy(inputs = updatedInputs, output = updatedOutput) else fnPtr
}

private fun KotlinJ2KEmitter.isUsableInferredPointeeType(ty: String?): Boolean {
    val clean = ty?.removeSuffix("?")?.trim() ?: return false
    if (clean.isEmpty() || clean in setOf("CVoid", "*", "Any?", "Any", "Unit", "Nothing")) return false
    val isBareUnboundTp =
        clean.length == 1 &&
            clean[0].isUpperCase() &&
            clean !in activeTypeParamNames &&
            clean !in inspector.declaredTypeNames &&
            clean !in headerContext.crateSymbolSubpackages
    return !isBareUnboundTp
}

private fun extractPointeeRenderedFromKotlinType(renderedTy: String?): String? {
    val clean = renderedTy?.removeSuffix("?")?.trim() ?: return null
    val head = clean.substringBefore('<').substringAfterLast('.')
    if (head !in setOf("ConstPtr", "MutPtr", "NonNull", "PhantomData", "CPointer") || !clean.endsWith(">")) return null
    val arg = clean.substringAfter('<').dropLast(1).trim()
    return arg.takeIf { it.isNotEmpty() && it != "CVoid" && it != "*" && it != "Any?" }
}

private fun extractOuterPointerElemSynType(synTy: SynType?): SynType? {
    var cur = synTy?.let(::unwrapSynType) ?: return null
    while (cur is SynType.Reference) cur = unwrapSynType(cur.elem)
    return when (cur) {
        is SynType.Ptr -> cur.elem
        is SynType.Path -> {
            val last = cur.path.segments.last()
            if (last?.cleanIdent() in setOf("NonNull", "PhantomData")) {
                (last?.arguments as? PathArguments.AngleBracketed)
                    ?.args
                    ?.toList()
                    ?.singleOrNull()
                    ?.let { (it as? GenericArgument.TypeArg)?.type }
            } else {
                null
            }
        }
        else -> null
    }
}

private fun KotlinJ2KEmitter.extractPointeeRenderedFromSynType(
    synTy: SynType?,
    selfTypeName: String?,
): String? {
    val unwrapped = synTy?.let(::unwrapSynType)
    val isMut =
        (unwrapped is SynType.Ptr && unwrapped.mutability is PointerMutability.Mut) ||
            (unwrapped is SynType.Reference && unwrapped.mutability != null)
    val innerSyn = extractOuterPointerElemSynType(synTy)
    val rawRendered = innerSyn?.let { renderType(it, selfTypeName).trim() } ?: return null
    val rendered =
        if (isMut && rawRendered.startsWith("List<")) {
            "MutableList<${rawRendered.removePrefix("List<")}"
        } else {
            rawRendered
        }
    return rendered.takeIf { it.isNotEmpty() && it != "CVoid" && it != "*" && it != "Any?" }
}

private fun KotlinJ2KEmitter.inferInnerPointerTargetSynType(
    argExpr: Expr,
    selfTypeName: String?,
): SynType? {
    val unwrapped = unwrapParenOrGroupExpr(unwrapTransparentCastExpr(argExpr))
    when (unwrapped) {
        is Expr.Unary -> {
            if (unwrapped.op is UnOp.Deref) {
                inferInnerPointerTargetSynType(unwrapped.expr, selfTypeName)
                    ?.let(::extractOuterPointerElemSynType)
                    ?.let { return it }
            }
        }
        is Expr.MethodCall -> {
            val rawMethod = unwrapped.method.toString().removePrefix("r#")
            if ((rawMethod == "as_ptr" || rawMethod == "as_mut_ptr") && unwrapped.args.isEmpty()) {
                sourceInitializerType(unwrapped)?.let(::extractOuterPointerElemSynType)?.let { return it }
                inferInnerPointerTargetSynType(unwrapped.receiver, selfTypeName)?.let { return it }
            }
        }
        is Expr.Cast -> extractOuterPointerElemSynType(unwrapped.ty)?.let { return it }
        is Expr.Path -> {
            if (unwrapped.qself == null) {
                unwrapped.path.segments.toList().singleOrNull()?.let { seg ->
                    val raw = seg.cleanIdent()
                    val localKt = scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw)
                    currentSourceParameterTypes[localKt]?.let(::extractOuterPointerElemSynType)?.let { return it }
                }
            }
        }
        is Expr.Field -> {
            val owner = inferExprRenderedType(unwrapped.base, selfTypeName)?.headKotlinTypePath()
            if (!owner.isNullOrEmpty()) {
                val fieldKtName =
                    when (val m = unwrapped.member) {
                        is Member.Named -> rustFieldIdentToKotlin(m.ident.toString())
                        is Member.Unnamed ->
                            tupleFieldPropertyName(
                                m.index.index.toInt(),
                                inspector.tupleStructArityByType[owner] ?: 1,
                            )
                    }
                inspector.structFieldSynTypesByType[owner]
                    ?.get(fieldKtName)
                    ?.let(::extractOuterPointerElemSynType)
                    ?.let { return it }
            }
        }
        else -> Unit
    }
    return sourceInitializerType(unwrapped)?.let(::extractOuterPointerElemSynType)
}

private fun KotlinJ2KEmitter.extractWrapperPointeeFromRenderedType(
    recvTy: String?,
    allowGenericFallback: Boolean = false,
): String? {
    val cleanRecv = recvTy?.removeSuffix("?")?.trim() ?: return null
    val head = cleanRecv.substringBefore('<').substringAfterLast('.')
    return when (head) {
        "List", "MutableList", "ArrayList", "Slice", "MutableSlice", "Array", "Vec", "Box",
        "Retained", "Allocated", "PartialInit", "Weak", "NonNull",
        ->
            cleanRecv
                .takeIf { it.endsWith(">") }
                ?.substringAfter('<')
                ?.dropLast(1)
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != "*" }
        "UByteArray" -> "UByte"
        "ByteArray" -> "Byte"
        "UShortArray" -> "UShort"
        "ShortArray" -> "Short"
        "UIntArray" -> "UInt"
        "IntArray" -> "Int"
        "ULongArray" -> "ULong"
        "LongArray" -> "Long"
        "FloatArray" -> "Float"
        "DoubleArray" -> "Double"
        "BooleanArray" -> "Boolean"
        "String" -> "UByte"
        else ->
            if (allowGenericFallback) {
                cleanRecv
                    .asKotlinRenderedType()
                    ?.singleTypeArg
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it != "*" }
            } else {
                null
            }
    }
}

internal fun KotlinJ2KEmitter.inferErasedPointerPointeeRenderedType(
    argExpr: Expr,
    selfTypeName: String?,
): String? {
    val unwrapped = unwrapParenOrGroupExpr(unwrapTransparentCastExpr(argExpr))
    when (unwrapped) {
        is Expr.Unary -> {
            if (unwrapped.op is UnOp.Deref) {
                inferInnerPointerTargetSynType(unwrapped.expr, selfTypeName)
                    ?.let { extractPointeeRenderedFromSynType(it, selfTypeName) }
                    ?.let { return it }
            }
        }
        is Expr.MethodCall -> {
            val rawMethod = unwrapped.method.toString().removePrefix("r#")
            if (rawMethod in setOf("cast", "cast_mut", "cast_const", "cast_init") && unwrapped.args.isEmpty()) {
                val turbo =
                    unwrapped.turbofish
                        ?.args
                        ?.toList()
                        ?.singleOrNull()
                        ?.let { (it as? GenericArgument.TypeArg)?.type }
                if (turbo != null) {
                    val rendered = renderType(turbo, selfTypeName).trim()
                    if (rendered.isNotEmpty() && rendered != "CVoid" && rendered != "*" && rendered != "Any?") {
                        return rendered
                    }
                }
                val innerPointee =
                    inferErasedPointerPointeeRenderedType(unwrapped.receiver, selfTypeName)
                        ?: rawPointerPointeeType(inferExprRenderedType(unwrapped.receiver, selfTypeName))
                if (innerPointee != null) {
                    return if (rawMethod == "cast_init") {
                        unwrapMaybeUninitRenderedInner(innerPointee) ?: innerPointee
                    } else {
                        innerPointee
                    }
                }
                if (rawMethod == "cast_init") {
                    val selfSingleTp =
                        selfTypeName
                            ?.asKotlinRenderedType()
                            ?.typeArgs
                            ?.singleOrNull()
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() && it != "*" && it != "Any?" }
                    if (selfSingleTp != null) return selfSingleTp
                }
            }
            if ((rawMethod == "as_ptr" || rawMethod == "as_mut_ptr" || rawMethod == "as_nonnull_ptr") && unwrapped.args.isEmpty()) {
                sourceInitializerType(unwrapped)
                    ?.let { extractPointeeRenderedFromSynType(it, selfTypeName) }
                    ?.let { return it }
                extractWrapperPointeeFromRenderedType(
                    inferExprRenderedType(unwrapped.receiver, selfTypeName),
                    allowGenericFallback = rawMethod == "as_nonnull_ptr",
                )?.let { return it }
                inferErasedPointerPointeeRenderedType(unwrapped.receiver, selfTypeName)?.let { return it }
            }
        }
        is Expr.Call -> {
            val fnPath = (unwrapParenOrGroupExpr(unwrapped.func) as? Expr.Path)?.takeIf { it.qself == null }
            val segs =
                fnPath
                    ?.path
                    ?.segments
                    ?.toList()
                    .orEmpty()
            val lastSeg = segs.lastOrNull()
            val rawCallName = lastSeg?.cleanIdent()
            if (segs.size >= 2 &&
                rawCallName in setOf("as_ptr", "as_mut_ptr", "as_nonnull_ptr", "into_raw") &&
                unwrapped.args.size == 1
            ) {
                val arg0Expr = unwrapped.args.first()!!
                extractWrapperPointeeFromRenderedType(
                    inferExprRenderedType(arg0Expr, selfTypeName),
                    allowGenericFallback = rawCallName == "as_nonnull_ptr",
                )?.let { return it }
            }
            if (segs.size >= 2 &&
                segs[segs.lastIndex - 1].cleanIdent() == "NonNull" &&
                rawCallName in setOf("from", "from_ref", "from_mut", "new", "new_unchecked") &&
                unwrapped.args.size == 1
            ) {
                val arg0Expr = unwrapped.args.first()!!
                inferExprRenderedType(arg0Expr, selfTypeName)
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it !in setOf("*", "Any?", "ConstPtr", "MutPtr", "NonNull") }
                    ?.let { return it }
                inferErasedPointerPointeeRenderedType(arg0Expr, selfTypeName)?.let { return it }
                val arg0PathIdent = singlePlainPathCleanIdent(arg0Expr)
                if (arg0PathIdent != null && currentEnclosingReturnRenderedType == null) {
                    val selfT =
                        selfTypeName
                            ?.asKotlinRenderedType()
                            ?.typeArgs
                            ?.firstOrNull()
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() && it != "*" && it != "Any?" }
                    if (selfT != null) return "MutableList<$selfT>"
                }
            }
            if (segs.size == 1 && rawCallName != null) {
                val ktCallName = rustFunctionIdentToKotlin(rawCallName)
                val targetFn =
                    file.items.filterIsInstance<Item.Fn>().firstOrNull { fn ->
                        !itemHasDocOnlyCfg(fn) &&
                            fn.sig.ident
                                .toString()
                                .removePrefix("r#")
                                .let { it == rawCallName || rustFunctionIdentToKotlin(it) == ktCallName }
                    }
                val out = targetFn?.sig?.output
                if (out is ReturnType.TypeReturn) {
                    val extracted = extractPointeeRenderedFromSynType(out.ty, selfTypeName)?.takeIf(::isUsableInferredPointeeType)
                    if (extracted != null) {
                        val formalParams =
                            targetFn.sig.generics.params
                                .toList()
                                .filterIsInstance<GenericParam.TypeParam>()
                                .map { rustTypeIdentToKotlin(it.ident.toString()) }
                        val explicitAngleArgs =
                            (lastSeg.arguments as? PathArguments.AngleBracketed)
                                ?.args
                                ?.toList()
                                ?.mapNotNull { (it as? GenericArgument.TypeArg)?.type?.let { ty -> renderType(ty, selfTypeName).trim() } }
                                .orEmpty()
                        val idx = formalParams.indexOf(extracted)
                        if (idx >= 0 && idx < explicitAngleArgs.size) {
                            val substituted = explicitAngleArgs[idx]
                            if (isUsableInferredPointeeType(substituted)) {
                                return substituted
                            }
                        }
                        if ((idx < 0 || extracted in activeTypeParamNames) && isUsableInferredPointeeType(extracted)) {
                            return extracted
                        }
                    }
                }
            } else if (segs.size >= 2 && lastSeg != null) {
                val penultRaw = segs[segs.size - 2].cleanIdent()
                val rawMethod = lastSeg.cleanIdent()
                val methodKt = rustFunctionIdentToKotlin(rawMethod)
                val ownerKt =
                    when {
                        penultRaw == "Self" -> selfTypeName?.headKotlinTypePath()
                        penultRaw.firstOrNull()?.isUpperCase() == true -> rustTypeIdentToKotlin(penultRaw)
                        else -> null
                    }
                if (ownerKt != null) {
                    val sigAndGen =
                        CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, ownerKt, rawMethod)?.let { it.first to it.third }
                            ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, ownerKt, methodKt)?.let { it.first to it.third }
                            ?: resolveMethodSignatureForOwner(ownerKt, methodKt)?.let { (_, s) -> s to Generics() }
                    if (sigAndGen != null) {
                        val (sig, ownerGen) = sigAndGen
                        val out = sig.output
                        if (out is ReturnType.TypeReturn) {
                            val rawPointeeSyn = extractOuterPointerElemSynType(out.ty)
                            if (rawPointeeSyn != null) {
                                val ownerTps =
                                    ownerGen.params
                                        .toList()
                                        .filterIsInstance<GenericParam.TypeParam>()
                                        .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                                val syntheticSelf =
                                    if (ownerTps.isEmpty()) {
                                        SynType.Path(null, Path.from(Ident.new(ownerKt, unwrapped.span())))
                                    } else {
                                        SynAstFragmentParser.parseSynTypeFromString("$ownerKt<${ownerTps.joinToString(", ")}>")
                                    }
                                val explicitTypeArgs =
                                    (lastSeg.arguments as? PathArguments.AngleBracketed)
                                        ?.args
                                        ?.toList()
                                        ?.filterIsInstance<GenericArgument.TypeArg>()
                                        ?.map { it.type }
                                        .orEmpty()
                                val substSig = sig.copy(output = out.copy(ty = rawPointeeSyn))
                                val inferredPointee =
                                    substituteCallReturnType(
                                        sig = substSig,
                                        implGenerics = ownerGen,
                                        implSelfType = syntheticSelf,
                                        explicitTypeArgs = explicitTypeArgs,
                                        callArgs = unwrapped.args.toList(),
                                        selfTypeName = selfTypeName,
                                    )
                                if (isUsableInferredPointeeType(inferredPointee)) {
                                    return inferredPointee
                                }
                            }
                        }
                    }
                }
            }
        }
        is Expr.Cast -> {
            extractPointeeRenderedFromSynType(unwrapped.ty, selfTypeName)
                ?.takeIf(::isUsableInferredPointeeType)
                ?.let { return it }
        }
        is Expr.Path -> {
            if (unwrapped.qself == null) {
                unwrapped.path.segments.toList().singleOrNull()?.let { seg ->
                    val raw = seg.cleanIdent()
                    val localKt = scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw)
                    currentSourceParameterTypes[localKt]
                        ?.let { extractPointeeRenderedFromSynType(it, selfTypeName) }
                        ?.takeIf(::isUsableInferredPointeeType)
                        ?.let { return it }
                }
            }
        }
        is Expr.Field -> {
            val owner = inferExprRenderedType(unwrapped.base, selfTypeName)?.headKotlinTypePath()
            if (!owner.isNullOrEmpty()) {
                val fieldKtName =
                    when (val m = unwrapped.member) {
                        is Member.Named -> rustFieldIdentToKotlin(m.ident.toString())
                        is Member.Unnamed ->
                            tupleFieldPropertyName(
                                m.index.index.toInt(),
                                inspector.tupleStructArityByType[owner] ?: 1,
                            )
                    }
                inspector.structFieldSynTypesByType[owner]
                    ?.get(fieldKtName)
                    ?.let { extractPointeeRenderedFromSynType(it, selfTypeName) }
                    ?.takeIf(::isUsableInferredPointeeType)
                    ?.let { return it }
            }
        }
        else -> Unit
    }
    sourceInitializerType(unwrapped)
        ?.let { extractPointeeRenderedFromSynType(it, selfTypeName) }
        ?.takeIf(::isUsableInferredPointeeType)
        ?.let { return it }
    return extractPointeeRenderedFromKotlinType(inferExprRenderedType(unwrapped, selfTypeName))
        ?.takeIf(::isUsableInferredPointeeType)
}

internal fun KotlinJ2KEmitter.augmentCalleeGenericTypeArgs(
    plainCalleeBase: String,
    explicitGenericArgs: List<GenericArgument>,
    rawArgs: List<Expr>,
    currentTypeArgsSuffix: String,
    selfTypeName: String?,
): String {
    val calleeSimple = plainCalleeBase.substringAfterLast('.')
    if (explicitGenericArgs.isEmpty() &&
        currentTypeArgsSuffix.isEmpty() &&
        calleeSimple in setOf("dropInPlace", "sliceFromRawPartsMut", "sliceFromRawParts") &&
        rawArgs.isNotEmpty()
    ) {
        val inferred =
            inferErasedPointerPointeeRenderedType(rawArgs[0], selfTypeName)
                ?: if (calleeSimple == "dropInPlace") {
                    inferExprRenderedType(rawArgs[0], selfTypeName)
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.takeIf {
                            it.isNotEmpty() &&
                                it.headKotlinTypePath().simpleKotlinTypeName() !in
                                setOf("ConstPtr", "MutPtr", "NonNull", "Any", "Nothing", "Unit", "*") &&
                                !hasOutOfScopeTypeNames(it)
                        }
                } else {
                    val expected = currentExpectedParseTargetType ?: currentEnclosingReturnRenderedType
                    expected?.let { target ->
                        val cleanTarget = target.removeSuffix("?").trim()
                        val targetHead = cleanTarget.substringBefore('<').substringAfterLast('.')
                        if (targetHead in setOf("List", "MutableList", "ArrayList", "Slice", "MutableSlice") && cleanTarget.endsWith(">")) {
                            cleanTarget
                                .substringAfter('<')
                                .dropLast(1)
                                .trim()
                                .takeIf { it.isNotEmpty() && it != "*" && it != "Any?" }
                        } else {
                            inferEmptyListElementTypeFromReturn(cleanTarget)
                        }
                    }
                }
        if (inferred != null) {
            return "<$inferred>"
        }
    }
    if (explicitGenericArgs.isEmpty() &&
        currentTypeArgsSuffix.isEmpty() &&
        inTraitDefaultMethodBody &&
        currentEnclosingTraitDecl != null &&
        plainCalleeBase.startsWith("this.")
    ) {
        val traitMethod =
            currentEnclosingTraitDecl
                ?.items
                ?.filterIsInstance<TraitItem.Fn>()
                ?.firstOrNull { rustFunctionIdentToKotlin(it.sig.cleanFnName()) == calleeSimple }
        if (traitMethod != null) {
            val fnParams =
                traitMethod.sig.generics.params
                    .toList()
            val liftedAssocs =
                liftDefaultlessAssocTypesFromBounds(
                    combinedParams = fnParams,
                    ownerWhere = null,
                    fnWhere = traitMethod.sig.generics.whereClause,
                )
            val orphanTps = extractStrippedOrphanTypeParams(traitMethod.sig, traitMethod.default)
            val fnTps =
                fnParams
                    .filterIsInstance<GenericParam.TypeParam>()
                    .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                    .filter { it !in substitutedTypeParamTypes && it !in orphanTps }
            val allTypeArgs = (liftedAssocs + fnTps).distinct()
            if (liftedAssocs.isNotEmpty() && allTypeArgs.all { it in activeTypeParamNames }) {
                return "<${allTypeArgs.joinToString(", ")}>"
            }
        }
    }
    val spec = resolveFnGenericLiftingSpec(plainCalleeBase, selfTypeName) ?: return currentTypeArgsSuffix
    fun resolveLiftedAssocArgs(singleExplicitTypeKt: String?): List<String>? {
        if (spec.liftedAssocs.isEmpty()) return emptyList()
        if (spec.liftedAssocs.all { it in activeTypeParamNames }) {
            return spec.liftedAssocs
        }
        if (singleExplicitTypeKt != null) {
            val resolved =
                spec.liftedAssocs.map { assoc ->
                    if (assoc in activeTypeParamNames) {
                        assoc
                    } else {
                        resolveOwnerAssocTypeForLifting(singleExplicitTypeKt, assoc, selfTypeName) ?: return null
                    }
                }
            return resolved
        }
        return null
    }
    val explicitTypeArgs = explicitGenericArgs.filterIsInstance<GenericArgument.TypeArg>()
    if (explicitTypeArgs.isNotEmpty() && currentTypeArgsSuffix.startsWith("<") && currentTypeArgsSuffix.endsWith(">")) {
        if (spec.strippedOrphanTypeParams.isNotEmpty()) {
            val retainedArgs =
                explicitTypeArgs.mapIndexedNotNull { idx, arg ->
                    val nonPrependedIdx = idx + spec.prependedOwnerTypeParams.size
                    val tpName = spec.formalTypeParams.getOrNull(nonPrependedIdx) ?: spec.formalTypeParams.getOrNull(idx)
                    // What follows the types is the value of a const parameter, which reads as a type when it is a path.
                    if (tpName == null || tpName in spec.strippedOrphanTypeParams) {
                        null
                    } else {
                        renderType(arg.type, selfTypeName)
                    }
                }
            return if (retainedArgs.isEmpty()) "" else "<${retainedArgs.joinToString(", ")}>"
        }
        if (spec.prependedOwnerTypeParams.isNotEmpty() &&
            explicitTypeArgs.size + spec.prependedOwnerTypeParams.size == spec.formalTypeParams.size
        ) {
            val ownerBaseFromCallee = plainCalleeBase.substringBeforeLast('.', missingDelimiterValue = "").substringAfterLast('.')
            val ownerArgs =
                rawArgs.firstOrNull()?.let { arg0 ->
                    inferExprRenderedType(arg0, selfTypeName)
                        ?.asKotlinRenderedType()
                        ?.takeIf { it.headPath.simpleKotlinTypeName() == ownerBaseFromCallee && it.typeArgs.size == spec.prependedOwnerTypeParams.size }
                        ?.typeArgs
                } ?: selfTypeName
                    ?.asKotlinRenderedType()
                    ?.takeIf { it.headPath.simpleKotlinTypeName() == ownerBaseFromCallee && it.typeArgs.size == spec.prependedOwnerTypeParams.size }
                    ?.typeArgs
            if (ownerArgs != null) {
                val inner = currentTypeArgsSuffix.substring(1, currentTypeArgsSuffix.length - 1).trim()
                val explicitRendered = if (inner.isEmpty()) emptyList() else listOf(inner)
                val extraAssocs =
                    if (spec.liftedAssocs.isNotEmpty()) {
                        resolveLiftedAssocArgs(explicitTypeArgs.singleOrNull()?.let { renderType(it.type, selfTypeName) }).orEmpty()
                    } else {
                        emptyList()
                    }
                return "<${(extraAssocs + ownerArgs + explicitRendered).joinToString(", ")}>"
            }
        }
        if (explicitTypeArgs.size == spec.formalTypeParams.size && spec.liftedAssocs.isNotEmpty()) {
            val singleExplicitKt = explicitTypeArgs.singleOrNull()?.let { renderType(it.type, selfTypeName) }
            val extraAssocs = resolveLiftedAssocArgs(singleExplicitKt) ?: return currentTypeArgsSuffix
            if (extraAssocs.isNotEmpty()) {
                val inner = currentTypeArgsSuffix.substring(1, currentTypeArgsSuffix.length - 1).trim()
                val joined = if (inner.isEmpty()) extraAssocs.joinToString(", ") else "${extraAssocs.joinToString(", ")}, $inner"
                return "<$joined>"
            }
        }
        return currentTypeArgsSuffix
    }
    if (explicitGenericArgs.isEmpty() &&
        currentTypeArgsSuffix.isEmpty() &&
        spec.strippedPointerParamTypeParams.isNotEmpty() &&
        rawArgs.size == spec.valueArity
    ) {
        val inferredByFormal = linkedMapOf<String, String>()
        if (spec.formalTypeParams.size == 1) {
            val singleFormal = spec.formalTypeParams.single()
            val ownerSimple =
                if ('.' in plainCalleeBase) {
                    val rawOwner = plainCalleeBase.substringBeforeLast('.').substringAfterLast('.')
                    if (rawOwner == "Self") selfTypeName?.headKotlinTypePath() else rawOwner
                } else {
                    null
                }
            val rawExpected = currentExpectedParseTargetType ?: currentEnclosingReturnRenderedType
            val expected =
                rawExpected
                    ?.let { if (ownerSimple != "Result" && ownerSimple != "RustResult") rustResultOkPayloadType(it) ?: it else it }
                    ?.removeSuffix("?")
                    ?.trim()
            if (ownerSimple != null &&
                expected != null &&
                expected.substringBefore('<').substringAfterLast('.') == ownerSimple &&
                expected.endsWith(">")
            ) {
                val expectedArgs = KotlinTokenWalker.splitTopLevelCommaList(expected.substringAfter('<').dropLast(1))
                val fallbackArg = expectedArgs.singleOrNull()?.trim()
                if (!fallbackArg.isNullOrEmpty() && fallbackArg != "*" && fallbackArg != "CVoid" && fallbackArg != "Any?") {
                    val resolvedArg =
                        if ('<' in fallbackArg &&
                            singleFormal in activeTypeParamNames &&
                            KotlinTokenWalker(fallbackArg).containsIdentifier(singleFormal)
                        ) {
                            singleFormal
                        } else {
                            fallbackArg
                        }
                    inferredByFormal[singleFormal] = resolvedArg
                }
            } else if (ownerSimple != null &&
                rawArgs.isEmpty() &&
                singleFormal in activeTypeParamNames
            ) {
                inferredByFormal[singleFormal] = singleFormal
            }
        }
        for ((paramIdx, formalTp) in spec.strippedPointerParamTypeParams) {
            if (formalTp in inferredByFormal) continue
            val argExpr = rawArgs.getOrNull(paramIdx) ?: continue
            val renderedInner = inferErasedPointerPointeeRenderedType(argExpr, selfTypeName) ?: continue
            inferredByFormal[formalTp] = renderedInner
        }
        if (inferredByFormal.size < spec.formalTypeParams.size &&
            spec.liftedAssocs.isEmpty() &&
            currentExpectedParseTargetType == null &&
            spec.formalTypeParams.all { it in inferredByFormal || spec.strippedPointerParamTypeParams.any { p -> p.second == it } }
        ) {
            for ((paramIdx, formalTp) in spec.strippedPointerParamTypeParams) {
                if (formalTp !in inferredByFormal) {
                    val unwrappedArg = rawArgs.getOrNull(paramIdx)?.let(::unwrapParenOrGroupExpr)
                    val isUntypedNullPtrCall =
                        unwrappedArg is Expr.Call &&
                            unwrappedArg.args.isEmpty() &&
                            run {
                                val fnPath = unwrapParenOrGroupExpr(unwrappedArg.func) as? Expr.Path ?: return@run false
                                if (fnPath.qself != null) return@run false
                                val lastSeg =
                                    fnPath.path.segments
                                        .toList()
                                        .lastOrNull() ?: return@run false
                                val lastIdent = lastSeg.cleanIdent()
                                (lastIdent == "null" || lastIdent == "null_mut") && lastSeg.arguments is PathArguments.None
                            }
                    if (isUntypedNullPtrCall) {
                        inferredByFormal[formalTp] = "Any?"
                    }
                }
            }
        }
        if (inferredByFormal.size == spec.formalTypeParams.size) {
            val formalArgs = spec.formalTypeParams.mapNotNull(inferredByFormal::get)
            val singleFormalKt = formalArgs.singleOrNull()
            val extraAssocs = resolveLiftedAssocArgs(singleFormalKt) ?: return currentTypeArgsSuffix
            return "<${(extraAssocs + formalArgs).joinToString(", ")}>"
        }
    }
    return currentTypeArgsSuffix
}

private class TypeParamWitnessAnalyzer(
    private val emitter: KotlinJ2KEmitter,
    private val sig: Signature,
    private val combinedParams: List<GenericParam>,
    private val ownerWhere: WhereClause?,
    private val implWhere: WhereClause?,
    private val fnWhere: WhereClause?,
    private val block: Block,
    private val selfTypeName: String?,
    private val orderedTypeParams: List<String>,
    private val suppressedBoundsOut: MutableMap<String, MutableSet<String>>,
) {
    private val fnTypeParams: Set<String> = orderedTypeParams.toSet()
    private val boundsByTp = linkedMapOf<String, MutableSet<String>>()
    private val assocBindingsByTp = linkedMapOf<String, MutableMap<String, SynType>>()
    private val boundTraitPathsByTp = linkedMapOf<String, MutableList<Path>>()
    private val localRawTypes = linkedMapOf<String, String>()
    private val localRenderedTypes = linkedMapOf<String, String>()
    private val paramSynTypes = linkedMapOf<String, SynType>()
    private val discovered = linkedMapOf<Pair<String, String>, String>()
    private val transitiveWitnessSpecs = linkedMapOf<Pair<String, String>, TypeParamWitnessSpec>()
    private val ufcsTraitsByKey = linkedMapOf<Pair<String, String>, LinkedHashSet<String>>()
    private val observedCallSites = linkedMapOf<Pair<String, String>, MutableList<Pair<List<Expr>, String?>>>()
    private val fnRetRendered: String? by lazy(LazyThreadSafetyMode.NONE) {
        extractReturnSynType(sig.output)?.let { emitter.renderType(it, selfTypeName) }
    }
    private val fnResultOkPayload: String? by lazy(LazyThreadSafetyMode.NONE) { rustResultOkPayloadType(fnRetRendered) }

    fun analyze(): List<TypeParamWitnessSpec> {
        collectParamTraitBounds()
        emitter.currentTypeParamTraitBounds = boundsByTp.mapValues { it.value.toSet() }
        val mergedAssocBindings = emitter.currentTypeParamAssocBindings.toMutableMap()
        for ((k, v) in assocBindingsByTp) {
            mergedAssocBindings[k] = mergedAssocBindings[k].orEmpty() + v
        }
        emitter.currentTypeParamAssocBindings = mergedAssocBindings
        emitter.currentTypeParamBoundTraitPaths = boundTraitPathsByTp.mapValues { it.value.toList() }
        val defaultBoundedParams = orderedTypeParams.filter { "Default" in boundsByTp[it].orEmpty() }
        seedParameterLocalTypes()
        scanTupleStructPatternBindings()
        scanBodyForWitnessCalls(defaultBoundedParams)

        val methodOrder = listOf("peek", "parse", "default", "clone", "from")
        val sortedEntries =
            discovered.entries.sortedWith(
                compareBy<Map.Entry<Pair<String, String>, String>> { entry ->
                    orderedTypeParams.indexOf(entry.value).let { if (it < 0) 999 else it }
                }.thenBy { entry ->
                    methodOrder.indexOf(entry.key.second).let { if (it < 0) 999 else it }
                }.thenBy { entry ->
                    entry.key.second
                },
            )

        recordSuppressedBounds(sortedEntries)
        return sortedEntries.map { (keyPair, actualTp) -> buildWitnessSpec(keyPair, actualTp) }
    }

    private fun collectParamTraitBounds() {
        fun recordBounds(tpName: String, bounds: List<TypeParamBound>, allowAssocKey: Boolean = false) {
            if (!allowAssocKey && tpName !in fnTypeParams) return
            val set = boundsByTp.getOrPut(tpName) { linkedSetOf() }
            val pathList = boundTraitPathsByTp.getOrPut(tpName) { mutableListOf() }
            for (b in bounds) {
                if (b is TypeParamBound.Trait && b.maybe == null) {
                    b.path.lastKotlinTypeName()?.let(set::add)
                    pathList += b.path
                    val lastArgs =
                        (
                            b.path.segments
                                .toList()
                                .lastOrNull()
                                ?.arguments as? PathArguments.AngleBracketed
                        )?.args?.toList().orEmpty()
                    for (ga in lastArgs) {
                        when (ga) {
                            is GenericArgument.AssocTypeArg -> {
                                val assocKt =
                                    rustTypeIdentToKotlin(
                                        ga.assoc.ident
                                            .toString()
                                            .removePrefix("r#"),
                                    )
                                val tpAssocMap = assocBindingsByTp.getOrPut(tpName) { linkedMapOf() }
                                if (assocKt !in tpAssocMap) tpAssocMap[assocKt] = ga.assoc.ty
                            }
                            is GenericArgument.ConstraintArg -> {
                                val assocKt = rustTypeIdentToKotlin(ga.constraint.ident.cleanIdent())
                                recordBounds(assocKt, ga.constraint.bounds.toList(), allowAssocKey = true)
                            }
                            else -> {}
                        }
                    }
                    if (b.path.lastKotlinTypeName() == "Residual") {
                        val posOut = lastArgs.filterIsInstance<GenericArgument.TypeArg>().firstOrNull()?.type
                        boundsByTp.getOrPut("TryType") { linkedSetOf() } += "Try"
                        val tryAssocMap = assocBindingsByTp.getOrPut("TryType") { linkedMapOf() }
                        if (posOut != null && "Output" !in tryAssocMap) {
                            tryAssocMap["Output"] = posOut
                        }
                        if ("Residual" !in tryAssocMap && tpName in fnTypeParams) {
                            tryAssocMap["Residual"] =
                                SynType.Path(
                                    null,
                                    Path.from(Ident.new(tpName, Span.callSite())),
                                )
                        }
                    }
                }
            }
        }
        for (gp in combinedParams) {
            if (gp is GenericParam.TypeParam) {
                recordBounds(rustTypeIdentToKotlin(gp.ident.toString()), gp.bounds.toList())
            }
        }
        for (pred in collectCombinedWherePredicates(ownerWhere, implWhere, fnWhere)) {
            if (pred is WherePredicate.TypePredicate) {
                val deferredAliasProjection = emitter.genericProjectedTypeAliasName(pred.boundedTy)
                if (deferredAliasProjection == null) {
                    recordBounds(emitter.renderType(pred.boundedTy, selfTypeName), pred.bounds.toList())
                }
                (deferredAliasProjection ?: extractAssocProjectionNameFromType(pred.boundedTy))?.let { assocKt ->
                    recordBounds(assocKt, pred.bounds.toList(), allowAssocKey = true)
                }
            }
        }
        var changed = true
        while (changed) {
            changed = false
            val snapshotTraits = boundsByTp.values.flatten().toSet()
            for (traitDecl in expandTraitDeclsWithSupertraits(snapshotTraits)) {
                for (item in traitDecl.items) {
                    if (item is TraitItem.AssocType) {
                        val assocKt = rustTypeIdentToKotlin(item.ident.toString().removePrefix("r#"))
                        if (assocKt in fnTypeParams) {
                            val beforeSize = boundsByTp[assocKt]?.size ?: 0
                            recordBounds(assocKt, item.bounds.toList(), allowAssocKey = true)
                            if ((boundsByTp[assocKt]?.size ?: 0) > beforeSize) changed = true
                        }
                    }
                }
            }
        }
    }

    private fun seedParameterLocalTypes() {
        for (arg in sig.inputs.toList()) {
            if (arg is FnArg.Typed) {
                val rawIdent = emitter.extractRawParamIdent(arg.patType.pat) ?: continue
                paramSynTypes[rawIdent] = arg.patType.ty
                val renderedTy = emitter.renderType(arg.patType.ty, selfTypeName)
                localRenderedTypes[rustValueIdentToKotlin(rawIdent)] = renderedTy
                if (renderedTy in fnTypeParams) localRawTypes[rawIdent] = renderedTy
            }
        }
    }

    private fun scanTupleStructPatternBindings() {
        val patScanner =
            object : ScopedBlockAstVisitor() {
                override fun visitPatTupleStruct(p: Pat.TupleStruct) {
                    val segList = p.path.segments.toList()
                    val variantKey =
                        segList
                            .filter { it.ident.toString() !in IGNORED_PATH_PREFIXES }
                            .joinToString(".") { rustTypeIdentToKotlin(it.ident.toString()) }
                    val fieldTys =
                        emitter.inspector.enumVariantFieldTypes[variantKey]
                            ?: emitter.inspector.enumVariantFieldTypes[variantKey.substringAfterLast('.')]
                    if (fieldTys != null) {
                        for ((idx, sub) in p.elems.toList().withIndex()) {
                            val rawSub = emitter.extractRawParamIdent(sub)
                            val fTy = fieldTys.getOrNull(idx)?.let { emitter.renderType(it, selfTypeName) }
                            if (rawSub != null && fTy != null) {
                                localRenderedTypes[rustValueIdentToKotlin(rawSub)] = fTy
                                if (fTy in fnTypeParams) localRawTypes[rawSub] = fTy
                            }
                        }
                    }
                    super.visitPatTupleStruct(p)
                }
            }
        patScanner.visitBlock(block)
    }

    private fun findTraitConstRenderedType(actualTp: String, constRaw: String): String? {
        if (!emitter.isScreamingSnakeIdent(constRaw) || constRaw in SIZED_TYPE_PROPERTY_NAMES) return null
        if (emitter.findBlanketTraitConstSpec(traitNameOrNull = null, constRaw = constRaw) != null) return null
        val tpBounds = boundsByTp[actualTp].orEmpty()
        val bounded = expandTraitDeclsWithSupertraits(tpBounds)
        val hasDirectTpReceiver =
            actualTp in orderedTypeParams &&
                (
                    selfTypeName?.headKotlinTypePath() == actualTp ||
                        localRenderedTypes.values.any { it == actualTp }
                )
        if (hasDirectTpReceiver) {
            val inDirectBound =
                bounded.any { traitDecl ->
                    val traitKt = rustTypeIdentToKotlin(traitDecl.ident.toString().removePrefix("r#"))
                    !emitter.isNonNominalOnlyTrait(traitKt) &&
                        traitDecl.items.any { tItem ->
                            tItem is TraitItem.Const && tItem.ident.toString().removePrefix("r#") == constRaw
                        }
                } ||
                    tpBounds.any { tr ->
                        !emitter.isNonNominalOnlyTrait(tr) &&
                            "$tr.$constRaw" in emitter.headerContext.externalTraitConstTypes
                    }
            if (inDirectBound) return null
        }
        val searchTraits = (bounded + emitter.inspector.declaredTraitsByName.values).distinctBy { it.ident.toString() }
        val localMatched =
            searchTraits.firstNotNullOfOrNull { traitDecl ->
                traitDecl.items.firstOrNull { tItem ->
                    tItem is TraitItem.Const && tItem.ident.toString().removePrefix("r#") == constRaw
                } as? TraitItem.Const
            }
        if (localMatched != null) {
            return emitter.renderType(localMatched.ty, selfTypeName = actualTp)
        }
        val extConstTypes = emitter.headerContext.externalTraitConstTypes
        tpBounds.firstNotNullOfOrNull { tr -> extConstTypes["$tr.$constRaw"] }?.let { return it }
        return if (!hasDirectTpReceiver) {
            extConstTypes.entries.firstOrNull { (k, _) -> k.substringAfterLast('.') == constRaw }?.value
        } else {
            null
        }
    }

    private fun isWitnessMemberIdent(actualTp: String, rawMember: String): Boolean {
        val first = rawMember.firstOrNull() ?: return false
        if (first.isLowerCase() || first == '_') {
            if (rawMember == "branch") return true
            if (rawMember in setOf("cmp", "partial_cmp", "lt", "le", "gt", "ge") &&
                "Ord" !in emitter.inspector.declaredTypeNames &&
                !emitter.hasCrateDeclaredTrait("Ord")
            ) {
                return false
            }
            val tpBounds = boundsByTp[actualTp].orEmpty()
            if (tpBounds.isNotEmpty()) {
                val visited = hashSetOf<String>()
                val queue = ArrayDeque<String>()
                tpBounds.forEach(queue::addLast)
                while (queue.isNotEmpty()) {
                    val tr = queue.removeFirst()
                    if (!visited.add(tr)) continue
                    if (emitter.isNonNominalOnlyTrait(tr)) continue
                    val decl = emitter.lookupDeclaredTraitAst(tr)
                    val hasNominalReceiverMethod =
                        decl?.items?.any { tItem ->
                            tItem is TraitItem.Fn &&
                                !traitItemHasDocOnlyCfg(tItem) &&
                                tItem.sig.hasSelfReceiver() &&
                                tItem.sig.cleanFnName() == rawMember
                        } == true
                    if (hasNominalReceiverMethod) return false
                    decl?.supertraits?.toList()?.forEach { bound ->
                        (bound as? TypeParamBound.Trait)
                            ?.takeIf { it.maybe == null }
                            ?.path
                            ?.lastKotlinTypeName()
                            ?.let(queue::addLast)
                    }
                    emitter.headerContext.crateTraitSupertraits[tr]
                        .orEmpty()
                        .forEach(queue::addLast)
                }
            }
            return true
        }
        return findTraitConstRenderedType(actualTp, rawMember) != null
    }

    private fun extractWitnessPathKey(pathExpr: Expr.Path): Pair<String, String>? {
        val qself = pathExpr.qself
        if (qself != null) {
            val allSegs = pathExpr.path.segments.toList()
            val tailSegs = allSegs.drop(qself.position)
            if (tailSegs.size >= 2) {
                val assocKt = rustTypeIdentToKotlin(tailSegs[tailSegs.lastIndex - 1].cleanIdent())
                val lastRaw = tailSegs.last().cleanIdent()
                if ((assocKt in fnTypeParams || assocKt in boundsByTp) && isWitnessMemberIdent(assocKt, lastRaw)) {
                    return assocKt to lastRaw
                }
            }
            val baseTy =
                if (unwrapSynType(qself.ty) is SynType.Infer && qself.position > 0) {
                    val traitKt = allSegs.getOrNull(qself.position - 1)?.cleanIdent()?.let(::rustTypeIdentToKotlin)
                    traitKt?.let { tk -> orderedTypeParams.singleOrNull { tp -> tk in boundsByTp[tp].orEmpty() } }
                        ?: emitter.renderType(qself.ty, selfTypeName)
                } else {
                    emitter.renderType(qself.ty, selfTypeName)
                }
            val lastRaw = pathExpr.path.lastCleanIdent()
            if ((baseTy in fnTypeParams || baseTy in boundsByTp) && lastRaw != null && isWitnessMemberIdent(baseTy, lastRaw)) {
                if (qself.position > 0) {
                    val traitSeg = allSegs.getOrNull(qself.position - 1)?.cleanIdent()
                    if (traitSeg != null && traitSeg.firstOrNull()?.isUpperCase() == true) {
                        ufcsTraitsByKey.getOrPut(baseTy to lastRaw) { linkedSetOf() }.add(rustTypeIdentToKotlin(traitSeg))
                    }
                }
                return baseTy to lastRaw
            }
            return null
        }
        val segs = pathExpr.path.segments.toList()
        val selfBase = selfTypeName?.headKotlinTypePath()
        if (segs.size == 2) {
            val rawFirst = segs[0].ident.toString()
            val firstKt =
                if (rawFirst == "Self" && selfBase != null) {
                    selfBase
                } else {
                    rustTypeIdentToKotlin(rawFirst)
                }
            val secondRaw = segs[1].ident.toString().removePrefix("r#")
            if (rawFirst.firstOrNull()?.isUpperCase() == true &&
                firstKt in fnTypeParams &&
                isWitnessMemberIdent(firstKt, secondRaw)
            ) {
                return firstKt to secondRaw
            }
        } else if (segs.size >= 3) {
            val rawFirst = segs[0].ident.toString()
            val headKt =
                if (rawFirst == "Self" && selfBase != null) {
                    selfBase
                } else {
                    rustTypeIdentToKotlin(rawFirst)
                }
            val assocKt = rustTypeIdentToKotlin(segs[segs.lastIndex - 1].cleanIdent())
            val lastRaw = segs.last().cleanIdent()
            if ((headKt in fnTypeParams || assocKt in fnTypeParams || assocKt in boundsByTp) &&
                (assocKt in fnTypeParams || assocKt in boundsByTp) &&
                isWitnessMemberIdent(assocKt, lastRaw)
            ) {
                return assocKt to lastRaw
            }
        }
        return null
    }

    private fun unwrapSingleExprBlockOrUnsafe(expr: Expr): Expr {
        var cur = emitter.unwrapParenOrGroupExpr(expr)
        while (true) {
            val block =
                when (cur) {
                    is Expr.Unsafe -> cur.block
                    is Expr.BlockExpr -> if (cur.label == null) cur.block else null
                    else -> null
                } ?: return cur
            val singleStmt = block.stmts.toList().singleOrNull() as? Stmt.ExprStmt ?: return cur
            if (singleStmt.semiToken != null) return cur
            cur = emitter.unwrapParenOrGroupExpr(singleStmt.expr)
        }
    }

    private fun extractWitnessCallKey(funcExpr: Expr): Pair<String, String>? =
        (emitter.unwrapParenOrGroupExpr(funcExpr) as? Expr.Path)?.let(::extractWitnessPathKey)

    private fun scanBodyForWitnessCalls(defaultBoundedParams: List<String>) {
        var usesDefaultForwarder = false
        var usesZeroArgParse = false
        var usesParseForwarder = false
        var usesTokenForwarder = false
        val clonedTypeParams = linkedSetOf<String>()

        val visitor =
            object : ScopedBlockAstVisitor() {
                private var pendingCallReturnHint: Pair<Expr.Call, String>? = null

                override fun onActiveStmt(s: Stmt) {
                    when (s) {
                        is Stmt.Local -> {
                            val rawLocal = emitter.extractRawParamIdent(s.pat)
                            val annTy = emitter.extractLocalTypeAnnotation(s.pat, selfTypeName)
                            val initExpr = s.init?.takeIf { it.diverge == null }?.expr
                            val unwrappedInit = initExpr?.let(emitter::unwrapParenOrGroupExpr)
                            if (unwrappedInit is Expr.Call && annTy != null) {
                                pendingCallReturnHint = unwrappedInit to annTy
                            }
                            super.onActiveStmt(s)
                            if (rawLocal != null) {
                                val ktLocal = rustValueIdentToKotlin(rawLocal)
                                if (annTy != null) {
                                    localRenderedTypes[ktLocal] = annTy
                                } else if (initExpr != null) {
                                    val wKey = (unwrappedInit as? Expr.Call)?.let { extractWitnessCallKey(it.func) }
                                    val zeroArgWitnessRet =
                                        if (wKey != null && unwrappedInit.args.isEmpty()) discovered[wKey] ?: wKey.first else null
                                    val tryMethodRetTp =
                                        run {
                                            val unwrappedTry =
                                                if (unwrappedInit is Expr.Try) {
                                                    emitter.unwrapParenOrGroupExpr(unwrappedInit.expr)
                                                } else {
                                                    unwrappedInit
                                                }
                                            val mc = unwrappedTry as? Expr.MethodCall
                                            if (mc != null) {
                                                val mcRecv = emitter.unwrapParenOrGroupExpr(mc.receiver)
                                                val recvTp =
                                                    (mcRecv as? Expr.Path)
                                                        ?.let { p ->
                                                            val wRecv = extractWitnessPathKey(p)
                                                            if (wRecv != null) {
                                                                findTraitConstRenderedType(wRecv.first, wRecv.second) ?: wRecv.first
                                                            } else if (p.qself == null && p.path.segments.size == 1) {
                                                                val rawIdent =
                                                                    p.path.segments
                                                                        .first()!!
                                                                        .ident
                                                                        .toString()
                                                                        .removePrefix("r#")
                                                                localRawTypes[rawIdent] ?: localRenderedTypes[rustValueIdentToKotlin(rawIdent)]
                                                            } else {
                                                                null
                                                            }
                                                        }?.takeIf { it in fnTypeParams }
                                                val mRaw = mc.method.toString().removePrefix("r#")
                                                val returnsSelfOrOptionSelf =
                                                    recvTp != null &&
                                                        boundsByTp[recvTp].orEmpty().any { tr ->
                                                            emitter.inspector.declaredTraitsByName[tr]?.items?.any { item ->
                                                                if (item !is TraitItem.Fn || item.sig.cleanFnName() != mRaw) return@any false
                                                                val ret = extractReturnSynType(item.sig.output) ?: return@any false
                                                                val retStr = emitter.renderType(ret, selfTypeName = recvTp).trim()
                                                                if (unwrappedInit is Expr.Try) {
                                                                    retStr == "$recvTp?" || retStr.removeSuffix("?") == recvTp
                                                                } else {
                                                                    retStr == recvTp
                                                                }
                                                            } == true
                                                        }
                                                if (returnsSelfOrOptionSelf) recvTp else null
                                            } else {
                                                null
                                            }
                                        }
                                    val witnessPathRet =
                                        (unwrappedInit as? Expr.Path)
                                            ?.let { pathExpr -> extractWitnessPathKey(pathExpr) }
                                            ?.let { (wTp, wConst) -> findTraitConstRenderedType(wTp, wConst) ?: wTp }
                                    val prevLocals = emitter.currentTypedLocals
                                    val inferred =
                                        try {
                                            emitter.currentTypedLocals = prevLocals + localRenderedTypes
                                            zeroArgWitnessRet
                                                ?: witnessPathRet
                                                ?: tryMethodRetTp
                                                ?: emitter.inferExprRenderedType(initExpr, selfTypeName)
                                                ?: emitter.inferExprNumericKind(initExpr, selfTypeName)?.let(emitter::numericKindToPureTypeName)
                                        } finally {
                                            emitter.currentTypedLocals = prevLocals
                                        }
                                    if (inferred != null) {
                                        localRenderedTypes[ktLocal] = inferred
                                        if (inferred in fnTypeParams) localRawTypes[rawLocal] = inferred
                                    }
                                }
                            } else if (initExpr != null) {
                                val patTuple = emitter.unwrapTransparentPat(s.pat) as? Pat.Tuple
                                if (patTuple != null) {
                                    val unwrappedTupleInit = unwrapSingleExprBlockOrUnsafe(initExpr)
                                    val witnessRetTy =
                                        (unwrappedTupleInit as? Expr.Call)
                                            ?.let { call -> extractWitnessCallKey(call.func) }
                                            ?.let { wKey ->
                                                resolveWitnessTraitMethodSignature(wKey.first, wKey.second, wKey)
                                                    ?.first
                                                    ?.substringAfterLast(") -> ")
                                                    ?.trim()
                                            }
                                    val prevLocals = emitter.currentTypedLocals
                                    val renderedTupleTy =
                                        witnessRetTy
                                            ?: try {
                                                emitter.currentTypedLocals = prevLocals + localRenderedTypes
                                                emitter.inferExprRenderedType(initExpr, selfTypeName)
                                            } finally {
                                                emitter.currentTypedLocals = prevLocals
                                            }
                                    val elemTypes =
                                        renderedTupleTy
                                            .asKotlinRenderedType()
                                            ?.takeIf { it.headPath == "Pair" || it.headPath == "Triple" }
                                            ?.typeArgs
                                    if (elemTypes != null) {
                                        val patElems = patTuple.elems.toList()
                                        for (idx in 0 until minOf(patElems.size, elemTypes.size)) {
                                            val pIdent = emitter.extractRawParamIdent(patElems[idx]) ?: continue
                                            val elemTy = elemTypes[idx].trim()
                                            if (elemTy.isNotEmpty() && elemTy !in setOf("Any?", "Any", "*")) {
                                                localRenderedTypes[rustValueIdentToKotlin(pIdent)] = elemTy
                                                if (elemTy in fnTypeParams) localRawTypes[pIdent] = elemTy
                                            }
                                        }
                                    }
                                }
                            }
                            return
                        }
                        is Stmt.ExprStmt -> {
                            val unwrapped = emitter.unwrapParenOrGroupExpr(s.expr)
                            if (s.semiToken != null && unwrapped is Expr.Call) {
                                pendingCallReturnHint = unwrapped to "Unit"
                            } else if (s.semiToken == null && unwrapped is Expr.Call) {
                                fnRetRendered?.let { pendingCallReturnHint = unwrapped to it }
                            }
                        }
                        else -> {}
                    }
                    super.onActiveStmt(s)
                }

                override fun visitExprReturn(e: Expr.Return) {
                    val retExpr = e.expr?.let(emitter::unwrapParenOrGroupExpr)
                    if (retExpr is Expr.Call) {
                        fnRetRendered?.let { pendingCallReturnHint = retExpr to it }
                    }
                    super.visitExprReturn(e)
                }

                override fun visitExprPath(e: Expr.Path) {
                    val directKey = extractWitnessPathKey(e)
                    if (directKey != null) {
                        discovered.getOrPut(directKey) { directKey.first }
                    } else {
                        val segs = e.path.segments.toList()
                        val tailMethod = segs.lastOrNull()?.cleanIdent()
                        val prevOwner = segs.getOrNull(segs.lastIndex - 1)?.cleanIdent()
                        if (e.qself == null &&
                            segs.size >= 2 &&
                            (
                                (prevOwner == "Try" && tailMethod == "from_output") ||
                                    (prevOwner == "FromResidual" && tailMethod == "from_residual")
                            )
                        ) {
                            val retTp =
                                tryReturnTypeParam
                                    ?: fnRetRendered
                                        ?.takeIf { "->" in it }
                                        ?.substringAfterLast("->")
                                        ?.trim()
                                        ?.asKotlinRenderedType()
                                        ?.pairArgsOf("ControlFlow")
                                        ?.first
                                        ?.trim()
                                        ?.takeIf { it in fnTypeParams && "Try" in boundsByTp[it].orEmpty() }
                                    ?: orderedTypeParams.singleOrNull { tp -> "Try" in boundsByTp[tp].orEmpty() }
                            if (retTp != null) {
                                discovered.getOrPut(retTp to tailMethod) { retTp }
                            }
                        } else if (e.qself == null &&
                            segs.size >= 2 &&
                            (
                                (prevOwner == "Sum" && tailMethod == "sum") ||
                                    (prevOwner == "Product" && tailMethod == "product") ||
                                    (prevOwner == "FromIterator" && tailMethod == "from_iter")
                            )
                        ) {
                            val retTp =
                                fnRetRendered
                                    ?.removeSuffix("?")
                                    ?.trim()
                                    ?.takeIf { it in fnTypeParams && prevOwner in boundsByTp[it].orEmpty() }
                            if (retTp != null) {
                                discovered.getOrPut(retTp to tailMethod) { retTp }
                            }
                        }
                        val constRaw = e.path.lastCleanIdent()
                        if (constRaw != null && constRaw !in SIZED_TYPE_PROPERTY_NAMES && emitter.isScreamingSnakeIdent(constRaw)) {
                            val qself = e.qself
                            val traitHint = if (qself != null && qself.position > 0) segs.getOrNull(qself.position - 1)?.cleanIdent() else null
                            val blanketSpec =
                                if (qself != null || (segs.size == 2 && segs[1].arguments is PathArguments.None)) {
                                    emitter.findBlanketTraitConstSpec(traitHint, constRaw)
                                } else {
                                    null
                                }
                            if (blanketSpec != null) {
                                val targetArg = qself?.ty ?: SynType.Path(null, Path.from(segs[0].ident))
                                val (blanketSig, blanketBlock) = emitter.syntheticBlanketImplConstFn(blanketSpec)
                                propagateCalleeWitnesses(blanketSig, blanketBlock, listOf(targetArg))
                            } else if (qself == null && segs.size == 2 && segs[0].cleanIdent() == "Self") {
                                val selfBase = selfTypeName?.headKotlinTypePath()?.simpleKotlinTypeName()
                                if (!selfBase.isNullOrEmpty() &&
                                    selfBase !in orderedTypeParams &&
                                    constRaw !in emitter.inspector.declaredConstNames
                                ) {
                                    val selfWhereTraits =
                                        sig.generics.whereClause
                                            ?.predicates
                                            ?.toList()
                                            .orEmpty()
                                            .filterIsInstance<WherePredicate.TypePredicate>()
                                            .filter { pred ->
                                                (unwrapSynType(pred.boundedTy) as? SynType.Path)
                                                    ?.takeIf { it.qself == null }
                                                    ?.path
                                                    ?.singleSegment()
                                                    ?.cleanIdent() == "Self"
                                            }.flatMap { pred ->
                                                pred.bounds
                                                    .toList()
                                                    .filterIsInstance<TypeParamBound.Trait>()
                                                    .filter { it.maybe == null }
                                            }
                                    val matchingSelfTrait =
                                        selfWhereTraits.firstOrNull { tb ->
                                            val trKt = tb.path.lastKotlinTypeName() ?: return@firstOrNull false
                                            val decl = emitter.lookupDeclaredTraitAst(trKt, tb.path) ?: return@firstOrNull false
                                            decl.items.any { tItem ->
                                                tItem is TraitItem.Const &&
                                                    !traitItemHasDocOnlyCfg(tItem) &&
                                                    tItem.ident.cleanIdent() == constRaw
                                            }
                                        }
                                    if (matchingSelfTrait != null) {
                                        val trKt = matchingSelfTrait.path.lastKotlinTypeName()!!
                                        val hasStaticConstOnSelf =
                                            emitter.file.items.filterIsInstance<Item.Impl>().any { imp ->
                                                !itemHasDocOnlyCfg(imp) &&
                                                    emitter.extractDirectOwnerTypeName(imp.selfType, imp.generics) == selfBase &&
                                                    imp.items.filterIsInstance<ImplItem.Const>().any { c ->
                                                        c.ident.cleanIdent() == constRaw &&
                                                            imp.generics.params.toList().none { gp ->
                                                                val gRaw =
                                                                    when (gp) {
                                                                        is GenericParam.TypeParam -> gp.ident.cleanIdent()
                                                                        is GenericParam.ConstParam -> gp.ident.cleanIdent()
                                                                        else -> null
                                                                    }
                                                                gRaw != null && synNodeMentionsRawIdent(gRaw) { v -> v.visitExpr(c.expr) }
                                                            }
                                                    }
                                            }
                                        if (!hasStaticConstOnSelf) {
                                            boundsByTp.getOrPut(selfBase) { linkedSetOf() } += trKt
                                            boundTraitPathsByTp.getOrPut(selfBase) { mutableListOf() } += matchingSelfTrait.path
                                            discovered.getOrPut(selfBase to constRaw) { selfBase }
                                        }
                                    }
                                }
                            }
                        }
                        val lastSeg = segs.lastOrNull()
                        if (e.qself == null &&
                            lastSeg?.arguments is PathArguments.AngleBracketed &&
                            (segs.size == 1 || segs[segs.lastIndex - 1].cleanIdent().firstOrNull()?.isLowerCase() == true)
                        ) {
                            val targetFn = emitter.sameFileUniqueTopFn(lastSeg.cleanIdent())
                            if (targetFn != null) {
                                val explicitTypeArgs =
                                    (lastSeg.arguments as? PathArguments.AngleBracketed)
                                        ?.args
                                        ?.toList()
                                        ?.filterIsInstance<GenericArgument.TypeArg>()
                                        ?.map { it.type }
                                        .orEmpty()
                                propagateCalleeWitnesses(targetFn.sig, targetFn.block, explicitTypeArgs)
                            }
                        } else if ((e.qself != null || segs.size == 2) &&
                            segs.lastOrNull()?.arguments is PathArguments.AngleBracketed
                        ) {
                            val lastSeg = segs.last()
                            val explicitTypeArgs =
                                (lastSeg.arguments as? PathArguments.AngleBracketed)
                                    ?.args
                                    ?.toList()
                                    ?.filterIsInstance<GenericArgument.TypeArg>()
                                    ?.map { it.type }
                                    .orEmpty()
                            val ownerSimple =
                                when {
                                    e.qself != null ->
                                        emitter.renderType(e.qself!!.ty, selfTypeName).headKotlinTypePath().simpleKotlinTypeName()
                                    segs[0].ident.toString() == "Self" ->
                                        selfTypeName?.headKotlinTypePath()?.simpleKotlinTypeName()
                                    else -> rustTypeIdentToKotlin(segs[0].ident.toString())
                                }
                            propagateMethodCallWitnesses(ownerSimple, lastSeg.cleanIdent(), explicitTypeArgs, emptyList())
                        } else if (e.qself == null && segs.size == 2 &&
                            segs[0].ident.toString() == "Default" &&
                            segs[1].ident.toString().removePrefix("r#") == "default"
                        ) {
                            if (defaultBoundedParams.size == 1) {
                                discovered.getOrPut("*" to "default") { defaultBoundedParams[0] }
                            } else {
                                val hintedTp = pendingCallReturnHint?.second?.trim()
                                if (hintedTp != null && hintedTp in defaultBoundedParams) {
                                    discovered.getOrPut(hintedTp to "default") { hintedTp }
                                }
                            }
                        } else if (e.qself == null && segs.size == 2 &&
                            segs[0].ident.toString() == "Self" &&
                            segs[1].ident.toString().removePrefix("r#") == "default" &&
                            selfTypeName?.headKotlinTypePath()?.simpleKotlinTypeName() in setOf("Pair", "Triple", "List")
                        ) {
                            usesDefaultForwarder = true
                        }
                    }
                    super.visitExprPath(e)
                }

                private fun propagateMethodCallWitnesses(
                    ownerSimple: String?,
                    rawMethod: String,
                    explicitTypeArgs: List<SynType>,
                    callArgs: List<Expr>,
                ) {
                    val target =
                        if (ownerSimple != null && ownerSimple in boundsByTp) {
                            boundsByTp[ownerSimple].orEmpty().firstNotNullOfOrNull { tr ->
                                emitter.crossFileTraitMethodWitnessTarget(tr, rawMethod)
                            }
                        } else {
                            emitter.sameFileUniqueMethodWitnessTarget(ownerSimple, rawMethod)
                                ?: ownerSimple
                                    ?.takeIf { it in boundsByTp }
                                    ?.let { tp ->
                                        boundsByTp[tp].orEmpty().firstNotNullOfOrNull { tr ->
                                            emitter.sameFileUniqueMethodWitnessTarget(tr, rawMethod)
                                                ?: emitter.crossFileTraitMethodWitnessTarget(tr, rawMethod)
                                        }
                                    }
                        }
                            ?: ownerSimple?.let { owner ->
                                CrateFnAstRegistry.lookupMethod(emitter.headerContext.crateFnAstRegistryKey, owner, rawMethod)
                                    ?: CrateFnAstRegistry.lookupMethod(
                                        emitter.headerContext.crateFnAstRegistryKey,
                                        owner,
                                        rustFunctionIdentToKotlin(rawMethod),
                                    )
                            }
                            ?: return
                    val (targetSig, targetBlock, targetOwnerGen) = target
                    if (explicitTypeArgs.isNotEmpty()) {
                        propagateCalleeWitnesses(
                            calleeSig = targetSig,
                            calleeBlock = targetBlock,
                            explicitTypeArgs = explicitTypeArgs,
                            calleeOwnerGenerics = targetOwnerGen,
                            calleeSelfTypeName = ownerSimple,
                        )
                    } else {
                        val typedInputs = targetSig.inputs.toList().filterIsInstance<FnArg.Typed>()
                        val rawArgSyns = callArgs.map { inferLocalCallArgSynType(it) }
                        val alignedArgSyns =
                            if (targetSig.hasSelfReceiver() && rawArgSyns.size == typedInputs.size + 1) {
                                rawArgSyns.drop(1)
                            } else {
                                rawArgSyns
                            }
                        val unified = unifyCalleeParamTypeBindings(targetSig, alignedArgSyns)
                        propagateCalleeWitnesses(
                            calleeSig = targetSig,
                            calleeBlock = targetBlock,
                            explicitTypeArgs = emptyList(),
                            calleeOwnerGenerics = targetOwnerGen,
                            unifiedBindings = unified,
                            calleeSelfTypeName = ownerSimple,
                        )
                    }
                }

                private fun propagateCalleeWitnesses(
                    calleeSig: Signature,
                    calleeBlock: Block?,
                    explicitTypeArgs: List<SynType>,
                    calleeOwnerGenerics: Generics? = null,
                    unifiedBindings: Map<String, SynType> = emptyMap(),
                    calleeSelfTypeName: String? = null,
                ) {
                    val calleeWitnesses =
                        emitter.inspectCalleeSignatureWitnesses(
                            calleeSig = calleeSig,
                            calleeBlock = calleeBlock,
                            ownerGenerics = calleeOwnerGenerics,
                            calleeSelfTypeName = calleeSelfTypeName,
                        )
                    if (calleeWitnesses.isEmpty()) return
                    val calleeTypeParams =
                        calleeSig.generics.params
                            .toList()
                            .filterIsInstance<GenericParam.TypeParam>()
                            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                    val ownerOnlyTypeParams =
                        calleeOwnerGenerics
                            ?.params
                            ?.toList()
                            .orEmpty()
                            .filterIsInstance<GenericParam.TypeParam>()
                            .mapTo(linkedSetOf()) { rustTypeIdentToKotlin(it.ident.cleanIdent()) } - calleeTypeParams.toSet()
                    for (ws in calleeWitnesses) {
                        val tpIdx = calleeTypeParams.indexOf(ws.actualTp)
                        val mappedArg =
                            when {
                                tpIdx >= 0 -> explicitTypeArgs.getOrNull(tpIdx) ?: unifiedBindings[ws.actualTp]
                                ws.actualTp in ownerOnlyTypeParams -> unifiedBindings[ws.actualTp]
                                else ->
                                    unifiedBindings[ws.actualTp]
                                        ?: resolveLiftedAssocTypeBinding(
                                            assocTp = ws.actualTp,
                                            calleeTypeParams = calleeTypeParams,
                                            explicitTypeArgs = explicitTypeArgs,
                                            bindings = unifiedBindings,
                                            callerAssocBindings = assocBindingsByTp,
                                        )
                            }
                        val isTryWitnessMethod = ws.rawMethodName in setOf("branch", "from_output", "from_residual")
                        val mappedKt =
                            when {
                                mappedArg != null -> emitter.renderType(mappedArg, selfTypeName).headKotlinTypePath()
                                tpIdx >= 0 &&
                                    ws.actualTp in boundsByTp &&
                                    "Try" in boundsByTp[ws.actualTp].orEmpty() &&
                                    calleeSig.output.let { out ->
                                        out is ReturnType.TypeReturn &&
                                            (unwrapSynType(out.ty) as? SynType.Path)?.takeIf { it.qself == null && it.path.segments.len() == 1 }?.path?.lastKotlinTypeName() == ws.actualTp
                                    } &&
                                    tryReturnTypeParam != null -> tryReturnTypeParam
                                tpIdx < 0 && ws.actualTp !in ownerOnlyTypeParams ->
                                    ws.actualTp.takeIf { it in fnTypeParams || it in boundsByTp } ?: continue
                                explicitTypeArgs.isEmpty() && unifiedBindings.isEmpty() ->
                                    if (isTryWitnessMethod && "Try" !in boundsByTp[ws.actualTp].orEmpty()) {
                                        tryReturnTypeParam ?: continue
                                    } else {
                                        ws.actualTp
                                    }
                                else -> continue
                            }
                        if (mappedKt in fnTypeParams || mappedKt in boundsByTp) {
                            discovered.getOrPut(mappedKt to ws.rawMethodName) { mappedKt }
                            if ((mappedKt to ws.rawMethodName) !in transitiveWitnessSpecs) {
                                transitiveWitnessSpecs[mappedKt to ws.rawMethodName] = ws
                            }
                        }
                    }
                }

                override fun visitExprCall(e: Expr.Call) {
                    val fnPath = (e.func as? Expr.Path)?.takeIf { it.qself == null }?.path
                    when (fnPath?.lastIdentText()) {
                        "parse_terminated", "parse_terminated_with" -> usesParseForwarder = true
                        "parse_separated_nonempty", "parse_separated_nonempty_with" -> {
                            usesParseForwarder = true
                            usesTokenForwarder = true
                        }
                        "Ok" -> recordWrappedSingleArgCallHint(e, fnResultOkPayload)
                        "Some" -> recordWrappedSingleArgCallHint(e, fnRetRendered?.takeIf { it.endsWith("?") }?.removeSuffix("?"))
                    }
                    if (fnPath != null && e.args.size == 1 && defaultBoundedParams.isNotEmpty()) {
                        val segs = fnPath.segments.toList()
                        val lastRaw = segs.lastOrNull()?.cleanIdent()
                        val isMemTakeCall =
                            lastRaw == "take" &&
                                (
                                    (segs.size >= 2 && segs[segs.lastIndex - 1].cleanIdent() == "mem") ||
                                        (
                                            segs.size == 1 &&
                                                (
                                                    emitter.importedSimpleNameToPkg["take"]?.let {
                                                        it.endsWith(".core.mem") || it.endsWith(".mem") || it == "mem"
                                                    } == true ||
                                                        emitter.scopeBuilder.resolveModuleBinding("take")?.importedPath?.let {
                                                            it.endsWith(".mem.take") || it == "mem.take"
                                                        } == true ||
                                                        emitter.headerContext.packageName?.endsWith(".core.mem") == true
                                                )
                                        )
                                )
                        if (isMemTakeCall) {
                            val rawArg = emitter.unwrapParenOrGroupExpr(e.args.toList().first())
                            val innerArg = if (rawArg is Expr.Reference) rawArg.expr else rawArg
                            val argSyn = inferLocalCallArgSynType(innerArg)
                            val argBase =
                                argSyn?.let {
                                    val rendered = emitter.renderType(it, selfTypeName)
                                    (mutableReferencePointeeType(rendered) ?: rendered).headKotlinTypePath()
                                }
                            val targetTp =
                                argBase?.takeIf { it in defaultBoundedParams }
                                    ?: defaultBoundedParams.singleOrNull()
                            if (targetTp != null) {
                                discovered.getOrPut(targetTp to "default") { targetTp }
                            }
                        }
                    }
                    val witnessKey = extractWitnessCallKey(e.func)
                    if (witnessKey != null) {
                        val hint = pendingCallReturnHint?.takeIf { it.first === e }?.second
                        if (pendingCallReturnHint?.first === e) pendingCallReturnHint = null
                        val callArgs = e.args.toList().filterNot { it is Expr.Tuple && it.elems.isEmpty() }
                        observedCallSites.getOrPut(witnessKey) { mutableListOf() }.add(callArgs to hint)
                    } else if (fnPath != null && fnPath.segments.size == 1) {
                        val lastSeg = fnPath.segments.last()
                        if (lastSeg != null && lastSeg.arguments !is PathArguments.AngleBracketed) {
                            val localBlockFn =
                                block.stmts
                                    .filterIsInstance<Stmt.ItemStmt>()
                                    .map { it.item }
                                    .filterIsInstance<Item.Fn>()
                                    .singleOrNull { !itemHasDocOnlyCfg(it) && it.sig.cleanFnName() == lastSeg.cleanIdent() }
                            (localBlockFn ?: emitter.sameFileUniqueTopFn(lastSeg.cleanIdent()))?.let { targetFn ->
                                val callArgSyns = e.args.toList().map { inferLocalCallArgSynType(it) }
                                val unified =
                                    unifyCalleeParamTypeBindings(targetFn.sig, callArgSyns)
                                        .ifEmpty { inferFallbackBoundMatchedBindings(targetFn.sig) }
                                if (unified.isNotEmpty() || "TryType" in boundsByTp) {
                                    propagateCalleeWitnesses(targetFn.sig, targetFn.block, emptyList(), unifiedBindings = unified)
                                }
                            }
                        }
                    } else if (fnPath != null && fnPath.segments.size >= 2) {
                        val segs = fnPath.segments.toList()
                        val lastSeg = segs.last()
                        val penultClean = segs[segs.lastIndex - 1].cleanIdent()
                        if (lastSeg.arguments !is PathArguments.AngleBracketed) {
                            val ownerSimple =
                                if (penultClean == "Self") {
                                    selfTypeName?.headKotlinTypePath()?.simpleKotlinTypeName()
                                } else {
                                    rustTypeIdentToKotlin(penultClean)
                                }
                            val methodTarget =
                                if (ownerSimple != null && ownerSimple in boundsByTp) {
                                    boundsByTp[ownerSimple].orEmpty().firstNotNullOfOrNull { tr ->
                                        emitter.crossFileTraitMethodWitnessTarget(tr, lastSeg.cleanIdent())
                                    }
                                } else {
                                    emitter.sameFileUniqueMethodWitnessTarget(ownerSimple, lastSeg.cleanIdent())
                                }
                            if (methodTarget != null) {
                                val isUfcsTraitCall =
                                    methodTarget.first.inputs.firstOrNull() is FnArg.Receiver &&
                                        e.args.size == methodTarget.first.inputs.size
                                val callArgs = if (isUfcsTraitCall) e.args.toList().drop(1) else e.args.toList()
                                val ufcsRecvOwnerSimple =
                                    if (isUfcsTraitCall) {
                                        val firstArg = e.args.toList().firstOrNull()
                                        val firstArgIdent =
                                            firstArg
                                                ?.let(emitter::unwrapParenOrGroupExpr)
                                                ?.let { it as? Expr.Path }
                                                ?.takeIf { it.qself == null }
                                                ?.path
                                                ?.singleSegment()
                                                ?.cleanIdent()
                                        (
                                            firstArgIdent?.let { localRenderedTypes[rustValueIdentToKotlin(it)] }
                                                ?: firstArg?.let { emitter.inferExprRenderedType(it, selfTypeName) }
                                        )?.removeSuffix("?")
                                            ?.simpleKotlinTypeName()
                                    } else {
                                        null
                                    }
                                val explicitTypeArgs =
                                    (lastSeg.arguments as? PathArguments.AngleBracketed)
                                        ?.args
                                        ?.toList()
                                        ?.filterIsInstance<GenericArgument.TypeArg>()
                                        ?.map { it.type }
                                        .orEmpty()
                                propagateMethodCallWitnesses(
                                    ownerSimple = ufcsRecvOwnerSimple ?: ownerSimple,
                                    rawMethod = lastSeg.cleanIdent(),
                                    explicitTypeArgs = explicitTypeArgs,
                                    callArgs = callArgs,
                                )
                                if (defaultBoundedParams.size > 1 && callArgs.isNotEmpty() && ownerSimple != null) {
                                    val calleeSig =
                                        emitter.sameFileUniqueImplMethod(ownerSimple, lastSeg.cleanIdent())?.first?.sig
                                            ?: CrateFnAstRegistry
                                                .lookupMethod(emitter.headerContext.crateFnAstRegistryKey, ownerSimple, lastSeg.cleanIdent())
                                                ?.first
                                    if (calleeSig != null) {
                                        val typedInputs = calleeSig.inputs.toList().filterIsInstance<FnArg.Typed>()
                                        for ((idx, argExpr) in callArgs.withIndex()) {
                                            val unwrappedArg = emitter.unwrapParenOrGroupExpr(argExpr) as? Expr.Call ?: continue
                                            val argPath =
                                                (emitter.unwrapParenOrGroupExpr(unwrappedArg.func) as? Expr.Path)
                                                    ?.takeIf { it.qself == null }
                                                    ?.path
                                                    ?.cleanIdentStrings()
                                            if (argPath == listOf("Default", "default")) {
                                                val paramSyn =
                                                    typedInputs
                                                        .getOrNull(idx)
                                                        ?.patType
                                                        ?.ty
                                                        ?.let(::unwrapSynType) as? SynType.Path
                                                val paramTp =
                                                    paramSyn
                                                        ?.takeIf { it.qself == null && it.path.segments.size == 1 }
                                                        ?.path
                                                        ?.firstCleanIdent()
                                                        ?.let(::rustTypeIdentToKotlin)
                                                if (paramTp != null && paramTp in defaultBoundedParams) {
                                                    discovered.getOrPut(paramTp to "default") { paramTp }
                                                }
                                            }
                                        }
                                    }
                                }
                            } else if (penultClean.firstOrNull()?.isLowerCase() == true) {
                                emitter.sameFileUniqueTopFn(lastSeg.cleanIdent())?.let { targetFn ->
                                    val callArgSyns = e.args.toList().map { inferLocalCallArgSynType(it) }
                                    val unified =
                                        unifyCalleeParamTypeBindings(targetFn.sig, callArgSyns)
                                            .ifEmpty { inferFallbackBoundMatchedBindings(targetFn.sig) }
                                    if (unified.isNotEmpty()) {
                                        propagateCalleeWitnesses(targetFn.sig, targetFn.block, emptyList(), unifiedBindings = unified)
                                    }
                                }
                            }
                        }
                    }
                    super.visitExprCall(e)
                }

                private fun inferLocalCallArgSynType(argExpr: Expr): SynType? {
                    val unwrapped = emitter.unwrapParenOrGroupExpr(argExpr)
                    val path = (unwrapped as? Expr.Path)?.takeIf { it.qself == null }?.path ?: return null
                    val rawIdent = path.singleSegment()?.cleanIdent() ?: return null
                    localRawTypes[rawIdent]?.let { tp ->
                        return SynType.Path(
                            null,
                            Path.from(
                                io.github.kotlinmania.procmacro2.Ident
                                    .new(tp, path.span()),
                            ),
                        )
                    }
                    paramSynTypes[rawIdent]?.let { return it }
                    return null
                }

                private fun inferFallbackBoundMatchedBindings(calleeSig: Signature): Map<String, SynType> {
                    if (fnTypeParams.isEmpty()) return emptyMap()
                    val calleeBoundsByTp = linkedMapOf<String, MutableSet<String>>()
                    for (gp in calleeSig.generics.params.toList()) {
                        if (gp is GenericParam.TypeParam) {
                            val tp = rustTypeIdentToKotlin(gp.ident.cleanIdent())
                            val set = calleeBoundsByTp.getOrPut(tp) { linkedSetOf() }
                            for (b in gp.bounds.toList()) {
                                if (b is TypeParamBound.Trait && b.maybe == null) {
                                    b.path
                                        .lastKotlinTypeName()
                                        ?.takeIf { it !in IGNORED_TRAIT_BOUNDS }
                                        ?.let { set += it }
                                }
                            }
                        }
                    }
                    for (pred in calleeSig.generics.whereClause
                        ?.predicates
                        ?.toList()
                        .orEmpty()) {
                        if (pred is WherePredicate.TypePredicate) {
                            val tp =
                                pred.boundedTy
                                    .let(::unwrapSynType)
                                    .unqualifiedPath()
                                    ?.singleSegment()
                                    ?.cleanIdent()
                                    ?.let(::rustTypeIdentToKotlin)
                                    ?: continue
                            val set = calleeBoundsByTp[tp] ?: continue
                            for (b in pred.bounds.toList()) {
                                if (b is TypeParamBound.Trait && b.maybe == null) {
                                    b.path
                                        .lastKotlinTypeName()
                                        ?.takeIf { it !in IGNORED_TRAIT_BOUNDS }
                                        ?.let { set += it }
                                }
                            }
                        }
                    }
                    val out = linkedMapOf<String, SynType>()
                    for ((calleeTp, reqBounds) in calleeBoundsByTp) {
                        if (reqBounds.isEmpty()) continue
                        val matchingCallerTp =
                            fnTypeParams
                                .singleOrNull { callerTp ->
                                    val cb = boundsByTp[callerTp].orEmpty()
                                    reqBounds.all { it in cb }
                                } ?: continue
                        out[calleeTp] =
                            SynType.Path(
                                null,
                                Path.from(
                                    io.github.kotlinmania.procmacro2.Ident
                                        .new(matchingCallerTp, Span.callSite()),
                                ),
                            )
                    }
                    return out
                }

                private fun recordWrappedSingleArgCallHint(call: Expr.Call, payloadHint: String?) {
                    if (payloadHint == null) return
                    val singleArg = call.args.toList().singleOrNull() ?: return
                    val innerCall = emitter.unwrapParenOrGroupExpr(singleArg) as? Expr.Call ?: return
                    pendingCallReturnHint = innerCall to payloadHint
                }

                private fun scanMacroTokensForWitnesses(stream: TokenStream) {
                    val trees = stream.clone().toList()
                    var i = 0
                    while (i < trees.size) {
                        val tt = trees[i]
                        if (tt is TokenTree.Group) {
                            scanMacroTokensForWitnesses(tt.value.stream())
                        } else if (tt is TokenTree.Ident &&
                            (trees.getOrNull(i + 1) as? TokenTree.Punct)?.value?.asChar() == ':' &&
                            (trees.getOrNull(i + 2) as? TokenTree.Punct)?.value?.asChar() == ':' &&
                            trees.getOrNull(i + 3) is TokenTree.Ident
                        ) {
                            val firstRaw = tt.value.toString().removePrefix("r#")
                            val firstKt = rustTypeIdentToKotlin(firstRaw)
                            val secondRaw = (trees[i + 3] as TokenTree.Ident).value.toString().removePrefix("r#")
                            val secondKt = rustTypeIdentToKotlin(secondRaw)
                            if ((trees.getOrNull(i + 4) as? TokenTree.Punct)?.value?.asChar() == ':' &&
                                (trees.getOrNull(i + 5) as? TokenTree.Punct)?.value?.asChar() == ':' &&
                                trees.getOrNull(i + 6) is TokenTree.Ident
                            ) {
                                val thirdRaw = (trees[i + 6] as TokenTree.Ident).value.toString().removePrefix("r#")
                                if ((firstKt in fnTypeParams || secondKt in fnTypeParams || secondKt in boundsByTp) &&
                                    (secondKt in fnTypeParams || secondKt in boundsByTp) &&
                                    isWitnessMemberIdent(secondKt, thirdRaw)
                                ) {
                                    discovered.getOrPut(secondKt to thirdRaw) { secondKt }
                                }
                            } else if (firstKt in fnTypeParams && isWitnessMemberIdent(firstKt, secondRaw)) {
                                discovered.getOrPut(firstKt to secondRaw) { firstKt }
                            }
                        }
                        i++
                    }
                }

                override fun visitExprMacro(e: Expr.Macro) {
                    scanMacroTokensForWitnesses(e.mac.tokens)
                    super.visitExprMacro(e)
                }

                override fun visitStmtMacro(s: Stmt.MacroStmt) {
                    scanMacroTokensForWitnesses(s.mac.tokens)
                    super.visitStmtMacro(s)
                }

                override fun visitExprMethodCall(e: Expr.MethodCall) {
                    val m = e.method.toString().removePrefix("r#")
                    val argCount = e.args.toList().count { !(it is Expr.Tuple && it.elems.isEmpty()) }
                    if (m == "parse" && argCount == 0 && e.turbofish == null) {
                        usesZeroArgParse = true
                    } else if (((m == "push" || m == "insert" || m == "extend") && argCount >= 1) ||
                        (m == "write_default" && argCount == 0 && e.turbofish == null)
                    ) {
                        usesDefaultForwarder = true
                    } else if (m == "clone" && argCount == 0 && e.turbofish == null) {
                        val recvRaw = emitter.singlePlainPathCleanIdent(emitter.unwrapTransparentCastExpr(e.receiver))
                        val tp = recvRaw?.let { localRawTypes[it] }
                        if (tp != null && "Clone" in boundsByTp[tp].orEmpty()) clonedTypeParams += tp
                    }
                    val unwrappedRecv = emitter.unwrapParenOrGroupExpr(e.receiver)
                    val recvTp =
                        when {
                            unwrappedRecv is Expr.Path -> {
                                extractWitnessPathKey(unwrappedRecv)?.let { (wTp, wConst) ->
                                    findTraitConstRenderedType(wTp, wConst) ?: wTp
                                } ?: emitter.singlePlainPathCleanIdent(unwrappedRecv)?.let { raw ->
                                    localRawTypes[raw] ?: localRenderedTypes[rustValueIdentToKotlin(raw)]
                                }
                            }
                            unwrappedRecv is Expr.Field ->
                                emitter.inferExprRenderedType(unwrappedRecv, selfTypeName)?.trim()
                            else ->
                                emitter.singlePlainPathCleanIdent(emitter.unwrapTransparentCastExpr(e.receiver))?.let { raw ->
                                    localRawTypes[raw] ?: localRenderedTypes[rustValueIdentToKotlin(raw)]
                                }
                        }?.takeIf { it in fnTypeParams }
                    if (recvTp != null) {
                        val hasPrimTraitMethod =
                            boundsByTp[recvTp].orEmpty().any { tr ->
                                emitter.isNonNominalOnlyTrait(tr) &&
                                    (emitter.lookupDeclaredTraitAst(tr) ?: emitter.inspector.declaredTraitsByName[tr])?.items?.any { item ->
                                        item is TraitItem.Fn && item.sig.cleanFnName() == m
                                    } == true
                            }
                        if (hasPrimTraitMethod) {
                            discovered.getOrPut(recvTp to m) { recvTp }
                        }
                    }
                    if (m == "try_into" && argCount == 0 && e.turbofish == null) {
                        val retTpCandidate =
                            (fnResultOkPayload ?: fnRetRendered)
                                ?.removeSuffix("?")
                                ?.trim()
                                ?.takeIf { tp ->
                                    tp in fnTypeParams &&
                                        boundTraitPathsByTp[tp].orEmpty().any { it.lastIdentText() == "TryFrom" }
                                }
                        if (retTpCandidate != null) {
                            discovered.getOrPut(retTpCandidate to "try_from") { retTpCandidate }
                        }
                    }
                    if (m in setOf("try_fold", "try_rfold", "spec_try_fold", "spec_try_rfold", "iter_try_fold", "iter_try_rfold") && argCount >= 2) {
                        val arg1Expr = e.args.toList().getOrNull(1)
                        val arg1Unwrapped =
                            arg1Expr?.let { raw ->
                                var cur = emitter.unwrapParenOrGroupExpr(raw)
                                while (cur is Expr.Reference) cur = emitter.unwrapParenOrGroupExpr(cur.expr)
                                cur
                            }
                        val arg1Ident = arg1Unwrapped?.let { emitter.singlePlainPathCleanIdent(it) }
                        val arg1Ty =
                            arg1Ident?.let { raw -> localRenderedTypes[rustValueIdentToKotlin(raw)] }
                                ?: arg1Expr?.let { emitter.inferExprRenderedType(it, selfTypeName) }
                        val foldArgRetTp =
                            arg1Ty
                                ?.trim()
                                ?.takeIf { "->" in it }
                                ?.substringAfterLast("->")
                                ?.trim()
                                ?.removeSuffix("?")
                                ?.trim()
                                ?.takeIf { it in fnTypeParams && "Try" in boundsByTp[it].orEmpty() }
                        val retTp = foldArgRetTp ?: tryReturnTypeParam
                        if (retTp != null) {
                            discovered.getOrPut(retTp to "from_output") { retTp }
                            discovered.getOrPut(retTp to "from_residual") { retTp }
                        }
                    }
                    val explicitTypeArgs =
                        e.turbofish
                            ?.args
                            ?.toList()
                            ?.filterIsInstance<GenericArgument.TypeArg>()
                            ?.map { it.type }
                            .orEmpty()
                    val recvOwnerSimple =
                        if (unwrappedRecv is Expr.Path && unwrappedRecv.qself == null && unwrappedRecv.path.isIdent("self")) {
                            selfTypeName?.headKotlinTypePath()?.simpleKotlinTypeName()
                        } else {
                            val rawRecvIdent = emitter.singlePlainPathCleanIdent(emitter.unwrapTransparentCastExpr(e.receiver))
                            rawRecvIdent
                                ?.let { localRenderedTypes[rustValueIdentToKotlin(it)]?.headKotlinTypePath()?.simpleKotlinTypeName() }
                                ?: emitter.inferExprRenderedType(e.receiver, selfTypeName)?.removeSuffix("?")?.simpleKotlinTypeName()
                        }
                    propagateMethodCallWitnesses(
                        ownerSimple = recvOwnerSimple,
                        rawMethod = m.removePrefix("r#"),
                        explicitTypeArgs = explicitTypeArgs,
                        callArgs = e.args.toList(),
                    )
                    val mappedClosureParamBinding: Pair<String, String>? =
                        if (m in setOf("map", "and_then", "filter", "inspect") && argCount == 1) {
                            val closureArg = emitter.unwrapParenOrGroupExpr(e.args.toList().first()) as? Expr.Closure
                            val closureParamRaw =
                                closureArg
                                    ?.inputs
                                    ?.toList()
                                    ?.filterIsInstance<Pat>()
                                    ?.firstOrNull()
                                    ?.let { pat -> emitter.extractRawParamIdent(pat) }
                            val recvRenderedForClosure =
                                emitter.inferExprRenderedType(e.receiver, selfTypeName)?.trim()
                            val payloadTy =
                                recvRenderedForClosure?.let { rTy ->
                                    taggedOptionPayloadType(rTy)
                                        ?: rustResultOkPayloadType(rTy)
                                        ?: if (rTy.endsWith("?")) rTy.removeSuffix("?").trim() else null
                                }
                            if (closureParamRaw != null && !payloadTy.isNullOrEmpty() && payloadTy != "Any?") {
                                rustValueIdentToKotlin(closureParamRaw) to payloadTy
                            } else {
                                null
                            }
                        } else {
                            null
                        }
                    if (mappedClosureParamBinding != null) {
                        val (paramKt, paramTy) = mappedClosureParamBinding
                        val prevTy = localRenderedTypes[paramKt]
                        localRenderedTypes[paramKt] = paramTy
                        try {
                            super.visitExprMethodCall(e)
                        } finally {
                            if (prevTy == null) {
                                localRenderedTypes.remove(paramKt)
                            } else {
                                localRenderedTypes[paramKt] = prevTy
                            }
                        }
                    } else {
                        super.visitExprMethodCall(e)
                    }
                }

                override fun visitExprTryBlock(e: Expr.TryBlock) {
                    val retTp =
                        tryReturnTypeParam
                            ?: orderedTypeParams.singleOrNull { tp -> "Try" in boundsByTp[tp].orEmpty() }
                    if (retTp != null) {
                        discovered.getOrPut(retTp to "from_output") { retTp }
                    }
                    super.visitExprTryBlock(e)
                }

                override fun visitExprTry(e: Expr.Try) {
                    val retRendered = fnRetRendered?.trim()
                    val hasConcreteNonTypeParamReturn =
                        retRendered != null &&
                            retRendered.removeSuffix("?") !in orderedTypeParams &&
                            (
                                retRendered.endsWith("?") ||
                                    retRendered.headKotlinTypePath() in setOf("ControlFlow", "Result", "RustResult", "Option")
                            )
                    val retTp =
                        tryReturnTypeParam
                            ?: if (!hasConcreteNonTypeParamReturn) {
                                orderedTypeParams.singleOrNull { tp -> "Try" in boundsByTp[tp].orEmpty() }
                            } else {
                                null
                            }
                    if (retTp != null) {
                        discovered.getOrPut(retTp to "from_residual") { retTp }
                    }
                    super.visitExprTry(e)
                }

                private val tryReturnTypeParam: String? =
                    (sig.output as? ReturnType.TypeReturn)?.let { out ->
                        val unwrappedOut = unwrapSynType(out.ty)
                        val directSingle =
                            (unwrappedOut as? SynType.Path)
                                ?.takeIf { it.qself == null && it.path.segments.len() == 1 }
                                ?.path
                                ?.lastKotlinTypeName()
                                ?.takeIf { tp -> tp in orderedTypeParams && "Try" in boundsByTp[tp].orEmpty() }
                        directSingle
                            ?: fnRetRendered
                                ?.trim()
                                ?.takeIf { tp -> tp in orderedTypeParams && "Try" in boundsByTp[tp].orEmpty() }
                    }
            }
        visitor.visitBlock(block)

        fun ensureDiscovered(candidates: Iterable<String>, method: String, predicate: (String) -> Boolean = { true }) {
            for (tp in candidates) {
                if (predicate(tp) && discovered.none { it.value == tp && it.key.second == method }) {
                    discovered[tp to method] = tp
                }
            }
        }
        if (usesDefaultForwarder) ensureDiscovered(defaultBoundedParams, "default")
        if (usesZeroArgParse || usesParseForwarder) {
            ensureDiscovered(orderedTypeParams, "parse") { tp ->
                val b = boundsByTp[tp].orEmpty()
                "Parse" in b || "ParseQuote" in b
            }
        }
        if (usesTokenForwarder) ensureDiscovered(orderedTypeParams, "peek") { "Token" in boundsByTp[it].orEmpty() }
        ensureDiscovered(orderedTypeParams, "clone") { it in clonedTypeParams }
    }

    private fun recordSuppressedBounds(sortedEntries: List<Map.Entry<Pair<String, String>, String>>) {
        for ((keyPair, actualTp) in sortedEntries) {
            val tpBounds = boundsByTp[actualTp].orEmpty()
            val toSuppress =
                when (keyPair.second) {
                    "parse" -> listOf("Parse", "ParseQuote")
                    "peek" -> listOf("Token")
                    else ->
                        if (emitter.isScreamingSnakeIdent(keyPair.second)) {
                            tpBounds.filter { tr ->
                                "$tr.${keyPair.second}" in emitter.headerContext.externalTraitConstTypes
                            }
                        } else {
                            emptyList()
                        }
                }
            val primOnlyTraitBounds = tpBounds.filter { tr -> emitter.isNonNominalOnlyTrait(tr) }
            for (tr in (toSuppress + primOnlyTraitBounds)) {
                if (tr in tpBounds) {
                    suppressedBoundsOut.getOrPut(actualTp) { linkedSetOf() }.add(tr)
                    emitter.witnessedSuppressedTraitNames += tr
                }
            }
        }
    }

    private fun expandTraitDeclsWithSupertraits(seedTraits: Set<String>): List<Item.Trait> {
        val visited = linkedSetOf<String>()
        val queue = ArrayDeque(seedTraits)
        val out = mutableListOf<Item.Trait>()
        while (queue.isNotEmpty()) {
            val trName = queue.removeFirst()
            if (!visited.add(trName)) continue
            val decl = emitter.lookupDeclaredTraitAst(trName) ?: continue
            out += decl
            for (sup in decl.supertraits.toList()) {
                if (sup is TypeParamBound.Trait && sup.maybe == null) {
                    sup.path.lastKotlinTypeName()?.let(queue::addLast)
                }
            }
        }
        return out
    }

    private fun inferCallSiteParamTypes(keyPair: Pair<String, String>): List<String> {
        val sites = observedCallSites[keyPair].orEmpty()
        if (sites.isEmpty()) return emptyList()
        val arity = sites.first().first.size
        val prevLocals = emitter.currentTypedLocals
        return try {
            emitter.currentTypedLocals = prevLocals + localRenderedTypes
            (0 until arity).map { argIdx ->
                sites.firstNotNullOfOrNull { (args, _) ->
                    val argExpr = args.getOrNull(argIdx) ?: return@firstNotNullOfOrNull null
                    val unwrappedArg = emitter.unwrapParenOrGroupExpr(argExpr)
                    if (unwrappedArg is Expr.Reference && unwrappedArg.mutability != null && !emitter.headerContext.rawAbiMode) {
                        val innerTy =
                            emitter.inferExprRenderedType(unwrappedArg.expr, selfTypeName)
                                ?: emitter.inferExprNumericKind(unwrappedArg.expr, selfTypeName)?.let(emitter::numericKindToPureTypeName)
                        if (innerTy != null && innerTy in WITNESS_MUT_REF_SCALARS) {
                            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ptr.MutRef")
                            return@firstNotNullOfOrNull "MutRef<$innerTy>"
                        }
                    }
                    emitter.inferExprRenderedType(argExpr, selfTypeName)
                        ?: emitter.inferExprNumericKind(argExpr, selfTypeName)?.let(emitter::numericKindToPureTypeName)
                } ?: "Any?"
            }
        } finally {
            emitter.currentTypedLocals = prevLocals
        }
    }

    private fun inferCallSiteWitnessFnType(keyPair: Pair<String, String>, actualTp: String): String? {
        val sites = observedCallSites[keyPair].orEmpty()
        if (sites.isEmpty()) return null
        val arity = sites.first().first.size
        val paramTypes = inferCallSiteParamTypes(keyPair)
        val retType = sites.firstNotNullOfOrNull { (_, hint) -> hint } ?: if (arity == 0) actualTp else "Any?"
        return "(${paramTypes.joinToString(", ")}) -> $retType"
    }

    private fun bindPreferredSubpackageHintsForTraitSig(
        traitKt: String,
        matchingBoundPath: Path?,
        matchedFn: TraitItem.Fn,
    ) {
        val nsPrefix = emitter.currentNamespacePrefix() ?: return
        if (emitter.headerContext.crateSymbolSubpackages.isEmpty()) return
        val traitSubpkg =
            emitter.scopeBuilder
                .resolveModuleBinding(traitKt)
                ?.importedPath
                ?.takeIf { it.startsWith("$nsPrefix.") }
                ?.removePrefix("$nsPrefix.")
                ?.substringBeforeLast('.', missingDelimiterValue = "")
                ?: matchingBoundPath
                    ?.segments
                    ?.toList()
                    ?.dropLast(1)
                    ?.filterNot { it.cleanIdent() in setOf("crate", "self", "super") }
                    ?.joinToString(".") { rustModuleIdentToKotlin(it.cleanIdent().replace('-', '_')) }
                    ?.takeIf { it.isNotEmpty() }
                ?: emitter.headerContext.crateSymbolSubpackages[traitKt]?.firstOrNull()
                ?: return
        val boundRawNames = hashSetOf<String>()
        object : Visit() {
            override fun visitPath(p: Path) {
                if (p.segments.len() == 1) {
                    val raw = p.segments.toList()[0].cleanIdent()
                    val kt = rustTypeIdentToKotlin(raw)
                    if (raw.firstOrNull()?.isUpperCase() == true &&
                        raw !in boundRawNames &&
                        kt !in emitter.inspector.declaredTypeNames &&
                        kt !in emitter.activeTypeParamNames
                    ) {
                        val cands = emitter.headerContext.crateSymbolSubpackages[kt].orEmpty()
                        if (cands.size > 1) {
                            val preferred =
                                cands.firstOrNull { sub ->
                                    sub == traitSubpkg || traitSubpkg.startsWith("$sub.") || sub.startsWith("$traitSubpkg.")
                                }
                            if (preferred != null) {
                                boundRawNames += raw
                                val fullPkg = if (preferred.isEmpty()) nsPrefix else "$nsPrefix.$preferred"
                                emitter.scopeBuilder.bindModuleImport(
                                    rawName = raw,
                                    kotlinName = kt,
                                    importedPath = "$fullPkg.$kt",
                                    isModuleImport = false,
                                )
                            }
                        }
                    }
                }
                super.visitPath(p)
            }
        }.visitSignature(matchedFn.sig)
    }

    private fun resolveWitnessTraitMethodSignature(
        actualTp: String,
        rawMethod: String,
        keyPair: Pair<String, String>,
    ): Pair<String, Boolean>? {
        val tpBounds = boundsByTp[actualTp].orEmpty() + ufcsTraitsByKey[keyPair].orEmpty()
        val searchTraits =
            (expandTraitDeclsWithSupertraits(tpBounds) + emitter.inspector.declaredTraitsByName.values)
                .distinctBy { it.ident.toString() }
        val tpBoundPaths = boundTraitPathsByTp[actualTp].orEmpty()
        val tpAssocBindings = assocBindingsByTp[actualTp].orEmpty()
        for (traitDecl in searchTraits) {
            val matchedFn =
                traitDecl.items.firstOrNull { tItem ->
                    tItem is TraitItem.Fn && tItem.sig.cleanFnName() == rawMethod
                } as? TraitItem.Fn ?: continue
            val traitKt = rustTypeIdentToKotlin(traitDecl.ident.toString().removePrefix("r#"))
            val matchingBoundPath = tpBoundPaths.firstOrNull { it.lastKotlinTypeName() == traitKt }
            val traitSubst =
                if (matchingBoundPath != null) {
                    buildTraitBoundTypeSubstitutions(traitDecl, matchingBoundPath)
                } else {
                    val singleTraitParam =
                        traitDecl.generics.params
                            .toList()
                            .filterIsInstance<GenericParam.TypeParam>()
                            .singleOrNull()
                            ?.ident
                            ?.cleanIdent()
                            ?.takeIf { rustTypeIdentToKotlin(it) !in orderedTypeParams }
                    if (singleTraitParam != null) {
                        mapOf(
                            singleTraitParam to
                                SynType.Path(
                                    null,
                                    Path.from(
                                        io.github.kotlinmania.procmacro2.Ident
                                            .new(actualTp, Span.callSite()),
                                    ),
                                ),
                        )
                    } else {
                        emptyMap()
                    }
                }
            val methodOnlyRawNames =
                matchedFn.sig.generics.params
                    .toList()
                    .filterIsInstance<GenericParam.TypeParam>()
                    .mapTo(linkedSetOf()) { it.ident.toString().removePrefix("r#") } - traitSubst.keys
            val siteParamTypes = if (methodOnlyRawNames.isNotEmpty()) inferCallSiteParamTypes(keyPair) else emptyList()

            fun substituteSelfAssocAndTraitParams(ty: SynType): SynType {
                val unwrapped = unwrapSynType(ty)
                if (unwrapped is SynType.Path && unwrapped.qself == null && unwrapped.path.segments.size == 2) {
                    val segs = unwrapped.path.segments.toList()
                    if (segs[0].ident.toString() == "Self") {
                        val assocKt = rustTypeIdentToKotlin(segs[1].cleanIdent())
                        tpAssocBindings[assocKt]?.let { return it }
                    }
                }
                return if (traitSubst.isEmpty()) ty else substituteSourceType(ty, traitSubst)
            }

            val matchedInputs = matchedFn.sig.inputs.toList()
            emitter.scopeBuilder.enterModuleSubscope()
            return try {
                bindPreferredSubpackageHintsForTraitSig(traitKt, matchingBoundPath, matchedFn)
                val paramTys =
                    matchedInputs.mapIndexed { idx, inp ->
                        when (inp) {
                            is FnArg.Receiver -> actualTp
                            is FnArg.Typed -> {
                                val subTy = substituteSelfAssocAndTraitParams(inp.patType.ty)
                                val directRaw = singleUnqualifiedPathIdent(unwrapSynType(subTy))
                                if (directRaw != null && directRaw in methodOnlyRawNames) {
                                    siteParamTypes.getOrNull(idx)?.takeIf { it != "Any?" } ?: "Any?"
                                } else {
                                    emitter.renderType(subTy, selfTypeName = actualTp)
                                }
                            }
                        }
                    }
                val rawRet = extractReturnSynType(matchedFn.sig.output)
                val retTy =
                    if (rawRet != null) {
                        val subRet = substituteSelfAssocAndTraitParams(rawRet)
                        val directRaw = singleUnqualifiedPathIdent(unwrapSynType(subRet))
                        if (directRaw != null && directRaw in methodOnlyRawNames) {
                            val methodRetBounds =
                                emitter
                                    .collectBoundsForNamedGenericParam(
                                        matchedFn.sig.generics,
                                        rustTypeIdentToKotlin(directRaw),
                                        selfTypeName = actualTp,
                                    ).filterIsInstance<TypeParamBound.Trait>()
                                    .filter { it.maybe == null }
                                    .mapNotNull { it.path.lastKotlinTypeName() }
                                    .toSet()
                            val uniqueBoundedCallerTp =
                                if (methodRetBounds.isNotEmpty()) {
                                    fnTypeParams.singleOrNull { tp ->
                                        methodRetBounds.all { req -> req in boundsByTp[tp].orEmpty() }
                                    }
                                } else {
                                    null
                                }
                            observedCallSites[keyPair].orEmpty().firstNotNullOfOrNull { (_, hint) -> hint }
                                ?: rustTypeIdentToKotlin(directRaw).takeIf { it in fnTypeParams }
                                ?: uniqueBoundedCallerTp
                                ?: "Any?"
                        } else {
                            emitter.renderType(subRet, selfTypeName = actualTp)
                        }
                    } else {
                        "Unit"
                    }
                "(${paramTys.joinToString(", ")}) -> $retTy" to (matchedInputs.firstOrNull() is FnArg.Receiver)
            } finally {
                emitter.scopeBuilder.exitModuleSubscope()
            }
        }
        return null
    }

    private fun registerMissingTypesInWitnessType(
        renderedTy: String,
        preferredSubpkgHint: String? = null,
    ) {
        for (ident in KotlinTokenWalker(renderedTy).collectFilteredIdentifiers()) {
            if (ident.firstOrNull()?.isUpperCase() == true &&
                !(ident.length == 1 && ident[0] in 'A'..'Z') &&
                ident !in emitter.activeTypeParamNames &&
                ident !in emitter.inspector.declaredTypeNames &&
                ident !in emitter.importedSimpleNameToPkg &&
                ident !in setOf("List", "MutableList", "Map", "MutableMap", "Set", "MutableSet", "Pair", "Result", "Unit", "Any", "Nothing", "String", "Boolean", "Byte", "UByte", "Short", "UShort", "Int", "UInt", "Long", "ULong", "Float", "Double", "Char")
            ) {
                val candidateSubs = emitter.headerContext.crateSymbolSubpackages[ident].orEmpty()
                val preferredSub =
                    if (!preferredSubpkgHint.isNullOrEmpty() && candidateSubs.size > 1) {
                        candidateSubs.firstOrNull { sub ->
                            sub == preferredSubpkgHint ||
                                preferredSubpkgHint.startsWith("$sub.") ||
                                sub.startsWith("$preferredSubpkgHint.")
                        }
                    } else {
                        null
                    }
                val subPkg = preferredSub ?: emitter.resolveBestSubpackageForSymbol(ident)
                val pkg =
                    subPkg?.let { sub ->
                        emitter.currentNamespacePrefix()?.let { ns -> if (sub.isEmpty()) ns else "$ns.$sub" }
                    } ?: emitter.headerContext.externalCrateSymbolPackages.values
                        .firstNotNullOfOrNull { it[ident]?.firstOrNull() }
                if (!pkg.isNullOrEmpty()) {
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$pkg.$ident")
                }
            }
        }
    }

    private fun buildWitnessSpec(keyPair: Pair<String, String>, actualTp: String): TypeParamWitnessSpec {
        val rawMethod = keyPair.second
        val ktMethod = rustValueIdentToKotlin(rawMethod)
        val sitesForKey = observedCallSites[keyPair].orEmpty()
        val nsPrefix = emitter.currentNamespacePrefix()
        val traitSubpkgHint =
            boundsByTp[actualTp].orEmpty().firstNotNullOfOrNull { tr ->
                val impPath = emitter.scopeBuilder.resolveModuleBinding(tr)?.importedPath
                when {
                    impPath != null && nsPrefix != null && impPath.startsWith("$nsPrefix.") ->
                        impPath.removePrefix("$nsPrefix.").substringBeforeLast('.', missingDelimiterValue = "").takeIf(String::isNotEmpty)
                    else ->
                        emitter.headerContext.crateSymbolSubpackages[tr]
                            ?.firstOrNull()
                            ?.takeIf(String::isNotEmpty)
                }
            }
        val constTy = findTraitConstRenderedType(actualTp, rawMethod)
        if (constTy != null && sitesForKey.isEmpty()) {
            registerMissingTypesInWitnessType(constTy, traitSubpkgHint)
            val constBase = constTy.headKotlinTypePath()
            val aliasDefault = emitter.headerContext.crateTypeAliasDefaults[constBase]
            val primDefault = emitter.defaultOfType(constTy).takeIf { !it.startsWith("null as ") }
            val hasValidDefaultExpr =
                emitter.resolveDefaultTraitExpr(constTy)?.takeIf { resolved ->
                    !resolved.startsWith("null as ") &&
                        (
                            !resolved.endsWith(".default()") ||
                                emitter.inspector.instanceMethodsByType[constBase]?.contains("default") == true ||
                                "$constBase.default" in emitter.headerContext.crateFnReturnTypes ||
                                emitter.scopedAbiKeysForRenderedType(constBase).any { "$it.default" in emitter.headerContext.crateFnReturnTypes } ||
                                emitter.file.items.filterIsInstance<Item.Impl>().any { impl ->
                                    impl.traitPath?.path?.lastIdentText() == "Default" &&
                                        emitter.renderImplSelfTypeForInspection(impl).headKotlinTypePath() == constBase
                                }
                        )
                }
            val resolvedDefault =
                aliasDefault
                    ?: primDefault
                    ?: hasValidDefaultExpr
                    ?: if (constTy.endsWith("?")) "null" else null
            return TypeParamWitnessSpec(
                keyTp = keyPair.first,
                actualTp = actualTp,
                rawMethodName = rawMethod,
                paramName = "${ktMethod}${actualTp}Val",
                kotlinFnType = constTy,
                defaultExpr = resolvedDefault,
            )
        }
        val traitSigPair =
            if (rawMethod !in setOf("parse", "default", "peek", "clone", "try_from", "from_output", "from_residual")) {
                resolveWitnessTraitMethodSignature(actualTp, rawMethod, keyPair)
            } else {
                null
            }
        val fnType =
            when {
                rawMethod == "parse" -> "(ParseStream) -> Result<$actualTp>"
                rawMethod == "default" -> "() -> $actualTp"
                rawMethod == "peek" -> "(Cursor) -> Boolean"
                rawMethod == "clone" -> "($actualTp) -> $actualTp"
                rawMethod == "try_from" -> {
                    val tryFromPath = boundTraitPathsByTp[actualTp].orEmpty().firstOrNull { it.lastIdentText() == "TryFrom" }
                    val srcSyn =
                        tryFromPath
                            ?.segments
                            ?.toList()
                            ?.lastOrNull()
                            ?.arguments
                            ?.firstAngleTypeArg()
                    val srcKt = srcSyn?.let { emitter.renderType(it, selfTypeName = actualTp) } ?: "Any?"
                    val resName = emitter.sourceResultName()
                    "($srcKt) -> $resName<$actualTp, *>"
                }
                rawMethod == "from" && sitesForKey.none { it.first.size != 1 } -> {
                    val inferredFn = inferCallSiteWitnessFnType(keyPair, actualTp)
                    val singleArgTy =
                        inferredFn
                            ?.substringAfter('(')
                            ?.substringBeforeLast(") ->")
                            ?.takeIf { it.isNotBlank() && it != "Any?" }
                            ?: "Any?"
                    "($singleArgTy) -> $actualTp"
                }
                rawMethod == "from_iter" -> {
                    val item =
                        boundTraitPathsByTp[actualTp]
                            .orEmpty()
                            .firstOrNull { it.lastIdentText() == "FromIterator" }
                            ?.segments
                            ?.last()
                            ?.arguments
                            ?.firstAngleTypeArg()
                    "(Iterable<${item?.let { emitter.renderType(it, selfTypeName = actualTp) } ?: "Any?"}>) -> $actualTp"
                }
                rawMethod in ZERO_ARG_SELF_PRODUCER_METHODS && sitesForKey.all { it.first.isEmpty() } -> "() -> $actualTp"
                rawMethod == "from_output" && "Try" in boundsByTp[actualTp].orEmpty() -> {
                    val outTy =
                        assocBindingsByTp[actualTp]?.get("Output")?.let { emitter.renderType(it, selfTypeName = actualTp) }
                            ?: "Any?"
                    "($outTy) -> $actualTp"
                }
                rawMethod == "from_residual" && "Try" in boundsByTp[actualTp].orEmpty() -> {
                    val rawResSyn = assocBindingsByTp[actualTp]?.get("Residual")
                    val rawResIdent =
                        (rawResSyn?.let(::unwrapSynType) as? SynType.Path)
                            ?.takeIf { it.qself == null && it.path.segments.size == 1 }
                            ?.path
                            ?.lastKotlinTypeName()
                    val resTy =
                        if (rawResIdent != null && rawResIdent in orderedTypeParams) {
                            rawResIdent
                        } else {
                            rawResSyn?.let { emitter.renderType(it, selfTypeName = actualTp) }
                                ?: "Residual".takeIf { it in orderedTypeParams }
                                ?: "Any?"
                        }
                    "($resTy) -> $actualTp"
                }
                rawMethod == "branch" && "Try" in boundsByTp[actualTp].orEmpty() -> {
                    val outTy =
                        assocBindingsByTp[actualTp]?.get("Output")?.let { emitter.renderType(it, selfTypeName = actualTp) }
                            ?: "Output".takeIf { it in orderedTypeParams }
                            ?: "Any?"
                    val resTy =
                        assocBindingsByTp[actualTp]?.get("Residual")?.let { emitter.renderType(it, selfTypeName = actualTp) }
                            ?: "Residual".takeIf { it in orderedTypeParams }
                            ?: "Any?"
                    "($actualTp) -> ControlFlow<$resTy, $outTy>"
                }
                rawMethod == "fmt" &&
                    boundsByTp[actualTp].orEmpty().any {
                        it in setOf("Display", "Debug", "LowerHex", "UpperHex", "Binary", "Octal", "Pointer", "LowerExp", "UpperExp")
                    } -> {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                    val resName = emitter.sourceResultName()
                    val errName = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.fmt.Error")
                    "($actualTp, StringBuilder) -> $resName<Unit, $errName>"
                }
                else ->
                    traitSigPair?.first
                        ?: transitiveWitnessSpecs[keyPair]?.let { tw ->
                            if (tw.actualTp == actualTp) {
                                tw.kotlinFnType
                            } else {
                                substituteTypeParamsLexical(tw.kotlinFnType, mapOf(tw.actualTp to actualTp))
                            }
                        }
                        ?: inferCallSiteWitnessFnType(keyPair, actualTp)
                        ?: "(Any?) -> Any?"
            }
        registerMissingTypesInWitnessType(fnType, traitSubpkgHint)
        val isInstMethod =
            rawMethod == "clone" ||
                traitSigPair?.second == true ||
                transitiveWitnessSpecs[keyPair]?.isInstanceMethod == true
        val blanketDefaultExpr =
            if (rawMethod == "clone") {
                "{ it }"
            } else {
                val arity =
                    fnType
                        .substringAfter('(')
                        .substringBeforeLast(") ->")
                        .trim()
                        .let { if (it.isEmpty()) 0 else KotlinTokenWalker.splitTopLevelCommaList(it).size }
                val blanketSpec =
                    if (!isInstMethod) {
                        CrateFnAstRegistry
                            .lookupBlanketTraitDefaultFns(emitter.headerContext.crateFnAstRegistryKey, ktMethod, arity)
                            .singleOrNull()
                    } else {
                        null
                    }
                if (blanketSpec != null) {
                    val tailStmt = blanketSpec.block.stmts.singleOrNull() as? Stmt.ExprStmt
                    val tailExpr = tailStmt?.takeIf { it.semiToken == null }?.expr
                    val isSelfIndependentTail =
                        arity == 0 &&
                            tailExpr != null &&
                            !synNodeMentionsRawIdent(blanketSpec.selfTypeParamKt) { it.visitExpr(tailExpr) } &&
                            !synNodeMentionsRawIdent("Self") { it.visitExpr(tailExpr) } &&
                            (
                                tailExpr is Expr.Lit ||
                                    (tailExpr is Expr.Path && tailExpr.qself == null && tailExpr.path.cleanIdentStrings() in setOf(listOf("None"), listOf("Option", "None")))
                            )
                    val identityParamIndex =
                        if (arity > 0 && tailExpr is Expr.Path && tailExpr.qself == null && tailExpr.path.segments.size == 1) {
                            val tailIdent = tailExpr.path.lastCleanIdent()
                            val typedParams =
                                blanketSpec.sig.inputs
                                    .toList()
                                    .filterIsInstance<FnArg.Typed>()
                                    .map { (emitter.unwrapTransparentPat(it.patType.pat) as? Pat.Ident)?.ident?.cleanIdent() }
                            typedParams.indexOf(tailIdent).takeIf { it >= 0 }
                        } else {
                            null
                        }
                    if (isSelfIndependentTail) {
                        "{ ${emitter.renderExpr(tailExpr, "", actualTp)} }"
                    } else if (identityParamIndex != null) {
                        val params = (0 until arity).map { idx -> if (idx == identityParamIndex) "wArg$idx" else "_" }
                        "{ ${params.joinToString(", ")} -> wArg$identityParamIndex }"
                    } else if (arity == 0) {
                        val nsPrefix = emitter.currentNamespacePrefix()
                        val fnRef =
                            if (nsPrefix != null && blanketSpec.sourceSubpkg != emitter.currentSubpackageString()) {
                                val pkg = if (blanketSpec.sourceSubpkg.isNullOrEmpty()) nsPrefix else "$nsPrefix.${blanketSpec.sourceSubpkg}"
                                emitter.bindOrQualifyResolvedCrossSymbol("$pkg.${blanketSpec.helperFnName}")
                            } else {
                                blanketSpec.helperFnName
                            }
                        "{ $fnRef<$actualTp>() }"
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
        return TypeParamWitnessSpec(
            keyTp = keyPair.first,
            actualTp = actualTp,
            rawMethodName = rawMethod,
            paramName = "${ktMethod}${actualTp}Fn",
            kotlinFnType = fnType,
            defaultExpr = blanketDefaultExpr,
            isInstanceMethod = isInstMethod,
        )
    }
}

internal fun extractAssocProjectionNameFromType(ty: SynType): String? {
    val u = unwrapSynType(ty) as? SynType.Path ?: return null
    if (u.qself == null && u.path.segments.size < 2) return null
    val lastRaw = u.path.lastCleanIdent() ?: return null
    return if (lastRaw.firstOrNull()?.isUpperCase() == true) rustTypeIdentToKotlin(lastRaw) else null
}

internal fun KotlinJ2KEmitter.collectLiftedAssocExtraWhereClauses(
    liftedAssocs: List<String>,
    combinedParams: List<GenericParam>,
    activeWhereClauses: List<WhereClause>,
    selfTypeName: String?,
    excludeNames: Set<String>,
    existingWhereClause: String,
    ownerByLiftedName: Map<String, Pair<String, String>> = emptyMap(),
): List<String> {
    if (liftedAssocs.isEmpty()) return emptyList()
    val seedTraitPaths = mutableListOf<Path>()
    val explicitAssocByOwnerTrait = linkedMapOf<Pair<String, String>, MutableMap<String, SynType>>()
    val explicitAssocByTrait = linkedMapOf<String, MutableMap<String, SynType>>()
    val ambiguousTraitAssocs = hashSetOf<Pair<String, String>>()
    val positionalArgsByOwnerTrait = linkedMapOf<Pair<String, String>, List<SynType>>()
    val positionalArgsByTrait = linkedMapOf<String, List<SynType>>()
    val ambiguousTraitPosArgs = hashSetOf<String>()

    fun recordSeedPath(ownerTp: String?, path: Path) {
        seedTraitPaths += path
        val traitKt = path.lastKotlinTypeName() ?: return
        val angleArgs =
            (path.segments.last()?.arguments as? PathArguments.AngleBracketed)
                ?.args
                ?.toList()
                ?: return
        val posTypeArgs = angleArgs.filterIsInstance<GenericArgument.TypeArg>().map { it.type }
        if (posTypeArgs.isNotEmpty()) {
            if (ownerTp != null && (ownerTp to traitKt) !in positionalArgsByOwnerTrait) {
                positionalArgsByOwnerTrait[ownerTp to traitKt] = posTypeArgs
            }
            val existingPos = positionalArgsByTrait[traitKt]
            if (existingPos == null) {
                positionalArgsByTrait[traitKt] = posTypeArgs
            } else if (existingPos.map { it.toTokenStream().toString() } != posTypeArgs.map { it.toTokenStream().toString() }) {
                ambiguousTraitPosArgs += traitKt
            }
        }
        for (ga in angleArgs) {
            if (ga is GenericArgument.AssocTypeArg) {
                val rawAssoc = ga.assoc.ident.cleanIdent()
                if (ownerTp != null) {
                    val ownerMap = explicitAssocByOwnerTrait.getOrPut(ownerTp to traitKt, ::linkedMapOf)
                    if (rawAssoc !in ownerMap) ownerMap[rawAssoc] = ga.assoc.ty
                }
                val perTrait = explicitAssocByTrait.getOrPut(traitKt, ::linkedMapOf)
                val existing = perTrait[rawAssoc]
                if (existing == null) {
                    perTrait[rawAssoc] = ga.assoc.ty
                } else if (existing.toTokenStream().toString() !=
                    ga.assoc.ty
                        .toTokenStream()
                        .toString()
                ) {
                    ambiguousTraitAssocs += traitKt to rawAssoc
                }
            } else if (ga is GenericArgument.ConstraintArg) {
                val assocOwner = rustTypeIdentToKotlin(ga.constraint.ident.cleanIdent())
                for (cb in ga.constraint.bounds.toList()) {
                    if (cb is TypeParamBound.Trait && cb.maybe == null) {
                        recordSeedPath(assocOwner, cb.path)
                    }
                }
            }
        }
    }

    for (gp in combinedParams) {
        if (gp is GenericParam.TypeParam) {
            val rawTp = rustTypeIdentToKotlin(gp.ident.toString())
            val tpName = renamedTypeParamIdentifiers[rawTp] ?: rawTp
            if (rawTp in excludeNames || tpName in excludeNames) continue
            for (b in gp.bounds.toList()) {
                if (b is TypeParamBound.Trait && b.maybe == null) recordSeedPath(rawTp, b.path)
            }
        }
    }
    for (wc in activeWhereClauses) {
        for (pred in wc.predicates.toList()) {
            if (pred is WherePredicate.TypePredicate) {
                val ownerTp = singleUnqualifiedPathIdent(unwrapSynType(pred.boundedTy))?.let(::rustTypeIdentToKotlin)
                for (b in pred.bounds.toList()) {
                    if (b is TypeParamBound.Trait && b.maybe == null) recordSeedPath(ownerTp, b.path)
                }
            }
        }
    }
    if (seedTraitPaths.isEmpty()) return emptyList()
    val visited = linkedSetOf<String>()
    val queue = ArrayDeque<Pair<String, Path?>>()
    for (p in seedTraitPaths) {
        val kt = p.lastKotlinTypeName() ?: continue
        queue.addLast(kt to p)
    }
    val liftedAssocRawNameSet =
        liftedAssocs.mapNotNullTo(hashSetOf()) { entry ->
            val name = entry.substringBefore(':').trim()
            if (name.isEmpty()) null else ownerByLiftedName[name]?.second ?: name
        }
    val traitDecls = mutableListOf<Item.Trait>()
    while (queue.isNotEmpty()) {
        val (trName, path) = queue.removeFirst()
        if (!visited.add(trName)) continue
        val decl = lookupDeclaredTraitAst(trName, path) ?: continue
        traitDecls += decl
        for (sup in decl.supertraits.toList()) {
            if (sup is TypeParamBound.Trait && sup.maybe == null) {
                sup.path.lastKotlinTypeName()?.let { queue.addLast(it to sup.path) }
            }
        }
        for (item in decl.items) {
            if (item is TraitItem.AssocType &&
                rustTypeIdentToKotlin(item.ident.toString().removePrefix("r#")) in liftedAssocRawNameSet
            ) {
                for (b in item.bounds.toList()) {
                    if (b is TypeParamBound.Trait && b.maybe == null) {
                        b.path.lastKotlinTypeName()?.let { queue.addLast(it to b.path) }
                    }
                }
            }
        }
    }
    if (traitDecls.isEmpty()) return emptyList()

    val clauses = mutableListOf<String>()
    for (assocEntry in liftedAssocs) {
        val assocName = assocEntry.substringBefore(':').trim()
        if (assocName.isEmpty() || assocName in excludeNames) continue
        val (liftedOwner, rawAssocName) = ownerByLiftedName[assocName] ?: (null to assocName)
        val inlineBound = if (':' in assocEntry) assocEntry.substringAfter(':').trim() else null
        val prevBounded = currentBoundedTypeName
        currentBoundedTypeName = assocName
        try {
            for (decl in traitDecls) {
                val declTraitKt = rustTypeIdentToKotlin(decl.ident.cleanIdent())
                for (item in decl.items) {
                    if (item is TraitItem.AssocType &&
                        rustTypeIdentToKotlin(item.ident.toString().removePrefix("r#")) == rawAssocName
                    ) {
                        val scopedSelfAssocs = linkedMapOf<String, SynType>()
                        val explicitForOwner = liftedOwner?.let { explicitAssocByOwnerTrait[it to declTraitKt] }
                        if (explicitForOwner != null) {
                            scopedSelfAssocs.putAll(explicitForOwner)
                        } else {
                            explicitAssocByTrait[declTraitKt]?.forEach { (rawAssocKey, synTy) ->
                                if ((declTraitKt to rawAssocKey) !in ambiguousTraitAssocs && rawAssocKey !in scopedSelfAssocs) {
                                    scopedSelfAssocs[rawAssocKey] = synTy
                                }
                            }
                        }
                        if (liftedOwner != null) {
                            for ((ownerAssocKey, disambiguatedName) in currentAssocParamNameByOwner) {
                                if (ownerAssocKey.first == liftedOwner && ownerAssocKey.second !in scopedSelfAssocs) {
                                    scopedSelfAssocs[ownerAssocKey.second] =
                                        SynType.Path(null, Path.from(Ident.new(disambiguatedName, Span.callSite())))
                                }
                            }
                        }
                        val declPosParamNames =
                            decl.generics.params
                                .toList()
                                .filterIsInstance<GenericParam.TypeParam>()
                                .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                        val seedPosArgs =
                            liftedOwner?.let { positionalArgsByOwnerTrait[it to declTraitKt] }
                                ?: positionalArgsByTrait[declTraitKt]?.takeIf { declTraitKt !in ambiguousTraitPosArgs }
                        val prevAssoc = currentImplAssocTypes
                        val prevSubst = substitutedTypeParamTypes
                        if (scopedSelfAssocs.isNotEmpty()) {
                            currentImplAssocTypes = prevAssoc + scopedSelfAssocs
                        }
                        if (seedPosArgs != null && declPosParamNames.isNotEmpty()) {
                            val renderedPosSubs =
                                declPosParamNames.zip(seedPosArgs).associate { (formalTp, actualSyn) ->
                                    formalTp to renderType(actualSyn, selfTypeName)
                                }
                            if (renderedPosSubs.isNotEmpty()) {
                                substitutedTypeParamTypes = prevSubst + renderedPosSubs
                            }
                        }
                        val inferredTraitOwner =
                            liftedOwner
                                ?: positionalArgsByOwnerTrait.keys
                                    .filter { it.second == declTraitKt }
                                    .map { it.first }
                                    .distinct()
                                    .singleOrNull()
                        val boundSelfType = inferredTraitOwner ?: assocName
                        val unliftedSelfAssocs =
                            decl.items
                                .filterIsInstance<TraitItem.AssocType>()
                                .map { it.ident.cleanIdent() }
                                .filter { it != rawAssocName && it !in scopedSelfAssocs }
                                .toSet()
                        try {
                            for (b in item.bounds.toList()) {
                                if (unliftedSelfAssocs.isNotEmpty()) {
                                    var mentionsUnliftedSelfAssoc = false
                                    object : Visit() {
                                        override fun visitPath(p: Path) {
                                            val pSegs = p.segments.toList()
                                            if (pSegs.size >= 2 &&
                                                pSegs[0].cleanIdent() == "Self" &&
                                                pSegs[1].cleanIdent() in unliftedSelfAssocs
                                            ) {
                                                mentionsUnliftedSelfAssoc = true
                                            }
                                            super.visitPath(p)
                                        }
                                    }.visitTypeParamBound(b)
                                    if (mentionsUnliftedSelfAssoc) continue
                                }
                                val rendered = renderTypeParamBound(b, boundSelfType) ?: continue
                                val boundHeadSimple = rendered.headKotlinTypePath().simpleKotlinTypeName()
                                val hasDanglingProjection =
                                    '<' in rendered &&
                                        KotlinTokenWalker.splitTopLevelCommaList(rendered.substringAfter('<').substringBeforeLast('>')).any { arg ->
                                            val clean = arg.trim()
                                            '.' in clean && clean.substringBefore('.') !in importedSimpleNameToPkg && !clean.startsWith("io.") && !clean.startsWith("kotlin.")
                                        }
                                if (rendered != "Any" &&
                                    rendered != assocName &&
                                    boundHeadSimple != assocName &&
                                    !rendered.contains("->") &&
                                    !rendered.startsWith("SimdElement") &&
                                    !hasDanglingProjection &&
                                    rendered != inlineBound &&
                                    "$assocName : $rendered" !in existingWhereClause
                                ) {
                                    clauses += "$assocName : $rendered"
                                }
                            }
                        } finally {
                            currentImplAssocTypes = prevAssoc
                            substitutedTypeParamTypes = prevSubst
                        }
                    }
                }
            }
        } finally {
            currentBoundedTypeName = prevBounded
        }
    }
    val existingParamNames = combinedParams.mapNotNull(GenericParam::asKotlinTypeParamName).toSet()
    for ((ownerTraitKey, assocMap) in explicitAssocByOwnerTrait) {
        val declTraitKt = ownerTraitKey.second
        val decl = traitDecls.firstOrNull { rustTypeIdentToKotlin(it.ident.cleanIdent()) == declTraitKt } ?: continue
        for ((rawAssocKey, boundSyn) in assocMap) {
            val targetParamKt =
                singleUnqualifiedPathIdent(unwrapSynType(boundSyn))
                    ?.let(::rustTypeIdentToKotlin)
                    ?.takeIf { it in existingParamNames && it !in excludeNames }
                    ?: continue
            val assocItem =
                decl.items.filterIsInstance<TraitItem.AssocType>().firstOrNull {
                    it.ident.cleanIdent() == rawAssocKey
                } ?: continue
            val prevBounded = currentBoundedTypeName
            val prevAssoc = currentImplAssocTypes
            currentBoundedTypeName = targetParamKt
            val targetAssocMap = linkedMapOf<String, SynType>()
            for ((ownerAssocKey, disambiguatedName) in currentAssocParamNameByOwner) {
                if (ownerAssocKey.first == targetParamKt) {
                    targetAssocMap[ownerAssocKey.second] =
                        SynType.Path(null, Path.from(Ident.new(disambiguatedName, Span.callSite())))
                }
            }
            if (targetAssocMap.isNotEmpty()) {
                currentImplAssocTypes = prevAssoc + targetAssocMap
            }
            try {
                for (b in assocItem.bounds.toList()) {
                    val rendered = renderTypeParamBound(b, targetParamKt) ?: continue
                    val boundHeadSimple = rendered.headKotlinTypePath().simpleKotlinTypeName()
                    if (rendered != "Any" &&
                        rendered != targetParamKt &&
                        boundHeadSimple != targetParamKt &&
                        !rendered.contains("->") &&
                        !rendered.startsWith("SimdElement") &&
                        "$targetParamKt : $rendered" !in existingWhereClause
                    ) {
                        clauses += "$targetParamKt : $rendered"
                    }
                }
            } finally {
                currentBoundedTypeName = prevBounded
                currentImplAssocTypes = prevAssoc
            }
        }
    }
    return clauses.distinct()
}

internal fun KotlinJ2KEmitter.sameFileUniqueImplMethod(
    ownerSimple: String?,
    rawMethod: String,
): Pair<ImplItem.Fn, Generics>? {
    val impls = sameFileNestedItems(file.items).filterIsInstance<Item.Impl>()
    val allMatches = mutableListOf<Triple<ImplItem.Fn, Item.Impl, String>>()
    for (impl in impls) {
        val fnItem =
            impl.items.firstOrNull { m ->
                m is ImplItem.Fn && m.sig.cleanFnName() == rawMethod && !implItemHasDocOnlyCfg(m)
            } as? ImplItem.Fn ?: continue
        val implOwnerSimple = renderImplSelfTypeForInspection(impl).headKotlinTypePath().simpleKotlinTypeName()
        allMatches += Triple(fnItem, impl, implOwnerSimple)
    }
    if (allMatches.isEmpty()) return null
    if (ownerSimple != null) {
        val exactOwnerMatches = allMatches.filter { (_, _, implOwner) -> implOwner == ownerSimple }
        val ownerMatches =
            exactOwnerMatches.ifEmpty {
                allMatches.filter { (_, impl, _) -> impl.traitPath?.path?.lastKotlinTypeName() == ownerSimple }
            }
        if (ownerMatches.size == 1) return ownerMatches[0].first to ownerMatches[0].second.generics
        if (ownerMatches.size > 1) {
            val sharedTrait =
                ownerMatches[0]
                    .second.traitPath
                    ?.path
                    ?.lastKotlinTypeName()
            val arity =
                ownerMatches[0]
                    .first.sig.inputs.size
            if (sharedTrait != null &&
                ownerMatches.all {
                    it.second.traitPath
                        ?.path
                        ?.lastKotlinTypeName() == sharedTrait && it.first.sig.inputs.size == arity
                }
            ) {
                return ownerMatches[0].first to ownerMatches[0].second.generics
            }
            return null
        }
        val single = allMatches.singleOrNull() ?: return null
        val genericNames = collectGenericTypeParamNames(single.second.generics)
        return if (single.third in genericNames) single.first to single.second.generics else null
    }
    return allMatches.singleOrNull()?.let { it.first to it.second.generics }
}

internal fun KotlinJ2KEmitter.sameFileUniqueMethodWitnessTarget(
    ownerSimple: String?,
    rawMethod: String,
): Triple<Signature, Block, Generics>? {
    sameFileUniqueImplMethod(ownerSimple, rawMethod)
        ?.takeIf { it.first.sig.hasSelfReceiver() }
        ?.let { (fnItem, generics) ->
            return Triple(fnItem.sig, fnItem.block, generics)
        }
    val traitMatches = mutableListOf<Triple<TraitItem.Fn, Item.Trait, Block>>()
    for (traitDecl in sameFileNestedItems(file.items).filterIsInstance<Item.Trait>()) {
        val fnItem =
            traitDecl.items.firstOrNull { m ->
                m is TraitItem.Fn && m.sig.cleanFnName() == rawMethod && m.default != null
            } as? TraitItem.Fn ?: continue
        val blk = fnItem.default ?: continue
        traitMatches += Triple(fnItem, traitDecl, blk)
    }
    val sameFileTraitMatch =
        when {
            traitMatches.isEmpty() -> null
            ownerSimple != null -> {
                val ownerMatches =
                    traitMatches.filter { (_, traitDecl, _) ->
                        rustTypeIdentToKotlin(traitDecl.ident.toString().removePrefix("r#")) == ownerSimple
                    }
                ownerMatches.singleOrNull()?.let { Triple(it.first.sig, it.third, it.second.generics) }
            }
            else -> traitMatches.singleOrNull()?.let { Triple(it.first.sig, it.third, it.second.generics) }
        }
    if (sameFileTraitMatch != null) return sameFileTraitMatch
    if (ownerSimple != null) {
        for (impl in sameFileNestedItems(file.items).filterIsInstance<Item.Impl>()) {
            if (itemHasDocOnlyCfg(impl)) continue
            val tPath = impl.traitPath?.path ?: continue
            val implOwnerSimple = renderImplSelfTypeForInspection(impl).headKotlinTypePath().simpleKotlinTypeName()
            if (implOwnerSimple != ownerSimple) continue
            val traitKt = tPath.lastKotlinTypeName() ?: continue
            val traitDecl = lookupDeclaredTraitAst(traitKt, tPath) ?: continue
            val defaultFn =
                traitDecl.items
                    .filterIsInstance<TraitItem.Fn>()
                    .firstOrNull {
                        it.default != null &&
                            !traitItemHasDocOnlyCfg(it) &&
                            it.sig.hasSelfReceiver() &&
                            it.sig.cleanFnName() == rawMethod
                    }
            if (defaultFn != null) {
                return Triple(defaultFn.sig, defaultFn.default!!, impl.generics)
            }
        }
    }
    ownerSimple?.let { CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, it, rawMethod) }?.let { return it }
    if (ownerSimple != null) {
        val crossTraitDecl = lookupDeclaredTraitAst(ownerSimple)
        val crossDefaultFn =
            crossTraitDecl
                ?.items
                ?.filterIsInstance<TraitItem.Fn>()
                ?.firstOrNull {
                    it.default != null &&
                        !traitItemHasDocOnlyCfg(it) &&
                        it.sig.hasSelfReceiver() &&
                        it.sig.cleanFnName() == rawMethod
                }
        if (crossDefaultFn != null) {
            return Triple(crossDefaultFn.sig, crossDefaultFn.default!!, crossTraitDecl.generics)
        }
    }
    return null
}

internal fun KotlinJ2KEmitter.crossFileTraitMethodWitnessTarget(
    traitKt: String,
    rawMethod: String,
): Triple<Signature, Block, Generics>? {
    val visited = hashSetOf<String>()
    val queue = ArrayDeque<String>()
    queue.addLast(traitKt)
    while (queue.isNotEmpty()) {
        val cur = queue.removeFirst()
        if (!visited.add(cur)) continue
        val decl = lookupDeclaredTraitAst(cur)
        val defaultFn =
            decl
                ?.items
                ?.filterIsInstance<TraitItem.Fn>()
                ?.firstOrNull {
                    it.default != null &&
                        !traitItemHasDocOnlyCfg(it) &&
                        it.sig.hasSelfReceiver() &&
                        it.sig.cleanFnName() == rawMethod
                }
        if (defaultFn != null) {
            return Triple(defaultFn.sig, defaultFn.default!!, decl.generics)
        }
        CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, cur, rawMethod)?.let { return it }
        decl?.supertraits?.toList()?.forEach { bound ->
            (bound as? TypeParamBound.Trait)
                ?.takeIf { it.maybe == null }
                ?.path
                ?.lastKotlinTypeName()
                ?.let(queue::addLast)
        }
        headerContext.crateTraitSupertraits[cur].orEmpty().forEach(queue::addLast)
    }
    return null
}

internal fun KotlinJ2KEmitter.inspectCalleeSignatureWitnesses(
    calleeSig: Signature,
    calleeBlock: Block?,
    ownerGenerics: Generics? = null,
    calleeSelfTypeName: String? = null,
): List<TypeParamWitnessSpec> {
    if (calleeBlock == null) return emptyList()
    val start = calleeSig.ident.span().start()
    val ownerParamsCount = ownerGenerics?.params?.len() ?: 0
    val key =
        "${calleeSig.ident.cleanIdent()}@${start.line}:${start.column}:${calleeBlock.hashCode()}:${calleeSelfTypeName.orEmpty()}:$ownerParamsCount"
    val fastResult =
        calleeWitnessCache[key]
            ?: inFlightWitnessMemo[key]
            ?: activeWitnessInspectionDepth[key]?.let { activeDepth ->
                if (activeDepth < witnessInspectionMinBackEdgeDepth) {
                    witnessInspectionMinBackEdgeDepth = activeDepth
                }
                emptyList()
            }
    if (fastResult != null) return fastResult
    val prevTypeParamTraitBounds = currentTypeParamTraitBounds
    val prevTypeParamAssocBindings = currentTypeParamAssocBindings
    val prevTypeParamBoundTraitPaths = currentTypeParamBoundTraitPaths
    val isRoot = activeWitnessInspectionKeys.isEmpty()
    val myDepth = activeWitnessInspectionKeys.size
    val prevMinBackEdge = witnessInspectionMinBackEdgeDepth
    witnessInspectionMinBackEdgeDepth = Int.MAX_VALUE
    activeWitnessInspectionKeys.add(key)
    activeWitnessInspectionDepth[key] = myDepth
    val prevActiveTps = activeTypeParamNames
    val prevTraitAssocNames = currentTraitAssocParamNames
    val prevAssocParamNameByOwner = currentAssocParamNameByOwner
    return try {
        val ownerParams = ownerGenerics?.params?.toList().orEmpty()
        val calleeParams = calleeSig.generics.params.toList()
        val combinedParams = ownerParams + calleeParams
        val ownerWhere = ownerGenerics?.whereClause
        val liftedSpec =
            liftDisambiguatedAssocTypesFromBounds(
                combinedParams = combinedParams,
                ownerWhere = ownerWhere,
                fnWhere = calleeSig.generics.whereClause,
            )
        val lifted = liftedSpec.orderedNames
        val combinedTpNames = combinedParams.mapNotNull { it.asKotlinTypeParamName() }
        activeTypeParamNames = prevActiveTps + combinedTpNames + lifted
        currentTraitAssocParamNames = prevTraitAssocNames + lifted
        if (liftedSpec.byOwnerAndAssoc.isNotEmpty()) {
            currentAssocParamNameByOwner = prevAssocParamNameByOwner + liftedSpec.byOwnerAndAssoc
        }
        val result =
            collectTypeParamWitnessSpecs(
                sig = calleeSig,
                combinedParams = combinedParams,
                ownerWhere = ownerWhere,
                implWhere = null,
                fnWhere = calleeSig.generics.whereClause,
                block = calleeBlock,
                selfTypeName = calleeSelfTypeName,
                suppressedBoundsOut = mutableMapOf(),
                extraOrderedTypeParams = lifted,
            )
        if (witnessInspectionMinBackEdgeDepth >= myDepth) {
            calleeWitnessCache[key] = result
        } else {
            inFlightWitnessMemo[key] = result
        }
        result
    } finally {
        activeTypeParamNames = prevActiveTps
        currentTraitAssocParamNames = prevTraitAssocNames
        currentAssocParamNameByOwner = prevAssocParamNameByOwner
        val childMinBackEdge = witnessInspectionMinBackEdgeDepth
        witnessInspectionMinBackEdgeDepth = minOf(prevMinBackEdge, childMinBackEdge)
        currentTypeParamTraitBounds = prevTypeParamTraitBounds
        currentTypeParamAssocBindings = prevTypeParamAssocBindings
        currentTypeParamBoundTraitPaths = prevTypeParamBoundTraitPaths
        activeWitnessInspectionKeys.remove(key)
        activeWitnessInspectionDepth.remove(key)
        if (isRoot) {
            inFlightWitnessMemo.clear()
            witnessInspectionMinBackEdgeDepth = Int.MAX_VALUE
        }
    }
}

internal fun buildTraitBoundTypeSubstitutions(
    traitDecl: Item.Trait,
    boundPath: Path,
): Map<String, SynType> {
    val traitParamNames =
        traitDecl.generics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
            .map { it.ident.toString().removePrefix("r#") }
    val boundTypeArgs =
        (
            boundPath.segments
                .toList()
                .lastOrNull()
                ?.arguments as? PathArguments.AngleBracketed
        )?.args
            ?.toList()
            .orEmpty()
            .filterIsInstance<GenericArgument.TypeArg>()
            .map { it.type }
    if (traitParamNames.isEmpty() || boundTypeArgs.isEmpty()) return emptyMap()
    return traitParamNames.zip(boundTypeArgs).toMap()
}

internal fun KotlinJ2KEmitter.resolveTraitBoundMethodParamPointerKinds(
    tpName: String,
    rawMethod: String,
    arity: Int,
): List<String>? {
    if (tpName !in activeTypeParamNames) return null
    for (boundPath in currentTypeParamBoundTraitPaths[tpName].orEmpty()) {
        val traitKt = boundPath.lastKotlinTypeName() ?: continue
        val traitDecl = lookupDeclaredTraitAst(traitKt, boundPath) ?: continue
        val matchedFn =
            traitDecl.items.firstOrNull { item ->
                item is TraitItem.Fn &&
                    item.sig.cleanFnName() == rawMethod &&
                    item.sig.hasSelfReceiver() &&
                    item.sig.inputs
                        .toList()
                        .filterIsInstance<FnArg.Typed>()
                        .size == arity
            } as? TraitItem.Fn ?: continue
        val traitSubst = buildTraitBoundTypeSubstitutions(traitDecl, boundPath)
        val ptrKinds =
            matchedFn.sig.inputs
                .toList()
                .filterIsInstance<FnArg.Typed>()
                .map { input ->
                    val subTy = if (traitSubst.isEmpty()) input.patType.ty else substituteSourceType(input.patType.ty, traitSubst)
                    when (val u = unwrapSynType(subTy)) {
                        is SynType.Ptr -> if (u.mutability is PointerMutability.Mut) "MUT_PTR" else "CONST_PTR"
                        else -> ""
                    }
                }
        if (ptrKinds.any { it.isNotEmpty() }) return ptrKinds
    }
    return null
}

internal fun resolveLiftedAssocTypeBinding(
    assocTp: String,
    calleeTypeParams: List<String>,
    explicitTypeArgs: List<SynType>,
    bindings: Map<String, SynType>,
    callerAssocBindings: Map<String, Map<String, SynType>>,
): SynType? {
    for ((idx, tpName) in calleeTypeParams.withIndex()) {
        val rawArgTy = (explicitTypeArgs.getOrNull(idx) ?: bindings[tpName])?.let(::unwrapSynType) ?: continue
        if (rawArgTy is SynType.FnPtr) {
            when (assocTp) {
                "Return" ->
                    return when (val out = rawArgTy.output) {
                        is ReturnType.TypeReturn -> out.ty
                        is ReturnType.Default -> SynType.Tuple(Paren(Span.callSite()), SynTypeList())
                    }
                "Arguments" -> {
                    val extraArgs =
                        rawArgTy.inputs
                            .toList()
                            .drop(2)
                            .map { it.ty }
                    return when (extraArgs.size) {
                        0 -> SynType.Tuple(Paren(Span.callSite()), SynTypeList())
                        1 -> extraArgs[0]
                        else -> {
                            val elems = SynTypeList()
                            for (argTy in extraArgs) {
                                elems.push(argTy) { Comma.default() }
                            }
                            SynType.Tuple(Paren(Span.callSite()), elems)
                        }
                    }
                }
            }
        }
        val callerSyn = rawArgTy as? SynType.Path ?: continue
        if (callerSyn.qself != null) continue
        val callerRaw = callerSyn.path.singleSegment()?.cleanIdent() ?: continue
        val callerKt = rustTypeIdentToKotlin(callerRaw)
        callerAssocBindings[callerKt]?.get(assocTp)?.let { return it }
    }
    return null
}

internal fun renderedKotlinTypeToSynType(renderedRaw: String): SynType? {
    val trimmed = renderedRaw.trim()
    if (trimmed.isEmpty() || '(' in trimmed || "->" in trimmed || '*' in trimmed) return null
    val rustSrc =
        if (trimmed.endsWith("?")) {
            "Option<${trimmed.dropLast(1).trim().replace(".", "::")}>"
        } else {
            trimmed.replace(".", "::")
        }
    return SynAstFragmentParser.parseSynTypeFromString(rustSrc)
}

internal fun unifyCalleeParamTypeBindings(
    calleeSig: Signature,
    callerArgSynTypes: List<SynType?>,
    extraTypeParamNames: Set<String> = emptySet(),
): Map<String, SynType> {
    val calleeParamNames =
        calleeSig.generics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
            .mapTo(linkedSetOf()) { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
            .apply { addAll(extraTypeParamNames) }
    if (calleeParamNames.isEmpty()) return emptyMap()
    val out = linkedMapOf<String, SynType>()

    fun matchTypes(formal: SynType, actual: SynType) {
        val f = unwrapSynType(formal)
        val a = unwrapSynType(actual)
        if (f is SynType.Path && f.qself == null && f.path.segments.len() == 1 &&
            f.path.segments
                .first()
                ?.arguments is PathArguments.None
        ) {
            val fKt = rustTypeIdentToKotlin(f.path.lastCleanIdent().orEmpty())
            if (fKt in calleeParamNames && fKt !in out) {
                out[fKt] = a
                return
            }
        }
        when {
            f is SynType.Ptr && a is SynType.Ptr -> matchTypes(f.elem, a.elem)
            f is SynType.Reference && a is SynType.Reference -> matchTypes(f.elem, a.elem)
            f is SynType.Slice && a is SynType.Slice -> matchTypes(f.elem, a.elem)
            f is SynType.Array && a is SynType.Array -> matchTypes(f.elem, a.elem)
            f is SynType.Tuple && a is SynType.Tuple ->
                f.elems
                    .toList()
                    .zip(a.elems.toList())
                    .forEach { (fe, ae) -> matchTypes(fe, ae) }
            f is SynType.Path && a is SynType.Path && f.qself == null && a.qself == null -> {
                val fLast =
                    f.path.segments
                        .toList()
                        .lastOrNull() ?: return
                val aLast =
                    a.path.segments
                        .toList()
                        .lastOrNull() ?: return
                if (fLast.cleanIdent() != aLast.cleanIdent()) return
                val fArgs =
                    (fLast.arguments as? PathArguments.AngleBracketed)
                        ?.args
                        ?.toList()
                        .orEmpty()
                        .filterIsInstance<GenericArgument.TypeArg>()
                val aArgs =
                    (aLast.arguments as? PathArguments.AngleBracketed)
                        ?.args
                        ?.toList()
                        .orEmpty()
                        .filterIsInstance<GenericArgument.TypeArg>()
                fArgs.zip(aArgs).forEach { (fa, aa) -> matchTypes(fa.type, aa.type) }
            }
        }
    }

    val typedInputs = calleeSig.inputs.toList().filterIsInstance<FnArg.Typed>()
    for ((idx, input) in typedInputs.withIndex()) {
        val actual = callerArgSynTypes.getOrNull(idx) ?: continue
        matchTypes(input.patType.ty, actual)
    }
    return out
}

private val TRANSPARENT_ENCODE_WRAPPERS: Set<String> =
    setOf("Option", "ManuallyDrop", "UnsafeCell", "Cell", "MaybeUninit", "Wrapping")

private val ENCODE_ASSOC_CONST_NAMES: Set<String> =
    setOf("ENCODING", "ENCODING_REF", "ENCODING_RETURN", "ENCODING_ARGUMENT", "ENCODINGS")

internal fun KotlinJ2KEmitter.hasEncodeCrateInScope(): Boolean =
    resolveCrateSubpackageTargetPkg("Encoding") != null ||
        "Encoding" in inspector.declaredTypeNames ||
        "Encoding" in importedSimpleNameToPkg ||
        headerContext.externalCrateSymbolPackages.values.any { "Encoding" in it } ||
        headerContext.externalCompanionExtensionPackages.keys.any {
            it.endsWith(".ENCODING") || it.endsWith(".ENCODING_REF")
        }

internal fun KotlinJ2KEmitter.registerEncodeConstImport(
    ownerKt: String,
    constName: String,
) {
    val cleanOwner = ownerKt.headKotlinTypePath().simpleKotlinTypeName()
    if (cleanOwner.isNotEmpty() &&
        cleanOwner !in
        setOf(
            "Unit",
            "Boolean",
            "Byte",
            "Short",
            "Int",
            "Long",
            "UByte",
            "UShort",
            "UInt",
            "ULong",
            "Usize",
            "Isize",
            "Float",
            "Double",
            "Char",
            "String",
        ) &&
        cleanOwner !in KOTLIN_STDLIB_SHADOWED_IMPORTS
    ) {
        ensureCrateSubpackageTypeImport(cleanOwner)
        if (cleanOwner !in inspector.declaredTypeNames && cleanOwner !in importedSimpleNameToPkg) {
            val extPkg =
                headerContext.externalCrateSymbolPackages.values
                    .firstNotNullOfOrNull { it[cleanOwner]?.firstOrNull() }
            if (extPkg != null) {
                registerCrateSubpackageSymbolImport(cleanOwner, extPkg, qualifyOnCollision = false)
            }
        }
    }
    val resolvedOwner = resolveTypeAliasOwnerName(ownerKt)
    registerCompanionExtensionImportIfNeeded("$ownerKt.$constName")
    if (resolvedOwner != ownerKt) {
        registerCompanionExtensionImportIfNeeded("$resolvedOwner.$constName")
    }
    resolveCrateSubpackageTargetPkg(constName)?.let { pkg ->
        registerCrateSubpackageSymbolImport(constName, pkg, qualifyOnCollision = false)
    }
}

internal fun KotlinJ2KEmitter.isFnPtrSamEncodeType(ty: SynType?): Boolean {
    val u = ty?.let(::unwrapSynType) ?: return false
    if (u is SynType.FnPtr) return true
    if (u is SynType.Path && u.qself == null) {
        val ktName = u.path.lastKotlinTypeName() ?: return false
        return ktName in headerContext.crateFnPtrInvokeTemplates ||
            ktName in synthesizedSamDeclarations ||
            inspector.typeAliasTargets[ktName]?.let(::unwrapSynType) is SynType.FnPtr
    }
    return false
}

internal fun KotlinJ2KEmitter.renderEncodeAssociatedConstExpr(
    synTy: SynType?,
    fallbackKt: String,
    requestedConst: String,
    selfTypeName: String?,
): String {
    fun registerEncodingType() {
        val pkg =
            resolveCrateSubpackageTargetPkg("Encoding")
                ?: headerContext.externalCrateSymbolPackages.values
                    .firstNotNullOfOrNull { it["Encoding"]?.firstOrNull() }
        if (pkg != null) {
            registerCrateSubpackageSymbolImport("Encoding", pkg, qualifyOnCollision = false)
        }
    }

    fun renderPointerPointeeEncoding(elemRaw: SynType): String {
        var elem = unwrapSynType(elemRaw)
        while (elem is SynType.Path && elem.qself == null && elem.path.lastCleanIdent() in TRANSPARENT_ENCODE_WRAPPERS) {
            val wrappedInner =
                elem.path
                    .lastAngleTypeArgs()
                    .singleOrNull()
                    ?.let(::unwrapSynType) ?: break
            if (wrappedInner is SynType.Ptr || wrappedInner is SynType.Reference) {
                elem = wrappedInner
            } else {
                break
            }
        }
        return when {
            elem is SynType.Ptr || elem is SynType.Reference -> {
                registerEncodingType()
                "Encoding.Pointer(${renderEncodeAssociatedConstExpr(elem, fallbackKt, "ENCODING", selfTypeName)})"
            }
            elem is SynType.Path && elem.qself == null && elem.path.lastCleanIdent() == "c_void" -> {
                registerEncodingType()
                "Encoding.Pointer(Encoding.Void)"
            }
            else -> {
                val elemKt = renderType(elem, selfTypeName).headKotlinTypePath()
                registerEncodeConstImport(elemKt, "ENCODING_REF")
                "$elemKt.ENCODING_REF"
            }
        }
    }

    val u = synTy?.let(::unwrapSynType)
    return when {
        requestedConst == "ENCODINGS" -> {
            when {
                u is SynType.Tuple && u.elems.isEmpty() -> {
                    registerEncodeConstImport("Unit", "ENCODINGS")
                    "Unit.ENCODINGS"
                }
                u is SynType.Tuple -> {
                    val encodedElems =
                        u.elems.toList().map { elemSyn ->
                            val elemKt = renderType(elemSyn, selfTypeName).headKotlinTypePath()
                            renderEncodeAssociatedConstExpr(elemSyn, elemKt, "ENCODING", selfTypeName)
                        }
                    "listOf(${encodedElems.joinToString(", ")})"
                }
                else -> {
                    val kt = u?.let { renderType(it, selfTypeName).headKotlinTypePath() } ?: fallbackKt
                    if (kt == "Unit") {
                        registerEncodeConstImport("Unit", "ENCODINGS")
                        "Unit.ENCODINGS"
                    } else {
                        "listOf(${renderEncodeAssociatedConstExpr(u, kt, "ENCODING", selfTypeName)})"
                    }
                }
            }
        }
        u is SynType.Tuple && u.elems.isEmpty() -> {
            val c = if (requestedConst == "ENCODING_RETURN") "ENCODING_RETURN" else "ENCODING"
            registerEncodeConstImport("Unit", c)
            "Unit.$c"
        }
        u is SynType.Path && u.qself != null && u.path.lastCleanIdent() in setOf("__Inner", "Inner") -> {
            val inner = unwrapSynType(u.qself!!.ty)
            if (inner is SynType.Path && inner.qself == null && inner.path.lastCleanIdent() == "bool") {
                registerEncodeConstImport("Bool", "ENCODING")
                "Bool.ENCODING"
            } else {
                renderEncodeAssociatedConstExpr(inner, fallbackKt, requestedConst, selfTypeName)
            }
        }
        u is SynType.Path && u.qself == null && u.path.lastCleanIdent() in TRANSPARENT_ENCODE_WRAPPERS -> {
            val innerSyn = u.path.lastAngleTypeArgs().singleOrNull()
            if (innerSyn != null) {
                renderEncodeAssociatedConstExpr(innerSyn, fallbackKt, requestedConst, selfTypeName)
            } else {
                registerEncodeConstImport(fallbackKt, requestedConst)
                "$fallbackKt.$requestedConst"
            }
        }
        u is SynType.Path && u.qself == null && u.path.lastCleanIdent() == "AtomicPtr" -> {
            val innerSyn = u.path.lastAngleTypeArgs().singleOrNull()
            if (innerSyn != null) {
                registerEncodingType()
                "Encoding.Atomic(${renderPointerPointeeEncoding(innerSyn)})"
            } else {
                registerEncodeConstImport(fallbackKt, requestedConst)
                "$fallbackKt.$requestedConst"
            }
        }
        u is SynType.Ptr || u is SynType.Reference -> {
            if (requestedConst == "ENCODING_REF") {
                registerEncodingType()
                "Encoding.Pointer(${renderEncodeAssociatedConstExpr(u, fallbackKt, "ENCODING", selfTypeName)})"
            } else {
                val elem = if (u is SynType.Ptr) u.elem else (u as SynType.Reference).elem
                renderPointerPointeeEncoding(elem)
            }
        }
        isFnPtrSamEncodeType(u) -> {
            registerEncodingType()
            "Encoding.Pointer(Encoding.Unknown)"
        }
        u is SynType.Array -> {
            registerEncodingType()
            val lenStr = renderTypedNumericInitializer(u.len, NumericKind.U64, "", selfTypeName)
            val elemKt = renderType(u.elem, selfTypeName).headKotlinTypePath()
            "Encoding.Array($lenStr, ${renderEncodeAssociatedConstExpr(u.elem, elemKt, "ENCODING", selfTypeName)})"
        }
        else -> {
            val kt = u?.let { renderType(it, selfTypeName).headKotlinTypePath() } ?: fallbackKt
            val c = if (requestedConst in setOf("ENCODING_RETURN", "ENCODING_ARGUMENT") && kt != "Unit") "ENCODING" else requestedConst
            registerEncodeConstImport(kt, c)
            "$kt.$c"
        }
    }
}

internal fun KotlinJ2KEmitter.extractExpectedTypeParamBindings(
    templateTy: String,
    expectedTy: String,
    calleeTypeParams: Set<String>,
    out: MutableMap<String, String>,
) {
    val cleanTemplate = templateTy.trim()
    val cleanExpected = expectedTy.trim()
    if (cleanTemplate.isEmpty() || cleanExpected.isEmpty() || cleanExpected in setOf("Unit", "Any", "Any?", "*", "Nothing")) return
    if (cleanTemplate.endsWith("?") && cleanExpected.endsWith("?")) {
        extractExpectedTypeParamBindings(
            templateTy = cleanTemplate.removeSuffix("?").trim(),
            expectedTy = cleanExpected.removeSuffix("?").trim(),
            calleeTypeParams = calleeTypeParams,
            out = out,
        )
        return
    }
    val nonNullTemplate = cleanTemplate.removeSuffix("?").trim()
    val nonNullExpected = cleanExpected.removeSuffix("?").trim()
    if (nonNullTemplate in calleeTypeParams) {
        if (nonNullExpected !in calleeTypeParams &&
            nonNullExpected !in activeTypeParamNames &&
            nonNullExpected !in setOf("Any", "Any?", "Unit", "*", "Nothing") &&
            nonNullTemplate !in out
        ) {
            out[nonNullTemplate] = nonNullExpected
        }
        return
    }
    val tplOk = rustResultOkPayloadType(nonNullTemplate)
    if (tplOk != null) {
        val expOk = rustResultOkPayloadType(nonNullExpected) ?: nonNullExpected
        extractExpectedTypeParamBindings(tplOk, expOk, calleeTypeParams, out)
        return
    }
    val parsedTpl = nonNullTemplate.asKotlinRenderedType() ?: return
    val parsedExp = nonNullExpected.asKotlinRenderedType() ?: return
    if (parsedTpl.simpleName == parsedExp.simpleName && parsedTpl.typeArgs.size == parsedExp.typeArgs.size) {
        for (i in parsedTpl.typeArgs.indices) {
            extractExpectedTypeParamBindings(parsedTpl.typeArgs[i], parsedExp.typeArgs[i], calleeTypeParams, out)
        }
    }
}

internal fun KotlinJ2KEmitter.resolveForwardedWitnessArgsForSignature(
    calleeSig: Signature,
    calleeBlock: Block?,
    explicitTypeArgs: List<SynType>,
    renderedExistingArgs: List<String>,
    selfTypeName: String?,
    rawCallArgs: List<Expr> = emptyList(),
    ownerGenerics: Generics? = null,
    calleeSelfTypeName: String? = null,
    receiverRenderedType: String? = null,
    expectedReturnRenderedType: String? = null,
): List<String> {
    val calleeWitnesses = inspectCalleeSignatureWitnesses(calleeSig, calleeBlock, ownerGenerics, calleeSelfTypeName = calleeSelfTypeName)
    if (calleeWitnesses.isEmpty()) return emptyList()
    val calleeTypeParams =
        calleeSig.generics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
    val ownerTypeParams =
        ownerGenerics
            ?.params
            ?.toList()
            .orEmpty()
            .filterIsInstance<GenericParam.TypeParam>()
            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
    val ownerOnlyTypeParamNames = ownerTypeParams.toSet() - calleeTypeParams.toSet()
    val recvTypeArgs =
        receiverRenderedType
            ?.removeSuffix("?")
            ?.trim()
            ?.asKotlinRenderedType()
            ?.typeArgs
            .orEmpty()
    val effectiveRecvTypeArgs =
        if (recvTypeArgs.size < ownerTypeParams.size && recvTypeArgs.isNotEmpty()) {
            val nested =
                recvTypeArgs[0]
                    .removeSuffix("?")
                    .trim()
                    .asKotlinRenderedType()
                    ?.typeArgs
                    .orEmpty()
            if (nested.size >= ownerTypeParams.size) nested else recvTypeArgs
        } else {
            recvTypeArgs
        }
    val selfFallbackTypeArgs =
        selfTypeName
            ?.removeSuffix("?")
            ?.trim()
            ?.asKotlinRenderedType()
            ?.typeArgs
            .orEmpty()
            .let { outer ->
                if (outer.size < ownerTypeParams.size && outer.isNotEmpty()) {
                    val nested =
                        outer[0]
                            .removeSuffix("?")
                            .trim()
                            .asKotlinRenderedType()
                            ?.typeArgs
                            .orEmpty()
                    if (nested.size >= ownerTypeParams.size) nested else outer
                } else {
                    outer
                }
            }
    val ownerRecvBindings =
        buildMap {
            for (i in 0 until minOf(ownerTypeParams.size, effectiveRecvTypeArgs.size)) {
                val rawArg = effectiveRecvTypeArgs[i].trim()
                val rawArgHead = rawArg.headKotlinTypePath().simpleKotlinTypeName()
                val selfFallbackArg = selfFallbackTypeArgs.getOrNull(i)?.trim().orEmpty()
                val isUnsubstitutedFormal =
                    rawArgHead == ownerTypeParams[i] &&
                        rawArgHead !in activeTypeParamNames &&
                        (
                            (
                                selfFallbackArg.isNotEmpty() &&
                                    selfFallbackArg != rawArg &&
                                    selfFallbackArg != "*"
                            ) ||
                                (
                                    rawArgHead !in inspector.declaredTypeNames &&
                                        rawArgHead !in headerContext.crateSymbolSubpackages &&
                                        rawArgHead !in importedSimpleNameToPkg
                                )
                        )
                val arg =
                    if (isUnsubstitutedFormal) {
                        selfFallbackArg
                    } else {
                        rawArg
                    }
                if (arg.isNotEmpty() && arg != "*") {
                    put(ownerTypeParams[i], arg)
                }
            }
        }
    val inferredBindings =
        if (explicitTypeArgs.isEmpty() && rawCallArgs.isNotEmpty()) {
            val argSyns =
                rawCallArgs.map { argExpr ->
                    val unwrapped = unwrapParenOrGroupExpr(argExpr)
                    val pathIdent =
                        (unwrapped as? Expr.Path)
                            ?.takeIf { it.qself == null }
                            ?.path
                            ?.singleSegment()
                            ?.cleanIdent()
                    val localKt = pathIdent?.let { scopeBuilder.resolveLocalKotlinName(it) ?: rustValueIdentToKotlin(it) }
                    val tupleSyn =
                        (unwrapped as? Expr.Tuple)?.takeIf { it.elems.size >= 2 }?.let { tup ->
                            val elemList = SynTypeList()
                            for (elem in tup.elems.toList()) {
                                val elemSyn =
                                    sourceInitializerType(elem)
                                        ?: inferExprRenderedType(elem, selfTypeName)?.let(::renderedKotlinTypeToSynType)
                                        ?: inferExprNumericKind(elem, selfTypeName)
                                            ?.let { renderedKotlinTypeToSynType(numericKindToPureTypeName(it)) }
                                        ?: renderedKotlinTypeToSynType("Any?")!!
                                elemList.push(elemSyn) { Comma.default() }
                            }
                            SynType.Tuple(Paren(Span.callSite()), elemList)
                        }
                    tupleSyn
                        ?: (localKt?.let { currentSourceParameterTypes[it] })
                        ?: sourceInitializerType(argExpr)
                        ?: inferExprRenderedType(argExpr, selfTypeName)?.let(::renderedKotlinTypeToSynType)
                }
            val unified = unifyCalleeParamTypeBindings(calleeSig, argSyns, extraTypeParamNames = ownerOnlyTypeParamNames).toMutableMap()
            for ((paramIdx, formalTp) in extractStrippedPointerParamTypeParams(calleeSig)) {
                if (formalTp in unified) continue
                val argExpr = rawCallArgs.getOrNull(paramIdx) ?: continue
                val pointeeKt =
                    inferErasedPointerPointeeRenderedType(argExpr, selfTypeName)
                        ?.takeIf { it.isNotEmpty() && it != "*" && it != "Any?" }
                        ?: continue
                if (pointeeKt.all { it.isLetterOrDigit() || it == '_' }) {
                    unified[formalTp] = SynType.Path(null, Path.from(Ident.new(pointeeKt, Span.callSite())))
                }
            }
            unified
        } else {
            emptyMap()
        }
    val returnInferredBindings =
        buildMap<String, String> {
            val expectedRet = expectedReturnRenderedType?.trim()
            val calleeOutSyn = extractReturnSynType(calleeSig.output)
            if (expectedRet != null && expectedRet !in setOf("Unit", "Any", "Any?", "*") && calleeOutSyn != null) {
                val calleeOutRendered = renderType(calleeOutSyn, calleeSelfTypeName).trim()
                val calleeAllTps = (calleeTypeParams + ownerOnlyTypeParamNames).toSet()
                extractExpectedTypeParamBindings(
                    templateTy = calleeOutRendered,
                    expectedTy = expectedRet,
                    calleeTypeParams = calleeAllTps,
                    out = this,
                )
            }
        }
    val result = mutableListOf<String>()
    for (ws in calleeWitnesses) {
        val tpIdx = calleeTypeParams.indexOf(ws.actualTp)
        val targetArgSyn =
            when {
                tpIdx >= 0 -> explicitTypeArgs.getOrNull(tpIdx) ?: inferredBindings[ws.actualTp]
                ws.actualTp in ownerOnlyTypeParamNames -> inferredBindings[ws.actualTp]
                else ->
                    inferredBindings[ws.actualTp]
                        ?: resolveLiftedAssocTypeBinding(
                            assocTp = ws.actualTp,
                            calleeTypeParams = calleeTypeParams,
                            explicitTypeArgs = explicitTypeArgs,
                            bindings = inferredBindings,
                            callerAssocBindings = currentTypeParamAssocBindings,
                        )
            }
        val ownerRecvBinding =
            if (targetArgSyn == null && ws.actualTp in ownerOnlyTypeParamNames) {
                ownerRecvBindings[ws.actualTp]
            } else {
                null
            }
        val retInferredBinding =
            if (targetArgSyn == null && ownerRecvBinding == null) {
                returnInferredBindings[ws.actualTp]
            } else {
                null
            }
        val liftedOwnerAssocBinding =
            if (targetArgSyn == null &&
                ownerRecvBinding == null &&
                retInferredBinding == null &&
                ws.actualTp !in calleeTypeParams &&
                ws.actualTp !in ownerOnlyTypeParamNames
            ) {
                (explicitTypeArgs.map { renderType(it, selfTypeName) } + inferredBindings.values.map { renderType(it, selfTypeName) })
                    .map { ty ->
                        val head = ty.headKotlinTypePath()
                        if (head == "Self") selfTypeName?.headKotlinTypePath().orEmpty() else head
                    }.filter { it.isNotEmpty() && it !in activeTypeParamNames && it !in calleeTypeParams }
                    .firstNotNullOfOrNull { ownerCand ->
                        resolveOwnerAssocTypeForLifting(ownerCand, ws.actualTp, selfTypeName)
                    }
            } else {
                null
            }
        val mappedRaw = (targetArgSyn?.let(::unwrapSynType) as? SynType.Path)?.takeIf { it.qself == null }?.path?.lastCleanIdent()
        val hasNeverShortCircuitWrapArg =
            ws.rawMethodName in setOf("from_output", "from_residual", "branch") &&
                rawCallArgs.any { argExpr ->
                    val callExpr = unwrapParenOrGroupExpr(argExpr) as? Expr.Call ?: return@any false
                    val segs = (unwrapParenOrGroupExpr(callExpr.func) as? Expr.Path)?.path?.cleanIdentStrings() ?: return@any false
                    segs.takeLast(2) in setOf(listOf("NeverShortCircuit", "wrap_mut_1"), listOf("NeverShortCircuit", "wrap_mut_2"))
                }
        val tryFoldArgReturnTarget: String? =
            if (!hasNeverShortCircuitWrapArg &&
                ws.rawMethodName in setOf("from_output", "from_residual", "branch") &&
                (
                    (calleeSig.ident.cleanIdent() in setOf("try_fold", "try_rfold", "spec_try_fold", "spec_try_rfold", "iter_try_fold", "iter_try_rfold") && rawCallArgs.size >= 2) ||
                        (calleeSig.ident.cleanIdent() == "try_for_each" && rawCallArgs.size >= 1)
                )
            ) {
                val closureIdx = if (calleeSig.ident.cleanIdent() == "try_for_each") 0 else 1
                val foldArgExpr = unwrapParenOrGroupExpr(rawCallArgs[closureIdx])
                val foldArgTy = inferExprRenderedType(rawCallArgs[closureIdx], selfTypeName)?.trim()
                if (foldArgTy != null && "->" in foldArgTy) {
                    foldArgTy
                        .substringAfterLast("->")
                        .trim()
                        .takeIf { it.isNotEmpty() }
                } else if (foldArgExpr is Expr.Closure) {
                    val bodyUnwrapped = unwrapParenOrGroupExpr(foldArgExpr.body)
                    val bodyCallPath = ((bodyUnwrapped as? Expr.Call)?.func?.let(::unwrapParenOrGroupExpr) as? Expr.Path)?.takeIf { it.qself == null }
                    val lastSeg =
                        bodyCallPath
                            ?.path
                            ?.segments
                            ?.toList()
                            ?.lastOrNull()
                    val lastIdent = lastSeg?.cleanIdent()
                    val bodyInferred = inferExprRenderedType(foldArgExpr.body, selfTypeName)?.trim()
                    when {
                        bodyInferred?.headKotlinTypePath() == "Result" -> bodyInferred
                        bodyInferred?.headKotlinTypePath() == "ControlFlow" -> bodyInferred
                        lastIdent in setOf("Ok", "Err") -> {
                            val typeArgs =
                                (lastSeg?.arguments as? PathArguments.AngleBracketed)
                                    ?.args
                                    ?.toList()
                                    .orEmpty()
                                    .filterIsInstance<GenericArgument.TypeArg>()
                                    .map { renderType(it.type, selfTypeName).trim() }
                            if (typeArgs.size == 2) "Result<${typeArgs[0]}, ${typeArgs[1]}>" else "Result"
                        }
                        exprMentionsControlFlowConstructor(foldArgExpr.body) -> "ControlFlow"
                        else -> null
                    }
                } else if (
                    foldArgExpr is Expr.Path &&
                    foldArgExpr.qself == null &&
                    foldArgExpr.path.cleanIdentStrings().takeLast(2) in
                    setOf(listOf("ControlFlow", "Break"), listOf("ControlFlow", "Continue"))
                ) {
                    "ControlFlow"
                } else {
                    null
                }
            } else {
                null
            }
        val fullTargetRendered =
            when {
                hasNeverShortCircuitWrapArg -> null
                tryFoldArgReturnTarget != null -> tryFoldArgReturnTarget
                mappedRaw == "Self" -> selfTypeName?.trim()
                targetArgSyn != null -> renderType(targetArgSyn, selfTypeName).trim()
                ownerRecvBinding != null -> ownerRecvBinding.trim()
                retInferredBinding != null -> retInferredBinding.trim()
                liftedOwnerAssocBinding != null -> liftedOwnerAssocBinding.trim()
                else -> null
            }
        val isNullableTarget = fullTargetRendered?.endsWith("?") == true
        val mappedKt =
            when {
                hasNeverShortCircuitWrapArg -> "NeverShortCircuit"
                tryFoldArgReturnTarget != null -> tryFoldArgReturnTarget.headKotlinTypePath()
                mappedRaw == "Self" -> selfTypeName?.headKotlinTypePath() ?: "Self"
                targetArgSyn != null -> renderType(targetArgSyn, selfTypeName).headKotlinTypePath()
                ownerRecvBinding != null -> ownerRecvBinding.headKotlinTypePath()
                retInferredBinding != null -> retInferredBinding.headKotlinTypePath()
                liftedOwnerAssocBinding != null -> liftedOwnerAssocBinding.headKotlinTypePath()
                else -> ws.actualTp
            }
        val resolvedExpr =
            currentTypeParamWitnessCalls[mappedKt to ws.rawMethodName]
                ?: (if (mappedRaw == "Self") currentTypeParamWitnessCalls["Self" to ws.rawMethodName] else null)
                ?: arrayTraitFunction(targetArgSyn, ws.rawMethodName, selfTypeName).takeIf { ws.paramName.endsWith("Fn") }
                ?: run {
                    if (mappedRaw == "Self" && (inTraitDefaultMethodBody || selfTypeName != null)) {
                        val selfPrefix = if (inTraitDefaultMethodBody) "this" else selfTypeName!!.headKotlinTypePath()
                        if (!ws.paramName.endsWith("Fn")) {
                            "$selfPrefix.${rustConstIdentToKotlin(ws.rawMethodName)}"
                        } else {
                            val ktMethod = rustMethodIdentToKotlin(ws.rawMethodName)
                            val arity = ws.kotlinFnType.substringBefore("->").count { it == ':' }
                            if (arity == 0) {
                                "{ $selfPrefix.$ktMethod() }"
                            } else {
                                val params = (0 until arity).map { "wArg$it" }
                                "{ ${params.joinToString(", ")} -> $selfPrefix.$ktMethod(${params.joinToString(", ")}) }"
                            }
                        }
                    } else if ((targetArgSyn != null || ownerRecvBinding != null || retInferredBinding != null || liftedOwnerAssocBinding != null || hasNeverShortCircuitWrapArg || tryFoldArgReturnTarget != null) &&
                        mappedKt.isNotEmpty() &&
                        mappedKt !in activeTypeParamNames
                    ) {
                        if (!ws.paramName.endsWith("Fn")) {
                            val constIdent = rustConstIdentToKotlin(ws.rawMethodName)
                            if (constIdent in ENCODE_ASSOC_CONST_NAMES) {
                                renderEncodeAssociatedConstExpr(targetArgSyn, mappedKt, constIdent, selfTypeName)
                            } else {
                                registerEncodeConstImport(mappedKt, constIdent)
                                "$mappedKt.$constIdent"
                            }
                        } else if (ws.rawMethodName == "try_from") {
                            val fnParamsStr =
                                ws.kotlinFnType
                                    .substringAfter('(')
                                    .substringBeforeLast(") ->")
                                    .trim()
                            val singleSrcTy = KotlinTokenWalker.splitTopLevelCommaList(fnParamsStr).singleOrNull()?.trim()
                            val expandedTarget = expandValueAlias(mappedKt) ?: mappedKt
                            if (singleSrcTy == mappedKt) {
                                val resName = sourceResultName()
                                "{ wArg0 -> $resName.Ok<$mappedKt, kotlin.Nothing>(wArg0) }"
                            } else if (!headerContext.rawAbiMode &&
                                expandedTarget.startsWith("RustArray<") &&
                                singleSrcTy?.asKotlinRenderedType()?.simpleName in setOf("SliceRef", "SliceMut", "RustArray")
                            ) {
                                val resName = sourceResultName()
                                val arraySyn = targetArgSyn?.let(::unwrapSynType)?.takeIf { it is SynType.Array } ?: aliasTarget(mappedKt)?.let(::unwrapSynType)
                                val lenExpr = (arraySyn as? SynType.Array)?.len
                                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
                                if (lenExpr != null) {
                                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.Usize")
                                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.toUsize")
                                    val errTy = bindOrQualifyResolvedCrossSymbol("$coreNs.array.TryFromSliceError")
                                    val lenKt = renderTypedNumericInitializer(lenExpr, NumericKind.USIZE, "", selfTypeName)
                                    "{ wArg0 -> if (wArg0.len == $lenKt) $resName.Ok<$mappedKt, $errTy>(RustArray.fromSliceCopy(wArg0)) else $resName.Err<$mappedKt, $errTy>($errTy(Unit)) }"
                                } else {
                                    "{ wArg0 -> $resName.Ok<$mappedKt, kotlin.Nothing>(RustArray.fromSliceCopy(wArg0)) }"
                                }
                            } else if (expandedTarget == "UByteArray" && singleSrcTy in setOf("List<UByte>", "MutableList<UByte>")) {
                                val resName = sourceResultName()
                                val arraySyn = targetArgSyn?.let(::unwrapSynType)?.takeIf { it is SynType.Array } ?: aliasTarget(mappedKt)?.let(::unwrapSynType)
                                val lenExpr = (arraySyn as? SynType.Array)?.len
                                if (lenExpr != null) {
                                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.Usize")
                                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.toUsize")
                                    val errTy = bindOrQualifyResolvedCrossSymbol("$coreNs.array.TryFromSliceError")
                                    val lenKt = renderTypedNumericInitializer(lenExpr, NumericKind.USIZE, "", selfTypeName)
                                    "{ wArg0 -> if (wArg0.size.toUsize() == $lenKt) $resName.Ok<$mappedKt, $errTy>(wArg0.toUByteArray()) else $resName.Err<$mappedKt, $errTy>($errTy(Unit)) }"
                                } else {
                                    "{ wArg0 -> $resName.Ok<$mappedKt, kotlin.Nothing>(wArg0.toUByteArray()) }"
                                }
                            } else {
                                if (resolveNumericKind(mappedKt) != null || mappedKt in KOTLIN_JVM_VALUE_TYPES) {
                                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.convert.num.tryFrom")
                                }
                                "{ wArg0 -> $mappedKt.tryFrom(wArg0) }"
                            }
                        } else if (mappedKt == "Result" && ws.rawMethodName in setOf("from_output", "from_residual")) {
                            val resPair = fullTargetRendered?.asKotlinRenderedType()?.pairArgsOf("Result")
                            val okTy = resPair?.first?.takeIf { it.isNotEmpty() && it != "*" && !hasOutOfScopeTypeNames(it) }
                            val errTy = resPair?.second?.takeIf { it.isNotEmpty() && it != "*" && !hasOutOfScopeTypeNames(it) }
                            val resName = sourceResultName()
                            when (ws.rawMethodName) {
                                "from_output" ->
                                    if (okTy != null && errTy != null) {
                                        "{ wArg0: $okTy -> $resName.fromOutput<$okTy, $errTy>(wArg0) }"
                                    } else {
                                        "{ wArg0 -> $resName.fromOutput(wArg0) }"
                                    }
                                else ->
                                    if (okTy != null && errTy != null) {
                                        "{ wArg0: $resName<Nothing, $errTy> -> $resName.fromResidual<$okTy, $errTy>(wArg0) }"
                                    } else {
                                        "{ wArg0 -> $resName.fromResidual(wArg0) }"
                                    }
                            }
                        } else if (isNullableTarget && ws.rawMethodName in setOf("from_output", "from_residual", "branch")) {
                            when (ws.rawMethodName) {
                                "from_output" -> "{ wArg0 -> wArg0 }"
                                "from_residual" -> "{ null }"
                                else -> {
                                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.controlflow.ControlFlow")
                                    "{ wArg0 -> if (wArg0 != null) ControlFlow.Continue(wArg0) else ControlFlow.Break(Unit) }"
                                }
                            }
                        } else {
                            val ktMethod = rustMethodIdentToKotlin(ws.rawMethodName)
                            val fnParamsStr =
                                ws.kotlinFnType
                                    .substringAfter('(')
                                    .substringBeforeLast(") ->")
                                    .trim()
                            val arity = if (fnParamsStr.isEmpty()) 0 else KotlinTokenWalker.splitTopLevelCommaList(fnParamsStr).size
                            if (ws.isInstanceMethod && arity >= 1) {
                                val boundTraitNames =
                                    (
                                        collectBoundsForNamedGenericParam(calleeSig.generics, ws.actualTp, selfTypeName) +
                                            ownerGenerics?.let { collectBoundsForNamedGenericParam(it, ws.actualTp, selfTypeName) }.orEmpty()
                                    ).filterIsInstance<TypeParamBound.Trait>()
                                        .mapNotNull { tb -> tb.path.lastKotlinTypeName() }
                                val traitPkg = boundTraitNames.firstNotNullOfOrNull(::resolveCrateSubpackageTargetPkg)
                                val hasNonNominalBoundTrait = boundTraitNames.any(::isNonNominalOnlyTrait)
                                val nullableKtMethod = "${ktMethod}Nullable"
                                val hasNullableExt =
                                    isNullableTarget &&
                                        (
                                            "$mappedKt.$nullableKtMethod" in headerContext.crateCompanionExtensionSubpackages ||
                                                "$mappedKt.$nullableKtMethod" in headerContext.crateInstanceMethodKeys ||
                                                resolveCrateSubpackageTargetPkg(nullableKtMethod) != null ||
                                                nullableKtMethod in inspector.declaredTopLevelFnRawNames.map(::rustFunctionIdentToKotlin)
                                        )
                                val effKtMethod = if (hasNullableExt) nullableKtMethod else ktMethod
                                registerCompanionExtensionImportIfNeeded("$mappedKt.$effKtMethod")
                                (resolveCrateSubpackageTargetPkg(effKtMethod) ?: traitPkg.takeIf { hasNonNominalBoundTrait })?.let { pkg ->
                                    registerCrateSubpackageSymbolImport(effKtMethod, pkg, qualifyOnCollision = false)
                                }
                                val isSynthesizedSamTarget = mappedKt in synthesizedSamDeclarations || targetArgSyn?.let(::unwrapSynType) is SynType.FnPtr
                                val params = (0 until arity).map { "wArg$it" }
                                val fwdArgs = params.drop(1).joinToString(", ")
                                if (isSynthesizedSamTarget) {
                                    (resolveCrateSubpackageTargetPkg(effKtMethod) ?: traitPkg)?.let { pkg ->
                                        registerCrateSubpackageSymbolImport(effKtMethod, pkg, qualifyOnCollision = false)
                                    }
                                    "{ ${params.joinToString(", ")} -> (${params[0]}::invoke).$effKtMethod($fwdArgs) }"
                                } else {
                                    "{ ${params.joinToString(", ")} -> wArg0.$effKtMethod($fwdArgs) }"
                                }
                            } else if (ws.rawMethodName == "default" && arity == 0 && mappedKt == "Unit") {
                                "{ Unit }"
                            } else if (targetArgSyn != null && (mappedKt == "Unit" || unwrapSynType(targetArgSyn) is SynType.Tuple)) {
                                val unwrappedTuple = unwrapSynType(targetArgSyn) as? SynType.Tuple
                                val tpBounds =
                                    (
                                        collectBoundsForNamedGenericParam(calleeSig.generics, ws.actualTp, selfTypeName) +
                                            ownerGenerics?.let { collectBoundsForNamedGenericParam(it, ws.actualTp, selfTypeName) }.orEmpty()
                                    ).filterIsInstance<TypeParamBound.Trait>().filter { it.maybe == null }
                                val matchingBoundPath =
                                    tpBounds
                                        .firstOrNull { tb ->
                                            val trKt = tb.path.lastKotlinTypeName() ?: return@firstOrNull false
                                            lookupDeclaredTraitAst(trKt, tb.path)?.items?.any { tItem ->
                                                tItem is TraitItem.Fn && tItem.sig.cleanFnName() == ws.rawMethodName
                                            } == true
                                        }?.path ?: tpBounds.singleOrNull()?.path
                                if (matchingBoundPath != null) {
                                    val tupleTemplateSyn =
                                        if (unwrappedTuple != null && unwrappedTuple.elems.size in 1..26) {
                                            val elems = SynTypeList()
                                            for (idx in 0 until unwrappedTuple.elems.size) {
                                                elems.push(
                                                    SynType.Path(null, Path.from(Ident.new(('A' + idx).toString(), Span.callSite()))),
                                                ) { Comma.default() }
                                            }
                                            SynType.Tuple(Paren(Span.callSite()), elems)
                                        } else {
                                            targetArgSyn
                                        }
                                    val concreteStandaloneFn = disambiguateReceiverlessTraitImplFnName(matchingBoundPath, ktMethod, targetArgSyn)
                                    val genericTupleFn = disambiguateReceiverlessTraitImplFnName(matchingBoundPath, ktMethod, tupleTemplateSyn)
                                    fun lookupStandalonePkg(fnName: String): String? =
                                        resolveCrateSubpackageTargetPkg(fnName)
                                            ?: headerContext.externalCrateSymbolPackages.values.firstNotNullOfOrNull { symMap ->
                                                symMap[fnName]?.firstOrNull()
                                            }
                                    val concretePkg = lookupStandalonePkg(concreteStandaloneFn)
                                    val genericPkg =
                                        if (concretePkg == null && genericTupleFn != concreteStandaloneFn) {
                                            lookupStandalonePkg(genericTupleFn)
                                        } else {
                                            null
                                        }
                                    val (standaloneFnName, foundPkg) =
                                        if (genericPkg != null) {
                                            genericTupleFn to genericPkg
                                        } else {
                                            concreteStandaloneFn to concretePkg
                                        }
                                    val targetPkg =
                                        foundPkg
                                            ?: matchingBoundPath.lastKotlinTypeName()?.let(::resolveCrateSubpackageTargetPkg)
                                    val callTarget =
                                        if (targetPkg != null) {
                                            registerCrateSubpackageSymbolImport(standaloneFnName, targetPkg, qualifyOnCollision = true)
                                        } else {
                                            registerCompanionExtensionImportIfNeeded(standaloneFnName)
                                            standaloneFnName
                                        }
                                    val explicitFnTypeArgs =
                                        when {
                                            genericPkg != null &&
                                                unwrappedTuple != null &&
                                                expectedReturnRenderedType != null &&
                                                expectedReturnRenderedType !in setOf("Any", "Any?", "*") -> {
                                                val elemTypes = unwrappedTuple.elems.toList().map { renderType(it, selfTypeName).trim() }
                                                val retClean = expectedReturnRenderedType.trim()
                                                "<${(elemTypes + retClean).joinToString(", ")}>"
                                            }
                                            ktMethod == "invoke" && expectedReturnRenderedType == "Unit" -> "<Unit>"
                                            else -> ""
                                        }
                                    if (arity == 0) {
                                        "{ $callTarget$explicitFnTypeArgs() }"
                                    } else {
                                        val params = (0 until arity).map { "wArg$it" }
                                        "{ ${params.joinToString(", ")} -> $callTarget$explicitFnTypeArgs(${params.joinToString(", ")}) }"
                                    }
                                } else {
                                    registerCompanionExtensionImportIfNeeded("$mappedKt.$ktMethod")
                                    if (arity == 0) {
                                        "{ $mappedKt.$ktMethod() }"
                                    } else {
                                        val params = (0 until arity).map { "wArg$it" }
                                        "{ ${params.joinToString(", ")} -> $mappedKt.$ktMethod(${params.joinToString(", ")}) }"
                                    }
                                }
                            } else if (ws.rawMethodName == "default" && arity == 0) {
                                val resolvedDefault =
                                    resolveDefaultTraitExpr(fullTargetRendered ?: mappedKt)
                                        ?.takeIf { !it.startsWith("null as ") }
                                if (resolvedDefault != null) {
                                    "{ $resolvedDefault }"
                                } else {
                                    registerCompanionExtensionImportIfNeeded("$mappedKt.$ktMethod")
                                    "{ $mappedKt.$ktMethod() }"
                                }
                            } else if (mappedKt == "NeverShortCircuit" && ws.rawMethodName in setOf("from_output", "from_residual") && arity == 1) {
                                val outTy =
                                    (expectedReturnRenderedType ?: currentEnclosingReturnRenderedType)
                                        ?.removeSuffix("?")
                                        ?.trim()
                                        ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "*") && !hasOutOfScopeTypeNames(it) }
                                if (outTy != null) {
                                    if (ws.rawMethodName == "from_output") {
                                        "{ wArg0: $outTy -> NeverShortCircuit.fromOutput(wArg0) }"
                                    } else {
                                        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                                        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ops.trytrait.NeverShortCircuitResidual")
                                        "{ wArg0: NeverShortCircuitResidual -> NeverShortCircuit.fromResidual<$outTy>(wArg0) }"
                                    }
                                } else {
                                    "{ wArg0 -> NeverShortCircuit.$ktMethod(wArg0) }"
                                }
                            } else if (mappedKt == "ControlFlow" && ws.rawMethodName in setOf("from_output", "from_residual") && arity == 1) {
                                val isTryForEach = calleeSig.ident.cleanIdent() == "try_for_each"
                                val isControlFlowBreakPathArg =
                                    isTryForEach &&
                                        rawCallArgs.firstOrNull()?.let(::unwrapParenOrGroupExpr).let { arg ->
                                            arg is Expr.Path &&
                                                arg.qself == null &&
                                                arg.path.cleanIdentStrings().takeLast(2) == listOf("ControlFlow", "Break")
                                        }
                                val fnArgCfPair =
                                    rawCallArgs
                                        .lastOrNull()
                                        ?.let { inferExprRenderedType(it, selfTypeName)?.trim() }
                                        ?.takeIf { "->" in it }
                                        ?.substringAfterLast("->")
                                        ?.trim()
                                        ?.asKotlinRenderedType()
                                        ?.pairArgsOf("ControlFlow")
                                fun isInScopeCfTypeArg(ty: String): Boolean {
                                    if (ty.isEmpty() || ty == "*" || hasOutOfScopeTypeNames(ty)) return false
                                    val idents = KotlinTokenWalker(ty).collectFilteredIdentifiers()
                                    return idents.all { id ->
                                        id in activeTypeParamNames ||
                                            id in inspector.declaredTypeNames ||
                                            id in importedSimpleNameToPkg ||
                                            id in setOf("Unit", "Boolean", "Char", "String", "Byte", "Short", "Int", "Long", "UByte", "UShort", "UInt", "ULong", "Float", "Double", "Any", "Nothing", "List", "MutableList", "Pair", "Triple", "ControlFlow", "Result")
                                    }
                                }
                                val cfBreak =
                                    fnArgCfPair?.first?.takeIf(::isInScopeCfTypeArg)
                                        ?: if (isTryForEach && !isControlFlowBreakPathArg) {
                                            "Unit"
                                        } else {
                                            (expectedReturnRenderedType ?: currentEnclosingReturnRenderedType)
                                                ?.removeSuffix("?")
                                                ?.trim()
                                                ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "*", "Unit") && !hasOutOfScopeTypeNames(it) }
                                                ?: if (isTryForEach) "Unit" else null
                                        }
                                val cfCont =
                                    fnArgCfPair?.second?.takeIf(::isInScopeCfTypeArg)
                                        ?: if (isTryForEach) {
                                            "Unit"
                                        } else {
                                            rawCallArgs
                                                .firstOrNull()
                                                ?.let { inferExprRenderedType(it, selfTypeName)?.removeSuffix("?")?.trim() }
                                                ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "*") }
                                        }
                                if (cfBreak != null && cfCont != null) {
                                    if (ws.rawMethodName == "from_output") {
                                        "{ wArg0: $cfCont -> ControlFlow.fromOutput<$cfBreak, $cfCont>(wArg0) }"
                                    } else {
                                        "{ wArg0: ControlFlow<$cfBreak, Nothing> -> ControlFlow.fromResidual<$cfBreak, $cfCont>(wArg0) }"
                                    }
                                } else {
                                    "{ wArg0 -> ControlFlow.$ktMethod(wArg0) }"
                                }
                            } else {
                                registerCompanionExtensionImportIfNeeded("$mappedKt.$ktMethod")
                                if (arity == 0) {
                                    "{ $mappedKt.$ktMethod() }"
                                } else {
                                    val params = (0 until arity).map { "wArg$it" }
                                    "{ ${params.joinToString(", ")} -> $mappedKt.$ktMethod(${params.joinToString(", ")}) }"
                                }
                            }
                        }
                    } else {
                        null
                    }
                }
        val calleeHasConstParams =
            calleeSig.generics.params
                .toList()
                .any { it is GenericParam.ConstParam } ||
                ownerGenerics
                    ?.params
                    ?.toList()
                    .orEmpty()
                    .any { it is GenericParam.ConstParam }
        if (resolvedExpr != null && resolvedExpr !in renderedExistingArgs) {
            val emittedArg = if (calleeHasConstParams) "${ws.paramName} = $resolvedExpr" else resolvedExpr
            if (emittedArg !in result) {
                result += emittedArg
            }
        }
    }
    return result
}

internal fun KotlinJ2KEmitter.collectTypeParamWitnessSpecs(
    sig: Signature,
    combinedParams: List<GenericParam>,
    ownerWhere: WhereClause?,
    implWhere: WhereClause?,
    fnWhere: WhereClause?,
    block: Block?,
    selfTypeName: String?,
    suppressedBoundsOut: MutableMap<String, MutableSet<String>>,
    extraOrderedTypeParams: List<String> = emptyList(),
): List<TypeParamWitnessSpec> {
    if (block == null) return emptyList()
    val whereAssocNames =
        collectCombinedWherePredicates(ownerWhere, implWhere, fnWhere)
            .filterIsInstance<WherePredicate.TypePredicate>()
            .mapNotNull { sourceAssociatedProjectionName(it.boundedTy) }
    val orderedTypeParams =
        (
            combinedParams.mapNotNull(GenericParam::asKotlinTypeParamName) +
                extraOrderedTypeParams +
                whereAssocNames
        ).filter { it !in substitutedTypeParamTypes }
            .distinct()
    if (orderedTypeParams.isEmpty()) return emptyList()
    return TypeParamWitnessAnalyzer(
        emitter = this,
        sig = sig,
        combinedParams = combinedParams,
        ownerWhere = ownerWhere,
        implWhere = implWhere,
        fnWhere = fnWhere,
        block = block,
        selfTypeName = selfTypeName,
        orderedTypeParams = orderedTypeParams,
        suppressedBoundsOut = suppressedBoundsOut,
    ).analyze()
}

internal fun KotlinJ2KEmitter.describeSynTypeForDisambiguation(ty: SynType?): String {
    if (ty == null) return ""
    return when (val u = unwrapSynType(ty)) {
        is SynType.Reference -> describeSynTypeForDisambiguation(u.elem)
        is SynType.Ptr -> {
            val mutPrefix = if (u.mutability is PointerMutability.Mut) "MutPtr" else "ConstPtr"
            "$mutPrefix${describeSynTypeForDisambiguation(u.elem)}"
        }
        is SynType.Array -> {
            val elemDesc = describeSynTypeForDisambiguation(u.elem)
            val lenDesc = renderExpr(u.len, "", null).filter { it.isLetterOrDigit() }
            "${elemDesc}Array$lenDesc"
        }
        is SynType.Slice -> "${describeSynTypeForDisambiguation(u.elem)}Slice"
        is SynType.Tuple -> u.elems.toList().joinToString("") { describeSynTypeForDisambiguation(it) }
        is SynType.Path -> {
            val lastSeg = u.path.segments.last() ?: return ""
            val base = rustTypeIdentToKotlin(lastSeg.ident.toString())
            val angleList = (lastSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList()
            val argsDesc =
                angleList
                    ?.mapNotNull { (it as? GenericArgument.TypeArg)?.type?.let(this::describeSynTypeForDisambiguation) }
                    ?.joinToString("")
                    .orEmpty()
            "$base$argsDesc"
        }
        is SynType.FnPtr -> {
            val insDesc =
                u.inputs
                    .toList()
                    .joinToString("") { describeSynTypeForDisambiguation(it.ty) }
            val outDesc =
                extractReturnSynType(u.output)
                    ?.let(this::describeSynTypeForDisambiguation)
                    .orEmpty()
            "Fn$insDesc$outDesc"
        }
        else -> renderType(u, null).filter { it.isLetterOrDigit() }
    }
}

internal fun KotlinJ2KEmitter.disambiguateTraitArgCollisionFnName(fnName: String, traitPath: Path): String {
    val lastSeg = traitPath.segments.last() ?: return fnName
    val angleList = (lastSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList()
    val typeArgs = angleList?.mapNotNull { (it as? GenericArgument.TypeArg)?.type }.orEmpty()
    if (typeArgs.isNotEmpty()) {
        val suffix = typeArgs.joinToString("") { describeSynTypeForDisambiguation(it) }
        if (suffix.isNotEmpty()) return "$fnName$suffix"
    }
    val traitKt = rustTypeIdentToKotlin(lastSeg.ident.toString())
    return if (traitKt.isNotEmpty() && !traitKt.equals(fnName, ignoreCase = true)) "$fnName$traitKt" else fnName
}

internal fun KotlinJ2KEmitter.disambiguateReceiverlessTraitImplFnName(
    traitPath: Path,
    fnName: String,
    selfSynType: SynType?,
): String {
    val traitName = traitPath.lastKotlinTypeName().orEmpty()
    val selfSuffix = describeSynTypeForDisambiguation(selfSynType)
    val prefix =
        when {
            traitName.isEmpty() || traitName.equals(fnName, ignoreCase = true) -> fnName
            else -> "${traitName.replaceFirstChar { it.lowercase() }}${fnName.replaceFirstChar { it.uppercase() }}"
        }
    return if (selfSuffix.isEmpty()) prefix else "$prefix$selfSuffix"
}

internal fun KotlinJ2KEmitter.disambiguateReceiverTraitImplFnName(
    traitPath: Path,
    fnName: String,
    selfSynType: SynType?,
    selfTypeName: String? = null,
): String {
    val lastSeg = traitPath.segments.last()
    val angleList = (lastSeg?.arguments as? PathArguments.AngleBracketed)?.args?.toList()
    val traitArgSuffix =
        angleList
            ?.mapNotNull { (it as? GenericArgument.TypeArg)?.type?.let(this::describeSynTypeForDisambiguation) }
            ?.joinToString("")
            .orEmpty()
    val unwrappedSelf = selfSynType?.let(::unwrapSynType)
    val selfArrSuffix =
        when {
            unwrappedSelf is SynType.Array -> "From${describeSynTypeForDisambiguation(unwrappedSelf)}"
            traitArgSuffix.isEmpty() &&
                (unwrappedSelf is SynType.Ptr || unwrappedSelf is SynType.Tuple || unwrappedSelf is SynType.Slice) ->
                "From${describeSynTypeForDisambiguation(unwrappedSelf)}"
            traitArgSuffix.isEmpty() && selfTypeName?.trim()?.endsWith("?") == true -> "Nullable"
            traitArgSuffix.isEmpty() && unwrappedSelf is SynType.FnPtr -> {
                val retDesc =
                    extractReturnSynType(unwrappedSelf.output)
                        ?.let(this::describeSynTypeForDisambiguation)
                        .orEmpty()
                retDesc.ifEmpty {
                    unwrappedSelf.inputs
                        .toList()
                        .firstOrNull()
                        ?.ty
                        ?.let(this::describeSynTypeForDisambiguation)
                        .orEmpty()
                }
            }
            else -> ""
        }
    return "$fnName$traitArgSuffix$selfArrSuffix"
}

internal fun blockCallsSelfSameNameMethodOrUfcs(
    block: Block,
    rawMethodName: String,
): Boolean {
    val cleanTarget = rawMethodName.removePrefix("r#")
    val visitor =
        object : ScopedPredicateAstVisitor() {
            override fun visitExprMethodCall(e: Expr.MethodCall) {
                if (e.method.cleanIdent() == cleanTarget) {
                    val recv = unwrapExprParens(e.receiver)
                    if (recv is Expr.Path && recv.qself == null && recv.path.isIdent("self")) {
                        markMatched()
                        return
                    }
                }
                super.visitExprMethodCall(e)
            }

            override fun visitExprCall(e: Expr.Call) {
                val fnPath = (unwrapExprParens(e.func) as? Expr.Path)?.path
                val fnSegs = fnPath?.segments?.toList().orEmpty()
                if (fnSegs.size >= 2 && fnSegs.last().cleanIdent() == cleanTarget) {
                    val firstArg =
                        e.args
                            .toList()
                            .firstOrNull()
                            ?.let(::unwrapExprParens)
                    if (firstArg is Expr.Path && firstArg.qself == null && firstArg.path.isIdent("self")) {
                        markMatched()
                        return
                    }
                }
                super.visitExprCall(e)
            }
        }
    visitor.visitBlock(block)
    return visitor.matched
}

private fun KotlinJ2KEmitter.blockCallsSameAritySelfMethod(
    block: Block,
    rawMethodName: String,
    expectedArgCount: Int,
): Boolean {
    val cleanTarget = rawMethodName.removePrefix("r#")
    val visitor =
        object : ScopedPredicateAstVisitor() {
            override fun visitExprMethodCall(e: Expr.MethodCall) {
                if (e.method.toString().removePrefix("r#") == cleanTarget) {
                    val recv = unwrapParenOrGroupExpr(e.receiver)
                    val nonUnitCount = e.args.toList().count { !(it is Expr.Tuple && it.elems.isEmpty()) }
                    if (recv is Expr.Path && recv.qself == null && recv.path.isIdent("self") && nonUnitCount == expectedArgCount) {
                        markMatched()
                        return
                    }
                }
                super.visitExprMethodCall(e)
            }
        }
    visitor.visitBlock(block)
    return visitor.matched
}

internal data class RenderedFunctionSignature(
    val header: String,
    val effectiveFnName: String,
    val paramForwardArgs: List<String>,
    val typeParamNames: List<String>,
    val renderedReturnType: String,
)

private fun KotlinJ2KEmitter.findAttachedTraitMethodParamNames(
    traitPath: Path,
    rawFnName: String,
    typedParamCount: Int,
): List<String>? {
    val startKt = traitPath.lastCleanIdent()?.let(::rustTypeIdentToKotlin) ?: return null
    val startDecl = lookupDeclaredTraitAst(startKt, traitPath)
    if (startDecl == null) {
        return when {
            typedParamCount == 1 && (startKt in CORE_OPS_BINARY_TRAITS || startKt in CORE_OPS_ASSIGN_TRAITS) -> listOf("rhs")
            typedParamCount == 1 && startKt in setOf("Index", "IndexMut") -> listOf("index")
            else -> null
        }
    }
    val queue = ArrayDeque<Item.Trait>()
    val visited = hashSetOf<String>()
    queue.addLast(startDecl)
    while (queue.isNotEmpty()) {
        val decl = queue.removeFirst()
        val declKt = rustTypeIdentToKotlin(decl.ident.toString().removePrefix("r#"))
        if (!visited.add(declKt)) continue
        for (item in decl.items) {
            if (item !is TraitItem.Fn || traitItemHasDocOnlyCfg(item)) continue
            if (item.sig.cleanFnName() != rawFnName) continue
            val tTyped =
                item.sig.inputs
                    .toList()
                    .filterIsInstance<FnArg.Typed>()
            if (tTyped.size != typedParamCount) continue
            return tTyped.mapIndexed { idx, tArg ->
                val tRaw = extractRawParamIdent(tArg.patType.pat)
                if (tRaw != null && tRaw != "_") {
                    rustValueIdentToKotlin(tRaw).let {
                        if ((headerContext.rawAbiMode || headerContext.finalClasses) && it == "errno") "errnum" else it
                    }
                } else {
                    extractParamName(tArg.patType.pat, idx)
                }
            }
        }
        for (bound in decl.supertraits) {
            val supPath = (bound as? TypeParamBound.Trait)?.path ?: continue
            val supKt = supPath.lastKotlinTypeName() ?: continue
            lookupDeclaredTraitAst(supKt, supPath)?.let(queue::addLast)
        }
    }
    return null
}

internal fun KotlinJ2KEmitter.renderFunctionSignature(
    sig: Signature,
    visPrefix: String,
    openPrefix: String,
    selfTypeName: String?,
    ownerGenerics: Generics?,
    implGenerics: Generics? = null,
    scopeSignatures: MutableMap<String, Int>,
    isInterfaceMethod: Boolean,
    asTopLevelExtension: Boolean = false,
    isCompanionMember: Boolean = false,
    fnBlock: Block? = null,
): String? =
    renderFunctionSignatureParts(
        sig = sig,
        visPrefix = visPrefix,
        openPrefix = openPrefix,
        selfTypeName = selfTypeName,
        ownerGenerics = ownerGenerics,
        implGenerics = implGenerics,
        scopeSignatures = scopeSignatures,
        isInterfaceMethod = isInterfaceMethod,
        asTopLevelExtension = asTopLevelExtension,
        isCompanionMember = isCompanionMember,
        fnBlock = fnBlock,
    )?.header

private fun KotlinJ2KEmitter.collectNominalBoundLiftedAssocNames(
    combinedParams: List<GenericParam>,
    ownerWhere: WhereClause?,
    implWhere: WhereClause?,
    fnWhere: WhereClause?,
    excludedTpNames: Set<String> = emptySet(),
    suppressedBoundsByTp: Map<String, Set<String>> = emptyMap(),
): Set<String> =
    buildSet {
        fun addFromBounds(
            ownerTpKt: String?,
            bounds: List<TypeParamBound>,
        ) {
            if (ownerTpKt != null && ownerTpKt in excludedTpNames) return
            val suppressedForOwner = ownerTpKt?.let(suppressedBoundsByTp::get).orEmpty()
            for (b in bounds) {
                if (b is TypeParamBound.Trait && b.maybe == null) {
                    val trKt = b.path.lastKotlinTypeName() ?: continue
                    if (trKt !in headerContext.crateNonNominalOnlyTraits && trKt !in suppressedForOwner) {
                        for (assoc in lookupTraitDefaultlessAssocTypes(trKt, b.path)) {
                            add(ownerTpKt?.let { currentAssocParamNameByOwner[it to assoc] } ?: assoc)
                        }
                    }
                    val constraintAngle =
                        b.path.segments
                            .last()
                            ?.arguments as? PathArguments.AngleBracketed
                    if (constraintAngle != null) {
                        for (ga in constraintAngle.args.toList()) {
                            if (ga is GenericArgument.ConstraintArg) {
                                addFromBounds(null, ga.constraint.bounds.toList())
                            }
                        }
                    }
                }
            }
        }
        for (gp in combinedParams) {
            if (gp is GenericParam.TypeParam) {
                val tpKt = rustTypeIdentToKotlin(gp.ident.cleanIdent())
                addFromBounds(tpKt, gp.bounds.toList())
            }
        }
        for (pred in collectCombinedWherePredicates(ownerWhere, implWhere, fnWhere)) {
            if (pred is WherePredicate.TypePredicate) {
                val tpKt = renderType(pred.boundedTy, null).headKotlinTypePath().takeIf { it.isNotEmpty() }
                addFromBounds(tpKt, pred.bounds.toList())
            }
        }
    }

internal fun KotlinJ2KEmitter.desugarSelfParamImplTraitArgs(
    sig: Signature,
    existingParamNames: Set<String> = emptySet(),
): Pair<Signature, List<String>> {
    val usedNames =
        (
            existingParamNames +
                sig.generics.params
                    .toList()
                    .filterIsInstance<GenericParam.TypeParam>()
                    .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
        ).toMutableSet()
    val addedParams = mutableListOf<GenericParam.TypeParam>()
    val addedNames = mutableListOf<String>()
    var changed = false
    val newInputs = FnArgList()
    for (arg in sig.inputs.toList()) {
        if (arg !is FnArg.Typed) {
            newInputs.push(arg) { Comma.default() }
            continue
        }
        var unwrapped = unwrapSynType(arg.patType.ty)
        while (unwrapped is SynType.Reference) unwrapped = unwrapSynType(unwrapped.elem)
        val implTrait = unwrapped as? SynType.ImplTrait
        val firstTraitBound =
            implTrait
                ?.bounds
                ?.toList()
                ?.firstOrNull { it is TypeParamBound.Trait && it.maybe == null } as? TypeParamBound.Trait
        val traitKt = firstTraitBound?.path?.lastKotlinTypeName()
        val isFnLike = traitKt in setOf("Fn", "FnMut", "FnOnce")
        if (implTrait != null && traitKt != null && !isFnLike && isSelfParameterizedTraitName(traitKt)) {
            var candidate = "ImplI"
            var suffix = 1
            while (candidate in usedNames) {
                candidate = "ImplI$suffix"
                suffix += 1
            }
            usedNames += candidate
            addedNames += candidate
            addedParams +=
                GenericParam.TypeParam(
                    attrs = mutableListOf(),
                    ident = Ident.new(candidate, Span.callSite()),
                    colonToken = Colon.default(),
                    bounds = implTrait.bounds,
                    default = null,
                )
            val replacedTy = SynType.Path(qself = null, path = Path.from(Ident.new(candidate, Span.callSite())))
            newInputs.push(arg.copy(patType = arg.patType.copy(ty = replacedTy))) { Comma.default() }
            changed = true
        } else {
            newInputs.push(arg) { Comma.default() }
        }
    }
    if (!changed) return sig to emptyList()
    val newGenParams = GenericParamList()
    for (gp in sig.generics.params.toList()) {
        newGenParams.push(gp) { Comma.default() }
    }
    for (ap in addedParams) {
        newGenParams.push(ap) { Comma.default() }
    }
    val newSig = sig.copy(generics = sig.generics.copy(params = newGenParams), inputs = newInputs)
    return newSig to addedNames
}

internal fun KotlinJ2KEmitter.renderFunctionSignatureParts(
    sig: Signature,
    visPrefix: String,
    openPrefix: String,
    selfTypeName: String?,
    ownerGenerics: Generics?,
    implGenerics: Generics? = null,
    scopeSignatures: MutableMap<String, Int>,
    isInterfaceMethod: Boolean,
    asTopLevelExtension: Boolean = false,
    isCompanionMember: Boolean = false,
    fnBlock: Block? = null,
    precomputedWitnessSpecs: List<TypeParamWitnessSpec>? = null,
    extensionReceiverType: String? = null,
): RenderedFunctionSignature? {
    val ownerParamsList = ownerGenerics?.params?.toList().orEmpty()
    val ownerTypeParams = ownerParamsList.mapNotNull(GenericParam::asKotlinTypeParamName).toSet()
    val (effectiveSig, apitAddedTypeParams) = desugarSelfParamImplTraitArgs(sig, activeTypeParamNames + ownerTypeParams)
    if (apitAddedTypeParams.isNotEmpty()) {
        activeTypeParamNames = activeTypeParamNames + apitAddedTypeParams
    }
    return renderDesugaredFunctionSignatureParts(
        sig = effectiveSig,
        ownerParamsList = ownerParamsList,
        ownerTypeParams = ownerTypeParams,
        visPrefix = visPrefix,
        openPrefix = openPrefix,
        selfTypeName = selfTypeName,
        ownerGenerics = ownerGenerics,
        implGenerics = implGenerics,
        scopeSignatures = scopeSignatures,
        isInterfaceMethod = isInterfaceMethod,
        asTopLevelExtension = asTopLevelExtension,
        isCompanionMember = isCompanionMember,
        fnBlock = fnBlock,
        precomputedWitnessSpecs = precomputedWitnessSpecs,
        extensionReceiverType = extensionReceiverType,
    )
}

private fun KotlinJ2KEmitter.renderDesugaredFunctionSignatureParts(
    sig: Signature,
    ownerParamsList: List<GenericParam>,
    ownerTypeParams: Set<String>,
    visPrefix: String,
    openPrefix: String,
    selfTypeName: String?,
    ownerGenerics: Generics?,
    implGenerics: Generics? = null,
    scopeSignatures: MutableMap<String, Int>,
    isInterfaceMethod: Boolean,
    asTopLevelExtension: Boolean = false,
    isCompanionMember: Boolean = false,
    fnBlock: Block? = null,
    precomputedWitnessSpecs: List<TypeParamWitnessSpec>? = null,
    extensionReceiverType: String? = null,
): RenderedFunctionSignature? {
    val rawFnName = sig.ident.toString()
    val explicitlyConvertsToOwnedString =
        sig.cleanFnName() == "to_string" && sig.hasSelfReceiver() &&
            isRustOwnedStringType(extractReturnSynType(sig.output))
    val fnName = if (explicitlyConvertsToOwnedString) RUST_TO_STRING_METHOD else rustFunctionIdentToKotlin(rawFnName)

    val isPhantomRawPtrOwner =
        !headerContext.rawAbiMode &&
            selfTypeName?.simpleKotlinTypeName() in setOf("NonNull", "Unique", "AtomicPtr")
    val includeOwner = asTopLevelExtension || isCompanionMember || selfTypeName == null || isPhantomRawPtrOwner
    val effectiveImplGenerics =
        if (!headerContext.rawAbiMode &&
            selfTypeName?.simpleKotlinTypeName() == "Pin" &&
            sig.cleanFnName() in setOf("new_unchecked", "into_inner_unchecked")
        ) {
            null
        } else {
            implGenerics
        }
    val combinedParams =
        mergeGenericParamsWithImplBounds(
            base = mergeGenericParams(ownerGenerics, sig.generics, includeOwnerParams = includeOwner),
            implGenerics = if (includeOwner && effectiveImplGenerics != null && effectiveImplGenerics !== ownerGenerics) effectiveImplGenerics else null,
        )
    val allParamsForWitness =
        mergeGenericParamsWithImplBounds(
            base = mergeGenericParams(ownerGenerics, sig.generics, includeOwnerParams = true),
            implGenerics = if (implGenerics != null && implGenerics !== ownerGenerics) implGenerics else null,
        )
    val ownerSelfTypeArgs =
        if (!includeOwner) {
            selfTypeName
                .asKotlinRenderedType()
                ?.typeArgs
                ?.mapNotNullTo(linkedSetOf()) { arg ->
                    arg.trim().takeIf { a -> a.isNotEmpty() && a.all { c -> c.isLetterOrDigit() || c == '_' } }
                }.orEmpty()
        } else {
            emptySet()
        }
    val prevOwnerTraitAssocs = if (!includeOwner) currentTraitAssocParamNames else emptySet()
    val excludedParams = (if (!includeOwner) (ownerTypeParams + ownerSelfTypeArgs + prevOwnerTraitAssocs) else emptySet()) + substitutedTypeParamTypes.keys
    val liftedAssocSpec =
        liftDisambiguatedAssocTypesFromBounds(
            combinedParams = combinedParams,
            ownerWhere = if (includeOwner) ownerGenerics?.whereClause else null,
            fnWhere = sig.generics.whereClause,
            implWhere = if (includeOwner && implGenerics !== ownerGenerics) implGenerics?.whereClause else null,
            ownerTypeSimpleName = selfTypeName?.simpleKotlinTypeName(),
        )
    val liftedAssocs = liftedAssocSpec.orderedNames.filter { it !in ownerSelfTypeArgs && it !in prevOwnerTraitAssocs }
    if (liftedAssocs.isNotEmpty()) {
        activeTypeParamNames = activeTypeParamNames + liftedAssocs
        currentTraitAssocParamNames = currentTraitAssocParamNames + liftedAssocs
    }
    if (liftedAssocSpec.byOwnerAndAssoc.isNotEmpty()) {
        currentAssocParamNameByOwner = currentAssocParamNameByOwner + liftedAssocSpec.byOwnerAndAssoc
    }
    val suppressedWitnessBounds = linkedMapOf<String, MutableSet<String>>()
    val rawWitnessSpecs =
        precomputedWitnessSpecs
            ?: collectTypeParamWitnessSpecs(
                sig = sig,
                combinedParams = allParamsForWitness,
                ownerWhere = ownerGenerics?.whereClause,
                implWhere = if (implGenerics !== ownerGenerics) implGenerics?.whereClause else null,
                fnWhere = sig.generics.whereClause,
                block = fnBlock,
                selfTypeName = selfTypeName,
                suppressedBoundsOut = suppressedWitnessBounds,
                extraOrderedTypeParams = (liftedAssocs + currentTraitAssocParamNames).distinct(),
            )
    val isAttachedSupertraitOverrideForWitness =
        !asTopLevelExtension &&
            !isCompanionMember &&
            !isInterfaceMethod &&
            !selfTypeName.isNullOrBlank() &&
            currentAttachedImplTraitPath?.lastCleanIdent()?.let(::rustTypeIdentToKotlin)?.let { tr ->
                tr in currentAttachedStructSuperTraitBaseNames
            } == true
    val witnessSpecs =
        if (isAttachedSupertraitOverrideForWitness) {
            rawWitnessSpecs.filterNot { it.rawMethodName == "clone" }
        } else {
            rawWitnessSpecs
        }
    if (suppressedWitnessBounds.isNotEmpty()) currentWitnessedTraitBounds = suppressedWitnessBounds
    if (witnessSpecs.isNotEmpty()) {
        currentTypeParamWitnessCalls =
            buildMap {
                for (ws in witnessSpecs) {
                    put(ws.keyTp to ws.rawMethodName, ws.paramName)
                    put(ws.actualTp to ws.rawMethodName, ws.paramName)
                    if (selfTypeName != null && ws.actualTp == selfTypeName) {
                        put("Self" to ws.rawMethodName, ws.paramName)
                    }
                }
            }
    }
    val activeWhereClauses =
        buildList {
            if (includeOwner) {
                ownerGenerics?.whereClause?.let(::add)
                if (implGenerics !== ownerGenerics) implGenerics?.whereClause?.let(::add)
            }
            sig.generics.whereClause?.let(::add)
        }
    val initialLiftedAssocs = liftedAssocs

    val intoIterBoundedTypeParams = linkedSetOf<String>()

    val hasNominalIntoIteratorTrait =
        "IntoIterator" in inspector.declaredTypeNames || hasCrateDeclaredTrait("IntoIterator")

    fun hasIntoIterTraitBound(bounds: List<TypeParamBound>): Boolean =
        !hasNominalIntoIteratorTrait &&
            bounds.any { (it as? TypeParamBound.Trait)?.path?.lastIdentText() == "IntoIterator" }
    for (gp in combinedParams) {
        if (gp is GenericParam.TypeParam && hasIntoIterTraitBound(gp.bounds.toList())) {
            intoIterBoundedTypeParams += rustTypeIdentToKotlin(gp.ident.toString())
        }
    }
    for (pred in collectCombinedWherePredicates(ownerGenerics?.whereClause, implGenerics?.whereClause, sig.generics.whereClause)) {
        if (pred is WherePredicate.TypePredicate && hasIntoIterTraitBound(pred.bounds.toList())) {
            intoIterBoundedTypeParams += renderType(pred.boundedTy, selfTypeName)
        }
    }

    val isExternCallForwarding = isSingleCallExternForwardingWrapper(sig, fnBlock)
    val params = mutableListOf<String>()
    val paramTypeSignatureKeys = mutableListOf<String>()
    val typedValueParams = mutableListOf<Triple<String, String, SynType>>()
    val inputs = sig.inputs.toList()
    val hasReceiverInput = inputs.any { it is FnArg.Receiver }
    val attachedTraitBaseForParams = currentAttachedImplTraitPath?.lastCleanIdent()?.let(::rustTypeIdentToKotlin)
    val attachedTraitOverrideParamNames: List<String>? =
        if (!asTopLevelExtension &&
            !isCompanionMember &&
            !isInterfaceMethod &&
            !selfTypeName.isNullOrBlank() &&
            attachedTraitBaseForParams != null &&
            (hasReceiverInput || currentAttachedImplIsObjectOwner || openPrefix.contains("override")) &&
            (
                openPrefix.contains("override") ||
                    fnName in currentStructOverrideMethodNames ||
                    attachedTraitBaseForParams in currentAttachedStructSuperTraitBaseNames
            )
        ) {
            findAttachedTraitMethodParamNames(
                traitPath = currentAttachedImplTraitPath!!,
                rawFnName = rawFnName.removePrefix("r#"),
                typedParamCount = inputs.count { it is FnArg.Typed },
            )
        } else {
            null
        }
    val effectiveSelfTypeNameForSig =
        if (selfTypeName != null && substitutedTypeParamTypes.isNotEmpty()) {
            KotlinTokenWalker(selfTypeName).tokens.joinToString("") { tok ->
                if (tok is KotlinLexToken.Ident) {
                    substitutedTypeParamTypes[tok.rawText] ?: tok.rawText
                } else {
                    tok.rawText
                }
            }
        } else {
            selfTypeName
        }
    val pTypeHelperSelf = effectiveSelfTypeNameForSig
    var hasReceiver = false
    var paramIdx = 0
    for (arg in inputs) {
        when (arg) {
            is FnArg.Receiver -> {
                hasReceiver = true
                if (selfTypeName != null) currentTypedLocals = currentTypedLocals + ("this" to selfTypeName)
            }
            is FnArg.Typed -> {
                val rawParam = extractRawParamIdent(arg.patType.pat)
                val preferredOverrideName =
                    attachedTraitOverrideParamNames
                        ?.getOrNull(paramIdx)
                        ?.takeIf { candidate -> params.none { it.substringBefore(':').trim() == candidate } }
                val pName =
                    when {
                        preferredOverrideName != null && fnBlock == null -> preferredOverrideName
                        preferredOverrideName != null && rawParam != null && rawParam != "_" ->
                            bindScopedValueIdent(rawParam, arg.patType.pat.span(), isMutablePattern(arg.patType.pat), preferredOverrideName)
                        preferredOverrideName != null -> preferredOverrideName
                        rawParam != null && rawParam != "_" -> {
                            val baseParamKt =
                                rustValueIdentToKotlin(rawParam).let {
                                    if ((headerContext.rawAbiMode || headerContext.finalClasses) && it == "errno") "errnum" else it
                                }
                            bindScopedValueIdent(rawParam, arg.patType.pat.span(), isMutablePattern(arg.patType.pat), baseParamKt)
                        }
                        else -> extractParamName(arg.patType.pat, paramIdx)
                    }
                val prevHint = currentSamNameHint
                val prevExternAbi = inExternAbiSignature
                val prevExternParam = inExternParamType
                val forwardedToCFnPtr =
                    !headerContext.rawAbiMode &&
                        rawParam != null &&
                        fnBlock != null &&
                        ffiCollector.foreignFunctionPointerNullability(arg.patType.ty) != null &&
                        (isExternCallForwarding || isParamForwardedToForeignFnPtr(fnBlock, rawParam))
                currentSamNameHint = "${fnName.replaceFirstChar { it.uppercase() }}${pName.replaceFirstChar { it.uppercase() }}Callback"
                if (isExternCallForwarding) {
                    inExternAbiSignature = true
                    inExternParamType = true
                }
                val pType =
                    try {
                        if (forwardedToCFnPtr) {
                            foreignFunctionPointerType(arg.patType.ty) ?: renderType(arg.patType.ty, pTypeHelperSelf)
                        } else {
                            renderType(arg.patType.ty, pTypeHelperSelf)
                        }
                    } finally {
                        currentSamNameHint = prevHint
                        inExternAbiSignature = prevExternAbi
                        inExternParamType = prevExternParam
                    }
                params += "$pName: $pType"
                typedValueParams += Triple(pName, pType, arg.patType.ty)
                currentTypedLocals = currentTypedLocals + (pName to pType)
                if (unwrapSynType(arg.patType.ty) is SynType.Reference) {
                    currentRefTypedLocals = currentRefTypedLocals + pName
                }
                currentSourceParameterTypes = currentSourceParameterTypes + (pName to arg.patType.ty)
                var rawArgType = unwrapSynType(arg.patType.ty)
                while (rawArgType is SynType.Reference) rawArgType = unwrapSynType(rawArgType.elem)
                val rawArgPath = rawArgType as? SynType.Path
                if (rawArgPath != null && rawArgPath.qself == null && rawArgPath.path.segments.size == 1) {
                    if (rawArgPath.path.firstKotlinTypeName() in currentIntoSubstitutedTypeParams) {
                        currentIntoSubstitutedParams = currentIntoSubstitutedParams + pName
                    }
                } else if (rawArgType is SynType.ImplTrait && extractImplIntoTargetSynType(rawArgType) != null) {
                    currentIntoSubstitutedParams = currentIntoSubstitutedParams + pName
                }
                if (pType in intoIterBoundedTypeParams || pType.startsWith("Iterable<")) currentIterableLocals = currentIterableLocals + pName
                if (pType.endsWith("?")) currentNullableLocals = currentNullableLocals + pName
                if (pType.startsWith("MutableList<")) currentMutableListLocals = currentMutableListLocals + pName
                if (pType.asKotlinRenderedType()?.simpleName == "Vec" && "Vec" !in inspector.declaredTypeNames) {
                    currentVecLocals = currentVecLocals + pName
                }
                paramTypeSignatureKeys += eraseTypeForSignatureKey(pType)
                paramIdx++
            }
        }
    }

    val layoutParamDefaults = linkedMapOf<String, String>()

    fun appendLayoutParam(
        paramName: String,
        layoutType: String,
        importTypeLayout: Boolean = false,
        defaultValue: String = "NativeHandleTypeLayout()",
    ) {
        if (params.any { it.startsWith("$paramName:") }) return
        if (importTypeLayout) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.TypeLayout")
        }
        params += "$paramName: $layoutType"
        layoutParamDefaults[paramName] = defaultValue
        paramTypeSignatureKeys += eraseTypeForSignatureKey(layoutType)
        currentTypedLocals = currentTypedLocals + (paramName to layoutType)
    }

    if (!hasReceiver) {
        transparentConstructorField(selfTypeName, fnBlock)?.let { (_, fieldType) ->
            appendLayoutParam(
                "fieldLayout",
                "TypeLayout<$fieldType>",
                importTypeLayout = true,
                defaultValue =
                    primitiveTypeLayoutExpression(fieldType)
                        ?: selfTypeName?.let(::transparentDeclaration)?.let { StructLayoutComputer.nativeWrapperFieldLayoutExpr(it, this) }
                        ?: "NativeHandleTypeLayout()",
            )
        }
        if (isCompanionMember &&
            selfTypeName?.startsWith("MaybeUninit<") == true &&
            selfTypeName.endsWith(">") &&
            rawFnName in setOf("new", "uninit", "zeroed")
        ) {
            val muElem = selfTypeName.substringAfter('<').removeSuffix(">").trim()
            val hasMuTypeParam = combinedParams.any { it.asKotlinTypeParamName() == muElem }
            if (muElem.isNotEmpty() && hasMuTypeParam) {
                appendLayoutParam("typeLayoutT", "TypeLayout<$muElem>", importTypeLayout = true)
            }
        }
    }

    if (!includeOwner && ownerGenerics != null) {
        for (gp in ownerGenerics.params.toList()) {
            if (gp is GenericParam.ConstParam) {
                val rawConst = gp.ident.toString().removePrefix("r#")
                val cName = rustValueIdentToKotlin(rawConst)
                val cType = renderType(gp.ty, selfTypeName)
                if (scopeBuilder.resolveLocalKotlinName(rawConst) == null) {
                    scopeBuilder.bindLocal(rawConst, cName, gp.ident.span())
                }
                if (cName !in currentTypedLocals) {
                    currentTypedLocals = currentTypedLocals + (cName to cType)
                }
            }
        }
    }
    for (gp in combinedParams) {
        if (gp is GenericParam.ConstParam) {
            val rawConst = gp.ident.toString().removePrefix("r#")
            val cName = rustValueIdentToKotlin(rawConst)
            val cType = renderType(gp.ty, selfTypeName)
            val held = if (hasReceiver && gp !in sig.generics.params.toList()) constHeldByReceiver(rawConst) else null
            if (held != null) {
                scopeBuilder.bindLocal(rawConst, held, gp.ident.span())
                currentTypedLocals = currentTypedLocals + (held to cType)
            } else if (params.none { it.startsWith("$cName:") }) {
                scopeBuilder.bindLocal(rawConst, cName, gp.ident.span())
                currentTypedLocals = currentTypedLocals + (cName to cType)
                val defaultExpr = gp.default?.expr
                val canEmitDefault =
                    "override" !in openPrefix &&
                        "actual" !in openPrefix &&
                        "expect" !in visPrefix
                val arrayParamDefault =
                    if (defaultExpr == null && canEmitDefault) {
                        typedValueParams.firstNotNullOfOrNull { (pName, pType, synTy) ->
                            if (extractDirectArrayLengthIdentFromSynType(synTy, inspector.typeAliasTargets) == rawConst) {
                                renderSizedParamLengthExpr(pName, pType, cType)
                            } else {
                                null
                            }
                        }
                    } else {
                        null
                    }
                val defaultSuffix =
                    if (defaultExpr != null) {
                        " = ${renderExpr(defaultExpr, "", selfTypeName)}"
                    } else {
                        arrayParamDefault?.let { " = $it" }.orEmpty()
                    }
                params += "$cName: $cType$defaultSuffix"
                paramTypeSignatureKeys += eraseTypeForSignatureKey(cType)
            }
        }
    }
    val baseParamTypeSignatureKeys = paramTypeSignatureKeys.toList()
    val canEmitWitnessDefaults =
        "override" !in openPrefix &&
            "actual" !in openPrefix &&
            "expect" !in visPrefix
    for (ws in witnessSpecs) {
        if (!ws.paramName.endsWith("Fn")) {
            currentTypedLocals = currentTypedLocals + (ws.paramName to ws.kotlinFnType)
        }
        if (params.none { it.startsWith("${ws.paramName}:") }) {
            val defaultSuffix = if (canEmitWitnessDefaults) ws.defaultExpr?.let { " = $it" }.orEmpty() else ""
            params += "${ws.paramName}: ${ws.kotlinFnType}$defaultSuffix"
            paramTypeSignatureKeys += eraseTypeForSignatureKey(ws.kotlinFnType)
        }
    }
    val isFixedInterfaceOverride =
        !asTopLevelExtension &&
            !isCompanionMember &&
            !isInterfaceMethod &&
            (
                "override" in openPrefix ||
                    fnName in currentStructOverrideMethodNames ||
                    (currentAttachedImplTraitPath?.lastCleanIdent() == "Drop" && fnName == "drop" && inputs.count { it is FnArg.Typed } == 0)
            )
    val layoutParams =
        if (isFixedInterfaceOverride) {
            emptyList()
        } else {
            (
                CoreIntrinsicLowering.coreIntrinsicSignatureParameters(sig, fnBlock, ownerGenerics ?: implGenerics, selfTypeName, this) +
                    genericFactorySignatureParameters(sig, fnBlock, selfTypeName)
            ).distinctBy { it.first }
        }
    for ((layoutName, layoutType) in layoutParams) {
        appendLayoutParam(layoutName, layoutType)
    }
    val topScope = scopeBuilder.scopeData.mutScope(scopeBuilder.topScopeId())
    topScope.setParamCount(params.size)

    val standaloneTraitPath = currentStandaloneImplTraitPath
    val standaloneSelfSynType = currentStandaloneImplSelfSynType
    val attachedTraitPath = currentAttachedImplTraitPath
    val isInherentReceiver =
        hasReceiver &&
            !isInterfaceMethod &&
            attachedTraitPath == null &&
            standaloneTraitPath == null &&
            (currentAttachedImplSelfSynType != null || standaloneSelfSynType != null)
    var effectiveFnName =
        if (isInherentReceiver && !explicitlyConvertsToOwnedString) {
            resolveLocalInherentMethod(selfTypeName, rawFnName)?.kotlinName ?: fnName
        } else {
            fnName
        }
    val isArraySelf = standaloneSelfSynType?.let(::unwrapSynType) is SynType.Array
    val receiverPrefix =
        if (asTopLevelExtension && !selfTypeName.isNullOrBlank()) {
            if (hasReceiver) {
                val formatterTrait =
                    if (headerContext.scalarChar && rawFnName == "fmt") {
                        standaloneTraitPath?.cleanIdentStrings()?.let(::sourceFormatterTraitName)
                    } else {
                        null
                    }
                if (formatterTrait != null) {
                    effectiveFnName = sourceFormatterExtensionName(formatterTrait, standaloneSelfSynType)
                } else if (standaloneTraitPath != null && isArraySelf) {
                    effectiveFnName = disambiguateReceiverTraitImplFnName(standaloneTraitPath, fnName, standaloneSelfSynType)
                } else if (standaloneTraitPath != null) {
                    val traitKt = standaloneTraitPath.lastKotlinTypeName()
                    val selfDesc = describeSynTypeForDisambiguation(standaloneSelfSynType)
                    val selfBase = selfTypeName.headKotlinTypePath()
                    val curSub = currentSubpackageString()
                    val isCrossFileBridgeImpl =
                        traitKt != null &&
                            selfBase.isNotEmpty() &&
                            (
                                headerContext.crateCrossFileTraitImpls.values.flatten().any { spec ->
                                    spec.ownerSimpleName == selfBase &&
                                        spec.traitSimpleName == traitKt &&
                                        spec.implSubpkg == curSub
                                }
                            )
                    if (isCrossFileBridgeImpl) {
                        effectiveFnName = crossFileTraitImplMethodBridgeName(traitKt, fnName)
                    } else if (traitKt != null &&
                        selfDesc == "Char" &&
                        ((traitKt to "U16") in standaloneTraitImplKeys || (traitKt to "UShort") in standaloneTraitImplKeys)
                    ) {
                        effectiveFnName = "${fnName}Char"
                    } else if (traitKt != null &&
                        selfBase !in activeTypeParamNames &&
                        fnBlock != null &&
                        (
                            (
                                !traitKt.equals(fnName, ignoreCase = true) &&
                                    blockCallsSameAritySelfMethod(fnBlock, rawFnName, inputs.size - 1)
                            ) ||
                                (traitKt == "Hash" && rawFnName == "hash" && blockCallsSelfSameNameMethodOrUfcs(fnBlock, rawFnName))
                        )
                    ) {
                        effectiveFnName = "$fnName$traitKt"
                    }
                }
                formatExtensionReceiverPrefix(extensionReceiverType ?: selfTypeName)
            } else if (standaloneTraitPath != null) {
                val baseType = selfTypeName.headKotlinTypePath()
                val rawStandaloneTrait = standaloneTraitPath.lastCleanIdent()
                if (baseType in COMPANION_CAPABLE_VALUE_TYPES &&
                    rawStandaloneTrait in setOf("From", "TryFrom", "Step") &&
                    inputs.isNotEmpty()
                ) {
                    "$baseType.Companion."
                } else {
                    effectiveFnName = disambiguateReceiverlessTraitImplFnName(standaloneTraitPath, fnName, standaloneSelfSynType)
                    ""
                }
            } else {
                val rawBaseType = selfTypeName.headKotlinTypePath()
                val baseType = resolveTypeAliasOwnerName(rawBaseType)
                if (baseType != rawBaseType) {
                    ensureCrateSubpackageTypeImport(baseType)
                }
                if (baseType.isNotEmpty() &&
                    baseType !in activeTypeParamNames &&
                    baseType !in KOTLIN_COLLECTION_INTERFACES &&
                    baseType.all { it.isLetterOrDigit() || it == '_' || it == '.' }
                ) {
                    "$baseType.Companion."
                } else {
                    ""
                }
            }
        } else {
            ""
        }
    val receiverKey = computeReceiverSignatureKey(receiverPrefix)
    val baseSigKey = "$receiverKey$effectiveFnName(${baseParamTypeSignatureKeys.joinToString(",")})"
    val baseSeenCount = scopeSignatures[baseSigKey] ?: 0
    val isErasedRefOpsForwarding =
        isErasedOpsReferenceForwardingImpl(
            selfSynType = if (asTopLevelExtension) standaloneSelfSynType else null,
            traitPath = if (asTopLevelExtension) standaloneTraitPath else attachedTraitPath,
        )
    if (!asTopLevelExtension && attachedTraitPath != null && !currentAttachedImplIsRefSelf) {
        scopeSignatures[baseSigKey] = baseSeenCount + 1
        if (baseSeenCount > 0 && !isErasedRefOpsForwarding) {
            effectiveFnName = disambiguateTraitArgCollisionFnName(effectiveFnName, attachedTraitPath)
        }
    }
    var sigKey = "$receiverKey$effectiveFnName(${paramTypeSignatureKeys.joinToString(",")})"
    var seenCount = if (sigKey == baseSigKey) baseSeenCount else (scopeSignatures[sigKey] ?: 0)
    if (seenCount > 0 && !isErasedRefOpsForwarding) {
        val disambiguated =
            when {
                asTopLevelExtension && hasReceiver && standaloneTraitPath != null ->
                    disambiguateReceiverTraitImplFnName(standaloneTraitPath, effectiveFnName, standaloneSelfSynType, selfTypeName)
                asTopLevelExtension && !hasReceiver && standaloneTraitPath != null ->
                    disambiguateTraitArgCollisionFnName(effectiveFnName, standaloneTraitPath)
                !asTopLevelExtension && attachedTraitPath != null && !currentAttachedImplIsRefSelf ->
                    disambiguateTraitArgCollisionFnName(effectiveFnName, attachedTraitPath)
                else -> effectiveFnName
            }
        if (disambiguated != effectiveFnName) {
            effectiveFnName = disambiguated
            sigKey = "$receiverKey$effectiveFnName(${paramTypeSignatureKeys.joinToString(",")})"
            seenCount = scopeSignatures[sigKey] ?: 0
        }
    }
    val kotlinOverloadKey =
        if (asTopLevelExtension && hasReceiver && !isErasedRefOpsForwarding && '<' in receiverPrefix) {
            val tpSet = activeTypeParamNames
            val normRecv =
                KotlinTokenWalker(receiverPrefix.removeSuffix("."))
                    .tokens
                    .joinToString("") { tok ->
                        when (tok) {
                            is KotlinLexToken.Ident -> if (tok.rawText in tpSet) "_TP" else tok.rawText
                            is KotlinLexToken.Whitespace, is KotlinLexToken.Newline -> ""
                            else -> tok.rawText
                        }
                    }
            "kotlin-overload:$normRecv.$effectiveFnName(${paramTypeSignatureKeys.joinToString(",")})"
        } else {
            null
        }
    var jvmNamePrefix = ""
    val jvmOverloadDisambiguatorParams = mutableListOf<String>()
    if (seenCount > 0 && kotlinOverloadKey != null && (scopeSignatures[kotlinOverloadKey] ?: 0) == 0) {
        scopeSignatures[sigKey] = seenCount + 1
        scopeSignatures[kotlinOverloadKey] = 1
        if (allowsOptionalJvmAnnotations(headerContext)) {
            val recvBase = receiverKey.removeSuffix(".").substringAfterLast('.').filter { it.isLetterOrDigit() }
            val fnClean = effectiveFnName.removeSurrounding("`")
            val fnCap = fnClean.replaceFirstChar { it.uppercase() }
            jvmNamePrefix = "@kotlin.jvm.JvmName(\"${recvBase}${fnCap}Overload${seenCount + 1}\") "
        } else {
            val existingParamNames =
                params.mapTo(hashSetOf()) { param ->
                    param
                        .trimStart()
                        .removePrefix("vararg ")
                        .substringBefore(':')
                        .substringBefore('=')
                        .trim()
                }
            val disambiguatedParamKeys = paramTypeSignatureKeys.toMutableList()
            var suffixIdx = seenCount + 1
            do {
                while ("overload$suffixIdx" in existingParamNames) {
                    suffixIdx += 1
                }
                val paramName = "overload$suffixIdx"
                existingParamNames += paramName
                jvmOverloadDisambiguatorParams += "$paramName: Unit = Unit"
                disambiguatedParamKeys += "Unit"
                suffixIdx += 1
                val candidateKey = "$receiverKey$effectiveFnName(${disambiguatedParamKeys.joinToString(",")})"
                if ((scopeSignatures[candidateKey] ?: 0) == 0) {
                    scopeSignatures[candidateKey] = 1
                    break
                }
            } while (true)
        }
    } else {
        scopeSignatures[sigKey] = seenCount + 1
        if (kotlinOverloadKey != null && seenCount == 0) {
            scopeSignatures[kotlinOverloadKey] = 1
        }
        if (seenCount > 0) return null
    }

    val retType = extractReturnSynType(sig.output)
    val prevExternRet = inExternAbiSignature
    if (isExternCallForwarding) inExternAbiSignature = true
    val implTraitPathForSig = attachedTraitPath ?: standaloneTraitPath
    val isFmtResultRet = isFmtResultSynType(retType)
    val implTraitResultOverride =
        if (isFmtResultRet && implTraitPathForSig != null) {
            val traitKt = implTraitPathForSig.lastKotlinTypeName()
            val ktFn = rustFunctionIdentToKotlin(rawFnName)
            if (traitKt != null && ktFn in lookupTraitResultMethodNames(traitKt, implTraitPathForSig)) {
                val okSyn = if (ktFn == "finish") currentImplAssocTypes["Output"] else null
                val errSyn = currentImplAssocTypes["Err"] ?: currentImplAssocTypes["Error"]
                val okTy = okSyn?.let { renderType(it, selfTypeName) } ?: "Unit"
                val errTy =
                    errSyn?.let { renderType(it, selfTypeName) }
                        ?: run {
                            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                            bindOrQualifyResolvedCrossSymbol("$coreNs.fmt.Error")
                        }
                "${sourceResultName()}<$okTy, $errTy>"
            } else {
                null
            }
        } else {
            null
        }
    val effectiveSelfTypeNameForRet =
        if (selfTypeName != null && substitutedTypeParamTypes.isNotEmpty()) {
            KotlinTokenWalker(selfTypeName).tokens.joinToString("") { tok ->
                if (tok is KotlinLexToken.Ident) {
                    substitutedTypeParamTypes[tok.rawText] ?: tok.rawText
                } else {
                    tok.rawText
                }
            }
        } else {
            selfTypeName
        }
    val renderedReturnType =
        try {
            selfTypeName?.headKotlinTypePath()?.let { owner ->
                if (fnBlock != null) mutablePlaceReturnType(owner, rawFnName) else null
            } ?: implTraitResultOverride ?: retType?.let { renderType(it, effectiveSelfTypeNameForRet) } ?: "Unit"
        } finally {
            inExternAbiSignature = prevExternRet
        }
    currentEnclosingReturnsFmtResult = isFmtResultRet && renderedReturnType == "Unit"
    currentEnclosingReturnRenderedType = renderedReturnType
    currentEnclosingReturnSynType = retType
    currentTailExpectsUnitResultOk = false
    val retTypeStr = if (renderedReturnType == "Unit") "" else ": $renderedReturnType"
    val isEmptyAssertionUnitHelper =
        fnBlock != null &&
            fnBlock.stmts.isEmpty() &&
            renderedReturnType == "Unit" &&
            "override" !in openPrefix &&
            !isInterfaceMethod
    if (isEmptyAssertionUnitHelper) {
        val suppressedAssertionTraits =
            buildList {
                add("AsRef")
                add("Borrow")
                if (hasEncodeCrateInScope()) {
                    addAll(listOf("Encode", "RefEncode", "EncodeArgument", "EncodeReturn", "EncodeArguments"))
                }
            }
        for (gp in combinedParams) {
            if (gp is GenericParam.TypeParam) {
                val tpKt = rustTypeIdentToKotlin(gp.ident.toString())
                suppressedWitnessBounds.getOrPut(tpKt) { linkedSetOf() }.addAll(suppressedAssertionTraits)
            }
        }
        for (pred in collectCombinedWherePredicates(ownerGenerics?.whereClause, implGenerics?.whereClause, sig.generics.whereClause)) {
            if (pred is WherePredicate.TypePredicate) {
                val tpKt =
                    unwrapSynType(pred.boundedTy)
                        .unqualifiedPath()
                        ?.singleSegment()
                        ?.ident
                        ?.toString()
                        ?.let(::rustTypeIdentToKotlin)
                if (tpKt != null) {
                    suppressedWitnessBounds.getOrPut(tpKt) { linkedSetOf() }.addAll(suppressedAssertionTraits)
                }
            }
        }
        if (suppressedWitnessBounds.isNotEmpty()) currentWitnessedTraitBounds = suppressedWitnessBounds
    }

    val effectiveOwnerWhere = if (includeOwner) ownerGenerics?.whereClause else null
    val effectiveImplWhere = if (includeOwner && implGenerics !== ownerGenerics) implGenerics?.whereClause else null
    val deadPrunedTypeParams = linkedSetOf<String>()
    val initialLiftedAssocNames =
        initialLiftedAssocs.mapNotNullTo(linkedSetOf()) { it.substringBefore(':').trim().takeIf(String::isNotEmpty) }
    val sigCombinedTypeParamNames =
        combinedParams
            .filterIsInstance<GenericParam.TypeParam>()
            .map { rustTypeIdentToKotlin(it.ident.toString()) }
            .filter { it !in excludedParams }
    val hasSuppressedNonNominalBoundOnFn =
        headerContext.crateNonNominalOnlyTraits.isNotEmpty() &&
            (
                combinedParams.any { gp ->
                    gp is GenericParam.TypeParam &&
                        gp.bounds.toList().any { b -> (b as? TypeParamBound.Trait)?.path?.lastKotlinTypeName() in headerContext.crateNonNominalOnlyTraits }
                } ||
                    collectCombinedWherePredicates(effectiveOwnerWhere, effectiveImplWhere, sig.generics.whereClause).any { pred ->
                        pred is WherePredicate.TypePredicate &&
                            pred.bounds.toList().any { b -> (b as? TypeParamBound.Trait)?.path?.lastKotlinTypeName() in headerContext.crateNonNominalOnlyTraits }
                    }
            )
    val witnessCalledTpPairs =
        witnessSpecs.mapTo(hashSetOf()) { it.keyTp to it.rawMethodName } +
            witnessSpecs.mapTo(hashSetOf()) { it.actualTp to it.rawMethodName }
    if (fnBlock != null && !isInterfaceMethod && "override" !in openPrefix && "actual" !in openPrefix &&
        !rawFnName.startsWith("blanket") && hasSuppressedNonNominalBoundOnFn
    ) {
        val signatureUsedIdents =
            buildSet {
                addAll(KotlinTokenWalker(receiverPrefix).collectFilteredIdentifiers())
                for (p in params) {
                    addAll(KotlinTokenWalker(p.substringAfter(": ")).collectFilteredIdentifiers())
                }
                addAll(KotlinTokenWalker(renderedReturnType).collectFilteredIdentifiers())
                fun collectLargeTupleIdents(synTy: SynType?) {
                    val u = synTy?.let(::unwrapSynType) ?: return
                    if (u is SynType.Tuple && u.elems.size > 3) {
                        for (elem in u.elems.toList()) {
                            addAll(KotlinTokenWalker(renderType(elem, selfTypeName)).collectFilteredIdentifiers())
                        }
                    }
                }
                collectLargeTupleIdents(standaloneSelfSynType)
                for (inp in sig.inputs.toList()) {
                    if (inp is FnArg.Typed) collectLargeTupleIdents(inp.patType.ty)
                }
            }
        val bodyExplicitIdents = linkedSetOf<String>()
        object : Visit() {
            override fun visitPath(p: Path) {
                val segs = p.segments.toList()
                // Ignore pure `T::ASSOC::CONST` and lifted `T::method` witness paths.
                val firstKt = segs.firstOrNull()?.cleanIdent()?.let(::rustTypeIdentToKotlin)
                val lastRaw = segs.lastOrNull()?.cleanIdent()
                val isWitnessConst = lastRaw != null && isScreamingSnakeName(lastRaw) && segs.size >= 2
                val isWitnessMethod =
                    segs.size == 2 &&
                        firstKt != null &&
                        lastRaw != null &&
                        (firstKt to lastRaw) in witnessCalledTpPairs
                if (!isWitnessConst && !isWitnessMethod) {
                    for (seg in segs) {
                        val rawSeg = seg.cleanIdent()
                        if (rawSeg.firstOrNull()?.isUpperCase() == true) {
                            bodyExplicitIdents += rustTypeIdentToKotlin(rawSeg)
                        }
                    }
                }
                super.visitPath(p)
            }

            override fun visitType(t: SynType) {
                when (val u = unwrapSynType(t)) {
                    is SynType.Path -> {
                        for (seg in u.path.segments.toList()) {
                            bodyExplicitIdents += rustTypeIdentToKotlin(seg.cleanIdent())
                        }
                    }
                    else -> {}
                }
                super.visitType(t)
            }
        }.visitBlock(fnBlock)
        val directUsedIdents = signatureUsedIdents + bodyExplicitIdents
        if (hasSuppressedNonNominalBoundOnFn) {
            for (tp in sigCombinedTypeParamNames) {
                if (tp !in directUsedIdents) {
                    deadPrunedTypeParams += tp
                }
            }
        }
        val isNonNominalTraitImplMethod =
            asTopLevelExtension &&
                standaloneTraitPath?.lastKotlinTypeName() in headerContext.crateNonNominalOnlyTraits
        val excludedAssocOwners = excludedParams + deadPrunedTypeParams
        val nominalBoundLiftedAssocs =
            if (isNonNominalTraitImplMethod) {
                collectNominalBoundLiftedAssocNames(
                    combinedParams = sig.generics.params.toList(),
                    ownerWhere = null,
                    implWhere = null,
                    fnWhere = sig.generics.whereClause,
                    excludedTpNames = excludedAssocOwners,
                    suppressedBoundsByTp = suppressedWitnessBounds,
                )
            } else {
                collectNominalBoundLiftedAssocNames(
                    combinedParams = combinedParams,
                    ownerWhere = effectiveOwnerWhere,
                    implWhere = effectiveImplWhere,
                    fnWhere = sig.generics.whereClause,
                    excludedTpNames = excludedAssocOwners,
                    suppressedBoundsByTp = suppressedWitnessBounds,
                )
            }
        for (assoc in initialLiftedAssocNames) {
            if (assoc !in directUsedIdents && assoc !in nominalBoundLiftedAssocs) {
                deadPrunedTypeParams += assoc
            }
        }
    }
    val effectiveExcludedParams = excludedParams + deadPrunedTypeParams
    val effectiveLiftedAssocs =
        initialLiftedAssocs.filter { decl ->
            decl.substringBefore(':').trim() !in deadPrunedTypeParams
        }
    val rebuiltBaseTypeParamsRendered =
        renderTypeParametersFromParams(
            params = combinedParams,
            selfTypeName = selfTypeName,
            excludeNames = effectiveExcludedParams,
            whereClauses = activeWhereClauses,
            prunedBoundArgNames = deadPrunedTypeParams,
        ).removePrefix("<")
            .removeSuffix(">")
    val fullTypeParamParts =
        buildList {
            if (effectiveLiftedAssocs.isNotEmpty()) addAll(effectiveLiftedAssocs)
            if (rebuiltBaseTypeParamsRendered.isNotEmpty()) add(rebuiltBaseTypeParamsRendered)
        }

    val liftedAssocNames =
        effectiveLiftedAssocs.mapNotNullTo(linkedSetOf()) { it.substringBefore(':').trim().takeIf(String::isNotEmpty) }
    val baseWhereClause =
        renderCombinedWhereClause(
            ownerWhere = effectiveOwnerWhere,
            fnWhere = sig.generics.whereClause,
            params = combinedParams,
            selfTypeName = selfTypeName,
            excludeNames = effectiveExcludedParams,
            extraDeclaredNames = liftedAssocNames,
            implWhere = effectiveImplWhere,
            prunedBoundArgNames = deadPrunedTypeParams,
        )
    val extraAssocWhereClauses =
        collectLiftedAssocExtraWhereClauses(
            liftedAssocs = effectiveLiftedAssocs,
            combinedParams = combinedParams,
            activeWhereClauses = activeWhereClauses,
            selfTypeName = selfTypeName,
            excludeNames = effectiveExcludedParams,
            existingWhereClause = baseWhereClause,
            ownerByLiftedName = liftedAssocSpec.ownerByLiftedName,
        )
    if (extraAssocWhereClauses.isNotEmpty()) {
        val mergedBounds = currentTypeParamTraitBounds.mapValues { it.value.toMutableSet() }.toMutableMap()
        for (clause in extraAssocWhereClauses) {
            val lhsTp = clause.substringBefore(':').trim()
            val rhsBound = clause.substringAfter(':', "").trim()
            if (lhsTp.isNotEmpty() && rhsBound.isNotEmpty()) {
                mergedBounds.getOrPut(lhsTp) { linkedSetOf() }.add(rhsBound)
            }
        }
        currentTypeParamTraitBounds = mergedBounds
    }
    val extraWhereSynthesizedParams =
        extraAssocWhereClauses
            .flatMap { clause ->
                val boundRhs = clause.substringAfter(':').trim()
                val boundParsed = boundRhs.asKotlinRenderedType() ?: return@flatMap emptyList()
                val traitSimple = boundParsed.headPath.simpleKotlinTypeName()
                val traitAssocs = lookupTraitDefaultlessAssocTypes(traitSimple).toSet()
                boundParsed.typeArgs
                    .map { it.trim() }
                    .filter { arg ->
                        val isDisambiguatedPruned = arg in deadPrunedTypeParams && arg in liftedAssocSpec.ownerByLiftedName
                        (
                            isDisambiguatedPruned ||
                                (
                                    arg in traitAssocs &&
                                        arg !in activeTypeParamNames &&
                                        arg !in effectiveExcludedParams
                                )
                        ) &&
                            arg !in liftedAssocNames &&
                            arg !in sigCombinedTypeParamNames &&
                            arg !in inspector.declaredTypeNames &&
                            arg !in headerContext.crateSymbolSubpackages
                    }
            }.distinct()
    val finalTypeParamParts =
        if (extraWhereSynthesizedParams.isEmpty()) {
            fullTypeParamParts
        } else {
            extraWhereSynthesizedParams + fullTypeParamParts
        }
    val finalTypeParamsStr = if (finalTypeParamParts.isEmpty()) "" else "<${finalTypeParamParts.joinToString(", ")}>"
    val whereClause =
        if (extraAssocWhereClauses.isEmpty()) {
            baseWhereClause
        } else if (baseWhereClause.isEmpty()) {
            " where ${extraAssocWhereClauses.joinToString(", ")}"
        } else {
            "$baseWhereClause, ${extraAssocWhereClauses.joinToString(", ")}"
        }
    val attachedTraitBase = currentAttachedImplTraitPath?.lastCleanIdent()?.let(::rustTypeIdentToKotlin)
    val isKotlinAnyOverride =
        !asTopLevelExtension &&
            !isCompanionMember &&
            !isInterfaceMethod &&
            !selfTypeName.isNullOrBlank() &&
            (hasReceiver || currentAttachedImplIsObjectOwner) &&
            (
                (
                    effectiveFnName in currentStructOverrideMethodNames &&
                        (
                            attachedTraitBase != null ||
                                currentStructOverrideMethodArities.isEmpty() ||
                                (effectiveFnName to inputs.count { it is FnArg.Typed }) in currentStructOverrideMethodArities
                        )
                ) ||
                    (
                        hasReceiver &&
                            attachedTraitBase != null &&
                            attachedTraitBase in currentAttachedStructSuperTraitBaseNames &&
                            (
                                (
                                    attachedTraitBase in EXTERNAL_OVERRIDABLE_STDLIB_TRAITS &&
                                        when (attachedTraitBase) {
                                            "AsRef" -> effectiveFnName == "asRef"
                                            "AsMut" -> effectiveFnName == "asMut"
                                            "Borrow" -> effectiveFnName == "borrow"
                                            "BorrowMut" -> effectiveFnName == "borrowMut"
                                            "Extend" ->
                                                hasCrateDeclaredTrait("Extend") &&
                                                    (
                                                        effectiveFnName == "extend" ||
                                                            effectiveFnName == "extendOne" ||
                                                            effectiveFnName == "extendReserve" ||
                                                            effectiveFnName == "extendOneUnchecked"
                                                    )
                                            else -> effectiveFnName == fnName
                                        }
                                ) ||
                                    (
                                        effectiveFnName == fnName &&
                                            run {
                                                val directKey = "$attachedTraitBase.$effectiveFnName"
                                                val suffixKey = ".$directKey"
                                                directKey in headerContext.crateFnReturnTypes ||
                                                    directKey in headerContext.crateInstanceMethodKeys ||
                                                    directKey in headerContext.externalCrateFnReturnTypes ||
                                                    directKey in headerContext.externalCrateFnParamSimpleTypes ||
                                                    headerContext.crateFnReturnTypes.keys.any { it.endsWith(suffixKey) } ||
                                                    headerContext.crateInstanceMethodKeys.any { it.endsWith(suffixKey) } ||
                                                    headerContext.externalCrateFnReturnTypes.keys.any { it.endsWith(suffixKey) } ||
                                                    headerContext.externalCrateFnParamSimpleTypes.keys.any { it.endsWith(suffixKey) }
                                            }
                                    )
                            )
                    ) ||
                    (
                        effectiveFnName == RUST_TO_STRING_METHOD &&
                            currentAttachedImplTraitPath?.cleanIdentStrings()?.let(::resolveRustToStringTrait) != null
                    ) ||
                    (effectiveFnName == "toString" && params.isEmpty()) ||
                    (effectiveFnName == "hashCode" && params.isEmpty()) ||
                    (effectiveFnName == "equals" && params.size == 1 && params[0].endsWith(": Any?"))
            )
    val effectiveOpenPrefixRaw =
        when {
            isKotlinAnyOverride -> "override "
            effectiveFnName != fnName && "override" in openPrefix ->
                if (headerContext.rawAbiMode || headerContext.finalClasses || asTopLevelExtension || isCompanionMember || currentAttachedImplIsObjectOwner || currentAttachedImplIsFinalClass) "" else "open "
            else -> openPrefix
        }
    val sigGenericParams = sig.generics.params.toList()
    val fnOnlyTypeParamNames =
        sigGenericParams
            .filterIsInstance<GenericParam.TypeParam>()
            .map { rustTypeIdentToKotlin(it.ident.toString()) }
            .filter { it !in excludedParams && it !in ownerTypeParams }
    val emittedTypeParamNames =
        if (finalTypeParamsStr.isEmpty()) {
            emptySet()
        } else {
            KotlinTokenWalker
                .splitTopLevelCommaList(finalTypeParamsStr.removePrefix("<").removeSuffix(">"))
                .mapNotNull { tpDecl ->
                    tpDecl
                        .substringBefore(':')
                        .trim()
                        .removePrefix("reified ")
                        .removePrefix("const ")
                        .trim()
                        .takeIf { it.isNotEmpty() }
                }.toSet()
        }
    val bodyReifiedTypeParams =
        if (!isInterfaceMethod &&
            !effectiveOpenPrefixRaw.contains("override") &&
            fnBlock != null &&
            emittedTypeParamNames.isNotEmpty()
        ) {
            collectBodyReifiedTypeParams(fnBlock, emittedTypeParamNames)
        } else {
            emptySet()
        }
    val effectiveOpenPrefix =
        if (bodyReifiedTypeParams.isNotEmpty()) {
            effectiveOpenPrefixRaw.replace("open ", "")
        } else {
            effectiveOpenPrefixRaw
        }
    val returnOnlyReifiedFnTypeParams =
        if (!isInterfaceMethod &&
            effectiveOpenPrefix.isEmpty() &&
            fnBlock != null &&
            fnOnlyTypeParamNames.size == 1 &&
            effectiveLiftedAssocs.isEmpty() &&
            whereClause.isEmpty()
        ) {
            val paramTypeIdents =
                params.flatMapTo(hashSetOf()) { param ->
                    KotlinTokenWalker(param.substringAfter(": ")).collectFilteredIdentifiers()
                }
            fnOnlyTypeParamNames
                .filter { tpKt ->
                    (renderedReturnType == tpKt || renderedReturnType == "$tpKt?") &&
                        tpKt !in paramTypeIdents
                }.toSet()
        } else {
            emptySet()
        }
    val reifiedFnTypeParams = returnOnlyReifiedFnTypeParams + bodyReifiedTypeParams
    val effectiveTypeParamsStr =
        if (reifiedFnTypeParams.isEmpty() || finalTypeParamsStr.isEmpty()) {
            finalTypeParamsStr
        } else {
            reifiedFnTypeParams.fold(finalTypeParamsStr) { acc, tpKt -> prefixTopLevelTypeParamWithReified(acc, tpKt) }
        }
    val inlinePrefix = if (reifiedFnTypeParams.isNotEmpty()) "inline " else ""
    val selfBaseForOp = selfTypeName?.simpleKotlinTypeName()
    val operatorPrefix =
        if (hasReceiver &&
            jvmOverloadDisambiguatorParams.isEmpty() &&
            (
                (effectiveFnName == "compareTo" && renderedReturnType == "Int" && params.size == 1) ||
                    (effectiveFnName == "not" && params.isEmpty() && selfBaseForOp != "Boolean") ||
                    (
                        (effectiveFnName == "div" || effectiveFnName == "rem") &&
                            params.size == 1 &&
                            !params[0].contains('=') &&
                            !params[0].trimStart().startsWith("vararg ") &&
                            !(selfBaseForOp in KOTLIN_BUILTIN_ARITH_TYPES && baseParamTypeSignatureKeys.singleOrNull() in KOTLIN_BUILTIN_ARITH_TYPES)
                    )
            )
        ) {
            "operator "
        } else {
            ""
        }
    val typeParamsPart = if (effectiveTypeParamsStr.isNotEmpty()) "$effectiveTypeParamsStr " else ""
    val finalParamsWithLayouts =
        if (!effectiveOpenPrefix.contains("override") && layoutParamDefaults.isNotEmpty()) {
            if ("NativeHandleTypeLayout()" in layoutParamDefaults.values) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.NativeHandleTypeLayout")
            }
            params.map { param ->
                val pName = param.substringBefore(':').trim()
                val defaultValue = layoutParamDefaults[pName]
                if (defaultValue != null && !param.contains('=')) "$param = $defaultValue" else param
            }
        } else {
            params
        }
    val finalParams =
        if (jvmOverloadDisambiguatorParams.isEmpty()) {
            finalParamsWithLayouts
        } else {
            finalParamsWithLayouts + jvmOverloadDisambiguatorParams
        }
    val infixPrefix =
        if (hasReceiver &&
            (effectiveFnName == "shl" || effectiveFnName == "shr") &&
            finalParams.size == 1 &&
            !finalParams[0].contains('=') &&
            !finalParams[0].trimStart().startsWith("vararg ") &&
            !(selfBaseForOp in setOf("Int", "Long", "UInt", "ULong") && baseParamTypeSignatureKeys == listOf("Int"))
        ) {
            "infix "
        } else {
            ""
        }
    val paramForwardArgs =
        finalParamsWithLayouts.map { param ->
            val trimmed = param.trimStart()
            val isVararg = trimmed.startsWith("vararg ")
            val cleanName =
                trimmed
                    .removePrefix("vararg ")
                    .substringBefore(':')
                    .substringBefore('=')
                    .trim()
            if (isVararg) "*$cleanName" else cleanName
        }
    val typeParamNames =
        if (effectiveTypeParamsStr.isEmpty()) {
            emptyList()
        } else {
            KotlinTokenWalker.splitTopLevelCommaList(effectiveTypeParamsStr.removePrefix("<").removeSuffix(">")).mapNotNull { tpDecl ->
                tpDecl
                    .substringBefore(':')
                    .trim()
                    .removePrefix("reified ")
                    .removePrefix("const ")
                    .trim()
                    .takeIf { it.isNotEmpty() }
            }
        }
    return RenderedFunctionSignature(
        header = "${jvmNamePrefix}${visPrefix}${effectiveOpenPrefix}${operatorPrefix}${infixPrefix}${inlinePrefix}fun ${typeParamsPart}${receiverPrefix}$effectiveFnName(${finalParams.joinToString(", ")})${retTypeStr}$whereClause",
        effectiveFnName = effectiveFnName,
        paramForwardArgs = paramForwardArgs,
        typeParamNames = typeParamNames,
        renderedReturnType = renderedReturnType,
    )
}

internal fun allowsOptionalJvmAnnotations(headerContext: FileHeaderContext): Boolean {
    val outputPath = headerContext.kotlinOutputPath ?: return true
    val normalized = outputPath.replace('\\', '/')
    val beforeKotlin = normalized.substringBeforeLast("/kotlin/", missingDelimiterValue = "")
    if (beforeKotlin.isEmpty()) return true
    val leafSourceSet = beforeKotlin.substringAfterLast('/')
    if (
        leafSourceSet in
        setOf(
            "commonMain",
            "commonTest",
            "portableMain",
            "portableTest",
            "jvmMain",
            "jvmTest",
            "androidMain",
            "androidHostTest",
            "androidDeviceTest",
        )
    ) {
        return true
    }
    if (beforeKotlin.startsWith("src/targets/") || "/src/targets/" in beforeKotlin) return false
    if (beforeKotlin.startsWith("ffi/") || "/ffi/" in beforeKotlin) {
        return leafSourceSet.endsWith("JvmMain") ||
            leafSourceSet.endsWith("JvmTest") ||
            leafSourceSet.endsWith("AndroidMain") ||
            leafSourceSet.endsWith("AndroidTest")
    }
    if (beforeKotlin.startsWith("targets/") || "/targets/" in beforeKotlin) {
        return leafSourceSet.startsWith("jvm") ||
            leafSourceSet.startsWith("androidMain") ||
            leafSourceSet.startsWith("androidHost")
    }
    return true
}

internal fun KotlinJ2KEmitter.collectBodyReifiedTypeParams(
    fnBlock: Block,
    candidateTypeParams: Set<String>,
): Set<String> {
    val found = linkedSetOf<String>()
    val isAnyOrTypeIdDecl = "Any" in inspector.declaredTraitsByName || "TypeId" in inspector.declaredTypeNames

    fun collectTypeArgParam(args: PathArguments?) {
        val ab = args as? PathArguments.AngleBracketed ?: return
        for (ga in ab.args.toList()) {
            val synTy = (ga as? GenericArgument.TypeArg)?.type ?: continue
            val singleIdent =
                (unwrapSynType(synTy) as? SynType.Path)
                    ?.takeIf { it.qself == null && it.path.segments.len() == 1 }
                    ?.path
                    ?.segments
                    ?.first()
                    ?.cleanIdent()
                    ?.let(::rustTypeIdentToKotlin)
            if (singleIdent != null && singleIdent in candidateTypeParams) {
                found += singleIdent
            }
        }
    }

    fun scanMacroTokens(trees: List<TokenTree>) {
        for (idx in trees.indices) {
            val tt = trees[idx]
            if (tt is TokenTree.Group) {
                scanMacroTokens(tt.value.stream().toList())
                continue
            }
            if (tt !is TokenTree.Ident) continue
            val rawCall = tt.value.toString().removePrefix("r#")
            val isTrackedReifiedCall =
                rawCall in setOf("type_id", "of", "trait_info_of") || (rawCall == "is" && isAnyOrTypeIdDecl)
            if (!isTrackedReifiedCall) continue
            if ((trees.getOrNull(idx + 1) as? TokenTree.Punct)?.value?.asChar() == ':' &&
                (trees.getOrNull(idx + 2) as? TokenTree.Punct)?.value?.asChar() == ':' &&
                (trees.getOrNull(idx + 3) as? TokenTree.Punct)?.value?.asChar() == '<' &&
                (trees.getOrNull(idx + 5) as? TokenTree.Punct)?.value?.asChar() == '>'
            ) {
                val tpIdent = (trees.getOrNull(idx + 4) as? TokenTree.Ident)?.value?.toString()?.removePrefix("r#")
                val tpKt = tpIdent?.let(::rustTypeIdentToKotlin)
                if (tpKt != null && tpKt in candidateTypeParams) {
                    found += tpKt
                }
            }
        }
    }

    object : Visit() {
        override fun visitExprCall(e: Expr.Call) {
            val p = (unwrapParenOrGroupExpr(e.func) as? Expr.Path)?.takeIf { it.qself == null }?.path
            if (p != null) {
                val segs = p.segments.toList()
                val last = segs.lastOrNull()
                val prev = if (segs.size >= 2) segs[segs.size - 2] else null
                val lastRaw = last?.cleanIdent()
                val prevRaw = prev?.cleanIdent()
                if (last != null && (lastRaw == "type_id" || (lastRaw == "of" && prevRaw in setOf("TypeId", "RustTypeId")))) {
                    collectTypeArgParam(last.arguments)
                }
            }
            super.visitExprCall(e)
        }

        override fun visitExprMethodCall(e: Expr.MethodCall) {
            val rawMethod = e.method.toString().removePrefix("r#")
            if (rawMethod == "trait_info_of" ||
                (rawMethod == "is" && e.args.isEmpty() && e.turbofish != null) ||
                (rawMethod in setOf("downcast", "downcast_ref", "downcast_mut") && e.args.isEmpty() && e.turbofish != null)
            ) {
                collectTypeArgParam(e.turbofish)
            }
            super.visitExprMethodCall(e)
        }

        override fun visitStmtMacro(s: Stmt.MacroStmt) {
            scanMacroTokens(s.mac.clonedTokenList())
            super.visitStmtMacro(s)
        }

        override fun visitExprMacro(e: Expr.Macro) {
            scanMacroTokens(e.mac.clonedTokenList())
            super.visitExprMacro(e)
        }
    }.visitBlock(fnBlock)
    return found
}

private fun isErasedOpsReferenceForwardingImpl(
    selfSynType: SynType?,
    traitPath: Path?,
): Boolean {
    if (traitPath == null) return false
    val lastSeg = traitPath.segments.last() ?: return false
    val rawTrait = lastSeg.ident.toString().removePrefix("r#")
    if (rawTrait !in CORE_OPS_FORWARD_REF_TRAITS) return false
    if (selfSynType?.let(::unwrapSynType) is SynType.Reference) return true
    val args = (lastSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
    return args.any { it is GenericArgument.TypeArg && unwrapSynType(it.type) is SynType.Reference }
}

private fun prefixTopLevelTypeParamWithReified(typeParamsStr: String, tpKt: String): String {
    if (typeParamsStr.isEmpty() || tpKt.isEmpty()) return typeParamsStr
    return ReifiedTypeParamRewriter(typeParamsStr, tpKt).rewrite()
}

private class ReifiedTypeParamRewriter(
    source: String,
    private val targetParam: String,
) : KotlinTokenRewriter(source) {
    private var angleDepth: Int = 0
    private var atSlotStart: Boolean = false

    override fun emitAt(index: Int, out: StringBuilder): Int {
        val tok = tokens[index]
        when {
            tok is KotlinLexToken.Punct && tok.ch == '<' -> {
                angleDepth++
                atSlotStart = angleDepth == 1
                out.append(tok.rawText)
            }
            tok is KotlinLexToken.Punct && tok.ch == '>' -> {
                angleDepth = (angleDepth - 1).coerceAtLeast(0)
                atSlotStart = false
                out.append(tok.rawText)
            }
            tok is KotlinLexToken.Punct && tok.ch == ',' && angleDepth == 1 -> {
                atSlotStart = true
                out.append(tok.rawText)
            }
            angleDepth == 1 && atSlotStart && (tok is KotlinLexToken.Whitespace || tok is KotlinLexToken.Newline) -> {
                out.append(tok.rawText)
            }
            angleDepth == 1 && atSlotStart -> {
                if (tok.rawText == targetParam) out.append("reified ").append(tok.rawText) else out.append(tok.rawText)
                atSlotStart = false
            }
            else -> out.append(tok.rawText)
        }
        return index + 1
    }
}

internal fun KotlinJ2KEmitter.isSingleCallExternForwardingWrapper(sig: Signature, block: Block?): Boolean {
    if (block == null || block.stmts.size != 1) return false
    val onlyStmt = block.stmts[0] as? Stmt.ExprStmt ?: return false
    var coreExpr =
        when (val e = unwrapTransparentCastExpr(onlyStmt.expr)) {
            is Expr.Return -> e.expr?.let(::unwrapTransparentCastExpr)
            else -> e
        } ?: return false
    while (coreExpr is Expr.Cast) coreExpr = unwrapTransparentCastExpr(coreExpr.expr)
    if (coreExpr !is Expr.Call) return false
    val calleePath = (unwrapParenOrGroupExpr(coreExpr.func) as? Expr.Path)?.takeIf { it.qself == null }
    if (calleePath != null) {
        val segNames =
            calleePath.path.segments.toList().mapNotNull { seg ->
                val clean = seg.ident.toString().removePrefix("r#")
                clean.takeIf(String::isNotEmpty)
            }
        val firstSeg = segNames.firstOrNull() ?: return false
        val lastSeg = segNames.last()
        val calleeKt = rustFunctionIdentToKotlin(lastSeg)
        if (calleeKt !in inspector.externFnKotlinNames && lastSeg in inspector.declaredTopLevelFnRawNames) return false
        if (sig.abi == null) {
            if (firstSeg == "Self" || firstSeg.firstOrNull()?.isUpperCase() == true) return false
            if (!headerContext.rawAbiMode &&
                calleeKt !in inspector.externFnKotlinNames &&
                firstSeg !in setOf("libc", "ffi", "sys", "windows_sys")
            ) {
                return false
            }
        }
    } else if (sig.abi == null) {
        return false
    }
    val sigInputs = sig.inputs.toList()
    val paramRawNames =
        sigInputs
            .mapNotNull { (it as? FnArg.Typed)?.let { t -> extractRawParamIdent(t.patType.pat) } }
            .filterTo(linkedSetOf()) { it != "_" }
    if (paramRawNames.isEmpty()) return true
    val visitor =
        object : ScopedPredicateAstVisitor() {
            override fun visitExprUnary(e: Expr.Unary) {
                if (e.op is UnOp.Deref && singlePlainPathCleanIdent(e.expr) in paramRawNames) {
                    markMatched()
                    return
                }
                super.visitExprUnary(e)
            }
        }
    visitor.visitBlock(block)
    return !visitor.matched
}

private fun KotlinJ2KEmitter.isParamForwardedToForeignFnPtr(
    block: Block,
    rawParam: String,
): Boolean {
    val localForeignParams = linkedMapOf<String, List<SynType>>()
    for (stmt in block.stmts) {
        val fm = (stmt as? Stmt.ItemStmt)?.item as? Item.ForeignMod ?: continue
        if (itemHasDocOnlyCfg(fm)) continue
        for (foreign in fm.items) {
            if (foreign is io.github.kotlinmania.syn.ForeignItem.Fn && !foreignItemHasDocOnlyCfg(foreign)) {
                localForeignParams[foreign.sig.cleanFnName()] =
                    foreign.sig.inputs
                        .toList()
                        .filterIsInstance<FnArg.Typed>()
                        .map { it.patType.ty }
            }
        }
    }
    if (localForeignParams.isEmpty()) return false

    fun matchesForwardedParam(expr: Expr): Boolean {
        var cur = unwrapParenOrGroupExpr(expr)
        while (true) {
            cur =
                when {
                    cur is Expr.Cast -> unwrapParenOrGroupExpr(cur.expr)
                    cur is Expr.Call && singlePlainPathCleanIdent(cur.func) == "Some" && cur.args.size == 1 ->
                        unwrapParenOrGroupExpr(cur.args.toList().single())
                    else -> break
                }
        }
        return singlePlainPathCleanIdent(cur) == rawParam
    }

    val visitor =
        object : ScopedPredicateAstVisitor() {
            override fun visitExprCall(e: Expr.Call) {
                val callee = singlePlainPathCleanIdent(e.func)
                val paramTypes = callee?.let(localForeignParams::get)
                if (paramTypes != null) {
                    val args = e.args.toList()
                    for (idx in args.indices) {
                        val pTy = paramTypes.getOrNull(idx) ?: continue
                        if (ffiCollector.foreignFunctionPointerNullability(pTy) != null && matchesForwardedParam(args[idx])) {
                            markMatched()
                            return
                        }
                    }
                }
                super.visitExprCall(e)
            }
        }
    visitor.visitBlock(block)
    return visitor.matched
}

internal fun KotlinJ2KEmitter.resolveTupleElementSynTypes(synType: SynType?): List<SynType>? {
    val rawUnwrapped = synType?.let(::unwrapSynType) ?: return null
    val resolved =
        if (rawUnwrapped is SynType.Path &&
            rawUnwrapped.qself == null &&
            rawUnwrapped.path.isIdent("Self") &&
            currentStandaloneImplSelfSynType != null
        ) {
            unwrapSynType(currentStandaloneImplSelfSynType!!)
        } else {
            rawUnwrapped
        }
    return (resolved as? SynType.Tuple)?.elems?.toList()
}

internal fun KotlinJ2KEmitter.appendLargeTupleIndexedBindings(
    elems: List<Pat>,
    receiverExpr: String,
    elemSynTys: List<SynType>?,
    innerIndent: String,
    selfTypeName: String?,
    block: Block?,
    out: MutableList<String>,
) {
    for ((idx, elemPat) in elems.withIndex()) {
        val inner = unwrapTransparentPat(elemPat)
        if (inner is Pat.Wild || inner is Pat.Rest) continue
        if (inner is Pat.Ident && inner.ident.toString().removePrefix("r#") == "_") continue
        val elemSynTy = elemSynTys?.getOrNull(idx)
        val elemTy =
            elemSynTy
                ?.let { renderType(it, selfTypeName) }
                ?.takeIf { it.isNotEmpty() && it != "Any?" && it != "Any" && it != "_" }
        val needsSuppress =
            elemTy != null &&
                (elemTy in activeTypeParamNames || walkLocalAliasChain(elemTy, selfTypeName, includeCrateDefaults = true) { type -> type.typeArgs.isNotEmpty().takeIf { it } } == true)
        val accessExpr = "$receiverExpr[$idx]${if (elemTy != null) " as $elemTy" else ""}"
        if (inner is Pat.Ident && inner.subpat == null) {
            val raw = inner.ident.toString().removePrefix("r#")
            val isMut = isMutablePattern(elemPat) || (block != null && blockReassignsIdent(block, raw))
            val ktName = bindScopedValueIdent(raw, inner.ident.span(), isMut)
            if (elemTy != null) {
                currentTypedLocals = currentTypedLocals + (ktName to elemTy)
                if (elemTy.endsWith("?")) currentNullableLocals = currentNullableLocals + ktName
            }
            if (needsSuppress) out += "$innerIndent@Suppress(\"UNCHECKED_CAST\")"
            val kw = if (isMut) "var" else "val"
            out += "$innerIndent$kw $ktName = $accessExpr"
        } else {
            val tmp = scopeBuilder.bindLocal("_elem", "tupleElem$idx", inner.span()).kotlinName
            if (needsSuppress) out += "$innerIndent@Suppress(\"UNCHECKED_CAST\")"
            out += "${innerIndent}val $tmp = $accessExpr"
            if (elemTy != null) {
                currentTypedLocals = currentTypedLocals + (tmp to elemTy)
                if (elemTy.endsWith("?")) currentNullableLocals = currentNullableLocals + tmp
            }
            if (block != null) {
                appendDestructuredParamLines(elemPat, tmp, innerIndent, selfTypeName, block, out, elemSynTy)
            } else {
                out += extractMatchArmBindings(elemPat, tmp, innerIndent, selfTypeName, bindToScope = true)
            }
        }
    }
}

private fun KotlinJ2KEmitter.appendDestructuredParamLines(
    pat: Pat,
    paramKt: String,
    innerIndent: String,
    selfTypeName: String?,
    block: Block,
    out: MutableList<String>,
    paramSynType: SynType? = null,
) {
    fun appendRenderedPatternFallback(targetPat: Pat) {
        val (patText, _) = renderLocalPattern(targetPat, selfTypeName, includeCtorInTupleStruct = false, bindToScope = true)
        if (patText.isNotEmpty() && patText != "unused") {
            val kw = if (isMutablePattern(targetPat)) "var" else "val"
            out += "$innerIndent$kw $patText = $paramKt"
        }
    }

    val unwrapped = unwrapTransparentPat(pat)
    when (unwrapped) {
        is Pat.Wild, is Pat.Rest -> return
        is Pat.Ident -> {
            val raw = unwrapped.ident.toString().removePrefix("r#")
            if (raw == "_") return
            val isMut = isMutablePattern(pat) || blockReassignsIdent(block, raw)
            val ktName = bindScopedValueIdent(raw, unwrapped.ident.span(), isMut)
            currentTypedLocals[paramKt]?.let { ty ->
                currentTypedLocals = currentTypedLocals + (ktName to ty)
                if (ty.endsWith("?")) currentNullableLocals = currentNullableLocals + ktName
            }
            val kw = if (isMut) "var" else "val"
            out += "$innerIndent$kw $ktName = $paramKt"
        }
        is Pat.Tuple -> {
            val elems = unwrapped.elems.toList()
            val elemSynTys = resolveTupleElementSynTypes(paramSynType)
            when {
                elems.size == 1 ->
                    appendDestructuredParamLines(elems[0], paramKt, innerIndent, selfTypeName, block, out, elemSynTys?.firstOrNull())
                elems.size > 3 ->
                    appendLargeTupleIndexedBindings(elems, paramKt, elemSynTys, innerIndent, selfTypeName, block, out)
                else -> {
                    appendRenderedPatternFallback(unwrapped)
                    if (elemSynTys != null && elemSynTys.size == elems.size) {
                        for ((idx, elemPat) in elems.withIndex()) {
                            val rawElem = extractRawParamIdent(elemPat) ?: continue
                            if (rawElem == "_") continue
                            val ktElem = scopeBuilder.resolveLocalKotlinName(rawElem) ?: rustValueIdentToKotlin(rawElem)
                            val synTy = elemSynTys[idx]
                            val renderedTy = renderType(synTy, selfTypeName).trim()
                            if (renderedTy.isNotEmpty()) {
                                currentTypedLocals = currentTypedLocals + (ktElem to renderedTy)
                                if (renderedTy.endsWith("?")) {
                                    currentNullableLocals = currentNullableLocals + ktElem
                                }
                            }
                            currentSourceParameterTypes = currentSourceParameterTypes + (ktElem to synTy)
                        }
                    }
                }
            }
        }
        is Pat.Struct -> {
            renderStructDestructuringLocal(unwrapped, paramKt, pat.span(), innerIndent, selfTypeName)
                .lines()
                .filter(String::isNotBlank)
                .forEach(out::add)
        }
        is Pat.TupleStruct -> {
            val rendered = renderTupleStructDestructuringLocal(unwrapped, initExpr = null, rhs = paramKt, span = pat.span(), indent = innerIndent, selfTypeName = selfTypeName)
            if (rendered != null) {
                rendered.lines().filter(String::isNotBlank).forEach(out::add)
            } else {
                appendRenderedPatternFallback(unwrapped)
            }
        }
        else -> appendRenderedPatternFallback(unwrapped)
    }
}

internal abstract class ScopedMutationAstScanner(
    protected val emitter: KotlinJ2KEmitter,
    private val includeCompoundBinaryAssign: Boolean = true,
) : ScopedPredicateAstVisitor() {
    val mutated: Boolean
        get() = matched

    protected abstract fun matchesLhs(lhs: Expr): Boolean

    override fun visitExprAssign(e: Expr.Assign) {
        if (matched) return
        if (matchesLhs(e.left)) {
            markMatched()
            return
        }
        super.visitExprAssign(e)
    }

    override fun visitExprBinary(e: Expr.Binary) {
        if (matched) return
        if (includeCompoundBinaryAssign && emitter.isCompoundAssignOp(e.op) && matchesLhs(e.left)) {
            markMatched()
            return
        }
        super.visitExprBinary(e)
    }
}

private class DirectSelfReassignmentScanner(
    emitter: KotlinJ2KEmitter,
    private val ignoreDerefSelf: Boolean = false,
) : ScopedMutationAstScanner(emitter, includeCompoundBinaryAssign = false) {
    override fun matchesLhs(lhs: Expr): Boolean {
        val unwrapped = emitter.unwrapParenOrGroupExpr(lhs)
        if (unwrapped is Expr.Unary && unwrapped.op is UnOp.Deref) {
            if (ignoreDerefSelf) return false
            val candidate = emitter.unwrapParenOrGroupExpr(unwrapped.expr)
            return candidate is Expr.Path && candidate.qself == null && candidate.path.isIdent("self")
        }
        return unwrapped is Expr.Path && unwrapped.qself == null && unwrapped.path.isIdent("self")
    }
}

private class IdentReassignmentScanner(
    emitter: KotlinJ2KEmitter,
    private val targetRawIdent: String,
) : ScopedMutationAstScanner(emitter) {
    override fun matchesLhs(lhs: Expr): Boolean =
        targetRawIdent in emitter.extractAssignedRootIdents(lhs) && !emitter.writesBorrowedBuffer(lhs)

    override fun visitExprMethodCall(e: Expr.MethodCall) {
        if (matched) return
        if (emitter.singlePlainPathCleanIdent(e.receiver) == targetRawIdent) {
            val methodRaw = e.method.cleanIdent()
            val local = emitter.scopeBuilder.resolveLocalKotlinName(targetRawIdent)
            val type = local?.let { emitter.currentTypedLocals[it] }
            if (emitter.resolveBorrowedSliceMethod(methodRaw, type)?.replacesReceiver == true ||
                (
                    methodRaw in setOf("take", "replace", "insert", "get_or_insert", "get_or_insert_with") &&
                        (type == null || type.endsWith("?"))
                )
            ) {
                markMatched()
                return
            }
        }
        super.visitExprMethodCall(e)
    }

    override fun visitExprMatch(e: Expr.Match) {
        if (matched) return
        val subj = emitter.unwrapParenOrGroupExpr(e.expr)
        if (subj is Expr.Reference &&
            subj.mutability != null &&
            emitter.extractAssignedRootIdent(subj.expr) == targetRawIdent &&
            e.arms.any { emitter.matchArmMutatesTupleVariantBinding(it) }
        ) {
            markMatched()
            return
        }
        super.visitExprMatch(e)
    }

    override fun visitExprCall(e: Expr.Call) {
        if (matched) return
        val path = (emitter.unwrapParenOrGroupExpr(e.func) as? Expr.Path)?.takeIf { it.qself == null }
        val leaf = path?.path?.lastCleanIdent()
        val isScalarMutRefBorrow =
            e.args.toList().any { arg ->
                val unwrapped = emitter.unwrapParenOrGroupExpr(arg) as? Expr.Reference ?: return@any false
                if (unwrapped.mutability == null || emitter.singlePlainPathCleanIdent(unwrapped.expr) != targetRawIdent) {
                    return@any false
                }
                if (leaf in setOf("swap", "replace", "take")) return@any true
                val kt = emitter.scopeBuilder.resolveLocalKotlinName(targetRawIdent)
                val ty = kt?.let { emitter.currentTypedLocals[it] }
                ty != null && emitter.resolveNumericKind(ty.removeSuffix("?").trim()) != null
            }
        if (isScalarMutRefBorrow) {
            markMatched()
            return
        }
        super.visitExprCall(e)
    }
}

private class BindingSetMutationScanner(
    emitter: KotlinJ2KEmitter,
    private val rawBindings: Set<String>,
) : ScopedMutationAstScanner(emitter) {
    override fun matchesLhs(lhs: Expr): Boolean =
        emitter.extractAssignedRootIdents(lhs).any { it in rawBindings }

    override fun visitExprMethodCall(e: Expr.MethodCall) {
        if (matched) return
        if (emitter.singlePlainPathCleanIdent(e.receiver) in rawBindings &&
            e.method.cleanIdent() in setOf("take", "replace", "insert", "get_or_insert", "get_or_insert_with")
        ) {
            markMatched()
            return
        }
        super.visitExprMethodCall(e)
    }
}

private class ByValueSelfMutationScanner(
    emitter: KotlinJ2KEmitter,
) : ScopedMutationAstScanner(emitter, includeCompoundBinaryAssign = true) {
    private fun rootReferencesSelf(expr: Expr): Boolean {
        var cur: Expr = expr
        while (true) {
            cur =
                when (cur) {
                    is Expr.Paren -> cur.expr
                    is Expr.Group -> cur.expr
                    is Expr.Field -> cur.base
                    is Expr.Index -> cur.expr
                    is Expr.Unary -> if (cur.op is UnOp.Deref) cur.expr else return false
                    is Expr.Tuple -> return cur.elems.toList().any(::rootReferencesSelf)
                    is Expr.Path -> return cur.qself == null && cur.path.isIdent("self")
                    else -> return false
                }
        }
    }

    override fun matchesLhs(lhs: Expr): Boolean = rootReferencesSelf(lhs)

    override fun visitExprReference(e: Expr.Reference) {
        if (matched) return
        if (e.mutability != null && rootReferencesSelf(e.expr)) {
            markMatched()
            return
        }
        super.visitExprReference(e)
    }
}

internal fun KotlinJ2KEmitter.resolveMutSelfCopyableFields(selfTypeName: String?): List<String>? {
    val ownerBase =
        selfTypeName
            ?.removeSuffix("?")
            ?.trim()
            ?.headKotlinTypePath()
            ?.simpleKotlinTypeName() ?: return null
    if (ownerBase.isEmpty() || ownerBase in inspector.enumTypeNames || ownerBase in inspector.unitStructNames) return null
    return inspector.structFieldNamesByType[ownerBase]?.takeIf { it.isNotEmpty() }
}

internal fun KotlinJ2KEmitter.blockReassignsDirectSelf(
    block: Block,
    ignoreDerefSelf: Boolean = false,
): Boolean =
    DirectSelfReassignmentScanner(this, ignoreDerefSelf = ignoreDerefSelf).also { it.visitBlock(block) }.mutated

private fun KotlinJ2KEmitter.blockMutatesSelf(block: Block): Boolean =
    ByValueSelfMutationScanner(this).also { it.visitBlock(block) }.mutated

private fun KotlinJ2KEmitter.canCloneByValueMutSelfOwner(selfTypeName: String): Boolean {
    val ownerBase =
        selfTypeName
            .removeSuffix("?")
            .trim()
            .headKotlinTypePath()
            .simpleKotlinTypeName()
    if (ownerBase.isEmpty()) return false
    val fields = inspector.structFieldNamesByType[ownerBase] ?: return false
    if (fields.isEmpty()) return false
    return ownerBase in inspector.cloneDerivingTypes ||
        "clone" in inspector.instanceMethodsByType[ownerBase].orEmpty()
}

internal fun KotlinJ2KEmitter.computeReassignedParamShadows(
    sig: Signature,
    block: Block,
    innerIndent: String,
    selfTypeName: String? = null,
    hasWritableSliceReceiver: Boolean = false,
    emittedParamNames: List<String> = emptyList(),
): List<String> {
    val shadows = mutableListOf<String>()
    var paramIdx = 0
    for (arg in sig.inputs) {
        if (arg is FnArg.Receiver) {
            val ignoreDerefSelf =
                !hasWritableSliceReceiver &&
                    arg.kind is ReceiverKind.Reference &&
                    resolveMutSelfCopyableFields(selfTypeName) != null
            val isDirectSelfReassigned = blockReassignsDirectSelf(block, ignoreDerefSelf = ignoreDerefSelf)
            val isByValueMutSelf =
                !hasWritableSliceReceiver &&
                    arg.kind is ReceiverKind.Value &&
                    arg.mutability != null &&
                    sig.cleanFnName() != "clone" &&
                    selfTypeName != null &&
                    canCloneByValueMutSelfOwner(selfTypeName)
            val needsByValueClone = isByValueMutSelf && (isDirectSelfReassigned || blockMutatesSelf(block))
            if (hasWritableSliceReceiver || isDirectSelfReassigned || needsByValueClone) {
                val isVar = hasWritableSliceReceiver || isDirectSelfReassigned
                val shadowSelf = bindScopedValueIdent("self", arg.span(), mutable = isVar, baseKotlinName = "selfMut")
                if (selfTypeName != null) currentTypedLocals = currentTypedLocals + (shadowSelf to selfTypeName)
                val kw = if (isVar) "var" else "val"
                val binding =
                    when {
                        hasWritableSliceReceiver -> "by this"
                        needsByValueClone -> {
                            memberResolvedCloneCallCount++
                            "= this.clone()"
                        }
                        else -> "= this"
                    }
                shadows += "${innerIndent}$kw $shadowSelf $binding"
            }
            continue
        }
        if (arg is FnArg.Typed) {
            val rawParam = extractRawParamIdent(arg.patType.pat)
            if (rawParam != null && rawParam != "_") {
                val mutRefParamPromoted =
                    if (!headerContext.rawAbiMode &&
                        shouldUseAddressBackedMutableReference(arg.patType.ty, selfTypeName) &&
                        AddressableLocalUsageScanner(this, rawParam, selfTypeName).also { it.scan(block.stmts) }.mutRefTaken
                    ) {
                        val ktName = scopeBuilder.resolveLocalKotlinName(rawParam) ?: rustValueIdentToKotlin(rawParam)
                        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.MutRef")
                        val paramTy = renderType(arg.patType.ty, selfTypeName)
                        val hadNativeHandleImport = extraTypePathImports.any { it.endsWith(".NativeHandleTypeLayout") }
                        val layoutExpr = resolveRenderedTypeLayoutExpr(paramTy)
                        val storage = "${ktName}Storage"
                        currentAddressableLocals = currentAddressableLocals + (ktName to storage)
                        currentStackMutRefLocals = currentStackMutRefLocals + (ktName to storage)
                        if (layoutExpr.startsWith("NativeHandleTypeLayout")) {
                            if (!hadNativeHandleImport) {
                                extraTypePathImports.removeAll { it.endsWith(".NativeHandleTypeLayout") }
                            }
                            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.TypeLayout")
                            val slotName = "${ktName}Slot"
                            shadows += "${innerIndent}var $slotName = $ktName"
                            shadows +=
                                "${innerIndent}val $storage = MutRef(0L, object : TypeLayout<$paramTy> {\n" +
                                "$innerIndent    override val sizeBytes: Long get() = 8L\n" +
                                "$innerIndent    override val alignBytes: Long get() = 8L\n" +
                                "$innerIndent    override fun readNative(addr: Long): $paramTy = $slotName\n" +
                                "$innerIndent    override fun writeNative(addr: Long, value: $paramTy) { $slotName = value }\n" +
                                "$innerIndent})"
                        } else {
                            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.allocateNativeCell")
                            shadows += "${innerIndent}val $storage = MutRef(allocateNativeCell($ktName, $layoutExpr).rawAddress, $layoutExpr)"
                        }
                        true
                    } else {
                        false
                    }
                if (mutRefParamPromoted) {
                    // Promoted to an address-backed MutRef cell above.
                } else if (blockReassignsIdent(block, rawParam)) {
                    val ktName = scopeBuilder.resolveLocalKotlinName(rawParam) ?: rustValueIdentToKotlin(rawParam)
                    val shadowKt =
                        if (headerContext.isBatchCrateOutput) {
                            bindScopedValueIdent(rawParam, arg.patType.pat.span(), mutable = true, baseKotlinName = ktName)
                        } else {
                            ktName
                        }
                    if (shadowKt != ktName) {
                        currentTypedLocals[ktName]?.let { currentTypedLocals = currentTypedLocals + (shadowKt to it) }
                        if (ktName in currentNullableLocals) currentNullableLocals = currentNullableLocals + shadowKt
                        currentSourceParameterTypes = currentSourceParameterTypes + (shadowKt to arg.patType.ty)
                    }
                    val value = if (isWrittenArrayParameter(arg)) arrayParameterCopy(arg, ktName) else ktName
                    shadows += "${innerIndent}var $shadowKt = $value"
                } else if (isWrittenArrayParameter(arg)) {
                    shadows += writtenArrayParameterShadow(arg, rawParam, innerIndent)
                } else if (unwrapSynType(arg.patType.ty) is SynType.Array) {
                    val ktName = scopeBuilder.resolveLocalKotlinName(rawParam) ?: rustValueIdentToKotlin(rawParam)
                    val curTy = currentTypedLocals[ktName]?.trim()
                    if (curTy != null && curTy.startsWith("List<") && blockCallsInPlaceSliceMutator(block, rawParam)) {
                        val shadowKt =
                            if (headerContext.isBatchCrateOutput) {
                                bindScopedValueIdent(rawParam, arg.patType.pat.span(), mutable = false, baseKotlinName = ktName)
                            } else {
                                ktName
                            }
                        currentTypedLocals = currentTypedLocals + (shadowKt to "MutableList<${curTy.removePrefix("List<")}")
                        currentMutableListLocals = currentMutableListLocals + shadowKt
                        shadows += "${innerIndent}val $shadowKt = $ktName.toMutableList()"
                    }
                }
            } else if (rawParam == null) {
                appendDestructuredParamLines(
                    arg.patType.pat,
                    emittedParamNames.getOrNull(paramIdx) ?: extractParamName(arg.patType.pat, paramIdx),
                    innerIndent,
                    selfTypeName,
                    block,
                    shadows,
                    paramSynType = arg.patType.ty,
                )
            }
            paramIdx++
        }
    }
    return shadows
}

internal fun KotlinJ2KEmitter.blockReassignsIdent(block: Block, targetRawIdent: String): Boolean =
    IdentReassignmentScanner(this, targetRawIdent).also { it.visitBlock(block) }.mutated

private val IN_PLACE_SLICE_MUTATOR_METHODS =
    setOf("sort_by", "sort", "sort_unstable", "sort_unstable_by", "sort_by_key", "sort_unstable_by_key", "reverse", "swap", "rotate_left", "rotate_right")

private fun KotlinJ2KEmitter.blockCallsInPlaceSliceMutator(block: Block, targetRawIdent: String): Boolean {
    var found = false
    object : Visit() {
        override fun visitExprMethodCall(e: Expr.MethodCall) {
            if (found) return
            if (e.method.cleanIdent() in IN_PLACE_SLICE_MUTATOR_METHODS &&
                singlePlainPathCleanIdent(e.receiver) == targetRawIdent
            ) {
                found = true
                return
            }
            super.visitExprMethodCall(e)
        }
    }.visitBlock(block)
    return found
}

internal fun KotlinJ2KEmitter.exprMentionsControlFlowConstructor(expr: Expr): Boolean {
    var found = false
    object : Visit() {
        override fun visitPath(p: Path) {
            if (found) return
            val segs = p.segments.toList().map { it.cleanIdent() }
            if (segs.size >= 2 &&
                segs[segs.size - 2] == "ControlFlow" &&
                segs.last() in setOf("Break", "Continue", "from_try", "from_output", "from_residual")
            ) {
                found = true
                return
            }
            super.visitPath(p)
        }
    }.visitExpr(expr)
    return found
}

internal fun KotlinJ2KEmitter.exprReassignsIdent(expr: Expr, targetRawIdent: String): Boolean =
    IdentReassignmentScanner(this, targetRawIdent).also { it.visitExpr(expr) }.mutated

internal fun KotlinJ2KEmitter.stmtsReassignIdent(stmts: List<Stmt>, targetRawIdent: String): Boolean {
    val scanner = IdentReassignmentScanner(this, targetRawIdent)
    for (stmt in stmts) {
        scanner.visitStmt(stmt)
        if (scanner.mutated) return true
    }
    return false
}

internal fun KotlinJ2KEmitter.matchArmMutatesTupleVariantBinding(arm: Arm): Boolean {
    val pat = unwrapTransparentPat(armPattern(arm)) as? Pat.TupleStruct ?: return false
    if (isOptionSomeTupleStructPat(pat)) return false
    val elemList = pat.elems.toList()
    val rawBindings = elemList.mapNotNull(::extractRawParamIdent).filterTo(linkedSetOf()) { it != "_" }
    if (rawBindings.isEmpty()) return false
    return BindingSetMutationScanner(this, rawBindings).also { it.visitExpr(arm.body) }.mutated
}

internal fun KotlinJ2KEmitter.armBodyMutatesBinding(
    body: Expr,
    rawBinding: String,
): Boolean = BindingSetMutationScanner(this, setOf(rawBinding)).also { it.visitExpr(body) }.mutated

internal fun KotlinJ2KEmitter.extractAssignedRootIdent(lhs: Expr): String? =
    when (lhs) {
        is Expr.Path -> if (lhs.qself == null && lhs.path.segments.len() == 1) lhs.path.firstCleanIdent() else null
        is Expr.Paren -> extractAssignedRootIdent(lhs.expr)
        is Expr.Group -> extractAssignedRootIdent(lhs.expr)
        is Expr.Unary -> if (lhs.op is UnOp.Deref) extractAssignedRootIdent(lhs.expr) else null
        else -> null
    }

internal fun KotlinJ2KEmitter.extractAssignedRootIdents(lhs: Expr): Set<String> =
    when (lhs) {
        is Expr.Tuple -> lhs.elems.toList().flatMapTo(linkedSetOf()) { extractAssignedRootIdents(it) }
        is Expr.Paren -> extractAssignedRootIdents(lhs.expr)
        is Expr.Group -> extractAssignedRootIdents(lhs.expr)
        is Expr.Unary -> if (lhs.op is UnOp.Deref) extractAssignedRootIdents(lhs.expr) else emptySet()
        else -> extractAssignedRootIdent(lhs)?.let(::setOf).orEmpty()
    }

internal fun KotlinJ2KEmitter.isCompoundAssignOp(op: BinOp): Boolean =
    when (op) {
        is BinOp.AddAssign, is BinOp.SubAssign, is BinOp.MulAssign, is BinOp.DivAssign, is BinOp.RemAssign,
        is BinOp.BitXorAssign, is BinOp.BitAndAssign, is BinOp.BitOrAssign, is BinOp.ShlAssign, is BinOp.ShrAssign,
        -> true
        else -> false
    }

internal fun formatExtensionReceiverPrefix(selfTypeName: String): String {
    val trimmed = selfTypeName.trim()
    if (trimmed.isEmpty()) return ""
    if ("->" !in trimmed) return "$trimmed."
    var depth = 0
    var wrappedEntire = trimmed.startsWith("(") && trimmed.endsWith(")")
    if (wrappedEntire) {
        for (i in trimmed.indices) {
            when (trimmed[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0 && i < trimmed.lastIndex) {
                        wrappedEntire = false
                        break
                    }
                }
            }
        }
    }
    return if (wrappedEntire) "$trimmed." else "($trimmed)."
}

internal fun KotlinJ2KEmitter.computeReceiverSignatureKey(receiverPrefix: String): String =
    when {
        receiverPrefix.isEmpty() -> ""
        receiverPrefix.endsWith(".Companion.") ->
            receiverPrefix.removeSuffix(".Companion.").headKotlinTypePath() + ".Companion."
        else -> {
            val rawRecv = receiverPrefix.removeSuffix(".")
            erasedFunctionTypeSignatureKey(rawRecv)?.let { "$it." } ?: (rawRecv.headKotlinTypePath() + ".")
        }
    }

private fun erasedFunctionTypeSignatureKey(renderedType: String): String? {
    var cur = renderedType.trim()
    while (cur.length >= 2 && cur.startsWith("(") && cur.endsWith(")") && KotlinTokenWalker.hasOuterBalancedParens(cur)) {
        cur = cur.substring(1, cur.length - 1).trim()
    }
    var nullable = false
    if (cur.endsWith("?")) {
        val inner = cur.dropLast(1).trim()
        if (inner.startsWith("(") && inner.endsWith(")") && KotlinTokenWalker.hasOuterBalancedParens(inner)) {
            cur = inner.substring(1, inner.length - 1).trim()
            nullable = true
        }
    }
    var parenDepth = 0
    var bracketDepth = 0
    var angleDepth = 0
    var arrowIdx = -1
    var i = 0
    while (i + 1 < cur.length) {
        when (cur[i]) {
            '(' -> parenDepth++
            ')' -> parenDepth = (parenDepth - 1).coerceAtLeast(0)
            '[' -> bracketDepth++
            ']' -> bracketDepth = (bracketDepth - 1).coerceAtLeast(0)
            '<' -> angleDepth++
            '>' -> angleDepth = (angleDepth - 1).coerceAtLeast(0)
            '-' ->
                if (parenDepth == 0 && bracketDepth == 0 && angleDepth == 0 && cur[i + 1] == '>') {
                    arrowIdx = i
                    break
                }
        }
        i++
    }
    if (arrowIdx <= 0) return null
    val lhs = cur.substring(0, arrowIdx).trim()
    if (!lhs.endsWith(")")) return null
    val openParenIdx =
        run {
            var depth = 0
            var found = -1
            for (idx in lhs.lastIndex downTo 0) {
                when (lhs[idx]) {
                    ')' -> depth++
                    '(' -> {
                        depth--
                        if (depth == 0) {
                            found = idx
                            break
                        }
                    }
                }
            }
            found
        }
    if (openParenIdx < 0) return null
    val hasReceiver =
        if (openParenIdx == 0) {
            false
        } else if (lhs.substring(0, openParenIdx).trim().endsWith(".")) {
            true
        } else {
            return null
        }
    val paramsInner = lhs.substring(openParenIdx + 1, lhs.lastIndex).trim()
    val paramCount = if (paramsInner.isEmpty()) 0 else KotlinTokenWalker.splitTopLevelCommaList(paramsInner).size
    val totalArity = paramCount + if (hasReceiver) 1 else 0
    return if (nullable) "Function$totalArity?" else "Function$totalArity"
}

internal fun KotlinJ2KEmitter.eraseTypeForSignatureKey(renderedType: String): String {
    erasedFunctionTypeSignatureKey(renderedType)?.let { return it }
    val parsed = renderedType.asKotlinRenderedType() ?: return renderedType
    val base = parsed.headPath
    if (base in activeTypeParamNames) return "*"
    return if (base in KOTLIN_JVM_VALUE_TYPES && parsed.isNullable) "$base?" else base
}

internal fun KotlinJ2KEmitter.extractRawParamIdent(pat: Pat): String? =
    when (pat) {
        is Pat.Ident -> pat.ident.toString().removePrefix("r#")
        is Pat.Reference -> extractRawParamIdent(pat.pat)
        is Pat.TypeAscription -> extractRawParamIdent(pat.pat)
        is Pat.PatParen -> extractRawParamIdent(pat.pat)
        else -> null
    }

internal fun KotlinJ2KEmitter.mergeGenericParams(
    owner: Generics?,
    fnGenerics: Generics,
    includeOwnerParams: Boolean,
): List<GenericParam> {
    val fnList = fnGenerics.params.toList()
    if (!includeOwnerParams || owner == null) return fnList
    val ownerList = owner.params.toList()
    return if (ownerList.isEmpty()) fnList else ownerList + fnList
}

internal fun mergeGenericParamsWithImplBounds(
    base: List<GenericParam>,
    implGenerics: Generics?,
): List<GenericParam> {
    if (implGenerics == null) return base
    val implParams = implGenerics.params.toList()
    if (implParams.isEmpty()) return base
    val implBoundsByName = linkedMapOf<String, MutableList<TypeParamBound>>()
    for (gp in implParams) {
        if (gp is GenericParam.TypeParam) {
            val name = rustTypeIdentToKotlin(gp.ident.toString())
            implBoundsByName.getOrPut(name, ::mutableListOf).addAll(gp.bounds.toList())
        }
    }
    val seenTypeParamNames = hashSetOf<String>()
    val merged =
        base.map { gp ->
            if (gp is GenericParam.TypeParam) {
                val name = rustTypeIdentToKotlin(gp.ident.toString())
                seenTypeParamNames += name
                val extraBounds = implBoundsByName[name]
                if (!extraBounds.isNullOrEmpty()) {
                    val combined = TypeParamBoundList()
                    (gp.bounds.toList() + extraBounds)
                        .distinctBy { it.toTokenStream().toString() }
                        .forEach { combined.push(it) { Plus.default() } }
                    gp.copy(colonToken = gp.colonToken ?: Colon.default(), bounds = combined)
                } else {
                    gp
                }
            } else {
                gp
            }
        }
    val trailing =
        implParams.filter { gp ->
            gp !is GenericParam.TypeParam || rustTypeIdentToKotlin(gp.ident.toString()) !in seenTypeParamNames
        }
    return merged + trailing
}

internal fun KotlinJ2KEmitter.mergeGenerics(
    owner: Generics?,
    fnGenerics: Generics,
): Generics {
    val combinedParams = GenericParamList()
    for (gp in mergeGenericParams(owner, fnGenerics, includeOwnerParams = true)) {
        combinedParams.push(gp) { Comma.default() }
    }
    val templateWhere = owner?.whereClause ?: fnGenerics.whereClause
    val combinedWhere =
        if (templateWhere == null) {
            null
        } else {
            val preds = WherePredicateList()
            owner
                ?.whereClause
                ?.predicates
                ?.toList()
                .orEmpty()
                .forEach { preds.push(it) { Comma.default() } }
            fnGenerics.whereClause
                ?.predicates
                ?.toList()
                .orEmpty()
                .forEach { preds.push(it) { Comma.default() } }
            if (preds.isEmpty()) null else templateWhere.copy(predicates = preds)
        }
    return fnGenerics.copy(params = combinedParams, whereClause = combinedWhere)
}

internal fun KotlinJ2KEmitter.disambiguateName(baseName: String, scopeSignatures: MutableMap<String, Int>): String {
    val count = scopeSignatures[baseName] ?: 0
    scopeSignatures[baseName] = count + 1
    return if (count == 0) baseName else "${baseName}$count"
}

internal fun extractReturnSynType(output: ReturnType): SynType? =
    when (output) {
        is ReturnType.Default -> null
        is ReturnType.TypeReturn -> output.ty
    }

internal fun KotlinJ2KEmitter.extractParamName(pat: Pat, index: Int): String =
    when (pat) {
        is Pat.Ident -> rustValueIdentToKotlin(pat.ident.toString())
        is Pat.Reference -> extractParamName(pat.pat, index)
        is Pat.TypeAscription -> extractParamName(pat.pat, index)
        is Pat.Wild -> "arg$index"
        is Pat.Tuple -> "tupleArg$index"
        is Pat.TupleStruct -> "destructuredArg$index"
        is Pat.Struct -> "structArg$index"
        else -> "arg$index"
    }

private fun isSizedCollectionOrArrayKotlinType(renderedType: String): Boolean {
    val clean = renderedType.trim()
    return clean.endsWith("Array") ||
        clean.startsWith("List<") ||
        clean.startsWith("MutableList<") ||
        clean.startsWith("Array<")
}

/** The property of the receiver that holds the const parameter [rawConst] of `impl<const N: usize> Chunks<N>`. */
private fun KotlinJ2KEmitter.constHeldByReceiver(rawConst: String): String? {
    val path = (currentStandaloneImplSelfSynType?.let(::unwrapSynType) as? SynType.Path)?.path ?: return null
    val given = (path.segments.last()?.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
    val at = given.filter { it !is GenericArgument.LifetimeArg }.indexOfFirst { it.toTokenStream().toString().trim('{', '}', ' ') == rawConst }
    if (at < 0) return null
    val name = path.lastCleanIdent() ?: return null
    val declared =
        sameFileLayoutItems().filterIsInstance<Item.Struct>().singleOrNull { !itemHasDocOnlyCfg(it) && it.ident.cleanIdent() == name }
            ?: TranslationSession.crateInference.structNamed(name)
            ?: return null
    val parameter =
        declared.generics.params
            .toList()
            .filter { it !is GenericParam.LifetimeParam }
            .getOrNull(at)
    return (parameter as? GenericParam.ConstParam)?.let { rustValueIdentToKotlin(it.ident.cleanIdent()) }
}

internal fun renderSizedParamLengthExpr(
    paramName: String,
    paramRenderedType: String,
    targetConstType: String,
): String? {
    val cleanParamTy = paramRenderedType.trim()
    val intSizeExpr =
        when {
            isSizedCollectionOrArrayKotlinType(cleanParamTy) -> "$paramName.size"
            (cleanParamTy.startsWith("MutRef<") || cleanParamTy.startsWith("RustMutableReference<")) && cleanParamTy.endsWith(">") -> {
                val inner = cleanParamTy.substringAfter('<').removeSuffix(">").trim()
                if (isSizedCollectionOrArrayKotlinType(inner)) "$paramName.get().size" else null
            }
            else -> null
        } ?: return null
    return convertKotlinIntExprToScalarType(intSizeExpr, targetConstType.trim())
}

internal fun convertKotlinIntExprToScalarType(intExpr: String, targetKotlinType: String): String? =
    when (targetKotlinType.substringAfterLast('.')) {
        "Int" -> intExpr
        "Long" -> "$intExpr.toLong()"
        "UInt" -> "$intExpr.toUInt()"
        "ULong" -> "$intExpr.toULong()"
        "Short" -> "$intExpr.toShort()"
        "UShort" -> "$intExpr.toUShort()"
        "Byte" -> "$intExpr.toByte()"
        "UByte" -> "$intExpr.toUByte()"
        "Usize" -> if (intExpr.all { it.isDigit() }) "${intExpr}u.toUsize()" else "$intExpr.toUsize()"
        "Isize" -> "$intExpr.toIsize()"
        else -> null
    }
