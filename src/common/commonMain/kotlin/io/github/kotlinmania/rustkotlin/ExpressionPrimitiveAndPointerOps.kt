package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.QSelf
import io.github.kotlinmania.syn.RangeLimits
import io.github.kotlinmania.syn.SynType

internal val PRIMITIVE_LAYOUT_NAME_BY_KT_TYPE: Map<String, String>
    get() = activeRules().map("primitiveLayoutsByKtType")

/**
 * Single authoritative catalog of Rust integer and floating-point primitive operations,
 * loaded from `type-and-method-patterns.yml` so both expression lowering and return-type
 * inference query one declarative source of truth.
 */
internal object PrimitiveNumericOpCatalog {
    val integerBitCountMethods: Map<String, String>
        get() = activeRules().map("integerBitCountMethods")

    val integerUnaryOpMethods: Map<String, String>
        get() = activeRules().unionMaps("integerUnaryCoreMethods", "integerBitCountMethods")

    val integerShiftOrPowMethods: Map<String, String>
        get() = activeRules().map("integerShiftOrPowMethods")

    val integerBinaryOpMethods: Map<String, String>
        get() = activeRules().map("integerBinaryOpMethods")

    private val allIntegerOpNamesMemo =
        RegistryMemo { reg ->
            reg.unionMaps("integerUnaryCoreMethods", "integerBitCountMethods").keys +
                reg.map("integerShiftOrPowMethods").keys +
                reg.map("integerBinaryOpMethods").keys
        }

    private val allIntegerOpNames: Set<String>
        get() = allIntegerOpNamesMemo.get()

    val signedOnlyIntegerMethods: Set<String>
        get() = activeRules().words("signedOnlyIntegerMethods")

    val endian128Methods: Map<String, String>
        get() = activeRules().map("endian128Methods")

    val floatStdlibBoolPredicates: Map<String, String>
        get() = activeRules().map("floatStdlibBoolPredicates")

    val floatCoreBoolPredicates: Map<String, String>
        get() = activeRules().map("floatCoreBoolPredicates")

    val floatCoreSelfMethods: Map<String, String>
        get() = activeRules().map("floatCoreSelfMethods")

    private val floatLibraryMethodsMemo =
        RegistryMemo { reg ->
            reg.map("floatCoreBoolPredicates") + mapOf("classify" to "classify") + reg.map("floatCoreSelfMethods")
        }

    val floatLibraryMethods: Map<String, String>
        get() = floatLibraryMethodsMemo.get()

    val floatKmUnaryBases: Map<String, String>
        get() = activeRules().map("floatKmUnaryBases")

    val floatLibmUnaryOps: Set<String>
        get() = activeRules().words("floatLibmUnaryOps")

    val floatLibmBinaryOps: Set<String>
        get() = activeRules().words("floatLibmBinaryOps")

    val floatKmBinaryBases: Map<String, String>
        get() = activeRules().map("floatKmBinaryBases")

    private val floatSameTypeReturnMethodsMemo =
        RegistryMemo { reg ->
            (reg.map("floatKmUnaryBases").keys - "round_ties_even") +
                reg.words("floatLibmUnaryOps") +
                reg.words("floatLibmBinaryOps") +
                reg.words("floatAdditionalSameTypeReturnMethods")
        }

    private val floatSameTypeReturnMethods: Set<String>
        get() = floatSameTypeReturnMethodsMemo.get()

    private val floatBoolReturnMethodsMemo =
        RegistryMemo { reg ->
            reg.map("floatStdlibBoolPredicates").keys + reg.map("floatCoreBoolPredicates").keys
        }

    private val floatBoolReturnMethods: Set<String>
        get() = floatBoolReturnMethodsMemo.get()

    fun isFloatKind(kind: NumericKind): Boolean =
        kind == NumericKind.F16 || kind == NumericKind.F32 || kind == NumericKind.F64 || kind == NumericKind.F128

    fun isUnsignedKind(kind: NumericKind): Boolean =
        kind in setOf(NumericKind.U8, NumericKind.U16, NumericKind.U32, NumericKind.U64, NumericKind.U128, NumericKind.USIZE) || kind.cNumber?.isUnsigned == true

    fun floatSubpackage(kind: NumericKind): String =
        when (kind) {
            NumericKind.F16 -> "f16"
            NumericKind.F128 -> "f128"
            NumericKind.F32 -> "f32"
            else -> "f64"
        }

    fun expectedExtraArgKind(methodName: String, defaultKind: NumericKind): NumericKind =
        when {
            methodName in integerShiftOrPowMethods -> NumericKind.U32
            methodName == "powi" -> NumericKind.I32
            else -> defaultKind
        }

    fun inferReturnRenderedType(
        emitter: KotlinJ2KEmitter,
        recvKind: NumericKind,
        rawMethod: String,
        turbofishType: SynType?,
        selfTypeName: String?,
    ): String? {
        val primTy = emitter.numericKindToPureTypeName(recvKind)
        if (rawMethod == "max" || rawMethod == "min") return primTy
        if (isFloatKind(recvKind)) {
            return when {
                rawMethod in floatBoolReturnMethods -> "Boolean"
                rawMethod == "classify" -> "FpCategory"
                rawMethod == "to_int_unchecked" -> turbofishType?.let { emitter.renderType(it, selfTypeName) }
                rawMethod in floatSameTypeReturnMethods -> primTy
                else -> null
            }
        }
        if (rawMethod !in allIntegerOpNames) return null
        return when {
            rawMethod.startsWith("checked_") -> "$primTy?"
            rawMethod.startsWith("overflowing_") -> "Pair<$primTy, Boolean>"
            rawMethod in integerBitCountMethods -> emitter.kotlinBuiltinTypeName("UInt")
            else -> primTy
        }
    }

    fun extractPrimitiveOwnerRawName(
        path: Path,
        qself: QSelf?,
        extraAllowedPrefixes: Set<String> = emptySet(),
        requirePlainQSelfArgs: Boolean = false,
    ): String? {
        val segs = path.segments.toList()
        if (segs.isEmpty()) return null
        val allowedPrefixes = IGNORED_PATH_PREFIXES + setOf("core", "std", "primitive") + extraAllowedPrefixes
        if (qself != null) {
            if (segs.size != 1) return null
            val qPath = unwrapSynType(qself.ty) as? SynType.Path ?: return null
            val qSegs = qPath.path.segments.toList()
            if (qSegs.isEmpty()) return null
            if (requirePlainQSelfArgs && qSegs.any { it.arguments !is PathArguments.None }) return null
            if (!qSegs.dropLast(1).all { it.ident.toString().removePrefix("r#") in allowedPrefixes }) return null
            val lastQIdent = qSegs.last().ident.toString()
            return lastQIdent.removePrefix("r#")
        }
        if (segs.size >= 3 &&
            segs[segs.size - 2].ident.toString().removePrefix("r#") == "math" &&
            segs[segs.size - 3].ident.toString().removePrefix("r#") in setOf("f16", "f32", "f64", "f128") &&
            segs.dropLast(3).all { it.ident.toString().removePrefix("r#") in allowedPrefixes }
        ) {
            return segs[segs.size - 3].ident.toString().removePrefix("r#")
        }
        if (segs.size < 2) return null
        if (!segs.dropLast(2).all { it.ident.toString().removePrefix("r#") in allowedPrefixes }) return null
        return segs[segs.size - 2].ident.toString().removePrefix("r#")
    }
}

/**
 * Lowers concrete integer and floating-point (`F16`, `F32`, `F64`, `F128`) primitive operations
 * to Kotlin stdlib, `rust-lang-kotlin` `core.num` / `core.intrinsics`, and `libm` calls,
 * guarding against self-recursion when translating `core` or `libm` itself.
 */
