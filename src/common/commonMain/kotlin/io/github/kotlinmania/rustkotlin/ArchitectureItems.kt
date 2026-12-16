package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.gen.Visit

/** One of the values `target_arch` has where a common file is compiled, and the source set that compiles for it. */
internal data class ArchitectureTarget(
    val suffix: String,
    val partition: CfgSourcePartition.TargetSourceSet,
)

/**
 * The architectures a file of the crate's common code is compiled for. `Portable` is every other one: each
 * `target_arch` predicate is false there, so it has what Rust compiles for an architecture the crate has no code for.
 */
internal val architectureTargets: List<ArchitectureTarget> =
    listOf(
        ArchitectureTarget("Aarch64", aarch64TargetPartition()),
        ArchitectureTarget("X8664", x8664TargetPartition()),
        ArchitectureTarget("Portable", portableTargetPartition()),
    )

/**
 * The items of one file that Rust compiles differently for each architecture. A type and its impls are one item,
 * since Kotlin writes them as one class.
 */
internal class ArchitectureItems(
    private val divided: Set<String>,
    private val declaredTypes: Set<String>,
    /** Whether some architecture reads native memory or calls C in this file. A type of it has one form for all of them. */
    val usesRawMemory: Boolean,
) {
    fun isDivided(item: Item): Boolean = keyOf(item, declaredTypes) in divided

    /**
     * Whether [item] holds methods that some architectures add to a type that is declared apart from them, in common
     * code or in another module. They are written as extension functions.
     */
    fun addsMethods(item: Item.Impl): Boolean =
        isDivided(item) && (item.addsMethodsForAnArchitecture() || extractSimpleSelfOwnerTypeName(item.selfType, item.generics) !in declaredTypes)
}

/** Which of a file's items a rendering writes. */
internal sealed class ArchitectureEmission {
    abstract val items: ArchitectureItems

    /** The common file: what every architecture compiles alike, and an `expect` for what each has in its own way. */
    class Shared(
        override val items: ArchitectureItems,
        private val expected: List<String>,
        private val architectureImports: List<Set<String>>,
    ) : ArchitectureEmission() {
        private var written = false

        override fun imports(): List<String> {
            val names = expected.flatMapTo(hashSetOf()) { text -> NAME.findAll(text).map { it.value } }
            return architectureImports.reduce(Set<String>::intersect).filter { it.substringAfterLast(' ').substringAfterLast('.') in names }
        }

        override fun render(item: Item, write: () -> String): String {
            if (!items.isDivided(item)) return write()
            if (written) return ""
            written = true
            return expected.joinToString("\n\n")
        }
    }

    /** One architecture's file: what differs. [surface] is what the common file expects of it, null while that is being found. */
    class Divided(
        override val items: ArchitectureItems,
        private val surface: ArchitectureSurface?,
    ) : ArchitectureEmission() {
        val written: MutableList<String> = mutableListOf()

        override fun render(item: Item, write: () -> String): String {
            if (!items.isDivided(item)) return ""
            val text = write()
            if (text.isBlank()) return text
            written += text
            return surface?.markActual(text) ?: text
        }
    }

    abstract fun render(item: Item, write: () -> String): String

    /** The imports this rendering needs that nothing it translates asks for. */
    open fun imports(): List<String> = emptyList()

    /** The `use` lines inside those of [items] that this rendering writes. */
    fun usesWithin(items: List<Item>): Set<Item.Use> {
        val uses = hashSetOf<Item.Use>()
        val visitor =
            object : Visit() {
                override fun visitItemUse(i: Item.Use) {
                    uses += i
                }
            }
        items.filter(::writes).forEach(visitor::visitItem)
        return uses
    }

    /** Whether the source of [item] is written by this rendering, not only what is expected of it. */
    fun writes(item: Item): Boolean = items.isDivided(item) == this is Divided

    private companion object {
        val NAME = Regex("""\w+""")
    }
}

