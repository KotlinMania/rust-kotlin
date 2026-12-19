package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Span
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Arm
import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.ExprParse
import io.github.kotlinmania.syn.FieldValue
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.ForeignItem
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PathSegment
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.RangeLimits
import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.gen.clone
import io.github.kotlinmania.syn.parse2
import io.github.kotlinmania.syn.span

internal fun KotlinJ2KEmitter.singlePlainPathCleanIdent(expr: Expr?): String? {
    val pathExpr = expr?.let(::unwrapParenOrGroupExpr) as? Expr.Path ?: return null
    return if (pathExpr.qself == null && pathExpr.path.segments.size == 1) pathExpr.path.firstCleanIdent() else null
}

private fun KotlinJ2KEmitter.inferUntypedNullLocalFromStructFieldInit(
    pat: Pat,
    remainingStmts: List<Stmt>,
    selfTypeName: String?,
): String? {
    val identPat = unwrapTransparentPat(pat) as? Pat.Ident ?: return null
    val raw = identPat.ident.toString().removePrefix("r#")
    if (raw.isEmpty() || raw == "_") return null
    var inferred: String? = null
    val visitor =
        object : Visit() {
            override fun visitExprStruct(e: Expr.Struct) {
                if (inferred != null) return
                val rawStructName = e.path.lastKotlinTypeName()
                val structName = if (rawStructName == "Self") selfTypeName?.headKotlinTypePath() else rawStructName
                if (structName != null) {
                    for (fv in e.fields.toList()) {
                        var argExpr = unwrapParenOrGroupExpr(fv.expr)
                        while (argExpr is Expr.Reference) {
                            argExpr = unwrapParenOrGroupExpr(argExpr.expr)
                        }
                        if (singlePlainPathCleanIdent(argExpr) == raw) {
                            val fieldProp = renderMemberName(fv.member)
                            val rawFieldTy =
                                inspector.structFieldSynTypesByType[structName]?.get(fieldProp)?.let { renderType(it, selfTypeName) }
                                    ?: headerContext.crateStructFieldTypes["$structName.$fieldProp"]
                            val unwrappedTy =
                                rawFieldTy
                                    ?.trim()
                                    ?.let { ty -> mutableReferencePointeeType(ty) ?: ty }
                                    ?.trim()
                            if (!unwrappedTy.isNullOrEmpty() &&
                                unwrappedTy !in setOf("Unit", "Nothing?", "Nothing", "Any?", "Any") &&
                                !hasOutOfScopeTypeNames(unwrappedTy)
                            ) {
                                inferred = unwrappedTy
                                return
                            }
                        }
                    }
                }
                super.visitExprStruct(e)
            }
        }
    for (stmt in remainingStmts) {
        if (inferred != null) break
        visitor.visitStmt(stmt)
    }
    return inferred
}

private fun KotlinJ2KEmitter.inferUntypedOptionLocalTargetFromMatchAssign(
    pat: Pat,
    remainingStmts: List<Stmt>,
): String? {
    val identPat = unwrapTransparentPat(pat) as? Pat.Ident ?: return null
    val raw = identPat.ident.toString().removePrefix("r#")
    if (raw.isEmpty() || raw == "_") return null

    fun unwrapAssignBody(expr: Expr): Expr.Assign? {
        var cur = unwrapParenOrGroupExpr(expr)
        while (cur is Expr.BlockExpr && cur.block.stmts.size == 1) {
            val onlyStmt = cur.block.stmts.first()
            cur = (onlyStmt as? Stmt.ExprStmt)?.expr?.let(::unwrapParenOrGroupExpr) ?: break
        }
        return cur as? Expr.Assign
    }

    var inferred: String? = null
    val visitor =
        object : Visit() {
            override fun visitExprMatch(e: Expr.Match) {
                if (inferred != null) return
                if (singlePlainPathCleanIdent(e.expr) == raw) {
                    for (arm in e.arms.toList()) {
                        val somePat = unwrapTransparentPat(arm.pat) as? Pat.TupleStruct ?: continue
                        if (!MatchPatternTraversal.isStdlibOptionVariantPath(somePat.path, "Some")) continue
                        val boundIdent =
                            somePat.elems
                                .toList()
                                .singleOrNull()
                                ?.let { elem -> (unwrapTransparentPat(elem) as? Pat.Ident)?.ident?.toString()?.removePrefix("r#") }
                                ?: continue
                        val assignExpr = unwrapAssignBody(arm.body) ?: continue
                        if (singlePlainPathCleanIdent(assignExpr.right) != boundIdent) continue
                        val lhsPlace =
                            unwrapParenOrGroupExpr(assignExpr.left).let { lhs ->
                                if (lhs is Expr.Unary && lhs.op is UnOp.Deref) lhs.expr else lhs
                            }
                        val lhsRaw = singlePlainPathCleanIdent(lhsPlace) ?: continue
                        val lhsKt = scopeBuilder.resolveLocalKotlinName(lhsRaw) ?: rustValueIdentToKotlin(lhsRaw)
                        val lhsTy = currentTypedLocals[lhsKt]?.trim() ?: continue
                        if (!lhsTy.endsWith("?") && lhsTy !in setOf("Any", "Any?", "Unit", "Nothing")) {
                            inferred = "$lhsTy?"
                            return
                        }
                    }
                }
                super.visitExprMatch(e)
            }
        }
    for (stmt in remainingStmts) {
        if (inferred != null) break
        visitor.visitStmt(stmt)
    }
    return inferred
}

internal fun KotlinJ2KEmitter.resolveDeclaredOrCrateStructFieldType(
    ownerTypeName: String,
    fieldProp: String?,
    selfTypeName: String?,
    fallbackDefaultValueField: Boolean = false,
): String? {
    val synMap = inspector.structFieldSynTypesByType[ownerTypeName]
    val localRendered =
        if (fieldProp != null) {
            synMap?.get(fieldProp)?.let { renderType(it, selfTypeName) }
        } else {
            synMap?.values?.singleOrNull()?.let { renderType(it, selfTypeName) }
        }
    if (localRendered != null) return localRendered
    val crateScoped =
        scopedAbiKeysForRenderedType(ownerTypeName).firstNotNullOfOrNull { key ->
            if (fieldProp != null) {
                headerContext.crateStructFieldTypes["$key.$fieldProp"]
            } else if (fallbackDefaultValueField) {
                val fieldEntries = headerContext.crateStructFieldTypes.entries
                headerContext.crateStructFieldTypes["$key.value"]
                    ?: fieldEntries.singleOrNull { it.key.startsWith("$key.") }?.value
            } else {
                null
            }
        }
    if (crateScoped != null) return crateScoped
    return when {
        fieldProp != null -> headerContext.crateStructFieldTypes["$ownerTypeName.$fieldProp"]
        fallbackDefaultValueField -> headerContext.crateStructFieldTypes["$ownerTypeName.value"]
        else -> null
    }
}

internal object BorrowedPlacePropertyDelegateTemplate {
    fun renderWithCachedOwner(
        indent: String,
        varName: String,
        ownerExpr: String,
        leafField: String,
    ): String =
        renderBlock(
            indent = indent,
            varName = varName,
            extraSetupLine = "$indent    val owner = $ownerExpr",
            targetAccess = "owner.$leafField",
        )

    fun renderDirectReceiver(
        indent: String,
        varName: String,
        receiverVar: String,
        fieldProp: String,
    ): String =
        renderBlock(
            indent = indent,
            varName = varName,
            extraSetupLine = null,
            targetAccess = "$receiverVar.$fieldProp",
        )

    private fun renderBlock(
        indent: String,
        varName: String,
        extraSetupLine: String?,
        targetAccess: String,
    ): String =
        buildString {
            appendLine("${indent}var $varName by run {")
            appendLine("$indent    fun <V> place(read: () -> V, write: (V) -> Unit): kotlin.properties.ReadWriteProperty<Any?, V> =")
            appendLine("$indent        object : kotlin.properties.ReadWriteProperty<Any?, V> {")
            appendLine("$indent            override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): V = read()")
            appendLine("$indent            override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: V) { write(value) }")
            appendLine("$indent        }")
            if (extraSetupLine != null) appendLine(extraSetupLine)
            appendLine("$indent    place({ $targetAccess }, { $targetAccess = it })")
            append("$indent}")
        }
}

private fun Stmt.nonDrainingSpan(): Span =
    when (this) {
        is Stmt.Local -> attrs.firstOrNull()?.poundToken?.span ?: letToken.span
        is Stmt.MacroStmt -> attrs.firstOrNull()?.poundToken?.span ?: mac.path.span()
        is Stmt.ItemStmt -> item.clone().span()
        is Stmt.ExprStmt -> expr.deepCopy().span()
    }

internal fun isLeadingCfgStmtDisabled(stmt: Stmt): Boolean =
    stmt.leadingOuterAttributes().any { attr ->
        val meta = attr.meta
        meta is Meta.List && meta.path.isIdent("cfg") && isDocOnlyCfgPredicateTokens(meta.tokens.clone().toList())
    }

private fun extractLeadingCfgSignature(stmt: Stmt): Pair<Boolean, String>? {
    var found: Pair<Boolean, String>? = null
    for (attr in stmt.leadingOuterAttributes()) {
        val meta = attr.meta
        if (meta is Meta.List && meta.path.isIdent("cfg")) {
            if (found != null) return null
            val sig = RustTokenCursor.extractCfgComplementSignature(meta.tokens.clone().toList()) ?: continue
            found = !sig.second to sig.first
        }
    }
    return found
}

internal fun KotlinJ2KEmitter.isGuardableRuntimeCfgStmt(stmt: Stmt): Boolean =
    stmt is Stmt.ExprStmt || stmt is Stmt.MacroStmt || (stmt is Stmt.Local && stmt.pat is Pat.Wild)

internal fun KotlinJ2KEmitter.extractRuntimePointerWidthCfgGuard(
    stmt: Stmt,
    registerImport: Boolean = false,
): String? {
    if (!isRuntimePointerWidthCfgAllowed() || !isGuardableRuntimeCfgStmt(stmt)) return null
    val runtimeGuards = mutableListOf<String>()
    for (attr in stmt.leadingOuterAttributes()) {
        val meta = attr.meta
        if (meta is Meta.List && meta.path.isIdent("cfg")) {
            val tokens = meta.tokens.clone().toList()
            val runtimeExpr =
                renderRuntimePointerWidthCfgExpr(
                    emitter = this,
                    tokens = tokens,
                    registerImport = false,
                    forRuntimeCfgMacro = false,
                )
            if (runtimeExpr != null) {
                runtimeGuards += runtimeExpr
            } else if (isDocOnlyCfgPredicateTokens(tokens)) {
                return null
            }
        }
    }
    if (runtimeGuards.isEmpty()) return null
    if (registerImport) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.Usize")
    }
    return if (runtimeGuards.size == 1) {
        runtimeGuards[0]
    } else {
        runtimeGuards.joinToString(" && ") { if (" || " in it) "($it)" else it }
    }
}

internal fun KotlinJ2KEmitter.deduplicateComplementaryCfgStmts(rawStmts: List<Stmt>): List<Stmt> {
    fun localIdentText(s: Stmt): String? {
        val pat = (s as? Stmt.Local)?.pat as? Pat.Ident ?: return null
        return pat.ident.toString()
    }

    fun itemFnIdentText(s: Stmt): String? {
        val fnItem = (s as? Stmt.ItemStmt)?.item as? Item.Fn ?: return null
        return fnItem.sig.ident.toString()
    }

    val surviving =
        rawStmts.filterNot { stmt ->
            isLeadingCfgStmtDisabled(stmt) && extractRuntimePointerWidthCfgGuard(stmt, registerImport = false) == null
        }
    if (surviving.size < 2) return surviving
    val lastRawExecIdx = surviving.indexOfLast { it !is Stmt.ItemStmt }
    val filtered = ArrayList<Stmt>(surviving.size)
    var i = 0
    while (i < surviving.size) {
        val cur = surviving[i]
        if (i + 1 < surviving.size) {
            val next = surviving[i + 1]
            val hasRuntimeGuard =
                extractRuntimePointerWidthCfgGuard(cur, registerImport = false) != null ||
                    extractRuntimePointerWidthCfgGuard(next, registerImport = false) != null
            val sig1 = if (hasRuntimeGuard) null else extractLeadingCfgSignature(cur)
            val sig2 = if (sig1 != null) extractLeadingCfgSignature(next) else null
            if (sig1 != null && sig2 != null && sig1.second == sig2.second && sig1.first != sig2.first) {
                val curIdent = localIdentText(cur)
                val sameLocalBinding = curIdent != null && curIdent == localIdentText(next)
                val curFn = itemFnIdentText(cur)
                val sameItemFnName = curFn != null && curFn == itemFnIdentText(next)
                val complementaryTail =
                    (i + 1 == lastRawExecIdx) &&
                        cur !is Stmt.Local &&
                        next !is Stmt.Local &&
                        cur !is Stmt.ItemStmt &&
                        next !is Stmt.ItemStmt
                if (sameLocalBinding || sameItemFnName || complementaryTail) {
                    filtered += if (sig1.first) cur else next
                    i += 2
                    continue
                }
            }
        }
        filtered += cur
        i++
    }
    return filtered
}

private class BlockEmissionScope(
    val emitter: KotlinJ2KEmitter,
    source: List<Stmt>,
    val selfTypeName: String?,
) {
    val heldArrays = HeldArrayWrites(emitter, selfTypeName)
    val stmts: List<Stmt> = source.flatMap(heldArrays::withValueFirst)
    val lastExecutableIdx: Int = stmts.indexOfLast { it !is Stmt.ItemStmt }
    val localScopeItems: List<Item> = stmts.mapNotNull { (it as? Stmt.ItemStmt)?.item }
    val localAttachableNames: Set<String> =
        localScopeItems
            .mapNotNull { item ->
                when (item) {
                    is Item.Struct -> rustTypeIdentToKotlin(item.ident.toString())
                    is Item.Enum -> rustTypeIdentToKotlin(item.ident.toString())
                    is Item.Union -> rustTypeIdentToKotlin(item.ident.toString())
                    else -> null
                }
            }.toSet()
    val localBlockImpls: Map<String, List<Item.Impl>> =
        buildMap<String, MutableList<Item.Impl>> {
            for (item in localScopeItems) {
                if (item is Item.Impl) {
                    val ownerType = emitter.extractAttachableDirectOwnerTypeName(item, localScopeItems)
                    if (ownerType != null && ownerType in localAttachableNames) {
                        getOrPut(ownerType) { mutableListOf() }.add(item)
                    }
                }
            }
        }
    val localBlockSignatures = linkedMapOf<String, Int>()

    private val savedBlockLocalFnRawNames = hashSetOf<String>()
    private val savedBlockLocalInlineModNames = hashSetOf<String>()
    private val prevBlockLocalFnReturnSynTypes = linkedMapOf<String, SynType?>()
    private val prevBlockLocalTypeAliases = linkedMapOf<String, SynType?>()
    private val savedBlockLocalExternFnNames = linkedSetOf<String>()
    private val hoistedLocalStatics = linkedSetOf<Item.Static>()

    private fun recordLocalCallableReturn(cleanRaw: String, ktName: String, retTy: SynType) {
        val map = emitter.inspector.topLevelFnReturnSynTypes
        if (cleanRaw !in prevBlockLocalFnReturnSynTypes) prevBlockLocalFnReturnSynTypes[cleanRaw] = map[cleanRaw]
        if (ktName !in prevBlockLocalFnReturnSynTypes) prevBlockLocalFnReturnSynTypes[ktName] = map[ktName]
        map[cleanRaw] = retTy
        map[ktName] = retTy
    }

    private fun registerLocalItemsAndScopes(prevLocalForeignRenames: Map<String, String>) {
        val blockLocalForeignRenames = linkedMapOf<String, String>()
        val blockFnParamKinds = linkedMapOf<String, List<NumericKind?>?>()
        val blockFnParamPointerKinds = linkedMapOf<String, List<String>?>()

        for (stmtItem in localScopeItems) {
            if (itemHasDocOnlyCfg(stmtItem)) continue
            when (stmtItem) {
                is Item.Fn -> {
                    val cleanRaw = stmtItem.sig.cleanFnName()
                    if (cleanRaw !in emitter.inspector.declaredTopLevelFnRawNames) {
                        savedBlockLocalFnRawNames += cleanRaw
                        emitter.inspector.declaredTopLevelFnRawNames += cleanRaw
                    }
                    (stmtItem.sig.output as? ReturnType.TypeReturn)?.let { retOut ->
                        recordLocalCallableReturn(cleanRaw, rustFunctionIdentToKotlin(stmtItem.sig.ident.toString()), retOut.ty)
                    }
                    emitter.extractFnParamNumericKinds(stmtItem, selfTypeName)?.let { (fnName, kinds) ->
                        blockFnParamKinds[fnName] = if (fnName in blockFnParamKinds) null else kinds
                    }
                }
                is Item.ForeignMod -> {
                    for (foreign in stmtItem.items) {
                        if (foreignItemHasDocOnlyCfg(foreign) || foreign !is ForeignItem.Fn) continue
                        val cleanRaw = foreign.sig.cleanFnName()
                        if (cleanRaw !in emitter.inspector.declaredTopLevelFnRawNames) {
                            savedBlockLocalFnRawNames += cleanRaw
                            emitter.inspector.declaredTopLevelFnRawNames += cleanRaw
                        }
                        val ktFn = rustFunctionIdentToKotlin(foreign.sig.ident.toString())
                        val effectiveLocalKt =
                            if (ktFn == emitter.currentEnclosingFunctionName) {
                                "extern${ktFn.replaceFirstChar { it.uppercase() }}".also { blockLocalForeignRenames[cleanRaw] = it }
                            } else {
                                ktFn
                            }
                        if (effectiveLocalKt !in emitter.inspector.externFnKotlinNames) {
                            savedBlockLocalExternFnNames += effectiveLocalKt
                            emitter.inspector.externFnKotlinNames += effectiveLocalKt
                        }
                        val retOut = foreign.sig.output as? ReturnType.TypeReturn
                        val foreignGenerics = foreign.sig.generics
                        if (retOut != null && foreignGenerics.params.isEmpty()) {
                            recordLocalCallableReturn(cleanRaw, effectiveLocalKt, retOut.ty)
                        }
                        emitter.foreignParamNumericKinds(foreign, selfTypeName)?.let { kinds ->
                            for (fnKey in setOf(effectiveLocalKt, ktFn, cleanRaw)) {
                                blockFnParamKinds[fnKey] = if (fnKey in blockFnParamKinds) null else kinds
                            }
                        }
                        val ptrKinds = foreign.paramPointerKinds()
                        if (ptrKinds.any { it.isNotEmpty() }) {
                            for (fnKey in setOf(effectiveLocalKt, ktFn, cleanRaw)) {
                                blockFnParamPointerKinds[fnKey] = ptrKinds
                                blockFnParamPointerKinds["$fnKey#${ptrKinds.size}"] = ptrKinds
                            }
                        }
                    }
                }
                is Item.Use -> {
                    emitter.registerUseItemInScope(stmtItem)
                    val leaves = mutableListOf<UseLeaf>()
                    collectUseLeaves(stmtItem.tree, emptyList(), leaves)
                    val localEnumOwners =
                        leaves.mapNotNull { leaf ->
                            val segs = leaf.segments
                            if (segs.size >= 2 && segs.last() == "*") {
                                val rawOwner = segs[segs.lastIndex - 1].removePrefix("r#")
                                if (rawOwner.firstOrNull()?.isUpperCase() == true) rustTypeIdentToKotlin(rawOwner) else null
                            } else {
                                null
                            }
                        }
                    if (localEnumOwners.isNotEmpty()) {
                        emitter.activeBlockEnumGlobOwners = emitter.activeBlockEnumGlobOwners + localEnumOwners
                    } else {
                        val renderedLocalUse = emitter.renderItemUse(stmtItem, indent = "")
                        if (renderedLocalUse.isNotBlank()) {
                            for (impLine in renderedLocalUse.lines()) {
                                val trimmed = impLine.trim()
                                if (trimmed.isNotEmpty()) {
                                    emitter.hoistedLocalUseImports += trimmed
                                }
                            }
                        }
                    }
                }
                is Item.ItemType -> {
                    val ktAlias = rustTypeIdentToKotlin(stmtItem.ident.toString())
                    if (ktAlias !in prevBlockLocalTypeAliases) {
                        prevBlockLocalTypeAliases[ktAlias] = emitter.inspector.typeAliasTargets[ktAlias]
                    }
                    emitter.inspector.typeAliasTargets[ktAlias] = stmtItem.ty
                }
                is Item.Mod ->
                    if (stmtItem.content is ModContent.Inline) {
                        val modRaw = stmtItem.ident.toString().removePrefix("r#")
                        if (modRaw !in emitter.inspector.localInlineModuleNames) {
                            savedBlockLocalInlineModNames += modRaw
                            emitter.inspector.localInlineModuleNames += modRaw
                        }
                    }
                is Item.Const -> {
                    val rawConst = stmtItem.ident.toString().removePrefix("r#")
                    if (rawConst != "_") {
                        val ktConst = rustConstIdentToKotlin(rawConst)
                        val boundKt = emitter.scopeBuilder.bindLocal(rawConst, ktConst, stmtItem.ident.span()).kotlinName
                        val renderedTy = emitter.renderType(stmtItem.ty, selfTypeName)
                        if (renderedTy.isNotEmpty()) {
                            emitter.currentTypedLocals = emitter.currentTypedLocals + (boundKt to renderedTy)
                            emitter.currentBlockStaticConstTypedLocals = emitter.currentBlockStaticConstTypedLocals + (boundKt to renderedTy)
                        }
                    }
                }
                is Item.Static -> {}
                else -> {}
            }
        }
        val localStaticItems = localScopeItems.filterIsInstance<Item.Static>().filter { !itemHasDocOnlyCfg(it) }
        if (localStaticItems.isNotEmpty()) {
            val unhoistable = emitter.collectUnhoistableLocalIdents(emitter.activeLocalBlockItems).toMutableSet()
            for (stmtItem in localStaticItems) {
                val rawStatic = stmtItem.ident.toString().removePrefix("r#")
                if (rawStatic == "_") continue
                val hoisted = emitter.tryHoistLocalStaticItem(stmtItem, unhoistable)
                if (hoisted != null) {
                    val (hoistedKt, renderedTy) = hoisted
                    hoistedLocalStatics += stmtItem
                    val boundKt = emitter.scopeBuilder.bindLocal(rawStatic, hoistedKt, stmtItem.ident.span()).kotlinName
                    emitter.currentTypedLocals = emitter.currentTypedLocals + (boundKt to renderedTy)
                    emitter.currentBlockStaticConstTypedLocals = emitter.currentBlockStaticConstTypedLocals + (boundKt to renderedTy)
                } else {
                    val ktStatic = rustConstIdentToKotlin(rawStatic)
                    val boundKt = emitter.scopeBuilder.bindLocal(rawStatic, ktStatic, stmtItem.ident.span()).kotlinName
                    unhoistable += boundKt
                    val renderedTy = emitter.renderType(stmtItem.ty, selfTypeName)
                    if (renderedTy.isNotEmpty()) {
                        emitter.currentTypedLocals = emitter.currentTypedLocals + (boundKt to renderedTy)
                        emitter.currentBlockStaticConstTypedLocals = emitter.currentBlockStaticConstTypedLocals + (boundKt to renderedTy)
                    }
                }
            }
        }
        if (blockLocalForeignRenames.isNotEmpty()) {
            emitter.activeLocalForeignFnRenames = prevLocalForeignRenames + blockLocalForeignRenames
        }
        if (blockFnParamKinds.isNotEmpty()) {
            val updated = emitter.currentFunctionParamNumericKinds.toMutableMap()
            for ((fnName, kinds) in blockFnParamKinds) {
                if (kinds == null) updated.remove(fnName) else updated[fnName] = kinds
            }
            emitter.currentFunctionParamNumericKinds = updated
        }
        if (blockFnParamPointerKinds.isNotEmpty()) {
            val updated = emitter.currentFunctionParamPointerKinds.toMutableMap()
            for ((fnName, kinds) in blockFnParamPointerKinds) {
                if (kinds == null) updated.remove(fnName) else updated[fnName] = kinds
            }
            emitter.currentFunctionParamPointerKinds = updated
        }
    }

    private fun emitHoistedLocalItems(innerIndent: String, lines: MutableList<String>) {
        val hoistedItems = mutableListOf<Pair<String?, String>>()
        for (stmt in stmts) {
            val itemInStmt = (stmt as? Stmt.ItemStmt)?.item ?: continue
            if (itemHasDocOnlyCfg(itemInStmt) || itemInStmt is Item.Use) continue
            if (itemInStmt is Item.Static && itemInStmt in hoistedLocalStatics) continue
            if (itemInStmt is Item.Impl && emitter.extractAttachableDirectOwnerTypeName(itemInStmt, localScopeItems) in localAttachableNames) {
                continue
            }
            if (itemInStmt is Item.Trait) {
                val traitKt = rustTypeIdentToKotlin(itemInStmt.ident.toString())
                val key = "localTrait:$traitKt"
                if (key !in emitter.synthesizedSamDeclarations) {
                    val hoisted =
                        emitter
                            .renderItemTrait(itemInStmt, indent = "", isLocalItem = false)
                            .replaceFirst("public interface ", "private interface ")
                            .replaceFirst("internal interface ", "private interface ")
                    if (hoisted.isNotBlank()) {
                        emitter.synthesizedSamDeclarations[key] = hoisted
                    }
                }
                continue
            }
            val declName =
                when (itemInStmt) {
                    is Item.Struct -> rustTypeIdentToKotlin(itemInStmt.ident.toString())
                    is Item.Enum -> rustTypeIdentToKotlin(itemInStmt.ident.toString())
                    is Item.Union -> rustTypeIdentToKotlin(itemInStmt.ident.toString())
                    is Item.Trait -> rustTypeIdentToKotlin(itemInStmt.ident.toString())
                    is Item.ItemType -> rustTypeIdentToKotlin(itemInStmt.ident.toString())
                    is Item.Fn -> rustFunctionIdentToKotlin(itemInStmt.sig.ident.toString())
                    is Item.Const -> rustConstIdentToKotlin(itemInStmt.ident.toString())
                    is Item.Static -> rustConstIdentToKotlin(itemInStmt.ident.toString())
                    else -> null
                }
            val renderedItem =
                emitter.renderStmt(
                    stmt = stmt,
                    indent = innerIndent,
                    selfTypeName = selfTypeName,
                    isTailReturn = false,
                    localTypeImpls = localBlockImpls,
                    localSignatures = localBlockSignatures,
                )
            if (renderedItem.isNotBlank()) hoistedItems += declName to renderedItem
        }
        if (hoistedItems.size <= 1) {
            hoistedItems.forEach { lines += it.second }
            return
        }
        val n = hoistedItems.size
        val identsByItem = hoistedItems.map { KotlinTokenWalker(it.second).collectFilteredIdentifiers() }
        val deps = Array(n) { hashSetOf<Int>() }
        for (i in 0 until n) {
            val idsI = identsByItem[i]
            for (j in 0 until n) {
                val nameJ = hoistedItems[j].first
                if (i != j && nameJ != null && nameJ in idsI) deps[i] += j
            }
        }
        val emitted = BooleanArray(n)
        repeat(n) { _ ->
            val picked =
                (0 until n).firstOrNull { idx -> !emitted[idx] && deps[idx].all { d -> emitted[d] } }
                    ?: (0 until n).first { idx -> !emitted[idx] }
            emitted[picked] = true
            val itemText = hoistedItems[picked].second
            val trimmedItem = itemText.trimStart()
            if (emitter.headerContext.isBatchCrateOutput &&
                lines.isNotEmpty() &&
                lines.last().isNotBlank() &&
                (trimmedItem.startsWith("//") || trimmedItem.startsWith("/**"))
            ) {
                lines += ""
            }
            lines += itemText
        }
    }

    fun executeBlock(
        innerIndent: String,
        returnsValue: Boolean,
        lines: MutableList<String>,
        closeBraceTrivia: String,
        trailingInjectedLines: List<String>,
        discardLastStmtValue: Boolean = false,
    ) {
        val prevBorrowedPlaceLocals = emitter.currentBorrowedPlaceLocals
        val prevAddressableLocals = emitter.currentAddressableLocals
        val prevArrayPointerLocals = emitter.currentArrayPointerLocals
        val prevStackMutRefLocals = emitter.currentStackMutRefLocals
        val prevSlicePointerAliases = emitter.currentSlicePointerAliases
        val prevMutListIterLocals = emitter.currentMutListIterLocals
        val prevMutIterElemToIter = emitter.currentMutIterElemToIter
        val prevBoxedResultLocals = emitter.currentBoxedResultLocals
        val prevBlockUsesStackFrame = emitter.currentBlockUsesStackFrame
        val prevBlockStackFrameVar = emitter.currentBlockStackFrameVar
        val prevActiveBlockStackFrameVars = emitter.activeBlockStackFrameVars
        val prevTypedLocals = emitter.currentTypedLocals
        val prevRefTypedLocals = emitter.currentRefTypedLocals
        val prevDefaultPrimitiveLitLocals = emitter.currentDefaultPrimitiveLitLocals
        val prevBlockStaticConstTypedLocals = emitter.currentBlockStaticConstTypedLocals
        val prevArrayElementTypes = emitter.currentAddressableArrayElementTypes
        val prevLocalClosureParamTypes = emitter.currentLocalClosureParamSynTypes
        val prevSourceParameterTypes = emitter.currentSourceParameterTypes
        val prevFnParamNumericKinds = emitter.currentFunctionParamNumericKinds
        val prevFnParamPointerKinds = emitter.currentFunctionParamPointerKinds
        val prevLocalBlockItems = emitter.activeLocalBlockItems
        val prevLocalForeignRenames = emitter.activeLocalForeignFnRenames
        val prevBlockEnumGlobOwners = emitter.activeBlockEnumGlobOwners
        val blockEntryExpectedKind = emitter.currentExpectedNumericKind
        val blockEntryTailExpectsUnitResultOk = emitter.currentTailExpectsUnitResultOk
        val blockEntryExpectedParseTarget = emitter.currentExpectedParseTargetType

        emitter.currentExpectedNumericKind = null
        emitter.currentTailExpectsUnitResultOk = false
        emitter.currentExpectedParseTargetType = null
        val blockFrameVar = emitter.allocateBlockStackFrameVarName()
        emitter.currentBlockUsesStackFrame = false
        emitter.currentBlockStackFrameVar = blockFrameVar
        emitter.activeBlockStackFrameVars = prevActiveBlockStackFrameVars + blockFrameVar
        emitter.activeLocalBlockItems = localScopeItems + prevLocalBlockItems
        emitter.scopeBuilder.enterCompr()
        try {
            registerLocalItemsAndScopes(prevLocalForeignRenames)
            val preBodyCount = lines.size
            emitHoistedLocalItems(innerIndent, lines)
            val bodyStartIndex = lines.size
            renderStmtsRange(
                startIdx = 0,
                endIdx = stmts.size,
                lines = lines,
                innerIndent = innerIndent,
                returnsValue = returnsValue,
                effectiveLastExecIdx = lastExecutableIdx,
                blockEntryExpectedKind = blockEntryExpectedKind,
                blockEntryTailExpectsUnitResultOk = blockEntryTailExpectsUnitResultOk,
                blockEntryExpectedParseTarget = blockEntryExpectedParseTarget,
                discardLastStmtValue = discardLastStmtValue,
            )
            if (closeBraceTrivia.isNotBlank()) lines += closeBraceTrivia.trimEnd('\n')
            lines.addAll(trailingInjectedLines)
            if (emitter.headerContext.isBatchCrateOutput || emitter.headerContext.testClassName != null) emitter.sanitizeBatchBlockLocals(lines)
            if (emitter.currentBlockUsesStackFrame && lines.size > bodyStartIndex) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.withStackFrame")
                val bodyLines = lines.subList(bodyStartIndex, lines.size).toMutableList()
                while (lines.size > bodyStartIndex) {
                    lines.removeAt(lines.lastIndex)
                }
                if (returnsValue) {
                    val lastBodyIdx = bodyLines.indexOfLast { it.isNotBlank() }
                    if (lastBodyIdx >= 0) {
                        val lastParts = bodyLines[lastBodyIdx].split('\n').toMutableList()
                        val codePartIdx = findFirstNonCommentLineIndex(lastParts)
                        if (codePartIdx >= 0) {
                            val codeLine = lastParts[codePartIdx]
                            val ws = codeLine.takeWhile { it == ' ' || it == '\t' }
                            val trimmedCode = codeLine.substring(ws.length)
                            if (trimmedCode.startsWith("return ") && trimmedCode.length > "return ".length) {
                                lastParts[codePartIdx] = "$ws${trimmedCode.removePrefix("return ")}"
                                bodyLines[lastBodyIdx] = lastParts.joinToString("\n")
                            }
                        }
                    }
                }
                val returnPrefix = if (returnsValue) "return " else ""
                lines += "${innerIndent}${returnPrefix}withStackFrame { $blockFrameVar ->"
                for (bLine in bodyLines) {
                    val indented =
                        bLine
                            .split('\n')
                            .joinToString("\n") { sub -> if (sub.isEmpty()) sub else "    $sub" }
                    lines += indented
                }
                lines += "$innerIndent}"
            }
            if (preBodyCount < 0) error("unreachable")
        } finally {
            emitter.inspector.declaredTopLevelFnRawNames.removeAll(savedBlockLocalFnRawNames)
            emitter.inspector.externFnKotlinNames.removeAll(savedBlockLocalExternFnNames)
            emitter.inspector.localInlineModuleNames.removeAll(savedBlockLocalInlineModNames)
            val retTypesMap = emitter.inspector.topLevelFnReturnSynTypes
            for ((fnKey, prevSyn) in prevBlockLocalFnReturnSynTypes) {
                if (prevSyn == null) retTypesMap.remove(fnKey) else retTypesMap[fnKey] = prevSyn
            }
            val aliasMap = emitter.inspector.typeAliasTargets
            for ((aliasKey, prevSyn) in prevBlockLocalTypeAliases) {
                if (prevSyn == null) aliasMap.remove(aliasKey) else aliasMap[aliasKey] = prevSyn
            }
            emitter.currentExpectedNumericKind = blockEntryExpectedKind
            emitter.currentTailExpectsUnitResultOk = blockEntryTailExpectsUnitResultOk
            emitter.currentExpectedParseTargetType = blockEntryExpectedParseTarget
            emitter.currentBorrowedPlaceLocals = prevBorrowedPlaceLocals
            emitter.currentAddressableLocals = prevAddressableLocals
            emitter.currentArrayPointerLocals = prevArrayPointerLocals
            emitter.currentStackMutRefLocals = prevStackMutRefLocals
            emitter.currentSlicePointerAliases = prevSlicePointerAliases
            emitter.currentMutListIterLocals = prevMutListIterLocals
            emitter.currentMutIterElemToIter = prevMutIterElemToIter
            emitter.currentBoxedResultLocals = prevBoxedResultLocals
            emitter.currentBlockUsesStackFrame = prevBlockUsesStackFrame
            emitter.currentBlockStackFrameVar = prevBlockStackFrameVar
            emitter.activeBlockStackFrameVars = prevActiveBlockStackFrameVars
            emitter.currentTypedLocals = prevTypedLocals
            emitter.currentRefTypedLocals = prevRefTypedLocals
            emitter.currentDefaultPrimitiveLitLocals = prevDefaultPrimitiveLitLocals
            emitter.currentBlockStaticConstTypedLocals = prevBlockStaticConstTypedLocals
            emitter.currentAddressableArrayElementTypes = prevArrayElementTypes
            emitter.currentSourceParameterTypes = prevSourceParameterTypes
            emitter.currentLocalClosureParamSynTypes = prevLocalClosureParamTypes
            emitter.currentFunctionParamNumericKinds = prevFnParamNumericKinds
            emitter.currentFunctionParamPointerKinds = prevFnParamPointerKinds
            emitter.activeLocalBlockItems = prevLocalBlockItems
            emitter.activeLocalForeignFnRenames = prevLocalForeignRenames
            emitter.activeBlockEnumGlobOwners = prevBlockEnumGlobOwners
            emitter.scopeBuilder.exitCompr()
        }
    }

    fun renderStmtsRange(
        startIdx: Int,
        endIdx: Int,
        lines: MutableList<String>,
        innerIndent: String,
        returnsValue: Boolean,
        effectiveLastExecIdx: Int,
        blockEntryExpectedKind: NumericKind?,
        blockEntryTailExpectsUnitResultOk: Boolean,
        blockEntryExpectedParseTarget: String? = null,
        discardLastStmtValue: Boolean = false,
    ) {
        var idx = startIdx
        while (idx < endIdx) {
            val stmt = stmts[idx]
            if (stmt is Stmt.ItemStmt) {
                idx++
                continue
            }
            if (stmt is Stmt.ExprStmt &&
                stmt.expr.let { e ->
                    val u = emitter.unwrapParenOrGroupExpr(e)
                    u is Expr.If && u.elseBranch == null && emitter.isStaticallyFalseCfgCondition(u.cond)
                }
            ) {
                idx++
                continue
            }
            val refCellStep =
                tryRenderRefCellBorrowGuardScope(
                    idx = idx,
                    endIdx = endIdx,
                    innerIndent = innerIndent,
                    returnsValue = returnsValue,
                    effectiveLastExecIdx = effectiveLastExecIdx,
                    blockEntryExpectedKind = blockEntryExpectedKind,
                )
            if (refCellStep != null) {
                if (refCellStep.first.isNotBlank()) lines += refCellStep.first
                idx = refCellStep.second
                continue
            }
            if (stmt is Stmt.Local && stmt.init == null && stmt.pat is Pat.Ident && (stmt.pat as Pat.Ident).subpat == null && idx + 1 < endIdx) {
                if (tryFoldUninitializedLocalWithNext(stmt, stmt.pat as Pat.Ident, stmts[idx + 1], idx, innerIndent, returnsValue, effectiveLastExecIdx, lines)) {
                    idx += 2
                    continue
                }
            }
            val isLastExec = (idx == effectiveLastExecIdx)
            val isTail = isLastExec && returnsValue
            val isValueTailExpr =
                isLastExec &&
                    !returnsValue &&
                    ((stmt is Stmt.ExprStmt && stmt.semiToken == null) || (stmt is Stmt.MacroStmt && stmt.semiToken == null))
            val backwardLocalTarget =
                if (!isValueTailExpr && idx + 1 < endIdx && stmt is Stmt.Local) {
                    inferLocalTargetFromNextTraitReturnStmt(stmt, stmts[idx + 1])
                        ?: conversionLocalTargetFromBlockTail(stmt, idx, endIdx, effectiveLastExecIdx, returnsValue, blockEntryExpectedParseTarget)
                        ?: byteStringLocalSliceTarget(stmt)
                } else {
                    null
                }
            val held = heldArrays.around(stmt)
            val outerHeldArrays = emitter.currentHeldArrays
            lines += held.before.map { "$innerIndent$it" }
            val rendered =
                try {
                    emitter.currentHeldArrays = outerHeldArrays + held.places
                    if (isValueTailExpr) {
                        emitter.currentExpectedNumericKind = blockEntryExpectedKind
                        emitter.currentTailExpectsUnitResultOk = blockEntryTailExpectsUnitResultOk
                        emitter.currentExpectedParseTargetType = blockEntryExpectedParseTarget
                    } else {
                        emitter.currentExpectedNumericKind = null
                        emitter.currentTailExpectsUnitResultOk = false
                        emitter.currentExpectedParseTargetType = backwardLocalTarget
                    }
                    emitter.renderStmt(
                        stmt = stmt,
                        indent = innerIndent,
                        selfTypeName = selfTypeName,
                        isTailReturn = isTail,
                        isLastExecutableStmt = isLastExec,
                        localTypeImpls = localBlockImpls,
                        localSignatures = localBlockSignatures,
                        remainingStmts = if (idx + 1 < endIdx) stmts.subList(idx + 1, endIdx) else emptyList(),
                        discardValue = discardLastStmtValue && isLastExec,
                    )
                } finally {
                    emitter.currentHeldArrays = outerHeldArrays
                    emitter.currentExpectedNumericKind = null
                    emitter.currentTailExpectsUnitResultOk = false
                    emitter.currentExpectedParseTargetType = null
                }
            val putBack = held.after()
            if (putBack.isNotEmpty() && (isTail || isValueTailExpr)) {
                lines += "${innerIndent}try {"
                lines += rendered.prependIndent("    ")
                lines += "$innerIndent} finally {"
                lines += putBack.map { "$innerIndent    $it" }
                lines += "$innerIndent}"
                idx++
                continue
            }
            if (rendered.isNotBlank()) {
                val trimmedRendered = rendered.trimStart()
                if (lines.isNotEmpty() && trimmedRendered.startsWith("{")) {
                    val prev = lines[lines.lastIndex]
                    if (!prev.trimEnd().endsWith(";")) {
                        lines[lines.lastIndex] = "$prev;"
                    }
                } else if (emitter.headerContext.isBatchCrateOutput &&
                    stmt is Stmt.ItemStmt &&
                    lines.isNotEmpty() &&
                    lines.last().isNotBlank() &&
                    (trimmedRendered.startsWith("//") || trimmedRendered.startsWith("/**"))
                ) {
                    lines += ""
                }
                lines += rendered
            }
            if (stmt is Stmt.Local && idx + 1 < endIdx && stmt.init?.diverge == null) {
                val dropLocalKt =
                    (emitter.unwrapTransparentPat(stmt.pat) as? Pat.Ident)
                        ?.takeIf { it.subpat == null }
                        ?.ident
                        ?.cleanIdent()
                        ?.takeIf { it != "_" }
                        ?.let { raw -> emitter.scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw) }
                val dropLocalTy = dropLocalKt?.let { emitter.currentTypedLocals[it] }
                val tailExpr =
                    (stmts.getOrNull(endIdx - 1) as? Stmt.ExprStmt)
                        ?.expr
                        ?.let(emitter::unwrapParenOrGroupExpr)
                val returnsSelf =
                    dropLocalKt != null &&
                        (tailExpr as? Expr.Path)
                            ?.takeIf { it.qself == null }
                            ?.path
                            ?.lastCleanIdent()
                            ?.let { emitter.scopeBuilder.resolveLocalKotlinName(it) ?: rustValueIdentToKotlin(it) } == dropLocalKt
                if (dropLocalKt != null && dropLocalTy != null && !returnsSelf && emitter.typeHasDropImplInScope(dropLocalTy)) {
                    val guardedLines = mutableListOf<String>()
                    renderStmtsRange(
                        startIdx = idx + 1,
                        endIdx = endIdx,
                        lines = guardedLines,
                        innerIndent = "$innerIndent    ",
                        returnsValue = returnsValue,
                        effectiveLastExecIdx = effectiveLastExecIdx,
                        blockEntryExpectedKind = blockEntryExpectedKind,
                        blockEntryTailExpectsUnitResultOk = blockEntryTailExpectsUnitResultOk,
                        blockEntryExpectedParseTarget = blockEntryExpectedParseTarget,
                        discardLastStmtValue = discardLastStmtValue,
                    )
                    if (guardedLines.isNotEmpty()) {
                        lines += "${innerIndent}try {"
                        lines.addAll(guardedLines)
                        lines += "$innerIndent} finally {"
                        lines += "$innerIndent    $dropLocalKt.drop()"
                        lines += "$innerIndent}"
                        idx = endIdx
                        continue
                    }
                }
            }
            lines += putBack.map { "$innerIndent$it" }
            idx++
        }
    }

    /**
     * `let slice = b"foo";` is a `&[u8; 3]`, which Rust hands unchanged to every use that takes a `&[u8]`. With no
     * type written on the local nothing asks for the array, so the local is the byte slice its uses take.
     */
    private fun byteStringLocalSliceTarget(localStmt: Stmt.Local): String? {
        if (localStmt.pat is Pat.TypeAscription) return null
        (emitter.unwrapTransparentPat(localStmt.pat) as? Pat.Ident)?.takeIf { it.subpat == null } ?: return null
        val init = localStmt.init?.expr?.let(emitter::unwrapParenOrGroupExpr) as? Expr.Lit ?: return null
        return (if (emitter.headerContext.rawAbiMode) "List<UByte>" else "SliceRef<UByte>").takeIf { init.lit is Lit.ByteStr }
    }

    /** The type a local that converts to its use must have, read from the statement that ends this block. */
    private fun conversionLocalTargetFromBlockTail(
        localStmt: Stmt.Local,
        idx: Int,
        endIdx: Int,
        effectiveLastExecIdx: Int,
        returnsValue: Boolean,
        blockEntryExpectedParseTarget: String?,
    ): String? {
        if (effectiveLastExecIdx <= idx || effectiveLastExecIdx >= endIdx) return null
        val tailExpected =
            when {
                !returnsValue -> blockEntryExpectedParseTarget
                emitter.currentClosureLabel == null -> emitter.currentEnclosingReturnRenderedType
                else -> null
            }
        return emitter.inferConversionLocalTargetFromTail(
            localStmt = localStmt,
            between = stmts.subList(idx + 1, effectiveLastExecIdx),
            tailStmt = stmts[effectiveLastExecIdx],
            tailExpected = tailExpected,
        )
    }

    private fun inferLocalTargetFromNextTraitReturnStmt(
        localStmt: Stmt.Local,
        nextStmt: Stmt,
    ): String? {
        if (localStmt.init == null || localStmt.pat is Pat.TypeAscription) return null
        val identPat = (emitter.unwrapTransparentPat(localStmt.pat) as? Pat.Ident)?.takeIf { it.subpat == null } ?: return null
        val localRaw = identPat.ident.cleanIdent()
        val nextExpr =
            when (nextStmt) {
                is Stmt.ExprStmt -> nextStmt.expr
                else -> return null
            }
        val call = emitter.unwrapParenOrGroupExpr(nextExpr) as? Expr.Call ?: return null
        val singleArg =
            call.args
                .toList()
                .singleOrNull()
                ?.let { emitter.unwrapParenOrGroupExpr(it) } as? Expr.Path ?: return null
        if (singleArg.qself != null || singleArg.path.singleSegment()?.cleanIdent() != localRaw) return null
        val funcPath = emitter.unwrapParenOrGroupExpr(call.func) as? Expr.Path ?: return null
        val qs = funcPath.qself ?: return null
        val segs = funcPath.path.segments.toList()
        if (qs.position <= 0 || qs.position >= segs.size) return null
        val traitSeg = segs[qs.position - 1]
        val traitRaw = traitSeg.cleanIdent()
        val fnRaw = segs.last().cleanIdent()
        val retSyn =
            when {
                traitRaw == "MessageReceiveRetained" && fnRaw == "into_return" ->
                    (traitSeg.arguments as? PathArguments.AngleBracketed)
                        ?.args
                        ?.toList()
                        ?.filterIsInstance<GenericArgument.TypeArg>()
                        ?.getOrNull(1)
                        ?.type
                traitRaw == "ConvertReturn" && fnRaw == "convert_defined_return" -> qs.ty
                else -> null
            } ?: return null
        if (synTypeContainsInfer(retSyn)) return null
        return emitter.renderType(retSyn, selfTypeName).trim().takeIf {
            it.isNotEmpty() && it !in setOf("Unit", "Any", "Any?", "*") && !it.contains("uninferred")
        }
    }

    private fun tryFoldUninitializedLocalWithNext(
        stmt: Stmt.Local,
        identPat: Pat.Ident,
        nextStmt: Stmt,
        idx: Int,
        innerIndent: String,
        returnsValue: Boolean,
        effectiveLastExecIdx: Int,
        lines: MutableList<String>,
    ): Boolean {
        val rawVar = identPat.ident.toString().removePrefix("r#")
        val nextMac =
            when {
                nextStmt is Stmt.MacroStmt -> nextStmt.mac
                nextStmt is Stmt.Local && nextStmt.init?.diverge == null && nextStmt.init?.expr is Expr.Macro ->
                    (nextStmt.init!!.expr as Expr.Macro).mac
                else -> null
            }
        if (nextMac != null) {
            val delim = emitter.extractDelimitedMacroParts(nextMac, innerIndent, selfTypeName)
            if (delim != null && delim.second == rawVar) {
                val trivia1 = emitter.renderLeadingTriviaForSpan(stmt.nonDrainingSpan(), innerIndent)
                val trivia2 = emitter.renderLeadingTriviaForSpan(nextStmt.nonDrainingSpan(), innerIndent)
                val ktVar = emitter.bindScopedValueIdent(rawVar, identPat.ident.span(), identPat.mutability != null)
                val tryCall = emitter.renderSourceResultTry("${delim.first}(${delim.third})", "return")
                if (nextStmt is Stmt.MacroStmt) {
                    lines += "${trivia1}${trivia2}${innerIndent}val $ktVar = ($tryCall).content"
                } else {
                    val localNext = nextStmt as Stmt.Local
                    val (tokPat, tokTy) = emitter.renderLocalPattern(localNext.pat, selfTypeName, includeCtorInTupleStruct = false, bindToScope = true, allowUpperCaseIdentBinding = true)
                    val tokKeyword = if (emitter.isMutablePattern(localNext.pat)) "var" else "val"
                    val tokSuffix = if (tokTy != null) ": $tokTy" else ""
                    lines += "${trivia1}${trivia2}${innerIndent}val ${ktVar}Group = $tryCall"
                    lines += "${innerIndent}val $ktVar = ${ktVar}Group.content"
                    lines += "${innerIndent}$tokKeyword $tokPat$tokSuffix = ${ktVar}Group.token"
                }
                return true
            }
        }
        val (matchExpr, targetLocalStmt) =
            when {
                nextStmt is Stmt.ExprStmt && nextStmt.expr is Expr.Match && !(idx + 1 == effectiveLastExecIdx && returnsValue) ->
                    (nextStmt.expr as Expr.Match) to null
                nextStmt is Stmt.Local && nextStmt.init?.diverge == null && nextStmt.init?.expr is Expr.Match ->
                    (nextStmt.init!!.expr as Expr.Match) to nextStmt
                else -> return false
            }
        val folded =
            emitter.tryRenderDeferredLocalResultMatchInit(
                identPat = identPat,
                rawVar = rawVar,
                localStmt = stmt,
                matchStmt = nextStmt,
                matchExpr = matchExpr,
                targetLocalStmt = targetLocalStmt,
                innerIndent = innerIndent,
                selfTypeName = selfTypeName,
            ) ?: return false
        lines.addAll(folded)
        return true
    }

    private fun tryRenderRefCellBorrowGuardScope(
        idx: Int,
        endIdx: Int,
        innerIndent: String,
        returnsValue: Boolean,
        effectiveLastExecIdx: Int,
        blockEntryExpectedKind: NumericKind?,
    ): Pair<String, Int>? {
        val stmt = stmts[idx] as? Stmt.Local ?: return null
        val init = stmt.init?.takeIf { it.diverge == null } ?: return null
        val identPat = (emitter.unwrapTransparentPat(stmt.pat) as? Pat.Ident)?.takeIf { it.subpat == null } ?: return null
        val initCall = emitter.unwrapParenOrGroupExpr(init.expr) as? Expr.MethodCall ?: return null
        if (!initCall.args.isEmpty() || initCall.turbofish != null) return null
        val callMethod = initCall.method.toString().removePrefix("r#")
        if (callMethod != "borrow" && callMethod != "borrow_mut") return null
        val innerTy = emitter.inferExprRenderedType(initCall.receiver, selfTypeName).asKotlinRenderedType()?.singleArgOf("RefCell") ?: return null
        val rawVar = identPat.ident.toString().removePrefix("r#")
        val dropIdx = (idx + 1 until endIdx).firstOrNull { emitter.isDropOfLocalStmt(stmts[it], rawVar) }
        val scopeEnd = dropIdx ?: endIdx
        val nextIdx = if (dropIdx != null) dropIdx + 1 else endIdx
        val cellRendered = emitter.renderExpr(initCall.receiver, innerIndent, selfTypeName)
        val cellAtom = if (emitter.isAtomicPostfixReceiver(initCall.receiver, cellRendered)) cellRendered else "($cellRendered)"
        val isMut = (callMethod == "borrow_mut")
        val isStringMut = isMut && innerTy == "String"
        val borrowFn = if (isMut) "borrowMut" else "borrow"
        val useFn = if (isStringMut) "useMut" else "use"
        val guardVarTy =
            if (isStringMut || emitter.isRenderedRustOwnedString(innerTy)) {
                val carrier = if (isMut) "RefMut" else "Ref"
                "$carrier<$innerTy>"
            } else {
                innerTy
            }
        val triviaPrefix = emitter.renderLeadingTriviaForSpan(stmt.nonDrainingSpan(), innerIndent)
        val guardCapturesTail = returnsValue && scopeEnd == endIdx && effectiveLastExecIdx in (idx + 1) until scopeEnd

        val prevTyped = emitter.currentTypedLocals
        val prevMutableLists = emitter.currentMutableListLocals
        val prevVecs = emitter.currentVecLocals
        val prevSmartCast = emitter.currentSmartCastNonNullLocals
        val scopeLines = mutableListOf<String>()
        emitter.scopeBuilder.enterCompr()
        val boundKtVar =
            try {
                val ktVar = emitter.bindScopedValueIdent(rawVar, identPat.ident.span(), mutable = false)
                emitter.currentTypedLocals = prevTyped + (ktVar to guardVarTy)
                if (!isStringMut && innerTy.startsWith("MutableList<")) {
                    emitter.currentMutableListLocals = prevMutableLists + ktVar
                } else if (!isStringMut && innerTy.asKotlinRenderedType()?.simpleName == "Vec" && "Vec" !in emitter.inspector.declaredTypeNames) {
                    emitter.currentVecLocals = prevVecs + ktVar
                }
                val capturedTailKind =
                    if (guardCapturesTail) {
                        emitter.currentEnclosingReturnRenderedType?.let(emitter::resolveNumericKind) ?: blockEntryExpectedKind
                    } else {
                        null
                    }
                val capturedTailUnitResultOk =
                    guardCapturesTail && (rustResultOkPayloadType(emitter.currentEnclosingReturnRenderedType) == "Unit")
                renderStmtsRange(
                    startIdx = idx + 1,
                    endIdx = scopeEnd,
                    lines = scopeLines,
                    innerIndent = "$innerIndent    ",
                    returnsValue = false,
                    effectiveLastExecIdx = if (guardCapturesTail) effectiveLastExecIdx else -1,
                    blockEntryExpectedKind = capturedTailKind,
                    blockEntryTailExpectsUnitResultOk = capturedTailUnitResultOk,
                )
                if (emitter.headerContext.isBatchCrateOutput || emitter.headerContext.testClassName != null) emitter.sanitizeBatchBlockLocals(scopeLines)
                ktVar
            } finally {
                emitter.currentTypedLocals = prevTyped
                emitter.currentMutableListLocals = prevMutableLists
                emitter.currentVecLocals = prevVecs
                emitter.currentSmartCastNonNullLocals = prevSmartCast
                emitter.scopeBuilder.exitCompr()
            }

        val returnPrefix = if (guardCapturesTail && !emitter.stmtAlwaysDiverges(stmts[effectiveLastExecIdx])) "return " else ""
        val sb = StringBuilder()
        sb.append(triviaPrefix).append("$innerIndent$returnPrefix$cellAtom.$borrowFn().$useFn { $boundKtVar ->\n")
        for (line in scopeLines) {
            sb.append(line)
            if (!line.endsWith('\n')) sb.append('\n')
        }
        sb.append(innerIndent).append('}')
        return sb.toString() to nextIdx
    }
}

