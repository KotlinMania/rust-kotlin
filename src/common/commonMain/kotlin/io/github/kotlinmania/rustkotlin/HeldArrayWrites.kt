package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.gen.Visit

/**
 * The arrays that newtypes keep in native memory, while the statements of one block write to parts of them. The field of
 * such a newtype gives a copy of its array, so what is written to a part of the copy is put back into the newtype:
 *
 * `self.0.fill(0);` is `val held = this.value`, the statement with `held` in place of the field, and
 * `this.value = held`. For `let counter = &mut self.0;` the copy is the local, and it is put back after each later statement
 * that writes to it.
 */
internal class HeldArrayWrites(
    private val emitter: KotlinJ2KEmitter,
    private val selfTypeName: String?,
) {
    /** An array that is written to through the locals [names], and the Kotlin [putBack] that stores it in its newtype. */
    private class Held(
        val names: MutableSet<String>,
        val putBack: String,
    )

    private val lent = mutableListOf<Held>()

    /** What is written before and after one statement. */
    class Around(
        val before: List<String>,
        val places: Map<String, String>,
        val after: () -> List<String>,
    )

    /** [stmt] as two statements, where what it stores into a held array may itself change that array: Rust computes it first. */
    fun withValueFirst(stmt: Stmt): List<Stmt> {
        val assignment = (stmt as? Stmt.ExprStmt)?.expr as? Expr.Assign ?: return listOf(stmt)
        val place = heldPlacesIn(stmt).singleOrNull() ?: return listOf(stmt)
        if (!mentions(assignment.right, place)) return listOf(stmt)
        val value = (parseRustExpr("{ let stored = 0; }") as Expr.BlockExpr).block.stmts.single() as Stmt.Local
        return listOf(
            value.copy(init = value.init!!.copy(expr = assignment.right)),
            stmt.copy(expr = assignment.copy(right = parseRustExpr("stored"))),
        )
    }

    fun around(stmt: Stmt): Around {
        val places = heldPlacesIn(stmt)
        val locals = (stmt as? Stmt.Local)?.let { namesIn(it.pat) }.orEmpty()
        val init = (stmt as? Stmt.Local)?.init?.expr?.let(::unwrapExprParens)
        val written = lent.filter { WritesThrough(it.names).isIn(stmt) }
        if (init is Expr.Reference && init.mutability != null) {
            val place = unwrapExprParens(init.expr)
            if (place is Expr.Field && isHeld(place)) {
                val field = emitter.renderExpr(place, "", selfTypeName)
                val local = (stmt.pat as? Pat.TypeAscription)?.pat ?: stmt.pat
                val name = (local as? Pat.Ident)?.ident?.cleanIdent()
                if (name != null) {
                    return Around(emptyList(), emptyMap()) {
                        lent.forEach { it.names -= name }
                        lent += Held(mutableSetOf(name), "$field = ${arrayIn(name, place)}")
                        emptyList()
                    }
                }
            }
        }
        val copies =
            places.map { place ->
                val type = emitter.heldArrayType(place, selfTypeName)!!
                val name = emitter.scopeBuilder.bindLocal("_held", "held", place.dotToken.span).kotlinName
                emitter.currentTypedLocals += name to type
                Triple(place, name, emitter.renderExpr(place, "", selfTypeName))
            }
        val lends = init != null && copies.any { (place, _, _) -> writtenPlace(init)?.let(::rootOf)?.let { samePlace(it, place) } == true }
        val lendsOn = init != null && written.any { held -> (writtenPlace(init)?.let(::rootOf) as? Expr.Path)?.path?.singleSegment()?.cleanIdent() in held.names }
        return Around(copies.map { (_, name, field) -> "val $name = $field" }, copies.associate { (place, name, _) -> keyOf(place) to name }) {
            lent.forEach { it.names -= locals }
            if (lendsOn) written.forEach { it.names += locals }
            if (lends) copies.forEach { (_, name, field) -> lent += Held(locals.toMutableSet(), "$field = $name") }
            val changed = if (lends) emptyList() else copies.map { (_, name, field) -> "$field = $name" }
            changed + written.map { it.putBack }
        }
    }

    private fun arrayIn(
        name: String,
        place: Expr.Field,
    ): String {
        val local = emitter.scopeBuilder.resolveLocalKotlinName(name) ?: rustValueIdentToKotlin(name)
        val heldType = emitter.heldArrayType(place, selfTypeName)
        val isList = emitter.currentTypedLocals[local]?.headKotlinTypePath()?.simpleKotlinTypeName() in setOf("List", "MutableList")
        return if (isList && heldType?.startsWith("RustArray<") != true) "$local.to$heldType()" else local
    }

    /** The held arrays that [stmt] writes to in part, apart from what its own blocks write. */
    private fun heldPlacesIn(stmt: Stmt): List<Expr.Field> {
        val places = PlacesWritten().of(stmt).filter { keyOf(it) !in emitter.currentHeldArrays && isHeld(it) }
        return places.distinctBy(::keyOf)
    }

    private fun isHeld(place: Expr.Field): Boolean = emitter.heldArrayType(place, selfTypeName) != null

    /** Whether [value] uses the newtype that has [place] for more than that field. */
    private fun mentions(
        value: Expr,
        place: Expr.Field,
    ): Boolean {
        val owner = place.base.toTokenStream().toString()
        var found = false
        object : Visit() {
            override fun visitExpr(e: Expr) {
                if (e is Expr.Field && samePlace(e, place)) return
                if (e is Expr.Path && e.toTokenStream().toString() == owner) found = true
                super.visitExpr(e)
            }
        }.visitExpr(value)
        return found
    }
}