/**
 * Finds the items of a file that differ by architecture, or null when there are none. [expand] gives the file as a
 * profile compiles it, with its macros expanded.
 */
internal fun findArchitectureItems(
    profiles: List<CfgTargetProfile>,
    expand: (CfgTargetProfile) -> File,
): ArchitectureItems? {
    val previous = TranslationSession.cfgTargetProfile
    try {
        var usesRawMemory = false
        val compiled =
            profiles.map { profile ->
                TranslationSession.cfgTargetProfile = profile
                val file = expand(profile)
                usesRawMemory = usesRawMemory || SameFileLayoutIndex(file).hasRawMemoryOrFfiUsage
                profile to file.items.filterNot(::itemHasDocOnlyCfg)
            }
        val declaredTypes = compiled.flatMapTo(hashSetOf()) { (_, items) -> items.mapNotNull(::declaredTypeName) }
        val namesByProfile = compiled.map { (_, items) -> importedPaths(items) }
        val movingNames =
            namesByProfile
                .flatMapTo(hashSetOf()) { it.keys }
                .filterTo(hashSetOf()) { name -> namesByProfile.mapTo(hashSetOf()) { it[name] }.size > 1 }

        val itemsByProfile =
            compiled.map { (_, items) ->
                items.mapNotNull { item -> keyOf(item, declaredTypes)?.let { it to item } }.groupBy({ it.first }, { it.second })
            }
        val divided =
            itemsByProfile.flatMapTo(linkedSetOf()) { it.keys }.filterTo(linkedSetOf()) { key ->
                val versions = itemsByProfile.map { it[key].orEmpty() }
                versions.mapTo(hashSetOf()) { items -> items.map { it.toTokenStream().toString() } }.size > 1 ||
                    versions.first().any { item -> item.toTokenStream().mentionsAny(movingNames) || item.differsWithin(profiles) }
            }
        return if (divided.isEmpty()) null else ArchitectureItems(divided, declaredTypes, usesRawMemory)
    } finally {
        TranslationSession.cfgTargetProfile = previous
    }
}

private fun declaredTypeName(item: Item): String? =
    when (item) {
        is Item.Struct -> item.ident
        is Item.Enum -> item.ident
        is Item.Union -> item.ident
        is Item.ItemType -> item.ident
        is Item.Trait -> item.ident
        else -> null
    }?.let { rustTypeIdentToKotlin(it.toString()) }

private fun keyOf(item: Item, declaredTypes: Set<String>): String? =
    when (item) {
        is Item.Use, is Item.ExternCrate -> null
        is Item.Fn -> "fn ${item.sig.cleanFnName()}"
        is Item.Const -> "const ${item.ident.cleanIdent()}"
        is Item.Static -> "const ${item.ident.cleanIdent()}"
        is Item.Mod -> if (item.content is ModContent.Inline) "mod ${item.ident.cleanIdent()}" else null
        is Item.Impl -> {
            val owner = extractSimpleSelfOwnerTypeName(item.selfType, item.generics)
            if (owner != null && owner in declaredTypes && !item.addsMethodsForAnArchitecture()) {
                "type $owner"
            } else {
                "impl ${item.toTokenStream()}"
            }
        }
        is Item.Macro -> if (item.mac.path.isIdent("macro_rules")) null else "macro ${item.toTokenStream()}"
        else -> declaredTypeName(item)?.let { "type $it" } ?: "item ${item.toTokenStream()}"
    }

/** Whether this block gives a type of every architecture methods on some of them, which are extension functions then. */
internal fun Item.Impl.addsMethodsForAnArchitecture(): Boolean =
    traitPath == null &&
        attrs.any { it.toTokenStream().mentionsAny(ARCHITECTURE_KEY) } &&
        items.all { it is ImplItem.Fn && it.sig.hasSelfReceiver() }

