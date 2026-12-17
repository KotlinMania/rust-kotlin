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

/**
 * Where a port's build compiles the C of its JNI library from: every C file at the top of this folder goes into
 * the one library, each compiled by itself. The compiler is given [CRATE_NATIVE_SOURCE_FOLDER] to find headers in
 * too, and the build takes the assembly at the top of that folder itself.
 */
internal const val CRATE_NATIVE_JNI_FOLDER = "src/jvm/jvmMain/c"

/** The files Cargo's build of a crate compiles: one object each. */
private val CRATE_NATIVE_COMPILED_EXTENSIONS = setOf("c", "S", "s")

/** The files that go through the C preprocessor, so an `#include` in them is read. */
private val CRATE_NATIVE_PREPROCESSED_EXTENSIONS = CRATE_NATIVE_COMPILED_EXTENSIONS + setOf("h", "inl", "inc")

/** The objects a crate ships already assembled. */
private val CRATE_NATIVE_OBJECT_EXTENSIONS = setOf("o", "obj")

/** Every file carried into the port: the above, assembly in NASM's syntax and the objects prebuilt from it. */
private val CRATE_NATIVE_CARRIED_EXTENSIONS = CRATE_NATIVE_PREPROCESSED_EXTENSIONS + setOf("asm") + CRATE_NATIVE_OBJECT_EXTENSIONS

/**
 * The folder under [CRATE_NATIVE_SOURCE_FOLDER] that holds what is already built for one target, each target in a
 * folder of its Kotlin/Native name. A port's build links the objects at the top of a target's folder into what it
 * builds for that target.
 */
internal const val CRATE_NATIVE_TARGETS_FOLDER = "targets"

/**
 * What a prebuilt object is built for, as its own header says it: [os] and [architecture] in Rust's names for
 * `target_os` and `target_arch`.
 */
internal data class CratePrebuiltObjectTarget(
    val os: String,
    val architecture: String,
) {
    /** The Kotlin/Native target a port links the object for; null where Kotlin/Native has no such target. */
    val konanTargetName: String?
        get() = if (os == "windows" && architecture == "x86_64") "mingw_x64" else null
}

/** The machines a COFF object names in its first two bytes, by Rust's name for the architecture. */
private val COFF_MACHINE_ARCHITECTURES =
    mapOf(
        0x8664 to "x86_64",
        0x014C to "x86",
        0xAA64 to "aarch64",
        0x01C4 to "arm",
    )

private const val COFF_HEADER_SIZE = 20
private const val COFF_OPTIONAL_HEADER_SIZE_OFFSET = 16

/**
 * What the object that begins with [header] is built for, or null when the header does not say.
 *
 * A COFF object is linked into Windows programs alone, and names its machine. It has no magic number, so the rest
 * of the header is checked too: an object has sections and no optional header. An object in ELF or Mach-O form
 * does not name one operating system in its header, so it has no reading here.
 */
internal fun cratePrebuiltObjectTarget(header: ByteArray): CratePrebuiltObjectTarget? {
    if (header.size < COFF_HEADER_SIZE) return null

    fun u16(offset: Int): Int = (header[offset].toInt() and 0xFF) or ((header[offset + 1].toInt() and 0xFF) shl 8)

    val architecture = COFF_MACHINE_ARCHITECTURES[u16(0)] ?: return null
    val sectionCount = u16(2)
    if (sectionCount == 0 || u16(COFF_OPTIONAL_HEADER_SIZE_OFFSET) != 0) return null
    return CratePrebuiltObjectTarget(os = "windows", architecture = architecture)
}

/**
 * One file of the crate, by its path from the crate's root. [text] is null for a file that is not read.
 * [prebuiltFor] is what a prebuilt object is built for, where its header says.
 */
internal data class CrateNativeFile(
    val path: String,
    val text: String? = null,
    val prebuiltFor: CratePrebuiltObjectTarget? = null,
)

