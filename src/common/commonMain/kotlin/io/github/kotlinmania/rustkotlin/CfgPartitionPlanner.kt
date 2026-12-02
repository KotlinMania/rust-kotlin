package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenTree

/**
 * Target KMP source-set destination inferred from a Rust module's accumulated `#[cfg(...)]`
 * and `#![cfg(...)]` predicates when emitting into a KMP project root.
 */
internal sealed class CfgSourcePartition {
    abstract val mainRoot: String
    abstract val testRoot: String

    data object Core : CfgSourcePartition() {
        override val mainRoot: String = "src/common/commonMain"
        override val testRoot: String = "src/common/commonTest"
    }

    data class Feature(
        val name: String,
        val requiredFeatures: Set<String>,
        val targetMainSubDir: String = "commonMain",
        val targetTestSubDir: String = "commonTest",
        val cfgHints: CfgTargetProfile = CfgTargetProfile(),
        val overrideMainRoot: String? = null,
        val overrideTestRoot: String? = null,
    ) : CfgSourcePartition() {
        private val leafCamel: String
            get() = partitionSlugToCamelCase(name)

        override val mainRoot: String =
            overrideMainRoot
                ?: if (targetMainSubDir == "commonMain") {
                    "src/features/$name/${leafCamel}Main"
                } else {
                    "src/features/$name/$targetMainSubDir"
                }

        override val testRoot: String =
            overrideTestRoot
                ?: if (targetTestSubDir == "commonTest") {
                    "src/features/$name/${leafCamel}Test"
                } else {
                    "src/features/$name/$targetTestSubDir"
                }
    }

    data class FeatureFallback(
        val fallbackName: String,
        val disabledFeatures: Set<String>,
        val cfgHints: CfgTargetProfile = CfgTargetProfile(),
        val overrideMainRoot: String? = null,
        val overrideTestRoot: String? = null,
    ) : CfgSourcePartition() {
        private val leafCamel: String
            get() = partitionSlugToCamelCase("without-$fallbackName")

        override val mainRoot: String =
            overrideMainRoot ?: "src/features/without-$fallbackName/${leafCamel}Main"

        override val testRoot: String =
            overrideTestRoot ?: "src/features/without-$fallbackName/${leafCamel}Test"
    }

    data class TargetSourceSet(
        override val mainRoot: String,
        override val testRoot: String,
        val cfgHints: CfgTargetProfile,
    ) : CfgSourcePartition()

    data object UnsupportedTarget : CfgSourcePartition() {
        override val mainRoot: String = ""
        override val testRoot: String = ""
    }
}

/**
 * Partition plan computed across all `.rs` modules discovered under one crate root.
 */
internal data class CrateCfgPartitionPlan(
    val partitionsByPrefix: Map<String, CfgSourcePartition> = emptyMap(),
    val allPartitionedFeatures: Set<String> = emptySet(),
) {
    fun partitionForRelPath(relPath: String): CfgSourcePartition {
        if (partitionsByPrefix.isEmpty()) return CfgSourcePartition.Core
        val norm = relPath.replace('\\', '/').trimStart('/')
        val withoutExt = norm.removeSuffix(".rs").removeSuffix(".RS")
        val fileName = norm.substringAfterLast('/')
        val directKey =
            if (fileName.equals("mod.rs", ignoreCase = true)) {
                withoutExt.removeSuffix("/mod").removeSuffix("mod")
            } else {
                withoutExt
            }
        var cur = directKey
        while (cur.isNotEmpty()) {
            partitionsByPrefix[cur]?.let { return it }
            cur = cur.substringBeforeLast('/', missingDelimiterValue = "")
        }
        return partitionsByPrefix[""] ?: CfgSourcePartition.Core
    }
}

/**
 * Derives an effective [CfgTargetProfile] for translating files inside [partition], preventing
 * open-world feature/target bleed-through into `commonMain` or rival feature partitions.
 */
internal fun CfgTargetProfile.forPartition(
    partition: CfgSourcePartition,
    allPartitionedFeatures: Set<String>,
): CfgTargetProfile {
    val featureDisableFlags =
        when (partition) {
            is CfgSourcePartition.Feature ->
                (allPartitionedFeatures - partition.requiredFeatures).map { "feature=$it" }
            is CfgSourcePartition.FeatureFallback ->
                (allPartitionedFeatures + partition.disabledFeatures).map { "feature=$it" }
            is CfgSourcePartition.Core,
            is CfgSourcePartition.TargetSourceSet,
            is CfgSourcePartition.UnsupportedTarget,
            ->
                if (enabledFeatures == null) {
                    allPartitionedFeatures.map { "feature=$it" }
                } else {
                    emptyList()
                }
        }
    val hints =
        when (partition) {
            is CfgSourcePartition.Feature -> partition.cfgHints
            is CfgSourcePartition.FeatureFallback -> partition.cfgHints
            is CfgSourcePartition.TargetSourceSet -> partition.cfgHints
            is CfgSourcePartition.Core,
            is CfgSourcePartition.UnsupportedTarget,
            -> CfgTargetProfile()
        }
    val nextEnabledFeatures =
        if (partition is CfgSourcePartition.Feature) {
            enabledFeatures.orEmpty() + partition.requiredFeatures
        } else {
            enabledFeatures
        }
    val nextDisabledFlags =
        if (featureDisableFlags.isEmpty()) disabledCfgFlags else disabledCfgFlags + featureDisableFlags
    return copy(
        pointerWidth = if (hints.pointerWidth != 64) hints.pointerWidth else pointerWidth,
        targetArch = targetArch ?: hints.targetArch,
        targetOs = targetOs ?: hints.targetOs,
        targetEnv = targetEnv ?: hints.targetEnv,
        targetVendor = targetVendor ?: hints.targetVendor,
        targetFamilies = targetFamilies ?: hints.targetFamilies,
        enabledFeatures = nextEnabledFeatures,
        disabledCfgFlags = nextDisabledFlags,
    )
}

