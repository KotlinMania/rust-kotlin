package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.gen.Visit

internal data class InlineRustTestPartition(
    val partition: CfgSourcePartition,
    val profile: CfgTargetProfile,
    internal val recognized: RecognizedRust,
    internal val items: List<Item>,
)

internal fun planInlineRustTests(
    source: String,
    headerContext: FileHeaderContext,
    sourcePartition: CfgSourcePartition,
    allPartitionedFeatures: Set<String>,
    partitionDirOverrides: Map<String, Pair<String, String>> = emptyMap(),
): List<InlineRustTestPartition> {
    val recognized = recognizeRust(source)
    val baseProfile = headerContext.cfgTargetProfile ?: TranslationSession.cfgTargetProfile
    val productProfile = baseProfile.withInlineTestCfg(enabled = false)
    val testProfile = baseProfile.withInlineTestCfg(enabled = true)
    val profiles = mutableMapOf<CfgSourcePartition, CfgTargetProfile>()
    fun profileFor(partition: CfgSourcePartition): CfgTargetProfile =
        profiles.getOrPut(partition) {
            testProfile.forPartition(partition, allPartitionedFeatures)
        }

    fun collect(
        items: List<Item>,
        scopeAttributes: List<Attribute>,
        scopeIsTestOnly: Boolean,
        moving: Set<String>,
    ): Map<CfgSourcePartition, List<Item>> {
        val byPartition = linkedMapOf<CfgSourcePartition, MutableList<Item>>()
        fun record(partition: CfgSourcePartition, item: Item) {
            byPartition.getOrPut(partition) { mutableListOf() } += item
        }

        val lexicalItems = items.filter { item -> item is Item.Use || item.isLocalMacroRuleDefinition() }
        for (item in items) {
            if (item is Item.Use || item.isLocalMacroRuleDefinition()) continue
            val attributes = scopeAttributes + item.attributes
            if (excludedInlineTestCfg(attributes, testProfile)) continue
            val testOnly = scopeIsTestOnly || excludedInlineTestCfg(item.attributes, productProfile)
            val inline = (item as? Item.Mod)?.content as? ModContent.Inline
            if (item is Item.Mod && inline != null) {
                for ((partition, children) in collect(inline.items, attributes, testOnly, moving - importedPaths(inline.items).keys)) {
                    record(partition, item.copy(content = inline.copy(items = children)))
                }
            } else if (!testOnly && item is Item.Impl && item.traitPath == null) {
                for (member in item.items) {
                    val ofMember = attributes + member.attributes
                    if (excludedInlineTestCfg(ofMember, testProfile) || !excludedInlineTestCfg(ofMember, productProfile)) continue
                    for (partition in inlineTestCfgPartitions(ofMember, emptyList(), sourcePartition, testProfile, partitionDirOverrides)) {
                        if (!excludedInlineTestCfg(ofMember, profileFor(partition))) record(partition, item.copy(items = listOf(member)))
                    }
                }
            } else if (testOnly && item !is Item.Mod) {
                val partitions =
                    inlineTestCfgPartitions(attributes, item.inlineTestBodyCfgAttributes(), sourcePartition, testProfile, partitionDirOverrides)
                val ofArchitectures = partitions == listOf(CfgSourcePartition.Core) && item.toTokenStream().mentionsAny(moving)
                for (partition in if (ofArchitectures) ArchitectureTarget.all.parts.flatMap { it.partitions } else partitions) {
                    if (!excludedInlineTestCfg(attributes, profileFor(partition))) record(partition, item)
                }
            }
        }
        return byPartition.mapValues { (partition, selected) ->
            lexicalItems.filterNot { excludedInlineTestCfg(it.attributes, profileFor(partition)) } + selected
        }
    }

    val file = recognized.file
    if (excludedInlineTestCfg(file.attrs, testProfile)) return emptyList()
    val moving = if (sourcePartition == CfgSourcePartition.Core && "target_arch" in source) namesOfArchitectures(file, headerContext, testProfile) else emptySet()
    return collect(file.items, file.attrs, excludedInlineTestCfg(file.attrs, productProfile), moving).map { (partition, items) ->
        InlineRustTestPartition(partition, profileFor(partition), recognized, items)
    }
}

