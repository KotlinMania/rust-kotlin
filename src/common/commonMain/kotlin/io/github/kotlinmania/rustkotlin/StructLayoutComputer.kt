package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.ReceiverKind
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.gen.Visit

/**
 * Parsed `#[repr(...)]` layout directives on a Rust `struct`.
 *
 * When neither `isReprC` nor `isTransparent` is specified, `rust-kotlin.kexe` acts as the
 * Rust compiler for `repr(Rust)` and picks deterministic declaration-order natural alignment.
 */
public data class StructReprSpec(
    public val isReprC: Boolean = false,
    public val isTransparent: Boolean = false,
    public val packedAlign: Long? = null,
    public val explicitAlign: Long? = null,
)

public data class ComputedBitfieldLayout(
    public val name: String,
    public val byteOffset: Long,
    public val storageSizeBytes: Long,
    public val bitOffset: Int,
    public val bitWidth: Int,
    public val signed: Boolean,
)

/**
 * Static and symbolic field layout metadata computed by [StructLayoutComputer].
 */
public data class ComputedStructFieldLayout(
    public val kotlinFieldName: String,
    public val kotlinFieldType: String,
    public val staticOffsetBytes: Long?,
    public val staticSizeBytes: Long?,
    public val staticAlignBytes: Long?,
    public val offsetExpr: String,
    public val sizeExpr: String,
    public val alignExpr: String,
    public val layoutExpr: String,
)

/**
 * Required runtime `TypeLayout<T>` dictionary parameter specification.
 */
public data class TypeLayoutParamSpec(
    public val paramName: String,
    public val paramType: String,
)

/**
 * Flat sequential helper offset property emitted inside a generated `TypeLayout<T>`.
 */
public data class HelperOffsetDecl(
    public val helperName: String,
    public val helperInitExpr: String,
)

/**
 * Deterministic struct layout computed at translation time.
 */
public data class ComputedStructLayout(
    public val structKotlinName: String,
    public val repr: StructReprSpec,
    public val staticSizeBytes: Long?,
    public val staticAlignBytes: Long?,
    public val sizeExpr: String,
    public val alignExpr: String,
    public val fields: List<ComputedStructFieldLayout>,
    public val requiredTypeLayoutParams: List<TypeLayoutParamSpec>,
    public val helperOffsetDecls: List<HelperOffsetDecl> = emptyList(),
    public val useBodyPropertiesCtor: Boolean = false,
    public val bitfields: List<ComputedBitfieldLayout> = emptyList(),
)

/** One member of a union: its property, its layout, and how a copy the union owns is read at `addr`. */
internal data class UnionMemberLayout(
    val kotlinFieldName: String,
    val layoutExpr: String,
    val ownedReadExpr: String,
)

internal data class ComputedUnionLayout(
    val unionKotlinName: String,
    val explicitAlign: Long?,
    val members: List<UnionMemberLayout>,
    val requiredTypeLayoutParams: List<TypeLayoutParamSpec>,
)

/** The module of another file of the crate, and how a struct that file declares is found by its Kotlin name. */
internal class DeclaringFileLayoutScope(
    val scopeKey: String,
    val structNamed: (String) -> Item.Struct?,
)

public object StructLayoutComputer {
    public fun alignUp(offset: Long, align: Long): Long {
        if (align <= 1L) return offset
        val rem = offset % align
        return if (rem == 0L) offset else offset + (align - rem)
    }

    private fun parsePowerOfTwoGroupArg(cursor: RustTokenCursor, nextIndex: Int): Long? {
        val nextGroup = cursor.groupAt(nextIndex, Delimiter.Parenthesis) ?: return null
        val inner = RustTokenCursor(nextGroup.stream().toList())
        if (inner.size != 1) return null
        val parsed = inner.longLiteralAt(0) ?: return null
        return parsed.takeIf { it > 0L && (it and (it - 1L)) == 0L }
    }

    public fun parseStructRepr(attrs: List<Attribute>): StructReprSpec {
        var isReprC = false
        var isTransparent = false
        var packedAlign: Long? = null
        var explicitAlign: Long? = null

        for (attr in attrs) {
            val repr = attr.meta as? Meta.List ?: continue
            if (!repr.path.isIdent("repr")) continue
            val cursor = RustTokenCursor(repr.tokens.clone().toList())
            var index = 0
            while (index < cursor.size) {
                when (cursor.identAt(index)) {
                    "C" -> isReprC = true
                    "transparent" -> isTransparent = true
                    "packed" -> {
                        val parsedN = parsePowerOfTwoGroupArg(cursor, index + 1)
                        val packVal =
                            if (parsedN != null) {
                                index++
                                parsedN
                            } else {
                                1L
                            }
                        packedAlign = packedAlign?.let { minOf(it, packVal) } ?: packVal
                    }
                    "align" -> {
                        parsePowerOfTwoGroupArg(cursor, index + 1)?.let { parsedN ->
                            explicitAlign = explicitAlign?.let { maxOf(it, parsedN) } ?: parsedN
                            index++
                        }
                    }
                }
                index++
            }
        }
        return StructReprSpec(
            isReprC = isReprC,
            isTransparent = isTransparent,
            packedAlign = packedAlign,
            explicitAlign = explicitAlign,
        )
    }

    public fun typeLayoutParamName(typeParamKotlinName: String): String =
        "typeLayout$typeParamKotlinName"

    private fun qualOrImportMemSymbol(
        symbol: String,
        memPkg: String,
        emitter: KotlinJ2KEmitter,
    ): String {
        val shadowed =
            emitter.headerContext.packageName != memPkg &&
                (symbol in emitter.inspector.declaredTypeNames || symbol in emitter.headerContext.moduleDeclaredTypeNames)
        if (shadowed) return "$memPkg.$symbol"
        CoreIntrinsicLowering.registerCoreImport(emitter, "$memPkg.$symbol")
        return symbol
    }

    internal fun computeStructLayout(
        item: Item.Struct,
        emitter: KotlinJ2KEmitter,
        visiting: Set<String> = emptySet(),
    ): ComputedStructLayout? {
        val structKtName = emitter.effectiveStructKotlinName(rustTypeIdentToKotlin(item.ident.toString()))
        if (structKtName in visiting) return null
        val declaringScope = emitter.declaringFileLayoutScope
        val cacheKey =
            when {
                declaringScope != null -> "${declaringScope.scopeKey}::$structKtName"
                emitter.activeLocalBlockItems.any { it === item } -> item.localTypeLayoutName()
                else -> structKtName
            }
        if (emitter.computedStructLayoutCache.containsKey(cacheKey)) {
            return emitter.computedStructLayoutCache[cacheKey]
        }
        val computed = computeStructLayoutUncached(item, structKtName, emitter, visiting)
        if (computed != null || visiting.isEmpty()) {
            emitter.computedStructLayoutCache[cacheKey] = computed
        }
        return computed
    }

    private fun parseFieldBitWidth(attrs: List<Attribute>): Int? {
        for (attr in attrs) {
            val metaList = attr.meta as? Meta.List ?: continue
            val leaf = metaList.path.lastCleanIdent() ?: continue
            val cursor = RustTokenCursor(metaList.tokens.clone().toList())
            if (leaf == "bits" && cursor.size == 1) {
                val width = cursor.longLiteralAt(0)?.toInt()
                if (width != null && width in 1..64) return width
            } else if (leaf == "bitfield") {
                for (idx in 0 until cursor.size - 2) {
                    if (cursor.identAt(idx) == "bits" && cursor.punctCharAt(idx + 1) == '=') {
                        val width = cursor.longLiteralAt(idx + 2)?.toInt()
                        if (width != null && width in 1..64) return width
                    }
                }
            }
        }
        return null
    }

    private fun hasBitfieldAttrs(item: Item.Struct): Boolean =
        when (val f = item.fields) {
            is Fields.Named ->
                f.fields.named
                    .toList()
                    .any { parseFieldBitWidth(it.attrs) != null }
            is Fields.Unnamed ->
                f.fields.unnamed
                    .toList()
                    .any { parseFieldBitWidth(it.attrs) != null }
            is Fields.Unit -> false
        }

    internal fun shouldEmitStructTypeLayout(
        item: Item.Struct,
        emitter: KotlinJ2KEmitter,
    ): Boolean {
        val repr = parseStructRepr(item.attrs)
        return repr.isReprC ||
            repr.isTransparent ||
            repr.packedAlign != null ||
            repr.explicitAlign != null ||
            hasBitfieldAttrs(item) ||
            (emitter.headerContext.isBatchCrateOutput && hasConcreteScalarTransparentLayout(item)) ||
            emitter.hasReprSimdAttr(item.attrs) ||
            emitter.headerContext.finalClasses ||
            emitter.usesRawMemoryOrFfi() ||
            item.generics.params.isEmpty()
    }

