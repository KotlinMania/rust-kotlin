package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.readString
import io.github.kotlinmania.io.files.Path as KmPath

public data class RustKotlinProperties(
    public val projectGroup: String? = null,
    public val projectNamespace: String? = null,
    public val projectName: String? = null,
    public val crateNamespaces: Map<String, String> = emptyMap(),
    public val projectFfiName: String? = null,
    public val rawAbi: Boolean = false,
    public val finalStructs: Boolean = false,
    public val partitionDirs: Map<String, Pair<String, String>> = emptyMap(),
) {
    public constructor(
        projectGroup: String?,
        projectNamespace: String?,
        projectName: String?,
        crateNamespaces: Map<String, String>,
        projectFfiName: String? = null,
    ) : this(
        projectGroup = projectGroup,
        projectNamespace = projectNamespace,
        projectName = projectName,
        crateNamespaces = crateNamespaces,
        projectFfiName = projectFfiName,
        rawAbi = false,
        finalStructs = false,
        partitionDirs = emptyMap(),
    )

    public constructor(
        projectGroup: String?,
        projectNamespace: String?,
        projectName: String?,
        crateNamespaces: Map<String, String>,
        projectFfiName: String?,
        rawAbi: Boolean,
        finalStructs: Boolean,
    ) : this(
        projectGroup = projectGroup,
        projectNamespace = projectNamespace,
        projectName = projectName,
        crateNamespaces = crateNamespaces,
        projectFfiName = projectFfiName,
        rawAbi = rawAbi,
        finalStructs = finalStructs,
        partitionDirs = emptyMap(),
    )
}

public data class FolderPackageProperties(
    public val packageName: String? = null,
    public val projectGroup: String? = null,
    public val projectNamespace: String? = null,
    public val crateNamespaces: Map<String, String> = emptyMap(),
)

internal fun parsePropertiesMap(content: String): Pair<Map<String, String>, String?> {
    val map = linkedMapOf<String, String>()
    var bareLine: String? = null
    for (rawLine in content.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) continue
        val sepIdx = line.indexOfFirst { it == '=' || it == ':' }
        if (sepIdx <= 0) {
            if (bareLine == null && line.all { it.isLetterOrDigit() || it == '.' || it == '_' }) {
                bareLine = line
            }
            continue
        }
        val key = line.substring(0, sepIdx).trim()
        val value = line.substring(sepIdx + 1).trim()
        if (key.isNotEmpty()) {
            map[key] = value
        }
    }
    return map to bareLine
}

private fun Map<String, String>.firstNonEmpty(vararg keys: String): String? =
    keys.firstNotNullOfOrNull { get(it)?.takeIf(String::isNotEmpty) }

private fun extractCrateNamespaceOverrides(map: Map<String, String>): Map<String, String> {
    val overrides = linkedMapOf<String, String>()
    for ((key, value) in map) {
        if (value.isEmpty()) continue
        val rawCrate =
            when {
                key.startsWith("crate.") -> key.removePrefix("crate.")
                key.startsWith("namespace.") -> key.removePrefix("namespace.")
                key.endsWith(".namespace") && key != "project.namespace" -> key.removeSuffix(".namespace")
                else -> null
            }
        val trimmedCrate = rawCrate?.trim()
        if (!trimmedCrate.isNullOrEmpty()) {
            overrides[rustModuleIdentToKotlin(trimmedCrate)] = value
        }
    }
    return overrides
}

private fun extractPartitionDirOverrides(map: Map<String, String>): Map<String, Pair<String, String>> {
    val overrides = linkedMapOf<String, Pair<String, String>>()
    for ((rawKey, rawValue) in map) {
        val trimmedValue = rawValue.trim()
        if (trimmedValue.isEmpty()) continue
        val normalizedKey =
            when {
                rawKey == "partition.feature.default" -> "feature.default"
                rawKey.startsWith("partition.feature.") -> {
                    val featSlug =
                        rawKey
                            .removePrefix("partition.feature.")
                            .trim()
                            .lowercase()
                            .replace('_', '-')
                    if (featSlug.isEmpty()) null else "feature.$featSlug"
                }
                rawKey.startsWith("partition.target.") -> {
                    val targetName = rawKey.removePrefix("partition.target.").trim().lowercase()
                    if (targetName.isEmpty()) null else "target.$targetName"
                }
                else -> null
            } ?: continue
        val sep = trimmedValue.indexOf('|')
        val pair =
            if (sep >= 0) {
                trimmedValue.substring(0, sep).trim().trim('/') to
                    trimmedValue.substring(sep + 1).trim().trim('/')
            } else {
                val cleanBase = trimmedValue.trimEnd('/')
                if (normalizedKey == "feature.default") {
                    "$cleanBase/{camel}Main" to "$cleanBase/{camel}Test"
                } else {
                    val stemSlug = normalizedKey.substringAfter('.')
                    val stem =
                        stemSlug
                            .split('-')
                            .filter { it.isNotEmpty() }
                            .mapIndexed { idx, part ->
                                if (idx == 0) part else part.replaceFirstChar { it.uppercase() }
                            }.joinToString("")
                            .ifEmpty { stemSlug }
                    "$cleanBase/${stem}Main" to "$cleanBase/${stem}Test"
                }
            }
        overrides[normalizedKey] = pair
    }
    return overrides
}

private fun parseRustKotlinPropertiesFromMap(
    map: Map<String, String>,
    preserveExplicitFfiName: Boolean = false,
): RustKotlinProperties {
    val group = map.firstNonEmpty("project.group", "group")
    val name = map.firstNonEmpty("project.name", "name")
    val explicitNamespace = map.firstNonEmpty("project.namespace", "namespace")
    val derivedNamespace =
        if (explicitNamespace == null && group != null && name != null) {
            val crateSegment = rustModuleIdentToKotlin(name.removeSuffix("-kotlin"))
            if (crateSegment.isNotEmpty()) "${group.removeSuffix(".")}.$crateSegment" else group
        } else {
            explicitNamespace
        }
    val normNs = derivedNamespace?.trim()?.removeSuffix(".")
    val isSelfRustLang =
        name == "rust-lang-kotlin" ||
            normNs == "io.github.kotlinmania.rustlang" ||
            normNs?.startsWith("io.github.kotlinmania.rustlang.") == true
    val explicitCrateOverrides = extractCrateNamespaceOverrides(map)
    val mergedCrateNamespaces =
        if (isSelfRustLang) {
            explicitCrateOverrides
        } else {
            buildMap {
                put("core", CoreIntrinsicLowering.DEFAULT_CORE_NAMESPACE)
                put("alloc", CoreIntrinsicLowering.DEFAULT_ALLOC_NAMESPACE)
                put("std", CoreIntrinsicLowering.DEFAULT_STD_NAMESPACE)
                putAll(explicitCrateOverrides)
            }
        }
    val rawFfiName = map.firstNonEmpty("project.ffi.name")
    val anyFfiEnabled =
        listOf("project.ffi.native", "project.ffi.jvm", "project.ffi.napi").any { key ->
            map[key]?.equals("true", ignoreCase = true) == true
        }
    val isTemplateFfiPlaceholder =
        !preserveExplicitFfiName &&
            rawFfiName == "Ffi" &&
            !anyFfiEnabled &&
            name != "template"
    return RustKotlinProperties(
        projectGroup = group,
        projectNamespace = derivedNamespace,
        projectName = name,
        crateNamespaces = mergedCrateNamespaces,
        projectFfiName = if (isTemplateFfiPlaceholder) null else rawFfiName,
        rawAbi = map.firstNonEmpty("project.rawAbi", "rawAbi")?.equals("true", ignoreCase = true) == true,
        finalStructs = map.firstNonEmpty("project.finalStructs", "finalStructs")?.equals("true", ignoreCase = true) == true,
        partitionDirs = extractPartitionDirOverrides(map),
    )
}

internal fun parseMergedRustKotlinProperties(
    gradlePropsContent: String?,
    rustKotlinPropsContent: String?,
): RustKotlinProperties? {
    if (gradlePropsContent == null && rustKotlinPropsContent == null) return null
    if (gradlePropsContent == null) {
        return parseRustKotlinProperties(requireNotNull(rustKotlinPropsContent))
    }
    if (rustKotlinPropsContent == null) {
        return parseRustKotlinProperties(gradlePropsContent)
    }
    val (baseMap, _) = parsePropertiesMap(gradlePropsContent)
    val (overlayMap, _) = parsePropertiesMap(rustKotlinPropsContent)
    val merged = LinkedHashMap(baseMap)
    for ((key, value) in overlayMap) {
        if (value.isNotEmpty()) {
            merged[key] = value
        }
    }
    val overlaySetsFfiName = !overlayMap["project.ffi.name"].isNullOrEmpty()
    return parseRustKotlinPropertiesFromMap(merged, preserveExplicitFfiName = overlaySetsFfiName)
}

public fun parseRustKotlinProperties(content: String): RustKotlinProperties {
    val (map, _) = parsePropertiesMap(content)
    return parseRustKotlinPropertiesFromMap(map)
}

public fun parsePackageProperties(content: String): FolderPackageProperties {
    val (map, bareLine) = parsePropertiesMap(content)
    return FolderPackageProperties(
        packageName = map.firstNonEmpty("package", "package.name", "namespace", "project.namespace") ?: bareLine,
        projectGroup = map.firstNonEmpty("project.group", "group"),
        projectNamespace = map.firstNonEmpty("project.namespace", "namespace"),
        crateNamespaces = extractCrateNamespaceOverrides(map),
    )
}

internal fun readKmFileText(path: KmPath): String =
    SystemFileSystem.source(path).buffered().use { it.readString() }

internal fun isKmRegularFile(path: KmPath): Boolean =
    SystemFileSystem.metadataOrNull(path)?.isRegularFile == true

internal fun isKmDirectory(path: KmPath): Boolean =
    SystemFileSystem.metadataOrNull(path)?.isDirectory == true

/**
 * Abstract filesystem/VFS navigator unifying upward project/package property resolution,
 * crate `src/` root discovery, flat-file module enumeration, and `macro_rules!` / `#[macro_use]`
 * companion source collection across KMP `KmPath` disk trees and IntelliJ `VirtualFile` trees.
 */
public abstract class CrateFileTreeNavigator<Node : Any> {
    protected abstract fun parentOf(node: Node): Node?

    protected abstract fun childNamed(dir: Node, name: String): Node?

    protected abstract fun childrenOf(dir: Node): List<Node>

    protected abstract fun nameOf(node: Node): String

    protected abstract fun pathKey(node: Node): String

    protected abstract fun isDirectory(node: Node): Boolean

    protected abstract fun isRegularFile(node: Node): Boolean

    protected abstract fun canonicalize(node: Node): Node

    protected abstract fun readText(file: Node): String

    public fun startingDirectory(startNode: Node?): Node? {
        if (startNode == null) return null
        val resolved = canonicalize(startNode)
        return if (isDirectory(resolved)) resolved else parentOf(resolved)
    }

    public fun findNearestRustKotlinPropertiesNode(startNode: Node?): Node? {
        var current = startingDirectory(startNode)
        while (current != null) {
            val rustKotlinCandidate = childNamed(current, "rustkotlin.properties")
            if (rustKotlinCandidate != null && isRegularFile(rustKotlinCandidate)) {
                return rustKotlinCandidate
            }
            val gradleCandidate = childNamed(current, "gradle.properties")
            if (gradleCandidate != null && isRegularFile(gradleCandidate)) {
                return gradleCandidate
            }
            current = parentOf(current)
        }
        return null
    }

    public fun findNearestRustKotlinProperties(startNode: Node?): RustKotlinProperties? {
        var current = startingDirectory(startNode)
        while (current != null) {
            val gradleCandidate = childNamed(current, "gradle.properties")?.takeIf(::isRegularFile)
            val rustKotlinCandidate = childNamed(current, "rustkotlin.properties")?.takeIf(::isRegularFile)
            if (gradleCandidate != null || rustKotlinCandidate != null) {
                return parseMergedRustKotlinProperties(
                    gradlePropsContent = gradleCandidate?.let(::readText),
                    rustKotlinPropsContent = rustKotlinCandidate?.let(::readText),
                )
            }
            current = parentOf(current)
        }
        return null
    }

    public fun resolveLayeredPackageProperties(startNode: Node?): FolderPackageProperties? {
        var current: Node? = startingDirectory(startNode) ?: return null
        val traversedDirs = mutableListOf<String>()
        val foundLayers = mutableListOf<Pair<FolderPackageProperties, List<String>>>()

        while (current != null) {
            val pkgCandidate = childNamed(current, "package.properties")
            if (pkgCandidate != null && isRegularFile(pkgCandidate)) {
                val parsed = parsePackageProperties(readText(pkgCandidate))
                foundLayers += parsed to traversedDirs.reversed()
            }
            val rustKotlinCandidate = childNamed(current, "rustkotlin.properties")
            val gradleCandidate = childNamed(current, "gradle.properties")
            if ((rustKotlinCandidate != null && isRegularFile(rustKotlinCandidate)) ||
                (gradleCandidate != null && isRegularFile(gradleCandidate))
            ) {
                break
            }
            val dirName = nameOf(current)
            if (dirName.isNotEmpty()) {
                traversedDirs += dirName
            }
            current = parentOf(current)
        }

        if (foundLayers.isEmpty()) return null

        var resolvedPackage: String? = null
        var resolvedGroup: String? = null
        var resolvedNamespace: String? = null
        val mergedCrateNamespaces = linkedMapOf<String, String>()

        // Merge from outermost ancestor to innermost folder so closer package.properties win
        for ((layer, relativeSubdirs) in foundLayers.asReversed()) {
            if (layer.projectGroup != null) resolvedGroup = layer.projectGroup
            if (layer.projectNamespace != null) resolvedNamespace = layer.projectNamespace
            mergedCrateNamespaces.putAll(layer.crateNamespaces)
            if (layer.packageName != null) {
                val basePkg = layer.packageName.trim().removeSuffix(".")
                val subSuffix =
                    relativeSubdirs
                        .map { rustModuleIdentToKotlin(it) }
                        .filter { it.isNotEmpty() }
                        .joinToString(".")
                resolvedPackage = if (subSuffix.isEmpty()) basePkg else "$basePkg.$subSuffix"
            }
        }

        return FolderPackageProperties(
            packageName = resolvedPackage,
            projectGroup = resolvedGroup,
            projectNamespace = resolvedNamespace,
            crateNamespaces = mergedCrateNamespaces,
        )
    }

