package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.ForeignItem
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.gen.Visit

/**
 * Where a file is written whose items Rust compiles in different ways. An item is written at the highest level whose
 * targets all compile it alike; the level above, where they do not, has an `expect` for it.
 */
internal class ArchitectureDivision(
    val target: ArchitectureTarget,
    /** What the names of the files of this level end in. */
    val suffix: String,
    val profile: CfgTargetProfile,
    /** The items that the targets of this level compile in different ways. */
    val divided: Set<String>,
    val parts: List<ArchitectureDivision>,
) {
    /** The levels from this one down, each with those above it, the highest first. */
    fun levels(above: List<ArchitectureDivision> = emptyList()): List<Pair<ArchitectureDivision, List<ArchitectureDivision>>> =
        listOf(this to above) + parts.flatMap { it.levels(above + this) }
}

/** Items of one file that are not all written to the same source set. */
internal interface DividedItems {
    /** Whether the file reads native memory or calls C in some source set. A type of it has one form for all of them. */
    val usesRawMemory: Boolean

    /** The name that [item], in the module [path] of the file, has in a division, or null where it is never divided. */
    fun keyOf(item: Item, path: List<String>): String?

    /** Whether [item] gives a type methods in a source set that has not the type itself. They are written as extensions. */
    fun addsMethods(item: Item.Impl, path: List<String>): Boolean

    /** [file], expanded for one of the source sets, in the form that its division was found in. */
    fun prepare(file: File): File
}

/**
 * The items of one file that Rust compiles differently for the targets it is written for. A type and its impls are one
 * item, since Kotlin writes them as one class. The items of an inline module are divided one by one, as those of the
 * file are.
 */
internal class ArchitectureItems(
    private val divided: Set<String>,
    private val declaredTypes: Set<String>,
    override val usesRawMemory: Boolean,
    private val rewriting: ArchitectureRewriting,
) : DividedItems {
    override fun keyOf(item: Item, path: List<String>): String? = itemKey(item, declaredTypes)?.let { pathed(path, it) }

    /** The type is declared apart from the methods, in common code or in another module. */
    override fun addsMethods(item: Item.Impl, path: List<String>): Boolean =
        keyOf(item, path) in divided &&
            (item.addsMethodsForAnArchitecture() || extractSimpleSelfOwnerTypeName(item.selfType, item.generics) !in declaredTypes)

    override fun prepare(file: File): File = rewriting.rewrite(file)
}

/**
 * What one rendering of a file writes of its [items]: those of [own], or all when that is null, but not those that are
 * [divided] again, which the source sets beneath write.
 */