/**
 * Scans [sourcesByRelPath] to build a deterministic module-tree [CrateCfgPartitionPlan] mapping
 * feature- and target-gated modules to structured KMP source roots.
 */
internal fun collectModuleCfgPartitions(
    sourcesByRelPath: Map<String, String>,
    partitionDirOverrides: Map<String, Pair<String, String>> = emptyMap(),
): CrateCfgPartitionPlan {
    if (sourcesByRelPath.isEmpty()) return CrateCfgPartitionPlan()
    val declNodesByTarget = linkedMapOf<String, MutableList<CfgModDeclRecord>>()
    val fileInnerPredsByPrefix = linkedMapOf<String, List<CfgNode>>()
    val parentPrefixByChildPrefix = linkedMapOf<String, String>()

    for ((relFileRaw, sourceText) in sourcesByRelPath) {
        val relFile = relFileRaw.replace('\\', '/').trimStart('/')
        val tokens = lexScannerTokens(sourceText)
        if (tokens.isEmpty()) continue
        val ownPrefix = modulePrefixForRelFile(relFile)
        val innerPreds = extractInnerCfgPredicates(tokens)
        if (innerPreds.isNotEmpty()) {
            fileInnerPredsByPrefix[ownPrefix] = innerPreds
        }
        if ("mod" !in sourceText && "cfg_if" !in sourceText && "cfg_select" !in sourceText) continue
        val relDir = relFile.substringBeforeLast('/', missingDelimiterValue = "")
        val childBaseDir = childModuleBaseDir(relFile, relDir)
        ModulePartitionDeclScanner(tokens).scan(
            parentPrefix = ownPrefix,
            relDir = relDir,
            childBaseDir = childBaseDir,
            inheritedPreds = emptyList(),
            declNodesOut = declNodesByTarget,
            parentEdgeOut = parentPrefixByChildPrefix,
        )
    }

    val allKnownPrefixes =
        linkedSetOf<String>().apply {
            addAll(declNodesByTarget.keys)
            addAll(fileInnerPredsByPrefix.keys)
            for (relRaw in sourcesByRelPath.keys) {
                val p = modulePrefixForRelFile(relRaw.replace('\\', '/').trimStart('/'))
                if (p.isNotEmpty()) add(p)
            }
        }

    val allPartitionedFeatures = linkedSetOf<String>()
    val resolvedPartitions = linkedMapOf<String, CfgSourcePartition>()
    val visiting = hashSetOf<String>()

    fun resolvePrefix(prefix: String): CfgSourcePartition {
        resolvedPartitions[prefix]?.let { return it }
        if (!visiting.add(prefix)) return CfgSourcePartition.Core
        try {
            val parentPrefix =
                parentPrefixByChildPrefix[prefix]
                    ?: prefix.substringBeforeLast('/', missingDelimiterValue = "").takeIf { it.isNotEmpty() }
            val parentPartition = if (parentPrefix != null) resolvePrefix(parentPrefix) else CfgSourcePartition.Core
            val ownInnerPreds = fileInnerPredsByPrefix[prefix].orEmpty()
            val declRecords = declNodesByTarget[prefix].orEmpty()

            val ownPartition =
                classifyModulePredicates(
                    declRecords = declRecords,
                    ownInnerPreds = ownInnerPreds,
                    allPartitionedFeaturesOut = allPartitionedFeatures,
                )
            val combined = mergeParentAndChildPartition(parentPartition, ownPartition, allPartitionedFeatures)
            resolvedPartitions[prefix] = combined
            return combined
        } finally {
            visiting.remove(prefix)
        }
    }

    for (prefix in allKnownPrefixes.sortedBy { it.count { ch -> ch == '/' } }) {
        val part = resolvePrefix(prefix)
        if (part is CfgSourcePartition.Feature) {
            allPartitionedFeatures += part.requiredFeatures
        }
    }

    val nonCore =
        resolvedPartitions
            .filterValues { it !is CfgSourcePartition.Core }
            .mapValues { (_, part) -> applyPartitionDirOverrides(part, partitionDirOverrides) }
    return CrateCfgPartitionPlan(
        partitionsByPrefix = nonCore,
        allPartitionedFeatures = allPartitionedFeatures,
    )
}

private data class CfgModDeclRecord(
    val predicates: List<CfgNode>,
)

private fun modulePrefixForRelFile(relFile: String): String {
    val norm = relFile.replace('\\', '/').trimStart('/')
    val withoutExt = norm.removeSuffix(".rs").removeSuffix(".RS")
    val fileName = norm.substringAfterLast('/')
    return when {
        fileName.equals("lib.rs", ignoreCase = true) || fileName.equals("main.rs", ignoreCase = true) -> ""
        fileName.equals("mod.rs", ignoreCase = true) -> withoutExt.removeSuffix("/mod").removeSuffix("mod")
        else -> withoutExt
    }
}

