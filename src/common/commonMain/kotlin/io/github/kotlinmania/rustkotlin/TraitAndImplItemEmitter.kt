package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.procmacro2.Span
import io.github.kotlinmania.rustkotlin.reused.starlark.AssignCount
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Fields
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
import io.github.kotlinmania.syn.PathSegmentList
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.ReceiverKind
import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.Safety
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitBoundModifiers
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.TypeParamBoundList
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.Visibility
import io.github.kotlinmania.syn.WhereClause
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.WherePredicateList
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.span
import io.github.kotlinmania.syn.token.Brace
import io.github.kotlinmania.syn.token.Colon
import io.github.kotlinmania.syn.token.Comma
import io.github.kotlinmania.syn.token.Paren
import io.github.kotlinmania.syn.token.PathSep
import io.github.kotlinmania.syn.token.Plus
import io.github.kotlinmania.syn.token.RArrow

private val KOTLIN_COMPANION_BUILTIN_TYPES: Set<String> =
    setOf(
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
        "Boolean",
        "String",
    )

private val CORE_ATOMIC_COMPANION_TYPES: Set<String> =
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
        "AtomicIsize",
        "AtomicUsize",
    )

internal fun KotlinJ2KEmitter.extractFnTraitSubstitutions(
    params: List<GenericParam>,
    whereClause: WhereClause?,
    selfTypeName: String?,
    intoSubstitutedOut: MutableSet<String>? = null,
): Map<String, String> {
    val fnTypeParams =
        params
            .mapNotNull { (it as? GenericParam.TypeParam)?.ident?.toString()?.let(::rustTypeIdentToKotlin) }
            .toSet()
    if (fnTypeParams.isEmpty()) return emptyMap()
    val result = linkedMapOf<String, String>()
    val allBoundsByTp = linkedMapOf<String, MutableList<TypeParamBound.Trait>>()
    fun inspectBounds(tpName: String, bounds: List<TypeParamBound>) {
        for (b in bounds) {
            if (b is TypeParamBound.Trait && b.maybe == null) {
                val lastSeg = b.path.segments.last() ?: continue
                val rawName = lastSeg.ident.toString()
                if ((rawName == "Fn" || rawName == "FnMut" || rawName == "FnOnce") &&
                    lastSeg.arguments is PathArguments.Parenthesized
                ) {
                    result[tpName] = renderPathAsType(b.path, selfTypeName)
                } else if (rawName !in IGNORED_TRAIT_BOUNDS) {
                    allBoundsByTp.getOrPut(tpName) { mutableListOf() }.add(b)
                }
            }
        }
    }
    for (gp in params) {
        if (gp is GenericParam.TypeParam) {
            inspectBounds(rustTypeIdentToKotlin(gp.ident.toString()), gp.bounds.toList())
        }
    }
    for (pred in whereClause?.predicates?.toList().orEmpty()) {
        if (pred is WherePredicate.TypePredicate) {
            val tpName = singleUnqualifiedPathIdent(unwrapSynType(pred.boundedTy))?.let(::rustTypeIdentToKotlin) ?: continue
            if (tpName in fnTypeParams) inspectBounds(tpName, pred.bounds.toList())
        }
    }
    if (result.isNotEmpty() && allBoundsByTp.isNotEmpty()) {
        val assocRewrites = linkedMapOf<String, String>()
        for ((boundedTp, bounds) in allBoundsByTp) {
            for (b in bounds) {
                val traitKt = b.path.lastKotlinTypeName() ?: continue
                val explicitAssocArgs =
                    (
                        b.path.segments
                            .toList()
                            .lastOrNull()
                            ?.arguments as? PathArguments.AngleBracketed
                    )?.args
                        ?.toList()
                        .orEmpty()
                        .filterIsInstance<GenericArgument.AssocTypeArg>()
                        .associate { rustTypeIdentToKotlin(it.assoc.ident.cleanIdent()) to renderType(it.assoc.ty, selfTypeName) }
                for (assocKt in lookupTraitDefaultlessAssocTypes(traitKt, b.path)) {
                    val target = explicitAssocArgs[assocKt] ?: assocKt
                    val projKey = "$boundedTp.$assocKt"
                    if (projKey !in assocRewrites) {
                        assocRewrites[projKey] = target
                    }
                }
            }
        }
        if (assocRewrites.isNotEmpty()) {
            for ((k, v) in result.entries.toList()) {
                var updated = v
                for ((fromProj, toTy) in assocRewrites) {
                    if (fromProj in updated) {
                        updated = Regex("""\b${Regex.escape(fromProj)}\b""").replace(updated, toTy)
                    }
                }
                if (updated != v) result[k] = updated
            }
        }
    }
    val convertibleTraits = setOf("Into", "AsRef", "Borrow").filterTo(hashSetOf()) { it !in inspector.declaredTypeNames }
    if (convertibleTraits.isNotEmpty()) {
        for ((tpName, allBounds) in allBoundsByTp) {
            val traitBounds = allBounds.filter { allBounds.size == 1 || it.path.lastCleanIdent() !in FMT_TRAIT_NAMES }
            if (tpName in result || traitBounds.size != 1) continue
            val lastSeg = traitBounds[0].path.segments.last() ?: continue
            if (lastSeg.ident.toString() !in convertibleTraits) continue
            val angleArgs = (lastSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList()
            val typeArgs = angleArgs?.filterIsInstance<GenericArgument.TypeArg>().orEmpty()
            if (typeArgs.size != 1) continue
            val targetRendered = renderType(typeArgs[0].type, selfTypeName).trim()
            if (targetRendered.isNotEmpty() &&
                KotlinTokenWalker(targetRendered).collectFilteredIdentifiers().none { it in fnTypeParams }
            ) {
                result[tpName] = targetRendered
                intoSubstitutedOut?.add(tpName)
            }
        }
    }
    return result
}

internal fun KotlinJ2KEmitter.extractDirectIteratorItemRenderedType(
    attachedImpls: List<Item.Impl>,
    traitRawName: String,
    selfTypeWithGenerics: String,
    requireOwnedSelf: Boolean,
): String? {
    for (impl in attachedImpls) {
        if (isDocOnlyCfgAttribute(impl.attrs)) continue
        if (requireOwnedSelf && unwrapSynType(impl.selfType) is SynType.Reference) continue
        val rawTrait = impl.traitPath?.path?.lastIdentText() ?: continue
        if (rawTrait != traitRawName) continue
        for (sub in impl.items) {
            if (sub is ImplItem.AssocType && sub.ident.toString() == "Item") {
                return renderType(sub.ty, selfTypeWithGenerics)
            }
        }
    }
    return null
}

internal data class IteratorSupertraitSpec(
    val itemType: String,
    val hasDoubleEnded: Boolean,
    val hasExactSize: Boolean,
)

internal fun KotlinJ2KEmitter.extractIteratorSupertraitSpec(
    bounds: List<TypeParamBound>,
    selfTypeName: String?,
): IteratorSupertraitSpec? {
    var sawIteratorFamily = false
    var hasDoubleEnded = false
    var hasExactSize = false
    var itemRendered: String? = null
    for (b in bounds) {
        if (b !is TypeParamBound.Trait || b.maybe != null) continue
        val lastSeg = b.path.segments.last() ?: continue
        val rawName = lastSeg.ident.toString()
        if (rawName in setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator")) {
            sawIteratorFamily = true
            if (rawName == "DoubleEndedIterator") hasDoubleEnded = true
            if (rawName == "ExactSizeIterator") hasExactSize = true
            val angle = lastSeg.arguments as? PathArguments.AngleBracketed
            if (angle != null && itemRendered == null) {
                for (ga in angle.args.toList()) {
                    if (ga is GenericArgument.AssocTypeArg && ga.assoc.ident.toString() == "Item") {
                        itemRendered = renderType(ga.assoc.ty, selfTypeName)
                    }
                }
            }
        }
    }
    if (!sawIteratorFamily || itemRendered == null) return null
    return IteratorSupertraitSpec(itemRendered, hasDoubleEnded, hasExactSize)
}

internal data class LocalSupertraitMemberSpecs(
    val methodNames: Set<String>,
    val abstractConstSpecs: Map<String, String>,
    val abstractReceiverlessFnNames: Set<String>,
    val methodArities: Set<Pair<String, Int>> = emptySet(),
)

internal fun KotlinJ2KEmitter.collectLocalSupertraitMemberSpecs(
    superTraits: List<String>,
    includeReceiverlessMethods: Boolean = false,
    ownerIsPublic: Boolean = true,
): LocalSupertraitMemberSpecs {
    val names = linkedSetOf<String>()
    val methodArities = linkedSetOf<Pair<String, Int>>()
    val abstractConsts = linkedMapOf<String, String>()
    val abstractReceiverlessFns = linkedSetOf<String>()
    val visitedTraits = hashSetOf<String>()
    fun visitTraitByBaseName(baseName: String, traitPath: Path? = null) {
        if (!visitedTraits.add(baseName)) return
        val simpleBase = baseName.substringAfterLast('.')
        if (simpleBase == "Error" && (baseName.endsWith(".core.error.Error") || "Error" !in inspector.declaredTraitsByName)) {
            names += listOf("source", "description", "cause", "provide")
            methodArities += listOf("source" to 0, "description" to 0, "cause" to 0, "provide" to 1)
            return
        }
        val traitDecl = lookupDeclaredTraitAst(baseName, traitPath)
        if (traitDecl == null) {
            // External `core` supertraits whose AST lives in another crate still require `override` on implementing classes.
            when (simpleBase) {
                "Iterator", "DoubleEndedIterator", "ExactSizeIterator", "FusedIterator", "TrustedLen" -> {
                    val iterPairs =
                        listOf(
                            "next" to 0,
                            "sizeHint" to 0,
                            "count" to 0,
                            "last" to 0,
                            "advanceBy" to 1,
                            "nth" to 1,
                            "min" to 0,
                            "max" to 0,
                            "fold" to 2,
                            "tryFold" to 2,
                            "nextChunk" to 0,
                            "iteratorGetUnchecked" to 1,
                        )
                    for ((m, a) in iterPairs) {
                        names += m
                        methodArities += m to a
                    }
                    if (simpleBase == "DoubleEndedIterator") {
                        for ((m, a) in listOf("nextBack" to 0, "advanceBackBy" to 1, "nthBack" to 1, "rfold" to 2, "tryRfold" to 2)) {
                            names += m
                            methodArities += m to a
                        }
                    }
                    if (simpleBase == "ExactSizeIterator") {
                        for ((m, a) in listOf("len" to 0, "isEmpty" to 0)) {
                            names += m
                            methodArities += m to a
                        }
                    }
                }
                "Clone" -> {
                    names += "clone"
                    methodArities += "clone" to 0
                }
                "Borrow" -> {
                    names += "borrow"
                    methodArities += "borrow" to 0
                }
                "BorrowMut" -> {
                    names += listOf("borrow", "borrowMut")
                    methodArities += listOf("borrow" to 0, "borrowMut" to 0)
                }
                "Allocator" -> {
                    val allocPairs =
                        listOf(
                            "allocate" to 1,
                            "allocateZeroed" to 1,
                            "deallocate" to 2,
                            "grow" to 3,
                            "growZeroed" to 3,
                            "shrink" to 3,
                            "byRef" to 0,
                        )
                    for ((m, a) in allocPairs) {
                        names += m
                        methodArities += m to a
                    }
                }
            }
            return
        }
        if (ownerIsPublic && renderVisibility(traitDecl.vis) != "public ") return
        for (tItem in traitDecl.items) {
            if (traitItemHasDocOnlyCfg(tItem)) continue
            when (tItem) {
                is TraitItem.Const -> {
                    val constKt = rustConstIdentToKotlin(tItem.ident.toString())
                    if (constKt !in abstractConsts) {
                        abstractConsts[constKt] = baseName
                    }
                }
                is TraitItem.Fn -> {
                    val fnKt = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
                    val typedArity = tItem.sig.inputs.count { it is FnArg.Typed }
                    if (tItem.sig.inputs.firstOrNull() is FnArg.Receiver) {
                        names += fnKt
                        methodArities += fnKt to typedArity
                    } else {
                        if (includeReceiverlessMethods) {
                            names += fnKt
                            methodArities += fnKt to typedArity
                        }
                        abstractReceiverlessFns += fnKt
                    }
                }
                else -> {}
            }
        }
        extractIteratorSupertraitSpec(traitDecl.supertraits.toList(), null)?.let { iterSpec ->
            names += "next"
            methodArities += "next" to 0
            if (iterSpec.hasDoubleEnded) {
                names += "nextBack"
                methodArities += "nextBack" to 0
            }
            if (iterSpec.hasExactSize) {
                names += "len"
                methodArities += "len" to 0
            }
        }
        for (bound in traitDecl.supertraits) {
            val boundPath = (bound as? TypeParamBound.Trait)?.path ?: continue
            if (isImplicitStdlibSupertraitPath(boundPath)) continue
            val boundBase = boundPath.lastKotlinTypeName() ?: continue
            visitTraitByBaseName(boundBase, boundPath)
        }
    }
    for (st in superTraits) visitTraitByBaseName(st.headKotlinTypePath())
    return LocalSupertraitMemberSpecs(names, abstractConsts, abstractReceiverlessFns, methodArities)
}

internal fun KotlinJ2KEmitter.collectLocalSupertraitMethodNames(
    superTraits: List<String>,
    includeReceiverlessMethods: Boolean = false,
    ownerIsPublic: Boolean = true,
): Set<String> =
    collectLocalSupertraitMemberSpecs(
        superTraits = superTraits,
        includeReceiverlessMethods = includeReceiverlessMethods,
        ownerIsPublic = ownerIsPublic,
    ).methodNames

private fun KotlinJ2KEmitter.collectLocalTraitAndSupertraitFnRawNames(traitDecl: Item.Trait): Set<String> {
    val rawNames = linkedSetOf<String>()
    val visited = hashSetOf<String>()
    fun visitDecl(decl: Item.Trait) {
        if (!visited.add(rustTypeIdentToKotlin(decl.ident.toString()))) return
        for (tItem in decl.items) {
            if (!traitItemHasDocOnlyCfg(tItem) && tItem is TraitItem.Fn) {
                rawNames += tItem.sig.cleanFnName()
            }
        }
        for (bound in decl.supertraits) {
            val boundPath = (bound as? TypeParamBound.Trait)?.path ?: continue
            val boundKt = boundPath.lastKotlinTypeName() ?: continue
            lookupDeclaredTraitAst(boundKt, boundPath)?.let(::visitDecl)
        }
    }
    visitDecl(traitDecl)
    return rawNames
}

private val CORE_OPS_OUTPUT_TRAIT_NAMES: Set<String>
    get() = activeRules().words("coreOpsOutputAssocTraits")

internal fun KotlinJ2KEmitter.renderSharedBorrowDefaultOverrides(
    impls: List<Item.Impl>,
    superTraits: List<String>,
    ownerType: String,
    indent: String,
): List<String> {
    if (superTraits.size < 2) return emptyList()
    val supertraitNames = superTraits.mapTo(hashSetOf()) { it.simpleKotlinTypeName() }
    val declaredMethods =
        impls
            .flatMap { it.items.filterIsInstance<ImplItem.Fn>() }
            .filter { it.sig.inputs.size == 1 && it.sig.hasSelfReceiver() && !implItemHasDocOnlyCfg(it) }
            .mapTo(hashSetOf()) { rustFunctionIdentToKotlin(it.sig.cleanFnName()) }
    val contracts =
        impls
            .filterNot { isDocOnlyCfgAttribute(it.attrs) }
            .mapNotNull { impl ->
                val path = impl.traitPath?.path ?: return@mapNotNull null
                val leaf = path.lastCleanIdent() ?: return@mapNotNull null
                val name = rustTypeIdentToKotlin(leaf)
                if (name !in supertraitNames) return@mapNotNull null
                val qualified =
                    if (path.segments.size == 1) {
                        scopeBuilder.resolveModuleBinding(leaf)?.takeUnless { it.isModuleImport }?.importedPath
                    } else {
                        resolveKotlinImportPath(path.cleanIdentStrings(), forceTypeLeaf = true)
                    }
                val dependency = qualified?.let(::lookupRustPathDependencyAbi)
                if (dependency != null) {
                    val (namespace, abi) = dependency
                    CrateTraitAstRegistry.lookup(abi.traitRegistryKey)[qualified.removePrefix("$namespace.")]
                } else {
                    lookupDeclaredTraitAst(name, path)
                }
            }.distinct()
    if (contracts.size < 2) return emptyList()

    return contracts
        .flatMap { it.items.filterIsInstance<TraitItem.Fn>() }
        .filter { method ->
            method.sig.inputs.size == 1 && method.sig.hasSelfReceiver() && !traitItemHasDocOnlyCfg(method)
        }.groupBy { rustFunctionIdentToKotlin(it.sig.cleanFnName()) }
        .mapNotNull { (name, methods) ->
            if (name in declaredMethods || methods.size < 2 || !methods.all(::returnsMutableSelfBorrow)) return@mapNotNull null
            "${indent}public override fun $name(): $ownerType = this"
        }
}

private fun returnsMutableSelfBorrow(method: TraitItem.Fn): Boolean {
    val receiver = (method.sig.inputs.firstOrNull() as? FnArg.Receiver)?.kind as? ReceiverKind.Reference ?: return false
    val result = extractReturnSynType(method.sig.output)?.let(::unwrapSynType) as? SynType.Reference ?: return false
    val returned = (method.default?.stmts?.singleOrNull() as? Stmt.ExprStmt)?.expr as? Expr.Path ?: return false
    return receiver.mutability != null && result.mutability != null && result.elem.unqualifiedPath()?.isIdent("Self") == true &&
        returned.qself == null && returned.path.isIdent("self")
}

internal fun KotlinJ2KEmitter.renderDistinctSuperTraits(
    attachedImpls: List<Item.Impl>,
    selfTypeWithGenerics: String,
    ownerIsPublic: Boolean = true,
): List<String> {
    val seenInterfaces = hashSetOf<String>()
    val result = mutableListOf<String>()
    val selfBase = selfTypeWithGenerics.headKotlinTypePath()
    val ownerAssocByName =
        buildMap {
            for (candidate in attachedImpls) {
                if (isDocOnlyCfgAttribute(candidate.attrs)) continue
                for (assoc in candidate.items.filterIsInstance<ImplItem.AssocType>()) {
                    val assocKt = rustTypeIdentToKotlin(assoc.ident.toString())
                    if (assocKt !in this) put(assocKt, renderType(assoc.ty, selfTypeWithGenerics))
                }
            }
        }
    val inherentMethodReturnByNameArity =
        buildMap<Pair<String, Int>, String> {
            for (candidate in attachedImpls) {
                if (candidate.traitPath != null || isDocOnlyCfgAttribute(candidate.attrs)) continue
                for (fn in candidate.items.filterIsInstance<ImplItem.Fn>()) {
                    if (implItemHasDocOnlyCfg(fn) || !fn.sig.hasSelfReceiver()) continue
                    val ktName = rustMethodIdentToKotlin(fn.sig.cleanFnName())
                    val paramCount =
                        fn.sig.inputs
                            .toList()
                            .count { it is FnArg.Typed }
                    val retTy = extractReturnSynType(fn.sig.output)?.let { renderType(it, selfTypeWithGenerics).trim() } ?: "Unit"
                    getOrPut(ktName to paramCount) { retTy }
                }
            }
        }
    for (impl in attachedImpls) {
        if (isDocOnlyCfgAttribute(impl.attrs)) continue
        val path = impl.traitPath?.path ?: continue
        val rawTrait = path.lastIdentText() ?: continue
        if (rawTrait in IGNORED_TRAIT_BOUNDS || isImplicitStdlibSupertraitPath(path) || isSealedMarkerPath(path)) continue
        if (rawTrait == "Extend" && !hasCrateDeclaredTrait("Extend")) continue
        val hasInherentReturnCollision =
            impl.items.filterIsInstance<ImplItem.Fn>().any { fn ->
                if (implItemHasDocOnlyCfg(fn) || !fn.sig.hasSelfReceiver()) return@any false
                val ktName = rustMethodIdentToKotlin(fn.sig.cleanFnName())
                val paramCount =
                    fn.sig.inputs
                        .toList()
                        .count { it is FnArg.Typed }
                val inherentRet = inherentMethodReturnByNameArity[ktName to paramCount] ?: return@any false
                val traitRet = extractReturnSynType(fn.sig.output)?.let { renderType(it, selfTypeWithGenerics).trim() } ?: "Unit"
                inherentRet != traitRet && traitRet != "Self"
            }
        if (hasInherentReturnCollision) continue
        val rendered =
            withBoundedTypeScope(boundedType = selfTypeWithGenerics, suppressAssocs = true, allowStarSelfProjection = false) {
                renderPathAsType(path, selfTypeName = selfTypeWithGenerics)
            }
        val baseIface = rendered.headKotlinTypePath()
        if (baseIface.isEmpty() || baseIface == selfBase || rendered.contains("->")) continue
        if (ownerIsPublic) {
            val traitDecl = lookupDeclaredTraitAst(baseIface, path)
            if (traitDecl != null && renderVisibility(traitDecl.vis) != "public ") continue
        }
        if (!seenInterfaces.add(baseIface)) continue
        val isFnTrait = baseIface in setOf("Fn", "FnMut", "FnOnce")
        val assocNames =
            lookupTraitDefaultlessAssocTypes(baseIface, path).ifEmpty {
                if (baseIface !in inspector.declaredTypeNames && (baseIface in CORE_OPS_OUTPUT_TRAIT_NAMES || isFnTrait)) {
                    listOf("Output")
                } else {
                    emptyList()
                }
            }
        val existingArgCount =
            if (rendered.endsWith(">") && '<' in rendered) {
                KotlinTokenWalker
                    .splitTopLevelCommaList(rendered.substringAfter('<').substringBeforeLast('>'))
                    .count { it.isNotBlank() }
            } else {
                0
            }
        val binaryOpsRhsCount =
            if (baseIface !in inspector.declaredTypeNames && (baseIface in CORE_OPS_BINARY_TRAITS || isFnTrait)) 1 else 0
        val expectedArgCountWithAssocs = (if (isSelfParameterizedTraitName(baseIface)) 1 else 0) + binaryOpsRhsCount + assocNames.size
        result +=
            if (assocNames.isNotEmpty() && existingArgCount < expectedArgCountWithAssocs) {
                val implAssocByName =
                    impl.items.filterIsInstance<ImplItem.AssocType>().associate {
                        rustTypeIdentToKotlin(it.ident.toString()) to renderType(it.ty, selfTypeWithGenerics)
                    }
                val effectiveAssocByName = ownerAssocByName + implAssocByName
                val assocArgs = assocNames.joinToString(", ") { effectiveAssocByName[it] ?: "Any" }
                if (rendered.endsWith(">")) "${rendered.dropLast(1)}, $assocArgs>" else "$rendered<$assocArgs>"
            } else {
                rendered
            }
    }
    return result
}

internal fun KotlinJ2KEmitter.structImplsMutateField(attachedImpls: List<Item.Impl>, rawFieldIdent: String): Boolean {
    val visitor =
        object : SynPathPredicateVisitor() {
            override fun visitExprMethodCall(e: Expr.MethodCall) {
                if (e.method.toString() in MUTATING_VEC_METHODS) {
                    val recv = e.receiver
                    if (recv is Expr.Field &&
                        recv.base is Expr.Path &&
                        (recv.base as Expr.Path).path.isIdent("self") &&
                        recv.member is Member.Named &&
                        (recv.member as Member.Named).ident.cleanIdent() == rawFieldIdent
                    ) {
                        markMatched()
                        return
                    }
                }
                super.visitExprMethodCall(e)
            }
        }
    for (impl in attachedImpls) {
        visitor.visitItemImpl(impl)
        if (visitor.matched) return true
    }
    return false
}

internal fun KotlinJ2KEmitter.buildTupleStructAliasProperties(
    fields: Fields,
    selfTypeName: String,
    memberIndent: String,
): List<String> {
    if (fields !is Fields.Unnamed) return emptyList()
    val list = fields.fields.unnamed.toList()
    if (list.size != 1) return emptyList()
    val fType = renderType(list[0].ty, selfTypeName)
    return listOf(
        "${memberIndent}public var field0: $fType\n" +
            "$memberIndent    get() = value\n" +
            "$memberIndent    set(v) {\n" +
            "$memberIndent        value = v\n" +
            "$memberIndent    }",
    )
}

/**
 * Shared `ImplItem` dispatcher across both attached class `impl` blocks and standalone top-level `impl` blocks.
 */
private class ImplBlockMemberEmitter(
    private val emitter: KotlinJ2KEmitter,
    private val selfTypeName: String,
    private val ownerGenerics: Generics,
    private val implGenerics: Generics,
    private val indent: String,
    private val isLocalItem: Boolean,
    private val asTopLevelExtension: Boolean,
    private val routeStaticsAndConstsToCompanion: Boolean,
    private val instanceMembers: MutableList<String>,
    private val instanceSignatures: MutableMap<String, Int>,
    private val companionMembers: MutableList<String> = instanceMembers,
    private val companionSignatures: MutableMap<String, Int> = instanceSignatures,
    private val writableSliceReceivers: Set<String> = emptySet(),
    private val localStaticMembersOut: MutableList<String>? = null,
    private val localOuterIndent: String = indent,
    private val localStaticSignatures: MutableMap<String, Int> = linkedMapOf(),
) {
    fun emitItems(items: Iterable<ImplItem>) {
        val companionIndent = if (routeStaticsAndConstsToCompanion) "$indent    " else indent
        for (implItem in items) {
            if (implItemHasDocOnlyCfg(implItem)) continue
            when (implItem) {
                is ImplItem.Const -> {
                    val targetList = if (routeStaticsAndConstsToCompanion) companionMembers else instanceMembers
                    val targetSigs = if (routeStaticsAndConstsToCompanion) companionSignatures else instanceSignatures
                    val standaloneTraitPath = emitter.currentStandaloneImplTraitPath
                    val blanketSelfParam =
                        emitter.blanketTypeParamImplSelfParam(
                            traitPath = standaloneTraitPath,
                            selfType = emitter.currentStandaloneImplSelfSynType,
                            implGenerics = implGenerics,
                        )
                    if (standaloneTraitPath != null && blanketSelfParam != null && !routeStaticsAndConstsToCompanion) {
                        val traitKt = rustTypeIdentToKotlin(standaloneTraitPath.lastCleanIdent().orEmpty())
                        val constRaw = implItem.ident.cleanIdent()
                        val blanketSpec =
                            BlanketTraitConstSpec(
                                traitPath = standaloneTraitPath,
                                traitKt = traitKt,
                                selfTypeParamKt = blanketSelfParam,
                                implGenerics = implGenerics,
                                implConst = implItem,
                                constRaw = constRaw,
                                helperFnName = blanketTraitConstHelperFnName(traitKt, constRaw),
                            )
                        val renderedHelper =
                            emitter.renderBlanketImplConstHelperFn(
                                spec = blanketSpec,
                                indent = indent,
                                scopeSignatures = targetSigs,
                                isLocalItem = isLocalItem,
                            )
                        if (renderedHelper.isNotBlank()) targetList += renderedHelper
                        continue
                    }
                    if (asTopLevelExtension && !routeStaticsAndConstsToCompanion) {
                        val implGenericRawNames =
                            implGenerics.params
                                .toList()
                                .mapNotNull { gp ->
                                    when (gp) {
                                        is GenericParam.TypeParam -> gp.ident.cleanIdent()
                                        is GenericParam.ConstParam -> gp.ident.cleanIdent()
                                        else -> null
                                    }
                                }.toSet()
                        val mentionsSelf =
                            synNodeMentionsRawIdent("Self") { v ->
                                v.visitType(implItem.ty)
                                v.visitExpr(implItem.expr)
                            }
                        val referencesImplGeneric =
                            implGenericRawNames.isNotEmpty() &&
                                implGenericRawNames.any { rawName ->
                                    synNodeMentionsRawIdent(rawName) { v ->
                                        if (mentionsSelf) {
                                            emitter.currentStandaloneImplSelfSynType?.let { v.visitType(it) }
                                        }
                                        v.visitType(implItem.ty)
                                        v.visitExpr(implItem.expr)
                                    }
                                }
                        if (referencesImplGeneric || "->" in selfTypeName || selfTypeName in emitter.activeTypeParamNames) {
                            continue
                        }
                        val selfOwnerHead = selfTypeName.headKotlinTypePath()
                        val isExternalCoreAtomic =
                            selfOwnerHead in CORE_ATOMIC_COMPANION_TYPES &&
                                selfOwnerHead !in emitter.inspector.declaredTypeNames &&
                                "core" in emitter.headerContext.crateNamespaces
                        val isDeclaredCompanionType =
                            selfOwnerHead in emitter.inspector.declaredTypeNames &&
                                selfOwnerHead !in emitter.inspector.declaredTraitsByName &&
                                selfOwnerHead !in emitter.inspector.typeAliasTargets
                        if (!isLocalItem &&
                            (
                                selfOwnerHead in KOTLIN_COMPANION_BUILTIN_TYPES ||
                                    selfOwnerHead == "Unit" ||
                                    isExternalCoreAtomic ||
                                    isDeclaredCompanionType
                            )
                        ) {
                            if (isExternalCoreAtomic) {
                                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                                val extAtomicPkg =
                                    emitter.headerContext.externalCrateSymbolPackages["core"]
                                        ?.get(selfOwnerHead)
                                        ?.firstOrNull()
                                        ?: "$coreNs.sync.atomic"
                                CoreIntrinsicLowering.registerCoreImport(emitter, "$extAtomicPkg.$selfOwnerHead")
                            }
                            val receiver = if (selfOwnerHead == "Unit") "Unit" else "$selfOwnerHead.Companion"
                            val constName = rustConstIdentToKotlin(implItem.ident.toString())
                            val sigKey = "$receiver.$constName"
                            if (sigKey in targetSigs) continue
                            val renderedExt =
                                emitter.renderBuiltinCompanionExtensionConst(
                                    item = implItem,
                                    indent = companionIndent,
                                    selfTypeName = selfTypeName,
                                    receiver = receiver,
                                    constName = constName,
                                    isLocalItem = isLocalItem,
                                )
                            if (renderedExt.isNotBlank()) {
                                targetSigs[sigKey] = 1
                                targetList += renderedExt
                            }
                            continue
                        }
                    }
                    val attachedTraitBase = emitter.currentAttachedImplTraitPath?.lastCleanIdent()?.let(::rustTypeIdentToKotlin)
                    val constKtName = rustConstIdentToKotlin(implItem.ident.toString())
                    val isDirectInstanceOverride =
                        !routeStaticsAndConstsToCompanion &&
                            !asTopLevelExtension &&
                            attachedTraitBase != null &&
                            attachedTraitBase in emitter.currentAttachedStructSuperTraitBaseNames &&
                            constKtName in emitter.currentStructAbstractConstSpecs
                    val implGenericTypeParams =
                        if (routeStaticsAndConstsToCompanion && !asTopLevelExtension) {
                            implGenerics.params
                                .toList()
                                .filterIsInstance<GenericParam.TypeParam>()
                        } else {
                            emptyList()
                        }
                    val referencesImplTypeParam =
                        implGenericTypeParams.any { tp ->
                            synNodeMentionsRawIdent(tp.ident.cleanIdent()) { v ->
                                v.visitType(implItem.ty)
                                v.visitExpr(implItem.expr)
                            }
                        }
                    val renderedConst =
                        if (referencesImplTypeParam) {
                            emitter.renderGenericCompanionConstAsFn(
                                item = implItem,
                                implGenerics = implGenerics,
                                indent = companionIndent,
                                selfTypeName = selfTypeName,
                                scopeSignatures = targetSigs,
                                isLocalItem = isLocalItem,
                            )
                        } else {
                            emitter.renderImplItemConst(
                                item = implItem,
                                indent = companionIndent,
                                selfTypeName = selfTypeName,
                                scopeSignatures = targetSigs,
                                isLocalItem = isLocalItem,
                                isOverride = isDirectInstanceOverride,
                            )
                        }
                    targetList += renderedConst
                    if (routeStaticsAndConstsToCompanion &&
                        !asTopLevelExtension &&
                        renderedConst.isNotBlank() &&
                        attachedTraitBase != null &&
                        attachedTraitBase in emitter.currentAttachedStructSuperTraitBaseNames
                    ) {
                        val emittedConstName =
                            renderedConst
                                .lineSequence()
                                .lastOrNull { "val " in it }
                                ?.substringAfter("val ")
                                ?.substringBefore(':')
                                ?.trim()
                                ?: constKtName
                        if (emittedConstName == constKtName &&
                            (
                                constKtName in emitter.currentStructAbstractConstSpecs ||
                                    "$attachedTraitBase.$constKtName" in emitter.headerContext.externalTraitConstTypes
                            ) &&
                            constKtName !in instanceSignatures &&
                            "$constKtName()" !in instanceSignatures
                        ) {
                            val overrideTy = emitter.renderType(implItem.ty, selfTypeName)
                            instanceSignatures[constKtName] = 1
                            instanceMembers += "${indent}public override val $constKtName: $overrideTy\n$indent    get() = Companion.$constKtName"
                        }
                    }
                }
                is ImplItem.Fn -> {
                    val hasReceiver = implItem.sig.inputs.firstOrNull() is FnArg.Receiver
                    val toLocalStatic = !hasReceiver && localStaticMembersOut != null
                    val toCompanion = !hasReceiver && routeStaticsAndConstsToCompanion
                    val localStaticOverride =
                        if (toLocalStatic) {
                            localStructStaticFnName(selfTypeName.headKotlinTypePath(), rustMethodIdentToKotlin(implItem.sig.cleanFnName()))
                        } else {
                            null
                        }
                    val rendered =
                        emitter.renderImplItemFn(
                            item = implItem,
                            indent =
                                if (toLocalStatic) {
                                    localOuterIndent
                                } else if (toCompanion) {
                                    companionIndent
                                } else {
                                    indent
                                },
                            selfTypeName = selfTypeName,
                            ownerGenerics = ownerGenerics,
                            implGenerics = implGenerics,
                            scopeSignatures =
                                if (toLocalStatic) {
                                    localStaticSignatures
                                } else if (toCompanion) {
                                    companionSignatures
                                } else {
                                    instanceSignatures
                                },
                            asTopLevelExtension = asTopLevelExtension,
                            isCompanionMember = toCompanion || toLocalStatic,
                            isLocalItem = isLocalItem || toLocalStatic,
                            companionBridgeMembersOut = if (toCompanion && !asTopLevelExtension) instanceMembers else null,
                            companionBridgeInstanceSignatures = if (toCompanion && !asTopLevelExtension) instanceSignatures else null,
                            companionBridgeIndent = indent,
                            hasWritableSliceReceiver = implItem.sig.cleanFnName() in writableSliceReceivers,
                            localStaticFnNameOverride = localStaticOverride,
                        )
                    if (rendered.isNotBlank()) {
                        when {
                            toLocalStatic -> localStaticMembersOut.add(rendered)
                            toCompanion -> companionMembers += rendered
                            else -> instanceMembers += rendered
                        }
                    }
                }
                is ImplItem.Macro -> {
                    instanceMembers +=
                        emitter.renderImplOrTraitMacroMembers(
                            mac = implItem.mac,
                            indent = indent,
                            selfTypeName = selfTypeName,
                            ownerGenerics = ownerGenerics,
                            scopeSignatures = instanceSignatures,
                            asTopLevelExtension = asTopLevelExtension,
                            isInterface = false,
                            isLocalItem = isLocalItem,
                        )
                }
                is ImplItem.AssocType, is ImplItem.Verbatim -> {}
            }
        }
        val attachedTraitPath = emitter.currentAttachedImplTraitPath
        val attachedTraitBase = attachedTraitPath?.lastCleanIdent()?.let(::rustTypeIdentToKotlin)
        if (routeStaticsAndConstsToCompanion && !asTopLevelExtension && attachedTraitBase != null) {
            val traitDecl = emitter.lookupDeclaredTraitAst(attachedTraitBase, attachedTraitPath)
            if (traitDecl != null) {
                for (tItem in traitDecl.items) {
                    if (tItem !is TraitItem.Const || traitItemHasDocOnlyCfg(tItem)) continue
                    val defaultExpr = tItem.default?.expr ?: continue
                    val constKtName = rustConstIdentToKotlin(tItem.ident.toString())
                    if (constKtName in companionSignatures) continue
                    val tyRendered = emitter.renderType(tItem.ty, selfTypeName)
                    val exprRendered = emitter.renderExpr(defaultExpr, companionIndent, selfTypeName)
                    companionSignatures[constKtName] = 1
                    companionMembers += "${companionIndent}public val $constKtName: $tyRendered = $exprRendered"
                }
            }
        }
    }
}

internal fun KotlinJ2KEmitter.renderAttachedImplMembers(
    typeName: String,
    ownerGenerics: Generics,
    attachedImpls: List<Item.Impl>,
    indent: String,
    extraProperties: List<String> = emptyList(),
    extraMembers: List<String> = emptyList(),
    extraCompanionMembers: List<String> = emptyList(),
    isLocalClass: Boolean = false,
    structFieldNames: Set<String> = emptySet(),
    isObjectOwner: Boolean = false,
    emitEmptyCompanion: Boolean = false,
    isFinalClass: Boolean = false,
    isEnumClass: Boolean = false,
    isDataClass: Boolean = false,
    isSealedClass: Boolean = false,
    isSimpleSealedEnum: Boolean = false,
    localStaticMembersOut: MutableList<String>? = null,
    localOuterIndent: String = indent,
): String {
    val prevObjectOwner = currentAttachedImplIsObjectOwner
    val prevFinalClass = currentAttachedImplIsFinalClass
    currentAttachedImplIsObjectOwner = isObjectOwner
    currentAttachedImplIsFinalClass = isFinalClass
    try {
        val instanceMembers = mutableListOf<String>()
        val companionMembers = mutableListOf<String>()
        val instanceSignatures = linkedMapOf<String, Int>()
        val companionSignatures = linkedMapOf<String, Int>()
        val localStaticSignatures = linkedMapOf<String, Int>()
        val routeToCompanion = !isLocalClass && !isObjectOwner

        if (headerContext.rawAbiMode || headerContext.finalClasses) {
            for (fName in structFieldNames) instanceSignatures["$fName()"] = 1
        }
        instanceMembers.addAll(extraProperties)
        instanceMembers.addAll(extraMembers)
        if (routeToCompanion) {
            companionMembers.addAll(extraCompanionMembers)
        } else if (isObjectOwner && extraCompanionMembers.isNotEmpty()) {
            instanceMembers.addAll(extraCompanionMembers)
        }
        if (extraMembers.any { it.contains("fun hashCode(): Int") }) instanceSignatures["hashCode()"] = 1
        if (extraMembers.any { it.contains("fun equals(other: Any?): Boolean") }) instanceSignatures["equals(Any?)"] = 1
        if (extraMembers.any { it.contains("fun toString(): String") }) instanceSignatures["toString()"] = 1

        val ownerFallbackAssocTypes =
            buildMap<String, SynType> {
                for (impl in attachedImpls) {
                    if (isDocOnlyCfgAttribute(impl.attrs)) continue
                    for (implItem in impl.items) {
                        if (implItem is ImplItem.AssocType) {
                            val assocName = implItem.ident.toString()
                            if (!containsKey(assocName)) put(assocName, implItem.ty)
                        }
                    }
                }
            }

        val ownerBaseName = typeName.headKotlinTypePath()
        for (impl in attachedImpls) {
            if (isDocOnlyCfgAttribute(impl.attrs)) continue
            val implComments = (renderLeadingTrivia(impl, indent) + renderKDocFromAttributes(impl.attrs, indent)).trimEnd()
            val instStart = instanceMembers.size
            val compStart = companionMembers.size
            val prevAssocTypes = currentImplAssocTypes
            val prevAttachedTraitPath = currentAttachedImplTraitPath
            val prevAttachedSelfSynTy = currentAttachedImplSelfSynType
            val prevAttachedIsRefSelf = currentAttachedImplIsRefSelf
            val prevSubst = substitutedTypeParamTypes
            currentAttachedImplTraitPath = impl.traitPath?.path
            currentAttachedImplSelfSynType = impl.selfType
            currentAttachedImplIsRefSelf = unwrapSynType(impl.selfType) is SynType.Reference
            val selfPath = (unwrapSynType(impl.selfType) as? SynType.Path)?.takeIf { it.qself == null && it.path.segments.len() == 1 }?.path
            val selfPathParam = selfPath?.firstKotlinTypeName()
            val omittedDefaults =
                if (impl.traitPath == null) extractOmittedOwnerDefaultTypeArgs(impl.selfType, ownerGenerics) else emptyMap()
            val renderedOmittedDefaults = omittedDefaults.mapValues { (_, synTy) -> renderType(synTy, selfTypeName = typeName) }
            val effectiveSelfTypeName =
                if (renderedOmittedDefaults.isNotEmpty()) {
                    val ltIdx = typeName.indexOf('<')
                    if (ltIdx > 0 && typeName.endsWith(">")) {
                        val base = typeName.substring(0, ltIdx)
                        val specializedArgs =
                            KotlinTokenWalker
                                .splitTopLevelCommaList(typeName.substring(ltIdx + 1, typeName.length - 1))
                                .map { arg ->
                                    val trimmed = arg.trim()
                                    renderedOmittedDefaults[trimmed] ?: trimmed
                                }
                        "$base<${specializedArgs.joinToString(", ")}>"
                    } else {
                        typeName
                    }
                } else {
                    typeName
                }
            if (selfPathParam != null && selfPathParam != ownerBaseName && selfPathParam in collectGenericTypeParamNames(impl.generics)) {
                substitutedTypeParamTypes = prevSubst + (selfPathParam to effectiveSelfTypeName) + renderedOmittedDefaults
            } else if (renderedOmittedDefaults.isNotEmpty()) {
                substitutedTypeParamTypes = prevSubst + renderedOmittedDefaults
            }
            currentImplAssocTypes =
                buildMap {
                    putAll(prevAssocTypes)
                    putAll(ownerFallbackAssocTypes)
                    for (implItem in impl.items) {
                        if (implItem is ImplItem.AssocType) put(implItem.ident.toString(), implItem.ty)
                    }
                }
            val synthDefaults = synthesizeCalledNonSuperTraitDefaultFns(impl)
            try {
                ImplBlockMemberEmitter(
                    emitter = this,
                    selfTypeName = effectiveSelfTypeName,
                    ownerGenerics = ownerGenerics,
                    implGenerics = impl.generics,
                    indent = indent,
                    isLocalItem = false,
                    asTopLevelExtension = false,
                    routeStaticsAndConstsToCompanion = routeToCompanion,
                    instanceMembers = instanceMembers,
                    instanceSignatures = instanceSignatures,
                    companionMembers = companionMembers,
                    companionSignatures = companionSignatures,
                    localStaticMembersOut = localStaticMembersOut,
                    localOuterIndent = localOuterIndent,
                    localStaticSignatures = localStaticSignatures,
                ).emitItems(impl.items + synthDefaults)
            } finally {
                currentImplAssocTypes = prevAssocTypes
                currentAttachedImplTraitPath = prevAttachedTraitPath
                currentAttachedImplSelfSynType = prevAttachedSelfSynTy
                currentAttachedImplIsRefSelf = prevAttachedIsRefSelf
                substitutedTypeParamTypes = prevSubst
            }
            if (implComments.isNotBlank()) {
                when {
                    instanceMembers.size > instStart -> instanceMembers[instStart] = prependImplComments(implComments, instanceMembers[instStart])
                    companionMembers.size > compStart -> {
                        val reindented = implComments.lines().joinToString("\n") { if (it.isBlank()) it else "    $it" }
                        companionMembers[compStart] = prependImplComments(reindented, companionMembers[compStart])
                    }
                    else -> instanceMembers += implComments
                }
            }
        }

        appendOrderingCompareToBridgeIfEligible(
            attachedImpls = attachedImpls,
            typeName = typeName,
            ownerBaseName = ownerBaseName,
            indent = indent,
            isLocalClass = isLocalClass,
            isObjectOwner = isObjectOwner,
            isFinalClass = isFinalClass,
            isEnumClass = isEnumClass,
            instanceSignatures = instanceSignatures,
            instanceMembers = instanceMembers,
        )
        appendDisplayAndPartialEqBridgesIfEligible(
            attachedImpls = attachedImpls,
            typeName = typeName,
            ownerBaseName = ownerBaseName,
            indent = indent,
            isLocalClass = isLocalClass,
            isObjectOwner = isObjectOwner,
            isDataClass = isDataClass,
            isEnumClass = isEnumClass,
            isSealedClass = isSealedClass,
            isSimpleSealedEnum = isSimpleSealedEnum,
            instanceSignatures = instanceSignatures,
            instanceMembers = instanceMembers,
        )

        if (companionMembers.isNotEmpty()) {
            instanceMembers += "${indent}public companion object {\n${companionMembers.joinToString("\n\n")}\n$indent}"
        } else if (emitEmptyCompanion && routeToCompanion) {
            instanceMembers += "${indent}public companion object"
        }
        return instanceMembers.filter { it.isNotBlank() }.joinToString("\n\n")
    } finally {
        currentAttachedImplIsObjectOwner = prevObjectOwner
        currentAttachedImplIsFinalClass = prevFinalClass
    }
}

private fun KotlinJ2KEmitter.appendOrderingCompareToBridgeIfEligible(
    attachedImpls: List<Item.Impl>,
    typeName: String,
    ownerBaseName: String,
    indent: String,
    isLocalClass: Boolean,
    isObjectOwner: Boolean,
    isFinalClass: Boolean,
    isEnumClass: Boolean,
    instanceSignatures: MutableMap<String, Int>,
    instanceMembers: MutableList<String>,
) {
    if (isEnumClass || isLocalClass || isObjectOwner) return
    if (instanceSignatures.keys.any { it.startsWith("compareTo(") }) return
    fun implMatchesSelfOrderingTrait(traitName: String, methodName: String): Boolean =
        attachedImpls.any { impl ->
            if (isDocOnlyCfgAttribute(impl.attrs) || unwrapSynType(impl.selfType) is SynType.Reference) return@any false
            val traitSeg =
                impl.traitPath
                    ?.path
                    ?.segments
                    ?.last() ?: return@any false
            if (traitSeg.ident.toString().removePrefix("r#") != traitName) return@any false
            val args = traitSeg.arguments
            val rhsIsSelf =
                when (args) {
                    is PathArguments.None -> true
                    is PathArguments.AngleBracketed -> {
                        val argTy = (args.args.toList().singleOrNull() as? GenericArgument.TypeArg)?.type
                        val argPath = (argTy?.let(::unwrapSynType) as? SynType.Path)?.path
                        argPath
                            ?.segments
                            ?.last()
                            ?.ident
                            ?.toString()
                            ?.let { it == "Self" || rustTypeIdentToKotlin(it) == ownerBaseName } == true
                    }
                    else -> false
                }
            rhsIsSelf &&
                impl.items.any { fn ->
                    fn is ImplItem.Fn &&
                        !implItemHasDocOnlyCfg(fn) &&
                        fn.sig.cleanFnName() == methodName &&
                        fn.sig.inputs.len() == 2 &&
                        fn.sig.generics.params
                            .isEmpty()
                }
        }
    val hasSelfCmp =
        implMatchesSelfOrderingTrait("Ord", "cmp") &&
            instanceSignatures.keys.any { it == "cmp($typeName)" || it == "cmp($ownerBaseName)" }
    val hasSelfPartialCmp =
        implMatchesSelfOrderingTrait("PartialOrd", "partial_cmp") &&
            instanceSignatures.keys.any { it == "partialCmp($typeName)" || it == "partialCmp($ownerBaseName)" }
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val useFinalAbiLayout = headerContext.rawAbiMode || headerContext.finalClasses || currentAttachedImplIsFinalClass || isFinalClass
    val openMod = if (!useFinalAbiLayout && indent.isNotEmpty()) "open " else ""
    if ((hasSelfCmp || hasSelfPartialCmp) && reserveUniqueSignature(instanceSignatures, "compareTo($ownerBaseName)")) {
        val ordName = bindOrQualifyResolvedCrossSymbol("$coreNs.cmp.Ordering")
        instanceMembers +=
            if (headerContext.isBatchCrateOutput) {
                val b1 = "$indent    "
                val b2 = "$indent        "
                if (hasSelfCmp) {
                    "${indent}public ${openMod}operator fun compareTo(other: $typeName): Int =\n" +
                        "${b1}when (this.cmp(other)) {\n" +
                        "$b2$ordName.Less -> -1\n" +
                        "$b2$ordName.Greater -> 1\n" +
                        "$b2$ordName.Equal -> 0\n" +
                        "$b1}"
                } else {
                    "${indent}public ${openMod}operator fun compareTo(other: $typeName): Int =\n" +
                        "${b1}when (this.partialCmp(other)) {\n" +
                        "$b2$ordName.Less -> -1\n" +
                        "$b2$ordName.Greater -> 1\n" +
                        "${b2}else -> 0\n" +
                        "$b1}"
                }
            } else if (hasSelfCmp) {
                "${indent}public ${openMod}operator fun compareTo(other: $typeName): Int = when (this.cmp(other)) { $ordName.Less -> -1; $ordName.Greater -> 1; $ordName.Equal -> 0 }"
            } else {
                "${indent}public ${openMod}operator fun compareTo(other: $typeName): Int = when (this.partialCmp(other)) { $ordName.Less -> -1; $ordName.Greater -> 1; else -> 0 }"
            }
    }
    for (impl in attachedImpls) {
        if (isDocOnlyCfgAttribute(impl.attrs) || unwrapSynType(impl.selfType) is SynType.Reference) continue
        val traitSeg =
            impl.traitPath
                ?.path
                ?.segments
                ?.last() ?: continue
        val traitName = traitSeg.ident.toString().removePrefix("r#")
        if (traitName == "PartialOrd") {
            val rhsSyn =
                (traitSeg.arguments as? PathArguments.AngleBracketed)
                    ?.args
                    ?.toList()
                    ?.singleOrNull()
                    ?.let { (it as? GenericArgument.TypeArg)?.type }
                    ?: continue
            val rhsType = renderType(rhsSyn, selfTypeName = typeName).trim()
            val rhsBase = rhsType.headKotlinTypePath().simpleKotlinTypeName()
            if (rhsBase.isEmpty() || rhsBase == ownerBaseName) continue
            val hasPartialCmp =
                impl.items.any { fn ->
                    fn is ImplItem.Fn &&
                        !implItemHasDocOnlyCfg(fn) &&
                        fn.sig.cleanFnName() == "partial_cmp" &&
                        fn.sig.inputs.len() == 2 &&
                        fn.sig.generics.params
                            .isEmpty()
                }
            if (hasPartialCmp &&
                instanceSignatures.keys.any { it == "partialCmp($rhsType)" || it == "partialCmp($rhsBase)" } &&
                reserveUniqueSignature(instanceSignatures, "compareTo($rhsBase)")
            ) {
                val ordName = bindOrQualifyResolvedCrossSymbol("$coreNs.cmp.Ordering")
                instanceMembers +=
                    if (headerContext.isBatchCrateOutput) {
                        val b1 = "$indent    "
                        val b2 = "$indent        "
                        "${indent}public ${openMod}operator fun compareTo(other: $rhsType): Int =\n" +
                            "${b1}when (this.partialCmp(other)) {\n" +
                            "$b2$ordName.Less -> -1\n" +
                            "$b2$ordName.Greater -> 1\n" +
                            "${b2}else -> 0\n" +
                            "$b1}"
                    } else {
                        "${indent}public ${openMod}operator fun compareTo(other: $rhsType): Int = when (this.partialCmp(other)) { $ordName.Less -> -1; $ordName.Greater -> 1; else -> 0 }"
                    }
            }
        } else if (traitName == "Add" || traitName == "Sub") {
            val rawOpFn = if (traitName == "Add") "add" else "sub"
            val ktOp = if (traitName == "Add") "plus" else "minus"
            val opFn =
                impl.items.filterIsInstance<ImplItem.Fn>().firstOrNull { fn ->
                    !implItemHasDocOnlyCfg(fn) &&
                        fn.sig.cleanFnName() == rawOpFn &&
                        fn.sig.inputs.len() == 2 &&
                        fn.sig.generics.params
                            .isEmpty()
                } ?: continue
            val rhsParamSyn =
                (
                    opFn.sig.inputs
                        .toList()
                        .getOrNull(1) as? FnArg.Typed
                )?.patType?.ty ?: continue
            val rhsType = renderType(rhsParamSyn, selfTypeName = typeName).trim()
            val rhsBase = rhsType.headKotlinTypePath().simpleKotlinTypeName()
            val outSyn =
                (opFn.sig.output as? ReturnType.TypeReturn)?.ty
                    ?: impl.items
                        .filterIsInstance<ImplItem.AssocType>()
                        .firstOrNull { it.ident.cleanIdent() == "Output" }
                        ?.ty
                    ?: continue
            val outType = renderType(outSyn, selfTypeName = typeName).trim()
            if (rhsBase.isEmpty() || outType.isEmpty()) continue
            val disambiguatedTarget = "$rawOpFn$rhsBase"
            val targetMethod =
                when {
                    instanceSignatures.keys.any { it == "$disambiguatedTarget($rhsType)" || it == "$disambiguatedTarget($rhsBase)" } -> disambiguatedTarget
                    instanceSignatures.keys.any { it == "$rawOpFn($rhsType)" || it == "$rawOpFn($rhsBase)" } -> rawOpFn
                    else -> null
                } ?: continue
            if (reserveUniqueSignature(instanceSignatures, "$ktOp($rhsBase)")) {
                val opMod = if (traitName in currentAttachedStructSuperTraitBaseNames) "override " else openMod
                instanceMembers +=
                    "${indent}public ${opMod}operator fun $ktOp(rhs: $rhsType): $outType = this.$targetMethod(rhs)"
            }
        } else if (traitName == "Index") {
            val idxFn =
                impl.items.filterIsInstance<ImplItem.Fn>().firstOrNull { fn ->
                    !implItemHasDocOnlyCfg(fn) &&
                        fn.sig.cleanFnName() == "index" &&
                        fn.sig.inputs.len() == 2 &&
                        fn.sig.generics.params
                            .isEmpty()
                } ?: continue
            val idxParamSyn =
                (
                    idxFn.sig.inputs
                        .toList()
                        .getOrNull(1) as? FnArg.Typed
                )?.patType?.ty ?: continue
            val idxType = renderType(idxParamSyn, selfTypeName = typeName).trim()
            val idxBase = idxType.headKotlinTypePath().simpleKotlinTypeName()
            val outSyn =
                (idxFn.sig.output as? ReturnType.TypeReturn)?.ty
                    ?: impl.items
                        .filterIsInstance<ImplItem.AssocType>()
                        .firstOrNull { it.ident.cleanIdent() == "Output" }
                        ?.ty
                    ?: continue
            val outType = renderType(outSyn, selfTypeName = typeName).trim()
            if (idxBase.isEmpty() || outType.isEmpty()) continue
            val disambiguatedTarget = "index$idxBase"
            val targetMethod =
                when {
                    instanceSignatures.keys.any { it == "$disambiguatedTarget($idxType)" || it == "$disambiguatedTarget($idxBase)" } -> disambiguatedTarget
                    instanceSignatures.keys.any { it == "index($idxType)" || it == "index($idxBase)" } -> "index"
                    else -> null
                } ?: continue
            if (reserveUniqueSignature(instanceSignatures, "get($idxBase)")) {
                instanceMembers +=
                    "${indent}public ${openMod}operator fun get(index: $idxType): $outType = this.$targetMethod(index)"
            }
        }
    }
}

private fun KotlinJ2KEmitter.appendDisplayAndPartialEqBridgesIfEligible(
    attachedImpls: List<Item.Impl>,
    typeName: String,
    ownerBaseName: String,
    indent: String,
    isLocalClass: Boolean,
    isObjectOwner: Boolean,
    isDataClass: Boolean,
    isEnumClass: Boolean,
    isSealedClass: Boolean,
    isSimpleSealedEnum: Boolean,
    instanceSignatures: MutableMap<String, Int>,
    instanceMembers: MutableList<String>,
) {
    if (isLocalClass) return

    fun hasFmtImplOf(traitName: String): Boolean =
        attachedImpls.any { impl ->
            if (isDocOnlyCfgAttribute(impl.attrs) || unwrapSynType(impl.selfType) is SynType.Reference) return@any false
            val traitSeg =
                impl.traitPath
                    ?.path
                    ?.segments
                    ?.last() ?: return@any false
            traitSeg.ident.toString().removePrefix("r#") == traitName &&
                impl.items.any { fn ->
                    fn is ImplItem.Fn &&
                        !implItemHasDocOnlyCfg(fn) &&
                        fn.sig.cleanFnName() == "fmt" &&
                        fn.sig.inputs.len() == 2 &&
                        fn.sig.generics.params
                            .isEmpty()
                }
        }
    // `{}` and `{:?}` are both written as a string template, which calls `toString()`. A hand-written `Display`
    // is the text of `{}`; a type with a hand-written `Debug` and no `Display` can only be formatted with `{:?}`.
    val hasDisplayFmt = hasFmtImplOf("Display") || hasFmtImplOf("Debug")
    if (hasDisplayFmt &&
        "StringBuilder" !in inspector.declaredTypeNames &&
        instanceSignatures.keys.any { it == "fmt(StringBuilder)" } &&
        reserveUniqueSignature(instanceSignatures, "toString()")
    ) {
        val toStringMod = if (isSealedClass) "final override " else "override "
        instanceMembers += "${indent}${toStringMod}fun toString(): String = StringBuilder().also { this.fmt(it) }.toString()"
    }

    if (isEnumClass || isObjectOwner || isDataClass) return
    var hasSelfPartialEq = false
    val crossRhsTypes = linkedSetOf<String>()
    for (impl in attachedImpls) {
        if (isDocOnlyCfgAttribute(impl.attrs) || unwrapSynType(impl.selfType) is SynType.Reference) continue
        val traitSeg =
            impl.traitPath
                ?.path
                ?.segments
                ?.last() ?: continue
        if (traitSeg.ident.toString().removePrefix("r#") != "PartialEq") continue
        val hasEqFn =
            impl.items.any { fn ->
                fn is ImplItem.Fn &&
                    !implItemHasDocOnlyCfg(fn) &&
                    fn.sig.cleanFnName() == "eq" &&
                    fn.sig.inputs.len() == 2 &&
                    fn.sig.generics.params
                        .isEmpty()
            }
        if (!hasEqFn) continue
        val rhsSyn =
            when (val args = traitSeg.arguments) {
                is PathArguments.None -> null
                is PathArguments.AngleBracketed ->
                    (args.args.toList().singleOrNull() as? GenericArgument.TypeArg)?.type
                else -> continue
            }
        if (rhsSyn == null) {
            if (instanceSignatures.keys.any { it == "eq($typeName)" || it == "eq($ownerBaseName)" }) {
                hasSelfPartialEq = true
            }
            continue
        }
        val rhsType = renderType(rhsSyn, selfTypeName = typeName).trim()
        val rhsBase = rhsType.headKotlinTypePath().simpleKotlinTypeName()
        if (rhsType.isEmpty() || rhsBase.isEmpty() || '<' in rhsType || rhsType.endsWith("?")) continue
        if (rhsType == "Any" || rhsType in activeTypeParamNames) continue
        if (instanceSignatures.keys.none { it == "eq($rhsType)" || it == "eq($rhsBase)" }) continue
        if (rhsBase == ownerBaseName) {
            hasSelfPartialEq = true
        } else {
            crossRhsTypes += rhsType
        }
    }
    if (!hasSelfPartialEq && crossRhsTypes.isEmpty()) return
    // Rust compares two values of one type, so the other one has the type arguments of this one too.
    val arguments = typeName.asKotlinRenderedType()?.typeArgs.orEmpty()
    val suppression = if (hasSelfPartialEq && arguments.isNotEmpty()) "$indent@Suppress(\"UNCHECKED_CAST\")\n" else ""
    val selfBranch =
        when {
            !hasSelfPartialEq -> null
            arguments.isEmpty() -> "$indent        is $typeName -> this.eq(other)"
            else -> "$indent        is ${typeName.substringBefore('<')}<${arguments.joinToString(", ") { "*" }}> -> this.eq(other as $typeName)"
        }
    if (isSealedClass) {
        if (!isSimpleSealedEnum && !hasSelfPartialEq) return
        if (!reserveUniqueSignature(instanceSignatures, "equals(Any?)")) return
        val branches = listOfNotNull(selfBranch).toMutableList()
        for (rhs in crossRhsTypes) {
            branches += "$indent        is $rhs -> this.eq(other)"
        }
        if (branches.isEmpty()) return
        branches += "$indent        else -> ${if (hasSelfPartialEq) "false" else "super.equals(other)"}"
        instanceMembers +=
            "$suppression${indent}final override fun equals(other: Any?): Boolean =\n" +
            "$indent    when (other) {\n" +
            branches.joinToString("\n") +
            "\n$indent    }"
    } else {
        val existingIdx = instanceMembers.indexOfFirst { it.trimStart().startsWith("override fun equals(other: Any?): Boolean") }
        if (existingIdx >= 0) {
            if (crossRhsTypes.isNotEmpty()) {
                val existing = instanceMembers[existingIdx]
                val marker = "if (this === other) return true"
                if (marker in existing) {
                    val checks = crossRhsTypes.joinToString("\n") { rhs -> "$indent    if (other is $rhs) return this.eq(other)" }
                    instanceMembers[existingIdx] = existing.replaceFirst(marker, "$marker\n$checks")
                }
            }
        } else if (reserveUniqueSignature(instanceSignatures, "equals(Any?)")) {
            val branches = listOfNotNull(selfBranch).toMutableList()
            for (rhs in crossRhsTypes) {
                branches += "$indent        is $rhs -> this.eq(other)"
            }
            branches += "$indent        else -> ${if (hasSelfPartialEq) "false" else "super.equals(other)"}"
            instanceMembers +=
                "$suppression${indent}override fun equals(other: Any?): Boolean =\n" +
                "$indent    when (other) {\n" +
                branches.joinToString("\n") +
                "\n$indent    }"
        }
    }
}

private fun matchesSelfAssocTypePath(t: SynType.Path, rawAssocName: String): Boolean {
    val segs = t.path.segments.toList()
    val q = t.qself
    if (q != null) {
        val qPath = (q.ty as? SynType.Path)?.path
        val qSeg = qPath?.segments?.toList()?.singleOrNull()
        val targetSeg = segs.getOrNull(q.position)
        return qSeg?.ident?.toString() == "Self" && targetSeg?.ident?.toString()?.removePrefix("r#") == rawAssocName
    }
    if (segs.size == 2 && segs[0].ident.toString() == "Self" && segs[1].ident.toString().removePrefix("r#") == rawAssocName) {
        return true
    }
    return segs.size == 1 && segs[0].ident.toString().removePrefix("r#") == rawAssocName
}

private class AssocTypeMentionVisitor(
    private val rawAssocName: String,
) : Visit() {
    var mentioned: Boolean = false

    override fun visitTypePath(t: SynType.Path) {
        if (matchesSelfAssocTypePath(t, rawAssocName)) mentioned = true
        super.visitTypePath(t)
    }
}

private fun synTypeMentionsAssoc(ty: SynType, rawAssocName: String): Boolean =
    AssocTypeMentionVisitor(rawAssocName).also { it.visitType(ty) }.mentioned

private val COVARIANT_STD_ASSOC_WRAPPERS = setOf("Option", "Vec", "Box", "Rc", "Arc", "Cow")

private fun synTypeAllowsOutPosition(
    ty: SynType,
    rawAssocName: String,
    allowCovariantResult: Boolean,
): Boolean {
    if (!synTypeMentionsAssoc(ty, rawAssocName)) return true
    return when (ty) {
        is SynType.Group -> synTypeAllowsOutPosition(ty.elem, rawAssocName, allowCovariantResult)
        is SynType.Paren -> synTypeAllowsOutPosition(ty.elem, rawAssocName, allowCovariantResult)
        is SynType.Reference -> ty.mutability == null && synTypeAllowsOutPosition(ty.elem, rawAssocName, allowCovariantResult)
        is SynType.Tuple -> {
            val elems = ty.elems.toList()
            elems.size <= 3 && elems.all { synTypeAllowsOutPosition(it, rawAssocName, allowCovariantResult) }
        }
        is SynType.FnPtr -> false
        is SynType.Path -> {
            val segs = ty.path.segments.toList()
            if (matchesSelfAssocTypePath(ty, rawAssocName) && (ty.qself == null || segs.size == 1)) {
                return true
            }
            if (ty.qself != null) return false
            val lastSeg = segs.lastOrNull() ?: return false
            val lastIdent = lastSeg.ident.toString().removePrefix("r#")
            val args = (lastSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
            val isCovariantKotlinResult =
                allowCovariantResult &&
                    lastIdent == "Result" &&
                    segs.size == 1 &&
                    args.count { it is GenericArgument.TypeArg } == 1
            if (lastIdent !in COVARIANT_STD_ASSOC_WRAPPERS && !isCovariantKotlinResult) return false
            args.all { ga ->
                when (ga) {
                    is GenericArgument.TypeArg -> synTypeAllowsOutPosition(ga.type, rawAssocName, allowCovariantResult)
                    is GenericArgument.LifetimeArg -> true
                    else -> false
                }
            }
        }
        else -> false
    }
}

private fun isAssocTypeCovariantInTrait(
    item: Item.Trait,
    rawAssocName: String,
    allowCovariantResult: Boolean,
): Boolean {
    val checkVisitor = AssocTypeMentionVisitor(rawAssocName)
    for (bound in item.supertraits.toList()) checkVisitor.visitTypeParamBound(bound)
    item.generics.whereClause?.let(checkVisitor::visitWhereClause)
    if (checkVisitor.mentioned) return false

    for (tItem in item.items) {
        if (traitItemHasDocOnlyCfg(tItem)) continue
        when (tItem) {
            is TraitItem.AssocType -> {
                if (tItem.ident.toString().removePrefix("r#") != rawAssocName) {
                    for (b in tItem.bounds.toList()) checkVisitor.visitTypeParamBound(b)
                    tItem.generics.whereClause?.let(checkVisitor::visitWhereClause)
                    if (checkVisitor.mentioned) return false
                }
            }
            is TraitItem.Const -> if (!synTypeAllowsOutPosition(tItem.ty, rawAssocName, allowCovariantResult)) return false
            is TraitItem.Fn -> {
                val fnInputs = tItem.sig.inputs.toList()
                if (fnInputs.any { it is FnArg.Typed && synTypeMentionsAssoc(it.patType.ty, rawAssocName) }) {
                    return false
                }
                val fnWhere = tItem.sig.generics.whereClause
                fnWhere?.let(checkVisitor::visitWhereClause)
                if (checkVisitor.mentioned) return false
                val retTy = extractReturnSynType(tItem.sig.output)
                if (retTy != null && !synTypeAllowsOutPosition(retTy, rawAssocName, allowCovariantResult)) return false
            }
            else -> {}
        }
    }
    return true
}

private class ErasedDefaultBodyInspector(
    private val emitter: KotlinJ2KEmitter,
    private val traitName: String,
    private val instanceMethodRawNames: Set<String>,
) : Visit() {
    var mutatesDerefSelf: Boolean = false
    var returnsBareSelfOrUnaryOnSelf: Boolean = false
    var callsStaticSelfOrTraitFn: Boolean = false

    override fun visitExprAssign(e: Expr.Assign) {
        val lhs = emitter.unwrapParenOrGroupExpr(e.left)
        if (lhs is Expr.Unary && lhs.op is UnOp.Deref) {
            val inner = emitter.unwrapParenOrGroupExpr(lhs.expr) as? Expr.Path
            if (inner?.qself == null && inner?.path?.isIdent("self") == true) mutatesDerefSelf = true
        }
        super.visitExprAssign(e)
    }

    override fun visitExprUnary(e: Expr.Unary) {
        val inner = emitter.unwrapParenOrGroupExpr(e.expr) as? Expr.Path
        if (inner?.qself == null && inner?.path?.isIdent("self") == true && e.op !is UnOp.Deref) {
            returnsBareSelfOrUnaryOnSelf = true
        }
        super.visitExprUnary(e)
    }

    override fun visitExprCall(e: Expr.Call) {
        val fnPath = emitter.unwrapParenOrGroupExpr(e.func) as? Expr.Path
        if (fnPath != null && fnPath.qself == null) {
            val segs = fnPath.path.segments.toList()
            val head = fnPath.path.firstCleanIdent()
            val tail = fnPath.path.lastCleanIdent()
            val firstArg = e.args.toList().firstOrNull()
            val firstArgUnwrapped =
                firstArg?.let { arg ->
                    var cur = emitter.unwrapParenOrGroupExpr(arg)
                    while (cur is Expr.Reference) {
                        cur = emitter.unwrapParenOrGroupExpr(cur.expr)
                    }
                    cur
                }
            val firstArgPath = firstArgUnwrapped as? Expr.Path
            val passesSelfFirst = firstArgPath?.qself == null && firstArgPath?.path?.isIdent("self") == true
            val traitSuperNames =
                emitter.headerContext.crateTraitSupertraits[traitName].orEmpty() +
                    emitter.inspector.declaredTraitsByName[traitName]
                        ?.supertraits
                        ?.toList()
                        ?.mapNotNull { (it as? TypeParamBound.Trait)?.takeIf { b -> b.maybe == null }?.path?.lastKotlinTypeName() }
                        .orEmpty()
            if (segs.size == 2 && head == "Self" && tail != null &&
                tail !in emitter.currentTraitMethodRawNames &&
                (tail !in instanceMethodRawNames || !passesSelfFirst)
            ) {
                callsStaticSelfOrTraitFn = true
            } else if (segs.size >= 2 && head != null && tail != null &&
                (head == traitName || rustTypeIdentToKotlin(head) == traitName) &&
                (tail !in instanceMethodRawNames || !passesSelfFirst)
            ) {
                callsStaticSelfOrTraitFn = true
            } else if (segs.size == 2 && head != null && head != "Self" && head.firstOrNull()?.isUpperCase() == true &&
                rustTypeIdentToKotlin(head) in traitSuperNames &&
                emitter.lookupDeclaredTraitAst(rustTypeIdentToKotlin(head)) != null && !passesSelfFirst
            ) {
                callsStaticSelfOrTraitFn = true
            }
        }
        super.visitExprCall(e)
    }
}

private fun KotlinJ2KEmitter.hasInvalidDefaultBodyOnErasedInterface(
    defaultBlock: Block,
    sig: Signature,
    body: String,
    selfParamName: String?,
    traitName: String,
    instanceMethodRawNames: Set<String>,
): Boolean {
    val inspectorVisitor = ErasedDefaultBodyInspector(this, traitName, instanceMethodRawNames).also { it.visitBlock(defaultBlock) }
    if (inspectorVisitor.mutatesDerefSelf) return true
    if (selfParamName == null) return false
    if (inspectorVisitor.callsStaticSelfOrTraitFn || inspectorVisitor.returnsBareSelfOrUnaryOnSelf) return true
    val retSyn = extractReturnSynType(sig.output)
    val checkReturnThis = retSyn != null && synTypeReferencesDirectSelf(retSyn)
    return ErasedDefaultBodyKotlinTokenChecker(body, selfParamName, checkReturnThis).hasInvalidSelfUsage()
}

private class ErasedDefaultBodyKotlinTokenChecker(
    body: String,
    private val selfParamName: String,
    private val checkReturnThis: Boolean,
) : KotlinTokenWalker(body) {
    fun hasInvalidSelfUsage(): Boolean {
        for (idx in tokens.indices) {
            val ident = anyIdentAt(idx) ?: continue
            if (ident == "as" && anyIdentAt(nextNonTriviaIndex(idx + 1)) == selfParamName) {
                if (anyIdentAt(previousNonTriviaIndex(idx)) != "this") {
                    return true
                }
            }
            if (ident != "this") continue
            val prevIdx = previousNonTriviaIndex(idx)
            if (anyPunctAt(prevIdx) == '.') continue
            val nextIdx = nextNonTriviaIndex(idx + 1)
            val nextPunct = anyPunctAt(nextIdx)
            if (nextPunct == '=' && anyPunctAt(nextIdx + 1) != '=') return true
            if (nextPunct != '.' && anyPunctAt(prevIdx)?.let { it in "!+-*/%" } == true) return true
            if (nextPunct != null && nextPunct in "+-*/%") return true
            if (anyIdentAt(nextIdx) in SHIFT_INFIX_OPS) return true
            if (checkReturnThis && isBareReturnedThisAt(idx)) return true
        }
        return false
    }

    private fun isBareReturnedThisAt(thisIdx: Int): Boolean {
        val prevIdx = previousNonTriviaIndex(thisIdx)
        val validPrefix =
            prevIdx < 0 ||
                anyIdentAt(prevIdx) in RETURN_THIS_KEYWORDS ||
                hasNewlineBetween(prevIdx, thisIdx)
        if (!validPrefix) return false
        var scan = thisIdx + 1
        while (scan < tokens.size && isTriviaToken(tokens[scan]) && tokens[scan] !is KotlinLexToken.Newline) {
            scan++
        }
        return scan >= tokens.size ||
            tokens[scan] is KotlinLexToken.Newline ||
            anyPunctAt(scan) == ';' ||
            anyPunctAt(scan) == '}'
    }

    private fun hasNewlineBetween(fromExclusive: Int, toExclusive: Int): Boolean =
        ((fromExclusive + 1) until toExclusive).any { tokens[it] is KotlinLexToken.Newline }

    private companion object {
        val SHIFT_INFIX_OPS = setOf("shl", "shr")
        val RETURN_THIS_KEYWORDS = setOf("return", "else")
    }
}

internal fun KotlinJ2KEmitter.pickUnusedTraitSelfParamName(
    generics: Generics,
    assocTypeNames: List<String>,
    traitItem: Item.Trait? = null,
): String {
    val memberGenerics =
        traitItem
            ?.items
            ?.flatMap { tItem ->
                when (tItem) {
                    is TraitItem.Fn -> collectGenericTypeParamNames(tItem.sig.generics)
                    is TraitItem.AssocType -> collectGenericTypeParamNames(tItem.generics)
                    else -> emptySet()
                }
            }.orEmpty()
    val existing = collectGenericTypeParamNames(generics) + assocTypeNames + memberGenerics
    return listOf("T", "SelfType", "S", "Target").firstOrNull { it !in existing } ?: "SelfType0"
}

private data class CoreTraitOperatorBridgeSpec(
    val traitName: String,
    val rustMethod: String,
    val kotlinModifier: String,
    val kotlinMethod: String,
    val takesRhs: Boolean = true,
)

private val CORE_TRAIT_OPERATOR_BRIDGES =
    listOf(
        CoreTraitOperatorBridgeSpec("Add", "add", "operator", "plus"),
        CoreTraitOperatorBridgeSpec("Sub", "sub", "operator", "minus"),
        CoreTraitOperatorBridgeSpec("Mul", "mul", "operator", "times"),
        CoreTraitOperatorBridgeSpec("Neg", "neg", "operator", "unaryMinus", takesRhs = false),
        CoreTraitOperatorBridgeSpec("BitAnd", "bitand", "infix", "and"),
        CoreTraitOperatorBridgeSpec("BitOr", "bitor", "infix", "or"),
        CoreTraitOperatorBridgeSpec("BitXor", "bitxor", "infix", "xor"),
    )

private fun augmentTraitOwnerGenericsWithAssocBounds(item: Item.Trait): Generics {
    val boundedAssocs =
        item.items
            .filterIsInstance<TraitItem.AssocType>()
            .filter { !traitItemHasDocOnlyCfg(it) && !it.bounds.isEmpty() }
    if (boundedAssocs.isEmpty()) return item.generics
    val existingWhere = item.generics.whereClause
    val trees = mutableListOf<io.github.kotlinmania.procmacro2.TokenTree>()
    val hasExisting = existingWhere != null && !existingWhere.predicates.isEmpty()
    if (existingWhere != null && !existingWhere.predicates.isEmpty()) {
        val ts =
            io.github.kotlinmania.procmacro2.TokenStream
                .new()
        existingWhere.toTokens(ts)
        trees.addAll(ts.toList())
    } else {
        trees += RustTokenCursor.identTree("where")
    }
    var needComma = hasExisting
    for (assoc in boundedAssocs) {
        if (needComma) trees += RustTokenCursor.punctTree(',')
        trees += RustTokenCursor.identTree("Self")
        trees += RustTokenCursor.punctTree(':', io.github.kotlinmania.procmacro2.Spacing.Joint)
        trees += RustTokenCursor.punctTree(':')
        trees += RustTokenCursor.identTree(assoc.ident.toString())
        trees += RustTokenCursor.punctTree(':')
        val boundTs =
            io.github.kotlinmania.procmacro2.TokenStream
                .new()
        assoc.bounds.toTokens(boundTs)
        trees.addAll(boundTs.toList())
        needComma = true
    }
    val parsedWhere =
        io.github.kotlinmania.syn
            .parse2(
                WhereClause.Companion::parse,
                io.github.kotlinmania.procmacro2.TokenStream
                    .fromTokenTrees(trees),
            ).getOrNull() ?: return item.generics
    return item.generics.copy(whereClause = parsedWhere)
}

internal fun KotlinJ2KEmitter.renderItemTrait(
    item: Item.Trait,
    indent: String,
    scopeSignatures: MutableMap<String, Int> = topLevelSignatureCounts,
    isLocalItem: Boolean = false,
): String {
    val traitName = rustTypeIdentToKotlin(item.ident.toString())
    if (!reserveUniqueSignature(scopeSignatures, "type:$traitName")) return ""
    val (sb, rawVis) = beginItemHeaderAndVisibility(renderLeadingTrivia(item, indent), item.attrs, item.vis, indent, isLocalItem)
    val vis = if (!isLocalItem && isTraitDeclaredOnlyInPrivateInlineMod(traitName)) "internal " else rawVis
    val assocTypeNames = lookupTraitDefaultlessAssocTypes(traitName)
    val traitItems = item.items
    val rawAssocByKtName =
        traitItems
            .filterIsInstance<TraitItem.AssocType>()
            .associate { assocItem ->
                val rawIdent = assocItem.ident.toString()
                rustTypeIdentToKotlin(rawIdent) to rawIdent.removePrefix("r#")
            }
    val traitInstanceMethodRawNames =
        traitItems
            .filterIsInstance<TraitItem.Fn>()
            .filter { it.sig.hasSelfReceiver() }
            .mapTo(linkedSetOf()) { it.sig.cleanFnName() }
    val selfParamName = if (isSelfParameterizedTraitName(traitName)) pickUnusedTraitSelfParamName(item.generics, assocTypeNames, item) else null
    val memberSelfType = selfParamName ?: (traitName + renderTypeArgumentsFromGenerics(item.generics))
    val prevTraitAssoc = currentTraitAssocParamNames
    val prevTraitTypeParams = activeTypeParamNames
    val prevTraitConstParams = activeConstParamNames
    val prevTraitMethods = currentTraitMethodRawNames
    val prevEnclosingTrait = currentEnclosingTraitDecl
    val prevTypeParamAssocBindings = currentTypeParamAssocBindings
    val collidingParamAssocRenames = linkedMapOf<String, MutableMap<String, SynType>>()
    val extraDisambiguatedTraitAssocs = mutableListOf<String>()
    if (assocTypeNames.isNotEmpty() && !item.generics.params.isEmpty()) {
        val assocSet = assocTypeNames.toSet()
        for (sap in sourceAssociatedParameters(item.generics, memberSelfType)) {
            if (sap.associated in assocSet) {
                val ownerKt = rustTypeIdentToKotlin(sap.owner)
                val disambig = "${sap.associated}$ownerKt"
                collidingParamAssocRenames
                    .getOrPut(ownerKt) { linkedMapOf() }[sap.associated] =
                    SynType.Path(qself = null, path = Path.from(Ident.new(disambig, Span.callSite())))
                if (disambig !in extraDisambiguatedTraitAssocs) {
                    extraDisambiguatedTraitAssocs += disambig
                }
            }
        }
    }
    currentEnclosingTraitDecl = item
    currentTraitAssocParamNames = assocTypeNames.toSet()
    currentTraitMethodRawNames = collectLocalTraitAndSupertraitFnRawNames(item)
    if (collidingParamAssocRenames.isNotEmpty()) {
        val merged = prevTypeParamAssocBindings.toMutableMap()
        for ((k, v) in collidingParamAssocRenames) {
            merged[k] = merged[k].orEmpty() + v
        }
        currentTypeParamAssocBindings = merged
    }
    activeTypeParamNames = prevTraitTypeParams + collectGenericTypeParamNames(item.generics) + extraDisambiguatedTraitAssocs + setOfNotNull(selfParamName) + assocTypeNames
    activeConstParamNames = prevTraitConstParams + collectGenericConstParamNames(item.generics)
    return try {
        val (assocWhereClauses, nonCovariantAssocNames, requiresSelfTraitBound) =
            inspectTraitDefaultMethodRequirements(
                item = item,
                traitName = traitName,
                assocTypeNames = assocTypeNames,
                traitInstanceMethodRawNames = traitInstanceMethodRawNames,
                memberSelfType = memberSelfType,
            )
        val baseTypeParams =
            renderTypeParameters(
                item.generics,
                selfTypeName = memberSelfType,
                excludeNames = assocTypeNames.toSet(),
            ).removePrefix("<").removeSuffix(">")
        val allowOutAssoc = selfParamName != null || usesTaggedCoreResult()
        val assocParamDecls =
            assocTypeNames.map { assocKt ->
                val rawAssoc = rawAssocByKtName[assocKt]
                val isCovariant =
                    allowOutAssoc &&
                        assocKt !in nonCovariantAssocNames &&
                        isTraitAssocCovariantWithSupertraits(item, assocKt, rawAssoc)
                if (isCovariant) "out $assocKt" else assocKt
            }
        val hasSelfParameterizedSupertrait =
            item.supertraits.toList().any { bound ->
                val superKt = (bound as? TypeParamBound.Trait)?.takeIf { it.maybe == null }?.path?.lastKotlinTypeName()
                superKt != null && superKt != traitName && isSelfParameterizedTraitName(superKt)
            }
        val effectiveRequiresSelfBound = requiresSelfTraitBound || hasSelfParameterizedSupertrait
        val starProjectableSelfBound =
            selfParamName != null &&
                effectiveRequiresSelfBound &&
                !hasSelfParameterizedSupertrait &&
                isStarProjectableSelfBoundTrait(traitName, item)
        val selfParamDecl =
            if (selfParamName != null && effectiveRequiresSelfBound && !starProjectableSelfBound) {
                val bareBoundArgs =
                    buildList {
                        addAll(collectGenericTypeParamNames(item.generics))
                        addAll(extraDisambiguatedTraitAssocs)
                        add(selfParamName)
                        addAll(assocTypeNames)
                    }
                "$selfParamName : $traitName<${bareBoundArgs.joinToString(", ")}>"
            } else {
                selfParamName
            }
        val combinedTraitParams =
            buildList {
                if (baseTypeParams.isNotEmpty()) add(baseTypeParams)
                addAll(extraDisambiguatedTraitAssocs)
                if (selfParamDecl != null) add(selfParamDecl)
                addAll(assocParamDecls)
            }
        val typeParams = if (combinedTraitParams.isEmpty()) "" else "<${combinedTraitParams.joinToString(", ")}>"
        val coreNsForOps = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val (superBounds, whereClause) =
            withBoundedTypeScope(boundedType = memberSelfType) {
                val superList = item.supertraits.toList()
                val baseSuperBounds =
                    withBoundedTypeScope(boundedType = memberSelfType, allowStarSelfProjection = false) {
                        superList
                            .mapNotNull { renderTypeParamBound(it, selfTypeName = memberSelfType) }
                            .distinctBy { it.simpleKotlinTypeName() }
                    }
                val hasOrderingSuperBound =
                    selfParamName != null &&
                        traitName !in setOf("PartialOrd", "Ord", "PartialEq", "Eq") &&
                        baseSuperBounds.none { it.simpleKotlinTypeName() in setOf("Comparable", "PartialOrd", "Ord") } &&
                        superList.any { bound ->
                            val tPath = (bound as? TypeParamBound.Trait)?.takeIf { it.maybe == null }?.path ?: return@any false
                            val lastSeg = tPath.segments.toList().lastOrNull() ?: return@any false
                            val rawIdent = lastSeg.cleanIdent()
                            val isOrderingTrait = rawIdent == "PartialOrd" || rawIdent == "Ord"
                            val argMatchesSelf =
                                lastSeg.arguments is PathArguments.None ||
                                    (
                                        lastSeg.arguments is PathArguments.AngleBracketed &&
                                            (lastSeg.arguments as PathArguments.AngleBracketed)
                                                .args
                                                .toList()
                                                .singleOrNull()
                                                ?.let { (it as? GenericArgument.TypeArg)?.type }
                                                ?.unqualifiedPath()
                                                ?.singleSegment()
                                                ?.cleanIdent() == "Self"
                                    )
                            isOrderingTrait &&
                                argMatchesSelf &&
                                rustTypeIdentToKotlin(rawIdent) !in inspector.declaredTraitsByName
                        }
                val sbList = if (hasOrderingSuperBound) baseSuperBounds + "Comparable<$selfParamName>" else baseSuperBounds
                val withDropSuper =
                    if (!headerContext.rawAbiMode &&
                        headerContext.packageName == "$coreNsForOps.ops.drop" &&
                        traitName == "Drop" &&
                        "AutoCloseable" !in sbList
                    ) {
                        sbList + "AutoCloseable"
                    } else {
                        sbList
                    }
                val withIntoIterSuper =
                    if (!headerContext.rawAbiMode &&
                        traitName == "Iterator" &&
                        selfParamName != null &&
                        "Item" in assocTypeNames &&
                        hasCrateDeclaredTrait("IntoIterator") &&
                        withDropSuper.none { it.headKotlinTypePath().simpleKotlinTypeName() == "IntoIterator" }
                    ) {
                        val intoIterRef =
                            resolveCrateSubpackageTargetPkg("IntoIterator")
                                ?.let { pkg -> bindOrQualifyResolvedCrossSymbol("$pkg.IntoIterator") }
                                ?: "IntoIterator"
                        withDropSuper + "$intoIterRef<Item, $selfParamName>"
                    } else {
                        withDropSuper
                    }
                val baseWc =
                    renderWhereClause(
                        item.generics.whereClause,
                        selfTypeName = memberSelfType,
                        ownerGenerics = item.generics,
                        extraDeclaredNames = setOfNotNull(selfParamName) + assocTypeNames,
                    )
                val mergedWc = mergeWhereClauses(baseWc, assocWhereClauses)
                withIntoIterSuper to mergedWc
            }

        sb.append("${indent}${vis}interface $traitName$typeParams")
        if (superBounds.isNotEmpty()) sb.append(" : ").append(superBounds.joinToString(", "))
        sb.append(whereClause)

        val traitSignatures = linkedMapOf<String, Int>()
        val members = mutableListOf<String>()
        val companionDefaultMethods = mutableListOf<String>()
        val promotedSelfBoundDefaultFns = mutableListOf<TraitItem.Fn>()
        val declaredSuperTraitNames =
            item.supertraits
                .toList()
                .filterIsInstance<TypeParamBound.Trait>()
                .mapNotNull { it.path.lastKotlinTypeName() }
                .toSet()
        val traitMethodOwnerGenerics = augmentTraitOwnerGenericsWithAssocBounds(item)
        for (tItem in item.items) {
            if (traitItemHasDocOnlyCfg(tItem)) continue
            when (tItem) {
                is TraitItem.Const -> {
                    val cDoc = renderKDocFromAttributes(tItem.attrs, "$indent    ")
                    val cName = disambiguateName(rustConstIdentToKotlin(tItem.ident.toString()), traitSignatures)
                    val cType = renderType(tItem.ty, selfTypeName = memberSelfType)
                    val defaultExpr = tItem.default?.expr
                    if (defaultExpr != null) {
                        val renderedExpr = renderTypedNumericInitializer(defaultExpr, resolveNumericKind(cType), "$indent    ", selfTypeName = memberSelfType)
                        members +=
                            if (renderedExpr == "null" && !cType.endsWith("?")) {
                                "${cDoc}$indent    public val $cName: $cType"
                            } else {
                                "${cDoc}$indent    public val $cName: $cType\n$indent        get() = $renderedExpr"
                            }
                    } else {
                        members += "${cDoc}$indent    public val $cName: $cType"
                    }
                }
                is TraitItem.Fn -> {
                    val isPromotedAssocDefaultFn =
                        !isLocalItem &&
                            tItem.default != null &&
                            tItem.sig.hasSelfReceiver() &&
                            item.generics.params.isEmpty() &&
                            assocTypeNames.isNotEmpty() &&
                            traitDefaultFnNeedsAssocPromotion(
                                tItem = tItem,
                                traitName = traitName,
                                assocTypeNames = assocTypeNames,
                                declaredSuperTraitNames = declaredSuperTraitNames,
                                overriddenRawMethods = headerContext.crateOverriddenTraitMethods[traitName].orEmpty(),
                                isSubtraitOfCurrentTrait = { candidateKt ->
                                    traitHasTransitiveSupertrait(candidateKt, traitName)
                                },
                                isImplicitTraitPath = this::isImplicitStdlibSupertraitPath,
                            )
                    if (isPromotedAssocDefaultFn ||
                        (
                            !isLocalItem &&
                                tItem.default != null &&
                                tItem.sig.hasSelfReceiver() &&
                                item.generics.params.isEmpty() &&
                                assocTypeNames.isEmpty() &&
                                traitDefaultFnHasExtraSelfTraitBound(tItem, declaredSuperTraitNames)
                        )
                    ) {
                        promotedSelfBoundDefaultFns += tItem
                        continue
                    }
                    val supertraitOverridesMethod =
                        declaredSuperTraitNames.isNotEmpty() &&
                            tItem.sig.hasSelfReceiver() &&
                            run {
                                val rawName = tItem.sig.cleanFnName()
                                val typedArity =
                                    tItem.sig.inputs
                                        .toList()
                                        .count { it is FnArg.Typed }
                                item.supertraits
                                    .toList()
                                    .filterIsInstance<TypeParamBound.Trait>()
                                    .any { sup ->
                                        val supKt = sup.path.lastKotlinTypeName() ?: return@any false
                                        val supDecl = lookupDeclaredTraitAst(supKt, sup.path) ?: return@any false
                                        supDecl.items.any { sItem ->
                                            sItem is TraitItem.Fn &&
                                                !traitItemHasDocOnlyCfg(sItem) &&
                                                sItem.sig.hasSelfReceiver() &&
                                                sItem.sig.cleanFnName() == rawName &&
                                                sItem.sig.inputs
                                                    .toList()
                                                    .count { it is FnArg.Typed } == typedArity
                                        }
                                    }
                            }
                    withFunctionRenderScope(sig = tItem.sig, selfTypeName = memberSelfType, updateEnclosingFunctionName = false) {
                        val sigHeader =
                            renderFunctionSignature(
                                sig = tItem.sig,
                                visPrefix = "public ",
                                openPrefix = if (supertraitOverridesMethod) "override " else "",
                                selfTypeName = memberSelfType,
                                ownerGenerics = traitMethodOwnerGenerics,
                                scopeSignatures = traitSignatures,
                                isInterfaceMethod = true,
                                fnBlock = tItem.default,
                            )
                        if (sigHeader != null) {
                            val fnDoc = renderKDocFromAttributes(tItem.attrs, "$indent    ")
                            val defaultBlock =
                                tItem.default ?: findUnconstrainedBlanketTraitImplFnBlock(
                                    traitName = traitName,
                                    rawFnName = tItem.sig.cleanFnName(),
                                    requiresSelfReceiver = tItem.sig.hasSelfReceiver(),
                                )
                            if (defaultBlock != null) {
                                val retType = extractReturnSynType(tItem.sig.output)
                                val shadows = computeReassignedParamShadows(tItem.sig, defaultBlock, "$indent        ", selfTypeName = memberSelfType)
                                val prevInTraitDefault = inTraitDefaultMethodBody
                                val prevTraitSelfParam = currentTraitSelfTypeParam
                                val prevNeedsCastSuppress = currentTraitDefaultMethodNeedsUncheckedCastSuppress
                                val prevExtraSelfBounds = currentTraitMethodExtraSelfBounds
                                val prevExtraAssocBounds = currentTraitMethodExtraAssocBounds
                                val extraSelfBounds =
                                    withBoundedTypeScope(boundedType = memberSelfType, allowStarSelfProjection = false) {
                                        tItem.sig.generics.whereClause
                                            ?.predicates
                                            ?.toList()
                                            .orEmpty()
                                            .filterIsInstance<WherePredicate.TypePredicate>()
                                            .filter { singleUnqualifiedPathIdent(unwrapSynType(it.boundedTy)) == "Self" }
                                            .flatMap { pred ->
                                                pred.bounds.toList().mapNotNull { b ->
                                                    val tb = (b as? TypeParamBound.Trait)?.takeIf { it.maybe == null } ?: return@mapNotNull null
                                                    val trKt = tb.path.lastKotlinTypeName() ?: return@mapNotNull null
                                                    val rendered = renderTypeParamBound(tb, selfTypeName = memberSelfType) ?: return@mapNotNull null
                                                    if (rendered == "Any" || rendered.contains("->")) null else (trKt to rendered)
                                                }
                                            }
                                    }
                                val extraAssocBounds =
                                    linkedMapOf<String, MutableList<Pair<String, String>>>().apply {
                                        for (pred in tItem.sig.generics.whereClause
                                            ?.predicates
                                            ?.toList()
                                            .orEmpty()
                                            .filterIsInstance<WherePredicate.TypePredicate>()) {
                                            val p = (unwrapSynType(pred.boundedTy) as? SynType.Path)?.takeIf { it.qself == null } ?: continue
                                            val segs = p.path.segments.toList()
                                            if (segs.size != 2 || segs[0].cleanIdent() != "Self") continue
                                            val assocKt = rustTypeIdentToKotlin(segs[1].cleanIdent())
                                            if (assocKt !in currentTraitAssocParamNames) continue
                                            withBoundedTypeScope(boundedType = assocKt, allowStarSelfProjection = false) {
                                                for (b in pred.bounds.toList()) {
                                                    val tb = (b as? TypeParamBound.Trait)?.takeIf { it.maybe == null } ?: continue
                                                    val trKt = tb.path.lastKotlinTypeName() ?: continue
                                                    val rendered = renderTypeParamBound(tb, selfTypeName = assocKt) ?: continue
                                                    if (rendered != "Any" && !rendered.contains("->")) {
                                                        getOrPut(assocKt, ::mutableListOf).add(trKt to rendered)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                inTraitDefaultMethodBody = true
                                currentTraitSelfTypeParam = selfParamName
                                currentTraitDefaultMethodNeedsUncheckedCastSuppress = false
                                currentTraitMethodExtraSelfBounds = extraSelfBounds
                                currentTraitMethodExtraAssocBounds = extraAssocBounds
                                var needsCastSuppress = false
                                val body =
                                    try {
                                        renderBlock(defaultBlock, "$indent    ", selfTypeName = memberSelfType, returnType = retType, leadingInjectedLines = shadows, allowExpressionBody = true)
                                    } finally {
                                        needsCastSuppress = currentTraitDefaultMethodNeedsUncheckedCastSuppress
                                        inTraitDefaultMethodBody = prevInTraitDefault
                                        currentTraitSelfTypeParam = prevTraitSelfParam
                                        currentTraitDefaultMethodNeedsUncheckedCastSuppress = prevNeedsCastSuppress
                                        currentTraitMethodExtraSelfBounds = prevExtraSelfBounds
                                        currentTraitMethodExtraAssocBounds = prevExtraAssocBounds
                                    }
                                val suppressPrefix = if (needsCastSuppress) "@Suppress(\"UNCHECKED_CAST\")\n$indent    " else ""
                                val isInvalidBody =
                                    hasInvalidDefaultBodyOnErasedInterface(defaultBlock, tItem.sig, body, selfParamName, traitName, traitInstanceMethodRawNames)
                                members +=
                                    if (isInvalidBody) {
                                        if (retType == null) {
                                            "${fnDoc}$indent    $sigHeader {}"
                                        } else {
                                            "${fnDoc}$indent    $sigHeader"
                                        }
                                    } else {
                                        "${fnDoc}$indent    $suppressPrefix$sigHeader $body"
                                    }
                                if (!isLocalItem &&
                                    !isInvalidBody &&
                                    !tItem.sig.hasSelfReceiver() &&
                                    sigHeader.startsWith("public fun ") &&
                                    "this" !in KotlinTokenWalker(body).collectFilteredIdentifiers()
                                ) {
                                    val companionBody =
                                        withFunctionRenderScope(sig = tItem.sig, selfTypeName = memberSelfType, updateEnclosingFunctionName = false) {
                                            renderBlock(
                                                defaultBlock,
                                                "$indent        ",
                                                selfTypeName = memberSelfType,
                                                returnType = retType,
                                                leadingInjectedLines = computeReassignedParamShadows(tItem.sig, defaultBlock, "$indent            ", selfTypeName = memberSelfType),
                                                allowExpressionBody = true,
                                            )
                                        }
                                    val companionSelfBoundDecl =
                                        if (starProjectableSelfBound) {
                                            val companionStarArgs =
                                                buildList {
                                                    addAll(collectGenericTypeParamNames(item.generics))
                                                    add("*")
                                                    addAll(assocTypeNames)
                                                }
                                            "$selfParamName : $traitName<${companionStarArgs.joinToString(", ")}>"
                                        } else {
                                            null
                                        }
                                    val liftedParams =
                                        combinedTraitParams
                                            .map { paramDecl ->
                                                if (companionSelfBoundDecl != null && paramDecl == selfParamDecl) {
                                                    companionSelfBoundDecl
                                                } else {
                                                    paramDecl.removePrefix("out ").trim()
                                                }
                                            }.filter { it.isNotEmpty() }
                                    val companionSigHeader =
                                        when {
                                            liftedParams.isEmpty() -> sigHeader
                                            sigHeader.startsWith("public fun <") ->
                                                "public fun <${liftedParams.joinToString(", ")}, " + sigHeader.removePrefix("public fun <")
                                            else ->
                                                "public fun <${liftedParams.joinToString(", ")}> " + sigHeader.removePrefix("public fun ")
                                        }
                                    val companionDoc = renderKDocFromAttributes(tItem.attrs, "$indent        ")
                                    val companionSuppress = if (needsCastSuppress) "@Suppress(\"UNCHECKED_CAST\")\n$indent        " else ""
                                    companionDefaultMethods += "$companionDoc$indent        $companionSuppress$companionSigHeader $companionBody"
                                }
                            } else {
                                members += "${fnDoc}$indent    $sigHeader"
                            }
                        }
                    }
                }
                is TraitItem.Macro -> {
                    members +=
                        renderImplOrTraitMacroMembers(
                            mac = tItem.mac,
                            indent = "$indent    ",
                            selfTypeName = memberSelfType,
                            ownerGenerics = item.generics,
                            scopeSignatures = traitSignatures,
                            asTopLevelExtension = false,
                            isInterface = true,
                        )
                }
                is TraitItem.AssocType, is TraitItem.Verbatim -> {}
            }
        }
        appendSyntheticCoreTraitBridges(item, traitName, coreNsForOps, assocTypeNames, memberSelfType, indent, traitSignatures, members)
        appendUniqueReceiverlessTraitCompanion(
            item = item,
            isLocalItem = isLocalItem,
            assocTypeNames = assocTypeNames,
            indent = indent,
            prevTraitAssoc = prevTraitAssoc,
            prevTraitTypeParams = prevTraitTypeParams,
            prevTraitConstParams = prevTraitConstParams,
            members = members,
        )
        val dynCompanionSpecs =
            collectAttachedDynTraitCompanionImplSpecs(
                traitName = traitName,
                indent = indent,
                isLocalItem = isLocalItem,
                prevTraitAssoc = prevTraitAssoc,
                prevTraitTypeParams = prevTraitTypeParams,
                prevTraitConstParams = prevTraitConstParams,
            )
        val companionSupers = dynCompanionSpecs.map { it.first }.distinct()
        val dynCompanionMembers = dynCompanionSpecs.flatMap { it.second }
        val allCompanionMembers = companionDefaultMethods + dynCompanionMembers
        if (allCompanionMembers.isNotEmpty() || companionSupers.isNotEmpty()) {
            val existingCompanionIdx = members.indexOfFirst { it.trimStart().startsWith("public companion object") }
            val superSuffix = if (companionSupers.isEmpty()) "" else " : ${companionSupers.joinToString(", ")}"
            if (existingCompanionIdx >= 0) {
                val existing = members[existingCompanionIdx]
                val innerExisting =
                    existing
                        .substringAfter("public companion object {")
                        .substringBeforeLast("}")
                        .trim('\n')
                val combined = (listOf(innerExisting).filter { it.isNotBlank() } + allCompanionMembers).joinToString("\n\n")
                members[existingCompanionIdx] = "$indent    public companion object$superSuffix {\n$combined\n$indent    }"
            } else {
                val combined = allCompanionMembers.joinToString("\n\n")
                members += "$indent    public companion object$superSuffix {\n$combined\n$indent    }"
            }
        }

        if (members.isNotEmpty()) {
            sb.append(" {\n${members.joinToString("\n\n")}\n$indent}")
        }
        if (promotedSelfBoundDefaultFns.isNotEmpty()) {
            val promotedExtSigs = linkedMapOf<String, Int>()
            for (tItem in promotedSelfBoundDefaultFns) {
                val renderedExt =
                    renderPromotedSelfBoundTraitDefaultExtension(
                        traitItem = item,
                        traitName = traitName,
                        assocTypeNames = assocTypeNames,
                        tItem = tItem,
                        indent = indent,
                        scopeSignatures = promotedExtSigs,
                    )
                if (renderedExt.isNotBlank()) {
                    sb.append("\n\n").append(renderedExt)
                }
            }
        }
        sb.toString()
    } finally {
        currentEnclosingTraitDecl = prevEnclosingTrait
        currentTraitMethodRawNames = prevTraitMethods
        currentTraitAssocParamNames = prevTraitAssoc
        currentTypeParamAssocBindings = prevTypeParamAssocBindings
        activeConstParamNames = prevTraitConstParams
        activeTypeParamNames = prevTraitTypeParams
    }
}

private fun KotlinJ2KEmitter.traitHasTransitiveSupertrait(
    candidateTraitKt: String,
    targetSupertraitKt: String,
): Boolean {
    if (candidateTraitKt == targetSupertraitKt) return false
    val visited = hashSetOf<String>()
    val queue = ArrayDeque<String>()
    queue.addLast(candidateTraitKt)
    while (queue.isNotEmpty()) {
        val cur = queue.removeFirst()
        if (!visited.add(cur)) continue
        val supers =
            inspector.traitSupertraits[cur].orEmpty() +
                headerContext.crateTraitSupertraits[cur].orEmpty() +
                lookupDeclaredTraitAst(cur)
                    ?.supertraits
                    ?.toList()
                    .orEmpty()
                    .filterIsInstance<TypeParamBound.Trait>()
                    .filter { it.maybe == null }
                    .mapNotNull { it.path.lastKotlinTypeName() }
        for (sup in supers) {
            if (sup == targetSupertraitKt) return true
            queue.addLast(sup)
        }
    }
    return false
}

internal fun traitDefaultFnNeedsAssocPromotion(
    tItem: TraitItem.Fn,
    traitName: String,
    assocTypeNames: Collection<String>,
    declaredSuperTraitNames: Set<String>,
    overriddenRawMethods: Set<String> = emptySet(),
    isSubtraitOfCurrentTrait: (String) -> Boolean,
    isImplicitTraitPath: (Path) -> Boolean,
): Boolean {
    if (tItem.default == null || !tItem.sig.hasSelfReceiver() || assocTypeNames.isEmpty()) return false
    if (tItem.sig.cleanFnName() in overriddenRawMethods) return false
    val wherePreds =
        tItem.sig.generics.whereClause
            ?.predicates
            ?.toList()
            ?: return false
    val assocSet = assocTypeNames.toSet()
    val nonPromotedAssocBounds = setOf("Ord", "PartialOrd", "PartialEq", "Eq")
    return wherePreds.any { pred ->
        if (pred !is WherePredicate.TypePredicate) return@any false
        val boundedUnwrapped = unwrapSynType(pred.boundedTy)
        val singleIdent = singleUnqualifiedPathIdent(boundedUnwrapped)
        if (singleIdent == "Self") {
            pred.bounds.toList().any { b ->
                if (b !is TypeParamBound.Trait || b.maybe != null) return@any false
                if (b.path.lastIdentText() in IGNORED_TRAIT_BOUNDS || isImplicitTraitPath(b.path)) return@any false
                val angleArgs =
                    (
                        b.path.segments
                            .last()
                            ?.arguments as? PathArguments.AngleBracketed
                    )?.args
                        ?.toList()
                        .orEmpty()
                if (angleArgs.any { it is GenericArgument.AssocTypeArg }) return@any true
                val bKt = b.path.lastKotlinTypeName() ?: return@any false
                bKt != traitName &&
                    bKt !in declaredSuperTraitNames &&
                    !isSubtraitOfCurrentTrait(bKt)
            }
        } else {
            val p = (boundedUnwrapped as? SynType.Path)?.takeIf { it.qself == null } ?: return@any false
            val segs = p.path.segments.toList()
            if (segs.size != 2 || segs[0].cleanIdent() != "Self") return@any false
            val assocKt = rustTypeIdentToKotlin(segs[1].cleanIdent())
            if (assocKt !in assocSet) return@any false
            pred.bounds.toList().any { b ->
                if (b !is TypeParamBound.Trait || b.maybe != null) return@any false
                if (b.path.lastIdentText() in IGNORED_TRAIT_BOUNDS || isImplicitTraitPath(b.path)) return@any false
                val bKt = b.path.lastKotlinTypeName() ?: return@any false
                bKt !in nonPromotedAssocBounds
            }
        }
    }
}

private fun KotlinJ2KEmitter.traitDefaultFnHasExtraSelfTraitBound(
    tItem: TraitItem.Fn,
    declaredSuperTraitNames: Set<String>,
): Boolean {
    val wherePreds =
        tItem.sig.generics.whereClause
            ?.predicates
            ?.toList()
            ?: return false
    return wherePreds.any { pred ->
        pred is WherePredicate.TypePredicate &&
            singleUnqualifiedPathIdent(unwrapSynType(pred.boundedTy)) == "Self" &&
            pred.bounds.toList().any { b ->
                b is TypeParamBound.Trait &&
                    b.maybe == null &&
                    !isImplicitStdlibSupertraitPath(b.path) &&
                    b.path.lastIdentText() !in IGNORED_TRAIT_BOUNDS &&
                    b.path.lastKotlinTypeName() !in declaredSuperTraitNames
            }
    }
}

private fun rewriteSelfAssocInWherePredicate(
    pred: WherePredicate,
    assocSet: Set<String>,
): WherePredicate {
    val folder =
        object : Fold() {
            override fun foldType(t: SynType): SynType {
                val folded = super.foldType(t)
                if (folded is SynType.Path && folded.qself == null) {
                    val segs = folded.path.segments.toList()
                    if (segs.size == 2 && segs[0].cleanIdent() == "Self") {
                        val assocKt = rustTypeIdentToKotlin(segs[1].cleanIdent())
                        if (assocKt in assocSet) {
                            return SynType.Path(null, Path.from(Ident.new(assocKt, Span.callSite())))
                        }
                    }
                }
                return folded
            }
        }
    return folder.foldWherePredicate(pred)
}

private fun KotlinJ2KEmitter.renderPromotedSelfBoundTraitDefaultExtension(
    traitItem: Item.Trait,
    traitName: String,
    assocTypeNames: List<String>,
    tItem: TraitItem.Fn,
    indent: String,
    scopeSignatures: MutableMap<String, Int>,
): String {
    val defaultBlock = tItem.default ?: return ""
    val fnTpNames = collectGenericTypeParamNames(tItem.sig.generics)
    val selfTp = if ("SelfType" !in fnTpNames) "SelfType" else "SelfT"
    val assocSet = assocTypeNames.toSet()
    val extraSelfBounds = mutableListOf<TypeParamBound.Trait>()
    val assocEqualities = linkedMapOf<String, SynType>()
    val remainingPreds = WherePredicateList()
    tItem.sig.generics.whereClause
        ?.predicates
        ?.toList()
        .orEmpty()
        .forEach { pred ->
            if (pred is WherePredicate.TypePredicate && singleUnqualifiedPathIdent(unwrapSynType(pred.boundedTy)) == "Self") {
                for (b in pred.bounds.toList()) {
                    if (b is TypeParamBound.Trait && b.maybe == null) {
                        extraSelfBounds += b
                        val angleArgs =
                            (
                                b.path.segments
                                    .last()
                                    ?.arguments as? PathArguments.AngleBracketed
                            )?.args
                                ?.toList()
                                .orEmpty()
                        for (ga in angleArgs) {
                            if (ga is GenericArgument.AssocTypeArg) {
                                val assocKt = rustTypeIdentToKotlin(ga.assoc.ident.cleanIdent())
                                if (assocKt in assocSet && assocKt !in assocEqualities) {
                                    assocEqualities[assocKt] = ga.assoc.ty
                                }
                            }
                        }
                    }
                }
            } else if (pred is WherePredicate.TypePredicate && assocSet.isNotEmpty() && assocEqualities.isEmpty()) {
                remainingPreds.push(rewriteSelfAssocInWherePredicate(pred, assocSet)) { Comma.default() }
            } else {
                remainingPreds.push(pred) { Comma.default() }
            }
        }
    val hasExplicitTraitOrSubtraitSelfBound =
        extraSelfBounds.any { b ->
            val bKt = b.path.lastKotlinTypeName() ?: return@any false
            bKt == traitName || traitHasTransitiveSupertrait(bKt, traitName)
        }
    val boundList = TypeParamBoundList()
    val syntheticTraitPath =
        if (assocTypeNames.isNotEmpty() && assocEqualities.isEmpty()) {
            val angleArgs =
                io.github.kotlinmania.syn
                    .GenericArgumentList()
            for (assocKt in assocTypeNames) {
                angleArgs.push(
                    GenericArgument.AssocTypeArg(
                        io.github.kotlinmania.syn.AssocType(
                            ident = Ident.new(assocKt, Span.callSite()),
                            generics = null,
                            eqToken =
                                io.github.kotlinmania.syn.token.Eq
                                    .default(),
                            ty = SynType.Path(null, Path.from(Ident.new(assocKt, Span.callSite()))),
                        ),
                    ),
                ) { Comma.default() }
            }
            val segList = PathSegmentList()
            segList.push(
                io.github.kotlinmania.syn.PathSegment(
                    ident = traitItem.ident,
                    arguments =
                        PathArguments.AngleBracketed(
                            colon2Token = null,
                            ltToken =
                                io.github.kotlinmania.syn.token.Lt
                                    .default(),
                            args = angleArgs,
                            gtToken =
                                io.github.kotlinmania.syn.token.Gt
                                    .default(),
                        ),
                ),
            ) { PathSep.default() }
            Path(leadingColon = null, segments = segList)
        } else {
            Path.from(traitItem.ident)
        }
    val syntheticTraitBound =
        TypeParamBound.Trait(
            parenToken = null,
            lifetimes = null,
            modifiers = TraitBoundModifiers(),
            maybe = null,
            path = syntheticTraitPath,
        )
    if (!hasExplicitTraitOrSubtraitSelfBound) {
        boundList.push(syntheticTraitBound) { Plus.default() }
    }
    for (b in extraSelfBounds) {
        val bKt = b.path.lastKotlinTypeName()
        if (bKt != traitName || hasExplicitTraitOrSubtraitSelfBound) {
            boundList.push(b) { Plus.default() }
        }
    }
    val selfParam =
        GenericParam.TypeParam(
            attrs = mutableListOf(),
            ident = Ident.new(selfTp, Span.callSite()),
            colonToken = Colon.default(),
            bounds = boundList,
            default = null,
        )
    val ownerParams = GenericParamList()
    ownerParams.push(selfParam) { Comma.default() }
    if (assocTypeNames.isNotEmpty() && assocEqualities.isEmpty()) {
        for (assocKt in assocTypeNames) {
            if (assocKt !in fnTpNames) {
                ownerParams.push(
                    GenericParam.TypeParam(
                        attrs = mutableListOf(),
                        ident = Ident.new(assocKt, Span.callSite()),
                        colonToken = null,
                        bounds = TypeParamBoundList(),
                        default = null,
                    ),
                ) { Comma.default() }
            }
        }
    }
    val syntheticOwnerGenerics = Generics.default().copy(params = ownerParams)
    val cleanWhere =
        tItem.sig.generics.whereClause?.let { wc ->
            if (remainingPreds.isEmpty()) null else wc.copy(predicates = remainingPreds)
        }
    val cleanSig = tItem.sig.copy(generics = tItem.sig.generics.copy(whereClause = cleanWhere))
    val prevEnclTrait = currentEnclosingTraitDecl
    val prevTraitAssocNames = currentTraitAssocParamNames
    val prevImplAssocs = currentImplAssocTypes
    currentEnclosingTraitDecl = null
    currentTraitAssocParamNames = emptySet()
    currentImplAssocTypes =
        if (assocEqualities.isNotEmpty()) {
            prevImplAssocs + assocEqualities
        } else if (assocTypeNames.isNotEmpty()) {
            prevImplAssocs + assocTypeNames.associateWith { SynType.Path(null, Path.from(Ident.new(it, Span.callSite()))) }
        } else {
            prevImplAssocs
        }
    return try {
        withFunctionRenderScope(
            sig = cleanSig,
            selfTypeName = selfTp,
            ownerGenerics = syntheticOwnerGenerics,
            implGenerics = syntheticOwnerGenerics,
            updateEnclosingFunctionName = false,
        ) {
            val sigParts =
                renderFunctionSignatureParts(
                    sig = cleanSig,
                    visPrefix = "public ",
                    openPrefix = "",
                    selfTypeName = selfTp,
                    ownerGenerics = syntheticOwnerGenerics,
                    implGenerics = syntheticOwnerGenerics,
                    scopeSignatures = scopeSignatures,
                    isInterfaceMethod = false,
                    asTopLevelExtension = true,
                    fnBlock = defaultBlock,
                ) ?: return@withFunctionRenderScope ""
            val fnDoc = renderKDocFromAttributes(tItem.attrs, indent)
            val retType = extractReturnSynType(cleanSig.output)
            val shadows = computeReassignedParamShadows(cleanSig, defaultBlock, "$indent    ", selfTypeName = selfTp)
            val body = renderBlock(defaultBlock, indent, selfTypeName = selfTp, returnType = retType, leadingInjectedLines = shadows, allowExpressionBody = true)
            "$fnDoc$indent${sigParts.header} $body"
        }
    } finally {
        currentEnclosingTraitDecl = prevEnclTrait
        currentTraitAssocParamNames = prevTraitAssocNames
        currentImplAssocTypes = prevImplAssocs
    }
}

private fun mergeWhereClauses(baseWhereClause: String, extraClauses: List<String>): String {
    if (extraClauses.isEmpty()) return baseWhereClause
    val existing =
        if (baseWhereClause.startsWith(" where ")) {
            baseWhereClause
                .removePrefix(" where ")
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        } else {
            emptyList()
        }
    val merged = (existing + extraClauses).distinct()
    return if (merged.isEmpty()) "" else " where ${merged.joinToString(", ")}"
}

private fun KotlinJ2KEmitter.synthesizeCalledNonSuperTraitDefaultFns(impl: Item.Impl): List<ImplItem.Fn> {
    val tPath = impl.traitPath?.path ?: return emptyList()
    val traitKt = tPath.lastKotlinTypeName() ?: return emptyList()
    if (traitKt in currentAttachedStructSuperTraitBaseNames) return emptyList()
    val traitDecl = lookupDeclaredTraitAst(traitKt, tPath) ?: return emptyList()
    val implementedRawNames =
        impl.items
            .filterIsInstance<ImplItem.Fn>()
            .filterNot(::implItemHasDocOnlyCfg)
            .mapTo(hashSetOf()) { it.sig.cleanFnName() }
    val defaultTraitFns =
        traitDecl.items
            .filterIsInstance<TraitItem.Fn>()
            .filter {
                it.default != null &&
                    !traitItemHasDocOnlyCfg(it) &&
                    it.sig.hasSelfReceiver() &&
                    it.sig.cleanFnName() !in implementedRawNames
            }.associateBy { it.sig.cleanFnName() }
    if (defaultTraitFns.isEmpty()) return emptyList()

    fun collectSelfCalls(block: Block, out: MutableSet<String>) {
        val visitor =
            object : Visit() {
                override fun visitExprMethodCall(e: Expr.MethodCall) {
                    val recv = unwrapParenOrGroupExpr(e.receiver)
                    if (recv is Expr.Path && recv.qself == null && recv.path.isIdent("self")) {
                        out += e.method.toString().removePrefix("r#")
                    }
                    super.visitExprMethodCall(e)
                }
            }
        visitor.visitBlock(block)
    }

    val worklist = ArrayDeque<String>()
    val initialCalls = linkedSetOf<String>()
    for (m in impl.items.filterIsInstance<ImplItem.Fn>()) {
        if (!implItemHasDocOnlyCfg(m)) collectSelfCalls(m.block, initialCalls)
    }
    worklist.addAll(initialCalls)
    val neededRawNames = linkedSetOf<String>()
    while (worklist.isNotEmpty()) {
        val name = worklist.removeFirst()
        val tFn = defaultTraitFns[name] ?: continue
        if (!neededRawNames.add(name)) continue
        val nested = linkedSetOf<String>()
        collectSelfCalls(tFn.default!!, nested)
        worklist.addAll(nested)
    }
    val implTypeParamRawNames =
        impl.generics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
            .mapTo(hashSetOf()) { it.ident.cleanIdent() }
    return defaultTraitFns.entries
        .filter { it.key in neededRawNames }
        .map { (_, tItem) ->
            val (safeSig, safeBlock) =
                renameCollidingSynthesizedMethodTypeParams(tItem.sig, tItem.default!!, implTypeParamRawNames)
            ImplItem.Fn(
                attrs = tItem.attrs,
                vis = Visibility.Inherited,
                modifiers = tItem.modifiers,
                sig = safeSig,
                block = safeBlock,
            )
        }
}

private fun renameCollidingSynthesizedMethodTypeParams(
    sig: Signature,
    block: Block,
    ownerTypeParamRawNames: Set<String>,
): Pair<Signature, Block> {
    if (ownerTypeParamRawNames.isEmpty()) return sig to block
    val renames = linkedMapOf<String, String>()
    val used =
        ownerTypeParamRawNames.toMutableSet().apply {
            sig.generics.params
                .toList()
                .filterIsInstance<GenericParam.TypeParam>()
                .forEach { add(it.ident.cleanIdent()) }
        }
    for (gp in sig.generics.params.toList()) {
        if (gp is GenericParam.TypeParam) {
            val raw = gp.ident.cleanIdent()
            if (raw in ownerTypeParamRawNames) {
                var idx = 1
                var cand = "$raw$idx"
                while (cand in used) {
                    idx++
                    cand = "$raw$idx"
                }
                used += cand
                renames[raw] = cand
            }
        }
    }
    if (renames.isEmpty()) return sig to block
    fun rewriteSingleSegmentPath(path: Path): Path {
        val segs = path.segments.toList()
        if (segs.size != 1) return path
        val replacement = renames[segs[0].cleanIdent()] ?: return path
        val updated = segs[0].copy(ident = Ident.new(replacement, segs[0].ident.span()))
        val newSegs = PathSegmentList()
        newSegs.push(updated) { PathSep.default() }
        return Path(leadingColon = path.leadingColon, segments = newSegs)
    }
    val folder =
        object : Fold() {
            override fun foldSignature(sig: Signature): Signature {
                val folded = super.foldSignature(sig)
                val newParams = GenericParamList()
                for (gp in folded.generics.params.toList()) {
                    val updated =
                        if (gp is GenericParam.TypeParam) {
                            val replacement = renames[gp.ident.cleanIdent()]
                            if (replacement != null) gp.copy(ident = Ident.new(replacement, gp.ident.span())) else gp
                        } else {
                            gp
                        }
                    newParams.push(updated) { Comma.default() }
                }
                return folded.copy(generics = folded.generics.copy(params = newParams))
            }

            override fun foldType(t: SynType): SynType {
                val folded = super.foldType(t)
                return if (folded is SynType.Path && folded.qself == null) {
                    folded.copy(path = rewriteSingleSegmentPath(folded.path))
                } else {
                    folded
                }
            }

            override fun foldExprPath(exprPath: Expr.Path): Expr.Path {
                val folded = super.foldExprPath(exprPath)
                return if (folded.qself == null) {
                    folded.copy(path = rewriteSingleSegmentPath(folded.path))
                } else {
                    folded
                }
            }
        }
    return folder.foldSignature(sig) to folder.foldBlock(block)
}

private fun KotlinJ2KEmitter.findUnconstrainedBlanketTraitImplFnBlock(
    traitName: String,
    rawFnName: String,
    requiresSelfReceiver: Boolean,
): Block? {
    if (!requiresSelfReceiver) return null
    for (candidate in file.items) {
        if (candidate !is Item.Impl || itemHasDocOnlyCfg(candidate)) continue
        if (candidate.traitPath?.path?.lastKotlinTypeName() != traitName) continue
        if (candidate.generics.whereClause != null) continue
        val singleTp =
            candidate.generics.params
                .toList()
                .singleOrNull() as? GenericParam.TypeParam ?: continue
        val hasConstraint =
            singleTp.bounds.toList().any { b ->
                when (b) {
                    is TypeParamBound.Trait -> b.maybe == null && b.path.lastCleanIdent() !in IGNORED_TRAIT_BOUNDS
                    else -> false
                }
            }
        if (hasConstraint) continue
        val selfPath = (unwrapSynType(candidate.selfType) as? SynType.Path)?.takeIf { it.qself == null && it.path.segments.len() == 1 } ?: continue
        if (selfPath.path.lastCleanIdent() != singleTp.ident.cleanIdent()) continue
        val matchedFn =
            candidate.items
                .filterIsInstance<ImplItem.Fn>()
                .firstOrNull { !implItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() && it.sig.cleanFnName() == rawFnName }
        if (matchedFn != null) {
            val tpName = singleTp.ident.cleanIdent()
            if (synNodeMentionsRawIdent(tpName) { it.visitBlock(matchedFn.block) } ||
                synNodeMentionsRawIdent("Self") { it.visitBlock(matchedFn.block) }
            ) {
                continue
            }
            return matchedFn.block
        }
    }
    return null
}

private fun KotlinJ2KEmitter.inspectTraitDefaultMethodRequirements(
    item: Item.Trait,
    traitName: String,
    assocTypeNames: List<String>,
    traitInstanceMethodRawNames: Set<String>,
    memberSelfType: String,
): Triple<List<String>, Set<String>, Boolean> {
    val defaultBlocks =
        item.items
            .filterIsInstance<TraitItem.Fn>()
            .mapNotNull { it.default }
    if (defaultBlocks.isEmpty()) return Triple(emptyList(), emptySet(), false)
    val scopeItems = TranslationSession.sharedModuleFile?.items ?: file.items
    val selfWrappingAdapterMethods =
        item.items
            .filterIsInstance<TraitItem.Fn>()
            .filter { !traitItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() }
            .mapNotNull { tItem ->
                val retSyn = (tItem.sig.output as? ReturnType.TypeReturn)?.ty ?: return@mapNotNull null
                if (!synTypeHasSelfInsideInvariantTypeArg(retSyn)) return@mapNotNull null
                val wrapperSimple = unwrapSynType(retSyn).unqualifiedPath()?.lastKotlinTypeName() ?: return@mapNotNull null
                val hasAdapter =
                    "$wrapperSimple.as$traitName" in headerContext.crateCompanionExtensionSubpackages ||
                        scopeItems.filterIsInstance<Item.Impl>().any { impl ->
                            isEligibleConditionalTraitImplForAdapter(impl, scopeItems) == (wrapperSimple to traitName)
                        }
                if (hasAdapter) tItem.sig.cleanFnName() else null
            }.toSet()
    val calledFns = linkedSetOf<String>()
    var callsTraitMethodOnNonSelf = false
    var callsSelfWrappingAdapter = false
    var hasAnyMethodCall = false
    val visitor =
        object : ScopedBlockAstVisitor() {
            override fun visitExprCall(e: Expr.Call) {
                (unwrapParenOrGroupExpr(e.func) as? Expr.Path)?.path?.lastCleanIdent()?.let { calledFns += it }
                super.visitExprCall(e)
            }

            override fun visitExprMethodCall(e: Expr.MethodCall) {
                hasAnyMethodCall = true
                val rawMethod = e.method.toString().removePrefix("r#")
                val isSelfReceiver = (unwrapParenOrGroupExpr(e.receiver) as? Expr.Path)?.takeIf { it.qself == null }?.path?.isIdent("self") == true
                if (!isSelfReceiver && rawMethod in traitInstanceMethodRawNames) {
                    callsTraitMethodOnNonSelf = true
                }
                if (isSelfReceiver && rawMethod in selfWrappingAdapterMethods) {
                    callsSelfWrappingAdapter = true
                }
                super.visitExprMethodCall(e)
            }
        }
    for (blk in defaultBlocks) visitor.visitBlock(blk)
    if (calledFns.isEmpty() && !callsTraitMethodOnNonSelf && !callsSelfWrappingAdapter && !(hasAnyMethodCall && assocTypeNames.isNotEmpty())) {
        return Triple(emptyList(), emptySet(), false)
    }

    var requiresSelfBound = callsTraitMethodOnNonSelf || callsSelfWrappingAdapter
    val assocSet = assocTypeNames.toSet()
    val requiredAssocs = linkedSetOf<String>()
    if (hasAnyMethodCall && assocSet.isNotEmpty()) {
        for (tItem in item.items) {
            if (tItem is TraitItem.AssocType) {
                val assocKt = rustTypeIdentToKotlin(tItem.ident.toString().removePrefix("r#"))
                if (assocKt in assocSet && tItem.bounds.toList().any { it is TypeParamBound.Trait && it.maybe == null }) {
                    requiredAssocs += assocKt
                }
            }
        }
    }
    for (fnRaw in calledFns) {
        val calleeFn = sameFileUniqueTopFn(fnRaw) ?: continue
        val fnParams =
            calleeFn.sig.generics.params
                .toList()
        for (gp in fnParams) {
            if (gp is GenericParam.TypeParam) {
                for (b in gp.bounds.toList()) {
                    if (b is TypeParamBound.Trait && b.maybe == null && b.path.lastKotlinTypeName() == traitName) {
                        requiresSelfBound = true
                    }
                }
            }
        }
        for (pred in calleeFn.sig.generics.whereClause
            ?.predicates
            ?.toList()
            .orEmpty()) {
            if (pred is WherePredicate.TypePredicate) {
                val targetKt = renderType(pred.boundedTy, memberSelfType)
                if (targetKt in assocSet && pred.bounds.toList().any { it is TypeParamBound.Trait && it.maybe == null }) {
                    requiredAssocs += targetKt
                }
                for (b in pred.bounds.toList()) {
                    if (b is TypeParamBound.Trait && b.maybe == null && b.path.lastKotlinTypeName() == traitName) {
                        requiresSelfBound = true
                    }
                }
            }
        }
        val liftedCalleeAssocs =
            liftDefaultlessAssocTypesFromBounds(
                combinedParams = fnParams,
                ownerWhere = null,
                fnWhere = calleeFn.sig.generics.whereClause,
            )
        val extraCalleeClauses =
            collectLiftedAssocExtraWhereClauses(
                liftedAssocs = liftedCalleeAssocs,
                combinedParams = fnParams,
                activeWhereClauses = listOfNotNull(calleeFn.sig.generics.whereClause),
                selfTypeName = null,
                excludeNames = emptySet(),
                existingWhereClause = "",
            )
        for (cl in extraCalleeClauses) {
            val targetAssoc = cl.substringBefore(':').trim()
            if (targetAssoc in assocSet) requiredAssocs += targetAssoc
        }
    }
    if (requiredAssocs.isEmpty()) return Triple(emptyList(), emptySet(), requiresSelfBound)

    val visitedTraits = linkedSetOf<String>()
    val queue = ArrayDeque<Item.Trait>()
    queue.addLast(item)
    val hierarchyTraits = mutableListOf<Item.Trait>()
    while (queue.isNotEmpty()) {
        val cur = queue.removeFirst()
        val curKt = rustTypeIdentToKotlin(cur.ident.toString().removePrefix("r#"))
        if (!visitedTraits.add(curKt)) continue
        hierarchyTraits += cur
        for (sup in cur.supertraits.toList()) {
            val supPath = (sup as? TypeParamBound.Trait)?.takeIf { it.maybe == null }?.path ?: continue
            val supKt = supPath.lastKotlinTypeName() ?: continue
            lookupDeclaredTraitAst(supKt, supPath)?.let(queue::addLast)
        }
    }

    val clauses = mutableListOf<String>()
    val nonCovariant = linkedSetOf<String>()
    for (trDecl in hierarchyTraits) {
        for (tItem in trDecl.items) {
            if (tItem !is TraitItem.AssocType) continue
            val assocKt = rustTypeIdentToKotlin(tItem.ident.toString().removePrefix("r#"))
            if (assocKt !in requiredAssocs) continue
            withBoundedTypeScope(boundedType = assocKt) {
                for (b in tItem.bounds.toList()) {
                    val rendered = renderTypeParamBound(b, selfTypeName = memberSelfType) ?: continue
                    val qualifiedBound =
                        if ((rendered == assocKt || rendered.headKotlinTypePath().simpleKotlinTypeName() == assocKt) &&
                            assocKt in inspector.declaredTraitsByName &&
                            !headerContext.packageName.isNullOrEmpty()
                        ) {
                            "${headerContext.packageName}.$rendered"
                        } else if (rendered == assocKt || rendered.headKotlinTypePath().simpleKotlinTypeName() == assocKt) {
                            null
                        } else {
                            rendered
                        } ?: continue
                    if (qualifiedBound != "Any" &&
                        !qualifiedBound.contains("->") &&
                        !qualifiedBound.startsWith("SimdElement")
                    ) {
                        clauses += "$assocKt : $qualifiedBound"
                        if ('<' in qualifiedBound && assocKt in KotlinTokenWalker(qualifiedBound.substringAfter('<')).collectFilteredIdentifiers()) {
                            nonCovariant += assocKt
                        }
                    }
                }
            }
        }
    }
    return Triple(clauses.distinct(), nonCovariant, requiresSelfBound)
}

private fun KotlinJ2KEmitter.isTraitAssocCovariantWithSupertraits(
    item: Item.Trait,
    assocKt: String,
    rawAssoc: String?,
): Boolean {
    val allowCovariantResult =
        "Result" !in importedSimpleNameToPkg &&
            "Result" !in inspector.declaredTypeNames &&
            "Result" !in headerContext.crateSymbolSubpackages
    if (rawAssoc != null) return isAssocTypeCovariantInTrait(item, rawAssoc, allowCovariantResult)
    if (!isAssocTypeCovariantInTrait(item, assocKt, allowCovariantResult)) return false
    val supertraitList = item.supertraits.toList()
    val inheritedFromAny =
        supertraitList.any { bound ->
            val path = (bound as? TypeParamBound.Trait)?.takeIf { it.maybe == null }?.path ?: return@any false
            val superKt = path.lastKotlinTypeName().orEmpty()
            assocKt in lookupTraitDefaultlessAssocTypes(superKt, path)
        }
    if (!inheritedFromAny) return false
    return supertraitList.all { bound ->
        val path = (bound as? TypeParamBound.Trait)?.takeIf { it.maybe == null }?.path ?: return@all true
        val superKt = path.lastKotlinTypeName().orEmpty()
        if (assocKt !in lookupTraitDefaultlessAssocTypes(superKt, path)) return@all true
        val superDecl = lookupDeclaredTraitAst(superKt, path) ?: return@all false
        isAssocTypeCovariantInTrait(superDecl, assocKt, allowCovariantResult)
    }
}

private fun KotlinJ2KEmitter.appendSyntheticCoreTraitBridges(
    item: Item.Trait,
    traitName: String,
    coreNsForOps: String,
    assocTypeNames: List<String>,
    memberSelfType: String,
    indent: String,
    traitSignatures: MutableMap<String, Int>,
    members: MutableList<String>,
) {
    if (!headerContext.rawAbiMode &&
        (headerContext.packageName == "$coreNsForOps.ops.arith" || headerContext.packageName == "$coreNsForOps.ops.bit")
    ) {
        val rhsParamType = collectGenericTypeParamNames(item.generics).firstOrNull()
        val outAssocType = assocTypeNames.firstOrNull { it == "Output" }
        if (outAssocType != null) {
            for (spec in CORE_TRAIT_OPERATOR_BRIDGES) {
                if (spec.traitName != traitName || spec.rustMethod !in currentTraitMethodRawNames) continue
                if (spec.takesRhs && rhsParamType == null) continue
                val sigKey = if (spec.takesRhs) "${spec.kotlinMethod}($rhsParamType)" else "${spec.kotlinMethod}()"
                if (reserveUniqueSignature(traitSignatures, sigKey)) {
                    val paramDecl = if (spec.takesRhs) "rhs: $rhsParamType" else ""
                    val argPass = if (spec.takesRhs) "rhs" else ""
                    members += "$indent    public ${spec.kotlinModifier} fun ${spec.kotlinMethod}($paramDecl): $outAssocType = ${spec.rustMethod}($argPass)"
                }
            }
        }
    }
    if (!headerContext.rawAbiMode &&
        headerContext.packageName == "$coreNsForOps.ops.drop" &&
        traitName == "Drop" &&
        reserveUniqueSignature(traitSignatures, "close()")
    ) {
        members += "$indent    public override fun close(): Unit = drop()"
    }
    if (!headerContext.rawAbiMode &&
        traitName == "Iterator" &&
        "Item" in assocTypeNames &&
        hasCrateDeclaredTrait("IntoIterator") &&
        reserveUniqueSignature(traitSignatures, "intoIter()")
    ) {
        val selfTypeParam = memberSelfType.headKotlinTypePath().simpleKotlinTypeName()
        if (selfTypeParam.isNotEmpty() && selfTypeParam != traitName) {
            members += "$indent    @Suppress(\"UNCHECKED_CAST\")\n$indent    public override fun intoIter(): $selfTypeParam = this as $selfTypeParam"
        }
    }
    if (!hasCrateDeclaredTrait("Iterator") && "Iterator" !in inspector.declaredTraitsByName) {
        extractIteratorSupertraitSpec(item.supertraits.toList(), memberSelfType)?.let { iterSuperSpec ->
            if (reserveUniqueSignature(traitSignatures, "next()")) {
                members += "$indent    public fun next(): ${iterSuperSpec.itemType}?"
            }
            if (iterSuperSpec.hasDoubleEnded && reserveUniqueSignature(traitSignatures, "nextBack()")) {
                members += "$indent    public fun nextBack(): ${iterSuperSpec.itemType}?"
            }
            if (iterSuperSpec.hasExactSize && reserveUniqueSignature(traitSignatures, "len()")) {
                val usizeTy = bindOrQualifyResolvedCrossSymbol("$coreNsForOps.Usize")
                members += "$indent    public fun len(): $usizeTy"
            }
        }
    }
}

internal inline fun <R> KotlinJ2KEmitter.withSignatureInspectionDefScope(block: () -> R): R {
    val prevInSigInspection = inSignatureInspectionDefScope
    val prevCompTyped = currentTypedLocals
    val prevCompSourceParams = currentSourceParameterTypes
    val prevCompIntoParams = currentIntoSubstitutedParams
    val prevCompIterable = currentIterableLocals
    val prevCompNullable = currentNullableLocals
    val prevCompMutList = currentMutableListLocals
    val prevCompVec = currentVecLocals
    val prevCompNumKinds = currentFunctionParamNumericKinds
    inSignatureInspectionDefScope = true
    scopeBuilder.enterDef()
    return try {
        block()
    } finally {
        scopeBuilder.exitDef()
        inSignatureInspectionDefScope = prevInSigInspection
        currentTypedLocals = prevCompTyped
        currentSourceParameterTypes = prevCompSourceParams
        currentIntoSubstitutedParams = prevCompIntoParams
        currentIterableLocals = prevCompIterable
        currentNullableLocals = prevCompNullable
        currentMutableListLocals = prevCompMutList
        currentVecLocals = prevCompVec
        currentFunctionParamNumericKinds = prevCompNumKinds
    }
}

private fun KotlinJ2KEmitter.appendUniqueReceiverlessTraitCompanion(
    item: Item.Trait,
    isLocalItem: Boolean,
    assocTypeNames: List<String>,
    indent: String,
    prevTraitAssoc: Set<String>,
    prevTraitTypeParams: Set<String>,
    prevTraitConstParams: Set<String>,
    members: MutableList<String>,
) {
    if (isLocalItem || !item.generics.params.isEmpty() || assocTypeNames.isNotEmpty()) return
    val traitItems = item.items
    val receiverlessTraitFns =
        traitItems
            .filterIsInstance<TraitItem.Fn>()
            .filter { !traitItemHasDocOnlyCfg(it) && !it.sig.hasSelfReceiver() }
    if (receiverlessTraitFns.isEmpty()) return

    val rawTraitIdent = item.ident.toString()
    val moduleItems = (TranslationSession.sharedModuleFile?.items ?: file.items).toList() + activeLocalBlockItems
    val uniqueImpl =
        moduleItems
            .filterIsInstance<Item.Impl>()
            .singleOrNull { implItem ->
                val traitPath = implItem.traitPath?.path
                !itemHasDocOnlyCfg(implItem) &&
                    implItem.generics.params.isEmpty() &&
                    traitPath?.lastIdentText() == rawTraitIdent
            } ?: return

    val savedTraitAssoc = currentTraitAssocParamNames
    val savedActiveTypeParams = activeTypeParamNames
    val savedActiveConstParams = activeConstParamNames
    val companionMethods =
        try {
            currentTraitAssocParamNames = prevTraitAssoc
            activeTypeParamNames = prevTraitTypeParams
            activeConstParamNames = prevTraitConstParams
            val concreteSelfType = renderType(uniqueImpl.selfType, selfTypeName = null)
            val directOwner = extractDirectOwnerTypeName(uniqueImpl.selfType, uniqueImpl.generics)
            val isLocalAttached =
                directOwner != null && directOwner in inspector.attachableTypeNames && TranslationSession.sharedModuleFile == null
            val implItems = uniqueImpl.items
            val implFnsByRawName =
                implItems
                    .filterIsInstance<ImplItem.Fn>()
                    .filter { !implItemHasDocOnlyCfg(it) }
                    .associateBy { it.sig.cleanFnName() }
            val companionSigs = linkedMapOf<String, Int>()
            val implTraitPath = uniqueImpl.traitPath!!.path
            val rawImplTrait = implTraitPath.lastCleanIdent()
            receiverlessTraitFns.mapNotNull { tFn ->
                val rawFnName = tFn.sig.cleanFnName()
                val implFn = implFnsByRawName[rawFnName] ?: return@mapNotNull null
                val sigHeader =
                    withGenericParamScope(implFn.sig.generics) {
                        withSignatureInspectionDefScope {
                            renderFunctionSignature(
                                sig = implFn.sig,
                                visPrefix = "public ",
                                openPrefix = "",
                                selfTypeName = concreteSelfType,
                                ownerGenerics = null,
                                scopeSignatures = companionSigs,
                                isInterfaceMethod = false,
                                isCompanionMember = true,
                                fnBlock = implFn.block,
                            )
                        }
                    } ?: return@mapNotNull null
                val ktFnName = rustFunctionIdentToKotlin(implFn.sig.ident.toString())
                val targetCall =
                    if (isLocalAttached ||
                        (
                            concreteSelfType.headKotlinTypePath() in COMPANION_CAPABLE_VALUE_TYPES &&
                                rawImplTrait in setOf("From", "TryFrom", "Step") &&
                                !implFn.sig.inputs.isEmpty()
                        )
                    ) {
                        "$concreteSelfType.$ktFnName"
                    } else {
                        disambiguateReceiverlessTraitImplFnName(implTraitPath, ktFnName, uniqueImpl.selfType)
                    }
                val forwardArgs = extractSigHeaderForwardArgs(sigHeader)
                val doc = renderKDocFromAttributes(implFn.attrs.ifEmpty { tFn.attrs }, "$indent        ")
                "$doc$indent        $sigHeader = $targetCall(${forwardArgs.joinToString(", ")})"
            }
        } finally {
            currentTraitAssocParamNames = savedTraitAssoc
            activeTypeParamNames = savedActiveTypeParams
            activeConstParamNames = savedActiveConstParams
        }
    if (companionMethods.isNotEmpty()) {
        members += "$indent    public companion object {\n${companionMethods.joinToString("\n")}\n$indent    }"
    }
}

internal fun extractSigHeaderForwardArgs(sigHeader: String): List<String> =
    SignatureForwardArgWalker(sigHeader).extractArgs()

private class SignatureForwardArgWalker(
    source: String,
) : KotlinTokenWalker(source) {
    fun extractArgs(): List<String> {
        val funTokenIdx = tokens.indices.firstOrNull { identTextAt(it) == "fun" } ?: return emptyList()
        var idx = funTokenIdx + 1
        while (idx < tokens.size) {
            when (punctAt(idx)) {
                '<' -> {
                    val closeAngle = findMatchingTypeAngleToken(idx)
                    idx = if (closeAngle > idx) closeAngle + 1 else idx + 1
                }
                '(' -> break
                else -> idx++
            }
        }
        if (punctAt(idx) != '(') return emptyList()
        val closeParenIdx = findMatchingParenToken(idx)
        if (closeParenIdx <= idx) return emptyList()
        val body = source.substring(tokens[idx].end, tokens[closeParenIdx].start).trim()
        if (body.isEmpty()) return emptyList()
        return splitTopLevelCommaList(body).mapNotNull { entry ->
            val paramHead = entry.substringBefore(':').trim()
            paramHead.substringAfterLast(' ').takeIf { it.isNotEmpty() }
        }
    }
}

internal fun KotlinJ2KEmitter.stdlibIteratorTypeName(): String {
    val iteratorShadowed =
        "Iterator" in inspector.declaredTypeNames ||
            "Iterator" in headerContext.moduleDeclaredTypeNames ||
            extraTypePathImports.any { it.endsWith(".Iterator") || it.endsWith(".Iterator as Iterator") } ||
            inspector.allUseItems.any { useItem ->
                val leaves = mutableListOf<UseLeaf>()
                collectUseLeaves(useItem.tree, emptyList(), leaves)
                leaves.any { (it.alias ?: it.segments.lastOrNull())?.removePrefix("r#") == "Iterator" }
            }
    return if (iteratorShadowed) "kotlin.collections.Iterator" else "Iterator"
}

internal fun KotlinJ2KEmitter.renderItemTraitAlias(
    item: Item.TraitAlias,
    indent: String,
    scopeSignatures: MutableMap<String, Int> = topLevelSignatureCounts,
    isLocalItem: Boolean = false,
): String {
    val name = rustTypeIdentToKotlin(item.ident.toString())
    if (!reserveUniqueSignature(scopeSignatures, "type:$name")) return ""
    val (sb, vis) = beginItemHeaderAndVisibility(renderLeadingTrivia(item, indent), item.attrs, item.vis, indent, isLocalItem)
    val aliasSelfType = name + renderTypeArgumentsFromGenerics(item.generics)
    val typeParams = renderTypeParameters(item.generics, selfTypeName = aliasSelfType)
    val bounds =
        withBoundedTypeScope(boundedType = aliasSelfType) {
            val rawBounds = item.bounds.toList()
            rawBounds.mapNotNull { renderTypeParamBound(it, selfTypeName = aliasSelfType) }.distinct()
        }
    sb.append("${indent}${vis}interface $name$typeParams")
    if (bounds.isNotEmpty()) sb.append(" : ").append(bounds.joinToString(", "))
    return sb.toString()
}

internal fun KotlinJ2KEmitter.collectBoundsForNamedGenericParam(
    generics: Generics,
    targetParamKt: String,
    selfTypeName: String? = null,
): List<TypeParamBound> {
    val bounds = mutableListOf<TypeParamBound>()
    for (gp in generics.params.toList()) {
        if (gp is GenericParam.TypeParam && rustTypeIdentToKotlin(gp.ident.toString()) == targetParamKt) {
            bounds.addAll(gp.bounds.toList())
        }
    }
    for (pred in generics.wherePredicatesList()) {
        if (pred is WherePredicate.TypePredicate) {
            val rawBoundedParam =
                (unwrapSynType(pred.boundedTy) as? SynType.Path)
                    ?.takeIf { it.qself == null }
                    ?.path
                    ?.singleSegment()
                    ?.takeIf { it.arguments is PathArguments.None }
                    ?.let { rustTypeIdentToKotlin(it.ident.toString()) }
            if (rawBoundedParam == targetParamKt || renderType(pred.boundedTy, selfTypeName) == targetParamKt) {
                bounds.addAll(pred.bounds.toList())
            }
        }
    }
    return bounds
}

internal fun KotlinJ2KEmitter.extractFnTraitClosureReceiver(item: Item.Impl): Pair<String, String>? {
    val selfPath = unwrapSynType(item.selfType) as? SynType.Path ?: return null
    if (selfPath.qself != null) return null
    val selfSegs = selfPath.path.segments.toList()
    if (selfSegs.size != 1 || selfSegs[0].arguments !is PathArguments.None) return null
    val selfParamName = rustTypeIdentToKotlin(selfSegs[0].ident.toString())
    if (selfParamName !in collectGenericTypeParamNames(item.generics)) return null

    for (bound in collectBoundsForNamedGenericParam(item.generics, selfParamName)) {
        if (bound is TypeParamBound.Trait) {
            val lastSeg = bound.path.segments.last() ?: continue
            if (lastSeg.ident.toString() in setOf("Fn", "FnMut", "FnOnce") && lastSeg.arguments is PathArguments.Parenthesized) {
                return selfParamName to renderPathAsType(bound.path, selfTypeName = null)
            }
        }
    }
    return null
}

private fun KotlinJ2KEmitter.filterErasedImplGenerics(
    generics: Generics,
    erasedTpNames: Set<String>,
): Generics {
    if (erasedTpNames.isEmpty()) return generics
    val filteredParams = GenericParamList()
    for (gp in generics.params.toList()) {
        if (gp is GenericParam.TypeParam && rustTypeIdentToKotlin(gp.ident.cleanIdent()) in erasedTpNames) {
            continue
        }
        filteredParams.push(gp) { Comma.default() }
    }
    val oldWhere = generics.whereClause
    val filteredWhere =
        if (oldWhere != null) {
            val keptPreds = WherePredicateList()
            for (pred in oldWhere.predicates.toList()) {
                val drop =
                    pred is WherePredicate.TypePredicate &&
                        renderType(pred.boundedTy, null).headKotlinTypePath() in erasedTpNames
                if (!drop) keptPreds.push(pred) { Comma.default() }
            }
            if (keptPreds.isEmpty()) null else oldWhere.copy(predicates = keptPreds)
        } else {
            null
        }
    return if (filteredParams.isEmpty() && filteredWhere == null) {
        Generics()
    } else {
        generics.copy(params = filteredParams, whereClause = filteredWhere)
    }
}

private fun KotlinJ2KEmitter.isAttachedDynTraitCompanionImplFor(
    impl: Item.Impl,
    targetTraitName: String? = null,
): String? {
    if (itemHasDocOnlyCfg(impl) || !impl.generics.params.isEmpty() || impl.generics.whereClause != null) return null
    val implTraitPath = impl.traitPath?.path ?: return null
    val dynObj = unwrapSynType(impl.selfType) as? SynType.TraitObject ?: return null
    val primaryTraitBounds =
        dynObj.bounds.toList().filter { b ->
            when (b) {
                is TypeParamBound.LifetimeBound -> false
                is TypeParamBound.Trait -> b.path.lastKotlinTypeName() !in setOf("Send", "Sync", "Unpin")
                else -> true
            }
        }
    val singleDynTrait = (primaryTraitBounds.singleOrNull() as? TypeParamBound.Trait)?.takeIf { it.maybe == null } ?: return null
    val dynTraitKt = singleDynTrait.path.lastKotlinTypeName() ?: return null
    if (targetTraitName != null && dynTraitKt != targetTraitName) return null
    if (dynTraitKt !in inspector.declaredTraitsByName &&
        activeLocalBlockItems.none { it is Item.Trait && !itemHasDocOnlyCfg(it) && rustTypeIdentToKotlin(it.ident.toString()) == dynTraitKt }
    ) {
        return null
    }
    if (isImplicitStdlibSupertraitPath(implTraitPath)) return null
    val superTraitKt = implTraitPath.lastKotlinTypeName() ?: return null
    val superTraitDecl = lookupDeclaredTraitAst(superTraitKt, implTraitPath) ?: return null
    if (!superTraitDecl.generics.params.isEmpty() ||
        isSelfParameterizedTraitName(superTraitKt) ||
        lookupTraitDefaultlessAssocTypes(superTraitKt, implTraitPath).isNotEmpty()
    ) {
        return null
    }
    return dynTraitKt
}

private fun KotlinJ2KEmitter.collectAttachedDynTraitCompanionImplSpecs(
    traitName: String,
    indent: String,
    isLocalItem: Boolean,
    prevTraitAssoc: Set<String>,
    prevTraitTypeParams: Set<String>,
    prevTraitConstParams: Set<String>,
): List<Pair<String, List<String>>> {
    val moduleItems =
        buildList {
            addAll(file.items)
            val sharedItems = TranslationSession.sharedModuleFile?.items
            if (sharedItems != null && sharedItems !== file.items) {
                addAll(sharedItems)
            }
            addAll(activeLocalBlockItems)
        }
    val matchingImpls =
        moduleItems
            .filterIsInstance<Item.Impl>()
            .filter { isAttachedDynTraitCompanionImplFor(it, targetTraitName = traitName) == traitName }
    if (matchingImpls.isEmpty()) return emptyList()
    val savedTraitAssoc = currentTraitAssocParamNames
    val savedActiveTypeParams = activeTypeParamNames
    val savedActiveConstParams = activeConstParamNames
    return try {
        currentTraitAssocParamNames = prevTraitAssoc
        activeTypeParamNames = prevTraitTypeParams
        activeConstParamNames = prevTraitConstParams
        matchingImpls.mapNotNull { impl ->
            val implTraitPath = impl.traitPath?.path ?: return@mapNotNull null
            val superRendered = renderPathAsType(implTraitPath, selfTypeName = null)
            val superBase = superRendered.headKotlinTypePath().simpleKotlinTypeName()
            ensureCrateSubpackageTypeImport(superBase)
            val superMemberSpecs =
                collectLocalSupertraitMemberSpecs(
                    listOf(superRendered),
                    includeReceiverlessMethods = true,
                    ownerIsPublic = false,
                )
            val compSigs = linkedMapOf<String, Int>()
            val renderedMembers = mutableListOf<String>()
            val prevAttachedTrait = currentAttachedImplTraitPath
            val prevAttachedSelf = currentAttachedImplSelfSynType
            currentAttachedImplTraitPath = implTraitPath
            currentAttachedImplSelfSynType = impl.selfType
            try {
                withOwnerSupertraitScope(listOf(superRendered), ownerIsPublic = false, includeReceiverlessMethods = true) {
                    for (implItem in impl.items) {
                        when (implItem) {
                            is ImplItem.Const -> {
                                if (implItemHasDocOnlyCfg(implItem)) continue
                                val constKt = rustConstIdentToKotlin(implItem.ident.toString())
                                val isOver = constKt in superMemberSpecs.abstractConstSpecs
                                renderedMembers +=
                                    renderImplItemConst(
                                        item = implItem,
                                        indent = "$indent        ",
                                        selfTypeName = traitName,
                                        scopeSignatures = compSigs,
                                        isLocalItem = isLocalItem,
                                        isOverride = isOver,
                                    )
                            }
                            is ImplItem.Fn -> {
                                if (implItemHasDocOnlyCfg(implItem)) continue
                                renderedMembers +=
                                    renderImplItemFn(
                                        item = implItem,
                                        indent = "$indent        ",
                                        selfTypeName = traitName,
                                        ownerGenerics = null,
                                        implGenerics = impl.generics,
                                        scopeSignatures = compSigs,
                                        asTopLevelExtension = false,
                                        isCompanionMember = true,
                                        isLocalItem = isLocalItem,
                                    )
                            }
                            else -> {}
                        }
                    }
                }
            } finally {
                currentAttachedImplTraitPath = prevAttachedTrait
                currentAttachedImplSelfSynType = prevAttachedSelf
            }
            superRendered to renderedMembers
        }
    } finally {
        currentTraitAssocParamNames = savedTraitAssoc
        activeTypeParamNames = savedActiveTypeParams
        activeConstParamNames = savedActiveConstParams
    }
}

internal fun KotlinJ2KEmitter.renderStandaloneItemImpl(
    item: Item.Impl,
    indent: String,
    scopeSignatures: MutableMap<String, Int> = topLevelSignatureCounts,
    isLocalItem: Boolean = false,
): String {
    if (!isLocalItem && isRedundantAutoTraitDynForwardingImpl(item)) {
        return ""
    }
    if (!isLocalItem && !headerContext.rawAbiMode && isRedundantRefForwardingCmpImpl(item)) {
        return ""
    }
    if (isAttachedDynTraitCompanionImplFor(item) != null) {
        return ""
    }
    if (!isLocalItem &&
        !headerContext.rawAbiMode &&
        item.traitPath?.path?.lastKotlinTypeName() == "IntoIterator" &&
        hasCrateDeclaredTrait("Iterator")
    ) {
        val selfTpIdent = singleUnqualifiedPathIdent(unwrapSynType(item.selfType))
        val isBlanketIteratorImpl =
            selfTpIdent != null &&
                item.generics.params
                    .toList()
                    .filterIsInstance<GenericParam.TypeParam>()
                    .any { gp ->
                        gp.ident.cleanIdent() == selfTpIdent &&
                            gp.bounds.toList().any { b -> b is TypeParamBound.Trait && b.maybe == null && b.path.lastKotlinTypeName() == "Iterator" }
                    }
        if (isBlanketIteratorImpl) {
            return ""
        }
    }
    val implGenerics = projectStandaloneSelfTraitBound(item)
    val isBorrowedSliceImpl = borrowedSliceImplElement(item) != null
    val standaloneTraitDeclForSlice =
        if (isBorrowedSliceImpl) {
            item.traitPath
                ?.path
                ?.lastKotlinTypeName()
                ?.let { lookupDeclaredTraitAst(it, item.traitPath?.path) }
        } else {
            null
        }
    val writableSliceReceivers = borrowedSliceReceiverMethods(item, standaloneTraitDeclForSlice).filterValues { it }.keys
    val implComments = (renderLeadingTrivia(item, indent) + renderKDocFromAttributes(item.attrs, indent)).trimEnd()
    val closureRecv = extractFnTraitClosureReceiver(item)
    val prevSubst = substitutedTypeParamTypes
    val prevStandaloneImplItem = currentStandaloneImplItem
    val prevStandaloneTraitPath = currentStandaloneImplTraitPath
    val prevStandaloneSelfTy = currentStandaloneImplSelfSynType
    val prevStandaloneReceiverlessTargets = currentStandaloneImplReceiverlessFnTargets
    val prevAssocTypes = currentImplAssocTypes
    val prevAssocParamNameByOwner = currentAssocParamNameByOwner
    val prevTypeParamAssocBindings = currentTypeParamAssocBindings
    val prevInTopLevelExtension = inTopLevelExtensionImpl
    val implLiftedSpec =
        liftDisambiguatedAssocTypesFromBounds(
            combinedParams = implGenerics.params.toList(),
            ownerWhere = null,
            fnWhere = null,
            implWhere = implGenerics.whereClause,
        )
    if (implLiftedSpec.byOwnerAndAssoc.isNotEmpty()) {
        currentAssocParamNameByOwner = prevAssocParamNameByOwner + implLiftedSpec.byOwnerAndAssoc
    }
    val implExplicitAssocBindings = collectExplicitAssocBindingsFromGenerics(implGenerics)
    if (implExplicitAssocBindings.isNotEmpty()) {
        currentTypeParamAssocBindings = prevTypeParamAssocBindings + implExplicitAssocBindings
    }
    val implSubst =
        withGenericParamScope(implGenerics) {
            if (closureRecv != null) {
                mapOf(closureRecv.first to closureRecv.second)
            } else {
                val rawSelfPathName =
                    (unwrapSynType(item.selfType) as? SynType.Path)
                        ?.takeIf { it.qself == null && it.path.segments.size == 1 }
                        ?.path
                        ?.lastKotlinTypeName()
                extractFnTraitSubstitutions(
                    implGenerics.params.toList(),
                    implGenerics.whereClause,
                    null,
                ).let { raw ->
                    if (rawSelfPathName != null && rawSelfPathName in raw) {
                        raw - rawSelfPathName
                    } else {
                        raw
                    }
                }
            }
        }
    if (implSubst.isNotEmpty()) {
        substitutedTypeParamTypes = prevSubst + implSubst
    }
    inTopLevelExtensionImpl = true
    currentStandaloneImplItem = item
    currentStandaloneImplTraitPath = item.traitPath?.path
    currentStandaloneImplSelfSynType = item.selfType
    val selfPath = (unwrapSynType(item.selfType) as? SynType.Path)?.takeIf { it.qself == null }?.path
    val ownerAssocKey = selfPath?.lastKotlinTypeName()
    val implFormalRawTpNames =
        implGenerics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
            .mapTo(hashSetOf()) { it.ident.toString().removePrefix("r#") }
    val ownerFormalToActualSyn: Map<String, SynType> =
        if (ownerAssocKey != null) {
            val ownerFormalParams =
                (
                    file.findStructByKotlinName(ownerAssocKey)?.generics
                        ?: file.items
                            .filterIsInstance<Item.Enum>()
                            .firstOrNull { rustTypeIdentToKotlin(it.ident.toString()) == ownerAssocKey }
                            ?.generics
                )?.params
                    ?.toList()
                    ?.filterIsInstance<GenericParam.TypeParam>()
                    ?.map { it.ident.toString().removePrefix("r#") }
                    .orEmpty()
            val selfActualArgs =
                (
                    selfPath.segments
                        .toList()
                        .lastOrNull()
                        ?.arguments as? PathArguments.AngleBracketed
                )?.args
                    ?.toList()
                    ?.filterIsInstance<GenericArgument.TypeArg>()
                    ?.map { it.type }
                    .orEmpty()
            if (ownerFormalParams.isNotEmpty() && ownerFormalParams.size == selfActualArgs.size) {
                ownerFormalParams.zip(selfActualArgs).toMap()
            } else {
                emptyMap()
            }
        } else {
            emptyMap()
        }
    currentImplAssocTypes =
        buildMap {
            putAll(prevAssocTypes)
            if (ownerAssocKey != null) {
                for ((assocName, assocSyn) in inspector.ownerAssocTypes[ownerAssocKey].orEmpty()) {
                    val substituted =
                        if (ownerFormalToActualSyn.isNotEmpty()) {
                            resolveSpecializedOwnerAssocSynType(assocSyn, ownerFormalToActualSyn, implFormalRawTpNames)
                        } else {
                            assocSyn
                        }
                    if (substituted != null) {
                        put(assocName, substituted)
                    }
                }
            }
            for (implItem in item.items) {
                if (implItem is ImplItem.AssocType) put(implItem.ident.toString(), implItem.ty)
            }
        }
    return try {
        var selfTypeRendered = ""
        val traitPath = item.traitPath?.path
        val standaloneTraitKt = traitPath?.lastKotlinTypeName()
        var earlyExit = false
        var useFilteredForItem: List<Boolean> = emptyList()
        var erasedImplTypeParams: Set<String> = emptySet()
        var filteredImplGenerics = implGenerics
        withGenericParamScope(implGenerics) {
            selfTypeRendered = if (closureRecv != null) "(${closureRecv.second})" else renderType(item.selfType, selfTypeName = null)
            if (standaloneTraitKt != null && lookupDeclaredTraitAst(standaloneTraitKt) != null &&
                selfTypeRendered in collectGenericTypeParamNames(implGenerics)
            ) {
                val alreadyImplementsTrait =
                    collectBoundsForNamedGenericParam(implGenerics, selfTypeRendered).any { b ->
                        b is TypeParamBound.Trait &&
                            b.maybe == null &&
                            b.path.lastKotlinTypeName() == standaloneTraitKt
                    }
                if (alreadyImplementsTrait) {
                    earlyExit = true
                }
            }
            val unstrippedSelfTokens = KotlinTokenWalker(selfTypeRendered).collectFilteredIdentifiers().toSet()
            val strippedSelfTokens = KotlinTokenWalker(PhantomRawPointerTypeStripper.strip(selfTypeRendered)).collectFilteredIdentifiers().toSet()
            val unusedUnboundImplTypeParams =
                if (implGenerics.whereClause == null && traitPath != null && closureRecv == null) {
                    implGenerics.params
                        .toList()
                        .filterIsInstance<GenericParam.TypeParam>()
                        .filter { gp -> gp.bounds.isEmpty() }
                        .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                        .filterTo(linkedSetOf()) { it !in strippedSelfTokens }
                } else {
                    emptySet()
                }
            erasedImplTypeParams =
                implGenerics.params
                    .toList()
                    .filterIsInstance<GenericParam.TypeParam>()
                    .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                    .filterTo(linkedSetOf()) { (it in unstrippedSelfTokens && it !in strippedSelfTokens) || it in unusedUnboundImplTypeParams }
            filteredImplGenerics = filterErasedImplGenerics(implGenerics, erasedImplTypeParams)
            useFilteredForItem =
                if (!earlyExit && erasedImplTypeParams.isNotEmpty() && traitPath != null && closureRecv == null) {
                    item.items.map { implItem ->
                        if (implItem !is ImplItem.Fn || implItemHasDocOnlyCfg(implItem)) {
                            false
                        } else {
                            val previewOut = mutableListOf<String>()
                            val previewSigs = linkedMapOf<String, Int>()
                            withSignatureInspectionDefScope {
                                ImplBlockMemberEmitter(
                                    emitter = this,
                                    selfTypeName = selfTypeRendered,
                                    ownerGenerics = implGenerics,
                                    implGenerics = implGenerics,
                                    indent = indent,
                                    isLocalItem = isLocalItem,
                                    asTopLevelExtension = true,
                                    routeStaticsAndConstsToCompanion = false,
                                    instanceMembers = previewOut,
                                    instanceSignatures = previewSigs,
                                ).emitItems(listOf(implItem))
                            }
                            val strippedPreview = PhantomRawPointerTypeStripper.strip(previewOut.joinToString("\n"))
                            val funIdx = strippedPreview.indexOf("fun ")
                            val tailStart =
                                if (funIdx >= 0) {
                                    val afterFun = strippedPreview.substring(funIdx + 4).trimStart()
                                    if (afterFun.startsWith("<")) {
                                        val gt = afterFun.indexOf('>')
                                        if (gt >= 0) afterFun.substring(gt + 1) else afterFun
                                    } else {
                                        afterFun
                                    }
                                } else {
                                    strippedPreview
                                }
                            val usedTokens = KotlinTokenWalker(tailStart).collectFilteredIdentifiers().toSet()
                            erasedImplTypeParams.none { it in usedTokens }
                        }
                    }
                } else {
                    List(item.items.size) { false }
                }
        }
        if (earlyExit) return ""
        currentStandaloneImplReceiverlessFnTargets =
            if (!isLocalItem && traitPath != null && closureRecv == null) {
                val baseType = selfTypeRendered.headKotlinTypePath()
                val rawStandaloneTrait = traitPath.lastCleanIdent()
                buildMap {
                    for (implItem in item.items) {
                        if (implItem !is ImplItem.Fn || implItemHasDocOnlyCfg(implItem) || implItem.sig.hasSelfReceiver()) continue
                        val rawFnName = implItem.sig.cleanFnName()
                        if (rawStandaloneTrait in setOf("From", "TryFrom") && rawFnName in setOf("from", "try_from")) continue
                        val ktFnName = rustFunctionIdentToKotlin(implItem.sig.ident.toString())
                        val target =
                            if (baseType in COMPANION_CAPABLE_VALUE_TYPES &&
                                rawStandaloneTrait in setOf("From", "TryFrom", "Step") &&
                                implItem.sig.inputs
                                    .toList()
                                    .isNotEmpty()
                            ) {
                                "$baseType.$ktFnName"
                            } else {
                                disambiguateReceiverlessTraitImplFnName(traitPath, ktFnName, item.selfType)
                            }
                        put(rawFnName, target)
                    }
                }
            } else {
                emptyMap()
            }
        val renderedMembers = mutableListOf<String>()
        for ((idx, implItem) in item.items.withIndex()) {
            val activeGen = if (useFilteredForItem[idx]) filteredImplGenerics else implGenerics
            withGenericParamScope(activeGen) {
                ImplBlockMemberEmitter(
                    emitter = this,
                    selfTypeName = selfTypeRendered,
                    ownerGenerics = activeGen,
                    implGenerics = activeGen,
                    indent = indent,
                    isLocalItem = isLocalItem,
                    asTopLevelExtension = true,
                    routeStaticsAndConstsToCompanion = false,
                    instanceMembers = renderedMembers,
                    instanceSignatures = scopeSignatures,
                    writableSliceReceivers = writableSliceReceivers,
                ).emitItems(listOf(implItem))
            }
        }
        val opBridgeSpec =
            if (!isLocalItem && !headerContext.rawAbiMode && standaloneTraitKt != null) {
                CORE_TRAIT_OPERATOR_BRIDGES.firstOrNull { it.traitName == standaloneTraitKt }
            } else {
                null
            }
        val opBridgeSelfBase = selfTypeRendered.simpleKotlinTypeName()
        if (opBridgeSpec != null &&
            opBridgeSelfBase.isNotEmpty() &&
            opBridgeSelfBase !in KOTLIN_JVM_VALUE_TYPES &&
            opBridgeSelfBase !in setOf("Unit", "Any", "String", "BigInteger") &&
            opBridgeSelfBase !in collectGenericTypeParamNames(implGenerics)
        ) {
            val matchFn =
                item.items
                    .filterIsInstance<ImplItem.Fn>()
                    .firstOrNull { !implItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() && it.sig.cleanFnName() == opBridgeSpec.rustMethod }
            if (matchFn != null) {
                val activeGen = implGenerics
                withGenericParamScope(activeGen) {
                    val valueInputs =
                        matchFn.sig.inputs
                            .toList()
                            .filterIsInstance<FnArg.Typed>()
                    if ((!opBridgeSpec.takesRhs && valueInputs.isEmpty()) || (opBridgeSpec.takesRhs && valueInputs.size == 1)) {
                        val rhsTypeRendered = valueInputs.firstOrNull()?.let { renderType(it.patType.ty, selfTypeRendered) }
                        val retRendered =
                            extractReturnSynType(matchFn.sig.output)
                                ?.let { renderType(it, selfTypeRendered) }
                                ?: selfTypeRendered
                        val tpRendered = renderTypeParameters(activeGen, selfTypeName = selfTypeRendered)
                        val whereRendered = renderWhereClause(activeGen.whereClause, selfTypeName = selfTypeRendered, ownerGenerics = activeGen)
                        val sigKey =
                            if (opBridgeSpec.takesRhs) {
                                "ext:$opBridgeSelfBase.${opBridgeSpec.kotlinMethod}(${rhsTypeRendered.orEmpty()})"
                            } else {
                                "ext:$opBridgeSelfBase.${opBridgeSpec.kotlinMethod}()"
                            }
                        if (reserveUniqueSignature(scopeSignatures, sigKey)) {
                            val tpPrefix = if (tpRendered.isEmpty()) "" else "$tpRendered "
                            val paramDecl = if (opBridgeSpec.takesRhs) "rhs: $rhsTypeRendered" else ""
                            val argPass = if (opBridgeSpec.takesRhs) "rhs" else ""
                            val targetMethod = rustFunctionIdentToKotlin(opBridgeSpec.rustMethod)
                            renderedMembers +=
                                "${indent}public ${opBridgeSpec.kotlinModifier} fun $tpPrefix$selfTypeRendered.${opBridgeSpec.kotlinMethod}($paramDecl): $retRendered$whereRendered = this.$targetMethod($argPass)"
                        }
                    }
                }
            }
        }
        if (!isLocalItem && traitPath != null && closureRecv == null && standaloneTraitKt != null) {
            val selfBase = selfTypeRendered.simpleKotlinTypeName()
            val rawSelfUnwrapped = unwrapSynType(item.selfType)
            val selfTargetSyn = if (rawSelfUnwrapped is SynType.Reference) unwrapSynType(rawSelfUnwrapped.elem) else rawSelfUnwrapped
            val implTypeParamNames = collectGenericTypeParamNames(implGenerics)
            val selfIsConstrainedTypeParam =
                selfBase in implTypeParamNames &&
                    filteredImplGenerics.params.toList().any { gp ->
                        gp is GenericParam.TypeParam &&
                            rustTypeIdentToKotlin(gp.ident.cleanIdent()) == selfBase &&
                            gp.bounds.toList().any { b -> b is TypeParamBound.Trait && b.maybe == null }
                    }
            val isExternalConcreteReceiver =
                selfBase.isNotEmpty() &&
                    (selfBase !in inspector.declaredTypeNames || selfIsConstrainedTypeParam) &&
                    (selfBase !in implTypeParamNames || selfIsConstrainedTypeParam) &&
                    selfBase !in KOTLIN_JVM_VALUE_TYPES &&
                    selfBase !in setOf("Unit", "Any", "String") &&
                    (
                        selfTargetSyn is SynType.Ptr ||
                            (selfTargetSyn is SynType.Path && selfTargetSyn.qself == null) ||
                            (selfTargetSyn is SynType.Slice && isBorrowedSliceImpl)
                    )
            if (isExternalConcreteReceiver) {
                val traitDecl = inspector.declaredTraitsByName[standaloneTraitKt]
                if (traitDecl != null) {
                    val explicitMethodNames =
                        item.items
                            .filterIsInstance<ImplItem.Fn>()
                            .mapTo(hashSetOf()) { it.sig.cleanFnName() }
                    val synthDefaultFns =
                        traitDecl.items
                            .filterIsInstance<TraitItem.Fn>()
                            .filter { tItem ->
                                tItem.default != null &&
                                    !traitItemHasDocOnlyCfg(tItem) &&
                                    tItem.sig.hasSelfReceiver() &&
                                    tItem.sig.cleanFnName() !in explicitMethodNames
                            }.map { tItem ->
                                ImplItem.Fn(
                                    attrs = tItem.attrs,
                                    vis = Visibility.Inherited,
                                    modifiers = tItem.modifiers,
                                    sig = tItem.sig,
                                    block = tItem.default!!,
                                )
                            }
                    val isForeignSelfParamTrait =
                        selfBase !in inspector.declaredTypeNames &&
                            isSelfParameterizedTraitName(standaloneTraitKt) &&
                            !selfIsConstrainedTypeParam
                    val foreignAdapterName =
                        if (isForeignSelfParamTrait) {
                            "${selfTypeRendered.filter { it.isLetterOrDigit() }}${standaloneTraitKt}Adapter"
                        } else {
                            null
                        }
                    val emittedForeignAdapter =
                        if (foreignAdapterName != null && synthDefaultFns.isNotEmpty()) {
                            val reqFns =
                                traitDecl.items
                                    .filterIsInstance<TraitItem.Fn>()
                                    .filter { tItem ->
                                        !traitItemHasDocOnlyCfg(tItem) &&
                                            tItem.sig.hasSelfReceiver() &&
                                            tItem.default == null
                                    }
                            val adapterTargetSigs =
                                if (isBorrowedSliceImpl) {
                                    val traitDefaultNames =
                                        traitDecl.items
                                            .filterIsInstance<TraitItem.Fn>()
                                            .filter { !traitItemHasDocOnlyCfg(it) && it.default != null && it.sig.hasSelfReceiver() }
                                            .mapTo(hashSetOf()) { it.sig.cleanFnName() }
                                    val explicitOverrideSigs =
                                        item.items
                                            .filterIsInstance<ImplItem.Fn>()
                                            .filter {
                                                !implItemHasDocOnlyCfg(it) &&
                                                    it.sig.hasSelfReceiver() &&
                                                    it.sig.cleanFnName() in traitDefaultNames
                                            }.map { it.sig }
                                    (reqFns.map { it.sig } + explicitOverrideSigs).distinctBy { it.cleanFnName() }
                                } else {
                                    reqFns.map { it.sig }
                                }
                            val reqMethods =
                                adapterTargetSigs.mapNotNull { targetSig ->
                                    val mHeader =
                                        withGenericParamScope(targetSig.generics) {
                                            withSignatureInspectionDefScope {
                                                renderFunctionSignature(
                                                    sig = targetSig,
                                                    visPrefix = "public ",
                                                    openPrefix = "override ",
                                                    selfTypeName = foreignAdapterName,
                                                    ownerGenerics = filteredImplGenerics,
                                                    implGenerics = filteredImplGenerics,
                                                    scopeSignatures = linkedMapOf(),
                                                    isInterfaceMethod = false,
                                                    asTopLevelExtension = false,
                                                    isCompanionMember = false,
                                                    fnBlock = null,
                                                )
                                            }
                                        } ?: return@mapNotNull null
                                    val fArgs = extractSigHeaderForwardArgs(mHeader)
                                    val ktName = rustMethodIdentToKotlin(targetSig.cleanFnName())
                                    val targetRecv =
                                        if (isBorrowedSliceImpl && targetSig.cleanFnName() in writableSliceReceivers) {
                                            "this::value"
                                        } else {
                                            "this.value"
                                        }
                                    "$indent    $mHeader = $targetRecv.$ktName(${fArgs.joinToString(", ")})"
                                }
                            if (reqMethods.size == adapterTargetSigs.size && reqMethods.isNotEmpty()) {
                                val traitTargetRendered =
                                    withBoundedTypeScope(boundedType = foreignAdapterName, suppressAssocs = true, allowStarSelfProjection = false) {
                                        renderPathAsType(traitPath, foreignAdapterName)
                                    }
                                if (isBorrowedSliceImpl) {
                                    renderedMembers +=
                                        "${indent}public class $foreignAdapterName internal constructor(\n$indent    internal var value: $selfTypeRendered,\n$indent) : $traitTargetRendered {\n${reqMethods.joinToString("\n\n")}\n$indent}"
                                    renderedMembers +=
                                        "${indent}public fun $selfTypeRendered.as$standaloneTraitKt(): $foreignAdapterName = $foreignAdapterName(this)"
                                } else {
                                    renderedMembers +=
                                        "${indent}internal class $foreignAdapterName(\n$indent    private val value: $selfTypeRendered,\n$indent) : $traitTargetRendered {\n${reqMethods.joinToString("\n\n")}\n$indent}"
                                    renderedMembers +=
                                        "${indent}internal fun $selfTypeRendered.as$standaloneTraitKt(): $foreignAdapterName = $foreignAdapterName(this)"
                                }
                                true
                            } else {
                                false
                            }
                        } else {
                            false
                        }
                    if (synthDefaultFns.isNotEmpty()) {
                        if (isBorrowedSliceImpl && emittedForeignAdapter && foreignAdapterName != null) {
                            for (defFn in synthDefaultFns) {
                                val rawDefName = defFn.sig.cleanFnName()
                                val isMutReceiver = rawDefName in writableSliceReceivers
                                val extHeader =
                                    withGenericParamScope(defFn.sig.generics) {
                                        withSignatureInspectionDefScope {
                                            renderFunctionSignatureParts(
                                                sig = defFn.sig,
                                                visPrefix = "public ",
                                                openPrefix = "",
                                                selfTypeName = if (isMutReceiver) selfTypeRendered else foreignAdapterName,
                                                ownerGenerics = filteredImplGenerics,
                                                implGenerics = filteredImplGenerics,
                                                scopeSignatures = scopeSignatures,
                                                isInterfaceMethod = false,
                                                asTopLevelExtension = true,
                                                isCompanionMember = false,
                                                fnBlock = null,
                                                extensionReceiverType =
                                                    if (isMutReceiver) {
                                                        "kotlin.reflect.KMutableProperty0<$selfTypeRendered>"
                                                    } else {
                                                        selfTypeRendered
                                                    },
                                            )?.header
                                        }
                                    } ?: continue
                                val fArgs = extractSigHeaderForwardArgs(extHeader)
                                val ktName = rustMethodIdentToKotlin(rawDefName)
                                if (isMutReceiver) {
                                    val returnsUnit = extractReturnSynType(defFn.sig.output) == null
                                    val returnPrefix = if (returnsUnit) "" else "return "
                                    renderedMembers +=
                                        buildString {
                                            appendLine("$indent$extHeader {")
                                            appendLine("$indent    var selfMut by this")
                                            appendLine("$indent    val adapter = $foreignAdapterName(selfMut)")
                                            appendLine("$indent    ${returnPrefix}try {")
                                            appendLine("$indent        adapter.$ktName(${fArgs.joinToString(", ")})")
                                            appendLine("$indent    } finally {")
                                            appendLine("$indent        selfMut = adapter.value")
                                            appendLine("$indent    }")
                                            append("$indent}")
                                        }
                                } else {
                                    renderedMembers += "$indent$extHeader = this.as$standaloneTraitKt().$ktName(${fArgs.joinToString(", ")})"
                                }
                            }
                        } else {
                            val (forwardDefaultFns, emitDefaultFns) =
                                if (emittedForeignAdapter) {
                                    synthDefaultFns.partition { fn ->
                                        var passesSelfMethodAsArg = false
                                        object : Visit() {
                                            override fun visitExprMethodCall(e: Expr.MethodCall) {
                                                for (a in e.args.toList()) {
                                                    val ua = unwrapParenOrGroupExpr(a)
                                                    if (ua is Expr.MethodCall &&
                                                        (unwrapParenOrGroupExpr(ua.receiver) as? Expr.Path)?.path?.isIdent("self") == true
                                                    ) {
                                                        passesSelfMethodAsArg = true
                                                    }
                                                }
                                                super.visitExprMethodCall(e)
                                            }
                                        }.visitBlock(fn.block)
                                        passesSelfMethodAsArg
                                    }
                                } else {
                                    emptyList<ImplItem.Fn>() to synthDefaultFns
                                }
                            for (fwdFn in forwardDefaultFns) {
                                val extHeader =
                                    withGenericParamScope(fwdFn.sig.generics) {
                                        withSignatureInspectionDefScope {
                                            renderFunctionSignature(
                                                sig = fwdFn.sig,
                                                visPrefix = "public ",
                                                openPrefix = "",
                                                selfTypeName = selfTypeRendered,
                                                ownerGenerics = filteredImplGenerics,
                                                implGenerics = filteredImplGenerics,
                                                scopeSignatures = scopeSignatures,
                                                isInterfaceMethod = false,
                                                asTopLevelExtension = true,
                                                isCompanionMember = false,
                                                fnBlock = null,
                                            )
                                        }
                                    } ?: continue
                                val fArgs = extractSigHeaderForwardArgs(extHeader)
                                val ktName = rustMethodIdentToKotlin(fwdFn.sig.cleanFnName())
                                renderedMembers += "$indent$extHeader = this.as$standaloneTraitKt().$ktName(${fArgs.joinToString(", ")})"
                            }
                            if (emitDefaultFns.isNotEmpty()) {
                                withGenericParamScope(filteredImplGenerics) {
                                    ImplBlockMemberEmitter(
                                        emitter = this,
                                        selfTypeName = selfTypeRendered,
                                        ownerGenerics = filteredImplGenerics,
                                        implGenerics = filteredImplGenerics,
                                        indent = indent,
                                        isLocalItem = isLocalItem,
                                        asTopLevelExtension = true,
                                        routeStaticsAndConstsToCompanion = false,
                                        instanceMembers = renderedMembers,
                                        instanceSignatures = scopeSignatures,
                                    ).emitItems(emitDefaultFns)
                                }
                            }
                        }
                    }
                }
            } else if (selfBase.isNotEmpty() && selfBase in inspector.declaredTypeNames) {
                val traitDecl = lookupDeclaredTraitAst(standaloneTraitKt, traitPath)
                if (traitDecl != null) {
                    val ownerAllImplementedRaw =
                        file.items
                            .filterIsInstance<Item.Impl>()
                            .filter { other ->
                                !itemHasDocOnlyCfg(other) &&
                                    extractDirectOwnerTypeName(other.selfType, other.generics) == selfBase
                            }.flatMap { other ->
                                other.items
                                    .filterIsInstance<ImplItem.Fn>()
                                    .filterNot(::implItemHasDocOnlyCfg)
                                    .map { it.sig.cleanFnName() }
                            }.toHashSet()
                    val defaultTraitFns =
                        traitDecl.items
                            .filterIsInstance<TraitItem.Fn>()
                            .filter { tItem ->
                                tItem.default != null &&
                                    !traitItemHasDocOnlyCfg(tItem) &&
                                    tItem.sig.hasSelfReceiver() &&
                                    tItem.sig.cleanFnName() !in ownerAllImplementedRaw
                            }.associateBy { it.sig.cleanFnName() }
                    if (defaultTraitFns.isNotEmpty()) {
                        val calledSelfMethods = linkedSetOf<String>()
                        val callVisitor =
                            object : Visit() {
                                override fun visitExprMethodCall(e: Expr.MethodCall) {
                                    val recv = unwrapParenOrGroupExpr(e.receiver)
                                    if (recv is Expr.Path && recv.qself == null && recv.path.isIdent("self")) {
                                        calledSelfMethods += e.method.toString().removePrefix("r#")
                                    }
                                    super.visitExprMethodCall(e)
                                }
                            }
                        for (other in file.items.filterIsInstance<Item.Impl>()) {
                            if (itemHasDocOnlyCfg(other)) continue
                            if (extractDirectOwnerTypeName(other.selfType, other.generics) != selfBase) continue
                            for (m in other.items.filterIsInstance<ImplItem.Fn>()) {
                                if (!implItemHasDocOnlyCfg(m)) callVisitor.visitBlock(m.block)
                            }
                        }
                        val needed = linkedSetOf<String>()
                        val worklist = ArrayDeque(calledSelfMethods)
                        while (worklist.isNotEmpty()) {
                            val nextName = worklist.removeFirst()
                            val tFn = defaultTraitFns[nextName] ?: continue
                            if (!needed.add(nextName)) continue
                            val nested = linkedSetOf<String>()
                            val nestedVisitor =
                                object : Visit() {
                                    override fun visitExprMethodCall(e: Expr.MethodCall) {
                                        val recv = unwrapParenOrGroupExpr(e.receiver)
                                        if (recv is Expr.Path && recv.qself == null && recv.path.isIdent("self")) {
                                            nested += e.method.toString().removePrefix("r#")
                                        }
                                        super.visitExprMethodCall(e)
                                    }
                                }
                            nestedVisitor.visitBlock(tFn.default!!)
                            worklist.addAll(nested)
                        }
                        val standaloneImplTypeParamRawNames =
                            filteredImplGenerics.params
                                .toList()
                                .filterIsInstance<GenericParam.TypeParam>()
                                .mapTo(hashSetOf()) { it.ident.cleanIdent() }
                        val synthDefaultFns =
                            defaultTraitFns.entries
                                .filter { it.key in needed }
                                .map { (_, tItem) ->
                                    val (safeSig, safeBlock) =
                                        renameCollidingSynthesizedMethodTypeParams(
                                            tItem.sig,
                                            tItem.default!!,
                                            standaloneImplTypeParamRawNames,
                                        )
                                    ImplItem.Fn(
                                        attrs = tItem.attrs,
                                        vis = Visibility.Inherited,
                                        modifiers = tItem.modifiers,
                                        sig = safeSig,
                                        block = safeBlock,
                                    )
                                }
                        if (synthDefaultFns.isNotEmpty()) {
                            withGenericParamScope(filteredImplGenerics) {
                                ImplBlockMemberEmitter(
                                    emitter = this,
                                    selfTypeName = selfTypeRendered,
                                    ownerGenerics = filteredImplGenerics,
                                    implGenerics = filteredImplGenerics,
                                    indent = indent,
                                    isLocalItem = isLocalItem,
                                    asTopLevelExtension = true,
                                    routeStaticsAndConstsToCompanion = false,
                                    instanceMembers = renderedMembers,
                                    instanceSignatures = scopeSignatures,
                                ).emitItems(synthDefaultFns)
                            }
                        }
                    }
                }
            }
            if (item.items.isEmpty()) {
                val blanketSelfParam = blanketTypeParamImplSelfParam(traitPath, item.selfType, implGenerics)
                val traitDecl = if (blanketSelfParam != null) lookupDeclaredTraitAst(standaloneTraitKt, traitPath) else null
                if (blanketSelfParam != null && traitDecl != null) {
                    for (tItem in traitDecl.items) {
                        if (tItem !is TraitItem.Fn || traitItemHasDocOnlyCfg(tItem)) continue
                        if (tItem.sig.hasSelfReceiver()) continue
                        val defaultBlk = tItem.default ?: continue
                        val ktFn = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
                        val spec =
                            BlanketTraitDefaultFnSpec(
                                traitKt = standaloneTraitKt,
                                rawFn = tItem.sig.cleanFnName(),
                                ktFn = ktFn,
                                helperFnName = blanketTraitDefaultFnHelperName(standaloneTraitKt, ktFn),
                                selfTypeParamKt = blanketSelfParam,
                                valueArity = tItem.sig.inputs.count { it is FnArg.Typed },
                                sig = rewriteBlanketDefaultTraitFnSig(tItem.sig, blanketSelfParam),
                                block = defaultBlk,
                            )
                        val renderedHelper = renderBlanketTraitDefaultFnHelper(spec, indent, scopeSignatures, isLocalItem)
                        if (renderedHelper.isNotBlank()) renderedMembers += renderedHelper
                    }
                }
            }
        }
        if (!isLocalItem && traitPath != null && closureRecv == null) {
            withGenericParamScope(implGenerics) {
                renderedMembers +=
                    synthesizeConditionalTraitImplCapability(
                        item = if (implGenerics === item.generics) item else item.copy(generics = implGenerics),
                        traitPath = traitPath,
                        selfTypeRendered = selfTypeRendered,
                        indent = indent,
                        scopeSignatures = scopeSignatures,
                    )
            }
        }
        if (implComments.isNotBlank()) {
            if (renderedMembers.isNotEmpty()) renderedMembers[0] = prependImplComments(implComments, renderedMembers[0]) else renderedMembers += implComments
        }
        renderedMembers.joinToString("\n\n")
    } finally {
        currentImplAssocTypes = prevAssocTypes
        currentAssocParamNameByOwner = prevAssocParamNameByOwner
        currentTypeParamAssocBindings = prevTypeParamAssocBindings
        currentStandaloneImplItem = prevStandaloneImplItem
        currentStandaloneImplTraitPath = prevStandaloneTraitPath
        currentStandaloneImplSelfSynType = prevStandaloneSelfTy
        currentStandaloneImplReceiverlessFnTargets = prevStandaloneReceiverlessTargets
        inTopLevelExtensionImpl = prevInTopLevelExtension
        substitutedTypeParamTypes = prevSubst
    }
}

private fun collectExplicitAssocBindingsFromGenerics(generics: Generics): Map<String, Map<String, SynType>> {
    val out = linkedMapOf<String, MutableMap<String, SynType>>()
    fun record(ownerKey: String, bounds: List<TypeParamBound>) {
        for (b in bounds) {
            if (b !is TypeParamBound.Trait || b.maybe != null) continue
            val angleArgs =
                (
                    b.path.segments
                        .last()
                        ?.arguments as? PathArguments.AngleBracketed
                )?.args
                    ?.toList()
                    .orEmpty()
            for (ga in angleArgs) {
                when (ga) {
                    is GenericArgument.AssocTypeArg -> {
                        val assocKt = rustTypeIdentToKotlin(ga.assoc.ident.cleanIdent())
                        out.getOrPut(ownerKey, ::linkedMapOf).getOrPut(assocKt) { ga.assoc.ty }
                    }
                    is GenericArgument.ConstraintArg -> {
                        val assocKt = rustTypeIdentToKotlin(ga.constraint.ident.cleanIdent())
                        record(assocKt, ga.constraint.bounds.toList())
                    }
                    else -> {}
                }
            }
        }
    }
    for (gp in generics.params.toList()) {
        if (gp is GenericParam.TypeParam) {
            record(rustTypeIdentToKotlin(gp.ident.cleanIdent()), gp.bounds.toList())
        }
    }
    for (pred in generics.wherePredicatesList()) {
        if (pred is WherePredicate.TypePredicate) {
            val tpKt = singleUnqualifiedPathIdent(unwrapSynType(pred.boundedTy))?.let(::rustTypeIdentToKotlin) ?: continue
            record(tpKt, pred.bounds.toList())
        }
    }
    return out.mapValues { it.value.toMap() }
}

private fun KotlinJ2KEmitter.projectStandaloneSelfTraitBound(item: Item.Impl): Generics {
    val generics = item.generics
    val selfPredicate =
        generics.wherePredicatesList().filterIsInstance<WherePredicate.TypePredicate>().singleOrNull {
            singleUnqualifiedPathIdent(it.boundedTy) == "Self"
        } ?: return generics
    val requiredPath =
        selfPredicate.bounds
            .toList()
            .filterIsInstance<TypeParamBound.Trait>()
            .singleOrNull {
                it.maybe == null && !isImplicitStdlibSupertraitPath(it.path)
            }?.path ?: return generics
    if (requiredPath.segments.last()?.arguments !is PathArguments.None) return generics
    val requiredTrait = requiredPath.lastKotlinTypeName()?.let { lookupDeclaredTraitAst(it, requiredPath) } ?: return generics

    fun nominalOwner(impl: Item.Impl): Pair<String, List<SynType>>? {
        val segment =
            impl.selfType
                .unqualifiedPath()
                ?.takeIf { it.leadingColon == null }
                ?.singleSegment() ?: return null
        val args = (segment.arguments as? PathArguments.AngleBracketed)?.args?.toList() ?: return null
        val types = args.map { (it as? GenericArgument.TypeArg)?.type ?: return null }
        return segment.cleanIdent() to types
    }

    val (owner, actualArgs) = nominalOwner(item) ?: return generics
    val actualParamNames = generics.typeParamIdentNames().toSet()
    val actualArgNames = actualArgs.map { singleUnqualifiedPathIdent(it) ?: return generics }
    if (actualArgNames.toSet() != actualParamNames || actualArgNames.size != generics.params.size) return generics
    val moduleItems = TranslationSession.sharedModuleFile?.items ?: file.items
    val ownerKt = rustTypeIdentToKotlin(owner)
    val provider =
        if (ownerKt in inspector.attachableTypeNames) {
            moduleItems.filterIsInstance<Item.Impl>().singleOrNull { candidate ->
                val candidatePath = candidate.traitPath?.path ?: return@singleOrNull false
                candidate !== item && !itemHasDocOnlyCfg(candidate) &&
                    candidate.selfType.unqualifiedPath()?.lastCleanIdent() == owner &&
                    candidatePath.lastKotlinTypeName()?.let { lookupDeclaredTraitAst(it, candidatePath) } == requiredTrait
            }
        } else {
            null
        }
    val providerGenerics: Generics
    val formalNames: List<String>
    if (provider != null) {
        if (provider.traitPath
                ?.path
                ?.segments
                ?.last()
                ?.arguments !is PathArguments.None
        ) {
            return generics
        }
        val (providerOwner, formalArgs) = nominalOwner(provider) ?: return generics
        if (providerOwner != owner || formalArgs.size != actualArgs.size) return generics
        formalNames = formalArgs.map { singleUnqualifiedPathIdent(it) ?: return generics }
        providerGenerics = provider.generics
    } else {
        val crossProviderGenerics =
            requiredTrait.items
                .filterIsInstance<TraitItem.Fn>()
                .firstNotNullOfOrNull { tFn ->
                    val rawFn = tFn.sig.ident.cleanIdent()
                    val scopedOwnerKeys = scopedAbiKeysForRenderedType(ownerKt) + ownerKt
                    scopedOwnerKeys.firstNotNullOfOrNull { oKey ->
                        CrateFnAstRegistry
                            .lookupMethod(headerContext.crateFnAstRegistryKey, oKey, rawFn)
                            ?.third
                    }
                } ?: return generics
        val crossTpNames = crossProviderGenerics.typeParamIdentNames()
        if (crossTpNames.size != actualArgs.size) return generics
        formalNames = crossTpNames
        providerGenerics = crossProviderGenerics
    }
    if (formalNames.toSet() != providerGenerics.typeParamIdentNames().toSet() || formalNames.size != providerGenerics.params.size) return generics
    if (providerGenerics.wherePredicatesList().any { predicate ->
            predicate !is WherePredicate.TypePredicate || singleUnqualifiedPathIdent(predicate.boundedTy) !in formalNames
        }
    ) {
        return generics
    }
    val substitutions = formalNames.zip(actualArgs).toMap()
    val folder =
        object : SynTypeProjectionFolder() {
            override fun rewriteUnqualifiedTypePath(type: SynType, segments: List<io.github.kotlinmania.syn.PathSegment>): SynType? =
                singleUnqualifiedPathIdent(type)?.let(substitutions::get)?.deepCopy()
        }
    val boundsByParam =
        actualArgNames.zip(formalNames).associate { (actual, formal) ->
            actual to
                collectBoundsForNamedGenericParam(providerGenerics, rustTypeIdentToKotlin(formal)).map { bound ->
                    folder.foldTypeParamBound(bound.deepCopy())
                }
        }
    val params = GenericParamList()
    for (param in generics.params.toList()) {
        if (param !is GenericParam.TypeParam || boundsByParam[param.ident.cleanIdent()].isNullOrEmpty()) {
            params.push(param) { Comma.default() }
            continue
        }
        val bounds = TypeParamBoundList()
        (param.bounds.toList() + boundsByParam[param.ident.cleanIdent()].orEmpty())
            .distinctBy { it.toTokenStream().toString() }
            .forEach { bounds.push(it) { Plus.default() } }
        params.push(param.copy(colonToken = param.colonToken ?: Colon.default(), bounds = bounds)) { Comma.default() }
    }
    return generics.copy(params = params)
}

private fun KotlinJ2KEmitter.isRedundantRefForwardingCmpImpl(item: Item.Impl): Boolean {
    val traitPath = item.traitPath?.path ?: return false
    val lastSeg = traitPath.segments.last() ?: return false
    val traitName = lastSeg.cleanIdent()
    if (traitName != "PartialEq" && traitName != "PartialOrd") return false
    val rhsArg = (lastSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList()?.singleOrNull() as? GenericArgument.TypeArg ?: return false
    val refRhs = unwrapSynType(rhsArg.type) as? SynType.Reference ?: return false
    val targetTpRaw = unwrapSynType(refRhs.elem).unqualifiedPath()?.singleSegment()?.cleanIdent() ?: return false
    val implTpRawNames =
        item.generics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
            .mapTo(hashSetOf()) { it.ident.cleanIdent() }
    if (targetTpRaw !in implTpRawNames) return false
    val selfSimple = unwrapSynType(item.selfType).unqualifiedPath()?.lastCleanIdent() ?: return false
    val wherePreds =
        item.generics.whereClause
            ?.predicates
            ?.toList()
            .orEmpty()
    return wherePreds.any { pred ->
        if (pred !is WherePredicate.TypePredicate) return@any false
        val bounded = unwrapSynType(pred.boundedTy).unqualifiedPath()?.lastCleanIdent() ?: return@any false
        if (bounded != selfSimple && bounded != "Self") return@any false
        pred.bounds.toList().any { bound ->
            if (bound !is TypeParamBound.Trait || bound.maybe != null) return@any false
            val bSeg = bound.path.segments.last() ?: return@any false
            if (bSeg.cleanIdent() != traitName) return@any false
            val bArg = (bSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList()?.singleOrNull() as? GenericArgument.TypeArg ?: return@any false
            unwrapSynType(bArg.type).unqualifiedPath()?.singleSegment()?.cleanIdent() == targetTpRaw
        }
    }
}

private fun KotlinJ2KEmitter.isRedundantAutoTraitDynForwardingImpl(item: Item.Impl): Boolean {
    if (item.traitPath != null) return false
    val dynObj = unwrapSynType(item.selfType) as? SynType.TraitObject ?: return false
    fun parseAutoDynBounds(obj: SynType.TraitObject): Pair<String, Int>? {
        val bounds = obj.bounds.toList()
        val firstTrait = bounds.firstOrNull() as? TypeParamBound.Trait ?: return null
        val primaryName = firstTrait.path.lastKotlinTypeName() ?: return null
        val rest = bounds.drop(1)
        val allRestAutoOrLifetime =
            rest.all { b ->
                b is TypeParamBound.LifetimeBound ||
                    (b is TypeParamBound.Trait && b.path.lastKotlinTypeName() in setOf("Send", "Sync", "Unpin"))
            }
        return if (allRestAutoOrLifetime) primaryName to bounds.size else null
    }
    val (primaryTrait, boundCount) = parseAutoDynBounds(dynObj) ?: return false
    if (boundCount <= 1) return false
    return file.items.any { other ->
        other !== item &&
            other is Item.Impl &&
            other.traitPath == null &&
            (unwrapSynType(other.selfType) as? SynType.TraitObject)?.let { otherDyn ->
                parseAutoDynBounds(otherDyn)?.let { (otherPrimary, otherCount) ->
                    otherPrimary == primaryTrait && otherCount < boundCount
                }
            } == true
    }
}

private fun KotlinJ2KEmitter.extractUnspecializedNominalOwnerIgnoringParamNames(
    selfTy: SynType,
    implGenerics: Generics,
): String? {
    val seg = (unwrapSynType(selfTy) as? SynType.Path)?.unqualifiedPath()?.singleSegment() ?: return null
    val rawSeg = seg.ident.toString()
    if (rawSeg in PRIMITIVE_TYPE_NAMES) return null
    val name = rustTypeIdentToKotlin(rawSeg)
    if (name !in inspector.attachableTypeNames) return null
    val ownerDeclGenerics = inspector.attachableGenericsByName[name] ?: return null
    val ownerDeclParams = ownerDeclGenerics.params.toList()
    if (ownerDeclParams.any { it is GenericParam.ConstParam }) return null
    val ownerTpCount = ownerDeclParams.count { it is GenericParam.TypeParam }
    val implTpNames = implGenerics.kotlinTypeParamNames().toSet()
    val angleArgs = (seg.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
    val suppliedTypeArgs = angleArgs.filterIsInstance<GenericArgument.TypeArg>()
    if (suppliedTypeArgs.size != ownerTpCount) return null
    val seen = hashSetOf<String>()
    for (ta in suppliedTypeArgs) {
        val rawIdent = singleUnqualifiedPathIdent(unwrapSynType(ta.type)) ?: return null
        val ktIdent = rustTypeIdentToKotlin(rawIdent)
        if (ktIdent !in implTpNames || !seen.add(ktIdent)) return null
    }
    return if (name in implTpNames) null else name
}

internal fun KotlinJ2KEmitter.isEligibleConditionalTraitImplForAdapter(
    impl: Item.Impl,
    scopeItems: List<Item> = (TranslationSession.sharedModuleFile?.items ?: file.items),
): Pair<String, String>? {
    if (isDocOnlyCfgAttribute(impl.attrs)) return null
    val traitPath = impl.traitPath?.path ?: return null
    if (unwrapSynType(impl.selfType) is SynType.Reference) return null
    val ownerBase =
        extractDirectOwnerTypeName(impl.selfType, impl.generics, scopeItems)
            ?: extractUnspecializedNominalOwnerIgnoringParamNames(impl.selfType, impl.generics)
            ?: return null
    if (ownerBase !in inspector.attachableTypeNames) return null
    val ownerDeclGenerics = inspector.attachableGenericsByName[ownerBase] ?: return null
    if (!declaresExtraNonImplicitImplTraitBounds(impl, ownerDeclGenerics, this::isImplicitStdlibSupertraitPath)) {
        return null
    }
    val traitKt = traitPath.lastKotlinTypeName() ?: return null
    val traitDecl = lookupDeclaredTraitAst(traitKt, traitPath) ?: return null
    val selfParameterized = isSelfParameterizedTraitName(traitKt)
    if (impl.generics.params
            .toList()
            .any { it is GenericParam.ConstParam }
    ) {
        return null
    }
    if (traitKt == "Iterator") {
        val hasItemAssoc =
            impl.items.any { it is ImplItem.AssocType && !implItemHasDocOnlyCfg(it) && it.ident.cleanIdent() == "Item" }
        val hasNextFn =
            impl.items.any { it is ImplItem.Fn && !implItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() && it.sig.cleanFnName() == "next" }
        return if (hasItemAssoc && hasNextFn) ownerBase to traitKt else null
    }
    if (traitKt == "DoubleEndedIterator") {
        val hasNextBackFn =
            impl.items.any { it is ImplItem.Fn && !implItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() && it.sig.cleanFnName() == "next_back" }
        val hasMatchingIterImpl =
            scopeItems.filterIsInstance<Item.Impl>().any { other ->
                val otherPath = other.traitPath?.path ?: return@any false
                otherPath.lastKotlinTypeName() == "Iterator" &&
                    isEligibleConditionalTraitImplForAdapter(other, scopeItems) == (ownerBase to "Iterator")
            }
        return if (hasNextBackFn && hasMatchingIterImpl) ownerBase to traitKt else null
    }
    if (traitDecl.generics.params
            .toList()
            .any { it is GenericParam.ConstParam } ||
        lookupTraitDefaultlessAssocTypes(traitKt, traitPath).isEmpty().not()
    ) {
        return null
    }

    val implMethods =
        impl.items
            .filterIsInstance<ImplItem.Fn>()
            .filterNot { implItemHasDocOnlyCfg(it) }
            .filter { it.sig.hasSelfReceiver() }
    val implFnKtNames = implMethods.mapTo(hashSetOf()) { rustFunctionIdentToKotlin(it.sig.ident.toString()) }
    if (selfParameterized && implMethods.any { !preservesBorrowedAdapterOwner(it.sig) }) return null
    val attachedOwnerMethods = inspector.instanceMethodsByType[ownerBase].orEmpty()

    val visitedTraits = hashSetOf<String>()
    fun checkTraitHierarchy(decl: Item.Trait, tName: String): Boolean {
        if (!visitedTraits.add(tName)) return true
        val instRawNames =
            decl.items
                .filterIsInstance<TraitItem.Fn>()
                .filter { !traitItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() }
                .mapTo(linkedSetOf()) { it.sig.cleanFnName() }
        for (tItem in decl.items) {
            if (traitItemHasDocOnlyCfg(tItem)) continue
            when (tItem) {
                is TraitItem.Const -> if (tItem.default == null) return false
                is TraitItem.AssocType -> if (tItem.default == null) return false
                is TraitItem.Fn -> {
                    if (!tItem.sig.hasSelfReceiver()) {
                        if (tItem.default == null) return false
                        continue
                    }
                    if (!selfParameterized &&
                        !tItem.sig.generics.params
                            .isEmpty()
                    ) {
                        return false
                    }
                    val fnKt = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
                    if (fnKt in implFnKtNames || fnKt in attachedOwnerMethods) continue
                    val defBlock = tItem.default ?: return false
                    val bodyPreview =
                        withSignatureInspectionDefScope {
                            renderBlock(defBlock, "", selfTypeName = tName, returnType = extractReturnSynType(tItem.sig.output), allowExpressionBody = true)
                        }
                    if (hasInvalidDefaultBodyOnErasedInterface(defBlock, tItem.sig, bodyPreview, null, tName, instRawNames)) {
                        return false
                    }
                }
                else -> return false
            }
        }
        for (bound in decl.supertraits.toList()) {
            val bPath = (bound as? TypeParamBound.Trait)?.takeIf { it.maybe == null }?.path ?: continue
            if (isImplicitStdlibSupertraitPath(bPath)) continue
            val superKt = bPath.lastKotlinTypeName() ?: return false
            val superDecl = lookupDeclaredTraitAst(superKt, bPath) ?: return false
            if (selfParameterized ||
                superDecl.generics.params
                    .toList()
                    .any { it is GenericParam.ConstParam } ||
                isSelfParameterizedTraitName(superKt)
            ) {
                return false
            }
            if (!checkTraitHierarchy(superDecl, superKt)) return false
        }
        return true
    }
    if (!checkTraitHierarchy(traitDecl, traitKt)) return null
    return ownerBase to traitKt
}

private fun preservesBorrowedAdapterOwner(sig: Signature): Boolean {
    val inputs = sig.inputs.toList()
    val receiver = inputs.firstOrNull() as? FnArg.Receiver
    return receiver?.kind is ReceiverKind.Reference &&
        inputs.filterIsInstance<FnArg.Typed>().none { synTypeReferencesIdent(it.patType.ty, "Self") } &&
        !synTypeReferencesIdent(extractReturnSynType(sig.output), "Self") &&
        !synNodeMentionsRawIdent("Self") { it.visitGenerics(sig.generics) }
}

internal fun KotlinJ2KEmitter.resolveConditionalTraitAdapterMethod(
    ownerBase: String,
    traitKt: String,
    borrowedMethods: Set<String>? = null,
    expectedTraitPath: Path? = null,
): String? {
    if (traitKt in setOf("Iterator", "IntoIterator", "DoubleEndedIterator")) {
        val targetAdapterTrait = if (traitKt == "DoubleEndedIterator") "DoubleEndedIterator" else "Iterator"
        val adapterMethodName = "as$targetAdapterTrait"
        val scopeItems = TranslationSession.sharedModuleFile?.items ?: file.items
        val hasLocalAdapter =
            scopeItems.filterIsInstance<Item.Impl>().any { impl ->
                val path = impl.traitPath?.path ?: return@any false
                path.lastKotlinTypeName() == targetAdapterTrait &&
                    isEligibleConditionalTraitImplForAdapter(impl, scopeItems) == (ownerBase to targetAdapterTrait)
            }
        if (hasLocalAdapter) return adapterMethodName
        if ("$ownerBase.$adapterMethodName" in headerContext.crateCompanionExtensionSubpackages) {
            registerCompanionExtensionImportIfNeeded("$ownerBase.$adapterMethodName", overloadable = true)
            return adapterMethodName
        }
    }
    val scopeItems = TranslationSession.sharedModuleFile?.items ?: file.items
    val hasLocalImplForOwner =
        scopeItems.filterIsInstance<Item.Impl>().any { impl ->
            impl.traitPath?.path?.lastKotlinTypeName() == traitKt &&
                extractDirectOwnerTypeName(impl.selfType, impl.generics) == ownerBase
        }
    if (!hasLocalImplForOwner && "$ownerBase.as$traitKt" in headerContext.crateCompanionExtensionSubpackages) {
        registerCompanionExtensionImportIfNeeded("$ownerBase.as$traitKt", overloadable = true)
        return "as$traitKt"
    }
    val selfParameterized = isSelfParameterizedTraitName(traitKt)
    if (selfParameterized && borrowedMethods == null) return null
    val expectedTrait = lookupDeclaredTraitAst(traitKt, expectedTraitPath)
    val matching =
        expectedTrait != null &&
            scopeItems.filterIsInstance<Item.Impl>().any { impl ->
                val path = impl.traitPath?.path ?: return@any false
                path.lastKotlinTypeName() == traitKt &&
                    lookupDeclaredTraitAst(traitKt, path) == expectedTrait &&
                    isEligibleConditionalTraitImplForAdapter(impl, scopeItems) == (ownerBase to traitKt) &&
                    (
                        !selfParameterized ||
                            borrowedMethods.orEmpty().all { method ->
                                impl.items.filterIsInstance<ImplItem.Fn>().any { !implItemHasDocOnlyCfg(it) && it.sig.cleanFnName() == method }
                            }
                    )
            }
    return if (matching) "as$traitKt" else null
}

internal fun KotlinJ2KEmitter.resolveSingleNullableWrapperField(wrapperSimple: String): String? {
    file.findStructByKotlinName(wrapperSimple)?.let { st ->
        val tp = st.generics.kotlinTypeParamNames().singleOrNull() ?: return null
        val fields =
            (st.fields as? Fields.Named)
                ?.fields
                ?.named
                ?.toList()
                .orEmpty()
        val f = fields.singleOrNull() ?: return null
        val fSeg = (unwrapSynType(f.ty) as? SynType.Path)?.path?.segments?.last() ?: return null
        if (fSeg.cleanIdent() == "Option") {
            val innerArg =
                (fSeg.arguments as? PathArguments.AngleBracketed)
                    ?.args
                    ?.toList()
                    ?.filterIsInstance<GenericArgument.TypeArg>()
                    ?.singleOrNull()
                    ?.type
                    ?.let(::unwrapSynType)
            val innerIdent = innerArg?.let(::singleUnqualifiedPathIdent)?.let(::rustTypeIdentToKotlin)
            if (innerIdent == tp) return rustFieldIdentToKotlin(f.ident.toString())
        }
        return null
    }
    val singleField =
        scopedAbiKeysForRenderedType(wrapperSimple)
            .firstNotNullOfOrNull { headerContext.crateStructFieldNames[it] }
            ?.singleOrNull()
            ?: headerContext.crateStructFieldNames[wrapperSimple]?.singleOrNull()
    if (singleField != null) {
        val isNullable =
            scopedAbiKeysForRenderedType(wrapperSimple).any { "$it.$singleField" in headerContext.crateNullableStructFields } ||
                "$wrapperSimple.$singleField" in headerContext.crateNullableStructFields
        if (isNullable) return singleField
    }
    val prefix = "$wrapperSimple."
    val directFields =
        headerContext.crateStructFieldTypes.entries
            .filter { (k, _) -> k.startsWith(prefix) && '.' !in k.removePrefix(prefix) }
    val onlyField = directFields.singleOrNull() ?: return null
    val rawVal = onlyField.value.trim()
    if (!rawVal.endsWith("?")) return null
    val base = rawVal.removeSuffix("?").trim()
    val isSingleTp = base.isNotEmpty() && base.first().isUpperCase() && base.all { it.isLetterOrDigit() || it == '_' }
    return if (isSingleTp) onlyField.key.removePrefix(prefix) else null
}

internal fun KotlinJ2KEmitter.tryRenderNullableWrapperTraitAdapterCall(
    effectiveRecvTy: String?,
    recvAtom: String,
    rawMethod: String,
    method: String,
): String? {
    val parsedRecv = effectiveRecvTy?.removeSuffix("?")?.trim()?.asKotlinRenderedType() ?: return null
    val wrapperSimple = parsedRecv.simpleName
    if (wrapperSimple.isEmpty() || parsedRecv.typeArgs.size != 1) return null
    val wrapField = resolveSingleNullableWrapperField(wrapperSimple) ?: return null
    val innerArg = parsedRecv.typeArgs[0].trim()
    val innerSimple = innerArg.headKotlinTypePath().simpleKotlinTypeName()
    if (innerSimple.isEmpty() || innerSimple in activeTypeParamNames) return null
    val crateMethod =
        CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, wrapperSimple, rawMethod)
            ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, wrapperSimple, method)
            ?: return null
    if ("$innerSimple.$method" !in headerContext.crateCompanionExtensionSubpackages) return null
    val (_, _, implGen) = crateMethod
    val implTp = implGen.kotlinTypeParamNames().singleOrNull() ?: return null
    val bounds =
        collectBoundsForNamedGenericParam(implGen, implTp)
            .filterIsInstance<TypeParamBound.Trait>()
            .filter { it.maybe == null }
    if (bounds.isEmpty()) return null
    val nonMarkerTraits = mutableListOf<Pair<String, Item.Trait>>()
    val markerTraitNames = mutableListOf<String>()
    for (b in bounds) {
        val tKt = b.path.lastKotlinTypeName() ?: return null
        val tDecl = lookupDeclaredTraitAst(tKt, b.path) ?: return null
        val reqFns =
            tDecl.items
                .filterIsInstance<TraitItem.Fn>()
                .filter { !traitItemHasDocOnlyCfg(it) && it.default == null }
        val reqConsts =
            tDecl.items
                .filterIsInstance<TraitItem.Const>()
                .filter { !traitItemHasDocOnlyCfg(it) && it.default == null }
        if (reqFns.isEmpty() && reqConsts.isEmpty() && tDecl.generics.params.isEmpty()) {
            markerTraitNames += tKt
        } else if (reqFns.size == 1 &&
            reqConsts.isEmpty() &&
            reqFns[0].sig.hasSelfReceiver() &&
            reqFns[0].sig.inputs.size == 1 &&
            reqFns[0].sig.cleanFnName() == rawMethod
        ) {
            nonMarkerTraits += tKt to tDecl
        } else {
            return null
        }
    }
    val retTy = currentEnclosingReturnRenderedType?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (nonMarkerTraits.size != 1) return null
    val (mainTraitKt, mainTraitDecl) = nonMarkerTraits[0]
    val assocCount =
        mainTraitDecl.items
            .filterIsInstance<TraitItem.AssocType>()
            .count { !traitItemHasDocOnlyCfg(it) && it.default == null }
    val mainTraitType =
        when {
            assocCount == 1 && mainTraitDecl.generics.params.isEmpty() -> "$mainTraitKt<$retTy>"
            assocCount == 0 && mainTraitDecl.generics.params.isEmpty() -> mainTraitKt
            else -> return null
        }
    registerCompanionExtensionImportIfNeeded("$wrapperSimple.$method", overloadable = true)
    registerCompanionExtensionImportIfNeeded("$innerSimple.$method", overloadable = true)
    val superList = (listOf(mainTraitType) + markerTraitNames).joinToString(", ")
    val itemVar = "adaptedItem${closureLabelCounter++}"
    return "$wrapperSimple($recvAtom.$wrapField?.let { $itemVar -> object : $superList { public override fun $method(): $retTy = $itemVar.$method() } }).$method()"
}

private fun KotlinJ2KEmitter.computeConditionalAdapterVisibility(
    ownerBase: String,
    traitDecl: Item.Trait,
    implGenerics: Generics,
): String {
    if (renderVisibility(traitDecl.vis) != "public ") return "internal "
    val scopeItems = TranslationSession.sharedModuleFile?.items ?: file.items
    val ownerVis =
        scopeItems.firstNotNullOfOrNull { item ->
            when {
                item is Item.Struct && rustTypeIdentToKotlin(item.ident.toString()) == ownerBase -> renderVisibility(item.vis)
                item is Item.Enum && rustTypeIdentToKotlin(item.ident.toString()) == ownerBase -> renderVisibility(item.vis)
                item is Item.Union && rustTypeIdentToKotlin(item.ident.toString()) == ownerBase -> renderVisibility(item.vis)
                else -> null
            }
        } ?: "public "
    if (ownerVis != "public ") return "internal "

    fun checkSupertraitsPublic(decl: Item.Trait, seen: MutableSet<String>): Boolean {
        val name = rustTypeIdentToKotlin(decl.ident.toString())
        if (!seen.add(name)) return true
        if (renderVisibility(decl.vis) != "public ") return false
        for (b in decl.supertraits.toList()) {
            val p = (b as? TypeParamBound.Trait)?.takeIf { it.maybe == null }?.path ?: continue
            val sk = p.lastKotlinTypeName() ?: continue
            val sd = inspector.declaredTraitsByName[sk] ?: continue
            if (!checkSupertraitsPublic(sd, seen)) return false
        }
        return true
    }
    if (!checkSupertraitsPublic(traitDecl, hashSetOf())) return "internal "

    fun boundsAllPublic(bounds: List<TypeParamBound>): Boolean =
        bounds.all { b ->
            val p = (b as? TypeParamBound.Trait)?.takeIf { it.maybe == null }?.path ?: return@all true
            val bk = p.lastKotlinTypeName() ?: return@all true
            val bd = inspector.declaredTraitsByName[bk] ?: return@all true
            renderVisibility(bd.vis) == "public "
        }
    for (gp in implGenerics.params.toList()) {
        if (gp is GenericParam.TypeParam && !boundsAllPublic(gp.bounds.toList())) return "internal "
    }
    for (pred in implGenerics.wherePredicatesList()) {
        if (pred is WherePredicate.TypePredicate && !boundsAllPublic(pred.bounds.toList())) return "internal "
    }
    return "public "
}

private fun KotlinJ2KEmitter.synthesizeConditionalTraitImplCapability(
    item: Item.Impl,
    traitPath: Path,
    selfTypeRendered: String,
    indent: String,
    scopeSignatures: MutableMap<String, Int>,
): List<String> {
    val (ownerBase, traitKt) = isEligibleConditionalTraitImplForAdapter(item) ?: return emptyList()
    val traitDecl = lookupDeclaredTraitAst(traitKt, traitPath) ?: return emptyList()
    val selfParameterized = isSelfParameterizedTraitName(traitKt)
    val baseAdapterName = "${ownerBase}${traitKt}Adapter"
    val adapterName =
        if (baseAdapterName in inspector.declaredTypeNames) "${baseAdapterName}Bridge" else baseAdapterName
    if (!reserveUniqueSignature(scopeSignatures, "type:$adapterName")) return emptyList()

    if (traitKt in setOf("Iterator", "DoubleEndedIterator")) {
        val isDoubleEnded = traitKt == "DoubleEndedIterator"
        val scopeItems = TranslationSession.sharedModuleFile?.items ?: file.items
        val iterImplForItem =
            if (isDoubleEnded) {
                scopeItems.filterIsInstance<Item.Impl>().firstOrNull { other ->
                    val otherPath = other.traitPath?.path ?: return@firstOrNull false
                    otherPath.lastKotlinTypeName() == "Iterator" &&
                        isEligibleConditionalTraitImplForAdapter(other, scopeItems) == (ownerBase to "Iterator")
                } ?: return emptyList()
            } else {
                item
            }
        val nextImplFn =
            iterImplForItem.items
                .filterIsInstance<ImplItem.Fn>()
                .firstOrNull { !implItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() && it.sig.cleanFnName() == "next" }
                ?: return emptyList()
        val nextBackImplFn =
            if (isDoubleEnded) {
                item.items
                    .filterIsInstance<ImplItem.Fn>()
                    .firstOrNull { !implItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() && it.sig.cleanFnName() == "next_back" }
                    ?: return emptyList()
            } else {
                null
            }
        val rawItemAssocSyn =
            iterImplForItem.items
                .filterIsInstance<ImplItem.AssocType>()
                .firstOrNull { !implItemHasDocOnlyCfg(it) && it.ident.cleanIdent() == "Item" }
                ?.ty
                ?: return emptyList()
        val itemAssocSyn =
            if (isDoubleEnded) {
                val nextBackRetOpt =
                    extractReturnSynType(nextBackImplFn!!.sig.output)
                        ?.let(::unwrapSynType)
                        ?.let { ret ->
                            val seg = (ret as? SynType.Path)?.path?.segments?.last()
                            if (seg?.cleanIdent() == "Option") {
                                (seg.arguments as? PathArguments.AngleBracketed)
                                    ?.args
                                    ?.toList()
                                    ?.filterIsInstance<GenericArgument.TypeArg>()
                                    ?.singleOrNull()
                                    ?.type
                            } else {
                                null
                            }
                        }
                val isSelfItemProj =
                    (nextBackRetOpt?.let(::unwrapSynType) as? SynType.Path)
                        ?.takeIf { it.qself == null }
                        ?.path
                        ?.cleanIdentStrings() == listOf("Self", "Item")
                if (nextBackRetOpt != null && !isSelfItemProj) {
                    nextBackRetOpt
                } else {
                    val iterArgs =
                        (
                            (unwrapSynType(iterImplForItem.selfType) as? SynType.Path)
                                ?.path
                                ?.segments
                                ?.last()
                                ?.arguments as? PathArguments.AngleBracketed
                        )?.args
                            ?.toList()
                            .orEmpty()
                            .filterIsInstance<GenericArgument.TypeArg>()
                            .mapNotNull { singleUnqualifiedPathIdent(unwrapSynType(it.type)) }
                    val deArgs =
                        (
                            (unwrapSynType(item.selfType) as? SynType.Path)
                                ?.path
                                ?.segments
                                ?.last()
                                ?.arguments as? PathArguments.AngleBracketed
                        )?.args
                            ?.toList()
                            .orEmpty()
                            .filterIsInstance<GenericArgument.TypeArg>()
                            .map { it.type }
                    if (iterArgs.size == deArgs.size && iterArgs.isNotEmpty()) {
                        val subst = iterArgs.zip(deArgs).toMap()
                        object : SynTypeProjectionFolder() {
                            override fun rewriteUnqualifiedTypePath(type: SynType, segments: List<io.github.kotlinmania.syn.PathSegment>): SynType? =
                                singleUnqualifiedPathIdent(type)?.let(subst::get)?.deepCopy()
                        }.foldType(rawItemAssocSyn.deepCopy())
                    } else {
                        rawItemAssocSyn
                    }
                }
            } else {
                rawItemAssocSyn
            }
        val adapterVis = computeConditionalAdapterVisibility(ownerBase, traitDecl, item.generics)
        val fnSubst =
            extractFnTraitSubstitutions(
                item.generics.params.toList(),
                item.generics.whereClause,
                selfTypeRendered,
            )
        val prevSubst = substitutedTypeParamTypes
        val prevAssocByOwner = currentAssocParamNameByOwner
        val prevActiveTps = activeTypeParamNames
        val prevTraitAssocs = currentTraitAssocParamNames
        substitutedTypeParamTypes = prevSubst + fnSubst
        val liftedSpec =
            liftDisambiguatedAssocTypesFromBounds(
                combinedParams = item.generics.params.toList(),
                ownerWhere = item.generics.whereClause,
                fnWhere = null,
            )
        val liftedAssocs = liftedSpec.orderedNames
        val ownerTps =
            item.generics.kotlinTypeParamNames().filter { it !in fnSubst }
        val allParamNames = (liftedAssocs + ownerTps).distinct()
        currentAssocParamNameByOwner = prevAssocByOwner + liftedSpec.byOwnerAndAssoc
        activeTypeParamNames = prevActiveTps + allParamNames
        currentTraitAssocParamNames = prevTraitAssocs + liftedAssocs
        return try {
            val cleanSelfType = renderType(item.selfType, selfTypeName = null).removeSurrounding("(", ")")
            val extReceiver = if ("->" in cleanSelfType) "($cleanSelfType)" else cleanSelfType
            val itemRendered = renderType(itemAssocSyn, selfTypeName = cleanSelfType)
            val baseParamsRendered =
                renderTypeParametersFromParams(
                    params = item.generics.params.toList(),
                    selfTypeName = cleanSelfType,
                    excludeNames = fnSubst.keys,
                    whereClauses = listOfNotNull(item.generics.whereClause),
                ).removePrefix("<").removeSuffix(">")
            val combinedParamParts = liftedAssocs + listOf(baseParamsRendered).filter(String::isNotEmpty)
            val typeParams = if (combinedParamParts.isEmpty()) "" else "<${combinedParamParts.joinToString(", ")}>"
            val typeArgs = if (allParamNames.isEmpty()) "" else "<${allParamNames.joinToString(", ")}>"
            val baseWhere =
                renderWhereClause(
                    item.generics.whereClause,
                    selfTypeName = cleanSelfType,
                    ownerGenerics = item.generics,
                    extraDeclaredNames = allParamNames.toSet(),
                )
            val extraWhere =
                collectLiftedAssocExtraWhereClauses(
                    liftedAssocs = liftedAssocs,
                    combinedParams = item.generics.params.toList(),
                    activeWhereClauses = listOfNotNull(item.generics.whereClause),
                    selfTypeName = cleanSelfType,
                    excludeNames = fnSubst.keys,
                    existingWhereClause = baseWhere,
                    ownerByLiftedName = liftedSpec.ownerByLiftedName,
                )
            val whereClause = mergeWhereClauses(baseWhere, extraWhere)
            val extTypePrefix = if (typeParams.isEmpty()) "" else "$typeParams "
            val adapterType = "$adapterName$typeArgs"
            val iterTraitRef =
                withBoundedTypeScope(boundedType = adapterType, suppressAssocs = true, allowStarSelfProjection = false) {
                    val baseIter = renderPathAsType(traitPath, adapterType).headKotlinTypePath()
                    "$baseIter<$adapterType, $itemRendered>"
                }
            val nextHasWitness =
                inspectCalleeSignatureWitnesses(
                    calleeSig = nextImplFn.sig,
                    calleeBlock = nextImplFn.block,
                    ownerGenerics = iterImplForItem.generics,
                    calleeSelfTypeName = cleanSelfType,
                ).isNotEmpty()
            if (nextHasWitness) return emptyList()
            if (nextBackImplFn != null &&
                inspectCalleeSignatureWitnesses(
                    calleeSig = nextBackImplFn.sig,
                    calleeBlock = nextBackImplFn.block,
                    ownerGenerics = item.generics,
                    calleeSelfTypeName = cleanSelfType,
                ).isNotEmpty()
            ) {
                return emptyList()
            }
            val adapterBody = mutableListOf<String>()
            adapterBody += "$indent    public override fun next(): $itemRendered? = this.value.next()"
            val sizeHintImplFn =
                iterImplForItem.items
                    .filterIsInstance<ImplItem.Fn>()
                    .firstOrNull { !implItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() && it.sig.cleanFnName() == "size_hint" }
            if (sizeHintImplFn != null &&
                inspectCalleeSignatureWitnesses(
                    calleeSig = sizeHintImplFn.sig,
                    calleeBlock = sizeHintImplFn.block,
                    ownerGenerics = iterImplForItem.generics,
                    calleeSelfTypeName = cleanSelfType,
                ).isEmpty()
            ) {
                adapterBody += "$indent    public override fun sizeHint(): Pair<Usize, Usize?> = this.value.sizeHint()"
            }
            if (isDoubleEnded) {
                adapterBody += "$indent    public override fun nextBack(): $itemRendered? = this.value.nextBack()"
            }
            val adapterMethodName = if (isDoubleEnded) "asDoubleEndedIterator" else "asIterator"
            val out = mutableListOf<String>()
            out += "${indent}${adapterVis}class $adapterName$typeParams(\n$indent    public val value: $cleanSelfType,\n$indent) : $iterTraitRef$whereClause {\n${adapterBody.joinToString("\n\n")}\n$indent}"
            val recvKey = computeReceiverSignatureKey("$extReceiver.")
            if (reserveUniqueSignature(scopeSignatures, "${recvKey}$adapterMethodName()")) {
                out += "${indent}${adapterVis}fun $extTypePrefix$extReceiver.$adapterMethodName(): $adapterType$whereClause = $adapterType(this)"
            }
            out
        } finally {
            substitutedTypeParamTypes = prevSubst
            currentAssocParamNameByOwner = prevAssocByOwner
            activeTypeParamNames = prevActiveTps
            currentTraitAssocParamNames = prevTraitAssocs
        }
    }

    val adapterVis = if (selfParameterized) "internal " else computeConditionalAdapterVisibility(ownerBase, traitDecl, item.generics)
    val baseTpNames = item.generics.kotlinTypeParamNames()
    val rawTypeParams = renderTypeParameters(item.generics, selfTypeName = selfTypeRendered)
    val rawTypeArgs = renderTypeArgumentsFromGenerics(item.generics)
    val existingParamNames =
        KotlinTokenWalker
            .splitTopLevelCommaList(rawTypeParams.removePrefix("<").removeSuffix(">"))
            .map {
                it
                    .substringBefore(':')
                    .trim()
                    .removePrefix("out ")
                    .removePrefix("in ")
                    .trim()
            }.filter(String::isNotEmpty)
            .toSet()
    val existingArgNames =
        KotlinTokenWalker
            .splitTopLevelCommaList(rawTypeArgs.removePrefix("<").removeSuffix(">"))
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()
    val synthesizedSelfTps =
        selfTypeRendered
            .asKotlinRenderedType()
            ?.typeArgs
            .orEmpty()
            .map { it.trim().removeSuffix("?") }
            .filter { arg ->
                arg.isNotEmpty() &&
                    arg.first().isUpperCase() &&
                    arg.all { it.isLetterOrDigit() || it == '_' } &&
                    arg !in baseTpNames &&
                    arg !in inspector.declaredTypeNames &&
                    arg !in importedSimpleNameToPkg &&
                    arg !in headerContext.crateSymbolSubpackages &&
                    arg !in setOf("Any", "Unit", "Nothing", "Boolean", "Byte", "Short", "Int", "Long", "UByte", "UShort", "UInt", "ULong", "Float", "Double", "Char", "String")
            }.distinct()
    val missingParamTps = synthesizedSelfTps.filter { it !in existingParamNames }
    val missingArgTps = (existingParamNames + synthesizedSelfTps).filter { it !in existingArgNames }
    val typeParams =
        if (missingParamTps.isEmpty()) {
            rawTypeParams
        } else if (rawTypeParams.isEmpty()) {
            "<${missingParamTps.joinToString(", ")}>"
        } else {
            "${rawTypeParams.removeSuffix(">")}, ${missingParamTps.joinToString(", ")}>"
        }
    val typeArgs =
        if (missingArgTps.isEmpty()) {
            rawTypeArgs
        } else if (rawTypeArgs.isEmpty()) {
            "<${missingArgTps.joinToString(", ")}>"
        } else {
            "${rawTypeArgs.removeSuffix(">")}, ${missingArgTps.joinToString(", ")}>"
        }
    val whereClause =
        withGenericParamScope(item.generics, extraTypeParams = existingParamNames + synthesizedSelfTps) {
            renderWhereClause(item.generics.whereClause, selfTypeName = selfTypeRendered, ownerGenerics = item.generics)
        }
    val extTypePrefix = if (typeParams.isEmpty()) "" else "$typeParams "

    val prevStandaloneTrait = currentStandaloneImplTraitPath
    val prevAttachedTrait = currentAttachedImplTraitPath
    currentStandaloneImplTraitPath = null
    currentAttachedImplTraitPath = null
    val adapterMethods = mutableListOf<String>()
    val defaultForwarders = mutableListOf<String>()
    try {
        val adapterSigs = linkedMapOf<String, Int>()
        val implFnKtNames = hashSetOf<String>()
        for (implItem in item.items) {
            if (implItem !is ImplItem.Fn || implItemHasDocOnlyCfg(implItem) || !implItem.sig.hasSelfReceiver()) continue
            val fnKt = rustFunctionIdentToKotlin(implItem.sig.ident.toString())
            implFnKtNames += fnKt
            val sigHeader =
                withGenericParamScope(implItem.sig.generics) {
                    withSignatureInspectionDefScope {
                        renderFunctionSignature(
                            sig = implItem.sig,
                            visPrefix = "public ",
                            openPrefix = "override ",
                            selfTypeName = selfTypeRendered,
                            ownerGenerics = item.generics,
                            implGenerics = null,
                            scopeSignatures = adapterSigs,
                            isInterfaceMethod = false,
                            asTopLevelExtension = false,
                            isCompanionMember = false,
                            fnBlock = null,
                        )
                    }
                } ?: continue
            val forwardArgs = extractSigHeaderForwardArgs(sigHeader)
            adapterMethods += "$indent    $sigHeader = this.value.$fnKt(${forwardArgs.joinToString(", ")})"
        }

        val attachedOwnerMethods = inspector.instanceMethodsByType[ownerBase].orEmpty()
        val traitExplicitTypeArgs =
            (traitPath.segments.last()?.arguments as? PathArguments.AngleBracketed)
                ?.args
                ?.toList()
                .orEmpty()
                .filterIsInstance<GenericArgument.TypeArg>()
                .map { renderType(it.type, selfTypeRendered) }
        val traitParamSubst =
            buildMap {
                var tpIdx = 0
                for (gp in traitDecl.generics.params.toList()) {
                    if (gp !is GenericParam.TypeParam) continue
                    val ktTp = rustTypeIdentToKotlin(gp.ident.toString())
                    val resolved =
                        traitExplicitTypeArgs.getOrNull(tpIdx)
                            ?: gp.default?.let { renderType(it.type, selfTypeRendered) }
                    if (resolved != null && resolved != ktTp) {
                        put(ktTp, resolved)
                    }
                    tpIdx++
                }
            }
        val prevAdapterSubst = substitutedTypeParamTypes
        if (traitParamSubst.isNotEmpty()) {
            substitutedTypeParamTypes = prevAdapterSubst + traitParamSubst
        }
        try {
            for (tItem in if (selfParameterized) emptyList() else traitDecl.items) {
                if (tItem !is TraitItem.Fn || traitItemHasDocOnlyCfg(tItem) || !tItem.sig.hasSelfReceiver() || tItem.default == null) continue
                val defaultFnKt = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
                if (defaultFnKt in implFnKtNames || defaultFnKt in attachedOwnerMethods) continue
                currentStandaloneImplTraitPath = traitPath
                val extHeader =
                    try {
                        withGenericParamScope(tItem.sig.generics) {
                            withSignatureInspectionDefScope {
                                renderFunctionSignature(
                                    sig = tItem.sig,
                                    visPrefix = adapterVis,
                                    openPrefix = "",
                                    selfTypeName = selfTypeRendered,
                                    ownerGenerics = item.generics,
                                    implGenerics = item.generics,
                                    scopeSignatures = scopeSignatures,
                                    isInterfaceMethod = false,
                                    asTopLevelExtension = true,
                                    isCompanionMember = false,
                                    fnBlock = null,
                                )
                            }
                        }
                    } finally {
                        currentStandaloneImplTraitPath = null
                    } ?: continue
                val forwardArgs = extractSigHeaderForwardArgs(extHeader)
                defaultForwarders += "$indent$extHeader = this.as$traitKt().$defaultFnKt(${forwardArgs.joinToString(", ")})"
            }
        } finally {
            substitutedTypeParamTypes = prevAdapterSubst
        }
    } finally {
        currentStandaloneImplTraitPath = prevStandaloneTrait
        currentAttachedImplTraitPath = prevAttachedTrait
    }

    val out = mutableListOf<String>()
    out += defaultForwarders
    val adapterType = "$adapterName$typeArgs"
    val traitTargetRendered =
        if (selfParameterized) {
            withBoundedTypeScope(boundedType = adapterType, suppressAssocs = true, allowStarSelfProjection = false) {
                renderPathAsType(traitPath, adapterType)
            }
        } else {
            renderPathAsType(traitPath, selfTypeRendered)
        }
    val valueVis = if (selfParameterized) "private " else adapterVis
    val adapterHeader = "${indent}${adapterVis}class $adapterName$typeParams(\n$indent    ${valueVis}val value: $selfTypeRendered,\n$indent) : $traitTargetRendered$whereClause"
    out +=
        if (adapterMethods.isEmpty()) {
            adapterHeader
        } else {
            "$adapterHeader {\n${adapterMethods.joinToString("\n\n")}\n$indent}"
        }
    val asMethodName = "as$traitKt"
    val recvKey = computeReceiverSignatureKey("$selfTypeRendered.")
    if (reserveUniqueSignature(scopeSignatures, "$recvKey$asMethodName()")) {
        val returnType = if (selfParameterized) adapterType else traitTargetRendered
        out += "${indent}${adapterVis}fun $extTypePrefix$selfTypeRendered.$asMethodName(): $returnType$whereClause = $adapterType(this)"
    }
    return out
}

internal fun KotlinJ2KEmitter.renderBuiltinCompanionExtensionConst(
    item: ImplItem.Const,
    indent: String,
    selfTypeName: String,
    receiver: String,
    constName: String,
    isLocalItem: Boolean = false,
): String {
    val (sb, vis) = beginItemHeaderAndVisibility(renderLeadingTrivia(item, indent), item.attrs, item.vis, indent, isLocalItem)
    val ty = renderType(item.ty, selfTypeName)
    val expr =
        withExpectedTargetAndKind(ty, resolveNumericKind(ty)) {
            renderTypedNumericInitializer(item.expr, resolveNumericKind(ty), indent, selfTypeName)
        }
    if (expr == "$selfTypeName.$constName") return ""
    return sb.append("${indent}${vis}val $receiver.$constName: $ty get() = $expr").toString()
}

internal data class BlanketTraitConstSpec(
    val traitPath: Path,
    val traitKt: String,
    val selfTypeParamKt: String,
    val implGenerics: Generics,
    val implConst: ImplItem.Const,
    val constRaw: String,
    val helperFnName: String,
    val sourceSubpkg: String? = null,
)

internal data class BlanketTraitDefaultFnSpec(
    val traitKt: String,
    val rawFn: String,
    val ktFn: String,
    val helperFnName: String,
    val selfTypeParamKt: String,
    val valueArity: Int,
    val sig: Signature,
    val block: Block,
    val sourceSubpkg: String? = null,
)

internal fun blanketTraitDefaultFnHelperName(traitKt: String, ktFn: String): String =
    "${traitKt.replaceFirstChar { it.lowercaseChar() }}${ktFn.replaceFirstChar { it.uppercaseChar() }}"

internal fun rewriteBlanketDefaultTraitFnSig(
    sig: Signature,
    blanketSelfParamKt: String,
): Signature {
    val existingNames =
        sig.generics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
            .mapTo(hashSetOf()) { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
    val newParams =
        GenericParamList().apply {
            if (blanketSelfParamKt !in existingNames) {
                push(GenericParam.TypeParam.from(Ident.new(blanketSelfParamKt, sig.ident.span()))) { Comma.default() }
            }
            for (gp in sig.generics.params.toList()) {
                push(gp) { Comma.default() }
            }
        }
    return sig.copy(generics = sig.generics.copy(params = newParams))
}

internal fun extractBlanketTypeParamImplSelfParam(
    traitPath: Path?,
    selfType: SynType?,
    implGenerics: Generics,
): String? {
    if (traitPath == null || selfType == null) return null
    val seg = unwrapSynType(selfType).unqualifiedPath()?.singleSegment() ?: return null
    val selfKt = rustTypeIdentToKotlin(seg.cleanIdent())
    val implTpNames =
        implGenerics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
            .mapTo(hashSetOf()) { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
    return selfKt.takeIf { it in implTpNames }
}

internal fun KotlinJ2KEmitter.blanketTypeParamImplSelfParam(
    traitPath: Path?,
    selfType: SynType?,
    implGenerics: Generics,
): String? = extractBlanketTypeParamImplSelfParam(traitPath, selfType, implGenerics)

internal fun blanketTraitConstHelperFnName(traitKt: String, constRaw: String): String {
    val pascalConst = rustFunctionIdentToKotlin(constRaw).replaceFirstChar { it.uppercaseChar() }
    return "blanket$traitKt$pascalConst"
}

internal fun KotlinJ2KEmitter.syntheticBlanketImplConstFn(spec: BlanketTraitConstSpec): Pair<Signature, Block> {
    val sig =
        Signature(
            constness = null,
            asyncness = null,
            safety = Safety.Default,
            abi = null,
            fnToken =
                io.github.kotlinmania.syn.token.Fn
                    .default(),
            ident = Ident.new(spec.helperFnName, spec.implConst.ident.span()),
            generics = spec.implGenerics,
            parenToken = Paren.default(),
            inputs = FnArgList(),
            variadic = null,
            output = ReturnType.TypeReturn(RArrow.default(), spec.implConst.ty),
        )
    val block =
        (unwrapParenOrGroupExpr(spec.implConst.expr) as? Expr.BlockExpr)?.block
            ?: Block(Brace.default(), listOf(Stmt.ExprStmt(spec.implConst.expr, null)))
    return sig to block
}

internal fun KotlinJ2KEmitter.findBlanketTraitConstSpec(
    traitNameOrNull: String?,
    constRaw: String,
): BlanketTraitConstSpec? {
    val targetTraitKt = traitNameOrNull?.let(::rustTypeIdentToKotlin)
    val searchItems =
        sameFileNestedItems(file.items + TranslationSession.sharedModuleFile?.items.orEmpty())
    for (item in searchItems) {
        if (item !is Item.Impl || itemHasDocOnlyCfg(item)) continue
        val traitPath = item.traitPath?.path ?: continue
        val selfTpKt = blanketTypeParamImplSelfParam(traitPath, item.selfType, item.generics) ?: continue
        val traitKt = rustTypeIdentToKotlin(traitPath.lastCleanIdent() ?: continue)
        if (targetTraitKt != null && traitKt != targetTraitKt) continue
        for (member in item.items) {
            if (member is ImplItem.Const && !implItemHasDocOnlyCfg(member)) {
                val memberRaw = member.ident.cleanIdent()
                if (memberRaw == constRaw) {
                    return BlanketTraitConstSpec(
                        traitPath = traitPath,
                        traitKt = traitKt,
                        selfTypeParamKt = selfTpKt,
                        implGenerics = item.generics,
                        implConst = member,
                        constRaw = memberRaw,
                        helperFnName = blanketTraitConstHelperFnName(traitKt, memberRaw),
                    )
                }
            }
        }
    }
    return CrateFnAstRegistry
        .lookupBlanketTraitConst(headerContext.crateFnAstRegistryKey, targetTraitKt, constRaw)
        ?.let { (subpkg, spec) -> spec.copy(sourceSubpkg = subpkg) }
}

internal fun KotlinJ2KEmitter.renderBlanketImplConstHelperFn(
    spec: BlanketTraitConstSpec,
    indent: String,
    scopeSignatures: MutableMap<String, Int>,
    isLocalItem: Boolean = false,
): String {
    val (sb, vis) =
        beginItemHeaderAndVisibility(
            renderLeadingTrivia(spec.implConst, indent),
            spec.implConst.attrs,
            spec.implConst.vis,
            indent,
            isLocalItem,
        )
    val (synSig, synBlock) = syntheticBlanketImplConstFn(spec)
    val effectiveVis = vis.ifEmpty { "public " }
    return withFunctionRenderScope(sig = synSig, selfTypeName = null, updateEnclosingFunctionName = false) {
        val sigHeader =
            renderFunctionSignatureParts(
                sig = synSig,
                visPrefix = effectiveVis,
                openPrefix = "",
                selfTypeName = null,
                ownerGenerics = null,
                scopeSignatures = scopeSignatures,
                isInterfaceMethod = false,
                fnBlock = synBlock,
            ) ?: return@withFunctionRenderScope ""
        val allowExprBody = unwrapParenOrGroupExpr(spec.implConst.expr) !is Expr.BlockExpr
        val body =
            renderBlock(
                synBlock,
                indent,
                selfTypeName = null,
                returnType = extractReturnSynType(synSig.output),
                allowExpressionBody = allowExprBody,
            )
        sb.append("$indent${sigHeader.header} $body").toString()
    }
}

private fun KotlinJ2KEmitter.renderBlanketTraitDefaultFnHelper(
    spec: BlanketTraitDefaultFnSpec,
    indent: String,
    scopeSignatures: MutableMap<String, Int>,
    isLocalItem: Boolean = false,
): String {
    val witnessSpecs =
        inspectCalleeSignatureWitnesses(
            calleeSig = spec.sig,
            calleeBlock = spec.block,
            ownerGenerics = null,
            calleeSelfTypeName = spec.selfTypeParamKt,
        )
    val emittedSig =
        spec.sig.copy(
            ident = Ident.new(spec.helperFnName, spec.sig.ident.span()),
            generics = spec.sig.generics.copy(whereClause = null),
        )
    val effectiveVis = if (isLocalItem) "" else "public "
    return withFunctionRenderScope(sig = emittedSig, selfTypeName = spec.selfTypeParamKt, updateEnclosingFunctionName = false) {
        val sigHeader =
            renderFunctionSignatureParts(
                sig = emittedSig,
                visPrefix = effectiveVis,
                openPrefix = "",
                selfTypeName = spec.selfTypeParamKt,
                ownerGenerics = null,
                scopeSignatures = scopeSignatures,
                isInterfaceMethod = false,
                fnBlock = spec.block,
                precomputedWitnessSpecs = witnessSpecs,
            ) ?: return@withFunctionRenderScope ""
        val body =
            renderBlock(
                spec.block,
                indent,
                selfTypeName = spec.selfTypeParamKt,
                returnType = extractReturnSynType(emittedSig.output),
                allowExpressionBody = true,
            )
        "$indent${sigHeader.header} $body"
    }
}

internal fun KotlinJ2KEmitter.renderGenericCompanionConstAsFn(
    item: ImplItem.Const,
    implGenerics: Generics,
    indent: String,
    selfTypeName: String?,
    scopeSignatures: MutableMap<String, Int>,
    isLocalItem: Boolean = false,
): String {
    val (sb, vis) = beginItemHeaderAndVisibility(renderLeadingTrivia(item, indent), item.attrs, item.vis, indent, isLocalItem)
    val name = disambiguateName(rustConstIdentToKotlin(item.ident.toString()), scopeSignatures)
    return withGenericParamScope(implGenerics) {
        val tpRendered = renderTypeParameters(implGenerics, selfTypeName = selfTypeName)
        val whereRendered = renderWhereClause(implGenerics.whereClause, selfTypeName = selfTypeName, ownerGenerics = implGenerics)
        val ty = renderType(item.ty, selfTypeName)
        val expr =
            withExpectedTargetAndKind(ty, resolveNumericKind(ty)) {
                renderTypedNumericInitializer(item.expr, resolveNumericKind(ty), indent, selfTypeName)
            }
        val tpPrefix = if (tpRendered.isEmpty()) "" else "$tpRendered "
        sb.append("${indent}${vis}fun $tpPrefix$name(): $ty$whereRendered = $expr").toString()
    }
}

internal fun KotlinJ2KEmitter.renderImplItemConst(
    item: ImplItem.Const,
    indent: String,
    selfTypeName: String?,
    scopeSignatures: MutableMap<String, Int>,
    isLocalItem: Boolean = false,
    isOverride: Boolean = false,
): String {
    val (sb, vis) = beginItemHeaderAndVisibility(renderLeadingTrivia(item, indent), item.attrs, item.vis, indent, isLocalItem)
    val name = disambiguateName(rustConstIdentToKotlin(item.ident.toString()), scopeSignatures)
    val ty = renderType(item.ty, selfTypeName)
    val expr =
        withExpectedTargetAndKind(ty, resolveNumericKind(ty)) {
            renderTypedNumericInitializer(item.expr, resolveNumericKind(ty), indent, selfTypeName)
        }
    val effectiveVis = if (isOverride) "${vis}override " else vis
    val assigned =
        when {
            !isLocalItem && shouldEmitConstAsComputedGetter(ty) -> "\n$indent    get() = $expr"
            !isLocalItem && isInInitializationCycle(item.ident.cleanIdent(), item.expr) -> " by lazy { $expr }"
            else -> " = $expr"
        }
    return sb.append("${indent}${effectiveVis}val $name: $ty$assigned").toString()
}

private fun KotlinJ2KEmitter.tryRenderSliceIndexOverloads(
    item: ImplItem.Fn,
    indent: String,
    vis: String,
    openMod: String,
    selfTypeName: String?,
    ownerGenerics: Generics?,
    implGenerics: Generics?,
    scopeSignatures: MutableMap<String, Int>,
    asTopLevelExtension: Boolean,
    isCompanionMember: Boolean,
): String? {
    if (isCompanionMember) return null
    val inputsList = item.sig.inputs.toList()
    if (inputsList.size != 2 || inputsList[0] !is FnArg.Receiver || inputsList[1] !is FnArg.Typed) return null
    val idxArg = inputsList[1] as FnArg.Typed
    val indexTpRaw =
        (unwrapSynType(idxArg.patType.ty) as? SynType.Path)
            ?.takeIf { it.qself == null && it.path.segments.len() == 1 }
            ?.path
            ?.lastCleanIdent()
            ?: return null
    val fnTypeParams =
        item.sig.generics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
    if (fnTypeParams.none { it.ident.cleanIdent() == indexTpRaw }) return null

    var sliceElemSyn: SynType? = null
    var outputTpRaw: String? = null
    fun inspectBound(bound: TypeParamBound) {
        if (sliceElemSyn != null) return
        val tb = (bound as? TypeParamBound.Trait)?.takeIf { it.maybe == null } ?: return
        val lastSeg = tb.path.segments.last() ?: return
        if (lastSeg.cleanIdent() != "SliceIndex") return
        val angleArgs = (lastSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
        for (ga in angleArgs) {
            when (ga) {
                is GenericArgument.TypeArg -> {
                    val u = unwrapSynType(ga.type)
                    if (u is SynType.Slice) sliceElemSyn = u.elem
                }
                is GenericArgument.AssocTypeArg -> {
                    if (ga.assoc.ident.cleanIdent() == "Output") {
                        outputTpRaw =
                            (unwrapSynType(ga.assoc.ty) as? SynType.Path)
                                ?.takeIf { it.qself == null && it.path.segments.len() == 1 }
                                ?.path
                                ?.lastCleanIdent()
                    }
                }
                else -> {}
            }
        }
    }
    fnTypeParams
        .firstOrNull { it.ident.cleanIdent() == indexTpRaw }
        ?.bounds
        ?.toList()
        ?.forEach(::inspectBound)
    item.sig.generics.whereClause?.predicates?.toList().orEmpty().forEach { pred ->
        if (pred is WherePredicate.TypePredicate) {
            val bounded =
                (unwrapSynType(pred.boundedTy) as? SynType.Path)
                    ?.takeIf { it.qself == null && it.path.segments.len() == 1 }
                    ?.path
                    ?.lastCleanIdent()
            if (bounded == indexTpRaw) pred.bounds.toList().forEach(::inspectBound)
        }
    }
    val elemSyn = sliceElemSyn ?: return null
    val retRef = (extractReturnSynType(item.sig.output)?.let(::unwrapSynType) as? SynType.Reference) ?: return null
    val retElemPath = unwrapSynType(retRef.elem) as? SynType.Path ?: return null
    val retMatchesOutput =
        (outputTpRaw != null && retElemPath.qself == null && retElemPath.path.segments.len() == 1 && retElemPath.path.lastCleanIdent() == outputTpRaw) ||
            (retElemPath.path.lastCleanIdent() == "Output")
    if (!retMatchesOutput) return null

    val isMutRet = retRef.mutability != null
    val excludedTps =
        buildSet {
            add(rustTypeIdentToKotlin(indexTpRaw))
            outputTpRaw?.let { add(rustTypeIdentToKotlin(it)) }
        }
    val fnName = rustFunctionIdentToKotlin(item.sig.ident.toString())
    val recvPrefix = if (asTopLevelExtension && !selfTypeName.isNullOrEmpty()) "$selfTypeName." else ""
    val recvKey = computeReceiverSignatureKey(recvPrefix)
    val rawIdxName = extractRawParamIdent(idxArg.patType.pat) ?: "index"
    val idxKt =
        scopeBuilder
            .bindLocal(
                rawName = rawIdxName,
                baseKotlinName = rustValueIdentToKotlin(rawIdxName),
                span = idxArg.patType.pat.span(),
                assignCount = AssignCount.AtMostOnce,
            ).kotlinName

    val combinedParams =
        buildList {
            if (asTopLevelExtension) {
                (implGenerics ?: ownerGenerics)?.params?.toList()?.let(::addAll)
            }
            addAll(
                item.sig.generics.params
                    .toList(),
            )
        }
    val renderedTps =
        combinedParams
            .filterIsInstance<GenericParam.TypeParam>()
            .map { rustTypeIdentToKotlin(it.ident.toString()) }
            .filter { it !in excludedTps }
            .distinct()
    val tpPrefix = if (renderedTps.isEmpty()) "" else "<${renderedTps.joinToString(", ")}> "
    val elemRendered = renderType(elemSyn, selfTypeName)
    val sliceRendered = if (isMutRet) "MutableList<$elemRendered>" else "List<$elemRendered>"
    val rawBody = renderBlock(item.block, indent, selfTypeName = selfTypeName, returnType = elemSyn)
    val accessRegex = Regex("""(?:\.asMutSlice\(\)|\.asSlice\(\))?\.getUnchecked(?:Mut)?\(\s*${Regex.escape(idxKt)}\s*\)""")
    if (!accessRegex.containsMatchIn(rawBody)) return null

    val intBody = accessRegex.replace(rawBody, "[$idxKt]")
    val (index, range) = if (headerContext.rawAbiMode) "Int" to "IntRange" else "Usize" to "UsizeRange"
    val ofUsize = "val from = $idxKt.first.toIndex(); it.subList(from, if ($idxKt.isEmpty()) from else $idxKt.last.toIndex() + 1)"
    val rangeBody = accessRegex.replace(rawBody, if (index == "Int") ".subList($idxKt.first, $idxKt.last + 1)" else Regex.escapeReplacement(".let { $ofUsize }"))
    if (index == "Usize") importSliceFunction("get")
    val triviaAndDoc = renderLeadingTrivia(item, indent) + renderKDocFromAttributes(item.attrs, indent)
    val decls = mutableListOf<String>()
    if (reserveUniqueSignature(scopeSignatures, "$recvKey$fnName($index)")) {
        decls += "$triviaAndDoc$indent$vis${openMod}fun $tpPrefix$recvPrefix$fnName($idxKt: $index): $elemRendered $intBody"
    }
    if (reserveUniqueSignature(scopeSignatures, "$recvKey$fnName($range)")) {
        decls += "$indent$vis${openMod}fun $tpPrefix$recvPrefix$fnName($idxKt: $range): $sliceRendered $rangeBody"
    }
    return decls.joinToString("\n\n")
}

internal fun KotlinJ2KEmitter.renderImplItemFn(
    item: ImplItem.Fn,
    indent: String,
    selfTypeName: String?,
    ownerGenerics: Generics?,
    implGenerics: Generics? = null,
    scopeSignatures: MutableMap<String, Int>,
    asTopLevelExtension: Boolean = false,
    isCompanionMember: Boolean = false,
    isLocalItem: Boolean = false,
    companionBridgeMembersOut: MutableList<String>? = null,
    companionBridgeInstanceSignatures: MutableMap<String, Int>? = null,
    companionBridgeIndent: String = indent,
    hasWritableSliceReceiver: Boolean = false,
    localStaticFnNameOverride: String? = null,
): String {
    val activeStandaloneTraitKt =
        if (asTopLevelExtension) currentStandaloneImplTraitPath?.lastCleanIdent()?.let(::rustTypeIdentToKotlin) else null
    val isPrivateInlineModTraitImpl =
        activeStandaloneTraitKt != null &&
            isTraitDeclaredOnlyInPrivateInlineMod(activeStandaloneTraitKt)
    val vis =
        when {
            isLocalItem -> ""
            isPrivateInlineModTraitImpl -> "internal "
            else -> renderVisibility(item.vis)
        }
    val useFinalAbiLayout = headerContext.rawAbiMode || headerContext.finalClasses || currentAttachedImplIsFinalClass
    val openMod =
        if (!useFinalAbiLayout && !asTopLevelExtension && !isCompanionMember && !isLocalItem && !currentAttachedImplIsObjectOwner && indent.isNotEmpty()) {
            "open "
        } else {
            ""
        }
    return withFunctionRenderScope(
        sig = item.sig,
        selfTypeName = selfTypeName,
        ownerGenerics = ownerGenerics,
        implGenerics = implGenerics,
        resetHasherState = true,
    ) {
        val activeTraitPath = currentAttachedImplTraitPath ?: currentStandaloneImplTraitPath
        val activeTraitLast = activeTraitPath?.lastIdentText()
        val inputsList = item.sig.inputs.toList()
        if (activeTraitLast == "Hash" &&
            item.sig.ident.toString() == "hash" &&
            inputsList.size == 2 &&
            inputsList[0] is FnArg.Receiver &&
            inputsList[1] is FnArg.Typed &&
            !asTopLevelExtension &&
            !isCompanionMember
        ) {
            if (!reserveUniqueSignature(scopeSignatures, "hashCode()")) return@withFunctionRenderScope ""
            val stateArg = inputsList[1] as FnArg.Typed
            val rawState = extractRawParamIdent(stateArg.patType.pat) ?: "state"
            val stateKt =
                scopeBuilder
                    .bindLocal(
                        rawName = rawState,
                        baseKotlinName = rustValueIdentToKotlin(rawState),
                        span = stateArg.patType.pat.span(),
                        assignCount = AssignCount.Any,
                    ).kotlinName
            currentHasherStateParam = stateKt
            currentEnclosingReturnRenderedType = "Int"
            val sb = StringBuilder()
            sb.append(renderLeadingTrivia(item, indent))
            sb.append(renderKDocFromAttributes(item.attrs, indent))
            val rawBody = renderBlock(item.block, indent, selfTypeName = selfTypeName, returnType = null)
            val closeSuffix = "\n$indent}"
            val body =
                when {
                    KotlinTokenWalker(rawBody).containsIdentifier(stateKt) ->
                        if (rawBody.startsWith("{\n") && rawBody.endsWith(closeSuffix)) {
                            val inner = rawBody.substring(2, rawBody.length - closeSuffix.length)
                            "{\n$indent    var $stateKt = 0\n$inner\n$indent    return $stateKt\n$indent}"
                        } else {
                            "{\n$indent    var $stateKt = 0\n$indent    return $stateKt\n$indent}"
                        }
                    rawBody.contains("error(") -> rawBody
                    rawBody == "{}" && (headerContext.isBatchCrateOutput || TranslationSession.finalStructs) -> "= 0"
                    rawBody == "{}" -> "{\n$indent    return 0\n$indent}"
                    rawBody.endsWith(closeSuffix) -> rawBody.dropLast(closeSuffix.length) + "\n$indent    return 0\n$indent}"
                    else -> "{\n$indent    return 0\n$indent}"
                }
            return@withFunctionRenderScope sb.append("$indent${vis}override fun hashCode(): Int $body").toString()
        }
        tryRenderSliceIndexOverloads(
            item = item,
            indent = indent,
            vis = vis,
            openMod = openMod,
            selfTypeName = selfTypeName,
            ownerGenerics = ownerGenerics,
            implGenerics = implGenerics,
            scopeSignatures = scopeSignatures,
            asTopLevelExtension = asTopLevelExtension,
            isCompanionMember = isCompanionMember,
        )?.let { return@withFunctionRenderScope it }
        val sigParts =
            renderFunctionSignatureParts(
                sig = item.sig,
                visPrefix = vis,
                openPrefix = openMod,
                selfTypeName = selfTypeName,
                ownerGenerics = ownerGenerics,
                implGenerics = implGenerics,
                scopeSignatures = scopeSignatures,
                isInterfaceMethod = false,
                asTopLevelExtension = asTopLevelExtension,
                isCompanionMember = isCompanionMember,
                fnBlock = item.block,
                extensionReceiverType =
                    when {
                        hasWritableSliceReceiver -> "kotlin.reflect.KMutableProperty0<$selfTypeName>"
                        asTopLevelExtension &&
                            !isCompanionMember &&
                            selfTypeName != null &&
                            selfTypeName.startsWith("List<") &&
                            currentStandaloneImplSelfSynType?.let(::unwrapSynType).let { it is SynType.Array || it is SynType.Slice } &&
                            ((item.sig.inputs.firstOrNull() as? FnArg.Receiver)?.kind as? ReceiverKind.Reference)?.mutability != null ->
                            "Mutable$selfTypeName"
                        else -> null
                    },
            ) ?: return@withFunctionRenderScope ""
        val rawSigHeader = sigParts.header
        val sigHeader =
            if (localStaticFnNameOverride != null) {
                val parenIdx = rawSigHeader.indexOf('(')
                if (parenIdx > 0 && rawSigHeader.substring(0, parenIdx).endsWith(sigParts.effectiveFnName)) {
                    rawSigHeader.substring(0, parenIdx - sigParts.effectiveFnName.length) +
                        localStaticFnNameOverride +
                        rawSigHeader.substring(parenIdx)
                } else {
                    rawSigHeader
                }
            } else {
                rawSigHeader
            }
        val emittedFnName =
            sigHeader
                .substringBefore('(')
                .substringAfterLast('.')
                .substringAfterLast(' ')
                .trim()
                .takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c == '_' } }
        val prevEmittedStandaloneFnName = currentStandaloneImplEmittedFnName
        if (asTopLevelExtension && emittedFnName != null) {
            currentStandaloneImplEmittedFnName = emittedFnName
        }
        val sb = StringBuilder()
        sb.append(renderLeadingTrivia(item, indent))
        sb.append(renderKDocFromAttributes(item.attrs, indent))
        val isTest = !isLocalItem && hasTestAttribute(item.attrs)
        if (isTest) {
            if (hasIgnoreTestAttribute(item.attrs, headerContext.cfgTargetProfile?.enabledCfgFlags.orEmpty())) {
                sb.append(indent).append("// Rust #[ignore]: omitted from default test execution\n")
            } else {
                sb.append(indent).append("@kotlin.test.Test\n")
            }
        }
        val retType = extractReturnSynType(item.sig.output)
        val panicExpectation = if (isTest) extractRustPanicExpectation(item.attrs) else null
        val bodyIndent = if (panicExpectation == null) indent else "$indent    "
        val shadows =
            computeReassignedParamShadows(
                item.sig,
                item.block,
                "$bodyIndent    ",
                selfTypeName,
                hasWritableSliceReceiver,
                emittedParamNames = sigParts.paramForwardArgs,
            )
        val accessorFields =
            if (retType is SynType.Reference && retType.mutability != null) {
                selfTypeName?.headKotlinTypePath()?.let { owner ->
                    mutableReferenceProjection(owner, item.sig.ident.toString(), linkedSetOf())
                }
            } else {
                null
            }
        val rawStorageProjection =
            if (retType is SynType.Ptr && selfTypeName != null) {
                val owner = selfTypeName.headKotlinTypePath()
                val declaration = file.findStructByKotlinName(owner)
                val field = declaration?.let { sourceTransparentField(it, selfTypeName) }
                val projection = mutableReferenceProjection(owner, item.sig.ident.toString(), linkedSetOf())
                field != null && projection == listOf(field.first) && renderType(retType.elem, selfTypeName) == field.second
            } else {
                false
            }
        val body =
            try {
                when {
                    rawStorageProjection -> {
                        val retPtr = retType as? SynType.Ptr
                        if (retPtr != null && retPtr.mutability is PointerMutability.Const) {
                            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.ConstPtr")
                            "{\n$bodyIndent    return ConstPtr(this.fieldStorage.rawAddress)\n$bodyIndent}"
                        } else {
                            "{\n$bodyIndent    return this.fieldStorage\n$bodyIndent}"
                        }
                    }
                    accessorFields != null && mutableReferencePointeeType(currentEnclosingReturnRenderedType) != null -> {
                        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.MutRef")
                        "{\n$bodyIndent    return MutRef(this.fieldStorage.rawAddress, this.fieldLayout)\n$bodyIndent}"
                    }
                    accessorFields != null -> {
                        val owner = "this" + accessorFields.dropLast(1).joinToString("") { ".$it" }
                        "{\n$bodyIndent    return $owner::${accessorFields.last()}\n$bodyIndent}"
                    }
                    else ->
                        renderAsciiSliceStrBody(item, selfTypeName, bodyIndent)
                            ?: renderRuleDrivenExternMethodBody(item, selfTypeName, bodyIndent)
                            ?: renderImplMethodBlockWithDropCascade(item, activeTraitLast, asTopLevelExtension, isCompanionMember, selfTypeName, bodyIndent, retType, shadows, panicExpectation)
                }
            } finally {
                currentStandaloneImplEmittedFnName = prevEmittedStandaloneFnName
            }
        val renderedFn = sb.append("$indent$sigHeader ").append(if (panicExpectation == null) body else wrapRustPanicTestBody(body, indent, panicExpectation)).toString()
        val attachedTraitBase = currentAttachedImplTraitPath?.lastCleanIdent()?.let(::rustTypeIdentToKotlin)
        if (isCompanionMember &&
            !asTopLevelExtension &&
            companionBridgeMembersOut != null &&
            companionBridgeInstanceSignatures != null &&
            attachedTraitBase != null &&
            attachedTraitBase in currentAttachedStructSuperTraitBaseNames &&
            sigParts.effectiveFnName in currentStructAbstractReceiverlessFnNames
        ) {
            withFunctionRenderScope(
                sig = item.sig,
                selfTypeName = selfTypeName,
                ownerGenerics = ownerGenerics,
                implGenerics = implGenerics,
                updateEnclosingFunctionName = false,
                resetHasherState = false,
            ) {
                val bridgeParts =
                    renderFunctionSignatureParts(
                        sig = item.sig,
                        visPrefix = "public ",
                        openPrefix = "override ",
                        selfTypeName = selfTypeName,
                        ownerGenerics = ownerGenerics,
                        implGenerics = implGenerics,
                        scopeSignatures = companionBridgeInstanceSignatures,
                        isInterfaceMethod = false,
                        asTopLevelExtension = false,
                        isCompanionMember = false,
                        fnBlock = null,
                    )
                if (bridgeParts != null) {
                    val callTypeArgs =
                        if (sigParts.typeParamNames.isEmpty()) {
                            ""
                        } else {
                            "<${sigParts.typeParamNames.joinToString(", ")}>"
                        }
                    val forwardArgs = bridgeParts.paramForwardArgs.joinToString(", ")
                    val bridgeBody =
                        if (bridgeParts.renderedReturnType == "Unit") {
                            "{\n$companionBridgeIndent    Companion.${sigParts.effectiveFnName}$callTypeArgs($forwardArgs)\n$companionBridgeIndent}"
                        } else {
                            "= Companion.${sigParts.effectiveFnName}$callTypeArgs($forwardArgs)"
                        }
                    companionBridgeMembersOut += "$companionBridgeIndent${bridgeParts.header} $bridgeBody"
                }
            }
        }
        renderedFn
    }
}

internal fun KotlinJ2KEmitter.renderInlineStandaloneTraitSelfAdapter(
    requiredTrait: ConditionalTraitArgumentRequirement,
    selfTypeName: String?,
): String? {
    val implItem = currentStandaloneImplItem ?: return null
    val implTraitPath = currentStandaloneImplTraitPath ?: return null
    val implSelfSyn = currentStandaloneImplSelfSynType ?: return null
    val reqTraitKt = requiredTrait.traitPath.lastKotlinTypeName() ?: return null
    val implTraitKt = implTraitPath.lastKotlinTypeName() ?: return null
    if (reqTraitKt != implTraitKt) return null
    if (isSelfParameterizedTraitName(implTraitKt)) return null
    val unwrappedSelf = unwrapSynType(implSelfSyn)
    if (unwrappedSelf !is SynType.Tuple) return null
    val traitDecl = lookupDeclaredTraitAst(implTraitKt, implTraitPath) ?: return null
    val enclosingEmittedFn = currentStandaloneImplEmittedFnName ?: return null
    val enclosingRawKt = currentEnclosingFunctionName ?: return null
    val disambigSuffix = enclosingEmittedFn.removePrefix(enclosingRawKt)
    val renderedTrait = renderPathAsType(implTraitPath, selfTypeName)
    val traitFormalTps = traitDecl.generics.kotlinTypeParamNames()
    val implTraitTypeArgs =
        (implTraitPath.segments.last()?.arguments as? PathArguments.AngleBracketed)
            ?.args
            ?.toList()
            .orEmpty()
            .filterIsInstance<GenericArgument.TypeArg>()
            .map { renderType(it.type, selfTypeName) }
    val traitParamSubst =
        if (traitFormalTps.size == implTraitTypeArgs.size) {
            traitFormalTps.zip(implTraitTypeArgs).toMap()
        } else {
            emptyMap()
        }
    val implTpNames = implItem.generics.kotlinTypeParamNames()
    val isErasedListTuple = unwrappedSelf.elems.len() >= 4
    val prevSubst = substitutedTypeParamTypes
    val prevStandaloneTrait = currentStandaloneImplTraitPath
    val prevStandaloneItem = currentStandaloneImplItem
    val prevActiveTps = activeTypeParamNames
    val prevAssocByOwner = currentAssocParamNameByOwner
    val prevTraitAssocs = currentTraitAssocParamNames
    substitutedTypeParamTypes = prevSubst + traitParamSubst
    currentStandaloneImplTraitPath = null
    currentStandaloneImplItem = null
    activeTypeParamNames = implTpNames.toSet()
    currentAssocParamNameByOwner = emptyMap()
    currentTraitAssocParamNames = emptySet()
    return try {
        val overrides = mutableListOf<String>()
        val dummySigs = linkedMapOf<String, Int>()
        val implFnRawNames =
            implItem.items
                .filterIsInstance<ImplItem.Fn>()
                .filterNot(::implItemHasDocOnlyCfg)
                .mapTo(hashSetOf()) { it.sig.cleanFnName() }
        val implRawTpNames =
            implItem.generics.params
                .toList()
                .filterIsInstance<GenericParam.TypeParam>()
                .mapTo(hashSetOf()) { it.ident.cleanIdent() }
        for (tItem in traitDecl.items) {
            if (tItem !is TraitItem.Fn || traitItemHasDocOnlyCfg(tItem) || !tItem.sig.hasSelfReceiver()) continue
            val rawName = tItem.sig.cleanFnName()
            if (tItem.default != null && rawName !in implFnRawNames) continue
            val baseKt = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
            val siblingName = "$baseKt$disambigSuffix"
            val safeSig =
                renameCollidingSynthesizedMethodTypeParams(
                    tItem.sig,
                    Block(Brace.default(), emptyList()),
                    implRawTpNames,
                ).first
            val memberParts =
                withGenericParamScope(safeSig.generics) {
                    withSignatureInspectionDefScope {
                        renderFunctionSignatureParts(
                            sig = safeSig,
                            visPrefix = "public ",
                            openPrefix = "override ",
                            selfTypeName = selfTypeName,
                            ownerGenerics = null,
                            implGenerics = null,
                            scopeSignatures = dummySigs,
                            isInterfaceMethod = false,
                            asTopLevelExtension = false,
                            fnBlock = null,
                        )
                    }
                } ?: continue
            val forwardArgs = memberParts.paramForwardArgs.joinToString(", ")
            val explicitCallTps =
                if (isErasedListTuple) {
                    val methodTps = memberParts.typeParamNames
                    val combinedCallTps =
                        if (methodTps.isEmpty()) {
                            implTpNames
                        } else {
                            val methodOwnTps =
                                safeSig.generics
                                    .kotlinTypeParamNames()
                                    .toSet()
                            val liftedMethodTps = methodTps.filter { it !in methodOwnTps }
                            val nonLiftedMethodTps = methodTps.filter { it in methodOwnTps }
                            (liftedMethodTps + implTpNames + nonLiftedMethodTps).distinct()
                        }
                    if (combinedCallTps.isEmpty()) "" else "<${combinedCallTps.joinToString(", ")}>"
                } else {
                    ""
                }
            overrides += "${memberParts.header} = this@$enclosingEmittedFn.$siblingName$explicitCallTps($forwardArgs)"
        }
        if (overrides.isEmpty()) return null
        "object : $renderedTrait { ${overrides.joinToString("; ")} }"
    } finally {
        substitutedTypeParamTypes = prevSubst
        currentStandaloneImplTraitPath = prevStandaloneTrait
        currentStandaloneImplItem = prevStandaloneItem
        activeTypeParamNames = prevActiveTps
        currentAssocParamNameByOwner = prevAssocByOwner
        currentTraitAssocParamNames = prevTraitAssocs
    }
}

private fun KotlinJ2KEmitter.renderAsciiSliceStrBody(
    item: ImplItem.Fn,
    selfTypeName: String?,
    indent: String,
): String? {
    val slice = currentStandaloneImplSelfSynType?.let(::unwrapSynType) as? SynType.Slice ?: return null
    val result = extractReturnSynType(item.sig.output)?.let(::unwrapSynType) as? SynType.Reference ?: return null
    val receiver =
        (
            item.sig.inputs
                .toList()
                .singleOrNull() as? FnArg.Receiver
        )?.kind as? ReceiverKind.Reference ?: return null
    if (receiver.mutability != null || result.mutability != null || singleUnqualifiedPathIdent(result.elem) != "str") return null

    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val asciiPackage = "$coreNs.ascii.asciichar"
    val element = renderType(slice.elem, selfTypeName)
    val elementPackage = importedSimpleNameToPkg["AsciiChar"] ?: headerContext.packageName
    if (element != "$asciiPackage.AsciiChar" && (element != "AsciiChar" || elementPackage != asciiPackage)) return null

    fun isPath(expr: Expr?, name: String): Boolean =
        expr?.let(::unwrapParenOrGroupExpr)?.unqualifiedPath()?.isIdent(name) == true

    val statements = item.block.stmts
    if (statements.size != 3) return null
    val sliceLocal = statements[0] as? Stmt.Local ?: return null
    val sliceBinding = sliceLocal.pat as? Pat.TypeAscription ?: return null
    val slicePointer = unwrapSynType(sliceBinding.ty) as? SynType.Ptr ?: return null
    val sliceName = (sliceBinding.pat as? Pat.Ident)?.ident?.cleanIdent() ?: return null
    val sliceInit = sliceLocal.init ?: return null
    if (slicePointer.mutability !is PointerMutability.Const || singleUnqualifiedPathIdent(slicePointer.elem) != "Self" ||
        sliceInit.diverge != null || !isPath(sliceInit.expr, "self")
    ) {
        return null
    }

    val strLocal = statements[1] as? Stmt.Local ?: return null
    val strName = (strLocal.pat as? Pat.Ident)?.ident?.cleanIdent() ?: return null
    val strInit = strLocal.init ?: return null
    val cast = unwrapParenOrGroupExpr(strInit.expr) as? Expr.Cast ?: return null
    val strPointer = unwrapSynType(cast.ty) as? SynType.Ptr ?: return null
    if (strPointer.mutability !is PointerMutability.Const || singleUnqualifiedPathIdent(strPointer.elem) != "str" ||
        strInit.diverge != null || !isPath(cast.expr, sliceName)
    ) {
        return null
    }

    val tail = statements[2] as? Stmt.ExprStmt ?: return null
    val unsafeBlock = unwrapParenOrGroupExpr(tail.expr) as? Expr.Unsafe ?: return null
    val borrowStmt = unsafeBlock.block.stmts.singleOrNull() as? Stmt.ExprStmt ?: return null
    val borrow = unwrapParenOrGroupExpr(borrowStmt.expr) as? Expr.Reference ?: return null
    val deref = unwrapParenOrGroupExpr(borrow.expr) as? Expr.Unary ?: return null
    if (tail.semiToken != null || borrowStmt.semiToken != null || borrow.mutability != null ||
        deref.op !is UnOp.Deref || !isPath(deref.expr, strName)
    ) {
        return null
    }

    // The borrow views the same ASCII bytes as UTF-8. Kotlin strings carry the decoded contents.
    val decode = bindOrQualifyResolvedCrossSymbol("$coreNs.str.fromUtf8Unchecked")
    val trivia = statements.joinToString("") { renderLeadingTrivia(it, "$indent    ") }
    return "{\n$trivia$indent    return $decode(this.map { it.toU8() })\n$indent}"
}

private fun KotlinJ2KEmitter.renderImplMethodBlockWithDropCascade(
    item: ImplItem.Fn,
    activeTraitLast: String?,
    asTopLevelExtension: Boolean,
    isCompanionMember: Boolean,
    selfTypeName: String?,
    bodyIndent: String,
    retType: SynType?,
    shadows: List<String>,
    panicExpectation: RustPanicExpectation?,
): String {
    val dropCascadeLines =
        if (activeTraitLast == "Drop" &&
            item.sig.cleanFnName() == "drop" &&
            !asTopLevelExtension &&
            !isCompanionMember &&
            selfTypeName != null
        ) {
            val ownerName = selfTypeName.headKotlinTypePath()
            val ownerStruct = file.findStructByKotlinName(ownerName)
            val structNamed = (ownerStruct?.fields as? Fields.Named)?.fields?.named
            val namedFields = structNamed?.toList().orEmpty()
            namedFields
                .filterNot { isDocOnlyCfgAttribute(it.attrs) }
                .mapNotNull { field ->
                    val fName = field.ident?.let { rustFieldIdentToKotlin(it.toString()) } ?: return@mapNotNull null
                    val baseTy = renderType(field.ty, selfTypeName = selfTypeName).simpleKotlinTypeName()
                    if (baseTy == "RawVec") "$bodyIndent    this.$fName.close()" else null
                }
        } else {
            emptyList()
        }
    val heldParts = writtenHeldParts(item.sig, selfTypeName)
    val block =
        renderBlock(
            item.block,
            bodyIndent,
            selfTypeName = selfTypeName,
            returnType = retType,
            leadingInjectedLines = shadows,
            allowExpressionBody = panicExpectation == null && dropCascadeLines.isEmpty() && heldParts.isEmpty(),
        )
    val rendered = putBackHeldParts(block, shadows, heldParts, item.block, bodyIndent)
    if (dropCascadeLines.isEmpty()) return rendered
    val cascadeSuffix = dropCascadeLines.joinToString("\n")
    val closeBrace = "\n$bodyIndent}"
    return when {
        rendered == "{}" -> "{\n$cascadeSuffix\n$bodyIndent}"
        rendered.endsWith(closeBrace) -> rendered.dropLast(closeBrace.length) + "\n$cascadeSuffix$closeBrace"
        else -> rendered
    }
}

private fun KotlinJ2KEmitter.resolveSpecializedOwnerAssocSynType(
    assocSyn: SynType,
    ownerFormalToActualSyn: Map<String, SynType>,
    implFormalRawTpNames: Set<String>,
): SynType? {
    val u = unwrapSynType(assocSyn)
    val projectedHeadAndAssoc: Pair<String, String>? =
        if (u is SynType.Path) {
            val segs = u.path.segments.toList()
            when {
                u.qself == null && segs.size == 2 -> segs[0].cleanIdent() to segs[1].cleanIdent()
                u.qself != null && segs.isNotEmpty() ->
                    singleUnqualifiedPathIdent(unwrapSynType(u.qself!!.ty))?.let { it to segs.last().cleanIdent() }
                else -> null
            }
        } else {
            null
        }
    if (projectedHeadAndAssoc != null) {
        val (headRaw, assocRaw) = projectedHeadAndAssoc
        val actual = ownerFormalToActualSyn[headRaw]
        if (actual != null && headRaw !in implFormalRawTpNames) {
            sourceAssociatedBinding(actual, assocRaw)?.let { return it }
            val actualPath = (unwrapSynType(actual) as? SynType.Path)?.takeIf { it.qself == null }?.path
            val actualHead = actualPath?.lastCleanIdent()
            val singleArg =
                (
                    actualPath
                        ?.segments
                        ?.toList()
                        ?.lastOrNull()
                        ?.arguments as? PathArguments.AngleBracketed
                )?.args
                    ?.toList()
                    ?.filterIsInstance<GenericArgument.TypeArg>()
                    ?.singleOrNull()
                    ?.type
            if (assocRaw == "Item" &&
                singleArg != null &&
                actualHead in setOf("Range", "RangeIter", "RangeInclusive", "RangeFrom", "Option", "Iter", "IterMut", "IntoIter", "Vec", "Slice")
            ) {
                return singleArg
            }
            return null
        }
    }
    val substituted = substituteSourceType(assocSyn, ownerFormalToActualSyn)
    val outOfScopeFormals = ownerFormalToActualSyn.keys - implFormalRawTpNames
    if (outOfScopeFormals.isEmpty()) return substituted
    var usesOutOfScope = false
    val checker =
        object : Visit() {
            override fun visitTypePath(t: SynType.Path) {
                if (t.qself == null && t.path.segments.size >= 1) {
                    val first =
                        t.path.segments
                            .first()
                            ?.cleanIdent()
                    if (first != null && first in outOfScopeFormals) {
                        usesOutOfScope = true
                        return
                    }
                }
                super.visitTypePath(t)
            }
        }
    checker.visitType(substituted)
    return if (usesOutOfScope) null else substituted
}

private fun prependImplComments(implComments: String, memberText: String): String {
    val trimmedImpl = implComments.trimEnd()
    val trimmedMemberStart = memberText.trimStart()
    if (!trimmedImpl.endsWith("*/") || !trimmedMemberStart.startsWith("/**")) {
        return "$implComments\n$memberText"
    }
    val implLines = trimmedImpl.lines()
    val memberLines = memberText.lines()
    val lastImplLine = implLines.lastOrNull()?.trim() ?: return "$implComments\n$memberText"
    val firstMemberIdx = memberLines.indexOfFirst { it.isNotBlank() }
    if (firstMemberIdx < 0) return "$implComments\n$memberText"
    val firstMemberLine = memberLines[firstMemberIdx]
    if (lastImplLine != "*/" || firstMemberLine.trim() != "/**") {
        return "$implComments\n$memberText"
    }
    val indentPrefix = firstMemberLine.takeWhile { it == ' ' || it == '\t' }
    val merged =
        buildList {
            addAll(implLines.dropLast(1))
            add("$indentPrefix *")
            addAll(memberLines.drop(firstMemberIdx + 1))
        }
    return merged.joinToString("\n")
}