internal class PartialEmission(
    val items: DividedItems,
    private val divided: Set<String>,
    private val own: Set<String>?,
    /** The `expect` declarations of this level, by the module of the file they belong to. */
    private val expected: Map<List<String>, List<String>> = emptyMap(),
    /** What the levels above expect. */
    private val surfaces: Map<List<String>, ArchitectureSurface> = emptyMap(),
    /** The imports that each target of this level has where its versions are written. */
    private val partImports: List<Set<String>> = emptyList(),
) {
    /** The Kotlin of the items that this level writes and those above do not, by module. */
    val written: MutableMap<List<String>, MutableList<String>> = linkedMapOf()
    private val expectationsWritten = hashSetOf<List<String>>()
    private var path = emptyList<String>()

    val isInModule: Boolean get() = path.isNotEmpty()

    /** Writes the items of the inline module [name] with [write]. */
    fun <T> within(name: String, write: () -> T): T {
        val outer = path
        path = outer + name
        try {
            return write()
        } finally {
            path = outer
        }
    }

    fun render(item: Item, write: () -> String): String {
        if (item.isDividedWithin()) return within((item as Item.Mod).ident.cleanIdent(), write)
        val key = items.keyOf(item, path)
        if (key in divided) return if (expectationsWritten.add(path)) expected[path].orEmpty().joinToString("\n\n") else ""
        if (!isWritten(key)) return ""
        val text = write()
        if (own == null || text.isBlank()) return text
        written.getOrPut(path) { mutableListOf() } += text
        return surfaces[path]?.markActual(text) ?: text
    }

    fun addsMethods(item: Item.Impl): Boolean = items.addsMethods(item, path)

    private fun isWritten(key: String?): Boolean = key !in divided && (own == null || key in own)

    /** The imports this rendering needs that nothing it translates asks for. */
    fun imports(): List<String> {
        if (partImports.isEmpty()) return emptyList()
        val names = hashSetOf<String>()

        fun collectSignatureNames(decl: KotlinDeclaration) {
            fun addNames(text: String?) {
                if (text.isNullOrEmpty()) return
                NAME.findAll(text).forEach { names += it.value }
            }
            addNames(decl.typeParameters)
            addNames(decl.receiver)
            addNames(decl.type)
            addNames(decl.constraints)
            decl.superTypes.forEach(::addNames)
            for (param in decl.parameters.orEmpty()) {
                addNames(param.type)
                addNames(param.default)
            }
            decl.members.forEach(::collectSignatureNames)
        }
        for (text in expected.values.flatten()) {
            KotlinDeclarationReader(text).declarations().forEach(::collectSignatureNames)
        }
        return partImports.reduce(Set<String>::intersect).filter { it.substringAfterLast(' ').substringAfterLast('.') in names }
    }

    /** The `use` lines inside those of [items] that this rendering writes. */
    fun usesWithin(items: List<Item>): Set<Item.Use> {
        val uses = hashSetOf<Item.Use>()

        fun collect(level: List<Item>) {
            for (item in level) {
                when {
                    !writes(item) -> {}
                    item.isDividedWithin() -> {
                        val inner = (item as Item.Mod).inlineItems()
                        uses += inner.filterIsInstance<Item.Use>()
                        within(item.ident.cleanIdent()) { collect(inner) }
                    }
                    else -> uses += usesIn(item)
                }
            }
        }
        collect(items)
        return uses
    }

    /** Whether some of the source of [item] is written by this rendering, not only what is expected of it. */
    fun writes(item: Item): Boolean =
        if (item.isDividedWithin()) {
            within((item as Item.Mod).ident.cleanIdent()) { item.inlineItems().any { it !is Item.Use && writes(it) } }
        } else {
            isWritten(items.keyOf(item, path))
        }

    /** Whether this rendering writes anything of the inline module [item]. */
    fun mentions(item: Item.Mod): Boolean =
        writes(item) || (item.isDividedWithin() && expected.keys.any { it.take(path.size + 1) == path + item.ident.cleanIdent() })

    private companion object {
        val NAME = Regex("""\w+""")
    }
}

/** The `use` lines of [item] and inside it. */
internal fun usesIn(item: Item): Set<Item.Use> {
    val uses = hashSetOf<Item.Use>()
    object : Visit() {
        override fun visitItemUse(i: Item.Use) {
            uses += i
        }
    }.visitItem(item)
    return uses
}

internal fun pathed(path: List<String>, key: String): String = path.joinToString("") { "$it::" } + key

private fun Item.Mod.inlineItems(): List<Item> = (content as? ModContent.Inline)?.items?.filterNot(::itemHasDocOnlyCfg).orEmpty()

/** Whether this is an inline module whose items are divided one by one. Tests are written apart from what they test. */
private fun Item.isDividedWithin(): Boolean =
    this is Item.Mod && content is ModContent.Inline && attrs.none { it.toTokenStream().mentionsAny(TEST_FLAG) }

private val TEST_FLAG = setOf("test")

