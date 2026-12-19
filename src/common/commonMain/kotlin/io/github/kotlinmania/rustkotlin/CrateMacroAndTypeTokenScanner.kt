package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.Group
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.UseTree
import io.github.kotlinmania.syn.parse2

private fun collectCleanScannerUseLeaves(
    tree: UseTree,
    out: MutableList<Pair<List<String>, String?>>,
) {
    val leaves = mutableListOf<UseLeaf>()
    collectUseLeaves(tree, emptyList(), leaves)
    for (leaf in leaves) {
        out += leaf.segments.map { it.removePrefix("r#") } to leaf.alias
    }
}

internal fun shouldSkipCfgTestItemsInSession(): Boolean {
    val profile = TranslationSession.cfgTargetProfile
    return "test" in profile.disabledCfgFlags || "test" !in profile.enabledCfgFlags
}

private fun isPureUseInlineScannerMod(modItem: Item.Mod): Boolean {
    val content = modItem.content as? ModContent.Inline ?: return false
    val skipCfgTest = shouldSkipCfgTestItemsInSession()
    for (sub in content.items) {
        if (itemHasDocOnlyCfg(sub)) continue
        when (sub) {
            is Item.Use -> {}
            is Item.Mod -> {
                if ((skipCfgTest && hasCfgTestModAttribute(sub.attrs)) || !isPureUseInlineScannerMod(sub)) return false
            }
            else -> return false
        }
    }
    return true
}

private fun collectInlineScannerModUseLeaves(
    modItem: Item.Mod,
    out: MutableList<Pair<List<String>, String?>>,
) {
    val content = modItem.content as? ModContent.Inline ?: return
    val skipCfgTest = shouldSkipCfgTestItemsInSession()
    for (sub in content.items) {
        if (itemHasDocOnlyCfg(sub)) continue
        when (sub) {
            is Item.Use -> collectCleanScannerUseLeaves(sub.tree, out)
            is Item.Mod -> if (!(skipCfgTest && hasCfgTestModAttribute(sub.attrs))) collectInlineScannerModUseLeaves(sub, out)
            else -> {}
        }
    }
}

internal fun scanRootAliasesAndExternalReexports(
    rootFile: File,
    byRelPath: Map<String, String>,
    selfAliases: Set<String>,
    includedSubdirModules: Map<String, String>,
    rootSelfDirModuleAliasesOut: MutableSet<String>,
    rootExternalModuleReexportsOut: MutableMap<String, String>,
) {
    val allRelKeys = byRelPath.keys

    fun isLocalFileModule(modName: String): Boolean =
        "$modName.rs" in byRelPath ||
            "$modName/mod.rs" in byRelPath ||
            modName in includedSubdirModules ||
            allRelKeys.any { it.startsWith("$modName/") }

    val externCrateAliases = linkedMapOf<String, String>()
    val externalCrateNames = linkedSetOf("core", "alloc", "std", "proc_macro")
    val skipCfgTest = shouldSkipCfgTestItemsInSession()
    val activeRootItems =
        rootFile.items.filterNot { item ->
            itemHasDocOnlyCfg(item) || (skipCfgTest && item is Item.Mod && hasCfgTestModAttribute(item.attrs))
        }

    var pointsToRootModRs = false
    for (item in activeRootItems) {
        when (item) {
            is Item.ExternCrate -> {
                val orig = item.ident.toString().removePrefix("r#")
                val rename =
                    item.rename
                        ?.ident
                        ?.toString()
                        ?.removePrefix("r#")
                if (orig != "self") {
                    externalCrateNames += orig
                    val boundCrateName = rename?.takeIf { it != "_" } ?: orig
                    if (rename != null && rename != orig && rename != "_") {
                        externCrateAliases[rename] = orig
                    }
                    if (!isLocalFileModule(boundCrateName)) {
                        rootExternalModuleReexportsOut[boundCrateName] = orig
                    }
                }
            }
            is Item.Mod -> {
                val modIdent = item.ident.cleanIdent()
                if (item.content !is ModContent.Inline) {
                    val pathVal = extractStringMetaAttribute(item.attrs, "path")?.replace('\\', '/')?.removePrefix("./")
                    if (pathVal == "mod.rs") {
                        rootSelfDirModuleAliasesOut += modIdent
                        pointsToRootModRs = true
                    } else if (
                        pathVal != null &&
                        pathVal.startsWith("../") &&
                        (pathVal.endsWith("/src/lib.rs") || pathVal.endsWith("/src/mod.rs"))
                    ) {
                        val targetCrate =
                            pathVal
                                .removeSuffix("/src/lib.rs")
                                .removeSuffix("/src/mod.rs")
                                .substringAfterLast('/')
                                .replace('-', '_')
                                .removePrefix("r#")
                        if (targetCrate.isNotEmpty() && !isLocalFileModule(modIdent)) {
                            rootExternalModuleReexportsOut[modIdent] = targetCrate
                            externalCrateNames += targetCrate
                        }
                    }
                }
            }
            else -> {}
        }
    }

    for (item in activeRootItems) {
        if (item is Item.Use) {
            val leaves = mutableListOf<Pair<List<String>, String?>>()
            collectCleanScannerUseLeaves(item.tree, leaves)
            for ((rawSegs, alias) in leaves) {
                val firstRaw = rawSegs.firstOrNull() ?: continue
                val resolvedExt = externCrateAliases[firstRaw] ?: firstRaw
                if (rawSegs.size == 2 &&
                    rawSegs[1] != "*" &&
                    resolvedExt in externalCrateNames &&
                    resolvedExt !in selfAliases &&
                    !isLocalFileModule(resolvedExt)
                ) {
                    val boundName = alias ?: rawSegs[1]
                    if (!isLocalFileModule(boundName) && boundName !in rootSelfDirModuleAliasesOut) {
                        rootExternalModuleReexportsOut[boundName] = "$resolvedExt::${rawSegs[1]}"
                    }
                }
            }
        }
    }

    fun inspectPureUseInlineMod(modItem: Item.Mod) {
        val modName = modItem.ident.toString().removePrefix("r#")
        if (isLocalFileModule(modName) || !isPureUseInlineScannerMod(modItem)) return
        val leaves = mutableListOf<Pair<List<String>, String?>>()
        collectInlineScannerModUseLeaves(modItem, leaves)
        if (leaves.isEmpty()) return
        val extTargets =
            leaves
                .mapNotNull { (segs, _) ->
                    val firstRaw = segs.firstOrNull() ?: return@mapNotNull null
                    val resolvedExt = externCrateAliases[firstRaw] ?: firstRaw
                    val second = segs.getOrNull(1)?.takeIf { it != "*" } ?: return@mapNotNull null
                    if (resolvedExt in externalCrateNames && resolvedExt !in selfAliases && !isLocalFileModule(resolvedExt)) {
                        "$resolvedExt::$second"
                    } else {
                        null
                    }
                }.distinct()
        if (extTargets.size == 1 && extTargets.size == leaves.map { it.first.take(2) }.distinct().size) {
            rootExternalModuleReexportsOut.putIfMissing(modName, extTargets.single())
            return
        }
        val targetsCrate =
            leaves.any { (segs, _) ->
                segs.firstOrNull() == "crate" || segs.firstOrNull() == "self" || segs.firstOrNull() in selfAliases
            }
        if (targetsCrate) {
            rootSelfDirModuleAliasesOut += modName
        }
    }

    for (item in activeRootItems) {
        if (item is Item.Mod && item.content is ModContent.Inline) {
            inspectPureUseInlineMod(item)
        }
    }
    if (pointsToRootModRs) {
        val modRsText = byRelPath["mod.rs"]
        val recognizedModRs = if (modRsText != null) recognizeRustOrNull(modRsText) else null
        recognizedModRs
            ?.file
            ?.items
            ?.filterNot { itemHasDocOnlyCfg(it) || (skipCfgTest && it is Item.Mod && hasCfgTestModAttribute(it.attrs)) }
            ?.forEach { item ->
                if (item is Item.Mod && item.content is ModContent.Inline) {
                    inspectPureUseInlineMod(item)
                }
            }
    }
}

internal fun scanRootLibDirectives(
    trees: List<TokenTree>,
    selfAliasesOut: MutableSet<String>,
    includedSubdirsOut: MutableList<String>,
) {
    ExternalModDeclTokenScanner(trees).scanRootLibDirectives(selfAliasesOut, includedSubdirsOut)
}

internal fun extractPubModIdentsFromTokens(trees: List<TokenTree>): List<String> =
    ExternalModDeclTokenScanner(trees).extractPubModIdents()

internal fun isRelPathUnderDisabledModulePrefix(relPath: String, disabledPrefixes: Set<String>): Boolean {
    if (disabledPrefixes.isEmpty()) return false
    val norm = relPath.replace('\\', '/').trimStart('/')
    return disabledPrefixes.any { prefix ->
        norm == "$prefix.rs" || norm == "$prefix.RS" || norm.startsWith("$prefix/")
    }
}

internal fun collectCfgDisabledChildModuleRelPrefixes(
    sourcesByRelPath: Map<String, String>,
    cfgProfile: CfgTargetProfile,
    skipCfgTest: Boolean = true,
): Set<String> {
    if (sourcesByRelPath.isEmpty()) return emptySet()
    val prevProfile = TranslationSession.cfgTargetProfile
    val prevRelDir = TranslationSession.currentRelativeSourceDir
    TranslationSession.cfgTargetProfile = cfgProfile
    try {
        val totalModDecls = linkedMapOf<String, Int>()
        val enabledModDecls = linkedMapOf<String, Int>()

        for ((relFileRaw, text) in sourcesByRelPath) {
            if ("mod" !in text) continue
            val relFile = relFileRaw.replace('\\', '/').trimStart('/')
            val relDir = relFile.substringBeforeLast('/', missingDelimiterValue = "")
            val fileName = relFile.substringAfterLast('/')
            val stem = fileName.removeSuffix(".rs").removeSuffix(".RS")
            val childDir =
                if (isRustModuleRootFileName(fileName) || fileName.equals("main.rs", ignoreCase = true)) {
                    relDir
                } else if (relDir.isEmpty()) {
                    stem
                } else {
                    "$relDir/$stem"
                }
            TranslationSession.currentRelativeSourceDir = relDir.ifEmpty { null }
            val tokens = lexScannerTokens(text)
            if (tokens.isNotEmpty()) {
                ExternalModDeclTokenScanner(tokens).scanExternalModDecls(
                    relDir = relDir,
                    childDir = childDir,
                    inheritedDisabled = false,
                    skipCfgTest = skipCfgTest,
                    totalModDeclsOut = totalModDecls,
                    enabledModDeclsOut = enabledModDecls,
                )
            }
        }

        val disabled = linkedSetOf<String>()
        for ((prefix, total) in totalModDecls) {
            if (total > 0 && (enabledModDecls[prefix] ?: 0) == 0) {
                disabled += prefix
            }
        }
        return disabled
    } finally {
        TranslationSession.cfgTargetProfile = prevProfile
        TranslationSession.currentRelativeSourceDir = prevRelDir
    }
}

private class ExternalModDeclTokenScanner(
    trees: List<TokenTree>,
) : RustItemStreamScanner(trees) {
    fun scanRootLibDirectives(
        selfAliasesOut: MutableSet<String>,
        includedSubdirsOut: MutableList<String>,
    ) {
        var i = 0
        while (i < size) {
            if (identAt(i) == "extern" &&
                identAt(i + 1) == "crate" &&
                identAt(i + 2) == "self" &&
                identAt(i + 3) == "as"
            ) {
                val alias = cleanIdentAt(i + 4)
                if (alias != null) {
                    selfAliasesOut += alias
                    i += 5
                    continue
                }
            }
            val incGrp = if (identAt(i) == "include" && punctCharAt(i + 1) == '!') groupAt(i + 2) else null
            if (incGrp != null) {
                val litVal = RustTokenCursor(incGrp.stream().toList()).takeIf { it.size == 1 }?.stringLiteralAt(0)
                if (litVal != null && litVal.endsWith("/mod.rs")) {
                    val sub = litVal.removeSuffix("/mod.rs")
                    if (sub.isNotEmpty() && '/' !in sub && '\\' !in sub) {
                        includedSubdirsOut += sub
                    }
                }
                i += 3
                continue
            }
            i++
        }
    }

    fun extractPubModIdents(): List<String> {
        val result = mutableListOf<String>()
        var i = 0
        while (i < size) {
            val modDecl = matchModDeclAt(i)
            if (modDecl != null && modDecl.first) {
                result += modDecl.second
                i = modDecl.third
            } else {
                i++
            }
        }
        return result
    }

    fun scanExternalModDecls(
        relDir: String,
        childDir: String,
        inheritedDisabled: Boolean,
        skipCfgTest: Boolean,
        totalModDeclsOut: MutableMap<String, Int>,
        enabledModDeclsOut: MutableMap<String, Int>,
    ) {
        walkItemStream { idx, attrs ->
            val attrInspector = ScannerAttrGroupInspector(attrs)
            val selfDisabled = inheritedDisabled || attrInspector.hasSkippedAttrs(skipCfgTest = skipCfgTest)
            val modDecl = matchModDeclAt(idx)
            if (modDecl != null) {
                val rawMod = modDecl.second
                val pathOverride = attrInspector.extractPathAttrOverride()
                val targetPrefix =
                    when {
                        pathOverride != null -> {
                            val stripped = pathOverride.removeSuffix(".rs").removeSuffix(".RS").removeSuffix("/mod")
                            if (relDir.isEmpty()) stripped else "$relDir/$stripped"
                        }
                        childDir.isEmpty() -> rawMod
                        else -> "$childDir/$rawMod"
                    }
                totalModDeclsOut[targetPrefix] = (totalModDeclsOut[targetPrefix] ?: 0) + 1
                if (!selfDisabled) {
                    enabledModDeclsOut[targetPrefix] = (enabledModDeclsOut[targetPrefix] ?: 0) + 1
                }
                return@walkItemStream modDecl.third
            }
            val curIdent = identAt(idx)
            val nextGrp = groupAt(idx + 2)
            if ((curIdent == "cfg_if" || curIdent == "cfg_select" || curIdent == "cfg_select_nofmt") &&
                punctCharAt(idx + 1) == '!' &&
                (nextGrp?.delimiter() == Delimiter.Brace || nextGrp?.delimiter() == Delimiter.Parenthesis)
            ) {
                val innerTrees = nextGrp.stream().toList()
                val branchBodies =
                    if (curIdent == "cfg_select" || curIdent == "cfg_select_nofmt") {
                        partitionCfgSelectBranchBodies(innerTrees)
                    } else {
                        partitionCfgIfBranchBodies(innerTrees)
                    }
                if (branchBodies != null) {
                    for ((bodyTokens, isActive) in branchBodies) {
                        ExternalModDeclTokenScanner(bodyTokens).scanExternalModDecls(
                            relDir = relDir,
                            childDir = childDir,
                            inheritedDisabled = selfDisabled || !isActive,
                            skipCfgTest = skipCfgTest,
                            totalModDeclsOut = totalModDeclsOut,
                            enabledModDeclsOut = enabledModDeclsOut,
                        )
                    }
                    return@walkItemStream idx + 3
                }
            }
            null
        }
    }
}

internal fun selectActiveCfgIfBodies(innerTrees: List<TokenTree>): List<List<TokenTree>>? =
    partitionCfgIfBranchBodies(innerTrees)?.filter { it.second }?.map { it.first }

private fun partitionCfgIfBranchBodies(innerTrees: List<TokenTree>): List<Pair<List<TokenTree>, Boolean>>? =
    parseCfgIfArms(innerTrees)?.let(::partitionCfgBranchArms)

