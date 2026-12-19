package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.procmacro2.Span
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.LitInt
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.NamedArg
import io.github.kotlinmania.syn.NamedArgList
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PathSegment
import io.github.kotlinmania.syn.PathSegmentList
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.Safety
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.SynTypeList
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.UseTree
import io.github.kotlinmania.syn.Visibility
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.span
import io.github.kotlinmania.syn.token.Bracket
import io.github.kotlinmania.syn.token.Comma
import io.github.kotlinmania.syn.token.Const
import io.github.kotlinmania.syn.token.Mut
import io.github.kotlinmania.syn.token.PathSep
import io.github.kotlinmania.syn.token.Star

private fun synPtrType(
    elem: SynType,
    isMut: Boolean,
    star: Star = Star.default(),
): SynType.Ptr =
    SynType.Ptr(
        star,
        if (isMut) PointerMutability.Mut(Mut.default()) else PointerMutability.Const(Const.default()),
        elem,
    )

internal fun singleUnqualifiedPathIdent(type: SynType?): String? =
    (type as? SynType.Path)
        ?.takeIf { it.qself == null && it.path.segments.size == 1 }
        ?.path
        ?.lastIdentText()

private val FIXED_SCALAR_CODECS: Map<String, String>
    get() = activeRules().map("fixedScalarCodecs")

private val EXTENDED_SCALAR_POINTED_PRIMITIVES: Set<String>
    get() = activeRules().words("extendedScalarPointedPrimitives")

private val ADDRESS_BACKED_SYS_ROOTS: Set<String>
    get() = activeRules().words("addressBackedSysRoots")

/** Keep pointer identity distinct from Kotlin's nullable pointee/value types. */
internal fun rawPointerPointeeType(type: String?): String? {
    val base = type?.trim()?.removeSuffix("?") ?: return null
    if (!base.endsWith('>')) return null
    return when {
        base.startsWith("ConstPtr<") -> base.removePrefix("ConstPtr<").dropLast(1)
        base.startsWith("MutPtr<") -> base.removePrefix("MutPtr<").dropLast(1)
        ".ptr.ConstPtr<" in base -> base.substringAfter(".ptr.ConstPtr<").dropLast(1)
        ".ptr.MutPtr<" in base -> base.substringAfter(".ptr.MutPtr<").dropLast(1)
        else -> null
    }
}

internal fun isMutRawPointerRenderedType(type: String?): Boolean {
    val base = type?.trim()?.removeSuffix("?") ?: return false
    return base.endsWith('>') && (base.startsWith("MutPtr<") || ".ptr.MutPtr<" in base)
}

internal fun isConstRawPointerRenderedType(type: String?): Boolean {
    val base = type?.trim()?.removeSuffix("?") ?: return false
    return base.endsWith('>') && (base.startsWith("ConstPtr<") || ".ptr.ConstPtr<" in base)
}

/** Only fixed-width Rust primitive representations are established here.
 * Generic T, aggregates, and pointer-sized words require an explicit layout
 * dictionary; neither a Kotlin value nor an erased cast supplies that evidence.
 */
internal fun fixedScalarPointerCodec(
    pointee: SynType?,
    isAlias: (CNumber) -> Boolean = { false },
): String? {
    val ident = singleUnqualifiedPathIdent(pointee) ?: return null
    val codec = FIXED_SCALAR_CODECS[ident] ?: cNumberNamed(ident)?.let { if (isAlias(it)) it.rustKindOn(TranslationSession.cfgTargetProfile).name else it.kind.name } ?: return null
    return "PrimitiveLayouts.$codec"
}

/** A mutable borrow transports an address, including for an erased generic T. */
internal fun mutableReferencePointeeType(type: String?): String? {
    val base = type?.trim()?.removeSuffix("?") ?: return null
    if (!base.endsWith('>')) return null
    return when {
        base.startsWith("MutRef<") -> base.removePrefix("MutRef<").dropLast(1)
        ".ptr.MutRef<" in base -> base.substringAfter(".ptr.MutRef<").dropLast(1)
        base.startsWith("RustMutableReference<") -> base.removePrefix("RustMutableReference<").dropLast(1)
        ".mem.RustMutableReference<" in base -> base.substringAfter(".mem.RustMutableReference<").dropLast(1)
        else -> null
    }
}

/** Explicit source alignment; single-field callers separately validate size and padding. */
internal fun sourceStorageAlignment(item: Item.Struct): Int? =
    StructLayoutComputer.parseStructRepr(item.attrs).explicitAlign?.toInt()

/** Whether `&mut elemTy` requires an address-backed `RustMutableReference` carrier
 * rather than Kotlin's direct object/reference passing.
 */
internal fun KotlinJ2KEmitter.shouldUseAddressBackedMutableReference(
    elemTy: SynType,
    selfTypeName: String? = null,
): Boolean {
    if (headerContext.rawAbiMode) return false
    val resolved = resolveLayoutType(elemTy, emptyMap())
    if (fixedScalarPointerCodec(resolved, ::crateHasItsOwn) != null) return true
    if (singleUnqualifiedPathIdent(resolved) in EXTENDED_SCALAR_POINTED_PRIMITIVES) return true
    if (resolved is SynType.Ptr || runtimeCellField(resolved) != null) return true
    if (resolved is SynType.Reference && unwrapSynType(resolved.elem) is SynType.Slice) return true
    val resolvedPath = (resolved as? SynType.Path)?.path
    if (resolvedPath?.firstCleanIdent() in ADDRESS_BACKED_SYS_ROOTS) return true
    val rendered =
        resolvedPath?.lastIdentText()?.let {
            if (it == "Self") selfTypeName else rustTypeIdentToKotlin(it)
        }
    if (rendered != null && rendered !in activeTypeParamNames) {
        val aliasSyn = aliasTarget(rendered)?.let { resolveLayoutType(it, emptyMap()) }
        if (aliasSyn != null &&
            (fixedScalarPointerCodec(aliasSyn, ::crateHasItsOwn) != null || singleUnqualifiedPathIdent(aliasSyn) in EXTENDED_SCALAR_POINTED_PRIMITIVES)
        ) {
            return true
        }
        if ((rendered !in inspector.declaredTypeNames || rendered in inspector.typeAliasTargets) && resolveNumericKind(rendered) != null) {
            return true
        }
    }
    val renderedPkg = rendered?.let { importedSimpleNameToPkg[it] }
    // A struct of the crate that keeps its field in native memory is itself the handle on that memory:
    // `&mut T` of it is `T`, in the file that declares it as in every other.
    return renderedPkg != null && (".libc" in renderedPkg || ".wasip1" in renderedPkg || ".windowssys" in renderedPkg)
}

internal fun scalarNumericCodecName(kind: NumericKind?): String? =
    when (kind) {
        NumericKind.I8 -> "I8"
        NumericKind.U8 -> "U8"
        NumericKind.I16 -> "I16"
        NumericKind.U16 -> "U16"
        NumericKind.I32 -> "I32"
        NumericKind.U32 -> "U32"
        NumericKind.I64 -> "I64"
        NumericKind.U64 -> "U64"
        NumericKind.F32 -> "F32"
        NumericKind.F64 -> "F64"
        NumericKind.ISIZE -> "ISIZE"
        NumericKind.USIZE -> "USIZE"
        else -> kind?.cNumber?.kind?.name
    }