/** What a newtype's field is looked up by in [KotlinJ2KEmitter.currentHeldArrays]. */
internal fun keyOf(place: Expr.Field): String = place.toTokenStream().toString()

private fun samePlace(
    e: Expr,
    place: Expr.Field,
): Boolean = e is Expr.Field && keyOf(e) == keyOf(place)

private fun namesIn(pat: Pat): Set<String> {
    val names = mutableSetOf<String>()
    object : Visit() {
        override fun visitPat(p: Pat) {
            if (p is Pat.Ident) names += p.ident.cleanIdent()
            super.visitPat(p)
        }
    }.visitPat(pat)
    return names
}

/** The place that [e] writes to or lends to be written to. */
internal fun writtenPlace(e: Expr): Expr? =
    when (e) {
        is Expr.Reference -> e.expr.takeIf { e.mutability != null }
        is Expr.MethodCall -> e.receiver.takeIf { writesSlice(e.method.cleanIdent()) }
        is Expr.Assign -> e.left
        is Expr.Binary -> e.left.takeIf { e.op.assigns() }
        else -> null
    }

/** The array that [place] is a part of, or what a chain of its views begins with. */
private fun rootOf(place: Expr): Expr =
    when (val e = unwrapExprParens(place)) {
        is Expr.Index -> rootOf(e.expr)
        is Expr.Unary -> if (e.op is UnOp.Deref) rootOf(e.expr) else e
        is Expr.Reference -> rootOf(e.expr)
        is Expr.MethodCall -> if (writesSlice(e.method.cleanIdent())) rootOf(e.receiver) else e
        else -> e
    }

/** The fields that a statement writes to in part or lends. A whole field that is stored or given to a function is not one. */
private class PlacesWritten : Visit() {
    private val places = mutableListOf<Expr.Field>()

    fun of(stmt: Stmt): List<Expr.Field> {
        val given = (stmt as? Stmt.ExprStmt)?.expr?.let(::unwrapExprParens)
        if (given is Expr.Reference) return emptyList()
        visitStmt(stmt)
        return places
    }

    override fun visitExpr(e: Expr) {
        val place = writtenPlace(e)
        val root = place?.let(::rootOf)
        if (root is Expr.Field && !(e is Expr.Assign && unwrapExprParens(place) === root)) places += root
        super.visitExpr(e)
    }

    override fun visitExprCall(e: Expr.Call) {
        visitExpr(e.func)
        e.args
            .toList()
            .filterNot(::isWholeField)
            .forEach(::visitExpr)
    }

    override fun visitExprMethodCall(e: Expr.MethodCall) {
        visitExpr(e.receiver)
        e.args
            .toList()
            .filterNot(::isWholeField)
            .forEach(::visitExpr)
    }

    /** `&mut x.0` as an argument, which has its own way back. */
    private fun isWholeField(argument: Expr): Boolean =
        (unwrapExprParens(argument) as? Expr.Reference)?.let { it.mutability != null && unwrapExprParens(it.expr) is Expr.Field } == true

    override fun visitBlock(b: Block) = Unit

    override fun visitItem(i: Item) = Unit
}

/** Whether a statement may write to an array through one of the locals [names]. */
private class WritesThrough(
    private val names: Set<String>,
) : Visit() {
    private var found = false

    fun isIn(stmt: Stmt): Boolean {
        if (names.isNotEmpty()) visitStmt(stmt)
        return found
    }

    private fun isLocal(e: Expr): Boolean =
        (e as? Expr.Path)
            ?.takeIf { it.qself == null }
            ?.path
            ?.singleSegment()
            ?.cleanIdent() in names

    override fun visitExpr(e: Expr) {
        val place = writtenPlace(e)
        if (place != null && isLocal(rootOf(place))) {
            found = true
            return
        }
        when {
            isLocal(e) -> found = true
            e is Expr.Index && isLocal(rootOf(e)) -> visitExpr(e.index)
            e is Expr.Reference && e.mutability == null && isLocal(rootOf(e)) -> Unit
            e is Expr.Unary && e.op is UnOp.Deref && isLocal(rootOf(e)) -> Unit
            e is Expr.MethodCall && isLocal(rootOf(e.receiver)) -> e.args.toList().forEach(::visitExpr)
            else -> super.visitExpr(e)
        }
    }

    override fun visitItem(i: Item) = Unit
}
