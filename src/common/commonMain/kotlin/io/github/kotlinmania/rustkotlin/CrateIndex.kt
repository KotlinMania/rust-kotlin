package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.UseTree
import io.github.kotlinmania.syn.gen.Visit

/** A file of the crate with its macros expanded, and the module that it holds. */
internal class CrateFile(
    val module: List<String>,
    val file: File,
)

/** The files of a crate as a target profile compiles them, with their macros expanded. */
internal class ExpandedCrate(
    val sources: List<Pair<String, String>>,
) {
    private val files = hashMapOf<CfgTargetProfile, List<CrateFile>>()

    fun files(profile: CfgTargetProfile): List<CrateFile> =
        files.getOrPut(profile) {
            val disabled = collectCfgDisabledChildModuleRelPrefixes(sources.toMap(), profile, skipCfgTest = "test" !in profile.enabledCfgFlags)
            val compiled = sources.filterNot { (path, _) -> isRelPathUnderDisabledModulePrefix(path, disabled) }
            val macros = compiled.map { it.second }.filter { "macro_rules" in it || "macro " in it }
            val definitions = collectCrateMacroDefinitions(macros, compiled.map { it.second }.filter { "macro_export" in it })
            compiled.mapNotNull { (path, text) ->
                val file = recognizeRustOrNull(text)?.file?.let { expandMacroRulesOnly(it, definitions).file } ?: return@mapNotNull null
                val segments = path.removeSuffix(".rs").split('/')
                CrateFile(if (segments.last() in MODULE_ROOTS) segments.dropLast(1) else segments, file)
            }
        }

    private companion object {
        val MODULE_ROOTS = setOf("lib", "main", "mod")
    }
}

/** An item of the crate, and the module that its names are read in. */
internal class CrateItem(
    val module: List<String>,
    val item: Item,
) {
    /** What tells this item from every other of the crate: `["polyfill", "slice", "AsChunks"]`. */
    val path: List<String> = module + item.declaredName()!!
}

/** An implementation of the crate, and the module that it stands in. */
internal class CrateImpl(
    val module: List<String>,
    val item: Item.Impl,
)

/** The items of a crate as one target profile compiles them, found by the paths that its modules name them by. */
internal class CrateIndex(
    files: List<CrateFile>,
) {
    private class Module {
        val items = hashMapOf<String, CrateItem>()
        val uses = hashMapOf<String, List<String>>()
        val globs = mutableListOf<List<String>>()
    }

    private val modules = hashMapOf<List<String>, Module>()
    val impls = mutableListOf<CrateImpl>()

    /** The implementations of each type, by its path. */
    private val implsOf = hashMapOf<List<String>, MutableList<CrateImpl>>()

    init {
        for (file in files) add(file.module, file.file.items)
        for (impl in impls) {
            val type = (unwrapSynType(impl.item.selfType) as? SynType.Path)?.path?.cleanIdentStrings() ?: continue
            resolve(type, impl.module)?.let { implsOf.getOrPut(it.path) { mutableListOf() } += impl }
        }
    }

    private fun add(at: List<String>, items: List<Item>) {
        val module = modules.getOrPut(at) { Module() }
        val inBodies =
            object : Visit() {
                override fun visitItemUse(i: Item.Use) = addUse(module, i.tree, emptyList(), isInBody = true)
            }
        for (item in items) {
            if (itemHasDocOnlyCfg(item)) continue
            when (item) {
                is Item.Use -> addUse(module, item.tree, emptyList(), isInBody = false)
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
                    item.declaredName()?.let { module.items.getOrPut(it) { CrateItem(at, item) } }
                    if (item is Item.Fn) inBodies.visitItem(item)
                }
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
        for (name in path) {
            at =
                when (name) {
                    "crate" -> emptyList()
                    "self" -> at
                    "super" -> if (at.isEmpty()) return null else at.dropLast(1)
                    else -> childModule(at, name, seen) ?: return null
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

    private companion object {
        const val MAX_CONSTANTS = 16
    }

    fun implsOf(type: CrateItem): List<CrateImpl> = implsOf[type.path].orEmpty()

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

    val items: List<CrateItem> get() = modules.values.flatMap { it.items.values }
}

internal fun Item.Impl.fns(): List<ImplItem.Fn> = items.filterIsInstance<ImplItem.Fn>().filterNot(::implItemHasDocOnlyCfg)

private fun Item.declaredName(): String? =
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
