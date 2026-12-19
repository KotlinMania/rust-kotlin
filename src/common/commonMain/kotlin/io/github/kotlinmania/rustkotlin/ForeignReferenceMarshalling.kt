package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.SynType

/**
 * Kotlin forms of a Rust reference that already carry an address, or that are not one value in memory. A parameter
 * of one of these keeps the conversion it had.
 */
private val ADDRESS_CARRYING_RENDERED_TYPES =
    setOf("ConstPtr", "MutPtr", "MutRef", "Ref", "SliceRef", "SliceMut", "RustArray", "RustMutableReference", "NonNull", "String", "Long", "List", "MutableList")

/** What a foreign parameter is when its Rust type is a reference and its Kotlin form is an object. */
internal data class ForeignObjectReference(
    /** How the object is copied to native memory for the call; null when it has no layout to be copied through. */
    val marshal: ByReferenceMarshalSpec?,
)

/**
 * Rust passes `&T` and `&mut T` to C as the address of the value. The Kotlin form of a struct or a fixed array is
 * an object, which has no address, so the boundary gives C a copy in native memory: written through the value's
 * layout before the call, and for `&mut` read back into the object after it.
 *
 * Returns null when [ty] is not a reference or its Kotlin form [renderedType] carries an address already.
 * Otherwise the result holds the copying recipe, or none: an object with no layout cannot be handed to C, and the
 * binding must fail rather than pass an address the object does not have.
 */
internal fun KotlinJ2KEmitter.foreignObjectReference(
    ty: SynType,
    renderedType: String,
    paramName: String,
): ForeignObjectReference? {
    val reference = unwrapSynType(ty) as? SynType.Reference ?: return null
    if (headerContext.rawAbiMode) return null
    if (renderedType.trim().endsWith("?")) return null
    val (element, clean) = withoutStructAlias(reference.elem, renderedType.trim())
    val simple = clean.headKotlinTypePath().substringAfterLast('.')
    if (simple in ADDRESS_CARRYING_RENDERED_TYPES || resolveNumericKind(clean) != null || isOpaqueFfiHandleType(clean)) return null
    return ForeignObjectReference(objectCopyRecipe(element, clean, isMut = reference.mutability != null, paramName = paramName))
}

/**
 * A `&T` parameter of a foreign function whose pointee is an object the boundary can copy: the object's Kotlin
 * type and the recipe. Callers hold the object, as they do for `&mut T`, so the parameter is declared with its
 * type and C is given the address of a copy. Null where the pointee has no layout; such a parameter keeps the
 * pointer type it had.
 */
internal fun KotlinJ2KEmitter.foreignSharedReferenceAsObject(
    ty: SynType,
    paramName: String,
): Pair<String, ByReferenceMarshalSpec>? {
    val reference = unwrapSynType(ty) as? SynType.Reference ?: return null
    if (reference.mutability != null || headerContext.rawAbiMode) return null
    val pointeeSyn = unwrapSynType(reference.elem)
    if (pointeeSyn is SynType.Slice || (pointeeSyn is SynType.Path && pointeeSyn.qself == null && pointeeSyn.path.isIdent("str"))) return null
    if (pointeeSyn !is SynType.Array && pointeeSyn !is SynType.Path) return null
    val pointee = renderType(reference.elem, null).trim()
    if (pointee.endsWith("?")) return null
    val (element, type) = withoutStructAlias(reference.elem, pointee)
    val simple = type.headKotlinTypePath().substringAfterLast('.')
    if (simple in ADDRESS_CARRYING_RENDERED_TYPES || resolveNumericKind(type) != null || isOpaqueFfiHandleType(type)) return null
    val recipe = objectCopyRecipe(element, type, isMut = false, paramName = paramName) ?: return null
    return pointee to recipe
}

