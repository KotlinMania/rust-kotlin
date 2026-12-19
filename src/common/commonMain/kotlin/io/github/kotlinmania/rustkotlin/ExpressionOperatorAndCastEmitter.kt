package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.RangeLimits
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.token.Paren

private data class AddressBackedFieldPlace(
    val receiver: Expr,
    val kind: DerefPlaceKind?,
    val localStorage: String?,
    val targetAccessOnCurrentValue: String,
    val leafFieldTy: String?,
)

private fun KotlinJ2KEmitter.extractAddressBackedFieldPlace(
    expr: Expr,
    indent: String,
    selfTypeName: String?,
): AddressBackedFieldPlace? {
    val stepsReversed = mutableListOf<Expr>()
    var cur = unwrapParenOrGroupExpr(expr)
    while (cur is Expr.Field || cur is Expr.Index) {
        stepsReversed += cur
        cur =
            when (cur) {
                is Expr.Field -> unwrapParenOrGroupExpr(cur.base)
                is Expr.Index -> {
                    if (cur.index is Expr.Range) return null
                    unwrapParenOrGroupExpr(cur.expr)
                }
            }
    }
    if (stepsReversed.isEmpty()) return null
    val explicitDeref = (cur as? Expr.Unary)?.takeIf { it.op is UnOp.Deref }
    val receiver = explicitDeref?.expr ?: cur
    val localStorage =
        if (explicitDeref == null && stepsReversed.last() is Expr.Field) {
            extractSingleSegmentLocalKotlinName(receiver)?.let(currentAddressableLocals::get)
        } else {
            null
        }
    val kind =
        if (localStorage == null) {
            classifyDerefPlaceKind(receiver, selfTypeName, includeRefCellGuard = false)
        } else {
            null
        }
    if (localStorage == null && kind != DerefPlaceKind.MUTABLE_REFERENCE &&
        (kind != DerefPlaceKind.RAW_POINTER || explicitDeref == null)
    ) {
        return null
    }
    val steps = stepsReversed.asReversed()
    var acc = "currentValue"
    for ((idx, step) in steps.withIndex()) {
        acc +=
            when (step) {
                is Expr.Field -> {
                    val name =
                        when (val member = step.member) {
                            is Member.Named -> rustFieldIdentToKotlin(member.ident.toString())
                            is Member.Unnamed -> tupleAccessMemberName(step.base, member.index.index.toInt(), selfTypeName)
                        }
                    ".$name"
                }
                is Expr.Index -> {
                    val index = renderExpr(step.index, indent, selfTypeName)
                    "[${normalizeArrayLengthToIntExpr(index, step.index, selfTypeName)}]"
                }
                else -> error("unreachable")
            }
        if (idx < steps.lastIndex && inferExprRenderedType(step, selfTypeName)?.endsWith("?") == true) acc += "!!"
    }
    val leafFieldTy = inferExprRenderedType(steps.last(), selfTypeName)
    return AddressBackedFieldPlace(
        receiver = receiver,
        kind = kind,
        localStorage = localStorage,
        targetAccessOnCurrentValue = acc,
        leafFieldTy = leafFieldTy,
    )
}

private fun KotlinJ2KEmitter.renderAddressBackedFieldUpdate(
    place: AddressBackedFieldPlace,
    update: String,
    indent: String,
    selfTypeName: String?,
): String {
    place.localStorage?.let { storage ->
        return "$storage.let { targetPlace -> val currentValue = targetPlace.read(); " +
            "$update; targetPlace.write(currentValue) }"
    }
    val receiver = renderExpr(place.receiver, indent, selfTypeName)
    if (place.kind == DerefPlaceKind.MUTABLE_REFERENCE) {
        return "($receiver).let { targetPlace -> val currentValue = targetPlace.read(); $update; targetPlace.write(currentValue) }"
    }
    val layout = resolveRawPointerPointeeLayout(place.receiver, selfTypeName)
    return "($receiver).let { targetPtr -> val targetLayout = $layout; val currentValue = targetLayout.readNative(targetPtr.rawAddress); $update; targetLayout.writeNative(targetPtr.rawAddress, currentValue) }"
}

private fun KotlinJ2KEmitter.unwrapNullableScalarFieldOperand(
    operand: Expr,
    rendered: String,
    selfTypeName: String?,
): Pair<String, NumericKind>? {
    val fieldExpr = unwrapParenOrGroupExpr(operand) as? Expr.Field ?: return null
    val fieldTy = resolveFieldRenderedType(fieldExpr, selfTypeName) ?: return null
    if (!fieldTy.endsWith("?") || rendered.endsWith("!!")) return null
    val kind = resolveNumericKind(fieldTy.removeSuffix("?")) ?: return null
    val atom = if (isAtomicPostfixReceiver(operand, rendered)) rendered else "($rendered)"
    return "($atom!!)" to kind
}

private fun compoundBitwiseKotlinOp(op: BinOp): String? =
    when (op) {
        is BinOp.BitAndAssign -> "and"
        is BinOp.BitOrAssign -> "or"
        is BinOp.BitXorAssign -> "xor"
        is BinOp.ShlAssign -> "shl"
        is BinOp.ShrAssign -> "shr"
        else -> null
    }

private fun narrowWidenAndNarrowMethods(kind: NumericKind?, allowUnsigned: Boolean): Pair<String, String>? =
    when (kind) {
        NumericKind.I8 -> "toInt()" to "toByte()"
        NumericKind.I16 -> "toInt()" to "toShort()"
        NumericKind.U8 -> if (allowUnsigned) "toUInt()" to "toUByte()" else null
        NumericKind.U16 -> if (allowUnsigned) "toUInt()" to "toUShort()" else null
        else -> null
    }

/** The text of [operand] as the `UByte` or `UShort` that it is in Rust: the arithmetic of both gives `UInt` in Kotlin. */
private fun KotlinJ2KEmitter.narrowed(text: String, operand: Expr, kind: NumericKind?): String {
    val (_, narrow) = narrowWidenAndNarrowMethods(kind, allowUnsigned = true)?.takeIf { kind == NumericKind.U8 || kind == NumericKind.U16 } ?: return text
    val op = (unwrapParenOrGroupExpr(operand) as? Expr.Binary)?.op
    val isArithmetic = op is BinOp.Add || op is BinOp.Sub || op is BinOp.Mul || op is BinOp.Div || op is BinOp.Rem
    if (!isArithmetic || text.endsWith(").$narrow") || text.removeSuffix(")").endsWith(").$narrow")) return text
    return if (text.startsWith("(") && text.endsWith(")")) "$text.$narrow" else "($text).$narrow"
}

/** `bytes[0] = (bytes[0] - 1u.toUByte()).toUByte()` for `bytes[0] -= 1`: Kotlin's arithmetic makes an `Int` or a `UInt` of what is narrower. */
private fun KotlinJ2KEmitter.narrowedAssignment(op: BinOp, place: Expr, left: String, right: String, kind: NumericKind?): String? {
    val (_, narrow) = narrowWidenAndNarrowMethods(kind, allowUnsigned = true) ?: return null
    if (!isCompoundAssignOp(op) || compoundBitwiseKotlinOp(op) != null) return null
    if (unwrapParenOrGroupExpr(place).let { it !is Expr.Index && it !is Expr.Path && it !is Expr.Field }) return null
    return "$left = ($left ${renderBinOp(op).removeSuffix("=")} $right).$narrow"
}

private enum class DerefPlaceKind {
    RAW_POINTER,
    MUTABLE_REFERENCE,
    MUTABLE_PLACE,
    REF_CELL_GUARD,
}

private fun KotlinJ2KEmitter.classifyDerefPlaceKind(
    expr: Expr,
    selfTypeName: String?,
    includeRefCellGuard: Boolean,
): DerefPlaceKind? {
    val unwrapped = unwrapParenOrGroupExpr(expr)
    if (unwrapped is Expr.Path && unwrapped.qself == null && unwrapped.path.segments.size == 1) {
        val raw =
            unwrapped.path.segments
                .first()!!
                .ident
                .toString()
                .removePrefix("r#")
        if (raw == "self" && currentReceiverIsSharedBorrow) {
            return null
        }
        val ktLocal = scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw)
        val srcTy = currentSourceParameterTypes[ktLocal] ?: currentSourceParameterTypes[raw]
        if (srcTy is SynType.Reference && srcTy.mutability == null) {
            return null
        }
    }
    val initRefSyn = sourceInitializerType(unwrapped)?.let(::unwrapSynType)
    if (initRefSyn is SynType.Reference && initRefSyn.mutability == null) {
        return null
    }
    if (unwrapped is Expr.MethodCall) {
        val recvClean =
            inferExprRenderedType(unwrapped.receiver, selfTypeName)
                ?.removeSuffix("?")
                ?.trim()
        val ownerSimple = recvClean?.simpleKotlinTypeName()
        if (!ownerSimple.isNullOrEmpty()) {
            val rawMethod = unwrapped.method.toString().removePrefix("r#")
            val methodKt = rustFunctionIdentToKotlin(rawMethod)
            val methodSig =
                CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, ownerSimple, rawMethod)?.first
                    ?: resolveMethodSignatureForOwner(ownerSimple, methodKt)?.second
                    ?: sameFileUniqueImplMethod(ownerSimple, rawMethod)?.first?.sig
            val retSyn = methodSig?.output?.let(::extractReturnSynType)?.let(::unwrapSynType)
            if (retSyn is SynType.Reference && retSyn.mutability == null) {
                return null
            }
            if (retSyn is SynType.Reference &&
                retSyn.mutability != null &&
                mutablePlaceReturnType(ownerSimple, rawMethod) == null &&
                resolveNumericKind(renderType(retSyn.elem, selfTypeName)) != null
            ) {
                return DerefPlaceKind.MUTABLE_REFERENCE
            }
        }
    } else if (unwrapped is Expr.Call) {
        val retSyn = resolveCalleeExprReturnSynType(unwrapped.func, selfTypeName)?.let(::unwrapSynType)
        if (retSyn is SynType.Reference && retSyn.mutability == null) {
            return null
        }
    }
    val renderedTy = inferExprRenderedType(expr, selfTypeName)
    return when {
        rawPointerPointeeType(renderedTy) != null -> DerefPlaceKind.RAW_POINTER
        unwrapped is Expr.MethodCall &&
            unwrapped.args.isEmpty() &&
            unwrapped.method.cleanIdent() in setOf("as_ptr", "as_mut_ptr") &&
            inferExprRenderedType(unwrapped.receiver, selfTypeName)
                ?.removeSuffix("?")
                ?.trim()
                ?.headKotlinTypePath()
                ?.simpleKotlinTypeName() == "NonNull" &&
            currentExpectedParseTargetType?.removeSuffix("?")?.trim()?.let(::resolveNumericKind) != null ->
            DerefPlaceKind.RAW_POINTER
        mutableReferencePointeeType(renderedTy) != null -> DerefPlaceKind.MUTABLE_REFERENCE
        mutablePlaceValueType(renderedTy) != null -> DerefPlaceKind.MUTABLE_PLACE
        includeRefCellGuard && refCellGuardPointeeType(renderedTy) != null -> DerefPlaceKind.REF_CELL_GUARD
        (renderedTy == null || resolveNumericKind(renderedTy) != null) && unwrapped is Expr.MethodCall && unwrapped.args.isEmpty() -> {
            val rawM = unwrapped.method.toString().removePrefix("r#")
            val ktM = rustFunctionIdentToKotlin(rawM)
            val matchingReturns =
                inspector.implMethodReturnSynTypes.entries
                    .filter { (k, _) -> k.second == ktM || k.second == rawM }
                    .mapNotNull { (k, retSyn) ->
                        val placeTy = mutablePlaceReturnType(k.first, rawM)
                        when {
                            placeTy != null && mutableReferencePointeeType(placeTy) != null -> DerefPlaceKind.MUTABLE_REFERENCE
                            placeTy != null && mutablePlaceValueType(placeTy) != null -> DerefPlaceKind.MUTABLE_PLACE
                            else -> {
                                val uRet = unwrapSynType(retSyn)
                                if (uRet is SynType.Reference && uRet.mutability != null && resolveNumericKind(renderType(uRet.elem, k.first)) != null) {
                                    DerefPlaceKind.MUTABLE_REFERENCE
                                } else {
                                    null
                                }
                            }
                        }
                    }.distinct()
            matchingReturns.singleOrNull()
                ?: sameFileUniqueImplMethod(null, rawM)
                    ?.first
                    ?.sig
                    ?.output
                    ?.let(::extractReturnSynType)
                    ?.let(::unwrapSynType)
                    ?.let { uRet ->
                        if (uRet is SynType.Reference &&
                            uRet.mutability != null &&
                            resolveNumericKind(renderType(uRet.elem, selfTypeName)) != null
                        ) {
                            DerefPlaceKind.MUTABLE_REFERENCE
                        } else {
                            null
                        }
                    }
        }
        else -> null
    }
}

/**
 * The right operand of [expr], in parentheses where only Rust computes it first: `a | b & c` is `a | (b & c)`, but Kotlin's
 * `or`, `xor`, `and`, `shl` and `shr` have one precedence, so `a or b and c` is `(a or b) and c`.
 */
private fun rightOperandInItsOwnOrder(expr: Expr.Binary): Expr {
    val right = expr.right
    val isComputedFirst = right is Expr.Binary && isNamedOperator(expr.op) && isNamedOperator(right.op)
    return if (isComputedFirst) Expr.Paren(emptyList(), Paren.default(), right) else right
}

private fun isNamedOperator(op: BinOp): Boolean =
    op is BinOp.BitOr || op is BinOp.BitXor || op is BinOp.BitAnd || op is BinOp.Shl || op is BinOp.Shr

