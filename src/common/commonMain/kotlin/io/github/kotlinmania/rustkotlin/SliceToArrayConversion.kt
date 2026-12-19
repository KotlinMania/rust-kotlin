package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.RangeLimits
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType

/**
 * An array type a slice is converted to by `try_into`: `[u8; 16]`, `&[u8; 16]` or `&mut [u8; 16]`.
 *
 * The array a `&mut` borrow converts to is the slice itself, so that what is written to it is written to the slice.
 */
internal data class SliceConversionTarget(
    val renderedType: String,
    val length: String,
)

/**
 * What each `try_into()` call makes. Two calls that read alike are equal expressions, so a call is told by which one it is.
 */
internal class SliceConversionTargets {
    private val entries = mutableListOf<Pair<Expr.MethodCall, SliceConversionTarget>>()

    operator fun get(conversion: Expr.MethodCall): SliceConversionTarget? = entries.lastOrNull { it.first === conversion }?.second

    operator fun set(conversion: Expr.MethodCall, target: SliceConversionTarget) {
        entries += conversion to target
    }

    operator fun contains(conversion: Expr.MethodCall): Boolean = get(conversion) != null
}

/**
 * The integer constants a crate declares and the array types its functions, tuple structs and enum variants take.
 *
 * An array length is named where the array type is written, which need not be the module the array is made in, so it is
 * read as a number.
 */
