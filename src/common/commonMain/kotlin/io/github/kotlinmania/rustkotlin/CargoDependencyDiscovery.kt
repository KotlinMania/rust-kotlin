package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.files.Path as KmPath

public enum class CargoDepSection {
    MAIN,
    DEV,
    BUILD,
    WORKSPACE,
}

public data class CargoDependencySpec(
    val rustAlias: String,
    val packageName: String,
    val section: CargoDepSection,
    val isLocalPathDep: Boolean = false,
    val localPaths: Set<String> = emptySet(),
)

public data class CargoManifestInfo(
    val packageName: String? = null,
    val dependencies: List<CargoDependencySpec> = emptyList(),
    val workspaceMemberPaths: List<String> = emptyList(),
    val libraryPath: String? = null,
    val directMainPathAliases: Set<String> = emptySet(),
    val libraryName: String? = null,
    val integrationTestTargets: List<CargoIntegrationTestTarget> = emptyList(),
    /** Cargo's `autotests`: unless the package table sets it false, each file in `tests` is a test target. */
    val autoDiscoversTests: Boolean = true,
    /** The `[features]` table: each feature with what it turns on, in the manifest's order. */
    val features: Map<String, List<String>> = emptyMap(),
)

public data class CargoIntegrationTestTarget(
    val name: String,
    val path: String? = null,
    val harness: Boolean = true,
    val requiredFeatures: Set<String> = emptySet(),
)

public data class ResolvedRustPathDependency(
    val rustAlias: String,
    val packageName: String,
    val libInputPath: String,
    val sourceRoot: String,
)

public data class DiscoveredKotlinCrateArtifact(
    val crateKey: String,
    val group: String,
    val artifact: String,
    val version: String,
    val namespace: String,
    val repoRoot: String? = null,
)

public data class CargoDependencyDiscoveryResult(
    val resolvedCrates: Map<String, DiscoveredKotlinCrateArtifact> = emptyMap(),
    val crateNamespaces: Map<String, String> = emptyMap(),
    val missingCargoDeps: List<CargoDependencySpec> = emptyList(),
    val allAvailableByNamespace: Map<String, DiscoveredKotlinCrateArtifact> = emptyMap(),
    val localWorkspaceCrateAliases: Set<String> = emptySet(),
    val rustPathDependencies: List<ResolvedRustPathDependency> = emptyList(),
    /** The `[features]` table of the crate being translated. */
    val cargoFeatures: Map<String, List<String>> = emptyMap(),
)

