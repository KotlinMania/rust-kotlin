package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.ForeignItem
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.UseTree
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.token.Brace
import io.github.kotlinmania.syn.token.Eq

/** A file of the crate with its macros expanded, and the module that it holds. */
internal class CrateFile(
    val module: List<String>,
    val file: File,
)

/** The files of a crate as a target profile compiles them, with their macros expanded. */
internal class ExpandedCrate(
    val sources: List<Pair<String, String>>,
    /** The paths of the [sources] that no module of the crate declares. */
    private val added: Set<String> = emptySet(),
) {
    private val files = hashMapOf<CfgTargetProfile, List<CrateFile>>()
    private val parsed = hashMapOf<String, File?>()

    /** Whether the crate is translated for tests that Cargo compiles on their own, which are beside its files. */
    val isOfIntegrationTest: Boolean get() = added.isNotEmpty()

    fun files(profile: CfgTargetProfile): List<CrateFile> = files.getOrPut(profile) { compile(profile) }

    /** What [files] gives for a [profile] that is asked for once. */
    fun compile(profile: CfgTargetProfile): List<CrateFile> {
        val disabled = collectCfgDisabledChildModuleRelPrefixes(sources.toMap(), profile, skipCfgTest = "test" !in profile.enabledCfgFlags)
        val compiled = sources.filterNot { (path, _) -> path !in added && isRelPathUnderDisabledModulePrefix(path, disabled) }
        val macros = compiled.map { it.second }.filter { "macro_rules" in it || "macro " in it }
        val definitions = collectCrateMacroDefinitions(macros, compiled.map { it.second }.filter { "macro_export" in it })
        return compiled.mapNotNull { (path, text) ->
            val source = parsed.getOrPut(path) { recognizeRustOrNull(text)?.file } ?: return@mapNotNull null
            val file = expandMacroRulesOnly(source, definitions).file
            val segments = path.removeSuffix(".rs").split('/')
            CrateFile(if (segments.last() in MODULE_ROOTS) segments.dropLast(1) else segments, file.copy(items = compiledItems(file.items)))
        }
    }

    /** The [items] that the profile compiles, and within each inline module the same. */
    private fun compiledItems(items: List<Item>): List<Item> =
        items.filterNot(::itemHasDocOnlyCfg).map { item ->
            val inline = (item as? Item.Mod)?.content as? ModContent.Inline ?: return@map item
            item.copy(content = inline.copy(items = compiledItems(inline.items)))
        }

    companion object {
        /** The files that are named for what they are and not for their module. */
        val MODULE_ROOTS = setOf("lib", "main", "mod")
    }
}

/** An item of the crate, and the module that its names are read in. */
internal class CrateItem(
    val module: List<String>,
    val item: Item,
) {
    /** What tells this item from every other of the crate: `["polyfill", "slice", "AsChunks"]`. */
    val path: List<String> = module + item.valueOrTypeName()!!
}

/** An implementation of the crate, and the module that it stands in. */
internal class CrateImpl(
    val module: List<String>,
    val item: Item.Impl,
)

/** The [struct] that stands for the slice or tuple which the crate implements [trait] on. */
internal class CrateShape(
    val trait: CrateItem,
    val struct: CrateItem,
) {
    val held: SynType =
        (struct.item as Item.Struct)
            .fields
            .toList()
            .single()
            .ty
}

/** The implementation that a method call means, and which of those that the type has of the same trait it is. */
internal class ChosenMethod(
    val impl: CrateImpl,
    val index: Int,
)

/** The function [name] of [impl]. */
internal class ImplementedFunction(
    val impl: CrateImpl,
    val name: String,
)