/** The kinds of number that the C function [foreign] takes, by parameter. */
private fun KotlinJ2KEmitter.foreignParamNumericKinds(
    foreign: ForeignItem.Fn,
    selfTypeName: String?,
): List<NumericKind?>? {
    val prevExtern = inExternAbiSignature
    inExternAbiSignature = true
    return try {
        extractSigParamNumericKinds(foreign.sig, selfTypeName)?.second
    } finally {
        inExternAbiSignature = prevExtern
    }
}

private fun ForeignItem.Fn.paramPointerKinds(): List<String> =
    sig.inputs.toList().filterIsInstance<FnArg.Typed>().map { arg ->
        when (val ty = unwrapSynType(arg.patType.ty)) {
            is SynType.Ptr -> if (ty.mutability is PointerMutability.Mut) "MUT_PTR" else "CONST_PTR"
            else -> ""
        }
    }

/** Makes the parameters of the C functions that [declared] has known to the calls that follow it. */
internal fun KotlinJ2KEmitter.registerForeignParams(
    declared: Item.ForeignMod,
    selfTypeName: String?,
) {
    for (foreign in declared.items) {
        if (foreign !is ForeignItem.Fn || foreignItemHasDocOnlyCfg(foreign)) continue
        val names = setOf(rustFunctionIdentToKotlin(foreign.sig.ident.toString()), foreign.sig.cleanFnName())
        foreignParamNumericKinds(foreign, selfTypeName)?.let { kinds ->
            currentFunctionParamNumericKinds = currentFunctionParamNumericKinds + names.associateWith { kinds }
        }
        val pointers = foreign.paramPointerKinds()
        if (pointers.any { it.isNotEmpty() }) {
            currentFunctionParamPointerKinds =
                currentFunctionParamPointerKinds + names.associateWith { pointers } + names.associate { "$it#${pointers.size}" to pointers }
        }
    }
}

internal fun KotlinJ2KEmitter.renderBlock(
    block: Block,
    indent: String,
    selfTypeName: String?,
    returnType: SynType? = null,
    leadingInjectedLines: List<String> = emptyList(),
    trailingInjectedLines: List<String> = emptyList(),
    allowExpressionBody: Boolean = false,
    discardLastStmtValue: Boolean = false,
): String {
    val stmts = deduplicateComplementaryCfgStmts(block.stmts)
    val innerIndent = "$indent    "
    val closeBraceTrivia = renderLeadingTriviaForSpan(block.braceToken.span.close(), innerIndent)
    if (stmts.isEmpty() && leadingInjectedLines.isEmpty() && trailingInjectedLines.isEmpty() && closeBraceTrivia.isBlank()) {
        return "{}"
    }
    val lines = mutableListOf<String>()
    lines.addAll(leadingInjectedLines)

    val effectiveRenderedRet = if (returnType != null) currentEnclosingReturnRenderedType ?: renderType(returnType, selfTypeName) else null
    val returnsValue = effectiveRenderedRet != null && effectiveRenderedRet != "Unit"

    BlockEmissionScope(this, stmts, selfTypeName).executeBlock(
        innerIndent = innerIndent,
        returnsValue = returnsValue,
        lines = lines,
        closeBraceTrivia = closeBraceTrivia,
        trailingInjectedLines = trailingInjectedLines,
        discardLastStmtValue = discardLastStmtValue,
    )

    if (lines.isEmpty()) return "{}"
    if (allowExpressionBody && headerContext.isBatchCrateOutput && returnsValue && lines.size == 1) {
        val single = lines[0]
        val returnPrefix = "${innerIndent}return "
        if (single.startsWith(returnPrefix)) {
            val exprText = single.removePrefix(returnPrefix)
            val exprIds = KotlinTokenWalker(exprText).collectFilteredIdentifiers()
            if ("return" !in exprIds && "throw" !in exprIds) {
                return if (exprText.contains('\n')) "=\n$innerIndent$exprText" else "= $exprText"
            }
        }
    }
    val sb = StringBuilder("{\n")
    for (line in lines) {
        sb.append(line)
        if (!line.endsWith('\n')) sb.append('\n')
    }
    return sb.append(indent).append("}").toString()
}

private fun KotlinJ2KEmitter.isDropOfLocalStmt(stmt: Stmt, rawVar: String): Boolean {
    val exprStmt = stmt as? Stmt.ExprStmt ?: return false
    val call = unwrapParenOrGroupExpr(exprStmt.expr) as? Expr.Call ?: return false
    val path = (call.func as? Expr.Path)?.takeIf { it.qself == null }?.path ?: return false
    val pathSegs = path.segments.toList()
    val segs = pathSegs.map { it.ident.toString().removePrefix("r#") }
    if (segs.lastOrNull() != "drop" || segs.dropLast(1).any { it !in setOf("core", "std", "mem") }) return false
    val singleArg = call.args.toList().singleOrNull() ?: return false
    return singlePlainPathCleanIdent(singleArg) == rawVar
}

private fun KotlinJ2KEmitter.stmtAlwaysDiverges(stmt: Stmt): Boolean =
    stmt is Stmt.ExprStmt && exprAlwaysDiverges(stmt.expr)

private fun KotlinJ2KEmitter.exprAlwaysDiverges(expr: Expr): Boolean =
    when (val core = unwrapParenOrGroupExpr(expr)) {
        is Expr.Return, is Expr.Break, is Expr.Continue -> true
        is Expr.Macro -> core.mac.path.lastIdentText() in setOf("panic", "unreachable", "todo", "unimplemented")
        is Expr.BlockExpr -> {
            val blockStmts = core.block.stmts
            blockStmts.lastOrNull()?.let(::stmtAlwaysDiverges) == true
        }
        is Expr.If -> {
            val elseExpr = core.elseBranch?.expr
            val thenStmts = core.thenBranch.stmts
            elseExpr != null && thenStmts.lastOrNull()?.let(::stmtAlwaysDiverges) == true && exprAlwaysDiverges(elseExpr)
        }
        is Expr.Match -> core.arms.isNotEmpty() && core.arms.all { exprAlwaysDiverges(it.body) }
        else -> false
    }

internal fun KotlinJ2KEmitter.sanitizeBatchBlockLocals(lines: MutableList<String>) {
    for (i in lines.indices.reversed()) {
        val entryLines = lines[i].split('\n')
        val firstCodeIdx = findFirstNonCommentLineIndex(entryLines)
        if (firstCodeIdx < 0) continue
        val triviaPart = if (firstCodeIdx > 0) entryLines.subList(0, firstCodeIdx).joinToString("\n") else ""
        val afterText = if (i + 1 < lines.size) lines.subList(i + 1, lines.size).joinToString("\n") else ""
        val afterWalker = KotlinTokenWalker(afterText)
        val tailLines = entryLines.subList(firstCodeIdx + 1, entryLines.size)
        val decl = KotlinTokenWalker(entryLines[firstCodeIdx]).parseSingleLineLocalDeclaration()
        if (decl == null) {
            val destructuringUpdated = replaceUnusedDestructuredBindings(entryLines[firstCodeIdx], afterWalker)
            if (destructuringUpdated != null) {
                val updatedCode = (listOf(destructuringUpdated) + tailLines).joinToString("\n")
                lines[i] = if (triviaPart.isNotEmpty()) "$triviaPart\n$updatedCode" else updatedCode
            }
            continue
        }
        if (tailLines.isNotEmpty()) {
            if (!KotlinTokenWalker(decl.rhs).hasUnclosedDelimiters()) continue
            val prefixBeforeLast = (listOf(decl.rhs) + tailLines.dropLast(1)).joinToString("\n")
            if (!KotlinTokenWalker(prefixBeforeLast).hasUnclosedDelimiters()) continue
        }
        val fullRhs = if (tailLines.isEmpty()) decl.rhs else (listOf(decl.rhs).filter { it.isNotEmpty() } + tailLines).joinToString("\n")
        if (!afterWalker.containsIdentifier(decl.ident)) {
            val keptLine =
                if (isSideEffectFreeRenderedKotlinRhs(fullRhs)) {
                    triviaPart
                } else {
                    val exprLines = listOfNotNull("${decl.indent}${decl.rhs}".takeIf { decl.rhs.isNotEmpty() }) + tailLines
                    val exprStmt = exprLines.joinToString("\n")
                    if (triviaPart.isNotEmpty()) "$triviaPart\n$exprStmt" else exprStmt
                }
            if (keptLine.isNotEmpty()) lines[i] = keptLine else lines.removeAt(i)
            continue
        }
        if (decl.keyword == "var" && !afterWalker.isIdentifierMutated(decl.ident)) {
            val updatedHead = "${decl.indent}val ${decl.ident}${decl.typeClause} = ${decl.rhs}".trimEnd()
            val updatedCode = (listOf(updatedHead) + tailLines).joinToString("\n")
            lines[i] = if (triviaPart.isNotEmpty()) "$triviaPart\n$updatedCode" else updatedCode
        }
    }
}

private fun findFirstNonCommentLineIndex(entryLines: List<String>): Int {
    var inBlockComment = false
    return entryLines.indexOfFirst { raw ->
        val t = raw.trim()
        when {
            inBlockComment -> {
                if ("*/" in t) inBlockComment = false
                false
            }
            t.isEmpty() || t.startsWith("//") -> false
            t.startsWith("/*") -> {
                if ("*/" !in t) inBlockComment = true
                false
            }
            else -> true
        }
    }
}

private fun replaceUnusedDestructuredBindings(
    codeLine: String,
    afterWalker: KotlinTokenWalker,
): String? {
    val ws = codeLine.takeWhile { it == ' ' || it == '\t' }
    val trimmed = codeLine.substring(ws.length)
    val kw =
        when {
            trimmed.startsWith("val (") -> "val"
            trimmed.startsWith("var (") -> "var"
            else -> return null
        }
    val openIdx = trimmed.indexOf('(')
    val closeIdx = trimmed.indexOf(')', startIndex = openIdx + 1)
    if (openIdx < 0 || closeIdx <= openIdx) return null
    val afterClose = trimmed.substring(closeIdx + 1).trimStart()
    if (!afterClose.startsWith("=")) return null
    val inside = trimmed.substring(openIdx + 1, closeIdx)
    val parts = inside.split(',')
    var changed = false
    val updatedParts =
        parts.map { rawPart ->
            val pTrim = rawPart.trim()
            val identPart = pTrim.substringBefore(':').trim()
            if (identPart.isNotEmpty() &&
                identPart != "_" &&
                identPart != "ignored" &&
                identPart.all { it.isLetterOrDigit() || it == '_' } &&
                !afterWalker.containsIdentifier(identPart)
            ) {
                changed = true
                "_"
            } else {
                pTrim
            }
        }
    if (!changed) return null
    return "$ws$kw (${updatedParts.joinToString(", ")})${trimmed.substring(closeIdx + 1)}"
}

internal fun KotlinJ2KEmitter.extractDelimitedMacroParts(
    mac: Macro,
    indent: String,
    selfTypeName: String?,
): Triple<String, String, String>? {
    val macroName = mac.path.lastIdentText() ?: return null
    if (macroName != "parenthesized" && macroName != "braced" && macroName != "bracketed") return null
    val cursor = RustTokenCursor(mac.tokens.clone().toList())
    if (cursor.size < 3 || cursor.identAt(1) != "in") return null
    val targetIdent = cursor.cleanIdentAt(0) ?: return null
    val streamTokens = TokenStream.fromTokenTrees(cursor.trees.subList(2, cursor.size))
    return Triple(macroName, targetIdent, parseAndRenderTokenStreamAsExpr(streamTokens, indent, selfTypeName))
}

internal fun KotlinJ2KEmitter.tryRenderDeferredLocalResultMatchInit(
    identPat: Pat.Ident,
    rawVar: String,
    localStmt: Stmt.Local,
    matchStmt: Stmt,
    matchExpr: Expr.Match,
    targetLocalStmt: Stmt.Local?,
    innerIndent: String,
    selfTypeName: String?,
): List<String>? {
    if ("Ok" in inspector.declaredTypeNames || "Err" in inspector.declaredTypeNames) return null
    val arms = matchExpr.arms
    if (arms.size != 2 || arms.any { armGuardExpr(it) != null }) return null
    val firstPat = unwrapTransparentPat(armPattern(arms[0]))
    val secondPat = unwrapTransparentPat(armPattern(arms[1]))
    val (okArm, errArm) =
        when {
            isStdlibResultArmPat(firstPat, "Ok") && isStdlibResultArmPat(secondPat, "Err") -> arms[0] to arms[1]
            isStdlibResultArmPat(secondPat, "Ok") && isStdlibResultArmPat(firstPat, "Err") -> arms[1] to arms[0]
            else -> return null
        }
    val okBlock = (okArm.body as? Expr.BlockExpr)?.block ?: return null
    val errBodyUnwrapped =
        when (val eb = errArm.body) {
            is Expr.BlockExpr -> {
                val singleEbStmt = eb.block.stmts.singleOrNull()
                (singleEbStmt as? Stmt.ExprStmt)?.expr
            }
            else -> eb
        } ?: return null
    if (errBodyUnwrapped !is Expr.Return) return null
    val assignsTarget =
        okBlock.stmts.any { s ->
            s is Stmt.ExprStmt && s.expr is Expr.Assign && extractAssignedRootIdent((s.expr as Expr.Assign).left) == rawVar
        }
    if (!assignsTarget) return null

    val trivia1 = renderLeadingTriviaForSpan(localStmt.nonDrainingSpan(), innerIndent)
    val trivia2 = renderLeadingTriviaForSpan(matchStmt.nonDrainingSpan(), innerIndent)
    val subjectRendered = renderExpr(matchExpr.expr, innerIndent, selfTypeName)
    val okTuple = unwrapTransparentPat(armPattern(okArm)) as Pat.TupleStruct
    val okSubPat = okTuple.elems.toList().firstOrNull()
    val errTuple = unwrapTransparentPat(armPattern(errArm)) as? Pat.TupleStruct
    val errSubPat = errTuple?.elems?.toList()?.firstOrNull()

    val out = mutableListOf<String>()
    val okVar = scopeBuilder.bindLocal("_ok", "matchVal", matchExpr.expr.span()).kotlinName
    val taggedCore = usesTaggedCoreResult()
    val errRender =
        run {
            scopeBuilder.enterCompr()
            try {
                val errParam =
                    if (errSubPat is Pat.Ident && errSubPat.subpat == null && errSubPat.ident.toString() != "_") {
                        val rawErr = errSubPat.ident.toString().removePrefix("r#")
                        bindScopedValueIdent(rawErr, errSubPat.ident.span(), mutable = false)
                    } else if (taggedCore) {
                        "err"
                    } else {
                        null
                    }
                val renderedReturn = renderExpr(errBodyUnwrapped, "$innerIndent    ", selfTypeName)
                when {
                    taggedCore -> "{ val $errParam = matchResult.errValue(); $renderedReturn }"
                    errParam != null -> "{ $errParam -> $renderedReturn }"
                    else -> "{ $renderedReturn }"
                }
            } finally {
                scopeBuilder.exitCompr()
            }
        }
    if (taggedCore) {
        val resultType = sourceResultName()
        out += "${trivia1}${trivia2}${innerIndent}val $okVar = when (val matchResult = $subjectRendered) { is $resultType.Ok<*, *> -> matchResult.okValue(); is $resultType.Err<*, *> -> $errRender }"
    } else {
        out += "${trivia1}${trivia2}${innerIndent}val $okVar = $subjectRendered.getOrElse $errRender"
    }
    if (okSubPat != null) out += extractMatchArmBindings(okSubPat, okVar, innerIndent, selfTypeName, bindToScope = true)

    val isMut = identPat.mutability != null
    val kw = if (isMut) "var" else "val"
    var boundVar = false
    for ((sIdx, s) in okBlock.stmts.withIndex()) {
        if (s is Stmt.ExprStmt && s.expr is Expr.Assign) {
            val assignExpr = s.expr as Expr.Assign
            if (!boundVar && extractAssignedRootIdent(assignExpr.left) == rawVar) {
                val ktVar = bindScopedValueIdent(rawVar, identPat.ident.span(), isMut)
                out += "$innerIndent$kw $ktVar = ${renderExpr(assignExpr.right, innerIndent, selfTypeName)}"
                boundVar = true
                continue
            }
        }
        if (sIdx == okBlock.stmts.lastIndex && s is Stmt.ExprStmt && s.semiToken == null) {
            if (targetLocalStmt != null) {
                val (tokPat, tokTy) = renderLocalPattern(targetLocalStmt.pat, selfTypeName, includeCtorInTupleStruct = false, bindToScope = true, allowUpperCaseIdentBinding = true)
                val tokKeyword = if (isMutablePattern(targetLocalStmt.pat)) "var" else "val"
                val tokSuffix = if (tokTy != null) ": $tokTy" else ""
                val tailVal = renderExpr(s.expr, innerIndent, selfTypeName)
                if (tokPat != "_" && tokPat.isNotEmpty()) out += "$innerIndent$tokKeyword $tokPat$tokSuffix = $tailVal"
                continue
            }
            if (isSideEffectFreeExpr(s.expr)) continue
        }
        val renderedS = renderStmt(s, innerIndent, selfTypeName, isTailReturn = false)
        if (renderedS.isNotBlank()) out += renderedS
    }
    return if (boundVar) out else null
}

