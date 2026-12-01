package io.github.kotlinmania.rustkotlin

internal class TestFilesHarness(
    val source: String = "",
    val extraFiles: Map<String, String> = emptyMap(),
    val existingOutputs: Set<String> = emptySet(),
    val existingOutputContents: Map<String, String> = emptyMap(),
    val directories: Map<String, List<String>> = emptyMap(),
    val rustKotlinProperties: RustKotlinProperties? = null,
) {
    val reads = mutableListOf<String>()
    val writes = linkedMapOf<String, String>()
    val forcedWrites = linkedMapOf<String, String>()
    val messages = mutableListOf<String>()

    fun run(vararg args: String) =
        runSingleFileCommand(
            arrayOf(*args),
            read = {
                reads += it
                extraFiles[it] ?: source
            },
            readExistingOrNull = { path -> writes[path] ?: existingOutputContents[path] },
            write = { path, text ->
                check(path !in existingOutputs && path !in existingOutputContents && writes.put(path, text) == null)
            },
            writeForce = { path, text ->
                forcedWrites[path] = text
                writes[path] = text
            },
            exists = { path -> path in existingOutputs || path in existingOutputContents || path in writes },
            isDirectory = { path -> path in directories },
            collectRustFiles = { roots ->
                roots.flatMap { r -> directories[r].orEmpty() }
            },
            report = { messages += it },
            resolveRustKotlinProperties = { rustKotlinProperties },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { emptyList() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateExportSources = { inp ->
                extraFiles.entries.mapNotNull { (k, v) -> if (k != inp && "macro_export" in v) v else null }
            },
            resolveCrateRawAbiMetadata = { _, _, raw, split ->
                if (extraFiles.isEmpty()) {
                    CrateRawAbiMetadata()
                } else {
                    buildCrateRawAbiMetadataFromSources(
                        sources = extraFiles.entries.map { it.key to it.value },
                        rawAbiMode = raw,
                        splitModuleRoots = split,
                        finalStructs = TranslationSession.finalStructs,
                    )
                }
            },
        )
}

private fun collectVirtualCrateExportSources(
    sources: Map<String, String>,
    inputPath: String?,
): List<String> {
    val normSources = sources.entries.associate { (k, v) -> k.replace('\\', '/') to v }
    val normIn = inputPath?.replace('\\', '/')
    val srcPrefix =
        normIn
            ?.substringBeforeLast("/src/", missingDelimiterValue = "")
            ?.takeIf { normIn.contains("/src/") }
            ?.plus("/src")
            ?: normIn?.substringBeforeLast('/', missingDelimiterValue = "")
    val libKey =
        listOfNotNull(srcPrefix?.let { "$it/lib.rs" }, "src/lib.rs", "lib.rs")
            .firstOrNull { it in normSources }
            ?: normSources.keys.firstOrNull { it.endsWith("/lib.rs") || it == "lib.rs" }
    if (libKey == null) {
        return normSources.entries.mapNotNull { (k, v) ->
            if (k != normIn && "macro_export" in v) v else null
        }
    }
    val modDeclRegex = Regex("""(?m)^\s*(?:pub(?:\s*\([^)]*\))?\s+)?mod\s+([A-Za-z_][A-Za-z0-9_]*)\s*;""")
    val visited = linkedSetOf<String>()
    val queue = ArrayDeque<String>()
    val out = mutableListOf<String>()
    queue += libKey
    while (queue.isNotEmpty()) {
        val cur = queue.removeFirst()
        if (!visited.add(cur)) continue
        val text = normSources[cur] ?: continue
        if (cur != normIn && "macro_export" in text) out += text
        val fileName = cur.substringAfterLast('/')
        val parentDir = cur.substringBeforeLast('/', missingDelimiterValue = "")
        val childBase =
            if (fileName == "lib.rs" || fileName == "mod.rs" || fileName == "main.rs") {
                parentDir
            } else {
                val stem = fileName.removeSuffix(".rs")
                if (parentDir.isEmpty()) stem else "$parentDir/$stem"
            }
        for (match in modDeclRegex.findAll(text)) {
            val modName = match.groupValues[1]
            val basePrefix = if (childBase.isEmpty()) modName else "$childBase/$modName"
            listOf("$basePrefix.rs", "$basePrefix/mod.rs")
                .firstOrNull { it in normSources }
                ?.let(queue::addLast)
        }
    }
    return out
}

internal fun runSplitCrateCommand(
    args: Array<String>,
    sources: Map<String, String>,
    dirRoot: String? = null,
    metadataStripPrefix: String? = null,
    macroSources: List<String> = emptyList(),
    flatFileModules: Set<String> = emptySet(),
    exportSources: List<String>? = null,
    finalStructsOverride: Boolean? = null,
    useCrateMetadata: Boolean = true,
    initialExistingFiles: Map<String, String> = emptyMap(),
    rustKotlinProperties: RustKotlinProperties? = null,
): LinkedHashMap<String, String> {
    val written = linkedMapOf<String, String>()
    written.putAll(initialExistingFiles)
    runSingleFileCommand(
        args = args,
        read = { path -> sources[path] ?: error("missing $path") },
        readExistingOrNull = { path -> written[path] },
        write = { path, text -> written[path] = text },
        writeForce = { path, text -> written[path] = text },
        exists = { path -> path in written },
        isDirectory = { dirRoot != null && it == dirRoot },
        collectRustFiles = { sources.keys.toList() },
        report = {},
        resolveRustKotlinProperties = { rustKotlinProperties },
        resolvePackageProperties = { null },
        resolveCrateMacroSources = { macroSources },
        resolveCrateFlatFileModules = { _, _ -> flatFileModules },
        resolveCrateExportSources = { inp -> exportSources ?: collectVirtualCrateExportSources(sources, inp) },
        resolveCrateRawAbiMetadata = { _, _, raw, split ->
            if (!useCrateMetadata) {
                CrateRawAbiMetadata()
            } else {
                val metaSources =
                    if (metadataStripPrefix != null) {
                        sources.entries.map { it.key.removePrefix(metadataStripPrefix) to it.value }
                    } else {
                        sources.entries.map { it.key to it.value }
                    }
                buildCrateRawAbiMetadataFromSources(
                    sources = metaSources,
                    rawAbiMode = raw,
                    splitModuleRoots = split,
                    finalStructs = finalStructsOverride ?: TranslationSession.finalStructs,
                )
            }
        },
    )
    return written
}