/** A prebuilt object of the crate: where it is written under [CRATE_NATIVE_SOURCE_FOLDER], and what it is for. */
internal data class CratePrebuiltObject(
    val destination: String,
    val target: CratePrebuiltObjectTarget,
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
 * [units] are written there too, and [jniUnits] under [CRATE_NATIVE_JNI_FOLDER]: the same C sources, for the JNI
 * library. [prebuiltObjects] are the objects whose header says what they are built for. [problems] is empty when
 * the layout holds; otherwise nothing is to be written.
 */
internal data class CrateNativeSourcePlan(
    val includeRoots: List<String>,
    val destinations: Map<String, String>,
    val units: List<CrateNativeUnit>,
    val problems: List<String>,
    val jniUnits: List<CrateNativeUnit> = emptyList(),
    val prebuiltObjects: List<CratePrebuiltObject> = emptyList(),
) {
    val isEmpty: Boolean get() = destinations.isEmpty()

    /** The prebuilt objects a port's build links: those for a target Kotlin/Native has. */
    val linkedPrebuiltObjects: List<CratePrebuiltObject>
        get() = prebuiltObjects.filter { it.target.konanTargetName != null }

    /**
     * What a library made of the crate's C compiles, by path under [CRATE_NATIVE_SOURCE_FOLDER]: each unit, and the
     * assembly at the top of the folder. The Node addon is built from a list of sources, and this is the list.
     */
    val compiledSources: List<String>
        get() =
            (units.map { it.fileName } + destinations.values.filter { '/' !in it && (it.endsWith(".S") || it.endsWith(".s")) }).sorted()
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
 * A prebuilt object goes into the folder of the target its header names, where the build links it: the crate's
 * build script links it for that target in place of assembling. An object for a target Kotlin/Native does not
 * have, or one whose header does not say, keeps its place and is linked nowhere.
 *
 * A crate with nothing to compile has no plan. [sourceArchitectures] is what the crate's build script says of the
 * sources it compiles for some architectures only (see [readBuildScriptSourceArchitectures]): the unit of such a
 * source compiles it for those. Every other source the crate ships is compiled for every target, and is expected
 * to leave itself out where it does not apply, as a published crate's C does.
 */
internal fun planCrateNativeSources(
    files: List<CrateNativeFile>,
    sourceArchitectures: Map<String, Set<String>> = emptyMap(),
): CrateNativeSourcePlan {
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
    val prebuiltObjects = mutableListOf<CratePrebuiltObject>()
    for (file in carried) {
        val root = rootsLongestFirst.firstOrNull { file.path.startsWith("$it/") }
        val konanTargetName = file.prebuiltFor?.konanTargetName
        val destination =
            when {
                konanTargetName != null -> "$CRATE_NATIVE_TARGETS_FOLDER/$konanTargetName/${file.path.substringAfterLast('/')}"
                root == null -> file.path
                else -> file.path.substring(root.length + 1)
            }
        val earlier = sourceOfDestination.put(destination, file.path)
        if (earlier != null) problems += "$earlier and ${file.path} would both be written to $destination"
        destinations[file.path] = destination
        file.prebuiltFor?.let { prebuiltObjects += CratePrebuiltObject(destination, it) }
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
    val jniUnits = mutableListOf<CrateNativeUnit>()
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
        val content = crateNativeUnitContent(destination, sourceArchitectures[source])
        units += CrateNativeUnit(fileName = name, content = content)
        if (extension == "c") jniUnits += CrateNativeUnit(fileName = "csrc_${crateNativeUnitSlug(destination)}.c", content = content)
    }
    return CrateNativeSourcePlan(roots.sorted(), destinations, units, problems, jniUnits, prebuiltObjects)
}

/** A unit: it compiles the source at [destination], for [architectures] alone when the crate's build says so. */
private fun crateNativeUnitContent(destination: String, architectures: Set<String>?): String {
    val condition =
        architectures
            .orEmpty()
            .sorted()
            .mapNotNull(::cArchitectureExpression)
            .joinToString(" || ")
    if (condition.isEmpty()) {
        return "/* Compiles $destination by itself, as Cargo's build of the crate does. */\n#include \"$destination\"\n"
    }
    return "/* Compiles $destination by itself, for the architectures the crate's build script compiles it for. */\n" +
        "#if $condition\n#include \"$destination\"\n#endif\n"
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

/** What C and assembly sources say of names: the ones they define for the linker, and the ones they rename. */
internal class CDefinedNames {
    val defined = hashSetOf<String>()

    /** `#define A B`, where both are names: a definition of `A` is a definition of `B` once preprocessed. */
    val renames = hashMapOf<String, MutableSet<String>>()

    /**
     * Every name a linker finds: each defined name, what the renames turn it into, and each without the leading
     * underscore an Apple object file gives a C name.
     */
    fun linkerNames(): Set<String> {
        val all = HashSet(defined)
        val pending = ArrayDeque(defined)
        while (pending.isNotEmpty()) {
            for (renamed in renames[pending.removeFirst()].orEmpty()) {
                if (all.add(renamed)) pending.addLast(renamed)
            }
        }
        for (name in all.toList()) {
            if (name.length > 1 && name[0] == '_') all += name.substring(1)
        }
        return all
    }
}

private val C_ATTRIBUTE_WORDS = setOf("__attribute__", "__declspec", "__asm__", "__asm")

/** [text] with each comment a space, each string or character constant a `0`, and continued lines joined. */
private fun withoutCCommentsAndLiterals(text: String): String {
    val out = StringBuilder(text.length)
    var i = 0
    val n = text.length
    while (i < n) {
        val ch = text[i]
        when {
            ch == '/' && i + 1 < n && text[i + 1] == '*' -> {
                val end = text.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                out.append(' ')
                for (k in i until end) if (text[k] == '\n') out.append('\n')
                i = end
            }
            ch == '/' && i + 1 < n && text[i + 1] == '/' -> {
                out.append(' ')
                i = text.indexOf('\n', i).let { if (it < 0) n else it }
            }
            ch == '"' || ch == '\'' -> {
                var j = i + 1
                while (j < n && text[j] != ch && text[j] != '\n') j += if (text[j] == '\\') 2 else 1
                out.append(" 0 ")
                i = if (j < n && text[j] == ch) j + 1 else minOf(j, n)
            }
            ch == '\\' && i + 1 < n && text[i + 1] == '\n' -> {
                out.append(' ')
                i += 2
            }
            else -> {
                out.append(ch)
                i++
            }
        }
    }
    return out.toString()
}

private fun isCNameStart(ch: Char): Boolean = ch == '_' || ch.isLetter()

private fun isCNamePart(ch: Char): Boolean = ch == '_' || ch.isLetterOrDigit()

/** The name that starts at [start] in [line], or null. */
private fun cNameAt(line: String, start: Int): String? {
    if (start >= line.length || !isCNameStart(line[start])) return null
    var end = start + 1
    while (end < line.length && isCNamePart(line[end])) end++
    return line.substring(start, end)
}

private fun skipBlanks(line: String, from: Int): Int {
    var i = from
    while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
    return i
}

/**
 * Reads the names one C, header or assembly file defines into [into].
 *
 * In C: a function with a body and a variable defined at the top level, unless `static`. In assembly: a name a
 * `.globl` line gives. In both: a `#define` of one name as another. A declaration defines nothing, so a library
 * function the file only calls is not among them.
 */
internal fun scanCDefinedNames(text: String, isAssembly: Boolean, into: CDefinedNames) {
    val code = StringBuilder()
    for (rawLine in withoutCCommentsAndLiterals(text).lineSequence()) {
        val start = skipBlanks(rawLine, 0)
        if (start < rawLine.length && rawLine[start] == '#') {
            val word = skipBlanks(rawLine, start + 1)
            if (rawLine.startsWith("define", word)) {
                val from = cNameAt(rawLine, skipBlanks(rawLine, word + "define".length))
                if (from != null) {
                    val afterFrom = rawLine.indexOf(from, word + "define".length) + from.length
                    // A name directly followed by a parenthesis is a macro with parameters, not a rename.
                    if (afterFrom >= rawLine.length || rawLine[afterFrom] != '(') {
                        val toStart = skipBlanks(rawLine, afterFrom)
                        val to = cNameAt(rawLine, toStart)
                        if (to != null && skipBlanks(rawLine, toStart + to.length) == rawLine.length) {
                            into.renames.getOrPut(from) { hashSetOf() } += to
                        }
                    }
                }
            }
            continue
        }
        if (isAssembly) {
            val directive =
                if (rawLine.startsWith(".globl", start)) {
                    ".globl"
                } else if (rawLine.startsWith(".global", start)) {
                    ".global"
                } else {
                    null
                }
            if (directive != null) {
                val nameStart = skipBlanks(rawLine, start + directive.length)
                if (nameStart > start + directive.length) {
                    var end = nameStart
                    while (end < rawLine.length && !rawLine[end].isWhitespace() && rawLine[end] != ',') end++
                    if (end > nameStart) into.defined += rawLine.substring(nameStart, end)
                }
            }
            continue
        }
        code.append(rawLine).append('\n')
    }
    if (!isAssembly) scanCTopLevelDefinitions(code, into)
}

private fun scanCTopLevelDefinitions(code: CharSequence, into: CDefinedNames) {
    var depth = 0
    var paren = 0
    var inFunctionBody = false

    // One statement at the top level, up to its `;` or the end of a function's body.
    var previous = ""
    var beforePrevious = ""
    var tokenCount = 0
    var candidate: String? = null
    var afterParameters = false
    var sawParenthesis = false
    var sawAssignmentOrBracket = false
    var isStatic = false
    var isExtern = false
    var isTypedef = false

    fun endStatement() {
        previous = ""
        beforePrevious = ""
        tokenCount = 0
        candidate = null
        afterParameters = false
        sawParenthesis = false
        sawAssignmentOrBracket = false
        isStatic = false
        isExtern = false
        isTypedef = false
    }

    fun token(text: String) {
        beforePrevious = previous
        previous = text
        tokenCount++
    }

    var i = 0
    val n = code.length
    while (i < n) {
        val ch = code[i]
        if (ch.isWhitespace()) {
            i++
            continue
        }
        val text: String
        if (isCNameStart(ch)) {
            var end = i + 1
            while (end < n && isCNamePart(code[end])) end++
            text = code.substring(i, end)
            i = end
        } else {
            text = ch.toString()
            i++
        }
        if (depth > 0) {
            if (text == "{") {
                depth++
            } else if (text == "}") {
                depth--
                if (depth == 0 && inFunctionBody) {
                    inFunctionBody = false
                    endStatement()
                }
            }
            continue
        }
        when {
            text == "(" -> {
                if (paren == 0 && previous.isNotEmpty() && isCNameStart(previous[0]) && previous !in C_ATTRIBUTE_WORDS) candidate = previous
                paren++
                sawParenthesis = true
                afterParameters = false
                token(text)
            }
            text == ")" -> {
                if (paren > 0) paren--
                if (paren == 0) afterParameters = true
                token(text)
            }
            paren > 0 -> token(text)
            text == "{" -> {
                val name = candidate
                if (afterParameters && name != null) {
                    inFunctionBody = true
                    if (!isStatic && !isTypedef) into.defined += name
                }
                depth++
            }
            text == "=" || text == "[" || text == ";" -> {
                val named = previous.isNotEmpty() && isCNameStart(previous[0])
                val typed = beforePrevious == "*" || (beforePrevious.isNotEmpty() && isCNameStart(beforePrevious[0]))
                if (named && typed && tokenCount >= 2 && !sawParenthesis && !sawAssignmentOrBracket &&
                    beforePrevious != "struct" && beforePrevious != "union" && beforePrevious != "enum" &&
                    !isStatic && !isExtern && !isTypedef
                ) {
                    into.defined += previous
                }
                if (text == ";") {
                    endStatement()
                } else {
                    sawAssignmentOrBracket = true
                    token(text)
                }
            }
            else -> {
                when (text) {
                    "static" -> isStatic = true
                    "extern" -> isExtern = true
                    "typedef" -> isTypedef = true
                }
                afterParameters = false
                token(text)
            }
        }
    }
}

/** Every name the carried C, headers and assembly of [files] define for the linker. */
internal fun crateNativeSymbolNames(files: List<CrateNativeFile>, plan: CrateNativeSourcePlan): Set<String> {
    val names = CDefinedNames()
    for (file in files) {
        if (file.path !in plan.destinations) continue
        val text = file.text ?: continue
        scanCDefinedNames(text, isAssembly = file.path.endsWith(".S") || file.path.endsWith(".s"), into = names)
    }
    return names.linkerNames()
}

/** The name of the definition file that links the crate's compiled C into what uses the bindings. */
internal fun crateNativeDefFileName(ffiNamePascal: String): String = "${ffiNamePascal}Csrc.def"

/**
 * The definition file for the crate's own C: it binds nothing and names the archives the build makes of it.
 *
 * The build archives each unit by itself, and puts the assembly at the top of the folder, and a target's prebuilt
 * objects, into the archive named for the project. The bindings call into these, so one definition file carries
 * them all.
 */
internal fun buildCrateNativeDefContent(
    projectNamespace: String,
    ffiNameLower: String,
    plan: CrateNativeSourcePlan,
): String {
    val archives = mutableListOf<String>()
    val assemblyAtTop =
        plan.destinations.values.any { '/' !in it && (it.endsWith(".S") || it.endsWith(".s")) } ||
            plan.units.any { it.fileName.endsWith(".S") || it.fileName.endsWith(".s") }
    if (assemblyAtTop || plan.linkedPrebuiltObjects.isNotEmpty()) archives += "${ffiNameLower}_wrapper.a"
    plan.units.filter { it.fileName.endsWith("_wrapper.c") }.mapTo(archives) { it.fileName.removeSuffix(".c") + ".a" }
    return buildString {
        append("# The crate's own C and assembly, compiled from this folder: no declarations, only what the bindings link.\n")
        append("package = ").append(projectNamespace).append(".csrc.cinterop\n")
        append("staticLibraries = ").append(archives.joinToString(" ")).append('\n')
    }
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
                name.substringAfterLast('.', "") in CRATE_NATIVE_OBJECT_EXTENSIONS ->
                    files += CrateNativeFile(entryRelative, prebuiltFor = cratePrebuiltObjectTarget(SystemFileSystem.readBytes(entry)))
                else -> files += CrateNativeFile(entryRelative)
            }
        }
    }
    return files
}

