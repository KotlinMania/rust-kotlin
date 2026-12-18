package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.ModContent

internal data class SiblingCargoLibraryInfo(
    val manifestRoot: String,
    val libraryCrateAlias: String,
    val libraryEntryPath: String,
)

/** Resolve the sibling library crate for a Rust file outside its library source tree (e.g. tests/, benches/, examples/). */
internal fun findSiblingCargoLibrary(
    inputPath: String,
    readExistingOrNull: (String) -> String?,
): SiblingCargoLibraryInfo? {
    val norm = normalizeLexicalPath(inputPath)
    var directory = cargoHarnessParentPath(norm)
    while (true) {
        val manifest = readExistingOrNull(cargoHarnessJoinPath(directory, "Cargo.toml"))?.let(::parseCargoTomlManifest)
        if (manifest?.packageName != null) {
            val libraryAlias = (manifest.libraryName ?: manifest.packageName).replace('-', '_')
            val libraryEntryPath = cargoHarnessJoinPath(directory, manifest.libraryPath ?: "src/lib.rs")
            if (readExistingOrNull(libraryEntryPath) == null) return null
            val libraryDir = cargoHarnessParentPath(libraryEntryPath)
            if (norm == libraryEntryPath || norm.startsWith("$libraryDir/")) return null
            return SiblingCargoLibraryInfo(directory, libraryAlias, libraryEntryPath)
        }
        val parent = cargoHarnessParentPath(directory)
        if (parent == directory) return null
        directory = parent
    }
}

internal data class CargoIntegrationTestHarness(
    val target: CargoIntegrationTestTarget,
    val manifestRoot: String,
    val entryPath: String,
    val libraryCrateAlias: String,
    val libraryEntryPath: String?,
    /** The directory the package's library is compiled from, whether or not it holds the library's entry file. */
    val librarySourceRoot: String,
    /** The project's packages the target can name through its package's path dependencies. */
    val pathDependencies: List<CargoPathDependencyLibrary> = emptyList(),
)

/** The library of a package that another package of the project depends on by path, under the name it is given there. */
internal data class CargoPathDependencyLibrary(
    val crateAlias: String,
    val manifestRoot: String,
    val libraryEntryPath: String,
)

internal data class CargoIntegrationTestHarnessPlan(
    val ownedInputPaths: Set<String>,
    val variants: List<CargoIntegrationTestVariant>,
    /** Each test target or test function the plan leaves out, with the predicate that excluded it. */
    val omissions: List<String> = emptyList(),
)

internal data class CargoIntegrationTestVariant(
    val partition: CfgSourcePartition,
    val profile: CfgTargetProfile,
    internal val recognized: RecognizedRust,
)

