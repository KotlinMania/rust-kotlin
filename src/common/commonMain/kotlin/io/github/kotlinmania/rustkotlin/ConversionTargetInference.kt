package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.Stmt

/*
 * Rust takes the target of `value.into()` and of `From::from` from where the result is used. A local written
 * without a type, `let wrapped = raw.into();`, has the type its later use needs: returned as the function's value,
 * or as the payload of the `Ok`, `Err` or `Some` that is returned, or as one element of a returned tuple. The
 * functions here read that use, so the conversion is written against its real target.
 */

private val CONVERSION_PATH_PREFIX = setOf("core", "std", "convert")

/** True for `From::from` and `Into::into` named as a function value, with or without their `core::convert` path. */
internal fun KotlinJ2KEmitter.isConversionFunctionPath(expr: Expr): Boolean {
    val path = (unwrapParenOrGroupExpr(expr) as? Expr.Path)?.takeIf { it.qself == null }?.path ?: return false
    val names = path.cleanIdentStrings()
    if (names.size < 2 || names.dropLast(2).any { it !in CONVERSION_PATH_PREFIX }) return false
    val (owner, function) = names.takeLast(2)
    val isConversion = (owner == "From" && function == "from") || (owner == "Into" && function == "into")
    return isConversion && owner !in inspector.declaredTypeNames
}

/**
 * True when the value of [expr] comes out of a conversion whose target Rust reads from the use of the result:
 * `.into()`, or `From::from` / `Into::into` handed to a method such as `map`, anywhere along the chain of calls
 * and `?` that produces the value.
 */
internal fun KotlinJ2KEmitter.initializerHasTargetTypedConversion(expr: Expr): Boolean {
    var current = unwrapParenOrGroupExpr(expr)
    while (true) {
        current =
            when (current) {
                is Expr.Try -> unwrapParenOrGroupExpr(current.expr)
                is Expr.MethodCall -> {
                    val arguments = current.args.toList()
                    if (current.turbofish == null && arguments.isEmpty() && current.method.cleanIdent() == "into") return true
                    if (arguments.any(::isConversionFunctionPath)) return true
                    unwrapParenOrGroupExpr(current.receiver)
                }
                else -> return false
            }
    }
}

/**
 * Whether [expr] is an associated function called without arguments, as `Elem::zero()` is: the type arguments of what
 * it makes are read from the use of the value.
 */
internal fun KotlinJ2KEmitter.isGenericFactoryCall(expr: Expr): Boolean {
    val call = unwrapParenOrGroupExpr(expr) as? Expr.Call ?: return false
    val function = unwrapParenOrGroupExpr(call.func) as? Expr.Path ?: return false
    if (!call.args.isEmpty() || function.qself != null || function.path.segments.size < 2) return false
    return function.path.segments
        .toList()
        .all { it.arguments is PathArguments.None }
}

/** [target] as the declared type of a local made by a call that [isGenericFactoryCall], where [target] is that type. */
internal fun KotlinJ2KEmitter.genericFactoryTarget(initializer: Expr, target: String?): String? {
    val parsed = target?.trim()?.asKotlinRenderedType()?.takeIf { it.typeArgs.isNotEmpty() && !it.isNullable } ?: return null
    if (!isGenericFactoryCall(initializer)) return null
    val path = ((unwrapParenOrGroupExpr(initializer) as Expr.Call).func.let(::unwrapParenOrGroupExpr) as Expr.Path).path
    val owner =
        rustTypeIdentToKotlin(
            path.segments
                .toList()
                .let { it[it.size - 2] }
                .cleanIdent(),
        )
    return target.trim().takeIf { owner == parsed.simpleName && owner !in setOf("Vec", "BTreeMap", "HashMap") }
}

/**
 * The type [localRaw] must have where it appears in [expr], given that [expr] as a whole has the rendered type
 * [expected]. Follows `Ok(..)`, `Err(..)`, `Some(..)` and tuples down to the local; null when the local is not
 * reached that way or the type on the way is not known.
 */