/** [ty] and its Kotlin form [rendered], or what they are another name for: `type PrivateKey = ops::MaskedScalar`. */
private fun KotlinJ2KEmitter.withoutStructAlias(
    ty: SynType,
    rendered: String,
): Pair<SynType, String> {
    if ('<' in rendered) return ty to rendered
    val target = aliasTarget(rendered)?.takeIf { unwrapSynType(it) is SynType.Path } ?: return ty to rendered
    return target to renderType(target, null).trim()
}

/** The layout that the object [ty] is in Kotlin is read through at an address C gives, or null if it has none. */
internal fun KotlinJ2KEmitter.layoutAtAddress(ty: SynType): String? {
    val (pointee, clean) = withoutStructAlias(ty, renderType(ty, null).trim())
    if (primitiveArrayTypeOfRendered(clean) != null) return StructLayoutComputer.layoutExprOfType(pointee, this)
    return objectCopyRecipe(pointee, clean, isMut = false, paramName = "", hasValue = false)?.layoutExpr
}

/**
 * How the object of Kotlin type [clean] is copied to native memory and back, or null if it has no layout.
 * [pointee] is the Rust type the reference points at. Without a value to take an array's length from, the layout is the
 * one the type's own file writes.
 */
private fun KotlinJ2KEmitter.objectCopyRecipe(
    pointee: SynType,
    clean: String,
    isMut: Boolean,
    paramName: String,
    hasValue: Boolean = true,
): ByReferenceMarshalSpec? {
    val simple = clean.headKotlinTypePath().substringAfterLast('.')
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val after = "${paramName}After"
    fun arrayLayout(arrayKt: String, valueLocal: String): String =
        "PrimitiveArrayLayouts.${arrayKt.replaceFirstChar(Char::lowercaseChar)}($valueLocal.size)"

    primitiveArrayTypeOfRendered(clean)?.let { arrayKt ->
        return ByReferenceMarshalSpec(
            valueLocal = paramName,
            valueInit = null,
            layoutExpr = arrayLayout(arrayKt, paramName),
            copyBack = if (isMut) listOf("$after.copyInto($paramName)") else emptyList(),
            imports = listOf("$coreNs.mem.PrimitiveArrayLayouts"),
        )
    }

    val arrayNewtype =
        scopedAbiKeysForRenderedType(clean).firstNotNullOfOrNull { headerContext.crateTransparentArrayNewtypes[it] }
            ?: headerContext.crateTransparentArrayNewtypes[simple]
    if (arrayNewtype != null && hasValue) {
        val field = arrayNewtype.substringBefore(':')
        val arrayKt = arrayNewtype.substringAfter(':')
        val valueLocal = "${paramName}Value"
        if (!headerContext.rawAbiMode) {
            val layoutName =
                if (arrayKt.startsWith("RUST_ARRAY:")) {
                    arrayKt.removePrefix("RUST_ARRAY:")
                } else {
                    val elemKt = PrimitiveArrayTypeCatalog.elemType(arrayKt, "Float") ?: "UByte"
                    PRIMITIVE_LAYOUT_NAME_BY_KT_TYPE[elemKt] ?: "U8"
                }
            return ByReferenceMarshalSpec(
                valueLocal = valueLocal,
                valueInit = "$paramName.$field",
                layoutExpr = "RustArray.typeLayout(PrimitiveLayouts.$layoutName, $valueLocal.len.toInt())",
                copyBack = if (isMut) listOf("$paramName.$field = $after") else emptyList(),
                imports = listOf("$coreNs.array.RustArray", "$coreNs.mem.PrimitiveLayouts"),
            )
        }
        return ByReferenceMarshalSpec(
            valueLocal = valueLocal,
            valueInit = "$paramName.$field",
            layoutExpr = arrayLayout(arrayKt, valueLocal),
            copyBack = if (isMut) listOf("$paramName.$field = $after") else emptyList(),
            imports = listOf("$coreNs.mem.PrimitiveArrayLayouts"),
        )
    }

    unionCopyRecipe(pointee, clean, isMut, paramName)?.let { return it }

    // A struct declared in the function the C function is declared in: its layout is that function's own.
    localReprCStruct(unwrapSynType(pointee))?.let { local ->
        val layout = StructLayoutComputer.computeStructLayout(local, this) ?: return null
        if (layout.requiredTypeLayoutParams.isNotEmpty() || layout.bitfields.isNotEmpty()) return null
        return ByReferenceMarshalSpec(
            valueLocal = paramName,
            valueInit = null,
            layoutExpr = "${local.localTypeLayoutName()}()",
            copyBack = if (isMut) layout.fields.map { "$paramName.${it.kotlinFieldName} = $after.${it.kotlinFieldName}" } else emptyList(),
            imports = emptyList(),
        )
    }

    // The file that declares a struct writes its layout; this file reads the same declaration to learn
    // whether there is one, and names it the way that file does.
    val typeArgs =
        (unwrapSynType(pointee) as? SynType.Path)
            ?.path
            ?.segments
            ?.last()
            ?.arguments
            ?.angleTypeArgs()
            .orEmpty()
    val sameFile = sameFileUniqueStruct(simple)
    if (sameFile != null) {
        if (isOpaqueFfiHandleStruct(sameFile)) return null
        val wrapperField = sourceTransparentField(sameFile, clean)
        if (wrapperField != null) {
            StructLayoutComputer.nativeWrapperStorageLayoutExpr(sameFile, this) ?: return null
            return ByReferenceMarshalSpec(
                valueLocal = paramName,
                valueInit = null,
                layoutExpr = "$simple.typeLayout()",
                copyBack = if (isMut) listOf("$paramName.${wrapperField.first} = $after.${wrapperField.first}") else emptyList(),
                imports = emptyList(),
                ownedCopy = simple to wrapperField.first,
            )
        }
        return structCopyRecipe(sameFile, simple, clean, typeArgs, isMut, paramName, declaredHere = true)
    }
    val (structDecl, declaringScope) =
        CrateFnAstRegistry.lookupStructInDeclaringScope(
            headerContext.crateFnAstRegistryKey,
            scopedAbiKeysForRenderedType(clean) + simple,
        ) ?: return null
    if (isOpaqueFfiHandleStruct(structDecl)) return null
    val previousScope = declaringFileLayoutScope
    declaringFileLayoutScope = declaringScope
    return try {
        structCopyRecipe(structDecl, simple, clean, typeArgs, isMut, paramName, declaredHere = false)
    } finally {
        declaringFileLayoutScope = previousScope
    }
}