internal fun KotlinJ2KEmitter.renderExprBinary(expr: Expr.Binary, indent: String, selfTypeName: String?): String {
    importOrderOf(expr)
    tryRenderWrappingBinary(expr, indent, selfTypeName)?.let { return it }
    if (expr.op is BinOp.AddAssign && isRenderedRustOwnedString(inferExprRenderedType(expr.left, selfTypeName))) {
        val receiver = atomicRecvExpr(expr.left, renderExpr(expr.left, indent, selfTypeName))
        val rhs = renderExpr(expr.right, indent, selfTypeName)
        val text =
            if (isRenderedRustOwnedString(inferExprRenderedType(expr.right, selfTypeName))) {
                "${atomicRecvExpr(expr.right, rhs)}.asStr()"
            } else {
                rhs
            }
        return "$receiver.pushStr($text)"
    }
    if ((expr.op is BinOp.Eq || expr.op is BinOp.Ne) &&
        (
            isSourceResultConstructor(expr.left) || isSourceResultConstructor(expr.right) ||
                rustResultTypeArguments(inferExprRenderedType(expr.left, selfTypeName)) != null ||
                rustResultTypeArguments(inferExprRenderedType(expr.right, selfTypeName)) != null ||
                isKnownTaggedOptionExpr(expr.left, "", selfTypeName) ||
                isKnownTaggedOptionExpr(expr.right, "", selfTypeName)
        )
    ) {
        return renderSourceEquality(expr.left, expr.right, expr.op is BinOp.Ne, indent, selfTypeName)
    }
    if (expr.op is BinOp.Eq || expr.op is BinOp.Ne) {
        val leftTy = inferExprRenderedType(expr.left, selfTypeName)?.removeSuffix("?")?.trim()
        val rightTy = inferExprRenderedType(expr.right, selfTypeName)?.removeSuffix("?")?.trim()
        val leftOwnedStr = isRenderedRustOwnedString(leftTy)
        val rightOwnedStr = isRenderedRustOwnedString(rightTy)
        val leftPlainStr = leftTy == "String" || (unwrapParenOrGroupExpr(expr.left) as? Expr.Lit)?.lit is Lit.Str
        val rightPlainStr = rightTy == "String" || (unwrapParenOrGroupExpr(expr.right) as? Expr.Lit)?.lit is Lit.Str
        if ((leftOwnedStr && rightPlainStr) || (rightOwnedStr && leftPlainStr)) {
            val lRendered = renderExpr(expr.left, indent, selfTypeName)
            val rRendered = renderExpr(expr.right, indent, selfTypeName)
            val lhs = if (leftOwnedStr) "${atomicRecvExpr(expr.left, lRendered)}.asStr()" else lRendered
            val rhs = if (rightOwnedStr) "${atomicRecvExpr(expr.right, rRendered)}.asStr()" else rRendered
            val opStr = if (expr.op is BinOp.Eq) "==" else "!="
            return "$lhs $opStr $rhs"
        }
        val leftSimple = leftTy?.headKotlinTypePath()?.simpleKotlinTypeName()
        val rightSimple = rightTy?.headKotlinTypePath()?.simpleKotlinTypeName()
        if (!leftSimple.isNullOrEmpty() &&
            !rightSimple.isNullOrEmpty() &&
            leftSimple != rightSimple &&
            leftSimple !in setOf("Any", "Unit", "Nothing", "List", "MutableList", "Array", "ArrayDeque", "Map", "MutableMap", "Set", "MutableSet") &&
            rightSimple !in setOf("Any", "Unit", "Nothing", "List", "MutableList", "Array", "ArrayDeque", "Map", "MutableMap", "Set", "MutableSet") &&
            resolveNumericKind(leftTy) == null &&
            resolveNumericKind(rightTy) == null &&
            !leftOwnedStr &&
            !rightOwnedStr &&
            file.items.filterIsInstance<Item.Impl>().any { impl ->
                !itemHasDocOnlyCfg(impl) &&
                    impl.traitPath?.path?.lastIdentText() == "PartialEq" &&
                    extractDirectOwnerTypeName(impl.selfType, impl.generics) == leftSimple &&
                    (
                        (
                            impl.traitPath
                                ?.path
                                ?.segments
                                ?.toList()
                                ?.lastOrNull()
                                ?.arguments as? PathArguments.AngleBracketed
                        )?.args
                            ?.toList()
                            ?.filterIsInstance<GenericArgument.TypeArg>()
                            ?.singleOrNull()
                            ?.let { renderType(it.type, selfTypeName).headKotlinTypePath().simpleKotlinTypeName() == rightSimple } == true
                    )
            }
        ) {
            val lRendered = renderExpr(expr.left, indent, selfTypeName)
            val rRendered = renderExpr(expr.right, indent, selfTypeName)
            val lAtom = atomicRecvExpr(expr.left, lRendered)
            return if (expr.op is BinOp.Eq) "$lAtom.eq($rRendered)" else "!$lAtom.eq($rRendered)"
        }
    }
    if (expr.op is BinOp.Sub) {
        tryRenderManagedSlicePointerDistance(expr.left, expr.right, "sub", indent, selfTypeName)?.let { return it }
    }
    if (isCompoundAssignOp(expr.op)) {
        val leftMutRefLocal = extractSingleSegmentLocalKotlinName(expr.left)
        val leftMutRefStorage = leftMutRefLocal?.let { currentStackMutRefLocals[it] }
        if (leftMutRefStorage != null) {
            val storedKind = inferExprNumericKind(expr.left, selfTypeName)
            val rhsRendered = if (storedKind != null) renderTypedNumericInitializer(expr.right, storedKind, indent, selfTypeName) else renderExpr(expr.right, indent, selfTypeName)
            val bitOp = compoundBitwiseKotlinOp(expr.op)
            if (bitOp != null) {
                return "$leftMutRefStorage.write($leftMutRefStorage.read() $bitOp ($rhsRendered))"
            }
            val arithOp =
                when (expr.op) {
                    is BinOp.AddAssign -> "+"
                    is BinOp.SubAssign -> "-"
                    is BinOp.MulAssign -> "*"
                    is BinOp.DivAssign -> "/"
                    is BinOp.RemAssign -> "%"
                    else -> null
                }
            if (arithOp != null) {
                return "$leftMutRefStorage.write($leftMutRefStorage.read() $arithOp ($rhsRendered))"
            }
        }
    }
    val leftInferred = inferExprRenderedType(expr.left, selfTypeName)
    val rightInferred = inferExprRenderedType(expr.right, selfTypeName)
    val leftPointer = rawPointerPointeeType(leftInferred)
    val rightPointer = rawPointerPointeeType(rightInferred)
    val pointerComparison =
        when (expr.op) {
            is BinOp.Eq -> "=="
            is BinOp.Ne -> "!="
            is BinOp.Lt -> "<"
            is BinOp.Le -> "<="
            is BinOp.Gt -> ">"
            is BinOp.Ge -> ">="
            else -> null
        }
    if (pointerComparison != null && (leftPointer != null || rightPointer != null)) {
        val eqOrNe = pointerComparison == "==" || pointerComparison == "!="
        val unwrappedL = unwrapParenOrGroupExpr(expr.left)
        val unwrappedR = unwrapParenOrGroupExpr(expr.right)
        val leftCastSrc = (unwrappedL as? Expr.Cast)?.takeIf { unwrapSynType(it.ty) is SynType.Ptr }?.expr
        val rightCastSrc = (unwrappedR as? Expr.Cast)?.takeIf { unwrapSynType(it.ty) is SynType.Ptr }?.expr
        val leftRefTarget = (unwrappedL as? Expr.Reference)?.expr
        val rightRefTarget = (unwrappedR as? Expr.Reference)?.expr
        val objL = leftCastSrc ?: leftRefTarget
        val objR = rightCastSrc ?: rightRefTarget
        if (eqOrNe && objL != null && objR != null) {
            val tyL = inferExprRenderedType(objL, selfTypeName)?.removeSuffix("?")?.trim()
            val tyR = inferExprRenderedType(objR, selfTypeName)?.removeSuffix("?")?.trim()
            val headL = tyL?.headKotlinTypePath()?.simpleKotlinTypeName()
            val headR = tyR?.headKotlinTypePath()?.simpleKotlinTypeName()
            val isNonPtrRefClass =
                !headL.isNullOrEmpty() &&
                    headL == headR &&
                    rawPointerPointeeType(tyL) == null &&
                    headL !in setOf("NonNull", "Ref", "MutRef", "AddressableLocal") &&
                    headL !in KOTLIN_JVM_VALUE_TYPES &&
                    headL !in setOf("Unit", "Usize", "Isize")
            if (isNonPtrRefClass) {
                val renderedL = renderExpr(objL, indent, selfTypeName)
                val renderedR = renderExpr(objR, indent, selfTypeName)
                val idOp = if (pointerComparison == "==") "===" else "!=="
                return "($renderedL $idOp $renderedR)"
            }
        }
        val left = renderExpr(expr.left, indent, selfTypeName)
        val right = renderExpr(expr.right, indent, selfTypeName)
        val leftAddr = if (leftInferred?.trim()?.endsWith("?") == true) "(($left)?.rawAddress ?: 0L)" else "($left).rawAddress"
        val rightAddr = if (rightInferred?.trim()?.endsWith("?") == true) "(($right)?.rawAddress ?: 0L)" else "($right).rawAddress"
        return "($leftAddr.toULong() $pointerComparison $rightAddr.toULong())"
    }
    val isBitwiseOp =
        when (expr.op) {
            is BinOp.BitAnd, is BinOp.BitOr, is BinOp.BitXor,
            is BinOp.BitAndAssign, is BinOp.BitOrAssign, is BinOp.BitXorAssign,
            -> true
            else -> false
        }
    val isCmpOp =
        when (expr.op) {
            is BinOp.Eq, is BinOp.Ne, is BinOp.Lt, is BinOp.Le, is BinOp.Gt, is BinOp.Ge -> true
            else -> false
        }
    val isBoolOrCmpOp =
        when (expr.op) {
            is BinOp.Eq, is BinOp.Ne, is BinOp.Lt, is BinOp.Le, is BinOp.Gt, is BinOp.Ge,
            is BinOp.And, is BinOp.Or,
            -> true
            else -> false
        }
    val isShiftOp =
        when (expr.op) {
            is BinOp.Shl, is BinOp.Shr, is BinOp.ShlAssign, is BinOp.ShrAssign -> true
            else -> false
        }
    val rawLeftOperand = expr.left
    val storedField =
        if (isCompoundAssignOp(expr.op)) {
            extractAddressBackedFieldPlace(rawLeftOperand, indent, selfTypeName)
        } else {
            null
        }
    if (storedField != null) {
        val leafKind = storedField.leafFieldTy?.removeSuffix("?")?.let(this::resolveNumericKind)
        val rhs =
            if (isShiftOp) {
                val saved = currentExpectedNumericKind
                val rawRhs =
                    try {
                        currentExpectedNumericKind = NumericKind.I32
                        renderExpr(expr.right, indent, selfTypeName)
                    } finally {
                        currentExpectedNumericKind = saved
                    }
                val isPlainLit =
                    (unwrapParenOrGroupExpr(expr.right) as? Expr.Lit)?.let {
                        (it.lit as? Lit.Int)?.value?.suffix()?.isEmpty() == true
                    } == true
                val isDefaultIntLocal =
                    (unwrapParenOrGroupExpr(expr.right) as? Expr.Path)
                        ?.takeIf { it.qself == null && it.path.segments.len() == 1 }
                        ?.path
                        ?.segments
                        ?.first()
                        ?.ident
                        ?.toString()
                        ?.removePrefix("r#")
                        ?.let { rustIdentToKotlin(it) in currentDefaultPrimitiveLitLocals } == true
                if (!isPlainLit && !isDefaultIntLocal && inferExprNumericKind(expr.right, selfTypeName) != NumericKind.I32 && !rawRhs.endsWith(".toInt()")) {
                    val recv = if (isAtomicPostfixReceiver(expr.right, rawRhs)) rawRhs else "($rawRhs)"
                    "$recv.toInt()"
                } else {
                    rawRhs
                }
            } else if (leafKind != null) {
                renderTypedNumericInitializer(expr.right, leafKind, indent, selfTypeName)
            } else {
                renderExpr(expr.right, indent, selfTypeName)
            }
        val targetAccess = storedField.targetAccessOnCurrentValue
        val isLeafNullable = storedField.leafFieldTy?.endsWith("?") == true
        val readAccess = if (isLeafNullable) "($targetAccess!!)" else targetAccess
        val bitOp = compoundBitwiseKotlinOp(expr.op)
        val update =
            if (bitOp != null) {
                val narrowAssign =
                    if (expr.op is BinOp.ShlAssign || expr.op is BinOp.ShrAssign) {
                        narrowWidenAndNarrowMethods(leafKind, allowUnsigned = true)
                    } else {
                        null
                    }
                val newVal =
                    if (narrowAssign != null) {
                        "($readAccess.${narrowAssign.first} $bitOp ($rhs)).${narrowAssign.second}"
                    } else {
                        "$readAccess $bitOp ($rhs)"
                    }
                "$targetAccess = $newVal"
            } else if (isLeafNullable) {
                val plainOp = renderBinOp(expr.op).removeSuffix("=")
                "$targetAccess = $readAccess $plainOp ($rhs)"
            } else {
                "$targetAccess ${renderBinOp(expr.op)} ($rhs)"
            }
        return renderAddressBackedFieldUpdate(storedField, update, indent, selfTypeName)
    }
    val derefCompoundKind =
        if (isCompoundAssignOp(expr.op) && rawLeftOperand is Expr.Unary && rawLeftOperand.op is UnOp.Deref) {
            classifyDerefPlaceKind(rawLeftOperand.expr, selfTypeName, includeRefCellGuard = false)
        } else {
            null
        }
    if (derefCompoundKind != null) {
        val derefInner = (rawLeftOperand as Expr.Unary).expr
        val place = renderExpr(derefInner, indent, selfTypeName)
        val innerRenderedTy = inferExprRenderedType(derefInner, selfTypeName)
        val placePointeeTy =
            mutableReferencePointeeType(innerRenderedTy)
                ?: mutablePlaceValueType(innerRenderedTy)
                ?: rawPointerPointeeType(innerRenderedTy)
                ?: innerRenderedTy.takeIf { derefCompoundKind == DerefPlaceKind.MUTABLE_REFERENCE }
                ?: (unwrapParenOrGroupExpr(derefInner) as? Expr.MethodCall)
                    ?.takeIf { it.args.isEmpty() && derefCompoundKind == DerefPlaceKind.MUTABLE_REFERENCE }
                    ?.let { mc ->
                        sameFileUniqueImplMethod(null, mc.method.toString().removePrefix("r#"))
                            ?.first
                            ?.sig
                            ?.output
                            ?.let(::extractReturnSynType)
                            ?.let(::unwrapSynType)
                            ?.let { uRet ->
                                if (uRet is SynType.Reference && uRet.mutability != null) {
                                    renderType(uRet.elem, selfTypeName)
                                } else {
                                    null
                                }
                            }
                    }
        val placeNumKind = placePointeeTy?.let(::resolveNumericKind)
        val rhs =
            if (placeNumKind != null) {
                renderTypedNumericInitializer(expr.right, placeNumKind, indent, selfTypeName)
            } else {
                renderExpr(expr.right, indent, selfTypeName)
            }
        val bitOp = compoundBitwiseKotlinOp(expr.op)
        val narrowTrunc =
            when (placeNumKind) {
                NumericKind.I8 -> ".toByte()"
                NumericKind.I16 -> ".toShort()"
                NumericKind.U8 -> ".toUByte()"
                NumericKind.U16 -> ".toUShort()"
                else -> null
            }
        val binOpStr =
            when (expr.op) {
                is BinOp.AddAssign -> "+"
                is BinOp.SubAssign -> "-"
                is BinOp.MulAssign -> "*"
                is BinOp.DivAssign -> "/"
                is BinOp.RemAssign -> "%"
                else -> null
            }
        val update =
            when {
                bitOp != null -> "currentValue = currentValue $bitOp ($rhs)"
                narrowTrunc != null && binOpStr != null -> "currentValue = (currentValue $binOpStr ($rhs))$narrowTrunc"
                else -> "currentValue ${renderBinOp(expr.op)} ($rhs)"
            }
        return when (derefCompoundKind) {
            DerefPlaceKind.MUTABLE_REFERENCE ->
                "($place).let { targetPlace -> var currentValue = targetPlace.read(); $update; targetPlace.write(currentValue) }"
            DerefPlaceKind.RAW_POINTER -> {
                val pointeeLayout = resolveRawPointerPointeeLayout(derefInner, selfTypeName)
                "($place).let { targetPtr -> val targetLayout = $pointeeLayout; var currentValue = targetLayout.readNative(targetPtr.rawAddress); $update; targetLayout.writeNative(targetPtr.rawAddress, currentValue) }"
            }
            DerefPlaceKind.MUTABLE_PLACE ->
                "($place).let { targetPlace -> var currentValue = targetPlace.get(); $update; targetPlace.set(currentValue) }"
            DerefPlaceKind.REF_CELL_GUARD -> error("unreachable")
        }
    }
    val leftOperand =
        if (isCompoundAssignOp(expr.op) && rawLeftOperand is Expr.Unary && rawLeftOperand.op is UnOp.Deref) {
            if (renderBorrowedPlace(rawLeftOperand.expr, indent, selfTypeName) != null) rawLeftOperand else rawLeftOperand.expr
        } else {
            rawLeftOperand
        }
    val rawLeftIndex =
        if (isCompoundAssignOp(expr.op)) {
            (unwrapParenOrGroupExpr(leftOperand) as? Expr.Index)?.takeIf { it.index !is Expr.Range }
        } else {
            null
        }
    if (rawLeftIndex != null) {
        val vecBase = renderExpr(rawLeftIndex.expr, indent, selfTypeName)
        if (isMutableVecExpr(rawLeftIndex.expr, vecBase, selfTypeName)) {
            val baseAtom = if (isAtomicPostfixReceiver(rawLeftIndex.expr, vecBase)) vecBase else "($vecBase)"
            val elemTy = inferExprRenderedType(rawLeftIndex.expr, selfTypeName)?.let { extractIndexedElementRenderedType(it, selfTypeName) }
            val elemKind = elemTy?.let(::resolveNumericKind)
            val normIdx = renderVecIndex(rawLeftIndex.index, indent, selfTypeName)
            val renderedRhs =
                if (elemKind != null) {
                    renderTypedNumericInitializer(expr.right, elemKind, indent, selfTypeName)
                } else {
                    renderExpr(expr.right, indent, selfTypeName)
                }
            val bitOp = compoundBitwiseKotlinOp(expr.op)
            val opStr = bitOp ?: renderBinOp(expr.op).removeSuffix("=")
            val safeRhs = if (expr.right is Expr.Binary || expr.right is Expr.Cast) "($renderedRhs)" else renderedRhs
            val unwrappedIdx = unwrapParenOrGroupExpr(rawLeftIndex.index)
            val isSimpleIdx =
                (unwrappedIdx is Expr.Path && unwrappedIdx.qself == null && unwrappedIdx.path.segments.len() == 1) ||
                    unwrappedIdx is Expr.Lit
            return if (isSimpleIdx) {
                "$baseAtom.set($normIdx, $baseAtom.get($normIdx) $opStr $safeRhs)"
            } else {
                "run { val vecIdx = $normIdx; $baseAtom.set(vecIdx, $baseAtom.get(vecIdx) $opStr $safeRhs) }"
            }
        }
    }
    val rightOperand = rightOperandInItsOwnOrder(expr)
    val savedKind = currentExpectedNumericKind
    fun inferAliasedExprNumericKind(operand: Expr): NumericKind? {
        inferExprNumericKind(operand, selfTypeName)?.let { return it }
        val base = inferExprRenderedType(operand, selfTypeName)?.trim()?.removeSuffix("?")?.headKotlinTypePath() ?: return null
        val aliasTarget = inspector.typeAliasTargets[base] ?: return null
        return resolveNumericKind(renderType(aliasTarget, selfTypeName))
    }
    val directLeftKind = inferAliasedExprNumericKind(leftOperand)
    val directRightKind = inferAliasedExprNumericKind(rightOperand)
    val isEqOp = expr.op is BinOp.Eq || expr.op is BinOp.Ne
    val isOrderingOp = expr.op is BinOp.Lt || expr.op is BinOp.Le || expr.op is BinOp.Gt || expr.op is BinOp.Ge
    val allowNullableScalarFieldUnwrap = !isCompoundAssignOp(expr.op) && (!isBoolOrCmpOp || isOrderingOp)
    val rightIsNumericOrLit =
        directRightKind != null || (unwrapParenOrGroupExpr(rightOperand) as? Expr.Lit)?.lit is Lit.Int
    val leftNullableScalarKind =
        if (allowNullableScalarFieldUnwrap && directLeftKind == null && (!isOrderingOp || rightIsNumericOrLit)) {
            (unwrapParenOrGroupExpr(leftOperand) as? Expr.Field)
                ?.let { resolveFieldRenderedType(it, selfTypeName) }
                ?.takeIf { it.endsWith("?") }
                ?.removeSuffix("?")
                ?.let(this::resolveNumericKind)
        } else {
            null
        }
    val leftIsNumericOrLit =
        (directLeftKind ?: leftNullableScalarKind) != null || (unwrapParenOrGroupExpr(leftOperand) as? Expr.Lit)?.lit is Lit.Int
    val rightNullableScalarKind =
        if (allowNullableScalarFieldUnwrap && directRightKind == null && (!isOrderingOp || leftIsNumericOrLit)) {
            (unwrapParenOrGroupExpr(rightOperand) as? Expr.Field)
                ?.let { resolveFieldRenderedType(it, selfTypeName) }
                ?.takeIf { it.endsWith("?") }
                ?.removeSuffix("?")
                ?.let(this::resolveNumericKind)
        } else {
            null
        }
    val leftInferredKind = directLeftKind ?: leftNullableScalarKind
    val rightInferredKind = directRightKind ?: rightNullableScalarKind
    val leftShiftLiteralKind = leftInferredKind ?: savedKind
    val binarySharedKind =
        if (isShiftOp) {
            leftShiftLiteralKind
        } else {
            leftInferredKind ?: rightInferredKind ?: savedKind
        }
    val rawLeftRendered =
        try {
            currentExpectedNumericKind =
                when {
                    isCmpOp || (isEqOp && rightInferredKind != null) -> rightInferredKind
                    isBoolOrCmpOp -> null
                    isShiftOp -> leftShiftLiteralKind
                    else -> binarySharedKind
                }
            if (isBitwiseOp && leftOperand is Expr.Unary && leftOperand.op is UnOp.NotOp) {
                renderBitwiseComplementOperand(leftOperand.expr, indent, selfTypeName)
            } else {
                renderExpr(leftOperand, indent, selfTypeName)
            }
        } finally {
            currentExpectedNumericKind = savedKind
        }
    val rawLeft =
        if (leftNullableScalarKind != null) {
            unwrapNullableScalarFieldOperand(leftOperand, rawLeftRendered, selfTypeName)?.first ?: rawLeftRendered
        } else {
            narrowed(rawLeftRendered, leftOperand, binarySharedKind.takeIf { isBitwiseOp })
        }
    val prevSmartBeforeRhs = currentSmartCastNonNullLocals
    if (expr.op is BinOp.And) {
        extractNullCheckedIdent(rawLeft)?.let { (id, isEqNull) ->
            if (!isEqNull) currentSmartCastNonNullLocals = currentSmartCastNonNullLocals + id
        }
    } else if (expr.op is BinOp.Or) {
        extractNullCheckedIdent(rawLeft)?.let { (id, isEqNull) ->
            if (isEqNull) currentSmartCastNonNullLocals = currentSmartCastNonNullLocals + id
        }
    }
    val rawRightRendered =
        try {
            currentExpectedNumericKind =
                when {
                    isCmpOp || (isEqOp && leftInferredKind != null) -> leftInferredKind
                    isShiftOp -> NumericKind.I32
                    isBoolOrCmpOp -> null
                    else -> binarySharedKind
                }
            if (isBitwiseOp && rightOperand is Expr.Unary && rightOperand.op is UnOp.NotOp) {
                renderBitwiseComplementOperand(rightOperand.expr, indent, selfTypeName)
            } else {
                renderExpr(rightOperand, indent, selfTypeName)
            }
        } finally {
            currentExpectedNumericKind = savedKind
            if (expr.op is BinOp.And || expr.op is BinOp.Or) {
                currentSmartCastNonNullLocals = prevSmartBeforeRhs
            }
        }
    val rawRight =
        if (rightNullableScalarKind != null) {
            unwrapNullableScalarFieldOperand(rightOperand, rawRightRendered, selfTypeName)?.first ?: rawRightRendered
        } else {
            narrowed(rawRightRendered, rightOperand, binarySharedKind.takeIf { isBitwiseOp })
        }
    val isMismatchedExplicitKinds =
        !isShiftOp &&
            leftInferredKind != null &&
            rightInferredKind != null &&
            leftInferredKind != rightInferredKind &&
            (isBitwiseOp || isEqOp || isUnsignedKind(leftInferredKind) || isUnsignedKind(rightInferredKind) || leftInferredKind.isOfC || rightInferredKind.isOfC)
    val targetPairKind =
        if (isMismatchedExplicitKinds) {
            savedKind ?: leftInferredKind
        } else {
            null
        }
    val isArithOp =
        expr.op is BinOp.Add || expr.op is BinOp.Sub || expr.op is BinOp.Mul || expr.op is BinOp.Div || expr.op is BinOp.Rem
    val left =
        if ((isCmpOp || isEqOp || isBitwiseOp || isArithOp) && rightInferredKind != null && isNarrowComparisonLiteralOperand(leftOperand, rightInferredKind)) {
            coerceRenderedNarrowLiteral(leftOperand, rawLeft, rightInferredKind)
        } else if (targetPairKind != null && leftInferredKind != targetPairKind) {
            coerceRenderedNumericExpr(leftOperand, rawLeft, targetPairKind)
        } else {
            rawLeft
        }
    val isPlainIntLitRight =
        (unwrapParenOrGroupExpr(rightOperand) as? Expr.Lit)?.let {
            (it.lit as? Lit.Int)?.value?.suffix()?.isEmpty() == true
        } == true
    val isDefaultIntLocalRight =
        (unwrapParenOrGroupExpr(rightOperand) as? Expr.Path)
            ?.takeIf { it.qself == null && it.path.segments.len() == 1 }
            ?.path
            ?.segments
            ?.first()
            ?.ident
            ?.toString()
            ?.removePrefix("r#")
            ?.let { rustIdentToKotlin(it) in currentDefaultPrimitiveLitLocals } == true
    val isNonZeroDivOrRemRhs =
        (expr.op is BinOp.Div || expr.op is BinOp.Rem) &&
            inferExprRenderedType(rightOperand, selfTypeName)?.removeSuffix("?")?.trim()?.headKotlinTypePath() == "NonZero"
    val right =
        if (isNonZeroDivOrRemRhs && !rawRight.endsWith(".get()")) {
            val recv = if (isAtomicPostfixReceiver(rightOperand, rawRight)) rawRight else "($rawRight)"
            "$recv.get()"
        } else if (isShiftOp && !isPlainIntLitRight && !isDefaultIntLocalRight && rightInferredKind != NumericKind.I32 && !rawRight.endsWith(".toInt()")) {
            val recv = if (isAtomicPostfixReceiver(rightOperand, rawRight)) rawRight else "($rawRight)"
            "$recv.toInt()"
        } else if ((isCmpOp || isEqOp || isBitwiseOp || isArithOp) && leftInferredKind != null && isNarrowComparisonLiteralOperand(rightOperand, leftInferredKind)) {
            coerceRenderedNarrowLiteral(rightOperand, rawRight, leftInferredKind)
        } else if (targetPairKind != null && rightInferredKind != targetPairKind) {
            coerceRenderedNumericExpr(rightOperand, rawRight, targetPairKind)
        } else if (isEqOp || isShiftOp) {
            rawRight
        } else {
            asRightOperand(rightOperand, rawRight, leftInferredKind)
        }
    val compoundBitOp = compoundBitwiseKotlinOp(expr.op)
    val effLeftKind =
        leftInferredKind
            ?: if (left == "this") selfTypeName?.let(this::resolveNumericKind) else null
    val narrowShiftOrBitwise =
        when {
            isShiftOp -> narrowWidenAndNarrowMethods(binarySharedKind, allowUnsigned = true)
            isBitwiseOp -> narrowWidenAndNarrowMethods(binarySharedKind, allowUnsigned = false)
            else -> null
        }
    return if (compoundBitOp != null) {
        val safeRight = if (expr.right is Expr.Binary || expr.right is Expr.Cast) "($right)" else right
        val rhsLeft = left.replace("!!.", ".")
        val narrowAssign =
            if (expr.op is BinOp.ShlAssign || expr.op is BinOp.ShrAssign) {
                narrowWidenAndNarrowMethods(effLeftKind, allowUnsigned = true)
            } else {
                null
            }
        val rhsBitExpr =
            if (narrowAssign != null) {
                "(($rhsLeft).${narrowAssign.first} $compoundBitOp $safeRight).${narrowAssign.second}"
            } else {
                "$rhsLeft $compoundBitOp $safeRight"
            }
        val selfAssignMethod =
            if (left == "this") {
                resolveSelfCompoundAssignMethodName(expr.op, selfTypeName)
            } else {
                null
            }
        if (left == "this" && selfAssignMethod != null) {
            "this.$selfAssignMethod($right)"
        } else if (left == "this") {
            recordExperimentalBitwiseOpIfNeeded(compoundBitOp, effLeftKind, rightInferredKind, selfTypeName = selfTypeName, operandExpr = leftOperand)
            "($rhsBitExpr).let {}"
        } else {
            recordExperimentalBitwiseOpIfNeeded(compoundBitOp, effLeftKind, rightInferredKind, selfTypeName = selfTypeName, operandExpr = leftOperand)
            "$left = $rhsBitExpr"
        }
    } else if (narrowShiftOrBitwise != null) {
        val op = renderBinOp(expr.op)
        val lAtom = atomicRecvExpr(leftOperand, left)
        val rAtom = atomicRecvExpr(rightOperand, right)
        val rExpr = if (isShiftOp) rAtom else "$rAtom.toInt()"
        "($lAtom.${narrowShiftOrBitwise.first} $op $rExpr).${narrowShiftOrBitwise.second}"
    } else if (isEqOp &&
        (
            comparedType(leftOperand, left, selfTypeName)?.let { isPrimitiveArrayRenderedType(it) } == true ||
                comparedType(rightOperand, right, selfTypeName)?.let { isPrimitiveArrayRenderedType(it) } == true
        )
    ) {
        val lAtom = if (isAtomicPostfixReceiver(leftOperand, left)) left else "($left)"
        val types = comparedType(leftOperand, left, selfTypeName) to comparedType(rightOperand, right, selfTypeName)
        val isMixed = listOf(types.first, types.second).any { it?.let(::isPrimitiveArrayRenderedType) != true }
        renderSequenceEquality(leftOperand to left, types.first, rightOperand to right, types.second, expr.op is BinOp.Ne).takeIf { isMixed }
            ?: if (expr.op is BinOp.Eq) "$lAtom.contentEquals($right)" else "!$lAtom.contentEquals($right)"
    } else if (inTraitDefaultMethodBody &&
        (expr.op is BinOp.Lt || expr.op is BinOp.Le || expr.op is BinOp.Gt || expr.op is BinOp.Ge) &&
        currentTraitMethodExtraAssocBounds.isNotEmpty() &&
        run {
            val lClean = inferExprRenderedType(leftOperand, selfTypeName)?.removeSuffix("?")?.trim()
            lClean != null &&
                currentTraitMethodExtraAssocBounds[lClean].orEmpty().any { it.first == "PartialOrd" }
        }
    ) {
        val lClean = inferExprRenderedType(leftOperand, selfTypeName)!!.removeSuffix("?").trim()
        val partialOrdTarget = currentTraitMethodExtraAssocBounds.getValue(lClean).first { it.first == "PartialOrd" }.second
        currentTraitDefaultMethodNeedsUncheckedCastSuppress = true
        val cmpMethod =
            when (expr.op) {
                is BinOp.Lt -> "lt"
                is BinOp.Le -> "le"
                is BinOp.Gt -> "gt"
                is BinOp.Ge -> "ge"
                else -> "le"
            }
        "($left as $partialOrdTarget).$cmpMethod($right)"
    } else if ("core" in headerContext.crateNamespaces &&
        (expr.op is BinOp.Lt || expr.op is BinOp.Le || expr.op is BinOp.Gt || expr.op is BinOp.Ge) &&
        run {
            val lBase = inferExprRenderedType(leftOperand, selfTypeName)?.simpleKotlinTypeName()
            val rBase = inferExprRenderedType(rightOperand, selfTypeName)?.simpleKotlinTypeName()
            lBase == "Wrapping" ||
                rBase == "Wrapping" ||
                (
                    leftInferredKind == null &&
                        rightInferredKind == null &&
                        (
                            lBase in activeTypeParamNames ||
                                rBase in activeTypeParamNames ||
                                left.contains("<*>") ||
                                right.contains("<*>")
                        )
                )
        }
    ) {
        registerCoreMemberImport("mem", "kmCompareValues")
        val op = renderBinOp(expr.op)
        "(kmCompareValues($left, $right) $op 0)"
    } else if (left == "this" && isCompoundAssignOp(expr.op)) {
        val selfAssignMethod = resolveSelfCompoundAssignMethodName(expr.op, selfTypeName)
        if (selfAssignMethod != null) {
            "this.$selfAssignMethod($right)"
        } else {
            val op = renderBinOp(expr.op).removeSuffix("=")
            "($left $op $right).let {}"
        }
    } else {
        val op = renderBinOp(expr.op)
        if (isBitwiseOp && !isShiftOp) {
            recordExperimentalBitwiseOpIfNeeded(op, leftInferredKind, rightInferredKind, selfTypeName = selfTypeName, operandExpr = leftOperand)
        }
        val rawArith =
            if (isEqOp) {
                val eqLeft = rewriteEmptyListEqualitySide(left, inferExprRenderedType(rightOperand, selfTypeName))
                val eqRightRaw = rewriteEmptyListEqualitySide(right, inferExprRenderedType(leftOperand, selfTypeName))
                val eqRight =
                    if ((eqRightRaw.startsWith("ControlFlow.Continue(") || eqRightRaw.startsWith("ControlFlow.Break(")) &&
                        !eqRightRaw.substringBefore('(').contains('<')
                    ) {
                        val cfArgs =
                            inferExprRenderedType(leftOperand, selfTypeName)
                                ?.asKotlinRenderedType()
                                ?.pairArgsOf("ControlFlow")
                                ?: Regex("""ControlFlow\.fromOutput<([^,<>]+),\s*([^<>]+)>""")
                                    .find(eqLeft)
                                    ?.let { it.groupValues[1].trim() to it.groupValues[2].trim() }
                        if (cfArgs != null && cfArgs.first != "*" && cfArgs.second != "*") {
                            val ctorHead = eqRightRaw.substringBefore('(')
                            val ctorArgs = eqRightRaw.substringAfter('(')
                            "$ctorHead<${cfArgs.first}, ${cfArgs.second}>($ctorArgs"
                        } else {
                            eqRightRaw
                        }
                    } else {
                        eqRightRaw
                    }
                val types = comparedType(leftOperand, eqLeft, selfTypeName) to comparedType(rightOperand, eqRight, selfTypeName)
                renderSequenceEquality(leftOperand to eqLeft, types.first, rightOperand to eqRight, types.second, expr.op is BinOp.Ne)
                    ?: renderNullLiteralEqualityFold(eqLeft, eqRight, negate = expr.op is BinOp.Ne)
                    ?: if (headerContext.isBatchCrateOutput && eqRight.contains('\n')) {
                        "$eqLeft $op\n$indent    ${eqRight.replace("\n", "\n    ")}"
                    } else {
                        "$eqLeft $op $eqRight"
                    }
            } else if (headerContext.isBatchCrateOutput && right.contains('\n')) {
                if (left.contains('\n') && (expr.op is BinOp.And || expr.op is BinOp.Or)) {
                    "$left $op\n$indent$right"
                } else {
                    "$left $op\n$indent    ${right.replace("\n", "\n    ")}"
                }
            } else {
                narrowedAssignment(expr.op, leftOperand, left, right, leftInferredKind) ?: "$left $op $right"
            }
        val isPlainNarrowArithOp =
            expr.op is BinOp.Add ||
                expr.op is BinOp.Sub ||
                expr.op is BinOp.Mul ||
                expr.op is BinOp.Div ||
                expr.op is BinOp.Rem
        val operandKind =
            when {
                isNarrowComparisonLiteralOperand(leftOperand, rightInferredKind ?: NumericKind.I32) -> rightInferredKind
                isNarrowComparisonLiteralOperand(rightOperand, leftInferredKind ?: NumericKind.I32) -> leftInferredKind
                else -> leftInferredKind.takeIf { it == rightInferredKind }
            }
        val narrowCast =
            if (isPlainNarrowArithOp &&
                operandKind != null &&
                (currentExpectedNumericKind == null || currentExpectedNumericKind == operandKind)
            ) {
                when (operandKind) {
                    NumericKind.U8 -> "toUByte()"
                    NumericKind.U16 -> "toUShort()"
                    NumericKind.I8 -> "toByte()"
                    NumericKind.I16 -> "toShort()"
                    else -> null
                }
            } else {
                null
            }
        if (narrowCast != null) "($rawArith).$narrowCast" else rawArith
    }
}