private fun childModuleBaseDir(relFile: String, relDir: String): String {
    val fileName = relFile.substringAfterLast('/')
    val stem = fileName.removeSuffix(".rs").removeSuffix(".RS")
    return when {
        isRustModuleRootFileName(fileName) || fileName.equals("main.rs", ignoreCase = true) -> relDir
        relDir.isEmpty() -> stem
        else -> "$relDir/$stem"
    }
}

private fun extractInnerCfgPredicates(tokens: List<TokenTree>): List<CfgNode> {
    val cursor = RustTokenCursor(tokens)
    val preds = mutableListOf<CfgNode>()
    var idx = 0
    while (idx + 2 < tokens.size) {
        if (cursor.punctCharAt(idx) == '#' && cursor.punctCharAt(idx + 1) == '!') {
            val bracket = cursor.groupAt(idx + 2, Delimiter.Bracket)
            if (bracket != null) {
                parseCfgAttrNode(bracket.stream().toList())?.let { preds += it }
                idx += 3
                continue
            }
        }
        idx++
    }
    return preds
}

private class ModulePartitionDeclScanner(
    trees: List<TokenTree>,
) : RustItemStreamScanner(trees) {
    fun scan(
        parentPrefix: String,
        relDir: String,
        childBaseDir: String,
        inheritedPreds: List<CfgNode>,
        declNodesOut: MutableMap<String, MutableList<CfgModDeclRecord>>,
        parentEdgeOut: MutableMap<String, String>,
    ) {
        walkItemStream { idx, attrs ->
            if (hasCfgTestAttributeGroups(attrs, inheritedPreds)) {
                return@walkItemStream skipAfterItemHeader(idx)
            }
            val modDecl = matchModDeclAt(idx)
            if (modDecl != null) {
                val rawMod = modDecl.second
                val pathOverride = extractPathOverrideFromAttrGroups(attrs)
                val targetPrefix =
                    when {
                        pathOverride != null -> {
                            val stripped = pathOverride.removeSuffix(".rs").removeSuffix(".RS").removeSuffix("/mod")
                            if (relDir.isEmpty()) stripped else "$relDir/$stripped"
                        }
                        childBaseDir.isEmpty() -> rawMod
                        else -> "$childBaseDir/$rawMod"
                    }
                val ownPreds = attrs.mapNotNull(::parseCfgAttrNode)
                if (ownPreds.all { !it.isDocOnly() }) {
                    val combinedPreds = inheritedPreds + ownPreds
                    declNodesOut.getOrPut(targetPrefix) { mutableListOf() } += CfgModDeclRecord(combinedPreds)
                    if (parentPrefix.isNotEmpty() && targetPrefix !in parentEdgeOut) {
                        parentEdgeOut[targetPrefix] = parentPrefix
                    }
                }
                return@walkItemStream modDecl.third
            }
            val macroIdent = identAt(idx)
            val nextGrp = groupAt(idx + 2)
            if ((macroIdent == "cfg_if" || macroIdent == "cfg_select" || macroIdent == "cfg_select_nofmt") &&
                punctCharAt(idx + 1) == '!' &&
                (nextGrp?.delimiter() == Delimiter.Brace || nextGrp?.delimiter() == Delimiter.Parenthesis)
            ) {
                val innerTrees = nextGrp.stream().toList()
                val arms =
                    if (macroIdent == "cfg_if") {
                        parseCfgIfArms(innerTrees)
                    } else {
                        parseCfgSelectArms(innerTrees)
                    }
                if (arms != null) {
                    val ownOuterPreds = attrs.mapNotNull(::parseCfgAttrNode)
                    scanCfgBranchArms(
                        arms = arms,
                        parentPrefix = parentPrefix,
                        relDir = relDir,
                        childBaseDir = childBaseDir,
                        inheritedPreds = inheritedPreds + ownOuterPreds,
                        declNodesOut = declNodesOut,
                        parentEdgeOut = parentEdgeOut,
                    )
                    return@walkItemStream idx + 3
                }
            }
            null
        }
    }

    private fun scanCfgBranchArms(
        arms: List<CfgBranchArm>,
        parentPrefix: String,
        relDir: String,
        childBaseDir: String,
        inheritedPreds: List<CfgNode>,
        declNodesOut: MutableMap<String, MutableList<CfgModDeclRecord>>,
        parentEdgeOut: MutableMap<String, String>,
    ) {
        val priorArmNodes = mutableListOf<CfgNode>()
        for (arm in arms) {
            val armNode = arm.predicateTokens?.let(::parseCfgExprTokens)
            if (armNode != null && armNode.isDocOnly()) continue
            val effectiveArmPreds =
                when {
                    armNode != null -> inheritedPreds + armNode
                    priorArmNodes.size == 1 -> inheritedPreds + CfgNode.Not(priorArmNodes.single())
                    priorArmNodes.size > 1 -> inheritedPreds + CfgNode.Not(CfgNode.Any(priorArmNodes.toList()))
                    else -> inheritedPreds
                }
            if (armNode != null) priorArmNodes += armNode
            ModulePartitionDeclScanner(arm.bodyTokens).scan(
                parentPrefix = parentPrefix,
                relDir = relDir,
                childBaseDir = childBaseDir,
                inheritedPreds = effectiveArmPreds,
                declNodesOut = declNodesOut,
                parentEdgeOut = parentEdgeOut,
            )
        }
    }
}

