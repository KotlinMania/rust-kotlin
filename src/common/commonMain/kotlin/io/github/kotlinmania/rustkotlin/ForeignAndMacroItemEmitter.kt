package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.rustkotlin.reused.starlark.AssignCount
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.ForeignItem
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.StaticMutability
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.Visibility
import io.github.kotlinmania.syn.span

internal fun KotlinJ2KEmitter.allocateTopLevelTestSuiteClassName(
    candidate: String,
    scopeSignatures: MutableMap<String, Int>,
): String {
    var resolved = candidate
    var suffix = 2
    while (resolved in inspector.declaredTypeNames ||
        "type:$resolved" in scopeSignatures ||
        resolved in scopeSignatures
    ) {
        resolved = "$candidate$suffix"
        suffix++
    }
    scopeSignatures["type:$resolved"] = 1
    scopeSignatures[resolved] = 1
    return resolved
}

internal fun KotlinJ2KEmitter.resolveModTestSuiteCandidateName(): String {
    val fileTestBase = headerContext.testClassName
    val nonGenericSegs =
        currentModPathPrefix.filterNot {
            val lower = it.lowercase()
            lower == "test" || lower == "tests"
        }
    if (fileTestBase != null) {
        if (nonGenericSegs.isEmpty()) return fileTestBase
        val suffixKind = if (fileTestBase.endsWith("InlineTests")) "InlineTests" else "Tests"
        val stem = fileTestBase.removeSuffix("InlineTests").removeSuffix("Tests").ifEmpty { fileTestBase }
        val modSuffix = nonGenericSegs.joinToString("") { rustTypeIdentToKotlin(it) }
        return "$stem$modSuffix$suffixKind"
    }
    if (nonGenericSegs.isEmpty()) return "InlineTests"
    return nonGenericSegs.joinToString("") { rustTypeIdentToKotlin(it) } + "Tests"
}

internal fun KotlinJ2KEmitter.isTraitDeclaredOnlyInPrivateInlineMod(traitKt: String): Boolean {
    if (file.items.any { it is Item.Trait && !itemHasDocOnlyCfg(it) && rustTypeIdentToKotlin(it.ident.cleanIdent()) == traitKt }) {
        return false
    }
    var foundInPrivateMod = false
    for (top in file.items) {
        if (top is Item.Mod && top.vis !is Visibility.Public && top.content is ModContent.Inline && !itemHasDocOnlyCfg(top)) {
            val inlineItems = (top.content as ModContent.Inline).items
            if (inlineItems.any { it is Item.Trait && !itemHasDocOnlyCfg(it) && rustTypeIdentToKotlin(it.ident.cleanIdent()) == traitKt }) {
                foundInPrivateMod = true
            }
        }
        if (top is Item.Use && top.vis is Visibility.Public && !itemHasDocOnlyCfg(top)) {
            val reexported =
                moduleUseLeaves(top).any { leaf ->
                    val sym = (leaf.alias ?: leaf.segments.last()).removePrefix("r#")
                    sym != "*" && rustTypeIdentToKotlin(sym) == traitKt
                }
            if (reexported) return false
        }
    }
    return foundInPrivateMod
}

private fun Item.isDataType(): Boolean = this is Item.Struct || this is Item.Enum || this is Item.Union

/** The items of the inline module of this file at [path]. */
private fun KotlinJ2KEmitter.itemsInModule(path: List<String>): List<Item> =
    path.fold(file.items.toList()) { items, name ->
        items
            .filterIsInstance<Item.Mod>()
            .filter { it.ident.cleanIdent() == name }
            .flatMap { (it.content as? ModContent.Inline)?.items.orEmpty() }
    }

/**
 * The implementations that the module around [item] writes for a type that [item] declares: `impl FinishError { … }` beside
 * `mod finish_error { pub enum FinishError { … } }`. Rust puts them anywhere in the crate. They are members of the type.
 */
private fun KotlinJ2KEmitter.implsFromOutside(
    item: Item.Mod,
    declared: List<Item>,
    outer: Map<String, List<Item.Impl>>,
): Map<String, List<Item.Impl>> {
    if (outer.isEmpty()) return emptyMap()
    val ofOuter = itemsInModule(currentModPathPrefix.dropLast(1)).filter { it.isDataType() }.mapNotNullTo(hashSetOf()) { it.valueOrTypeName() }
    return declared
        .filter { it.isDataType() }
        .mapNotNull { it.valueOrTypeName() }
        .filter { name -> name !in ofOuter && expressionTypes?.itemNamed(name)?.let { it.module.lastOrNull() != item.ident.cleanIdent() } != true }
        .mapNotNull { name -> outer[rustTypeIdentToKotlin(name)]?.let { rustTypeIdentToKotlin(name) to it } }
        .toMap()
}