/** The items of a crate as one target profile compiles them, found by the paths that its modules name them by. */
internal class CrateIndex(
    files: List<CrateFile>,
    dependencies: List<CrateFile> = emptyList(),
) {
    private class Module {
        val items = hashMapOf<String, CrateItem>()
        val uses = hashMapOf<String, List<String>>()
        val globs = mutableListOf<List<String>>()
    }

    private val modules = hashMapOf<List<String>, Module>()
    private val fileModules = files.map { it.module }.toSet()

    /** What the macros of the crate are given. */
    val macroArguments = MacroArguments()
    val impls = mutableListOf<CrateImpl>()

    /** The implementations of each type, by its path. */
    private val implsOf = hashMapOf<List<String>, MutableList<CrateImpl>>()

    /** The traits that the crate implements on the types of other crates. */
    val foreignImpls = mutableListOf<CrateImpl>()

    /** The methods of traits that are implemented for every type that has some other trait, `impl<T: Sealed> Random for T`. */
    val blanketMethods: Map<String, List<CrateImpl>> by lazy(LazyThreadSafetyMode.NONE) {
        val blanket =
            impls.filter { impl ->
                val self = (unwrapSynType(impl.item.selfType) as? SynType.Path)?.path?.singleSegment()?.cleanIdent()
                impl.item.traitPath != null && self in impl.item.generics.parameterNames()
            }
        blanket
            .flatMap { impl ->
                impl.item
                    .fns()
                    .filter { it.sig.hasSelfReceiver() }
                    .map { it.sig.cleanFnName() to impl }
            }.groupBy({ it.first }, { it.second })
    }

    init {
        for (file in files) add(file.module, file.file.items)
        val own = impls.toList()
        for (file in dependencies) add(file.module, file.file.items)
        val all = impls.toList()
        impls.clear()
        impls += own
        for (impl in all) {
            val type = unwrapSynType(impl.item.selfType) as? SynType.Path ?: continue
            val item = resolve(type.path.cleanIdentStrings(), impl.module)?.let(::behindAliases)
            if (item != null) implsOf.getOrPut(item.path) { mutableListOf() } += impl else foreignImpls += impl
        }
    }

    /** The type that [item] names, where it is a `type` with another name for one. */
    private fun behindAliases(item: CrateItem): CrateItem {
        var at = item
        repeat(MAX_ALIASES) {
            val named = (at.item as? Item.ItemType)?.ty?.let(::unwrapSynType) as? SynType.Path ?: return at
            at = resolve(named.path.cleanIdentStrings(), at.module) ?: return at
        }
        return at
    }

    /** The module whose file [module] is written in: itself, or the one that it is a `mod name { … }` of. */
    fun fileModule(module: List<String>): List<String> =
        module.indices
            .map { module.dropLast(it) }
            .firstOrNull { it in fileModules }
            .orEmpty()

    private fun add(at: List<String>, items: List<Item>) {
        val module = modules.getOrPut(at) { Module() }
        val inBodies =
            object : Visit() {
                override fun visitItemUse(i: Item.Use) = addUse(module, i.tree, emptyList(), isInBody = true)

                override fun visitItemForeignMod(i: Item.ForeignMod) = addForeign(at, module, i)
            }
        for (item in items) {
            if (itemHasDocOnlyCfg(item)) continue
            when (item) {
                is Item.Use -> addUse(module, item.tree, emptyList(), isInBody = false)
                is Item.ForeignMod -> addForeign(at, module, item)
                is Item.Impl -> {
                    impls += CrateImpl(at, item)
                    inBodies.visitItem(item)
                }
                is Item.Mod -> {
                    val name = item.ident.cleanIdent()
                    modules.getOrPut(at + name) { Module() }
                    (item.content as? ModContent.Inline)?.let { add(at + name, it.items) }
                }
                else -> {
                    item.valueOrTypeName()?.let { module.items.getOrPut(it) { CrateItem(at, item) } }
                    if (item is Item.Fn) inBodies.visitItem(item)
                }
            }
        }
    }

    /** The functions and statics of an `extern` block, which tell their types as any other does. */
    private fun addForeign(at: List<String>, module: Module, block: Item.ForeignMod) {
        for (static in block.items.filterIsInstance<ForeignItem.Static>()) {
            module.items.getOrPut(static.ident.cleanIdent()) {
                val item =
                    Item.Static(
                        attrs = static.attrs,
                        vis = static.vis,
                        staticToken = static.staticToken,
                        mutability = static.mutability,
                        ident = static.ident,
                        colonToken = static.colonToken,
                        ty = static.ty,
                        eqToken = Eq.default(),
                        expr = parseRustExpr("()"),
                        semiToken = static.semiToken,
                    )
                CrateItem(at, item)
            }
        }
        for (fn in block.items.filterIsInstance<ForeignItem.Fn>()) {
            module.items.getOrPut(fn.sig.cleanFnName()) {
                CrateItem(at, Item.Fn(attrs = fn.attrs, vis = fn.vis, sig = fn.sig, block = Block(Brace.default(), emptyList())))
            }
        }
    }

    private fun addUse(module: Module, tree: UseTree, prefix: List<String>, isInBody: Boolean) {
        when (tree) {
            is UseTree.Path -> tree.tree?.let { addUse(module, it, prefix + tree.ident.cleanIdent(), isInBody) }
            is UseTree.Group -> tree.items.toList().forEach { addUse(module, it, prefix, isInBody) }
            is UseTree.Glob -> module.globs += prefix
            is UseTree.Name -> {
                val name = tree.ident.cleanIdent()
                val path = if (name == "self") prefix else prefix + name
                val alias = tree.rename?.ident?.cleanIdent() ?: path.lastOrNull() ?: return
                if (!isInBody || alias !in module.uses) module.uses[alias] = path
            }
        }
    }

    /** The item that [path] names in [module], or null where the crate has none. */
    fun resolve(path: List<String>, module: List<String>): CrateItem? {
        val at = modulePath(path.dropLast(1), module, hashSetOf()) ?: return null
        return itemIn(at, path.last(), hashSetOf())
    }

    /**
     * The external item's original leaf name when [path] names a renamed `use` import (e.g.
     * `use alloc::string::String as Owned;` -> `"String"`), or null when no external rename applies.
     */
    fun externalLeafName(path: List<String>, module: List<String>): String? {
        if (path.isEmpty()) return null
        val at = modulePath(path.dropLast(1), module, hashSetOf()) ?: return null
        return externalLeafIn(at, path.last(), hashSetOf())
    }

    private fun externalLeafIn(
        at: List<String>,
        name: String,
        seen: MutableSet<Pair<List<String>, String>>,
    ): String? {
        val module = modules[at] ?: return null
        if (!seen.add(at to name)) return null
        if (name in module.items) return null
        val target = module.uses[name] ?: return null
        if (target.isEmpty()) return null
        val targetModule = modulePath(target.dropLast(1), at, hashSetOf())
        if (targetModule != null) {
            return externalLeafIn(targetModule, target.last(), seen) ?: target.last()
        }
        return target.last()
    }

    private fun itemIn(at: List<String>, name: String, seen: MutableSet<Pair<List<String>, String>>): CrateItem? {
        val module = modules[at] ?: return null
        if (!seen.add(at to name)) return null
        module.items[name]?.let { return it }
        module.uses[name]?.let { path ->
            if (path.isEmpty()) return null
            return modulePath(path.dropLast(1), at, hashSetOf())?.let { itemIn(it, path.last(), seen) }
        }
        return module.globs.firstNotNullOfOrNull { glob -> modulePath(glob, at, hashSetOf())?.let { itemIn(it, name, seen) } }
    }

    /** The module that [path] names in [from]. */
    private fun modulePath(path: List<String>, from: List<String>, seen: MutableSet<Pair<List<String>, String>>): List<String>? {
        var at = from
        for ((index, name) in path.withIndex()) {
            at =
                when (name) {
                    "crate" -> emptyList()
                    "self" -> at
                    "super" -> if (at.isEmpty()) return null else at.dropLast(1)
                    else -> childModule(at, name, seen) ?: listOf(DEPENDENCY + name).takeIf { index == 0 && it in modules } ?: return null
                }
        }
        return at
    }

    private fun childModule(at: List<String>, name: String, seen: MutableSet<Pair<List<String>, String>>): List<String>? {
        if (at + name in modules) return at + name
        if (!seen.add(at to name)) return null
        val module = modules[at] ?: return null
        module.uses[name]?.let { return modulePath(it, at, seen) }
        return module.globs.firstNotNullOfOrNull { glob -> modulePath(glob, at, seen)?.let { childModule(it, name, seen) } }
    }

    /**
     * The implementations of each method that arrays of several lengths implement: to Kotlin those are one type, and
     * the length chooses none of them.
     */
    val arrayMethods: Map<String, List<CrateImpl>> by lazy(LazyThreadSafetyMode.NONE) {
        impls
            .filter { it.item.selfType is SynType.Array && it.item.traitPath != null }
            .groupBy { impl ->
                resolve(
                    impl.item.traitPath!!
                        .path
                        .cleanIdentStrings(),
                    impl.module,
                )?.path
            }.filter { (trait, of) -> trait != null && of.size > 1 }
            .values
            .flatten()
            .flatMap { impl -> impl.item.fns().map { it.sig.cleanFnName() to impl } }
            .groupBy({ it.first }, { it.second })
    }

    /** The number that [expr] is in [module], where its literals and the constants of the crate tell it. */
    fun valueOf(expr: Expr, module: List<String>, depth: Int = 0): Long? {
        if (depth > MAX_CONSTANTS) return null
        return when (expr) {
            is Expr.Paren -> valueOf(expr.expr, module, depth)
            is Expr.Group -> valueOf(expr.expr, module, depth)
            is Expr.Cast -> valueOf(expr.expr, module, depth)
            is Expr.BlockExpr -> (expr.block.stmts.singleOrNull() as? Stmt.ExprStmt)?.let { valueOf(it.expr, module, depth) }
            is Expr.Lit -> (expr.lit as? Lit.Int)?.value?.base10Digits()?.toLongOrNull()
            is Expr.Path -> {
                val item = if (expr.qself == null) resolve(expr.path.cleanIdentStrings(), module) else null
                (item?.item as? Item.Const)?.let { valueOf(it.expr, item.module, depth + 1) }
            }
            is Expr.Binary -> {
                val left = valueOf(expr.left, module, depth) ?: return null
                val right = valueOf(expr.right, module, depth) ?: return null
                when (expr.op) {
                    is BinOp.Add -> left + right
                    is BinOp.Sub -> left - right
                    is BinOp.Mul -> left * right
                    is BinOp.Div -> if (right == 0L) null else left / right
                    is BinOp.Rem -> if (right == 0L) null else left % right
                    is BinOp.Shl -> left shl right.toInt()
                    else -> null
                }
            }
            else -> null
        }
    }

    /** What each trait of [ShapeImplementations] is implemented on. */
    private val shapes: List<CrateShape> by lazy(LazyThreadSafetyMode.NONE) {
        val names =
            TranslationSession.foreignTraits.shapes.structs
                .flatMap { (trait, structs) -> structs.map { it to trait } }
                .toMap()
        items.mapNotNull { item ->
            val trait = names[item.path.last()] ?: return@mapNotNull null
            CrateShape(resolve(listOf(trait), item.module) ?: return@mapNotNull null, item)
        }
    }

    fun shapesOf(trait: CrateItem): List<CrateShape> = shapes.filter { it.trait.path == trait.path }

    /** The trait implemented on slices or tuples that declares the method [name]. */
    fun shapeTrait(name: String): CrateItem? =
        shapes
            .map { it.trait }
            .distinctBy { it.path }
            .singleOrNull { trait -> (trait.item as Item.Trait).items.any { it is TraitItem.Fn && it.sig.cleanFnName() == name } }

    private companion object {
        const val MAX_CONSTANTS = 16
        const val MAX_ALIASES = 8
    }

    private val typeNames: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        items.filter { it.item is Item.Struct || it.item is Item.Enum || it.item is Item.Union }.mapTo(hashSetOf()) { it.path.last() }
    }

    /** Whether the crate has a struct, an enum or a union named [name] in any module. */
    fun declaresType(name: String): Boolean = name in typeNames

    fun implsOf(type: CrateItem): List<CrateImpl> = implsOf[type.path].orEmpty()

    private val conversions = hashMapOf<List<String>, Map<Int, Pair<SynType, List<String>>>>()

    /**
     * The parameters of [type] that its functions only ask to be turned into one type, as `impl<A: AsRef<[u8]>> Aad<A>` does,
     * with that type and the module that names it: these functions have an `Aad<List<UByte>>` in Kotlin, whatever `A` is.
     */
    fun convertedArguments(type: CrateItem): Map<Int, Pair<SynType, List<String>>> =
        conversions.getOrPut(type.path) {
            implsOf(type)
                .flatMap { impl ->
                    val arguments =
                        (impl.item.selfType as? SynType.Path)
                            ?.path
                            ?.segments
                            ?.last()
                            ?.arguments as? PathArguments.AngleBracketed
                    arguments
                        ?.args
                        ?.toList()
                        .orEmpty()
                        .filter { it !is GenericArgument.LifetimeArg }
                        .mapIndexedNotNull { at, argument ->
                            val name = ((argument as? GenericArgument.TypeArg)?.type as? SynType.Path)?.path?.singleSegment()?.cleanIdent()
                            name?.let(impl.item.generics::conversionOf)?.let { at to (it to impl.module) }
                        }
                }.toMap()
        }

    /** Whether the crate gives [type] a method [name], of its own or of a trait. */
    fun hasMethod(type: CrateItem, name: String): Boolean =
        implsOf(type).any { impl ->
            impl.item.fns().any { it.sig.cleanFnName() == name } ||
                impl.item.traitPath?.path?.let { traitPath ->
                    val resolved = resolve(traitPath.cleanIdentStrings(), impl.module)?.item as? Item.Trait
                    if (resolved != null) {
                        resolved.items
                            .filterIsInstance<TraitItem.Fn>()
                            .any { it.sig.cleanFnName() == name }
                    } else {
                        val leaf = traitPath.lastCleanIdent()
                        leaf != null &&
                            traitMethods(name).any { (traitItem, _) -> traitItem.path.lastOrNull() == leaf }
                    }
                } == true
        }

    /** Whether [type] has a method [name] of its own, which Rust prefers to one of a trait. */
    fun hasOwnMethod(type: CrateItem, name: String): Boolean =
        implsOf(type).any { impl -> impl.item.traitPath == null && impl.item.fns().any { it.sig.cleanFnName() == name && it.sig.hasSelfReceiver() } }

    /**
     * Whether [type], as [module] names it, has a `clone()` in Kotlin: a struct of the crate has one where it is `Clone`,
     * and an enum where a variant holds what has to be copied.
     */
    fun hasOwnClone(type: SynType, module: List<String>): Boolean {
        val path = (unwrapSynType(type) as? SynType.Path)?.takeIf { it.qself == null }?.path ?: return false
        val found =
            resolve(path.cleanIdentStrings(), module)
                ?: return path.lastCleanIdent() == "Option" && path.lastAngleTypeArgs().singleOrNull()?.let { hasOwnClone(it, module) } == true
        return when (val item = found.item) {
            is Item.ItemType -> hasOwnClone(item.ty, found.module)
            is Item.Struct -> hasDeriveTrait(item.attrs, "Clone") || implementsClone(found)
            is Item.Enum ->
                implementsClone(found) ||
                    (
                        hasDeriveTrait(item.attrs, "Clone") &&
                            item.generics.typeParamIdentNames().isEmpty() &&
                            item.variants.toList().any { variant -> variant.fields.toList().any { isCopiedByClone(it.ty, found.module) } }
                    )
            else -> false
        }
    }

    private fun implementsClone(type: CrateItem): Boolean =
        implsOf(type).any {
            it.item.traitPath
                ?.path
                ?.lastCleanIdent() == "Clone"
        }

    private fun isCopiedByClone(type: SynType, module: List<String>): Boolean {
        val held = unwrapSynType(type)
        if (held is SynType.Array) return true
        val path = (held as? SynType.Path)?.takeIf { it.qself == null }?.path ?: return false
        val found = resolve(path.cleanIdentStrings(), module) ?: return path.lastCleanIdent() in setOf("Vec", "String") || hasOwnClone(type, module)
        val alias = found.item as? Item.ItemType ?: return hasOwnClone(type, module)
        return isCopiedByClone(alias.ty, found.module)
    }

    /** The types of the crate that are a slice to their users, as `impl Deref for BoxedLimbs { type Target = [Limb]; … }` says. */
    private val slices: Set<List<String>> by lazy(LazyThreadSafetyMode.NONE) {
        impls
            .filter {
                it.item.traitPath
                    ?.path
                    ?.lastCleanIdent() == "Deref" && it.item.associatedTypes()["Target"] is SynType.Slice
            }.mapNotNullTo(hashSetOf()) { impl ->
                val path = (unwrapSynType(impl.item.selfType) as? SynType.Path)?.path ?: return@mapNotNullTo null
                resolve(path.cleanIdentStrings(), impl.module)?.path
            }
    }

    val hasSlices: Boolean get() = slices.isNotEmpty()

    /** Whether Rust takes a value of [type] for the slice that it dereferences to. */
    fun isSlice(type: CrateItem): Boolean = type.path in slices

    /** Every method named [name] that a trait of the crate declares. */
    fun traitMethods(name: String): List<Pair<CrateItem, TraitItem.Fn>> =
        modules.values.flatMap { module ->
            module.items.values.flatMap { item ->
                (item.item as? Item.Trait)
                    ?.items
                    .orEmpty()
                    .filterIsInstance<TraitItem.Fn>()
                    .filter { it.sig.cleanFnName() == name }
                    .map { item to it }
            }
        }

    val items: List<CrateItem> get() = modules.filterKeys { it.firstOrNull()?.startsWith(DEPENDENCY) != true }.values.flatMap { it.items.values }
}

internal fun Item.Impl.fns(): List<ImplItem.Fn> = items.filterIsInstance<ImplItem.Fn>().filterNot(::implItemHasDocOnlyCfg)

/** The functions, constants and types that a body in [module] declares among its statements, by their names. */
internal fun Block.declaredItems(module: List<String>): Map<String, CrateItem> =
    stmts
        .toList()
        .mapNotNull { (it as? Stmt.ItemStmt)?.item }
        .filterNot(::itemHasDocOnlyCfg)
        .mapNotNull { item -> item.valueOrTypeName()?.let { it to CrateItem(module, item) } }
        .toMap()

internal fun Item.valueOrTypeName(): String? =
    when (this) {
        is Item.Fn -> sig.cleanFnName()
        is Item.Struct -> ident.cleanIdent()
        is Item.Enum -> ident.cleanIdent()
        is Item.Union -> ident.cleanIdent()
        is Item.ItemType -> ident.cleanIdent()
        is Item.Trait -> ident.cleanIdent()
        is Item.Const -> ident.cleanIdent()
        is Item.Static -> ident.cleanIdent()
        else -> null
    }
