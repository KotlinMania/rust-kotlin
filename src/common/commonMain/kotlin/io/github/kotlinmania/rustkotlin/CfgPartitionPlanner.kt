package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Meta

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
        val target: TargetSourceSet? = null,
        val cfgHints: CfgTargetProfile = target?.cfgHints ?: CfgTargetProfile(),
        val overrideMainRoot: String? = null,
        val overrideTestRoot: String? = null,
        val disabledFeatures: Set<String> = emptySet(),
    ) : CfgSourcePartition() {
        private val leafCamel: String
            get() = partitionSlugToCamelCase(name)

        override val mainRoot: String =
            overrideMainRoot ?: "src/features/$name/${target?.mainRoot?.substringAfterLast('/') ?: "${leafCamel}Main"}"

        override val testRoot: String =
            overrideTestRoot ?: "src/features/$name/${target?.testRoot?.substringAfterLast('/') ?: "${leafCamel}Test"}"
    }

    data class FeatureFallback(
        val fallbackName: String,
        val disabledFeatures: Set<String>,
        val target: TargetSourceSet? = null,
        val cfgHints: CfgTargetProfile = target?.cfgHints ?: CfgTargetProfile(),
        val overrideMainRoot: String? = null,
        val overrideTestRoot: String? = null,
    ) : CfgSourcePartition() {
        private val leafCamel: String
            get() = partitionSlugToCamelCase("without-$fallbackName")

        override val mainRoot: String =
            overrideMainRoot ?: "src/features/without-$fallbackName/${target?.mainRoot?.substringAfterLast('/') ?: "${leafCamel}Main"}"

        override val testRoot: String =
            overrideTestRoot ?: "src/features/without-$fallbackName/${target?.testRoot?.substringAfterLast('/') ?: "${leafCamel}Test"}"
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
    val partitionsByPrefix: Map<String, List<CfgSourcePartition>> = emptyMap(),
    val allPartitionedFeatures: Set<String> = emptySet(),
    val sharedModulePathsBySource: Map<String, List<String>> = emptyMap(),
) {
    fun modulePathsForSource(relPath: String): List<String> = sharedModulePathsBySource[relPath] ?: listOf(relPath)

    fun moduleSourcesForProfile(profile: CfgTargetProfile): Map<String, String> =
        buildMap {
            for ((source, modules) in sharedModulePathsBySource) {
                for (module in modules) {
                    if (partitionsForRelPath(module).any { it.isSelectedBy(profile) }) put(module, source)
                }
            }
        }

    fun partitionsForRelPath(relPath: String): List<CfgSourcePartition> {
        if (partitionsByPrefix.isEmpty()) return corePartitions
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
        return partitionsByPrefix[""] ?: corePartitions
    }

    fun refinePosixBackend(relPath: String, targets: List<CfgModuleTarget>): CrateCfgPartitionPlan {
        val partitions =
            partitionsForRelPath(relPath).flatMap { partition ->
                if (partition is CfgSourcePartition.TargetSourceSet && partition.mainRoot == "src/native/posix/posixMain") {
                    targets.filter { it.profile.targetFamilies?.contains("unix") == true }.map { target ->
                        CfgSourcePartition.TargetSourceSet(
                            target.sourceRoot,
                            target.sourceRoot.removeSuffix("Main") + "Test",
                            target.profile,
                        )
                    }
                } else {
                    listOf(partition)
                }
            }
        return copy(partitionsByPrefix = partitionsByPrefix + (modulePrefixForRelFile(relPath) to partitions))
    }

    fun applyExplicitEnabledFeatures(explicitFeatures: Set<String>): CrateCfgPartitionPlan {
        if (explicitFeatures.isEmpty() || partitionsByPrefix.isEmpty()) return this
        val updated =
            partitionsByPrefix.mapValues { (_, partitions) ->
                partitions.map { part ->
                    when (part) {
                        is CfgSourcePartition.Feature ->
                            when {
                                part.disabledFeatures.any { it in explicitFeatures } -> CfgSourcePartition.UnsupportedTarget
                                explicitFeatures.containsAll(part.requiredFeatures) ->
                                    part.target?.copy(cfgHints = part.cfgHints) ?: CfgSourcePartition.Core
                                else -> part
                            }
                        is CfgSourcePartition.FeatureFallback ->
                            if (part.fallbackName in explicitFeatures || part.disabledFeatures.any { it in explicitFeatures }) {
                                CfgSourcePartition.UnsupportedTarget
                            } else {
                                part
                            }
                        is CfgSourcePartition.Core,
                        is CfgSourcePartition.TargetSourceSet,
                        is CfgSourcePartition.UnsupportedTarget,
                        -> part
                    }
                }
            }
        return CrateCfgPartitionPlan(
            partitionsByPrefix = updated,
            allPartitionedFeatures = allPartitionedFeatures - explicitFeatures,
        )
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
                (allPartitionedFeatures - partition.requiredFeatures + partition.disabledFeatures).map { "feature=$it" }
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
 * The profile for reading a Cargo test crate whose root [partition] fixes some features while every other
 * feature is still undecided: the partition's features are selected by cfg flags and
 * [CfgTargetProfile.enabledFeatures] keeps its open-world value, so a test gated on a further feature is
 * planned into the source set for that combination.
 */
internal fun CfgTargetProfile.forPartitionWithOpenFeatures(partition: CfgSourcePartition): CfgTargetProfile {
    val closed = forPartition(partition, emptySet())
    if (enabledFeatures != null || partition !is CfgSourcePartition.Feature) return closed
    return closed.copy(
        enabledFeatures = null,
        enabledCfgFlags = closed.enabledCfgFlags + partition.requiredFeatures.map { "feature=$it" },
    )
}

/**
 * Scans [sourcesByRelPath] to build a deterministic module-tree [CrateCfgPartitionPlan] mapping
 * feature- and target-gated modules to structured KMP source roots.
 */
internal fun collectModuleCfgPartitions(
    sourcesByRelPath: Map<String, String>,
    partitionDirOverrides: Map<String, Pair<String, String>> = emptyMap(),
    cfgProfile: CfgTargetProfile = CfgTargetProfile(),
): CrateCfgPartitionPlan {
    if (sourcesByRelPath.isEmpty()) return CrateCfgPartitionPlan()
    val declNodesByTarget = linkedMapOf<String, MutableList<CfgModDeclRecord>>()
    val fileInnerPredsByPrefix = linkedMapOf<String, List<CfgNode>>()
    val parentPrefixByChildPrefix = linkedMapOf<String, String>()
    val declarations = mutableListOf<CfgModuleSourceDeclaration>()
    val inlineModFeatures = linkedSetOf<String>()
    val sourcePathsByPrefix = linkedMapOf<String, String>()
    val sourcePaths = hashSetOf<String>()

    for ((relFileRaw, sourceText) in sourcesByRelPath) {
        val relFile = relFileRaw.replace('\\', '/').trimStart('/')
        val ownPrefix = modulePrefixForRelFile(relFile)
        sourcePaths += relFile
        sourcePathsByPrefix.getOrPut(ownPrefix) { relFile }
        val tokens = lexScannerTokens(sourceText)
        if (tokens.isEmpty()) continue
        val innerPreds = extractInnerCfgPredicates(tokens)
        if (innerPreds.isNotEmpty()) {
            fileInnerPredsByPrefix[ownPrefix] = innerPreds
        }
        if ("mod" !in sourceText && "cfg_if" !in sourceText && "cfg_select" !in sourceText) continue
        val relDir = relFile.substringBeforeLast('/', missingDelimiterValue = "")
        val childBaseDir = childModuleBaseDir(relFile, relDir)
        val cargoHarnessRoot =
            relFile
                .substringBefore('/', missingDelimiterValue = "")
                .takeIf { it in cargoHarnessRoots }
        ModulePartitionDeclScanner(tokens, cargoHarnessRoot).scan(
            parentPrefix = ownPrefix,
            relDir = relDir,
            childBaseDir = childBaseDir,
            logicalChildBaseDir = childBaseDir,
            inheritedPreds = emptyList(),
            declarationsOut = declarations,
            inlineFeaturesOut = inlineModFeatures,
        )
    }

    val declarationsBySource = declarations.groupBy { it.explicitSourcePath ?: sourcePathsByPrefix[it.physicalPrefix] }
    val sharedModulePaths = linkedMapOf<String, List<String>>()
    for ((sourcePath, sourceDeclarations) in declarationsBySource) {
        val logicalPrefixes = sourceDeclarations.map { it.logicalPrefix }.distinct()
        val sharedSource =
            sourcePath?.takeIf {
                it in sourcePaths && logicalPrefixes.size > 1 && sourceDeclarations.any { declaration -> declaration.explicitSourcePath != null }
            }
        if (sharedSource != null) {
            val suffix = if (sharedSource.endsWith("/mod.rs", ignoreCase = true)) "/mod.rs" else ".rs"
            sharedModulePaths[sharedSource] = logicalPrefixes.map { "$it$suffix" }
            val innerPredicates = fileInnerPredsByPrefix[modulePrefixForRelFile(sharedSource)].orEmpty()
            for (logicalPrefix in logicalPrefixes) {
                if (innerPredicates.isNotEmpty()) fileInnerPredsByPrefix[logicalPrefix] = innerPredicates
            }
        }
        for (declaration in sourceDeclarations) {
            val target = if (sharedSource != null) declaration.logicalPrefix else declaration.physicalPrefix
            declNodesByTarget.getOrPut(target) { mutableListOf() } += declaration.cfg
            if (declaration.parentPrefix.isNotEmpty()) {
                parentPrefixByChildPrefix.getOrPut(target) { declaration.parentPrefix }
            }
        }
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

    val allPartitionedFeatures = linkedSetOf<String>().apply { addAll(inlineModFeatures) }
    val resolvedPartitions = linkedMapOf<String, List<CfgSourcePartition>>()
    val visiting = hashSetOf<String>()

    fun resolvePrefix(prefix: String): List<CfgSourcePartition> {
        resolvedPartitions[prefix]?.let { return it }
        if (!visiting.add(prefix)) return corePartitions
        try {
            val parentPrefix =
                parentPrefixByChildPrefix[prefix]
                    ?: prefix.substringBeforeLast('/', missingDelimiterValue = "").takeIf { it.isNotEmpty() }
            val parentPartitions = parentPrefix?.let(::resolvePrefix) ?: corePartitions
            val ownInnerPreds =
                fileInnerPredsByPrefix[prefix]
                    .orEmpty()
                    .map { it.restrictToSelectedFeatures(cfgProfile) }
            val declRecords =
                declNodesByTarget[prefix]
                    .orEmpty()
                    .map { rec ->
                        CfgModDeclRecord(
                            predicates = rec.predicates.map { it.restrictToSelectedFeatures(cfgProfile) },
                            precedingArms = rec.precedingArms.map { it.restrictToSelectedFeatures(cfgProfile) },
                        )
                    }

            val ownPartitions =
                classifyModulePredicates(
                    declRecords = declRecords,
                    ownInnerPreds = ownInnerPreds,
                    allPartitionedFeaturesOut = allPartitionedFeatures,
                )
            val combined =
                parentPartitions
                    .filter { it.admitsModule(declRecords, ownInnerPreds) }
                    .flatMap { parent ->
                        ownPartitions.map { own -> mergeParentAndChildPartition(parent, own, allPartitionedFeatures) }
                    }.supportedPartitions()
            resolvedPartitions[prefix] = combined
            return combined
        } finally {
            visiting.remove(prefix)
        }
    }

    for (prefix in allKnownPrefixes.sortedBy { it.count { ch -> ch == '/' } }) {
        resolvePrefix(prefix)
            .filterIsInstance<CfgSourcePartition.Feature>()
            .forEach { allPartitionedFeatures += it.requiredFeatures }
    }

    val nonCore =
        resolvedPartitions
            .filterValues { it != corePartitions }
            .mapValues { (_, partitions) -> partitions.map { applyPartitionDirOverrides(it, partitionDirOverrides) } }
    return CrateCfgPartitionPlan(
        partitionsByPrefix = nonCore,
        allPartitionedFeatures = allPartitionedFeatures,
        sharedModulePathsBySource = sharedModulePaths,
    )
}

private val corePartitions = listOf(CfgSourcePartition.Core)
private val unsupportedPartitions = listOf(CfgSourcePartition.UnsupportedTarget)

internal fun inlineTestCfgPartitions(
    attributes: List<Attribute>,
    bodyAttributes: List<Attribute>,
    sourcePartition: CfgSourcePartition,
    profile: CfgTargetProfile,
    partitionDirOverrides: Map<String, Pair<String, String>>,
): List<CfgSourcePartition> =
    planTestCfgPartitions(
        attributes.mapNotNull(::inlineTestCfgPredicate),
        bodyAttributes.mapNotNull(::inlineTestCfgPredicate),
        sourcePartition,
        profile,
        partitionDirOverrides,
        cargoHarness = false,
    )

/** The source sets of the Cargo feature that [attributes], those of an item and of what it is in, ask for, as those of a `mod` do. */
internal fun featurePartitionOf(
    attributes: List<Attribute>,
    directories: Map<String, Pair<String, String>>,
): CfgSourcePartition.Feature? {
    val partition = classifySinglePredicateChain(attributes.mapNotNull(::inlineTestCfgPredicate), linkedSetOf()).singleOrNull()
    return partition?.let { applyPartitionDirOverrides(it, directories) } as? CfgSourcePartition.Feature
}

internal fun cargoHarnessTestCfgPartitions(
    attributes: List<Attribute>,
    bodyAttributes: List<Attribute>,
    sourcePartition: CfgSourcePartition,
    profile: CfgTargetProfile,
    partitionDirOverrides: Map<String, Pair<String, String>>,
): List<CfgSourcePartition> {
    val predicates = attributes.mapNotNull(::inlineTestCfgPredicate).map { it.restrictToSelectedFeatures(profile) }
    val bodyPredicates = bodyAttributes.mapNotNull(::inlineTestCfgPredicate)
    return expandCargoHarnessCfgConditions(predicates)
        .flatMap { guards ->
            planTestCfgPartitions(guards, bodyPredicates, sourcePartition, profile, partitionDirOverrides, cargoHarness = true)
        }.distinct()
}

private fun planTestCfgPartitions(
    predicates: List<CfgNode>,
    bodyPredicates: List<CfgNode>,
    sourcePartition: CfgSourcePartition,
    profile: CfgTargetProfile,
    partitionDirOverrides: Map<String, Pair<String, String>>,
    cargoHarness: Boolean,
): List<CfgSourcePartition> {
    val features = linkedSetOf<String>()
    val classified = classifySinglePredicateChain(predicates, features)
    val declared =
        CrateCfgPartitionPlan(mapOf("" to classified), features)
            .applyExplicitEnabledFeatures(profile.enabledFeatures.orEmpty())
            .partitionsForRelPath("")
    val candidates = if (cargoHarness) declared.flatMap { narrowCargoHarnessHostPartition(it, sourcePartition) } else declared
    return candidates
        .flatMap { candidate ->
            val merged = mergeParentAndChildPartition(sourcePartition, candidate, features)
            val overridden = applyPartitionDirOverrides(merged, partitionDirOverrides)
            val target = overridden.targetSourceSet()
            if (overridden == CfgSourcePartition.Core && bodyPredicates.any { it.mentionsWindows() && it.matchesTarget(profile) == null }) {
                windowsConditionalInlineTestTargets().flatMap { runner -> refineInlineTestTarget(runner, bodyPredicates) }
            } else if (target == null || overridden != merged) {
                listOf(overridden)
            } else {
                refineInlineTestTarget(target, bodyPredicates).map { refined ->
                    when (merged) {
                        is CfgSourcePartition.Feature -> merged.copy(target = refined, cfgHints = refined.cfgHints)
                        is CfgSourcePartition.FeatureFallback -> merged.copy(target = refined, cfgHints = refined.cfgHints)
                        else -> refined
                    }
                }
            }
        }.filter { partition ->
            partition !is CfgSourcePartition.UnsupportedTarget &&
                partition.targetSourceSet()?.cfgHints?.excludes(profile) != true &&
                predicates.none { it.matchesTarget(profile.forPartition(partition, emptySet())) == false }
        }.distinct()
}

/** A non-Wasm Rust test cannot be shared with the template's Web tests through hostSystemTest. */
private fun narrowCargoHarnessHostPartition(partition: CfgSourcePartition, parent: CfgSourcePartition): List<CfgSourcePartition> {
    if (partition.targetSourceSet()?.testRoot != "src/common/hostSystemTest") return listOf(partition)
    val portable = CfgTargetProfile(targetFamilies = setOf("jvm"))
    val hostTestTargets =
        listOf(
            CfgSourcePartition.TargetSourceSet("src/native/nativeMain", "src/native/nativeTest", CfgTargetProfile()),
            CfgSourcePartition.TargetSourceSet("src/jvm/jvmMain", "src/jvm/jvmTest", portable),
            CfgSourcePartition.TargetSourceSet("src/android/jvm/androidMain", "src/android/jvm/androidHostTest", portable),
            CfgSourcePartition.TargetSourceSet("src/android/jvm/androidMain", "src/android/jvm/androidDeviceTest", portable),
        )
    val parentTarget = parent.targetSourceSet()
    val parentRoot = parentTarget?.testRoot.orEmpty()
    val targets =
        when {
            parentRoot.startsWith("src/jvm/") || parentRoot.startsWith("src/android/jvm/") -> listOf(requireNotNull(parentTarget))
            parentRoot.startsWith("src/native/") || parentRoot.startsWith("src/apple/") ||
                parentRoot.startsWith("src/android/native/") -> listOf(hostTestTargets.first())
            else -> hostTestTargets
        }
    return targets.map { target ->
        when (partition) {
            is CfgSourcePartition.Feature -> partition.copy(target = target, cfgHints = target.cfgHints)
            is CfgSourcePartition.FeatureFallback -> partition.copy(target = target, cfgHints = target.cfgHints)
            else -> target
        }
    }
}

/** Keep the alternatives of a negated mixed target/feature conjunction disjoint. */
private fun expandCargoHarnessCfgConditions(predicates: List<CfgNode>): List<List<CfgNode>> {
    var alternatives = listOf(emptyList<CfgNode>())
    for (predicate in predicates) {
        if (predicate is CfgNode.All) {
            val children = expandCargoHarnessCfgConditions(predicate.children)
            alternatives = alternatives.flatMap { prefix -> children.map { prefix + it } }
            continue
        }
        val conjunction = (predicate as? CfgNode.Not)?.inner as? CfgNode.All
        val mixed =
            conjunction != null && conjunction.mentionsKey("feature") &&
                listOf("target_arch", "target_family", "target_os", "target_env", "target_vendor").any(conjunction::mentionsKey)
        if (mixed) {
            val branches = requireNotNull(conjunction).children
            alternatives =
                alternatives.flatMap { prefix ->
                    branches.indices.map { index -> prefix + branches.take(index) + branches[index].negated() }
                }
        } else {
            alternatives = alternatives.map { it + predicate }
        }
    }
    return alternatives
}

private fun CfgNode.restrictToSelectedFeatures(profile: CfgTargetProfile): CfgNode =
    when (this) {
        is CfgNode.KeyValue ->
            if (key != "feature") {
                this
            } else {
                val flags = setOf("feature=$value", "feature=\"$value\"")
                when {
                    flags.any { it in profile.disabledCfgFlags } -> cfgFalse
                    flags.any { it in profile.enabledCfgFlags } || profile.enabledFeatures?.contains(value) == true -> cfgTrue
                    profile.enabledFeatures != null -> cfgFalse
                    else -> this
                }
            }
        is CfgNode.All -> {
            val restricted = children.map { it.restrictToSelectedFeatures(profile) }
            if (cfgFalse in restricted) cfgFalse else CfgNode.All(restricted.filterNot { it == cfgTrue })
        }
        is CfgNode.Any -> {
            val branchFeatures = children.mapNotNull(::singlePositiveFeature)
            val disjunctionFlags =
                if (children.isNotEmpty() && branchFeatures.size == children.size) {
                    cfgFeatureDisjunctionName(branchFeatures).let { name -> setOf("feature=$name", "feature=\"$name\"") }
                } else {
                    emptySet()
                }
            val disjunctionSelected =
                disjunctionFlags.any { it in profile.enabledCfgFlags } ||
                    (
                        disjunctionFlags.isNotEmpty() &&
                            profile.enabledFeatures?.contains(cfgFeatureDisjunctionName(branchFeatures)) == true
                    )
            when {
                disjunctionFlags.any { it in profile.disabledCfgFlags } -> cfgFalse
                disjunctionSelected -> cfgTrue
                else -> {
                    val restricted = children.map { it.restrictToSelectedFeatures(profile) }
                    if (cfgTrue in restricted) cfgTrue else CfgNode.Any(restricted.filterNot { it == cfgFalse })
                }
            }
        }
        is CfgNode.Not -> inner.restrictToSelectedFeatures(profile).negated()
        is CfgNode.BareFlag ->
            when {
                name in profile.disabledCfgFlags -> cfgFalse
                name in profile.enabledCfgFlags -> cfgTrue
                else -> this
            }
    }

/**
 * The one feature a source set requires for `any(feature = "a", feature = "b")`. The planner names the source
 * set with it and the cfg evaluators accept it as selecting that predicate.
 */
internal fun cfgFeatureDisjunctionName(features: List<String>): String = features.joinToString("-or-")

/** Detect a vendor selection in the backend's Rust items, including nested impl items. */
internal fun hasAppleVendorCfg(source: String): Boolean {
    if ("target_vendor" !in source) return false
    fun scan(tokens: List<TokenTree>): Boolean {
        val cursor = RustTokenCursor(tokens)
        return tokens.indices.any { index ->
            val group = cursor.groupAt(index) ?: return@any false
            val nestedTokens = group.stream().toList()
            when (group.delimiter()) {
                Delimiter.Bracket -> {
                    val guard = parseCfgAttrNode(nestedTokens) ?: return@any false
                    guard.matchesTarget(CfgTargetProfile(targetVendor = "apple")) !=
                        guard.matchesTarget(CfgTargetProfile(targetVendor = "unknown"))
                }
                Delimiter.Brace -> scan(nestedTokens)
                else -> false
            }
        }
    }
    return scan(lexScannerTokens(source))
}

private fun inlineTestCfgPredicate(attribute: Attribute): CfgNode? {
    val meta = attribute.meta as? Meta.List ?: return null
    return if (meta.path.isIdent("cfg")) parseCfgExprTokens(meta.tokens.clone().toList()) else null
}

private fun CfgNode.mentionsWindows(): Boolean =
    when (this) {
        is CfgNode.BareFlag -> name == "windows"
        is CfgNode.KeyValue -> key in setOf("target_os", "target_family") && value == "windows"
        is CfgNode.All -> children.any(CfgNode::mentionsWindows)
        is CfgNode.Any -> children.any(CfgNode::mentionsWindows)
        is CfgNode.Not -> inner.mentionsWindows()
    }

/** Disjoint descendants of the template's commonTest, with Windows native in its own suite. */
private fun windowsConditionalInlineTestTargets(): List<CfgSourcePartition.TargetSourceSet> {
    val windows = requireNotNull(classifyKeyValueTarget("target_os", "windows").targetSourceSet())
    val posix = requireNotNull(classifyKeyValueTarget("target_family", "unix").targetSourceSet())
    val wasi = requireNotNull(classifyKeyValueTarget("target_os", "wasi").targetSourceSet())
    val portable = CfgTargetProfile(targetFamilies = emptySet())
    return listOf(
        windows.forMingwX64InlineTests(),
        posix,
        CfgSourcePartition.TargetSourceSet("src/jvm/jvmMain", "src/jvm/jvmTest", portable),
        CfgSourcePartition.TargetSourceSet("src/android/jvm/androidMain", "src/android/jvm/androidHostTest", portable),
        CfgSourcePartition.TargetSourceSet("src/android/jvm/androidMain", "src/android/jvm/androidDeviceTest", portable),
        CfgSourcePartition.TargetSourceSet("src/js/jsMain", "src/js/jsTest", portable),
        CfgSourcePartition.TargetSourceSet(
            "src/js/wasm/wasmJsMain",
            "src/js/wasm/wasmJsTest",
            CfgTargetProfile(pointerWidth = 32, targetArch = "wasm32", targetOs = "unknown", targetFamilies = setOf("wasm")),
        ),
        wasi,
    )
}

private fun CfgSourcePartition.TargetSourceSet.forMingwX64InlineTests(): CfgSourcePartition.TargetSourceSet =
    copy(
        mainRoot = "src/native/mingw/mingwX64Main",
        testRoot = "src/native/mingw/mingwX64Test",
        cfgHints = cfgHints.copy(targetArch = "x86_64"),
    )

private fun refineInlineTestTarget(
    target: CfgSourcePartition.TargetSourceSet,
    body: List<CfgNode>,
): List<CfgSourcePartition.TargetSourceSet> {
    val profile = target.cfgHints
    val unresolved = body.filter { it.matchesTarget(profile) == null }
    val isNativeArchGroup = target.testRoot.startsWith("src/targets/") && profile.targetArch in setOf("x86_64", "aarch64")
    val needsOs = profile.targetOs == null && unresolved.any { it.mentionsKey("target_os") }
    val needsArch = profile.targetArch == null && unresolved.any { it.mentionsKey("target_arch") }
    if (!isNativeArchGroup && !needsOs && !needsArch) return listOf(target)
    if (profile.targetFamilies?.none { it in setOf("unix", "windows") } == true) return listOf(target)

    val supportedOses = listOf("linux", "android", "windows", "macos", "ios", "tvos", "watchos")
    val candidateOses = profile.targetOs?.let(::listOf) ?: supportedOses
    val concrete =
        candidateOses.flatMap { os ->
            if (profile.targetVendor == "apple" && os !in APPLE_OS_NAMES) return@flatMap emptyList()
            val osTarget = classifyKeyValueTarget("target_os", os) as? CfgSourcePartition.TargetSourceSet ?: return@flatMap emptyList()
            val osArches =
                when {
                    os in APPLE_OS_NAMES -> listOf("aarch64")
                    os == "windows" -> listOf("x86_64")
                    profile.targetArch != null -> listOf(profile.targetArch)
                    needsArch -> listOf("x86_64", "aarch64")
                    else -> listOf(null)
                }
            osArches.mapNotNull { arch ->
                val leaf = osTarget.copy(cfgHints = osTarget.cfgHints.copy(targetArch = arch))
                val merged = intersectTargetSourceSets(target, leaf) ?: return@mapNotNull null
                if (os == "windows") {
                    merged.forMingwX64InlineTests()
                } else {
                    merged
                }
            }
        }
    return concrete.distinct()
}

private fun List<CfgSourcePartition>.supportedPartitions(): List<CfgSourcePartition> =
    filterNot { it is CfgSourcePartition.UnsupportedTarget }.distinct().ifEmpty { unsupportedPartitions }

private data class CfgModDeclRecord(
    val predicates: List<CfgNode>,
    val precedingArms: List<CfgNode> = emptyList(),
)

private data class CfgModuleSourceDeclaration(
    val physicalPrefix: String,
    val explicitSourcePath: String?,
    val logicalPrefix: String,
    val parentPrefix: String,
    val cfg: CfgModDeclRecord,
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
    private val cargoHarnessRoot: String?,
) : RustItemStreamScanner(trees) {
    fun scan(
        parentPrefix: String,
        relDir: String,
        childBaseDir: String,
        logicalChildBaseDir: String,
        inheritedPreds: List<CfgNode>,
        declarationsOut: MutableList<CfgModuleSourceDeclaration>,
        precedingArms: List<CfgNode> = emptyList(),
        inlineFeaturesOut: MutableSet<String>? = null,
    ) {
        walkItemStream { idx, attrs ->
            if (hasCfgTestAttributeGroups(attrs, inheritedPreds)) {
                return@walkItemStream skipAfterItemHeader(idx)
            }
            val modDecl = matchModDeclAt(idx)
            if (modDecl != null) {
                val rawMod = modDecl.second
                val ownPreds = attrs.mapNotNull(::parseCfgAttrNode)
                for ((pathOverride, pathPreds) in modulePathAlternatives(attrs)) {
                    val combinedPreds = inheritedPreds + ownPreds + pathPreds
                    if (combinedPreds.any(CfgNode::isDocOnly)) continue
                    val explicitSource =
                        pathOverride?.let {
                            normalizeLexicalPath(listOf(relDir, it).filter(String::isNotEmpty).joinToString("/"))
                        }
                    val targetPrefix =
                        explicitSource?.let(::modulePrefixForRelFile)
                            ?: listOf(childBaseDir, rawMod).filter(String::isNotEmpty).joinToString("/")
                    // An integration crate can compile a private copy of a library file via
                    // #[path]. Its edge must not change where the library's own module compiles.
                    if (cargoHarnessRoot != null && !targetPrefix.startsWith("$cargoHarnessRoot/")) continue
                    declarationsOut +=
                        CfgModuleSourceDeclaration(
                            physicalPrefix = targetPrefix,
                            explicitSourcePath = explicitSource,
                            logicalPrefix = listOf(logicalChildBaseDir, rawMod).filter(String::isNotEmpty).joinToString("/"),
                            parentPrefix = parentPrefix,
                            cfg = CfgModDeclRecord(combinedPreds, precedingArms),
                        )
                }
                return@walkItemStream modDecl.third
            }
            val modIndex = copyOptionalPubVisibility(idx)
            if (identAt(modIndex) == "mod") {
                val name = cleanIdentAt(modIndex + 1)
                val body = groupAt(modIndex + 2, Delimiter.Brace)
                if (name != null && body != null) {
                    val pathOverride = extractPathOverrideFromAttrGroups(attrs)
                    val moduleDir =
                        if (pathOverride == null) {
                            listOf(childBaseDir, name).filter(String::isNotEmpty).joinToString("/")
                        } else {
                            listOf(relDir, pathOverride).filter(String::isNotEmpty).joinToString("/")
                        }
                    val bodyTokens = body.stream().toList()
                    val predicates = inheritedPreds + attrs.mapNotNull(::parseCfgAttrNode) + extractInnerCfgPredicates(bodyTokens)
                    if (predicates.none(CfgNode::isDocOnly)) {
                        val logicalModPrefix = listOf(logicalChildBaseDir, name).filter(String::isNotEmpty).joinToString("/")
                        if (inlineFeaturesOut != null &&
                            name != "tests" &&
                            predicates.isNotEmpty() &&
                            predicates.none { it is CfgNode.BareFlag && it.name == "test" }
                        ) {
                            fun collectPositiveFeatures(node: CfgNode) {
                                when (node) {
                                    is CfgNode.KeyValue -> if (node.key == "feature") inlineFeaturesOut += node.value
                                    is CfgNode.All -> node.children.forEach(::collectPositiveFeatures)
                                    is CfgNode.Any -> node.children.forEach(::collectPositiveFeatures)
                                    else -> Unit
                                }
                            }
                            predicates.forEach(::collectPositiveFeatures)
                        }
                        ModulePartitionDeclScanner(bodyTokens, cargoHarnessRoot).scan(
                            parentPrefix = parentPrefix,
                            relDir = moduleDir,
                            childBaseDir = moduleDir,
                            logicalChildBaseDir = logicalModPrefix,
                            inheritedPreds = predicates,
                            declarationsOut = declarationsOut,
                            precedingArms = precedingArms,
                            inlineFeaturesOut = inlineFeaturesOut,
                        )
                    }
                    return@walkItemStream modIndex + 3
                }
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
                    if (ownOuterPreds.any { it.isDocOnly() }) return@walkItemStream idx + 3
                    scanCfgBranchArms(
                        arms = arms,
                        parentPrefix = parentPrefix,
                        relDir = relDir,
                        childBaseDir = childBaseDir,
                        logicalChildBaseDir = logicalChildBaseDir,
                        inheritedPreds = inheritedPreds + ownOuterPreds,
                        declarationsOut = declarationsOut,
                        precedingArms = precedingArms,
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
        logicalChildBaseDir: String,
        inheritedPreds: List<CfgNode>,
        declarationsOut: MutableList<CfgModuleSourceDeclaration>,
        precedingArms: List<CfgNode>,
    ) {
        val priorArmNodes = mutableListOf<CfgNode>()
        for (arm in arms) {
            val armNode = arm.predicateTokens?.let(::parseCfgExprTokens)
            if (armNode != null && armNode.isDocOnly()) continue
            ModulePartitionDeclScanner(arm.bodyTokens, cargoHarnessRoot).scan(
                parentPrefix = parentPrefix,
                relDir = relDir,
                childBaseDir = childBaseDir,
                logicalChildBaseDir = logicalChildBaseDir,
                inheritedPreds = inheritedPreds + listOfNotNull(armNode),
                declarationsOut = declarationsOut,
                precedingArms = precedingArms + priorArmNodes,
            )
            if (armNode != null) priorArmNodes += armNode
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

private data class ModulePathAlternative(
    val path: String?,
    val predicates: List<CfgNode>,
)

private fun modulePathAlternatives(attrs: List<List<TokenTree>>): List<ModulePathAlternative> {
    extractPathOverrideFromAttrGroups(attrs)?.let { return listOf(ModulePathAlternative(it, emptyList())) }
    val alternatives = attrs.flatMap { conditionalModulePaths(it, emptyList()) }
    if (alternatives.isEmpty()) return listOf(ModulePathAlternative(null, emptyList()))
    val selectedPaths =
        alternatives.map { alternative ->
            alternative.predicates.singleOrNull() ?: CfgNode.All(alternative.predicates)
        }
    return alternatives + ModulePathAlternative(null, listOf(CfgNode.Not(CfgNode.Any(selectedPaths))))
}

private fun conditionalModulePaths(tokens: List<TokenTree>, parents: List<CfgNode>): List<ModulePathAlternative> {
    pathOverrideFromAttr(tokens)?.let { return listOf(ModulePathAlternative(it, parents)) }
    val cursor = RustTokenCursor(tokens)
    if (cursor.size != 2 || cursor.identAt(0) != "cfg_attr") return emptyList()
    val group = cursor.groupAt(1, Delimiter.Parenthesis) ?: return emptyList()
    val clauses = RustTokenCursor(group.stream().toList()).splitByTopLevelPunct(',')
    val guard = clauses.firstOrNull()?.let(::parseCfgExprTokens) ?: return emptyList()
    return clauses.drop(1).flatMap { conditionalModulePaths(it, parents + guard) }
}

private fun extractPathOverrideFromAttrGroups(attrs: List<List<TokenTree>>): String? = attrs.firstNotNullOfOrNull(::pathOverrideFromAttr)

private fun pathOverrideFromAttr(tokens: List<TokenTree>): String? {
    val cursor = RustTokenCursor(tokens)
    if (cursor.size != 3 || cursor.identAt(0) != "path" || cursor.punctCharAt(1) != '=') return null
    return cursor
        .stringLiteralAt(2)
        ?.takeIf { it.isNotBlank() }
        ?.replace('\\', '/')
        ?.trimStart('/')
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
    val parentTarget = parent.targetSourceSet()
    val ownTarget = own.targetSourceSet()
    val target =
        if (parentTarget != null && ownTarget != null) {
            intersectTargetSourceSets(parentTarget, ownTarget) ?: return CfgSourcePartition.UnsupportedTarget
        } else {
            ownTarget ?: parentTarget
        }
    if (parent is CfgSourcePartition.FeatureFallback) {
        return when (own) {
            is CfgSourcePartition.Core -> parent
            is CfgSourcePartition.TargetSourceSet ->
                parent.copy(target = target, cfgHints = requireNotNull(target).cfgHints)
            is CfgSourcePartition.FeatureFallback ->
                own.copy(
                    disabledFeatures = parent.disabledFeatures + own.disabledFeatures,
                    target = target,
                    cfgHints = mergeCfgHints(parent.cfgHints, own.cfgHints),
                )
            is CfgSourcePartition.Feature ->
                if (own.requiredFeatures.any { it in parent.disabledFeatures }) {
                    CfgSourcePartition.UnsupportedTarget
                } else {
                    own.copy(
                        target = target,
                        cfgHints = mergeCfgHints(parent.cfgHints, own.cfgHints),
                        disabledFeatures = parent.disabledFeatures + own.disabledFeatures,
                    )
                }
            is CfgSourcePartition.UnsupportedTarget -> CfgSourcePartition.UnsupportedTarget
        }
    }
    if (parent !is CfgSourcePartition.Feature) {
        return when (own) {
            is CfgSourcePartition.Core -> parent
            is CfgSourcePartition.TargetSourceSet -> requireNotNull(target)
            is CfgSourcePartition.Feature ->
                own.copy(target = target, cfgHints = mergeCfgHints(parentTarget?.cfgHints ?: CfgTargetProfile(), own.cfgHints))
            is CfgSourcePartition.FeatureFallback ->
                own.copy(target = target, cfgHints = mergeCfgHints(parentTarget?.cfgHints ?: CfgTargetProfile(), own.cfgHints))
            is CfgSourcePartition.UnsupportedTarget -> CfgSourcePartition.UnsupportedTarget
        }
    }
    return when (own) {
        is CfgSourcePartition.Core -> parent
        is CfgSourcePartition.Feature -> {
            val mergedFeatures = parent.requiredFeatures + own.requiredFeatures
            val disabledFeatures = parent.disabledFeatures + own.disabledFeatures
            if (mergedFeatures.any { it in disabledFeatures }) return CfgSourcePartition.UnsupportedTarget
            allFeaturesOut += mergedFeatures
            own.copy(
                requiredFeatures = mergedFeatures,
                target = target,
                cfgHints = mergeCfgHints(parent.cfgHints, own.cfgHints),
                disabledFeatures = disabledFeatures,
            )
        }
        is CfgSourcePartition.FeatureFallback ->
            if (parent.requiredFeatures.any { it in own.disabledFeatures }) {
                CfgSourcePartition.UnsupportedTarget
            } else {
                parent.copy(
                    target = target,
                    cfgHints = mergeCfgHints(parent.cfgHints, own.cfgHints),
                    disabledFeatures = parent.disabledFeatures + own.disabledFeatures,
                )
            }
        is CfgSourcePartition.TargetSourceSet ->
            parent.copy(target = target, cfgHints = mergeCfgHints(parent.cfgHints, own.cfgHints))
        is CfgSourcePartition.UnsupportedTarget -> CfgSourcePartition.UnsupportedTarget
    }
}

private fun CfgSourcePartition.targetSourceSet(): CfgSourcePartition.TargetSourceSet? =
    when (this) {
        is CfgSourcePartition.TargetSourceSet -> this
        is CfgSourcePartition.Feature -> target
        is CfgSourcePartition.FeatureFallback -> target
        else -> null
    }

internal fun CfgSourcePartition.isSelectedBy(profile: CfgTargetProfile): Boolean {
    val requiredFeatures = (this as? CfgSourcePartition.Feature)?.requiredFeatures.orEmpty()
    val disabledFeatures =
        when (this) {
            is CfgSourcePartition.Feature -> disabledFeatures
            is CfgSourcePartition.FeatureFallback -> disabledFeatures
            else -> emptySet()
        }
    fun feature(name: String): CfgNode = CfgNode.KeyValue("feature", name).restrictToSelectedFeatures(profile)
    if (requiredFeatures.any { feature(it) != cfgTrue } || disabledFeatures.any { feature(it) != cfgFalse }) return false
    val hints =
        when (this) {
            is CfgSourcePartition.Core -> return true
            is CfgSourcePartition.UnsupportedTarget -> return false
            is CfgSourcePartition.TargetSourceSet -> cfgHints
            is CfgSourcePartition.Feature -> cfgHints
            is CfgSourcePartition.FeatureFallback -> cfgHints
        }
    return !hints.excludes(profile) &&
        (hints.targetOs == null || hints.targetOs == profile.targetOs) &&
        (hints.targetArch == null || hints.targetArch == profile.targetArch) &&
        (hints.targetEnv == null || hints.targetEnv == profile.targetEnv) &&
        (
            hints.targetVendor == null || hints.targetVendor == profile.targetVendor ||
                (hints.targetVendor == "apple" && profile.targetOs in APPLE_OS_NAMES)
        ) &&
        (hints.targetFamilies == null || profile.targetFamilies?.all { it in hints.targetFamilies } == true)
}

private fun CfgTargetProfile.excludes(other: CfgTargetProfile): Boolean =
    (targetOs != null && other.targetOs != null && targetOs != other.targetOs) ||
        (targetArch != null && other.targetArch != null && targetArch != other.targetArch) ||
        (targetVendor != null && other.targetVendor != null && targetVendor != other.targetVendor) ||
        (targetVendor == "apple" && other.targetOs != null && other.targetOs !in APPLE_OS_NAMES) ||
        (other.targetVendor == "apple" && targetOs != null && targetOs !in APPLE_OS_NAMES) ||
        (targetFamilies != null && other.targetFamilies != null && targetFamilies.none { it in other.targetFamilies })

private fun CfgSourcePartition.admitsModule(
    declarations: List<CfgModDeclRecord>,
    innerPredicates: List<CfgNode>,
): Boolean {
    val profile = targetSourceSet()?.cfgHints ?: return true
    return innerPredicates.none { it.matchesTarget(profile) == false } &&
        (
            declarations.isEmpty() ||
                declarations.any { record ->
                    record.predicates.none { it.matchesTarget(profile) == false } &&
                        record.precedingArms.none { it.matchesTarget(profile) == true }
                }
        )
}

// Intermediate source sets still leave selectors such as a specific POSIX OS open.
private fun CfgNode.matchesTarget(profile: CfgTargetProfile): Boolean? =
    when (this) {
        is CfgNode.BareFlag -> if (name in setOf("unix", "windows", "wasm")) profile.targetFamilies?.contains(name) else null
        is CfgNode.KeyValue ->
            when (key) {
                "target_family" -> profile.targetFamilies?.contains(value)
                "target_os" ->
                    profile.targetOs?.let { it == value }
                        ?: (classifyKeyValueTarget(key, value) as? CfgSourcePartition.TargetSourceSet)
                            ?.takeIf { profile.excludes(it.cfgHints) }
                            ?.let { false }
                "target_arch" -> profile.targetArch?.let { it == value }
                "target_vendor" -> profile.targetVendor?.let { it == value }
                "target_env" -> profile.targetEnv?.let { it == value }
                "target_pointer_width" ->
                    if (profile.targetOs != null || profile.targetArch != null || !profile.targetFamilies.isNullOrEmpty()) {
                        profile.pointerWidth.toString() == value
                    } else {
                        null
                    }
                else -> null
            }
        is CfgNode.All -> {
            val matches = children.map { it.matchesTarget(profile) }
            when {
                false in matches -> false
                null in matches -> null
                else -> true
            }
        }
        is CfgNode.Any -> {
            val matches = children.map { it.matchesTarget(profile) }
            when {
                true in matches -> true
                null in matches -> null
                else -> false
            }
        }
        is CfgNode.Not -> inner.matchesTarget(profile)?.not()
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
): List<CfgSourcePartition> {
    if (declRecords.any { it.predicates.isEmpty() && it.precedingArms.isEmpty() } && ownInnerPreds.isEmpty()) {
        return corePartitions
    }
    val candidates =
        declRecords.ifEmpty { listOf(CfgModDeclRecord(emptyList())) }.map { record ->
            classifyModuleDeclaration(record.predicates + ownInnerPreds, record.precedingArms, allPartitionedFeaturesOut)
        }
    val active = candidates.filter { it != unsupportedPartitions }
    if (active.isEmpty()) return unsupportedPartitions
    if (corePartitions in active) return corePartitions
    val alternativeTargets = combineComplementaryFeatureRoutes(active.flatten().distinct())
    if (CfgSourcePartition.Core in alternativeTargets) return corePartitions
    if (alternativeTargets.map { it.targetSourceSet() }.filterNotNull().let { targets ->
            targets.size == alternativeTargets.size && targets.areDisjointTargetRoutes()
        }
    ) {
        return alternativeTargets
    }
    return active.first()
}

private fun classifyModuleDeclaration(
    predicates: List<CfgNode>,
    precedingArms: List<CfgNode>,
    allFeaturesOut: MutableSet<String>,
): List<CfgSourcePartition> {
    val declared = classifySinglePredicateChain(predicates, allFeaturesOut)
    if (precedingArms.isEmpty() || declared == unsupportedPartitions) return declared
    return declared
        .flatMap { partition ->
            val target = partition.targetSourceSet()
            if (target == null) {
                classifySinglePredicateChain(predicates + CfgNode.Not(CfgNode.Any(precedingArms)), allFeaturesOut)
            } else {
                val exclusions =
                    target.retainedRoutes().associateWith { route ->
                        precedingArms.map { it.restrictToTarget(route.cfgHints).negated() }
                    }
                val sharedExclusions = exclusions.values.distinct().singleOrNull()
                if (sharedExclusions != null) {
                    classifyModuleRoute(predicates, sharedExclusions, target, allFeaturesOut)
                } else {
                    exclusions.flatMap { (route, guards) -> classifyModuleRoute(predicates, guards, route, allFeaturesOut) }
                }
            }
        }.supportedPartitions()
}

private fun classifyModuleRoute(
    predicates: List<CfgNode>,
    exclusions: List<CfgNode>,
    target: CfgSourcePartition.TargetSourceSet,
    allFeaturesOut: MutableSet<String>,
): List<CfgSourcePartition> {
    if (exclusions.any { it == cfgFalse }) return unsupportedPartitions
    val active = classifySinglePredicateChain(predicates + exclusions.filterNot { it == cfgTrue }, allFeaturesOut)
    return active.map { partition -> mergeParentAndChildPartition(target, partition, allFeaturesOut) }
}

private val cfgTrue = CfgNode.All(emptyList())
private val cfgFalse = CfgNode.Any(emptyList())

private fun CfgNode.negated(): CfgNode =
    when (this) {
        cfgTrue -> cfgFalse
        cfgFalse -> cfgTrue
        is CfgNode.Not -> inner
        else -> CfgNode.Not(this)
    }

private fun CfgNode.restrictToTarget(profile: CfgTargetProfile): CfgNode {
    if (isDefinitelyUnsupportedPredicate(this)) return cfgFalse
    return when (matchesTarget(profile)) {
        true -> cfgTrue
        false -> cfgFalse
        null ->
            when (this) {
                is CfgNode.All ->
                    children.map { it.restrictToTarget(profile) }.let { children ->
                        if (cfgFalse in children) {
                            cfgFalse
                        } else {
                            val remaining = children.filterNot { it == cfgTrue }
                            remaining.singleOrNull() ?: CfgNode.All(remaining)
                        }
                    }
                is CfgNode.Any ->
                    children.map { it.restrictToTarget(profile) }.let { children ->
                        if (cfgTrue in children) {
                            cfgTrue
                        } else {
                            val remaining = children.filterNot { it == cfgFalse }
                            remaining.singleOrNull() ?: CfgNode.Any(remaining)
                        }
                    }
                is CfgNode.Not -> inner.restrictToTarget(profile).negated()
                is CfgNode.BareFlag, is CfgNode.KeyValue -> this
            }
    }
}

internal fun CfgSourcePartition.TargetSourceSet.retainedRoutes(): List<CfgSourcePartition.TargetSourceSet> {
    val (operatingSystems, architectures) =
        when {
            cfgHints.targetOs in setOf("linux", "android") ->
                listOf(requireNotNull(cfgHints.targetOs)) to listOf("aarch64", "x86_64")
            cfgHints.targetArch == "x86_64" && cfgHints.targetOs == null ->
                listOf("linux", "android", "windows") to listOf("x86_64")
            else -> return listOf(this)
        }
    return operatingSystems
        .flatMap { os ->
            val osRoute = classifyKeyValueTarget("target_os", os) as CfgSourcePartition.TargetSourceSet
            architectures.mapNotNull { arch ->
                intersectTargetSourceSets(this, osRoute.copy(cfgHints = osRoute.cfgHints.copy(targetArch = arch)))
            }
        }.ifEmpty { listOf(this) }
}

private fun combineComplementaryFeatureRoutes(partitions: List<CfgSourcePartition>): List<CfgSourcePartition> {
    val fallbacks = partitions.filterIsInstance<CfgSourcePartition.FeatureFallback>()
    val combined = linkedMapOf<CfgSourcePartition, List<CfgSourcePartition>>()
    for (feature in partitions.filterIsInstance<CfgSourcePartition.Feature>()) {
        if (feature.disabledFeatures.isNotEmpty()) continue
        val required = feature.requiredFeatures.singleOrNull() ?: continue
        val matching =
            fallbacks
                .filter { fallback ->
                    fallback.disabledFeatures == setOf(required) && fallback.fallbackName == sanitizePartitionSlug(required)
                }.associateBy { it.target }
        val target = feature.target
        if (target == null) {
            val coreFallback = matching[null] ?: continue
            combined[feature] = corePartitions
            combined[coreFallback] = corePartitions
            continue
        }
        val routes = if (target in matching) listOf(target) else target.retainedRoutes()
        if (routes.all { it in matching }) {
            combined[feature] = routes
            routes.forEach { route -> combined[matching.getValue(route)] = listOf(route) }
        }
    }
    return partitions.flatMap { combined[it] ?: listOf(it) }.distinct()
}

private fun classifySinglePredicateChain(
    preds: List<CfgNode>,
    allFeaturesOut: MutableSet<String>,
): List<CfgSourcePartition> {
    val positiveFeatures = linkedSetOf<String>()
    val positiveTargetNodes = mutableListOf<CfgNode>()
    val negatedFeatureNodes = mutableListOf<CfgNode>()

    for (pred in preds) {
        if (pred == cfgFalse || isDefinitelyUnsupportedPredicate(pred)) {
            return unsupportedPartitions
        }
        collectPositiveAndNegatedSignals(
            node = pred,
            positiveFeaturesOut = positiveFeatures,
            positiveTargetNodesOut = positiveTargetNodes,
            negatedFeatureNodesOut = negatedFeatureNodes,
        )
    }

    val targetPartitions = classifyTargetNodes(positiveTargetNodes)
    if (targetPartitions == unsupportedPartitions) return unsupportedPartitions

    if (positiveFeatures.isNotEmpty()) {
        val disabledFeatures =
            negatedFeatureNodes
                .flatMap { node ->
                    when (node) {
                        is CfgNode.Any -> node.children.mapNotNull(::singlePositiveFeature)
                        else -> listOfNotNull(singlePositiveFeature(node))
                    }
                }.toSet()
        if (positiveFeatures.any { it in disabledFeatures }) return unsupportedPartitions
        allFeaturesOut += positiveFeatures
        allFeaturesOut += disabledFeatures
        val leafName = sanitizePartitionSlug(positiveFeatures.last())
        return targetPartitions.map { target ->
            CfgSourcePartition.Feature(
                name = leafName,
                requiredFeatures = positiveFeatures,
                target = target as? CfgSourcePartition.TargetSourceSet,
                disabledFeatures = disabledFeatures,
            )
        }
    }

    if (negatedFeatureNodes.isNotEmpty()) {
        val fallbackParts = mutableListOf<String>()
        val disabledFeats = linkedSetOf<String>()
        for (negNode in negatedFeatureNodes) {
            collectFallbackSlugAndFeatures(negNode, fallbackParts, disabledFeats)
        }
        allFeaturesOut += disabledFeats
        val slug = fallbackParts.distinct().joinToString("-").ifEmpty { "feature" }
        return targetPartitions.map { target ->
            CfgSourcePartition.FeatureFallback(
                fallbackName = slug,
                disabledFeatures = disabledFeats,
                target = target as? CfgSourcePartition.TargetSourceSet,
            )
        }
    }

    return targetPartitions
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
                positiveFeaturesOut += cfgFeatureDisjunctionName(branchFeatures)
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
                (node.key == "target_env" && (node.value in UNSUPPORTED_RUST_TARGET_ENV || node.value in unconfiguredNativeEnvironments)) ||
                (node.key == "target_vendor" && node.value in UNSUPPORTED_RUST_TARGET_VENDOR) ||
                (node.key == "target_arch" && node.value !in retainedPartitionArchitectures)
        is CfgNode.All -> node.children.any(::isDefinitelyUnsupportedPredicate)
        is CfgNode.Any -> node.children.isNotEmpty() && node.children.all(::isDefinitelyUnsupportedPredicate)
        is CfgNode.BareFlag -> node.isDocOnly()
        is CfgNode.Not -> false
    }

private fun classifyTargetNodes(nodes: List<CfgNode>): List<CfgSourcePartition> {
    var selected: List<CfgSourcePartition> = corePartitions
    for (node in nodes) {
        selected =
            selected
                .flatMap { first ->
                    val predicate = first.targetSourceSet()?.cfgHints?.let(node::restrictToTarget) ?: node
                    if (predicate == cfgFalse) return@flatMap emptyList()
                    val next = classifySingleTargetNode(predicate)
                    if (next == corePartitions) listOf(first) else next.map { second -> intersectTargetRoutes(first, second) }
                }.supportedPartitions()
        if (selected == unsupportedPartitions) return selected
    }
    return selected
        .filter { partition ->
            val target = partition.targetSourceSet()
            target == null || nodes.none { it.matchesTarget(target.cfgHints) == false }
        }.supportedPartitions()
}

private fun intersectTargetRoutes(first: CfgSourcePartition, second: CfgSourcePartition): CfgSourcePartition {
    if (first !is CfgSourcePartition.TargetSourceSet || second !is CfgSourcePartition.TargetSourceSet) return second
    return intersectTargetSourceSets(first, second) ?: CfgSourcePartition.UnsupportedTarget
}

private fun intersectTargetSourceSets(
    first: CfgSourcePartition.TargetSourceSet,
    second: CfgSourcePartition.TargetSourceSet,
): CfgSourcePartition.TargetSourceSet? {
    if (first.cfgHints.excludes(second.cfgHints)) return null
    val cfg = mergeCfgHints(first.cfgHints, second.cfgHints)
    val archSuffix =
        when (cfg.targetArch) {
            "aarch64" -> "Arm64"
            "x86_64" -> "X64"
            else -> null
        }
    val base =
        when (cfg.targetOs) {
            "android" -> "src/android/native/androidNative"
            "linux" -> "src/native/linux/linux"
            else -> null
        }
    if (base != null && archSuffix != null) {
        return CfgSourcePartition.TargetSourceSet("$base${archSuffix}Main", "$base${archSuffix}Test", cfg)
    }
    // Windows is built for x86_64 only, so code for Windows on Arm is for no target there is.
    if (cfg.targetOs == "windows" && cfg.targetArch != null && cfg.targetArch != "x86_64") return null
    if (cfg.targetVendor == "apple" || cfg.targetOs in APPLE_OS_NAMES) {
        // The template's Apple native targets are all Arm64. An Apple x86_64
        // predicate must not fall through to the Linux/Windows architecture source set.
        if (cfg.targetArch == "x86_64") return null
        if (cfg.targetOs == "macos" && cfg.targetArch == "aarch64") {
            return CfgSourcePartition.TargetSourceSet("src/apple/macos/macosArm64Main", "src/apple/macos/macosArm64Test", cfg)
        }
    }
    val route =
        when {
            first.cfgHints.targetOs != null && second.cfgHints.targetOs == null -> first
            first.cfgHints.targetVendor == "apple" && second.cfgHints.targetOs == null && second.cfgHints.targetVendor == null -> first
            else -> second
        }
    return route.copy(cfgHints = cfg)
}

private fun classifySingleTargetNode(node: CfgNode): List<CfgSourcePartition> {
    if (isDefinitelyUnsupportedPredicate(node)) return unsupportedPartitions
    if (isNotWasmPredicate(node)) {
        return listOf(
            CfgSourcePartition.TargetSourceSet(
                mainRoot = "src/common/hostSystemMain",
                testRoot = "src/common/hostSystemTest",
                cfgHints = CfgTargetProfile(),
            ),
        )
    }
    return when (node) {
        is CfgNode.KeyValue -> listOf(classifyKeyValueTarget(node.key, node.value))
        is CfgNode.BareFlag ->
            when (node.name) {
                "unix", "windows", "wasm" -> listOf(classifyKeyValueTarget("target_family", node.name))
                else -> corePartitions
            }
        is CfgNode.Any -> classifyAnyTargetNode(node)
        is CfgNode.All -> classifyTargetNodes(node.children)
        is CfgNode.Not -> knownPlatformComplement(node) ?: corePartitions
    }
}

private fun knownPlatformComplement(node: CfgNode.Not): List<CfgSourcePartition>? {
    val targets = cfgModuleDispatcherTargets(CfgTargetProfile())
    val matches = targets.map { it to node.matchesTarget(it.profile) }
    if (matches.any { it.second == null }) return null
    val selected = matches.filter { it.second == true }.map { it.first }
    if (selected.size == targets.size) return null
    return selected
        .map { target ->
            CfgSourcePartition.TargetSourceSet(target.sourceRoot, target.sourceRoot.removeSuffix("Main") + "Test", target.profile)
        }.supportedPartitions()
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
                        CfgTargetProfile(targetOs = "linux", targetEnv = "gnu", targetFamilies = setOf("unix")),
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
                        CfgTargetProfile(targetOs = "windows", targetEnv = "gnu", targetFamilies = setOf("windows")),
                    )
                "wasi" ->
                    CfgSourcePartition.TargetSourceSet(
                        "src/js/wasm/wasmWasiMain",
                        "src/js/wasm/wasmWasiTest",
                        CfgTargetProfile(pointerWidth = 32, targetArch = "wasm32", targetOs = "wasi", targetEnv = "p1", targetFamilies = setOf("wasm")),
                    )
                "unknown" ->
                    CfgSourcePartition.TargetSourceSet(
                        "src/js/webMain",
                        "src/js/webTest",
                        CfgTargetProfile(pointerWidth = 32, targetArch = "wasm32", targetOs = "unknown", targetFamilies = setOf("wasm")),
                    )
                "visionos" -> CfgSourcePartition.UnsupportedTarget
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
                        CfgTargetProfile(targetOs = "windows", targetEnv = "gnu", targetFamilies = setOf("windows")),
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
        "target_pointer_width" -> if (value == "32") wasmTargetPartition() else CfgSourcePartition.Core
        "target_env" -> if (value == "wasi") classifyKeyValueTarget("target_os", "wasi") else CfgSourcePartition.Core
        "target_feature" -> if (value == "simd128") wasmTargetPartition() else CfgSourcePartition.Core
        else -> CfgSourcePartition.Core
    }

/** Template main roots inherited by the emitted Kotlin lane, from shared to specific. */
internal fun CfgTargetProfile.externalKotlinAbiMainRoots(): List<String> {
    fun sourceSet(key: String, value: String): CfgSourcePartition.TargetSourceSet? =
        classifyKeyValueTarget(key, value) as? CfgSourcePartition.TargetSourceSet

    val families = targetFamilies.orEmpty()
    val apple = targetVendor == "apple" || targetOs in APPLE_OS_NAMES
    val wasi = targetOs == "wasi" || "wasi" in families
    val web = targetOs == "unknown" && (targetArch == "wasm32" || "wasm" in families)
    val windows = targetOs == "windows" || "windows" in families
    val unix = !wasi && (apple || targetOs == "linux" || targetOs == "android" || "unix" in families)
    val osTarget =
        when {
            wasi -> sourceSet("target_os", "wasi")
            web -> sourceSet("target_os", "unknown")
            windows -> sourceSet("target_os", "windows")
            unix && targetOs != null -> sourceSet("target_os", targetOs)
            else -> null
        }
    val archTarget = targetArch?.let { sourceSet("target_arch", it) }
    val archOnly = targetOs == null && targetVendor == null && !unix && !windows
    val native = unix || windows || (archOnly && archTarget != null && targetArch != "wasm32")
    val nativeLeaf =
        if (unix && osTarget != null && archTarget != null) {
            intersectTargetSourceSets(osTarget, archTarget)
                ?.takeIf { it.mainRoot != osTarget.mainRoot && it.mainRoot != archTarget.mainRoot }
        } else {
            null
        }

    return buildList {
        add(CfgSourcePartition.Core.mainRoot)
        if (native || web) add("src/common/hostSystemMain")
        if (native) add("src/native/nativeMain")
        if (unix) add(requireNotNull(sourceSet("target_family", "unix")).mainRoot)
        if (apple) add(requireNotNull(sourceSet("target_vendor", "apple")).mainRoot)
        if (wasi) {
            add(wasmTargetPartition().mainRoot)
        } else if ((archOnly || nativeLeaf != null) && archTarget != null) {
            add(archTarget.mainRoot)
        }
        if (osTarget != null) add(osTarget.mainRoot)
        if (nativeLeaf != null) add(nativeLeaf.mainRoot)
    }
}

private fun classifyAnyTargetNode(node: CfgNode.Any): List<CfgSourcePartition> {
    val reachable = node.children.filterNot(::isDefinitelyUnsupportedPredicate)
    val osValues =
        reachable.mapNotNull { (it as? CfgNode.KeyValue)?.takeIf { kv -> kv.key == "target_os" }?.value }.toSet()
    if (osValues.size == reachable.size && osValues.all { it in APPLE_OS_NAMES } &&
        osValues.containsAll(APPLE_OS_NAMES - "visionos")
    ) {
        return listOf(
            CfgSourcePartition.TargetSourceSet(
                "src/apple/appleMain",
                "src/apple/appleTest",
                CfgTargetProfile(targetVendor = "apple", targetFamilies = setOf("unix")),
            ),
        )
    }
    val alternatives = reachable.flatMap(::classifySingleTargetNode).supportedPartitions()
    if (alternatives.areDisjointTargetRoutes()) return alternatives
    if (node.mentionsArch("x86_64")) return listOf(x8664TargetPartition())
    if (node.mentionsArch("aarch64")) return listOf(aarch64TargetPartition())
    if (node.mentionsArch("wasm32") || node.children.any(::isNotWasmPredicate)) return listOf(wasmTargetPartition())

    return corePartitions
}

private fun List<CfgSourcePartition>.areDisjointTargetRoutes(): Boolean {
    val targets = filterIsInstance<CfgSourcePartition.TargetSourceSet>()
    if (targets.size != size || targets.map { it.mainRoot }.distinct().size != size) return false
    return targets.withIndex().all { (index, target) ->
        targets.drop(index + 1).all { other -> target.cfgHints.excludes(other.cfgHints) }
    }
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

internal fun x8664TargetPartition() =
    CfgSourcePartition.TargetSourceSet(
        mainRoot = "src/targets/x86_64/x86_64Main",
        testRoot = "src/targets/x86_64/x86_64Test",
        cfgHints = CfgTargetProfile(targetArch = "x86_64"),
    )

internal fun aarch64TargetPartition() =
    CfgSourcePartition.TargetSourceSet(
        mainRoot = "src/targets/aarch64/aarch64Main",
        testRoot = "src/targets/aarch64/aarch64Test",
        cfgHints = CfgTargetProfile(targetArch = "aarch64"),
    )

internal const val PORTABLE_SOURCE_DIR = "src/targets/portable"

/** What Rust compiles where no architecture the crate has code for is the target: an artifact that runs on every one. */
internal fun portableTargetPartition() =
    CfgSourcePartition.TargetSourceSet(
        mainRoot = "$PORTABLE_SOURCE_DIR/portableMain",
        testRoot = "$PORTABLE_SOURCE_DIR/portableTest",
        cfgHints = CfgTargetProfile(targetArch = "portable"),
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

internal fun partitionSlugToCamelCase(slug: String): String =
    slug
        .split('-')
        .filter { it.isNotEmpty() }
        .mapIndexed { idx, part ->
            if (idx == 0) part else part.replaceFirstChar { it.uppercase() }
        }.joinToString("")
        .ifEmpty { slug }

internal fun sanitizePartitionSlug(raw: String): String =
    raw.trim().lowercase().replace('_', '-')

/** The architectures of the targets that Kotlin is written for. No other `target_arch` is ever compiled. */
internal val retainedPartitionArchitectures = setOf("x86_64", "aarch64", "wasm32")
private val unconfiguredNativeEnvironments = setOf("musl", "msvc")
private val APPLE_OS_NAMES = setOf("macos", "ios", "tvos", "watchos", "visionos")
private val cargoHarnessRoots = setOf("tests", "benches", "examples")