    private fun computeStructLayoutUncached(
        item: Item.Struct,
        structKtName: String,
        emitter: KotlinJ2KEmitter,
        visiting: Set<String>,
    ): ComputedStructLayout? {
        if (!shouldEmitStructTypeLayout(item, emitter)) return null
        val repr = parseStructRepr(item.attrs)
        // Whether a generic struct with no layout attribute gets a layout depends on what else its file
        // does; from another file that is not known, so such a struct is taken to have none.
        if (emitter.declaringFileLayoutScope != null &&
            !item.generics.params.isEmpty() &&
            !(repr.isReprC || repr.isTransparent || repr.packedAlign != null || repr.explicitAlign != null)
        ) {
            return null
        }
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        val memPkg = "$coreNs.mem"
        val ptrBytes = (emitter.activeCfgProfile.pointerWidth / 8).toLong()
        val useFinalAbiLayout = emitter.headerContext.rawAbiMode || emitter.headerContext.finalClasses

        val genericParams =
            item.generics.params
                .toList()
                .filterIsInstance<GenericParam.TypeParam>()
                .map { rustTypeIdentToKotlin(it.ident.toString()) }
        val genericParamLayouts =
            genericParams.associateWith { paramKt ->
                typeLayoutParamName(paramKt)
            }
        val selfWithGenerics =
            if (genericParams.isEmpty()) {
                structKtName
            } else {
                "$structKtName<${genericParams.joinToString(", ")}>"
            }

        val prevStructTypeParams = emitter.activeTypeParamNames
        val prevStructConstParams = emitter.activeConstParamNames
        emitter.activeTypeParamNames = prevStructTypeParams + emitter.collectGenericTypeParamNames(item.generics)
        emitter.activeConstParamNames = prevStructConstParams + emitter.collectGenericConstParamNames(item.generics)
        return try {
            // A one-field wrapper keeps its field in native memory or as a property, as its own file decides;
            // from another file the two are not told apart, and either has a layout where the field has one.
            if (emitter.declaringFileLayoutScope == null && emitter.sourceTransparentField(item, selfWithGenerics) != null) {
                return null
            }

            val rawFields: List<Triple<String, SynType, Int?>> =
                when (val f = item.fields) {
                    is Fields.Unit -> emptyList()
                    is Fields.Named -> {
                        val seenFieldNames = hashSetOf<String>()
                        buildList {
                            for ((idx, field) in f.fields.named
                                .toList()
                                .withIndex()) {
                                if (isDocOnlyCfgAttribute(field.attrs)) continue
                                val fName = rustFieldIdentToKotlin(field.ident?.toString() ?: "field$idx")
                                if (!seenFieldNames.add(fName)) continue
                                val bitWidth = parseFieldBitWidth(field.attrs)
                                val unwrappedFieldTy = emitter.unwrapPaddingSynType(field.ty)
                                if (useFinalAbiLayout && unwrappedFieldTy is SynType.Tuple && unwrappedFieldTy.elems.len() >= 2) {
                                    for ((tIdx, elemTy) in unwrappedFieldTy.elems.toList().withIndex()) {
                                        val subName = "$fName$tIdx"
                                        if (!seenFieldNames.add(subName)) continue
                                        add(Triple(subName, elemTy, null))
                                    }
                                } else {
                                    add(Triple(fName, field.ty, bitWidth))
                                }
                            }
                        }
                    }
                    is Fields.Unnamed -> {
                        val activeUnnamed =
                            f.fields.unnamed
                                .toList()
                                .filterNot { isDocOnlyCfgAttribute(it.attrs) }
                        val arity = activeUnnamed.size
                        activeUnnamed.mapIndexed { idx, field ->
                            Triple(tupleFieldPropertyName(idx, arity), field.ty, parseFieldBitWidth(field.attrs))
                        }
                    }
                }

            if (rawFields.isEmpty()) {
                val align = repr.explicitAlign ?: 1L
                return ComputedStructLayout(
                    structKotlinName = structKtName,
                    repr = repr,
                    staticSizeBytes = 0L,
                    staticAlignBytes = align,
                    sizeExpr = "0L",
                    alignExpr = "${align}L",
                    fields = emptyList(),
                    requiredTypeLayoutParams = emptyList(),
                )
            }

            val usedTypeParams = linkedSetOf<String>()
            val computedFields = mutableListOf<ComputedStructFieldLayout>()
            val computedBitfields = mutableListOf<ComputedBitfieldLayout>()
            val helperOffsetDecls = mutableListOf<HelperOffsetDecl>()
            var allStatic = true
            var allAlignsStatic = true
            var runningOffset = 0L
            var maxEffAlign = repr.explicitAlign ?: 1L
            var runningSymbolicEndExpr = "0L"
            val dynamicEffAlignExprs = mutableListOf<String>()
            var activeBitUnitOffset = -1L
            var activeBitUnitSize = 0L
            var activeBitCursor = 0

            for ((fieldIndex, entry) in rawFields.withIndex()) {
                val (ktFieldName, fieldSynType, bitWidth) = entry
                val ktFieldType = emitter.renderType(fieldSynType, selfWithGenerics)
                val resolvedField =
                    resolveFieldLayoutSpec(
                        rawType = fieldSynType,
                        renderedFieldKt = ktFieldType,
                        selfTypeName = selfWithGenerics,
                        genericParamLayouts = genericParamLayouts,
                        usedTypeParams = usedTypeParams,
                        ptrBytes = ptrBytes,
                        emitter = emitter,
                        visiting = visiting + structKtName,
                    ) ?: return null
                val effStaticAlign =
                    resolvedField.staticAlign?.let { fAlign ->
                        repr.packedAlign?.let { minOf(fAlign, it) } ?: fAlign
                    }
                val effAlignExpr =
                    if (effStaticAlign != null) {
                        maxEffAlign = maxOf(maxEffAlign, effStaticAlign)
                        "${effStaticAlign}L"
                    } else {
                        allAlignsStatic = false
                        val dynAlign =
                            if (repr.packedAlign != null) {
                                "minOf(${resolvedField.alignExpr}, ${repr.packedAlign}L)"
                            } else {
                                resolvedField.alignExpr
                            }
                        dynamicEffAlignExprs += dynAlign
                        dynAlign
                    }

                val packsIntoActiveBitUnit =
                    bitWidth != null &&
                        allStatic &&
                        resolvedField.staticSize != null &&
                        resolvedField.staticSize in 1L..8L &&
                        activeBitUnitOffset >= 0L &&
                        activeBitUnitSize == resolvedField.staticSize &&
                        activeBitCursor + bitWidth <= (resolvedField.staticSize * 8L).toInt()

                val fieldStaticOffset: Long?
                val fieldOffsetExpr: String
                if (packsIntoActiveBitUnit) {
                    fieldStaticOffset = activeBitUnitOffset
                    fieldOffsetExpr = "${activeBitUnitOffset}L"
                } else if (allStatic && effStaticAlign != null) {
                    val aligned = alignUp(runningOffset, effStaticAlign)
                    fieldStaticOffset = aligned
                    fieldOffsetExpr = "${aligned}L"
                    if (resolvedField.staticSize != null) {
                        runningOffset = aligned + resolvedField.staticSize
                        runningSymbolicEndExpr = "${runningOffset}L"
                    } else {
                        allStatic = false
                        runningSymbolicEndExpr =
                            if (aligned == 0L) {
                                resolvedField.sizeExpr
                            } else {
                                "(${aligned}L + ${resolvedField.sizeExpr})"
                            }
                    }
                } else {
                    allStatic = false
                    fieldStaticOffset = null
                    if (runningSymbolicEndExpr == "0L") {
                        fieldOffsetExpr = "0L"
                        runningSymbolicEndExpr = resolvedField.sizeExpr
                    } else {
                        val helperName = "off$fieldIndex"
                        val alignUpRef = qualOrImportMemSymbol("alignUpBytes", memPkg, emitter)
                        helperOffsetDecls +=
                            HelperOffsetDecl(
                                helperName = helperName,
                                helperInitExpr = "$alignUpRef($runningSymbolicEndExpr, $effAlignExpr)",
                            )
                        fieldOffsetExpr = helperName
                        runningSymbolicEndExpr = "($helperName + ${resolvedField.sizeExpr})"
                    }
                }

                if (bitWidth != null && fieldStaticOffset != null && resolvedField.staticSize != null && resolvedField.staticSize in 1L..8L) {
                    val storageBytes = resolvedField.staticSize
                    val storageBits = (storageBytes * 8L).toInt()
                    if (activeBitUnitOffset < 0L || activeBitUnitSize != storageBytes || activeBitCursor + bitWidth > storageBits) {
                        activeBitUnitOffset = fieldStaticOffset
                        activeBitUnitSize = storageBytes
                        activeBitCursor = 0
                    }
                    val numKind = emitter.resolveNumericKind(ktFieldType)
                    val isSignedBitfield = numKind in setOf(NumericKind.I8, NumericKind.I16, NumericKind.I32, NumericKind.I64, NumericKind.ISIZE)
                    computedBitfields +=
                        ComputedBitfieldLayout(
                            name = ktFieldName,
                            byteOffset = activeBitUnitOffset,
                            storageSizeBytes = activeBitUnitSize,
                            bitOffset = activeBitCursor,
                            bitWidth = bitWidth,
                            signed = isSignedBitfield,
                        )
                    activeBitCursor += bitWidth
                } else {
                    activeBitUnitOffset = -1L
                    activeBitUnitSize = 0L
                    activeBitCursor = 0
                }

                computedFields +=
                    ComputedStructFieldLayout(
                        kotlinFieldName = ktFieldName,
                        kotlinFieldType = ktFieldType,
                        staticOffsetBytes = fieldStaticOffset,
                        staticSizeBytes = resolvedField.staticSize,
                        staticAlignBytes = effStaticAlign,
                        offsetExpr = fieldOffsetExpr,
                        sizeExpr = resolvedField.sizeExpr,
                        alignExpr = resolvedField.alignExpr,
                        layoutExpr = resolvedField.layoutExpr,
                    )
            }

            val finalStaticAlign: Long?
            val finalAlignExpr: String
            if (allAlignsStatic) {
                finalStaticAlign = maxEffAlign
                finalAlignExpr = "${maxEffAlign}L"
            } else {
                finalStaticAlign = null
                val alignCandidates =
                    buildList {
                        add("${maxEffAlign}L")
                        addAll(dynamicEffAlignExprs.distinct())
                    }
                finalAlignExpr =
                    if (alignCandidates.size == 1) {
                        alignCandidates[0]
                    } else {
                        "listOf(${alignCandidates.joinToString(", ")}).max()"
                    }
            }

            val finalStaticSize: Long?
            val finalSizeExpr: String
            if (allStatic) {
                finalStaticSize = alignUp(runningOffset, maxEffAlign)
                finalSizeExpr = "${finalStaticSize}L"
            } else {
                finalStaticSize = null
                val alignRef = if (allAlignsStatic) "${maxEffAlign}L" else "alignBytes"
                finalSizeExpr = "${qualOrImportMemSymbol("alignUpBytes", memPkg, emitter)}($runningSymbolicEndExpr, $alignRef)"
            }

            val typeLayoutRef = qualOrImportMemSymbol("TypeLayout", memPkg, emitter)
            val requiredParams =
                usedTypeParams.map { paramKt ->
                    TypeLayoutParamSpec(typeLayoutParamName(paramKt), "$typeLayoutRef<$paramKt>")
                }
            val constGenericSpecs =
                item.generics.params
                    .toList()
                    .filterIsInstance<GenericParam.ConstParam>()
                    .map { cp ->
                        val raw = cp.ident.toString().removePrefix("r#")
                        Triple(raw, rustValueIdentToKotlin(cp.ident.toString()), emitter.renderType(cp.ty, null))
                    }
            var adjustedSizeExpr = finalSizeExpr
            var adjustedAlignExpr = finalAlignExpr
            var adjustedHelperOffsetDecls = helperOffsetDecls.toList()
            var adjustedComputedFields = computedFields.toList()
            val constLayoutParams = mutableListOf<TypeLayoutParamSpec>()
            val existingParamNames = usedTypeParams.mapTo(hashSetOf()) { typeLayoutParamName(it) }
            if (constGenericSpecs.isNotEmpty()) {
                val layoutWalkers =
                    buildList {
                        add(KotlinTokenWalker(adjustedSizeExpr))
                        add(KotlinTokenWalker(adjustedAlignExpr))
                        adjustedHelperOffsetDecls.forEach { add(KotlinTokenWalker(it.helperInitExpr)) }
                        adjustedComputedFields.forEach {
                            add(KotlinTokenWalker(it.offsetExpr))
                            add(KotlinTokenWalker(it.sizeExpr))
                            add(KotlinTokenWalker(it.alignExpr))
                            add(KotlinTokenWalker(it.layoutExpr))
                        }
                    }
                val replacements = linkedMapOf<String, String>()
                for ((raw, ktParam, ktType) in constGenericSpecs) {
                    val referenced =
                        layoutWalkers.any { w ->
                            w.containsNonMemberIdentifier(raw) || w.containsNonMemberIdentifier(ktParam)
                        }
                    val isPassed = raw in constParametersToPass(item.generics, item.fields.toList().map { it.ty })
                    if (referenced || isPassed) {
                        if (raw != ktParam) {
                            replacements[raw] = ktParam
                        }
                        if (existingParamNames.add(ktParam)) {
                            constLayoutParams += TypeLayoutParamSpec(ktParam, ktType)
                        }
                    }
                }
                if (replacements.isNotEmpty()) {
                    fun rewriteExpr(expr: String): String = KotlinIdentifierTokenRewriter(expr, replacements).rewrite()
                    adjustedSizeExpr = rewriteExpr(adjustedSizeExpr)
                    adjustedAlignExpr = rewriteExpr(adjustedAlignExpr)
                    adjustedHelperOffsetDecls =
                        adjustedHelperOffsetDecls.map { decl ->
                            decl.copy(helperInitExpr = rewriteExpr(decl.helperInitExpr))
                        }
                    adjustedComputedFields =
                        adjustedComputedFields.map { field ->
                            field.copy(
                                offsetExpr = rewriteExpr(field.offsetExpr),
                                sizeExpr = rewriteExpr(field.sizeExpr),
                                alignExpr = rewriteExpr(field.alignExpr),
                                layoutExpr = rewriteExpr(field.layoutExpr),
                            )
                        }
                }
            }

            ComputedStructLayout(
                structKotlinName = structKtName,
                repr = repr,
                staticSizeBytes = finalStaticSize,
                staticAlignBytes = finalStaticAlign,
                sizeExpr = adjustedSizeExpr,
                alignExpr = adjustedAlignExpr,
                fields = adjustedComputedFields,
                requiredTypeLayoutParams = requiredParams + constLayoutParams,
                helperOffsetDecls = adjustedHelperOffsetDecls,
                useBodyPropertiesCtor = useFinalAbiLayout && computedFields.size > 64,
                bitfields = computedBitfields.toList(),
            )
        } finally {
            emitter.activeTypeParamNames = prevStructTypeParams
            emitter.activeConstParamNames = prevStructConstParams
        }
    }

