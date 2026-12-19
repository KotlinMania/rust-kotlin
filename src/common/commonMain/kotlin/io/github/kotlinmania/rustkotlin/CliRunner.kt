package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.io.files.Path as KmPath

internal const val CLI_VERSION_TEXT: String =
    "rust-kotlin 0.1.0 (proc-macro2-kotlin 0.1.8, syn-kotlin 0.5.1)"

internal val CLI_USAGE_TEXT: String =
    """
    rust-kotlin: deterministic Rust-to-Kotlin translator
    Usage:
      rust-kotlin inspect [-r] [-q] <input.rs | dir...>
      rust-kotlin [translate] [options] <input.rs> <output.kt>
      rust-kotlin [translate] [options] -o <file.kt | dir> <input.rs | dir...>
      rust-kotlin [translate] [options] --stdout <input.rs | dir...>
      rust-kotlin --help | --version

    Options:
      -r, --recursive          Recursively translate or inspect Rust (.rs) directories
      -o, --output <path>      Target .kt file, output directory, or KMP project root
          --stdout             Print translated Kotlin source to stdout without writing files
          --dry-run            Preview planned file actions without writing to disk
      -f, --force              Overwrite existing generated files (skips // rust-kotlin: manual)
      -p, --package <pkg>      Explicit Kotlin package or crate root namespace
          --cfg <spec>         Set a cfg predicate, e.g. target_os=macos, feature=std, or !no_global_oom_handling (repeatable)
          --scalar-char        Emit Rust char as the runtime's 32-bit RustChar type
          --rules-dir <dir>    Load runtime .yml rule files from <dir>
      -q, --quiet              Suppress progress summary lines
      -v, --version            Show version information
      -h, --help               Show this help message
    """.trimIndent()

private enum class CliActionKind {
    HELP,
    VERSION,
    INSPECT,
    TRANSLATE,
}

private data class ParsedCliOptions(
    val action: CliActionKind,
    val inputs: List<String> = emptyList(),
    val classicOutputPath: String? = null,
    val outputTarget: String? = null,
    val recursive: Boolean = false,
    val toStdout: Boolean = false,
    val dryRun: Boolean = false,
    val forceOverwrite: Boolean = false,
    val scalarChar: Boolean = false,
    val rulesDirOverride: String? = null,
    val packageOverride: String? = null,
    val cfgTargetProfile: CfgTargetProfile = CfgTargetProfile(),
    val hasExplicitCfgSelection: Boolean = false,
    val hasExplicitTargetSelection: Boolean = false,
    val quiet: Boolean = false,
)

private data class DiscoveredRustInput(
    val inputPath: String,
    val relativeDir: String,
    val discoveryRoot: String?,
    val logicalModulePath: String? = null,
) {
    val moduleFileName: String
        get() = (logicalModulePath ?: inputPath.replace('\\', '/')).substringAfterLast('/')

    fun isCargoBenchmark(): Boolean =
        discoveryRoot?.replace('\\', '/')?.substringAfterLast('/') == "benches" ||
            inferCrateSourceRootForInput(inputPath)?.substringAfterLast('/') == "benches"

    fun relativePathFromDiscoveryRoot(): String {
        val normEnt = inputPath.replace('\\', '/')
        if (discoveryRoot != null && normEnt.startsWith("$discoveryRoot/")) {
            return normEnt.removePrefix("$discoveryRoot/")
        }
        val fileName = normEnt.substringAfterLast('/')
        return if (discoveryRoot == null && relativeDir.isNotEmpty()) "$relativeDir/$fileName" else fileName
    }
}

internal fun readExistingFileOrNull(path: String): String? {
    val kmPath = KmPath(path)
    if (SystemFileSystem.metadataOrNull(kmPath)?.isRegularFile != true) {
        return null
    }
    return readInput(path)
}

private fun includeModuleDeclarationSources(
    sourcesByRelPath: MutableMap<String, String>,
    readRelativeOrNull: (String) -> String?,
) {
    val ancestors = linkedSetOf<String>()
    for (relPath in sourcesByRelPath.keys) {
        var directory = relPath.substringBeforeLast('/', missingDelimiterValue = "")
        while (directory.isNotEmpty() && ancestors.add(directory)) {
            directory = directory.substringBeforeLast('/', missingDelimiterValue = "")
        }
    }
    for (directory in ancestors) {
        val candidates = listOf("$directory.rs", "$directory/mod.rs")
        if (candidates.none { it in sourcesByRelPath }) {
            for (path in candidates) {
                val source = readRelativeOrNull(path) ?: continue
                sourcesByRelPath[path] = source
                break
            }
        }
    }
    if ("lib.rs" !in sourcesByRelPath && "main.rs" !in sourcesByRelPath) {
        for (path in listOf("lib.rs", "main.rs")) {
            val source = readRelativeOrNull(path) ?: continue
            sourcesByRelPath[path] = source
            break
        }
    }
}

private fun CrateRawAbiMetadata.withVisibleCrossFileTraitImpls(
    plan: CrateCfgPartitionPlan,
    cfgProfile: CfgTargetProfile,
): CrateRawAbiMetadata {
    val commonBySubpackage = mutableMapOf<String, Boolean>()
    val selectedBySubpackage = mutableMapOf<String, Boolean>()
    fun relPathForSubpackage(subpackage: String): String {
        var prefix = ""
        val rustSegments =
            subpackage.split('.').filter(String::isNotEmpty).map { segment ->
                prefix = if (prefix.isEmpty()) segment else "$prefix.$segment"
                subpackageRawLeafNames[prefix] ?: segment
            }
        return if (rustSegments.isEmpty()) "lib.rs" else rustSegments.joinToString("/", postfix = ".rs")
    }
    fun hasCommonRoute(subpackage: String): Boolean =
        commonBySubpackage.getOrPut(subpackage) {
            CfgSourcePartition.Core in plan.partitionsForRelPath(relPathForSubpackage(subpackage))
        }
    fun isSelectedByProfile(subpackage: String): Boolean =
        selectedBySubpackage.getOrPut(subpackage) {
            plan.partitionsForRelPath(relPathForSubpackage(subpackage)).any { it.isSelectedBy(cfgProfile) }
        }
    val visible =
        crossFileTraitImpls
            .mapValues { (_, specs) ->
                specs.filter { spec ->
                    isSelectedByProfile(spec.implSubpkg) &&
                        isSelectedByProfile(spec.traitSubpkg) &&
                        (!hasCommonRoute(spec.ownerSubpkg) || (hasCommonRoute(spec.implSubpkg) && hasCommonRoute(spec.traitSubpkg)))
                }
            }.filterValues { it.isNotEmpty() }
    val visibleSpecs = visible.values.flatten().toSet()
    val standaloneExtensions = bridgedReceiverExtensions.filterKeys { it !in visibleSpecs && isSelectedByProfile(it.implSubpkg) }

    val extensionSubpackages =
        companionExtensionSubpackages
            .mapValues { (_, subpkgs) -> subpkgs.filter(::isSelectedByProfile) }
            .filterValues { it.isNotEmpty() }
            .toMutableMap()
    for ((spec, methods) in standaloneExtensions) {
        for (method in methods) {
            extensionSubpackages[method] = (extensionSubpackages[method].orEmpty() + spec.implSubpkg).distinct()
        }
    }
    return copy(crossFileTraitImpls = visible, companionExtensionSubpackages = extensionSubpackages)
}

/** What [translate] makes of a file, the one at [path] where it is one of the crate's, with what the translator knows of this crate. */
private fun <T> CrateRawAbiMetadata.inSession(path: String? = null, translate: () -> T): T {
    val previous = Triple(TranslationSession.foreignTraits, TranslationSession.returnDispatchedTraits, TranslationSession.crateInference)
    val previousPath = TranslationSession.translatedPath
    TranslationSession.translatedPath = path
    TranslationSession.foreignTraits = foreignTraits
    TranslationSession.returnDispatchedTraits = returnDispatchedTraits
    TranslationSession.crateInference = crateInference
    return try {
        translate()
    } finally {
        TranslationSession.foreignTraits = previous.first
        TranslationSession.returnDispatchedTraits = previous.second
        TranslationSession.crateInference = previous.third
        TranslationSession.translatedPath = previousPath
    }
}

/** These with the extensions that the crate's features add to what [common] compiles. */
private fun CrateRawAbiMetadata.withMembersAddedTo(common: CfgTargetProfile): CrateRawAbiMetadata {
    val added = crateInference.membersAddedTo(common).mapValues { (_, modules) -> modules.map { crateInference.packageOf(it) } }
    if (added.isEmpty()) return this
    val extensions = companionExtensionSubpackages.toMutableMap()
    for ((member, packages) in added) extensions[member] = (extensions[member].orEmpty() + packages).distinct()
    return copy(companionExtensionSubpackages = extensions)
}

/** Every `.kt` file under [dir], at any depth; empty when [dir] is not a directory. */
internal fun listKotlinFilesUnder(dir: String): List<String> {
    val root = KmPath(dir)
    if (SystemFileSystem.metadataOrNull(root)?.isDirectory != true) return emptyList()
    val files = mutableListOf<String>()
    val pending = ArrayDeque(listOf(root))
    while (pending.isNotEmpty()) {
        for (entry in SystemFileSystem.list(pending.removeFirst()).sortedBy { it.toString() }) {
            when {
                SystemFileSystem.metadataOrNull(entry)?.isDirectory == true -> pending.addLast(entry)
                entry.name.endsWith(".kt") -> files += entry.toString().replace('\\', '/')
            }
        }
    }
    return files
}

/** IO is injected for focused invariant tests; renderers receive source text, never a writer. */
internal fun runSingleFileCommand(
    args: Array<String>,
    read: (String) -> String = ::readInput,
    readExistingOrNull: (String) -> String? = ::readExistingFileOrNull,
    write: (String, String) -> Unit = ::writeNew,
    writeForce: (String, String) -> Unit = ::writeOverwrite,
    exists: (String) -> Boolean = { probeTargetKotlinFile(it).exists },
    isDirectory: (String) -> Boolean = { SystemFileSystem.metadataOrNull(KmPath(it))?.isDirectory == true },
    listKtFilesInDir: (String) -> List<String> = { dir ->
        val kmDir = KmPath(dir)
        val normalizedDir = dir.replace('\\', '/').trimEnd('/')
        if (SystemFileSystem.metadataOrNull(kmDir)?.isDirectory != true) {
            emptyList()
        } else {
            SystemFileSystem.list(kmDir).mapNotNull { entry ->
                val name = entry.toString().replace('\\', '/').substringAfterLast('/')
                if (!name.endsWith(".kt")) null else "$normalizedDir/$name"
            }
        }
    },
    deleteKt: (String) -> Unit = { path -> SystemFileSystem.delete(KmPath(path), false) },
    listKotlinFilesRecursively: (String) -> List<String> = ::listKotlinFilesUnder,
    collectRustFiles: ((List<String>) -> List<String>)? = null,
    report: (String) -> Unit = ::println,
    resolveRustKotlinProperties: (String?) -> RustKotlinProperties? = ::findNearestRustKotlinProperties,
    resolvePackageProperties: (String?) -> FolderPackageProperties? = ::findNearestPackageProperties,
    resolveCrateMacroSources: (String?) -> List<String> = ::discoverCrateMacroSourcesFromDisk,
    resolveCrateFlatFileModules: (String?, String?) -> Set<String> = ::discoverCrateFlatFileModulesFromDisk,
    resolveCrateExportSources: (String?) -> List<String> = ::discoverCrateExportSourcesFromDisk,
    resolveCrateRawAbiMetadata: (String?, String?, Boolean, Boolean) -> CrateRawAbiMetadata = { inp, root, raw, split ->
        discoverCrateRawAbiMetadataFromDisk(inp, root, raw, split, TranslationSession.finalStructs)
    },
) {
    val parsed = parseCliOptions(args)
    when (parsed.action) {
        CliActionKind.HELP -> {
            report(CLI_USAGE_TEXT)
            return
        }
        CliActionKind.VERSION -> {
            report(CLI_VERSION_TEXT)
            return
        }
        CliActionKind.INSPECT,
        CliActionKind.TRANSLATE,
        -> {}
    }

    val effectiveCollectRustFiles: (List<String>) -> List<String> =
        collectRustFiles ?: ::collectAllRustFilePathsIncludingModuleRoots

    val prevSplitModRoots = TranslationSession.splitModuleRoots
    val prevRulesDir = TranslationSession.rulesDirOverride
    val prevRuleRegOverride = TranslationSession.activeRuleRegistryOverride
    val prevCfgProfile = TranslationSession.cfgTargetProfile
    val prevCrateNativeSymbols = TranslationSession.crateNativeSymbols
    val prevIsNamedByCrateC = TranslationSession.isNamedByCrateC
    val prevCrateNativeNameConditions = TranslationSession.crateNativeNameConditions
    val prevCrateNativeAddonSources = TranslationSession.crateNativeAddonSources
    val prevCrateNativeAddonIncludeDir = TranslationSession.crateNativeAddonIncludeDir
    val prevCrateNativeAddonObjects = TranslationSession.crateNativeAddonObjects
    TranslationSession.splitModuleRoots = true
    TranslationSession.rulesDirOverride = parsed.rulesDirOverride
    TranslationSession.activeRuleRegistryOverride =
        parsed.rulesDirOverride?.let(RuntimeRuleRegistry::loadFromDirectory)
    TranslationSession.cfgTargetProfile = parsed.cfgTargetProfile
    try {
        if (parsed.action == CliActionKind.INSPECT) {
            executeInspect(
                parsed = parsed,
                read = read,
                isDirectory = isDirectory,
                collectRustFiles = effectiveCollectRustFiles,
                report = report,
            )
        } else {
            executeTranslate(
                parsed = parsed,
                read = read,
                readExistingOrNull = readExistingOrNull,
                write = write,
                writeForce = writeForce,
                exists = exists,
                isDirectory = isDirectory,
                listKtFilesInDir = listKtFilesInDir,
                listKotlinFilesRecursively = listKotlinFilesRecursively,
                deleteKt = deleteKt,
                collectRustFiles = effectiveCollectRustFiles,
                report = report,
                resolveRustKotlinProperties = resolveRustKotlinProperties,
                resolvePackageProperties = resolvePackageProperties,
                resolveCrateMacroSources = resolveCrateMacroSources,
                resolveCrateFlatFileModules = resolveCrateFlatFileModules,
                resolveCrateExportSources = resolveCrateExportSources,
                resolveCrateRawAbiMetadata = resolveCrateRawAbiMetadata,
            )
        }
    } finally {
        TranslationSession.splitModuleRoots = prevSplitModRoots
        TranslationSession.rulesDirOverride = prevRulesDir
        TranslationSession.activeRuleRegistryOverride = prevRuleRegOverride
        TranslationSession.cfgTargetProfile = prevCfgProfile
        TranslationSession.crateNativeSymbols = prevCrateNativeSymbols
        TranslationSession.isNamedByCrateC = prevIsNamedByCrateC
        TranslationSession.crateNativeNameConditions = prevCrateNativeNameConditions
        TranslationSession.crateNativeAddonSources = prevCrateNativeAddonSources
        TranslationSession.crateNativeAddonIncludeDir = prevCrateNativeAddonIncludeDir
        TranslationSession.crateNativeAddonObjects = prevCrateNativeAddonObjects
    }
}

private fun parseCliOptions(args: Array<String>): ParsedCliOptions = CliOptionBuilder(args).parse()

