package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.SynType

internal fun KotlinJ2KEmitter.rustManuallyDropPath(): String =
    "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.mem.manuallydrop.ManuallyDrop"

internal fun KotlinJ2KEmitter.resolveRustManuallyDropType(segments: List<String>): String? {
    val first = segments.firstOrNull() ?: return null
    if (segments.size > 1 && segments.last() != "ManuallyDrop") return null
    val binding = scopeBuilder.resolveModuleBinding(first)
    val kotlinPath = rustManuallyDropPath()
    if (segments.size == 1) {
        if (binding != null) return kotlinPath.takeIf { !binding.isModuleImport && binding.importedPath == kotlinPath }
        if (first != "ManuallyDrop" || first in inspector.declaredTypeNames || first in activeTypeParamNames) return null
        val leaves =
            buildList {
                for (use in (file.items.toList() + activeLocalBlockItems).filterIsInstance<Item.Use>()) {
                    if (!itemHasDocOnlyCfg(use)) collectUseLeaves(use.tree, emptyList(), this)
                }
            }
        return kotlinPath.takeIf {
            leaves.any { leaf -> leaf.segments.size > 1 && leaf.segments.last() == "*" && resolveRustManuallyDropType(leaf.segments.dropLast(1) + first) == kotlinPath }
        }
    }
    val core = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val std = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
    if (binding?.isModuleImport == true && segments.size == 2 && binding.importedPath in setOf("$core.mem", "$std.mem")) return kotlinPath
    if (segments.drop(1) != listOf("mem", "ManuallyDrop") || first in inspector.localInlineModuleNames) return null
    return when (first) {
        "std", "core" -> kotlinPath
        "crate" -> kotlinPath.takeIf { currentNamespacePrefix() in setOf(core, std) }
        else -> null
    }
}

internal fun KotlinJ2KEmitter.rustManuallyDropPayload(renderedType: String?): String? {
    val type = renderedType.asKotlinRenderedType() ?: return null
    if (type.headPath != rustManuallyDropPath() && dependencyNominalTypePath(type.headPath) != rustManuallyDropPath()) return null
    return type.singleTypeArg?.takeUnless { it == "*" }
}

internal fun KotlinJ2KEmitter.resolveRustManuallyDropConstructor(path: Expr.Path?): Pair<String, SynType?>? {
    val segments =
        path
            ?.takeIf { it.qself == null }
            ?.path
            ?.segments
            ?.toList() ?: return null
    if (segments.size < 2 || segments.last().cleanIdent() != "new") return null
    val owner = resolveRustManuallyDropType(segments.dropLast(1).map { it.cleanIdent() }) ?: return null
    val explicitArgs = segments[segments.lastIndex - 1].arguments as? PathArguments.AngleBracketed
    val payload = (explicitArgs?.args?.toList()?.singleOrNull() as? GenericArgument.TypeArg)?.type?.takeUnless { it is SynType.Infer }
    return owner to payload
}

internal val SIZED_TYPE_PROPERTY_NAMES: Set<String>
    get() = activeRules().words("sizedTypePropertyNames")

private val ALLOC_SINGLE_DEFAULT_GLOBAL_TYPES: Set<String>
    get() = activeRules().words("allocSingleDefaultGlobalTypes")

private val ALLOC_INTO_ITER_MODULE_HINTS: Set<String>
    get() = activeRules().words("allocIntoIterModuleHints")

private val STDLIB_CONST_PTR_FIRST_ARG_CALLS: Set<String>
    get() = activeRules().words("stdlibConstPtrFirstArgCalls")

private val STDLIB_CONST_PTR_TWO_ARG_CALLS: Set<String>
    get() = activeRules().words("stdlibConstPtrTwoArgCalls")

private val STDLIB_CONST_PTR_FIRST_ARG_METHODS: Set<String>
    get() = activeRules().words("stdlibConstPtrFirstArgMethods")

private object StdlibSpecialTypeCatalog {
    data class AtomicSpec(
        val ownerSimple: String,
        val rawPrim: String?,
        val ktValueType: String,
        val numericKind: NumericKind? = null,
        val storage: Pair<String, String>? = null,
    )

    private class AtomicTables(
        val byOwner: Map<String, AtomicSpec>,
        val byRawPrim: Map<String, AtomicSpec>,
        val storageByKtType: Map<String, Pair<String, String>>,
        val ownerByNonIntKtType: Map<String, String>,
    )