internal fun KotlinJ2KEmitter.expectedTypeOfLocalWithin(
    expr: Expr,
    localRaw: String,
    expected: String?,
): String? {
    val expectedType = expected?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when (val value = unwrapParenOrGroupExpr(expr)) {
        is Expr.Path ->
            expectedType.takeIf { value.qself == null && value.path.singleSegment()?.cleanIdent() == localRaw }
        is Expr.Call -> {
            val constructor =
                (unwrapParenOrGroupExpr(value.func) as? Expr.Path)
                    ?.takeIf { it.qself == null }
                    ?.path
                    ?.singleSegment()
                    ?.cleanIdent()
            val payload = value.args.toList().singleOrNull() ?: return null
            val payloadType =
                when (constructor) {
                    "Ok" -> rustResultTypeArguments(expectedType)?.first
                    "Err" -> rustResultTypeArguments(expectedType)?.second
                    "Some" -> taggedOptionPayloadType(expectedType) ?: expectedType.takeIf { it.endsWith("?") }?.removeSuffix("?")
                    else -> null
                }
            expectedTypeOfLocalWithin(payload, localRaw, payloadType)
        }
        is Expr.Tuple -> {
            val elements = value.elems.toList()
            val elementTypes =
                expectedType
                    .asKotlinRenderedType()
                    ?.takeIf { !it.isNullable }
                    ?.typeArgs
                    .orEmpty()
            if (elementTypes.size != elements.size) return null
            elements.indices.firstNotNullOfOrNull { expectedTypeOfLocalWithin(elements[it], localRaw, elementTypes[it]) }
        }
        else -> null
    }
}

/**
 * The type of a local declared without one whose initializer converts to its use ([initializerHasTargetTypedConversion]),
 * read from the statement that ends the block: [tailStmt], whose value has the rendered type [tailExpected], or a
 * `return` there, whose value has the function's return type. [between] are the statements from the local to that
 * one; a second binding of the same name among them ends the search.
 */
internal fun KotlinJ2KEmitter.inferConversionLocalTargetFromTail(
    localStmt: Stmt.Local,
    between: List<Stmt>,
    tailStmt: Stmt,
    tailExpected: String?,
): String? {
    val init = localStmt.init ?: return null
    if (localStmt.pat is Pat.TypeAscription) return null
    val binding = (unwrapTransparentPat(localStmt.pat) as? Pat.Ident)?.takeIf { it.subpat == null } ?: return null
    if (!initializerHasTargetTypedConversion(init.expr) && !isGenericFactoryCall(init.expr)) return null
    val localRaw = binding.ident.cleanIdent()
    if (between.any { it is Stmt.Local && patBindsRawIdent(it.pat, localRaw) }) return null
    val tailExpr = unwrapParenOrGroupExpr((tailStmt as? Stmt.ExprStmt)?.expr ?: return null)
    val target =
        if (tailExpr is Expr.Return) {
            val returned = tailExpr.expr ?: return null
            if (currentClosureLabel != null) return null
            expectedTypeOfLocalWithin(returned, localRaw, currentEnclosingReturnRenderedType)
        } else {
            expectedTypeOfLocalWithin(tailExpr, localRaw, tailExpected)
        }
    return target?.trim()?.takeIf {
        it.isNotEmpty() && it !in setOf("Unit", "Any", "Any?", "*") && !it.contains("uninferred")
    }
}

/**
 * `From::from` or `Into::into` handed to `map` on an optional value of type [sourceType], where the mapped value
 * must have the type [targetType]: the conversion between the two as a lambda. Null when [callback] is not such a
 * path or no conversion between the two types is known.
 */
internal fun KotlinJ2KEmitter.renderConversionPathAsLambda(
    callback: Expr,
    sourceType: String?,
    targetType: String?,
): String? {
    if (!isConversionFunctionPath(callback)) return null
    val source = sourceType?.removeSuffix("?")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val target = targetType?.removeSuffix("?")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val converted = renderKnownIntoConversion(source, target, receiver = "it", recvAtom = "it") ?: return null
    return "{ $converted }"
}