internal fun KotlinJ2KEmitter.renderItemMod(
    item: Item.Mod,
    indent: String,
    scopeSignatures: MutableMap<String, Int> = topLevelSignatureCounts,
    isLocalItem: Boolean = false,
    outerTypeImpls: Map<String, List<Item.Impl>> = emptyMap(),
): String {
    val content = item.content as? ModContent.Inline ?: return ""
    if (isSealedMarkerInlineMod(item) || isRustCompilerSymbolRegistrationModule(item)) {
        return ""
    }
    val modRawName = item.ident.toString().removePrefix("r#")
    val prevModPath = currentModPathPrefix
    currentModPathPrefix = prevModPath + modRawName
    scopeBuilder.enterModuleSubscope()
    return try {
        val visibleItems = content.items.filterNot { itemHasDocOnlyCfg(it) }
        val modAttachableNames =
            visibleItems
                .mapNotNull { sub ->
                    when (sub) {
                        is Item.Struct -> rustTypeIdentToKotlin(sub.ident.toString())
                        is Item.Enum -> rustTypeIdentToKotlin(sub.ident.toString())
                        is Item.Union -> rustTypeIdentToKotlin(sub.ident.toString())
                        else -> null
                    }
                }.toSet()
        val modLocalTypeImpls = linkedMapOf<String, MutableList<Item.Impl>>()
        val standaloneModItems = mutableListOf<Item>()
        val nonTestOutputs = mutableListOf<String>()
        val modTestFns = mutableListOf<String>()
        val nestedModOutputs = mutableListOf<String>()
        val modTestSignatures = linkedMapOf<String, Int>()
        for (sub in visibleItems) {
            if (sub is Item.Use) {
                registerUseItemInScope(sub)
                continue
            }
            if (sub is Item.Impl) {
                val ownerType = extractDirectOwnerTypeName(sub.selfType, sub.generics)
                if (ownerType != null && ownerType in modAttachableNames) {
                    modLocalTypeImpls.getOrPut(ownerType) { mutableListOf() }.add(sub)
                    continue
                }
            }
            standaloneModItems += sub
        }
        for ((name, impls) in implsFromOutside(item, visibleItems, outerTypeImpls)) modLocalTypeImpls.getOrPut(name) { mutableListOf() } += impls
        for (sub in standaloneModItems) {
            val isTestFn = sub is Item.Fn && hasTestAttribute(sub.attrs)
            val targetSignatures = if (isTestFn) modTestSignatures else scopeSignatures
            val effectiveSub =
                if (item.vis !is Visibility.Public &&
                    sub is Item.Trait &&
                    sub.vis is Visibility.Public &&
                    isTraitDeclaredOnlyInPrivateInlineMod(rustTypeIdentToKotlin(sub.ident.cleanIdent()))
                ) {
                    sub.copy(vis = Visibility.Inherited)
                } else {
                    sub
                }
            val write = { renderItem(effectiveSub, indent, modLocalTypeImpls, isLocalItem = isLocalItem, scopeSignatures = targetSignatures) }
            val emission = TranslationSession.partialEmission?.takeIf { it.isInModule && !isLocalItem }
            val r = (emission?.render(sub, write) ?: write()).trimEnd()
            if (r.isBlank()) continue
            when {
                sub is Item.Mod -> nestedModOutputs += r
                isTestFn && r.lines().any { it.trimStart() == "@kotlin.test.Test" || it.trimStart() == "// Rust #[ignore]: omitted from default test execution" } -> modTestFns += r
                else -> nonTestOutputs += r
            }
        }
        if (modTestFns.isNotEmpty()) {
            if (indent.isEmpty()) {
                val suiteName = allocateTopLevelTestSuiteClassName(resolveModTestSuiteCandidateName(), scopeSignatures)
                nonTestOutputs +=
                    KotlinDeclarationEmitter()
                        .emitSuiteClass(
                            visibility = "public",
                            className = suiteName,
                            memberDeclarations = modTestFns,
                        ).render()
            } else {
                nonTestOutputs += modTestFns
            }
        }
        (nonTestOutputs + nestedModOutputs).joinToString("\n\n")
    } finally {
        currentModPathPrefix = prevModPath
        scopeBuilder.exitModuleSubscope()
    }
}

internal fun isRustCompilerSymbolRegistrationModule(item: Item.Mod): Boolean {
    val content = item.content as? ModContent.Inline ?: return false
    val declarations = content.items.filterNot { it is Item.Use }
    return declarations.isNotEmpty() &&
        declarations.all { declaration ->
            declaration is Item.ForeignMod && declaration.items.isNotEmpty() &&
                declaration.items.all { foreign ->
                    foreign is ForeignItem.Fn && foreign.vis is Visibility.Inherited &&
                        foreign.attrs.any { it.path().isIdent("rustc_canonical_symbol") }
                }
        }
}

internal fun KotlinJ2KEmitter.renderItemMacro(
    item: Item.Macro,
    indent: String,
    isLocalItem: Boolean = false,
): String {
    if (item.mac.path.isIdent("macro_rules")) {
        return ""
    }
    val lastMacroIdent =
        item.mac.path.segments
            .last()
            ?.ident
            ?.toString()
    if (lastMacroIdent == "include") {
        return ""
    }
    if (WindowsLinkMacroParser.isWindowsLinkPath(item.mac.path)) {
        return renderWindowsLinkMacro(item, indent)
    }
    if (!isLocalItem) {
        ffiCollector.recordTopLevelInlineMacro(item.mac)
        return ""
    }
    val rendered = renderMacroInvocationAsStmtOrExpr(item.mac, indent, selfTypeName = null)
    return if (rendered.isBlank()) "" else "$indent$rendered"
}

internal fun KotlinJ2KEmitter.renderWindowsLinkMacro(item: Item.Macro, indent: String): String {
    val parsed = WindowsLinkMacroParser.parse(item.mac) ?: return ""
    val foreignFn = parsed.foreignFn
    val rawFnName = foreignFn.sig.cleanFnName()
    val fnName = rustFunctionIdentToKotlin(rawFnName)
    val exportedSymbol = parsed.customSymbol ?: rawFnName
    val trivia = renderLeadingTrivia(item, indent)
    val doc = renderKDocFromAttributes(item.attrs + foreignFn.attrs, indent)

    val interopParams = mutableListOf<InteropParamSpec>()
    scopeBuilder.enterDef()
    val (sig, retRendered) =
        try {
            renderForeignFunctionExpectSignature(
                sig = foreignFn.sig,
                visPrefix = "public ",
                fnName = fnName,
                scopeSignatures = topLevelSignatureCounts,
                interopParamsOut = interopParams,
            )
        } finally {
            scopeBuilder.exitDef()
        } ?: return ""
    return ForeignFnEmissionStrategy.emit(
        ForeignFnRenderContext(
            emitter = this,
            foreign = foreignFn,
            vis = "public ",
            rawFnName = exportedSymbol,
            fnName = fnName,
            sig = sig,
            retRendered = retRendered,
            retDefault = if (retRendered == "Unit") "" else renderFallbackDefaultForRenderedType(retRendered),
            interopParams = interopParams,
            fnTrivia = trivia,
            doc = doc,
            indent = indent,
            isLocalItem = false,
            modLinkSpec = null,
            isSystemAbi = false,
            attrs = item.attrs + foreignFn.attrs,
            dllName = parsed.dllName,
        ),
    )
}