    val nonZeroByRawPrim: Map<String, String>
        get() = activeRules().map("nonZeroByRawPrim")

    val nonZeroByKtType: Map<String, String>
        get() = activeRules().map("nonZeroByKtType")

    private val atomicTablesMemo =
        RegistryMemo { reg ->
            val specs =
                reg.mappings("atomicSpecs").map { node ->
                    val alignType = node.optionalString("alignType")
                    val storageType = node.optionalString("storageType")
                    AtomicSpec(
                        ownerSimple = node.string("owner"),
                        rawPrim = node.optionalString("rawPrim"),
                        ktValueType = node.string("ktValueType"),
                        numericKind = node.optionalString("numericKind")?.let(NumericKind::valueOf),
                        storage = if (alignType != null && storageType != null) alignType to storageType else null,
                    )
                }
            AtomicTables(
                byOwner = specs.associateBy { it.ownerSimple },
                byRawPrim =
                    buildMap {
                        for (spec in specs) {
                            spec.rawPrim?.let { put(it, spec) }
                        }
                    },
                storageByKtType =
                    buildMap {
                        for (spec in specs) {
                            if (spec.storage != null && spec.ktValueType !in this) {
                                put(spec.ktValueType, spec.storage)
                            }
                        }
                        put("ConstPtr", "Align8" to "ConstPtr")
                    },
                ownerByNonIntKtType =
                    buildMap {
                        for (spec in specs) {
                            if (spec.ktValueType != "Int") put(spec.ktValueType, spec.ownerSimple)
                        }
                        put("ConstPtr", "AtomicPtr")
                    },
            )
        }

    val atomicByOwner: Map<String, AtomicSpec>
        get() = atomicTablesMemo.get().byOwner

    val atomicByRawPrim: Map<String, AtomicSpec>
        get() = atomicTablesMemo.get().byRawPrim

    val atomicStorageByKtType: Map<String, Pair<String, String>>
        get() = atomicTablesMemo.get().storageByKtType

    val atomicOwnerByNonIntKtType: Map<String, String>
        get() = atomicTablesMemo.get().ownerByNonIntKtType

    fun lookupNonZeroInner(rawPrim: String?, ktType: String?): String? =
        rawPrim?.let(nonZeroByRawPrim::get) ?: ktType?.let(nonZeroByKtType::get)
}

private fun SynType.singleCleanPathIdent(): String? =
    unwrapSynType(this).unqualifiedPath()?.singleSegment()?.cleanIdent()

/** True when a Result or ControlFlow scrutinee has an erased or unknown Kotlin type that still needs `<*, *>` casts. */
internal fun isUntypedTaggedSumScrutinee(
    renderedType: String?,
    isControlFlow: Boolean = false,
): Boolean {
    val clean = renderedType?.removeSuffix("?")?.trim() ?: return false
    if (clean == "Any" || clean == "RustAny" || clean == "*" || clean == "Nothing") return true
    if (clean.length == 1 && clean[0] in 'A'..'Z') return true
    val simpleBase = clean.simpleKotlinTypeName()
    return if (isControlFlow) simpleBase != "ControlFlow" else simpleBase != "Result" && simpleBase != "RustResult"
}

internal fun isUntypedResultScrutinee(renderedType: String?): Boolean =
    isUntypedTaggedSumScrutinee(renderedType, isControlFlow = false)

/** True when a rendered Result type argument can be emitted explicitly on `Result.Ok<T, E>` or `Result.Err<T, E>`. */
internal fun isUsableExplicitResultTypeArg(typeArg: String?): Boolean {
    val clean = typeArg?.trim() ?: return false
    if (clean.isEmpty() || clean == "*" || clean == "_") return false
    return !clean.contains("uninferred", ignoreCase = true) && !clean.contains("RustSelf")
}

/** Formats `<T, E>` for tagged `Result.Ok`/`Result.Err` constructors when both bounds are concrete and usable. */
internal fun buildExplicitResultTypeArgsSuffix(okArg: String?, errArg: String?): String =
    if (isUsableExplicitResultTypeArg(okArg) && isUsableExplicitResultTypeArg(errArg)) {
        "<${okArg!!.trim()}, ${errArg!!.trim()}>"
    } else {
        ""
    }

