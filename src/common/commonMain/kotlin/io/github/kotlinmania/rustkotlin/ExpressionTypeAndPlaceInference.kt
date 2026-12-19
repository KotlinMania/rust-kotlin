package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.ForeignItem
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PathSegment
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.ReceiverKind
import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.token.Underscore

internal val RAW_POINTER_ARITH_METHODS: Set<String>
    get() = activeRules().words("rawPointerArithMethods")

private val STEP_INFERRED_METHODS: Set<String> =
    setOf(
        "forward_checked",
        "backward_checked",
        "forward",
        "backward",
        "forward_unchecked",
        "backward_unchecked",
        "forward_overflowing",
        "backward_overflowing",
        "steps_between",
    )

internal fun Expr.MethodCall.firstTurbofishTypeArg(): SynType? {
    val argList = turbofish?.args?.toList() ?: return null
    return argList.firstNotNullOfOrNull { (it as? GenericArgument.TypeArg)?.type }
}

internal fun PathArguments.firstAngleTypeArg(): SynType? {
    val ab = this as? PathArguments.AngleBracketed ?: return null
    return ab.args.toList().firstNotNullOfOrNull { (it as? GenericArgument.TypeArg)?.type }
}

internal fun PathArguments.angleTypeArgs(): List<SynType> {
    val ab = this as? PathArguments.AngleBracketed ?: return emptyList()
    val argList = ab.args.toList()
    return argList.mapNotNull { (it as? GenericArgument.TypeArg)?.type }
}

internal fun Path.lastAngleTypeArgs(): List<SynType> {
    val lastSeg = segments.last() ?: return emptyList()
    return lastSeg.arguments.angleTypeArgs()
}

internal fun SynType.unqualifiedPath(): Path? {
    val tp = this as? SynType.Path ?: return null
    return if (tp.qself == null) tp.path else null
}

internal fun Expr.unqualifiedPath(): Path? {
    val ep = this as? Expr.Path ?: return null
    return if (ep.qself == null) ep.path else null
}

internal fun Generics.typeParamIdentNames(): List<String> {
    val typeParams = params.toList().filterIsInstance<GenericParam.TypeParam>()
    return typeParams.map { it.ident.toString() }
}

internal object PrimitiveArrayTypeCatalog {
    private data class Spec(
        val arrayType: String,
        val elemType: String,
        val numericKind: NumericKind?,
        val layoutFactory: String,
    )

    private class Tables(
        val byArrayType: Map<String, Spec>,
        val factoryByKind: Map<NumericKind, String>,
        val arrayByElem: Map<String, String>,
    )

    private val tablesMemo =
        RegistryMemo { reg ->
            val specs =
                reg.mappings("primitiveArraySpecs").map { node ->
                    Spec(
                        arrayType = node.string("arrayType"),
                        elemType = node.string("elemType"),
                        numericKind = node.optionalString("numericKind")?.let(NumericKind::valueOf),
                        layoutFactory = node.string("layoutFactory"),
                    )
                }
            Tables(
                byArrayType = specs.associateBy { it.arrayType },
                factoryByKind =
                    specs
                        .mapNotNull { spec -> spec.numericKind?.let { it to spec.layoutFactory } }
                        .toMap(),
                arrayByElem = specs.associate { it.elemType to it.arrayType } + specs.associate { "kotlin.${it.elemType}" to it.arrayType },
            )
        }

    private val BY_ARRAY_TYPE: Map<String, Spec>
        get() = tablesMemo.get().byArrayType

    private val FACTORY_BY_KIND: Map<NumericKind, String>
        get() = tablesMemo.get().factoryByKind

    private val ARRAY_BY_ELEM: Map<String, String>
        get() = tablesMemo.get().arrayByElem

    private val NUMERIC_KIND_BY_ELEM: Map<String, NumericKind>
        get() = activeRules().numericKindValMap("numericKindByElem")

    fun elemKind(containerType: String, coreNs: String): NumericKind? {
        BY_ARRAY_TYPE[containerType]?.numericKind?.let { return it }
        val listElem =
            when {
                containerType.startsWith("List<") && containerType.endsWith(">") ->
                    containerType.removePrefix("List<").dropLast(1).trim()
                containerType.startsWith("MutableList<") && containerType.endsWith(">") ->
                    containerType.removePrefix("MutableList<").dropLast(1).trim()
                else -> return null
            }
        val normalizedElem = if (listElem.startsWith("$coreNs.")) listElem.removePrefix("$coreNs.") else listElem
        return NUMERIC_KIND_BY_ELEM[normalizedElem]
    }

    fun elemType(arrayType: String, f32Name: String): String? {
        val spec = BY_ARRAY_TYPE[arrayType] ?: return null
        return if (spec.arrayType == "FloatArray") f32Name else spec.elemType
    }

    fun arrayTypeForElem(elemTy: String?): String? =
        elemTy?.trim()?.let(ARRAY_BY_ELEM::get)

    fun toArrayMethodName(arrayType: String): String? =
        if (arrayType in BY_ARRAY_TYPE) "to$arrayType" else null

    fun isPrimitiveArrayType(type: String): Boolean =
        type in BY_ARRAY_TYPE

    fun allArrayTypes(): Set<String> =
        BY_ARRAY_TYPE.keys

    fun layoutFactoryForKind(kind: NumericKind?): String? =
        kind?.let(FACTORY_BY_KIND::get)
}

internal fun KotlinJ2KEmitter.resolveUnnamedTupleFieldSynType(
    baseExpr: Expr,
    index: Int,
): SynType? {
    val unwrappedBase = unwrapParenOrGroupExpr(baseExpr) as? Expr.Path ?: return null
    if (unwrappedBase.qself != null || unwrappedBase.path.segments.len() != 1) return null
    val raw = unwrappedBase.path.firstCleanIdent() ?: return null
    val baseSynTy =
        when (raw) {
            "self" -> currentStandaloneImplSelfSynType
            else -> {
                val ktLocal = scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw)
                currentSourceParameterTypes[ktLocal] ?: currentSourceParameterTypes[raw]
            }
        } ?: return null
    val unwrappedRef = unwrapSynType(baseSynTy).let { (it as? SynType.Reference)?.elem ?: it }
    val tupleTy = unwrapSynType(unwrappedRef) as? SynType.Tuple ?: return null
    return tupleTy.elems.toList().getOrNull(index)
}

internal fun KotlinJ2KEmitter.resolveContainerElementTraitCallee(callee: String): String? {
    val standaloneTraitPath = currentStandaloneImplTraitPath ?: return null
    val standaloneSelfSynType = currentStandaloneImplSelfSynType ?: return null
    val traitName = standaloneTraitPath.lastKotlinTypeName() ?: return null
    if (!callee.startsWith("$traitName.")) return null
    val methodPart = callee.removePrefix("$traitName.")
    if (methodPart.isEmpty() || '.' in methodPart) return null
    val selfPath = (unwrapSynType(standaloneSelfSynType) as? SynType.Path)?.takeIf { it.qself == null } ?: return null
    val lastSelfSeg = selfPath.path.segments.last() ?: return null
    if (lastSelfSeg.identText() != "Vec") return null
    val elemSynType = lastSelfSeg.arguments.firstAngleTypeArg() ?: return null
    return disambiguateReceiverlessTraitImplFnName(standaloneTraitPath, methodPart, elemSynType)
}

internal fun KotlinJ2KEmitter.extractOwnerAndFieldName(expr: Expr, selfTypeName: String?): Pair<String?, String>? {
    val core = unwrapTransparentCastExpr(expr) as? Expr.Field ?: return null
    val member = core.member as? Member.Named ?: return null
    val fieldName = rustFieldIdentToKotlin(member.ident.toString())
    val baseCore = unwrapTransparentCastExpr(core.base)

    fun normalizeDeclaredOwnerType(rawRendered: String?): String? {
        val base = rawRendered?.trim()?.removeSuffix("?")?.simpleKotlinTypeName() ?: return null
        return base.takeIf { it.isNotEmpty() && it in inspector.declaredTypeNames }
    }

    val ownerType =
        if (baseCore is Expr.Path && baseCore.qself == null && baseCore.path.segments.len() == 1) {
            val baseRaw = baseCore.path.firstCleanIdent()
            if (baseRaw == "self") {
                selfTypeName?.headKotlinTypePath()
            } else {
                val resolvedLocal = baseRaw?.let { scopeBuilder.resolveLocalKotlinName(it) ?: rustValueIdentToKotlin(it) }
                normalizeDeclaredOwnerType(resolvedLocal?.let { currentTypedLocals[it] })
                    ?: normalizeDeclaredOwnerType(inferExprRenderedType(baseCore, selfTypeName))
                    ?: baseRaw?.let(::rustTypeIdentToKotlin)?.takeIf { it in inspector.declaredTypeNames }
            }
        } else {
            normalizeDeclaredOwnerType(inferExprRenderedType(baseCore, selfTypeName))
        }
    return ownerType to fieldName
}

/** True when a `Mutex`/`RwLock` receiver resolves to `std::sync`'s poisoning lock whose guards are wrapped in `LockResult`. */
internal fun KotlinJ2KEmitter.isStdPoisonLockContext(lockType: String): Boolean =
    importedSimpleNameToPkg[lockType]?.contains(".std.sync.") == true ||
        headerContext.packageName?.contains(".std.") == true

internal fun KotlinJ2KEmitter.isDequeIterFieldExpr(expr: Expr, selfTypeName: String?): Boolean {
    val (ownerType, fieldName) = extractOwnerAndFieldName(expr, selfTypeName) ?: return false
    return ownerType != null && fieldName in inspector.dequeIterFieldsByType[ownerType].orEmpty()
}

internal fun KotlinJ2KEmitter.isMutableVecExpr(expr: Expr, renderedReceiver: String, selfTypeName: String?): Boolean {
    if ("Vec" in inspector.declaredTypeNames) return false
    if (renderedReceiver in currentVecLocals) return true
    val typedLocal = currentTypedLocals[renderedReceiver]?.removeSuffix("?")?.trim()
    if (typedLocal?.asKotlinRenderedType()?.simpleName == "Vec") return true
    val (ownerType, fieldName) =
        extractOwnerAndFieldName(expr, selfTypeName) ?: run {
            val inferred = inferExprRenderedType(expr, selfTypeName)?.removeSuffix("?")?.trim()
            return inferred?.asKotlinRenderedType()?.simpleName == "Vec"
        }
    if (ownerType != null && fieldName in inspector.vecFieldsByType[ownerType].orEmpty()) return true
    if (ownerType == null && fieldName == "inner" && inspector.vecFieldsByType.values.any { "inner" in it }) {
        val baseCore = unwrapTransparentCastExpr((unwrapTransparentCastExpr(expr) as Expr.Field).base)
        if (baseCore is Expr.Path && baseCore.qself == null && baseCore.path.segments.len() == 1) {
            val rawVar = baseCore.path.firstCleanIdent().orEmpty()
            if (rustTypeIdentToKotlin(rawVar) in inspector.vecFieldsByType) return true
        }
    }
    val inferred = inferExprRenderedType(expr, selfTypeName)?.removeSuffix("?")?.trim()
    return inferred?.asKotlinRenderedType()?.simpleName == "Vec"
}

internal fun KotlinJ2KEmitter.isKnownNullableOptionExpr(expr: Expr, renderedReceiver: String, selfTypeName: String?): Boolean =
    ExprTypeInferenceEngine(this, selfTypeName).isKnownNullableOption(expr, renderedReceiver)

internal fun KotlinJ2KEmitter.unwrapZeroArgClosureText(renderedClosure: String): String {
    val trimmed = renderedClosure.trim()
    if (trimmed.startsWith("{") && trimmed.endsWith("}") && !trimmed.contains("->")) {
        val inner = trimmed.substring(1, trimmed.length - 1).trim()
        return if ('\n' !in inner && ';' !in inner) inner else "run $trimmed"
    }
    if (trimmed.endsWith("}") && "@{" in trimmed) {
        val atIdx = trimmed.indexOf("@{")
        val label = trimmed.substring(0, atIdx)
        if (label.isNotEmpty() && label.all { it.isLetterOrDigit() || it == '_' }) {
            return "run $trimmed"
        }
    }
    if (trimmed.startsWith("::")) return "${trimmed.removePrefix("::")}()"
    if ("::" in trimmed) return "${trimmed.replaceFirst("::", ".")}()"
    return "$trimmed()"
}

internal fun KotlinJ2KEmitter.primitiveArrayElementNumericKind(arrayType: String): NumericKind? =
    PrimitiveArrayTypeCatalog.elemKind(arrayType, CoreIntrinsicLowering.resolveCoreNamespace(headerContext))

internal inline fun <R : Any> KotlinJ2KEmitter.walkLocalAliasChain(
    initialRendered: String,
    selfTypeName: String?,
    maxSteps: Int = 6,
    useSimpleLookupKey: Boolean = false,
    includeCrateDefaults: Boolean = false,
    step: (KotlinRenderedType) -> R?,
): R? {
    var cur = initialRendered
    for (depth in 0..maxSteps) {
        val parsed = cur.asKotlinRenderedType() ?: return null
        step(parsed)?.let { return it }
        if (depth == maxSteps) break
        val lookupKey = if (useSimpleLookupKey) parsed.simpleName else parsed.nonNullText
        val next =
            inspector.typeAliasTargets[lookupKey]?.let { renderType(it, selfTypeName).trim() }
                ?: (if (includeCrateDefaults) headerContext.crateTypeAliasDefaults[lookupKey]?.trim() else null)
                ?: break
        if (next == cur || next == parsed.nonNullText) break
        cur = next
    }
    return null
}

internal fun KotlinJ2KEmitter.inferArrayElementNumericKind(expr: Expr, selfTypeName: String?): NumericKind? {
    val containerTy = inferExprRenderedType(expr, selfTypeName) ?: return null
    return walkLocalAliasChain(containerTy, selfTypeName = null) { parsed ->
        primitiveArrayElementNumericKind(parsed.nonNullText)
            ?: extractIndexedElementRenderedType(parsed.nonNullText, selfTypeName)?.let(this::resolveNumericKind)
    }
}

internal fun KotlinJ2KEmitter.extractIndexedElementRenderedType(containerTy: String, selfTypeName: String?): String? =
    walkLocalAliasChain(containerTy, selfTypeName) { parsed ->
        PrimitiveArrayTypeCatalog.elemType(parsed.nonNullText, kotlinF32TypeName())?.let(::kotlinBuiltinTypeName)
            ?: rangeElement(parsed.nonNullText)
            ?: parsed
                .takeIf { it.simpleName == "Vec" && it.typeArgs.isNotEmpty() }
                ?.typeArgs
                ?.first()
                ?.trim()
            ?: parsed.singleArgOf("List", "MutableList", "Array", "ArrayDeque", "Iterable", "Iterator", "Sequence", "Set", "MutableSet", "SliceRef", "SliceMut", "RustArray")
            ?: parsed.singleArgOf("Iter", "IterMut", "Once", "Rev", "Copied", "Cloned")
            ?: parsed
                .takeIf { it.simpleName in setOf("ExactSizeIterator", "DoubleEndedIterator", "Iterator", "Peekable", "FlatMap") && it.typeArgs.size >= 2 }
                ?.typeArgs
                ?.last()
                ?.trim()
            ?: parsed.singleArgOf("Chunks", "ChunksExact", "RChunks", "RChunksExact", "Windows")?.let { if (headerContext.rawAbiMode) "List<$it>" else "SliceRef<$it>" }
            ?: parsed.singleArgOf("ChunksMut", "ChunksExactMut", "RChunksMut", "RChunksExactMut")?.let { if (headerContext.rawAbiMode) "MutableList<$it>" else "SliceMut<$it>" }
            ?: parsed.singleArgOf("AsRef", "Borrow")?.let { extractIndexedElementRenderedType(it, selfTypeName) }
            ?: parsed
                .takeIf { it.typeArgs.isEmpty() && it.simpleName in activeTypeParamNames }
                ?.let { tp ->
                    currentTypeParamBoundTraitPaths[tp.simpleName]
                        .orEmpty()
                        .firstNotNullOfOrNull { bp ->
                            val lastSeg = bp.segments.toList().lastOrNull()
                            val traitRaw = lastSeg?.cleanIdent()
                            if (traitRaw == "IntoIterator" || traitRaw in STD_ITER_REQ_TRAITS) {
                                (lastSeg?.arguments as? PathArguments.AngleBracketed)
                                    ?.args
                                    ?.toList()
                                    ?.filterIsInstance<GenericArgument.AssocTypeArg>()
                                    ?.firstOrNull { it.assoc.ident.cleanIdent() == "Item" }
                                    ?.assoc
                                    ?.ty
                                    ?.let { renderType(it, selfTypeName) }
                            } else {
                                null
                            }
                        }
                }
            ?: parsed
                .takeIf {
                    it.simpleName.isNotEmpty() &&
                        it.simpleName.first().isUpperCase() &&
                        it.simpleName !in setOf("Unit", "Nothing", "Any", "Boolean", "Char", "String", "Result", "Option") &&
                        resolveNumericKind(it.simpleName) == null
                }?.let { nominal ->
                    val owner = nominal.simpleName
                    val nextRet =
                        inspector.implMethodReturnSynTypes[owner to "next"]?.let { renderType(it, selfTypeName = nominal.nonNullText) }
                            ?: scopedAbiKeysForRenderedType(nominal.nonNullText).firstNotNullOfOrNull { scopedKey ->
                                headerContext.crateFnReturnTypes["$scopedKey.next"]
                            }
                            ?: headerContext.crateFnReturnTypes["$owner.next"]
                            ?: headerContext.externalCrateFnReturnTypes["$owner.next"]
                    nextRet
                        ?.trim()
                        ?.takeIf { it.endsWith("?") }
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: crateIterableElementType(nominal, selfTypeName)
                }
    }

internal fun KotlinJ2KEmitter.isKnownNonNullableNonOptionReceiver(
    recvExpr: Expr,
    renderedReceiver: String,
    selfTypeName: String?,
): Boolean {
    if (renderedReceiver in currentNullableLocals) return false
    fun isNullableOrOptionShape(parsed: KotlinRenderedType?): Boolean =
        parsed == null || parsed.isNullable || parsed.simpleName == "Any" || parsed.simpleName == "Option"
    val rawTy = (currentTypedLocals[renderedReceiver] ?: inferExprRenderedType(recvExpr, selfTypeName))?.trim() ?: return false
    val rejected =
        walkLocalAliasChain(
            initialRendered = rawTy,
            selfTypeName = selfTypeName,
            maxSteps = 8,
            useSimpleLookupKey = true,
            includeCrateDefaults = true,
        ) { parsed ->
            true.takeIf { isNullableOrOptionShape(parsed) || parsed.simpleName.isEmpty() || parsed.simpleName in activeTypeParamNames }
        }
    return rejected == null
}

internal data class InferExprCacheKey(
    val expr: Expr,
    val selfTypeName: String?,
    val expectedParseTarget: String?,
    val enclosingReturn: String?,
    val inExternAbi: Boolean,
    val typedLocals: Map<String, String>,
    val sourceParamTypes: Map<String, SynType>,
)

internal fun KotlinJ2KEmitter.resolveLocalDeriveDefaultStructCall(
    fnPath: Expr.Path,
    argCount: Int,
): Pair<String, Item.Struct>? {
    if (argCount != 0 || fnPath.qself != null) return null
    val segs = fnPath.path.segments.toList()
    if (segs.size != 2 || segs[1].ident.toString().removePrefix("r#") != "default") return null
    val ownerRaw = segs[0].ident.toString().removePrefix("r#")
    val ownerKt = rustTypeIdentToKotlin(ownerRaw)
    val structItem =
        activeLocalBlockItems
            .asSequence()
            .filterIsInstance<Item.Struct>()
            .firstOrNull { st ->
                !itemHasDocOnlyCfg(st) &&
                    (
                        st.ident.toString().removePrefix("r#") == ownerRaw ||
                            rustTypeIdentToKotlin(st.ident.toString()) == ownerKt
                    ) &&
                    hasDeriveTrait(st.attrs, "Default")
            }
            ?: return null
    return ownerKt to structItem
}

internal fun KotlinJ2KEmitter.inferExprRenderedType(expr: Expr, selfTypeName: String?): String? {
    asOnRustNumber(expr, selfTypeName)?.let { return inferExprRenderedType(it, selfTypeName) }
    if (expr is Expr.MethodCall) (sliceConversionResultType(expr) ?: iteratorCallType(expr, selfTypeName))?.let { return it }
    if (expr is Expr.Binary || expr is Expr.Unary) wrappedArithmeticType(expr, selfTypeName)?.let { return it }
    val shouldMemoize =
        expr is Expr.MethodCall ||
            expr is Expr.Call ||
            expr is Expr.Binary ||
            expr is Expr.BlockExpr ||
            expr is Expr.If ||
            expr is Expr.Unsafe
    if (!shouldMemoize) return renderedTypeOf(expr, selfTypeName)
    val cacheKey =
        InferExprCacheKey(
            expr = expr,
            selfTypeName = selfTypeName,
            expectedParseTarget = currentExpectedParseTargetType,
            enclosingReturn = currentEnclosingReturnRenderedType,
            inExternAbi = inExternAbiSignature,
            typedLocals = currentTypedLocals,
            sourceParamTypes = currentSourceParameterTypes,
        )
    if (inferExprRenderedTypeCache.containsKey(cacheKey)) {
        return inferExprRenderedTypeCache[cacheKey]
    }
    val computed = renderedTypeOf(expr, selfTypeName)
    inferExprRenderedTypeCache[cacheKey] = computed
    return computed
}

/** The type that the text beside [expr] tells, or else the one that rustc infers for it. */
private fun KotlinJ2KEmitter.renderedTypeOf(expr: Expr, selfTypeName: String?): String? {
    val told = expandValueAlias(ExprTypeInferenceEngine(this, selfTypeName).inferRenderedType(expr))?.let(::withoutAliasArguments)
    return when {
        told == null -> if (isLiteral(expr)) null else inferredRenderedType(expr, selfTypeName)
        // The text does not tell a `String` of another file from a `str`.
        "String" in told -> expressionTypes?.typeOf(expr)?.takeIf { it.hasOwnedString() }?.let { renderType(it, selfTypeName) } ?: told
        // The result of a generic function, as that function writes it.
        namesForeignParameter(told) -> inferredRenderedType(expr, selfTypeName)?.let { placeOf(told, it) } ?: told
        else -> told
    }
}

/** The type of a place that holds a [value], where [told] is that of the place with a type parameter in it: Rust's `&mut T`. */
private fun placeOf(told: String, value: String): String =
    if ((mutablePlaceValueType(told) ?: mutableReferencePointeeType(told)) == null || (mutablePlaceValueType(value) ?: mutableReferencePointeeType(value)) != null) {
        value
    } else {
        "${told.substringBefore('<')}<$value>"
    }

/** Whether [type] may have a type parameter that is none of this place, such as the `R` of a function that is called here. */
private fun KotlinJ2KEmitter.namesForeignParameter(type: String): Boolean =
    PARAMETER_NAME.findAll(type).map { it.value }.any { it !in activeTypeParamNames }

private val PARAMETER_NAME = Regex("""(?<![\w.])[A-Z](?![\w.])""")

private fun SynType.hasOwnedString(): Boolean = toTokenStream().hasAnyIdent(setOf("String"))

/** [type] without type arguments where it is an alias that has them already. */
private fun KotlinJ2KEmitter.withoutAliasArguments(type: String): String {
    val name = type.substringBefore('<')
    return if (name.length < type.length && expressionTypes?.isWholeAlias(name) == true) name else type
}

private fun isLiteral(expr: Expr): Boolean =
    when (expr) {
        is Expr.Reference -> isLiteral(expr.expr)
        else -> expr is Expr.Lit || expr is Expr.Array || expr is Expr.Repeat
    }

/** The type that rustc infers for [expr]. */
internal fun KotlinJ2KEmitter.inferredRenderedType(expr: Expr, selfTypeName: String?): String? =
    expressionTypes?.typeOf(expr)?.let { renderType(it, selfTypeName) }

/** The type of the elements of the `Vec` that [expr] makes, or null where rustc's inference does not tell it. */
internal fun KotlinJ2KEmitter.inferredVecElement(expr: Expr, selfTypeName: String?): String? {
    val vec = unwrapSynType(expressionTypes?.typeOf(expr) ?: return null) as? SynType.Path ?: return null
    val element =
        vec.path
            .takeIf { it.lastCleanIdent() == "Vec" }
            ?.segments
            ?.last()
            ?.arguments
            ?.firstAngleTypeArg() ?: return null
    return renderType(element, selfTypeName)
}

/** The type of the parameter that [expr] is the argument for, with what its type parameters stand for in this call. */
internal fun KotlinJ2KEmitter.expectedRenderedType(expr: Expr): String? = expressionTypes?.expectedOf(expr)?.let { renderType(it, null) }

/** Whether the crate's type [rendered] has a method [name] of its own. */
internal fun KotlinJ2KEmitter.hasOwnMethod(rendered: String?, name: String): Boolean =
    rendered
        ?.removeSuffix("?")
        ?.headKotlinTypePath()
        ?.simpleKotlinTypeName()
        ?.let { expressionTypes?.hasOwnMethod(it, name) } == true

/** The Kotlin function that a trait implementation in the crate has become, where [expr] names or calls it. */
internal fun KotlinJ2KEmitter.implementedFunction(expr: Expr): String? {
    val called = expressionTypes?.implementationOf(expr) ?: return null
    val inputs =
        called.impl.item
            .fns()
            .firstOrNull { it.sig.cleanFnName() == called.name }
            ?.sig
            ?.inputs
            ?.toTokenStream()
    val isTold = { parameter: GenericParam -> parameter is GenericParam.TypeParam && inputs?.hasAnyIdent(setOf(parameter.ident.cleanIdent())) == true }
    if (called.impl.item.generics.params
            .toList()
            .any { it !is GenericParam.LifetimeParam && !isTold(it) }
    ) {
        return null
    }
    val subpackage = subpackageOf(called.impl)
    val name = CrateFnAstRegistry.implementedFunction(headerContext.crateFnAstRegistryKey, implementedFunctionKey(subpackage, called.impl.item, called.name)) ?: return null
    return listOfNotNull(currentNamespacePrefix(), subpackage.ifEmpty { null }, name).joinToString(".")
}

internal fun KotlinJ2KEmitter.inferExprNumericKind(expr: Expr, selfTypeName: String?): NumericKind? =
    asOnRustNumber(expr, selfTypeName)?.let { inferExprNumericKind(it, selfTypeName) }
        ?: ownNumericKind(expr, selfTypeName)

/** [expr], where it calls on a C number what only Rust's have, as the translator writes it. */
private fun KotlinJ2KEmitter.asOnRustNumber(expr: Expr, selfTypeName: String?): Expr? =
    when (expr) {
        is Expr.MethodCall -> onRustNumber(expr, selfTypeName)
        // `c_int::try_from` is written with a `map`, and gives a `Result` of a `c_int` all the same.
        is Expr.Call -> onRustNumber(expr, selfTypeName)?.takeUnless { it is Expr.MethodCall }
        else -> null
    }

private fun KotlinJ2KEmitter.ownNumericKind(expr: Expr, selfTypeName: String?): NumericKind? =
    ExprTypeInferenceEngine(this, selfTypeName).inferNumericKind(expr)
        ?: expr.takeIf { it is Expr.Path }?.let { expressionTypes?.typeOf(it) }?.let { resolveNumericKind(renderType(it, null)) }

/**
 * Stateful AST expression type, numeric-kind, and erased-`Option` inference engine for a single
 * `(emitter, selfTypeName)` scope.
 */
private class ExprTypeInferenceEngine(
    private val emitter: KotlinJ2KEmitter,
    private val selfTypeName: String?,
) {
    private val inspector get() = emitter.inspector
    private val headerContext get() = emitter.headerContext
    private val scopeBuilder get() = emitter.scopeBuilder
    private val coreNs: String get() = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)

    private fun isInCoreOrRustLangScope(): Boolean = true

    private fun registerCorePtrType(isMut: Boolean, pointee: String? = null): String {
        val ptrType = if (isMut) "MutPtr" else "ConstPtr"
        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ptr.$ptrType")
        return if (pointee != null) "$ptrType<$pointee>" else ptrType
    }

    private fun hasOnlyIgnoredPathPrefixes(exprPath: Expr.Path): Boolean {
        val segs = exprPath.path.segments.toList()
        return exprPath.qself == null &&
            segs.isNotEmpty() &&
            segs.dropLast(1).all { it.arguments is PathArguments.None && it.cleanIdent() in IGNORED_PATH_PREFIXES }
    }

    private fun inferBlockTailType(stmts: List<Stmt>): String? {
        val tail = stmts.lastOrNull() as? Stmt.ExprStmt
        if (tail == null || tail.semiToken != null) return null
        if (stmts.size == 1) return emitter.inferExprRenderedType(tail.expr, selfTypeName)
        return emitter.withComprehensionTypedScope {
            for (stmt in stmts.dropLast(1)) {
                if (stmt is Stmt.Local && stmt.init != null) {
                    val pat = emitter.unwrapTransparentPat(stmt.pat)
                    val rawIdent = (pat as? Pat.Ident)?.ident?.cleanIdent()
                    if (rawIdent != null && rawIdent != "_") {
                        val ktName = rustValueIdentToKotlin(rawIdent)
                        val inferredInit = emitter.inferExprRenderedType(stmt.init!!.expr, selfTypeName)?.trim()
                        if (!inferredInit.isNullOrEmpty()) {
                            emitter.currentTypedLocals = emitter.currentTypedLocals + (ktName to inferredInit)
                        }
                    }
                }
            }
            emitter.inferExprRenderedType(tail.expr, selfTypeName)
        }
    }

    private fun inferMatchResultType(expr: Expr.Match): String? {
        val scrutineeTy = emitter.inferExprRenderedType(expr.expr, selfTypeName)?.trim()
        for (arm in expr.arms) {
            val unwrappedBody = emitter.unwrapParenOrGroupExpr(arm.body)
            val divergingExpr =
                (unwrappedBody as? Expr.BlockExpr)
                    ?.block
                    ?.stmts
                    ?.singleOrNull()
                    ?.let { (it as? Stmt.ExprStmt)?.expr }
                    ?.let(emitter::unwrapParenOrGroupExpr)
                    ?: unwrappedBody
            if (divergingExpr is Expr.Return || divergingExpr is Expr.Break || divergingExpr is Expr.Continue) continue
            val pat = emitter.unwrapTransparentPat(arm.pat)
            val armBindings = linkedMapOf<String, String>()
            if (scrutineeTy != null) {
                when (pat) {
                    is Pat.Ident -> {
                        val raw = pat.ident.cleanIdent()
                        if (raw != "_") armBindings[rustValueIdentToKotlin(raw)] = scrutineeTy
                    }
                    is Pat.Tuple -> {
                        val elems = pat.elems.toList()
                        val parsedTuple =
                            scrutineeTy
                                .removeSuffix("?")
                                .trim()
                                .asKotlinRenderedType()
                                ?.takeIf { it.simpleName in setOf("Pair", "Triple") && it.typeArgs.size == elems.size }
                        if (parsedTuple != null) {
                            for ((idx, elemPat) in elems.withIndex()) {
                                val identPat = emitter.unwrapTransparentPat(elemPat) as? Pat.Ident ?: continue
                                val raw = identPat.ident.cleanIdent()
                                if (raw != "_") armBindings[rustValueIdentToKotlin(raw)] = parsedTuple.typeArgs[idx].trim()
                            }
                        }
                    }
                    is Pat.TupleStruct -> {
                        val leaf = pat.path.lastCleanIdent()
                        val innerIdent =
                            pat.elems
                                .toList()
                                .singleOrNull()
                                ?.let(emitter::unwrapTransparentPat)
                                ?.let { it as? Pat.Ident }
                                ?.ident
                                ?.cleanIdent()
                                ?.takeIf { it != "_" }
                        if (innerIdent != null) {
                            val payload =
                                when (leaf) {
                                    "Some" -> taggedOptionPayloadType(scrutineeTy) ?: scrutineeTy.removeSuffix("?").trim()
                                    "Ok" -> rustResultOkPayloadType(scrutineeTy)
                                    "Err" ->
                                        scrutineeTy
                                            .removeSuffix("?")
                                            .trim()
                                            .asKotlinRenderedType()
                                            ?.takeIf { it.simpleName == "Result" && it.typeArgs.size == 2 }
                                            ?.typeArgs
                                            ?.get(1)
                                            ?.trim()
                                    else -> null
                                }
                            if (!payload.isNullOrEmpty()) armBindings[rustValueIdentToKotlin(innerIdent)] = payload
                        }
                    }
                    else -> Unit
                }
            }
            val inferred =
                if (armBindings.isEmpty()) {
                    emitter.inferExprRenderedType(arm.body, selfTypeName)?.trim()
                } else {
                    emitter.withComprehensionTypedScope {
                        emitter.currentTypedLocals = emitter.currentTypedLocals + armBindings
                        emitter.inferExprRenderedType(arm.body, selfTypeName)?.trim()
                    }
                }
            if (!inferred.isNullOrEmpty() && inferred !in setOf("Unit", "Nothing", "Any", "Any?")) {
                return inferred
            }
        }
        return null
    }

    private fun inferClosureType(expr: Expr.Closure): String? {
        val retType =
            when (val out = expr.output) {
                is ReturnType.TypeReturn -> emitter.renderType(out.ty, selfTypeName).trim()
                is ReturnType.Default -> {
                    val candidates = mutableListOf<String>()
                    var hasNull = false

                    fun recordReturnExpr(retExpr: Expr) {
                        val unwrapped = emitter.unwrapParenOrGroupExpr(retExpr)
                        if (isStdlibOptionNoneExpr(unwrapped, inspector.hasLocalNoneVariant) ||
                            (unwrapped is Expr.Path && unwrapped.qself == null && unwrapped.path.lastIdentText() == "None")
                        ) {
                            hasNull = true
                            return
                        }
                        val rendered = emitter.inferExprRenderedType(retExpr, selfTypeName)?.trim() ?: return
                        if (rendered.endsWith("?")) hasNull = true
                        candidates += rendered
                    }

                    val bodyExpr = expr.body
                    val returnVisitor =
                        object : ScopedBlockAstVisitor(skipNestedClosures = true) {
                            override fun visitExprReturn(e: Expr.Return) {
                                e.expr?.let(::recordReturnExpr)
                            }
                        }
                    returnVisitor.visitExpr(bodyExpr)
                    if (bodyExpr is Expr.BlockExpr) {
                        val tail = bodyExpr.block.stmts.lastOrNull() as? Stmt.ExprStmt
                        if (tail != null && tail.semiToken == null) recordReturnExpr(tail.expr)
                    } else {
                        recordReturnExpr(bodyExpr)
                    }
                    val retBase =
                        candidates.firstOrNull { it !in setOf("Unit", "Nothing", "Nothing?", "Any?") }
                            ?: candidates.firstOrNull()
                            ?: return null
                    if (hasNull && !retBase.endsWith("?")) "$retBase?" else retBase
                }
            }.takeIf { it.isNotEmpty() } ?: return null
        val paramsPlaceholder = List(expr.inputs.len()) { "Any?" }.joinToString(", ")
        return "($paramsPlaceholder) -> $retType"
    }

    private fun inferLoopBreakValueType(block: Block, loopLabel: String? = null): String? {
        var foundBreakExpr: Expr? = null
        var nestedLoopDepth = 0
        val visitor =
            object : ScopedPredicateAstVisitor(skipNestedClosures = true) {
                override fun visitExprLoop(e: Expr.Loop) {
                    if (loopLabel == null) return
                    nestedLoopDepth++
                    try {
                        super.visitExprLoop(e)
                    } finally {
                        nestedLoopDepth--
                    }
                }

                override fun visitExprWhile(e: Expr.While) {
                    if (loopLabel == null) return
                    nestedLoopDepth++
                    try {
                        super.visitExprWhile(e)
                    } finally {
                        nestedLoopDepth--
                    }
                }

                override fun visitExprForLoop(e: Expr.ForLoop) {
                    if (loopLabel == null) return
                    nestedLoopDepth++
                    try {
                        super.visitExprForLoop(e)
                    } finally {
                        nestedLoopDepth--
                    }
                }

                override fun visitExprBreak(e: Expr.Break) {
                    val breakVal = e.expr ?: return
                    if (foundBreakExpr != null) return
                    val breakLabel =
                        e.label
                            ?.ident
                            ?.toString()
                            ?.removePrefix("r#")
                    if ((nestedLoopDepth == 0 && (breakLabel == null || breakLabel == loopLabel)) ||
                        (nestedLoopDepth > 0 && loopLabel != null && breakLabel == loopLabel)
                    ) {
                        foundBreakExpr = breakVal
                        markMatched()
                    }
                }
            }
        visitor.visitBlock(block)
        return foundBreakExpr?.let { emitter.inferExprRenderedType(it, selfTypeName) }
    }

    fun isKnownNullableOption(expr: Expr, renderedReceiver: String): Boolean {
        if (emitter.hasDeclaredOptionEnum()) return false
        if (emitter.isKnownTaggedOptionExpr(expr, renderedReceiver, selfTypeName)) return false
        val core = emitter.unwrapTransparentCastExpr(expr)
        if (emitter.unwrapUnqualifiedOptionSomeArg(core) != null) return true
        if (core is Expr.Path && core.qself == null && core.path.cleanIdentStrings() in NONE_PATH_SHAPES) {
            return true
        }
        if (core is Expr.MethodCall) {
            val m = core.method.toString()
            if (m in NON_OPTION_METHOD_NAMES) return false
            if ((m == "as_ref" || m == "as_mut") && core.args.isEmpty()) {
                val recvTy = emitter.inferExprRenderedType(core.receiver, selfTypeName)?.trim()
                if (recvTy != null &&
                    (
                        recvTy.endsWith("?") ||
                            rawPointerPointeeType(recvTy) != null ||
                            recvTy.headKotlinTypePath() in setOf("ConstPtr", "MutPtr")
                    )
                ) {
                    return true
                }
            }
            if (m == "ok" &&
                core.args.isEmpty() &&
                "ok" !in inspector.declaredTopLevelFnRawNames &&
                inspector.implMethodReturnSynTypes.keys.none { it.second == "ok" }
            ) {
                return true
            }
            if (m in KNOWN_OPTION_RETURNING_METHODS) {
                val inferredCallTy = emitter.inferExprRenderedType(core, selfTypeName)
                if (rustResultTypeArguments(inferredCallTy) != null) return false
                return true
            }
            if (m == "fold" || m == "rfold") {
                val firstArg = core.args.first()
                if (firstArg != null) {
                    val unwrapped = emitter.unwrapParenOrGroupExpr(firstArg)
                    if (unwrapped is Expr.Path && unwrapped.qself == null && unwrapped.path.lastIdentText() == "None") {
                        return true
                    }
                }
            }
            if (m in OPTION_CHAIN_PRESERVING_METHODS && isKnownNullableOption(core.receiver, "")) {
                return true
            }
        }
        if (core is Expr.Call) {
            if (inferCallType(core)?.trim()?.endsWith("?") == true) return true
            val fnPathExpr = emitter.unwrapParenOrGroupExpr(core.func) as? Expr.Path
            val fnPath = if (fnPathExpr != null && fnPathExpr.qself == null) fnPathExpr.path else null
            val segs = fnPath?.segments?.toList().orEmpty()
            if (segs.size >= 2 && isInCoreOrRustLangScope()) {
                val rawCallNames = segs.map { it.cleanIdent() }
                val owner = rawCallNames[rawCallNames.lastIndex - 1]
                val resolvedOwner = if (owner == "Self") selfTypeName?.simpleKotlinTypeName() else owner
                if (rawCallNames.last() == "new" && resolvedOwner in NULLABLE_NEW_WRAPPER_OWNERS) {
                    return true
                }
            }
            val lastRaw = segs.lastOrNull()?.cleanIdent()
            if (lastRaw != null) {
                if (lastRaw == "memchr" || lastRaw == "memrchr") return true
                val ktFn = rustFunctionIdentToKotlin(lastRaw)
                val localRet = inspector.topLevelFnReturnSynTypes[lastRaw] ?: inspector.topLevelFnReturnSynTypes[ktFn]
                if (localRet != null) {
                    val uRet = unwrapSynType(localRet) as? SynType.Path
                    if (uRet?.path?.lastIdentText() == "Option") return true
                } else if (headerContext.externalCrateNullableReturnFns.isNotEmpty()) {
                    val importedPkg =
                        emitter.importedSimpleNameToPkg[ktFn]
                            ?: scopeBuilder
                                .resolveModuleBinding(ktFn)
                                ?.takeIf { !it.isModuleImport }
                                ?.importedPath
                                ?.substringBeforeLast('.', missingDelimiterValue = "")
                                ?.takeIf { it.isNotEmpty() }
                    if (importedPkg != null && "$importedPkg.$ktFn" in headerContext.externalCrateNullableReturnFns) {
                        return true
                    }
                    if (segs.size == 1 &&
                        headerContext.externalCrateSymbolPackages.values.any { symMap ->
                            symMap[ktFn].orEmpty().any { pkg -> "$pkg.$ktFn" in headerContext.externalCrateNullableReturnFns }
                        }
                    ) {
                        return true
                    }
                }
            }
        }
        val inferred = emitter.inferExprRenderedType(expr, selfTypeName)?.trim()
        if (inferred != null) {
            if (rustResultTypeArguments(inferred) != null || inferred.startsWith("Result<") || inferred.startsWith("RustResult<")) {
                return false
            }
            if (inferred.endsWith("?") && rawPointerPointeeType(inferred) == null) return true
        }
        if (renderedReceiver in emitter.currentNullableLocals || renderedReceiver.contains("?.let(")) return true
        val (ownerType, fieldName) = emitter.extractOwnerAndFieldName(expr, selfTypeName) ?: (null to null)
        if (ownerType != null && fieldName != null && fieldName in inspector.nullableFieldsByType[ownerType].orEmpty()) {
            return true
        }
        val fieldExpr = core as? Expr.Field
        val namedField = (fieldExpr?.member as? Member.Named)?.ident?.toString()?.let(::rustFieldIdentToKotlin)
        if (fieldExpr != null && namedField != null && headerContext.crateNullableStructFields.isNotEmpty()) {
            val rawBaseTy = emitter.inferExprRenderedType(fieldExpr.base, selfTypeName)
            val baseTy =
                (mutableReferencePointeeType(rawBaseTy) ?: mutablePlaceValueType(rawBaseTy) ?: rawBaseTy)
                    ?.removeSuffix("?")
                    ?.trim()
            val baseSimple = baseTy?.simpleKotlinTypeName()
            if (baseSimple != null &&
                (
                    "$baseSimple.$namedField" in headerContext.crateNullableStructFields ||
                        emitter.scopedAbiKeysForRenderedType(baseTy).any { "$it.$namedField" in headerContext.crateNullableStructFields }
                )
            ) {
                return true
            }
        }
        return false
    }

    fun inferRenderedType(expr: Expr): String? =
        when (expr) {
            is Expr.Paren -> emitter.inferExprRenderedType(expr.expr, selfTypeName)
            is Expr.Group -> emitter.inferExprRenderedType(expr.expr, selfTypeName)
            is Expr.Reference -> inferReferenceType(expr)
            is Expr.RawAddr ->
                if (headerContext.rawAbiMode) {
                    "Long"
                } else {
                    emitter.inferExprRenderedType(expr.expr, selfTypeName)?.let { pointee ->
                        registerCorePtrType(isMut = expr.mutability is PointerMutability.Mut, pointee = pointee)
                    }
                }
            is Expr.Await -> emitter.inferExprRenderedType(expr.base, selfTypeName)
            is Expr.Try -> inferTryType(expr)
            is Expr.Cast -> emitter.renderType(expr.ty, selfTypeName)
            is Expr.Struct -> {
                val baseName =
                    when (val lastSeg = expr.path.lastIdentText()) {
                        null -> null
                        "Self" -> selfTypeName?.headKotlinTypePath()
                        // `signature::RsaPublicKeyComponents { … }` is a `PublicKeyComponents` where the module imports it by another name.
                        else ->
                            expr.path
                                .cleanIdentStrings()
                                .takeIf { it.size > 1 }
                                ?.let { emitter.resolveCrossModulePathTarget(it, inTypePosition = true) }
                                ?.takeIf { it.second.isEmpty() }
                                ?.first
                                ?.simpleKotlinTypeName()
                                ?: rustTypeIdentToKotlin(lastSeg)
                    }
                if (baseName == null) {
                    null
                } else {
                    val explicitArgs =
                        (
                            expr.path.segments
                                .last()
                                ?.arguments as? PathArguments.AngleBracketed
                        )?.args
                            ?.toList()
                            ?.filterIsInstance<GenericArgument.TypeArg>()
                            ?.map { emitter.renderType(it.type, selfTypeName).trim() }
                            .orEmpty()
                    if (explicitArgs.isNotEmpty()) {
                        "$baseName<${explicitArgs.joinToString(", ")}>"
                    } else {
                        val structDecl =
                            emitter.file.findStructByKotlinName(baseName)
                                ?: TranslationSession.sharedModuleFile?.findStructByKotlinName(baseName)
                        val structTps =
                            structDecl
                                ?.generics
                                ?.params
                                ?.toList()
                                ?.filterIsInstance<GenericParam.TypeParam>()
                                ?.map { it.ident.cleanIdent() }
                                .orEmpty()
                        val namedFields =
                            (structDecl?.fields as? Fields.Named)
                                ?.fields
                                ?.named
                                ?.toList()
                                .orEmpty()
                        if (structTps.isNotEmpty() && namedFields.isNotEmpty()) {
                            val inferredArgs =
                                structTps.map { tpRaw ->
                                    val matchingField =
                                        namedFields.firstOrNull { f ->
                                            unwrapSynType(f.ty).unqualifiedPath()?.singleSegment()?.cleanIdent() == tpRaw
                                        }
                                    val fName = matchingField?.ident?.cleanIdent()
                                    val fExpr =
                                        if (fName != null) {
                                            expr.fields
                                                .toList()
                                                .firstOrNull { fv ->
                                                    (fv.member as? Member.Named)?.ident?.cleanIdent() == fName
                                                }?.expr
                                        } else {
                                            null
                                        }
                                    fExpr
                                        ?.let { emitter.inferExprRenderedType(it, selfTypeName)?.removeSuffix("?")?.trim() }
                                        ?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Nothing", "Unit", "*") }
                                }
                            if (inferredArgs.all { it != null }) {
                                "$baseName<${inferredArgs.filterNotNull().joinToString(", ")}>"
                            } else {
                                baseName
                            }
                        } else {
                            baseName
                        }
                    }
                }
            }
            is Expr.Path -> inferPathType(expr)
            is Expr.Unary -> inferUnaryType(expr)
            is Expr.Field -> {
                val (ownerTy, fieldName) = emitter.extractOwnerAndFieldName(expr, selfTypeName) ?: (null to null)
                val escapingSpec = ownerTy?.let { emitter.escapingUnsafeCellFieldsForStruct(it)[fieldName] }
                if (escapingSpec != null) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.AddressableLocal")
                    return "AddressableLocal<${escapingSpec.innerRenderedType}>"
                }
                return inferFieldType(expr)
            }
            is Expr.Index ->
                if (expr.index is Expr.Range) {
                    val baseTy = emitter.inferExprRenderedType(expr.expr, selfTypeName)
                    val cleanBase = baseTy?.removeSuffix("?")?.trim()
                    val baseParsed = cleanBase?.asKotlinRenderedType()
                    when {
                        baseParsed?.simpleName == "Vec" && baseParsed.typeArgs.isNotEmpty() ->
                            "List<${baseParsed.typeArgs[0].trim()}>"
                        cleanBase != null && emitter.isRenderedRustOwnedString(cleanBase) -> "String"
                        else -> baseTy
                    }
                } else {
                    emitter.inferExprRenderedType(expr.expr, selfTypeName)?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }
                }
            is Expr.Call -> inferCallType(expr)
            is Expr.MethodCall -> inferMethodCallType(expr)
            is Expr.Macro ->
                when (val macName = expr.mac.path.lastCleanIdent()) {
                    "format" ->
                        if ("format" !in emitter.macroDefs) {
                            emitter.bindOrQualifyResolvedCrossSymbol(headerContext.ownedRustStringPath())
                        } else {
                            null
                        }
                    "format_args" ->
                        if ("format_args" !in emitter.macroDefs) "String" else null
                    "addr_of", "addr_of_mut" ->
                        if (headerContext.rawAbiMode) {
                            "Long"
                        } else {
                            val innerExpr =
                                (
                                    SynAstFragmentParser
                                        .parseNormalizedBlockStmts(expr.mac.tokens.clone())
                                        ?.singleOrNull() as? Stmt.ExprStmt
                                )?.expr
                            innerExpr
                                ?.let { emitter.inferExprRenderedType(it, selfTypeName)?.removeSuffix("?")?.trim() }
                                ?.let { pointee -> registerCorePtrType(isMut = macName == "addr_of_mut", pointee = pointee) }
                        }
                    else -> null
                }
            is Expr.BlockExpr -> inferBlockTailType(expr.block.stmts)
            is Expr.Unsafe -> inferBlockTailType(expr.block.stmts)
            is Expr.Const -> inferBlockTailType(expr.block.stmts)
            is Expr.If ->
                emitter.inferJointIfBranchResultType(expr, selfTypeName)
                    ?: run {
                        val cond = emitter.unwrapParenOrGroupExpr(expr.cond)
                        if (cond is Expr.Let) {
                            val prevTyped = emitter.currentTypedLocals
                            try {
                                emitter.recordOptionLetPatternLocalTypes(cond.pat, cond.expr, selfTypeName)
                                inferBlockTailType(expr.thenBranch.stmts)
                            } finally {
                                emitter.currentTypedLocals = prevTyped
                            }
                        } else {
                            inferBlockTailType(expr.thenBranch.stmts)
                        }
                    }
            is Expr.Match -> inferMatchResultType(expr)
            is Expr.Loop ->
                inferLoopBreakValueType(
                    expr.body,
                    expr.label
                        ?.name
                        ?.ident
                        ?.toString()
                        ?.removePrefix("r#"),
                )
            is Expr.Repeat -> {
                val elemTy = emitter.inferExplicitArrayElementRenderedType(expr.expr, selfTypeName)
                if (!emitter.headerContext.rawAbiMode) {
                    elemTy?.let { "RustArray<$it>" }
                } else {
                    emitter.primitiveArrayTypeForElementRenderedType(elemTy) ?: elemTy?.let { "List<$it>" }
                }
            }
            is Expr.Lit ->
                when (expr.lit) {
                    is Lit.Str -> "String"
                    is Lit.ByteStr -> if (emitter.headerContext.rawAbiMode) "UByteArray" else "SliceRef<UByte>"
                    is Lit.Bool -> "Boolean"
                    else -> null
                }
            is Expr.Tuple -> inferTupleType(expr)
            is Expr.Closure -> inferClosureType(expr)
            is Expr.Array -> {
                val elemList = expr.elems.toList()
                val elemTy =
                    emitter.inferUnifiedResultSiblingElementType(elemList, selfTypeName)
                        ?: elemList.firstNotNullOfOrNull { emitter.inferExplicitArrayElementRenderedType(it, selfTypeName) }
                if (!emitter.headerContext.rawAbiMode) {
                    elemTy?.let { "RustArray<$it>" }
                } else {
                    emitter.primitiveArrayTypeForElementRenderedType(elemTy) ?: elemTy?.let { "List<$it>" }
                }
            }
            is Expr.Range ->
                if (expr.start != null && expr.end != null) {
                    val bounds = listOfNotNull(expr.start, expr.end)
                    val boundKind =
                        bounds.firstNotNullOfOrNull { inferNumericKind(it) }
                            ?: bounds.firstNotNullOfOrNull { emitter.inferredRenderedType(it, selfTypeName)?.let(emitter::resolveNumericKind) }
                    when (boundKind?.inRust(emitter.activeCfgProfile)) {
                        NumericKind.USIZE -> "UsizeRange"
                        NumericKind.ISIZE -> "IsizeRange"
                        NumericKind.I64 -> "LongRange"
                        NumericKind.U32 -> "UIntRange"
                        NumericKind.U64 -> "ULongRange"
                        else -> "IntRange"
                    }
                } else {
                    null
                }
            else -> null
        }

    private fun inferReferenceType(expr: Expr.Reference): String? {
        emitter.borrowedIteratorType(expr, selfTypeName)?.let { return it }
        if (expr.mutability != null && !headerContext.rawAbiMode) {
            val place = emitter.unwrapParenOrGroupExpr(expr.expr) as? Expr.Unary
            if (place?.op is UnOp.Deref) {
                val pointerType = emitter.inferExprRenderedType(place.expr, selfTypeName)
                if (mutableReferencePointeeType(pointerType) != null) return pointerType
                val pointee = rawPointerPointeeType(pointerType)
                if (pointee != null && !emitter.readsRawPointerBorrowAsValue()) {
                    val pointeeLayout = emitter.resolveRawPointerPointeeLayout(place.expr, selfTypeName)
                    if (pointeeLayout.startsWith("NativeHandleTypeLayout<") &&
                        pointee.isNotEmpty() &&
                        pointee != "*" &&
                        pointee != "Any?" &&
                        emitter.resolveNumericKind(pointee) == null
                    ) {
                        return pointee
                    }
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ptr.MutRef")
                    return "MutRef<$pointee>"
                }
            }
        }
        if (expr.mutability != null && !headerContext.rawAbiMode) {
            val slice = emitter.unwrapParenOrGroupExpr(expr.expr) as? Expr.Index
            if (slice != null && emitter.unwrapParenOrGroupExpr(slice.index) is Expr.Range) {
                liveArrayViewType(emitter.inferExprRenderedType(slice.expr, selfTypeName)?.trim())?.let { return it }
            }
        }
        val innerSynType = emitter.sourceInitializerType(expr.expr)
        val innerRendered =
            emitter.inferExprRenderedType(expr.expr, selfTypeName) ?: innerSynType?.let { emitter.renderType(it, selfTypeName) }
        return innerRendered?.let { rendered ->
            val local = emitter.extractSingleSegmentLocalKotlinName(expr.expr)
            val isAddrMut =
                expr.mutability != null &&
                    !headerContext.rawAbiMode &&
                    (
                        (local != null && local in emitter.currentAddressableLocals) ||
                            (local == null && innerSynType != null && emitter.shouldUseAddressBackedMutableReference(innerSynType, selfTypeName))
                    )
            if (isAddrMut) {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ptr.MutRef")
                "MutRef<$rendered>"
            } else {
                rendered
            }
        }
    }

    private fun inferTryType(expr: Expr.Try): String? {
        val inner = emitter.unwrapParenOrGroupExpr(expr.expr)
        if (inner is Expr.MethodCall &&
            inner.method.toString().removePrefix("r#") == "parse" &&
            inner.args.isEmpty() &&
            inner.turbofish?.args?.size == 1
        ) {
            return inner.firstTurbofishTypeArg()?.let { emitter.renderType(it, selfTypeName) }
        }
        val innerTy = emitter.inferExprRenderedType(expr.expr, selfTypeName)?.trim() ?: return null
        return rustResultOkPayloadType(innerTy)
            ?: taggedOptionPayloadType(innerTy)
            ?: if (innerTy.endsWith("?")) innerTy.removeSuffix("?").trim() else null
    }

    private fun inferPathType(expr: Expr.Path): String? {
        emitter.resolvePrimitiveAssociatedConstKind(expr.path, expr.qself, selfTypeName)?.let { return emitter.numericKindToPureTypeName(it) }
        val segs = expr.path.segments.toList()
        if (!emitter.hasDeclaredOptionEnum() && !inspector.hasLocalNoneVariant && expr.qself == null && isStdlibOptionNoneExpr(expr, false)) {
            val explicitInner = emitter.explicitOptionTurbofishInnerType(expr.path, selfTypeName)
            if (explicitInner != null) {
                return if (emitter.requiresTaggedOptionForInnerType(explicitInner)) {
                    "${emitter.peekSourceOptionName()}<$explicitInner>"
                } else {
                    "$explicitInner?"
                }
            }
        }
        if (hasOnlyIgnoredPathPrefixes(expr)) {
            val raw = segs.last().cleanIdent()
            if (raw == "self" && segs.size == 1) return selfTypeName
            val ktConst = inspector.declaredConstNames[raw]
            val constTy = ktConst?.let { inspector.declaredConstTypes[it] }
            if (constTy != null) return emitter.renderType(constTy, selfTypeName)
            if (segs.size == 1) {
                val ktLocal =
                    scopeBuilder.resolveLocalKotlinName(raw)
                        ?: if (emitter.isScreamingSnakeIdent(raw)) null else rustValueIdentToKotlin(raw)
                ktLocal?.let { emitter.currentTypedLocals[it] }?.let { return it }
                val localFn =
                    emitter.activeLocalBlockItems
                        .filterIsInstance<Item.Fn>()
                        .lastOrNull { !itemHasDocOnlyCfg(it) && it.sig.cleanFnName() == raw }
                if (localFn != null) {
                    val fnInputs =
                        localFn.sig.inputs
                            .toList()
                            .filterIsInstance<FnArg.Typed>()
                            .joinToString(", ") { emitter.renderType(it.patType.ty, selfTypeName) }
                    val fnOut = extractReturnSynType(localFn.sig.output)?.let { emitter.renderType(it, selfTypeName) } ?: "Unit"
                    return "($fnInputs) -> $fnOut"
                }
                val ktConstKey = KotlinNamingPolicy.Default.toConstIdentifier(raw)
                val crateConstTy =
                    if (emitter.isScreamingSnakeIdent(raw)) {
                        emitter.scopedAbiKeysForRenderedType(ktConstKey).firstNotNullOfOrNull { headerContext.crateFnReturnTypes[it] }
                            ?: emitter.resolveBestSubpackageForSymbol(ktConstKey)?.let { sub ->
                                val k = if (sub.isEmpty()) ktConstKey else "$sub.$ktConstKey"
                                headerContext.crateFnReturnTypes[k]
                            }
                            ?: headerContext.crateFnReturnTypes[ktConstKey]
                    } else {
                        null
                    }
                if (!crateConstTy.isNullOrEmpty()) return crateConstTy
                return when {
                    raw in inspector.unitStructNames -> raw
                    isInCoreOrRustLangScope() -> emitter.resolveStdlibUnitStructValueExpr(listOf(raw))?.removeSuffix("()")
                    else -> null
                }
            }
            return null
        }
        if (segs.isNotEmpty()) {
            val lastConstRaw = segs.last().cleanIdent()
            if (lastConstRaw !in SIZED_TYPE_PROPERTY_NAMES && emitter.isScreamingSnakeIdent(lastConstRaw)) {
                val traitHint =
                    expr.qself?.let { qs ->
                        if (qs.position > 0) segs.getOrNull(qs.position - 1)?.cleanIdent() else null
                    }
                emitter.findBlanketTraitConstSpec(traitHint, lastConstRaw)?.let { spec ->
                    return emitter.renderType(spec.implConst.ty, selfTypeName)
                }
            }
        }
        if (expr.qself == null && segs.size >= 2) {
            val penultRaw = segs[segs.lastIndex - 1].cleanIdent()
            val lastRaw = segs.last().cleanIdent()
            val ownerSimple = if (penultRaw == "Self") selfTypeName?.headKotlinTypePath() else rustTypeIdentToKotlin(penultRaw)
            if (ownerSimple != null) {
                val implConstTy =
                    inspector.implConstTypesByOwner[ownerSimple to lastRaw]
                        ?: inspector.implConstTypesByOwner[ownerSimple to rustConstIdentToKotlin(lastRaw)]
                if (implConstTy != null) {
                    return emitter.renderType(implConstTy, ownerSimple)
                }
            }
            val witnessParam = ownerSimple?.let { emitter.currentTypeParamWitnessCalls[it to lastRaw] }
            if (witnessParam != null) {
                emitter.currentTypedLocals[witnessParam]?.let { return it }
            }
            if (penultRaw == "char" && lastRaw in setOf("MAX", "MIN", "REPLACEMENT_CHARACTER")) {
                return if (headerContext.scalarChar) "RustChar" else "Char"
            }
            val penultTypeArgs =
                (segs[segs.lastIndex - 1].arguments as? PathArguments.AngleBracketed)
                    ?.args
                    ?.toList()
                    ?.filterIsInstance<GenericArgument.TypeArg>()
                    ?.map { emitter.renderType(it.type, selfTypeName) }
                    .orEmpty()
            val ownerKt =
                when {
                    penultRaw == "Self" -> selfTypeName?.headKotlinTypePath()
                    penultRaw.isNotEmpty() && penultRaw.first().isUpperCase() -> rustTypeIdentToKotlin(penultRaw)
                    else -> null
                }
            if (ownerKt != null && lastRaw.firstOrNull()?.isUpperCase() == true) {
                val canonicalOwner = emitter.resolveTypeAliasOwnerName(ownerKt)
                val variantKt = rustTypeIdentToKotlin(lastRaw)
                val isKnownVariant =
                    inspector.enumVariantsByOwner[ownerKt]?.contains(variantKt) == true ||
                        inspector.enumVariantsByOwner[canonicalOwner]?.contains(variantKt) == true ||
                        emitter.scopedAbiKeysForRenderedType(ownerKt).any {
                            "$it.$variantKt" in headerContext.crateEnumVariantTypeArity
                        } ||
                        (
                            lastRaw.any { it.isLowerCase() } &&
                                (
                                    ownerKt in headerContext.crateSymbolSubpackages ||
                                        canonicalOwner in headerContext.crateSymbolSubpackages ||
                                        headerContext.externalCrateSymbolPackages.values.any { ownerKt in it || canonicalOwner in it }
                                )
                        )
                if (isKnownVariant) {
                    return if (penultTypeArgs.isNotEmpty()) "$ownerKt<${penultTypeArgs.joinToString(", ")}>" else ownerKt
                }
            }
        }
        return if (expr.qself == null && isInCoreOrRustLangScope()) {
            emitter.resolveStdlibUnitStructValueExpr(segs.map { it.cleanIdent() })?.removeSuffix("()")
        } else {
            null
        }
    }

    private fun inferUnaryType(expr: Expr.Unary): String? =
        when (expr.op) {
            is UnOp.Deref -> {
                val innerTy = emitter.inferExprRenderedType(expr.expr, selfTypeName)
                val cleanInner = innerTy?.removeSuffix("?")?.trim()
                val boxInner =
                    if (cleanInner != null &&
                        "Box" !in inspector.declaredTypeNames &&
                        cleanInner.headKotlinTypePath().simpleKotlinTypeName() == "Box"
                    ) {
                        cleanInner
                            .asKotlinRenderedType()
                            ?.takeIf { it.simpleName == "Box" }
                            ?.typeArgs
                            ?.firstOrNull()
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() && it != "*" }
                    } else {
                        null
                    }
                boxInner
                    ?: rawPointerPointeeType(innerTy)
                    ?: mutableReferencePointeeType(innerTy)
                    ?: mutablePlaceValueType(innerTy)
                    ?: refCellGuardPointeeType(innerTy)
                    ?: emitter.borrowedPlaceLocalName(expr.expr)?.let { emitter.currentTypedLocals[it] }
                    ?: run {
                        val unwrappedInner = emitter.unwrapParenOrGroupExpr(expr.expr)
                        if (unwrappedInner is Expr.Unary && unwrappedInner.op is UnOp.Deref && innerTy != null) {
                            val firstHop = emitter.resolveDirectDerefTarget(innerTy.removeSuffix("?").trim())
                            if (!emitter.isRustReferenceValueExpr(unwrappedInner.expr, selfTypeName) && firstHop != null) {
                                emitter.resolveDirectDerefTarget(firstHop) ?: firstHop
                            } else {
                                firstHop
                            }
                        } else {
                            null
                        }
                    }
                    ?: innerTy
            }
            is UnOp.Neg -> emitter.inferExprRenderedType(expr.expr, selfTypeName)
            is UnOp.NotOp ->
                if (emitter.isKnownIntegerBitmaskExpr(expr.expr) || inferNumericKind(expr.expr)?.isIntegerNumericKind() == true) {
                    emitter.inferExprRenderedType(expr.expr, selfTypeName)
                } else {
                    "Boolean"
                }
        }

    private fun inferFieldType(expr: Expr.Field): String? {
        if (expr.member is Member.Unnamed) {
            val tupleFieldTy = emitter.resolveUnnamedTupleFieldSynType(expr.base, (expr.member as Member.Unnamed).index.index.toInt())
            if (tupleFieldTy != null) return emitter.renderType(tupleFieldTy, selfTypeName)
        }
        val baseReferenceTy = emitter.inferExprRenderedType(expr.base, selfTypeName) ?: return null
        val baseCarrier =
            mutableReferencePointeeType(baseReferenceTy)
                ?: mutablePlaceValueType(baseReferenceTy)
                ?: refCellGuardPointeeType(baseReferenceTy)
                ?: emitter.stdlibDerefGuardTargetType(baseReferenceTy)
                ?: baseReferenceTy
        val baseTy =
            (emitter.rustManuallyDropPayload(baseCarrier) ?: baseCarrier)
                .removeSuffix("?")
                .let(emitter::expandAliasedType)
        val rawOwnerKt = baseTy.simpleKotlinTypeName()
        if (rawOwnerKt.isEmpty()) return null
        val aliasedOwnerKt = inspector.typeAliasTargets[rawOwnerKt]?.let { emitter.renderType(it, null).simpleKotlinTypeName() }
        val ownerKt = aliasedOwnerKt?.takeIf { it.isNotEmpty() && it in inspector.structFieldSynTypesByType } ?: rawOwnerKt
        return when (val member = expr.member) {
            is Member.Named -> {
                val fieldKt = rustFieldIdentToKotlin(member.ident.toString())
                if (ownerKt in setOf("Range", "RangeInclusive", "RangeFrom", "RangeTo", "RangeToInclusive") &&
                    fieldKt in setOf("start", "end", "last")
                ) {
                    baseTy
                        .asKotlinRenderedType()
                        ?.singleTypeArg
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { return it }
                }
                val localStructDecl =
                    if (ownerKt !in inspector.structFieldSynTypesByType) {
                        emitter.activeLocalBlockItems
                            .filterIsInstance<Item.Struct>()
                            .firstOrNull { !itemHasDocOnlyCfg(it) && rustTypeIdentToKotlin(it.ident.toString()) == ownerKt }
                    } else {
                        null
                    }
                val localFieldSyn =
                    (localStructDecl?.fields as? Fields.Named)
                        ?.fields
                        ?.named
                        ?.toList()
                        ?.firstOrNull { f -> f.ident?.let { rustFieldIdentToKotlin(it.toString()) == fieldKt } == true }
                        ?.ty
                val crateFieldSyn =
                    if (localFieldSyn == null && inspector.structFieldSynTypesByType[ownerKt]?.get(fieldKt) == null) {
                        emitter.scopedAbiKeysForRenderedType(baseTy).firstNotNullOfOrNull { scopedKey ->
                            CrateFnAstRegistry.lookupStructFieldSynType(headerContext.crateFnAstRegistryKey, scopedKey, fieldKt)
                        } ?: CrateFnAstRegistry.lookupStructFieldSynType(headerContext.crateFnAstRegistryKey, ownerKt, fieldKt)
                    } else {
                        null
                    }
                (inspector.structFieldSynTypesByType[ownerKt]?.get(fieldKt) ?: localFieldSyn ?: crateFieldSyn)?.let { fieldSyn ->
                    val structDecl =
                        localStructDecl
                            ?: emitter.file.findStructByKotlinName(ownerKt)
                            ?: TranslationSession.sharedModuleFile?.findStructByKotlinName(ownerKt)
                    val unionDecl =
                        if (structDecl == null) {
                            emitter.file.findUnionByKotlinName(ownerKt)
                                ?: TranslationSession.sharedModuleFile?.findUnionByKotlinName(ownerKt)
                        } else {
                            null
                        }
                    val isReprC =
                        (structDecl?.attrs ?: unionDecl?.attrs)?.let { StructLayoutComputer.parseStructRepr(it).isReprC } == true
                    val rawRendered =
                        (if (isReprC) emitter.renderReprCFieldFnPtrTypeOrNull(fieldSyn) else null)
                            ?: emitter.renderType(fieldSyn, ownerKt)
                    val isNonFinalUnion =
                        !headerContext.finalClasses &&
                            !headerContext.rawAbiMode &&
                            (unionDecl != null || ownerKt in inspector.unionTypeNames)
                    fun withUnionFieldNullability(rendered: String): String =
                        if (isNonFinalUnion && !rendered.endsWith("?")) "$rendered?" else rendered
                    val parsedBase = baseTy.asKotlinRenderedType()
                    val structGenerics =
                        structDecl?.generics
                            ?: emitter.scopedAbiKeysForRenderedType(baseTy).firstNotNullOfOrNull { scopedKey ->
                                CrateFnAstRegistry.lookupStructGenerics(headerContext.crateFnAstRegistryKey, scopedKey)
                            } ?: CrateFnAstRegistry.lookupStructGenerics(headerContext.crateFnAstRegistryKey, ownerKt)
                    val formalStructTps =
                        structGenerics
                            ?.params
                            ?.toList()
                            .orEmpty()
                            .filterIsInstance<GenericParam.TypeParam>()
                            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                    if (parsedBase != null &&
                        formalStructTps.isNotEmpty() &&
                        parsedBase.typeArgs.size == formalStructTps.size
                    ) {
                        val subst =
                            buildMap {
                                for ((formal, actual) in formalStructTps.zip(parsedBase.typeArgs)) {
                                    val cleanActual = actual.trim()
                                    if (formal != cleanActual && cleanActual.isNotEmpty() && cleanActual != "*") {
                                        put(formal, cleanActual)
                                    }
                                }
                            }
                        if (subst.isNotEmpty()) {
                            return withUnionFieldNullability(substituteTypeParamsLexical(rawRendered, subst))
                        }
                    }
                    return withUnionFieldNullability(rawRendered)
                }
                lookupScopedCrateFieldType(baseTy, ownerKt, fieldKt)
                    ?: if (aliasedOwnerKt != null && aliasedOwnerKt != rawOwnerKt) {
                        lookupScopedCrateFieldType(aliasedOwnerKt, aliasedOwnerKt, fieldKt)
                    } else {
                        null
                    }
            }
            is Member.Unnamed -> {
                val idx = member.index.index.toInt()
                if (ownerKt == "Pair" || ownerKt == "Triple") {
                    val tupleArgs = baseTy.asKotlinRenderedType()?.typeArgs
                    tupleArgs?.getOrNull(idx)?.let { return it }
                }
                if (idx == 0 && ownerKt in setOf("Wrapping", "Saturating") && ownerKt !in inspector.declaredTypeNames) {
                    baseTy.asKotlinRenderedType()?.singleTypeArg?.let { return it.trim() }
                }
                fun substituteUnnamedTupleFieldArgs(rawRendered: String): String {
                    val actualArgs = baseTy.asKotlinRenderedType()?.typeArgs.orEmpty()
                    if (actualArgs.isEmpty()) return rawRendered
                    val structGenerics =
                        emitter.file.findStructByKotlinName(ownerKt)?.generics
                            ?: emitter.scopedAbiKeysForRenderedType(baseTy).firstNotNullOfOrNull { scopedKey ->
                                CrateFnAstRegistry.lookupStructGenerics(headerContext.crateFnAstRegistryKey, scopedKey)
                            } ?: CrateFnAstRegistry.lookupStructGenerics(headerContext.crateFnAstRegistryKey, ownerKt)
                    val formalParams =
                        structGenerics
                            ?.params
                            ?.toList()
                            .orEmpty()
                            .filterIsInstance<GenericParam.TypeParam>()
                            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                    if (formalParams.isEmpty()) return rawRendered
                    val subst =
                        buildMap {
                            formalParams.zip(actualArgs).forEach { (formal, actual) ->
                                val cleanActual = actual.trim()
                                if (formal != cleanActual && cleanActual.isNotEmpty() && cleanActual != "*") {
                                    put(formal, cleanActual)
                                }
                            }
                        }
                    return if (subst.isNotEmpty()) substituteTypeParamsLexical(rawRendered, subst) else rawRendered
                }
                val arity = inspector.tupleStructArityByType[ownerKt]
                val primaryField = if (arity != null) tupleFieldPropertyName(idx, arity) else emitter.tupleAccessMemberName(expr.base, idx, selfTypeName)
                inspector.structFieldSynTypesByType[ownerKt]?.get(primaryField)?.let {
                    return substituteUnnamedTupleFieldArgs(emitter.renderType(it, ownerKt))
                }
                val localTupleStruct =
                    emitter.activeLocalBlockItems
                        .filterIsInstance<Item.Struct>()
                        .firstOrNull { !itemHasDocOnlyCfg(it) && rustTypeIdentToKotlin(it.ident.toString()) == ownerKt }
                (localTupleStruct?.fields as? Fields.Unnamed)
                    ?.fields
                    ?.unnamed
                    ?.toList()
                    ?.getOrNull(idx)
                    ?.ty
                    ?.let { return substituteUnnamedTupleFieldArgs(emitter.renderType(it, ownerKt)) }
                if (idx == 0 && primaryField != "value") {
                    inspector.structFieldSynTypesByType[ownerKt]?.get("value")?.let {
                        return substituteUnnamedTupleFieldArgs(emitter.renderType(it, ownerKt))
                    }
                    inspector.structFieldSynTypesByType[ownerKt]?.get("field0")?.let {
                        return substituteUnnamedTupleFieldArgs(emitter.renderType(it, ownerKt))
                    }
                }
                val candidateFields = if (idx == 0 && primaryField != "value") listOf(primaryField, "value") else listOf(primaryField)
                val rawFieldTy =
                    candidateFields.firstNotNullOfOrNull { fName -> lookupScopedCrateFieldType(baseTy, ownerKt, fName) }
                        ?: return null
                val actualArgs = baseTy.asKotlinRenderedType()?.typeArgs.orEmpty()
                if (actualArgs.isNotEmpty()) {
                    val bestSub = emitter.resolveBestSubpackageForSymbol(ownerKt)
                    val lookupKeys =
                        (
                            emitter.scopedAbiKeysForRenderedType(ownerKt) +
                                listOfNotNull(bestSub?.let { if (it.isEmpty()) ownerKt else "$it.$ownerKt" }, ownerKt)
                        ).distinct()
                    val structGen =
                        lookupKeys.firstNotNullOfOrNull { k ->
                            CrateFnAstRegistry.lookupStructGenerics(headerContext.crateFnAstRegistryKey, k)
                        }
                    val formalTps = structGen?.kotlinTypeParamNames().orEmpty()
                    if (formalTps.size == actualArgs.size) {
                        val subst = formalTps.zip(actualArgs.map(String::trim)).toMap()
                        return substituteTypeParamsLexical(rawFieldTy, subst)
                    }
                    if (actualArgs.size == 1 && rawFieldTy.length == 1 && rawFieldTy[0] in 'A'..'Z') {
                        return actualArgs[0].trim()
                    }
                }
                rawFieldTy
            }
        }
    }

    private fun lookupScopedCrateFieldType(
        scopedType: String,
        fallbackOwner: String,
        fieldName: String,
    ): String? =
        emitter.scopedAbiKeysForRenderedType(scopedType).firstNotNullOfOrNull { key ->
            headerContext.crateStructFieldTypes["$key.$fieldName"]
                ?: headerContext.externalCrateStructFieldTypes["$key.$fieldName"]
        } ?: headerContext.crateStructFieldTypes["$fallbackOwner.$fieldName"]
            ?: headerContext.externalCrateStructFieldTypes["$fallbackOwner.$fieldName"]

    private fun inferCallType(expr: Expr.Call): String? {
        emitter.isStdlibOptionSomeCallExpr(expr)?.let { someCall ->
            val arg0 = someCall.args[0]
            val callPath = (emitter.unwrapParenOrGroupExpr(someCall.func) as? Expr.Path)?.takeIf { it.qself == null }?.path
            val explicitInner = callPath?.let { emitter.explicitOptionTurbofishInnerType(it, selfTypeName) }
            val expectedPayload = explicitInner ?: taggedOptionPayloadType(emitter.currentExpectedParseTargetType)
            val inferredArgTy =
                explicitInner
                    ?: emitter.inferExprRenderedType(arg0, selfTypeName)?.trim()
                    ?: inferNumericKind(arg0)?.let(emitter::numericKindToPureTypeName)
                    ?: when ((emitter.unwrapParenOrGroupExpr(arg0) as? Expr.Lit)?.lit) {
                        is Lit.Int -> "Int"
                        is Lit.Float -> "Double"
                        is Lit.Bool -> "Boolean"
                        is Lit.Str -> "String"
                        is Lit.Char -> "Char"
                        else -> null
                    }
            if (emitter.shouldRenderTaggedOptionSome(someCall, arg0, selfTypeName)) {
                val payload = expectedPayload ?: inferredArgTy ?: "Any?"
                return "${emitter.peekSourceOptionName()}<$payload>"
            }
            if (inferredArgTy != null) {
                return if (emitter.isAlreadyNullableRenderedType(inferredArgTy)) inferredArgTy else "$inferredArgTy?"
            }
        }
        emitter.resolvePrimitiveFromBytesSpec(expr)?.let { return it.second }
        run {
            val fnPath = (emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path)?.takeIf { it.qself == null }
            val rawSegs = fnPath?.path?.cleanIdentStrings().orEmpty()
            if (rawSegs.size >= 2 &&
                rawSegs[rawSegs.lastIndex - 1] == "Vec" &&
                rawSegs.last() == "from_iter" &&
                "Vec" !in inspector.declaredTypeNames
            ) {
                val iterArgTy =
                    expr.args
                        .toList()
                        .firstOrNull()
                        ?.let { emitter.inferExprRenderedType(it, selfTypeName) }
                        ?.removeSuffix("?")
                        ?.trim()
                val elemTy =
                    iterArgTy?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }
                        ?: iterArgTy?.takeIf { it in emitter.activeTypeParamNames }?.let { tp ->
                            emitter.currentTypeParamBoundTraitPaths[tp].orEmpty().firstNotNullOfOrNull { bp ->
                                (
                                    bp.segments
                                        .toList()
                                        .lastOrNull()
                                        ?.arguments as? PathArguments.AngleBracketed
                                )?.args
                                    ?.toList()
                                    ?.filterIsInstance<GenericArgument.AssocTypeArg>()
                                    ?.firstOrNull { it.assoc.ident.cleanIdent() == "Item" }
                                    ?.assoc
                                    ?.ty
                                    ?.let { emitter.renderType(it, selfTypeName).trim() }
                            }
                        }
                if (!elemTy.isNullOrEmpty()) return "Vec<$elemTy, Global>"
            }
            if (rawSegs.size >= 2 &&
                rawSegs[rawSegs.lastIndex - 1] == "Box" &&
                rawSegs.last() in setOf("new_uninit_in", "try_new_uninit_in") &&
                "Box" !in inspector.declaredTypeNames
            ) {
                val target =
                    (emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType)
                        ?.trim()
                        ?.let { raw -> rustResultOkPayloadType(raw) ?: raw }
                val parsedBox = target?.asKotlinRenderedType()?.takeIf { it.simpleName == "Box" && it.typeArgs.size == 2 }
                if (parsedBox != null) {
                    val elemArg =
                        parsedBox.typeArgs[0]
                            .asKotlinRenderedType()
                            ?.takeIf { it.simpleName == "MaybeUninit" && it.typeArgs.size == 1 }
                            ?.typeArgs
                            ?.first()
                            ?: parsedBox.typeArgs[0]
                    val boxTy = "Box<MaybeUninit<$elemArg>, ${parsedBox.typeArgs[1]}>"
                    return if (rawSegs.last() == "try_new_uninit_in") "Result<$boxTy, AllocError>" else boxTy
                }
            }
            if (rawSegs.size >= 2 &&
                rawSegs[rawSegs.lastIndex - 1] == "Box" &&
                rawSegs.last() == "new" &&
                expr.args.size == 1 &&
                "Box" !in inspector.declaredTypeNames
            ) {
                emitter.inferExprRenderedType(expr.args[0], selfTypeName)?.let { return it }
            }
            if (rawSegs.size >= 2 &&
                rawSegs[rawSegs.lastIndex - 1] == "Box" &&
                rawSegs.last() == "into_raw" &&
                "Box" !in inspector.declaredTypeNames
            ) {
                val arg0 = expr.args.toList().firstOrNull()
                val arg0Ty = arg0?.let { emitter.inferExprRenderedType(it, selfTypeName)?.removeSuffix("?")?.trim() }
                val boxInner =
                    arg0Ty
                        ?.asKotlinRenderedType()
                        ?.takeIf { it.simpleName == "Box" }
                        ?.typeArgs
                        ?.firstOrNull()
                        ?.trim()
                        ?: arg0Ty
                if (!boxInner.isNullOrEmpty() && boxInner != "*") {
                    return registerCorePtrType(isMut = true, pointee = boxInner)
                }
                return "MutPtr"
            }
            if (rawSegs.size >= 2 &&
                rawSegs[rawSegs.lastIndex - 1] == "Box" &&
                rawSegs.last() == "into_non_null" &&
                "Box" !in inspector.declaredTypeNames
            ) {
                return "NonNull"
            }
            if (rawSegs.size >= 2 &&
                rawSegs[rawSegs.lastIndex - 1] == "Box" &&
                rawSegs.last() in setOf("from_raw", "from_non_null") &&
                "Box" !in inspector.declaredTypeNames
            ) {
                val penultExplicit =
                    fnPath
                        ?.path
                        ?.segments
                        ?.toList()
                        ?.dropLast(1)
                        ?.lastOrNull()
                        ?.arguments
                        ?.let { it as? PathArguments.AngleBracketed }
                        ?.args
                        ?.toList()
                        ?.filterIsInstance<GenericArgument.TypeArg>()
                        ?.firstOrNull()
                        ?.type
                        ?.takeUnless { it is SynType.Infer }
                        ?.let { emitter.renderType(it, selfTypeName).removeSuffix("?").trim() }
                val arg0 = expr.args.toList().firstOrNull()
                val pointeeTy =
                    penultExplicit
                        ?: arg0
                            ?.let { emitter.expressionTypes?.pointeeOf(it)?.element }
                            ?.let { emitter.renderType(it, selfTypeName).removeSuffix("?").trim() }
                        ?: arg0
                            ?.let { (emitter.sourceInitializerType(it) as? SynType.Ptr)?.elem }
                            ?.let { emitter.renderType(it, selfTypeName).removeSuffix("?").trim() }
                if (!pointeeTy.isNullOrEmpty() && pointeeTy !in setOf("Any", "Any?", "*", "Nothing")) {
                    return "Box<$pointeeTy, Global>"
                }
            }
            if (rawSegs.size >= 2 &&
                rawSegs[rawSegs.lastIndex - 1] in setOf("IoSlice", "IoSliceMut") &&
                rawSegs.last() == "new" &&
                rawSegs[rawSegs.lastIndex - 1] !in inspector.declaredTypeNames
            ) {
                return rawSegs[rawSegs.lastIndex - 1]
            }
        }
        if (isInCoreOrRustLangScope()) {
            val fnPath = (emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path)?.takeIf { it.qself == null }
            val rawSegs = fnPath?.path?.cleanIdentStrings().orEmpty()
            if (rawSegs.size >= 2) {
                val owner = rawSegs[rawSegs.lastIndex - 1]
                val method = rawSegs.last()
                val resolvedOwner = if (owner == "Self") selfTypeName?.simpleKotlinTypeName() else owner
                when {
                    resolvedOwner == "DropGuard" && method == "new" && expr.args.size == 2 && "DropGuard" !in inspector.declaredTypeNames -> {
                        val innerTy =
                            emitter
                                .inferExprRenderedType(expr.args.toList()[0], selfTypeName)
                                ?.removeSuffix("?")
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() }
                                ?: "*"
                        return "DropGuard<$innerTy, *>"
                    }
                    resolvedOwner == "Box" && method in setOf("from_raw", "from_non_null") && "Box" !in inspector.declaredTypeNames -> {
                        val penultExplicit =
                            fnPath
                                ?.path
                                ?.segments
                                ?.toList()
                                ?.let { segs -> segs.getOrNull(segs.lastIndex - 1) }
                                ?.let { seg ->
                                    (seg.arguments as? PathArguments.AngleBracketed)
                                        ?.args
                                        ?.toList()
                                        ?.filterIsInstance<GenericArgument.TypeArg>()
                                        ?.firstOrNull()
                                        ?.type
                                        ?.let { emitter.renderType(it, selfTypeName).trim() }
                                }
                        val lastExplicit =
                            fnPath
                                ?.path
                                ?.segments
                                ?.last()
                                ?.let { seg ->
                                    (seg.arguments as? PathArguments.AngleBracketed)
                                        ?.args
                                        ?.toList()
                                        ?.filterIsInstance<GenericArgument.TypeArg>()
                                        ?.firstOrNull()
                                        ?.type
                                        ?.let { emitter.renderType(it, selfTypeName).trim() }
                                }
                        val elemTy = penultExplicit ?: lastExplicit
                        if (!elemTy.isNullOrEmpty() && elemTy != "*") return "Box<$elemTy, Global>"
                    }
                    resolvedOwner == "MaybeUninit" && method in setOf("uninit", "zeroed", "new") -> {
                        val elemTy =
                            if (method == "new" && expr.args.size == 1) {
                                emitter.inferExprRenderedType(expr.args.toList()[0], selfTypeName)?.removeSuffix("?")?.trim()
                            } else {
                                null
                            } ?: emitter.resolveMaybeUninitElementRenderedType(expr, "MaybeUninit.$method", selfTypeName)
                        return "MaybeUninit<$elemTy>"
                    }
                    owner == "mem" && method == "take" && expr.args.size == 1 -> {
                        val arg0 = emitter.unwrapParenOrGroupExpr(expr.args.toList()[0])
                        val innerArg = if (arg0 is Expr.Reference) arg0.expr else arg0
                        emitter.inferExprRenderedType(innerArg, selfTypeName)?.let { raw ->
                            return mutableReferencePointeeType(raw) ?: raw
                        }
                    }
                    resolvedOwner == "NonNull" && (method == "new" || method == "new_unchecked" || method == "dangling") -> {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ptr.nonnull.NonNull")
                        return if (method == "new") "NonNull?" else "NonNull"
                    }
                    resolvedOwner == "Alignment" && (method == "new" || method == "new_unchecked") -> {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.alignment.Alignment")
                        return if (method == "new") "Alignment?" else "Alignment"
                    }
                    resolvedOwner != null &&
                        emitter.nonZeroPrimitiveKind(resolvedOwner) != null &&
                        resolvedOwner !in inspector.declaredTypeNames &&
                        (method == "new" || method == "new_unchecked") ->
                        return if (method == "new") "$resolvedOwner?" else resolvedOwner
                    resolvedOwner == "NonZero" && (method == "new" || method == "new_unchecked") -> {
                        val kotlinMethod = if (method == "new") "new" else "newUnchecked"
                        val resolvedArgs = emitter.resolveNonZeroNewExplicitTypeArgs("NonZero.$kotlinMethod", expr.args.toList(), selfTypeName)
                        if (resolvedArgs != null) {
                            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.num.nonzero.NonZero")
                            return "NonZero<${resolvedArgs.second}, ${resolvedArgs.first}>${if (method == "new") "?" else ""}"
                        }
                    }
                    resolvedOwner != null && atomicOwnerValueRenderedType(resolvedOwner) != null && method == "new" -> {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.sync.atomic.$resolvedOwner")
                        return resolvedOwner
                    }
                }
            }
        }
        val calleePath = expr.func as? Expr.Path
        val rawCalleeSegs = if (calleePath != null && calleePath.qself == null) calleePath.path.cleanIdentStrings() else emptyList()
        if (expr.args.size == 1) {
            emitter.resolveRustManuallyDropConstructor(calleePath)?.let { (owner, explicitPayload) ->
                val payload =
                    explicitPayload?.let { emitter.renderType(it, selfTypeName) }
                        ?: emitter.inferExprRenderedType(expr.args.first()!!, selfTypeName)
                        ?: "*"
                return "$owner<$payload>"
            }
            if (rawCalleeSegs.takeLast(2) == listOf("ManuallyDrop", "into_inner") ||
                (rawCalleeSegs.size >= 3 && rawCalleeSegs[rawCalleeSegs.lastIndex - 1] == "ManuallyDrop" && rawCalleeSegs.last() == "into_inner")
            ) {
                val argTy = emitter.inferExprRenderedType(expr.args.first()!!, selfTypeName)
                emitter
                    .rustManuallyDropPayload(argTy)
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { return it }
            }
        }
        CallLoweringContext(emitter, expr, "", selfTypeName).resolveStandaloneStaticTraitCall()?.nominalReturnType?.let { return it }
        val wrapperCtor = rawCalleeSegs.lastOrNull()
        if (wrapperCtor in setOf("AssertUnwindSafe", "Wrapping", "Saturating", "Reverse") &&
            wrapperCtor !in inspector.declaredTypeNames &&
            expr.args.len() == 1
        ) {
            val innerTy = emitter.inferExprRenderedType(expr.args.first()!!, selfTypeName)?.takeIf { it.isNotEmpty() }
            return if (innerTy != null) "$wrapperCtor<$innerTy>" else wrapperCtor
        }
        if ("TypeId" in inspector.declaredTypeNames &&
            rawCalleeSegs.lastOrNull() == "type_id" &&
            expr.args.isEmpty()
        ) {
            return "TypeId"
        }
        if (expr.args.len() == 2 &&
            rawCalleeSegs.takeLast(2) in setOf(listOf("ptr", "from_raw_parts"), listOf("ptr", "from_raw_parts_mut"))
        ) {
            return registerCorePtrType(isMut = rawCalleeSegs.last().endsWith("_mut"), pointee = null)
        }
        val isSliceRangeCall =
            expr.args.len() == 2 &&
                (
                    rawCalleeSegs.takeLast(2) == listOf("slice", "range") ||
                        (rawCalleeSegs == listOf("range") && emitter.importedSimpleNameToPkg["range"]?.endsWith(".slice") == true)
                )
        if (isSliceRangeCall) {
            return "Range<Int>"
        }
        val isFromRawPartsCall =
            expr.args.len() == 2 &&
                (
                    rawCalleeSegs == listOf("from_raw_parts") ||
                        rawCalleeSegs == listOf("from_raw_parts_mut") ||
                        rawCalleeSegs.takeLast(2) == listOf("slice", "from_raw_parts") ||
                        rawCalleeSegs.takeLast(2) == listOf("slice", "from_raw_parts_mut")
                )
        if (isFromRawPartsCall) {
            val arg0 = expr.args.toList()[0]
            val ptrTy = emitter.inferExprRenderedType(arg0, selfTypeName)
            val elem = rawPointerPointeeType(ptrTy) ?: emitter.inferErasedPointerPointeeRenderedType(arg0, selfTypeName)
            if (elem != null) {
                return if (rawCalleeSegs.last().endsWith("_mut")) "MutableList<$elem>" else "List<$elem>"
            }
        }
        emitter.parseStaticPrimitiveCallSpec(expr, selfTypeName)?.let { spec ->
            when (spec.methodName) {
                "from", "from_bits" -> return emitter.numericKindToPureTypeName(spec.primKind)
                "from_str_radix" -> {
                    val elem = emitter.numericKindToPureTypeName(spec.primKind)
                    return if (emitter.usesTaggedCoreResult()) {
                        "${emitter.sourceResultName()}<$elem, ParseIntError>"
                    } else {
                        "$coreNs.result.Result<$elem, ParseIntError>"
                    }
                }
                else ->
                    emitter
                        .inferPrimitiveOpReturnRenderedType(spec.primKind, spec.methodName, spec.turbofishType, selfTypeName)
                        ?.let { return it }
            }
        }
        CoreIntrinsicLowering.inferCoreIntrinsicReturnRenderedType(expr, selfTypeName, emitter)?.let { return it }
        val anyFnPath = emitter.unwrapParenOrGroupExpr(expr.func) as? Expr.Path
        val stepMethod = anyFnPath?.path?.lastCleanIdent()
        if (stepMethod in STEP_INFERRED_METHODS && expr.args.len() >= 1) {
            val qself = anyFnPath?.qself
            val cleanSegs = anyFnPath?.path?.cleanIdentStrings().orEmpty()
            val stepOwnerTy =
                when {
                    qself != null && (cleanSegs.size == 1 || cleanSegs[cleanSegs.lastIndex - 1] == "Step") ->
                        emitter
                            .renderType(qself.ty, selfTypeName)
                            .removeSuffix("?")
                            .trim()
                            .takeIf { it.isNotEmpty() }
                    cleanSegs.size >= 2 -> {
                        when (cleanSegs[cleanSegs.lastIndex - 1]) {
                            "u8" -> "UByte"
                            "u16" -> "UShort"
                            "u32" -> "UInt"
                            "u64" -> "ULong"
                            "u128" -> "U128"
                            "usize" -> emitter.numericKindToPureTypeName(emitter.resolvePointerSizedNumericKind(signed = false))
                            "i8" -> "Byte"
                            "i16" -> "Short"
                            "i32" -> "Int"
                            "i64" -> "Long"
                            "i128" -> "I128"
                            "isize" -> emitter.numericKindToPureTypeName(emitter.resolvePointerSizedNumericKind(signed = true))
                            "char" -> if (headerContext.scalarChar) "RustChar" else "Char"
                            "Self" -> selfTypeName?.removeSuffix("?")?.trim()
                            "Step" -> emitter.inferExprRenderedType(expr.args.toList()[0], selfTypeName)?.removeSuffix("?")?.trim()
                            else -> null
                        }
                    }
                    else -> null
                }
            when (stepMethod) {
                "forward_checked", "backward_checked" -> if (stepOwnerTy != null) return "$stepOwnerTy?"
                "forward", "backward", "forward_unchecked", "backward_unchecked" -> if (stepOwnerTy != null) return stepOwnerTy
                "forward_overflowing", "backward_overflowing" -> if (stepOwnerTy != null) return "Pair<$stepOwnerTy, Boolean>"
                "steps_between" -> return "Pair<Int, Int?>"
            }
        }
        if (anyFnPath?.qself != null) {
            val qself = anyFnPath.qself!!
            val qSegs = anyFnPath.path.segments.toList()
            val fnKt = qSegs.lastOrNull()?.let { rustFunctionIdentToKotlin(it.ident.toString()) }
            if (qself.position > 0 && qself.position < qSegs.size && fnKt != null) {
                val traitKt = rustTypeIdentToKotlin(qSegs[qself.position - 1].ident.toString())
                val selfDesc = emitter.describeSynTypeForDisambiguation(qself.ty)
                val standaloneKtName =
                    "${traitKt.replaceFirstChar { it.lowercase() }}${fnKt.replaceFirstChar { it.uppercase() }}$selfDesc"
                val blanketKtName =
                    "${traitKt.replaceFirstChar { it.lowercase() }}${fnKt.replaceFirstChar { it.uppercase() }}T"
                val standaloneSpec =
                    CrateFnAstRegistry.lookupStandaloneTraitFn(headerContext.crateFnAstRegistryKey, standaloneKtName)
                val blanketSpec =
                    if (standaloneSpec == null) {
                        CrateFnAstRegistry.lookupStandaloneTraitFn(headerContext.crateFnAstRegistryKey, blanketKtName)
                    } else {
                        null
                    }
                val resolvedSpec = standaloneSpec ?: blanketSpec
                if (resolvedSpec != null) {
                    val explicitTypeArgs =
                        (qSegs.last().arguments as? PathArguments.AngleBracketed)
                            ?.args
                            ?.toList()
                            ?.filterIsInstance<GenericArgument.TypeArg>()
                            ?.map { it.type }
                            .orEmpty()
                    emitter
                        .substituteCallReturnType(
                            sig = resolvedSpec.sig,
                            implGenerics = resolvedSpec.implGenerics,
                            implSelfType = qself.ty,
                            explicitTypeArgs = explicitTypeArgs,
                            callArgs = expr.args.toList(),
                            selfTypeName = selfTypeName,
                        )?.let { return it }
                }
            }
            if (fnKt != null) {
                val qselfOwnerKt =
                    when (val uq = unwrapSynType(qself.ty)) {
                        is SynType.TraitObject ->
                            uq.bounds
                                .toList()
                                .filterIsInstance<TypeParamBound.Trait>()
                                .firstNotNullOfOrNull { it.path.lastKotlinTypeName() }
                        is SynType.Path -> if (uq.qself == null) uq.path.lastKotlinTypeName() else null
                        else -> null
                    }
                if (qselfOwnerKt != null) {
                    resolveImplMethodReturnType(qselfOwnerKt, fnKt)?.let { return it }
                    emitter
                        .scopedAbiKeysForRenderedType(qselfOwnerKt)
                        .firstNotNullOfOrNull { headerContext.crateFnReturnTypes["$it.$fnKt"] }
                        ?.let { return it }
                    headerContext.crateFnReturnTypes["$qselfOwnerKt.$fnKt"]?.let { return it }
                    headerContext.externalCrateFnReturnTypes["$qselfOwnerKt.$fnKt"]?.let { return it }
                }
                if (qself.position > 0 && qself.position < qSegs.size) {
                    val traitKt = rustTypeIdentToKotlin(qSegs[qself.position - 1].ident.toString())
                    emitter
                        .scopedAbiKeysForRenderedType(traitKt)
                        .firstNotNullOfOrNull { headerContext.crateFnReturnTypes["$it.$fnKt"] }
                        ?.let { return it }
                    headerContext.crateFnReturnTypes["$traitKt.$fnKt"]?.let { return it }
                    headerContext.externalCrateFnReturnTypes["$traitKt.$fnKt"]?.let { return it }
                }
            }
            return null
        }
        val fnPath =
            anyFnPath ?: run {
                val calleeTy = emitter.inferExprRenderedType(expr.func, selfTypeName)?.trim()
                if (calleeTy != null && "->" in calleeTy) {
                    val retPart =
                        calleeTy
                            .substringAfterLast("->")
                            .trim()
                            .removeSuffix(")")
                            .trim()
                    if (retPart.isNotEmpty()) return retPart
                }
                return null
            }
        if (fnPath.qself == null && expr.args.len() >= 1) {
            val hasNeverShortCircuitWrap =
                expr.args.toList().any { arg ->
                    val callArg = emitter.unwrapParenOrGroupExpr(arg) as? Expr.Call ?: return@any false
                    val wrapSegs = (callArg.func.let(emitter::unwrapParenOrGroupExpr) as? Expr.Path)?.path?.cleanIdentStrings()
                    wrapSegs != null &&
                        wrapSegs.takeLast(2) in setOf(listOf("NeverShortCircuit", "wrap_mut_1"), listOf("NeverShortCircuit", "wrap_mut_2"))
                }
            if (hasNeverShortCircuitWrap) {
                return "NeverShortCircuit<Any>"
            }
        }
        emitter.resolveLocalDeriveDefaultStructCall(fnPath, expr.args.len())?.let { (ownerKt, _) ->
            return ownerKt
        }
        val lastCallIdent = fnPath.path.lastCleanIdent()
        val callSegments = fnPath.path.segments.toList()
        if (fnPath.qself == null &&
            lastCallIdent == "default" &&
            expr.args.isEmpty() &&
            callSegments.size == 2
        ) {
            val firstSeg = callSegments[0].cleanIdent()
            if (firstSeg == "Self" && !selfTypeName.isNullOrEmpty()) {
                return selfTypeName
            }
            val firstKt = rustTypeIdentToKotlin(firstSeg)
            if (firstKt in emitter.activeTypeParamNames) {
                return firstKt
            }
        }
        if (fnPath.qself == null &&
            lastCallIdent == "read" &&
            expr.args.len() == 1 &&
            (
                (callSegments.size == 1 && emitter.importedSimpleNameToPkg["read"]?.endsWith(".ptr") == true) ||
                    (callSegments.size >= 2 && callSegments[callSegments.size - 2].cleanIdent() == "ptr")
            )
        ) {
            val tfArg =
                (callSegments.last().arguments as? PathArguments.AngleBracketed)
                    ?.args
                    ?.toList()
                    ?.filterIsInstance<GenericArgument.TypeArg>()
                    ?.firstOrNull()
                    ?.let { emitter.renderType(it.type, selfTypeName) }
            if (!tfArg.isNullOrEmpty()) return tfArg
            val rawArg0 = emitter.unwrapParenOrGroupExpr(expr.args.toList()[0])
            val pointee =
                when (rawArg0) {
                    is Expr.Reference -> emitter.inferExprRenderedType(rawArg0.expr, selfTypeName)
                    is Expr.Cast -> (unwrapSynType(rawArg0.ty) as? SynType.Ptr)?.let { emitter.renderType(it.elem, selfTypeName) }
                    else -> emitter.inferExprRenderedType(rawArg0, selfTypeName)?.let { rawPointerPointeeType(it) ?: it }
                }?.trim()
            if (!pointee.isNullOrEmpty() &&
                pointee.headKotlinTypePath().simpleKotlinTypeName() !in setOf("ConstPtr", "MutPtr", "NonNull", "Any", "Nothing", "Unit")
            ) {
                return pointee
            }
        }
        if (lastCallIdent == "to_string" && emitter.resolveRustToStringTrait(callSegments.dropLast(1).map { it.cleanIdent() }) != null) {
            return emitter.bindOrQualifyResolvedCrossSymbol(headerContext.ownedRustStringPath())
        }
        if (callSegments.size >= 2 && lastCallIdent in setOf("new", "with_capacity", "from", "default", "from_utf8")) {
            emitter.resolveRustOwnedStringType(callSegments.dropLast(1).map { it.cleanIdent() })?.let {
                val owned = emitter.bindOrQualifyResolvedCrossSymbol(it)
                if (lastCallIdent == "from_utf8") {
                    val alloc = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
                    val result = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.result.Result")
                    val error = emitter.bindOrQualifyResolvedCrossSymbol("$alloc.string.FromUtf8Error")
                    return "$result<$owned, $error>"
                }
                return owned
            }
        }
        if (lastCallIdent in LAYOUT_QUERY_FN_IDENTS) {
            return when {
                !headerContext.rawAbiMode -> "Usize"
                emitter.currentExpectedNumericKind != null -> null
                else -> "ULong"
            }
        }
        if (lastCallIdent == "strlen" && emitter.currentEnclosingReturnRenderedType == "Usize") return "Usize"
        if (lastCallIdent == "type_name") return "String"
        if ((lastCallIdent == "memchr" || lastCallIdent == "memrchr") &&
            lastCallIdent !in inspector.declaredTopLevelFnRawNames &&
            "memchr" !in inspector.declaredTypeNames
        ) {
            return "Usize?"
        }

        val callArgsList = expr.args.toList()
        val callExplicitTypeArgs =
            (
                fnPath.path.segments
                    .last()
                    ?.arguments as? PathArguments.AngleBracketed
            )?.args
                ?.toList()
                ?.filterIsInstance<GenericArgument.TypeArg>()
                ?.map { it.type }
                .orEmpty()

        fun resolveDeclaredOrCrateFnRet(ktFn: String, rawFn: String): String? {
            for (item in emitter.activeLocalBlockItems) {
                when {
                    item is Item.Fn && !itemHasDocOnlyCfg(item) -> {
                        val cleanDecl =
                            item.sig.ident
                                .toString()
                                .removePrefix("r#")
                        if (cleanDecl == rawFn || rustFunctionIdentToKotlin(cleanDecl) == ktFn) {
                            emitter
                                .substituteCallReturnType(
                                    sig = item.sig,
                                    implGenerics = null,
                                    implSelfType = null,
                                    explicitTypeArgs = callExplicitTypeArgs,
                                    callArgs = callArgsList,
                                    selfTypeName = selfTypeName,
                                )?.let { return it }
                        }
                    }
                    item is Item.ForeignMod && !itemHasDocOnlyCfg(item) -> {
                        for (foreign in item.items) {
                            if (foreign !is ForeignItem.Fn || foreignItemHasDocOnlyCfg(foreign)) continue
                            val cleanDecl =
                                foreign.sig.ident
                                    .toString()
                                    .removePrefix("r#")
                            if (cleanDecl == rawFn ||
                                rustFunctionIdentToKotlin(cleanDecl) == ktFn ||
                                emitter.activeLocalForeignFnRenames[cleanDecl] == ktFn
                            ) {
                                val out = foreign.sig.output
                                if (out is ReturnType.TypeReturn) {
                                    val prevExtern = emitter.inExternAbiSignature
                                    emitter.inExternAbiSignature = true
                                    return try {
                                        emitter.renderType(out.ty, selfTypeName)
                                    } finally {
                                        emitter.inExternAbiSignature = prevExtern
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val sameFileTopFn = emitter.sameFileUniqueTopFn(rawFn) ?: emitter.sameFileUniqueTopFn(ktFn)
            if (sameFileTopFn != null) {
                emitter
                    .substituteCallReturnType(
                        sig = sameFileTopFn.sig,
                        implGenerics = null,
                        implSelfType = null,
                        explicitTypeArgs = callExplicitTypeArgs,
                        callArgs = callArgsList,
                        selfTypeName = selfTypeName,
                    )?.let { return it }
            }
            CrateFnAstRegistry.lookupTopFn(headerContext.crateFnAstRegistryKey, rawFn)?.let { crateTopFn ->
                emitter
                    .substituteCallReturnType(
                        sig = crateTopFn.sig,
                        implGenerics = null,
                        implSelfType = null,
                        explicitTypeArgs = callExplicitTypeArgs,
                        callArgs = callArgsList,
                        selfTypeName = selfTypeName,
                    )?.let { return it }
            }
            CrateFnAstRegistry.lookupStandaloneTraitFn(headerContext.crateFnAstRegistryKey, ktFn)?.let { standaloneSpec ->
                emitter
                    .substituteCallReturnType(
                        sig = standaloneSpec.sig,
                        implGenerics = standaloneSpec.implGenerics,
                        implSelfType = standaloneSpec.implSelfType,
                        explicitTypeArgs = callExplicitTypeArgs,
                        callArgs = callArgsList,
                        selfTypeName = selfTypeName,
                    )?.let { return it }
            }
            val synRet = inspector.topLevelFnReturnSynTypes[rawFn] ?: inspector.topLevelFnReturnSynTypes[ktFn]
            if (synRet != null) {
                val prevExtern = emitter.inExternAbiSignature
                if (ktFn in inspector.externFnKotlinNames) emitter.inExternAbiSignature = true
                return try {
                    emitter.renderType(synRet, selfTypeName)
                } finally {
                    emitter.inExternAbiSignature = prevExtern
                }
            }
            val importedPkg =
                emitter.importedSimpleNameToPkg[ktFn]
                    ?: scopeBuilder
                        .resolveModuleBinding(ktFn)
                        ?.takeIf { !it.isModuleImport }
                        ?.importedPath
                        ?.substringBeforeLast('.', missingDelimiterValue = "")
                        ?.takeIf { it.isNotEmpty() }
            if (importedPkg != null) {
                headerContext.crateFnReturnTypes.entries
                    .firstOrNull { (k, _) ->
                        k.endsWith(".$ktFn") &&
                            k.removeSuffix(".$ktFn").let { sub -> importedPkg == sub || importedPkg.endsWith(".$sub") }
                    }?.value
                    ?.let { return it }
            }
            return emitter.scopedAbiKeysForRenderedType(ktFn).firstNotNullOfOrNull { headerContext.crateFnReturnTypes[it] }
                ?: headerContext.crateFnReturnTypes[ktFn]
                ?: headerContext.externalCrateFnReturnTypes[ktFn]
        }

        val rawSegList = callSegments
        val segs =
            if (rawSegList.size <= 1) {
                rawSegList
            } else {
                rawSegList.dropLast(1).filter { it.identText() !in IGNORED_PATH_PREFIXES } + rawSegList.last()
            }
        return when {
            segs.size == 1 -> {
                val raw = segs[0].cleanIdent()
                when {
                    raw in setOf("transmute", "transmute_copy", "transmute_unchecked") &&
                        raw !in inspector.declaredTopLevelFnRawNames ->
                        extractTransmuteReturnType(segs[0])
                    raw == "Self" -> selfTypeName?.headKotlinTypePath()
                    scopeBuilder.resolveLocalKotlinName(raw) != null -> {
                        val localKt = scopeBuilder.resolveLocalKotlinName(raw)!!
                        resolveLocalCallableReturnType(emitter, selfTypeName, emitter.currentTypedLocals[localKt])
                    }
                    raw.isNotEmpty() && raw.first().isUpperCase() && raw !in inspector.declaredTopLevelFnRawNames -> {
                        val ktType = rustTypeIdentToKotlin(raw)
                        val knownCrateType =
                            ktType in headerContext.crateSymbolSubpackages ||
                                ktType in emitter.importedSimpleNameToPkg ||
                                emitter.scopedAbiKeysForRenderedType(ktType).any {
                                    it in headerContext.crateSymbolSubpackages || "$it.value" in headerContext.crateStructFieldTypes
                                }
                        val isLocalStruct =
                            emitter.activeLocalBlockItems
                                .filterIsInstance<Item.Struct>()
                                .any { !itemHasDocOnlyCfg(it) && rustTypeIdentToKotlin(it.ident.toString()) == ktType }
                        if (ktType in inspector.declaredTypeNames || knownCrateType || isLocalStruct) {
                            ktType
                        } else {
                            val localKt = scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw)
                            resolveLocalCallableReturnType(emitter, selfTypeName, emitter.currentTypedLocals[localKt])
                                ?: resolveDeclaredOrCrateFnRet(rustFunctionIdentToKotlin(raw), raw)
                        }
                    }
                    else -> {
                        val localKt = scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw)
                        resolveLocalCallableReturnType(emitter, selfTypeName, emitter.currentTypedLocals[localKt])
                            ?: resolveDeclaredOrCrateFnRet(emitter.activeLocalForeignFnRenames[raw] ?: rustFunctionIdentToKotlin(raw), raw)
                    }
                }
            }
            segs.size >= 2 -> inferMultiSegmentCallType(segs, callArgsList)
            else -> null
        }
    }

    private fun extractTransmuteReturnType(seg: PathSegment): String? =
        (seg.arguments as? PathArguments.AngleBracketed)
            ?.args
            ?.toList()
            ?.filterIsInstance<GenericArgument.TypeArg>()
            ?.lastOrNull()
            ?.type
            ?.takeUnless { it is SynType.Infer }
            ?.let { emitter.renderType(it, selfTypeName) }

    private fun inferMultiSegmentCallType(
        segs: List<PathSegment>,
        callArgs: List<Expr>,
    ): String? {
        val penultSeg = segs[segs.size - 2]
        val lastSeg = segs[segs.size - 1]
        val penultRaw = penultSeg.cleanIdent()
        val lastRaw = lastSeg.cleanIdent()
        val penultTypeArgs =
            (penultSeg.arguments as? PathArguments.AngleBracketed)
                ?.args
                ?.toList()
                .orEmpty()
                .filterIsInstance<GenericArgument.TypeArg>()
                .map { emitter.renderType(it.type, selfTypeName) }
        val isFactoryCtor = lastRaw == "new" || lastRaw == "with_capacity" || lastRaw == "from"
        when {
            penultRaw == "mem" &&
                lastRaw in setOf("transmute", "transmute_copy", "transmute_unchecked") &&
                lastRaw !in inspector.declaredTopLevelFnRawNames ->
                return extractTransmuteReturnType(lastSeg)
            penultRaw == "ptr" && lastRaw == "null_mut" && "null_mut" !in inspector.declaredTopLevelFnRawNames -> {
                val elem =
                    lastSeg.arguments
                        .firstAngleTypeArg()
                        ?.takeUnless { it is SynType.Infer }
                        ?.let { emitter.renderType(it, selfTypeName).trim() }
                return if (!elem.isNullOrEmpty()) "MutPtr<$elem>" else "MutPtr"
            }
            penultRaw == "ptr" && lastRaw == "null" && "null" !in inspector.declaredTopLevelFnRawNames -> {
                val elem =
                    lastSeg.arguments
                        .firstAngleTypeArg()
                        ?.takeUnless { it is SynType.Infer }
                        ?.let { emitter.renderType(it, selfTypeName).trim() }
                return if (!elem.isNullOrEmpty()) "ConstPtr<$elem>" else "ConstPtr"
            }
            penultRaw == "CString" && lastRaw in setOf("new", "from_vec_with_nul") && "CString" !in inspector.declaredTypeNames ->
                return if (emitter.usesTaggedCoreResult()) "${emitter.sourceResultName()}<CString, *>" else "Result<CString>"
            penultRaw == "CString" && lastRaw == "from_vec_with_nul_unchecked" && "CString" !in inspector.declaredTypeNames ->
                return "CString"
            penultRaw == "CStr" && lastRaw in setOf("from_ptr", "from_bytes_with_nul_unchecked", "from_bytes_until_nul_unchecked") && "CStr" !in inspector.declaredTypeNames ->
                return "CStr"
            penultRaw == "Vec" && isFactoryCtor && "Vec" !in inspector.declaredTypeNames ->
                return if (penultTypeArgs.size == 1) "Vec<${penultTypeArgs[0]}, Global>" else "Vec<*, Global>"
            penultRaw == "Vec" && lastRaw == "try_with_capacity" && "Vec" !in inspector.declaredTypeNames -> {
                val core = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                val alloc = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
                val result = emitter.bindOrQualifyResolvedCrossSymbol("$core.result.Result")
                val error = emitter.bindOrQualifyResolvedCrossSymbol("$alloc.collections.TryReserveError")
                val vecTy = if (penultTypeArgs.size == 1) "Vec<${penultTypeArgs[0]}, Global>" else "Vec<*, Global>"
                return "$result<$vecTy, $error>"
            }
            penultRaw == "BTreeMap" && isFactoryCtor && "BTreeMap" !in inspector.declaredTypeNames ->
                return if (penultTypeArgs.size >= 2) "BTreeMap<${penultTypeArgs[0]}, ${penultTypeArgs[1]}>" else "BTreeMap<*, *>"
            penultRaw == "BTreeSet" && isFactoryCtor && "BTreeSet" !in inspector.declaredTypeNames ->
                return if (penultTypeArgs.isNotEmpty()) "BTreeSet<${penultTypeArgs[0]}>" else "BTreeSet<*>"
            penultRaw == "HashMap" && isFactoryCtor && penultRaw !in inspector.declaredTypeNames ->
                return if (penultTypeArgs.size >= 2) "MutableMap<${penultTypeArgs[0]}, ${penultTypeArgs[1]}>" else "MutableMap<*, *>"
            penultRaw == "HashSet" && isFactoryCtor && penultRaw !in inspector.declaredTypeNames ->
                return if (penultTypeArgs.isNotEmpty()) "MutableSet<${penultTypeArgs[0]}>" else "MutableSet<*>"
            atomicOwnerValueRenderedType(penultRaw) != null && lastRaw == "new" && penultRaw !in inspector.declaredTypeNames ->
                return penultRaw
            headerContext.scalarChar && (penultRaw == "char" || penultRaw == "RustChar") && "Char" !in inspector.declaredTypeNames ->
                when (lastRaw) {
                    "from_u32" -> return "RustChar?"
                    "from_u32_unchecked", "from" -> return "RustChar"
                    "try_from" ->
                        return if (emitter.usesTaggedCoreResult()) {
                            "${emitter.sourceResultName()}<RustChar, CharTryFromError>"
                        } else {
                            "Result<RustChar>"
                        }
                }
        }
        val methodKt = rustFunctionIdentToKotlin(lastRaw)
        if (lastRaw == "try_from") {
            val primTarget =
                when {
                    penultRaw == "Self" ->
                        selfTypeName?.headKotlinTypePath()?.takeIf { emitter.resolveNumericKind(it) != null }
                    else -> emitter.rustPrimitivePathNameToKind(penultRaw)?.let(emitter::numericKindToPureTypeName)
                }
            if (primTarget != null) {
                return if (emitter.usesTaggedCoreResult()) {
                    "${emitter.sourceResultName()}<$primTarget, *>"
                } else {
                    "Result<$primTarget>"
                }
            }
        }
        val ownerKt =
            when {
                penultRaw == "Self" -> selfTypeName?.headKotlinTypePath()
                penultRaw.isNotEmpty() && penultRaw.first().isUpperCase() -> rustTypeIdentToKotlin(penultRaw)
                else -> null
            }
        if (ownerKt != null) {
            emitter.currentTypeParamWitnessCalls[ownerKt to lastRaw]?.let { witnessFn ->
                resolveLocalCallableReturnType(emitter, selfTypeName, emitter.currentTypedLocals[witnessFn])?.let { return it }
            }
            val canonicalOwner = emitter.resolveTypeAliasOwnerName(ownerKt)
            fun lookupCrateStaticFnReturnType(): String? {
                val modPrefix = segs.dropLast(2).joinToString(".") { rustModuleIdentToKotlin(it.identText().replace('-', '_')) }
                if (modPrefix.isNotEmpty()) {
                    headerContext.crateFnReturnTypes["$modPrefix.$canonicalOwner.$methodKt"]?.let { return it }
                    headerContext.crateFnReturnTypes["$modPrefix.$ownerKt.$methodKt"]?.let { return it }
                }
                val ownerKeys = (emitter.scopedAbiKeysForRenderedType(canonicalOwner) + emitter.scopedAbiKeysForRenderedType(ownerKt)).distinct()
                for (ownerKey in ownerKeys) {
                    headerContext.crateFnReturnTypes["$ownerKey.$methodKt"]?.let { return it }
                }
                return headerContext.crateFnReturnTypes["$canonicalOwner.$methodKt"]
                    ?: headerContext.crateFnReturnTypes["$ownerKt.$methodKt"]
                    ?: headerContext.externalCrateFnReturnTypes["$canonicalOwner.$methodKt"]
                    ?: headerContext.externalCrateFnReturnTypes["$ownerKt.$methodKt"]
            }
            val fallbackCanonicalWithPenult =
                if (penultTypeArgs.isNotEmpty()) "$canonicalOwner<${penultTypeArgs.joinToString(", ")}>" else canonicalOwner
            val fallbackOwnerWithPenult =
                if (penultTypeArgs.isNotEmpty()) "$ownerKt<${penultTypeArgs.joinToString(", ")}>" else ownerKt
            resolveImplMethodReturnType(canonicalOwner, methodKt, fallbackSelfType = fallbackCanonicalWithPenult)?.let { return it }
            resolveImplMethodReturnType(ownerKt, methodKt, fallbackSelfType = fallbackOwnerWithPenult)?.let { return it }
            val crateMethodSig =
                CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, canonicalOwner, lastRaw)
                    ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, canonicalOwner, methodKt)
                    ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, ownerKt, lastRaw)
            val crateReturnsTuple =
                (crateMethodSig?.first?.output as? ReturnType.TypeReturn)?.ty?.let(::unwrapSynType) is SynType.Tuple
            if (crateMethodSig != null && crateReturnsTuple && !crateMethodSig.first.hasSelfReceiver() && callArgs.isNotEmpty()) {
                val explicitLastArgs =
                    (lastSeg.arguments as? PathArguments.AngleBracketed)
                        ?.args
                        ?.toList()
                        ?.filterIsInstance<GenericArgument.TypeArg>()
                        ?.map { it.type }
                        .orEmpty()
                emitter
                    .substituteCallReturnType(
                        sig = crateMethodSig.first,
                        implGenerics = crateMethodSig.third,
                        implSelfType = null,
                        explicitTypeArgs = explicitLastArgs,
                        callArgs = callArgs,
                        selfTypeName = selfTypeName,
                    )?.let { return it }
            }
            val matchedDirectSig =
                emitter.resolveMethodSignatureForOwner(ownerKt, methodKt)?.takeIf { (_, sig) ->
                    val totalArity = sig.inputs.toList().size
                    val typedArity = sig.inputs.toList().count { it is FnArg.Typed }
                    val arityMatches = if (sig.hasSelfReceiver()) totalArity == callArgs.size else typedArity == callArgs.size
                    arityMatches &&
                        (typedArity == callArgs.size || totalArity == callArgs.size || emitter.selectBlanketTraitDefaultSpec(ownerKt, methodKt, callArgs.size, selfTypeName) == null)
                }
            matchedDirectSig?.let { (resolvedOwner, sig) ->
                val resolvedOwnerWithPenult =
                    if (penultTypeArgs.isNotEmpty()) "$resolvedOwner<${penultTypeArgs.joinToString(", ")}>" else resolvedOwner
                return when (val out = sig.output) {
                    is ReturnType.TypeReturn -> {
                        val rendered = emitter.renderType(out.ty, resolvedOwnerWithPenult)
                        if ('<' !in rendered) {
                            val renderedHead = rendered.removeSuffix("?").trim().substringAfterLast('.')
                            val crateRet = lookupCrateStaticFnReturnType()
                            if (crateRet != null &&
                                '<' in crateRet &&
                                crateRet
                                    .removeSuffix("?")
                                    .trim()
                                    .headKotlinTypePath()
                                    .substringAfterLast('.') == renderedHead
                            ) {
                                crateRet
                            } else {
                                rendered
                            }
                        } else {
                            rendered
                        }
                    }
                    is ReturnType.Default -> "Unit"
                }
            }
            emitter.selectBlanketTraitDefaultSpec(ownerKt, methodKt, callArgs.size, selfTypeName)?.let { matchedSpec ->
                val out = matchedSpec.sig.output
                if (out is ReturnType.TypeReturn) {
                    val explicitCallTypeArgs =
                        (lastSeg.arguments as? PathArguments.AngleBracketed)
                            ?.args
                            ?.toList()
                            ?.filterIsInstance<GenericArgument.TypeArg>()
                            ?.map { it.type }
                            .orEmpty()
                    val alignedExplicitTypeArgs =
                        if (explicitCallTypeArgs.isNotEmpty()) {
                            listOf(SynType.Infer(Underscore.default())) + explicitCallTypeArgs
                        } else {
                            emptyList()
                        }
                    val renderedOut =
                        emitter.substituteCallReturnType(
                            sig = matchedSpec.sig,
                            implGenerics = null,
                            implSelfType = null,
                            explicitTypeArgs = alignedExplicitTypeArgs,
                            callArgs = callArgs,
                            selfTypeName = ownerKt,
                        )
                    if (renderedOut != null) {
                        val tpName = matchedSpec.selfTypeParamKt
                        return if (tpName != ownerKt) {
                            substituteKotlinTypeIdent(renderedOut, mapOf(tpName to ownerKt))
                        } else {
                            renderedOut
                        }
                    }
                }
            }
            if (lastRaw.firstOrNull()?.isUpperCase() == true) {
                val variantKt = rustTypeIdentToKotlin(lastRaw)
                val isKnownVariant =
                    inspector.enumVariantsByOwner[ownerKt]?.contains(variantKt) == true ||
                        inspector.enumVariantsByOwner[canonicalOwner]?.contains(variantKt) == true ||
                        emitter.scopedAbiKeysForRenderedType(ownerKt).any {
                            "$it.$variantKt" in headerContext.crateEnumVariantTypeArity
                        } ||
                        (
                            lastRaw.any { it.isLowerCase() } &&
                                (
                                    ownerKt in headerContext.crateSymbolSubpackages ||
                                        canonicalOwner in headerContext.crateSymbolSubpackages ||
                                        headerContext.externalCrateSymbolPackages.values.any { ownerKt in it || canonicalOwner in it }
                                )
                        )
                if (isKnownVariant) {
                    return if (penultTypeArgs.isNotEmpty()) "$ownerKt<${penultTypeArgs.joinToString(", ")}>" else ownerKt
                }
            }
            return lookupCrateStaticFnReturnType() ?: run {
                if (methodKt == "default" && callArgs.isEmpty()) {
                    val exp = emitter.currentExpectedParseTargetType?.removeSuffix("?")?.trim()
                    if (exp != null && exp.asKotlinRenderedType()?.simpleName in setOf(ownerKt, canonicalOwner)) {
                        return@run exp
                    }
                    return@run fallbackOwnerWithPenult
                }
                if (methodKt in setOf("from", "tryFrom", "fromStr", "default")) {
                    val standaloneCand = "$methodKt${canonicalOwner}T"
                    if (standaloneCand in headerContext.crateSymbolSubpackages ||
                        CrateFnAstRegistry.lookupStandaloneTraitFn(headerContext.crateFnAstRegistryKey, standaloneCand) != null
                    ) {
                        if (methodKt == "default" && callArgs.isEmpty()) {
                            val exp = emitter.currentExpectedParseTargetType?.removeSuffix("?")?.trim()
                            if (exp != null && exp.asKotlinRenderedType()?.simpleName == canonicalOwner) {
                                return@run exp
                            }
                        } else if (callArgs.size == 1) {
                            val arg0Ty = emitter.inferExprRenderedType(callArgs[0], selfTypeName)?.removeSuffix("?")?.trim()
                            val arg0Parsed = arg0Ty?.asKotlinRenderedType()
                            val innerArg =
                                when {
                                    arg0Parsed?.simpleName == "Retained" && arg0Parsed.typeArgs.size == 1 -> arg0Parsed.typeArgs[0]
                                    arg0Ty != null && arg0Ty !in setOf("Any", "Any?", "*") -> arg0Ty
                                    else -> null
                                }
                            if (innerArg != null) return@run "$canonicalOwner<$innerArg>"
                        }
                    }
                }
                null
            }
        }
        val modSubpkg = segs.dropLast(1).joinToString(".") { rustModuleIdentToKotlin(it.identText().replace('-', '_')) }
        headerContext.crateFnReturnTypes["$modSubpkg.$methodKt"]?.let { return it }
        val rawSegs = segs.map { it.identText() }
        val reexportedSegs = emitter.rewriteCrateRootAliasAndReexportSegments(rawSegs)
        val reexportSubpkg =
            reexportedSegs
                .dropLast(1)
                .dropWhile { it == "crate" || it == "self" || it == "super" }
                .joinToString(".")
        if (reexportSubpkg.isNotEmpty()) {
            headerContext.crateFnReturnTypes["$reexportSubpkg.$methodKt"]?.let { return it }
        }
        headerContext.crateFnReturnTypes[methodKt]?.let { return it }
        val leadCrateAlias = rawSegs.firstOrNull()?.replace('-', '_')
        val leadCrateNs =
            leadCrateAlias?.let { alias ->
                headerContext.crateNamespaces[alias] ?: headerContext.crateNamespaces[rustModuleIdentToKotlin(alias)]
            }
        if (leadCrateNs != null) {
            headerContext.externalCrateFnReturnTypes["$leadCrateNs.$methodKt"]?.let { return it }
            val subMod = reexportedSegs.drop(1).dropLast(1).joinToString(".") { rustModuleIdentToKotlin(it.replace('-', '_')) }
            if (subMod.isNotEmpty()) {
                headerContext.externalCrateFnReturnTypes["$leadCrateNs.$subMod.$methodKt"]?.let { return it }
            }
            headerContext.externalCrateFnReturnTypes.entries
                .firstOrNull { (key, _) -> key.startsWith("$leadCrateNs.") && key.endsWith(".$methodKt") }
                ?.value
                ?.let { return it }
        }
        return headerContext.externalCrateFnReturnTypes[methodKt]
    }

    private fun inferMethodCallType(expr: Expr.MethodCall): String? {
        val rawMethod = expr.method.toString().removePrefix("r#")
        if (rawMethod == "collect" && expr.args.isEmpty()) {
            val target = expr.firstTurbofishTypeArg()
            if (target != null && emitter.isRustOwnedStringType(target)) return emitter.renderType(target, selfTypeName)
            val targetHead = (target?.let(::unwrapSynType) as? SynType.Path)?.path?.lastIdentText()
            if (target == null || targetHead == "Vec") {
                val recvTy = emitter.inferExprRenderedType(expr.receiver, selfTypeName)?.removeSuffix("?")?.trim()
                val explicitVecElem =
                    (target?.let(::unwrapSynType) as? SynType.Path)
                        ?.path
                        ?.segments
                        ?.last()
                        ?.arguments
                        ?.let { it as? PathArguments.AngleBracketed }
                        ?.args
                        ?.toList()
                        ?.filterIsInstance<GenericArgument.TypeArg>()
                        ?.firstOrNull()
                        ?.type
                        ?.takeUnless { it is SynType.Infer }
                        ?.let { emitter.renderType(it, selfTypeName).trim() }
                val elemTy =
                    recvTy?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }
                        ?: explicitVecElem
                if (elemTy != null) return if (targetHead == "Vec") "Vec<$elemTy, Global>" else "MutableList<$elemTy>"
            }
        }
        if (expr.turbofish == null &&
            rawMethod in setOf("try_fold", "try_rfold", "spec_try_fold", "spec_try_rfold", "iter_try_fold", "iter_try_rfold", "try_map") &&
            expr.args.len() >= 1
        ) {
            val lastArg = emitter.unwrapParenOrGroupExpr(expr.args.toList().last()) as? Expr.Call
            val segs = (lastArg?.func?.let(emitter::unwrapParenOrGroupExpr) as? Expr.Path)?.path?.cleanIdentStrings()
            if (segs != null &&
                segs.takeLast(2) in setOf(listOf("NeverShortCircuit", "wrap_mut_1"), listOf("NeverShortCircuit", "wrap_mut_2"))
            ) {
                return "NeverShortCircuit<Any>"
            }
        }
        val lazyRecvType by lazy(LazyThreadSafetyMode.NONE) { emitter.inferExprRenderedType(expr.receiver, selfTypeName) }
        emitter.sourceReceiverMethodReturn(expr.receiver, rawMethod)?.let { retSyn ->
            val recvOwner =
                lazyRecvType
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.asKotlinRenderedType()
                    ?.simpleName
                    ?.takeIf { it.isNotEmpty() }
                    ?: selfTypeName?.headKotlinTypePath()
            if (recvOwner != null) {
                emitter.mutablePlaceReturnType(recvOwner, rawMethod)?.let { return it }
            }
            return emitter.renderType(retSyn, selfTypeName)
        }
        if (rawMethod == "clone" && expr.args.isEmpty()) {
            val unwrappedRecv = emitter.unwrapParenOrGroupExpr(expr.receiver)
            if (unwrappedRecv is Expr.Unary && unwrappedRecv.op is UnOp.Deref) {
                val innerTy = emitter.inferExprRenderedType(unwrappedRecv.expr, selfTypeName)?.removeSuffix("?")?.trim()
                emitter
                    .rustManuallyDropPayload(innerTy)
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.let { return it }
            }
        }
        if (rawMethod in setOf("get_unchecked", "get_unchecked_mut") && expr.args.len() == 1) {
            val arg0 = emitter.unwrapParenOrGroupExpr(expr.args.toList().first())
            val recvTy = lazyRecvType?.removeSuffix("?")?.trim()
            if (arg0 is Expr.Range && recvTy != null && (recvTy.startsWith("List<") || recvTy.startsWith("MutableList<"))) {
                return recvTy
            }
            if (arg0 !is Expr.Range &&
                recvTy != null &&
                (recvTy.startsWith("List<") || recvTy.startsWith("MutableList<") || recvTy.headKotlinTypePath() in PRIMITIVE_ARRAY_TYPES)
            ) {
                val arg0TyHead = emitter.inferExprRenderedType(arg0, selfTypeName)?.headKotlinTypePath()?.simpleKotlinTypeName()
                if (arg0TyHead == "IndexRange" || arg0TyHead == "Range" || arg0TyHead == "IntRange" || arg0TyHead == "UsizeRange") {
                    return recvTy
                }
                emitter.extractIndexedElementRenderedType(recvTy, selfTypeName)?.let { return it }
            }
            val ptrPointee = rawPointerPointeeType(recvTy)?.trim()
            if (arg0 !is Expr.Range && ptrPointee != null && (ptrPointee.startsWith("List<") || ptrPointee.startsWith("MutableList<"))) {
                emitter.extractIndexedElementRenderedType(ptrPointee, selfTypeName)?.let { return it }
            }
        }
        if (expr.turbofish == null && expr.args.len() == 1 && rawMethod in setOf("split_at", "split_at_mut", "split_at_checked", "split_at_mut_checked", "split_at_unchecked", "split_at_mut_unchecked", "chunks", "chunks_mut", "chunks_exact", "chunks_exact_mut")) {
            val recvTy = lazyRecvType?.removeSuffix("?")?.trim()
            val elemTy = recvTy?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }?.trim()
            if (elemTy != null && elemTy.isNotEmpty() &&
                (
                    recvTy.startsWith("List<") ||
                        recvTy.startsWith("MutableList<") ||
                        recvTy.startsWith("Vec<") ||
                        recvTy.headKotlinTypePath() in PRIMITIVE_ARRAY_TYPES ||
                        (!emitter.headerContext.rawAbiMode && recvTy.asKotlinRenderedType()?.simpleName in setOf("SliceRef", "SliceMut", "RustArray"))
                )
            ) {
                val isNativeSeqOrVec =
                    !emitter.headerContext.rawAbiMode &&
                        recvTy.asKotlinRenderedType()?.simpleName in setOf("SliceRef", "SliceMut", "RustArray", "Vec")
                val refTy = if (isNativeSeqOrVec) "SliceRef<$elemTy>" else "List<$elemTy>"
                val mutTy = if (isNativeSeqOrVec) "SliceMut<$elemTy>" else "MutableList<$elemTy>"
                return when (rawMethod) {
                    "split_at", "split_at_unchecked" -> "Pair<$refTy, $refTy>"
                    "split_at_mut", "split_at_mut_unchecked" -> "Pair<$mutTy, $mutTy>"
                    "split_at_checked" -> "Pair<$refTy, $refTy>?"
                    "split_at_mut_checked" -> "Pair<$mutTy, $mutTy>?"
                    "chunks" -> "Chunks<$elemTy>"
                    "chunks_mut" -> "ChunksMut<$elemTy>"
                    "chunks_exact" -> "ChunksExact<$elemTy>"
                    "chunks_exact_mut" -> "ChunksExactMut<$elemTy>"
                    else -> null
                }
            }
        }
        if (expr.args.isEmpty() && expr.turbofish == null) {
            if (rawMethod == "remainder") {
                val recvParsed = lazyRecvType?.removeSuffix("?")?.trim()?.asKotlinRenderedType()
                when (recvParsed?.simpleName) {
                    "ChunksExact", "RChunksExact" -> recvParsed.singleTypeArg?.trim()?.let { return if (emitter.headerContext.rawAbiMode) "List<$it>" else "SliceRef<$it>" }
                    "ChunksExactMut", "RChunksExactMut" -> recvParsed.singleTypeArg?.trim()?.let { return if (emitter.headerContext.rawAbiMode) "MutableList<$it>" else "SliceMut<$it>" }
                }
            }
            if (rawMethod == "ok") {
                val resArgs = lazyRecvType?.let { emitter.resolveEnclosingResultTypeArguments(it) }
                if (resArgs != null && resArgs.first.isNotEmpty() && resArgs.first != "*") {
                    return if (resArgs.first.endsWith("?")) resArgs.first else "${resArgs.first}?"
                }
            }
            val recvParsed = lazyRecvType?.removeSuffix("?")?.trim()?.asKotlinRenderedType()
            if (recvParsed?.simpleName == "Box" &&
                recvParsed.typeArgs.isNotEmpty() &&
                rawMethod in setOf("as_mut_ptr", "as_ptr") &&
                "Box" !in inspector.declaredTypeNames
            ) {
                val inner = recvParsed.typeArgs[0].trim()
                val pointee =
                    inner
                        .asKotlinRenderedType()
                        ?.takeIf { it.simpleName == "MaybeUninit" && it.typeArgs.size == 1 }
                        ?.typeArgs
                        ?.first()
                        ?.trim()
                        ?: inner
                return if (rawMethod == "as_mut_ptr") "MutPtr<$pointee>" else "ConstPtr<$pointee>"
            }
            if (rawMethod == "deref" || rawMethod == "deref_mut") {
                val cleanRecv = lazyRecvType?.removeSuffix("?")?.trim()
                if (!cleanRecv.isNullOrEmpty()) {
                    resolveDerefCallReturnType(rawMethod, cleanRecv)?.let { return it }
                }
            }
            if (rawMethod == "cast") {
                val cleanRecv = lazyRecvType?.removeSuffix("?")?.trim()
                val refInner = cleanRecv?.let(::mutableReferencePointeeType)?.removeSuffix("?")?.trim()
                val ptrHead = (refInner ?: cleanRecv)?.headKotlinTypePath()?.simpleKotlinTypeName()
                if (ptrHead == "MutPtr" || ptrHead == "ConstPtr") {
                    return ptrHead
                }
            }
            if (rawMethod in setOf("start_bound", "end_bound")) {
                val cleanRecv = lazyRecvType?.removeSuffix("?")?.trim()
                val rangeElem =
                    cleanRecv?.asKotlinRenderedType()?.singleArgOf("RangeBounds")
                        ?: cleanRecv?.headKotlinTypePath()?.let { tp ->
                            emitter.currentTypeParamTraitBounds[tp]
                                ?.firstNotNullOfOrNull { b -> b.asKotlinRenderedType()?.singleArgOf("RangeBounds") }
                        }
                if (!rangeElem.isNullOrEmpty()) {
                    return "Bound<$rangeElem>"
                }
            }
            if (recvParsed != null &&
                recvParsed.typeArgs.isNotEmpty() &&
                recvParsed.simpleName !in setOf("Option", "RustOption")
            ) {
                val recvOwner = emitter.resolveTypeAliasOwnerName(recvParsed.simpleName)
                val cleanRecv = lazyRecvType?.removeSuffix("?")?.trim().orEmpty()
                val mutablePlaceRet =
                    emitter.mutablePlaceReturnType(recvOwner, rawMethod)
                        ?: emitter.mutablePlaceReturnType(recvParsed.simpleName, rawMethod)
                if (mutablePlaceRet != null) {
                    val crateMethod =
                        CrateFnAstRegistry
                            .lookupMethod(headerContext.crateFnAstRegistryKey, recvOwner, rawMethod)
                            ?.takeIf { it.first.hasSelfReceiver() }
                    if (crateMethod != null) {
                        val formalTps =
                            crateMethod.third.params
                                .toList()
                                .filterIsInstance<GenericParam.TypeParam>()
                                .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                        if (formalTps.size == recvParsed.typeArgs.size && formalTps.isNotEmpty()) {
                            return substituteTypeParamsLexical(mutablePlaceRet, formalTps.zip(recvParsed.typeArgs).toMap())
                        }
                    }
                    return mutablePlaceRet
                }
                val sameFileOverloads =
                    emitter.file.items
                        .filterIsInstance<Item.Impl>()
                        .filter { !itemHasDocOnlyCfg(it) && it.traitPath == null }
                        .mapNotNull { impl ->
                            val directOwner = emitter.extractDirectOwnerTypeName(impl.selfType, impl.generics)
                            if (directOwner != recvOwner && directOwner != recvParsed.simpleName) return@mapNotNull null
                            val fn =
                                impl.items
                                    .filterIsInstance<ImplItem.Fn>()
                                    .firstOrNull { !implItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() && it.sig.cleanFnName() == rawMethod }
                                    ?: return@mapNotNull null
                            impl.selfType to Triple(fn.sig, fn.block, impl.generics)
                        }
                val crossFileOverloads =
                    CrateFnAstRegistry
                        .lookupMethodOverloads(headerContext.crateFnAstRegistryKey, recvOwner, rawMethod)
                        .filter { it.second.first.hasSelfReceiver() }
                val allOverloads = (sameFileOverloads + crossFileOverloads)
                fun matchSelfTemplate(
                    templateTy: String,
                    actualTy: String,
                    formalSet: Set<String>,
                    out: MutableMap<String, String>,
                ): Boolean {
                    val tClean = templateTy.trim().removeSuffix("?").trim()
                    val aRaw = actualTy.trim()
                    val aClean = aRaw.removeSuffix("?").trim()
                    if (tClean.isEmpty() || aClean.isEmpty()) return false
                    if (tClean in formalSet) {
                        val existing = out[tClean]
                        return if (existing != null) {
                            existing.simpleKotlinTypeName() == aClean.simpleKotlinTypeName()
                        } else {
                            out[tClean] = aRaw
                            true
                        }
                    }
                    val tParsed = tClean.asKotlinRenderedType() ?: return tClean.simpleKotlinTypeName() == aClean.simpleKotlinTypeName()
                    val aParsed = aClean.asKotlinRenderedType() ?: return tClean.simpleKotlinTypeName() == aClean.simpleKotlinTypeName()
                    if (tParsed.simpleName != aParsed.simpleName) return false
                    if (tParsed.typeArgs.size != aParsed.typeArgs.size) return false
                    for ((ta, aa) in tParsed.typeArgs.zip(aParsed.typeArgs)) {
                        if (!matchSelfTemplate(ta, aa, formalSet, out)) return false
                    }
                    return true
                }
                for ((implSelfSyn, candidateMethod) in allOverloads) {
                    val formalTps =
                        candidateMethod.third.params
                            .toList()
                            .filterIsInstance<GenericParam.TypeParam>()
                            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                    val retSyn = extractReturnSynType(candidateMethod.first.output) ?: continue
                    val formalSet = formalTps.toSet()
                    val savedExtraImports = emitter.extraTypePathImports.toList()
                    val savedImportedPkgs = emitter.importedSimpleNameToPkg.toMap()
                    val renderedImplSelf = emitter.renderType(implSelfSyn, selfTypeName).removeSuffix("?").trim()
                    val subst = linkedMapOf<String, String>()
                    val matched =
                        cleanRecv.isNotEmpty() &&
                            matchSelfTemplate(renderedImplSelf, cleanRecv, formalSet, subst)
                    if (!matched) {
                        emitter.extraTypePathImports.clear()
                        emitter.extraTypePathImports.addAll(savedExtraImports)
                        emitter.importedSimpleNameToPkg.clear()
                        emitter.importedSimpleNameToPkg.putAll(savedImportedPkgs)
                        continue
                    }
                    val renderedRet = emitter.renderType(retSyn, cleanRecv)
                    val substituted = if (subst.isNotEmpty()) substituteTypeParamsLexical(renderedRet, subst) else renderedRet
                    val remainingUnbound =
                        KotlinTokenWalker(substituted)
                            .collectFilteredIdentifiers()
                            .any { it in formalSet && it !in emitter.activeTypeParamNames && it !in subst }
                    if (!remainingUnbound &&
                        substituted.isNotEmpty() &&
                        substituted !in setOf("Any", "Any?", "*", "Target") &&
                        !substituted.endsWith(".Target")
                    ) {
                        return substituted
                    }
                    emitter.extraTypePathImports.clear()
                    emitter.extraTypePathImports.addAll(savedExtraImports)
                    emitter.importedSimpleNameToPkg.clear()
                    emitter.importedSimpleNameToPkg.putAll(savedImportedPkgs)
                }
                val crateMethod =
                    CrateFnAstRegistry
                        .lookupMethod(headerContext.crateFnAstRegistryKey, recvOwner, rawMethod)
                        ?.takeIf { it.first.hasSelfReceiver() }
                if (crateMethod != null) {
                    val formalTps =
                        crateMethod.third.params
                            .toList()
                            .filterIsInstance<GenericParam.TypeParam>()
                            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                    val retSyn = extractReturnSynType(crateMethod.first.output)
                    val unwrappedRetSyn =
                        retSyn?.let { raw ->
                            val u = unwrapSynType(raw)
                            if (u is SynType.Reference) unwrapSynType(u.elem) else u
                        }
                    val retSimple =
                        (unwrappedRetSyn as? SynType.Path)
                            ?.takeIf { it.qself == null && it.path.segments.len() == 1 }
                            ?.path
                            ?.lastKotlinTypeName()
                    if (retSimple != null && formalTps.size == recvParsed.typeArgs.size) {
                        val tpIdx = formalTps.indexOf(retSimple)
                        if (tpIdx >= 0) {
                            return recvParsed.typeArgs[tpIdx].trim()
                        }
                    }
                }
            }
            if (emitter.isStdOsStringCopy(lazyRecvType, rawMethod)) {
                return emitter.bindOrQualifyResolvedCrossSymbol(headerContext.stdOsTypePath("OsString"))
            }
            if (rawMethod == "into_string" && emitter.isRenderedStdOsType(lazyRecvType, "OsString")) {
                val owned = emitter.bindOrQualifyResolvedCrossSymbol(headerContext.ownedRustStringPath())
                val osString = emitter.bindOrQualifyResolvedCrossSymbol(headerContext.stdOsTypePath("OsString"))
                return "${emitter.sourceResultName()}<$owned, $osString>"
            }
            val stringMethod = rawMethod in RUST_STR_BORROWED_TRIM_METHODS || rawMethod in RUST_STR_OWNED_CASE_METHODS
            if (stringMethod && (emitter.isRenderedRustStr(lazyRecvType) || emitter.isRenderedRustOwnedString(lazyRecvType))) {
                if (rawMethod in RUST_STR_BORROWED_TRIM_METHODS) return emitter.kotlinBuiltinTypeName("String")
                return emitter.bindOrQualifyResolvedCrossSymbol(headerContext.ownedRustStringPath())
            }
            if (rawMethod == "to_string" && emitter.isRenderedRustParseIntError(lazyRecvType)) {
                return emitter.bindOrQualifyResolvedCrossSymbol(headerContext.ownedRustStringPath())
            }
        }
        if (rawMethod == "parse" && expr.args.isEmpty() && emitter.isRenderedRustOwnedString(lazyRecvType)) {
            val target = expr.firstTurbofishTypeArg()?.let { emitter.renderType(it, selfTypeName) }
            if (target != null && headerContext.rustIntParseProvider(target) != null) {
                val error = emitter.bindOrQualifyResolvedCrossSymbol(headerContext.rustParseIntErrorPath())
                return "${emitter.sourceResultName()}<$target, $error>"
            }
        }
        if (expr.args.isEmpty() && expr.turbofish == null && rawMethod in setOf("to_string", "to_owned") &&
            (
                emitter.isRenderedRustStr(lazyRecvType) || emitter.isRenderedRustOwnedString(lazyRecvType) ||
                    (rawMethod == "to_string" && emitter.hasRustToStringReceiver(lazyRecvType))
            )
        ) {
            return emitter.bindOrQualifyResolvedCrossSymbol(headerContext.ownedRustStringPath())
        }
        if (rawMethod in setOf("try_reserve", "try_reserve_exact") &&
            lazyRecvType
                ?.removeSuffix("?")
                ?.trim()
                ?.headKotlinTypePath()
                ?.simpleKotlinTypeName() == "Vec" &&
            "Vec" !in inspector.declaredTypeNames
        ) {
            val core = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            val alloc = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
            val result = emitter.bindOrQualifyResolvedCrossSymbol("$core.result.Result")
            val error = emitter.bindOrQualifyResolvedCrossSymbol("$alloc.collections.TryReserveError")
            return "$result<Unit, $error>"
        }
        if (rawMethod in setOf("as_str", "as_mut_vec", "try_reserve", "try_reserve_exact") && emitter.isRenderedRustOwnedString(lazyRecvType)) {
            when (rawMethod) {
                "as_str" -> return emitter.kotlinBuiltinTypeName("String")
                "as_mut_vec" -> {
                    val alloc = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
                    val vec = emitter.bindOrQualifyResolvedCrossSymbol("$alloc.vec.Vec")
                    val global = emitter.bindOrQualifyResolvedCrossSymbol("$alloc.alloc.Global")
                    return "$vec<UByte, $global>"
                }
                "try_reserve", "try_reserve_exact" -> {
                    val core = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                    val alloc = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
                    val result = emitter.bindOrQualifyResolvedCrossSymbol("$core.result.Result")
                    val error = emitter.bindOrQualifyResolvedCrossSymbol("$alloc.collections.TryReserveError")
                    return "$result<Unit, $error>"
                }
            }
        }
        if (expr.turbofish == null && emitter.currentTypeParamWitnessCalls.isNotEmpty()) {
            val witnessRecvTp = lazyRecvType?.removeSuffix("?")?.trim()
            if (witnessRecvTp != null && (witnessRecvTp to rawMethod) in emitter.currentTypeParamWitnessCalls) {
                val traitRetSyn =
                    emitter.currentTypeParamTraitBounds[witnessRecvTp]
                        .orEmpty()
                        .firstNotNullOfOrNull { tr ->
                            emitter.inspector.declaredTraitsByName[tr]
                                ?.items
                                ?.firstOrNull { it is TraitItem.Fn && it.sig.cleanFnName() == rawMethod }
                                ?.let { (it as TraitItem.Fn).sig.output as? ReturnType.TypeReturn }
                                ?.ty
                        }
                if (traitRetSyn != null) {
                    return emitter.renderType(traitRetSyn, selfTypeName = witnessRecvTp)
                }
            }
        }
        if ((rawMethod == "as_ptr" || rawMethod == "as_mut_ptr") && expr.args.isEmpty()) {
            val arrayLocal = emitter.sourceArrayLocal(expr.receiver)
            if (arrayLocal != null) {
                return registerCorePtrType(isMut = rawMethod == "as_mut_ptr", pointee = emitter.renderType(arrayLocal.second, selfTypeName))
            }
            val recvRendered = lazyRecvType
            if (rawMethod == "as_ptr" && recvRendered?.removePrefix("kotlin.")?.trim() == "String") {
                return registerCorePtrType(isMut = false, pointee = "Byte")
            }
            val recvBase = recvRendered?.headKotlinTypePath()
            if (recvBase == "NonNull" || recvBase?.endsWith(".NonNull") == true) {
                val parsedNn = recvRendered.removeSuffix("?").trim().asKotlinRenderedType()
                val nnElem =
                    parsedNn?.singleArgOf("NonNull")?.trim()?.takeIf { it.isNotEmpty() && it != "*" }
                        ?: run {
                            val fieldExpr = emitter.unwrapParenOrGroupExpr(expr.receiver) as? Expr.Field
                            val baseOwner = fieldExpr?.base?.let { emitter.inferExprRenderedType(it, selfTypeName) }?.simpleKotlinTypeName()
                            val fieldName = (fieldExpr?.member as? Member.Named)?.ident?.toString()?.let(::rustFieldIdentToKotlin)
                            val fieldSyn =
                                if (baseOwner != null && fieldName != null) {
                                    inspector.structFieldSynTypesByType[baseOwner]?.get(fieldName)
                                        ?: emitter.scopedAbiKeysForRenderedType(baseOwner).firstNotNullOfOrNull { scopedKey ->
                                            CrateFnAstRegistry.lookupStructFieldSynType(headerContext.crateFnAstRegistryKey, scopedKey, fieldName)
                                        }
                                        ?: CrateFnAstRegistry.lookupStructFieldSynType(headerContext.crateFnAstRegistryKey, baseOwner, fieldName)
                                } else {
                                    null
                                }
                            val nnArg =
                                (
                                    fieldSyn
                                        ?.let(::unwrapSynType)
                                        ?.unqualifiedPath()
                                        ?.segments
                                        ?.last()
                                        ?.arguments as? PathArguments.AngleBracketed
                                )?.args
                                    ?.toList()
                                    ?.filterIsInstance<GenericArgument.TypeArg>()
                                    ?.firstOrNull()
                                    ?.type
                            nnArg?.let { emitter.renderType(it, selfTypeName).trim() }
                        }
                if (!nnElem.isNullOrEmpty() &&
                    nnElem != "*" &&
                    (emitter.resolveNumericKind(nnElem) != null || nnElem in setOf("Boolean", "Char"))
                ) {
                    return registerCorePtrType(isMut = true, pointee = nnElem)
                }
            }
            if (recvBase != null && (recvBase in MUT_PTR_CONTAINER_BASES || MUT_PTR_CONTAINER_BASES.any { recvBase.endsWith(".$it") })) {
                return registerCorePtrType(isMut = true)
            }
            val elemRendered = recvRendered?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName) }
            if (elemRendered != null) {
                return registerCorePtrType(isMut = rawMethod == "as_mut_ptr", pointee = elemRendered)
            }
        }
        val recvIsSelf = (emitter.unwrapParenOrGroupExpr(expr.receiver) as? Expr.Path)?.path?.isIdent("self") == true
        if (recvIsSelf && !selfTypeName.isNullOrEmpty()) {
            val selfBase = selfTypeName.headKotlinTypePath().simpleKotlinTypeName()
            val traitDecl =
                emitter.currentEnclosingTraitDecl
                    ?: emitter.lookupDeclaredTraitAst(selfBase)
                    ?: emitter.currentTypeParamTraitBounds[selfBase]
                        ?.firstNotNullOfOrNull { emitter.lookupDeclaredTraitAst(it) }
            val traitFn =
                traitDecl
                    ?.items
                    ?.filterIsInstance<TraitItem.Fn>()
                    ?.firstOrNull { it.sig.cleanFnName() == rawMethod && it.sig.hasSelfReceiver() }
            if (traitFn != null) {
                val retSyn = extractReturnSynType(traitFn.sig.output)
                if (retSyn != null) {
                    val rendered = emitter.renderType(retSyn, selfTypeName).removeSuffix("?").trim()
                    if (rendered.isNotEmpty() && rendered != "Unit") return rendered
                }
            }
        }
        if (rawMethod == "into_inner" && expr.args.isEmpty()) {
            val parsedRecv = lazyRecvType?.removeSuffix("?")?.trim()?.asKotlinRenderedType()
            val unwrapped =
                parsedRecv?.singleArgOf("Rev", "Copied", "Cloned", "ManuallyDrop")
            if (!unwrapped.isNullOrEmpty()) return unwrapped
        }
        if (rawMethod == "by_ref" && expr.args.isEmpty()) {
            lazyRecvType
                ?.removeSuffix("?")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { return it }
        }
        if (rawMethod == "collect" && expr.args.isEmpty() && expr.turbofish != null) {
            val explicitTarget =
                expr.turbofish
                    ?.args
                    ?.toList()
                    ?.filterIsInstance<GenericArgument.TypeArg>()
                    ?.firstOrNull()
                    ?.type
                    ?.let { emitter.renderType(it, selfTypeName).trim() }
            if (explicitTarget != null && (explicitTarget == "Vec" || explicitTarget.startsWith("Vec<")) && "Vec" !in inspector.declaredTypeNames) {
                val explicitElem =
                    explicitTarget
                        .asKotlinRenderedType()
                        ?.typeArgs
                        ?.firstOrNull()
                        ?.trim()
                if (explicitElem != null && explicitElem != "_" && explicitElem != "*") {
                    return explicitTarget
                }
                val recvElem =
                    lazyRecvType
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.let { recvTy ->
                            emitter.extractIndexedElementRenderedType(recvTy, selfTypeName)
                                ?: recvTy.takeIf { it in emitter.activeTypeParamNames }?.let { tp ->
                                    emitter.currentTypeParamBoundTraitPaths[tp].orEmpty().firstNotNullOfOrNull { bp ->
                                        (
                                            bp.segments
                                                .toList()
                                                .lastOrNull()
                                                ?.arguments as? PathArguments.AngleBracketed
                                        )?.args
                                            ?.toList()
                                            ?.filterIsInstance<GenericArgument.AssocTypeArg>()
                                            ?.firstOrNull { it.assoc.ident.cleanIdent() == "Item" }
                                            ?.assoc
                                            ?.ty
                                            ?.let { emitter.renderType(it, selfTypeName).trim() }
                                    } ?: if ("Item" in emitter.activeTypeParamNames || "Item" in emitter.currentTraitAssocParamNames) "Item" else null
                                }
                        }
                if (!recvElem.isNullOrEmpty()) return "Vec<$recvElem, Global>"
            }
        }
        if (rawMethod == "spare_capacity_mut" && expr.args.isEmpty()) {
            val parsedRecv = lazyRecvType?.removeSuffix("?")?.trim()?.asKotlinRenderedType()
            if (parsedRecv != null && parsedRecv.simpleName == "Vec" && parsedRecv.typeArgs.isNotEmpty()) {
                val elem = parsedRecv.typeArgs[0].trim()
                if (elem.isNotEmpty()) return "MutableList<MaybeUninit<$elem>>"
            }
        }
        if (rawMethod in setOf("as_mut_slice", "as_slice") && expr.args.isEmpty()) {
            val recvRendered = lazyRecvType?.removeSuffix("?")?.trim()
            if (recvRendered != null && recvRendered.startsWith("MutableList<") && recvRendered.endsWith(">")) {
                return recvRendered
            }
        }
        if (rawMethod in ENDIAN_INT_METHODS && expr.args.isEmpty()) {
            return lazyRecvType ?: inferNumericKind(expr.receiver)?.let(emitter::numericKindToPureTypeName)
        }
        if (rawMethod == "then" && expr.args.size == 1 && lazyRecvType == "Boolean") {
            val arg0 = emitter.unwrapParenOrGroupExpr(expr.args.first()!!)
            val thenRet =
                when (arg0) {
                    is Expr.Closure -> emitter.inferExprRenderedType(arg0.body, selfTypeName)
                    is Expr.Path ->
                        if (arg0.qself == null) {
                            val pSegs = arg0.path.segments.toList()
                            when {
                                pSegs.size == 1 -> {
                                    val fnRaw = pSegs[0].cleanIdent()
                                    val fnKt = rustFunctionIdentToKotlin(fnRaw)
                                    val targetFn =
                                        emitter.sameFileUniqueTopFn(fnRaw)
                                            ?: CrateFnAstRegistry.lookupTopFn(headerContext.crateFnAstRegistryKey, fnRaw)
                                    when (val out = targetFn?.sig?.output) {
                                        is ReturnType.TypeReturn -> emitter.renderType(out.ty, selfTypeName)
                                        else -> headerContext.crateFnReturnTypes[fnKt]
                                    }
                                }
                                pSegs.size >= 2 -> {
                                    val penultRaw = pSegs[pSegs.size - 2].cleanIdent()
                                    val lastRaw = pSegs.last().cleanIdent()
                                    val ownerKt =
                                        when {
                                            penultRaw == "Self" -> selfTypeName?.headKotlinTypePath()
                                            penultRaw.firstOrNull()?.isUpperCase() == true -> rustTypeIdentToKotlin(penultRaw)
                                            else -> null
                                        }
                                    val mKt = rustFunctionIdentToKotlin(lastRaw)
                                    ownerKt?.let { ok ->
                                        resolveImplMethodReturnType(ok, mKt)
                                            ?: emitter.resolveMethodSignatureForOwner(ok, mKt)?.let { (resolved, sig) ->
                                                (sig.output as? ReturnType.TypeReturn)?.let { emitter.renderType(it.ty, resolved) }
                                            }
                                            ?: headerContext.crateFnReturnTypes["$ok.$mKt"]
                                    }
                                }
                                else -> null
                            }
                        } else {
                            null
                        }
                    else -> null
                }?.removeSuffix("?")?.trim()?.takeIf { it.isNotEmpty() && it != "Unit" }
            if (thenRet != null) return "$thenRet?"
        }
        if (!emitter.hasDeclaredOptionEnum() && expr.turbofish == null) {
            val optRecvTy = lazyRecvType
            val taggedPayload = taggedOptionPayloadType(optRecvTy)
            if (taggedPayload != null) {
                when {
                    (rawMethod == "is_some" || rawMethod == "is_none" || rawMethod == "is_some_and" || rawMethod == "is_none_or") ->
                        return "Boolean"
                    (rawMethod == "unwrap" || rawMethod == "unwrap_unchecked" || rawMethod == "unwrap_or_default") && expr.args.isEmpty() ->
                        return taggedPayload
                    (rawMethod in OPTION_UNWRAP_SINGLE_ARG_METHODS || rawMethod == "expect") && expr.args.size == 1 ->
                        return taggedPayload
                    (rawMethod == "or" || rawMethod == "or_else" || rawMethod == "xor" || rawMethod == "filter") && expr.args.size == 1 ->
                        return optRecvTy
                    (rawMethod == "as_deref" || rawMethod == "as_deref_mut") && expr.args.isEmpty() -> {
                        val derefTarget =
                            emitter
                                .resolveDirectDerefTarget(taggedPayload)
                                ?.takeIf { taggedPayload.headKotlinTypePath() != "CString" }
                        return if (derefTarget != null) "${emitter.peekSourceOptionName()}<$derefTarget>" else optRecvTy
                    }
                    (rawMethod in OPTION_ZERO_ARG_IDENTITY_METHODS || rawMethod == "take") && expr.args.isEmpty() ->
                        return optRecvTy
                    rawMethod == "replace" && expr.args.size == 1 ->
                        return optRecvTy
                    rawMethod == "flatten" && expr.args.isEmpty() ->
                        return taggedPayload
                    rawMethod == "map" && expr.args.size == 1 -> {
                        val firstArg = expr.args.first()
                        val closureExpr = if (firstArg != null) emitter.unwrapParenOrGroupExpr(firstArg) as? Expr.Closure else null
                        val cbTy = closureExpr?.let { emitter.inferTaggedOptionClosureReturnType(it, taggedPayload, selfTypeName) } ?: return null
                        return if (emitter.requiresTaggedOptionForInnerType(cbTy)) {
                            "${emitter.peekSourceOptionName()}<$cbTy>"
                        } else {
                            "$cbTy?"
                        }
                    }
                    rawMethod == "and_then" && expr.args.size == 1 -> {
                        val firstArg = expr.args.first()
                        val closureExpr = if (firstArg != null) emitter.unwrapParenOrGroupExpr(firstArg) as? Expr.Closure else null
                        return closureExpr?.let { emitter.inferTaggedOptionClosureReturnType(it, taggedPayload, selfTypeName) }
                    }
                }
            }
            val recvIsNullable = optRecvTy != null && optRecvTy.endsWith("?")
            if (recvIsNullable) {
                if (((rawMethod == "unwrap" || rawMethod == "unwrap_unchecked" || rawMethod == "unwrap_or_default") && expr.args.isEmpty()) ||
                    ((rawMethod == "expect" || rawMethod in OPTION_UNWRAP_SINGLE_ARG_METHODS) && expr.args.size == 1)
                ) {
                    return optRecvTy.removeSuffix("?")
                }
            }
            if (recvIsNullable || isKnownNullableOption(expr.receiver, "")) {
                when {
                    (rawMethod == "or" || rawMethod == "or_else" || rawMethod == "filter") && expr.args.size == 1 ->
                        return optRecvTy ?: "Any?"
                    (rawMethod == "as_deref" || rawMethod == "as_deref_mut") && expr.args.isEmpty() -> {
                        val innerTy = optRecvTy?.removeSuffix("?")?.trim()
                        val derefTarget =
                            innerTy
                                ?.let { emitter.resolveDirectDerefTarget(it) }
                                ?.takeIf { innerTy.headKotlinTypePath() != "CString" }
                        return if (derefTarget != null) "$derefTarget?" else (optRecvTy ?: "Any?")
                    }
                    rawMethod in OPTION_ZERO_ARG_IDENTITY_METHODS && expr.args.isEmpty() ->
                        return optRecvTy ?: "Any?"
                    rawMethod == "flatten" && expr.args.isEmpty() ->
                        return optRecvTy?.removeSuffix("?")?.let { inner -> if (inner.endsWith("?")) inner else "$inner?" } ?: "Any?"
                    rawMethod == "map" && expr.args.size == 1 -> {
                        val firstArg = expr.args.first()
                        val argPathLast =
                            firstArg
                                ?.let { emitter.unwrapParenOrGroupExpr(it) as? Expr.Path }
                                ?.takeIf { it.qself == null }
                                ?.path
                                ?.lastCleanIdent()
                        if (argPathLast == "Some" && "Some" !in inspector.declaredTypeNames) {
                            val elem = optRecvTy ?: "Any?"
                            return "${emitter.peekSourceOptionName()}<$elem>"
                        }
                        val closureExpr = if (firstArg != null) emitter.unwrapParenOrGroupExpr(firstArg) as? Expr.Closure else null
                        val payloadTy = optRecvTy?.removeSuffix("?")?.trim()?.takeIf { it.isNotEmpty() }
                        val rawCbTy =
                            closureExpr?.let { cb ->
                                if (payloadTy != null) {
                                    emitter.inferTaggedOptionClosureReturnType(cb, payloadTy, selfTypeName)
                                } else {
                                    emitter.inferExprRenderedType(cb.body, selfTypeName)?.trim()
                                }
                            }
                        if (rawCbTy != null && emitter.requiresTaggedOptionForInnerType(rawCbTy)) {
                            return "${emitter.peekSourceOptionName()}<$rawCbTy>"
                        }
                        val cbTy = rawCbTy?.removeSuffix("?") ?: "Any"
                        return "$cbTy?"
                    }
                    rawMethod == "and_then" && expr.args.size == 1 -> {
                        val firstArg = expr.args.first()
                        val closureExpr = if (firstArg != null) emitter.unwrapParenOrGroupExpr(firstArg) as? Expr.Closure else null
                        val payloadTy = optRecvTy?.removeSuffix("?")?.trim()?.takeIf { it.isNotEmpty() }
                        val rawCbTy =
                            closureExpr?.let { cb ->
                                if (payloadTy != null) {
                                    emitter.inferTaggedOptionClosureReturnType(cb, payloadTy, selfTypeName)
                                } else {
                                    emitter.inferExprRenderedType(cb.body, selfTypeName)?.trim()
                                }
                            }
                        if (rawCbTy != null && isTaggedCoreOptionRenderedType(rawCbTy)) {
                            return rawCbTy
                        }
                        val cbTy = rawCbTy?.removeSuffix("?") ?: "Any"
                        return "$cbTy?"
                    }
                }
            }
        }
        if (expr.turbofish == null) {
            val recvRendered = lazyRecvType?.removeSuffix("?")?.trim()
            if (rawMethod == "get" && expr.args.size == 1 && isMapRenderedType(recvRendered)) {
                val valueType = recvRendered.asKotlinRenderedType()?.typeArgs?.getOrNull(1)
                if (valueType != null && valueType != "*") return valueType.removeSuffix("?") + "?"
            }
            val resultOkTy =
                recvRendered?.let { rt ->
                    rustResultTypeArguments(rt)?.first ?: rt.asKotlinRenderedType()?.singleArgOf("Result", "RustResult")
                }
            if (resultOkTy != null) {
                if (((rawMethod == "unwrap" || rawMethod == "unwrap_unchecked" || rawMethod == "unwrap_or_default") && expr.args.isEmpty()) ||
                    ((rawMethod == "expect" || rawMethod in OPTION_UNWRAP_SINGLE_ARG_METHODS) && expr.args.size == 1)
                ) {
                    return resultOkTy
                }
                if (rawMethod == "ok" && expr.args.isEmpty()) {
                    return if (resultOkTy.endsWith("?")) resultOkTy else "$resultOkTy?"
                }
            }
            when {
                rawMethod == "get" && expr.args.isEmpty() && recvRendered?.headKotlinTypePath() == "AddressableLocal" -> {
                    val innerTy = recvRendered.asKotlinRenderedType()?.singleTypeArg?.trim()
                    return registerCorePtrType(isMut = true, pointee = innerTy)
                }
                rawMethod == "chars" && expr.args.isEmpty() && (recvRendered == "String" || recvRendered == "CharSequence") ->
                    return if (headerContext.scalarChar) "ArrayDeque<RustChar>" else "Sequence<Char>"
                rawMethod == "char_indices" && expr.args.isEmpty() && (recvRendered == "String" || recvRendered == "CharSequence") ->
                    return if (headerContext.scalarChar) "ArrayDeque<Pair<Usize, RustChar>>" else "ArrayDeque<Pair<Usize, Char>>"
                (recvRendered == "Chars" || recvRendered?.endsWith(".Chars") == true) && expr.args.isEmpty() ->
                    when (rawMethod) {
                        "next" -> return "Char?"
                        "as_str" -> return "String"
                        "clone" -> return "$coreNs.str.iter.Chars"
                        "enumerate" -> return "Iterator<Pair<Usize, Char>>"
                    }
                rawMethod == "to_digit" &&
                    expr.args.size == 1 &&
                    (recvRendered == "Char" || (emitter.unwrapParenOrGroupExpr(expr.receiver) as? Expr.Lit)?.lit is Lit.Char) ->
                    return "UInt?"
            }
            val recvSimple = recvRendered?.simpleKotlinTypeName()
            if (recvSimple != null && rawMethod in ATOMIC_VALUE_RETURNING_METHODS) {
                atomicOwnerValueRenderedType(recvSimple)?.let { return it }
            }
            if ((rawMethod == "get_or_init" || rawMethod == "get_or_try_init") && expr.args.size == 1) {
                val containerInner =
                    recvRendered
                        .asKotlinRenderedType()
                        ?.takeIf { it.headPath.substringAfterLast('.') in setOf("OnceLock", "OnceCell", "LazyLock") }
                        ?.typeArgs
                        ?.firstOrNull()
                        ?.trim()
                val arg0 = expr.args.first()?.let(emitter::unwrapParenOrGroupExpr)
                val callableReturnTy =
                    when (arg0) {
                        is Expr.Closure ->
                            extractReturnSynType(arg0.output)?.let { emitter.renderType(it, selfTypeName).trim() }
                                ?: emitter.inferExprRenderedType(arg0.body, selfTypeName)?.trim()
                        is Expr.Path ->
                            if (arg0.qself == null) {
                                val last = arg0.path.lastCleanIdent()
                                val kt = last?.let(::rustFunctionIdentToKotlin)
                                (last?.let { inspector.topLevelFnReturnSynTypes[it] } ?: kt?.let { inspector.topLevelFnReturnSynTypes[it] })
                                    ?.let { emitter.renderType(it, selfTypeName).trim() }
                            } else {
                                null
                            }
                        else -> null
                    }
                if (rawMethod == "get_or_init") {
                    (containerInner ?: callableReturnTy)?.let { return it }
                } else {
                    if (callableReturnTy != null) return callableReturnTy
                    if (containerInner != null) {
                        return if (emitter.usesTaggedCoreResult()) "${emitter.sourceResultName()}<$containerInner, *>" else containerInner
                    }
                }
            }
            if ((rawMethod == "map_or" && expr.args.size == 2) || (rawMethod == "unwrap_or" && expr.args.size == 1)) {
                emitter.inferExprRenderedType(expr.args[0], selfTypeName)?.takeIf { it.isNotBlank() && it != "Any?" }?.let { return it }
            }
            if (emitter.isFmtStringBuilderReceiver(expr.receiver, "", selfTypeName)) {
                FMT_DEBUG_BUILDER_RETURNS[rawMethod]?.let { return it }
            }
            if (recvRendered != null &&
                !emitter.isKnownTaggedOptionExpr(expr.receiver, "", selfTypeName) &&
                !emitter.isKnownNullableOptionExpr(expr.receiver, "", selfTypeName)
            ) {
                val elemTy = emitter.extractIndexedElementRenderedType(recvRendered, selfTypeName)?.trim()
                val recvSimple = recvRendered.asKotlinRenderedType()?.simpleName
                val isNativeSeqRecv = !emitter.headerContext.rawAbiMode && recvSimple in setOf("SliceRef", "SliceMut", "RustArray")
                val isNativeSeqOrVecRecv = isNativeSeqRecv || (!emitter.headerContext.rawAbiMode && recvSimple == "Vec")
                if (elemTy != null) {
                    when {
                        rawMethod == "into_iter" && expr.args.isEmpty() &&
                            (
                                recvRendered.asKotlinRenderedType()?.simpleName == "Iterable" ||
                                    (
                                        recvRendered in emitter.activeTypeParamNames &&
                                            emitter.currentTypeParamBoundTraitPaths[recvRendered].orEmpty().any {
                                                it.lastCleanIdent() == "IntoIterator"
                                            }
                                    )
                            ) ->
                            return "Iterator<$elemTy>"
                        rawMethod == "iter" && expr.args.isEmpty() && isNativeSeqRecv ->
                            return "Iter<$elemTy>"
                        rawMethod in setOf("iter", "iter_mut", "into_iter") && expr.args.isEmpty() ->
                            return "ArrayDeque<$elemTy>"
                        rawMethod == "map" && expr.args.size == 1 &&
                            !(
                                emitter.lookupDeclaredTraitAst("Iterator") != null &&
                                    (
                                        (
                                            recvRendered in emitter.activeTypeParamNames &&
                                                emitter.currentTypeParamTraitBounds[recvRendered].orEmpty().any {
                                                    it == "Iterator" || it == "DoubleEndedIterator" || it == "ExactSizeIterator"
                                                }
                                        ) ||
                                            recvRendered.simpleKotlinTypeName() == "Iterator" ||
                                            emitter.resolveConditionalTraitAdapterMethod(recvRendered.simpleKotlinTypeName(), "Iterator") == "asIterator"
                                    )
                            ) -> {
                            val closureExpr = expr.args.first()?.let(emitter::unwrapParenOrGroupExpr) as? Expr.Closure
                            val cbTy = closureExpr?.let { emitter.inferTaggedOptionClosureReturnType(it, elemTy, selfTypeName) }
                            if (!cbTy.isNullOrEmpty()) return "List<$cbTy>"
                        }
                        (rawMethod == "max" || rawMethod == "min") && expr.args.isEmpty() ->
                            return if (elemTy.endsWith("?")) elemTy else "$elemTy?"
                        (rawMethod == "find" || rawMethod == "rfind") && expr.args.size == 1 ->
                            return if (elemTy.endsWith("?")) elemTy else "$elemTy?"
                        (rawMethod == "next" || rawMethod == "next_back") && expr.args.isEmpty() ->
                            return if (elemTy.endsWith("?")) elemTy else "$elemTy?"
                        (rawMethod == "get" || rawMethod == "get_mut") &&
                            expr.args.size == 1 &&
                            !emitter.isRangeExprOrRangeValue(expr.args.first(), selfTypeName) ->
                            return if (elemTy.endsWith("?")) elemTy else "$elemTy?"
                        (rawMethod == "get" || rawMethod == "get_mut") &&
                            expr.args.size == 1 &&
                            emitter.isRangeExprOrRangeValue(expr.args.first(), selfTypeName) ->
                            return when {
                                isNativeSeqOrVecRecv -> if (rawMethod == "get_mut") "SliceMut<$elemTy>?" else "SliceRef<$elemTy>?"
                                rawMethod == "get_mut" -> "MutableList<$elemTy>?"
                                else -> "List<$elemTy>?"
                            }
                        (rawMethod == "first" || rawMethod == "first_mut" || rawMethod == "last" || rawMethod == "last_mut") &&
                            expr.args.isEmpty() ->
                            return if (elemTy.endsWith("?")) elemTy else "$elemTy?"
                        (rawMethod == "split_first" || rawMethod == "split_last") && expr.args.isEmpty() ->
                            return if (isNativeSeqOrVecRecv) "Pair<$elemTy, SliceRef<$elemTy>>?" else "Pair<$elemTy, List<$elemTy>>?"
                        (rawMethod == "split_first_mut" || rawMethod == "split_last_mut") && expr.args.isEmpty() ->
                            return if (isNativeSeqOrVecRecv) "Pair<$elemTy, SliceMut<$elemTy>>?" else "Pair<$elemTy, MutableList<$elemTy>>?"
                    }
                } else if (rawMethod in setOf("iter", "iter_mut") && expr.args.isEmpty()) {
                    val derefTarget = emitter.resolveDirectDerefTarget(recvRendered)
                    val derefElem =
                        derefTarget?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName)?.trim() }
                    if (derefElem != null) {
                        val isNativeDeref =
                            !emitter.headerContext.rawAbiMode &&
                                rawMethod == "iter" &&
                                derefTarget.asKotlinRenderedType()?.simpleName in setOf("SliceRef", "SliceMut", "RustArray")
                        return if (isNativeDeref) "Iter<$derefElem>" else "ArrayDeque<$derefElem>"
                    }
                }
            }
        }
        val sameFileMethodSig =
            lazyRecvType
                ?.removeSuffix("?")
                ?.trim()
                ?.simpleKotlinTypeName()
                ?.let { owner -> emitter.sameFileUniqueImplMethod(owner, rawMethod)?.first?.sig }
        if (sameFileMethodSig != null &&
            sameFileMethodSig.hasSelfReceiver() &&
            sameFileMethodSig.generics.params.none { it is GenericParam.TypeParam }
        ) {
            extractReturnSynType(sameFileMethodSig.output)?.let { retSyn ->
                val unwrappedRet = unwrapSynType(retSyn) as? SynType.Path
                if (unwrappedRet?.path?.lastCleanIdent() == "Option") {
                    return emitter.renderType(retSyn, selfTypeName)
                }
            }
        }
        val recvNumericKind =
            when (expr.receiver) {
                is Expr.Call, is Expr.MethodCall, is Expr.BlockExpr, is Expr.Unsafe, is Expr.If ->
                    lazyRecvType?.let(emitter::resolveNumericKind)
                else -> inferNumericKind(expr.receiver)
            }
        recvNumericKind?.let { concreteRecvKind ->
            emitter
                .inferPrimitiveOpReturnRenderedType(concreteRecvKind, rawMethod, expr.firstTurbofishTypeArg(), selfTypeName)
                ?.let { return it }
        }
        return when {
            rawMethod == "try_into" && expr.args.isEmpty() && emitter.usesTaggedCoreResult() -> {
                val explicitDst =
                    expr.firstTurbofishTypeArg()?.let { emitter.renderType(it, selfTypeName).removeSuffix("?").trim() }
                val targetHint =
                    explicitDst
                        ?: (emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType)
                            ?.let { rustResultTypeArguments(it)?.first ?: it }
                            ?.removeSuffix("?")
                            ?.trim()
                if (targetHint != null && emitter.resolveNumericKind(targetHint) != null) {
                    "${emitter.sourceResultName()}<$targetHint, *>"
                } else {
                    inferDeclaredOrCrateMethodReturn(expr, rawMethod, lazyRecvType ?: return null)
                }
            }
            rawMethod in RAW_POINTER_ARITH_METHODS && expr.args.size == 1 -> lazyRecvType
            rawMethod == "as_mut" &&
                expr.args.isEmpty() &&
                lazyRecvType
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.headKotlinTypePath()
                    ?.simpleKotlinTypeName() == "BorrowedCursor" -> {
                val elem =
                    lazyRecvType
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.asKotlinRenderedType()
                        ?.singleArgOf("BorrowedCursor") ?: "UByte"
                "MutableList<MaybeUninit<$elem>>"
            }
            rawMethod == "as_ref" && expr.args.isEmpty() && isArrayOrListType(lazyRecvType) -> lazyRecvType
            rawMethod == "as_mut" && expr.args.isEmpty() && lazyRecvType?.startsWith("MutableList<") == true -> lazyRecvType
            rawMethod == "as_mut" && expr.args.isEmpty() && liveArrayViewType(lazyRecvType?.trim()) != null -> liveArrayViewType(lazyRecvType?.trim())
            (rawMethod == "as_ref" || rawMethod == "as_mut") && expr.args.isEmpty() -> {
                val pointee = rawPointerPointeeType(lazyRecvType)
                if (pointee != null) {
                    if (pointee.endsWith("?")) pointee else "$pointee?"
                } else {
                    val parsedRecv = lazyRecvType?.removeSuffix("?")?.trim()?.asKotlinRenderedType()
                    val nonNullFieldPointee =
                        if (parsedRecv?.simpleName == "NonNull" && parsedRecv.typeArgs.isEmpty()) {
                            val fieldExpr = emitter.unwrapParenOrGroupExpr(expr.receiver) as? Expr.Field
                            val baseOwner = fieldExpr?.base?.let { emitter.inferExprRenderedType(it, selfTypeName) }?.simpleKotlinTypeName()
                            val fieldName = (fieldExpr?.member as? Member.Named)?.ident?.toString()?.let(::rustFieldIdentToKotlin)
                            val fieldSyn =
                                if (baseOwner != null && fieldName != null) {
                                    inspector.structFieldSynTypesByType[baseOwner]?.get(fieldName)
                                        ?: emitter.scopedAbiKeysForRenderedType(baseOwner).firstNotNullOfOrNull { scopedKey ->
                                            CrateFnAstRegistry.lookupStructFieldSynType(headerContext.crateFnAstRegistryKey, scopedKey, fieldName)
                                        }
                                        ?: CrateFnAstRegistry.lookupStructFieldSynType(headerContext.crateFnAstRegistryKey, baseOwner, fieldName)
                                } else {
                                    null
                                }
                            val nnArg =
                                (
                                    fieldSyn
                                        ?.let(::unwrapSynType)
                                        ?.unqualifiedPath()
                                        ?.segments
                                        ?.last()
                                        ?.arguments as? PathArguments.AngleBracketed
                                )?.args
                                    ?.toList()
                                    ?.filterIsInstance<GenericArgument.TypeArg>()
                                    ?.firstOrNull()
                                    ?.type
                            nnArg?.let { emitter.renderType(it, selfTypeName).trim() }
                        } else {
                            null
                        }
                    val nominalOwner = parsedRecv?.simpleName?.takeIf { it.isNotEmpty() }
                    val ktMethod = rustMethodIdentToKotlin(rawMethod)
                    val nominalAsRefReturn =
                        nominalOwner?.let { owner ->
                            emitter.sameFileUniqueImplMethod(owner, rawMethod)?.first?.sig?.output?.let { out ->
                                (out as? ReturnType.TypeReturn)?.ty?.let { retSyn ->
                                    emitter.renderType(retSyn, selfTypeName = owner).trim().takeIf { it.isNotEmpty() }
                                }
                            } ?: emitter.scopedAbiKeysForRenderedType(owner).firstNotNullOfOrNull { scopedKey ->
                                headerContext.crateFnReturnTypes["$scopedKey.$ktMethod"]
                            } ?: headerContext.crateFnReturnTypes["$owner.$ktMethod"]
                        }
                    parsedRecv
                        ?.singleArgOf("AsRef", "AsMut")
                        ?: parsedRecv?.singleArgOf("NonNull")
                        ?: nonNullFieldPointee
                        ?: parsedRecv?.singleArgOf("ArrayDeque")?.let { "List<$it>" }
                        ?: nominalAsRefReturn
                        ?: lazyRecvType?.trim()?.takeIf {
                            it.endsWith("?") ||
                                it in PRIMITIVE_ARRAY_TYPES ||
                                it.startsWith("List<") ||
                                it.startsWith("MutableList<")
                        }
                }
            }
            !emitter.hasCrateDeclaredTrait("Iterator") &&
                rawMethod == "rev" &&
                expr.args.isEmpty() &&
                (
                    emitter.unwrapParenOrGroupExpr(expr.receiver) is Expr.Range ||
                        lazyRecvType?.removeSuffix("?")?.trim()?.headKotlinTypePath() in
                        setOf("IntRange", "LongRange", "UIntRange", "ULongRange", "IntProgression", "LongProgression", "UIntProgression", "ULongProgression") ||
                        isPointerSizedRange(lazyRecvType)
                ) -> {
                val rangeHead = lazyRecvType?.removeSuffix("?")?.trim()?.headKotlinTypePath()
                val elemTy =
                    when (rangeHead) {
                        "LongRange", "LongProgression" -> "Long"
                        "UIntRange", "UIntProgression" -> "UInt"
                        "ULongRange", "ULongProgression" -> "ULong"
                        else -> rangeElement(rangeHead) ?: "Int"
                    }
                "ArrayDeque<$elemTy>"
            }
            rawMethod == "step_by" && expr.args.size == 1 && isPointerSizedRange(lazyRecvType) -> "${rangeElement(lazyRecvType)}Progression"
            !headerContext.rawAbiMode &&
                rawMethod == "iter" &&
                expr.args.isEmpty() &&
                lazyRecvType
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.asKotlinRenderedType()
                    ?.simpleName in setOf("SliceRef", "SliceMut", "RustArray") -> {
                val elemTy =
                    lazyRecvType!!
                        .removeSuffix("?")
                        .trim()
                        .asKotlinRenderedType()
                        ?.singleTypeArg
                        ?.trim()
                if (!elemTy.isNullOrEmpty()) "Iter<$elemTy>" else null
            }
            !headerContext.rawAbiMode &&
                !emitter.hasCrateDeclaredTrait("Iterator") &&
                rawMethod == "rev" &&
                expr.args.isEmpty() &&
                lazyRecvType
                    ?.removeSuffix("?")
                    ?.trim()
                    ?.asKotlinRenderedType()
                    ?.simpleName in setOf("Iter", "IterMut", "IntoIter", "Chunks", "ChunksExact", "Windows") -> {
                val innerIterCall = emitter.unwrapParenOrGroupExpr(expr.receiver) as? Expr.MethodCall
                val innerIsNativeSliceIter =
                    innerIterCall != null &&
                        innerIterCall.method.cleanIdent() == "iter" &&
                        innerIterCall.args.isEmpty() &&
                        innerIterCall.turbofish == null &&
                        emitter
                            .inferExprRenderedType(innerIterCall.receiver, selfTypeName)
                            ?.removeSuffix("?")
                            ?.trim()
                            ?.asKotlinRenderedType()
                            ?.simpleName in setOf("SliceRef", "SliceMut", "RustArray")
                if (innerIsNativeSliceIter) {
                    lazyRecvType!!.removeSuffix("?").trim()
                } else {
                    "Rev<${lazyRecvType!!.removeSuffix("?").trim()}>"
                }
            }
            !emitter.hasCrateDeclaredTrait("Iterator") &&
                rawMethod in setOf("filter", "take_while", "skip_while", "rev", "by_ref", "inspect", "take", "skip", "step_by", "enumerate", "find") &&
                lazyRecvType?.removeSuffix("?")?.trim()?.let { cleanR ->
                    val h = cleanR.headKotlinTypePath()
                    h in setOf("List", "MutableList", "ArrayDeque", "Iterable", "Iterator", "Sequence") && !lazyRecvType!!.endsWith("?")
                } == true -> {
                val cleanR = lazyRecvType!!.trim()
                val elemTy = emitter.extractIndexedElementRenderedType(cleanR, selfTypeName)?.trim()
                when {
                    elemTy.isNullOrEmpty() -> null
                    rawMethod == "enumerate" && expr.args.isEmpty() ->
                        if (cleanR.headKotlinTypePath() == "Iterator") "Sequence<Pair<Usize, $elemTy>>" else "List<Pair<Usize, $elemTy>>"
                    rawMethod == "find" && expr.args.size == 1 ->
                        if (elemTy.endsWith("?")) elemTy else "$elemTy?"
                    rawMethod == "rev" && expr.args.isEmpty() ->
                        "List<$elemTy>"
                    else -> cleanR
                }
            }
            rawMethod == "peekable" && expr.args.isEmpty() && !emitter.hasCrateDeclaredTrait("Iterator") ->
                lazyRecvType
                    ?.let { emitter.extractIndexedElementRenderedType(it, selfTypeName)?.trim() }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { "Peekable<*, $it>" }
            (rawMethod == "cast_mut" || rawMethod == "cast_const") && expr.args.isEmpty() -> {
                val recvTy = lazyRecvType
                val pointee = rawPointerPointeeType(recvTy)
                if (pointee != null) registerCorePtrType(isMut = rawMethod == "cast_mut", pointee = pointee) else recvTy
            }
            rawMethod == "wrapping_mul" && expr.args.size == 1 -> lazyRecvType
            (rawMethod == "to_be_bytes" || rawMethod == "to_le_bytes" || rawMethod == "to_ne_bytes") && expr.args.isEmpty() ->
                if (headerContext.rawAbiMode) "UByteArray" else "RustArray<UByte>"
            rawMethod == "as_bytes" && expr.args.isEmpty() ->
                if (headerContext.rawAbiMode || headerContext.finalClasses) "UByteArray" else "List<UByte>"
            (rawMethod == "to_bytes" || rawMethod == "to_bytes_with_nul") &&
                expr.args.isEmpty() &&
                (
                    lazyRecvType?.simpleKotlinTypeName() == "CStr" ||
                        inspector.instanceMethodsByType.values.none { rustFunctionIdentToKotlin(rawMethod) in it }
                ) -> "List<UByte>"
            rawMethod == "len" && expr.args.isEmpty() ->
                lazyRecvType?.let { inferDeclaredOrCrateMethodReturn(expr, rawMethod, it) } ?: if (headerContext.rawAbiMode) "Int" else "Usize"
            rawMethod == "size_hint" && expr.args.isEmpty() ->
                lazyRecvType?.let { inferDeclaredOrCrateMethodReturn(expr, rawMethod, it) }
                    ?: if (headerContext.rawAbiMode) "Pair<Int, Int?>" else "Pair<Usize, Usize?>"
            rawMethod == "count" && expr.args.isEmpty() && emitter.isCountOfCollection(expr, selfTypeName) -> "Usize"
            rawMethod == "to_bits" && expr.args.isEmpty() && recvNumericKind != null ->
                when (recvNumericKind) {
                    NumericKind.F16 -> "UShort"
                    NumericKind.F32 -> "UInt"
                    NumericKind.F128 -> "U128"
                    else -> "ULong"
                }
            (rawMethod == "to_lowercase" || rawMethod == "to_uppercase") &&
                expr.args.isEmpty() &&
                inspector.instanceMethodsByType.values.none { rustFunctionIdentToKotlin(rawMethod) in it } -> "String"
            (rawMethod == "trim_start_matches" || rawMethod == "trim_end_matches" || rawMethod == "trim_matches") &&
                expr.args.size == 1 &&
                (lazyRecvType?.removeSuffix("?")?.trim() == "String" || lazyRecvType == null) &&
                inspector.instanceMethodsByType.values.none { rustFunctionIdentToKotlin(rawMethod) in it } -> "String"
            (rawMethod == "split_once" || rawMethod == "rsplit_once") && expr.args.size == 1 -> "Pair<String, String>?"
            rawMethod == "as_str" && expr.args.isEmpty() && inspector.instanceMethodsByType.values.none { "asStr" in it } -> "String"
            (rawMethod == "to_string" || rawMethod == "to_string_lossy") &&
                expr.args.isEmpty() &&
                inspector.instanceMethodsByType.values.none { rustFunctionIdentToKotlin(rawMethod) in it } -> "String"
            rawMethod == "to_owned" &&
                expr.args.isEmpty() &&
                lazyRecvType?.removeSuffix("?")?.trim() == "String" -> "String"
            (rawMethod == "ok_or" || rawMethod == "ok_or_else") && expr.args.size == 1 ->
                if (emitter.usesTaggedCoreResult()) {
                    val okInner = lazyRecvType?.removeSuffix("?")?.trim() ?: "*"
                    val errExpr =
                        if (rawMethod == "ok_or_else") {
                            (emitter.unwrapParenOrGroupExpr(expr.args[0]) as? Expr.Closure)?.body
                        } else {
                            expr.args[0]
                        }
                    val errInner = errExpr?.let { emitter.inferExprRenderedType(it, selfTypeName)?.trim() } ?: "*"
                    "${emitter.sourceResultName()}<$okInner, $errInner>"
                } else {
                    "Result<*>"
                }
            rawMethod == "clone" && expr.args.isEmpty() -> lazyRecvType
            (rawMethod == "cloned" || rawMethod == "copied") && expr.args.isEmpty() ->
                lazyRecvType?.let { inferDeclaredOrCrateMethodReturn(expr, rawMethod, it) } ?: lazyRecvType
            rawMethod == "cast" && expr.args.isEmpty() -> {
                val recvTy = lazyRecvType
                val recvHead =
                    recvTy
                        ?.trim()
                        ?.removeSuffix("?")
                        ?.headKotlinTypePath()
                        ?.substringAfterLast('.')
                if (rawPointerPointeeType(recvTy) != null || recvHead == "ConstPtr" || recvHead == "MutPtr") {
                    val isMut = isMutRawPointerRenderedType(recvTy) || recvHead == "MutPtr"
                    val destination = expr.firstTurbofishTypeArg()
                    destination?.let { registerCorePtrType(isMut = isMut, pointee = emitter.renderType(it, selfTypeName)) }
                        ?: run {
                            registerCorePtrType(isMut = isMut)
                            val candidate = emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType
                            val candHead =
                                candidate
                                    ?.trim()
                                    ?.removeSuffix("?")
                                    ?.headKotlinTypePath()
                                    ?.substringAfterLast('.')
                            if (rawPointerPointeeType(candidate) != null || candHead == "ConstPtr" || candHead == "MutPtr") {
                                candidate
                            } else {
                                recvTy
                            }
                        }
                } else {
                    recvTy
                }
            }
            else -> {
                if (((rawMethod == "unwrap" || rawMethod == "unwrap_unchecked") && expr.args.isEmpty()) ||
                    (rawMethod == "expect" && expr.args.size == 1)
                ) {
                    val recvHead = lazyRecvType?.removeSuffix("?")?.trim()?.headKotlinTypePath()
                    if (recvHead in STDLIB_SINGLE_ARG_DEREF_GUARDS && recvHead !in inspector.declaredTypeNames) {
                        return lazyRecvType
                    }
                }
                if (expr.turbofish == null && expr.args.isEmpty()) {
                    lazyRecvType
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.let { recvClean ->
                            emitter.walkLocalAliasChain(recvClean, selfTypeName, includeCrateDefaults = true) { parsedRecv ->
                                val recvHead = parsedRecv.headPath.simpleKotlinTypeName()
                                val singleArg =
                                    parsedRecv.typeArgs
                                        .singleOrNull()
                                        ?.trim()
                                        ?.takeIf { it.isNotEmpty() && it != "*" }
                                val effectiveParsed =
                                    if (recvHead in STDLIB_SINGLE_ARG_DEREF_GUARDS &&
                                        recvHead !in inspector.declaredTypeNames &&
                                        singleArg != null
                                    ) {
                                        singleArg.asKotlinRenderedType() ?: parsedRecv
                                    } else {
                                        parsedRecv
                                    }
                                val effHead = effectiveParsed.headPath.simpleKotlinTypeName()
                                val effSingleArg =
                                    effectiveParsed.typeArgs
                                        .singleOrNull()
                                        ?.trim()
                                        ?.takeIf { it.isNotEmpty() && it != "*" }
                                when {
                                    rawMethod == "get" && effHead in setOf("SyncUnsafeCell", "UnsafeCell") && effSingleArg != null ->
                                        registerCorePtrType(isMut = true, pointee = effSingleArg)
                                    rawMethod == "as_ptr" && effHead in setOf("Cell", "RefCell") && effSingleArg != null ->
                                        "kotlin.reflect.KMutableProperty0<$effSingleArg>"
                                    rawMethod in setOf("read", "read_unaligned", "read_volatile") ->
                                        rawPointerPointeeType(effectiveParsed.nonNullText)
                                            ?.trim()
                                            ?.takeIf { it.isNotEmpty() && it != "*" && it != "CVoid" }
                                    rawMethod == "lock" && effHead == "Mutex" && effSingleArg != null ->
                                        if (emitter.isStdPoisonLockContext("Mutex")) {
                                            "${emitter.sourceResultName()}<MutexGuard<$effSingleArg>, PoisonError<MutexGuard<$effSingleArg>>>"
                                        } else {
                                            "MutexGuard<$effSingleArg>"
                                        }
                                    rawMethod == "lock" && effHead == "ReentrantLock" && effSingleArg != null ->
                                        "ReentrantLockGuard<$effSingleArg>"
                                    rawMethod in setOf("read", "try_read") && effHead == "RwLock" && effSingleArg != null ->
                                        if (rawMethod == "read" && emitter.isStdPoisonLockContext("RwLock")) {
                                            "${emitter.sourceResultName()}<RwLockReadGuard<$effSingleArg>, PoisonError<RwLockReadGuard<$effSingleArg>>>"
                                        } else {
                                            "RwLockReadGuard<$effSingleArg>"
                                        }
                                    rawMethod in setOf("write", "try_write") && effHead == "RwLock" && effSingleArg != null ->
                                        if (rawMethod == "write" && emitter.isStdPoisonLockContext("RwLock")) {
                                            "${emitter.sourceResultName()}<RwLockWriteGuard<$effSingleArg>, PoisonError<RwLockWriteGuard<$effSingleArg>>>"
                                        } else {
                                            "RwLockWriteGuard<$effSingleArg>"
                                        }
                                    rawMethod == "borrow" && effHead == "RefCell" && effSingleArg != null ->
                                        "Ref<$effSingleArg>"
                                    rawMethod == "borrow_mut" && effHead == "RefCell" && effSingleArg != null ->
                                        "RefMut<$effSingleArg>"
                                    rawMethod in setOf("assume_init", "assume_init_read") && effHead == "MaybeUninit" && effSingleArg != null ->
                                        effSingleArg
                                    else -> null
                                }
                            }
                        }?.let { return it }
                }
                inferDeclaredOrCrateMethodReturn(expr, rawMethod, lazyRecvType ?: return null)
            }
        }
    }

    private fun resolveDerefCallReturnType(
        rawMethod: String,
        recvTy: String,
    ): String? {
        val derefTarget = emitter.resolveDirectDerefTarget(recvTy) ?: return null
        val cleanTarget = derefTarget.removeSuffix("?").trim()
        if (cleanTarget.isEmpty() || cleanTarget == "Target" || cleanTarget.endsWith(".Target")) return null
        return if (rawMethod == "deref_mut" && cleanTarget.startsWith("List<")) {
            "MutableList<${cleanTarget.removePrefix("List<")}"
        } else {
            cleanTarget
        }
    }

    private fun resolveBareMethodAssocReturn(
        ownerKt: String,
        recvTy: String,
        rawRet: String?,
    ): String? {
        val trimmed = rawRet?.trim() ?: return null
        val builtinNames =
            setOf(
                "Unit",
                "Any",
                "String",
                "Boolean",
                "Char",
                "Byte",
                "Short",
                "Int",
                "Long",
                "UByte",
                "UShort",
                "UInt",
                "ULong",
                "Isize",
                "Usize",
                "I128",
                "U128",
                "Float",
                "Double",
                "Nothing",
            )
        val isBareAssocCandidate =
            trimmed.isNotEmpty() &&
                trimmed.first().isUpperCase() &&
                trimmed.all { it.isLetterOrDigit() || it == '_' } &&
                trimmed !in emitter.inspector.declaredTypeNames &&
                trimmed !in emitter.activeTypeParamNames &&
                trimmed !in builtinNames
        if (isBareAssocCandidate) {
            emitter.resolveOwnerAssocTypeForLifting(ownerKt, trimmed, recvTy)?.let { return it }
        }
        return trimmed
    }

    private fun inferDeclaredOrCrateMethodReturn(
        expr: Expr.MethodCall,
        rawMethod: String,
        receiverType: String,
    ): String? {
        var curRecv = receiverType
        val visited = hashSetOf<String>()
        repeat(5) {
            val cleanCur = curRecv.removeSuffix("?").trim()
            if (!visited.add(cleanCur)) return null
            inferDeclaredOrCrateMethodReturnDirect(expr, rawMethod, curRecv)?.let { rawRet ->
                val ownerForAssoc = cleanCur.asKotlinRenderedType()?.simpleName.orEmpty()
                return if (ownerForAssoc.isNotEmpty()) {
                    resolveBareMethodAssocReturn(ownerForAssoc, cleanCur, rawRet)
                } else {
                    rawRet
                }
            }
            curRecv = emitter.resolveDirectDerefTarget(cleanCur) ?: return null
        }
        return null
    }

    private fun inferDeclaredOrCrateMethodReturnDirect(
        expr: Expr.MethodCall,
        rawMethod: String,
        receiverType: String,
    ): String? {
        val recvTy =
            (
                mutableReferencePointeeType(receiverType)
                    ?: mutablePlaceValueType(receiverType)
                    ?: refCellGuardPointeeType(receiverType)
                    ?: receiverType
            ).removeSuffix("?")
                .trim()
        val recvParsed = recvTy.asKotlinRenderedType()
        if (isMapRenderedType(recvTy) &&
            (rawMethod == "get" || rawMethod == "get_mut" || rawMethod == "remove") &&
            expr.args.size == 1
        ) {
            val valTy = recvParsed?.pairTypeArgs?.second
            if (!valTy.isNullOrEmpty() && valTy != "*") return "$valTy?"
        }
        val rawOwnerKt = recvParsed?.simpleName.orEmpty()
        if (rawOwnerKt.isEmpty()) return null
        val ownerKt = emitter.resolveTypeAliasOwnerName(rawOwnerKt)
        val methodKt = rustFunctionIdentToKotlin(rawMethod)
        emitter.mutablePlaceReturnType(rawOwnerKt, rawMethod)?.let { return it }
        if (ownerKt != rawOwnerKt) {
            emitter.mutablePlaceReturnType(ownerKt, rawMethod)?.let { return it }
        }
        if ((rawMethod == "deref" || rawMethod == "deref_mut") && expr.args.isEmpty()) {
            resolveDerefCallReturnType(rawMethod, recvTy)?.let { return it }
        }
        val explicitMethodTypeArgs =
            expr.turbofish
                ?.args
                ?.toList()
                ?.filterIsInstance<GenericArgument.TypeArg>()
                ?.map { it.type }
                .orEmpty()
        if (rawOwnerKt !in emitter.activeTypeParamNames) {
            if (!expr.args.isEmpty()) {
                val genericMethodSig =
                    emitter.resolveMethodSignatureForOwner(rawOwnerKt, methodKt)
                        ?: if (ownerKt != rawOwnerKt) emitter.resolveMethodSignatureForOwner(ownerKt, methodKt) else null
                if (genericMethodSig != null &&
                    genericMethodSig.second.generics.params
                        .any { it is GenericParam.TypeParam }
                ) {
                    emitter
                        .substituteCallReturnType(
                            sig = genericMethodSig.second,
                            implGenerics = null,
                            implSelfType = null,
                            explicitTypeArgs = explicitMethodTypeArgs,
                            callArgs = expr.args.toList(),
                            selfTypeName = recvTy,
                        )?.let { substituted ->
                            if ('*' !in substituted) return substituted
                        }
                }
            }
            resolveImplMethodReturnType(rawOwnerKt, methodKt, fallbackSelfType = recvTy)?.let { resolvedImplRet ->
                if (explicitMethodTypeArgs.isEmpty()) return resolvedImplRet
            }
            if (ownerKt != rawOwnerKt) {
                resolveImplMethodReturnType(ownerKt, methodKt, fallbackSelfType = recvTy)?.let { resolvedImplRet ->
                    if (explicitMethodTypeArgs.isEmpty()) return resolvedImplRet
                }
            }
            emitter.resolveBorrowedSliceMethod(rawMethod, recvTy)?.sig?.let { sliceSig ->
                extractReturnSynType(sliceSig.output)?.let { retSyn ->
                    val rendered = emitter.renderType(retSyn, selfTypeName = null).trim()
                    if (rendered.isNotEmpty() && rendered != "Unit") return rendered
                }
            }
        }
        if (rawOwnerKt !in emitter.activeTypeParamNames) {
            val crateMethodSig =
                emitter.scopedAbiKeysForRenderedType(recvTy).firstNotNullOfOrNull { scopedKey ->
                    CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, scopedKey, rawMethod)
                        ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, scopedKey, methodKt)
                }
                    ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, rawOwnerKt, rawMethod)
                    ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, rawOwnerKt, methodKt)
                    ?: if (ownerKt != rawOwnerKt) {
                        CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, ownerKt, rawMethod)
                            ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, ownerKt, methodKt)
                    } else {
                        null
                    }
            if (crateMethodSig != null && (explicitMethodTypeArgs.isNotEmpty() || recvParsed?.typeArgs?.isNotEmpty() == true)) {
                emitter
                    .substituteCallReturnType(
                        sig = crateMethodSig.first,
                        implGenerics = crateMethodSig.third,
                        implSelfType = null,
                        explicitTypeArgs =
                            run {
                                val recvArgCount = crateMethodSig.third.params.count { it is GenericParam.TypeParam }
                                val syntheticRecvArgs =
                                    if (recvArgCount > 0 && recvParsed != null && recvParsed.typeArgs.size == recvArgCount) {
                                        recvParsed.typeArgs.mapNotNull(::renderedKotlinTypeToSynType)
                                    } else {
                                        emptyList()
                                    }
                                if (recvArgCount > 0 && syntheticRecvArgs.size == recvArgCount) {
                                    syntheticRecvArgs + explicitMethodTypeArgs
                                } else {
                                    explicitMethodTypeArgs
                                }
                            },
                        callArgs = expr.args.toList(),
                        selfTypeName = recvTy,
                    )?.let { substituted ->
                        if ('*' !in substituted) return substituted
                    }
            }
            emitter.scopedAbiKeysForRenderedType(recvTy).firstNotNullOfOrNull { headerContext.crateFnReturnTypes["$it.$methodKt"] }?.let { return it }
            headerContext.crateFnReturnTypes["$rawOwnerKt.$methodKt"]?.let { return it }
            if (ownerKt != rawOwnerKt) {
                headerContext.crateFnReturnTypes["$ownerKt.$methodKt"]?.let { return it }
            }
            fun substituteExternalOwnerRet(ownerName: String, rawRet: String): String {
                val formalTps = headerContext.externalCrateClassTypeParams[ownerName] ?: return rawRet
                val actualArgs = recvParsed?.typeArgs ?: return rawRet
                if (formalTps.isEmpty() || formalTps.size != actualArgs.size) return rawRet
                val subst =
                    buildMap {
                        for ((formal, actual) in formalTps.zip(actualArgs)) {
                            val cleanActual = actual.trim()
                            if (formal != cleanActual && cleanActual.isNotEmpty() && cleanActual != "*") {
                                put(formal, cleanActual)
                            }
                        }
                    }
                return if (subst.isNotEmpty()) substituteTypeParamsLexical(rawRet, subst) else rawRet
            }
            headerContext.externalCrateFnReturnTypes["$rawOwnerKt.$methodKt"]?.let { return substituteExternalOwnerRet(rawOwnerKt, it) }
            if (ownerKt != rawOwnerKt) {
                headerContext.externalCrateFnReturnTypes["$ownerKt.$methodKt"]?.let { return substituteExternalOwnerRet(ownerKt, it) }
            }
        }
        if (rawOwnerKt !in emitter.activeTypeParamNames) {
            (
                emitter.resolveMethodSignatureForOwner(rawOwnerKt, methodKt)
                    ?: if (ownerKt != rawOwnerKt) emitter.resolveMethodSignatureForOwner(ownerKt, methodKt) else null
            )?.let { (_, sig) ->
                if (explicitMethodTypeArgs.isNotEmpty()) {
                    emitter
                        .substituteCallReturnType(
                            sig = sig,
                            implGenerics = null,
                            implSelfType = null,
                            explicitTypeArgs = explicitMethodTypeArgs,
                            callArgs = expr.args.toList(),
                            selfTypeName = recvTy,
                        )?.let { return it }
                }
                extractReturnSynType(sig.output)?.let { retSyn ->
                    return emitter.renderType(retSyn, selfTypeName = recvTy.takeIf { '<' in it } ?: ownerKt)
                }
            }
        }
        val enclosingTrait = emitter.currentEnclosingTraitDecl
        if (enclosingTrait != null &&
            (
                emitter.unwrapParenOrGroupExpr(expr.receiver).let { it is Expr.Path && it.qself == null && it.path.isIdent("self") } ||
                    ownerKt == rustTypeIdentToKotlin(enclosingTrait.ident.toString())
            )
        ) {
            enclosingTrait.items
                .filterIsInstance<TraitItem.Fn>()
                .firstOrNull { rustFunctionIdentToKotlin(it.sig.ident.toString()) == methodKt }
                ?.let { tFn -> extractReturnSynType(tFn.sig.output) }
                ?.let { retSyn ->
                    return emitter.renderType(retSyn, selfTypeName = recvTy.takeIf { '<' in it } ?: ownerKt)
                }
        }
        if (rawOwnerKt !in emitter.activeTypeParamNames) {
            emitter.sameFileUniqueMethodWitnessTarget(ownerKt, rawMethod)?.let { (sig, _, ownerGen) ->
                emitter
                    .substituteCallReturnType(
                        sig = sig,
                        implGenerics = ownerGen,
                        implSelfType = null,
                        explicitTypeArgs = explicitMethodTypeArgs,
                        callArgs = expr.args.toList(),
                        selfTypeName = recvTy,
                    )?.let { return it }
                extractReturnSynType(sig.output)?.let { retSyn ->
                    return emitter.renderType(retSyn, selfTypeName = recvTy)
                }
            }
        }
        if (rawOwnerKt in emitter.activeTypeParamNames) {
            val visitedTraits = hashSetOf<String>()
            val queue = ArrayDeque<String>()
            emitter.currentTypeParamTraitBounds[rawOwnerKt].orEmpty().forEach(queue::addLast)
            while (queue.isNotEmpty()) {
                val trKt = queue.removeFirst()
                if (!visitedTraits.add(trKt)) continue
                val trDecl = emitter.lookupDeclaredTraitAst(trKt)
                val tFn =
                    trDecl
                        ?.items
                        ?.filterIsInstance<TraitItem.Fn>()
                        ?.firstOrNull { !traitItemHasDocOnlyCfg(it) && it.sig.hasSelfReceiver() && it.sig.cleanFnName() == rawMethod }
                if (tFn != null) {
                    extractReturnSynType(tFn.sig.output)?.let { retSyn ->
                        return emitter.renderType(retSyn, selfTypeName = recvTy)
                    }
                }
                headerContext.crateFnReturnTypes["$trKt.$methodKt"]?.let { return it }
                trDecl?.supertraits?.toList().orEmpty().forEach { b ->
                    (b as? TypeParamBound.Trait)
                        ?.takeIf { it.maybe == null }
                        ?.path
                        ?.lastKotlinTypeName()
                        ?.let(queue::addLast)
                }
            }
        }
        return null
    }

    private fun resolveImplMethodReturnType(
        ownerKt: String,
        methodKt: String,
        fallbackSelfType: String = ownerKt,
    ): String? {
        val retSyn = inspector.implMethodReturnSynTypes[ownerKt to methodKt] ?: return null
        val ownerSyn = inspector.implMethodOwnerSynTypes[ownerKt to methodKt]
        val hasConcreteFallback = fallbackSelfType != ownerKt && fallbackSelfType.startsWith("$ownerKt<")
        val resolvedSelf =
            if (hasConcreteFallback) {
                fallbackSelfType
            } else if (ownerSyn != null) {
                val baseRendered = emitter.renderType(ownerSyn, ownerKt)
                val defaultArgs = inspector.typeDefaultArgsByType[ownerKt].orEmpty()
                val seg = (unwrapSynType(ownerSyn) as? SynType.Path)?.path?.segments?.last()
                val suppliedTypeArgCount =
                    (seg?.arguments as? PathArguments.AngleBracketed)
                        ?.args
                        ?.toList()
                        ?.count { it is GenericArgument.TypeArg } ?: 0
                if (suppliedTypeArgCount < defaultArgs.size && defaultArgs.drop(suppliedTypeArgCount).all { it.second != null }) {
                    val omittedRendered = defaultArgs.drop(suppliedTypeArgCount).map { emitter.renderType(it.second!!, baseRendered) }
                    if (baseRendered.endsWith(">")) {
                        "${baseRendered.dropLast(1)}, ${omittedRendered.joinToString(", ")}>"
                    } else {
                        "$baseRendered<${omittedRendered.joinToString(", ")}>"
                    }
                } else {
                    baseRendered
                }
            } else {
                fallbackSelfType
            }
        return emitter.renderType(retSyn, resolvedSelf)
    }

    private fun inferTupleElemType(elem: Expr): String? =
        emitter.inferExprRenderedType(elem, selfTypeName)
            ?: inferNumericKind(elem)?.let(emitter::numericKindToPureTypeName)
            ?: when ((emitter.unwrapParenOrGroupExpr(elem) as? Expr.Lit)?.lit) {
                is Lit.Int -> "Int"
                is Lit.Float -> "Double"
                is Lit.Bool -> "Boolean"
                is Lit.Str -> "String"
                is Lit.Char -> "Char"
                else -> null
            }

    private fun inferTupleType(expr: Expr.Tuple): String? {
        val elems = expr.elems.toList()
        return when (elems.size) {
            0 -> "Unit"
            1 -> inferTupleElemType(elems[0])
            2 -> {
                val t0 = inferTupleElemType(elems[0])
                val t1 = inferTupleElemType(elems[1])
                val pairType = if ("Pair" in inspector.declaredTypeNames) "kotlin.Pair" else "Pair"
                if (t0 != null || t1 != null) "$pairType<${t0 ?: "Any?"}, ${t1 ?: "Any?"}>" else null
            }
            3 -> {
                val t0 = inferTupleElemType(elems[0])
                val t1 = inferTupleElemType(elems[1])
                val t2 = inferTupleElemType(elems[2])
                val tripleType = if ("Triple" in inspector.declaredTypeNames) "kotlin.Triple" else "Triple"
                if (t0 != null || t1 != null || t2 != null) "$tripleType<${t0 ?: "Any?"}, ${t1 ?: "Any?"}, ${t2 ?: "Any?"}>" else null
            }
            else -> "List<Any?>"
        }
    }

    fun inferNumericKind(expr: Expr): NumericKind? =
        when (expr) {
            is Expr.Paren -> inferNumericKind(expr.expr)
            is Expr.Group -> inferNumericKind(expr.expr)
            is Expr.Cast -> emitter.resolveNumericKind(emitter.renderType(expr.ty, selfTypeName))
            is Expr.Index -> emitter.inferArrayElementNumericKind(expr.expr, selfTypeName)
            is Expr.Field ->
                (emitter.resolveFieldRenderedType(expr, selfTypeName) ?: inferFieldType(expr))?.let(emitter::resolveNumericKind)
            is Expr.Call, is Expr.MethodCall, is Expr.Try, is Expr.BlockExpr, is Expr.Unsafe, is Expr.If, is Expr.Loop ->
                emitter.inferExprRenderedType(expr, selfTypeName)?.let(emitter::resolveNumericKind)
            is Expr.Lit -> inferLitNumericKind(expr.lit)
            is Expr.Path -> inferPathNumericKind(expr)
            is Expr.Unary ->
                when (expr.op) {
                    is UnOp.NotOp -> inferNumericKind(expr.expr)?.takeIf { it.isIntegerNumericKind() }
                    is UnOp.Neg -> inferNumericKind(expr.expr)
                    is UnOp.Deref ->
                        emitter.inferExprRenderedType(expr, selfTypeName)?.let(emitter::resolveNumericKind)
                            ?: inferNumericKind(expr.expr)
                }
            is Expr.Binary ->
                when (expr.op) {
                    is BinOp.Eq, is BinOp.Ne, is BinOp.Lt, is BinOp.Le, is BinOp.Gt, is BinOp.Ge, is BinOp.And, is BinOp.Or -> null
                    is BinOp.Shl, is BinOp.Shr -> inferNumericKind(expr.left)
                    else -> inferNumericKind(expr.left) ?: inferNumericKind(expr.right)
                }
            else -> null
        }

    private fun inferLitNumericKind(lit: Lit): NumericKind? =
        when (lit) {
            is Lit.Byte -> NumericKind.U8
            is Lit.Float -> FLOAT_SUFFIX_NUMERIC_KINDS[lit.value.suffix()]
            is Lit.Int ->
                when (val sfx = lit.value.suffix()) {
                    "isize" -> emitter.resolvePointerSizedNumericKind(signed = true)
                    "usize" -> emitter.resolvePointerSizedNumericKind(signed = false)
                    "" ->
                        if (parseUnsigned128LiteralDigits(lit.value.token().toString())?.exceeds64BitUnsigned == true) {
                            NumericKind.U128
                        } else {
                            null
                        }
                    else -> INT_SUFFIX_NUMERIC_KINDS[sfx]
                }
            else -> null
        }

    private fun inferPathNumericKind(expr: Expr.Path): NumericKind? {
        emitter.resolvePrimitiveAssociatedConstKind(expr.path, expr.qself, selfTypeName)?.let { return it }
        if (!hasOnlyIgnoredPathPrefixes(expr)) {
            val segs = expr.path.segments.toList()
            if (segs.isNotEmpty()) {
                val lastConstRaw = segs.last().cleanIdent()
                if (lastConstRaw !in SIZED_TYPE_PROPERTY_NAMES && emitter.isScreamingSnakeIdent(lastConstRaw)) {
                    val traitHint =
                        expr.qself?.let { qs ->
                            if (qs.position > 0) segs.getOrNull(qs.position - 1)?.cleanIdent() else null
                        }
                    emitter.findBlanketTraitConstSpec(traitHint, lastConstRaw)?.let { spec ->
                        return emitter.resolveNumericKind(emitter.renderType(spec.implConst.ty, selfTypeName))
                    }
                }
            }
            if (expr.qself == null) {
                if (segs.size >= 2) {
                    val penultRaw = segs[segs.lastIndex - 1].cleanIdent()
                    val lastRaw = segs.last().cleanIdent()
                    val ownerSimple =
                        if (penultRaw == "Self") selfTypeName?.headKotlinTypePath() else rustTypeIdentToKotlin(penultRaw)
                    if (ownerSimple != null) {
                        val implConstTy =
                            inspector.implConstTypesByOwner[ownerSimple to lastRaw]
                                ?: inspector.implConstTypesByOwner[ownerSimple to rustConstIdentToKotlin(lastRaw)]
                        if (implConstTy != null) {
                            return emitter.resolveNumericKind(emitter.renderType(implConstTy, selfTypeName))
                        }
                    }
                }
            }
            return null
        }
        val segs = expr.path.segments.toList()
        val raw = segs.last().cleanIdent()
        val ktConst = inspector.declaredConstNames[raw]
        val constTy = ktConst?.let { inspector.declaredConstTypes[it] }
        if (constTy != null) return emitter.resolveNumericKind(emitter.renderType(constTy, selfTypeName))
        val localKind =
            when {
                segs.size == 1 && raw == "self" -> (emitter.currentTypedLocals["this"] ?: selfTypeName)?.let(emitter::resolveNumericKind)
                segs.size == 1 -> {
                    val ktLocal =
                        scopeBuilder.resolveLocalKotlinName(raw)
                            ?: if (emitter.isScreamingSnakeIdent(raw)) null else rustValueIdentToKotlin(raw)
                    ktLocal?.let { emitter.currentTypedLocals[it] }?.let(emitter::resolveNumericKind)
                }
                else -> null
            }
        if (localKind != null) return localKind
        val ktConstIdent = ktConst ?: KotlinNamingPolicy.Default.toConstIdentifier(raw)
        return emitter.scopedAbiKeysForRenderedType(ktConstIdent).firstNotNullOfOrNull {
            emitter.numericKindFromScannerCode(headerContext.crateNumericTypeKinds[it])
        } ?: emitter.resolveBestSubpackageForSymbol(ktConstIdent)?.let { sub ->
            val key = if (sub.isEmpty()) ktConstIdent else "$sub.$ktConstIdent"
            emitter.numericKindFromScannerCode(headerContext.crateNumericTypeKinds[key])
        } ?: emitter.numericKindFromScannerCode(headerContext.crateNumericTypeKinds[ktConstIdent])
    }

    companion object {
        private val NONE_PATH_SHAPES: Set<List<String>> =
            setOf(
                listOf("None"),
                listOf("Option", "None"),
                listOf("core", "option", "Option", "None"),
                listOf("std", "option", "Option", "None"),
            )
        private val NON_OPTION_METHOD_NAMES: Set<String> get() = activeRules().words("nonOptionMethodNames")
        private val OPTION_CHAIN_PRESERVING_METHODS: Set<String>
            get() = activeRules().words("optionChainPreservingMethods")
        private val NULLABLE_NEW_WRAPPER_OWNERS: Set<String> get() = activeRules().words("nullableNewWrapperOwners")
        private val LAYOUT_QUERY_FN_IDENTS: Set<String> get() = activeRules().words("layoutQueryFnIdents")
        private val MUT_PTR_CONTAINER_BASES: Set<String> get() = activeRules().words("mutPtrContainerBases")
        private val ENDIAN_INT_METHODS: Set<String> get() = activeRules().words("endianIntMethods")
        private val OPTION_UNWRAP_SINGLE_ARG_METHODS: Set<String>
            get() = activeRules().words("optionUnwrapSingleArgMethods")
        private val OPTION_ZERO_ARG_IDENTITY_METHODS: Set<String>
            get() = activeRules().words("optionZeroArgIdentityMethods")
        private val ATOMIC_VALUE_RETURNING_METHODS: Set<String>
            get() = activeRules().words("atomicValueReturningMethods")
        private val FMT_DEBUG_BUILDER_RETURNS: Map<String, String>
            get() = activeRules().map("fmtDebugBuilderReturns")
        private val FLOAT_SUFFIX_NUMERIC_KINDS: Map<String, NumericKind>
            get() = activeRules().numericKindValMap("floatSuffixNumericKinds")
        private val INT_SUFFIX_NUMERIC_KINDS: Map<String, NumericKind>
            get() = activeRules().numericKindValMap("intSuffixNumericKinds")
    }
}

internal val NUMERIC_COERCE_SUFFIX_BY_KIND: Map<NumericKind, String>
    get() = activeRules().numericKindKeyMap("numericCoerceSuffixByKind")

private val NUMERIC_KIND_BY_NAME: Map<String, NumericKind> = NumericKind.entries.associateBy { it.name }

internal fun NumericKind.isIntegerNumericKind(): Boolean =
    this != NumericKind.F16 && this != NumericKind.F32 && this != NumericKind.F64 && this != NumericKind.F128 && cNumber?.isFloat != true

internal fun NumericKind.isFloatNumericKind(): Boolean = !isIntegerNumericKind()

internal fun KotlinJ2KEmitter.resolvePointerSizedNumericKind(signed: Boolean): NumericKind =
    if (signed) NumericKind.ISIZE else NumericKind.USIZE

internal fun unwrapExprParens(expr: Expr): Expr =
    when (expr) {
        is Expr.Paren -> unwrapExprParens(expr.expr)
        is Expr.Group -> unwrapExprParens(expr.expr)
        else -> expr
    }

/** Which bounds a range held in a value carries: `Range` both, `RangeFrom` its start, `RangeTo` its end. */
internal enum class RangeValueBounds { START_END, START, END }

/** The bounds of a `usize` range that is a value (a local, a parameter, a field) and not a range expression. */
internal fun KotlinJ2KEmitter.rangeValueBoundsKind(arg: Expr, selfTypeName: String?): RangeValueBounds? {
    if (unwrapParenOrGroupExpr(arg) is Expr.Range) return null
    val parsed = inferExprRenderedType(arg, selfTypeName)?.removeSuffix("?")?.trim()?.asKotlinRenderedType() ?: return null
    if (parsed.isNullable) return null
    val kind =
        when (parsed.simpleName) {
            "Range" -> RangeValueBounds.START_END
            "RangeFrom" -> RangeValueBounds.START
            "RangeTo" -> RangeValueBounds.END
            else -> return null
        }
    return kind.takeIf { parsed.singleTypeArg?.trim() == "Usize" }
}

/** True when [arg] selects a sub-slice: a range expression, or a `usize` range held in a value. */
internal fun KotlinJ2KEmitter.isRangeExprOrRangeValue(arg: Expr?, selfTypeName: String?): Boolean =
    arg != null && (unwrapParenOrGroupExpr(arg) is Expr.Range || rangeValueBoundsKind(arg, selfTypeName) != null)

/** True when the callee of a call is a bare name bound as a local or a parameter of the enclosing function. */
internal fun KotlinJ2KEmitter.calleeIsLocalBinding(func: Expr): Boolean {
    val path = (unwrapParenOrGroupExpr(func) as? Expr.Path)?.takeIf { it.qself == null }?.path ?: return false
    val name = path.singleSegment()?.cleanIdent() ?: return false
    return scopeBuilder.resolveLocalKotlinName(name) != null
}

internal fun KotlinJ2KEmitter.unwrapParenOrGroupExpr(expr: Expr): Expr =
    unwrapExprParens(expr)

internal fun KotlinJ2KEmitter.isNarrowComparisonLiteralOperand(operand: Expr, targetKind: NumericKind): Boolean {
    val isNarrowUnsigned = targetKind == NumericKind.U8 || targetKind == NumericKind.U16
    val isNarrowSigned = targetKind == NumericKind.I8 || targetKind == NumericKind.I16
    if (!isNarrowUnsigned && !isNarrowSigned) return false
    val core = unwrapParenOrGroupExpr(operand)
    if (core is Expr.Lit) {
        val lit = core.lit as? Lit.Int ?: return false
        val suffix = lit.value.suffix()
        return if (isNarrowUnsigned) {
            suffix.isEmpty() || suffix == "u8" || suffix == "u16"
        } else {
            suffix.isEmpty() || suffix == "i8" || suffix == "i16"
        }
    }
    if (isNarrowSigned && core is Expr.Unary && core.op is UnOp.Neg) {
        val innerLit = (unwrapParenOrGroupExpr(core.expr) as? Expr.Lit)?.lit as? Lit.Int ?: return false
        val suffix = innerLit.value.suffix()
        return suffix.isEmpty() || suffix == "i8" || suffix == "i16"
    }
    return false
}

internal fun KotlinJ2KEmitter.coerceRenderedNarrowLiteral(sourceExpr: Expr, rendered: String, kind: NumericKind): String {
    if (isAlreadyRenderedAsNumericKind(rendered, kind)) return rendered
    val recv = if (isAtomicPostfixReceiver(sourceExpr, rendered)) rendered else "($rendered)"
    if (kind != NumericKind.U8 && kind != NumericKind.U16 && kind != NumericKind.I8 && kind != NumericKind.I16) return rendered
    val suffix = NUMERIC_COERCE_SUFFIX_BY_KIND[kind] ?: return rendered
    if (rendered.endsWith(".$suffix")) return rendered
    val emitted = "$recv.$suffix"
    recordNumericConversionCall(suffix.removeSuffix("()"), emitted, inferExprNumericKind(sourceExpr, selfTypeName = null))
    return emitted
}

internal fun KotlinJ2KEmitter.isUnsignedKind(kind: NumericKind): Boolean =
    kind == NumericKind.U8 || kind == NumericKind.U16 || kind == NumericKind.U32 || kind == NumericKind.U64 || kind == NumericKind.U128 || kind == NumericKind.USIZE || kind.cNumber?.isUnsigned == true

internal fun KotlinJ2KEmitter.coerceRenderedNumericExpr(sourceExpr: Expr, rendered: String, kind: NumericKind): String {
    if (isAlreadyRenderedAsNumericKind(rendered, kind)) return rendered
    if (kind == NumericKind.I32 && isPointerSized(sourceExpr, selfTypeName = null)) return asKotlinIndex(sourceExpr, rendered)
    val recv = if (isAtomicPostfixReceiver(sourceExpr, rendered)) rendered else "($rendered)"
    if (kind == NumericKind.F16 || kind == NumericKind.F128) {
        return convertNumericReceiver(recv, numericKindToPureTypeName(kind), inferExprNumericKind(sourceExpr, selfTypeName = null))
    }
    val suffix = NUMERIC_COERCE_SUFFIX_BY_KIND[kind] ?: return rendered
    if (rendered.endsWith(".$suffix")) return rendered
    val emitted = "$recv.$suffix"
    recordNumericConversionCall(suffix.removeSuffix("()"), emitted, inferExprNumericKind(sourceExpr, selfTypeName = null))
    return emitted
}

internal fun KotlinJ2KEmitter.numericKindToPureTypeName(kind: NumericKind): String =
    when (kind) {
        NumericKind.I8 -> "Byte"
        NumericKind.U8 -> "UByte"
        NumericKind.I16 -> "Short"
        NumericKind.U16 -> "UShort"
        NumericKind.I32 -> "Int"
        NumericKind.U32 -> "UInt"
        NumericKind.I64 -> "Long"
        NumericKind.U64 -> "ULong"
        NumericKind.I128 -> "I128"
        NumericKind.U128 -> "U128"
        NumericKind.ISIZE -> "Isize"
        NumericKind.USIZE -> "Usize"
        NumericKind.F16 -> "F16"
        NumericKind.F32 -> kotlinF32TypeName()
        NumericKind.F64 -> "Double"
        NumericKind.F128 -> "F128"
        else -> requireNotNull(kind.cNumber).kotlinName
    }

internal fun KotlinJ2KEmitter.numericKindFromScannerCode(code: String?): NumericKind? =
    code?.let(NUMERIC_KIND_BY_NAME::get)

internal fun KotlinJ2KEmitter.borrowedPlaceLocalName(expr: Expr): String? {
    val path = unwrapParenOrGroupExpr(expr) as? Expr.Path ?: return null
    if (path.qself != null || path.path.segments.size != 1) return null
    val raw = path.path.firstCleanIdent() ?: return null
    val name = scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw)
    return name.takeIf { it in currentBorrowedPlaceLocals }
}

internal fun KotlinJ2KEmitter.renderBorrowedPlace(expr: Expr, indent: String, selfTypeName: String?): String? {
    val (receiver, fields) = borrowedPlaceProjection(expr, selfTypeName) ?: return null
    return "(${renderExpr(receiver, indent, selfTypeName)}).${fields.joinToString(".")}"
}

internal fun KotlinJ2KEmitter.borrowedPlaceProjection(
    expr: Expr,
    selfTypeName: String?,
    addressArgument: Boolean = false,
): Pair<Expr, List<String>>? {
    if (headerContext.rawAbiMode) return null
    var core = unwrapParenOrGroupExpr(expr)
    if (core is Expr.Unsafe) core = (core.block.stmts.singleOrNull() as? Stmt.ExprStmt)?.expr ?: return null
    if (addressArgument && core is Expr.Reference) {
        if (core.mutability == null) return null
        val place = unwrapParenOrGroupExpr(core.expr) as? Expr.Unary ?: return null
        if (place.op !is UnOp.Deref) return null
        core = unwrapParenOrGroupExpr(place.expr)
    }
    val call = core as? Expr.MethodCall ?: return null
    if (!call.args.isEmpty() || call.turbofish != null) return null
    val receiverType = inferExprRenderedType(call.receiver, selfTypeName) ?: return null
    val owner = receiverType.removeSuffix("?").simpleKotlinTypeName()
    val fields = projectMutableBorrowField(owner, call.method.toString(), linkedSetOf(), includeDirectBorrows = true) ?: return null
    return call.receiver to fields
}

private fun KotlinJ2KEmitter.findSingleReceiverInherentImplMethod(owner: String, method: String): Pair<Item.Impl, ImplItem.Fn>? =
    file.items
        .filterIsInstance<Item.Impl>()
        .filter { it.traitPath == null && renderImplSelfTypeForInspection(it, owner).simpleKotlinTypeName() == owner }
        .flatMap { impl -> impl.items.filterIsInstance<ImplItem.Fn>().map { impl to it } }
        .singleOrNull { (_, fn) ->
            fn.sig.ident.toString() == method && fn.sig.inputs.size == 1 && fn.sig.hasSelfReceiver()
        }

private fun KotlinJ2KEmitter.isDirectMutableObjectBorrow(
    elem: SynType,
    owner: String,
    impl: Item.Impl,
    fn: ImplItem.Fn,
): Boolean {
    val pointee = unwrapSynType(elem)
    if (pointee is SynType.Slice) return true
    if (shouldUseAddressBackedMutableReference(pointee, owner)) return false
    val path = pointee.unqualifiedPath() ?: return false
    val name = path.lastKotlinTypeName() ?: return false
    if (name == "Vec" && name !in inspector.declaredTypeNames && renderType(pointee, owner).simpleKotlinTypeName() == name) {
        return true
    }
    if (path.singleSegment()?.arguments !is PathArguments.None) return false
    val generics = listOfNotNull(inspector.attachableGenericsByName[owner], impl.generics, fn.sig.generics)
    return generics
        .flatMap { collectBoundsForNamedGenericParam(it, name, selfTypeName = owner) }
        .filterIsInstance<TypeParamBound.Trait>()
        .filter { it.maybe == null }
        .any { bound ->
            val traitName = bound.path.lastKotlinTypeName() ?: return@any false
            lookupDeclaredTraitAst(traitName, bound.path)
                ?.items
                ?.filterIsInstance<TraitItem.Fn>()
                ?.any { member ->
                    val receiver = member.sig.inputs.firstOrNull() as? FnArg.Receiver
                    (receiver?.kind as? ReceiverKind.Reference)?.mutability != null
                } == true
        }
}

internal fun KotlinJ2KEmitter.mutablePlaceAccessorType(owner: String, method: String): String? {
    // A raw Rust address can escape into FFI/atomic operations. It must retain
    // its pointer contract, even when its body projects one transparent field.
    if (inspector.implMethodReturnSynTypes[owner to rustFunctionIdentToKotlin(method)] is SynType.Ptr) return null
    val fields = mutableReferenceProjection(owner, method, linkedSetOf()) ?: return null
    var fieldOwner = owner
    var type: SynType? = null
    for (field in fields) {
        type = inspector.structFieldSynTypesByType[fieldOwner]?.get(field) ?: return null
        fieldOwner = renderType(type, fieldOwner).simpleKotlinTypeName()
    }
    return "kotlin.reflect.KMutableProperty0<${renderType(type ?: return null, owner)}>"
}

/** Infer a transported place from this file's declared return and tail call.
 * Unlike a pure accessor projection, preceding statements must still execute.
 */
internal fun KotlinJ2KEmitter.mutablePlaceReturnType(
    owner: String,
    method: String,
    visiting: MutableSet<Pair<String, String>> = linkedSetOf(),
): String? {
    val transparent = transparentDeclaration(owner)
    val liveField = transparent?.let { sourceTransparentField(it, owner + renderTypeArgumentsFromGenerics(it.generics)) }
    val declaredOutput = inspector.implMethodReturnSynTypes[owner to rustFunctionIdentToKotlin(method)]
    if (liveField != null &&
        declaredOutput is SynType.Reference &&
        declaredOutput.mutability != null &&
        mutableReferenceProjection(owner, method, linkedSetOf()) == listOf(liveField.first)
    ) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.ptr.MutRef")
        return "MutRef<${liveField.second}>"
    }
    mutablePlaceAccessorType(owner, method)?.let { return it }
    if (owner !in inspector.declaredTypeNames) {
        CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, owner, method)?.let { (crateSig, crateBlock, _) ->
            val crateOut = (crateSig.output as? ReturnType.TypeReturn)?.ty
            if (crateOut is SynType.Reference &&
                crateOut.mutability != null &&
                unwrapSynType(crateOut.elem) !is SynType.Slice &&
                unwrapSynType(crateOut.elem).unqualifiedPath()?.lastKotlinTypeName() != "Vec"
            ) {
                val singleStmt = crateBlock.stmts.singleOrNull() as? Stmt.ExprStmt
                val singleRef =
                    singleStmt
                        ?.takeIf { it.semiToken == null }
                        ?.expr
                        ?.let(::unwrapParenOrGroupExpr) as? Expr.Reference
                val refField =
                    singleRef
                        ?.takeIf { it.mutability != null }
                        ?.expr
                        ?.let(::unwrapParenOrGroupExpr) as? Expr.Field
                if (refField != null &&
                    refField.member is Member.Named &&
                    singlePlainPathCleanIdent(unwrapParenOrGroupExpr(refField.base)) == "self"
                ) {
                    return "kotlin.reflect.KMutableProperty0<${renderType(crateOut.elem, owner)}>"
                }
            }
        }
    }
    val key = owner to method
    if (!visiting.add(key)) return null
    try {
        val (_, fn) = findSingleReceiverInherentImplMethod(owner, method) ?: return null
        val output = (fn.sig.output as? ReturnType.TypeReturn)?.ty ?: return null
        if (output !is SynType.Reference || output.mutability == null) return null
        val tail = fn.block.stmts.lastOrNull() as? Stmt.ExprStmt ?: return null
        if (tail.semiToken != null) return null
        // A second exit would need its own place proof. Do not change the
        // function contract based on only one of multiple return paths.
        val returnVisitor =
            object : ScopedPredicateAstVisitor(skipNestedClosures = true) {
                override fun visitExprReturn(e: Expr.Return) = markMatched()
            }
        for (stmt in fn.block.stmts) returnVisitor.visitStmt(stmt)
        if (returnVisitor.matched) return null
        val call = unwrapParenOrGroupExpr(tail.expr) as? Expr.MethodCall ?: return null
        if (!call.args.isEmpty() || call.turbofish != null) return null
        val receiver = unwrapParenOrGroupExpr(call.receiver) as? Expr.Path ?: return null
        if (receiver.qself != null || !receiver.path.isIdent("self")) return null
        mutablePlaceReturnType(owner, call.method.toString(), visiting) ?: return null
        return "kotlin.reflect.KMutableProperty0<${renderType(output.elem, owner)}>"
    } finally {
        visiting.remove(key)
    }
}

internal val STR_PRIMITIVE_PARSE_METHODS: Map<String, String>
    get() = activeRules().map("strPrimitiveParseMethods")

internal val STDLIB_SINGLE_ARG_DEREF_GUARDS =
    setOf(
        "MutexGuard",
        "ReentrantLockGuard",
        "MappedMutexGuard",
        "RwLockReadGuard",
        "RwLockWriteGuard",
        "MappedRwLockReadGuard",
        "MappedRwLockWriteGuard",
        "Ref",
        "RefMut",
        "AssertUnwindSafe",
        "DropGuard",
        "Box",
        "CachePadded",
    )

internal fun KotlinJ2KEmitter.isStdlibDerefGuardRenderedType(rendered: String?): Boolean {
    val parsed = rendered?.removeSuffix("?")?.trim()?.asKotlinRenderedType() ?: return false
    val name = parsed.simpleName
    if (name !in STDLIB_SINGLE_ARG_DEREF_GUARDS) return false
    if (name in inspector.declaredTypeNames) return false
    if (activeLocalBlockItems.any { it is Item.Struct && rustTypeIdentToKotlin(it.ident.cleanIdent()) == name }) return false
    return when (name) {
        "DropGuard" -> parsed.typeArgs.size == 2
        "Box" -> parsed.typeArgs.isNotEmpty()
        else -> parsed.typeArgs.size == 1
    }
}

internal fun KotlinJ2KEmitter.stdlibDerefGuardTargetType(rendered: String?): String? {
    if (!isStdlibDerefGuardRenderedType(rendered)) return null
    val parsed = rendered?.removeSuffix("?")?.trim()?.asKotlinRenderedType() ?: return null
    return parsed.typeArgs
        .firstOrNull()
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it != "*" }
}

internal fun refCellGuardPointeeType(type: String?): String? =
    type.asKotlinRenderedType()?.singleArgOf("Ref", "RefMut")

private val MAP_SIMPLE_NAMES: Set<String> get() = activeRules().words("mapSimpleNames")
private val SET_SIMPLE_NAMES: Set<String> get() = activeRules().words("setSimpleNames")
private val INDEXED_SLICE_BASES: Set<String> get() = activeRules().words("indexedSliceBases")

internal fun isMapRenderedType(type: String?): Boolean {
    val parsed = type.asKotlinRenderedType() ?: return false
    return parsed.hasTypeArgs && parsed.simpleName in MAP_SIMPLE_NAMES
}

internal fun isSetRenderedType(type: String?): Boolean {
    val parsed = type.asKotlinRenderedType() ?: return false
    return parsed.hasTypeArgs && parsed.simpleName in SET_SIMPLE_NAMES
}

internal fun isIndexedSliceOrArrayRenderedType(type: String?): Boolean {
    val base = type.asKotlinRenderedType()?.simpleName ?: return false
    return base in PRIMITIVE_ARRAY_TYPES || base in INDEXED_SLICE_BASES
}

internal fun mutablePlaceValueType(type: String?): String? =
    type
        .asKotlinRenderedType()
        ?.takeIf { !it.isNullable && (it.headPath == "kotlin.reflect.KMutableProperty0" || it.simpleName == "KMutableProperty0") }
        ?.singleTypeArg

internal fun KotlinJ2KEmitter.mutableReferenceProjection(
    owner: String,
    method: String,
    visiting: MutableSet<Pair<String, String>>,
): List<String>? = projectMutableBorrowField(owner, method, visiting, includeDirectBorrows = false)

private fun KotlinJ2KEmitter.projectMutableBorrowField(
    owner: String,
    method: String,
    visiting: MutableSet<Pair<String, String>>,
    includeDirectBorrows: Boolean,
): List<String>? {
    val key = owner to method
    if (!visiting.add(key)) return null
    try {
        val (impl, fn) = findSingleReceiverInherentImplMethod(owner, method) ?: return null
        val output = (fn.sig.output as? ReturnType.TypeReturn)?.ty ?: return null
        if (output !is SynType.Ptr && (output !is SynType.Reference || output.mutability == null)) return null
        // Value uses of mutable objects can use the declared Kotlin type. A place operation still
        // needs the field path so replacing the object writes through to its Rust owner.
        if (!includeDirectBorrows && output is SynType.Reference && isDirectMutableObjectBorrow(output.elem, owner, impl, fn)) {
            return null
        }
        var body = (fn.block.stmts.singleOrNull() as? Stmt.ExprStmt)?.expr ?: return null
        body = unwrapParenOrGroupExpr(body)
        if (body is Expr.Unsafe) body = (body.block.stmts.singleOrNull() as? Stmt.ExprStmt)?.expr ?: return null
        // Pointer-returning wrappers may forward another proven place
        // accessor (Cell::as_ptr -> UnsafeCell::get). The transparent-layout
        // proof is required for reinterpret casts, not for that forwarding.
        if (output is SynType.Ptr && body is Expr.Cast) {
            val struct = file.findStructByKotlinName(owner) ?: return null
            val transparent =
                struct.attrs.any { attr ->
                    val meta = attr.meta as? Meta.List
                    val reprToks = meta?.tokens?.clone()?.toList()
                    meta != null && meta.path.isIdent("repr") &&
                        reprToks?.any { it is TokenTree.Ident && it.value.toString() == "transparent" } == true
                }
            if (!transparent) return null
            val field = inspector.structFieldSynTypesByType[owner]?.entries?.singleOrNull() ?: return null
            if (renderType(field.value, owner) != renderType(output.elem, owner)) return null
            var cast = unwrapParenOrGroupExpr(body)
            var takesOwnerAddress = false
            while (cast is Expr.Cast) {
                val pointer = cast.ty as? SynType.Ptr ?: return null
                if (renderType(pointer.elem, owner).headKotlinTypePath() == owner) takesOwnerAddress = true
                cast = unwrapParenOrGroupExpr(cast.expr)
            }
            if (!takesOwnerAddress || cast !is Expr.Path || cast.qself != null || !cast.path.isIdent("self")) return null
            return listOf(field.key)
        }
        val borrowsField = body is Expr.Reference && body.mutability != null
        if (borrowsField) body = unwrapParenOrGroupExpr(body.expr)

        fun fieldPath(place: Expr): List<String>? {
            val core = unwrapParenOrGroupExpr(place)
            if (core is Expr.Path && core.qself == null && core.path.isIdent("self")) return emptyList()
            val field = core as? Expr.Field ?: return null
            val member = field.member as? Member.Named ?: return null
            return fieldPath(field.base)?.plus(rustFieldIdentToKotlin(member.ident.toString()))
        }

        if (borrowsField) fieldPath(body)?.takeIf { it.isNotEmpty() }?.let { return it }
        val forwarded = body as? Expr.MethodCall ?: return null
        if (!forwarded.args.isEmpty() || forwarded.turbofish != null) return null
        val prefix = fieldPath(forwarded.receiver) ?: return null
        var fieldOwner = owner
        for (field in prefix) {
            val type = inspector.structFieldSynTypesByType[fieldOwner]?.get(field) ?: return null
            fieldOwner = renderType(type, fieldOwner).simpleKotlinTypeName()
        }
        val forwardedFields = projectMutableBorrowField(fieldOwner, forwarded.method.toString(), visiting, includeDirectBorrows = true)
        return prefix + (forwardedFields ?: return null)
    } finally {
        visiting.remove(key)
    }
}

internal fun unwrapMaybeUninitRenderedInner(rendered: String?): String? {
    val parsed = rendered.asKotlinRenderedType()?.takeIf { !it.isNullable } ?: return null
    parsed.singleArgOf("MaybeUninit")?.let { return it }
    val elem =
        parsed.singleArgOf("List")
            ?: parsed.singleArgOf("MutableList")
            ?: parsed.singleArgOf("SyncUnsafeCell")
            ?: parsed.singleArgOf("UnsafeCell")
            ?: parsed.singleArgOf("UnsafePinned")
            ?: parsed.singleArgOf("Cell")
            ?: parsed.singleArgOf("RefCell")
            ?: parsed.singleArgOf("Mutex")
            ?: parsed.singleArgOf("RwLock")
            ?: parsed.singleArgOf("ManuallyDrop")
            ?: parsed.singleArgOf("Pin")
            ?: parsed
                .takeIf { it.simpleName == "Box" && it.typeArgs.isNotEmpty() }
                ?.typeArgs
                ?.first()
                ?.trim()
            ?: return null
    return elem.asKotlinRenderedType()?.takeIf { !it.isNullable }?.singleArgOf("MaybeUninit")
}

internal fun KotlinJ2KEmitter.resolveMaybeUninitElementRenderedType(
    callExpr: Expr.Call,
    renderedCallee: String,
    selfTypeName: String?,
): String {
    val funcPath = (unwrapParenOrGroupExpr(callExpr.func) as? Expr.Path)?.path
    if (funcPath != null) {
        for (seg in funcPath.segments.toList()) {
            val ab = seg.arguments as? PathArguments.AngleBracketed ?: continue
            val firstTy = ab.args.toList().firstNotNullOfOrNull { renderGenericArgument(it, selfTypeName) }
            if (!firstTy.isNullOrBlank()) {
                return unwrapMaybeUninitRenderedInner(firstTy) ?: firstTy.trim()
            }
        }
    }
    KotlinCalleeShape.parse(renderedCallee).typeArgs.singleOrNull()?.let { tf ->
        return unwrapMaybeUninitRenderedInner(tf) ?: tf
    }
    currentExpectedParseTargetType?.trim()?.takeIf { it.isNotEmpty() && it != "Unit" }?.let { expected ->
        return unwrapMaybeUninitRenderedInner(expected) ?: expected
    }
    val ownerBase = selfTypeName?.headKotlinTypePath()
    if (!ownerBase.isNullOrEmpty()) {
        val singleFieldSyn = inspector.structFieldSynTypesByType[ownerBase]?.values?.singleOrNull()
        if (singleFieldSyn != null) {
            unwrapMaybeUninitRenderedInner(renderType(singleFieldSyn, selfTypeName))?.let { return it }
        }
    }
    currentEnclosingReturnRenderedType?.trim()?.takeIf { it.isNotEmpty() && it != "Unit" }?.let { ret ->
        unwrapMaybeUninitRenderedInner(ret)?.let { return it }
        rustResultOkPayloadType(ret)?.let { okTy ->
            unwrapMaybeUninitRenderedInner(okTy)?.let { return it }
            extractIndexedElementRenderedType(okTy, selfTypeName)?.let { elem ->
                return unwrapMaybeUninitRenderedInner(elem) ?: elem
            }
        }
        if (ownerBase.isNullOrEmpty() || ret.headKotlinTypePath() != ownerBase) return ret
    }
    return "UByte"
}

private fun KotlinJ2KEmitter.isMutSliceSynType(ty: SynType): Boolean {
    val ref = unwrapSynType(ty) as? SynType.Reference ?: return false
    return ref.mutability != null && unwrapSynType(ref.elem) is SynType.Slice
}

internal fun KotlinJ2KEmitter.hasOutOfScopeTypeNames(renderedType: String): Boolean {
    if ('<' !in renderedType) return false
    val builtinTypes =
        setOf(
            "Any",
            "Unit",
            "Nothing",
            "Boolean",
            "Byte",
            "Short",
            "Int",
            "Long",
            "UByte",
            "UShort",
            "UInt",
            "ULong",
            "Isize",
            "Usize",
            "I128",
            "U128",
            "Float",
            "Double",
            "Char",
            "String",
            "Pair",
            "Triple",
            "List",
            "MutableList",
            "Set",
            "MutableSet",
            "Map",
            "MutableMap",
            "Array",
            "ByteArray",
            "ShortArray",
            "IntArray",
            "LongArray",
            "UByteArray",
            "UShortArray",
            "UIntArray",
            "ULongArray",
            "FloatArray",
            "DoubleArray",
            "CharArray",
            "BooleanArray",
            "Iterator",
            "MutableIterator",
            "Iterable",
            "Collection",
            "Comparable",
            "ArrayDeque",
            "Result",
            "Option",
            "Vec",
            "Global",
            "Box",
            "NonNull",
            "ConstPtr",
            "MutPtr",
            "MaybeUninit",
            "ManuallyDrop",
            "PhantomData",
            "Cell",
            "RefCell",
            "UnsafeCell",
            "NonZero",
            "Ordering",
            "ControlFlow",
            "Bound",
            "Range",
            "RangeInclusive",
            "RangeFrom",
            "RangeTo",
            "RangeToInclusive",
            "RangeFull",
            "Allocator",
            "Borrow",
            "Slice",
            "Str",
            "Fn",
            "FnMut",
            "FnOnce",
        )
    val tokenRegex = Regex("""([A-Za-z_][A-Za-z0-9_.]*)""")
    for (match in tokenRegex.findAll(renderedType)) {
        val tok = match.value
        if ('.' in tok) {
            val simple = tok.substringAfterLast('.')
            if (simple.firstOrNull()?.isUpperCase() != true) continue
            val pkg = tok.substringBeforeLast('.')
            if (pkg.startsWith("kotlin.") || pkg.startsWith("io.github.kotlinmania.rustlang.")) continue
            val ns = headerContext.projectNamespace
            if (ns != null && (pkg == ns || pkg.startsWith("$ns."))) continue
            return true
        }
        if (tok.firstOrNull()?.isUpperCase() != true) continue
        if (tok in builtinTypes) continue
        if (tok in activeTypeParamNames) continue
        if (tok in currentTraitAssocParamNames) continue
        if (tok in inspector.declaredTypeNames) continue
        if (tok in importedSimpleNameToPkg) continue
        if (tok in headerContext.crateSymbolSubpackages) continue
        if (headerContext.externalCrateSymbolPackages.values.any { tok in it }) continue
        return true
    }
    return false
}

internal fun KotlinJ2KEmitter.sanitizeCrateInferredReturnType(renderedType: String): String {
    if (!hasOutOfScopeTypeNames(renderedType)) return renderedType
    val nullable = renderedType.trim().endsWith("?")
    val head = renderedType.trim().removeSuffix("?").headKotlinTypePath()
    return if (nullable) "$head?" else head
}

internal fun KotlinJ2KEmitter.resolveTypeAliasOwnerName(ownerKt: String): String {
    var cur = ownerKt
    val seen = hashSetOf<String>()
    while (seen.add(cur) && seen.size <= 8) {
        val targetTy = inspector.typeAliasTargets[cur]
        if (targetTy != null) {
            // Aliases lowered to concrete storage classes own their companion object.
            if (sourceStorageAliasTarget(targetTy) != null) break
            val unwrapped = unwrapSynType(targetTy) as? SynType.Path ?: break
            if (unwrapped.qself != null) break
            renderProjectedTypeAlias(unwrapped.path, selfTypeName = null)?.let { return it.simpleKotlinTypeName() }
            val lastIdent = unwrapped.path.lastCleanIdent() ?: break
            val next = rustTypeIdentToKotlin(lastIdent)
            if (next == cur) break
            cur = next
        } else {
            if (cur in inspector.declaredTypeNames) break
            // Another module of the crate may have an alias of this name.
            if (expressionTypes?.itemNamed(cur)?.let { it.item !is Item.ItemType } == true) break
            val crateTarget = headerContext.crateTypeAliasTargetOwners[cur] ?: break
            if (crateTarget == cur) break
            cur = crateTarget
        }
    }
    return cur
}

internal class EmitterMethodLookupIndex(
    val sharedModFile: File?,
    val traitByName: Map<String, Item.Trait>,
    val implMethodByOwnerAndMethod: Map<Pair<String, String>, Signature>,
    val implTraitsByOwner: Map<String, Set<String>>,
    val traitMethodByTraitAndMethod: Map<Pair<String, String>, Signature>,
)

internal fun KotlinJ2KEmitter.getMethodLookupIndex(): EmitterMethodLookupIndex {
    val sharedMod = TranslationSession.sharedModuleFile
    val existing = cachedMethodLookupIndex
    if (existing != null && existing.sharedModFile === sharedMod) return existing
    if (buildingMethodLookupIndex) {
        return EmitterMethodLookupIndex(sharedMod, emptyMap(), emptyMap(), emptyMap(), emptyMap())
    }
    buildingMethodLookupIndex = true
    return try {
        val allFilesItems =
            buildList {
                fun appendFlattened(items: List<Item>) {
                    for (it in items) {
                        add(it)
                        val inline = (it as? Item.Mod)?.content as? ModContent.Inline
                        if (inline != null) {
                            appendFlattened(inline.items)
                        }
                    }
                }
                if (sharedMod != null) appendFlattened(sharedMod.items)
                if (sharedMod !== file) appendFlattened(file.items)
            }
        val traitByName = linkedMapOf<String, Item.Trait>()
        traitByName.putAll(inspector.declaredTraitsByName)
        for (item in allFilesItems) {
            if (item is Item.Trait && !itemHasDocOnlyCfg(item)) {
                val tName = rustTypeIdentToKotlin(item.ident.toString())
                if (tName !in traitByName) traitByName[tName] = item
            }
        }
        val traitMethodByTraitAndMethod = hashMapOf<Pair<String, String>, Signature>()
        for ((tName, traitItem) in traitByName) {
            for (tItem in traitItem.items) {
                if (tItem is TraitItem.Fn && !traitItemHasDocOnlyCfg(tItem)) {
                    val key = tName to rustFunctionIdentToKotlin(tItem.sig.ident.toString())
                    if (key !in traitMethodByTraitAndMethod) traitMethodByTraitAndMethod[key] = tItem.sig
                }
            }
        }
        val implMethodByOwnerAndMethod = hashMapOf<Pair<String, String>, Signature>()
        val implTraitsByOwner = hashMapOf<String, MutableSet<String>>()
        for (item in allFilesItems) {
            if (item is Item.Impl && !itemHasDocOnlyCfg(item)) {
                val implOwner =
                    extractDirectOwnerTypeName(item.selfType, item.generics)
                        ?: renderImplSelfTypeForInspection(item).simpleKotlinTypeName().takeIf { it.isNotEmpty() }
                        ?: continue
                for (implItem in item.items) {
                    if (implItem is ImplItem.Fn && !implItemHasDocOnlyCfg(implItem)) {
                        val key = implOwner to rustFunctionIdentToKotlin(implItem.sig.ident.toString())
                        if (key !in implMethodByOwnerAndMethod) implMethodByOwnerAndMethod[key] = implItem.sig
                    }
                }
                item.traitPath?.path?.lastKotlinTypeName()?.let { traitKt ->
                    implTraitsByOwner.getOrPut(implOwner) { linkedSetOf() }.add(traitKt)
                }
            }
        }
        EmitterMethodLookupIndex(
            sharedModFile = sharedMod,
            traitByName = traitByName,
            implMethodByOwnerAndMethod = implMethodByOwnerAndMethod,
            implTraitsByOwner = implTraitsByOwner,
            traitMethodByTraitAndMethod = traitMethodByTraitAndMethod,
        ).also {
            cachedMethodLookupIndex = it
        }
    } finally {
        buildingMethodLookupIndex = false
    }
}

internal fun KotlinJ2KEmitter.sameFileUniqueMethodSignature(
    rawMethod: String,
    arity: Int,
): Signature? {
    var matched: Signature? = null
    for (item in file.items) {
        if (item !is Item.Impl || itemHasDocOnlyCfg(item)) continue
        for (implItem in item.items) {
            if (implItem !is ImplItem.Fn || implItemHasDocOnlyCfg(implItem)) continue
            val sig = implItem.sig
            if (!sig.hasSelfReceiver() || sig.cleanFnName() != rawMethod) continue
            val typedCount = sig.inputs.toList().count { it is FnArg.Typed }
            if (typedCount != arity) continue
            if (matched != null) return null
            matched = sig
        }
    }
    return matched
}

internal fun KotlinJ2KEmitter.resolveMethodSignatureForOwner(
    ownerKt: String,
    methodKt: String,
): Pair<String, Signature>? {
    val canonicalOwner = resolveTypeAliasOwnerName(ownerKt)
    val index = getMethodLookupIndex()
    index.implMethodByOwnerAndMethod[canonicalOwner to methodKt]?.let { return canonicalOwner to it }
    CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, canonicalOwner, methodKt)?.let {
        return canonicalOwner to it.first
    }
    val candidateTraits = linkedSetOf<String>()
    candidateTraits.addAll(index.implTraitsByOwner[canonicalOwner].orEmpty())
    candidateTraits.addAll(headerContext.crateOwnerImplementedTraits[canonicalOwner].orEmpty())
    for (scopedKey in scopedAbiKeysForRenderedType(canonicalOwner)) {
        candidateTraits.addAll(headerContext.crateOwnerImplementedTraits[scopedKey].orEmpty())
    }
    candidateTraits.addAll(currentTypeParamTraitBounds[ownerKt].orEmpty())
    if (canonicalOwner in index.traitByName) candidateTraits += canonicalOwner
    for (traitKt in candidateTraits) {
        index.traitMethodByTraitAndMethod[traitKt to methodKt]?.let { return canonicalOwner to it }
        if (traitKt !in index.traitByName) {
            val traitItem = lookupDeclaredTraitAst(traitKt) ?: continue
            for (tItem in traitItem.items) {
                if (tItem is TraitItem.Fn &&
                    !traitItemHasDocOnlyCfg(tItem) &&
                    rustFunctionIdentToKotlin(tItem.sig.ident.toString()) == methodKt
                ) {
                    return canonicalOwner to tItem.sig
                }
            }
        }
    }
    return null
}

internal fun KotlinJ2KEmitter.getFnLookupIndex(): EmitterFnLookupIndex {
    val sharedMod = TranslationSession.sharedModuleFile
    val existing = cachedFnLookupIndex
    if (existing != null && existing.sharedModFile === sharedMod) return existing
    val entriesByKey = hashMapOf<String, MutableList<IndexedFnEntry>>()
    val nonForeignByKtName = hashMapOf<String, MutableList<IndexedFnEntry>>()
    var nextOrder = 0

    fun addKey(key: String, entry: IndexedFnEntry) {
        val list = entriesByKey.getOrPut(key) { mutableListOf() }
        if (list.lastOrNull() !== entry) list.add(entry)
    }

    fun registerSig(sig: Signature, isForeign: Boolean) {
        val cleanDecl = sig.cleanFnName()
        val ktDecl = rustFunctionIdentToKotlin(cleanDecl)
        val typedParams = sig.inputs.toList().filterIsInstance<FnArg.Typed>()
        val entry = IndexedFnEntry(nextOrder++, cleanDecl, ktDecl, isForeign = isForeign, typedParams = typedParams, sig = sig)
        addKey(cleanDecl, entry)
        addKey(ktDecl, entry)
        if (!isForeign) {
            nonForeignByKtName.getOrPut(ktDecl) { mutableListOf() } += entry
        } else {
            inspector.collidingTopLevelForeignFnRenames[cleanDecl]?.let { addKey(it, entry) }
            for ((inlineKey, renamed) in inspector.collidingInlineForeignFnRenames) {
                if (inlineKey.second == cleanDecl) addKey(renamed, entry)
            }
        }
    }

    fun scanItems(items: List<Item>) {
        for (item in items) {
            if (item is Item.Fn && !itemHasDocOnlyCfg(item)) {
                registerSig(item.sig, isForeign = false)
            } else if (item is Item.ForeignMod && !itemHasDocOnlyCfg(item)) {
                for (foreign in item.items) {
                    if (foreign is ForeignItem.Fn && !foreignItemHasDocOnlyCfg(foreign)) {
                        registerSig(foreign.sig, isForeign = true)
                    }
                }
            }
        }
        for (item in items) {
            if (item is Item.Mod && !itemHasDocOnlyCfg(item)) {
                (item.content as? ModContent.Inline)?.items?.let(::scanItems)
            }
        }
    }

    sharedMod?.items?.let(::scanItems)
    if (sharedMod !== file) scanItems(file.items)
    return EmitterFnLookupIndex(sharedMod, entriesByKey, nonForeignByKtName).also {
        cachedFnLookupIndex = it
    }
}

internal fun Signature.typedParamSynTypeAt(idx: Int): SynType? {
    val typedParams = inputs.toList().filterIsInstance<FnArg.Typed>()
    val rawTy = typedParams.getOrNull(idx)?.patType?.ty ?: return null
    val rawPath = unwrapSynType(rawTy) as? SynType.Path
    if (rawPath != null &&
        rawPath.qself == null &&
        rawPath.path.segments.len() == 1 &&
        rawPath.path.segments
            .last()
            ?.arguments is PathArguments.None
    ) {
        val tpRaw = rawPath.path.lastCleanIdent()
        if (tpRaw != null) {
            val allBounds = mutableListOf<TypeParamBound.Trait>()
            for (gp in generics.params.toList()) {
                if (gp is GenericParam.TypeParam && gp.ident.cleanIdent() == tpRaw) {
                    gp.bounds
                        .toList()
                        .filterIsInstance<TypeParamBound.Trait>()
                        .filter { it.maybe == null }
                        .let(allBounds::addAll)
                }
            }
            generics.whereClause?.predicates?.toList()?.forEach { pred ->
                if (pred is WherePredicate.TypePredicate) {
                    val bPath = unwrapSynType(pred.boundedTy) as? SynType.Path
                    if (bPath != null && bPath.qself == null && bPath.path.segments.len() == 1 && bPath.path.lastCleanIdent() == tpRaw) {
                        pred.bounds
                            .toList()
                            .filterIsInstance<TypeParamBound.Trait>()
                            .filter { it.maybe == null }
                            .let(allBounds::addAll)
                    }
                }
            }
            val singleBound =
                allBounds.singleOrNull { b ->
                    b.path.lastCleanIdent() !in setOf("Sized", "Send", "Sync", "Unpin", "Copy", "Clone")
                }
            val lastSeg = singleBound?.path?.segments?.last()
            if (lastSeg?.cleanIdent() in setOf("AsRef", "Into", "Borrow")) {
                val typeArgs =
                    (lastSeg?.arguments as? PathArguments.AngleBracketed)
                        ?.args
                        ?.toList()
                        ?.filterIsInstance<GenericArgument.TypeArg>()
                        .orEmpty()
                if (typeArgs.size == 1) return typeArgs[0].type
            }
        }
    }
    return rawTy
}

internal fun KotlinJ2KEmitter.resolveCalleeExprParamSynType(
    calleeExpr: Expr,
    argIdx: Int,
    selfTypeName: String?,
): SynType? {
    val pathExpr = unwrapParenOrGroupExpr(calleeExpr) as? Expr.Path ?: return null
    if (pathExpr.qself != null) return null
    // A closure that a parameter of type `F` holds, and not a function of its name.
    val held = pathExpr.path.singleSegment()?.let { currentSourceParameterTypes[rustValueIdentToKotlin(it.cleanIdent())] }
    if (held is SynType.Path) return null
    val segs = pathExpr.path.segments.toList()
    if (segs.isEmpty()) return null
    val methodKt = rustFunctionIdentToKotlin(segs.last().cleanIdent())
    if (segs.size == 1) {
        val rawCalleeIdent = segs[0].cleanIdent()
        val preferLocalForeign = rawCalleeIdent in activeLocalForeignFnRenames

        fun matchesFnIdent(rawDeclIdent: String, ktCallee: String, isForeign: Boolean): Boolean {
            val cleanDecl = rawDeclIdent.removePrefix("r#")
            if (cleanDecl == rawCalleeIdent || rustFunctionIdentToKotlin(cleanDecl) == ktCallee) return true
            if (!isForeign) return false
            val renamed =
                activeLocalForeignFnRenames[cleanDecl]
                    ?: inspector.collidingTopLevelForeignFnRenames[cleanDecl]
                    ?: currentModPathPrefix.lastOrNull()?.let { inspector.collidingInlineForeignFnRenames[it to cleanDecl] }
            return renamed == ktCallee
        }

        fun findInBlockItems(includeRegularFns: Boolean, includeForeignFns: Boolean): SynType? {
            for (item in activeLocalBlockItems) {
                if (includeRegularFns && item is Item.Fn && !itemHasDocOnlyCfg(item) && matchesFnIdent(item.sig.ident.toString(), methodKt, isForeign = false)) {
                    item.sig.typedParamSynTypeAt(argIdx)?.let { return it }
                }
                if (includeForeignFns && item is Item.ForeignMod && !itemHasDocOnlyCfg(item)) {
                    for (foreign in item.items) {
                        if (foreign is ForeignItem.Fn &&
                            !foreignItemHasDocOnlyCfg(foreign) &&
                            matchesFnIdent(foreign.sig.ident.toString(), methodKt, isForeign = true)
                        ) {
                            foreign.sig.typedParamSynTypeAt(argIdx)?.let { return it }
                        }
                    }
                }
            }
            return null
        }

        findInBlockItems(includeRegularFns = !preferLocalForeign, includeForeignFns = true)?.let { return it }
        val localClosureKt = scopeBuilder.resolveLocalKotlinName(rawCalleeIdent) ?: methodKt
        currentLocalClosureParamSynTypes[localClosureKt]?.getOrNull(argIdx)?.let { return it }
        currentTypedLocals[localClosureKt]
            ?.removeSuffix("?")
            ?.trim()
            ?.let { synthesizedSamFnPtrByName[it] }
            ?.inputs
            ?.toList()
            ?.getOrNull(argIdx)
            ?.ty
            ?.let { return it }
        val fnIndex = getFnLookupIndex()
        val candidateSet = linkedSetOf<IndexedFnEntry>()
        fnIndex.entriesByKey[rawCalleeIdent]?.let(candidateSet::addAll)
        fnIndex.entriesByKey[methodKt]?.let(candidateSet::addAll)
        for ((origRaw, renamedKt) in activeLocalForeignFnRenames) {
            if (renamedKt == methodKt) {
                fnIndex.entriesByKey[origRaw]?.let(candidateSet::addAll)
                break
            }
        }
        val orderedCandidates = if (candidateSet.size <= 1) candidateSet.toList() else candidateSet.sortedBy { it.order }
        for (entry in orderedCandidates) {
            if ((!preferLocalForeign || entry.isForeign) && matchesFnIdent(entry.cleanDecl, methodKt, isForeign = entry.isForeign)) {
                entry.typedParams.getOrNull(argIdx)?.let { return it.patType.ty }
            }
        }
        if (preferLocalForeign) {
            findInBlockItems(includeRegularFns = true, includeForeignFns = false)?.let { return it }
            for (entry in orderedCandidates) {
                if (!entry.isForeign && matchesFnIdent(entry.cleanDecl, methodKt, isForeign = false)) {
                    entry.typedParams.getOrNull(argIdx)?.let { return it.patType.ty }
                }
            }
        }
        val structKt = rustTypeIdentToKotlin(rawCalleeIdent)
        val structFieldName = inspector.structFieldNamesByType[structKt]?.getOrNull(argIdx)
        if (structFieldName != null) {
            inspector.structFieldSynTypesByType[structKt]?.get(structFieldName)?.let { return it }
        }
        CrateFnAstRegistry
            .lookupTopFn(headerContext.crateFnAstRegistryKey, rawCalleeIdent)
            ?.sig
            ?.typedParamSynTypeAt(argIdx)
            ?.let { return it }
        return moduleFnParameterType(rawCalleeIdent, argIdx)
    }
    val penultRaw = segs[segs.size - 2].cleanIdent()
    val ownerKt =
        when {
            penultRaw == "Self" -> selfTypeName?.headKotlinTypePath()
            penultRaw.isNotEmpty() && penultRaw.first().isUpperCase() -> rustTypeIdentToKotlin(penultRaw)
            else -> null
        }
    if (ownerKt != null) {
        if (segs.size == 2 && pathExpr.path.leadingColon == null) {
            val importedOwner = scopeBuilder.resolveModuleBinding(penultRaw)?.importedPath
            if (importedOwner == null || importedOwner.substringBeforeLast('.', "") == headerContext.packageName) {
                val owner = resolveTypeAliasOwnerName(ownerKt.simpleKotlinTypeName())
                val variant = rustTypeIdentToKotlin(segs.last().cleanIdent())
                inspector.enumVariantFieldTypes["$owner.$variant"]?.getOrNull(argIdx)?.let { return it }
            }
        }
        val (_, sig) = resolveMethodSignatureForOwner(ownerKt, methodKt) ?: return null
        val typedIdx = if (sig.hasSelfReceiver()) argIdx - 1 else argIdx
        return if (typedIdx >= 0) sig.typedParamSynTypeAt(typedIdx) else null
    }
    return CrateFnAstRegistry
        .lookupTopFn(headerContext.crateFnAstRegistryKey, segs.last().cleanIdent())
        ?.sig
        ?.typedParamSynTypeAt(argIdx)
        ?: moduleFnParameterType(segs.last().cleanIdent(), argIdx)
}

/** The function of the crate that [importedPath] brings into this file as [rawName]. */
internal fun KotlinJ2KEmitter.importedCrateFunction(rawName: String, importedPath: String): Item.Fn? {
    val namespace = currentNamespacePrefix() ?: return null
    val pkg = importedPath.substringBeforeLast('.', "")
    val subpackage =
        when {
            pkg == namespace -> ""
            pkg.startsWith("$namespace.") -> pkg.removePrefix("$namespace.")
            else -> return null
        }
    val key = if (subpackage.isEmpty()) rawName else "$subpackage.$rawName"
    return CrateFnAstRegistry.lookupModuleFn(headerContext.crateFnAstRegistryKey, key)
}

/**
 * The type of parameter [argIdx] of the function this file imports as [rawName], where that is a slice, an array or a
 * callback: the argument has to be given that form. Null where the crate has more than one function of the name and
 * the import does not tell them apart.
 */
private fun KotlinJ2KEmitter.moduleFnParameterType(rawName: String, argIdx: Int): SynType? {
    val key = headerContext.crateFnAstRegistryKey
    val namespace = currentNamespacePrefix()
    val subpackage =
        scopeBuilder
            .resolveModuleBinding(rawName)
            ?.importedPath
            ?.substringBeforeLast('.', "")
            ?.takeIf { namespace != null && it.startsWith("$namespace.") }
            ?.removePrefix("$namespace.")
    val function =
        subpackage?.let { CrateFnAstRegistry.lookupModuleFn(key, "$it.$rawName") }
            ?: CrateFnAstRegistry.lookupModuleFn(key, rawName)
    val type = function?.sig?.typedParamSynTypeAt(argIdx) ?: return null
    val form = unwrapSynType((unwrapSynType(type) as? SynType.Reference)?.elem ?: type)
    return type.takeIf { form is SynType.Slice || form is SynType.Array || form is SynType.FnPtr }
}

internal fun KotlinJ2KEmitter.resolveCalleeExprReturnSynType(
    calleeExpr: Expr,
    selfTypeName: String?,
): SynType? {
    val pathExpr = unwrapParenOrGroupExpr(calleeExpr) as? Expr.Path ?: return null
    if (pathExpr.qself != null) return null
    val segs = pathExpr.path.segments.toList()
    if (segs.isEmpty()) return null
    val methodKt = rustFunctionIdentToKotlin(segs.last().cleanIdent())
    if (segs.size == 1) {
        val rawCalleeIdent = segs[0].cleanIdent()
        val preferLocalForeign = rawCalleeIdent in activeLocalForeignFnRenames

        fun matchesFnIdent(rawDeclIdent: String, ktCallee: String, isForeign: Boolean): Boolean {
            val cleanDecl = rawDeclIdent.removePrefix("r#")
            if (cleanDecl == rawCalleeIdent || rustFunctionIdentToKotlin(cleanDecl) == ktCallee) return true
            if (!isForeign) return false
            val renamed =
                activeLocalForeignFnRenames[cleanDecl]
                    ?: inspector.collidingTopLevelForeignFnRenames[cleanDecl]
                    ?: currentModPathPrefix.lastOrNull()?.let { inspector.collidingInlineForeignFnRenames[it to cleanDecl] }
            return renamed == ktCallee
        }

        fun findRetInBlockItems(includeRegularFns: Boolean, includeForeignFns: Boolean): SynType? {
            for (item in activeLocalBlockItems) {
                if (includeRegularFns && item is Item.Fn && !itemHasDocOnlyCfg(item) && matchesFnIdent(item.sig.ident.toString(), methodKt, isForeign = false)) {
                    return extractReturnSynType(item.sig.output)
                }
                if (includeForeignFns && item is Item.ForeignMod && !itemHasDocOnlyCfg(item)) {
                    for (foreign in item.items) {
                        if (foreign is ForeignItem.Fn &&
                            !foreignItemHasDocOnlyCfg(foreign) &&
                            matchesFnIdent(foreign.sig.ident.toString(), methodKt, isForeign = true)
                        ) {
                            return extractReturnSynType(foreign.sig.output)
                        }
                    }
                }
            }
            return null
        }

        findRetInBlockItems(includeRegularFns = !preferLocalForeign, includeForeignFns = true)?.let { return it }
        val fnIndex = getFnLookupIndex()
        val candidateSet = linkedSetOf<IndexedFnEntry>()
        fnIndex.entriesByKey[rawCalleeIdent]?.let(candidateSet::addAll)
        fnIndex.entriesByKey[methodKt]?.let(candidateSet::addAll)
        for ((origRaw, renamedKt) in activeLocalForeignFnRenames) {
            if (renamedKt == methodKt) {
                fnIndex.entriesByKey[origRaw]?.let(candidateSet::addAll)
                break
            }
        }
        val orderedCandidates = if (candidateSet.size <= 1) candidateSet.toList() else candidateSet.sortedBy { it.order }
        for (entry in orderedCandidates) {
            if ((!preferLocalForeign || entry.isForeign) && matchesFnIdent(entry.cleanDecl, methodKt, isForeign = entry.isForeign)) {
                entry.sig?.let { return extractReturnSynType(it.output) }
            }
        }
        if (preferLocalForeign) {
            findRetInBlockItems(includeRegularFns = true, includeForeignFns = false)?.let { return it }
            for (entry in orderedCandidates) {
                if (!entry.isForeign && matchesFnIdent(entry.cleanDecl, methodKt, isForeign = false)) {
                    entry.sig?.let { return extractReturnSynType(it.output) }
                }
            }
        }
        return CrateFnAstRegistry
            .lookupTopFn(headerContext.crateFnAstRegistryKey, rawCalleeIdent)
            ?.sig
            ?.let { extractReturnSynType(it.output) }
    }
    val penultRaw = segs[segs.size - 2].cleanIdent()
    val ownerKt =
        when {
            penultRaw == "Self" -> selfTypeName?.headKotlinTypePath()
            penultRaw.isNotEmpty() && penultRaw.first().isUpperCase() -> rustTypeIdentToKotlin(penultRaw)
            else -> null
        }
    if (ownerKt != null) {
        val (_, sig) = resolveMethodSignatureForOwner(ownerKt, methodKt) ?: return null
        return extractReturnSynType(sig.output)
    }
    return CrateFnAstRegistry
        .lookupTopFn(headerContext.crateFnAstRegistryKey, segs.last().cleanIdent())
        ?.sig
        ?.let { extractReturnSynType(it.output) }
}

private val STD_ITER_REQ_TRAITS: Set<String> = setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator")

internal data class ConditionalTraitArgumentRequirement(
    val traitPath: Path,
    val borrowedMethods: Set<String>? = null,
)

internal fun KotlinJ2KEmitter.resolveSignatureRequiredTraitForArg(
    sig: Signature,
    argIdx: Int,
    selfTypeName: String?,
): ConditionalTraitArgumentRequirement? {
    val rawParam = sig.typedParamSynTypeAt(argIdx) ?: return null
    var unwrapped = unwrapSynType(rawParam)
    while (unwrapped is SynType.Reference) unwrapped = unwrapSynType(unwrapped.elem)
    fun isKnownTraitName(trKt: String): Boolean =
        trKt in STD_ITER_REQ_TRAITS ||
            trKt in inspector.declaredTraitsByName ||
            trKt in headerContext.crateTraitSupertraits ||
            trKt in headerContext.crateTraitDefaultlessAssocTypes ||
            trKt in headerContext.crateSelfParameterizedTraits ||
            headerContext.crateOwnerImplementedTraits.values.any { trKt in it } ||
            headerContext.crateCrossFileTraitImpls.values.any { specs -> specs.any { it.traitSimpleName == trKt } }
    fun knownRequirement(path: Path): ConditionalTraitArgumentRequirement? =
        path.lastKotlinTypeName()?.takeIf(::isKnownTraitName)?.let { ConditionalTraitArgumentRequirement(path) }
    fun requirementFromBounds(bounds: List<TypeParamBound>): ConditionalTraitArgumentRequirement? =
        bounds
            .filterIsInstance<TypeParamBound.Trait>()
            .firstOrNull {
                it.maybe == null &&
                    (!isImplicitStdlibSupertraitPath(it.path) || it.path.lastKotlinTypeName() in STD_ITER_REQ_TRAITS)
            }?.path
            ?.let { knownRequirement(it) }
    return when (unwrapped) {
        is SynType.TraitObject -> requirementFromBounds(unwrapped.bounds.toList())
        is SynType.ImplTrait -> requirementFromBounds(unwrapped.bounds.toList())
        is SynType.Path -> {
            val singleSeg = unwrapped.unqualifiedPath()?.singleSegment() ?: return null
            if (singleSeg.arguments !is PathArguments.None) return null
            val identKt = rustTypeIdentToKotlin(singleSeg.ident.toString())
            if (isKnownTraitName(identKt)) return knownRequirement(unwrapped.path)
            val sigGenerics = sig.generics
            val tpNames = collectGenericTypeParamNames(sigGenerics)
            if (identKt !in tpNames) return null
            val nonImplicit = linkedMapOf<String, Path>()
            fun recordTraitBound(bound: TypeParamBound) {
                if (bound is TypeParamBound.Trait &&
                    bound.maybe == null &&
                    (!isImplicitStdlibSupertraitPath(bound.path) || bound.path.lastKotlinTypeName() in STD_ITER_REQ_TRAITS)
                ) {
                    bound.path.lastKotlinTypeName()?.let { nonImplicit[it] = bound.path }
                }
            }
            for (gp in sigGenerics.params.toList()) {
                if (gp is GenericParam.TypeParam && rustTypeIdentToKotlin(gp.ident.toString()) == identKt) {
                    gp.bounds.toList().forEach(::recordTraitBound)
                }
            }
            for (pred in sigGenerics.wherePredicatesList()) {
                if (pred is WherePredicate.TypePredicate &&
                    singleUnqualifiedPathIdent(unwrapSynType(pred.boundedTy)) != "Self" &&
                    renderType(pred.boundedTy, selfTypeName = null) == identKt
                ) {
                    pred.bounds.toList().forEach(::recordTraitBound)
                }
            }
            nonImplicit.values.singleOrNull()?.let(::knownRequirement)
        }
        else -> null
    }
}

internal fun KotlinJ2KEmitter.resolveCalleeRequiredTraitForArg(
    calleeExpr: Expr,
    argIdx: Int,
    selfTypeName: String?,
): ConditionalTraitArgumentRequirement? {
    val pathExpr = unwrapParenOrGroupExpr(calleeExpr) as? Expr.Path ?: return null
    if (pathExpr.qself != null) return null
    val segs = pathExpr.path.segments.toList()
    if (segs.isEmpty()) return null
    val methodKt = rustFunctionIdentToKotlin(segs.last().cleanIdent())
    var matchedSig: Signature? = null
    var paramSynTy: SynType? = null
    var matchedFunction: Item.Fn? = null
    if (segs.size == 1) {
        val rawCalleeIdent = segs[0].cleanIdent()
        for (item in activeLocalBlockItems) {
            if (item is Item.Fn && !itemHasDocOnlyCfg(item)) {
                val clean =
                    item.sig.ident
                        .toString()
                        .removePrefix("r#")
                if (clean == rawCalleeIdent || rustFunctionIdentToKotlin(clean) == methodKt) {
                    matchedFunction = item
                    matchedSig = item.sig
                    paramSynTy = item.sig.typedParamSynTypeAt(argIdx)
                    break
                }
            }
        }
        if (matchedSig == null) {
            val fnIndex = getFnLookupIndex()
            val entry =
                (fnIndex.entriesByKey[rawCalleeIdent] ?: fnIndex.entriesByKey[methodKt])
                    ?.firstOrNull { !it.isForeign }
            matchedSig = entry?.sig
            paramSynTy =
                entry
                    ?.typedParams
                    ?.getOrNull(argIdx)
                    ?.patType
                    ?.ty
        }
    } else {
        val penultRaw = segs[segs.size - 2].cleanIdent()
        val ownerKt =
            when {
                penultRaw == "Self" -> selfTypeName?.headKotlinTypePath()
                penultRaw.isNotEmpty() && penultRaw.first().isUpperCase() -> rustTypeIdentToKotlin(penultRaw)
                else -> null
            }
        if (ownerKt != null) {
            val pair = resolveMethodSignatureForOwner(ownerKt, methodKt)
            val crateMethodSig =
                if (pair == null) {
                    CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, ownerKt, segs.last().cleanIdent())
                        ?: CrateFnAstRegistry.lookupMethod(headerContext.crateFnAstRegistryKey, ownerKt, methodKt)
                } else {
                    null
                }
            if (pair != null) {
                matchedSig = pair.second
                val typedIdx = if (pair.second.hasSelfReceiver()) argIdx - 1 else argIdx
                if (typedIdx >= 0) paramSynTy = pair.second.typedParamSynTypeAt(typedIdx)
            } else if (crateMethodSig != null) {
                val (mSig, _, implGen) = crateMethodSig
                matchedSig = mSig.copy(generics = mergeGenerics(implGen, mSig.generics))
                val typedIdx = if (mSig.hasSelfReceiver()) argIdx - 1 else argIdx
                if (typedIdx >= 0) paramSynTy = mSig.typedParamSynTypeAt(typedIdx)
            }
        }
    }
    if (matchedSig == null) {
        val raw = segs.map { it.cleanIdent() }
        val importedPath =
            if (raw.size == 1) {
                val binding = scopeBuilder.resolveModuleBinding(raw.single())
                binding?.takeUnless { it.isModuleImport }?.importedPath
                    ?: importedSimpleNameToPkg[methodKt]?.let { "$it.$methodKt" }
            } else {
                val crossModuleTarget = resolveCrossModulePathTarget(raw)
                if (crossModuleTarget != null && crossModuleTarget.second.isNotEmpty()) return null
                crossModuleTarget?.first ?: resolveKotlinImportPath(raw)
            }
        val namespace = currentNamespacePrefix()
        val inCurrentCrate =
            (namespace != null && importedPath?.startsWith("$namespace.") == true) ||
                (raw.size > 1 && (raw.first() in setOf("crate", "self", "super") || raw.first() in headerContext.selfCrateAliases))
        if (inCurrentCrate) {
            matchedFunction = CrateFnAstRegistry.lookupTopFn(headerContext.crateFnAstRegistryKey, raw.last())
            matchedSig = matchedFunction?.sig
            paramSynTy = matchedSig?.typedParamSynTypeAt(argIdx)
        }
    }
    val rawParam = paramSynTy ?: return null
    var unwrapped = unwrapSynType(rawParam)
    while (unwrapped is SynType.Reference) unwrapped = unwrapSynType(unwrapped.elem)
    fun isKnownTraitName(trKt: String): Boolean =
        trKt in STD_ITER_REQ_TRAITS ||
            trKt in inspector.declaredTraitsByName ||
            trKt in headerContext.crateTraitSupertraits ||
            trKt in headerContext.crateTraitDefaultlessAssocTypes ||
            trKt in headerContext.crateSelfParameterizedTraits ||
            headerContext.crateOwnerImplementedTraits.values.any { trKt in it } ||
            headerContext.crateCrossFileTraitImpls.values.any { specs -> specs.any { it.traitSimpleName == trKt } }
    fun knownRequirement(path: Path): ConditionalTraitArgumentRequirement? =
        path.lastKotlinTypeName()?.takeIf(::isKnownTraitName)?.let { ConditionalTraitArgumentRequirement(path) }
    fun requirementFromBounds(bounds: List<TypeParamBound>): ConditionalTraitArgumentRequirement? =
        bounds
            .filterIsInstance<TypeParamBound.Trait>()
            .firstOrNull {
                it.maybe == null &&
                    (!isImplicitStdlibSupertraitPath(it.path) || it.path.lastKotlinTypeName() in STD_ITER_REQ_TRAITS)
            }?.path
            ?.let { knownRequirement(it) }

    when (unwrapped) {
        is SynType.TraitObject -> return requirementFromBounds(unwrapped.bounds.toList())
        is SynType.ImplTrait -> return requirementFromBounds(unwrapped.bounds.toList())
        is SynType.Path -> {
            val singleSeg = unwrapped.unqualifiedPath()?.singleSegment() ?: return null
            if (singleSeg.arguments !is PathArguments.None) return null
            val identKt = rustTypeIdentToKotlin(singleSeg.ident.toString())
            if (isKnownTraitName(identKt)) return knownRequirement(unwrapped.path)
            val signature = matchedSig ?: return null
            val sigGenerics = signature.generics
            val tpNames = collectGenericTypeParamNames(sigGenerics)
            if (identKt !in tpNames) return null
            val nonImplicit = linkedMapOf<String, Path>()
            fun recordTraitBound(bound: TypeParamBound) {
                if (bound is TypeParamBound.Trait &&
                    bound.maybe == null &&
                    (!isImplicitStdlibSupertraitPath(bound.path) || bound.path.lastKotlinTypeName() in STD_ITER_REQ_TRAITS)
                ) {
                    bound.path.lastKotlinTypeName()?.let { nonImplicit[it] = bound.path }
                }
            }
            for (gp in sigGenerics.params.toList()) {
                if (gp is GenericParam.TypeParam && rustTypeIdentToKotlin(gp.ident.toString()) == identKt) {
                    gp.bounds.toList().forEach(::recordTraitBound)
                }
            }
            for (pred in sigGenerics.wherePredicatesList()) {
                if (pred is WherePredicate.TypePredicate &&
                    singleUnqualifiedPathIdent(unwrapSynType(pred.boundedTy)) != "Self" &&
                    renderType(pred.boundedTy, selfTypeName = null) == identKt
                ) {
                    pred.bounds.toList().forEach(::recordTraitBound)
                }
            }
            val boundPath = nonImplicit.values.singleOrNull() ?: return null
            val requirement = knownRequirement(boundPath) ?: return null
            val traitName = boundPath.lastKotlinTypeName() ?: return requirement
            if (!isSelfParameterizedTraitName(traitName) || segs.last().arguments !is PathArguments.None) return requirement
            val body =
                matchedFunction?.block
                    ?: sameFileLayoutIndex().topFnsByRawName[signature.cleanFnName()]?.takeIf { it.sig === signature }?.block
                    ?: return requirement
            return requirement.copy(borrowedMethods = resolveForwardedBorrowMethods(signature, rawParam, singleSeg.cleanIdent(), body, boundPath))
        }
        else -> return null
    }
}

private fun KotlinJ2KEmitter.resolveForwardedBorrowMethods(
    signature: Signature,
    argument: SynType,
    rawTypeParam: String,
    body: Block,
    traitPath: Path,
    allowDelegation: Boolean = true,
): Set<String>? {
    if (unwrapSynType(argument) !is SynType.Reference) return null
    if (synTypeReferencesIdent(extractReturnSynType(signature.output), rawTypeParam)) return null
    val borrowedInput =
        signature.inputs.toList().filterIsInstance<FnArg.Typed>().singleOrNull { input ->
            synTypeReferencesIdent(input.patType.ty, rawTypeParam)
        } ?: return null
    val pattern = borrowedInput.patType.pat as? Pat.Ident ?: return null
    if (pattern.subpat != null || pattern.byRef != null) return null
    if (signature.generics.params.toList().any { param ->
            if (param is GenericParam.TypeParam && param.ident.cleanIdent() == rawTypeParam) {
                param.bounds.toList().any { bound -> synNodeMentionsRawIdent(rawTypeParam) { it.visitTypeParamBound(bound) } }
            } else {
                synNodeMentionsRawIdent(rawTypeParam) { it.visitGenericParam(param) }
            }
        }
    ) {
        return null
    }
    if (signature.generics.wherePredicatesList().any { predicate ->
            if (predicate is WherePredicate.TypePredicate && predicate.boundedTy
                    .unqualifiedPath()
                    ?.singleSegment()
                    ?.cleanIdent() == rawTypeParam
            ) {
                predicate.bounds.toList().any { bound -> synNodeMentionsRawIdent(rawTypeParam) { it.visitTypeParamBound(bound) } }
            } else {
                synNodeMentionsRawIdent(rawTypeParam) { it.visitWherePredicate(predicate) }
            }
        }
    ) {
        return null
    }

    // The adapter has its own concrete Self. Only calls forwarded to the borrowed owner may observe it.
    val binding = pattern.ident.cleanIdent()
    if (allowDelegation) {
        resolveDelegatedBorrowMethods(signature, binding, body, traitPath)?.let { return it }
    }
    val methods = linkedSetOf<String>()
    val uses =
        object : SynPathPredicateVisitor() {
            private var inDeferredBody = false

            private fun isBorrowedBinding(path: Path): Boolean =
                path.leadingColon == null && path.singleSegment()?.cleanIdent() == binding

            override fun visitExpr(e: Expr) {
                val wasDeferred = inDeferredBody
                inDeferredBody = wasDeferred || e is Expr.Closure || e is Expr.Async
                try {
                    super.visitExpr(e)
                } finally {
                    inDeferredBody = wasDeferred
                }
            }

            override fun visitExprMethodCall(e: Expr.MethodCall) {
                val receiver = unwrapParenOrGroupExpr(e.receiver).unqualifiedPath()
                if (inDeferredBody || receiver == null || !isBorrowedBinding(receiver)) {
                    super.visitExprMethodCall(e)
                    return
                }
                methods += e.method.cleanIdent()
                e.turbofish?.let(::visitAngleBracketedGenericArguments)
                e.args.toList().forEach(::visitExpr)
            }

            override fun visitPath(p: Path) {
                if (isBorrowedBinding(p) || p.segments.toList().any { it.cleanIdent() == rawTypeParam }) {
                    markMatched()
                } else {
                    super.visitPath(p)
                }
            }

            override fun visitPatIdent(p: Pat.Ident) {
                if (p.ident.cleanIdent() == binding) markMatched() else super.visitPatIdent(p)
            }

            override fun visitMacro(m: Macro) {
                markMatched()
            }
        }
    uses.visitBlock(body)
    return methods.takeUnless { uses.matched }
}

private fun KotlinJ2KEmitter.resolveDelegatedBorrowMethods(
    signature: Signature,
    binding: String,
    body: Block,
    traitPath: Path,
): Set<String>? {
    val statement = body.stmts.singleOrNull() as? Stmt.ExprStmt ?: return null
    val call = unwrapParenOrGroupExpr(statement.expr) as? Expr.Call ?: return null
    val callee = unwrapParenOrGroupExpr(call.func).unqualifiedPath()?.takeIf { it.leadingColon == null }?.singleSegment() ?: return null
    if (callee.arguments !is PathArguments.None || callee.cleanIdent() == signature.cleanFnName()) return null
    val forwardedArg =
        call.args
            .toList()
            .singleOrNull()
            ?.let(::unwrapParenOrGroupExpr)
            ?.unqualifiedPath() ?: return null
    if (forwardedArg.leadingColon != null || forwardedArg.singleSegment()?.cleanIdent() != binding) return null

    val callerModule = headerContext.crateSymbolSubpackages[rustFunctionIdentToKotlin(signature.cleanFnName())]?.singleOrNull() ?: return null
    val calleeModule = headerContext.crateSymbolSubpackages[rustFunctionIdentToKotlin(callee.cleanIdent())]?.singleOrNull() ?: return null
    if (callerModule != calleeModule) return null
    val leaf = CrateFnAstRegistry.lookupTopFn(headerContext.crateFnAstRegistryKey, callee.cleanIdent()) ?: return null
    if (leaf.sig.inputs.size != 1) return null
    val leafParam = leaf.sig.typedParamSynTypeAt(0) ?: return null
    val leafBorrow = unwrapSynType(leafParam) as? SynType.Reference ?: return null
    val leafTypeParam = singleUnqualifiedPathIdent(leafBorrow.elem) ?: return null
    if (leafTypeParam !in leaf.sig.generics.typeParamIdentNames()) return null
    val leafBound =
        collectBoundsForNamedGenericParam(leaf.sig.generics, rustTypeIdentToKotlin(leafTypeParam))
            .filterIsInstance<TypeParamBound.Trait>()
            .singleOrNull { it.maybe == null && !isImplicitStdlibSupertraitPath(it.path) }
            ?.path ?: return null
    if (traitPath.segments.last()?.arguments !is PathArguments.None || leafBound.segments.last()?.arguments !is PathArguments.None) return null
    val expected = traitPath.lastKotlinTypeName()?.let { lookupDeclaredTraitAst(it, traitPath) } ?: return null
    if (leafBound.lastKotlinTypeName()?.let { lookupDeclaredTraitAst(it, leafBound) } != expected) return null
    return resolveForwardedBorrowMethods(leaf.sig, leafParam, leafTypeParam, leaf.block, leafBound, allowDelegation = false)
}

internal fun KotlinJ2KEmitter.coerceExprViaConditionalTraitAdapterIfNeeded(
    sourceExpr: Expr,
    renderedExpr: String,
    requirement: ConditionalTraitArgumentRequirement,
    selfTypeName: String?,
): String =
    coerceExprViaConditionalTraitAdapterIfNeeded(
        sourceExpr,
        renderedExpr,
        requirement.traitPath.lastKotlinTypeName(),
        selfTypeName,
        requirement.borrowedMethods,
        requirement.traitPath,
    )

internal fun KotlinJ2KEmitter.coerceExprViaConditionalTraitAdapterIfNeeded(
    sourceExpr: Expr,
    renderedExpr: String,
    expectedTraitOrType: String?,
    selfTypeName: String?,
    borrowedMethods: Set<String>? = null,
    expectedTraitPath: Path? = null,
): String {
    val targetSimple = expectedTraitOrType?.trim()?.takeIf { lookupDeclaredTraitAst(it, expectedTraitPath) != null } ?: return renderedExpr
    val exprTy = inferExprRenderedType(sourceExpr, selfTypeName)?.removeSuffix("?")?.trim() ?: return renderedExpr
    val exprBase = exprTy.simpleKotlinTypeName()
    if (exprBase.isEmpty() || exprBase == targetSimple) return renderedExpr
    val adapterMethod = resolveConditionalTraitAdapterMethod(exprBase, targetSimple, borrowedMethods, expectedTraitPath) ?: return renderedExpr
    if (renderedExpr.endsWith(".$adapterMethod()")) return renderedExpr
    return if (isAtomicPostfixReceiver(sourceExpr, renderedExpr)) {
        "$renderedExpr.$adapterMethod()"
    } else {
        "($renderedExpr).$adapterMethod()"
    }
}

internal fun KotlinJ2KEmitter.resolveDirectDerefTarget(curTy: String): String? {
    rustManuallyDropPayload(curTy)?.let { return it }
    val parsed = curTy.asKotlinRenderedType() ?: return null
    val ownerSimple = parsed.simpleName
    if (ownerSimple.isEmpty()) return null
    if (ownerSimple == "IoSlice" && ownerSimple !in inspector.declaredTypeNames) {
        return if (headerContext.rawAbiMode) "List<UByte>" else "SliceRef<UByte>"
    }
    if (ownerSimple == "IoSliceMut" && ownerSimple !in inspector.declaredTypeNames) {
        return if (headerContext.rawAbiMode) "MutableList<UByte>" else "SliceMut<UByte>"
    }
    for (item in file.items) {
        val impl = item as? Item.Impl ?: continue
        if (itemHasDocOnlyCfg(impl)) continue
        if (impl.traitPath?.path?.lastIdentText() != "Deref") continue
        val directOwner = extractDirectOwnerTypeName(impl.selfType, impl.generics) ?: continue
        if (directOwner != ownerSimple) continue
        val selfAngle =
            (unwrapSynType(impl.selfType) as? SynType.Path)
                ?.path
                ?.segments
                ?.toList()
                ?.lastOrNull()
                ?.arguments as? PathArguments.AngleBracketed
        val implTpNames = impl.generics.kotlinTypeParamNames().toSet()
        val paramNames =
            selfAngle
                ?.args
                ?.toList()
                .orEmpty()
                .filterIsInstance<GenericArgument.TypeArg>()
                .mapNotNull { tArg ->
                    (unwrapSynType(tArg.type) as? SynType.Path)
                        ?.takeIf { it.qself == null && it.path.segments.len() == 1 }
                        ?.path
                        ?.lastCleanIdent()
                        ?.let(::rustTypeIdentToKotlin)
                        ?.takeIf { it in implTpNames }
                }
        val substMap = paramNames.zip(parsed.typeArgs).toMap()
        val targetSyn =
            impl.items
                .filterIsInstance<ImplItem.AssocType>()
                .firstOrNull { it.ident.toString().removePrefix("r#") == "Target" }
                ?.ty
                ?: impl.items
                    .filterIsInstance<ImplItem.Fn>()
                    .firstOrNull {
                        it.sig.ident
                            .toString()
                            .removePrefix("r#") == "deref"
                    }?.sig
                    ?.output
                    ?.let { (it as? ReturnType.TypeReturn)?.ty }
                    ?.let { retSyn ->
                        val r = unwrapSynType(retSyn)
                        if (r is SynType.Reference) r.elem else r
                    }
        if (targetSyn != null) {
            val prevSubst = substitutedTypeParamTypes
            substitutedTypeParamTypes = prevSubst + substMap
            val rendered =
                try {
                    renderType(targetSyn, curTy)
                } finally {
                    substitutedTypeParamTypes = prevSubst
                }.removeSuffix("?").trim()
            if (rendered.isNotEmpty() && !rendered.endsWith(".Target") && rendered != "Target") {
                return rendered
            }
        }
    }
    val crateSpec =
        scopedAbiKeysForRenderedType(curTy).firstNotNullOfOrNull { headerContext.crateDerefTargetSpecs[it] }
            ?: headerContext.crateDerefTargetSpecs[ownerSimple]
    if (crateSpec == null) {
        if (ownerSimple == "CString" && "CString" !in inspector.declaredTypeNames) {
            return "CStr"
        }
        if (ownerSimple == "IoSlice" && ownerSimple !in inspector.declaredTypeNames) {
            return if (headerContext.rawAbiMode) "List<UByte>" else "SliceRef<UByte>"
        }
        if (ownerSimple == "IoSliceMut" && ownerSimple !in inspector.declaredTypeNames) {
            return if (headerContext.rawAbiMode) "MutableList<UByte>" else "SliceMut<UByte>"
        }
        stdlibDerefGuardTargetType(parsed.nonNullText)?.let { return it }
        return null
    }
    if (crateSpec.targetRenderedType.isEmpty()) return null
    val substMap =
        crateSpec.ownerTypeParams
            .map { rustTypeIdentToKotlin(it) }
            .zip(parsed.typeArgs)
            .toMap()
    return substituteTypeParamsLexical(crateSpec.targetRenderedType, substMap)
}

internal fun KotlinJ2KEmitter.isRustReferenceValueExpr(
    expr: Expr,
    selfTypeName: String?,
): Boolean {
    val unwrapped = unwrapParenOrGroupExpr(expr)
    if (unwrapped is Expr.Reference) return true
    if (unwrapped is Expr.Path && unwrapped.qself == null && unwrapped.path.segments.len() == 1) {
        val raw = unwrapped.path.firstCleanIdent() ?: return false
        if (raw == "self") return currentReceiverIsSharedBorrow || currentReceiverIsMutBorrow
        val ktLocal = scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw)
        if (ktLocal in currentRefTypedLocals) return true
        val paramOrLocalSyn = currentSourceParameterTypes[ktLocal] ?: currentSourceParameterTypes[raw]
        if (paramOrLocalSyn != null && unwrapSynType(paramOrLocalSyn) is SynType.Reference) return true
    }
    return false
}

internal fun substituteTypeParamsLexical(
    rendered: String,
    substMap: Map<String, String>,
): String {
    if (substMap.isEmpty()) return rendered
    val tokens = KotlinTokenWalker(rendered).tokens
    if (tokens.isEmpty()) return rendered
    val sb = StringBuilder(rendered.length)
    var cursor = 0
    for (i in tokens.indices) {
        val tok = tokens[i]
        if (tok.start > cursor) sb.append(rendered, cursor, tok.start)
        val prev = tokens.getOrNull(i - 1)
        val isMember = prev is KotlinLexToken.Punct && prev.ch == '.'
        if (!isMember && tok is KotlinLexToken.Ident && tok.rawText in substMap) {
            sb.append(substMap[tok.rawText])
        } else {
            sb.append(rendered, tok.start, tok.end)
        }
        cursor = tok.end
    }
    if (cursor < rendered.length) sb.append(rendered, cursor, rendered.length)
    return sb.toString()
}

internal fun KotlinJ2KEmitter.castTraitDefaultThisToSelfIfNeeded(
    renderedExpr: String,
    expectedType: String? = null,
    allowTypeParamTarget: Boolean = false,
): String {
    val selfTp = currentTraitSelfTypeParam ?: return renderedExpr
    if (!inTraitDefaultMethodBody || renderedExpr.trim() != "this") return renderedExpr
    val cleanExp = expectedType?.removeSuffix("?")?.trim()?.takeIf { it.isNotEmpty() } ?: return renderedExpr
    val expSimple = cleanExp.simpleKotlinTypeName()
    val enclosingTraitName = currentEnclosingTraitDecl?.ident?.toString()?.let(::rustTypeIdentToKotlin)
    if (enclosingTraitName != null && expSimple == enclosingTraitName) return renderedExpr
    val starProjectableEnclosing =
        enclosingTraitName != null && isStarProjectableSelfBoundTrait(enclosingTraitName, currentEnclosingTraitDecl)
    val enclRetMentionsSelfTp =
        currentEnclosingReturnRenderedType?.let { KotlinTokenWalker(it).containsIdentifier(selfTp) } == true
    val matchesSelf = cleanExp == selfTp || cleanExp == "Self"
    val isTypeParamLike =
        allowTypeParamTarget &&
            (!starProjectableEnclosing || enclRetMentionsSelfTp) &&
            expSimple.isNotEmpty() &&
            expSimple[0].isUpperCase() &&
            expSimple !in inspector.declaredTypeNames &&
            (expSimple.length == 1 || resolveNumericKind(cleanExp) == null) &&
            cleanExp !in setOf("Unit", "Boolean", "Char", "String", "StringBuilder", "Any", "Nothing")
    if (!matchesSelf && !isTypeParamLike) return renderedExpr
    currentTraitDefaultMethodNeedsUncheckedCastSuppress = true
    return "(this as $selfTp)"
}

internal fun KotlinJ2KEmitter.typeImplementsTraitTransitive(
    typeNameRaw: String,
    requiredTraitSimple: String,
): Boolean {
    val startSimple = typeNameRaw.headKotlinTypePath().trim()
    if (startSimple.isEmpty() || requiredTraitSimple.isEmpty()) return false
    val directTraits = linkedSetOf<String>()
    getMethodLookupIndex().implTraitsByOwner[startSimple]?.let(directTraits::addAll)
    headerContext.crateOwnerImplementedTraits[startSimple]?.let(directTraits::addAll)
    for (k in scopedAbiKeysForRenderedType(typeNameRaw)) {
        headerContext.crateOwnerImplementedTraits[k]?.let(directTraits::addAll)
        headerContext.crateCrossFileTraitImpls[k]?.mapTo(directTraits) { it.traitSimpleName }
    }
    headerContext.crateCrossFileTraitImpls[startSimple]?.mapTo(directTraits) { it.traitSimpleName }
    val queue = ArrayDeque(directTraits)
    val visited = hashSetOf<String>()
    while (queue.isNotEmpty()) {
        val tr = queue.removeFirst()
        if (!visited.add(tr)) continue
        if (tr == requiredTraitSimple) return true
        inspector.traitSupertraits[tr]?.forEach(queue::addLast)
        headerContext.crateTraitSupertraits[tr]?.forEach(queue::addLast)
    }
    return false
}

internal fun KotlinJ2KEmitter.coerceExprViaDerefIfNeeded(
    sourceExpr: Expr,
    renderedExpr: String,
    expectedType: String?,
    selfTypeName: String?,
    requiredTrait: String? = null,
): String {
    val cleanExpected = expectedType?.trim()?.removeSuffix("?")?.takeIf { it.isNotEmpty() } ?: return renderedExpr
    if (cleanExpected in setOf("Unit", "Any", "Nothing", "CVoid", "*") || '(' in cleanExpected || "->" in cleanExpected) {
        return renderedExpr
    }
    if (currentEnclosingFunctionName == "deref" && renderedExpr == "this") return renderedExpr
    val trimmedExpr = renderedExpr.trim()
    if (trimmedExpr == "null" || trimmedExpr.startsWith("error(")) return renderedExpr
    val inferredActual = inferExprRenderedType(sourceExpr, selfTypeName)?.trim()
    if (cleanExpected.simpleKotlinTypeName() == "Path" &&
        "Path" !in inspector.declaredTypeNames &&
        !trimmedExpr.startsWith("Path.new(") &&
        (trimmedExpr.startsWith("\"") || inferredActual == "String")
    ) {
        val pathRef =
            if ("Path" in importedSimpleNameToPkg) {
                "Path"
            } else {
                val stdNs = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
                bindOrQualifyResolvedCrossSymbol("$stdNs.path.Path")
            }
        return "$pathRef.new($renderedExpr)"
    }
    if (trimmedExpr.startsWith("\"")) return renderedExpr
    val mutablePlaceInner = mutablePlaceValueType(inferredActual)
    if (mutablePlaceInner != null &&
        mutablePlaceValueType(cleanExpected) == null &&
        !trimmedExpr.endsWith(".get()")
    ) {
        val cleanInner = mutablePlaceInner.removeSuffix("?").trim()
        if (cleanInner == cleanExpected || cleanInner.headKotlinTypePath() == cleanExpected.headKotlinTypePath()) {
            val atom = if (isAtomicPostfixReceiver(sourceExpr, trimmedExpr)) trimmedExpr else "($trimmedExpr)"
            return "$atom.get()"
        }
    }

    val isTraitBoundedTypeParamTarget =
        requiredTrait != null &&
            '.' !in cleanExpected &&
            '<' !in cleanExpected &&
            cleanExpected !in inspector.declaredTypeNames &&
            cleanExpected !in headerContext.crateSymbolSubpackages &&
            cleanExpected.firstOrNull()?.isUpperCase() == true

    fun matchesExpectedDerefTarget(candTy: String): Boolean {
        val cand = candTy.removeSuffix("?").trim().asKotlinRenderedType() ?: return false
        if (isTraitBoundedTypeParamTarget && typeImplementsTraitTransitive(candTy, requiredTrait)) {
            return true
        }
        val exp = cleanExpected.asKotlinRenderedType() ?: return false
        val headsMatch =
            cand.simpleName == exp.simpleName ||
                (cand.simpleName == "MutableList" && exp.simpleName == "List")
        if (!headsMatch) return false
        if (cand.typeArgs.isEmpty() && exp.typeArgs.isEmpty()) return true
        if (cand.typeArgs.isEmpty() || exp.typeArgs.isEmpty() || cand.typeArgs.size != exp.typeArgs.size) return false
        return cand.typeArgs.zip(exp.typeArgs).all { (cArg, eArg) ->
            val cleanEArg = eArg.trim()
            val isUnresolvedGenericPlaceholder =
                cleanEArg == "*" ||
                    (
                        cleanEArg.length == 1 &&
                            cleanEArg[0].isUpperCase() &&
                            cleanEArg !in inspector.declaredTypeNames &&
                            cleanEArg !in headerContext.crateSymbolSubpackages
                    )
            isUnresolvedGenericPlaceholder || cArg.simpleKotlinTypeName() == eArg.simpleKotlinTypeName()
        }
    }

    val initialCurTy =
        (
            currentTypedLocals[trimmedExpr]
                ?: madeArrayType(trimmedExpr)
                ?: inferExprRenderedType(sourceExpr, selfTypeName)
                ?: if (trimmedExpr == "this") selfTypeName else null
        )?.removeSuffix("?")?.trim()
    if ((cleanExpected.asKotlinRenderedType()?.simpleName == "Iterator" || requiredTrait == "Iterator") &&
        !hasCrateDeclaredTrait("Iterator") &&
        !trimmedExpr.endsWith(".iterator()")
    ) {
        val unwrappedSrc = unwrapParenOrGroupExpr(sourceExpr)
        val curSimple = initialCurTy?.asKotlinRenderedType()?.simpleName
        if (isPointerSizedRange(initialCurTy)) return "${asIterableRange(sourceExpr, initialCurTy, trimmedExpr)}.iterator()"
        val isKotlinIterableOrRange =
            curSimple in
                setOf("List", "MutableList", "IntRange", "LongRange", "UIntRange", "ULongRange", "CharRange", "Iterable", "MutableIterable", "Collection", "Set", "ArrayDeque") ||
                unwrappedSrc is Expr.Range ||
                (
                    unwrappedSrc is Expr.MethodCall &&
                        unwrappedSrc.method.toString().removePrefix("r#") in setOf("map", "filter", "filter_map", "flat_map", "rev", "take", "skip") &&
                        (
                            trimmedExpr.contains(".map(") ||
                                trimmedExpr.contains(".filter(") ||
                                trimmedExpr.contains(".asReversed()") ||
                                trimmedExpr.contains(" until ") ||
                                trimmedExpr.contains("..")
                        )
                )
        if (isKotlinIterableOrRange) {
            val atom = if (isAtomicPostfixReceiver(sourceExpr, renderedExpr)) renderedExpr else "($renderedExpr)"
            return "$atom.iterator()"
        }
    }
    var curTy = initialCurTy ?: return renderedExpr
    if (curTy == "StringBuilder" && cleanExpected == "String") {
        val atom = if (isAtomicPostfixReceiver(sourceExpr, renderedExpr)) renderedExpr else "($renderedExpr)"
        return "$atom.toString()"
    }
    if (isRenderedRustStr(cleanExpected) && isRenderedRustOwnedString(curTy)) {
        return "${atomicRecvExpr(sourceExpr, renderedExpr)}.asStr()"
    }
    if (cleanExpected.simpleKotlinTypeName() == "CStr" &&
        curTy.simpleKotlinTypeName() == "CString" &&
        "CString" !in inspector.declaredTypeNames &&
        !trimmedExpr.endsWith(".deref()") &&
        !trimmedExpr.endsWith(".asCStr()")
    ) {
        return "${atomicRecvExpr(sourceExpr, renderedExpr)}.deref()"
    }
    if (cleanExpected.simpleKotlinTypeName() == "Arguments" &&
        curTy == "String" &&
        "Arguments" !in inspector.declaredTypeNames &&
        !trimmedExpr.startsWith("Arguments.fromStr(")
    ) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.fmt.Arguments")
        return "Arguments.fromStr($renderedExpr)"
    }
    if (matchesExpectedDerefTarget(curTy)) return renderedExpr
    val cleanCurTy = curTy.removePrefix("kotlin.").trim()
    val parsedCurForVec = cleanCurTy.asKotlinRenderedType()
    val parsedExpForSlice = cleanExpected.asKotlinRenderedType()
    if (!headerContext.rawAbiMode &&
        parsedCurForVec?.simpleName in setOf("RustArray", "SliceMut", "SliceRef") &&
        parsedExpForSlice?.simpleName in setOf("SliceRef", "SliceMut")
    ) {
        if (parsedCurForVec?.simpleName == "RustArray" ||
            parsedCurForVec?.simpleName == parsedExpForSlice?.simpleName ||
            (parsedCurForVec?.simpleName == "SliceMut" && parsedExpForSlice?.simpleName == "SliceRef")
        ) {
            return renderedExpr
        }
    }
    if (parsedCurForVec?.simpleName == "Vec" &&
        "Vec" !in inspector.declaredTypeNames &&
        !trimmedExpr.endsWith(".asSlice()") &&
        !trimmedExpr.endsWith(".asMutSlice()") &&
        !trimmedExpr.endsWith(".asSliceRef()") &&
        !trimmedExpr.endsWith(".asSliceMut()")
    ) {
        when (parsedExpForSlice?.simpleName) {
            "SliceRef" -> return "${atomicRecvExpr(sourceExpr, renderedExpr)}.asSliceRef()"
            "SliceMut" -> return "${atomicRecvExpr(sourceExpr, renderedExpr)}.asSliceMut()"
            "List" -> return "${atomicRecvExpr(sourceExpr, renderedExpr)}.asSlice()"
            "MutableList" -> {
                val expectedElem = parsedExpForSlice.typeArgs.first()
                val elem = expectedElem.takeIf { resolveNumericKind(it) != null } ?: inferredVecElement(sourceExpr, selfTypeName) ?: parsedCurForVec.typeArgs.first()
                return renderVecView(renderedExpr, if (elem == "*") expectedElem else elem)
            }
        }
    }
    if (!headerContext.rawAbiMode &&
        parsedCurForVec?.simpleName == "IoSlice" &&
        parsedExpForSlice?.simpleName == "SliceRef" &&
        !trimmedExpr.endsWith(".asSliceRef()")
    ) {
        return "${atomicRecvExpr(sourceExpr, renderedExpr)}.asSliceRef()"
    }
    if (!headerContext.rawAbiMode &&
        parsedCurForVec?.simpleName == "IoSliceMut" &&
        parsedExpForSlice?.simpleName in setOf("SliceRef", "SliceMut")
    ) {
        return if (parsedExpForSlice?.simpleName == "SliceMut") {
            "${atomicRecvExpr(sourceExpr, renderedExpr)}.asSliceMut()"
        } else {
            "${atomicRecvExpr(sourceExpr, renderedExpr)}.asSliceRef()"
        }
    }
    val alreadyRenderedAsList =
        trimmedExpr.startsWith("List(") ||
            trimmedExpr.startsWith("listOf(") ||
            trimmedExpr.startsWith("mutableListOf(") ||
            trimmedExpr.endsWith(".asList()") ||
            trimmedExpr.endsWith(".toMutableList()")
    if (!alreadyRenderedAsList) {
        val parsedExpected = cleanExpected.asKotlinRenderedType()
        val expectedHead = parsedExpected?.simpleName
        val expectedElem =
            if (expectedHead in setOf("List", "MutableList", "Collection", "Iterable")) {
                parsedExpected
                    ?.typeArgs
                    ?.singleOrNull()
                    ?.removePrefix("kotlin.")
                    ?.trim()
            } else {
                null
            }
        if (expectedElem != null && PrimitiveArrayTypeCatalog.arrayTypeForElem(aliasedElementType(expectedElem)) == cleanCurTy) {
            if (expectedHead == "MutableList" && isLentForWriting(sourceExpr, null)) {
                return renderLiveArrayView(renderedExpr, cleanCurTy) ?: renderOwnArrayView(renderedExpr, cleanCurTy, "")
            }
            val suffix = if (expectedHead == "MutableList") ".toMutableList()" else ".asList()"
            return if (isAtomicPostfixReceiver(sourceExpr, renderedExpr)) "$renderedExpr$suffix" else "($renderedExpr)$suffix"
        }
    }
    val hopOwners = mutableListOf<String>()
    for (hop in 1..4) {
        val nextTy = resolveDirectDerefTarget(curTy)?.removeSuffix("?")?.trim() ?: return renderedExpr
        if (nextTy == curTy) return renderedExpr
        if (curTy.headKotlinTypePath().simpleKotlinTypeName() == "Box" &&
            "Box" !in inspector.declaredTypeNames &&
            (
                nextTy.simpleKotlinTypeName() in inspector.declaredTraitsByName ||
                    nextTy.simpleKotlinTypeName() in headerContext.crateTraitSupertraits
            )
        ) {
            return renderedExpr
        }
        hopOwners += curTy.headKotlinTypePath()
        if (matchesExpectedDerefTarget(nextTy)) {
            if (renderedExpr.trim().removeSurrounding("(", ")").endsWith(".deref()")) return renderedExpr
            // A boxed slice is the list itself in Kotlin, whatever the box is called here.
            if (hop == 1 && curTy.headKotlinTypePath() == "Box" && nextTy.headKotlinTypePath() == "List") return renderedExpr
            for (owner in hopOwners) {
                if (owner.isNotEmpty()) registerCompanionExtensionImportIfNeeded("$owner.deref")
            }
            val base =
                if (isAtomicPostfixReceiver(sourceExpr, renderedExpr)) {
                    renderedExpr
                } else {
                    "($renderedExpr)"
                }
            val useDerefMut =
                hop == 1 &&
                    cleanExpected.headKotlinTypePath() == "MutableList" &&
                    hopOwners.singleOrNull()?.simpleKotlinTypeName() == "IoSliceMut"
            return if (useDerefMut) "$base.derefMut()" else base + ".deref()".repeat(hop)
        }
        curTy = nextTy
    }
    return renderedExpr
}

internal fun substituteKotlinTypeIdent(
    renderedType: String,
    subst: Map<String, String>,
): String {
    if (subst.isEmpty()) return renderedType
    if (renderedType in subst) return subst.getValue(renderedType)
    val sb = StringBuilder()
    var i = 0
    while (i < renderedType.length) {
        val ch = renderedType[i]
        if (ch.isLetter() || ch == '_') {
            var j = i + 1
            while (j < renderedType.length && (renderedType[j].isLetterOrDigit() || renderedType[j] == '_')) j++
            val tok = renderedType.substring(i, j)
            sb.append(subst[tok] ?: tok)
            i = j
        } else {
            sb.append(ch)
            i++
        }
    }
    return sb.toString()
}

internal fun replaceSelfSynTypeInSig(
    ty: SynType,
    replacement: SynType?,
): SynType {
    if (replacement == null) return ty
    return when (ty) {
        is SynType.Paren -> ty.copy(elem = replaceSelfSynTypeInSig(ty.elem, replacement))
        is SynType.Group -> ty.copy(elem = replaceSelfSynTypeInSig(ty.elem, replacement))
        is SynType.Reference -> ty.copy(elem = replaceSelfSynTypeInSig(ty.elem, replacement))
        is SynType.Ptr -> ty.copy(elem = replaceSelfSynTypeInSig(ty.elem, replacement))
        is SynType.Slice -> ty.copy(elem = replaceSelfSynTypeInSig(ty.elem, replacement))
        is SynType.Tuple -> ty.copy(elems = ty.elems.copy(copyValue = { elem -> replaceSelfSynTypeInSig(elem, replacement) }))
        is SynType.Path ->
            if (ty.qself == null && ty.path.segments.size == 1 && ty.path.firstCleanIdent() == "Self") {
                replacement
            } else {
                val updatedSegs =
                    ty.path.segments.copy(
                        copyValue = { seg ->
                            when (val args = seg.arguments) {
                                is PathArguments.AngleBracketed ->
                                    seg.copy(
                                        arguments =
                                            args.copy(
                                                args =
                                                    args.args.copy(
                                                        copyValue = { ga ->
                                                            if (ga is GenericArgument.TypeArg) {
                                                                ga.copy(type = replaceSelfSynTypeInSig(ga.type, replacement))
                                                            } else {
                                                                ga
                                                            }
                                                        },
                                                    ),
                                            ),
                                    )
                                else -> seg
                            }
                        },
                    )
                ty.copy(
                    qself = ty.qself?.let { qs -> qs.copy(ty = replaceSelfSynTypeInSig(qs.ty, replacement)) },
                    path = Path(ty.path.leadingColon, updatedSegs),
                )
            }
        else -> ty
    }
}

internal fun extractFnTraitBoundInputSynTypes(bound: TypeParamBound): List<SynType>? {
    if (bound !is TypeParamBound.Trait || bound.maybe != null) return null
    val lastSeg = bound.path.segments.last() ?: return null
    val rawName = lastSeg.cleanIdent()
    if (rawName !in setOf("Fn", "FnMut", "FnOnce")) return null
    val paren = lastSeg.arguments as? PathArguments.Parenthesized ?: return null
    return paren.inputs.toList().map { it.ty }
}

internal fun extractFnTraitBoundOutputSynType(bound: TypeParamBound): SynType? {
    if (bound !is TypeParamBound.Trait || bound.maybe != null) return null
    val lastSeg = bound.path.segments.last() ?: return null
    val rawName = lastSeg.cleanIdent()
    if (rawName !in setOf("Fn", "FnMut", "FnOnce")) return null
    return when (val args = lastSeg.arguments) {
        is PathArguments.Parenthesized -> extractReturnSynType(args.output)
        is PathArguments.AngleBracketed ->
            args.args
                .toList()
                .filterIsInstance<GenericArgument.AssocTypeArg>()
                .firstOrNull { it.assoc.ident.toString() == "Output" }
                ?.assoc
                ?.ty
        else -> null
    }
}

internal fun KotlinJ2KEmitter.substituteCallReturnType(
    sig: Signature,
    implGenerics: Generics?,
    implSelfType: SynType?,
    explicitTypeArgs: List<SynType>,
    callArgs: List<Expr>,
    selfTypeName: String?,
): String? {
    val out = sig.output as? ReturnType.TypeReturn ?: return null
    val allParams =
        (implGenerics?.params?.toList().orEmpty() + sig.generics.params.toList())
            .filterIsInstance<GenericParam.TypeParam>()
            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
            .distinct()
    val effectiveOutTy = replaceSelfSynTypeInSig(out.ty, implSelfType)
    val implSelfRendered = implSelfType?.let { renderType(it, selfTypeName) } ?: selfTypeName
    val prevActiveTps = activeTypeParamNames
    if (allParams.isNotEmpty()) {
        activeTypeParamNames = prevActiveTps + allParams
    }
    val baseRendered =
        try {
            renderType(effectiveOutTy, implSelfRendered)
        } finally {
            activeTypeParamNames = prevActiveTps
        }
    if (allParams.isEmpty()) return baseRendered
    val tpSet = allParams.toSet()
    val subst = linkedMapOf<String, String>()
    explicitTypeArgs.forEachIndexed { idx, tArg ->
        if (idx < allParams.size && tArg !is SynType.Infer) {
            subst[allParams[idx]] = renderType(tArg, selfTypeName)
        }
    }
    fun matchParamAndArg(paramTy: SynType, argRenderedRaw: String) {
        val effectiveParam = replaceSelfSynTypeInSig(unwrapSynType(paramTy), implSelfType)
        when (val u = unwrapSynType(effectiveParam)) {
            is SynType.Reference -> {
                val unwrappedArg = mutableReferencePointeeType(argRenderedRaw) ?: argRenderedRaw
                matchParamAndArg(u.elem, unwrappedArg)
            }
            is SynType.Path -> {
                if (u.qself != null) return
                val seg = u.path.segments.last() ?: return
                val pIdent = seg.cleanIdent()
                val pArgs =
                    (seg.arguments as? PathArguments.AngleBracketed)
                        ?.args
                        ?.toList()
                        ?.filterIsInstance<GenericArgument.TypeArg>()
                        .orEmpty()
                if (u.path.segments.size == 1 && pArgs.isEmpty()) {
                    val tpKt = rustTypeIdentToKotlin(pIdent)
                    if (tpKt in tpSet) {
                        if (tpKt !in subst) subst[tpKt] = argRenderedRaw.trim()
                        return
                    }
                }
                if (u.path.segments.size == 2 && pArgs.isEmpty()) {
                    val firstSeg =
                        u.path.segments
                            .first()
                            ?.cleanIdent()
                    val firstKt = firstSeg?.let(::rustTypeIdentToKotlin)
                    if (firstKt != null && firstKt in tpSet && baseRendered == firstKt) {
                        if (firstKt !in subst) subst[firstKt] = argRenderedRaw.trim()
                        return
                    }
                }
                val pHeadKt = rustTypeIdentToKotlin(pIdent)
                val cleanArg = argRenderedRaw.trim()
                if (pHeadKt == "Option" && pArgs.size == 1 && cleanArg.endsWith("?")) {
                    matchParamAndArg(pArgs[0].type, cleanArg.removeSuffix("?").trim())
                    return
                }
                val parsedArg = cleanArg.asKotlinRenderedType() ?: return
                if (parsedArg.simpleName == pHeadKt && parsedArg.typeArgs.size == pArgs.size) {
                    pArgs.zip(parsedArg.typeArgs).forEach { (pArg, aArg) ->
                        matchParamAndArg(pArg.type, aArg)
                    }
                }
            }
            is SynType.ImplTrait -> {
                val cleanArg = argRenderedRaw.trim().removeSurrounding("(", ")")
                val arrowIdx =
                    run {
                        var depth = 0
                        var found = -1
                        var i = 0
                        while (i < cleanArg.length - 1) {
                            when (cleanArg[i]) {
                                '(', '<', '[' -> depth++
                                ')', '>', ']' -> if (depth > 0) depth--
                                '-' ->
                                    if (depth == 0 && cleanArg[i + 1] == '>') {
                                        found = i
                                        break
                                    }
                            }
                            i++
                        }
                        found
                    }
                if (arrowIdx > 0) {
                    val argParamsText = cleanArg.substring(0, arrowIdx).trim().removeSurrounding("(", ")")
                    val argParams = if (argParamsText.isEmpty()) emptyList() else KotlinTokenWalker.splitTopLevelCommaList(argParamsText)
                    val argRetText = cleanArg.substring(arrowIdx + 2).trim()
                    val fnParen =
                        u.bounds
                            .toList()
                            .filterIsInstance<TypeParamBound.Trait>()
                            .firstNotNullOfOrNull { tb ->
                                val last = tb.path.segments.last()
                                if (last?.cleanIdent() in setOf("Fn", "FnMut", "FnOnce")) {
                                    last?.arguments as? PathArguments.Parenthesized
                                } else {
                                    null
                                }
                            }
                    if (fnParen != null) {
                        val formalInputs = fnParen.inputs.toList().map { it.ty }
                        if (formalInputs.size == argParams.size) {
                            formalInputs.zip(argParams).forEach { (pTy, aStr) ->
                                matchParamAndArg(pTy, aStr)
                            }
                        }
                        extractReturnSynType(fnParen.output)?.let { outSyn ->
                            matchParamAndArg(outSyn, argRetText)
                        }
                    }
                }
            }
            else -> Unit
        }
    }
    val typedInputs = sig.inputs.toList().filterIsInstance<FnArg.Typed>()
    fun resolveFnTraitOutputSyn(tpKt: String): SynType? {
        for (gp in sig.generics.params.toList()) {
            if (gp is GenericParam.TypeParam && rustTypeIdentToKotlin(gp.ident.cleanIdent()) == tpKt) {
                for (b in gp.bounds.toList()) {
                    extractFnTraitBoundOutputSynType(b)?.let { return it }
                }
            }
        }
        for (pred in collectCombinedWherePredicates(implGenerics?.whereClause, null, sig.generics.whereClause)) {
            if (pred is WherePredicate.TypePredicate) {
                val pKt =
                    unwrapSynType(pred.boundedTy)
                        .unqualifiedPath()
                        ?.singleSegment()
                        ?.cleanIdent()
                        ?.let(::rustTypeIdentToKotlin)
                if (pKt == tpKt) {
                    for (b in pred.bounds.toList()) {
                        extractFnTraitBoundOutputSynType(b)?.let { return it }
                    }
                }
            }
        }
        return null
    }
    fun resolveFnTraitInputSyns(tpKt: String): List<SynType>? {
        for (gp in sig.generics.params.toList()) {
            if (gp is GenericParam.TypeParam && rustTypeIdentToKotlin(gp.ident.cleanIdent()) == tpKt) {
                for (b in gp.bounds.toList()) {
                    extractFnTraitBoundInputSynTypes(b)?.let { return it }
                }
            }
        }
        for (pred in collectCombinedWherePredicates(implGenerics?.whereClause, null, sig.generics.whereClause)) {
            if (pred is WherePredicate.TypePredicate) {
                val pKt =
                    unwrapSynType(pred.boundedTy)
                        .unqualifiedPath()
                        ?.singleSegment()
                        ?.cleanIdent()
                        ?.let(::rustTypeIdentToKotlin)
                if (pKt == tpKt) {
                    for (b in pred.bounds.toList()) {
                        extractFnTraitBoundInputSynTypes(b)?.let { return it }
                    }
                }
            }
        }
        return null
    }
    typedInputs.forEachIndexed { idx, fnArg ->
        val callArg = callArgs.getOrNull(idx) ?: return@forEachIndexed
        val unwrappedCallArg = unwrapParenOrGroupExpr(callArg)
        if (unwrappedCallArg is Expr.Closure) {
            val pPath =
                unwrapSynType(fnArg.patType.ty)
                    .unqualifiedPath()
                    ?.singleSegment()
                    ?.cleanIdent()
                    ?.let(::rustTypeIdentToKotlin)
            val fnOutSyn = pPath?.takeIf { it in tpSet }?.let(::resolveFnTraitOutputSyn)
            if (fnOutSyn != null) {
                val fnInputSyns = pPath.let(::resolveFnTraitInputSyns).orEmpty()
                val closureInputs = unwrappedCallArg.inputs.toList()
                val prevTypedLocals = currentTypedLocals
                val extraLocals = linkedMapOf<String, String>()
                closureInputs.forEachIndexed { cIdx, cPat ->
                    val inSyn = fnInputSyns.getOrNull(cIdx) ?: return@forEachIndexed
                    val effectiveIn = replaceSelfSynTypeInSig(inSyn, implSelfType)
                    val renderedIn = renderType(effectiveIn, implSelfRendered).trim()
                    if (renderedIn.isEmpty() || renderedIn == "*") return@forEachIndexed
                    val identPat = unwrapTransparentPat(cPat)
                    if (identPat is Pat.Ident) {
                        val rawIdent = identPat.ident.cleanIdent()
                        if (rawIdent != "_") {
                            scopeBuilder.resolveLocalKotlinName(rawIdent)?.let { extraLocals[it] = renderedIn }
                            extraLocals[rustValueIdentToKotlin(rawIdent)] = renderedIn
                        }
                    }
                }
                val closureRetTy =
                    try {
                        if (extraLocals.isNotEmpty()) currentTypedLocals = prevTypedLocals + extraLocals
                        inferExprRenderedType(unwrappedCallArg.body, selfTypeName)
                    } finally {
                        currentTypedLocals = prevTypedLocals
                    }
                if (closureRetTy != null) {
                    matchParamAndArg(fnOutSyn, closureRetTy)
                }
            }
        }
        val argTy = inferExprRenderedType(callArg, selfTypeName) ?: return@forEachIndexed
        matchParamAndArg(fnArg.patType.ty, argTy)
    }
    return substituteKotlinTypeIdent(baseRendered, subst)
}

internal fun KotlinJ2KEmitter.resolveCallArgExpectedCollectionOrArrayType(
    func: Expr,
    argIdx: Int,
    totalArgs: Int,
    selfTypeName: String?,
    localStructFields: Map<String, List<SynType>> = emptyMap(),
): String? {
    val paramSynTy = resolveCalleeExprParamSynType(func, argIdx, selfTypeName)
    val paramRendered =
        paramSynTy?.let { renderType(it, selfTypeName).removeSuffix("?").trim() }
            ?: run {
                val fnPath = (unwrapParenOrGroupExpr(func) as? Expr.Path)?.takeIf { it.qself == null }?.path
                val rawCtor = fnPath?.lastCleanIdent()
                if (argIdx == 0 &&
                    rawCtor in setOf("from_bytes_with_nul", "from_bytes_with_nul_unchecked", "from_bytes_until_nul") &&
                    fnPath?.cleanIdentStrings()?.let { segs -> segs.size == 1 || "CStr" in segs } == true
                ) {
                    return "List<UByte>"
                }
                if (argIdx == 0 && rawCtor in setOf("from_le_bytes", "from_be_bytes", "from_ne_bytes")) {
                    return "MutableList<UByte>"
                }
                if (argIdx == 1 && rawCtor == "encode_utf16_raw") {
                    return "MutableList<UShort>"
                }
                val ctorKt = rawCtor?.let(::rustTypeIdentToKotlin)
                if (ctorKt != null && rawCtor.firstOrNull()?.isUpperCase() == true) {
                    localStructFields[ctorKt]?.getOrNull(argIdx)?.let { renderType(it, selfTypeName).removeSuffix("?").trim() }
                        ?: run {
                            val fieldKey = if (totalArgs == 1) "value" else "field$argIdx"
                            inspector.structFieldSynTypesByType[ctorKt]?.get(fieldKey)?.let { renderType(it, selfTypeName).removeSuffix("?").trim() }
                                ?: scopedAbiKeysForRenderedType(ctorKt).firstNotNullOfOrNull { headerContext.crateStructFieldTypes["$it.$fieldKey"] }
                                ?: headerContext.crateStructFieldTypes["$ctorKt.$fieldKey"]
                                ?: headerContext.crateStructFieldTypes.entries
                                    .mapNotNull { (k, v) -> if (k.endsWith(".$ctorKt.$fieldKey")) v else null }
                                    .distinct()
                                    .singleOrNull()
                        }?.removeSuffix("?")?.trim()
                } else {
                    null
                }
            }
    return expandValueAlias(paramRendered)?.takeIf {
        it.startsWith("List<") || it.startsWith("MutableList<") || it in PRIMITIVE_ARRAY_TYPES
    }
}

internal fun KotlinJ2KEmitter.inferUntypedArrayLocalTargetTypeFromRemainingStmts(
    pat: Pat,
    remainingStmts: List<Stmt>,
    selfTypeName: String?,
    allowPartialRangeSlice: Boolean = false,
): String? {
    val identPat = unwrapTransparentPat(pat) as? Pat.Ident ?: return null
    val raw = identPat.ident.toString().removePrefix("r#")

    fun unwrapBorrowedSlicePlace(expr: Expr): Expr {
        var cur = unwrapParenOrGroupExpr(expr)
        while (true) {
            cur =
                when (cur) {
                    is Expr.Reference -> unwrapParenOrGroupExpr(cur.expr)
                    is Expr.Index -> {
                        val range = unwrapParenOrGroupExpr(cur.index) as? Expr.Range
                        if (range != null && (allowPartialRangeSlice || (range.start == null && range.end == null))) {
                            unwrapParenOrGroupExpr(cur.expr)
                        } else {
                            return cur
                        }
                    }
                    else -> return cur
                }
        }
    }

    var inferredTarget: String? = null
    val localTupleStructFields = linkedMapOf<String, List<SynType>>()
    val visitor =
        object : Visit() {
            override fun visitItemStruct(i: Item.Struct) {
                val fields = i.fields
                if (fields is Fields.Unnamed) {
                    val unnamedList = fields.fields.unnamed.toList()
                    localTupleStructFields[rustTypeIdentToKotlin(i.ident.toString())] = unnamedList.map { it.ty }
                }
                super.visitItemStruct(i)
            }

            override fun visitExprCall(e: Expr.Call) {
                if (inferredTarget != null) return
                val argsList = e.args.toList()
                for ((argIdx, argExpr) in argsList.withIndex()) {
                    val basePlace = unwrapBorrowedSlicePlace(argExpr) as? Expr.Path ?: continue
                    if (basePlace.qself != null || !basePlace.path.isIdent(raw)) continue
                    val target =
                        resolveCallArgExpectedCollectionOrArrayType(
                            func = e.func,
                            argIdx = argIdx,
                            totalArgs = argsList.size,
                            selfTypeName = selfTypeName,
                            localStructFields = localTupleStructFields,
                        ) ?: continue
                    // The local is an array; a `&mut [T]` parameter borrows it.
                    // What a generic function borrows is known by what its `T` stands for in this call.
                    inferredTarget =
                        listOfNotNull(target, expectedRenderedType(argExpr))
                            .filter { it.startsWith("MutableList<") }
                            .firstNotNullOfOrNull { PrimitiveArrayTypeCatalog.arrayTypeForElem(it.asKotlinRenderedType()?.typeArgs?.singleOrNull()) }
                            ?: target
                    return
                }
                super.visitExprCall(e)
            }

            override fun visitExprMethodCall(e: Expr.MethodCall) {
                if (inferredTarget != null) return
                for (argExpr in e.args.toList()) {
                    val basePlace = unwrapBorrowedSlicePlace(argExpr) as? Expr.Path ?: continue
                    if (basePlace.qself != null || !basePlace.path.isIdent(raw)) continue
                    val target = expectedRenderedType(argExpr) ?: continue
                    inferredTarget =
                        if (target.startsWith("MutableList<")) {
                            PrimitiveArrayTypeCatalog.arrayTypeForElem(target.asKotlinRenderedType()?.typeArgs?.singleOrNull())
                        } else {
                            target.takeIf { it in PRIMITIVE_ARRAY_TYPES }
                        } ?: continue
                    return
                }
                if (e.method.toString().removePrefix("r#") == "into" && e.args.isEmpty()) {
                    val basePlace = unwrapBorrowedSlicePlace(e.receiver) as? Expr.Path
                    if (basePlace != null && basePlace.qself == null && basePlace.path.isIdent(raw)) {
                        val targetSimple = currentEnclosingReturnRenderedType?.removeSuffix("?")?.simpleKotlinTypeName()
                        if (!targetSimple.isNullOrEmpty()) {
                            val elemCandidates =
                                PrimitiveArrayTypeCatalog
                                    .allArrayTypes()
                                    .filter { primArr -> (targetSimple to primArr) in headerContext.crateFromImplPairs }
                                    .mapNotNull { primArr -> PrimitiveArrayTypeCatalog.elemType(primArr, "Float") }
                                    .distinct()
                            val uniqueElem = elemCandidates.singleOrNull()
                            if (uniqueElem != null) {
                                inferredTarget = "MutableList<$uniqueElem>"
                                return
                            }
                        }
                    }
                }
                super.visitExprMethodCall(e)
            }
        }
    for (stmt in remainingStmts) {
        if (inferredTarget != null) break
        visitor.visitStmt(stmt)
    }
    return inferredTarget
}

internal fun KotlinJ2KEmitter.calleeExpectsMutableListSliceParam(calleeBase: String, argIdx: Int): Boolean {
    if (!headerContext.rawAbiMode) return false
    val simpleFn = calleeBase.substringAfterLast('.').trim()
    val ownerPrefix = calleeBase.substringBeforeLast('.', missingDelimiterValue = "").substringAfterLast('.').trim()
    if (ownerPrefix.isEmpty()) {
        return getFnLookupIndex().nonForeignByKtName[simpleFn].orEmpty().any { entry ->
            entry.typedParams.getOrNull(argIdx)?.let { isMutSliceSynType(it.patType.ty) } == true
        }
    }
    resolveMethodSignatureForOwner(ownerPrefix, simpleFn)?.let { (_, sig) ->
        val typedIdx = if (sig.hasSelfReceiver()) argIdx - 1 else argIdx
        if (typedIdx >= 0) {
            val paramTy = sig.typedParamSynTypeAt(typedIdx)
            if (paramTy != null && isMutSliceSynType(paramTy)) return true
        }
    }
    return methodExpectsMutableListSliceParam(ownerPrefix, simpleFn, argIdx, includeStaticOnly = true)
}

internal fun KotlinJ2KEmitter.methodExpectsMutableListSliceParam(
    ownerSimple: String?,
    methodKt: String,
    argIdx: Int,
    includeStaticOnly: Boolean = false,
): Boolean {
    if (!headerContext.rawAbiMode) return false
    fun matchesSig(sig: Signature): Boolean {
        if (rustFunctionIdentToKotlin(sig.ident.toString()) != methodKt) return false
        if (includeStaticOnly && sig.hasSelfReceiver()) return false
        val paramTy = sig.typedParamSynTypeAt(argIdx) ?: return false
        return isMutSliceSynType(paramTy)
    }

    for (item in file.items) {
        when (item) {
            is Item.Impl -> {
                val implOwner = renderImplSelfTypeForInspection(item).simpleKotlinTypeName()
                if (ownerSimple != null && implOwner != ownerSimple) continue
                if (item.items.any { it is ImplItem.Fn && matchesSig(it.sig) }) return true
            }
            is Item.Trait -> {
                val traitName = rustTypeIdentToKotlin(item.ident.toString())
                if (ownerSimple != null && traitName != ownerSimple) continue
                if (item.items.any { it is TraitItem.Fn && matchesSig(it.sig) }) return true
            }
            else -> Unit
        }
    }
    return false
}

internal fun KotlinJ2KEmitter.primitiveArrayTypeForElementRenderedType(elemTy: String?): String? =
    PrimitiveArrayTypeCatalog.arrayTypeForElem(elemTy)

private fun extractCallableReturnRenderedType(renderedCallableType: String?): String? =
    renderedCallableType.asKotlinRenderedType()?.callableReturnType

private fun resolveLocalCallableReturnType(
    emitter: KotlinJ2KEmitter,
    selfTypeName: String?,
    localRenderedType: String?,
): String? {
    extractCallableReturnRenderedType(localRenderedType)?.let { return it }
    val cleanSam = localRenderedType?.removeSuffix("?")?.trim() ?: return null
    val fnPtr = emitter.synthesizedSamFnPtrByName[cleanSam] ?: return null
    val prevExtern = emitter.inExternAbiSignature
    if (fnPtr.abi != null) emitter.inExternAbiSignature = true
    return try {
        extractReturnSynType(fnPtr.output)?.let { emitter.renderType(it, selfTypeName) } ?: "Unit"
    } finally {
        emitter.inExternAbiSignature = prevExtern
    }
}

internal fun KotlinJ2KEmitter.inferExplicitArrayElementRenderedType(
    elem: Expr,
    selfTypeName: String?,
): String? {
    val lit = (unwrapParenOrGroupExpr(elem) as? Expr.Lit)?.lit
    if (lit is Lit.Bool) return "Boolean"
    if (lit is Lit.Byte) return "UByte"
    if (lit is Lit.Float) {
        return when (lit.value.suffix()) {
            "f32" -> kotlinF32TypeName()
            "f64" -> "Double"
            else -> null
        }
    }
    return inferExprRenderedType(elem, selfTypeName)
        ?: inferExprNumericKind(elem, selfTypeName)?.let(this::numericKindToPureTypeName)
}

internal fun KotlinJ2KEmitter.inferPrimitiveArrayTypeForArrayLiteral(
    expr: Expr,
    selfTypeName: String?,
): String? {
    val sampleElems =
        when (expr) {
            is Expr.Repeat -> listOf(expr.expr)
            is Expr.Array -> expr.elems.toList()
            else -> return null
        }
    val renderedTypes = sampleElems.map { inferExplicitArrayElementRenderedType(it, selfTypeName) }
    if (renderedTypes.any { it != null && primitiveArrayTypeForElementRenderedType(it) == null }) {
        return null
    }
    return renderedTypes.firstNotNullOfOrNull { primitiveArrayTypeForElementRenderedType(it) }
        ?: inferredRenderedType(expr, selfTypeName)?.takeIf { it in PRIMITIVE_ARRAY_TYPES && sampleElems.isNotEmpty() }
}

internal fun KotlinJ2KEmitter.isKnownTaggedOptionExpr(
    expr: Expr,
    renderedReceiver: String,
    selfTypeName: String?,
): Boolean {
    if (hasDeclaredOptionEnum()) return false
    val localTy = if (renderedReceiver.isNotEmpty()) currentTypedLocals[renderedReceiver] else null
    if (isTaggedCoreOptionRenderedType(localTy)) return true
    val core = unwrapTransparentCastExpr(expr)
    isStdlibOptionSomeCallExpr(core)?.let { someCall ->
        if (shouldRenderTaggedOptionSome(someCall, someCall.args[0], selfTypeName)) return true
    }
    return isTaggedCoreOptionRenderedType(inferExprRenderedType(expr, selfTypeName))
}

internal fun KotlinJ2KEmitter.inferTaggedOptionClosureReturnType(
    closure: Expr.Closure,
    payloadTy: String,
    selfTypeName: String?,
): String? {
    val explicitOut = extractReturnSynType(closure.output)?.let { renderType(it, selfTypeName).trim() }
    if (!explicitOut.isNullOrEmpty()) return explicitOut
    val extraTyped = mutableMapOf<String, String>()
    val extraNullable = mutableSetOf<String>()
    fun bindPat(p: Pat, ty: String) {
        when (val u = unwrapTransparentPat(p)) {
            is Pat.Ident -> {
                val raw =
                    u.ident
                        .toString()
                        .removePrefix("r#")
                        .takeIf { it.isNotEmpty() && it != "_" } ?: return
                val kt = rustValueIdentToKotlin(raw)
                extraTyped[kt] = ty
                if (ty.endsWith("?")) extraNullable += kt
            }
            is Pat.Tuple -> {
                val elemTypes =
                    ty
                        .removeSuffix("?")
                        .trim()
                        .asKotlinRenderedType()
                        ?.takeIf { it.headPath == "Pair" || it.headPath == "Triple" }
                        ?.typeArgs
                        ?: return
                val elems = u.elems.toList()
                for (i in 0 until minOf(elems.size, elemTypes.size)) {
                    bindPat(elems[i], elemTypes[i].trim())
                }
            }
            else -> Unit
        }
    }
    closure.inputs
        .toList()
        .singleOrNull()
        ?.let { bindPat(it, payloadTy) }
    val prevTyped = currentTypedLocals
    val prevNullable = currentNullableLocals
    if (extraTyped.isNotEmpty()) {
        currentTypedLocals = prevTyped + extraTyped
        currentNullableLocals = prevNullable + extraNullable
    }
    return try {
        inferExprRenderedType(closure.body, selfTypeName)?.trim()
    } finally {
        currentTypedLocals = prevTyped
        currentNullableLocals = prevNullable
    }
}