internal fun KotlinJ2KEmitter.isStdlibResultArmPat(pat: Pat, variant: String): Boolean {
    if (pat !is Pat.TupleStruct) return false
    val segs = pat.path.segments.toList()
    val matchesPath =
        (segs.size == 1 && segs[0].ident.toString() == variant) ||
            (
                segs.size >= 2 &&
                    segs.last().ident.toString() == variant &&
                    segs.dropLast(1).all {
                        val prefix = it.ident.toString()
                        prefix in IGNORED_PATH_PREFIXES || prefix in STDLIB_PRELUDE_REEXPORT_MODULES || prefix == "Result" || prefix == "result"
                    }
            )
    if (!matchesPath) return false
    val elems = pat.elems.toList()
    return elems.size == 1 && !isDiscriminatingSubpattern(elems[0])
}

internal fun unwrapDiscardedStmtTarget(expr: Expr): Expr {
    var cur = expr
    while (true) {
        cur =
            when (cur) {
                is Expr.Paren -> cur.expr
                is Expr.Group -> cur.expr
                is Expr.BlockExpr -> {
                    val onlyStmt = cur.block.stmts.singleOrNull()
                    if (onlyStmt is Stmt.ExprStmt && onlyStmt.semiToken == null) onlyStmt.expr else return cur
                }
                else -> return cur
            }
    }
}

internal fun KotlinJ2KEmitter.renderStmt(
    stmt: Stmt,
    indent: String,
    selfTypeName: String?,
    isTailReturn: Boolean,
    isLastExecutableStmt: Boolean = false,
    localTypeImpls: Map<String, List<Item.Impl>> = emptyMap(),
    localSignatures: MutableMap<String, Int> = linkedMapOf(),
    remainingStmts: List<Stmt> = emptyList(),
    discardValue: Boolean = false,
): String {
    val triviaPrefix = renderLeadingTriviaForSpan(stmt.nonDrainingSpan(), indent)
    val runtimeCfgGuard = if (!isTailReturn) extractRuntimePointerWidthCfgGuard(stmt, registerImport = false) else null
    val stmtIndent = if (runtimeCfgGuard != null) "$indent    " else indent
    val body =
        when (stmt) {
            is Stmt.Local -> renderStmtLocal(stmt, stmtIndent, selfTypeName, remainingStmts)
            is Stmt.ItemStmt ->
                renderItem(
                    item = stmt.item,
                    indent = stmtIndent,
                    localTypeImpls = localTypeImpls,
                    isLocalItem = true,
                    scopeSignatures = localSignatures,
                )
            is Stmt.ExprStmt -> {
                val expr = stmt.expr
                val hasSemi = stmt.semiToken != null
                if (isTailReturn && !hasSemi && !isExplicitControlFlowJump(expr)) {
                    renderTailReturnExpr(expr, stmtIndent, selfTypeName)
                } else {
                    val savedExpectedTarget = currentExpectedParseTargetType
                    val externMac =
                        if (savedExpectedTarget == null &&
                            (hasSemi || (isLastExecutableStmt && currentEnclosingReturnRenderedType == "Unit"))
                        ) {
                            unwrapExternDispatchMacroExpr(expr)
                        } else {
                            null
                        }
                    if (externMac != null) {
                        currentExpectedParseTargetType = "Unit"
                    }
                    val prevDirectStmtExpr = currentDirectStmtExpr
                    currentDirectStmtExpr =
                        if (hasSemi || !isLastExecutableStmt || discardValue || currentEnclosingReturnRenderedType == "Unit") {
                            unwrapDiscardedStmtTarget(expr)
                        } else {
                            null
                        }
                    val rawRendered =
                        try {
                            renderExpr(expr, stmtIndent, selfTypeName)
                        } finally {
                            currentDirectStmtExpr = prevDirectStmtExpr
                            currentExpectedParseTargetType = savedExpectedTarget
                        }
                    val rendered =
                        if (currentTailExpectsUnitResultOk && !hasSemi && isLastExecutableStmt) {
                            coerceTailFmtUnitToResultOk(expr, rawRendered, selfTypeName, stmtIndent)
                        } else {
                            rawRendered
                        }
                    when {
                        rendered.isBlank() || rendered.trim() == "Unit" || rendered.trim() == "this" -> ""
                        else -> "$stmtIndent$rendered"
                    }
                }
            }
            is Stmt.MacroStmt -> {
                val macName = stmt.mac.path.lastCleanIdent()
                val savedMacTarget = currentExpectedParseTargetType
                val isDispatchMac = macName in activeRules().exprExternDispatchMacroRulesByName
                if (currentExpectedParseTargetType == null) {
                    if (stmt.semiToken == null &&
                        isTailReturn &&
                        (macName == "vec" || isDispatchMac)
                    ) {
                        currentExpectedParseTargetType = currentEnclosingReturnRenderedType
                    } else if (stmt.semiToken != null && isDispatchMac) {
                        currentExpectedParseTargetType = "Unit"
                    }
                }
                val rawRendered =
                    try {
                        renderMacroInvocationAsStmtOrExpr(stmt.mac, stmtIndent, selfTypeName)
                    } finally {
                        currentExpectedParseTargetType = savedMacTarget
                    }
                val isWriteMacTail =
                    stmt.semiToken == null &&
                        macName in setOf("write", "writeln") &&
                        rustResultOkPayloadType(currentEnclosingReturnRenderedType) == "Unit" &&
                        (isTailReturn || (isLastExecutableStmt && currentTailExpectsUnitResultOk))
                val rendered =
                    if (isWriteMacTail && rawRendered.isNotBlank()) {
                        val okVal = enclosingUnitResultOkExpr() ?: "${sourceResultName()}.Ok(Unit)"
                        if (rawRendered.contains('\n')) "run {\n$rawRendered\n$okVal\n}" else "run { $rawRendered; $okVal }"
                    } else {
                        rawRendered
                    }
                when {
                    rendered.isBlank() -> ""
                    stmt.semiToken == null && !headerContext.isBatchCrateOutput && isTailReturn ->
                        "${stmtIndent}return $rendered"
                    stmt.semiToken == null && isTailReturn && !rendered.startsWith("error(") -> "${stmtIndent}return $rendered"
                    else -> "$stmtIndent$rendered"
                }
            }
        }
    if (runtimeCfgGuard != null) {
        if (body.isBlank()) return ""
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.Usize")
        return "${triviaPrefix}${indent}if ($runtimeCfgGuard) {\n$body\n$indent}"
    }
    return if (triviaPrefix.isEmpty()) body else "$triviaPrefix$body"
}

internal fun KotlinJ2KEmitter.isExplicitControlFlowJump(expr: Expr): Boolean =
    when (expr) {
        is Expr.Return, is Expr.Break, is Expr.Continue,
        is Expr.While, is Expr.ForLoop, is Expr.Assign,
        -> true
        is Expr.Loop ->
            !loopHasValueBreak(
                expr.body,
                expr.label
                    ?.name
                    ?.ident
                    ?.toString()
                    ?.removePrefix("r#"),
            )
        else -> false
    }

internal fun KotlinJ2KEmitter.shouldPropagateEnclosingReturnAsParseTarget(
    expr: Expr,
    enclosingReturn: String?,
): Boolean {
    val unwrapped = unwrapParenOrGroupExpr(expr)
    val parsedEnclosing = enclosingReturn.asKotlinRenderedType()
    val hasNullablePairOrTripleElem =
        parsedEnclosing?.headPath in setOf("Pair", "Triple", "kotlin.Pair", "kotlin.Triple") &&
            parsedEnclosing!!.typeArgs.any { arg ->
                val t = arg.trim()
                t.endsWith("?") || containsTaggedCoreOptionType(t)
            }
    return unwrapped is Expr.Macro ||
        unwrapped is Expr.Cast ||
        (
            unwrapped is Expr.MethodCall &&
                unwrapped.method.cleanIdent() in setOf("map", "map_err") &&
                rustResultOkPayloadType(enclosingReturn) != null
        ) ||
        (hasNullablePairOrTripleElem && (unwrapped is Expr.Tuple || unwrapped is Expr.If || unwrapped is Expr.Match || unwrapped is Expr.BlockExpr)) ||
        containsTaggedCoreOptionType(enclosingReturn)
}

internal fun KotlinJ2KEmitter.renderTailReturnExpr(expr: Expr, indent: String, selfTypeName: String?): String {
    val retNumKind = currentEnclosingReturnRenderedType?.let(this::resolveNumericKind)
    val savedTailOk = currentTailExpectsUnitResultOk
    val savedParseTarget = currentExpectedParseTargetType
    val savedDirectTailExpr = currentDirectTailReturnExpr
    currentTailExpectsUnitResultOk = (rustResultOkPayloadType(currentEnclosingReturnRenderedType) == "Unit")
    currentDirectTailReturnExpr = unwrapParenOrGroupExpr(expr)
    recordReturnedSliceConversion(expr, selfTypeName)
    if (currentExpectedParseTargetType == null &&
        shouldPropagateEnclosingReturnAsParseTarget(expr, currentEnclosingReturnRenderedType)
    ) {
        currentExpectedParseTargetType = currentEnclosingReturnRenderedType
    }
    val rawRendered =
        try {
            renderTypedNumericInitializer(expr, retNumKind, indent, selfTypeName)
        } finally {
            currentTailExpectsUnitResultOk = savedTailOk
            currentExpectedParseTargetType = savedParseTarget
            currentDirectTailReturnExpr = savedDirectTailExpr
        }
    val coercedTrait = coerceExprViaConditionalTraitAdapterIfNeeded(expr, rawRendered, currentEnclosingReturnRenderedType, selfTypeName)
    val coercedPtr = coerceRenderedExprToExpectedPointerType(expr, coercedTrait, currentEnclosingReturnRenderedType, selfTypeName)
    val coercedDeref = coerceExprViaDerefIfNeeded(expr, coercedPtr, currentEnclosingReturnRenderedType, selfTypeName)
    val coercedSelf = castTraitDefaultThisToSelfIfNeeded(coercedDeref, currentEnclosingReturnRenderedType)
    val rendered = if (enclosingUnitResultOkExpr() != null) coerceTailFmtUnitToResultOk(expr, coercedSelf, selfTypeName, indent) else coercedSelf
    if (rendered.isBlank()) return ""
    if ((headerContext.isBatchCrateOutput && rendered.trimStart().startsWith("error(")) || blockEndsWithUnconditionalDiverge(expr)) {
        return "$indent$rendered"
    }
    return "${indent}return $rendered"
}

private fun KotlinJ2KEmitter.blockEndsWithUnconditionalDiverge(expr: Expr): Boolean {
    val block =
        when (val u = unwrapParenOrGroupExpr(expr)) {
            is Expr.BlockExpr -> u.block
            is Expr.Unsafe -> u.block
            else -> return false
        }
    val lastStmt = block.stmts.lastOrNull { it !is Stmt.ItemStmt } as? Stmt.ExprStmt ?: return false
    return when (val inner = unwrapParenOrGroupExpr(lastStmt.expr)) {
        is Expr.Return, is Expr.Break, is Expr.Continue -> true
        is Expr.Loop ->
            !loopHasValueBreak(
                inner.body,
                inner.label
                    ?.name
                    ?.ident
                    ?.toString()
                    ?.removePrefix("r#"),
            )
        is Expr.BlockExpr, is Expr.Unsafe -> blockEndsWithUnconditionalDiverge(inner)
        else -> false
    }
}

internal fun KotlinJ2KEmitter.recordLocalClosureParamSynTypes(
    patText: String,
    initExpr: Expr,
) {
    if (patText.startsWith("(") || patText == "_") return
    val closure = unwrapParenOrGroupExpr(initExpr) as? Expr.Closure ?: return
    val paramSynTypes =
        closure.inputs.toList().map { inputPat ->
            var curPat: Pat = inputPat
            while (curPat is Pat.PatParen || curPat is Pat.Reference) {
                curPat = if (curPat is Pat.PatParen) curPat.pat else (curPat as Pat.Reference).pat
            }
            (curPat as? Pat.TypeAscription)?.ty
        }
    if (paramSynTypes.any { it != null }) {
        currentLocalClosureParamSynTypes = currentLocalClosureParamSynTypes + (patText to paramSynTypes)
    }
}

private fun hasRemainingWriteMacroTarget(
    rawIdent: String,
    remainingStmts: List<Stmt>,
): Boolean {
    var matched = false
    val scanner =
        object : ScopedBlockAstVisitor() {
            private fun checkMacro(mac: Macro) {
                if (matched) return
                if (mac.path.lastCleanIdent() !in setOf("write", "writeln")) return
                val trees = mac.tokens.clone().toList()
                val firstArg = mutableListOf<TokenTree>()
                for (tt in trees) {
                    if (tt is TokenTree.Punct && tt.value.asChar() == ',') break
                    firstArg += tt
                }
                if (firstArg.isNotEmpty() &&
                    RustTokenCursor.containsAnyIdentRecursive(TokenStream.fromTokenTrees(firstArg), setOf(rawIdent))
                ) {
                    matched = true
                }
            }

            override fun visitExprMacro(e: Expr.Macro) {
                checkMacro(e.mac)
                super.visitExprMacro(e)
            }

            override fun visitStmtMacro(s: Stmt.MacroStmt) {
                checkMacro(s.mac)
                super.visitStmtMacro(s)
            }
        }
    remainingStmts.forEach(scanner::visitStmt)
    return matched
}

private fun KotlinJ2KEmitter.inferLocalClosureParamTypes(
    localRawName: String,
    closure: Expr.Closure,
    remainingStmts: List<Stmt>,
    selfTypeName: String?,
): Pair<Map<Int, String>, String?> {
    fun unwrapInferClosureParamIdent(pat: Pat): Pat.Ident? {
        val u = unwrapTransparentPat(pat)
        if (u is Pat.Ident) return u
        if (u is Pat.TypeAscription && synTypeContainsInfer(u.ty)) {
            return unwrapTransparentPat(u.pat) as? Pat.Ident
        }
        return null
    }
    val inputs = closure.inputs.toList()
    val untypedIdxs =
        inputs.mapIndexedNotNull { idx, pat ->
            idx.takeIf { unwrapInferClosureParamIdent(pat) != null }
        }
    if (untypedIdxs.isEmpty()) return emptyMap<Int, String>() to null
    val untypedIdxSet = untypedIdxs.toSet()

    fun isConcreteParamType(ty: String?): Boolean {
        val clean = ty?.trim() ?: return false
        return clean.isNotEmpty() &&
            clean !in setOf("Any", "Any?", "Nothing", "Nothing?", "Unit", "_") &&
            !clean.contains("uninferred", ignoreCase = true)
    }

    val inferred = linkedMapOf<Int, String>()
    var inferredReturnType: String? = null
    val callSiteScanner =
        object : ScopedBlockAstVisitor() {
            override fun visitExprCall(e: Expr.Call) {
                val path = (unwrapParenOrGroupExpr(e.func) as? Expr.Path)?.takeIf { it.qself == null }?.path
                if (path?.singleSegment()?.cleanIdent() == localRawName) {
                    val args = e.args.toList()
                    for (idx in untypedIdxs) {
                        if (idx in inferred) continue
                        val argExpr = args.getOrNull(idx) ?: continue
                        val candidate =
                            inferExprRenderedType(argExpr, selfTypeName)
                                ?: sourceInitializerType(argExpr)?.let { renderType(it, selfTypeName) }
                        if (isConcreteParamType(candidate)) {
                            inferred[idx] = candidate!!.trim()
                        }
                    }
                } else {
                    val calleeRaw = path?.singleSegment()?.cleanIdent()
                    val args = e.args.toList()
                    val passedArgIdx =
                        if (calleeRaw != null) {
                            args.indexOfFirst { argExpr ->
                                singlePlainPathCleanIdent(unwrapTransparentCastExpr(argExpr)) == localRawName
                            }
                        } else {
                            -1
                        }
                    if (calleeRaw != null && passedArgIdx >= 0) {
                        val calleeSig =
                            getFnLookupIndex().entriesByKey[calleeRaw]?.singleOrNull()?.sig
                                ?: CrateFnAstRegistry.lookupTopFn(headerContext.crateFnAstRegistryKey, calleeRaw)?.sig
                        if (calleeSig != null) {
                            val closureExp = extractClosureExpectedParamAndReturnTypes(calleeSig, passedArgIdx, selfTypeName)
                            val expected = closureExp?.first.orEmpty()
                            for (idx in untypedIdxs) {
                                if (idx in inferred) continue
                                val cand = expected[idx]
                                if (isConcreteParamType(cand)) {
                                    inferred[idx] = cand!!.trim()
                                }
                            }
                            if (inferredReturnType == null) {
                                val rawRet = closureExp?.second?.trim()
                                val cfPair = rawRet?.asKotlinRenderedType()?.pairArgsOf("ControlFlow")
                                if (cfPair != null) {
                                    val calleeTps = calleeSig.generics.kotlinTypeParamNames().toSet()
                                    val enclRet = currentEnclosingReturnRenderedType?.trim()
                                    val cfBreak =
                                        if (cfPair.first in calleeTps && cfPair.first !in activeTypeParamNames) {
                                            enclRet?.takeIf { it.isNotEmpty() && it != "Unit" } ?: cfPair.first
                                        } else {
                                            cfPair.first
                                        }
                                    val cfCont =
                                        if (cfPair.second in calleeTps && cfPair.second !in activeTypeParamNames) {
                                            "Nothing"
                                        } else {
                                            cfPair.second
                                        }
                                    inferredReturnType = "ControlFlow<$cfBreak, $cfCont>"
                                }
                            }
                        }
                    }
                }
                super.visitExprCall(e)
            }
        }
    remainingStmts.forEach(callSiteScanner::visitStmt)

    if (inferred.size < untypedIdxSet.size) {
        val rawParamByIdx =
            untypedIdxs.mapNotNull { idx ->
                val raw = unwrapInferClosureParamIdent(inputs[idx])?.ident?.toString()?.removePrefix("r#")
                raw?.takeIf { it.isNotEmpty() && it != "_" }?.let { idx to it }
            }
        val idxByRaw = rawParamByIdx.associate { (idx, raw) -> raw to idx }
        if (idxByRaw.isNotEmpty()) {
            val bodyScanner =
                object : ScopedBlockAstVisitor(skipNestedClosures = true) {
                    override fun visitExprCall(e: Expr.Call) {
                        for ((argIdx, argExpr) in e.args.toList().withIndex()) {
                            val rawArg = singlePlainPathCleanIdent(unwrapTransparentCastExpr(argExpr)) ?: continue
                            val targetParamIdx = idxByRaw[rawArg] ?: continue
                            if (targetParamIdx in inferred) continue
                            val paramSyn = resolveCalleeExprParamSynType(e.func, argIdx, selfTypeName) ?: continue
                            val candidate = renderType(paramSyn, selfTypeName)
                            if (isConcreteParamType(candidate)) {
                                inferred[targetParamIdx] = candidate.trim()
                            }
                        }
                        super.visitExprCall(e)
                    }
                }
            bodyScanner.visitExpr(closure.body)
        }
    }
    return inferred to inferredReturnType
}

/** Whether both are lists: what a function says of the list it returns names its own `T`, which its caller does not have. */
private fun isSameCollection(type: String, other: String): Boolean =
    LISTS.any { type.startsWith(it) } && LISTS.any { other.startsWith(it) }

private val LISTS = listOf("List<", "MutableList<")

private val LIST_LITERAL = Regex("^(?:listOf|mutableListOf|List|MutableList)\\(")

internal fun KotlinJ2KEmitter.recordLocalInferredType(
    patText: String,
    typeAnnotation: String?,
    initExpr: Expr,
    rhs: String,
    selfTypeName: String?,
    inferredLocalNumKind: NumericKind? = null,
    pat: Pat? = null,
    preInferredInitType: String? = null,
    preBindTupleElemSynTypes: List<SynType?> = emptyList(),
) {
    if (patText.startsWith("(")) {
        fun isConcreteTupleElemType(ty: String?): Boolean =
            !ty.isNullOrEmpty() &&
                ty !in setOf("Any?", "Any", "*", "Nothing", "Nothing?") &&
                !ty.contains("uninferred", ignoreCase = true)
        val unwrappedPat = pat?.let(this::unwrapTransparentPat) as? Pat.Tuple ?: return
        val patElems = unwrappedPat.elems.toList()
        var unwrappedInit = unwrapParenOrGroupExpr(initExpr)
        while (true) {
            val block =
                when (unwrappedInit) {
                    is Expr.Unsafe -> unwrappedInit.block
                    is Expr.BlockExpr -> if (unwrappedInit.label == null) unwrappedInit.block else null
                    else -> null
                } ?: break
            val singleStmt = block.stmts.toList().singleOrNull() as? Stmt.ExprStmt ?: break
            if (singleStmt.semiToken != null) break
            unwrappedInit = unwrapParenOrGroupExpr(singleStmt.expr)
        }
        if (unwrappedInit is Expr.Tuple) {
            val initElems = unwrappedInit.elems.toList()
            for (idx in 0 until minOf(patElems.size, initElems.size)) {
                val pIdent = extractRawParamIdent(patElems[idx]) ?: continue
                val ktName = scopeBuilder.resolveLocalKotlinName(pIdent) ?: rustValueIdentToKotlin(pIdent)
                val elemExpr = initElems[idx]
                val elemTy = inferExprRenderedType(elemExpr, selfTypeName) ?: inferExprNumericKind(elemExpr, selfTypeName)?.let(this::numericKindToPureTypeName)
                if (isConcreteTupleElemType(elemTy)) currentTypedLocals = currentTypedLocals + (ktName to elemTy!!)
                (preBindTupleElemSynTypes.getOrNull(idx) ?: sourceInitializerType(elemExpr))?.let { synTy ->
                    currentSourceParameterTypes = currentSourceParameterTypes + (ktName to synTy)
                }
            }
        } else if (unwrappedInit is Expr.If) {
            val preElemTypes =
                preInferredInitType
                    ?.asKotlinRenderedType()
                    ?.takeIf { it.headPath == "Pair" || it.headPath == "Triple" }
                    ?.typeArgs
                    ?.takeIf { it.size == patElems.size }
            val branchTuples = collectIfBranchTuples(unwrappedInit)
            for (idx in patElems.indices) {
                val pIdent = extractRawParamIdent(patElems[idx]) ?: continue
                val ktName = scopeBuilder.resolveLocalKotlinName(pIdent) ?: rustValueIdentToKotlin(pIdent)
                var inferredSyn: SynType? = null
                var inferredKt: String? = preElemTypes?.getOrNull(idx)?.trim()?.takeIf(::isConcreteTupleElemType)
                for ((branchLocals, tup) in branchTuples) {
                    val elem = tup.elems.toList().getOrNull(idx) ?: continue
                    val prevSrc = currentSourceParameterTypes
                    val prevTyped = currentTypedLocals
                    try {
                        for ((lKt, lSyn) in branchLocals) {
                            currentSourceParameterTypes = currentSourceParameterTypes + (lKt to lSyn)
                        }
                        if (inferredSyn == null) {
                            val candSyn = sourceInitializerType(elem)
                            if (candSyn != null) inferredSyn = candSyn
                        }
                        if (inferredKt == null) {
                            val candKt = inferExprRenderedType(elem, selfTypeName)
                            if (isConcreteTupleElemType(candKt)) inferredKt = candKt
                        }
                    } finally {
                        currentSourceParameterTypes = prevSrc
                        currentTypedLocals = prevTyped
                    }
                    if (inferredSyn != null && inferredKt != null) break
                }
                if (inferredKt != null) currentTypedLocals = currentTypedLocals + (ktName to inferredKt)
                if (inferredSyn != null) {
                    currentSourceParameterTypes = currentSourceParameterTypes + (ktName to inferredSyn)
                    if (inferredKt == null) {
                        val renderedFromSyn = renderType(inferredSyn, selfTypeName).trim()
                        if (isConcreteTupleElemType(renderedFromSyn)) {
                            currentTypedLocals = currentTypedLocals + (ktName to renderedFromSyn)
                        }
                    }
                }
            }
        } else {
            val declaredTypes = ((pat as? Pat.TypeAscription)?.ty?.let(::unwrapSynType) as? SynType.Tuple)?.elems?.toList()
            val elemTypes =
                declaredTypes?.map { renderType(it, selfTypeName) }
                    ?: (preInferredInitType ?: inferExprRenderedType(initExpr, selfTypeName))
                        .asKotlinRenderedType()
                        ?.takeIf { it.headPath == "Pair" || it.headPath == "Triple" }
                        ?.typeArgs
            if (elemTypes != null) {
                for (idx in 0 until minOf(patElems.size, elemTypes.size)) {
                    val pIdent = extractRawParamIdent(patElems[idx]) ?: continue
                    val ktName = scopeBuilder.resolveLocalKotlinName(pIdent) ?: rustValueIdentToKotlin(pIdent)
                    val inferred = if (declaredTypes == null) expressionTypes?.elementOf(initExpr, idx)?.let { renderType(it, selfTypeName).trim() } else null
                    val elemTy = inferred?.takeIf { isSameCollection(it, elemTypes[idx].trim()) } ?: elemTypes[idx].trim()
                    if (isConcreteTupleElemType(elemTy)) {
                        currentTypedLocals = currentTypedLocals + (ktName to elemTy)
                        if (elemTy.all { it.isLetterOrDigit() || it == '_' }) {
                            currentSourceParameterTypes =
                                currentSourceParameterTypes + (
                                    ktName to
                                        SynType.Path(
                                            null,
                                            Path.from(
                                                io.github.kotlinmania.procmacro2.Ident
                                                    .new(elemTy, Span.callSite()),
                                            ),
                                        )
                                )
                        }
                    }
                }
            }
        }
        return
    }
    val unwrappedLocalPat = pat?.let(this::unwrapTransparentPat)
    val rawExplicitSynType = (pat as? Pat.TypeAscription)?.ty ?: (unwrappedLocalPat as? Pat.TypeAscription)?.ty
    val inferredInitSynType =
        if (rawExplicitSynType != null && !synTypeContainsInfer(rawExplicitSynType)) {
            rawExplicitSynType
        } else {
            sourceInitializerType(initExpr) ?: rawExplicitSynType?.takeUnless { it is SynType.Infer }
        }
    if ((rawExplicitSynType != null && unwrapSynType(rawExplicitSynType) is SynType.Reference) ||
        unwrapParenOrGroupExpr(initExpr) is Expr.Reference
    ) {
        currentRefTypedLocals = currentRefTypedLocals + patText
    } else if (inferredInitSynType != null && unwrapSynType(inferredInitSynType) is SynType.Reference) {
        currentRefTypedLocals = currentRefTypedLocals + patText
    }
    if (inferredInitSynType != null) {
        currentSourceParameterTypes = currentSourceParameterTypes + (patText to inferredInitSynType)
    }
    if (typeAnnotation != null) {
        currentTypedLocals = currentTypedLocals + (patText to typeAnnotation)
        return
    }
    if (inferredLocalNumKind != null) {
        currentTypedLocals = currentTypedLocals + (patText to numericKindToPureTypeName(inferredLocalNumKind))
        return
    }
    if ((unwrapParenOrGroupExpr(initExpr) as? Expr.Lit)?.lit is Lit.ByteStr) {
        // A byte-string literal is written for the type asked of it; the local has the type it was written as.
        val writtenAs =
            when {
                rhs.startsWith("SliceRef.staticBytes(") || rhs.startsWith("SliceRef.staticUBytes(") -> "SliceRef<UByte>"
                rhs.startsWith("RustArray.fromUtf8(") || rhs.startsWith("RustArray.of(PrimitiveLayouts.U8,") -> "RustArray<UByte>"
                rhs.endsWith(".encodeToByteArray().map { it.toUByte() }") -> "List<UByte>"
                rhs.endsWith(".asList()") -> "List<UByte>"
                rhs.endsWith(".toMutableList()") -> "MutableList<UByte>"
                rhs.endsWith(".encodeToByteArray().toUByteArray()") -> "UByteArray"
                rhs.startsWith("ubyteArrayOf(") -> "UByteArray"
                else -> null
            }
        if (writtenAs != null) {
            currentTypedLocals = currentTypedLocals + (patText to writtenAs)
            return
        }
    }
    val inferredRenderedTy =
        extractExplicitObjcMsgSendReturnType(rhs)
            ?: inferVecRhsRenderedType(rhs, initExpr, selfTypeName)
            ?: preInferredInitType
            ?: inferExprRenderedType(initExpr, selfTypeName)
    if (inferredRenderedTy != null) {
        val isMutListInit =
            rhs.startsWith("MutableList(") ||
                rhs.startsWith("mutableListOf(") ||
                (rhs.startsWith("run { val repeatElem") && "; MutableList(" in rhs)
        // `[1u8, 2]` is written as a list where a function takes the local as one.
        val arrayElement = if (inferredRenderedTy in PRIMITIVE_ARRAY_TYPES && LIST_LITERAL.containsMatchIn(rhs)) extractIndexedElementRenderedType(inferredRenderedTy, selfTypeName) else null
        val writtenTy = if (arrayElement == null) inferredRenderedTy else "List<$arrayElement>"
        val adjustedTy = if (isMutListInit && writtenTy.startsWith("List<")) "Mutable$writtenTy" else writtenTy
        val refinedTy = refineStarProjectedCallReturnTypeFromRhs(adjustedTy, rhs)
        currentTypedLocals = currentTypedLocals + (patText to refinedTy)
        return
    }
    val inferredKind = inferExprNumericKind(initExpr, selfTypeName)
    if (inferredKind != null) {
        currentTypedLocals = currentTypedLocals + (patText to numericKindToPureTypeName(inferredKind))
    } else if (rhs.endsWith(".encodeToByteArray()")) {
        currentTypedLocals = currentTypedLocals + (patText to "ByteArray")
    } else {
        val unwrappedInit = unwrapParenOrGroupExpr(initExpr)
        val unwrappedLit =
            ((unwrappedInit as? Expr.Unary)?.takeIf { it.op is UnOp.Neg }?.expr?.let(::unwrapParenOrGroupExpr) ?: unwrappedInit)
                as? Expr.Lit
        if (unwrappedLit?.lit?.let { it is Lit.Int || it is Lit.Float || it is Lit.Char } == true) {
            currentDefaultPrimitiveLitLocals = currentDefaultPrimitiveLitLocals + patText
        }
    }
}

private fun KotlinJ2KEmitter.inferVecRhsRenderedType(
    rhs: String,
    initExpr: Expr,
    selfTypeName: String?,
): String? {
    if ("Vec" in inspector.declaredTypeNames) return null
    val trimmed = rhs.trim()
    if (trimmed.startsWith("fromVecUByte(")) return "Vec<UByte, Global>"
    val explicitPrefix =
        listOf("Vec.new<", "Vec.withCapacity<", "Vec.fromElem<")
            .firstOrNull { trimmed.startsWith(it) }
    if (explicitPrefix != null) {
        var depth = 1
        var idx = explicitPrefix.length
        while (idx < trimmed.length && depth > 0) {
            when (trimmed[idx]) {
                '<' -> depth++
                '>' -> {
                    depth--
                    if (depth == 0) break
                }
            }
            idx++
        }
        if (depth == 0 && idx < trimmed.length) {
            val elemTy = trimmed.substring(explicitPrefix.length, idx).trim()
            if (elemTy.isNotEmpty() && elemTy !in setOf("*", "Any?", "Unit", "Nothing")) {
                return "Vec<$elemTy, Global>"
            }
        }
    }
    if (trimmed.startsWith("Vec.fromElem(") || trimmed.startsWith("Vec.from(listOf(")) {
        inferredVecElement(initExpr, selfTypeName)?.takeIf { it != "*" }?.let { return "Vec<$it, Global>" }
    }
    if (trimmed.startsWith("Vec.fromElem(")) {
        val mac = unwrapParenOrGroupExpr(initExpr) as? Expr.Macro
        if (mac != null && mac.mac.path.lastCleanIdent() == "vec") {
            val trees =
                mac.mac.tokens
                    .clone()
                    .toList()
            val semiIdx = trees.indexOfFirst { it is TokenTree.Punct && it.value.asChar() == ';' }
            if (semiIdx > 0) {
                val elemExpr = parse2(ExprParse::parse, TokenStream.fromTokenTrees(trees.subList(0, semiIdx))).getOrNull()
                val elemTy =
                    elemExpr?.let {
                        inferExprRenderedType(it, selfTypeName)
                            ?: inferExprNumericKind(it, selfTypeName)?.let(this::numericKindToPureTypeName)
                            ?: when ((unwrapParenOrGroupExpr(it) as? Expr.Lit)?.lit) {
                                is Lit.Int -> "Int"
                                is Lit.Float -> "Double"
                                is Lit.Bool -> "Boolean"
                                is Lit.Str -> "String"
                                is Lit.Char -> "Char"
                                else -> null
                            }
                    }
                if (!elemTy.isNullOrBlank()) return "Vec<$elemTy, Global>"
            }
        }
    }
    if (trimmed.startsWith("Vec.from(listOf(")) {
        val mac = unwrapParenOrGroupExpr(initExpr) as? Expr.Macro
        if (mac != null && mac.mac.path.lastCleanIdent() == "vec") {
            val firstArg = RustTokenCursor.splitMacroCommaArgsWithComparisonFallback(mac.mac.tokens).firstOrNull { it.isNotEmpty() }
            val elemExpr = firstArg?.let { parse2(ExprParse::parse, TokenStream.fromTokenTrees(it)).getOrNull() }
            val elemTy =
                elemExpr?.let {
                    inferExprRenderedType(it, selfTypeName)
                        ?: inferExprNumericKind(it, selfTypeName)?.let(this::numericKindToPureTypeName)
                        ?: when ((unwrapParenOrGroupExpr(it) as? Expr.Lit)?.lit) {
                            is Lit.Int -> "Int"
                            is Lit.Float -> "Double"
                            is Lit.Bool -> "Boolean"
                            is Lit.Str -> "String"
                            is Lit.Char -> "Char"
                            else -> null
                        }
                }
            if (!elemTy.isNullOrBlank()) return "Vec<$elemTy, Global>"
        }
    }
    return null
}