/** Emits a `core::mem::SizedTypeProperties` constant expression backed by a resolved `TypeLayout` dictionary. */
internal fun KotlinJ2KEmitter.renderSizedTypePropertyConst(
    ownerSynType: SynType,
    constName: String,
    selfTypeName: String?,
): String? {
    if (constName !in SIZED_TYPE_PROPERTY_NAMES) return null
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val layoutExpr = CoreIntrinsicLowering.resolveTypeLayoutExpression(ownerSynType, selfTypeName, this)
    val rawAbi = headerContext.rawAbiMode
    return when (constName) {
        "SIZE" -> if (rawAbi) "($layoutExpr).sizeBytes.toULong()" else "($layoutExpr).sizeBytes.toInt()"
        "ALIGN" -> if (rawAbi) "($layoutExpr).alignBytes.toULong()" else "($layoutExpr).alignBytes.toInt()"
        "ALIGNMENT" -> {
            val alignRef = bindOrQualifyResolvedCrossSymbol("$coreNs.mem.alignment.Alignment")
            "$alignRef.newUnchecked(($layoutExpr).alignBytes.toInt())"
        }
        "IS_ZST" -> "(($layoutExpr).sizeBytes == 0L)"
        "LAYOUT" -> {
            val layoutRef = bindOrQualifyResolvedCrossSymbol("$coreNs.alloc.layout.Layout")
            "$layoutRef.fromSizeAlignUnchecked(($layoutExpr).sizeBytes.toInt(), ($layoutExpr).alignBytes.toInt())"
        }
        "MAX_SLICE_LEN" ->
            if (rawAbi) {
                "(if (($layoutExpr).sizeBytes == 0L) ULong.MAX_VALUE else (Long.MAX_VALUE.toULong() / ($layoutExpr).sizeBytes.toULong()))"
            } else {
                "(if (($layoutExpr).sizeBytes == 0L) Int.MAX_VALUE else (Int.MAX_VALUE / ($layoutExpr).sizeBytes.toInt()))"
            }
        else -> null
    }
}

/** The place of the parameter that a default is. */
private val PARAMETER_BEFORE = Regex("\\$(\\d+)")

/** Appends omitted trailing default generic type arguments from cross-file crate scan metadata. */
internal fun KotlinJ2KEmitter.resolveCrateOwnerDefaultTypeArgs(
    simpleBase: String,
    existingArgs: List<String>,
): List<String>? {
    if (headerContext.crateOwnerDefaultTypeArgs.isEmpty()) return null
    val nsPrefix = currentNamespacePrefix()
    if ('.' in simpleBase && (nsPrefix == null || !simpleBase.startsWith("$nsPrefix."))) return null
    val boundPkg =
        importedSimpleNameToPkg[simpleBase]
            ?: scopeBuilder
                .resolveModuleBinding(simpleBase)
                ?.takeIf { !it.isModuleImport }
                ?.importedPath
                ?.substringBeforeLast('.', missingDelimiterValue = "")
                ?.takeIf { it.isNotEmpty() }
    if (boundPkg != null && nsPrefix != null && boundPkg != nsPrefix && !boundPkg.startsWith("$nsPrefix.")) {
        return null
    }
    val defaults =
        scopedAbiKeysForRenderedType(simpleBase).firstNotNullOfOrNull { headerContext.crateOwnerDefaultTypeArgs[it] }
            ?: boundPkg?.let { headerContext.crateOwnerDefaultTypeArgs["$it.$simpleBase"] }
            ?: headerContext.crateOwnerDefaultTypeArgs[simpleBase]?.takeIf {
                boundPkg == null ||
                    nsPrefix == null ||
                    headerContext.crateSymbolSubpackages[simpleBase].orEmpty().any { sub ->
                        val fq = if (sub.isEmpty()) nsPrefix else "$nsPrefix.$sub"
                        fq == boundPkg
                    }
            }
            ?: return null
    if (existingArgs.size >= defaults.size) return null
    val trailing = defaults.subList(existingArgs.size, defaults.size)
    if (trailing.any { it.isNullOrBlank() }) return null
    val allocNs = headerContext.crateNamespaces["alloc"]
    val resolvedTrailing =
        trailing.map { rawDef ->
            val def = rawDef!!.trim()
            if ('$' in def) {
                val places = PARAMETER_BEFORE.findAll(def).map { it.groupValues[1].toInt() }
                if (places.any { it >= existingArgs.size }) return null
                return@map PARAMETER_BEFORE.replace(def) { existingArgs[it.groupValues[1].toInt()] }
            }
            val head = def.simpleKotlinTypeName()
            if (head.length == 1 && head[0] in 'A'..'Z' && head !in activeTypeParamNames && head !in inspector.declaredTypeNames) {
                return null
            }
            if (head == "Global" && allocNs != null && "Global" !in inspector.declaredTypeNames) {
                bindOrQualifyResolvedCrossSymbol("$allocNs.alloc.Global")
            } else if (head.isNotEmpty() &&
                head[0].isUpperCase() &&
                head !in inspector.declaredTypeNames &&
                head !in importedSimpleNameToPkg &&
                head !in KOTLIN_STDLIB_SHADOWED_IMPORTS &&
                head !in activeTypeParamNames
            ) {
                val sub = resolveBestSubpackageForSymbol(head)
                if (sub != null && nsPrefix != null) {
                    val fq = if (sub.isEmpty()) "$nsPrefix.$head" else "$nsPrefix.$sub.$head"
                    val bound = bindOrQualifyResolvedCrossSymbol(fq)
                    if (def == head) bound else def
                } else {
                    tryRegisterExternalStdSymbolImport(head)
                    def
                }
            } else {
                def
            }
        }
    return existingArgs + resolvedTrailing
}

