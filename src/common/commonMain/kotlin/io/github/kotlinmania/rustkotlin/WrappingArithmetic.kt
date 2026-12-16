package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.UnOp

/*
 * `Wrapping<T>` is a copied value in Rust, and its operators wrap. Kotlin's operators on the integer types wrap as
 * well, so an operation on two `Wrapping` values is written on the integers they hold and the result is wrapped
 * again. An assignment such as `h[0] += a` stores a new value in the place: a value copied from the place earlier
 * keeps what it had, as in Rust.
 */

private val WRAPPING_INFIX_OPERATORS = mapOf("&" to "and", "|" to "or", "^" to "xor", "<<" to "shl", ">>" to "shr")

/** The operations whose result depends on whether the integer has a sign. */
private val SIGNED_OPERATIONS = setOf("/", "%", ">>")

/** The sign of a Rust operator on integers without its `=`, or null for one that does not compute a value. */
private fun arithmeticSign(op: BinOp): String? =
    when (op) {
        is BinOp.Add, is BinOp.AddAssign -> "+"
        is BinOp.Sub, is BinOp.SubAssign -> "-"
        is BinOp.Mul, is BinOp.MulAssign -> "*"
        is BinOp.Div, is BinOp.DivAssign -> "/"
        is BinOp.Rem, is BinOp.RemAssign -> "%"
        is BinOp.BitAnd, is BinOp.BitAndAssign -> "&"
        is BinOp.BitOr, is BinOp.BitOrAssign -> "|"
        is BinOp.BitXor, is BinOp.BitXorAssign -> "^"
        is BinOp.Shl, is BinOp.ShlAssign -> "<<"
        is BinOp.Shr, is BinOp.ShrAssign -> ">>"
        else -> null
    }

private fun comparisonSign(op: BinOp): String? =
    when (op) {
        is BinOp.Eq -> "=="
        is BinOp.Ne -> "!="
        is BinOp.Lt -> "<"
        is BinOp.Le -> "<="
        is BinOp.Gt -> ">"
        is BinOp.Ge -> ">="
        else -> null
    }

/** The bits of an integer type Kotlin computes in a wider one, or null where Kotlin computes in the type itself. */
private fun narrowBits(kind: NumericKind): Int? =
    when (kind) {
        NumericKind.I8, NumericKind.U8 -> 8
        NumericKind.I16, NumericKind.U16 -> 16
        else -> null
    }

/** The library's own `Wrapping` is written with the operators themselves. */
private fun KotlinJ2KEmitter.writesWrappingOnIntegers(): Boolean {
    val wrappingPackage = "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.num.wrapping"
    return !headerContext.rawAbiMode && headerContext.packageName != wrappingPackage && "Wrapping" !in inspector.declaredTypeNames
}

/** The integer type inside the `Wrapping` that [type] names, through the aliases this file declares. */
private fun KotlinJ2KEmitter.wrappedKindOfType(type: String?, depth: Int = 0): NumericKind? {
    val parsed = type?.removeSuffix("?")?.trim()?.asKotlinRenderedType() ?: return null
    if (parsed.simpleName == "Wrapping") {
        return parsed.typeArgs
            .singleOrNull()
            ?.trim()
            ?.let(::resolveNumericKind)
            ?.takeIf { it.isIntegerNumericKind() }
    }
    val alias = inspector.typeAliasTargets[parsed.simpleName]?.let(::unwrapSynType) as? SynType.Path ?: return null
    return if (depth < 4) wrappedKindOfType(renderType(alias, null), depth + 1) else null
}

/** The integer type inside the `Wrapping` value that [expr] is, or null where it is not known to be one. */
internal fun KotlinJ2KEmitter.wrappedKind(expr: Expr, selfTypeName: String?): NumericKind? {
    val value = unwrapParenOrGroupExpr(expr)
    val operand =
        when {
            value is Expr.Binary && arithmeticSign(value.op) != null && !isAssignment(value.op) -> value.left
            value is Expr.Unary && value.op !is UnOp.Deref -> value.expr
            else -> null
        }
    if (operand != null) return wrappedKind(operand, selfTypeName)
    return wrappedKindOfType(inferExprRenderedType(value, selfTypeName))
}