    public fun findCrateSrcRootAndAncestors(startDir: Node): Pair<Node, List<Node>> {
        val dirsUpward = mutableListOf<Node>()
        var cur: Node? = startDir
        var crateSrcRoot: Node = startDir
        var depth = 0
        while (cur != null && depth < 12) {
            dirsUpward.add(cur)
            val libRs = childNamed(cur, "lib.rs")
            if ((libRs != null && isRegularFile(libRs)) || nameOf(cur) == "src") {
                crateSrcRoot = cur
                break
            }
            val cargoToml = childNamed(cur, "Cargo.toml")
            if (cargoToml != null && isRegularFile(cargoToml)) {
                break
            }
            cur = parentOf(cur)
            depth++
        }
        val rootIdx = dirsUpward.indexOf(crateSrcRoot)
        val ancestorDirs =
            if (rootIdx >= 0) {
                dirsUpward.take(rootIdx + 1).reversed()
            } else {
                listOf(startDir)
            }
        return crateSrcRoot to ancestorDirs
    }

    public fun discoverFlatFileModulesInRoot(crateSrcRoot: Node): Set<String> {
        val flatModules = linkedSetOf<String>()
        for (entry in childrenOf(crateSrcRoot)) {
            if (!isRegularFile(entry)) continue
            val fileName = nameOf(entry)
            if (!fileName.endsWith(".rs")) continue
            val stem = fileName.removeSuffix(".rs")
            if (stem == "lib" || stem == "mod" || stem == "main" || stem == "build") continue
            val siblingDir = childNamed(crateSrcRoot, stem)
            if (siblingDir == null || !isDirectory(siblingDir)) {
                flatModules += stem
            }
        }
        val preludeDir = childNamed(crateSrcRoot, "prelude")
        if (preludeDir == null || !isDirectory(preludeDir)) {
            flatModules += "prelude"
        }
        return flatModules
    }

    private fun addMacroSourceFile(
        candidate: Node?,
        visitedPaths: MutableSet<String>,
        entries: MutableList<Pair<String, String>>,
    ) {
        if (candidate == null || !isRegularFile(candidate)) return
        val resolvedCandidate = canonicalize(candidate)
        val resolvedKey = pathKey(resolvedCandidate)
        if (!visitedPaths.add(resolvedKey)) return
        val text = readText(resolvedCandidate)
        if (text.contains("macro_rules") || text.contains("macro ")) {
            entries.add(resolvedKey to text)
        }
        if (text.contains("macro_use")) {
            addMacroUseModuleSources(text, directoryOfDeclaredModules(resolvedCandidate) ?: return, visitedPaths, entries)
        }
    }

    /** The directory of the modules [rustFile] declares: beside `lib.rs` and `mod.rs`, in `name/` for `name.rs`. */
    private fun directoryOfDeclaredModules(rustFile: Node): Node? {
        val parent = parentOf(rustFile) ?: return null
        val fileName = nameOf(rustFile)
        val declaresModulesBesideItself =
            fileName in setOf("lib.rs", "main.rs", "mod.rs") || nameOf(parent) in CARGO_TARGET_ROOT_DIRECTORY_NAMES
        return if (declaresModulesBesideItself) parent else childNamed(parent, fileName.removeSuffix(".rs"))
    }

    private fun addMacroUseModuleSources(
        declaringSource: String,
        moduleDir: Node,
        visitedPaths: MutableSet<String>,
        entries: MutableList<Pair<String, String>>,
    ) {
        for (modName in extractMacroUseModuleNames(declaringSource)) {
            addMacroSourceFile(childNamed(moduleDir, "$modName.rs"), visitedPaths, entries)
            addMacroSourceFile(childNamed(moduleDir, modName)?.let { childNamed(it, "mod.rs") }, visitedPaths, entries)
        }
    }

    public fun collectMacroSourceEntries(inputDir: Node): List<Pair<String, String>> {
        val (crateSrcRoot, ancestorDirs) = findCrateSrcRootAndAncestors(inputDir)
        val visitedPaths = linkedSetOf<String>()
        val entries = mutableListOf<Pair<String, String>>()
        addMacroSourceFile(childNamed(crateSrcRoot, "lib.rs"), visitedPaths, entries)
        addMacroSourceFile(childNamed(crateSrcRoot, "macros.rs"), visitedPaths, entries)
        for (dir in ancestorDirs) {
            addMacroSourceFile(childNamed(dir, "mod.rs"), visitedPaths, entries)
            addMacroSourceFile(childNamed(dir, "macros.rs"), visitedPaths, entries)
            addModuleFileBesideDirectory(dir, visitedPaths, entries)
        }
        return entries
    }

    /**
     * A module written as `gcm.rs` beside the directory `gcm/` declares that directory's modules. Its own macros,
     * and those of the modules it declares with `#[macro_use]`, are in scope in the files of the directory.
     */
    private fun addModuleFileBesideDirectory(
        dir: Node,
        visitedPaths: MutableSet<String>,
        entries: MutableList<Pair<String, String>>,
    ) {
        val parent = parentOf(dir) ?: return
        val moduleFile = childNamed(parent, "${nameOf(dir)}.rs")?.takeIf(::isRegularFile) ?: return
        val resolvedFile = canonicalize(moduleFile)
        val resolvedKey = pathKey(resolvedFile)
        if (!visitedPaths.add(resolvedKey)) return
        val text = readText(resolvedFile)
        if (text.contains("macro_rules") || text.contains("macro ")) {
            entries.add(resolvedKey to text)
        }
        if (text.contains("macro_use")) {
            addMacroUseModuleSources(text, dir, visitedPaths, entries)
        }
    }

    /**
     * The sources of the modules [rustFile] itself declares with `#[macro_use]`. Their macros are in scope in
     * the rest of that file, whether it is a crate root (`tests/integration.rs` with `#[macro_use] mod support;`)
     * or a module inside one.
     */
    public fun collectOwnMacroUseSourceEntries(rustFile: Node): List<Pair<String, String>> {
        if (!isRegularFile(rustFile)) return emptyList()
        val resolvedFile = canonicalize(rustFile)
        val text = readText(resolvedFile)
        if (!text.contains("macro_use")) return emptyList()
        val moduleDir = directoryOfDeclaredModules(resolvedFile) ?: return emptyList()
        val visitedPaths = linkedSetOf(pathKey(resolvedFile))
        val entries = mutableListOf<Pair<String, String>>()
        addMacroUseModuleSources(text, moduleDir, visitedPaths, entries)
        return entries
    }

    public fun discoverMacroSourcesForFile(rustFile: Node): List<String> {
        if (!isRegularFile(rustFile)) return emptyList()
        val resolvedFile = canonicalize(rustFile)
        val inputDir = parentOf(resolvedFile) ?: return emptyList()
        val selfKey = pathKey(resolvedFile)
        val crateEntries = collectMacroSourceEntries(inputDir).filter { (key, _) -> key != selfKey }
        val crateKeys = crateEntries.mapTo(hashSetOf()) { it.first }
        val ownEntries = collectOwnMacroUseSourceEntries(resolvedFile).filter { (key, _) -> key !in crateKeys }
        return (crateEntries + ownEntries).map { it.second }
    }

    internal fun collectQualifiedExportSources(crateSrcRoot: Node): List<Pair<String, String>> {
        val root = childNamed(crateSrcRoot, "lib.rs")?.takeIf(::isRegularFile) ?: return emptyList()
        val visited = linkedSetOf<String>()
        val results = mutableListOf<Pair<String, String>>()
        val queue = ArrayDeque<Pair<Node, String>>()
        val rootCanon = canonicalize(root)
        visited.add(pathKey(rootCanon))
        queue.add(rootCanon to readText(rootCanon))

        while (queue.isNotEmpty()) {
            val (fileNode, text) = queue.removeFirst()
            if ("macro_export" in text) {
                results += pathKey(fileNode) to text
            }
            val fileName = nameOf(fileNode)
            val parentDir = parentOf(fileNode) ?: continue
            val searchDir =
                if (fileName == "lib.rs" || fileName == "mod.rs") {
                    parentDir
                } else {
                    childNamed(parentDir, fileName.removeSuffix(".rs"))?.takeIf(::isDirectory) ?: continue
                }
            val childMods =
                (extractOrdinaryExternalModuleNames(text) + extractMacroUseModuleNames(text)).distinct()
            for (mod in childMods) {
                val flat = childNamed(searchDir, "$mod.rs")?.takeIf(::isRegularFile)
                val nested = childNamed(searchDir, mod)?.let { childNamed(it, "mod.rs") }?.takeIf(::isRegularFile)
                val childFile =
                    when {
                        flat != null && nested == null -> flat
                        flat == null && nested != null -> nested
                        else -> continue
                    }
                val childCanon = canonicalize(childFile)
                if (!visited.add(pathKey(childCanon))) continue
                queue.add(childCanon to readText(childCanon))
            }
        }
        return results
    }
}

internal object KmPathFileTreeNavigator : CrateFileTreeNavigator<KmPath>() {
    override fun parentOf(node: KmPath): KmPath? = node.parent

    override fun childNamed(dir: KmPath, name: String): KmPath = KmPath(dir, name)

    override fun childrenOf(dir: KmPath): List<KmPath> = SystemFileSystem.list(dir).toList()

    override fun nameOf(node: KmPath): String = node.name

    override fun pathKey(node: KmPath): String = node.toString()

    override fun isDirectory(node: KmPath): Boolean = isKmDirectory(node)

    override fun isRegularFile(node: KmPath): Boolean = isKmRegularFile(node)

    override fun canonicalize(node: KmPath): KmPath =
        if (SystemFileSystem.exists(node)) SystemFileSystem.resolve(node) else node

    override fun readText(file: KmPath): String = readKmFileText(file)

    fun resolveCrateSrcRootFromDisk(
        inputPath: String?,
        sourceRoot: String? = null,
    ): KmPath? {
        val candidate =
            when {
                !sourceRoot.isNullOrBlank() -> KmPath(sourceRoot)
                !inputPath.isNullOrBlank() -> {
                    val rawFile = KmPath(inputPath)
                    if (!isKmRegularFile(rawFile)) return null
                    val parentDir = canonicalize(rawFile).parent ?: return null
                    findCrateSrcRootAndAncestors(parentDir).first
                }
                else -> null
            } ?: return null
        return if (isKmDirectory(candidate)) canonicalize(candidate) else null
    }
}

public fun findNearestRustKotlinProperties(startPath: String?): RustKotlinProperties? =
    KmPathFileTreeNavigator.findNearestRustKotlinProperties(
        startPath?.takeIf { it.isNotBlank() }?.let(::KmPath),
    )

public fun findNearestPackageProperties(startPath: String?): FolderPackageProperties? =
    KmPathFileTreeNavigator.resolveLayeredPackageProperties(
        startPath?.takeIf { it.isNotBlank() }?.let(::KmPath),
    )

public data class CrossFileTraitImplSpec(
    public val ownerSimpleName: String,
    public val ownerSubpkg: String,
    public val traitSimpleName: String,
    public val traitSubpkg: String,
    public val implSubpkg: String,
)

public data class CrateDerefTargetSpec(
    public val ownerTypeParams: List<String> = emptyList(),
    public val targetRenderedType: String = "",
)

public data class FnGenericLiftingSpec(
    public val formalTypeParams: List<String>,
    public val liftedAssocs: List<String>,
    public val valueArity: Int,
    public val strippedPointerParamTypeParams: List<Pair<Int, String>> = emptyList(),
    public val prependedOwnerTypeParams: List<String> = emptyList(),
    public val strippedOrphanTypeParams: Set<String> = emptySet(),
)

public class RustPathDependencyAbi internal constructor(
    internal val registryKey: String?,
    internal val traitRegistryKey: String?,
    internal val traitImplAssocTypeTargets: Map<String, Pair<String, String?>>,
    internal val ambiguousSymbols: Set<String>,
    internal val nominalCompanionFromPairs: Set<Pair<String, String>>,
    internal val declaredUnitVariantOwners: Map<String, String>,
    internal val concreteScalarTransparentLayoutOwners: Set<String>,
    internal val publicUseReexports: Map<String, List<String>>,
    internal val rootExternalModuleReexports: Map<String, String>,
    internal val declaredNominalTypes: Set<String>,
    internal val crateUseReexports: Map<String, List<String>>,
    internal val scopedInstanceMethodKeys: Set<String>,
)