/** Appends omitted trailing default generic type arguments from local AST declarations and stdlib `core`/`alloc` defaults. */
internal fun KotlinJ2KEmitter.appendStdlibDefaultTypeArgsIfNeeded(
    baseName: String,
    rawName: String,
    rawSegNames: List<String>,
    existingArgs: List<String>,
    selfTypeName: String?,
): List<String> {
    val simpleBase = baseName.substringAfterLast('.')
    val astDefaultSpecs = inspector.typeDefaultArgsByType[simpleBase] ?: inspector.typeDefaultArgsByType[rawName]
    if (astDefaultSpecs != null && existingArgs.size < astDefaultSpecs.size && rawSegNames.size <= 1) {
        val appended = existingArgs.toMutableList()
        val subs = linkedMapOf<String, String>()
        astDefaultSpecs.forEachIndexed { idx, (paramKt, _) ->
            appended.getOrNull(idx)?.let { subs[paramKt] = it }
        }
        for (idx in existingArgs.size until astDefaultSpecs.size) {
            val defSyn = astDefaultSpecs[idx].second ?: break
            val segIdent = unwrapSynType(defSyn).unqualifiedPath()?.singleSegment()?.identText()
            val renderedDef = segIdent?.let { subs[rustTypeIdentToKotlin(it)] } ?: renderType(defSyn, selfTypeName)
            appended += renderedDef
            subs[astDefaultSpecs[idx].first] = renderedDef
        }
        return appended
    }
    val nsForBase = currentNamespacePrefix()
    val isExplicitExternalBase =
        ('.' in baseName && nsForBase != null && !baseName.startsWith("$nsForBase.")) ||
            (rawSegNames.size >= 2 && rawSegNames.first().removePrefix("r#").let { r -> r != "crate" && r != "self" && r != "super" && (r in headerContext.crateNamespaces || r in STDLIB_CRATE_ROOTS) })
    if (!isExplicitExternalBase) {
        val qualifiedInCrate = baseName.takeIf { nsForBase != null && it.startsWith("$nsForBase.") }
        resolveCrateOwnerDefaultTypeArgs(qualifiedInCrate ?: simpleBase, existingArgs)?.let { return it }
    }
    if (headerContext.rawAbiMode) return existingArgs
    if (simpleBase == "ControlFlow" && existingArgs.size == 1 && ("ControlFlow" !in inspector.declaredTypeNames || rawSegNames.size >= 2)) {
        return existingArgs + "Unit"
    }
    val allocNs = headerContext.crateNamespaces["alloc"] ?: return existingArgs
    val inAllocCrate = headerContext.packageName?.startsWith("$allocNs.") == true || headerContext.packageName == allocNs
    val fromAllocOrExternal = simpleBase !in inspector.declaredTypeNames || inAllocCrate || rawSegNames.firstOrNull() in setOf("alloc", "std")
    if (!fromAllocOrExternal) return existingArgs
    val needsGlobalDefault =
        when {
            existingArgs.size == 1 && simpleBase in ALLOC_SINGLE_DEFAULT_GLOBAL_TYPES -> true
            existingArgs.size == 1 &&
                simpleBase == "Weak" &&
                (rawName !in inspector.declaredTypeNames || rawSegNames.any { it in setOf("sync", "rc", "rcs", "alloc") }) -> true
            existingArgs.size == 1 &&
                simpleBase == "IntoIter" &&
                (
                    rawSegNames.any { it in ALLOC_INTO_ITER_MODULE_HINTS } ||
                        importedSimpleNameToPkg[simpleBase]?.let {
                            it.startsWith("$allocNs.vec.") || it.startsWith("$allocNs.collections.vecdeque.")
                        } == true
                ) -> true
            else -> false
        }
    if (!needsGlobalDefault) return existingArgs
    val globalRef = if ("Global" in inspector.declaredTypeNames) "Global" else bindOrQualifyResolvedCrossSymbol("$allocNs.alloc.Global")
    return existingArgs + globalRef
}