internal fun KotlinJ2KEmitter.renderExprUnary(expr: Expr.Unary, indent: String, selfTypeName: String?): String {
    tryRenderWrappingUnary(expr, indent, selfTypeName)?.let { return it }
    return when (expr.op) {
        is UnOp.NotOp -> {
            val innerRenderedTy = inferExprRenderedType(expr.expr, selfTypeName)?.removeSuffix("?")?.trim()
            if (innerRenderedTy != "Boolean" &&
                (isKnownIntegerBitmaskExpr(expr.expr) || inferExprNumericKind(expr.expr, selfTypeName)?.isIntegerNumericKind() == true)
            ) {
                renderBitwiseComplementOperand(expr.expr, indent, selfTypeName)
            } else {
                val savedKind = currentExpectedNumericKind
                currentExpectedNumericKind = null
                try {
                    "!${renderExpr(expr.expr, indent, selfTypeName)}"
                } finally {
                    currentExpectedNumericKind = savedKind
                }
            }
        }
        is UnOp.Neg -> {
            val savedKind = currentExpectedNumericKind
            if (savedKind == NumericKind.U8 ||
                savedKind == NumericKind.U16 ||
                savedKind == NumericKind.U32 ||
                savedKind == NumericKind.U64 ||
                savedKind == NumericKind.U128 ||
                savedKind == NumericKind.I8 ||
                savedKind == NumericKind.I16
            ) {
                currentExpectedNumericKind = null
            }
            try {
                val inner = renderExpr(expr.expr, indent, selfTypeName)
                when {
                    inner.endsWith(".toByte()") &&
                        inner.removeSuffix(".toByte()").let { digits ->
                            digits.isNotEmpty() && !digits.startsWith("-") && digits.all { it.isDigit() || it == '_' || it in "xXaAbBcCdDeEfF" }
                        } -> "(-${inner.removeSuffix(".toByte()")}).toByte()"
                    inner.endsWith(".toShort()") &&
                        inner.removeSuffix(".toShort()").let { digits ->
                            digits.isNotEmpty() && !digits.startsWith("-") && digits.all { it.isDigit() || it == '_' || it in "xXaAbBcCdDeEfF" }
                        } -> "(-${inner.removeSuffix(".toShort()")}).toShort()"
                    else -> "-$inner"
                }
            } finally {
                currentExpectedNumericKind = savedKind
            }
        }
        is UnOp.Deref -> {
            renderUnOpDerefPointerPunning(expr, indent, selfTypeName)?.let { return it }
            val inner = expr.expr
            when (classifyDerefPlaceKind(inner, selfTypeName, includeRefCellGuard = true)) {
                DerefPlaceKind.RAW_POINTER -> {
                    val isUntypedPtrCastCall =
                        (unwrapParenOrGroupExpr(inner) as? Expr.MethodCall)
                            ?.let { mc -> mc.method.cleanIdent() in setOf("cast", "cast_mut", "cast_const") && mc.turbofish == null } == true
                    val expectedCastPointee =
                        if (!headerContext.rawAbiMode && isUntypedPtrCastCall) {
                            (currentExpectedParseTargetType ?: currentEnclosingReturnRenderedType)
                                ?.removeSuffix("?")
                                ?.trim()
                                ?.takeIf {
                                    it.isNotEmpty() &&
                                        it.simpleKotlinTypeName() !in setOf("MutPtr", "ConstPtr", "NonNull", "Unit", "Nothing", "Any") &&
                                        !hasOutOfScopeTypeNames(it)
                                }
                        } else {
                            null
                        }
                    val pointeeLayout = resolveRawPointerPointeeLayout(inner, selfTypeName)
                    val ptrRendered = renderExpr(inner, indent, selfTypeName)
                    if (expectedCastPointee != null && pointeeLayout.startsWith("NativeHandleTypeLayout<")) {
                        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.rustDerefPtr")
                        return "rustDerefPtr<$expectedCastPointee>($ptrRendered)"
                    }
                    if (!headerContext.rawAbiMode &&
                        pointeeLayout.startsWith("NativeHandleTypeLayout<") &&
                        pointeeLayout.endsWith(">()")
                    ) {
                        var pointeeTy =
                            pointeeLayout
                                .removePrefix("NativeHandleTypeLayout<")
                                .removeSuffix(">()")
                                .trim()
                        if (pointeeTy in setOf("List<Any>", "List<Any?>")) {
                            var castCursor: Expr = unwrapParenOrGroupExpr(inner)
                            val outerCastPtr = (castCursor as? Expr.Cast)?.ty?.let(::unwrapSynType) as? SynType.Ptr
                            val outerArr = outerCastPtr?.elem?.let(::unwrapSynType) as? SynType.Array
                            if (outerArr != null && unwrapSynType(outerArr.elem) is SynType.Infer) {
                                while (castCursor is Expr.Cast) {
                                    castCursor = unwrapParenOrGroupExpr(castCursor.expr)
                                }
                                val srcTy = inferExprRenderedType(castCursor, selfTypeName)?.removeSuffix("?")?.trim()
                                val srcElem = srcTy?.let { extractIndexedElementRenderedType(it, selfTypeName) }?.trim()
                                if (!srcElem.isNullOrEmpty() && srcElem !in setOf("Any", "Any?", "*")) {
                                    pointeeTy = "List<$srcElem>"
                                }
                            }
                        }
                        if (pointeeTy.isNotEmpty() &&
                            pointeeTy !in setOf("*", "Any", "Any?", "Unit", "Nothing") &&
                            resolveNumericKind(pointeeTy) == null
                        ) {
                            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.rustDerefPtr")
                            return "rustDerefPtr<$pointeeTy>($ptrRendered)"
                        }
                    }
                    return "($pointeeLayout).readNative(($ptrRendered).rawAddress)"
                }
                DerefPlaceKind.MUTABLE_REFERENCE -> return "(${renderExpr(inner, indent, selfTypeName)}).read()"
                DerefPlaceKind.MUTABLE_PLACE -> return "(${renderExpr(inner, indent, selfTypeName)}).get()"
                DerefPlaceKind.REF_CELL_GUARD -> return "(${renderExpr(inner, indent, selfTypeName)}).value"
                null -> Unit
            }
            fun extractCastTarget(ptrCallExpr: Expr): String? {
                val unwrapped = unwrapParenOrGroupExpr(ptrCallExpr) as? Expr.MethodCall ?: return null
                val method = unwrapped.method.toString().removePrefix("r#")
                val castCall =
                    when {
                        method in setOf("as_ptr", "as_mut_ptr") && unwrapped.args.isEmpty() ->
                            unwrapParenOrGroupExpr(unwrapped.receiver) as? Expr.MethodCall
                        else -> unwrapped
                    } ?: return null
                if (castCall.method.toString().removePrefix("r#") != "cast") return null
                val typeArg =
                    castCall.turbofish
                        ?.args
                        ?.toList()
                        ?.filterIsInstance<GenericArgument.TypeArg>()
                        ?.singleOrNull()
                        ?.type
                        ?: return null
                return renderType(typeArg, selfTypeName).removeSuffix("?").trim().takeIf { it.isNotEmpty() }
            }
            fun isOpaqueDerefTarget(ty: String): Boolean {
                val head = ty.headKotlinTypePath().substringAfterLast('.')
                return head.isNotEmpty() &&
                    head !in
                    setOf(
                        "Unit",
                        "Any",
                        "Nothing",
                        "MutPtr",
                        "ConstPtr",
                        "NonNull",
                        "String",
                        "CharSequence",
                        "Result",
                        "RustResult",
                        "Option",
                        "RustOption",
                        "ErrorData",
                        "Pair",
                        "Triple",
                        "List",
                        "MutableList",
                    ) &&
                    ty !in KOTLIN_JVM_VALUE_TYPES &&
                    resolveNumericKind(ty) == null &&
                    mutableReferencePointeeType(ty) == null &&
                    ty !in activeTypeParamNames
            }
            val castTarget = if (!headerContext.rawAbiMode) extractCastTarget(inner) else null
            val sourcePtrElem =
                if (!headerContext.rawAbiMode && castTarget == null) {
                    (sourceInitializerType(inner) as? SynType.Ptr)?.let { ptrSyn ->
                        val rawElem = renderType(ptrSyn.elem, selfTypeName).removeSuffix("?").trim()
                        val elemRendered =
                            if (ptrSyn.mutability is PointerMutability.Mut && rawElem.startsWith("List<")) {
                                "MutableList<${rawElem.removePrefix("List<")}"
                            } else {
                                rawElem
                            }
                        elemRendered.takeIf { isOpaqueDerefTarget(it) || it in activeTypeParamNames }
                    }
                } else {
                    null
                }
            if (!headerContext.rawAbiMode &&
                (
                    inferExprRenderedType(inner, selfTypeName)?.removeSuffix("?")?.simpleKotlinTypeName() in setOf("MutPtr", "ConstPtr") ||
                        castTarget != null ||
                        sourcePtrElem != null
                )
            ) {
                val targetFromExpected = (currentExpectedParseTargetType ?: currentEnclosingReturnRenderedType)?.removeSuffix("?")?.trim()
                if (targetFromExpected?.simpleKotlinTypeName() == "NonNull") {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.nonnull.NonNull")
                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.PrimitiveLayouts")
                    val ptrExpr = renderExpr(inner, indent, selfTypeName)
                    return "NonNull.newUnchecked(PrimitiveLayouts.mutPtrLayout(${activeCfgProfile.pointerWidth}L).readNative(($ptrExpr).rawAddress))"
                }
                val expectedOpaqueTarget = targetFromExpected?.takeIf(::isOpaqueDerefTarget)
                val innerSimplePtr = inferExprRenderedType(inner, selfTypeName)?.removeSuffix("?")?.simpleKotlinTypeName()
                val expectedTypeParamTarget =
                    targetFromExpected?.takeIf {
                        it in activeTypeParamNames &&
                            (innerSimplePtr == "ConstPtr" || innerSimplePtr == "MutPtr") &&
                            rawPointerPointeeType(inferExprRenderedType(inner, selfTypeName)) == null
                    }
                val isUntypedPtrCastCall =
                    (unwrapParenOrGroupExpr(inner) as? Expr.MethodCall)
                        ?.let { mc -> mc.method.cleanIdent() in setOf("cast", "cast_mut", "cast_const") && mc.turbofish == null } == true
                val expectedCastTarget =
                    if (isUntypedPtrCastCall) {
                        targetFromExpected?.takeIf {
                            it.isNotEmpty() &&
                                it.simpleKotlinTypeName() !in setOf("MutPtr", "ConstPtr", "NonNull", "Unit", "Nothing", "Any") &&
                                !hasOutOfScopeTypeNames(it)
                        }
                    } else {
                        null
                    }
                val derefTarget = expectedCastTarget ?: castTarget ?: sourcePtrElem ?: expectedOpaqueTarget ?: expectedTypeParamTarget
                if (derefTarget != null) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.rustDerefPtr")
                    return "rustDerefPtr<$derefTarget>(${renderExpr(inner, indent, selfTypeName)})"
                }
            }
            borrowedPlaceLocalName(inner)?.let { return it }
            renderBorrowedPlace(inner, indent, selfTypeName)?.let { return it }
            if (inner is Expr.Path &&
                inner.qself == null &&
                inner.path.isIdent("self") &&
                selfTypeName != null
            ) {
                val baseSelf = selfTypeName.headKotlinTypePath()
                if (currentEnclosingFunctionName == "clone") {
                    val fields = inspector.structFieldNamesByType[baseSelf]
                    if (fields != null) {
                        return "$baseSelf(${fields.joinToString(", ") { "this.$it" }})"
                    }
                } else if (currentReceiverIsSharedBorrow &&
                    currentEnclosingReturnSynType != null &&
                    currentEnclosingReturnSynType !is SynType.Reference &&
                    currentEnclosingReturnSynType !is SynType.Ptr &&
                    currentEnclosingReturnRenderedType == selfTypeName &&
                    baseSelf.substringAfterLast('.').let { selfSimple ->
                        selfSimple !in inspector.declaredTypeNames &&
                            selfSimple !in KOTLIN_JVM_VALUE_TYPES &&
                            selfSimple != "String"
                    }
                ) {
                    return "this.clone()"
                }
            }
            val renderedInner = renderExpr(inner, indent, selfTypeName)
            val guardInnerTy = inferExprRenderedType(inner, selfTypeName)?.removeSuffix("?")?.trim()
            if (guardInnerTy != null &&
                guardInnerTy.headKotlinTypePath() in STDLIB_SINGLE_ARG_DEREF_GUARDS &&
                guardInnerTy.headKotlinTypePath() !in inspector.declaredTypeNames
            ) {
                return if (renderedInner.endsWith(".deref()")) {
                    renderedInner
                } else if (isAtomicPostfixReceiver(inner, renderedInner)) {
                    "$renderedInner.deref()"
                } else {
                    "($renderedInner).deref()"
                }
            }
            val innerUnwrapped = unwrapParenOrGroupExpr(inner)
            if (innerUnwrapped is Expr.Unary && innerUnwrapped.op is UnOp.Deref) {
                val operandExpr = innerUnwrapped.expr
                val derefOperandTy = inferExprRenderedType(operandExpr, selfTypeName)?.removeSuffix("?")?.trim()
                if (derefOperandTy != null && isRenderedRustOwnedString(derefOperandTy) && !renderedInner.endsWith(".asStr()")) {
                    return if (isAtomicPostfixReceiver(inner, renderedInner)) "$renderedInner.asStr()" else "($renderedInner).asStr()"
                }
                val firstHop = derefOperandTy?.let { resolveDirectDerefTarget(it) }
                if (firstHop != null && rustManuallyDropPayload(derefOperandTy) == null) {
                    registerCompanionExtensionImportIfNeeded("${derefOperandTy.headKotlinTypePath()}.deref")
                }
                val secondHop = firstHop?.let { resolveDirectDerefTarget(it) }
                if (!isRustReferenceValueExpr(operandExpr, selfTypeName) &&
                    firstHop != null &&
                    secondHop != null &&
                    !renderedInner.endsWith(".deref()")
                ) {
                    registerCompanionExtensionImportIfNeeded("${firstHop.headKotlinTypePath()}.deref")
                    return if (isAtomicPostfixReceiver(inner, renderedInner)) {
                        "$renderedInner.deref().deref()"
                    } else {
                        "($renderedInner).deref().deref()"
                    }
                }
                val derefInnerTy = inferExprRenderedType(innerUnwrapped, selfTypeName)?.removeSuffix("?")?.trim()
                if (derefInnerTy != null && resolveDirectDerefTarget(derefInnerTy) != null && !renderedInner.endsWith(".deref()")) {
                    registerCompanionExtensionImportIfNeeded("${derefInnerTy.headKotlinTypePath()}.deref")
                    return if (isAtomicPostfixReceiver(inner, renderedInner)) "$renderedInner.deref()" else "($renderedInner).deref()"
                }
            }
            if (guardInnerTy != null &&
                isRenderedRustOwnedString(guardInnerTy) &&
                !isRustReferenceValueExpr(inner, selfTypeName) &&
                !renderedInner.endsWith(".asStr()")
            ) {
                return if (isAtomicPostfixReceiver(inner, renderedInner)) "$renderedInner.asStr()" else "($renderedInner).asStr()"
            }
            if (guardInnerTy != null && resolveDirectDerefTarget(guardInnerTy) != null && !renderedInner.endsWith(".deref()")) {
                registerCompanionExtensionImportIfNeeded("${guardInnerTy.headKotlinTypePath()}.deref")
            }
            if (renderedInner in currentNullableLocals ||
                renderedInner.endsWith("?)") ||
                renderedInner.endsWith("?))") ||
                (innerUnwrapped is Expr.Cast && renderType(innerUnwrapped.ty, selfTypeName).endsWith("?")) ||
                inferExprRenderedType(innerUnwrapped, selfTypeName)?.endsWith("?") == true
            ) {
                markNonNullChecked(inner, renderedInner, wrapNonAtomic = false)
            } else {
                renderedInner
            }
        }
    }
}

