package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.files.readBytes
import io.github.kotlinmania.io.files.writeBytes
import io.github.kotlinmania.io.files.Path as KmPath

/*
 * A crate's own C: the C sources, headers, assembly and prebuilt objects it ships beside its Rust.
 *
 * Cargo compiles them from the crate's folder. A port keeps no Rust crate, so they are written into the port when
 * the crate is translated, in the folder the port's build compiles C from.
 */

/** Where a port's build compiles C from. It gives the compiler this one folder to find headers in. */
internal const val CRATE_NATIVE_SOURCE_FOLDER = "src/native/interop/cinterop"

/** The files Cargo's build of a crate compiles: one object each. */
private val CRATE_NATIVE_COMPILED_EXTENSIONS = setOf("c", "S", "s")

/** The files that go through the C preprocessor, so an `#include` in them is read. */
private val CRATE_NATIVE_PREPROCESSED_EXTENSIONS = CRATE_NATIVE_COMPILED_EXTENSIONS + setOf("h", "inl", "inc")

/** Every file carried into the port: the above, assembly in NASM's syntax and the objects prebuilt from it. */
private val CRATE_NATIVE_CARRIED_EXTENSIONS = CRATE_NATIVE_PREPROCESSED_EXTENSIONS + setOf("asm", "o", "obj")

/** One file of the crate, by its path from the crate's root. [text] is null for a file that is not read. */
internal data class CrateNativeFile(
    val path: String,
    val text: String? = null,
)

/** A file written beside the crate's own: it compiles one of them. */
internal data class CrateNativeUnit(
    val fileName: String,
    val content: String,
)

/**
 * Where a crate's C goes in a port.
 *
 * [destinations] gives each carried file's path under [CRATE_NATIVE_SOURCE_FOLDER], by its path in the crate.
 * [problems] is empty when the layout holds; otherwise nothing is to be written.
 */
internal data class CrateNativeSourcePlan(
    val includeRoots: List<String>,
    val destinations: Map<String, String>,
    val units: List<CrateNativeUnit>,
    val problems: List<String>,
) {
    val isEmpty: Boolean get() = destinations.isEmpty()
}

internal fun isCrateNativeCarriedPath(path: String): Boolean = path.substringAfterLast('.', "") in CRATE_NATIVE_CARRIED_EXTENSIONS

/** A licence text, by its file name: it goes wherever the files it covers go. */
internal fun isCrateLicencePath(path: String): Boolean {
    val name = path.substringAfterLast('/').uppercase()
    return name.startsWith("LICENSE") || name.startsWith("LICENCE") || name.startsWith("COPYING") || name.startsWith("NOTICE")
}

internal fun isCrateNativePreprocessedPath(path: String): Boolean =
    path.substringAfterLast('.', "") in CRATE_NATIVE_PREPROCESSED_EXTENSIONS

/**
 * Lays a crate's C out for a port's build.
 *
 * The build compiles the files at the top of its folder and finds headers from that folder alone, where Cargo's
 * build script names each source and each folder of headers. So:
 * - a folder the crate's C includes from has its files written at the top, where the one header path finds them;
 * - every other file keeps its path from the crate's root;
 * - each C source, and each assembly source that is not at the top, gets a unit at the top that includes it. One
 *   file to a unit, as Cargo compiles them: two of a crate's C files may define the same private name.
 *
 * A licence text in a folder below the crate's root is carried with the C that folder holds; the licences at the
 * root are the port's own already.
 *
 * A crate with nothing to compile has no plan. The crate's build script is not read: every C and assembly source
 * the crate ships is compiled, and each is expected to leave itself out where it does not apply, as a published
 * crate's C does.
 */