/** The names that the imports of [file] give to another item on another architecture, so that a test with one of them is written for each. */
private fun namesOfArchitectures(file: File, headerContext: FileHeaderContext, profile: CfgTargetProfile): Set<String> {
    val previous = TranslationSession.cfgTargetProfile
    try {
        val imports =
            ArchitectureTarget.all.parts.map { architecture ->
                TranslationSession.cfgTargetProfile = architecture.profiles(profile).first()
                importedPaths(expandFileMacroRules(file, headerContext).file.items.filterNot(::itemHasDocOnlyCfg))
            }
        return imports.flatMapTo(hashSetOf()) { it.keys }.filterTo(hashSetOf()) { name -> imports.mapTo(hashSetOf()) { it[name] }.size > 1 }
    } finally {
        TranslationSession.cfgTargetProfile = previous
    }
}

/**
 * The callback interfaces that tests declare in the source set which those of the others are compiled with too, by their
 * shape. The others use these and give their own other names.
 */
internal class TestCallbacks {
    val byShape: MutableMap<String, String> = hashMapOf()

    /** Whether the tests that are translated are those of that source set. */
    var isShared: Boolean = true

    fun declare(shape: String, name: String) {
        if (isShared) byShape[shape] = name
    }
}

internal fun renderInlineRustTestPartition(
    planned: InlineRustTestPartition,
    headerContext: FileHeaderContext,
): SingleFileTranslation = renderSelectedInlineTests(planned.recognized, planned.items, headerContext, planned.profile)

private fun Item.isLocalMacroRuleDefinition(): Boolean =
    this is Item.Macro && ident != null && mac.path.isIdent("macro_rules")

internal fun Item.inlineTestBodyCfgAttributes(): List<Attribute> {
    if (this !is Item.Fn || attrs.none { it.path().lastCleanIdent() == "test" }) return emptyList()
    val attributes = mutableListOf<Attribute>()
    object : Visit() {
        override fun visitAttribute(a: Attribute) {
            if (a.path().isIdent("cfg")) attributes += a
        }
    }.visitBlock(block)
    return attributes
}

private fun CfgTargetProfile.withInlineTestCfg(enabled: Boolean): CfgTargetProfile =
    if (enabled) {
        copy(enabledCfgFlags = enabledCfgFlags + "test", disabledCfgFlags = disabledCfgFlags - "test")
    } else {
        copy(enabledCfgFlags = enabledCfgFlags - "test", disabledCfgFlags = disabledCfgFlags + "test")
    }

private fun excludedInlineTestCfg(attrs: List<Attribute>, profile: CfgTargetProfile): Boolean {
    val previous = TranslationSession.cfgTargetProfile
    TranslationSession.cfgTargetProfile = profile
    return try {
        isDocOnlyCfgAttribute(attrs)
    } finally {
        TranslationSession.cfgTargetProfile = previous
    }
}

/** Select the original AST nodes that become available only when Rust's test cfg is enabled. */
internal fun renderInlineRustTests(
    source: String,
    headerContext: FileHeaderContext,
): SingleFileTranslation? {
    val recognized = recognizeRust(source)
    val baseProfile = headerContext.cfgTargetProfile ?: TranslationSession.cfgTargetProfile
    val productProfile = baseProfile.withInlineTestCfg(enabled = false)
    val testProfile = baseProfile.withInlineTestCfg(enabled = true)
    if (excludedInlineTestCfg(recognized.file.attrs, testProfile)) return null
    fun select(items: List<Item>): List<Item> {
        val selected =
            items.mapNotNull { item ->
                when {
                    excludedInlineTestCfg(item.attributes, testProfile) -> null
                    excludedInlineTestCfg(item.attributes, productProfile) -> item
                    item is Item.Impl && item.traitPath == null -> {
                        val ofTests = item.items.filter { !excludedInlineTestCfg(it.attributes, testProfile) && excludedInlineTestCfg(it.attributes, productProfile) }
                        if (ofTests.isEmpty()) null else item.copy(items = ofTests)
                    }
                    item is Item.Mod -> {
                        val content = item.content as? ModContent.Inline
                        if (content == null) {
                            null
                        } else {
                            val children = select(content.items)
                            if (children.isEmpty()) null else item.copy(content = content.copy(items = children))
                        }
                    }
                    else -> null
                }
            }
        if (selected.isEmpty()) return emptyList()
        // Preserve imports from each containing module. Test-module helpers/bodies remain intact.
        return (items.filterIsInstance<Item.Use>().filterNot { excludedInlineTestCfg(it.attributes, testProfile) } + selected).distinct()
    }
    val items =
        if (excludedInlineTestCfg(recognized.file.attrs, productProfile)) recognized.file.items else select(recognized.file.items)
    if (items.isEmpty()) return null
    return renderSelectedInlineTests(recognized, items, headerContext, testProfile)
}