private val C_IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")

/** What a crate ships beside its Rust, read once: its files, where they go, and the names they define. */
internal class CrateNativeSources(
    val crateRoot: KmPath,
    val files: List<CrateNativeFile>,
    val plan: CrateNativeSourcePlan,
) {
    /** Whether the port gets the crate's C: there is some, and the layout holds. */
    val isWritable: Boolean get() = !plan.isEmpty && plan.problems.isEmpty()

    val symbolNames: Set<String> by lazy { if (isWritable) crateNativeSymbolNames(files, plan) else emptySet() }

    private val namesInC: Set<String> by lazy {
        if (!isWritable) return@lazy emptySet()
        files
            .filter { it.path in plan.destinations && !it.path.endsWith(".S") && !it.path.endsWith(".s") }
            .flatMapTo(hashSetOf()) { file -> C_IDENTIFIER.findAll(file.text.orEmpty()).map { it.value } }
    }

    /** Whether the crate's C, not its assembly, names [symbol]. */
    fun namesInC(symbol: String): Boolean = symbol in namesInC

    /**
     * The C condition under which the crate's Rust names each identifier it does not name everywhere. A binding to
     * a function the C defines is compiled as a call under that condition: elsewhere the Rust has no call, and the
     * C may have no function.
     */
    val nameConditions: Map<String, String> by lazy {
        if (isWritable) rustNameCConditions(readCrateRustSourcesFromDisk(crateRoot)) else emptyMap()
    }
}