internal class CrateArrayTypes(
    private val sources: List<Pair<String, String>>,
) {
    internal class ArrayType(
        val element: SynType,
        val length: Long,
        val isMutableBorrow: Boolean,
        val isBorrow: Boolean = false,
    )

    private class Declared<T>(
        val module: List<String>,
        val value: T,
    )

    private val constants = linkedMapOf<String, MutableList<Declared<Expr>>>()
    private val aliases = linkedMapOf<String, MutableList<Declared<SynType>>>()
    private val parameters = linkedMapOf<String, MutableList<Declared<List<SynType>>>>()
    private val read: Unit by lazy(LazyThreadSafetyMode.NONE) {
        for ((path, text) in sources) {
            val segments = path.removeSuffix(".rs").split('/')
            val module = if (segments.last() in setOf("lib", "main", "mod")) segments.dropLast(1) else segments
            recognizeRustOrNull(text)?.file?.items?.let { readItems(it, module) }
        }
    }

    private fun readItems(items: List<Item>, module: List<String>) {
        for (item in items) {
            when (item) {
                is Item.Const -> constants.add(item.ident.cleanIdent(), module, item.expr)
                is Item.ItemType -> aliases.add(item.ident.cleanIdent(), module, item.ty)
                is Item.Fn -> parameters.add(item.sig.cleanFnName(), module, item.sig.parameterTypes())
                is Item.Struct -> parameters.add(item.ident.cleanIdent(), module, item.fields.unnamedTypes())
                is Item.Enum ->
                    for (variant in item.variants.toList().filterNot { isDocOnlyCfgAttribute(it.attrs) }) {
                        parameters.add("${item.ident.cleanIdent()}::${variant.ident.cleanIdent()}", module, variant.fields.unnamedTypes())
                    }
                is Item.Impl -> {
                    val owner = (unwrapSynType(item.selfType) as? SynType.Path)?.path?.lastIdentText() ?: continue
                    for (member in item.items) {
                        if (member is ImplItem.Fn) {
                            parameters.add("$owner::${member.sig.cleanFnName()}", module, member.sig.parameterTypes())
                        }
                    }
                }
                is Item.Mod -> (item.content as? ModContent.Inline)?.let { readItems(it.items, module + item.ident.cleanIdent()) }
                else -> Unit
            }
        }
    }

    private fun <T> MutableMap<String, MutableList<Declared<T>>>.add(name: String, module: List<String>, value: T) {
        getOrPut(name) { mutableListOf() } += Declared(module, value)
    }

    private fun Signature.parameterTypes(): List<SynType> =
        inputs.toList().filterIsInstance<FnArg.Typed>().map { it.patType.ty }

    private fun Fields.unnamedTypes(): List<SynType> =
        (this as? Fields.Unnamed)
            ?.fields
            ?.unnamed
            ?.toList()
            ?.map { it.ty }
            .orEmpty()

    /** The array type parameter [index] of the function or variant [callee] takes, where every one of that name agrees. */
    fun parameter(callee: List<String>, index: Int): ArrayType? {
        read
        val candidates = parameters[callee.takeLast(2).joinToString("::")] ?: parameters[callee.last()]
        val types =
            candidates
                ?.mapNotNull { declared -> declared.value.getOrNull(index)?.let { resolve(it, declared.module) } }
                .orEmpty()
        return types.firstOrNull()?.takeIf { first ->
            types.all { it.length == first.length && it.isBorrow == first.isBorrow && it.isMutableBorrow == first.isMutableBorrow }
        }
    }

    fun resolve(type: SynType, module: List<String>?, depth: Int = 0): ArrayType? {
        read
        if (depth > MAX_DEPTH) return null
        return when (val core = unwrapSynType(type)) {
            is SynType.Reference ->
                resolve(core.elem, module, depth + 1)?.let {
                    ArrayType(it.element, it.length, isMutableBorrow = core.mutability != null, isBorrow = true)
                }
            is SynType.Array -> lengthOf(core.len, module)?.let { ArrayType(core.elem, it, isMutableBorrow = false, isBorrow = false) }
            is SynType.Path -> {
                val segments = core.unqualifiedPath()?.cleanIdentStrings() ?: return null
                aliases.named(segments, module).singleOrNull()?.let { resolve(it.value, it.module, depth + 1) }
            }
            else -> null
        }
    }

    private fun lengthOf(expr: Expr, module: List<String>?, depth: Int = 0): Long? {
        if (depth > MAX_DEPTH) return null
        return when (val core = unwrapExprParens(expr)) {
            is Expr.Lit -> (core.lit as? Lit.Int)?.value?.base10Digits()?.toLongOrNull()
            is Expr.Cast -> lengthOf(core.expr, module, depth + 1)
            is Expr.Path ->
                constants
                    .named(core.path.cleanIdentStrings(), module)
                    .map { lengthOf(it.value, it.module, depth + 1) }
                    .distinct()
                    .singleOrNull()
            is Expr.Binary -> {
                val left = lengthOf(core.left, module, depth + 1) ?: return null
                val right = lengthOf(core.right, module, depth + 1) ?: return null
                when (core.op) {
                    is BinOp.Add -> left + right
                    is BinOp.Sub -> left - right
                    is BinOp.Mul -> left * right
                    is BinOp.Div -> if (right == 0L) null else left / right
                    else -> null
                }
            }
            else -> null
        }
    }

    /** What [segments] names in [module]: the declaration of that module, of the module the path goes through, or any. */
    private fun <T> Map<String, List<Declared<T>>>.named(segments: List<String>, module: List<String>?): List<Declared<T>> {
        val declared = this[segments.last()].orEmpty()
        val through = segments.dropLast(1).lastOrNull { it !in setOf("self", "super", "crate") }
        val narrowed = if (through != null) declared.filter { it.module.lastOrNull() == through } else declared.filter { it.module == module }
        return narrowed.ifEmpty { declared }
    }

    private companion object {
        const val MAX_DEPTH = 8
    }
}

private val CONVERSION_RESULT_METHODS: Set<String> =
    setOf("map_err", "ok", "unwrap", "unwrap_unchecked", "unwrap_or_else", "expect", "or", "or_else")

/** The `try_into()` call whose value, once `?`, `unwrap()` and the like are taken off, is [expr]. */
internal fun KotlinJ2KEmitter.conversionCallOf(expr: Expr): Expr.MethodCall? {
    var current = unwrapParenOrGroupExpr(expr)
    while (true) {
        current =
            when (current) {
                is Expr.Try -> unwrapParenOrGroupExpr(current.expr)
                is Expr.MethodCall -> {
                    val method = current.method.cleanIdent()
                    if (method == "try_into" && current.args.isEmpty() && (current.turbofish == null || convertedArray(current) != null)) return current
                    if (method !in CONVERSION_RESULT_METHODS) return null
                    unwrapParenOrGroupExpr(current.receiver)
                }
                else -> return null
            }
    }
}