internal fun KotlinJ2KEmitter.readsRawPointerBorrowAsValue(): Boolean {
    val expected = (currentExpectedParseTargetType ?: currentEnclosingReturnRenderedType)?.removeSuffix("?")?.trim() ?: return false
    return expected in PRIMITIVE_ARRAY_TYPES || expected in activeTypeParamNames
}

/** `vec.set(i, value)` where [place] is `vec[i]`, the form in which a `Vec` is written. */
internal fun KotlinJ2KEmitter.renderVecElementWrite(
    place: Expr,
    value: String,
    indent: String,
    selfTypeName: String?,
): String? {
    val element = (unwrapParenOrGroupExpr(place) as? Expr.Index)?.takeIf { it.index !is Expr.Range } ?: return null
    val vec = renderExpr(element.expr, indent, selfTypeName)
    if (!isMutableVecExpr(element.expr, vec, selfTypeName)) return null
    return "${atomicRecvExpr(element.expr, vec)}.set(${renderVecIndex(element.index, indent, selfTypeName)}, $value)"
}

/**
 * The type of `&mut text.lines()`, or null where [expr] borrows no iterator that Kotlin has as a list. Whoever takes from a
 * borrowed iterator leaves the rest to the next one, so it is the list's iterator and not the list.
 */
internal fun KotlinJ2KEmitter.borrowedIteratorType(expr: Expr.Reference, selfTypeName: String?): String? {
    val call = unwrapParenOrGroupExpr(expr.expr) as? Expr.MethodCall ?: return null
    if (expr.mutability == null || call.method.cleanIdent() !in TEXT_ITERATORS) return null
    val text = inferExprRenderedType(call.receiver, selfTypeName)
    return if (text == "String" || isRenderedRustOwnedString(text)) "Iterator<String>" else null
}