/** The text of every Rust file of the crate at [crateRoot]. */
internal fun readCrateRustSourcesFromDisk(crateRoot: KmPath): List<String> {
    val sources = mutableListOf<String>()
    val pending = ArrayDeque<KmPath>()
    pending.addLast(crateRoot)
    while (pending.isNotEmpty()) {
        for (entry in SystemFileSystem.list(pending.removeFirst()).sortedBy { it.name }) {
            val name = entry.name
            when {
                isKmDirectory(entry) -> if (!name.startsWith(".") && name != "target") pending.addLast(entry)
                name.endsWith(".rs") -> sources += readKmFileText(entry)
            }
        }
    }
    return sources
}

internal fun readCrateNativeSourcesFromDisk(crateRoot: KmPath): CrateNativeSources {
    val files = readCrateNativeFilesFromDisk(crateRoot)
    val buildScript = KmPath(crateRoot, "build.rs")
    val sourceArchitectures =
        if (isKmRegularFile(buildScript)) readBuildScriptSourceArchitectures(readKmFileText(buildScript)) else emptyMap()
    return CrateNativeSources(crateRoot, files, planCrateNativeSources(files, sourceArchitectures))
}

/**
 * Writes the C of a crate into the port at [portRoot], and says what it wrote.
 *
 * Each carried file is copied byte for byte: its text is not this program's to re-encode. [portProperties] is the
 * port's `gradle.properties`, which names the project for the definition file that links the compiled C.
 */