private class ConcretePrimitiveOpEmitter(
    private val emitter: KotlinJ2KEmitter,
    private val coreNs: String,
    private val recvKind: NumericKind,
    private val recvAtom: String,
    private val renderedRecv: String,
    private val extraExprs: List<Expr>,
    private val renderedExtras: List<String>,
    private val turbofishType: SynType?,
    private val selfTypeName: String?,
) {
    fun render(rawMethod: String): String? =
        if (PrimitiveNumericOpCatalog.isFloatKind(recvKind)) {
            FloatPrimitiveOpContext().render(rawMethod)
        } else {
            renderIntegerOp(rawMethod)
        }

    private fun emitCorePackageMemberCall(pkg: String, ktMethod: String, argsList: String): String? {
        val recvTypeSimple = emitter.numericKindToPureTypeName(recvKind)
        if (emitter.headerContext.packageName == pkg && emitter.currentEnclosingFunctionName == ktMethod) {
            return null
        }
        if (emitter.headerContext.packageName != pkg &&
            selfTypeName == recvTypeSimple &&
            emitter.currentEnclosingFunctionName == ktMethod
        ) {
            val alias = "coreNum${ktMethod.replaceFirstChar { it.uppercaseChar() }}"
            emitter.aliasedUnderlyingSelfCalls[alias] = "$pkg.$ktMethod"
            return "$recvAtom.$alias($argsList)"
        }
        if (emitter.headerContext.packageName != pkg) {
            CoreIntrinsicLowering.registerCoreImport(emitter, "$pkg.$ktMethod")
        }
        return "$recvAtom.$ktMethod($argsList)"
    }

    private fun renderIntegerOp(rawMethod: String): String? {
        if (turbofishType != null) return null
        if (PrimitiveNumericOpCatalog.isUnsignedKind(recvKind) && rawMethod in PrimitiveNumericOpCatalog.signedOnlyIntegerMethods) {
            return null
        }
        val numPkg = "$coreNs.num"
        if (extraExprs.isEmpty()) {
            val ktMethod = PrimitiveNumericOpCatalog.integerUnaryOpMethods[rawMethod] ?: return null
            return emitCorePackageMemberCall(numPkg, ktMethod, "")
        }
        if (extraExprs.size == 1 && renderedExtras.size == 1) {
            PrimitiveNumericOpCatalog.integerShiftOrPowMethods[rawMethod]?.let { shiftOrPowMethod ->
                val rhs = emitter.coerceNumericArgIfNeeded(extraExprs[0], renderedExtras[0], NumericKind.U32, selfTypeName)
                return emitCorePackageMemberCall(numPkg, shiftOrPowMethod, rhs)
            }
            if (rawMethod == "max" || rawMethod == "min") {
                val rhs = emitter.coerceNumericArgIfNeeded(extraExprs[0], renderedExtras[0], recvKind, selfTypeName)
                val helper = if (rawMethod == "max") "maxOf" else "minOf"
                return "$helper($renderedRecv, $rhs)"
            }
            PrimitiveNumericOpCatalog.integerBinaryOpMethods[rawMethod]?.let { binMethod ->
                val rhs = emitter.coerceNumericArgIfNeeded(extraExprs[0], renderedExtras[0], recvKind, selfTypeName)
                return emitCorePackageMemberCall(numPkg, binMethod, rhs)
            }
        }
        return null
    }

    private inner class FloatPrimitiveOpContext {
        private val isWrapperFloat = recvKind == NumericKind.F16 || recvKind == NumericKind.F128
        private val useF32 = recvKind == NumericKind.F16 || recvKind == NumericKind.F32
        private val sfx = if (useF32) "f32" else "f64"
        private val unwrapSuffix =
            when (recvKind) {
                NumericKind.F16 -> ".toFloat()"
                NumericKind.F128 -> ".toDouble()"
                else -> ""
            }
        private val wrapPrefix =
            when (recvKind) {
                NumericKind.F16 -> "F16.fromFloat("
                NumericKind.F128 -> "F128.fromDouble("
                else -> ""
            }
        private val scalarExpr = if (unwrapSuffix.isEmpty()) renderedRecv else "$recvAtom$unwrapSuffix"
        private val scalarAtom = if (unwrapSuffix.isEmpty()) recvAtom else "$recvAtom$unwrapSuffix"
        private val intrinsicsPkg = "$coreNs.intrinsics"

        private fun wrapResult(expr: String): String = if (wrapPrefix.isEmpty()) expr else "$wrapPrefix$expr)"

        private fun scalarizeArg(argExpr: Expr, renderedArg: String): String {
            val coerced = emitter.coerceNumericArgIfNeeded(argExpr, renderedArg, recvKind, selfTypeName)
            if (unwrapSuffix.isEmpty()) return coerced
            val atom = if (emitter.isAtomicPostfixReceiver(argExpr, coerced)) coerced else "($coerced)"
            return "$atom$unwrapSuffix"
        }

        private fun registerIntrinsic(fn: String) {
            if (emitter.headerContext.packageName != intrinsicsPkg) {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$intrinsicsPkg.$fn")
            }
        }

        private fun emitLibmCall(rawMethod: String, argsList: String): String? {
            val libmNs = emitter.resolveLibmNamespace(coreNs)
            val fn = if (useF32) "${rawMethod}f" else rawMethod
            val libmPkg = "$libmNs.math.$fn"
            if (emitter.headerContext.packageName == libmPkg && emitter.currentEnclosingFunctionName == fn) {
                return null
            }
            if (emitter.headerContext.packageName != libmPkg) {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$libmPkg.$fn")
            }
            return wrapResult("$fn($argsList)")
        }

        fun render(rawMethod: String): String? {
            if (extraExprs.isEmpty() && rawMethod == "to_int_unchecked") {
                return renderToIntUnchecked()
            }
            if (turbofishType != null) return null
            if (extraExprs.isEmpty()) {
                return renderUnaryFloatOp(rawMethod)
            }
            if (extraExprs.size == 1 && renderedExtras.size == 1) {
                return renderBinaryFloatOp(rawMethod)
            }
            if (extraExprs.size == 2 && renderedExtras.size == 2 && rawMethod == "mul_add") {
                val kmFma = "kmFma$sfx"
                registerIntrinsic(kmFma)
                val arg0Scalar = scalarizeArg(extraExprs[0], renderedExtras[0])
                val arg1Scalar = scalarizeArg(extraExprs[1], renderedExtras[1])
                return wrapResult("$kmFma($scalarExpr, $arg0Scalar, $arg1Scalar)")
            }
            return null
        }

        private fun renderToIntUnchecked(): String? {
            val dstType =
                turbofishType?.let { emitter.renderType(it, selfTypeName) }
                    ?: emitter.currentExpectedParseTargetType
                    ?: emitter.currentEnclosingReturnRenderedType
            val dstKind = dstType?.let(emitter::resolveNumericKind) ?: return null
            return CoreIntrinsicLowering.renderScalarFloatToIntUnchecked(
                emitter = emitter,
                coreNs = coreNs,
                isF32 = useF32,
                valueExpr = scalarExpr,
                atomExpr = scalarAtom,
                dstKind = dstKind,
            )
        }

        private fun renderUnaryFloatOp(rawMethod: String): String? {
            PrimitiveNumericOpCatalog.floatLibraryMethods[rawMethod]?.let { ktMethod ->
                if (isWrapperFloat && rawMethod in PrimitiveNumericOpCatalog.floatCoreSelfMethods) {
                    val fPkg = "$coreNs.num.$sfx"
                    if (emitter.headerContext.packageName == fPkg && emitter.currentEnclosingFunctionName == ktMethod) {
                        return null
                    }
                    if (emitter.headerContext.packageName != fPkg) {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$fPkg.$ktMethod")
                    }
                    return wrapResult("$scalarAtom.$ktMethod()")
                }
                val fPkg = "$coreNs.num.${PrimitiveNumericOpCatalog.floatSubpackage(recvKind)}"
                return emitCorePackageMemberCall(fPkg, ktMethod, "")
            }
            PrimitiveNumericOpCatalog.floatKmUnaryBases[rawMethod]?.let { kmBase ->
                val kmFn = "$kmBase$sfx"
                registerIntrinsic(kmFn)
                return wrapResult("$kmFn($scalarExpr)")
            }
            if (rawMethod in PrimitiveNumericOpCatalog.floatLibmUnaryOps) {
                return emitLibmCall(rawMethod, scalarExpr)
            }
            PrimitiveNumericOpCatalog.floatStdlibBoolPredicates[rawMethod]?.let { stdPred ->
                return "$recvAtom.$stdPred()"
            }
            return when (rawMethod) {
                "to_bits" -> if (isWrapperFloat) "$recvAtom.toBits()" else null
                "fract" -> {
                    val fPkg = "$coreNs.num.$sfx"
                    if (emitter.headerContext.packageName == fPkg && emitter.currentEnclosingFunctionName == "fract") {
                        return null
                    }
                    if (emitter.headerContext.packageName != fPkg) {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$fPkg.fract")
                    }
                    wrapResult("fract($scalarExpr)")
                }
                else -> null
            }
        }

        private fun renderBinaryFloatOp(rawMethod: String): String? {
            PrimitiveNumericOpCatalog.floatKmBinaryBases[rawMethod]?.let { kmBase ->
                val kmFn = "$kmBase$sfx"
                registerIntrinsic(kmFn)
                val arg0Scalar = scalarizeArg(extraExprs[0], renderedExtras[0])
                return wrapResult("$kmFn($scalarExpr, $arg0Scalar)")
            }
            if (rawMethod in PrimitiveNumericOpCatalog.floatLibmBinaryOps) {
                val arg0Scalar = scalarizeArg(extraExprs[0], renderedExtras[0])
                return emitLibmCall(rawMethod, "$scalarExpr, $arg0Scalar")
            }
            return when (rawMethod) {
                "powi" -> {
                    val intArg = emitter.coerceNumericArgIfNeeded(extraExprs[0], renderedExtras[0], NumericKind.I32, selfTypeName)
                    val kmFn = "kmPowi$sfx"
                    registerIntrinsic(kmFn)
                    wrapResult("$kmFn($scalarExpr, $intArg)")
                }
                "log" -> {
                    val kmLog = "kmLog$sfx"
                    registerIntrinsic(kmLog)
                    val arg0Scalar = scalarizeArg(extraExprs[0], renderedExtras[0])
                    wrapResult("($kmLog($scalarExpr) / $kmLog($arg0Scalar))")
                }
                "max", "min" -> {
                    val arg0Scalar = scalarizeArg(extraExprs[0], renderedExtras[0])
                    val cmpFn = if (rawMethod == "max") "max" else "min"
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.cmp.$cmpFn")
                    wrapResult("$cmpFn($scalarExpr, $arg0Scalar)")
                }
                else -> null
            }
        }
    }
}

