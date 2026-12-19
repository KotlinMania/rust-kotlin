package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.SynType

private const val ARRAY_POINTER_CALL: String = ".asMutPtr()"

internal fun isStackAllocatableArrayOrListType(renderedType: String?): Boolean {
    val raw = renderedType?.trim()?.removeSuffix("?")?.trim() ?: return false
    if (raw in PRIMITIVE_ARRAY_TYPES || raw == "CharArray" || raw == "String") return true
    val head = raw.headKotlinTypePath().simpleKotlinTypeName()
    if (head in setOf("RustArray", "SliceRef", "SliceMut")) return false
    return head in setOf("Array", "List", "MutableList")
}

internal fun KotlinJ2KEmitter.isStackAllocatablePointerReceiver(
    recv: Expr,
    selfTypeName: String?,
): Boolean {
    val localName = extractSingleSegmentLocalKotlinName(unwrapParenOrGroupExpr(recv))
    if (localName != null && (localName in currentAddressableLocals || localName in currentAddressableArrayElementTypes)) {
        return false
    }
    val inferred = inferExprRenderedType(recv, selfTypeName)?.trim()?.removeSuffix("?")?.trim()
    if (isStackAllocatableArrayOrListType(inferred)) return true
    if (inferred != null) return false
    val pointee = expressionTypes?.pointeeOf(recv) ?: return false
    if (pointee.fields.isNotEmpty()) return false
    return true
}

internal fun KotlinJ2KEmitter.extractStackAllocatableAsPtrReceiver(
    expr: Expr,
    selfTypeName: String?,
    allowExplicitConstCastFromAsMutPtr: Boolean = false,
): Expr? {
    var cur = unwrapParenOrGroupExpr(expr)
    var sawExplicitConstCast = false
    while (true) {
        when {
            cur is Expr.Cast && (unwrapSynType(cur.ty) as? SynType.Ptr)?.mutability is PointerMutability.Const -> {
                sawExplicitConstCast = true
                cur = unwrapParenOrGroupExpr(cur.expr)
            }
            cur is Expr.MethodCall && cur.args.isEmpty() && cur.method.cleanIdent() == "cast" -> {
                cur = unwrapParenOrGroupExpr(cur.receiver)
            }
            cur is Expr.MethodCall && cur.args.isEmpty() && cur.method.cleanIdent() == "cast_const" -> {
                sawExplicitConstCast = true
                cur = unwrapParenOrGroupExpr(cur.receiver)
            }
            else -> break
        }
    }
    val call = cur as? Expr.MethodCall ?: return null
    if (!call.args.isEmpty()) return null
    val methodName = call.method.cleanIdent()
    val validMethod =
        methodName == "as_ptr" ||
            (allowExplicitConstCastFromAsMutPtr && sawExplicitConstCast && methodName == "as_mut_ptr")
    if (!validMethod) return null
    val localName = extractSingleSegmentLocalKotlinName(unwrapParenOrGroupExpr(call.receiver))
    if (localName != null && localName in currentArrayPointerLocals) return null
    if (!isStackAllocatablePointerReceiver(call.receiver, selfTypeName)) return null
    return call.receiver
}

/** Peels mutable-preserving pointer casts (`.cast()`, `.cast_mut()`, `as *mut ...`). */
internal fun KotlinJ2KEmitter.unwrapMutPointerCasts(expr: Expr): Expr {
    var cur = unwrapParenOrGroupExpr(expr)
    while (true) {
        when {
            cur is Expr.Cast && (unwrapSynType(cur.ty) as? SynType.Ptr)?.mutability is PointerMutability.Mut -> {
                cur = unwrapParenOrGroupExpr(cur.expr)
            }
            cur is Expr.MethodCall && cur.args.isEmpty() && cur.method.cleanIdent() in setOf("cast", "cast_mut") -> {
                val inner = unwrapParenOrGroupExpr(cur.receiver)
                val innerTy = inferExprRenderedType(inner, null)?.trim()?.removeSuffix("?")
                if (cur.method.cleanIdent() == "cast" && innerTy != null && isConstRawPointerRenderedType(innerTy)) {
                    return cur
                }
                cur = inner
            }
            else -> return cur
        }
    }
}

