package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.gen.Fold

internal const val DEBUG_ASSERTIONS: String = "debug_assertions"

/**
 * The tests of [file] as `cargo test` compiles them, which is with debug assertions: a test that the crate leaves out of a
 * debug build, because it takes too long there, is left out, and `cfg!(debug_assertions)` is true in a test. The crate's own
 * code stays that of a release build.
 */
internal fun withDebugTests(file: File, source: String): File =
    if (DEBUG_ASSERTIONS in source) ConditionsInTests { it.withTrue(DEBUG_FLAGS) }.foldFile(file) else file

private val DEBUG_FLAGS = setOf(DEBUG_ASSERTIONS)

/** Every condition of a `cfg` in test code as [rewritten]. */
internal open class ConditionsInTests(
    private val rewritten: (List<TokenTree>) -> List<TokenTree>,
) : Fold() {
    protected var isTest: Boolean = false
        private set

    /** Whether the conditions at this place are to be rewritten. */
    protected open val rewrites: Boolean get() = isTest

    private fun <T> within(attributes: List<Attribute>, fold: () -> T): T {
        val outer = isTest
        isTest = outer || attributes.any { it.path().lastCleanIdent() == "test" || it.cfgPredicate()?.let(::requiresTest) == true }
        return fold().also { isTest = outer }
    }

    override fun foldItemMod(item: Item.Mod): Item.Mod = within(item.attrs) { super.foldItemMod(item) }

    override fun foldItemFn(item: Item.Fn): Item.Fn = within(item.attrs) { foldTestFn(item) }

    protected open fun foldTestFn(item: Item.Fn): Item.Fn = super.foldItemFn(item)

    override fun foldAttribute(a: Attribute): Attribute {
        val predicate = a.cfgPredicate()?.takeIf { rewrites } ?: return super.foldAttribute(a)
        return a.copy(meta = (a.meta as Meta.List).copy(tokens = TokenStream.fromTokenTrees(rewritten(predicate))))
    }

    override fun foldMacro(mac: Macro): Macro {
        if (!rewrites || mac.path.lastCleanIdent() != "cfg") return super.foldMacro(mac)
        return mac.copy(tokens = TokenStream.fromTokenTrees(rewritten(mac.tokens.clone().toList())))
    }
}

private fun Attribute.cfgPredicate(): List<TokenTree>? =
    (meta as? Meta.List)
        ?.takeIf { it.path.isIdent("cfg") }
        ?.tokens
        ?.clone()
        ?.toList()

/** Whether [predicate] only holds in a test: `test` or `all(test, …)`. */
private fun requiresTest(predicate: List<TokenTree>): Boolean {
    val cursor = RustTokenCursor(predicate)
    if (cursor.size == 1) return cursor.cleanIdentAt(0) == "test"
    val clauses = cursor.takeIf { it.size == 2 && it.cleanIdentAt(0) == "all" }?.groupAt(1, Delimiter.Parenthesis) ?: return false
    return RustTokenCursor(clauses.stream().clone().toList()).splitByTopLevelPunct(',').any(::requiresTest)
}

/** This predicate of a `cfg` with the [flags] as true. */
internal fun List<TokenTree>.withTrue(flags: Set<String>): List<TokenTree> =
    flatMap { tree ->
        when {
            tree is TokenTree.Group ->
                listOf(
                    RustTokenCursor.groupTree(
                        tree.value.delimiter(),
                        tree.value
                            .stream()
                            .toList()
                            .withTrue(flags),
                        tree.value.span(),
                    ),
                )
            tree is TokenTree.Ident && tree.value.cleanIdent() in flags ->
                listOf(RustTokenCursor.identTree("all", tree.span()), RustTokenCursor.groupTree(Delimiter.Parenthesis))
            else -> listOf(tree)
        }
    }