/** The `[T; N]` of `<[T; N]>::try_from(slice)`, which is read as `slice.try_into::<[T; N]>()`. */
private fun KotlinJ2KEmitter.convertedArray(conversion: Expr.MethodCall): SynType? = conversion.firstTurbofishTypeArg()?.takeIf { declaredArray(it) != null }

/** What a slice becomes when it is converted to [type], or null where [type] is no array of a known length. */
internal fun KotlinJ2KEmitter.sliceConversionTarget(type: SynType, selfTypeName: String?): SliceConversionTarget? {
    val ref = unwrapSynType(type) as? SynType.Reference
    val isBorrow = ref != null
    val isMutableBorrow = ref?.mutability != null
    val declared = declaredArray(type)
    if (declared != null) {
        val length = renderKotlinBound(declared.len, "", selfTypeName)
        return SliceConversionTarget(arrayTypeOf(declared.elem, isBorrow, isMutableBorrow, selfTypeName), length)
    }
    val array = crateArrayTypes()?.resolve(type, null) ?: return null
    return SliceConversionTarget(
        arrayTypeOf(array.element, array.isBorrow || isBorrow, array.isMutableBorrow || isMutableBorrow, selfTypeName),
        array.length.toString(),
    )
}

/** The array [type] is or borrows, through the aliases this file declares. */

/** The array type [type] is, under any alias of this file. Null for a reference to an array. */
internal fun KotlinJ2KEmitter.declaredValueArray(type: SynType): SynType.Array? =
    if (unwrapSynType(type) is SynType.Reference) null else declaredArray(type)

/** The array type [type] is or refers to, under any alias of the crate. */
internal fun KotlinJ2KEmitter.declaredArray(type: SynType, depth: Int = 0): SynType.Array? =
    when (val core = unwrapSynType(type)) {
        is SynType.Reference -> declaredArray(core.elem, depth + 1)
        is SynType.Array -> core
        is SynType.Path -> {
            val name = core.unqualifiedPath()?.singleSegment()?.cleanIdent()
            val aliased = name?.let { aliasTarget(rustTypeIdentToKotlin(it)) }
            if (aliased == null || depth > MAX_ALIAS_DEPTH) null else declaredArray(aliased, depth + 1)
        }
        else -> null
    }

private const val MAX_ALIAS_DEPTH = 8

private fun KotlinJ2KEmitter.arrayTypeOf(
    element: SynType,
    isBorrow: Boolean,
    isMutableBorrow: Boolean,
    selfTypeName: String?,
): String {
    val elementType = renderType(element, selfTypeName)
    if (!headerContext.rawAbiMode) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        return when {
            isMutableBorrow -> {
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.SliceMut")
                "SliceMut<$elementType>"
            }
            isBorrow -> {
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.SliceRef")
                "SliceRef<$elementType>"
            }
            else -> {
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
                "RustArray<$elementType>"
            }
        }
    }
    val array = PrimitiveArrayTypeCatalog.arrayTypeForElem(elementType)
    return when {
        !isMutableBorrow -> array ?: "List<$elementType>"
        array != null -> liveArrayViewType(array) ?: array
        else -> "MutableList<$elementType>"
    }
}

private fun KotlinJ2KEmitter.crateArrayTypes(): CrateArrayTypes? =
    CrateFnAstRegistry.lookupArrayTypes(headerContext.crateFnAstRegistryKey)

/** Records that the `try_into()` in [initializer] makes a value of [type]. */
internal fun KotlinJ2KEmitter.recordSliceConversion(initializer: Expr, type: SynType?, selfTypeName: String?) {
    if (type == null || conversionCallOf(initializer) == null) return
    sliceConversionTarget(type, selfTypeName)?.let { recordSliceConversion(initializer, it) }
}

internal fun KotlinJ2KEmitter.recordSliceConversion(initializer: Expr, target: SliceConversionTarget) {
    val conversion = conversionCallOf(initializer) ?: return
    if (conversion !in sliceConversionTargets) sliceConversionTargets[conversion] = target
}

