package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.ExprParse
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.parse2

/** The macros of the standard library that take expressions, which rustc infers the types of with those around the macro. */
private val TAKING_EXPRESSIONS =
    setOf("assert", "assert_eq", "assert_ne", "debug_assert", "debug_assert_eq", "debug_assert_ne", "vec", "dbg") +
        setOf("format", "print", "println", "eprint", "eprintln", "write", "writeln", "panic", "unreachable", "todo", "unimplemented")

/** What each macro of some files is given, as the same expressions each time that it is asked for. */
internal class MacroArguments {
    private val found =
        object : NodeMap<Macro, Expr>() {
            override fun keyOf(node: Macro): String = "${node.path.lastCleanIdent()} ${node.tokens}"
        }

    /** `[a, b]` for `assert_eq!(a, b)` and `[x; n]` for `vec![x; n]`, or null where [mac] is not one that takes expressions. */
    fun listOf(mac: Macro): Expr? {
        if (mac.path.lastCleanIdent() !in TAKING_EXPRESSIONS) return null
        found[mac]?.let { return it }
        val list = RustTokenCursor.groupStreamTree(Delimiter.Bracket, mac.tokens.clone())
        return parse2(ExprParse::parse, TokenStream.fromTokenTrees(kotlin.collections.listOf(list))).getOrNull()?.also { found[mac] = it }
    }
}

/** The expressions of the list that this is. */
internal fun Expr.listed(): List<Expr> =
    when (this) {
        is Expr.Array -> elems.toList()
        is Expr.Repeat -> listOf(expr, len)
        else -> emptyList()
    }