/** The type of an operation on `Wrapping` integers, which is the type of its operands, or null for any other value. */
internal fun KotlinJ2KEmitter.wrappedArithmeticType(expr: Expr, selfTypeName: String?): String? {
    val isOperation =
        (expr is Expr.Binary && arithmeticSign(expr.op) != null && !isAssignment(expr.op)) ||
            (expr is Expr.Unary && expr.op !is UnOp.Deref)
    if (!isOperation || !writesWrappingOnIntegers()) return null
    return wrappedKind(expr, selfTypeName)?.let { "Wrapping<${numericKindToPureTypeName(it)}>" }
}

private fun isAssignment(op: BinOp): Boolean =
    when (op) {
        is BinOp.AddAssign, is BinOp.SubAssign, is BinOp.MulAssign, is BinOp.DivAssign, is BinOp.RemAssign,
        is BinOp.BitAndAssign, is BinOp.BitOrAssign, is BinOp.BitXorAssign, is BinOp.ShlAssign, is BinOp.ShrAssign,
        -> true
        else -> false
    }

/**
 * Whether [expr] is a `Wrapping<usize>`. Kotlin holds it in an `Int`, which is negative for what `usize` wraps around to
 * below zero, so what depends on the sign is computed without one.
 */
private fun KotlinJ2KEmitter.wrapsUsize(expr: Expr): Boolean {
    val type = expressionTypes?.typeOf(unwrapParenOrGroupExpr(expr))?.let(::unwrapSynType) as? SynType.Path ?: return false
    val last = type.path.segments.last() ?: return false
    val held = last.arguments.firstAngleTypeArg()?.let(::unwrapSynType) as? SynType.Path
    return last.cleanIdent() == "Wrapping" && held?.path?.isIdent("usize") == true
}

/** An operation of which one side is a `Wrapping` integer, or null for any other operation. */
internal fun KotlinJ2KEmitter.tryRenderWrappingBinary(expr: Expr.Binary, indent: String, selfTypeName: String?): String? {
    val sign = arithmeticSign(expr.op)
    val comparison = comparisonSign(expr.op)
    if ((sign == null && comparison == null) || !writesWrappingOnIntegers()) return null
    val kind = wrappedKind(expr.left, selfTypeName) ?: return null
    if (comparison != null) {
        val unsigned = if (comparison != "==" && comparison != "!=" && wrapsUsize(expr.left)) ".toUInt()" else ""
        val left = wrappedInteger(expr.left, kind, indent, selfTypeName)
        return "$left$unsigned $comparison ${wrappedInteger(expr.right, kind, indent, selfTypeName)}$unsigned"
    }
    val result = "Wrapping(${wrappedOperation(expr, requireNotNull(sign), kind, indent, selfTypeName)})"
    registerCoreMemberImport("num.wrapping", "Wrapping")
    if (!isAssignment(expr.op)) return result
    if (!isPlaceReadTwice(expr.left)) return null
    return "${renderExpr(expr.left, indent, selfTypeName)} = $result"
}

/** `!x` and `-x` of a `Wrapping` integer, or null for any other value. */
internal fun KotlinJ2KEmitter.tryRenderWrappingUnary(expr: Expr.Unary, indent: String, selfTypeName: String?): String? {
    if (expr.op is UnOp.Deref || !writesWrappingOnIntegers()) return null
    val kind = wrappedKind(expr.expr, selfTypeName) ?: return null
    registerCoreMemberImport("num.wrapping", "Wrapping")
    return "Wrapping(${wrappedUnary(expr, kind, indent, selfTypeName)})"
}