public data class FileHeaderContext(
    public val portLintSourcePath: String? = null,
    public val packageName: String? = null,
    public val projectGroup: String? = null,
    public val projectNamespace: String? = null,
    public val crateNamespaces: Map<String, String> = emptyMap(),
    public val projectFfiName: String? = null,
    public val portLintDirective: String = "source",
    public val crateMacroSources: List<String> = emptyList(),
    public val crateFlatFileModules: List<String> = emptyList(),
    public val isDocExample: Boolean = false,
    public val rawAbiMode: Boolean = false,
    public val finalClasses: Boolean = false,
    public val selfCrateAliases: Set<String> = emptySet(),
    public val includedSubdirModuleMap: Map<String, String> = emptyMap(),
    public val rootSelfDirModuleAliases: Set<String> = emptySet(),
    public val rootExternalModuleReexports: Map<String, String> = emptyMap(),
    public val crateTypeAliasDefaults: Map<String, String> = emptyMap(),
    public val crateOptionFnTypes: Set<String> = emptySet(),
    public val crateNumericTypeKinds: Map<String, String> = emptyMap(),
    public val cratePointerTypeAliases: Map<String, String> = emptyMap(),
    public val crateStructFieldTypes: Map<String, String> = emptyMap(),
    public val crateNullableStructFields: Set<String> = emptySet(),
    public val crateFnReturnTypes: Map<String, String> = emptyMap(),
    public val crateSymbolSubpackages: Map<String, List<String>> = emptyMap(),
    public val crateSubpackageRawLeafNames: Map<String, String> = emptyMap(),
    public val crateFlattenedInlineModules: Map<String, String> = emptyMap(),
    public val crateModuleUseAliases: Map<String, Map<String, List<String>>> = emptyMap(),
    public val crateValueParamPackTemplates: Map<String, String> = emptyMap(),
    public val crateValueReturnUnpackTemplates: Map<String, String> = emptyMap(),
    public val crateFnPtrInvokeTemplates: Map<String, String> = emptyMap(),
    public val crateFnParamNumericKinds: Map<String, List<String>> = emptyMap(),
    public val crateFnParamPointerKinds: Map<String, List<String>> = emptyMap(),
    public val crateFnParamSimpleTypes: Map<String, List<String>> = emptyMap(),
    public val cfgTargetProfile: CfgTargetProfile? = null,
    public val isBatchCrateOutput: Boolean = false,
    public val currentRelativeSourceDir: String? = null,
    public val isModuleRootSource: Boolean = false,
    public val moduleDeclaredTypeNames: Set<String> = emptySet(),
    public val moduleDeclaredNominalTypeNames: Set<String> = emptySet(),
    public val crateTraitDefaultlessAssocTypes: Map<String, List<String>> = emptyMap(),
    public val crateTraitResultMethods: Map<String, List<String>> = emptyMap(),
    public val crateSelfParameterizedTraits: Set<String> = emptySet(),
    public val crateTraitSupertraits: Map<String, List<String>> = emptyMap(),
    public val crateTraitAstRegistryKey: String? = null,
    public val crateFnConstParamNames: Map<String, Pair<Int, List<String>>> = emptyMap(),
    public val crateFnConstArrayParamBindings: Map<String, Map<String, Pair<Int, String>>> = emptyMap(),
    public val crateEnumVariantTypeArity: Map<String, Int> = emptyMap(),
    public val crateEnumVariantTupleFieldTypes: Map<String, List<String>> = emptyMap(),
    public val crateUnitEnumVariants: Set<String> = emptySet(),
    public val crateSimpleEnumReprs: Map<String, String> = emptyMap(),
    public val crateTransparentNewtypes: Map<String, String> = emptyMap(),
    /** A transparent newtype over a fixed array of a primitive: scoped name to `field:KotlinArrayType`. */
    public val crateTransparentArrayNewtypes: Map<String, String> = emptyMap(),
    public val crateOpaqueFfiHandleStructs: Set<String> = emptySet(),
    public val crateFnPtrTypeAliases: Set<String> = emptySet(),
    public val scalarChar: Boolean = false,
    public val externalCrateSymbolPackages: Map<String, Map<String, List<String>>> = emptyMap(),
    public val externalCrateTwoFieldResultFns: Set<String> = emptySet(),
    public val externalCrateNullableReturnFns: Set<String> = emptySet(),
    public val externalCrateFnConstParams: Map<String, Pair<Int, List<String>>> = emptyMap(),
    public val externalCrateTupleStructArity: Map<String, Int> = emptyMap(),
    public val externalCrateUnitStructs: Set<String> = emptySet(),
    public val externalEnumVariantTypeArity: Map<String, Int> = emptyMap(),
    public val externalUnitEnumVariants: Set<String> = emptySet(),
    public val externalCompanionExtensionPackages: Map<String, List<String>> = emptyMap(),
    public val externalCrateFnReturnTypes: Map<String, String> = emptyMap(),
    public val externalCrateFnParamSimpleTypes: Map<String, List<String>> = emptyMap(),
    public val externalTraitConstTypes: Map<String, String> = emptyMap(),
    public val externalCrateStructFieldTypes: Map<String, String> = emptyMap(),
    public val externalCrateClassTypeParams: Map<String, List<String>> = emptyMap(),
    public val testClassName: String? = null,
    public val sourceFilePath: String? = null,
    public val rootProjectNamespace: String? = null,
    public val crateExportedMacroSources: List<String> = emptyList(),
    public val crateFnGenericLiftingSpecs: Map<String, FnGenericLiftingSpec> = emptyMap(),
    public val crateCrossFileTraitImpls: Map<String, List<CrossFileTraitImplSpec>> = emptyMap(),
    public val cratePubUseReexports: Map<String, List<String>> = emptyMap(),
    public val cratePubUseGlobs: Map<String, List<List<String>>> = emptyMap(),
    public val crateCompanionExtensionSubpackages: Map<String, List<String>> = emptyMap(),
    public val crateDerefTargetSpecs: Map<String, CrateDerefTargetSpec> = emptyMap(),
    public val crateFromImplPairs: Set<Pair<String, String>> = emptySet(),
    public val cratePointerTraitConstDelegations: Map<String, String> = emptyMap(),
    public val crateInstanceMethodKeys: Set<String> = emptySet(),
    public val crateOwnerImplementedTraits: Map<String, List<String>> = emptyMap(),
    public val crateNonNominalOnlyTraits: Set<String> = emptySet(),
    public val crateOwnerAssocTypeTargets: Map<String, Map<String, Pair<String, String?>>> = emptyMap(),
    public val crateTraitImplAssocTypeTargets: Map<String, Pair<String, String?>> = emptyMap(),
    public val crateBlanketSelfAssocTraits: Set<Pair<String, String>> = emptySet(),
    public val crateStandaloneTraitImplSubpackages: Map<Pair<String, String>, String> = emptyMap(),
    public val crateStandaloneTraitImplReceiverMethods: Set<Triple<String, String, String>> = emptySet(),
    public val crateStructFieldNames: Map<String, List<String>> = emptyMap(),
    public val crateCompanionFnArities: Map<String, Set<Int>> = emptyMap(),
    public val crateFnAstRegistryKey: String? = null,
    public val rustPathDependencyAbis: Map<String, () -> RustPathDependencyAbi> = emptyMap(),
    public val kotlinOutputPath: String? = null,
    public val cratePlatformDispatcherExports: Map<String, String> = emptyMap(),
    public val crateSharedModuleFiles: Set<String> = emptySet(),
    public val crateRustPreludePath: List<String>? = null,
    public val rustStdStaticTraitAbi: (() -> RustPathDependencyAbi)? = null,
    public val hasInlineCargoTestModules: Boolean = false,
    /** Whether `crate` is the library that the integration test is of, as [CargoTestOfLibrary] writes it. */
    public val isCargoTestOfLibrary: Boolean = false,
    public val crateMacroProviderSources: Map<String, List<String>> = emptyMap(),
    public val crateTypeAliasTargetOwners: Map<String, String> = emptyMap(),
    public val crateAssocProjectingTypeAliases: Map<String, String> = emptyMap(),
    public val crateOverriddenTraitMethods: Map<String, Set<String>> = emptyMap(),
    public val crateUnitStructs: Set<String> = emptySet(),
    public val crateOwnerDefaultTypeArgs: Map<String, List<String?>> = emptyMap(),
) {
    public constructor(
        portLintSourcePath: String?,
        packageName: String?,
        projectGroup: String?,
        projectNamespace: String?,
        crateNamespaces: Map<String, String>,
    ) : this(portLintSourcePath, packageName, projectGroup, projectNamespace, crateNamespaces, "source")

    internal fun withExternalCrateAbi(abi: ExternalCrateAbiMetadata): FileHeaderContext =
        copy(
            externalCrateSymbolPackages = abi.symbolPackages,
            externalCrateTwoFieldResultFns = abi.twoFieldResultFns,
            externalCrateNullableReturnFns = abi.nullableReturnFns,
            externalCrateFnConstParams = abi.fnConstParams,
            externalCrateTupleStructArity = abi.tupleStructArity,
            externalCrateUnitStructs = abi.unitStructs,
            externalEnumVariantTypeArity = abi.enumVariantTypeArity,
            externalUnitEnumVariants = abi.unitEnumVariants,
            externalCompanionExtensionPackages = abi.companionExtensionPackages,
            externalCrateFnReturnTypes = abi.fnReturnTypes,
            externalCrateFnParamSimpleTypes = abi.fnParamSimpleTypes,
            externalTraitConstTypes = abi.traitConstTypes,
            externalCrateStructFieldTypes = abi.structFieldTypes,
            externalCrateClassTypeParams = abi.classTypeParams,
        )

    internal fun withCrateMetadata(crateMetadata: CrateRawAbiMetadata): FileHeaderContext =
        copy(
            crateSharedModuleFiles = crateMetadata.sharedInlineModuleRelFiles,
            crateRustPreludePath = crateMetadata.rustPreludePath,
            selfCrateAliases = crateMetadata.selfCrateAliases,
            includedSubdirModuleMap = crateMetadata.includedSubdirModuleMap,
            rootSelfDirModuleAliases = crateMetadata.rootSelfDirModuleAliases,
            rootExternalModuleReexports = crateMetadata.rootExternalModuleReexports,
            crateTypeAliasDefaults = crateMetadata.typeAliasDefaults,
            crateOptionFnTypes = crateMetadata.optionFnTypes,
            crateNumericTypeKinds = crateMetadata.numericTypeKinds,
            cratePointerTypeAliases = crateMetadata.pointerTypeAliases,
            crateStructFieldTypes = crateMetadata.structFieldTypes,
            crateNullableStructFields = crateMetadata.nullableStructFields,
            crateFnReturnTypes = crateMetadata.fnReturnTypes,
            crateSymbolSubpackages = crateMetadata.symbolSubpackages,
            crateSubpackageRawLeafNames = crateMetadata.subpackageRawLeafNames,
            crateFlattenedInlineModules = crateMetadata.flattenedInlineModules,
            crateModuleUseAliases = crateMetadata.moduleUseAliases,
            crateValueParamPackTemplates = crateMetadata.valueParamPackTemplates,
            crateValueReturnUnpackTemplates = crateMetadata.valueReturnUnpackTemplates,
            crateFnPtrInvokeTemplates = crateMetadata.fnPtrInvokeTemplates,
            crateFnParamNumericKinds = crateMetadata.fnParamNumericKinds,
            crateFnParamPointerKinds = crateMetadata.fnParamPointerKinds,
            crateFnParamSimpleTypes = crateMetadata.fnParamSimpleTypes,
            crateTraitDefaultlessAssocTypes = crateMetadata.traitDefaultlessAssocTypes,
            crateTraitResultMethods = crateMetadata.traitResultMethods,
            crateSelfParameterizedTraits = crateMetadata.selfParameterizedTraits,
            crateTraitSupertraits = crateMetadata.traitSupertraits,
            crateTraitAstRegistryKey = crateMetadata.traitAstRegistryKey,
            crateFnConstParamNames = crateMetadata.fnConstParamNames,
            crateFnConstArrayParamBindings = crateMetadata.fnConstArrayParamBindings,
            crateFnGenericLiftingSpecs = crateMetadata.fnGenericLiftingSpecs,
            crateCrossFileTraitImpls = crateMetadata.crossFileTraitImpls,
            cratePubUseReexports = crateMetadata.pubUseReexports,
            cratePubUseGlobs = crateMetadata.pubUseGlobs,
            crateCompanionExtensionSubpackages = crateMetadata.companionExtensionSubpackages,
            crateTypeAliasTargetOwners = crateMetadata.typeAliasTargetOwners,
            crateAssocProjectingTypeAliases = crateMetadata.assocProjectingTypeAliases,
            crateOverriddenTraitMethods = crateMetadata.overriddenTraitMethods,
            crateUnitStructs = crateMetadata.unitStructs,
            crateOwnerDefaultTypeArgs = crateMetadata.ownerDefaultTypeArgs,
            crateDerefTargetSpecs = crateMetadata.derefTargetSpecs,
            crateFromImplPairs = crateMetadata.fromImplPairs,
            cratePointerTraitConstDelegations = crateMetadata.pointerTraitConstDelegations,
            crateInstanceMethodKeys = crateMetadata.instanceMethodKeys,
            crateOwnerImplementedTraits = crateMetadata.ownerImplementedTraits,
            crateNonNominalOnlyTraits = crateMetadata.nonNominalOnlyTraits,
            crateOwnerAssocTypeTargets = crateMetadata.ownerAssocTypeTargets,
            crateTraitImplAssocTypeTargets = crateMetadata.traitImplAssocTypeTargets,
            crateBlanketSelfAssocTraits = crateMetadata.blanketSelfAssocTraits,
            crateStandaloneTraitImplSubpackages = crateMetadata.standaloneTraitImplSubpackages,
            crateStandaloneTraitImplReceiverMethods = crateMetadata.standaloneTraitImplReceiverMethods,
            crateStructFieldNames = crateMetadata.structFieldNames,
            crateCompanionFnArities = crateMetadata.companionFnArities,
            crateFnAstRegistryKey = crateMetadata.fnAstRegistryKey,
            crateEnumVariantTypeArity = crateMetadata.enumVariantTypeArity,
            crateEnumVariantTupleFieldTypes = crateMetadata.enumVariantTupleFieldTypes,
            crateUnitEnumVariants = crateMetadata.unitEnumVariants,
            crateSimpleEnumReprs = crateMetadata.simpleEnumReprs,
            crateTransparentNewtypes = crateMetadata.transparentNewtypes,
            crateTransparentArrayNewtypes = crateMetadata.transparentArrayNewtypes,
            crateOpaqueFfiHandleStructs = crateMetadata.opaqueFfiHandleStructs,
            crateFnPtrTypeAliases = crateMetadata.fnPtrTypeAliases,
        )

    public constructor(
        portLintSourcePath: String?,
        packageName: String?,
        projectGroup: String?,
        projectNamespace: String?,
        crateNamespaces: Map<String, String>,
        portLintDirective: String,
    ) : this(portLintSourcePath, packageName, projectGroup, projectNamespace, crateNamespaces, portLintDirective, emptyList())

    public constructor(
        portLintSourcePath: String?,
        packageName: String?,
        projectGroup: String?,
        projectNamespace: String?,
        crateNamespaces: Map<String, String>,
        portLintDirective: String,
        crateMacroSources: List<String>,
    ) : this(
        portLintSourcePath,
        packageName,
        projectGroup,
        projectNamespace,
        crateNamespaces,
        portLintDirective,
        crateMacroSources,
        emptyList(),
    )

    public constructor(
        portLintSourcePath: String?,
        packageName: String?,
        projectGroup: String?,
        projectNamespace: String?,
        crateNamespaces: Map<String, String>,
        portLintDirective: String,
        crateMacroSources: List<String>,
        crateFlatFileModules: List<String>,
    ) : this(
        portLintSourcePath = portLintSourcePath,
        packageName = packageName,
        projectGroup = projectGroup,
        projectNamespace = projectNamespace,
        crateNamespaces = crateNamespaces,
        portLintDirective = portLintDirective,
        crateMacroSources = crateMacroSources,
        crateFlatFileModules = crateFlatFileModules,
        isDocExample = false,
    )
}