public fun parseCargoTomlManifest(cargoTomlText: String): CargoManifestInfo {
    var packageName: String? = null
    var libraryPath: String? = null
    var libraryName: String? = null
    var autoDiscoversTests = true
    val integrationTestTargets = mutableListOf<CargoIntegrationTestTarget>()
    var inTestTable = false
    var testName: String? = null
    var testPath: String? = null
    var testHarness = true
    val testRequiredFeatures = linkedSetOf<String>()
    var inTestRequiredFeaturesArray = false
    val workspaceMembers = linkedSetOf<String>()
    val depsByAlias = linkedMapOf<String, CargoDependencySpec>()
    val directMainPathAliases = linkedSetOf<String>()
    var currentSection: List<String> = emptyList()
    var inWorkspaceMembersArray = false
    val features = linkedMapOf<String, MutableList<String>>()
    var openFeatureArray: String? = null

    fun recordTestTarget() {
        if (!inTestTable) return
        testName?.let { integrationTestTargets += CargoIntegrationTestTarget(it, testPath, testHarness, testRequiredFeatures.toSet()) }
        testName = null
        testPath = null
        testHarness = true
        testRequiredFeatures.clear()
        inTestRequiredFeaturesArray = false
    }

    fun depSectionFor(name: String): CargoDepSection? =
        when (name) {
            "dependencies" -> CargoDepSection.MAIN
            "dev-dependencies" -> CargoDepSection.DEV
            "build-dependencies" -> CargoDepSection.BUILD
            else -> null
        }

    fun recordDep(
        rawAlias: String,
        rawPkg: String?,
        section: CargoDepSection,
        isPathDep: Boolean,
        declaredPath: String? = null,
    ) {
        val cleanAlias = rawAlias.trim().replace('-', '_')
        if (cleanAlias.isEmpty()) return
        val pkgName = rawPkg?.trim()?.takeIf { it.isNotEmpty() } ?: rawAlias.trim()
        if (declaredPath != null && currentSection.firstOrNull() == "dependencies") {
            directMainPathAliases += cleanAlias
        }
        val existing = depsByAlias[cleanAlias]
        if (existing == null) {
            depsByAlias[cleanAlias] =
                CargoDependencySpec(
                    rustAlias = cleanAlias,
                    packageName = pkgName,
                    section = section,
                    isLocalPathDep = isPathDep,
                    localPaths = setOfNotNull(declaredPath),
                )
        } else {
            val mergedSection =
                if (existing.section == CargoDepSection.MAIN || section == CargoDepSection.MAIN) {
                    CargoDepSection.MAIN
                } else {
                    existing.section
                }
            val mergedPkg = if (rawPkg != null) pkgName else existing.packageName
            depsByAlias[cleanAlias] =
                existing.copy(
                    packageName = mergedPkg,
                    section = mergedSection,
                    isLocalPathDep = existing.isLocalPathDep || isPathDep,
                    localPaths = existing.localPaths + setOfNotNull(declaredPath),
                )
        }
    }

    fun resolveDirectSection(segs: List<String>): CargoDepSection? =
        when {
            segs.size == 1 -> depSectionFor(segs[0])
            segs == listOf("workspace", "dependencies") -> CargoDepSection.WORKSPACE
            segs.size == 3 && segs[0] == "target" -> depSectionFor(segs[2])
            else -> null
        }

    fun resolveSubtableDep(segs: List<String>): Pair<CargoDepSection, String>? =
        when {
            segs.size == 2 && depSectionFor(segs[0]) != null -> depSectionFor(segs[0])!! to segs[1]
            segs.size == 3 && segs[0] == "workspace" && segs[1] == "dependencies" -> CargoDepSection.WORKSPACE to segs[2]
            segs.size == 4 && segs[0] == "target" && depSectionFor(segs[2]) != null -> depSectionFor(segs[2])!! to segs[3]
            else -> null
        }

    for (rawLine in cargoTomlText.lineSequence()) {
        val view = TomlTokenizer.analyzeLine(rawLine)
        val headerSegs = view.sectionHeaderSegments()
        if (headerSegs != null) {
            recordTestTarget()
            inTestTable = headerSegs == listOf("test") && view.isArrayOfTablesHeader()
            currentSection = headerSegs
            inWorkspaceMembersArray = false
            openFeatureArray = null
            resolveSubtableDep(headerSegs)?.let { (sec, alias) ->
                recordDep(alias, rawPkg = null, section = sec, isPathDep = false)
            }
            continue
        }
        if (inTestRequiredFeaturesArray) {
            view.tokens.filterIsInstance<TomlLexToken.StringLit>().mapTo(testRequiredFeatures) { it.value }
            inTestRequiredFeaturesArray = view.lastCloseBracketToken() == null
            continue
        }
        if (inWorkspaceMembersArray) {
            for (tok in view.tokens) {
                if (tok is TomlLexToken.StringLit && tok.value.isNotBlank()) {
                    workspaceMembers += tok.value
                }
            }
            if (view.lastCloseBracketToken() != null) {
                inWorkspaceMembersArray = false
            }
            continue
        }
        openFeatureArray?.let { feature ->
            view.tokens.filterIsInstance<TomlLexToken.StringLit>().mapTo(features.getValue(feature)) { it.value }
            if (view.lastCloseBracketToken() != null) openFeatureArray = null
            continue
        }
        val key = view.assignmentKey() ?: continue
        if (currentSection == listOf("features")) {
            val enabled = features.getOrPut(key) { mutableListOf() }
            if (view.hasOpenBracketAfterEquals()) {
                view.tokens
                    .dropWhile { it !is TomlLexToken.LBracket }
                    .filterIsInstance<TomlLexToken.StringLit>()
                    .mapTo(enabled) { it.value }
                if (view.lastCloseBracketToken() == null) openFeatureArray = key
            }
            continue
        }
        if (inTestTable) {
            when (key) {
                "name" -> testName = view.assignedStringValue()
                "path" -> testPath = view.assignedStringValue()
                "harness" -> testHarness = view.assignedBooleanValue() ?: true
                "required-features" ->
                    if (view.hasOpenBracketAfterEquals()) {
                        view.tokens
                            .dropWhile { it !is TomlLexToken.LBracket }
                            .filterIsInstance<TomlLexToken.StringLit>()
                            .mapTo(testRequiredFeatures) { it.value }
                        inTestRequiredFeaturesArray = view.lastCloseBracketToken() == null
                    }
            }
            continue
        }
        if (currentSection == listOf("package") && key == "name") {
            val valStr = view.assignedStringValue()
            if (valStr != null) packageName = valStr
            continue
        }
        if (currentSection == listOf("package") && key == "autotests") {
            view.assignedBooleanValue()?.let { autoDiscoversTests = it }
            continue
        }
        if (currentSection == listOf("lib")) {
            when (key) {
                "path" -> libraryPath = view.assignedStringValue()
                "name" -> libraryName = view.assignedStringValue()
            }
            continue
        }
        if (currentSection == listOf("workspace") && key == "members" && view.hasOpenBracketAfterEquals()) {
            val eqIdx = view.tokens.indexOfFirst { it is TomlLexToken.Equals }
            if (eqIdx >= 0) {
                for (tok in view.tokens.drop(eqIdx + 1)) {
                    if (tok is TomlLexToken.StringLit && tok.value.isNotBlank()) {
                        workspaceMembers += tok.value
                    }
                }
            }
            if (view.lastCloseBracketToken() == null) {
                inWorkspaceMembersArray = true
            }
            continue
        }
        val directSec = resolveDirectSection(currentSection)
        if (directSec != null) {
            val aliasPart = key.substringBefore('.')
            val propPart = if ('.' in key) key.substringAfter('.') else null
            val pkgOverride =
                if (propPart == "package") {
                    view.assignedStringValue()
                } else {
                    view.inlineStringProperty("package")
                }
            val path = if (propPart == "path") view.assignedStringValue() else view.inlineStringProperty("path")
            recordDep(aliasPart, pkgOverride, directSec, propPart == "path" || path != null, path)
            continue
        }
        val subtable = resolveSubtableDep(currentSection)
        if (subtable != null) {
            val (sec, alias) = subtable
            val pkgOverride = if (key == "package") view.assignedStringValue() else null
            val isPathDep = key == "path"
            if (pkgOverride != null || isPathDep) {
                val path = if (isPathDep) view.assignedStringValue() else null
                recordDep(alias, pkgOverride, sec, isPathDep, path)
            }
        }
    }
    recordTestTarget()

    return CargoManifestInfo(
        packageName = packageName,
        dependencies = depsByAlias.values.toList(),
        workspaceMemberPaths = workspaceMembers.toList(),
        libraryPath = libraryPath,
        directMainPathAliases = directMainPathAliases,
        libraryName = libraryName,
        integrationTestTargets = integrationTestTargets,
        autoDiscoversTests = autoDiscoversTests,
        features = features,
    )
}

