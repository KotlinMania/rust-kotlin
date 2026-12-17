package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Field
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
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PathSegment
import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.UseTree
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.gen.Visit

internal data class AssocTypeDecl(
    val ty: SynType,
    val generics: Generics,
)

internal fun isStdFmtResultSegments(segs: List<String>): Boolean =
    segs.lastOrNull() == "Result" &&
        (
            (segs.size == 2 && segs[0] == "fmt") ||
                (segs.size >= 3 && segs[0] in STDLIB_CRATE_ROOTS && segs[1] == "fmt")
        )

internal fun isSynResultReturnType(output: ReturnType): Boolean {
    val segs = extractReturnSynType(output)?.unqualifiedPath()?.cleanIdentStrings() ?: return false
    return segs.lastOrNull() == "Result" && !isStdFmtResultSegments(segs)
}

internal val Item.attributes: List<Attribute>
    get() =
        when (this) {
            is Item.Const -> attrs
            is Item.Enum -> attrs
            is Item.ExternCrate -> attrs
            is Item.Fn -> attrs
            is Item.ForeignMod -> attrs
            is Item.Impl -> attrs
            is Item.Macro -> attrs
            is Item.Mod -> attrs
            is Item.Static -> attrs
            is Item.Struct -> attrs
            is Item.Trait -> attrs
            is Item.TraitAlias -> attrs
            is Item.ItemType -> attrs
            is Item.Union -> attrs
            is Item.Use -> attrs
            is Item.Verbatim -> emptyList()
        }

internal fun Item.withPrependedAttributes(prefixAttrs: List<Attribute>): Item =
    when (this) {
        is Item.Const -> copy(attrs = prefixAttrs + attrs)
        is Item.Enum -> copy(attrs = prefixAttrs + attrs)
        is Item.ExternCrate -> copy(attrs = prefixAttrs + attrs)
        is Item.Fn -> copy(attrs = prefixAttrs + attrs)
        is Item.ForeignMod -> copy(attrs = prefixAttrs + attrs)
        is Item.Impl -> copy(attrs = prefixAttrs + attrs)
        is Item.Macro -> copy(attrs = prefixAttrs + attrs)
        is Item.Mod -> copy(attrs = prefixAttrs + attrs)
        is Item.Static -> copy(attrs = prefixAttrs + attrs)
        is Item.Struct -> copy(attrs = prefixAttrs + attrs)
        is Item.Trait -> copy(attrs = prefixAttrs + attrs)
        is Item.TraitAlias -> copy(attrs = prefixAttrs + attrs)
        is Item.ItemType -> copy(attrs = prefixAttrs + attrs)
        is Item.Union -> copy(attrs = prefixAttrs + attrs)
        is Item.Use -> copy(attrs = prefixAttrs + attrs)
        is Item.Verbatim -> this
    }

internal val ImplItem.attributes: List<Attribute>
    get() =
        when (this) {
            is ImplItem.Const -> attrs
            is ImplItem.Fn -> attrs
            is ImplItem.AssocType -> attrs
            is ImplItem.Macro -> attrs
            is ImplItem.Verbatim -> emptyList()
        }

internal fun ImplItem.withPrependedAttributes(prefixAttrs: List<Attribute>): ImplItem =
    when (this) {
        is ImplItem.Const -> copy(attrs = prefixAttrs + attrs)
        is ImplItem.Fn -> copy(attrs = prefixAttrs + attrs)
        is ImplItem.AssocType -> copy(attrs = prefixAttrs + attrs)
        is ImplItem.Macro -> copy(attrs = prefixAttrs + attrs)
        is ImplItem.Verbatim -> this
    }

internal val TraitItem.attributes: List<Attribute>
    get() =
        when (this) {
            is TraitItem.Const -> attrs
            is TraitItem.Fn -> attrs
            is TraitItem.AssocType -> attrs
            is TraitItem.Macro -> attrs
            is TraitItem.Verbatim -> emptyList()
        }

internal val ForeignItem.attributes: List<Attribute>
    get() =
        when (this) {
            is ForeignItem.Fn -> attrs
            is ForeignItem.Static -> attrs
            is ForeignItem.ItemType -> attrs
            is ForeignItem.Macro -> attrs
            is ForeignItem.Verbatim -> emptyList()
        }

internal fun itemHasDocOnlyCfg(item: Item): Boolean = isDocOnlyCfgAttribute(item.attributes)

internal fun implItemHasDocOnlyCfg(item: ImplItem): Boolean = isDocOnlyCfgAttribute(item.attributes)

internal fun traitItemHasDocOnlyCfg(item: TraitItem): Boolean = isDocOnlyCfgAttribute(item.attributes)

internal fun foreignItemHasDocOnlyCfg(item: ForeignItem): Boolean = isDocOnlyCfgAttribute(item.attributes)

internal fun Expr.leadingOuterAttributes(): List<Attribute> =
    when (this) {
        is Expr.Array -> attrs
        is Expr.Assign -> attrs.ifEmpty { left.leadingOuterAttributes() }
        is Expr.Async -> attrs
        is Expr.Await -> attrs.ifEmpty { base.leadingOuterAttributes() }
        is Expr.Binary -> attrs.ifEmpty { left.leadingOuterAttributes() }
        is Expr.BlockExpr -> attrs
        is Expr.Break -> attrs
        is Expr.Call -> attrs.ifEmpty { func.leadingOuterAttributes() }
        is Expr.Cast -> attrs.ifEmpty { expr.leadingOuterAttributes() }
        is Expr.Closure -> attrs
        is Expr.Const -> attrs
        is Expr.Continue -> attrs
        is Expr.Field -> attrs.ifEmpty { base.leadingOuterAttributes() }
        is Expr.ForLoop -> attrs
        is Expr.Group -> attrs
        is Expr.If -> attrs
        is Expr.Index -> attrs.ifEmpty { expr.leadingOuterAttributes() }
        is Expr.Infer -> attrs
        is Expr.Let -> attrs
        is Expr.Lit -> attrs
        is Expr.Loop -> attrs
        is Expr.Macro -> attrs
        is Expr.Match -> attrs
        is Expr.MethodCall -> attrs.ifEmpty { receiver.leadingOuterAttributes() }
        is Expr.Paren -> attrs
        is Expr.Path -> attrs
        is Expr.Range -> attrs.ifEmpty { start?.leadingOuterAttributes().orEmpty() }
        is Expr.RawAddr -> attrs
        is Expr.Reference -> attrs
        is Expr.Repeat -> attrs
        is Expr.Return -> attrs
        is Expr.Struct -> attrs
        is Expr.Try -> attrs.ifEmpty { expr.leadingOuterAttributes() }
        is Expr.TryBlock -> attrs
        is Expr.Tuple -> attrs
        is Expr.Unary -> attrs
        is Expr.Unsafe -> attrs
        is Expr.While -> attrs
        is Expr.Yield -> attrs
        is Expr.Verbatim -> emptyList()
    }

internal fun Stmt.leadingOuterAttributes(): List<Attribute> =
    when (this) {
        is Stmt.Local -> attrs
        is Stmt.ItemStmt -> item.attributes
        is Stmt.ExprStmt -> expr.leadingOuterAttributes()
        is Stmt.MacroStmt -> attrs
    }

internal fun extractCfgComplementSignature(attrs: List<Attribute>): Pair<String, Boolean>? {
    for (attr in attrs) {
        val meta = attr.meta
        if (meta is Meta.List && meta.path.isIdent("cfg")) {
            RustTokenCursor.extractCfgComplementSignature(meta.tokens.clone().toList())?.let { return it }
        }
    }
    return null
}

internal fun extractStringMetaAttribute(attrs: List<Attribute>, attrIdent: String): String? {
    for (attr in attrs) {
        val meta = attr.meta
        if (meta is Meta.NameValue && meta.path.isIdent(attrIdent)) {
            val expr = meta.value
            if (expr is Expr.Lit && expr.lit is Lit.Str) {
                return (expr.lit as Lit.Str).value.value()
            }
        }
    }
    return null
}

internal fun extractActiveModulePathOverrideStem(attrs: List<Attribute>): String? =
    extractActiveModulePathOverride(attrs)
        ?.trim()
        ?.substringAfterLast('/')
        ?.removeSuffix(".rs")
        ?.takeIf { it.isNotEmpty() }

internal fun extractActiveModulePathOverride(attrs: List<Attribute>): String? {
    extractStringMetaAttribute(attrs, "path")?.let { return it }
    for (attr in attrs) {
        val meta = attr.meta
        if (meta is Meta.List && meta.path.isIdent("cfg_attr")) {
            val clauses = RustTokenCursor(meta.tokens.clone().toList()).splitByTopLevelPunct(',')
            if (clauses.size < 2 || evalCfgTriState(clauses[0], forRuntimeCfgMacro = false) != true) continue
            for (clause in clauses.drop(1)) {
                if (clause.size >= 3 &&
                    (clause[0] as? TokenTree.Ident)?.value?.toString() == "path" &&
                    (clause[1] as? TokenTree.Punct)?.value?.asChar() == '='
                ) {
                    val lit = clause[2] as? TokenTree.Literal ?: continue
                    return unquoteCfgStringLiteral(lit) ?: continue
                }
            }
        }
    }
    return null
}

internal enum class NumericKind {
    I8,
    I16,
    I32,
    I64,
    I128,
    U8,
    U16,
    U32,
    U64,
    U128,
    ISIZE,
    USIZE,
    F16,
    F32,
    F64,
    F128,
    C_CHAR,
    C_SCHAR,
    C_UCHAR,
    C_SHORT,
    C_USHORT,
    C_INT,
    C_UINT,
    C_LONG,
    C_ULONG,
    C_LONGLONG,
    C_ULONGLONG,
    C_FLOAT,
    C_DOUBLE,
}