/** Resolves cross-module hidden associated generic arguments for `core::num::NonZero` and `core::sync::atomic::Atomic`. */
internal fun KotlinJ2KEmitter.resolveStdlibAssociatedArgs(
    baseName: String,
    rawFirstArgSyn: SynType?,
    renderedFirstArg: String?,
): List<String> {
    val simpleBase = baseName.substringAfterLast('.')
    if (simpleBase != "NonZero" && simpleBase != "Atomic") return emptyList()
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val rawPrimIdent = rawFirstArgSyn?.singleCleanPathIdent()
    val cleanRendered = renderedFirstArg?.removeSuffix("?")?.trim()
    if (simpleBase == "NonZero") {
        val innerSimple = StdlibSpecialTypeCatalog.lookupNonZeroInner(rawPrimIdent, cleanRendered) ?: return emptyList()
        return listOf(bindOrQualifyResolvedCrossSymbol("$coreNs.num.nichetypes.$innerSimple"))
    }
    val storageSpec =
        rawPrimIdent?.let { StdlibSpecialTypeCatalog.atomicByRawPrim[it]?.storage }
            ?: (rawFirstArgSyn?.let(::unwrapSynType) as? SynType.Ptr)?.let {
                "Align8" to if (cleanRendered == "ConstPtr") "ConstPtr" else "MutPtr"
            }
            ?: cleanRendered?.let(StdlibSpecialTypeCatalog.atomicStorageByKtType::get)
            ?: return emptyList()
    val alignRef = bindOrQualifyResolvedCrossSymbol("$coreNs.sync.atomic.${storageSpec.first}")
    return listOf("$alignRef<${storageSpec.second}>")
}

