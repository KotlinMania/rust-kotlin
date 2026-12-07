package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent

internal data class CargoIntegrationTestHarness(
    val target: CargoIntegrationTestTarget,
    val manifestRoot: String,
    val entryPath: String,
    val libraryCrateAlias: String,
    val libraryEntryPath: String?,
)

internal data class CargoIntegrationTestHarnessPlan(
    val ownedInputPaths: Set<String>,
    val variants: List<CargoIntegrationTestVariant>,
)

internal data class CargoIntegrationTestVariant(
    val partition: CfgSourcePartition,
    val profile: CfgTargetProfile,
    internal val recognized: RecognizedRust,
)

/** Only explicit Cargo test harnesses in the current batch opt into this path. */
internal fun discoverCargoIntegrationTestHarnesses(
    inputPaths: Collection<String>,
    readExistingOrNull: (String) -> String?,
): List<CargoIntegrationTestHarness> {
    val inputs = inputPaths.mapTo(linkedSetOf(), ::normalizeLexicalPath)
    val manifestByDirectory = mutableMapOf<String, CargoManifestInfo?>()
    val selected = linkedMapOf<String, MutableSet<String>>()
    for (input in inputs) {
        var directory = cargoHarnessParentPath(input)
        while (true) {
            if (directory !in manifestByDirectory) {
                manifestByDirectory[directory] = readExistingOrNull(cargoHarnessJoinPath(directory, "Cargo.toml"))?.let(::parseCargoTomlManifest)
            }
            if (manifestByDirectory[directory]?.packageName != null) {
                selected.getOrPut(directory) { linkedSetOf() } += input
                break
            }
            val parent = cargoHarnessParentPath(directory)
            if (parent == directory) break
            directory = parent
        }
    }
    return selected.flatMap { (directory, packageInputs) ->
        val manifest = requireNotNull(manifestByDirectory[directory])
        val libraryAlias = (manifest.libraryName ?: requireNotNull(manifest.packageName)).replace('-', '_')
        val libraryEntryPath =
            cargoHarnessJoinPath(directory, manifest.libraryPath ?: "src/lib.rs")
                .takeIf { it in inputs || readExistingOrNull(it) != null }
        manifest.integrationTestTargets.filter { it.harness }.mapNotNull { target ->
            val candidates = target.path?.let(::listOf) ?: listOf("tests/${target.name}.rs", "tests/${target.name}/main.rs")
            val entry = candidates.map { cargoHarnessJoinPath(directory, it) }.singleOrNull { it in packageInputs } ?: return@mapNotNull null
            CargoIntegrationTestHarness(target, directory, entry, libraryAlias, libraryEntryPath)
        }
    }
}