private class CliOptionBuilder(
    private val args: Array<String>,
) {
    private var showHelp = false
    private var showVersion = false
    private var recursive = false
    private var outputTarget: String? = null
    private var toStdout = false
    private var dryRun = false
    private var forceOverwrite = false
    private var scalarChar = false
    private var rulesDirOverride: String? = null
    private var packageOverride: String? = null
    private var targetPointerWidth = 64
    private var targetEndian = "little"
    private var targetArch: String? = null
    private var targetOs: String? = null
    private var targetEnv: String? = null
    private var targetVendor: String? = null
    private val targetFamilies = linkedSetOf<String>()
    private val enabledFeatures = linkedSetOf<String>()
    private val enabledCfgFlags = linkedSetOf<String>()
    private val disabledCfgFlags = linkedSetOf<String>()
    private var cfgClosedWorld = false
    private var explicitTargetSelection = false
    private var quiet = false
    private val positionals = mutableListOf<String>()

    private fun flagOnly(optName: String, inlineVal: String?): Boolean {
        require(inlineVal == null) { "$optName does not take a value" }
        return true
    }

    private fun applyCfgSetting(
        key: String,
        rawVal: String,
    ): Boolean {
        when (key) {
            "target_pointer_width" -> {
                val width = rawVal.trim().toIntOrNull()
                require(width == 16 || width == 32 || width == 64) {
                    "invalid --cfg target_pointer_width='$rawVal'; expected 16, 32, or 64"
                }
                targetPointerWidth = width
                explicitTargetSelection = true
            }
            "target_endian" -> {
                val endian = rawVal.trim().lowercase()
                require(endian == "little" || endian == "big") {
                    "invalid --cfg target_endian='$endian'; expected little or big"
                }
                targetEndian = endian
                explicitTargetSelection = true
            }
            "target_arch" -> {
                targetArch = rawVal.trim().takeIf { it.isNotEmpty() }
                explicitTargetSelection = true
            }
            "target_os" -> {
                targetOs = rawVal.trim().takeIf { it.isNotEmpty() }
                explicitTargetSelection = true
            }
            "target_env" -> {
                targetEnv = rawVal.trim().takeIf { it.isNotEmpty() }
                explicitTargetSelection = true
            }
            "target_vendor" -> {
                targetVendor = rawVal.trim().takeIf { it.isNotEmpty() }
                explicitTargetSelection = true
            }
            "target_family" -> {
                val fam = rawVal.trim()
                if (fam.isNotEmpty()) targetFamilies += fam
                explicitTargetSelection = true
            }
            "feature" -> {
                val feat = rawVal.trim()
                if (feat.isNotEmpty()) enabledFeatures += feat
            }
            "closed_world" -> {
                cfgClosedWorld = rawVal.trim().equals("true", ignoreCase = true)
            }
            else -> return false
        }
        return true
    }

    private fun buildTranslateOptions(
        inputs: List<String>,
        builtCfgProfile: CfgTargetProfile,
        classicOutputPath: String? = null,
        effectiveOutputTarget: String? = null,
    ): ParsedCliOptions =
        ParsedCliOptions(
            action = CliActionKind.TRANSLATE,
            inputs = inputs,
            classicOutputPath = classicOutputPath,
            outputTarget = effectiveOutputTarget,
            recursive = if (classicOutputPath != null) false else recursive,
            toStdout = if (classicOutputPath != null) false else toStdout,
            dryRun = if (classicOutputPath != null) false else dryRun,
            forceOverwrite = forceOverwrite,
            scalarChar = scalarChar,
            rulesDirOverride = rulesDirOverride,
            packageOverride = packageOverride,
            cfgTargetProfile = builtCfgProfile,
            hasExplicitCfgSelection = explicitTargetSelection || enabledFeatures.isNotEmpty() || cfgClosedWorld,
            hasExplicitTargetSelection =
                explicitTargetSelection ||
                    cfgClosedWorld ||
                    enabledCfgFlags.any { it in setOf("unix", "windows", "wasm") },
            quiet = quiet,
        )

    fun parse(): ParsedCliOptions {
        require(args.isNotEmpty()) {
            "usage: rust-kotlin inspect input.rs | [translate] [options] input.rs [output.kt]; try --help"
        }

        var idx = 0
        var onlyPositionals = false
        while (idx < args.size) {
            val raw = args[idx]
            if (onlyPositionals || !raw.startsWith("-") || raw == "-") {
                positionals += raw
                idx++
                continue
            }
            if (raw == "--") {
                onlyPositionals = true
                idx++
                continue
            }

            fun nextValue(flagName: String): String {
                idx++
                require(idx < args.size) { "option $flagName requires a value" }
                return args[idx]
            }

            val eqIdx = raw.indexOf('=')
            val optName = if (eqIdx > 0 && raw.startsWith("--")) raw.substring(0, eqIdx) else raw
            val inlineVal = if (eqIdx > 0 && raw.startsWith("--")) raw.substring(eqIdx + 1) else null

            fun optValue(): String = inlineVal ?: nextValue(optName)

            when (optName) {
                "-h", "--help" -> showHelp = true
                "-v", "--version" -> showVersion = true
                "-r", "--recursive" -> recursive = flagOnly(optName, inlineVal)
                "-o", "--output" -> outputTarget = optValue()
                "--stdout" -> toStdout = flagOnly(optName, inlineVal)
                "--dry-run" -> dryRun = flagOnly(optName, inlineVal)
                "-f", "--force" -> forceOverwrite = flagOnly(optName, inlineVal)
                "--scalar-char" -> scalarChar = flagOnly(optName, inlineVal)
                "--rules-dir" -> {
                    val dir = optValue().trim()
                    require(dir.isNotEmpty()) { "--rules-dir requires a non-empty directory" }
                    rulesDirOverride = dir
                }
                "-p", "--package" -> packageOverride = optValue()
                "--cfg" -> {
                    val spec = optValue().trim()
                    require(spec.isNotEmpty()) { "--cfg requires a non-empty predicate" }
                    val kvSep = spec.indexOf('=')
                    if (spec.startsWith('!')) {
                        val flag = normalizeCliCfgKey(spec.substring(1))
                        require(flag.isNotEmpty() && kvSep < 0) { "--cfg ! requires a bare predicate" }
                        enabledCfgFlags -= flag
                        disabledCfgFlags += flag
                    } else if (kvSep > 0) {
                        val cfgKey = normalizeCliCfgKey(spec.substring(0, kvSep))
                        require(cfgKey.isNotEmpty()) { "--cfg requires a non-empty key before '='" }
                        val cfgVal = unquoteCliCfgValue(spec.substring(kvSep + 1))
                        if (!applyCfgSetting(cfgKey, cfgVal)) {
                            enabledCfgFlags += "$cfgKey=$cfgVal"
                        }
                    } else {
                        val normFlag = normalizeCliCfgKey(spec)
                        if (normFlag == "closed_world") {
                            cfgClosedWorld = true
                        } else if (normFlag.isNotEmpty()) {
                            disabledCfgFlags -= normFlag
                            enabledCfgFlags += normFlag
                        }
                    }
                }
                "-q", "--quiet" -> quiet = flagOnly(optName, inlineVal)
                else -> throw IllegalArgumentException("unknown option: $raw")
            }
            idx++
        }

        if (showHelp) return ParsedCliOptions(action = CliActionKind.HELP)
        if (showVersion) return ParsedCliOptions(action = CliActionKind.VERSION)

        val outputModesCount = listOf(outputTarget != null, toStdout).count { it }
        require(outputModesCount <= 1) { "--output and --stdout are mutually exclusive" }
        require(positionals.isNotEmpty()) {
            "usage: rust-kotlin inspect input.rs | [translate] [options] input.rs [output.kt]; try --help"
        }

        val builtCfgProfile =
            CfgTargetProfile(
                pointerWidth = targetPointerWidth,
                targetEndian = targetEndian,
                targetArch = targetArch,
                targetOs = targetOs,
                targetEnv = targetEnv,
                targetVendor = targetVendor,
                targetFamilies =
                    when {
                        targetFamilies.isNotEmpty() -> targetFamilies
                        cfgClosedWorld -> emptySet()
                        else -> null
                    },
                enabledFeatures =
                    when {
                        enabledFeatures.isNotEmpty() -> enabledFeatures
                        cfgClosedWorld -> emptySet()
                        else -> null
                    },
                enabledCfgFlags = enabledCfgFlags,
                disabledCfgFlags = disabledCfgFlags,
                unknownPolicy = if (cfgClosedWorld) UnknownCfgPolicy.CLOSED_WORLD_FALSE else UnknownCfgPolicy.OPEN_WORLD_NULL,
                useRelativeDirPlatformHints = recursive && !explicitTargetSelection && !cfgClosedWorld,
            )

        val first = positionals[0]
        if (first == "inspect") {
            val inputs = positionals.drop(1)
            require(inputs.isNotEmpty()) { "inspect requires an input .rs file (or directory with -r)" }
            require(outputModesCount == 0 && !dryRun && !forceOverwrite) {
                "inspect does not accept output write options"
            }
            if (!recursive) {
                require(inputs.size == 1 && inputs[0].endsWith(".rs", ignoreCase = true)) {
                    "inspect requires a single .rs file (pass -r for directories)"
                }
            }
            return ParsedCliOptions(
                action = CliActionKind.INSPECT,
                inputs = inputs,
                recursive = recursive,
                rulesDirOverride = rulesDirOverride,
                cfgTargetProfile = builtCfgProfile,
                quiet = quiet,
            )
        }

        val translatePositionals =
            if (first == "translate") {
                positionals.drop(1)
            } else {
                require(outputModesCount > 0 || dryRun || positionals.size == 2) {
                    "unknown command '$first'; expected 'inspect' or 'translate' (or pass -o / --stdout / --dry-run)"
                }
                positionals
            }

        if (outputModesCount == 0 && !dryRun) {
            require(!recursive && translatePositionals.size == 2) {
                "usage: rust-kotlin inspect input.rs | [translate] input.rs output.kt; one input, one output (or pass -o / --stdout / --dry-run)"
            }
            val inputPath = translatePositionals[0]
            val outputPath = translatePositionals[1]
            validateSingleLeafRustInputPath(inputPath)
            validateExplicitKotlinOutputPath(inputPath, outputPath)
            return buildTranslateOptions(listOf(inputPath), builtCfgProfile, classicOutputPath = outputPath)
        }

        require(translatePositionals.isNotEmpty()) {
            "translate requires at least one input .rs file (or directory with -r)"
        }
        val curOutTarget = outputTarget
        val isExplicitKtTarget = curOutTarget != null && curOutTarget.endsWith(".kt", ignoreCase = true)
        if (!recursive) {
            for (inp in translatePositionals) {
                if (isExplicitKtTarget) {
                    validateSingleLeafRustInputPath(inp)
                } else {
                    require(inp.endsWith(".rs", ignoreCase = true)) {
                        "input must be a Rust .rs file: $inp (pass -r for directories)"
                    }
                }
            }
        }
        if (isExplicitKtTarget) {
            require(!recursive && translatePositionals.size == 1) {
                "-o <file.kt> requires a single .rs input file; pass an output directory for batch/recursive translation"
            }
            validateExplicitKotlinOutputPath(translatePositionals[0], curOutTarget)
        }

        return buildTranslateOptions(translatePositionals, builtCfgProfile, effectiveOutputTarget = curOutTarget)
    }
}

private fun validateSingleLeafRustInputPath(inputPath: String) {
    val fileName = inputPath.replace('\\', '/').substringAfterLast('/')
    require(inputPath.endsWith(".rs", ignoreCase = true)) {
        "input must be a Rust .rs file: $inputPath (pass -r for directories)"
    }
    require(!isRustModuleRootFileName(fileName)) {
        "crate/module root files ($fileName) must never be emitted as Lib.kt or Mod.kt; pass an output directory (-o <dir>) to split into focused files"
    }
}

private fun validateExplicitKotlinOutputPath(inputPath: String, outputPath: String) {
    val outputBaseName = outputPath.replace('\\', '/').substringAfterLast('/')
    require(outputPath.endsWith(".kt") && outputPath != inputPath) {
        "output must be a distinct Kotlin .kt file, not a directory"
    }
    require(!outputBaseName.equals("Lib.kt", ignoreCase = true) && !outputBaseName.equals("Mod.kt", ignoreCase = true)) {
        "crate/module root files must never be emitted as Lib.kt or Mod.kt"
    }
}

private val CARGO_TARGET_ROOT_DIR_NAMES = setOf("src", "tests", "benches", "examples")

private fun inferCrateSourceRootForInput(inputPath: String): String? {
    val norm = inputPath.replace('\\', '/')
    for (container in CARGO_TARGET_ROOT_DIR_NAMES) {
        val idx = norm.lastIndexOf("/$container/")
        if (idx >= 0) return norm.substring(0, idx + container.length + 1)
        if (norm.startsWith("$container/")) return container
    }
    return null
}

private fun discoverInputs(
    rawInputs: List<String>,
    recursive: Boolean,
    isDirectory: (String) -> Boolean,
    collectRustFiles: (List<String>) -> List<String>,
    preserveCargoSubtree: Boolean = false,
): List<DiscoveredRustInput> {
    if (!recursive) {
        return rawInputs.map { inp ->
            val normInp = inp.replace('\\', '/')
            val inferredRoot = inferCrateSourceRootForInput(normInp)
            val fileName = normInp.substringAfterLast('/')
            val parent = normInp.substringBeforeLast('/', missingDelimiterValue = "")
            val lastSeg = parent.substringAfterLast('/', missingDelimiterValue = parent)
            val isCrateRootFile = fileName.equals("lib.rs", ignoreCase = true) || fileName.equals("main.rs", ignoreCase = true)
            val relDir =
                if (inferredRoot != null && normInp.startsWith("$inferredRoot/")) {
                    normInp.removePrefix("$inferredRoot/").substringBeforeLast('/', missingDelimiterValue = "")
                } else if (isCrateRootFile) {
                    ""
                } else if (isRustModuleRootFileName(fileName) &&
                    lastSeg !in CARGO_TARGET_ROOT_DIR_NAMES &&
                    lastSeg.isNotEmpty()
                ) {
                    lastSeg
                } else {
                    ""
                }
            DiscoveredRustInput(inputPath = inp, relativeDir = relDir, discoveryRoot = inferredRoot)
        }
    }
    val discovered = mutableListOf<DiscoveredRustInput>()
    val seenPaths = hashSetOf<String>()
    for (rawInput in rawInputs) {
        if (rawInput.endsWith(".rs", ignoreCase = true) && !isDirectory(rawInput)) {
            val normInp = rawInput.replace('\\', '/')
            if (seenPaths.add(normInp)) {
                val inferredRoot = inferCrateSourceRootForInput(normInp)
                val relDir =
                    if (inferredRoot != null && normInp.startsWith("$inferredRoot/")) {
                        normInp.removePrefix("$inferredRoot/").substringBeforeLast('/', missingDelimiterValue = "")
                    } else {
                        ""
                    }
                discovered += DiscoveredRustInput(inputPath = rawInput, relativeDir = relDir, discoveryRoot = inferredRoot)
            }
        } else {
            val normRoot = rawInput.replace('\\', '/').trimEnd('/')
            val cargoRoot = if (preserveCargoSubtree) inferCrateSourceRootForInput(normRoot) else null
            val discoveryRoot = cargoRoot?.takeIf { normRoot.startsWith("$it/") } ?: normRoot
            val rootAlreadyAtCargoTarget =
                discoveryRoot.substringAfterLast('/').lowercase() in CARGO_TARGET_ROOT_DIR_NAMES
            val collected = collectRustFiles(listOf(rawInput))
            val normCollected = collected.map { it.replace('\\', '/') }
            val normCollectedSet = normCollected.toHashSet()
            val crateSrcDirsWithLib =
                normCollected
                    .filter { it.endsWith("/lib.rs") || it == "lib.rs" }
                    .mapTo(hashSetOf()) { it.substringBeforeLast('/', missingDelimiterValue = "") }
            for (filePath in collected) {
                val normFile = filePath.replace('\\', '/')
                if (!seenPaths.add(normFile)) continue
                val fileDir = normFile.substringBeforeLast('/', missingDelimiterValue = "")
                val fileBase = normFile.substringAfterLast('/')
                if (fileBase.equals("main.rs", ignoreCase = true) && fileDir in crateSrcDirsWithLib) {
                    continue
                }
                val isCargoBinTarget =
                    crateSrcDirsWithLib.any { libDir ->
                        val binPrefix = if (libDir.isEmpty()) "bin/" else "$libDir/bin/"
                        val hasExplicitBinMod =
                            (if (libDir.isEmpty()) "bin.rs" else "$libDir/bin.rs") in normCollectedSet ||
                                "${binPrefix}mod.rs" in normCollectedSet
                        !hasExplicitBinMod && normFile.startsWith(binPrefix)
                    }
                if (isCargoBinTarget) {
                    continue
                }
                val relPath =
                    if (normFile.startsWith("$discoveryRoot/")) {
                        normFile.removePrefix("$discoveryRoot/")
                    } else {
                        normFile.substringAfterLast('/')
                    }
                val rawRelDir = relPath.substringBeforeLast('/', missingDelimiterValue = "")
                val relDir =
                    if (rootAlreadyAtCargoTarget) {
                        rawRelDir
                    } else {
                        stripCargoContainerSegmentFromRelDir(rawRelDir)
                    }
                discovered +=
                    DiscoveredRustInput(
                        inputPath = filePath,
                        relativeDir = relDir,
                        discoveryRoot = discoveryRoot,
                    )
            }
        }
    }
    require(discovered.isNotEmpty()) {
        "no transpilable Rust (.rs) files found in ${rawInputs.joinToString(", ")}"
    }
    return discovered
}

private fun executeInspect(
    parsed: ParsedCliOptions,
    read: (String) -> String,
    isDirectory: (String) -> Boolean,
    collectRustFiles: (List<String>) -> List<String>,
    report: (String) -> Unit,
) {
    val discovered = discoverInputs(parsed.inputs, parsed.recursive, isDirectory, collectRustFiles)
    val multiFile = discovered.size > 1
    for (entry in discovered) {
        val recognized = recognizeRust(read(entry.inputPath))
        val tokenCount = recognized.tokens.clone().count()
        val itemCount = recognized.file.items.size
        val prefix = if (multiFile) "${entry.inputPath}: " else ""
        report("${prefix}lexer=proc-macro2-kotlin:0.1.8 parser=syn-kotlin:0.5.1 tokens=$tokenCount items=$itemCount")
        if (!parsed.quiet) {
            recognized.file.items.forEachIndexed { index, item ->
                report("$prefix$index ${item::class.simpleName}")
            }
        }
    }
}

private fun isDirectoryOutputMode(parsed: ParsedCliOptions): Boolean =
    !parsed.toStdout &&
        parsed.classicOutputPath == null &&
        parsed.outputTarget != null &&
        !parsed.outputTarget.endsWith(".kt", ignoreCase = true)

private fun isKmpProjectRootDirectory(
    dirPath: String,
    isDirectory: (String) -> Boolean,
    readExistingOrNull: (String) -> String?,
): Boolean {
    val norm = dirPath.replace('\\', '/').trimEnd('/')
    if (norm.isEmpty() || norm.endsWith("/kotlin")) return false
    val normSlash = "$norm/"
    val srcKotlinSubpath = "/src/" in normSlash && "/kotlin/" in normSlash.substringAfterLast("/src/")
    if (srcKotlinSubpath) return false
    return isDirectory("$norm/src/common/commonMain/kotlin") ||
        readExistingOrNull("$norm/gradle.properties") != null ||
        readExistingOrNull("$norm/gradle/libs.versions.toml") != null ||
        readExistingOrNull("$norm/build.gradle.kts") != null ||
        readExistingOrNull("$norm/settings.gradle.kts") != null ||
        readExistingOrNull("$norm/rustkotlin.properties") != null
}

/** The Rust sources that may export macros to a test target: its package's library and its path dependencies', by crate name. */
private fun cargoHarnessMacroProviderSources(
    harness: CargoIntegrationTestHarness,
    readExistingOrNull: (String) -> String?,
    resolveCrateExportSources: (String?) -> List<String>,
): Map<String, List<String>> =
    (
        harness.pathDependencies.map { it.crateAlias to it.libraryEntryPath } +
            listOfNotNull(harness.libraryEntryPath?.let { harness.libraryCrateAlias to it })
    ).mapNotNull { (alias, entry) ->
        (listOfNotNull(readExistingOrNull(entry)) + resolveCrateExportSources(entry)).takeIf { it.isNotEmpty() }?.let { alias to it }
    }.toMap()

/** The package segments the batch gives a file whose directory, from its batch root, is [relativeDir]. */
private fun packageSegmentsOfRelativeDir(relativeDir: String): List<String> =
    relativeDir
        .split('/')
        .filter { it.isNotEmpty() }
        .map { seg -> rustModuleIdentToKotlin(seg.replace('-', '_')) }

private fun computeEffectiveRelativePackageSegments(
    entry: DiscoveredRustInput,
    appendLeafStemSubpackage: Boolean,
    sharedInlineModuleRelFiles: Set<String> = emptySet(),
): List<String> {
    val dirSegs = packageSegmentsOfRelativeDir(entry.relativeDir)
    if (!appendLeafStemSubpackage) return dirSegs
    val rustFileName = entry.moduleFileName
    if (isRustModuleRootFileName(rustFileName)) return dirSegs
    val relFile = if (entry.relativeDir.isEmpty()) rustFileName else "${entry.relativeDir}/$rustFileName"
    if (relFile in sharedInlineModuleRelFiles ||
        (entry.logicalModulePath ?: entry.relativePathFromDiscoveryRoot()) in sharedInlineModuleRelFiles
    ) {
        return dirSegs
    }
    val stem = rustFileName.removeSuffix(".rs").removeSuffix(".RS")
    if (stem.isEmpty()) return dirSegs
    return dirSegs + rustModuleIdentToKotlin(stem.replace('-', '_'))
}

private fun normalizePackageOption(raw: String?): String? {
    val clean = raw?.trim()?.removeSuffix(".") ?: return null
    return clean.ifEmpty { null }
}

