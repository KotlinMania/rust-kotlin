package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.gen.Visit

/**
 * The libraries of the project a Cargo test target can name, each under the name the target knows it by, and what a
 * glob import of one of their modules brings into scope.
 *
 * A test target is a crate of its own, so a name it takes from `use support::prelude::*;` is declared in another
 * crate. Kotlin's `import pkg.*` reaches only what the package itself declares, not what the Rust module re-exports,
 * so each such name the target uses is given an explicit `use` of the path that declares it.
 */
internal class CargoHarnessLocalCrates(
    private val metadataByAlias: Map<String, CrateRawAbiMetadata>,
) {
    val isEmpty: Boolean get() = metadataByAlias.isEmpty()

    operator fun contains(alias: String): Boolean = alias in metadataByAlias

    /**
     * The path that declares [name] as a glob import of module [module] of the crate [alias] sees it, or null when
     * that module does not export the name.
     */
    fun exportedPath(alias: String, module: List<String>, name: String): List<String>? =
        exportedPath(alias, module, name, hashSetOf())

    private fun exportedPath(
        alias: String,
        module: List<String>,
        name: String,
        visited: MutableSet<Pair<String, List<String>>>,
    ): List<String>? {
        val metadata = metadataByAlias[alias] ?: return null
        if (!visited.add(alias to module)) return null
        val subpackage = module.joinToString(".") { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
        val kotlinNames =
            listOf(
                rustTypeIdentToKotlin(name),
                rustFunctionIdentToKotlin(name),
                rustValueIdentToKotlin(name),
                rustConstIdentToKotlin(name),
            )
        if (kotlinNames.any { subpackage in metadata.symbolSubpackages[it].orEmpty() }) return listOf(alias) + module + name
        val childModule = listOf(subpackage, rustModuleIdentToKotlin(name.replace('-', '_'))).filter { it.isNotEmpty() }.joinToString(".")
        if (metadata.subpackageRawLeafNames[childModule] == name) return listOf(alias) + module + name
        val reexportKey = if (subpackage.isEmpty()) name else "$subpackage.$name"
        metadata.externallyVisibleUseReexports[reexportKey]?.let { target ->
            return declaringPath(alias, target, visited) ?: target.withCrateNamed(alias)
        }
        for (prefix in metadata.pubUseGlobs[subpackage].orEmpty()) {
            val root = prefix.firstOrNull() ?: continue
            val found = if (root == "crate") exportedPath(alias, prefix.drop(1), name, visited) else exportedPath(root, prefix.drop(1), name, visited)
            if (found != null) return found
        }
        return null
    }

    /** Follows a re-export's [target], written from inside the crate [alias], to the path that declares the item. */
    private fun declaringPath(alias: String, target: List<String>, visited: MutableSet<Pair<String, List<String>>>): List<String>? {
        if (target.size < 2) return null
        val owner = if (target.first() == "crate") alias else target.first()
        return exportedPath(owner, target.subList(1, target.lastIndex), target.last(), visited)
    }

    private fun List<String>.withCrateNamed(alias: String): List<String> = if (firstOrNull() == "crate") listOf(alias) + drop(1) else this
}

/**
 * Adds, in each module of [file], a `use` of the declaring path for every name the module's own code uses that
 * reaches it only through a glob import of a module of one of [crates]. A name the module declares or imports by
 * name is left alone: in Rust those take precedence over a glob.
 */
internal fun expandLocalCrateGlobImports(file: File, crates: CargoHarnessLocalCrates): File =
    if (crates.isEmpty) file else file.copy(items = expandLocalCrateGlobImports(file.items, crates))

private fun expandLocalCrateGlobImports(items: List<Item>, crates: CargoHarnessLocalCrates): List<Item> {
    val nested =
        items.map { item ->
            val inline = (item as? Item.Mod)?.content as? ModContent.Inline
            if (item is Item.Mod && inline != null) {
                item.copy(content = inline.copy(items = expandLocalCrateGlobImports(inline.items, crates)))
            } else {
                item
            }
        }
    val leaves = mutableListOf<UseLeaf>()
    nested.filterIsInstance<Item.Use>().forEach { collectUseLeaves(it.tree, emptyList(), leaves) }
    val globs =
        leaves
            .filter { it.segments.lastOrNull() == "*" && it.segments.first().removePrefix("r#") in crates }
            .map { leaf -> leaf.segments.dropLast(1).map { it.removePrefix("r#") } }
    if (globs.isEmpty()) return nested
    val bound =
        leaves.filter { it.segments.lastOrNull() != "*" }.mapTo(hashSetOf()) { (it.alias ?: it.segments.last()).removePrefix("r#") } +
            nested.mapNotNull { it.declaredName() }
    val used = linkedSetOf<String>()
    GlobImportedNameCollector(used).let { collector -> nested.forEach(collector::visitItem) }
    val added =
        used.filterNot { it in bound }.mapNotNull { name ->
            val path = globs.firstNotNullOfOrNull { glob -> crates.exportedPath(glob.first(), glob.drop(1), name) } ?: return@mapNotNull null
            if (path.last() == name) "use ${path.joinToString("::")};" else "use ${path.joinToString("::")} as $name;"
        }
    if (added.isEmpty()) return nested
    return recognizeRust(added.joinToString("\n")).file.items + nested
}

private fun Item.declaredName(): String? =
    when (this) {
        is Item.Fn -> sig.ident.toString()
        is Item.Struct -> ident.toString()
        is Item.Enum -> ident.toString()
        is Item.Union -> ident.toString()
        is Item.Trait -> ident.toString()
        is Item.ItemType -> ident.toString()
        is Item.Const -> ident.toString()
        is Item.Static -> ident.toString()
        is Item.Mod -> ident.toString()
        else -> null
    }?.removePrefix("r#")

/**
 * The names a module's code takes from its scope: the first segment of each path of two or more segments, a lone
 * segment that names a type or a constant or is called, and the same shapes among the tokens of a macro invocation.
 * A lone lower-case segment that is not called is a local variable far more often than an imported item.
 */
private class GlobImportedNameCollector(
    private val names: MutableSet<String>,
) : Visit() {
    override fun visitItemMod(i: Item.Mod) = Unit

    override fun visitItemUse(i: Item.Use) = Unit

    override fun visitPath(p: Path) {
        if (p.leadingColon == null) {
            val segments = p.segments.toList()
            val first =
                segments
                    .first()
                    .ident
                    .toString()
                    .removePrefix("r#")
            if (first !in PATH_KEYWORDS && (segments.size > 1 || first.first().isUpperCase())) names += first
        }
        super.visitPath(p)
    }

    override fun visitExprCall(e: Expr.Call) {
        val callee = (e.func as? Expr.Path)?.takeIf { it.qself == null }?.path
        if (callee != null && callee.leadingColon == null) {
            callee.segments
                .toList()
                .singleOrNull()
                ?.let { names += it.ident.toString().removePrefix("r#") }
        }
        super.visitExprCall(e)
    }

    override fun visitMacro(m: Macro) {
        collectFromTokens(m.tokens)
        super.visitMacro(m)
    }

    private fun collectFromTokens(stream: TokenStream) {
        val trees = stream.clone().toList()
        for ((index, tree) in trees.withIndex()) {
            when (tree) {
                is TokenTree.Group -> collectFromTokens(tree.value.stream())
                is TokenTree.Ident -> {
                    val name = tree.toString().removePrefix("r#")
                    if (name in PATH_KEYWORDS || name.isEmpty()) continue
                    val previous = trees.getOrNull(index - 1)
                    if (previous is TokenTree.Punct && previous.toString() in setOf(":", ".")) continue
                    val next = trees.getOrNull(index + 1)
                    val startsPath = next is TokenTree.Punct && next.toString() == ":" && (trees.getOrNull(index + 2) as? TokenTree.Punct)?.toString() == ":"
                    val isCalled = next is TokenTree.Group && next.value.delimiter() == Delimiter.Parenthesis
                    if (startsPath || isCalled || name.first().isUpperCase()) names += name
                }
                else -> Unit
            }
        }
    }

    private companion object {
        val PATH_KEYWORDS = setOf("crate", "self", "super", "Self")
    }
}