internal fun planCargoIntegrationTestHarness(
    harness: CargoIntegrationTestHarness,
    baseProfile: CfgTargetProfile,
    partitionDirOverrides: Map<String, Pair<String, String>>,
    partitionTargets: Boolean,
    readExistingOrNull: (String) -> String?,
): CargoIntegrationTestHarnessPlan {
    val requiredFeatures = harness.target.requiredFeatures
    val testProfile =
        baseProfile.copy(
            enabledCfgFlags = baseProfile.enabledCfgFlags + "test",
            disabledCfgFlags = baseProfile.disabledCfgFlags - "test",
            enabledFeatures =
                if (!partitionTargets && baseProfile.enabledFeatures == null && requiredFeatures.isNotEmpty()) {
                    requiredFeatures
                } else {
                    baseProfile.enabledFeatures
                },
        )
    val ownedPaths = linkedSetOf(harness.entryPath)
    if (testProfile.enabledFeatures?.containsAll(requiredFeatures) == false) {
        return CargoIntegrationTestHarnessPlan(ownedPaths, emptyList())
    }
    val testsDirectory = cargoHarnessJoinPath(harness.manifestRoot, "tests")
    val byProfile = mutableMapOf<CfgTargetProfile, CargoHarnessModuleAssembly>()
    val entry = recognizeRust(requireNotNull(readExistingOrNull(harness.entryPath)) { "Cargo test entry ${harness.entryPath} is missing" })
    fun assemble(profile: CfgTargetProfile): RecognizedRust? =
        byProfile
            .getOrPut(profile) {
                CargoHarnessModuleGraph(readExistingOrNull).assemble(harness.entryPath, entry, profile).also { assembly ->
                    ownedPaths += assembly.modulePaths.filter { it.startsWith("$testsDirectory/") }
                }
            }.recognized

    val harnessPartition =
        if (requiredFeatures.isNotEmpty() && testProfile.enabledFeatures == null && partitionTargets) {
            CfgSourcePartition.Feature(requiredFeatures.last().lowercase().replace('_', '-'), requiredFeatures)
        } else {
            CfgSourcePartition.Core
        }
    val rootPartitions =
        if (partitionTargets) {
            cargoHarnessTestCfgPartitions(entry.file.attrs, emptyList(), harnessPartition, testProfile, partitionDirOverrides)
        } else {
            listOf(harnessPartition)
        }
    val testsByPartition = linkedMapOf<CfgSourcePartition, MutableSet<List<String>>>()
    val featureNames = linkedSetOf<String>()
    for (rootPartition in rootPartitions) {
        val moduleProfile = testProfile.forPartition(rootPartition, emptySet())
        val unit = assemble(moduleProfile) ?: continue
        fun scan(items: List<Item>, path: List<String>, attributes: List<Attribute>) {
            for (item in items) {
                val itemAttributes = attributes + item.attributes
                if (isDocOnlyCfgAttribute(itemAttributes)) continue
                val inline = (item as? Item.Mod)?.content as? ModContent.Inline
                if (item is Item.Mod && inline != null) {
                    scan(inline.items, path + item.ident.toString().removePrefix("r#"), itemAttributes)
                } else if (item is Item.Fn && item.isCargoHarnessTest()) {
                    val partitions =
                        if (partitionTargets) {
                            cargoHarnessTestCfgPartitions(
                                itemAttributes,
                                item.inlineTestBodyCfgAttributes(),
                                rootPartition,
                                moduleProfile,
                                partitionDirOverrides,
                            )
                        } else {
                            listOf(rootPartition)
                        }
                    for (partition in partitions) {
                        if (partition is CfgSourcePartition.Feature) featureNames += partition.requiredFeatures
                        if (partition is CfgSourcePartition.FeatureFallback) featureNames += partition.disabledFeatures
                        testsByPartition.getOrPut(partition) { linkedSetOf() } += path +
                            item.sig.ident
                                .toString()
                                .removePrefix("r#")
                    }
                }
            }
        }
        val previous = TranslationSession.cfgTargetProfile
        TranslationSession.cfgTargetProfile = moduleProfile
        try {
            scan(unit.file.items, emptyList(), emptyList())
        } finally {
            TranslationSession.cfgTargetProfile = previous
        }
    }
    val variants =
        testsByPartition.mapNotNull { (partition, tests) ->
            val profile = testProfile.forPartition(partition, featureNames)
            val unit = assemble(profile) ?: return@mapNotNull null
            val items = selectCargoHarnessTests(unit.file.items, emptyList(), tests)
            CargoIntegrationTestVariant(partition, profile, unit.copy(file = unit.file.copy(items = items)))
        }
    return CargoIntegrationTestHarnessPlan(ownedPaths, variants)
}

private fun Item.Fn.isCargoHarnessTest(): Boolean = attrs.any { it.path().lastCleanIdent() == "test" }

private fun selectCargoHarnessTests(items: List<Item>, path: List<String>, tests: Set<List<String>>): List<Item> =
    items.mapNotNull { item ->
        val inline = (item as? Item.Mod)?.content as? ModContent.Inline
        when {
            item is Item.Mod && inline != null -> {
                val children = selectCargoHarnessTests(inline.items, path + item.ident.toString().removePrefix("r#"), tests)
                item.copy(content = inline.copy(items = children))
            }
            item is Item.Fn && item.isCargoHarnessTest() && path +
                item.sig.ident
                    .toString()
                    .removePrefix("r#") !in tests -> null
            else -> item
        }
    }

internal fun renderCargoIntegrationTestVariant(
    variant: CargoIntegrationTestVariant,
    headerContext: FileHeaderContext,
): SingleFileTranslation {
    val emitted =
        translateRustSourceToKotlinDetailed(
            variant.recognized,
            headerContext.copy(cfgTargetProfile = variant.profile, hasInlineCargoTestModules = true),
        )
    return SingleFileTranslation(
        text = emitted.text,
        summary = "Cargo integration test harness translated",
        companionFiles = emitted.companionFiles,
        diagnostics = emitted.diagnostics,
    )
}