private fun extractDirectObjcMsgSendReturnType(exprText: String): String? {
    val trimmed = exprText.trim()
    val matchedPrefix =
        listOf("objcMsgSend<", "objcMsgSendSuper<", "objcClassMsgSend<", "objcInitMsgSend<")
            .firstOrNull { trimmed.startsWith(it) }
            ?: return null
    var depth = 1
    var idx = matchedPrefix.length
    while (idx < trimmed.length && depth > 0) {
        when (trimmed[idx]) {
            '<' -> depth++
            '>' -> {
                depth--
                if (depth == 0) break
            }
        }
        idx++
    }
    if (depth != 0 || idx >= trimmed.length) return null
    val retTy = trimmed.substring(matchedPrefix.length, idx).trim()
    return retTy.takeIf { it.isNotEmpty() && it !in setOf("*", "Any?", "Unit", "Nothing") }
}

private fun extractRunBlockTailExprText(blockText: String): String? {
    val trimmed = blockText.trim()
    val inner =
        when {
            trimmed.startsWith("run {") && trimmed.endsWith("}") ->
                trimmed.removePrefix("run {").dropLast(1).trim()
            trimmed.startsWith("{") && trimmed.endsWith("}") ->
                trimmed.removePrefix("{").dropLast(1).trim()
            else -> return null
        }
    if (inner.isEmpty()) return null
    var parenDepth = 0
    var braceDepth = 0
    var angleDepth = 0
    var lastSepIdx = -1
    var i = 0
    while (i < inner.length) {
        when (inner[i]) {
            '(' -> parenDepth++
            ')' -> if (parenDepth > 0) parenDepth--
            '{' -> braceDepth++
            '}' -> if (braceDepth > 0) braceDepth--
            '<' -> angleDepth++
            '>' -> if ((i == 0 || inner[i - 1] != '-') && angleDepth > 0) angleDepth--
            ';', '\n' -> if (parenDepth == 0 && braceDepth == 0 && angleDepth == 0) lastSepIdx = i
        }
        i++
    }
    return inner.substring(lastSepIdx + 1).trim().takeIf { it.isNotEmpty() }
}

private fun extractExplicitObjcMsgSendReturnType(rhs: String): String? {
    val trimmed = rhs.trim()
    extractDirectObjcMsgSendReturnType(trimmed)?.let { return it }
    extractRunBlockTailExprText(trimmed)?.let { tail ->
        extractExplicitObjcMsgSendReturnType(tail)?.let { return it }
    }
    if (trimmed.startsWith("if ") && trimmed.endsWith("}")) {
        val elseIdx = trimmed.lastIndexOf(" else {")
        if (elseIdx > 0) {
            val elseBody = trimmed.substring(elseIdx + " else {".length, trimmed.length - 1).trim()
            val thenOpenBrace = trimmed.indexOf('{')
            val thenBody =
                if (thenOpenBrace in 0 until elseIdx) {
                    trimmed
                        .substring(thenOpenBrace + 1, elseIdx)
                        .trim()
                        .removeSuffix("}")
                        .trim()
                } else {
                    ""
                }
            val thenTail = extractRunBlockTailExprText("run { $thenBody }") ?: thenBody
            val elseTail = extractRunBlockTailExprText("run { $elseBody }") ?: elseBody
            val thenRet = extractExplicitObjcMsgSendReturnType(thenTail)
            val elseRet = extractExplicitObjcMsgSendReturnType(elseTail)
            if (thenRet != null && elseTail == "null") {
                return if (thenRet.endsWith("?")) thenRet else "$thenRet?"
            }
            if (elseRet != null && thenTail == "null") {
                return if (elseRet.endsWith("?")) elseRet else "$elseRet?"
            }
            return thenRet ?: elseRet
        }
    }
    return null
}

private fun KotlinJ2KEmitter.refineStarProjectedCallReturnTypeFromRhs(
    inferredRenderedTy: String,
    rhs: String,
): String {
    val trimmedTy = inferredRenderedTy.trim()
    val isNullable = trimmedTy.endsWith("?")
    val cleanTy = if (isNullable) trimmedTy.dropLast(1).trim() else trimmedTy
    val ltPos = cleanTy.indexOf('<')
    val tyHead: String
    val existingArgs: List<String>
    if (ltPos >= 0) {
        if (!cleanTy.endsWith(">")) return inferredRenderedTy
        tyHead = cleanTy.substring(0, ltPos).trim()
        existingArgs = KotlinTokenWalker.splitTopLevelCommaList(cleanTy.substring(ltPos + 1, cleanTy.length - 1)).map { it.trim() }
        if (existingArgs.none { it == "*" }) return inferredRenderedTy
    } else {
        tyHead = cleanTy
        existingArgs = emptyList()
    }
    val tySimpleHead = tyHead.substringAfterLast('.')
    if (tySimpleHead.isEmpty()) return inferredRenderedTy
    val trimmedRhs = rhs.trim()
    val parenPos = trimmedRhs.indexOf('(')
    if (parenPos <= 0) return inferredRenderedTy
    val calleeWithArgs = trimmedRhs.substring(0, parenPos).trim()
    if (!calleeWithArgs.endsWith(">")) return inferredRenderedTy
    var depth = 0
    var matchingAngleOpen = -1
    for (idx in calleeWithArgs.length - 1 downTo 0) {
        when (calleeWithArgs[idx]) {
            '>' -> depth++
            '<' -> {
                depth--
                if (depth == 0) {
                    matchingAngleOpen = idx
                    break
                }
            }
        }
    }
    if (matchingAngleOpen <= 0) return inferredRenderedTy
    val calleeBase = calleeWithArgs.substring(0, matchingAngleOpen).trim()
    val lastDot = calleeBase.lastIndexOf('.')
    if (lastDot <= 0) return inferredRenderedTy
    val ownerPart = calleeBase.substring(0, lastDot).trim()
    if (ownerPart.substringAfterLast('.') != tySimpleHead) return inferredRenderedTy
    val renderedCallArgs =
        KotlinTokenWalker
            .splitTopLevelCommaList(calleeWithArgs.substring(matchingAngleOpen + 1, calleeWithArgs.length - 1))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    if (renderedCallArgs.isEmpty()) return inferredRenderedTy
    val spec = resolveFnGenericLiftingSpec(calleeBase, selfTypeName = null)
    if (existingArgs.isEmpty() && (spec == null || spec.prependedOwnerTypeParams.isEmpty())) {
        return inferredRenderedTy
    }
    val offset = spec?.liftedAssocs?.size ?: 0
    val ownerArgCount =
        when {
            spec != null && spec.prependedOwnerTypeParams.isNotEmpty() -> spec.prependedOwnerTypeParams.size
            existingArgs.isNotEmpty() -> existingArgs.size
            else -> renderedCallArgs.size
        }
    if (offset + ownerArgCount > renderedCallArgs.size) return inferredRenderedTy
    val ownerArgs = renderedCallArgs.subList(offset, offset + ownerArgCount)
    val refinedArgs =
        if (existingArgs.isEmpty()) {
            ownerArgs
        } else {
            if (existingArgs.size != ownerArgs.size) return inferredRenderedTy
            existingArgs.zip(ownerArgs).map { (prevArg, callArg) -> if (prevArg == "*") callArg else prevArg }
        }
    val rebuilt = "$tyHead<${refinedArgs.joinToString(", ")}>"
    return if (isNullable) "$rebuilt?" else rebuilt
}

internal fun patBindsRawIdent(pat: Pat, rawIdent: String): Boolean =
    when (pat) {
        is Pat.Ident ->
            pat.ident.toString().removePrefix("r#") == rawIdent ||
                (pat.subpat?.let { patBindsRawIdent(it, rawIdent) } == true)
        is Pat.TypeAscription -> patBindsRawIdent(pat.pat, rawIdent)
        is Pat.Reference -> patBindsRawIdent(pat.pat, rawIdent)
        is Pat.PatParen -> patBindsRawIdent(pat.pat, rawIdent)
        is Pat.Guard -> patBindsRawIdent(pat.pat, rawIdent)
        is Pat.Tuple -> pat.elems.toList().any { patBindsRawIdent(it, rawIdent) }
        is Pat.TupleStruct -> pat.elems.toList().any { patBindsRawIdent(it, rawIdent) }
        is Pat.Struct -> pat.fields.toList().any { patBindsRawIdent(it.pat, rawIdent) }
        is Pat.Slice -> pat.elems.toList().any { patBindsRawIdent(it, rawIdent) }
        is Pat.Or -> pat.cases.toList().any { patBindsRawIdent(it, rawIdent) }
        else -> false
    }

private class UntypedLocalNumericKindInferrer(
    private val emitter: KotlinJ2KEmitter,
    private val rawLocalIdent: String,
    private val selfTypeName: String?,
    private val wantFloat: Boolean = false,
) : Visit() {
    var shadowedAtTopLevel: Boolean = false
    private var inferred: NumericKind? = null
    private var shadowed: Boolean = false
    private var blockDepth: Int = 0

    private fun matchesTargetKind(kind: NumericKind): Boolean =
        if (wantFloat) kind.isFloatNumericKind() else kind.isIntegerNumericKind()

    fun infer(remainingStmts: List<Stmt>): NumericKind? {
        for (stmt in remainingStmts) {
            if (inferred != null || shadowedAtTopLevel) break
            visitStmt(stmt)
        }
        return inferred
    }

    override fun visitItem(i: Item) {
        // Nested item declarations introduce an independent scope.
    }

    override fun visitBlock(b: Block) {
        val prevShadowed = shadowed
        blockDepth++
        try {
            for (stmt in b.stmts) {
                if (inferred != null || shadowed) break
                visitStmt(stmt)
            }
        } finally {
            blockDepth--
            shadowed = prevShadowed
        }
    }

    override fun visitLocal(l: Stmt.Local) {
        if (inferred != null || shadowed) return
        val localInit = l.init
        localInit?.expr?.let(::visitExpr)
        localInit?.diverge?.expr?.let(::visitExpr)
        if (patBindsRawIdent(l.pat, rawLocalIdent)) {
            shadowed = true
            if (blockDepth == 0) shadowedAtTopLevel = true
        }
    }

    override fun visitExprClosure(e: Expr.Closure) {
        visitClosureWithParameterTypes(e) { emptyMap() }
    }

    override fun visitExprMethodCall(e: Expr.MethodCall) {
        if (inferred != null || shadowed) return
        visitExpr(e.receiver)
        val method by lazy {
            emitter.inferExprRenderedType(e.receiver, selfTypeName)?.simpleKotlinTypeName()?.let { owner ->
                emitter.resolveMethodSignatureForOwner(owner, rustFunctionIdentToKotlin(e.method.cleanIdent()))
            }
        }
        for ((index, expr) in e.args.toList().withIndex()) {
            if (inferred != null) break
            val closure = emitter.unwrapParenOrGroupExpr(expr) as? Expr.Closure
            if (closure == null) {
                visitExpr(expr)
            } else {
                visitClosureWithParameterTypes(closure) {
                    method
                        ?.let { (owner, signature) ->
                            emitter.extractClosureExpectedParamAndReturnTypes(signature, index, owner)?.first
                        }.orEmpty()
                }
            }
        }
    }

    private fun visitClosureWithParameterTypes(e: Expr.Closure, expectedTypes: () -> Map<Int, String>) {
        if (inferred != null || shadowed) return
        val params = e.inputs.toList()
        if (params.any { patBindsRawIdent(it, rawLocalIdent) }) return
        val body = emitter.unwrapParenOrGroupExpr(e.body)
        val assignment =
            when (body) {
                is Expr.BlockExpr -> (body.block.stmts.singleOrNull() as? Stmt.ExprStmt)?.expr as? Expr.Assign
                is Expr.Assign -> body
                else -> null
            }
        if (assignment != null && emitter.singlePlainPathCleanIdent(assignment.left) == rawLocalIdent) {
            val names = params.mapNotNull(emitter::extractRawParamIdent)
            if (names.size == params.size && names.isNotEmpty()) {
                val expected = expectedTypes()
                val types =
                    params.mapIndexed { index, pat ->
                        (pat as? Pat.TypeAscription)?.ty?.let { emitter.renderType(it, selfTypeName) } ?: expected[index]
                    }
                if (types.any { it != null }) {
                    emitter.withSignatureInspectionDefScope {
                        // A separate comprehension frame keeps provisional names out of the containing block.
                        emitter.withComprehensionTypedScope {
                            names.forEachIndexed { index, name ->
                                val binding = emitter.scopeBuilder.bindLocal(name, rustValueIdentToKotlin(name), params[index].span())
                                types[index]?.let { emitter.currentTypedLocals += binding.kotlinName to it }
                            }
                            visitExpr(assignment)
                        }
                    }
                    return
                }
            }
        }
        super.visitExprClosure(e)
    }

    override fun visitExprAssign(e: Expr.Assign) {
        if (inferred != null || shadowed) return
        if (rawLocalIdent in emitter.extractAssignedRootIdents(e.left)) {
            emitter.inferExprNumericKind(e.right, selfTypeName)?.takeIf(::matchesTargetKind)?.let {
                inferred = it
                return
            }
        } else if (emitter.singlePlainPathCleanIdent(e.right) == rawLocalIdent) {
            emitter.inferExprNumericKind(e.left, selfTypeName)?.takeIf(::matchesTargetKind)?.let {
                inferred = it
                return
            }
        }
        super.visitExprAssign(e)
    }

    override fun visitExprBinary(e: Expr.Binary) {
        if (inferred != null || shadowed) return
        val op = e.op
        if (emitter.isCompoundAssignOp(op)) {
            if (op !is BinOp.ShlAssign && op !is BinOp.ShrAssign) {
                if (rawLocalIdent in emitter.extractAssignedRootIdents(e.left)) {
                    emitter.inferExprNumericKind(e.right, selfTypeName)?.takeIf(::matchesTargetKind)?.let {
                        inferred = it
                        return
                    }
                } else if (emitter.singlePlainPathCleanIdent(e.right) == rawLocalIdent) {
                    emitter.inferExprNumericKind(e.left, selfTypeName)?.takeIf(::matchesTargetKind)?.let {
                        inferred = it
                        return
                    }
                }
            }
        } else if (op !is BinOp.Shl && op !is BinOp.Shr && op !is BinOp.And && op !is BinOp.Or) {
            if (emitter.singlePlainPathCleanIdent(e.left) == rawLocalIdent) {
                emitter.inferExprNumericKind(e.right, selfTypeName)?.takeIf(::matchesTargetKind)?.let {
                    inferred = it
                    return
                }
            } else if (emitter.singlePlainPathCleanIdent(e.right) == rawLocalIdent) {
                emitter.inferExprNumericKind(e.left, selfTypeName)?.takeIf(::matchesTargetKind)?.let {
                    inferred = it
                    return
                }
            }
        }
        super.visitExprBinary(e)
    }

    override fun visitExprCall(e: Expr.Call) {
        if (inferred != null || shadowed) return
        for ((argIdx, argExpr) in e.args.toList().withIndex()) {
            if (emitter.singlePlainPathCleanIdent(argExpr) == rawLocalIdent) {
                val paramSynTy = emitter.resolveCalleeExprParamSynType(e.func, argIdx, selfTypeName)
                val paramKind =
                    paramSynTy
                        ?.let { emitter.renderType(it, selfTypeName) }
                        ?.let(emitter::resolveNumericKind)
                        ?.takeIf(::matchesTargetKind)
                if (paramKind != null) {
                    inferred = paramKind
                    return
                }
            }
        }
        val funcLast = (emitter.unwrapParenOrGroupExpr(e.func) as? Expr.Path)?.takeIf { it.qself == null }?.path?.lastCleanIdent()
        if (funcLast == "Ok" &&
            e.args.size == 1 &&
            emitter.currentClosureLabel == null &&
            emitter.singlePlainPathCleanIdent(e.args.first()!!) == rawLocalIdent
        ) {
            val cleanEncl = emitter.currentEnclosingReturnRenderedType?.removeSuffix("?")?.trim()
            val okPayload =
                cleanEncl?.let { ret ->
                    rustResultOkPayloadType(ret)
                        ?: ret
                            .asKotlinRenderedType()
                            ?.takeIf { parsed ->
                                parsed.typeArgs.size == 1 &&
                                    (
                                        parsed.simpleName == "Result" ||
                                            emitter.inspector.typeAliasTargets[parsed.simpleName]?.let { target ->
                                                emitter.renderType(target, selfTypeName).headKotlinTypePath().simpleKotlinTypeName() == "Result"
                                            } == true
                                    )
                            }?.typeArgs
                            ?.first()
                            ?.trim()
                }
            okPayload?.let(emitter::resolveNumericKind)?.takeIf(::matchesTargetKind)?.let {
                inferred = it
                return
            }
        }
        super.visitExprCall(e)
    }

    override fun visitExprReturn(e: Expr.Return) {
        if (inferred != null || shadowed) return
        val retExpr = e.expr
        if (retExpr != null && emitter.currentClosureLabel == null) {
            if (emitter.singlePlainPathCleanIdent(retExpr) == rawLocalIdent) {
                emitter.currentEnclosingReturnRenderedType
                    ?.let(emitter::resolveNumericKind)
                    ?.takeIf(::matchesTargetKind)
                    ?.let {
                        inferred = it
                        return
                    }
            } else {
                val unwrappedRet = emitter.unwrapParenOrGroupExpr(retExpr)
                if (unwrappedRet is Expr.Tuple) {
                    val slotIdx =
                        unwrappedRet.elems.toList().indexOfFirst { elem ->
                            emitter.singlePlainPathCleanIdent(elem) == rawLocalIdent
                        }
                    if (slotIdx >= 0) {
                        val retParsed =
                            emitter.currentEnclosingReturnRenderedType
                                ?.removeSuffix("?")
                                ?.trim()
                                ?.asKotlinRenderedType()
                        if (retParsed != null && retParsed.simpleName in setOf("Pair", "Triple")) {
                            retParsed.typeArgs
                                .getOrNull(slotIdx)
                                ?.trim()
                                ?.let(emitter::resolveNumericKind)
                                ?.takeIf(::matchesTargetKind)
                                ?.let {
                                    inferred = it
                                    return
                                }
                        }
                    }
                }
            }
        }
        super.visitExprReturn(e)
    }
}

private fun isUnsuffixedIntOrIntIfExpr(expr: Expr): Boolean {
    val core = unwrapExprParens(expr)
    return when (core) {
        is Expr.Lit -> (core.lit as? Lit.Int)?.value?.suffix()?.isEmpty() == true
        is Expr.Unary ->
            (core.op is UnOp.Neg || core.op is UnOp.NotOp) &&
                ((unwrapExprParens(core.expr) as? Expr.Lit)?.lit as? Lit.Int)?.value?.suffix()?.isEmpty() == true
        is Expr.If -> {
            val thenTail = (core.thenBranch.stmts.lastOrNull() as? Stmt.ExprStmt)?.takeIf { it.semiToken == null }?.expr ?: return false
            val elseExpr = core.elseBranch?.expr ?: return false
            val elseTail =
                when (val u = unwrapExprParens(elseExpr)) {
                    is Expr.BlockExpr -> (u.block.stmts.lastOrNull() as? Stmt.ExprStmt)?.takeIf { it.semiToken == null }?.expr ?: return false
                    else -> u
                }
            isUnsuffixedIntOrIntIfExpr(thenTail) && isUnsuffixedIntOrIntIfExpr(elseTail)
        }
        else -> false
    }
}

/** The kind of `1 << bit`, whose type nothing beside it tells: the first operand is a literal without a suffix. */
private fun KotlinJ2KEmitter.inferredKindOfLiteralOperation(
    init: Expr,
    selfTypeName: String?,
): NumericKind? {
    var first = unwrapExprParens(init) as? Expr.Binary ?: return null
    while (true) first = unwrapExprParens(first.left) as? Expr.Binary ?: break
    if (!isUnsuffixedIntOrIntIfExpr(first.left)) return null
    return inferredRenderedType(init, selfTypeName)?.let(::resolveNumericKind)
}

internal fun KotlinJ2KEmitter.inferUntypedLocalNumericKindFromRemainingStmts(
    pat: Pat,
    initExpr: Expr,
    remainingStmts: List<Stmt>,
    selfTypeName: String?,
): NumericKind? {
    if (remainingStmts.isEmpty()) return null
    val unwrappedPat = unwrapTransparentPat(pat) as? Pat.Ident ?: return null
    val coreInit = unwrapParenOrGroupExpr(initExpr)
    val litExpr =
        when {
            coreInit is Expr.Lit -> coreInit
            coreInit is Expr.Unary && (coreInit.op is UnOp.Neg || coreInit.op is UnOp.NotOp) ->
                unwrapParenOrGroupExpr(coreInit.expr) as? Expr.Lit
            else -> null
        }
    val isUnsuffixedInt = isUnsuffixedIntOrIntIfExpr(coreInit)
    val isUnsuffixedFloat = (litExpr?.lit as? Lit.Float)?.value?.suffix()?.isEmpty() == true
    if (!isUnsuffixedInt && !isUnsuffixedFloat) return null
    val rawLocalIdent = unwrappedPat.ident.toString().removePrefix("r#")
    val visitor = UntypedLocalNumericKindInferrer(this, rawLocalIdent, selfTypeName, wantFloat = isUnsuffixedFloat)
    visitor.infer(remainingStmts)?.let { return it }
    val lastStmt = remainingStmts.lastOrNull() as? Stmt.ExprStmt
    if (!visitor.shadowedAtTopLevel &&
        lastStmt != null &&
        lastStmt.semiToken == null &&
        singlePlainPathCleanIdent(lastStmt.expr) == rawLocalIdent
    ) {
        return currentEnclosingReturnRenderedType?.let(this::resolveNumericKind)?.takeIf {
            if (isUnsuffixedFloat) it.isFloatNumericKind() else it.isIntegerNumericKind()
        }
    }
    return null
}

private inline fun <R> KotlinJ2KEmitter.withLocalInitRenderScope(
    expectedTarget: String?,
    block: () -> R,
): R {
    val prevParseTarget = currentExpectedParseTargetType
    val prevInLocalInit = inLocalInitializerPosition
    currentExpectedParseTargetType = expectedTarget
    inLocalInitializerPosition = true
    return try {
        block()
    } finally {
        currentExpectedParseTargetType = prevParseTarget
        inLocalInitializerPosition = prevInLocalInit
    }
}

private fun KotlinJ2KEmitter.inferUninitializedLocalTypeFromRemainingStmts(
    rawIdent: String,
    remainingStmts: List<Stmt>,
    selfTypeName: String?,
): String? {
    var inferred: String? = null
    val visitor =
        object : Visit() {
            override fun visitExpr(e: Expr) {
                if (inferred != null) return
                if (e is Expr.Assign) {
                    val lhs = unwrapParenOrGroupExpr(e.left) as? Expr.Path
                    if (lhs != null && lhs.qself == null && lhs.path.isIdent(rawIdent)) {
                        inferred =
                            inferExprRenderedType(e.right, selfTypeName)
                                ?.takeIf { it.isNotEmpty() && it != "Any" && it != "Any?" }
                                ?: inferExprNumericKind(e.right, selfTypeName)?.let { kind ->
                                    when (kind) {
                                        NumericKind.I8 -> "Byte"
                                        NumericKind.I16 -> "Short"
                                        NumericKind.I32 -> "Int"
                                        NumericKind.I64 -> "Long"
                                        NumericKind.I128 -> "Int128"
                                        NumericKind.U8 -> "UByte"
                                        NumericKind.U16 -> "UShort"
                                        NumericKind.U32 -> "UInt"
                                        NumericKind.U64 -> "ULong"
                                        NumericKind.U128 -> "UInt128"
                                        NumericKind.ISIZE -> "Isize"
                                        NumericKind.USIZE -> "Usize"
                                        NumericKind.F16, NumericKind.F32 -> "Float"
                                        NumericKind.F64, NumericKind.F128 -> "Double"
                                        else -> numericKindToPureTypeName(kind)
                                    }
                                }
                        if (inferred != null) return
                    }
                }
                if (e is Expr.Binary && (e.op is BinOp.BitOrAssign || e.op is BinOp.BitAndAssign || e.op is BinOp.BitXorAssign)) {
                    val rhs = unwrapParenOrGroupExpr(e.right) as? Expr.Path
                    if (rhs != null && rhs.qself == null && rhs.path.isIdent(rawIdent)) {
                        val lhsTy = inferExprRenderedType(e.left, selfTypeName)?.removeSuffix("?")?.trim()
                        if (lhsTy == "Boolean" || lhsTy?.let(this@inferUninitializedLocalTypeFromRemainingStmts::resolveNumericKind) != null) {
                            inferred = lhsTy
                            return
                        }
                    }
                }
                super.visitExpr(e)
            }
        }
    for (stmt in remainingStmts) {
        if (inferred != null) break
        visitor.visitStmt(stmt)
    }
    return inferred
}