internal fun KotlinJ2KEmitter.coerceRenderedExprToPointerKind(
    expr: Expr,
    rendered: String,
    ptrKind: String,
    selfTypeName: String?,
    preInferredArgType: String? = null,
): String {
    val unwrapped = unwrapParenOrGroupExpr(expr)
    val refPlace = (unwrapped as? Expr.Reference)?.expr
    if (refPlace != null) {
        val local = extractSingleSegmentLocalKotlinName(refPlace)
        val storage = local?.let { currentAddressableLocals[it] }
        if (storage != null) {
            return when {
                ptrKind != "CONST_PTR" -> {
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
    }
    val rawInferredArgTy =
        preInferredArgType
            ?: if (unwrapped is Expr.Path && unwrapped.qself == null && unwrapped.path.isIdent("self")) {
                selfTypeName ?: inferExprRenderedType(expr, selfTypeName)
            } else {
                inferExprRenderedType(expr, selfTypeName)
            }
    val aliasTargetTy =
        rawInferredArgTy
            ?.trim()
            ?.removeSuffix("?")
            ?.headKotlinTypePath()
            ?.let { base -> inspector.typeAliasTargets[base]?.let { renderType(it, selfTypeName) } }
    val inferredArgTy = aliasTargetTy ?: rawInferredArgTy
    val alreadyPointerRendered =
        rendered.trim().let {
            it.endsWith(".cast()") ||
                it.endsWith(".asMutPtr()") ||
                it.endsWith(".asConstPtr()") ||
                it.endsWith(".asPtr()")
        }
    if (mutableReferencePointeeType(inferredArgTy) != null && !alreadyPointerRendered) {
        val recvAtom = if (isAtomicPostfixReceiver(expr, rendered)) rendered else "($rendered)"
        recordMemberResolvedCoreExt("asMutPtr")
        return if (ptrKind == "CONST_PTR") "$recvAtom.asMutPtr().asConstPtr()" else "$recvAtom.asMutPtr()"
    }
    val opaqueChain = resolveOpaqueStorageFieldChain(inferredArgTy)
    if (opaqueChain != null) {
        val recvAtom = if (isAtomicPostfixReceiver(expr, rendered)) rendered else "($rendered)"
        return if (ptrKind == "CONST_PTR") "$recvAtom.$opaqueChain.asConstPtr()" else "$recvAtom.$opaqueChain"
    }
    val transparentDecl = inferredArgTy?.let(::transparentDeclaration)
    if (transparentDecl != null && sourceTransparentField(transparentDecl, inferredArgTy) != null) {
        val recvAtom = if (isAtomicPostfixReceiver(expr, rendered)) rendered else "($rendered)"
        return if (ptrKind == "CONST_PTR") "$recvAtom.fieldStorage.asConstPtr()" else "$recvAtom.fieldStorage"
    }
    if (ptrKind == "CONST_PTR" || ptrKind == "MUT_PTR") {
        val mutCoerced = if (ptrKind == "CONST_PTR") coerceMutPtrArgToConstPtr(rendered, inferredArgTy) else rendered
        if (mutCoerced != rendered) return mutCoerced
        val headTy = inferredArgTy?.trim()?.removeSuffix("?")?.headKotlinTypePath()
        val trimmed = rendered.trim()
        val nonWrappableHeads =
            setOf(
                "ConstPtr",
                "MutPtr",
                "NonNull",
                "Ref",
                "MutRef",
                "SliceRef",
                "SliceMut",
                "RustMutableReference",
                "AddressableLocal",
                "Unit",
                "Nothing",
                "Boolean",
                "Byte",
                "UByte",
                "Short",
                "UShort",
                "Int",
                "UInt",
                "Long",
                "ULong",
                "Isize",
                "Usize",
                "Float",
                "Double",
                "Char",
            ) + C_NUMBER_LAYOUTS.keys
        if (trimmed == "this" &&
            selfTypeName?.trim()?.removeSuffix("?")?.headKotlinTypePath() in nonWrappableHeads
        ) {
            return rendered
        }
        if (headTy != null &&
            headTy.isNotEmpty() &&
            headTy !in nonWrappableHeads &&
            !headTy.endsWith(".ConstPtr") &&
            !headTy.endsWith(".MutPtr") &&
            trimmed != "null" &&
            !trimmed.endsWith(".asConstPtr()") &&
            !trimmed.endsWith(".asMutPtr()") &&
            !trimmed.endsWith(".asPtr()") &&
            !trimmed.startsWith("ConstPtr") &&
            !trimmed.startsWith("MutPtr")
        ) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            val nonNullPkg =
                headerContext.externalCrateSymbolPackages["core"]
                    ?.get("NonNull")
                    ?.firstOrNull()
                    ?: "$coreNs.ptr.nonnull"
            CoreIntrinsicLowering.registerCoreImport(this, "$nonNullPkg.NonNull")
            recordMemberResolvedCoreExt("asPtr")
            return if (ptrKind == "CONST_PTR") {
                "NonNull.from($trimmed).asPtr().asConstPtr()"
            } else {
                "NonNull.from($trimmed).asPtr()"
            }
        }
        return mutCoerced
    }
    return rendered
}

internal fun KotlinJ2KEmitter.coerceRenderedExprToExpectedPointerType(
    expr: Expr,
    rendered: String,
    expectedType: String?,
    selfTypeName: String?,
    preInferredArgType: String? = null,
): String {
    val expectedBase = expectedType?.trim()?.removeSuffix("?")?.headKotlinTypePath() ?: return rendered
    val ptrKind =
        when {
            expectedBase == "ConstPtr" || expectedBase.endsWith(".ConstPtr") -> "CONST_PTR"
            expectedBase == "MutPtr" || expectedBase.endsWith(".MutPtr") -> "MUT_PTR"
            else -> return rendered
        }
    return coerceRenderedExprToPointerKind(expr, rendered, ptrKind, selfTypeName, preInferredArgType)
}

private fun isZeroSizedOpaqueMarkerFieldType(type: SynType): Boolean {
    val unwrapped = unwrapSynType(type)
    if (unwrapped is SynType.Tuple && unwrapped.elems.isEmpty()) return true
    if (unwrapped is SynType.Array) {
        val lit = (unwrapExprParens(unwrapped.len) as? Expr.Lit)?.lit as? Lit.Int
        return lit?.value?.base10Digits()?.toLongOrNull() == 0L
    }
    val path = (unwrapped as? SynType.Path)?.path ?: return false
    val leaf = path.lastCleanIdent() ?: return false
    return leaf == "OpaqueData" ||
        leaf == "PhantomData" ||
        leaf == "PhantomPinned" ||
        (
            leaf == "UnsafeCell" && (path.segments.last()?.arguments as? PathArguments.AngleBracketed)?.args?.any { arg ->
                arg is GenericArgument.TypeArg && isZeroSizedOpaqueMarkerFieldType(arg.type)
            } == true
        )
}

/**
 * Recognizes C ABI opaque handle structs (`_priv: [u8; 0], _p: OpaqueData` / `UnsafeCell<...>`)
 * that have zero Rust value size and are only passed/referenced by pointer.
 */
internal fun isOpaqueFfiHandleStruct(item: Item.Struct): Boolean {
    if (item.generics.params.any { it is GenericParam.TypeParam || it is GenericParam.ConstParam }) return false
    val rawFields =
        when (val fields = item.fields) {
            is Fields.Named ->
                fields.fields.named
                    .toList()
                    .filterNot { isDocOnlyCfgAttribute(it.attrs) }
            is Fields.Unnamed ->
                fields.fields.unnamed
                    .toList()
                    .filterNot { isDocOnlyCfgAttribute(it.attrs) }
            is Fields.Unit -> emptyList()
        }
    if (rawFields.isEmpty()) return false
    if (!rawFields.all { isZeroSizedOpaqueMarkerFieldType(it.ty) }) return false
    return rawFields.any { field ->
        val unwrapped = unwrapSynType(field.ty)
        val leaf = (unwrapped as? SynType.Path)?.path?.lastCleanIdent()
        val hasZeroArray =
            unwrapped is SynType.Array &&
                ((unwrapExprParens(unwrapped.len) as? Expr.Lit)?.lit as? Lit.Int)?.value?.base10Digits()?.toLongOrNull() == 0L
        hasZeroArray || leaf == "OpaqueData" || leaf == "UnsafeCell"
    }
}

internal fun KotlinJ2KEmitter.isOpaqueFfiHandleType(renderedType: String?): Boolean {
    val cleanBase =
        renderedType
            ?.trim()
            ?.removeSuffix("?")
            ?.headKotlinTypePath()
            ?.substringAfterLast('.')
            ?.takeIf { it.isNotEmpty() }
            ?: return false
    if (cleanBase in headerContext.crateOpaqueFfiHandleStructs) return true
    if (scopedAbiKeysForRenderedType(cleanBase).any { it in headerContext.crateOpaqueFfiHandleStructs }) return true
    return sameFileUniqueSimpleStruct(cleanBase)?.let(::isOpaqueFfiHandleStruct) == true
}

/**
 * Resolves the dot-separated field chain from an opaque FFI handle (or a wrapper struct
 * enclosing one, such as `AnyClass.inner`, `NSObject.superclass`, or `ProtocolObject.inner`)
 * to its underlying `fieldStorage: MutPtr`.
 */
internal fun KotlinJ2KEmitter.resolveOpaqueStorageFieldChain(
    renderedType: String?,
    visiting: Set<String> = emptySet(),
): String? {
    val rawHead =
        renderedType
            ?.trim()
            ?.removeSuffix("?")
            ?.headKotlinTypePath()
            ?.takeIf { it.isNotEmpty() } ?: return null
    val cleanBase = rawHead.substringAfterLast('.')
    if (cleanBase in visiting) return null
    if (isOpaqueFfiHandleType(cleanBase)) return "fieldStorage"
    val nextVisiting = visiting + cleanBase
    val localStruct = sameFileUniqueSimpleStruct(cleanBase)
    if (localStruct != null) {
        val nonCfgFields =
            when (val fields = localStruct.fields) {
                is Fields.Named ->
                    fields.fields.named
                        .toList()
                        .filterNot { isDocOnlyCfgAttribute(it.attrs) }
                is Fields.Unnamed ->
                    fields.fields.unnamed
                        .toList()
                        .filterNot { isDocOnlyCfgAttribute(it.attrs) }
                is Fields.Unit -> emptyList()
            }
        val dataEntries =
            nonCfgFields.mapIndexedNotNull { idx, field ->
                if (isZeroSizedOpaqueMarkerFieldType(field.ty)) {
                    null
                } else {
                    val fName =
                        if (localStruct.fields is Fields.Named) {
                            rustFieldIdentToKotlin(field.ident?.toString() ?: "field$idx")
                        } else {
                            tupleFieldPropertyName(idx, nonCfgFields.size)
                        }
                    fName to renderType(field.ty, selfTypeName = rawHead)
                }
            }
        val single = dataEntries.singleOrNull() ?: return null
        val tail = resolveOpaqueStorageFieldChain(single.second, nextVisiting) ?: return null
        return "${single.first}.$tail"
    }
    for (prefix in scopedAbiKeysForRenderedType(cleanBase).map { "$it." }.distinct()) {
        val single =
            headerContext.crateStructFieldTypes.entries
                .singleOrNull { (k, v) -> k.startsWith(prefix) && '.' !in k.removePrefix(prefix) && v != "Unit" }
        if (single != null) {
            val fName = single.key.removePrefix(prefix)
            val tail = resolveOpaqueStorageFieldChain(single.value, nextVisiting)
            if (tail != null) return "$fName.$tail"
        }
    }
    return null
}

/** A same-file single-field representation proof. Explicit aligned wrappers
 * require a checked runtime layout, which rejects unsupported tail padding.
 */
internal fun KotlinJ2KEmitter.sourceTransparentField(
    item: Item.Struct,
    selfType: String,
): Pair<String, String>? {
    if (headerContext.rawAbiMode || headerContext.finalClasses) return null
    val repr = StructLayoutComputer.parseStructRepr(item.attrs)
    val field = sourceSingleField(item) ?: return null
    val needsCellOrAssocWrapper =
        runtimeCellField(field.ty) != null || sourceAssociatedParameters(item.generics).isNotEmpty()
    val hasExplicitWrapperRepr = repr.isTransparent || (repr.isReprC && repr.explicitAlign != null)
    if (!needsCellOrAssocWrapper && !(hasExplicitWrapperRepr && usesRawMemoryOrFfi())) {
        return null
    }
    // Pointer-valued wrappers already preserve their address as a RustPointer
    // field. They must not allocate an unrelated pointer-sized storage object.
    if (field.ty is SynType.Ptr || field.ty is SynType.Reference) return null
    // A `Wrapping` is an object that native memory has no form for. C is given the integer it holds.
    if ((unwrapSynType(field.ty) as? SynType.Path)?.path?.lastCleanIdent() == "Wrapping") return null
    val name = field.ident?.toString()?.let(::rustFieldIdentToKotlin) ?: tupleFieldPropertyName(0, 1)
    val associated = sourceAssociatedParameters(item.generics)
    val fieldType =
        object : SynTypeProjectionFolder() {
            override fun rewriteUnqualifiedTypePath(type: SynType, segments: List<PathSegment>): SynType? {
                val parameter =
                    associated.singleOrNull {
                        segments.size == 2 &&
                            segments.first().identText() == it.owner &&
                            segments.last().identText() == it.associated
                    } ?: return null
                return SynType.Path(null, Path.from(Ident.new(parameter.associated, segments.last().ident.span())))
            }
        }.foldType(field.ty.deepCopy())
    return name to renderType(fieldType, selfType)
}

internal data class EscapingUnsafeCellSpec(
    val innerSynType: SynType,
    val innerRenderedType: String,
    val layoutExpr: String,
    val isBoxWrapped: Boolean,
)

internal fun unwrapBoxOrDirectUnsafeCellInner(
    ty: SynType,
    emitter: KotlinJ2KEmitter,
    visitedBox: Boolean = false,
): Pair<SynType, Boolean>? {
    val unwrapped = unwrapSynType(ty) as? SynType.Path ?: return null
    if (unwrapped.qself != null) return null
    val lastSeg = unwrapped.path.segments.last() ?: return null
    val lastIdent = lastSeg.cleanIdent()
    if (!visitedBox && lastIdent == "Box" && "Box" !in emitter.inspector.declaredTypeNames) {
        val innerArg = lastSeg.arguments.firstAngleTypeArg() ?: return null
        return unwrapBoxOrDirectUnsafeCellInner(innerArg, emitter, visitedBox = true)
    }
    if (lastIdent == "UnsafeCell" && "UnsafeCell" !in emitter.inspector.declaredTypeNames) {
        val innerArg = lastSeg.arguments.firstAngleTypeArg() ?: return null
        return innerArg to visitedBox
    }
    return null
}

internal fun unwrapUnsafeCellNewCallExpr(
    expr: Expr,
    emitter: KotlinJ2KEmitter,
): Pair<Expr, Boolean>? {
    var cur = emitter.unwrapParenOrGroupExpr(expr)
    var isBoxWrapped = false
    if (cur is Expr.Call && cur.args.size == 1) {
        val segs = (emitter.unwrapParenOrGroupExpr(cur.func) as? Expr.Path)?.takeIf { it.qself == null }?.path?.cleanIdentStrings()
        if (segs != null && segs.size >= 2 && segs[segs.lastIndex - 1] == "Box" && segs.last() == "new" && "Box" !in emitter.inspector.declaredTypeNames) {
            isBoxWrapped = true
            cur = emitter.unwrapParenOrGroupExpr(cur.args.first()!!)
        }
    }
    val cellCall = cur as? Expr.Call ?: return null
    if (cellCall.args.size != 1) return null
    val cellSegs = (emitter.unwrapParenOrGroupExpr(cellCall.func) as? Expr.Path)?.takeIf { it.qself == null }?.path?.cleanIdentStrings() ?: return null
    if (cellSegs.size >= 2 && cellSegs[cellSegs.lastIndex - 1] == "UnsafeCell" && cellSegs.last() == "new" && "UnsafeCell" !in emitter.inspector.declaredTypeNames) {
        return cellCall.args.first()!! to isBoxWrapped
    }
    return null
}

internal fun KotlinJ2KEmitter.resolveEscapingUnsafeCellSpecForInnerSyn(
    innerSyn: SynType,
    selfTypeName: String?,
    isBoxWrapped: Boolean = false,
): EscapingUnsafeCellSpec? {
    val resolvedInner = resolveLayoutType(innerSyn, emptyMap())
    val layout = sourcePointerLayout(resolvedInner, selfTypeName) ?: return null
    if (layout.startsWith("NativeHandleTypeLayout")) return null
    val innerRendered = renderType(resolvedInner, selfTypeName)
    return EscapingUnsafeCellSpec(
        innerSynType = resolvedInner,
        innerRenderedType = innerRendered,
        layoutExpr = layout,
        isBoxWrapped = isBoxWrapped,
    )
}

internal fun KotlinJ2KEmitter.escapingUnsafeCellFieldsForStruct(ownerKt: String): Map<String, EscapingUnsafeCellSpec> {
    val cleanOwner = ownerKt.headKotlinTypePath().substringAfterLast('.')
    val structDecl = sameFileLayoutIndex().structsByKtName[cleanOwner]?.singleOrNull() ?: return emptyMap()
    return escapingUnsafeCellFieldsOf(structDecl, sameFileLayoutItems(), cleanOwner)
}

/** The cell fields of the struct that [literal] makes, which any file of the crate may declare. */
internal fun KotlinJ2KEmitter.escapingUnsafeCellFieldsForLiteral(literal: Expr.Struct): Map<String, EscapingUnsafeCellSpec> {
    if (literal.fields.toList().none { unwrapUnsafeCellNewCallExpr(it.expr, this) != null }) return emptyMap()
    val owner = expressionTypes?.itemOf(literal) ?: return emptyMap()
    val struct = owner.item as? Item.Struct ?: return emptyMap()
    return escapingUnsafeCellFieldsOf(struct, expressionTypes!!.implementationsOf(owner), rustTypeIdentToKotlin(struct.ident.cleanIdent()))
}

private fun KotlinJ2KEmitter.escapingUnsafeCellFieldsOf(
    structDecl: Item.Struct,
    users: List<Item>,
    cleanOwner: String,
): Map<String, EscapingUnsafeCellSpec> {
    val isTransparent = StructLayoutComputer.parseStructRepr(structDecl.attrs).isTransparent
    if (isOpaqueFfiHandleStruct(structDecl)) {
        return emptyMap()
    }
    val fields =
        when (val f = structDecl.fields) {
            is Fields.Named ->
                f.fields.named
                    .toList()
                    .filterNot { isDocOnlyCfgAttribute(it.attrs) }
                    .mapIndexed { idx, field ->
                        rustFieldIdentToKotlin(field.ident?.toString() ?: "field$idx") to field.ty
                    }
            is Fields.Unnamed ->
                f.fields.unnamed
                    .toList()
                    .filterNot { isDocOnlyCfgAttribute(it.attrs) }
                    .let { list -> list.mapIndexed { idx, field -> tupleFieldPropertyName(idx, list.size) to field.ty } }
            is Fields.Unit -> emptyList()
        }
    val out = linkedMapOf<String, EscapingUnsafeCellSpec>()
    for ((fieldName, fieldTy) in fields) {
        val (innerSyn, isBox) = unwrapBoxOrDirectUnsafeCellInner(fieldTy, this) ?: continue
        if (isTransparent && !isBox) continue
        if (!isBox && isZeroSizedOpaqueMarkerFieldType(innerSyn)) continue
        var dotGetFound = false
        val getScanner =
            object : Visit() {
                override fun visitExprMethodCall(e: Expr.MethodCall) {
                    if (e.method.toString().removePrefix("r#") == "get" && e.args.isEmpty()) {
                        val recvField = unwrapParenOrGroupExpr(e.receiver) as? Expr.Field
                        val memberName =
                            when (val m = recvField?.member) {
                                is Member.Named -> rustFieldIdentToKotlin(m.ident.toString())
                                is Member.Unnamed -> tupleFieldPropertyName(m.index.index.toInt(), fields.size)
                                null -> null
                            }
                        if (memberName == fieldName) {
                            dotGetFound = true
                        }
                    }
                    super.visitExprMethodCall(e)
                }
            }
        users.forEach(getScanner::visitItem)
        if (!isBox && !dotGetFound) continue
        resolveEscapingUnsafeCellSpecForInnerSyn(innerSyn, cleanOwner, isBoxWrapped = isBox)?.let { spec ->
            out[fieldName] = spec
        }
    }
    return out
}

private val RAW_MEMORY_AND_LAYOUT_IDENTS: Set<String>
    get() = activeRules().words("rawMemoryAndLayoutIdents")

private val MANAGED_SLICE_BASES: Set<String>
    get() = activeRules().words("managedSliceBases")

private val VIEW_OFFSET_SLICE_BASES: Set<String>
    get() = activeRules().words("viewOffsetSliceBases")

private fun KotlinJ2KEmitter.extractManagedSliceAsPtrTarget(
    expr: Expr,
    selfTypeName: String?,
): Pair<Expr, String>? {
    var cur = unwrapParenOrGroupExpr(expr)
    if (cur is Expr.Cast) {
        val rawCast = singleUnqualifiedPathIdent(unwrapSynType(cur.ty))?.removePrefix("r#")
        if (rawCast != "usize" && rawCast != "isize") return null
        cur = unwrapParenOrGroupExpr(cur.expr)
    } else if (cur is Expr.MethodCall &&
        cur.method.cleanIdent() == "addr" &&
        cur.args.isEmpty() &&
        cur.turbofish == null
    ) {
        cur = unwrapParenOrGroupExpr(cur.receiver)
    }
    val mc = cur as? Expr.MethodCall ?: return null
    val mcMethod = mc.method.cleanIdent()
    if ((mcMethod != "as_ptr" && mcMethod != "as_mut_ptr") || !mc.args.isEmpty() || mc.turbofish != null) {
        return null
    }
    val recvTy = inferExprRenderedType(mc.receiver, selfTypeName)?.removeSuffix("?")?.trim() ?: return null
    val rawBase = recvTy.simpleKotlinTypeName()
    val isManagedSlice =
        rawBase in MANAGED_SLICE_BASES ||
            isPrimitiveArrayRenderedType(recvTy) ||
            (rawBase.endsWith("Slice") && rawBase != "Slice")
    return if (isManagedSlice) mc.receiver to rawBase else null
}

internal fun KotlinJ2KEmitter.tryRenderManagedSlicePointerDistance(
    subPtrExpr: Expr,
    basePtrExpr: Expr,
    mode: String,
    indent: String,
    selfTypeName: String?,
): String? {
    val (subSliceExpr, subBase) = extractManagedSliceAsPtrTarget(subPtrExpr, selfTypeName) ?: return null
    val (baseSliceExpr, baseBase) = extractManagedSliceAsPtrTarget(basePtrExpr, selfTypeName) ?: return null
    val subRendered = renderExpr(subSliceExpr, indent, selfTypeName)
    val baseRendered = renderExpr(baseSliceExpr, indent, selfTypeName)
    val isViewOffsetType = subBase in VIEW_OFFSET_SLICE_BASES || (subBase.endsWith("Slice") && subBase != "Slice")
    val diffExpr =
        when {
            isViewOffsetType && baseBase == subBase -> "(($subRendered).offset - ($baseRendered).offset)"
            subBase == "String" || subBase == "CharSequence" -> "(($baseRendered).length - ($subRendered).length)"
            else -> "(($baseRendered).size - ($subRendered).size)"
        }
    val (asUsize, asIsize) = if (headerContext.rawAbiMode) "" to "" else ".toUsize()" to ".toIsize()"
    return when (mode) {
        "offset_from", "byte_offset_from" -> "$diffExpr$asIsize"
        "sub", "wrapping_sub", "unchecked_sub", "offset_from_unsigned", "sub_ptr" -> "$diffExpr$asUsize"
        "saturating_sub" -> "$diffExpr.coerceAtLeast(0)$asUsize"
        "checked_sub" -> "run { val kmSliceDiff = $diffExpr; if (kmSliceDiff >= 0) kmSliceDiff$asUsize else null }"
        else -> null
    }
}

internal fun sameFileNestedItems(items: List<Item>): List<Item> =
    items.flatMap { item ->
        listOf(item) + if (item is Item.Mod) (item.content as? ModContent.Inline)?.let { sameFileNestedItems(it.items) }.orEmpty() else emptyList()
    }

internal class SameFileLayoutIndex(
    root: io.github.kotlinmania.syn.File,
) {
    val items: List<Item>
    val hasRawMemoryOrFfiUsage: Boolean
    val structsByKtName: Map<String, List<Item.Struct>>
    val simpleStructsByKtName: Map<String, Item.Struct?>
    val topFnsByRawName: Map<String, Item.Fn?>
    val typeAliasesByIdent: Map<String, List<Item.ItemType>>
    val typeAliasesByKtName: Map<String, List<Item.ItemType>>
    val traitsByIdent: Map<String, List<Item.Trait>>
    val traitImpls: List<Item.Impl>
    val implsBySelfIdent: Map<String, List<Item.Impl>>
    val useItems: List<Item.Use>
    val nonInlineModuleKtNames: Set<String>

    init {
        val collected = mutableListOf<Item>()
        var foundRawMemoryOrFfi = false
        val visitor =
            object : Visit() {
                override fun visitItem(i: Item) {
                    if (itemHasDocOnlyCfg(i)) return
                    collected.add(i)
                    super.visitItem(i)
                }

                override fun visitItemForeignMod(i: Item.ForeignMod) {
                    foundRawMemoryOrFfi = true
                    super.visitItemForeignMod(i)
                }

                override fun visitTypePtr(t: SynType.Ptr) {
                    foundRawMemoryOrFfi = true
                    super.visitTypePtr(t)
                }

                override fun visitPath(p: Path) {
                    if (p.segments.toList().any { it.ident.toString().removePrefix("r#") in RAW_MEMORY_AND_LAYOUT_IDENTS }) {
                        foundRawMemoryOrFfi = true
                    }
                    super.visitPath(p)
                }
            }
        visitor.visitFile(root)
        items = collected
        hasRawMemoryOrFfiUsage = foundRawMemoryOrFfi

        val structs = linkedMapOf<String, MutableList<Item.Struct>>()
        val simpleStructs = linkedMapOf<String, Item.Struct?>()
        val topFns = linkedMapOf<String, Item.Fn?>()
        val aliases = linkedMapOf<String, MutableList<Item.ItemType>>()
        val aliasesKt = linkedMapOf<String, MutableList<Item.ItemType>>()
        val traits = linkedMapOf<String, MutableList<Item.Trait>>()
        val tImpls = mutableListOf<Item.Impl>()
        val selfImpls = linkedMapOf<String, MutableList<Item.Impl>>()
        val uses = mutableListOf<Item.Use>()
        val extMods = linkedSetOf<String>()

        for (item in collected) {
            when (item) {
                is Item.Struct -> {
                    val ktName = rustTypeIdentToKotlin(item.ident.toString())
                    structs.getOrPut(ktName) { mutableListOf() }.add(item)
                    if (item.generics.params.isEmpty()) {
                        simpleStructs[ktName] = if (ktName in simpleStructs) null else item
                    }
                }
                is Item.Fn -> {
                    val rawKey =
                        item.sig.ident
                            .toString()
                            .removePrefix("r#")
                    topFns[rawKey] = if (rawKey in topFns) null else item
                }
                is Item.ItemType -> {
                    val rawIdent = item.ident.toString()
                    aliases.getOrPut(rawIdent) { mutableListOf() }.add(item)
                    val ktIdent = rustTypeIdentToKotlin(rawIdent)
                    aliasesKt.getOrPut(ktIdent) { mutableListOf() }.add(item)
                }
                is Item.Trait -> {
                    traits.getOrPut(item.ident.toString()) { mutableListOf() }.add(item)
                }
                is Item.Impl -> {
                    if (item.traitPath != null) {
                        tImpls.add(item)
                    }
                    val selfPath = (item.selfType as? SynType.Path)?.takeIf { it.qself == null }
                    val selfIdent =
                        selfPath
                            ?.path
                            ?.segments
                            ?.last()
                            ?.ident
                            ?.toString()
                    if (selfIdent != null) {
                        selfImpls.getOrPut(selfIdent) { mutableListOf() }.add(item)
                    }
                }
                is Item.Use -> uses.add(item)
                is Item.Mod -> {
                    if (item.content !is ModContent.Inline) {
                        extMods.add(rustModuleIdentToKotlin(item.ident.toString().replace('-', '_')))
                    }
                }
                else -> {}
            }
        }

        structsByKtName = structs
        simpleStructsByKtName = simpleStructs
        topFnsByRawName = topFns
        typeAliasesByIdent = aliases
        typeAliasesByKtName = aliasesKt
        traitsByIdent = traits
        traitImpls = tImpls
        implsBySelfIdent = selfImpls
        useItems = uses
        nonInlineModuleKtNames = extMods
    }
}

private object SameFileLayoutIndexCache {
    var cachedRoot: io.github.kotlinmania.syn.File? = null
    var cachedIndex: SameFileLayoutIndex? = null

    fun get(root: io.github.kotlinmania.syn.File): SameFileLayoutIndex {
        val existingRoot = cachedRoot
        val existingIndex = cachedIndex
        if (existingRoot === root && existingIndex != null) {
            return existingIndex
        }
        val built = SameFileLayoutIndex(root)
        cachedRoot = root
        cachedIndex = built
        return built
    }
}

internal fun KotlinJ2KEmitter.sameFileLayoutIndex(): SameFileLayoutIndex {
    val root = TranslationSession.sourceLayoutFile ?: file
    return SameFileLayoutIndexCache.get(root)
}

/** Whether this file reads native memory or calls C, on any of the architectures it is written for. */
internal fun KotlinJ2KEmitter.usesRawMemoryOrFfi(): Boolean =
    sameFileLayoutIndex().hasRawMemoryOrFfiUsage ||
        TranslationSession.partialEmission
            ?.items
            ?.usesRawMemory == true

internal fun KotlinJ2KEmitter.sameFileLayoutItems(): List<Item> =
    sameFileLayoutIndex().items

internal fun KotlinJ2KEmitter.localFileUniqueTopFn(rawName: String): Item.Fn? =
    sameFileLayoutIndex().topFnsByRawName[rawName]

internal fun KotlinJ2KEmitter.sameFileUniqueTopFn(rawName: String): Item.Fn? =
    sameFileLayoutIndex().topFnsByRawName[rawName]
        ?: CrateFnAstRegistry.lookupTopFn(headerContext.crateFnAstRegistryKey, rawName)

internal fun KotlinJ2KEmitter.sameFileUniqueSimpleStruct(ktName: String): Item.Struct? =
    sameFileLayoutIndex().simpleStructsByKtName[ktName]

/** The one struct of this file with the Kotlin name [ktName], generic or not. */
internal fun KotlinJ2KEmitter.sameFileUniqueStruct(ktName: String): Item.Struct? =
    sameFileLayoutIndex().structsByKtName[ktName]?.singleOrNull()

internal fun KotlinJ2KEmitter.transparentDeclaration(owner: String?): Item.Struct? {
    val trimmed = owner?.headKotlinTypePath() ?: return null
    val idx = sameFileLayoutIndex()
    if ('.' in trimmed) {
        val prefix = trimmed.substringBeforeLast('.')
        val pkg = headerContext.packageName?.trim()
        val lastModSeg = prefix.substringAfterLast('.')
        if (prefix != pkg && lastModSeg in idx.nonInlineModuleKtNames) {
            return null
        }
    }
    val name = trimmed.substringAfterLast('.')
    return idx.structsByKtName[name]?.singleOrNull()
}

private val UNSAFE_CELL_PREFIXES: List<List<String>> =
    listOf(listOf("crate", "cell"), listOf("core", "cell"), listOf("std", "cell"))

private fun KotlinJ2KEmitter.runtimeCellField(type: SynType): SynType? {
    val path = (type as? SynType.Path)?.takeIf { it.qself == null }?.path ?: return null
    val segments = path.segments.toList()
    val owner = segments.lastOrNull()?.identText() ?: return null
    if (transparentDeclaration(owner) != null) return null

    fun imported(tree: UseTree, prefix: List<String>): Boolean =
        when (tree) {
            is UseTree.Path -> tree.tree?.let { imported(it, prefix + tree.ident.toString()) } ?: false
            is UseTree.Group -> tree.items.toList().any { imported(it, prefix) }
            is UseTree.Name ->
                prefix in UNSAFE_CELL_PREFIXES &&
                    tree.ident.toString() == "UnsafeCell" &&
                    (tree.rename?.ident?.toString() ?: tree.ident.toString()) == owner
            is UseTree.Glob -> false
        }

    val qualified = segments.dropLast(1).map { it.identText() }
    val supported =
        (owner == "UnsafeCell" && qualified in UNSAFE_CELL_PREFIXES) ||
            (segments.size == 1 && sameFileLayoutIndex().useItems.any { imported(it.tree, emptyList()) })
    if (!supported) return null
    val typeArgs = segments.last().arguments.angleTypeArgs()
    return typeArgs.singleOrNull()
}

/** Receiverless functions which construct a transparent wrapper need layout
 * evidence as part of their public contract, not inferred from a Kotlin value.
 */
internal fun KotlinJ2KEmitter.transparentConstructorField(
    selfType: String?,
    block: Block?,
    visiting: MutableSet<String> = linkedSetOf(),
): Pair<String, String>? {
    if (selfType == null || block == null) return null
    val declaration = transparentDeclaration(selfType) ?: return null
    val field = sourceTransparentField(declaration, selfType) ?: return null
    val owner = declaration.ident.toString()
    if (!visiting.add("$owner:${block.hashCode()}")) return null
    var constructs = false
    val visitor =
        object : Visit() {
            override fun visitExprStruct(e: Expr.Struct) {
                val lastIdent = e.path.lastIdentText()
                if (lastIdent == "Self" || lastIdent == owner) constructs = true
                super.visitExprStruct(e)
            }

            override fun visitExprCall(e: Expr.Call) {
                val fnPath = (e.func as? Expr.Path)?.path
                val segments = fnPath?.segments?.toList().orEmpty()
                val lastIdent = segments.lastOrNull()?.identText()
                if (lastIdent == "Self" || lastIdent == owner) constructs = true
                if (segments.size == 2 && (segments.first().identText() == "Self" || segments.first().identText() == owner)) {
                    val method = segments.last().identText()
                    val called =
                        sameFileLayoutIndex()
                            .implsBySelfIdent[owner]
                            .orEmpty()
                            .flatMap { it.items.filterIsInstance<ImplItem.Fn>() }
                            .filter { it.sig.ident.toString() == method && it.sig.inputs.firstOrNull() !is FnArg.Receiver }
                    if (called.any { transparentConstructorField(selfType, it.block, visiting.toMutableSet()) != null }) {
                        constructs = true
                    }
                }
                super.visitExprCall(e)
            }
        }
    visitor.visitBlock(block)
    return if (constructs) field.first to transparentFactoryLayoutType(declaration, selfType) else null
}

internal fun sourceSingleField(item: Item.Struct) =
    when (val fields = item.fields) {
        is Fields.Named -> {
            val named = fields.fields.named.toList()
            named.singleOrNull()
        }
        is Fields.Unnamed -> {
            val unnamed = fields.fields.unnamed.toList()
            unnamed.singleOrNull()
        }
        is Fields.Unit -> null
    }

internal fun hasConcreteScalarTransparentLayout(item: Item.Struct): Boolean =
    item.vis is Visibility.Public &&
        item.generics.params.none { it is GenericParam.TypeParam || it is GenericParam.ConstParam } &&
        StructLayoutComputer.parseStructRepr(item.attrs).isTransparent &&
        fixedScalarPointerCodec(sourceSingleField(item)?.ty) != null

internal data class SourceAssociatedParameter(
    val owner: String,
    val trait: String,
    val associated: String,
    val projectedOwner: SynType? = null,
)

private fun genericProjectionPredicates(generics: Generics): List<Pair<String, WherePredicate.TypePredicate>> {
    val parameters = generics.typeParamIdentNames().toSet()
    return generics.wherePredicatesList().filterIsInstance<WherePredicate.TypePredicate>().mapNotNull { predicate ->
        val path = unwrapSynType(predicate.boundedTy) as? SynType.Path ?: return@mapNotNull null
        if (path.qself == null && path.path.segments.size < 2) return@mapNotNull null
        val owner =
            path.qself?.let { singleUnqualifiedPathIdent(unwrapSynType(it.ty)) } ?: path.path.segments
                .first()
                ?.identText()
        owner?.takeIf { it in parameters }?.let { it to predicate }
    }
}

internal fun projectedWhereTraitPaths(generics: Generics): Map<String, List<Path>> =
    genericProjectionPredicates(generics)
        .mapNotNull { (_, predicate) ->
            val name = extractAssocProjectionNameFromType(predicate.boundedTy) ?: return@mapNotNull null
            val paths =
                predicate.bounds
                    .toList()
                    .filterIsInstance<TypeParamBound.Trait>()
                    .filter { it.maybe == null }
                    .map { it.path }
            if (paths.isEmpty()) null else name to paths
        }.groupBy({ it.first }, { it.second })
        .mapValues { (_, paths) -> paths.flatten() }

internal fun KotlinJ2KEmitter.sourceAssociatedParameters(
    generics: Generics,
    ownerTypeSimpleName: String? = null,
): List<SourceAssociatedParameter> {
    val typeParams = generics.params.toList().filterIsInstance<GenericParam.TypeParam>()
    val declaredTypeParams = typeParams.map { it.ident.toString() }
    val declaredTypeParamSet = declaredTypeParams.toSet()
    val boundsByParam = linkedMapOf<String, MutableList<TypeParamBound>>()
    for (parameter in typeParams) {
        val list = boundsByParam.getOrPut(parameter.ident.toString()) { mutableListOf() }
        list.addAll(parameter.bounds.toList())
    }
    val whereClause = generics.whereClause
    val wherePreds = whereClause?.predicates?.toList().orEmpty()
    for (pred in wherePreds) {
        val tp = pred as? WherePredicate.TypePredicate ?: continue
        val paramIdent = singleUnqualifiedPathIdent(unwrapSynType(tp.boundedTy)) ?: continue
        if (paramIdent in declaredTypeParamSet) {
            val list = boundsByParam.getOrPut(paramIdent) { mutableListOf() }
            list.addAll(tp.bounds.toList())
        }
    }
    val ownerSimple = ownerTypeSimpleName ?: currentBoundedTypeName?.headKotlinTypePath()
    fun boundParameters(rawParamIdent: String, bounds: List<TypeParamBound>, projectedOwner: SynType? = null): List<SourceAssociatedParameter> =
        bounds
            .filterIsInstance<TypeParamBound.Trait>()
            .filter { bound ->
                val bIdent = bound.path.lastIdentText()
                val lastSegArgs =
                    bound.path.segments
                        .last()
                        ?.arguments
                bIdent != "SimdElement" &&
                    bIdent != "MaskElement" &&
                    !(bIdent in setOf("Fn", "FnMut", "FnOnce") && lastSegArgs is PathArguments.Parenthesized)
            }.flatMap { bound ->
                val trait = bound.path.lastIdentText().orEmpty()
                val sameFileAssocs =
                    sameFileLayoutIndex()
                        .traitsByIdent[trait]
                        ?.singleOrNull()
                        ?.items
                        ?.filterIsInstance<TraitItem.AssocType>()
                        .orEmpty()
                        .mapNotNull { if (it.default == null) rustTypeIdentToKotlin(it.ident.toString()) else null }
                val assocNames = sameFileAssocs.ifEmpty { lookupTraitDefaultlessAssocTypes(rustTypeIdentToKotlin(trait), bound.path) }
                val explicit =
                    if (projectedOwner == null) {
                        emptySet()
                    } else {
                        val arguments =
                            bound.path.segments
                                .last()
                                ?.arguments as? PathArguments.AngleBracketed
                        arguments
                            ?.args
                            ?.toList()
                            .orEmpty()
                            .filterIsInstance<GenericArgument.AssocTypeArg>()
                            .mapTo(hashSetOf()) { rustTypeIdentToKotlin(it.assoc.ident.toString()) }
                    }
                val directAssocs =
                    assocNames.mapNotNull {
                        if (it != ownerSimple && it !in explicit) SourceAssociatedParameter(rawParamIdent, trait, it, projectedOwner) else null
                    }
                val constraintAssocs =
                    (
                        bound.path.segments
                            .last()
                            ?.arguments as? PathArguments.AngleBracketed
                    )?.args
                        ?.toList()
                        .orEmpty()
                        .filterIsInstance<GenericArgument.ConstraintArg>()
                        .flatMap { ca ->
                            val caAssocKt = rustTypeIdentToKotlin(ca.constraint.ident.cleanIdent())
                            val caProjectedOwner =
                                SynType.Path(
                                    qself = null,
                                    path =
                                        Path(
                                            leadingColon = null,
                                            segments =
                                                PathSegmentList().apply {
                                                    push(PathSegment(Ident.new(rawParamIdent, Span.callSite()), PathArguments.None)) { PathSep.default() }
                                                    push(PathSegment(ca.constraint.ident, PathArguments.None)) { PathSep.default() }
                                                },
                                        ),
                                )
                            boundParameters(rawParamIdent, ca.constraint.bounds.toList(), caProjectedOwner)
                                .filter { it.associated != caAssocKt }
                        }
                directAssocs + constraintAssocs
            }
    val direct = declaredTypeParams.flatMap { name -> boundParameters(name, boundsByParam[name].orEmpty()) }
    val projected =
        genericProjectionPredicates(generics).flatMap { (owner, predicate) ->
            boundParameters(owner, predicate.bounds.toList(), predicate.boundedTy)
        }
    return (direct + projected).distinct()
}

internal fun KotlinJ2KEmitter.sourceAssociatedArguments(path: Path, selfType: String?): List<String> {
    val segment = path.segments.last() ?: return emptyList()
    val rawIdent = segment.cleanIdent()
    val cycleKey = "$rawIdent:${segment.arguments.toTokenStream()}"
    if (!activeSourceAssocLookupKeys.add(cycleKey)) return emptyList()
    return try {
        val declaration = transparentDeclaration(rawIdent)
        val enumDecl =
            if (declaration == null) {
                sameFileNestedItems(file.items)
                    .filterIsInstance<Item.Enum>()
                    .singleOrNull { rustTypeIdentToKotlin(it.ident.toString()) == rustTypeIdentToKotlin(rawIdent) }
            } else {
                null
            }
        val ktRaw = rustTypeIdentToKotlin(rawIdent)
        val nonConstAngleTypeArgs =
            segment.arguments.angleTypeArgs().filter { ta ->
                val id = singleUnqualifiedPathIdent(unwrapSynType(ta))
                id == null || rustValueIdentToKotlin(id) !in activeConstParamNames
            }
        val crossFileGenerics =
            if (declaration == null && enumDecl == null && ktRaw != "NonZero" && ktRaw != "Atomic") {
                val scopedCandidates = scopedAbiKeysForRenderedType(ktRaw) + ktRaw
                scopedCandidates.firstNotNullOfOrNull { key ->
                    CrateFnAstRegistry
                        .lookupStructGenerics(headerContext.crateFnAstRegistryKey, key)
                        ?.takeIf { g ->
                            nonConstAngleTypeArgs.isNotEmpty() && nonConstAngleTypeArgs.size == g.typeParamIdentNames().size
                        }
                }
            } else {
                null
            }
        val declGenerics = declaration?.generics ?: enumDecl?.generics ?: crossFileGenerics
        if (declGenerics == null) {
            val rawFirstArgSyn = segment.arguments.firstAngleTypeArg()
            val renderedFirst = rawFirstArgSyn?.let { renderType(it, selfType) }
            return resolveStdlibAssociatedArgs(rustTypeIdentToKotlin(rawIdent), rawFirstArgSyn, renderedFirst)
        }
        val parameters = declGenerics.typeParamIdentNames()
        val substitutions = parameters.zip(nonConstAngleTypeArgs).toMap()
        sourceAssociatedParameters(declGenerics).map { parameter ->
            val actual = parameter.projectedOwner?.let { resolveLayoutType(it, substitutions) } ?: substitutions[parameter.owner]
            val scopeAssocBinding =
                actual?.let { actTy ->
                    val u = unwrapSynType(actTy)
                    val pathSegs =
                        (u as? SynType.Path)
                            ?.takeIf { it.qself == null }
                            ?.path
                            ?.segments
                            ?.toList()
                            .orEmpty()
                    when (pathSegs.size) {
                        1 -> {
                            val keyKt = rustTypeIdentToKotlin(pathSegs[0].cleanIdent())
                            currentTypeParamAssocBindings[keyKt]?.get(parameter.associated)
                        }
                        2 -> {
                            val ownerKt = rustTypeIdentToKotlin(pathSegs[0].cleanIdent())
                            val assocKt = rustTypeIdentToKotlin(pathSegs[1].cleanIdent())
                            val liftedOwnerKt = resolveLiftedAssocParamName(ownerKt, assocKt)
                            liftedOwnerKt?.let { currentTypeParamAssocBindings[it]?.get(parameter.associated) }
                                ?: currentTypeParamAssocBindings[assocKt]?.get(parameter.associated)
                                ?: if (assocKt == "IntoIter" && parameter.associated == "Item") {
                                    currentTypeParamAssocBindings[ownerKt]?.get("Item")
                                } else {
                                    null
                                }
                        }
                        else -> null
                    }
                }
            val binding = actual?.let { sourceAssociatedBinding(it, parameter.associated, parameter.trait) } ?: scopeAssocBinding
            val renderedIteratorItem =
                if (binding == null && parameter.associated == "Item" && actual != null) {
                    renderType(actual, selfType)
                        .removeSuffix("?")
                        .trim()
                        .asKotlinRenderedType()
                        ?.singleArgOf("Iterator", "Iterable")
                        ?.takeIf { it.isNotEmpty() && it != "*" }
                } else {
                    null
                }
            when {
                binding != null -> renderType(binding, selfType)
                renderedIteratorItem != null -> renderedIteratorItem
                parameter.trait == "ToOwned" && parameter.associated == "Owned" && actual != null -> {
                    val unwrappedActual = unwrapSynType(actual)
                    val pathIdent = singleUnqualifiedPathIdent(unwrappedActual)?.removePrefix("r#")
                    when {
                        pathIdent == "str" -> "String"
                        unwrappedActual is SynType.Slice -> "MutableList<${renderType(unwrappedActual.elem, selfType)}>"
                        pathIdent != null && rustTypeIdentToKotlin(pathIdent) !in activeTypeParamNames ->
                            renderType(unwrappedActual, selfType)
                        else -> {
                            val actualOwnerKt = pathIdent?.let(::rustTypeIdentToKotlin)
                            resolveLiftedAssocParamName(actualOwnerKt, parameter.associated) ?: parameter.associated
                        }
                    }
                }
                else -> {
                    val actualOwnerKt =
                        actual
                            ?.let(::unwrapSynType)
                            ?.let(::singleUnqualifiedPathIdent)
                            ?.let(::rustTypeIdentToKotlin)
                    resolveLiftedAssocParamName(actualOwnerKt, parameter.associated) ?: parameter.associated
                }
            }
        }
    } finally {
        activeSourceAssocLookupKeys.remove(cycleKey)
    }
}

internal fun substituteSourceType(type: SynType, substitutions: Map<String, SynType>): SynType =
    object : SynTypeProjectionFolder() {
        override fun rewriteUnqualifiedTypePath(type: SynType, segments: List<PathSegment>): SynType? =
            singleUnqualifiedPathIdent(type)?.let(substitutions::get)?.deepCopy()
    }.foldType(type.deepCopy())

internal fun KotlinJ2KEmitter.sourceAssociatedBinding(
    owner: SynType,
    associated: String,
    trait: String? = null,
): SynType? {
    fun match(pattern: SynType, actual: SynType, parameters: Set<String>, bindings: MutableMap<String, SynType>): Boolean {
        val singlePatName = singleUnqualifiedPathIdent(pattern)
        if (singlePatName != null && singlePatName in parameters) {
            val previous = bindings[singlePatName]
            if (previous != null) return previous.toTokenStream().toString() == actual.toTokenStream().toString()
            bindings[singlePatName] = actual
            return true
        }
        if (pattern is SynType.Ptr && actual is SynType.Ptr) {
            return pattern.mutability.toTokenStream().toString() == actual.mutability.toTokenStream().toString() &&
                match(pattern.elem, actual.elem, parameters, bindings)
        }
        if (pattern is SynType.Tuple && actual is SynType.Tuple) {
            val patternElements = pattern.elems.toList()
            val actualElements = actual.elems.toList()
            return patternElements.size == actualElements.size &&
                patternElements.zip(actualElements).all { (patternElem, actualElem) -> match(patternElem, actualElem, parameters, bindings) }
        }
        val p = pattern as? SynType.Path
        val a = actual as? SynType.Path
        if (p != null && a != null && p.qself == null && a.qself == null) {
            if (p.path.lastIdentText() != a.path.lastIdentText()) return false
            val pa = p.path.lastAngleTypeArgs()
            val aa = a.path.lastAngleTypeArgs()
            return pa.size == aa.size && pa.zip(aa).all { (l, r) -> match(l, r, parameters, bindings) }
        }
        return pattern.toTokenStream().toString() == actual.toTokenStream().toString()
    }
    val ownerKtHint =
        (unwrapSynType(owner) as? SynType.Path)
            ?.takeIf { it.qself == null }
            ?.path
            ?.lastKotlinTypeName()
    val crossFileTraitImpls =
        if (ownerKtHint != null) {
            CrateFnAstRegistry.lookupTraitImplAsts(headerContext.crateFnAstRegistryKey, ownerKtHint)
        } else {
            emptyList()
        }
    val candidates =
        (sameFileLayoutIndex().traitImpls + crossFileTraitImpls)
            .mapNotNull { implementation ->
                if (trait != null && implementation.traitPath?.path?.lastIdentText() != trait) return@mapNotNull null
                val binding =
                    implementation.items
                        .filterIsInstance<ImplItem.AssocType>()
                        .singleOrNull { it.ident.toString() == associated }
                        ?: return@mapNotNull null
                val substitutions = linkedMapOf<String, SynType>()
                val parameters = implementation.generics.typeParamIdentNames().toSet()
                if (!match(implementation.selfType, owner, parameters, substitutions)) return@mapNotNull null
                substituteSourceType(binding.ty, substitutions)
            }.distinctBy { it.toTokenStream().toString() }
    return candidates.singleOrNull()
}

internal fun KotlinJ2KEmitter.resolveLayoutType(
    type: SynType,
    substitutions: Map<String, SynType>,
    visiting: Set<String> = emptySet(),
): SynType {
    fun resolveProjectionBinding(firstIdent: String, assocIdent: String): SynType? {
        val owner = substitutions[firstIdent] ?: return null
        return sourceAssociatedBinding(substituteSourceType(owner, substitutions - firstIdent), assocIdent)
    }

    val substituted =
        object : SynTypeProjectionFolder() {
            override val foldReplacementResult: Boolean = true

            override fun rewriteUnqualifiedTypePath(type: SynType, segments: List<PathSegment>): SynType? =
                if (segments.size == 2) resolveProjectionBinding(segments.first().identText(), segments.last().identText()) else null
        }.foldType(substituteSourceType(type, substitutions))
    val path = substituted.unqualifiedPath() ?: return substituted
    val key = substituted.toTokenStream().toString()
    if (key in visiting) return substituted
    val segments = path.segments.toList()
    if (segments.size == 2) {
        resolveProjectionBinding(segments.first().identText(), segments.last().identText())?.let {
            return resolveLayoutType(it, substitutions, visiting + key)
        }
    }
    val alias = sameFileLayoutIndex().typeAliasesByIdent[segments.last().identText()]?.singleOrNull() ?: return substituted
    val parameters = alias.generics.typeParamIdentNames()
    return resolveLayoutType(alias.ty, substitutions + parameters.zip(segments.last().arguments.angleTypeArgs()), visiting + key)
}

internal fun KotlinJ2KEmitter.sourceStorageAlias(item: Item.ItemType): Item.Struct? = sourceStorageAliasTarget(item.ty)

/** Returns the transparent storage struct when a Rust type alias with target [aliasTarget] is emitted as a concrete Kotlin class. */
internal fun KotlinJ2KEmitter.sourceStorageAliasTarget(aliasTarget: SynType): Item.Struct? {
    val path = aliasTarget.unqualifiedPath() ?: return null
    val declaration = transparentDeclaration(path.lastIdentText()) ?: return null
    if (sourceAssociatedParameters(declaration.generics).isEmpty()) return null
    return declaration.takeIf { sourceTransparentField(declaration, declaration.ident.toString()) != null }
}

internal fun KotlinJ2KEmitter.sourceStorageAliasField(item: Item.ItemType, declaration: Item.Struct): SynType {
    val substitutions = layoutSubstitutions(item.ty, declaration, emptyMap())
    return resolveLayoutType(requireNotNull(sourceSingleField(declaration)).ty, substitutions)
}

private fun KotlinJ2KEmitter.constLayoutSubstitutions(
    type: SynType,
    declaration: Item.Struct,
): Map<String, Expr> {
    val angleArgs =
        (
            (type as? SynType.Path)
                ?.path
                ?.segments
                ?.toList()
                ?.lastOrNull()
                ?.arguments as? PathArguments.AngleBracketed
        )?.args
            ?.toList()
            ?.filter { it !is GenericArgument.LifetimeArg }
            .orEmpty()
    if (angleArgs.isEmpty()) return emptyMap()
    val nonLifetimeParams =
        declaration.generics.params
            .toList()
            .filter { it !is GenericParam.LifetimeParam }
    val out = linkedMapOf<String, Expr>()
    for ((idx, param) in nonLifetimeParams.withIndex()) {
        if (param !is GenericParam.ConstParam) continue
        val arg = angleArgs.getOrNull(idx) ?: continue
        val expr =
            when (arg) {
                is GenericArgument.ConstArg -> arg.expr
                is GenericArgument.TypeArg ->
                    (unwrapSynType(arg.type) as? SynType.Path)
                        ?.takeIf { it.qself == null }
                        ?.let { Expr.Path(emptyList(), null, it.path) }
                else -> null
            } ?: continue
        out[param.ident.cleanIdent()] = expr
    }
    return out
}

private fun substituteConstInSynType(
    type: SynType,
    constSubs: Map<String, Expr>,
): SynType {
    if (constSubs.isEmpty()) return type
    return object : Fold() {
        override fun foldExpr(e: Expr): Expr {
            val path = e as? Expr.Path
            val ident = if (path != null && path.qself == null && path.path.segments.size == 1) path.path.lastCleanIdent() else null
            val sub = ident?.let(constSubs::get)
            return sub?.deepCopy() ?: super.foldExpr(e)
        }
    }.foldType(type.deepCopy())
}

private fun KotlinJ2KEmitter.layoutSubstitutions(
    type: SynType,
    declaration: Item.Struct,
    substitutions: Map<String, SynType>,
): Map<String, SynType> {
    val path = (type as? SynType.Path)?.path ?: return substitutions
    val args = path.lastAngleTypeArgs().map { resolveLayoutType(it, substitutions) }
    val params = declaration.generics.typeParamIdentNames()
    return params.zip(args).toMap()
}

private fun KotlinJ2KEmitter.layoutRenderedType(type: SynType, selfType: String?, substitutions: Map<String, SynType>): String =
    renderType(resolveLayoutType(type, substitutions), selfType)

internal fun KotlinJ2KEmitter.rustPathDependencyScalarLayout(type: SynType, renderedType: String): String? {
    if (headerContext.rustPathDependencyAbis.isEmpty()) return null
    val path = type.unqualifiedPath() ?: return null
    val owner = renderedType.headKotlinTypePath()
    if (owner.isEmpty() || owner != renderedType) return null
    val qualifiedOwner =
        if ('.' in owner) {
            owner
        } else {
            if (owner in inspector.declaredTypeNames || owner in activeTypeParamNames) return null
            val raw = path.takeIf { it.segments.size == 1 }?.lastCleanIdent()
            val sourceBinding =
                raw
                    ?.takeIf { rustTypeIdentToKotlin(it) == owner }
                    ?.let(scopeBuilder::resolveModuleBinding)
                    ?.takeUnless { it.isModuleImport }
                    ?.importedPath
            sourceBinding ?: importedSimpleNameToPkg[owner]?.let { "$it.$owner" } ?: return null
        }
    val (namespace, provider) = lookupRustPathDependencyAbi(qualifiedOwner) ?: return null
    val scopedOwner = qualifiedOwner.removePrefix("$namespace.")
    if (scopedOwner !in provider.concreteScalarTransparentLayoutOwners) return null
    return "$owner.typeLayout()"
}

internal fun KotlinJ2KEmitter.sourcePointerLayout(
    type: SynType,
    selfType: String?,
    available: Map<String, String> = emptyMap(),
    substitutions: Map<String, SynType> = emptyMap(),
    visiting: Set<String> = emptySet(),
): String? = SourcePointerLayoutResolver(this).resolve(type, selfType, available, substitutions, visiting)

internal fun KotlinJ2KEmitter.localReprCStruct(type: SynType): Item.Struct? {
    val name = type.unqualifiedPath()?.singleSegment()?.cleanIdent() ?: return null
    val declaration =
        activeLocalBlockItems.filterIsInstance<Item.Struct>().firstOrNull {
            it.ident.cleanIdent() == name && !itemHasDocOnlyCfg(it)
        } ?: return null
    return declaration.takeIf { StructLayoutComputer.parseStructRepr(it.attrs).isReprC }
}

internal fun Item.Struct.localTypeLayoutName(): String {
    val start = ident.span().start()
    return "localTypeLayoutL${start.line}C${start.column}"
}

internal fun KotlinJ2KEmitter.transparentFactoryLeaf(
    declaration: Item.Struct,
    selfType: String?,
): Pair<SynType, Map<String, SynType>> = SourcePointerLayoutResolver(this).transparentFactoryLeaf(declaration, selfType)

internal fun KotlinJ2KEmitter.transparentFactoryLayoutType(declaration: Item.Struct, selfType: String?): String =
    SourcePointerLayoutResolver(this).transparentFactoryLayoutType(declaration, selfType)

internal fun KotlinJ2KEmitter.transparentFactoryLayout(declaration: Item.Struct, selfType: String?): String =
    SourcePointerLayoutResolver(this).transparentFactoryLayout(declaration, selfType)

internal fun KotlinJ2KEmitter.transparentConstructionLayout(declaration: Item.Struct, selfType: String?): String =
    SourcePointerLayoutResolver(this).transparentConstructionLayout(declaration, selfType)

internal fun KotlinJ2KEmitter.renderTransparentFieldLayoutArg(
    layoutExpr: String,
    declaration: Item.Struct,
): List<String> {
    if (layoutExpr.startsWith("NativeHandleTypeLayout<")) {
        val formalTps = collectGenericTypeParamNames(declaration.generics)
        val innerTps = KotlinTokenWalker(layoutExpr.removePrefix("NativeHandleTypeLayout")).collectFilteredIdentifiers()
        if (innerTps.any { it in formalTps && it !in activeTypeParamNames }) {
            return emptyList()
        }
    }
    return listOf("fieldLayout = $layoutExpr")
}

/**
 * Resolves `TypeLayout<T>` expressions for raw pointers, `#[repr(transparent)]` wrappers,
 * `UnsafeCell<T>` interiors, fixed-size arrays, and `StructLayoutComputer`-backed structs.
 */
private class SourcePointerLayoutResolver(
    private val emitter: KotlinJ2KEmitter,
) {
    private val headerContext get() = emitter.headerContext
    private val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    private val memPkg = "$coreNs.mem"

    private fun importMem(symbol: String, expr: String): String {
        CoreIntrinsicLowering.registerCoreImport(emitter, "$memPkg.$symbol")
        return expr
    }

    private fun primitiveLayouts(memberExpr: String): String =
        importMem("PrimitiveLayouts", "PrimitiveLayouts.$memberExpr")

    private fun receiverPointerLayout(type: String, selfType: String?): String? {
        if (selfType == null || emitter.currentTypedLocals["this"] != selfType) return null
        val selfSimple = selfType.simpleKotlinTypeName()
        val alias = emitter.sameFileLayoutIndex().typeAliasesByKtName[selfSimple]?.singleOrNull()
        val declaration = emitter.transparentDeclaration(selfType) ?: alias?.let(emitter::sourceStorageAlias) ?: return null
        var fieldName = emitter.sourceTransparentField(declaration, selfType)?.first ?: return null
        var fieldType =
            if (alias != null) {
                emitter.sourceStorageAliasField(alias, declaration)
            } else {
                sourceSingleField(declaration)?.ty ?: return null
            }
        var owner = "this"
        val visited = linkedSetOf<String>()
        while (visited.add(fieldType.toTokenStream().toString())) {
            val rendered = emitter.renderType(fieldType, selfType)
            if (rendered == type) return "$owner.fieldLayout"
            owner += ".$fieldName"
            val runtimeField = emitter.runtimeCellField(fieldType)
            if (runtimeField != null) {
                fieldName = "value"
                fieldType = runtimeField
                continue
            }
            val nested = emitter.transparentDeclaration(rendered) ?: return null
            fieldName = emitter.sourceTransparentField(nested, rendered)?.first ?: return null
            val nestedFieldTy = sourceSingleField(nested)?.ty ?: return null
            fieldType = emitter.resolveLayoutType(nestedFieldTy, emitter.layoutSubstitutions(fieldType, nested, emptyMap()))
        }
        return null
    }

    fun resolve(
        type: SynType,
        selfType: String?,
        available: Map<String, String> = emptyMap(),
        substitutions: Map<String, SynType> = emptyMap(),
        visiting: Set<String> = emptySet(),
    ): String? {
        val layoutIdx = emitter.sameFileLayoutIndex()
        val sourcePath = type.unqualifiedPath()
        val sourceType =
            if (sourcePath?.isIdent("Self") == true) {
                emitter.currentStandaloneImplSelfSynType
                    ?: selfType
                        ?.simpleKotlinTypeName()
                        ?.let { layoutIdx.typeAliasesByKtName[it]?.singleOrNull() }
                        ?.let { SynType.Path(null, Path.from(it.ident)) }
                    ?: type
            } else {
                type
            }
        val original = substituteSourceType(sourceType, substitutions)
        val aliasPath = original as? SynType.Path
        val alias = aliasPath?.path?.lastIdentText()?.let { layoutIdx.typeAliasesByIdent[it]?.singleOrNull() }
        if (alias != null) {
            val declaration = emitter.sourceStorageAlias(alias)
            if (declaration != null) {
                val aliasRendered = emitter.renderType(original, selfType)
                if (aliasRendered in visiting) return null
                val fieldType = emitter.sourceStorageAliasField(alias, declaration)
                val aliasArguments = aliasPath.path.lastAngleTypeArgs()
                val aliasParameters = alias.generics.typeParamIdentNames()
                val fieldLayout =
                    resolve(fieldType, selfType, available, substitutions + aliasParameters.zip(aliasArguments), visiting + aliasRendered)
                        ?: return null
                val fieldName = requireNotNull(emitter.sourceTransparentField(declaration, declaration.ident.toString())).first
                return importMem(
                    "TransparentTypeLayout",
                    "TransparentTypeLayout($fieldLayout, { ptr, layout -> $aliasRendered(ptr, layout) }, { it.$fieldName })",
                )
            }
        }
        val resolved = emitter.resolveLayoutType(sourceType, substitutions)
        val rendered = emitter.renderType(resolved, selfType)
        available[rendered]?.let { return it }
        emitter.rustPathDependencyScalarLayout(resolved, rendered)?.let { return it }
        if (resolved is SynType.Tuple && resolved.elems.isEmpty()) return primitiveLayouts("UNIT")
        if (resolved is SynType.Array) {
            val elemRendered = emitter.renderType(resolved.elem, selfType)
            val length = emitter.renderUsize(resolved.len, "", selfType)
            val lengthInt = emitter.normalizeArrayLengthToIntExpr(length, resolved.len, selfType)
            if (!emitter.headerContext.rawAbiMode) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                val elementLayout = resolve(resolved.elem, selfType, available, substitutions, visiting + rendered) ?: return null
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.array.RustArray")
                return "RustArray.typeLayout($elementLayout, $lengthInt)"
            }
            val primFactory = emitter.primitiveArrayLayoutFactory(resolved.elem, elemRendered, emitter.activeCfgProfile.pointerWidth.toLong())
            if (primFactory != null) {
                return importMem("PrimitiveArrayLayouts", "PrimitiveArrayLayouts.$primFactory($lengthInt)")
            }
            val elementLayout = resolve(resolved.elem, selfType, available, substitutions, visiting + rendered) ?: return null
            return importMem("fixedListTypeLayout", "fixedListTypeLayout($elementLayout, $lengthInt)")
        }
        if (resolved is SynType.Slice) {
            val elementLayout = resolve(resolved.elem, selfType, available, substitutions, visiting + rendered) ?: return null
            val sourceLayout = available.values.singleOrNull() ?: return null
            return importMem(
                "fixedListTypeLayout",
                "fixedListTypeLayout($elementLayout, (($sourceLayout).sizeBytes / ($elementLayout).strideBytes).toInt())",
            )
        }
        val expectedLayoutTypes = setOf("TypeLayout<$rendered>", "$memPkg.TypeLayout<$rendered>")
        if (emitter.currentTypedLocals["fieldLayout"] in expectedLayoutTypes) return "fieldLayout"
        val matchingDict = emitter.currentTypedLocals.entries.singleOrNull { it.value in expectedLayoutTypes }
        if (matchingDict != null) return matchingDict.key
        emitter.sameFileFixedWidthEnumLayout(rendered)?.let { return it }
        if (rendered.endsWith("?") && emitter.isRuntimeRustCharType(rendered.removeSuffix("?").trim())) {
            return emitter.primitiveTypeLayoutExpression(rendered)
        }
        if (emitter.isRuntimeRustCharType(rendered)) return emitter.primitiveTypeLayoutExpression(rendered)
        fixedScalarPointerCodec(resolved, emitter::crateHasItsOwn)?.let { return importMem("PrimitiveLayouts", it) }
        when (val primitive = singleUnqualifiedPathIdent(resolved)) {
            "f16", "F16" -> return primitiveLayouts("F16_LAYOUT")
            "f32" -> return primitiveLayouts("F32")
            "f64" -> return primitiveLayouts("F64")
            "f128", "F128" -> return primitiveLayouts("F128_LAYOUT")
            "char" -> return primitiveLayouts("CHAR")
            "isize", "usize" -> {
                if (headerContext.rawAbiMode) {
                    val width = emitter.activeCfgProfile.pointerWidth
                    val prefix = if (primitive == "isize") "I" else "U"
                    return primitiveLayouts("$prefix$width")
                }
                val sourceKind = emitter.resolveNumericKind(emitter.renderType(sourceType, selfType)) ?: emitter.resolveNumericKind(rendered)
                return primitiveLayouts(scalarNumericCodecName(sourceKind) ?: primitive.uppercase())
            }
            "i128" -> return primitiveLayouts("I128")
            "u128" -> return primitiveLayouts("U128")
        }
        scalarNumericCodecName(emitter.resolveNumericKind(rendered))?.let { codecName ->
            return primitiveLayouts(codecName)
        }
        receiverPointerLayout(rendered, selfType)?.let { return it }
        if (resolved is SynType.Ptr) {
            if (!headerContext.rawAbiMode) {
                return primitiveLayouts(if (resolved.mutability is PointerMutability.Mut) "MUT_PTR" else "CONST_PTR")
            }
            val factory = if (resolved.mutability is PointerMutability.Mut) "mutPtrLayout" else "constPtrLayout"
            return primitiveLayouts("$factory<${emitter.renderType(resolved.elem, selfType)}>(${emitter.activeCfgProfile.pointerWidth}L)")
        }
        if (resolved is SynType.Reference && resolved.mutability != null && !headerContext.rawAbiMode) {
            val referent = emitter.resolveLayoutType(resolved.elem, substitutions)
            val scalarName = singleUnqualifiedPathIdent(referent)
            if (fixedScalarPointerCodec(referent) != null || scalarName in EXTENDED_SCALAR_POINTED_PRIMITIVES) {
                val innerLayout = resolve(referent, selfType, available, substitutions, visiting + rendered) ?: return null
                val ptrWidth = emitter.activeCfgProfile.pointerWidth
                return primitiveLayouts("mutableReferenceLayout<${emitter.renderType(referent, selfType)}>($innerLayout, ${ptrWidth}L)")
            }
            return null
        }
        if (rendered in visiting) return null
        emitter.runtimeCellField(resolved)?.let { fieldType ->
            val fieldLayout = resolve(fieldType, selfType, available, substitutions, visiting + rendered) ?: return null
            val rawHead = rendered.headKotlinTypePath()
            val ctorLambda =
                if (emitter.transparentDeclaration(rendered) == null) {
                    "{ ptr, layout -> $rawHead.new(layout.readNative(ptr.rawAddress), layout) }"
                } else {
                    "{ ptr, layout -> $rendered(ptr, layout) }"
                }
            return importMem(
                "TransparentTypeLayout",
                "TransparentTypeLayout($fieldLayout, $ctorLambda, { it.value })",
            )
        }
        val localDeclaration = emitter.localReprCStruct(resolved)
        val declaration = localDeclaration ?: emitter.transparentDeclaration(rendered) ?: return null
        val field = emitter.sourceTransparentField(declaration, rendered)
        if (field != null) {
            val nested = emitter.layoutSubstitutions(resolved, declaration, emptyMap())
            val constSubs = emitter.constLayoutSubstitutions(resolved, declaration)
            val rawSingleTy = sourceSingleField(declaration)?.ty ?: return null
            val singleTy = substituteConstInSynType(rawSingleTy, constSubs)
            val fieldLayout = resolve(singleTy, selfType, available, nested, visiting + rendered) ?: return null
            val wrapper =
                importMem(
                    "TransparentTypeLayout",
                    "TransparentTypeLayout($fieldLayout, { ptr, layout -> $rendered(ptr, layout) }, { it.${field.first} })",
                )
            return sourceStorageAlignment(declaration)?.let { importMem("AlignedTypeLayout", "AlignedTypeLayout($wrapper, ${it}L)") }
                ?: wrapper
        }
        if (!headerContext.rawAbiMode) {
            val structLayout = StructLayoutComputer.computeStructLayout(declaration, emitter)
            if (structLayout == null) {
                val explicitAlign = sourceStorageAlignment(declaration) ?: return null
                val handle = importMem("NativeHandleTypeLayout", "NativeHandleTypeLayout<$rendered>()")
                return importMem("AlignedTypeLayout", "AlignedTypeLayout($handle, ${explicitAlign}L)")
            }
            val ownerBase = rustTypeIdentToKotlin(declaration.ident.toString())
            val nonLifetimeParams =
                declaration.generics.params
                    .toList()
                    .filter { it !is GenericParam.LifetimeParam }
            val rawAngleArgs =
                (
                    (resolved as? SynType.Path)
                        ?.path
                        ?.segments
                        ?.toList()
                        ?.lastOrNull()
                        ?.arguments as? PathArguments.AngleBracketed
                )?.args
                    ?.toList()
                    ?.filter { it !is GenericArgument.LifetimeArg }
                    .orEmpty()
            val typeArgByParamKt = linkedMapOf<String, SynType>()
            val constArgByParamKt = linkedMapOf<String, GenericArgument>()
            val kotlinTypeArgs = mutableListOf<String>()
            for ((idx, param) in nonLifetimeParams.withIndex()) {
                val arg = rawAngleArgs.getOrNull(idx) ?: continue
                when (param) {
                    is GenericParam.TypeParam -> {
                        val tyArg = (arg as? GenericArgument.TypeArg)?.type ?: continue
                        typeArgByParamKt[rustTypeIdentToKotlin(param.ident.cleanIdent())] = tyArg
                        kotlinTypeArgs += emitter.renderType(tyArg, selfType)
                    }
                    is GenericParam.ConstParam -> {
                        constArgByParamKt[rustValueIdentToKotlin(param.ident.cleanIdent())] = arg
                    }
                    else -> {}
                }
            }
            val argExprs =
                structLayout.requiredTypeLayoutParams.map { spec ->
                    val paramLayoutName = spec.paramName
                    if (paramLayoutName.startsWith("typeLayout")) {
                        val tpName = paramLayoutName.removePrefix("typeLayout")
                        val argSyn = typeArgByParamKt[tpName] ?: return null
                        val argLayout = resolve(argSyn, selfType, available, substitutions, visiting + rendered) ?: return null
                        "$paramLayoutName = $argLayout"
                    } else {
                        val constArg = constArgByParamKt[paramLayoutName] ?: return null
                        val numKind = emitter.resolveNumericKind(spec.paramType)
                        val renderedConst =
                            when (constArg) {
                                is GenericArgument.ConstArg -> emitter.renderTypedNumericInitializer(constArg.expr, numKind, "", selfType)
                                is GenericArgument.TypeArg -> {
                                    val typePath = (unwrapSynType(constArg.type) as? SynType.Path)?.takeIf { it.qself == null }
                                    if (typePath != null) {
                                        val pathExpr = Expr.Path(emptyList(), null, typePath.path)
                                        emitter.renderTypedNumericInitializer(pathExpr, numKind, "", selfType)
                                    } else {
                                        return null
                                    }
                                }
                                else -> return null
                            }
                        "$paramLayoutName = $renderedConst"
                    }
                }
            val renderedTypeArgs = if (kotlinTypeArgs.isEmpty()) "" else "<${kotlinTypeArgs.joinToString(", ")}>"
            val factory = localDeclaration?.localTypeLayoutName() ?: "$ownerBase.typeLayout"
            return "$factory$renderedTypeArgs(${argExprs.joinToString(", ")})"
        }
        return null
    }

    private fun initialOwnerSubstitutions(declaration: Item.Struct, selfType: String?): Map<String, SynType> {
        val resolvedOwner = emitter.currentStandaloneImplSelfSynType?.let { emitter.resolveLayoutType(it, emptyMap()) } ?: return emptyMap()
        return if (emitter.transparentDeclaration(emitter.renderType(resolvedOwner, selfType)) == declaration) {
            emitter.layoutSubstitutions(resolvedOwner, declaration, emptyMap())
        } else {
            emptyMap()
        }
    }

    fun transparentFactoryLeaf(declaration: Item.Struct, selfType: String?): Pair<SynType, Map<String, SynType>> {
        var field = requireNotNull(sourceSingleField(declaration)).ty
        var substitutions = initialOwnerSubstitutions(declaration, selfType)
        val visiting = linkedSetOf<String>()
        while (true) {
            field = emitter.resolveLayoutType(field, substitutions)
            val rendered = emitter.renderType(field, selfType)
            if (!visiting.add(rendered)) return field to substitutions
            val runtimeField = emitter.runtimeCellField(field)
            if (runtimeField != null) {
                field = runtimeField
                continue
            }
            val nested = emitter.transparentDeclaration(rendered) ?: return field to emptyMap()
            if (emitter.sourceTransparentField(nested, rendered) == null) return field to emptyMap()
            substitutions = emitter.layoutSubstitutions(field, nested, emptyMap())
            field = requireNotNull(sourceSingleField(nested)).ty
        }
    }

    fun transparentFactoryLayoutType(declaration: Item.Struct, selfType: String?): String {
        val (leaf, substitutions) = transparentFactoryLeaf(declaration, selfType)
        return emitter.layoutRenderedType(leaf, selfType, substitutions)
    }

    fun transparentFactoryLayout(declaration: Item.Struct, selfType: String?): String {
        val (leaf, substitutions) = transparentFactoryLeaf(declaration, selfType)
        resolve(leaf, selfType, substitutions = substitutions)?.let { return it }
        return importMem("NativeHandleTypeLayout", "NativeHandleTypeLayout<${emitter.layoutRenderedType(leaf, selfType, substitutions)}>()")
    }

    fun transparentConstructionLayout(declaration: Item.Struct, selfType: String?): String {
        val declKt = rustTypeIdentToKotlin(declaration.ident.toString())
        val field =
            emitter.sourceTransparentField(declaration, selfType ?: declKt)
                ?: error("Transparent construction requires a source-proven single field")
        val substitutions = initialOwnerSubstitutions(declaration, selfType)
        resolve(requireNotNull(sourceSingleField(declaration)).ty, selfType, substitutions = substitutions)?.let { return it }
        if (selfType?.headKotlinTypePath() == declKt &&
            emitter.currentTypedLocals["this"] == selfType &&
            emitter.currentTypedLocals["fieldLayout"] == null
        ) {
            return "this.fieldLayout"
        }
        return importMem("NativeHandleTypeLayout", "NativeHandleTypeLayout<${field.second}>()")
    }
}

internal fun KotlinJ2KEmitter.sourceInitializerType(expression: Expr): SynType? =
    SourceAstTypeInferrer(this).inferInitializer(expression)

internal fun KotlinJ2KEmitter.sourceReceiverMethodReturn(receiver: Expr, method: String): SynType? =
    SourceAstTypeInferrer(this).inferReceiverMethodReturn(receiver, method)

/**
 * Infers unlowered `SynType` shapes directly from Rust AST expressions for pointer dereferences,
 * raw address-of (`&raw const`/`&raw mut`), pointer casts/arithmetic, and `UnsafeCell::get`.
 */
private class SourceAstTypeInferrer(
    private val emitter: KotlinJ2KEmitter,
) {
    fun inferInitializer(expression: Expr): SynType? {
        val source = unwrapExprParens(expression)
        if (source is Expr.Path && source.qself == null && source.path.segments.size == 1) {
            val raw = source.path.lastIdentText().orEmpty()
            val cleanRaw = raw.removePrefix("r#")
            val local = emitter.scopeBuilder.resolveLocalKotlinName(cleanRaw) ?: rustValueIdentToKotlin(raw)
            emitter.currentSourceParameterTypes[local]?.let { return it }
            emitter.currentTypedLocals[local]?.trim()?.asKotlinRenderedType()?.let { parsed ->
                val sliceElem = parsed.singleArgOf("MutableList", "List")
                if (sliceElem != null) {
                    val prefix = if (parsed.simpleName == "MutableList") "&mut " else "&"
                    SynAstFragmentParser.parseSynTypeFromString("$prefix[$sliceElem]")?.let { return it }
                }
            }
            val matchingFn =
                emitter.activeLocalBlockItems
                    .filterIsInstance<Item.Fn>()
                    .firstOrNull { !itemHasDocOnlyCfg(it) && it.sig.cleanFnName() == cleanRaw }
                    ?: emitter.sameFileUniqueTopFn(cleanRaw)
            if (matchingFn != null && !matchingFn.sig.hasSelfReceiver()) {
                val fnArgs =
                    NamedArgList().apply {
                        matchingFn.sig.inputs
                            .toList()
                            .filterIsInstance<FnArg.Typed>()
                            .forEach { arg ->
                                push(NamedArg(emptyList(), null, arg.patType.ty)) { Comma.default() }
                            }
                    }
                return SynType.FnPtr(
                    lifetimes = null,
                    unsafety = (matchingFn.sig.safety as? Safety.Unsafe)?.token,
                    abi = matchingFn.sig.abi,
                    fnToken = matchingFn.sig.fnToken,
                    parenToken = matchingFn.sig.parenToken,
                    inputs = fnArgs,
                    variadic = null,
                    output = matchingFn.sig.output,
                )
            }
        }
        val block =
            when (source) {
                is Expr.Const -> source.block
                is Expr.BlockExpr -> source.block
                is Expr.Unsafe -> source.block
                else -> null
            }
        if (block != null) {
            return (block.stmts.lastOrNull() as? Stmt.ExprStmt)?.expr?.let(::inferInitializer)
        }
        return when (source) {
            is Expr.Reference -> inferInitializer(source.expr)?.let { SynType.Reference(source.andToken, null, source.mutability, it) }
            is Expr.RawAddr -> {
                val place = unwrapExprParens(source.expr)
                val elemType =
                    if (place is Expr.Unary && place.op is UnOp.Deref) {
                        (inferInitializer(place.expr) as? SynType.Ptr)?.elem
                    } else {
                        inferInitializer(place)
                    }
                elemType?.let { SynType.Ptr(Star.default(), source.mutability, it) }
            }
            is Expr.Unary if source.op is UnOp.Deref -> {
                when (val innerTy = inferInitializer(source.expr)) {
                    is SynType.Ptr -> innerTy.elem
                    is SynType.Reference -> innerTy.elem
                    else -> null
                }
            }
            is Expr.Field -> inferFieldInitializer(source)
            is Expr.Struct ->
                SynType.Path(source.qself, source.path).takeIf { emitter.localReprCStruct(it) != null }
                    ?: inferGenericStructLiteralType(source)
            is Expr.Call -> CoreIntrinsicLowering.inferCoreIntrinsicReturnSynType(source, emitter) ?: inferFnCallInitializer(source)
            is Expr.MethodCall -> inferMethodCallInitializer(source)
            is Expr.Cast -> {
                val resolvedCast = emitter.resolveInferredFnPtrCastType(source, null) ?: source.ty
                val castPtr = unwrapSynType(resolvedCast) as? SynType.Ptr
                if (castPtr != null && unwrapSynType(castPtr.elem) is SynType.Infer) {
                    val srcElem =
                        inferInitializer(source.expr)?.let { inferredSrc ->
                            when (val unwrappedSrc = unwrapSynType(inferredSrc)) {
                                is SynType.Reference -> unwrappedSrc.elem
                                is SynType.Ptr -> unwrappedSrc.elem
                                else -> unwrappedSrc
                            }
                        }
                    if (srcElem != null) castPtr.copy(elem = srcElem) else resolvedCast
                } else {
                    resolvedCast
                }
            }
            is Expr.Repeat -> inferInitializer(source.expr)?.let { SynType.Array(it, source.len) }
            is Expr.Array -> inferArrayLiteralInitializer(source, expression)
            is Expr.Tuple -> {
                val elemList = SynTypeList()
                var allKnown = true
                for (elem in source.elems.toList()) {
                    val inferredElem = inferInitializer(elem)
                    if (inferredElem == null) {
                        allKnown = false
                        break
                    }
                    elemList.push(inferredElem) { Comma.default() }
                }
                if (allKnown) SynType.Tuple(source.parenToken, elemList) else null
            }
            is Expr.Lit -> inferLiteralInitializer(source.lit, expression)
            else -> null
        }
    }

    private fun findSameFileStructByKotlinName(ownerKt: String): Item.Struct? =
        emitter.activeLocalBlockItems
            .filterIsInstance<Item.Struct>()
            .firstOrNull { rustTypeIdentToKotlin(it.ident.cleanIdent()) == ownerKt }
            ?: sameFileNestedItems(emitter.file.items)
                .filterIsInstance<Item.Struct>()
                .firstOrNull { rustTypeIdentToKotlin(it.ident.cleanIdent()) == ownerKt }

    private fun inferGenericStructLiteralType(source: Expr.Struct): SynType? {
        if (source.qself != null) return null
        val ownerRaw = source.path.lastIdentText() ?: return null
        val ownerKt = rustTypeIdentToKotlin(ownerRaw)
        val structItem = findSameFileStructByKotlinName(ownerKt) ?: return null
        val formalTpNames =
            structItem.generics.params
                .toList()
                .filterIsInstance<GenericParam.TypeParam>()
                .map { it.ident.cleanIdent() }
        if (formalTpNames.isEmpty()) return null
        val existingArgs = source.path.lastAngleTypeArgs()
        if (existingArgs.size == formalTpNames.size) return SynType.Path(null, source.path)
        val namedFields =
            (structItem.fields as? Fields.Named)
                ?.fields
                ?.named
                ?.toList()
                ?.associateBy { it.ident?.cleanIdent() }
                ?: return null
        val formalSet = formalTpNames.toSet()
        val bindings = linkedMapOf<String, SynType>()
        fun unify(formal: SynType, actual: SynType) {
            val f = unwrapSynType(formal)
            val a = unwrapSynType(actual)
            val fSingle = singleUnqualifiedPathIdent(f)
            if (fSingle != null && fSingle in formalSet && fSingle !in bindings) {
                bindings[fSingle] = a
                return
            }
            when {
                f is SynType.Reference && a is SynType.Reference -> unify(f.elem, a.elem)
                f is SynType.Reference -> unify(f.elem, a)
                a is SynType.Reference -> unify(f, a.elem)
                f is SynType.Ptr && a is SynType.Ptr -> unify(f.elem, a.elem)
                f is SynType.Slice && a is SynType.Slice -> unify(f.elem, a.elem)
                f is SynType.Slice && a is SynType.Array -> unify(f.elem, a.elem)
                f is SynType.Array && a is SynType.Array -> unify(f.elem, a.elem)
                f is SynType.Tuple && a is SynType.Tuple ->
                    f.elems
                        .toList()
                        .zip(a.elems.toList())
                        .forEach { (fe, ae) -> unify(fe, ae) }
                f is SynType.Path && a is SynType.Path && f.qself == null && a.qself == null &&
                    f.path.lastIdentText() == a.path.lastIdentText() ->
                    f.path
                        .lastAngleTypeArgs()
                        .zip(a.path.lastAngleTypeArgs())
                        .forEach { (fa, aa) -> unify(fa, aa) }
            }
        }
        for (fv in source.fields.toList()) {
            val fieldName = (fv.member as? Member.Named)?.ident?.cleanIdent() ?: continue
            val formalFieldTy = namedFields[fieldName]?.ty ?: continue
            val actualFieldTy = inferInitializer(fv.expr) ?: continue
            unify(formalFieldTy, actualFieldTy)
        }
        val inferredArgs = formalTpNames.mapNotNull { bindings[it] }
        if (inferredArgs.size != formalTpNames.size) return null
        val argSrc = inferredArgs.joinToString(", ") { it.toTokenStream().toString() }
        return SynAstFragmentParser.parseSynTypeFromString("$ownerRaw<$argSrc>")
    }

    private fun inferFieldInitializer(source: Expr.Field): SynType? {
        val baseSyn = inferInitializer(source.base) ?: inferReceiverExpression(source.base)
        val basePath = (baseSyn?.let(::unwrapSynType) as? SynType.Path)?.takeIf { it.qself == null }?.path
        val ownerRaw = basePath?.lastIdentText() ?: return null
        val ownerKt =
            if (ownerRaw == "Self") {
                (emitter.currentStandaloneImplSelfSynType ?: emitter.currentAttachedImplSelfSynType)
                    ?.let { emitter.renderType(it, null).headKotlinTypePath() }
            } else {
                rustTypeIdentToKotlin(ownerRaw)
            } ?: return null
        val fieldKt =
            when (val m = source.member) {
                is Member.Named -> rustFieldIdentToKotlin(m.ident.toString())
                is Member.Unnamed -> tupleFieldPropertyName(m.index.index.toInt(), emitter.inspector.tupleStructArityByType[ownerKt] ?: 1)
            }
        val rawFieldSyn = emitter.inspector.structFieldSynTypesByType[ownerKt]?.get(fieldKt) ?: return null
        val actualTypeArgs = basePath.lastAngleTypeArgs()
        if (actualTypeArgs.isNotEmpty()) {
            val formalTpNames =
                findSameFileStructByKotlinName(ownerKt)
                    ?.generics
                    ?.params
                    ?.toList()
                    ?.filterIsInstance<GenericParam.TypeParam>()
                    ?.map { it.ident.cleanIdent() }
                    .orEmpty()
            if (formalTpNames.size == actualTypeArgs.size) {
                return substituteSourceType(rawFieldSyn, formalTpNames.zip(actualTypeArgs).toMap())
            }
        }
        return rawFieldSyn
    }

    private fun inferMethodCallInitializer(source: Expr.MethodCall): SynType? {
        val rawMethod = source.method.cleanIdent()
        if (rawMethod in POINTER_CAST_METHODS && source.args.isEmpty()) {
            val baseRecvTy = inferInitializer(source.receiver)
            val basePtr = baseRecvTy as? SynType.Ptr
            val targetElem = source.firstTurbofishTypeArg() ?: basePtr?.elem
            if (targetElem != null) {
                val star = basePtr?.starToken ?: Star.default()
                return when {
                    rawMethod == "cast_mut" -> synPtrType(targetElem, isMut = true, star = star)
                    rawMethod == "cast_const" -> synPtrType(targetElem, isMut = false, star = star)
                    basePtr != null -> SynType.Ptr(star, basePtr.mutability, targetElem)
                    else -> synPtrType(targetElem, isMut = true, star = star)
                }
            }
        }
        if ((rawMethod == "as_ptr" || rawMethod == "as_mut_ptr") && source.args.isEmpty()) {
            val recvSyn = inferInitializer(source.receiver)
            val recvIsNonNull =
                recvSyn?.let(::unwrapSynType).let { u ->
                    (u is SynType.Ptr && u.mutability is PointerMutability.Mut) ||
                        (u is SynType.Path && u.path.lastIdentText() == "NonNull")
                }
            val inferredElem =
                emitter.sourceArrayLocal(source.receiver)?.second
                    ?: unwrapPointerContainerElem(recvSyn, preserveSliceForNonNull = rawMethod == "as_ptr")
            if (inferredElem != null) {
                return synPtrType(inferredElem, isMut = rawMethod == "as_mut_ptr" || recvIsNonNull)
            }
        }
        if (rawMethod in RAW_POINTER_ARITH_METHODS && source.args.size == 1) {
            inferInitializer(source.receiver)?.let { return it }
        }
        if (rawMethod in setOf("get_unchecked", "get_unchecked_mut") &&
            source.args.size == 1 &&
            unwrapExprParens(source.args.first()!!) is Expr.Range
        ) {
            inferInitializer(source.receiver)?.let { return it }
        }
        return inferReceiverMethodReturn(source.receiver, rawMethod)
    }

    private fun unwrapPointerContainerElem(
        ty: SynType?,
        preserveSliceForNonNull: Boolean = false,
    ): SynType? {
        val u = ty?.let(::unwrapSynType) ?: return null
        return when (u) {
            is SynType.Reference -> unwrapPointerContainerElem(u.elem, preserveSliceForNonNull) ?: u.elem
            is SynType.Ptr -> u.elem
            is SynType.Slice -> u.elem
            is SynType.Array -> u.elem
            is SynType.Path -> {
                val lastSeg = u.path.segments.last() ?: return null
                val ident = lastSeg.cleanIdent()
                if (ident == "str") return parseU8SynType()
                if (ident !in POINTER_CONTAINER_WRAPPERS) return null
                val firstArg = lastSeg.arguments.firstAngleTypeArg() ?: return null
                if (ident == "NonNull" && preserveSliceForNonNull) return firstArg
                when (val inner = unwrapSynType(firstArg)) {
                    is SynType.Slice -> inner.elem
                    is SynType.Array -> inner.elem
                    is SynType.Path if inner.path.lastIdentText() == "str" -> parseU8SynType()
                    else -> firstArg
                }
            }
            else -> null
        }
    }

    private fun inferFnCallInitializer(call: Expr.Call): SynType? {
        val rawPath = call.func.unqualifiedPath() ?: return null
        val path = rawPath.segments.toList()
        val last = path.lastOrNull()
        val lastIdent = last?.identText()
        if ((lastIdent == "null_mut" || lastIdent == "null") && lastIdent !in emitter.inspector.declaredTopLevelFnRawNames) {
            val element = last.arguments.angleTypeArgs().singleOrNull()
            if (element != null) return synPtrType(element, isMut = lastIdent == "null_mut")
        }
        if (lastIdent in setOf("slice_from_raw_parts_mut", "slice_from_raw_parts") &&
            call.args.size == 2 &&
            lastIdent !in emitter.inspector.declaredTopLevelFnRawNames
        ) {
            val rawPtrArg = call.args.toList()[0]
            val elemTy =
                unwrapPointerContainerElem(inferInitializer(rawPtrArg))
                    ?: emitter.inferErasedPointerPointeeRenderedType(rawPtrArg, null)?.let { SynAstFragmentParser.parseSynTypeFromString(it) }
            if (elemTy != null) {
                val sliceSyn = SynType.Slice(elemTy, Bracket(Span.callSite()))
                return synPtrType(sliceSyn, isMut = lastIdent == "slice_from_raw_parts_mut")
            }
        }
        if (path.size >= 2 &&
            path[path.size - 2].cleanIdent() == "NonNull" &&
            lastIdent in setOf("from", "new", "new_unchecked") &&
            call.args.size == 1
        ) {
            val rawArgTy =
                call.args
                    .toList()
                    .firstOrNull()
                    ?.let(::inferInitializer)
                    ?.let(::unwrapSynType)
            val pointee =
                when (rawArgTy) {
                    is SynType.Reference -> rawArgTy.elem
                    is SynType.Ptr -> rawArgTy.elem
                    else -> rawArgTy
                }
            if (pointee != null) return synPtrType(pointee, isMut = true)
        }
        if (path.size == 1) {
            val declaration = emitter.transparentDeclaration(path.single().identText())
            if (declaration != null && declaration.generics.params.isEmpty()) {
                return SynType.Path(null, Path.from(declaration.ident))
            }
        }
        if (path.size == 2) {
            val rawOwner = path.first().identText()
            val owner =
                if (rawOwner == "Self") {
                    (emitter.currentStandaloneImplSelfSynType ?: emitter.currentAttachedImplSelfSynType)
                        ?.let { unwrapSynType(it) as? SynType.Path }
                        ?.path
                        ?.lastIdentText()
                        ?: rawOwner
                } else {
                    rawOwner
                }
            val method = path.last().identText()
            val returns =
                emitter
                    .sameFileLayoutIndex()
                    .implsBySelfIdent[owner]
                    .orEmpty()
                    .flatMap { implementation ->
                        implementation.items
                            .filterIsInstance<ImplItem.Fn>()
                            .filter { it.sig.ident.toString() == method && it.sig.inputs.firstOrNull() !is FnArg.Receiver }
                            .mapNotNull { function ->
                                inferAssociatedFnReturn(implementation, function, call)
                            }
                    }.distinctBy { it.toTokenStream().toString() }
            returns.singleOrNull()?.let { return it }
        }
        if (path.size >= 2) {
            val penultRaw = path[path.size - 2].cleanIdent()
            val methodRaw = path.last().cleanIdent()
            val methodKt = rustFunctionIdentToKotlin(methodRaw)
            val ownerKt =
                if (penultRaw.firstOrNull()?.isUpperCase() == true) {
                    rustTypeIdentToKotlin(penultRaw)
                } else {
                    null
                }
            if (ownerKt != null) {
                val crateMethod =
                    CrateFnAstRegistry.lookupMethod(emitter.headerContext.crateFnAstRegistryKey, ownerKt, methodRaw)
                        ?: CrateFnAstRegistry.lookupMethod(emitter.headerContext.crateFnAstRegistryKey, ownerKt, methodKt)
                if (crateMethod != null && !crateMethod.first.hasSelfReceiver()) {
                    val (sig, _, ownerGen) = crateMethod
                    val retSyn = extractReturnSynType(sig.output)
                    if (retSyn != null) {
                        val substitutions = linkedMapOf<String, SynType>()
                        val ownerTps = ownerGen.typeParamIdentNames()
                        if (ownerTps.isNotEmpty()) {
                            for (argExpr in call.args.toList()) {
                                val argParsed =
                                    emitter
                                        .inferExprRenderedType(argExpr, null)
                                        ?.removeSuffix("?")
                                        ?.trim()
                                        ?.asKotlinRenderedType()
                                if (argParsed != null && argParsed.simpleName == ownerKt && argParsed.typeArgs.size == ownerTps.size) {
                                    ownerTps.zip(argParsed.typeArgs).forEach { (tpRaw, argRendered) ->
                                        renderedKotlinTypeToSynType(argRendered)?.let { substitutions[tpRaw] = it }
                                    }
                                    break
                                }
                            }
                        }
                        val fnTps = sig.generics.typeParamIdentNames()
                        last?.arguments?.angleTypeArgs()?.forEachIndexed { idx, argTy ->
                            if (idx < fnTps.size && argTy !is SynType.Infer) substitutions[fnTps[idx]] = argTy
                        }
                        return substituteSourceType(retSyn, substitutions)
                    }
                }
            }
        }
        return null
    }

    private fun inferAssociatedFnReturn(
        implementation: Item.Impl,
        function: ImplItem.Fn,
        call: Expr.Call,
    ): SynType? {
        val parameters = (implementation.generics.typeParamIdentNames() + function.sig.generics.typeParamIdentNames()).toSet()
        val bindings = linkedMapOf<String, SynType>()

        fun bind(pattern: SynType, actual: SynType) {
            val parameter = singleUnqualifiedPathIdent(pattern)
            if (parameter != null && parameter in parameters) {
                bindings[parameter] = actual
                return
            }
            if (pattern is SynType.Ptr && actual is SynType.Ptr) bind(pattern.elem, actual.elem)
            if (pattern is SynType.Reference && actual is SynType.Reference) bind(pattern.elem, actual.elem)
        }

        val inputList = function.sig.inputs.toList()
        val inputs = inputList.filterIsInstance<FnArg.Typed>()
        inputs.zip(call.args.toList()).forEach { (input, argument) ->
            inferInitializer(argument)?.let { bind(input.patType.ty, it) }
        }
        val result = extractReturnSynType(function.sig.output)
        val returned = if ((result as? SynType.Path)?.path?.isIdent("Self") == true) implementation.selfType else result
        return returned?.let { substituteSourceType(it, bindings) }
    }

    private fun inferArrayLiteralInitializer(source: Expr.Array, expression: Expr): SynType? {
        val elements = source.elems.toList()
        val types = elements.map(::inferInitializer)
        val element = types.firstOrNull() ?: return null
        val elemTokens = element.toTokenStream().toString()
        if (!types.all { it?.toTokenStream()?.toString() == elemTokens }) return null
        val length = Expr.Lit(emptyList(), Lit.Int(LitInt.new(elements.size.toString(), "", expression.span())))
        return SynType.Array(element, length)
    }

    private fun inferLiteralInitializer(value: Lit, expression: Expr): SynType? {
        val name =
            when (value) {
                is Lit.Bool -> "bool"
                is Lit.Int -> {
                    val effectiveSuffix = value.value.suffix().ifEmpty { "i32" }
                    effectiveSuffix.takeIf { it in INTEGER_LITERAL_SUFFIXES }
                }
                else -> null
            } ?: return null
        return SynType.Path(null, Path.from(Ident.new(name, expression.span())))
    }

    private fun inferReceiverExpression(expression: Expr): SynType? {
        val source = unwrapExprParens(expression)
        if (source is Expr.Path && source.qself == null && source.path.isIdent("self")) {
            return emitter.currentStandaloneImplSelfSynType ?: emitter.currentAttachedImplSelfSynType
        }
        val field = source as? Expr.Field ?: return null
        val base = inferReceiverExpression(field.base) ?: return null
        val ownerName = (base as? SynType.Path)?.path?.lastIdentText() ?: return null
        val alias = emitter.sameFileLayoutIndex().typeAliasesByIdent[ownerName]?.singleOrNull()
        val declaration = emitter.transparentDeclaration(ownerName) ?: alias?.let(emitter::sourceStorageAlias)
        if (declaration != null) {
            val expected = emitter.sourceTransparentField(declaration, ownerName)?.first ?: return null
            val name =
                when (val member = field.member) {
                    is Member.Named -> rustFieldIdentToKotlin(member.ident.toString())
                    is Member.Unnamed -> tupleFieldPropertyName(member.index.index.toInt(), 1)
                }
            if (expected != name) return null
            return if (alias != null) {
                emitter.sourceStorageAliasField(alias, declaration)
            } else {
                val singleTy = sourceSingleField(declaration)?.ty ?: return null
                emitter.resolveLayoutType(singleTy, emitter.layoutSubstitutions(base, declaration, emptyMap()))
            }
        }
        return emitter.runtimeCellField(base)?.takeIf { (field.member as? Member.Named)?.ident?.toString() == "value" }
    }

    fun inferReceiverMethodReturn(receiver: Expr, method: String): SynType? {
        if (method == "get") {
            val cell = inferReceiverExpression(receiver)?.let(emitter::runtimeCellField)
            if (cell != null) return synPtrType(cell, isMut = true)
        }
        val path = unwrapExprParens(receiver).unqualifiedPath() ?: return null
        if (!path.isIdent("self")) return null
        val owner = (emitter.currentStandaloneImplSelfSynType ?: emitter.currentAttachedImplSelfSynType) as? SynType.Path ?: return null
        val ownerSegment = owner.path.segments.last() ?: return null
        val arguments = ownerSegment.arguments.angleTypeArgs()
        val results =
            emitter
                .sameFileLayoutIndex()
                .implsBySelfIdent[ownerSegment.identText()]
                .orEmpty()
                .flatMap { implementation ->
                    val parameters = implementation.generics.typeParamIdentNames()
                    val substitutions = parameters.zip(arguments).toMap() + ("Self" to owner)
                    implementation.items
                        .filterIsInstance<ImplItem.Fn>()
                        .filter { it.sig.ident.toString() == method && it.sig.inputs.firstOrNull() is FnArg.Receiver }
                        .mapNotNull { fn -> extractReturnSynType(fn.sig.output)?.let { substituteSourceType(it, substitutions) } }
                }.distinctBy { it.toTokenStream().toString() }
        return results.singleOrNull()
    }

    companion object {
        private val POINTER_CAST_METHODS: Set<String>
            get() = activeRules().words("pointerCastMethods")
        private val POINTER_CONTAINER_WRAPPERS: Set<String>
            get() = activeRules().words("pointerContainerWrappers")
        private val INTEGER_LITERAL_SUFFIXES: Set<String>
            get() = activeRules().words("integerLiteralSuffixes")

        private fun parseU8SynType(): SynType = SynAstFragmentParser.u8SynType()
    }
}

internal fun KotlinJ2KEmitter.primitiveArrayLayoutFactory(
    elemSynType: SynType,
    elemRenderedType: String,
    pointerWidthBits: Long,
): String? {
    val clean = elemRenderedType.trim()
    if (clean == "Boolean") return "booleanArray"
    return PrimitiveArrayTypeCatalog.layoutFactoryForKind(resolveNumericKind(clean))
}

internal fun KotlinJ2KEmitter.sourceArrayLocal(receiver: Expr): Pair<String, SynType>? {
    val unwrappedOuter = unwrapParenOrGroupExpr(receiver)
    val unwrapped = if (unwrappedOuter is Expr.Reference) unwrapParenOrGroupExpr(unwrappedOuter.expr) else unwrappedOuter
    val path = unwrapped.unqualifiedPath() ?: return null
    if (path.segments.size != 1) return null
    val raw = path.lastCleanIdent() ?: return null
    val name = scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw)
    val storage = currentAddressableLocals[name] ?: return null
    val element = currentAddressableArrayElementTypes[name] ?: return null
    return storage to element
}
