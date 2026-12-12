package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Field
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.SynType

/**
 * A struct or union that C takes or returns by value has to be declared in C with the fields Rust gives it: the
 * calling convention places a value by the types of its fields. This file writes that declaration from the Rust
 * one, and says how the Kotlin side hands such a value over: as the address of a copy written through its layout.
 */

/** A value C returns by value: C stores it at an address the Kotlin side gives, and the Kotlin side reads it there. */
internal data class ByValueResultSpec(
    val kotlinType: String,
    /** The layout of the value: an expression of type `TypeLayout`. */
    val layoutExpr: String,
    /** How a value the caller owns is read through the local `kmRetLayout` at the address in `kmRetAddr`. */
    val ownedReadExpr: String,
    /** The C type the function returns. */
    val cType: String,
    val imports: List<String>,
)

/** The local that holds the address C stores a by-value result at. It is the last argument of the C wrapper. */
internal const val RESULT_SLOT_ADDRESS_LOCAL = "kmRetAddr"

/** The name of the wrapper parameter that address arrives in. */
internal const val RESULT_SLOT_C_PARAM = "km_ret"

private val C_TYPE_OF_NUMERIC_KIND: Map<NumericKind, String> =
    mapOf(
        NumericKind.I8 to "int8_t",
        NumericKind.U8 to "uint8_t",
        NumericKind.I16 to "int16_t",
        NumericKind.U16 to "uint16_t",
        NumericKind.U32 to "uint32_t",
        NumericKind.I64 to "int64_t",
        NumericKind.U64 to "uint64_t",
        NumericKind.F32 to "float",
        NumericKind.F64 to "double",
    )

/** Rust names whose Kotlin form is `Int` and whose C width is known. */
private val C_TYPE_OF_INT_RENDERED_LEAF: Map<String, String> =
    mapOf(
        "i32" to "int32_t",
        "c_int" to "int",
        "usize" to "size_t",
        "size_t" to "size_t",
        "isize" to "ptrdiff_t",
        "ssize_t" to "ptrdiff_t",
        "ptrdiff_t" to "ptrdiff_t",
    )

/**
 * The value of a constant integer expression, where it is built of literals, the constants this file declares
 * and arithmetic on them. An array's length has to be a number in C.
 */
internal fun KotlinJ2KEmitter.staticIntegerValueOf(
    expr: Expr,
    depth: Int = 0,
): Long? {
    if (depth > 16) return null
    return when (val e = unwrapExprParens(expr)) {
        is Expr.Lit -> (e.lit as? Lit.Int)?.value?.base10Digits()?.toLongOrNull()
        is Expr.Cast -> staticIntegerValueOf(e.expr, depth + 1)
        is Expr.Path -> {
            if (e.qself != null || e.path.segments.size != 1) return null
            val name = e.path.lastCleanIdent() ?: return null
            val const =
                sameFileNestedItems(TranslationSession.sharedModuleFile?.items.orEmpty() + file.items)
                    .filterIsInstance<Item.Const>()
                    .singleOrNull { it.ident.cleanIdent() == name && !itemHasDocOnlyCfg(it) }
                    ?: return null
            staticIntegerValueOf(const.expr, depth + 1)
        }
        is Expr.Binary -> {
            val left = staticIntegerValueOf(e.left, depth + 1) ?: return null
            val right = staticIntegerValueOf(e.right, depth + 1) ?: return null
            when (e.op) {
                is BinOp.Add -> left + right
                is BinOp.Sub -> left - right
                is BinOp.Mul -> left * right
                is BinOp.Div -> if (right == 0L) null else left / right
                is BinOp.Rem -> if (right == 0L) null else left % right
                is BinOp.Shl -> if (right in 0L..62L) left shl right.toInt() else null
                is BinOp.Shr -> if (right in 0L..62L) left shr right.toInt() else null
                else -> null
            }
        }
        else -> null
    }
}

