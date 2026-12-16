package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.span

/** A value about to be read out of [source] into a place of its own. See [copyReadValue]. */
internal class CopiedRead(
    val source: Expr,
    val isWritten: Boolean,
)

/**
 * [rendered], the value read from the place [source], as a value of its own.
 *
 * Reading a place of a `Copy` type copies it in Rust. A Kotlin array or object is a reference, so the copy has to be
 * made wherever the new value or the old one can still be written. A path is copied only where [isWritten] says that
 * the new value is, since the place it names is most often not used again.
 */
internal fun KotlinJ2KEmitter.copyReadValue(
    source: Expr,
    rendered: String,
    isWritten: Boolean,
    selfTypeName: String?,
): String {
    val place = unwrapParenOrGroupExpr(source)
    val isPlace =
        when (place) {
            is Expr.Path -> isWritten && place.qself == null
            is Expr.Field -> true
            is Expr.Index -> unwrapParenOrGroupExpr(place.index) !is Expr.Range
            is Expr.Unary -> place.op is UnOp.Deref
            else -> false
        }
    if (!isPlace || rendered.endsWith(".copyOf()") || rendered.endsWith(".clone()")) return rendered
    if (place !is Expr.Unary && !readsValue(place, selfTypeName)) return rendered
    val type = inferExprRenderedType(place, selfTypeName)?.trim() ?: return rendered
    val atom = if (isAtomicPostfixReceiver(place, rendered)) rendered else "($rendered)"
    return when {
        type in PRIMITIVE_ARRAY_TYPES -> "$atom.copyOf()"
        isWritten && place is Expr.Unary && type.startsWith("List<") && isArrayPlace(place) -> "$atom.toMutableList()"
        isClonedCopyType(type) -> "$atom.clone()"
        else -> rendered
    }
}

/** Whether [place] holds a value, and not a reference to one: `let r = self.out` copies the reference. */
private fun KotlinJ2KEmitter.readsValue(place: Expr, selfTypeName: String?): Boolean {
    val declared =
        when (place) {
            is Expr.Field -> declaredFieldType(place, selfTypeName)
            is Expr.Index -> declaredElementType(place, selfTypeName)
            else -> null
        } ?: sourceInitializerType(place)
    return declared != null && unwrapSynType(declared) !is SynType.Reference && unwrapSynType(declared) !is SynType.Ptr
}

private fun KotlinJ2KEmitter.declaredFieldType(place: Expr.Field, selfTypeName: String?): SynType? {
    val field = (place.member as? Member.Named)?.let { rustFieldIdentToKotlin(it.ident.toString()) } ?: return null
    val owner = inferExprRenderedType(place.base, selfTypeName)?.let(::expandAliasedType) ?: return null
    inspector.structFieldSynTypesByType[owner.simpleKotlinTypeName()]?.get(field)?.let { return it }
    return scopedAbiKeysForRenderedType(owner).firstNotNullOfOrNull {
        CrateFnAstRegistry.lookupStructFieldSynType(headerContext.crateFnAstRegistryKey, it, field)
    }
}

private fun KotlinJ2KEmitter.declaredElementType(place: Expr.Index, selfTypeName: String?): SynType? {
    val array = unwrapParenOrGroupExpr(place.expr)
    val declared = (array as? Expr.Field)?.let { declaredFieldType(it, selfTypeName) } ?: sourceInitializerType(array) ?: return null
    val pointee = (unwrapSynType(declared) as? SynType.Reference)?.elem ?: declared
    return declaredArray(pointee)?.elem ?: (unwrapSynType(pointee) as? SynType.Slice)?.elem
}

private fun KotlinJ2KEmitter.isArrayPlace(place: Expr.Unary): Boolean {
    val type = sourceInitializerType(place) ?: sourceInitializerType(place.expr) ?: return false
    return declaredArray(type) != null
}

/** Whether [renderedType] is a struct of this crate that is `Copy` and has a Kotlin `clone()` that copies it. */
private fun KotlinJ2KEmitter.isClonedCopyType(renderedType: String): Boolean {
    val owner = expandAliasedType(renderedType)
    val struct =
        inspector.structFieldSynTypesByType[owner.simpleKotlinTypeName()]?.let { file.findStructByKotlinName(owner.simpleKotlinTypeName()) }
            ?: scopedAbiKeysForRenderedType(owner).firstNotNullOfOrNull {
                CrateFnAstRegistry.lookupStruct(headerContext.crateFnAstRegistryKey, it)
            }
            ?: return false
    return hasDeriveTrait(struct.attrs, "Copy") && holdsWritableValue(struct, depth = 0)
}

private const val MAX_FIELD_DEPTH = 6

private fun KotlinJ2KEmitter.holdsWritableValue(struct: Item.Struct, depth: Int): Boolean =
    struct.fields.iter().asSequence().any { field ->
        val type = field.ty
        declaredValueArray(type) != null ||
            (
                depth < MAX_FIELD_DEPTH &&
                    (unwrapSynType(type) as? SynType.Path)
                        ?.let { CrateFnAstRegistry.lookupStruct(headerContext.crateFnAstRegistryKey, rustTypeIdentToKotlin(it.path.lastIdentText().orEmpty())) }
                        ?.let { holdsWritableValue(it, depth + 1) } == true
            )
    }

/** The copy of a field a derived `clone()` makes: an array of its own, not the one the original holds. */
internal fun cloneFieldText(name: String, renderedType: String): String =
    if (renderedType.trim() in PRIMITIVE_ARRAY_TYPES) "$name.copyOf()" else name

/** `[value; N]` copies `value` into each element: one Kotlin object in all of them would be written as one. */
internal fun KotlinJ2KEmitter.copyRepeatedValue(value: Expr, name: String): String {
    val type = inferExprRenderedType(value, null)?.trim() ?: return name
    return when {
        type in PRIMITIVE_ARRAY_TYPES -> "$name.copyOf()"
        isClonedCopyType(type) -> "$name.clone()"
        else -> name
    }
}

/** `mut h: [T; N]`: the function writes an array of its own, not the caller's. */
internal fun KotlinJ2KEmitter.isWrittenArrayParameter(arg: FnArg.Typed): Boolean =
    (unwrapTransparentPat(arg.patType.pat) as? Pat.Ident)?.mutability != null && declaredValueArray(arg.patType.ty) != null

internal fun arrayParameterCopy(renderedType: String?, name: String): String =
    if (renderedType?.trim() in PRIMITIVE_ARRAY_TYPES) "$name.copyOf()" else "$name.toMutableList()"

internal fun KotlinJ2KEmitter.writtenArrayParameterShadow(arg: FnArg.Typed, rawName: String, indent: String): String {
    val parameter = scopeBuilder.resolveLocalKotlinName(rawName) ?: rustValueIdentToKotlin(rawName)
    val type = currentTypedLocals[parameter]?.trim()
    val local =
        if (headerContext.isBatchCrateOutput) {
            bindScopedValueIdent(rawName, arg.patType.pat.span(), mutable = false, baseKotlinName = parameter)
        } else {
            parameter
        }
    if (type != null) {
        val isList = type.startsWith("List<") || type.startsWith("MutableList<")
        currentTypedLocals = currentTypedLocals + (local to if (isList) "MutableList<${type.substringAfter('<')}" else type)
        if (isList) currentMutableListLocals = currentMutableListLocals + local
    }
    return "${indent}val $local = ${arrayParameterCopy(type, parameter)}"
}