internal fun KotlinJ2KEmitter.renderStmtLocal(
    local: Stmt.Local,
    indent: String,
    selfTypeName: String?,
    remainingStmts: List<Stmt> = emptyList(),
): String {
    val pat = local.pat
    val keyword = if (isMutablePattern(pat)) "var" else "val"
    val init = local.init
    if (init == null) {
        val unwrappedUninitPat = unwrapTransparentPat(pat)
        val explicitTupleTypes: List<SynType>? =
            ((unwrappedUninitPat as? Pat.TypeAscription)?.ty?.let(::unwrapSynType) as? SynType.Tuple)
                ?.elems
                ?.toList()
        val tuplePat: Pat.Tuple? =
            when (unwrappedUninitPat) {
                is Pat.Tuple -> unwrappedUninitPat
                is Pat.TypeAscription -> unwrapTransparentPat(unwrappedUninitPat.pat) as? Pat.Tuple
                else -> null
            }
        if (tuplePat != null) {
            val tupleDecls =
                tuplePat.elems.toList().mapIndexedNotNull { idx, elemPat ->
                    val leaf = unwrapTransparentPat(elemPat) as? Pat.Ident ?: return@mapIndexedNotNull null
                    val rawIdent = leaf.ident.toString().removePrefix("r#")
                    if (rawIdent == "_") return@mapIndexedNotNull null
                    val elemKeyword = if (leaf.mutability != null) "var" else "val"
                    val ktName =
                        scopeBuilder
                            .bindLocal(
                                rawIdent,
                                rustValueIdentToKotlin(leaf.ident.toString()),
                                leaf.ident.span(),
                            ).kotlinName
                    val explicitElemTy = explicitTupleTypes?.getOrNull(idx)?.let { renderType(it, selfTypeName) }
                    val inferredElemTy =
                        explicitElemTy
                            ?: inferUninitializedLocalTypeFromRemainingStmts(rawIdent, remainingStmts, selfTypeName)
                            ?: "Any?"
                    currentTypedLocals = currentTypedLocals + (ktName to inferredElemTy)
                    if (inferredElemTy.endsWith("?")) currentNullableLocals = currentNullableLocals + ktName
                    "$indent$elemKeyword $ktName: $inferredElemTy"
                }
            if (tupleDecls.isNotEmpty()) {
                return tupleDecls.joinToString("\n")
            }
        }
        val (patText, explicitTypeAnnotation) = renderLocalPattern(pat, selfTypeName, includeCtorInTupleStruct = false, bindToScope = true, allowUpperCaseIdentBinding = true)
        val rawSingleIdent = if (!patText.startsWith("(")) extractRawParamIdent(pat) else null
        val typeAnnotation =
            explicitTypeAnnotation
                ?: rawSingleIdent?.let { inferUninitializedLocalTypeFromRemainingStmts(it, remainingStmts, selfTypeName) }
        if (typeAnnotation != null && !patText.startsWith("(")) {
            currentTypedLocals = currentTypedLocals + (patText to typeAnnotation)
            if (typeAnnotation.endsWith("?")) currentNullableLocals = currentNullableLocals + patText
        }
        val canUseLateinit =
            !patText.startsWith("(") &&
                typeAnnotation != null &&
                !typeAnnotation.endsWith("?") &&
                typeAnnotation !in setOf("Boolean", "Byte", "Short", "Int", "Long", "UByte", "UShort", "UInt", "ULong", "Float", "Double", "Char") &&
                typeAnnotation !in activeTypeParamNames &&
                typeAnnotation != "Any" &&
                typeAnnotation != "Unit" &&
                remainingStmts.any { stmt ->
                    val expr = (stmt as? Stmt.ExprStmt)?.expr?.let(::unwrapParenOrGroupExpr)
                    expr is Expr.Loop || expr is Expr.While || expr is Expr.ForLoop
                }
        val typeSuffix =
            when {
                patText.startsWith("(") -> ""
                typeAnnotation != null -> ": $typeAnnotation"
                else -> ": Any?"
            }
        val declKeyword = if (canUseLateinit) "lateinit var" else keyword
        return "$indent$declKeyword $patText$typeSuffix"
    }
    val diverge = init.diverge
    val initExpr = init.expr
    val localTarget = currentExpectedParseTargetType
    LocalBindingLowering.tryLowerSpecialStorage(this, local, indent, selfTypeName, remainingStmts)?.let { return it }
    val writtenArrayType = writtenListArrayType(pat, initExpr, selfTypeName)
    val explicitLocalAnnotation = extractLocalTypeAnnotation(pat, selfTypeName)?.let { writtenArrayType ?: it }
    val unwrappedInitExpr = unwrapParenOrGroupExpr(initExpr)
    val unwrappedArrayInit =
        when (unwrappedInitExpr) {
            is Expr.Array, is Expr.Repeat -> unwrappedInitExpr
            is Expr.Reference -> unwrapParenOrGroupExpr(unwrappedInitExpr.expr).takeIf { it is Expr.Array || it is Expr.Repeat }
            else -> null
        }
    val hasWildcardSliceAnnotation =
        explicitLocalAnnotation == null ||
            explicitLocalAnnotation in setOf("List<*>", "MutableList<*>", "List<Any?>", "MutableList<Any?>")
    val inferredArrayTarget =
        if (explicitLocalAnnotation == null &&
            unwrappedArrayInit != null &&
            (unwrappedInitExpr === unwrappedArrayInit || (unwrappedInitExpr as? Expr.Reference)?.mutability != null)
        ) {
            val allowPartialRangeSlice =
                unwrappedArrayInit is Expr.Repeat && inferExplicitArrayElementRenderedType(unwrappedArrayInit.expr, selfTypeName) == null
            inferUntypedArrayLocalTargetTypeFromRemainingStmts(
                pat,
                remainingStmts,
                selfTypeName,
                allowPartialRangeSlice = allowPartialRangeSlice,
            )
                ?: inferUntypedNullLocalFromStructFieldInit(pat, remainingStmts, selfTypeName)
                ?: inferBorrowedBufUninitArrayTarget(pat, remainingStmts, selfTypeName)
        } else if (hasWildcardSliceAnnotation && unwrappedArrayInit != null) {
            inferBorrowedBufUninitArrayTarget(pat, remainingStmts, selfTypeName)
        } else {
            null
        }
    val inferredTaggedOptionTarget =
        if (explicitLocalAnnotation == null && diverge == null) {
            inferUntypedTaggedOptionLocalTargetFromRemainingStmts(pat, unwrappedInitExpr, remainingStmts, selfTypeName)
        } else {
            null
        }
    val inferredAsRefTarget =
        if (explicitLocalAnnotation == null && diverge == null) {
            inferUntypedAsRefLocalTargetFromRemainingStmts(pat, unwrappedInitExpr, remainingStmts, selfTypeName)
        } else {
            null
        }
    val declaredLocalType = (pat as? Pat.TypeAscription)?.ty?.takeUnless { it is SynType.Infer }
    if (declaredLocalType != null) {
        recordSliceConversion(initExpr, declaredLocalType, selfTypeName)
    } else {
        val rawLocal = (unwrapTransparentPat(pat) as? Pat.Ident)?.ident?.cleanIdent()
        recordSliceConversionFromUse(initExpr, rawLocal, remainingStmts, selfTypeName)
    }
    val inferredTryIntoTarget =
        if (explicitLocalAnnotation == null) {
            inferTryIntoScalarTargetFromRemainingStmts(pat, unwrappedInitExpr, remainingStmts, selfTypeName)
        } else {
            null
        }
    val localNumKind =
        explicitLocalAnnotation?.removeSuffix("?")?.let(this::resolveNumericKind)
            ?: inferUntypedLocalNumericKindFromRemainingStmts(pat, initExpr, remainingStmts, selfTypeName)
            ?: inferredKindOfLiteralOperation(initExpr, selfTypeName)
    val inferredMatchAssignOptionTarget =
        if (explicitLocalAnnotation == null &&
            diverge == null &&
            inferredArrayTarget == null &&
            inferredTaggedOptionTarget == null &&
            inferredAsRefTarget == null &&
            inferredTryIntoTarget == null
        ) {
            inferUntypedOptionLocalTargetFromMatchAssign(pat, remainingStmts)
        } else {
            null
        }
    val expectedTarget =
        explicitLocalAnnotation?.takeUnless { hasWildcardSliceAnnotation && inferredArrayTarget != null }
            ?: inferredArrayTarget
            ?: inferredTaggedOptionTarget
            ?: inferredAsRefTarget
            ?: inferredTryIntoTarget
            ?: inferredMatchAssignOptionTarget
            ?: currentExpectedParseTargetType

    if (diverge == null && initExpr is Expr.BlockExpr) {
        val blockStmts = initExpr.block.stmts
        val singleExpr = (blockStmts.singleOrNull() as? Stmt.ExprStmt)?.expr
        val (recordedExpr, renderedBlockRhs, rawRhsForRecord) =
            withLocalInitRenderScope(expectedTarget) {
                if (singleExpr != null) {
                    val singleRhs =
                        renderTypedNumericInitializer(singleExpr, localNumKind, indent, selfTypeName).let { rendered ->
                            if (explicitLocalAnnotation != null) {
                                coerceExprViaDerefIfNeeded(singleExpr, rendered, explicitLocalAnnotation, selfTypeName)
                            } else {
                                rendered
                            }
                        }
                    Triple(singleExpr, singleRhs, singleRhs)
                } else {
                    val blockBody = renderBlock(initExpr.block, indent, selfTypeName)
                    Triple(initExpr, "run $blockBody", blockBody)
                }
            }
        if ((headerContext.isBatchCrateOutput || headerContext.testClassName != null) && isUnusedUnderscoreIdentLocalPat(pat, remainingStmts)) {
            return if ((singleExpr != null && isSideEffectFreeExpr(singleExpr)) || KotlinTokenWalker(renderedBlockRhs.trim()).isSingleSimpleIdentifierOrThis()) "" else "$indent$renderedBlockRhs"
        }
        val (patText, rawBlockTypeAnnotation) = renderLocalPattern(pat, selfTypeName, includeCtorInTupleStruct = false, bindToScope = true, allowUpperCaseIdentBinding = true)
        val typeAnnotation =
            rawBlockTypeAnnotation
                ?: if (renderedBlockRhs.trim() == "null" &&
                    !patText.startsWith("(") &&
                    expectedTarget != null &&
                    expectedTarget !in setOf("Unit", "Nothing?", "Nothing", "Any?", "Any")
                ) {
                    if (expectedTarget.endsWith("?")) expectedTarget else "$expectedTarget?"
                } else {
                    null
                }
        recordLocalInferredType(patText, typeAnnotation, recordedExpr, rawRhsForRecord, selfTypeName, pat = pat)
        recordLocalClosureParamSynTypes(patText, recordedExpr)
        val typeSuffix = if (typeAnnotation != null && !patText.startsWith("(")) ": $typeAnnotation" else ""
        return "$indent$keyword $patText$typeSuffix = $renderedBlockRhs"
    }

    val localClosureRawName = (unwrapTransparentPat(pat) as? Pat.Ident)?.ident?.toString()?.removePrefix("r#")
    val (inferredLocalClosureParamTys, inferredLocalClosureReturnTy) =
        if (localClosureRawName != null && unwrappedInitExpr is Expr.Closure) {
            inferLocalClosureParamTypes(localClosureRawName, unwrappedInitExpr, remainingStmts, selfTypeName)
        } else {
            emptyMap<Int, String>() to null
        }
    val unwrappedPat = unwrapTransparentPat(pat)
    val isWildOrUnusedUnderscore =
        unwrappedPat is Pat.Wild ||
            ((headerContext.isBatchCrateOutput || headerContext.testClassName != null) && isUnusedUnderscoreIdentLocalPat(pat, remainingStmts))
    val prevClosureInferredParamTys = currentClosureInferredParamTypes
    val prevClosureExpectedRetTy = currentClosureExpectedReturnType
    if (inferredLocalClosureParamTys.isNotEmpty()) {
        currentClosureInferredParamTypes = inferredLocalClosureParamTys
    }
    if (inferredLocalClosureReturnTy != null && currentClosureExpectedReturnType == null) {
        currentClosureExpectedReturnType = inferredLocalClosureReturnTy
    }
    val prevDirectStmtForWild = currentDirectStmtExpr
    if (isWildOrUnusedUnderscore && diverge == null && explicitLocalAnnotation == null) {
        currentDirectStmtExpr = initExpr
    }
    var rhs =
        try {
            withLocalInitRenderScope(expectedTarget) {
                renderTypedNumericInitializer(initExpr, localNumKind, indent, selfTypeName)
            }
        } finally {
            currentDirectStmtExpr = prevDirectStmtForWild
            currentClosureInferredParamTypes = prevClosureInferredParamTys
            currentClosureExpectedReturnType = prevClosureExpectedRetTy
        }
    if (explicitLocalAnnotation != null) {
        rhs = coerceExprViaDerefIfNeeded(initExpr, rhs, explicitLocalAnnotation, selfTypeName)
    }
    val passedAsMutRefInRemaining =
        localClosureRawName != null &&
            (unwrappedInitExpr is Expr.Array || unwrappedInitExpr is Expr.Repeat) &&
            explicitLocalAnnotation == null &&
            diverge == null &&
            (isMutablePattern(pat) || localPassedAsMutRefInStmts(localClosureRawName, remainingStmts))
    val expectsMutableList = keyword == "var" || passedAsMutRefInRemaining || inferredArrayTarget?.startsWith("MutableList<") == true
    if (expectsMutableList && explicitLocalAnnotation == null && diverge == null) {
        if (unwrappedInitExpr is Expr.Repeat && (rhs.startsWith("List(") || rhs.startsWith("List<"))) {
            rhs = "Mutable$rhs"
        } else if (unwrappedInitExpr is Expr.Repeat && rhs.startsWith("run { val repeatElem") && ("; List(" in rhs || "; List<" in rhs)) {
            rhs = rhs.replaceFirst("; List", "; MutableList")
        } else if (unwrappedInitExpr is Expr.Array && rhs.startsWith("listOf(")) {
            rhs = "mutableListOf(" + rhs.removePrefix("listOf(")
        }
    }
    if (writtenArrayType != null) rhs = asMutableListValue(unwrappedInitExpr, rhs)
    var forcedRangeStructType: String? = null
    if (localClosureRawName != null &&
        unwrappedInitExpr is Expr.Range &&
        unwrappedInitExpr.start != null &&
        unwrappedInitExpr.end != null &&
        unwrappedInitExpr.limits is RangeLimits.HalfOpen &&
        explicitLocalAnnotation == null &&
        diverge == null &&
        localUsesRangeStructApi(localClosureRawName, remainingStmts)
    ) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val rangeCtor = bindOrQualifyResolvedCrossSymbol("$coreNs.ops.range.Range")
        val startExpr = renderExpr(unwrappedInitExpr.start!!, indent, selfTypeName)
        val endExpr = renderExpr(unwrappedInitExpr.end!!, indent, selfTypeName)
        rhs = "$rangeCtor(start = $startExpr, end = $endExpr)"
        val boundTy =
            inferExprRenderedType(unwrappedInitExpr.start!!, selfTypeName)?.removeSuffix("?")?.trim()
                ?: inferExprNumericKind(unwrappedInitExpr.start!!, selfTypeName)?.let(::numericKindToPureTypeName)
                ?: "Int"
        forcedRangeStructType = "$rangeCtor<$boundTy>"
    }
    if (isWildOrUnusedUnderscore && diverge == null && explicitLocalAnnotation != null &&
        explicitLocalAnnotation !in setOf("Unit", "Any", "Any?", "*") &&
        '*' !in explicitLocalAnnotation
    ) {
        return "${indent}run<$explicitLocalAnnotation> { $rhs }"
    }
    if (isWildOrUnusedUnderscore && diverge == null) {
        return renderDiscardedLocalInitStmt(initExpr, rhs, indent)
    }
    if (unwrappedPat is Pat.Wild) {
        return renderDiscardedLocalInitStmt(initExpr, rhs, indent)
    }
    if (unwrappedPat is Pat.Struct && diverge == null) {
        return renderStructDestructuringLocal(unwrappedPat, rhs, local.nonDrainingSpan(), indent, selfTypeName)
    }
    if (unwrappedPat is Pat.TupleStruct && diverge == null) {
        renderTupleStructDestructuringLocal(unwrappedPat, initExpr, rhs, local.nonDrainingSpan(), indent, selfTypeName)?.let { return it }
    }
    if (unwrappedPat is Pat.Tuple && diverge == null) {
        val elems = unwrappedPat.elems.toList()
        if (elems.size > 3) {
            val tupleSynTy =
                (pat as? Pat.TypeAscription)?.ty
                    ?: singlePlainPathCleanIdent(unwrappedInitExpr)?.let { rawId ->
                        if (rawId == "self") currentStandaloneImplSelfSynType else currentSourceParameterTypes[rawId]
                    }
                    ?: (unwrappedInitExpr as? Expr.MethodCall)?.let { mc ->
                        val rawM = mc.method.cleanIdent()
                        val recvRendered = inferExprRenderedType(mc.receiver, selfTypeName)?.removeSuffix("?")?.trim()
                        val recvHead = recvRendered?.headKotlinTypePath()?.simpleKotlinTypeName()
                        val crateMethod =
                            recvHead?.let { owner ->
                                CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, owner, rawM)
                            }
                        val outTuple =
                            (crateMethod?.first?.output as? ReturnType.TypeReturn)?.ty?.let(::unwrapSynType) as? SynType.Tuple
                        outTuple
                    }
                    ?: (unwrappedInitExpr as? Expr.Call)?.let { resolveCalleeExprReturnSynType(it.func, selfTypeName) }
            val elemSynTys = resolveTupleElementSynTypes(tupleSynTy) ?: resolveTupleElementSynTypes(expressionTypes?.typeOf(initExpr))
            val rhsTrimmed = rhs.trim()
            val isSimpleRhs = KotlinTokenWalker(rhsTrimmed).isSingleSimpleIdentifierOrThis()
            val lines = mutableListOf<String>()
            val receiverVar =
                bindDestructuringReceiverIfNeeded(rhsTrimmed, isSimpleRhs, "_tuple", "tupleVal", local.nonDrainingSpan(), indent, lines)
            appendLargeTupleIndexedBindings(elems, receiverVar, elemSynTys, indent, selfTypeName, block = null, out = lines)
            return lines.joinToString("\n")
        }
    }
    if (unwrappedPat is Pat.Slice && diverge == null) {
        val elems = unwrappedPat.elems.toList()
        if ((elems.size == 1 || elems.size > 3) &&
            elems.any { unwrapTransparentPat(it) !is Pat.Rest } &&
            elems.all { elem ->
                when (val u = unwrapTransparentPat(elem)) {
                    is Pat.Rest, is Pat.Wild -> true
                    is Pat.Ident -> u.subpat == null
                    else -> false
                }
            }
        ) {
            val rhsTrimmed = rhs.trim()
            val isSimpleRhs = KotlinTokenWalker(rhsTrimmed).isSingleSimpleIdentifierOrThis()
            val lines = mutableListOf<String>()
            val receiverVar = bindDestructuringReceiverIfNeeded(rhsTrimmed, isSimpleRhs, "_slice", "sliceVal", local.nonDrainingSpan(), indent, lines)
            val elemTy = inferExprRenderedType(initExpr, selfTypeName)?.let { extractIndexedElementRenderedType(it, selfTypeName) }
            var seenRest = false
            for ((i, elem) in elems.withIndex()) {
                when (val u = unwrapTransparentPat(elem)) {
                    is Pat.Rest -> seenRest = true
                    is Pat.Wild -> Unit
                    is Pat.Ident -> {
                        val rawIdent = u.ident.toString().removePrefix("r#")
                        if (rawIdent != "_") {
                            val isMut = u.mutability != null
                            val kw = if (isMut) "var" else "val"
                            val ktVar = bindScopedValueIdent(rawIdent, u.ident.span(), isMut)
                            val idxExpr = if (!seenRest) "$i" else "$receiverVar.size - ${elems.size - i}"
                            lines += "$indent$kw $ktVar = $receiverVar[$idxExpr]"
                            if (elemTy != null) {
                                currentTypedLocals = currentTypedLocals + (ktVar to elemTy)
                                currentNullableLocals =
                                    if (elemTy.endsWith("?")) {
                                        currentNullableLocals + ktVar
                                    } else {
                                        currentNullableLocals - ktVar
                                    }
                            }
                        }
                    }
                    else -> Unit
                }
            }
            return if (lines.isEmpty()) renderDiscardedLocalInitStmt(initExpr, rhs, indent) else lines.joinToString("\n")
        }
    }
    val divergeBody =
        diverge?.expr?.let { divergeExpr ->
            if (divergeExpr is Expr.BlockExpr) {
                val stmts = divergeExpr.block.stmts
                if (stmts.size == 1) {
                    renderStmt(stmts[0], "", selfTypeName, isTailReturn = false).trim()
                } else {
                    "run " + renderBlock(divergeExpr.block, indent, selfTypeName)
                }
            } else {
                renderExpr(divergeExpr, indent, selfTypeName)
            }
        }
    if (diverge == null) rhs = copyBoundValue(initExpr, rhs, isMutablePattern(pat), remainingStmts, selfTypeName)
    val arrayPointee = arrayBehindPointer(initExpr, indent, selfTypeName) ?: arrayBehindPointerLocal(initExpr)
    val enclosesRawPointerReturn = enclosingFunctionReturnsRawPointer(selfTypeName)
    if (diverge == null && !enclosesRawPointerReturn && arrayPointee != null && !arrayPointee.isNativeSlice && rhs.endsWith(".asMutPtr()")) {
        if (arrayPointee.needsStackFrameAlloc && arrayPointee.layout != null) {
            currentBlockUsesStackFrame = true
            recordMemberResolvedCoreExt("asMutPtr")
            rhs = "$currentBlockStackFrameVar.allocSlice(${arrayPointee.layout}, ${arrayPointee.text}.size) { ${arrayPointee.text}[it] }.asMutPtr()"
        } else if ((unwrapMutPointerCasts(initExpr) as? Expr.MethodCall)?.let { it.method.cleanIdent() == "as_mut_ptr" && it.args.isEmpty() } == true) {
            currentBlockUsesStackFrame = true
            rhs = "$currentBlockStackFrameVar.allocMutPtr(${arrayPointee.text})"
        }
    } else if (diverge == null && arrayPointee != null && !arrayPointee.isNativeSlice && arrayPointee.needsStackFrameAlloc && arrayPointee.layout != null && rhs.endsWith(".asMutPtr()")) {
        currentBlockUsesStackFrame = true
        recordMemberResolvedCoreExt("asMutPtr")
        rhs = "$currentBlockStackFrameVar.allocSlice(${arrayPointee.layout}, ${arrayPointee.text}.size) { ${arrayPointee.text}[it] }.asMutPtr()"
    } else if (diverge == null && !enclosesRawPointerReturn && (rhs.endsWith(".asPtr()") || extractStackAllocatableAsPtrReceiver(initExpr, selfTypeName) != null)) {
        val constRecv = extractStackAllocatableAsPtrReceiver(initExpr, selfTypeName)
        if (constRecv != null) {
            currentBlockUsesStackFrame = true
            val renderedConstRecv = renderExpr(constRecv, indent, selfTypeName)
            rhs = "$currentBlockStackFrameVar.allocPtr($renderedConstRecv)"
        }
    }
    val arrayPart = if (diverge == null) mutableArrayPart(initExpr, indent, selfTypeName) else null
    if (arrayPart != null) rhs = arrayPart.value
    val preBindInitType = arrayPart?.type ?: forcedRangeStructType ?: if (diverge == null) (inferExprRenderedType(initExpr, selfTypeName) ?: inferredArrayTarget) else null
    val preBindTupleElemSynTypes =
        if (diverge == null && unwrapTransparentPat(pat) is Pat.Tuple) {
            (unwrapParenOrGroupExpr(initExpr) as? Expr.Tuple)
                ?.elems
                ?.toList()
                ?.map { sourceInitializerType(it) }
                .orEmpty()
        } else {
            emptyList()
        }
    val (patText, rawTypeAnnotation) = renderLocalPattern(pat, selfTypeName, includeCtorInTupleStruct = false, bindToScope = true, allowUpperCaseIdentBinding = true)
    recordArrayPointerLocal(patText, arrayPointee)
    var typeAnnotation = rawTypeAnnotation?.let { writtenArrayType ?: it } ?: inferredTaggedOptionTarget ?: genericFactoryTarget(initExpr, localTarget)
    var widenedResultLocal = false
    if (typeAnnotation == null &&
        localNumKind != null &&
        !patText.startsWith("(") &&
        unwrappedInitExpr is Expr.If
    ) {
        typeAnnotation = numericKindToPureTypeName(localNumKind)
    }
    var inferredMapInitType: String? = null
    if (typeAnnotation == null) {
        if (rhs == "mutableMapOf()") {
            val args = inferEmptyMapLocalTypeArguments(pat, remainingStmts, selfTypeName)
            if (args != null) typeAnnotation = "MutableMap<${args.joinToString(", ")}>"
        } else if (rhs.endsWith(".new()")) {
            val owner = rhs.removeSuffix(".new()").substringAfterLast('.')
            val ownerType = scopeBuilder.resolveModuleBinding(owner)?.importedPath?.substringAfterLast('.') ?: owner
            val mapType = preBindInitType?.asKotlinRenderedType()
            val args =
                if (ownerType == "BTreeMap" && mapType?.simpleName == "BTreeMap") {
                    inferEmptyMapLocalTypeArguments(pat, remainingStmts, selfTypeName)
                        ?: currentEnclosingReturnRenderedType
                            ?.let { ret -> if (ret.startsWith("Result<") && ret.endsWith(">")) rustResultOkPayloadType(ret) ?: ret else ret }
                            ?.asKotlinRenderedType()
                            ?.takeIf { it.simpleName == "BTreeMap" && it.typeArgs.size >= 2 }
                            ?.typeArgs
                            ?.take(2)
                            ?.map(String::trim)
                } else {
                    null
                }
            if (mapType != null && args != null) {
                rhs = "${rhs.removeSuffix("()")}<${args.joinToString(", ")}>()"
                // The factory supplies the default allocator on BTreeMap versions that expose it.
                val mapArgs = args + mapType.typeArgs.drop(args.size)
                inferredMapInitType = "${mapType.headPath}<${mapArgs.joinToString(", ")}>"
            }
        }
    } else if (rhs == "BTreeMap.new()") {
        val parsedAnn = typeAnnotation.asKotlinRenderedType()
        if (parsedAnn != null && parsedAnn.simpleName == "BTreeMap" && parsedAnn.typeArgs.size >= 2) {
            rhs = "BTreeMap.new<${parsedAnn.typeArgs[0].trim()}, ${parsedAnn.typeArgs[1].trim()}>()"
        }
    }
    val isManuallyDropWrappedVec =
        (rhs.startsWith("ManuallyDrop.new(Vec.withCapacity(") && rhs.endsWith("))")) ||
            rhs == "ManuallyDrop.new(Vec.new())"
    if ((
            rhs == "Vec.new()" ||
                rhs.startsWith("Vec.withCapacity(") ||
                rhs.contains("Vec.tryWithCapacity(") ||
                rhs == "mutableListOf()" ||
                rhs.startsWith("ArrayList(") ||
                isManuallyDropWrappedVec
        ) &&
        typeAnnotation == null
    ) {
        val inferredElem =
            EmptyListLocalElemTypeInferrer(this, pat, selfTypeName).infer(remainingStmts)
                ?: inferEmptyListElementTypeFromReturn(currentEnclosingReturnRenderedType)
        if (inferredElem != null) {
            val resolvedElem = registerInferredListElemImportIfNeeded(inferredElem)
            val elemLayout = resolveRenderedTypeLayoutExpr(resolvedElem)
            rhs =
                when {
                    rhs == "ManuallyDrop.new(Vec.new())" -> "ManuallyDrop.new(Vec.new<$resolvedElem>($elemLayout))"
                    rhs.startsWith("ManuallyDrop.new(Vec.withCapacity(") && rhs.endsWith("))") -> {
                        val capArg = rhs.removePrefix("ManuallyDrop.new(Vec.withCapacity(").dropLast(2)
                        "ManuallyDrop.new(Vec.withCapacity<$resolvedElem>($capArg, $elemLayout))"
                    }
                    rhs == "Vec.new()" -> "Vec.new<$resolvedElem>($elemLayout)"
                    rhs.startsWith("Vec.withCapacity(") && rhs.endsWith(")") -> {
                        val capArg = rhs.removePrefix("Vec.withCapacity(").dropLast(1)
                        "Vec.withCapacity<$resolvedElem>($capArg, $elemLayout)"
                    }
                    rhs.contains("Vec.tryWithCapacity(") ->
                        rhs.replaceFirst("Vec.tryWithCapacity(", "Vec.tryWithCapacity<$resolvedElem>(")
                    rhs == "mutableListOf()" -> "mutableListOf<$resolvedElem>()"
                    else -> "ArrayList<$resolvedElem>(${rhs.removePrefix("ArrayList(")}"
                }
        }
    } else if (typeAnnotation == null &&
        unwrappedPat is Pat.Tuple &&
        unwrappedInitExpr is Expr.Tuple &&
        unwrappedPat.elems.size == unwrappedInitExpr.elems.size &&
        unwrappedPat.elems.size in 2..3 &&
        rhs.contains("Vec.new()")
    ) {
        val ctorPrefix =
            when {
                rhs.startsWith("Pair(") && rhs.endsWith(")") -> "Pair"
                rhs.startsWith("kotlin.Pair(") && rhs.endsWith(")") -> "kotlin.Pair"
                rhs.startsWith("Triple(") && rhs.endsWith(")") -> "Triple"
                rhs.startsWith("kotlin.Triple(") && rhs.endsWith(")") -> "kotlin.Triple"
                else -> null
            }
        if (ctorPrefix != null) {
            val innerParts = KotlinTokenWalker.splitTopLevelCommaList(rhs.removePrefix("$ctorPrefix(").dropLast(1))
            val patElems = unwrappedPat.elems.toList()
            if (innerParts.size == patElems.size) {
                var changed = false
                val updatedParts =
                    innerParts.mapIndexed { idx, part ->
                        if (part.trim() == "Vec.new()") {
                            val elemTy = EmptyListLocalElemTypeInferrer(this, patElems[idx], selfTypeName).infer(remainingStmts)
                            if (elemTy != null) {
                                val resolvedElem = registerInferredListElemImportIfNeeded(elemTy)
                                val elemLayout = resolveRenderedTypeLayoutExpr(resolvedElem)
                                changed = true
                                extractRawParamIdent(patElems[idx])?.let { rawElem ->
                                    val ktElem = scopeBuilder.resolveLocalKotlinName(rawElem) ?: rustValueIdentToKotlin(rawElem)
                                    currentTypedLocals = currentTypedLocals + (ktElem to "Vec<$resolvedElem, Global>")
                                }
                                "Vec.new<$resolvedElem>($elemLayout)"
                            } else {
                                part
                            }
                        } else {
                            part
                        }
                    }
                if (changed) {
                    rhs = "$ctorPrefix(${updatedParts.joinToString(", ")})"
                }
            }
        }
    } else if (typeAnnotation == null && !patText.startsWith("(")) {
        val unwrappedRet =
            currentEnclosingReturnRenderedType?.let { ret ->
                if (ret.startsWith("Result<") && ret.endsWith(">")) rustResultOkPayloadType(ret) ?: ret else ret
            }
        if (unwrappedRet != null && '<' in unwrappedRet) {
            val baseRet = unwrappedRet.headKotlinTypePath()
            if (rhs == "$baseRet.new()" || rhs == "$baseRet.default()") typeAnnotation = unwrappedRet
        }
    }
    if (keyword == "var" && typeAnnotation == null && !patText.startsWith("(") && diverge == null) {
        val initBase = unwrapParenOrGroupExpr(initExpr)
        val variantPath =
            when (initBase) {
                is Expr.Path -> if (initBase.qself == null) initBase.path else null
                is Expr.Call -> (unwrapParenOrGroupExpr(initBase.func) as? Expr.Path)?.takeIf { it.qself == null }?.path
                is Expr.Struct -> initBase.path
                else -> null
            }
        val varSegs = variantPath?.segments?.toList().orEmpty()
        if (varSegs.size >= 2) {
            val rawOwner = varSegs[varSegs.lastIndex - 1].cleanIdent()
            val rawVar = varSegs.last().cleanIdent()
            val ownerKt = if (rawOwner == "Self") selfTypeName?.headKotlinTypePath() else rustTypeIdentToKotlin(rawOwner)
            val varKt = rustTypeIdentToKotlin(rawVar)
            if (ownerKt != null &&
                ownerKt.firstOrNull()?.isUpperCase() == true &&
                ownerKt !in setOf("Option", "Result", "ControlFlow") &&
                enumOwnerContainsVariant(ownerKt, varKt)
            ) {
                val ownerArity =
                    headerContext.crateEnumVariantTypeArity["$ownerKt.$varKt"]
                        ?: scopedAbiKeysForRenderedType(ownerKt).firstNotNullOfOrNull { headerContext.crateEnumVariantTypeArity["$it.$varKt"] }
                        ?: headerContext.externalEnumVariantTypeArity["$ownerKt.$varKt"]
                        ?: 0
                if (ownerArity == 0 && inspector.declaredTypeNames.let { ownerKt !in it || inspector.enumVariantsByOwner[ownerKt] != null }) {
                    typeAnnotation = ownerKt
                }
            }
        } else if (varSegs.size == 1) {
            val rawVar = varSegs[0].cleanIdent()
            val varKt = rustTypeIdentToKotlin(rawVar)
            val ownerKt =
                if (rawVar.firstOrNull()?.isUpperCase() == true && varKt !in inspector.declaredTypeNames) {
                    findActiveBlockEnumGlobOwner(varKt)
                        ?: inspector.enumVariantsByOwner.entries
                            .singleOrNull { varKt in it.value }
                            ?.key
                } else {
                    null
                }
            if (ownerKt != null && ownerKt !in setOf("Option", "Result", "ControlFlow")) {
                val ownerArity =
                    headerContext.crateEnumVariantTypeArity["$ownerKt.$varKt"]
                        ?: scopedAbiKeysForRenderedType(ownerKt).firstNotNullOfOrNull { headerContext.crateEnumVariantTypeArity["$it.$varKt"] }
                        ?: 0
                if (ownerArity == 0) {
                    typeAnnotation = ownerKt
                }
            }
        }
        if (typeAnnotation == null) {
            val rhsTrim = rhs.trim()
            val dotPos = rhsTrim.indexOf('.')
            if (dotPos > 0 && rhsTrim.indexOf('.', dotPos + 1) < 0 && '(' !in rhsTrim && '<' !in rhsTrim) {
                val rhsOwner = rhsTrim.substring(0, dotPos)
                val rhsVar = rhsTrim.substring(dotPos + 1)
                if (rhsOwner.firstOrNull()?.isUpperCase() == true &&
                    rhsVar.firstOrNull()?.isUpperCase() == true &&
                    rhsOwner !in setOf("Option", "Result", "ControlFlow") &&
                    enumOwnerContainsVariant(rhsOwner, rhsVar)
                ) {
                    val ownerArity =
                        headerContext.crateEnumVariantTypeArity["$rhsOwner.$rhsVar"]
                            ?: scopedAbiKeysForRenderedType(rhsOwner).firstNotNullOfOrNull { headerContext.crateEnumVariantTypeArity["$it.$rhsVar"] }
                            ?: headerContext.externalEnumVariantTypeArity["$rhsOwner.$rhsVar"]
                            ?: 0
                    if (ownerArity == 0 && inspector.declaredTypeNames.let { rhsOwner !in it || inspector.enumVariantsByOwner[rhsOwner] != null }) {
                        typeAnnotation = rhsOwner
                    }
                }
            }
        }
        if (typeAnnotation == null) {
            val rhsTrim = rhs.trim()
            val matchedPrefix =
                listOf("RustResult.Ok<", "RustResult.Err<", "Result.Ok<", "Result.Err<")
                    .firstOrNull { rhsTrim.startsWith(it) }
            if (matchedPrefix != null) {
                val resOwner = matchedPrefix.substringBefore('.')
                val argsStart = matchedPrefix.length
                var depth = 1
                var pos = argsStart
                while (pos < rhsTrim.length && depth > 0) {
                    when (rhsTrim[pos]) {
                        '<' -> depth++
                        '>' -> depth--
                    }
                    pos++
                }
                if (depth == 0) {
                    val args = KotlinTokenWalker.splitTopLevelCommaList(rhsTrim.substring(argsStart, pos - 1))
                    if (args.size == 2 && args.all { a -> a.trim().let { it.isNotEmpty() && it != "*" && it != "_" } }) {
                        typeAnnotation = "$resOwner<${args[0].trim()}, ${args[1].trim()}>"
                        widenedResultLocal = true
                    }
                }
            }
        }
    }
    if (typeAnnotation == "RustAny" && inferExprRenderedType(initExpr, selfTypeName) != "RustAny" && !rhs.startsWith("RustAny.from(")) {
        rhs = "RustAny.from($rhs)"
    }
    if (typeAnnotation != null && typeAnnotation in inspector.declaredTraitsByName) {
        rhs = coerceExprViaConditionalTraitAdapterIfNeeded(initExpr, rhs, typeAnnotation, selfTypeName)
    }
    if (typeAnnotation != null && diverge == null) {
        rhs = coerceRenderedExprToExpectedPointerType(initExpr, rhs, typeAnnotation, selfTypeName, preInferredArgType = preBindInitType)
    }
    if (rhs == "null" && typeAnnotation == null && !patText.startsWith("(")) {
        val inferredNullTy =
            currentExpectedParseTargetType
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it !in setOf("Unit", "Nothing?", "Nothing", "Any?", "Any") }
                ?: inferExprRenderedType(initExpr, selfTypeName)?.trim()
                ?: inferUntypedNullLocalFromStructFieldInit(pat, remainingStmts, selfTypeName)
        if (!inferredNullTy.isNullOrEmpty() && inferredNullTy !in setOf("Nothing?", "Nothing", "Any?", "Any")) {
            typeAnnotation = if (inferredNullTy.endsWith("?")) inferredNullTy else "$inferredNullTy?"
        } else if ((unwrappedInitExpr as? Expr.Macro)?.mac?.path?.lastCleanIdent() == "option_env") {
            typeAnnotation = "String?"
        }
    }
    if (rhs == "null" && typeAnnotation != null && !typeAnnotation.endsWith("?")) {
        typeAnnotation = "$typeAnnotation?"
    }
    val isTaggedOptionInit =
        isTaggedCoreOptionRenderedType(typeAnnotation) ||
            rhs.startsWith("${peekSourceOptionName()}.Some") ||
            rhs.startsWith("${peekSourceOptionName()}.None")
    val somePayload =
        if (!hasDeclaredOptionEnum() && diverge == null && !isTaggedOptionInit) {
            unwrapUnqualifiedOptionSomeArg(unwrappedInitExpr)
        } else {
            null
        }
    if (somePayload != null && typeAnnotation == null && !patText.startsWith("(")) {
        val unwrappedLitExpr =
            when (val corePayload = unwrapParenOrGroupExpr(somePayload)) {
                is Expr.Lit -> corePayload
                is Expr.Unary ->
                    if (corePayload.op is UnOp.Neg || corePayload.op is UnOp.NotOp) unwrapParenOrGroupExpr(corePayload.expr) as? Expr.Lit else null
                else -> null
            }
        val literalFallbackTy =
            when (unwrappedLitExpr?.lit) {
                is Lit.Int ->
                    when {
                        rhs.endsWith("uL") -> "ULong"
                        rhs.endsWith("u") -> "UInt"
                        rhs.endsWith("L") -> "Long"
                        else -> "Int"
                    }
                is Lit.Float -> if (rhs.endsWith("f")) "Float" else "Double"
                is Lit.Bool -> "Boolean"
                is Lit.Str -> "String"
                is Lit.Char -> "Char"
                else -> null
            }
        val inferredSomeTy =
            inferExprRenderedType(somePayload, selfTypeName)?.trim()
                ?: (inferExprNumericKind(somePayload, selfTypeName) ?: localNumKind)?.let(this::numericKindToPureTypeName)
                ?: literalFallbackTy
        if (!inferredSomeTy.isNullOrEmpty() && inferredSomeTy !in setOf("Nothing?", "Nothing", "Any?", "Any")) {
            typeAnnotation = if (inferredSomeTy.endsWith("?")) inferredSomeTy else "$inferredSomeTy?"
        }
    }
    val writeBuilderTarget =
        diverge == null &&
            !patText.startsWith("(") &&
            localClosureRawName != null &&
            (typeAnnotation == null || typeAnnotation == "String") &&
            preBindInitType == "String" &&
            hasRemainingWriteMacroTarget(localClosureRawName, remainingStmts)
    if (writeBuilderTarget) {
        rhs = if (rhs == "\"\"") "StringBuilder()" else "StringBuilder($rhs)"
        if (typeAnnotation == "String") typeAnnotation = "StringBuilder"
    }
    currentAddressableLocals = currentAddressableLocals - patText
    currentStackMutRefLocals = currentStackMutRefLocals - patText
    currentSlicePointerAliases = currentSlicePointerAliases - patText
    currentMutListIterLocals = currentMutListIterLocals - patText
    currentMutIterElemToIter = currentMutIterElemToIter - patText
    currentBoxedResultLocals = currentBoxedResultLocals - patText
    currentAddressableArrayElementTypes = currentAddressableArrayElementTypes - patText
    extractMutIterNextSourceIdent(initExpr)?.let { iterKt ->
        if (!patText.startsWith("(") && patText != "_") {
            currentMutIterElemToIter = currentMutIterElemToIter + (patText to iterKt)
        }
    }
    recordLocalInferredType(patText, typeAnnotation, initExpr, rhs, selfTypeName, localNumKind, pat = pat, preInferredInitType = if (writeBuilderTarget) "StringBuilder" else inferredMapInitType ?: preBindInitType, preBindTupleElemSynTypes = preBindTupleElemSynTypes)
    if (writtenArrayType != null) currentTypedLocals = currentTypedLocals + (patText to writtenArrayType)
    recordLocalClosureParamSynTypes(patText, initExpr)
    if (!patText.startsWith("(")) {
        val isStdVecRhs =
            "Vec" !in inspector.declaredTypeNames &&
                (
                    rhs.startsWith("Vec.new") ||
                        rhs.startsWith("Vec.withCapacity") ||
                        rhs.startsWith("Vec.from") ||
                        rhs.startsWith("fromVecUByte(") ||
                        typeAnnotation?.asKotlinRenderedType()?.simpleName == "Vec" ||
                        currentTypedLocals[patText]?.asKotlinRenderedType()?.simpleName == "Vec"
                )
        if (rhs.startsWith("ArrayDeque(") && rhs.endsWith(")") && KotlinTokenWalker.hasOuterBalancedParens(rhs.removePrefix("ArrayDeque"))) {
            currentDequeLocals = currentDequeLocals + patText
            currentMutableListLocals = currentMutableListLocals - patText
            currentVecLocals = currentVecLocals - patText
        } else if (isStdVecRhs) {
            currentVecLocals = currentVecLocals + patText
            currentMutableListLocals = currentMutableListLocals - patText
            currentDequeLocals = currentDequeLocals - patText
        } else if (rhs.startsWith("mutableListOf") ||
            rhs.startsWith("MutableList(") ||
            (rhs.startsWith("run { val repeatElem") && "; MutableList(" in rhs) ||
            rhs.startsWith("ArrayList(") ||
            rhs.startsWith("ArrayList<") ||
            rhs.endsWith(".toMutableList()") ||
            typeAnnotation?.startsWith("MutableList<") == true
        ) {
            currentMutableListLocals = currentMutableListLocals + patText
            currentVecLocals = currentVecLocals - patText
            currentDequeLocals = currentDequeLocals - patText
        } else {
            currentVecLocals = currentVecLocals - patText
        }
        if (!isTaggedOptionInit && (typeAnnotation?.endsWith("?") == true || rhs == "null" || somePayload != null)) {
            currentNullableLocals = currentNullableLocals + patText
        } else {
            currentNullableLocals = currentNullableLocals - patText
        }
    }
    val initRenderedForLetElse = inferExprRenderedType(initExpr, selfTypeName)?.trim()
    val taggedOptionLetElseInfo =
        if (divergeBody != null &&
            unwrappedPat is Pat.TupleStruct &&
            !patText.startsWith("(") &&
            !hasDeclaredOptionEnum() &&
            isTaggedCoreOptionRenderedType(initRenderedForLetElse) &&
            MatchPatternTraversal.isStdlibOptionVariantPath(unwrappedPat.path, "Some")
        ) {
            "${sourceOptionName()}.Some" to "value"
        } else {
            null
        }
    val coreResultLetElseInfo =
        if (divergeBody != null && unwrappedPat is Pat.TupleStruct && !patText.startsWith("(") && taggedOptionLetElseInfo == null) {
            coreResultVariantMatchInfo(unwrappedPat) ?: controlFlowVariantMatchInfo(unwrappedPat)
        } else {
            null
        }
    val singleTupleVariantLetElseType =
        if (divergeBody != null &&
            unwrappedPat is Pat.TupleStruct &&
            !patText.startsWith("(") &&
            taggedOptionLetElseInfo == null &&
            coreResultLetElseInfo == null &&
            !MatchPatternTraversal.isStdlibOptionVariantPath(unwrappedPat.path, "Some") &&
            unwrappedPat.elems.toList().size == 1
        ) {
            renderType(SynType.Path(null, unwrappedPat.path), selfTypeName)
                .substringBefore('<')
                .takeIf { it.isNotEmpty() }
        } else {
            null
        }
    if (divergeBody != null && !patText.startsWith("(")) {
        if (taggedOptionLetElseInfo != null) {
            val payloadTy = taggedOptionPayloadType(initRenderedForLetElse)
            if (isUsableExplicitResultTypeArg(payloadTy)) {
                currentTypedLocals = currentTypedLocals + (patText to payloadTy!!)
                if (payloadTy.endsWith("?")) currentNullableLocals = currentNullableLocals + patText
            }
        } else if (coreResultLetElseInfo == null) {
            val prevLocalTy = currentTypedLocals[patText]
            if (prevLocalTy != null && prevLocalTy.endsWith("?")) {
                currentTypedLocals = currentTypedLocals + (patText to prevLocalTy.removeSuffix("?"))
            }
            currentNullableLocals = currentNullableLocals - patText
        } else {
            val resTy = initRenderedForLetElse?.removeSuffix("?")?.trim()
            val payloadTy =
                when {
                    coreResultLetElseInfo.first.endsWith(".Ok") -> rustResultOkPayloadType(resTy)
                    coreResultLetElseInfo.first.endsWith(".Err") -> resolveEnclosingResultTypeArguments(resTy)?.second
                    else -> null
                }
            if (isUsableExplicitResultTypeArg(payloadTy)) currentTypedLocals = currentTypedLocals + (patText to payloadTy!!)
        }
    }
    val emitKeyword =
        if (keyword == "var" &&
            localClosureRawName != null &&
            !patText.startsWith("(") &&
            (
                rhs.startsWith("Vec.new") ||
                    rhs.startsWith("Vec.withCapacity") ||
                    rhs.startsWith("Vec.from") ||
                    rhs.startsWith("fromVecUByte(") ||
                    rhs.startsWith("mutableListOf") ||
                    rhs.startsWith("MutableList(") ||
                    rhs.substringBefore('(') in PRIMITIVE_ARRAY_TYPES ||
                    (rhs.startsWith("run { val repeatElem") && "; MutableList(" in rhs)
            ) &&
            !stmtsReassignIdent(remainingStmts, localClosureRawName)
        ) {
            "val"
        } else if (keyword == "val" &&
            localClosureRawName != null &&
            !patText.startsWith("(") &&
            mutableReferencePointeeType(initRenderedForLetElse ?: typeAnnotation) == null &&
            rawPointerPointeeType(initRenderedForLetElse ?: typeAnnotation) == null &&
            patText !in currentAddressableLocals &&
            stmtsReassignIdent(remainingStmts, localClosureRawName)
        ) {
            "var"
        } else {
            keyword
        }
    val boxMutableResultLocal =
        widenedResultLocal &&
            emitKeyword == "var" &&
            divergeBody == null &&
            !patText.startsWith("(") &&
            patText != "_" &&
            typeAnnotation != null
    if (boxMutableResultLocal) {
        currentBoxedResultLocals = currentBoxedResultLocals + patText
    }
    val typeSuffix = if (typeAnnotation != null && !patText.startsWith("(")) ": $typeAnnotation" else ""
    return when {
        boxMutableResultLocal ->
            "${indent}val $patText = arrayOf<$typeAnnotation>($rhs)"
        taggedOptionLetElseInfo != null && divergeBody != null -> {
            val optBase = sourceOptionName()
            val payloadTy = taggedOptionPayloadType(initRenderedForLetElse)
            val checkSuffix = if (payloadTy != null && payloadTy != "*" && payloadTy != "out Any?") "" else "<*>"
            val tryVar = scopeBuilder.bindLocal("_try", "tryOpt", initExpr.span()).kotlinName
            val valueAccess = if (checkSuffix.isEmpty()) "$tryVar.value" else "$tryVar.unwrap()"
            "$indent$emitKeyword $patText$typeSuffix = when (val $tryVar = $rhs) { is $optBase.Some$checkSuffix -> $valueAccess; is $optBase.None$checkSuffix -> $divergeBody }"
        }
        coreResultLetElseInfo != null && divergeBody != null -> {
            val divergeVariant =
                when {
                    coreResultLetElseInfo.first == "ControlFlow.Break" -> "ControlFlow.Continue"
                    coreResultLetElseInfo.first == "ControlFlow.Continue" -> "ControlFlow.Break"
                    coreResultLetElseInfo.first.endsWith(".Ok") -> "${sourceResultName()}.Err"
                    else -> "${sourceResultName()}.Ok"
                }
            val tryVar = scopeBuilder.bindLocal("_try", "tryResult", initExpr.span()).kotlinName
            "$indent$emitKeyword $patText$typeSuffix = when (val $tryVar = $rhs) { is ${coreResultLetElseInfo.first}<*, *> -> $tryVar.${coreResultLetElseInfo.second}; is $divergeVariant<*, *> -> $divergeBody }"
        }
        singleTupleVariantLetElseType != null && divergeBody != null -> {
            val tryVar = scopeBuilder.bindLocal("_try", "tryVariant", initExpr.span()).kotlinName
            val checkTy = starProjectedVariantIsType(singleTupleVariantLetElseType)
            val valueAccess =
                if ("<*" in checkTy) {
                    val expectedArity = lookupEnumVariantTypeArity(singleTupleVariantLetElseType)
                    val initTypeArgs =
                        initRenderedForLetElse
                            ?.removeSuffix("?")
                            ?.trim()
                            ?.asKotlinRenderedType()
                            ?.typeArgs
                            ?.takeIf { it.isNotEmpty() && it.size == expectedArity && it.none { arg -> arg == "*" } }
                    val castTy =
                        if (initTypeArgs != null) {
                            "$singleTupleVariantLetElseType<${initTypeArgs.joinToString(", ")}>"
                        } else {
                            parameterizedVariantCastType(singleTupleVariantLetElseType, rhs, selfTypeName)
                        }
                    if ('<' in castTy && "<*" !in castTy) {
                        "($tryVar as $castTy).value"
                    } else {
                        "$tryVar.value"
                    }
                } else {
                    "$tryVar.value"
                }
            "$indent$emitKeyword $patText$typeSuffix = when (val $tryVar = $rhs) { is $checkTy -> $valueAccess; else -> $divergeBody }"
        }
        divergeBody != null -> {
            val tuplePatElems = (unwrappedPat as? Pat.Tuple)?.elems?.toList()
            val tupleInitElems = (unwrappedInitExpr as? Expr.Tuple)?.elems?.toList()
            val tupleBoundNames =
                if (patText.startsWith("(") && patText.endsWith(")")) {
                    patText.removeSurrounding("(", ")").split(",").map { it.trim() }
                } else {
                    emptyList()
                }
            if (!hasDeclaredOptionEnum() &&
                tuplePatElems != null &&
                tupleInitElems != null &&
                tuplePatElems.size >= 2 &&
                tuplePatElems.size == tupleInitElems.size &&
                tupleBoundNames.size == tuplePatElems.size &&
                tuplePatElems.all { elemPat ->
                    val ts = unwrapTransparentPat(elemPat) as? Pat.TupleStruct
                    ts != null &&
                        MatchPatternTraversal.isStdlibOptionVariantPath(ts.path, "Some") &&
                        ts.elems.size == 1 &&
                        unwrapTransparentPat(ts.elems.first()!!) is Pat.Ident
                }
            ) {
                tuplePatElems.indices.joinToString("\n") { idx ->
                    val elemPat = tuplePatElems[idx]
                    val boundName = tupleBoundNames[idx]
                    val elemKw = if (isMutablePattern(elemPat)) "var" else "val"
                    val elemRendered = renderExpr(tupleInitElems[idx], indent, selfTypeName)
                    val elemInferred = inferExprRenderedType(tupleInitElems[idx], selfTypeName)?.trim()?.removeSuffix("?")?.trim()
                    if (!elemInferred.isNullOrEmpty() && elemInferred !in setOf("Any", "Any?", "Nothing", "Nothing?")) {
                        currentTypedLocals = currentTypedLocals + (boundName to elemInferred)
                    }
                    currentNullableLocals = currentNullableLocals - boundName
                    "$indent$elemKw $boundName = $elemRendered ?: $divergeBody"
                }
            } else {
                "$indent$emitKeyword $patText$typeSuffix = $rhs ?: $divergeBody"
            }
        }
        headerContext.isBatchCrateOutput && rhs.contains('\n') ->
            "$indent$emitKeyword $patText$typeSuffix =\n$indent    ${rhs.replace("\n", "\n    ")}"
        else -> "$indent$emitKeyword $patText$typeSuffix = $rhs"
    }
}