    private data class FieldLayoutSpec(
        val staticSize: Long?,
        val staticAlign: Long?,
        val sizeExpr: String,
        val alignExpr: String,
        val layoutExpr: String,
    )

    private fun resolveRustMarkerLayout(
        type: SynType,
        selfTypeName: String?,
        coreNamespace: String,
        emitter: KotlinJ2KEmitter,
    ): String? {
        val path = type.unqualifiedPath() ?: return null
        val leaf = path.lastCleanIdent() ?: return null
        val binding =
            if (path.segments.size == 1) {
                emitter.scopeBuilder
                    .resolveModuleBinding(leaf)
                    ?.takeUnless { it.isModuleImport }
                    ?.importedPath
            } else {
                null
            }
        val marker = binding?.substringAfterLast('.') ?: leaf
        if (marker != "PhantomData" && marker != "PhantomPinned") return null
        val sourceOwner =
            if (path.segments.size > 1) {
                val segments = path.segments.toList().map { it.cleanIdent() }
                emitter.resolveKotlinImportPath(segments, forceTypeLeaf = true) ?: return null
            } else {
                binding
            }
        val renderedType = emitter.renderType(type, selfTypeName)
        val owner = renderedType.headKotlinTypePath()
        val qualifiedOwner =
            sourceOwner ?: if ('.' in owner) {
                owner
            } else {
                val ownerPackage = emitter.importedSimpleNameToPkg[owner] ?: emitter.headerContext.packageName ?: return null
                "$ownerPackage.$owner"
            }
        if (qualifiedOwner != "$coreNamespace.marker.$marker") return null
        return "$owner.typeLayout${renderedType.removePrefix(owner)}()"
    }