/** The integer a `Wrapping` value holds. A value made by an operation is never wrapped only to be read again. */
private fun KotlinJ2KEmitter.wrappedInteger(expr: Expr, kind: NumericKind, indent: String, selfTypeName: String?): String {
    val value = unwrapParenOrGroupExpr(expr)
    val sign = (value as? Expr.Binary)?.takeUnless { isAssignment(it.op) }?.let { arithmeticSign(it.op) }
    val constructed =
        (value as? Expr.Call)
            ?.takeIf { isWrappingConstructor(it.func) }
            ?.args
            ?.toList()
            ?.singleOrNull()
    return when {
        value is Expr.Binary && sign != null -> "(${wrappedOperation(value, sign, kind, indent, selfTypeName)})"
        value is Expr.Unary && value.op !is UnOp.Deref -> wrappedUnary(value, kind, indent, selfTypeName)
        constructed != null -> atomicRecvExpr(constructed, renderTypedNumericInitializer(constructed, kind, indent, selfTypeName))
        wrappedKind(value, selfTypeName) == null -> atomicRecvExpr(value, renderTypedNumericInitializer(value, kind, indent, selfTypeName))
        else -> "${atomicRecvExpr(value, renderExpr(value, indent, selfTypeName))}.value"
    }
}

private fun KotlinJ2KEmitter.isWrappingConstructor(function: Expr): Boolean {
    val path = (unwrapParenOrGroupExpr(function) as? Expr.Path)?.takeIf { it.qself == null }?.path
    return path?.lastCleanIdent() == "Wrapping"
}

private fun KotlinJ2KEmitter.wrappedOperation(
    expr: Expr.Binary,
    sign: String,
    kind: NumericKind,
    indent: String,
    selfTypeName: String?,
): String {
    val type = numericKindToPureTypeName(kind)
    val bits = narrowBits(kind)
    val unsigned = sign in SIGNED_OPERATIONS && wrapsUsize(expr.left)
    val wide =
        if (unsigned) {
            ".toUInt()"
        } else if (bits == null) {
            ""
        } else if (type.startsWith("U")) {
            ".toUInt()"
        } else {
            ".toInt()"
        }
    val left = wrappedInteger(expr.left, kind, indent, selfTypeName) + wide
    val isShift = sign == "<<" || sign == ">>"
    val right =
        if (isShift) {
            val count = atomicRecvExpr(expr.right, renderTypedNumericInitializer(expr.right, NumericKind.I32, indent, selfTypeName))
            val countKind = inferExprNumericKind(expr.right, selfTypeName)
            val intCount = if (countKind == null || countKind == NumericKind.I32) count else "$count.toInt()"
            if (bits == null) intCount else "($intCount and ${bits - 1})"
        } else {
            wrappedInteger(expr.right, kind, indent, selfTypeName) + wide
        }
    val result = "$left ${WRAPPING_INFIX_OPERATORS[sign] ?: sign} $right"
    return if (bits == null && !unsigned) result else "($result).to$type()"
}

private fun KotlinJ2KEmitter.wrappedUnary(expr: Expr.Unary, kind: NumericKind, indent: String, selfTypeName: String?): String {
    val operand = wrappedInteger(expr.expr, kind, indent, selfTypeName)
    val type = numericKindToPureTypeName(kind)
    return when {
        expr.op is UnOp.Neg && narrowBits(kind) != null -> "(0 - $operand.toInt()).to$type()"
        expr.op is UnOp.Neg -> "(${convertNumericReceiver("0", type, NumericKind.I32)} - $operand)"
        narrowBits(kind) != null -> "$operand.toInt().inv().to$type()"
        else -> "$operand.inv()"
    }
}

/** True for a place that can be written out twice, once to read it and once to store in it, and mean the same. */
private fun KotlinJ2KEmitter.isPlaceReadTwice(expr: Expr): Boolean =
    when (val place = unwrapParenOrGroupExpr(expr)) {
        is Expr.Path, is Expr.Lit -> true
        is Expr.Field -> isPlaceReadTwice(place.base)
        is Expr.Index -> isPlaceReadTwice(place.expr) && isPlaceReadTwice(place.index)
        is Expr.Binary -> !isAssignment(place.op) && isPlaceReadTwice(place.left) && isPlaceReadTwice(place.right)
        else -> false
    }