/** Infers explicit `<NonZeroInner, T>` type arguments for `NonZero.new` and `NonZero.newUnchecked` when omitted at call sites. */
internal fun KotlinJ2KEmitter.resolveNonZeroNewExplicitTypeArgs(
    calleeTail: String,
    args: List<Expr>,
    selfTypeName: String?,
    calleePath: Expr.Path? = null,
): Pair<String, String>? {
    if (calleeTail !in setOf("NonZero.new", "NonZero.newUnchecked") || args.size != 1) return null
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    fun qualifyInner(innerSimple: String): String =
        if (innerSimple in inspector.declaredTypeNames) {
            innerSimple
        } else {
            bindOrQualifyResolvedCrossSymbol("$coreNs.num.nichetypes.$innerSimple")
        }
    if (calleePath != null) {
        val segs = calleePath.path.segments.toList()
        if (segs.size >= 2) {
            val ownerTypeArg =
                (segs[segs.size - 2].arguments as? PathArguments.AngleBracketed)
                    ?.args
                    ?.toList()
                    ?.filterIsInstance<GenericArgument.TypeArg>()
                    ?.singleOrNull()
                    ?.type
                    ?.takeIf { it !is SynType.Infer }
            if (ownerTypeArg != null) {
                val rawPrim = ownerTypeArg.singleCleanPathIdent()
                val renderedPrim = renderType(ownerTypeArg, selfTypeName).removeSuffix("?").trim()
                val explicitInner = StdlibSpecialTypeCatalog.lookupNonZeroInner(rawPrim, renderedPrim)
                if (explicitInner != null) {
                    return qualifyInner(explicitInner) to renderedPrim
                }
            }
        }
    }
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
        return hintParsed
    }
    if ("NonZeroInner" in currentTraitAssocParamNames) {
        val tArg = inferExprRenderedType(args[0], selfTypeName).asKotlinRenderedType()?.nonNullText ?: "T"
        return "NonZeroInner" to tArg
    }
    fun extractSourcePrimSynType(expr: Expr): SynType? =
        when (val unwrapped = unwrapParenOrGroupExpr(expr)) {
            is Expr.Field -> {
                val ownerSimple =
                    inferExprRenderedType(unwrapped.base, selfTypeName).asKotlinRenderedType()?.simpleName
                        ?: selfTypeName.asKotlinRenderedType()?.simpleName
                val fieldsByName = ownerSimple?.let { inspector.structFieldSynTypesByType[it] }
                val candidateNames =
                    when (val mem = unwrapped.member) {
                        is Member.Named -> listOf(rustFieldIdentToKotlin(mem.ident.toString()))
                        is Member.Unnamed -> {
                            val idx = mem.index.index.toInt()
                            val arity = ownerSimple?.let { inspector.tupleStructArityByType[it] } ?: 1
                            listOf(tupleFieldPropertyName(idx, arity), "value", "field$idx")
                        }
                    }
                candidateNames.firstNotNullOfOrNull { fieldsByName?.get(it) }
            }
            is Expr.Path ->
                if (unwrapped.qself == null && unwrapped.path.segments.len() == 1) {
                    val raw = unwrapped.path.firstCleanIdent()
                    val ktLocal = raw?.let { scopeBuilder.resolveLocalKotlinName(it) ?: rustValueIdentToKotlin(it) }
                    ktLocal?.let { currentSourceParameterTypes[it] } ?: raw?.let { currentSourceParameterTypes[it] }
                } else {
                    null
                }
            is Expr.Cast -> unwrapped.ty
            is Expr.Binary -> extractSourcePrimSynType(unwrapped.left) ?: extractSourcePrimSynType(unwrapped.right)
            else -> null
        }
    val argSynPrim = extractSourcePrimSynType(args[0])
    val rawFieldIdent = argSynPrim?.singleCleanPathIdent()
    val inferredArg =
        inferExprRenderedType(args[0], selfTypeName)?.removeSuffix("?")?.trim()
            ?: argSynPrim?.let { renderType(it, selfTypeName).removeSuffix("?").trim() }
    val innerSimple = StdlibSpecialTypeCatalog.lookupNonZeroInner(rawFieldIdent, inferredArg) ?: return null
    return qualifyInner(innerSimple) to (inferredArg ?: "Int")
}

/** Resolves cross-crate verified zero-arg unit structs that do not appear in single-file `inspector.unitStructNames`. */
internal fun KotlinJ2KEmitter.resolveStdlibUnitStructValueExpr(rawSegNames: List<String>): String? {
    val leaf = rawSegNames.lastOrNull()?.removePrefix("r#") ?: return null
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val fq =
        activeRules().map("stdlibCoreUnitStructs")[leaf]?.let { "$coreNs.$it" }
            ?: when (leaf) {
                "Global" -> headerContext.crateNamespaces["alloc"]?.let { "$it.alloc.Global" }
                "System" -> headerContext.crateNamespaces["std"]?.let { "$it.alloc.System" }
                "Error" ->
                    if (rawSegNames.size >= 2 && rawSegNames[rawSegNames.lastIndex - 1].removePrefix("r#") == "fmt") {
                        "$coreNs.fmt.Error"
                    } else {
                        null
                    }
                else -> null
            } ?: return null
    return "${bindOrQualifyResolvedCrossSymbol(fq)}()"
}

