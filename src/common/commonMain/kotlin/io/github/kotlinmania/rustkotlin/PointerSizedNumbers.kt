package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Span
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.RangeLimits

/** Whether a number of this kind is a class of the library, with its own functions, and not one of Kotlin's own types. */
internal val NumericKind.isLibraryType: Boolean
    get() =
        when (this) {
            NumericKind.I128, NumericKind.U128, NumericKind.ISIZE, NumericKind.USIZE, NumericKind.F16, NumericKind.F128 -> true
            else -> false
        }

/** Whether [expr] is a Rust `usize` or `isize`. */
internal fun KotlinJ2KEmitter.isPointerSized(expr: Expr, selfTypeName: String?): Boolean {
    if (headerContext.rawAbiMode) return false
    val kind = inferExprNumericKind(expr, selfTypeName)
    if (kind != null) return kind == NumericKind.USIZE || kind == NumericKind.ISIZE
    return expressionTypes?.isUsizeConstant(expr, activeConstParamNames) == true
}

/**
 * [expr], a `usize`, as the `Int` by which Kotlin's own functions count and index.
 *
 * Rust counts by `usize` wherever Kotlin counts by `Int`. Past `Int.MAX_VALUE` there is no element for the index to name,
 * and the library's `toIndex` says so as Kotlin does of any other index.
 */
internal fun KotlinJ2KEmitter.renderKotlinIndex(expr: Expr, indent: String, selfTypeName: String?): String = asKotlinIndex(expr, renderUsize(expr, indent, selfTypeName))

/** [expr], which Rust has as a `usize` for the place it stands in. */
internal fun KotlinJ2KEmitter.renderUsize(expr: Expr, indent: String, selfTypeName: String?): String =
    withExpectedNumericKind(NumericKind.USIZE) { renderExpr(expr, indent, selfTypeName) }

/** A bound of a slice, for the functions by which Kotlin takes a part of a list, an array or a text. */
internal fun KotlinJ2KEmitter.renderKotlinBound(expr: Expr, indent: String, selfTypeName: String?): String =
    if (headerContext.rawAbiMode) renderExpr(expr, indent, selfTypeName) else renderKotlinIndex(expr, indent, selfTypeName)

/**
 * [expr], how many elements an adapter of Rust's takes or leaves out, for the function of Kotlin's that does the same.
 *
 * Rust takes any number here, `take(usize::MAX)` among them, and ends with the elements. No collection of Kotlin's has more
 * than `Int.MAX_VALUE`, so a greater number is written as that one, and is not refused as an index would be.
 */
internal fun KotlinJ2KEmitter.renderKotlinCount(expr: Expr, indent: String, selfTypeName: String?): String {
    val index = renderKotlinBound(expr, indent, selfTypeName)
    return if (index.endsWith(TO_INDEX)) index.removeSuffix(TO_INDEX) + TO_COUNT else index
}

/**
 * [index] as it stands in `base[index]`, where [baseType] is the Kotlin type of the base.
 *
 * A Kotlin collection takes a `usize` by the library's own `get` and `set`, which are imported for it. A literal is written
 * as the `Int` that Kotlin indexes by, and so is a length that Kotlin counted. Every other type takes what it does in Rust.
 */
internal fun KotlinJ2KEmitter.renderIndexOf(index: Expr, baseType: String?, indent: String, selfTypeName: String?): String {
    val head = expandValueAlias(baseType)?.headKotlinTypePath()?.simpleKotlinTypeName()
    val isLiteral = (unwrapParenOrGroupExpr(index) as? Expr.Lit)?.lit is Lit.Int
    if (headerContext.rawAbiMode || head in KEYED || (!isLiteral && !isPointerSized(index, selfTypeName))) return renderExpr(index, indent, selfTypeName)
    val isOfKotlin = head == null || head in INDEXED_BY_INT || head in PRIMITIVE_ARRAY_TYPES
    if (!isOfKotlin) {
        val kind = inferredRenderedType(index, selfTypeName)?.let(::resolveNumericKind)
        return if (kind == null || kind == NumericKind.I32) renderUsize(index, indent, selfTypeName) else renderExpr(index, indent, selfTypeName)
    }
    val rendered = renderUsize(index, indent, selfTypeName)
    return countedByKotlin(rendered) ?: rendered.also { importSliceFunction("get") }
}

/**
 * [argument], which is a Rust `usize` or `isize`, for a function of the library that takes [type] as in Rust. [rendered] is its
 * text where a raw pointer is an address, and its offsets are `Int`s.
 */
internal fun KotlinJ2KEmitter.renderUsizeArgument(
    argument: Expr,
    rendered: String,
    type: String,
    indent: String,
    selfTypeName: String?,
): String {
    if (headerContext.rawAbiMode) return coerceNumericArgIfNeeded(argument, rendered, NumericKind.I32, selfTypeName)
    return renderTypedNumericInitializer(argument, resolveNumericKind(type), indent, selfTypeName)
}

