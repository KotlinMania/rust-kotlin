package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Spacing
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.UseTree

/**
 * [file] with `use crate::constant_time::verify;` for a `use constant_time::verify;` that goes through the name that
 * `use crate::constant_time;` gives the same module. A Kotlin import always has the whole path.
 */
internal fun withWholeImports(file: File): File {
    val items = wholeImports(file.items)
    return if (items === file.items) file else file.copy(items = items)
}

private fun wholeImports(items: List<Item>): List<Item> {
    val imported =
        items
            .filterIsInstance<Item.Use>()
            .flatMap(::moduleUseLeaves)
            .map { (it.alias ?: it.segments.last()) to it.segments }
            .filter { (name, path) -> path.size > 1 && path.first() != name }
            .toMap()
    return items.map { item ->
        when {
            item is Item.Use && item.leadingColon == null && item.tree is UseTree.Path -> throughImport(item, imported) ?: item
            item is Item.Mod && item.content is ModContent.Inline -> {
                val content = item.content as ModContent.Inline
                item.copy(content = content.copy(items = wholeImports(content.items)))
            }
            else -> item
        }
    }
}

private fun throughImport(item: Item.Use, imported: Map<String, List<String>>): Item? {
    val first = (item.tree as UseTree.Path).ident
    val path = imported[first.cleanIdent()] ?: return null
    if (first.cleanIdent() in setOf("crate", "self", "super")) return null
    val tokens = item.toTokenStream().toList()
    val at = tokens.indices.first { at -> (tokens[at] as? TokenTree.Ident)?.value?.toString() == "use" } + 1
    val whole =
        path.flatMapIndexed { index, name ->
            val separator = listOf(Spacing.Joint, Spacing.Alone).map { RustTokenCursor.punctTree(':', it, first.span()) }
            (if (index == 0) emptyList() else separator) + RustTokenCursor.identTree(name, first.span())
        }
    return SynAstFragmentParser.parseRawFile(TokenStream.fromTokenTrees(tokens.take(at) + whole + tokens.drop(at + 1)))?.items?.singleOrNull()
}