/** What each name that a `use` or a `mod` of [items] brings in stands for. */
private fun importedPaths(items: List<Item>): Map<String, Set<String>> {
    val paths = hashMapOf<String, MutableSet<String>>()
    for (item in items) {
        when (item) {
            is Item.Use ->
                for (leaf in moduleUseLeaves(item)) {
                    val name = (leaf.alias ?: leaf.segments.last()).removePrefix("r#")
                    if (name != "_" && name != "*") paths.getOrPut(name) { hashSetOf() } += leaf.segments.joinToString("::")
                }
            is Item.Mod -> paths.getOrPut(item.ident.cleanIdent()) { hashSetOf() } += item.toTokenStream().toString()
            else -> {}
        }
    }
    return paths
}

private fun TokenStream.mentionsAny(names: Set<String>): Boolean {
    var afterDot = false
    for (tree in clone().toList()) {
        when (tree) {
            is TokenTree.Ident -> if (!afterDot && tree.value.toString().removePrefix("r#") in names) return true
            is TokenTree.Group -> if (tree.value.stream().mentionsAny(names)) return true
            else -> {}
        }
        afterDot = (tree as? TokenTree.Punct)?.value?.asChar() == '.'
    }
    return false
}

/** Whether a `cfg` inside the item, on a variant, a method or a statement, has another outcome on another architecture. */
private fun Item.differsWithin(profiles: List<CfgTargetProfile>): Boolean {
    val predicates = mutableListOf<List<TokenTree>>()
    toTokenStream().collectCfgPredicates(predicates)
    return predicates.any { predicate ->
        profiles
            .mapTo(hashSetOf()) { profile ->
                TranslationSession.cfgTargetProfile = profile
                evalCfgTriState(predicate, forRuntimeCfgMacro = false)
            }.size > 1
    }
}

private fun TokenStream.collectCfgPredicates(out: MutableList<List<TokenTree>>) {
    val trees = clone().toList()
    for ((at, tree) in trees.withIndex()) {
        val group = (tree as? TokenTree.Group)?.value ?: continue
        val inner = group.stream()
        val isCfgMacro =
            group.delimiter() == Delimiter.Parenthesis &&
                (trees.getOrNull(at - 1) as? TokenTree.Punct)?.value?.asChar() == '!' &&
                (trees.getOrNull(at - 2) as? TokenTree.Ident)?.value?.toString() == "cfg"
        val attribute = inner.clone().toList().takeIf { group.delimiter() == Delimiter.Bracket && it.size == 2 }
        val attributeArguments = (attribute?.last() as? TokenTree.Group)?.value
        when {
            isCfgMacro -> out += inner.toList()
            attributeArguments != null && (attribute.first() as? TokenTree.Ident)?.value?.toString() == "cfg" ->
                out += attributeArguments.stream().toList()
            else -> inner.collectCfgPredicates(out)
        }
    }
}

private val ARCHITECTURE_KEY = setOf("target_arch")

/** What every architecture's version of a file's divided items declares alike. */
internal class ArchitectureSurface(
    private val declarations: Map<String, KotlinExpectation>,
) {
    /** The `expect` declarations, in the order the first architecture has them. */
    fun expected(): List<String> = declarations.values.map { it.render("") }

    /** [text] with `actual` on what the common file expects. */
    fun markActual(text: String): String {
        val edits = mutableListOf<KotlinEdit>()
        for (declaration in KotlinDeclarationReader(text).declarations()) {
            declarations[declaration.id]?.markActual(declaration, edits)
        }
        val out = StringBuilder(text)
        for (edit in edits.sortedByDescending { it.start }) out.deleteRange(edit.start, edit.end).insert(edit.start, edit.text)
        return out.toString()
    }

    companion object {
        /** [versions] holds the Kotlin that each architecture has for the divided items. */
        fun of(versions: List<List<String>>): ArchitectureSurface =
            ArchitectureSurface(commonExpectations(versions.map { texts -> texts.flatMap { KotlinDeclarationReader(it).declarations() } }))
    }
}