/**
 * The value of a const parameter, as `4` of `Fixed::<4>::new()`, in the type of its parameter. A literal whose parameter is not
 * known here is for one of core's, and those are `usize`.
 */
internal fun KotlinJ2KEmitter.renderConstArgument(value: Expr, indent: String, selfTypeName: String?): String {
    if (headerContext.rawAbiMode) return renderExpr(value, indent, selfTypeName)
    val isLiteral = (unwrapParenOrGroupExpr(value) as? Expr.Lit)?.lit is Lit.Int
    val kind = inferredRenderedType(value, selfTypeName)?.let(::resolveNumericKind) ?: NumericKind.USIZE.takeIf { isLiteral }
    return if (kind == null) renderExpr(value, indent, selfTypeName) else renderTypedNumericInitializer(value, kind, indent, selfTypeName)
}

/** The index of a `Vec`, whose own functions take a `usize`. */
internal fun KotlinJ2KEmitter.renderVecIndex(index: Expr, indent: String, selfTypeName: String?): String {
    if (!headerContext.rawAbiMode) return renderIndexOf(index, "Vec", indent, selfTypeName)
    val rendered = renderExpr(index, indent, selfTypeName)
    val kind = inferExprNumericKind(index, selfTypeName)
    return if (kind == null || kind == NumericKind.I32) rendered else normalizeArrayLengthToIntExpr(rendered, index, selfTypeName)
}

/** Imports what the library adds to Kotlin's collections under [name], which a member of the collection has as well. */
internal fun KotlinJ2KEmitter.importSliceFunction(name: String) {
    val slice = "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.slice"
    if (headerContext.packageName == slice) return
    extraTypePathImports += "import $slice.$name"
    operatorImports += "import $slice.$name"
}

/**
 * `list.get(range)`: the part of [list] from [start] to [end], or null where the range is not within it. Bounds that are not
 * literals are compared as the `usize` they are, for one too great for Kotlin's index is outside every list.
 */
internal fun KotlinJ2KEmitter.renderCheckedPart(
    list: String,
    range: Expr.Range,
    indent: String,
    selfTypeName: String?,
): String {
    val start = range.start?.let { renderUsize(it, indent, selfTypeName) } ?: "0"
    val end = range.end?.let { renderUsize(it, indent, selfTypeName) } ?: "rRecv.size"
    val isClosed = range.end != null && range.limits is RangeLimits.Closed
    val ints = listOf(start, end).map { countedByKotlin(it) ?: it.takeIf { text -> text == "rRecv.size" } }
    val (bounds, condition, part) =
        if (headerContext.rawAbiMode || ints.all { it != null }) {
            val last = if (isClosed) " + 1" else ""
            Triple(
                "val rStart = ${ints[0] ?: start}; val rEnd = ${ints[1] ?: end}$last",
                "rStart in 0..rEnd && rEnd <= rRecv.size",
                "rRecv.subList(rStart, rEnd)",
            )
        } else {
            Triple(
                "val rStart = ${if (start == "0") "0u.toUsize()" else start}; val rEnd = ${if (end == "rRecv.size") "rRecv.size.toUsize()" else end}",
                if (isClosed) "rEnd < rRecv.size.toUsize() && rStart <= rEnd + 1u" else "rStart <= rEnd && rEnd <= rRecv.size.toUsize()",
                if (isClosed) "rRecv.subList(rStart.toIndex(), rEnd.toIndex() + 1)" else "rRecv.subList(rStart.toIndex(), rEnd.toIndex())",
            )
        }
    return "run { val rRecv = $list; $bounds; if ($condition) $part else null }"
}

/**
 * [rendered], on the right of an operator whose left side is of [kind]. The library's `usize` takes a `UInt` there and its
 * `isize` an `Int`, so `i + 1` is `i + 1u`, as a literal has no type of its own in Rust either.
 */
internal fun KotlinJ2KEmitter.asRightOperand(expr: Expr, rendered: String, kind: NumericKind?): String {
    if ((kind != NumericKind.USIZE && kind != NumericKind.ISIZE) || (unwrapParenOrGroupExpr(expr) as? Expr.Lit)?.lit !is Lit.Int) return rendered
    return SHORT_LITERAL.matchEntire(rendered)?.groupValues?.get(1) ?: rendered
}

/**
 * [function] for a Kotlin constructor that counts by `Int`: what it is given is the `usize` of the Rust.
 * `{ i -> f(i) }` is `{ at -> val i = at.toUsize(); f(i) }`, and one that does not look at its index stays as it is.
 */
internal fun KotlinJ2KEmitter.countedFromInt(function: String): String {
    val at = scopeBuilder.bindLocal("_at", "at", Span.callSite()).kotlinName
    val closure =
        CLOSURE_OF_ONE.matchEntire(function)
            ?: return if (function.startsWith("{")) function else "{ $at -> ${function.removePrefix("::")}($at.toUsize()) }"
    val (name, body) = closure.destructured
    return if (Regex("\\b${Regex.escape(name)}\\b") in body) "{ $at ->\nval $name = $at.toUsize()\n$body }" else function
}

