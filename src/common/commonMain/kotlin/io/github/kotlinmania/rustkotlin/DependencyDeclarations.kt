package io.github.kotlinmania.rustkotlin

/** A function that the Kotlin port of a dependency declares in a class, or in the companion of one. */
internal class DependencyFunction(
    val owner: String,
    val ownerTypeParameters: List<String>,
    val name: String,
    val typeParameters: List<String>,
    /** The types of the parameters without a default value, as Kotlin writes them. */
    val parameters: List<String>,
    val returns: String,
    val isOfCompanion: Boolean,
)

/**
 * The functions of a dependency as the Rust declarations that they are ported from, for [TypeInference] to read as it
 * reads those of the crate. A type that does not tell which Rust type it stands for, as `Int` does not, is left out.
 */
internal fun dependencyDeclarations(crate: String, functions: List<DependencyFunction>): CrateFile? {
    val declared =
        functions
            .groupBy { Triple(it.owner, it.name, it.isOfCompanion) }
            .flatMap { (_, overloads) -> overloads.filter { overloads.size == 1 || it.isOfCompanion } }
            .filter { it.name !in KOTLIN_ONLY }
            .groupBy { it.owner }
    val structs = declared.map { (owner, of) -> "pub struct $owner${of.first().ownerTypeParameters.bracketed()};" }
    val impls = declared.values.flatten().mapNotNull(::implementationOf)
    if (impls.isEmpty()) return null
    return parsed(structs + impls)?.let { CrateFile(listOf(DEPENDENCY + crate), it) }
        ?: parsed(structs + impls.filter { parsed(listOf(it)) != null })?.let { CrateFile(listOf(DEPENDENCY + crate), it) }
}

/** What the name of a dependency begins with where it is the module of its declarations. */
internal const val DEPENDENCY = "::"

private fun parsed(items: List<String>): io.github.kotlinmania.syn.File? =
    lexTokenStreamOrNull(items.joinToString("\n"))?.let(SynAstFragmentParser::parseRawFile)

private fun implementationOf(function: DependencyFunction): String? {
    val parameters = function.parameters.map { rustTypeOf(it) ?: return null }
    val returns = rustTypeOf(function.returns) ?: return null
    val inputs = listOfNotNull(if (function.isOfCompanion) null else "&self") + parameters.mapIndexed { at, type -> "p$at: $type" }
    val name = function.name.replace(Regex("[A-Z]")) { "_" + it.value.lowercase() }
    val own = function.ownerTypeParameters.bracketed()
    return "impl$own ${function.owner}$own { pub fn $name${function.typeParameters.bracketed()}(${inputs.joinToString(", ")}) -> $returns { } }"
}

private fun List<String>.bracketed(): String = if (isEmpty()) "" else joinToString(", ", "<", ">")

/** The Rust type that a port writes as [kotlin], or null where [kotlin] is none that a port writes. */
private fun rustTypeOf(kotlin: String): String? {
    val text = kotlin.trim()
    val arrow = topLevelArrow(text)
    if (arrow >= 0) {
        val inputs = text.take(arrow).trim().removeSurrounding("(", ")")
        val types = splitTopLevelCommaList(inputs).filter { it.isNotBlank() }.map { rustTypeOf(it.substringAfter(": ")) ?: return null }
        return "fn(${types.joinToString(", ")}) -> ${rustTypeOf(text.substring(arrow + 2)) ?: return null}"
    }
    if (text.endsWith("?")) return rustTypeOf(text.dropLast(1))?.let { "Option<$it>" }
    if (text.startsWith("(") && text.endsWith(")")) return rustTypeOf(text.removeSurrounding("(", ")"))
    val name = text.substringBefore('<').substringAfterLast('.')
    if (name.isEmpty() || !name.all { it.isLetterOrDigit() || it == '_' }) return null
    val arguments =
        if ('<' in text) {
            splitTopLevelCommaList(text.substringAfter('<').substringBeforeLast('>')).map { rustTypeOf(it) ?: return null }
        } else {
            emptyList()
        }
    return when (name) {
        "List", "SliceRef" -> "&[${arguments.single()}]"
        "MutableList", "SliceMut" -> "&mut [${arguments.single()}]"
        "RustArray" -> "[${arguments.single()}]"
        "Pair", "Triple" -> arguments.joinToString(", ", "(", ")")
        "Result", "RustResult" -> if (arguments.size == 2) "Result${arguments.bracketed()}" else null
        in RUST_NAMES -> RUST_NAMES.getValue(name)
        in UNTOLD -> "_"
        else -> name + arguments.bracketed()
    }
}

private fun topLevelArrow(text: String): Int {
    var depth = 0
    for (at in 0 until text.length - 1) {
        when {
            text[at] == '-' && text[at + 1] == '>' -> if (depth == 0) return at
            text[at] in "(<" -> depth++
            text[at] == ')' || (text[at] == '>' && text[at - 1] != '-') -> depth--
        }
    }
    return -1
}

private val KOTLIN_ONLY = setOf("equals", "hashCode", "toString", "typeLayout", "fmt")

private val RUST_NAMES =
    mapOf(
        "Unit" to "()",
        "Boolean" to "bool",
        "Char" to "char",
        "Float" to "f32",
        "Double" to "f64",
        "Byte" to "i8",
        "UByte" to "u8",
        "Short" to "i16",
        "UShort" to "u16",
        "UInt" to "u32",
    )

/** What ports write for more than one Rust type: `Int` is `i32` and `usize`, and `UByteArray` does not say its length. */
private val UNTOLD =
    setOf("Int", "Long", "ULong", "String", "StringBuilder", "Any", "Nothing") +
        listOf("", "U").flatMap { sign -> listOf("Byte", "Short", "Int", "Long").map { "$sign${it}Array" } }