internal class KotlinEdit(
    val start: Int,
    val end: Int,
    val text: String,
)

private fun commonExpectations(versions: List<List<KotlinDeclaration>>): Map<String, KotlinExpectation> {
    val byId = versions.map { declarations -> declarations.associateBy { it.id } }
    val common = linkedMapOf<String, KotlinExpectation>()
    for (id in byId.first().keys) {
        val declarations = byId.map { it[id] ?: return@map null }
        if (declarations.any { it == null }) continue
        expectationOf(declarations.filterNotNull())?.let { common[id] = it }
    }
    return common
}

private val KotlinDeclaration.isOpenOnlyHere: Boolean get() = "sealed" in modifiers || "abstract" in modifiers

private fun String?.sameTypeAs(other: String?): Boolean = this?.filterNot(Char::isWhitespace) == other?.filterNot(Char::isWhitespace)

private fun expectationOf(versions: List<KotlinDeclaration>): KotlinExpectation? {
    val first = versions.first()
    if (versions.any { it.visibility == "private" || it.keyword != first.keyword || it.typeParameters != first.typeParameters }) return null
    return when (first.kind) {
        KotlinDeclarationKind.TYPE_ALIAS, KotlinDeclarationKind.CONSTRUCTOR -> null
        KotlinDeclarationKind.FUNCTION ->
            if (versions.all { it.type.sameTypeAs(first.type) } && (first.type != null || versions.none { it.hasExpressionBody })) {
                KotlinExpectation(first)
            } else {
                null
            }
        KotlinDeclarationKind.PROPERTY ->
            if (first.type != null && versions.all { it.type.sameTypeAs(first.type) }) KotlinExpectation(first) else null
        KotlinDeclarationKind.TYPE, KotlinDeclarationKind.OBJECT -> {
            if ("enum" in first.modifiers || versions.any { version -> INHERITANCE.any { (it in version.modifiers) != (it in first.modifiers) } }) return null
            val parameters = versions.map { it.parameters }
            val sameConstructor =
                versions.none { it.constructorModifiers.isNotEmpty() || it.isOpenOnlyHere } &&
                    parameters.mapTo(hashSetOf()) { list -> list?.map { it.typeKey } }.size == 1
            val properties =
                if (sameConstructor) {
                    first.parameters.orEmpty().filter { parameter ->
                        parameter.isProperty && "private" !in parameter.modifiers && parameters.all { list -> list.orEmpty().any { it.name == parameter.name } }
                    }
                } else {
                    emptyList()
                }
            val members = versions.map { version -> version.members.filter { it.kind != KotlinDeclarationKind.TYPE } }
            KotlinExpectation(
                declaration = first,
                constructor = if (sameConstructor) first.parameters else null,
                properties = properties,
                members = commonExpectations(members),
                superTypes = first.superTypes.filter { type -> versions.all { version -> version.superTypes.any { it.sameTypeAs(type) } } },
            )
        }
    }
}

private val INHERITANCE = listOf("abstract", "sealed")

