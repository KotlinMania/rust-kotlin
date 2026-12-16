package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.Item

private const val POINTER_WIDTH: String = "target_pointer_width"

/**
 * The tests of [file] with what they expect of a 32-bit `usize` where they expect one thing of 32 bits and another of 64:
 * a `usize` of the port is an `Int` on every target.
 *
 * A test that writes a number of more than 32 bits asks by the same condition for the width of the machine's word, which
 * the crate shares with its C. That width is the target's, so such a test stays as it is.
 */
internal fun withUsizeWidthInTests(file: File, source: String): File =
    if (POINTER_WIDTH in source) UsizeWidthInTests().foldFile(file) else file

private class UsizeWidthInTests : ConditionsInTests(::ofUsize) {
    private var isOfUsize = false

    override val rewrites: Boolean get() = isTest && isOfUsize

    override fun foldTestFn(item: Item.Fn): Item.Fn {
        val outer = isOfUsize
        isOfUsize = isTest && !item.block.toTokenStream().writesWideNumber()
        return super.foldTestFn(item).also { isOfUsize = outer }
    }
}

/** This predicate with each `target_pointer_width = "…"` as it is for a `usize` of 32 bits. */
private fun ofUsize(predicate: List<TokenTree>): List<TokenTree> {
    val result = mutableListOf<TokenTree>()
    var at = 0
    while (at < predicate.size) {
        val tree = predicate[at]
        val width = (predicate.getOrNull(at + 2) as? TokenTree.Literal)?.value?.toString()
        when {
            tree is TokenTree.Group -> {
                val inside =
                    ofUsize(
                        tree.value
                            .stream()
                            .clone()
                            .toList(),
                    )
                result += RustTokenCursor.groupTree(tree.value.delimiter(), inside, tree.value.span())
            }
            tree is TokenTree.Ident && tree.value.cleanIdent() == POINTER_WIDTH && width != null -> {
                result += RustTokenCursor.identTree(if (width == "\"32\"") "all" else "any", tree.span())
                result += RustTokenCursor.groupTree(Delimiter.Parenthesis)
                at += 2
            }
            else -> result += tree
        }
        at++
    }
    return result
}

private val INTEGER = Regex("(0x[0-9a-f]+|0b[01]+|0o[0-7]+|[0-9]+)(?:[iu](?:8|16|32|64|128|size))?")

/** Whether an integer is written here that 32 bits do not hold. */
private fun TokenStream.writesWideNumber(): Boolean =
    clone().toList().any { tree ->
        when (tree) {
            is TokenTree.Group -> tree.value.stream().writesWideNumber()
            is TokenTree.Literal -> {
                val digits =
                    INTEGER
                        .matchEntire(
                            tree.value
                                .toString()
                                .replace("_", "")
                                .lowercase(),
                        )?.groupValues
                        ?.get(1)
                val radix = digits?.let { mapOf("0x" to 16, "0b" to 2, "0o" to 8)[it.take(2)] }
                val value = if (radix == null) digits?.toULongOrNull() else digits.drop(2).toULongOrNull(radix)
                digits != null && (value == null || value > UInt.MAX_VALUE)
            }
            else -> false
        }
    }