/** Records what the `try_into()` a function ends with makes, from the type the function returns. */
internal fun KotlinJ2KEmitter.recordReturnedSliceConversion(tail: Expr, selfTypeName: String?) {
    val returned = currentEnclosingReturnSynType?.let(::unwrapSynType) ?: return
    recordSliceConversion(tail, returned, selfTypeName)
    val payload =
        (
            (returned as? SynType.Path)
                ?.path
                ?.segments
                ?.last()
                ?.arguments as? PathArguments.AngleBracketed
        )?.args
    recordSliceConversion(tail, (payload?.toList()?.firstOrNull() as? GenericArgument.TypeArg)?.type, selfTypeName)
}

/** Records what the `try_into()` in [initializer] makes, from the first place [uses] takes the local [rawLocal]. */
internal fun KotlinJ2KEmitter.recordSliceConversionFromUse(
    initializer: Expr,
    rawLocal: String?,
    uses: List<Stmt>,
    selfTypeName: String?,
) {
    val conversion = conversionCallOf(initializer) ?: return
    if (rawLocal == null || conversion in sliceConversionTargets) return
    var found: SliceConversionTarget? = null

    fun isLocal(expr: Expr): Boolean {
        val place = unwrapParenOrGroupExpr(expr)
        return singlePlainPathCleanIdent(if (place is Expr.Reference) place.expr else place) == rawLocal
    }
    val visitor =
        object : ScopedBlockAstVisitor() {
            override fun visitExprCall(e: Expr.Call) {
                e.args.toList().forEachIndexed { index, arg ->
                    if (found == null && isLocal(arg)) found = calleeArrayParameter(e, index, selfTypeName)
                }
                super.visitExprCall(e)
            }

            override fun visitExprStruct(e: Expr.Struct) {
                for (field in e.fields.toList()) {
                    if (found == null && isLocal(field.expr)) found = structFieldArray(e, field.member, selfTypeName)
                }
                super.visitExprStruct(e)
            }
        }
    for (stmt in uses) {
        if (found != null) break
        visitor.visitStmt(stmt)
    }
    found?.let { sliceConversionTargets[conversion] = it }
}

private fun KotlinJ2KEmitter.calleeArrayParameter(call: Expr.Call, index: Int, selfTypeName: String?): SliceConversionTarget? {
    resolveCalleeExprParamSynType(call.func, index, selfTypeName)?.let { return sliceConversionTarget(it, selfTypeName) }
    val path = (unwrapParenOrGroupExpr(call.func) as? Expr.Path)?.takeIf { it.qself == null }?.path ?: return null
    val callee = path.cleanIdentStrings().map { if (it == "Self") selfTypeName?.simpleKotlinTypeName() ?: it else it }
    val array = crateArrayTypes()?.parameter(callee, index) ?: return null
    return SliceConversionTarget(arrayTypeOf(array.element, array.isBorrow, array.isMutableBorrow, selfTypeName), array.length.toString())
}

internal fun KotlinJ2KEmitter.structFieldArray(
    literal: Expr.Struct,
    member: Member,
    selfTypeName: String?,
): SliceConversionTarget? {
    val field = (member as? Member.Named)?.ident?.cleanIdent()?.let(::rustFieldIdentToKotlin) ?: return null
    val raw = literal.path.lastIdentText() ?: return null
    val owner = if (raw == "Self") selfTypeName?.simpleKotlinTypeName() ?: return null else rustTypeIdentToKotlin(raw)
    val type =
        inspector.structFieldSynTypesByType[owner]?.get(field)
            ?: CrateFnAstRegistry.lookupStructFieldSynType(headerContext.crateFnAstRegistryKey, owner, field)
            ?: return null
    return sliceConversionTarget(type, selfTypeName)
}

/**
 * `slice.try_into()` for an array type: the array where the slice has its length, or the error Rust gives where it has not.
 */