private fun computeEffectiveKotlinOutRoot(
    parsed: ParsedCliOptions,
    isProjectRootTarget: Boolean,
    resolvedBaseNamespace: String?,
    portLintDirective: String,
    partition: CfgSourcePartition = CfgSourcePartition.Core,
    isBenchmark: Boolean = false,
): String? {
    val outTarget = parsed.outputTarget ?: return null
    val normOut = outTarget.replace('\\', '/').trimEnd('/')
    if (!isProjectRootTarget) return normOut
    val sourceSetDir =
        when {
            isBenchmark -> "src/common/commonBenchmark"
            portLintDirective == "tests" -> partition.testRoot
            else -> partition.mainRoot
        }
    val nsPath = normalizePackageOption(resolvedBaseNamespace)?.replace('.', '/').orEmpty()
    return if (nsPath.isEmpty()) {
        "$normOut/$sourceSetDir/kotlin"
    } else {
        "$normOut/$sourceSetDir/kotlin/$nsPath"
    }
}

internal fun stripCargoContainerSegmentFromRelDir(relDir: String): String {
    val parts =
        relDir
            .replace('\\', '/')
            .split('/')
            .filter { it.isNotEmpty() && it != "." }
    val idx = parts.indexOfFirst { it.equals("src", ignoreCase = true) || it.equals("tests", ignoreCase = true) }
    if (idx < 0) return parts.joinToString("/")
    return parts.filterIndexed { i, _ -> i != idx }.joinToString("/")
}

private fun stripTrailingRustContainerSegments(rootPath: String): List<String> {
    val segs =
        rootPath
            .replace('\\', '/')
            .trimEnd('/')
            .split('/')
            .filter { it.isNotEmpty() && it != "." }
    val stripped = segs.toMutableList()
    while (stripped.size > 1 && stripped.last().lowercase() in setOf("src", "tests", "test", "benches", "bench", "examples", "example", "lib")) {
        stripped.removeAt(stripped.lastIndex)
    }
    return stripped
}

private fun computeDistinguishingRootSegments(
    conflictingRoots: Set<String>,
): Map<String, String> {
    for (includeContainerSegs in listOf(false, true)) {
        val partsByRoot =
            conflictingRoots.associateWith { root ->
                if (includeContainerSegs) {
                    root
                        .replace('\\', '/')
                        .trimEnd('/')
                        .split('/')
                        .filter { it.isNotEmpty() && it != "." }
                } else {
                    stripTrailingRustContainerSegments(root)
                }
            }
        val maxLen = partsByRoot.values.maxOfOrNull { it.size } ?: 0
        for (tailLen in 1..maxLen) {
            val candidateByRoot =
                partsByRoot.mapValues { (_, parts) ->
                    parts
                        .takeLast(minOf(tailLen, parts.size))
                        .map { rustModuleIdentToKotlin(it.replace('-', '_')) }
                        .filter { it.isNotEmpty() }
                        .joinToString("/")
                }
            if (candidateByRoot.values.all { it.isNotEmpty() } &&
                candidateByRoot.values.toSet().size == conflictingRoots.size
            ) {
                return candidateByRoot
            }
        }
    }
    return emptyMap()
}

private fun computeModuleRootOutputDirectory(
    entry: DiscoveredRustInput,
    parsed: ParsedCliOptions,
    effectiveKotlinOutRoot: String?,
    appendLeafStemSubpackage: Boolean,
    sharedInlineModuleRelFiles: Set<String> = emptySet(),
): String? {
    if (parsed.toStdout) return null
    val normInput = entry.inputPath.replace('\\', '/')
    if (effectiveKotlinOutRoot == null && parsed.dryRun) {
        return normInput.substringBeforeLast('/', missingDelimiterValue = "")
    }
    val normOutRoot = requireNotNull(effectiveKotlinOutRoot)
    val outRelDir =
        computeEffectiveRelativePackageSegments(
            entry = entry,
            appendLeafStemSubpackage = appendLeafStemSubpackage,
            sharedInlineModuleRelFiles = sharedInlineModuleRelFiles,
        ).joinToString("/")
    return if (outRelDir.isEmpty()) normOutRoot else "$normOutRoot/$outRelDir"
}

private fun computeBatchOutputPath(
    entry: DiscoveredRustInput,
    parsed: ParsedCliOptions,
    effectiveKotlinOutRoot: String?,
    appendLeafStemSubpackage: Boolean,
    sharedInlineModuleRelFiles: Set<String> = emptySet(),
): String? {
    if (parsed.toStdout) return null
    if (parsed.classicOutputPath != null) return parsed.classicOutputPath
    val outTarget = parsed.outputTarget
    if (outTarget != null && outTarget.endsWith(".kt", ignoreCase = true) && !parsed.recursive && parsed.inputs.size == 1) {
        return outTarget
    }
    val rustFileName = entry.moduleFileName
    val kotlinFileName = computeTargetKotlinFileName(rustFileName)
    val outDir =
        computeModuleRootOutputDirectory(
            entry = entry,
            parsed = parsed,
            effectiveKotlinOutRoot = effectiveKotlinOutRoot,
            appendLeafStemSubpackage = appendLeafStemSubpackage,
            sharedInlineModuleRelFiles = sharedInlineModuleRelFiles,
        ) ?: return null
    return if (outDir.isEmpty()) kotlinFileName else "$outDir/$kotlinFileName"
}

private class CliArtifactWriter(
    private val parsed: ParsedCliOptions,
    private val batchOutputRoot: String?,
    private val readExistingOrNull: (String) -> String?,
    private val write: (String, String) -> Unit,
    private val writeForce: (String, String) -> Unit,
    private val exists: (String) -> Boolean,
    private val listKtFilesInDir: (String) -> List<String>,
    private val listKotlinFilesRecursively: (String) -> List<String>,
    private val deleteKt: (String) -> Unit,
    private val report: (String) -> Unit,
) {
    private val availableExternalArtifactsByNamespace = linkedMapOf<String, DiscoveredKotlinCrateArtifact>()
    private val importedExternalByProjectRoot =
        linkedMapOf<String, MutableMap<CatalogImportScope, LinkedHashMap<String, DiscoveredKotlinCrateArtifact>>>()
    private val discoveredMissingCargoDeps = linkedMapOf<String, CargoDependencySpec>()

    /** Per project root: each feature folder written, with the features its code is gated on. */
    private val featurePartitionsByProjectRoot = linkedMapOf<String, MutableMap<String, MutableSet<String>>>()
    private val architecturesByProjectRoot = linkedMapOf<String, MutableSet<String>>()
    private val cargoFeatures = linkedMapOf<String, List<String>>()
    private val ffiEmittingProjectRoots = linkedMapOf<String, String?>()
    private val preExistingNapiDistPaths = linkedMapOf<String, Boolean>()
    private val writtenBatchNapiDistPaths = hashSetOf<String>()
    private val napiBindingSourcesByModule = linkedMapOf<String, LinkedHashSet<String>>()
    private val managedNapiBindingGyps = linkedMapOf<String, ManagedNapiBindingGyp>()
    private val writtenKotlinPaths = linkedSetOf<String>()

    /** The WASI binding files written, by path. */
    private val wasiFiles = linkedMapOf<String, WasiCallsFromC>()

    /**
     * Where a written file's imports count: its feature, whether it is a test, and the platform source set it
     * was written to. [sourceSet] is null for the common source sets and for a feature's own source sets.
     */
    private data class CatalogImportScope(
        val feature: String?,
        val tests: Boolean,
        val benchmarks: Boolean = false,
        val sourceSet: String? = null,
    )

    private data class ManagedNapiBindingGyp(
        val ffiModuleName: String,
        val moduleEntryPath: String,
        val moduleEntryRelSource: String,
    )

    fun registerCargoDiscovery(discovery: CargoDependencyDiscoveryResult) {
        for ((ns, art) in discovery.allAvailableByNamespace) {
            availableExternalArtifactsByNamespace[ns] = art
        }
        for (art in discovery.resolvedCrates.values) {
            availableExternalArtifactsByNamespace[art.namespace] = art
        }
        for (missing in discovery.missingCargoDeps) {
            discoveredMissingCargoDeps.putIfAbsentCompat(missing.packageName, missing)
        }
        cargoFeatures.putAll(discovery.cargoFeatures)
    }

    private fun isTestSourceKotlinPath(path: String): Boolean = kotlinSourceSetOfPath(path)?.endsWith("Test") == true

    /** The source set a Kotlin file is written to: the directory that holds its `kotlin` folder. */
    private fun kotlinSourceSetOfPath(path: String): String? {
        val segs = path.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        for (idx in 0 until segs.lastIndex) {
            if (segs[idx + 1] == "kotlin" && (segs[idx].endsWith("Test") || segs[idx].endsWith("Main"))) return segs[idx]
        }
        return null
    }

    private fun catalogImportScope(kotlinPath: String, feature: String?): CatalogImportScope {
        val benchmarks = "src/common/commonBenchmark/kotlin/" in kotlinPath.replace('\\', '/')
        val scopedFeature = feature.takeUnless { benchmarks }
        return CatalogImportScope(
            feature = scopedFeature,
            tests = isTestSourceKotlinPath(kotlinPath),
            benchmarks = benchmarks,
            sourceSet =
                kotlinSourceSetOfPath(kotlinPath)
                    ?.takeUnless { benchmarks || scopedFeature != null || it == "commonMain" || it == "commonTest" },
        )
    }

    private fun resolveRustLangArtifact(): DiscoveredKotlinCrateArtifact {
        val discovered =
            availableExternalArtifactsByNamespace.values.firstOrNull { it.artifact == "rust-lang-kotlin" }
        val resolvedVersion =
            discovered?.version?.takeUnless { isSemverOlderThan(DEFAULT_RUST_LANG_KOTLIN_VERSION, it) }
                ?: DEFAULT_RUST_LANG_KOTLIN_VERSION
        return discovered?.copy(version = resolvedVersion)
            ?: DiscoveredKotlinCrateArtifact(
                crateKey = "rust_lang",
                group = "io.github.kotlinmania",
                artifact = "rust-lang-kotlin",
                version = DEFAULT_RUST_LANG_KOTLIN_VERSION,
                namespace = "io.github.kotlinmania.rustlang",
            )
    }

    private fun recordImportedExternalArtifacts(
        projRoot: String,
        scope: CatalogImportScope,
        kotlinSource: String,
    ) {
        val targetMap =
            importedExternalByProjectRoot
                .getOrPut(projRoot) { linkedMapOf() }
                .getOrPut(scope) { linkedMapOf() }
        val sortedNamespaces =
            availableExternalArtifactsByNamespace.entries.sortedByDescending { it.key.length }
        for (rawLine in kotlinSource.lineSequence()) {
            val trimmed = rawLine.trimStart()
            if (!trimmed.startsWith("import ")) continue
            val importedTarget = trimmed.removePrefix("import ").substringBefore(" as ").trim()
            if (importedTarget.startsWith("io.github.kotlinmania.rustlang.")) {
                val rustLang = resolveRustLangArtifact()
                targetMap["${rustLang.group}:${rustLang.artifact}"] = rustLang
                continue
            }
            val matched =
                sortedNamespaces
                    .firstOrNull { (ns, _) ->
                        importedTarget == ns || importedTarget.startsWith("$ns.")
                    }?.value
            if (matched != null) {
                targetMap["${matched.group}:${matched.artifact}"] = matched
            }
        }
    }

    /**
     * Whether a Kotlin file of the project's common source set, as it is on disk after this run's writes, imports
     * from [namespace]. A run may translate part of a crate; the files it did not write still count.
     */
    private fun commonSourceSetOnDiskImports(
        projRootPrefix: String,
        tests: Boolean,
        namespace: String,
    ): Boolean {
        val root = "${projRootPrefix}src/common/${if (tests) "commonTest" else "commonMain"}/kotlin"
        return listKotlinFilesRecursively(root).any { path ->
            readExistingOrNull(path)?.lineSequence()?.any { line ->
                val trimmed = line.trimStart()
                trimmed.startsWith("import ") &&
                    trimmed
                        .removePrefix("import ")
                        .substringBefore(" as ")
                        .trim()
                        .let { it == namespace || it.startsWith("$namespace.") }
            } == true
        }
    }

    fun isManualProtected(path: String): Boolean {
        val existing = readExistingOrNull(path) ?: return false
        return isManualProtectedContent(existing)
    }

    private fun writeOutputFile(
        path: String,
        content: String,
    ): Boolean {
        if (isManualProtected(path)) {
            if (!parsed.quiet) report("skip manual $path")
            return false
        }
        if (parsed.forceOverwrite) writeForce(path, content) else write(path, content)
        if (path.endsWith(".kt")) {
            writtenKotlinPaths += path
        }
        return true
    }

    /**
     * Ownership-aware stale-output cleanup for in-place batch regeneration.
     *
     * After a fresh batch write, checks sibling Kotlin files for source or test
     * markers that match a regenerated output. Only superseded files with
     * matching provenance are candidates for removal. No-op in dry-run or
     * stdout mode.
     */
    fun removeSupersededSplitOutputs(
        listKtFilesInDir: (String) -> List<String>,
        deleteKt: (String) -> Unit,
    ) {
        if (parsed.dryRun || parsed.toStdout) return
        if (writtenKotlinPaths.isEmpty()) return
        val writtenNormalized =
            writtenKotlinPaths
                .map { it.replace('\\', '/') }
                .toMutableSet()
        val outputDirs =
            writtenNormalized
                .map { it.substringBeforeLast('/') }
                .filter { it.isNotEmpty() }
                .toSet()
        val candidates = linkedSetOf<String>()
        for (dir in outputDirs) {
            for (entry in listKtFilesInDir(dir)) {
                candidates += entry.replace('\\', '/')
            }
        }
        val superseded = findSupersededKotlinOutputs(writtenNormalized, candidates, readExistingOrNull)
        for (stale in superseded) {
            deleteKt(stale.path)
            if (!parsed.quiet) report("remove stale ${stale.path}")
        }
    }

    fun emitRenderedUnit(
        targetPath: String?,
        text: String,
        companionFiles: List<CompanionInteropFile>,
        defaultFfiNamePascal: String? = null,
        dryRunSummary: String,
        writeSummary: String = dryRunSummary,
        stdoutHeader: String? = null,
        partition: CfgSourcePartition = CfgSourcePartition.Core,
    ) {
        when {
            parsed.toStdout -> {
                if (stdoutHeader != null) report(stdoutHeader)
                report(text.trimEnd('\n'))
            }
            parsed.dryRun -> {
                if (!parsed.quiet) {
                    if (targetPath != null && isManualProtected(targetPath)) {
                        report("dry-run: skip manual $targetPath")
                    } else {
                        report("dry-run: $dryRunSummary")
                    }
                }
            }
            else -> {
                val targetOut = requireNotNull(targetPath)
                val wrote = writeOutputFile(targetOut, text)
                val projRoot =
                    extractProjectRootPrefixFromKotlinPath(targetOut)
                        ?: resolveAncestorKmpProjectRootPrefix(parsed.outputTarget ?: targetOut, readExistingOrNull)
                val feature =
                    when (partition) {
                        is CfgSourcePartition.Feature -> partition.name
                        is CfgSourcePartition.FeatureFallback -> "without-${partition.fallbackName}"
                        else -> null
                    }
                if (projRoot != null) {
                    architectureOfSourcePath(targetOut.removePrefix(projRoot))?.let { architecture ->
                        architecturesByProjectRoot.getOrPut(projRoot) { linkedSetOf() }.add(architecture)
                    }
                    if (feature != null) {
                        featurePartitionsByProjectRoot
                            .getOrPut(projRoot) { linkedMapOf() }
                            .getOrPut(feature) { linkedSetOf() }
                            .addAll((partition as? CfgSourcePartition.Feature)?.requiredFeatures.orEmpty())
                    }
                    val scope = catalogImportScope(targetOut, feature)
                    if (wrote) {
                        recordImportedExternalArtifacts(projRoot, scope, text)
                    }
                    for (companion in companionFiles) {
                        if (companion.kind is CompanionInteropKind.CommonKotlinSupport) {
                            recordImportedExternalArtifacts(projRoot, scope, companion.content)
                        }
                    }
                }
                if (companionFiles.any(CompanionInteropFile::isFfiChannelArtifact) &&
                    projRoot != null &&
                    projRoot !in ffiEmittingProjectRoots
                ) {
                    ffiEmittingProjectRoots[projRoot] = defaultFfiNamePascal
                }
                for ((companion, companionOutPath) in companionFiles.flatMap { companion ->
                    resolveCompanionOutputPaths(
                        targetKotlinPath = targetOut,
                        companion = companion,
                        batchOutputRoot = batchOutputRoot,
                    ).map { companion to it }
                }) {
                    if (companion.kind is CompanionInteropKind.NapiCppSource) {
                        val ffiMod = companion.ffiModuleName.ifEmpty { "ffi" }
                        napiBindingSourcesByModule
                            .getOrPut(ffiMod) { linkedSetOf() }
                            .add("../src/${companion.relativePath}")
                    }
                    if (companion.kind is CompanionInteropKind.NapiDistFile) {
                        val existedBeforeRun =
                            preExistingNapiDistPaths.getOrPut(companionOutPath) {
                                val alreadyOnDisk = exists(companionOutPath)
                                val isToolGeneratedBindingGyp =
                                    alreadyOnDisk &&
                                        parsed.forceOverwrite &&
                                        companion.relativePath == "binding.gyp" &&
                                        readExistingOrNull(companionOutPath)?.contains("_napi_module.cpp") == true
                                alreadyOnDisk && !isToolGeneratedBindingGyp
                            }
                        if (existedBeforeRun) {
                            continue
                        }
                        if (companion.relativePath == "binding.gyp") {
                            val ffiMod = companion.ffiModuleName.ifEmpty { "ffi" }
                            val baseDir = companionOutPath.substringBeforeLast("/dist/", missingDelimiterValue = "")
                            val moduleCppName = "${ffiMod}_napi_module.cpp"
                            val state =
                                managedNapiBindingGyps.getOrPut(companionOutPath) {
                                    ManagedNapiBindingGyp(
                                        ffiModuleName = ffiMod,
                                        moduleEntryPath = if (baseDir.isNotEmpty()) "$baseDir/src/$moduleCppName" else moduleCppName,
                                        moduleEntryRelSource = if (baseDir.isNotEmpty()) "../src/$moduleCppName" else moduleCppName,
                                    )
                                }
                            val updatedGyp = managedNapiBindingGypContent(companionOutPath, state)
                            if (writtenBatchNapiDistPaths.add(companionOutPath)) {
                                writeOutputFile(companionOutPath, updatedGyp)
                            } else {
                                writeForce(companionOutPath, updatedGyp)
                            }
                            continue
                        }
                        if (!writtenBatchNapiDistPaths.add(companionOutPath)) {
                            continue
                        }
                    }
                    val wroteCompanion = writeOutputFile(companionOutPath, companion.content)
                    companion.callsFromC?.takeIf { wroteCompanion }?.let { wasiFiles[companionOutPath] = it }
                    // A platform actuals file is written to its own source set, and what it imports is asked there.
                    if (wroteCompanion &&
                        projRoot != null &&
                        companionOutPath.endsWith(".kt") &&
                        companion.kind !is CompanionInteropKind.CommonKotlinSupport
                    ) {
                        recordImportedExternalArtifacts(projRoot, catalogImportScope(companionOutPath, feature), companion.content)
                    }
                }
                if (wrote && !parsed.quiet) {
                    report(writeSummary)
                }
            }
        }
    }

    /** The addon's build description: its entry, the bindings of each file, and the crate's own C that they call. */
    private fun managedNapiBindingGypContent(bindingGypPath: String, state: ManagedNapiBindingGyp): String {
        val bindingSources =
            buildList {
                add(state.moduleEntryRelSource)
                addAll(napiBindingSourcesByModule[state.ffiModuleName].orEmpty().sorted())
            }
        val gypFolder = bindingGypPath.replace('\\', '/').substringBeforeLast('/')
        val portRoot = batchOutputRoot.orEmpty()
        fun fromGyp(portPath: String): String = relativePathFromFolder(gypFolder, "$portRoot/$portPath")
        val objects = TranslationSession.crateNativeAddonObjects.map { it.copy(paths = it.paths.map(::fromGyp)) }
        // Where the crate has objects for a platform, they stand in for its assembly there: see the build file's writer.
        val (assembly, compiled) =
            TranslationSession.crateNativeAddonSources.partition { objects.isNotEmpty() && (it.endsWith(".S") || it.endsWith(".s")) }
        return buildNapiBindingGypContent(
            ffiModName = state.ffiModuleName,
            sources = bindingSources + compiled.map(::fromGyp),
            includeDirs = listOfNotNull(TranslationSession.crateNativeAddonIncludeDir).map(::fromGyp),
            assemblySources = assembly.map(::fromGyp),
            prebuiltObjects = objects,
        )
    }

    fun stripCrossFileErasedCallSiteTypeArgs(targetFnNames: Set<String>) {
        if (targetFnNames.isEmpty() || parsed.dryRun || parsed.toStdout) return
        for (ktPath in writtenKotlinPaths) {
            val content = readExistingOrNull(ktPath) ?: continue
            val strippedCalls = PhantomRawPointerTypeStripper.stripErasedCallSiteTypeArgs(content, targetFnNames)
            val updated =
                if (strippedCalls != content) {
                    PhantomRawPointerTypeStripper.strip(strippedCalls)
                } else {
                    strippedCalls
                }
            if (updated != content) {
                writeForce(ktPath, updated)
            }
        }
    }

    /** Names the functions that the crate's C calls wherever a WASI binding calls C, in the port at [portRoot]. */
    fun nameFunctionsCalledByC(portRoot: String) {
        val (ofFeatures, ofLibrary) = wasiFiles.entries.partition { "/src/features/" in it.key }
        for ((path, calls) in ofFeatures) {
            calls.exportedFunctions.forEach { report("note: the crate's C calls $it, which only a program with its feature has: $path") }
        }
        val functions = ofLibrary.flatMap { it.value.exportedFunctions }.distinct()
        if (functions.isEmpty()) return
        for ((path, calls) in wasiFiles) writeOutputFile(path, calls.content)
        val packageName = wasiFiles.values.first().packageName
        val path = "${portRoot.trimEnd('/')}/src/js/wasm/wasmWasiMain/kotlin/${packageName.replace('.', '/')}/FunctionsCalledByC.kt"
        writeOutputFile(path, renderFunctionsCalledByCFile(packageName, functions))
        report("functions the crate's C calls [${functions.size}] -> $path")
    }

    fun syncProjectMetadata(projectNamespace: String?) {
        if (parsed.dryRun || parsed.toStdout) return
        for ((bindingGypPath, state) in managedNapiBindingGyps) {
            if (!isManualProtected(state.moduleEntryPath)) {
                val entryContent = buildNapiStandaloneModuleCppContent()
                if (parsed.forceOverwrite) {
                    writeForce(state.moduleEntryPath, entryContent)
                } else {
                    write(state.moduleEntryPath, entryContent)
                }
            }
            writeForce(bindingGypPath, managedNapiBindingGypContent(bindingGypPath, state))
        }
        for ((projRootPrefix, defaultFfiPascal) in ffiEmittingProjectRoots) {
            val propsPath = "${projRootPrefix}gradle.properties"
            val updated =
                synchronizeProjectFfiGradleProperties(
                    existingProps = readExistingOrNull(propsPath),
                    defaultFfiNamePascal = defaultFfiPascal,
                    writeProps = { writeForce(propsPath, it) },
                )
            if (updated && !parsed.quiet) {
                report("ffi -> $propsPath")
            }
        }
        for ((projRootPrefix, imports) in importedExternalByProjectRoot) {
            val catalogPath = "${projRootPrefix}gradle/libs.versions.toml"
            val existingToml = readExistingOrNull(catalogPath) ?: continue
            val propsPath = "${projRootPrefix}gradle.properties"
            val existingProps = readExistingOrNull(propsPath)
            if (isRustLangSelfProject(projectNamespace, existingProps)) continue
            var updatedProps = existingProps
            var updatedToml = existingToml
            synchronizeProjectExternalCatalog(
                projectNamespace = projectNamespace,
                existingToml = existingToml,
                existingProps = existingProps,
                mainArtifacts = imports[CatalogImportScope(null, tests = false)]?.values?.toList().orEmpty(),
                testArtifacts = imports[CatalogImportScope(null, tests = true)]?.values?.toList().orEmpty(),
                writeProps = { updatedProps = it },
                writeToml = { updatedToml = it },
            )
            for ((scope, artifacts) in imports) {
                if (scope.benchmarks) {
                    updatedToml = synchronizeProjectBenchmarkCatalog(projectNamespace, updatedToml, updatedProps, artifacts.values)
                    continue
                }
                val feature = scope.feature ?: continue
                val (catalog, props) =
                    synchronizeProjectFeatureCatalog(
                        projectNamespace,
                        updatedToml,
                        updatedProps,
                        feature,
                        scope.tests,
                        artifacts.values,
                    )
                updatedToml = catalog
                updatedProps = props
            }
            val commonThisRun =
                mapOf(
                    false to imports[CatalogImportScope(null, tests = false)]?.keys.orEmpty(),
                    true to imports[CatalogImportScope(null, tests = true)]?.keys.orEmpty(),
                )
            val (placedToml, placedProps) =
                synchronizeProjectSourceSetDependencies(
                    projectNamespace = projectNamespace,
                    existingToml = updatedToml,
                    existingProps = updatedProps,
                    importsBySourceSet =
                        imports
                            .filterKeys { it.sourceSet != null }
                            .entries
                            .groupBy({ it.key.sourceSet!! }, { it.value.values })
                            .mapValues { (_, artifacts) -> artifacts.flatten() },
                    commonImports = { tests, art ->
                        "${art.group}:${art.artifact}" in commonThisRun.getValue(tests) ||
                            commonSourceSetOnDiskImports(projRootPrefix, tests, art.namespace)
                    },
                )
            updatedToml = placedToml
            updatedProps = placedProps
            if (updatedProps != existingProps) updatedProps?.let { writeForce(propsPath, it) }
            if (updatedToml != existingToml) writeForce(catalogPath, updatedToml)
            if (updatedToml != existingToml && !parsed.quiet) {
                val cleanProjNs = projectNamespace?.trim()?.removeSuffix(".")
                val syncedNames =
                    imports.values
                        .flatMap { it.values }
                        .filterNot { art ->
                            (cleanProjNs != null && (art.namespace == cleanProjNs || cleanProjNs.startsWith("${art.namespace}."))) ||
                                (art.artifact == "rust-lang-kotlin" && isRustLangSelfProject(projectNamespace, existingProps))
                        }.map { it.artifact }
                        .distinct()
                        .sorted()
                        .joinToString(", ")
                report("deps [$syncedNames] -> $catalogPath")
            }
        }
        for ((projRootPrefix, architectures) in architecturesByProjectRoot) {
            val propsPath = "${projRootPrefix}gradle.properties"
            val existingProps = readExistingOrNull(propsPath) ?: continue
            val updatedProps = synchronizeProjectArchitectureSettings(existingProps, architectures)
            if (updatedProps != existingProps) {
                writeForce(propsPath, updatedProps)
                if (!parsed.quiet) report("architectures [${architectures.sorted().joinToString(", ")}] -> $propsPath")
            }
        }
        for ((projRootPrefix, partitions) in featurePartitionsByProjectRoot) {
            val propsPath = "${projRootPrefix}gradle.properties"
            val existingProps = readExistingOrNull(propsPath) ?: continue
            val updatedProps = synchronizeProjectFeatureSettings(existingProps, partitions, cargoFeatures)
            if (updatedProps != existingProps) {
                writeForce(propsPath, updatedProps)
                if (!parsed.quiet) report("features [${partitions.keys.sorted().joinToString(", ")}] -> $propsPath")
            }
        }
        if (!parsed.quiet && discoveredMissingCargoDeps.isNotEmpty()) {
            for (missing in discoveredMissingCargoDeps.values.sortedBy { it.packageName }) {
                val flatKey = rustModuleIdentToKotlin(missing.rustAlias)
                report(
                    "note: unseeded Cargo dependency '${missing.packageName}' " +
                        "(emitted io.github.kotlinmania.$flatKey.* imports; seed ${missing.packageName}-kotlin to sync libs.versions.toml)",
                )
            }
        }
    }
}