/**
 * The recipe for a struct with a layout its own file writes: `TYPE_LAYOUT` or `typeLayout()` for a struct
 * that is not generic, and for a generic one `typeLayout` called with the layout of each type argument it reads.
 */
private fun KotlinJ2KEmitter.structCopyRecipe(
    structDecl: Item.Struct,
    simple: String,
    clean: String,
    typeArgs: List<SynType>,
    isMut: Boolean,
    paramName: String,
    declaredHere: Boolean,
): ByReferenceMarshalSpec? {
    val layout = StructLayoutComputer.computeStructLayout(structDecl, this) ?: return null
    if (layout.bitfields.isNotEmpty()) return null
    val declParams = structDecl.generics.params.toList()
    if (declParams.any { it is GenericParam.ConstParam }) return null
    val typeParams = declParams.filterIsInstance<GenericParam.TypeParam>().map { rustTypeIdentToKotlin(it.ident.toString()) }
    // The type is named as the signature names it: with its package where a bare name would be another type.
    val owner = clean.headKotlinTypePath()
    val layoutExpr =
        if (typeParams.isEmpty()) {
            if (declaredHere) "$owner.TYPE_LAYOUT" else "$owner.typeLayout()"
        } else {
            if (typeArgs.size != typeParams.size) return null
            // The layout of a type argument is worked out in this file, where the argument is written.
            val previousScope = declaringFileLayoutScope
            declaringFileLayoutScope = null
            val argLayouts =
                try {
                    layout.requiredTypeLayoutParams.map { required ->
                        val index = typeParams.indexOfFirst { StructLayoutComputer.typeLayoutParamName(it) == required.paramName }
                        val arg = typeArgs.getOrNull(index) ?: return null
                        StructLayoutComputer.layoutExprOfType(arg, this) ?: return null
                    }
                } finally {
                    declaringFileLayoutScope = previousScope
                }
            "$owner.typeLayout${clean.removePrefix(owner)}(${argLayouts.joinToString(", ")})"
        }
    val after = "${paramName}After"
    // From another file a one-field wrapper is not known to hold its field as a property or in native memory;
    // read through its layout it may be a view, so a value that outlives the memory is built from the field.
    val repr = StructLayoutComputer.parseStructRepr(structDecl.attrs)
    val mayBeView = !declaredHere && typeParams.isEmpty() && layout.fields.size == 1 && (repr.isTransparent || (repr.isReprC && repr.explicitAlign != null))
    return ByReferenceMarshalSpec(
        valueLocal = paramName,
        valueInit = null,
        layoutExpr = layoutExpr,
        copyBack = if (isMut) layout.fields.map { "$paramName.${it.kotlinFieldName} = $after.${it.kotlinFieldName}" } else emptyList(),
        imports = emptyList(),
        ownedCopy = if (mayBeView) owner to layout.fields.single().kotlinFieldName else null,
    )
}