internal class BoundedDiskCache<V : Any>(
    private val maxEntries: Int = 128,
) {
    private var entries: Map<String, V> = emptyMap()

    operator fun get(key: String): V? = entries[key]

    fun put(key: String, value: V) {
        entries =
            if (key !in entries && entries.size >= maxEntries) {
                val trimmed = LinkedHashMap<String, V>(maxEntries)
                var skipped = false
                for ((k, v) in entries) {
                    if (!skipped) {
                        skipped = true
                    } else {
                        trimmed[k] = v
                    }
                }
                trimmed[key] = value
                trimmed
            } else {
                entries + (key to value)
            }
    }

    fun getOrPut(key: String, compute: () -> V): V {
        entries[key]?.let { return it }
        return compute().also { put(key, it) }
    }
}

private val diskMacroSourcesByDirCache = BoundedDiskCache<List<Pair<String, String>>>()
private val diskExportSourcesByRootCache = BoundedDiskCache<List<Pair<String, String>>>()
private val diskFlatFileModulesByRootCache = BoundedDiskCache<Set<String>>()

internal fun discoverCrateFlatFileModulesFromDisk(
    inputPath: String?,
    sourceRoot: String? = null,
): Set<String> {
    val resolvedRoot = KmPathFileTreeNavigator.resolveCrateSrcRootFromDisk(inputPath, sourceRoot) ?: return emptySet()
    return diskFlatFileModulesByRootCache.getOrPut(resolvedRoot.toString()) {
        KmPathFileTreeNavigator.discoverFlatFileModulesInRoot(resolvedRoot)
    }
}

internal fun discoverCrateMacroSourcesFromDisk(inputPath: String?): List<String> {
    if (inputPath.isNullOrBlank()) return emptyList()
    val rawFile = KmPath(inputPath)
    if (!isKmRegularFile(rawFile)) return emptyList()
    val resolvedFile = SystemFileSystem.resolve(rawFile)
    val resolvedFileStr = resolvedFile.toString()
    val inputDir = resolvedFile.parent ?: return emptyList()
    val entries =
        diskMacroSourcesByDirCache
            .getOrPut(inputDir.toString()) {
                KmPathFileTreeNavigator.collectMacroSourceEntries(inputDir)
            }.filter { (key, _) -> key != resolvedFileStr }
    val crateKeys = entries.mapTo(hashSetOf()) { it.first }
    val ownEntries = KmPathFileTreeNavigator.collectOwnMacroUseSourceEntries(resolvedFile).filter { (key, _) -> key !in crateKeys }
    return (entries + ownEntries).map { it.second }
}

/** A file directly inside one of these directories of a Cargo package is the root of its own crate. */
private val CARGO_TARGET_ROOT_DIRECTORY_NAMES = setOf("tests", "benches", "examples")

internal fun discoverCrateExportSourcesFromDisk(inputPath: String?): List<String> {
    if (inputPath.isNullOrBlank()) return emptyList()
    val path = KmPath(inputPath)
    if (!isKmRegularFile(path)) return emptyList()
    val file = SystemFileSystem.resolve(path)
    val parent = file.parent ?: return emptyList()
    val (crateSrcRoot, _) = KmPathFileTreeNavigator.findCrateSrcRootAndAncestors(parent)
    return diskExportSourcesByRootCache
        .getOrPut(crateSrcRoot.toString()) {
            KmPathFileTreeNavigator.collectQualifiedExportSources(crateSrcRoot)
        }.mapNotNull { (key, source) -> if (key == file.toString()) null else source }
}

public fun inferFileHeaderContext(
    inputPath: String?,
    outputPath: String?,
    rustKotlinProperties: RustKotlinProperties? = null,
    packageProperties: FolderPackageProperties? = null,
): FileHeaderContext =
    inferFileHeaderContextWithResolvers(
        inputPath = inputPath,
        outputPath = outputPath,
        rustKotlinProperties = rustKotlinProperties,
        packageProperties = packageProperties,
    )

internal fun inferPortLintDirectiveFromPaths(
    inputPath: String?,
    outputPath: String?,
): String {
    val normIn = inputPath?.replace('\\', '/')
    val fileName = normIn?.substringAfterLast('/')
    if (fileName != null &&
        (
            fileName.equals("lib.rs", ignoreCase = true) ||
                fileName.equals("mod.rs", ignoreCase = true) ||
                fileName.equals("main.rs", ignoreCase = true)
        )
    ) {
        return "none"
    }
    return if (isTestSourcePath(inputPath, outputPath)) "tests" else "source"
}

internal fun isTestSourcePath(inputPath: String?, outputPath: String?): Boolean {
    val normIn = inputPath?.replace('\\', '/')
    val normOut = outputPath?.replace('\\', '/')
    val isTestInput = normIn != null && ("/tests/" in normIn || normIn.startsWith("tests/"))
    val isTestOutput = normOut != null && ("Test/kotlin/" in normOut || normOut.endsWith("Tests.kt"))
    return isTestInput || isTestOutput
}

internal fun inferFileHeaderContextWithResolvers(
    inputPath: String?,
    outputPath: String?,
    rustKotlinProperties: RustKotlinProperties? = null,
    packageProperties: FolderPackageProperties? = null,
    sourceRoot: String? = null,
    fallbackSourceRoot: String? = null,
    portLintDirective: String = "auto",
    resolveRustKotlinProperties: (String?) -> RustKotlinProperties? = ::findNearestRustKotlinProperties,
    resolvePackageProperties: (String?) -> FolderPackageProperties? = ::findNearestPackageProperties,
    resolveCrateMacroSources: (String?) -> List<String> = ::discoverCrateMacroSourcesFromDisk,
    resolveCrateFlatFileModules: (String?, String?) -> Set<String> = ::discoverCrateFlatFileModulesFromDisk,
    resolveCrateExportSources: (String?) -> List<String> = ::discoverCrateExportSourcesFromDisk,
): FileHeaderContext {
    val resolvedDirective =
        if (portLintDirective == "auto") inferPortLintDirectiveFromPaths(inputPath, outputPath) else portLintDirective
    val resolvedProps =
        rustKotlinProperties
            ?: resolveRustKotlinProperties(outputPath)
            ?: resolveRustKotlinProperties(inputPath)
    val folderOverride =
        packageProperties
            ?: resolvePackageProperties(outputPath)
            ?: resolvePackageProperties(inputPath)
    val portLint =
        if (resolvedDirective == "none") {
            null
        } else {
            inputPath?.let {
                inferPortLintRelativePath(
                    inputPath = it,
                    sourceRoot = sourceRoot,
                    fallbackSourceRoot = fallbackSourceRoot,
                )
            }
        }
    val effectiveGroup = folderOverride?.projectGroup ?: resolvedProps?.projectGroup
    val effectiveCrateNamespaces =
        buildMap {
            resolvedProps?.crateNamespaces?.let { putAll(it) }
            folderOverride?.crateNamespaces?.let { putAll(it) }
        }
    val subcrateName = inputPath?.let { extractTmpSubcrateName(it, effectiveCrateNamespaces.keys) }
    val subcrateNamespace =
        subcrateName?.let { subcrate ->
            val subcrateIdent = rustModuleIdentToKotlin(subcrate.replace('-', '_'))
            effectiveCrateNamespaces[subcrateIdent]
                ?: effectiveGroup
                    ?.trim()
                    ?.removeSuffix(".")
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { "$it.$subcrateIdent" }
        }
    val effectiveNamespace =
        folderOverride?.projectNamespace
            ?: subcrateNamespace
            ?: resolvedProps?.projectNamespace
    val pkg =
        folderOverride?.packageName
            ?: outputPath?.let { inferKotlinPackageName(it) }
            ?: inferPackageFromNamespaceAndSource(effectiveNamespace, portLint, resolvedDirective)
    val crateMacros = resolveCrateMacroSources(inputPath)
    val crateFlatModules = resolveCrateFlatFileModules(inputPath, sourceRoot ?: fallbackSourceRoot).toList()
    val externalAbi = discoverExternalCrateAbiFromDisk(inputPath ?: outputPath, effectiveCrateNamespaces)
    return FileHeaderContext(
        portLintSourcePath = portLint,
        packageName = pkg,
        projectGroup = effectiveGroup,
        projectNamespace = effectiveNamespace,
        crateNamespaces = effectiveCrateNamespaces,
        projectFfiName = resolvedProps?.projectFfiName,
        portLintDirective = resolvedDirective,
        crateMacroSources = crateMacros,
        crateExportedMacroSources = resolveCrateExportSources(inputPath),
        crateFlatFileModules = crateFlatModules,
        rawAbiMode = resolvedProps?.rawAbi == true,
        finalClasses = resolvedProps?.finalStructs == true,
        externalCrateSymbolPackages = externalAbi.symbolPackages,
        externalCrateTwoFieldResultFns = externalAbi.twoFieldResultFns,
        externalCrateNullableReturnFns = externalAbi.nullableReturnFns,
        externalCrateFnConstParams = externalAbi.fnConstParams,
        externalCrateFnReturnTypes = externalAbi.fnReturnTypes,
        externalCrateFnParamSimpleTypes = externalAbi.fnParamSimpleTypes,
        externalTraitConstTypes = externalAbi.traitConstTypes,
        externalCrateStructFieldTypes = externalAbi.structFieldTypes,
        externalCrateClassTypeParams = externalAbi.classTypeParams,
        sourceFilePath = inputPath,
        rootProjectNamespace = resolvedProps?.projectNamespace,
    )
}

private fun extractAfterTmpRepoAndInside(rawPath: String): Pair<String, String>? {
    var cleaned = rawPath.replace('\\', '/')
    while (cleaned.startsWith("./")) {
        cleaned = cleaned.substring(2)
    }
    val afterTmp =
        if (cleaned.startsWith("tmp/")) {
            cleaned.substring("tmp/".length)
        } else {
            val tmpIdx = cleaned.indexOf("/tmp/")
            if (tmpIdx >= 0) cleaned.substring(tmpIdx + "/tmp/".length) else return null
        }
    val slashAfterRepo = afterTmp.indexOf('/')
    if (slashAfterRepo < 0) return null
    return afterTmp.substring(0, slashAfterRepo) to afterTmp.substring(slashAfterRepo + 1)
}

private fun stripSourceRootPrefix(normalizedPath: String, root: String?): String? {
    if (root.isNullOrBlank()) return null
    val rootPrefix = root.replace('\\', '/').trimEnd('/') + "/"
    if (!normalizedPath.startsWith(rootPrefix)) return null
    return normalizedPath.removePrefix(rootPrefix).takeIf { it.isNotEmpty() }
}

internal fun extractTmpSubcrateName(
    inputPath: String,
    mappedCrateKeys: Set<String> = emptySet(),
): String? {
    val (repoName, insideRepo) = extractAfterTmpRepoAndInside(inputPath) ?: return null
    if (repoName.isEmpty()) return null
    val srcIdx = insideRepo.indexOf("/src/")
    if (srcIdx > 0) {
        val subcrate = insideRepo.substring(0, srcIdx).substringAfterLast('/')
        return subcrate.takeIf { it.isNotEmpty() && it != repoName }
    }
    if (mappedCrateKeys.isNotEmpty() && (insideRepo.startsWith("src/") || insideRepo == "src")) {
        val key = rustModuleIdentToKotlin(repoName.replace('-', '_'))
        if (key in mappedCrateKeys) return repoName
    }
    return null
}