private fun <K, V> MutableMap<K, V>.putIfAbsentCompat(key: K, value: V) {
    if (key !in this) {
        this[key] = value
    }
}

private fun computeModuleRootPascalName(
    entry: DiscoveredRustInput,
    finalNamespace: String?,
    isTestRoot: Boolean = false,
): String {
    val lastDirSeg =
        entry.relativeDir
            .split('/')
            .lastOrNull { it.isNotEmpty() }
    if (lastDirSeg != null) {
        return KotlinNamingPolicy.Default.toTypeIdentifier(lastDirSeg.replace('-', '_'), allowRawAbi = false)
    }
    val nsTail = finalNamespace?.substringAfterLast('.')?.takeIf { it.isNotEmpty() }
    val baseName =
        if (nsTail != null) {
            KotlinNamingPolicy.Default.toTypeIdentifier(nsTail, allowRawAbi = false)
        } else {
            "Crate"
        }
    return if (isTestRoot && !baseName.endsWith("Test")) "${baseName}Test" else baseName
}

private fun resolveSiblingTestDir(
    productPath: String?,
    sourcePartition: CfgSourcePartition,
    testPartition: CfgSourcePartition? = null,
): String? {
    val norm = productPath?.replace('\\', '/') ?: return null
    val mainMarker = "${sourcePartition.mainRoot}/kotlin/"
    val defaultMarker = "src/common/commonMain/kotlin/"
    val marker =
        if (norm.startsWith(mainMarker) || "/$mainMarker" in norm) {
            mainMarker
        } else {
            defaultMarker
        }
    val idx =
        when {
            norm.startsWith(marker) -> 0
            norm.contains("/$marker") -> norm.indexOf("/$marker") + 1
            else -> return null
        }
    val prefix = norm.substring(0, idx)
    val afterKotlin = norm.substring(idx + marker.length)
    val pkgDir = afterKotlin.substringBeforeLast('/', missingDelimiterValue = "")
    val testRoot =
        testPartition?.testRoot
            ?: if (marker == mainMarker) sourcePartition.testRoot else CfgSourcePartition.Core.testRoot
    return if (pkgDir.isEmpty()) {
        "$prefix$testRoot/kotlin"
    } else {
        "$prefix$testRoot/kotlin/$pkgDir"
    }
}