internal fun planCrateNativeSources(files: List<CrateNativeFile>): CrateNativeSourcePlan {
    val sources = files.filter { isCrateNativeCarriedPath(it.path) }
    if (sources.none { it.path.substringAfterLast('.', "") in CRATE_NATIVE_COMPILED_EXTENSIONS }) {
        return CrateNativeSourcePlan(emptyList(), emptyMap(), emptyList(), emptyList())
    }
    val licences =
        files.filter { file ->
            val folder = parentRelativePath(file.path)
            isCrateLicencePath(file.path) && folder.isNotEmpty() && sources.any { it.path.startsWith("$folder/") }
        }
    val carried = (sources + licences).sortedBy { it.path }
    val paths = carried.map { it.path }.toSet()
    val problems = mutableListOf<String>()

    data class Include(
        val from: String,
        val target: String,
        val resolved: String,
        val throughRoot: Boolean,
    )

    val includes = mutableListOf<Include>()
    val roots = linkedSetOf<String>()
    for (file in carried) {
        val text = file.text ?: continue
        for (target in scanIncludeTargets(text)) {
            val beside = normalizeRelativePath(joinRelativePath(parentRelativePath(file.path), target))
            if (beside != null && beside in paths) {
                includes += Include(file.path, target, beside, throughRoot = false)
                continue
            }
            val candidates = paths.filter { it == target || it.endsWith("/$target") }
            when (candidates.size) {
                0 -> {}
                1 -> {
                    val root = candidates[0].dropLast(target.length).trimEnd('/')
                    if (root.isNotEmpty()) roots += root
                    includes += Include(file.path, target, candidates[0], throughRoot = true)
                }
                else ->
                    problems +=
                        "${file.path} includes $target, which the crate has at ${candidates.joinToString(", ")}"
            }
        }
    }

    val rootsLongestFirst = roots.sortedByDescending { it.length }
    val destinations = linkedMapOf<String, String>()
    val sourceOfDestination = hashMapOf<String, String>()
    for (file in carried) {
        val root = rootsLongestFirst.firstOrNull { file.path.startsWith("$it/") }
        val destination = if (root == null) file.path else file.path.substring(root.length + 1)
        val earlier = sourceOfDestination.put(destination, file.path)
        if (earlier != null) problems += "$earlier and ${file.path} would both be written to $destination"
        destinations[file.path] = destination
    }

    for (include in includes) {
        val from = destinations.getValue(include.from)
        val wanted = destinations.getValue(include.resolved)
        val beside = normalizeRelativePath(joinRelativePath(parentRelativePath(from), include.target))
        if (beside != wanted && include.target != wanted) {
            problems += "${include.from} includes ${include.target}, which is not found once ${include.resolved} is at $wanted"
        }
    }

    val units = mutableListOf<CrateNativeUnit>()
    val unitNames = hashSetOf<String>()
    for ((source, destination) in destinations) {
        val extension = destination.substringAfterLast('.', "")
        val atTop = '/' !in destination
        val name =
            when {
                extension == "c" && !(atTop && destination.endsWith("_wrapper.c")) ->
                    "csrc_${crateNativeUnitSlug(destination)}_wrapper.c"
                (extension == "S" || extension == "s") && !atTop -> "csrc_${crateNativeUnitSlug(destination)}.$extension"
                else -> continue
            }
        if (!unitNames.add(name) || name in sourceOfDestination) {
            problems += "the unit for $source would be written over another file, $name"
            continue
        }
        units +=
            CrateNativeUnit(
                fileName = name,
                content = "/* Compiles $destination by itself, as Cargo's build of the crate does. */\n#include \"$destination\"\n",
            )
    }
    return CrateNativeSourcePlan(roots.sorted(), destinations, units, problems)
}

/** The targets of the `#include` lines in [text], in order. A target a macro gives is not one of them. */
internal fun scanIncludeTargets(text: String): List<String> {
    val targets = mutableListOf<String>()
    for (line in text.lineSequence()) {
        var i = 0
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
        if (i >= line.length || line[i] != '#') continue
        i++
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
        if (!line.startsWith("include", i)) continue
        i += "include".length
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
        if (i >= line.length) continue
        val close =
            when (line[i]) {
                '<' -> '>'
                '"' -> '"'
                else -> continue
            }
        val end = line.indexOf(close, i + 1)
        if (end > i + 1) targets += line.substring(i + 1, end)
    }
    return targets
}