private fun hasCfgTestAttributeGroups(
    attrs: List<List<TokenTree>>,
    inheritedPreds: List<CfgNode>,
): Boolean {
    if (inheritedPreds.any { it.containsBareFlag("test") }) return true
    for (attrTokens in attrs) {
        val node = parseCfgAttrNode(attrTokens) ?: continue
        if (node.containsBareFlag("test")) return true
    }
    return false
}

private fun extractPathOverrideFromAttrGroups(attrs: List<List<TokenTree>>): String? {
    for (attrTokens in attrs) {
        val c = RustTokenCursor(attrTokens)
        if (c.size == 3 && c.identAt(0) == "path" && c.punctCharAt(1) == '=') {
            val strVal = c.stringLiteralAt(2)
            if (!strVal.isNullOrBlank()) return strVal.replace('\\', '/').trimStart('/')
        }
    }
    return null
}

private sealed interface CfgNode {
    data class BareFlag(
        val name: String,
    ) : CfgNode

    data class KeyValue(
        val key: String,
        val value: String,
    ) : CfgNode

    data class All(
        val children: List<CfgNode>,
    ) : CfgNode

    data class Any(
        val children: List<CfgNode>,
    ) : CfgNode

    data class Not(
        val inner: CfgNode,
    ) : CfgNode

    fun isDocOnly(): Boolean =
        when (this) {
            is BareFlag -> name in DOC_ONLY_FLAGS
            is All -> children.any { it.isDocOnly() }
            is Any -> children.isNotEmpty() && children.all { it.isDocOnly() }
            is Not, is KeyValue -> false
        }

    fun containsBareFlag(flag: String): Boolean =
        when (this) {
            is BareFlag -> name == flag
            is All -> children.any { it.containsBareFlag(flag) }
            is Any, is Not, is KeyValue -> false
        }

    companion object {
        private val DOC_ONLY_FLAGS = setOf("doc", "docsrs", "miri", "kani", "doctest", "bootstrap")
    }
}

private fun parseCfgAttrNode(attrTokens: List<TokenTree>): CfgNode? {
    val c = RustTokenCursor(attrTokens)
    val grp = if (c.size == 2 && c.identAt(0) == "cfg") c.groupAt(1, Delimiter.Parenthesis) else null
    return grp?.let { parseCfgExprTokens(it.stream().toList()) }
}

private fun parseCfgExprTokens(tokens: List<TokenTree>): CfgNode? {
    val c = RustTokenCursor(tokens)
    if (c.size == 2) {
        val fnIdent = c.cleanIdentAt(0)
        val grp = c.groupAt(1, Delimiter.Parenthesis)
        if (fnIdent != null && grp != null) {
            val clauses =
                RustTokenCursor(grp.stream().toList())
                    .splitByTopLevelPunct(',')
                    .mapNotNull(::parseCfgExprTokens)
            return when (fnIdent) {
                "all" -> CfgNode.All(clauses)
                "any" -> CfgNode.Any(clauses)
                "not" -> clauses.singleOrNull()?.let(CfgNode::Not)
                else -> null
            }
        }
    }
    if (c.size >= 3 && c.punctCharAt(c.size - 2) == '=') {
        val lit = tokens[c.size - 1] as? TokenTree.Literal ?: return null
        val litVal = unquoteCfgStringLiteral(lit) ?: return null
        val segs = mutableListOf<String>()
        var idx = 0
        val keyEnd = c.size - 2
        while (idx < keyEnd) {
            val seg = c.cleanIdentAt(idx) ?: return null
            segs += seg
            if (idx + 1 < keyEnd && !c.isDoubleColonAt(idx + 1)) return null
            idx += 3
        }
        val key = segs.joinToString("::")
        return if (key.isEmpty()) null else CfgNode.KeyValue(key, litVal)
    }
    val bare = c.cleanIdentAt(0)
    return if (c.size == 1 && bare != null) CfgNode.BareFlag(bare) else null
}

private fun mergeParentAndChildPartition(
    parent: CfgSourcePartition,
    own: CfgSourcePartition,
    allFeaturesOut: MutableSet<String>,
): CfgSourcePartition {
    if (own is CfgSourcePartition.UnsupportedTarget || parent is CfgSourcePartition.UnsupportedTarget) {
        return CfgSourcePartition.UnsupportedTarget
    }
    if (parent !is CfgSourcePartition.Feature) {
        return if (own is CfgSourcePartition.Core) parent else own
    }
    return when (own) {
        is CfgSourcePartition.Core -> parent
        is CfgSourcePartition.Feature -> {
            val mergedFeatures = parent.requiredFeatures + own.requiredFeatures
            allFeaturesOut += mergedFeatures
            val subDirMain =
                if (own.targetMainSubDir != "commonMain") own.targetMainSubDir else parent.targetMainSubDir
            val subDirTest =
                if (own.targetTestSubDir != "commonTest") own.targetTestSubDir else parent.targetTestSubDir
            CfgSourcePartition.Feature(
                name = own.name,
                requiredFeatures = mergedFeatures,
                targetMainSubDir = subDirMain,
                targetTestSubDir = subDirTest,
                cfgHints = mergeCfgHints(parent.cfgHints, own.cfgHints),
            )
        }
        is CfgSourcePartition.FeatureFallback ->
            CfgSourcePartition.Feature(
                name = parent.name,
                requiredFeatures = parent.requiredFeatures,
                targetMainSubDir = parent.targetMainSubDir,
                targetTestSubDir = parent.targetTestSubDir,
                cfgHints = mergeCfgHints(parent.cfgHints, own.cfgHints),
            )
        is CfgSourcePartition.TargetSourceSet -> {
            val (subMain, subTest) = featureTargetSubDirForTargetSet(own)
            CfgSourcePartition.Feature(
                name = parent.name,
                requiredFeatures = parent.requiredFeatures,
                targetMainSubDir = subMain,
                targetTestSubDir = subTest,
                cfgHints = mergeCfgHints(parent.cfgHints, own.cfgHints),
            )
        }
        is CfgSourcePartition.UnsupportedTarget -> CfgSourcePartition.UnsupportedTarget
    }
}