internal fun KotlinJ2KEmitter.renderImplOrTraitMacroMembers(
    mac: Macro,
    indent: String,
    selfTypeName: String?,
    ownerGenerics: Generics?,
    scopeSignatures: MutableMap<String, Int>,
    asTopLevelExtension: Boolean,
    isInterface: Boolean,
    isLocalItem: Boolean = false,
): List<String> {
    val macroName =
        mac.path.segments
            .last()
            ?.ident
            ?.toString()
    if (macroName == "forward_to_deserialize_any") {
        return renderForwardToDeserializeAnyMembers(
            mac = mac,
            indent = indent,
            selfTypeName = selfTypeName,
            ownerGenerics = ownerGenerics,
            scopeSignatures = scopeSignatures,
            asTopLevelExtension = asTopLevelExtension,
            isInterface = isInterface,
            isLocalItem = isLocalItem,
        )
    }
    if (isInterface || asTopLevelExtension) {
        return emptyList()
    }
    val expanded = renderMacroInvocationAsStmtOrExpr(mac, "$indent    ", selfTypeName)
    return if (expanded.isBlank()) {
        emptyList()
    } else {
        listOf("${indent}init {\n$indent    $expanded\n$indent}")
    }
}

internal fun KotlinJ2KEmitter.renderForwardToDeserializeAnyMembers(
    mac: Macro,
    indent: String,
    selfTypeName: String?,
    ownerGenerics: Generics?,
    scopeSignatures: MutableMap<String, Int>,
    asTopLevelExtension: Boolean,
    isInterface: Boolean,
    isLocalItem: Boolean,
): List<String> {
    val keys =
        RustTokenCursor(mac.tokens.clone().toList())
            .collectTopLevelIdentsOutsideAngles()
            .filter { it in FORWARD_DESERIALIZE_KEYS }
    if (keys.isEmpty()) return emptyList()

    val ownerParams = ownerGenerics?.params?.toList().orEmpty()
    val ownerTypeParamNames =
        ownerParams
            .mapNotNull { param ->
                (param as? GenericParam.TypeParam)?.ident?.toString()?.let(::rustTypeIdentToKotlin)
            }.toSet()
    val visitorParam = if ("V" in ownerTypeParamNames) "W" else "V"
    val ownerTypeParamsRendered =
        if (asTopLevelExtension) {
            renderTypeParametersFromParams(ownerParams, selfTypeName)
                .removePrefix("<")
                .removeSuffix(">")
                .takeIf { it.isNotEmpty() }
        } else {
            null
        }
    val typeParamsStr =
        if (ownerTypeParamsRendered != null) {
            "<$ownerTypeParamsRendered, $visitorParam : Visitor>"
        } else {
            "<$visitorParam : Visitor>"
        }
    val whereClause =
        if (asTopLevelExtension) {
            renderCombinedWhereClause(
                ownerWhere = ownerGenerics?.whereClause,
                fnWhere = null,
                params = ownerParams,
                selfTypeName = selfTypeName,
                extraDeclaredNames = setOf(visitorParam),
            )
        } else {
            ""
        }

    val vis = if (isLocalItem) "" else "public "
    val openMod = if (!isInterface && !asTopLevelExtension && !isLocalItem && indent.isNotEmpty()) "open " else ""
    val receiverPrefix = if (asTopLevelExtension && !selfTypeName.isNullOrBlank()) formatExtensionReceiverPrefix(selfTypeName) else ""
    val receiverKey = computeReceiverSignatureKey(receiverPrefix)
    val errorType = currentImplAssocTypes["Error"]?.let { renderType(it, selfTypeName) } ?: "Error"

    val out = mutableListOf<String>()
    for (key in keys) {
        val fnName = rustFunctionIdentToKotlin("deserialize_$key")
        val (extraParams, extraErased) = forwardDeserializeExtraParams(key)
        val allParams = extraParams + "visitor: $visitorParam"
        val allErased = extraErased + visitorParam
        val sigKey = "$receiverKey$fnName(${allErased.joinToString(",")})"
        val seenCount = scopeSignatures[sigKey] ?: 0
        scopeSignatures[sigKey] = seenCount + 1
        if (seenCount > 0) continue

        val sigHeader =
            "${vis}${openMod}fun $typeParamsStr ${receiverPrefix}$fnName(${allParams.joinToString(", ")}): Result<Any?, $errorType>$whereClause"
        out += "$indent$sigHeader {\n$indent    return this.deserializeAny(visitor)\n$indent}"
    }
    return out
}

internal fun KotlinJ2KEmitter.forwardDeserializeExtraParams(key: String): Pair<List<String>, List<String>> =
    when (key) {
        "unit_struct", "newtype_struct" -> listOf("name: String") to listOf("String")
        "tuple" -> listOf("len: Int") to listOf("Int")
        "tuple_struct" -> listOf("name: String", "len: Int") to listOf("String", "Int")
        "struct" -> listOf("name: String", "fields: List<String>") to listOf("String", "List")
        "enum" -> listOf("name: String", "variants: List<String>") to listOf("String", "List")
        else -> emptyList<String>() to emptyList()
    }