/** A file as one target compiles it. */
private class CompiledVersion(
    items: List<Item>,
    declaredTypes: Set<String>,
) {
    /** The items of each key. */
    val byKey = linkedMapOf<String, MutableList<Item>>()

    /** The module that each key is of. */
    val moduleOf = hashMapOf<String, List<String>>()

    /** What each name that a `use` or a `mod` brings into a module stands for. */
    val imports = hashMapOf<List<String>, Map<String, Set<String>>>()

    /** The C symbols that this version defines in Rust. */
    val exported: Set<String> = items.filterIsInstance<Item.Fn>().mapNotNullTo(hashSetOf()) { symbolOf(it.attrs, "export_name", it.sig.ident.toString()) }

    init {
        fun add(level: List<Item>, path: List<String>) {
            imports[path] = importedPaths(level)
            for (item in level) {
                if (item.isDividedWithin()) {
                    add((item as Item.Mod).inlineItems(), path + item.ident.cleanIdent())
                } else {
                    val key = pathed(path, itemKey(item, declaredTypes) ?: continue)
                    byKey.getOrPut(key) { mutableListOf() } += item
                    moduleOf[key] = path
                }
            }
        }
        add(items, emptyList())
    }
}

/**
 * Finds how the targets of [target] divide a file, or null when they all compile it alike. [expand] gives the file as a
 * profile compiles it, with its macros expanded.
 */
internal fun divideByArchitecture(
    target: ArchitectureTarget,
    base: CfgTargetProfile,
    expand: (CfgTargetProfile) -> File,
): Pair<ArchitectureItems, ArchitectureDivision>? {
    val previous = TranslationSession.cfgTargetProfile
    try {
        val profiles = target.profiles(base)
        var usesRawMemory = false
        val files =
            profiles.associateWith { profile ->
                TranslationSession.cfgTargetProfile = profile
                expand(profile).also { usesRawMemory = usesRawMemory || SameFileLayoutIndex(it).hasRawMemoryOrFfiUsage }
            }

        fun rewritten(rewriting: ArchitectureRewriting): Map<CfgTargetProfile, File> =
            files.mapValues { (profile, file) ->
                TranslationSession.cfgTargetProfile = profile
                rewriting.rewrite(file).let { it.copy(items = it.items.filterNot(::itemHasDocOnlyCfg)) }
            }

        fun divide(rewriting: ArchitectureRewriting): Pair<Set<String>, ArchitectureDivision> {
            val compiled = rewritten(rewriting).mapValues { (_, file) -> file.items }
            val declaredTypes = compiled.values.flatMapTo(hashSetOf()) { items -> declaredTypeNames(items) }
            return declaredTypes to divisionOf(target, base, "", "", compiled.mapValues { CompiledVersion(it.value, declaredTypes) })
        }

        val modules = selectedModules(files.values)
        val (_, found) = divide(ArchitectureRewriting(modules, emptySet()))
        if (found.divided.isEmpty()) return null
        // What is compiled for some systems of an architecture is written where the C it calls cannot be declared.
        val bySystem =
            found
                .levels()
                .filter { (level, _) -> level.target.partitions != listOf(CfgSourcePartition.Core) }
                .flatMapTo(hashSetOf()) { (level, _) -> level.divided }
        val rewriting = ArchitectureRewriting(modules, bySystem, CDeclarations.of(rewritten(ArchitectureRewriting(modules, bySystem))))
        val (declaredTypes, division) = divide(rewriting)
        return ArchitectureItems(division.divided, declaredTypes, usesRawMemory, rewriting) to division
    } finally {
        TranslationSession.cfgTargetProfile = previous
    }
}

internal fun declaredTypeNames(items: List<Item>): List<String> =
    items.flatMap { item -> if (item.isDividedWithin()) declaredTypeNames((item as Item.Mod).inlineItems()) else listOfNotNull(declaredTypeName(item)) }

private fun divisionOf(
    target: ArchitectureTarget,
    base: CfgTargetProfile,
    /** What the names of an architecture's files end in, which those of its systems' files have before the system. */
    architecture: String,
    suffix: String,
    versions: Map<CfgTargetProfile, CompiledVersion>,
): ArchitectureDivision {
    val profiles = target.profiles(base)
    val divided = dividedKeys(profiles, profiles.map(versions::getValue))
    val parts =
        if (divided.isEmpty()) {
            emptyList()
        } else {
            val within = if (target.isArchitecture) suffix else architecture
            target.parts.map { part -> divisionOf(part, base, within, within + part.name, versions) }
        }
    return ArchitectureDivision(target, suffix, profiles.last(), divided, parts)
}