private fun KotlinJ2KEmitter.resolveArrayPointerElementLayout(
    elementKt: String,
    synElem: SynType?,
    selfTypeName: String?,
): Pair<String, Boolean>? {
    primitiveTypeLayoutExpression(elementKt)?.let { return it to false }
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val memPkg = "$coreNs.mem"
    val parsed = elementKt.trim().asKotlinRenderedType()
    if (parsed?.simpleName == "MaybeUninit" && parsed.typeArgs.isNotEmpty() && "MaybeUninit" !in inspector.declaredTypeNames) {
        val innerKt = parsed.typeArgs[0].trim()
        if (innerKt.isNotEmpty() && innerKt != "*") {
            resolveArrayPointerElementLayout(innerKt, null, selfTypeName)?.let { (innerLayout, _) ->
                CoreIntrinsicLowering.registerCoreImport(this, "$memPkg.maybeuninit.MaybeUninit")
                return "MaybeUninit.typeLayout($innerLayout)" to true
            }
        }
    }
    val resolved =
        synElem
            ?.let { sourcePointerLayout(it, selfTypeName) }
            ?.takeUnless { "UnresolvedTypeLayout" in it || "NativeHandleTypeLayout" in it }
            ?: resolveConcreteTypeLayoutExpr(elementKt, memPkg).takeUnless {
                "UnresolvedTypeLayout" in it || "NativeHandleTypeLayout" in it
            }
    return resolved?.let { it to true }
}

/**
 * `array.as_mut_ptr()` as an argument. A pointer made from a Kotlin array or list addresses a copy of it in native
 * memory, so what the callee writes through the pointer is read back into the array after the call.
 */
internal fun KotlinJ2KEmitter.tryExtractArrayPointerArg(
    argExpr: Expr,
    argIndex: Int,
    indent: String,
    selfTypeName: String?,
    acquireCallFrameVar: () -> String,
): Triple<String, String, String>? {
    if (headerContext.rawAbiMode) return null
    val nestSuffix = if (callArgumentNestingDepth > 1) "Nested${callArgumentNestingDepth - 1}" else ""
    val source = unwrapMutPointerCasts(argExpr)
    extractSingleSegmentLocalKotlinName(source)?.let { local ->
        tryLendWrappedArray(source, local, argIndex, selfTypeName, acquireCallFrameVar)?.let { return it }
        val pointee = currentArrayPointerLocals[local]?.takeUnless { it.isOnlyRead } ?: return null
        val reads = (expressionTypes?.expectedOf(source) as? SynType.Ptr)?.mutability is PointerMutability.Const
        if (reads) return null
        val pointer = "subSlice$nestSuffix$argIndex"
        return Triple("val $pointer = $local", pointer, readBack(pointee, pointer, argIndex, nestSuffix))
    }
    val array = arrayBehindPointer(source, indent, selfTypeName)?.takeUnless { it.isNativeSlice } ?: return null
    val pointer = "subSlice$nestSuffix$argIndex"
    val frameVar = acquireCallFrameVar()
    if (array.needsStackFrameAlloc && array.layout != null) {
        recordMemberResolvedCoreExt("asMutPtr")
        if (array.text.isPlainPlace()) {
            return Triple(
                "val $pointer = $frameVar.allocSlice(${array.layout}, ${array.text}.size) { ${array.text}[it] }.asMutPtr()",
                pointer,
                readBack(array, pointer, argIndex, nestSuffix),
            )
        }
        val place = "subPlace$nestSuffix$argIndex"
        return Triple(
            "val $place = ${array.text}; val $pointer = $frameVar.allocSlice(${array.layout}, $place.size) { $place[it] }.asMutPtr()",
            pointer,
            readBack(ArrayPointee(place, array.layout, needsStackFrameAlloc = true), pointer, argIndex, nestSuffix),
        )
    }
    if (array.text.isPlainPlace()) {
        return Triple("val $pointer = $frameVar.allocMutPtr(${array.text})", pointer, readBack(array, pointer, argIndex, nestSuffix))
    }
    val place = "subPlace$nestSuffix$argIndex"
    return Triple(
        "val $place = ${array.text}; val $pointer = $frameVar.allocMutPtr($place)",
        pointer,
        readBack(ArrayPointee(place, array.layout), pointer, argIndex, nestSuffix),
    )
}