    private fun resolveFieldLayoutSpec(
        rawType: SynType,
        renderedFieldKt: String,
        selfTypeName: String?,
        genericParamLayouts: Map<String, String>,
        usedTypeParams: MutableSet<String>,
        ptrBytes: Long,
        emitter: KotlinJ2KEmitter,
        visiting: Set<String>,
    ): FieldLayoutSpec? {
        val cleanRenderedKt = renderedFieldKt.trim()
        if (cleanRenderedKt.endsWith("?")) {
            val nonNullInner = cleanRenderedKt.removeSuffix("?").trim()
            if (emitter.isRuntimeRustCharType(nonNullInner)) {
                val layout = requireNotNull(emitter.primitiveTypeLayoutExpression(cleanRenderedKt))
                return FieldLayoutSpec(4L, 4L, "4L", "4L", layout)
            }
            return null
        }
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        val memPkg = "$coreNs.mem"
        val unwrappedRaw = emitter.unwrapPaddingSynType(rawType)
        val resolved = emitter.resolveLayoutType(unwrappedRaw, emptyMap())
        val isPhantomUnit =
            cleanRenderedKt == "Unit" &&
                resolved.unqualifiedPath()?.lastCleanIdent() in setOf("PhantomData", "PhantomPinned")
        if ((resolved is SynType.Tuple && resolved.elems.isEmpty() && cleanRenderedKt == "Unit") || isPhantomUnit) {
            val primitiveLayoutsRef = qualOrImportMemSymbol("PrimitiveLayouts", memPkg, emitter)
            return FieldLayoutSpec(0L, 1L, "0L", "1L", "$primitiveLayoutsRef.UNIT")
        }
        resolveRustMarkerLayout(resolved, selfTypeName, coreNs, emitter)?.let { markerLayout ->
            return FieldLayoutSpec(0L, 1L, "0L", "1L", markerLayout)
        }
        if (emitter.headerContext.rustPathDependencyAbis.isNotEmpty() && resolved.unqualifiedPath() != null) {
            val renderedOwner = emitter.renderType(resolved, selfTypeName)
            emitter.rustPathDependencyScalarLayout(resolved, renderedOwner)?.let { layout ->
                return FieldLayoutSpec(null, null, "$layout.sizeBytes", "$layout.alignBytes", layout)
            }
        }
        if (resolved is SynType.Ptr) {
            val pointeeKt = emitter.renderType(resolved.elem, selfTypeName)
            val isMut = resolved.mutability is PointerMutability.Mut
            val factory = if (isMut) "mutPtrLayout" else "constPtrLayout"
            val primitiveLayoutsRef = qualOrImportMemSymbol("PrimitiveLayouts", memPkg, emitter)
            return FieldLayoutSpec(
                staticSize = ptrBytes,
                staticAlign = ptrBytes,
                sizeExpr = "${ptrBytes}L",
                alignExpr = "${ptrBytes}L",
                layoutExpr = "$primitiveLayoutsRef.$factory<$pointeeKt>(${ptrBytes * 8L})",
            )
        }
        if (!emitter.headerContext.rawAbiMode && isCFnPtrType(renderedFieldKt)) {
            val isNullableFnPtr = renderedFieldKt.trim().endsWith("?")
            val primitiveLayoutsRef = qualOrImportMemSymbol("PrimitiveLayouts", memPkg, emitter)
            val transparentLayoutRef = qualOrImportMemSymbol("TransparentTypeLayout", memPkg, emitter)
            val cFnPtrRef =
                qualOrImportMemSymbol(
                    C_FN_PTR_TYPE,
                    "${CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)}.ffi",
                    emitter,
                )
            val i64Layout = "$primitiveLayoutsRef.I64"
            val layoutExpr =
                if (isNullableFnPtr) {
                    "$transparentLayoutRef<$cFnPtrRef?, Long>($i64Layout, { if (it == 0L) null else $cFnPtrRef.fromRawAddress(it) }, { it?.rawAddress ?: 0L })"
                } else {
                    "$transparentLayoutRef<$cFnPtrRef, Long>($i64Layout, { $cFnPtrRef.fromRawAddress(it) }, { it.rawAddress })"
                }
            return FieldLayoutSpec(
                staticSize = ptrBytes,
                staticAlign = ptrBytes,
                sizeExpr = "${ptrBytes}L",
                alignExpr = "${ptrBytes}L",
                layoutExpr = layoutExpr,
            )
        }
        if (resolved is SynType.Array) {
            val elemRendered = emitter.renderType(resolved.elem, selfTypeName).trim()
            val elemSpec =
                resolveFieldLayoutSpec(
                    rawType = resolved.elem,
                    renderedFieldKt = elemRendered,
                    selfTypeName = selfTypeName,
                    genericParamLayouts = genericParamLayouts,
                    usedTypeParams = usedTypeParams,
                    ptrBytes = ptrBytes,
                    emitter = emitter,
                    visiting = visiting,
                ) ?: return null
            val staticLen = extractStaticIntLiteral(resolved.len)
            val lenExpr = staticLen?.toString() ?: emitter.renderUsize(resolved.len, "", selfTypeName)
            val elemStaticStride =
                if (elemSpec.staticSize != null && elemSpec.staticAlign != null) {
                    alignUp(elemSpec.staticSize, elemSpec.staticAlign)
                } else {
                    null
                }
            val staticArrSize = if (staticLen != null && elemStaticStride != null) staticLen * elemStaticStride else null
            val lenIntArg = staticLen?.toString() ?: emitter.normalizeArrayLengthToIntExpr(lenExpr, resolved.len, selfTypeName)
            val primitiveFactory =
                emitter.primitiveArrayLayoutFactory(
                    elemSynType = resolved.elem,
                    elemRenderedType = elemRendered,
                    pointerWidthBits = ptrBytes * 8L,
                )
            val layoutExpr =
                if (!emitter.headerContext.rawAbiMode) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
                    val rustArrayRef = qualOrImportMemSymbol("RustArray", "$coreNs.array", emitter)
                    "$rustArrayRef.typeLayout(${elemSpec.layoutExpr}, $lenIntArg)"
                } else if (primitiveFactory != null) {
                    val primitiveArrayLayoutsRef = qualOrImportMemSymbol("PrimitiveArrayLayouts", memPkg, emitter)
                    "$primitiveArrayLayoutsRef.$primitiveFactory($lenIntArg)"
                } else {
                    val fixedListRef = qualOrImportMemSymbol("fixedListTypeLayout", memPkg, emitter)
                    "$fixedListRef(${elemSpec.layoutExpr}, $lenIntArg)"
                }
            return FieldLayoutSpec(
                staticSize = staticArrSize,
                staticAlign = elemSpec.staticAlign,
                sizeExpr = staticArrSize?.let { "${it}L" } ?: "(($lenExpr).toLong() * (${elemSpec.layoutExpr}).strideBytes)",
                alignExpr = elemSpec.alignExpr,
                layoutExpr = layoutExpr,
            )
        }
        val path = resolved.unqualifiedPath() ?: return null
        if (path.segments.last()?.arguments !is PathArguments.None) {
            return genericStructInstanceLayoutSpec(
                path = path,
                cleanRenderedKt = cleanRenderedKt,
                selfTypeName = selfTypeName,
                genericParamLayouts = genericParamLayouts,
                usedTypeParams = usedTypeParams,
                ptrBytes = ptrBytes,
                emitter = emitter,
                visiting = visiting,
            )
        }
        val singleSeg = path.segments.toList().singleOrNull()
        val singleIdent = singleSeg?.cleanIdent()
        if (singleIdent != null) {
            val ktParam = rustTypeIdentToKotlin(singleIdent)
            val paramLayoutVar = genericParamLayouts[ktParam]
            if (paramLayoutVar != null) {
                usedTypeParams += ktParam
                return FieldLayoutSpec(null, null, "$paramLayoutVar.sizeBytes", "$paramLayoutVar.alignBytes", paramLayoutVar)
            }
        }
        val targetLeaf = path.lastCleanIdent() ?: return null
        val targetKt = rustTypeIdentToKotlin(targetLeaf)
        val cleanHead = cleanRenderedKt.headKotlinTypePath()
        val isQualifiedExternalPkg =
            '.' in cleanHead &&
                cleanHead.substringBeforeLast('.') != emitter.headerContext.packageName
        // A struct the file declares under the name of a numeric type, such as `U128`, is that struct.
        val namesDeclaredStruct =
            !isQualifiedExternalPkg &&
                (emitter.localReprCStruct(rawType) != null || structOfLayoutScope(targetKt, emitter) != null)
        if (!namesDeclaredStruct) {
            scalarLayoutSpec(targetLeaf, cleanRenderedKt, ptrBytes, memPkg, emitter)?.let { return it }
        }
        if (emitter.isOpaqueFfiHandleType(targetKt)) {
            return FieldLayoutSpec(0L, 1L, "0L", "1L", "$cleanRenderedKt.typeLayout()")
        }
        // A type alias of another file that names a raw pointer, such as `PCSTR`, is that pointer.
        if (!namesDeclaredStruct && !emitter.headerContext.rawAbiMode) {
            emitter.ffiCollector.lookupCrossFilePointerAlias(cleanRenderedKt)?.let { (isMut, _) ->
                val primitiveLayoutsRef = qualOrImportMemSymbol("PrimitiveLayouts", memPkg, emitter)
                val factory = if (isMut) "mutPtrLayout" else "constPtrLayout"
                return FieldLayoutSpec(ptrBytes, ptrBytes, "${ptrBytes}L", "${ptrBytes}L", "$primitiveLayoutsRef.$factory(${ptrBytes * 8L})")
            }
        }
        val localDecl = if (isQualifiedExternalPkg) null else emitter.localReprCStruct(rawType)
        val nestedDecl = localDecl ?: if (isQualifiedExternalPkg) null else structOfLayoutScope(targetKt, emitter)
        if (nestedDecl != null &&
            nestedDecl.generics.params.none { it is GenericParam.TypeParam } &&
            !keepsFieldInNativeMemory(nestedDecl, targetKt, emitter)
        ) {
            val nestedLayout = computeStructLayout(nestedDecl, emitter, visiting) ?: return null
            if (nestedLayout.requiredTypeLayoutParams.isNotEmpty()) return null
            val layout = localDecl?.let { "${it.localTypeLayoutName()}()" } ?: "$targetKt.typeLayout()"
            return FieldLayoutSpec(
                staticSize = nestedLayout.staticSizeBytes,
                staticAlign = nestedLayout.staticAlignBytes,
                sizeExpr = nestedLayout.staticSizeBytes?.let { "${it}L" } ?: "$layout.sizeBytes",
                alignExpr = nestedLayout.staticAlignBytes?.let { "${it}L" } ?: "$layout.alignBytes",
                layoutExpr = layout,
            )
        }
        if (nestedDecl == null) {
            val crossPair =
                CrateFnAstRegistry.lookupStructInDeclaringScope(
                    emitter.headerContext.crateFnAstRegistryKey,
                    emitter.scopedAbiKeysForRenderedType(cleanRenderedKt) + targetKt,
                )
            if (crossPair != null) {
                val (crossDecl, crossScope) = crossPair
                if (!isOpaqueFfiHandleStruct(crossDecl) &&
                    crossDecl.generics.params.none { it is GenericParam.TypeParam } &&
                    crossDecl.fields !is Fields.Unit
                ) {
                    val previousScope = emitter.declaringFileLayoutScope
                    emitter.declaringFileLayoutScope = crossScope
                    val nestedLayout =
                        try {
                            if (keepsFieldInNativeMemory(crossDecl, targetKt, emitter)) {
                                null
                            } else {
                                computeStructLayout(crossDecl, emitter, visiting)
                            }
                        } finally {
                            emitter.declaringFileLayoutScope = previousScope
                        }
                    if (nestedLayout != null &&
                        nestedLayout.fields.isNotEmpty() &&
                        nestedLayout.requiredTypeLayoutParams.isEmpty() &&
                        nestedLayout.bitfields.isEmpty()
                    ) {
                        val owner = cleanRenderedKt.headKotlinTypePath()
                        val layout = "$owner.typeLayout()"
                        return FieldLayoutSpec(
                            staticSize = null,
                            staticAlign = null,
                            sizeExpr = "$layout.sizeBytes",
                            alignExpr = "$layout.alignBytes",
                            layoutExpr = layout,
                        )
                    }
                }
            }
        }
        return null
    }

    /** The struct a field's type names: one of this file, or of the file whose struct is being laid out. */
    private fun structOfLayoutScope(
        structKtName: String,
        emitter: KotlinJ2KEmitter,
    ): Item.Struct? {
        val declaringScope = emitter.declaringFileLayoutScope ?: return emitter.sameFileUniqueStruct(structKtName)
        return declaringScope.structNamed(structKtName)
    }

    /**
     * Whether [decl] is a one-field wrapper whose field lives in native memory. Its own file decides that by
     * what else the file does; from another file a wrapper that could be one is taken to be one.
     */
    private fun keepsFieldInNativeMemory(
        decl: Item.Struct,
        selfType: String,
        emitter: KotlinJ2KEmitter,
    ): Boolean {
        if (emitter.declaringFileLayoutScope == null) return emitter.sourceTransparentField(decl, selfType) != null
        if (emitter.headerContext.rawAbiMode || emitter.headerContext.finalClasses) return false
        val field = sourceSingleField(decl) ?: return false
        if (field.ty is SynType.Ptr || field.ty is SynType.Reference) return false
        val repr = parseStructRepr(decl.attrs)
        return repr.isTransparent || (repr.isReprC && repr.explicitAlign != null) || !decl.generics.params.isEmpty()
    }

    /**
     * A field whose type is a generic struct with its arguments given, such as `Elem<T>`. Its layout is that
     * struct's `typeLayout`, called with the layout of each argument the struct's own layout reads.
     */
    private fun genericStructInstanceLayoutSpec(
        path: Path,
        cleanRenderedKt: String,
        selfTypeName: String?,
        genericParamLayouts: Map<String, String>,
        usedTypeParams: MutableSet<String>,
        ptrBytes: Long,
        emitter: KotlinJ2KEmitter,
        visiting: Set<String>,
    ): FieldLayoutSpec? {
        val lastSeg = path.segments.last() ?: return null
        val targetKt = rustTypeIdentToKotlin(lastSeg.cleanIdent())
        if (targetKt in emitter.activeTypeParamNames) return null
        val decl = structOfLayoutScope(targetKt, emitter) ?: return null
        if (isOpaqueFfiHandleStruct(decl) || keepsFieldInNativeMemory(decl, targetKt, emitter)) return null
        val declParams = decl.generics.params.toList()
        if (declParams.any { it is GenericParam.ConstParam }) return null
        val typeParams = declParams.filterIsInstance<GenericParam.TypeParam>().map { rustTypeIdentToKotlin(it.ident.toString()) }
        val typeArgs = lastSeg.arguments.angleTypeArgs()
        if (typeParams.isEmpty() || typeArgs.size != typeParams.size) return null
        val nested = computeStructLayout(decl, emitter, visiting) ?: return null
        if (nested.bitfields.isNotEmpty()) return null
        val argLayouts =
            nested.requiredTypeLayoutParams.map { required ->
                val index = typeParams.indexOfFirst { typeLayoutParamName(it) == required.paramName }
                val arg = typeArgs.getOrNull(index) ?: return null
                val argSpec =
                    resolveFieldLayoutSpec(
                        rawType = arg,
                        renderedFieldKt = emitter.renderType(arg, selfTypeName).trim(),
                        selfTypeName = selfTypeName,
                        genericParamLayouts = genericParamLayouts,
                        usedTypeParams = usedTypeParams,
                        ptrBytes = ptrBytes,
                        emitter = emitter,
                        visiting = visiting,
                    ) ?: return null
                argSpec.layoutExpr
            }
        val owner = cleanRenderedKt.headKotlinTypePath()
        val layout = "$owner.typeLayout${cleanRenderedKt.removePrefix(owner)}(${argLayouts.joinToString(", ")})"
        val readsNoArgument = nested.requiredTypeLayoutParams.isEmpty()
        val staticSize = nested.staticSizeBytes.takeIf { readsNoArgument }
        val staticAlign = nested.staticAlignBytes.takeIf { readsNoArgument }
        return FieldLayoutSpec(
            staticSize = staticSize,
            staticAlign = staticAlign,
            sizeExpr = staticSize?.let { "${it}L" } ?: "$layout.sizeBytes",
            alignExpr = staticAlign?.let { "${it}L" } ?: "$layout.alignBytes",
            layoutExpr = layout,
        )
    }

    /**
     * The layout of a value of type [type], as an expression: what a field of that type would be read and
     * written through. Null where the type has no layout here, or its layout reads a type parameter.
     */
    internal fun layoutExprOfType(
        type: SynType,
        emitter: KotlinJ2KEmitter,
    ): String? {
        val used = linkedSetOf<String>()
        val spec =
            resolveFieldLayoutSpec(
                rawType = type,
                renderedFieldKt = emitter.renderType(type, null),
                selfTypeName = null,
                genericParamLayouts = emptyMap(),
                usedTypeParams = used,
                ptrBytes = (emitter.activeCfgProfile.pointerWidth / 8).toLong(),
                emitter = emitter,
                visiting = emptySet(),
            ) ?: return null
        return spec.layoutExpr.takeIf { used.isEmpty() }
    }

    /**
     * What a one-field wrapper that keeps its field in native memory stores there: the field's layout, with
     * the alignment the struct asks for. Null where the field has no layout here or the struct is generic.
     */
    internal fun nativeWrapperStorageLayoutExpr(
        item: Item.Struct,
        emitter: KotlinJ2KEmitter,
    ): String? {
        val field = nativeWrapperFieldLayoutExpr(item, emitter) ?: return null
        val align = sourceStorageAlignment(item) ?: return field
        val memPkg = "${CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)}.mem"
        return "${qualOrImportMemSymbol("AlignedTypeLayout", memPkg, emitter)}($field, ${align}L)"
    }

    /** The layout of the field of a one-field wrapper that keeps it in native memory, as the field's type alone gives it. */
    internal fun nativeWrapperFieldLayoutExpr(
        item: Item.Struct,
        emitter: KotlinJ2KEmitter,
    ): String? {
        if (!item.generics.params.isEmpty()) return null
        val field = sourceSingleField(item) ?: return null
        val structKtName = emitter.effectiveStructKotlinName(rustTypeIdentToKotlin(item.ident.toString()))
        val renderedFieldKt = emitter.renderType(field.ty, structKtName)
        val fieldSpec =
            resolveFieldLayoutSpec(
                rawType = field.ty,
                renderedFieldKt = renderedFieldKt,
                selfTypeName = structKtName,
                genericParamLayouts = emptyMap(),
                usedTypeParams = linkedSetOf(),
                ptrBytes = (emitter.activeCfgProfile.pointerWidth / 8).toLong(),
                emitter = emitter,
                visiting = setOf(structKtName),
            ) ?: return null
        val expandedFieldKt =
            (emitter.expandValueAlias(renderedFieldKt.trim()) ?: renderedFieldKt)
                .trim()
                .removeSuffix("?")
                .trim()
        if (expandedFieldKt.startsWith("MutableList<") &&
            expandedFieldKt.endsWith(">") &&
            !fieldSpec.layoutExpr.contains("TransparentTypeLayout(")
        ) {
            val elemKt = expandedFieldKt.removePrefix("MutableList<").removeSuffix(">").trim()
            val memPkg = "${CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)}.mem"
            val transparentRef = qualOrImportMemSymbol("TransparentTypeLayout", memPkg, emitter)
            return "$transparentRef<$expandedFieldKt, List<$elemKt>>(${fieldSpec.layoutExpr}, { it.toMutableList() }, { it })"
        }
        return fieldSpec.layoutExpr
    }

    /**
     * The layout of a `repr(C)` union whose Kotlin form holds each member as a nullable property: every member
     * starts at the union's address, and the union is as large and as aligned as its largest member asks.
     * Null where a member has no layout here.
     */
    internal fun computeUnionLayout(
        item: Item.Union,
        emitter: KotlinJ2KEmitter,
    ): ComputedUnionLayout? {
        if (emitter.headerContext.rawAbiMode || emitter.headerContext.finalClasses) return null
        val repr = parseStructRepr(item.attrs)
        if (!repr.isReprC || repr.packedAlign != null) return null
        val declParams = item.generics.params.toList()
        if (declParams.any { it is GenericParam.ConstParam }) return null
        val unionKtName = rustTypeIdentToKotlin(item.ident.toString())
        val genericParams = declParams.filterIsInstance<GenericParam.TypeParam>().map { rustTypeIdentToKotlin(it.ident.toString()) }
        val selfWithGenerics = if (genericParams.isEmpty()) unionKtName else "$unionKtName<${genericParams.joinToString(", ")}>"
        val ptrBytes = (emitter.activeCfgProfile.pointerWidth / 8).toLong()
        val usedTypeParams = linkedSetOf<String>()
        val members = mutableListOf<UnionMemberLayout>()
        val seenNames = hashSetOf<String>()
        val previousTypeParams = emitter.activeTypeParamNames
        emitter.activeTypeParamNames = previousTypeParams + emitter.collectGenericTypeParamNames(item.generics)
        try {
            for ((idx, field) in item.fields.named
                .toList()
                .withIndex()) {
                if (isDocOnlyCfgAttribute(field.attrs)) continue
                val name = rustFieldIdentToKotlin(field.ident?.toString() ?: "field$idx")
                if (!seenNames.add(name)) continue
                val rendered = emitter.renderType(field.ty, selfWithGenerics).trim()
                if (emitter.isAlreadyNullableRenderedType(rendered)) return null
                val wrapper =
                    emitter
                        .sameFileUniqueSimpleStruct(rendered)
                        ?.takeIf { emitter.declaringFileLayoutScope == null }
                        ?.let { decl -> emitter.sourceTransparentField(decl, rendered)?.let { decl to it.first } }
                if (wrapper != null) {
                    // A wrapper read from memory is a view of that memory; the union holds its own copy.
                    nativeWrapperStorageLayoutExpr(wrapper.first, emitter) ?: return null
                    val layout = "$rendered.typeLayout()"
                    members += UnionMemberLayout(name, layout, "$rendered($layout.readNative(addr).${wrapper.second})")
                    continue
                }
                val spec =
                    resolveFieldLayoutSpec(
                        rawType = field.ty,
                        renderedFieldKt = rendered,
                        selfTypeName = selfWithGenerics,
                        genericParamLayouts = genericParams.associateWith(::typeLayoutParamName),
                        usedTypeParams = usedTypeParams,
                        ptrBytes = ptrBytes,
                        emitter = emitter,
                        visiting = setOf(unionKtName),
                    ) ?: return null
                members +=
                    UnionMemberLayout(
                        name,
                        spec.layoutExpr,
                        adaptReadExprForFieldType("(${spec.layoutExpr}).readNative(addr)", rendered, spec.layoutExpr, emitter),
                    )
            }
        } finally {
            emitter.activeTypeParamNames = previousTypeParams
        }
        if (members.isEmpty()) return null
        val memPkg = "${CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)}.mem"
        val typeLayoutRef = qualOrImportMemSymbol("TypeLayout", memPkg, emitter)
        return ComputedUnionLayout(
            unionKotlinName = unionKtName,
            explicitAlign = repr.explicitAlign,
            members = members,
            requiredTypeLayoutParams = usedTypeParams.map { TypeLayoutParamSpec(typeLayoutParamName(it), "$typeLayoutRef<$it>") },
        )
    }

    /** The companion member that gives a union's layout: `typeLayout`, taking the layout of each type parameter a member is. */
    internal fun renderUnionTypeLayoutMethod(
        layout: ComputedUnionLayout,
        genericTypeParamsRendered: String,
        selfTypeWithGenerics: String,
        indent: String,
        emitter: KotlinJ2KEmitter,
        usePositionalCtor: Boolean = false,
    ): String {
        val memPkg = "${CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)}.mem"
        val typeLayoutRef = qualOrImportMemSymbol("TypeLayout", memPkg, emitter)
        val alignUpRef = qualOrImportMemSymbol("alignUpBytes", memPkg, emitter)
        val fnTypeParams = if (genericTypeParamsRendered.isNotEmpty()) "$genericTypeParamsRendered " else ""
        val paramsSig = layout.requiredTypeLayoutParams.joinToString(", ") { "${it.paramName}: ${it.paramType}" }
        val aligns = layout.members.map { "(${it.layoutExpr}).alignBytes" } + listOfNotNull(layout.explicitAlign?.let { "${it}L" })
        val sizes = layout.members.map { "(${it.layoutExpr}).sizeBytes" }
        val body = "$indent        "
        return buildString {
            append("$indent    public fun ${fnTypeParams}typeLayout($paramsSig): $typeLayoutRef<$selfTypeWithGenerics> =\n")
            append("${body}object : $typeLayoutRef<$selfTypeWithGenerics> {\n")
            append("$body    override val alignBytes: Long = listOf(${aligns.joinToString(", ")}).max()\n")
            append("$body    override val sizeBytes: Long = $alignUpRef(listOf(${sizes.joinToString(", ")}).max(), alignBytes)\n")
            append("$body    override fun readNative(addr: Long): $selfTypeWithGenerics =\n")
            val ctorArgs =
                if (usePositionalCtor) {
                    layout.members.joinToString(", ") { it.ownedReadExpr }
                } else {
                    layout.members.joinToString(", ") { "${it.kotlinFieldName} = ${it.ownedReadExpr}" }
                }
            append("$body        $selfTypeWithGenerics($ctorArgs)\n")
            append("$body    override fun writeNative(addr: Long, value: $selfTypeWithGenerics) {\n")
            for (member in layout.members) {
                append("$body        value.${member.kotlinFieldName}?.let { (${member.layoutExpr}).writeNative(addr, it) }\n")
            }
            append("$body    }\n")
            append("$body}")
        }
    }

    private fun scalarLayoutSpec(
        rustLeafIdent: String,
        renderedFieldKt: String,
        ptrBytes: Long,
        memPkg: String,
        emitter: KotlinJ2KEmitter,
    ): FieldLayoutSpec? {
        if (emitter.isRuntimeRustCharType(renderedFieldKt)) {
            val layout = requireNotNull(emitter.primitiveTypeLayoutExpression(renderedFieldKt))
            return FieldLayoutSpec(4L, 4L, "4L", "4L", layout)
        }
        val primitiveLayoutsRef = qualOrImportMemSymbol("PrimitiveLayouts", memPkg, emitter)

        fun fixed(bytes: Long, member: String): FieldLayoutSpec =
            FieldLayoutSpec(bytes, bytes, "${bytes}L", "${bytes}L", "$primitiveLayoutsRef.$member")

        when (renderedFieldKt) {
            "Boolean" -> return fixed(1L, "BOOL")
            "Char" -> return fixed(4L, "CHAR")
            "F16" -> return fixed(2L, "F16_LAYOUT")
            "F128" -> return fixed(16L, "F128_LAYOUT")
        }
        val numKind = emitter.resolveNumericKind(renderedFieldKt) ?: return null
        return when (numKind) {
            NumericKind.I8 -> fixed(1L, "I8")
            NumericKind.U8 -> fixed(1L, "U8")
            NumericKind.I16 -> fixed(2L, "I16")
            NumericKind.U16 -> fixed(2L, "U16")
            NumericKind.I32 -> fixed(4L, "I32")
            NumericKind.U32 -> fixed(4L, "U32")
            NumericKind.F16 -> fixed(2L, "F16_LAYOUT")
            NumericKind.F32 -> fixed(4L, "F32")
            NumericKind.I64 -> fixed(8L, "I64")
            NumericKind.U64 -> fixed(8L, "U64")
            NumericKind.F64 -> fixed(8L, "F64")
            NumericKind.F128 -> fixed(16L, "F128_LAYOUT")
            NumericKind.I128 -> fixed(16L, "I128")
            NumericKind.U128 -> fixed(16L, "U128")
            NumericKind.ISIZE, NumericKind.USIZE ->
                if (emitter.headerContext.rawAbiMode) {
                    fixed(ptrBytes, numKind.name)
                } else {
                    val layout = "$primitiveLayoutsRef.${numKind.name}"
                    FieldLayoutSpec(null, null, "$layout.sizeBytes", "$layout.alignBytes", layout)
                }
            NumericKind.C_CHAR, NumericKind.C_SCHAR, NumericKind.C_UCHAR -> fixed(1L, numKind.name)
            NumericKind.C_SHORT, NumericKind.C_USHORT -> fixed(2L, numKind.name)
            NumericKind.C_INT, NumericKind.C_UINT, NumericKind.C_FLOAT -> fixed(4L, numKind.name)
            NumericKind.C_LONGLONG, NumericKind.C_ULONGLONG, NumericKind.C_DOUBLE -> fixed(8L, numKind.name)
            NumericKind.C_LONG, NumericKind.C_ULONG -> {
                val layout = "$primitiveLayoutsRef.${numKind.name}"
                FieldLayoutSpec(null, null, "$layout.sizeBytes", "$layout.alignBytes", layout)
            }
        }
    }

    internal fun extractStaticIntLiteral(expr: Expr): Long? {
        val unwrapped = unwrapExprParens(expr)
        val lit = (unwrapped as? Expr.Lit)?.lit as? Lit.Int ?: return null
        return lit.value.base10Digits().toLongOrNull()
    }

    private fun adaptReadExprForFieldType(
        rawReadExpr: String,
        ktFieldType: String,
        fieldLayoutExpr: String,
        emitter: KotlinJ2KEmitter? = null,
    ): String {
        val rawClean = ktFieldType.trim().removeSuffix("?").trim()
        val clean = (emitter?.expandValueAlias(rawClean) ?: rawClean).trim().removeSuffix("?").trim()
        if (fieldLayoutExpr.contains("PrimitiveArrayLayouts.") || (fieldLayoutExpr.contains(".typeLayout(") && clean.startsWith("RustArray<"))) {
            return if (clean.startsWith("MutableList<")) "$rawReadExpr.toMutableList()" else rawReadExpr
        }
        PrimitiveArrayTypeCatalog.toArrayMethodName(clean)?.let { return "$rawReadExpr.$it()" }
        if (clean.startsWith("List<") && clean.endsWith(">")) {
            val inner2dRaw = clean.removePrefix("List<").removeSuffix(">").trim()
            val inner2d = (emitter?.expandValueAlias(inner2dRaw) ?: inner2dRaw).trim()
            if (PrimitiveArrayTypeCatalog.isPrimitiveArrayType(inner2d) || inner2d.startsWith("MutableList<")) {
                return "$rawReadExpr.map { ${adaptReadExprForFieldType("it", inner2d, "", emitter)} }"
            }
        } else if (clean.startsWith("MutableList<") && clean.endsWith(">")) {
            val innerMutRaw = clean.removePrefix("MutableList<").removeSuffix(">").trim()
            val innerMut = (emitter?.expandValueAlias(innerMutRaw) ?: innerMutRaw).trim()
            return if (PrimitiveArrayTypeCatalog.isPrimitiveArrayType(innerMut) || innerMut.startsWith("MutableList<")) {
                "$rawReadExpr.map { ${adaptReadExprForFieldType("it", innerMut, "", emitter)} }.toMutableList()"
            } else {
                "$rawReadExpr.toMutableList()"
            }
        }
        return rawReadExpr
    }

    private fun adaptWriteValueExprForFieldType(
        rawValueExpr: String,
        ktFieldType: String,
        fieldLayoutExpr: String,
    ): String {
        if (fieldLayoutExpr.contains("PrimitiveArrayLayouts.") || fieldLayoutExpr.contains("RustArray.typeLayout(")) return rawValueExpr
        val clean = ktFieldType.trim()
        if (PrimitiveArrayTypeCatalog.isPrimitiveArrayType(clean)) return "$rawValueExpr.toList()"
        val innerList =
            when {
                clean.startsWith("List<") && clean.endsWith(">") -> clean.removePrefix("List<").removeSuffix(">").trim()
                clean.startsWith("MutableList<") && clean.endsWith(">") -> clean.removePrefix("MutableList<").removeSuffix(">").trim()
                else -> null
            }
        return if (innerList != null && PrimitiveArrayTypeCatalog.isPrimitiveArrayType(innerList)) {
            "$rawValueExpr.map { it.toList() }"
        } else {
            rawValueExpr
        }
    }

    internal fun renderStructTypeLayoutMethod(
        layout: ComputedStructLayout,
        genericTypeParamsRendered: String,
        selfTypeWithGenerics: String,
        coreNamespace: String,
        indent: String,
        emittedFieldTypesByName: Map<String, String> = emptyMap(),
        useBodyPropertiesCtor: Boolean = layout.useBodyPropertiesCtor,
        emitter: KotlinJ2KEmitter? = null,
        localFunctionName: String? = null,
        whereClause: String = "",
        constructorConsts: List<String> = emptyList(),
    ): String {
        val memPkg = "$coreNamespace.mem"
        fun memSym(symbol: String): String =
            if (emitter != null) {
                qualOrImportMemSymbol(symbol, memPkg, emitter)
            } else {
                "$memPkg.$symbol"
            }

        val structLayoutRef = memSym("StructLayout")
        val structTypeLayoutRef = memSym("StructTypeLayout")
        val reprKindRef = memSym("ReprKind")
        val fieldSpecRef = if (layout.fields.isNotEmpty()) memSym("FieldSpec") else null
        val bitfieldLayoutRef = if (layout.bitfields.isNotEmpty()) memSym("BitfieldLayout") else null

        val paramsSig = layout.requiredTypeLayoutParams.joinToString(", ") { "${it.paramName}: ${it.paramType}" }
        val fnTypeParams = if (genericTypeParamsRendered.isNotEmpty()) "$genericTypeParamsRendered " else ""
        val functionIndent = if (localFunctionName == null) "$indent    " else indent
        val visibility = if (localFunctionName == null) "public " else ""
        val functionName = localFunctionName ?: "typeLayout"
        val isStaticCompanionSingleton =
            localFunctionName == null &&
                genericTypeParamsRendered.isEmpty() &&
                layout.requiredTypeLayoutParams.isEmpty()

        val reprEnumValue =
            when {
                layout.repr.isTransparent -> "$reprKindRef.TRANSPARENT"
                layout.repr.isReprC -> "$reprKindRef.C"
                else -> "$reprKindRef.RUST"
            }

        fun appendComputeCall(sb: StringBuilder, callIndent: String) {
            val argIndent = "$callIndent    "
            sb.append("${callIndent}$structLayoutRef.compute(\n")
            sb.append("${argIndent}name = \"${layout.structKotlinName}\",\n")
            if (layout.fields.isEmpty()) {
                sb.append("${argIndent}fields = emptyList(),\n")
            } else {
                sb.append("${argIndent}fields = listOf(\n")
                for (field in layout.fields) {
                    sb.append("$argIndent    $fieldSpecRef(\"${field.kotlinFieldName}\", ${field.sizeExpr}, ${field.alignExpr}),\n")
                }
                sb.append("$argIndent),\n")
            }
            sb.append("${argIndent}repr = $reprEnumValue,\n")
            if (layout.repr.packedAlign != null && layout.repr.explicitAlign == null && !layout.repr.isTransparent) {
                sb.append("${argIndent}packedAlign = ${layout.repr.packedAlign}L,\n")
            }
            if (layout.repr.explicitAlign != null) {
                sb.append("${argIndent}explicitAlign = ${layout.repr.explicitAlign}L,\n")
            }
            if (layout.bitfields.isNotEmpty()) {
                sb.append("${argIndent}bitfields = listOf(\n")
                for (bf in layout.bitfields) {
                    sb.append(
                        "$argIndent    $bitfieldLayoutRef(\"${bf.name}\", ${bf.byteOffset}L, ${bf.storageSizeBytes}L, ${bf.bitOffset}, ${bf.bitWidth}, ${bf.signed}),\n",
                    )
                }
                sb.append("$argIndent),\n")
            }
            sb.append("$callIndent)")
        }

        fun fieldAddrExpr(field: ComputedStructFieldLayout, dynamicOffsetBase: String): String =
            when {
                field.staticOffsetBytes == 0L -> "addr"
                field.staticOffsetBytes != null -> "addr + ${field.staticOffsetBytes}L"
                else -> "addr + $dynamicOffsetBase.offsetOf(\"${field.kotlinFieldName}\")"
            }

        fun appendReaderLambda(sb: StringBuilder, lambdaIndent: String, dynamicOffsetBase: String) {
            val bodyIndent = "$lambdaIndent    "
            sb.append("$lambdaIndent{ addr ->\n")
            if (layout.fields.isEmpty()) {
                sb.append("${bodyIndent}${layout.structKotlinName}(${constructorConsts.joinToString(", ")})\n")
            } else if (useBodyPropertiesCtor) {
                sb.append("${bodyIndent}${layout.structKotlinName}().apply {\n")
                for (field in layout.fields) {
                    val effectiveType = emittedFieldTypesByName[field.kotlinFieldName] ?: field.kotlinFieldType
                    val addrExpr = fieldAddrExpr(field, dynamicOffsetBase)
                    val readExpr = adaptReadExprForFieldType("(${field.layoutExpr}).readNative($addrExpr)", effectiveType, field.layoutExpr, emitter)
                    sb.append("$bodyIndent    this.${field.kotlinFieldName} = $readExpr\n")
                }
                sb.append("$bodyIndent}\n")
            } else {
                sb.append("${bodyIndent}${layout.structKotlinName}(\n")
                for (field in layout.fields) {
                    val effectiveType = emittedFieldTypesByName[field.kotlinFieldName] ?: field.kotlinFieldType
                    val addrExpr = fieldAddrExpr(field, dynamicOffsetBase)
                    val readExpr = adaptReadExprForFieldType("(${field.layoutExpr}).readNative($addrExpr)", effectiveType, field.layoutExpr, emitter)
                    sb.append("$bodyIndent    $readExpr,\n")
                }
                for (const in constructorConsts) sb.append("$bodyIndent    $const,\n")
                sb.append("$bodyIndent)\n")
            }
            sb.append("$lambdaIndent}")
        }

        fun appendWriterLambda(sb: StringBuilder, lambdaIndent: String, dynamicOffsetBase: String) {
            val bodyIndent = "$lambdaIndent    "
            sb.append("$lambdaIndent{ addr, value ->\n")
            for (field in layout.fields) {
                val effectiveType = emittedFieldTypesByName[field.kotlinFieldName] ?: field.kotlinFieldType
                val writeValExpr = adaptWriteValueExprForFieldType("value.${field.kotlinFieldName}", effectiveType, field.layoutExpr)
                val addrExpr = fieldAddrExpr(field, dynamicOffsetBase)
                sb.append("$bodyIndent(${field.layoutExpr}).writeNative($addrExpr, $writeValExpr)\n")
            }
            sb.append("$lambdaIndent}")
        }

        val sb = StringBuilder()
        if (isStaticCompanionSingleton) {
            val exprIndent = "$functionIndent    "
            val argIndent = "$exprIndent    "
            sb.append("${functionIndent}public val TYPE_LAYOUT: $structTypeLayoutRef<$selfTypeWithGenerics> =\n")
            sb.append("${exprIndent}$structTypeLayoutRef(\n")
            appendComputeCall(sb, argIndent)
            sb.append(",\n")
            appendReaderLambda(sb, argIndent, "TYPE_LAYOUT.structLayout")
            sb.append(",\n")
            appendWriterLambda(sb, argIndent, "TYPE_LAYOUT.structLayout")
            sb.append(",\n")
            sb.append("$exprIndent)\n\n")
            sb.append("${functionIndent}public fun typeLayout(): $structTypeLayoutRef<$selfTypeWithGenerics> = TYPE_LAYOUT")
        } else {
            val bodyIndent = "$functionIndent    "
            val argIndent = "$bodyIndent    "
            sb.append("$functionIndent${visibility}fun $fnTypeParams$functionName($paramsSig): $structTypeLayoutRef<$selfTypeWithGenerics>$whereClause {\n")
            sb.append("${bodyIndent}val structLayout =\n")
            appendComputeCall(sb, argIndent)
            sb.append("\n")
            sb.append("${bodyIndent}return $structTypeLayoutRef(\n")
            sb.append("${argIndent}structLayout,\n")
            appendReaderLambda(sb, argIndent, "structLayout")
            sb.append(",\n")
            appendWriterLambda(sb, argIndent, "structLayout")
            sb.append(",\n")
            sb.append("$bodyIndent)\n")
            sb.append("$functionIndent}")
        }
        return sb.toString()
    }

    internal fun renderOpaqueHandleTypeLayoutMethod(
        structKotlinName: String,
        selfTypeWithGenerics: String,
        coreNamespace: String,
        indent: String,
        emitter: KotlinJ2KEmitter? = null,
    ): String {
        val memPkg = "$coreNamespace.mem"
        val typeLayoutRef =
            if (emitter != null) {
                qualOrImportMemSymbol("TypeLayout", memPkg, emitter)
            } else {
                "$memPkg.TypeLayout"
            }
        return buildString {
            append("$indent    public fun typeLayout(): $typeLayoutRef<$selfTypeWithGenerics> =\n")
            append("$indent        object : $typeLayoutRef<$selfTypeWithGenerics> {\n")
            append("$indent            override val alignBytes: Long = 1L\n")
            append("$indent            override val sizeBytes: Long = 0L\n")
            append("$indent            override fun readNative(addr: Long): $selfTypeWithGenerics = $structKotlinName(MutPtr(addr))\n")
            append("$indent            override fun writeNative(addr: Long, value: $selfTypeWithGenerics) {}\n")
            append("$indent            override fun readBytes(buf: ByteArray, offset: Int): $selfTypeWithGenerics = $structKotlinName(MutPtr(0L))\n")
            append("$indent            override fun writeBytes(buf: ByteArray, offset: Int, value: $selfTypeWithGenerics) {}\n")
            append("$indent        }")
        }
    }
}

