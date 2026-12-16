package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.Spacing
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.File

/**
 * An integration test written as a module of the [library] that it tests, for all that is known of the library's code to be
 * known in the test: `ring::aead` is `crate::aead` there. A path from the test's own root goes there from the module that it
 * stands in. Cargo compiles the test with `cfg(test)` and the library without, so that predicate is true wherever the test has it,
 * and `#[test]`, which leaves a function out where that is false, is written by the path that names the attribute itself.
 */
internal class CargoTestOfLibrary(
    private val library: String,
) {
    fun rewrite(file: File): File =
        SynAstFragmentParser.parseRawFile(TokenStream.fromTokenTrees(rewritten(file.toTokenStream().toList(), 0)))
            ?: error("the test of $library does not parse as a module of it")

    private fun rewritten(trees: List<TokenTree>, depth: Int): List<TokenTree> =
        buildList {
            for ((at, tree) in trees.withIndex()) {
                when (tree) {
                    is TokenTree.Group -> {
                        val inside = tree.value.stream().toList()
                        if (trees.punctAt(at - 1) == '#' && inside.size == 1 && inside.identAt(0) == "test") {
                            add(tree.holding(pathOf(listOf("core", "prelude", "v1", "test"), inside.single())))
                            continue
                        }
                        val isModule = tree.value.delimiter() == Delimiter.Brace && trees.identAt(at - 2) == "mod"
                        add(tree.holding(withTestOn(trees, at, inside) ?: rewritten(inside, if (isModule) depth + 1 else depth)))
                    }
                    is TokenTree.Ident ->
                        when {
                            !trees.isPathSeparator(at + 1) || trees.punctAt(at - 1) == '.' || trees.punctAt(at - 1) == '$' -> add(tree)
                            trees.isPathSeparator(at - 2) && (trees.identAt(at - 3) != null || trees.punctAt(at - 3) == '>') -> add(tree)
                            tree.value.cleanIdent() == library -> {
                                if (trees.isPathSeparator(at - 2)) repeat(2) { removeLast() }
                                add(RustTokenCursor.identTree("crate", tree.span()))
                            }
                            tree.toString() == "crate" -> addAll(rootFrom(depth, tree))
                            else -> add(tree)
                        }
                    else -> add(tree)
                }
            }
        }

    /** The path to the test's root from a module that is [depth] modules inside it. */
    private fun rootFrom(depth: Int, at: TokenTree): List<TokenTree> = pathOf(if (depth == 0) listOf("self") else List(depth) { "super" }, at)

    private fun pathOf(names: List<String>, at: TokenTree): List<TokenTree> =
        names.flatMapIndexed { index, name ->
            val separator = listOf(Spacing.Joint, Spacing.Alone).map { RustTokenCursor.punctTree(':', it, at.span()) }
            (if (index == 0) emptyList() else separator) + RustTokenCursor.identTree(name, at.span())
        }

    /** What the group at [at] holds with `test` as true, where that is a predicate: of `cfg!(…)`, `#[cfg(…)]` or `#[cfg_attr(…, …)]`. */
    private fun withTestOn(trees: List<TokenTree>, at: Int, inside: List<TokenTree>): List<TokenTree>? {
        val isMacro = trees.punctAt(at - 1) == '!' && trees.identAt(at - 2) == "cfg"
        val attribute = trees.identAt(0)?.takeIf { at == 1 && trees.size == 2 }
        if (!isMacro && attribute !in setOf("cfg", "cfg_attr")) return null
        val end = inside.indices.firstOrNull { attribute == "cfg_attr" && inside.punctAt(it) == ',' } ?: inside.size
        return testOn(inside.take(end)) + inside.drop(end)
    }

    private fun testOn(predicate: List<TokenTree>): List<TokenTree> =
        predicate.flatMapIndexed { at, tree ->
            when {
                tree is TokenTree.Group -> listOf(tree.holding(testOn(tree.value.stream().toList())))
                predicate.identAt(at) == "test" -> listOf(RustTokenCursor.identTree("all", tree.span()), RustTokenCursor.groupTree(Delimiter.Parenthesis))
                else -> listOf(tree)
            }
        }

    private fun List<TokenTree>.identAt(at: Int): String? = (getOrNull(at) as? TokenTree.Ident)?.value?.cleanIdent()

    private fun List<TokenTree>.punctAt(at: Int): Char? = (getOrNull(at) as? TokenTree.Punct)?.value?.asChar()

    private fun List<TokenTree>.isPathSeparator(at: Int): Boolean = punctAt(at) == ':' && punctAt(at + 1) == ':'

    private fun TokenTree.Group.holding(trees: List<TokenTree>): TokenTree = RustTokenCursor.groupTree(value.delimiter(), trees, value.span())
}