private val TEXT_ITERATORS = setOf("lines", "split", "rsplit", "splitn", "split_whitespace")

internal fun KotlinJ2KEmitter.renderExprReference(expr: Expr.Reference, indent: String, selfTypeName: String?): String {
    return if (expr.mutability == null || headerContext.rawAbiMode) {
        renderExpr(expr.expr, indent, selfTypeName)
    } else {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val place = unwrapParenOrGroupExpr(expr.expr)
        if (borrowedIteratorType(expr, selfTypeName) != null) return "${renderExpr(place, indent, selfTypeName)}.iterator()"
        if (place is Expr.Array || place is Expr.Repeat) {
            val prevTarget = currentExpectedParseTargetType
            val cleanPrev = prevTarget?.removeSuffix("?")?.trim()
            val mutTarget =
                when {
                    cleanPrev == null -> "MutableList<*>"
                    cleanPrev.startsWith("List<") -> "MutableList<${cleanPrev.removePrefix("List<")}"
                    else -> prevTarget
                }
            currentExpectedParseTargetType = mutTarget
            return try {
                renderExpr(place, indent, selfTypeName)
            } finally {
                currentExpectedParseTargetType = prevTarget
            }
        }
        if (place is Expr.Index) {
            val rangeExpr = unwrapParenOrGroupExpr(place.index) as? Expr.Range
            if (rangeExpr != null) {
                val indexedExpr = unwrapParenOrGroupExpr(place.expr)
                if (indexedExpr is Expr.Array && indexedExpr.elems.isEmpty() && rangeExpr.start == null && rangeExpr.end == null) {
                    if (!headerContext.rawAbiMode) {
                        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.SliceMut")
                        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.PrimitiveLayouts")
                        return "SliceMut.emptyMut(PrimitiveLayouts.U8)"
                    }
                    return "mutableListOf()"
                }
                val base = renderExpr(place.expr, indent, selfTypeName)
                val baseTy = inferExprRenderedType(place.expr, selfTypeName)?.removeSuffix("?")?.trim()
                val baseSimple = baseTy?.headKotlinTypePath()?.simpleKotlinTypeName()
                if (!headerContext.rawAbiMode && baseSimple in setOf("SliceMut", "RustArray")) {
                    val baseAtom = if (isAtomicPostfixReceiver(place.expr, base)) base else "($base)"
                    return if (rangeExpr.start == null && rangeExpr.end == null) {
                        "$baseAtom.asMutSlice()"
                    } else {
                        "$baseAtom.sliceMut(${renderUsizeRangeObject(rangeExpr, indent, selfTypeName)})"
                    }
                }
                if (isMutableVecExpr(place.expr, base, selfTypeName)) {
                    val baseAtom = if (isAtomicPostfixReceiver(place.expr, base)) base else "($base)"
                    if (!headerContext.rawAbiMode) {
                        return if (rangeExpr.start == null && rangeExpr.end == null) {
                            "$baseAtom.asSliceMut()"
                        } else {
                            "$baseAtom.asSliceMut().sliceMut(${renderUsizeRangeObject(rangeExpr, indent, selfTypeName)})"
                        }
                    }
                    val start = rangeExpr.start?.let { renderKotlinBound(it, indent, selfTypeName) }
                    val end = rangeExpr.end?.let { renderKotlinBound(it, indent, selfTypeName) }
                    val elem =
                        baseTy
                            ?.asKotlinRenderedType()
                            ?.takeIf { it.simpleName == "Vec" }
                            ?.typeArgs
                            ?.firstOrNull() ?: inferredVecElement(place.expr, selfTypeName)
                    val whole = elem?.let { renderVecView(base, it) } ?: "$baseAtom.asSlice()"
                    if (start == null && end == null) {
                        return whole
                    }
                    val fromIdx = start ?: "0"
                    val toIdx =
                        when {
                            end == null -> {
                                recordMemberResolvedCoreExt("len")
                                "$baseAtom.len().toIndex()"
                            }
                            rangeExpr.limits is RangeLimits.Closed -> "($end + 1)"
                            else -> end
                        }
                    return "$whole.subList($fromIdx, $toIdx)"
                }
                val arrayView = renderLiveArrayView(base, baseTy)
                if (arrayView != null) {
                    if (rangeExpr.start == null && rangeExpr.end == null) return arrayView
                    val fromIdx = rangeExpr.start?.let { renderKotlinBound(it, indent, selfTypeName) } ?: "0"
                    val end = rangeExpr.end?.let { renderKotlinBound(it, indent, selfTypeName) }
                    val baseAtom = if (isAtomicPostfixReceiver(place.expr, base)) base else "($base)"
                    val toIdx =
                        when {
                            end == null -> "$baseAtom.size"
                            rangeExpr.limits is RangeLimits.Closed -> "($end + 1)"
                            else -> end
                        }
                    return "$arrayView.subList($fromIdx, $toIdx)"
                }
                if (base in currentMutableListLocals ||
                    baseTy?.startsWith("MutableList<") == true ||
                    baseTy?.startsWith("ArrayList<") == true
                ) {
                    val start = rangeExpr.start?.let { renderKotlinBound(it, indent, selfTypeName) }
                    val end = rangeExpr.end?.let { renderKotlinBound(it, indent, selfTypeName) }
                    if (start == null && end == null) {
                        return base
                    }
                    val baseAtom = if (isAtomicPostfixReceiver(place.expr, base)) base else "($base)"
                    val fromIdx = start ?: "0"
                    val toIdx =
                        when {
                            end == null -> "$baseAtom.size"
                            rangeExpr.limits is RangeLimits.Closed -> "($end + 1)"
                            else -> end
                        }
                    return "$baseAtom.subList($fromIdx, $toIdx)"
                }
            }
        }
        val local = extractSingleSegmentLocalKotlinName(place)
        local?.let { currentAddressableLocals[it] }?.let { storage ->
            return when {
                local in currentAddressableArrayElementTypes ->
                    if (expr.mutability != null) storage else "$storage.asSliceRef()"
                expr.mutability != null -> storage
                else -> "$storage.asRef()"
            }
        }
        val deref = place as? Expr.Unary
        if (deref?.op is UnOp.Deref) {
            resolveSlicePointerAliasDeref(deref.expr, coreNs)?.let { return it }
            val outerCast = unwrapParenOrGroupExpr(deref.expr) as? Expr.Cast
            val castPtrElem =
                outerCast?.let { (unwrapSynType(it.ty) as? SynType.Ptr)?.elem?.let(::unwrapSynType) as? SynType.Slice }
            val castSliceElemPath = (castPtrElem?.elem?.let(::unwrapSynType) as? SynType.Path)?.path?.lastIdentText()
            if (outerCast != null && castSliceElemPath == "MaybeUninit") {
                var rootExpr: Expr = outerCast
                while (rootExpr is Expr.Cast) {
                    rootExpr = unwrapParenOrGroupExpr(rootExpr.expr)
                }
                val rootRenderedTy = inferExprRenderedType(rootExpr, selfTypeName)?.removeSuffix("?")?.trim()
                if (rootRenderedTy?.startsWith("MutableList<") == true || rootRenderedTy?.startsWith("List<") == true) {
                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.maybeuninit.sliceAsMaybeUninitMut")
                    return "sliceAsMaybeUninitMut(${renderExpr(rootExpr, indent, selfTypeName)})"
                }
            }
            val sourceType = inferExprRenderedType(deref.expr, selfTypeName)
            val source = renderExpr(deref.expr, indent, selfTypeName)
            when {
                mutableReferencePointeeType(sourceType) != null -> source
                rawPointerPointeeType(sourceType) != null -> {
                    val pointeeLayout = resolveRawPointerPointeeLayout(deref.expr, selfTypeName)
                    val layoutPointeeTy =
                        if (pointeeLayout.startsWith("NativeHandleTypeLayout<") && pointeeLayout.endsWith(">()")) {
                            pointeeLayout.removePrefix("NativeHandleTypeLayout<").removeSuffix(">()").trim()
                        } else {
                            null
                        }
                    val isUntypedPtrCastCall =
                        (unwrapParenOrGroupExpr(deref.expr) as? Expr.MethodCall)
                            ?.let { mc -> mc.method.cleanIdent() in setOf("cast", "cast_mut", "cast_const") && mc.turbofish == null } == true
                    val expectedRet = (currentExpectedParseTargetType ?: currentEnclosingReturnRenderedType)?.removeSuffix("?")?.trim()
                    val expectedCastPointee =
                        if (isUntypedPtrCastCall) {
                            expectedRet?.takeIf {
                                it.isNotEmpty() &&
                                    it.simpleKotlinTypeName() !in setOf("MutPtr", "ConstPtr", "NonNull", "Unit", "Nothing", "Any") &&
                                    !hasOutOfScopeTypeNames(it)
                            }
                        } else {
                            null
                        }
                    val rawPointeeTy =
                        expectedCastPointee
                            ?: layoutPointeeTy?.takeIf { it.isNotEmpty() && it !in setOf("*", "Any", "Any?") }
                            ?: rawPointerPointeeType(sourceType)!!.trim().takeIf { it.isNotEmpty() && it !in setOf("*", "Any", "Any?") }
                            ?: currentExpectedParseTargetType?.removeSuffix("?")?.trim()?.takeIf { it.isNotEmpty() && it !in setOf("*", "Any", "Any?") }
                            ?: rawPointerPointeeType(sourceType)!!.trim()
                    val pointeeTy =
                        if ((expr.mutability != null || sourceType?.headKotlinTypePath() == "MutPtr") && rawPointeeTy.startsWith("List<")) {
                            "MutableList<${rawPointeeTy.removePrefix("List<")}"
                        } else {
                            rawPointeeTy
                        }
                    val expectsMutRef = mutableReferencePointeeType(expectedRet) != null
                    if (!expectsMutRef &&
                        (expectedCastPointee != null || pointeeLayout.startsWith("NativeHandleTypeLayout<")) &&
                        pointeeTy.isNotEmpty() &&
                        pointeeTy != "*" &&
                        pointeeTy != "Any?" &&
                        resolveNumericKind(pointeeTy) == null
                    ) {
                        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.rustDerefPtr")
                        "rustDerefPtr<$pointeeTy>($source)"
                    } else if (readsRawPointerBorrowAsValue()) {
                        "($pointeeLayout).readNative(($source).rawAddress)"
                    } else {
                        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.MutRef")
                        "MutRef(($source).rawAddress, $pointeeLayout)"
                    }
                }
                sourceType?.removeSuffix("?")?.trim() in setOf("MutPtr", "ConstPtr") -> {
                    val sourcePtrElem =
                        if (!headerContext.rawAbiMode) {
                            (sourceInitializerType(deref.expr) as? SynType.Ptr)?.let { ptrSyn ->
                                val rawElem = renderType(ptrSyn.elem, selfTypeName).removeSuffix("?").trim()
                                val elemRendered =
                                    if ((ptrSyn.mutability is PointerMutability.Mut || expr.mutability != null) && rawElem.startsWith("List<")) {
                                        "MutableList<${rawElem.removePrefix("List<")}"
                                    } else {
                                        rawElem
                                    }
                                elemRendered.takeIf { ty ->
                                    ty in activeTypeParamNames ||
                                        (
                                            ty.isNotEmpty() &&
                                                ty.simpleKotlinTypeName() !in setOf("MutPtr", "ConstPtr", "NonNull", "Unit", "Nothing", "Any") &&
                                                resolveNumericKind(ty) == null &&
                                                mutableReferencePointeeType(ty) == null
                                        )
                                }
                            }
                        } else {
                            null
                        }
                    val isUntypedPtrCastCall =
                        (unwrapParenOrGroupExpr(deref.expr) as? Expr.MethodCall)
                            ?.let { mc -> mc.method.cleanIdent() in setOf("cast", "cast_mut", "cast_const") && mc.turbofish == null } == true
                    val expectedRaw =
                        (currentExpectedParseTargetType ?: currentEnclosingReturnRenderedType)
                            ?.removeSuffix("?")
                            ?.trim()
                    val expectedCastTarget =
                        if (isUntypedPtrCastCall) {
                            expectedRaw?.takeIf {
                                it.isNotEmpty() &&
                                    it.simpleKotlinTypeName() !in setOf("MutPtr", "ConstPtr", "NonNull", "Unit", "Nothing", "Any") &&
                                    !hasOutOfScopeTypeNames(it)
                            }
                        } else {
                            null
                        }
                    val expectedTarget = expectedRaw?.takeIf { it in activeTypeParamNames }
                    val derefTarget = expectedCastTarget ?: sourcePtrElem ?: expectedTarget
                    if (derefTarget != null) {
                        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.rustDerefPtr")
                        "rustDerefPtr<$derefTarget>($source)"
                    } else {
                        renderExpr(expr.expr, indent, selfTypeName)
                    }
                }
                else -> {
                    val innerDeref = unwrapParenOrGroupExpr(deref.expr) as? Expr.Unary
                    if (innerDeref?.op is UnOp.Deref) {
                        val operandTy = inferExprRenderedType(innerDeref.expr, selfTypeName)?.removeSuffix("?")?.trim()
                        val operandOwner = operandTy?.simpleKotlinTypeName()
                        val hasDerefMut =
                            operandOwner != null &&
                                (
                                    "derefMut" in inspector.instanceMethodsByType[operandOwner].orEmpty() ||
                                        "$operandOwner.derefMut" in headerContext.crateInstanceMethodKeys ||
                                        "$operandOwner.derefMut" in headerContext.externalCrateFnParamSimpleTypes ||
                                        operandOwner == "IoSliceMut"
                                )
                        if (hasDerefMut) {
                            val renderedOp = renderExpr(innerDeref.expr, indent, selfTypeName)
                            return "${atomicRecvExpr(innerDeref.expr, renderedOp)}.derefMut()"
                        }
                    }
                    renderExpr(expr.expr, indent, selfTypeName)
                }
            }
        } else {
            if (local == null) {
                val temporaryType = sourceInitializerType(place)
                val expectedMutRefPointee =
                    mutableReferencePointeeType(currentExpectedParseTargetType)
                        ?: if (currentDirectTailReturnExpr === expr) {
                            mutableReferencePointeeType(currentEnclosingReturnRenderedType)
                        } else {
                            null
                        }
                val layout =
                    when {
                        temporaryType != null && shouldUseAddressBackedMutableReference(temporaryType, selfTypeName) ->
                            sourcePointerLayout(temporaryType, selfTypeName)
                        expectedMutRefPointee != null ->
                            temporaryType?.let { sourcePointerLayout(it, selfTypeName) }
                                ?: resolveNumericKind(expectedMutRefPointee)?.let {
                                    layoutExprForNumericKind(it, coreNs, "$coreNs.mem", this)
                                }
                        else -> null
                    }
                if (layout != null) {
                    val value = renderExpr(place, indent, selfTypeName)
                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.MutRef")
                    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.allocateNativeCell")
                    return "MutRef(allocateNativeCell($value, $layout).rawAddress, $layout)"
                }
            }
            renderExpr(expr.expr, indent, selfTypeName)
        }
    }
}