private fun liveFieldsOf(fields: Fields): List<Field> =
    when (fields) {
        is Fields.Named ->
            fields.fields.named
                .toList()
                .filterNot { isDocOnlyCfgAttribute(it.attrs) }
                .distinctBy { it.ident?.cleanIdent() }
        is Fields.Unnamed ->
            fields.fields.unnamed
                .toList()
                .filterNot { isDocOnlyCfgAttribute(it.attrs) }
        is Fields.Unit -> emptyList()
    }

private fun isZeroSizedMarker(type: SynType): Boolean {
    val unwrapped = unwrapSynType(type)
    if (unwrapped is SynType.Tuple && unwrapped.elems.isEmpty()) return true
    return unwrapped.unqualifiedPath()?.lastCleanIdent() in setOf("PhantomData", "PhantomPinned")
}

private fun sanitizeCTypeSuffix(cType: String): String =
    buildString {
        for (ch in cType) append(if (ch.isLetterOrDigit()) ch else '_')
    }.trim('_')

/** The struct [ktName] names where the value's type is written: one of the enclosing function, of this file, or of the crate. */
private fun KotlinJ2KEmitter.structForValueType(
    type: SynType,
    ktName: String,
    rendered: String,
): Pair<Item.Struct, DeclaringFileLayoutScope?>? {
    declaringFileLayoutScope?.let { scope -> scope.structNamed(ktName)?.let { return it to scope } }
    val rawName = type.unqualifiedPath()?.lastCleanIdent()
    activeLocalBlockItems
        .filterIsInstance<Item.Struct>()
        .firstOrNull { it.ident.cleanIdent() == rawName && !itemHasDocOnlyCfg(it) }
        ?.let { return it to null }
    sameFileUniqueStruct(ktName)?.let { return it to null }
    return CrateFnAstRegistry.lookupStructInDeclaringScope(
        headerContext.crateFnAstRegistryKey,
        scopedAbiKeysForRenderedType(rendered) + ktName,
    )
}

/**
 * The C type of a value of [type] where C takes it, returns it or holds it as a field, by value. A struct or union
 * is declared on the way and its declaration recorded for every C file of this module. Null where C cannot be
 * told what the value is: then nothing that takes it by value can be bound.
 */
internal fun KotlinJ2KEmitter.cValueTypeOf(
    type: SynType,
    substitutions: Map<String, SynType> = emptyMap(),
    visiting: Set<String> = emptySet(),
): String? {
    val unwrapped = unwrapSynType(unwrapPaddingSynType(type))
    if (unwrapped is SynType.Ptr || unwrapped is SynType.Reference || unwrapped is SynType.FnPtr) return "void*"
    if (unwrapped is SynType.Array || unwrapped is SynType.Slice || unwrapped is SynType.Tuple) return null
    val path = unwrapped.unqualifiedPath() ?: return null
    val lastSeg = path.segments.last() ?: return null
    val rawLeaf = lastSeg.cleanIdent()
    if (path.segments.size == 1) substitutions[rawLeaf]?.let { return cValueTypeOf(it, emptyMap(), visiting) }

    val resolved = resolveLayoutType(unwrapped, emptyMap())
    val resolvedLeaf = resolved.unqualifiedPath()?.lastCleanIdent() ?: rawLeaf
    val rendered = renderType(unwrapped, null).trim()
    if (rendered.endsWith("?")) {
        // `Option<&T>`, `Option<NonNull<T>>` and `Option<fn>` are a pointer that may be null.
        return if (rawLeaf == "Option") "void*" else null
    }
    val head = rendered.headKotlinTypePath()
    val simple = head.substringAfterLast('.')
    if (simple in setOf("ConstPtr", "MutPtr", "NonNull", "MutRef", "Ref")) return "void*"
    val typeArgs = lastSeg.arguments.angleTypeArgs()
    val declaredHere = simple in inspector.declaredTypeNames && simple !in inspector.typeAliasTargets
    if (!declaredHere) {
        when (resolvedLeaf) {
            "bool" -> return "bool"
            "char" -> return "uint32_t"
        }
        if (rendered == "Boolean") return "bool"
        val kind = resolveNumericKind(rendered)
        if (kind == NumericKind.I32) {
            C_TYPE_OF_INT_RENDERED_LEAF[resolvedLeaf]?.let { return it }
            val isKnownFixed32Alias =
                resolvedLeaf !in setOf("usize", "isize", "size_t", "ssize_t", "ptrdiff_t") &&
                    scopedAbiKeysForRenderedType(rendered).any { headerContext.crateNumericTypeKinds[it] == "I32" }
            if (isKnownFixed32Alias || resolvedLeaf in setOf("pid_t", "suseconds_t", "clockid_t", "key_t", "id_t", "wchar_t")) {
                return "int32_t"
            }
            return null
        }
        C_TYPE_OF_NUMERIC_KIND[kind]?.let { return it }
        ffiCollector.lookupTransparentNewtypeSpec(rendered)?.let { spec ->
            return cHeaderTypeForBridge(spec.bridgeKind).takeIf { spec.bridgeKind != CAbiBridgeKind.BY_VALUE_OBJECT }
        }
        // A type alias of another file that names a raw pointer, such as `PCSTR`.
        if (ffiCollector.lookupCrossFilePointerAlias(rendered) != null) return "void*"
    }

    if (declaringFileLayoutScope == null) {
        sameFileUnion(simple)?.let { return cUnionTypeOf(it, typeArgs, visiting) }
    }
    val (structDecl, scope) = structForValueType(unwrapped, simple, rendered) ?: return null
    if (isOpaqueFfiHandleStruct(structDecl)) return null
    val previousScope = declaringFileLayoutScope
    declaringFileLayoutScope = scope ?: previousScope
    return try {
        cStructTypeOf(structDecl, typeArgs, visiting)
    } finally {
        declaringFileLayoutScope = previousScope
    }
}