internal fun KotlinJ2KEmitter.renderSliceConversion(conversion: Expr.MethodCall, indent: String, selfTypeName: String?): String? {
    val target = targetOfSliceConversion(conversion) ?: return null
    val result = sourceResultName()
    val error = sliceConversionErrorType()
    val types = "<${target.renderedType}, $error>"
    val (slice, value) = renderConvertedSlice(conversion.receiver, target, indent, selfTypeName)
    val localName = allocateNonShadowingSliceLocal()
    val replacedValue = value.replaceSlicePlaceholder(localName)
    val recvSimple =
        inferExprRenderedType(conversion.receiver, selfTypeName)
            ?.removeSuffix("?")
            ?.trim()
            ?.asKotlinRenderedType()
            ?.simpleName
    val lenExpr =
        if (!headerContext.rawAbiMode && (recvSimple == null || recvSimple in setOf("SliceRef", "SliceMut", "RustArray"))) {
            "$localName.len.toInt()"
        } else {
            "$localName.size"
        }
    return "run { val $localName = $slice; " +
        "if ($lenExpr == ${target.length}) $result.Ok$types($replacedValue) else $result.Err$types($error(Unit)) }"
}

/** `slice.try_into().unwrap()` for an array type, which Rust panics on where the length differs. */
internal fun KotlinJ2KEmitter.renderUnwrappedSliceConversion(
    conversion: Expr.MethodCall,
    indent: String,
    selfTypeName: String?,
): String? {
    val target = targetOfSliceConversion(conversion) ?: return null
    val (slice, value) = renderConvertedSlice(conversion.receiver, target, indent, selfTypeName)
    if (isRangeOfLength(conversion.receiver, target.length, selfTypeName)) return value.replaceFirst("slice", slice)
    val localName = allocateNonShadowingSliceLocal()
    val replacedValue = value.replaceSlicePlaceholder(localName)
    val recvSimple =
        inferExprRenderedType(conversion.receiver, selfTypeName)
            ?.removeSuffix("?")
            ?.trim()
            ?.asKotlinRenderedType()
            ?.simpleName
    val lenExpr =
        if (!headerContext.rawAbiMode && (recvSimple == null || recvSimple in setOf("SliceRef", "SliceMut", "RustArray"))) {
            "$localName.len.toInt()"
        } else {
            "$localName.size"
        }
    return "run { val $localName = $slice; check($lenExpr == ${target.length}); $replacedValue }"
}

private fun KotlinJ2KEmitter.allocateNonShadowingSliceLocal(): String {
    if (scopeBuilder.resolveLocalKotlinName("slice") == null && "slice" !in currentTypedLocals) return "slice"
    return generateSequence(0) { it + 1 }
        .map { if (it == 0) "sliceValue" else "sliceValue$it" }
        .first { candidate -> scopeBuilder.resolveLocalKotlinName(candidate) == null && candidate !in currentTypedLocals }
}

private fun String.replaceSlicePlaceholder(localName: String): String =
    replace(Regex("""\bslice\b"""), localName)

/**
 * What [conversion] makes: what a place beside it says, or else what rustc infers. The inference does not tell an array
 * from a borrow of one, so a slice that is borrowed to be written is left to the places.
 */
private fun KotlinJ2KEmitter.targetOfSliceConversion(conversion: Expr.MethodCall): SliceConversionTarget? {
    sliceConversionTargets[conversion]?.let { return it }
    if (conversion.method.cleanIdent() != "try_into") return null
    convertedArray(conversion)?.let { return sliceConversionTarget(it, null) }
    val types = expressionTypes ?: return null
    val source = types.typeOf(conversion.receiver) as? SynType.Reference ?: return null
    val array = types.payloadOf(conversion) as? SynType.Array ?: return null
    if (source.elem !is SynType.Slice) return null
    if (source.mutability == null) return sliceConversionTarget(array, null)
    return if (types.onlyBorrows(conversion)) sliceConversionTarget(source.copy(elem = array), null) else null
}

internal fun KotlinJ2KEmitter.sliceConversionResultType(conversion: Expr.MethodCall): String? =
    targetOfSliceConversion(conversion)?.let { "${sourceResultName()}<${it.renderedType}, ${sliceConversionErrorType()}>" }

private fun KotlinJ2KEmitter.sliceConversionErrorType(): String =
    bindOrQualifyResolvedCrossSymbol("${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.array.TryFromSliceError")

