package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Field
import io.github.kotlinmania.syn.FieldValue
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.gen.Visit

/*
 * A `Box<[T]>` is a list that nothing can be added to. Kotlin has it as a `List`, which cannot be written to either. A
 * type that lends what its box holds to be written to holds the `&mut [T]` that `Box::leak` makes of it, a `MutableList`.
 */

/** The methods of a slice that write to it, apart from those that say so in their name with a `mut`. */
private val WRITING_METHODS =
    setOf(
        "copy_from_slice",
        "clone_from_slice",
        "copy_within",
        "fill",
        "fill_with",
        "reverse",
        "rotate_left",
        "rotate_right",
        "swap",
        "swap_with_slice",
    )

/** Whether the method [name] of a slice writes to it or lends it to be written to. */
internal fun writesSlice(name: String): Boolean = name in WRITING_METHODS || name.startsWith("sort") || "mut" in name.split('_')

/** [file] with a `&mut [T]` for each `Box<[T]>` that the type holding it lends to be written to. */
internal fun withWritableBoxes(file: File): File {
    val targets = hashMapOf<String, SynType>()
    val boxes = hashMapOf<String, Set<String>>()
    object : Visit() {
        override fun visitItemStruct(i: Item.Struct) {
            val fields =
                (i.fields as? Fields.Named)
                    ?.fields
                    ?.named
                    ?.toList()
                    .orEmpty()
                    .filter { boxedElement(it.ty) != null }
            if (fields.isNotEmpty()) boxes[i.ident.cleanIdent()] = fields.mapTo(hashSetOf()) { it.ident!!.cleanIdent() }
        }

        override fun visitItemImpl(i: Item.Impl) {
            val target =
                i.items
                    .filterIsInstance<ImplItem.AssocType>()
                    .firstOrNull { it.ident.cleanIdent() == "Target" }
                    ?.ty
            if (i.traitName() == "Deref" && target is SynType.Slice) i.typeName()?.let { targets[it] = target }
        }
    }.visitFile(file)
    val lent = boxes.mapValues { (type, fields) -> fields.filterTo(hashSetOf()) { isLent(file, type, it) } }.filterValues { it.isNotEmpty() }
    if (lent.isEmpty() && targets.isEmpty()) return file
    return WritableBoxes(lent, targets).foldFile(file)
}

private fun Item.Impl.traitName(): String? = traitPath?.path?.lastCleanIdent()

private fun Item.Impl.typeName(): String? = (unwrapSynType(selfType) as? SynType.Path)?.path?.lastCleanIdent()

/** The `T` of a `Box<[T]>`. */
private fun boxedElement(type: SynType): SynType? {
    val path = (unwrapSynType(type) as? SynType.Path)?.path?.takeIf { it.lastCleanIdent() == "Box" } ?: return null
    return (
        path.segments
            .last()
            ?.arguments
            ?.firstAngleTypeArg() as? SynType.Slice
    )?.elem
}

/** Whether a method of [type] lends its [field] to be written to, and whatever makes a [type] makes the box there. */
private fun isLent(file: File, type: String, field: String): Boolean {
    var isWritten = false
    var isMadeThere = true
    object : Visit() {
        private var self: String? = null

        override fun visitItemImpl(i: Item.Impl) {
            val outer = self
            self = i.typeName()
            super.visitItemImpl(i)
            self = outer
        }

        private fun isField(e: Expr): Boolean =
            when (val place = unwrapExprParens(e)) {
                is Expr.Index -> isField(place.expr)
                is Expr.Field -> self == type && (place.member as? Member.Named)?.ident?.cleanIdent() == field && (place.base as? Expr.Path)?.path?.isIdent("self") == true
                else -> false
            }

        override fun visitExpr(e: Expr) {
            when (e) {
                is Expr.Reference -> if (e.mutability != null && isField(e.expr)) isWritten = true
                is Expr.MethodCall -> if (writesSlice(e.method.cleanIdent()) && isField(e.receiver)) isWritten = true
                is Expr.Assign -> if (e.left is Expr.Index && isField(e.left)) isWritten = true
                is Expr.Struct ->
                    if (names(e.path, type, self)) {
                        e.fields
                            .toList()
                            .filter { it.isOf(field) }
                            .forEach { if (!isMade(it.expr)) isMadeThere = false }
                    }
                else -> {}
            }
            super.visitExpr(e)
        }

        private fun isMade(e: Expr): Boolean =
            (unwrapExprParens(e) as? Expr.MethodCall)?.let {
                it.method.cleanIdent() == "into_boxed_slice" || (it.method.cleanIdent() == "clone" && isField(it.receiver))
            } == true
    }.visitFile(file)
    return isWritten && isMadeThere
}

private fun FieldValue.isOf(field: String): Boolean = (member as? Member.Named)?.ident?.cleanIdent() == field

/** Whether [path] names the struct [type] in an `impl` of [self]. */
private fun names(path: Path, type: String, self: String?): Boolean = path.lastCleanIdent().let { it == type || (it == "Self" && self == type) }

private class WritableBoxes(
    /** The fields of each type that are lent to be written to. */
    private val lent: Map<String, Set<String>>,
    /** What each type that is a slice to its users is of, `[T]`. */
    private val targets: Map<String, SynType>,
) : Fold() {
    private var self: String? = null

    override fun foldItemImpl(item: Item.Impl): Item.Impl {
        val outer = self
        self = item.typeName()
        val folded = super.foldItemImpl(item)
        self = outer
        val target = targets[item.typeName()]?.takeIf { item.traitName() == "DerefMut" } ?: return folded
        return folded.copy(items = folded.items.map { if (it is ImplItem.Fn) it.copy(sig = it.sig.copy(output = OfTarget(target).foldReturnType(it.sig.output))) else it })
    }

    override fun foldItemStruct(item: Item.Struct): Item.Struct {
        val fields = lent[item.ident.cleanIdent()] ?: return super.foldItemStruct(item)
        val own = item.fields as Fields.Named
        val written = own.fields.named.copy({ lent(it, fields) }, { it })
        return super.foldItemStruct(item.copy(fields = own.copy(fields = own.fields.copy(named = written))))
    }

    private fun lent(field: Field, fields: Set<String>): Field {
        if (field.ident?.cleanIdent() !in fields) return field
        return field.copy(ty = parseRustTypeOrNull("&'static mut [${boxedElement(field.ty)!!.toTokenStream()}]") ?: return field)
    }

    override fun foldExpr(e: Expr): Expr {
        val folded = super.foldExpr(e)
        if (folded !is Expr.Struct) return folded
        val fields = lent.entries.firstOrNull { (type, _) -> names(folded.path, type, self) }?.value ?: return folded
        return folded.copy(fields = folded.fields.copy({ value -> if (fields.any(value::isOf)) value.copy(expr = leaked(value.expr)) else value }, { it }))
    }

    /** [e], a box of its own, as the slice in it: a `&mut [T]` has no `clone()`, and `to_vec()` copies what it lends. */
    private fun leaked(e: Expr): Expr {
        val call = unwrapExprParens(e) as Expr.MethodCall
        val box = if (call.method.cleanIdent() == "clone") "${call.receiver.toTokenStream()}.to_vec().into_boxed_slice()" else call.toTokenStream().toString()
        return parseRustExpr("Box::leak($box)")
    }
}

/** Writes [target] for `Self::Target`. */
private class OfTarget(
    private val target: SynType,
) : Fold() {
    override fun foldType(t: SynType): SynType =
        if ((t as? SynType.Path)?.path?.cleanIdentStrings() == listOf("Self", "Target")) target else super.foldType(t)
}