public fun parseCargoTomlDependencies(cargoTomlText: String): List<CargoDependencySpec> =
    parseCargoTomlManifest(cargoTomlText).dependencies

private fun resolveRustPathDependencies(
    consumerManifestPath: KmPath,
    consumerManifest: CargoManifestInfo,
): List<ResolvedRustPathDependency> {
    val consumerRoot = consumerManifestPath.parent ?: return emptyList()
    return consumerManifest.dependencies.mapNotNull { dependency ->
        if (dependency.rustAlias !in consumerManifest.directMainPathAliases) return@mapNotNull null
        val dependencyPath = dependency.localPaths.singleOrNull() ?: return@mapNotNull null
        val dependencyRoot = KmPath(consumerRoot, dependencyPath)
        val manifestPath = KmPath(dependencyRoot, "Cargo.toml").takeIf(::isKmRegularFile) ?: return@mapNotNull null
        val manifest = parseCargoTomlManifest(readKmFileText(manifestPath))
        if (manifest.packageName != dependency.packageName) return@mapNotNull null
        val entry = KmPath(dependencyRoot, manifest.libraryPath ?: "src/lib.rs").takeIf(::isKmRegularFile) ?: return@mapNotNull null
        val canonicalEntry = SystemFileSystem.resolve(entry)
        val sourceRoot = canonicalEntry.parent ?: return@mapNotNull null
        ResolvedRustPathDependency(dependency.rustAlias, dependency.packageName, canonicalEntry.toString(), sourceRoot.toString())
    }
}