internal fun KotlinJ2KEmitter.renderExprRawAddr(expr: Expr.RawAddr, indent: String, selfTypeName: String?): String {
    val local = extractSingleSegmentLocalKotlinName(expr.expr)
    local?.let { currentAddressableLocals[it] }?.let { storage ->
        return when {
            expr.mutability is PointerMutability.Mut -> {
                recordMemberResolvedCoreExt("asMutPtr")
                "$storage.asMutPtr()"
            }
            local in currentAddressableArrayElementTypes -> {
                recordMemberResolvedCoreExt("asPtr")
                "$storage.asPtr()"
            }
            else -> "$storage.asConstPtr()"
        }
    }
    // `&raw const/mut *p` computes the original pointer without reading
    // the pointee or forming a reference, even for uninitialized memory.
    val place = unwrapParenOrGroupExpr(expr.expr)
    return if (place is Expr.Unary && place.op is UnOp.Deref) {
        renderExpr(place.expr, indent, selfTypeName)
    } else {
        // Keep raw address-taking distinct from evaluating a place's
        // value, just as for the addr_of!/addr_of_mut! macro forms.
        val callee = if (expr.mutability is PointerMutability.Mut) "addrOfMut" else "addrOf"
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        if (headerContext.packageName != "$coreNs.mem") {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.$callee")
        }
        "$callee(${renderExpr(expr.expr, indent, selfTypeName)})"
    }
}