/** Resolve paths to declarations in the harness crate, whose module items share one output file. */
internal fun KotlinJ2KEmitter.resolveInlineCargoTestModulePath(rawSegments: List<String>): String? {
    if (!headerContext.hasInlineCargoTestModules || rawSegments.size < 2) return null
    val segments = rawSegments.map { it.removePrefix("r#") }
    val scope = currentModPathPrefix
    val superCount = segments.takeWhile { it == "super" }.size
    if (superCount > scope.size) return null
    val navigationCount =
        when (segments.first()) {
            "crate", "self" -> 1
            "super" -> superCount
            else -> 0
        }
    val moduleDepth = if (segments.first() == "crate") 0 else scope.size - superCount
    val remainder = segments.drop(navigationCount)
    val name = remainder.lastOrNull() ?: return null
    if (remainder.size == 1 && navigationCount > 0) {
        val binding = scopeBuilder.resolveAncestorModuleBinding(name, scope.size - moduleDepth)
        binding?.importedPath?.let { return it }
    }
    val modulePath = scope.take(moduleDepth) + remainder.dropLast(1)
    val moduleItems =
        modulePath.fold(file.items) { items, module ->
            val declaration =
                items.filterIsInstance<Item.Mod>().singleOrNull {
                    it.ident.toString().removePrefix("r#") == module && !itemHasDocOnlyCfg(it)
                }
            (declaration?.content as? ModContent.Inline)?.items ?: return null
        }
    val kotlinName =
        moduleItems.firstNotNullOfOrNull { item ->
            if (itemHasDocOnlyCfg(item)) return@firstNotNullOfOrNull null
            when (item) {
                is Item.Fn ->
                    item.sig.ident
                        .toString()
                        .removePrefix("r#")
                        .takeIf { it == name }
                        ?.let(::rustFunctionIdentToKotlin)
                is Item.Const ->
                    item.ident
                        .toString()
                        .removePrefix("r#")
                        .takeIf { it == name }
                        ?.let(::rustConstIdentToKotlin)
                is Item.Static ->
                    item.ident
                        .toString()
                        .removePrefix("r#")
                        .takeIf { it == name }
                        ?.let(::rustConstIdentToKotlin)
                is Item.Struct ->
                    item.ident
                        .toString()
                        .removePrefix("r#")
                        .takeIf { it == name }
                        ?.let(::rustTypeIdentToKotlin)
                is Item.Enum ->
                    item.ident
                        .toString()
                        .removePrefix("r#")
                        .takeIf { it == name }
                        ?.let(::rustTypeIdentToKotlin)
                is Item.Union ->
                    item.ident
                        .toString()
                        .removePrefix("r#")
                        .takeIf { it == name }
                        ?.let(::rustTypeIdentToKotlin)
                is Item.ItemType ->
                    item.ident
                        .toString()
                        .removePrefix("r#")
                        .takeIf { it == name }
                        ?.let(::rustTypeIdentToKotlin)
                is Item.Trait ->
                    item.ident
                        .toString()
                        .removePrefix("r#")
                        .takeIf { it == name }
                        ?.let(::rustTypeIdentToKotlin)
                else -> null
            }
        } ?: return null
    return headerContext.packageName?.let { "$it.$kotlinName" }
}

private data class CargoHarnessModuleAssembly(
    val recognized: RecognizedRust?,
    val modulePaths: Set<String>,
)