internal fun CargoDependencyDiscoveryResult.resolveWorkspaceRustStdDependency(stdNamespace: String): ResolvedRustPathDependency? {
    val runtimeNamespace = stdNamespace.removeSuffix(".std")
    if (runtimeNamespace == stdNamespace) return null
    val repo = allAvailableByNamespace[runtimeNamespace]?.repoRoot ?: return null
    val tmp = KmPath(repo, "tmp").takeIf(::isKmDirectory) ?: return null
    val candidates =
        SystemFileSystem.list(tmp).mapNotNull { upstream ->
            val std = KmPath(upstream, "library/std")
            val manifest = KmPath(std, "Cargo.toml").takeIf(::isKmRegularFile) ?: return@mapNotNull null
            val info = parseCargoTomlManifest(readKmFileText(manifest))
            if (info.packageName != "std") return@mapNotNull null
            val entry = KmPath(std, info.libraryPath ?: "src/lib.rs").takeIf(::isKmRegularFile) ?: return@mapNotNull null
            upstream.name to SystemFileSystem.resolve(entry)
        }
    val entry =
        candidates.singleOrNull { it.first == "rust" }?.second
            ?: candidates.map { it.second }.distinct().singleOrNull() ?: return null
    val sourceRoot = entry.parent ?: return null
    return ResolvedRustPathDependency("std", "std", entry.toString(), sourceRoot.toString())
}

private fun extractXmlTagValue(xml: String, tag: String): String? {
    val open = "<$tag>"
    val close = "</$tag>"
    val start = xml.indexOf(open)
    if (start < 0) return null
    val end = xml.indexOf(close, start + open.length)
    if (end < 0) return null
    return xml.substring(start + open.length, end).trim().takeIf { it.isNotEmpty() }
}

private fun extractAllXmlTagValues(xml: String, tag: String): List<String> {
    val open = "<$tag>"
    val close = "</$tag>"
    val out = mutableListOf<String>()
    var idx = 0
    while (idx < xml.length) {
        val start = xml.indexOf(open, idx)
        if (start < 0) break
        val end = xml.indexOf(close, start + open.length)
        if (end < 0) break
        xml
            .substring(start + open.length, end)
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let { out += it }
        idx = end + close.length
    }
    return out
}

internal fun parseMavenMetadataLocalVersion(xmlText: String): String? {
    extractXmlTagValue(xmlText, "release")?.let { return it }
    extractXmlTagValue(xmlText, "latest")?.let { return it }
    val versions = extractAllXmlTagValues(xmlText, "version")
    if (versions.isEmpty()) return null
    return versions.reduce { best, cand ->
        if (isSemverOlderThan(best, cand)) cand else best
    }
}

private fun parseGradlePropertyValue(propsText: String, targetKey: String): String? {
    for (rawLine in propsText.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#") || '=' !in line) continue
        if (line.substringBefore('=').trim() == targetKey) {
            return line.substringAfter('=').trim().takeIf { it.isNotEmpty() }
        }
    }
    return null
}

private fun candidateLookupKeysForStem(rawStem: String): List<String> {
    val clean = rawStem.trim().removeSuffix("-kotlin").removeSuffix("_kotlin")
    if (clean.isEmpty()) return emptyList()
    val snake = clean.replace('-', '_').lowercase()
    val flat = rustModuleIdentToKotlin(snake)
    return listOf(snake, flat, clean.lowercase()).distinct()
}

internal fun resolveDefaultMavenKotlinmaniaDir(explicitDir: String? = null): KmPath? {
    if (!explicitDir.isNullOrBlank()) {
        val p = KmPath(explicitDir)
        return p.takeIf(::isKmDirectory)
    }
    val home =
        readPlatformEnvironmentVariable("HOME")
            ?: readPlatformEnvironmentVariable("USERPROFILE")
            ?: return null
    val candidate = KmPath(home, ".m2/repository/io/github/kotlinmania")
    return candidate.takeIf(::isKmDirectory)
}

private val cargoDiscoveryCache = linkedMapOf<String, CargoDependencyDiscoveryResult>()

internal fun clearCargoDiscoveryCache() {
    cargoDiscoveryCache.clear()
}