private fun executeTranslate(
    parsed: ParsedCliOptions,
    read: (String) -> String,
    readExistingOrNull: (String) -> String?,
    write: (String, String) -> Unit,
    writeForce: (String, String) -> Unit,
    exists: (String) -> Boolean,
    isDirectory: (String) -> Boolean,
    listKtFilesInDir: (String) -> List<String>,
    listKotlinFilesRecursively: (String) -> List<String>,
    deleteKt: (String) -> Unit,
    collectRustFiles: (List<String>) -> List<String>,
    report: (String) -> Unit,
    resolveRustKotlinProperties: (String?) -> RustKotlinProperties?,
    resolvePackageProperties: (String?) -> FolderPackageProperties?,
    resolveCrateMacroSources: (String?) -> List<String>,
    resolveCrateFlatFileModules: (String?, String?) -> Set<String>,
    resolveCrateExportSources: (String?) -> List<String>,
    resolveCrateRawAbiMetadata: (String?, String?, Boolean, Boolean) -> CrateRawAbiMetadata,
) {
    val dirOutputMode = isDirectoryOutputMode(parsed)
    val isProjectRootTarget =
        dirOutputMode &&
            parsed.outputTarget != null &&
            isKmpProjectRootDirectory(parsed.outputTarget, isDirectory, readExistingOrNull)
    val rawDiscovered = discoverInputs(parsed.inputs, parsed.recursive, isDirectory, collectRustFiles, preserveCargoSubtree = isProjectRootTarget)
    val enableCfgPartitioning =
        isProjectRootTarget &&
            parsed.recursive &&
            !parsed.hasExplicitTargetSelection
    val allTestInputs =
        rawDiscovered.all { isTestSourcePath(it.inputPath, parsed.classicOutputPath ?: parsed.outputTarget) }
    val testEnabledBaseProfile =
        parsed.cfgTargetProfile.copy(
            enabledCfgFlags = parsed.cfgTargetProfile.enabledCfgFlags + "test",
            disabledCfgFlags = parsed.cfgTargetProfile.disabledCfgFlags - "test",
        )
    val baseCfgProfile =
        if (!allTestInputs) {
            parsed.cfgTargetProfile.copy(
                enabledCfgFlags = parsed.cfgTargetProfile.enabledCfgFlags - "test",
                disabledCfgFlags = parsed.cfgTargetProfile.disabledCfgFlags + "test",
            )
        } else {
            testEnabledBaseProfile
        }
    val cargoHarnessPlans =
        if (isProjectRootTarget && parsed.recursive) {
            val props = resolveRustKotlinProperties(parsed.outputTarget)
            discoverCargoIntegrationTestHarnesses(rawDiscovered.map { it.inputPath }, readExistingOrNull).map { harness ->
                val macroProviders = cargoHarnessMacroProviderSources(harness, readExistingOrNull, resolveCrateExportSources)
                harness to
                    planCargoIntegrationTestHarness(
                        harness = harness,
                        baseProfile = testEnabledBaseProfile,
                        partitionDirOverrides = (props ?: resolveRustKotlinProperties(harness.entryPath))?.partitionDirs.orEmpty(),
                        partitionTargets = enableCfgPartitioning,
                        readExistingOrNull = readExistingOrNull,
                        crateMacroProviderSources = macroProviders,
                    )
            }
        } else {
            emptyList()
        }
    val cargoOwnedTests =
        cargoHarnessPlans.flatMapTo(hashSetOf()) { (_, plan) ->
            plan.ownedInputPaths.map(::normalizeLexicalPath)
        }
    val discovered = rawDiscovered.filterNot { normalizeLexicalPath(it.inputPath) in cargoOwnedTests }
    val partitionPlansByRoot = linkedMapOf<String, CrateCfgPartitionPlan>()
    val cfgDispatchersByInputPath = linkedMapOf<String, CfgModuleDispatcher>()
    val preScannedDispatcherExportsByRoot = linkedMapOf<String, MutableList<Triple<String, String, String>>>()
    val preScannedDispatcherCompanionExtsByRoot = linkedMapOf<String, MutableMap<String, MutableList<String>>>()
    val disabledByRoot = mutableMapOf<String, Set<String>>()
    val disabledWithTestByRoot = mutableMapOf<String, Set<String>>()
    if (enableCfgPartitioning || (parsed.recursive && discovered.size > 1)) {
        for ((discRoot, entriesInRoot) in discovered.groupBy { it.discoveryRoot }) {
            if (discRoot == null) continue
            val relTextMap = linkedMapOf<String, String>()
            for (ent in entriesInRoot) {
                relTextMap[ent.relativePathFromDiscoveryRoot()] = read(ent.inputPath)
            }
            if (enableCfgPartitioning) {
                includeModuleDeclarationSources(relTextMap) { relPath -> readExistingOrNull("$discRoot/$relPath") }
                val normalizedDiscRoot = discRoot.replace('\\', '/').trimEnd('/')
                val discRootPrefix = "$normalizedDiscRoot/"
                val allRootRustFiles = runCatching { collectRustFiles(listOf(discRoot)) }.getOrDefault(emptyList())
                for (candidatePath in allRootRustFiles) {
                    val normCand = candidatePath.replace('\\', '/')
                    if (!normCand.startsWith(discRootPrefix)) continue
                    val candRel = normCand.removePrefix(discRootPrefix)
                    if (candRel in relTextMap) continue
                    val candFile = candRel.substringAfterLast('/')
                    if (isRustModuleRootFileName(candFile) || isDirectory(normCand.removeSuffix(".rs"))) {
                        readExistingOrNull(candidatePath)?.let { relTextMap[candRel] = it }
                    }
                }
                val rootProps =
                    resolveRustKotlinProperties(parsed.classicOutputPath ?: parsed.outputTarget)
                        ?: resolveRustKotlinProperties(discRoot)
                val rawPlan =
                    collectModuleCfgPartitions(
                        sourcesByRelPath = relTextMap,
                        partitionDirOverrides = rootProps?.partitionDirs.orEmpty(),
                        cfgProfile = baseCfgProfile.copy(enabledFeatures = null),
                    )
                val explicitFeats = parsed.cfgTargetProfile.enabledFeatures
                var plan =
                    if (!explicitFeats.isNullOrEmpty()) {
                        rawPlan.applyExplicitEnabledFeatures(explicitFeats)
                    } else {
                        rawPlan
                    }
                val inputRelPaths = entriesInRoot.mapTo(hashSetOf()) { it.relativePathFromDiscoveryRoot() }
                val inputPathByRel = entriesInRoot.associate { it.relativePathFromDiscoveryRoot() to it.inputPath }
                val allRelPaths = relTextMap.keys.toList()
                for (relativePath in allRelPaths) {
                    val fullPath = inputPathByRel[relativePath] ?: "$normalizedDiscRoot/$relativePath"
                    if (!isRustModuleRootFileName(relativePath.substringAfterLast('/')) ||
                        plan.partitionsForRelPath(relativePath) != listOf(CfgSourcePartition.Core) ||
                        isTestSourcePath(fullPath, parsed.outputTarget)
                    ) {
                        continue
                    }
                    val source = relTextMap.getValue(relativePath)
                    if ("cfg_select" !in source) continue
                    val dispatcher =
                        findCfgModuleDispatcher(
                            file = recognizeRust(source).file,
                            moduleRelativePath = relativePath,
                            baseProfile = baseCfgProfile.forPartition(CfgSourcePartition.Core, plan.allPartitionedFeatures),
                            readModuleSource = { path -> relTextMap[path] ?: readExistingOrNull("$discRoot/$path") },
                            canRefineBackend = { path ->
                                path in inputRelPaths &&
                                    plan.partitionsForRelPath(path).any { partition ->
                                        partition is CfgSourcePartition.TargetSourceSet &&
                                            partition.mainRoot == "src/native/posix/posixMain"
                                    }
                            },
                        ) ?: continue
                    if (relativePath in inputPathByRel) {
                        cfgDispatchersByInputPath[inputPathByRel.getValue(relativePath)] = dispatcher
                    } else {
                        val subpkg =
                            relativePath
                                .substringBeforeLast('/', missingDelimiterValue = "")
                                .split('/')
                                .filter(String::isNotEmpty)
                                .joinToString(".", transform = ::rustModuleIdentToKotlin)
                        val exports = preScannedDispatcherExportsByRoot.getOrPut(discRoot) { mutableListOf() }
                        for (type in dispatcher.types) {
                            val raw = type.alias ?: type.segments.last()
                            exports += Triple(subpkg, raw, rustTypeIdentToKotlin(raw))
                        }
                        for (constant in dispatcher.constants.keys) {
                            val raw = constant.alias ?: constant.segments.last()
                            exports += Triple(subpkg, raw, rustConstIdentToKotlin(raw))
                        }
                        for (raw in dispatcher.functions) {
                            exports += Triple(subpkg, raw, rustFunctionIdentToKotlin(raw))
                        }
                        for (ext in dispatcher.forwardedExtensionMethods) {
                            val ownerKt = rustTypeIdentToKotlin(ext.ownerType)
                            val ktFn =
                                rustFunctionIdentToKotlin(
                                    ext.member.method.sig
                                        .cleanFnName(),
                                )
                            preScannedDispatcherCompanionExtsByRoot
                                .getOrPut(discRoot) { linkedMapOf() }
                                .getOrPut("$ownerKt.$ktFn") { mutableListOf() }
                                .let { list -> if (subpkg !in list) list += subpkg }
                        }
                        for (type in dispatcher.types) {
                            val rawType = type.segments.last()
                            val ownerKt = rustTypeIdentToKotlin(type.alias ?: rawType)
                            for (variant in dispatcher.typeApis[rawType]?.unitEnumVariants.orEmpty()) {
                                preScannedDispatcherCompanionExtsByRoot
                                    .getOrPut(discRoot) { linkedMapOf() }
                                    .getOrPut("$ownerKt.$variant") { mutableListOf() }
                                    .let { list -> if (subpkg !in list) list += subpkg }
                            }
                        }
                    }
                    dispatcher.refinedPosixBackendPath?.let { path ->
                        plan = plan.refinePosixBackend(path, dispatcher.targets)
                    }
                }
                for ((sourcePath, modulePaths) in plan.sharedModulePathsBySource) {
                    if (sourcePath !in inputRelPaths || !hasAppleVendorCfg(relTextMap.getValue(sourcePath))) continue
                    val targets = vendorSpecificPosixTargets(baseCfgProfile.copy(targetFamilies = setOf("unix")))
                    for (modulePath in modulePaths) {
                        plan = plan.refinePosixBackend(modulePath, targets)
                    }
                }
                partitionPlansByRoot[discRoot] = plan
            }
            disabledByRoot[discRoot] =
                collectCfgDisabledChildModuleRelPrefixes(
                    sourcesByRelPath = relTextMap,
                    cfgProfile = baseCfgProfile,
                    skipCfgTest = !allTestInputs,
                )
            disabledWithTestByRoot[discRoot] =
                collectCfgDisabledChildModuleRelPrefixes(
                    sourcesByRelPath = relTextMap,
                    cfgProfile = testEnabledBaseProfile,
                    skipCfgTest = false,
                )
        }
    }
    fun moduleRoutesForEntry(entry: DiscoveredRustInput): List<Pair<DiscoveredRustInput, CfgSourcePartition>> {
        val plan = entry.discoveryRoot?.let(partitionPlansByRoot::get) ?: return listOf(entry to CfgSourcePartition.Core)
        val sourcePath = entry.relativePathFromDiscoveryRoot()
        return plan.modulePathsForSource(sourcePath).flatMap { modulePath ->
            val moduleEntry =
                if (modulePath == sourcePath) {
                    entry
                } else {
                    entry.copy(
                        relativeDir = modulePath.substringBeforeLast('/', missingDelimiterValue = ""),
                        logicalModulePath = modulePath,
                    )
                }
            plan.partitionsForRelPath(modulePath).map { moduleEntry to it }
        }
    }

    val cfgTestOnlyEntryPaths = linkedSetOf<String>()
    val filteredDiscovered =
        if (enableCfgPartitioning || (parsed.recursive && discovered.size > 1)) {
            discovered.filterNot { ent ->
                val relPath = ent.relativePathFromDiscoveryRoot()
                val discRoot = ent.discoveryRoot
                val partitions = moduleRoutesForEntry(ent).map { it.second }
                val disabledInMain = isRelPathUnderDisabledModulePrefix(relPath, discRoot?.let(disabledByRoot::get).orEmpty())
                val testOnly =
                    disabledInMain && !allTestInputs && isProjectRootTarget && !parsed.toStdout &&
                        !isRelPathUnderDisabledModulePrefix(relPath, discRoot?.let(disabledWithTestByRoot::get).orEmpty())
                val partitioned = partitions.any { it !is CfgSourcePartition.Core && it !is CfgSourcePartition.UnsupportedTarget }
                val unsupported =
                    partitions.all { it is CfgSourcePartition.UnsupportedTarget } ||
                        (!partitioned && isUnsupportedTargetRustRelPath(relPath, baseCfgProfile))
                if (unsupported && isTestSourcePath(ent.inputPath, null)) {
                    val crateCfg =
                        readExistingOrNull(ent.inputPath)
                            ?.let(::recognizeRustOrNull)
                            ?.file
                            ?.attrs
                            ?.let(::cargoHarnessCfgText)
                    report("SKIP ${ent.inputPath}: no supported target satisfies ${crateCfg ?: "its cfg"}")
                }
                when {
                    unsupported -> true
                    testOnly -> {
                        cfgTestOnlyEntryPaths += ent.inputPath
                        false
                    }
                    partitioned -> false
                    else -> disabledInMain
                }
            }
        } else {
            discovered
        }
    val appendLeafStemSubpackage = dirOutputMode && (parsed.recursive || isProjectRootTarget)

    var resolvedProjectNamespaceForCatalog: String? = normalizePackageOption(parsed.packageOverride)
    val isBatchOutput = dirOutputMode
    val batchOutputRoot =
        if (dirOutputMode) {
            parsed.outputTarget?.replace('\\', '/')?.trimEnd('/')
        } else {
            null
        }
    // The C a crate ships beside its Rust goes into the port with it. It is read before anything is translated,
    // so a binding to a function that C defines is written as a call to it.
    val crateNativeSources =
        if (isProjectRootTarget && parsed.recursive && !parsed.dryRun && !parsed.toStdout) {
            parsed.inputs
                .mapNotNull { findCrateRootOnDisk(it)?.toString() }
                .distinct()
                .map { readCrateNativeSourcesFromDisk(KmPath(it)) }
        } else {
            emptyList()
        }
    TranslationSession.crateNativeSymbols = crateNativeSources.flatMapTo(hashSetOf()) { it.symbolNames }
    TranslationSession.isNamedByCrateC = { symbol -> crateNativeSources.any { it.namesInC(symbol) } }
    // With the C of more than one crate in hand, a name has no one reading: it is then called wherever it is bound.
    TranslationSession.crateNativeNameConditions =
        crateNativeSources.singleOrNull { it.isWritable }?.nameConditions.orEmpty()
    TranslationSession.crateNativeAddonSources =
        crateNativeSources
            .filter { it.isWritable }
            .flatMap { it.plan.compiledSources }
            .distinct()
            .map { "$CRATE_NATIVE_SOURCE_FOLDER/$it" }
    TranslationSession.crateNativeAddonIncludeDir = CRATE_NATIVE_SOURCE_FOLDER.takeIf { TranslationSession.crateNativeAddonSources.isNotEmpty() }
    TranslationSession.crateNativeAddonObjects =
        crateNativeSources
            .filter { it.isWritable }
            .flatMap { it.plan.prebuiltObjects }
            .mapNotNull { prebuilt -> napiPlatformOf(prebuilt.target)?.let { it to "$CRATE_NATIVE_SOURCE_FOLDER/${prebuilt.destination}" } }
            .groupBy({ it.first }, { it.second })
            .map { (platform, paths) -> NapiPrebuiltObjects(os = platform.first, arch = platform.second, paths = paths.sorted()) }
    val cachedMetadataByKey = mutableMapOf<String, CrateRawAbiMetadata>()
    val cachedPathDependencyAbisByKey = mutableMapOf<String, Lazy<RustPathDependencyAbi>>()
    val cachedExternalAbis = mutableMapOf<Triple<String, Map<String, String>, CfgTargetProfile>, ExternalCrateAbiMetadata>()
    val artifactWriter =
        CliArtifactWriter(
            parsed = parsed,
            batchOutputRoot = batchOutputRoot,
            readExistingOrNull = readExistingOrNull,
            write = write,
            writeForce = writeForce,
            exists = exists,
            listKtFilesInDir = listKtFilesInDir,
            listKotlinFilesRecursively = listKotlinFilesRecursively,
            deleteKt = deleteKt,
            report = report,
        )
    val batchFailures = mutableListOf<String>()

    fun obtainCrateMetadata(
        entry: DiscoveredRustInput,
        metadataRoot: String?,
        rawAbi: Boolean,
        finalStructs: Boolean,
        cfgProfile: CfgTargetProfile,
        added: Map<String, String> = emptyMap(),
    ): CrateRawAbiMetadata {
        val moduleSources = metadataRoot?.let(partitionPlansByRoot::get)?.moduleSourcesForProfile(cfgProfile).orEmpty()
        val entryRel =
            if (entry.relativeDir.isEmpty()) entry.moduleFileName else "${entry.relativeDir}/${entry.moduleFileName}"
        val includeUnsupportedTargets =
            metadataRoot != null && isUnsupportedTargetRustRelPath(entryRel, cfgProfile)
        val includeDisabledArchTargets =
            metadataRoot != null && isDisabledPointerWidthOrArchRelPath(entryRel, cfgProfile)
        val metaKey =
            "${metadataRoot ?: entry.inputPath}|$rawAbi|$finalStructs|$cfgProfile|$moduleSources|$includeUnsupportedTargets|$includeDisabledArchTargets|$added"
        cachedMetadataByKey[metaKey]?.let { return it }
        val prevCfg = TranslationSession.cfgTargetProfile
        val prevRaw = TranslationSession.rawAbiMode
        val prevFinal = TranslationSession.finalStructs
        val prevModuleSources = TranslationSession.crateModuleSources
        TranslationSession.cfgTargetProfile = cfgProfile
        TranslationSession.rawAbiMode = rawAbi
        TranslationSession.finalStructs = finalStructs
        TranslationSession.crateModuleSources = moduleSources
        TranslationSession.addedCrateSources = added
        val resolved =
            try {
                val metadata = resolveCrateRawAbiMetadata(entry.inputPath, metadataRoot, rawAbi, true)
                metadataRoot?.let(partitionPlansByRoot::get)?.let { plan ->
                    metadata
                        .withVisibleCrossFileTraitImpls(plan, cfgProfile)
                        .withMembersAddedTo(baseCfgProfile.forPartition(CfgSourcePartition.Core, plan.allPartitionedFeatures))
                } ?: metadata
            } finally {
                TranslationSession.cfgTargetProfile = prevCfg
                TranslationSession.rawAbiMode = prevRaw
                TranslationSession.finalStructs = prevFinal
                TranslationSession.crateModuleSources = prevModuleSources
                TranslationSession.addedCrateSources = emptyMap()
            }
        if (metadataRoot != null) {
            cachedMetadataByKey[metaKey] = resolved
        }
        return resolved
    }

    data class PlannedEntryOutput(
        val entry: DiscoveredRustInput,
        val outputPath: String?,
        val modRootOutDir: String?,
        val effectiveKotlinOutRoot: String?,
        val sharedInlineFiles: Set<String>,
        val crateMetadata: CrateRawAbiMetadata,
        val probeProps: RustKotlinProperties?,
        val rawAbiMode: Boolean,
        val finalStructs: Boolean,
        val entryDirective: String,
        val entryPartition: CfgSourcePartition,
        val entryCfgProfile: CfgTargetProfile,
        val cfgDispatcher: CfgModuleDispatcher?,
    )

    fun planDiscoveredEntry(entry: DiscoveredRustInput, entryPartition: CfgSourcePartition): PlannedEntryOutput {
        val rustFileName = entry.moduleFileName
        val isModRoot = isRustModuleRootFileName(rustFileName)
        val isTestEntry =
            entry.inputPath in cfgTestOnlyEntryPaths ||
                isTestSourcePath(entry.inputPath, parsed.classicOutputPath ?: parsed.outputTarget)
        val probeProps =
            resolveRustKotlinProperties(parsed.classicOutputPath ?: parsed.outputTarget)
                ?: resolveRustKotlinProperties(entry.inputPath)
        val rawAbiMode = probeProps?.rawAbi == true
        val finalStructs = probeProps?.finalStructs == true
        val entryDirective =
            when {
                isTestEntry -> "tests"
                isModRoot -> "none"
                else -> "source"
            }
        val partitionPlan = entry.discoveryRoot?.let { partitionPlansByRoot[it] }
        val baseEntryCfgProfile =
            if (isTestEntry) testEnabledBaseProfile else baseCfgProfile
        val entryCfgProfile =
            if (partitionPlan != null) {
                baseEntryCfgProfile.forPartition(entryPartition, partitionPlan.allPartitionedFeatures)
            } else {
                baseEntryCfgProfile
            }
        val metadataRoot = entry.discoveryRoot
        val crateMetadata =
            if (metadataRoot != null || rawAbiMode || finalStructs || dirOutputMode) {
                obtainCrateMetadata(entry, metadataRoot, rawAbiMode, finalStructs, entryCfgProfile)
            } else {
                CrateRawAbiMetadata()
            }
        val sharedInlineFiles = crateMetadata.sharedInlineModuleRelFiles

        val subcrateName = extractTmpSubcrateName(entry.inputPath, probeProps?.crateNamespaces?.keys.orEmpty())
        val subcrateNs =
            subcrateName?.let { sub ->
                val subKey = rustModuleIdentToKotlin(sub.replace('-', '_'))
                probeProps?.crateNamespaces?.get(subKey)
                    ?: probeProps
                        ?.projectGroup
                        ?.trim()
                        ?.removeSuffix(".")
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { "$it.$subKey" }
            }
        val prelimBaseNamespace =
            normalizePackageOption(parsed.packageOverride)
                ?: subcrateNs
                ?: probeProps?.projectNamespace

        val effectiveKotlinOutRoot =
            computeEffectiveKotlinOutRoot(
                parsed = parsed,
                isProjectRootTarget = isProjectRootTarget,
                resolvedBaseNamespace = prelimBaseNamespace,
                portLintDirective = entryDirective,
                partition = entryPartition,
                isBenchmark = entry.isCargoBenchmark(),
            )
        val modRootOutDir =
            if (isModRoot) {
                computeModuleRootOutputDirectory(entry, parsed, effectiveKotlinOutRoot, appendLeafStemSubpackage, sharedInlineFiles)
            } else {
                null
            }
        val outputPath =
            if (isModRoot) {
                modRootOutDir?.let { if (it.isEmpty()) "ModuleRoot.kt" else "$it/ModuleRoot.kt" }
            } else {
                computeBatchOutputPath(entry, parsed, effectiveKotlinOutRoot, appendLeafStemSubpackage, sharedInlineFiles)
            }
        val cfgDispatcher = cfgDispatchersByInputPath[entry.inputPath]
        return PlannedEntryOutput(
            entry = entry,
            outputPath = outputPath,
            modRootOutDir = modRootOutDir,
            effectiveKotlinOutRoot = effectiveKotlinOutRoot,
            sharedInlineFiles = sharedInlineFiles,
            crateMetadata = crateMetadata,
            probeProps = probeProps,
            rawAbiMode = rawAbiMode,
            finalStructs = finalStructs,
            entryDirective = entryDirective,
            entryPartition = entryPartition,
            entryCfgProfile = entryCfgProfile,
            cfgDispatcher = cfgDispatcher,
        )
    }

    val initialPlans =
        filteredDiscovered.flatMap { entry ->
            moduleRoutesForEntry(entry).mapNotNull { (moduleEntry, partition) ->
                if (partition is CfgSourcePartition.UnsupportedTarget) null else planDiscoveredEntry(moduleEntry, partition)
            }
        }
    val plannedEntries =
        if (!parsed.toStdout && initialPlans.size > 1) {
            fun PlannedEntryOutput.isModuleRootEntry(): Boolean =
                isRustModuleRootFileName(entry.moduleFileName)

            val nonModPlans = initialPlans.filterNot { it.isModuleRootEntry() }
            val collidingRoots =
                nonModPlans
                    .mapNotNull { plan -> plan.outputPath?.let { path -> path.replace('\\', '/') to plan.entry.discoveryRoot } }
                    .groupBy { it.first }
                    .values
                    .filter { it.size > 1 }
                    .flatMap { group -> group.mapNotNull { it.second } }
                    .toSet()
            val disambiguated =
                if (collidingRoots.size > 1) {
                    val segByRoot = computeDistinguishingRootSegments(collidingRoots)
                    initialPlans.map { plan ->
                        val extraPrefix = plan.entry.discoveryRoot?.let { segByRoot[it] }
                        if (extraPrefix.isNullOrEmpty()) {
                            plan
                        } else {
                            val updatedRel =
                                if (plan.entry.relativeDir.isEmpty()) extraPrefix else "$extraPrefix/${plan.entry.relativeDir}"
                            val updatedEntry = plan.entry.copy(relativeDir = updatedRel)
                            val updatedShared =
                                plan.sharedInlineFiles
                                    .mapTo(linkedSetOf()) { rel -> if (rel.isEmpty()) extraPrefix else "$extraPrefix/$rel" }
                            planDiscoveredEntry(updatedEntry, plan.entryPartition).copy(
                                sharedInlineFiles = updatedShared,
                                crateMetadata = plan.crateMetadata,
                            )
                        }
                    }
                } else {
                    initialPlans
                }
            val dupes =
                disambiguated
                    .filterNot { it.isModuleRootEntry() }
                    .mapNotNull { plan -> plan.outputPath?.let { it.replace('\\', '/') to plan.entry.inputPath } }
                    .groupBy { it.first }
                    .filterValues { it.size > 1 }
            if (dupes.isNotEmpty()) {
                val desc =
                    dupes.entries.joinToString("\n") { (dest, sources) ->
                        "  $dest <- ${sources.joinToString(", ") { it.second }}"
                    }
                throw IllegalStateException("Duplicate output destination(s) in batch translation:\n$desc")
            }
            disambiguated
        } else {
            initialPlans
        }

    fun constantModule(plan: PlannedEntryOutput) =
        CfgConstantModule(
            path = plan.entry.inputPath,
            subpackage = computeEffectiveRelativePackageSegments(plan.entry, appendLeafStemSubpackage, plan.sharedInlineFiles).joinToString("."),
            partition = plan.entryPartition,
            profile = plan.entryCfgProfile,
        )

    val constantReexportsByRoot =
        if (enableCfgPartitioning) {
            plannedEntries
                .filter { it.entryDirective != "tests" && !it.entry.isCargoBenchmark() }
                .groupBy { it.entry.discoveryRoot }
                .mapNotNull { (root, entries) ->
                    if (root == null) return@mapNotNull null
                    val plansByModule = entries.associateBy(::constantModule)
                    val reexports =
                        planCfgConstantReexports(
                            modules = plansByModule.keys.toList(),
                            readModule = { module, _ ->
                                recognizeRustOrNull(read(module.path))?.let { recognized ->
                                    val expanded =
                                        expandFileMacroRules(
                                            recognized.file,
                                            resolveCrateMacroSources(module.path),
                                            resolveCrateExportSources(module.path),
                                        ).file
                                    flattenPrivateDefinitionInlineMods(expanded)
                                }
                            },
                            crateMetadata = { module, profile ->
                                val entry = plansByModule.getValue(module)
                                obtainCrateMetadata(entry.entry, root, entry.rawAbiMode, entry.finalStructs, profile)
                            },
                        )
                    (root to reexports).takeIf { reexports.declarations.isNotEmpty() }
                }.toMap()
        } else {
            emptyMap()
        }

    val batchSiblingSubpkgLeavesByRoot = linkedMapOf<String, MutableMap<String, String>>()
    val batchSiblingFlatModulesByRoot = linkedMapOf<String, MutableSet<String>>()
    val dispatcherExportsByRoot = linkedMapOf<String, MutableList<Triple<String, String, String>>>()
    val dispatcherCompanionExtsByRoot = linkedMapOf<String, MutableMap<String, MutableList<String>>>()
    for ((discRoot, preExports) in preScannedDispatcherExportsByRoot) {
        dispatcherExportsByRoot.getOrPut(discRoot) { mutableListOf() }.addAll(preExports)
    }
    for ((discRoot, preExts) in preScannedDispatcherCompanionExtsByRoot) {
        val target = dispatcherCompanionExtsByRoot.getOrPut(discRoot) { linkedMapOf() }
        for ((k, subpkgs) in preExts) {
            val dest = target.getOrPut(k) { mutableListOf() }
            for (subpkg in subpkgs) {
                if (subpkg !in dest) dest += subpkg
            }
        }
    }
    for (plan in plannedEntries) {
        val ent = plan.entry
        val discRoot = ent.discoveryRoot ?: continue
        val fileName = ent.moduleFileName
        val segs = computeEffectiveRelativePackageSegments(ent, appendLeafStemSubpackage, plan.sharedInlineFiles)
        plan.cfgDispatcher?.let { dispatcher ->
            val subpkg = segs.joinToString(".")
            val exports = dispatcherExportsByRoot.getOrPut(discRoot) { mutableListOf() }
            for (type in dispatcher.types) {
                val raw = type.alias ?: type.segments.last()
                exports += Triple(subpkg, raw, rustTypeIdentToKotlin(raw))
            }
            for (constant in dispatcher.constants.keys) {
                val raw = constant.alias ?: constant.segments.last()
                exports += Triple(subpkg, raw, rustConstIdentToKotlin(raw))
            }
            for (raw in dispatcher.functions) {
                exports += Triple(subpkg, raw, rustFunctionIdentToKotlin(raw))
            }
            for (ext in dispatcher.forwardedExtensionMethods) {
                val ownerKt = rustTypeIdentToKotlin(ext.ownerType)
                val ktFn =
                    rustFunctionIdentToKotlin(
                        ext.member.method.sig
                            .cleanFnName(),
                    )
                dispatcherCompanionExtsByRoot
                    .getOrPut(discRoot) { linkedMapOf() }
                    .getOrPut("$ownerKt.$ktFn") { mutableListOf() }
                    .let { list -> if (subpkg !in list) list += subpkg }
            }
            for (type in dispatcher.types) {
                val rawType = type.segments.last()
                val ownerKt = rustTypeIdentToKotlin(type.alias ?: rawType)
                for (variant in dispatcher.typeApis[rawType]?.unitEnumVariants.orEmpty()) {
                    dispatcherCompanionExtsByRoot
                        .getOrPut(discRoot) { linkedMapOf() }
                        .getOrPut("$ownerKt.$variant") { mutableListOf() }
                        .let { list -> if (subpkg !in list) list += subpkg }
                }
            }
        }
        if (isRustModuleRootFileName(fileName)) continue
        val rawStem = fileName.removeSuffix(".rs")
        if (rawStem.isEmpty()) continue
        if (segs.isNotEmpty()) {
            val subpkg = segs.joinToString(".")
            batchSiblingSubpkgLeavesByRoot
                .getOrPut(discRoot) { linkedMapOf() }
                .putIfAbsentCompat(subpkg, rawStem)
            if (segs.size == 1) {
                batchSiblingFlatModulesByRoot.getOrPut(discRoot) { linkedSetOf() } += rawStem
            }
        }
    }

    fun translateEntryInSession(plan: PlannedEntryOutput) {
        val entry = plan.entry
        val rustFileName = entry.moduleFileName
        val isModRoot = isRustModuleRootFileName(rustFileName)
        val probeProps = plan.probeProps
        val rawAbiMode = plan.rawAbiMode
        val finalStructs = plan.finalStructs
        val entryDirective = plan.entryDirective
        val entryPartition = plan.entryPartition
        val entryCfgProfile = plan.entryCfgProfile
        val metadataRoot = entry.discoveryRoot
        val crateMetadata = plan.crateMetadata
        val sharedInlineFiles = plan.sharedInlineFiles
        val modRootOutDir = plan.modRootOutDir
        val outputPath = plan.outputPath

        val source = read(entry.inputPath)
        val inferredHeader =
            inferFileHeaderContextWithResolvers(
                inputPath = entry.inputPath,
                outputPath = outputPath,
                rustKotlinProperties = probeProps,
                fallbackSourceRoot = entry.discoveryRoot,
                portLintDirective = entryDirective,
                resolveRustKotlinProperties = resolveRustKotlinProperties,
                resolvePackageProperties = resolvePackageProperties,
                resolveCrateMacroSources = resolveCrateMacroSources,
                resolveCrateFlatFileModules = resolveCrateFlatFileModules,
                resolveCrateExportSources = resolveCrateExportSources,
            )

        val inferredGroupFromPkgOverride =
            parsed.packageOverride
                ?.trim()
                ?.removeSuffix(".")
                ?.takeIf { '.' in it }
                ?.substringBeforeLast('.')
                ?.takeIf { it.isNotEmpty() }
        val finalGroup = inferredHeader.projectGroup ?: inferredGroupFromPkgOverride
        val finalNamespace =
            parsed.packageOverride
                ?.trim()
                ?.removeSuffix(".")
                ?.takeIf { it.isNotEmpty() }
                ?: inferredHeader.projectNamespace
        val rootCatalogNamespace = inferredHeader.rootProjectNamespace ?: finalNamespace
        if (resolvedProjectNamespaceForCatalog == null && rootCatalogNamespace != null) {
            resolvedProjectNamespaceForCatalog = rootCatalogNamespace
        }
        val effectiveSegs = computeEffectiveRelativePackageSegments(entry, appendLeafStemSubpackage, sharedInlineFiles)
        val finalPackage =
            when {
                parsed.packageOverride != null -> {
                    if (outputPath != null && !isProjectRootTarget) {
                        inferKotlinPackageName(outputPath)
                            ?: run {
                                val basePkg = parsed.packageOverride.trim().removeSuffix(".")
                                val subPkg = effectiveSegs.joinToString(".")
                                if (subPkg.isEmpty()) basePkg else "$basePkg.$subPkg"
                            }
                    } else if (dirOutputMode || parsed.recursive || isModRoot) {
                        val basePkg = parsed.packageOverride.trim().removeSuffix(".")
                        val subPkg = effectiveSegs.joinToString(".")
                        if (subPkg.isEmpty()) basePkg else "$basePkg.$subPkg"
                    } else {
                        parsed.packageOverride.trim().removeSuffix(".")
                    }
                }
                inferredHeader.packageName != null -> {
                    val hasExplicitOutputOrFolderPkg =
                        (outputPath != null && inferKotlinPackageName(outputPath) != null) ||
                            resolvePackageProperties(outputPath)?.packageName != null ||
                            resolvePackageProperties(entry.inputPath)?.packageName != null
                    if (effectiveSegs.isNotEmpty() &&
                        finalNamespace != null &&
                        (
                            inferredHeader.packageName == finalNamespace ||
                                (appendLeafStemSubpackage && !hasExplicitOutputOrFolderPkg)
                        )
                    ) {
                        val basePkg = finalNamespace.trim().removeSuffix(".")
                        "$basePkg.${effectiveSegs.joinToString(".")}"
                    } else {
                        inferredHeader.packageName
                    }
                }
                finalNamespace != null -> {
                    val basePkg = finalNamespace.trim().removeSuffix(".")
                    val subPkg = effectiveSegs.joinToString(".")
                    if (subPkg.isEmpty()) basePkg else "$basePkg.$subPkg"
                }
                else -> null
            }

        val cargoDiscovery =
            if (isRustLangSelfProject(finalNamespace, null)) {
                CargoDependencyDiscoveryResult()
            } else {
                discoverCargoDependenciesFromDisk(
                    anchorPath = metadataRoot ?: entry.inputPath,
                )
            }
        artifactWriter.registerCargoDiscovery(cargoDiscovery)
        val siblingLibrary =
            if (finalNamespace != null && !isRustLangSelfProject(finalNamespace, null)) {
                findSiblingCargoLibrary(entry.inputPath, readExistingOrNull)
            } else {
                null
            }
        val siblingLibraryAliases =
            siblingLibrary
                ?.let { setOf(it.libraryCrateAlias, rustModuleIdentToKotlin(it.libraryCrateAlias)) }
                .orEmpty()
        val siblingLibraryNamespaces =
            if (siblingLibrary != null && finalNamespace != null) {
                siblingLibraryAliases.associateWith { finalNamespace }
            } else {
                emptyMap()
            }
        val mergedCrateNamespaces = cargoDiscovery.crateNamespaces + inferredHeader.crateNamespaces + siblingLibraryNamespaces
        val siblingLibraryMacroSources =
            siblingLibrary
                ?.let { lib ->
                    listOfNotNull(readExistingOrNull(lib.libraryEntryPath)) + resolveCrateExportSources(lib.libraryEntryPath)
                }.orEmpty()
        val mergedMacroProviderSources =
            if (siblingLibrary == null || siblingLibraryMacroSources.isEmpty()) {
                inferredHeader.crateMacroProviderSources
            } else {
                inferredHeader.crateMacroProviderSources + (siblingLibrary.libraryCrateAlias to siblingLibraryMacroSources)
            }
        val pathDependenciesByNamespace =
            cargoDiscovery.rustPathDependencies
                .mapNotNull { dependency ->
                    val namespace =
                        listOf(dependency.rustAlias, dependency.packageName)
                            .firstNotNullOfOrNull { name ->
                                mergedCrateNamespaces[name] ?: mergedCrateNamespaces[rustModuleIdentToKotlin(name.replace('-', '_'))]
                            }
                    namespace?.let { it to dependency }
                }.groupBy({ it.first }, { it.second })
                .mapNotNull { (namespace, dependencies) ->
                    dependencies.distinctBy { it.sourceRoot }.singleOrNull()?.let { namespace to it }
                }.toMap()

        fun rustDependencyAbi(dependency: ResolvedRustPathDependency, profile: CfgTargetProfile): () -> RustPathDependencyAbi {
            // Cargo compiles a test target's dependencies as normal library targets.
            val dependencyProfile =
                profile.copy(
                    enabledCfgFlags = profile.enabledCfgFlags - "test",
                    disabledCfgFlags = profile.disabledCfgFlags + "test",
                )
            val key = "${dependency.sourceRoot}|$rawAbiMode|$finalStructs|$dependencyProfile"
            val provider =
                cachedPathDependencyAbisByKey.getOrPut(key) {
                    lazy {
                        obtainCrateMetadata(
                            entry.copy(inputPath = dependency.libInputPath),
                            dependency.sourceRoot,
                            rawAbiMode,
                            finalStructs,
                            dependencyProfile,
                        ).rustPathDependencyAbi()
                    }
                }
            return { provider.value }
        }

        fun rustPathDependencyAbis(profile: CfgTargetProfile): Map<String, () -> RustPathDependencyAbi> =
            pathDependenciesByNamespace.mapValues { (_, dependency) -> rustDependencyAbi(dependency, profile) }

        val stdNamespace = CoreIntrinsicLowering.resolveStdNamespace(inferredHeader.copy(crateNamespaces = mergedCrateNamespaces))
        val workspaceRustStd =
            if (finalNamespace == stdNamespace || stdNamespace in pathDependenciesByNamespace) {
                null
            } else {
                cargoDiscovery.resolveWorkspaceRustStdDependency(stdNamespace)
            }
        fun rustStdStaticTraitAbi(profile: CfgTargetProfile): (() -> RustPathDependencyAbi)? =
            workspaceRustStd?.let { rustDependencyAbi(it, profile) }

        fun externalCrateAbi(profile: CfgTargetProfile): ExternalCrateAbiMetadata {
            val anchor = metadataRoot ?: entry.inputPath
            val baseAbi =
                cachedExternalAbis.getOrPut(Triple(anchor, mergedCrateNamespaces, profile)) {
                    discoverExternalCrateAbiFromDisk(anchor, mergedCrateNamespaces, profile)
                }
            if (siblingLibrary == null || finalNamespace == null) return baseAbi
            val libRoot = siblingLibrary.libraryEntryPath.substringBeforeLast('/', missingDelimiterValue = siblingLibrary.manifestRoot)
            val libraryProfile =
                profile.copy(
                    enabledCfgFlags = profile.enabledCfgFlags - "test",
                    disabledCfgFlags = profile.disabledCfgFlags + "test",
                )
            val libraryInput = DiscoveredRustInput(siblingLibrary.libraryEntryPath, "", libRoot)
            val librarySymbols =
                obtainCrateMetadata(libraryInput, libRoot, rawAbiMode, finalStructs, libraryProfile)
                    .symbolSubpackages
                    .mapValues { (_, packages) ->
                        packages.map { path -> if (path.isEmpty()) finalNamespace else "$finalNamespace.$path" }
                    }
            return baseAbi.copy(symbolPackages = baseAbi.symbolPackages + siblingLibraryAliases.associateWith { librarySymbols })
        }
        crateMetadata.crateInference.dependencies = externalCrateAbi(entryCfgProfile).declarations

        val mergedSubpkgRawLeafNames =
            (metadataRoot?.let { batchSiblingSubpkgLeavesByRoot[it] }.orEmpty()) + crateMetadata.subpackageRawLeafNames
        val mergedFlatFileModules =
            (inferredHeader.crateFlatFileModules + metadataRoot?.let { batchSiblingFlatModulesByRoot[it] }.orEmpty()).distinct()
        val mergedSelfCrateAliases = (crateMetadata.selfCrateAliases + cargoDiscovery.localWorkspaceCrateAliases) - siblingLibraryAliases
        val dispatcherExports = metadataRoot?.let(dispatcherExportsByRoot::get).orEmpty()

        // A dispatcher export is a declaration in its own package in common code.
        // Expanding the Rust reexport here would bind callers to one platform's representation.
        fun dispatcherSymbolSubpackages(metadata: CrateRawAbiMetadata): Map<String, List<String>> =
            if (dispatcherExports.isEmpty()) {
                metadata.symbolSubpackages
            } else {
                metadata.symbolSubpackages.toMutableMap().apply {
                    for ((subpkg, _, name) in dispatcherExports) {
                        val filtered =
                            get(name)
                                .orEmpty()
                                .filterNot { it == subpkg || (subpkg.isNotEmpty() && it.startsWith("$subpkg.")) }
                        put(name, listOf(subpkg) + filtered)
                    }
                }
            }
        val dispatcherReexports =
            dispatcherExports.mapTo(hashSetOf()) { (subpkg, name, _) ->
                if (subpkg.isEmpty()) name else "$subpkg.$name"
            }
        val dispatcherKotlinPaths =
            dispatcherExports.associate { (subpkg, name, kotlinName) ->
                if (subpkg.isEmpty()) name to kotlinName else "$subpkg.$name" to "$subpkg.$kotlinName"
            }
        val dispatcherCompanionExts = metadataRoot?.let(dispatcherCompanionExtsByRoot::get).orEmpty()
        val constantReexports = metadataRoot?.let(constantReexportsByRoot::get)

        val headerContext =
            FileHeaderContext(
                portLintSourcePath = if (isModRoot) null else inferredHeader.portLintSourcePath,
                sourceFilePath = entry.inputPath,
                kotlinOutputPath = outputPath,
                packageName = finalPackage,
                projectGroup = finalGroup,
                projectNamespace = finalNamespace,
                crateNamespaces = mergedCrateNamespaces,
                projectFfiName = inferredHeader.projectFfiName,
                portLintDirective = entryDirective,
                crateMacroSources = inferredHeader.crateMacroSources,
                crateExportedMacroSources = inferredHeader.crateExportedMacroSources,
                crateMacroProviderSources = mergedMacroProviderSources,
                crateFlatFileModules = mergedFlatFileModules,
                crateSharedModuleFiles = crateMetadata.sharedInlineModuleRelFiles,
                crateRustPreludePath = crateMetadata.rustPreludePath,
                rawAbiMode = rawAbiMode,
                finalClasses = finalStructs,
                scalarChar = parsed.scalarChar,
                selfCrateAliases = mergedSelfCrateAliases,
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
                crateSymbolSubpackages = dispatcherSymbolSubpackages(crateMetadata),
                crateFlattenedInlineModules = crateMetadata.flattenedInlineModules,
                crateModuleUseAliases = crateMetadata.moduleUseAliases,
                crateSubpackageRawLeafNames = mergedSubpkgRawLeafNames,
                crateValueParamPackTemplates = crateMetadata.valueParamPackTemplates,
                crateValueReturnUnpackTemplates = crateMetadata.valueReturnUnpackTemplates,
                crateFnPtrInvokeTemplates = crateMetadata.fnPtrInvokeTemplates,
                crateFnParamNumericKinds = crateMetadata.fnParamNumericKinds,
                crateFnParamPointerKinds = crateMetadata.fnParamPointerKinds,
                crateFnParamSimpleTypes = crateMetadata.fnParamSimpleTypes,
                crateTraitDefaultlessAssocTypes = crateMetadata.traitDefaultlessAssocTypes,
                crateOwnerDefaultTypeArgs = crateMetadata.ownerDefaultTypeArgs,
                crateTraitResultMethods = crateMetadata.traitResultMethods,
                crateSelfParameterizedTraits = crateMetadata.selfParameterizedTraits,
                crateTraitSupertraits = crateMetadata.traitSupertraits,
                crateOverriddenTraitMethods = crateMetadata.overriddenTraitMethods,
                crateTraitAstRegistryKey = crateMetadata.traitAstRegistryKey,
                crateFnConstParamNames = crateMetadata.fnConstParamNames,
                crateFnConstArrayParamBindings = crateMetadata.fnConstArrayParamBindings,
                crateFnGenericLiftingSpecs = crateMetadata.fnGenericLiftingSpecs,
                crateCrossFileTraitImpls = crateMetadata.crossFileTraitImpls,
                cratePubUseReexports = crateMetadata.pubUseReexports - dispatcherReexports,
                cratePlatformDispatcherExports = dispatcherKotlinPaths + constantReexports?.visiblePaths.orEmpty(),
                cratePubUseGlobs = crateMetadata.pubUseGlobs,
                crateCompanionExtensionSubpackages =
                    if (dispatcherCompanionExts.isEmpty()) {
                        crateMetadata.companionExtensionSubpackages
                    } else {
                        buildMap {
                            putAll(crateMetadata.companionExtensionSubpackages)
                            for ((k, subpkgs) in dispatcherCompanionExts) {
                                val merged = (get(k).orEmpty() + subpkgs).distinct()
                                put(k, merged)
                            }
                        }
                    },
                crateTypeAliasTargetOwners = crateMetadata.typeAliasTargetOwners,
                crateAssocProjectingTypeAliases = crateMetadata.assocProjectingTypeAliases,
                crateUnitStructs = crateMetadata.unitStructs,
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
                cfgTargetProfile = entryCfgProfile,
                isBatchCrateOutput = isBatchOutput,
                currentRelativeSourceDir = entry.relativeDir.ifEmpty { null },
                testClassName =
                    if (entryDirective == "tests") {
                        if (isModRoot) {
                            computeModuleRootPascalName(entry, finalNamespace, isTestRoot = true)
                        } else {
                            val stem =
                                entry.inputPath
                                    .replace('\\', '/')
                                    .substringAfterLast('/')
                                    .substringBeforeLast('.')
                            KotlinNamingPolicy.Default.toTypeIdentifier(stem, allowRawAbi = false) + "Tests"
                        }
                    } else {
                        null
                    },
                rootProjectNamespace = inferredHeader.rootProjectNamespace,
                rustPathDependencyAbis = rustPathDependencyAbis(entryCfgProfile),
                rustStdStaticTraitAbi = rustStdStaticTraitAbi(entryCfgProfile),
            ).withExternalCrateAbi(externalCrateAbi(entryCfgProfile))

        val defaultFfiPascal =
            headerContext.projectFfiName
                ?: (headerContext.rootProjectNamespace ?: headerContext.projectNamespace)
                    ?.substringAfterLast('.')
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { KotlinNamingPolicy.Default.toTypeIdentifier(it, allowRawAbi = false) }

        fun emitConstantReexports() {
            val declarations = constantReexports?.declarations?.get(constantModule(plan)).orEmpty()
            if (declarations.isEmpty()) return
            val stem =
                if (isModRoot) {
                    computeModuleRootPascalName(entry, finalNamespace, isTestRoot = false)
                } else {
                    computeTargetKotlinFileName(rustFileName).removeSuffix(".kt")
                }
            val fileName = "${stem}ConstantReexports.kt"
            val actuals = declarations.flatMap { it.actuals }.distinctBy { it.partition }
            for (actual in listOf(null) + actuals) {
                val partition = actual?.partition ?: entryPartition
                val outRoot = requireNotNull(computeEffectiveKotlinOutRoot(parsed, true, finalPackage, "source", partition))
                val path = "$outRoot/$fileName"
                val renderHeader =
                    if (actual == null) {
                        headerContext.copy(kotlinOutputPath = path)
                    } else {
                        val metadata = obtainCrateMetadata(entry, metadataRoot, rawAbiMode, finalStructs, actual.profile)
                        headerContext.withCrateMetadata(metadata).withExternalCrateAbi(externalCrateAbi(actual.profile)).copy(
                            cfgTargetProfile = actual.profile,
                            kotlinOutputPath = path,
                        )
                    }
                val unit = renderCfgConstantReexports(declarations, renderHeader, actual?.partition)
                artifactWriter.emitRenderedUnit(
                    targetPath = path,
                    text = unit.text,
                    companionFiles = unit.companionFiles,
                    dryRunSummary = "${entry.inputPath} constant reexports -> $path; ${declarations.size} declarations",
                    stdoutHeader = "// --- $fileName ---",
                    partition = partition,
                )
            }
        }

        fun emitInlineTestsIfPresent() {
            if (parsed.toStdout || entryDirective == "tests") return
            val siblingTestDir = resolveSiblingTestDir(outputPath, entryPartition) ?: return
            val testStem = entry.moduleFileName.substringBeforeLast('.')
            val baseSuiteName =
                if (isModRoot) {
                    val modBase = computeModuleRootPascalName(entry, finalNamespace, isTestRoot = false)
                    "${modBase}InlineTests"
                } else {
                    KotlinNamingPolicy.Default.toTypeIdentifier(testStem, allowRawAbi = false) + "InlineTests"
                }
            fun emitSuite(planned: InlineRustTestPartition? = null) {
                val partition = planned?.partition
                val suiteName =
                    if (partition == null || partition.testRoot == entryPartition.testRoot) {
                        baseSuiteName
                    } else {
                        val sourceSet = partition.testRoot.substringAfterLast('/').removeSuffix("Test")
                        val suffix = KotlinNamingPolicy.Default.toTypeIdentifier(sourceSet, allowRawAbi = false)
                        baseSuiteName.removeSuffix("InlineTests") + suffix + "InlineTests"
                    }
                val testDir = resolveSiblingTestDir(outputPath, entryPartition, partition) ?: siblingTestDir
                val testPath = "$testDir/$suiteName.kt"
                if (testPath == outputPath) return
                val testProfile =
                    planned?.profile
                        ?: entryCfgProfile.copy(
                            enabledCfgFlags = entryCfgProfile.enabledCfgFlags + "test",
                            disabledCfgFlags = entryCfgProfile.disabledCfgFlags - "test",
                        )
                val testCrateMetadata =
                    if (metadataRoot != null || rawAbiMode || finalStructs || dirOutputMode) {
                        obtainCrateMetadata(entry, metadataRoot, rawAbiMode, finalStructs, testProfile)
                    } else {
                        crateMetadata
                    }
                val inlineHeader =
                    headerContext
                        .withCrateMetadata(testCrateMetadata)
                        .withExternalCrateAbi(externalCrateAbi(testProfile))
                        .copy(
                            rustPathDependencyAbis = rustPathDependencyAbis(testProfile),
                            rustStdStaticTraitAbi = rustStdStaticTraitAbi(testProfile),
                            selfCrateAliases = testCrateMetadata.selfCrateAliases + cargoDiscovery.localWorkspaceCrateAliases,
                            crateSymbolSubpackages = dispatcherSymbolSubpackages(testCrateMetadata),
                            crateFlattenedInlineModules = testCrateMetadata.flattenedInlineModules,
                            crateModuleUseAliases = testCrateMetadata.moduleUseAliases,
                            crateSubpackageRawLeafNames =
                                metadataRoot?.let { batchSiblingSubpkgLeavesByRoot[it] }.orEmpty() + testCrateMetadata.subpackageRawLeafNames,
                            cratePubUseReexports = testCrateMetadata.pubUseReexports - dispatcherReexports,
                            kotlinOutputPath = testPath,
                            cfgTargetProfile = testProfile,
                            testClassName = suiteName,
                        )
                val inlineTests =
                    if (planned != null) {
                        renderInlineRustTestPartition(planned, inlineHeader)
                    } else {
                        renderInlineRustTests(source, inlineHeader) ?: return
                    }
                inlineTests.diagnostics.forEach { report("SKIP ${entry.inputPath}: $it") }
                artifactWriter.emitRenderedUnit(
                    targetPath = testPath,
                    text = inlineTests.text,
                    companionFiles = inlineTests.companionFiles,
                    defaultFfiNamePascal = defaultFfiPascal,
                    dryRunSummary = "${entry.inputPath} inline tests -> $testPath",
                    writeSummary = "${entry.inputPath} inline tests -> $testPath; ${inlineTests.summary}",
                    partition = partition ?: entryPartition,
                )
            }

            if (enableCfgPartitioning) {
                val partitionedFeatures = metadataRoot?.let(partitionPlansByRoot::get)?.allPartitionedFeatures.orEmpty()
                val plans = planInlineRustTests(source, headerContext, entryPartition, partitionedFeatures, probeProps?.partitionDirs.orEmpty())
                val callbacks = TestCallbacks()
                TranslationSession.testCallbacks = callbacks
                // What the other source sets are compiled with comes first: its declarations are theirs too.
                plans.sortedByDescending { it.partition == entryPartition }.forEach { planned ->
                    callbacks.isShared = planned.partition == entryPartition
                    if (isBatchOutput) {
                        try {
                            emitSuite(planned)
                        } catch (e: Exception) {
                            val msg = e.message ?: e::class.simpleName ?: "inline test translation error"
                            batchFailures += "${entry.inputPath} (inline tests): $msg"
                            report("FAIL ${entry.inputPath} (inline tests): $msg")
                        }
                    } else {
                        emitSuite(planned)
                    }
                }
                TranslationSession.testCallbacks = null
            } else if (isBatchOutput) {
                try {
                    emitSuite()
                } catch (e: Exception) {
                    val msg = e.message ?: e::class.simpleName ?: "inline test translation error"
                    batchFailures += "${entry.inputPath} (inline tests): $msg"
                    report("FAIL ${entry.inputPath} (inline tests): $msg")
                }
            } else {
                emitSuite()
            }
        }

        // A test source that is planned and then writes nothing is named, with what in it has no Kotlin.
        fun reportTestSourceWithoutKotlin() {
            if (entryDirective != "tests" || !isBatchOutput || parsed.toStdout) return
            val file = recognizeRustOrNull(source)?.file ?: return
            val previous = TranslationSession.cfgTargetProfile
            TranslationSession.cfgTargetProfile = entryCfgProfile
            val reason =
                try {
                    val unexpanded = describeUnemittedSubstantiveItems(file, expandFileMacroRules(file, headerContext).file)
                    when {
                        isDocOnlyCfgAttribute(file.attrs) -> "${cargoHarnessCfgText(file.attrs)} is false there"
                        unexpanded.isNotEmpty() -> "its macro invocations (${unexpanded.joinToString(", ")}) have no Kotlin translation"
                        else -> return
                    }
                } finally {
                    TranslationSession.cfgTargetProfile = previous
                }
            report("SKIP ${entry.inputPath}: nothing is written to ${entryPartition.testRoot}; $reason")
        }

        // A test function of a written test source that its source set leaves out is named with its predicate.
        fun reportTestFunctionsLeftOut() {
            if (entryDirective != "tests" || !isBatchOutput || parsed.toStdout) return
            val file = recognizeRustOrNull(source)?.file ?: return
            val previous = TranslationSession.cfgTargetProfile
            TranslationSession.cfgTargetProfile = entryCfgProfile
            try {
                fun walk(items: List<Item>, path: List<String>, scope: List<Attribute>) {
                    for (item in items) {
                        val attributes = scope + item.attributes
                        val inline = (item as? Item.Mod)?.content as? ModContent.Inline
                        if (item is Item.Mod && inline != null) {
                            walk(inline.items, path + item.ident.toString().removePrefix("r#"), attributes)
                        } else if (item is Item.Fn &&
                            item.attrs.any { it.path().lastCleanIdent() == "test" } &&
                            isDocOnlyCfgAttribute(attributes)
                        ) {
                            val name =
                                (
                                    path +
                                        item.sig.ident
                                            .toString()
                                            .removePrefix("r#")
                                ).joinToString("::")
                            report(
                                "SKIP ${entry.inputPath}: test $name: ${cargoHarnessCfgText(attributes)} is false in ${entryPartition.testRoot}",
                            )
                        }
                    }
                }
                walk(expandFileMacroRules(file, headerContext).file.items, emptyList(), emptyList())
            } finally {
                TranslationSession.cfgTargetProfile = previous
            }
        }

        fun headerFor(profile: CfgTargetProfile, path: String): FileHeaderContext {
            val metadata = obtainCrateMetadata(entry, metadataRoot, rawAbiMode, finalStructs, profile)
            return headerContext
                .withCrateMetadata(metadata)
                .withExternalCrateAbi(externalCrateAbi(profile))
                .copy(
                    cfgTargetProfile = profile,
                    kotlinOutputPath = path,
                    rustPathDependencyAbis = rustPathDependencyAbis(profile),
                    rustStdStaticTraitAbi = rustStdStaticTraitAbi(profile),
                    selfCrateAliases = metadata.selfCrateAliases + cargoDiscovery.localWorkspaceCrateAliases,
                    crateSymbolSubpackages = dispatcherSymbolSubpackages(metadata),
                    crateSubpackageRawLeafNames =
                        metadataRoot?.let { batchSiblingSubpkgLeavesByRoot[it] }.orEmpty() + metadata.subpackageRawLeafNames,
                    cratePubUseReexports = metadata.pubUseReexports - dispatcherReexports,
                )
        }

        /**
         * Writes a file whose items Rust compiles in different ways for the targets it is written for: each such item goes
         * to the source sets of the targets that compile it alike.
         */
        val modulePascalName = if (isModRoot) computeModuleRootPascalName(entry, finalNamespace, isTestRoot = entryDirective == "tests") else null

        /** Renders the part of the source that [emission] writes, whose file [header] names. */
        fun renderPart(emission: PartialEmission, header: FileHeaderContext): List<ModuleRootChunkTranslation> {
            TranslationSession.partialEmission = emission
            try {
                if (modulePascalName != null) return translateModuleRootIntoFocusedChunks(source, modulePascalName, header)
                val unit = renderSingleKotlinFile(source, header)
                unit.diagnostics.forEach(report)
                val name = requireNotNull(header.kotlinOutputPath).substringAfterLast('/')
                return listOf(ModuleRootChunkTranslation(name, unit.text, 1, unit.companionFiles))
            } finally {
                TranslationSession.partialEmission = null
            }
        }

        fun emitPart(chunks: List<ModuleRootChunkTranslation>, directory: String, partition: CfgSourcePartition) {
            for (chunk in chunks) {
                // A native target is always compiled for one architecture, so the portable code has none to be bound for.
                val companionFiles = chunk.companionFiles.filterNot { partition == portableTargetPartition() && it.kind.isNativeOnly }
                if (!hasEmittedKotlinDeclarations(chunk.text) && companionFiles.isEmpty()) continue
                val path = "$directory/${chunk.fileName}"
                artifactWriter.emitRenderedUnit(
                    targetPath = path,
                    text = chunk.text,
                    companionFiles = companionFiles,
                    defaultFfiNamePascal = defaultFfiPascal,
                    dryRunSummary = "${entry.inputPath} -> $path; ${chunk.itemCount} items translated",
                    partition = partition,
                )
            }
        }

        /** The chunks of a module root in files of their own, beside those of the other parts. Other files are named already. */
        fun List<ModuleRootChunkTranslation>.named(suffix: String): List<ModuleRootChunkTranslation> =
            if (modulePascalName == null) this else map { it.copy(fileName = it.fileName.removeSuffix(".kt") + suffix + ".kt") }

        fun pathIn(partition: CfgSourcePartition, commonPath: String, suffix: String): String {
            val stem = modulePascalName ?: commonPath.substringAfterLast('/').removeSuffix(".kt")
            return "${commonPath.replace(entryPartition.mainRoot, partition.mainRoot).substringBeforeLast('/')}/$stem$suffix.kt"
        }

        /** Writes what this file of common code has only where a Cargo feature is on to the source set of the feature. */
        fun emitForFeatures() {
            val commonPath = outputPath ?: return
            val features = metadataRoot?.let(partitionPlansByRoot::get)?.allPartitionedFeatures.orEmpty()
            if (entryPartition != CfgSourcePartition.Core ||
                entryDirective == "tests" ||
                entryPartition.mainRoot !in commonPath ||
                parsed.toStdout ||
                features.isEmpty() ||
                "feature" !in source
            ) {
                return
            }
            val file = recognizeRustOrNull(source)?.file ?: return
            val directories = probeProps?.partitionDirs.orEmpty()
            for (partition in featurePartitionsOf(file, directories)) {
                val profile = baseCfgProfile.forPartition(partition, features)
                val (items, added) =
                    FeatureItems.of(partition, entryCfgProfile, profile, directories) { expandFileMacroRules(file, headerContext).file } ?: continue
                val suffix = partitionSlugToCamelCase(partition.name).replaceFirstChar(Char::uppercase)
                val path = pathIn(partition, commonPath, suffix)
                val chunks = renderPart(PartialEmission(items, emptySet(), added), headerFor(profile, path))
                emitPart(chunks.named(suffix), path.substringBeforeLast('/'), partition)
            }
        }

        fun emitForArchitectures(): Boolean {
            val commonPath = outputPath
            val target = ArchitectureTarget.all.find(entryPartition)?.takeIf { it.parts.isNotEmpty() }
            if (!enableCfgPartitioning ||
                target == null ||
                entryDirective == "tests" ||
                plan.cfgDispatcher != null ||
                commonPath == null ||
                entryPartition.mainRoot !in commonPath ||
                parsed.toStdout ||
                (if (entryPartition == CfgSourcePartition.Core) "target_arch" !in source else SYSTEM_PREDICATES.none { it in source })
            ) {
                return false
            }
            val file = recognizeRustOrNull(source)?.file ?: return false
            val (items, top) = divideByArchitecture(target, entryCfgProfile) { expandFileMacroRules(file, headerContext).file } ?: return false

            fun render(level: ArchitectureDivision, emission: PartialEmission): List<ModuleRootChunkTranslation> =
                renderPart(
                    emission,
                    headerFor(level.profile, if (level === top) commonPath else pathIn(level.target.partitions.first(), commonPath, level.suffix)),
                )

            val surfaces =
                ArchitectureSurfaces(top) { level, above ->
                    val emission = PartialEmission(items, level.divided, above.divided)
                    val chunks = render(level, emission)
                    val imports = chunks.flatMapTo(linkedSetOf()) { chunk -> chunk.text.lineSequence().filter { it.startsWith("import ") } }
                    ArchitectureVersion(emission.written, imports)
                }
            for ((level, above) in top.levels()) {
                val expected = surfaces.expectedAt(level, above)
                if (level !== top && expected.isEmpty() && surfaces.versionOf(level).isEmpty) continue
                val emission =
                    PartialEmission(items, level.divided, above.lastOrNull()?.divided, expected, surfaces.above(above), surfaces.importsBeneath(level))
                val chunks = render(level, emission)
                if (level === top) {
                    emitPart(chunks, commonPath.substringBeforeLast('/'), entryPartition)
                    continue
                }
                for (partition in level.target.partitions) {
                    emitPart(chunks.named(level.suffix), pathIn(partition, commonPath, "").substringBeforeLast('/'), partition)
                }
            }
            return true
        }

        val prevRawAbi = TranslationSession.rawAbiMode
        val prevFinalStructs = TranslationSession.finalStructs
        TranslationSession.rawAbiMode = rawAbiMode
        TranslationSession.finalStructs = finalStructs
        try {
            emitConstantReexports()
            emitForFeatures()
            if (emitForArchitectures()) {
                emitInlineTestsIfPresent()
                return
            }
            if (isModRoot) {
                val isTestRoot = entryDirective == "tests"
                val modulePascalName = computeModuleRootPascalName(entry, finalNamespace, isTestRoot = isTestRoot)
                val dispatcher = plan.cfgDispatcher
                val chunks =
                    translateModuleRootIntoFocusedChunks(
                        source,
                        modulePascalName,
                        headerContext,
                        dispatcher?.let { CfgModuleEmission.Common(it) },
                    )
                val actuals =
                    if (dispatcher != null) {
                        val root = requireNotNull(extractProjectRootPrefixFromKotlinPath(requireNotNull(outputPath)))
                        val packagePath =
                            headerContext.packageName
                                ?.replace('.', '/')
                                ?.let { "$it/" }
                                .orEmpty()
                        dispatcher.targets.map { target ->
                            val path = "$root${target.sourceRoot}/kotlin/$packagePath$modulePascalName${target.name}Actuals.kt"
                            val actualHeader = headerFor(target.profile, path)
                            val actual =
                                translateModuleRootIntoFocusedChunks(
                                    source,
                                    modulePascalName,
                                    actualHeader,
                                    CfgModuleEmission.Actual(dispatcher),
                                ).single()
                            path to actual
                        }
                    } else {
                        emptyList()
                    }
                if (chunks.isEmpty()) {
                    reportTestSourceWithoutKotlin()
                    emitInlineTestsIfPresent()
                    return
                }
                for (chunk in chunks) {
                    val chunkPath =
                        modRootOutDir?.let { dir ->
                            if (dir.isEmpty()) chunk.fileName else "$dir/${chunk.fileName}"
                        }
                    artifactWriter.emitRenderedUnit(
                        targetPath = chunkPath,
                        text = chunk.text,
                        companionFiles = chunk.companionFiles,
                        defaultFfiNamePascal = defaultFfiPascal,
                        dryRunSummary = "${entry.inputPath} -> $chunkPath; ${chunk.itemCount} items translated",
                        stdoutHeader = "// --- ${chunk.fileName} ---",
                        partition = entryPartition,
                    )
                }
                for ((path, actual) in actuals) {
                    artifactWriter.emitRenderedUnit(
                        targetPath = path,
                        text = actual.text,
                        companionFiles = actual.companionFiles,
                        defaultFfiNamePascal = defaultFfiPascal,
                        dryRunSummary = "${entry.inputPath} -> $path; ${actual.itemCount} items translated",
                        partition = entryPartition,
                    )
                }
                emitInlineTestsIfPresent()
                return
            }

            val result = renderSingleKotlinFile(source, headerContext)
            if (!isBatchOutput ||
                parsed.toStdout ||
                hasEmittedKotlinDeclarations(result.text) ||
                result.companionFiles.isNotEmpty()
            ) {
                artifactWriter.emitRenderedUnit(
                    targetPath = outputPath,
                    text = result.text,
                    companionFiles = result.companionFiles,
                    defaultFfiNamePascal = defaultFfiPascal,
                    dryRunSummary = "${entry.inputPath} -> $outputPath; ${result.summary}",
                    partition = entryPartition,
                )
                result.diagnostics.forEach(report)
                reportTestFunctionsLeftOut()
            } else {
                reportTestSourceWithoutKotlin()
            }
            emitInlineTestsIfPresent()
        } finally {
            TranslationSession.rawAbiMode = prevRawAbi
            TranslationSession.finalStructs = prevFinalStructs
        }
    }

    fun translateDiscoveredEntry(plan: PlannedEntryOutput) = plan.crateMetadata.inSession(plan.entry.inputPath) { translateEntryInSession(plan) }

    val trackBatchPhantomFns = isBatchOutput && !parsed.dryRun && !parsed.toStdout
    val prevCollectBatchPhantom = TranslationSession.collectBatchPhantomFnStats
    if (trackBatchPhantomFns) {
        TranslationSession.batchEmptiedPhantomFnNames.clear()
        TranslationSession.batchStillGenericPhantomFnNames.clear()
        TranslationSession.collectBatchPhantomFnStats = true
    }
    try {
        for (plan in plannedEntries) {
            if (isBatchOutput && plannedEntries.size > 1) {
                try {
                    translateDiscoveredEntry(plan)
                } catch (e: Exception) {
                    val msg = e.message ?: e::class.simpleName ?: "translation error"
                    batchFailures += "${plan.entry.inputPath}: $msg"
                    report("FAIL ${plan.entry.inputPath}: $msg")
                }
            } else {
                translateDiscoveredEntry(plan)
            }
        }
        val batchInputsByDirectory = rawDiscovered.groupBy { cargoHarnessParentPath(normalizeLexicalPath(it.inputPath)) }

        // The package the batch writes the Rust files of [directory] into: where a target finds a library of the project.
        fun batchNamespace(projectNamespace: String, directory: String): String? =
            batchInputsByDirectory[directory]?.first()?.let { input ->
                (listOf(projectNamespace) + packageSegmentsOfRelativeDir(input.relativeDir)).joinToString(".")
            }
        for ((harness, plan) in cargoHarnessPlans) {
            plan.omissions.forEach { omission -> report("SKIP ${harness.entryPath}: $omission") }
            try {
                val inferred =
                    inferFileHeaderContextWithResolvers(
                        inputPath = harness.entryPath,
                        outputPath = null,
                        rustKotlinProperties = resolveRustKotlinProperties(parsed.outputTarget),
                        fallbackSourceRoot = harness.manifestRoot,
                        portLintDirective = "tests",
                        resolveRustKotlinProperties = resolveRustKotlinProperties,
                        resolvePackageProperties = resolvePackageProperties,
                        resolveCrateMacroSources = resolveCrateMacroSources,
                        resolveCrateFlatFileModules = resolveCrateFlatFileModules,
                        resolveCrateExportSources = resolveCrateExportSources,
                    )
                val projectNamespace = normalizePackageOption(parsed.packageOverride) ?: inferred.projectNamespace
                // A package nested in the project has its library where the batch writes that directory. A library
                // the batch does not hold was written by an earlier run of the port's own package: the project's namespace.
                val libraryNamespace =
                    projectNamespace?.let { namespace -> batchNamespace(namespace, harness.librarySourceRoot) ?: namespace }
                val pathDependencyNamespaces =
                    harness.pathDependencies.mapNotNull { dependency ->
                        val namespace = projectNamespace ?: return@mapNotNull null
                        batchNamespace(namespace, cargoHarnessParentPath(dependency.libraryEntryPath))?.let { dependency to it }
                    }
                // The directories between the batch root and the package, as the batch names them for every file there.
                val packageSegments =
                    rawDiscovered
                        .firstOrNull { normalizeLexicalPath(it.inputPath) == harness.entryPath }
                        ?.discoveryRoot
                        ?.let(::normalizeLexicalPath)
                        ?.takeIf { root -> harness.manifestRoot.startsWith("$root/") }
                        ?.let { root ->
                            val relative = harness.manifestRoot.removePrefix("$root/")
                            val rootIsCargoTargetDirectory = root.substringAfterLast('/').lowercase() in CARGO_TARGET_ROOT_DIR_NAMES
                            packageSegmentsOfRelativeDir(
                                if (rootIsCargoTargetDirectory) relative else stripCargoContainerSegmentFromRelDir(relative),
                            )
                        }.orEmpty()
                val targetName = harness.target.name.replace('-', '_')
                val suiteBaseName = KotlinNamingPolicy.Default.toTypeIdentifier(targetName, allowRawAbi = false)
                val cargoDiscovery = discoverCargoDependenciesFromDisk(harness.entryPath)
                artifactWriter.registerCargoDiscovery(cargoDiscovery)
                val libraryAliases = setOf(harness.libraryCrateAlias, rustModuleIdentToKotlin(harness.libraryCrateAlias))
                val libraryNamespaces = libraryNamespace?.let { namespace -> libraryAliases.associateWith { namespace } }.orEmpty()
                val dependencyNamespaces =
                    pathDependencyNamespaces
                        .flatMap { (dependency, namespace) ->
                            listOf(dependency.crateAlias to namespace, rustModuleIdentToKotlin(dependency.crateAlias) to namespace)
                        }.toMap()
                val crateNamespaces = cargoDiscovery.crateNamespaces + inferred.crateNamespaces + dependencyNamespaces + libraryNamespaces
                val macroProviderSources =
                    inferred.crateMacroProviderSources +
                        cargoHarnessMacroProviderSources(harness, readExistingOrNull, resolveCrateExportSources)
                if (resolvedProjectNamespaceForCatalog == null) {
                    resolvedProjectNamespaceForCatalog = inferred.rootProjectNamespace ?: projectNamespace
                }
                for (variant in plan.variants) {
                    val suffix =
                        if (plan.variants.size == 1) {
                            ""
                        } else {
                            val sourceSet =
                                variant.partition.testRoot
                                    .substringAfterLast('/')
                                    .removeSuffix("Test")
                            KotlinNamingPolicy.Default.toTypeIdentifier(sourceSet, allowRawAbi = false)
                        }
                    val suiteName = "${suiteBaseName}${suffix}Tests"
                    val variantPackage = suffix.takeIf(String::isNotEmpty)?.let(::rustModuleIdentToKotlin)
                    val packageName =
                        (listOfNotNull(projectNamespace) + packageSegments + listOfNotNull("tests", rustModuleIdentToKotlin(targetName), variantPackage))
                            .joinToString(".")
                    val outputRoot =
                        requireNotNull(
                            computeEffectiveKotlinOutRoot(parsed, true, packageName, "tests", variant.partition),
                        )
                    val targetPath = "$outputRoot/$suiteName.kt"
                    val externalAbi = discoverExternalCrateAbiFromDisk(harness.entryPath, crateNamespaces, variant.profile)
                    // Cargo compiles a test target's dependencies as normal library targets.
                    val libraryProfile =
                        variant.profile.copy(
                            enabledCfgFlags = variant.profile.enabledCfgFlags - "test",
                            disabledCfgFlags = variant.profile.disabledCfgFlags + "test",
                        )

                    fun libraryMetadata(entryPath: String, sourceRoot: String, test: Map<String, String> = emptyMap()): CrateRawAbiMetadata =
                        obtainCrateMetadata(
                            DiscoveredRustInput(entryPath, "", sourceRoot),
                            sourceRoot,
                            inferred.rawAbiMode,
                            inferred.finalClasses,
                            libraryProfile,
                            test,
                        )

                    fun CrateRawAbiMetadata.symbolPackagesIn(namespace: String): Map<String, List<String>> =
                        symbolSubpackages.mapValues { (_, packages) ->
                            packages.map { path -> if (path.isEmpty()) namespace else "$namespace.$path" }
                        }
                    val libraryInput = harness.libraryEntryPath ?: batchInputsByDirectory[harness.librarySourceRoot]?.first()?.inputPath
                    val ownLibraryMetadata = libraryInput?.let { libraryMetadata(it, harness.librarySourceRoot) }
                    val librarySymbols = libraryNamespace?.let { namespace -> ownLibraryMetadata?.symbolPackagesIn(namespace) }
                    val pathDependencyMetadata =
                        pathDependencyNamespaces.map { (dependency, namespace) ->
                            Triple(
                                dependency,
                                namespace,
                                libraryMetadata(dependency.libraryEntryPath, cargoHarnessParentPath(dependency.libraryEntryPath)),
                            )
                        }
                    val localSymbolPackages =
                        pathDependencyMetadata
                            .flatMap { (dependency, namespace, metadata) ->
                                val symbols = metadata.symbolPackagesIn(namespace)
                                listOf(dependency.crateAlias to symbols, rustModuleIdentToKotlin(dependency.crateAlias) to symbols)
                            }.toMap() + librarySymbols?.let { symbols -> libraryAliases.associateWith { symbols } }.orEmpty()
                    val targetAbi = externalAbi.copy(symbolPackages = externalAbi.symbolPackages + localSymbolPackages)
                    val header =
                        inferred
                            .copy(
                                packageName = packageName,
                                kotlinOutputPath = targetPath,
                                projectNamespace = packageName,
                                crateNamespaces = crateNamespaces,
                                crateMacroProviderSources = macroProviderSources,
                                selfCrateAliases = inferred.selfCrateAliases - libraryAliases,
                                cfgTargetProfile = variant.profile,
                                testClassName = suiteName,
                                isBatchCrateOutput = isBatchOutput,
                                rustPathDependencyAbis =
                                    pathDependencyMetadata.associate { (_, namespace, metadata) ->
                                        namespace to { metadata.rustPathDependencyAbi() }
                                    },
                            ).withExternalCrateAbi(targetAbi)
                    val localCrates =
                        CargoHarnessLocalCrates(
                            pathDependencyMetadata.associate { (dependency, _, metadata) -> dependency.crateAlias to metadata } +
                                ownLibraryMetadata?.let { mapOf(harness.libraryCrateAlias to it) }.orEmpty(),
                        )
                    val unit = variant.recognized
                    val file = expandLocalCrateGlobImports(unit.file, localCrates)
                    val testModule = listOfNotNull("tests", targetName, variantPackage)
                    val isModuleOfLibrary =
                        libraryInput != null && packageName == (listOf(libraryNamespace) + testModule.map(::rustModuleIdentToKotlin)).joinToString(".")
                    val result =
                        if (isModuleOfLibrary) {
                            val test = CargoTestOfLibrary(harness.libraryCrateAlias).rewrite(file)
                            val source = testModule.joinToString("/", postfix = ".rs") to test.toTokenStream().toString()
                            val metadata = libraryMetadata(libraryInput, harness.librarySourceRoot, mapOf(source))
                            val ownModules = libraryAliases.map { listOf(DEPENDENCY + it) }
                            metadata.crateInference.dependencies = targetAbi.declarations.filter { it.module !in ownModules }
                            metadata.inSession {
                                renderCargoIntegrationTestVariant(
                                    variant.copy(profile = libraryProfile, recognized = unit.copy(file = test)),
                                    header
                                        .withCrateMetadata(metadata)
                                        .copy(
                                            projectNamespace = libraryNamespace,
                                            crateNamespaces = crateNamespaces - libraryAliases,
                                            crateExportedMacroSources = macroProviderSources[harness.libraryCrateAlias].orEmpty(),
                                            crateMacroProviderSources = macroProviderSources,
                                            selfCrateAliases = metadata.selfCrateAliases + libraryAliases,
                                            currentRelativeSourceDir = testModule.dropLast(1).joinToString("/"),
                                            isCargoTestOfLibrary = true,
                                        ),
                                )
                            }
                        } else {
                            renderCargoIntegrationTestVariant(variant.copy(recognized = unit.copy(file = file)), header)
                        }
                    artifactWriter.emitRenderedUnit(
                        targetPath = targetPath,
                        text = result.text,
                        companionFiles = result.companionFiles,
                        defaultFfiNamePascal = header.projectFfiName,
                        dryRunSummary = "${harness.entryPath} -> $targetPath; ${result.summary}",
                        partition = variant.partition,
                    )
                    result.diagnostics.forEach(report)
                }
            } catch (e: Exception) {
                val msg = e.message ?: e::class.simpleName ?: "translation error"
                batchFailures += "${harness.entryPath}: $msg"
                report("FAIL ${harness.entryPath}: $msg")
            }
        }
        if (trackBatchPhantomFns) {
            val crossFileTargets =
                TranslationSession.batchEmptiedPhantomFnNames - TranslationSession.batchStillGenericPhantomFnNames
            artifactWriter.stripCrossFileErasedCallSiteTypeArgs(crossFileTargets)
        }
    } finally {
        TranslationSession.collectBatchPhantomFnStats = prevCollectBatchPhantom
        if (trackBatchPhantomFns) {
            TranslationSession.batchEmptiedPhantomFnNames.clear()
            TranslationSession.batchStillGenericPhantomFnNames.clear()
        }
    }

    if (batchOutputRoot != null && !parsed.dryRun && !parsed.toStdout) artifactWriter.nameFunctionsCalledByC(batchOutputRoot)
    if (batchFailures.isEmpty() && isBatchOutput && !parsed.dryRun && !parsed.toStdout) {
        artifactWriter.removeSupersededSplitOutputs(listKtFilesInDir, deleteKt)
    }
    artifactWriter.syncProjectMetadata(resolvedProjectNamespaceForCatalog)
    if (isProjectRootTarget && parsed.recursive && batchOutputRoot != null && !parsed.dryRun && !parsed.toStdout) {
        // The port keeps no Rust crate, so what the crate's build compiles beside its Rust is written into the port.
        for (sources in crateNativeSources) {
            writeCrateNativeSourcesToPort(sources, batchOutputRoot, readExistingOrNull("$batchOutputRoot/gradle.properties"), writeForce, report)
        }
    }
    if (batchFailures.isNotEmpty()) {
        throw IllegalStateException(
            "Batch translation failed on ${batchFailures.size} file(s):\n${batchFailures.joinToString("\n")}",
        )
    }
}