internal fun KotlinJ2KEmitter.unwrapTryIntoUnwrapExpr(expr: Expr): Expr? {
    val outer = unwrapParenOrGroupExpr(expr) as? Expr.MethodCall ?: return null
    val outerMethod = outer.method.toString().removePrefix("r#")
    val outerArgsOk =
        (outerMethod == "unwrap" && outer.args.isEmpty()) ||
            (outerMethod == "expect" && outer.args.toList().size == 1)
    if (!outerArgsOk) return null
    val inner = unwrapParenOrGroupExpr(outer.receiver) as? Expr.MethodCall ?: return null
    val innerMethod = inner.method.toString().removePrefix("r#")
    if (innerMethod != "try_into" || !inner.args.isEmpty()) return null
    return inner.receiver
}

internal fun KotlinJ2KEmitter.transparentTransmuteField(type: String, selfTypeName: String?): Pair<String, String>? {
    val owner = type.simpleKotlinTypeName()
    val struct =
        file.items.filterIsInstance<Item.Struct>().singleOrNull {
            rustTypeIdentToKotlin(it.ident.toString()) == owner
        } ?: return null
    val hasReprTransparent =
        struct.attrs.any { attr ->
            val meta = attr.meta as? Meta.List ?: return@any false
            if (!meta.path.isIdent("repr")) return@any false
            val cursor = RustTokenCursor(meta.tokens.clone().toList())
            (0 until cursor.size).any { cursor.identAt(it) == "transparent" }
        }
    if (!hasReprTransparent) return null
    val params = renderTypeArgumentsFromGenerics(struct.generics)
    if (type.substringAfterLast('.') != owner + params) return null
    val field = inspector.structFieldSynTypesByType[owner]?.entries?.singleOrNull() ?: return null
    val fieldType = renderType(field.value, selfTypeName)
    if (field.value !is SynType.Ptr &&
        fieldType.removePrefix("kotlin.") !in PRIMITIVE_LAYOUT_NAME_BY_KT_TYPE &&
        !isRuntimeRustCharType(fieldType)
    ) {
        return null
    }
    return rustFieldIdentToKotlin(field.key) to fieldType
}

internal fun KotlinJ2KEmitter.resolveRawPointerPointeeLayout(ptrExpr: Expr, selfTypeName: String?): String {
    (sourceInitializerType(ptrExpr) as? SynType.Ptr)?.elem?.let { pointeeSyn ->
        elementLayoutBehindPointer(ptrExpr, renderType(pointeeSyn, selfTypeName))?.let { return it }
        return CoreIntrinsicLowering.resolveTypeLayoutExpression(pointeeSyn, selfTypeName, this)
    }
    val pointeeKt =
        rawPointerPointeeType(inferExprRenderedType(ptrExpr, selfTypeName))
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "*" }
    if (pointeeKt != null) {
        return elementLayoutBehindPointer(ptrExpr, pointeeKt) ?: resolveRenderedTypeLayoutExpr(pointeeKt)
    }
    val methodTurbofishType =
        (unwrapParenOrGroupExpr(ptrExpr) as? Expr.MethodCall)
            ?.turbofish
            ?.args
            ?.toList()
            ?.filterIsInstance<GenericArgument.TypeArg>()
            ?.singleOrNull()
            ?.type
            ?.takeUnless { it is SynType.Infer }
    if (methodTurbofishType != null) {
        return CoreIntrinsicLowering.resolveTypeLayoutExpression(methodTurbofishType, selfTypeName, this)
    }
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.PrimitiveLayouts")
    return "PrimitiveLayouts.U8"
}

internal fun KotlinJ2KEmitter.lookupInScopeTypeLayoutLocal(
    pointeeKt: String,
    memPkg: String,
    allowUnqualified: Boolean = false,
): String? {
    val expectedLayoutTypes =
        if (allowUnqualified) {
            setOf("TypeLayout<$pointeeKt>", "$memPkg.TypeLayout<$pointeeKt>")
        } else {
            setOf("$memPkg.TypeLayout<$pointeeKt>")
        }
    currentTypedLocals.entries.singleOrNull { it.value in expectedLayoutTypes }?.let { return it.key }
    val candidateParam = StructLayoutComputer.typeLayoutParamName(pointeeKt)
    return candidateParam.takeIf { it in currentTypedLocals }
}

internal fun KotlinJ2KEmitter.resolveConcreteTypeLayoutExpr(
    pointeeKt: String,
    memPkg: String,
): String {
    val clean = pointeeKt.trim()
    sameFileFixedWidthEnumLayout(clean)?.let { return it }
    val parsed = clean.asKotlinRenderedType()
    val parsedSimple = parsed?.simpleName
    if (parsedSimple == "RustAllocString") {
        return "RustAllocString.TYPE_LAYOUT"
    }
    if (parsedSimple == "Vec" && parsed.typeArgs.isNotEmpty() && "Vec" !in inspector.declaredTypeNames) {
        val elemTy = parsed.typeArgs[0].trim()
        if (elemTy.isNotEmpty() && elemTy != "*") {
            return "Vec.typeLayout(${resolveRenderedTypeLayoutExpr(elemTy)})"
        }
    }
    if (parsedSimple == "Box" && parsed.typeArgs.isNotEmpty() && "Box" !in inspector.declaredTypeNames) {
        val elemTy = parsed.typeArgs[0].trim()
        if (elemTy.isNotEmpty() && elemTy != "*") {
            return "Box.typeLayout(${resolveRenderedTypeLayoutExpr(elemTy)})"
        }
    }
    if (parsedSimple == "MaybeUninit" && parsed.typeArgs.isNotEmpty() && "MaybeUninit" !in inspector.declaredTypeNames) {
        val elemTy = parsed.typeArgs[0].trim()
        if (elemTy.isNotEmpty() && elemTy != "*") {
            CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.maybeuninit.MaybeUninit")
            return "MaybeUninit.typeLayout(${resolveRustArrayElementLayoutExpr(null, elemTy, null)})"
        }
    }
    if (parsedSimple == "ManuallyDrop" && parsed.typeArgs.isNotEmpty() && "ManuallyDrop" !in inspector.declaredTypeNames) {
        val elemTy = parsed.typeArgs[0].trim()
        if (elemTy.isNotEmpty() && elemTy != "*") {
            CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.manuallydrop.ManuallyDrop")
            return "ManuallyDrop.typeLayout(${resolveRustArrayElementLayoutExpr(null, elemTy, null)})"
        }
    }
    if (parsedSimple == "Wrapping" && parsed.typeArgs.isNotEmpty() && "Wrapping" !in inspector.declaredTypeNames) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val elemTy = parsed.typeArgs[0].trim()
        if (elemTy.isNotEmpty() && elemTy != "*") {
            CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.TransparentTypeLayout")
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.num.wrapping.Wrapping")
            return "TransparentTypeLayout(${resolveRustArrayElementLayoutExpr(null, elemTy, null)}, { Wrapping(it) }, { it.value })"
        }
    }
    if (parsedSimple == "NonNull" && "NonNull" !in inspector.declaredTypeNames) {
        CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.PrimitiveLayouts")
        return "PrimitiveLayouts.NON_NULL"
    }
    if (parsedSimple == "ConstPtr") {
        CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.PrimitiveLayouts")
        return "PrimitiveLayouts.CONST_PTR"
    }
    if (parsedSimple == "MutPtr") {
        CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.PrimitiveLayouts")
        return "PrimitiveLayouts.MUT_PTR"
    }
    val structSimple = clean.simpleKotlinTypeName()
    val structDecl = sameFileUniqueSimpleStruct(structSimple)
    if (structDecl != null) {
        if (!headerContext.rawAbiMode && isOpaqueFfiHandleStruct(structDecl)) {
            return "$structSimple.typeLayout()"
        }
        val computed = StructLayoutComputer.computeStructLayout(structDecl, this)
        if (computed != null && computed.requiredTypeLayoutParams.isEmpty() && structDecl.generics.params.isEmpty()) {
            return "$structSimple.TYPE_LAYOUT"
        }
        if (computed != null && computed.requiredTypeLayoutParams.isEmpty()) {
            return "$structSimple.typeLayout()"
        }
    }
    if (!headerContext.rawAbiMode && isOpaqueFfiHandleType(structSimple)) {
        return "$structSimple.typeLayout()"
    }
    CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.NativeHandleTypeLayout")
    return if (clean == "*" || clean.isBlank()) "NativeHandleTypeLayout()" else "NativeHandleTypeLayout<$clean>()"
}