/** The items that [versions], what [profiles] compile, do not have alike. */
private fun dividedKeys(profiles: List<CfgTargetProfile>, versions: List<CompiledVersion>): Set<String> {
    if (versions.size < 2) return emptySet()
    val movingNames = hashMapOf<List<String>, Set<String>>()
    // What calls one of these calls C on some of the targets and Rust on the others.
    val movingSymbols = versions.flatMapTo(hashSetOf()) { it.exported }.filterTo(hashSetOf()) { symbol -> versions.any { symbol !in it.exported } }

    fun movingNames(module: List<String>): Set<String> =
        movingNames.getOrPut(module) {
            val paths = versions.map { it.imports[module].orEmpty() }
            val own = paths.flatMapTo(hashSetOf()) { it.keys }.filterTo(hashSetOf()) { name -> paths.mapTo(hashSetOf()) { it[name] }.size > 1 }
            if (module.isEmpty()) own else own + movingNames(module.dropLast(1))
        }
    return versions.flatMapTo(linkedSetOf()) { it.byKey.keys }.filterTo(linkedSetOf()) { key ->
        val items = versions.map { it.byKey[key].orEmpty() }
        val moving = movingNames(versions.firstNotNullOf { it.moduleOf[key] })
        items.mapTo(hashSetOf()) { version -> version.map { it.toTokenStream().toString() } }.size > 1 ||
            items.first().any { item -> item.toTokenStream().mentionsAny(moving) || item.differsWithin(profiles) || item.declaresAny(movingSymbols) }
    }
}

/**
 * What says which C symbol a function is, its attribute [named] or its [ident], as it is written. A name that is computed
 * is computed alike where it is declared and where it is defined.
 */
private fun symbolOf(attrs: List<Attribute>, named: String, ident: String): String? {
    val value = attrs.firstNotNullOfOrNull { attr -> (attr.meta as? Meta.NameValue)?.takeIf { it.path.isIdent(named) }?.value }
    val isByIdent = named == "link_name" || attrs.any { it.path().isIdent("no_mangle") }
    return value?.toTokenStream()?.toString()?.filterNot(Char::isWhitespace) ?: "\"${ident.removePrefix("r#")}\"".takeIf { isByIdent }
}