internal fun inferPackageFromNamespaceAndSource(
    projectNamespace: String?,
    portLintSourcePath: String?,
    portLintDirective: String = "source",
): String? {
    val base = projectNamespace?.trim()?.removeSuffix(".")?.takeIf { it.isNotEmpty() } ?: return null
    if (portLintSourcePath.isNullOrBlank()) return base
    val rawNormalized = portLintSourcePath.replace('\\', '/')
    val normalized =
        if (portLintDirective == "tests" && rawNormalized.startsWith("tests/")) {
            rawNormalized.removePrefix("tests/")
        } else {
            rawNormalized
        }
    val dirPart = normalized.substringBeforeLast('/', missingDelimiterValue = "")
    if (dirPart.isEmpty()) return base
    val subPkg =
        dirPart
            .split('/')
            .filter { it.isNotEmpty() }
            .joinToString(".") { seg -> rustModuleIdentToKotlin(seg.replace("-", "_")) }
    return if (subPkg.isEmpty()) base else "$base.$subPkg"
}

internal fun inferPortLintRelativePath(
    inputPath: String,
    sourceRoot: String? = null,
    fallbackSourceRoot: String? = null,
): String? {
    val normalized = inputPath.replace('\\', '/')
    val fileName = normalized.substringAfterLast('/')
    if (fileName == "lib.rs" || fileName == "mod.rs" || fileName == "main.rs") return null
    stripSourceRootPrefix(normalized, sourceRoot)?.let { return it }
    val srcIdx = normalized.lastIndexOf("/src/")
    if (srcIdx >= 0) return normalized.substring(srcIdx + "/src/".length)
    val testsIdx = normalized.lastIndexOf("/tests/")
    if (testsIdx >= 0) return normalized.substring(testsIdx + 1)
    if (normalized.startsWith("tests/")) return normalized
    extractAfterTmpRepoAndInside(normalized)?.let { (_, insideRepo) ->
        return insideRepo.removePrefix("src/")
    }
    return stripSourceRootPrefix(normalized, fallbackSourceRoot)
}

internal fun inferKotlinPackageName(outputPath: String): String? {
    val normalized = outputPath.replace('\\', '/')
    val marker = "/kotlin/"
    val idx = normalized.lastIndexOf(marker)
    if (idx < 0) return null
    val afterKotlin = normalized.substring(idx + marker.length)
    val dirPart = afterKotlin.substringBeforeLast('/', missingDelimiterValue = "")
    if (dirPart.isEmpty()) return null
    return dirPart.split('/').filter { it.isNotEmpty() }.joinToString(".")
}

public const val DEFAULT_RUST_LANG_KOTLIN_VERSION: String = "0.3.5"

public fun emittedKotlinImportsRustLang(kotlinSource: String): Boolean =
    kotlinSource.lineSequence().any { it.trimStart().startsWith("import io.github.kotlinmania.rustlang.") }

public fun extractProjectRootPrefixFromKotlinPath(kotlinPath: String): String? {
    val normalized = kotlinPath.replace('\\', '/')
    val structuredRootMarkers =
        listOf(
            "src/common/",
            "src/features/",
            "src/targets/",
            "src/apple/",
            "src/native/",
            "src/android/",
            "src/jvm/",
            "src/js/",
        )
    for (rootMarker in structuredRootMarkers) {
        val startIdx =
            when {
                normalized.startsWith(rootMarker) -> 0
                normalized.contains("/$rootMarker") -> normalized.lastIndexOf("/$rootMarker") + 1
                else -> -1
            }
        if (startIdx >= 0 && "/kotlin/" in normalized.substring(startIdx + rootMarker.length - 1)) {
            return normalized.substring(0, startIdx)
        }
    }
    val legacyMarkers =
        listOf(
            "src/commonMain/kotlin/",
            "src/commonTest/kotlin/",
        )
    for (marker in legacyMarkers) {
        when {
            normalized.startsWith(marker) -> return ""
            normalized.contains("/$marker") -> return normalized.substring(0, normalized.lastIndexOf("/$marker") + 1)
        }
    }
    return null
}

internal fun resolveAncestorKmpProjectRootPrefix(
    candidatePath: String?,
    readExistingOrNull: (String) -> String?,
): String? {
    if (candidatePath.isNullOrBlank()) return null
    extractProjectRootPrefixFromKotlinPath(candidatePath)?.let { return it }
    val rawNorm = candidatePath.replace('\\', '/').trimEnd('/')
    val startDir =
        if (rawNorm.endsWith(".kt", ignoreCase = true)) {
            rawNorm.substringBeforeLast('/', missingDelimiterValue = "")
        } else {
            rawNorm
        }
    if (startDir.isEmpty()) return null
    val slashWrapped = "$startDir/"
    if (startDir == "build" ||
        startDir.startsWith("build/") ||
        "/build/" in slashWrapped ||
        startDir.startsWith(".gradle/") ||
        "/.gradle/" in slashWrapped
    ) {
        return null
    }
    var cur = startDir
    var depth = 0
    while (depth < 16) {
        val prefix = if (cur == ".") "" else "$cur/"
        val hasProjectMarker =
            readExistingOrNull("${prefix}gradle.properties") != null ||
                readExistingOrNull("${prefix}gradle/libs.versions.toml") != null ||
                readExistingOrNull("${prefix}build.gradle.kts") != null ||
                readExistingOrNull("${prefix}rustkotlin.properties") != null
        if (hasProjectMarker) return prefix
        if ('/' !in cur || cur == "/") break
        val parent = cur.substringBeforeLast('/')
        if (parent.isEmpty() || parent == cur) break
        cur = parent
        depth++
    }
    return null
}

public fun isRustLangSelfProject(
    projectNamespace: String?,
    gradlePropertiesText: String?,
): Boolean {
    val ns = projectNamespace?.trim()?.removeSuffix(".")
    if (ns == "io.github.kotlinmania.rustlang" || ns?.startsWith("io.github.kotlinmania.rustlang.") == true) {
        return true
    }
    if (gradlePropertiesText != null) {
        for (rawLine in gradlePropertiesText.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("#") || '=' !in line) continue
            val key = line.substringBefore('=').trim()
            val value = line.substringAfter('=').trim()
            if (key == "project.name" && value == "rust-lang-kotlin") return true
            if (key == "project.namespace" &&
                (value == "io.github.kotlinmania.rustlang" || value.startsWith("io.github.kotlinmania.rustlang."))
            ) {
                return true
            }
        }
    }
    return false
}

public fun ensureRustLangInGradleProperties(propsText: String): Pair<String, String?> {
    val lines = propsText.split('\n').toMutableList()
    var configuredBundle: String? = null
    var emptyBundleLineIdx = -1
    var alreadyInSourceSetDeps = false
    for ((idx, rawLine) in lines.withIndex()) {
        val trimmed = rawLine.trim()
        if (trimmed.startsWith("#") || '=' !in trimmed) continue
        val key = trimmed.substringBefore('=').trim()
        val value = trimmed.substringAfter('=').trim()
        if (key == "project.dependencies.commonMainBundle") {
            if (value.isNotEmpty()) {
                configuredBundle = value
            } else {
                emptyBundleLineIdx = idx
            }
        } else if (key == "project.dependencies.sourceSet.commonMain") {
            val items = value.split(',').map { it.trim() }
            if ("rust-lang-kotlin" in items) {
                alreadyInSourceSetDeps = true
            }
        }
    }
    if (configuredBundle != null || alreadyInSourceSetDeps) {
        return propsText to configuredBundle
    }
    if (emptyBundleLineIdx >= 0) {
        val cr = if (lines[emptyBundleLineIdx].endsWith('\r')) "\r" else ""
        lines[emptyBundleLineIdx] = "project.dependencies.commonMainBundle=rust-lang-commonMain$cr"
        return lines.joinToString("\n") to "rust-lang-commonMain"
    }
    return propsText to null
}

/**
 * Lossless lexical token hierarchy for TOML version-catalog manifests (`libs.versions.toml`).
 *
 * Replaces ad-hoc `Regex` line matching and raw `']' in line` slicing so inline `#` comments,
 * quoted brackets, dotted keys (`version.ref`), and multiline bundle arrays are tokenized cleanly.
 */
internal sealed class TomlLexToken {
    abstract val rawText: String
    abstract val start: Int
    abstract val end: Int

    data class LBracket(
        override val start: Int,
        override val end: Int,
        override val rawText: String = "[",
    ) : TomlLexToken()

    data class RBracket(
        override val start: Int,
        override val end: Int,
        override val rawText: String = "]",
    ) : TomlLexToken()

    data class LBrace(
        override val start: Int,
        override val end: Int,
        override val rawText: String = "{",
    ) : TomlLexToken()

    data class RBrace(
        override val start: Int,
        override val end: Int,
        override val rawText: String = "}",
    ) : TomlLexToken()

    data class Equals(
        override val start: Int,
        override val end: Int,
        override val rawText: String = "=",
    ) : TomlLexToken()

    data class Comma(
        override val start: Int,
        override val end: Int,
        override val rawText: String = ",",
    ) : TomlLexToken()

    data class Dot(
        override val start: Int,
        override val end: Int,
        override val rawText: String = ".",
    ) : TomlLexToken()

    data class BareKey(
        override val rawText: String,
        override val start: Int,
        override val end: Int,
    ) : TomlLexToken()

    data class StringLit(
        override val rawText: String,
        val value: String,
        override val start: Int,
        override val end: Int,
    ) : TomlLexToken()

    data class Comment(
        override val rawText: String,
        override val start: Int,
        override val end: Int,
    ) : TomlLexToken()

    data class Whitespace(
        override val rawText: String,
        override val start: Int,
        override val end: Int,
    ) : TomlLexToken()

    data class Newline(
        override val rawText: String,
        override val start: Int,
        override val end: Int,
    ) : TomlLexToken()

    data class Other(
        override val rawText: String,
        override val start: Int,
        override val end: Int,
    ) : TomlLexToken()
}

internal open class TomlTokenizer {
    open fun tokenize(source: String): List<TomlLexToken> {
        if (source.isEmpty()) return emptyList()
        val out = ArrayList<TomlLexToken>(maxOf(8, source.length / 4))
        var i = 0
        val n = source.length
        while (i < n) {
            val ch = source[i]
            when {
                ch == '\n' -> {
                    out += TomlLexToken.Newline("\n", i, i + 1)
                    i++
                }
                ch == ' ' || ch == '\t' || ch == '\r' -> {
                    var j = i + 1
                    while (j < n && (source[j] == ' ' || source[j] == '\t' || source[j] == '\r')) j++
                    out += TomlLexToken.Whitespace(source.substring(i, j), i, j)
                    i = j
                }
                ch == '#' -> {
                    var j = i + 1
                    while (j < n && source[j] != '\n') j++
                    out += TomlLexToken.Comment(source.substring(i, j), i, j)
                    i = j
                }
                ch == '[' -> {
                    out += TomlLexToken.LBracket(i, i + 1)
                    i++
                }
                ch == ']' -> {
                    out += TomlLexToken.RBracket(i, i + 1)
                    i++
                }
                ch == '{' -> {
                    out += TomlLexToken.LBrace(i, i + 1)
                    i++
                }
                ch == '}' -> {
                    out += TomlLexToken.RBrace(i, i + 1)
                    i++
                }
                ch == '=' -> {
                    out += TomlLexToken.Equals(i, i + 1)
                    i++
                }
                ch == ',' -> {
                    out += TomlLexToken.Comma(i, i + 1)
                    i++
                }
                ch == '.' -> {
                    out += TomlLexToken.Dot(i, i + 1)
                    i++
                }
                ch == '"' || ch == '\'' -> {
                    val quote = ch
                    val sb = StringBuilder()
                    var j = i + 1
                    while (j < n && source[j] != quote && source[j] != '\n') {
                        if (quote == '"' && source[j] == '\\' && j + 1 < n) {
                            val esc = source[j + 1]
                            sb.append(
                                when (esc) {
                                    'n' -> '\n'
                                    't' -> '\t'
                                    'r' -> '\r'
                                    '\\' -> '\\'
                                    '"' -> '"'
                                    else -> esc
                                },
                            )
                            j += 2
                        } else {
                            sb.append(source[j])
                            j++
                        }
                    }
                    if (j < n && source[j] == quote) j++
                    out += TomlLexToken.StringLit(source.substring(i, j), sb.toString(), i, j)
                    i = j
                }
                isTomlBareKeyChar(ch) -> {
                    var j = i + 1
                    while (j < n && isTomlBareKeyChar(source[j])) j++
                    out += TomlLexToken.BareKey(source.substring(i, j), i, j)
                    i = j
                }
                else -> {
                    out += TomlLexToken.Other(ch.toString(), i, i + 1)
                    i++
                }
            }
        }
        return out
    }

    fun analyzeLine(line: String): TomlTokenLineView = TomlTokenLineView(line, tokenize(line))

    companion object Default : TomlTokenizer() {
        private fun isTomlBareKeyChar(ch: Char): Boolean =
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-'
    }
}