internal fun KotlinJ2KEmitter.inferEmptyListElementTypeFromReturn(enclosingRet: String?): String? {
    if (enclosingRet == null) return null
    val cleanRet = enclosingRet.removeSuffix("?").trim()
    val parsedRet = cleanRet.asKotlinRenderedType()
    val isSingleArgResultAlias =
        parsedRet != null &&
            parsedRet.typeArgs.size == 1 &&
            (
                parsedRet.simpleName == "Result" ||
                    inspector.typeAliasTargets[parsedRet.simpleName]?.let { target ->
                        renderType(target, null).headKotlinTypePath().simpleKotlinTypeName() == "Result"
                    } == true
            )
    val unwrappedResult =
        when {
            cleanRet.simpleKotlinTypeName() == "Result" && cleanRet.endsWith(">") ->
                rustResultOkPayloadType(cleanRet) ?: parsedRet?.typeArgs?.firstOrNull()?.trim() ?: cleanRet
            isSingleArgResultAlias -> parsedRet.typeArgs[0].trim()
            else -> cleanRet
        }
    val parsed = unwrappedResult.removeSuffix("?").trim().asKotlinRenderedType()
    if (parsed != null && parsed.simpleName == "Vec" && parsed.typeArgs.isNotEmpty()) {
        return parsed.typeArgs[0].trim()
    }
    for (prefix in listOf("List<", "MutableList<", "ArrayList<", "ArrayDeque<", "IntoIter<")) {
        if (unwrappedResult.startsWith(prefix) && unwrappedResult.endsWith(">")) {
            return unwrappedResult.removePrefix(prefix).removeSuffix(">").trim()
        }
    }
    val tupleHead = unwrappedResult.substringBefore('<').trim()
    if (tupleHead in setOf("Pair", "Triple", "kotlin.Pair", "kotlin.Triple") && unwrappedResult.endsWith(">")) {
        val inner = unwrappedResult.substringAfter('<').dropLast(1)
        val elemCandidates =
            KotlinTokenWalker
                .splitTopLevelCommaList(inner)
                .mapNotNull { inferEmptyListElementTypeFromReturn(it.trim()) }
        return elemCandidates.singleOrNull()
    }
    return null
}

internal fun KotlinJ2KEmitter.registerInferredListElemImportIfNeeded(elemType: String): String {
    val clean = elemType.trim()
    if (clean.isEmpty() ||
        '.' in clean ||
        '<' in clean ||
        '?' in clean ||
        resolveNumericKind(clean) != null ||
        clean in setOf("Boolean", "Char", "String", "Unit", "Any", "Nothing") ||
        clean in activeTypeParamNames ||
        (clean.length == 1 && clean[0] in 'A'..'Z') ||
        clean in inspector.declaredTypeNames ||
        clean in importedSimpleNameToPkg
    ) {
        return clean
    }
    val extPkg =
        headerContext.externalCrateSymbolPackages.values
            .firstNotNullOfOrNull { symMap -> symMap[clean]?.singleOrNull()?.trim()?.takeIf { it.isNotEmpty() } }
    if (!extPkg.isNullOrEmpty() && extPkg != headerContext.packageName) {
        return bindOrQualifyResolvedCrossSymbol("$extPkg.$clean")
    }
    val subpkg = headerContext.crateSymbolSubpackages[clean]?.singleOrNull()
    val nsPrefix = currentNamespacePrefix()
    if (subpkg != null && nsPrefix != null) {
        val targetPkg = if (subpkg.isEmpty()) nsPrefix else "$nsPrefix.$subpkg"
        if (targetPkg != headerContext.packageName) {
            return bindOrQualifyResolvedCrossSymbol("$targetPkg.$clean")
        }
    }
    return clean
}

private class EmptyListLocalElemTypeInferrer(
    private val emitter: KotlinJ2KEmitter,
    private val pat: Pat,
    private val selfTypeName: String?,
) : Visit() {
    private var rawLocalName: String = ""
    private val ifLetBoundTypes = linkedMapOf<String, String>()
    private var inferred: String? = null

    fun infer(remainingStmts: List<Stmt>): String? {
        if (remainingStmts.isEmpty()) return null
        val identPat = (emitter.unwrapTransparentPat(pat) as? Pat.Ident)?.takeIf { it.subpat == null } ?: return null
        rawLocalName = identPat.ident.toString().removePrefix("r#")
        if (rawLocalName == "_") return null
        for (stmt in remainingStmts) {
            if (inferred != null) break
            visitStmt(stmt)
        }
        return inferred
    }

    private fun isConcreteElemType(ty: String?): Boolean =
        !ty.isNullOrBlank() && ty !in setOf("Any", "Any?", "Nothing", "Unit", "_") && !ty.contains("RustAny")

    private fun resolveOwnerKt(rawName: String?): String? =
        when (rawName) {
            null -> null
            "Self" -> selfTypeName?.headKotlinTypePath()
            else -> rustTypeIdentToKotlin(rawName)
        }

    private fun resolveStructFieldElem(typeName: String, fieldName: String? = null): String? {
        val rendered = emitter.resolveDeclaredOrCrateStructFieldType(typeName, fieldName, selfTypeName, fallbackDefaultValueField = true)
        return rendered?.let(emitter::inferEmptyListElementTypeFromReturn)?.takeIf(::isConcreteElemType)
    }

    override fun visitExprLet(e: Expr.Let) {
        super.visitExprLet(e)
        val tsPat = emitter.unwrapTransparentPat(e.pat) as? Pat.TupleStruct
        val singleSub = tsPat?.elems?.toList()?.singleOrNull()
        val subIdent = (singleSub?.let(emitter::unwrapTransparentPat) as? Pat.Ident)?.takeIf { it.subpat == null }
        val innerIdent =
            if (tsPat != null && emitter.isOptionSomeTupleStructPat(tsPat)) {
                subIdent?.ident?.toString()?.removePrefix("r#")
            } else {
                null
            }
        if (innerIdent != null) {
            val scrutineeTy = emitter.inferExprRenderedType(e.expr, selfTypeName)
            if (scrutineeTy != null && scrutineeTy.endsWith("?")) {
                val unwrapped = scrutineeTy.removeSuffix("?").trim()
                if (isConcreteElemType(unwrapped)) ifLetBoundTypes[innerIdent] = unwrapped
            }
        }
    }

    override fun visitArm(arm: Arm) {
        val tsPat = emitter.unwrapTransparentPat(arm.pat) as? Pat.TupleStruct
        if (tsPat == null) {
            super.visitArm(arm)
            return
        }
        val prevBound = LinkedHashMap(ifLetBoundTypes)
        try {
            val segs =
                tsPat.path.segments
                    .toList()
                    .mapNotNull {
                        it.ident
                            .toString()
                            .removePrefix("r#")
                            .takeIf(String::isNotEmpty)
                    }
            val varKt = segs.lastOrNull()?.let { rustTypeIdentToKotlin(it) }
            if (varKt != null && !emitter.isOptionSomeTupleStructPat(tsPat)) {
                val ownerKt =
                    segs.getOrNull(segs.size - 2)?.let { resolveOwnerKt(it) }
                val scopedKey = if (ownerKt != null) "$ownerKt.$varKt" else varKt
                val fieldTys =
                    (
                        emitter.inspector.enumVariantFieldTypes[scopedKey]
                            ?: emitter.inspector.enumVariantFieldTypes[varKt]
                    )?.map { emitter.renderType(it, selfTypeName) }
                        ?: emitter
                            .scopedAbiKeysForRenderedType(scopedKey)
                            .firstNotNullOfOrNull { emitter.headerContext.crateEnumVariantTupleFieldTypes[it] }
                        ?: emitter.headerContext.crateEnumVariantTupleFieldTypes[scopedKey]
                        ?: emitter.headerContext.crateEnumVariantTupleFieldTypes[varKt]
                if (fieldTys != null) {
                    tsPat.elems.toList().forEachIndexed { idx, sub ->
                        val subIdent = (emitter.unwrapTransparentPat(sub) as? Pat.Ident)?.takeIf { it.subpat == null }
                        val rawSub = subIdent?.ident?.toString()?.removePrefix("r#")
                        val fTy = fieldTys.getOrNull(idx)
                        if (rawSub != null && rawSub != "_" && isConcreteElemType(fTy)) {
                            ifLetBoundTypes[rawSub] = fTy!!
                        }
                    }
                }
            }
            super.visitArm(arm)
        } finally {
            ifLetBoundTypes.clear()
            ifLetBoundTypes.putAll(prevBound)
        }
    }

    override fun visitExprMethodCall(e: Expr.MethodCall) {
        if (inferred == null &&
            e.args.size == 1 &&
            emitter.singlePlainPathCleanIdent(e.receiver) == rawLocalName
        ) {
            val mRaw = e.method.toString().removePrefix("r#")
            if (mRaw == "push") {
                val arg = e.args[0]
                val argIdent = emitter.singlePlainPathCleanIdent(arg)
                val candidate = argIdent?.let { ifLetBoundTypes[it] } ?: emitter.inferExprRenderedType(arg, selfTypeName)
                if (isConcreteElemType(candidate)) inferred = candidate
            } else if (mRaw == "extend_from_slice") {
                val argTy = emitter.inferExprRenderedType(e.args[0], selfTypeName)?.removeSuffix("?")?.trim()
                val elem = argTy?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }
                if (isConcreteElemType(elem)) inferred = elem
            }
        }
        super.visitExprMethodCall(e)
    }

    override fun visitExprCall(e: Expr.Call) {
        if (inferred == null && e.args.size == 1 && emitter.singlePlainPathCleanIdent(e.args[0]) == rawLocalName) {
            val callPath = (emitter.unwrapParenOrGroupExpr(e.func) as? Expr.Path)?.takeIf { it.qself == null }?.path
            val segs = callPath?.segments?.toList().orEmpty()
            val firstRaw = segs.firstOrNull()?.ident?.toString()
            val penultRaw = if (segs.size >= 2) segs[segs.lastIndex - 1].ident.toString() else null
            val ownerRaw =
                when {
                    segs.size == 1 && firstRaw?.firstOrNull()?.isUpperCase() == true -> firstRaw
                    penultRaw?.firstOrNull()?.isUpperCase() == true -> penultRaw
                    else -> null
                }
            resolveOwnerKt(ownerRaw)?.let { inferred = resolveStructFieldElem(it) }
        }
        if (inferred == null) {
            val callPath = (emitter.unwrapParenOrGroupExpr(e.func) as? Expr.Path)?.takeIf { it.qself == null }?.path
            val segs = callPath?.segments?.toList().orEmpty()
            val rawFnIdent =
                segs
                    .lastOrNull()
                    ?.ident
                    ?.toString()
                    ?.removePrefix("r#")
            if (rawFnIdent != null) {
                val fnKt = rustFunctionIdentToKotlin(rawFnIdent)
                val argsList = e.args.toList()
                val arity = argsList.size
                argsList.forEachIndexed { idx, arg ->
                    if (inferred != null) return@forEachIndexed
                    val unwrappedArg = emitter.unwrapTransparentCastExpr(arg)
                    if (emitter.singlePlainPathCleanIdent(unwrappedArg) == rawLocalName) {
                        val paramTy = resolveCalleeListParamType(segs, rawFnIdent, fnKt, arity, idx)
                        val elem = paramTy?.let(emitter::inferEmptyListElementTypeFromReturn)
                        if (isConcreteElemType(elem)) inferred = elem
                    }
                }
            }
        }
        super.visitExprCall(e)
    }

    private fun resolveCalleeListParamType(
        segs: List<PathSegment>,
        rawFnIdent: String,
        fnKt: String,
        arity: Int,
        argIdx: Int,
    ): String? {
        if (segs.size == 1) {
            val sameFileFn =
                sameFileNestedItems(emitter.file.items)
                    .filterIsInstance<Item.Fn>()
                    .firstOrNull { fn ->
                        !itemHasDocOnlyCfg(fn) &&
                            (fn.sig.cleanFnName() == rawFnIdent || rustFunctionIdentToKotlin(fn.sig.cleanFnName()) == fnKt) &&
                            fn.sig.inputs
                                .toList()
                                .count { it is FnArg.Typed } == arity
                    }
            if (sameFileFn != null) {
                val typedInputs =
                    sameFileFn.sig.inputs
                        .toList()
                        .filterIsInstance<FnArg.Typed>()
                val paramSyn = typedInputs.getOrNull(argIdx)?.patType?.ty
                if (paramSyn != null) {
                    return emitter.renderType(paramSyn, selfTypeName).trim()
                }
            }
        }
        val candidateKeys =
            buildList {
                if (segs.size >= 2) {
                    val modSegs =
                        segs
                            .dropLast(1)
                            .map { it.ident.toString().removePrefix("r#") }
                            .filter { it.isNotEmpty() && it !in setOf("crate", "self", "super") }
                    if (modSegs.isNotEmpty()) {
                        val modPrefix = modSegs.joinToString(".") { rustModuleIdentToKotlin(it.replace('-', '_')) }
                        add("$modPrefix.$fnKt#$arity")
                        add("$modPrefix.$fnKt")
                        val penult = modSegs.last()
                        val ownerKt = if (penult == "Self") selfTypeName?.headKotlinTypePath() else rustTypeIdentToKotlin(penult)
                        if (!ownerKt.isNullOrEmpty()) {
                            emitter.scopedAbiKeysForRenderedType(ownerKt).forEach { scopedOwner ->
                                add("$scopedOwner.$fnKt#$arity")
                                add("$scopedOwner.$fnKt")
                            }
                            add("$ownerKt.$fnKt#$arity")
                            add("$ownerKt.$fnKt")
                        }
                    }
                }
                val importedPkg = emitter.importedSimpleNameToPkg[fnKt]
                val nsPrefix = emitter.currentNamespacePrefix()
                if (importedPkg != null && nsPrefix != null && importedPkg.startsWith("$nsPrefix.")) {
                    val sub = importedPkg.removePrefix("$nsPrefix.")
                    if (sub.isNotEmpty()) {
                        add("$sub.$fnKt#$arity")
                        add("$sub.$fnKt")
                    }
                }
                emitter.scopedAbiKeysForRenderedType(fnKt).forEach { scopedFn ->
                    add("$scopedFn#$arity")
                    add(scopedFn)
                }
                add("$fnKt#$arity")
                add(fnKt)
            }.distinct()
        return candidateKeys.firstNotNullOfOrNull { k ->
            emitter.headerContext.crateFnParamSimpleTypes[k]
                ?.takeIf { k.endsWith("#$arity") || it.size == arity }
                ?.getOrNull(argIdx)
                ?: emitter.headerContext.externalCrateFnParamSimpleTypes[k]
                    ?.takeIf { k.endsWith("#$arity") || it.size == arity }
                    ?.getOrNull(argIdx)
        }
    }

    override fun visitExprStruct(e: Expr.Struct) {
        if (inferred == null) {
            val ownerKt = resolveOwnerKt(e.path.lastIdentText())
            if (ownerKt != null) {
                val fieldCount = e.fields.len()
                for (fv: FieldValue in e.fields.toList()) {
                    if (emitter.singlePlainPathCleanIdent(fv.expr) != rawLocalName) continue
                    val fieldName =
                        when (val m = fv.member) {
                            is Member.Named -> rustFieldIdentToKotlin(m.ident.toString())
                            is Member.Unnamed -> {
                                val memberIdx = m.index.index.toInt()
                                tupleFieldPropertyName(memberIdx, fieldCount)
                            }
                        }
                    inferred = resolveStructFieldElem(ownerKt, fieldName)
                    if (inferred != null) break
                }
            }
        }
        super.visitExprStruct(e)
    }
}

private fun KotlinJ2KEmitter.inferEmptyMapLocalTypeArguments(
    pattern: Pat,
    remaining: List<Stmt>,
    selfTypeName: String?,
): List<String>? {
    val local = unwrapTransparentPat(pattern) as? Pat.Ident ?: return null
    val name = local.ident.cleanIdent()
    fun kotlinLocalName(rawName: String): String = scopeBuilder.resolveLocalKotlinName(rawName) ?: rustValueIdentToKotlin(rawName)

    fun scan(stmts: List<Stmt>): List<String>? {
        val previousTypes = currentTypedLocals
        try {
            for (stmt in stmts) {
                if (stmt is Stmt.Local) {
                    if (patBindsRawIdent(stmt.pat, name)) return null
                    val binding = unwrapTransparentPat(stmt.pat) as? Pat.Ident
                    if (binding != null) {
                        val key = kotlinLocalName(binding.ident.cleanIdent())
                        val type =
                            (stmt.pat as? Pat.TypeAscription)?.ty?.let { renderType(it, selfTypeName) }
                                ?: stmt.init?.expr?.let { inferExprRenderedType(it, selfTypeName) ?: inferExprNumericKind(it, selfTypeName)?.let(::numericKindToPureTypeName) }
                        currentTypedLocals = if (type == null) currentTypedLocals - key else currentTypedLocals + (key to type)
                    }
                }
                when (val expr = (stmt as? Stmt.ExprStmt)?.expr?.let(::unwrapParenOrGroupExpr)) {
                    is Expr.MethodCall -> {
                        if (expr.method.cleanIdent() != "insert" || expr.args.size != 2 || singlePlainPathCleanIdent(expr.receiver) != name) continue
                        val types =
                            expr.args.toList().mapNotNull { arg ->
                                (inferExprRenderedType(arg, selfTypeName) ?: inferExprNumericKind(arg, selfTypeName)?.let(::numericKindToPureTypeName))
                                    ?.takeIf(::isUsableExplicitResultTypeArg)
                            }
                        if (types.size == 2) return types
                    }
                    is Expr.ForLoop -> {
                        val binding = unwrapTransparentPat(expr.pat) as? Pat.Ident ?: continue
                        val raw = binding.ident.cleanIdent()
                        if (raw == name) continue
                        val entryTypes = currentTypedLocals
                        val elementType = inferForLoopElementRenderedType(expr.expr, selfTypeName)
                        val key = kotlinLocalName(raw)
                        currentTypedLocals = if (elementType == null) entryTypes - key else entryTypes + (key to elementType)
                        val types = scan(expr.body.stmts)
                        currentTypedLocals = entryTypes
                        if (types != null) return types
                    }
                    is Expr.BlockExpr -> scan(expr.block.stmts)?.let { return it }
                    else -> Unit
                }
            }
            return null
        } finally {
            currentTypedLocals = previousTypes
        }
    }
    return scan(remaining)
}

internal fun KotlinJ2KEmitter.isSideEffectFreeExpr(expr: Expr): Boolean =
    when (expr) {
        is Expr.Path, is Expr.Lit, is Expr.Closure -> true
        is Expr.Reference -> isSideEffectFreeExpr(expr.expr)
        is Expr.RawAddr -> isSideEffectFreeExpr(expr.expr)
        is Expr.Paren -> isSideEffectFreeExpr(expr.expr)
        is Expr.Group -> isSideEffectFreeExpr(expr.expr)
        is Expr.Field -> isSideEffectFreeExpr(expr.base)
        is Expr.Tuple -> expr.elems.toList().all(::isSideEffectFreeExpr)
        else -> false
    }

private fun KotlinJ2KEmitter.renderDiscardedLocalInitStmt(
    initExpr: Expr,
    renderedRhs: String,
    indent: String,
): String {
    if (isSideEffectFreeExpr(initExpr) || KotlinTokenWalker(renderedRhs.trim()).isSingleSimpleIdentifierOrThis()) return ""
    val core = unwrapParenOrGroupExpr(initExpr)
    if (core is Expr.Binary && isComparisonOrLogicalBinOp(core.op)) {
        return "${indent}if ($renderedRhs) Unit"
    }
    return "$indent$renderedRhs"
}

private fun isComparisonOrLogicalBinOp(op: BinOp): Boolean =
    op is BinOp.Eq ||
        op is BinOp.Ne ||
        op is BinOp.Lt ||
        op is BinOp.Le ||
        op is BinOp.Gt ||
        op is BinOp.Ge ||
        op is BinOp.And ||
        op is BinOp.Or

private val PURE_KOTLIN_CONVERSION_CALL_NAMES =
    setOf(
        "toByte",
        "toUByte",
        "toShort",
        "toUShort",
        "toInt",
        "toUInt",
        "toLong",
        "toULong",
        "toFloat",
        "toDouble",
        "toChar",
        "toString",
        "listOf",
        "emptyList",
        "mutableListOf",
        "setOf",
        "emptySet",
        "mutableSetOf",
        "mapOf",
        "emptyMap",
        "mutableMapOf",
    )

private fun isSideEffectFreeRenderedKotlinRhs(rhs: String): Boolean {
    val trimmed = rhs.trim()
    if (trimmed.isEmpty() || trimmed.startsWith("{")) return true
    val walker = KotlinTokenWalker(trimmed)
    val toks = walker.tokens
    var hasImpureCallOrJump = false
    for (idx in toks.indices) {
        val word = walker.anyIdentAt(idx)
        if (word in setOf("return", "throw", "break", "continue")) {
            hasImpureCallOrJump = true
            break
        }
        val ch = walker.anyPunctAt(idx)
        if (ch == '+' || ch == '-') {
            if (idx + 1 < toks.size && walker.anyPunctAt(idx + 1) == ch && toks[idx].end == toks[idx + 1].start) {
                hasImpureCallOrJump = true
                break
            }
        }
        if (ch == '(') {
            val prevTok = walker.previousNonTriviaToken(idx)
            val prevIdent = (prevTok as? KotlinLexToken.Ident)?.rawText
            val isCallOpen =
                prevIdent != null ||
                    (prevTok as? KotlinLexToken.Punct)?.ch in setOf('>', ')', ']')
            if (isCallOpen && prevIdent !in PURE_KOTLIN_CONVERSION_CALL_NAMES) {
                hasImpureCallOrJump = true
                break
            }
        }
    }
    return !hasImpureCallOrJump
}

private fun KotlinJ2KEmitter.isUnusedUnderscoreIdentLocalPat(
    pat: Pat,
    remainingStmts: List<Stmt>,
): Boolean {
    val outer = unwrapTransparentPat(pat)
    val inner = if (outer is Pat.TypeAscription) unwrapTransparentPat(outer.pat) else outer
    val identPat = inner as? Pat.Ident ?: return false
    if (identPat.subpat != null) return false
    val raw = identPat.ident.toString().removePrefix("r#")
    if (!raw.startsWith('_') || raw.length <= 1) return false
    return !isRawIdentReferencedInStmts(raw, remainingStmts)
}

internal fun isRawIdentReferencedInStmts(
    rawIdent: String,
    stmts: List<Stmt>,
): Boolean {
    if (stmts.isEmpty()) return false
    var referenced = false
    val fmtNeedle = "{$rawIdent"
    val visitor =
        object : Visit() {
            override fun visitExprPath(e: Expr.Path) {
                if (!referenced) {
                    val seg = e.unqualifiedPath()?.singleSegment()
                    if (seg != null && seg.cleanIdent() == rawIdent) {
                        referenced = true
                        return
                    }
                }
                super.visitExprPath(e)
            }

            override fun visitMacro(m: Macro) {
                if (!referenced) {
                    if (RustTokenCursor.containsAnyIdentRecursive(m.tokens, setOf(rawIdent)) ||
                        fmtNeedle in m.tokens.toString()
                    ) {
                        referenced = true
                        return
                    }
                }
                super.visitMacro(m)
            }
        }
    for (s in stmts) {
        visitor.visitStmt(s)
        if (referenced) return true
    }
    return referenced
}

internal fun KotlinJ2KEmitter.isMutablePattern(pat: Pat): Boolean =
    when (pat) {
        is Pat.Ident -> pat.mutability != null
        is Pat.TypeAscription -> isMutablePattern(pat.pat)
        is Pat.Reference -> pat.mutability != null || isMutablePattern(pat.pat)
        is Pat.Guard -> isMutablePattern(pat.pat)
        is Pat.TupleStruct -> pat.elems.toList().any(::isMutablePattern)
        is Pat.Tuple -> pat.elems.toList().any(::isMutablePattern)
        else -> false
    }

internal fun KotlinJ2KEmitter.renderLocalPattern(
    pat: Pat,
    selfTypeName: String?,
    includeCtorInTupleStruct: Boolean = false,
    bindToScope: Boolean = false,
    allowUpperCaseIdentBinding: Boolean = false,
): Pair<String, String?> =
    when (pat) {
        is Pat.Ident -> {
            val raw = pat.ident.toString().removePrefix("r#")
            val baseName = rustValueIdentToKotlin(raw)
            val canBindUpper =
                allowUpperCaseIdentBinding &&
                    raw !in inspector.enumVariantSimpleNames &&
                    raw !in inspector.importedEnumVariantSimpleNames
            val emittedName =
                if (bindToScope && raw != "_" && (!raw.first().isUpperCase() || canBindUpper)) {
                    bindScopedValueIdent(raw, pat.ident.span(), pat.mutability != null, baseName)
                } else {
                    baseName
                }
            emittedName to null
        }
        is Pat.TypeAscription -> {
            val innerUnwrapped = unwrapTransparentPat(pat.pat)
            val unwrappedTy = unwrapSynType(pat.ty)
            if (innerUnwrapped is Pat.Tuple && unwrappedTy is SynType.Tuple) {
                val patElems = innerUnwrapped.elems.toList()
                val tyElems = unwrappedTy.elems.toList()
                val allSimpleElems =
                    patElems.size >= 2 &&
                        patElems.size == tyElems.size &&
                        patElems.all { elem ->
                            val p = unwrapTransparentPat(elem)
                            (p is Pat.Ident && p.subpat == null) || p is Pat.Wild
                        }
                if (allSimpleElems) {
                    val typedBindings =
                        patElems.mapIndexed { idx, subPat ->
                            val p = unwrapTransparentPat(subPat)
                            val elemTy = tyElems[idx]
                            val renderedElemTy = if (elemTy is SynType.Infer) null else renderType(elemTy, selfTypeName)
                            val boundName =
                                when (p) {
                                    is Pat.Wild -> "_"
                                    is Pat.Ident -> {
                                        val raw = p.ident.toString().removePrefix("r#")
                                        if (raw == "_") {
                                            "_"
                                        } else {
                                            val baseName = rustValueIdentToKotlin(raw)
                                            val ktName =
                                                if (bindToScope && !raw.first().isUpperCase()) {
                                                    bindScopedValueIdent(raw, p.ident.span(), p.mutability != null, baseName)
                                                } else {
                                                    baseName
                                                }
                                            if (bindToScope && renderedElemTy != null) {
                                                currentTypedLocals = currentTypedLocals + (ktName to renderedElemTy)
                                                if (renderedElemTy.endsWith("?")) currentNullableLocals = currentNullableLocals + ktName
                                            }
                                            ktName
                                        }
                                    }
                                    else -> "unused"
                                }
                            if (renderedElemTy != null && boundName != "_") "$boundName: $renderedElemTy" else boundName
                        }
                    return "(${typedBindings.joinToString(", ")})" to null
                }
            }
            val (innerPat, _) = renderLocalPattern(pat.pat, selfTypeName, includeCtorInTupleStruct, bindToScope, allowUpperCaseIdentBinding)
            val ty = if (containsInferSynType(pat.ty)) null else renderType(pat.ty, selfTypeName)
            if (innerPat.startsWith("(")) innerPat to null else innerPat to ty
        }
        is Pat.Wild -> "unused" to null
        is Pat.Tuple, is Pat.TupleStruct, is Pat.Struct, is Pat.Slice -> {
            val names = extractPatternBindingNames(pat, selfTypeName, includeCtorInTupleStruct, bindToScope)
            when (names.size) {
                0 -> "unused" to null
                1 -> names[0] to null
                else -> "(${names.joinToString(", ")})" to null
            }
        }
        is Pat.Reference -> renderLocalPattern(pat.pat, selfTypeName, includeCtorInTupleStruct, bindToScope, allowUpperCaseIdentBinding)
        is Pat.PatParen -> renderLocalPattern(pat.pat, selfTypeName, includeCtorInTupleStruct, bindToScope, allowUpperCaseIdentBinding)
        is Pat.Guard -> renderLocalPattern(pat.pat, selfTypeName, includeCtorInTupleStruct, bindToScope, allowUpperCaseIdentBinding)
        else -> "localVal" to null
    }

