package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.SynType

/**
 * Kotlin forms of a Rust reference that already carry an address, or that are not one value in memory. A parameter
 * of one of these keeps the conversion it had.
 */
private val ADDRESS_CARRYING_RENDERED_TYPES =
    setOf("ConstPtr", "MutPtr", "MutRef", "Ref", "SliceRef", "SliceMut", "RustMutableReference", "NonNull", "String", "Long", "List", "MutableList")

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
    val clean = renderedType.trim()
    if (clean.endsWith("?")) return null
    val simple = clean.headKotlinTypePath().substringAfterLast('.')
    if (simple in ADDRESS_CARRYING_RENDERED_TYPES || resolveNumericKind(clean) != null || isOpaqueFfiHandleType(clean)) return null
    return ForeignObjectReference(objectCopyRecipe(clean, isMut = reference.mutability != null, paramName = paramName))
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
    val simple = pointee.headKotlinTypePath().substringAfterLast('.')
    if (simple in ADDRESS_CARRYING_RENDERED_TYPES || resolveNumericKind(pointee) != null || isOpaqueFfiHandleType(pointee)) return null
    val recipe = objectCopyRecipe(pointee, isMut = false, paramName = paramName) ?: return null
    return pointee to recipe
}

/** How the object of Kotlin type [clean] is copied to native memory and back, or null if it has no layout. */
private fun KotlinJ2KEmitter.objectCopyRecipe(
    clean: String,
    isMut: Boolean,
    paramName: String,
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
    if (arrayNewtype != null) {
        val field = arrayNewtype.substringBefore(':')
        val arrayKt = arrayNewtype.substringAfter(':')
        val valueLocal = "${paramName}Value"
        return ByReferenceMarshalSpec(
            valueLocal = valueLocal,
            valueInit = "$paramName.$field",
            layoutExpr = arrayLayout(arrayKt, valueLocal),
            copyBack = if (isMut) listOf("$paramName.$field = $after") else emptyList(),
            imports = listOf("$coreNs.mem.PrimitiveArrayLayouts"),
        )
    }

    // The file that declares a struct writes its layout; this file reads the same declaration to learn
    // whether there is one, and names it the way that file does.
    val sameFile = sameFileUniqueSimpleStruct(simple)
    val structDecl =
        sameFile
            ?: scopedAbiKeysForRenderedType(clean).firstNotNullOfOrNull { CrateFnAstRegistry.lookupStruct(headerContext.crateFnAstRegistryKey, it) }
            ?: CrateFnAstRegistry.lookupStruct(headerContext.crateFnAstRegistryKey, simple)
            ?: return null
    if (!structDecl.generics.params.isEmpty() || isOpaqueFfiHandleStruct(structDecl)) return null
    val layout = StructLayoutComputer.computeStructLayout(structDecl, this) ?: return null
    if (layout.requiredTypeLayoutParams.isNotEmpty() || layout.bitfields.isNotEmpty()) return null
    return ByReferenceMarshalSpec(
        valueLocal = paramName,
        valueInit = null,
        layoutExpr = if (sameFile != null) "$simple.TYPE_LAYOUT" else "$simple.typeLayout()",
        copyBack = if (isMut) layout.fields.map { "$paramName.${it.kotlinFieldName} = $after.${it.kotlinFieldName}" } else emptyList(),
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