private fun featureTargetSubDirForTargetSet(target: CfgSourcePartition.TargetSourceSet): Pair<String, String> =
    when (target.mainRoot) {
        "src/common/hostSystemMain" -> "hostSystemMain" to "hostSystemTest"
        "src/apple/macos/macosMain" -> "macosMain" to "macosTest"
        "src/apple/ios/iosMain" -> "iosMain" to "iosTest"
        "src/apple/tvos/tvosMain" -> "tvosMain" to "tvosTest"
        "src/apple/watchos/watchosMain" -> "watchosMain" to "watchosTest"
        "src/apple/appleMain" -> "appleMain" to "appleTest"
        "src/native/linux/linuxMain" -> "linuxMain" to "linuxTest"
        "src/android/native/androidNativeMain" -> "androidNativeMain" to "androidNativeTest"
        "src/native/mingw/mingwMain" -> "mingwMain" to "mingwTest"
        "src/native/posix/posixMain" -> "posixMain" to "posixTest"
        "src/targets/x86_64/x86_64Main" -> "x86_64Main" to "x86_64Test"
        "src/targets/aarch64/aarch64Main" -> "aarch64Main" to "aarch64Test"
        "src/targets/wasm32/wasm32Main" -> "wasm32Main" to "wasm32Test"
        else -> "commonMain" to "commonTest"
    }

private fun mergeCfgHints(first: CfgTargetProfile, second: CfgTargetProfile): CfgTargetProfile =
    CfgTargetProfile(
        pointerWidth = if (second.pointerWidth != 64) second.pointerWidth else first.pointerWidth,
        targetArch = second.targetArch ?: first.targetArch,
        targetOs = second.targetOs ?: first.targetOs,
        targetEnv = second.targetEnv ?: first.targetEnv,
        targetVendor = second.targetVendor ?: first.targetVendor,
        targetFamilies = second.targetFamilies ?: first.targetFamilies,
    )

private fun classifyModulePredicates(
    declRecords: List<CfgModDeclRecord>,
    ownInnerPreds: List<CfgNode>,
    allPartitionedFeaturesOut: MutableSet<String>,
): CfgSourcePartition {
    if (declRecords.any { it.predicates.isEmpty() } && ownInnerPreds.isEmpty()) {
        return CfgSourcePartition.Core
    }
    val allPredicateSets =
        if (declRecords.isNotEmpty()) {
            declRecords.map { it.predicates + ownInnerPreds }
        } else if (ownInnerPreds.isNotEmpty()) {
            listOf(ownInnerPreds)
        } else {
            return CfgSourcePartition.Core
        }

    val candidates = allPredicateSets.map { classifySinglePredicateChain(it, allPartitionedFeaturesOut) }
    val active = candidates.filter { it !is CfgSourcePartition.UnsupportedTarget }
    if (active.isEmpty()) return CfgSourcePartition.UnsupportedTarget
    if (active.any { it is CfgSourcePartition.Core }) return CfgSourcePartition.Core
    return active.first()
}

private fun classifySinglePredicateChain(
    preds: List<CfgNode>,
    allFeaturesOut: MutableSet<String>,
): CfgSourcePartition {
    val positiveFeatures = linkedSetOf<String>()
    val positiveTargetNodes = mutableListOf<CfgNode>()
    val negatedFeatureNodes = mutableListOf<CfgNode>()

    for (pred in preds) {
        if (isDefinitelyUnsupportedPredicate(pred)) {
            return CfgSourcePartition.UnsupportedTarget
        }
        collectPositiveAndNegatedSignals(
            node = pred,
            positiveFeaturesOut = positiveFeatures,
            positiveTargetNodesOut = positiveTargetNodes,
            negatedFeatureNodesOut = negatedFeatureNodes,
        )
    }

    if (positiveFeatures.isNotEmpty()) {
        allFeaturesOut += positiveFeatures
        val leafName = sanitizePartitionSlug(positiveFeatures.last())
        val targetPartition = classifyTargetNodes(positiveTargetNodes)
        if (targetPartition is CfgSourcePartition.UnsupportedTarget) {
            return CfgSourcePartition.UnsupportedTarget
        }
        val (targetSubMain, targetSubTest, cfgHints) =
            if (targetPartition is CfgSourcePartition.TargetSourceSet) {
                val (m, t) = featureTargetSubDirForTargetSet(targetPartition)
                Triple(m, t, targetPartition.cfgHints)
            } else {
                Triple("commonMain", "commonTest", CfgTargetProfile())
            }
        return CfgSourcePartition.Feature(
            name = leafName,
            requiredFeatures = positiveFeatures,
            targetMainSubDir = targetSubMain,
            targetTestSubDir = targetSubTest,
            cfgHints = cfgHints,
        )
    }

    if (negatedFeatureNodes.isNotEmpty()) {
        val fallbackParts = mutableListOf<String>()
        val disabledFeats = linkedSetOf<String>()
        for (negNode in negatedFeatureNodes) {
            collectFallbackSlugAndFeatures(negNode, fallbackParts, disabledFeats)
        }
        allFeaturesOut += disabledFeats
        val slug = fallbackParts.distinct().joinToString("-").ifEmpty { "feature" }
        return CfgSourcePartition.FeatureFallback(
            fallbackName = slug,
            disabledFeatures = disabledFeats,
        )
    }

    return classifyTargetNodes(positiveTargetNodes)
}