internal class TomlTokenLineView(
    val sourceLine: String,
    val tokens: List<TomlLexToken>,
) {
    private val significant: List<TomlLexToken> =
        tokens.filterNot { it is TomlLexToken.Whitespace || it is TomlLexToken.Newline || it is TomlLexToken.Comment }

    fun isArrayOfTablesHeader(): Boolean =
        significant.size >= 5 && significant[0] is TomlLexToken.LBracket && significant[1] is TomlLexToken.LBracket &&
            significant[significant.lastIndex - 1] is TomlLexToken.RBracket && significant.last() is TomlLexToken.RBracket

    fun sectionHeaderSegments(): List<String>? {
        if (significant.size < 3) return null
        if (significant.first() !is TomlLexToken.LBracket || significant.last() !is TomlLexToken.RBracket) return null
        val middle =
            if (isArrayOfTablesHeader()) {
                significant.subList(2, significant.size - 2)
            } else {
                significant.subList(1, significant.size - 1)
            }
        val out = mutableListOf<String>()
        for ((idx, tok) in middle.withIndex()) {
            if (idx % 2 == 0) {
                when (tok) {
                    is TomlLexToken.BareKey -> out += tok.rawText
                    is TomlLexToken.StringLit -> out += tok.value
                    else -> return null
                }
            } else {
                if (tok !is TomlLexToken.Dot) return null
            }
        }
        return out.takeIf { it.isNotEmpty() && middle.size % 2 == 1 }
    }

    fun sectionHeaderName(): String? = sectionHeaderSegments()?.joinToString(".")

    fun assignedStringValue(): String? {
        val eqIdx = significant.indexOfFirst { it is TomlLexToken.Equals }
        if (eqIdx < 0 || eqIdx + 1 >= significant.size) return null
        return (significant[eqIdx + 1] as? TomlLexToken.StringLit)?.value
    }

    fun assignedBooleanValue(): Boolean? {
        val eqIdx = significant.indexOfFirst { it is TomlLexToken.Equals }
        if (eqIdx < 0) return null
        return (significant.getOrNull(eqIdx + 1) as? TomlLexToken.BareKey)?.rawText?.toBooleanStrictOrNull()
    }

    fun assignmentKey(): String? {
        val eqIdx = significant.indexOfFirst { it is TomlLexToken.Equals }
        if (eqIdx <= 0) return null
        val keyTokens = significant.subList(0, eqIdx)
        val sb = StringBuilder()
        for ((idx, tok) in keyTokens.withIndex()) {
            when {
                idx % 2 == 0 && tok is TomlLexToken.BareKey -> sb.append(tok.rawText)
                idx % 2 == 0 && tok is TomlLexToken.StringLit -> sb.append(tok.value)
                idx % 2 == 1 && tok is TomlLexToken.Dot -> sb.append('.')
                else -> return null
            }
        }
        return sb.toString().takeIf { it.isNotEmpty() }
    }

    fun hasOpenBracketAfterEquals(): Boolean {
        val eqIdx = significant.indexOfFirst { it is TomlLexToken.Equals }
        return eqIdx >= 0 && significant.drop(eqIdx + 1).any { it is TomlLexToken.LBracket }
    }

    fun lastCloseBracketToken(): TomlLexToken.RBracket? =
        significant.filterIsInstance<TomlLexToken.RBracket>().lastOrNull()

    fun lastSignificantToken(): TomlLexToken? = significant.lastOrNull()

    fun hasSignificantTokenBefore(offset: Int): Boolean = significant.any { it.end <= offset }

    fun containsStringValue(target: String): Boolean =
        significant.any { it is TomlLexToken.StringLit && it.value == target }

    fun inlineStringProperty(dottedProperty: String): String? {
        val parts = dottedProperty.split('.')
        if (parts.isEmpty()) return null
        val expectedCount = parts.size * 2 - 1
        for (i in 0..(significant.size - expectedCount - 2)) {
            var matched = true
            for (pIdx in parts.indices) {
                val keyTok = significant[i + pIdx * 2]
                if (keyTok !is TomlLexToken.BareKey || keyTok.rawText != parts[pIdx]) {
                    matched = false
                    break
                }
                if (pIdx + 1 < parts.size && significant[i + pIdx * 2 + 1] !is TomlLexToken.Dot) {
                    matched = false
                    break
                }
            }
            if (!matched) continue
            val eqTok = significant[i + expectedCount]
            val valTok = significant[i + expectedCount + 1]
            if (eqTok is TomlLexToken.Equals && valTok is TomlLexToken.StringLit) {
                return valTok.value
            }
        }
        return null
    }
}

internal class TomlManifestEditor(
    private val rawText: String,
    private val tokenizer: TomlTokenizer = TomlTokenizer,
) {
    private val hadTrailingNewline = rawText.endsWith('\n')
    val lines: MutableList<String> = rawText.trimEnd('\n').split('\n').toMutableList()

    fun analyze(lineIndex: Int): TomlTokenLineView = tokenizer.analyzeLine(lines[lineIndex])

    fun findSectionBounds(sectionName: String): IntRange? {
        var start = -1
        for (i in lines.indices) {
            val header = analyze(i).sectionHeaderName() ?: continue
            if (start < 0) {
                if (header == sectionName) start = i
            } else {
                return start until i
            }
        }
        return if (start >= 0) start until lines.size else null
    }

    fun sectionInsertIndex(bounds: IntRange): Int {
        var idx = bounds.last + 1
        while (idx > bounds.first + 1 && lines[idx - 1].isBlank()) {
            idx--
        }
        return idx
    }

    fun ensureSection(sectionName: String): IntRange {
        findSectionBounds(sectionName)?.let { return it }
        if (lines.isNotEmpty() && lines.last().isNotBlank()) lines.add("")
        lines.add("[$sectionName]")
        return findSectionBounds(sectionName)!!
    }

    fun appendLineToSection(sectionName: String, entryLine: String) {
        val bounds = findSectionBounds(sectionName)
        if (bounds != null) {
            lines.add(sectionInsertIndex(bounds), entryLine)
        } else {
            ensureSection(sectionName)
            lines.add(entryLine)
        }
    }

    fun addLibToExistingBundle(bundleName: String, libKey: String): Boolean {
        val curBounds = findSectionBounds("bundles") ?: return false
        val startLine =
            ((curBounds.first + 1)..curBounds.last).firstOrNull { i ->
                val view = analyze(i)
                view.assignmentKey() == bundleName && view.hasOpenBracketAfterEquals()
            } ?: return false
        var endLine = startLine
        var closeBracket: TomlLexToken.RBracket? = null
        while (endLine <= curBounds.last) {
            closeBracket = analyze(endLine).lastCloseBracketToken()
            if (closeBracket != null) break
            endLine++
        }
        if (endLine > curBounds.last || closeBracket == null) return false
        if ((startLine..endLine).any { analyze(it).containsStringValue(libKey) }) return true
        if (startLine == endLine || analyze(endLine).hasSignificantTokenBefore(closeBracket.start)) {
            val lineText = lines[endLine]
            val beforeClose = lineText.substring(0, closeBracket.start).trimEnd()
            val afterClose = lineText.substring(closeBracket.end)
            val sep = if (beforeClose.endsWith('[') || beforeClose.endsWith(',')) " " else ", "
            lines[endLine] = """$beforeClose$sep"$libKey"]$afterClose"""
        } else {
            var prevLine = endLine - 1
            while (prevLine >= startLine) {
                val lastTok = analyze(prevLine).lastSignificantToken()
                if (lastTok != null) {
                    if (lastTok !is TomlLexToken.Comma && lastTok !is TomlLexToken.LBracket) {
                        val lineText = lines[prevLine]
                        lines[prevLine] =
                            lineText.substring(0, lastTok.end) + "," + lineText.substring(lastTok.end)
                    }
                    break
                }
                prevLine--
            }
            lines.add(endLine, """  "$libKey",""")
        }
        return true
    }

    /** Removes [libKey] from the bundle [bundleName]; true when the bundle listed it. */
    fun removeLibFromBundle(bundleName: String, libKey: String): Boolean {
        val curBounds = findSectionBounds("bundles") ?: return false
        val startLine =
            ((curBounds.first + 1)..curBounds.last).firstOrNull { i ->
                val view = analyze(i)
                view.assignmentKey() == bundleName && view.hasOpenBracketAfterEquals()
            } ?: return false
        var endLine = startLine
        while (endLine <= curBounds.last && analyze(endLine).lastCloseBracketToken() == null) endLine++
        if (endLine > curBounds.last) return false
        val entryLine = (startLine..endLine).firstOrNull { analyze(it).containsStringValue(libKey) } ?: return false
        val significant =
            analyze(entryLine).tokens.filterNot {
                it is TomlLexToken.Whitespace || it is TomlLexToken.Newline || it is TomlLexToken.Comment
            }
        val entryIdx = significant.indexOfFirst { it is TomlLexToken.StringLit && it.value == libKey }
        val entry = significant[entryIdx]
        val next = significant.getOrNull(entryIdx + 1)
        val previous = significant.getOrNull(entryIdx - 1)
        val aloneOnItsLine = entryIdx == 0 && (next == null || (next is TomlLexToken.Comma && significant.size == 2))
        if (aloneOnItsLine) {
            lines.removeAt(entryLine)
            return true
        }
        val text = lines[entryLine]
        lines[entryLine] =
            when {
                next is TomlLexToken.Comma -> text.substring(0, entry.start) + text.substring(next.end).trimStart()
                previous is TomlLexToken.Comma -> text.substring(0, previous.start) + text.substring(entry.end)
                else -> text.substring(0, entry.start) + text.substring(entry.end)
            }
        return true
    }

    /** The key under `[libraries]` of the library whose module is [moduleCoord]. */
    fun findLibraryKey(moduleCoord: String): String? {
        val bounds = findSectionBounds("libraries") ?: return null
        return ((bounds.first + 1)..bounds.last).firstNotNullOfOrNull { i ->
            val view = analyze(i)
            val key = view.assignmentKey() ?: return@firstNotNullOfOrNull null
            val matches =
                view.inlineStringProperty("module") == moduleCoord ||
                    view.containsStringValue(moduleCoord) ||
                    view.tokens.any { it is TomlLexToken.StringLit && it.value.startsWith("$moduleCoord:") }
            key.takeIf { matches }
        }
    }

    fun render(): String {
        val joined = lines.joinToString("\n")
        return if (hadTrailingNewline || rawText.isEmpty()) "$joined\n" else joined
    }
}

internal fun parseSemverComparisonKey(ver: String): List<Int>? {
    val clean = ver.trim()
    if (clean.isEmpty()) return null
    val core = clean.substringBefore('-')
    val parts = core.split('.')
    if (parts.isEmpty() || parts.any { it.isEmpty() || it.any { ch -> !ch.isDigit() } }) return null
    val nums = parts.map { it.toIntOrNull() ?: return null }
    val isRelease = if ('-' in clean) 0 else 1
    return listOf(
        nums.getOrElse(0) { 0 },
        nums.getOrElse(1) { 0 },
        nums.getOrElse(2) { 0 },
        isRelease,
    )
}

internal fun isSemverOlderThan(existing: String, target: String): Boolean {
    if (existing == target) return false
    val existingKey = parseSemverComparisonKey(existing) ?: return false
    val targetKey = parseSemverComparisonKey(target) ?: return false
    for (idx in existingKey.indices) {
        if (existingKey[idx] != targetKey[idx]) return existingKey[idx] < targetKey[idx]
    }
    return false
}

public fun artifactToCatalogVersionKey(artifact: String): String {
    val stem = artifact.trim().removeSuffix("-kotlin")
    val parts = stem.split('-', '_').filter { it.isNotEmpty() }
    if (parts.isEmpty()) return "dep"
    return buildString {
        parts.forEachIndexed { idx, part ->
            if (idx == 0) {
                append(part.lowercase())
            } else {
                append(part.lowercase().replaceFirstChar { it.uppercaseChar() })
            }
        }
    }
}