internal fun KotlinJ2KEmitter.renderExprCast(expr: Expr.Cast, indent: String, selfTypeName: String?): String {
    val savedKind = currentExpectedNumericKind
    val savedParseTarget = currentExpectedParseTargetType
    currentExpectedNumericKind = null
    currentExpectedParseTargetType = null
    val inner =
        try {
            renderExpr(expr.expr, indent, selfTypeName)
        } finally {
            currentExpectedNumericKind = savedKind
            currentExpectedParseTargetType = savedParseTarget
        }
    val isInferPtrTarget =
        !headerContext.rawAbiMode &&
            expr.ty is SynType.Ptr &&
            (expr.ty as SynType.Ptr).elem is SynType.Infer
    val isInferTarget =
        expr.ty is SynType.Infer ||
            (headerContext.rawAbiMode && expr.ty is SynType.Ptr && (expr.ty as SynType.Ptr).elem is SynType.Infer)
    val target =
        if (isInferPtrTarget) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            val isMut = (expr.ty as SynType.Ptr).mutability is PointerMutability.Mut
            val ptrCtor = if (isMut) "MutPtr" else "ConstPtr"
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.$ptrCtor")
            val inferredSourceTy = inferExprRenderedType(expr.expr, selfTypeName)
            val inferredPointee =
                rawPointerPointeeType(savedParseTarget)
                    ?: rawPointerPointeeType(inferredSourceTy)
                    ?: mutableReferencePointeeType(inferredSourceTy)
                    ?: (unwrapParenOrGroupExpr(expr.expr) as? Expr.Reference)?.let { ref ->
                        inferExprRenderedType(ref.expr, selfTypeName)
                    }
                    ?: "UByte"
            "$ptrCtor<$inferredPointee>"
        } else if (isInferTarget && savedKind != null) {
            numericKindToPureTypeName(savedKind)
        } else if (isInferTarget) {
            savedParseTarget?.takeIf { it != "Unit" && it != "_" }
                ?: inferExprRenderedType(expr.expr, selfTypeName)?.takeIf { it != "Unit" && it != "_" }
                ?: return inner
        } else {
            resolveInferredFnPtrCastType(expr, selfTypeName)?.let { renderType(it, selfTypeName) } ?: renderType(expr.ty, selfTypeName)
        }
    val rawRustTargetName =
        (unwrapSynType(expr.ty) as? SynType.Path)
            ?.takeIf { it.qself == null }
            ?.path
            ?.lastCleanIdent()
    return renderCastExpression(inner, target, expr.expr, selfTypeName, rawRustTargetName = rawRustTargetName)
}

internal fun KotlinJ2KEmitter.renderExprAssign(expr: Expr.Assign, indent: String, selfTypeName: String?): String {
    currentCopiedRead = CopiedRead(expr.right, isWritten = true)
    return try {
        renderAssignment(expr, indent, selfTypeName)
    } finally {
        currentCopiedRead = null
    }
}

