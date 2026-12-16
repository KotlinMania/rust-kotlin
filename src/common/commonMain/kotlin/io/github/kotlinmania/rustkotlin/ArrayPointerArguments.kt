package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr

private const val ARRAY_POINTER_CALL: String = ".asMutPtr()"

/**
 * `array.as_mut_ptr()` as an argument. A pointer made from a Kotlin array or list addresses a copy of it in native
 * memory, so what the callee writes through the pointer is read back into the array after the call.
 */
internal fun KotlinJ2KEmitter.tryExtractArrayPointerArg(
    argExpr: Expr,
    argIndex: Int,
    indent: String,
    selfTypeName: String?,
): Triple<String, String, String>? {
    if (headerContext.rawAbiMode) return null
    val source = unwrapParenOrGroupExpr(argExpr)
    extractSingleSegmentLocalKotlinName(source)?.let { local ->
        val pointee = currentArrayPointerLocals[local] ?: return null
        val pointer = "subSlice$argIndex"
        return Triple("val $pointer = $local", pointer, readBack(pointee, pointer, argIndex))
    }
    val array = arrayBehindPointer(source, indent, selfTypeName) ?: return null
    val pointer = "subSlice$argIndex"
    if (array.text.isPlainPlace()) {
        return Triple("val $pointer = ${array.text}$ARRAY_POINTER_CALL", pointer, readBack(array, pointer, argIndex))
    }
    val place = "subPlace$argIndex"
    return Triple(
        "val $place = ${array.text}; val $pointer = $place$ARRAY_POINTER_CALL",
        pointer,
        readBack(ArrayPointee(place, array.layout), pointer, argIndex),
    )
}

/** The Kotlin array or list a native pointer was made from, and the layout of its elements. */
internal class ArrayPointee(
    val text: String,
    val layout: String,
)

/** Keeps what `let p = array.as_mut_ptr()` points to, for the calls [local] is handed to. */
internal fun KotlinJ2KEmitter.recordArrayPointerLocal(local: String, pointee: ArrayPointee?) {
    currentArrayPointerLocals = if (pointee == null) currentArrayPointerLocals - local else currentArrayPointerLocals + (local to pointee)
}

internal fun KotlinJ2KEmitter.arrayBehindPointer(expr: Expr, indent: String, selfTypeName: String?): ArrayPointee? {
    val pointer = unwrapParenOrGroupExpr(expr) as? Expr.MethodCall ?: return null
    if (pointer.method.cleanIdent() != "as_mut_ptr" || !pointer.args.isEmpty()) return null
    val rendered = renderExpr(pointer, indent, selfTypeName)
    if (!rendered.endsWith(ARRAY_POINTER_CALL)) return null
    val arrayType = inferExprRenderedType(pointer.receiver, selfTypeName)?.trim() ?: return null
    val element =
        PrimitiveArrayTypeCatalog.elemType(arrayType, "Float").takeIf { arrayType in PRIMITIVE_ARRAY_TYPES }
            ?: arrayType.asKotlinRenderedType()?.singleArgOf("MutableList")
            ?: return null
    val layout = primitiveTypeLayoutExpression(element) ?: return null
    return ArrayPointee(rendered.removeSuffix(ARRAY_POINTER_CALL), layout)
}

private fun readBack(array: ArrayPointee, pointer: String, argIndex: Int): String {
    val index = "subIdx$argIndex"
    return "for ($index in ${array.text}.indices) " +
        "${array.text}[$index] = ${array.layout}.readNative($pointer.rawAddress + $index * ${array.layout}.strideBytes)"
}

private fun String.isPlainPlace(): Boolean = all { it.isLetterOrDigit() || it == '_' || it == '.' }