internal fun KotlinJ2KEmitter.sameFileFixedWidthEnumLayout(renderedType: String): String? {
    val typeName = renderedType.substringAfterLast('.')
    if (typeName !in inspector.declaredTypeNames) return null
    if (renderedType != typeName && renderedType.substringBeforeLast('.') != headerContext.packageName) return null
    val enum = inspector.cLikeReprEnumsByName[typeName] ?: return null
    if (fixedWidthFieldlessEnumReprType(enum) == null) return null
    return "$renderedType.typeLayout()"
}

internal fun KotlinJ2KEmitter.resolveRenderedTypeLayoutExpr(targetKtRaw: String): String {
    val pointeeKt = targetKtRaw.trim().ifEmpty { "UByte" }
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val memPkg = "$coreNs.mem"
    lookupInScopeTypeLayoutLocal(pointeeKt, memPkg, allowUnqualified = true)?.let { return it }
    primitiveTypeLayoutExpression(pointeeKt)?.let { return it }
    rawPointerPointeeType(pointeeKt)?.let { innerPointee ->
        CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.PrimitiveLayouts")
        val factory = if (isMutRawPointerRenderedType(pointeeKt)) "mutPtrLayout" else "constPtrLayout"
        return "PrimitiveLayouts.$factory<$innerPointee>(${activeCfgProfile.pointerWidth}L)"
    }
    return resolveConcreteTypeLayoutExpr(pointeeKt, memPkg)
}

/**
 * Resolves the `TypeLayout<T>` expression for an element of a `RustArray<T>`, `SliceRef<T>`, or `SliceMut<T>`.
 */
internal fun KotlinJ2KEmitter.resolveRustArrayElementLayoutExpr(
    elemSynType: SynType?,
    elemRendered: String,
    selfTypeName: String?,
): String {
    val clean = elemRendered.trim()
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val memPkg = "$coreNs.mem"
    if (clean.isNotEmpty() && clean != "*") {
        primitiveTypeLayoutExpression(clean)?.let { return it }
    }
    val unwrapped = elemSynType?.let(::unwrapSynType)
    if (clean.startsWith("SliceRef<") || clean.startsWith("SliceMut<")) {
        CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.NativeHandleTypeLayout")
        return "NativeHandleTypeLayout<$clean>()"
    }
    if (!clean.startsWith("SliceRef<") && !clean.startsWith("SliceMut<") && unwrapped is SynType.Array) {
        val innerRendered = renderType(unwrapped.elem, selfTypeName).trim()
        val innerLayout = resolveRustArrayElementLayoutExpr(unwrapped.elem, innerRendered, selfTypeName)
        val staticLen = StructLayoutComputer.extractStaticIntLiteral(unwrapped.len)
        val lenExpr = staticLen?.toString() ?: renderUsize(unwrapped.len, "", selfTypeName)
        val lenIntArg = staticLen?.toString() ?: normalizeArrayLengthToIntExpr(lenExpr, unwrapped.len, selfTypeName)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
        return "RustArray.typeLayout($innerLayout, $lenIntArg)"
    }
    val parsed = clean.asKotlinRenderedType()
    val parsedSimple = parsed?.simpleName
    if (parsedSimple == "MaybeUninit" && parsed.typeArgs.isNotEmpty() && "MaybeUninit" !in inspector.declaredTypeNames) {
        val inner = parsed.typeArgs[0].trim()
        if (inner.isNotEmpty() && inner != "*") {
            CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.maybeuninit.MaybeUninit")
            return "MaybeUninit.typeLayout(${resolveRustArrayElementLayoutExpr(null, inner, selfTypeName)})"
        }
    }
    if (parsedSimple == "ManuallyDrop" && parsed.typeArgs.isNotEmpty() && "ManuallyDrop" !in inspector.declaredTypeNames) {
        val inner = parsed.typeArgs[0].trim()
        if (inner.isNotEmpty() && inner != "*") {
            CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.manuallydrop.ManuallyDrop")
            return "ManuallyDrop.typeLayout(${resolveRustArrayElementLayoutExpr(null, inner, selfTypeName)})"
        }
    }
    if (parsedSimple == "Wrapping" && parsed.typeArgs.isNotEmpty() && "Wrapping" !in inspector.declaredTypeNames) {
        val inner = parsed.typeArgs[0].trim()
        if (inner.isNotEmpty() && inner != "*") {
            CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.TransparentTypeLayout")
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.num.wrapping.Wrapping")
            return "TransparentTypeLayout(${resolveRustArrayElementLayoutExpr(null, inner, selfTypeName)}, { Wrapping(it) }, { it.value })"
        }
    }
    if (clean.isNotEmpty() && clean != "*") {
        lookupInScopeTypeLayoutLocal(clean, memPkg, allowUnqualified = true)?.let { return it }
        rawPointerPointeeType(clean)?.let { innerPointee ->
            CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.PrimitiveLayouts")
            val factory = if (isMutRawPointerRenderedType(clean)) "mutPtrLayout" else "constPtrLayout"
            return "PrimitiveLayouts.$factory<$innerPointee>(${activeCfgProfile.pointerWidth}L)"
        }
    }
    if (clean in activeTypeParamNames) {
        val candidate = StructLayoutComputer.typeLayoutParamName(clean)
        if (candidate in currentTypedLocals) return candidate
        CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.NativeHandleTypeLayout")
        return "NativeHandleTypeLayout<$clean>()"
    }
    if (unwrapped != null && unwrapped !is SynType.Slice) {
        StructLayoutComputer
            .layoutExprOfType(unwrapped, this)
            ?.takeUnless { "UnresolvedTypeLayout" in it }
            ?.let { return it }
    }
    return resolveConcreteTypeLayoutExpr(clean.ifEmpty { "Any?" }, memPkg)
}

internal fun KotlinJ2KEmitter.isRuntimeRustCharType(renderedType: String): Boolean {
    val charPackage = "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.char"
    if (renderedType == "$charPackage.RustChar") return true
    if (renderedType != "RustChar" || renderedType in inspector.declaredTypeNames) return false
    return importedSimpleNameToPkg[renderedType]?.let { it == charPackage } ?: headerContext.scalarChar
}

internal fun KotlinJ2KEmitter.primitiveTypeLayoutExpression(renderedType: String): String? {
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val clean = renderedType.trim()
    if (clean.endsWith("?") && isRuntimeRustCharType(clean.removeSuffix("?").trim())) {
        val primitiveLayouts = bindOrQualifyResolvedCrossSymbol("$coreNs.mem.PrimitiveLayouts")
        return "$primitiveLayouts.OPTION_RUST_CHAR"
    }
    if (isRuntimeRustCharType(clean)) {
        val primitiveLayouts = bindOrQualifyResolvedCrossSymbol("$coreNs.mem.PrimitiveLayouts")
        return "$primitiveLayouts.RUST_CHAR"
    }
    val layout =
        PRIMITIVE_LAYOUT_NAME_BY_KT_TYPE[clean.removePrefix("kotlin.")]
            ?: cNumberNamed(clean)?.let { resolveNumericKind(clean)?.name }
            ?: return null
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.PrimitiveLayouts")
    return "PrimitiveLayouts.$layout"
}

/**
 * Primitive arrays the library shows as a live `MutableList`: writes to the list reach the array.
 */
private val LIVE_VIEW_ARRAY_TYPES: Set<String> = setOf("UByteArray", "UIntArray", "ByteArray", "IntArray")
private const val LIVE_VIEW_CALL: String = ".intoRemainder()"

/**
 * The whole of the primitive array [renderedArray] as the `&mut [T]` that borrows it, or `null` where the library
 * has no such view for [arrayType]. The remainder of exact chunks one longer than the array is all of it, at any length.
 */