public fun ensureExternalLibraryInLibsVersionsToml(
    tomlText: String,
    group: String,
    artifact: String,
    version: String,
    targetBundles: List<String> = emptyList(),
    preferredVersionKey: String? = null,
    preferredLibKey: String? = null,
    createMissingBundles: Set<String> = emptySet(),
): String {
    val moduleCoord = "$group:$artifact"
    val defaultVerKey = preferredVersionKey?.trim()?.takeIf { it.isNotEmpty() } ?: artifactToCatalogVersionKey(artifact)
    val altVerKey = "${defaultVerKey}Kotlin"
    val defaultLibKey = preferredLibKey?.trim()?.takeIf { it.isNotEmpty() } ?: artifact
    val editor = TomlManifestEditor(tomlText)

    var existingLibKey: String? = null
    var existingVerRef: String? = null
    editor.findSectionBounds("libraries")?.let { libBounds ->
        for (i in (libBounds.first + 1)..libBounds.last) {
            val view = editor.analyze(i)
            val key = view.assignmentKey() ?: continue
            val moduleVal = view.inlineStringProperty("module")
            val matchesModule =
                moduleVal == moduleCoord ||
                    view.containsStringValue(moduleCoord) ||
                    view.tokens.any {
                        it is TomlLexToken.StringLit && it.value.startsWith("$moduleCoord:")
                    }
            if (matchesModule) {
                existingLibKey = key
                existingVerRef = view.inlineStringProperty("version.ref")
                break
            }
        }
    }

    var versionKey = existingVerRef
    var versionLineIdx = -1
    editor.findSectionBounds("versions")?.let { verBounds ->
        for (i in (verBounds.first + 1)..verBounds.last) {
            val k = editor.analyze(i).assignmentKey() ?: continue
            if (versionKey != null) {
                if (k == versionKey) {
                    versionLineIdx = i
                    break
                }
            } else if (k == defaultVerKey || k == altVerKey) {
                versionKey = k
                versionLineIdx = i
                break
            }
        }
    }
    if (versionKey == null) {
        versionKey = defaultVerKey
        editor.appendLineToSection("versions", """$versionKey = "$version"""")
    } else if (versionLineIdx < 0) {
        editor.appendLineToSection("versions", """$versionKey = "$version"""")
    } else {
        val view = editor.analyze(versionLineIdx)
        val eqIdx = view.tokens.indexOfFirst { it is TomlLexToken.Equals }
        val strTok =
            if (eqIdx >= 0) {
                view.tokens
                    .drop(eqIdx + 1)
                    .filterIsInstance<TomlLexToken.StringLit>()
                    .firstOrNull()
            } else {
                null
            }
        if (strTok != null && isSemverOlderThan(strTok.value, version)) {
            val rawLine = editor.lines[versionLineIdx]
            val quote = strTok.rawText.firstOrNull()?.takeIf { it == '"' || it == '\'' } ?: '"'
            editor.lines[versionLineIdx] =
                rawLine.substring(0, strTok.start) + "$quote$version$quote" + rawLine.substring(strTok.end)
        }
    }

    val libKey = existingLibKey ?: defaultLibKey
    if (existingLibKey == null) {
        editor.appendLineToSection(
            "libraries",
            """$libKey = { module = "$moduleCoord", version.ref = "$versionKey" }""",
        )
    }

    val normalizedBundles =
        targetBundles
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    if (normalizedBundles.isNotEmpty() || createMissingBundles.isNotEmpty()) {
        editor.ensureSection("bundles")
        for (bundleName in normalizedBundles) {
            val added = editor.addLibToExistingBundle(bundleName, libKey)
            if (!added && bundleName in createMissingBundles) {
                val curBounds = editor.findSectionBounds("bundles")!!
                editor.lines.addAll(
                    editor.sectionInsertIndex(curBounds),
                    listOf("$bundleName = [", """  "$libKey",""", "]"),
                )
            }
        }
    }
    return editor.render()
}

public fun ensureRustLangInLibsVersionsToml(
    tomlText: String,
    commonMainBundleName: String? = null,
    version: String = DEFAULT_RUST_LANG_KOTLIN_VERSION,
): String {
    val editor = TomlManifestEditor(tomlText)
    val preferredBundle =
        commonMainBundleName?.trim()?.takeIf { it.isNotEmpty() }
            ?: editor.findSectionBounds("bundles")?.let { bundleBounds ->
                ((bundleBounds.first + 1)..bundleBounds.last).firstNotNullOfOrNull { i ->
                    val view = editor.analyze(i)
                    if (!view.hasOpenBracketAfterEquals()) {
                        null
                    } else {
                        view.assignmentKey()?.takeIf { it.endsWith("-commonMain") && it != "rust-lang-commonMain" }
                    }
                }
            }
    val hasExistingRustLangBundle =
        editor.findSectionBounds("bundles")?.let { bundleBounds ->
            ((bundleBounds.first + 1)..bundleBounds.last).any { i ->
                val view = editor.analyze(i)
                view.assignmentKey() == "rust-lang-commonMain" && view.hasOpenBracketAfterEquals()
            }
        } == true
    val targetBundles =
        buildList {
            if (preferredBundle != null && preferredBundle != "rust-lang-commonMain") {
                add(preferredBundle)
                if (hasExistingRustLangBundle) {
                    add("rust-lang-commonMain")
                }
            } else {
                add("rust-lang-commonMain")
            }
        }
    val createMissing =
        if (preferredBundle != null && preferredBundle != "rust-lang-commonMain") {
            emptySet()
        } else {
            setOf("rust-lang-commonMain")
        }
    return ensureExternalLibraryInLibsVersionsToml(
        tomlText = tomlText,
        group = "io.github.kotlinmania",
        artifact = "rust-lang-kotlin",
        version = version,
        targetBundles = targetBundles,
        preferredVersionKey = "rustLang",
        preferredLibKey = "rust-lang-kotlin",
        createMissingBundles = createMissing,
    )
}

internal fun readGradleBundleConfig(propsText: String?): Pair<String?, String?> {
    if (propsText == null) return null to null
    var mainBundle: String? = null
    var testBundle: String? = null
    for (rawLine in propsText.lineSequence()) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#") || '=' !in trimmed) continue
        val key = trimmed.substringBefore('=').trim()
        val value = trimmed.substringAfter('=').trim().takeIf { it.isNotEmpty() }
        when (key) {
            "project.dependencies.commonMainBundle" -> mainBundle = value
            "project.dependencies.commonTestBundle" -> testBundle = value
        }
    }
    return mainBundle to testBundle
}

public fun isManualProtectedContent(content: String): Boolean =
    content
        .lineSequence()
        .take(10)
        .any { line ->
            val trimmed = line.trimStart()
            trimmed.startsWith("// rust-kotlin: manual") || trimmed.startsWith("# rust-kotlin: manual")
        }

public fun synchronizeRustLangProjectCatalog(
    projectNamespace: String?,
    existingToml: String,
    existingProps: String?,
    canUpdateProps: Boolean = true,
    writeProps: (String) -> Unit,
    writeToml: (String) -> Unit,
): Boolean {
    if (isRustLangSelfProject(projectNamespace, existingProps)) return false
    var targetBundle: String? = null
    if (canUpdateProps && existingProps != null && !isManualProtectedContent(existingProps)) {
        val (updatedProps, bundleName) = ensureRustLangInGradleProperties(existingProps)
        targetBundle = bundleName
        if (updatedProps != existingProps) {
            writeProps(updatedProps)
        }
    }
    if (isManualProtectedContent(existingToml)) return false
    val updatedToml = ensureRustLangInLibsVersionsToml(existingToml, commonMainBundleName = targetBundle)
    if (updatedToml == existingToml) return false
    writeToml(updatedToml)
    return true
}

public fun synchronizeProjectExternalCatalog(
    projectNamespace: String?,
    existingToml: String,
    existingProps: String?,
    mainArtifacts: List<DiscoveredKotlinCrateArtifact>,
    testArtifacts: List<DiscoveredKotlinCrateArtifact>,
    canUpdateProps: Boolean = true,
    writeProps: (String) -> Unit,
    writeToml: (String) -> Unit,
): Boolean {
    val cleanProjNs = projectNamespace?.trim()?.removeSuffix(".")
    var propsText = existingProps
    val importsRustLang =
        (mainArtifacts + testArtifacts).any { it.artifact == "rust-lang-kotlin" } &&
            !isRustLangSelfProject(projectNamespace, existingProps)
    var mainBundleFromProps: String? = null
    if (importsRustLang && canUpdateProps && propsText != null && !isManualProtectedContent(propsText)) {
        val (updatedProps, bundleName) = ensureRustLangInGradleProperties(propsText)
        mainBundleFromProps = bundleName
        if (updatedProps != propsText) {
            propsText = updatedProps
            writeProps(updatedProps)
        }
    }
    if (isManualProtectedContent(existingToml)) return false

    val (configuredMainBundle, configuredTestBundle) = readGradleBundleConfig(propsText)
    val initialEditor = TomlManifestEditor(existingToml)
    val detectedMainBundle =
        mainBundleFromProps
            ?: configuredMainBundle
            ?: initialEditor.findSectionBounds("bundles")?.let { bounds ->
                ((bounds.first + 1)..bounds.last).firstNotNullOfOrNull { i ->
                    val view = initialEditor.analyze(i)
                    if (!view.hasOpenBracketAfterEquals()) {
                        null
                    } else {
                        view.assignmentKey()?.takeIf { it.endsWith("-commonMain") && it != "rust-lang-commonMain" }
                    }
                }
            }
    val detectedTestBundle =
        configuredTestBundle
            ?: initialEditor.findSectionBounds("bundles")?.let { bounds ->
                ((bounds.first + 1)..bounds.last).firstNotNullOfOrNull { i ->
                    val view = initialEditor.analyze(i)
                    if (!view.hasOpenBracketAfterEquals()) {
                        null
                    } else {
                        view.assignmentKey()?.takeIf { it.endsWith("-commonTest") }
                    }
                }
            }

    var currentToml = existingToml
    val orderedMain = mainArtifacts.distinctBy { "${it.group}:${it.artifact}" }.sortedBy { it.artifact }
    val orderedTest = testArtifacts.distinctBy { "${it.group}:${it.artifact}" }.sortedBy { it.artifact }
    val mainCoords = orderedMain.mapTo(hashSetOf()) { "${it.group}:${it.artifact}" }

    fun isSelfArtifact(art: DiscoveredKotlinCrateArtifact): Boolean =
        (cleanProjNs != null && (art.namespace == cleanProjNs || cleanProjNs.startsWith("${art.namespace}."))) ||
            (art.artifact == "rust-lang-kotlin" && isRustLangSelfProject(projectNamespace, propsText))

    for (art in orderedMain) {
        if (isSelfArtifact(art)) continue
        currentToml =
            if (art.artifact == "rust-lang-kotlin") {
                ensureRustLangInLibsVersionsToml(
                    tomlText = currentToml,
                    commonMainBundleName = detectedMainBundle,
                    version = art.version,
                )
            } else {
                val bundles = listOfNotNull(detectedMainBundle)
                ensureExternalLibraryInLibsVersionsToml(
                    tomlText = currentToml,
                    group = art.group,
                    artifact = art.artifact,
                    version = art.version,
                    targetBundles = bundles,
                    createMissingBundles = bundles.toSet(),
                )
            }
    }
    for (art in orderedTest) {
        if (isSelfArtifact(art)) continue
        val coord = "${art.group}:${art.artifact}"
        if (coord in mainCoords) continue
        val bundles = listOfNotNull(detectedTestBundle)
        currentToml =
            if (art.artifact == "rust-lang-kotlin" && bundles.isEmpty()) {
                ensureRustLangInLibsVersionsToml(
                    tomlText = currentToml,
                    commonMainBundleName = detectedMainBundle,
                    version = art.version,
                )
            } else {
                ensureExternalLibraryInLibsVersionsToml(
                    tomlText = currentToml,
                    group = art.group,
                    artifact = art.artifact,
                    version = art.version,
                    targetBundles = bundles,
                    createMissingBundles = bundles.toSet(),
                )
            }
    }
    if (currentToml == existingToml) return false
    writeToml(currentToml)
    return true
}

/** A `project.dependencies.sourceSet.<name>` line of `gradle.properties` gains [alias]; the text is returned. */
internal fun ensureSourceSetDependencyInGradleProperties(
    propsText: String,
    sourceSet: String,
    alias: String,
): String {
    val prefix = "project.dependencies.sourceSet."
    val lines = propsText.split('\n').toMutableList()

    fun keyAt(index: Int): String? {
        val trimmed = lines[index].trim()
        return if (trimmed.startsWith("#") || '=' !in trimmed) null else trimmed.substringBefore('=').trim()
    }
    val existing = lines.indices.firstOrNull { keyAt(it) == "$prefix$sourceSet" }
    if (existing != null) {
        val raw = lines[existing]
        val cr = if (raw.endsWith('\r')) "\r" else ""
        val aliases =
            raw
                .removeSuffix("\r")
                .substringAfter('=')
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        if (alias in aliases) return propsText
        lines[existing] = "$prefix$sourceSet=${(aliases + alias).sorted().joinToString(",")}$cr"
        return lines.joinToString("\n")
    }
    val bundleKeys =
        setOf(
            "project.dependencies.commonMainBundle",
            "project.dependencies.commonTestBundle",
            "project.dependencies.commonBenchmarkBundle",
        )
    val sourceSetLines = lines.indices.filter { keyAt(it)?.startsWith(prefix) == true }
    val after =
        sourceSetLines.lastOrNull { keyAt(it)!! < "$prefix$sourceSet" }
            ?: sourceSetLines.firstOrNull()?.let { it - 1 }
            ?: lines.indices.lastOrNull { keyAt(it) in bundleKeys }
            ?: return propsText
    val cr = if (after >= 0 && lines[after].endsWith('\r')) "\r" else ""
    lines.add(after + 1, "$prefix$sourceSet=$alias$cr")
    return lines.joinToString("\n")
}

/**
 * A dependency goes where the files that import it go. Cargo declares a dependency for one target under
 * `[target.'cfg(...)'.dependencies]`, and the only modules that can name it are under that cfg, which the
 * translator writes to the source set the cfg selects. So an artifact imported only by files of a platform
 * source set is declared for that source set (`project.dependencies.sourceSet.<name>`), and leaves the common
 * bundle when no common file imports it: there it would be asked of every target, and a crate published for
 * Windows alone does not resolve for the others.
 *
 * [importsBySourceSet] holds, per platform source set, the artifacts the files written to it import.
 * [commonImports] says whether a common file imports an artifact, in this run or already on disk; the first
 * argument is true for test source sets.
 */
internal fun synchronizeProjectSourceSetDependencies(
    projectNamespace: String?,
    existingToml: String,
    existingProps: String?,
    importsBySourceSet: Map<String, Collection<DiscoveredKotlinCrateArtifact>>,
    commonImports: (Boolean, DiscoveredKotlinCrateArtifact) -> Boolean,
): Pair<String, String?> {
    if (importsBySourceSet.isEmpty() || existingProps == null) return existingToml to existingProps
    if (isManualProtectedContent(existingToml) || isManualProtectedContent(existingProps)) return existingToml to existingProps
    val namespace = projectNamespace?.trim()?.removeSuffix(".")

    fun isSelf(art: DiscoveredKotlinCrateArtifact): Boolean =
        (namespace != null && (art.namespace == namespace || namespace.startsWith("${art.namespace}."))) ||
            (art.artifact == "rust-lang-kotlin" && isRustLangSelfProject(projectNamespace, existingProps))

    fun coord(art: DiscoveredKotlinCrateArtifact): String = "${art.group}:${art.artifact}"

    val (mainBundle, testBundle) = readGradleBundleConfig(existingProps)
    var toml = existingToml
    var props: String = existingProps
    for (sourceSet in importsBySourceSet.keys.sorted()) {
        val tests = sourceSet.endsWith("Test")
        val mainOfTest = if (tests) importsBySourceSet["${sourceSet.removeSuffix("Test")}Main"].orEmpty().map(::coord).toSet() else emptySet()
        for (art in importsBySourceSet.getValue(sourceSet).distinctBy(::coord).sortedBy { it.artifact }) {
            if (isSelf(art) || commonImports(false, art)) continue
            if (tests && (commonImports(true, art) || coord(art) in mainOfTest)) continue
            toml = ensureExternalLibraryInLibsVersionsToml(toml, art.group, art.artifact, art.version)
            val editor = TomlManifestEditor(toml)
            val alias = editor.findLibraryKey(coord(art)) ?: continue
            props = ensureSourceSetDependencyInGradleProperties(props, sourceSet, alias)
            val commonBundle = if (tests) testBundle else mainBundle
            if (commonBundle != null && editor.removeLibFromBundle(commonBundle, alias)) toml = editor.render()
        }
    }
    return toml to props
}

/** The platforms a feature is built for. The build takes, of these, the targets the feature has sources for. */
internal const val FEATURE_TARGETS_EVERY_PLATFORM: String = "jvm,android,native,js,wasmJs,wasmWasi"

/**
 * Tells the build what it needs to compile the crate's Cargo features (`FeaturePartitionPlugin` in the template's
 * `buildSrc`): their names in `project.features`, each feature's `targets`, and its `dependsOn`.
 *
 * A feature is built for every platform; the build leaves out a target the feature has no sources for. A feature
 * depends on the features Cargo's `[features]` table says it enables, and on a partition for
 * `any(feature = "a", feature = "b")` when it is, or enables, one of them. `project.features` lists a feature after
 * the ones it depends on, because the build can only tie a feature to compilations that already exist.
 *
 * Code gated on two features (`all(feature = "a", feature = "b")`) sits in the folder of one of them. That does
 * not make the one depend on the other: Cargo does not say so, and crates gate on both orders, which would make
 * the two depend on each other.
 *
 * [featurePartitions] maps the name of each feature folder written to the features its code is gated on.
 * A value already set in [existingProps] is kept.
 */
internal fun synchronizeProjectFeatureSettings(
    existingProps: String,
    featurePartitions: Map<String, Set<String>>,
    cargoFeatures: Map<String, List<String>>,
): String {
    if (featurePartitions.isEmpty() || isManualProtectedContent(existingProps)) return existingProps
    val written = featurePartitions.keys.sorted()
    val rawBySlug =
        (cargoFeatures.keys + featurePartitions.values.flatten()).associateBy(::sanitizePartitionSlug)

    fun enabledBy(start: Collection<String>): Set<String> {
        val on = linkedSetOf<String>()
        val pending = ArrayDeque(start)
        while (pending.isNotEmpty()) {
            val feature = pending.removeFirst()
            if (!on.add(feature)) continue
            // `dep:name` and `crate/feature` turn on something outside this crate's own features.
            cargoFeatures[feature].orEmpty().filter { it in cargoFeatures }.forEach(pending::addLast)
        }
        return on
    }

    fun isOn(partition: String, on: Set<String>): Boolean {
        val raw = rawBySlug[partition] ?: partition
        return raw in on || ("-or-" in raw && raw.split("-or-").any { it in on })
    }
    val dependsOn =
        written.associateWith { name ->
            if (name.startsWith("without-")) {
                emptyList()
            } else {
                val on = enabledBy(listOf(rawBySlug[name] ?: name))
                written.filter { other -> other != name && !other.startsWith("without-") && isOn(other, on) }
            }
        }
    val ordered = mutableListOf<String>()
    val remaining = written.toMutableList()
    while (remaining.isNotEmpty()) {
        // A cycle between features has no first member; take them in name order.
        val next = remaining.firstOrNull { name -> dependsOn.getValue(name).all { it in ordered } } ?: remaining.first()
        ordered += next
        remaining -= next
    }

    val lines = existingProps.trimEnd('\n').split('\n').toMutableList()

    fun keyAt(index: Int): String? {
        val trimmed = lines[index].trim()
        return if (trimmed.startsWith("#") || '=' !in trimmed) null else trimmed.substringBefore('=').trim()
    }

    fun valueAt(index: Int): String =
        lines[index]
            .removeSuffix("\r")
            .substringAfter('=')
            .trim()
    var featuresLine = lines.indices.lastOrNull { keyAt(it) == "project.features" }
    val listed = featuresLine?.let { valueAt(it).split(',').map(String::trim).filter(String::isNotEmpty) }.orEmpty()
    val names = (listed.filterNot { it in ordered } + ordered).joinToString(",")
    if (featuresLine == null) {
        lines += "project.features=$names"
        featuresLine = lines.lastIndex
    } else {
        lines[featuresLine] = "project.features=$names"
    }
    var insertAt = featuresLine + 1

    fun ensure(key: String, value: String) {
        val existing = lines.indices.lastOrNull { keyAt(it) == key }
        when {
            existing == null -> lines.add(insertAt++, "$key=$value")
            valueAt(existing).isEmpty() -> lines[existing] = "$key=$value"
        }
    }
    for (name in ordered) {
        ensure("project.feature.$name.targets", FEATURE_TARGETS_EVERY_PLATFORM)
        val needs = dependsOn.getValue(name).sortedBy(ordered::indexOf)
        if (needs.isNotEmpty()) ensure("project.feature.$name.dependsOn", needs.joinToString(","))
    }
    val updated = lines.joinToString("\n", postfix = "\n")
    return if (updated == existingProps || updated == "$existingProps\n") existingProps else updated
}

/** The architecture whose own source set [path], relative to the project root, is in; null when every one compiles it. */
internal fun architectureOfSourcePath(path: String): String? =
    path
        .takeIf { it.startsWith("src/targets/") }
        ?.removePrefix("src/targets/")
        ?.substringBefore('/')
        ?.takeIf { it == "aarch64" || it == "x86_64" }

/**
 * Tells the build that the code in `src/targets/<arch>` is a build of its own on the platforms whose one artifact runs
 * on every architecture. Native targets compile it in their main build and are not named.
 *
 * Android compiles a feature with its main code, and two architectures can declare the same names, so one Android
 * build holds one of them: `aarch64`, unless a build sets the two `targets` properties otherwise.
 *
 * A value already set in [existingProps] is kept.
 */
internal fun synchronizeProjectArchitectureSettings(existingProps: String, architectures: Set<String>): String {
    if (architectures.isEmpty() || isManualProtectedContent(existingProps)) return existingProps
    val lines = existingProps.trimEnd('\n').split('\n').toMutableList()

    fun indexOfKey(key: String): Int = lines.indexOfLast { !it.trimStart().startsWith("#") && '=' in it && it.substringBefore('=').trim() == key }

    var featuresLine = indexOfKey("project.features")
    val listed = if (featuresLine < 0) "" else lines[featuresLine].substringAfter('=')
    val names = (listed.split(',').map(String::trim).filter(String::isNotEmpty) + architectures.sorted()).distinct()
    if (featuresLine < 0) {
        lines += ""
        featuresLine = lines.lastIndex
    }
    lines[featuresLine] = "project.features=${names.joinToString(",")}"
    val missing =
        architectures
            .sorted()
            .flatMap { arch ->
                val folder = "src/targets/$arch"
                buildList {
                    add("dir" to folder)
                    // The build derives a feature's source set from its name in camel case, which drops the underscore.
                    if ('_' in arch) {
                        add("mainDir" to "$folder/${arch}Main")
                        add("testDir" to "$folder/${arch}Test")
                    }
                    add("targets" to if (arch == "aarch64") "jvm,android,js,wasmJs,wasmWasi" else "jvm,js,wasmJs,wasmWasi")
                }.map { (key, value) -> "project.feature.$arch.$key" to value }
            }.filter { (key, _) -> indexOfKey(key) < 0 }
    lines.addAll(featuresLine + 1, missing.map { (key, value) -> "$key=$value" })
    val updated = lines.joinToString("\n", postfix = "\n")
    return if (updated == existingProps || updated == "$existingProps\n") existingProps else updated
}

internal fun synchronizeProjectBenchmarkCatalog(
    projectNamespace: String?,
    existingToml: String,
    existingProps: String?,
    artifacts: Collection<DiscoveredKotlinCrateArtifact>,
): String {
    if (isManualProtectedContent(existingToml)) return existingToml
    val bundle =
        existingProps
            ?.lineSequence()
            ?.lastOrNull { it.substringBefore('=').trim() == "project.dependencies.commonBenchmarkBundle" }
            ?.substringAfter('=', "")
            ?.trim()
            ?.takeIf(String::isNotEmpty)
    val namespace = projectNamespace?.trim()?.removeSuffix(".")
    return artifacts
        .filterNot { artifact ->
            (namespace != null && (artifact.namespace == namespace || namespace.startsWith("${artifact.namespace}."))) ||
                (artifact.artifact == "rust-lang-kotlin" && isRustLangSelfProject(projectNamespace, existingProps))
        }.sortedBy { it.artifact }
        .fold(existingToml) { toml, artifact ->
            ensureExternalLibraryInLibsVersionsToml(
                tomlText = toml,
                group = artifact.group,
                artifact = artifact.artifact,
                version = artifact.version,
                targetBundles = listOfNotNull(bundle),
                createMissingBundles = setOfNotNull(bundle),
            )
        }
}

internal fun synchronizeProjectFeatureCatalog(
    projectNamespace: String?,
    existingToml: String,
    existingProps: String?,
    feature: String,
    tests: Boolean,
    artifacts: Collection<DiscoveredKotlinCrateArtifact>,
): Pair<String, String?> {
    if (isManualProtectedContent(existingToml)) return existingToml to existingProps
    val namespace = projectNamespace?.trim()?.removeSuffix(".")
    val external =
        artifacts
            .filterNot { art ->
                (namespace != null && (namespace == art.namespace || namespace.startsWith("${art.namespace}."))) ||
                    (art.artifact == "rust-lang-kotlin" && isRustLangSelfProject(projectNamespace, existingProps))
            }.distinctBy { "${it.group}:${it.artifact}" }
            .sortedBy { it.artifact }
    if (external.isEmpty()) return existingToml to existingProps

    val props =
        existingProps
            ?.lineSequence()
            ?.mapNotNull { line ->
                val trimmed = line.trim()
                val key = trimmed.substringBefore('=').trim()
                if (key.startsWith('#') || '=' !in trimmed) null else key to trimmed.substringAfter('=').trim()
            }?.toMap()
            .orEmpty()
    val propName = "project.feature.$feature.${if (tests) "testBundle" else "bundle"}"
    val configuredBundle = props[propName]?.takeIf(String::isNotBlank)
    val canWriteProps = existingProps != null && !isManualProtectedContent(existingProps)
    val bundle =
        configuredBundle ?: if (canWriteProps) {
            val project = props["project.name"]?.takeIf(String::isNotBlank) ?: "crate"
            "$project-$feature-${if (tests) "featureTest" else "featureMain"}".replace(Regex("[^a-zA-Z0-9_-]"), "-")
        } else {
            null
        }
    val updatedToml =
        external.fold(existingToml) { catalog, art ->
            ensureExternalLibraryInLibsVersionsToml(
                tomlText = catalog,
                group = art.group,
                artifact = art.artifact,
                version = art.version,
                targetBundles = listOfNotNull(bundle),
                createMissingBundles = setOfNotNull(bundle),
            )
        }
    val updatedProps =
        if (bundle != null && configuredBundle == null && canWriteProps) {
            val lines = requireNotNull(existingProps).trimEnd('\n').split('\n').toMutableList()
            val blankAssignment =
                lines.indexOfLast { line ->
                    '=' in line && line.substringBefore('=').trim() == propName
                }
            if (blankAssignment < 0) lines += "$propName=$bundle" else lines[blankAssignment] = "$propName=$bundle"
            lines.joinToString("\n", postfix = "\n")
        } else {
            existingProps
        }
    return updatedToml to updatedProps
}

public fun ensureFfiEnabledInGradleProperties(
    propsText: String,
    defaultFfiNamePascal: String? = null,
): String {
    val lines = propsText.split('\n').toMutableList()
    val requiredTrueKeys = setOf("project.ffi.native", "project.ffi.jvm", "project.ffi.napi")
    var anyFfiPreviouslyEnabled = false
    var projectName: String? = null
    for (rawLine in lines) {
        val trimmed = rawLine.trim()
        if (trimmed.startsWith("#") || '=' !in trimmed) continue
        val key = trimmed.substringBefore('=').trim()
        val value = trimmed.substringAfter('=').trim()
        if (key in requiredTrueKeys && value.equals("true", ignoreCase = true)) {
            anyFfiPreviouslyEnabled = true
        } else if (key == "project.name" && value.isNotEmpty()) {
            projectName = value
        }
    }
    for ((idx, rawLine) in lines.withIndex()) {
        val trimmed = rawLine.trim()
        if (trimmed.startsWith("#") || '=' !in trimmed) continue
        val key = trimmed.substringBefore('=').trim()
        val value = trimmed.substringAfter('=').trim()
        val cr = if (rawLine.endsWith('\r')) "\r" else ""
        if (key in requiredTrueKeys) {
            if (!value.equals("true", ignoreCase = true)) {
                lines[idx] = "$key=true$cr"
            }
        } else if (key == "project.ffi.name" && !defaultFfiNamePascal.isNullOrBlank()) {
            val isTemplatePlaceholder = value == "Ffi" && !anyFfiPreviouslyEnabled && projectName != "template"
            if (value.isEmpty() || isTemplatePlaceholder) {
                lines[idx] = "project.ffi.name=$defaultFfiNamePascal$cr"
            }
        }
    }
    return lines.joinToString("\n")
}

public fun synchronizeProjectFfiGradleProperties(
    existingProps: String?,
    defaultFfiNamePascal: String? = null,
    canUpdateProps: Boolean = true,
    writeProps: (String) -> Unit,
): Boolean {
    if (!canUpdateProps || existingProps == null || isManualProtectedContent(existingProps)) return false
    val updated = ensureFfiEnabledInGradleProperties(existingProps, defaultFfiNamePascal)
    if (updated == existingProps) return false
    writeProps(updated)
    return true
}