internal data class ForeignFnRenderContext(
    val emitter: KotlinJ2KEmitter,
    val foreign: ForeignItem.Fn,
    val vis: String,
    val rawFnName: String,
    val fnName: String,
    val sig: String,
    val retRendered: String,
    val retDefault: String,
    val interopParams: List<InteropParamSpec>,
    val fnTrivia: String,
    val doc: String,
    val indent: String,
    val isLocalItem: Boolean,
    val modLinkSpec: ForeignLinkSpec?,
    val isSystemAbi: Boolean,
    val attrs: List<Attribute> = foreign.attrs,
    val dllName: String? = null,
    val byValueResult: ByValueResultSpec? = null,
)

internal sealed class ForeignFnEmissionStrategy {
    abstract fun tryRender(ctx: ForeignFnRenderContext): String?

    object RustAllocShim : ForeignFnEmissionStrategy() {
        private val NO_ALLOC_SHIM_NAMES =
            wordSet("__rust_no_alloc_shim_is_unstable __rust_no_alloc_shim_is_unstable_v2")

        override fun tryRender(ctx: ForeignFnRenderContext): String? {
            if (ctx.dllName != null) return null
            val pNames = ctx.interopParams.map { it.kotlinName }
            val shimExpr =
                when {
                    ctx.rawFnName in NO_ALLOC_SHIM_NAMES -> "Unit"
                    else ->
                        CoreIntrinsicLowering.renderRustGlobalAllocExpr(
                            rawFnName = ctx.rawFnName,
                            emitter = ctx.emitter,
                            rawAbiMode = TranslationSession.rawAbiMode,
                            ptrRawAddressAt = { idx -> if (TranslationSession.rawAbiMode) pNames[idx] else "${pNames[idx]}.rawAddress" },
                            sizeToLongAt = { idx -> "${pNames[idx]}.toLong()" },
                            alignToLongAt = { idx ->
                                val fullTy = ctx.interopParams.getOrNull(idx)?.kotlinType
                                if (fullTy?.substringAfterLast('.') == "Alignment") {
                                    "${pNames[idx]}.asUsize().toLong()"
                                } else {
                                    "${pNames[idx]}.toLong()"
                                }
                            },
                        ) ?: return null
                }
            val directSig = ctx.sig.replaceFirst("expect fun ", "fun ")
            return "${ctx.fnTrivia}${ctx.doc}${ctx.indent}$directSig = $shimExpr"
        }
    }

    /**
     * A symbol that the module itself defines in Rust, for the targets that have no C of it: ring's `bn_mul_mont`. The
     * Kotlin function is called, for no C library has the symbol there.
     */
    object RustDefined : ForeignFnEmissionStrategy() {
        override fun tryRender(ctx: ForeignFnRenderContext): String? {
            if (!ctx.isLocalItem || ctx.dllName != null || ctx.foreign.sig.variadic != null) return null
            val collector = ctx.emitter.ffiCollector
            val symbol = collector.foreignLinkName(ctx.attrs, ctx.rawFnName)
            val definition =
                ctx.emitter.file.items
                    .filterIsInstance<Item.Fn>()
                    .firstOrNull { collector.exportedSymbolOf(it) == symbol && !itemHasDocOnlyCfg(it) } ?: return null
            val name = listOfNotNull(ctx.emitter.headerContext.packageName, rustValueIdentToKotlin(definition.sig.ident.toString())).joinToString(".")
            val args = ctx.interopParams.joinToString(", ") { it.kotlinName }
            return "${ctx.fnTrivia}${ctx.doc}${ctx.indent}${ctx.sig.replaceFirst("expect fun ", "fun ")} = $name($args)"
        }
    }

