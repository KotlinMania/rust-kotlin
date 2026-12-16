package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.gen.Visit

/**
 * `for (name, used) in &mut pairs { *used = true; }`: a loop that writes parts of the tuples it goes through.
 *
 * A Kotlin tuple never changes, so a part is written by putting another tuple in its place in the sequence. The loop goes
 * through the indices for that: `for written_at in 0..pairs.len() { let (name, _) = &pairs[written_at]; pairs[written_at].1 = true; }`.
 */
internal class WrittenTupleLoop private constructor(
    private val loop: Expr.ForLoop,
    val sequence: Expr,
    private val written: Map<String, Int>,
) {
    /** The loop through the indices, with [body], the body of this loop as it is to be written. */
    fun throughIndices(body: Block): Expr.ForLoop {
        val place = "${sequence.toTokenStream()}[$INDEX]"
        val parts =
            (loop.pat as Pat.Tuple).elems.toList().joinToString(", ") { part ->
                if ((part as? Pat.Ident)?.ident?.cleanIdent() in written) "_" else part.toTokenStream().toString()
            }
        val indexed = parseRustExpr("for $INDEX in 0..${sequence.toTokenStream()}.len() { let ($parts) = &$place; }") as Expr.ForLoop
        val places = written.mapValues { (_, at) -> parseRustExpr("$place.$at") }
        val inPlace =
            object : Fold() {
                override fun foldExpr(e: Expr): Expr = e.dereferenced()?.let(places::get) ?: super.foldExpr(e)
            }.foldBlock(body)
        return indexed.copy(label = loop.label, body = inPlace.copy(stmts = indexed.body.stmts + inPlace.stmts))
    }

    companion object {
        private const val INDEX = "written_at"

        fun of(loop: Expr.ForLoop): WrittenTupleLoop? {
            val borrow = (loop.expr as? Expr.Reference)?.takeIf { it.mutability != null }?.expr
            val sequence = borrow ?: (loop.expr as? Expr.MethodCall)?.takeIf { it.method.cleanIdent() == "iter_mut" }?.receiver ?: return null
            val parts = (loop.pat as? Pat.Tuple)?.elems?.toList() ?: return null
            if (!sequence.isPlace() || parts.any { it !is Pat.Wild && (it as? Pat.Ident)?.subpat != null }) return null
            val names = parts.map { (it as? Pat.Ident)?.ident?.cleanIdent() }
            val assigned = hashSetOf<String>()
            object : Visit() {
                override fun visitExprAssign(e: Expr.Assign) {
                    e.left.dereferenced()?.let(assigned::add)
                    super.visitExprAssign(e)
                }

                override fun visitExprBinary(e: Expr.Binary) {
                    if (e.op.assigns()) e.left.dereferenced()?.let(assigned::add)
                    super.visitExprBinary(e)
                }
            }.visitBlock(loop.body)
            val written = names.withIndex().filter { it.value in assigned }.associate { it.value!! to it.index }
            return if (written.isEmpty()) null else WrittenTupleLoop(loop, sequence, written)
        }

        /** Whether [block] has a loop that this class may be for. */
        fun isIn(block: Block): Boolean {
            var found = false
            object : Visit() {
                override fun visitExprForLoop(e: Expr.ForLoop) {
                    found = found || of(e) != null
                    super.visitExprForLoop(e)
                }
            }.visitBlock(block)
            return found
        }

        private fun Expr.isPlace(): Boolean = this is Expr.Path || (this is Expr.Field && base.isPlace())

        /** The name in `*name`. */
        private fun Expr.dereferenced(): String? =
            (((this as? Expr.Unary)?.takeIf { it.op is UnOp.Deref }?.expr) as? Expr.Path)?.path?.singleSegment()?.cleanIdent()
    }
}

/** Whether the operator writes to what is on its left, as `+=` does. */
internal fun BinOp.assigns(): Boolean =
    this is BinOp.AddAssign || this is BinOp.SubAssign || this is BinOp.MulAssign || this is BinOp.DivAssign || this is BinOp.RemAssign ||
        this is BinOp.BitXorAssign || this is BinOp.BitAndAssign || this is BinOp.BitOrAssign || this is BinOp.ShlAssign || this is BinOp.ShrAssign