private fun collectPositiveAndNegatedSignals(
    node: CfgNode,
    positiveFeaturesOut: MutableSet<String>,
    positiveTargetNodesOut: MutableList<CfgNode>,
    negatedFeatureNodesOut: MutableList<CfgNode>,
) {
    when (node) {
        is CfgNode.All -> {
            for (child in node.children) {
                collectPositiveAndNegatedSignals(
                    node = child,
                    positiveFeaturesOut = positiveFeaturesOut,
                    positiveTargetNodesOut = positiveTargetNodesOut,
                    negatedFeatureNodesOut = negatedFeatureNodesOut,
                )
            }
        }
        is CfgNode.KeyValue -> {
            if (node.key == "feature") {
                positiveFeaturesOut += node.value
            } else {
                positiveTargetNodesOut += node
            }
        }
        is CfgNode.BareFlag -> positiveTargetNodesOut += node
        is CfgNode.Not -> {
            if (node.inner.mentionsKey("feature")) {
                negatedFeatureNodesOut += node.inner
            } else {
                positiveTargetNodesOut += node
            }
        }
        is CfgNode.Any -> {
            val branchFeatures = node.children.mapNotNull { singlePositiveFeature(it) }
            if (node.children.isNotEmpty() && branchFeatures.size == node.children.size) {
                positiveFeaturesOut += branchFeatures.joinToString("-or-")
            } else if (!node.mentionsKey("feature")) {
                positiveTargetNodesOut += node
            }
        }
    }
}

private fun singlePositiveFeature(node: CfgNode): String? =
    when (node) {
        is CfgNode.KeyValue -> node.value.takeIf { node.key == "feature" }
        else -> null
    }

private fun CfgNode.mentionsKey(keyName: String): Boolean =
    when (this) {
        is CfgNode.KeyValue -> key == keyName
        is CfgNode.All -> children.any { it.mentionsKey(keyName) }
        is CfgNode.Any -> children.any { it.mentionsKey(keyName) }
        is CfgNode.Not -> inner.mentionsKey(keyName)
        is CfgNode.BareFlag -> false
    }

private fun collectFallbackSlugAndFeatures(
    node: CfgNode,
    slugPartsOut: MutableList<String>,
    disabledFeaturesOut: MutableSet<String>,
) {
    when (node) {
        is CfgNode.KeyValue -> {
            if (node.key == "feature") {
                disabledFeaturesOut += node.value
                slugPartsOut += sanitizePartitionSlug(node.value)
            } else if (node.key == "target_os" || node.key == "target_arch" || node.key == "target_family") {
                slugPartsOut += sanitizePartitionSlug(node.value)
            }
        }
        is CfgNode.BareFlag -> slugPartsOut += sanitizePartitionSlug(node.name)
        is CfgNode.All -> node.children.forEach { collectFallbackSlugAndFeatures(it, slugPartsOut, disabledFeaturesOut) }
        is CfgNode.Any -> node.children.forEach { collectFallbackSlugAndFeatures(it, slugPartsOut, disabledFeaturesOut) }
        is CfgNode.Not -> collectFallbackSlugAndFeatures(node.inner, slugPartsOut, disabledFeaturesOut)
    }
}

private fun isDefinitelyUnsupportedPredicate(node: CfgNode): Boolean =
    when (node) {
        is CfgNode.KeyValue ->
            (node.key == "target_os" && node.value in UNSUPPORTED_RUST_TARGET_OS) ||
                (node.key == "target_env" && node.value in UNSUPPORTED_RUST_TARGET_ENV) ||
                (node.key == "target_vendor" && node.value in UNSUPPORTED_RUST_TARGET_VENDOR) ||
                (node.key == "target_arch" && node.value in RETIRED_32_BIT_ARCHS)
        is CfgNode.All -> node.children.any(::isDefinitelyUnsupportedPredicate)
        is CfgNode.Any -> node.children.isNotEmpty() && node.children.all(::isDefinitelyUnsupportedPredicate)
        is CfgNode.Not, is CfgNode.BareFlag -> false
    }

private fun classifyTargetNodes(nodes: List<CfgNode>): CfgSourcePartition {
    if (nodes.isEmpty()) return CfgSourcePartition.Core
    var selected: CfgSourcePartition = CfgSourcePartition.Core
    for (node in nodes) {
        val next = classifySingleTargetNode(node)
        if (next is CfgSourcePartition.UnsupportedTarget) return CfgSourcePartition.UnsupportedTarget
        if (next is CfgSourcePartition.TargetSourceSet) {
            selected = next
        }
    }
    return selected
}