    object HoistedExtern : ForeignFnEmissionStrategy() {
        override fun tryRender(ctx: ForeignFnRenderContext): String? {
            val emitter = ctx.emitter
            val collector = emitter.ffiCollector
            if (!ctx.isLocalItem && collector.emitsExpectDeclarations) return null
            val hoistedName =
                collector.allocateHoistedExpectName(
                    enclosingFnKotlinName = emitter.currentEnclosingFunctionName,
                    baseKotlinName = ctx.fnName,
                    existingScopeNames = emitter.topLevelSignatureCounts.keys,
                )
            val retSynTy = extractForeignReturnSynType(ctx.foreign.sig.output)
            // The hoisted function is declared outside the function that declares a local struct, so it cannot
            // name the struct or its layout. It is generic in each such struct instead, and is given the layout.
            val localStructs =
                emitter.activeLocalBlockItems
                    .filterIsInstance<Item.Struct>()
                    .map { emitter.effectiveStructKotlinName(rustTypeIdentToKotlin(it.ident.toString())) to "${it.localTypeLayoutName()}()" }
                    .filter { (name, layoutCall) ->
                        ctx.interopParams.any { p -> name in extractIdentifierTokens(p.kotlinType) && p.byReference?.layoutExpr?.contains(layoutCall) == true }
                    }.distinctBy { it.first }
            // A local newtype over an integer is that integer to C, which the function that stands in its place gives on.
            val localIntegers =
                emitter.activeLocalBlockItems
                    .filterIsInstance<Item.Struct>()
                    .mapNotNull { struct ->
                        collector.integerNewtypeSpec(struct)?.let { emitter.effectiveStructKotlinName(rustTypeIdentToKotlin(struct.ident.toString())) to it }
                    }.toMap()
            val localWidths =
                emitter.activeLocalBlockItems
                    .filterIsInstance<Item.Struct>()
                    .mapNotNull { struct ->
                        collector
                            .pointerWidthCTypeOf(sourceSingleField(struct)?.ty)
                            ?.let { emitter.effectiveStructKotlinName(rustTypeIdentToKotlin(struct.ident.toString())) to it }
                    }.toMap()
            val ownParams =
                ctx.interopParams.map { p ->
                    val spec = localIntegers[p.kotlinType]?.takeIf { p.bridgeKind == CAbiBridgeKind.BY_VALUE_OBJECT } ?: return@map p
                    val type = emitter.numericKindToPureTypeName(spec.carriedKind)
                    p.copy(
                        kotlinType = type,
                        cType = type,
                        bridgeKind = spec.bridgeKind,
                        pointerWidthCType = localWidths[p.kotlinType]?.takeIf { spec.bridgeKind in POINTER_WIDTH_BRIDGES },
                    )
                }
            val layoutParamNames = localStructs.map { StructLayoutComputer.typeLayoutParamName(it.first) }
            val layoutParams = localStructs.mapIndexed { idx, (name, _) -> "${layoutParamNames[idx]}: TypeLayout<$name>" }
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            val hoistedParams =
                if (localStructs.isEmpty()) {
                    ownParams
                } else {
                    ownParams.map { p ->
                        val marshal = p.byReference ?: return@map p
                        var layoutExpr = marshal.layoutExpr
                        for ((idx, local) in localStructs.withIndex()) layoutExpr = layoutExpr.replace(local.second, layoutParamNames[idx])
                        p.copy(byReference = marshal.copy(layoutExpr = layoutExpr, imports = marshal.imports + "$coreNs.mem.TypeLayout"))
                    }
                }
            collector.recordForeignFunction(
                visibilityPrefix = "internal ",
                kotlinName = hoistedName,
                rawRustName = ctx.rawFnName,
                attrs = ctx.attrs,
                params = hoistedParams,
                kotlinTypeParams = localStructs.map { it.first },
                layoutParams = layoutParams,
                byValueResult = ctx.byValueResult,
                kotlinReturnType = ctx.retRendered,
                returnSynType = retSynTy,
                isVariadic = ctx.foreign.sig.variadic != null,
                returnDefaultExpr = ctx.retDefault,
                dllName = ctx.dllName,
                linkLibrary = ctx.modLinkSpec?.name,
                linkKind = ctx.modLinkSpec?.kind,
                isSystemAbi = ctx.isSystemAbi,
            )
            if (collector.emitsExpectDeclarations) {
                val typeParamsPart = if (localStructs.isEmpty()) "" else "<${localStructs.joinToString(", ") { it.first }}> "
                val givenText = ctx.interopParams.joinToString(", ") { "${it.kotlinName}: ${it.kotlinType}" }
                val paramsText = ownParams.joinToString(", ") { "${it.kotlinName}: ${it.kotlinType}" }
                val hoistedSig =
                    ctx.sig
                        .replaceFirst("($givenText", "($paramsText")
                        .replaceFirst("expect fun ${ctx.fnName}(", "expect fun $typeParamsPart$hoistedName(")
                        .replaceFirst("> ${ctx.fnName}(", "> $hoistedName(")
                        .let { sig ->
                            if (layoutParams.isEmpty()) sig else sig.replaceFirst("($paramsText", "($paramsText, ${layoutParams.joinToString(", ")}")
                        }
                if (layoutParams.isNotEmpty()) CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.TypeLayout")
                collector.recordHoistedExpectDeclaration("internal $hoistedSig")
            }
            val wrapperSig = ctx.sig.replaceFirst("expect fun ", "fun ")
            val callArgs =
                buildList {
                    for ((given, own) in ctx.interopParams.zip(ownParams)) {
                        val spec = if (given.kotlinType == own.kotlinType) null else localIntegers.getValue(given.kotlinType)
                        val conversion = if (spec == null || (spec.valueKind ?: spec.carriedKind) == spec.carriedKind) "" else ".${conversionMethodForNumericKind(spec.carriedKind)}()"
                        add(if (spec == null) given.kotlinName else "${given.kotlinName}.${spec.fieldName}$conversion")
                    }
                    for (local in localStructs) add(local.second)
                    if (ctx.foreign.sig.variadic != null) add("*variadicArgs")
                }.joinToString(", ")
            return "${ctx.fnTrivia}${ctx.doc}${ctx.indent}$wrapperSig = $hoistedName($callArgs)"
        }
    }

    object CollectedExtern : ForeignFnEmissionStrategy() {
        override fun tryRender(ctx: ForeignFnRenderContext): String {
            val retType = extractForeignReturnSynType(ctx.foreign.sig.output)
            ctx.emitter.ffiCollector.recordForeignFunction(
                visibilityPrefix = ctx.vis,
                kotlinName = ctx.fnName,
                rawRustName = ctx.rawFnName,
                attrs = ctx.attrs,
                params = ctx.interopParams,
                kotlinReturnType = ctx.retRendered,
                returnSynType = retType,
                isVariadic = ctx.foreign.sig.variadic != null,
                returnDefaultExpr = ctx.retDefault,
                dllName = ctx.dllName,
                linkLibrary = ctx.modLinkSpec?.name,
                linkKind = ctx.modLinkSpec?.kind,
                isSystemAbi = ctx.isSystemAbi,
                byValueResult = ctx.byValueResult,
            )
            return "${ctx.fnTrivia}${ctx.doc}${ctx.indent}${ctx.sig}"
        }
    }

    companion object {
        private val STRATEGIES: List<ForeignFnEmissionStrategy> =
            listOf(RustAllocShim, RustDefined, HoistedExtern, CollectedExtern)

        fun emit(ctx: ForeignFnRenderContext): String =
            STRATEGIES.firstNotNullOf { it.tryRender(ctx) }
    }
}