/** Whether [type] is one of the library's ranges of `usize` or `isize`, which are no `Iterable` of Kotlin's. */
internal fun isPointerSizedRange(type: String?): Boolean = rangeElement(type) != null

/** `Usize` of a `UsizeRange`, and null of every type that is no range of the library's. */
internal fun rangeElement(type: String?): String? =
    when (
        type
            ?.removeSuffix("?")
            ?.trim()
            ?.headKotlinTypePath()
            ?.simpleKotlinTypeName()
    ) {
        "UsizeRange", "UsizeProgression" -> "Usize"
        "IsizeRange", "IsizeProgression" -> "Isize"
        else -> null
    }

/** `(a until b).reversed()` for the `(a..b).rev()` that a loop goes through, which needs no list of what is in it. */
internal fun KotlinJ2KEmitter.renderReversedRange(expr: Expr, indent: String, selfTypeName: String?): String? {
    val call = unwrapParenOrGroupExpr(expr) as? Expr.MethodCall ?: return null
    if (call.method.cleanIdent() != "rev" || !isPointerSizedRange(inferExprRenderedType(call.receiver, selfTypeName))) return null
    return "${atomicRecvExpr(call.receiver, renderExpr(call.receiver, indent, selfTypeName))}.reversed()"
}

/** [rendered], the range [expr] of [type], as the collection by which Kotlin's functions on iterables take it. */
internal fun KotlinJ2KEmitter.asIterableRange(expr: Expr, type: String?, rendered: String): String =
    if (isPointerSizedRange(type) && !rendered.endsWith(AS_ITERABLE)) "${atomicRecvExpr(expr, rendered)}$AS_ITERABLE" else rendered

/** [rendered], the receiver of [method], which goes through it as through a collection unless the range has it itself. */
internal fun KotlinJ2KEmitter.iteratedRange(expr: Expr, type: String?, method: String, rendered: String): String =
    if (method in METHODS_OF_A_RANGE) rendered else asIterableRange(expr, type, rendered)

/** [rendered], the Kotlin text of the `usize` [expr], as an `Int`. */
internal fun KotlinJ2KEmitter.asKotlinIndex(expr: Expr, rendered: String): String {
    val text = rendered.trim()
    if (text.endsWith(TO_INDEX) && !hasTopLevelOperatorOutsidePostfix(text)) return text
    countedByKotlin(text)?.let { return it }
    return if (isAtomicPostfixReceiver(expr, text)) "$text$TO_INDEX" else "($text)$TO_INDEX"
}

/** The `Int` that [text] makes a `usize` of: `4` in `4u.toUsize()`, `list.size` in `list.size.toUsize()`. */
internal fun KotlinJ2KEmitter.countedByKotlin(text: String): String? {
    if (isDecimalOrHexLiteralDigits(text)) return text
    if (hasTopLevelOperatorOutsidePostfix(text)) return null
    val counted = KOTLIN_COUNT.matchEntire(text)?.groupValues?.get(1) ?: return null
    val digits = counted.removeSuffix("u")
    return if (isDecimalOrHexLiteralDigits(digits)) digits else counted.takeIf { it.endsWith(".size") || it.endsWith(".length") }
}

/**
 * [expr] as an element of a list that holds a tuple of many types. Kotlin sees no `i8` or `i16` expected there, and a literal of
 * one would be an `Int`, which equals no `Byte`.
 */
internal fun KotlinJ2KEmitter.renderUntypedElement(expr: Expr, indent: String, selfTypeName: String?): String {
    val rendered = renderExpr(expr, indent, selfTypeName)
    val type = if (isNumericLiteralOperand(expr)) inferredRenderedType(expr, selfTypeName) else null
    if ((type != "Byte" && type != "Short") || rendered.endsWith(".to$type()")) return rendered
    return if (rendered.startsWith("-")) "($rendered).to$type()" else "$rendered.to$type()"
}

private val CLOSURE_OF_ONE = Regex("(?s)\\{\\s*(\\w+)\\s*->(.*)\\}")

private const val TO_INDEX = ".toIndex()"

private const val TO_COUNT = ".toCount()"

private const val AS_ITERABLE = ".asIterable()"

private val METHODS_OF_A_RANGE = setOf("contains", "is_empty", "len", "step_by", "start", "end", "clone")

private val KEYED = setOf("Map", "MutableMap", "HashMap", "LinkedHashMap", "BTreeMap")

/** What Kotlin indexes by an `Int`, apart from its arrays of numbers. */
private val INDEXED_BY_INT =
    setOf("List", "MutableList", "ArrayList", "Array", "ArrayDeque", "String", "CharSequence", "LinearSliceView", "LinearMutSliceView", "ByteSlice", "MutByteSlice")

private val SHORT_LITERAL = Regex("(\\w*[^\\WL])\\.to[UI]size\\(\\)")

private val KOTLIN_COUNT = Regex("(?s)(.*)\\.to[UI]size\\(\\)")