private fun renderSelectedInlineTests(
    recognized: RecognizedRust,
    items: List<Item>,
    headerContext: FileHeaderContext,
    testProfile: CfgTargetProfile,
): SingleFileTranslation {
    val preserveNoPortLint =
        headerContext.portLintDirective == "none" ||
            headerContext.portLintSourcePath?.let { path ->
                val norm = path.replace('\\', '/')
                norm == "lib.rs" ||
                    norm == "mod.rs" ||
                    norm.endsWith("/lib.rs") ||
                    norm.endsWith("/mod.rs")
            } == true
    val testHeader =
        if (preserveNoPortLint) {
            headerContext.copy(
                portLintDirective = "none",
                portLintSourcePath = null,
                cfgTargetProfile = testProfile,
            )
        } else {
            headerContext.copy(portLintDirective = "tests", cfgTargetProfile = testProfile)
        }
    // This is still the same Rust file. Reuse its macro-expanded declarations for test-body type/import lowering,
    // without emitting product declarations a second time or resolving another source file.
    val previousSharedFile = TranslationSession.sharedModuleFile
    val previousProfile = TranslationSession.cfgTargetProfile
    TranslationSession.cfgTargetProfile = testProfile
    val missing = linkedMapOf<List<String>, String>()
    val emitted =
        try {
            val expanded = expandFileMacroRules(recognized.file, headerContext).file
            TranslationSession.sharedModuleFile = expanded
            collectTestsOfMissingFiles(expanded.items, emptyList(), headerContext.sourceFilePath, missing)
            translateRustSourceToKotlinArtifacts(
                recognized.copy(file = recognized.file.copy(items = items.without(missing.keys, emptyList()))),
                testHeader,
            )
        } finally {
            TranslationSession.sharedModuleFile = previousSharedFile
            TranslationSession.cfgTargetProfile = previousProfile
        }
    return SingleFileTranslation(
        text = emitted.first,
        summary = "inline Rust test items translated",
        diagnostics = missing.map { (path, file) -> "test ${path.joinToString("::")}: the crate does not have $file" },
        companionFiles = emitted.second,
    )
}

/** The tests of [items] that embed a file which the crate, as it is published, does not have. */
private fun collectTestsOfMissingFiles(items: List<Item>, module: List<String>, sourceFilePath: String?, into: MutableMap<List<String>, String>) {
    for (item in items) {
        val inline = (item as? Item.Mod)?.content as? ModContent.Inline
        if (item is Item.Mod && inline != null) collectTestsOfMissingFiles(inline.items, module + item.ident.cleanIdent(), sourceFilePath, into)
        if (item !is Item.Fn || item.attrs.none { it.path().lastCleanIdent() == "test" }) continue
        object : Visit() {
            override fun visitMacro(m: Macro) {
                m.missingIncludedFile(sourceFilePath)?.let { into[module + item.sig.cleanFnName()] = it }
            }
        }.visitBlock(item.block)
    }
}

private fun List<Item>.without(tests: Set<List<String>>, module: List<String>): List<Item> =
    if (tests.isEmpty()) {
        this
    } else {
        mapNotNull { item ->
            val inline = (item as? Item.Mod)?.content as? ModContent.Inline
            when {
                item is Item.Mod && inline != null -> item.copy(content = inline.copy(items = inline.items.without(tests, module + item.ident.cleanIdent())))
                item is Item.Fn && module + item.sig.cleanFnName() in tests -> null
                else -> item
            }
        }
    }