/**
 * The Cargo test targets among [inputPaths], by Cargo's rule: each `[[test]]` table of the package's manifest, and,
 * unless the manifest sets `autotests = false`, each `tests/<name>.rs` and `tests/<name>/main.rs` that no `[[test]]`
 * table claims by name or by path.
 *
 * The targets are read from the manifest the author wrote. `cargo package` rewrites `Cargo.toml` for the archive it
 * uploads, with `autotests = false` and a `[[test]]` table for each test file the archive holds, and keeps the author's
 * manifest beside it as `Cargo.toml.orig`. A test file brought in from the upstream repository is a target of that
 * manifest alone. A manifest with no such copy beside it was never packaged and is the author's own.
 */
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
        val libraryPath = cargoHarnessJoinPath(directory, manifest.libraryPath ?: "src/lib.rs")
        val libraryEntryPath = libraryPath.takeIf { it in inputs || readExistingOrNull(it) != null }
        val pathDependencies = cargoPathDependencyLibraries(directory, manifest, readExistingOrNull)
        val authored =
            readExistingOrNull(cargoHarnessJoinPath(directory, "Cargo.toml.orig"))?.let(::parseCargoTomlManifest) ?: manifest
        val declared =
            authored.integrationTestTargets.map { target ->
                val candidates = target.path?.let(::listOf) ?: listOf("tests/${target.name}.rs", "tests/${target.name}/main.rs")
                target to candidates.map { cargoHarnessJoinPath(directory, it) }
            }
        val declaredNames = declared.mapTo(hashSetOf()) { (target, _) -> target.name }
        val declaredPaths = declared.flatMapTo(hashSetOf()) { (_, paths) -> paths }
        val testsDirectory = cargoHarnessJoinPath(directory, "tests")
        val inferred =
            if (authored.autoDiscoversTests) {
                packageInputs.mapNotNull { input ->
                    val name = cargoInferredTestTargetName(input, testsDirectory) ?: return@mapNotNull null
                    if (name in declaredNames || input in declaredPaths) return@mapNotNull null
                    CargoIntegrationTestTarget(name) to listOf(input)
                }
            } else {
                emptyList()
            }
        (declared + inferred).filter { (target, _) -> target.harness }.mapNotNull { (target, paths) ->
            val entry = paths.singleOrNull { it in packageInputs } ?: return@mapNotNull null
            CargoIntegrationTestHarness(
                target,
                directory,
                entry,
                libraryAlias,
                libraryEntryPath,
                cargoHarnessParentPath(libraryPath),
                pathDependencies,
            )
        }
    }
}

/**
 * The libraries a test target of the package in [directory] can name through path dependencies: the package's
 * `[dependencies]` and `[dev-dependencies]`, and the `[dependencies]` of each library so reached. A library that
 * re-exports one of its dependencies by name (`pub use h2;`) puts that name in scope where it is glob-imported, so
 * the indirect ones resolve under their own names as well. A name declared nearer the package wins.
 */
private fun cargoPathDependencyLibraries(
    directory: String,
    manifest: CargoManifestInfo,
    readExistingOrNull: (String) -> String?,
): List<CargoPathDependencyLibrary> {
    val found = linkedMapOf<String, CargoPathDependencyLibrary>()
    val visited = hashSetOf(directory)
    val pending = ArrayDeque(listOf(Triple(directory, manifest, setOf(CargoDepSection.MAIN, CargoDepSection.DEV))))
    while (pending.isNotEmpty()) {
        val (packageDirectory, packageManifest, sections) = pending.removeFirst()
        for (dependency in packageManifest.dependencies) {
            if (dependency.section !in sections) continue
            val path = dependency.localPaths.singleOrNull() ?: continue
            val dependencyDirectory = normalizeLexicalPath(cargoHarnessJoinPath(packageDirectory, path))
            val dependencyManifest =
                readExistingOrNull(cargoHarnessJoinPath(dependencyDirectory, "Cargo.toml"))?.let(::parseCargoTomlManifest) ?: continue
            if (dependencyManifest.packageName != dependency.packageName) continue
            val entry = cargoHarnessJoinPath(dependencyDirectory, dependencyManifest.libraryPath ?: "src/lib.rs")
            if (readExistingOrNull(entry) == null) continue
            if (dependencyDirectory != directory && dependency.rustAlias !in found) {
                found[dependency.rustAlias] = CargoPathDependencyLibrary(dependency.rustAlias, dependencyDirectory, entry)
            }
            if (visited.add(dependencyDirectory)) {
                pending.addLast(Triple(dependencyDirectory, dependencyManifest, setOf(CargoDepSection.MAIN)))
            }
        }
    }
    return found.values.toList()
}

/** The name Cargo gives the test target it infers from [path]: `tests/<name>.rs` or `tests/<name>/main.rs`. */
private fun cargoInferredTestTargetName(path: String, testsDirectory: String): String? {
    if (!path.startsWith("$testsDirectory/")) return null
    val segments = path.removePrefix("$testsDirectory/").split('/')
    return when {
        segments.size == 1 && segments[0].endsWith(".rs") -> segments[0].removeSuffix(".rs")
        segments.size == 2 && segments[1] == "main.rs" -> segments[0]
        else -> null
    }
}