internal fun discoverWorkspaceAndMavenKotlinCrates(
    workspaceRoot: KmPath?,
    mavenKotlinmaniaDir: KmPath?,
): Pair<Map<String, DiscoveredKotlinCrateArtifact>, Map<String, DiscoveredKotlinCrateArtifact>> {
    val byKey = linkedMapOf<String, DiscoveredKotlinCrateArtifact>()
    val byNamespace = linkedMapOf<String, DiscoveredKotlinCrateArtifact>()

    fun register(artifact: DiscoveredKotlinCrateArtifact, extraStems: List<String> = emptyList()) {
        val existingNs = byNamespace[artifact.namespace]
        val merged =
            if (existingNs != null) {
                val chosenVersion =
                    if (isSemverOlderThan(existingNs.version, artifact.version)) artifact.version else existingNs.version
                existingNs.copy(
                    version = chosenVersion,
                    repoRoot = existingNs.repoRoot ?: artifact.repoRoot,
                )
            } else {
                artifact
            }
        byNamespace[merged.namespace] = merged
        val stems =
            buildList {
                add(merged.crateKey)
                add(merged.artifact)
                add(merged.namespace.substringAfterLast('.'))
                addAll(extraStems)
            }
        for (stem in stems) {
            for (k in candidateLookupKeysForStem(stem)) {
                val prev = byKey[k]
                if (prev == null || (prev.repoRoot == null && merged.repoRoot != null) || isSemverOlderThan(prev.version, merged.version)) {
                    byKey[k] = merged
                }
            }
        }
    }

    if (workspaceRoot != null && isKmDirectory(workspaceRoot)) {
        for (dir in SystemFileSystem.list(workspaceRoot).sortedBy { it.name }) {
            if (!isKmDirectory(dir) || !dir.name.endsWith("-kotlin")) continue
            val gradlePropsPath = KmPath(dir, "gradle.properties").takeIf(::isKmRegularFile)
            val rkPropsPath = KmPath(dir, "rustkotlin.properties").takeIf(::isKmRegularFile)
            val gradlePropsText = gradlePropsPath?.let(::readKmFileText)
            val rkPropsText = rkPropsPath?.let(::readKmFileText)
            val parsedProps =
                when {
                    rkPropsText != null && gradlePropsText != null -> {
                        val base = parseRustKotlinProperties(gradlePropsText)
                        val over = parseRustKotlinProperties(rkPropsText)
                        base.copy(
                            projectGroup = over.projectGroup ?: base.projectGroup,
                            projectName = over.projectName ?: base.projectName,
                            projectNamespace = over.projectNamespace ?: base.projectNamespace,
                        )
                    }
                    rkPropsText != null -> parseRustKotlinProperties(rkPropsText)
                    gradlePropsText != null -> parseRustKotlinProperties(gradlePropsText)
                    else -> null
                }
            val group = parsedProps?.projectGroup?.trim()?.takeIf { it.isNotEmpty() } ?: "io.github.kotlinmania"
            val artifactName = parsedProps?.projectName?.trim()?.takeIf { it.isNotEmpty() } ?: dir.name
            val stem = artifactName.removeSuffix("-kotlin")
            val crateKey = stem.replace('-', '_').lowercase()
            val namespace =
                parsedProps
                    ?.projectNamespace
                    ?.trim()
                    ?.removeSuffix(".")
                    ?.takeIf { it.isNotEmpty() }
                    ?: "$group.${rustModuleIdentToKotlin(crateKey)}"
            val version =
                gradlePropsText?.let { parseGradlePropertyValue(it, "project.version") }
                    ?: rkPropsText?.let { parseGradlePropertyValue(it, "project.version") }
                    ?: "0.1.0"
            register(
                DiscoveredKotlinCrateArtifact(
                    crateKey = crateKey,
                    group = group,
                    artifact = artifactName,
                    version = version,
                    namespace = namespace,
                    repoRoot = dir.toString().replace('\\', '/'),
                ),
                extraStems = listOf(dir.name),
            )
        }
    }

    if (mavenKotlinmaniaDir != null && isKmDirectory(mavenKotlinmaniaDir)) {
        for (entry in SystemFileSystem.list(mavenKotlinmaniaDir).sortedBy { it.name }) {
            if (!isKmDirectory(entry) || !entry.name.endsWith("-kotlin")) continue
            val artifactName = entry.name
            val metaFile = KmPath(entry, "maven-metadata-local.xml").takeIf(::isKmRegularFile)
            val version =
                metaFile?.let { parseMavenMetadataLocalVersion(readKmFileText(it)) }
                    ?: SystemFileSystem
                        .list(entry)
                        .filter(::isKmDirectory)
                        .map { it.name }
                        .filter { parseSemverComparisonKey(it) != null }
                        .reduceOrNull { best, cand -> if (isSemverOlderThan(best, cand)) cand else best }
                    ?: continue
            val stem = artifactName.removeSuffix("-kotlin")
            val crateKey = stem.replace('-', '_').lowercase()
            val existingForKey = byKey[crateKey] ?: byKey[rustModuleIdentToKotlin(crateKey)]
            val namespace = existingForKey?.namespace ?: "io.github.kotlinmania.${rustModuleIdentToKotlin(crateKey)}"
            register(
                DiscoveredKotlinCrateArtifact(
                    crateKey = crateKey,
                    group = existingForKey?.group ?: "io.github.kotlinmania",
                    artifact = artifactName,
                    version = version,
                    namespace = namespace,
                    repoRoot = existingForKey?.repoRoot,
                ),
            )
        }
    }

    return byKey to byNamespace
}