private fun KotlinJ2KEmitter.renderConvertedSlice(
    receiver: Expr,
    target: SliceConversionTarget,
    indent: String,
    selfTypeName: String?,
): Pair<String, String> {
    val rendered = withExpectedTargetAndKind(null, null) { renderExpr(receiver, indent, selfTypeName) }
    val slice = if (isAtomicPostfixReceiver(receiver, rendered)) rendered else "($rendered)"
    val type = inferExprRenderedType(receiver, selfTypeName)?.removeSuffix("?")?.trim()
    val value =
        when {
            !headerContext.rawAbiMode && target.renderedType.startsWith("RustArray<") -> {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
                "RustArray.fromSliceCopy(slice)"
            }
            !headerContext.rawAbiMode && (target.renderedType.startsWith("SliceRef<") || target.renderedType.startsWith("SliceMut<")) -> "slice"
            type == target.renderedType -> if (type in PRIMITIVE_ARRAY_TYPES) "slice.copyOf()" else "slice"
            target.renderedType in PRIMITIVE_ARRAY_TYPES -> "slice.${PrimitiveArrayTypeCatalog.toArrayMethodName(target.renderedType)}()"
            type in PRIMITIVE_ARRAY_TYPES -> renderLiveArrayView("slice", type) ?: "slice.toMutableList()"
            else -> "slice"
        }
    return slice to value
}

/** Whether [expr] is `place[..n]` for the length [n][length], which has that length or panics by itself. */
private fun KotlinJ2KEmitter.isRangeOfLength(expr: Expr, length: String, selfTypeName: String?): Boolean {
    val source = unwrapParenOrGroupExpr(expr)
    val place = (if (source is Expr.Reference) unwrapParenOrGroupExpr(source.expr) else source) as? Expr.Index ?: return false
    val range = unwrapParenOrGroupExpr(place.index) as? Expr.Range ?: return false
    if (range.limits is RangeLimits.Closed) return false
    val end = range.end?.let { renderKotlinBound(it, "", selfTypeName) } ?: return false
    val start = range.start?.let { renderKotlinBound(it, "", selfTypeName) } ?: "0"
    if (start == "0") return end == length
    val bounds = listOf(start, end, length).map { it.toLongOrNull() ?: return false }
    return bounds[1] - bounds[0] == bounds[2]
}

/**
 * A mutable slice lent as `&mut [T; N]`, where that is a primitive array of its own: the callee writes the array, and the
 * array is written back to the slice.
 */
internal fun KotlinJ2KEmitter.tryExtractMutableSliceAsArrayArg(
    argExpr: Expr,
    argIndex: Int,
    parameterType: SynType?,
    indent: String,
    selfTypeName: String?,
): Triple<String, String, String>? {
    if (!headerContext.rawAbiMode) return null
    val borrow = parameterType?.let(::unwrapSynType) as? SynType.Reference ?: return null
    if (borrow.mutability == null) return null
    val element = declaredArray(borrow)?.elem ?: crateArrayTypes()?.resolve(borrow, null)?.element ?: return null
    val arrayType = PrimitiveArrayTypeCatalog.arrayTypeForElem(renderType(element, selfTypeName)) ?: return null
    val source = unwrapParenOrGroupExpr(argExpr)
    val place = if (source is Expr.Reference) unwrapParenOrGroupExpr(source.expr) else source
    val conversion = conversionCallOf(place)
    val isSlice =
        if (conversion != null) {
            inferExprRenderedType(conversion.receiver, selfTypeName)?.startsWith("MutableList<") == true
        } else {
            place is Expr.Path && inferExprRenderedType(place, selfTypeName)?.startsWith("MutableList<") == true
        }
    if (!isSlice) return null
    recordSliceConversion(place, parameterType, selfTypeName)
    val rendered = renderExpr(place, indent, selfTypeName)
    val slice = if (conversion != null) "subList$argIndex" else rendered
    val array = "subSlice$argIndex"
    val index = "subIdx$argIndex"
    val held = if (conversion != null) "val $slice = $rendered; " else ""
    return Triple(
        "${held}val $array = $slice.${PrimitiveArrayTypeCatalog.toArrayMethodName(arrayType)}()",
        array,
        "for ($index in $array.indices) $slice[$index] = $array[$index]",
    )
}