/** One member of a C struct or union: `uint8_t m0[16]`. Null where the member's type cannot be written in C. */
private fun KotlinJ2KEmitter.cMemberDeclOf(
    type: SynType,
    memberName: String,
    substitutions: Map<String, SynType>,
    visiting: Set<String>,
): String? {
    val unwrapped = unwrapSynType(unwrapPaddingSynType(type))
    if (unwrapped is SynType.Array) {
        val length = staticIntegerValueOf(unwrapped.len) ?: return null
        if (length <= 0L) return null
        val inner = cMemberDeclOf(unwrapped.elem, memberName, substitutions, visiting) ?: return null
        // `[[T; N]; M]` is `T m[M][N]` in C: the outer length comes first.
        val bracket = inner.indexOf('[')
        return if (bracket < 0) "$inner[$length]" else inner.substring(0, bracket) + "[$length]" + inner.substring(bracket)
    }
    val cType = cValueTypeOf(unwrapped, substitutions, visiting) ?: return null
    return "$cType $memberName"
}

/** What each type parameter of a declaration stands for where the type is written with arguments. */
private fun substitutionsFor(
    generics: io.github.kotlinmania.syn.Generics,
    typeArgs: List<SynType>,
): Map<String, SynType>? {
    val params = generics.params.toList()
    if (params.any { it is GenericParam.ConstParam }) return null
    val typeParams = params.filterIsInstance<GenericParam.TypeParam>().map { it.ident.cleanIdent() }
    if (typeParams.isEmpty()) return emptyMap()
    if (typeArgs.size != typeParams.size) return null
    return typeParams.zip(typeArgs).toMap()
}