/** A declaration all architectures have: what common code can use of it. */
internal class KotlinExpectation(
    private val declaration: KotlinDeclaration,
    private val constructor: List<KotlinParameter>? = null,
    private val properties: List<KotlinParameter> = emptyList(),
    private val members: Map<String, KotlinExpectation> = emptyMap(),
    private val superTypes: List<String> = emptyList(),
) {
    fun render(indent: String, isMember: Boolean = false): String =
        buildString {
            if (declaration.documentation.isNotEmpty()) append(indent).append(declaration.documentation).append('\n')
            append(indent).append(declaration.visibility ?: "public").append(' ')
            if (!isMember) append("expect ")
            for (modifier in declaration.modifiers) {
                if (modifier in EXPECT_MODIFIERS) append(modifier).append(' ')
            }
            append(declaration.keyword).append(' ')
            when (declaration.kind) {
                KotlinDeclarationKind.FUNCTION -> {
                    if (declaration.typeParameters.isNotEmpty()) append(declaration.typeParameters).append(' ')
                    if (declaration.receiver.isNotEmpty()) append(declaration.receiver).append('.')
                    append(declaration.name).append(renderParameters(declaration.parameters.orEmpty()))
                    declaration.type?.let { append(": ").append(it) }
                    if (declaration.constraints.isNotEmpty()) append(' ').append(declaration.constraints)
                }
                KotlinDeclarationKind.PROPERTY -> {
                    if (declaration.typeParameters.isNotEmpty()) append(declaration.typeParameters).append(' ')
                    if (declaration.receiver.isNotEmpty()) append(declaration.receiver).append('.')
                    append(declaration.name).append(": ").append(declaration.type)
                }
                else -> renderType(indent)
            }
        }

    private fun StringBuilder.renderType(indent: String) {
        if ("companion" in declaration.modifiers && declaration.name == "Companion") {
            setLength(length - 1)
        } else {
            append(declaration.name)
        }
        append(declaration.typeParameters)
        constructor?.let { append(renderParameters(it)) }
        if (superTypes.isNotEmpty()) append(" : ").append(superTypes.joinToString(", "))
        if (declaration.constraints.isNotEmpty()) append(' ').append(declaration.constraints)
        val inner = "$indent    "
        val lines =
            properties.map { property ->
                val visibility = property.modifiers.firstOrNull { it in KotlinDeclaration.VISIBILITIES } ?: "public"
                val keyword = if ("var" in property.modifiers) "var" else "val"
                val override = if ("override" in property.modifiers) "override " else ""
                "$inner$visibility $override$keyword ${property.name}: ${property.type}"
            } + members.values.map { it.render(inner, isMember = true) }
        if (lines.isNotEmpty()) {
            append(" {\n")
                .append(lines.joinToString("\n\n"))
                .append('\n')
                .append(indent)
                .append('}')
        }
    }

    private fun renderParameters(parameters: List<KotlinParameter>): String =
        parameters.joinToString(", ", "(", ")") { parameter ->
            val kept = parameter.modifiers.filter { it in PARAMETER_MODIFIERS }.joinToString("") { "$it " }
            "$kept${parameter.name}: ${parameter.type}${parameter.default?.let { " = $it" }.orEmpty()}"
        }

    /** Adds to [edits] what makes [version], one architecture's declaration, the `actual` of this one. */
    fun markActual(version: KotlinDeclaration, edits: MutableList<KotlinEdit>) {
        fun actualAt(start: Int, modifiers: List<String>): KotlinEdit {
            val visibility = modifiers.firstOrNull()?.takeIf { it in KotlinDeclaration.VISIBILITIES }
            val at = if (visibility == null) start else start + visibility.length + 1
            return KotlinEdit(at, at, "actual ")
        }
        edits += actualAt(version.start, version.modifiers)
        val isType = version.kind == KotlinDeclarationKind.TYPE || version.kind == KotlinDeclarationKind.OBJECT
        if (!isType || constructor != null) {
            // The default of a parameter is the expected declaration's alone.
            for (parameter in version.parameters.orEmpty()) {
                if (parameter.default != null) edits += KotlinEdit(parameter.typeEnd, parameter.end, "")
                if (properties.any { it.name == parameter.name }) edits += actualAt(parameter.start, parameter.modifiers)
            }
        }
        if (constructor != null && version.parametersStart >= 0) {
            edits += KotlinEdit(version.parametersStart, version.parametersStart, " actual constructor")
        }
        for (member in version.members) members[member.id]?.markActual(member, edits)
    }

    private companion object {
        val EXPECT_MODIFIERS = setOf("abstract", "sealed", "companion", "inner", "value", "fun", "override", "operator", "infix", "inline", "suspend")
        val PARAMETER_MODIFIERS = setOf("vararg", "noinline", "crossinline")
    }
}
