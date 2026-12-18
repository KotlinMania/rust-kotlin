package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.gen.Visit

/**
 * [block] with the parts of a slice that a pattern borrows to write as the elements that they are:
 * `elements[elements.len() - 1]` for the `*last` after `let [.., last] = &mut self.0;`. A Kotlin `val` of such a part is
 * a copy of the number it holds, and what is written to the part has to reach the slice.
 *
 * `[*a, *b] = value;` becomes one assignment for each part, of what `let [part0, part1] = value;` gives.
 */
internal fun withWrittenSliceParts(block: Block): Block {
    val stmts = block.stmts.map(::withSeparateAssignments).toMutableList()
    for (at in stmts.indices) {
        val local = stmts[at] as? Stmt.Local ?: continue
        val value = local.init?.takeIf { it.diverge == null }?.expr as? Expr.Reference ?: continue
        val parts = (local.pat as? Pat.Slice)?.elems?.toList() ?: continue
        if (value.mutability == null || parts.any { it !is Pat.Rest && it !is Pat.Wild && (it as? Pat.Ident)?.subpat != null }) continue
        val slice = generateSequence(0) { it + 1 }.map { if (it == 0) "elements" else "elements$it" }.first { !block.toTokenStream().hasAnyIdent(setOf(it)) }
        val rest = parts.indexOfFirst { it is Pat.Rest }
        val places =
            parts
                .withIndex()
                .filter { it.value is Pat.Ident }
                .associate { (index, part) ->
                    val element = if (rest in 0 until index) "$slice.len() - ${parts.size - index}" else "$index"
                    (part as Pat.Ident).ident.cleanIdent() to parseRustExpr("$slice[$element]")
                }
        val uses = PartUses(places.keys)
        for (later in stmts.drop(at + 1)) uses.visitStmt(later)
        if (!uses.areWritten || uses.areNamed) continue
        stmts[at] = statementOf("let $slice = ${value.toTokenStream()};")
        val places1 = PartPlaces(places)
        for (later in at + 1..stmts.lastIndex) stmts[later] = places1.foldStmt(stmts[later])
    }
    return block.copy(stmts = stmts)
}

private fun statementOf(source: String): Stmt = (parseRustExpr("{ $source }") as Expr.BlockExpr).block.stmts.single()

private fun withSeparateAssignments(stmt: Stmt): Stmt {
    val assignment = (stmt as? Stmt.ExprStmt)?.expr as? Expr.Assign ?: return stmt
    val parts = (assignment.left as? Expr.Array)?.elems?.toList() ?: return stmt
    val names = parts.indices.joinToString(", ") { "part$it" }
    val written = parts.withIndex().joinToString(" ") { (at, part) -> "${part.toTokenStream()} = part$at;" }
    return stmt.copy(expr = parseRustExpr("{ let [$names] = ${assignment.right.toTokenStream()}; $written }"))
}

/** The name in [names] that [e] is the place behind, as `*name` is. */
private fun partBehind(e: Expr, names: Set<String>): String? =
    ((e as? Expr.Unary)?.takeIf { it.op is UnOp.Deref }?.expr as? Expr.Path)
        ?.takeIf { it.qself == null }
        ?.path
        ?.singleSegment()
        ?.cleanIdent()
        ?.takeIf { it in names }

/** How the statements after a pattern use the parts that it has [names] for. */
private class PartUses(
    private val names: Set<String>,
) : Visit() {
    var areWritten = false

    /** Whether a part is used as the reference that it is, or its name is given to something else. */
    var areNamed = false

    override fun visitExpr(e: Expr) {
        val written = (e as? Expr.Assign)?.left ?: (e as? Expr.Binary)?.takeIf { it.op.isAssignment() }?.left
        if (written != null && partBehind(written, names) != null) areWritten = true
        if (partBehind(e, names) != null) return
        if (e is Expr.Path && e.qself == null && e.path.singleSegment()?.cleanIdent() in names) areNamed = true
        super.visitExpr(e)
    }

    override fun visitPat(p: Pat) {
        if (p is Pat.Ident && p.ident.cleanIdent() in names) areNamed = true
        super.visitPat(p)
    }
}

private fun BinOp.isAssignment(): Boolean = toTokenStream().toString().let { it.endsWith("=") && it !in setOf("==", "!=", "<=", ">=") }

private class PartPlaces(
    private val places: Map<String, Expr>,
) : Fold() {
    override fun foldExpr(e: Expr): Expr = partBehind(e, places.keys)?.let(places::getValue) ?: super.foldExpr(e)
}