internal fun KotlinJ2KEmitter.renderLiveArrayView(renderedArray: String, arrayType: String?): String? {
    if (arrayType !in LIVE_VIEW_ARRAY_TYPES || headerContext.rawAbiMode) return null
    CoreIntrinsicLowering.registerCoreImport(this, "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.slice.chunksExactMut")
    val array = renderedArray.trim()
    if (LIVE_VIEW_CALL in array) return array
    return if (array.all { it.isLetterOrDigit() || it == '_' || it == '.' }) {
        "$array.chunksExactMut(($array.size + 1).toUsize())$LIVE_VIEW_CALL"
    } else {
        "($array).let { array -> array.chunksExactMut((array.size + 1).toUsize())$LIVE_VIEW_CALL }"
    }
}

/**
 * The type of `&mut array[range]`: a list over the array's own elements, where [arrayType] has a live view.
 */
internal fun liveArrayViewType(arrayType: String?): String? =
    arrayType
        ?.takeIf { it in LIVE_VIEW_ARRAY_TYPES }
        ?.let { PrimitiveArrayTypeCatalog.elemType(it, "Float") }
        ?.let { "MutableList<$it>" }

/**
 * Whether [expr] is a `&mut` borrow, so that what is written through it must reach the place it borrows.
 */
internal fun KotlinJ2KEmitter.isMutableBorrow(expr: Expr): Boolean {
    val source = unwrapParenOrGroupExpr(expr)
    if (source is Expr.Reference) return source.mutability != null
    return (sourceInitializerType(source)?.let(::unwrapSynType) as? SynType.Reference)?.mutability != null
}

/** Whether [argument] is lent to be written to, as a `&mut` or for a parameter of the type [parameter], which is one. */
internal fun KotlinJ2KEmitter.isLentForWriting(argument: Expr, parameter: SynType?): Boolean {
    if (isMutableBorrow(argument)) return true
    val declared = parameter ?: expressionTypes?.expectedOf(argument) ?: return false
    return (unwrapSynType(declared) as? SynType.Reference)?.mutability != null
}

/** The layout of the array that `MaybeUninit::uninit()` is the memory for, where the type of [call] tells its length. */
internal fun KotlinJ2KEmitter.uninitArrayLayout(call: Expr, selfTypeName: String?): String? {
    val array = expressionTypes?.uninitializedOf(call)?.let(::unwrapSynType) as? SynType.Array ?: return null
    return sourcePointerLayout(array, selfTypeName)
}

internal fun KotlinJ2KEmitter.tryExtractMutableArraySubsliceArg(
    argExpr: Expr,
    argIndex: Int,
    expectMutableList: () -> Boolean,
    indent: String,
    selfTypeName: String?,
    acquireCallFrameVar: () -> String,
    allowConstArrayPtr: Boolean = true,
): Triple<String, String, String>? {
    if (headerContext.rawAbiMode) return null
    tryExtractArrayPointerArg(argExpr, argIndex, indent, selfTypeName, acquireCallFrameVar)?.let { return it }
    if (allowConstArrayPtr) {
        tryExtractConstArrayPointerArg(argExpr, argIndex, indent, selfTypeName, acquireCallFrameVar)?.let { return it }
    }
    if (!expectMutableList()) tryExtractHeldArrayArg(argExpr, argIndex, indent, selfTypeName)?.let { return it }
    tryExtractWholeArrayWriteback(argExpr, argIndex, expectMutableList, indent, selfTypeName)?.let { return it }
    val refExpr = unwrapParenOrGroupExpr(argExpr) as? Expr.Reference ?: return null
    if (refExpr.mutability == null) return null
    val place = unwrapParenOrGroupExpr(refExpr.expr) as? Expr.Index ?: return null
    val rangeExpr = unwrapParenOrGroupExpr(place.index) as? Expr.Range ?: return null
    if (rangeExpr.start == null && rangeExpr.end == null) return null
    val baseTy = inferExprRenderedType(place.expr, selfTypeName)?.removeSuffix("?")?.trim() ?: return null
    val isStdVec = baseTy.asKotlinRenderedType()?.simpleName == "Vec" && "Vec" !in inspector.declaredTypeNames
    val isKotlinArray =
        baseTy in PRIMITIVE_ARRAY_TYPES ||
            baseTy == "CharArray" ||
            baseTy.startsWith("Array<")
    if (!isKotlinArray && !isStdVec) return null
    if (!headerContext.rawAbiMode && isStdVec && !expectMutableList()) return null
    val needsMutableList = isStdVec || expectMutableList()
    val base = renderExpr(place.expr, indent, selfTypeName)
    val baseAtom = if (isAtomicPostfixReceiver(place.expr, base)) base else "($base)"
    val start = rangeExpr.start?.let { renderKotlinBound(it, indent, selfTypeName) }
    val end = rangeExpr.end?.let { renderKotlinBound(it, indent, selfTypeName) }
    val startOffset = start ?: "0"
    val subVar = "subSlice$argIndex"
    if (isStdVec) {
        val toIdx =
            when {
                end == null -> {
                    recordMemberResolvedCoreExt("len")
                    "$baseAtom.len().toIndex()"
                }
                rangeExpr.limits is RangeLimits.Closed -> "($end + 1)"
                else -> end
            }
        val idxVar = "subIdx$argIndex"
        val destIdx = if (startOffset == "0") idxVar else "($startOffset) + $idxVar"
        return Triple(
            "val $subVar = $baseAtom.asSlice().subList($startOffset, $toIdx).toMutableList()",
            subVar,
            "for ($idxVar in $subVar.indices) $baseAtom.set(${if (startOffset == "0") destIdx else "($destIdx)"}.toUsize(), $subVar[$idxVar])",
        )
    }
    val op = if (rangeExpr.limits is RangeLimits.Closed) ".." else " until "
    val rangeStr =
        when {
            start != null && end != null -> "$start$op$end"
            start != null -> "$start until $baseAtom.size"
            else -> "0$op$end"
        }
    return if (needsMutableList) {
        val idxVar = "subIdx$argIndex"
        val destIdx = if (startOffset == "0") idxVar else "($startOffset) + $idxVar"
        Triple(
            "val $subVar = $baseAtom.slice($rangeStr).toMutableList()",
            subVar,
            "for ($idxVar in $subVar.indices) $baseAtom[$destIdx] = $subVar[$idxVar]",
        )
    } else {
        Triple(
            "val $subVar = $baseAtom.sliceArray($rangeStr)",
            subVar,
            "$subVar.copyInto($baseAtom, destinationOffset = $startOffset)",
        )
    }
}

/**
 * A whole primitive array borrowed as `&mut [T]`, for the element types [renderLiveArrayView] has no view of: the
 * callee writes a list, and the list is written back.
 */
private fun KotlinJ2KEmitter.tryExtractWholeArrayWriteback(
    argExpr: Expr,
    argIndex: Int,
    expectMutableList: () -> Boolean,
    indent: String,
    selfTypeName: String?,
): Triple<String, String, String>? {
    val source = unwrapParenOrGroupExpr(argExpr)
    val borrowed = if (source is Expr.Reference) unwrapParenOrGroupExpr(source.expr) else source
    val index = borrowed as? Expr.Index
    val wholeRange =
        index != null && (unwrapParenOrGroupExpr(index.index) as? Expr.Range)?.let { it.start == null && it.end == null } == true
    val place = if (index != null && wholeRange) unwrapParenOrGroupExpr(index.expr) else borrowed
    if (place !is Expr.Path && place !is Expr.Field) return null
    val arrayTy = inferExprRenderedType(place, selfTypeName)?.trim() ?: return null
    if (arrayTy !in PRIMITIVE_ARRAY_TYPES || liveArrayViewType(arrayTy) != null) return null
    if (!isMutableBorrow(argExpr) || !expectMutableList()) return null
    val array = renderExpr(place, indent, selfTypeName)
    val listVar = "subSlice$argIndex"
    val idxVar = "subIdx$argIndex"
    return Triple(
        "val $listVar = $array.toMutableList()",
        listVar,
        "for ($idxVar in $listVar.indices) $array[$idxVar] = $listVar[$idxVar]",
    )
}

internal fun KotlinJ2KEmitter.tryExtractMutableReferenceWritebackArg(
    argExpr: Expr,
    argIndex: Int,
    expectedParamRenderedType: String?,
    indent: String,
    selfTypeName: String?,
): Triple<String, String, String>? {
    val pointeeTy = mutableReferencePointeeType(expectedParamRenderedType) ?: return null
    val refExpr = unwrapParenOrGroupExpr(argExpr) as? Expr.Reference ?: return null
    if (refExpr.mutability == null) return null
    val place = unwrapParenOrGroupExpr(refExpr.expr)
    val localName = extractSingleSegmentLocalKotlinName(place)
    if (localName != null && localName in currentAddressableLocals) return null
    if (mutableReferencePointeeType(inferExprRenderedType(place, selfTypeName)) != null) return null
    val isSimpleAssignablePlace =
        place is Expr.Path ||
            (
                place is Expr.Field &&
                    unwrapParenOrGroupExpr(place.base).let { b ->
                        b is Expr.Path || b is Expr.Field
                    }
            )
    if (!isSimpleAssignablePlace) return null
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val layout =
        sourceInitializerType(place)?.let { sourcePointerLayout(it, selfTypeName) }
            ?: resolveNumericKind(pointeeTy)?.let { layoutExprForNumericKind(it, coreNs, "$coreNs.mem", this) }
            ?: return null
    val renderedPlace = renderExpr(place, indent, selfTypeName)
    if (renderedPlace.startsWith("MutRef(") || renderedPlace.startsWith("RustMutableReference(")) return null
    currentBlockUsesStackFrame = true
    val refVar = "mutRef$argIndex"
    return Triple(
        "val $refVar = $currentBlockStackFrameVar.alloc($layout, $renderedPlace)",
        refVar,
        "$renderedPlace = $refVar.read()",
    )
}