private fun crateNativeUnitSlug(destination: String): String {
    val stem = destination.substringBeforeLast('.')
    val sb = StringBuilder()
    for (ch in stem) {
        if (ch.isLetterOrDigit()) {
            sb.append(ch.lowercaseChar())
        } else if (sb.isNotEmpty() && sb.last() != '_') {
            sb.append('_')
        }
    }
    return sb.toString().trimEnd('_')
}

private fun parentRelativePath(path: String): String = path.substringBeforeLast('/', "")

private fun joinRelativePath(parent: String, child: String): String = if (parent.isEmpty()) child else "$parent/$child"

/** [path] without `.` and `..` segments, or null when it leaves the folder it is relative to. */
private fun normalizeRelativePath(path: String): String? {
    val out = ArrayList<String>()
    for (segment in path.split('/')) {
        when (segment) {
            "", "." -> {}
            ".." -> if (out.isEmpty()) return null else out.removeAt(out.size - 1)
            else -> out += segment
        }
    }
    return out.joinToString("/")
}

/** The nearest folder at or above [inputPath] that holds a `Cargo.toml`: the root of the crate being translated. */
internal fun findCrateRootOnDisk(inputPath: String): KmPath? {
    var current: KmPath? = KmPath(inputPath)
    if (current != null && !isKmDirectory(current)) current = current.parent
    while (current != null) {
        if (isKmRegularFile(KmPath(current, "Cargo.toml"))) return current
        current = current.parent
    }
    return null
}

/** The files of the crate at [crateRoot] that a port carries, each with its text where an `#include` is read. */
internal fun readCrateNativeFilesFromDisk(crateRoot: KmPath): List<CrateNativeFile> {
    val files = mutableListOf<CrateNativeFile>()
    val pending = ArrayDeque<Pair<KmPath, String>>()
    pending.addLast(crateRoot to "")
    while (pending.isNotEmpty()) {
        val (dir, relative) = pending.removeFirst()
        for (entry in SystemFileSystem.list(dir).sortedBy { it.name }) {
            val name = entry.name
            val entryRelative = joinRelativePath(relative, name)
            when {
                isKmDirectory(entry) -> if (!name.startsWith(".") && name != "target") pending.addLast(entry to entryRelative)
                isCrateLicencePath(name) -> files += CrateNativeFile(entryRelative)
                !isCrateNativeCarriedPath(name) -> {}
                isCrateNativePreprocessedPath(name) -> files += CrateNativeFile(entryRelative, readKmFileText(entry))
                else -> files += CrateNativeFile(entryRelative)
            }
        }
    }
    return files
}

/**
 * Writes the C of the crate at [crateRoot] into the port at [portRoot], and says what it wrote.
 *
 * Each carried file is copied byte for byte: its text is not this program's to re-encode.
 */
internal fun writeCrateNativeSourcesToPort(
    crateRoot: KmPath,
    portRoot: String,
    writeForce: (String, String) -> Unit,
    report: (String) -> Unit,
) {
    val plan = planCrateNativeSources(readCrateNativeFilesFromDisk(crateRoot))
    if (plan.isEmpty) return
    val folder = "${portRoot.replace('\\', '/').trimEnd('/')}/$CRATE_NATIVE_SOURCE_FOLDER"
    if (plan.problems.isNotEmpty()) {
        report("note: the crate's C was not written to $folder:")
        plan.problems.forEach { report("note:   $it") }
        return
    }
    for ((source, destination) in plan.destinations) {
        val to = KmPath("$folder/$destination")
        to.parent?.let { SystemFileSystem.createDirectories(it, mustCreate = false) }
        SystemFileSystem.writeBytes(to, SystemFileSystem.readBytes(KmPath(crateRoot, source)))
    }
    for (unit in plan.units) writeForce("$folder/${unit.fileName}", unit.content)
    report("crate C [${plan.destinations.size} files, ${plan.units.size} units] -> $folder")
}