private class ScannerAttrGroupInspector(
    private val attrGroups: List<List<TokenTree>>,
) {
    fun hasSkippedAttrs(skipCfgTest: Boolean = shouldSkipCfgTestItemsInSession()): Boolean {
        for (attrTokens in attrGroups) {
            val cursor = RustTokenCursor(attrTokens)
            val innerGrp = if (cursor.size == 2 && cursor.identAt(0) == "cfg") cursor.groupAt(1, Delimiter.Parenthesis) else null
            if (innerGrp != null) {
                val inner = innerGrp.stream().toList()
                if (isDocOnlyCfgPredicateTokens(inner)) return true
                if (skipCfgTest && inner.size == 1 && (inner[0] as? TokenTree.Ident)?.value?.toString() == "test") return true
                if (evalCfgTriState(inner, forRuntimeCfgMacro = false) == false) return true
            }
        }
        return false
    }

    fun extractPathAttrOverride(): String? {
        for (attrTokens in attrGroups) {
            val c = RustTokenCursor(attrTokens)
            if (c.size == 3 && c.identAt(0) == "path" && c.punctCharAt(1) == '=') {
                val strVal = c.stringLiteralAt(2)
                if (!strVal.isNullOrBlank()) return strVal.replace('\\', '/').trimStart('/')
            }
        }
        return null
    }

    private fun reprBodies(): Sequence<RustTokenCursor> =
        attrGroups.asSequence().mapNotNull { attrTokens ->
            val c = RustTokenCursor(attrTokens)
            if (c.size == 2 && c.identAt(0) == "repr") {
                c.groupAt(1, Delimiter.Parenthesis)?.let { grp -> RustTokenCursor(grp.stream().toList()) }
            } else {
                null
            }
        }

    fun extractReprPackAlign(): Int? {
        var pack: Int? = null
        for (inner in reprBodies()) {
            for (idx in 0 until inner.size) {
                if (inner.identAt(idx) == "packed") {
                    val nextGrp = inner.groupAt(idx + 1, Delimiter.Parenthesis)
                    if (nextGrp != null) {
                        val argTokens = nextGrp.stream().toList()
                        val parsed = argTokens.firstOrNull()?.toString()?.toIntOrNull()
                        if (parsed != null && parsed > 0) {
                            pack = if (pack == null) parsed else minOf(pack, parsed)
                        }
                    } else {
                        pack = 1
                    }
                }
            }
        }
        return pack
    }

    fun hasReprTransparent(): Boolean =
        reprBodies().any { inner ->
            (0 until inner.size).any { idx -> inner.identAt(idx) == "transparent" }
        }

    fun hasReprSimd(): Boolean =
        reprBodies().any { inner ->
            (0 until inner.size).any { idx -> inner.identAt(idx) == "simd" }
        }

    fun hasDeriveDefault(): Boolean =
        attrGroups.any { attrTokens ->
            val c = RustTokenCursor(attrTokens)
            val grp = if (c.size == 2 && c.identAt(0) == "derive") c.groupAt(1, Delimiter.Parenthesis) else null
            if (grp != null) {
                val inner = RustTokenCursor(grp.stream().toList())
                (0 until inner.size).any { idx -> inner.identAt(idx) == "Default" }
            } else {
                false
            }
        }

    fun extractEnumReprKind(
        rawAbiMode: Boolean,
        defaultKind: String = "U32",
    ): String {
        for (inner in reprBodies()) {
            for (idx in 0 until inner.size) {
                val ident = inner.identAt(idx) ?: continue
                when (ident) {
                    "isize" -> return "ISIZE"
                    "usize" -> return "USIZE"
                    else -> {
                        val kind = SCANNER_RUST_TO_SCALAR_KIND[ident]
                        if (kind != null && kind !in NON_INT_ENUM_REPR_KINDS) {
                            return kind
                        }
                    }
                }
            }
        }
        return defaultKind
    }

    fun hasExplicitFixedWidthEnumRepr(): Boolean =
        reprBodies().any { inner ->
            (0 until inner.size).any { idx -> inner.identAt(idx) in FIXED_WIDTH_ENUM_REPR_IDENTS }
        }

    companion object {
        private val NON_INT_ENUM_REPR_KINDS = setOf("I128", "U128", "F32", "F64", "BOOL")
        private val FIXED_WIDTH_ENUM_REPR_IDENTS = setOf("i8", "u8", "i16", "u16", "i32", "u32", "i64", "u64")
    }
}

internal fun collectFfiTokenTypeIdents(
    trees: List<TokenTree>,
    rawAbiMode: Boolean,
    out: MutableSet<String>,
) {
    for (tt in trees) {
        when (tt) {
            is TokenTree.Ident -> {
                val raw = tt.value.toString().removePrefix("r#")
                out += raw
                out += KotlinNamingPolicy.Default.toTypeIdentifier(raw, allowRawAbi = rawAbiMode)
            }
            is TokenTree.Group -> collectFfiTokenTypeIdents(tt.value.stream().toList(), rawAbiMode, out)
            else -> {}
        }
    }
}

private val ASSOCIATED_TYPE_NAMES_IN_MACRO_BODIES = setOf("Item", "Output", "Source", "IntoIter", "Target", "Residual")

internal data class PendingPubUseLeaf(
    val subpkg: String,
    val rawModSegs: List<String>,
    val exportedRawName: String,
    val targetSegs: List<String>,
    val localChildMods: Set<String>,
    val isExternallyVisible: Boolean,
)

internal data class PendingModuleUse(
    val isPublic: Boolean,
    val leaf: UseLeaf,
    val isExternallyVisible: Boolean,
)