private fun KotlinJ2KEmitter.unwrapPtrCastChainToInnerRef(
    expr: Expr,
    selfTypeName: String?,
): Expr? {
    var cur = unwrapParenOrGroupExpr(expr)
    var ptrCastCount = 0
    var innermostPtrElem: SynType? = null
    while (cur is Expr.Cast) {
        val castTy = unwrapSynType(cur.ty)
        if (castTy !is SynType.Ptr) return null
        ptrCastCount++
        innermostPtrElem = unwrapSynType(castTy.elem)
        cur = unwrapParenOrGroupExpr(cur.expr)
    }
    (cur as? Expr.Reference)?.let { return unwrapParenOrGroupExpr(it.expr) }
    if (ptrCastCount >= 2 &&
        innermostPtrElem != null &&
        rawPointerPointeeType(inferExprRenderedType(cur, selfTypeName)) == null
    ) {
        val innermostKind = resolveNumericKind(renderType(innermostPtrElem, selfTypeName))
        val curKind = inferExprNumericKind(cur, selfTypeName)
        if (innermostKind != null && curKind == innermostKind) {
            return cur
        }
    }
    return null
}

internal fun KotlinJ2KEmitter.renderUnOpDerefPointerPunning(
    expr: Expr.Unary,
    indent: String,
    selfTypeName: String?,
): String? {
    val outerCast = unwrapParenOrGroupExpr(expr.expr) as? Expr.Cast ?: return null
    val dstPtr = unwrapSynType(outerCast.ty) as? SynType.Ptr ?: return null
    val dstPointee = unwrapSynType(dstPtr.elem)
    val srcInner = unwrapPtrCastChainToInnerRef(outerCast, selfTypeName) ?: return null
    if (dstPointee is SynType.Array) {
        val elemPath = unwrapSynType(dstPointee.elem) as? SynType.Path ?: return null
        val elemSegs = elemPath.path.segments.toList()
        val elemLastIdent = elemSegs.lastOrNull()?.ident?.toString()
        val elemRaw = elemLastIdent?.removePrefix("r#")
        if (elemRaw == "u8" || elemRaw == "c_uchar") {
            val srcKind = inferExprNumericKind(srcInner, selfTypeName)
            if (srcKind != null &&
                (
                    PrimitiveNumericOpCatalog.isFloatKind(srcKind) ||
                        srcKind == NumericKind.I128 ||
                        srcKind == NumericKind.U128 ||
                        "core" in headerContext.crateNamespaces
                )
            ) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                val subPkg =
                    if (PrimitiveNumericOpCatalog.isFloatKind(srcKind)) {
                        ".num.${PrimitiveNumericOpCatalog.floatSubpackage(srcKind)}"
                    } else {
                        ".num"
                    }
                val pkg = "$coreNs$subPkg"
                if (headerContext.packageName == pkg && currentEnclosingFunctionName == "toNeBytes") {
                    return null
                }
                val rval = renderExpr(srcInner, indent, selfTypeName)
                return renderIntToBytesMethodCall(rval, srcInner, srcKind, "to_ne_bytes", selfTypeName)
            }
        }
        return null
    }
    val dstKind = resolveNumericKind(renderType(dstPointee, selfTypeName)) ?: return null
    val srcKind = inferExprNumericKind(srcInner, selfTypeName) ?: return null
    val rval = renderExpr(srcInner, indent, selfTypeName)
    if (srcKind == dstKind) return rval
    val atom = if (isAtomicPostfixReceiver(srcInner, rval)) rval else "($rval)"
    return CoreIntrinsicLowering.renderScalarBitCast(this, srcKind.name.lowercase(), dstKind.name.lowercase(), rval, atom)
}

internal fun KotlinJ2KEmitter.renderFloatToBitsExpr(
    recvExpr: Expr,
    renderedRecv: String,
    recvKind: NumericKind,
): String? {
    val tmpl = activeRules().numericKindTemplates("floatToBitsTemplates")[recvKind] ?: return null
    val recvAtom = atomicRecvExpr(recvExpr, renderedRecv)
    return tmpl.render { if (it == "recv") recvAtom else null }
}

internal fun KotlinJ2KEmitter.tryRenderIntegerEndianCall(
    rawMethod: String,
    primKind: NumericKind,
    recvExpr: Expr,
    renderedRecv: String,
    guardSelfRecursion: Boolean,
    selfTypeName: String? = null,
): String? {
    if (!primKind.isIntegerNumericKind()) return null
    val ktMethod = PrimitiveNumericOpCatalog.endian128Methods[rawMethod] ?: return null
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val numPkg = "$coreNs.num"
    val ktType = numericKindToPureTypeName(primKind)
    if (ktMethod == "fromBe" || ktMethod == "fromLe") {
        if (primKind == NumericKind.U128 || primKind == NumericKind.I128) {
            if (guardSelfRecursion && headerContext.packageName == numPkg && currentEnclosingFunctionName == ktMethod) {
                return null
            }
            registerCoreMemberImport("num", ktMethod, skipIfSamePackage = true)
            registerCoreMemberImport("", ktType, skipIfSamePackage = true)
            return "$ktType.$ktMethod($renderedRecv)"
        }
        val fnName = "$ktMethod$ktType"
        if (guardSelfRecursion && headerContext.packageName == numPkg && currentEnclosingFunctionName == fnName) {
            return null
        }
        registerCoreMemberImport("num", fnName, skipIfSamePackage = true)
        return "$fnName($renderedRecv)"
    }
    if (guardSelfRecursion &&
        (headerContext.packageName == numPkg || selfTypeName == ktType) &&
        currentEnclosingFunctionName == ktMethod
    ) {
        return null
    }
    registerCoreMemberImport("num", ktMethod, skipIfSamePackage = true)
    val recvAtom = atomicRecvExpr(recvExpr, renderedRecv)
    return "$recvAtom.$ktMethod()"
}

private fun KotlinJ2KEmitter.renderFloatFromBitsArg(
    argExpr: Expr,
    renderExpectKind: NumericKind,
    castKind: NumericKind,
    targetOwner: String,
    indent: String,
    selfTypeName: String?,
): String {
    val saved = currentExpectedNumericKind
    currentExpectedNumericKind = renderExpectKind
    val argRendered =
        try {
            renderExpr(argExpr, indent, selfTypeName)
        } finally {
            currentExpectedNumericKind = saved
        }
    val bitsExpr =
        if (inferExprNumericKind(argExpr, selfTypeName) == castKind) {
            argRendered
        } else if (renderExpectKind == NumericKind.U32 && castKind == NumericKind.I32) {
            if (argRendered.endsWith(".toInt()")) argRendered else "${atomicRecvExpr(argExpr, argRendered)}.toInt()"
        } else if (renderExpectKind == NumericKind.U64 && castKind == NumericKind.I64) {
            if (argRendered.endsWith(".toLong()")) argRendered else "${atomicRecvExpr(argExpr, argRendered)}.toLong()"
        } else {
            coerceRenderedNumericExpr(argExpr, argRendered, castKind)
        }
    return "$targetOwner.fromBits($bitsExpr)"
}

/** The integer a `NonZeroU32` holds, for each of the library's `NonZero` integer types. */
internal fun KotlinJ2KEmitter.nonZeroPrimitiveKind(type: String?): NumericKind? =
    type
        ?.takeIf { it.startsWith("NonZero") && it != "NonZero" }
        ?.removePrefix("NonZero")
        ?.lowercase()
        ?.takeIf { it in PRIMITIVE_TYPE_NAMES }
        ?.let(::rustPrimitivePathNameToKind)

/**
 * `n.try_into()` where the result is a `NonZeroU32` or its like: of the integer itself, or of another `NonZero`, whose
 * integer is converted first, as the standard library does it.
 */