private fun KotlinJ2KEmitter.cStructTypeOf(
    decl: Item.Struct,
    typeArgs: List<SynType>,
    visiting: Set<String>,
): String? {
    val ktName = effectiveStructKotlinName(rustTypeIdentToKotlin(decl.ident.toString()))
    if (ktName in visiting) return null
    val substitutions = substitutionsFor(decl.generics, typeArgs) ?: return null
    val repr = StructLayoutComputer.parseStructRepr(decl.attrs)
    val members = liveFieldsOf(decl.fields).filterNot { isZeroSizedMarker(it.ty) }
    if (members.isEmpty()) return null
    // A transparent struct is, to C, the one field it holds.
    if (repr.isTransparent) {
        val only = members.singleOrNull() ?: return null
        return cValueTypeOf(only.ty, substitutions, visiting + ktName)
    }
    val memberDecls = members.mapIndexed { idx, field -> cMemberDeclOf(field.ty, "m$idx", substitutions, visiting + ktName) ?: return null }
    val suffix = substitutedSuffix(decl.generics, substitutions, visiting + ktName) ?: return null
    val cTypeName = "km_v_$ktName${suffix}_t"
    if (hasReprSimdAttr(decl.attrs)) {
        // A SIMD vector travels in a vector register; C says so with a vector type, not a struct of lanes.
        val lane = memberDecls.first()
        val laneType = lane.substringBeforeLast(' ')
        val lanes =
            if ('[' in lane) {
                lane.substringAfter('[').substringBefore(']').toLongOrNull() ?: return null
            } else {
                if (memberDecls.any { it.substringBeforeLast(' ') != laneType }) return null
                memberDecls.size.toLong()
            }
        ffiCollector.recordCAggregateTypedef(
            cTypeName,
            "typedef ${laneType.substringBefore('[').trim()} $cTypeName __attribute__((vector_size($lanes * sizeof(${laneType.substringBefore('[').trim()}))));\n",
        )
        return cTypeName
    }
    ffiCollector.recordCAggregateTypedef(cTypeName, renderCAggregateTypedef("struct", cTypeName, memberDecls, repr))
    return cTypeName
}

private fun KotlinJ2KEmitter.cUnionTypeOf(
    decl: Item.Union,
    typeArgs: List<SynType>,
    visiting: Set<String>,
): String? {
    val ktName = rustTypeIdentToKotlin(decl.ident.toString())
    if (ktName in visiting) return null
    val substitutions = substitutionsFor(decl.generics, typeArgs) ?: return null
    val repr = StructLayoutComputer.parseStructRepr(decl.attrs)
    val members =
        decl.fields.named
            .toList()
            .filterNot { isDocOnlyCfgAttribute(it.attrs) || isZeroSizedMarker(it.ty) }
    if (members.isEmpty()) return null
    val memberDecls = members.mapIndexed { idx, field -> cMemberDeclOf(field.ty, "m$idx", substitutions, visiting + ktName) ?: return null }
    val suffix = substitutedSuffix(decl.generics, substitutions, visiting + ktName) ?: return null
    val cTypeName = "km_v_$ktName${suffix}_t"
    ffiCollector.recordCAggregateTypedef(cTypeName, renderCAggregateTypedef("union", cTypeName, memberDecls, repr))
    return cTypeName
}

/** The part of a C type name that tells one instance of a generic declaration from another. */
private fun KotlinJ2KEmitter.substitutedSuffix(
    generics: io.github.kotlinmania.syn.Generics,
    substitutions: Map<String, SynType>,
    visiting: Set<String>,
): String? {
    if (substitutions.isEmpty()) return ""
    val parts =
        generics.params
            .toList()
            .filterIsInstance<GenericParam.TypeParam>()
            .map { param ->
                val arg = substitutions.getValue(param.ident.cleanIdent())
                // A marker argument, such as the `T` of `Elem<T>`, changes no field; it is named as written.
                cValueTypeOf(arg, emptyMap(), visiting)?.let(::sanitizeCTypeSuffix)
                    ?: arg.unqualifiedPath()?.lastCleanIdent()?.let(::sanitizeCTypeSuffix)
                    ?: return null
            }
    return parts.joinToString("") { "__$it" }
}

private fun renderCAggregateTypedef(
    keyword: String,
    cTypeName: String,
    memberDecls: List<String>,
    repr: StructReprSpec,
): String =
    buildString {
        val usePragmaPack = repr.packedAlign != null && repr.packedAlign > 1L
        if (usePragmaPack) append("#pragma pack(push, ${repr.packedAlign})\n")
        val attrs =
            buildString {
                if (repr.packedAlign == 1L) append("__attribute__((packed)) ")
                if (repr.explicitAlign != null) append("__attribute__((aligned(${repr.explicitAlign}))) ")
            }
        append("typedef $keyword $attrs${cTypeName.removeSuffix("_t")} {\n")
        for (member in memberDecls) append("    $member;\n")
        append("} $cTypeName;\n")
        if (usePragmaPack) append("#pragma pack(pop)\n")
    }