internal fun planCargoIntegrationTestHarness(
    harness: CargoIntegrationTestHarness,
    baseProfile: CfgTargetProfile,
    partitionDirOverrides: Map<String, Pair<String, String>>,
    partitionTargets: Boolean,
    readExistingOrNull: (String) -> String?,
    crateMacroProviderSources: Map<String, List<String>> = emptyMap(),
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
        return CargoIntegrationTestHarnessPlan(
            ownedPaths,
            emptyList(),
            listOf("the test target requires features ${requiredFeatures.joinToString()}, which the selected features leave out"),
        )
    }
    val testsDirectory = cargoHarnessJoinPath(harness.manifestRoot, "tests")
    val byProfile = mutableMapOf<CfgTargetProfile, CargoHarnessModuleAssembly>()
    val macroDefs = collectCrateMacroDefinitions(emptyList(), emptyList(), crateMacroProviderSources)
    val entry = recognizeRust(requireNotNull(readExistingOrNull(harness.entryPath)) { "Cargo test entry ${harness.entryPath} is missing" })
    fun assemble(profile: CfgTargetProfile): RecognizedRust? =
        byProfile
            .getOrPut(profile) {
                val assembly = CargoHarnessModuleGraph(readExistingOrNull).assemble(harness.entryPath, entry, profile)
                ownedPaths += assembly.modulePaths.filter { it.startsWith("$testsDirectory/") }
                val expanded =
                    assembly.recognized?.let { recognized ->
                        val previous = TranslationSession.cfgTargetProfile
                        TranslationSession.cfgTargetProfile = profile
                        try {
                            recognized.copy(file = expandFileMacroRules(recognized.file, macroDefs).file)
                        } finally {
                            TranslationSession.cfgTargetProfile = previous
                        }
                    }
                assembly.copy(recognized = expanded)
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
    val omissions = mutableListOf<String>()
    val crateCfg = cargoHarnessCfgText(entry.file.attrs)
    if (rootPartitions.isEmpty()) omissions += "no supported target satisfies $crateCfg"
    val testsByPartition = linkedMapOf<CfgSourcePartition, MutableSet<List<String>>>()
    val fallbackMacrosByPartition = linkedMapOf<CfgSourcePartition, MutableSet<List<String>>>()
    val featureNames = linkedSetOf<String>()
    val testCfgByKey = linkedMapOf<List<String>, String>()
    for (rootPartition in rootPartitions) {
        val moduleProfile = testProfile.forPartitionWithOpenFeatures(rootPartition)
        val unit = assemble(moduleProfile)
        if (unit == null) {
            omissions += "$crateCfg is false for ${rootPartition.testRoot}"
            continue
        }
        fun recordPartitions(
            target: MutableMap<CfgSourcePartition, MutableSet<List<String>>>,
            itemAttributes: List<Attribute>,
            bodyCfgAttributes: List<Attribute>,
            key: List<String>,
        ) {
            val partitions =
                if (partitionTargets) {
                    cargoHarnessTestCfgPartitions(
                        itemAttributes,
                        bodyCfgAttributes,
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
                target.getOrPut(partition) { linkedSetOf() } += key
            }
        }
        fun scan(items: List<Item>, path: List<String>, attributes: List<Attribute>) {
            for ((index, item) in items.withIndex()) {
                val itemAttributes = attributes + item.attributes
                val testKey =
                    if (item is Item.Fn && item.isCargoHarnessTest()) {
                        path +
                            item.sig.ident
                                .toString()
                                .removePrefix("r#")
                    } else {
                        null
                    }
                if (testKey != null) testCfgByKey.getOrPut(testKey) { cargoHarnessCfgText(itemAttributes) }
                if (isDocOnlyCfgAttribute(itemAttributes)) continue
                val inline = (item as? Item.Mod)?.content as? ModContent.Inline
                if (item is Item.Mod && inline != null) {
                    scan(inline.items, path + item.ident.toString().removePrefix("r#"), itemAttributes)
                } else if (item is Item.Fn && testKey != null) {
                    recordPartitions(
                        testsByPartition,
                        itemAttributes,
                        item.inlineTestBodyCfgAttributes(),
                        testKey,
                    )
                } else if (item is Item.Macro && !item.mac.path.isIdent("macro_rules")) {
                    val macroKey = path + "#macro#$index"
                    if (item.isCargoHarnessTestMacro()) {
                        recordPartitions(testsByPartition, itemAttributes, emptyList(), macroKey)
                    } else {
                        recordPartitions(fallbackMacrosByPartition, itemAttributes, emptyList(), macroKey)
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
    val plannedTests = testsByPartition.values.flatMapTo(hashSetOf()) { it }
    for ((key, cfg) in testCfgByKey) {
        if (key !in plannedTests) omissions += "test ${key.joinToString("::")}: no supported source set satisfies $cfg"
    }
    val effectiveTestsByPartition =
        if (testsByPartition.isNotEmpty()) testsByPartition else fallbackMacrosByPartition
    val variants = mutableListOf<CargoIntegrationTestVariant>()
    for ((partition, tests) in effectiveTestsByPartition) {
        val profile = testProfile.forPartition(partition, featureNames)
        val unit = assemble(profile)
        if (unit == null) {
            omissions += "${tests.size} test(s) planned for ${partition.testRoot}: $crateCfg is false there"
            continue
        }
        val items = selectCargoHarnessTests(unit.file.items, emptyList(), tests)
        variants += CargoIntegrationTestVariant(partition, profile, unit.copy(file = unit.file.copy(items = items)))
    }
    if (variants.isEmpty() && omissions.isEmpty()) omissions += "it holds no test function and no macro invocation"
    return CargoIntegrationTestHarnessPlan(ownedPaths, variants, omissions)
}

/** The `cfg` predicates among [attributes], as written, for a line that says why a test is left out. */
internal fun cargoHarnessCfgText(attributes: List<Attribute>): String =
    attributes
        .mapNotNull { attribute ->
            val meta = attribute.meta as? Meta.List ?: return@mapNotNull null
            if (meta.path.isIdent("cfg")) "cfg(${meta.tokens.clone()})" else null
        }.joinToString(" and ")
        .ifEmpty { "its cfg" }

private val CARGO_HARNESS_TEST_ATTR_NAMES: Set<String> =
    setOf("test", "wasm_bindgen_test", "test_case", "rstest", "quickcheck")

private fun Item.Fn.isCargoHarnessTest(): Boolean =
    attrs.any { it.path().lastCleanIdent() in CARGO_HARNESS_TEST_ATTR_NAMES }

private fun Item.Macro.isCargoHarnessTestMacro(): Boolean =
    tokenStreamContainsIdent(mac.tokens, "fn")

private fun tokenStreamContainsIdent(stream: TokenStream, target: String): Boolean {
    for (tree in stream.clone().toList()) {
        when (tree) {
            is TokenTree.Ident -> if (tree.toString() == target) return true
            is TokenTree.Group -> if (tokenStreamContainsIdent(tree.value.stream(), target)) return true
            else -> Unit
        }
    }
    return false
}

private fun selectCargoHarnessTests(items: List<Item>, path: List<String>, tests: Set<List<String>>): List<Item> =
    items.mapIndexedNotNull { index, item ->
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
            item is Item.Macro &&
                !item.mac.path.isIdent("macro_rules") &&
                item.isCargoHarnessTestMacro() &&
                path + "#macro#$index" !in tests -> null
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
    if (segments.first() == "crate" && headerContext.isCargoTestOfLibrary) return null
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

internal fun cargoHarnessParentPath(path: String): String {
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