internal fun unwrapSynType(ty: SynType): SynType =
    when (ty) {
        is SynType.Group -> unwrapSynType(ty.elem)
        is SynType.Paren -> unwrapSynType(ty.elem)
        else -> ty
    }

internal fun Ident.cleanIdent(): String = toString().removePrefix("r#")

internal fun PathSegment.identText(): String = ident.toString()

internal fun PathSegment.cleanIdent(): String = ident.cleanIdent()

internal fun Path.identStrings(): List<String> = segments.toList().map { it.ident.toString() }

internal fun Path.cleanIdentStrings(): List<String> = segments.toList().map { it.cleanIdent() }

internal fun Macro.clonedTokenList(): List<TokenTree> = tokens.clone().toList()

internal fun Path.lastIdentText(): String? = segments.last()?.ident?.toString()

internal fun Path.lastCleanIdent(): String? = lastIdentText()?.removePrefix("r#")

internal fun Path.lastKotlinTypeName(): String? = lastIdentText()?.let(::rustTypeIdentToKotlin)

internal fun Path.firstIdentText(): String? = segments.first()?.ident?.toString()

internal fun Path.firstCleanIdent(): String? = firstIdentText()?.removePrefix("r#")

internal fun Path.firstKotlinTypeName(): String? = firstIdentText()?.let(::rustTypeIdentToKotlin)

internal fun Path.singleSegment(): PathSegment? = if (segments.size == 1) segments.first() else null

internal fun Signature.cleanFnName(): String = ident.toString().removePrefix("r#")

internal fun Signature.hasSelfReceiver(): Boolean = inputs.toList().firstOrNull() is FnArg.Receiver

internal fun Signature.hasNoGenericParams(): Boolean = generics.params.isEmpty()

internal fun Signature.hasTypeParams(): Boolean = generics.typeParamIdentNames().isNotEmpty()

internal fun Generics.wherePredicatesList(): List<WherePredicate> = whereClause?.predicates?.toList().orEmpty()

internal fun Generics.kotlinTypeParamNames(): List<String> = typeParamIdentNames().map(::rustTypeIdentToKotlin)

internal fun Generics.kotlinConstParamNames(): List<String> =
    params.toList().mapNotNull { param ->
        val raw = (param as? GenericParam.ConstParam)?.ident?.cleanIdent() ?: return@mapNotNull null
        rustValueIdentToKotlin(raw)
    }

internal fun extractDirectArrayLengthExprFromSynType(
    ty: SynType,
    typeAliases: Map<String, SynType> = emptyMap(),
    depth: Int = 0,
): Expr? {
    if (depth > 8) return null
    return when (val u = unwrapSynType(ty)) {
        is SynType.Reference -> extractDirectArrayLengthExprFromSynType(u.elem, typeAliases, depth + 1)
        is SynType.Array -> u.len
        is SynType.Path -> {
            val seg = u.unqualifiedPath()?.singleSegment() ?: return null
            if (seg.arguments !is PathArguments.None) return null
            val rawName = seg.ident.cleanIdent()
            val ktName = rustTypeIdentToKotlin(rawName)
            val aliasTarget = typeAliases[rawName] ?: typeAliases[ktName] ?: return null
            extractDirectArrayLengthExprFromSynType(aliasTarget, typeAliases, depth + 1)
        }
        else -> null
    }
}

internal fun extractDirectArrayLengthIdentFromSynType(
    ty: SynType,
    typeAliases: Map<String, SynType> = emptyMap(),
): String? {
    val lenExpr = extractDirectArrayLengthExprFromSynType(ty, typeAliases) ?: return null
    val core = unwrapExprParens(lenExpr)
    if (core is Expr.Path && core.qself == null && core.path.segments.size == 1) {
        return core.path.lastIdentText()?.removePrefix("r#")
    }
    return null
}

internal fun extractSimpleConstScalarIdent(ty: SynType): String {
    val u = unwrapSynType(ty)
    if (u is SynType.Path && u.qself == null) {
        return u.path.lastIdentText()?.removePrefix("r#") ?: "usize"
    }
    return "usize"
}

internal fun extractConstArrayParamBindings(
    constParams: List<GenericParam.ConstParam>,
    typedInputs: List<FnArg.Typed>,
    typeAliases: Map<String, SynType> = emptyMap(),
): Map<String, Pair<Int, String>> {
    if (constParams.isEmpty() || typedInputs.isEmpty()) return emptyMap()
    val result = linkedMapOf<String, Pair<Int, String>>()
    for (gp in constParams) {
        val rawConst = gp.ident.cleanIdent()
        val ktConst = rustValueIdentToKotlin(rawConst)
        if (ktConst in result) continue
        val scalarIdent = extractSimpleConstScalarIdent(gp.ty)
        val matchedIdx =
            typedInputs.indexOfFirst { arg ->
                extractDirectArrayLengthIdentFromSynType(arg.patType.ty, typeAliases) == rawConst
            }
        if (matchedIdx >= 0) {
            result[ktConst] = matchedIdx to scalarIdent
        }
    }
    return result
}

internal fun String.simpleKotlinTypeName(): String = asKotlinRenderedType()?.simpleName.orEmpty()

internal fun File.findStructByKotlinName(ownerName: String): Item.Struct? =
    items.filterIsInstance<Item.Struct>().singleOrNull { rustTypeIdentToKotlin(it.ident.toString()) == ownerName }

internal fun File.findUnionByKotlinName(ownerName: String): Item.Union? =
    items.filterIsInstance<Item.Union>().singleOrNull { rustTypeIdentToKotlin(it.ident.toString()) == ownerName }

internal fun extractSimpleSelfOwnerTypeName(selfTy: SynType, generics: Generics): String? {
    val typeParams = generics.kotlinTypeParamNames().toSet()
    return when (val u = unwrapSynType(selfTy)) {
        is SynType.Reference -> extractSimpleSelfOwnerTypeName(u.elem, generics)
        is SynType.Path -> {
            val seg = u.unqualifiedPath()?.singleSegment() ?: return null
            val name = rustTypeIdentToKotlin(seg.ident.toString())
            if (name in typeParams) null else name
        }
        else -> null
    }
}