internal fun KotlinJ2KEmitter.tryExtractConstArrayPointerArg(
    argExpr: Expr,
    argIndex: Int,
    indent: String,
    selfTypeName: String?,
    acquireCallFrameVar: () -> String,
): Triple<String, String, String>? {
    if (headerContext.rawAbiMode) return null
    val recv = extractStackAllocatableAsPtrReceiver(argExpr, selfTypeName, allowExplicitConstCastFromAsMutPtr = true) ?: return null
    val renderedRecv = renderExpr(recv, indent, selfTypeName)
    val frameVar = acquireCallFrameVar()
    val nestSuffix = if (callArgumentNestingDepth > 1) "Nested${callArgumentNestingDepth - 1}" else ""
    val pointer = "subSlice$nestSuffix$argIndex"
    return Triple("val $pointer = $frameVar.allocPtr($renderedRecv)", pointer, "")
}

/**
 * [local], a borrowed array of `Wrapping` integers, for a parameter that is a pointer to the array. The library lends C
 * the integers themselves, so they are taken out of their wrappers for the call and put back after it.
 */
private fun KotlinJ2KEmitter.tryLendWrappedArray(
    source: Expr,
    local: String,
    argIndex: Int,
    selfTypeName: String?,
    acquireCallFrameVar: () -> String,
): Triple<String, String, String>? {
    val parameter = expressionTypes?.expectedOf(source) as? SynType.Ptr ?: return null
    if (parameter.mutability !is PointerMutability.Mut || unwrapSynType(parameter.elem) !is SynType.Array) return null
    val wrapped = inferExprRenderedType(source, selfTypeName)?.asKotlinRenderedType()?.singleArgOf("MutableList") ?: return null
    val integer = wrapped.asKotlinRenderedType()?.singleArgOf("Wrapping") ?: return null
    val core = CoreIntrinsicLowering.resolveCoreNamespace(this.headerContext)
    CoreIntrinsicLowering.registerCoreImport(this, "$core.num.wrapping.Wrapping")
    val nestSuffix = if (callArgumentNestingDepth > 1) "Nested${callArgumentNestingDepth - 1}" else ""
    val place = "subPlace$nestSuffix$argIndex"
    val pointer = "subSlice$nestSuffix$argIndex"
    val frameVar = acquireCallFrameVar()
    val readBack = readBack(ArrayPointee(place, primitiveTypeLayoutExpression(integer)), pointer, argIndex, nestSuffix)
    return Triple(
        "val $place = $local.map { it.value }.toMutableList(); val $pointer = $frameVar.allocMutPtr($place)",
        pointer,
        "$readBack; for (subAt$nestSuffix$argIndex in $place.indices) $local[subAt$nestSuffix$argIndex] = Wrapping($place[subAt$nestSuffix$argIndex])",
    )
}

/** The Kotlin array or list a native pointer was made from, and the layout of its elements where their type tells it. */
internal class ArrayPointee(
    val text: String,
    val layout: String?,
    val isOnlyRead: Boolean = false,
    val needsStackFrameAlloc: Boolean = false,
    val isNativeSlice: Boolean = false,
)

/** Keeps what `let p = array.as_mut_ptr()` points to, for the calls [local] is handed to. */
internal fun KotlinJ2KEmitter.recordArrayPointerLocal(local: String, pointee: ArrayPointee?) {
    currentArrayPointerLocals = if (pointee == null) currentArrayPointerLocals - local else currentArrayPointerLocals + (local to pointee)
}