internal class ModuleTokenTreeScanner(
    private val sink: CrateTokenScanSink,
    private val externBlockMacroNames: Set<String> = emptySet(),
) {
    private val rawAbiMode: Boolean get() = sink.rawAbiMode
    private val finalStructs: Boolean get() = sink.finalStructs
    private val splitModuleRoots: Boolean get() = sink.splitModuleRoots

    fun scan(
        trees: List<TokenTree>,
        subpkg: String,
        topLevelSplitInlineMods: Set<String> = emptySet(),
        insideCEnumMacro: Boolean = false,
        insideExternBlock: Boolean = false,
        rawModSegs: List<String> = if (subpkg.isEmpty()) emptyList() else subpkg.split('.'),
        useScopeSubpkg: String = subpkg,
        useScopeRawModSegs: List<String> = rawModSegs,
        sharedLocalChildMods: MutableSet<String>? = null,
        sharedPendingUses: MutableList<PendingModuleUse>? = null,
    ) {
        val localChildMods = sharedLocalChildMods ?: linkedSetOf()
        val pendingUses = sharedPendingUses ?: mutableListOf()
        val cursor = RustItemHeaderTokenScanner(trees)
        val pendingAttrs = mutableListOf<List<TokenTree>>()
        var i = 0
        while (i < cursor.size) {
            cursor.consumeAttribute(i, pendingAttrs)?.let {
                i = it
                continue
            }
            val skippedByCfg = ScannerAttrGroupInspector(pendingAttrs).hasSkippedAttrs()

            val macroRulesDef = cursor.matchMacroRulesDefAt(i)
            if (macroRulesDef != null && macroRulesDef.first.isNotEmpty()) {
                if (!skippedByCfg) {
                    sink.registerSymbol(rustFunctionIdentToKotlin(macroRulesDef.first), subpkg)
                }
                i = macroRulesDef.second
                pendingAttrs.clear()
                continue
            }

            val externBraceIdx = cursor.matchExternBlockBraceIndex(i)
            if (externBraceIdx != null) {
                if (!skippedByCfg) {
                    val externInnerTrees = cursor.groupAt(externBraceIdx)!!.stream().toList()
                    collectFfiTokenTypeIdents(externInnerTrees, rawAbiMode, sink.ffiReferencedIdents)
                    scan(
                        trees = externInnerTrees,
                        subpkg = subpkg,
                        insideExternBlock = true,
                        rawModSegs = rawModSegs,
                        useScopeSubpkg = useScopeSubpkg,
                        useScopeRawModSegs = useScopeRawModSegs,
                        sharedLocalChildMods = localChildMods,
                        sharedPendingUses = pendingUses,
                    )
                }
                i = externBraceIdx + 1
                pendingAttrs.clear()
                continue
            }

            val macroGroupIdx = cursor.matchPathMacroGroupIndex(i)
            if (macroGroupIdx != null) {
                if (!skippedByCfg) {
                    val grp = cursor.groupAt(macroGroupIdx)!!
                    val innerTrees = grp.stream().toList()
                    val innerScanner = RustItemHeaderTokenScanner(innerTrees)
                    val linkFnIdent = innerScanner.extractLinkMacroFnIdent()
                    if (linkFnIdent != null) {
                        collectFfiTokenTypeIdents(innerTrees, rawAbiMode, sink.ffiReferencedIdents)
                        val ktLinkFn = rustFunctionIdentToKotlin(linkFnIdent)
                        sink.registerSymbol(ktLinkFn, subpkg)
                        val linkParams = innerScanner.extractLinkMacroFnParamTokenLists()
                        val linkRet = innerScanner.extractLinkMacroFnReturnType(rawAbiMode)
                        if (linkParams != null || linkRet != null) {
                            sink.registerFnSig(subpkg, ktLinkFn, linkParams, linkRet, true)
                        }
                    } else if (grp.delimiter() == Delimiter.Brace || grp.delimiter() == Delimiter.Parenthesis) {
                        val cfgIfBodies = selectActiveCfgIfBodies(innerTrees) ?: selectActiveCfgSelectBodies(innerTrees)
                        if (cfgIfBodies != null) {
                            for (branchBody in cfgIfBodies) {
                                scan(
                                    trees = branchBody,
                                    subpkg = subpkg,
                                    topLevelSplitInlineMods = topLevelSplitInlineMods,
                                    insideCEnumMacro = insideCEnumMacro,
                                    insideExternBlock = insideExternBlock,
                                    rawModSegs = rawModSegs,
                                    useScopeSubpkg = useScopeSubpkg,
                                    useScopeRawModSegs = useScopeRawModSegs,
                                    sharedLocalChildMods = localChildMods,
                                    sharedPendingUses = pendingUses,
                                )
                            }
                        } else if ((0 until innerScanner.size).any { innerScanner.identAt(it) == "pub" }) {
                            val macroLeafIdent = cursor.identAt(macroGroupIdx - 2)
                            scan(
                                trees = innerTrees,
                                subpkg = subpkg,
                                topLevelSplitInlineMods = topLevelSplitInlineMods,
                                insideCEnumMacro = insideCEnumMacro || macroLeafIdent == "c_enum",
                                insideExternBlock = insideExternBlock || (macroLeafIdent != null && macroLeafIdent in externBlockMacroNames),
                                rawModSegs = rawModSegs,
                                useScopeSubpkg = useScopeSubpkg,
                                useScopeRawModSegs = useScopeRawModSegs,
                                sharedLocalChildMods = localChildMods,
                                sharedPendingUses = pendingUses,
                            )
                        }
                    }
                }
                i = macroGroupIdx + 1
                if (cursor.punctCharAt(i) == ';') i++
                pendingAttrs.clear()
                continue
            }

            val nextItemIdx =
                tryScanDeclarationItem(
                    cursor = cursor,
                    trees = trees,
                    startIdx = i,
                    subpkg = subpkg,
                    topLevelSplitInlineMods = topLevelSplitInlineMods,
                    pendingAttrs = pendingAttrs,
                    skippedByCfg = skippedByCfg,
                    insideCEnumMacro = insideCEnumMacro,
                    insideExternBlock = insideExternBlock,
                    rawModSegs = rawModSegs,
                    useScopeSubpkg = useScopeSubpkg,
                    useScopeRawModSegs = useScopeRawModSegs,
                    localChildMods = localChildMods,
                    pendingUses = pendingUses,
                )
            if (nextItemIdx != null) {
                i = nextItemIdx
                pendingAttrs.clear()
                continue
            }

            if (cursor.punctCharAt(i) == ';' || cursor.groupAt(i, Delimiter.Brace) != null) {
                pendingAttrs.clear()
            }
            i++
        }
        if (sharedPendingUses == null && pendingUses.isNotEmpty()) {
            flushPendingModuleUses(
                pendingUses = pendingUses,
                localChildMods = localChildMods,
                useScopeSubpkg = useScopeSubpkg,
                useScopeRawModSegs = useScopeRawModSegs,
            )
        }
    }

    private fun flushPendingModuleUses(
        pendingUses: List<PendingModuleUse>,
        localChildMods: Set<String>,
        useScopeSubpkg: String,
        useScopeRawModSegs: List<String>,
    ) {
        val localUseAliases = linkedMapOf<String, List<String>>()

        fun resolveTargetSegs(rawSegs: List<String>): List<String> {
            val segs = rawSegs.map { it.removePrefix("r#") }
            if (segs.isEmpty()) return emptyList()
            val first = segs[0]
            if (first == "self") {
                return listOf("crate") + useScopeRawModSegs + segs.drop(1)
            }
            if (first == "super") {
                val supCount = segs.takeWhile { it == "super" }.size
                return if (supCount <= useScopeRawModSegs.size) {
                    listOf("crate") + useScopeRawModSegs.dropLast(supCount) + segs.drop(supCount)
                } else {
                    segs
                }
            }
            if (first == "crate" || first in sink.selfAliases) {
                return listOf("crate") + segs.drop(1)
            }
            localUseAliases[first]?.let { aliasTarget ->
                if (aliasTarget.lastOrNull() != first || aliasTarget.size > 1) {
                    return aliasTarget + segs.drop(1)
                }
            }
            if (first in localChildMods && first !in STDLIB_USE_CRATE_ROOTS) {
                return listOf("crate") + useScopeRawModSegs + segs
            }
            return segs
        }

        repeat(2) {
            for ((_, leaf) in pendingUses) {
                val leafLast = leaf.segments.lastOrNull()?.removePrefix("r#") ?: continue
                if (leafLast == "*") continue
                val boundRaw = (leaf.alias ?: leafLast).removePrefix("r#")
                val resolved = resolveTargetSegs(leaf.segments)
                if (resolved.size >= 2 || (resolved.size == 1 && leaf.segments.firstOrNull()?.removePrefix("r#") == "self")) {
                    if (boundRaw !in localUseAliases) {
                        localUseAliases[boundRaw] = resolved
                    }
                }
            }
        }

        if (localUseAliases.isNotEmpty()) {
            val scopeKey = useScopeRawModSegs.joinToString(".", transform = ::rustModuleIdentToKotlin)
            val aliases = sink.moduleUseAliases.getOrPut(scopeKey) { linkedMapOf() }
            for ((name, target) in localUseAliases) {
                if (target.first() != "super" && target.first() != "self") aliases.putIfMissing(name, target)
            }
        }

        for ((isPublic, leaf, isExternallyVisible) in pendingUses) {
            if (!isPublic || leaf.segments.isEmpty()) continue
            val resolved = resolveTargetSegs(leaf.segments)
            if (resolved.isEmpty()) continue
            if (resolved.last() == "*") {
                sink.rawPubUseGlobs.getOrPut(useScopeSubpkg) { mutableListOf() } += resolved.dropLast(1)
            } else {
                val exportedRaw = (leaf.alias ?: leaf.segments.last()).removePrefix("r#")
                sink.rawPubUseLeaves +=
                    PendingPubUseLeaf(
                        subpkg = useScopeSubpkg,
                        rawModSegs = useScopeRawModSegs,
                        exportedRawName = exportedRaw,
                        targetSegs = resolved,
                        localChildMods = localChildMods.toSet(),
                        isExternallyVisible = isExternallyVisible,
                    )
            }
        }
    }

    private fun tryScanDeclarationItem(
        cursor: RustItemHeaderTokenScanner,
        trees: List<TokenTree>,
        startIdx: Int,
        subpkg: String,
        topLevelSplitInlineMods: Set<String>,
        pendingAttrs: List<List<TokenTree>>,
        skippedByCfg: Boolean,
        insideCEnumMacro: Boolean,
        insideExternBlock: Boolean,
        rawModSegs: List<String>,
        useScopeSubpkg: String,
        useScopeRawModSegs: List<String>,
        localChildMods: MutableSet<String>,
        pendingUses: MutableList<PendingModuleUse>,
    ): Int? {
        val isPublic = cursor.identAt(startIdx) == "pub"
        val baseIdx = if (isPublic) cursor.copyOptionalPubVisibility(startIdx) else startIdx
        val traitQualIdx = cursor.skipQualifiers(baseIdx, TRAIT_QUALIFIERS)
        if (cursor.identAt(traitQualIdx) == "trait") {
            return scanTraitItem(cursor, traitQualIdx, subpkg, skippedByCfg)
        }
        if (!isPublic) {
            val implQualIdx = cursor.skipQualifiers(startIdx, IMPL_QUALIFIERS)
            if (cursor.identAt(implQualIdx) == "impl") {
                val endImplIdx = cursor.skipAfterItemHeader(implQualIdx + 1)
                if (!skippedByCfg) {
                    cursor.scanInherentImplAssociatedFunctions(implQualIdx, endImplIdx, subpkg, sink)
                }
                return endImplIdx
            }
        }
        return when (val kw = cursor.identAt(baseIdx)) {
            "use" ->
                if (!insideCEnumMacro && !insideExternBlock) {
                    val endIdx = cursor.skipAfterItemHeader(baseIdx + 1, semicolonOnly = true)
                    val semiIdx = endIdx - 1
                    if (!skippedByCfg && semiIdx > baseIdx + 1) {
                        var useSlice = trees.subList(baseIdx + 1, semiIdx)
                        if (useSlice.size >= 2 &&
                            (useSlice[0] as? TokenTree.Punct)?.value?.asChar() == ':' &&
                            (useSlice[1] as? TokenTree.Punct)?.value?.asChar() == ':'
                        ) {
                            useSlice = useSlice.drop(2)
                        }
                        val parsedTree = parse2(UseTree.Companion::parse, TokenStream.fromTokenTrees(useSlice)).getOrNull()
                        if (parsedTree != null) {
                            val leaves = mutableListOf<UseLeaf>()
                            collectUseLeaves(parsedTree, emptyList(), leaves)
                            val isExternallyVisible = isPublic && baseIdx == startIdx + 1
                            for (leaf in leaves) {
                                pendingUses += PendingModuleUse(isPublic, leaf, isExternallyVisible)
                            }
                        }
                    }
                    endIdx
                } else {
                    null
                }
            "mod" ->
                if (isPublic || cursor.identAt(baseIdx + 1) != null) {
                    scanModItem(
                        cursor = cursor,
                        modKwIdx = baseIdx,
                        subpkg = subpkg,
                        topLevelSplitInlineMods = topLevelSplitInlineMods,
                        skippedByCfg = skippedByCfg,
                        insideCEnumMacro = insideCEnumMacro,
                        insideExternBlock = insideExternBlock,
                        rawModSegs = rawModSegs,
                        useScopeSubpkg = useScopeSubpkg,
                        useScopeRawModSegs = useScopeRawModSegs,
                        localChildMods = localChildMods,
                    )
                } else {
                    null
                }
            "struct", "union" ->
                scanStructOrUnionItem(cursor, baseIdx, kw == "union", isPublic = isPublic, subpkg, pendingAttrs, skippedByCfg)
            "enum" ->
                scanEnumItem(cursor, baseIdx, isPublic = isPublic, subpkg, pendingAttrs, skippedByCfg, insideCEnumMacro)
            "type" ->
                // A private alias is recorded as a public one is: a public alias often names it, as ring's
                // `pub type Limb = bb::Word` reaches `type CompilerWord = u64`, and the chain stops where a
                // link is missing. A `type` with no `pub` under one of these names is an associated type that
                // a macro body carries, not an alias of the module.
                if (isPublic || cursor.identAt(baseIdx + 1) !in ASSOCIATED_TYPE_NAMES_IN_MACRO_BODIES) {
                    cursor.scanTypeAliasDeclaration(baseIdx, subpkg, skippedByCfg, sink)
                } else {
                    cursor.skipAfterItemHeader(baseIdx + 1, semicolonOnly = true)
                }
            "const" -> {
                val afterConstText = cursor.identAt(baseIdx + 1)
                val isConstFn =
                    if (isPublic) {
                        afterConstText == "fn" || afterConstText == "unsafe" || afterConstText == "extern"
                    } else {
                        cursor.findFnIdentAfterQualifiers(baseIdx) != null
                    }
                if (isConstFn) {
                    scanFnItem(cursor, if (isPublic) baseIdx + 1 else baseIdx, subpkg, skippedByCfg, insideExternBlock)
                } else {
                    scanConstOrStaticValueItem(cursor, baseIdx + 1, subpkg, skippedByCfg)
                }
            }
            "static" -> {
                var idIdx = baseIdx + 1
                if (cursor.identAt(idIdx) == "mut") idIdx++
                scanConstOrStaticValueItem(cursor, idIdx, subpkg, skippedByCfg)
            }
            "fn", "unsafe", "async", "extern" ->
                if (isPublic || cursor.findFnIdentAfterQualifiers(baseIdx) != null) {
                    scanFnItem(cursor, baseIdx, subpkg, skippedByCfg, insideExternBlock)
                } else {
                    null
                }
            else -> null
        }
    }

    private fun scanModItem(
        cursor: RustItemHeaderTokenScanner,
        modKwIdx: Int,
        subpkg: String,
        topLevelSplitInlineMods: Set<String>,
        skippedByCfg: Boolean,
        insideCEnumMacro: Boolean,
        insideExternBlock: Boolean,
        rawModSegs: List<String>,
        useScopeSubpkg: String,
        useScopeRawModSegs: List<String>,
        localChildMods: MutableSet<String>,
    ): Int {
        val rawMod = cursor.cleanIdentAt(modKwIdx + 1)
        val inlineGrp = cursor.groupAt(modKwIdx + 2)
        if (rawMod != null && !skippedByCfg) {
            localChildMods += rawMod
        }
        if (rawMod != null && !skippedByCfg && rawMod !in IGNORED_SCANNER_MOD_NAMES) {
            val modKt = rustModuleIdentToKotlin(rawMod.replace('-', '_'))
            val childSub = if (subpkg.isEmpty()) modKt else "$subpkg.$modKt"
            val childUseSub = if (useScopeSubpkg.isEmpty()) modKt else "$useScopeSubpkg.$modKt"
            val isSplitInlineMod =
                splitModuleRoots &&
                    inlineGrp != null &&
                    inlineGrp.delimiter() == Delimiter.Brace &&
                    rawMod in topLevelSplitInlineMods
            if ((inlineGrp == null || isSplitInlineMod) && modKt.isNotEmpty()) {
                sink.subpkgToRawLeaf.putIfMissing(childSub, rawMod)
            }
            if (inlineGrp != null && inlineGrp.delimiter() == Delimiter.Brace) {
                scan(
                    trees = inlineGrp.stream().toList(),
                    subpkg = if (isSplitInlineMod && modKt.isNotEmpty()) childSub else subpkg,
                    insideCEnumMacro = insideCEnumMacro,
                    insideExternBlock = insideExternBlock,
                    rawModSegs = rawModSegs + rawMod,
                    useScopeSubpkg = if (modKt.isNotEmpty()) childUseSub else useScopeSubpkg,
                    useScopeRawModSegs = useScopeRawModSegs + rawMod,
                )
            }
        }
        return cursor.skipAfterItemHeader(modKwIdx + 1)
    }

    private fun scanStructOrUnionItem(
        cursor: RustItemHeaderTokenScanner,
        kwIdx: Int,
        isUnion: Boolean,
        isPublic: Boolean,
        subpkg: String,
        pendingAttrs: List<List<TokenTree>>,
        skippedByCfg: Boolean,
    ): Int {
        val rawIdent = cursor.identAt(kwIdx + 1)
        if (rawIdent != null && !skippedByCfg) {
            val ktType = KotlinNamingPolicy.Default.toTypeIdentifier(rawIdent, allowRawAbi = rawAbiMode)
            if (isPublic) {
                sink.registerSymbol(ktType, subpkg)
            }
            val afterIdent = kwIdx + 2
            val headerParams = cursor.extractHeaderGenericTypeParams(afterIdent, rawAbiMode)
            val genTypeParams = headerParams.paramNames
            val afterGenericsIdx = headerParams.nextIdx
            sink.recordOwnerDefaultTypeArgs(ktType, subpkg, headerParams.defaultTypeArgs)
            val hasAnyGenerics = afterGenericsIdx > afterIdent
            val bodyGroup = cursor.findStructOrUnionBodyGroup(afterGenericsIdx)
            if (isPublic && !hasAnyGenerics) {
                val attrInspector = ScannerAttrGroupInspector(pendingAttrs)
                val hasZeroArgCtor =
                    rawAbiMode ||
                        finalStructs ||
                        attrInspector.hasReprSimd() ||
                        bodyGroup == null ||
                        bodyGroup.stream().toList().isEmpty()
                if (rawIdent.removePrefix("r#") != "c_void") {
                    when {
                        hasZeroArgCtor -> sink.putScopedDefault(subpkg, ktType, "$ktType()")
                        attrInspector.hasDeriveDefault() -> sink.putScopedDefault(subpkg, ktType, "$ktType.default()")
                    }
                }
                if (bodyGroup != null) {
                    val parsedFields =
                        RustItemHeaderTokenScanner.parseRecordFieldsFromGroup(
                            bodyGroup = bodyGroup,
                            rawAbiMode = rawAbiMode,
                            structFieldTypesOut = sink.structFieldTypes,
                            ownerKtType = ktType,
                            subpkg = subpkg,
                            isUnion = isUnion,
                            nullableStructFieldsOut = sink.nullableStructFields,
                        )
                    if (!isUnion) {
                        val fieldList = parsedFields.map { it.ktName }
                        if (subpkg.isNotEmpty()) {
                            sink.structFieldNames.putIfMissing("$subpkg.$ktType", fieldList)
                        }
                        if (sink.symbolSubpackages[ktType].orEmpty().size <= 1) {
                            sink.structFieldNames.putIfMissing(ktType, fieldList)
                        }
                    }
                    if (parsedFields.isNotEmpty()) {
                        for (fieldDecl in parsedFields) {
                            collectFfiTokenTypeIdents(fieldDecl.typeTokens, rawAbiMode, sink.ffiReferencedIdents)
                        }
                        val decl =
                            RawRecordTokenDecl(
                                subpkg = subpkg,
                                ktName = ktType,
                                isUnion = isUnion,
                                packAlign = attrInspector.extractReprPackAlign(),
                                fields = parsedFields,
                            )
                        val scopedKey = if (subpkg.isEmpty()) ktType else "$subpkg.$ktType"
                        sink.recordDecls.putIfMissing(scopedKey, decl)
                        sink.recordDeclsBySimple.putIfMissing(ktType, decl)
                        if (!isUnion && attrInspector.hasReprTransparent()) {
                            val nonPhantom =
                                parsedFields.filterNot { field ->
                                    RustTypeSliceInspector(field.typeTokens).extractLeadingPathIdents(0).first.lastOrNull() == "PhantomData"
                                }
                            if (nonPhantom.size == 1) {
                                val onlyField = nonPhantom[0]
                                sink.transparentNewtypeDecls +=
                                    RawTransparentNewtypeDecl(
                                        subpkg = subpkg,
                                        ktName = ktType,
                                        fieldKtName = onlyField.ktName,
                                        typeTokens = onlyField.typeTokens,
                                    )
                            }
                        }
                    }
                }
            } else if (bodyGroup != null) {
                val parsedFields =
                    RustItemHeaderTokenScanner.parseRecordFieldsFromGroup(
                        bodyGroup = bodyGroup,
                        rawAbiMode = rawAbiMode,
                        structFieldTypesOut = sink.structFieldTypes,
                        ownerKtType = ktType,
                        subpkg = subpkg,
                        isUnion = isUnion,
                        excludedTypeParamNames = genTypeParams,
                        nullableStructFieldsOut = sink.nullableStructFields,
                    )
                for (fieldDecl in parsedFields) {
                    collectFfiTokenTypeIdents(fieldDecl.typeTokens, rawAbiMode, sink.ffiReferencedIdents)
                }
                if (!isUnion) {
                    val fieldList = parsedFields.map { it.ktName }
                    if (subpkg.isNotEmpty()) {
                        sink.structFieldNames.putIfMissing("$subpkg.$ktType", fieldList)
                    }
                    if (sink.symbolSubpackages[ktType].orEmpty().size <= 1) {
                        sink.structFieldNames.putIfMissing(ktType, fieldList)
                    }
                }
            }
        }
        return cursor.skipAfterItemHeader(kwIdx + 1)
    }

    private fun scanEnumItem(
        cursor: RustItemHeaderTokenScanner,
        kwIdx: Int,
        isPublic: Boolean,
        subpkg: String,
        pendingAttrs: List<List<TokenTree>>,
        skippedByCfg: Boolean,
        insideCEnumMacro: Boolean,
    ): Int {
        val rawIdent = cursor.identAt(kwIdx + 1)
        if (rawIdent != null && !skippedByCfg) {
            val ktType = KotlinNamingPolicy.Default.toTypeIdentifier(rawIdent, allowRawAbi = rawAbiMode)
            if (isPublic) {
                sink.registerSymbol(ktType, subpkg)
            }
            val afterIdent = kwIdx + 2
            cursor.scanEnumVariantTypeArities(afterIdent, subpkg, ktType, sink)
            if (isPublic) {
                val hasGenerics = cursor.punctCharAt(afterIdent) == '<'
                val braceGrp = cursor.groupAt(afterIdent, Delimiter.Brace)
                val attrInspector = ScannerAttrGroupInspector(pendingAttrs)
                if (insideCEnumMacro) {
                    val reprKind = attrInspector.extractEnumReprKind(rawAbiMode, defaultKind = "I32")
                    sink.putScopedNumericKind(subpkg, ktType, reprKind)
                    sink.putScopedDefault(subpkg, ktType, if (reprKind.startsWith("U")) "0u" else "0")
                    if (braceGrp != null) {
                        val bodyCursor = RustTokenCursor(braceGrp.stream().toList())
                        for (bIdx in 0 until bodyCursor.size - 1) {
                            if (bodyCursor.identAt(bIdx) == "pub") {
                                val vIdent = bodyCursor.identAt(bIdx + 1)
                                if (vIdent != null) {
                                    val ktVar = KotlinNamingPolicy.Default.toConstIdentifier(vIdent)
                                    sink.registerSymbol(ktVar, subpkg)
                                    sink.putScopedNumericKind(subpkg, ktVar, reprKind)
                                }
                            }
                        }
                    }
                } else if (!hasGenerics && braceGrp != null) {
                    val enumBodyTokens = braceGrp.stream().toList()
                    if (enumBodyTokens.isEmpty()) {
                        sink.opaqueExternEnumDecls += subpkg to ktType
                    } else if (RustTypeSliceInspector(enumBodyTokens).isFieldlessNonEmptyEnumBody()) {
                        val reprKind = attrInspector.extractEnumReprKind(rawAbiMode)
                        val scopedKey = if (subpkg.isEmpty()) ktType else "$subpkg.$ktType"
                        if (rawAbiMode || finalStructs) {
                            sink.simpleEnumReprs.putIfMissing(scopedKey, reprKind)
                            sink.putScopedDefault(subpkg, ktType, "$ktType.entries.first()")
                        } else if (attrInspector.hasExplicitFixedWidthEnumRepr()) {
                            sink.simpleEnumReprs.putIfMissing(scopedKey, reprKind)
                        }
                    }
                }
            }
        }
        return cursor.skipAfterItemHeader(kwIdx + 1)
    }

    private fun scanTraitItem(
        cursor: RustItemHeaderTokenScanner,
        traitKwIdx: Int,
        subpkg: String,
        skippedByCfg: Boolean,
    ): Int {
        val rawIdent = cursor.identAt(traitKwIdx + 1)
        if (rawIdent != null && !skippedByCfg) {
            val ktTrait = KotlinNamingPolicy.Default.toTypeIdentifier(rawIdent, allowRawAbi = rawAbiMode)
            sink.registerSymbol(ktTrait, subpkg)
            cursor.scanTraitTokenMetadata(traitKwIdx + 2, subpkg, ktTrait, sink)
        }
        return cursor.skipAfterItemHeader(traitKwIdx + 1)
    }

    private fun scanFnItem(
        cursor: RustItemHeaderTokenScanner,
        qualStartIdx: Int,
        subpkg: String,
        skippedByCfg: Boolean,
        insideExternBlock: Boolean,
    ): Int {
        val fnIdent = cursor.findFnIdentAfterQualifiers(qualStartIdx)
        val endFnIdx = cursor.skipAfterItemHeader(qualStartIdx)
        if (fnIdent != null && !skippedByCfg) {
            val ktFn = rustFunctionIdentToKotlin(fnIdent)
            sink.registerSymbol(ktFn, subpkg)
            val pLists = cursor.extractNonMethodFnParamTokenLists(qualStartIdx)
            val retTy = cursor.extractFnReturnTypeFromHeader(qualStartIdx, endFnIdx, rawAbiMode, insideExternBlock = insideExternBlock)
            if (pLists != null || retTy != null) {
                sink.registerFnSig(subpkg, ktFn, pLists, retTy, insideExternBlock)
            }
            val constSpecs = cursor.extractFnConstParamSpecsFromHeader(qualStartIdx)
            if (pLists != null && constSpecs.isNotEmpty()) {
                val constNames = constSpecs.map { it.second }
                val arrayBindings = computeScannerConstArrayBindings(constSpecs, pLists)
                sink.registerFnConstParams(subpkg, ktFn, pLists.size, constNames, arrayBindings)
            }
        }
        return endFnIdx
    }

    private fun scanConstOrStaticValueItem(
        cursor: RustItemHeaderTokenScanner,
        idIdx: Int,
        subpkg: String,
        skippedByCfg: Boolean,
    ): Int {
        val rawIdent = cursor.identAt(idIdx)
        val endIdx = cursor.skipAfterItemHeader(idIdx, semicolonOnly = true)
        if (rawIdent != null && rawIdent != "_" && rawIdent !in RustItemHeaderTokenScanner.SCANNER_ITEM_KEYWORDS && !skippedByCfg) {
            val ktConst = KotlinNamingPolicy.Default.toConstIdentifier(rawIdent)
            sink.registerSymbol(ktConst, subpkg)
            cursor.extractConstOrStaticTypeLeaf(idIdx, endIdx)?.let { leaf ->
                sink.constLeafTargets += Triple(subpkg, ktConst, leaf)
            }
        }
        return endIdx
    }

    companion object {
        private val IGNORED_SCANNER_MOD_NAMES = setOf("tests", "test", "private", "sealed")
        private val STDLIB_USE_CRATE_ROOTS = setOf("core", "alloc", "std")
        private val TRAIT_QUALIFIERS = setOf("const", "unsafe", "auto")
        private val IMPL_QUALIFIERS = setOf("const", "unsafe", "default")
    }
}