private fun normalizeCliCfgKey(rawKey: String): String =
    rawKey
        .split("::")
        .map { it.trim().removePrefix("r#") }
        .filter { it.isNotEmpty() }
        .joinToString("::")

private fun unquoteCliCfgValue(rawVal: String): String {
    val trimmed = rawVal.trim()
    if (trimmed.startsWith('r')) {
        val quoteStart = trimmed.indexOf('"')
        val quoteEnd = trimmed.lastIndexOf('"')
        if (quoteStart > 0 && quoteEnd > quoteStart) {
            val prefixHashes = quoteStart - 1
            val suffixHashes = trimmed.length - 1 - quoteEnd
            val validPrefix = (1 until quoteStart).all { trimmed[it] == '#' }
            val validSuffix = (quoteEnd + 1 until trimmed.length).all { trimmed[it] == '#' }
            if (prefixHashes == suffixHashes && validPrefix && validSuffix) {
                return trimmed.substring(quoteStart + 1, quoteEnd)
            }
        }
    }
    if (trimmed.length >= 2 && trimmed.startsWith('"') && trimmed.endsWith('"')) {
        return trimmed
            .substring(1, trimmed.length - 1)
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
    }
    if (trimmed.length >= 2 && trimmed.startsWith('\'') && trimmed.endsWith('\'')) {
        return trimmed.substring(1, trimmed.length - 1)
    }
    return trimmed
}