/**
 * A struct or union that C takes by value: the C type it is declared as, and how the Kotlin side hands it over,
 * which is as the address of a copy written through its layout. Null where either is not known.
 */
internal fun KotlinJ2KEmitter.foreignByValueParam(
    type: SynType,
    renderedType: String,
    paramName: String,
): Pair<String, ByReferenceMarshalSpec>? {
    val unwrapped = unwrapSynType(type)
    if (unwrapped is SynType.Reference || unwrapped is SynType.Ptr || headerContext.rawAbiMode) return null
    val clean = renderedType.trim()
    if (clean.endsWith("?")) return null
    val recipe = objectCopyRecipe(unwrapped, clean, isMut = false, paramName = paramName) ?: return null
    val cType = cValueTypeOf(unwrapped) ?: return null
    return cType to recipe
}

/** A struct or union that C returns by value, or null where its C type or its layout is not known. */
internal fun KotlinJ2KEmitter.foreignByValueResult(
    type: SynType,
    renderedType: String,
): ByValueResultSpec? {
    val unwrapped = unwrapSynType(type)
    if (unwrapped is SynType.Reference || unwrapped is SynType.Ptr || headerContext.rawAbiMode) return null
    val clean = renderedType.trim()
    if (clean.endsWith("?")) return null
    val recipe = objectCopyRecipe(unwrapped, clean, isMut = false, paramName = "kmRet") ?: return null
    // An array has no size until there is a value of it, and C returns no array by value.
    if (recipe.valueInit != null || "kmRet." in recipe.layoutExpr || "kmRetValue" in recipe.layoutExpr) return null
    val cType = cValueTypeOf(unwrapped) ?: return null
    val read = "kmRetLayout.readNative($RESULT_SLOT_ADDRESS_LOCAL)"
    return ByValueResultSpec(
        kotlinType = clean,
        layoutExpr = recipe.layoutExpr,
        ownedReadExpr = recipe.ownedCopy?.let { (constructor, field) -> "$constructor($read.$field)" } ?: read,
        cType = cType,
        imports = recipe.imports,
    )
}