internal fun KotlinJ2KEmitter.extractPatternBindingNames(
    pat: Pat,
    selfTypeName: String?,
    includeCtorInTupleStruct: Boolean = false,
    bindToScope: Boolean = false,
): List<String> {
    val out = mutableListOf<String>()
    collectPatternBindingNames(pat, selfTypeName, includeCtorInTupleStruct, bindToScope, out)
    return out
}

private fun containsInferSynType(ty: SynType): Boolean =
    when (ty) {
        is SynType.Infer -> true
        is SynType.FnPtr ->
            ty.inputs.toList().any { containsInferSynType(it.ty) } ||
                (ty.output as? ReturnType.TypeReturn)?.let { containsInferSynType(it.ty) } == true
        is SynType.Ptr -> containsInferSynType(ty.elem)
        is SynType.Reference -> containsInferSynType(ty.elem)
        is SynType.Slice -> containsInferSynType(ty.elem)
        is SynType.Array -> containsInferSynType(ty.elem)
        is SynType.Paren -> containsInferSynType(ty.elem)
        is SynType.Group -> containsInferSynType(ty.elem)
        is SynType.Tuple -> ty.elems.toList().any(::containsInferSynType)
        is SynType.Path ->
            ty.qself?.let { containsInferSynType(it.ty) } == true ||
                ty.path.segments.toList().any { seg ->
                    (seg.arguments as? PathArguments.AngleBracketed)?.args?.toList()?.any { arg ->
                        arg is GenericArgument.TypeArg && containsInferSynType(arg.type)
                    } == true
                }
        else -> false
    }

internal fun KotlinJ2KEmitter.collectPatternBindingNames(
    pat: Pat,
    selfTypeName: String?,
    includeCtorInTupleStruct: Boolean,
    bindToScope: Boolean,
    out: MutableList<String>,
) {
    fun appendCtorPathSegments(path: Path) {
        if (!includeCtorInTupleStruct) return
        for (seg in path.segments.toList()) {
            val id = seg.ident.toString()
            if (id !in IGNORED_PATH_PREFIXES) {
                out += if (id.first().isUpperCase()) rustTypeIdentToKotlin(id) else rustValueIdentToKotlin(id)
            }
        }
    }
    when (pat) {
        is Pat.Ident -> {
            val raw = pat.ident.toString().removePrefix("r#")
            if (raw == "None" && !inspector.hasLocalNoneVariant) {
                out += "_"
            } else if (raw != "_") {
                out +=
                    when {
                        raw.first().isUpperCase() -> rustTypeIdentToKotlin(raw)
                        bindToScope -> bindScopedValueIdent(raw, pat.ident.span(), pat.mutability != null)
                        else -> rustValueIdentToKotlin(raw)
                    }
            }
            pat.subpat?.let { collectPatternBindingNames(it, selfTypeName, includeCtorInTupleStruct, bindToScope, out) }
        }
        is Pat.Wild, is Pat.Rest -> {}
        is Pat.Reference -> collectPatternBindingNames(pat.pat, selfTypeName, includeCtorInTupleStruct, bindToScope, out)
        is Pat.PatParen -> collectPatternBindingNames(pat.pat, selfTypeName, includeCtorInTupleStruct, bindToScope, out)
        is Pat.TypeAscription -> collectPatternBindingNames(pat.pat, selfTypeName, includeCtorInTupleStruct, bindToScope, out)
        is Pat.Guard -> collectPatternBindingNames(pat.pat, selfTypeName, includeCtorInTupleStruct, bindToScope, out)
        is Pat.Tuple -> {
            val elems = pat.elems.toList()
            if (elems.size >= 2) {
                val perElem =
                    elems.map { sub ->
                        mutableListOf<String>().also { collectPatternBindingNames(sub, selfTypeName, includeCtorInTupleStruct, bindToScope, it) }
                    }
                if (perElem.any { it.isNotEmpty() }) {
                    for (subOut in perElem) {
                        if (subOut.isEmpty()) out += "_" else out.addAll(subOut)
                    }
                }
            } else {
                elems.forEach { collectPatternBindingNames(it, selfTypeName, includeCtorInTupleStruct, bindToScope, out) }
            }
        }
        is Pat.TupleStruct -> {
            appendCtorPathSegments(pat.path)
            pat.elems.toList().forEach { collectPatternBindingNames(it, selfTypeName, includeCtorInTupleStruct, bindToScope, out) }
        }
        is Pat.Struct -> {
            appendCtorPathSegments(pat.path)
            pat.fields.toList().forEach { collectPatternBindingNames(it.pat, selfTypeName, includeCtorInTupleStruct, bindToScope, out) }
        }
        is Pat.Slice -> pat.elems.toList().forEach { collectPatternBindingNames(it, selfTypeName, includeCtorInTupleStruct, bindToScope, out) }
        is Pat.Path -> appendCtorPathSegments(pat.path)
        else -> {}
    }
}

private sealed class LocalBindingLowering {
    abstract fun tryRender(
        emitter: KotlinJ2KEmitter,
        local: Stmt.Local,
        indent: String,
        selfTypeName: String?,
        remainingStmts: List<Stmt>,
    ): String?

    companion object {
        private val STORAGE_RULES: List<LocalBindingLowering> =
            listOf(
                SlicePointerAliasLowering,
                MutListIterLocalLowering,
                AddressableLocalLowering,
                EscapingUnsafeCellLocalLowering,
                ScopedBorrowedPlaceLocalLowering,
            )

        fun tryLowerSpecialStorage(
            emitter: KotlinJ2KEmitter,
            local: Stmt.Local,
            indent: String,
            selfTypeName: String?,
            remainingStmts: List<Stmt>,
        ): String? = STORAGE_RULES.firstNotNullOfOrNull { it.tryRender(emitter, local, indent, selfTypeName, remainingStmts) }
    }
}

/** Lower `UnsafeCell::new(...)` / `Box::new(UnsafeCell::new(...))` locals whose `.get()` escapes as a native C pointer. */
private object EscapingUnsafeCellLocalLowering : LocalBindingLowering() {
    override fun tryRender(
        emitter: KotlinJ2KEmitter,
        local: Stmt.Local,
        indent: String,
        selfTypeName: String?,
        remainingStmts: List<Stmt>,
    ): String? {
        if (emitter.headerContext.rawAbiMode || local.init?.diverge != null) return null
        val binding = emitter.unwrapTransparentPat(local.pat) as? Pat.Ident ?: return null
        if (binding.byRef != null || binding.subpat != null) return null
        val init = local.init?.expr ?: return null
        val (cellInitExpr, isBox) = unwrapUnsafeCellNewCallExpr(init, emitter) ?: return null
        val raw = binding.ident.toString().removePrefix("r#")
        var structTargetSpec: EscapingUnsafeCellSpec? = null
        var dotGetCalled = false
        val scanner =
            object : Visit() {
                override fun visitExprMethodCall(e: Expr.MethodCall) {
                    if (e.method.toString().removePrefix("r#") == "get" && e.args.isEmpty() && emitter.singlePlainPathCleanIdent(e.receiver) == raw) {
                        dotGetCalled = true
                    }
                    super.visitExprMethodCall(e)
                }

                override fun visitExprStruct(e: Expr.Struct) {
                    if (structTargetSpec == null) {
                        val structKt =
                            e.path.lastIdentText()?.let {
                                if (it == "Self") selfTypeName?.headKotlinTypePath() else rustTypeIdentToKotlin(it)
                            }
                        if (structKt != null) {
                            val specs = emitter.escapingUnsafeCellFieldsForStruct(structKt)
                            for (fv in e.fields.toList()) {
                                val fName =
                                    when (val m = fv.member) {
                                        is Member.Named -> rustFieldIdentToKotlin(m.ident.toString())
                                        is Member.Unnamed -> tupleFieldPropertyName(m.index.index.toInt(), 1)
                                    }
                                if (emitter.singlePlainPathCleanIdent(fv.expr) == raw && fName in specs) {
                                    structTargetSpec = specs[fName]
                                    break
                                }
                            }
                        }
                    }
                    super.visitExprStruct(e)
                }
            }
        remainingStmts.forEach(scanner::visitStmt)
        if (!dotGetCalled && structTargetSpec == null) return null

        val explicitInnerSpec =
            (local.pat as? Pat.TypeAscription)
                ?.ty
                ?.let { ty -> unwrapBoxOrDirectUnsafeCellInner(ty, emitter)?.let { (inner, box) -> emitter.resolveEscapingUnsafeCellSpecForInnerSyn(inner, selfTypeName, isBoxWrapped = box) } }
        val inferredInitSpec =
            run {
                val initTy = emitter.inferExprRenderedType(cellInitExpr, selfTypeName)?.trim()
                val ptrLayout =
                    when {
                        initTy == null -> null
                        isMutRawPointerRenderedType(initTy) || initTy == "MutPtr" ->
                            "PrimitiveLayouts.mutPtrLayout(${emitter.activeCfgProfile.pointerWidth}L)"
                        isConstRawPointerRenderedType(initTy) || initTy == "ConstPtr" ->
                            "PrimitiveLayouts.constPtrLayout(${emitter.activeCfgProfile.pointerWidth}L)"
                        else -> emitter.resolveRenderedTypeLayoutExpr(initTy).takeIf { !it.startsWith("NativeHandleTypeLayout") }
                    }
                if (ptrLayout != null && initTy != null) {
                    EscapingUnsafeCellSpec(
                        innerSynType =
                            (local.pat as? Pat.TypeAscription)?.ty ?: SynType.Path(
                                null,
                                io.github.kotlinmania.syn.Path
                                    .from(
                                        io.github.kotlinmania.procmacro2.Ident
                                            .new("usize", init.span()),
                                    ),
                            ),
                        innerRenderedType = initTy,
                        layoutExpr = ptrLayout,
                        isBoxWrapped = isBox,
                    )
                } else {
                    null
                }
            }
        val spec = structTargetSpec ?: explicitInnerSpec ?: inferredInitSpec ?: return null

        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.AddressableLocal")
        if ("PrimitiveLayouts." in spec.layoutExpr) {
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.PrimitiveLayouts")
        }
        val prevTarget = emitter.currentExpectedParseTargetType
        emitter.currentExpectedParseTargetType = spec.innerRenderedType
        val renderedInitArg =
            try {
                emitter.renderExpr(cellInitExpr, indent, selfTypeName)
            } finally {
                emitter.currentExpectedParseTargetType = prevTarget
            }
        val (name, _) = emitter.renderLocalPattern(local.pat, selfTypeName, includeCtorInTupleStruct = false, bindToScope = true)
        emitter.currentTypedLocals = emitter.currentTypedLocals + (name to "AddressableLocal<${spec.innerRenderedType}>")
        return "${indent}val $name = AddressableLocal<${spec.innerRenderedType}>($renderedInitArg, ${spec.layoutExpr})"
    }
}

/** Keep a non-escaping pointer/reference alias attached to its source storage. */
private object ScopedBorrowedPlaceLocalLowering : LocalBindingLowering() {
    override fun tryRender(
        emitter: KotlinJ2KEmitter,
        local: Stmt.Local,
        indent: String,
        selfTypeName: String?,
        remainingStmts: List<Stmt>,
    ): String? {
        if (emitter.headerContext.rawAbiMode || local.init?.diverge != null) return null
        val binding = emitter.unwrapTransparentPat(local.pat) as? Pat.Ident ?: return null
        if (binding.mutability != null || binding.byRef != null || binding.subpat != null) return null
        val init = local.init?.expr ?: return null
        val projection = emitter.borrowedPlaceProjection(init, selfTypeName, addressArgument = true) ?: return null
        val raw = binding.ident.toString().removePrefix("r#")
        var dereferences = 0
        var escapes = false
        val visitor =
            object : Visit() {
                override fun visitExprUnary(e: Expr.Unary) {
                    if (e.op is UnOp.Deref && emitter.singlePlainPathCleanIdent(e.expr) == raw) {
                        dereferences++
                        return
                    }
                    super.visitExprUnary(e)
                }

                override fun visitExprPath(e: Expr.Path) {
                    if (e.qself == null && e.path.isIdent(raw)) escapes = true
                    super.visitExprPath(e)
                }

                override fun visitExprReference(e: Expr.Reference) {
                    if (raw in emitter.collectUsedRawIdentsInExpr(e.expr)) escapes = true
                    super.visitExprReference(e)
                }

                override fun visitExprRawAddr(e: Expr.RawAddr) {
                    if (raw in emitter.collectUsedRawIdentsInExpr(e.expr)) escapes = true
                    super.visitExprRawAddr(e)
                }

                override fun visitMacro(m: Macro) {
                    // Token-only macro arguments have not been resolved to expressions.
                    // Do not classify a hidden pointer use as a dereference.
                    if (RustTokenCursor.containsAnyIdentRecursive(m.tokens, setOf(raw))) escapes = true
                    super.visitMacro(m)
                }
            }
        remainingStmts.forEach(visitor::visitStmt)
        if (escapes) {
            val call = emitter.unwrapParenOrGroupExpr(init) as? Expr.MethodCall ?: return null
            val recvRendered = emitter.inferExprRenderedType(call.receiver, selfTypeName)?.removeSuffix("?")
            val ownerType = recvRendered?.simpleKotlinTypeName() ?: return null
            val handleType = emitter.mutablePlaceAccessorType(ownerType, call.method.toString()) ?: return null
            val (name, _) = emitter.renderLocalPattern(local.pat, selfTypeName, includeCtorInTupleStruct = false, bindToScope = true)
            emitter.currentTypedLocals = emitter.currentTypedLocals + (name to handleType)
            return "${indent}val $name = ${emitter.renderExpr(init, indent, selfTypeName)}"
        }
        if (dereferences == 0) return null
        val (receiver, fields) = projection
        val owner =
            "(${emitter.renderExpr(receiver, indent, selfTypeName)})" +
                fields.dropLast(1).joinToString("") { ".$it" }
        val (name, _) = emitter.renderLocalPattern(local.pat, selfTypeName, includeCtorInTupleStruct = false, bindToScope = true)
        emitter.currentBorrowedPlaceLocals = emitter.currentBorrowedPlaceLocals + name
        var valueType = emitter.inferExprRenderedType(receiver, selfTypeName)
        for (field in fields) {
            val ownerType = valueType?.removeSuffix("?")?.simpleKotlinTypeName()
            val fieldMap = emitter.inspector.structFieldSynTypesByType[ownerType]
            valueType = fieldMap?.get(field)?.let { emitter.renderType(it, ownerType) }
        }
        valueType?.let { emitter.currentTypedLocals = emitter.currentTypedLocals + (name to it) }
        return BorrowedPlacePropertyDelegateTemplate.renderWithCachedOwner(
            indent = indent,
            varName = name,
            ownerExpr = owner,
            leafField = fields.last(),
        )
    }
}

internal class AddressableLocalUsageScanner(
    private val emitter: KotlinJ2KEmitter,
    private val raw: String,
    private val selfTypeName: String?,
) : Visit() {
    var rawAddressTaken: Boolean = false
    var mutRefTaken: Boolean = false
    var asPtrMethodCalled: Boolean = false
    var scalarPtrCodecHint: String? = null
    var totalPathMentions: Int = 0
    var storageOnlyMentions: Int = 0
    var mentionedInMacro: Boolean = false
    var directReassigned: Boolean = false
    private var currentMatchScrutinee: Expr? = null

    private fun isSelfIdentPath(expr: Expr?): Boolean = emitter.singlePlainPathCleanIdent(expr) == raw

    /** Reads [stmts] up to the place where another local takes the name. */
    fun scan(stmts: List<Stmt>) {
        for (stmt in stmts) {
            visitStmt(stmt)
            if (stmt is Stmt.Local && patBindsRawIdent(stmt.pat, raw)) return
        }
    }

    override fun visitBlock(b: Block) = scan(b.stmts.toList())

    private fun tokenStreamContainsSelfIdent(stream: TokenStream): Boolean =
        RustTokenCursor.containsAnyIdentRecursive(stream, setOf(raw))

    private fun visitMacroArguments(macro: Macro) {
        if (!tokenStreamContainsSelfIdent(macro.tokens)) return
        mentionedInMacro = true
        for (argument in RustTokenCursor.splitMacroCommaArgsWithComparisonFallback(macro.tokens.clone())) {
            if (argument.isEmpty()) continue
            parse2(ExprParse::parse, TokenStream.fromTokenTrees(argument)).getOrNull()?.let(::visitExpr)
        }
    }

    override fun visitExprPath(e: Expr.Path) {
        if (e.qself == null && e.path.isIdent(raw)) totalPathMentions++
        super.visitExprPath(e)
    }

    override fun visitExprMacro(e: Expr.Macro) {
        visitMacroArguments(e.mac)
        super.visitExprMacro(e)
    }

    override fun visitStmtMacro(s: Stmt.MacroStmt) {
        visitMacroArguments(s.mac)
        super.visitStmtMacro(s)
    }

    override fun visitExprMatch(e: Expr.Match) {
        val prevScrutinee = currentMatchScrutinee
        val subj = emitter.unwrapParenOrGroupExpr(e.expr)
        if (subj is Expr.Reference && subj.mutability != null) {
            currentMatchScrutinee = subj
            if (isSelfIdentPath(subj.expr) && e.arms.any { emitter.matchArmMutatesTupleVariantBinding(it) }) {
                directReassigned = true
            }
        }
        super.visitExprMatch(e)
        currentMatchScrutinee = prevScrutinee
    }

    override fun visitExprAssign(e: Expr.Assign) {
        if (isSelfIdentPath(e.left)) directReassigned = true
        super.visitExprAssign(e)
    }

    override fun visitExprBinary(e: Expr.Binary) {
        if (emitter.isCompoundAssignOp(e.op) && isSelfIdentPath(e.left)) directReassigned = true
        super.visitExprBinary(e)
    }

    override fun visitExprReference(e: Expr.Reference) {
        if (e.mutability != null && e !== currentMatchScrutinee && isSelfIdentPath(e.expr)) {
            mutRefTaken = true
            storageOnlyMentions++
        }
        super.visitExprReference(e)
    }

    override fun visitExprCast(e: Expr.Cast) {
        val reference = emitter.unwrapParenOrGroupExpr(e.expr) as? Expr.Reference
        if (e.ty is SynType.Ptr && isSelfIdentPath(reference?.expr)) {
            rawAddressTaken = true
            if (reference?.mutability == null) storageOnlyMentions++
        }
        super.visitExprCast(e)
    }

    override fun visitExprMethodCall(e: Expr.MethodCall) {
        val unwrappedRecv = emitter.unwrapParenOrGroupExpr(e.receiver)
        val target = (unwrappedRecv as? Expr.Reference)?.expr ?: unwrappedRecv
        if (e.method.toString() in setOf("as_ptr", "as_mut_ptr") && e.args.isEmpty() && isSelfIdentPath(target)) {
            asPtrMethodCalled = true
            if (unwrappedRecv !is Expr.Reference || unwrappedRecv.mutability == null) storageOnlyMentions++
        }
        super.visitExprMethodCall(e)
    }

    override fun visitExprCall(e: Expr.Call) {
        val calleeLeaf = (e.func as? Expr.Path)?.path?.lastCleanIdent()
        val minVarargAddrIdx =
            when (calleeLeaf) {
                "ioctl", "fcntl" -> 2
                "syscall", "prctl" -> 1
                else -> Int.MAX_VALUE
            }
        for ((argIdx, argExpr) in e.args.toList().withIndex()) {
            val reference = emitter.unwrapParenOrGroupExpr(argExpr) as? Expr.Reference
            if (reference != null && isSelfIdentPath(reference.expr)) {
                val paramSyn = emitter.resolveCalleeExprParamSynType(e.func, argIdx, selfTypeName)
                val paramPtrKind = emitter.resolveCalleeExprPointerKind(e.func, argIdx, e.args.size, selfTypeName)
                val isPtrParam =
                    argIdx >= minVarargAddrIdx ||
                        paramSyn is SynType.Ptr ||
                        paramPtrKind != null
                if (isPtrParam) {
                    rawAddressTaken = true
                    if (paramSyn is SynType.Ptr) {
                        val pointeeIdent = unwrapSynType(paramSyn.elem).unqualifiedPath()?.lastCleanIdent()
                        if (pointeeIdent != null) {
                            val ptKind = emitter.resolveNumericKind(emitter.renderType(paramSyn.elem, selfTypeName))
                            scalarNumericCodecName(ptKind)?.let { scalarPtrCodecHint = it }
                        }
                    }
                    if (reference.mutability == null) storageOnlyMentions++
                }
            }
        }
        super.visitExprCall(e)
    }

    override fun visitLocal(l: Stmt.Local) {
        val ascriptionTy = (l.pat as? Pat.TypeAscription)?.ty?.let(::unwrapSynType)
        val initRef = l.init?.expr?.let(emitter::unwrapParenOrGroupExpr) as? Expr.Reference
        if (ascriptionTy is SynType.Ptr && initRef != null && isSelfIdentPath(initRef.expr)) {
            rawAddressTaken = true
            if (initRef.mutability == null) storageOnlyMentions++
        }
        super.visitLocal(l)
    }

    override fun visitExprRawAddr(e: Expr.RawAddr) {
        if (isSelfIdentPath(e.expr)) {
            rawAddressTaken = true
            storageOnlyMentions++
        }
        super.visitExprRawAddr(e)
    }
}

private fun KotlinJ2KEmitter.addressableLocalSourceType(
    local: Stmt.Local,
    selfTypeName: String?,
): SynType? {
    (local.pat as? Pat.TypeAscription)?.let { return it.ty }
    val init = local.init?.expr ?: return null
    val inferred = expressionTypes?.typeOf(init)
    // `{ let r = &mut r[..n]; r }` is a part of an array that has its own place already.
    if (((inferred as? SynType.Reference)?.elem ?: inferred) is SynType.Slice) return null
    sourceInitializerType(init)?.let { return it }
    if (isNumericLiteralOperand(init)) return null
    // What a function of the library gives, such as the `usize` of `size_of_val`.
    return inferExprRenderedType(init, selfTypeName)?.let(::resolveNumericKind)?.let { parseRustTypeOrNull(it.rustName) }
}

/** Address-taken locals share one allocation for direct accesses and escaping borrows. */
private object AddressableLocalLowering : LocalBindingLowering() {
    private val LITERAL_CODEC_TYPES: Map<String, String>
        get() = activeRules().map("literalCodecTypes")

    override fun tryRender(
        emitter: KotlinJ2KEmitter,
        local: Stmt.Local,
        indent: String,
        selfTypeName: String?,
        remainingStmts: List<Stmt>,
    ): String? {
        if (emitter.headerContext.rawAbiMode || local.init?.diverge != null) return null
        val binding = emitter.unwrapTransparentPat(local.pat) as? Pat.Ident ?: return null
        val raw = binding.ident.toString().removePrefix("r#")
        val usage = AddressableLocalUsageScanner(emitter, raw, selfTypeName).also { it.scan(remainingStmts) }
        if (!usage.rawAddressTaken && !usage.mutRefTaken && !usage.asPtrMethodCalled) return null

        val boundVarUsed = usage.mentionedInMacro || usage.totalPathMentions > usage.storageOnlyMentions
        val boundKeyword = if (usage.mentionedInMacro || usage.directReassigned) "var" else "val"
        val init =
            local.init?.expr ?: if (usage.rawAddressTaken) {
                error("Address-taken uninitialized local $raw needs definite-initialization storage lowering")
            } else {
                return null
            }
        val literal = (emitter.unwrapParenOrGroupExpr(init) as? Expr.Lit)?.lit
        val inferredUnsuffixedIntCodec =
            if (local.pat !is Pat.TypeAscription && literal is Lit.Int && literal.value.suffix().isEmpty()) {
                emitter
                    .inferUntypedLocalNumericKindFromRemainingStmts(local.pat, init, remainingStmts, selfTypeName)
                    ?.let(::scalarNumericCodecName)
            } else {
                null
            }
        val literalCodec =
            when (literal) {
                is Lit.Bool -> "BOOL"
                is Lit.Int ->
                    when (literal.value.suffix()) {
                        "" -> inferredUnsuffixedIntCodec ?: "I32"
                        "i32" -> "I32"
                        "u32" -> "U32"
                        "i8" -> "I8"
                        "u8" -> "U8"
                        "i16" -> "I16"
                        "u16" -> "U16"
                        "i64" -> "I64"
                        "u64" -> "U64"
                        "isize" -> "ISIZE"
                        "usize" -> "USIZE"
                        else -> null
                    }
                else -> null
            }
        val sourceType = if (inferredUnsuffixedIntCodec != null) null else emitter.addressableLocalSourceType(local, selfTypeName)
        val rawAddressTaken = usage.rawAddressTaken || (usage.asPtrMethodCalled && sourceType is SynType.Array)
        if (!rawAddressTaken && !usage.mutRefTaken) return null
        if (!rawAddressTaken && literalCodec == null && (sourceType == null || !emitter.shouldUseAddressBackedMutableReference(sourceType, selfTypeName))) {
            return null
        }

        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)

        fun unresolvedLayout(renderedTy: String): String {
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.NativeHandleTypeLayout")
            return "NativeHandleTypeLayout<$renderedTy>()"
        }

        val arrayElemRendered = if (sourceType is SynType.Array) emitter.renderType(sourceType.elem, selfTypeName) else null
        val arrayPrimFactory =
            if (sourceType is SynType.Array && arrayElemRendered != null) {
                emitter.primitiveArrayLayoutFactory(sourceType.elem, arrayElemRendered, emitter.activeCfgProfile.pointerWidth.toLong())
            } else {
                null
            }
        var arrayElementLayoutExpr: String? = null
        var codec =
            when {
                sourceType is SynType.Array && arrayPrimFactory != null -> ""
                sourceType is SynType.Array ->
                    if (!rawAddressTaken) {
                        null
                    } else {
                        val elemRendered = arrayElemRendered ?: emitter.renderType(sourceType.elem, selfTypeName)
                        arrayElementLayoutExpr = emitter.sourcePointerLayout(sourceType.elem, selfTypeName) ?: unresolvedLayout(elemRendered)
                        ""
                    }
                sourceType != null -> emitter.sourcePointerLayout(sourceType, selfTypeName)
                else ->
                    literalCodec?.let {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.PrimitiveLayouts")
                        "PrimitiveLayouts.$it"
                    }
            }
        if (codec == null) {
            val allowAddressBackedMutRef =
                usage.mutRefTaken && sourceType != null && emitter.shouldUseAddressBackedMutableReference(sourceType, selfTypeName)
            if (!rawAddressTaken && !allowAddressBackedMutRef) return null
            val fallbackRendered = sourceType?.let { emitter.renderType(it, selfTypeName) } ?: emitter.inferExprRenderedType(init, selfTypeName) ?: "Any?"
            val inferredNumericCodec =
                if (rawAddressTaken) {
                    when {
                        usage.scalarPtrCodecHint != null ->
                            "PrimitiveLayouts.${usage.scalarPtrCodecHint}"
                        else ->
                            scalarNumericCodecName(emitter.inferExprNumericKind(init, selfTypeName))?.let { "PrimitiveLayouts.$it" }
                    }
                } else {
                    null
                }
            codec =
                if (inferredNumericCodec != null) {
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.PrimitiveLayouts")
                    inferredNumericCodec
                } else {
                    emitter.resolveRenderedTypeLayoutExpr(fallbackRendered)
                }
        }
        val previousTarget = emitter.currentExpectedParseTargetType
        val type =
            sourceType?.let { emitter.renderType(it, selfTypeName) }
                ?: literalCodec?.let { LITERAL_CODEC_TYPES[it] }
                ?: emitter.inferExprRenderedType(init, selfTypeName)
                ?: "Any?"
        emitter.currentExpectedParseTargetType = type
        val rhs =
            try {
                emitter.renderTypedNumericInitializer(init, emitter.resolveNumericKind(type), indent, selfTypeName)
            } finally {
                emitter.currentExpectedParseTargetType = previousTarget
            }
        val (boundName, _) = emitter.renderLocalPattern(local.pat, selfTypeName, includeCtorInTupleStruct = false, bindToScope = true)
        val startPos = local.nonDrainingSpan().start()
        val storage = "localStorageL${startPos.line}C${startPos.column}"
        emitter.currentAddressableLocals = emitter.currentAddressableLocals + (boundName to storage)
        emitter.currentBlockUsesStackFrame = true
        emitter.recordLocalInferredType(boundName, type, init, rhs, selfTypeName, null, pat = local.pat)
        val storageDecl =
            if (sourceType is SynType.Array) {
                emitter.currentAddressableArrayElementTypes = emitter.currentAddressableArrayElementTypes + (boundName to sourceType.elem)
                val elemRendered = arrayElemRendered ?: emitter.renderType(sourceType.elem, selfTypeName)
                val elemLayout =
                    arrayElementLayoutExpr
                        ?: emitter.sourcePointerLayout(sourceType.elem, selfTypeName)
                        ?: emitter.resolveRenderedTypeLayoutExpr(elemRendered)
                val isNativeInit =
                    !emitter.headerContext.rawAbiMode &&
                        (
                            type.asKotlinRenderedType()?.simpleName in setOf("RustArray", "SliceRef", "SliceMut") ||
                                rhs.startsWith("RustArray.") ||
                                rhs.startsWith("SliceRef.") ||
                                rhs.startsWith("SliceMut.")
                        )
                val initSize = if (isNativeInit) "initSlice.len.toInt()" else "initSlice.size"
                val storageInit =
                    "($rhs).let { initSlice -> ${emitter.currentBlockStackFrameVar}.allocSlice($elemLayout, $initSize) { initSlice[it] } }"
                "${indent}val $storage = $storageInit"
            } else {
                emitter.currentStackMutRefLocals = emitter.currentStackMutRefLocals + (boundName to storage)
                "${indent}val $storage = ${emitter.currentBlockStackFrameVar}.alloc($codec, $rhs)"
            }
        return if (boundVarUsed && sourceType is SynType.Array) {
            val viewExpr =
                if (type.startsWith("MutableList<") || type.startsWith("List<")) {
                    "$storage.toMutableList()"
                } else {
                    storage
                }
            "$storageDecl\n${indent}$boundKeyword $boundName = $viewExpr"
        } else {
            storageDecl
        }
    }
}

private fun KotlinJ2KEmitter.bindDestructuringReceiverIfNeeded(
    rhs: String,
    isSimple: Boolean,
    rawPrefix: String,
    baseName: String,
    span: Span,
    indent: String,
    lines: MutableList<String>,
): String =
    if (isSimple) {
        rhs
    } else {
        val tmp = scopeBuilder.bindLocal(rawPrefix, baseName, span).kotlinName
        lines += "${indent}val $tmp = $rhs"
        tmp
    }

internal fun KotlinJ2KEmitter.renderStructDestructuringLocal(
    structPat: Pat.Struct,
    rhs: String,
    span: Span,
    indent: String,
    selfTypeName: String?,
): String {
    val structTypeName =
        structPat.path.lastIdentText()?.let {
            if (it == "Self") selfTypeName?.headKotlinTypePath() else rustTypeIdentToKotlin(it)
        }
    val isSimpleRhs =
        rhs.all { it.isLetterOrDigit() || it == '_' } ||
            (rhs.startsWith("this.") && rhs.removePrefix("this.").all { it.isLetterOrDigit() || it == '_' })
    val lines = mutableListOf<String>()
    val receiverVar = bindDestructuringReceiverIfNeeded(rhs, isSimpleRhs, "_struct", "structVal", span, indent, lines)
    for (fp in structPat.fields.toList()) {
        val fieldProp = renderMemberName(fp.member)
        val subPat = unwrapTransparentPat(fp.pat)
        if (subPat is Pat.Ident && subPat.subpat == null) {
            val raw = subPat.ident.toString().removePrefix("r#")
            if (raw != "_") {
                val isMut = subPat.mutability != null
                val kw = if (isMut) "var" else "val"
                val ktVar = bindScopedValueIdent(raw, subPat.ident.span(), isMut)
                if (structTypeName != null) {
                    val fieldTy =
                        inspector.structFieldSynTypesByType[structTypeName]?.get(fieldProp)?.let { renderType(it, selfTypeName) }
                            ?: headerContext.crateStructFieldTypes["$structTypeName.$fieldProp"]
                    if (fieldTy != null) {
                        currentTypedLocals = currentTypedLocals + (ktVar to fieldTy)
                        if (fieldTy.endsWith("?")) currentNullableLocals = currentNullableLocals + ktVar
                    }
                    if (fieldProp in inspector.vecFieldsByType[structTypeName].orEmpty()) {
                        currentVecLocals = currentVecLocals + ktVar
                    }
                    if (fieldProp in inspector.nullableFieldsByType[structTypeName].orEmpty()) {
                        currentNullableLocals = currentNullableLocals + ktVar
                    }
                }
                lines += "$indent$kw $ktVar = $receiverVar.$fieldProp"
            }
        } else {
            lines += extractMatchArmBindings(fp.pat, "$receiverVar.$fieldProp", indent, selfTypeName, bindToScope = true)
        }
    }
    return lines.joinToString("\n")
}