/** What `let q: *const T = p` points to, where the local `p` points to an array. */
internal fun KotlinJ2KEmitter.arrayBehindPointerLocal(expr: Expr): ArrayPointee? {
    val source = unwrapTransparentCastExpr(unwrapMutPointerCasts(expr))
    val pointer = (source as? Expr.MethodCall)?.takeIf { it.method.cleanIdent() == "cast_const" && it.args.isEmpty() }?.receiver ?: source
    val pointee = extractSingleSegmentLocalKotlinName(unwrapParenOrGroupExpr(pointer))?.let { currentArrayPointerLocals[it] } ?: return null
    return ArrayPointee(pointee.text, pointee.layout, isOnlyRead = true, isNativeSlice = pointee.isNativeSlice)
}

/**
 * The layout of the elements that [pointer] steps over, where they are of the type parameter [element]: the library
 * lends such a list to C by what its first element is.
 */
internal fun KotlinJ2KEmitter.elementLayoutBehindPointer(pointer: Expr, element: String): String? {
    if (element !in activeTypeParamNames) return null
    val local = extractSingleSegmentLocalKotlinName(unwrapMutPointerCasts(pointer)) ?: return null
    val array = currentArrayPointerLocals[local]?.takeIf { it.layout == null } ?: return null
    if (array.isNativeSlice) return "${array.text}.elementLayout"
    readsBackByValue = true
    return "${array.text}.elementLayout()"
}

internal fun KotlinJ2KEmitter.arrayBehindPointer(expr: Expr, indent: String, selfTypeName: String?): ArrayPointee? {
    val pointer = unwrapMutPointerCasts(expr) as? Expr.MethodCall ?: return null
    val methodName = pointer.method.cleanIdent()
    if (methodName !in setOf("as_mut_ptr", "as_ptr") || !pointer.args.isEmpty()) return null
    val recvLocal = extractSingleSegmentLocalKotlinName(unwrapParenOrGroupExpr(pointer.receiver))
    if (recvLocal != null && (recvLocal in currentAddressableLocals || recvLocal in currentAddressableArrayElementTypes)) {
        return null
    }
    if (!headerContext.rawAbiMode &&
        inferExprRenderedType(pointer.receiver, selfTypeName)
            ?.removeSuffix("?")
            ?.trim()
            ?.asKotlinRenderedType()
            ?.simpleName in setOf("SliceRef", "SliceMut", "RustArray")
    ) {
        return ArrayPointee(
            text = renderExpr(pointer.receiver, indent, selfTypeName),
            layout = null,
            isOnlyRead = true,
            isNativeSlice = true,
        )
    }
    if (methodName != "as_mut_ptr") return null
    if ("Vec" !in inspector.declaredTypeNames &&
        inferExprRenderedType(pointer.receiver, selfTypeName)
            ?.removeSuffix("?")
            ?.trim()
            ?.asKotlinRenderedType()
            ?.simpleName == "Vec"
    ) {
        return null
    }
    val rendered = renderExpr(pointer, indent, selfTypeName)
    if (!rendered.endsWith(ARRAY_POINTER_CALL)) return null
    expressionTypes?.pointeeOf(pointer.receiver)?.let { pointee ->
        val renderedPointeeElem = renderType(pointee.element, selfTypeName).trim()
        val ktReceiverElem =
            if (pointee.fields.isEmpty()) {
                inferExprRenderedType(pointer.receiver, selfTypeName)?.trim()?.let { arrTy ->
                    PrimitiveArrayTypeCatalog.elemType(arrTy, "Float").takeIf { arrTy in PRIMITIVE_ARRAY_TYPES }
                        ?: arrTy.asKotlinRenderedType()?.singleArgOf("MutableList", "Array", "List")
                }
            } else {
                null
            }
        val useKtCNumber =
            ktReceiverElem != null &&
                ktReceiverElem != renderedPointeeElem &&
                cNumberNamed(ktReceiverElem) != null
        val resolvedElem =
            if (useKtCNumber) {
                resolveArrayPointerElementLayout(ktReceiverElem, null, selfTypeName)
            } else {
                resolveArrayPointerElementLayout(renderedPointeeElem, pointee.element, selfTypeName)
            }
        if (resolvedElem == null && !pointee.isOfParameter) return null
        val elements = pointee.fields.joinToString("") { ".$it" }
        val place = if (elements.isEmpty()) rendered.removeSuffix(ARRAY_POINTER_CALL) else renderExpr(parseRustExpr("${pointer.receiver.toTokenStream()}$elements"), indent, selfTypeName)
        return ArrayPointee(place, resolvedElem?.first, needsStackFrameAlloc = resolvedElem?.second == true)
    }
    val arrayType = inferExprRenderedType(pointer.receiver, selfTypeName)?.trim() ?: return null
    val element =
        PrimitiveArrayTypeCatalog.elemType(arrayType, "Float").takeIf { arrayType in PRIMITIVE_ARRAY_TYPES }
            ?: arrayType.asKotlinRenderedType()?.singleArgOf("MutableList", "Array")
            ?: return null
    val (layout, needsStackAlloc) = resolveArrayPointerElementLayout(element, null, selfTypeName) ?: return null
    return ArrayPointee(rendered.removeSuffix(ARRAY_POINTER_CALL), layout, needsStackFrameAlloc = needsStackAlloc)
}