private fun classifySingleTargetNode(node: CfgNode): CfgSourcePartition {
    if (isDefinitelyUnsupportedPredicate(node)) return CfgSourcePartition.UnsupportedTarget
    if (isNotWasmPredicate(node)) {
        return CfgSourcePartition.TargetSourceSet(
            mainRoot = "src/common/hostSystemMain",
            testRoot = "src/common/hostSystemTest",
            cfgHints = CfgTargetProfile(),
        )
    }
    return when (node) {
        is CfgNode.KeyValue -> classifyKeyValueTarget(node.key, node.value)
        is CfgNode.BareFlag ->
            when (node.name) {
                "unix" ->
                    CfgSourcePartition.TargetSourceSet(
                        mainRoot = "src/native/posix/posixMain",
                        testRoot = "src/native/posix/posixTest",
                        cfgHints = CfgTargetProfile(targetFamilies = setOf("unix")),
                    )
                "windows" ->
                    CfgSourcePartition.TargetSourceSet(
                        mainRoot = "src/native/mingw/mingwMain",
                        testRoot = "src/native/mingw/mingwTest",
                        cfgHints = CfgTargetProfile(targetOs = "windows", targetFamilies = setOf("windows")),
                    )
                "wasm" -> wasmTargetPartition()
                else -> CfgSourcePartition.Core
            }
        is CfgNode.Any -> classifyAnyTargetNode(node)
        is CfgNode.All -> classifyTargetNodes(node.children)
        is CfgNode.Not -> CfgSourcePartition.Core
    }
}

private fun classifyKeyValueTarget(key: String, value: String): CfgSourcePartition =
    when (key) {
        "target_os" ->
            when (value) {
                "macos" ->
                    CfgSourcePartition.TargetSourceSet(
                        "src/apple/macos/macosMain",
                        "src/apple/macos/macosTest",
                        CfgTargetProfile(targetOs = "macos", targetFamilies = setOf("unix")),
                    )
                "ios" ->
                    CfgSourcePartition.TargetSourceSet(
                        "src/apple/ios/iosMain",
                        "src/apple/ios/iosTest",
                        CfgTargetProfile(targetOs = "ios", targetFamilies = setOf("unix")),
                    )
                "tvos" ->
                    CfgSourcePartition.TargetSourceSet(
                        "src/apple/tvos/tvosMain",
                        "src/apple/tvos/tvosTest",
                        CfgTargetProfile(targetOs = "tvos", targetFamilies = setOf("unix")),
                    )
                "watchos" ->
                    CfgSourcePartition.TargetSourceSet(
                        "src/apple/watchos/watchosMain",
                        "src/apple/watchos/watchosTest",
                        CfgTargetProfile(targetOs = "watchos", targetFamilies = setOf("unix")),
                    )
                "linux" ->
                    CfgSourcePartition.TargetSourceSet(
                        "src/native/linux/linuxMain",
                        "src/native/linux/linuxTest",
                        CfgTargetProfile(targetOs = "linux", targetFamilies = setOf("unix")),
                    )
                "android" ->
                    CfgSourcePartition.TargetSourceSet(
                        "src/android/native/androidNativeMain",
                        "src/android/native/androidNativeTest",
                        CfgTargetProfile(targetOs = "android", targetFamilies = setOf("unix")),
                    )
                "windows" ->
                    CfgSourcePartition.TargetSourceSet(
                        "src/native/mingw/mingwMain",
                        "src/native/mingw/mingwTest",
                        CfgTargetProfile(targetOs = "windows", targetFamilies = setOf("windows")),
                    )
                else -> CfgSourcePartition.Core
            }
        "target_vendor" ->
            if (value == "apple") {
                CfgSourcePartition.TargetSourceSet(
                    "src/apple/appleMain",
                    "src/apple/appleTest",
                    CfgTargetProfile(targetVendor = "apple", targetFamilies = setOf("unix")),
                )
            } else {
                CfgSourcePartition.Core
            }
        "target_family" ->
            when (value) {
                "unix" ->
                    CfgSourcePartition.TargetSourceSet(
                        "src/native/posix/posixMain",
                        "src/native/posix/posixTest",
                        CfgTargetProfile(targetFamilies = setOf("unix")),
                    )
                "windows" ->
                    CfgSourcePartition.TargetSourceSet(
                        "src/native/mingw/mingwMain",
                        "src/native/mingw/mingwTest",
                        CfgTargetProfile(targetOs = "windows", targetFamilies = setOf("windows")),
                    )
                "wasm" -> wasmTargetPartition()
                else -> CfgSourcePartition.Core
            }
        "target_arch" ->
            when (value) {
                "x86_64" -> x8664TargetPartition()
                "aarch64" -> aarch64TargetPartition()
                "wasm32" -> wasmTargetPartition()
                else -> CfgSourcePartition.Core
            }
        "target_feature" -> if (value == "simd128") wasmTargetPartition() else CfgSourcePartition.Core
        else -> CfgSourcePartition.Core
    }