internal fun KotlinJ2KEmitter.renderTupleStructDestructuringLocal(
    pat: Pat.TupleStruct,
    initExpr: Expr?,
    rhs: String,
    span: Span,
    indent: String,
    selfTypeName: String?,
): String? {
    if (isOptionSomeTupleStructPat(pat) || coreResultVariantMatchInfo(pat) != null || controlFlowVariantMatchInfo(pat) != null) return null
    val elems = pat.elems.toList()
    val bindings = mutableListOf<Triple<Int, Pat.Ident, Boolean>>()
    for ((idx, elemPat) in elems.withIndex()) {
        if (elemPat is Pat.Rest || elemPat is Pat.Wild) continue
        val inner = unwrapTransparentPat(elemPat)
        if (inner is Pat.Wild) continue
        if (inner is Pat.Ident && inner.subpat == null) {
            if (inner.ident.toString().removePrefix("r#") == "_") continue
            bindings += Triple(idx, inner, isMutablePattern(elemPat))
        } else {
            return null
        }
    }
    val rhsTrimmed = rhs.trim()
    if (bindings.isEmpty()) return if (initExpr != null && !isSideEffectFreeExpr(initExpr)) "$indent$rhsTrimmed" else ""

    val rawPathLast = pat.path.lastIdentText()
    val structTypeName =
        if (pat.path.segments.size == 1 && rawPathLast == "Self" && selfTypeName != null) {
            selfTypeName.headKotlinTypePath()
        } else {
            renderPathAsType(pat.path, selfTypeName).headKotlinTypePath()
        }
    val unwrappedInit = initExpr?.let(::unwrapParenOrGroupExpr)
    val isMutBorrow =
        (unwrappedInit is Expr.Reference && unwrappedInit.mutability != null) ||
            (unwrappedInit is Expr.Path && unwrappedInit.qself == null && unwrappedInit.path.isIdent("self") && currentReceiverIsMutBorrow)
    val isSimpleRhs = KotlinTokenWalker(rhsTrimmed).isSingleSimpleIdentifierOrThis()
    val lines = mutableListOf<String>()
    val receiverVar = bindDestructuringReceiverIfNeeded(rhsTrimmed, isSimpleRhs, "_tupleStruct", "tupleStructVal", span, indent, lines)
    val arity = elems.size
    val initHead = initExpr?.let { inferExprRenderedType(it, selfTypeName)?.removeSuffix("?")?.trim()?.headKotlinTypePath() }
    val aliasedHead =
        structTypeName
            .substringBefore('.')
            .let { base -> inspector.typeAliasTargets[base]?.let { renderType(it, selfTypeName).headKotlinTypePath() } }
    val isAliasedControlFlowVariant =
        arity == 1 &&
            rawPathLast in setOf("Break", "Continue") &&
            (initHead == "ControlFlow" || aliasedHead == "ControlFlow")
    for ((idx, identPat, isMutBinding) in bindings) {
        val raw = identPat.ident.toString().removePrefix("r#")
        val fieldProp =
            if (isAliasedControlFlowVariant) {
                if (rawPathLast == "Break") "cfBreakValue()" else "cfContinueValue()"
            } else {
                tupleFieldPropertyName(idx, arity)
            }
        val fieldTy = if (isAliasedControlFlowVariant) null else resolveDeclaredOrCrateStructFieldType(structTypeName, fieldProp, selfTypeName)
        val ktVar = bindScopedValueIdent(raw, identPat.ident.span(), isMutBorrow || isMutBinding)
        if (fieldTy != null) {
            currentTypedLocals = currentTypedLocals + (ktVar to fieldTy)
            val parsedFieldTy = fieldTy.asKotlinRenderedType()
            val fieldHead = if (parsedFieldTy?.isNullable == true) "" else parsedFieldTy?.headPath.orEmpty()
            if (fieldHead == "Vec" && "Vec" !in inspector.declaredTypeNames) {
                currentVecLocals = currentVecLocals + ktVar
            } else if (fieldHead in setOf("MutableList", "ArrayList", "List")) {
                currentMutableListLocals = currentMutableListLocals + ktVar
            } else if (fieldHead in setOf("VecDeque", "ArrayDeque")) {
                currentDequeLocals = currentDequeLocals + ktVar
            }
        }
        if (isMutBorrow) {
            lines += BorrowedPlacePropertyDelegateTemplate.renderDirectReceiver(indent, ktVar, receiverVar, fieldProp)
            currentBorrowedPlaceLocals = currentBorrowedPlaceLocals + ktVar
        } else {
            val kw = if (isMutBinding) "var" else "val"
            lines += "$indent$kw $ktVar = $receiverVar.$fieldProp"
        }
    }
    return lines.joinToString("\n")
}

private fun KotlinJ2KEmitter.inferUntypedTaggedOptionLocalTargetFromRemainingStmts(
    pat: Pat,
    unwrappedInitExpr: Expr,
    remainingStmts: List<Stmt>,
    selfTypeName: String?,
): String? {
    if (hasDeclaredOptionEnum() || remainingStmts.isEmpty()) return null
    val isInitNone = isStdlibOptionNoneExpr(unwrappedInitExpr, inspector.hasLocalNoneVariant)
    val initSomeCall = isStdlibOptionSomeCallExpr(unwrappedInitExpr)
    val isInitSomeNone = initSomeCall != null && isStdlibOptionNoneExpr(initSomeCall.args[0], inspector.hasLocalNoneVariant)
    if (!isInitNone && !isInitSomeNone) return null
    val identPat = (unwrapTransparentPat(pat) as? Pat.Ident)?.takeIf { it.subpat == null } ?: return null
    val rawLocal = identPat.ident.toString().removePrefix("r#")
    if (rawLocal.isEmpty() || rawLocal == "_") return null

    var inferredTagged: String? = null
    val visitor =
        object : Visit() {
            override fun visitExprAssign(e: Expr.Assign) {
                if (inferredTagged == null && singlePlainPathCleanIdent(e.left) == rawLocal) {
                    val rhsTy = inferExprRenderedType(e.right, selfTypeName)?.trim()
                    if (isTaggedCoreOptionRenderedType(rhsTy)) {
                        val payload = taggedOptionPayloadType(rhsTy)
                        if (payload != null && payload !in setOf("Any?", "Nothing?", "Any", "Nothing")) {
                            inferredTagged = rhsTy
                            return
                        } else if (inferredTagged == null) {
                            inferredTagged = rhsTy
                        }
                    }
                }
                super.visitExprAssign(e)
            }

            override fun visitExprReturn(e: Expr.Return) {
                if (inferredTagged == null &&
                    e.expr != null &&
                    singlePlainPathCleanIdent(e.expr) == rawLocal &&
                    isTaggedCoreOptionRenderedType(currentEnclosingReturnRenderedType)
                ) {
                    inferredTagged = currentEnclosingReturnRenderedType
                    return
                }
                super.visitExprReturn(e)
            }
        }
    for (stmt in remainingStmts) {
        visitor.visitStmt(stmt)
        if (inferredTagged != null && taggedOptionPayloadType(inferredTagged) !in setOf(null, "Any?", "Nothing?")) {
            return inferredTagged
        }
    }
    if (inferredTagged == null) {
        val lastExec = remainingStmts.lastOrNull { it !is Stmt.ItemStmt } as? Stmt.ExprStmt
        if (lastExec != null &&
            lastExec.semiToken == null &&
            singlePlainPathCleanIdent(lastExec.expr) == rawLocal &&
            isTaggedCoreOptionRenderedType(currentEnclosingReturnRenderedType)
        ) {
            return currentEnclosingReturnRenderedType
        }
    }
    return inferredTagged
}

private fun KotlinJ2KEmitter.inferUntypedAsRefLocalTargetFromRemainingStmts(
    pat: Pat,
    unwrappedInitExpr: Expr,
    remainingStmts: List<Stmt>,
    selfTypeName: String?,
): String? {
    if (remainingStmts.isEmpty()) return null
    val retTarget = currentEnclosingReturnRenderedType?.removeSuffix("?")?.trim()
    if (retTarget.isNullOrEmpty() ||
        retTarget in setOf("Unit", "Any", "Nothing", "CVoid", "*") ||
        "->" in retTarget ||
        retTarget.startsWith("Result<") ||
        retTarget.startsWith("RustResult<") ||
        isTaggedCoreOptionRenderedType(currentEnclosingReturnRenderedType)
    ) {
        return null
    }
    fun unwrapAsRefCall(expr: Expr): Expr.MethodCall? {
        var cur: Expr = unwrapParenOrGroupExpr(expr)
        if (cur is Expr.MethodCall &&
            cur.method.toString().removePrefix("r#") in setOf("unwrap", "unwrap_unchecked", "expect", "unwrap_or", "unwrap_or_else", "unwrap_or_default")
        ) {
            cur = unwrapParenOrGroupExpr(cur.receiver)
        }
        val call = cur as? Expr.MethodCall ?: return null
        if (call.method.toString().removePrefix("r#") != "as_ref" || !call.args.isEmpty()) return null
        val recvTy = inferExprRenderedType(call.receiver, selfTypeName)?.trim() ?: return null
        val base = recvTy.headKotlinTypePath()
        return if (base in setOf("ConstPtr", "MutPtr", "NonNull") || rawPointerPointeeType(recvTy) != null) call else null
    }
    unwrapAsRefCall(unwrappedInitExpr) ?: return null
    val identPat = (unwrapTransparentPat(pat) as? Pat.Ident)?.takeIf { it.subpat == null } ?: return null
    val rawLocal = identPat.ident.toString().removePrefix("r#")
    if (rawLocal.isEmpty() || rawLocal == "_") return null

    var returnedLocal = false
    val visitor =
        object : Visit() {
            override fun visitExprReturn(e: Expr.Return) {
                if (!returnedLocal && e.expr != null && singlePlainPathCleanIdent(e.expr) == rawLocal) {
                    returnedLocal = true
                    return
                }
                super.visitExprReturn(e)
            }
        }
    for (stmt in remainingStmts) {
        visitor.visitStmt(stmt)
        if (returnedLocal) return retTarget
    }
    val lastExec = remainingStmts.lastOrNull { it !is Stmt.ItemStmt } as? Stmt.ExprStmt
    if (lastExec != null && lastExec.semiToken == null && singlePlainPathCleanIdent(lastExec.expr) == rawLocal) {
        return retTarget
    }
    return null
}

private val TRY_INTO_SCALAR_TARGETS: Set<String> =
    wordSet("Byte UByte Short UShort Int UInt Long ULong")

private fun KotlinJ2KEmitter.inferTryIntoScalarTargetFromRemainingStmts(
    pat: Pat,
    unwrappedInitExpr: Expr,
    remainingStmts: List<Stmt>,
    selfTypeName: String?,
): String? {
    if (remainingStmts.isEmpty()) return null
    val identPat = (unwrapTransparentPat(pat) as? Pat.Ident)?.takeIf { it.subpat == null } ?: return null
    val rawLocal = identPat.ident.toString().removePrefix("r#")
    if (rawLocal.isEmpty() || rawLocal == "_") return null

    fun hasTryIntoCall(expr: Expr): Boolean {
        var cur: Expr = unwrapParenOrGroupExpr(expr)
        while (true) {
            cur =
                when {
                    cur is Expr.Try -> unwrapParenOrGroupExpr(cur.expr)
                    cur is Expr.MethodCall -> {
                        val m = cur.method.toString().removePrefix("r#")
                        if (m == "try_into" && cur.args.isEmpty() && cur.turbofish == null) return true
                        if (m in setOf("map_err", "ok", "unwrap", "unwrap_unchecked", "expect")) {
                            unwrapParenOrGroupExpr(cur.receiver)
                        } else {
                            return false
                        }
                    }
                    else -> return false
                }
        }
    }

    if (!hasTryIntoCall(unwrappedInitExpr)) return null
    var matchedScalar: String? = null

    fun acceptCandidateType(rawTy: String?) {
        val clean = rawTy?.removeSuffix("?")?.removePrefix("kotlin.")?.trim() ?: return
        if (clean in TRY_INTO_SCALAR_TARGETS && matchedScalar == null) {
            matchedScalar = clean
        }
    }

    val visitor =
        object : ScopedBlockAstVisitor(skipNestedClosures = true) {
            override fun visitExprCall(e: Expr.Call) {
                if (matchedScalar == null) {
                    val callPath = (unwrapParenOrGroupExpr(e.func) as? Expr.Path)?.takeIf { it.qself == null }?.path
                    val segs =
                        callPath
                            ?.segments
                            ?.toList()
                            ?.mapNotNull {
                                it.ident
                                    .toString()
                                    .removePrefix("r#")
                                    .takeIf(String::isNotEmpty)
                            }.orEmpty()
                    val argList = e.args.toList()
                    argList.forEachIndexed { idx, arg ->
                        if (matchedScalar == null && singlePlainPathCleanIdent(arg) == rawLocal && segs.isNotEmpty()) {
                            val lastRaw = segs.last()
                            val varKt = rustTypeIdentToKotlin(lastRaw)
                            val ownerRaw = segs.getOrNull(segs.size - 2)
                            val ownerKt =
                                when (ownerRaw) {
                                    null -> null
                                    "Self" -> selfTypeName?.headKotlinTypePath()
                                    else -> rustTypeIdentToKotlin(ownerRaw)
                                }
                            val scopedVarKey = if (ownerKt != null) "$ownerKt.$varKt" else varKt
                            val varFieldTy =
                                inspector.enumVariantFieldTypes[scopedVarKey]?.getOrNull(idx)?.let { renderType(it, selfTypeName) }
                                    ?: inspector.enumVariantFieldTypes[varKt]?.getOrNull(idx)?.let { renderType(it, selfTypeName) }
                                    ?: scopedAbiKeysForRenderedType(scopedVarKey).firstNotNullOfOrNull { headerContext.crateEnumVariantTupleFieldTypes[it]?.getOrNull(idx) }
                                    ?: headerContext.crateEnumVariantTupleFieldTypes[scopedVarKey]?.getOrNull(idx)
                                    ?: headerContext.crateEnumVariantTupleFieldTypes[varKt]?.getOrNull(idx)
                            acceptCandidateType(varFieldTy)
                            if (matchedScalar == null) {
                                val fnKt = rustFunctionIdentToKotlin(lastRaw)
                                val arity = argList.size
                                val fnKeys =
                                    buildList {
                                        if (ownerKt != null) {
                                            scopedAbiKeysForRenderedType(ownerKt).forEach {
                                                add("$it.$fnKt#$arity")
                                                add("$it.$fnKt")
                                            }
                                            add("$ownerKt.$fnKt#$arity")
                                            add("$ownerKt.$fnKt")
                                        } else {
                                            scopedAbiKeysForRenderedType(fnKt).forEach {
                                                add("$it#$arity")
                                                add(it)
                                            }
                                            add("$fnKt#$arity")
                                            add(fnKt)
                                        }
                                    }
                                val paramTy = fnKeys.firstNotNullOfOrNull { headerContext.crateFnParamSimpleTypes[it]?.getOrNull(idx) }
                                acceptCandidateType(paramTy)
                            }
                        }
                    }
                }
                super.visitExprCall(e)
            }

            override fun visitExprStruct(e: Expr.Struct) {
                if (matchedScalar == null) {
                    val ownerKt =
                        e.path.lastIdentText()?.let { raw ->
                            if (raw == "Self") selfTypeName?.headKotlinTypePath() else rustTypeIdentToKotlin(raw)
                        }
                    if (ownerKt != null) {
                        val fieldCount = e.fields.len()
                        for (fv: FieldValue in e.fields.toList()) {
                            if (matchedScalar != null) break
                            if (singlePlainPathCleanIdent(fv.expr) != rawLocal) continue
                            val fieldName =
                                when (val m = fv.member) {
                                    is Member.Named -> rustFieldIdentToKotlin(m.ident.toString())
                                    is Member.Unnamed -> tupleFieldPropertyName(m.index.index.toInt(), fieldCount)
                                }
                            val fieldTy = resolveDeclaredOrCrateStructFieldType(ownerKt, fieldName, selfTypeName, fallbackDefaultValueField = true)
                            acceptCandidateType(fieldTy)
                        }
                    }
                }
                super.visitExprStruct(e)
            }
        }
    for (stmt in remainingStmts) {
        if (matchedScalar != null) break
        visitor.visitStmt(stmt)
    }
    return matchedScalar?.let { "Result<$it, *>" }
}

private fun KotlinJ2KEmitter.unwrapExternDispatchMacroExpr(expr: Expr): io.github.kotlinmania.syn.Macro? {
    var cur = unwrapParenOrGroupExpr(expr)
    while (cur is Expr.Unsafe || (cur is Expr.BlockExpr && cur.label == null && cur.block.stmts.size == 1)) {
        val block =
            when (cur) {
                is Expr.Unsafe -> cur.block
                else -> (cur as Expr.BlockExpr).block
            }
        val onlyStmt = block.stmts.singleOrNull() ?: return null
        cur =
            when (onlyStmt) {
                is Stmt.ExprStmt -> {
                    if (onlyStmt.semiToken != null) return null
                    unwrapParenOrGroupExpr(onlyStmt.expr)
                }
                is Stmt.MacroStmt -> {
                    if (onlyStmt.semiToken != null) return null
                    return onlyStmt.mac.takeIf { it.path.lastCleanIdent() in activeRules().exprExternDispatchMacroRulesByName }
                }
                else -> return null
            }
    }
    return (cur as? Expr.Macro)?.mac?.takeIf {
        it.path.lastCleanIdent() in activeRules().exprExternDispatchMacroRulesByName
    }
}

internal fun synTypeContainsInfer(ty: SynType): Boolean =
    when (ty) {
        is SynType.Infer -> true
        is SynType.Paren -> synTypeContainsInfer(ty.elem)
        is SynType.Group -> synTypeContainsInfer(ty.elem)
        is SynType.Reference -> synTypeContainsInfer(ty.elem)
        is SynType.Ptr -> synTypeContainsInfer(ty.elem)
        is SynType.Slice -> synTypeContainsInfer(ty.elem)
        is SynType.Array -> synTypeContainsInfer(ty.elem)
        is SynType.Tuple -> ty.elems.toList().any(::synTypeContainsInfer)
        is SynType.FnPtr ->
            ty.inputs.toList().any { synTypeContainsInfer(it.ty) } ||
                (ty.output as? ReturnType.TypeReturn)?.ty?.let(::synTypeContainsInfer) == true
        is SynType.Path ->
            ty.path.segments.toList().any { seg ->
                (seg.arguments as? PathArguments.AngleBracketed)
                    ?.args
                    ?.toList()
                    ?.any { arg -> arg is GenericArgument.TypeArg && synTypeContainsInfer(arg.type) } == true
            }
        else -> false
    }

private fun KotlinJ2KEmitter.collectIfBranchTuples(ifExpr: Expr.If): List<Pair<Map<String, SynType>, Expr.Tuple>> {
    val result = mutableListOf<Pair<Map<String, SynType>, Expr.Tuple>>()
    fun collectBlock(block: Block) {
        val stmts = block.stmts
        val tail = (stmts.lastOrNull() as? Stmt.ExprStmt)?.takeIf { it.semiToken == null }?.expr?.let(::unwrapParenOrGroupExpr)
        if (tail is Expr.Tuple) {
            val locals = linkedMapOf<String, SynType>()
            val prevSrc = currentSourceParameterTypes
            try {
                for (s in stmts.dropLast(1)) {
                    if (s is Stmt.Local) {
                        val raw = extractRawParamIdent(s.pat) ?: continue
                        val kt = scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw)
                        val syn =
                            (s.pat as? Pat.TypeAscription)?.ty?.takeUnless(::synTypeContainsInfer)
                                ?: s.init?.expr?.let(::sourceInitializerType)
                        if (syn != null) {
                            locals[kt] = syn
                            currentSourceParameterTypes = currentSourceParameterTypes + (kt to syn)
                        }
                    }
                }
            } finally {
                currentSourceParameterTypes = prevSrc
            }
            result += locals to tail
        }
    }
    var cur: Expr.If? = ifExpr
    while (cur != null) {
        collectBlock(cur.thenBranch)
        val elseBranch = cur.elseBranch?.expr?.let(::unwrapParenOrGroupExpr)
        when (elseBranch) {
            is Expr.If -> cur = elseBranch
            is Expr.BlockExpr -> {
                collectBlock(elseBranch.block)
                cur = null
            }
            else -> cur = null
        }
    }
    return result
}

private fun KotlinJ2KEmitter.inferBorrowedBufUninitArrayTarget(
    pat: Pat,
    remainingStmts: List<Stmt>,
    selfTypeName: String?,
): String? {
    val corePat = (pat as? Pat.TypeAscription)?.pat ?: pat
    val rawLocal = (unwrapTransparentPat(corePat) as? Pat.Ident)?.ident?.cleanIdent() ?: return null
    for (stmt in remainingStmts) {
        val nextLocal = stmt as? Stmt.Local ?: continue
        val targetAnn = extractLocalTypeAnnotation(nextLocal.pat, selfTypeName)?.removeSuffix("?")?.trim() ?: continue
        val parsed = targetAnn.asKotlinRenderedType() ?: continue
        if (parsed.simpleName != "BorrowedBuf") continue
        val initExpr = nextLocal.init?.expr ?: continue
        if (exprReferencesIdent(initExpr, rawLocal)) {
            val elem =
                parsed.typeArgs
                    .firstOrNull()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: "UByte"
            return "MutableList<MaybeUninit<$elem>>"
        }
    }
    return null
}

private fun KotlinJ2KEmitter.localPassedAsMutRefInStmts(
    rawLocal: String,
    remainingStmts: List<Stmt>,
): Boolean {
    var found = false
    val visitor =
        object : ScopedBlockAstVisitor(skipNestedClosures = false) {
            override fun visitExprReference(e: Expr.Reference) {
                if (!found && e.mutability != null && singlePlainPathCleanIdent(e.expr) == rawLocal) {
                    found = true
                    return
                }
                super.visitExprReference(e)
            }
        }
    for (stmt in remainingStmts) {
        if (found) break
        visitor.visitStmt(stmt)
    }
    return found
}

private fun KotlinJ2KEmitter.localUsesRangeStructApi(
    rawLocal: String,
    remainingStmts: List<Stmt>,
): Boolean {
    var found = false
    val visitor =
        object : ScopedBlockAstVisitor(skipNestedClosures = false) {
            override fun visitExprField(e: Expr.Field) {
                if (!found && singlePlainPathCleanIdent(e.base) == rawLocal) {
                    val memberName = (e.member as? Member.Named)?.ident?.cleanIdent()
                    if (memberName in setOf("start", "end")) {
                        found = true
                        return
                    }
                }
                super.visitExprField(e)
            }

            override fun visitExprMethodCall(e: Expr.MethodCall) {
                if (!found && singlePlainPathCleanIdent(e.receiver) == rawLocal) {
                    val m = e.method.cleanIdent()
                    if (m in setOf("clone", "start_bound", "end_bound")) {
                        found = true
                        return
                    }
                }
                super.visitExprMethodCall(e)
            }
        }
    for (stmt in remainingStmts) {
        if (found) break
        visitor.visitStmt(stmt)
    }
    return found
}

internal data class SlicePointerAlias(
    val sourceExpr: String,
    val elemRenderedType: String,
    val sourceIsMaybeUninit: Boolean,
    val currentIsMaybeUninit: Boolean,
    val isMutRefToSlice: Boolean,
)

internal data class SlicePtrCastTarget(
    val elemRenderedType: String,
    val isMaybeUninit: Boolean,
    val isMutRefToSlice: Boolean,
)

internal fun KotlinJ2KEmitter.parseSlicePtrCastTarget(ty: SynType, selfTypeName: String? = null): SlicePtrCastTarget? {
    val ptr = unwrapSynType(ty) as? SynType.Ptr ?: return null
    val ptrElem = unwrapSynType(ptr.elem)
    val (sliceSyn, isMutRefToSlice) =
        when (ptrElem) {
            is SynType.Slice -> ptrElem to false
            is SynType.Reference -> {
                val inner = unwrapSynType(ptrElem.elem)
                if (ptrElem.mutability != null && inner is SynType.Slice) inner to true else return null
            }
            else -> return null
        }
    val rawElem = unwrapSynType(sliceSyn.elem)
    val maybeUninitPath = (rawElem as? SynType.Path)?.takeIf { it.qself == null && it.path.lastCleanIdent() == "MaybeUninit" }
    val innerElemSyn =
        (
            maybeUninitPath
                ?.path
                ?.segments
                ?.toList()
                ?.lastOrNull()
                ?.arguments as? PathArguments.AngleBracketed
        )?.args
            ?.toList()
            ?.filterIsInstance<GenericArgument.TypeArg>()
            ?.singleOrNull()
            ?.type
    return if (innerElemSyn != null) {
        SlicePtrCastTarget(
            elemRenderedType = renderType(innerElemSyn, selfTypeName),
            isMaybeUninit = true,
            isMutRefToSlice = isMutRefToSlice,
        )
    } else {
        SlicePtrCastTarget(
            elemRenderedType = renderType(rawElem, selfTypeName),
            isMaybeUninit = false,
            isMutRefToSlice = isMutRefToSlice,
        )
    }
}

private fun KotlinJ2KEmitter.isUsedOnlyForSlicePtrCastOrDeref(
    rawIdent: String,
    remainingStmts: List<Stmt>,
): Boolean {
    var sawUse = false
    var invalidUse = false
    val allowedPaths = hashSetOf<Expr>()
    val visitor =
        object : ScopedBlockAstVisitor(skipNestedClosures = false) {
            override fun visitLocal(l: Stmt.Local) {
                val initExpr = l.init?.expr?.let(::unwrapParenOrGroupExpr)
                if (l.init?.diverge == null && initExpr is Expr.Cast) {
                    val inner = unwrapParenOrGroupExpr(initExpr.expr)
                    if (singlePlainPathCleanIdent(inner) == rawIdent && parseSlicePtrCastTarget(initExpr.ty) != null) {
                        allowedPaths += inner
                    }
                }
                super.visitLocal(l)
            }

            override fun visitExprReference(e: Expr.Reference) {
                if (e.mutability != null) {
                    val deref = unwrapParenOrGroupExpr(e.expr) as? Expr.Unary
                    if (deref?.op is UnOp.Deref) {
                        val target = unwrapParenOrGroupExpr(deref.expr)
                        val inner =
                            if (target is Expr.Cast && parseSlicePtrCastTarget(target.ty) != null) {
                                unwrapParenOrGroupExpr(target.expr)
                            } else {
                                target
                            }
                        if (singlePlainPathCleanIdent(inner) == rawIdent) {
                            allowedPaths += inner
                        }
                    }
                }
                super.visitExprReference(e)
            }

            override fun visitExprPath(e: Expr.Path) {
                if (e.qself == null && e.path.isIdent(rawIdent)) {
                    sawUse = true
                    if (e !in allowedPaths) {
                        invalidUse = true
                    }
                }
                super.visitExprPath(e)
            }
        }
    for (stmt in remainingStmts) {
        if (invalidUse) break
        visitor.visitStmt(stmt)
    }
    return sawUse && !invalidUse
}

private object SlicePointerAliasLowering : LocalBindingLowering() {
    override fun tryRender(
        emitter: KotlinJ2KEmitter,
        local: Stmt.Local,
        indent: String,
        selfTypeName: String?,
        remainingStmts: List<Stmt>,
    ): String? {
        if (emitter.headerContext.rawAbiMode || local.init?.diverge != null) return null
        val initExpr = local.init?.expr?.let(emitter::unwrapParenOrGroupExpr) ?: return null
        val rawPat = local.pat
        var patWithoutParens = rawPat
        while (patWithoutParens is Pat.PatParen) {
            patWithoutParens = patWithoutParens.pat
        }
        val typeAscription = patWithoutParens as? Pat.TypeAscription
        val identPat =
            when {
                typeAscription != null -> emitter.unwrapTransparentPat(typeAscription.pat) as? Pat.Ident
                else -> emitter.unwrapTransparentPat(rawPat) as? Pat.Ident
            } ?: return null
        if (identPat.subpat != null || identPat.byRef != null) return null
        val rawIdent = identPat.ident.cleanIdent()
        if (rawIdent == "_" || rawIdent.isEmpty()) return null

        // Case 2: let q = p as *mut [MaybeUninit<T>] (or *mut [T] / *mut &mut [...])
        if (initExpr is Expr.Cast) {
            val targetSpec = emitter.parseSlicePtrCastTarget(initExpr.ty, selfTypeName)
            val srcRaw = emitter.singlePlainPathCleanIdent(emitter.unwrapParenOrGroupExpr(initExpr.expr))
            val srcKt = srcRaw?.let { emitter.scopeBuilder.resolveLocalKotlinName(it) ?: rustValueIdentToKotlin(it) }
            val baseAlias = srcKt?.let { emitter.currentSlicePointerAliases[it] }
            if (targetSpec != null && baseAlias != null && emitter.isUsedOnlyForSlicePtrCastOrDeref(rawIdent, remainingStmts)) {
                val ktName = emitter.bindScopedValueIdent(rawIdent, identPat.ident.span(), mutable = identPat.mutability != null)
                emitter.currentSlicePointerAliases =
                    emitter.currentSlicePointerAliases + (ktName to baseAlias.copy(currentIsMaybeUninit = targetSpec.isMaybeUninit))
                return ""
            }
        }

        // Case 1: let p: *mut [T] = s (or *mut [MaybeUninit<T>] / *mut &mut [...])
        val ascribedSpec = typeAscription?.ty?.let { emitter.parseSlicePtrCastTarget(it, selfTypeName) } ?: return null
        if (!emitter.isUsedOnlyForSlicePtrCastOrDeref(rawIdent, remainingStmts)) return null
        val rhsTy = emitter.inferExprRenderedType(initExpr, selfTypeName)?.removeSuffix("?")?.trim()
        val renderedRhs = emitter.renderExpr(initExpr, indent, selfTypeName)
        val parsedRhs = rhsTy?.asKotlinRenderedType()
        val isMutRefToSlice = ascribedSpec.isMutRefToSlice || parsedRhs?.simpleName == "MutRef"
        val listParsed =
            if (isMutRefToSlice && parsedRhs?.simpleName == "MutRef") {
                parsedRhs.singleTypeArg
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.asKotlinRenderedType()
            } else {
                parsedRhs
            }
        val rhsElemTy = listParsed?.singleTypeArg?.removeSuffix("?")?.trim()
        val sourceIsMaybeUninit =
            rhsElemTy?.asKotlinRenderedType()?.simpleName == "MaybeUninit" ||
                (rhsTy == null && ascribedSpec.isMaybeUninit)
        val effectiveElemTy =
            if (sourceIsMaybeUninit) {
                rhsElemTy?.asKotlinRenderedType()?.singleTypeArg?.trim() ?: ascribedSpec.elemRenderedType
            } else {
                rhsElemTy ?: ascribedSpec.elemRenderedType
            }
        val ktName = emitter.bindScopedValueIdent(rawIdent, identPat.ident.span(), mutable = identPat.mutability != null)
        emitter.currentSlicePointerAliases =
            emitter.currentSlicePointerAliases + (
                ktName to
                    SlicePointerAlias(
                        sourceExpr = renderedRhs,
                        elemRenderedType = effectiveElemTy,
                        sourceIsMaybeUninit = sourceIsMaybeUninit,
                        currentIsMaybeUninit = ascribedSpec.isMaybeUninit,
                        isMutRefToSlice = isMutRefToSlice,
                    )
            )
        return ""
    }
}

private object MutListIterLocalLowering : LocalBindingLowering() {
    override fun tryRender(
        emitter: KotlinJ2KEmitter,
        local: Stmt.Local,
        indent: String,
        selfTypeName: String?,
        remainingStmts: List<Stmt>,
    ): String? {
        if (emitter.headerContext.rawAbiMode || local.init?.diverge != null) return null
        val identPat = emitter.unwrapTransparentPat(local.pat) as? Pat.Ident ?: return null
        if (identPat.subpat != null || identPat.byRef != null) return null
        val iterMutCall = emitter.unwrapParenOrGroupExpr(local.init?.expr ?: return null) as? Expr.MethodCall ?: return null
        if (iterMutCall.method.cleanIdent() != "iter_mut" || !iterMutCall.args.isEmpty() || iterMutCall.turbofish != null) return null
        val recvTy = emitter.inferExprRenderedType(iterMutCall.receiver, selfTypeName)?.removeSuffix("?")?.trim()
        val isMutRefToList =
            mutableReferencePointeeType(recvTy)?.removeSuffix("?")?.trim()?.let {
                it.startsWith("MutableList<") || it.startsWith("List<")
            } == true
        val isDirectMutList = recvTy?.startsWith("MutableList<") == true
        if (!isMutRefToList && !isDirectMutList) return null
        val rawIter = identPat.ident.cleanIdent()
        if (rawIter == "_" || rawIter.isEmpty()) return null
        if (!emitter.remainingStmtsContainIterElemDerefWrite(rawIter, remainingStmts)) return null
        val renderedRecv = emitter.renderExpr(iterMutCall.receiver, indent, selfTypeName)
        val recvAtom = if (emitter.isAtomicPostfixReceiver(iterMutCall.receiver, renderedRecv)) renderedRecv else "($renderedRecv)"
        val iterInit = if (isMutRefToList) "$recvAtom.read().listIterator()" else "$recvAtom.listIterator()"
        val ktIter = emitter.bindScopedValueIdent(rawIter, identPat.ident.span(), mutable = false)
        emitter.currentMutListIterLocals = emitter.currentMutListIterLocals + ktIter
        val elemTy =
            (if (isMutRefToList) mutableReferencePointeeType(recvTy) else recvTy)
                ?.asKotlinRenderedType()
                ?.singleTypeArg
                ?.trim()
        if (elemTy != null) {
            emitter.currentTypedLocals = emitter.currentTypedLocals + (ktIter to "MutableListIterator<$elemTy>")
        }
        return "${indent}val $ktIter = $iterInit"
    }
}

private fun KotlinJ2KEmitter.remainingStmtsContainIterElemDerefWrite(
    rawIter: String,
    remainingStmts: List<Stmt>,
): Boolean {
    val elemRaws = hashSetOf<String>()
    var foundWrite = false
    val visitor =
        object : ScopedBlockAstVisitor(skipNestedClosures = false) {
            override fun visitLocal(l: Stmt.Local) {
                val init = l.init?.expr
                if (init != null && exprExtractsFromIterNext(init, rawIter)) {
                    (l.pat as? Pat.Ident)?.ident?.cleanIdent()?.let { elemRaws += it }
                }
                super.visitLocal(l)
            }

            override fun visitExprAssign(e: Expr.Assign) {
                val lhs = e.left as? Expr.Unary
                if (lhs?.op is UnOp.Deref) {
                    val target = singlePlainPathCleanIdent(lhs.expr)
                    if (target != null && target in elemRaws) {
                        foundWrite = true
                        return
                    }
                }
                super.visitExprAssign(e)
            }
        }
    for (stmt in remainingStmts) {
        if (foundWrite) break
        visitor.visitStmt(stmt)
    }
    return foundWrite
}

private fun KotlinJ2KEmitter.exprExtractsFromIterNext(expr: Expr, rawIter: String? = null): Boolean {
    val u = unwrapExprParens(expr)
    if (u is Expr.MethodCall && u.method.cleanIdent() == "next" && u.args.isEmpty()) {
        return rawIter == null || singlePlainPathCleanIdent(u.receiver) == rawIter
    }
    if (u is Expr.Match) {
        return exprExtractsFromIterNext(u.expr, rawIter)
    }
    return false
}

private fun KotlinJ2KEmitter.extractMutIterNextSourceIdent(expr: Expr): String? {
    if (currentMutListIterLocals.isEmpty()) return null
    val u = unwrapParenOrGroupExpr(expr)
    val nextCall =
        when (u) {
            is Expr.Match -> unwrapParenOrGroupExpr(u.expr) as? Expr.MethodCall
            is Expr.MethodCall -> u
            else -> null
        } ?: return null
    if (nextCall.method.cleanIdent() != "next" || !nextCall.args.isEmpty()) return null
    val recvRaw = singlePlainPathCleanIdent(nextCall.receiver) ?: return null
    val recvKt = scopeBuilder.resolveLocalKotlinName(recvRaw) ?: rustValueIdentToKotlin(recvRaw)
    return recvKt.takeIf { it in currentMutListIterLocals }
}

internal fun KotlinJ2KEmitter.isStaticallyFalseCfgCondition(expr: Expr): Boolean =
    when (val u = unwrapParenOrGroupExpr(expr)) {
        is Expr.Macro ->
            u.mac.path.isIdent("cfg") &&
                run {
                    val tokens =
                        u.mac.tokens
                            .clone()
                            .toList()
                    evalCfgTriState(tokens, forRuntimeCfgMacro = true) == false
                }
        is Expr.Binary -> u.op is BinOp.And && isStaticallyFalseCfgCondition(u.left)
        else -> false
    }

internal fun KotlinJ2KEmitter.typeHasDropImplInScope(renderedType: String): Boolean {
    val simple =
        renderedType
            .removeSuffix("?")
            .trim()
            .headKotlinTypePath()
            .simpleKotlinTypeName()
    if (simple.isEmpty()) return false
    fun matchesDropImpl(item: Item): Boolean {
        val impl = item as? Item.Impl ?: return false
        if (impl.traitPath?.path?.lastCleanIdent() != "Drop") return false
        val selfHead =
            renderType(impl.selfType, null)
                .removeSuffix("?")
                .trim()
                .headKotlinTypePath()
                .simpleKotlinTypeName()
        return selfHead == simple
    }
    return activeLocalBlockItems.any(::matchesDropImpl) || file.items.any(::matchesDropImpl)
}
