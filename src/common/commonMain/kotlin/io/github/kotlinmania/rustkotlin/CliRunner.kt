package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.files.Path as KmPath

internal const val CLI_VERSION_TEXT: String =
    "rust-kotlin 0.1.0 (proc-macro2-kotlin 0.1.8, syn-kotlin 0.5.0)"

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
          --cfg <spec>         Configure target/feature cfg predicate, e.g. target_os=macos or feature=std (repeatable)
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
    val rulesDirOverride: String? = null,
    val packageOverride: String? = null,
    val cfgTargetProfile: CfgTargetProfile = CfgTargetProfile(),
    val hasExplicitCfgSelection: Boolean = false,
    val quiet: Boolean = false,
)

private data class DiscoveredRustInput(
    val inputPath: String,
    val relativeDir: String,
    val discoveryRoot: String?,
) {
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
            rulesDirOverride = rulesDirOverride,
            packageOverride = packageOverride,
            cfgTargetProfile = builtCfgProfile,
            hasExplicitCfgSelection = explicitTargetSelection || enabledFeatures.isNotEmpty() || cfgClosedWorld,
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
                    if (kvSep > 0) {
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
    val srcIdx = norm.lastIndexOf("/src/")
    if (srcIdx >= 0) return norm.substring(0, srcIdx + 4)
    if (norm.startsWith("src/")) return "src"
    val testsIdx = norm.lastIndexOf("/tests/")
    if (testsIdx >= 0) return norm.substring(0, testsIdx + 6)
    if (norm.startsWith("tests/")) return "tests"
    return null
}

private fun discoverInputs(
    rawInputs: List<String>,
    recursive: Boolean,
    isDirectory: (String) -> Boolean,
    collectRustFiles: (List<String>) -> List<String>,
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
            val rootAlreadyAtCargoTarget =
                normRoot.substringAfterLast('/').lowercase() in CARGO_TARGET_ROOT_DIR_NAMES
            val collected = collectRustFiles(listOf(rawInput))
            for (filePath in collected) {
                val normFile = filePath.replace('\\', '/')
                if (!seenPaths.add(normFile)) continue
                val relPath =
                    if (normFile.startsWith("$normRoot/")) {
                        normFile.removePrefix("$normRoot/")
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
                        discoveryRoot = normRoot,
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
        report("${prefix}lexer=proc-macro2-kotlin:0.1.8 parser=syn-kotlin:0.5.0 tokens=$tokenCount items=$itemCount")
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

private fun computeEffectiveRelativePackageSegments(
    entry: DiscoveredRustInput,
    appendLeafStemSubpackage: Boolean,
    sharedInlineModuleRelFiles: Set<String> = emptySet(),
): List<String> {
    val dirSegs =
        if (entry.relativeDir.isEmpty()) {
            emptyList()
        } else {
            entry.relativeDir
                .split('/')
                .filter { it.isNotEmpty() }
                .map { seg -> rustModuleIdentToKotlin(seg.replace('-', '_')) }
        }
    if (!appendLeafStemSubpackage) return dirSegs
    val rustFileName = entry.inputPath.replace('\\', '/').substringAfterLast('/')
    if (isRustModuleRootFileName(rustFileName)) return dirSegs
    val relFile = if (entry.relativeDir.isEmpty()) rustFileName else "${entry.relativeDir}/$rustFileName"
    if (relFile in sharedInlineModuleRelFiles || entry.relativePathFromDiscoveryRoot() in sharedInlineModuleRelFiles) {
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
): String? {
    val outTarget = parsed.outputTarget ?: return null
    val normOut = outTarget.replace('\\', '/').trimEnd('/')
    if (!isProjectRootTarget) return normOut
    val sourceSetDir =
        if (portLintDirective == "tests") partition.testRoot else partition.mainRoot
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
    val idx = parts.indexOfFirst { it.lowercase() in setOf("src", "tests") }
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
    val rustFileName = entry.inputPath.replace('\\', '/').substringAfterLast('/')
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
    private val deleteKt: (String) -> Unit,
    private val report: (String) -> Unit,
) {
    private val availableExternalArtifactsByNamespace = linkedMapOf<String, DiscoveredKotlinCrateArtifact>()
    private val importedExternalMainByProjectRoot = linkedMapOf<String, LinkedHashMap<String, DiscoveredKotlinCrateArtifact>>()
    private val importedExternalTestByProjectRoot = linkedMapOf<String, LinkedHashMap<String, DiscoveredKotlinCrateArtifact>>()
    private val discoveredMissingCargoDeps = linkedMapOf<String, CargoDependencySpec>()
    private val ffiEmittingProjectRoots = linkedMapOf<String, String?>()
    private val preExistingNapiDistPaths = linkedMapOf<String, Boolean>()
    private val writtenBatchNapiDistPaths = hashSetOf<String>()
    private val napiBindingSourcesByModule = linkedMapOf<String, LinkedHashSet<String>>()
    private val managedNapiBindingGyps = linkedMapOf<String, ManagedNapiBindingGyp>()
    private val writtenKotlinPaths = linkedSetOf<String>()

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
    }

    private fun isTestSourceKotlinPath(path: String): Boolean {
        val segs = path.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        for (idx in 0 until segs.lastIndex) {
            if (segs[idx + 1] == "kotlin" && segs[idx].endsWith("Test")) {
                return true
            }
        }
        return false
    }

    private fun resolveRustLangArtifact(): DiscoveredKotlinCrateArtifact {
        val discovered =
            availableExternalArtifactsByNamespace.values.firstOrNull { it.artifact == "rust-lang-kotlin" }
        return discovered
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
        isTestSource: Boolean,
        kotlinSource: String,
    ) {
        val targetMap =
            if (isTestSource) {
                importedExternalTestByProjectRoot.getOrPut(projRoot) { linkedMapOf() }
            } else {
                importedExternalMainByProjectRoot.getOrPut(projRoot) { linkedMapOf() }
            }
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
     * After a fresh batch write, scans the output directories the generator wrote
     * to this run for `.kt` files that were NOT (re)written and are NOT marked
     * `// rust-kotlin: manual`. Such files are superseded split outputs from a
     * previous layout (e.g. a stale `MmapOptions.kt` left beside a new
     * `Memmap2Structs.kt`) and are removed so they no longer collide with the
     * current declarations. Independent/manual/user files and files regenerated
     * this run are always retained. No-op in dry-run or stdout mode.
     */
    fun removeSupersededSplitOutputs(
        listKtFilesInDir: (String) -> List<String>,
        deleteKt: (String) -> Unit,
    ) {
        if (parsed.dryRun || parsed.toStdout) return
        if (writtenKotlinPaths.isEmpty()) return
        val writtenNormalized = writtenKotlinPaths
            .map { it.replace('\\', '/') }
            .toMutableSet()
        val outputDirs = writtenNormalized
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
                if (projRoot != null) {
                    val isTestTarget = isTestSourceKotlinPath(targetOut)
                    if (wrote) {
                        recordImportedExternalArtifacts(projRoot, isTestTarget, text)
                    }
                    for (companion in companionFiles) {
                        if (companion.kind is CompanionInteropKind.CommonKotlinSupport) {
                            recordImportedExternalArtifacts(projRoot, isTestTarget, companion.content)
                        }
                    }
                }
                if (companionFiles.any(CompanionInteropFile::isFfiChannelArtifact) &&
                    projRoot != null &&
                    projRoot !in ffiEmittingProjectRoots
                ) {
                    ffiEmittingProjectRoots[projRoot] = defaultFfiNamePascal
                }
                for (companion in companionFiles) {
                    val companionOutPath =
                        resolveCompanionOutputPath(
                            targetKotlinPath = targetOut,
                            companion = companion,
                            batchOutputRoot = batchOutputRoot,
                        )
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
                            val orderedSources =
                                buildList {
                                    add(state.moduleEntryRelSource)
                                    addAll(napiBindingSourcesByModule[ffiMod].orEmpty().sorted())
                                }
                            val updatedGyp = buildNapiBindingGypContent(ffiMod, orderedSources)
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
                    writeOutputFile(companionOutPath, companion.content)
                }
                if (wrote && !parsed.quiet) {
                    report(writeSummary)
                }
            }
        }
    }

    fun stripCrossFileErasedCallSiteTypeArgs(targetFnNames: Set<String>) {
        if (targetFnNames.isEmpty() || parsed.dryRun || parsed.toStdout) return
        for (ktPath in writtenKotlinPaths) {
            val content = readExistingOrNull(ktPath) ?: continue
            val updated = PhantomRawPointerTypeStripper.stripErasedCallSiteTypeArgs(content, targetFnNames)
            if (updated != content) {
                writeForce(ktPath, updated)
            }
        }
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
            val orderedSources =
                buildList {
                    add(state.moduleEntryRelSource)
                    addAll(napiBindingSourcesByModule[state.ffiModuleName].orEmpty().sorted())
                }
            writeForce(bindingGypPath, buildNapiBindingGypContent(state.ffiModuleName, orderedSources))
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
        val allSyncedProjectRoots =
            (importedExternalMainByProjectRoot.keys + importedExternalTestByProjectRoot.keys).distinct()
        for (projRootPrefix in allSyncedProjectRoots) {
            val catalogPath = "${projRootPrefix}gradle/libs.versions.toml"
            val existingToml = readExistingOrNull(catalogPath) ?: continue
            val propsPath = "${projRootPrefix}gradle.properties"
            val mainArts = importedExternalMainByProjectRoot[projRootPrefix]?.values?.toList().orEmpty()
            val testArts = importedExternalTestByProjectRoot[projRootPrefix]?.values?.toList().orEmpty()
            val updated =
                synchronizeProjectExternalCatalog(
                    projectNamespace = projectNamespace,
                    existingToml = existingToml,
                    existingProps = readExistingOrNull(propsPath),
                    mainArtifacts = mainArts,
                    testArtifacts = testArts,
                    writeProps = { writeForce(propsPath, it) },
                    writeToml = { writeForce(catalogPath, it) },
                )
            if (updated && !parsed.quiet) {
                val cleanProjNs = projectNamespace?.trim()?.removeSuffix(".")
                val existingProps = readExistingOrNull(propsPath)
                val syncedNames =
                    (mainArts + testArts)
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

private fun resolveSiblingCommonTestDir(
    productPath: String?,
    partition: CfgSourcePartition = CfgSourcePartition.Core,
): String? {
    val norm = productPath?.replace('\\', '/') ?: return null
    val mainMarker = "${partition.mainRoot}/kotlin/"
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
    val testRoot = if (marker == mainMarker) partition.testRoot else "src/common/commonTest"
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
    val discovered = discoverInputs(parsed.inputs, parsed.recursive, isDirectory, collectRustFiles)
    val dirOutputMode = isDirectoryOutputMode(parsed)
    val isProjectRootTarget =
        dirOutputMode &&
            parsed.outputTarget != null &&
            isKmpProjectRootDirectory(parsed.outputTarget, isDirectory, readExistingOrNull)
    val enableCfgPartitioning =
        isProjectRootTarget &&
            parsed.recursive &&
            discovered.size > 1 &&
            !parsed.hasExplicitCfgSelection
    val allTestInputs =
        discovered.isNotEmpty() &&
            discovered.all { inferPortLintDirectiveFromPaths(it.inputPath, parsed.classicOutputPath ?: parsed.outputTarget) == "tests" }
    val baseCfgProfile =
        if (!allTestInputs) {
            parsed.cfgTargetProfile.copy(
                enabledCfgFlags = parsed.cfgTargetProfile.enabledCfgFlags - "test",
                disabledCfgFlags = parsed.cfgTargetProfile.disabledCfgFlags + "test",
            )
        } else {
            parsed.cfgTargetProfile
        }
    val partitionPlansByRoot = linkedMapOf<String, CrateCfgPartitionPlan>()
    val disabledByRoot = mutableMapOf<String, Set<String>>()
    val disabledWithTestByRoot = mutableMapOf<String, Set<String>>()
    val testEnabledBaseProfile =
        parsed.cfgTargetProfile.copy(
            enabledCfgFlags = parsed.cfgTargetProfile.enabledCfgFlags + "test",
            disabledCfgFlags = parsed.cfgTargetProfile.disabledCfgFlags - "test",
        )
    if (parsed.recursive && discovered.size > 1) {
        for ((discRoot, entriesInRoot) in discovered.groupBy { it.discoveryRoot }) {
            if (discRoot == null) continue
            val relTextMap = linkedMapOf<String, String>()
            for (ent in entriesInRoot) {
                relTextMap[ent.relativePathFromDiscoveryRoot()] = read(ent.inputPath)
            }
            if (enableCfgPartitioning) {
                val rootProps =
                    resolveRustKotlinProperties(parsed.classicOutputPath ?: parsed.outputTarget)
                        ?: resolveRustKotlinProperties(discRoot)
                partitionPlansByRoot[discRoot] =
                    collectModuleCfgPartitions(
                        sourcesByRelPath = relTextMap,
                        partitionDirOverrides = rootProps?.partitionDirs.orEmpty(),
                    )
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
    val cfgTestOnlyEntryPaths = linkedSetOf<String>()
    val filteredDiscovered =
        if (parsed.recursive && discovered.size > 1) {
            discovered.filterNot { ent ->
                val relPath = ent.relativePathFromDiscoveryRoot()
                val discRoot = ent.discoveryRoot
                val partition =
                    discRoot?.let { partitionPlansByRoot[it]?.partitionForRelPath(relPath) }
                        ?: CfgSourcePartition.Core
                when {
                    partition is CfgSourcePartition.UnsupportedTarget -> true
                    partition is CfgSourcePartition.Feature ||
                        partition is CfgSourcePartition.FeatureFallback ||
                        partition is CfgSourcePartition.TargetSourceSet -> false
                    isUnsupportedTargetRustRelPath(relPath, baseCfgProfile) -> true
                    discRoot != null -> {
                        val disabledMain = disabledByRoot[discRoot].orEmpty()
                        val disabledTest = disabledWithTestByRoot[discRoot].orEmpty()
                        val isDisabledInMain = disabledMain.isNotEmpty() && isRelPathUnderDisabledModulePrefix(relPath, disabledMain)
                        val isDisabledWithTest = disabledTest.isNotEmpty() && isRelPathUnderDisabledModulePrefix(relPath, disabledTest)
                        if (isDisabledInMain && !isDisabledWithTest && !allTestInputs && isProjectRootTarget && !parsed.toStdout) {
                            cfgTestOnlyEntryPaths += ent.inputPath
                            false
                        } else {
                            isDisabledInMain
                        }
                    }
                    else -> false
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
    val cachedMetadataByKey = mutableMapOf<String, CrateRawAbiMetadata>()
    val artifactWriter =
        CliArtifactWriter(
            parsed = parsed,
            batchOutputRoot = batchOutputRoot,
            readExistingOrNull = readExistingOrNull,
            write = write,
            writeForce = writeForce,
            exists = exists,
            listKtFilesInDir = listKtFilesInDir,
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
    ): CrateRawAbiMetadata {
        val metaKey = "${metadataRoot ?: entry.inputPath}|$rawAbi|$finalStructs|$cfgProfile"
        cachedMetadataByKey[metaKey]?.let { return it }
        val prevCfg = TranslationSession.cfgTargetProfile
        val prevRaw = TranslationSession.rawAbiMode
        val prevFinal = TranslationSession.finalStructs
        TranslationSession.cfgTargetProfile = cfgProfile
        TranslationSession.rawAbiMode = rawAbi
        TranslationSession.finalStructs = finalStructs
        val resolved =
            try {
                resolveCrateRawAbiMetadata(entry.inputPath, metadataRoot, rawAbi, true)
            } finally {
                TranslationSession.cfgTargetProfile = prevCfg
                TranslationSession.rawAbiMode = prevRaw
                TranslationSession.finalStructs = prevFinal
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
    )

    fun planDiscoveredEntry(entry: DiscoveredRustInput): PlannedEntryOutput {
        val rustFileName = entry.inputPath.replace('\\', '/').substringAfterLast('/')
        val isModRoot = isRustModuleRootFileName(rustFileName)
        val isCfgTestOnlyEntry = entry.inputPath in cfgTestOnlyEntryPaths
        val probeProps =
            resolveRustKotlinProperties(parsed.classicOutputPath ?: parsed.outputTarget)
                ?: resolveRustKotlinProperties(entry.inputPath)
        val rawAbiMode = probeProps?.rawAbi == true
        val finalStructs = probeProps?.finalStructs == true
        val entryDirective =
            when {
                isModRoot -> "none"
                isCfgTestOnlyEntry -> "tests"
                else -> inferPortLintDirectiveFromPaths(entry.inputPath, parsed.classicOutputPath ?: parsed.outputTarget)
            }
        val partitionPlan = entry.discoveryRoot?.let { partitionPlansByRoot[it] }
        val entryPartition =
            partitionPlan?.partitionForRelPath(entry.relativePathFromDiscoveryRoot())
                ?: CfgSourcePartition.Core
        val baseEntryCfgProfile =
            if (entryDirective != "tests") {
                parsed.cfgTargetProfile.copy(
                    enabledCfgFlags = parsed.cfgTargetProfile.enabledCfgFlags - "test",
                    disabledCfgFlags = parsed.cfgTargetProfile.disabledCfgFlags + "test",
                )
            } else {
                parsed.cfgTargetProfile
            }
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
        )
    }

    val initialPlans = filteredDiscovered.map(::planDiscoveredEntry)
    val plannedEntries =
        if (!parsed.toStdout && initialPlans.size > 1) {
            fun PlannedEntryOutput.isModuleRootEntry(): Boolean =
                isRustModuleRootFileName(entry.inputPath.replace('\\', '/').substringAfterLast('/'))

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
                            planDiscoveredEntry(updatedEntry).copy(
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

    val batchSiblingSubpkgLeavesByRoot = linkedMapOf<String, MutableMap<String, String>>()
    val batchSiblingFlatModulesByRoot = linkedMapOf<String, MutableSet<String>>()
    for (plan in plannedEntries) {
        val ent = plan.entry
        val discRoot = ent.discoveryRoot ?: continue
        val fileName = ent.inputPath.replace('\\', '/').substringAfterLast('/')
        if (isRustModuleRootFileName(fileName)) continue
        val rawStem = fileName.removeSuffix(".rs")
        if (rawStem.isEmpty()) continue
        val segs = computeEffectiveRelativePackageSegments(ent, appendLeafStemSubpackage, plan.sharedInlineFiles)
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

    fun translateDiscoveredEntry(plan: PlannedEntryOutput) {
        val entry = plan.entry
        val rustFileName = entry.inputPath.replace('\\', '/').substringAfterLast('/')
        val isModRoot = isRustModuleRootFileName(rustFileName)
        val isCfgTestOnlyEntry = entry.inputPath in cfgTestOnlyEntryPaths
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
            discoverCargoDependenciesFromDisk(
                anchorPath = metadataRoot ?: entry.inputPath,
            )
        artifactWriter.registerCargoDiscovery(cargoDiscovery)
        val mergedCrateNamespaces = cargoDiscovery.crateNamespaces + inferredHeader.crateNamespaces

        val externalCrateMeta =
            discoverExternalCrateAbiFromDisk(
                anchorPath = metadataRoot ?: entry.inputPath,
                crateNamespaces = mergedCrateNamespaces,
            )

        val mergedSubpkgRawLeafNames =
            (metadataRoot?.let { batchSiblingSubpkgLeavesByRoot[it] }.orEmpty()) + crateMetadata.subpackageRawLeafNames
        val mergedFlatFileModules =
            (inferredHeader.crateFlatFileModules + metadataRoot?.let { batchSiblingFlatModulesByRoot[it] }.orEmpty()).distinct()
        val mergedSelfCrateAliases = crateMetadata.selfCrateAliases + cargoDiscovery.localWorkspaceCrateAliases

        val headerContext =
            FileHeaderContext(
                portLintSourcePath = if (isModRoot) null else inferredHeader.portLintSourcePath,
                sourceFilePath = entry.inputPath,
                packageName = finalPackage,
                projectGroup = finalGroup,
                projectNamespace = finalNamespace,
                crateNamespaces = mergedCrateNamespaces,
                projectFfiName = inferredHeader.projectFfiName,
                portLintDirective = entryDirective,
                crateMacroSources = inferredHeader.crateMacroSources,
                crateExportedMacroSources = inferredHeader.crateExportedMacroSources,
                crateFlatFileModules = mergedFlatFileModules,
                rawAbiMode = rawAbiMode,
                finalClasses = finalStructs,
                selfCrateAliases = mergedSelfCrateAliases,
                includedSubdirModuleMap = crateMetadata.includedSubdirModuleMap,
                rootSelfDirModuleAliases = crateMetadata.rootSelfDirModuleAliases,
                rootExternalModuleReexports = crateMetadata.rootExternalModuleReexports,
                crateTypeAliasDefaults = crateMetadata.typeAliasDefaults,
                crateOptionFnTypes = crateMetadata.optionFnTypes,
                crateNumericTypeKinds = crateMetadata.numericTypeKinds,
                cratePointerTypeAliases = crateMetadata.pointerTypeAliases,
                crateStructFieldTypes = crateMetadata.structFieldTypes,
                crateFnReturnTypes = crateMetadata.fnReturnTypes,
                crateSymbolSubpackages = crateMetadata.symbolSubpackages,
                crateSubpackageRawLeafNames = mergedSubpkgRawLeafNames,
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
                crateOpaqueFfiHandleStructs = crateMetadata.opaqueFfiHandleStructs,
                crateFnPtrTypeAliases = crateMetadata.fnPtrTypeAliases,
                externalCrateSymbolPackages = externalCrateMeta.symbolPackages,
                externalCrateTwoFieldResultFns = externalCrateMeta.twoFieldResultFns,
                externalCrateNullableReturnFns = externalCrateMeta.nullableReturnFns,
                externalCrateFnConstParams = externalCrateMeta.fnConstParams,
                externalCrateTupleStructArity = externalCrateMeta.tupleStructArity,
                externalEnumVariantTypeArity = externalCrateMeta.enumVariantTypeArity,
                externalUnitEnumVariants = externalCrateMeta.unitEnumVariants,
                externalCompanionExtensionPackages = externalCrateMeta.companionExtensionPackages,
                externalCrateFnReturnTypes = externalCrateMeta.fnReturnTypes,
                externalCrateFnParamSimpleTypes = externalCrateMeta.fnParamSimpleTypes,
                externalTraitConstTypes = externalCrateMeta.traitConstTypes,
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
            )

        val defaultFfiPascal =
            headerContext.projectFfiName
                ?: (headerContext.rootProjectNamespace ?: headerContext.projectNamespace)
                    ?.substringAfterLast('.')
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { KotlinNamingPolicy.Default.toTypeIdentifier(it, allowRawAbi = false) }

        fun emitInlineTestsIfPresent() {
            if (parsed.toStdout || entryDirective == "tests" || isCfgTestOnlyEntry) return
            val siblingTestDir = resolveSiblingCommonTestDir(outputPath, entryPartition) ?: return
            val normalizedInput = entry.inputPath.replace('\\', '/')
            val testStem = normalizedInput.substringAfterLast('/').substringBeforeLast('.')
            val baseSuiteName =
                if (isModRoot) {
                    val modBase = computeModuleRootPascalName(entry, finalNamespace, isTestRoot = false)
                    "${modBase}InlineTests"
                } else {
                    KotlinNamingPolicy.Default.toTypeIdentifier(testStem, allowRawAbi = false) + "InlineTests"
                }
            val testEntryCfgProfile =
                entryCfgProfile.copy(
                    enabledCfgFlags = entryCfgProfile.enabledCfgFlags + "test",
                    disabledCfgFlags = entryCfgProfile.disabledCfgFlags - "test",
                )
            val testCrateMetadata =
                if (metadataRoot != null || rawAbiMode || finalStructs || dirOutputMode) {
                    obtainCrateMetadata(entry, metadataRoot, rawAbiMode, finalStructs, testEntryCfgProfile)
                } else {
                    crateMetadata
                }
            val baseInlineHeader = headerContext.withCrateMetadata(testCrateMetadata)
            val inlineHeader =
                if (isModRoot) {
                    baseInlineHeader.copy(
                        portLintDirective = "none",
                        portLintSourcePath = null,
                        testClassName = baseSuiteName,
                    )
                } else {
                    baseInlineHeader.copy(testClassName = baseSuiteName)
                }
            val inlineTests = renderInlineRustTests(source, inlineHeader) ?: return
            val testPath = "$siblingTestDir/$baseSuiteName.kt"
            if (testPath == outputPath) return
            artifactWriter.emitRenderedUnit(
                targetPath = testPath,
                text = inlineTests.text,
                companionFiles = inlineTests.companionFiles,
                defaultFfiNamePascal = defaultFfiPascal,
                dryRunSummary = "${entry.inputPath} inline tests -> $testPath",
                writeSummary = "${entry.inputPath} inline tests -> $testPath; ${inlineTests.summary}",
            )
        }

        val prevRawAbi = TranslationSession.rawAbiMode
        val prevFinalStructs = TranslationSession.finalStructs
        TranslationSession.rawAbiMode = rawAbiMode
        TranslationSession.finalStructs = finalStructs
        try {
            if (isModRoot) {
                val isTestRoot = entryDirective == "tests"
                val modulePascalName = computeModuleRootPascalName(entry, finalNamespace, isTestRoot = isTestRoot)
                val chunks = translateModuleRootIntoFocusedChunks(source, modulePascalName, headerContext)
                emitInlineTestsIfPresent()
                if (chunks.isEmpty()) {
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
                    )
                }
                return
            }

            val result = renderSingleKotlinFile(source, headerContext)
            emitInlineTestsIfPresent()
            if (isBatchOutput &&
                !parsed.toStdout &&
                !hasEmittedKotlinDeclarations(result.text) &&
                result.companionFiles.isEmpty()
            ) {
                return
            }
            artifactWriter.emitRenderedUnit(
                targetPath = outputPath,
                text = result.text,
                companionFiles = result.companionFiles,
                defaultFfiNamePascal = defaultFfiPascal,
                dryRunSummary = "${entry.inputPath} -> $outputPath; ${result.summary}",
            )
            result.diagnostics.forEach(report)
        } finally {
            TranslationSession.rawAbiMode = prevRawAbi
            TranslationSession.finalStructs = prevFinalStructs
        }
    }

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

    if (batchFailures.isEmpty() && isBatchOutput && !parsed.dryRun && !parsed.toStdout) {
        artifactWriter.removeSupersededSplitOutputs(listKtFilesInDir, deleteKt)
    }
    artifactWriter.syncProjectMetadata(resolvedProjectNamespaceForCatalog)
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