internal fun extractTraitSupertraitBindings(
    traitItem: Item.Trait,
    allowRawAbi: Boolean = false,
    isImplicitStdTraitExcluded: (String) -> Boolean,
): List<Pair<String, Set<String>>> =
    traitItem.supertraits.toList().mapNotNull { bound ->
        val traitBound = bound as? TypeParamBound.Trait ?: return@mapNotNull null
        if (traitBound.maybe != null) return@mapNotNull null
        val lastSeg = traitBound.path.segments.last() ?: return@mapNotNull null
        val raw = lastSeg.cleanIdent()
        if (raw in IGNORED_TRAIT_BOUNDS) return@mapNotNull null
        val kt = KotlinNamingPolicy.Default.toTypeIdentifier(raw, allowRawAbi = allowRawAbi)
        if (kt in RUST_STD_IMPLICIT_SUPERTRAITS && isImplicitStdTraitExcluded(kt)) return@mapNotNull null
        val angleArgs = (lastSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList()
        val boundAssocs =
            angleArgs
                ?.filterIsInstance<GenericArgument.AssocTypeArg>()
                ?.mapTo(linkedSetOf()) {
                    KotlinNamingPolicy.Default.toTypeIdentifier(it.assoc.ident.toString(), allowRawAbi = false)
                }.orEmpty()
        kt to boundAssocs
    }

internal fun closeTraitSupertraitMetadata(
    selfParameterizedTraits: MutableSet<String>,
    traitSupertraits: Map<String, List<String>>,
    traitSupertraitBindings: Map<String, List<Pair<String, Set<String>>>>,
    traitDefaultlessAssocTypes: MutableMap<String, List<String>>,
    fallbackDefaultlessAssocTypes: Map<String, List<String>> = emptyMap(),
    skipImplicitSupertrait: (String) -> Boolean = { false },
) {
    var selfClosedChanged = true
    while (selfClosedChanged) {
        selfClosedChanged = false
        for ((ktTrait, superNames) in traitSupertraits) {
            val simpleTrait = ktTrait.substringAfterLast('.')
            if (simpleTrait == "Copy" || simpleTrait in selfParameterizedTraits) continue
            if (superNames.any { !skipImplicitSupertrait(it) && (it in selfParameterizedTraits || it in KNOWN_SELF_PARAMETERIZED_TRAITS) }) {
                selfParameterizedTraits += simpleTrait
                selfClosedChanged = true
            }
        }
    }
    var assocClosedChanged = true
    while (assocClosedChanged) {
        assocClosedChanged = false
        for ((ktTrait, superBindings) in traitSupertraitBindings) {
            val cur = traitDefaultlessAssocTypes[ktTrait].orEmpty().toMutableList()
            var added = false
            for ((superKt, boundAssocs) in superBindings) {
                if (skipImplicitSupertrait(superKt)) continue
                val inherited =
                    (traitDefaultlessAssocTypes[superKt] ?: fallbackDefaultlessAssocTypes[superKt]).orEmpty()
                for (assoc in inherited) {
                    if (assoc !in boundAssocs && assoc !in cur) {
                        cur += assoc
                        added = true
                    }
                }
            }
            if (added) {
                traitDefaultlessAssocTypes[ktTrait] = cur
                assocClosedChanged = true
            }
        }
    }
}

internal data class ParsedWindowsLinkMacro(
    val dllName: String,
    val customSymbol: String?,
    val foreignFn: ForeignItem.Fn,
)

internal object WindowsLinkMacroParser {
    fun isWindowsLinkPath(path: Path): Boolean {
        val segs = path.identStrings()
        return (segs.size == 2 && (segs[0] == "windows_link" || segs[0] == "windows_targets") && segs[1] == "link") ||
            segs.lastOrNull() == "link"
    }

    fun parse(mac: Macro): ParsedWindowsLinkMacro? {
        val cursor = RustTokenCursor(mac.clonedTokenList())
        val fnIdx = (0 until cursor.size).firstOrNull { cursor.identAt(it) == "fn" } ?: return null
        val leadingStrings = (0 until fnIdx).mapNotNull(cursor::stringLiteralAt)
        val foreignFn = SynAstFragmentParser.parseForeignFnFromTokens(cursor.trees.subList(fnIdx, cursor.size)) ?: return null
        return ParsedWindowsLinkMacro(
            dllName = leadingStrings.getOrNull(0).orEmpty(),
            customSymbol = leadingStrings.getOrNull(2),
            foreignFn = foreignFn,
        )
    }
}

internal fun isExternalIdentityTypeReexportAlias(
    i: Item.ItemType,
    selfCrateAliases: Set<String>,
    localInlineModNames: Set<String> = emptySet(),
): Boolean {
    val genericParams = i.generics.params.toList()
    if (genericParams.isNotEmpty()) return false
    val rhsPath = unwrapSynType(i.ty) as? SynType.Path ?: return false
    if (rhsPath.qself != null) return false
    val segs = rhsPath.path.segments.toList()
    if (segs.size < 2) return false
    val lastSeg = segs.last()
    if (lastSeg.arguments !is PathArguments.None) return false
    val firstIdent = segs.first().ident.toString()
    val firstRaw = firstIdent.removePrefix("r#")
    if (firstRaw == "crate" ||
        firstRaw == "super" ||
        firstRaw == "self" ||
        firstRaw in selfCrateAliases ||
        firstRaw in localInlineModNames
    ) {
        return false
    }
    val lhsKt = rustTypeIdentToKotlin(i.ident.toString())
    val rhsKt = rustTypeIdentToKotlin(lastSeg.ident.toString())
    return lhsKt == rhsKt
}

internal class CrateSymbolInspector(
    private val selfCrateAliases: Set<String> = emptySet(),
) : Visit() {
    val declaredTypeNames: MutableSet<String> = linkedSetOf()
    val attachableTypeNames: MutableSet<String> = linkedSetOf()
    val unitStructNames: MutableSet<String> = linkedSetOf()
    val cloneDerivingTypes: MutableSet<String> = linkedSetOf()
    val enumTypeNames: MutableSet<String> = linkedSetOf()
    val unionTypeNames: MutableSet<String> = linkedSetOf()
    val associatedTypeDecls: MutableMap<String, AssocTypeDecl> = linkedMapOf()
    val ownerAssocTypes: MutableMap<String, MutableMap<String, SynType>> = linkedMapOf()
    val typeAliasTargets: MutableMap<String, SynType> = linkedMapOf()
    val declaredConstNames: MutableMap<String, String> = linkedMapOf()
    val declaredConstTypes: MutableMap<String, SynType> = linkedMapOf()
    val threadLocalStaticNames: MutableSet<String> = linkedSetOf()
    val implConstTypesByOwner: MutableMap<Pair<String, String>, SynType> = linkedMapOf()
    val tupleStructArityByType: MutableMap<String, Int> = linkedMapOf()
    val tupleEnumVariantArity: MutableMap<Pair<String, String>, Int> = linkedMapOf()
    val genericUnitEnumVariants: MutableSet<String> = linkedSetOf()
    val enumTypeParamsByVariant: MutableMap<String, List<String>> = linkedMapOf()
    val enumVariantFieldTypes: MutableMap<String, List<SynType>> = linkedMapOf()
    val structFieldNamesByType: MutableMap<String, List<String>> = linkedMapOf()
    val structFieldSynTypesByType: MutableMap<String, Map<String, SynType>> = linkedMapOf()
    val declaredTraitsByName: MutableMap<String, Item.Trait> = linkedMapOf()
    val typeDefaultArgsByType: MutableMap<String, List<Pair<String, SynType?>>> = linkedMapOf()

    private fun recordTypeDefaultArgs(ktName: String, generics: Generics) {
        val typeParams = generics.params.toList().filterIsInstance<GenericParam.TypeParam>()
        if (typeParams.any { it.default != null } && ktName !in typeDefaultArgsByType) {
            typeDefaultArgsByType[ktName] = typeParams.map { rustTypeIdentToKotlin(it.ident.toString()) to it.default?.type }
        }
    }
    val instanceMethodsByType: MutableMap<String, MutableSet<String>> = linkedMapOf()
    val companionMethodsByType: MutableMap<String, MutableSet<String>> = linkedMapOf()
    val companionMethodAritiesByType: MutableMap<String, MutableSet<Pair<String, Int>>> = linkedMapOf()
    val nullableFieldsByType: MutableMap<String, MutableSet<String>> = linkedMapOf()
    val dequeIterFieldsByType: MutableMap<String, MutableSet<String>> = linkedMapOf()
    val vecFieldsByType: MutableMap<String, MutableSet<String>> = linkedMapOf()
    val selfParameterizedTraits: MutableSet<String> = linkedSetOf()
    val traitSupertraits: MutableMap<String, List<String>> = linkedMapOf()
    val traitSupertraitBindings: MutableMap<String, List<Pair<String, Set<String>>>> = linkedMapOf()
    val traitDefaultlessAssocTypes: MutableMap<String, List<String>> = linkedMapOf()
    val traitResultMethods: MutableMap<String, MutableSet<String>> = linkedMapOf()
    val localInlineModuleNames: MutableSet<String> = linkedSetOf()
    val localExternalModuleNames: MutableSet<String> = linkedSetOf()
    val localExternalModulePathOverrides: MutableMap<String, String> = linkedMapOf()
    val declaredTopLevelFnRawNames: MutableSet<String> = linkedSetOf()
    val externFnKotlinNames: MutableSet<String> = linkedSetOf()
    val fnConstParamNames: MutableMap<String, Pair<Int, List<String>>> = linkedMapOf()
    val methodConstParamNames: MutableMap<String, Pair<Int, List<String>>> = linkedMapOf()
    val fnConstArrayParamBindings: MutableMap<String, Map<String, Pair<Int, String>>> = linkedMapOf()
    val methodConstArrayParamBindings: MutableMap<String, Map<String, Pair<Int, String>>> = linkedMapOf()
    val collidingInlineForeignFnRenames: MutableMap<Pair<String, String>, String> = linkedMapOf()
    val collidingTopLevelForeignFnRenames: MutableMap<String, String> = linkedMapOf()

    /** The attributes of each foreign function the file declares at its top level, by the function's Rust name. */
    val topLevelForeignFnAttrs: MutableMap<String, List<Attribute>> = linkedMapOf()

    /**
     * The function-pointer types written as a parameter or the result of a foreign function, by the nodes
     * themselves. Rust hands C a function's address there, so each is the address type wherever it is rendered.
     */
    val foreignDeclarationFnPtrTypes: MutableList<SynType.FnPtr> = mutableListOf()
    private val inlineModStack: ArrayDeque<String> = ArrayDeque()
    private val outerTopLevelFnArities: MutableSet<Pair<String, Int>> = linkedSetOf()
    private val inlineModForeignFns: MutableList<Triple<String, String, Int>> = mutableListOf()
    private val topLevelDefinedFnRawsByKt: MutableMap<String, MutableSet<String>> = linkedMapOf()
    private val topLevelForeignFns: MutableList<Pair<String, Int>> = mutableListOf()
    private val pendingImplMethodConsts: MutableList<QuadImplConstSpec> = mutableListOf()
    val topLevelFnReturnSynTypes: MutableMap<String, SynType> = linkedMapOf()
    val implMethodReturnSynTypes: MutableMap<Pair<String, String>, SynType> = linkedMapOf()
    val implMethodOwnerSynTypes: MutableMap<Pair<String, String>, SynType> = linkedMapOf()
    val referencedUnqualifiedTypeIdents: MutableSet<String> = linkedSetOf()
    val referencedPathPrefixTypeIdents: MutableSet<String> = linkedSetOf()
    val ffiReferencedTypeNames: MutableSet<String> = linkedSetOf()
    val allUseItems: MutableList<Item.Use> = mutableListOf()
    val blockLocalUseItems: MutableSet<Item.Use> = linkedSetOf()
    private val inlineModulesOfUses = mutableListOf<Pair<Item.Use, Int>>()

    /** How many inline modules of the file are around [use], or null where it was not read with the file. */
    fun inlineModulesAround(use: Item.Use): Int? = inlineModulesOfUses.firstOrNull { it.first === use }?.second
    val enumVariantSimpleNames: MutableSet<String> = linkedSetOf()
    val enumVariantsByOwner: MutableMap<String, MutableSet<String>> = linkedMapOf()
    val fieldlessEnumWithoutDiscriminantsByName: MutableSet<String> = linkedSetOf()
    val importedEnumVariantSimpleNames: MutableSet<String> = linkedSetOf()
    val importedEnumGlobOwners: MutableSet<String> = linkedSetOf()
    val cLikeReprEnumsByName: MutableMap<String, Item.Enum> = linkedMapOf()
    var hasImportedEnumGlob: Boolean = false
    var hasLocalNoneVariant: Boolean = false
    private var blockDepth: Int = 0

    fun mergeSharedModuleSymbols(other: CrateSymbolInspector) {
        declaredTypeNames.addAll(other.declaredTypeNames)
        unitStructNames.addAll(other.unitStructNames)
        cloneDerivingTypes.addAll(other.cloneDerivingTypes)
        unionTypeNames.addAll(other.unionTypeNames)
        typeAliasTargets.putAll(other.typeAliasTargets)
        declaredConstNames.putAll(other.declaredConstNames)
        declaredConstTypes.putAll(other.declaredConstTypes)
        threadLocalStaticNames.addAll(other.threadLocalStaticNames)
        implConstTypesByOwner.putAll(other.implConstTypesByOwner)
        structFieldNamesByType.putAll(other.structFieldNamesByType)
        structFieldSynTypesByType.putAll(other.structFieldSynTypesByType)
        declaredTopLevelFnRawNames.addAll(other.declaredTopLevelFnRawNames)
        externFnKotlinNames.addAll(other.externFnKotlinNames)
        fnConstParamNames.putAll(other.fnConstParamNames)
        methodConstParamNames.putAll(other.methodConstParamNames)
        fnConstArrayParamBindings.putAll(other.fnConstArrayParamBindings)
        methodConstArrayParamBindings.putAll(other.methodConstArrayParamBindings)
        topLevelFnReturnSynTypes.putAll(other.topLevelFnReturnSynTypes)
        implMethodReturnSynTypes.putAll(other.implMethodReturnSynTypes)
        implMethodOwnerSynTypes.putAll(other.implMethodOwnerSynTypes)
        localInlineModuleNames.addAll(other.localInlineModuleNames)
        localExternalModuleNames.addAll(other.localExternalModuleNames)
        localExternalModulePathOverrides.putAll(other.localExternalModulePathOverrides)
        allUseItems.addAll(other.allUseItems)
        blockLocalUseItems.addAll(other.blockLocalUseItems)
        inlineModulesOfUses.addAll(other.inlineModulesOfUses)
        enumTypeNames.addAll(other.enumTypeNames)
        enumVariantSimpleNames.addAll(other.enumVariantSimpleNames)
        for ((owner, variants) in other.enumVariantsByOwner) {
            enumVariantsByOwner.getOrPut(owner) { linkedSetOf() }.addAll(variants)
        }
        fieldlessEnumWithoutDiscriminantsByName.addAll(other.fieldlessEnumWithoutDiscriminantsByName)
        importedEnumVariantSimpleNames.addAll(other.importedEnumVariantSimpleNames)
        importedEnumGlobOwners.addAll(other.importedEnumGlobOwners)
        cLikeReprEnumsByName.putAll(other.cLikeReprEnumsByName)
        ffiReferencedTypeNames.addAll(other.ffiReferencedTypeNames)
        referencedUnqualifiedTypeIdents.addAll(other.referencedUnqualifiedTypeIdents)
        referencedPathPrefixTypeIdents.addAll(other.referencedPathPrefixTypeIdents)
        declaredTraitsByName.putAll(other.declaredTraitsByName)
        typeDefaultArgsByType.putAll(other.typeDefaultArgsByType)
        tupleStructArityByType.putAll(other.tupleStructArityByType)
        tupleEnumVariantArity.putAll(other.tupleEnumVariantArity)
        genericUnitEnumVariants.addAll(other.genericUnitEnumVariants)
        enumTypeParamsByVariant.putAll(other.enumTypeParamsByVariant)
        enumVariantFieldTypes.putAll(other.enumVariantFieldTypes)
        collidingInlineForeignFnRenames.putAll(other.collidingInlineForeignFnRenames)
        collidingTopLevelForeignFnRenames.putAll(other.collidingTopLevelForeignFnRenames)
        topLevelForeignFnAttrs.putAll(other.topLevelForeignFnAttrs)
        foreignDeclarationFnPtrTypes.addAll(other.foreignDeclarationFnPtrTypes)
        selfParameterizedTraits.addAll(other.selfParameterizedTraits)
        traitSupertraits.putAll(other.traitSupertraits)
        traitSupertraitBindings.putAll(other.traitSupertraitBindings)
        traitDefaultlessAssocTypes.putAll(other.traitDefaultlessAssocTypes)
        traitResultMethods.putAll(other.traitResultMethods)
        instanceMethodsByType.putAll(other.instanceMethodsByType)
        companionMethodsByType.putAll(other.companionMethodsByType)
        other.companionMethodAritiesByType.forEach { (k, v) ->
            companionMethodAritiesByType.getOrPut(k) { linkedSetOf() }.addAll(v)
        }
        if (other.hasImportedEnumGlob) hasImportedEnumGlob = true
    }

    private fun recordFfiReferencedType(ty: SynType) {
        val collector =
            object : Visit() {
                override fun visitPath(p: Path) {
                    val segs = p.segments.toList()
                    if (segs.isNotEmpty()) {
                        val raw =
                            segs
                                .last()
                                .ident
                                .toString()
                                .removePrefix("r#")
                        ffiReferencedTypeNames += raw
                        ffiReferencedTypeNames += rustTypeIdentToKotlin(raw)
                    }
                    super.visitPath(p)
                }
            }
        collector.visitType(ty)
    }

    fun closeFfiReferencedTypeAliases() {
        var changed = true
        var rounds = 0
        while (changed && rounds < 12) {
            changed = false
            rounds++
            for ((aliasName, targetTy) in typeAliasTargets) {
                if (aliasName in ffiReferencedTypeNames) {
                    val before = ffiReferencedTypeNames.size
                    recordFfiReferencedType(targetTy)
                    if (ffiReferencedTypeNames.size != before) {
                        changed = true
                    }
                }
            }
        }
    }

    override fun visitType(t: SynType) {
        if (t is SynType.FnPtr && t.abi != null) {
            for (arg in t.inputs.toList()) {
                recordFfiReferencedType(arg.ty)
            }
            val out = t.output
            if (out is ReturnType.TypeReturn) {
                recordFfiReferencedType(out.ty)
            }
        }
        if (t is SynType.Path && t.qself == null) {
            val segs = t.path.segments.toList()
            if (segs.size == 1) {
                referencedUnqualifiedTypeIdents += segs[0].ident.toString().removePrefix("r#")
            } else if (segs.size >= 2) {
                referencedPathPrefixTypeIdents += segs[0].ident.toString().removePrefix("r#")
            }
        }
        super.visitType(t)
    }

    override fun visitExprPath(e: Expr.Path) {
        if (e.qself == null) {
            val segs = e.path.segments.toList()
            if (segs.size >= 2) {
                referencedPathPrefixTypeIdents += segs[0].ident.toString().removePrefix("r#")
            }
        }
        super.visitExprPath(e)
    }

    private val hiddenModules = mutableListOf<Item.Mod>()

    /** Whether `test::run` in [file] can only be what [module] imports by its own name: `mod test { use crate::testutil as test; … }`. */
    private fun isHiddenByItsOwnImport(module: Item.Mod, name: String, file: File): Boolean =
        (module.content as ModContent.Inline).items.any { use -> use is Item.Use && moduleUseLeaves(use).any { it.alias == name } } &&
            file.items.none { it !== module && Regex("\\b$name ::").containsMatchIn(it.toTokenStream().toString()) }

    internal val attachableGenericsByName: MutableMap<String, Generics> = linkedMapOf()
    private val pendingImplChecks: MutableList<Pair<Item.Impl, QuadImplConstSpec>> = mutableListOf()

    override fun visitFile(f: File) {
        if (blockDepth == 0) {
            for (item in f.items) {
                if (itemHasDocOnlyCfg(item)) continue
                when (item) {
                    is Item.Struct -> attachableGenericsByName[rustTypeIdentToKotlin(item.ident.toString())] = item.generics
                    is Item.Enum -> attachableGenericsByName[rustTypeIdentToKotlin(item.ident.toString())] = item.generics
                    is Item.Union -> attachableGenericsByName[rustTypeIdentToKotlin(item.ident.toString())] = item.generics
                    is Item.Mod -> {
                        val modRaw = item.ident.toString().removePrefix("r#")
                        if (item.content is ModContent.Inline) {
                            if (isHiddenByItsOwnImport(item, modRaw, f)) hiddenModules += item else localInlineModuleNames += modRaw
                        } else if (item.content == null) {
                            localExternalModuleNames += modRaw
                            extractActiveModulePathOverrideStem(item.attrs)?.takeIf { it != modRaw }?.let { stem ->
                                localExternalModulePathOverrides[modRaw] = stem
                            }
                        }
                    }
                    else -> {}
                }
            }
        }
        super.visitFile(f)
        if (blockDepth == 0) {
            for ((modRaw, rawFn, arity) in inlineModForeignFns) {
                val ktFn = rustFunctionIdentToKotlin(rawFn)
                if ((ktFn to arity) in outerTopLevelFnArities) {
                    collidingInlineForeignFnRenames[modRaw to rawFn] = rustFunctionIdentToKotlin("${modRaw}_$rawFn")
                }
            }
            for ((rawForeign, _) in topLevelForeignFns) {
                val ktFn = rustFunctionIdentToKotlin(rawForeign)
                val definedRaws = topLevelDefinedFnRawsByKt[ktFn]
                if (!definedRaws.isNullOrEmpty()) {
                    val cap = ktFn.replaceFirstChar { it.uppercaseChar() }
                    collidingTopLevelForeignFnRenames[rawForeign] = "extern$cap"
                }
            }
            for ((implItem, spec) in pendingImplChecks) {
                val ownerDeclGenerics = attachableGenericsByName[spec.ownerName]
                val direct =
                    spec.ownerName in attachableTypeNames &&
                        (
                            ownerDeclGenerics == null ||
                                (
                                    matchesInspectorDirectImplSelf(implItem.selfType, ownerDeclGenerics) &&
                                        !(
                                            implItem.traitPath != null &&
                                                declaresExtraNonImplicitImplTraitBounds(implItem, ownerDeclGenerics) { path ->
                                                    val raw =
                                                        path.segments
                                                            .last()
                                                            ?.ident
                                                            ?.toString()
                                                            ?.removePrefix("r#") ?: return@declaresExtraNonImplicitImplTraitBounds false
                                                    val kt = rustTypeIdentToKotlin(raw)
                                                    (kt in RUST_STD_IMPLICIT_SUPERTRAITS && kt !in declaredTypeNames) ||
                                                        (kt == "Error" && kt !in declaredTraitsByName)
                                                }
                                        )
                                )
                        )
                val combinedConsts =
                    if (direct) {
                        spec.fnConsts
                    } else {
                        (spec.implConsts + spec.fnConsts).distinct()
                    }
                if (combinedConsts.isNotEmpty()) {
                    val key = "${spec.ownerName}.${spec.fnKt}"
                    if (key !in methodConstParamNames) {
                        methodConstParamNames[key] = spec.valueArity to combinedConsts
                    }
                    val activeBindings = spec.arrayBindings.filterKeys { it in combinedConsts }
                    if (activeBindings.isNotEmpty() && key !in methodConstArrayParamBindings) {
                        methodConstArrayParamBindings[key] = activeBindings
                    }
                }
            }
            pendingImplMethodConsts.clear()
        }
    }

    private fun matchesInspectorDirectImplSelf(selfTy: SynType, ownerDeclGenerics: Generics): Boolean =
        when (val u = unwrapSynType(selfTy)) {
            is SynType.Reference -> matchesInspectorDirectImplSelf(u.elem, ownerDeclGenerics)
            is SynType.Path -> {
                val seg = u.path.segments.last() ?: return true
                matchesUnspecializedOwnerGenerics(seg.arguments, ownerDeclGenerics)
            }
            else -> true
        }

    private data class QuadImplConstSpec(
        val ownerName: String,
        val fnKt: String,
        val valueArity: Int,
        val fnConsts: List<String>,
        val implConsts: List<String>,
        val arrayBindings: Map<String, Pair<Int, String>> = emptyMap(),
    )

    private fun recordForeignFnReferencedTypes(sig: Signature) {
        for (arg in sig.inputs.toList()) {
            if (arg is FnArg.Typed) {
                recordFfiReferencedType(arg.patType.ty)
                recordForeignDeclarationFnPtrType(arg.patType.ty)
            }
        }
        val out = sig.output
        if (out is ReturnType.TypeReturn) {
            recordFfiReferencedType(out.ty)
            recordForeignDeclarationFnPtrType(out.ty)
        }
    }

    /** Records [ty] when it is a function pointer, or an `Option` of one. */
    internal fun recordForeignDeclarationFnPtrType(ty: SynType) {
        val unwrapped = unwrapSynType(ty)
        if (unwrapped is SynType.FnPtr) {
            if (foreignDeclarationFnPtrTypes.none { it === unwrapped }) foreignDeclarationFnPtrTypes += unwrapped
            return
        }
        if (unwrapped is SynType.Path && unwrapped.qself == null) {
            val lastSeg = unwrapped.path.segments.last() ?: return
            if (lastSeg.cleanIdent() != "Option") return
            val inner = lastSeg.arguments.firstAngleTypeArg()?.let(::unwrapSynType) as? SynType.FnPtr ?: return
            if (foreignDeclarationFnPtrTypes.none { it === inner }) foreignDeclarationFnPtrTypes += inner
        }
    }

    override fun visitItem(i: Item) {
        if (itemHasDocOnlyCfg(i)) return
        if (i is Item.ForeignMod) {
            for (foreign in i.items) {
                if (foreignItemHasDocOnlyCfg(foreign)) continue
                when (foreign) {
                    is ForeignItem.Fn -> {
                        val rawFnIdent = foreign.sig.ident.toString()
                        val cleanRawFnIdent = rawFnIdent.removePrefix("r#")
                        if (blockDepth == 0) {
                            declaredTopLevelFnRawNames += cleanRawFnIdent
                            externFnKotlinNames += rustFunctionIdentToKotlin(rawFnIdent)
                            val activeMod = inlineModStack.lastOrNull()
                            val foreignArity = foreign.sig.inputs.count { it is FnArg.Typed }
                            if (activeMod != null) {
                                if (foreignArity == 0) {
                                    inlineModForeignFns += Triple(activeMod, cleanRawFnIdent, foreignArity)
                                }
                            } else {
                                topLevelForeignFns += cleanRawFnIdent to foreignArity
                                topLevelForeignFnAttrs.getOrPut(cleanRawFnIdent) { foreign.attrs }
                            }
                        }
                        recordForeignFnReferencedTypes(foreign.sig)
                        val out = foreign.sig.output
                        if (out is ReturnType.TypeReturn && blockDepth == 0 && foreign.sig.hasNoGenericParams()) {
                            topLevelFnReturnSynTypes.putIfAbsentKey(cleanRawFnIdent, out.ty)
                            topLevelFnReturnSynTypes.putIfAbsentKey(rustFunctionIdentToKotlin(rawFnIdent), out.ty)
                        }
                    }
                    is ForeignItem.Static -> recordFfiReferencedType(foreign.ty)
                    else -> {}
                }
            }
        } else if (i is Item.Macro && WindowsLinkMacroParser.isWindowsLinkPath(i.mac.path)) {
            val parsed = WindowsLinkMacroParser.parse(i.mac)
            if (parsed != null) {
                val foreignFn = parsed.foreignFn
                val rawFnIdent = foreignFn.sig.ident.toString()
                if (blockDepth == 0) {
                    declaredTopLevelFnRawNames += rawFnIdent.removePrefix("r#")
                    externFnKotlinNames += rustFunctionIdentToKotlin(rawFnIdent)
                }
                recordForeignFnReferencedTypes(foreignFn.sig)
            }
        }
        super.visitItem(i)
    }

    override fun visitItemFn(i: Item.Fn) {
        if (blockDepth == 0) {
            val rawIdent = i.sig.ident.toString()
            val cleanRaw = rawIdent.removePrefix("r#")
            val ktFn = rustFunctionIdentToKotlin(rawIdent)
            declaredTopLevelFnRawNames += cleanRaw
            if (inlineModStack.isEmpty()) {
                val arity = i.sig.inputs.count { it is FnArg.Typed }
                topLevelDefinedFnRawsByKt.getOrPut(ktFn) { linkedSetOf() }.add(cleanRaw)
                if (arity == 0) {
                    outerTopLevelFnArities += ktFn to arity
                }
            }
            val constParams = i.sig.generics.kotlinConstParamNames()
            if (constParams.isNotEmpty()) {
                val typedInputs = i.sig.inputs.filterIsInstance<FnArg.Typed>()
                val valueArity = typedInputs.size
                fnConstParamNames.putIfMissingKey(cleanRaw, ktFn, valueArity, constParams)
                val fnGenParams = i.sig.generics.params
                val constParamDecls = fnGenParams.filterIsInstance<GenericParam.ConstParam>()
                val arrBindings = extractConstArrayParamBindings(constParamDecls, typedInputs, typeAliasTargets)
                if (arrBindings.isNotEmpty()) {
                    fnConstArrayParamBindings.putIfAbsentKey(cleanRaw, arrBindings)
                    fnConstArrayParamBindings.putIfAbsentKey(ktFn, arrBindings)
                }
            }
            val out = i.sig.output
            if (!i.sig.hasTypeParams() && out is ReturnType.TypeReturn) {
                topLevelFnReturnSynTypes.putIfAbsentKey(cleanRaw, out.ty)
                topLevelFnReturnSynTypes.putIfAbsentKey(ktFn, out.ty)
            }
        }
        super.visitItemFn(i)
    }

    private fun <V> MutableMap<String, V>.putIfAbsentKey(key: String, value: V) {
        if (key !in this) this[key] = value
    }

    private fun MutableMap<String, Pair<Int, List<String>>>.putIfMissingKey(
        cleanRaw: String,
        ktFn: String,
        arity: Int,
        consts: List<String>,
    ) {
        if (cleanRaw !in this) this[cleanRaw] = arity to consts
        if (ktFn !in this) this[ktFn] = arity to consts
    }

    override fun visitBlock(b: Block) {
        blockDepth++
        super.visitBlock(b)
        blockDepth--
    }

    override fun visitStmt(s: Stmt) {
        if (isLeadingCfgStmtDisabled(s)) return
        super.visitStmt(s)
    }

    override fun visitImplItem(i: ImplItem) {
        if (!implItemHasDocOnlyCfg(i)) super.visitImplItem(i)
    }

    override fun visitItemUse(i: Item.Use) {
        allUseItems += i
        inlineModulesOfUses += i to inlineModStack.size
        if (blockDepth > 0) {
            blockLocalUseItems += i
        }
        if (useTreeImportsNonOptionNone(i.tree, emptyList())) {
            hasLocalNoneVariant = true
        }
        collectImportedEnumVariants(i.tree, emptyList())
        super.visitItemUse(i)
    }

    private fun collectImportedEnumVariants(tree: UseTree, prefix: List<String>) {
        when (tree) {
            is UseTree.Path -> {
                val child = tree.tree
                if (child != null) {
                    collectImportedEnumVariants(child, prefix + tree.ident.toString().removePrefix("r#"))
                }
            }
            is UseTree.Name -> {
                val parent = prefix.lastOrNull()
                if (parent != null && parent.firstOrNull()?.isUpperCase() == true) {
                    val seg = tree.ident.toString().removePrefix("r#")
                    val rename = tree.rename
                    val bound = if (rename != null) rename.ident.toString().removePrefix("r#") else seg
                    if (bound != "self" && bound.firstOrNull()?.isUpperCase() == true) {
                        importedEnumVariantSimpleNames += rustTypeIdentToKotlin(bound)
                    }
                }
            }
            is UseTree.Glob -> {
                val parent = prefix.lastOrNull()
                if (parent != null && parent.firstOrNull()?.isUpperCase() == true) {
                    hasImportedEnumGlob = true
                    importedEnumGlobOwners += rustTypeIdentToKotlin(parent.removePrefix("r#"))
                }
            }
            is UseTree.Group -> tree.items.toList().forEach { collectImportedEnumVariants(it, prefix) }
        }
    }

    private fun useTreeImportsNonOptionNone(tree: UseTree, prefix: List<String>): Boolean =
        when (tree) {
            is UseTree.Path -> {
                val child = tree.tree
                child != null && useTreeImportsNonOptionNone(child, prefix + tree.ident.toString())
            }
            is UseTree.Name -> {
                val seg = tree.ident.toString()
                val renameIdent = tree.rename?.ident?.toString()
                val bound = renameIdent?.removePrefix("r#") ?: seg
                bound == "None" && prefix.lastOrNull() != "Option"
            }
            is UseTree.Glob -> false
            is UseTree.Group -> tree.items.toList().any { useTreeImportsNonOptionNone(it, prefix) }
        }

    private fun registerTopLevelConstOrStatic(raw: String, ty: SynType) {
        if (raw == "_" || blockDepth != 0) return
        val existingKt = declaredConstNames[raw]
        if (existingKt != null) {
            declaredConstTypes[existingKt] = ty
            return
        }
        val baseKt = rustConstIdentToKotlin(raw)
        val collidingRaw = declaredConstNames.entries.firstOrNull { it.key != raw && it.value == baseKt }?.key
        if (collidingRaw == null) {
            declaredConstNames[raw] = baseKt
            declaredConstTypes[baseKt] = ty
        } else if (collidingRaw.startsWith("_") && !raw.startsWith("_")) {
            var idx = 1
            var alt = "$baseKt$idx"
            while (alt in declaredConstNames.values) {
                idx++
                alt = "$baseKt$idx"
            }
            declaredConstNames[collidingRaw] = alt
            declaredConstTypes[baseKt]?.let { declaredConstTypes[alt] = it }
            declaredConstNames[raw] = baseKt
            declaredConstTypes[baseKt] = ty
        } else {
            var idx = 1
            var alt = "$baseKt$idx"
            while (alt in declaredConstNames.values) {
                idx++
                alt = "$baseKt$idx"
            }
            declaredConstNames[raw] = alt
            declaredConstTypes[alt] = ty
        }
    }

    override fun visitItemConst(i: Item.Const) {
        val raw = i.ident.toString().removePrefix("r#")
        registerTopLevelConstOrStatic(raw, i.ty)
        super.visitItemConst(i)
    }

    override fun visitItemStatic(i: Item.Static) {
        val raw = i.ident.toString().removePrefix("r#")
        if (i.attrs.any { it.path().isIdent("__km_thread_local") }) {
            threadLocalStaticNames += raw
            threadLocalStaticNames += rustConstIdentToKotlin(raw)
        }
        registerTopLevelConstOrStatic(raw, i.ty)
        super.visitItemStatic(i)
    }

    override fun visitForeignItemStatic(i: ForeignItem.Static) {
        if (foreignItemHasDocOnlyCfg(i)) return
        val raw = i.ident.toString().removePrefix("r#")
        registerTopLevelConstOrStatic(raw, i.ty)
        super.visitForeignItemStatic(i)
    }

    override fun visitExprStruct(e: Expr.Struct) {
        if (e.qself == null) {
            val segs = e.path.segments.toList()
            if (segs.size == 1) {
                val raw = segs[0].ident.toString().removePrefix("r#")
                if (raw != "Self") {
                    referencedUnqualifiedTypeIdents += raw
                }
            }
        }
        super.visitExprStruct(e)
    }

    override fun visitItemStruct(i: Item.Struct) {
        val name = rustTypeIdentToKotlin(i.ident.toString())
        if (blockDepth == 0) {
            declaredTypeNames += name
            attachableTypeNames += name
            recordTypeDefaultArgs(name, i.generics)
        }
        if (hasDeriveTrait(i.attrs, "Clone") || hasDeriveTrait(i.attrs, "Copy")) {
            cloneDerivingTypes += name
        }
        when (val fields = i.fields) {
            is Fields.Unnamed -> {
                val list = fields.fields.unnamed.toList()
                tupleStructArityByType[name] = list.size
                val fieldNames = list.indices.map { idx -> tupleFieldPropertyName(idx, list.size) }
                structFieldNamesByType[name] = fieldNames
                val fieldTyMap = linkedMapOf<String, SynType>()
                for ((idx, f) in list.withIndex()) {
                    fieldTyMap[fieldNames[idx]] = f.ty
                }
                structFieldSynTypesByType[name] = fieldTyMap
            }
            is Fields.Named -> recordNamedStructOrUnionFields(name, fields.fields.named.toList())
            is Fields.Unit -> {
                unitStructNames += name
                structFieldNamesByType[name] = emptyList()
            }
        }
        super.visitItemStruct(i)
    }

    private fun recordNamedStructOrUnionFields(ownerType: String, namedFields: List<Field>) {
        val names = mutableListOf<String>()
        val fieldTyMap = linkedMapOf<String, SynType>()
        val seen = hashSetOf<String>()
        for ((idx, f) in namedFields.withIndex()) {
            if (isDocOnlyCfgAttribute(f.attrs)) continue
            val fName = rustFieldIdentToKotlin(f.ident?.toString() ?: "field$idx")
            if (seen.add(fName)) {
                names += fName
                fieldTyMap[fName] = f.ty
                classifyStructFieldType(ownerType, fName, f.ty)
            }
        }
        structFieldNamesByType[ownerType] = names
        structFieldSynTypesByType[ownerType] = fieldTyMap
    }

    private fun classifyStructFieldType(ownerType: String, ktFieldName: String, ty: SynType) {
        val u = unwrapSynType(ty)
        val path = u.unqualifiedPath() ?: return
        val segs = path.identStrings()
        if (segs.isEmpty()) return
        val lastIdent = segs.last()
        val hasSlicePrefix = "slice" in segs
        val hasVecOrOptionPrefix = segs.any { it == "vec" || it == "option" }
        when {
            lastIdent == "Option" -> nullableFieldsByType.getOrPut(ownerType) { linkedSetOf() }.add(ktFieldName)
            lastIdent == "Vec" -> vecFieldsByType.getOrPut(ownerType) { linkedSetOf() }.add(ktFieldName)
            (lastIdent == "Iter" || lastIdent == "IterMut") && hasSlicePrefix ->
                dequeIterFieldsByType.getOrPut(ownerType) { linkedSetOf() }.add(ktFieldName)
            lastIdent == "IntoIter" && hasVecOrOptionPrefix ->
                dequeIterFieldsByType.getOrPut(ownerType) { linkedSetOf() }.add(ktFieldName)
        }
    }

    override fun visitItemEnum(i: Item.Enum) {
        val name = rustTypeIdentToKotlin(i.ident.toString())
        enumTypeNames += name
        if (blockDepth == 0) {
            declaredTypeNames += name
            attachableTypeNames += name
            recordTypeDefaultArgs(name, i.generics)
        }
        val enumTypeParams = i.generics.kotlinTypeParamNames()
        val variantsList = i.variants.toList().filterNot { isDocOnlyCfgAttribute(it.attrs) }
        if (enumTypeParams.isEmpty() && variantsList.isNotEmpty() && variantsList.all { it.fields is Fields.Unit }) {
            val hasScalarOrCRepr =
                i.attrs.any { attr ->
                    val meta = attr.meta as? Meta.List ?: return@any false
                    if (!meta.path.isIdent("repr")) return@any false
                    val cursor = RustTokenCursor(meta.tokens.clone().toList())
                    (0 until cursor.size).any { idx ->
                        val ident = cursor.identAt(idx)
                        ident != null && ident != "transparent" && ident != "packed" && ident != "align"
                    }
                }
            if (hasScalarOrCRepr) {
                cLikeReprEnumsByName[name] = i
            }
            if (variantsList.none { it.discriminant != null }) {
                fieldlessEnumWithoutDiscriminantsByName += name
            }
        }
        for (v in variantsList) {
            val vName = rustTypeIdentToKotlin(v.ident.toString())
            enumVariantSimpleNames += vName
            enumVariantsByOwner.getOrPut(name) { linkedSetOf() } += vName
            if (enumTypeParams.isNotEmpty()) {
                enumTypeParamsByVariant["$name.$vName"] = enumTypeParams
                enumTypeParamsByVariant[vName] = enumTypeParams
            }
            val vFields = v.fields
            if (vFields is Fields.Unit && enumTypeParams.isNotEmpty()) {
                genericUnitEnumVariants += "$name.$vName"
                genericUnitEnumVariants += vName
            }
            if (vFields is Fields.Unnamed) {
                val unnamed = vFields.fields.unnamed.toList()
                val fieldTys = unnamed.map { it.ty }
                tupleEnumVariantArity[name to vName] = fieldTys.size
                enumVariantFieldTypes["$name.$vName"] = fieldTys
                enumVariantFieldTypes[vName] = fieldTys
            }
        }
        super.visitItemEnum(i)
    }

    override fun visitItemTrait(i: Item.Trait) {
        val ktTraitName = rustTypeIdentToKotlin(i.ident.toString())
        if (blockDepth == 0) {
            declaredTypeNames += ktTraitName
            declaredTraitsByName[ktTraitName] = i
        }
        val defaultlessAssocs = mutableListOf<String>()
        val resultFnNames = mutableSetOf<String>()
        for (item in i.items) {
            if (item is TraitItem.AssocType) {
                val assocName = rustTypeIdentToKotlin(item.ident.toString())
                val defaultTy = item.default?.type
                if (defaultTy != null) {
                    if (assocName !in associatedTypeDecls) {
                        associatedTypeDecls[assocName] = AssocTypeDecl(defaultTy, i.generics)
                    }
                } else {
                    defaultlessAssocs += assocName
                }
            } else if (item is TraitItem.Fn && !isDocOnlyCfgAttribute(item.attrs)) {
                val fnName = rustFunctionIdentToKotlin(item.sig.ident.toString())
                if (isSynResultReturnType(item.sig.output)) {
                    resultFnNames += fnName
                }
            }
        }
        if (blockDepth == 0) {
            if (defaultlessAssocs.isNotEmpty()) {
                traitDefaultlessAssocTypes[ktTraitName] = defaultlessAssocs.distinct()
            }
            if (resultFnNames.isNotEmpty()) {
                traitResultMethods[ktTraitName] = resultFnNames
            }
            if (traitReferencesSelfOutsideReceiver(i)) {
                selfParameterizedTraits += ktTraitName
            }
            val superEntries = extractTraitSupertraitBindings(i) { false }
            if (superEntries.isNotEmpty()) {
                traitSupertraits[ktTraitName] = superEntries.map { it.first }.distinct()
                traitSupertraitBindings[ktTraitName] = superEntries
            }
        }
        super.visitItemTrait(i)
    }

    override fun visitItemUnion(i: Item.Union) {
        val name = rustTypeIdentToKotlin(i.ident.toString())
        if (blockDepth == 0) {
            declaredTypeNames += name
            attachableTypeNames += name
            unionTypeNames += name
        }
        recordNamedStructOrUnionFields(name, i.fields.named.toList())
        super.visitItemUnion(i)
    }

    override fun visitItemType(i: Item.ItemType) {
        val name = rustTypeIdentToKotlin(i.ident.toString())
        if (blockDepth > 0) {
            if (name !in associatedTypeDecls) {
                associatedTypeDecls[name] = AssocTypeDecl(i.ty, i.generics)
            }
        } else if (!isExternalIdentityTypeReexportAlias(i, selfCrateAliases, localInlineModuleNames)) {
            declaredTypeNames += name
            recordTypeDefaultArgs(name, i.generics)
            if (name !in typeAliasTargets) {
                typeAliasTargets[name] = i.ty
            }
        }
        super.visitItemType(i)
    }

    override fun visitItemMod(i: Item.Mod) {
        val rawMod = i.ident.toString().removePrefix("r#")
        if (blockDepth == 0) {
            if (i.content is ModContent.Inline) {
                if (hiddenModules.none { it === i }) localInlineModuleNames += rawMod
            } else {
                localExternalModuleNames += rawMod
                extractActiveModulePathOverrideStem(i.attrs)?.takeIf { it != rawMod }?.let { stem ->
                    localExternalModulePathOverrides[rawMod] = stem
                }
            }
        }
        val pushedMod = blockDepth == 0 && i.content is ModContent.Inline
        if (pushedMod) {
            inlineModStack.addLast(rawMod)
        }
        try {
            super.visitItemMod(i)
        } finally {
            if (pushedMod && inlineModStack.isNotEmpty()) {
                inlineModStack.removeLast()
            }
        }
    }

    override fun visitItemImpl(i: Item.Impl) {
        val ownerName = extractSimpleSelfOwnerTypeName(i.selfType, i.generics)
        val implHasTypeParams = i.generics.typeParamIdentNames().isNotEmpty()
        val implConsts = i.generics.kotlinConstParamNames()
        val isBoundedTraitImpl =
            i.traitPath != null &&
                declaresExtraNonImplicitImplTraitBounds(i, Generics()) { path ->
                    val raw = path.lastIdentText()?.removePrefix("r#") ?: return@declaresExtraNonImplicitImplTraitBounds false
                    raw == "Sized" || rustTypeIdentToKotlin(raw) in RUST_STD_IMPLICIT_SUPERTRAITS
                }

        fun recordImplFn(implItem: ImplItem.Fn) {
            if (ownerName == null || isDocOnlyCfgAttribute(implItem.attrs)) return
            val fnKt = rustFunctionIdentToKotlin(implItem.sig.ident.toString())
            val typedInputs = implItem.sig.inputs.filterIsInstance<FnArg.Typed>()
            val valueArity = typedInputs.size
            val fnConsts = implItem.sig.generics.kotlinConstParamNames()
            val implParamList = i.generics.params.toList()
            val fnGen = implItem.sig.generics
            val fnParamList = fnGen.params.toList()
            val combinedConstDecls = (implParamList + fnParamList).filterIsInstance<GenericParam.ConstParam>()
            if (implItem.sig.inputs.firstOrNull() is FnArg.Receiver) {
                instanceMethodsByType.getOrPut(ownerName) { linkedSetOf() }.add(fnKt)
                if (fnConsts.isNotEmpty() || implConsts.isNotEmpty()) {
                    val arrBindings = extractConstArrayParamBindings(combinedConstDecls, typedInputs, typeAliasTargets)
                    val spec = QuadImplConstSpec(ownerName, fnKt, valueArity, fnConsts, implConsts, arrBindings)
                    pendingImplMethodConsts += spec
                    pendingImplChecks += i to spec
                }
            } else {
                if (!isBoundedTraitImpl) {
                    companionMethodsByType.getOrPut(ownerName) { linkedSetOf() }.add(fnKt)
                    companionMethodAritiesByType.getOrPut(ownerName) { linkedSetOf() }.add(fnKt to valueArity)
                }
                val combinedConsts = (implConsts + fnConsts).distinct()
                if (combinedConsts.isNotEmpty()) {
                    val assocKey = "$ownerName.$fnKt"
                    fnConstParamNames.putIfAbsentKey(assocKey, valueArity to combinedConsts)
                    val arrBindings = extractConstArrayParamBindings(combinedConstDecls, typedInputs, typeAliasTargets)
                    if (arrBindings.isNotEmpty()) {
                        fnConstArrayParamBindings.putIfAbsentKey(assocKey, arrBindings)
                    }
                }
            }
            val fnHasTypeParams = implItem.sig.hasTypeParams()
            val out = implItem.sig.output
            if (!implHasTypeParams && !fnHasTypeParams && out is ReturnType.TypeReturn) {
                if ((ownerName to fnKt) !in implMethodReturnSynTypes) {
                    implMethodReturnSynTypes[ownerName to fnKt] = out.ty
                    implMethodOwnerSynTypes[ownerName to fnKt] = i.selfType
                }
            }
        }

        val assocOwnerName =
            ownerName ?: (unwrapSynType(i.selfType) as? SynType.Path)
                ?.takeIf { it.qself == null }
                ?.path
                ?.lastKotlinTypeName()
        for (implItem in i.items) {
            if (implItem is ImplItem.AssocType) {
                val assocName = rustTypeIdentToKotlin(implItem.ident.toString())
                if (assocOwnerName != null) {
                    val assocMap = ownerAssocTypes.getOrPut(assocOwnerName) { linkedMapOf() }
                    assocMap.putIfAbsentKey(implItem.ident.toString(), implItem.ty)
                }
                val traitName = i.traitPath?.path?.lastIdentText()
                // IntoIterator's implementation-specific iterator is already
                // lowered on its owning class. It must not shadow an imported
                // IntoIter type with a package-global alias from another owner.
                val isBuiltinAssocType =
                    (traitName == "IntoIterator" && assocName == "IntoIter") ||
                        (traitName in setOf("Iterator", "DoubleEndedIterator") && assocName == "Item") ||
                        (traitName in setOf("Deref", "DerefMut") && assocName == "Target") ||
                        (traitName in setOf("Fn", "FnMut", "FnOnce", "Future", "Index", "IndexMut") && assocName == "Output") ||
                        (traitName in setOf("TryFrom", "TryInto", "FromStr") && (assocName == "Err" || assocName == "Error"))
                if (isBuiltinAssocType) continue
                associatedTypeDecls.putIfAbsentKey(assocName, AssocTypeDecl(implItem.ty, i.generics))
            } else if (implItem is ImplItem.Fn && ownerName != null) {
                recordImplFn(implItem)
            } else if (implItem is ImplItem.Const && !isDocOnlyCfgAttribute(implItem.attrs)) {
                val constOwner = ownerName ?: assocOwnerName
                if (constOwner != null) {
                    val rawConst = implItem.ident.toString().removePrefix("r#")
                    val ktConst = rustConstIdentToKotlin(rawConst)
                    implConstTypesByOwner.getOrPut(constOwner to rawConst) { implItem.ty }
                    implConstTypesByOwner.getOrPut(constOwner to ktConst) { implItem.ty }
                }
            } else if (implItem is ImplItem.Macro && ownerName != null) {
                val macName =
                    implItem.mac.path
                        .lastIdentText()
                        ?.removePrefix("r#")
                if (macName != null && macName in activeRules().implExternMethodMacroRulesByName) {
                    SynAstFragmentParser
                        .parseNormalizedImplItems(rewriteBodylessExternFnSemisToEmptyBlocks(implItem.mac.tokens.clone()))
                        ?.filterIsInstance<ImplItem.Fn>()
                        ?.forEach(::recordImplFn)
                }
            }
        }
        super.visitItemImpl(i)
    }
}

/**
 * Reusable block-scoped [Visit] base class that automatically stops at nested `fn` declarations,
 * optionally stops at nested closures, and skips `#[cfg(doc)]`-disabled statements.
 */
internal open class ScopedBlockAstVisitor(
    private val skipNestedClosures: Boolean = false,
) : Visit() {
    override fun visitItemFn(i: Item.Fn) {}

    override fun visitExprClosure(e: Expr.Closure) {
        if (!skipNestedClosures) super.visitExprClosure(e)
    }

    final override fun visitStmt(s: Stmt) {
        if (!isLeadingCfgStmtDisabled(s)) onActiveStmt(s)
    }

    protected open fun onActiveStmt(s: Stmt) {
        super.visitStmt(s)
    }
}

/**
 * Short-circuiting block-scoped predicate visitor extending [ScopedBlockAstVisitor].
 */
internal abstract class ScopedPredicateAstVisitor(
    skipNestedClosures: Boolean = false,
) : ScopedBlockAstVisitor(skipNestedClosures) {
    var matched: Boolean = false
        protected set

    protected fun markMatched() {
        matched = true
    }

    override fun onActiveStmt(s: Stmt) {
        if (!matched) super.onActiveStmt(s)
    }

    override fun visitExpr(e: Expr) {
        if (!matched) super.visitExpr(e)
    }
}

/**
 * Short-circuiting AST path/type predicate visitor base class.
 */
internal abstract class SynPathPredicateVisitor : Visit() {
    var matched: Boolean = false
        protected set

    protected fun markMatched() {
        matched = true
    }

    override fun visitType(t: SynType) {
        if (!matched) super.visitType(t)
    }

    override fun visitExpr(e: Expr) {
        if (!matched) super.visitExpr(e)
    }

    override fun visitPath(p: Path) {
        if (!matched) super.visitPath(p)
    }
}

internal fun synNodeMentionsRawIdent(
    rawIdent: String,
    drive: (Visit) -> Unit,
): Boolean {
    val visitor =
        object : SynPathPredicateVisitor() {
            override fun visitPath(p: Path) {
                if (p.segments.toList().any { it.cleanIdent() == rawIdent }) {
                    markMatched()
                    return
                }
                super.visitPath(p)
            }
        }
    drive(visitor)
    return visitor.matched
}

internal fun synTypeReferencesDirectSelf(ty: SynType): Boolean {
    val visitor =
        object : SynPathPredicateVisitor() {
            override fun visitPath(p: Path) {
                val segs = p.segments.toList()
                if (segs.size == 1 && segs[0].ident.toString() == "Self") {
                    markMatched()
                    return
                }
                super.visitPath(p)
            }
        }
    visitor.visitType(ty)
    return visitor.matched
}

internal fun traitReferencesSelfOutsideReceiver(traitItem: Item.Trait): Boolean {
    for (member in traitItem.items) {
        if (traitItemHasDocOnlyCfg(member)) continue
        when (member) {
            is TraitItem.Const -> {
                if (synTypeReferencesDirectSelf(member.ty)) return true
            }
            is TraitItem.Fn -> {
                for (arg in member.sig.inputs.toList()) {
                    if (arg is FnArg.Typed && synTypeReferencesDirectSelf(arg.patType.ty)) {
                        return true
                    }
                }
                val retTy =
                    when (val out = member.sig.output) {
                        is ReturnType.Default -> null
                        is ReturnType.TypeReturn -> out.ty
                    }
                if (retTy != null && synTypeReferencesDirectSelf(retTy)) return true
            }
            else -> {}
        }
    }
    return false
}

internal fun synTypeReferencesIdent(ty: SynType?, target: String): Boolean =
    ty != null && synNodeMentionsRawIdent(target) { it.visitType(ty) }

/**
 * `core::mem::needs_drop` is an optimization hint: core/src/mem/mod.rs explicitly
 * permits conservative true results. Only prove false for built-in non-owning
 * types; unresolved types must never suppress destruction.
 */
internal fun conservativeNeedsDropCall(
    expr: Expr.Call,
    localTypes: Set<String>,
    localFunctions: Set<String>,
): Boolean? {
    if (!expr.args.isEmpty()) return null
    val function = expr.func as? Expr.Path ?: return null
    if (function.qself != null) return null
    val segments = function.path.segments.toList()
    val names = segments.map { it.ident.toString().removePrefix("r#") }
    if (names != listOf("core", "mem", "needs_drop") &&
        names != listOf("std", "mem", "needs_drop") &&
        !(names == listOf("needs_drop") && "needs_drop" !in localFunctions)
    ) {
        return null
    }
    val args = (segments.last().arguments as? PathArguments.AngleBracketed)?.args?.toList() ?: return null
    val type = (args.singleOrNull() as? GenericArgument.TypeArg)?.type ?: return null
    fun cannotNeedDrop(ty: SynType): Boolean =
        when (val unwrapped = unwrapSynType(ty)) {
            is SynType.Reference, is SynType.Ptr, is SynType.FnPtr -> true
            is SynType.Tuple -> unwrapped.elems.toList().all { cannotNeedDrop(it) }
            is SynType.Array -> cannotNeedDrop(unwrapped.elem)
            is SynType.Path -> {
                val name = unwrapped.unqualifiedPath()?.singleSegment()?.identText()
                name != null && name !in localTypes && name in COPY_SCALAR_PRIMITIVE_NAMES
            }
            else -> false
        }
    return !cannotNeedDrop(type)
}

private val COPY_SCALAR_PRIMITIVE_NAMES =
    wordSet("bool char u8 u16 u32 u64 u128 usize i8 i16 i32 i64 i128 isize f32 f64")

internal fun validateSupportedRustSemantics(
    file: File,
    allowStdlibDestructors: Boolean = false,
) {
    if (allowStdlibDestructors) return
    var hasUnsupportedNeedsDrop = false
    val symbols = CrateSymbolInspector().also { it.visitFile(file) }
    val localTypes = symbols.declaredTypeNames
    val visitor =
        object : Visit() {
            override fun visitItem(i: Item) {
                if (!itemHasDocOnlyCfg(i)) super.visitItem(i)
            }

            override fun visitExpr(e: Expr) {
                if (e is Expr.Call && conservativeNeedsDropCall(e, localTypes, symbols.declaredTopLevelFnRawNames) != null) return
                super.visitExpr(e)
            }

            override fun visitPath(p: Path) {
                val segments = p.segments.toList().map { it.ident.toString().removePrefix("r#") }
                if ("needs_drop" in segments) hasUnsupportedNeedsDrop = true
                if (segments.size >= 3 && segments[0] in setOf("core", "std") &&
                    segments[1] == "cell" && segments[2] == "UnsafeCell" && "UnsafeCell" in localTypes
                ) {
                    throw IllegalArgumentException(
                        "Unsupported shadowed standard-library cell: ${segments.joinToString("::")} " +
                            "must not resolve to the same-file UnsafeCell wrapper",
                    )
                }
                super.visitPath(p)
            }
        }
    visitor.visitFile(file)
    if (hasUnsupportedNeedsDrop) {
        throw IllegalArgumentException(
            "Unsupported Rust destructor-suppression semantics (needs_drop): this form of the Rust predicate cannot be resolved to a conservative result",
        )
    }
}

internal fun describeUnemittedSubstantiveItems(
    originalFile: File,
    expandedFile: File = originalFile,
): List<String> {
    val labels = mutableListOf<String>()
    fun walkMacroItems(items: List<Item>, collectMacroRules: Boolean) {
        for (item in items) {
            if (itemHasDocOnlyCfg(item)) continue
            when (item) {
                is Item.Macro -> {
                    val isMacroRules = item.mac.path.isIdent("macro_rules")
                    if (collectMacroRules && isMacroRules) {
                        val macroName = item.ident?.cleanIdent() ?: "macro_rules"
                        labels += "$macroName!"
                    } else if (!collectMacroRules && !isMacroRules) {
                        val pathSegs = item.mac.path.identStrings()
                        val pathText = pathSegs.joinToString("::")
                        if (pathText != "windows_link::link" && pathText != "include") {
                            labels += "$pathText!"
                        }
                    }
                }
                is Item.Mod -> {
                    val content = item.content
                    if (content is ModContent.Inline) {
                        walkMacroItems(content.items, collectMacroRules)
                    }
                }
                else -> {}
            }
        }
    }
    walkMacroItems(originalFile.items, collectMacroRules = true)
    walkMacroItems(expandedFile.items, collectMacroRules = false)
    return labels.distinct()
}

// A type alias named Option/Result is not itself a newly declared enum.
// Inspect actual variant ownership rather than the shared type-name set.
internal fun KotlinJ2KEmitter.hasDeclaredOptionEnum(): Boolean =
    ("Option" to "Some") in inspector.tupleEnumVariantArity

internal fun KotlinJ2KEmitter.hasDeclaredResultEnum(): Boolean =
    ("Result" to "Ok") in inspector.tupleEnumVariantArity &&
        ("Result" to "Err") in inspector.tupleEnumVariantArity