private fun KotlinJ2KEmitter.renderAssignment(expr: Expr.Assign, indent: String, selfTypeName: String?): String {
    val leftExpr = expr.left
    if (leftExpr is Expr.Infer) {
        return if (isSideEffectFreeExpr(expr.right)) "" else renderExpr(expr.right, indent, selfTypeName)
    }
    val lhsTuple = unwrapParenOrGroupExpr(leftExpr) as? Expr.Tuple
    if (lhsTuple != null && lhsTuple.elems.size >= 2) {
        val rhs = renderExpr(expr.right, indent, selfTypeName)
        val elems = lhsTuple.elems.toList()
        if (elems.size in 2..3) {
            val slots = mutableListOf<String>()
            val assigns = mutableListOf<String>()
            for ((idx, elem) in elems.withIndex()) {
                val u = unwrapParenOrGroupExpr(elem)
                if (u is Expr.Infer || (u is Expr.Path && u.qself == null && u.path.isIdent("_"))) {
                    slots += "_"
                } else {
                    val tmpName = "destructVal$idx"
                    slots += tmpName
                    assigns += "${renderExpr(elem, indent, selfTypeName)} = $tmpName"
                }
            }
            return if (assigns.isEmpty()) {
                "run { $rhs; Unit }"
            } else {
                "run { val (${slots.joinToString(", ")}) = $rhs; ${assigns.joinToString("; ")} }"
            }
        } else {
            val assigns =
                elems.mapIndexedNotNull { idx, elem ->
                    val u = unwrapParenOrGroupExpr(elem)
                    if (u is Expr.Infer || (u is Expr.Path && u.qself == null && u.path.isIdent("_"))) {
                        null
                    } else {
                        "${renderExpr(elem, indent, selfTypeName)} = destructList[$idx]"
                    }
                }
            return if (assigns.isEmpty()) {
                "run { $rhs; Unit }"
            } else {
                "run { val destructList = $rhs; ${assigns.joinToString("; ")} }"
            }
        }
    }
    extractSingleSegmentLocalKotlinName(leftExpr)?.let { currentStackMutRefLocals[it] }?.let { storage ->
        val rhs = renderExpr(expr.right, indent, selfTypeName)
        return "$storage.write($rhs)"
    }
    extractSingleSegmentLocalKotlinName(leftExpr)?.takeIf { it in currentBoxedResultLocals }?.let { boxed ->
        val rhs = renderExpr(expr.right, indent, selfTypeName)
        return "$boxed[0] = $rhs"
    }
    extractAddressBackedFieldPlace(leftExpr, indent, selfTypeName)?.let { chain ->
        val prevParseTarget = currentExpectedParseTargetType
        currentExpectedParseTargetType = chain.leafFieldTy
        val leafKind = chain.leafFieldTy?.removeSuffix("?")?.let(this::resolveNumericKind)
        val rhs =
            try {
                if (leafKind != null) {
                    renderTypedNumericInitializer(expr.right, leafKind, indent, selfTypeName)
                } else {
                    renderExpr(expr.right, indent, selfTypeName)
                }
            } finally {
                currentExpectedParseTargetType = prevParseTarget
            }
        if (unwrapParenOrGroupExpr(expr.right) is Expr.Lit) {
            return renderAddressBackedFieldUpdate(chain, "${chain.targetAccessOnCurrentValue} = $rhs", indent, selfTypeName)
        }
        val update = renderAddressBackedFieldUpdate(chain, "${chain.targetAccessOnCurrentValue} = __rustFieldValue", indent, selfTypeName)
        return "($rhs).let { __rustFieldValue -> $update }"
    }
    if (leftExpr is Expr.Unary && leftExpr.op is UnOp.Deref) {
        val iterElemLocal = extractSingleSegmentLocalKotlinName(leftExpr.expr)
        val iterName = iterElemLocal?.let { currentMutIterElemToIter[it] }
        if (iterElemLocal != null && iterName != null) {
            val elemTy = currentTypedLocals[iterElemLocal]
            val prevTarget = currentExpectedParseTargetType
            currentExpectedParseTargetType = elemTy
            val renderedRhs =
                try {
                    renderExpr(expr.right, indent, selfTypeName)
                } finally {
                    currentExpectedParseTargetType = prevTarget
                }
            return "$iterElemLocal = $renderedRhs; $iterName.set($iterElemLocal)"
        }
        val derefTarget = unwrapParenOrGroupExpr(leftExpr.expr)
        if (derefTarget is Expr.Path && derefTarget.qself == null && derefTarget.path.isIdent("self") && selfTypeName != null) {
            val copyFields = resolveMutSelfCopyableFields(selfTypeName)
            if (copyFields != null) {
                val rhs = renderExpr(expr.right, "$indent    ", selfTypeName)
                val selfTarget = scopeBuilder.resolveLocalKotlinName("self") ?: "this"
                val assigns = copyFields.joinToString("\n") { f -> "$indent    $selfTarget.$f = nextSelf.$f" }
                return "run {\n$indent    val nextSelf = $rhs\n$assigns\n$indent}"
            }
        }
        when (classifyDerefPlaceKind(leftExpr.expr, selfTypeName, includeRefCellGuard = true)) {
            DerefPlaceKind.RAW_POINTER -> {
                var pointeeLayout = resolveRawPointerPointeeLayout(leftExpr.expr, selfTypeName)
                if (pointeeLayout.startsWith("NativeHandleTypeLayout<*>")) {
                    val rhsTy =
                        inferExprRenderedType(expr.right, selfTypeName)
                            ?.removeSuffix("?")
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() && it !in setOf("*", "Any", "Any?", "Nothing", "Unit") }
                    if (rhsTy != null) {
                        pointeeLayout = resolveRenderedTypeLayoutExpr(rhsTy)
                    }
                }
                val rhsNumKind =
                    when {
                        pointeeLayout.startsWith("PrimitiveLayouts.") ->
                            when (val layout = pointeeLayout.removePrefix("PrimitiveLayouts.")) {
                                "U8" -> NumericKind.U8
                                "U16" -> NumericKind.U16
                                "U32" -> NumericKind.U32
                                "U64" -> NumericKind.U64
                                "USIZE" -> resolvePointerSizedNumericKind(signed = false)
                                "I8" -> NumericKind.I8
                                "I16" -> NumericKind.I16
                                "I32" -> NumericKind.I32
                                "I64" -> NumericKind.I64
                                "ISIZE" -> resolvePointerSizedNumericKind(signed = true)
                                "F32" -> NumericKind.F32
                                "F64" -> NumericKind.F64
                                else -> numericKindFromScannerCode(layout)?.takeIf { it.isOfC }
                            }
                        else ->
                            rawPointerPointeeType(inferExprRenderedType(leftExpr.expr, selfTypeName))?.let(::resolveNumericKind)
                    }
                val renderedRight =
                    if (rhsNumKind != null) {
                        renderTypedNumericInitializer(expr.right, rhsNumKind, indent, selfTypeName)
                    } else {
                        renderExpr(expr.right, indent, selfTypeName)
                    }
                return "($pointeeLayout).writeNative((${renderExpr(leftExpr.expr, indent, selfTypeName)}).rawAddress, $renderedRight)"
            }
            DerefPlaceKind.MUTABLE_REFERENCE -> {
                val rhsUnwrapped = unwrapParenOrGroupExpr(expr.right)
                val rhsDeref = (rhsUnwrapped as? Expr.Unary)?.takeIf { it.op is UnOp.Deref }?.expr
                val rhsDerefTy = rhsDeref?.let { inferExprRenderedType(it, selfTypeName) }
                if (rhsDeref != null && (mutableReferencePointeeType(rhsDerefTy) != null || rhsDerefTy?.asKotlinRenderedType()?.simpleName == "Ref")) {
                    return "(${renderExpr(leftExpr.expr, indent, selfTypeName)}).writeCopyFrom(${renderExpr(rhsDeref, indent, selfTypeName)})"
                }
                val pointeeKind = mutableReferencePointeeType(inferExprRenderedType(leftExpr.expr, selfTypeName))?.let(::resolveNumericKind)
                val written =
                    if (pointeeKind != null) {
                        renderTypedNumericInitializer(expr.right, pointeeKind, indent, selfTypeName)
                    } else {
                        renderExpr(expr.right, indent, selfTypeName)
                    }
                return "(${renderExpr(leftExpr.expr, indent, selfTypeName)}).write($written)"
            }
            DerefPlaceKind.MUTABLE_PLACE ->
                return "(${renderExpr(leftExpr.expr, indent, selfTypeName)}).set(${renderExpr(expr.right, indent, selfTypeName)})"
            DerefPlaceKind.REF_CELL_GUARD -> {
                val lhsExpr = renderExpr(leftExpr.expr, indent, selfTypeName)
                val lhsAtom = if (isAtomicPostfixReceiver(leftExpr.expr, lhsExpr)) lhsExpr else "($lhsExpr)"
                return "$lhsAtom.value = ${renderExpr(expr.right, indent, selfTypeName)}"
            }
            null -> Unit
        }
    }
    val borrowedPlace =
        (leftExpr as? Expr.Unary)
            ?.takeIf { it.op is UnOp.Deref }
            ?.let { renderBorrowedPlace(it.expr, indent, selfTypeName) }
    if (borrowedPlace != null) {
        val right = renderExpr(expr.right, indent, selfTypeName)
        return "$borrowedPlace = $right"
    }
    if (leftExpr is Expr.Unary && leftExpr.op is UnOp.Deref) {
        renderArrayWrite(leftExpr.expr, expr.right, indent, selfTypeName)?.let { return it }
    }
    val isDerefAssign = leftExpr is Expr.Unary && leftExpr.op is UnOp.Deref
    val targetLeftExpr =
        if (isDerefAssign) {
            leftExpr.expr
        } else {
            leftExpr
        }
    val targetLeftIndex =
        if (!isDerefAssign) {
            (unwrapParenOrGroupExpr(targetLeftExpr) as? Expr.Index)?.takeIf { it.index !is Expr.Range }
        } else {
            null
        }
    if (targetLeftIndex != null) {
        val vecBase = renderExpr(targetLeftIndex.expr, indent, selfTypeName)
        if (isMutableVecExpr(targetLeftIndex.expr, vecBase, selfTypeName)) {
            val baseAtom = if (isAtomicPostfixReceiver(targetLeftIndex.expr, vecBase)) vecBase else "($vecBase)"
            val elemTy = inferExprRenderedType(targetLeftIndex.expr, selfTypeName)?.let { extractIndexedElementRenderedType(it, selfTypeName) }
            val prevParseTarget = currentExpectedParseTargetType
            currentExpectedParseTargetType = elemTy
            val elemKind = elemTy?.let(::resolveNumericKind)
            val rightVal =
                try {
                    if (elemKind != null) {
                        renderTypedNumericInitializer(expr.right, elemKind, indent, selfTypeName)
                    } else {
                        renderExpr(expr.right, indent, selfTypeName)
                    }
                } finally {
                    currentExpectedParseTargetType = prevParseTarget
                }
            val normIdx = renderVecIndex(targetLeftIndex.index, indent, selfTypeName)
            return "$baseAtom.set($normIdx, $rightVal)"
        }
    }
    val targetLeftField =
        if (!isDerefAssign) {
            (unwrapParenOrGroupExpr(targetLeftExpr) as? Expr.Field)?.takeIf { it.member is Member.Unnamed }
        } else {
            null
        }
    if (targetLeftField != null) {
        val fieldIdx = (targetLeftField.member as Member.Unnamed).index.index.toInt()
        val baseTy = inferExprRenderedType(targetLeftField.base, selfTypeName)?.removeSuffix("?")?.trim()
        val baseParsed = baseTy?.asKotlinRenderedType()
        val isDropGuardTuple =
            baseParsed?.simpleName == "DropGuard" &&
                isStdlibDerefGuardRenderedType(baseTy)
        val tupleTy =
            if (isDropGuardTuple) {
                baseParsed.typeArgs[0]
                    .removeSuffix("?")
                    .trim()
                    .asKotlinRenderedType()
            } else {
                baseParsed
            }
        val tupleProp =
            when {
                tupleTy?.simpleName == "Pair" && fieldIdx in 0..1 -> if (fieldIdx == 0) "first" else "second"
                tupleTy?.simpleName == "Triple" && fieldIdx in 0..2 ->
                    when (fieldIdx) {
                        0 -> "first"
                        1 -> "second"
                        else -> "third"
                    }
                else -> null
            }
        if (tupleProp != null) {
            val elemExpected = tupleTy?.typeArgs?.getOrNull(fieldIdx)?.trim()
            val elemKind = elemExpected?.removeSuffix("?")?.let(this::resolveNumericKind)
            val prevTarget = currentExpectedParseTargetType
            currentExpectedParseTargetType = elemExpected
            val renderedRhs =
                try {
                    if (elemKind != null) {
                        renderTypedNumericInitializer(expr.right, elemKind, indent, selfTypeName)
                    } else {
                        renderExpr(expr.right, indent, selfTypeName)
                    }
                } finally {
                    currentExpectedParseTargetType = prevTarget
                }
            val renderedBase = renderExpr(targetLeftField.base, indent, selfTypeName)
            val baseAtom = atomicRecvExpr(targetLeftField.base, renderedBase)
            return if (isDropGuardTuple) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.manuallydrop.ManuallyDrop")
                "$baseAtom.inner = ManuallyDrop.new($baseAtom.deref().copy($tupleProp = $renderedRhs))"
            } else {
                renderVecElementWrite(targetLeftField.base, "$baseAtom.copy($tupleProp = $renderedRhs)", indent, selfTypeName)
                    ?: "$renderedBase = $baseAtom.copy($tupleProp = $renderedRhs)"
            }
        }
    }
    val left = renderExpr(targetLeftExpr, indent, selfTypeName)
    val leftTargetTy = currentTypedLocals[left] ?: inferExprRenderedType(targetLeftExpr, selfTypeName)
    val isMutRefDeref =
        isDerefAssign &&
            leftTargetTy?.removeSuffix("?")?.trim()?.let {
                it.startsWith("MutRef<") || ".ptr.MutRef<" in it ||
                    it.startsWith("RustMutableReference<") || ".mem.RustMutableReference<" in it
            } == true
    val effectiveTargetTy =
        if (isMutRefDeref) {
            mutableReferencePointeeType(leftTargetTy) ?: leftTargetTy
        } else {
            leftTargetTy
        }
    val prevParseTarget = currentExpectedParseTargetType
    currentExpectedParseTargetType = effectiveTargetTy
    val leftKind = effectiveTargetTy?.let(::resolveNumericKind) ?: if (isMutRefDeref) null else inferExprNumericKind(targetLeftExpr, selfTypeName)
    val right =
        try {
            if (leftKind != null) {
                renderTypedNumericInitializer(expr.right, leftKind, indent, selfTypeName)
            } else {
                renderExpr(expr.right, indent, selfTypeName)
            }
        } finally {
            currentExpectedParseTargetType = prevParseTarget
        }
    if (left in currentSmartCastNonNullLocals) {
        currentSmartCastNonNullLocals = currentSmartCastNonNullLocals - left
    }
    if (isMutRefDeref) {
        return "($left).write($right)"
    }
    if (left == "this") {
        val selfBase = selfTypeName?.simpleKotlinTypeName()
        val rightBase = inferExprRenderedType(expr.right, selfTypeName)?.simpleKotlinTypeName()
        if (!selfBase.isNullOrEmpty() &&
            inspector.tupleStructArityByType[selfBase] == 1 &&
            "value" in inspector.structFieldNamesByType[selfBase].orEmpty() &&
            rightBase == selfBase
        ) {
            return "this.value = ($right).value"
        }
        return "($right).let {}"
    }
    return "$left = $right"
}

private fun KotlinJ2KEmitter.resolveSelfCompoundAssignMethodName(
    op: BinOp,
    selfTypeName: String?,
): String? {
    val ownerBase = selfTypeName?.simpleKotlinTypeName()?.takeIf { it.isNotEmpty() } ?: return null
    val assignMethod =
        when (op) {
            is BinOp.AddAssign -> "addAssign"
            is BinOp.SubAssign -> "subAssign"
            is BinOp.MulAssign -> "mulAssign"
            is BinOp.DivAssign -> "divAssign"
            is BinOp.RemAssign -> "remAssign"
            is BinOp.BitAndAssign -> "bitandAssign"
            is BinOp.BitOrAssign -> "bitorAssign"
            is BinOp.BitXorAssign -> "bitxorAssign"
            is BinOp.ShlAssign -> "shlAssign"
            is BinOp.ShrAssign -> "shrAssign"
            else -> return null
        }
    if (currentEnclosingFunctionName == assignMethod) return null
    return assignMethod.takeIf { it in inspector.instanceMethodsByType[ownerBase].orEmpty() }
}

private fun KotlinJ2KEmitter.resolveSlicePointerAliasDeref(
    derefExpr: Expr,
    coreNs: String,
): String? {
    val unwrapped = unwrapParenOrGroupExpr(derefExpr)
    val (aliasExpr, inlineCastTarget) =
        when (unwrapped) {
            is Expr.Cast -> unwrapParenOrGroupExpr(unwrapped.expr) to unwrapped.ty
            else -> unwrapped to null
        }
    val aliasKt = extractSingleSegmentLocalKotlinName(aliasExpr) ?: return null
    val alias = currentSlicePointerAliases[aliasKt] ?: return null
    val wantMaybeUninit =
        if (inlineCastTarget != null) {
            val spec = parseSlicePtrCastTarget(inlineCastTarget) ?: return null
            spec.isMaybeUninit
        } else {
            alias.currentIsMaybeUninit
        }
    if (alias.sourceIsMaybeUninit == wantMaybeUninit) {
        return alias.sourceExpr
    }
    if (!alias.isMutRefToSlice) {
        return if (wantMaybeUninit) {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.maybeuninit.sliceAsMaybeUninitMut")
            "sliceAsMaybeUninitMut(${alias.sourceExpr})"
        } else {
            "MutableList(${alias.sourceExpr}.size) { ${alias.sourceExpr}[it].assumeInit() }"
        }
    }
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.MutRef")
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.TypeLayout")
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.maybeuninit.MaybeUninit")
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.maybeuninit.sliceAsMaybeUninitMut")
    val elemTy = alias.elemRenderedType
    return if (wantMaybeUninit) {
        "MutRef(${alias.sourceExpr}.rawAddress, object : TypeLayout<MutableList<MaybeUninit<$elemTy>>> { " +
            "override val sizeBytes: Long get() = ${alias.sourceExpr}.layout.sizeBytes; " +
            "override val alignBytes: Long get() = ${alias.sourceExpr}.layout.alignBytes; " +
            "override fun readNative(addr: Long): MutableList<MaybeUninit<$elemTy>> = sliceAsMaybeUninitMut(${alias.sourceExpr}.layout.readNative(addr)); " +
            "override fun writeNative(addr: Long, value: MutableList<MaybeUninit<$elemTy>>) = ${alias.sourceExpr}.layout.writeNative(addr, MutableList(value.size) { value[it].assumeInit() }) })"
    } else {
        "MutRef(${alias.sourceExpr}.rawAddress, object : TypeLayout<MutableList<$elemTy>> { " +
            "override val sizeBytes: Long get() = ${alias.sourceExpr}.layout.sizeBytes; " +
            "override val alignBytes: Long get() = ${alias.sourceExpr}.layout.alignBytes; " +
            "override fun readNative(addr: Long): MutableList<$elemTy> = MutableList(${alias.sourceExpr}.layout.readNative(addr).size) { ${alias.sourceExpr}.layout.readNative(addr)[it].assumeInit() }; " +
            "override fun writeNative(addr: Long, value: MutableList<$elemTy>) = ${alias.sourceExpr}.layout.writeNative(addr, sliceAsMaybeUninitMut(value)) })"
    }
}