internal data class HeaderGenericTypeParams(
    val paramNames: Set<String>,
    val typeArity: Int,
    val nextIdx: Int,
    val defaultTypeArgs: List<String?> = emptyList(),
)

internal open class RustTypeSliceInspector(
    trees: List<TokenTree>,
) : RustTokenCursor(trees) {
    fun stripLeadingScannerAttrs(): List<TokenTree> {
        var i = 0
        val attrs = mutableListOf<List<TokenTree>>()
        while (punctCharAt(i) == '#' && groupAt(i + 1, Delimiter.Bracket) != null) {
            attrs += groupAt(i + 1, Delimiter.Bracket)!!.stream().toList()
            i += 2
        }
        if (ScannerAttrGroupInspector(attrs).hasSkippedAttrs()) return emptyList()
        return if (i == 0) trees else trees.subList(i, size)
    }

    fun unwrapPaddingOrMaybeUninit(): List<TokenTree> {
        if (trees.isEmpty()) return trees
        val lastIdentIdx = findPathTailIdentIndex() ?: return trees
        val tailName = identAt(lastIdentIdx)
        if (tailName != "Padding" && tailName != "MaybeUninit") return trees
        if (punctCharAt(lastIdentIdx + 1) != '<' || punctCharAt(size - 1) != '>') return trees
        val inner = trees.subList(lastIdentIdx + 2, size - 1)
        return if (inner.isNotEmpty()) RustTypeSliceInspector(inner).unwrapPaddingOrMaybeUninit() else trees
    }

    fun extractOptionAngleInnerTokens(): List<TokenTree>? {
        val tailIdx = findPathTailIdentIndex() ?: return null
        if (identAt(tailIdx) != "Option") return null
        if (punctCharAt(tailIdx + 1) != '<' || punctCharAt(size - 1) != '>') return null
        val inner = trees.subList(tailIdx + 2, size - 1)
        return inner.takeIf { it.isNotEmpty() }
    }

    fun extractPaddingAngleInnerTokens(): List<TokenTree>? {
        val tailIdx = findPathTailIdentIndex() ?: return null
        if (identAt(tailIdx) != "Padding") return null
        if (punctCharAt(tailIdx + 1) != '<' || punctCharAt(size - 1) != '>') return null
        val inner = trees.subList(tailIdx + 2, size - 1)
        return inner.takeIf { it.isNotEmpty() }
    }

    fun extractResultAngleInnerTokens(): Pair<List<TokenTree>, List<TokenTree>>? {
        val tailIdx = findPathTailIdentIndex() ?: return null
        if (identAt(tailIdx) != "Result") return null
        if (punctCharAt(tailIdx + 1) != '<' || punctCharAt(size - 1) != '>') return null
        val inner = trees.subList(tailIdx + 2, size - 1)
        if (inner.isEmpty()) return null
        val parts = RustTokenCursor(inner).splitByTopLevelPunct(',')
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) return null
        return parts[0] to parts[1]
    }

    fun isVariadicDotsClause(): Boolean {
        val stripped = stripLeadingScannerAttrs()
        return stripped.size == 3 && stripped.all { (it as? TokenTree.Punct)?.value?.asChar() == '.' }
    }

    fun extractBareFnParamTypeTokens(): List<TokenTree> {
        val stripped = stripLeadingScannerAttrs()
        val c = RustTokenCursor(stripped)
        if (c.size >= 3 && c.identAt(0) != null && c.isSingleColonAt(1)) {
            return stripped.subList(2, c.size)
        }
        if (c.size >= 4 && c.identAt(0) == "mut" && c.identAt(1) != null && c.isSingleColonAt(2)) {
            return stripped.subList(3, c.size)
        }
        return stripped
    }

    fun tryParseBareFnTokens(): Pair<List<List<TokenTree>>, List<TokenTree>>? {
        val stripped = stripLeadingScannerAttrs()
        val c = RustTokenCursor(stripped)
        var i = 0
        if (c.identAt(i) == "for" && c.punctCharAt(i + 1) == '<') {
            i = c.skipBalancedAngles(i + 1) ?: c.size
        }
        if (c.identAt(i) == "unsafe") i++
        if (c.identAt(i) == "extern") {
            i++
            if (stripped.getOrNull(i) is TokenTree.Literal) i++
        }
        if (c.identAt(i) != "fn") return null
        val paramsGroup = c.groupAt(i + 1, Delimiter.Parenthesis) ?: return null
        val paramClauses =
            RustTokenCursor(paramsGroup.stream().toList())
                .splitByTopLevelPunct(',')
                .filter { it.isNotEmpty() && !RustTypeSliceInspector(it).isVariadicDotsClause() }
                .map { clause -> RustTypeSliceInspector(clause).extractBareFnParamTypeTokens() }
        val afterParams = i + 2
        val retTokens =
            if (afterParams + 1 < c.size && c.punctCharAt(afterParams) == '-' && c.punctCharAt(afterParams + 1) == '>') {
                stripped.subList(afterParams + 2, c.size)
            } else {
                emptyList()
            }
        return paramClauses to retTokens
    }

    fun isResultReturnSlice(): Boolean {
        val (pathIdents, _) = extractLeadingPathIdents(0)
        if (pathIdents.lastOrNull() != "Result") return false
        return pathIdents.getOrNull(pathIdents.lastIndex - 1) != "fmt"
    }

    fun isFieldlessNonEmptyEnumBody(): Boolean {
        var variantCount = 0
        for (clause in splitByTopLevelPunct(',')) {
            val stripped = RustTypeSliceInspector(clause).stripLeadingScannerAttrs()
            if (stripped.isEmpty()) continue
            variantCount++
            val c = RustTokenCursor(stripped)
            for (idx in 0 until c.size) {
                val delim = c.groupAt(idx)?.delimiter()
                if (delim == Delimiter.Brace || delim == Delimiter.Parenthesis) return false
                if (c.punctCharAt(idx) == '=') break
            }
        }
        return variantCount > 0
    }

    fun containsExcludedTypeParam(excludedTypeParamNames: Set<String>): Boolean {
        if (excludedTypeParamNames.isEmpty()) return false
        for (idx in trees.indices) {
            when (val tt = trees[idx]) {
                is TokenTree.Ident -> if (tt.value.toString().removePrefix("r#") in excludedTypeParamNames) return true
                is TokenTree.Group -> {
                    val subTokens = extractBracketArrayTypeAndLen(idx)?.first ?: tt.value.stream().toList()
                    if (RustTypeSliceInspector(subTokens).containsExcludedTypeParam(excludedTypeParamNames)) return true
                }
                else -> Unit
            }
        }
        return false
    }

    fun mapFieldTypeQuick(
        rawAbiMode: Boolean,
        selfOwnerKt: String? = null,
        insideExternBlock: Boolean = false,
        numericKinds: Map<String, String>? = null,
        subpkg: String = "",
    ): String? {
        if (trees.isEmpty()) return null
        val afterPub = stripLeadingPubVisibility()
        if (afterPub.size != size) {
            return RustTypeSliceInspector(afterPub).mapFieldTypeQuick(
                rawAbiMode = rawAbiMode,
                selfOwnerKt = selfOwnerKt,
                insideExternBlock = insideExternBlock,
                numericKinds = numericKinds,
                subpkg = subpkg,
            )
        }
        if (isUnitParens()) return "Unit"
        if (punctCharAt(0) == '&') {
            var idx = 1
            if (punctCharAt(idx) == '\'' && identAt(idx + 1) != null) idx += 2
            if (identAt(idx) == "mut") idx++
            if (idx < size) {
                val refInner = RustTypeSliceInspector(trees.subList(idx, size))
                if (refInner.simplePathLeafIdent() == "str") return "String"
                val bracketGrp = refInner.groupAt(0, Delimiter.Bracket)
                if (refInner.size == 1 && bracketGrp != null && refInner.extractBracketArrayTypeAndLen(0) == null) {
                    val elemKt =
                        RustTypeSliceInspector(bracketGrp.stream().toList()).mapFieldTypeQuick(
                            rawAbiMode = rawAbiMode,
                            selfOwnerKt = selfOwnerKt,
                            insideExternBlock = insideExternBlock,
                            numericKinds = numericKinds,
                            subpkg = subpkg,
                        )
                    return elemKt?.let { if (rawAbiMode) "List<$it>" else "SliceRef<$it>" }
                }
                return refInner.mapFieldTypeQuick(
                    rawAbiMode = rawAbiMode,
                    selfOwnerKt = selfOwnerKt,
                    insideExternBlock = insideExternBlock,
                    numericKinds = numericKinds,
                    subpkg = subpkg,
                )
            }
        }
        val optionInner = extractOptionAngleInnerTokens()
        if (optionInner != null) {
            val innerKt =
                RustTypeSliceInspector(optionInner).mapFieldTypeQuick(
                    rawAbiMode = rawAbiMode,
                    selfOwnerKt = selfOwnerKt,
                    insideExternBlock = insideExternBlock,
                    numericKinds = numericKinds,
                    subpkg = subpkg,
                ) ?: return null
            return if (innerKt.endsWith("?")) innerKt else "$innerKt?"
        }
        val resultInner = extractResultAngleInnerTokens()
        if (resultInner != null) {
            val okKt =
                RustTypeSliceInspector(resultInner.first).mapFieldTypeQuick(
                    rawAbiMode = rawAbiMode,
                    selfOwnerKt = selfOwnerKt,
                    insideExternBlock = insideExternBlock,
                    numericKinds = numericKinds,
                    subpkg = subpkg,
                ) ?: "*"
            val errKt =
                RustTypeSliceInspector(resultInner.second).mapFieldTypeQuick(
                    rawAbiMode = rawAbiMode,
                    selfOwnerKt = selfOwnerKt,
                    insideExternBlock = insideExternBlock,
                    numericKinds = numericKinds,
                    subpkg = subpkg,
                ) ?: "*"
            return "Result<$okKt, $errKt>"
        }
        val paddingInner = extractPaddingAngleInnerTokens()
        if (paddingInner != null) {
            return RustTypeSliceInspector(paddingInner).mapFieldTypeQuick(
                rawAbiMode = rawAbiMode,
                selfOwnerKt = selfOwnerKt,
                insideExternBlock = insideExternBlock,
                numericKinds = numericKinds,
                subpkg = subpkg,
            )
        }
        if (punctCharAt(0) == '*') {
            if (rawAbiMode) return "Long"
            val mutOrConst = identAt(1)
            val ptrWrapper = if (mutOrConst == "mut") "MutPtr" else "ConstPtr"
            val pointeeStart = if (mutOrConst == "mut" || mutOrConst == "const") 2 else 1
            val pointeeSlice = RustTypeSliceInspector(trees.subList(pointeeStart, size))
            if (pointeeSlice.punctCharAt(0) == '*') {
                val innerPointee =
                    pointeeSlice.mapFieldTypeQuick(
                        rawAbiMode = false,
                        selfOwnerKt = selfOwnerKt,
                        insideExternBlock = insideExternBlock,
                        numericKinds = numericKinds,
                        subpkg = subpkg,
                    ) ?: "CVoid"
                return "$ptrWrapper<$innerPointee>"
            }
            val pointeeLeaf = pointeeSlice.simplePathLeafIdent() ?: return "$ptrWrapper<CVoid>"
            val pointeeKt =
                when (pointeeLeaf) {
                    "c_void" -> "CVoid"
                    "usize" -> "Usize"
                    "isize" -> "Isize"
                    "Self" -> selfOwnerKt ?: "CVoid"
                    else -> {
                        val kind = SCANNER_RUST_TO_SCALAR_KIND[pointeeLeaf] ?: SCANNER_C_ALIAS_TO_SCALAR_KIND[pointeeLeaf]
                        kind?.let { SCANNER_SCALAR_DESCRIPTORS_BY_KIND[it]?.kotlinType }
                            ?: KotlinNamingPolicy.Default.toTypeIdentifier(pointeeLeaf, allowRawAbi = false).ifEmpty { "CVoid" }
                    }
                }
            return "$ptrWrapper<$pointeeKt>"
        }
        if (identAt(0) == "impl" || identAt(0) == "dyn") {
            if (size <= 1) return null
            val rawBounds =
                RustTokenCursor(trees.subList(1, size)).splitByTopLevelPunct('+').filter { bound ->
                    val bc = RustTokenCursor(bound)
                    bc.size > 0 &&
                        bc.punctCharAt(0) != '\'' &&
                        bc.identAt(0) !in setOf("Send", "Sync", "Unpin", "Sized", "use")
                }
            if (rawBounds.isEmpty()) return null
            val chosenBound =
                rawBounds.firstOrNull { bound ->
                    val bc = RustTokenCursor(bound)
                    bc.findPathTailIdentIndex()?.let { bc.cleanIdentAt(it) } == "AsRef"
                } ?: rawBounds.first()
            return RustTypeSliceInspector(chosenBound).mapFieldTypeQuick(
                rawAbiMode = rawAbiMode,
                selfOwnerKt = selfOwnerKt,
                insideExternBlock = insideExternBlock,
                numericKinds = numericKinds,
                subpkg = subpkg,
            )
        }
        val arraySpec = if (size == 1) extractBracketArrayTypeAndLen(0) else null
        if (arraySpec != null) {
            val innerInspector = RustTypeSliceInspector(arraySpec.first)
            val elemLeaf = RustTokenCursor(arraySpec.first).simplePathLeafIdent()
            val elemKt = elemLeaf?.let { KotlinNamingPolicy.Default.toTypeIdentifier(it, allowRawAbi = rawAbiMode) }
            val resolvedElemKind =
                if (elemKt != null && numericKinds != null) {
                    (if (subpkg.isNotEmpty()) numericKinds["$subpkg.$elemKt"] else null) ?: numericKinds[elemKt]
                } else {
                    null
                }
            if (resolvedElemKind != null && resolvedElemKind != "BOOL") {
                if (rawAbiMode) {
                    SCANNER_SCALAR_DESCRIPTORS_BY_KIND[resolvedElemKind]?.arrayType?.let { return it }
                } else {
                    SCANNER_SCALAR_DESCRIPTORS_BY_KIND[resolvedElemKind]?.kotlinType?.let { return "RustArray<$it>" }
                }
            }
            return when (elemLeaf) {
                "usize" -> if (rawAbiMode) "ULongArray" else "RustArray<Usize>"
                "isize" -> if (rawAbiMode) "LongArray" else "RustArray<Isize>"
                else -> {
                    val kind = elemLeaf?.let { SCANNER_RUST_TO_SCALAR_KIND[it] ?: SCANNER_C_ALIAS_TO_SCALAR_KIND[it] }
                    kind?.let { k ->
                        if (rawAbiMode) {
                            SCANNER_SCALAR_DESCRIPTORS_BY_KIND[k]?.arrayType
                        } else {
                            SCANNER_SCALAR_DESCRIPTORS_BY_KIND[k]?.kotlinType?.let { "RustArray<$it>" }
                        }
                    }
                        ?: if (!rawAbiMode) {
                            innerInspector
                                .mapFieldTypeQuick(
                                    rawAbiMode = false,
                                    selfOwnerKt = selfOwnerKt,
                                    insideExternBlock = insideExternBlock,
                                    numericKinds = numericKinds,
                                    subpkg = subpkg,
                                )?.let { "RustArray<$it>" }
                        } else {
                            null
                        }
                }
            }
        }
        if (size == 1) {
            groupAt(0, Delimiter.Bracket)?.let { bracketGrp ->
                val elemKt =
                    RustTypeSliceInspector(bracketGrp.stream().toList()).mapFieldTypeQuick(
                        rawAbiMode = rawAbiMode,
                        selfOwnerKt = selfOwnerKt,
                        insideExternBlock = insideExternBlock,
                        numericKinds = numericKinds,
                        subpkg = subpkg,
                    )
                return elemKt?.let { if (rawAbiMode) "List<$it>" else "SliceRef<$it>" }
            }
            groupAt(0, Delimiter.Parenthesis)?.let { parenGrp ->
                val innerToks = parenGrp.stream().toList()
                val rawElems = RustTokenCursor(innerToks).splitByTopLevelPunct(',')
                if (rawElems.size in 2..3) {
                    val mappedElems =
                        rawElems.map { elemToks ->
                            RustTypeSliceInspector(elemToks).mapFieldTypeQuick(
                                rawAbiMode = rawAbiMode,
                                selfOwnerKt = selfOwnerKt,
                                insideExternBlock = insideExternBlock,
                                numericKinds = numericKinds,
                                subpkg = subpkg,
                            ) ?: return@let null
                        }
                    return when (mappedElems.size) {
                        2 -> "Pair<${mappedElems[0]}, ${mappedElems[1]}>"
                        3 -> "Triple<${mappedElems[0]}, ${mappedElems[1]}, ${mappedElems[2]}>"
                        else -> null
                    }
                }
            }
        }
        val tailIdx = findPathTailIdentIndex() ?: return null
        if (tailIdx + 1 < size && punctCharAt(tailIdx + 1) != '<') return null
        val pathIdents = extractLeadingPathIdents(0).first
        val leaf = cleanIdentAt(tailIdx) ?: return null
        if (leaf == "Self") return selfOwnerKt
        val baseKt =
            when (leaf) {
                "usize" -> "Usize"
                "isize" -> "Isize"
                else -> {
                    val kind = SCANNER_RUST_TO_SCALAR_KIND[leaf]
                    kind?.let { SCANNER_SCALAR_DESCRIPTORS_BY_KIND[it]?.kotlinType }
                        ?: KotlinNamingPolicy.Default.toTypeIdentifier(leaf, allowRawAbi = rawAbiMode).takeIf { it.isNotEmpty() }
                }
            } ?: return null
        if (pathIdents.size >= 2 &&
            punctCharAt(tailIdx + 1) != '<' &&
            SCANNER_RUST_TO_SCALAR_KIND[leaf] == null &&
            baseKt == selfOwnerKt &&
            pathIdents.first().firstOrNull()?.isLowerCase() == true &&
            pathIdents.first() !in setOf("crate", "super", "self", "core", "std", "alloc")
        ) {
            val relMod = pathIdents.dropLast(1).joinToString(".") { rustModuleIdentToKotlin(it.replace('-', '_')) }
            val fullMod = if (subpkg.isEmpty()) relMod else "$subpkg.$relMod"
            return "$fullMod.$baseKt"
        }
        if (leaf !in setOf("usize", "isize") &&
            SCANNER_RUST_TO_SCALAR_KIND[leaf] == null &&
            punctCharAt(tailIdx + 1) == '<' &&
            punctCharAt(size - 1) == '>'
        ) {
            val inner = trees.subList(tailIdx + 2, size - 1)
            if (inner.isNotEmpty()) {
                val rawArgs = RustTokenCursor(inner).splitByTopLevelPunct(',')
                val mappedTypeArgs = mutableListOf<String>()
                var allTypeArgsMapped = true
                for (arg in rawArgs) {
                    val c = RustTokenCursor(arg)
                    if (c.size == 0 || c.punctCharAt(0) == '\'') continue
                    if (arg.singleOrNull() is TokenTree.Literal || c.identAt(0) in setOf("true", "false")) continue
                    if (c.size >= 2 && c.punctCharAt(1) == '=') continue
                    val mapped =
                        RustTypeSliceInspector(arg).mapFieldTypeQuick(
                            rawAbiMode = rawAbiMode,
                            selfOwnerKt = selfOwnerKt,
                            insideExternBlock = insideExternBlock,
                            numericKinds = numericKinds,
                            subpkg = subpkg,
                        )
                    if (mapped.isNullOrEmpty()) {
                        allTypeArgsMapped = false
                        break
                    }
                    mappedTypeArgs += mapped
                }
                if (allTypeArgsMapped && mappedTypeArgs.isNotEmpty()) {
                    return "$baseKt<${mappedTypeArgs.joinToString(", ")}>"
                }
            }
        }
        return baseKt
    }
}