private fun KotlinJ2KEmitter.readBack(
    array: ArrayPointee,
    pointer: String,
    argIndex: Int,
    nestSuffix: String = "",
): String {
    if (array.layout == null) {
        readsBackByValue = true
        return "${array.text}.readBack($pointer)"
    }
    val index = "subIdx$nestSuffix$argIndex"
    return "for ($index in ${array.text}.indices) " +
        "${array.text}[$index] = ${array.layout}.readNative($pointer.rawAddress + $index * ${array.layout}.strideBytes)"
}

private fun String.isPlainPlace(): Boolean = all { it.isLetterOrDigit() || it == '_' || it == '.' }

/**
 * How the elements of a list are in native memory whose type is a type parameter. The library lends such a list to C by
 * what its first element is, and so is it read back.
 */
internal fun KotlinJ2KEmitter.renderReadBackByValue(): String {
    val core = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    listOf("mem.PrimitiveLayouts", "mem.TypeLayout", "ptr.MutPtr").forEach { CoreIntrinsicLowering.registerCoreImport(this, "$core.$it") }
    val layouts = READ_BACK_LAYOUTS.entries.joinToString("\n") { (type, layout) -> "            is $type -> PrimitiveLayouts.$layout" }
    return """
/** How the elements of this list are in native memory. A list without elements has none to tell it by, and none to read. */
@Suppress("UNCHECKED_CAST")
private fun <T> List<T>.elementLayout(): TypeLayout<T> {
    val first: Any = this.firstOrNull() ?: return PrimitiveLayouts.U8 as TypeLayout<T>
    val layout =
        when (first) {
$layouts
            else -> throw UnsupportedOperationException("Cannot read a list of these elements from native memory")
        }
    return layout as TypeLayout<T>
}

/** Reads what was written through [pointer], which was made of the elements of this list. */
private fun <T> MutableList<T>.readBack(pointer: MutPtr) {
    val layout = this.elementLayout()
    for (index in this.indices) this[index] = layout.readNative(pointer.rawAddress + index * layout.strideBytes)
}
        """.trim()
}

private val RAW_POINTER_RETURN_REGEX: Regex = Regex("\\b(ConstPtr|MutPtr|NonNull|SliceRef|SliceMut)\\b")

internal fun KotlinJ2KEmitter.enclosingFunctionReturnsRawPointer(selfTypeName: String? = null): Boolean {
    val ret = currentEnclosingReturnRenderedType?.trim()?.removeSuffix("?")?.trim() ?: return false
    if (RAW_POINTER_RETURN_REGEX.containsMatchIn(ret)) return true
    val rawOwner = ret.headKotlinTypePath().simpleKotlinTypeName()
    val retOwner = if (rawOwner == "Self") selfTypeName?.headKotlinTypePath()?.simpleKotlinTypeName() else rawOwner
    if (retOwner.isNullOrEmpty()) return false
    return structContainsRawPointerField(retOwner)
}