private fun classifyAnyTargetNode(node: CfgNode.Any): CfgSourcePartition {
    val osValues =
        node.children.mapNotNull { (it as? CfgNode.KeyValue)?.takeIf { kv -> kv.key == "target_os" }?.value }.toSet()
    if (osValues.size == node.children.size && osValues.isNotEmpty() && osValues.all { it in APPLE_OS_NAMES }) {
        return CfgSourcePartition.TargetSourceSet(
            "src/apple/appleMain",
            "src/apple/appleTest",
            CfgTargetProfile(targetVendor = "apple", targetFamilies = setOf("unix")),
        )
    }
    if (node.mentionsArch("x86_64")) return x8664TargetPartition()
    if (node.mentionsArch("aarch64")) return aarch64TargetPartition()
    if (node.mentionsArch("wasm32") || node.children.any(::isNotWasmPredicate)) return wasmTargetPartition()
    return CfgSourcePartition.Core
}

private fun CfgNode.mentionsArch(archName: String): Boolean =
    when (this) {
        is CfgNode.KeyValue -> key == "target_arch" && value == archName
        is CfgNode.Any -> children.any { it.mentionsArch(archName) }
        is CfgNode.All -> children.any { it.mentionsArch(archName) }
        is CfgNode.Not, is CfgNode.BareFlag -> false
    }

private fun isNotWasmPredicate(node: CfgNode): Boolean {
    val inner = (node as? CfgNode.Not)?.inner ?: return false
    return when (inner) {
        is CfgNode.BareFlag -> inner.name == "wasm"
        is CfgNode.KeyValue ->
            (inner.key == "target_arch" && inner.value == "wasm32") ||
                (inner.key == "target_family" && inner.value == "wasm")
        is CfgNode.All -> inner.children.any { it is CfgNode.KeyValue && it.key == "target_arch" && it.value == "wasm32" }
        is CfgNode.Any, is CfgNode.Not -> false
    }
}

private fun x8664TargetPartition() =
    CfgSourcePartition.TargetSourceSet(
        mainRoot = "src/targets/x86_64/x86_64Main",
        testRoot = "src/targets/x86_64/x86_64Test",
        cfgHints = CfgTargetProfile(targetArch = "x86_64"),
    )

private fun aarch64TargetPartition() =
    CfgSourcePartition.TargetSourceSet(
        mainRoot = "src/targets/aarch64/aarch64Main",
        testRoot = "src/targets/aarch64/aarch64Test",
        cfgHints = CfgTargetProfile(targetArch = "aarch64"),
    )

private fun wasmTargetPartition() =
    CfgSourcePartition.TargetSourceSet(
        mainRoot = "src/targets/wasm32/wasm32Main",
        testRoot = "src/targets/wasm32/wasm32Test",
        cfgHints = CfgTargetProfile(pointerWidth = 32, targetArch = "wasm32", targetFamilies = setOf("wasm")),
    )

private fun applyPartitionDirOverrides(
    partition: CfgSourcePartition,
    overrides: Map<String, Pair<String, String>>,
): CfgSourcePartition {
    if (overrides.isEmpty()) return partition
    return when (partition) {
        is CfgSourcePartition.Feature -> {
            val specific = overrides["feature.${partition.name}"]
            val fallbackTmpl = if (specific == null) overrides["feature.default"] else null
            val chosen = specific ?: fallbackTmpl ?: return partition
            val camel = partitionSlugToCamelCase(partition.name)
            val resolvedMain =
                chosen.first.replace("{name}", partition.name).replace("{camel}", camel)
            val resolvedTest =
                chosen.second.replace("{name}", partition.name).replace("{camel}", camel)
            partition.copy(overrideMainRoot = resolvedMain, overrideTestRoot = resolvedTest)
        }
        is CfgSourcePartition.FeatureFallback -> {
            val slug = "without-${partition.fallbackName}"
            val specific = overrides["feature.$slug"]
            val fallbackTmpl = if (specific == null) overrides["feature.default"] else null
            val chosen = specific ?: fallbackTmpl ?: return partition
            val camel = partitionSlugToCamelCase(slug)
            partition.copy(
                overrideMainRoot = chosen.first.replace("{name}", slug).replace("{camel}", camel),
                overrideTestRoot = chosen.second.replace("{name}", slug).replace("{camel}", camel),
            )
        }
        is CfgSourcePartition.TargetSourceSet -> {
            val archName = partition.cfgHints.targetArch?.lowercase() ?: return partition
            val chosen = overrides["target.$archName"] ?: return partition
            partition.copy(
                mainRoot = chosen.first.replace("{name}", archName).replace("{camel}", archName),
                testRoot = chosen.second.replace("{name}", archName).replace("{camel}", archName),
            )
        }
        is CfgSourcePartition.Core,
        is CfgSourcePartition.UnsupportedTarget,
        -> partition
    }
}

private fun partitionSlugToCamelCase(slug: String): String =
    slug
        .split('-')
        .filter { it.isNotEmpty() }
        .mapIndexed { idx, part ->
            if (idx == 0) part else part.replaceFirstChar { it.uppercase() }
        }.joinToString("")
        .ifEmpty { slug }

private fun sanitizePartitionSlug(raw: String): String =
    raw.trim().lowercase().replace('_', '-')

private val RETIRED_32_BIT_ARCHS = setOf("x86", "i586", "i686", "arm", "armv7", "wasm32_32")
private val APPLE_OS_NAMES = setOf("macos", "ios", "tvos", "watchos", "visionos")