internal class RustItemHeaderTokenScanner(
    trees: List<TokenTree>,
) : RustTypeSliceInspector(trees) {
    fun extractConstOrStaticTypeLeaf(identIdx: Int, endIdx: Int): String? {
        if (!isSingleColonAt(identIdx + 1)) return null
        val typeTokens = mutableListOf<TokenTree>()
        var k = identIdx + 2
        val limit = minOf(endIdx, size)
        while (k < limit) {
            val ch = punctCharAt(k)
            if (ch == '=' || ch == ';') break
            typeTokens += trees[k]
            k++
        }
        return RustTokenCursor(typeTokens).simplePathLeafIdent()
    }

    fun matchPathMacroGroupIndex(startIdx: Int): Int? {
        val tailIdx = findPathTailIdentIndex(startIdx) ?: return null
        val firstIdentIdx = if (punctCharAt(startIdx) == ':' && punctCharAt(startIdx + 1) == ':') startIdx + 2 else startIdx
        if (identAt(firstIdentIdx) in SCANNER_ITEM_KEYWORDS) return null
        if (punctCharAt(tailIdx + 1) != '!' || groupAt(tailIdx + 2) == null) return null
        return tailIdx + 2
    }

    private fun findLinkMacroFnIndex(): Int? {
        if (size < 4 || trees[0] !is TokenTree.Literal) return null
        for (k in 1 until size - 2) {
            if (identAt(k) == "fn") return k
        }
        return null
    }

    fun extractLinkMacroFnIdent(): String? {
        val fnIdx = findLinkMacroFnIndex() ?: return null
        val fnIdent = cleanIdentAt(fnIdx + 1)
        return if (fnIdent != null && groupAt(fnIdx + 2, Delimiter.Parenthesis) != null) fnIdent else null
    }

    fun extractLinkMacroFnParamTokenLists(): List<List<TokenTree>>? {
        val fnIdx = findLinkMacroFnIndex() ?: return null
        return extractNonMethodFnParamTokenLists(fnIdx)
    }

    fun extractLinkMacroFnReturnType(rawAbiMode: Boolean): String? {
        val fnIdx = findLinkMacroFnIndex() ?: return null
        return extractFnReturnTypeFromHeader(fnIdx, size, rawAbiMode, insideExternBlock = true)
    }

    fun findFnIdentAfterQualifiers(startIdx: Int): String? {
        val fnIdx = skipFnQualifiersToFnKeyword(startIdx, allowBareLiteral = true) ?: return null
        return cleanIdentAt(fnIdx + 1)
    }

    fun extractFnReturnTypeFromHeader(
        startIdx: Int,
        endIdx: Int,
        rawAbiMode: Boolean,
        selfOwnerKt: String? = null,
        insideExternBlock: Boolean = false,
        implAssocTypes: Map<String, List<TokenTree>> = emptyMap(),
        subpkg: String = "",
    ): String? {
        val fnIdx = skipFnQualifiersToFnKeyword(startIdx, endIdx) ?: return null
        var afterIdent = fnIdx + 2
        if (punctCharAt(afterIdent) == '<') {
            afterIdent = skipBalancedAngles(afterIdent) ?: return null
        }
        if (groupAt(afterIdent, Delimiter.Parenthesis) == null) return null
        var k = afterIdent + 1
        val limit = minOf(endIdx, size)
        while (k < limit) {
            when {
                punctCharAt(k) == ';' || groupAt(k, Delimiter.Brace) != null || identAt(k) == "where" -> return "Unit"
                isRArrowStartAt(k) -> {
                    val retTokens = mutableListOf<TokenTree>()
                    var r = k + 2
                    while (r < limit) {
                        if (punctCharAt(r) == ';' || groupAt(r, Delimiter.Brace) != null || identAt(r) == "where") break
                        retTokens += trees[r]
                        r++
                    }
                    val expandedTokens =
                        if (implAssocTypes.isEmpty()) retTokens else substituteSelfAssocTokens(retTokens, implAssocTypes)
                    val unwrapped = RustTypeSliceInspector(expandedTokens).unwrapPaddingOrMaybeUninit()
                    return RustTypeSliceInspector(unwrapped).mapFieldTypeQuick(
                        rawAbiMode = rawAbiMode,
                        selfOwnerKt = selfOwnerKt,
                        insideExternBlock = insideExternBlock,
                        subpkg = subpkg,
                    )
                }
            }
            k++
        }
        return "Unit"
    }

    private fun substituteSelfAssocTokens(
        tokens: List<TokenTree>,
        assocMap: Map<String, List<TokenTree>>,
    ): List<TokenTree> {
        val out = mutableListOf<TokenTree>()
        var idx = 0
        while (idx < tokens.size) {
            val tok = tokens[idx]
            if (tok is TokenTree.Ident &&
                tok.value.toString() == "Self" &&
                idx + 3 < tokens.size &&
                (tokens[idx + 1] as? TokenTree.Punct)?.value?.asChar() == ':' &&
                (tokens[idx + 2] as? TokenTree.Punct)?.value?.asChar() == ':' &&
                tokens[idx + 3] is TokenTree.Ident
            ) {
                val assocName = (tokens[idx + 3] as TokenTree.Ident).value.toString().removePrefix("r#")
                val replacement = assocMap[assocName]
                if (replacement != null) {
                    out += replacement
                    idx += 4
                    continue
                }
            }
            out += tok
            idx++
        }
        return out
    }

    fun extractHeaderGenericTypeParams(
        startIdx: Int,
        rawAbiMode: Boolean,
    ): HeaderGenericTypeParams {
        val (inner, afterCloseIdx) = extractAngleInnerSlice(startIdx) ?: return HeaderGenericTypeParams(emptySet(), 0, startIdx)
        val clauses = RustTokenCursor(inner).splitByTopLevelPunct(',', unconditionalAngles = true)
        val typeParams = linkedSetOf<String>()
        val defaultTypeArgs = mutableListOf<String?>()
        val names = mutableListOf<String>()
        var typeArity = 0
        for (clause in clauses) {
            val stripped = RustTypeSliceInspector(clause).stripLeadingScannerAttrs()
            val c = RustTokenCursor(stripped)
            if (c.size == 0) continue
            if (c.punctCharAt(0) == '\'' || c.identAt(0) == "const") continue
            val paramIdent = c.cleanIdentAt(0) ?: continue
            typeArity++
            typeParams += paramIdent
            val ktParam = KotlinNamingPolicy.Default.toTypeIdentifier(paramIdent, allowRawAbi = rawAbiMode)
            if (ktParam.isNotEmpty()) typeParams += ktParam
            var eqIdx: Int? = null
            var angleDepth = 0
            for (idx in 1 until c.size) {
                when (c.punctCharAt(idx)) {
                    '<' -> angleDepth++
                    '>' -> if (angleDepth > 0 && !c.isRArrowEndAt(idx)) angleDepth--
                    '=' ->
                        if (angleDepth == 0) {
                            eqIdx = idx
                            break
                        }
                }
            }
            val defaultMapped =
                if (eqIdx != null && eqIdx + 1 < stripped.size) {
                    RustTypeSliceInspector(stripped.subList(eqIdx + 1, stripped.size)).mapFieldTypeQuick(rawAbiMode = rawAbiMode)
                } else {
                    null
                }
            // A default that is a parameter before it is kept by its place: the `$0` of `Components<Public, Private = Public>`.
            defaultTypeArgs += defaultMapped?.let { substituteTypeParamsLexical(it, names.withIndex().associate { (at, name) -> name to "$$at" }) }
            names += ktParam
        }
        return HeaderGenericTypeParams(typeParams, typeArity, afterCloseIdx, defaultTypeArgs)
    }

    private fun findEnumBodyBraceIndex(startIdx: Int): Int? {
        var j = startIdx
        while (j < size) {
            if (punctCharAt(j) == ';') return null
            if (groupAt(j, Delimiter.Brace) != null) return j
            j++
        }
        return null
    }

    fun findStructOrUnionBodyGroup(startIdx: Int): Group? {
        var j = startIdx
        while (j < size) {
            if (punctCharAt(j) == ';') return null
            val grp = groupAt(j)
            if (grp != null && (grp.delimiter() == Delimiter.Brace || grp.delimiter() == Delimiter.Parenthesis)) {
                return grp
            }
            j++
        }
        return null
    }

    private fun countEnumLiftedAssocs(
        explicitParamNames: Set<String>,
        traitDefaultlessAssocTypes: Map<String, List<String>>,
    ): Int {
        val lifted = linkedSetOf<String>()
        var inBound = false
        var boundAngleDepth = 0
        for (k in 0 until size) {
            val ch = punctCharAt(k)
            val id = cleanIdentAt(k)
            when {
                ch == '<' && !isRArrowEndAt(k) -> if (inBound) boundAngleDepth++
                ch == '>' && !isRArrowEndAt(k) -> if (inBound && boundAngleDepth > 0) boundAngleDepth--
                ch == ':' && boundAngleDepth == 0 -> inBound = true
                ch == ',' && boundAngleDepth == 0 -> inBound = false
                id != null && inBound && boundAngleDepth == 0 -> {
                    val assocs =
                        when (id) {
                            "ToOwned" -> listOf("Owned")
                            "Deref", "DerefMut" -> listOf("Target")
                            "Iterator", "DoubleEndedIterator", "ExactSizeIterator", "FusedIterator", "TrustedLen", "AsyncIterator" ->
                                listOf("Item")
                            else -> traitDefaultlessAssocTypes[KotlinNamingPolicy.Default.toTypeIdentifier(id, allowRawAbi = false)].orEmpty()
                        }
                    for (a in assocs) {
                        if (a !in explicitParamNames) lifted += a
                    }
                }
            }
        }
        return lifted.size
    }

    fun scanEnumVariantTypeArities(
        afterIdentIdx: Int,
        subpkg: String,
        ktEnum: String,
        sink: CrateTokenScanSink,
    ) {
        val rawAbiMode = sink.rawAbiMode
        val out = sink.enumVariantTypeArity
        val unitEnumVariants = sink.unitEnumVariants
        val headerParams = extractHeaderGenericTypeParams(afterIdentIdx, rawAbiMode)
        sink.recordOwnerDefaultTypeArgs(ktEnum, subpkg, headerParams.defaultTypeArgs)
        val braceIdx = findEnumBodyBraceIndex(headerParams.nextIdx) ?: return
        val braceGrp = groupAt(braceIdx, Delimiter.Brace) ?: return
        val headerSlice = if (braceIdx > afterIdentIdx) trees.subList(afterIdentIdx, braceIdx) else emptyList()
        val extraLiftedAssocs =
            RustItemHeaderTokenScanner(headerSlice).countEnumLiftedAssocs(headerParams.paramNames, sink.traitDefaultlessAssocTypes)
        val typeArity = headerParams.typeArity + extraLiftedAssocs
        for (clause in RustTokenCursor(braceGrp.stream().toList()).splitByTopLevelPunct(',')) {
            val stripped = RustTypeSliceInspector(clause).stripLeadingScannerAttrs()
            val clauseCursor = RustTokenCursor(stripped)
            val rawVar = clauseCursor.cleanIdentAt(0) ?: continue
            val ktVar = KotlinNamingPolicy.Default.toTypeIdentifier(rawVar, allowRawAbi = rawAbiMode)
            if (ktVar.isEmpty()) continue
            val payloadDelim = clauseCursor.groupAt(1)?.delimiter()
            val hasPayload = payloadDelim == Delimiter.Parenthesis || payloadDelim == Delimiter.Brace
            out.putIfMissing("$ktEnum.$ktVar", typeArity)
            if (subpkg.isNotEmpty()) {
                out.putIfMissing("$subpkg.$ktEnum.$ktVar", typeArity)
            }
            if (!hasPayload && typeArity > 0) {
                unitEnumVariants += "$ktEnum.$ktVar"
                if (subpkg.isNotEmpty()) {
                    unitEnumVariants += "$subpkg.$ktEnum.$ktVar"
                }
                unitEnumVariants += ktVar
            }
            val prevSimple = out[ktVar]
            when {
                prevSimple == null -> out[ktVar] = typeArity
                (typeArity > 0 && prevSimple != typeArity) || (typeArity == 0 && prevSimple > 0) -> out[ktVar] = -1
            }
            if (payloadDelim == Delimiter.Parenthesis) {
                val parenGrp = clauseCursor.groupAt(1, Delimiter.Parenthesis)
                val tupleFields =
                    parenGrp
                        ?.let { grp ->
                            RustTokenCursor(grp.stream().toList()).splitByTopLevelPunct(',').map { slice ->
                                RustTypeSliceInspector(slice)
                                    .mapFieldTypeQuick(rawAbiMode = rawAbiMode, selfOwnerKt = ktEnum, subpkg = subpkg)
                                    .orEmpty()
                            }
                        }.orEmpty()
                if (tupleFields.isNotEmpty() && tupleFields.any { it.isNotEmpty() }) {
                    sink.recordEnumVariantTupleFieldTypes(subpkg, ktEnum, ktVar, tupleFields)
                }
            }
        }
    }

    fun scanTraitTokenMetadata(
        startAfterIdent: Int,
        subpkg: String,
        ktTrait: String,
        sink: CrateTokenScanSink,
    ) {
        val braceIdx = findEnumBodyBraceIndex(startAfterIdent) ?: return
        val bodyScanner = RustItemHeaderTokenScanner(groupAt(braceIdx, Delimiter.Brace)!!.stream().toList())
        val assocNames = mutableListOf<String>()
        val resultMethods = linkedSetOf<String>()
        val itemAttrs = mutableListOf<List<TokenTree>>()
        var j = 0
        while (j < bodyScanner.size) {
            bodyScanner.consumeAttribute(j, itemAttrs, allowInnerAttr = false)?.let {
                j = it
                continue
            }
            val skipped = ScannerAttrGroupInspector(itemAttrs).hasSkippedAttrs()
            when (bodyScanner.identAt(j)) {
                "type" -> {
                    val assocRaw = bodyScanner.identAt(j + 1)
                    val endSemi = ((j + 2) until bodyScanner.size).firstOrNull { bodyScanner.punctCharAt(it) == ';' } ?: bodyScanner.size
                    val hasDefault = bodyScanner.anyTopLevelOutsideAngles(j + 2, endSemi) { bodyScanner.punctCharAt(it) == '=' }
                    if (!skipped && assocRaw != null && !hasDefault) {
                        val assocKt = KotlinNamingPolicy.Default.toTypeIdentifier(assocRaw, allowRawAbi = false)
                        if (assocKt !in assocNames) assocNames += assocKt
                    }
                    j = endSemi + 1
                    itemAttrs.clear()
                    continue
                }
                "fn" -> {
                    val fnRaw = bodyScanner.identAt(j + 1)
                    var k = j + 2
                    var arrowIdx = -1
                    var whereIdx = -1
                    var endIdx = bodyScanner.size
                    while (k < bodyScanner.size) {
                        if (bodyScanner.isRArrowStartAt(k)) {
                            if (arrowIdx < 0) arrowIdx = k + 2
                            k += 2
                            continue
                        }
                        if (arrowIdx >= 0 && whereIdx < 0 && bodyScanner.identAt(k) == "where") {
                            whereIdx = k
                        }
                        if (bodyScanner.punctCharAt(k) == ';' || bodyScanner.groupAt(k, Delimiter.Brace) != null) {
                            endIdx = k
                            break
                        }
                        k++
                    }
                    if (!skipped && fnRaw != null) {
                        val ktFn = rustFunctionIdentToKotlin(fnRaw)
                        val retEndIdx = if (whereIdx in (arrowIdx + 1)..<endIdx) whereIdx else endIdx
                        val retTy =
                            if (arrowIdx in 0 until retEndIdx) {
                                val retSlice = bodyScanner.trees.subList(arrowIdx, retEndIdx)
                                if (RustTypeSliceInspector(retSlice).isResultReturnSlice()) {
                                    resultMethods += ktFn
                                }
                                val unwrappedRet = RustTypeSliceInspector(retSlice).unwrapPaddingOrMaybeUninit()
                                RustTypeSliceInspector(unwrappedRet).mapFieldTypeQuick(
                                    rawAbiMode = sink.rawAbiMode,
                                    selfOwnerKt = ktTrait,
                                    subpkg = subpkg,
                                )
                            } else {
                                "Unit"
                            }
                        if (!retTy.isNullOrEmpty()) {
                            sink.registerFnSig(
                                subpkg = subpkg,
                                key = "$ktTrait.$ktFn",
                                paramTokensList = null,
                                returnType = retTy,
                                insideExternBlock = false,
                            )
                        }
                    }
                    j = endIdx + 1
                    itemAttrs.clear()
                    continue
                }
            }
            if (bodyScanner.punctCharAt(j) == ';') itemAttrs.clear()
            j++
        }
        if (assocNames.isNotEmpty()) {
            val list = assocNames.toList()
            if (subpkg.isNotEmpty()) sink.traitDefaultlessAssocTypes["$subpkg.$ktTrait"] = list
            sink.traitDefaultlessAssocTypes.putIfMissing(ktTrait, list)
        }
        if (resultMethods.isNotEmpty()) {
            val list = resultMethods.toList()
            if (subpkg.isNotEmpty()) sink.traitResultMethods["$subpkg.$ktTrait"] = list
            sink.traitResultMethods.putIfMissing(ktTrait, list)
        }
    }

    private fun unwrapCfgMacroTypeTokens(tokens: List<TokenTree>): List<TokenTree>? {
        val c = RustTypeSliceInspector(tokens)
        if (c.size != 3 || c.punctCharAt(1) != '!') return null
        val macroName = c.identAt(0)
        val grp = c.groupAt(2) ?: return null
        if (grp.delimiter() != Delimiter.Brace && grp.delimiter() != Delimiter.Parenthesis) return null
        val inner = grp.stream().toList()
        val bodies =
            when (macroName) {
                "cfg_select", "cfg_select_nofmt" -> selectActiveCfgSelectBodies(inner)
                "cfg_if" -> selectActiveCfgIfBodies(inner) ?: selectActiveCfgSelectBodies(inner)
                else -> null
            } ?: return null
        return bodies.firstOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun scanTypeAliasDeclaration(
        typeKwIdx: Int,
        subpkg: String,
        skippedByCfg: Boolean,
        sink: CrateTokenScanSink,
    ): Int {
        val rawAbiMode = sink.rawAbiMode
        val rawIdent = identAt(typeKwIdx + 1)
        val endIdx = skipAfterItemHeader(typeKwIdx + 1, semicolonOnly = true)
        if (rawIdent == null || skippedByCfg) return endIdx

        val ktName = KotlinNamingPolicy.Default.toTypeIdentifier(rawIdent, allowRawAbi = rawAbiMode)
        sink.registerSymbol(ktName, subpkg)

        val afterIdent = typeKwIdx + 2
        if (punctCharAt(afterIdent) != '=') return endIdx
        val semiIdx = endIdx - 1
        if (semiIdx <= afterIdent) return endIdx
        val rawRhsTokens = trees.subList(afterIdent + 1, semiIdx)
        if (rawRhsTokens.isEmpty()) return endIdx
        val rhsTokens = unwrapCfgMacroTypeTokens(rawRhsTokens) ?: rawRhsTokens
        val rhsSlice = RustTypeSliceInspector(rhsTokens)

        val optionFnParsed = rhsSlice.extractOptionAngleInnerTokens()?.let { RustTypeSliceInspector(it).tryParseBareFnTokens() }
        if (optionFnParsed != null) {
            sink.addScopedOptionFnType(subpkg, ktName)
            sink.putScopedDefault(subpkg, ktName, "null")
            val samFnName = "${ktName}Fn"
            sink.registerSymbol(samFnName, subpkg)
            val scopedKey = if (subpkg.isEmpty()) samFnName else "$subpkg.$samFnName"
            sink.fnTypeSpecs.putIfMissing(
                scopedKey,
                RawFnTypeTokenSpec(
                    subpkg = subpkg,
                    aliasKtName = ktName,
                    samKtName = samFnName,
                    isOptionWrapped = true,
                    paramTokenLists = optionFnParsed.first,
                    retTokens = optionFnParsed.second,
                ),
            )
            return endIdx
        }

        val bareFnParsed = rhsSlice.tryParseBareFnTokens()
        if (bareFnParsed != null) {
            val scopedKey = if (subpkg.isEmpty()) ktName else "$subpkg.$ktName"
            sink.fnTypeSpecs.putIfMissing(
                scopedKey,
                RawFnTypeTokenSpec(
                    subpkg = subpkg,
                    aliasKtName = ktName,
                    samKtName = ktName,
                    isOptionWrapped = false,
                    paramTokenLists = bareFnParsed.first,
                    retTokens = bareFnParsed.second,
                ),
            )
            return endIdx
        }

        if (rhsSlice.punctCharAt(0) == '*') {
            val qual = rhsSlice.identAt(1)
            val isMut = qual == "mut"
            val elemStart = if (qual == "mut" || qual == "const") 2 else 1
            val elemSlice = RustTokenCursor(if (elemStart < rhsSlice.size) rhsTokens.subList(elemStart, rhsSlice.size) else emptyList())
            val pointeeIdent = if (elemSlice.punctCharAt(0) == '*') "*" else elemSlice.simplePathLeafIdent() ?: "*"
            sink.putScopedPointerAlias(subpkg, ktName, isMut to pointeeIdent)
            if (rawAbiMode) {
                sink.putScopedDefault(subpkg, ktName, "0L")
                sink.putScopedNumericKind(subpkg, ktName, "I64")
            } else {
                sink.putScopedDefault(subpkg, ktName, if (isMut) "MutPtr(0L)" else "ConstPtr(0L)")
            }
            return endIdx
        }

        if (rhsSlice.isUnitParens()) {
            sink.putScopedDefault(subpkg, ktName, "Unit")
            return endIdx
        }

        if (rhsSlice.size == 1 && rhsSlice.groupAt(0, Delimiter.Bracket) != null) {
            val mapped = rhsSlice.mapFieldTypeQuick(rawAbiMode)
            val defaultExpr =
                when {
                    mapped != null && mapped.endsWith("Array") -> "$mapped(0)"
                    mapped != null && mapped.startsWith("RustArray<") && mapped.endsWith(">") -> {
                        val elem = mapped.removePrefix("RustArray<").removeSuffix(">").trim()
                        val layoutName = PRIMITIVE_LAYOUT_NAME_BY_KT_TYPE[elem] ?: "U8"
                        "RustArray.zeroed(0, PrimitiveLayouts.$layoutName)"
                    }
                    mapped != null && mapped.startsWith("SliceMut<") && mapped.endsWith(">") -> {
                        val elem = mapped.removePrefix("SliceMut<").removeSuffix(">").trim()
                        val layoutName = PRIMITIVE_LAYOUT_NAME_BY_KT_TYPE[elem] ?: "U8"
                        "SliceMut.emptyMut(PrimitiveLayouts.$layoutName)"
                    }
                    mapped != null && mapped.startsWith("SliceRef<") && mapped.endsWith(">") -> {
                        val elem = mapped.removePrefix("SliceRef<").removeSuffix(">").trim()
                        val layoutName = PRIMITIVE_LAYOUT_NAME_BY_KT_TYPE[elem] ?: "U8"
                        "SliceRef.empty(PrimitiveLayouts.$layoutName)"
                    }
                    else -> "emptyList()"
                }
            sink.putScopedDefault(subpkg, ktName, defaultExpr)
            return endIdx
        }

        if (rhsSlice.groupAt(0) == null) {
            val leaf = rhsSlice.simplePathLeafIdent()
            if (leaf != null && (0 until rhsSlice.size).none { rhsSlice.punctCharAt(it) == '<' }) {
                sink.aliasLeafTargets.putIfMissing(ktName, leaf)
                if (subpkg.isNotEmpty()) {
                    sink.qualifiedAliasLeafTargets.putIfMissing("$subpkg.$ktName", subpkg to leaf)
                }
            }
        }
        return endIdx
    }

    private fun collectSingleBoundConvertibleTargets(
        clauses: List<List<TokenTree>>,
        out: MutableMap<String, List<TokenTree>>,
    ) {
        val markerTraits = setOf("Sized", "Send", "Sync", "Unpin", "Copy", "Clone")
        val convertibleTraits = setOf("AsRef", "Into", "Borrow")
        for (clause in clauses) {
            val stripped = RustTypeSliceInspector(clause).stripLeadingScannerAttrs()
            val c = RustTokenCursor(stripped)
            val tpName = c.cleanIdentAt(0) ?: continue
            if (tpName == "const" || tpName.firstOrNull()?.isUpperCase() != true) continue
            if (c.punctCharAt(1) != ':' || stripped.size <= 2) continue
            val boundsToks = stripped.subList(2, stripped.size).takeWhile { (it as? TokenTree.Punct)?.value?.asChar() != '=' }
            val nonMarkerBounds =
                RustTokenCursor(boundsToks).splitByTopLevelPunct('+').filter { b ->
                    val bc = RustTokenCursor(b)
                    val firstIdent = bc.cleanIdentAt(0)
                    b.isNotEmpty() &&
                        bc.punctCharAt(0) != '\'' &&
                        !(bc.punctCharAt(0) == '?' && bc.cleanIdentAt(1) == "Sized") &&
                        firstIdent !in markerTraits
                }
            if (nonMarkerBounds.size != 1) continue
            val bound = nonMarkerBounds[0]
            val bc = RustTokenCursor(bound)
            val ltIdx = (0 until bc.size).firstOrNull { bc.punctCharAt(it) == '<' } ?: continue
            val closeIdx = bc.skipBalancedAngles(ltIdx) ?: continue
            if (closeIdx != bound.size || ltIdx <= 0) continue
            val traitIdent = bc.cleanIdentAt(ltIdx - 1) ?: continue
            if (traitIdent !in convertibleTraits) continue
            val innerArgs =
                RustTokenCursor(bound.subList(ltIdx + 1, closeIdx - 1))
                    .splitByTopLevelPunct(',')
                    .filter { it.isNotEmpty() && (it.firstOrNull() as? TokenTree.Punct)?.value?.asChar() != '\'' }
            if (innerArgs.size == 1 && innerArgs[0].isNotEmpty()) {
                out[tpName] = innerArgs[0]
            }
        }
    }

    fun extractNonMethodFnParamTokenLists(
        startIdx: Int,
        skipLeadingSelfReceiver: Boolean = false,
    ): List<List<TokenTree>>? {
        val fnIdx = skipFnQualifiersToFnKeyword(startIdx) ?: return null
        var afterIdent = fnIdx + 2
        val convertibleParamTargets = linkedMapOf<String, List<TokenTree>>()
        if (punctCharAt(afterIdent) == '<') {
            val closeAngles = skipBalancedAngles(afterIdent) ?: return null
            if (closeAngles > afterIdent + 1) {
                collectSingleBoundConvertibleTargets(
                    RustTokenCursor(trees.subList(afterIdent + 1, closeAngles - 1)).splitByTopLevelPunct(','),
                    convertibleParamTargets,
                )
            }
            afterIdent = closeAngles
        }
        val paramsGrp = groupAt(afterIdent, Delimiter.Parenthesis) ?: return null
        var scan = afterIdent + 1
        while (scan < size) {
            if (punctCharAt(scan) == ';' || groupAt(scan, Delimiter.Brace) != null) break
            if (identAt(scan) == "where") {
                val whereStart = scan + 1
                var whereEnd = whereStart
                while (whereEnd < size && punctCharAt(whereEnd) != ';' && groupAt(whereEnd, Delimiter.Brace) == null) {
                    whereEnd++
                }
                if (whereEnd > whereStart) {
                    collectSingleBoundConvertibleTargets(
                        RustTokenCursor(trees.subList(whereStart, whereEnd)).splitByTopLevelPunct(','),
                        convertibleParamTargets,
                    )
                }
                break
            }
            scan++
        }
        val clauses =
            RustTokenCursor(paramsGrp.stream().toList())
                .splitByTopLevelPunct(',')
                .filter { it.isNotEmpty() && !RustTypeSliceInspector(it).isVariadicDotsClause() }
        val paramTypes = mutableListOf<List<TokenTree>>()
        for ((clauseIdx, clause) in clauses.withIndex()) {
            val stripped = RustTypeSliceInspector(clause).stripLeadingScannerAttrs()
            val c = RustTokenCursor(stripped)
            val hasSelfIdent =
                (c.identAt(0) == "self" || c.identAt(1) == "self" || c.punctCharAt(0) == '&') &&
                    (0 until c.size).any { c.identAt(it) == "self" }
            if (hasSelfIdent) {
                if (skipLeadingSelfReceiver && clauseIdx == 0) continue
                return null
            }
            val rawParamToks = RustTypeSliceInspector(stripped).extractBareFnParamTypeTokens()
            val singleTp = if (rawParamToks.size == 1) RustTokenCursor(rawParamToks).cleanIdentAt(0) else null
            paramTypes += if (singleTp != null) convertibleParamTargets[singleTp] ?: rawParamToks else rawParamToks
        }
        return paramTypes
    }

    fun extractConstParamSpecsFromGenericBrackets(ltIdx: Int): List<Triple<String, String, String>> {
        val closeIdx = skipBalancedAngles(ltIdx) ?: return emptyList()
        if (closeIdx <= ltIdx + 1) return emptyList()
        val inner = trees.subList(ltIdx + 1, closeIdx - 1)
        val specs = mutableListOf<Triple<String, String, String>>()
        for (clause in RustTokenCursor(inner).splitByTopLevelPunct(',')) {
            val stripped = RustTypeSliceInspector(clause).stripLeadingScannerAttrs()
            val c = RustTokenCursor(stripped)
            if (c.identAt(0) == "const") {
                val identRaw = c.cleanIdentAt(1) ?: continue
                val scalarIdent =
                    if (c.punctCharAt(2) == ':' && stripped.size > 3) {
                        val afterColon = stripped.subList(3, stripped.size)
                        val typeTokens = afterColon.takeWhile { (it as? TokenTree.Punct)?.value?.asChar() != '=' }
                        RustTokenCursor(typeTokens).simplePathLeafIdent() ?: "usize"
                    } else {
                        "usize"
                    }
                specs += Triple(identRaw, rustValueIdentToKotlin(identRaw), scalarIdent)
            }
        }
        return specs
    }

    fun extractConstParamNamesFromGenericBrackets(ltIdx: Int): List<String> =
        extractConstParamSpecsFromGenericBrackets(ltIdx).map { it.second }

    fun extractFnConstParamSpecsFromHeader(startIdx: Int): List<Triple<String, String, String>> {
        val fnIdx = skipFnQualifiersToFnKeyword(startIdx, allowBareLiteral = true) ?: return emptyList()
        val afterIdent = fnIdx + 2
        if (punctCharAt(afterIdent) != '<') return emptyList()
        return extractConstParamSpecsFromGenericBrackets(afterIdent)
    }

    fun extractFnConstParamNamesFromHeader(startIdx: Int): List<String> =
        extractFnConstParamSpecsFromHeader(startIdx).map { it.second }

    fun scanInherentImplAssociatedFunctions(
        implKwIdx: Int,
        endImplIdx: Int,
        subpkg: String,
        sink: CrateTokenScanSink,
    ) {
        val rawAbiMode = sink.rawAbiMode
        val headerSlice = trees.subList(implKwIdx + 1, endImplIdx)
        val braceTree = headerSlice.lastOrNull { (it as? TokenTree.Group)?.value?.delimiter() == Delimiter.Brace } as? TokenTree.Group ?: return
        val beforeBrace = headerSlice.subList(0, headerSlice.indexOf(braceTree))
        val beforeCursor = RustItemHeaderTokenScanner(beforeBrace)
        var scanIdx = 0
        val implHeaderTypeParams =
            if (beforeCursor.punctCharAt(0) == '<') {
                beforeCursor.extractHeaderGenericTypeParams(0, rawAbiMode).paramNames
            } else {
                emptySet()
            }
        val implConstSpecs =
            if (beforeCursor.punctCharAt(0) == '<') {
                val closeIdx = beforeCursor.skipBalancedAngles(0) ?: return
                val specs = beforeCursor.extractConstParamSpecsFromGenericBrackets(0)
                scanIdx = closeIdx
                specs
            } else {
                emptyList()
            }
        var forIdx: Int? = null
        if (scanIdx < beforeCursor.size) {
            var angleDepth = 0
            for (idx in scanIdx until beforeCursor.size) {
                when (beforeCursor.punctCharAt(idx)) {
                    '<' -> angleDepth++
                    '>' -> if (angleDepth > 0 && !beforeCursor.isRArrowEndAt(idx)) angleDepth--
                    else -> {
                        val id = beforeCursor.identAt(idx)
                        if (angleDepth == 0 && id == "for") {
                            forIdx = idx
                            break
                        } else if (angleDepth == 0 && id == "where") {
                            break
                        }
                    }
                }
            }
        }
        val ownerStartIdx = if (forIdx != null) forIdx + 1 else scanIdx
        if (forIdx != null && beforeCursor.punctCharAt(ownerStartIdx) == '&') return
        val typeHeadTokens =
            beforeBrace
                .subList(ownerStartIdx, beforeBrace.size)
                .takeWhile {
                    val c = (it as? TokenTree.Punct)?.value?.asChar()
                    val kw = (it as? TokenTree.Ident)?.value?.toString()
                    c != '<' && kw != "where"
                }
        val ownerLeaf = RustTokenCursor(typeHeadTokens).simplePathLeafIdent() ?: return
        if (forIdx != null && ownerLeaf in implHeaderTypeParams) return
        val ownerKt = KotlinNamingPolicy.Default.toTypeIdentifier(ownerLeaf, allowRawAbi = rawAbiMode)
        if (ownerKt.isEmpty()) return
        val targetSuffix = beforeBrace.subList(ownerStartIdx + typeHeadTokens.size, beforeBrace.size)
        val explicitConcreteTypeArgs =
            RustItemHeaderTokenScanner(targetSuffix)
                .extractAngleInnerSlice(0)
                ?.first
                ?.let { angleInner ->
                    RustTokenCursor(angleInner)
                        .splitByTopLevelPunct(',', unconditionalAngles = true)
                        .mapNotNull { arg ->
                            val c = RustTokenCursor(arg)
                            when {
                                c.size == 0 || c.punctCharAt(0) == '\'' -> null
                                arg.singleOrNull() is TokenTree.Literal || c.identAt(0) in setOf("true", "false") -> null
                                c.size >= 2 && c.punctCharAt(1) == '=' -> null
                                else ->
                                    RustTypeSliceInspector(arg)
                                        .mapFieldTypeQuick(
                                            rawAbiMode = rawAbiMode,
                                            selfOwnerKt = ownerKt,
                                            subpkg = subpkg,
                                        ).orEmpty()
                            }
                        }
                }.orEmpty()
        val ownerDefaults = sink.ownerDefaultTypeArgs["$subpkg.$ownerKt"] ?: sink.ownerDefaultTypeArgs[ownerKt]
        val combinedSelfArgs =
            if (ownerDefaults != null && explicitConcreteTypeArgs.size < ownerDefaults.size) {
                val trailing = ownerDefaults.subList(explicitConcreteTypeArgs.size, ownerDefaults.size)
                if (explicitConcreteTypeArgs.all { it.isNotEmpty() } && trailing.all { it != null }) {
                    explicitConcreteTypeArgs + trailing.filterNotNull()
                } else {
                    explicitConcreteTypeArgs
                }
            } else {
                explicitConcreteTypeArgs
            }
        val effectiveSelfOwnerKt =
            if (combinedSelfArgs.isNotEmpty() &&
                combinedSelfArgs.all { it.isNotEmpty() && it !in implHeaderTypeParams }
            ) {
                "$ownerKt<${combinedSelfArgs.joinToString(", ")}>"
            } else {
                ownerKt
            }

        val bodyTrees = braceTree.value.stream().toList()
        val bodyScanner = RustItemHeaderTokenScanner(bodyTrees)
        val implAssocTypes = linkedMapOf<String, List<TokenTree>>()
        if (forIdx != null) {
            var aIdx = 0
            while (aIdx < bodyScanner.size) {
                bodyScanner.consumeAttribute(aIdx, mutableListOf(), allowInnerAttr = false)?.let {
                    aIdx = it
                    continue
                }
                if (bodyScanner.identAt(aIdx) == "type") {
                    val assocName = bodyScanner.cleanIdentAt(aIdx + 1)
                    val endIdx = bodyScanner.skipAfterItemHeader(aIdx, semicolonOnly = true)
                    var eqIdx = aIdx + 2
                    while (eqIdx < endIdx && bodyScanner.punctCharAt(eqIdx) != '=') eqIdx++
                    if (assocName != null && eqIdx + 1 < endIdx - 1) {
                        implAssocTypes[assocName] = bodyTrees.subList(eqIdx + 1, endIdx - 1)
                    }
                    aIdx = endIdx
                    continue
                }
                if (bodyScanner.groupAt(aIdx, Delimiter.Brace) == null && bodyScanner.punctCharAt(aIdx) == ';') {
                    aIdx++
                    continue
                }
                aIdx++
            }
        }
        val pendingAttrs = mutableListOf<List<TokenTree>>()
        var i = 0
        while (i < bodyScanner.size) {
            bodyScanner.consumeAttribute(i, pendingAttrs, allowInnerAttr = false)?.let {
                i = it
                continue
            }
            val skipped = ScannerAttrGroupInspector(pendingAttrs).hasSkippedAttrs()
            val startsFnItem =
                bodyScanner.identAt(i) in setOf("pub", "fn", "unsafe", "const", "async")
            if (startsFnItem) {
                val kwIdx = bodyScanner.copyOptionalPubVisibility(i)
                val fnIdent = bodyScanner.findFnIdentAfterQualifiers(kwIdx)
                val endFnIdx = bodyScanner.skipAfterItemHeader(kwIdx, semicolonOnly = fnIdent == null)
                if (fnIdent != null && !skipped) {
                    val ktMethod = rustFunctionIdentToKotlin(fnIdent)
                    val pLists = bodyScanner.extractNonMethodFnParamTokenLists(kwIdx, skipLeadingSelfReceiver = true)
                    val fnKwIdx = bodyScanner.skipFnQualifiersToFnKeyword(kwIdx, endFnIdx)
                    val fnHeaderTypeParams =
                        if (fnKwIdx != null && bodyScanner.punctCharAt(fnKwIdx + 2) == '<') {
                            bodyScanner.extractHeaderGenericTypeParams(fnKwIdx + 2, rawAbiMode).paramNames
                        } else {
                            emptySet()
                        }
                    val unboundTypeParams = implHeaderTypeParams + fnHeaderTypeParams
                    val rawRetTy =
                        bodyScanner.extractFnReturnTypeFromHeader(
                            kwIdx,
                            endFnIdx,
                            rawAbiMode,
                            effectiveSelfOwnerKt,
                            implAssocTypes = implAssocTypes,
                            subpkg = subpkg,
                        )
                    val retTy = sanitizeUnboundTypeParamsForCrateReturn(rawRetTy, unboundTypeParams)
                    if (pLists != null || retTy != null) {
                        sink.registerFnSig(subpkg, "$ownerKt.$ktMethod", pLists, retTy, false)
                    }
                    val isReceiverMethod = bodyScanner.extractNonMethodFnParamTokenLists(kwIdx, skipLeadingSelfReceiver = false) == null
                    val fnOwnConstSpecs = bodyScanner.extractFnConstParamSpecsFromHeader(kwIdx)
                    val combinedSpecs =
                        if (isReceiverMethod && ownerKt !in setOf("List", "MutableList", "Array")) {
                            fnOwnConstSpecs
                        } else {
                            (implConstSpecs + fnOwnConstSpecs).distinctBy { it.second }
                        }
                    if (pLists != null && combinedSpecs.isNotEmpty()) {
                        val combinedConsts = combinedSpecs.map { it.second }
                        val arrBindings = computeScannerConstArrayBindings(combinedSpecs, pLists)
                        sink.registerFnConstParams(subpkg, "$ownerKt.$ktMethod", pLists.size, combinedConsts, arrBindings)
                    }
                }
                i = endFnIdx
                pendingAttrs.clear()
                continue
            }
            if (bodyScanner.punctCharAt(i) == ';' || bodyScanner.groupAt(i, Delimiter.Brace) != null) {
                pendingAttrs.clear()
            }
            i++
        }
    }

    companion object {
        private fun sanitizeUnboundTypeParamsForCrateReturn(
            rawRetTy: String?,
            unboundTypeParams: Set<String>,
        ): String? {
            if (rawRetTy == null || unboundTypeParams.isEmpty()) return rawRetTy
            val isNullable = rawRetTy.endsWith("?")
            val base = if (isNullable) rawRetTy.dropLast(1).trim() else rawRetTy.trim()
            if (base in unboundTypeParams) {
                return if (isNullable) "Any?" else null
            }
            if ('<' !in base) return rawRetTy
            val sb = StringBuilder(base.length)
            var idx = 0
            while (idx < base.length) {
                val ch = base[idx]
                if (ch.isLetter() || ch == '_') {
                    var end = idx + 1
                    while (end < base.length && (base[end].isLetterOrDigit() || base[end] == '_')) end++
                    val token = base.substring(idx, end)
                    val prevCh = if (idx > 0) base[idx - 1] else '\u0000'
                    val nextCh = if (end < base.length) base[end] else '\u0000'
                    if (token in unboundTypeParams && prevCh != '.' && nextCh != '<' && nextCh != '.') {
                        sb.append('*')
                    } else {
                        sb.append(token)
                    }
                    idx = end
                } else {
                    sb.append(ch)
                    idx++
                }
            }
            val cleaned = sb.toString()
            return if (isNullable) "$cleaned?" else cleaned
        }

        val SCANNER_ITEM_KEYWORDS =
            wordSet("pub mod struct union enum trait type const static fn unsafe async auto extern use impl")

        fun parseRecordFieldsFromGroup(
            bodyGroup: Group,
            rawAbiMode: Boolean,
            structFieldTypesOut: MutableMap<String, String>,
            ownerKtType: String,
            subpkg: String = "",
            isUnion: Boolean = false,
            excludedTypeParamNames: Set<String> = emptySet(),
            nullableStructFieldsOut: MutableSet<String>? = null,
        ): List<RawFieldTokenSpec> {
            val clauses = RustTokenCursor(bodyGroup.stream().toList()).splitByTopLevelPunct(',')
            val specs = mutableListOf<RawFieldTokenSpec>()
            val seenNames = hashSetOf<String>()
            val makeNullableForUnion = isUnion && !rawAbiMode && !TranslationSession.finalStructs

            fun recordFieldQuickType(ktField: String, rhsSlice: RustTypeSliceInspector) {
                if (nullableStructFieldsOut != null && rhsSlice.extractOptionAngleInnerTokens() != null) {
                    nullableStructFieldsOut += "$ownerKtType.$ktField"
                    if (subpkg.isNotEmpty()) {
                        nullableStructFieldsOut += "$subpkg.$ownerKtType.$ktField"
                    }
                }
                if (rhsSlice.containsExcludedTypeParam(excludedTypeParamNames)) return
                rhsSlice.mapFieldTypeQuick(rawAbiMode)?.let { mappedTy ->
                    val recordedTy = if (makeNullableForUnion && !mappedTy.endsWith("?")) "$mappedTy?" else mappedTy
                    structFieldTypesOut.putIfMissing("$ownerKtType.$ktField", recordedTy)
                    if (subpkg.isNotEmpty()) {
                        structFieldTypesOut.putIfMissing("$subpkg.$ownerKtType.$ktField", recordedTy)
                    }
                }
            }

            if (bodyGroup.delimiter() == Delimiter.Brace) {
                for (clause in clauses) {
                    val strippedAttrs = RustTypeSliceInspector(clause).stripLeadingScannerAttrs()
                    if (strippedAttrs.isEmpty()) continue
                    val afterVis = RustTokenCursor(strippedAttrs).stripLeadingPubVisibility()
                    val fieldCursor = RustTokenCursor(afterVis)
                    if (fieldCursor.size < 3) continue
                    val rawField = fieldCursor.identAt(0) ?: continue
                    if (!fieldCursor.isSingleColonAt(1)) continue
                    val ktField = rustFieldIdentToKotlin(rawField)
                    if (!seenNames.add(ktField)) continue
                    val rhsTokens = RustTypeSliceInspector(afterVis.subList(2, fieldCursor.size)).unwrapPaddingOrMaybeUninit()
                    recordFieldQuickType(ktField, RustTypeSliceInspector(rhsTokens))
                    specs += RawFieldTokenSpec(ktName = ktField, typeTokens = rhsTokens)
                }
            } else if (bodyGroup.delimiter() == Delimiter.Parenthesis) {
                val rawFieldTypes = mutableListOf<List<TokenTree>>()
                for (clause in clauses) {
                    val strippedAttrs = RustTypeSliceInspector(clause).stripLeadingScannerAttrs()
                    if (strippedAttrs.isEmpty()) continue
                    val afterVis = RustTokenCursor(strippedAttrs).stripLeadingPubVisibility()
                    if (afterVis.isEmpty()) continue
                    rawFieldTypes += RustTypeSliceInspector(afterVis).unwrapPaddingOrMaybeUninit()
                }
                val arity = rawFieldTypes.size
                for ((idx, rhsTokens) in rawFieldTypes.withIndex()) {
                    val ktField = tupleFieldPropertyName(idx, arity)
                    recordFieldQuickType(ktField, RustTypeSliceInspector(rhsTokens))
                    specs += RawFieldTokenSpec(ktName = ktField, typeTokens = rhsTokens)
                }
            }
            return specs
        }
    }
}

internal fun discoverSharedInlineModuleRelFiles(byRelPath: Map<String, String>): Set<String> {
    val result = linkedSetOf<String>()
    for ((relFile, rootText) in byRelPath) {
        val fileName = relFile.substringAfterLast('/')
        if (!isRustModuleRootFileName(fileName)) continue
        val relDir = relFile.substringBeforeLast('/', missingDelimiterValue = "")
        val dirPrefix = if (relDir.isEmpty()) "" else "$relDir/"
        val rootTrees = lexScannerTokens(rootText)
        if (rootTrees.isEmpty()) continue

        val macroUseStems = linkedSetOf<String>()
        val topLevelPrivateMods = linkedSetOf<String>()
        val nestedPrivateModCounts = linkedMapOf<String, Int>()
        val pubUseGlobStems = linkedSetOf<String>()

        val rootPatternScanner = InlineModulePatternTokenScanner(rootTrees)
        rootPatternScanner.scanPatterns(
            isTopLevel = true,
            multiplier = 1,
            macroUseStemsOut = macroUseStems,
            topLevelPrivateModsOut = topLevelPrivateMods,
            nestedPrivateModCountsOut = nestedPrivateModCounts,
            pubUseGlobStemsOut = pubUseGlobStems,
        )

        val zeroArgCallCounts = rootPatternScanner.countZeroArgMacroCalls()
        for (macroStem in macroUseStems) {
            val macroRel = "$dirPrefix$macroStem.rs"
            val macroSubMod = "$dirPrefix$macroStem/mod.rs"
            if (macroRel in byRelPath && macroSubMod !in byRelPath) {
                val macroTrees = lexScannerTokens(byRelPath.getValue(macroRel))
                val shouldInlineMacroMod =
                    macroStem == "macros" ||
                        macroStem.endsWith("_macros") ||
                        (macroUseStems.size == 1 && !InlineModulePatternTokenScanner(macroTrees).containsTopLevelTypeDeclTokens())
                if (shouldInlineMacroMod) {
                    result += macroRel
                }
                val macroDefs = LinkedHashMap<String, MacroRulesDef>()
                collectMacroRulesFromTokenTrees(macroTrees, macroDefs)
                for ((mName, mDef) in macroDefs) {
                    val callCount = zeroArgCallCounts[mName] ?: 0
                    if (callCount >= 2) {
                        for (branch in mDef.branches) {
                            if (branch.pattern.isEmpty()) {
                                InlineModulePatternTokenScanner(branch.bodyTokens.toList()).scanPatterns(
                                    isTopLevel = false,
                                    multiplier = callCount,
                                    macroUseStemsOut = macroUseStems,
                                    topLevelPrivateModsOut = topLevelPrivateMods,
                                    nestedPrivateModCountsOut = nestedPrivateModCounts,
                                    pubUseGlobStemsOut = pubUseGlobStems,
                                )
                            }
                        }
                    }
                }
            }
        }

        for (stem in topLevelPrivateMods) {
            val candRel = "$dirPrefix$stem.rs"
            val candSubMod = "$dirPrefix$stem/mod.rs"
            if (stem in pubUseGlobStems && candRel in byRelPath && candSubMod !in byRelPath) {
                result += candRel
            }
        }
        for ((stem, count) in nestedPrivateModCounts) {
            val candRel = "$dirPrefix$stem.rs"
            val candSubMod = "$dirPrefix$stem/mod.rs"
            if (count >= 2 && stem in pubUseGlobStems && candRel in byRelPath && candSubMod !in byRelPath) {
                result += candRel
            }
        }
    }
    return result
}

private class InlineModulePatternTokenScanner(
    trees: List<TokenTree>,
) : RustItemStreamScanner(trees) {
    fun containsTopLevelTypeDeclTokens(): Boolean {
        var i = 0
        while (i < size) {
            val grp = groupAt(i)
            if (grp != null) {
                if (InlineModulePatternTokenScanner(grp.stream().toList()).containsTopLevelTypeDeclTokens()) return true
                i++
                continue
            }
            val macroRules = matchMacroRulesDefAt(i)
            if (macroRules != null) {
                i = macroRules.second
                continue
            }
            val id = identAt(i)
            if (id in setOf("struct", "enum", "union", "trait")) return true
            if (id == "features" && punctCharAt(i + 1) == '!') return true
            i++
        }
        return false
    }

    fun scanPatterns(
        isTopLevel: Boolean,
        multiplier: Int,
        macroUseStemsOut: MutableSet<String>,
        topLevelPrivateModsOut: MutableSet<String>,
        nestedPrivateModCountsOut: MutableMap<String, Int>,
        pubUseGlobStemsOut: MutableSet<String>,
    ) {
        walkItemStream { i, _ ->
            val grp = groupAt(i)
            if (grp != null) {
                InlineModulePatternTokenScanner(grp.stream().toList()).scanPatterns(
                    isTopLevel = false,
                    multiplier = multiplier,
                    macroUseStemsOut = macroUseStemsOut,
                    topLevelPrivateModsOut = topLevelPrivateModsOut,
                    nestedPrivateModCountsOut = nestedPrivateModCountsOut,
                    pubUseGlobStemsOut = pubUseGlobStemsOut,
                )
                return@walkItemStream i + 1
            }
            val modDecl = matchModDeclAt(i)
            if (modDecl != null) {
                val (isPub, modIdent, nextIdx) = modDecl
                if (!isPub) {
                    val hasCfg = hasPendingAttrIdent("cfg")
                    val hasMacroUse = hasPendingAttrIdent("macro_use")
                    if (isTopLevel && !hasCfg) {
                        if (hasMacroUse) macroUseStemsOut += modIdent
                        topLevelPrivateModsOut += modIdent
                    } else {
                        nestedPrivateModCountsOut[modIdent] = (nestedPrivateModCountsOut[modIdent] ?: 0) + multiplier
                    }
                }
                return@walkItemStream nextIdx
            }
            if (identAt(i) == "pub") {
                val uIdx = copyOptionalPubVisibility(i)
                if (identAt(uIdx) == "use") {
                    var endUse = uIdx + 1
                    while (endUse < size && punctCharAt(endUse) != ';') {
                        endUse++
                    }
                    if (endUse - (uIdx + 1) >= 4 &&
                        punctCharAt(endUse - 1) == '*' &&
                        punctCharAt(endUse - 2) == ':' &&
                        punctCharAt(endUse - 3) == ':'
                    ) {
                        cleanIdentAt(endUse - 4)?.let { pubUseGlobStemsOut += it }
                    }
                    return@walkItemStream if (endUse < size) endUse + 1 else endUse
                }
            }
            null
        }
    }

    fun countZeroArgMacroCalls(): Map<String, Int> {
        val counts = linkedMapOf<String, Int>()
        collectZeroArgCallsInto(counts)
        return counts
    }

    private fun collectZeroArgCallsInto(counts: MutableMap<String, Int>) {
        var i = 0
        while (i < size) {
            val grp = groupAt(i)
            if (grp != null) {
                InlineModulePatternTokenScanner(grp.stream().toList()).collectZeroArgCallsInto(counts)
                i++
                continue
            }
            val macroGrp = if (identAt(i) != null && punctCharAt(i + 1) == '!') groupAt(i + 2) else null
            if (macroGrp != null) {
                if (macroGrp.stream().isEmpty()) {
                    val mName = cleanIdentAt(i).orEmpty()
                    counts[mName] = (counts[mName] ?: 0) + 1
                } else {
                    InlineModulePatternTokenScanner(macroGrp.stream().toList()).collectZeroArgCallsInto(counts)
                }
                i += 3
                continue
            }
            i++
        }
    }
}

private fun computeScannerConstArrayBindings(
    constSpecs: List<Triple<String, String, String>>,
    paramTypeLists: List<List<TokenTree>>,
): Map<String, Pair<Int, String>> {
    if (constSpecs.isEmpty() || paramTypeLists.isEmpty()) return emptyMap()
    val result = linkedMapOf<String, Pair<Int, String>>()
    for ((rawConst, ktConst, scalarIdent) in constSpecs) {
        if (ktConst in result) continue
        val matchedIdx =
            paramTypeLists.indexOfFirst { paramTokens ->
                extractDirectArrayLengthIdentFromParamTokens(paramTokens) == rawConst
            }
        if (matchedIdx >= 0) {
            result[ktConst] = matchedIdx to scalarIdent
        }
    }
    return result
}

private fun extractDirectArrayLengthIdentFromParamTokens(rawTokens: List<TokenTree>): String? {
    var tokens = rawTokens
    while (tokens.size == 1 && (tokens[0] as? TokenTree.Group)?.value?.delimiter() == Delimiter.Parenthesis) {
        tokens = (tokens[0] as TokenTree.Group).value.stream().toList()
    }
    val cur = RustTokenCursor(tokens)
    var i = 0
    while (i < cur.size) {
        when {
            cur.punctCharAt(i) == '&' -> i++
            cur.punctCharAt(i) == '\'' -> i += if (i + 1 < cur.size && cur.identAt(i + 1) != null) 2 else 1
            cur.identAt(i) == "mut" -> i++
            else -> break
        }
    }
    if (i != cur.size - 1) return null
    val bracketGrp = cur.groupAt(i, Delimiter.Bracket) ?: return null
    val parts = RustTokenCursor(bracketGrp.stream().toList()).splitByTopLevelPunct(';')
    if (parts.size != 2) return null
    var lenTokens = parts[1]
    while (lenTokens.size == 1 && (lenTokens[0] as? TokenTree.Group)?.value?.delimiter() == Delimiter.Parenthesis) {
        lenTokens = (lenTokens[0] as TokenTree.Group).value.stream().toList()
    }
    val lenCur = RustTokenCursor(lenTokens)
    return if (lenCur.size == 1) lenCur.cleanIdentAt(0) else null
}