internal fun KotlinJ2KEmitter.renderNonZeroConversion(call: Expr.MethodCall, receiver: String): String? {
    if (call.method.cleanIdent() != "try_into") return null
    fun nameOf(type: SynType?): String? = type?.unqualifiedPath()?.lastCleanIdent()
    val source = nameOf(expressionTypes?.typeOf(call.receiver)) ?: return null
    val target = nonZeroPrimitiveKind(nameOf(expressionTypes?.payloadOf(call))) ?: return null
    val sourceNonZero = nonZeroPrimitiveKind(source)
    val number = sourceNonZero ?: rustPrimitivePathNameToKind(source) ?: return null
    val type = numericKindToPureTypeName(target)
    val value = if (sourceNonZero != null) "$receiver.get()" else receiver
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val function = "tryFromNonZero$type"
    val nonZero = requireNotNull(nameOf(expressionTypes?.payloadOf(call)))
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.num.nonzero.$function")
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.num.nonzero.$nonZero")
    val named = "map { $nonZero.newUnchecked(it.get()) }"
    if (number == target) return "$function($value).$named"
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.convert.num.tryFrom")
    return "$type.tryFrom($value).andThen(::$function).$named"
}

/** `NonZeroU64::try_from(x)` of an integer of the same kind, as [renderNonZeroConversion] writes it. */
internal fun KotlinJ2KEmitter.renderNonZeroTryFrom(call: Expr.Call, indent: String, selfTypeName: String?): String? {
    val (owner, function) =
        (unwrapExprParens(call.func) as? Expr.Path)
            ?.takeIf { it.qself == null }
            ?.path
            ?.cleanIdentStrings()
            ?.takeLast(2)
            ?.takeIf { it.size == 2 } ?: return null
    val target = nonZeroPrimitiveKind(owner)?.takeIf { function == "try_from" } ?: return null
    val argument = call.args.toList().singleOrNull() ?: return null
    if (inferExprNumericKind(argument, selfTypeName) != target) return null
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val conversion = "tryFromNonZero${numericKindToPureTypeName(target)}"
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.num.nonzero.$conversion")
    CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.num.nonzero.$owner")
    return "$conversion(${renderTypedNumericInitializer(argument, target, indent, selfTypeName)}).map { $owner.newUnchecked(it.get()) }"
}

internal val PRIMITIVE_TO_BYTES_METHODS: Set<String> = setOf("to_be_bytes", "to_le_bytes", "to_ne_bytes")
internal val PRIMITIVE_FROM_BYTES_METHODS: Set<String> = setOf("from_be_bytes", "from_le_bytes", "from_ne_bytes")

/**
 * `u32::to_be_bytes` or `Limb::from_le_bytes` named as a value: the function Kotlin's primitive does not have.
 */
internal fun KotlinJ2KEmitter.renderPrimitiveBytesFunction(ownerRaw: String, method: String): String? {
    val kind = rustPrimitivePathNameToKind(ownerRaw)?.takeIf { it.isIntegerNumericKind() } ?: return null
    if (kind == NumericKind.U128 || kind == NumericKind.I128) return null
    val type = numericKindToPureTypeName(kind)
    val isBigEndian = method.endsWith("_be_bytes") || (method.endsWith("_ne_bytes") && activeCfgProfile.targetEndian == "big")
    if (kind.isLibraryType) {
        val name = rustFunctionIdentToKotlin(method)
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.num.$name")
        if (!headerContext.rawAbiMode && method.startsWith("from_")) {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.SliceRef")
            return "{ bytes: SliceRef<UByte> -> $type.$name(bytes) }"
        }
        return if (method.startsWith("from_")) "{ bytes: UByteArray -> $type.$name(bytes) }" else "{ value: $type -> value.$name() }"
    }
    if (method.startsWith("from_")) {
        val value = primitiveFromBytesText(kind.name.lowercase(), isBigEndian, "bytes") ?: return null
        return if (!headerContext.rawAbiMode) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.SliceRef")
            "{ bytes: SliceRef<UByte> -> $value }"
        } else {
            "{ bytes: UByteArray -> $value }"
        }
    }
    val width = kind.name.drop(1).toInt() / 8
    val shifts = (0 until width).map { it * 8 }.let { if (isBigEndian) it.reversed() else it }
    val bits = if (width == 8) "toULong" else "toUInt"
    val value = if (type == "UInt" || type == "ULong") "value" else "value.$bits()"
    val elements = shifts.joinToString(", ") { if (it == 0) "$value.toUByte()" else "($value shr $it).toUByte()" }
    return if (!headerContext.rawAbiMode) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.PrimitiveLayouts")
        "{ value: $type -> RustArray.of(PrimitiveLayouts.U8, $elements) }"
    } else {
        "{ value: $type -> ubyteArrayOf($elements) }"
    }
}

internal data class StaticPrimitiveCallSpec(
    val primKind: NumericKind,
    val methodName: String,
    val turbofishType: SynType?,
)

internal fun KotlinJ2KEmitter.rustPrimitivePathNameToKind(raw: String): NumericKind? =
    directPrimitivePathNameToKind(raw) ?: aliasedPrimitiveKind(raw) ?: cNumberNamed(raw.removePrefix("r#"))?.takeUnless(::crateHasItsOwn)?.kind

/** The primitive an alias of an alias, or an alias of another module, stands for (`Limb` for `u64`). */

/** The primitive type that [raw] is another name for, or null where it is a type of its own. */
internal fun KotlinJ2KEmitter.aliasedPrimitiveKind(raw: String): NumericKind? {
    val alias = rustTypeIdentToKotlin(raw.removePrefix("r#"))
    val isAlias = alias in inspector.typeAliasTargets || alias in headerContext.crateTypeAliasTargetOwners
    return if (isAlias && alias !in inspector.declaredTypeNames - inspector.typeAliasTargets.keys) resolveNumericKind(alias) else null
}

private fun KotlinJ2KEmitter.directPrimitivePathNameToKind(raw: String): NumericKind? {
    var cur = raw.removePrefix("r#")
    val visited = hashSetOf<String>()
    val fixedKinds = activeRules().numericKindValMap("rustFixedScalarKinds")
    repeat(5) {
        fixedKinds[cur]?.let { kind -> return kind }
        when (cur) {
            "isize" -> return resolvePointerSizedNumericKind(signed = true)
            "usize" -> return resolvePointerSizedNumericKind(signed = false)
        }
        if (!visited.add(cur)) return null
        val aliasSyn =
            inspector.typeAliasTargets[cur]
                ?: inspector.typeAliasTargets[rustTypeIdentToKotlin(cur)]
                ?: return null
        val pathTy = unwrapSynType(aliasSyn) as? SynType.Path ?: return null
        if (pathTy.qself != null || pathTy.path.segments.len() != 1) return null
        val nextSeg = pathTy.path.segments.first() ?: return null
        if (nextSeg.arguments !is PathArguments.None) return null
        cur = nextSeg.ident.toString().removePrefix("r#")
    }
    return null
}

internal fun KotlinJ2KEmitter.resolvePrimitiveAssociatedConstKind(
    path: Path,
    qself: QSelf?,
    selfTypeName: String? = null,
): NumericKind? {
    val rawSegs = path.segments.toList()
    val segs = rawSegs.map { it.ident.toString().removePrefix("r#") }
    if (segs.isEmpty()) return null
    val allowedPrefixes = IGNORED_PATH_PREFIXES + setOf("core", "std", "primitive")
    val primKind =
        if (qself == null && segs.size >= 3 && segs[segs.size - 2] == "consts" && segs.dropLast(3).all { it in allowedPrefixes }) {
            rustPrimitivePathNameToKind(segs[segs.size - 3])?.takeIf(PrimitiveNumericOpCatalog::isFloatKind)
        } else {
            PrimitiveNumericOpCatalog.extractPrimitiveOwnerRawName(path, qself)?.let(::rustPrimitivePathNameToKind)
                ?: if (qself == null && segs.size == 2 && segs[0] == "Self") selfTypeName?.let(::resolveNumericKind) else null
        } ?: return null
    val isFloatConstsModule =
        qself == null && segs.size >= 3 && segs[segs.size - 2] == "consts" && segs.dropLast(3).all { it in allowedPrefixes }
    if (isFloatConstsModule) return primKind
    return when (segs.last()) {
        "BITS", "RADIX", "MANTISSA_DIGITS", "DIGITS" -> NumericKind.U32
        "MIN_EXP", "MAX_EXP", "MIN_10_EXP", "MAX_10_EXP" -> NumericKind.I32
        "MIN", "MAX", "EPSILON", "INFINITY", "NEG_INFINITY", "NAN" -> primKind
        else -> null
    }
}