private val KNOWN_STDLIB_FIRST_TYPE_LAYOUT_FUNCTIONS: Set<String>
    get() = activeRules().words("knownStdlibFirstTypeLayoutFunctions")

private val POINTER_STRIDE_OR_ACCESS_METHODS: Set<String>
    get() = activeRules().words("pointerStrideOrAccessMethods")

private val SIZED_CORE_CONST_NAMES: Set<String>
    get() = activeRules().words("sizedCoreConstNames")
private val MEM_OR_PTR_SEGS: Set<String> = wordSet("mem ptr")

/**
 * Discovers which generic type parameters of [sig] (plus any enclosing `impl<T>` [ownerGenerics])
 * require runtime `typeLayout<T>: TypeLayout<T>` dictionaries because [block] invokes layout-bearing
 * intrinsics, pointer arithmetic/dereferences, or layout-bearing generic callees.
 */
internal fun KotlinJ2KEmitter.computeRequiredTypeLayoutParameters(
    sig: Signature,
    block: Block?,
    ownerGenerics: Generics? = null,
    selfTypeName: String? = null,
    visitingFnKeys: Set<String> = emptySet(),
): List<Pair<String, String>> {
    if (block == null || headerContext.rawAbiMode) return emptyList()
    val rawTypeParams =
        buildList {
            ownerGenerics?.params?.toList()?.filterIsInstance<GenericParam.TypeParam>()?.forEach {
                add(it.ident.cleanIdent())
            }
            sig.generics.params.toList().filterIsInstance<GenericParam.TypeParam>().forEach {
                val raw = it.ident.cleanIdent()
                if (raw !in this) add(raw)
            }
        }
    val traitSelfAssocKtSet =
        selfTypeName
            ?.headKotlinTypePath()
            ?.takeIf { it in inspector.declaredTraitsByName }
            ?.let(::lookupTraitDefaultlessAssocTypes)
            .orEmpty()
    val liftedAssocKtSet =
        (
            liftDefaultlessAssocTypesFromBounds(
                combinedParams = ownerGenerics?.params?.toList().orEmpty() + sig.generics.params.toList(),
                ownerWhere = ownerGenerics?.whereClause,
                fnWhere = sig.generics.whereClause,
            ).mapNotNull { it.substringBefore(':').trim().takeIf(String::isNotEmpty) } +
                traitSelfAssocKtSet
        ).toSet()
    if (rawTypeParams.isEmpty() && liftedAssocKtSet.isEmpty()) return emptyList()
    val identStart = sig.ident.span().start()
    val cacheKey = "${selfTypeName.orEmpty()}::${sig.ident}@${identStart.line}:${identStart.column}"
    requiredTypeLayoutParamsCache[cacheKey]?.let { return it }
    val requiredRawParams =
        RequiredTypeLayoutAnalyzer(
            emitter = this,
            sig = sig,
            rawTypeParamSet = rawTypeParams.toSet(),
            liftedAssocKtSet = liftedAssocKtSet,
            isTraitOwner = traitSelfAssocKtSet.isNotEmpty(),
            cacheKey = cacheKey,
            visitingFnKeys = visitingFnKeys,
        ).analyze(block)
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val existingTransparentLeaf = transparentConstructorField(selfTypeName, block)?.second
    val computed =
        requiredRawParams
            .map(::rustTypeIdentToKotlin)
            .filter { it != existingTransparentLeaf }
            .map { ktParam ->
                CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.mem.TypeLayout")
                StructLayoutComputer.typeLayoutParamName(ktParam) to "TypeLayout<$ktParam>"
            }
    if (visitingFnKeys.isEmpty() || computed.isNotEmpty()) {
        requiredTypeLayoutParamsCache[cacheKey] = computed
    }
    return computed
}