/** Mount each Syn module declaration in its own crate, including private modules outside tests/. */
private class CargoHarnessModuleGraph(
    private val readExistingOrNull: (String) -> String?,
) {
    private data class ModuleDirectory(
        val normal: String,
        val pathAttribute: String,
    )

    private data class ModuleSplice(
        val start: Int,
        val end: Int,
        val source: String,
    )

    private val activeFiles = linkedSetOf<String>()
    private val modulePaths = linkedSetOf<String>()

    fun assemble(entryPath: String, entry: RecognizedRust, profile: CfgTargetProfile): CargoHarnessModuleAssembly {
        val previous = TranslationSession.cfgTargetProfile
        TranslationSession.cfgTargetProfile = profile
        return try {
            val entryParent = cargoHarnessParentPath(entryPath)
            val assembled =
                if (isDocOnlyCfgAttribute(entry.file.attrs)) {
                    null
                } else {
                    readModule(entryPath, entry, ModuleDirectory(entryParent, entryParent)).let(::recognizeRust)
                }
            CargoHarnessModuleAssembly(assembled, modulePaths.toSet())
        } finally {
            TranslationSession.cfgTargetProfile = previous
        }
    }

    private fun readModule(path: String, recognized: RecognizedRust, directory: ModuleDirectory): String {
        require(activeFiles.add(path)) { "Recursive Cargo test module mount at $path, through ${activeFiles.joinToString(" -> ")}" }
        modulePaths += path
        return try {
            if (isDocOnlyCfgAttribute(recognized.file.attrs)) return recognized.source
            val replacements = mutableListOf<ModuleSplice>()
            collectExternalModuleSplices(path, recognized.file.items, directory, replacements)
            buildString {
                var cursor = 0
                for (splice in replacements.sortedBy { it.start }) {
                    check(splice.end == splice.start + 1 && recognized.source.getOrNull(splice.start) == ';') {
                        "Invalid Syn span for a Cargo test module declaration in $path"
                    }
                    append(recognized.source, cursor, splice.start)
                    append("{\n").append(splice.source).append("\n}")
                    cursor = splice.end
                }
                append(recognized.source, cursor, recognized.source.length)
            }
        } finally {
            activeFiles.remove(path)
        }
    }

    private fun collectExternalModuleSplices(
        container: String,
        items: List<Item>,
        directory: ModuleDirectory,
        replacements: MutableList<ModuleSplice>,
    ) {
        for (item in items.filterIsInstance<Item.Mod>()) {
            if (itemHasDocOnlyCfg(item)) continue
            val name = item.ident.toString().removePrefix("r#")
            val override = extractActiveModulePathOverride(item.attrs)
            when (val content = item.content) {
                is ModContent.Inline -> {
                    val next =
                        if (override == null) {
                            cargoHarnessJoinPath(directory.normal, name)
                        } else {
                            cargoHarnessJoinPath(directory.pathAttribute, override)
                        }
                    collectExternalModuleSplices(container, content.items, ModuleDirectory(next, next), replacements)
                }
                is ModContent.Unnamed -> {
                    val candidates =
                        if (override == null) {
                            listOf(cargoHarnessJoinPath(directory.normal, "$name.rs"), cargoHarnessJoinPath(directory.normal, "$name/mod.rs"))
                        } else {
                            listOf(cargoHarnessJoinPath(directory.pathAttribute, override))
                        }
                    val sources = candidates.mapNotNull { path -> readExistingOrNull(path)?.let { path to it } }
                    // An undecided cfg may select a different #[path] after target partitioning.
                    if (sources.isEmpty() && cfgAttrPreferenceScore(item.attrs) < 3 && item.attrs.any { it.path().isIdent("cfg_attr") }) continue
                    require(sources.size == 1) { "Cargo test module '$name' in $container must resolve to one file: ${candidates.joinToString()}" }
                    val (path, source) = sources.single()
                    val parent = cargoHarnessParentPath(path)
                    val childNormal = if (override == null && !path.endsWith("/mod.rs")) cargoHarnessJoinPath(parent, name) else parent
                    val child = readModule(path, recognizeRust(source), ModuleDirectory(childNormal, parent))
                    val span = content.semiToken.span
                    replacements += ModuleSplice(span.startOffset(), span.endExclusiveOffset(), child)
                }
                null -> Unit
            }
        }
    }
}

private fun cargoHarnessParentPath(path: String): String {
    val parent = path.substringBeforeLast('/', missingDelimiterValue = "")
    return when {
        parent.isEmpty() && path.startsWith('/') -> "/"
        parent.length == 2 && parent.endsWith(':') -> "$parent/"
        else -> parent
    }
}

private fun cargoHarnessJoinPath(directory: String, child: String): String =
    normalizeLexicalPath(
        when {
            child.startsWith('/') || child.getOrNull(1) == ':' || directory.isEmpty() -> child
            else -> "$directory/$child"
        },
    )
