package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.UseTree
import io.github.kotlinmania.syn.Visibility

internal data class UseLeaf(
    val segments: List<String>,
    val alias: String?,
    val isSelfImport: Boolean,
)

private val EXTERNAL_REEXPORT_SEARCH_CRATES: List<String>
    get() = activeRules().stringList("externalReexportSearchCrates")

internal fun KotlinJ2KEmitter.normalizeNetcLibcSegments(segs: List<String>): List<String> =
    if (segs.firstOrNull()?.removePrefix("r#") == "netc" &&
        (
            headerContext.crateNamespaces["libc"] != null ||
                headerContext.packageName?.startsWith("io.github.kotlinmania.rustlang.") == true
        )
    ) {
        listOf("libc") + segs.drop(1)
    } else {
        segs
    }

internal fun KotlinJ2KEmitter.isImportedTypeLeaf(lastSeg: String, boundRawAlias: String?, isSelfImport: Boolean): Boolean =
    UseItemImportEmitter(this).isImportedTypeLeaf(lastSeg, boundRawAlias, isSelfImport)

internal fun KotlinJ2KEmitter.isKnownFunctionLeafIdent(rawSeg: String): Boolean =
    UseItemImportEmitter(this).isKnownFunctionLeafIdent(rawSeg)

internal fun KotlinJ2KEmitter.isImportedScreamingConstLeaf(lastSeg: String, boundRawAlias: String?, isSelfImport: Boolean): Boolean =
    UseItemImportEmitter(this).isImportedScreamingConstLeaf(lastSeg, boundRawAlias, isSelfImport)

internal fun KotlinJ2KEmitter.registerUseItemInScope(item: Item.Use) {
    UseItemImportEmitter(this).registerInScope(item)
}

internal fun KotlinJ2KEmitter.currentNamespacePrefix(): String? =
    headerContext.projectNamespace
        ?.trim()
        ?.removeSuffix(".")
        ?.takeIf { it.isNotEmpty() }
        ?: headerContext.packageName
            ?.trim()
            ?.removeSuffix(".")
            ?.takeIf { it.isNotEmpty() && headerContext.portLintSourcePath?.contains('/') != true }
        ?: headerContext.projectGroup
            ?.trim()
            ?.removeSuffix(".")
            ?.takeIf { it.isNotEmpty() }

internal fun KotlinJ2KEmitter.currentSubpackageString(): String {
    val pkg = headerContext.packageName?.trim()?.removeSuffix(".") ?: return ""
    val ns = currentNamespacePrefix() ?: return ""
    return when {
        pkg == ns -> ""
        pkg.startsWith("$ns.") -> pkg.removePrefix("$ns.")
        else -> ""
    }
}

private fun KotlinJ2KEmitter.sourceModuleSegments(kotlinPackageSegments: List<String>): List<String> {
    val path = (headerContext.sourceFilePath ?: headerContext.portLintSourcePath)?.replace('\\', '/') ?: return kotlinPackageSegments
    val source =
        headerContext.crateSharedModuleFiles
            .asSequence()
            .filter { path == it || path.endsWith("/$it") }
            .maxByOrNull { it.length } ?: return kotlinPackageSegments
    val sourceDir =
        source
            .substringBeforeLast('/', missingDelimiterValue = "")
            .split('/')
            .filter { it.isNotEmpty() }
            .map { rustModuleIdentToKotlin(it.replace('-', '_')) }
    if (sourceDir != kotlinPackageSegments) return kotlinPackageSegments
    // A file module can share its parent's Kotlin package while keeping its Rust `super`.
    return sourceDir + rustModuleIdentToKotlin(source.substringAfterLast('/').substringBeforeLast('.').replace('-', '_'))
}

private val AFFINITY_APPLE_OS: Set<String> = setOf("macos", "ios", "tvos", "watchos", "visionos")
private val AFFINITY_WASI_OS: Set<String> = setOf("wasi", "wasm32", "wasm64", "wasm32-wasi")

private fun libcArchAffinitySeg(targetArch: String?): String =
    when (targetArch) {
        "x86_64", "x86_64h" -> "x8664"
        "x86", "i686", "i586", "i386" -> "x86"
        "aarch64" -> "aarch64"
        "arm", "armv7", "armv5te" -> "arm"
        "powerpc64" -> "powerpc64"
        "powerpc" -> "powerpc"
        "riscv64" -> "riscv64"
        "riscv32" -> "riscv32"
        "mips64" -> "mips64"
        "mips", "mips32" -> "mips"
        "s390x" -> "s390x"
        "sparc64" -> "sparc64"
        "sparc" -> "sparc"
        "loongarch64" -> "loongarch64"
        "csky" -> "csky"
        "m68k" -> "m68k"
        "hexagon" -> "hexagon"
        else -> ""
    }

private fun libcWidthAffinitySeg(pointerWidth: Int): String =
    when (pointerWidth) {
        64 -> "b64"
        32 -> "b32"
        16 -> "b16"
        else -> ""
    }

/**
 * Derives a synthetic platform subpackage — relative to an external crate's root namespace —
 * encoding the active [CfgTargetProfile], suitable for [SubpackageAffinityScorer] matching
 * against platform-split backends such as the `libc` `unix.bsd.apple` /
 * `unix.linuxlike.linux.gnu` / `windows` / `fuchsia` hierarchy.
 *
 * A target family or Apple vendor can select a shared platform package without a specific OS.
 */
internal fun cfgTargetPlatformAffinitySubpackage(profile: CfgTargetProfile): String {
    val p = profile
    val os = p.targetOs
    val fams = p.targetFamilies.orEmpty()
    val env = p.targetEnv
    val width = libcWidthAffinitySeg(p.pointerWidth)
    val arch = libcArchAffinitySeg(p.targetArch)
    val envSeg = env?.takeIf { it.isNotEmpty() }
    fun join(vararg segs: String) = segs.filter { it.isNotEmpty() }.joinToString(".")
    return when {
        os == "windows" || "windows" in fams ->
            join(
                "windows",
                if (env == "msvc") {
                    "msvc"
                } else if (env == "gnu") {
                    "gnu"
                } else {
                    ""
                },
                arch,
            )
        os in AFFINITY_APPLE_OS || p.targetVendor == "apple" -> join("unix", "bsd", "apple", width, arch)
        os == "linux" -> join("unix", "linuxlike", "linux", envSeg ?: "gnu", width, arch)
        os == "android" -> join("unix", "linuxlike", "android", width, arch)
        os == "freebsd" -> join("unix", "bsd", "freebsdlike", "freebsd", width, arch)
        os == "openbsd" -> join("unix", "bsd", "freebsdlike", "openbsd", width, arch)
        os == "netbsd" -> join("unix", "bsd", "netbsdlike", "netbsd", width, arch)
        os == "dragonfly" -> join("unix", "bsd", "freebsdlike", "dragonfly", width, arch)
        os == "solaris" -> join("unix", "solarish", "solaris", arch)
        os == "illumos" -> join("unix", "solarish", "illumos", arch)
        os == "fuchsia" -> join("fuchsia", arch)
        os in AFFINITY_WASI_OS || "wasi" in fams -> "wasi"
        os == "redox" -> join("unix", "redox")
        os == "haiku" -> join("unix", "haiku", width, arch)
        os == "hermit" -> "hermit"
        "unix" in fams -> "unix"
        else -> ""
    }
}

internal fun KotlinJ2KEmitter.targetPlatformAffinitySubpackage(): String =
    cfgTargetPlatformAffinitySubpackage(activeCfgProfile)

private fun KotlinJ2KEmitter.isStdUnixIoUse(segments: List<String>): Boolean {
    if (segments.size != 5 || segments.subList(1, 4).map { it.removePrefix("r#") } != listOf("os", "unix", "io")) return false
    val root = segments.first().removePrefix("r#")
    return root == "std" ||
        ((root == "crate" || root in headerContext.selfCrateAliases) && currentNamespacePrefix() == CoreIntrinsicLowering.resolveStdNamespace(headerContext))
}

internal fun matchExternalSymbolPackage(
    depCrate: String,
    baseNs: String,
    modPath: String,
    candidates: List<String>,
    expandLibmMath: Boolean = true,
    targetAffinityCur: String = "",
): String? {
    val modPaths =
        if (expandLibmMath && depCrate == "libm" && (modPath == "support" || modPath.startsWith("support."))) {
            listOf(modPath, "math.$modPath")
        } else {
            listOf(modPath)
        }
    for (candMod in modPaths) {
        val exactPkg = if (candMod.isEmpty()) baseNs else "$baseNs.$candMod"
        val matched =
            if (exactPkg in candidates) {
                exactPkg
            } else {
                val filtered = candidates.filter { it.startsWith("$exactPkg.") }
                if (filtered.isEmpty()) {
                    null
                } else {
                    val relCands = filtered.map { it.removePrefix("$baseNs.") }
                    val best =
                        when {
                            targetAffinityCur in relCands -> targetAffinityCur
                            targetAffinityCur.isEmpty() -> relCands.minByOrNull { c -> c.count { ch -> ch == '.' } }
                            else -> SubpackageAffinityScorer(targetAffinityCur).pickBest(relCands)
                        }
                    if (best.isNullOrEmpty()) null else "$baseNs.$best"
                }
            }
        if (matched != null) return matched
    }
    return null
}

internal fun KotlinJ2KEmitter.resolveExternalDepReexportPkg(
    explicitModule: String,
    symKt: String,
    nsPrefix: String?,
): String? {
    val targetCur = targetPlatformAffinitySubpackage()
    for (depCrate in EXTERNAL_REEXPORT_SEARCH_CRATES) {
        val depNs =
            headerContext.crateNamespaces[depCrate]
                ?.trim()
                ?.removeSuffix(".")
                ?.takeIf { it.isNotEmpty() } ?: continue
        if (depNs == nsPrefix) continue
        val extCandidates = headerContext.externalCrateSymbolPackages[depCrate]?.get(symKt) ?: continue
        matchExternalSymbolPackage(depCrate, depNs, explicitModule, extCandidates, targetAffinityCur = targetCur)?.let { return "$it.$symKt" }
    }
    if (nsPrefix != null && explicitModule.isNotEmpty()) {
        val targetPkgPrefix = "$nsPrefix.$explicitModule"
        for ((depCrate, rawDepNs) in headerContext.crateNamespaces) {
            val depNs = rawDepNs.trim().removeSuffix(".")
            if (depNs.isEmpty() || depNs == nsPrefix) continue
            val modUnderDep =
                when {
                    targetPkgPrefix == depNs -> ""
                    targetPkgPrefix.startsWith("$depNs.") -> targetPkgPrefix.removePrefix("$depNs.")
                    else -> continue
                }
            val extCandidates = headerContext.externalCrateSymbolPackages[depCrate]?.get(symKt) ?: continue
            matchExternalSymbolPackage(depCrate, depNs, modUnderDep, extCandidates, targetAffinityCur = targetCur)?.let { return "$it.$symKt" }
        }
    }
    return null
}

private val CORE_ROOT_PRIMITIVE_WRAPPER_SYMBOLS: Set<String>
    get() = activeRules().words("coreRootPrimitiveWrapperSymbols")
private val CORE_MEM_SUBPKG_SYMBOLS: Set<String>
    get() = activeRules().words("coreMemSubpkgSymbols")

internal fun KotlinJ2KEmitter.resolveBestSubpackageForSymbol(ktSymbol: String): String? {
    val nsPrefix = currentNamespacePrefix()
    if (nsPrefix?.endsWith(".core") == true && ktSymbol in CORE_ROOT_PRIMITIVE_WRAPPER_SYMBOLS) {
        return ""
    }
    if (nsPrefix?.endsWith(".core") == true &&
        ktSymbol in CORE_MEM_SUBPKG_SYMBOLS &&
        "mem" in headerContext.crateSymbolSubpackages[ktSymbol].orEmpty()
    ) {
        return "mem"
    }
    if (nsPrefix?.endsWith(".core") == true &&
        !currentSubpackageString().let { it == "range" || it.startsWith("range.") } &&
        ktSymbol in setOf("Range", "RangeInclusive", "RangeFrom", "RangeFull", "RangeTo", "RangeToInclusive", "RangeBounds", "Bound") &&
        "ops.range" in headerContext.crateSymbolSubpackages[ktSymbol].orEmpty()
    ) {
        return "ops.range"
    }
    val candidates = headerContext.crateSymbolSubpackages[ktSymbol] ?: return null
    if (ktSymbol in setOf("Range", "RangeInclusive", "RangeFrom", "RangeFull", "RangeTo", "RangeToInclusive", "RangeBounds", "Bound") &&
        !currentSubpackageString().startsWith("collections.btree") &&
        candidates.all { it == "collections.btree" || it.startsWith("collections.btree.") }
    ) {
        return null
    }
    return resolveBestSubpackageAmong(candidates)
}

/**
 * The subpackage an unqualified [rawName] reaches through this file's `use module::*` imports, as Rust resolves it:
 * the module named by the glob declares the name or re-exports it. Null when no glob brings the name in.
 */