/** Whether an `extern` block inside a function declares one of [symbols]. */
private fun Item.declaresAny(symbols: Set<String>): Boolean {
    if (symbols.isEmpty() || this is Item.ForeignMod) return false
    var isFound = false
    object : Visit() {
        override fun visitItemForeignMod(i: Item.ForeignMod) {
            isFound = isFound || i.items.any { it is ForeignItem.Fn && symbolOf(it.attrs, "link_name", it.sig.ident.toString()) in symbols }
        }
    }.visitItem(this)
    return isFound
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

/** What [item] is called among the items of its module, of which [declaredTypes] are the types. */
internal fun itemKey(item: Item, declaredTypes: Set<String>): String? =
    when (item) {
        is Item.Use, is Item.ExternCrate -> null
        is Item.Fn -> "fn ${item.sig.cleanFnName()}"
        is Item.Const -> "const ${item.ident.cleanIdent()}"
        is Item.Static -> "const ${item.ident.cleanIdent()}"
        is Item.Mod -> null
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
internal fun importedPaths(items: List<Item>): Map<String, Set<String>> {
    val paths = hashMapOf<String, MutableSet<String>>()
    for (item in items) {
        when (item) {
            is Item.Use ->
                for (leaf in moduleUseLeaves(item)) {
                    val name = (leaf.alias ?: leaf.segments.last()).removePrefix("r#")
                    if (name != "_" && name != "*") paths.getOrPut(name) { hashSetOf() } += leaf.segments.joinToString("::")
                }
            is Item.Mod -> if (item.content == null) paths.getOrPut(item.ident.cleanIdent()) { hashSetOf() } += item.ident.cleanIdent()
            else -> {}
        }
    }
    return paths
}

internal fun TokenStream.mentionsAny(names: Set<String>): Boolean {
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

/** What every target's version of a file's divided items declares alike. */
internal class ArchitectureSurface(
    private val declarations: Map<String, KotlinExpectation>,
) {
    /** The `expect` declarations, in the order the first architecture has them, without those that [above] has. */
    fun expected(above: ArchitectureSurface?): List<String> =
        declarations.filterKeys { above == null || it !in above.declarations }.values.map { it.render("") }

    /** What is expected here or by [above], whose declaration is the one an `actual` is for. */
    fun beneath(above: ArchitectureSurface?): ArchitectureSurface =
        if (above == null) this else ArchitectureSurface(declarations + above.declarations)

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
        /** [versions] holds the Kotlin that each target has for the divided items. */
        fun of(versions: List<List<String>>): ArchitectureSurface =
            ArchitectureSurface(commonExpectations(versions.map { texts -> texts.flatMap { KotlinDeclarationReader(it).declarations() } }))
    }
}

/** What the files of one level of a division say: the Kotlin of its items, by the module they are of, and the imports. */
internal class ArchitectureVersion(
    val declarations: Map<List<String>, List<String>>,
    val imports: Set<String>,
) {
    val isEmpty: Boolean get() = declarations.isEmpty()
}

/** What each level of the division [top] expects of those beneath it. [write] gives what a level itself writes. */
internal class ArchitectureSurfaces(
    top: ArchitectureDivision,
    write: (ArchitectureDivision, ArchitectureDivision) -> ArchitectureVersion,
) {
    private val versions =
        top.levels().associate { (level, above) ->
            level to (above.lastOrNull()?.takeIf { it.divided.any { key -> key !in level.divided } }?.let { write(level, it) } ?: NOTHING)
        }

    /** What each target beneath a level has for the items that it divides, by module. */
    private val surfaces =
        top.levels().filter { (level, _) -> level.parts.isNotEmpty() }.associate { (level, _) ->
            val targets = targetsBeneath(level)
            val modules = targets.flatMapTo(linkedSetOf()) { path -> path.flatMap { versionOf(it).declarations.keys } }
            level to
                modules.associateWith { module ->
                    ArchitectureSurface.of(targets.map { path -> path.flatMap { versionOf(it).declarations[module].orEmpty() } })
                }
        }

    fun versionOf(level: ArchitectureDivision): ArchitectureVersion = versions.getValue(level)

    /** For each target that is not divided further, the levels from beneath [level] down to it. */
    private fun targetsBeneath(level: ArchitectureDivision): List<List<ArchitectureDivision>> =
        level.parts.flatMap { part -> if (part.parts.isEmpty()) listOf(listOf(part)) else targetsBeneath(part).map { listOf(part) + it } }

    /** What the levels [above] one expect of it, by module. */
    fun above(above: List<ArchitectureDivision>): Map<List<String>, ArchitectureSurface> {
        val merged = linkedMapOf<List<String>, ArchitectureSurface>()
        for (level in above) {
            for ((module, surface) in surfaces[level].orEmpty()) merged[module] = surface.beneath(merged[module])
        }
        return merged
    }

    fun expectedAt(level: ArchitectureDivision, above: List<ArchitectureDivision>): Map<List<String>, List<String>> {
        val known = above(above)
        return surfaces[level].orEmpty().mapValues { (module, surface) -> surface.expected(known[module]) }.filterValues { it.isNotEmpty() }
    }

    fun importsBeneath(level: ArchitectureDivision): List<Set<String>> =
        if (level.parts.isEmpty()) emptyList() else targetsBeneath(level).map { path -> path.flatMapTo(hashSetOf()) { versionOf(it).imports } }

    private companion object {
        val NOTHING = ArchitectureVersion(emptyMap(), emptySet())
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