internal fun KotlinJ2KEmitter.renderItemForeignMod(
    item: Item.ForeignMod,
    indent: String,
    isLocalItem: Boolean = false,
): String {
    val modLinkSpec = ffiCollector.recordForeignModAttributes(item.attrs)
    val abiName = item.abi.name?.value()
    val isSystemAbi = abiName == "system" || abiName == "stdcall"
    val modComments = (renderLeadingTrivia(item, indent) + renderKDocFromAttributes(item.attrs, indent)).trimEnd()
    val out = mutableListOf<String>()
    val localForeignSignatures = linkedMapOf<String, Int>()
    for (foreign in item.items) {
        if (foreignItemHasDocOnlyCfg(foreign)) continue
        when (foreign) {
            is ForeignItem.Fn -> {
                val vis = if (isLocalItem) "" else renderVisibility(foreign.vis)
                val rawFnName =
                    foreign.sig.ident
                        .toString()
                        .removePrefix("r#")
                val fnName = resolveForeignFnKotlinName(rawFnName, isLocalItem)
                val interopParams = mutableListOf<InteropParamSpec>()
                scopeBuilder.enterDef()
                val (sig, retRendered) =
                    try {
                        renderForeignFunctionExpectSignature(
                            sig = foreign.sig,
                            visPrefix = vis,
                            fnName = fnName,
                            scopeSignatures = if (isLocalItem) localForeignSignatures else topLevelSignatureCounts,
                            interopParamsOut = interopParams,
                        )
                    } finally {
                        scopeBuilder.exitDef()
                    } ?: continue
                val retDefault = if (retRendered == "Unit") "" else renderFallbackDefaultForRenderedType(retRendered)
                val retSyn = extractForeignReturnSynType(foreign.sig.output)
                val byValueResult =
                    if (retSyn != null && ffiCollector.classifyReturnAbiBridge(retSyn, retRendered) == CAbiBridgeKind.BY_VALUE_OBJECT) {
                        foreignByValueResult(retSyn, retRendered)
                    } else {
                        null
                    }
                out +=
                    ForeignFnEmissionStrategy.emit(
                        ForeignFnRenderContext(
                            emitter = this,
                            foreign = foreign,
                            vis = vis,
                            rawFnName = rawFnName,
                            fnName = fnName,
                            sig = sig,
                            retRendered = retRendered,
                            retDefault = retDefault,
                            interopParams = interopParams,
                            fnTrivia = renderLeadingTrivia(foreign, indent),
                            doc = renderKDocFromAttributes(foreign.attrs, indent),
                            indent = indent,
                            isLocalItem = isLocalItem,
                            modLinkSpec = modLinkSpec,
                            isSystemAbi = isSystemAbi,
                            byValueResult = byValueResult,
                        ),
                    )
            }
            is ForeignItem.Static -> {
                out += renderForeignStaticItem(foreign, indent, isLocalItem)
            }
            else -> {}
        }
    }
    if (modComments.isNotBlank() && out.isNotEmpty()) {
        out[0] = "$modComments\n${out[0]}"
    }
    return out.joinToString("\n\n")
}

private fun KotlinJ2KEmitter.resolveForeignFnKotlinName(rawFnName: String, isLocalItem: Boolean): String =
    if (isLocalItem) {
        activeLocalForeignFnRenames[rawFnName]
            ?: rustFunctionIdentToKotlin(rawFnName).let { kt ->
                if (kt == currentEnclosingFunctionName) {
                    "extern${kt.replaceFirstChar { c -> c.uppercase() }}"
                } else {
                    kt
                }
            }
    } else {
        val collidedRename =
            currentModPathPrefix
                .lastOrNull()
                ?.let { inspector.collidingInlineForeignFnRenames[it to rawFnName] }
                ?: if (currentModPathPrefix.isEmpty()) inspector.collidingTopLevelForeignFnRenames[rawFnName] else null
        collidedRename ?: rustFunctionIdentToKotlin(rawFnName)
    }

private fun KotlinJ2KEmitter.renderForeignStaticItem(
    foreign: ForeignItem.Static,
    indent: String,
    isLocalItem: Boolean,
): String {
    val stTrivia = renderLeadingTrivia(foreign, indent)
    val doc = renderKDocFromAttributes(foreign.attrs, indent)
    val vis = if (isLocalItem) "" else renderVisibility(foreign.vis)
    val rawIdent = foreign.ident.toString().removePrefix("r#")
    val ktConst = inspector.declaredConstNames[rawIdent] ?: rustConstIdentToKotlin(rawIdent)
    if (rawIdent !in inspector.declaredConstNames) {
        inspector.declaredConstNames[rawIdent] = ktConst
    }
    val name = disambiguateName(ktConst, topLevelSignatureCounts)
    val prevExternAbi = inExternAbiSignature
    inExternAbiSignature = true
    val ty =
        try {
            renderType(foreign.ty, null)
        } finally {
            inExternAbiSignature = prevExternAbi
        }
    val isMut = foreign.mutability is StaticMutability.Mut
    val kw = if (isMut) "var" else "val"
    val defaultExpr = renderFallbackDefaultForRenderedType(ty)
    val valueLayout = foreignStaticValueLayout(foreign.ty, ty)
    val isUnstableAllocMarker =
        rawIdent == "__rust_no_alloc_shim_is_unstable" || rawIdent == "__rust_no_alloc_shim_is_unstable_v2"
    return when {
        isUnstableAllocMarker -> "$stTrivia$doc$indent$vis$kw $name: $ty = $defaultExpr"
        isLocalItem || !ffiCollector.emitsExpectDeclarations -> {
            val hoistedName =
                ffiCollector.allocateHoistedExpectName(
                    enclosingFnKotlinName = currentEnclosingFunctionName,
                    baseKotlinName = name,
                    existingScopeNames = topLevelSignatureCounts.keys,
                )
            ffiCollector.recordForeignStatic(
                visibilityPrefix = "internal ",
                kotlinName = hoistedName,
                rawRustName = rawIdent,
                attrs = foreign.attrs,
                synType = foreign.ty,
                kotlinType = ty,
                isMutable = isMut,
                defaultExpr = defaultExpr,
                valueLayoutExpr = valueLayout?.first,
                valueLayoutImports = valueLayout?.second.orEmpty(),
            )
            ffiCollector.recordHoistedExpectDeclaration("internal expect $kw $hoistedName: $ty")
            when {
                !isLocalItem ->
                    buildString {
                        appendLine("$stTrivia$doc$indent$vis$kw $name: $ty")
                        append("$indent    get() = $hoistedName")
                        if (isMut) append("\n$indent    set(value) { $hoistedName = value }")
                    }
                isMut -> {
                    inspector.declaredConstNames[rawIdent] = hoistedName
                    ""
                }
                else -> "$stTrivia$doc${indent}val $name: $ty = $hoistedName"
            }
        }
        else -> {
            ffiCollector.recordForeignStatic(
                visibilityPrefix = vis,
                kotlinName = name,
                rawRustName = rawIdent,
                attrs = foreign.attrs,
                synType = foreign.ty,
                kotlinType = ty,
                isMutable = isMut,
                defaultExpr = defaultExpr,
                valueLayoutExpr = valueLayout?.first,
                valueLayoutImports = valueLayout?.second.orEmpty(),
            )
            "$stTrivia$doc$indent${vis}expect $kw $name: $ty"
        }
    }
}