internal fun KotlinJ2KEmitter.resolveGlobImportedSubpackage(rawName: String, ktName: String): String? {
    val declaring = headerContext.crateSymbolSubpackages[ktName].orEmpty()
    if (declaring.isEmpty()) return null
    val nsPrefix = currentNamespacePrefix() ?: return null
    val current = currentSubpackageString().split('.').filter(String::isNotEmpty)
    val leaves = mutableListOf<UseLeaf>()
    inspector.allUseItems.forEach { collectUseLeaves(it.tree, emptyList(), leaves) }
    val currentModule = expressionTypes?.module
    if (currentModule != null) {
        val index = TranslationSession.crateInference.index
        val rawClean = rawName.removePrefix("r#")
        for (leaf in leaves) {
            if (leaf.segments.size <= 1 || leaf.segments.last() != "*") continue
            val query = leaf.segments.dropLast(1).map { it.removePrefix("r#") } + rawClean
            val found = index.resolve(query, currentModule) ?: continue
            if (found.path.firstOrNull()?.startsWith(DEPENDENCY) == true) continue
            if (rustTypeIdentToKotlin(found.path.last()) != ktName) continue
            val subpkg = TranslationSession.crateInference.packageOf(found.module)
            if (subpkg in declaring) return subpkg
        }
    }

    fun toModSubpkg(prefixSegs: List<String>): String? {
        if (prefixSegs.isEmpty()) return null
        val first = prefixSegs[0].removePrefix("r#")
        val modSegs =
            when {
                first == "crate" || first in headerContext.selfCrateAliases ->
                    prefixSegs.drop(1).map { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
                first == "super" -> {
                    val supers = prefixSegs.takeWhile { it.removePrefix("r#") == "super" }.size
                    if (supers > current.size) return null
                    current.dropLast(supers) +
                        prefixSegs.drop(supers).map { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
                }
                first == "self" ->
                    current + prefixSegs.drop(1).map { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
                else -> {
                    val importedPath =
                        scopeBuilder
                            .resolveModuleBinding(first)
                            ?.takeIf { it.isModuleImport }
                            ?.importedPath
                    val base =
                        when {
                            importedPath == nsPrefix -> emptyList()
                            importedPath != null && importedPath.startsWith("$nsPrefix.") ->
                                importedPath.removePrefix("$nsPrefix.").split('.').filter(String::isNotEmpty)
                            importedPath == null -> current + rustModuleIdentToKotlin(first.replace('-', '_'))
                            else -> return null
                        }
                    base + prefixSegs.drop(1).map { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
                }
            }
        return modSegs.joinToString(".")
    }

    fun findDeclaredOrReexportedSubpkg(startSubpkg: String): String? {
        val visited = hashSetOf(startSubpkg)
        val queue = ArrayDeque<String>()
        queue += startSubpkg
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node in declaring) return node
            val reexportKey = if (node.isEmpty()) rawName else "$node.$rawName"
            val direct = headerContext.cratePubUseReexports[reexportKey]
            if (direct != null && direct.size >= 2 && direct[0].removePrefix("r#") == "crate") {
                val targetSub =
                    direct
                        .drop(1)
                        .dropLast(1)
                        .joinToString(".") { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
                if (targetSub in declaring) return targetSub
            }
            for (nested in headerContext.cratePubUseGlobs[node].orEmpty()) {
                if (nested.firstOrNull()?.removePrefix("r#") != "crate") continue
                val nextSub =
                    nested
                        .drop(1)
                        .joinToString(".") { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
                if (visited.add(nextSub)) {
                    queue += nextSub
                }
            }
        }
        return null
    }

    return leaves
        .asSequence()
        .filter { it.segments.size > 1 && it.segments.last() == "*" }
        .mapNotNull { toModSubpkg(it.segments.dropLast(1)) }
        .mapNotNull(::findDeclaredOrReexportedSubpkg)
        .firstOrNull()
}

/**
 * The path from the crate's root of the module [rawModule] that a glob import of this file brings in, as `use super::*`
 * does for every module its parent declares. Null when no glob names a module of the crate with such a child.
 */
internal fun KotlinJ2KEmitter.resolveGlobImportedModule(rawModule: String): List<String>? {
    val rawNames = headerContext.crateSubpackageRawLeafNames
    if (rawModule !in rawNames.values) return null
    val childName = rustModuleIdentToKotlin(rawModule)
    val current = currentSubpackageString().split('.').filter(String::isNotEmpty)
    val leaves = mutableListOf<UseLeaf>()
    inspector.allUseItems.forEach { collectUseLeaves(it.tree, emptyList(), leaves) }
    return leaves
        .asSequence()
        .filter { it.segments.size > 1 && it.segments.last() == "*" }
        .mapNotNull { leaf ->
            val segments = leaf.segments.dropLast(1).map { it.removePrefix("r#") }
            val supers = segments.count { it == "super" }
            val base =
                when {
                    segments.first() == "crate" -> emptyList()
                    supers > current.size -> return@mapNotNull null
                    else -> current.dropLast(supers)
                }
            base + segments.dropWhile { it in setOf("crate", "self", "super") }.map(::rustModuleIdentToKotlin)
        }.firstOrNull { module -> rawNames[(module + childName).joinToString(".")] == rawModule }
        ?.let { module ->
            val modules = module + childName
            listOf("crate") + modules.indices.map { rawNames[modules.take(it + 1).joinToString(".")] ?: modules[it] }
        }
}

internal fun KotlinJ2KEmitter.resolveBestSubpackageAmong(candidates: List<String>): String? {
    if (candidates.isEmpty()) return null
    val cur = currentSubpackageString()
    if (cur in candidates) return cur
    if (candidates.size == 1) return candidates[0]
    return SubpackageAffinityScorer(cur).pickBest(candidates)
}

internal class SubpackageAffinityScorer(
    private val cur: String,
) {
    private val curSegs: List<String> = if (cur.isEmpty()) emptyList() else cur.split('.')
    private val curSignificantSegs: Set<String> = curSegs.filterTo(hashSetOf()) { it !in NON_SIGNIFICANT_SEGS }

    fun pickBest(candidates: List<String>): String? = candidates.maxByOrNull(::score)

    private fun archAndOsBias(candSegs: List<String>): Int {
        var bias = 0
        for (s in candSegs) {
            when (s) {
                in HIGH_ARCH_SEGS -> bias += 150
                in BSD_FAMILY_SEGS -> bias += 65
                in UNIX_BIAS_SEGS -> bias += 60
                in BITS32_PENALTY_SEGS -> bias -= 300
            }
        }
        return bias
    }

    private fun osAffinityBias(candSegs: List<String>): Int {
        var bias = 0
        when {
            "windows" in curSegs -> {
                if ("windows" in candSegs) bias += 5000
                if (candSegs.any { it in UNIX_FAMILY_SEGS || (it in FOREIGN_PLATFORM_SEGS && it != "windows") }) {
                    bias -= 5000
                }
            }
            "wasi" in curSegs || "wasip1" in curSegs -> {
                if ("wasi" in candSegs) bias += 5000
                if ("wasip1" in candSegs) bias += 4000
                if ("unix" in candSegs) bias += 2000
                if (candSegs.any { it in WASI_FOREIGN_PENALTY_SEGS }) bias -= 5000
            }
            curSegs.any { it in UNIX_FAMILY_SEGS } -> {
                if ("unix" in candSegs) bias += 5000
                if (candSegs.any { it in UNIX_FAMILY_SEGS && it in curSegs }) bias += 1500
                if (candSegs.any { it in FOREIGN_PLATFORM_SEGS }) bias -= 5000
            }
            else -> {
                if (("unsupported" in candSegs && "unsupported" !in curSegs) || ("stubs" in candSegs && "stubs" !in curSegs)) {
                    bias -= 4000
                }
                if (candSegs.any { it in WASIP_VERSION_SEGS }) {
                    bias -= 2000
                } else if ("wasi" in candSegs && "wasi" !in curSegs) {
                    bias -= 1000
                }
            }
        }
        return bias
    }

    private fun score(cand: String): Int {
        val candSegs = if (cand.isEmpty()) emptyList() else cand.split('.')
        if (cand.isEmpty() || cur.startsWith("$cand.")) {
            return 20_000 + candSegs.size * 200
        }
        if (cur.isEmpty() || cand.startsWith("$cur.")) {
            val depthDelta = candSegs.size - curSegs.size
            return 10_000 - depthDelta * 40 + archAndOsBias(candSegs) + osAffinityBias(candSegs)
        }
        var common = 0
        while (common < curSegs.size && common < candSegs.size && curSegs[common] == candSegs[common]) {
            common++
        }
        val sharedOsBonus = candSegs.count { it in curSignificantSegs } * 2000
        return common * 800 + sharedOsBonus - candSegs.size * 15 + archAndOsBias(candSegs) + osAffinityBias(candSegs)
    }

    companion object {
        private val HIGH_ARCH_SEGS: Set<String> get() = activeRules().words("highArchSegs")
        private val BSD_FAMILY_SEGS: Set<String> get() = activeRules().words("bsdFamilySegs")
        private val UNIX_BIAS_SEGS: Set<String> get() = activeRules().words("unixBiasSegs")
        private val BITS32_PENALTY_SEGS: Set<String> get() = activeRules().words("bits32PenaltySegs")
        private val UNIX_FAMILY_SEGS: Set<String> get() = activeRules().words("unixFamilySegs")
        private val FOREIGN_PLATFORM_SEGS: Set<String> get() = activeRules().words("foreignPlatformSegs")
        private val NON_SIGNIFICANT_SEGS: Set<String> get() = activeRules().words("nonSignificantSegs")
        private val WASI_FOREIGN_PENALTY_SEGS: Set<String> get() = activeRules().words("wasiForeignPenaltySegs")
        private val WASIP_VERSION_SEGS: Set<String> get() = activeRules().words("wasipVersionSegs")
    }
}

private fun KotlinJ2KEmitter.resolveFlattenedInlineModuleSubpackage(
    explicitModule: String,
    candidates: List<String>,
): String? {
    if (explicitModule.isEmpty()) return null
    headerContext.crateFlattenedInlineModules[explicitModule]?.let { mapped -> return mapped.takeIf { it in candidates } }
    if (explicitModule in headerContext.crateSubpackageRawLeafNames) {
        val parent = explicitModule.substringBeforeLast('.', missingDelimiterValue = "")
        if (parent !in candidates) return null
        val modules = explicitModule.split('.')
        val sourceFile =
            modules.indices.joinToString("/", postfix = ".rs") { index ->
                val prefix = modules.take(index + 1).joinToString(".")
                headerContext.crateSubpackageRawLeafNames[prefix] ?: modules[index]
            }
        return parent.takeIf { sourceFile in headerContext.crateSharedModuleFiles }
    }
    var curMod = explicitModule
    while ('.' in curMod) {
        val parentMod = curMod.substringBeforeLast('.')
        if (parentMod in candidates) return parentMod
        if (parentMod in headerContext.crateSubpackageRawLeafNames) break
        curMod = parentMod
    }
    if ("" in candidates && headerContext.crateSubpackageRawLeafNames.isNotEmpty()) return ""
    return null
}

internal fun KotlinJ2KEmitter.isResolvedCrateSubpackageModule(resolvedImportPath: String, rawLeafIdent: String): Boolean {
    val cleanRaw = rawLeafIdent.removePrefix("r#")
    if (cleanRaw.firstOrNull()?.isLowerCase() != true) return false
    val leafMod = rustModuleIdentToKotlin(cleanRaw.replace('-', '_'))
    if (resolvedImportPath.substringAfterLast('.') == leafMod) {
        val parent = resolvedImportPath.substringBeforeLast('.')
        val leafSymbol = rustFunctionIdentToKotlin(cleanRaw)
        val externalCrate =
            headerContext.crateNamespaces.entries
                .filter { resolvedImportPath.startsWith("${it.value}.") }
                .maxByOrNull { it.value.length }
        val symbols = externalCrate?.key?.let(headerContext.externalCrateSymbolPackages::get)
        if (symbols != null && parent !in symbols[leafSymbol].orEmpty() &&
            symbols.values.any { packages -> packages.any { it == resolvedImportPath || it.startsWith("$resolvedImportPath.") } }
        ) {
            return true
        }
    }
    if (headerContext.crateSubpackageRawLeafNames.isEmpty() && headerContext.crateFlattenedInlineModules.isEmpty()) return false
    val nsPrefix = currentNamespacePrefix() ?: return false
    if (!resolvedImportPath.startsWith("$nsPrefix.")) return false
    val afterNs = resolvedImportPath.removePrefix("$nsPrefix.")
    if (afterNs in headerContext.crateFlattenedInlineModules) return true
    val parentSubpkg = afterNs.substringBeforeLast('.', missingDelimiterValue = "")
    if ((
            headerContext.crateSubpackageRawLeafNames[afterNs] == cleanRaw ||
                afterNs in headerContext.crateSubpackageRawLeafNames ||
                headerContext.crateSymbolSubpackages.values.any { subpkgs -> afterNs in subpkgs }
        ) &&
        parentSubpkg !in headerContext.crateSymbolSubpackages[rustFunctionIdentToKotlin(cleanRaw)].orEmpty()
    ) {
        return true
    }
    if (isKnownFunctionLeafIdent(cleanRaw)) return false
    val pascalLeaf = rustTypeIdentToKotlin(cleanRaw)
    if (afterNs == pascalLeaf || afterNs.endsWith(".$pascalLeaf")) {
        val stripped = if (afterNs == pascalLeaf) "" else afterNs.removeSuffix(".$pascalLeaf")
        if (stripped.isNotEmpty() && headerContext.crateSubpackageRawLeafNames[stripped] == cleanRaw) return true
        val candFromStripped = if (stripped.isEmpty()) leafMod else "$stripped.$leafMod"
        if (headerContext.crateSubpackageRawLeafNames[candFromStripped] == cleanRaw) return true
    }
    val candidateSubpkg = if (parentSubpkg.isEmpty()) leafMod else "$parentSubpkg.$leafMod"
    if (headerContext.crateSubpackageRawLeafNames[candidateSubpkg] == cleanRaw) return true
    val candidateKts =
        listOf(
            rustValueIdentToKotlin(cleanRaw),
            rustFunctionIdentToKotlin(cleanRaw),
            rustConstIdentToKotlin(cleanRaw),
            pascalLeaf,
        )
    return afterNs.substringAfterLast('.') == leafMod &&
        (parentSubpkg.isEmpty() || parentSubpkg in headerContext.crateSubpackageRawLeafNames) &&
        candidateKts.none { parentSubpkg in headerContext.crateSymbolSubpackages[it].orEmpty() }
}

internal fun KotlinJ2KEmitter.scopedAbiKeysForRenderedType(renderedType: String): List<String> {
    val clean = renderedType.headKotlinTypePath()
    if (clean.isEmpty()) return emptyList()
    val keys = mutableListOf<String>()
    val nsPrefix = currentNamespacePrefix()

    fun addSubpkgAndAncestors(sub: String, sym: String) {
        var cur = sub
        while (cur.isNotEmpty()) {
            keys += "$cur.$sym"
            cur = cur.substringBeforeLast('.', missingDelimiterValue = "")
        }
    }

    if ('.' in clean) {
        if (nsPrefix != null && clean.startsWith("$nsPrefix.")) {
            val stripped = clean.removePrefix("$nsPrefix.")
            keys += stripped
            val subPart = stripped.substringBeforeLast('.', missingDelimiterValue = "")
            val symPart = stripped.substringAfterLast('.')
            if (subPart.isNotEmpty()) addSubpkgAndAncestors(subPart, symPart)
        }
        val curSub = currentSubpackageString()
        if (curSub.isNotEmpty()) addSubpkgAndAncestors(curSub, clean)
        keys += clean
        keys += clean.substringAfterLast('.')
        return keys.distinct()
    }
    val importedPkg = importedSimpleNameToPkg[clean]
    if (importedPkg != null && nsPrefix != null) {
        if (importedPkg == nsPrefix) {
            keys += clean
        } else if (importedPkg.startsWith("$nsPrefix.")) {
            addSubpkgAndAncestors(importedPkg.removePrefix("$nsPrefix."), clean)
        }
    } else {
        val curSub = currentSubpackageString()
        if (curSub.isNotEmpty()) addSubpkgAndAncestors(curSub, clean)
        if (importedPkg == null) {
            val bestSub = resolveBestSubpackageForSymbol(clean)
            if (!bestSub.isNullOrEmpty()) addSubpkgAndAncestors(bestSub, clean)
        }
    }
    keys += clean
    return keys.distinct()
}

private val KOTLIN_BUILTIN_QUALIFY_SIMPLE_TYPE_NAMES: Set<String>
    get() = activeRules().words("kotlinBuiltinQualifySimpleTypeNames")

internal fun KotlinJ2KEmitter.isDeclaredTopLevelFnKotlinName(ktName: String): Boolean =
    ktName == currentEnclosingFunctionName ||
        inspector.declaredTopLevelFnRawNames.any { rustFunctionIdentToKotlin(it) == ktName }

internal val STDLIB_UNIMPORTED_SUBMODULES: Set<String>
    get() = activeRules().words("stdlibUnimportedSubmodules")

internal fun KotlinJ2KEmitter.bindOrQualifyResolvedCrossSymbol(resolvedFullImport: String): String {
    val rawTarget = resolvedFullImport.substringBefore(" as ").trim()
    val explicitAlias =
        if (" as " in resolvedFullImport) {
            resolvedFullImport.substringAfter(" as ").trim()
        } else {
            null
        }
    val resolvedPkg = rawTarget.substringBeforeLast('.', missingDelimiterValue = "")
    val simpleName = explicitAlias ?: rawTarget.substringAfterLast('.')
    val collidedPkg = importedSimpleNameToPkg[simpleName]
    val scopedBinding = scopeBuilder.resolveModuleBinding(simpleName)
    val scopedBindingPkg =
        scopedBinding
            ?.takeIf { !it.isModuleImport && it.importedPath != null && '.' in it.importedPath }
            ?.importedPath
            ?.substringBeforeLast('.')
    val isDiffNonEmptyPkg = resolvedPkg.isNotEmpty() && resolvedPkg != headerContext.packageName
    return when {
        simpleName in KOTLIN_BUILTIN_QUALIFY_SIMPLE_TYPE_NAMES ->
            if (isDiffNonEmptyPkg) rawTarget else simpleName
        simpleName in inspector.attachableTypeNames ||
            simpleName in inspector.declaredTypeNames ||
            isDeclaredTopLevelFnKotlinName(simpleName) ->
            if (isDiffNonEmptyPkg) rawTarget else simpleName
        collidedPkg != null && collidedPkg != resolvedPkg -> rawTarget
        scopedBindingPkg != null && scopedBindingPkg != resolvedPkg -> rawTarget
        simpleName == "Result" && isDiffNonEmptyPkg && namesStandardResult && !resolvedPkg.endsWith(".core.result") -> rawTarget
        explicitAlias == null &&
            isDiffNonEmptyPkg &&
            !rawTarget.endsWith(".Result.$simpleName") &&
            !rawTarget.endsWith(".Option.$simpleName") &&
            (
                simpleName in inspector.enumVariantSimpleNames ||
                    simpleName in inspector.importedEnumVariantSimpleNames ||
                    (
                        inspector.hasImportedEnumGlob &&
                            (
                                headerContext.crateEnumVariantTypeArity.containsKey(simpleName) ||
                                    headerContext.crateEnumVariantTypeArity.keys.any { it.endsWith(".$simpleName") } ||
                                    headerContext.externalEnumVariantTypeArity.containsKey(simpleName)
                            )
                    )
            ) -> rawTarget
        isDiffNonEmptyPkg -> {
            importedSimpleNameToPkg[simpleName] = resolvedPkg
            extraTypePathImports += if (explicitAlias != null) "import $rawTarget as $explicitAlias" else "import $rawTarget"
            simpleName
        }
        else -> simpleName
    }
}

internal fun KotlinJ2KEmitter.rewriteCrateRootAliasAndReexportSegments(segs: List<String>): List<String> {
    if (segs.isEmpty()) return segs
    if (headerContext.rootSelfDirModuleAliases.isEmpty() &&
        headerContext.rootExternalModuleReexports.isEmpty() &&
        headerContext.cratePubUseReexports.isEmpty() &&
        headerContext.cratePubUseGlobs.isEmpty() &&
        inspector.localExternalModulePathOverrides.isEmpty()
    ) {
        return segs
    }

    fun tryRewriteSeg(modRaw: String, tail: List<String>, checkLocalShadow: Boolean): List<String>? {
        if (modRaw in headerContext.rootSelfDirModuleAliases) return listOf("crate") + tail
        val reexportTarget = headerContext.rootExternalModuleReexports[modRaw] ?: return null
        if (checkLocalShadow && (modRaw in inspector.localInlineModuleNames || modRaw in inspector.localExternalModuleNames)) {
            return null
        }
        return reexportTarget.split("::") + tail
    }

    fun tryRewritePubUsePrefix(
        modSubpkg: String,
        leafRaw: String,
        tail: List<String>,
        origPrefix: List<String>,
    ): List<String>? {
        val key = if (modSubpkg.isEmpty()) leafRaw else "$modSubpkg.$leafRaw"
        if (key in headerContext.cratePlatformDispatcherExports) return null
        val curSub = currentSubpackageString()
        val ktCandidates =
            listOf(
                rustTypeIdentToKotlin(leafRaw),
                rustFunctionIdentToKotlin(leafRaw),
                rustValueIdentToKotlin(leafRaw),
                rustConstIdentToKotlin(leafRaw),
            )
        fun rawSegsForSubpkg(sub: String): List<String> {
            val subSegs = sub.split('.')
            return subSegs.indices.map { i ->
                val prefix = subSegs.take(i + 1).joinToString(".")
                headerContext.crateSubpackageRawLeafNames[prefix] ?: subSegs[i]
            }
        }
        val declaredHere =
            leafRaw in inspector.declaredTopLevelFnRawNames ||
                ktCandidates.any { kt ->
                    kt in inspector.declaredTypeNames ||
                        kt in headerContext.moduleDeclaredTypeNames ||
                        kt in inspector.declaredConstNames.values ||
                        isDeclaredTopLevelFnKotlinName(kt)
                }
        if (modSubpkg.isEmpty() &&
            tail.isEmpty() &&
            origPrefix.firstOrNull().let { it == "crate" || it in headerContext.selfCrateAliases } &&
            curSub.isNotEmpty() &&
            (declaredHere || ktCandidates.any { curSub in headerContext.crateSymbolSubpackages[it].orEmpty() }) &&
            ktCandidates.none { "" in headerContext.crateSymbolSubpackages[it].orEmpty() }
        ) {
            return listOf("crate") + rawSegsForSubpkg(curSub) + listOf(leafRaw)
        }
        val direct = headerContext.cratePubUseReexports[key]
        if (direct != null && direct != origPrefix) {
            return direct + tail
        }
        val globs = headerContext.cratePubUseGlobs[modSubpkg].orEmpty()
        if (globs.isNotEmpty() && leafRaw.isNotEmpty() && leafRaw != "*") {
            val moduleName = rustModuleIdentToKotlin(leafRaw.replace('-', '_'))
            fun declaredDirectlyIn(sub: String): Boolean {
                val declared =
                    sub in headerContext.crateSymbolSubpackages[ktCandidates[0]].orEmpty() ||
                        ktCandidates.drop(1).any { sub in headerContext.crateSymbolSubpackages[it].orEmpty() } ||
                        (declaredHere && sub == curSub)
                val reexported = (if (sub.isEmpty()) leafRaw else "$sub.$leafRaw") in headerContext.cratePubUseReexports
                val modPath = if (sub.isEmpty()) moduleName else "$sub.$moduleName"
                val childMod = headerContext.crateSubpackageRawLeafNames[modPath] == leafRaw
                return declared || reexported || childMod
            }
            fun reachableTargetSubpackages(startSub: String): List<String> {
                if (declaredDirectlyIn(startSub)) return listOf(startSub)
                val nestedGlobs = headerContext.cratePubUseGlobs[startSub].orEmpty()
                if (nestedGlobs.isEmpty()) return emptyList()
                val visited = hashSetOf(startSub)
                val queue = ArrayDeque<String>()
                queue += startSub
                val hits = mutableListOf<String>()
                while (queue.isNotEmpty()) {
                    val curNode = queue.removeFirst()
                    for (nested in headerContext.cratePubUseGlobs[curNode].orEmpty()) {
                        if (nested.firstOrNull() != "crate") continue
                        val nextSub =
                            nested.drop(1).joinToString(".") { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
                        if (!visited.add(nextSub)) continue
                        if (declaredDirectlyIn(nextSub)) {
                            hits += nextSub
                        }
                        if (headerContext.cratePubUseGlobs[nextSub]?.isNotEmpty() == true) {
                            queue += nextSub
                        }
                    }
                }
                return hits
            }
            val candidateMatches = mutableListOf<Pair<String, List<String>?>>()
            if (modSubpkg.isEmpty() && !declaredDirectlyIn("")) {
                var anc = currentSubpackageString()
                while (anc.isNotEmpty()) {
                    if (declaredDirectlyIn(anc)) {
                        val directReexport = headerContext.cratePubUseReexports["$anc.$leafRaw"]
                        val rewritten =
                            if (directReexport != null && directReexport != origPrefix) {
                                directReexport + tail
                            } else {
                                listOf("crate") + rawSegsForSubpkg(anc) + listOf(leafRaw) + tail
                            }
                        return rewritten
                    }
                    val ancMatches = mutableListOf<Pair<String, List<String>>>()
                    for (globPrefix in headerContext.cratePubUseGlobs[anc].orEmpty()) {
                        if (globPrefix.firstOrNull() != "crate") continue
                        val targetSub =
                            globPrefix.drop(1).joinToString(".") { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
                        val reached = reachableTargetSubpackages(targetSub)
                        if (reached.isNotEmpty()) {
                            val bestReached = resolveBestSubpackageAmong(reached) ?: targetSub
                            ancMatches += bestReached to (globPrefix + listOf(leafRaw) + tail)
                        }
                    }
                    if (ancMatches.isNotEmpty()) {
                        if (ancMatches.size == 1) return ancMatches[0].second
                        val bestSub = resolveBestSubpackageAmong(ancMatches.map { it.first })
                        val chosen = ancMatches.firstOrNull { it.first == bestSub } ?: ancMatches[0]
                        return chosen.second
                    }
                    anc = anc.substringBeforeLast('.', missingDelimiterValue = "")
                }
            }
            if (modSubpkg.isNotEmpty() && declaredDirectlyIn(modSubpkg)) {
                candidateMatches += modSubpkg to null
            }
            for (globPrefix in globs) {
                val targetSub =
                    if (globPrefix.firstOrNull() == "crate") {
                        globPrefix.drop(1).joinToString(".") { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
                    } else {
                        continue
                    }
                val lastGlobRaw = globPrefix.lastOrNull()?.removePrefix("r#")
                if (lastGlobRaw != null && lastGlobRaw.firstOrNull()?.isUpperCase() == true) {
                    val enumKt = rustTypeIdentToKotlin(lastGlobRaw)
                    val varKt = rustTypeIdentToKotlin(leafRaw)
                    val enumSub =
                        globPrefix.drop(1).dropLast(1).joinToString(".") {
                            rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_'))
                        }
                    val scopedVarKey = if (enumSub.isEmpty()) "$enumKt.$varKt" else "$enumSub.$enumKt.$varKt"
                    if (scopedVarKey in headerContext.crateEnumVariantTypeArity ||
                        "$enumKt.$varKt" in headerContext.crateEnumVariantTypeArity ||
                        scopedVarKey in headerContext.crateEnumVariantTupleFieldTypes ||
                        "$enumKt.$varKt" in headerContext.crateEnumVariantTupleFieldTypes
                    ) {
                        candidateMatches += enumSub to (globPrefix + listOf(leafRaw) + tail)
                        continue
                    }
                }
                if (targetSub == modSubpkg) continue
                val reached = reachableTargetSubpackages(targetSub)
                if (reached.isNotEmpty()) {
                    val bestReached = resolveBestSubpackageAmong(reached) ?: targetSub
                    candidateMatches += bestReached to (globPrefix + listOf(leafRaw) + tail)
                }
            }
            if (candidateMatches.isNotEmpty()) {
                if (candidateMatches.size == 1) return candidateMatches[0].second
                val bestSub = resolveBestSubpackageAmong(candidateMatches.map { it.first })
                val chosen = candidateMatches.firstOrNull { it.first == bestSub } ?: candidateMatches[0]
                return chosen.second
            }
        }
        return null
    }

    fun tryRewriteFromBaseParts(
        baseParts: List<String>,
        cur: List<String>,
        startIdx: Int,
    ): List<String>? {
        val accParts = baseParts.toMutableList()
        for (endIdx in startIdx until cur.size) {
            val rawSeg = cur[endIdx].removePrefix("r#")
            val modSub = accParts.joinToString(".")
            tryRewritePubUsePrefix(modSub, rawSeg, cur.drop(endIdx + 1), cur.take(endIdx + 1))?.let { return it }
            val ktSeg = rustModuleIdentToKotlin(rawSeg.replace('-', '_'))
            if (ktSeg.isNotEmpty()) accParts += ktSeg
        }
        return null
    }

    val curSub = currentSubpackageString()
    val curSubParts = if (curSub.isEmpty()) emptyList() else curSub.split('.')
    var cur = segs
    var guard = 0
    while (guard++ < 10) {
        val firstRaw = cur.firstOrNull()?.removePrefix("r#") ?: break
        if (firstRaw == "self" && cur.size >= 3) {
            val secondRaw = cur[1].removePrefix("r#")
            val overrideStem = inspector.localExternalModulePathOverrides[secondRaw]
            if (overrideStem != null) {
                cur = listOf("self", overrideStem) + cur.drop(2)
                continue
            }
        }
        if (cur.size >= 2) {
            val overrideStem = inspector.localExternalModulePathOverrides[firstRaw]
            if (overrideStem != null) {
                cur = listOf("self", overrideStem) + cur.drop(1)
                continue
            }
        }
        val isCrateRootPrefix = firstRaw == "crate" || firstRaw in headerContext.selfCrateAliases
        if (isCrateRootPrefix && cur.size >= 3) {
            tryRewriteSeg(cur[1].removePrefix("r#"), cur.drop(2), checkLocalShadow = true)?.let {
                cur = it
                continue
            }
        }
        if (isCrateRootPrefix && cur.size >= 2) {
            tryRewriteFromBaseParts(emptyList(), cur, startIdx = 1)?.let {
                cur = it
                continue
            }
        }
        if (firstRaw == "self" && cur.size >= 2) {
            tryRewriteFromBaseParts(curSubParts, cur, startIdx = 1)?.let {
                cur = it
                continue
            }
        }
        if (firstRaw == "super" && cur.size >= 2) {
            val supCount = cur.takeWhile { it.removePrefix("r#") == "super" }.size
            if (supCount <= curSubParts.size && cur.size > supCount) {
                tryRewriteFromBaseParts(curSubParts.dropLast(supCount), cur, startIdx = supCount)?.let {
                    cur = it
                    continue
                }
            }
        }
        if (cur.size >= 2 &&
            firstRaw !in inspector.localInlineModuleNames &&
            firstRaw !in inspector.localExternalModuleNames &&
            !scopeBuilder.isImportedModuleInScope(firstRaw)
        ) {
            tryRewriteSeg(firstRaw, cur.drop(1), checkLocalShadow = false)?.let {
                cur = it
                continue
            }
        }
        if (firstRaw !in setOf("core", "std", "alloc") &&
            (
                firstRaw in inspector.localInlineModuleNames ||
                    firstRaw in inspector.localExternalModuleNames ||
                    (
                        !scopeBuilder.isImportedModuleInScope(firstRaw) &&
                            headerContext.crateSubpackageRawLeafNames[
                                (curSubParts + rustModuleIdentToKotlin(firstRaw.replace('-', '_'))).joinToString("."),
                            ] == firstRaw
                    )
            )
        ) {
            tryRewriteFromBaseParts(curSubParts, cur, startIdx = 0)?.let {
                cur = it
                continue
            }
        }
        break
    }
    return cur
}

private fun KotlinJ2KEmitter.followPublicDependencyTypeReexports(
    segments: List<String>,
    followsLocalReexport: Boolean,
): List<String>? {
    if (segments.size < 2 || headerContext.rustPathDependencyAbis.isEmpty()) return null
    val first = segments.first().removePrefix("r#")
    if (!followsLocalReexport &&
        (first in inspector.localInlineModuleNames || first in inspector.localExternalModuleNames || scopeBuilder.isImportedModuleInScope(first))
    ) {
        return null
    }

    val original = segments.map { it.removePrefix("r#") }
    return rewriteRustPathDependencyTypeReexports(original)?.takeIf { it != original }
}

private fun FileHeaderContext.rustPathDependencyNamespace(root: String, originatingNamespace: String?): String? =
    if (root == "crate") {
        originatingNamespace
    } else {
        (crateNamespaces[root] ?: crateNamespaces[rustModuleIdentToKotlin(root)])
            ?.trim()
            ?.removeSuffix(".")
            ?.takeIf { it.isNotEmpty() }
    }

private fun KotlinJ2KEmitter.rewriteRustPathDependencyTypeReexports(
    segments: List<String>,
    originatingNamespace: String? = null,
): List<String>? {
    var current = segments
    val visited = hashSetOf<List<String>>()
    while (true) {
        if (current.size < 2) return null
        if (!visited.add(current)) return null
        val root = current.first()
        val namespace = headerContext.rustPathDependencyNamespace(root, originatingNamespace) ?: return null
        val abi = headerContext.rustPathDependencyAbis[namespace]?.invoke() ?: break
        val modules = current.subList(1, current.lastIndex).map { rustModuleIdentToKotlin(it.replace('-', '_')) }
        val scopedName = (modules + current.last()).joinToString(".")
        val reexports = if (root == "crate") abi.crateUseReexports else abi.publicUseReexports
        val target = reexports[scopedName] ?: break
        val targetRoot = target.first()
        if (targetRoot == "crate") {
            current = listOf(root) + target.drop(1)
        } else {
            val rootAlias = abi.rootExternalModuleReexports[targetRoot]
            current = if (rootAlias == null) target else rootAlias.split("::") + target.drop(1)
        }
    }
    return current
}

internal fun KotlinJ2KEmitter.resolveRustPathDependencyNominalType(originatingNamespace: String, segments: List<String>): String? {
    val canonical = rewriteRustPathDependencyTypeReexports(segments, originatingNamespace) ?: return null
    val namespace = headerContext.rustPathDependencyNamespace(canonical.first(), originatingNamespace) ?: return null
    val abi = headerContext.rustPathDependencyAbis[namespace]?.invoke() ?: return null
    val modules = canonical.subList(1, canonical.lastIndex).map { rustModuleIdentToKotlin(it.replace('-', '_')) }
    val nominal = (modules + rustTypeIdentToKotlin(canonical.last())).joinToString(".")
    return if (nominal in abi.declaredNominalTypes) "$namespace.$nominal" else null
}

internal fun KotlinJ2KEmitter.resolveStdlibFfiSymbolImport(
    rustLeaf: String,
    isAllocCString: Boolean = false,
): String? {
    val ktSym =
        if (isAllocCString || rustLeaf == "CString") {
            "CString"
        } else {
            CoreIntrinsicLowering.STDLIB_CORE_FFI_SYMBOLS[rustLeaf] ?: return null
        }
    if (ktSym in inspector.declaredTypeNames) return null
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
    val nsPrefix = currentNamespacePrefix()
    val ownerNs = if (ktSym == "CString") allocNs else coreNs
    if (nsPrefix != null && nsPrefix == ownerNs) {
        val bestLocal =
            resolveBestSubpackageAmong(
                headerContext.crateSymbolSubpackages[ktSym].orEmpty().filter { it == "ffi" || it.startsWith("ffi.") },
            )
        if (bestLocal != null) {
            return if (bestLocal.isEmpty()) "$nsPrefix.$ktSym" else "$nsPrefix.$bestLocal.$ktSym"
        }
    }
    val crateKey = if (ktSym == "CString") "alloc" else "core"
    val extCandidates = headerContext.externalCrateSymbolPackages[crateKey]?.get(ktSym)
    val ffiMatch = matchExternalSymbolPackage(crateKey, ownerNs, "ffi", extCandidates.orEmpty())
    if (ffiMatch != null) return "$ffiMatch.$ktSym"
    return "${CoreIntrinsicLowering.defaultStdlibFfiSymbolPackage(ktSym, coreNs, allocNs)}.$ktSym"
}

internal fun KotlinJ2KEmitter.resolveCrossModulePathTarget(
    rawInputSegStrings: List<String>,
    inTypePosition: Boolean = false,
): Pair<String, List<String>>? =
    CrossModulePathTargetResolver(this).resolve(leavingInlineModules(rawInputSegStrings), inTypePosition)

/**
 * [path] as it reads outside the inline modules around it, whose items are written in the package of the file: their
 * `super` is the module of the file, or one of these inline modules, which is the same package.
 */
private fun KotlinJ2KEmitter.leavingInlineModules(path: List<String>): List<String> {
    val parents = path.takeWhile { it == "super" }.size
    if (parents == 0 || currentModPathPrefix.isEmpty()) return path
    val rest = path.drop(parents)
    if (rest.size < 2 || rest.first().removePrefix("r#") !in inspector.localExternalModuleNames) return path
    val left = parents - currentModPathPrefix.size
    return if (left > 0) List(left) { "super" } + rest else listOf("self") + rest
}

/**
 * [path] as the module of the file reads it, where it leads from the inline modules around it out of the file:
 * `super::super::overlapping::IndexError` in the `mod tests` of a file is the file's `super::overlapping::IndexError`.
 */
internal fun KotlinJ2KEmitter.leavingTheFile(path: List<String>, modules: Int = currentModPathPrefix.size): List<String> {
    val parents = path.takeWhile { it == "super" }.size
    return if (parents > modules) path.drop(modules) else path
}

internal fun KotlinJ2KEmitter.resolveStdOsTypeTarget(segments: List<String>): Pair<String, List<String>>? {
    if (headerContext.rawAbiMode || segments.getOrNull(1)?.removePrefix("r#") != "ffi") return null
    val root = segments.first().removePrefix("r#")
    val std = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
    if (root != "std" && !(root == "crate" && currentNamespacePrefix() == std)) return null
    val leafIndex = if (segments.getOrNull(2)?.removePrefix("r#") == "os_str") 3 else 2
    val leaf = segments.getOrNull(leafIndex)?.removePrefix("r#")
    if (leaf != "OsStr" && leaf != "OsString") return null
    return headerContext.stdOsTypePath(leaf) to segments.drop(leafIndex + 1)
}

internal fun KotlinJ2KEmitter.resolvePlatformDispatcherExport(segments: List<String>): String? {
    if (headerContext.cratePlatformDispatcherExports.isEmpty() || segments.isEmpty()) return null
    val root = segments.first().removePrefix("r#")
    val namespace = currentNamespacePrefix() ?: return null
    val scope = currentSubpackageString().split('.').filter(String::isNotEmpty)
    val superCount = segments.takeWhile { it == "super" }.size
    val importedModule = scopeBuilder.resolveModuleBinding(root)?.takeIf { it.isModuleImport }?.importedPath
    val (prefix, navigationCount) =
        when {
            segments.size == 1 && currentModPathPrefix.isEmpty() -> scope to 0
            root == "crate" || root in headerContext.selfCrateAliases || headerContext.crateNamespaces[root] == namespace -> emptyList<String>() to 1
            root == "self" -> scope to 1
            superCount in 1 until segments.size && superCount <= scope.size -> scope.dropLast(superCount) to superCount
            segments.size > 1 && importedModule?.startsWith("$namespace.") == true ->
                importedModule.removePrefix("$namespace.").split('.') to 1
            root in inspector.localExternalModuleNames && root !in headerContext.crateNamespaces -> scope to 0
            else -> return null
        }
    val modules = segments.drop(navigationCount).dropLast(1).map { rustModuleIdentToKotlin(it.removePrefix("r#")) }
    val key = (prefix + modules + segments.last().removePrefix("r#")).joinToString(".")
    val name = headerContext.cratePlatformDispatcherExports[key] ?: return null
    return "$namespace.$name"
}

internal fun KotlinJ2KEmitter.resolveKotlinImportPath(
    rawSegsInput: List<String>,
    boundRawAlias: String? = null,
    isSelfImport: Boolean = false,
    forceTypeLeaf: Boolean = false,
): String? =
    KotlinImportPathResolver(this).resolve(rawSegsInput, boundRawAlias, isSelfImport, forceTypeLeaf)

/**
 * Shared base class for single-file Rust module, crate, stdlib, and `use`-tree path resolution.
 *
 * Centralizes crate-root alias rewriting, stdlib `core`/`alloc`/`std`/FFI special-case targets,
 * Kotlin segment casing, intermediate enum/type segment detection, and crate subpackage lookup
 * across [CrossModulePathTargetResolver] and [KotlinImportPathResolver].
 */
internal open class RustModulePathResolver(
    protected val emitter: KotlinJ2KEmitter,
) {
    protected val headerContext
        get() = emitter.headerContext

    protected val inspector
        get() = emitter.inspector

    protected val scopeBuilder
        get() = emitter.scopeBuilder

    protected fun qualifyInCrate(nsPrefix: String, subPkg: String, tail: String): String =
        if (subPkg.isEmpty()) "$nsPrefix.$tail" else "$nsPrefix.$subPkg.$tail"

    protected fun cleanDotPrefix(raw: String?): String? =
        raw
            ?.trim()
            ?.removeSuffix(".")
            ?.takeIf { it.isNotEmpty() }

    protected fun cleanConfiguredCrateNamespace(crateKey: String): String? =
        cleanDotPrefix(headerContext.crateNamespaces[crateKey])

    protected fun resolveBTreeMapIterator(segments: List<String>): String? {
        if (segments.size != 4 || segments[1] != "collections" || segments[2] != "btree_map") return null
        val leaf = segments.last()
        if (leaf != "Iter" && leaf != "IntoIter") return null
        val root = segments.first()
        if (root in inspector.localInlineModuleNames || root in inspector.localExternalModuleNames) return null
        if (root != "std" && root != "alloc") {
            if (root != "crate") return null
            val namespace = emitter.currentNamespacePrefix()
            if (namespace != CoreIntrinsicLowering.resolveStdNamespace(headerContext) &&
                namespace != CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
            ) {
                return null
            }
        }
        val btree = cleanConfiguredCrateNamespace("btree") ?: "io.github.kotlinmania.btree"
        return "$btree.$leaf"
    }

    protected fun isInRustLangCrate(): Boolean =
        headerContext.packageName?.startsWith("io.github.kotlinmania.rustlang.") == true

    protected fun tryResolveCoreMemIntrinsic(
        firstClean: String,
        secondClean: String?,
        thirdClean: String?,
        requireCoreWhenCrateRoot: Boolean,
    ): String? {
        if (secondClean != "intrinsics" || thirdClean == null || thirdClean !in CORE_MEM_INTRINSICS) {
            return null
        }
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val validRoot =
            firstClean == "core" ||
                firstClean == "std" ||
                (firstClean == "crate" && (!requireCoreWhenCrateRoot || emitter.currentNamespacePrefix() == coreNs))
        return if (validRoot) "$coreNs.mem.${rustFunctionIdentToKotlin(thirdClean)}" else null
    }

    protected fun tryResolveStdlibErrorTrait(
        firstClean: String,
        secondClean: String?,
        thirdClean: String?,
    ): String? {
        if (headerContext.rawAbiMode || secondClean != "error" || thirdClean != "Error") return null
        if ("Error" in inspector.declaredTypeNames) return null
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val validRoot =
            firstClean == "core" ||
                firstClean == "std" ||
                (firstClean == "crate" && isInRustLangCrate())
        return if (validRoot) "$coreNs.error.Error" else null
    }

    protected fun tryResolveStdlibIterSymbol(
        firstClean: String,
        secondClean: String?,
        thirdClean: String?,
    ): String? {
        if (headerContext.rawAbiMode || secondClean != "iter" || thirdClean == null) return null
        if (firstClean !in setOf("core", "std")) return null
        if (emitter.hasCrateDeclaredTrait("Iterator")) return null
        val ktLeaf = rustTypeIdentToKotlin(thirdClean)
        if (ktLeaf in inspector.declaredTypeNames) return null
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        return when (thirdClean) {
            "FlatMap" -> "$coreNs.iter.adapters.flatten.FlatMap"
            "Peekable" -> "$coreNs.iter.adapters.peekable.Peekable"
            "Rev" -> "$coreNs.iter.adapters.rev.Rev"
            "Copied" -> "$coreNs.iter.adapters.copied.Copied"
            "Cloned" -> "$coreNs.iter.adapters.cloned.Cloned"
            "ExactSizeIterator" -> "$coreNs.iter.traits.exactsize.ExactSizeIterator"
            "DoubleEndedIterator" -> "$coreNs.iter.traits.doubleended.DoubleEndedIterator"
            else -> null
        }
    }

    protected fun tryResolveStdlibRcOrArc(
        firstClean: String,
        secondClean: String?,
        symClean: String,
    ): String? {
        if (headerContext.rawAbiMode) return null
        if (firstClean !in ALLOC_STD_CRATE_ROOTS) return null
        val pkg = headerContext.packageName.orEmpty()
        if (firstClean == "crate" &&
            !pkg.startsWith("io.github.kotlinmania.rustlang.std") &&
            !pkg.startsWith("io.github.kotlinmania.rustlang.alloc")
        ) {
            return null
        }
        if (symClean in inspector.declaredTypeNames) return null
        val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
        return when {
            secondClean == "sync" && symClean in ARC_WEAK_SYMBOLS -> "$allocNs.rcs.arc.$symClean"
            secondClean == "rc" && symClean in RC_WEAK_SYMBOLS -> "$allocNs.rcs.rc.$symClean"
            else -> null
        }
    }

    protected fun tryResolveFfiLeafSymbol(rustLeaf: String): String? {
        if (rustLeaf == "CString") {
            return emitter.resolveStdlibFfiSymbolImport("CString", isAllocCString = true)
        }
        if (rustLeaf in CoreIntrinsicLowering.STDLIB_CORE_FFI_SYMBOLS) {
            return emitter.resolveStdlibFfiSymbolImport(rustLeaf)
        }
        return null
    }

    protected fun resolveStdlibIoType(rawLeaf: String): String? {
        if (headerContext.rawAbiMode) return null
        val leaf = rawLeaf.removePrefix("r#")
        if (leaf == "IoHandle") return "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.io.IoHandle"
        val core = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        if (leaf in setOf("Error", "ErrorKind", "Result")) {
            return "$core.io.error.$leaf"
        }
        if (leaf in setOf("IoSlice", "IoSliceMut")) {
            return "$core.io.ioslice.$leaf"
        }
        if (leaf in setOf("BorrowedBuf", "BorrowedCursor")) {
            return "$core.io.borrowedbuf.$leaf"
        }
        if (leaf in setOf("Seek", "SeekFrom")) {
            return "$core.io.seek.$leaf"
        }
        if (leaf == "Write") {
            return "$core.io.write.Write"
        }
        val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
        return when (leaf) {
            "Read" -> "$allocNs.io.read.Read"
            "BufRead" -> "$allocNs.io.bufread.BufRead"
            "BufReader" -> "$allocNs.io.buffered.bufreader.BufReader"
            "BufWriter" -> "$allocNs.io.buffered.bufwriter.BufWriter"
            "LineWriter" -> "$allocNs.io.buffered.linewriter.LineWriter"
            "copy" -> "$allocNs.io.copy.copy"
            else -> null
        }
    }

    protected fun resolveScopedStdlibIoType(importedPath: String, rawLeaf: String): String? {
        val std = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
        val alloc = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
        return when (importedPath) {
            "$std.io", "$alloc.io", "std.io", "alloc.io" -> resolveStdlibIoType(rawLeaf)
            else -> null
        }
    }

    protected fun isStdlibIoRoot(rawRoot: String): Boolean {
        val root = rawRoot.removePrefix("r#")
        return root == "std" || root == "alloc" ||
            (
                root == "crate" && emitter.currentNamespacePrefix() in
                    setOf(
                        CoreIntrinsicLowering.resolveStdNamespace(headerContext),
                        CoreIntrinsicLowering.resolveAllocNamespace(headerContext),
                    )
            )
    }

    protected fun isIntermediateTypeSegment(
        segment: String,
        idx: Int,
        segments: List<String>,
        baseSegs: List<String> = emptyList(),
    ): Boolean {
        if (segment.firstOrNull()?.isUpperCase() != true) return false
        if (headerContext.crateSubpackageRawLeafNames.isNotEmpty()) {
            val mappedPrefix =
                segments.take(idx + 1).map { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
            val candidateSubpkg = (baseSegs + mappedPrefix).filter { it.isNotEmpty() }.joinToString(".")
            if (candidateSubpkg.isNotEmpty() &&
                headerContext.crateSubpackageRawLeafNames[candidateSubpkg] == segment.removePrefix("r#")
            ) {
                return false
            }
        }
        val kt = rustTypeIdentToKotlin(segment)
        if (kt in inspector.declaredTypeNames ||
            kt in headerContext.crateSymbolSubpackages ||
            headerContext.externalCrateSymbolPackages.values.any { kt in it }
        ) {
            return true
        }
        if (headerContext.crateSymbolSubpackages.isNotEmpty()) return false
        return idx == segments.lastIndex - 1 && segments.last() == "*"
    }

    protected fun mapImportLeafIdent(
        s: String,
        boundRawAlias: String? = null,
        isSelfImport: Boolean = false,
        forceTypeLeaf: Boolean = false,
    ): String =
        when {
            s == "*" -> "*"
            forceTypeLeaf || emitter.isImportedTypeLeaf(s, boundRawAlias, isSelfImport) -> rustTypeIdentToKotlin(s)
            emitter.isKnownFunctionLeafIdent(s) -> rustFunctionIdentToKotlin(s)
            emitter.isImportedScreamingConstLeaf(s, boundRawAlias, isSelfImport) -> rustConstIdentToKotlin(s)
            s.first().isUpperCase() -> rustTypeIdentToKotlin(s)
            else -> rustValueIdentToKotlin(s)
        }

    protected fun mapRelativeUseTail(
        relSegs: List<String>,
        baseSegs: List<String> = emptyList(),
        boundRawAlias: String? = null,
        isSelfImport: Boolean = false,
        forceTypeLeaf: Boolean = false,
    ): List<String> =
        relSegs.mapIndexed { idx, s ->
            if (idx == relSegs.lastIndex) {
                mapImportLeafIdent(s, boundRawAlias, isSelfImport, forceTypeLeaf)
            } else if (isIntermediateTypeSegment(s, idx, relSegs, baseSegs)) {
                rustTypeIdentToKotlin(s)
            } else {
                rustModuleIdentToKotlin(s)
            }
        }

    protected fun resolveIntermediateTypeUsePath(
        nsPrefix: String,
        relSegs: List<String>,
        mappedRelSegs: List<String>,
        baseSegs: List<String> = emptyList(),
    ): String? {
        if (relSegs.size < 2 || headerContext.crateSymbolSubpackages.isEmpty()) return null
        val interTypeIdx =
            (0 until relSegs.lastIndex).firstOrNull { idx ->
                isIntermediateTypeSegment(relSegs[idx], idx, relSegs, baseSegs)
            } ?: return null
        val typeKt = mappedRelSegs[interTypeIdx]
        val targetPrefix = (baseSegs + mappedRelSegs.take(interTypeIdx)).joinToString(".")
        val candidates = headerContext.crateSymbolSubpackages[typeKt].orEmpty()
        val resolvedSub =
            if (targetPrefix in candidates) {
                targetPrefix
            } else {
                emitter.resolveBestSubpackageAmong(
                    candidates.filter { targetPrefix.isEmpty() || it.startsWith("$targetPrefix.") },
                )
            } ?: return null
        return qualifyInCrate(nsPrefix, resolvedSub, mappedRelSegs.drop(interTypeIdx).joinToString("."))
    }

    protected fun resolveFlattenedOrChildSubpackage(
        explicitModule: String,
        candidates: List<String>,
    ): String? {
        emitter.resolveFlattenedInlineModuleSubpackage(explicitModule, candidates)?.let { return it }
        return emitter.resolveBestSubpackageAmong(
            candidates.filter { explicitModule.isEmpty() || it.startsWith("$explicitModule.") },
        )
    }

    protected fun isCoreSyncAtomicPrefix(
        segs: List<String>,
        firstClean: String,
        secondClean: String?,
        thirdClean: String?,
    ): Boolean =
        !headerContext.rawAbiMode &&
            (firstClean != "crate" || isInRustLangCrate()) &&
            segs.size in 4..5 &&
            firstClean in CORE_STD_CRATE_ROOTS &&
            secondClean == "sync" &&
            thirdClean == "atomic"

    companion object {
        internal val CORE_MEM_INTRINSICS: Set<String> get() = activeRules().words("coreMemIntrinsics")
        private val ALLOC_STD_CRATE_ROOTS = wordSet("alloc std crate")
        private val ARC_WEAK_SYMBOLS = wordSet("Arc Weak")
        private val RC_WEAK_SYMBOLS = wordSet("Rc Weak")
        internal val CORE_STD_CRATE_ROOTS = wordSet("core std crate")
        internal val STDLIB_CORE_SUBMODULES: Set<String> get() = activeRules().words("stdlibCoreSubmodules")
        internal val CORE_INTRINSIC_OR_PRELUDE_LEAVES: Set<String>
            get() = activeRules().words("coreIntrinsicOrPreludeLeaves")
    }
}

private class CrossModulePathTargetResolver(
    emitter: KotlinJ2KEmitter,
) : RustModulePathResolver(emitter) {
    fun expandExternalModuleAlias(path: List<String>): List<String>? {
        if (path.size < 2) return null
        val root = path.first().removePrefix("r#")
        val module = scopeBuilder.resolveModuleBinding(root)?.takeIf { it.isModuleImport }?.importedPath ?: return null
        val (crate, submodules) = matchImportedExternalCrate(module, emitter.currentNamespacePrefix()) ?: return null
        if (crate !in STDLIB_CRATE_ROOTS &&
            crate !in headerContext.crateNamespaces &&
            crate !in headerContext.externalCrateSymbolPackages
        ) {
            return null
        }
        return listOf(crate) + submodules + path.drop(1)
    }

    private sealed class BranchDecision {
        object Continue : BranchDecision()

        data class Done(
            val target: Pair<String, List<String>>?,
        ) : BranchDecision()
    }

    fun resolve(
        rawInputSegStrings: List<String>,
        inTypePosition: Boolean,
    ): Pair<String, List<String>>? {
        emitter.resolveInlineCargoTestModulePath(rawInputSegStrings)?.let { return it to emptyList() }
        emitter.resolvePlatformDispatcherExport(rawInputSegStrings)?.let { return it to emptyList() }
        emitter.resolveStdOsTypeTarget(rawInputSegStrings)?.let { return it }
        if (inTypePosition) resolveBTreeMapIterator(rawInputSegStrings)?.let { return it to emptyList() }
        val rawSegStrings = emitter.rewriteCrateRootAliasAndReexportSegments(rawInputSegStrings)
        if (rawSegStrings != rawInputSegStrings) {
            emitter.resolvePlatformDispatcherExport(rawSegStrings)?.let { return it to emptyList() }
        }
        if (rawSegStrings.size < 2) return null
        if (inTypePosition) {
            KotlinImportPathResolver(emitter)
                .resolveDependencyTypeReexport(rawSegStrings, followsLocalReexport = rawSegStrings != rawInputSegStrings)
                ?.let { return it to emptyList() }
        }
        val firstRaw = rawSegStrings.first().removePrefix("r#")
        if (firstRaw in inspector.localInlineModuleNames) return null
        if (inTypePosition) resolveBTreeMapIterator(rawSegStrings)?.let { return it to emptyList() }
        tryResolveEarlyStdlibTarget(rawSegStrings, firstRaw)?.let { return it }
        if (shouldRejectEarlyCrossModulePath(rawSegStrings, firstRaw)) return null
        if (firstRaw == "core") {
            val coreDecision = evaluateCoreRootBranch(rawSegStrings, inTypePosition)
            if (coreDecision is BranchDecision.Done) return coreDecision.target
        }
        val nsPrefix = emitter.currentNamespacePrefix()
        if (scopeBuilder.isImportedModuleInScope(firstRaw) ||
            emitter.isSuppressedStdlibModuleAlias(firstRaw)
        ) {
            return resolveScopedImportedModuleTarget(firstRaw, rawSegStrings.drop(1), nsPrefix, inTypePosition)
        }
        val navDecision = evaluateSelfOrRelativeNavBranch(rawSegStrings, firstRaw, nsPrefix, inTypePosition)
        if (navDecision is BranchDecision.Done) return navDecision.target
        if (firstRaw.firstOrNull()?.isLowerCase() == true) {
            emitter.resolveGlobImportedModule(firstRaw)?.let { return resolve(it + rawSegStrings.drop(1), inTypePosition) }
            return resolveLowercaseExternalCrateTarget(rawSegStrings, firstRaw, inTypePosition)
        }
        return null
    }

    private fun tryResolveEarlyStdlibTarget(
        rawSegStrings: List<String>,
        firstRaw: String,
    ): Pair<String, List<String>>? {
        emitter.resolveQualifiedRustStringLibrarySymbol(rawSegStrings.map { it.removePrefix("r#") })?.let { return it to emptyList() }
        emitter.resolveRustManuallyDropType(rawSegStrings.map { it.removePrefix("r#") })?.let { return it to emptyList() }
        val secondClean = rawSegStrings.getOrNull(1)?.removePrefix("r#")
        val thirdClean = rawSegStrings.getOrNull(2)?.removePrefix("r#")
        if (isCoreSyncAtomicPrefix(rawSegStrings, firstRaw, secondClean, thirdClean)) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            val fourthSym = rawSegStrings[3].removePrefix("r#")
            if (rawSegStrings.size == 5) {
                if (fourthSym.firstOrNull()?.isUpperCase() == true) {
                    return "$coreNs.sync.atomic.${rustTypeIdentToKotlin(fourthSym)}" to listOf(rawSegStrings[4])
                }
            } else {
                val ktSym =
                    if (fourthSym.firstOrNull()?.isUpperCase() == true) {
                        rustTypeIdentToKotlin(fourthSym)
                    } else {
                        rustFunctionIdentToKotlin(fourthSym)
                    }
                return "$coreNs.sync.atomic.$ktSym" to emptyList()
            }
        }
        if (rawSegStrings.size == 3) {
            tryResolveCoreMemIntrinsic(firstRaw, secondClean, thirdClean, requireCoreWhenCrateRoot = false)?.let {
                return it to emptyList()
            }
            tryResolveStdlibErrorTrait(firstRaw, secondClean, thirdClean)?.let {
                return it to emptyList()
            }
            tryResolveStdlibIterSymbol(firstRaw, secondClean, thirdClean)?.let {
                return it to emptyList()
            }
        }
        if (rawSegStrings.size in 3..4) {
            if (secondClean == "io" && isStdlibIoRoot(firstRaw) && thirdClean != null) {
                resolveStdlibIoType(thirdClean)?.let { return it to rawSegStrings.drop(3) }
            }
            emitter.resolveStdOsTypeTarget(rawSegStrings)?.let { return it }
            tryResolveStdlibRcOrArc(firstRaw, secondClean, rawSegStrings[2].removePrefix("r#"))?.let {
                return it to rawSegStrings.drop(3)
            }
        }
        return null
    }

    private fun shouldRejectEarlyCrossModulePath(
        rawSegStrings: List<String>,
        firstRaw: String,
    ): Boolean {
        if (firstRaw == "Self" || firstRaw in PRIMITIVE_TYPE_NAMES) {
            return true
        }
        if (rawSegStrings.dropLast(1).any { it.removePrefix("r#") in STDLIB_PRELUDE_REEXPORT_MODULES }) {
            return true
        }
        return false
    }

    private fun evaluateCoreRootBranch(
        rawSegStrings: List<String>,
        inTypePosition: Boolean,
    ): BranchDecision {
        val isCrateCoreModule =
            headerContext.crateSubpackageRawLeafNames["core"] == "core" ||
                "core" in inspector.localExternalModuleNames
        val secondRaw = rawSegStrings.getOrNull(1)?.removePrefix("r#")
        if (!isCrateCoreModule || secondRaw in STDLIB_MACRO_OR_PRIMITIVE_MODULES || secondRaw in STDLIB_CORE_SUBMODULES) {
            val inCoreCrate = emitter.currentNamespacePrefix() == CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            val leafClean = rawSegStrings.last().removePrefix("r#")
            if (inCoreCrate &&
                rawSegStrings.size >= 3 &&
                secondRaw !in INTRINSICS_OR_FFI &&
                secondRaw !in STDLIB_MACRO_OR_PRIMITIVE_MODULES &&
                leafClean !in CORE_INTRINSIC_OR_PRELUDE_LEAVES
            ) {
                return BranchDecision.Done(resolve(listOf("crate") + rawSegStrings.drop(1), inTypePosition))
            }
            return BranchDecision.Continue
        }
        return BranchDecision.Continue
    }

    private fun resolveScopedImportedModuleTarget(
        firstRaw: String,
        rest: List<String>,
        nsPrefix: String?,
        inTypePosition: Boolean,
    ): Pair<String, List<String>>? {
        val modBinding = scopeBuilder.resolveModuleBinding(firstRaw) ?: return null
        val importedPath = modBinding.importedPath ?: return null
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        if (firstRaw == "intrinsics" && rest.size == 1) {
            val intrinsicName = rest[0].removePrefix("r#")
            if (intrinsicName in CORE_MEM_INTRINSICS &&
                (importedPath == "core.intrinsics" || importedPath == "std.intrinsics" || importedPath == "$coreNs.intrinsics")
            ) {
                return "$coreNs.mem.${rustFunctionIdentToKotlin(intrinsicName)}" to emptyList()
            }
        }
        if (rest.size == 1 &&
            !headerContext.rawAbiMode &&
            (importedPath.endsWith(".os.raw") || importedPath.endsWith(".ffi"))
        ) {
            tryResolveFfiLeafSymbol(rest[0].removePrefix("r#"))?.let { return it to emptyList() }
        }
        val stdNs = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
        if (importedPath == "$stdNs.env" && rest.size == 1) {
            val name = mapImportLeafIdent(rest.single(), forceTypeLeaf = inTypePosition)
            return "$importedPath.$name" to emptyList()
        }
        if (rest.isNotEmpty()) {
            resolveScopedStdlibIoType(importedPath, rest.first())?.let { return it to rest.drop(1) }
        }
        if (rest.isNotEmpty() && importedPath in setOf("$stdNs.ffi", "std.ffi")) {
            emitter.resolveStdOsTypeTarget(listOf("std", "ffi") + rest)?.let { return it }
        }
        val isSameCrateImport = nsPrefix != null && (importedPath == nsPrefix || importedPath.startsWith("$nsPrefix."))
        if (isSameCrateImport && rest.isNotEmpty()) {
            if (importedPath == nsPrefix) {
                return resolvePeeledImportTarget(listOf("crate"), rest, inTypePosition)
            }
            return resolveSameCrateBoundSubpackageTarget(importedPath.removePrefix("$nsPrefix."), rest, nsPrefix, inTypePosition)
        }
        val matchedExtCrate = matchImportedExternalCrate(importedPath, nsPrefix)
        if (matchedExtCrate != null && rest.isNotEmpty()) {
            return resolvePeeledImportTarget(listOf(matchedExtCrate.first) + matchedExtCrate.second, rest, inTypePosition)
        }
        return null
    }

    private fun resolvePeeledImportTarget(
        prefixSegs: List<String>,
        rest: List<String>,
        inTypePosition: Boolean,
    ): Pair<String, List<String>>? {
        for (trailingCount in 0..1) {
            if (rest.size <= trailingCount) continue
            val effectiveRest = rest.dropLast(trailingCount)
            val midSegs = effectiveRest.dropLast(1)
            val allMidLower = midSegs.all { it.removePrefix("r#").firstOrNull()?.isLowerCase() == true }
            if (allMidLower) {
                val resolved =
                    emitter.resolveKotlinImportPath(
                        prefixSegs + effectiveRest,
                        forceTypeLeaf = inTypePosition || trailingCount > 0,
                    )
                if (resolved != null) {
                    return resolved to rest.takeLast(trailingCount)
                }
            }
        }
        return null
    }

    private fun resolveSameCrateBoundSubpackageTarget(
        boundSubpkg: String,
        rest: List<String>,
        nsPrefix: String,
        inTypePosition: Boolean,
    ): Pair<String, List<String>>? {
        val candidateRaw = listOf("crate") + boundSubpkg.split('.').filter { it.isNotEmpty() } + rest
        val rewritten = emitter.rewriteCrateRootAliasAndReexportSegments(candidateRaw)
        if (rewritten != candidateRaw && rewritten.size >= 2) {
            resolvePeeledImportTarget(rewritten.take(1), rewritten.drop(1), inTypePosition)?.let { return it }
        }
        val subpkgLeafMap = headerContext.crateSubpackageRawLeafNames
        val symSubpkgMap = headerContext.crateSymbolSubpackages
        val boundExistsInCrate =
            boundSubpkg in subpkgLeafMap ||
                subpkgLeafMap.keys.any { it.startsWith("$boundSubpkg.") } ||
                symSubpkgMap.values.any { pkgs -> pkgs.any { it == boundSubpkg || it.startsWith("$boundSubpkg.") } }
        var resolvedBoundSubpkg =
            headerContext.crateFlattenedInlineModules[boundSubpkg]
                ?: boundSubpkg.takeIf { boundExistsInCrate }
        if (resolvedBoundSubpkg == null) {
            var anc = boundSubpkg
            while ('.' in anc) {
                anc = anc.substringBeforeLast('.')
                if (anc in subpkgLeafMap || symSubpkgMap.values.any { anc in it }) {
                    resolvedBoundSubpkg = anc
                    break
                }
            }
            if (resolvedBoundSubpkg == null && symSubpkgMap.values.any { "" in it }) {
                resolvedBoundSubpkg = ""
            }
        }
        var modSubpkg = resolvedBoundSubpkg ?: return null
        var rustSubpkg = boundSubpkg
        var idx = 0
        while (idx < rest.lastIndex) {
            val segClean = rest[idx].removePrefix("r#")
            val module = rustModuleIdentToKotlin(segClean.replace('-', '_'))
            val nextRustSub = listOf(rustSubpkg, module).filter(String::isNotEmpty).joinToString(".")
            val nextSub = listOf(modSubpkg, module).filter(String::isNotEmpty).joinToString(".")
            // `mod features { struct Features }`: the type in a path is not the module of its name.
            modSubpkg = headerContext.crateFlattenedInlineModules[nextRustSub]?.takeUnless { segClean.first().isUpperCase() }
                ?: nextSub.takeIf { subpkgLeafMap[it] == segClean || subpkgLeafMap.keys.any { key -> key.startsWith("$it.") } }
                ?: break
            rustSubpkg = nextRustSub
            idx++
        }
        val symRaw = rest[idx]
        val trailing = rest.drop(idx + 1)
        val symKt = mapImportLeafIdent(symRaw, forceTypeLeaf = inTypePosition || trailing.isNotEmpty())
        val candidateSymKts =
            if (!inTypePosition && trailing.isEmpty()) {
                listOf(
                    symKt,
                    rustConstIdentToKotlin(symRaw),
                    rustFunctionIdentToKotlin(symRaw),
                    rustTypeIdentToKotlin(symRaw),
                    rustValueIdentToKotlin(symRaw),
                ).distinct()
            } else {
                listOf(symKt)
            }
        for (candSymKt in candidateSymKts) {
            val symCandidates = symSubpkgMap[candSymKt].orEmpty()
            val scopedCandidates =
                when {
                    modSubpkg in symCandidates -> listOf(modSubpkg)
                    modSubpkg.isEmpty() -> symCandidates
                    else -> symCandidates.filter { it.startsWith("$modSubpkg.") }
                }
            val finalSubpkg = emitter.resolveBestSubpackageAmong(scopedCandidates)
            if (finalSubpkg != null) {
                return qualifyInCrate(nsPrefix, finalSubpkg, candSymKt) to trailing
            }
        }
        if (trailing.isEmpty() && !inTypePosition) {
            val leafModKt = rustModuleIdentToKotlin(symRaw.removePrefix("r#").replace('-', '_'))
            val childModSubpkg = if (modSubpkg.isEmpty()) leafModKt else "$modSubpkg.$leafModKt"
            if (childModSubpkg in subpkgLeafMap && symSubpkgMap["call"]?.contains(childModSubpkg) == true) {
                return "$nsPrefix.$childModSubpkg.call as ${symRaw.removePrefix("r#")}" to emptyList()
            }
        }
        emitter.resolveExternalDepReexportPkg(modSubpkg, symKt, nsPrefix)?.let { return it to trailing }
        return qualifyInCrate(nsPrefix, modSubpkg, symKt) to trailing
    }

    private fun matchImportedExternalCrate(
        importedPath: String,
        nsPrefix: String?,
    ): Pair<String, List<String>>? {
        if (importedPath in headerContext.crateNamespaces) {
            return importedPath to emptyList()
        }
        val effectiveNamespaces = linkedMapOf<String, String>()
        effectiveNamespaces["core"] = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        effectiveNamespaces["alloc"] = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
        effectiveNamespaces["std"] = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
        effectiveNamespaces["libc"] = FfiInteropCollector.resolveLibcNamespace(headerContext)
        effectiveNamespaces.putAll(headerContext.crateNamespaces)
        effectiveNamespaces.entries
            .mapNotNull { (k, v) ->
                val cleanNs = v.trim().removeSuffix(".")
                when {
                    cleanNs.isEmpty() || cleanNs == nsPrefix -> null
                    importedPath == cleanNs -> Triple(k, cleanNs.length, emptyList<String>())
                    importedPath.startsWith("$cleanNs.") -> {
                        val subSegs = importedPath.removePrefix("$cleanNs.").split('.').filter { it.isNotEmpty() }
                        Triple(k, cleanNs.length, subSegs)
                    }
                    importedPath == k -> Triple(k, k.length, emptyList<String>())
                    importedPath.startsWith("$k.") -> {
                        val subSegs = importedPath.removePrefix("$k.").split('.').filter { it.isNotEmpty() }
                        Triple(k, k.length, subSegs)
                    }
                    else -> null
                }
            }.maxByOrNull { it.second }
            ?.let { return it.first to it.third }
        val groupPrefix = cleanDotPrefix(headerContext.projectGroup)
        if (groupPrefix != null && importedPath.startsWith("$groupPrefix.")) {
            val afterGroup = importedPath.removePrefix("$groupPrefix.").split('.').filter { it.isNotEmpty() }
            if (afterGroup.isNotEmpty()) {
                return afterGroup.first() to afterGroup.drop(1)
            }
        }
        if (importedPath.isNotEmpty() &&
            importedPath != nsPrefix &&
            (nsPrefix == null || !importedPath.startsWith("$nsPrefix."))
        ) {
            val parts = importedPath.split('.').filter { it.isNotEmpty() }
            val head = parts.firstOrNull()?.removePrefix("r#")
            if (head != null && head.firstOrNull()?.isLowerCase() == true && head !in NAV_KEYWORDS && head !in IGNORED_USE_ROOTS) {
                return head to parts.drop(1)
            }
        }
        return null
    }

    private fun evaluateSelfOrRelativeNavBranch(
        rawSegStrings: List<String>,
        firstRaw: String,
        nsPrefix: String?,
        inTypePosition: Boolean,
    ): BranchDecision {
        val firstModKt = rustModuleIdentToKotlin(firstRaw.replace('-', '_'))
        val curSub = emitter.currentSubpackageString()
        val childSubpkg = if (curSub.isEmpty()) firstModKt else "$curSub.$firstModKt"
        val isChildCrateMod =
            firstRaw !in NAV_KEYWORDS &&
                firstRaw !in headerContext.selfCrateAliases &&
                (
                    firstRaw in inspector.localExternalModuleNames ||
                        (
                            nsPrefix != null &&
                                firstModKt.isNotEmpty() &&
                                (
                                    (headerContext.isModuleRootSource && headerContext.crateSubpackageRawLeafNames[childSubpkg] == firstRaw) ||
                                        (
                                            curSub.isEmpty() &&
                                                (
                                                    firstRaw in headerContext.crateFlatFileModules ||
                                                        headerContext.crateSubpackageRawLeafNames[childSubpkg] == firstRaw
                                                )
                                        )
                                )
                        )
                )
        val isSelfOrRelNav =
            firstRaw in NAV_KEYWORDS || firstRaw in headerContext.selfCrateAliases || isChildCrateMod
        if (!isSelfOrRelNav) return BranchDecision.Continue
        val effectiveSegs = if (isChildCrateMod) listOf("self") + rawSegStrings else rawSegStrings
        val navCount =
            effectiveSegs
                .takeWhile {
                    val c = it.removePrefix("r#")
                    c in NAV_KEYWORDS || c in headerContext.selfCrateAliases
                }.size
                .coerceAtLeast(1)
        val afterNav = effectiveSegs.drop(navCount)
        if (afterNav.isEmpty()) return BranchDecision.Done(null)
        if (afterNav.size == 1) {
            val direct = emitter.resolveKotlinImportPath(effectiveSegs, forceTypeLeaf = inTypePosition)
            return BranchDecision.Done(direct?.let { it to emptyList() })
        }
        val hasCrateInventory =
            headerContext.crateSubpackageRawLeafNames.isNotEmpty() ||
                headerContext.crateSymbolSubpackages.isNotEmpty()
        for (trailingCount in 0..1) {
            if (afterNav.size <= trailingCount) continue
            val candidateSegs = effectiveSegs.dropLast(trailingCount)
            val midSegs = afterNav.dropLast(1 + trailingCount)
            val resolved =
                emitter.resolveKotlinImportPath(
                    candidateSegs,
                    forceTypeLeaf = inTypePosition || trailingCount > 0,
                ) ?: continue
            if (midSegs.isEmpty()) {
                return BranchDecision.Done(resolved to effectiveSegs.takeLast(trailingCount))
            }
            val allMidLower = midSegs.all { it.removePrefix("r#").firstOrNull()?.isLowerCase() == true }
            if (nsPrefix != null && resolved.startsWith("$nsPrefix.") && hasCrateInventory) {
                val afterNs = resolved.removePrefix("$nsPrefix.")
                val candSubpkg = afterNs.substringBeforeLast('.', missingDelimiterValue = "")
                val symSimple = afterNs.substringAfterLast('.')
                val expectedRawLeaf = midSegs.last().removePrefix("r#")
                if ((candSubpkg.isEmpty() && expectedRawLeaf in headerContext.crateFlatFileModules) ||
                    headerContext.crateSubpackageRawLeafNames[candSubpkg] == expectedRawLeaf ||
                    headerContext.crateSymbolSubpackages[symSimple]?.contains(candSubpkg) == true ||
                    (
                        candSubpkg == emitter.currentSubpackageString() &&
                            (
                                symSimple in inspector.declaredTypeNames ||
                                    symSimple in headerContext.moduleDeclaredTypeNames ||
                                    symSimple in inspector.declaredConstNames.values ||
                                    emitter.isDeclaredTopLevelFnKotlinName(symSimple)
                            )
                    )
                ) {
                    return BranchDecision.Done(resolved to rawSegStrings.takeLast(trailingCount))
                }
                if (allMidLower) {
                    val bestSub = emitter.resolveBestSubpackageForSymbol(symSimple)
                    if (bestSub != null) {
                        return BranchDecision.Done(qualifyInCrate(nsPrefix, bestSub, symSimple) to rawSegStrings.takeLast(trailingCount))
                    }
                }
            } else if (allMidLower) {
                return BranchDecision.Done(resolved to rawSegStrings.takeLast(trailingCount))
            }
        }
        return BranchDecision.Done(null)
    }

    private fun resolveLowercaseExternalCrateTarget(
        rawSegStrings: List<String>,
        firstRaw: String,
        inTypePosition: Boolean,
    ): Pair<String, List<String>>? {
        val firstAsType = rustTypeIdentToKotlin(firstRaw)
        if (firstAsType in inspector.declaredTypeNames ||
            firstRaw in inspector.declaredTypeNames ||
            firstAsType in emitter.activeTypeParamNames ||
            emitter.resolveImportedUppercaseTypeBinding(firstRaw) != null ||
            firstAsType in headerContext.crateSymbolSubpackages ||
            firstRaw in headerContext.crateSymbolSubpackages
        ) {
            return null
        }
        if (firstRaw in STDLIB_CRATE_ROOTS) {
            val firstUpperIdx = (1 until rawSegStrings.size).firstOrNull { rawSegStrings[it].removePrefix("r#").firstOrNull()?.isUpperCase() == true }
            val headLeaf = firstUpperIdx?.let { rawSegStrings[it].removePrefix("r#") } ?: rawSegStrings.last().removePrefix("r#")
            if (headLeaf in TIER2_ERASED_OR_BUILTIN_STDLIB_CROSS_LEAVES) {
                return null
            }
        }
        val firstModKtForInline = rustModuleIdentToKotlin(firstRaw)
        val isExplicitConfiguredExternal =
            firstRaw in headerContext.crateNamespaces ||
                firstModKtForInline in headerContext.crateNamespaces ||
                firstRaw in STDLIB_CRATE_ROOTS
        if (rawSegStrings.size == 2 && inTypePosition && !isExplicitConfiguredExternal) {
            val nsPrefix = emitter.currentNamespacePrefix()
            val leafKt = mapImportLeafIdent(rawSegStrings[1], forceTypeLeaf = true)
            val inlineSubpkgs =
                headerContext.crateFlattenedInlineModules.entries
                    .filter { (k, _) -> k == firstModKtForInline || k.endsWith(".$firstModKtForInline") }
                    .map { it.value }
                    .toSet()
            val symSubpkgs = headerContext.crateSymbolSubpackages[leafKt].orEmpty()
            val matchedSubpkg =
                emitter.resolveBestSubpackageAmong(symSubpkgs.filter { it in inlineSubpkgs })
                    ?: emitter.resolveBestSubpackageAmong(symSubpkgs).takeIf { inlineSubpkgs.isNotEmpty() }
            if (nsPrefix != null && matchedSubpkg != null) {
                return qualifyInCrate(nsPrefix, matchedSubpkg, leafKt) to emptyList()
            }
        }
        if (!inTypePosition && rawSegStrings.size == 2 && !isKnownExternalCrateRoot(firstRaw)) {
            return null
        }
        val midSegs = rawSegStrings.drop(1).dropLast(1)
        if (midSegs.all { it.removePrefix("r#").firstOrNull()?.isLowerCase() == true }) {
            val resolved = emitter.resolveKotlinImportPath(rawSegStrings, forceTypeLeaf = inTypePosition) ?: return null
            return resolved to emptyList()
        }
        val firstUpperIdx =
            (1 until rawSegStrings.lastIndex).firstOrNull { idx ->
                rawSegStrings[idx].removePrefix("r#").firstOrNull()?.isUpperCase() == true
            }
        if (firstUpperIdx != null &&
            rawSegStrings.subList(1, firstUpperIdx).all { it.removePrefix("r#").firstOrNull()?.isLowerCase() == true } &&
            isKnownExternalCrateRoot(firstRaw)
        ) {
            val resolved = emitter.resolveKotlinImportPath(rawSegStrings.take(firstUpperIdx + 1), forceTypeLeaf = true) ?: return null
            return resolved to rawSegStrings.drop(firstUpperIdx + 1)
        }
        return null
    }

    private fun isKnownExternalCrateRoot(firstRaw: String): Boolean {
        val modKt = rustModuleIdentToKotlin(firstRaw)
        return modKt in headerContext.crateNamespaces ||
            firstRaw in headerContext.crateNamespaces ||
            firstRaw in STDLIB_CRATE_ROOTS ||
            (
                firstRaw !in STDLIB_UNIMPORTED_SUBMODULES &&
                    firstRaw !in IGNORED_USE_ROOTS &&
                    firstRaw !in PRIMITIVE_TYPE_NAMES &&
                    firstRaw !in NAV_KEYWORDS
            )
    }

    companion object {
        private val INTRINSICS_OR_FFI = setOf("intrinsics", "ffi")
        private val TIER2_ERASED_OR_BUILTIN_STDLIB_CROSS_LEAVES =
            wordSet(
                "Option Some None Result Ok Err Box Cow NoDrop String " +
                    "HashMap HashSet Formatter Write DebugStruct DebugTuple DebugList DebugSet DebugMap",
            )
        private val NAV_KEYWORDS = setOf("crate", "super", "self")
    }
}

private class KotlinImportPathResolver(
    emitter: KotlinJ2KEmitter,
) : RustModulePathResolver(emitter) {
    fun resolveDependencyTypeReexport(
        segments: List<String>,
        followsLocalReexport: Boolean,
        boundRawAlias: String? = null,
    ): String? {
        val target = emitter.followPublicDependencyTypeReexports(segments, followsLocalReexport) ?: return null
        val mapped = mapRelativeUseTail(target, emptyList(), boundRawAlias, isSelfImport = false, forceTypeLeaf = true)
        return resolveExternalCrateUsePath(target, target.first(), mapped, isSelfImport = false)
    }

    /**
     * The type that is not `pub` which [segments] names, as a module beneath the one that has it can: `crate::rsa::N`. The
     * crate's table of symbols leaves it out, and would give a public type of that name in another module.
     */
    private fun privateType(segments: List<String>): String? {
        if (segments.size < 2 || segments.first() !in setOf("crate", "super") || segments.last().firstOrNull()?.isUpperCase() != true) return null
        val module = emitter.expressionTypes?.module ?: return null
        val found = TranslationSession.crateInference.index.resolve(segments.map { it.removePrefix("r#") }, module) ?: return null
        val visibility =
            when (val item = found.item) {
                is Item.Struct -> item.vis
                is Item.Enum -> item.vis
                else -> return null
            }
        val name = rustTypeIdentToKotlin(found.path.last())
        val subpackage = TranslationSession.crateInference.packageOf(found.module)
        if (visibility !is Visibility.Inherited || subpackage in headerContext.crateSymbolSubpackages[name].orEmpty()) return null
        return qualifyInCrate(emitter.currentNamespacePrefix() ?: return null, subpackage, name)
    }

    fun resolve(
        rawSegsInput: List<String>,
        boundRawAlias: String? = null,
        isSelfImport: Boolean = false,
        forceTypeLeaf: Boolean = false,
    ): String? {
        if (!isSelfImport) emitter.resolveInlineCargoTestModulePath(rawSegsInput)?.let { return it }
        if (!isSelfImport) emitter.resolvePlatformDispatcherExport(rawSegsInput)?.let { return it }
        if (!isSelfImport) privateType(rawSegsInput)?.let { return it }
        val originalSegs = emitter.normalizeNetcLibcSegments(rawSegsInput)
        if (originalSegs.isEmpty()) return null
        if (!isSelfImport) {
            tryResolveEarlyStdlibOrFfiUsePath(originalSegs, forceTypeLeaf)?.let { return it }
        }
        val scopedPath = if (isSelfImport) null else CrossModulePathTargetResolver(emitter).expandExternalModuleAlias(originalSegs)
        val rewrittenSegs = emitter.rewriteCrateRootAliasAndReexportSegments(scopedPath ?: rawSegsInput)
        if (rewrittenSegs.isEmpty()) return null
        if (!isSelfImport && rewrittenSegs != rawSegsInput) {
            emitter.resolvePlatformDispatcherExport(rewrittenSegs)?.let { return it }
        }
        val segs = emitter.normalizeNetcLibcSegments(rewrittenSegs)
        val root = segs.first()
        val leaf = segs.last().removePrefix("r#")
        if (!isSelfImport && (forceTypeLeaf || (leaf.firstOrNull()?.isUpperCase() == true && leaf.any(Char::isLowerCase)))) {
            resolveDependencyTypeReexport(segs, followsLocalReexport = rewrittenSegs != rawSegsInput, boundRawAlias)?.let { return it }
        }
        resolveStdUnixFdReexport(segs, boundRawAlias, isSelfImport, forceTypeLeaf)?.let { return it }
        if (root in PRIMITIVE_TYPE_NAMES) return null
        if (root.firstOrNull()?.isUpperCase() == true && segs.size > 1) {
            tryResolveUppercaseRootUsePath(segs, root, boundRawAlias, isSelfImport, forceTypeLeaf)?.let { return it }
        }
        if (root == "self") {
            return resolveSelfUsePath(segs.drop(1), boundRawAlias, isSelfImport, forceTypeLeaf)
        }
        if (root == "super") {
            return resolveSuperUsePath(segs, boundRawAlias, isSelfImport, forceTypeLeaf)
        }
        if (root in inspector.localExternalModuleNames) {
            return resolve(listOf("self") + segs, boundRawAlias, isSelfImport, forceTypeLeaf)
        }
        if (segs.size >= 2 && !isSelfImport) {
            val binding = scopeBuilder.resolveModuleBinding(root)?.takeIf { it.isModuleImport }
            val importedPath = binding?.importedPath
            val namespace = emitter.currentNamespacePrefix()
            if (importedPath != null && namespace != null && emitter.targetPlatformAffinitySubpackage().isNotEmpty() &&
                importedPath.startsWith("$namespace.")
            ) {
                val target = emitter.resolveCrossModulePathTarget(segs, inTypePosition = forceTypeLeaf)
                if (target != null && target.second.isEmpty()) return target.first
            }
            if (importedPath != null && root !in STDLIB_CRATE_ROOTS && root !in headerContext.crateNamespaces) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
                val stdNs = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
                val syntheticStdSegs =
                    when {
                        importedPath.startsWith("$coreNs.") ->
                            listOf("core") + importedPath.removePrefix("$coreNs.").split(".") + segs.drop(1)
                        importedPath.startsWith("$allocNs.") ->
                            listOf("alloc") + importedPath.removePrefix("$allocNs.").split(".") + segs.drop(1)
                        importedPath.startsWith("$stdNs.") ->
                            listOf("std") + importedPath.removePrefix("$stdNs.").split(".") + segs.drop(1)
                        else -> null
                    }
                if (syntheticStdSegs != null) {
                    return resolve(syntheticStdSegs, boundRawAlias, isSelfImport, forceTypeLeaf)
                }
            }
        }
        tryRedirectImplicitLocalOrCrateRoot(segs, root, boundRawAlias, isSelfImport, forceTypeLeaf)?.let { return it }
        if (!isSelfImport &&
            root in activeRules().words("stdlibCoreSubmodules") &&
            root !in headerContext.crateNamespaces &&
            headerContext.externalCrateSymbolPackages[root] == null &&
            root !in headerContext.crateSubpackageRawLeafNames.values &&
            !headerContext.isDocExample
        ) {
            resolve(listOf("core") + segs, boundRawAlias, isSelfImport, forceTypeLeaf)?.let { return it }
        }
        if (root in IGNORED_USE_ROOTS) return null
        if (root in STDLIB_CRATE_ROOTS && segs.getOrNull(1) in STDLIB_MACRO_OR_PRIMITIVE_MODULES) return null
        if (!isSelfImport && segs != originalSegs) {
            tryResolveEarlyStdlibOrFfiUsePath(segs, forceTypeLeaf)?.let { return it }
        }
        if (!isSelfImport && headerContext.rawAbiMode && segs.last().removePrefix("r#") == "c_void") return null
        val isCrateSelfRoot = root == "crate" || root in headerContext.selfCrateAliases
        val mapped =
            if (isCrateSelfRoot) {
                listOf(rustModuleIdentToKotlin(root)) +
                    mapRelativeUseTail(segs.drop(1), emptyList(), boundRawAlias, isSelfImport, forceTypeLeaf)
            } else {
                mapRelativeUseTail(segs, emptyList(), boundRawAlias, isSelfImport, forceTypeLeaf)
            }
        if (mapped.size < 2) return null
        return if (isCrateSelfRoot) {
            resolveCrateRootUsePath(segs, mapped)
        } else {
            resolveExternalCrateUsePath(segs, root, mapped, isSelfImport)
        }
    }

    private fun resolveStdUnixFdReexport(
        segs: List<String>,
        boundRawAlias: String?,
        isSelfImport: Boolean,
        forceTypeLeaf: Boolean,
    ): String? {
        if (isSelfImport || !emitter.isStdUnixIoUse(segs)) return null
        val namespace = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
        val isLocalStd = emitter.currentNamespacePrefix() == namespace
        val leaf = segs.last().removePrefix("r#")
        val fdPackage = "$namespace.os.fd"
        // std/os/unix/io/mod.rs reexports os::fd::* alongside its own StdioExt.
        if (leaf == "*") return "$namespace.os.unix.io.*"
        val kotlinLeaf = mapImportLeafIdent(leaf, boundRawAlias, isSelfImport, forceTypeLeaf)
        val indexedInFd =
            fdPackage in headerContext.externalCrateSymbolPackages["std"]?.get(kotlinLeaf).orEmpty() ||
                (isLocalStd && "os.fd" in headerContext.crateSymbolSubpackages[kotlinLeaf].orEmpty())
        return if (indexedInFd || leaf in STD_FD_REEXPORTS) "$fdPackage.$kotlinLeaf" else null
    }

    private fun tryResolveUppercaseRootUsePath(
        segs: List<String>,
        root: String,
        boundRawAlias: String?,
        isSelfImport: Boolean,
        forceTypeLeaf: Boolean,
    ): String? {
        val rootTypeKt = rustTypeIdentToKotlin(root)
        if (rootTypeKt in inspector.declaredTypeNames) {
            return resolve(listOf("self") + segs, boundRawAlias, isSelfImport, forceTypeLeaf)
        }
        val scopedImportedPath = scopeBuilder.resolveModuleBinding(root)?.importedPath?.takeIf { '.' in it }
        if (scopedImportedPath != null) {
            return "$scopedImportedPath.${formatUppercaseUseTail(segs.drop(1), boundRawAlias, isSelfImport)}"
        }
        val importedPkg = emitter.importedSimpleNameToPkg[rootTypeKt]
        if (importedPkg != null) {
            return "$importedPkg.${formatUppercaseUseTail(segs, boundRawAlias, isSelfImport)}"
        }
        if (headerContext.crateSymbolSubpackages[rootTypeKt]?.isNotEmpty() == true) {
            val subPkg = emitter.resolveBestSubpackageForSymbol(rootTypeKt)
            val nsPrefix = emitter.currentNamespacePrefix()
            if (nsPrefix != null) {
                return qualifyInCrate(nsPrefix, subPkg.orEmpty(), formatUppercaseUseTail(segs, boundRawAlias, isSelfImport))
            }
        }
        val importedGlobs = mutableListOf<UseLeaf>()
        inspector.allUseItems.forEach { collectUseLeaves(it.tree, emptyList(), importedGlobs) }
        val packages =
            importedGlobs
                .filter { leaf ->
                    val firstChar = leaf.segments.firstOrNull()?.firstOrNull()
                    leaf.segments.lastOrNull() == "*" && firstChar?.isLowerCase() == true
                }.mapNotNull { resolve(it.segments, isSelfImport = it.isSelfImport) }
                .map { it.removeSuffix(".*") }
                .distinct()
        return if (packages.size == 1) {
            "${packages.single()}.${formatUppercaseUseTail(segs, boundRawAlias, isSelfImport)}"
        } else {
            null
        }
    }

    private fun formatUppercaseUseTail(
        tailSegs: List<String>,
        boundRawAlias: String?,
        isSelfImport: Boolean,
    ): String =
        tailSegs.joinToString(".") { seg ->
            val cleanSeg = seg.removePrefix("r#")
            when {
                cleanSeg == "*" -> "*"
                emitter.isImportedScreamingConstLeaf(cleanSeg, boundRawAlias, isSelfImport) -> rustConstIdentToKotlin(cleanSeg)
                else -> rustTypeIdentToKotlin(cleanSeg)
            }
        }

    private fun isBlockedNonEnumCrateGlob(
        relSegs: List<String>,
        baseSegs: List<String>,
    ): Boolean {
        if (relSegs.last() != "*" || headerContext.crateSymbolSubpackages.isEmpty()) return false
        val isEnumGlob =
            relSegs.size >= 2 &&
                isIntermediateTypeSegment(relSegs[relSegs.lastIndex - 1], relSegs.lastIndex - 1, relSegs, baseSegs)
        return !isEnumGlob
    }

    private fun tryResolveRelativeSubpackageLeaf(
        nsPrefix: String,
        relSegs: List<String>,
        mappedTail: List<String>,
        baseSegs: List<String>,
        allowSingleSuperFallback: Boolean,
    ): String? {
        resolveIntermediateTypeUsePath(nsPrefix, relSegs, mappedTail, baseSegs)?.let { return it }
        val leafSym = mappedTail.last()
        if (leafSym == "*" || headerContext.crateSymbolSubpackages.isEmpty()) return null
        val explicitModule = (baseSegs + mappedTail.dropLast(1)).joinToString(".")
        val curSub = emitter.currentSubpackageString()
        if (explicitModule == curSub &&
            (
                leafSym in inspector.declaredTypeNames ||
                    leafSym in headerContext.moduleDeclaredTypeNames ||
                    leafSym in inspector.declaredConstNames.values ||
                    emitter.isDeclaredTopLevelFnKotlinName(leafSym) ||
                    relSegs.last().removePrefix("r#") in inspector.declaredTopLevelFnRawNames
            )
        ) {
            return qualifyInCrate(nsPrefix, explicitModule, leafSym)
        }
        val candidates = headerContext.crateSymbolSubpackages[leafSym]
        if (candidates != null) {
            if (explicitModule in candidates) return qualifyInCrate(nsPrefix, explicitModule, leafSym)
            resolveFlattenedOrChildSubpackage(explicitModule, candidates)?.let {
                return qualifyInCrate(nsPrefix, it, leafSym)
            }
            if (allowSingleSuperFallback && relSegs.size == 1) {
                emitter.resolveExternalDepReexportPkg(explicitModule, leafSym, nsPrefix)?.let { return it }
                emitter.resolveBestSubpackageForSymbol(leafSym)?.let { return qualifyInCrate(nsPrefix, it, leafSym) }
            }
        } else if (allowSingleSuperFallback && relSegs.size == 1) {
            emitter.resolveExternalDepReexportPkg(explicitModule, leafSym, nsPrefix)?.let { return it }
        }
        return null
    }

    private fun computeSuperBaseSegs(
        curSubSegs: List<String>,
        superCount: Int,
        firstRem: String,
    ): List<String> {
        var baseSegs = if (superCount >= curSubSegs.size) emptyList() else curSubSegs.dropLast(superCount)
        if (headerContext.includedSubdirModuleMap.isEmpty()) return baseSegs
        if (baseSegs.size == 1) {
            val includedRoots = headerContext.includedSubdirModuleMap.values.mapTo(hashSetOf(), ::rustModuleIdentToKotlin)
            val expectedRoot = headerContext.includedSubdirModuleMap[firstRem]?.let(::rustModuleIdentToKotlin)
            if (baseSegs[0] in includedRoots && expectedRoot != baseSegs[0]) {
                baseSegs = emptyList()
            }
        }
        if (baseSegs.isEmpty()) {
            headerContext.includedSubdirModuleMap[firstRem]?.let { baseSegs = listOf(rustModuleIdentToKotlin(it)) }
        }
        return baseSegs
    }

    private fun resolveSelfUsePath(
        afterSelf: List<String>,
        boundRawAlias: String?,
        isSelfImport: Boolean,
        forceTypeLeaf: Boolean,
    ): String? {
        if (afterSelf.isEmpty()) return null
        val curPkg = cleanDotPrefix(headerContext.packageName) ?: return null
        val curSubpkg = emitter.currentSubpackageString()
        val curSubSegs = if (curSubpkg.isEmpty()) emptyList() else curSubpkg.split('.')
        if (isBlockedNonEnumCrateGlob(afterSelf, curSubSegs)) return null
        val mappedTail = mapRelativeUseTail(afterSelf, curSubSegs, boundRawAlias, isSelfImport, forceTypeLeaf)
        val nsPrefix = emitter.currentNamespacePrefix()
        if (nsPrefix != null) {
            if (!forceTypeLeaf) resolveRelativeModuleUsePath(nsPrefix, afterSelf, curSubSegs)?.let { return it }
            val resolved =
                tryResolveRelativeSubpackageLeaf(nsPrefix, afterSelf, mappedTail, curSubSegs, allowSingleSuperFallback = false)
            if (resolved != null) return resolved
        }
        return "$curPkg.${mappedTail.joinToString(".")}"
    }

    private fun resolveSuperUsePath(
        segs: List<String>,
        boundRawAlias: String?,
        isSelfImport: Boolean,
        forceTypeLeaf: Boolean,
    ): String? {
        val superCount = segs.takeWhile { it == "super" }.size
        val rem = segs.drop(superCount)
        if (rem.isEmpty()) return null
        val nsPrefix = emitter.currentNamespacePrefix() ?: return null
        val curSubpkg = emitter.currentSubpackageString()
        val curSubSegs = if (curSubpkg.isEmpty()) emptyList() else curSubpkg.split('.')
        val baseSegs = computeSuperBaseSegs(emitter.sourceModuleSegments(curSubSegs), superCount, rem.first())
        if (isBlockedNonEnumCrateGlob(rem, baseSegs)) return null
        val inherited = headerContext.crateModuleUseAliases[baseSegs.joinToString(".")]?.get(rem.first().removePrefix("r#"))
        if (inherited != null) {
            resolve(inherited + rem.drop(1), boundRawAlias, isSelfImport, forceTypeLeaf)?.let { return it }
        }
        if (!forceTypeLeaf) resolveRelativeModuleUsePath(nsPrefix, rem, baseSegs)?.let { return it }
        val mappedRem = mapRelativeUseTail(rem, baseSegs, boundRawAlias, isSelfImport, forceTypeLeaf)
        tryResolveRelativeSubpackageLeaf(nsPrefix, rem, mappedRem, baseSegs, allowSingleSuperFallback = true)?.let { return it }
        if (!isSelfImport && !headerContext.rawAbiMode && isInRustLangCrate()) {
            val resolvedModSegs = baseSegs + rem.dropLast(1).map { rustModuleIdentToKotlin(it.removePrefix("r#")) }
            if (resolvedModSegs == OS_RAW_SEGS || resolvedModSegs == FFI_SEGS) {
                tryResolveFfiLeafSymbol(rem.last().removePrefix("r#"))?.let { return it }
            }
        }
        if (baseSegs.isEmpty() && rem[0].removePrefix("r#") in headerContext.crateFlatFileModules) {
            return if (rem.size >= 2) "$nsPrefix.${mappedRem.drop(1).joinToString(".")}" else nsPrefix
        }
        return "$nsPrefix.${(baseSegs + mappedRem).joinToString(".")}"
    }

    private fun resolveRelativeModuleUsePath(nsPrefix: String, tail: List<String>, base: List<String>): String? {
        val leaf = tail.last().removePrefix("r#")
        if (leaf.firstOrNull()?.isLowerCase() != true) return null
        val module = (base + tail.map { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }).joinToString(".")
        if (headerContext.crateSubpackageRawLeafNames[module] == leaf || module in headerContext.crateFlattenedInlineModules) {
            return "$nsPrefix.$module"
        }
        return null
    }

    private fun tryRedirectImplicitLocalOrCrateRoot(
        segs: List<String>,
        root: String,
        boundRawAlias: String?,
        isSelfImport: Boolean,
        forceTypeLeaf: Boolean,
    ): String? {
        if (root in IGNORED_USE_ROOTS ||
            root in STDLIB_CRATE_ROOTS ||
            root == "crate" ||
            root in headerContext.selfCrateAliases ||
            root in PROC_OR_SERDE_DERIVE_CRATES
        ) {
            return null
        }
        val cleanRoot = root.removePrefix("r#")
        val rootCrateKey = rustModuleIdentToKotlin(cleanRoot)
        val isConfiguredExtCrate =
            cleanRoot in headerContext.crateNamespaces ||
                rootCrateKey in headerContext.crateNamespaces ||
                rootCrateKey in headerContext.externalCrateSymbolPackages
        if (isConfiguredExtCrate) return null
        if (segs.size == 1 && !isSelfImport) {
            val leafKt = mapImportLeafIdent(cleanRoot, boundRawAlias, isSelfImport, forceTypeLeaf)
            val isKnownLocalCrateSymbol =
                leafKt in headerContext.crateSymbolSubpackages ||
                    cleanRoot in inspector.declaredTypeNames ||
                    rustTypeIdentToKotlin(cleanRoot) in inspector.declaredTypeNames ||
                    cleanRoot in inspector.declaredTopLevelFnRawNames ||
                    cleanRoot in inspector.declaredConstNames
            return if (isKnownLocalCrateSymbol) {
                resolve(listOf("crate") + segs, boundRawAlias, isSelfImport, forceTypeLeaf)
            } else {
                null
            }
        }
        if (segs.size >= 2) {
            val curSubpkg = emitter.currentSubpackageString()
            val nestedChildSubpkg = if (curSubpkg.isEmpty()) rootCrateKey else "$curSubpkg.$rootCrateKey"
            val isDeclaredChildMod =
                cleanRoot in inspector.localInlineModuleNames ||
                    emitter.file.items.any { it is Item.Mod && it.ident.cleanIdent() == cleanRoot } ||
                    nestedChildSubpkg in headerContext.crateSubpackageRawLeafNames
            if (isDeclaredChildMod) {
                return resolve(listOf("self") + segs.drop(1), boundRawAlias, isSelfImport, forceTypeLeaf)
            }
            val targetModPkg = segs.dropLast(1).joinToString(".") { rustModuleIdentToKotlin(it.removePrefix("r#")) }
            val cleanLast = segs.last().removePrefix("r#")
            val verifiedInCrateSymbols = isVerifiedCrateSubmoduleSymbol(targetModPkg, cleanLast)
            val rootKnownCrateModule =
                verifiedInCrateSymbols ||
                    cleanRoot in headerContext.includedSubdirModuleMap ||
                    cleanRoot in headerContext.crateSubpackageRawLeafNames.values ||
                    rootCrateKey in headerContext.crateSubpackageRawLeafNames.keys
            if (rootKnownCrateModule) {
                return resolve(listOf("crate") + segs, boundRawAlias, isSelfImport, forceTypeLeaf)
            }
        }
        return null
    }

    private fun isVerifiedCrateSubmoduleSymbol(targetModPkg: String, cleanLast: String): Boolean =
        emitter.verifiedCrateSubmoduleSymbolCache.getOrPut(targetModPkg to cleanLast) {
            val symSubpkgMap = headerContext.crateSymbolSubpackages
            if (symSubpkgMap.isEmpty()) {
                false
            } else if (cleanLast == "*") {
                symSubpkgMap.values.any { pkgs -> pkgs.any { it == targetModPkg || it.startsWith("$targetModPkg.") } }
            } else {
                val candidateLeafNames =
                    listOf(
                        rustTypeIdentToKotlin(cleanLast),
                        rustFunctionIdentToKotlin(cleanLast),
                        rustConstIdentToKotlin(cleanLast),
                        rustValueIdentToKotlin(cleanLast),
                    ).distinct()
                candidateLeafNames.any { sym ->
                    val pkgs = symSubpkgMap[sym].orEmpty()
                    pkgs.any { it == targetModPkg || it.startsWith("$targetModPkg.") } ||
                        headerContext.crateStructFieldTypes.keys.any { k ->
                            k == "$targetModPkg.$sym" || k.startsWith("$targetModPkg.$sym.")
                        } ||
                        headerContext.crateFnReturnTypes.keys.any { k ->
                            k == "$targetModPkg.$sym" || k.startsWith("$targetModPkg.$sym.")
                        }
                }
            }
        }

    private fun tryResolveEarlyStdlibOrFfiUsePath(
        segs: List<String>,
        forceTypeLeaf: Boolean,
    ): String? {
        val cleanSegs = segs.map { it.removePrefix("r#") }
        resolveBTreeMapIterator(cleanSegs)?.let { return it }
        emitter.resolveStdOsTypeTarget(cleanSegs)?.takeIf { it.second.isEmpty() }?.let { return it.first }
        emitter.resolveQualifiedRustStringLibrarySymbol(cleanSegs)?.let { return it }
        emitter.resolveRustManuallyDropType(cleanSegs)?.let { return it }
        if (cleanSegs.size == 2) {
            val importedModule = scopeBuilder.resolveModuleBinding(cleanSegs[0])?.takeIf { it.isModuleImport }?.importedPath
            if (importedModule != null) {
                resolveScopedStdlibIoType(importedModule, cleanSegs[1])?.let { return it }
            }
        }
        if (!headerContext.rawAbiMode &&
            cleanSegs.size == 2 &&
            cleanSegs[0] == "libc" &&
            cleanSegs[1] in CoreIntrinsicLowering.STDLIB_CORE_FFI_SYMBOLS
        ) {
            emitter.resolveStdlibFfiSymbolImport(cleanSegs[1])?.let { return it }
        }
        if (cleanSegs.size == 3) {
            if (cleanSegs[1] == "io" && isStdlibIoRoot(cleanSegs[0])) {
                resolveStdlibIoType(cleanSegs[2])?.let { return it }
            }
            tryResolveCoreMemIntrinsic(cleanSegs[0], cleanSegs[1], cleanSegs[2], requireCoreWhenCrateRoot = true)?.let {
                return it
            }
            tryResolveStdlibErrorTrait(cleanSegs[0], cleanSegs[1], cleanSegs[2])?.let {
                return it
            }
            tryResolveStdlibIterSymbol(cleanSegs[0], cleanSegs[1], cleanSegs[2])?.let {
                return it
            }
        }
        if (isCoreSyncAtomicPrefix(cleanSegs, cleanSegs[0], cleanSegs.getOrNull(1), cleanSegs.getOrNull(2))) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            if (cleanSegs.size == 5 && cleanSegs[3] == "Ordering") {
                return "$coreNs.sync.atomic.Ordering.${rustTypeIdentToKotlin(cleanSegs[4])}"
            }
            if (cleanSegs.size == 4 && cleanSegs[3] != "*") {
                val s = cleanSegs[3]
                val ktSym =
                    when {
                        forceTypeLeaf || s.firstOrNull()?.isUpperCase() == true -> rustTypeIdentToKotlin(s)
                        emitter.isKnownFunctionLeafIdent(s) -> rustFunctionIdentToKotlin(s)
                        else -> rustValueIdentToKotlin(s)
                    }
                return "$coreNs.sync.atomic.$ktSym"
            }
        }
        if (headerContext.rawAbiMode) return null
        val isStdOrCrateFfi =
            (cleanSegs.size == 3 && (cleanSegs[0] == "core" || cleanSegs[0] == "std") && cleanSegs[1] == "ffi") ||
                (cleanSegs.size == 4 && cleanSegs[0] == "std" && cleanSegs[1] == "os" && cleanSegs[2] == "raw") ||
                (cleanSegs.size == 3 && cleanSegs[0] == "crate" && cleanSegs[1] == "ffi" && isInRustLangCrate()) ||
                (
                    cleanSegs.size == 4 &&
                        cleanSegs[0] == "crate" &&
                        cleanSegs[1] == "os" &&
                        cleanSegs[2] == "raw" &&
                        headerContext.packageName?.startsWith("io.github.kotlinmania.rustlang.std") == true
                )
        if (isStdOrCrateFfi) {
            tryResolveFfiLeafSymbol(cleanSegs.last())?.let { return it }
        }
        if (cleanSegs == listOf("std", "fs", "OpenOptionsExt")) {
            emitter.runtimeDeficitReports += "std::fs::OpenOptionsExt has no Rust declaration. Use the platform's std::os::*::fs::OpenOptionsExt."
        }
        if (cleanSegs.size == 3 && cleanSegs[0] == "alloc" && cleanSegs[1] == "ffi" && cleanSegs[2] == "CString") {
            emitter.resolveStdlibFfiSymbolImport("CString", isAllocCString = true)?.let { return it }
        }
        if (!headerContext.rawAbiMode &&
            cleanSegs.size == 3 &&
            (cleanSegs[0] == "core" || cleanSegs[0] == "std") &&
            cleanSegs[1] == "str" &&
            cleanSegs[2] in setOf("from_utf8", "from_utf8_mut", "from_utf8_unchecked", "from_utf8_unchecked_mut", "from_utf8_lossy")
        ) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            return "$coreNs.str.${rustFunctionIdentToKotlin(cleanSegs[2])}"
        }
        if (!headerContext.rawAbiMode &&
            cleanSegs.size == 3 &&
            (cleanSegs[0] == "alloc" || cleanSegs[0] == "std") &&
            cleanSegs[1] == "vec" &&
            cleanSegs[2] == "Vec" &&
            "Vec" !in inspector.declaredTypeNames
        ) {
            val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
            return "$allocNs.vec.Vec"
        }
        if (cleanSegs.size == 3) {
            tryResolveStdlibRcOrArc(cleanSegs[0], cleanSegs[1], cleanSegs[2])?.let { return it }
        }
        return null
    }

    private fun resolveCrateRootUsePath(
        segs: List<String>,
        mapped: List<String>,
    ): String? {
        val nsPrefix = emitter.currentNamespacePrefix()
        val curPkg = headerContext.packageName.orEmpty()
        if (nsPrefix != null && ".detect.os." in curPkg && mapped.last() == "Feature" && "detect" in segs) {
            val osTailSegs = curPkg.substringAfter(".detect.os.").split('.').filter { it.isNotEmpty() }
            val archSub = osTailSegs.firstOrNull { cand -> "detect.arch.$cand" in headerContext.crateSubpackageRawLeafNames }
            if (archSub != null) return "$nsPrefix.detect.arch.$archSub.Feature"
        }
        val afterRoot = segs.drop(1)
        val mappedTail = mapped.drop(1)
        val leafSym = mappedTail.last()
        if (nsPrefix != null) resolveRelativeModuleUsePath(nsPrefix, afterRoot, emptyList())?.let { return it }
        if (afterRoot.last() == "*" && headerContext.crateSymbolSubpackages.isNotEmpty()) {
            val isRootOrPreludeGlob = afterRoot.size == 1 || (afterRoot.size == 2 && afterRoot[0] == "prelude")
            if (isRootOrPreludeGlob && nsPrefix != null && headerContext.packageName != nsPrefix) {
                return "$nsPrefix.*"
            }
            if (afterRoot.size >= 2 &&
                isIntermediateTypeSegment(afterRoot[afterRoot.lastIndex - 1], afterRoot.lastIndex - 1, afterRoot)
            ) {
                val enumKt = rustTypeIdentToKotlin(afterRoot[afterRoot.lastIndex - 1])
                val sub = emitter.resolveBestSubpackageForSymbol(enumKt)
                if (nsPrefix != null && sub != null) {
                    return qualifyInCrate(nsPrefix, sub, "$enumKt.*")
                }
            }
            return null
        }
        if (afterRoot.size == 1 && leafSym != "*" && nsPrefix != null && headerContext.crateSymbolSubpackages.isNotEmpty()) {
            resolveSingleSegmentCrateRootLeaf(nsPrefix, afterRoot[0], leafSym)?.let { return it }
        }
        if (nsPrefix != null) {
            resolveIntermediateTypeUsePath(nsPrefix, afterRoot, mappedTail)?.let { return it }
            if (afterRoot.size >= 2 && leafSym != "*") {
                resolveMultiSegmentCrateRootLeaf(nsPrefix, afterRoot, mappedTail, leafSym)?.let { return it }
            }
        }
        val includedPrefix =
            headerContext.includedSubdirModuleMap[afterRoot.first()]
                ?.let(::rustModuleIdentToKotlin)
                ?.takeIf { it.isNotEmpty() }
        val tail =
            when {
                mappedTail.dropLast(1).joinToString(".") in headerContext.crateSubpackageRawLeafNames -> mappedTail.joinToString(".")
                segs.size >= 3 && segs[1] in headerContext.crateFlatFileModules -> leafSym
                includedPrefix != null -> "$includedPrefix.${mappedTail.joinToString(".")}"
                else -> mappedTail.joinToString(".")
            }
        return if (nsPrefix != null) "$nsPrefix.$tail" else tail
    }

    private fun resolveSingleSegmentCrateRootLeaf(
        nsPrefix: String,
        rawSeg: String,
        leafSym: String,
    ): String? {
        val rawLeaf = rawSeg.removePrefix("r#")
        val isLowerIdent = rawLeaf.firstOrNull()?.isLowerCase() == true
        if (isLowerIdent && !emitter.isKnownFunctionLeafIdent(rawSeg)) {
            val leafMod = rustModuleIdentToKotlin(rawLeaf.replace('-', '_'))
            if (leafMod in headerContext.crateSubpackageRawLeafNames) {
                return "$nsPrefix.$leafMod"
            }
        }
        fun currentFileQualifyIfLocal(sym: String, rawMatch: Boolean = false): String? {
            if ("" in headerContext.crateSymbolSubpackages[sym].orEmpty()) return null
            val inCurrentFile =
                sym in inspector.declaredTypeNames ||
                    sym in headerContext.moduleDeclaredTypeNames ||
                    sym in inspector.declaredConstNames.values ||
                    emitter.isDeclaredTopLevelFnKotlinName(sym) ||
                    rawMatch
            return if (inCurrentFile) qualifyInCrate(nsPrefix, emitter.currentSubpackageString(), sym) else null
        }
        if (!isLowerIdent || emitter.isKnownFunctionLeafIdent(rawSeg)) {
            currentFileQualifyIfLocal(leafSym, rawMatch = rawLeaf in inspector.declaredTopLevelFnRawNames)?.let { return it }
            emitter.resolveBestSubpackageForSymbol(leafSym)?.let { return qualifyInCrate(nsPrefix, it, leafSym) }
        }
        if (isLowerIdent) {
            val typeKt = rustTypeIdentToKotlin(rawSeg)
            currentFileQualifyIfLocal(typeKt)?.let { return it }
            emitter.resolveBestSubpackageForSymbol(typeKt)?.let { return qualifyInCrate(nsPrefix, it, typeKt) }
            currentFileQualifyIfLocal(leafSym, rawMatch = rawLeaf in inspector.declaredTopLevelFnRawNames)?.let { return it }
            emitter.resolveBestSubpackageForSymbol(leafSym)?.let { return qualifyInCrate(nsPrefix, it, leafSym) }
        }
        if (isInRustLangCrate() &&
            leafSym !in inspector.declaredTypeNames &&
            leafSym !in inspector.declaredConstNames.values &&
            !emitter.isDeclaredTopLevelFnKotlinName(leafSym)
        ) {
            for (extCrate in STDLIB_SEARCH_CRATES) {
                val extPkgs = headerContext.externalCrateSymbolPackages[extCrate]?.get(leafSym)
                if (!extPkgs.isNullOrEmpty()) {
                    return "${extPkgs.first()}.$leafSym"
                }
            }
        }
        return null
    }

    private fun resolveMultiSegmentCrateRootLeaf(
        nsPrefix: String,
        afterRoot: List<String>,
        mappedTail: List<String>,
        leafSym: String,
    ): String? {
        val explicitModule = mappedTail.dropLast(1).joinToString(".")
        val rawLastClean = afterRoot.last().removePrefix("r#")
        val isLowerModuleCandidate =
            rawLastClean.firstOrNull()?.isLowerCase() == true && !emitter.isKnownFunctionLeafIdent(rawLastClean)
        val expectedLeafKt = if (isLowerModuleCandidate) rustModuleIdentToKotlin(rawLastClean.replace('-', '_')) else ""
        val exactChild = if (explicitModule.isEmpty()) expectedLeafKt else "$explicitModule.$expectedLeafKt"
        if (isLowerModuleCandidate && exactChild in headerContext.crateSubpackageRawLeafNames) {
            return "$nsPrefix.$exactChild"
        }
        val normalizedExplicitModule =
            if (explicitModule == "os.wasi.ffi" || explicitModule.startsWith("os.wasi.ffi.")) {
                explicitModule.replaceFirst("os.wasi.ffi", "os.unix.ffi")
            } else {
                explicitModule
            }
        val curSub = emitter.currentSubpackageString()
        if (explicitModule == curSub &&
            (
                leafSym in inspector.declaredTypeNames ||
                    leafSym in headerContext.moduleDeclaredTypeNames ||
                    leafSym in inspector.declaredConstNames.values ||
                    emitter.isDeclaredTopLevelFnKotlinName(leafSym) ||
                    rawLastClean in inspector.declaredTopLevelFnRawNames
            )
        ) {
            return qualifyInCrate(nsPrefix, explicitModule, leafSym)
        }
        val candidates = headerContext.crateSymbolSubpackages[leafSym]
        if (!candidates.isNullOrEmpty()) {
            val sub =
                when {
                    explicitModule in candidates -> explicitModule
                    normalizedExplicitModule in candidates -> normalizedExplicitModule
                    else ->
                        emitter.resolveFlattenedInlineModuleSubpackage(explicitModule, candidates)
                            ?: emitter.resolveFlattenedInlineModuleSubpackage(normalizedExplicitModule, candidates)
                            ?: emitter.resolveBestSubpackageAmong(candidates.filter { it.startsWith("$explicitModule.") })
                            ?: emitter.resolveBestSubpackageAmong(candidates.filter { it.startsWith("$normalizedExplicitModule.") })
                }
            if (sub != null) return qualifyInCrate(nsPrefix, sub, leafSym)
        }
        emitter.resolveExternalDepReexportPkg(explicitModule, leafSym, nsPrefix)?.let { return it }
        if (isLowerModuleCandidate && exactChild !in headerContext.crateSubpackageRawLeafNames) {
            val matchingModSubpkgs =
                headerContext.crateSubpackageRawLeafNames.entries
                    .filter { (subKey, rawLeaf) ->
                        rawLeaf == rawLastClean && (explicitModule.isEmpty() || subKey.startsWith("$explicitModule."))
                    }.map { it.key }
            emitter.resolveBestSubpackageAmong(matchingModSubpkgs)?.let { return "$nsPrefix.$it" }
        }
        if (!candidates.isNullOrEmpty()) {
            emitter.resolveBestSubpackageForSymbol(leafSym)?.let { return qualifyInCrate(nsPrefix, it, leafSym) }
        }
        return null
    }

    private fun resolveExternalCrateUsePath(
        segs: List<String>,
        root: String,
        mapped: List<String>,
        isSelfImport: Boolean,
    ): String? {
        val crateKey = resolveEffectiveExternalCrateKey(root, mapped.first())
        val customCrateNs =
            cleanConfiguredCrateNamespace(crateKey)
                ?: when (root) {
                    "core" -> CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                    "alloc" -> CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
                    "std" -> CoreIntrinsicLowering.resolveStdNamespace(headerContext)
                    "libc" -> FfiInteropCollector.resolveLibcNamespace(headerContext)
                    else -> null
                }
        val flattenSubmodules =
            headerContext.projectGroup == "io.github.kotlinmania" &&
                crateKey in FLAT_KOTLINMANIA_CRATES &&
                mapped.size > 2
        val effectiveTail = if (flattenSubmodules) mapped.last() else mapped.drop(1).joinToString(".")
        if (customCrateNs != null) {
            return resolveConfiguredExternalCrateUsePath(
                segs = segs,
                root = root,
                crateKey = crateKey,
                customCrateNs = customCrateNs,
                mapped = mapped,
                effectiveTail = effectiveTail,
                isSelfImport = isSelfImport,
            )
        }
        val cleanRoot = root.removePrefix("r#")
        if (cleanRoot.firstOrNull()?.isUpperCase() == true &&
            cleanRoot !in headerContext.crateNamespaces &&
            crateKey !in headerContext.crateNamespaces &&
            headerContext.externalCrateSymbolPackages[crateKey] == null
        ) {
            return null
        }
        val joined = "$crateKey.$effectiveTail"
        val groupPrefix = cleanDotPrefix(headerContext.projectGroup)
        if (root !in STDLIB_CRATE_ROOTS &&
            root !in headerContext.crateNamespaces &&
            crateKey !in headerContext.crateNamespaces &&
            headerContext.externalCrateSymbolPackages[crateKey] == null
        ) {
            emitter.unavailableExternalCrates += root
        }
        return if (groupPrefix != null && !joined.startsWith("$groupPrefix.")) "$groupPrefix.$joined" else joined
    }

    private fun resolveEffectiveExternalCrateKey(root: String, rawCrateKey: String): String {
        if (headerContext.projectGroup != "io.github.kotlinmania") return rawCrateKey
        val aliasTarget = activeRules().map("defaultKotlinmaniaCrateAliases")[root] ?: return rawCrateKey
        if (headerContext.crateNamespaces[rawCrateKey] != null) return rawCrateKey
        val targetNs = "io.github.kotlinmania.$aliasTarget"
        val pkg = headerContext.packageName
        if (headerContext.projectNamespace == targetNs || pkg == targetNs || pkg?.startsWith("$targetNs.") == true) {
            return rawCrateKey
        }
        return aliasTarget
    }

    private fun resolveConfiguredExternalCrateUsePath(
        segs: List<String>,
        root: String,
        crateKey: String,
        customCrateNs: String,
        mapped: List<String>,
        effectiveTail: String,
        isSelfImport: Boolean,
    ): String? {
        val candidateCrates =
            when (crateKey) {
                "std" -> if (isSelfImport) listOf("alloc", "core") else listOf("std", "alloc", "core")
                "alloc" -> if (isSelfImport) listOf("core") else listOf("alloc", "core")
                else -> if (isSelfImport) emptyList() else listOf(crateKey)
            }
        val anyCandidateExtPkgs = candidateCrates.any { headerContext.externalCrateSymbolPackages[it] != null }
        val secondSeg = segs.getOrNull(1)?.removePrefix("r#")
        if (root in STDLIB_CRATE_ROOTS && (secondSeg == "f32" || secondSeg == "f64") && mapped.size >= 3) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            val tailAfterPrim =
                if (segs.getOrNull(2)?.removePrefix("r#") == "consts") {
                    mapped.drop(3)
                } else {
                    mapped.drop(2)
                }
            if (tailAfterPrim.isNotEmpty()) {
                return "$coreNs.num.$secondSeg.${tailAfterPrim.joinToString(".")}"
            }
        }
        if (root in STDLIB_CRATE_ROOTS && secondSeg in STDLIB_PRIMITIVE_OR_PRELUDE_SECOND_SEGS) {
            return null
        }
        if (root in STDLIB_CRATE_ROOTS) {
            resolveCanonicalStdlibUsePath(mapped)?.let { return it }
        }
        val mappedLeaf = mapped.lastOrNull()
        if (anyCandidateExtPkgs && mappedLeaf != null && mappedLeaf != "*") {
            resolveIndexedExternalSymbol(candidateCrates, mapped, segs.last(), mappedLeaf)?.let { return it }
        } else if (root in STDLIB_CRATE_ROOTS && mappedLeaf == "*") {
            if (anyCandidateExtPkgs && mapped.size >= 4) {
                resolveExternalPenultOwnerType(candidateCrates, mapped, mappedLeaf)?.let { return it }
            }
        }
        return "$customCrateNs.$effectiveTail"
    }

    private fun resolveCanonicalStdlibUsePath(mapped: List<String>): String? {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
        val stdNs = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
        val btreeNs = cleanConfiguredCrateNamespace("btree") ?: "io.github.kotlinmania.btree"
        val leaf = mapped.lastOrNull() ?: return null
        if (mapped.size >= 3 && (mapped[1] == "collections" || mapped[1] == "btreemap" || mapped[1] == "btreeset")) {
            if (leaf == "BTreeMap" || leaf == "BTreeSet") {
                if (btreeNs == emitter.currentNamespacePrefix()) {
                    emitter.resolveBestSubpackageForSymbol(leaf)?.let { return qualifyInCrate(btreeNs, it, leaf) }
                }
                return "$btreeNs.$leaf"
            }
        }
        if (mapped.size != 3) return null
        val sub = mapped[1]
        return when {
            sub == "mem" && leaf == "MaybeUninit" -> "$coreNs.mem.maybeuninit.MaybeUninit"
            sub == "mem" && leaf == "ManuallyDrop" -> "$coreNs.mem.manuallydrop.ManuallyDrop"
            sub == "mem" && leaf == "drop" -> "$coreNs.mem.drop"
            sub == "num" && leaf == "Wrapping" -> "$coreNs.num.wrapping.Wrapping"
            sub == "cell" && leaf == "OnceCell" -> "$coreNs.cell.once.OnceCell"
            sub == "cell" && leaf in STDLIB_CELL_TYPES -> "$coreNs.cell.$leaf"
            sub == "vec" && leaf == "Vec" -> "$allocNs.vec.Vec"
            sub == "result" && leaf == "Result" -> "$coreNs.result.Result"
            sub == "fmt" && leaf == "Error" -> "$coreNs.fmt.Error"
            sub == "io" && leaf == "Error" -> "$coreNs.io.error.Error"
            sub == "marker" && leaf == "PhantomData" -> "$coreNs.marker.PhantomData"
            sub == "thread" && leaf == "ThreadId" -> "$stdNs.thread.id.ThreadId"
            sub == "cmp" && (leaf == "min" || leaf == "max") -> "$coreNs.cmp.$leaf"
            sub == "slice" && leaf in setOf("fromRef", "fromMut", "fromRawParts", "fromRawPartsMut") -> "$coreNs.slice.raw.$leaf"
            sub == "ops" && leaf in setOf("Bound", "Range", "RangeBounds", "RangeFrom", "RangeFull", "RangeInclusive", "RangeTo", "RangeToInclusive") -> "$coreNs.ops.range.$leaf"
            sub == "ops" && leaf == "ControlFlow" -> "$coreNs.ops.controlflow.ControlFlow"
            sub == "any" && leaf == "TypeId" -> "$coreNs.any.TypeId"
            sub == "time" && leaf == "Duration" -> "$coreNs.time.Duration"
            sub == "time" && leaf == "Instant" -> "$stdNs.time.Instant"
            else -> null
        }
    }

    private fun resolveCrateNamespaceForLookup(searchCrate: String): String? =
        cleanConfiguredCrateNamespace(searchCrate)
            ?: when (searchCrate) {
                "core" -> CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                "alloc" -> CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
                "std" -> CoreIntrinsicLowering.resolveStdNamespace(headerContext)
                "libc" -> FfiInteropCollector.resolveLibcNamespace(headerContext)
                else -> null
            }

    private fun resolveIndexedExternalSymbol(
        candidateCrates: List<String>,
        mapped: List<String>,
        lastRaw: String,
        mappedLeaf: String,
    ): String? {
        val midPath = mapped.drop(1).dropLast(1).joinToString(".")
        for (searchCrate in candidateCrates) {
            val searchNs = resolveCrateNamespaceForLookup(searchCrate) ?: continue
            val exactPkg = if (midPath.isEmpty()) searchNs else "$searchNs.$midPath"
            val candidates = headerContext.externalCrateSymbolPackages[searchCrate]?.get(mappedLeaf).orEmpty()
            if (exactPkg in candidates) {
                return "$exactPkg.$mappedLeaf"
            }
        }
        val cleanLastRaw = lastRaw.removePrefix("r#")
        if (cleanLastRaw.firstOrNull()?.isLowerCase() == true) {
            val subTail = mapped.drop(1).joinToString(".")
            for (searchCrate in candidateCrates) {
                val searchNs = resolveCrateNamespaceForLookup(searchCrate) ?: continue
                val searchExtPkgs = headerContext.externalCrateSymbolPackages[searchCrate] ?: continue
                val candidateSubPkg = if (subTail.isEmpty()) searchNs else "$searchNs.$subTail"
                if (searchExtPkgs.values.any { pkgs -> pkgs.any { it == candidateSubPkg || it.startsWith("$candidateSubPkg.") } }) {
                    return candidateSubPkg
                }
            }
        }
        val indexedTargetCur = emitter.targetPlatformAffinitySubpackage()
        for (searchCrate in candidateCrates) {
            val searchNs = resolveCrateNamespaceForLookup(searchCrate) ?: continue
            val candidates = headerContext.externalCrateSymbolPackages[searchCrate]?.get(mappedLeaf).orEmpty()
            if (candidates.isNotEmpty()) {
                matchExternalSymbolPackage(searchCrate, searchNs, midPath, candidates, targetAffinityCur = indexedTargetCur)?.let { return "$it.$mappedLeaf" }
            }
        }
        for (searchCrate in candidateCrates) {
            val candidates = headerContext.externalCrateSymbolPackages[searchCrate]?.get(mappedLeaf)
            if (!candidates.isNullOrEmpty()) {
                val ownerNs = resolveCrateNamespaceForLookup(searchCrate)
                val bestPkg = if (ownerNs != null) matchExternalSymbolPackage(searchCrate, ownerNs, "", candidates, targetAffinityCur = indexedTargetCur) else null
                return "${bestPkg ?: candidates.first()}.$mappedLeaf"
            }
        }
        return resolveExternalPenultOwnerType(candidateCrates, mapped, mappedLeaf)
    }

    private fun resolveExternalPenultOwnerType(
        candidateCrates: List<String>,
        mapped: List<String>,
        mappedLeaf: String,
    ): String? {
        if (mapped.size < 3 || mapped[mapped.size - 2].firstOrNull()?.isUpperCase() != true) return null
        val penultType = mapped[mapped.size - 2]
        val ownerMidPath = mapped.drop(1).dropLast(2).joinToString(".")
        for (searchCrate in candidateCrates) {
            val searchNs = resolveCrateNamespaceForLookup(searchCrate) ?: continue
            val ownerCandidates = headerContext.externalCrateSymbolPackages[searchCrate]?.get(penultType) ?: continue
            val resolvedOwnerPkg =
                matchExternalSymbolPackage(searchCrate, searchNs, ownerMidPath, ownerCandidates, expandLibmMath = false, targetAffinityCur = emitter.targetPlatformAffinitySubpackage())
                    ?: ownerCandidates.firstOrNull()
            if (resolvedOwnerPkg != null) return "$resolvedOwnerPkg.$penultType.$mappedLeaf"
        }
        return null
    }

    companion object {
        private val OS_RAW_SEGS = listOf("os", "raw")
        private val STD_FD_REEXPORTS = wordSet("RawFd AsRawFd FromRawFd IntoRawFd OwnedFd BorrowedFd AsFd STDIN STDOUT STDERR")
        private val FFI_SEGS = listOf("ffi")
        private val PROC_OR_SERDE_DERIVE_CRATES = wordSet("proc_macro serde_derive serde_derive_internals")
        private val STDLIB_SEARCH_CRATES = listOf("core", "alloc", "std")
        private val STDLIB_CELL_TYPES: Set<String> get() = activeRules().words("stdlibCellTypes")
        private val STDLIB_PRIMITIVE_OR_PRELUDE_SECOND_SEGS: Set<String>
            get() = activeRules().words("stdlibPrimitiveOrPreludeSecondSegs")
    }
}

internal fun KotlinJ2KEmitter.renderItemUse(
    item: Item.Use,
    indent: String,
    bodyTokensForPubUseFilter: KotlinCodeTokenIndex? = null,
): String = UseItemImportEmitter(this).render(item, indent, bodyTokensForPubUseFilter)

internal fun collectUseLeaves(
    tree: UseTree,
    prefix: List<String>,
    out: MutableList<UseLeaf>,
) {
    when (tree) {
        is UseTree.Path -> tree.tree?.let { collectUseLeaves(it, prefix + tree.ident.toString(), out) }
        is UseTree.Name -> {
            val seg = tree.ident.toString()
            val alias =
                tree.rename
                    ?.ident
                    ?.cleanIdent()
                    ?.takeIf { it != "_" }
            if (seg != "self") {
                out.add(UseLeaf(segments = prefix + seg, alias = alias, isSelfImport = false))
            } else if (prefix.isNotEmpty()) {
                out.add(UseLeaf(segments = prefix, alias = alias, isSelfImport = true))
            }
        }
        is UseTree.Glob -> out.add(UseLeaf(segments = prefix + "*", alias = null, isSelfImport = false))
        is UseTree.Group -> tree.items.toList().forEach { collectUseLeaves(it, prefix, out) }
    }
}

internal fun KotlinJ2KEmitter.collectInlineModUses(modItem: Item.Mod, out: MutableList<Item.Use>) {
    val content = modItem.content as? ModContent.Inline ?: return
    for (sub in content.items) {
        if (itemHasDocOnlyCfg(sub)) continue
        when (sub) {
            is Item.Use -> out += sub
            is Item.Mod -> collectInlineModUses(sub, out)
            else -> {}
        }
    }
}

/**
 * Classifies `use` leaves, registers module/symbol bindings in lexical scope, and renders
 * filtered Kotlin `import` directives from Rust `Item.Use` trees.
 */
private class UseItemImportEmitter(
    private val emitter: KotlinJ2KEmitter,
) {
    private val headerContext get() = emitter.headerContext
    private val inspector get() = emitter.inspector
    private val scopeBuilder get() = emitter.scopeBuilder

    private fun resolveStdlibModuleUse(segments: List<String>): String? {
        val core = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val alloc = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
        val std = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
        val root = segments.firstOrNull()?.removePrefix("r#") ?: return null
        val namespace =
            when (root) {
                "core" -> core
                "alloc" -> alloc
                "std" -> std
                "crate" -> emitter.currentNamespacePrefix()
                else -> return null
            }
        if (segments.size == 3 && segments[1].removePrefix("r#") == "sync" && segments[2].removePrefix("r#") == "atomic") {
            return namespace?.takeIf { it == core || it == std }?.let { "$core.sync.atomic" }
        }
        if (segments.size != 2) return null
        val module = segments[1].removePrefix("r#")
        // These module names can also occur as function leaves elsewhere in the crate index.
        return when (module) {
            "env", "fs", "net", "os", "path", "process", "thread" ->
                namespace?.takeIf { it == std }?.let { "$it.$module" }
            "io" -> namespace?.takeIf { it == std || it == alloc }?.let { "$it.io" }
            "error", "sync", "time" -> namespace?.takeIf { it == std || it == core }?.let { "$it.$module" }
            "fmt" -> namespace?.takeIf { it == std || it == core || it == alloc }?.let { "$it.fmt" }
            "any", "ascii", "borrow", "cell", "cmp", "convert", "ffi", "future", "hash", "hint",
            "iter", "marker", "mem", "num", "ops", "option", "panic", "pin", "ptr", "result",
            "slice", "task",
            -> namespace?.takeIf { it == std || it == core }?.let { "$core.$module" }
            else -> null
        }
    }

    /** A const generic argument (`AsChunks<u8, BLOCK_LEN>`) parses as a type path, though it names a constant. */
    private fun isCrateConstant(rawName: String): Boolean {
        val bare = rawName.trim('_')
        return !headerContext.rawAbiMode &&
            bare.length >= 2 &&
            KotlinNamingPolicy.Default.isScreamingSnakeCase(bare) &&
            rustConstIdentToKotlin(rawName) in headerContext.crateSymbolSubpackages
    }

    fun isImportedTypeLeaf(lastSeg: String, boundRawAlias: String?, isSelfImport: Boolean): Boolean {
        if (isSelfImport || lastSeg == "*") return false
        val cleanLast = lastSeg.removePrefix("r#").trim()
        if (!headerContext.rawAbiMode && (cleanLast in CoreIntrinsicLowering.STDLIB_CORE_FFI_SYMBOLS || cleanLast == "CString")) {
            return true
        }
        val effectiveBound = (boundRawAlias ?: lastSeg).removePrefix("r#").trim()
        val effectiveBoundModKt = rustModuleIdentToKotlin(effectiveBound.replace('-', '_'))
        val isUnaliasedLower = boundRawAlias == null && effectiveBound.firstOrNull()?.isLowerCase() == true
        if (isUnaliasedLower &&
            (
                effectiveBoundModKt in headerContext.crateNamespaces ||
                    effectiveBoundModKt in headerContext.externalCrateSymbolPackages ||
                    effectiveBound in headerContext.externalCrateSymbolPackages
            )
        ) {
            return false
        }
        if (effectiveBound in inspector.referencedUnqualifiedTypeIdents && !isCrateConstant(effectiveBound)) return true
        if (isUnaliasedLower &&
            (
                effectiveBoundModKt in headerContext.crateSubpackageRawLeafNames ||
                    effectiveBound in headerContext.crateSubpackageRawLeafNames.values
            )
        ) {
            return false
        }
        if (boundRawAlias != null && boundRawAlias.first().isUpperCase() && boundRawAlias.any(Char::isLowerCase)) {
            return true
        }
        val trimmedScreaming = effectiveBound.trim('_')
        if (trimmedScreaming.length >= 2 && KotlinNamingPolicy.Default.isScreamingSnakeCase(trimmedScreaming)) {
            if (effectiveBound in headerContext.crateSymbolSubpackages) return false
            val typeKt = rustTypeIdentToKotlin(effectiveBound)
            if (typeKt in headerContext.crateSymbolSubpackages) return true
            return false
        }
        val typeKt = rustTypeIdentToKotlin(effectiveBound)
        val fnKt = rustFunctionIdentToKotlin(effectiveBound)
        if (typeKt in headerContext.crateSymbolSubpackages && fnKt !in headerContext.crateSymbolSubpackages) return true
        if (isUnaliasedLower && headerContext.externalCrateSymbolPackages.values.any { symMap -> fnKt in symMap }) {
            return false
        }
        return headerContext.externalCrateSymbolPackages.values.any { symMap ->
            typeKt in symMap && (fnKt == typeKt || fnKt !in symMap)
        }
    }

    fun isKnownFunctionLeafIdent(rawSeg: String): Boolean {
        val cleaned = rawSeg.removePrefix("r#").trim()
        if (cleaned.isEmpty() || cleaned == "*") return false
        if (cleaned.first().isUpperCase()) {
            if (cleaned in inspector.declaredTopLevelFnRawNames) return true
            val fnKt = rustFunctionIdentToKotlin(cleaned)
            val typeKt = rustTypeIdentToKotlin(cleaned)
            val constKt = rustConstIdentToKotlin(cleaned)
            return fnKt != cleaned &&
                fnKt in headerContext.crateSymbolSubpackages &&
                typeKt !in headerContext.crateSymbolSubpackages &&
                constKt !in headerContext.crateSymbolSubpackages &&
                cleaned !in inspector.declaredTypeNames &&
                cleaned !in inspector.declaredConstNames
        }
        if (cleaned in inspector.declaredTopLevelFnRawNames) return true
        if (cleaned in inspector.declaredConstNames || cleaned in inspector.declaredTypeNames) return false
        val fnKt = rustFunctionIdentToKotlin(cleaned)
        if (fnKt in headerContext.crateSymbolSubpackages &&
            (fnKt != cleaned || cleaned !in headerContext.crateSubpackageRawLeafNames.values)
        ) {
            return true
        }
        return headerContext.externalCrateSymbolPackages.values.any { symMap -> fnKt in symMap }
    }

    fun isImportedScreamingConstLeaf(lastSeg: String, boundRawAlias: String?, isSelfImport: Boolean): Boolean {
        if (isSelfImport || lastSeg == "*") return false
        val cleaned = lastSeg.removePrefix("r#").trim()
        if (cleaned in FILE_OR_DIR_NAMES || isKnownFunctionLeafIdent(lastSeg)) return false
        val effectiveBound = (boundRawAlias ?: lastSeg).removePrefix("r#").trim()
        if (!isCrateConstant(effectiveBound) &&
            (effectiveBound in inspector.referencedUnqualifiedTypeIdents || effectiveBound in inspector.referencedPathPrefixTypeIdents)
        ) {
            return false
        }
        val trimmedUnderscores = cleaned.trim('_')
        return trimmedUnderscores.length >= 2 && KotlinNamingPolicy.Default.isScreamingSnakeCase(trimmedUnderscores)
    }

    fun registerInScope(item: Item.Use) {
        val leaves = mutableListOf<UseLeaf>()
        collectUseLeaves(item.tree, emptyList(), leaves)
        for (written in leaves) {
            val leaf = written.copy(segments = emitter.leavingTheFile(written.segments))
            if (leaf.segments.lastOrNull() == "*") {
                registerParentGlobModules(leaf, item.vis)
            } else {
                registerUseLeaf(leaf, item.vis)
            }
        }
    }

    private fun registerParentGlobModules(leaf: UseLeaf, visibility: Visibility) {
        val levels = leaf.segments.size - 1
        if (levels == 0 || leaf.segments.dropLast(1).any { it != "super" }) return
        val current = emitter.sourceModuleSegments(emitter.currentSubpackageString().split('.').filter(String::isNotEmpty))
        if (current.size < levels) return
        val parent = current.dropLast(levels).joinToString(".")
        for ((name, target) in headerContext.crateModuleUseAliases[parent].orEmpty()) {
            if (scopeBuilder.resolveModuleBinding(name) != null) continue
            registerUseLeaf(UseLeaf(target, name.takeIf { it != target.last() }, isSelfImport = false), visibility, onlyModules = true)
        }
    }

    private fun registerUseLeaf(leaf: UseLeaf, visibility: Visibility, onlyModules: Boolean = false) {
        val lastSeg = leaf.segments.lastOrNull() ?: return
        val boundRawName = leaf.alias ?: lastSeg
        val importedAsType = isImportedTypeLeaf(lastSeg, leaf.alias, leaf.isSelfImport)
        val importedAsConst = !importedAsType && isImportedScreamingConstLeaf(lastSeg, leaf.alias, leaf.isSelfImport)
        val rewrittenSegs = emitter.rewriteCrateRootAliasAndReexportSegments(emitter.normalizeNetcLibcSegments(leaf.segments))
        val stdlibModule = resolveStdlibModuleUse(leaf.segments)
        val importedPath =
            stdlibModule ?: emitter.resolveKotlinImportPath(leaf.segments, leaf.alias, leaf.isSelfImport)
                ?: fallbackScopedImportPath(rewrittenSegs)
        val isKnownSubpkgModule = stdlibModule != null || emitter.isResolvedCrateSubpackageModule(importedPath, lastSeg)
        val isStdlibUnloweredModule =
            !leaf.isSelfImport &&
                leaf.alias == null &&
                leaf.segments.firstOrNull()?.removePrefix("r#") in STDLIB_CRATE_ROOTS &&
                lastSeg.removePrefix("r#") in UNLOWERED_STD_MODULES
        val isModuleImport =
            !isStdlibUnloweredModule &&
                (
                    leaf.isSelfImport ||
                        isKnownSubpkgModule ||
                        (!importedAsType && !importedAsConst && boundRawName.first().isLowerCase() && boundRawName != "_")
                )
        if (onlyModules && !isModuleImport) return
        val kotlinName =
            when {
                isKnownSubpkgModule -> rustModuleIdentToKotlin(boundRawName)
                leaf.alias == null && importedPath == headerContext.ownedRustStringPath() -> importedPath.substringAfterLast('.')
                importedAsType -> rustTypeIdentToKotlin(boundRawName)
                isKnownFunctionLeafIdent(lastSeg) -> rustFunctionIdentToKotlin(boundRawName)
                importedAsConst -> rustConstIdentToKotlin(boundRawName)
                isModuleImport -> rustModuleIdentToKotlin(boundRawName)
                boundRawName.first().isUpperCase() -> rustTypeIdentToKotlin(boundRawName)
                else -> rustValueIdentToKotlin(boundRawName)
            }
        val normalizedPath = if (isKnownSubpkgModule) normalizeSubpkgModulePath(importedPath, lastSeg) else importedPath
        if (!isModuleImport && !isKnownSubpkgModule && leaf.alias != null) {
            recordSamePackageRenameIfNeeded(kotlinName, normalizedPath)
        }
        if (!isModuleImport &&
            !isKnownSubpkgModule &&
            leaf.alias == null &&
            kotlinName in KOTLIN_BUILTIN_QUALIFY_SIMPLE_TYPE_NAMES
        ) {
            val ownerSeg = normalizedPath.substringBeforeLast('.', missingDelimiterValue = "").substringAfterLast('.', missingDelimiterValue = "")
            if (ownerSeg.firstOrNull()?.isUpperCase() == true) {
                emitter.builtinShadowedEnumVariantOwners[kotlinName] = ownerSeg
            }
        }
        scopeBuilder.bindModuleImport(
            rawName = boundRawName,
            kotlinName = kotlinName,
            importedPath = normalizedPath,
            isModuleImport = isModuleImport,
            vis = visibility,
        )
    }

    private fun fallbackScopedImportPath(rewrittenSegs: List<String>): String {
        val head = rewrittenSegs.firstOrNull()?.removePrefix("r#")
        val tailStr = rewrittenSegs.drop(1).joinToString(".") { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
        val ns = emitter.currentNamespacePrefix()
        return when {
            head == "crate" && ns != null -> if (tailStr.isEmpty()) ns else "$ns.$tailStr"
            head == "super" && headerContext.packageName?.contains('.') == true -> {
                val parentPkg = headerContext.packageName!!.substringBeforeLast('.')
                if (tailStr.isEmpty()) parentPkg else "$parentPkg.$tailStr"
            }
            else -> rewrittenSegs.joinToString(".")
        }
    }

    private fun normalizeSubpkgModulePath(importedPath: String, lastSeg: String): String {
        val ns = emitter.currentNamespacePrefix()
        val afterNs = if (ns != null) importedPath.removePrefix("$ns.") else importedPath
        val cleanRaw = lastSeg.removePrefix("r#")
        val pascalLeaf = rustTypeIdentToKotlin(cleanRaw)
        val leafMod = rustModuleIdentToKotlin(cleanRaw.replace('-', '_'))
        return when {
            ns != null && headerContext.crateSubpackageRawLeafNames[afterNs] == cleanRaw -> "$ns.$afterNs"
            ns != null &&
                afterNs.endsWith(".$pascalLeaf") &&
                headerContext.crateSubpackageRawLeafNames[afterNs.removeSuffix(".$pascalLeaf")] == cleanRaw ->
                "$ns.${afterNs.removeSuffix(".$pascalLeaf")}"
            else -> {
                val pkgPrefix = importedPath.substringBeforeLast('.', missingDelimiterValue = "")
                if (pkgPrefix.isEmpty()) leafMod else "$pkgPrefix.$leafMod"
            }
        }
    }

    private fun recordSamePackageRenameIfNeeded(aliasKt: String, fullImport: String) {
        val importPkg = fullImport.substringBeforeLast('.', missingDelimiterValue = "")
        val finalSimple = fullImport.substringAfterLast('.')
        if (headerContext.packageName != null &&
            importPkg == headerContext.packageName &&
            finalSimple.isNotEmpty() &&
            finalSimple != "*" &&
            aliasKt != finalSimple
        ) {
            emitter.samePackageUseRenames[aliasKt] = finalSimple
        }
    }

    private fun isStdOrSelfStdCrate(root: String?): Boolean =
        root in STDLIB_CRATE_ROOTS ||
            (root == "crate" && headerContext.packageName?.startsWith("io.github.kotlinmania.rustlang.") == true)

    private fun expandStdOsUseLeaves(leaves: List<UseLeaf>): List<UseLeaf> =
        buildList {
            for (leaf in leaves) {
                val segs = leaf.segments
                val root = segs.firstOrNull()
                if (isStdOrSelfStdCrate(root) && segs.size == 4 && segs[1] == "io" && segs[2] == "prelude" && segs[3] == "*") {
                    val stdRoot = if (root == "crate") "crate" else "std"
                    for (sym in listOf("BufRead", "Read", "Seek", "Write")) {
                        add(UseLeaf(segments = listOf(stdRoot, "io", sym), alias = null, isSelfImport = false))
                    }
                    continue
                }
                if (isStdOrSelfStdCrate(root) && segs.size == 5 && segs[1] == "os" && segs[3] == "prelude" && segs[4] == "*") {
                    val stdRoot = if (root == "crate") "crate" else "std"
                    val osSyms =
                        when (segs[2]) {
                            "windows" -> "windows" to WINDOWS_OS_PRELUDE_SYMS
                            "unix", "wasi" -> "unix" to UNIX_OS_PRELUDE_SYMS
                            else -> null
                        }
                    if (osSyms != null) {
                        for (sym in osSyms.second) {
                            add(UseLeaf(segments = listOf(stdRoot, "os", osSyms.first, "ffi", sym), alias = null, isSelfImport = false))
                        }
                        continue
                    }
                }
                if (segs.lastOrNull() == "*" && emitter.isStdUnixIoUse(segs)) {
                    add(leaf.copy(segments = listOf("std", "os", "fd", "*")))
                }
                add(leaf)
            }
        }

    fun render(
        item: Item.Use,
        indent: String,
        bodyTokensForPubUseFilter: KotlinCodeTokenIndex?,
    ): String {
        val writtenLeaves = mutableListOf<UseLeaf>()
        collectUseLeaves(item.tree, emptyList(), writtenLeaves)
        val modules = inspector.inlineModulesAround(item) ?: emitter.currentModPathPrefix.size
        val rawLeaves = writtenLeaves.map { it.copy(segments = emitter.leavingTheFile(it.segments, modules)) }
        val inRustLangPkg = headerContext.packageName?.startsWith("io.github.kotlinmania.rustlang.") == true
        val lines = mutableListOf<String>()
        for (leaf in expandStdOsUseLeaves(rawLeaves)) {
            val dispatcher = emitter.cfgModuleEmission?.dispatcher
            if (dispatcher != null && item.vis is Visibility.Public &&
                (leaf in dispatcher.types || leaf in dispatcher.constants)
            ) {
                continue
            }
            val root = leaf.segments.firstOrNull()
            // Every `cfg_if!` is settled where it stands, so nothing is left that calls the macro.
            if (leaf.segments == listOf("cfg_if", "cfg_if")) continue
            val isStdOrSelf = isStdOrSelfStdCrate(root)
            val isMappedOrSelf =
                root in STDLIB_CRATE_ROOTS || (root == "crate" && inRustLangPkg)
            if (leaf.isSelfImport && isStdOrSelf) continue
            if (resolveStdlibModuleUse(leaf.segments) != null) continue
            if (isMappedOrSelf &&
                leaf.segments.size == 2 &&
                (
                    leaf.segments[1].removePrefix("r#") in STDLIB_UNIMPORTED_SUBMODULES ||
                        (
                            leaf.segments[1].firstOrNull()?.isLowerCase() == true &&
                                !isKnownFunctionLeafIdent(leaf.segments[1]) &&
                                emitter.resolveBestSubpackageForSymbol(rustTypeIdentToKotlin(leaf.segments[1])) == null
                        )
                )
            ) {
                continue
            }
            if (isStdOrSelf &&
                leaf.segments.getOrNull(1)?.removePrefix("r#") in FLOAT_OR_CONSTS_SEGS &&
                leaf.segments.getOrNull(1)?.removePrefix("r#") !in setOf("f32", "f64")
            ) {
                continue
            }
            if (root == "crate" && leaf.segments.getOrNull(1) == "drops" && leaf.segments.lastOrNull() in DROP_MARKER_LEAVES) {
                continue
            }
            val fullImport = emitter.resolveKotlinImportPath(leaf.segments, leaf.alias, leaf.isSelfImport) ?: continue
            if (emitter.isProjectedTypeAliasImport(fullImport)) continue
            if (CONST_PANIC_OR_ERROR_SUFFIXES.any(fullImport::endsWith)) continue
            val lastSeg = leaf.segments.last()
            if (emitter.isResolvedCrateSubpackageModule(fullImport, lastSeg)) continue
            val finalSimpleName = fullImport.substringAfterLast('.')
            if (fullImport in headerContext.crateNamespaces.values ||
                (headerContext.crateNamespaces.values.any { fullImport.startsWith("$it.") } && finalSimpleName.firstOrNull()?.isLowerCase() == true && !isKnownFunctionLeafIdent(lastSeg) && !leaf.isSelfImport)
            ) {
                continue
            }
            val coreMappedFmtOrHashLeaf =
                !headerContext.rawAbiMode &&
                    finalSimpleName in CORE_MAPPED_FORMER_ERASED_STDLIB_IMPORTS
            val isCrateDeclaredIterTrait =
                finalSimpleName == "Iterator" && emitter.hasCrateDeclaredTrait("Iterator")
            val isUnportedSliceIndex =
                finalSimpleName == "SliceIndex" &&
                    root in STDLIB_CRATE_ROOTS &&
                    finalSimpleName !in headerContext.crateSymbolSubpackages &&
                    headerContext.externalCrateSymbolPackages["core"]?.containsKey(finalSimpleName) != true
            if (isUnportedSliceIndex) continue
            if (leaf.alias == null && root in STDLIB_CRATE_ROOTS &&
                !isCrateDeclaredIterTrait &&
                (
                    finalSimpleName in KOTLIN_STDLIB_SHADOWED_IMPORTS ||
                        (finalSimpleName in STDLIB_ERASED_OR_BUILTIN_IMPORTS && !coreMappedFmtOrHashLeaf)
                )
            ) {
                continue
            }
            val importPkg = fullImport.substringBeforeLast('.', missingDelimiterValue = "")
            if (headerContext.packageName != null && importPkg == headerContext.packageName) {
                val rawAlias = leaf.alias
                if (rawAlias != null && (isImportedTypeLeaf(lastSeg, rawAlias, leaf.isSelfImport) || rawAlias.first().isUpperCase())) {
                    recordSamePackageRenameIfNeeded(rustTypeIdentToKotlin(rawAlias), fullImport)
                }
                if (rawAlias == null && finalSimpleName != "*" && finalSimpleName !in emitter.importedSimpleNameToPkg) {
                    emitter.importedSimpleNameToPkg[finalSimpleName] = importPkg
                }
                continue
            }
            val aliasIdent =
                leaf.alias?.let { rawAlias ->
                    when {
                        isImportedTypeLeaf(lastSeg, rawAlias, leaf.isSelfImport) -> rustTypeIdentToKotlin(rawAlias)
                        isImportedScreamingConstLeaf(lastSeg, rawAlias, leaf.isSelfImport) -> rustConstIdentToKotlin(rawAlias)
                        isKnownFunctionLeafIdent(lastSeg) -> rustFunctionIdentToKotlin(rawAlias)
                        rawAlias.first().isUpperCase() -> rustTypeIdentToKotlin(rawAlias)
                        leaf.isSelfImport || lastSeg.first().isLowerCase() -> rustModuleIdentToKotlin(rawAlias)
                        else -> rustValueIdentToKotlin(rawAlias)
                    }
                }
            val localBoundIdent = aliasIdent ?: finalSimpleName
            val importPkgLastSeg = importPkg.substringAfterLast('.', missingDelimiterValue = "")
            if (leaf.alias == null &&
                localBoundIdent in KOTLIN_BUILTIN_QUALIFY_SIMPLE_TYPE_NAMES &&
                importPkgLastSeg.firstOrNull()?.isUpperCase() == true
            ) {
                emitter.builtinShadowedEnumVariantOwners[localBoundIdent] = importPkgLastSeg
                continue
            }
            val coreMappedBoundLeaf =
                !headerContext.rawAbiMode &&
                    localBoundIdent in CORE_MAPPED_FORMER_ERASED_STDLIB_IMPORTS
            if (localBoundIdent in STDLIB_ERASED_OR_BUILTIN_IMPORTS && !coreMappedBoundLeaf && root in STDLIB_CRATE_ROOTS) continue
            if (leaf.alias == null && isLocallyDeclaredSymbol(localBoundIdent)) continue
            val isPubGlob = item.vis is Visibility.Public && localBoundIdent == "*"
            if (isPubGlob && !shouldKeepPubWildcard(root, importPkg, bodyTokensForPubUseFilter)) {
                continue
            }
            val isUsedInBody =
                when {
                    bodyTokensForPubUseFilter == null -> true
                    localBoundIdent.firstOrNull()?.isUpperCase() == true ->
                        bodyTokensForPubUseFilter.hasUnqualifiedIdent(localBoundIdent)
                    else -> bodyTokensForPubUseFilter.hasIdent(localBoundIdent)
                }
            if (shouldFilterUnusedLeaf(item, root, localBoundIdent) &&
                bodyTokensForPubUseFilter != null &&
                localBoundIdent != "*" &&
                !isUsedInBody
            ) {
                continue
            }
            if (localBoundIdent != "*" && importPkg.isNotEmpty()) {
                val existingPkg = emitter.importedSimpleNameToPkg[localBoundIdent]
                if (existingPkg != null && existingPkg != importPkg) {
                    continue
                }
                if (existingPkg == null) {
                    emitter.importedSimpleNameToPkg[localBoundIdent] = importPkg
                }
            }
            val aliasSuffix = if (aliasIdent != null && aliasIdent != finalSimpleName) " as $aliasIdent" else ""
            lines += "${indent}import $fullImport$aliasSuffix"
        }
        return lines.distinct().joinToString("\n")
    }

    private fun isLocallyDeclaredSymbol(localBoundIdent: String): Boolean =
        localBoundIdent in inspector.declaredTypeNames ||
            localBoundIdent in inspector.declaredConstNames.values ||
            localBoundIdent in inspector.declaredConstNames.keys ||
            emitter.isDeclaredTopLevelFnKotlinName(localBoundIdent)

    private fun shouldKeepPubWildcard(
        root: String?,
        importPkg: String,
        bodyTokensForPubUseFilter: KotlinCodeTokenIndex?,
    ): Boolean {
        if (root == null || bodyTokensForPubUseFilter == null || bodyTokensForPubUseFilter.identifiers.isEmpty()) {
            return false
        }
        val symbolsInPkg =
            headerContext.externalCrateSymbolPackages.values.flatMap { symMap ->
                symMap.entries.mapNotNull { (sym, pkgs) -> if (importPkg in pkgs) sym else null }
            }
        return symbolsInPkg.isEmpty() || symbolsInPkg.any(bodyTokensForPubUseFilter::hasIdent)
    }

    private fun shouldFilterUnusedLeaf(
        item: Item.Use,
        root: String?,
        localBoundIdent: String,
    ): Boolean {
        val isOwnScopeUse =
            TranslationSession.sharedModuleFile == null ||
                (headerContext.testClassName != null && item !in emitter.file.items)
        val isPrivateExternalCrateImport =
            item.vis !is Visibility.Public &&
                !headerContext.isModuleRootSource &&
                isOwnScopeUse &&
                root != null &&
                root !in STDLIB_CRATE_ROOTS &&
                root != "crate" &&
                root != "self" &&
                root != "super" &&
                root !in headerContext.selfCrateAliases
        return item.vis is Visibility.Public ||
            headerContext.isModuleRootSource ||
            ((TranslationSession.sharedModuleFile != null || headerContext.isBatchCrateOutput) && !isPrivateExternalCrateImport) ||
            localBoundIdent in emitter.witnessedSuppressedTraitNames ||
            localBoundIdent in CORE_MAPPED_FORMER_ERASED_STDLIB_IMPORTS
    }

    companion object {
        private val FILE_OR_DIR_NAMES = wordSet("FILE DIR")
        private val UNLOWERED_STD_MODULES: Set<String> get() = activeRules().words("unloweredStdModules")
        private val WINDOWS_OS_PRELUDE_SYMS: List<String> get() = activeRules().stringList("windowsOsPreludeSyms")
        private val UNIX_OS_PRELUDE_SYMS: List<String> get() = activeRules().stringList("unixOsPreludeSyms")
        private val FLOAT_OR_CONSTS_SEGS: Set<String> get() = activeRules().words("floatOrConstsSegs")
        private val DROP_MARKER_LEAVES: Set<String> get() = activeRules().words("dropMarkerLeaves")
        private val CONST_PANIC_OR_ERROR_SUFFIXES: List<String>
            get() = activeRules().stringList("constPanicOrErrorSuffixes")
    }
}