public fun discoverCargoDependenciesFromDisk(
    anchorPath: String?,
    extraWorkspaceRoot: String? = null,
    mavenLocalRepoDir: String? = null,
): CargoDependencyDiscoveryResult {
    if (anchorPath.isNullOrBlank()) return CargoDependencyDiscoveryResult()
    val startDir = KmPathFileTreeNavigator.startingDirectory(KmPath(anchorPath)) ?: return CargoDependencyDiscoveryResult()

    var currentAnchorRepo: KmPath? = null
    var workspaceRoot: KmPath? = extraWorkspaceRoot?.takeIf { it.isNotBlank() }?.let(::KmPath)?.takeIf(::isKmDirectory)
    val cargoTomlPaths = linkedSetOf<KmPath>()
    var cur: KmPath? = startDir
    var depth = 0
    while (cur != null && depth < 24) {
        KmPath(cur, "Cargo.toml").takeIf(::isKmRegularFile)?.let { cargoTomlPaths += it }
        val hasRepoMarker =
            isKmRegularFile(KmPath(cur, "rustkotlin.properties")) ||
                isKmRegularFile(KmPath(cur, "gradle.properties")) ||
                isKmRegularFile(KmPath(cur, "build.gradle.kts"))
        if (hasRepoMarker) {
            currentAnchorRepo = cur
            if (workspaceRoot == null) {
                workspaceRoot = cur.parent?.takeIf(::isKmDirectory)
            }
            break
        }
        cur = cur.parent
        depth++
    }
    if (workspaceRoot == null && currentAnchorRepo != null) {
        workspaceRoot = currentAnchorRepo.parent?.takeIf(::isKmDirectory)
    }

    val mavenDir = resolveDefaultMavenKotlinmaniaDir(mavenLocalRepoDir)
    val cacheKey =
        listOf(
            startDir.toString().replace('\\', '/'),
            workspaceRoot?.toString()?.replace('\\', '/').orEmpty(),
            mavenDir?.toString()?.replace('\\', '/').orEmpty(),
        ).joinToString("|")
    cargoDiscoveryCache[cacheKey]?.let { return it }

    val manifests = mutableListOf<Pair<KmPath, CargoManifestInfo>>()
    val visitedTomls = hashSetOf<String>()
    val queue = ArrayDeque<KmPath>()
    cargoTomlPaths.forEach { queue.addLast(it) }
    while (queue.isNotEmpty()) {
        val tomlPath = queue.removeFirst()
        val norm = tomlPath.toString().replace('\\', '/')
        if (!visitedTomls.add(norm)) continue
        val info = parseCargoTomlManifest(readKmFileText(tomlPath))
        manifests += tomlPath to info
        val baseDir = tomlPath.parent
        if (baseDir != null) {
            for (memberRel in info.workspaceMemberPaths) {
                if ('*' in memberRel) continue
                val memberToml = KmPath(baseDir, "$memberRel/Cargo.toml").takeIf(::isKmRegularFile)
                if (memberToml != null) {
                    queue.addLast(memberToml)
                }
            }
        }
    }

    val localWorkspaceCrates = linkedSetOf<String>()
    val inBatchMemberKeys = linkedSetOf<String>()
    val localWorkspaceCrateAliases = linkedSetOf<String>()
    val allDeps = linkedMapOf<String, CargoDependencySpec>()
    val anchorDirNorm = startDir.toString().replace('\\', '/').trimEnd('/')
    for ((tomlPath, info) in manifests) {
        val tomlDirNorm =
            tomlPath.parent
                ?.toString()
                ?.replace('\\', '/')
                ?.trimEnd('/')
                .orEmpty()
        val isInBatchScope =
            tomlDirNorm.isNotEmpty() &&
                (
                    tomlDirNorm == anchorDirNorm ||
                        tomlDirNorm.startsWith("$anchorDirNorm/") ||
                        anchorDirNorm.startsWith("$tomlDirNorm/")
                )
        info.packageName?.let { pkg ->
            val keys = candidateLookupKeysForStem(pkg)
            localWorkspaceCrates += keys
            if (isInBatchScope) {
                inBatchMemberKeys += keys
                localWorkspaceCrateAliases += pkg.replace('-', '_')
            }
        }
    }
    for ((_, info) in manifests) {
        for (dep in info.dependencies) {
            if (dep.isLocalPathDep) {
                localWorkspaceCrates += candidateLookupKeysForStem(dep.rustAlias)
                localWorkspaceCrates += candidateLookupKeysForStem(dep.packageName)
                if (candidateLookupKeysForStem(dep.packageName).any { it in inBatchMemberKeys }) {
                    localWorkspaceCrateAliases += dep.rustAlias.replace('-', '_')
                }
            }
            val prev = allDeps[dep.rustAlias]
            if (prev == null || (prev.section != CargoDepSection.MAIN && dep.section == CargoDepSection.MAIN)) {
                allDeps[dep.rustAlias] = dep
            } else if (dep.isLocalPathDep && !prev.isLocalPathDep) {
                allDeps[dep.rustAlias] = prev.copy(isLocalPathDep = true)
            }
        }
    }

    val (availableByKey, availableByNamespace) = discoverWorkspaceAndMavenKotlinCrates(workspaceRoot, mavenDir)
    val resolvedCrates = linkedMapOf<String, DiscoveredKotlinCrateArtifact>()
    val crateNamespaces = linkedMapOf<String, String>()
    val missingCargoDeps = mutableListOf<CargoDependencySpec>()

    for (dep in allDeps.values) {
        val lookupKeys =
            (candidateLookupKeysForStem(dep.packageName) + candidateLookupKeysForStem(dep.rustAlias)).distinct()
        if (dep.isLocalPathDep || lookupKeys.any { it in localWorkspaceCrates }) continue
        val matched = lookupKeys.firstNotNullOfOrNull { availableByKey[it] }
        if (matched != null) {
            val aliasKey = dep.rustAlias.replace('-', '_')
            val flatAliasKey = rustModuleIdentToKotlin(aliasKey)
            resolvedCrates[aliasKey] = matched
            resolvedCrates[flatAliasKey] = matched
            crateNamespaces[aliasKey] = matched.namespace
            crateNamespaces[flatAliasKey] = matched.namespace
        } else {
            missingCargoDeps += dep
            val pkgKey = rustModuleIdentToKotlin(dep.packageName.replace('-', '_'))
            val aliasKey = dep.rustAlias.replace('-', '_')
            val flatAliasKey = rustModuleIdentToKotlin(aliasKey)
            if (pkgKey.isNotEmpty() && pkgKey != flatAliasKey) {
                val canonicalNs = "io.github.kotlinmania.$pkgKey"
                crateNamespaces[aliasKey] = canonicalNs
                crateNamespaces[flatAliasKey] = canonicalNs
            }
        }
    }

    val result =
        CargoDependencyDiscoveryResult(
            resolvedCrates = resolvedCrates,
            crateNamespaces = crateNamespaces,
            missingCargoDeps = missingCargoDeps,
            allAvailableByNamespace = availableByNamespace,
            localWorkspaceCrateAliases = localWorkspaceCrateAliases,
            rustPathDependencies =
                manifests
                    .firstOrNull { (manifestPath, manifest) -> manifestPath in cargoTomlPaths && manifest.packageName != null }
                    ?.let { (manifestPath, manifest) -> resolveRustPathDependencies(manifestPath, manifest) }
                    .orEmpty(),
            cargoFeatures =
                manifests
                    .firstOrNull { (manifestPath, manifest) -> manifestPath in cargoTomlPaths && manifest.packageName != null }
                    ?.second
                    ?.features
                    .orEmpty(),
        )
    cargoDiscoveryCache[cacheKey] = result
    return result
}