/**
 * The Kotlin type of a function pointer in a foreign declaration: the address of a C function, which is what Rust
 * hands C there. Null when [ty] is not a function pointer, or an `Option` of one, by what this file declares.
 */
internal fun extractForeignReturnSynType(output: ReturnType): SynType? =
    extractReturnSynType(output)?.takeUnless { it.unqualifiedPath()?.lastCleanIdent() == "c_void" }

internal fun KotlinJ2KEmitter.foreignFunctionPointerType(ty: SynType): String? {
    val nullable = ffiCollector.foreignFunctionPointerNullability(ty) ?: return null
    // A declaration a macro wrote is first seen here; its type is the address type at its call sites too.
    inspector.recordForeignDeclarationFnPtrType(ty)
    ffiCollector.cFnPtrImport(headerContext.packageName)?.let { CoreIntrinsicLowering.registerCoreImport(this, it) }
    return if (nullable) "$C_FN_PTR_TYPE?" else C_FN_PTR_TYPE
}

/** [renderedType], unless it names a function-pointer alias another file of the crate declares: then the address type. */
internal fun KotlinJ2KEmitter.foreignFunctionPointerTypeOfAlias(renderedType: String): String {
    if (headerContext.rawAbiMode || !ffiCollector.isCrossFileFnPtrAlias(renderedType)) return renderedType
    ffiCollector.cFnPtrImport(headerContext.packageName)?.let { CoreIntrinsicLowering.registerCoreImport(this, it) }
    return if (renderedType.trim().endsWith("?")) "$C_FN_PTR_TYPE?" else C_FN_PTR_TYPE
}

internal fun KotlinJ2KEmitter.renderForeignFunctionExpectSignature(
    sig: Signature,
    visPrefix: String,
    fnName: String,
    scopeSignatures: MutableMap<String, Int>,
    interopParamsOut: MutableList<InteropParamSpec>,
): Pair<String, String>? {
    val prevExternAbi = inExternAbiSignature
    inExternAbiSignature = true
    return try {
        val combinedParams = sig.generics.params.toList()
        val typeParamsStr = renderTypeParametersFromParams(combinedParams, null)
        val params = mutableListOf<String>()
        val usedParamNames = hashSetOf<String>()
        var paramIdx = 0
        for (arg in sig.inputs.toList()) {
            if (arg is FnArg.Typed) {
                val rawParam = extractRawParamIdent(arg.patType.pat)
                val basePName =
                    if (rawParam != null && rawParam != "_") {
                        scopeBuilder
                            .bindLocal(
                                rawName = rawParam,
                                baseKotlinName = rustValueIdentToKotlin(rawParam),
                                span = arg.patType.pat.span(),
                                assignCount = AssignCount.AtMostOnce,
                            ).kotlinName
                    } else {
                        extractParamName(arg.patType.pat, paramIdx)
                    }
                var pName = basePName
                var suffix = 2
                while (!usedParamNames.add(pName)) {
                    pName = "${basePName}_$suffix"
                    suffix++
                }
                val prevHint = currentSamNameHint
                val prevParam = inExternParamType
                currentSamNameHint = "${fnName.replaceFirstChar { it.uppercase() }}${pName.replaceFirstChar { it.uppercase() }}Callback"
                inExternParamType = true
                var sharedObject: Pair<String, ByReferenceMarshalSpec>? = null
                val pType =
                    try {
                        foreignFunctionPointerType(arg.patType.ty)
                            ?: run {
                                sharedObject = foreignSharedReferenceAsObject(arg.patType.ty, pName)
                                foreignFunctionPointerTypeOfAlias(sharedObject?.first ?: renderType(arg.patType.ty, null))
                            }
                    } finally {
                        inExternParamType = prevParam
                        currentSamNameHint = prevHint
                    }
                val sharedMarshal = sharedObject?.second
                val objectReference =
                    when {
                        sharedMarshal != null -> ForeignObjectReference(sharedMarshal)
                        isCFnPtrType(pType) -> null
                        else -> foreignObjectReference(arg.patType.ty, pType, pName)
                    }
                val classified =
                    when {
                        objectReference != null -> null
                        isCFnPtrType(pType) -> CAbiBridgeKind.CALLBACK_PTR
                        else -> ffiCollector.classifyParamAbiBridge(arg.patType.ty, pType)
                    }
                // A struct or union taken by value reaches C as the address of a copy, which the wrapper passes on by value.
                val byValue = if (classified == CAbiBridgeKind.BY_VALUE_OBJECT) foreignByValueParam(arg.patType.ty, pType, pName) else null
                val bridge =
                    when {
                        byValue != null -> CAbiBridgeKind.OPAQUE_PTR
                        classified != null -> classified
                        objectReference?.marshal != null -> CAbiBridgeKind.OPAQUE_PTR
                        // An object taken by reference with no layout to copy it through cannot be handed to C.
                        else -> CAbiBridgeKind.BY_VALUE_OBJECT
                    }
                val cParamName = rawParam?.takeIf { it != "_" } ?: "arg$paramIdx"
                interopParamsOut +=
                    InteropParamSpec(
                        kotlinName = pName,
                        cName = cParamName,
                        kotlinType = pType,
                        cType = pType,
                        bridgeKind = bridge,
                        byReference = byValue?.second ?: objectReference?.marshal,
                        byValueCType = byValue?.first,
                        pointerWidthCType = if (bridge in POINTER_WIDTH_BRIDGES) ffiCollector.pointerWidthCTypeOf(arg.patType.ty) else null,
                    )
                params += "$pName: $pType"
                paramIdx++
            }
        }
        if (sig.variadic != null) {
            params += "vararg variadicArgs: Long"
        }
        val sigKey = "extern_fn:$fnName"
        val seenCount = scopeSignatures[sigKey] ?: 0
        scopeSignatures[sigKey] = seenCount + 1
        if (seenCount > 0) {
            return null
        }
        val retType = extractForeignReturnSynType(sig.output)
        val prevHint = currentSamNameHint
        currentSamNameHint = "${fnName.replaceFirstChar { it.uppercase() }}ResultCallback"
        val renderedReturn =
            try {
                retType?.let { foreignFunctionPointerType(it) ?: foreignFunctionPointerTypeOfAlias(renderType(it, null)) } ?: "Unit"
            } finally {
                currentSamNameHint = prevHint
            }
        val retTypeStr = if (renderedReturn == "Unit") "" else ": $renderedReturn"
        val whereClause = renderWhereClause(sig.generics.whereClause, null, ownerGenerics = sig.generics)
        val typeParamsPart = if (typeParamsStr.isNotEmpty()) "$typeParamsStr " else ""
        val expectSig = "${visPrefix}expect fun ${typeParamsPart}$fnName(${params.joinToString(", ")})${retTypeStr}$whereClause"
        expectSig to renderedReturn
    } finally {
        inExternAbiSignature = prevExternAbi
    }
}

