package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.gen.Visit

/**
 * `&mut x.0` as an argument, where `x` keeps its array in native memory for C to read. The field gives a copy there,
 * so what the callee writes into the copy is put back after the call.
 */
internal fun KotlinJ2KEmitter.tryExtractHeldArrayArg(
    argExpr: Expr,
    argIndex: Int,
    indent: String,
    selfTypeName: String?,
): Triple<String, String, String>? {
    val reference = unwrapParenOrGroupExpr(argExpr) as? Expr.Reference ?: return null
    if (reference.mutability == null) return null
    val place = unwrapParenOrGroupExpr(reference.expr) as? Expr.Field ?: return null
    if (keyOf(place) in currentHeldArrays || heldArrayType(place, selfTypeName) == null) return null
    val field = renderExpr(place, indent, selfTypeName)
    val lent = "subSlice$argIndex"
    return Triple("val $lent = $field", lent, "$field = $lent")
}

/** The type of the array that [place] is, where that is the field of a newtype that keeps it in native memory. */
internal fun KotlinJ2KEmitter.heldArrayType(
    place: Expr.Field,
    selfTypeName: String?,
): String? {
    val owner = inferExprRenderedType(place.base, selfTypeName)?.headKotlinTypePath()?.simpleKotlinTypeName() ?: return null
    if (!isHeldInNativeMemory(owner)) return null
    return expandValueAlias(inferExprRenderedType(place, selfTypeName))?.trim()?.takeIf { it in PRIMITIVE_ARRAY_TYPES }
}

/**
 * The parameters written as `Xi(xi): &mut Xi` of a newtype that keeps its array in native memory. `xi` is a copy of the
 * array there, so each of these statements puts what the function made of it back into the newtype.
 */
internal fun KotlinJ2KEmitter.writtenHeldParts(
    sig: Signature,
    selfTypeName: String?,
): List<String> =
    sig.inputs.toList().filterIsInstance<FnArg.Typed>().mapIndexedNotNull { index, arg ->
        val pattern = unwrapTransparentPat(arg.patType.pat) as? Pat.TupleStruct ?: return@mapIndexedNotNull null
        val type = (arg.patType.ty as? SynType.Reference)?.takeIf { it.mutability != null }?.elem ?: return@mapIndexedNotNull null
        val local =
            (
                pattern.elems
                    .toList()
                    .singleOrNull()
                    ?.let(::unwrapTransparentPat) as? Pat.Ident
            )?.ident?.cleanIdent() ?: return@mapIndexedNotNull null
        val owner = renderType(type, selfTypeName).headKotlinTypePath().simpleKotlinTypeName()
        if (!isHeldInNativeMemory(owner)) return@mapIndexedNotNull null
        val name = scopeBuilder.resolveLocalKotlinName(local) ?: rustValueIdentToKotlin(local)
        "${extractParamName(pattern, index)}.${tupleFieldPropertyName(0, 1)} = $name"
    }

/** The function body [rendered], which begins with [leading], with [parts] put back however it is left. */
internal fun putBackHeldParts(
    rendered: String,
    leading: List<String>,
    parts: List<String>,
    block: Block,
    indent: String,
): String {
    if (parts.isEmpty()) return rendered
    val start = "{\n" + leading.joinToString("") { "$it\n" }
    val end = "\n$indent}"
    if (!rendered.startsWith(start) || !rendered.endsWith(end)) return rendered
    val body = rendered.removePrefix(start).removeSuffix(end)
    val putBack = parts.joinToString("\n") { "$indent    $it" }
    if (!LeavesEarly().isIn(block)) return "$start$body\n$putBack$end"
    return "$start$indent    try {\n$body\n$indent    } finally {\n${putBack.prependIndent("    ")}\n$indent    }$end"
}

/** Whether a function body gives a value or is left before its end. */
private class LeavesEarly : Visit() {
    private var found = false

    fun isIn(block: Block): Boolean {
        visitBlock(block)
        return found || (block.stmts.lastOrNull() as? Stmt.ExprStmt)?.let { it.semiToken == null } == true
    }

    override fun visitExprReturn(e: Expr.Return) {
        found = true
    }

    override fun visitExprTry(e: Expr.Try) {
        found = true
    }

    override fun visitExprClosure(e: Expr.Closure) = Unit

    override fun visitItem(i: Item) = Unit
}

/** Whether the array that the newtype [owner] is made of lives in a native cell. */
private fun KotlinJ2KEmitter.isHeldInNativeMemory(owner: String): Boolean {
    val struct =
        sameFileNestedItems(file.items)
            .filterIsInstance<Item.Struct>()
            .firstOrNull { !itemHasDocOnlyCfg(it) && rustTypeIdentToKotlin(it.ident.toString()) == owner }
    if (struct != null) return sourceTransparentField(struct, owner) != null
    return scopedAbiKeysForRenderedType(owner).any { it in headerContext.crateTransparentArrayNewtypes }
}

/** Whether [expr] is a local that Rust has as a `&[u64]` and Kotlin as an array of its own, as `let one = &one[..n]` makes. */
internal fun KotlinJ2KEmitter.isArrayGivenAsSlice(expr: Expr, selfTypeName: String?): Boolean {
    val local = unwrapParenOrGroupExpr(expr) as? Expr.Path ?: return false
    val slice = expressionTypes?.typeOf(local) as? SynType.Reference ?: return false
    return slice.mutability == null && slice.elem is SynType.Slice && inferExprRenderedType(local, selfTypeName)?.trim() in PRIMITIVE_ARRAY_TYPES
}

/** `&array[..]`, the whole of an array of integers as the slice that Kotlin has as a list: the type of that list. */
internal fun KotlinJ2KEmitter.wholeArrayAsList(
    expr: Expr,
    selfTypeName: String?,
): String? {
    val reference = unwrapParenOrGroupExpr(expr) as? Expr.Reference ?: return null
    if (reference.mutability != null) return null
    val place = unwrapParenOrGroupExpr(reference.expr) as? Expr.Index ?: return null
    val range = unwrapParenOrGroupExpr(place.index) as? Expr.Range ?: return null
    if (range.start != null || range.end != null) return null
    val type = expandValueAlias(inferExprRenderedType(place.expr, selfTypeName))?.trim() ?: return null
    if (type !in PRIMITIVE_ARRAY_TYPES) return null
    return "List<${PrimitiveArrayTypeCatalog.elemType(type, "Float")}>"
}