internal fun writeCrateNativeSourcesToPort(
    sources: CrateNativeSources,
    portRoot: String,
    portProperties: String?,
    writeForce: (String, String) -> Unit,
    report: (String) -> Unit,
) {
    val plan = sources.plan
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
        SystemFileSystem.writeBytes(to, SystemFileSystem.readBytes(KmPath(sources.crateRoot, source)))
    }
    for (unit in plan.units) writeForce("$folder/${unit.fileName}", unit.content)
    report("crate C [${plan.destinations.size} files, ${plan.units.size} units] -> $folder")
    for ((konanTargetName, objects) in plan.linkedPrebuiltObjects.groupBy { it.target.konanTargetName }) {
        report("crate prebuilt objects [${objects.size} for $konanTargetName] -> $folder/$CRATE_NATIVE_TARGETS_FOLDER/$konanTargetName")
    }
    val unlinked = plan.prebuiltObjects.size - plan.linkedPrebuiltObjects.size
    val unread = sources.files.count { it.path in plan.destinations && it.prebuiltFor == null && it.path.substringAfterLast('.', "") in CRATE_NATIVE_OBJECT_EXTENSIONS }
    if (unlinked > 0) report("note: $unlinked prebuilt objects are for a target Kotlin/Native does not have: carried, linked nowhere")
    if (unread > 0) report("note: $unread prebuilt objects do not say what they are built for: carried, linked nowhere")
    if (plan.jniUnits.isNotEmpty()) {
        val jniFolder = "${portRoot.replace('\\', '/').trimEnd('/')}/$CRATE_NATIVE_JNI_FOLDER"
        for (unit in plan.jniUnits) writeForce("$jniFolder/${unit.fileName}", unit.content)
        report("crate C for JNI [${plan.jniUnits.size} units] -> $jniFolder")
    }

    val properties = portProperties?.let { parsePropertiesMap(it).first }.orEmpty()
    val ffiName = properties["project.ffi.name"]?.trim().orEmpty()
    val namespace = properties["project.namespace"]?.trim().orEmpty()
    if (ffiName.isEmpty() || namespace.isEmpty()) {
        report("note: the crate's C is linked by no definition file: gradle.properties names no project.ffi.name or project.namespace")
        return
    }
    val defName = crateNativeDefFileName(ffiName)
    writeForce("$folder/$defName", buildCrateNativeDefContent(namespace, ffiName.lowercase(), plan))
    report("crate C link -> $folder/$defName")
}