private class RequiredTypeLayoutAnalyzer(
    private val emitter: KotlinJ2KEmitter,
    private val sig: Signature,
    private val rawTypeParamSet: Set<String>,
    private val liftedAssocKtSet: Set<String>,
    private val isTraitOwner: Boolean,
    private val cacheKey: String,
    private val visitingFnKeys: Set<String>,
) : Visit() {
    private val localFnItems = mutableMapOf<String, Item.Fn>()
    private val paramSynTypes = linkedMapOf<String, SynType>()
    private val recvArg = sig.inputs.firstOrNull() as? FnArg.Receiver
    private val requiredRawParams = linkedSetOf<String>()

    private val synTypeParamRecorder =
        object : Visit() {
            override fun visitTypePath(t: SynType.Path) {
                val segs = t.path.segments.toList()
                if (t.qself == null && segs.size == 1) {
                    val raw = t.path.lastCleanIdent()
                    if (raw != null && raw in rawTypeParamSet) requiredRawParams += raw
                } else if (t.qself == null && segs.size >= 2) {
                    val firstRaw = segs[0].cleanIdent()
                    val lastKt = segs.last().cleanIdent().let(::rustTypeIdentToKotlin)
                    if ((firstRaw in rawTypeParamSet || (firstRaw == "Self" && isTraitOwner)) && lastKt in liftedAssocKtSet) {
                        requiredRawParams += lastKt
                    }
                } else if (t.qself != null) {
                    val qself = t.qself
                    val qPath = if (qself != null) unwrapSynType(qself.ty) as? SynType.Path else null
                    val qRaw =
                        if (qPath != null && qPath.qself == null && qPath.path.segments.size == 1) {
                            qPath.path.lastCleanIdent()
                        } else {
                            null
                        }
                    val lastKt = segs.lastOrNull()?.cleanIdent()?.let(::rustTypeIdentToKotlin)
                    if (qRaw != null &&
                        (qRaw in rawTypeParamSet || (qRaw == "Self" && isTraitOwner)) &&
                        lastKt != null &&
                        lastKt in liftedAssocKtSet
                    ) {
                        requiredRawParams += lastKt
                    }
                }
                super.visitTypePath(t)
            }
        }

    init {
        if (recvArg != null && recvArg.kind !is ReceiverKind.Reference && emitter.currentStandaloneImplSelfSynType != null) {
            paramSynTypes["self"] = requireNotNull(emitter.currentStandaloneImplSelfSynType)
        }
        for (input in sig.inputs.toList()) {
            if (input is FnArg.Typed) {
                val rawName = (input.patType.pat as? Pat.Ident)?.ident?.cleanIdent()
                if (rawName != null) paramSynTypes[rawName] = input.patType.ty
            }
        }
    }

    fun analyze(block: Block): Set<String> {
        val fnCollector =
            object : Visit() {
                override fun visitItemFn(i: Item.Fn) {
                    localFnItems[i.sig.ident.cleanIdent()] = i
                }
            }
        fnCollector.visitBlock(block)
        visitBlock(block)
        return requiredRawParams
    }

    private fun recordRequiredFromSynType(ty: SynType?) {
        if (ty != null) synTypeParamRecorder.visitType(ty)
    }

    private fun inferLocalSynType(expr: Expr): SynType? {
        val unwrapped = unwrapExprParens(expr)
        if (unwrapped is Expr.Path && unwrapped.qself == null && unwrapped.path.segments.size == 1) {
            paramSynTypes[unwrapped.path.lastCleanIdent()]?.let { return it }
        }
        if (unwrapped is Expr.Unary && unwrapped.op is UnOp.Deref) {
            val innerPath = unwrapExprParens(unwrapped.expr) as? Expr.Path
            if (recvArg != null &&
                recvArg.kind is ReceiverKind.Reference &&
                emitter.currentStandaloneImplSelfSynType != null &&
                innerPath != null &&
                innerPath.qself == null &&
                innerPath.path.isIdent("self")
            ) {
                return emitter.currentStandaloneImplSelfSynType
            }
            return (inferLocalSynType(unwrapped.expr) as? SynType.Reference)?.elem
        }
        return (unwrapped as? Expr.Cast)?.ty
    }

    override fun visitItemFn(i: Item.Fn) {
        // Do not attribute nested fn's own type parameters to the outer function unless called.
    }

    override fun visitExprUnary(e: Expr.Unary) {
        if (e.op is UnOp.Deref) {
            (inferLocalSynType(e.expr) as? SynType.Ptr)?.elem?.let(::recordRequiredFromSynType)
        }
        super.visitExprUnary(e)
    }

    override fun visitExprMethodCall(e: Expr.MethodCall) {
        if (e.method.cleanIdent() in POINTER_STRIDE_OR_ACCESS_METHODS) {
            (inferLocalSynType(e.receiver) as? SynType.Ptr)?.elem?.let(::recordRequiredFromSynType)
        }
        super.visitExprMethodCall(e)
    }

    override fun visitExprPath(e: Expr.Path) {
        val constIdent = e.path.lastCleanIdent()
        if (constIdent in SIZED_TYPE_PROPERTY_NAMES) {
            val qself = e.qself
            val segs = e.path.segments.toList()
            if (qself != null) {
                val traitSegName = if (qself.position > 0) segs.getOrNull(qself.position - 1)?.cleanIdent() else null
                if (qself.position == 0 || traitSegName == "SizedTypeProperties" || constIdent in SIZED_CORE_CONST_NAMES) {
                    recordRequiredFromSynType(qself.ty)
                }
            } else if (segs.size == 2) {
                val ownerRaw = segs[0].cleanIdent()
                val ownerKt = rustTypeIdentToKotlin(ownerRaw)
                val isSizedProp =
                    ownerRaw != "Self" &&
                        (constIdent in SIZED_CORE_CONST_NAMES || !emitter.isScreamingSnakeIdent(ownerRaw)) &&
                        ownerKt !in emitter.inspector.unitStructNames &&
                        constIdent !in emitter.inspector.declaredConstNames
                if (isSizedProp) {
                    recordRequiredFromSynType(SynType.Path(null, Path.from(segs[0].ident)))
                    segs[0].arguments.angleTypeArgs().forEach(::recordRequiredFromSynType)
                }
            } else if (segs.size >= 3 && constIdent in SIZED_CORE_CONST_NAMES) {
                recordRequiredFromSynType(SynType.Path(null, Path.from(segs[0].ident)))
            }
        }
        val segs = e.path.segments.toList()
        if (constIdent != null && constIdent !in SIZED_TYPE_PROPERTY_NAMES && emitter.isScreamingSnakeIdent(constIdent)) {
            val qself = e.qself
            val traitHint = if (qself != null && qself.position > 0) segs.getOrNull(qself.position - 1)?.cleanIdent() else null
            val blanketSpec =
                if (qself != null || (segs.size == 2 && segs[1].arguments is PathArguments.None)) {
                    emitter.findBlanketTraitConstSpec(traitHint, constIdent)
                } else {
                    null
                }
            if (blanketSpec != null) {
                val targetArg = qself?.ty ?: SynType.Path(null, Path.from(segs[0].ident))
                inspectBlanketConstExpr(blanketSpec, targetArg)
            }
        }
        if (e.qself == null && segs.size == 1 && segs[0].arguments is PathArguments.AngleBracketed) {
            inspectSameFileCallee(segs[0].cleanIdent(), segs[0].arguments.angleTypeArgs())
        }
        super.visitExprPath(e)
    }

    private fun recordLiftedAssocTarget(targetArgSyn: SynType, assocKt: String) {
        val unwrapped = unwrapSynType(targetArgSyn)
        if (unwrapped is SynType.Path && unwrapped.qself == null && unwrapped.path.segments.size == 1) {
            val segIdent = unwrapped.path.lastCleanIdent()
            if (segIdent != null &&
                (segIdent in rawTypeParamSet || (segIdent == "Self" && isTraitOwner)) &&
                assocKt in liftedAssocKtSet
            ) {
                requiredRawParams += assocKt
                return
            }
        }
        recordRequiredFromSynType(targetArgSyn)
    }

    private fun inspectBlanketConstExpr(spec: BlanketTraitConstSpec, targetArgSyn: SynType) {
        val blanketKey = "blanket::${spec.helperFnName}"
        if (blanketKey in visitingFnKeys) return
        val (blanketSig, blanketBlock) = emitter.syntheticBlanketImplConstFn(spec)
        val calleeReqs =
            emitter.computeRequiredTypeLayoutParameters(
                sig = blanketSig,
                block = blanketBlock,
                visitingFnKeys = visitingFnKeys + cacheKey + blanketKey,
            )
        for ((reqParamName, _) in calleeReqs) {
            val calleeKtParam = reqParamName.removePrefix("typeLayout")
            if (calleeKtParam == spec.selfTypeParamKt) {
                recordRequiredFromSynType(targetArgSyn)
            } else {
                recordLiftedAssocTarget(targetArgSyn, calleeKtParam)
            }
        }
    }

    override fun visitExprCall(e: Expr.Call) {
        val callArgsList = e.args.toList()
        val path = e.func.unqualifiedPath()
        if (path != null) {
            val segs = path.segments.toList()
            val lastSeg = segs.lastOrNull()
            val lastName = lastSeg?.cleanIdent()
            val penultName = segs.getOrNull(segs.size - 2)?.cleanIdent()
            val explicitTypeArgs = lastSeg?.arguments?.angleTypeArgs().orEmpty()
            when {
                penultName == "intrinsics" && lastName != null -> {
                    val consumedIndices = CoreIntrinsicLowering.layoutConsumingTypeArgIndices(lastName, explicitTypeArgs.size)
                    for (idx in consumedIndices) {
                        explicitTypeArgs.getOrNull(idx)?.let(::recordRequiredFromSynType)
                    }
                    if (consumedIndices.contains(0) && explicitTypeArgs.isEmpty() && callArgsList.isNotEmpty()) {
                        val firstArgTy = inferLocalSynType(callArgsList[0])
                        recordRequiredFromSynType((firstArgTy as? SynType.Ptr)?.elem ?: firstArgTy)
                    }
                }
                penultName == "Layout" && (lastName == "new" || lastName == "array") ->
                    explicitTypeArgs.firstOrNull()?.let(::recordRequiredFromSynType)
                lastName in KNOWN_STDLIB_FIRST_TYPE_LAYOUT_FUNCTIONS &&
                    (
                        (penultName in MEM_OR_PTR_SEGS && penultName !in emitter.inspector.localInlineModuleNames) ||
                            (segs.size == 1 && lastName != null && emitter.isBareStdlibFunctionInScope(lastName, setOf(".mem", ".ptr", ".intrinsics")))
                    ) -> {
                    if (explicitTypeArgs.isNotEmpty()) {
                        recordRequiredFromSynType(explicitTypeArgs.first())
                    } else if (callArgsList.isNotEmpty()) {
                        (inferLocalSynType(callArgsList[0]) as? SynType.Ptr)?.elem?.let(::recordRequiredFromSynType)
                    }
                }
                segs.size == 1 && lastName != null -> inspectSameFileCallee(lastName, explicitTypeArgs)
            }
        }
        super.visitExprCall(e)
    }

    private fun inspectSameFileCallee(lastName: String, explicitTypeArgs: List<SynType>) {
        val targetFn = localFnItems[lastName] ?: emitter.sameFileUniqueTopFn(lastName) ?: return
        val targetSpan = targetFn.sig.ident.span()
        val targetStart = targetSpan.start()
        val targetKey = "::${targetFn.sig.ident}@${targetStart.line}:${targetStart.column}"
        val targetParams = targetFn.sig.generics.params
        if (targetKey in visitingFnKeys || targetParams.none { it is GenericParam.TypeParam }) return
        val calleeReqs =
            emitter.computeRequiredTypeLayoutParameters(
                sig = targetFn.sig,
                block = targetFn.block,
                visitingFnKeys = visitingFnKeys + cacheKey + targetKey,
            )
        if (calleeReqs.isEmpty()) return
        val calleeParams =
            targetFn.sig.generics.params
                .toList()
                .filterIsInstance<GenericParam.TypeParam>()
                .map { it.ident.cleanIdent() }
        for ((reqParamName, _) in calleeReqs) {
            val calleeKtParam = reqParamName.removePrefix("typeLayout")
            val paramIdx = calleeParams.indexOfFirst { rustTypeIdentToKotlin(it) == calleeKtParam }
            if (paramIdx >= 0) {
                explicitTypeArgs.getOrNull(paramIdx)?.let(::recordRequiredFromSynType)
            } else if (calleeParams.size == 1 && explicitTypeArgs.size == 1) {
                recordLiftedAssocTarget(explicitTypeArgs[0], calleeKtParam)
            }
        }
    }
}