internal fun KotlinJ2KEmitter.parseStaticPrimitiveCallSpec(
    expr: Expr.Call,
    selfTypeName: String? = null,
): StaticPrimitiveCallSpec? {
    val fnPath = expr.func as? Expr.Path ?: return null
    val segs = fnPath.path.segments.toList()
    if (segs.isEmpty()) return null
    val ownerRaw = PrimitiveNumericOpCatalog.extractPrimitiveOwnerRawName(fnPath.path, fnPath.qself) ?: return null
    val primKind =
        if (ownerRaw == "Self" && selfTypeName != null && (selfTypeName.startsWith("kotlin.") || selfTypeName !in inspector.declaredTypeNames)) {
            resolveNumericKind(selfTypeName)
        } else {
            rustPrimitivePathNameToKind(ownerRaw)
        } ?: return null
    val angleArgs = (segs.last().arguments as? PathArguments.AngleBracketed)?.args?.toList()
    val turbofishType = angleArgs?.firstNotNullOfOrNull { (it as? GenericArgument.TypeArg)?.type }
    val lastIdent = segs.last().ident.toString()
    val methodName = lastIdent.removePrefix("r#")
    return StaticPrimitiveCallSpec(primKind = primKind.inRust(activeCfgProfile), methodName = methodName, turbofishType = turbofishType)
}

internal fun KotlinJ2KEmitter.inferPrimitiveOpReturnRenderedType(
    recvKind: NumericKind,
    rawMethod: String,
    turbofishType: SynType?,
    selfTypeName: String?,
): String? =
    PrimitiveNumericOpCatalog.inferReturnRenderedType(this, recvKind, rawMethod, turbofishType, selfTypeName)

internal fun KotlinJ2KEmitter.renderStaticPrimitiveCall(
    expr: Expr.Call,
    nonUnitArgs: List<Expr>,
    indent: String,
    selfTypeName: String?,
): String? {
    val spec = parseStaticPrimitiveCallSpec(expr, selfTypeName) ?: return null
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    if (spec.methodName == "from_bits" && spec.turbofishType == null && nonUnitArgs.size == 1) {
        activeRules().floatFromBitsSpecsByKind[spec.primKind]?.let { fb ->
            val owner = if (fb.owner == "{f32Type}") kotlinF32TypeName() else fb.owner
            return renderFloatFromBitsArg(nonUnitArgs[0], fb.renderExpectKind, fb.castKind, owner, indent, selfTypeName)
        }
    }
    if (spec.methodName in PRIMITIVE_TO_BYTES_METHODS && spec.turbofishType == null && nonUnitArgs.size == 1) {
        val value = nonUnitArgs[0]
        val rendered =
            withExpectedTargetAndKind(numericKindToPureTypeName(spec.primKind), spec.primKind) {
                renderTypedNumericInitializer(value, spec.primKind, indent, selfTypeName)
            }
        return renderIntToBytesMethodCall(rendered, value, spec.primKind, spec.methodName, selfTypeName)
    }
    if (spec.methodName == "from_str_radix" && spec.turbofishType == null && nonUnitArgs.size == 2) {
        if (PrimitiveNumericOpCatalog.isFloatKind(spec.primKind)) return null
        val ktType = numericKindToPureTypeName(spec.primKind)
        val radixFn = "rustFromStrRadix$ktType"
        if (headerContext.packageName == "$coreNs.num" && currentEnclosingFunctionName == radixFn) {
            return null
        }
        if (headerContext.packageName != "$coreNs.num") {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.num.$radixFn")
        }
        if ((spec.primKind == NumericKind.I128 || spec.primKind == NumericKind.U128) && headerContext.packageName != coreNs) {
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.$ktType")
        }
        usesSourceResult = true
        val savedKind = currentExpectedNumericKind
        val savedParse = currentExpectedParseTargetType
        val srcRendered =
            try {
                currentExpectedNumericKind = null
                currentExpectedParseTargetType = "String"
                renderExpr(nonUnitArgs[0], indent, selfTypeName)
            } finally {
                currentExpectedNumericKind = savedKind
                currentExpectedParseTargetType = savedParse
            }
        val radixRendered =
            try {
                currentExpectedNumericKind = NumericKind.U32
                currentExpectedParseTargetType = null
                renderExpr(nonUnitArgs[1], indent, selfTypeName)
            } finally {
                currentExpectedNumericKind = savedKind
                currentExpectedParseTargetType = savedParse
            }
        val radixArg = coerceNumericArgIfNeeded(nonUnitArgs[1], radixRendered, NumericKind.U32, selfTypeName)
        return "$radixFn($srcRendered, $radixArg)"
    }
    if (nonUnitArgs.isEmpty()) return null
    val savedKind = currentExpectedNumericKind
    val recvRendered =
        try {
            currentExpectedNumericKind = spec.primKind
            renderExpr(nonUnitArgs[0], indent, selfTypeName)
        } finally {
            currentExpectedNumericKind = savedKind
        }
    val extraExprs = nonUnitArgs.drop(1)
    val extraExpectedKind = PrimitiveNumericOpCatalog.expectedExtraArgKind(spec.methodName, spec.primKind)
    val savedParseTarget = currentExpectedParseTargetType
    val extraRendered =
        try {
            currentExpectedNumericKind = extraExpectedKind
            currentExpectedParseTargetType = extraExpectedKind.let(::numericKindToPureTypeName)
            extraExprs.map { renderExpr(it, indent, selfTypeName) }
        } finally {
            currentExpectedNumericKind = savedKind
            currentExpectedParseTargetType = savedParseTarget
        }
    if (spec.methodName == "to_bits" && spec.turbofishType == null && extraExprs.isEmpty()) {
        renderFloatToBitsExpr(nonUnitArgs[0], recvRendered, spec.primKind)?.let { return it }
    }
    if (spec.turbofishType == null &&
        extraExprs.isEmpty() &&
        spec.methodName in PrimitiveNumericOpCatalog.endian128Methods &&
        spec.primKind.isIntegerNumericKind()
    ) {
        return tryRenderIntegerEndianCall(
            rawMethod = spec.methodName,
            primKind = spec.primKind,
            recvExpr = nonUnitArgs[0],
            renderedRecv = recvRendered,
            guardSelfRecursion = true,
            selfTypeName = selfTypeName,
        )
    }
    return renderConcretePrimitiveOp(
        recvKind = spec.primKind,
        rawMethod = spec.methodName,
        recvExpr = nonUnitArgs[0],
        renderedRecv = recvRendered,
        extraExprs = extraExprs,
        renderedExtras = extraRendered,
        turbofishType = spec.turbofishType,
        selfTypeName = selfTypeName,
    )
}

internal fun KotlinJ2KEmitter.renderConcreteNumericMethodCall(
    expr: Expr.MethodCall,
    receiver: String,
    rawMethod: String,
    nonUnitArgs: List<Expr>,
    renderedValueArgs: List<String>,
    typeArgs: String,
    indent: String,
    selfTypeName: String?,
): String? {
    val recvKind = inferExprNumericKind(expr.receiver, selfTypeName) ?: return null
    val tfArgs = expr.turbofish?.args?.toList()
    val tfType = tfArgs?.firstNotNullOfOrNull { (it as? GenericArgument.TypeArg)?.type }
    if (typeArgs.isNotEmpty() && rawMethod != "to_int_unchecked") return null
    return renderConcretePrimitiveOp(
        recvKind = recvKind,
        rawMethod = rawMethod,
        recvExpr = expr.receiver,
        renderedRecv = receiver,
        extraExprs = nonUnitArgs,
        renderedExtras = renderedValueArgs,
        turbofishType = tfType,
        selfTypeName = selfTypeName,
    )
}

private fun KotlinJ2KEmitter.renderConcretePrimitiveOp(
    recvKind: NumericKind,
    rawMethod: String,
    recvExpr: Expr,
    renderedRecv: String,
    extraExprs: List<Expr>,
    renderedExtras: List<String>,
    turbofishType: SynType?,
    selfTypeName: String?,
): String? {
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val recvAtom = if (isAtomicPostfixReceiver(recvExpr, renderedRecv)) renderedRecv else "($renderedRecv)"
    return ConcretePrimitiveOpEmitter(
        emitter = this,
        coreNs = coreNs,
        recvKind = recvKind,
        recvAtom = recvAtom,
        renderedRecv = renderedRecv,
        extraExprs = extraExprs,
        renderedExtras = renderedExtras,
        turbofishType = turbofishType,
        selfTypeName = selfTypeName,
    ).render(rawMethod)
}

internal fun KotlinJ2KEmitter.resolveLibmNamespace(coreNs: String): String {
    val pkg = headerContext.packageName?.trim().orEmpty()
    val defaultLibm = "io.github.kotlinmania.rustlang.libm"
    if (pkg == defaultLibm || pkg.startsWith("$defaultLibm.")) {
        return defaultLibm
    }
    val rawLibm = headerContext.crateNamespaces["libm"]?.trim()?.removeSuffix(".")
    if (!rawLibm.isNullOrEmpty()) return rawLibm
    return if (coreNs.endsWith(".core")) "${coreNs.removeSuffix(".core")}.libm" else defaultLibm
}