internal fun KotlinJ2KEmitter.resolveSameFileEnumParamSpec(
    ktType: String,
    fallbackInspector: CrateSymbolInspector? = null,
): CAbiEnumParamSpec? {
    val simple = ktType.substringAfterLast('.').removeSuffix("?")
    val enumItem =
        inspector.cLikeReprEnumsByName[simple]
            ?: fallbackInspector?.cLikeReprEnumsByName?.get(simple)
            ?: return null
    val widths = TargetCWidthProfile.from(activeCfgProfile)
    var reprBridge: CAbiBridgeKind? = null
    for (attr in enumItem.attrs) {
        val meta = attr.meta as? Meta.List ?: continue
        if (!meta.path.isIdent("repr")) continue
        val cursor = RustTokenCursor(meta.tokens.clone().toList())
        for (idx in 0 until cursor.size) {
            val ident = cursor.identAt(idx) ?: continue
            reprBridge =
                when (ident) {
                    "i8" -> CAbiBridgeKind.I8
                    "u8" -> CAbiBridgeKind.U8
                    "i16" -> CAbiBridgeKind.I16
                    "u16" -> CAbiBridgeKind.U16
                    "i32", "C" -> CAbiBridgeKind.I32
                    "u32" -> CAbiBridgeKind.U32
                    "i64" -> CAbiBridgeKind.I64
                    "u64" -> CAbiBridgeKind.U64
                    "isize" -> widths.ptrSigned
                    "usize" -> widths.ptrUnsigned
                    else -> null
                }
            if (reprBridge != null) break
        }
        if (reprBridge != null) break
    }
    val bridgeKind = reprBridge ?: return null
    val typeName = rustTypeIdentToKotlin(enumItem.ident.toString())
    val useFinalAbiLayout = headerContext.rawAbiMode || headerContext.finalClasses
    val variants = enumItem.variants.toList().filterNot { isDocOnlyCfgAttribute(it.attrs) }
    val hasVariantCollidingWithTypeName = variants.any { rustTypeIdentToKotlin(it.ident.toString()) == typeName }
    val attachedImpls =
        sameFileNestedItems(TranslationSession.sharedModuleFile?.items.orEmpty() + file.items)
            .filterIsInstance<Item.Impl>()
            .filter { extractAttachableDirectOwnerTypeName(it) == typeName }
    val superTraits =
        renderDistinctSuperTraits(
            attachedImpls = attachedImpls,
            selfTypeWithGenerics = typeName,
            ownerIsPublic = renderVisibility(enumItem.vis) == "public ",
        )
    val usesValueProperty = (useFinalAbiLayout || hasVariantCollidingWithTypeName) && superTraits.isEmpty()
    val valueNumericKind =
        if (usesValueProperty) {
            val reprKotlinType = extractEnumReprKotlinType(enumItem.attrs) ?: "UInt"
            resolveNumericKind(reprKotlinType) ?: NumericKind.U32
        } else {
            null
        }
    return CAbiEnumParamSpec(
        bridgeKind = bridgeKind,
        usesValueProperty = usesValueProperty,
        valueNumericKind = valueNumericKind,
    )
}