private fun KotlinJ2KEmitter.structContainsRawPointerField(ownerSimple: String): Boolean {
    val fieldSyns =
        inspector.structFieldSynTypesByType[ownerSimple]?.values?.toList()
            ?: (
                file.findStructByKotlinName(ownerSimple)
                    ?: (scopedAbiKeysForRenderedType(ownerSimple) + ownerSimple)
                        .distinct()
                        .firstNotNullOfOrNull { CrateFnAstRegistry.lookupStruct(headerContext.crateFnAstRegistryKey, it) }
            )?.fields
                ?.let { fields ->
                    when (fields) {
                        is Fields.Named ->
                            fields.fields.named
                                .toList()
                                .map { it.ty }
                        is Fields.Unnamed ->
                            fields.fields.unnamed
                                .toList()
                                .map { it.ty }
                        is Fields.Unit -> emptyList()
                    }
                }.orEmpty()
    return fieldSyns.any { synTypeContainsRawPointer(it) }
}

private fun KotlinJ2KEmitter.synTypeContainsRawPointer(ty: SynType): Boolean =
    when (val u = unwrapSynType(ty)) {
        is SynType.Ptr -> true
        is SynType.Reference -> synTypeContainsRawPointer(u.elem)
        is SynType.Array -> synTypeContainsRawPointer(u.elem)
        is SynType.Slice -> synTypeContainsRawPointer(u.elem)
        is SynType.Tuple -> u.elems.toList().any { synTypeContainsRawPointer(it) }
        is SynType.Path -> {
            val head = u.path.lastIdentText()
            if (head in setOf("ConstPtr", "MutPtr", "NonNull", "SliceRef", "SliceMut")) {
                true
            } else {
                u.path.segments.toList().any { seg ->
                    (seg.arguments as? PathArguments.AngleBracketed)
                        ?.args
                        ?.toList()
                        ?.filterIsInstance<GenericArgument.TypeArg>()
                        ?.any { synTypeContainsRawPointer(it.type) } == true
                }
            }
        }
        else -> false
    }

internal fun KotlinJ2KEmitter.wrapCallWithSubsliceStmts(
    callExpr: String,
    preStmts: List<String>,
    postStmts: List<String>,
    usedCallFrameVar: String?,
): String {
    if (preStmts.isEmpty()) return callExpr
    val preJoined = preStmts.joinToString("; ")
    val nonEmptyPost = postStmts.filter { it.isNotBlank() }
    val body =
        if (nonEmptyPost.isEmpty()) {
            "$preJoined; $callExpr"
        } else {
            "$preJoined; try { $callExpr } finally { ${nonEmptyPost.joinToString("; ")} }"
        }
    if (usedCallFrameVar != null) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.withStackFrame")
        return "withStackFrame { $usedCallFrameVar -> $body }"
    }
    return "run { $body }"
}

internal fun KotlinJ2KEmitter.shouldSkipConstArrayPtrStackWrapping(
    callExpr: Expr,
    calleeLeafOrTail: String,
    selfTypeName: String?,
): Boolean {
    if (calleeLeafOrTail in
        setOf(
            "fromRawParts",
            "fromRawPartsMut",
            "sliceFromRawParts",
            "sliceFromRawPartsMut",
            "NonNull.new",
            "NonNull.newUnchecked",
        )
    ) {
        return true
    }
    val retHead =
        inferExprRenderedType(callExpr, selfTypeName)
            ?.trim()
            ?.removeSuffix("?")
            ?.trim()
            ?.headKotlinTypePath()
    return retHead in setOf("ConstPtr", "MutPtr", "NonNull", "SliceRef", "SliceMut")
}

private val READ_BACK_LAYOUTS: Map<String, String> =
    linkedMapOf(
        "Boolean" to "BOOL",
        "Byte" to "I8",
        "UByte" to "U8",
        "Short" to "I16",
        "UShort" to "U16",
        "Int" to "I32",
        "UInt" to "U32",
        "Long" to "I64",
        "ULong" to "U64",
        "Isize" to "ISIZE",
        "Usize" to "USIZE",
        "Float" to "F32",
        "Double" to "F64",
    ) + C_NUMBER_LAYOUTS
