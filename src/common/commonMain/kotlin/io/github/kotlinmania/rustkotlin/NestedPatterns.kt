package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.gen.Fold

/**
 * [file] with `let (part0, part1) = x; let (a, b) = part0; let (c, d) = part1;` for `let ((a, b), (c, d)) = x`, and the same at
 * the start of a `for` loop's body: a Kotlin declaration takes apart one tuple at a time. A tuple of more than three parts, which
 * Kotlin holds as a list, is taken apart in the body too: there each part gets its type.
 */
internal fun withSteppedPatterns(file: File, source: String): File {
    var count = 0

    fun name(): String = generateSequence { "part${count++}" }.first { it !in source }

    /** [pat] with a name for each tuple in it, and the declarations that take those apart. */
    fun stepped(pat: Pat): Pair<Pat, List<Stmt>>? {
        val tuple = unwrappedTuple(pat) ?: return null
        if (tuple.elems.toList().none { unwrappedTuple(it) != null }) return null
        val steps = mutableListOf<Stmt>()
        val outer =
            tuple.elems.toList().map { element ->
                if (unwrappedTuple(element) == null) return@map element
                val part = name()
                val inner = stepped(element)
                steps += declarationOf(inner?.first ?: element, part) ?: return null
                steps += inner?.second.orEmpty()
                (declarationOf(element, part, isName = true) ?: return null).pat
            }
        val text = outer.joinToString(", ", "(", if (outer.size == 1) ",)" else ")") { it.toTokenStream().toString() }
        return (declarationOf(text, "x") ?: return null).pat to steps
    }

    /** A name for [pat], a tuple that Kotlin holds as a list, and the declarations that take it apart. */
    fun held(pat: Pat): Pair<Pat, List<Stmt>>? {
        val tuple = unwrappedTuple(pat)?.takeIf { it.elems.toList().size > LARGEST_KOTLIN_TUPLE } ?: return null
        val whole = name()
        val inner = stepped(tuple)
        val steps = listOf(declarationOf(inner?.first ?: tuple, whole) ?: return null) + inner?.second.orEmpty()
        return (declarationOf(whole, whole) ?: return null).pat to steps
    }

    return object : Fold() {
        override fun foldBlock(block: Block): Block {
            val folded = super.foldBlock(block)
            if (folded.stmts.toList().none { it is Stmt.Local }) return folded
            return folded.copy(stmts = folded.stmts.toList().flatMap { stmt -> (stmt as? Stmt.Local)?.let(::steps) ?: listOf(stmt) })
        }

        private fun steps(local: Stmt.Local): List<Stmt>? {
            if (local.init == null || local.init?.diverge != null) return null
            val written = local.pat
            val (pat, steps) = stepped((written as? Pat.TypeAscription)?.pat ?: written) ?: return null
            return listOf(local.copy(pat = (written as? Pat.TypeAscription)?.copy(pat = pat) ?: pat)) + steps
        }

        override fun foldExpr(e: Expr): Expr {
            val folded = super.foldExpr(e)
            if (folded !is Expr.ForLoop) return folded
            val (pat, steps) = held(folded.pat) ?: stepped(folded.pat) ?: return folded
            return folded.copy(pat = pat, body = folded.body.copy(stmts = steps + folded.body.stmts.toList()))
        }
    }.foldFile(file)
}

/** `Triple`, the largest tuple that Kotlin has a class for. */
private const val LARGEST_KOTLIN_TUPLE = 3

private fun unwrappedTuple(pat: Pat): Pat.Tuple? =
    when (pat) {
        is Pat.Tuple -> pat
        is Pat.Reference -> unwrappedTuple(pat.pat)
        is Pat.PatParen -> unwrappedTuple(pat.pat)
        else -> null
    }

private fun declarationOf(pat: Pat, value: String, isName: Boolean = false): Stmt.Local? =
    declarationOf(if (isName) value else pat.toTokenStream().toString(), value)

private fun declarationOf(pat: String, value: String): Stmt.Local? =
    (parseRustExpr("{ let $pat = $value; }") as? Expr.BlockExpr)
        ?.block
        ?.stmts
        ?.toList()
        ?.singleOrNull() as? Stmt.Local
