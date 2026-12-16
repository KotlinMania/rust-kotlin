package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Field
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.SynType

/**
 * The text that a derived `Debug` gives [item] as a Kotlin string template: `Pss { digest_alg: $digestAlg }`, `SystemRandom(())`
 * or the name alone for a struct without fields. [fields] are the properties of the class with their types.
 */
internal fun KotlinJ2KEmitter.renderDerivedDebugText(item: Item.Struct, fields: List<Pair<String, String>>): String = renderDerivedDebugText(item.ident.cleanIdent(), item.fields, fields)

private fun KotlinJ2KEmitter.renderDerivedDebugText(name: String, of: Fields, fields: List<Pair<String, String>>): String {
    if (of is Fields.Unit) return name
    val declared = of.byKotlinName()
    val parts =
        fields.map { (property, type) ->
            val field = declared[property]
            val text = debugText(property, type, field?.ty)
            if (of is Fields.Named) "${field?.ident?.cleanIdent() ?: property}: $text" else text
        }
    val isNamed = of is Fields.Named
    return when {
        parts.isEmpty() -> if (isNamed) "$name {}" else "$name()"
        isNamed -> parts.joinToString(", ", "$name { ", " }")
        else -> parts.joinToString(", ", "$name(", ")")
    }
}

/**
 * The `toString()` of an enum that derives `Debug`, or null where the names of its Kotlin variants say the same:
 * `AES_128_GCM`, `Hw(key)`, `Point { x: 1 }`. No variant has a text of its own then, as the one of the enum is final.
 */
internal fun KotlinJ2KEmitter.renderDerivedDebug(item: Item.Enum, selfType: String, indent: String): String? {
    val variants = item.variants.toList().filterNot { isDocOnlyCfgAttribute(it.attrs) }
    val names = variants.associateWith { rustTypeIdentToKotlin(it.ident.toString()) }
    if (variants.all { it.fields is Fields.Unit && names[it] == it.ident.cleanIdent() }) return null
    val isGeneric = item.generics.parameterNames().isNotEmpty()
    val texts =
        variants.map { variant ->
            val fields =
                variant.fields
                    .byKotlinName()
                    .filterValues { !isDocOnlyCfgAttribute(it.attrs) }
                    .map { (name, field) -> name to renderType(field.ty, selfType) }
            val test = if (variant.fields is Fields.Unit && !isGeneric) "" else "is "
            "$indent        $test${names[variant]} -> \"${renderDerivedDebugText(variant.ident.cleanIdent(), variant.fields, fields)}\""
        }
    return "${indent}final override fun toString(): String =\n$indent    when (this) {\n${texts.joinToString("\n")}\n$indent    }"
}

/**
 * The `toString()` of the struct [item], whose `Display` or `Debug` is written as a function of one instance of it: with
 * `B: AsRef<[u8]>` every `Key<B>` holds a list of bytes, and `fmt` is a function of `Key<List<UByte>>`.
 */
internal fun KotlinJ2KEmitter.renderTextOfInstance(item: Item.Struct, attached: List<Item.Impl>, indent: String): String? {
    val name = item.ident.cleanIdent()
    val formatted =
        sameFileNestedItems(file.items).filterIsInstance<Item.Impl>().filter { impl ->
            impl !in attached &&
                !isDocOnlyCfgAttribute(impl.attrs) &&
                (unwrapSynType(impl.selfType) as? SynType.Path)?.path?.singleSegment()?.cleanIdent() == name &&
                impl.items.any { it is ImplItem.Fn && it.sig.cleanFnName() == "fmt" }
        }
    val impl = listOf("Display", "Debug").firstNotNullOfOrNull { trait -> formatted.singleOrNull { it.traitPath?.path?.lastCleanIdent() == trait } } ?: return null
    if (impl.generics.convertedParameters() != impl.generics.parameterNames().toSet()) return null
    val outer = substitutedTypeParamTypes
    substitutedTypeParamTypes = outer + extractFnTraitSubstitutions(impl.generics.params.toList(), impl.generics.whereClause, null)
    val instance = renderType(impl.selfType, null).also { substitutedTypeParamTypes = outer }
    // Where the library's `fmt` of any value is imported, Kotlin takes that one before the one of this package, so it has a
    // name of its own here.
    val ownFormat =
        headerContext.packageName?.let {
            val import = "import $it.fmt as fmtOfInstance"
            extraTypePathImports += import
            operatorImports += import
            "fmtOfInstance"
        } ?: "fmt"
    return "$indent@Suppress(\"UNCHECKED_CAST\")\n${indent}override fun toString(): String = StringBuilder().also { (this as $instance).$ownFormat(it) }.toString()"
}

/** The text of [value], of the Kotlin [type] and the Rust type [declared], as a part of a string template. */
private fun KotlinJ2KEmitter.debugText(value: String, type: String, declared: SynType?): String {
    val plain = declared?.let(::unwrapReferences)
    val path = (plain as? SynType.Path)?.path
    return when {
        plain is SynType.Tuple && plain.elems.isEmpty() -> "()"
        type.endsWith("?") && path?.lastCleanIdent() == "Option" -> {
            val held = debugText("it", type.removeSuffix("?"), path.lastAngleTypeArgs().singleOrNull())
            "\${$value?.let { \"Some($held)\" } ?: \"None\"}"
        }
        type.trim() in PRIMITIVE_ARRAY_TYPES -> "\${$value.asList()}"
        path?.lastCleanIdent() in TEXT_TYPES && path?.lastKotlinTypeName() !in inspector.declaredTypeNames -> "\\\"$$value\\\""
        else -> "$$value"
    }
}

private tailrec fun unwrapReferences(type: SynType): SynType {
    val plain = unwrapSynType(type)
    return if (plain is SynType.Reference) unwrapReferences(plain.elem) else plain
}

private val TEXT_TYPES = setOf("str", "String")

/** The fields by the names they have in Kotlin. */
internal fun Item.Struct.fieldsByKotlinName(): Map<String, Field> = fields.byKotlinName()

private fun Fields.byKotlinName(): Map<String, Field> {
    val all = toList()
    return all
        .mapIndexed { at, field -> (field.ident?.let { rustFieldIdentToKotlin(it.toString()) } ?: tupleFieldPropertyName(at, all.size)) to field }
        .toMap()
}