/** The layout a static of [type] is read and written through at the address of the C symbol, with what it imports. */
internal fun KotlinJ2KEmitter.foreignStaticValueLayout(
    type: SynType,
    renderedType: String,
): Pair<String, List<String>>? {
    val unwrapped = unwrapSynType(type)
    if (unwrapped is SynType.Reference || unwrapped is SynType.Ptr || headerContext.rawAbiMode) return null
    val clean = renderedType.trim()
    if (clean.endsWith("?")) return null
    val recipe = objectCopyRecipe(unwrapped, clean, isMut = false, paramName = "kmStatic") ?: return null
    if (recipe.valueInit != null || "kmStatic" in recipe.layoutExpr) return null
    return recipe.layoutExpr to recipe.imports
}

/** The union of this file that [ktName] names, where one declaration does. */
internal fun KotlinJ2KEmitter.sameFileUnion(ktName: String): Item.Union? =
    sameFileNestedItems(TranslationSession.sharedModuleFile?.items.orEmpty() + file.items)
        .filterIsInstance<Item.Union>()
        .singleOrNull { rustTypeIdentToKotlin(it.ident.toString()) == ktName }

/**
 * The recipe for a union of this file: its companion's `typeLayout`, called with the layout of each type
 * argument a member is. What C wrote is read back as every member, since each is a view of the same bytes.
 */
private fun KotlinJ2KEmitter.unionCopyRecipe(
    pointee: SynType,
    clean: String,
    isMut: Boolean,
    paramName: String,
): ByReferenceMarshalSpec? {
    val head = clean.headKotlinTypePath()
    val simple = head.substringAfterLast('.')
    val unionDecl = sameFileUnion(simple) ?: return null
    val layout = StructLayoutComputer.computeUnionLayout(unionDecl, this) ?: return null
    val typeParams =
        unionDecl.generics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
            .map { rustTypeIdentToKotlin(it.ident.toString()) }
    val typeArgs =
        (unwrapSynType(pointee) as? SynType.Path)
            ?.path
            ?.segments
            ?.last()
            ?.arguments
            ?.angleTypeArgs()
            .orEmpty()
    if (typeArgs.size != typeParams.size) return null
    val argLayouts =
        layout.requiredTypeLayoutParams.map { required ->
            val index = typeParams.indexOfFirst { StructLayoutComputer.typeLayoutParamName(it) == required.paramName }
            val arg = typeArgs.getOrNull(index) ?: return null
            StructLayoutComputer.layoutExprOfType(arg, this) ?: return null
        }
    val after = "${paramName}After"
    return ByReferenceMarshalSpec(
        valueLocal = paramName,
        valueInit = null,
        layoutExpr = "$simple.typeLayout${clean.removePrefix(head)}(${argLayouts.joinToString(", ")})",
        copyBack = if (isMut) layout.members.map { "$paramName.${it.kotlinFieldName} = $after.${it.kotlinFieldName}" } else emptyList(),
        imports = emptyList(),
    )
}

/** The Kotlin primitive array [rendered] is: one named directly, or through a type alias of the file or the crate. */
private fun KotlinJ2KEmitter.primitiveArrayTypeOfRendered(rendered: String): String? {
    val simple = rendered.headKotlinTypePath().substringAfterLast('.')
    if (simple in PRIMITIVE_ARRAY_TYPES && simple !in inspector.declaredTypeNames) return simple
    val aliased = inspector.typeAliasTargets[simple] ?: inspector.typeAliasTargets[rustTypeIdentToKotlin(simple)]
    if (aliased != null && unwrapSynType(aliased) is SynType.Array) {
        renderType(aliased, null).takeIf { it in PRIMITIVE_ARRAY_TYPES }?.let { return it }
    }
    val aliasDefault =
        scopedAbiKeysForRenderedType(rendered).firstNotNullOfOrNull { headerContext.crateTypeAliasDefaults[it] }
            ?: headerContext.crateTypeAliasDefaults[simple]
    return aliasDefault?.substringBefore('(')?.takeIf { it in PRIMITIVE_ARRAY_TYPES }
}