/** True when a call argument expects `ConstPtr` (either from resolved callee AST `*const T` or known `core::ptr` API). */
internal fun isStdlibConstPtrCallParam(rawSegs: List<String>, paramSyn: SynType?, argIdx: Int): Boolean {
    val unwrapped = paramSyn?.let(::unwrapSynType)
    if (unwrapped is SynType.Ptr && unwrapped.mutability is PointerMutability.Const) return true
    val leaf = rawSegs.lastOrNull() ?: return false
    val qualKey = if (rawSegs.size >= 2) "${rawSegs[rawSegs.lastIndex - 1]}::$leaf" else leaf
    if (qualKey in STDLIB_CONST_PTR_TWO_ARG_CALLS) return argIdx == 0 || argIdx == 1
    return argIdx == 0 &&
        (
            qualKey in STDLIB_CONST_PTR_FIRST_ARG_CALLS ||
                (rawSegs.getOrNull(rawSegs.lastIndex - 1) == "ptr" && leaf in STDLIB_CONST_PTR_FIRST_ARG_CALLS)
        )
}

private val STDLIB_MUT_PTR_FIRST_ARG_CALLS =
    setOf(
        "write",
        "write_unaligned",
        "write_volatile",
        "write_bytes",
        "replace",
        "drop_in_place",
    )

private val STDLIB_MUT_PTR_TWO_ARG_CALLS =
    setOf(
        "swap",
        "swap_nonoverlapping",
    )

internal fun isStdlibMutPtrCallParam(rawSegs: List<String>, paramSyn: SynType?, argIdx: Int): Boolean {
    val unwrapped = paramSyn?.let(::unwrapSynType)
    if (unwrapped is SynType.Ptr && unwrapped.mutability is PointerMutability.Mut) return true
    val leaf = rawSegs.lastOrNull() ?: return false
    val isPtrQual = rawSegs.getOrNull(rawSegs.lastIndex - 1) == "ptr"
    if (isPtrQual && leaf in STDLIB_MUT_PTR_TWO_ARG_CALLS) return argIdx == 0 || argIdx == 1
    if (isPtrQual && leaf in setOf("copy", "copy_nonoverlapping")) return argIdx == 1
    return argIdx == 0 && (isPtrQual && leaf in STDLIB_MUT_PTR_FIRST_ARG_CALLS)
}

/** True when a raw pointer method parameter expects `ConstPtr`. */
internal fun isStdlibConstPtrMethodParam(rawMethod: String, paramSyn: SynType?, argIdx: Int): Boolean {
    val unwrapped = paramSyn?.let(::unwrapSynType)
    if (unwrapped is SynType.Ptr && unwrapped.mutability is PointerMutability.Const) return true
    return argIdx == 0 && rawMethod in STDLIB_CONST_PTR_FIRST_ARG_METHODS
}

/** Coerces a rendered `MutPtr` expression to `ConstPtr` using `asConstPtr()`. */
internal fun coerceMutPtrArgToConstPtr(renderedArg: String, inferredArgType: String?): String {
    val clean = inferredArgType?.headKotlinTypePath() ?: return renderedArg
    if (clean != "MutPtr" && !clean.endsWith(".MutPtr")) return renderedArg
    val trimmed = renderedArg.trim()
    if (trimmed.endsWith(".asConstPtr()") || trimmed.startsWith("ConstPtr(")) return renderedArg
    return "($trimmed).asConstPtr()"
}

internal fun resolveConcreteStdlibAtomicSimpleName(
    rawFirstArgSyn: SynType?,
    renderedFirstArg: String?,
): String? {
    val unwrapped = rawFirstArgSyn?.let(::unwrapSynType)
    if (unwrapped is SynType.Ptr) return "AtomicPtr"
    val rawPrimIdent = rawFirstArgSyn?.singleCleanPathIdent()
    StdlibSpecialTypeCatalog.atomicByRawPrim[rawPrimIdent]?.let { return it.ownerSimple }
    val cleanRendered = renderedFirstArg?.removeSuffix("?")?.trim() ?: return null
    if (cleanRendered == "Int") return if (rawPrimIdent == null) "AtomicUsize" else null
    return StdlibSpecialTypeCatalog.atomicOwnerByNonIntKtType[cleanRendered]
}

internal fun atomicOwnerValueRenderedType(ownerSimple: String): String? =
    StdlibSpecialTypeCatalog.atomicByOwner[ownerSimple]?.ktValueType

internal fun atomicOwnerValueNumericKind(ownerSimple: String): NumericKind? =
    StdlibSpecialTypeCatalog.atomicByOwner[ownerSimple]?.numericKind
