package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.Group
import io.github.kotlinmania.procmacro2.Spacing
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.ExprParse
import io.github.kotlinmania.syn.parse2

private const val POSTFIX = 14
private const val UNARY = 13
private const val CAST = 12
private const val COMPARISON = 5
private const val RANGE = 2
private const val LOWEST = 0

private val BINARY_ORDER: Map<String, Int> =
    listOf(
        listOf("*", "/", "%") to 11,
        listOf("+", "-") to 10,
        listOf("<<", ">>") to 9,
        listOf("&") to 8,
        listOf("^") to 7,
        listOf("|") to 6,
        listOf("==", "!=", "<", ">", "<=", ">=") to COMPARISON,
        listOf("&&") to 4,
        listOf("||") to 3,
    ).flatMap { (signs, order) -> signs.map { it to order } }.toMap()

/** The words after which an operator sign is a unary one. */
private val WORDS_BEFORE_A_VALUE = setOf("return", "break", "in", "if", "while", "match", "else", "mut", "let", "move", "as")

/**
 * [argument], which a macro took as one `expr`, as it stands between [before] and [after] in the macro's body. rustc computes
 * it as one value whatever is beside it, `$a * 2` of `x + y` is `(x + y) * 2`, so it is put in parentheses where the operators
 * beside it would take it apart.
 */
internal fun macroArgumentInPlace(argument: List<TokenTree>, before: List<TokenTree>, after: List<TokenTree>): List<TokenTree> {
    if (argument.size < 2) return argument
    val onLeft = orderOfOperatorBefore(before)
    val onRight = orderOfOperatorAfter(after)
    if (onLeft == null && onRight == null) return argument
    val own = orderOf(argument) ?: return argument
    val isTakenByLeft = onLeft != null && own <= onLeft && own < UNARY
    val isTakenByRight = onRight != null && (own < onRight || (own == onRight && own == COMPARISON))
    return if (isTakenByLeft || isTakenByRight) listOf(TokenTree.Group(Group(Delimiter.Parenthesis, TokenStream.fromTokenTrees(argument)))) else argument
}

/** How tightly the last operation that [argument] computes binds, or null where it is none. */
private fun orderOf(argument: List<TokenTree>): Int? =
    when (val expr = parse2(ExprParse::parse, TokenStream.fromTokenTrees(argument)).getOrNull()) {
        is Expr.Binary -> BINARY_ORDER[signOf(expr.op)] ?: LOWEST
        is Expr.Unary, is Expr.Reference, is Expr.RawAddr -> UNARY
        is Expr.Cast -> CAST
        is Expr.Range -> RANGE
        is Expr.Closure, is Expr.Assign, is Expr.Return, is Expr.Break -> LOWEST
        else -> null
    }

private fun signOf(op: BinOp): String {
    val tokens = TokenStream.new()
    op.toTokens(tokens)
    return tokens.toList().joinToString("") { (it as TokenTree.Punct).value.asChar().toString() }
}

private fun orderOfOperatorBefore(before: List<TokenTree>): Int? {
    val last = before.lastOrNull()
    if ((last as? TokenTree.Ident)?.value?.toString() == "mut") return if (isPunct(before.getOrNull(before.size - 2), '&')) UNARY else null
    var start = before.size
    while (start > 0 && before[start - 1] is TokenTree.Punct && (start == before.size || isJoint(before[start - 1]))) start--
    val sign = before.drop(start).joinToString("") { (it as TokenTree.Punct).value.asChar().toString() }
    val isAfterValue =
        when (val value = before.getOrNull(start - 1)) {
            is TokenTree.Ident -> value.value.toString() !in WORDS_BEFORE_A_VALUE
            is TokenTree.Literal, is TokenTree.Group -> true
            else -> isPunct(value, '?')
        }
    if (isAfterValue) return BINARY_ORDER[sign]
    return if (sign in setOf("-", "!", "*", "&", "&&")) UNARY else null
}

private fun orderOfOperatorAfter(after: List<TokenTree>): Int? =
    when (val next = after.firstOrNull()) {
        is TokenTree.Ident -> if (next.value.toString() == "as") CAST else null
        is TokenTree.Group -> if (next.value.delimiter() == Delimiter.Parenthesis || next.value.delimiter() == Delimiter.Bracket) POSTFIX else null
        is TokenTree.Punct -> {
            val end = (after.indexOfFirst { !isJoint(it) } + 1).takeIf { it > 0 } ?: after.size
            val sign =
                after.take(end).joinToString("") {
                    (it as? TokenTree.Punct)
                        ?.value
                        ?.asChar()
                        ?.toString()
                        .orEmpty()
                }
            if (sign == "." || sign == "?" || sign.startsWith("?")) POSTFIX else BINARY_ORDER[sign]
        }
        else -> null
    }

private fun isPunct(tree: TokenTree?, sign: Char): Boolean = (tree as? TokenTree.Punct)?.value?.asChar() == sign

private fun isJoint(tree: TokenTree): Boolean = (tree as? TokenTree.Punct)?.value?.spacing() == Spacing.Joint
