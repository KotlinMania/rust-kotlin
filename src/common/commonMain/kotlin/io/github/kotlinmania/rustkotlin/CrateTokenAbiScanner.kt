package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.procmacro2.TokenTree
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
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PathSegment
import io.github.kotlinmania.syn.PathSegmentList
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.ReceiverKind
import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.Visibility
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.token.PathSep
import io.github.kotlinmania.io.files.Path as KmPath

internal object CrateTraitAstRegistry {
    private val registry = BoundedDiskCache<Map<String, Item.Trait>>(maxEntries = 256)

    fun register(key: String, asts: Map<String, Item.Trait>) {
        if (asts.isNotEmpty()) registry.put(key, asts)
    }

    fun lookup(key: String?): Map<String, Item.Trait> =
        if (key == null) emptyMap() else registry[key].orEmpty()
}

internal data class CrateStandaloneTraitFnSpec(
    val sig: Signature,
    val block: Block,
    val implGenerics: Generics,
    val implSelfType: SynType,
    val sourceSubpkg: String,
    val nominalFromEndpoints: Pair<List<String>, List<String>>? = null,
)

internal data class CrateStandaloneStaticTraitMethod(
    val trait: String,
    val kotlinName: String,
    val sourceSubpkg: String,
    val arity: Int,
    val nominalReturnType: String?,
)

internal data class BorrowedSliceMethodSpec(
    val elementType: SynType,
    val subpackage: String,
    val replacesReceiver: Boolean,
    val sig: Signature? = null,
)

internal fun borrowedSliceImplElement(impl: Item.Impl): SynType? {
    if (impl.generics.params
            .toList()
            .any { it !is GenericParam.LifetimeParam }
    ) {
        return null
    }
    val reference = unwrapSynType(impl.selfType) as? SynType.Reference ?: return null
    if (reference.mutability != null) return null
    val slice = unwrapSynType(reference.elem) as? SynType.Slice ?: return null
    val element = unwrapSynType(slice.elem)
    val name = singleUnqualifiedPathIdent(element) ?: return null
    return element.takeIf { name in SCANNER_RUST_TO_SCALAR_KIND || name == "bool" || name == "char" }
}

internal fun borrowedSliceReceiverMethodSpecs(
    impl: Item.Impl,
    traitDecl: Item.Trait? = null,
): Map<String, Pair<Boolean, Signature>> {
    if (borrowedSliceImplElement(impl) == null) return emptyMap()
    fun unwrapped(expr: Expr): Expr =
        when (expr) {
            is Expr.Paren -> unwrapped(expr.expr)
            is Expr.Group -> unwrapped(expr.expr)
            else -> expr
        }
    fun isSelf(expr: Expr): Boolean = unwrapped(expr).unqualifiedPath()?.isIdent("self") == true

    val explicitMethods = impl.items.filterIsInstance<ImplItem.Fn>().filterNot(::implItemHasDocOnlyCfg)
    val explicitNames = explicitMethods.mapTo(hashSetOf()) { it.sig.cleanFnName() }
    val defaultMethods =
        traitDecl
            ?.items
            ?.filterIsInstance<TraitItem.Fn>()
            .orEmpty()
            .filter { tItem ->
                tItem.default != null &&
                    !traitItemHasDocOnlyCfg(tItem) &&
                    tItem.sig.hasSelfReceiver() &&
                    tItem.sig.cleanFnName() !in explicitNames
            }.map { tItem ->
                ImplItem.Fn(
                    attrs = tItem.attrs,
                    vis = Visibility.Inherited,
                    modifiers = tItem.modifiers,
                    sig = tItem.sig,
                    block = tItem.default!!,
                )
            }
    val methods = explicitMethods + defaultMethods
    val mutatedReceiver = mutableSetOf<String>()
    val callsFromMutBorrow = linkedMapOf<String, Set<String>>()
    val mutBorrowNames = mutableSetOf<String>()
    for (method in methods) {
        val receiver =
            method.sig.inputs
                .toList()
                .firstOrNull() as? FnArg.Receiver ?: continue
        val name = method.sig.cleanFnName()
        if ((receiver.kind as? ReceiverKind.Reference)?.mutability == null) continue
        mutBorrowNames += name
        val delegatedCalls = mutableSetOf<String>()
        object : Visit() {
            override fun visitItem(i: Item) = Unit

            override fun visitExprAssign(e: Expr.Assign) {
                val lhs = unwrapped(e.left) as? Expr.Unary
                if (lhs?.op is UnOp.Deref && isSelf(lhs.expr)) mutatedReceiver += name
                super.visitExprAssign(e)
            }

            override fun visitExprMethodCall(e: Expr.MethodCall) {
                if (isSelf(e.receiver)) delegatedCalls += e.method.cleanIdent()
                super.visitExprMethodCall(e)
            }
        }.visitBlock(method.block)
        callsFromMutBorrow[name] = delegatedCalls
    }
    while (mutatedReceiver.addAll(callsFromMutBorrow.filterValues { calls -> calls.any { it in mutatedReceiver } }.keys)) {
        // Keep calling methods on the same borrowed place as the method that replaces it.
    }
    // On an immutable slice `&[T]`, default `&mut self` methods (including macro-bodied ones like `Buf::get_u8`)
    // can only mutate `*self`, so mark all `&mut self` methods as receiver-replacing when any method replaces `*self`.
    if (mutatedReceiver.isNotEmpty()) {
        mutatedReceiver += mutBorrowNames
    }
    return methods.filter { it.sig.hasSelfReceiver() }.associate { method ->
        val name = method.sig.cleanFnName()
        name to ((name in mutatedReceiver) to method.sig)
    }
}

internal fun borrowedSliceReceiverMethods(
    impl: Item.Impl,
    traitDecl: Item.Trait? = null,
): Map<String, Boolean> = borrowedSliceReceiverMethodSpecs(impl, traitDecl).mapValues { it.value.first }

internal data class ProjectedTypeAliasSpec(
    val typeParameters: List<String>,
    val projection: SynType.Path,
)

internal fun Item.ItemType.projectedTypeAliasSpec(): ProjectedTypeAliasSpec? {
    val projection = unwrapSynType(ty) as? SynType.Path ?: return null
    val qself = projection.qself ?: return null
    if (qself.asToken == null || qself.position + 1 != projection.path.segments.size) return null
    val ownerParam = singleUnqualifiedPathIdent(qself.ty) ?: return null
    val params = generics.params.filterIsInstance<GenericParam.TypeParam>()
    if (params.size != generics.params.size || params.any { it.default != null }) return null
    val typeParameters = params.map { it.ident.toString() }
    if (ownerParam !in typeParameters) return null
    return ProjectedTypeAliasSpec(typeParameters, projection)
}

internal data class CrateFnAstSnapshot(
    val topFnsByRawName: Map<String, Item.Fn> = emptyMap(),
    val implMethodsByOwnerAndRawName: Map<Pair<String, String>, Triple<Signature, Block, Generics>> = emptyMap(),
    val implMethodOverloadsByOwnerAndRawName: Map<Pair<String, String>, List<Pair<SynType, Triple<Signature, Block, Generics>>>> = emptyMap(),
    val blanketTraitConsts: List<Pair<String, BlanketTraitConstSpec>> = emptyList(),
    val blanketTraitDefaultFns: List<BlanketTraitDefaultFnSpec> = emptyList(),
    val standaloneTraitFnsByKtName: Map<String, CrateStandaloneTraitFnSpec> = emptyMap(),
    val projectedTypeAliases: Map<String, ProjectedTypeAliasSpec> = emptyMap(),
    val borrowedSliceMethods: Map<String, List<BorrowedSliceMethodSpec>> = emptyMap(),
    val scopedStandaloneFromFns: List<Pair<String, CrateStandaloneTraitFnSpec>> = emptyList(),
    val methodResultErrorPaths: Map<Pair<String, String>, List<String>> = emptyMap(),
    val standaloneStaticTraitMethods: Map<Pair<String, String>, List<CrateStandaloneStaticTraitMethod>> = emptyMap(),
    val inherentStaticMethods: Set<Pair<String, String>> = emptySet(),
    val structGenericsByKtName: Map<String, Generics> = emptyMap(),
    val traitImplAstsByOwnerKt: Map<String, List<Item.Impl>> = emptyMap(),
    val structFieldSynTypes: Map<Pair<String, String>, SynType> = emptyMap(),
    val writableByteSliceExtMethodSubpkgs: Map<String, String> = emptyMap(),
    /** Each struct of the crate that one Kotlin name, scoped or simple, picks out. */
    val structItemsByKtName: Map<String, Item.Struct> = emptyMap(),
    val arrayTypes: CrateArrayTypes? = null,
    /** Each type alias of the crate that one Kotlin name, scoped or simple, picks out. */
    val typeAliasesByKtName: Map<String, Item.ItemType> = emptyMap(),
    /** The Rust names of the crate's structs, enums, unions and type aliases. */
    val typeNames: Set<String> = emptySet(),
    /** Each function of the crate's modules that one Rust name, scoped by its Kotlin subpackage or simple, picks out. */
    val moduleFnsByName: Map<String, Item.Fn> = emptyMap(),
    /** The Kotlin names of the functions without a receiver that trait implementations become, by [implementedFunctionKey]. */
    val implementedFunctions: Map<String, String> = emptyMap(),
)

/** Tells the function [name] of [impl], an implementation in the Kotlin package [subpackage], from every other. */
internal fun implementedFunctionKey(subpackage: String, impl: Item.Impl, name: String): String =
    listOf(
        subpackage,
        impl.traitPath
            ?.path
            ?.segments
            ?.last()
            ?.toTokenStream(),
        impl.selfType.toTokenStream(),
        name,
    ).joinToString("|")

internal object CrateFnAstRegistry {
    private val registry = BoundedDiskCache<CrateFnAstSnapshot>(maxEntries = 256)

    fun register(
        key: String,
        snapshot: CrateFnAstSnapshot,
    ) {
        if (snapshot.topFnsByRawName.isNotEmpty() ||
            snapshot.implMethodsByOwnerAndRawName.isNotEmpty() ||
            snapshot.implMethodOverloadsByOwnerAndRawName.isNotEmpty() ||
            snapshot.blanketTraitConsts.isNotEmpty() ||
            snapshot.blanketTraitDefaultFns.isNotEmpty() ||
            snapshot.standaloneTraitFnsByKtName.isNotEmpty() ||
            snapshot.projectedTypeAliases.isNotEmpty() ||
            snapshot.borrowedSliceMethods.isNotEmpty() ||
            snapshot.scopedStandaloneFromFns.isNotEmpty() ||
            snapshot.methodResultErrorPaths.isNotEmpty() ||
            snapshot.standaloneStaticTraitMethods.isNotEmpty() ||
            snapshot.inherentStaticMethods.isNotEmpty() ||
            snapshot.structItemsByKtName.isNotEmpty() ||
            snapshot.typeNames.isNotEmpty() ||
            snapshot.moduleFnsByName.isNotEmpty()
        ) {
            registry.put(key, snapshot)
        }
    }

    fun lookupTopFn(
        key: String?,
        rawName: String,
    ): Item.Fn? =
        if (key == null) null else registry[key]?.topFnsByRawName?.get(rawName)

    /** A function declared in a module of the crate, by the Rust name [rawName] or the same after its subpackage. */
    fun lookupModuleFn(
        key: String?,
        rawName: String,
    ): Item.Fn? =
        if (key == null) null else registry[key]?.moduleFnsByName?.get(rawName)

    fun lookupTypeAlias(
        key: String?,
        ktName: String,
    ): Item.ItemType? =
        if (key == null) null else registry[key]?.typeAliasesByKtName?.get(ktName)

    /** The subpackage of the module that declares [alias]. */
    fun lookupTypeAliasSubpackage(
        key: String?,
        alias: Item.ItemType,
    ): String? =
        (if (key == null) null else registry[key])
            ?.typeAliasesByKtName
            ?.entries
            ?.firstOrNull { it.value === alias && '.' in it.key }
            ?.key
            ?.substringBeforeLast('.')

    fun declaresType(
        key: String?,
        rawName: String,
    ): Boolean = key != null && registry[key]?.typeNames?.contains(rawName) == true

    fun lookupArrayTypes(key: String?): CrateArrayTypes? = if (key == null) null else registry[key]?.arrayTypes

    fun lookupStruct(
        key: String?,
        ktName: String,
    ): Item.Struct? =
        if (key == null) null else registry[key]?.structItemsByKtName?.get(ktName)

    /**
     * The struct the first of [ktNames] to name one picks out, with the module that declares it: how that
     * module scopes its name, and how another struct of the same module is found.
     */
    fun lookupStructInDeclaringScope(
        key: String?,
        ktNames: List<String>,
    ): Pair<Item.Struct, DeclaringFileLayoutScope>? {
        val structs = (if (key == null) null else registry[key])?.structItemsByKtName ?: return null
        val struct = ktNames.firstNotNullOfOrNull { structs[it] } ?: return null

        fun moduleOf(item: Item.Struct): String =
            structs.entries
                .firstOrNull { it.value === item && '.' in it.key }
                ?.key
                ?.substringBeforeLast('.')
                .orEmpty()

        val module = moduleOf(struct)
        val scope =
            DeclaringFileLayoutScope(scopeKey = "crate:$module") { name ->
                if (module.isEmpty()) structs[name]?.takeIf { moduleOf(it).isEmpty() } else structs["$module.$name"]
            }
        return struct to scope
    }

    fun lookupStructFieldSynType(
        key: String?,
        ownerKt: String,
        fieldKt: String,
    ): SynType? =
        if (key == null) null else registry[key]?.structFieldSynTypes?.get(ownerKt to fieldKt)

    fun lookupWritableByteSliceExtMethodSubpkg(
        key: String?,
        ktMethod: String,
    ): String? =
        if (key == null) null else registry[key]?.writableByteSliceExtMethodSubpkgs?.get(ktMethod)

    fun lookupBorrowedSliceMethods(key: String?, rawName: String): List<BorrowedSliceMethodSpec> =
        if (key == null) emptyList() else registry[key]?.borrowedSliceMethods?.get(rawName).orEmpty()

    fun lookupProjectedTypeAlias(key: String?, scopedName: String): ProjectedTypeAliasSpec? =
        if (key == null) null else registry[key]?.projectedTypeAliases?.get(scopedName)

    fun lookupMethod(
        key: String?,
        ownerSimple: String,
        rawMethod: String,
    ): Triple<Signature, Block, Generics>? =
        if (key == null) null else registry[key]?.implMethodsByOwnerAndRawName?.get(ownerSimple to rawMethod)

    fun lookupMethodOverloads(
        key: String?,
        ownerSimple: String,
        rawMethod: String,
    ): List<Pair<SynType, Triple<Signature, Block, Generics>>> =
        if (key == null) emptyList() else registry[key]?.implMethodOverloadsByOwnerAndRawName?.get(ownerSimple to rawMethod).orEmpty()

    fun lookupStructGenerics(
        key: String?,
        ktName: String,
    ): Generics? =
        if (key == null) null else registry[key]?.structGenericsByKtName?.get(ktName)

    fun lookupTraitImplAsts(
        key: String?,
        ownerKt: String,
    ): List<Item.Impl> =
        if (key == null) emptyList() else registry[key]?.traitImplAstsByOwnerKt?.get(ownerKt).orEmpty()

    fun lookupStandaloneTraitFn(
        key: String?,
        ktFnName: String,
    ): CrateStandaloneTraitFnSpec? =
        if (key == null) null else registry[key]?.standaloneTraitFnsByKtName?.get(ktFnName)

    fun lookupScopedStandaloneFromFns(key: String?): List<Pair<String, CrateStandaloneTraitFnSpec>> =
        if (key == null) emptyList() else registry[key]?.scopedStandaloneFromFns.orEmpty()

    fun lookupMethodResultErrorPath(key: String?, scopedOwner: String, method: String): List<String>? =
        if (key == null) null else registry[key]?.methodResultErrorPaths?.get(scopedOwner to method)

    fun lookupStandaloneStaticTraitMethods(key: String?, owner: String, method: String): List<CrateStandaloneStaticTraitMethod> =
        if (key == null) emptyList() else registry[key]?.standaloneStaticTraitMethods?.get(owner to method).orEmpty()

    fun implementedFunction(key: String?, implementation: String): String? = key?.let { registry[it]?.implementedFunctions?.get(implementation) }

    fun hasInherentStaticMethod(key: String?, owner: String, method: String): Boolean =
        key != null && (owner to method) in registry[key]?.inherentStaticMethods.orEmpty()

    fun lookupStandaloneDefaultFns(key: String?): List<Pair<String, CrateStandaloneTraitFnSpec>> {
        val map = if (key == null) return emptyList() else registry[key]?.standaloneTraitFnsByKtName.orEmpty()
        return map.entries
            .filter { (ktKey, spec) ->
                ktKey.startsWith("default") &&
                    spec.sig.ident
                        .toString()
                        .removePrefix("r#") == "default" &&
                    spec.sig.inputs.isEmpty()
            }.map { it.key to it.value }
    }

    fun lookupStandaloneFromIterFns(key: String?): List<Pair<String, CrateStandaloneTraitFnSpec>> {
        val map = if (key == null) return emptyList() else registry[key]?.standaloneTraitFnsByKtName.orEmpty()
        return map.entries
            .filter { (ktKey, spec) ->
                ktKey.startsWith("fromIterator") &&
                    spec.sig.ident
                        .toString()
                        .removePrefix("r#") == "from_iter" &&
                    spec.sig.inputs.size == 1
            }.map { it.key to it.value }
    }

    fun lookupBlanketTraitConst(
        key: String?,
        traitKtOrNull: String?,
        constRaw: String,
    ): Pair<String, BlanketTraitConstSpec>? {
        val list = if (key == null) return null else registry[key]?.blanketTraitConsts.orEmpty()
        return list.firstOrNull { (_, spec) ->
            spec.constRaw == constRaw && (traitKtOrNull == null || spec.traitKt == traitKtOrNull)
        }
    }

    fun lookupBlanketTraitDefaultFns(
        key: String?,
        ktFn: String,
        valueArity: Int,
    ): List<BlanketTraitDefaultFnSpec> {
        val list = if (key == null) return emptyList() else registry[key]?.blanketTraitDefaultFns.orEmpty()
        return list.filter { it.ktFn == ktFn && it.valueArity == valueArity }
    }
}

internal class SignatureUseAliases(
    private val targets: Map<String, List<String>>,
) {
    constructor(items: List<Item>) : this(
        buildMap {
            for (item in items) {
                if (item !is Item.Use || itemHasDocOnlyCfg(item)) continue
                val leaves = mutableListOf<UseLeaf>()
                collectUseLeaves(item.tree, emptyList(), leaves)
                for (leaf in leaves) {
                    val alias = leaf.alias ?: continue
                    if (leaf.segments.firstOrNull() == "crate") put(alias, leaf.segments)
                }
            }
        },
    )

    fun qualify(
        signature: Signature,
        shadowedTypeNames: Set<String> = emptySet(),
        qualifyImportedTypes: Boolean = false,
    ): Signature {
        if (targets.isEmpty()) return signature
        val shadowed =
            shadowedTypeNames +
                signature.generics.params
                    .filterIsInstance<GenericParam.TypeParam>()
                    .map { it.ident.cleanIdent() }
        return pathFolder(shadowed, qualifyImportedTypes).foldSignature(signature)
    }

    fun qualifyType(type: SynType, shadowedTypeNames: Set<String> = emptySet()): SynType =
        if (targets.isEmpty()) type else pathFolder(shadowedTypeNames, qualifyImportedTypes = true).foldType(type)

    private fun pathFolder(shadowed: Set<String>, qualifyImportedTypes: Boolean): Fold =
        object : Fold() {
            private fun qualifyPath(path: Path): Path {
                if (path.leadingColon != null) return path
                val segments = path.segments.toList()
                val first = segments.firstOrNull() ?: return path
                if (!qualifyImportedTypes && (segments.size < 2 || first.arguments !is PathArguments.None)) return path
                val alias = first.cleanIdent()
                if (alias in shadowed) return path
                val target = targets[alias] ?: return path
                val rootedSegments = PathSegmentList()
                for ((index, segment) in target.withIndex()) {
                    val ident = segment.removePrefix("r#")
                    val span = first.ident.span()
                    val targetIdent = if (segment == ident) Ident.new(ident, span) else Ident.newRaw(ident, span)
                    val args = if (index == target.lastIndex) first.arguments else PathArguments.None
                    rootedSegments.push(PathSegment(targetIdent, args)) { PathSep.default() }
                }
                for (segment in segments.drop(1)) {
                    rootedSegments.push(segment) { PathSep.default() }
                }
                return Path(null, rootedSegments)
            }

            override fun foldTypePath(typePath: SynType.Path): SynType.Path {
                val folded = super.foldTypePath(typePath)
                if (folded.qself != null) return folded
                return folded.copy(path = qualifyPath(folded.path))
            }

            override fun foldTypeParamBound(bound: TypeParamBound): TypeParamBound {
                val folded = super.foldTypeParamBound(bound)
                return if (folded is TypeParamBound.Trait) {
                    folded.copy(path = qualifyPath(folded.path))
                } else {
                    folded
                }
            }
        }
}

internal data class CrateRawAbiMetadata(
    val selfCrateAliases: Set<String> = emptySet(),
    val includedSubdirModuleMap: Map<String, String> = emptyMap(),
    val rootSelfDirModuleAliases: Set<String> = emptySet(),
    val rootExternalModuleReexports: Map<String, String> = emptyMap(),
    val typeAliasDefaults: Map<String, String> = emptyMap(),
    val optionFnTypes: Set<String> = emptySet(),
    val numericTypeKinds: Map<String, String> = emptyMap(),
    val pointerTypeAliases: Map<String, String> = emptyMap(),
    val structFieldTypes: Map<String, String> = emptyMap(),
    val nullableStructFields: Set<String> = emptySet(),
    val fnReturnTypes: Map<String, String> = emptyMap(),
    val symbolSubpackages: Map<String, List<String>> = emptyMap(),
    val subpackageRawLeafNames: Map<String, String> = emptyMap(),
    val flattenedInlineModules: Map<String, String> = emptyMap(),
    val foreignTraits: ForeignTraitInstances = ForeignTraitInstances(emptyList()),
    val returnDispatchedTraits: ReturnDispatchedTraits = ReturnDispatchedTraits(ExpandedCrate(emptyList())),
    val crateInference: CrateInference = CrateInference(ExpandedCrate(emptyList())),
    val moduleUseAliases: Map<String, Map<String, List<String>>> = emptyMap(),
    val valueParamPackTemplates: Map<String, String> = emptyMap(),
    val valueReturnUnpackTemplates: Map<String, String> = emptyMap(),
    val fnPtrInvokeTemplates: Map<String, String> = emptyMap(),
    val fnParamNumericKinds: Map<String, List<String>> = emptyMap(),
    val fnParamPointerKinds: Map<String, List<String>> = emptyMap(),
    val fnParamSimpleTypes: Map<String, List<String>> = emptyMap(),
    val sharedInlineModuleRelFiles: Set<String> = emptySet(),
    val traitDefaultlessAssocTypes: Map<String, List<String>> = emptyMap(),
    val traitResultMethods: Map<String, List<String>> = emptyMap(),
    val selfParameterizedTraits: Set<String> = emptySet(),
    val traitSupertraits: Map<String, List<String>> = emptyMap(),
    val traitAstRegistryKey: String? = null,
    val fnConstParamNames: Map<String, Pair<Int, List<String>>> = emptyMap(),
    val fnConstArrayParamBindings: Map<String, Map<String, Pair<Int, String>>> = emptyMap(),
    val enumVariantTypeArity: Map<String, Int> = emptyMap(),
    val enumVariantTupleFieldTypes: Map<String, List<String>> = emptyMap(),
    val unitEnumVariants: Set<String> = emptySet(),
    val simpleEnumReprs: Map<String, String> = emptyMap(),
    val transparentNewtypes: Map<String, String> = emptyMap(),
    val transparentArrayNewtypes: Map<String, String> = emptyMap(),
    val opaqueFfiHandleStructs: Set<String> = emptySet(),
    val fnPtrTypeAliases: Set<String> = emptySet(),
    val fnGenericLiftingSpecs: Map<String, FnGenericLiftingSpec> = emptyMap(),
    val crossFileTraitImpls: Map<String, List<CrossFileTraitImplSpec>> = emptyMap(),
    val pubUseReexports: Map<String, List<String>> = emptyMap(),
    val externallyVisibleUseReexports: Map<String, List<String>> = emptyMap(),
    val pubUseGlobs: Map<String, List<List<String>>> = emptyMap(),
    val companionExtensionSubpackages: Map<String, List<String>> = emptyMap(),
    val derefTargetSpecs: Map<String, CrateDerefTargetSpec> = emptyMap(),
    val fromImplPairs: Set<Pair<String, String>> = emptySet(),
    val nominalCompanionFromPairs: Set<Pair<String, String>> = emptySet(),
    val declaredNominalTypes: Set<String> = emptySet(),
    val declaredUnitVariantOwners: Map<String, String> = emptyMap(),
    val concreteScalarTransparentLayoutOwners: Set<String> = emptySet(),
    val pointerTraitConstDelegations: Map<String, String> = emptyMap(),
    val instanceMethodKeys: Set<String> = emptySet(),
    val ownerImplementedTraits: Map<String, List<String>> = emptyMap(),
    val nonNominalOnlyTraits: Set<String> = emptySet(),
    val ownerAssocTypeTargets: Map<String, Map<String, Pair<String, String?>>> = emptyMap(),
    val traitImplAssocTypeTargets: Map<String, Pair<String, String?>> = emptyMap(),
    val blanketSelfAssocTraits: Set<Pair<String, String>> = emptySet(),
    val standaloneTraitImplSubpackages: Map<Pair<String, String>, String> = emptyMap(),
    val standaloneTraitImplReceiverMethods: Set<Triple<String, String, String>> = emptySet(),
    val structFieldNames: Map<String, List<String>> = emptyMap(),
    val companionFnArities: Map<String, Set<Int>> = emptyMap(),
    val fnAstRegistryKey: String? = null,
    val rustPreludePath: List<String>? = null,
    val bridgedReceiverExtensions: Map<CrossFileTraitImplSpec, Set<String>> = emptyMap(),
    val typeAliasTargetOwners: Map<String, String> = emptyMap(),
    val assocProjectingTypeAliases: Map<String, String> = emptyMap(),
    val overriddenTraitMethods: Map<String, Set<String>> = emptyMap(),
    val unitStructs: Set<String> = emptySet(),
    val ownerDefaultTypeArgs: Map<String, List<String?>> = emptyMap(),
)

private val STANDARD_CRATES = setOf("core", "alloc", "std")

internal data class ExternalCrateAbiMetadata(
    val symbolPackages: Map<String, Map<String, List<String>>> = emptyMap(),
    val twoFieldResultFns: Set<String> = emptySet(),
    val nullableReturnFns: Set<String> = emptySet(),
    val fnConstParams: Map<String, Pair<Int, List<String>>> = emptyMap(),
    val tupleStructArity: Map<String, Int> = emptyMap(),
    val unitStructs: Set<String> = emptySet(),
    val enumVariantTypeArity: Map<String, Int> = emptyMap(),
    val unitEnumVariants: Set<String> = emptySet(),
    val companionExtensionPackages: Map<String, List<String>> = emptyMap(),
    val fnReturnTypes: Map<String, String> = emptyMap(),
    val fnParamSimpleTypes: Map<String, List<String>> = emptyMap(),
    val traitConstTypes: Map<String, String> = emptyMap(),
    val structFieldTypes: Map<String, String> = emptyMap(),
    val classTypeParams: Map<String, List<String>> = emptyMap(),
    /** What each dependency declares, as Rust. */
    val declarations: List<CrateFile> = emptyList(),
)

/** The kinds of C's number types, as the scanner names them. */
private val C_KIND_NAMES: Set<String> = NumericKind.entries.filter { it.isOfC }.mapTo(mutableSetOf()) { it.name }

private fun cNumberNamedByKind(kind: String): CNumber? = if (kind in C_KIND_NAMES) NumericKind.valueOf(kind).cNumber else null

/** The scanner's name for what Rust has for [kind]: `I32` for `C_INT`, and [kind] itself for one of Rust's own. */
private fun kindInRust(kind: String): String = cNumberNamedByKind(kind)?.rustKindOn(TranslationSession.cfgTargetProfile)?.name ?: kind

/** What a `usize` or an `isize` starts as, and its kind. */
private val USIZE_ZERO: Pair<String?, String?> = "0u.toUsize()" to "USIZE"
private val ISIZE_ZERO: Pair<String?, String?> = "0.toIsize()" to "ISIZE"

private val NON_DEREF_SIMPLE_PARAM_TYPES: Set<String> =
    wordSet(
        "Unit Any Nothing CVoid Boolean Byte UByte Short UShort Int UInt Long ULong Float Double Char String",
    )

private val PRIMITIVE_SLICE_LIST_ELEMS: Set<String> =
    wordSet("Byte UByte Short UShort Int UInt Long ULong Float Double Char Boolean")

private val diskCrateRawAbiMetadataCache = BoundedDiskCache<CrateRawAbiMetadata>(maxEntries = 16)
private val diskExternalCrateAbiCache = BoundedDiskCache<ExternalCrateAbiMetadata>(maxEntries = 32)
private val scannerTokensCache = BoundedDiskCache<List<TokenTree>>(maxEntries = 512)

internal fun discoverCrateRawAbiMetadataFromDisk(
    inputPath: String?,
    sourceRoot: String? = null,
    rawAbiMode: Boolean = false,
    splitModuleRoots: Boolean = false,
    finalStructs: Boolean = false,
): CrateRawAbiMetadata {
    val resolvedRoot = KmPathFileTreeNavigator.resolveCrateSrcRootFromDisk(inputPath, sourceRoot) ?: return CrateRawAbiMetadata()
    val normResolvedRoot = resolvedRoot.toString().replace('\\', '/').trimEnd('/')
    val inputRel =
        inputPath
            ?.let { raw ->
                val rawKm = KmPath(raw)
                val canon = if (SystemFileSystem.exists(rawKm)) SystemFileSystem.resolve(rawKm) else rawKm
                val normInput = canon.toString().replace('\\', '/')
                if (normInput.startsWith("$normResolvedRoot/")) normInput.removePrefix("$normResolvedRoot/") else ""
            }.orEmpty()
    val includeUnsupportedTargets = isUnsupportedTargetRustRelPath(inputRel, TranslationSession.cfgTargetProfile)
    val includeDisabledArchTargets = isDisabledPointerWidthOrArchRelPath(inputRel, TranslationSession.cfgTargetProfile)
    val moduleSources = TranslationSession.crateModuleSources
    val addedSources = TranslationSession.addedCrateSources
    val nearestNamespace = findNearestRustKotlinProperties(normResolvedRoot)?.projectNamespace
    val isLibcCrate =
        !rawAbiMode &&
            (nearestNamespace == "io.github.kotlinmania.libc" || normResolvedRoot.endsWith("/libc/src"))
    val cacheKey =
        "$resolvedRoot|$rawAbiMode|$splitModuleRoots|$finalStructs|${TranslationSession.cfgTargetProfile}|$moduleSources|$includeUnsupportedTargets|$includeDisabledArchTargets|$addedSources|$isLibcCrate"
    return diskCrateRawAbiMetadataCache.getOrPut(cacheKey) {
        val collectedSources = mutableListOf<Pair<String, String>>()

        fun collectDir(dir: KmPath) {
            for (entry in SystemFileSystem.list(dir).sortedBy { it.toString() }) {
                val normEntry = entry.toString().replace('\\', '/')
                val relEntry =
                    if (normEntry.startsWith("$normResolvedRoot/")) {
                        normEntry.removePrefix("$normResolvedRoot/")
                    } else {
                        entry.name
                    }
                if (!includeUnsupportedTargets && isUnsupportedTargetRustRelPath(relEntry, TranslationSession.cfgTargetProfile)) continue
                if (isKmDirectory(entry)) {
                    collectDir(entry)
                } else if (isKmRegularFile(entry) && entry.name.endsWith(".rs", ignoreCase = true)) {
                    collectedSources += relEntry to readKmFileText(entry)
                }
            }
        }
        collectDir(resolvedRoot)
        if (moduleSources.isNotEmpty()) {
            val collectedPaths = collectedSources.mapTo(hashSetOf()) { it.first }
            for (source in moduleSources.values.distinct()) {
                if (source in collectedPaths) continue
                val file = KmPath(resolvedRoot, source)
                if (isKmRegularFile(file)) collectedSources += source to readKmFileText(file)
            }
        }
        collectedSources += addedSources.toList()

        val stripCargoContainers =
            normResolvedRoot.substringAfterLast('/').lowercase() !in setOf("src", "tests", "benches", "examples")
        buildCrateRawAbiMetadataFromSources(
            sources = collectedSources,
            rawAbiMode = rawAbiMode,
            splitModuleRoots = splitModuleRoots,
            finalStructs = finalStructs,
            stripCargoContainerDirs = stripCargoContainers,
            includeUnsupportedTargets = includeUnsupportedTargets,
            includeDisabledArchTargets = includeDisabledArchTargets,
            isLibcCrate = isLibcCrate,
        )
    }
}

internal data class RawFieldTokenSpec(
    val ktName: String,
    val typeTokens: List<TokenTree>,
)

internal data class RawRecordTokenDecl(
    val subpkg: String,
    val ktName: String,
    val isUnion: Boolean,
    val packAlign: Int?,
    val fields: List<RawFieldTokenSpec>,
)

internal data class RawFnTypeTokenSpec(
    val subpkg: String,
    val aliasKtName: String,
    val samKtName: String,
    val isOptionWrapped: Boolean,
    val paramTokenLists: List<List<TokenTree>>,
    val retTokens: List<TokenTree>,
)

private sealed class ComputedFieldShape {
    abstract val sizeBytes: Int
    abstract val alignBytes: Int

    data class Scalar(
        override val sizeBytes: Int,
        override val alignBytes: Int,
        val kind: String,
    ) : ComputedFieldShape()

    data class SimpleEnum(
        override val sizeBytes: Int,
        override val alignBytes: Int,
        val enumKtName: String,
        val reprKind: String,
    ) : ComputedFieldShape()

    data class CallbackPtr(
        val samKtName: String,
        val isNullable: Boolean,
    ) : ComputedFieldShape() {
        override val sizeBytes: Int = 8
        override val alignBytes: Int = 8
    }

    data class FixedArray(
        val elemKind: String,
        val elemSizeBytes: Int,
        val count: Int,
    ) : ComputedFieldShape() {
        override val sizeBytes: Int = elemSizeBytes * count
        override val alignBytes: Int = elemSizeBytes
    }

    data class NestedRecord(
        val recordKtName: String,
        val layout: ComputedRecordLayout,
    ) : ComputedFieldShape() {
        override val sizeBytes: Int = layout.sizeBytes
        override val alignBytes: Int = layout.alignBytes
    }
}

private data class ComputedFieldLayout(
    val ktName: String,
    val offsetBytes: Int,
    val shape: ComputedFieldShape,
)

private data class ComputedRecordLayout(
    val ktName: String,
    val subpkg: String,
    val isUnion: Boolean,
    val sizeBytes: Int,
    val alignBytes: Int,
    val fields: List<ComputedFieldLayout>,
)

internal data class RawTransparentNewtypeDecl(
    val subpkg: String,
    val ktName: String,
    val fieldKtName: String,
    val typeTokens: List<TokenTree>,
)

internal data class ScannerScalarDescriptor(
    val kind: String,
    val kotlinType: String,
    val defaultExpr: String,
    val arrayType: String?,
    val arrayFactory: String?,
    val sizeAlign: Pair<Int, Int>?,
)

private val SCANNER_SCALAR_DESCRIPTORS_BY_KIND_MEMO =
    RegistryMemo { reg ->
        reg
            .mappings("scannerScalarDescriptors")
            .map { node ->
                val size = node.optionalInt("size")
                val align = node.optionalInt("align")
                ScannerScalarDescriptor(
                    kind = node.string("kind"),
                    kotlinType = node.string("kotlinType"),
                    defaultExpr = node.string("defaultExpr"),
                    arrayType = node.optionalString("arrayType"),
                    arrayFactory = node.optionalString("arrayFactory"),
                    sizeAlign = if (size != null && align != null) size to align else null,
                )
            }.associateBy { it.kind }
    }

internal val SCANNER_SCALAR_DESCRIPTORS_BY_KIND: Map<String, ScannerScalarDescriptor>
    get() = SCANNER_SCALAR_DESCRIPTORS_BY_KIND_MEMO.get()

internal val SCANNER_RUST_TO_SCALAR_KIND: Map<String, String>
    get() = activeRules().map("scannerRustToScalarKind")

internal val SCANNER_C_ALIAS_TO_SCALAR_KIND: Map<String, String>
    get() = activeRules().map("scannerCAliasToScalarKind")

internal fun <K, V> MutableMap<K, V>.putIfMissing(
    key: K,
    value: V,
) {
    if (key !in this) {
        this[key] = value
    }
}

internal fun <V> MutableMap<String, V>.putScopedAndSimpleIfMissing(
    subpkg: String,
    simpleKey: String,
    value: V,
) {
    putIfMissing(simpleKey, value)
    if (subpkg.isNotEmpty()) {
        putIfMissing("$subpkg.$simpleKey", value)
    }
}

internal fun buildCrateRawAbiMetadataFromSources(
    sources: List<Pair<String, String>>,
    rawAbiMode: Boolean = false,
    splitModuleRoots: Boolean = false,
    finalStructs: Boolean = false,
    stripCargoContainerDirs: Boolean = false,
    includeUnsupportedTargets: Boolean = false,
    includeDisabledArchTargets: Boolean = false,
    isLibcCrate: Boolean = false,
): CrateRawAbiMetadata {
    if (sources.isEmpty()) return CrateRawAbiMetadata()

    val prevRawAbi = TranslationSession.rawAbiMode
    val prevFinalStructs = TranslationSession.finalStructs
    val prevRelDir = TranslationSession.currentRelativeSourceDir
    val prevForeignTraits = TranslationSession.foreignTraits
    val prevReturnDispatchedTraits = TranslationSession.returnDispatchedTraits
    val prevCrateInference = TranslationSession.crateInference
    TranslationSession.rawAbiMode = rawAbiMode
    TranslationSession.finalStructs = finalStructs
    return try {
        CrateAbiSessionScanner(
            rawAbiMode = rawAbiMode,
            splitModuleRoots = splitModuleRoots,
            finalStructs = finalStructs,
            stripCargoContainerDirs = stripCargoContainerDirs,
            includeUnsupportedTargets = includeUnsupportedTargets,
            includeDisabledArchTargets = includeDisabledArchTargets,
            isLibcCrate = isLibcCrate,
        ).scan(withLogicalModuleSources(sources, TranslationSession.crateModuleSources))
    } finally {
        TranslationSession.rawAbiMode = prevRawAbi
        TranslationSession.finalStructs = prevFinalStructs
        TranslationSession.currentRelativeSourceDir = prevRelDir
        TranslationSession.foreignTraits = prevForeignTraits
        TranslationSession.returnDispatchedTraits = prevReturnDispatchedTraits
        TranslationSession.crateInference = prevCrateInference
    }
}

private fun withLogicalModuleSources(
    sources: List<Pair<String, String>>,
    moduleSources: Map<String, String>,
): List<Pair<String, String>> {
    val relocated = moduleSources.filter { (module, source) -> module != source }
    if (relocated.isEmpty()) return sources
    val originals = sources.toMap()
    val logicalSources = relocated.mapNotNull { (module, source) -> originals[source]?.let { module to it } }
    val replacedPaths = logicalSources.mapTo(hashSetOf()) { (module, _) -> module }
    val inactivePhysicalPaths =
        replacedPaths.mapNotNullTo(hashSetOf()) { module ->
            relocated[module]?.takeUnless(moduleSources::containsKey)
        }
    return sources.filterNot { (path, _) -> path in replacedPaths || path in inactivePhysicalPaths } + logicalSources
}

/**
 * Shared accumulator base class for crate-level token and header scanning.
 */
internal open class CrateTokenScanSink(
    val rawAbiMode: Boolean,
    val finalStructs: Boolean,
    val splitModuleRoots: Boolean,
    val stripCargoContainerDirs: Boolean = false,
) {
    val subpkgToRawLeaf = linkedMapOf<String, String>()
    val optionFnTypes = linkedSetOf<String>()
    val aliasDefaults = linkedMapOf<String, String>()
    val numericKinds = linkedMapOf<String, String>()
    val pointerAliases = linkedMapOf<String, Pair<Boolean, String>>()
    val aliasLeafTargets = linkedMapOf<String, String>()
    val qualifiedAliasLeafTargets = linkedMapOf<String, Pair<String, String>>()
    val fnTypeSpecs = linkedMapOf<String, RawFnTypeTokenSpec>()
    val structFieldTypes = linkedMapOf<String, String>()
    val structFieldNames = linkedMapOf<String, List<String>>()
    val nullableStructFields = linkedSetOf<String>()
    val symbolSubpackages = linkedMapOf<String, MutableSet<String>>()
    val flattenedInlineModules = linkedMapOf<String, String>()
    val moduleUseAliases = linkedMapOf<String, MutableMap<String, List<String>>>()
    val recordDecls = linkedMapOf<String, RawRecordTokenDecl>()
    val recordDeclsBySimple = linkedMapOf<String, RawRecordTokenDecl>()
    val simpleEnumReprs = linkedMapOf<String, String>()
    val rawFnParamDeclTokens = linkedMapOf<String, MutableList<Triple<String, Boolean, List<List<TokenTree>>>>>()
    val rawFnReturnTypes = linkedMapOf<String, String>()
    val ffiReferencedIdents = linkedSetOf<String>()
    val constLeafTargets = mutableListOf<Triple<String, String, String>>()
    val traitDefaultlessAssocTypes = linkedMapOf<String, List<String>>()
    val traitResultMethods = linkedMapOf<String, List<String>>()
    val fnConstParamNames = linkedMapOf<String, Pair<Int, List<String>>>()
    val fnConstArrayParamBindings = linkedMapOf<String, Map<String, Pair<Int, String>>>()
    val fnGenericLiftingSpecs = linkedMapOf<String, FnGenericLiftingSpec>()
    val enumVariantTypeArity = linkedMapOf<String, Int>()
    val ownerDefaultTypeArgs = linkedMapOf<String, List<String?>>()
    val enumVariantTupleFieldTypes = linkedMapOf<String, List<String>>()
    val ambiguousSimpleEnumVariantTupleFields = hashSetOf<String>()
    val unitEnumVariants = linkedSetOf<String>()
    val transparentNewtypeDecls = mutableListOf<RawTransparentNewtypeDecl>()
    val opaqueExternEnumDecls = mutableListOf<Pair<String, String>>()
    val transparentArrayNewtypes = linkedMapOf<String, String>()
    val selfAliases = linkedSetOf<String>()
    val rawPubUseLeaves = mutableListOf<PendingPubUseLeaf>()
    val rawPubUseGlobs = linkedMapOf<String, MutableList<List<String>>>()

    fun recordEnumVariantTupleFieldTypes(
        subpkg: String,
        ktEnum: String,
        ktVar: String,
        fieldTypes: List<String>,
    ) {
        enumVariantTupleFieldTypes.putIfMissing("$ktEnum.$ktVar", fieldTypes)
        if (subpkg.isNotEmpty()) {
            enumVariantTupleFieldTypes.putIfMissing("$subpkg.$ktEnum.$ktVar", fieldTypes)
        }
        if (ktVar !in ambiguousSimpleEnumVariantTupleFields) {
            val prev = enumVariantTupleFieldTypes[ktVar]
            if (prev == null) {
                enumVariantTupleFieldTypes[ktVar] = fieldTypes
            } else if (prev != fieldTypes) {
                enumVariantTupleFieldTypes.remove(ktVar)
                ambiguousSimpleEnumVariantTupleFields += ktVar
            }
        }
    }

    fun registerSymbol(ktIdent: String, subpkg: String) {
        if (ktIdent.isEmpty() || ktIdent == "_") return
        symbolSubpackages.getOrPut(ktIdent) { linkedSetOf() } += subpkg
    }

    /**
     * Records the default type arguments of the type [ktIdent] declares. One that has none is recorded under its own
     * module too, so it is not given the defaults of a type of the same name in another module.
     */
    fun recordOwnerDefaultTypeArgs(ktIdent: String, subpkg: String, defaults: List<String?>) {
        if (subpkg.isNotEmpty()) ownerDefaultTypeArgs.putIfMissing("$subpkg.$ktIdent", defaults)
        if (defaults.any { it != null }) ownerDefaultTypeArgs.putIfMissing(ktIdent, defaults)
    }

    fun registerFnConstParams(
        subpkg: String,
        key: String,
        valueArity: Int,
        constParams: List<String>,
        arrayBindings: Map<String, Pair<Int, String>> = emptyMap(),
    ) {
        if (constParams.isEmpty()) return
        fnConstParamNames.putScopedAndSimpleIfMissing(subpkg, key, valueArity to constParams)
        if (arrayBindings.isNotEmpty()) {
            fnConstArrayParamBindings.putScopedAndSimpleIfMissing(subpkg, key, arrayBindings)
        }
    }

    fun addScopedOptionFnType(subpkg: String, ktIdent: String) {
        optionFnTypes += ktIdent
        if (subpkg.isNotEmpty()) {
            optionFnTypes += "$subpkg.$ktIdent"
        }
    }

    fun putScopedDefault(subpkg: String, key: String, value: String) {
        aliasDefaults.putScopedAndSimpleIfMissing(subpkg, key, value)
    }

    fun putScopedNumericKind(subpkg: String, key: String, value: String) {
        numericKinds.putScopedAndSimpleIfMissing(subpkg, key, value)
    }

    fun putScopedPointerAlias(subpkg: String, key: String, value: Pair<Boolean, String>) {
        pointerAliases.putScopedAndSimpleIfMissing(subpkg, key, value)
    }

    fun registerFnSig(
        subpkg: String,
        key: String,
        paramTokensList: List<List<TokenTree>>?,
        returnType: String?,
        insideExternBlock: Boolean = false,
    ) {
        if (paramTokensList != null) {
            val entry = Triple(subpkg, insideExternBlock, paramTokensList)
            val arityKey = "$key#${paramTokensList.size}"
            rawFnParamDeclTokens.getOrPut(key) { mutableListOf() } += entry
            rawFnParamDeclTokens.getOrPut(arityKey) { mutableListOf() } += entry
            if (subpkg.isNotEmpty()) {
                rawFnParamDeclTokens.getOrPut("$subpkg.$key") { mutableListOf() } += entry
                rawFnParamDeclTokens.getOrPut("$subpkg.$arityKey") { mutableListOf() } += entry
            }
        }
        if (!returnType.isNullOrEmpty()) {
            recordAgreedReturnType(key, returnType)
            if (subpkg.isNotEmpty()) {
                recordAgreedReturnType("$subpkg.$key", returnType)
            }
        }
    }

    internal fun recordAgreedReturnType(targetKey: String, returnType: String) {
        val prev = rawFnReturnTypes[targetKey]
        rawFnReturnTypes[targetKey] = if (prev == null || prev == returnType) returnType else ""
    }
}

/**
 * Stateful crate-level token and AST metadata scanner over a Rust crate's `.rs` source tree.
 */
private class CrateAbiSessionScanner(
    rawAbiMode: Boolean,
    splitModuleRoots: Boolean,
    finalStructs: Boolean,
    stripCargoContainerDirs: Boolean = false,
    private val includeUnsupportedTargets: Boolean = false,
    private val includeDisabledArchTargets: Boolean = false,
    private val isLibcCrate: Boolean = false,
) : CrateTokenScanSink(rawAbiMode, finalStructs, splitModuleRoots, stripCargoContainerDirs) {
    private val includedSubdirModules = linkedMapOf<String, String>()
    private val rootSelfDirModuleAliases = linkedSetOf<String>()
    private val rootExternalModuleReexports = linkedMapOf<String, String>()
    private val traitSupertraitBindings = linkedMapOf<String, List<Pair<String, Set<String>>>>()
    private val valueParamPackTemplates = linkedMapOf<String, String>()
    private val valueReturnUnpackTemplates = linkedMapOf<String, String>()
    private val fnPtrInvokeTemplates = linkedMapOf<String, String>()
    private val declaredTraitAsts = linkedMapOf<String, Item.Trait>()
    private val declaredTraitSubpkgs = linkedMapOf<String, String>()
    private val selfParameterizedTraits = linkedSetOf<String>()
    private val traitSupertraits = linkedMapOf<String, List<String>>()
    private val overriddenTraitMethods = linkedMapOf<String, MutableSet<String>>()
    private val opaqueFfiHandleStructs = linkedSetOf<String>()
    private val crossFileTraitImpls = linkedMapOf<String, MutableList<CrossFileTraitImplSpec>>()
    private val companionExtensionSubpackages = linkedMapOf<String, MutableList<String>>()
    private val bridgedReceiverExtensions = linkedMapOf<CrossFileTraitImplSpec, MutableSet<String>>()
    private val typeAliasTargetOwners = linkedMapOf<String, String>()
    private val assocProjectingTypeAliases = linkedMapOf<String, String>()
    private val unitStructs = linkedSetOf<String>()
    private val derefTargetSpecs = linkedMapOf<String, CrateDerefTargetSpec>()
    private val fromImplPairs = linkedSetOf<Pair<String, String>>()
    private val nominalCompanionFromPairs = linkedSetOf<Pair<String, String>>()
    private val declaredNominalTypes = linkedSetOf<String>()
    private val declaredUnitVariantOwners = linkedMapOf<String, String>()
    private val concreteScalarTransparentLayoutOwners = linkedSetOf<String>()
    private val pointerTraitConstDelegations = linkedMapOf<String, String>()
    private val instanceMethodKeys = linkedSetOf<String>()
    private val ownerImplementedTraits = linkedMapOf<String, LinkedHashSet<String>>()
    private val nonNominalOnlyTraits = linkedSetOf<String>()
    private val recursiveTupleBoundTraits = linkedSetOf<String>()
    private val ownerAssocTypeTargets = linkedMapOf<String, LinkedHashMap<String, Pair<String, String?>>>()
    private val traitImplAssocTypeTargets = linkedMapOf<String, Pair<String, String?>>()
    private val blanketSelfAssocTraits = linkedSetOf<Pair<String, String>>()
    private val standaloneTraitImplSubpackages = linkedMapOf<Pair<String, String>, String>()
    private val standaloneTraitImplReceiverMethods = linkedSetOf<Triple<String, String, String>>()
    private val companionFnArities = linkedMapOf<String, MutableSet<Int>>()
    private val crateStandaloneTraitFnCandidates = linkedMapOf<String, MutableList<CrateStandaloneTraitFnSpec>>()
    private val methodResultErrorCandidates = linkedMapOf<Pair<String, String>, MutableList<List<String>>>()
    private val implementedFunctions = hashMapOf<String, String>()
    private val standaloneStaticTraitMethods = linkedMapOf<Pair<String, String>, MutableList<CrateStandaloneStaticTraitMethod>>()
    private val inherentStaticMethods = linkedSetOf<Pair<String, String>>()
    private val seenStandaloneFromKeys = linkedSetOf<Pair<String, String>>()
    private data class PendingAssocTypeEntry(
        val traitKt: String,
        val selfKeys: List<String>,
        val scopedKey: String?,
        val assocKt: String,
        val synTy: SynType,
        val curSubpkg: String,
        val implTpNames: Set<String>,
    )
    private val pendingAssocTypeEntries = mutableListOf<PendingAssocTypeEntry>()
    private val crateTopFnAstCandidates = linkedMapOf<String, MutableList<Item.Fn>>()
    private val borrowedSliceMethods = linkedMapOf<String, MutableList<BorrowedSliceMethodSpec>>()
    private val projectedTypeAliasCandidates = linkedMapOf<String, MutableList<ProjectedTypeAliasSpec>>()
    private val crateImplMethodAstCandidates = linkedMapOf<Pair<String, String>, MutableList<Triple<Signature, Block, Generics>>>()
    private val crateImplMethodOverloadCandidates =
        linkedMapOf<Pair<String, String>, MutableList<Pair<SynType, Triple<Signature, Block, Generics>>>>()
    private val crateStructGenericsCandidates = linkedMapOf<String, MutableList<Generics>>()
    private val crateStructItemCandidates = linkedMapOf<String, MutableList<Item.Struct>>()
    private val crateTypeAliasCandidates = linkedMapOf<String, MutableList<Item.ItemType>>()
    private val crateModuleFnCandidates = linkedMapOf<String, MutableList<Item.Fn>>()
    private val crateTypeNames = linkedSetOf<String>()
    private val crateStructFieldSynTypesCandidates = linkedMapOf<Pair<String, String>, MutableList<SynType>>()
    private val crateWritableByteSliceExtMethodSubpkgs = linkedMapOf<String, String>()
    private val crateTraitImplAstsByOwnerKt = linkedMapOf<String, MutableList<Item.Impl>>()
    private val crateBlanketTraitConsts = mutableListOf<Pair<String, BlanketTraitConstSpec>>()
    private val crateBlanketTraitDefaultFns = mutableListOf<BlanketTraitDefaultFnSpec>()
    private val nonBlanketTraitImplNames = linkedSetOf<String>()

    private val cfgProfile = TranslationSession.cfgTargetProfile
    private val skipCfgTestMods = "test" in cfgProfile.disabledCfgFlags || "test" !in cfgProfile.enabledCfgFlags
    private val ptrWidth = cfgProfile.pointerWidth
    private val isWindows =
        cfgProfile.targetOs == "windows" ||
            cfgProfile.targetFamilies?.contains("windows") == true

    fun scan(sources: List<Pair<String, String>>): CrateRawAbiMetadata {
        val rawNormalizedSources =
            sources
                .map { (rel, txt) -> rel.replace('\\', '/').trimStart('/') to txt }
                .filterNot { (rel, _) -> !includeUnsupportedTargets && isUnsupportedTargetRustRelPath(rel, cfgProfile) }
        val skipCfgTest = "test" in cfgProfile.disabledCfgFlags || "test" !in cfgProfile.enabledCfgFlags
        val disabledModulePrefixes =
            collectCfgDisabledChildModuleRelPrefixes(
                sourcesByRelPath = rawNormalizedSources.toMap(),
                cfgProfile = cfgProfile,
                skipCfgTest = skipCfgTest,
            )
        val effectiveDisabledPrefixes =
            disabledModulePrefixes.filterNotTo(linkedSetOf()) { prefix ->
                (includeUnsupportedTargets && isUnsupportedTargetRustRelPath(prefix, cfgProfile)) ||
                    (includeDisabledArchTargets && isDisabledPointerWidthOrArchRelPath(prefix, cfgProfile))
            }
        val normalizedSources =
            if (effectiveDisabledPrefixes.isEmpty()) {
                rawNormalizedSources
            } else {
                rawNormalizedSources.filterNot { (rel, _) ->
                    rel !in TranslationSession.addedCrateSources && isRelPathUnderDisabledModulePrefix(rel, effectiveDisabledPrefixes)
                }
            }
        val byRelPath = normalizedSources.toMap()
        TranslationSession.foreignTraits = ForeignTraitInstances(normalizedSources, rawNormalizedSources)
        val expandedCrate = ExpandedCrate(rawNormalizedSources, TranslationSession.addedCrateSources.keys)
        TranslationSession.returnDispatchedTraits = ReturnDispatchedTraits(expandedCrate)
        TranslationSession.crateInference = CrateInference(expandedCrate)
        val sharedInlineRelFiles = discoverSharedInlineModuleRelFiles(byRelPath)
        val rootFile = (byRelPath["lib.rs"] ?: byRelPath["main.rs"])?.let(::recognizeRustOrNull)?.file

        byRelPath["lib.rs"]?.let { libText -> scanRootLib(libText, rootFile, byRelPath) }
        scanAllModuleTokenStreams(normalizedSources, sharedInlineRelFiles)
        propagateAliasesAndStructFields()
        if (rawAbiMode) {
            populateRawAbiPackTemplates()
        }
        val fnParamNumericKinds = resolveAgreedFnParamNumericKinds()
        val fnParamPointerKinds = resolveAgreedFnParamPointerKinds()
        val fnParamSimpleTypes = resolveAgreedFnParamSimpleTypes()
        populateSamDefaultsAndInvokeTemplates()
        collectExpandedTraitsAndClosure(normalizedSources, sharedInlineRelFiles)
        val resolvedTransparentNewtypes = resolveTransparentNewtypes()
        val resolvedFnPtrTypeAliases =
            buildSet {
                for (spec in fnTypeSpecs.values) {
                    if (!spec.isOptionWrapped) {
                        add(spec.aliasKtName)
                        if (spec.subpkg.isNotEmpty()) {
                            add("${spec.subpkg}.${spec.aliasKtName}")
                        }
                    }
                }
            }

        val traitRegistryKey =
            if (declaredTraitAsts.isNotEmpty()) {
                val sortedTraits = declaredTraitAsts.keys.sorted().joinToString(",")
                val key = "crate:${normalizedSources.size}:$sortedTraits:$cfgProfile"
                CrateTraitAstRegistry.register(key, declaredTraitAsts)
                key
            } else {
                null
            }

        val uniqueTopFns = crateTopFnAstCandidates.mapNotNull { (k, v) -> v.singleOrNull()?.let { k to it } }.toMap()
        val uniqueImplMethods = crateImplMethodAstCandidates.mapNotNull { (k, v) -> v.singleOrNull()?.let { k to it } }.toMap()
        val uniqueStandaloneTraitFns = crateStandaloneTraitFnCandidates.mapNotNull { (k, v) -> v.singleOrNull()?.let { k to it } }.toMap()
        val scopedStandaloneFromFns =
            crateStandaloneTraitFnCandidates.flatMap { (name, specs) ->
                specs.filter { it.sig.cleanFnName() == "from" && it.sig.inputs.size == 1 }.map { name to it }
            }
        val methodResultErrorPaths = methodResultErrorCandidates.mapNotNull { (key, paths) -> paths.singleOrNull()?.let { key to it } }.toMap()
        val projectedTypeAliases = projectedTypeAliasCandidates.mapNotNull { (k, v) -> v.singleOrNull()?.let { k to it } }.toMap()
        val pureBlanketTraitConsts = crateBlanketTraitConsts.filter { (_, spec) -> spec.traitKt !in nonBlanketTraitImplNames }
        val uniqueStructItems = crateStructItemCandidates.mapNotNull { (k, v) -> v.singleOrNull()?.let { k to it } }.toMap()
        val uniqueTypeAliases = crateTypeAliasCandidates.mapNotNull { (k, v) -> v.singleOrNull()?.let { k to it } }.toMap()
        val uniqueModuleFns = crateModuleFnCandidates.mapNotNull { (k, v) -> v.singleOrNull()?.let { k to it } }.toMap()
        val fnAstRegistryKey =
            if (uniqueStructItems.isNotEmpty() || crateTypeNames.isNotEmpty() || uniqueModuleFns.isNotEmpty() ||
                uniqueTopFns.isNotEmpty() ||
                uniqueImplMethods.isNotEmpty() ||
                pureBlanketTraitConsts.isNotEmpty() ||
                crateBlanketTraitDefaultFns.isNotEmpty() ||
                uniqueStandaloneTraitFns.isNotEmpty() ||
                projectedTypeAliases.isNotEmpty() || borrowedSliceMethods.isNotEmpty() ||
                scopedStandaloneFromFns.isNotEmpty() || methodResultErrorPaths.isNotEmpty() ||
                standaloneStaticTraitMethods.isNotEmpty() || inherentStaticMethods.isNotEmpty()
            ) {
                val fnKeyNames =
                    (
                        uniqueStructItems.map { (name, item) -> "struct:$name:${item.toTokenStream()}" } +
                            uniqueTypeAliases.map { (name, item) -> "alias:$name:${item.ty.toTokenStream()}" } +
                            uniqueModuleFns.map { (name, item) -> "module:$name:${item.sig.toTokenStream()}" } +
                            crateTypeNames.map { "type:$it" } +
                            uniqueTopFns.keys +
                            uniqueImplMethods.keys.map { "${it.first}.${it.second}" } +
                            pureBlanketTraitConsts.map { "${it.first}:${it.second.helperFnName}" } +
                            crateBlanketTraitDefaultFns.map { "${it.sourceSubpkg.orEmpty()}:${it.helperFnName}#${it.valueArity}" } +
                            uniqueStandaloneTraitFns.keys.map { "standalone:$it" } +
                            scopedStandaloneFromFns.map { (name, spec) ->
                                "from:${spec.sourceSubpkg}:$name:${spec.nominalFromEndpoints}:${spec.sig.toTokenStream()}"
                            } +
                            methodResultErrorPaths.map { (key, path) -> "result:${key.first}:${key.second}:${path.joinToString("::")}" } +
                            standaloneStaticTraitMethods.map { (key, methods) -> "staticTrait:${key.first}:${key.second}:$methods" } +
                            inherentStaticMethods.map { (owner, name) -> "inherentStatic:$owner:$name" } +
                            projectedTypeAliases.map { (name, spec) -> "$name:${spec.projection.toTokenStream()}" } +
                            borrowedSliceMethods.flatMap { (name, methods) ->
                                methods.map { "slice:$name:${it.subpackage}:${it.elementType.toTokenStream()}:${it.replacesReceiver}" }
                            }
                    ).sorted()
                        .joinToString(",")
                val key = "crate-fns:${normalizedSources.size}:$fnKeyNames:$cfgProfile:${traitRegistryKey.orEmpty()}"
                CrateFnAstRegistry.register(
                    key,
                    CrateFnAstSnapshot(
                        uniqueTopFns,
                        uniqueImplMethods,
                        crateImplMethodOverloadCandidates.mapValues { it.value.toList() },
                        pureBlanketTraitConsts,
                        crateBlanketTraitDefaultFns.toList(),
                        uniqueStandaloneTraitFns,
                        projectedTypeAliases,
                        borrowedSliceMethods,
                        scopedStandaloneFromFns,
                        methodResultErrorPaths,
                        standaloneStaticTraitMethods,
                        inherentStaticMethods,
                        crateStructGenericsCandidates.mapNotNull { (k, v) -> v.singleOrNull()?.let { k to it } }.toMap(),
                        crateTraitImplAstsByOwnerKt.mapValues { (_, list) -> list.toList() },
                        crateStructFieldSynTypesCandidates.mapNotNull { (k, v) -> v.singleOrNull()?.let { k to it } }.toMap(),
                        crateWritableByteSliceExtMethodSubpkgs.toMap(),
                        structItemsByKtName = uniqueStructItems,
                        arrayTypes = CrateArrayTypes(normalizedSources),
                        typeAliasesByKtName = uniqueTypeAliases,
                        typeNames = crateTypeNames.toSet(),
                        moduleFnsByName = uniqueModuleFns,
                        implementedFunctions = implementedFunctions.toMap(),
                    ),
                )
                key
            } else {
                null
            }

        val pubUseReexportsOut = linkedMapOf<String, List<String>>()
        val externallyVisibleUseReexports = linkedMapOf<String, List<String>>()
        for (pending in rawPubUseLeaves) {
            val ktCandidates =
                listOf(
                    rustTypeIdentToKotlin(pending.exportedRawName),
                    rustFunctionIdentToKotlin(pending.exportedRawName),
                    rustValueIdentToKotlin(pending.exportedRawName),
                    rustConstIdentToKotlin(pending.exportedRawName),
                )
            val isLocallyDeclared = ktCandidates.any { pending.subpkg in symbolSubpackages[it].orEmpty() }
            if (isLocallyDeclared) continue
            val selfChildTarget = listOf("crate") + pending.rawModSegs + pending.exportedRawName
            if (pending.exportedRawName in pending.localChildMods && pending.targetSegs == selfChildTarget) continue
            val normalizedTarget =
                if (pending.targetSegs.size == 1) {
                    val onlyRaw = pending.targetSegs[0]
                    val targetKtCands =
                        listOf(
                            rustTypeIdentToKotlin(onlyRaw),
                            rustFunctionIdentToKotlin(onlyRaw),
                            rustValueIdentToKotlin(onlyRaw),
                            rustConstIdentToKotlin(onlyRaw),
                        )
                    if (targetKtCands.any { pending.subpkg in symbolSubpackages[it].orEmpty() }) {
                        listOf("crate") + pending.rawModSegs + onlyRaw
                    } else {
                        pending.targetSegs
                    }
                } else {
                    pending.targetSegs
                }
            val key = if (pending.subpkg.isEmpty()) pending.exportedRawName else "${pending.subpkg}.${pending.exportedRawName}"
            if (key !in pubUseReexportsOut) {
                pubUseReexportsOut[key] = normalizedTarget
                if (pending.isExternallyVisible) externallyVisibleUseReexports[key] = normalizedTarget
            }
        }
        val pubUseGlobsOut = rawPubUseGlobs.mapValues { (_, prefixes) -> prefixes.distinct() }
        val declaredTraitSimpleNamesForPromoted = declaredTraitAsts.keys.mapTo(hashSetOf()) { it.substringAfterLast('.') }
        fun scannerTraitHasTransitiveSupertrait(candidateKt: String, targetSuperKt: String): Boolean {
            if (candidateKt == targetSuperKt) return false
            val visited = hashSetOf<String>()
            val queue = ArrayDeque<String>()
            queue.addLast(candidateKt)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                if (!visited.add(cur)) continue
                for (sup in traitSupertraits[cur].orEmpty()) {
                    if (sup == targetSuperKt) return true
                    queue.addLast(sup)
                }
            }
            return false
        }
        for ((traitKey, traitAst) in declaredTraitAsts) {
            if ('.' in traitKey) continue
            val traitSubpkg = declaredTraitSubpkgs[traitKey] ?: continue
            val assocs = traitDefaultlessAssocTypes[traitKey].orEmpty()
            if (assocs.isEmpty() || !traitAst.generics.params.isEmpty()) continue
            val superNames = traitSupertraits[traitKey].orEmpty().toSet()
            val overriddenRawMethods = overriddenTraitMethods[traitKey].orEmpty()
            for (tItem in traitAst.items) {
                if (tItem !is TraitItem.Fn || traitItemHasDocOnlyCfg(tItem)) continue
                if (traitDefaultFnNeedsAssocPromotion(
                        tItem = tItem,
                        traitName = traitKey,
                        assocTypeNames = assocs,
                        declaredSuperTraitNames = superNames,
                        overriddenRawMethods = overriddenRawMethods,
                        isSubtraitOfCurrentTrait = { cand -> scannerTraitHasTransitiveSupertrait(cand, traitKey) },
                        isImplicitTraitPath = { path ->
                            val bKt = path.lastKotlinTypeName()
                            bKt != null && bKt in RUST_STD_IMPLICIT_SUPERTRAITS && bKt !in declaredTraitSimpleNamesForPromoted
                        },
                    )
                ) {
                    val ktFn = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
                    companionExtensionSubpackages.getOrPut("$traitKey.$ktFn") { mutableListOf() }.let { list ->
                        if (traitSubpkg !in list) list += traitSubpkg
                    }
                    instanceMethodKeys += "$traitKey.$ktFn"
                }
            }
        }

        return CrateRawAbiMetadata(
            selfCrateAliases = selfAliases,
            includedSubdirModuleMap = includedSubdirModules,
            rootSelfDirModuleAliases = rootSelfDirModuleAliases,
            rootExternalModuleReexports = rootExternalModuleReexports,
            typeAliasDefaults = aliasDefaults,
            optionFnTypes = optionFnTypes,
            numericTypeKinds = numericKinds,
            pointerTypeAliases = pointerAliases.mapValues { (_, spec) -> "${if (spec.first) "mut" else "const"}:${spec.second}" },
            structFieldTypes = structFieldTypes,
            nullableStructFields = nullableStructFields,
            fnReturnTypes = rawFnReturnTypes.filterValues { it.isNotEmpty() },
            symbolSubpackages = symbolSubpackages.mapValues { it.value.toList() },
            subpackageRawLeafNames = subpkgToRawLeaf,
            flattenedInlineModules = flattenedInlineModules,
            foreignTraits = TranslationSession.foreignTraits,
            returnDispatchedTraits = TranslationSession.returnDispatchedTraits,
            crateInference = TranslationSession.crateInference,
            moduleUseAliases = moduleUseAliases,
            valueParamPackTemplates = valueParamPackTemplates,
            valueReturnUnpackTemplates = valueReturnUnpackTemplates,
            fnPtrInvokeTemplates = fnPtrInvokeTemplates,
            fnParamNumericKinds = fnParamNumericKinds,
            fnParamPointerKinds = fnParamPointerKinds,
            fnParamSimpleTypes = fnParamSimpleTypes,
            sharedInlineModuleRelFiles = sharedInlineRelFiles,
            traitDefaultlessAssocTypes = traitDefaultlessAssocTypes,
            traitResultMethods = traitResultMethods,
            selfParameterizedTraits = selfParameterizedTraits,
            traitSupertraits = traitSupertraits,
            overriddenTraitMethods = overriddenTraitMethods.mapValues { (_, s) -> s.toSet() },
            traitAstRegistryKey = traitRegistryKey,
            fnConstParamNames = fnConstParamNames,
            fnConstArrayParamBindings = fnConstArrayParamBindings,
            enumVariantTypeArity = enumVariantTypeArity,
            enumVariantTupleFieldTypes = enumVariantTupleFieldTypes,
            unitEnumVariants = unitEnumVariants,
            simpleEnumReprs = simpleEnumReprs,
            transparentNewtypes = resolvedTransparentNewtypes,
            transparentArrayNewtypes = transparentArrayNewtypes,
            opaqueFfiHandleStructs = opaqueFfiHandleStructs,
            fnPtrTypeAliases = resolvedFnPtrTypeAliases,
            fnGenericLiftingSpecs = fnGenericLiftingSpecs,
            crossFileTraitImpls = crossFileTraitImpls,
            pubUseReexports = pubUseReexportsOut,
            externallyVisibleUseReexports = externallyVisibleUseReexports,
            pubUseGlobs = pubUseGlobsOut,
            companionExtensionSubpackages = companionExtensionSubpackages,
            derefTargetSpecs = derefTargetSpecs,
            fromImplPairs = fromImplPairs,
            nominalCompanionFromPairs = nominalCompanionFromPairs,
            declaredNominalTypes = declaredNominalTypes,
            declaredUnitVariantOwners = declaredUnitVariantOwners,
            concreteScalarTransparentLayoutOwners = concreteScalarTransparentLayoutOwners,
            pointerTraitConstDelegations = pointerTraitConstDelegations,
            instanceMethodKeys = instanceMethodKeys,
            ownerImplementedTraits = ownerImplementedTraits.mapValues { (_, traits) -> traits.toList() },
            nonNominalOnlyTraits = nonNominalOnlyTraits,
            ownerAssocTypeTargets = ownerAssocTypeTargets.mapValues { (_, m) -> m.toMap() },
            traitImplAssocTypeTargets = traitImplAssocTypeTargets.toMap(),
            blanketSelfAssocTraits = blanketSelfAssocTraits.toSet(),
            standaloneTraitImplSubpackages = standaloneTraitImplSubpackages.toMap(),
            standaloneTraitImplReceiverMethods = standaloneTraitImplReceiverMethods.toSet(),
            structFieldNames = structFieldNames,
            companionFnArities = companionFnArities.mapValues { (_, s) -> s.toSet() },
            fnAstRegistryKey = fnAstRegistryKey,
            rustPreludePath = rootFile?.rustPreludePath(),
            bridgedReceiverExtensions = bridgedReceiverExtensions.mapValues { (_, methods) -> methods.toSet() },
            typeAliasTargetOwners = typeAliasTargetOwners.toMap(),
            assocProjectingTypeAliases = assocProjectingTypeAliases.toMap(),
            unitStructs = unitStructs.toSet(),
            ownerDefaultTypeArgs = ownerDefaultTypeArgs.toMap(),
        )
    }

    private fun resolveRelativeTokenSubpkg(
        baseSubpkg: String,
        prefixSegments: List<String>,
    ): String {
        val segs = if (baseSubpkg.isEmpty()) mutableListOf() else baseSubpkg.split('.').toMutableList()
        for (raw in prefixSegments) {
            when (raw) {
                "crate" -> segs.clear()
                "self" -> {}
                "super" -> if (segs.isNotEmpty()) segs.removeLast()
                else -> {
                    val ktSeg = rustModuleIdentToKotlin(raw.replace('-', '_'))
                    if (ktSeg.isNotEmpty()) segs += ktSeg
                }
            }
        }
        return segs.joinToString(".")
    }

    /** The Kotlin primitive array a field's type is, written as `[u8; N]` or through an alias of one. */
    private fun primitiveArrayTypeOfField(fieldType: RustTypeSliceInspector, subpkg: String): String? {
        val direct =
            if (fieldType.size == 1 && fieldType.groupAt(0, Delimiter.Bracket) != null) {
                // The element may be an alias of a primitive, as ring's `[Limb; 2]` is.
                fieldType.mapFieldTypeQuick(rawAbiMode = true, numericKinds = numericKinds, subpkg = subpkg)
            } else {
                null
            }
        val throughAlias =
            fieldType.simplePathLeafIdent()?.let { leaf ->
                val aliasKt = KotlinNamingPolicy.Default.toTypeIdentifier(leaf, allowRawAbi = rawAbiMode)
                val rawDef = aliasDefaults["$subpkg.$aliasKt"] ?: aliasDefaults[aliasKt]
                when {
                    rawDef == null -> null
                    rawDef.startsWith("RustArray.zeroed(") ->
                        rawDef
                            .substringAfter("PrimitiveLayouts.", "")
                            .substringBefore(")")
                            .takeIf { it.isNotEmpty() }
                            ?.let { "RUST_ARRAY:$it" }
                    else -> rawDef.substringBefore('(')
                }
            }
        return (direct ?: throughAlias)?.takeIf { it in PRIMITIVE_ARRAY_TYPES || it.startsWith("RUST_ARRAY:") }
    }

    private fun resolveTransparentNewtypes(): Map<String, String> {
        val out = linkedMapOf<String, String>()
        for (decl in transparentNewtypeDecls) {
            val fSlice = RustTypeSliceInspector(decl.typeTokens)
            val headIdents = fSlice.extractLeadingPathIdents(0).first
            val specStr =
                when {
                    headIdents.lastOrNull() == "NonNull" -> "${decl.fieldKtName}:OPAQUE_PTR:NON_NULL_PTR"
                    fSlice.punctCharAt(0) == '*' ->
                        "${decl.fieldKtName}:OPAQUE_PTR:${if (fSlice.identAt(1) == "mut") "MUT_PTR" else "CONST_PTR"}"
                    else -> {
                        val leaf = fSlice.simplePathLeafIdent()
                        val ktLeaf = leaf?.let { KotlinNamingPolicy.Default.toTypeIdentifier(it, allowRawAbi = rawAbiMode) }
                        val targetSubpkg =
                            if (headIdents.size > 1) {
                                resolveRelativeTokenSubpkg(decl.subpkg, headIdents.dropLast(1))
                            } else {
                                null
                            }
                        val ptrAlias =
                            ktLeaf?.let { k ->
                                val targetAlias =
                                    if (targetSubpkg != null) {
                                        if (targetSubpkg.isEmpty()) pointerAliases[k] else pointerAliases["$targetSubpkg.$k"]
                                    } else {
                                        null
                                    }
                                targetAlias ?: if (decl.subpkg.isNotEmpty()) pointerAliases["${decl.subpkg}.$k"] ?: pointerAliases[k] else pointerAliases[k]
                            }
                        if (ptrAlias != null) {
                            "${decl.fieldKtName}:OPAQUE_PTR:${if (ptrAlias.first) "MUT_PTR" else "CONST_PTR"}"
                        } else {
                            when (val kind = resolveTokenTypeScalarKind(decl.typeTokens, decl.subpkg)) {
                                "BOOL" -> "${decl.fieldKtName}:BOOL:DIRECT_CTOR"
                                "I8", "U8", "I16", "U16", "I32", "U32", "I64", "U64", "ISIZE", "USIZE", "F32", "F64" ->
                                    "${decl.fieldKtName}:$kind:DIRECT_CTOR"
                                in C_KIND_NAMES -> "${decl.fieldKtName}:$kind:DIRECT_CTOR"
                                else -> {
                                    // A newtype over a fixed array has no scalar to cross as; taken by reference
                                    // it is the array, which the boundary copies through native memory.
                                    primitiveArrayTypeOfField(fSlice, decl.subpkg)?.let { arrayKt ->
                                        transparentArrayNewtypes.putScopedAndSimpleIfMissing(decl.subpkg, decl.ktName, "${decl.fieldKtName}:$arrayKt")
                                    }
                                    null
                                }
                            }
                        }
                    }
                }
            if (specStr != null) {
                out.putScopedAndSimpleIfMissing(decl.subpkg, decl.ktName, specStr)
            }
        }
        for ((subpkg, ktName) in opaqueExternEnumDecls) {
            out.putScopedAndSimpleIfMissing(subpkg, ktName, "handle:OPAQUE_PTR:HANDLE_LONG")
        }
        // An alias crosses the C boundary as the type it names does: one of core's NonZero integers as the
        // integer it holds, a transparent newtype as its field.
        fun specOfAliased(aliasKt: String): String? {
            var cur = aliasKt
            repeat(8) {
                val leaf = aliasLeafTargets[cur] ?: return null
                val leafKt = KotlinNamingPolicy.Default.toTypeIdentifier(leaf, allowRawAbi = rawAbiMode)
                if (leafKt in CORE_NON_ZERO_INTEGER_VALUE_KINDS && symbolSubpackages[leafKt].isNullOrEmpty()) {
                    return "get():$leafKt:$NON_ZERO_WRAP_KIND"
                }
                out[leafKt]?.let { existingSpec -> return existingSpec }
                if (leafKt == cur) return null
                cur = leafKt
            }
            return null
        }
        for ((scopedKey, subpkgAndLeaf) in qualifiedAliasLeafTargets) {
            val simpleKt = scopedKey.substringAfterLast('.')
            specOfAliased(simpleKt)?.let { out.putScopedAndSimpleIfMissing(subpkgAndLeaf.first, simpleKt, it) }
        }
        for (aliasKt in aliasLeafTargets.keys.toList()) {
            specOfAliased(aliasKt)?.let { out.putIfMissing(aliasKt, it) }
        }
        return out
    }

    private fun computeSubpkgAndRecordAncestors(relFile: String, sharedInlineRelFiles: Set<String>): Pair<String, String?> {
        val rawRelDir = relFile.substringBeforeLast('/', missingDelimiterValue = "")
        val relDir =
            if (stripCargoContainerDirs) {
                stripCargoContainerSegmentFromRelDir(rawRelDir)
            } else {
                rawRelDir
            }
        val fileName = relFile.substringAfterLast('/')
        val stem = fileName.removeSuffix(".rs").removeSuffix(".RS")
        val rawDirParts = relDir.split('/').filter { it.isNotEmpty() }
        val ktDirSegs = mutableListOf<String>()
        for (rawSeg in rawDirParts) {
            val ktSeg = rustModuleIdentToKotlin(rawSeg.replace('-', '_'))
            if (ktSeg.isNotEmpty()) {
                ktDirSegs += ktSeg
                subpkgToRawLeaf.putIfMissing(ktDirSegs.joinToString("."), rawSeg)
            }
        }
        if (splitModuleRoots && !isRustModuleRootFileName(fileName) && relFile !in sharedInlineRelFiles) {
            val ktStem = rustModuleIdentToKotlin(stem.replace('-', '_'))
            if (ktStem.isNotEmpty()) {
                ktDirSegs += ktStem
                subpkgToRawLeaf.putIfMissing(ktDirSegs.joinToString("."), stem)
            }
        }
        return ktDirSegs.joinToString(".") to relDir.ifEmpty { null }
    }

    private fun scanRootLib(libText: String, rootFile: File?, byRelPath: Map<String, String>) {
        val libTokens = lexScannerTokens(libText)
        val includedSubdirs = mutableListOf<String>()
        scanRootLibDirectives(libTokens, selfAliases, includedSubdirs)
        for (subdir in includedSubdirs) {
            val subModText = byRelPath["$subdir/mod.rs"] ?: continue
            for (modIdent in extractPubModIdentsFromTokens(lexScannerTokens(subModText))) {
                includedSubdirModules[modIdent] = subdir
            }
        }
        if (rootFile == null) return
        scanRootAliasesAndExternalReexports(
            rootFile = rootFile,
            byRelPath = byRelPath,
            selfAliases = selfAliases,
            includedSubdirModules = includedSubdirModules,
            rootSelfDirModuleAliasesOut = rootSelfDirModuleAliases,
            rootExternalModuleReexportsOut = rootExternalModuleReexports,
        )
    }

    private fun scanAllModuleTokenStreams(
        normalizedSources: List<Pair<String, String>>,
        sharedInlineRelFiles: Set<String>,
    ) {
        val lexedFiles =
            normalizedSources.mapNotNull { (relFile, text) ->
                val tokens = lexScannerTokens(text)
                if (tokens.isEmpty()) null else Triple(relFile, text, tokens)
            }
        val crateMacroDefs = LinkedHashMap<String, MacroRulesDef>()
        for ((_, text, tokens) in lexedFiles) {
            if ("macro_rules" in text) {
                collectMacroRulesFromTokenTrees(tokens, crateMacroDefs)
            }
        }
        val externBlockMacroNames = collectExternBlockMacroNames(crateMacroDefs)
        val moduleScanner = ModuleTokenTreeScanner(this, externBlockMacroNames)
        for ((relFile, text, tokens) in lexedFiles) {
            val (subpkg, relDir) = computeSubpkgAndRecordAncestors(relFile, sharedInlineRelFiles)
            TranslationSession.currentRelativeSourceDir = relDir
            val topLevelSplitInlineMods =
                if (splitModuleRoots && "mod" in text && "{" in text) {
                    val rec = recognizeRustOrNull(text)
                    val mods = rec?.let { selectSplitCandidateInlineModsForFile(it.file) }.orEmpty()
                    mods.mapTo(linkedSetOf()) { it.ident.cleanIdent() }
                } else {
                    emptySet()
                }
            val fileName = relFile.substringAfterLast('/')
            val stem = fileName.removeSuffix(".rs").removeSuffix(".RS")
            val rawDirParts = relDir?.split('/')?.filter { it.isNotEmpty() }.orEmpty()
            val rawModSegs =
                if (splitModuleRoots && !isRustModuleRootFileName(fileName) && relFile !in sharedInlineRelFiles) {
                    rawDirParts + stem
                } else {
                    rawDirParts
                }
            moduleScanner.scan(
                trees = tokens,
                subpkg = subpkg,
                topLevelSplitInlineMods = topLevelSplitInlineMods,
                rawModSegs = rawModSegs,
            )
        }
    }

    private fun collectExternBlockMacroNames(macroDefs: Map<String, MacroRulesDef>): Set<String> {
        if (macroDefs.isEmpty()) return emptySet()
        fun hasExternBlock(trees: List<TokenTree>): Boolean {
            for (idx in trees.indices) {
                val tt = trees[idx]
                if (tt is TokenTree.Ident && tt.toString().removePrefix("r#") == "extern") {
                    val next = trees.getOrNull(idx + 1)
                    if (next is TokenTree.Literal || (next is TokenTree.Group && next.value.delimiter() == Delimiter.Brace)) {
                        return true
                    }
                }
                if (tt is TokenTree.Group && hasExternBlock(tt.value.stream().toList())) {
                    return true
                }
            }
            return false
        }
        fun invokesAny(trees: List<TokenTree>, targets: Set<String>): Boolean {
            for (idx in trees.indices) {
                val tt = trees[idx]
                if (tt is TokenTree.Ident && tt.toString().removePrefix("r#") in targets) {
                    val next = trees.getOrNull(idx + 1)
                    if (next is TokenTree.Punct && next.value.asChar() == '!') return true
                }
                if (tt is TokenTree.Group && invokesAny(tt.value.stream().toList(), targets)) return true
            }
            return false
        }
        val result = linkedSetOf<String>()
        for ((name, def) in macroDefs) {
            if (def.branches.any { hasExternBlock(it.bodyTokens.toList()) }) {
                result += name
            }
        }
        var changed = result.isNotEmpty()
        while (changed) {
            changed = false
            for ((name, def) in macroDefs) {
                if (name !in result && def.branches.any { invokesAny(it.bodyTokens.toList(), result) }) {
                    result += name
                    changed = true
                }
            }
        }
        return result
    }

    private fun classifyBuiltinLeaf(leaf: String, ownerKtName: String): Pair<String?, String?> =
        when (leaf) {
            "isize" -> ISIZE_ZERO
            "usize" -> USIZE_ZERO
            "bool" -> "false" to null
            "()" -> "Unit" to null
            else -> {
                if (isCPointerWidthSignedTypeName(leaf)) return ISIZE_ZERO
                if (isCPointerWidthUnsignedTypeName(leaf)) return USIZE_ZERO
                val kind = SCANNER_RUST_TO_SCALAR_KIND[leaf] ?: cAliasKind(leaf)
                val desc = kind?.let(SCANNER_SCALAR_DESCRIPTORS_BY_KIND::get)
                if (desc != null) desc.defaultExpr to desc.kind else null to null
            }
        }

    /** The kind of C's number type [leaf]. Where the crate has an alias of its own by that name, it is what Rust has for it, except in `libc` which re-exports `rust-lang-kotlin` C primitive value classes. */
    private fun cAliasKind(leaf: String): String? {
        val kind = SCANNER_C_ALIAS_TO_SCALAR_KIND[leaf] ?: return null
        if (isLibcCrate && !rawAbiMode) return kind
        val name = KotlinNamingPolicy.Default.toTypeIdentifier(leaf, allowRawAbi = rawAbiMode)
        return if (name in aliasLeafTargets) kindInRust(kind) else kind
    }

    private fun resolveSimpleAlias(ktName: String, depth: Int = 0): Pair<String?, String?> {
        if (ktName in aliasDefaults) return aliasDefaults[ktName] to numericKinds[ktName]
        if (depth >= 8) return null to null
        if (isLibcCrate && !rawAbiMode) {
            val cNum = cNumberNamed(ktName)?.takeIf { it.kotlinName == ktName }
            val desc = cNum?.let { SCANNER_SCALAR_DESCRIPTORS_BY_KIND[it.kind.name] }
            if (desc != null) {
                aliasDefaults[ktName] = desc.defaultExpr
                numericKinds[ktName] = desc.kind
                return desc.defaultExpr to desc.kind
            }
        }
        val leaf = aliasLeafTargets[ktName] ?: return null to null
        val (builtinDef, builtinKind) = classifyBuiltinLeaf(leaf, ktName)
        if (builtinDef != null) {
            aliasDefaults[ktName] = builtinDef
            if (builtinKind != null) numericKinds[ktName] = builtinKind
            return builtinDef to builtinKind
        }
        val targetKt = KotlinNamingPolicy.Default.toTypeIdentifier(leaf, allowRawAbi = rawAbiMode)
        if (targetKt == ktName) return null to null
        if (targetKt in optionFnTypes) {
            optionFnTypes += ktName
            aliasDefaults[ktName] = "null"
            return "null" to null
        }
        val (transDef, transKind) = resolveSimpleAlias(targetKt, depth + 1)
        if (transDef != null) {
            aliasDefaults[ktName] = transDef
            if (transKind != null) numericKinds[ktName] = transKind
            if (targetKt in optionFnTypes) optionFnTypes += ktName
            pointerAliases[targetKt]?.let { pointerAliases[ktName] = it }
            return transDef to transKind
        }
        return null to null
    }

    private fun assignQualifiedAliasEntry(targetMap: MutableMap<String, String>, subpkg: String, simpleKt: String, value: String) {
        targetMap.putScopedAndSimpleIfMissing(subpkg, simpleKt, value)
        if (subpkg.isNotEmpty()) targetMap["$subpkg.$simpleKt"] = value
        if (symbolSubpackages[simpleKt]?.size == 1) targetMap[simpleKt] = value
    }

    private fun propagateAliasesAndStructFields() {
        var ffiAliasesChanged = true
        var ffiAliasRounds = 0
        while (ffiAliasesChanged && ffiAliasRounds < 12) {
            ffiAliasesChanged = false
            ffiAliasRounds++
            for ((aliasKt, leaf) in aliasLeafTargets) {
                if (aliasKt in ffiReferencedIdents) {
                    val targetKt = KotlinNamingPolicy.Default.toTypeIdentifier(leaf, allowRawAbi = rawAbiMode)
                    if (ffiReferencedIdents.add(leaf) || ffiReferencedIdents.add(targetKt)) {
                        ffiAliasesChanged = true
                    }
                }
            }
        }

        val pointeeStopIdents = setOf("c_char", "c_void", "*")
        for ((ptrKey, spec) in pointerAliases.map { it.key to it.value }) {
            var curPointee = spec.second
            var hops = 0
            while (hops < 8 && curPointee !in pointeeStopIdents) {
                val mappedKt = KotlinNamingPolicy.Default.toTypeIdentifier(curPointee, allowRawAbi = rawAbiMode)
                val nextLeaf = aliasLeafTargets[curPointee] ?: aliasLeafTargets[mappedKt] ?: break
                if (nextLeaf == curPointee) break
                curPointee = nextLeaf
                hops++
            }
            if (curPointee != spec.second) {
                pointerAliases[ptrKey] = spec.first to curPointee
            }
        }

        for (ktName in aliasLeafTargets.keys.toList()) {
            resolveSimpleAlias(ktName)
        }
        val initialStructFieldTypes = structFieldTypes.map { it.key to it.value }
        for ((scopedKey, subpkgAndLeaf) in qualifiedAliasLeafTargets) {
            val (subpkg, leaf) = subpkgAndLeaf
            val simpleKt = scopedKey.substringAfterLast('.')
            val cNum = if (isLibcCrate && !rawAbiMode) cNumberNamed(simpleKt)?.takeIf { it.kotlinName == simpleKt } else null
            val cDesc = cNum?.let { SCANNER_SCALAR_DESCRIPTORS_BY_KIND[it.kind.name] }
            val (bDef, bKind) = if (cDesc != null) cDesc.defaultExpr to cDesc.kind else classifyBuiltinLeaf(leaf, simpleKt)
            if (bDef != null) {
                assignQualifiedAliasEntry(aliasDefaults, subpkg, simpleKt, bDef)
                if (bKind != null) {
                    assignQualifiedAliasEntry(numericKinds, subpkg, simpleKt, bKind)
                }
            }
        }
        repeat(2) { _ ->
            for ((scopedKey, subpkgAndLeaf) in qualifiedAliasLeafTargets) {
                val (subpkg, leaf) = subpkgAndLeaf
                val simpleKt = scopedKey.substringAfterLast('.')
                if (isLibcCrate && !rawAbiMode && cNumberNamed(simpleKt)?.kotlinName == simpleKt) continue
                if (classifyBuiltinLeaf(leaf, simpleKt).first != null) continue
                val targetKt = KotlinNamingPolicy.Default.toTypeIdentifier(leaf, allowRawAbi = rawAbiMode)
                (aliasDefaults["$subpkg.$targetKt"] ?: aliasDefaults[targetKt])?.let {
                    assignQualifiedAliasEntry(aliasDefaults, subpkg, simpleKt, it)
                }
                (numericKinds["$subpkg.$targetKt"] ?: numericKinds[targetKt])?.let {
                    assignQualifiedAliasEntry(numericKinds, subpkg, simpleKt, it)
                }
                if (targetKt in optionFnTypes || "$subpkg.$targetKt" in optionFnTypes) {
                    addScopedOptionFnType(subpkg, simpleKt)
                }
                (pointerAliases["$subpkg.$targetKt"] ?: pointerAliases[targetKt])?.let {
                    pointerAliases.putScopedAndSimpleIfMissing(subpkg, simpleKt, it)
                }
                for ((sfKey, sfVal) in initialStructFieldTypes) {
                    val simpleUnambiguous = symbolSubpackages[simpleKt].orEmpty().size <= 1
                    if (subpkg.isNotEmpty() && sfKey.startsWith("$subpkg.$targetKt.")) {
                        val fieldPart = sfKey.removePrefix("$subpkg.$targetKt.")
                        structFieldTypes.putIfMissing("$subpkg.$simpleKt.$fieldPart", sfVal)
                        if (simpleUnambiguous) {
                            structFieldTypes.putIfMissing("$simpleKt.$fieldPart", sfVal)
                        }
                    } else if (sfKey.startsWith("$targetKt.") && '.' !in sfKey.removePrefix("$targetKt.")) {
                        val fieldPart = sfKey.removePrefix("$targetKt.")
                        if (subpkg.isNotEmpty()) {
                            structFieldTypes.putIfMissing("$subpkg.$simpleKt.$fieldPart", sfVal)
                        }
                        if (simpleUnambiguous) {
                            structFieldTypes.putIfMissing("$simpleKt.$fieldPart", sfVal)
                        }
                    }
                }
            }
        }
        for ((subpkg, ktConst, leaf) in constLeafTargets) {
            val targetKt = KotlinNamingPolicy.Default.toTypeIdentifier(leaf, allowRawAbi = rawAbiMode)
            val kind =
                classifyBuiltinLeaf(leaf, "").second
                    ?: numericKinds["$subpkg.$targetKt"]
                    ?: resolveNumericKindAlongPubUse(targetKt, subpkg)
                    ?: numericKinds[targetKt]
            if (kind != null) {
                numericKinds.putScopedAndSimpleIfMissing(subpkg, ktConst, kind)
            }
        }
        for ((_, decl) in recordDecls) {
            val makeNullableForUnion = decl.isUnion && !rawAbiMode
            if (!decl.isUnion && decl.fields.isNotEmpty()) {
                val fieldList = decl.fields.map { it.ktName }
                if (decl.subpkg.isNotEmpty()) {
                    structFieldNames["${decl.subpkg}.${decl.ktName}"] = fieldList
                }
                if (symbolSubpackages[decl.ktName].orEmpty().size <= 1) {
                    structFieldNames[decl.ktName] = fieldList
                }
            }
            for (field in decl.fields) {
                val mappedTy =
                    RustTypeSliceInspector(field.typeTokens).mapFieldTypeQuick(
                        rawAbiMode = rawAbiMode,
                        selfOwnerKt = decl.ktName,
                        numericKinds = numericKinds,
                        subpkg = decl.subpkg,
                    ) ?: continue
                val recordedTy = if (makeNullableForUnion && !mappedTy.endsWith("?")) "$mappedTy?" else mappedTy
                if (decl.subpkg.isNotEmpty()) {
                    structFieldTypes["${decl.subpkg}.${decl.ktName}.${field.ktName}"] = recordedTy
                }
                if (symbolSubpackages[decl.ktName].orEmpty().size <= 1) {
                    structFieldTypes["${decl.ktName}.${field.ktName}"] = recordedTy
                }
            }
        }
        val ambiguousUnqualifiedFieldKeys =
            structFieldTypes.keys.filter { key ->
                val dot = key.indexOf('.')
                dot > 0 &&
                    key.indexOf('.', dot + 1) < 0 &&
                    symbolSubpackages[key.substring(0, dot)].orEmpty().size > 1
            }
        for (key in ambiguousUnqualifiedFieldKeys) {
            structFieldTypes.remove(key)
        }
    }

    private fun populateRawAbiPackTemplates() {
        for ((enumKey, reprKind) in simpleEnumReprs) {
            val packExpr =
                when (reprKind) {
                    "I64", "U64" -> "__SELF__.value.toLong()"
                    "I16", "U16" -> "(__SELF__.value.toLong() and 0xFFFFL)"
                    "I8", "U8" -> "(__SELF__.value.toLong() and 0xFFL)"
                    else -> "(__SELF__.value.toLong() and 0xFFFF_FFFFL)"
                }
            valueParamPackTemplates.putIfMissing(enumKey.substringAfterLast('.'), packExpr)
            valueParamPackTemplates.putIfMissing(enumKey, packExpr)
        }

        val computedLayouts = linkedMapOf<String, ComputedRecordLayout?>()
        val visitingRecords = hashSetOf<String>()

        fun computeLayout(scopedKey: String): ComputedRecordLayout? {
            if (scopedKey in computedLayouts) return computedLayouts[scopedKey]
            if (!visitingRecords.add(scopedKey)) return null
            val decl = recordDecls[scopedKey] ?: recordDeclsBySimple[scopedKey.substringAfterLast('.')]
            val result =
                if (decl == null || decl.fields.isEmpty()) {
                    null
                } else {
                    buildRecordLayout(decl, ::computeLayout)
                }
            visitingRecords.remove(scopedKey)
            computedLayouts[scopedKey] = result
            return result
        }

        for (scopedKey in recordDecls.keys) {
            val layout = computeLayout(scopedKey) ?: continue
            val simpleName = layout.ktName
            if (layout.sizeBytes in setOf(1, 2, 4, 8)) {
                buildRegisterPackExpr("__SELF__", layout)?.let {
                    valueParamPackTemplates.putScopedAndSimpleIfMissing(layout.subpkg, simpleName, it)
                }
                if (layout.fields.size in 1..64) {
                    buildRegisterUnpackExpr("__TYPE__", "rawRet", layout)?.let {
                        valueReturnUnpackTemplates.putScopedAndSimpleIfMissing(layout.subpkg, simpleName, it)
                    }
                }
            } else if (layout.sizeBytes > 0) {
                buildMemoryCopySlotExpr("__SELF__", layout)?.let {
                    valueParamPackTemplates.putScopedAndSimpleIfMissing(layout.subpkg, simpleName, it)
                }
            }
        }
    }

    private fun resolveAgreedFnParamKinds(
        resolveKind: (typeTokens: List<TokenTree>, subpkg: String, insideExternBlock: Boolean) -> String?,
    ): Map<String, List<String>> {
        val agreedKindsByFn = linkedMapOf<String, List<String>>()
        for ((fnKey, entries) in rawFnParamDeclTokens) {
            var agreedKinds: List<String>? = null
            var conflict = false
            for ((fnSubpkg, isExtern, paramLists) in entries) {
                val resolvedKinds =
                    paramLists.map { pTokens ->
                        resolveKind(pTokens, fnSubpkg, isExtern).orEmpty()
                    }
                if (agreedKinds == null) {
                    agreedKinds = resolvedKinds
                } else if (agreedKinds != resolvedKinds) {
                    conflict = true
                    break
                }
            }
            if (!conflict && agreedKinds != null && agreedKinds.any { it.isNotEmpty() }) {
                agreedKindsByFn[fnKey] = agreedKinds
            }
        }
        return agreedKindsByFn
    }

    private fun resolveAgreedFnParamNumericKinds(): Map<String, List<String>> =
        resolveAgreedFnParamKinds { pTokens, fnSubpkg, isExtern ->
            resolveTokenTypeScalarKind(pTokens, fnSubpkg, insideExternBlock = isExtern)
        }

    private fun resolveAgreedFnParamPointerKinds(): Map<String, List<String>> =
        if (rawAbiMode) {
            emptyMap()
        } else {
            resolveAgreedFnParamKinds { pTokens, fnSubpkg, _ ->
                resolveTokenTypePointerKind(pTokens, fnSubpkg)
            }
        }

    private fun resolveAgreedFnParamSimpleTypes(): Map<String, List<String>> =
        resolveAgreedFnParamKinds { pTokens, fnSubpkg, isExtern ->
            val mapped =
                RustTypeSliceInspector(pTokens).mapFieldTypeQuick(
                    rawAbiMode = rawAbiMode,
                    insideExternBlock = isExtern,
                    subpkg = fnSubpkg,
                )
            val normalizedMapped =
                mapped?.trim()?.let { ty ->
                    val parsed = ty.asKotlinRenderedType()
                    if (parsed != null && parsed.simpleName == "Vec" && parsed.typeArgs.size == 1) {
                        "Vec<${parsed.typeArgs[0].trim()}, Global>"
                    } else {
                        ty
                    }
                }
            normalizedMapped
                ?.takeIf { ty ->
                    val cleanNoOpt = ty.removeSuffix("?").trim()
                    val parsed = cleanNoOpt.asKotlinRenderedType()
                    val listElem =
                        when {
                            parsed != null && parsed.simpleName == "Vec" && parsed.typeArgs.isNotEmpty() ->
                                parsed.typeArgs[0].trim()
                            ty.startsWith("MutableList<") && ty.endsWith(">") ->
                                ty.removePrefix("MutableList<").removeSuffix(">").trim()
                            ty.startsWith("List<") && ty.endsWith(">") ->
                                ty.removePrefix("List<").removeSuffix(">").trim()
                            else -> null
                        }
                    val isSupportedListParam =
                        listElem != null &&
                            (
                                listElem in PRIMITIVE_SLICE_LIST_ELEMS ||
                                    (
                                        listElem.firstOrNull()?.isUpperCase() == true &&
                                            '<' !in listElem &&
                                            '*' !in listElem &&
                                            '(' !in listElem &&
                                            listElem !in NON_DEREF_SIMPLE_PARAM_TYPES &&
                                            listElem != "Any"
                                    )
                            )
                    val isSimpleTuple =
                        ((cleanNoOpt.startsWith("Pair<") || cleanNoOpt.startsWith("Triple<")) && cleanNoOpt.endsWith(">")) &&
                            '*' !in cleanNoOpt &&
                            '(' !in cleanNoOpt
                    isSupportedListParam ||
                        isSimpleTuple ||
                        (
                            ty.isNotEmpty() &&
                                '<' !in ty &&
                                !ty.endsWith("?") &&
                                '*' !in ty &&
                                '(' !in ty &&
                                ty !in NON_DEREF_SIMPLE_PARAM_TYPES
                        )
                }
        }

    private fun populateSamDefaultsAndInvokeTemplates() {
        for ((_, spec) in fnTypeSpecs) {
            val samName = spec.samKtName
            val arity = spec.paramTokenLists.size
            val retDefault = resolveFnReturnDefaultExpr(spec.retTokens, spec.subpkg, samName)
            val paramsPlaceholder = if (arity == 0) "" else (0 until arity).joinToString(", ") { "_" } + " -> "
            val bodyExpr = if (retDefault == "Unit") "" else retDefault
            val samDefault =
                if (paramsPlaceholder.isEmpty() && bodyExpr.isEmpty()) {
                    "$samName {}"
                } else {
                    "$samName { ${(paramsPlaceholder + bodyExpr).trim()} }"
                }
            aliasDefaults.putScopedAndSimpleIfMissing(spec.subpkg, samName, samDefault)

            if (rawAbiMode) {
                buildFnPtrInvokeTemplate(spec)?.let { wrapperExpr ->
                    fnPtrInvokeTemplates.putScopedAndSimpleIfMissing(spec.subpkg, samName, wrapperExpr)
                }
            }
        }
    }

    private fun collectExpandedTraitsAndClosure(
        normalizedSources: List<Pair<String, String>>,
        sharedInlineRelFiles: Set<String>,
    ) {
        val crateMacroSrcs = normalizedSources.map { it.second }.filter { "macro_rules" in it || "macro " in it }
        val crateExportedMacroSources = normalizedSources.map { it.second }.filter { "macro_export" in it }
        val itemKeywords = listOf("trait", "struct", "enum", "type", "fn", "mod", "const", "union")
        val anyMacroDefinesItem =
            crateMacroSrcs.any { src ->
                itemKeywords.any { kw -> "$kw " in src || "$kw\n" in src || "$kw\t" in src }
            }
        val crateMacros = collectCrateMacroDefinitions(crateMacroSrcs, crateExportedMacroSources)
        val expandedFilesForFns = mutableListOf<Triple<String, File, Set<Item.Mod>>>()
        for ((relFile, text) in normalizedSources) {
            val declaresAnItem = listOf("trait", "struct", "enum", "impl", "fn ", "type ").any { it in text }
            if (!declaresAnItem && !(anyMacroDefinesItem && "!" in text)) continue
            val recognized = recognizeRustOrNull(text) ?: continue
            val expandedFile = expandFileMacroRules(recognized.file, crateMacros).file
            val (subpkg, _) = computeSubpkgAndRecordAncestors(relFile, sharedInlineRelFiles)
            val splitInlineMods = if (splitModuleRoots) selectSplitCandidateInlineModsForFile(expandedFile).toSet() else emptySet()
            CrateTraitAstCollector(subpkg, splitInlineMods).collect(expandedFile.items)
            expandedFilesForFns += Triple(subpkg, expandedFile, splitInlineMods)
        }
        closeTraitSupertraitMetadata(
            selfParameterizedTraits = selfParameterizedTraits,
            traitSupertraits = traitSupertraits,
            traitSupertraitBindings = traitSupertraitBindings,
            traitDefaultlessAssocTypes = traitDefaultlessAssocTypes,
            skipImplicitSupertrait = { superKt ->
                superKt in RUST_STD_IMPLICIT_SUPERTRAITS && superKt !in declaredTraitAsts
            },
        )
        recordCrossFileTraitImpls(expandedFilesForFns)
        recordFnGenericLiftingSpecs(expandedFilesForFns)
    }

    private fun resolveCrateTypeAliasOwnerKt(ownerKt: String): String {
        var cur = ownerKt
        val seen = hashSetOf<String>()
        while (seen.add(cur) && seen.size <= 8) {
            val next = typeAliasTargetOwners[cur] ?: break
            if (next == cur) break
            cur = next
        }
        return cur
    }

    private fun recordCompanionExtensionSubpkg(ownerKt: String, memberName: String, subpkg: String, isInstanceMethod: Boolean) {
        fun recordFor(targetOwner: String) {
            companionExtensionSubpackages.getOrPut("$targetOwner.$memberName") { mutableListOf() }.let { list ->
                if (subpkg !in list) list += subpkg
            }
            if (isInstanceMethod) instanceMethodKeys += "$targetOwner.$memberName"
        }
        recordFor(ownerKt)
        val canonical = resolveCrateTypeAliasOwnerKt(ownerKt)
        if (canonical != ownerKt) {
            recordFor(canonical)
        }
    }

    private fun extractUnwrappedNominalOwnerName(selfType: SynType): String? {
        val unwrapped = unwrapSynType(selfType) as? SynType.Path ?: return null
        if (unwrapped.qself != null) return null
        val last =
            unwrapped.path.segments
                .toList()
                .lastOrNull() ?: return null
        return KotlinNamingPolicy.Default.toTypeIdentifier(last.ident.toString(), allowRawAbi = rawAbiMode)
    }

    private fun recordImplAssocTypeMetadata(
        item: Item.Impl,
        traitKt: String,
        implTpNames: Set<String>,
        curSubpkg: String,
    ) {
        val assocItems = item.items.filterIsInstance<ImplItem.AssocType>()
        if (assocItems.isEmpty()) return
        val unwrappedSelf = unwrapSynType(item.selfType)
        val selfOwnerKt =
            (unwrappedSelf as? SynType.Path)
                ?.takeIf { it.qself == null }
                ?.path
                ?.lastKotlinTypeName()
        if (selfOwnerKt != null && selfOwnerKt !in implTpNames) {
            crateTraitImplAstsByOwnerKt.getOrPut(selfOwnerKt) { mutableListOf() }.add(item)
        }
        val blanketTpName =
            (unwrappedSelf as? SynType.Path)
                ?.takeIf {
                    it.qself == null && it.path.segments.size == 1 &&
                        it.path.segments
                            .first()
                            ?.arguments is PathArguments.None
                }?.path
                ?.lastIdentText()
                ?.let(::rustTypeIdentToKotlin)
                ?.takeIf { it in implTpNames }
        if (blanketTpName != null) {
            for (assoc in assocItems) {
                val assocKt = rustTypeIdentToKotlin(assoc.ident.cleanIdent())
                val uTarget = unwrapSynType(assoc.ty)
                val isSelfOrTp =
                    uTarget is SynType.Path &&
                        uTarget.qself == null &&
                        uTarget.path.segments.size == 1 &&
                        uTarget.path.lastIdentText()?.let { it == "Self" || rustTypeIdentToKotlin(it) == blanketTpName } == true
                if (isSelfOrTp) {
                    blanketSelfAssocTraits += traitKt to assocKt
                }
            }
            return
        }
        val selfKeys = extractAssocSelfKeys(unwrappedSelf)
        if (selfKeys.isEmpty()) return
        val scopedKey =
            (unwrappedSelf as? SynType.Path)
                ?.takeIf { it.qself == null }
                ?.let { sp ->
                    val head = extractUnwrappedNominalOwnerName(sp) ?: return@let null
                    val segs = sp.path.segments.toList()
                    val sub =
                        if (segs.size >= 2) {
                            resolveRelativeTokenSubpkg(curSubpkg, segs.dropLast(1).map { it.cleanIdent() })
                        } else {
                            curSubpkg
                        }
                    if (sub.isEmpty()) null else "$sub.$head"
                }
        for (assoc in assocItems) {
            val assocKt = rustTypeIdentToKotlin(assoc.ident.cleanIdent())
            val uAssocTy = unwrapSynType(assoc.ty)
            val resolvedTarget =
                if (unwrappedSelf is SynType.Ptr &&
                    uAssocTy is SynType.Ptr &&
                    unwrappedSelf.mutability::class == uAssocTy.mutability::class &&
                    (unwrapSynType(unwrappedSelf.elem) as? SynType.Path)?.path?.lastIdentText() ==
                    (unwrapSynType(uAssocTy.elem) as? SynType.Path)?.path?.lastIdentText()
                ) {
                    "Self" to null
                } else {
                    val candidate = resolveAssocTargetSpec(assoc.ty, curSubpkg)
                    if (candidate == null) {
                        pendingAssocTypeEntries +=
                            PendingAssocTypeEntry(traitKt, selfKeys, scopedKey, assocKt, assoc.ty, curSubpkg, implTpNames)
                        continue
                    }
                    if (candidate.first in implTpNames) continue
                    candidate
                }
            recordResolvedAssocTarget(traitKt, selfKeys, scopedKey, assocKt, resolvedTarget)
        }
    }

    private fun recordResolvedAssocTarget(
        traitKt: String,
        selfKeys: List<String>,
        scopedKey: String?,
        assocKt: String,
        resolvedTarget: Pair<String, String?>,
    ) {
        for (selfKey in selfKeys) {
            traitImplAssocTypeTargets.getOrPut("$traitKt::$selfKey::$assocKt") { resolvedTarget }
            ownerAssocTypeTargets.getOrPut(selfKey) { linkedMapOf() }.getOrPut(assocKt) { resolvedTarget }
        }
        if (scopedKey != null) {
            ownerAssocTypeTargets.getOrPut(scopedKey) { linkedMapOf() }.getOrPut(assocKt) { resolvedTarget }
        }
    }

    private fun pointerSizedKotlinType(signed: Boolean): String = if (signed) "Isize" else "Usize"

    private fun extractAssocSelfKeys(unwrappedSelf: SynType): List<String> =
        when (unwrappedSelf) {
            is SynType.Tuple ->
                if (unwrappedSelf.elems.isEmpty()) listOf("Unit") else emptyList()
            is SynType.Ptr ->
                listOf(if (unwrappedSelf.mutability is PointerMutability.Const) "ConstPtr" else "MutPtr")
            is SynType.Path ->
                if (unwrappedSelf.qself != null) {
                    emptyList()
                } else {
                    val last =
                        unwrappedSelf.path.segments
                            .toList()
                            .lastOrNull()
                    val lastRaw = last?.cleanIdent()
                    when (lastRaw) {
                        null -> emptyList()
                        "bool" -> listOf("Boolean")
                        "i8" -> listOf("Byte")
                        "u8" -> listOf("UByte")
                        "i16" -> listOf("Short")
                        "u16" -> listOf("UShort")
                        "i32" -> listOf("Int")
                        "u32" -> listOf("UInt")
                        "i64" -> listOf("Long")
                        "u64" -> listOf("ULong")
                        "isize" -> listOf(pointerSizedKotlinType(signed = true))
                        "usize" -> listOf(pointerSizedKotlinType(signed = false))
                        "f32" -> listOf("Float")
                        "f64" -> listOf("Double")
                        "char" -> listOf("Char")
                        "Option" -> {
                            val innerTy =
                                (last.arguments as? PathArguments.AngleBracketed)
                                    ?.args
                                    ?.toList()
                                    ?.firstNotNullOfOrNull { (it as? GenericArgument.TypeArg)?.type }
                                    ?.let(::unwrapSynType)
                            val innerKey = innerTy?.let(::extractAssocSelfKeys)?.firstOrNull()
                            if (innerKey != null) listOf("Option<$innerKey>", "Option") else listOf("Option")
                        }
                        else -> listOf(KotlinNamingPolicy.Default.toTypeIdentifier(lastRaw, allowRawAbi = rawAbiMode))
                    }
                }
            else -> emptyList()
        }

    private fun resolveNominalAssocPath(
        path: io.github.kotlinmania.syn.Path,
        curSubpkg: String,
    ): Pair<String, String?>? {
        val segs = path.segments.toList()
        val lastSeg = segs.lastOrNull() ?: return null
        if (lastSeg.arguments !is PathArguments.None) return null
        val lastRaw = lastSeg.cleanIdent()
        return when (lastRaw) {
            "Self" -> "Self" to null
            "bool" -> "Boolean" to null
            "i8" -> "Byte" to null
            "u8" -> "UByte" to null
            "i16" -> "Short" to null
            "u16" -> "UShort" to null
            "i32" -> "Int" to null
            "u32" -> "UInt" to null
            "i64" -> "Long" to null
            "u64" -> "ULong" to null
            "isize" -> pointerSizedKotlinType(signed = true) to null
            "usize" -> pointerSizedKotlinType(signed = false) to null
            "f32" -> "Float" to null
            "f64" -> "Double" to null
            "char" -> "Char" to null
            else -> {
                val ktTarget = KotlinNamingPolicy.Default.toTypeIdentifier(lastRaw, allowRawAbi = rawAbiMode)
                val cands = symbolSubpackages[ktTarget].orEmpty()
                val subpkg =
                    cands.singleOrNull()
                        ?: cands.firstOrNull { it == curSubpkg || it.startsWith("$curSubpkg.") }
                        ?: cands.minByOrNull { it.count { ch -> ch == '.' } }
                        ?: curSubpkg.takeIf { it.isNotEmpty() || ktTarget in symbolSubpackages }
                ktTarget to subpkg
            }
        }
    }

    private fun resolveAssocTargetSpec(
        ty: SynType,
        curSubpkg: String,
    ): Pair<String, String?>? =
        when (val u = unwrapSynType(ty)) {
            is SynType.Tuple -> if (u.elems.isEmpty()) "Unit" to null else null
            is SynType.Ptr -> (if (u.mutability is PointerMutability.Const) "ConstPtr" else "MutPtr") to null
            is SynType.Path -> if (u.qself != null) null else resolveNominalAssocPath(u.path, curSubpkg)
            is SynType.TraitObject ->
                u.bounds
                    .toList()
                    .firstNotNullOfOrNull { b -> (b as? TypeParamBound.Trait)?.takeIf { it.maybe == null }?.path }
                    ?.let { resolveNominalAssocPath(it, curSubpkg) }
            else -> null
        }

    private fun describeScannerImplSelf(ty: SynType?): String {
        if (ty == null) return ""
        return when (val u = unwrapSynType(ty)) {
            is SynType.Reference -> describeScannerImplSelf(u.elem)
            is SynType.Ptr -> {
                val mutPrefix = if (u.mutability is PointerMutability.Mut) "MutPtr" else "ConstPtr"
                "$mutPrefix${describeScannerImplSelf(u.elem)}"
            }
            is SynType.Slice -> "${describeScannerImplSelf(u.elem)}Slice"
            is SynType.Tuple -> u.elems.toList().joinToString("") { describeScannerImplSelf(it) }
            is SynType.Path -> {
                val lastSeg = u.path.segments.last() ?: return ""
                val base = KotlinNamingPolicy.Default.toTypeIdentifier(lastSeg.ident.toString(), allowRawAbi = rawAbiMode)
                val argsDesc =
                    (lastSeg.arguments as? PathArguments.AngleBracketed)
                        ?.args
                        ?.toList()
                        ?.mapNotNull { (it as? GenericArgument.TypeArg)?.type?.let(::describeScannerImplSelf) }
                        ?.joinToString("")
                        .orEmpty()
                "$base$argsDesc"
            }
            else -> ""
        }
    }

    private fun recordCrossFileTraitImpls(entries: List<Triple<String, File, Set<Item.Mod>>>) {
        data class NominalOwnerMeta(
            val fileIdx: Int,
            val subpkg: String,
            val ktName: String,
            val generics: Generics,
            val isPublic: Boolean,
        )

        val ownersByScopedKey = linkedMapOf<String, NominalOwnerMeta>()
        val ownersBySimple = linkedMapOf<String, MutableList<NominalOwnerMeta>>()
        val fileNominalNames = linkedMapOf<Int, MutableSet<String>>()
        val traitImplSelfTypes = linkedMapOf<String, MutableList<Pair<SynType, Set<String>>>>()
        val declaredTraitSimpleNamesForImpls = declaredTraitAsts.keys.mapTo(linkedSetOf()) { it.substringAfterLast('.') }
        val traitsWithSameFileNominalImpl = hashSetOf<String>()
        val supertraitSimpleNames =
            declaredTraitAsts.values
                .flatMap { decl -> decl.supertraits.toList() }
                .filterIsInstance<TypeParamBound.Trait>()
                .mapNotNull { it.path.lastKotlinTypeName() }
                .toSet()

        fun isOptionImplSelfType(selfTy: SynType): Boolean {
            var cur = unwrapSynType(selfTy)
            while (cur is SynType.Reference) {
                cur = unwrapSynType(cur.elem)
            }
            val p = cur as? SynType.Path ?: return false
            return p.qself == null && p.path.lastCleanIdent() == "Option"
        }

        fun isBlanketTypeParamImplSelfType(
            selfTy: SynType,
            implTpNames: Set<String>,
        ): Boolean {
            var cur = unwrapSynType(selfTy)
            while (cur is SynType.Reference || cur is SynType.Ptr) {
                cur =
                    when (cur) {
                        is SynType.Reference -> unwrapSynType(cur.elem)
                        is SynType.Ptr -> unwrapSynType(cur.elem)
                    }
            }
            val p = cur as? SynType.Path ?: return false
            if (p.qself != null) return false
            val raw = p.path.singleSegment()?.cleanIdent() ?: return false
            return rustTypeIdentToKotlin(raw) in implTpNames
        }

        fun traitMethodReturnsOwnAssocType(traitKt: String): Boolean {
            val decl =
                declaredTraitAsts[traitKt]
                    ?: declaredTraitAsts.entries.firstOrNull { it.key.endsWith(".$traitKt") }?.value
                    ?: return false
            val defaultlessRawAssocs =
                decl.items
                    .filterIsInstance<TraitItem.AssocType>()
                    .filter { it.default == null }
                    .mapTo(hashSetOf()) { it.ident.cleanIdent() }
            if (defaultlessRawAssocs.isEmpty()) return false
            var mentionsAssoc = false
            for (tItem in decl.items) {
                if (tItem !is TraitItem.Fn) continue
                val outTy = (tItem.sig.output as? ReturnType.TypeReturn)?.ty ?: continue
                object : Visit() {
                    override fun visitPath(p: io.github.kotlinmania.syn.Path) {
                        if (p.segments.toList().any { it.cleanIdent() in defaultlessRawAssocs }) {
                            mentionsAssoc = true
                        }
                        super.visitPath(p)
                    }
                }.visitType(outTy)
                if (mentionsAssoc) return true
            }
            return false
        }

        fun isNonNominalImplSelfType(
            selfTy: SynType,
            implTpNames: Set<String>,
        ): Boolean {
            var cur = unwrapSynType(selfTy)
            while (cur is SynType.Reference) {
                cur = unwrapSynType(cur.elem)
            }
            return when (cur) {
                is SynType.Tuple,
                is SynType.FnPtr,
                is SynType.Ptr,
                is SynType.Slice,
                is SynType.Array,
                is SynType.Never,
                is SynType.TraitObject,
                -> true
                is SynType.Path -> {
                    if (cur.qself != null) return false
                    val segs = cur.path.segments.toList()
                    if (segs.size != 1) return false
                    val raw = segs[0].cleanIdent()
                    val kt = rustTypeIdentToKotlin(raw)
                    if (kt in implTpNames) return true
                    val isPrimRaw = raw in SCANNER_RUST_TO_SCALAR_KIND || raw in setOf("bool", "char", "str")
                    isPrimRaw && kt !in ownersBySimple
                }
                else -> false
            }
        }

        fun collectOwners(
            fileIdx: Int,
            items: List<Item>,
            curSubpkg: String,
            splitMods: Set<Item.Mod>,
        ) {
            for (item in items) {
                if (itemHasDocOnlyCfg(item)) continue
                when (item) {
                    is Item.Struct, is Item.Enum, is Item.Union -> {
                        val (rawIdent, generics, vis) =
                            when (item) {
                                is Item.Struct -> Triple(item.ident.toString(), item.generics, item.vis)
                                is Item.Enum -> Triple(item.ident.toString(), item.generics, item.vis)
                                is Item.Union -> Triple(item.ident.toString(), item.generics, item.vis)
                            }
                        val ktName = KotlinNamingPolicy.Default.toTypeIdentifier(rawIdent, allowRawAbi = rawAbiMode)
                        val isPub = vis is Visibility.Public || vis is Visibility.Restricted
                        val meta = NominalOwnerMeta(fileIdx, curSubpkg, ktName, generics, isPub)
                        val scopedKey = if (curSubpkg.isEmpty()) ktName else "$curSubpkg.$ktName"
                        crateTypeNames += rawIdent.removePrefix("r#")
                        val previousOwner = ownersByScopedKey.put(scopedKey, meta)
                        if (previousOwner != null) {
                            concreteScalarTransparentLayoutOwners.remove(scopedKey)
                        } else if (!rawAbiMode && !finalStructs && item is Item.Struct && hasConcreteScalarTransparentLayout(item)) {
                            concreteScalarTransparentLayoutOwners += scopedKey
                        }
                        ownersBySimple.getOrPut(ktName) { mutableListOf() }.add(meta)
                        if (item is Item.Struct || item is Item.Enum) {
                            crateStructGenericsCandidates.getOrPut(ktName) { mutableListOf() }.add(generics)
                            if (curSubpkg.isNotEmpty()) {
                                crateStructGenericsCandidates.getOrPut("$curSubpkg.$ktName") { mutableListOf() }.add(generics)
                            }
                            val derivedClone =
                                when (item) {
                                    is Item.Struct -> hasDeriveTrait(item.attrs, "Clone")
                                    is Item.Enum -> hasDeriveTrait(item.attrs, "Clone")
                                }
                            if (derivedClone) {
                                ownerImplementedTraits.getOrPut(ktName) { linkedSetOf() }.add("Clone")
                                if (curSubpkg.isNotEmpty()) {
                                    ownerImplementedTraits.getOrPut(scopedKey) { linkedSetOf() }.add("Clone")
                                }
                            }
                        }
                        if (item is Item.Struct) {
                            crateStructItemCandidates.getOrPut(ktName) { mutableListOf() }.add(item)
                            if (curSubpkg.isNotEmpty()) {
                                crateStructItemCandidates.getOrPut("$curSubpkg.$ktName") { mutableListOf() }.add(item)
                            }
                            (item.fields as? Fields.Named)?.fields?.named?.toList()?.forEach { f ->
                                val fRaw = f.ident?.toString() ?: return@forEach
                                val fKt = rustFieldIdentToKotlin(fRaw)
                                crateStructFieldSynTypesCandidates.getOrPut(ktName to fKt) { mutableListOf() }.add(f.ty)
                                if (curSubpkg.isNotEmpty()) {
                                    crateStructFieldSynTypesCandidates.getOrPut("$curSubpkg.$ktName" to fKt) { mutableListOf() }.add(f.ty)
                                }
                            }
                        }
                        fileNominalNames.getOrPut(fileIdx) { linkedSetOf() }.add(ktName)
                        if (item is Item.Enum && generics.params.isEmpty()) {
                            for (variant in item.variants.toList()) {
                                if (variant.fields is Fields.Unit && !isDocOnlyCfgAttribute(variant.attrs)) {
                                    val variantKt = KotlinNamingPolicy.Default.toTypeIdentifier(variant.ident.toString(), allowRawAbi = rawAbiMode)
                                    declaredUnitVariantOwners["$scopedKey.$variantKt"] = scopedKey
                                }
                            }
                        }
                    }
                    is Item.Mod -> {
                        val content = item.content
                        if (content is ModContent.Inline && !(skipCfgTestMods && hasCfgTestModAttribute(item.attrs))) {
                            val modKt = rustModuleIdentToKotlin(item.ident.cleanIdent().replace('-', '_'))
                            val childSubpkg =
                                if (item in splitMods && modKt.isNotEmpty()) {
                                    if (curSubpkg.isEmpty()) modKt else "$curSubpkg.$modKt"
                                } else {
                                    curSubpkg
                                }
                            collectOwners(fileIdx, content.items, childSubpkg, splitMods)
                        }
                    }
                    else -> {}
                }
            }
        }

        entries.forEachIndexed { fileIdx, (rootSubpkg, file, splitMods) ->
            collectOwners(fileIdx, file.items, rootSubpkg, splitMods)
        }
        declaredNominalTypes +=
            ownersBySimple.values
                .flatten()
                .groupBy { owner ->
                    if (owner.subpkg.isEmpty()) owner.ktName else "${owner.subpkg}.${owner.ktName}"
                }.filterValues { it.size == 1 }
                .keys

        fun renderDerefSynTypeQuick(
            ty: SynType,
            ownerTypeParams: Set<String>,
        ): String? {
            return when (val u = unwrapSynType(ty)) {
                is SynType.Reference -> renderDerefSynTypeQuick(u.elem, ownerTypeParams)
                is SynType.Slice -> renderDerefSynTypeQuick(u.elem, ownerTypeParams)?.let { "List<$it>" }
                is SynType.Tuple ->
                    when (u.elems.size) {
                        0 -> "Unit"
                        else -> null
                    }
                is SynType.Path -> {
                    if (u.qself != null) return null
                    val lastSeg =
                        u.path.segments
                            .toList()
                            .lastOrNull() ?: return null
                    val lastRaw = lastSeg.cleanIdent()
                    val args =
                        (lastSeg.arguments as? PathArguments.AngleBracketed)
                            ?.args
                            ?.toList()
                            .orEmpty()
                            .filterIsInstance<GenericArgument.TypeArg>()
                            .mapNotNull { renderDerefSynTypeQuick(it.type, ownerTypeParams) }
                    if (u.path.segments.len() == 1 && lastRaw in ownerTypeParams) {
                        return KotlinNamingPolicy.Default.toTypeIdentifier(lastRaw, allowRawAbi = rawAbiMode)
                    }
                    when (lastRaw) {
                        "str" -> "String"
                        "bool" -> "Boolean"
                        "Vec" -> "MutableList<${args.singleOrNull() ?: "*"}>"
                        "String" -> "String"
                        else -> {
                            val kind = SCANNER_RUST_TO_SCALAR_KIND[lastRaw]
                            val ktName =
                                kind?.let { SCANNER_SCALAR_DESCRIPTORS_BY_KIND[it]?.kotlinType }
                                    ?: KotlinNamingPolicy.Default.toTypeIdentifier(lastRaw, allowRawAbi = rawAbiMode)
                            if (ktName.isEmpty()) {
                                null
                            } else if (args.isNotEmpty()) {
                                "$ktName<${args.joinToString(", ")}>"
                            } else {
                                ktName
                            }
                        }
                    }
                }
                else -> null
            }
        }

        fun extractImplSelfOwnerTypeParams(
            selfTy: SynType,
            implGenerics: Generics,
        ): List<String> {
            val implParamNames = implGenerics.kotlinTypeParamNames().toSet()
            val path = (unwrapSynType(selfTy) as? SynType.Path)?.takeIf { it.qself == null } ?: return emptyList()
            val angle =
                path.path.segments
                    .toList()
                    .lastOrNull()
                    ?.arguments as? PathArguments.AngleBracketed ?: return emptyList()
            return angle.args.toList().filterIsInstance<GenericArgument.TypeArg>().mapNotNull { tArg ->
                val p = (unwrapSynType(tArg.type) as? SynType.Path)?.takeIf { it.qself == null && it.path.segments.len() == 1 }
                val raw = p?.path?.lastCleanIdent()
                if (raw != null) {
                    val kt = KotlinNamingPolicy.Default.toTypeIdentifier(raw, allowRawAbi = rawAbiMode)
                    if (kt in implParamNames || raw in implParamNames) raw else null
                } else {
                    null
                }
            }
        }

        fun resolveImplSelfTargetOwnerKt(selfTy: SynType): String? {
            var unwrapped = unwrapSynType(selfTy)
            while (unwrapped is SynType.Reference) unwrapped = unwrapSynType(unwrapped.elem)
            if (unwrapped is SynType.Tuple) {
                when (unwrapped.elems.len()) {
                    0 -> return "Unit"
                    2 -> return "Pair"
                    3 -> return "Triple"
                }
            }
            if (unwrapped is SynType.Ptr) {
                return if (unwrapped.mutability is PointerMutability.Mut) "MutPtr" else "ConstPtr"
            }
            extractUnwrappedNominalOwnerName(unwrapped)?.let { kt ->
                if (kt == "Str" || kt == "Bool") Unit else return kt
            }
            val path = (unwrapped as? SynType.Path)?.takeIf { it.qself == null } ?: return null
            val lastRaw = path.path.lastCleanIdent() ?: return null
            return when (lastRaw) {
                "bool" -> "Boolean"
                "str" -> "String"
                else -> {
                    val kind = SCANNER_RUST_TO_SCALAR_KIND[lastRaw]
                    kind?.let { SCANNER_SCALAR_DESCRIPTORS_BY_KIND[it]?.kotlinType }
                }
            }
        }

        val standaloneCompanionTraits = setOf("From", "TryFrom", "FromStr", "Default")

        fun declaredLocalType(ty: SynType, items: List<Item>): String? {
            val path = ty.unqualifiedPath()?.takeIf { it.leadingColon == null } ?: return null
            val segment = path.singleSegment()?.takeIf { it.arguments is PathArguments.None } ?: return null
            val rawName = segment.cleanIdent()
            val declaration =
                items.singleOrNull { item ->
                    !itemHasDocOnlyCfg(item) &&
                        when (item) {
                            is Item.Struct -> item.ident.cleanIdent() == rawName && item.generics.params.isEmpty()
                            is Item.Enum -> item.ident.cleanIdent() == rawName && item.generics.params.isEmpty()
                            else -> false
                        }
                } ?: return null
            val name =
                when (declaration) {
                    is Item.Struct -> declaration.ident
                    is Item.Enum -> declaration.ident
                    else -> return null
                }
            return KotlinNamingPolicy.Default.toTypeIdentifier(name.toString(), allowRawAbi = rawAbiMode)
        }

        fun isPreludeFrom(path: Path, items: List<Item>): Boolean {
            fun isStdlibPath(raw: List<String>): Boolean =
                raw == listOf("core", "convert", "From") || raw == listOf("std", "convert", "From")

            val raw = path.segments.toList().map { it.cleanIdent() }
            if (isStdlibPath(raw)) return true
            if (raw != listOf("From") || path.leadingColon != null) return false
            if (items.any { it is Item.Trait && it.ident.cleanIdent() == "From" && !itemHasDocOnlyCfg(it) }) return false
            val imports = mutableListOf<UseLeaf>()
            for (item in items) {
                if (item is Item.Use && !itemHasDocOnlyCfg(item)) collectUseLeaves(item.tree, emptyList(), imports)
            }
            return imports.none { leaf ->
                val boundName = leaf.alias ?: leaf.segments.lastOrNull()
                boundName == "*" || (boundName == "From" && !isStdlibPath(leaf.segments))
            }
        }

        fun recordNominalCompanionFrom(impl: Item.Impl, traitPath: Path, fromType: SynType, items: List<Item>, subpkg: String) {
            if (!impl.generics.params.isEmpty() || impl.generics.whereClause != null) return
            val target = declaredLocalType(impl.selfType, items) ?: return
            val source = declaredLocalType(fromType, items) ?: return
            if (!isPreludeFrom(traitPath, items)) return
            val fromMethod =
                impl.items.filterIsInstance<ImplItem.Fn>().singleOrNull {
                    !implItemHasDocOnlyCfg(it) && it.sig.cleanFnName() == "from" && it.sig.inputs.size == 1 && !it.sig.hasSelfReceiver()
                } ?: return
            if (declaredLocalType(fromMethod.sig.typedParamSynTypeAt(0) ?: return, items) != source) return
            val hasInherentFrom =
                items.filterIsInstance<Item.Impl>().any { other ->
                    other.traitPath == null && !itemHasDocOnlyCfg(other) && declaredLocalType(other.selfType, items) == target &&
                        other.items.filterIsInstance<ImplItem.Fn>().any { !implItemHasDocOnlyCfg(it) && it.sig.cleanFnName() == "from" && !it.sig.hasSelfReceiver() }
                }
            if (hasInherentFrom) return
            fun scoped(name: String): String = if (subpkg.isEmpty()) name else "$subpkg.$name"
            nominalCompanionFromPairs += scoped(target) to scoped(source)
        }

        fun collectImpls(
            fileIdx: Int,
            items: List<Item>,
            curSubpkg: String,
            splitMods: Set<Item.Mod>,
        ) {
            val lexicalImports by lazy(LazyThreadSafetyMode.NONE) {
                buildList {
                    for (item in items) {
                        if (item is Item.Use && !itemHasDocOnlyCfg(item)) collectUseLeaves(item.tree, emptyList(), this)
                    }
                }.groupBy { leaf -> (leaf.alias ?: leaf.segments.lastOrNull())?.removePrefix("r#") }
            }
            fun rootTypePath(raw: List<String>): List<String> {
                val root = raw.first()
                if (root == "self" || root == "super") {
                    val subpkg = resolveRelativeTokenSubpkg(curSubpkg, raw.dropLast(1))
                    return listOf("crate") + subpkg.split('.').filter { it.isNotEmpty() } + raw.last()
                }
                return rootExternalModuleReexports[root]?.split("::")?.plus(raw.drop(1)) ?: raw
            }
            fun resolveTypePath(path: Path): List<String>? {
                val raw = path.cleanIdentStrings().takeUnless { it.isEmpty() } ?: return null
                val first = raw.first()
                if (first in setOf("crate", "self", "super") || path.leadingColon != null) return rootTypePath(raw)
                val moduleName = rustModuleIdentToKotlin(first.replace('-', '_'))
                val scopedModule = if (curSubpkg.isEmpty()) moduleName else "$curSubpkg.$moduleName"
                val typeName = rustTypeIdentToKotlin(first)
                val scopedType = if (curSubpkg.isEmpty()) typeName else "$curSubpkg.$typeName"
                val declaresTrait =
                    raw.size == 1 &&
                        items.any {
                            it is Item.Trait && it.ident.cleanIdent() == first && !itemHasDocOnlyCfg(it)
                        }
                if ((raw.size == 1 && (scopedType in ownersByScopedKey || declaresTrait)) ||
                    (raw.size > 1 && subpkgToRawLeaf[scopedModule] == first)
                ) {
                    return rootTypePath(listOf("self") + raw)
                }
                val imports = lexicalImports[first].orEmpty()
                if (imports.isNotEmpty()) {
                    val target = imports.map { leaf -> leaf.segments.map { it.removePrefix("r#") } }.distinct().singleOrNull() ?: return null
                    return rootTypePath(target + raw.drop(1))
                }
                return raw.takeIf { it.size > 1 }
            }
            fun nominalPath(ty: SynType?): List<String>? {
                val path = ty?.let(::unwrapSynType)?.unqualifiedPath() ?: return null
                if (path.segments.toList().any { it.arguments !is PathArguments.None }) return null
                return resolveTypePath(path)
            }
            fun localTypeIdentity(path: List<String>?): String? {
                if (path == null || path.size < 2 || path.first() != "crate") return null
                val modules = path.subList(1, path.lastIndex).map { rustModuleIdentToKotlin(it.replace('-', '_')) }
                val name = KotlinNamingPolicy.Default.toTypeIdentifier(path.last(), allowRawAbi = rawAbiMode)
                return (modules + name).joinToString(".")
            }
            fun recordStandaloneStaticMethod(impl: Item.Impl, member: ImplItem.Fn, kotlinName: String) {
                if (!member.sig.generics.params
                        .isEmpty()
                ) {
                    return
                }
                val selfPath = unwrapSynType(impl.selfType).unqualifiedPath() ?: return
                val owner = localTypeIdentity(resolveTypePath(selfPath))?.takeIf { it in declaredNominalTypes } ?: return
                val traitPath = impl.traitPath?.path ?: return
                val trait = localTypeIdentity(resolveTypePath(traitPath)) ?: return
                val rawName = member.sig.cleanFnName()
                val arity = member.sig.inputs.size
                val declared =
                    declaredTraitAsts[trait]?.items?.filterIsInstance<TraitItem.Fn>().orEmpty().any {
                        !traitItemHasDocOnlyCfg(it) && it.sig.cleanFnName() == rawName && !it.sig.hasSelfReceiver() &&
                            it.sig.inputs.size == arity &&
                            it.sig.generics.params
                                .isEmpty()
                    }
                if (declared) {
                    val returnType = extractReturnSynType(member.sig.output)
                    val nominalReturn =
                        if (!impl.generics.params.isEmpty()) {
                            null
                        } else if (returnType?.unqualifiedPath()?.isIdent("Self") == true) {
                            owner
                        } else {
                            localTypeIdentity(nominalPath(returnType))?.takeIf { it in declaredNominalTypes }
                        }
                    standaloneStaticTraitMethods
                        .getOrPut(owner to rawName, ::mutableListOf)
                        .add(CrateStandaloneStaticTraitMethod(trait, kotlinName, curSubpkg, arity, nominalReturn))
                }
            }
            fun standaloneFromEndpoints(impl: Item.Impl, method: ImplItem.Fn): Pair<List<String>, List<String>>? {
                if (!impl.generics.params.isEmpty() || impl.generics.whereClause != null) return null
                val trait = impl.traitPath?.path?.takeIf { isPreludeFrom(it, items) } ?: return null
                val args = trait.segments.last()?.arguments as? PathArguments.AngleBracketed ?: return null
                val source = nominalPath((args.args.toList().singleOrNull() as? GenericArgument.TypeArg)?.type) ?: return null
                if (nominalPath(method.sig.typedParamSynTypeAt(0)) != source) return null
                val target = nominalPath(impl.selfType) ?: return null
                return source to target
            }
            fun resultErrorPath(method: Signature, implGenerics: Generics): List<String>? {
                val path = extractReturnSynType(method.output)?.let(::unwrapSynType)?.unqualifiedPath() ?: return null
                val last = path.segments.last() ?: return null
                val args = last.arguments as? PathArguments.AngleBracketed ?: return null
                val typeArgs = args.args.toList().filterIsInstance<GenericArgument.TypeArg>()
                if (args.args.size != 2 || typeArgs.size != 2) return null
                val resolved = resolveTypePath(path)
                if (resolved != listOf("core", "result", "Result") && resolved != listOf("std", "result", "Result")) {
                    val moduleDeclaresResult = items.any { it is Item.ItemType && it.ident.cleanIdent() == "Result" && !itemHasDocOnlyCfg(it) }
                    val isPreludeResult = path.leadingColon == null && path.segments.size == 1 && last.cleanIdent() == "Result"
                    if (resolved != null || !isPreludeResult || lexicalImports["Result"].orEmpty().isNotEmpty() || moduleDeclaresResult) return null
                }
                val error = typeArgs[1].type
                val errorName = unwrapSynType(error).unqualifiedPath()?.singleSegment()?.cleanIdent()
                if (errorName != null &&
                    (implGenerics.params.toList() + method.generics.params.toList()).any {
                        it is GenericParam.TypeParam && it.ident.cleanIdent() == errorName
                    }
                ) {
                    return null
                }
                return nominalPath(error)
            }
            for (item in items) {
                if (itemHasDocOnlyCfg(item)) continue
                when (item) {
                    is Item.Impl -> {
                        val fileLocalOwners = fileNominalNames[fileIdx].orEmpty()
                        val sliceElement = borrowedSliceImplElement(item)
                        if (sliceElement != null) {
                            val sliceTraitKt = item.traitPath?.path?.lastKotlinTypeName()
                            val sliceTraitDecl =
                                sliceTraitKt?.let { declaredTraitAsts["$curSubpkg.$it"] ?: declaredTraitAsts[it] }
                            for ((method, specPair) in borrowedSliceReceiverMethodSpecs(item, sliceTraitDecl)) {
                                borrowedSliceMethods
                                    .getOrPut(method, ::mutableListOf)
                                    .add(BorrowedSliceMethodSpec(sliceElement, curSubpkg, specPair.first, specPair.second))
                            }
                            if (sliceTraitDecl != null && sliceTraitKt in selfParameterizedTraits) {
                                recordCompanionExtensionSubpkg("List", "as$sliceTraitKt", curSubpkg, isInstanceMethod = true)
                            }
                        }
                        val rawTrait = item.traitPath?.path?.lastIdentText()
                        if (rawTrait == "Deref") {
                            val dOwnerKt = extractUnwrappedNominalOwnerName(item.selfType)
                            if (dOwnerKt != null) {
                                val ownerTypeParams = extractImplSelfOwnerTypeParams(item.selfType, item.generics)
                                val targetSyn =
                                    item.items
                                        .filterIsInstance<ImplItem.AssocType>()
                                        .firstOrNull { it.ident.toString().removePrefix("r#") == "Target" }
                                        ?.ty
                                        ?: item.items
                                            .filterIsInstance<ImplItem.Fn>()
                                            .firstOrNull {
                                                it.sig.ident
                                                    .toString()
                                                    .removePrefix("r#") == "deref"
                                            }?.sig
                                            ?.output
                                            ?.let { (it as? ReturnType.TypeReturn)?.ty }
                                val targetRendered = targetSyn?.let { renderDerefSynTypeQuick(it, ownerTypeParams.toSet()) }
                                if (targetRendered != null && targetRendered != "Self.Target") {
                                    val dSelfSegs =
                                        (unwrapSynType(item.selfType) as? SynType.Path)
                                            ?.path
                                            ?.segments
                                            ?.toList()
                                            .orEmpty()
                                    val dScopedOwner =
                                        if (dSelfSegs.size >= 2) {
                                            val resolvedSub = resolveRelativeTokenSubpkg(curSubpkg, dSelfSegs.dropLast(1).map { it.cleanIdent() })
                                            ownersByScopedKey[if (resolvedSub.isEmpty()) dOwnerKt else "$resolvedSub.$dOwnerKt"]
                                        } else {
                                            ownersByScopedKey[if (curSubpkg.isEmpty()) dOwnerKt else "$curSubpkg.$dOwnerKt"]
                                                ?: ownersBySimple[dOwnerKt]?.singleOrNull()
                                        }
                                    val dOwnerSub = dScopedOwner?.subpkg ?: curSubpkg
                                    val spec = CrateDerefTargetSpec(ownerTypeParams, targetRendered)
                                    val dScopedKey = if (dOwnerSub.isEmpty()) dOwnerKt else "$dOwnerSub.$dOwnerKt"
                                    derefTargetSpecs.putIfMissing(dScopedKey, spec)
                                    if (ownersBySimple[dOwnerKt]?.size == 1 || dOwnerSub == curSubpkg) {
                                        derefTargetSpecs.putIfMissing(dOwnerKt, spec)
                                    }
                                }
                            }
                        }

                        val hasAnyReceiverlessInherentFn =
                            rawTrait == null &&
                                item.items.any { m ->
                                    m is ImplItem.Fn &&
                                        !implItemHasDocOnlyCfg(m) &&
                                        m.sig.inputs.none { it is FnArg.Receiver }
                                }
                        if (hasAnyReceiverlessInherentFn) {
                            val owner = localTypeIdentity(nominalPath(item.selfType))?.takeIf { it in declaredNominalTypes }
                            if (owner != null) {
                                for (member in item.items.filterIsInstance<ImplItem.Fn>()) {
                                    if (!implItemHasDocOnlyCfg(member) && !member.sig.hasSelfReceiver()) {
                                        inherentStaticMethods += owner to member.sig.cleanFnName()
                                    }
                                }
                            }
                        }
                        val hasAnyFn =
                            item.items.any { m -> m is ImplItem.Fn && !implItemHasDocOnlyCfg(m) }
                        val hasAnyConst =
                            item.items.any { m -> m is ImplItem.Const && !implItemHasDocOnlyCfg(m) }
                        if (hasAnyFn || hasAnyConst || rawTrait != null) {
                            val cOwnerKt = resolveImplSelfTargetOwnerKt(item.selfType)
                            val implGenNames = item.generics.kotlinTypeParamNames().toSet()
                            val selfArgs = unwrapSynType(item.selfType).unqualifiedPath()?.singleSegment()?.arguments
                            val localOwnerGenerics =
                                if (cOwnerKt != null && selfArgs != null) {
                                    val ownerKey = if (curSubpkg.isEmpty()) cOwnerKt else "$curSubpkg.$cOwnerKt"
                                    val onlyReceiverlessFns =
                                        hasAnyReceiverlessInherentFn && item.items.none { it is ImplItem.Fn && it.sig.hasSelfReceiver() }
                                    ownersByScopedKey[ownerKey]
                                        ?.takeIf { it.fileIdx == fileIdx }
                                        ?.generics
                                        ?.takeIf { generics ->
                                            matchesUnspecializedOwnerGenerics(selfArgs, generics, onlyReceiverlessFns) &&
                                                generics.kotlinTypeParamNames().containsAll(implGenNames)
                                        }
                                } else {
                                    null
                                }
                            // Match the emitter's owner-relative bounds so repeated constraints do not register member imports.
                            val declaredTraitSimpleNames = declaredTraitAsts.keys.mapTo(hashSetOf()) { it.substringAfterLast('.') }
                            val hasExtraImplBounds =
                                declaresExtraNonImplicitImplTraitBounds(item, localOwnerGenerics ?: Generics()) { path ->
                                    val bound = path.lastKotlinTypeName()
                                    bound != null &&
                                        bound in RUST_STD_IMPLICIT_SUPERTRAITS &&
                                        bound !in fileLocalOwners &&
                                        (rawTrait == null || bound !in declaredTraitSimpleNames)
                                }
                            val attachesLocally =
                                localOwnerGenerics != null && (!hasExtraImplBounds || hasAnyReceiverlessInherentFn)
                            if (rawTrait == null && cOwnerKt != null && attachesLocally) {
                                val owner = if (curSubpkg.isEmpty()) cOwnerKt else "$curSubpkg.$cOwnerKt"
                                for (method in item.items.filterIsInstance<ImplItem.Fn>()) {
                                    if (method.vis !is Visibility.Public || !method.sig.hasSelfReceiver() || implItemHasDocOnlyCfg(method)) continue
                                    val error = resultErrorPath(method.sig, item.generics) ?: continue
                                    methodResultErrorCandidates.getOrPut(owner to method.sig.cleanFnName(), ::mutableListOf).add(error)
                                }
                            }
                            if (rawTrait != null) {
                                val traitKtForOverride = rustTypeIdentToKotlin(rawTrait)
                                for (memberItem in item.items) {
                                    if (memberItem is ImplItem.Fn && !implItemHasDocOnlyCfg(memberItem) && memberItem.sig.hasSelfReceiver()) {
                                        overriddenTraitMethods.getOrPut(traitKtForOverride, ::linkedSetOf).add(memberItem.sig.cleanFnName())
                                    }
                                }
                            }
                            if (rawTrait != null && !attachesLocally) {
                                val traitKt = rustTypeIdentToKotlin(rawTrait)
                                val selfDesc = describeScannerImplSelf(item.selfType)
                                if (traitKt.isNotEmpty() && selfDesc.isNotEmpty()) {
                                    standaloneTraitImplSubpackages.getOrPut(traitKt to selfDesc) { curSubpkg }
                                    val formatterConstParams =
                                        if (traitKt in FMT_TRAIT_NAMES) {
                                            item.generics.params
                                                .toList()
                                                .filterIsInstance<GenericParam.ConstParam>()
                                                .mapTo(hashSetOf()) { it.ident.cleanIdent() }
                                        } else {
                                            emptySet()
                                        }
                                    val formatterSelfDesc =
                                        if (formatterConstParams.isEmpty()) {
                                            selfDesc
                                        } else {
                                            describeFormatterReceiver(
                                                item.selfType,
                                                { arg -> unwrapSynType(arg.type).unqualifiedPath()?.singleSegment()?.cleanIdent() in formatterConstParams },
                                                ::describeScannerImplSelf,
                                            )
                                        }
                                    for (memberItem in item.items) {
                                        if (memberItem is ImplItem.Fn && !implItemHasDocOnlyCfg(memberItem)) {
                                            val ktFn = rustFunctionIdentToKotlin(memberItem.sig.ident.toString())
                                            if (memberItem.sig.hasSelfReceiver()) {
                                                standaloneTraitImplReceiverMethods += Triple(traitKt, selfDesc, ktFn)
                                                if (ktFn == "fmt" && formatterSelfDesc != selfDesc) {
                                                    standaloneTraitImplSubpackages.getOrPut(traitKt to formatterSelfDesc) { curSubpkg }
                                                    standaloneTraitImplReceiverMethods += Triple(traitKt, formatterSelfDesc, ktFn)
                                                }
                                            } else {
                                                val baseStandaloneKtName =
                                                    if (traitKt.equals(ktFn, ignoreCase = true)) {
                                                        "$ktFn$selfDesc"
                                                    } else {
                                                        "${traitKt.replaceFirstChar { it.lowercase() }}${ktFn.replaceFirstChar { it.uppercase() }}$selfDesc"
                                                    }
                                                val standaloneKtName =
                                                    if (traitKt == "From" &&
                                                        ktFn == "from" &&
                                                        memberItem.sig.inputs.size == 1 &&
                                                        !seenStandaloneFromKeys.add(curSubpkg to baseStandaloneKtName)
                                                    ) {
                                                        val traitArgSuffix =
                                                            (
                                                                item.traitPath
                                                                    ?.path
                                                                    ?.segments
                                                                    ?.toList()
                                                                    ?.lastOrNull()
                                                                    ?.arguments as? PathArguments.AngleBracketed
                                                            )?.args
                                                                ?.toList()
                                                                ?.mapNotNull { (it as? GenericArgument.TypeArg)?.type?.let(::describeScannerImplSelf) }
                                                                ?.joinToString("")
                                                                .orEmpty()
                                                        if (traitArgSuffix.isNotEmpty()) "$baseStandaloneKtName$traitArgSuffix" else baseStandaloneKtName
                                                    } else {
                                                        baseStandaloneKtName
                                                    }
                                                registerSymbol(standaloneKtName, curSubpkg)
                                                recordStandaloneStaticMethod(item, memberItem, standaloneKtName)
                                                implementedFunctions[implementedFunctionKey(curSubpkg, item, memberItem.sig.cleanFnName())] = standaloneKtName
                                                crateStandaloneTraitFnCandidates
                                                    .getOrPut(standaloneKtName) { mutableListOf() }
                                                    .add(
                                                        CrateStandaloneTraitFnSpec(
                                                            sig = memberItem.sig,
                                                            block = memberItem.block,
                                                            implGenerics = item.generics,
                                                            implSelfType = item.selfType,
                                                            sourceSubpkg = curSubpkg,
                                                            nominalFromEndpoints =
                                                                if (traitKt == "From" && ktFn == "from") standaloneFromEndpoints(item, memberItem) else null,
                                                        ),
                                                    )
                                            }
                                        }
                                    }
                                }
                            }
                            val selfRefSliceU8 =
                                (unwrapSynType(item.selfType) as? SynType.Reference)?.let { refTy ->
                                    refTy.mutability == null &&
                                        (unwrapSynType(refTy.elem) as? SynType.Slice)?.let { sl ->
                                            (unwrapSynType(sl.elem) as? SynType.Path)?.path?.lastIdentText() == "u8"
                                        } == true
                                } == true
                            if (selfRefSliceU8) {
                                for (memberItem in item.items) {
                                    if (memberItem is ImplItem.Fn && !implItemHasDocOnlyCfg(memberItem) && memberItem.sig.hasSelfReceiver()) {
                                        val ktFn = rustMethodIdentToKotlin(memberItem.sig.cleanFnName())
                                        if (ktFn !in crateWritableByteSliceExtMethodSubpkgs) {
                                            crateWritableByteSliceExtMethodSubpkgs[ktFn] = curSubpkg
                                        }
                                    }
                                }
                            }
                            if (rawTrait == "Hash" && unwrapSynType(item.selfType) is SynType.Slice) {
                                val hasEarlierListTupleHash =
                                    items
                                        .takeWhile { it !== item }
                                        .any { prev ->
                                            when (prev) {
                                                is Item.Impl ->
                                                    !itemHasDocOnlyCfg(prev) &&
                                                        prev.traitPath?.path?.lastCleanIdent() == "Hash" &&
                                                        (unwrapSynType(prev.selfType) as? SynType.Tuple)?.elems?.len()?.let { it >= 4 } == true
                                                is Item.Macro ->
                                                    !itemHasDocOnlyCfg(prev) &&
                                                        prev.mac.path
                                                            .lastCleanIdent()
                                                            ?.contains("tuple", ignoreCase = true) == true
                                                else -> false
                                            }
                                        }
                                val sliceHashKt = if (hasEarlierListTupleHash) "hashFromTSlice" else "hash"
                                recordCompanionExtensionSubpkg("List", sliceHashKt, curSubpkg, isInstanceMethod = true)
                            }
                            if (cOwnerKt != null && !attachesLocally && cOwnerKt !in implGenNames) {
                                val explicitMethodRawNames = hashSetOf<String>()
                                for (memberItem in item.items) {
                                    when (memberItem) {
                                        is ImplItem.Fn -> {
                                            if (implItemHasDocOnlyCfg(memberItem)) continue
                                            val hasRecv = memberItem.sig.inputs.any { it is FnArg.Receiver }
                                            if (rawTrait != null && !hasRecv && (rawTrait !in standaloneCompanionTraits || hasExtraImplBounds)) continue
                                            explicitMethodRawNames += memberItem.sig.cleanFnName()
                                            val rawFn = memberItem.sig.cleanFnName()
                                            val ktFn = rustFunctionIdentToKotlin(memberItem.sig.ident.toString())
                                            val effectiveKtFn =
                                                if (rawTrait == "Hash" &&
                                                    rawFn == "hash" &&
                                                    blockCallsSelfSameNameMethodOrUfcs(memberItem.block, rawFn)
                                                ) {
                                                    "${ktFn}Hash"
                                                } else {
                                                    ktFn
                                                }
                                            if (hasRecv || rawTrait !in setOf("From", "TryFrom", "FromStr", "Default", "FromIterator")) {
                                                recordCompanionExtensionSubpkg(cOwnerKt, effectiveKtFn, curSubpkg, isInstanceMethod = hasRecv)
                                            }
                                            if (rawTrait != null && cOwnerKt == "Option") {
                                                val optSeg =
                                                    (unwrapSynType(item.selfType) as? SynType.Path)
                                                        ?.path
                                                        ?.segments
                                                        ?.toList()
                                                        ?.lastOrNull()
                                                val innerTy =
                                                    (optSeg?.arguments as? PathArguments.AngleBracketed)
                                                        ?.args
                                                        ?.toList()
                                                        ?.filterIsInstance<GenericArgument.TypeArg>()
                                                        ?.firstOrNull()
                                                        ?.type
                                                val innerKt = innerTy?.let(::extractUnwrappedNominalOwnerName)
                                                if (innerKt != null && innerKt !in implGenNames) {
                                                    val nullableFn = "${effectiveKtFn}Nullable"
                                                    companionExtensionSubpackages.getOrPut("$innerKt.$nullableFn") { mutableListOf() }.let { list ->
                                                        if (curSubpkg !in list) list += curSubpkg
                                                    }
                                                    if (hasRecv) instanceMethodKeys += "$innerKt.$nullableFn"
                                                }
                                            }
                                        }
                                        is ImplItem.Const -> {
                                            if (implItemHasDocOnlyCfg(memberItem)) continue
                                            val ktConst = rustConstIdentToKotlin(memberItem.ident.toString())
                                            recordCompanionExtensionSubpkg(cOwnerKt, ktConst, curSubpkg, isInstanceMethod = false)
                                        }
                                        else -> Unit
                                    }
                                }
                                if (rawTrait != null) {
                                    val traitKt = rustTypeIdentToKotlin(rawTrait)
                                    val ownerKeyForIter = if (curSubpkg.isEmpty()) cOwnerKt else "$curSubpkg.$cOwnerKt"
                                    val ownerInSameFile = ownersByScopedKey[ownerKeyForIter]?.fileIdx == fileIdx
                                    val traitDecl = declaredTraitAsts["$curSubpkg.$traitKt"] ?: declaredTraitAsts[traitKt]
                                    val isConditionalTraitAdapter =
                                        traitKt in setOf("Iterator", "DoubleEndedIterator") ||
                                            (
                                                traitDecl != null &&
                                                    (
                                                        item.generics.whereClause != null ||
                                                            item.generics.params.toList().any { p ->
                                                                p is GenericParam.TypeParam && p.bounds.toList().isNotEmpty()
                                                            }
                                                    )
                                            )
                                    if ((isConditionalTraitAdapter && ownerInSameFile) ||
                                        (traitDecl != null && traitKt in selfParameterizedTraits && cOwnerKt !in fileLocalOwners)
                                    ) {
                                        if (unwrapSynType(item.selfType) !is SynType.Reference &&
                                            item.generics.params
                                                .toList()
                                                .none { it is GenericParam.ConstParam }
                                        ) {
                                            recordCompanionExtensionSubpkg(cOwnerKt, "as$traitKt", curSubpkg, isInstanceMethod = true)
                                        }
                                    }
                                    val registersDefaultForwardersForLocalOwner =
                                        traitDecl != null &&
                                            traitKt !in selfParameterizedTraits &&
                                            traitDecl.generics.params
                                                .toList()
                                                .none { it is GenericParam.ConstParam }
                                    if (traitDecl != null && (cOwnerKt !in fileLocalOwners || registersDefaultForwardersForLocalOwner)) {
                                        for (tItem in traitDecl.items) {
                                            if (tItem !is TraitItem.Fn || traitItemHasDocOnlyCfg(tItem)) continue
                                            val blk = tItem.default ?: continue
                                            if (!tItem.sig.hasSelfReceiver()) continue
                                            val rawFn = tItem.sig.cleanFnName()
                                            if (rawFn in explicitMethodRawNames) continue
                                            val ktFn = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
                                            recordCompanionExtensionSubpkg(cOwnerKt, ktFn, curSubpkg, isInstanceMethod = true)
                                            if (tItem.sig.generics.params
                                                    .any { it is GenericParam.TypeParam }
                                            ) {
                                                val methodTuple = Triple(tItem.sig, blk, Generics())
                                                crateImplMethodAstCandidates
                                                    .getOrPut(cOwnerKt to rawFn) { mutableListOf() }
                                                    .add(methodTuple)
                                                if (curSubpkg.isNotEmpty()) {
                                                    crateImplMethodAstCandidates
                                                        .getOrPut("$curSubpkg.$cOwnerKt" to rawFn) { mutableListOf() }
                                                        .add(methodTuple)
                                                }
                                            }
                                        }
                                    }
                                }
                            } else if (cOwnerKt != null &&
                                attachesLocally &&
                                rawTrait == null &&
                                cOwnerKt !in implGenNames &&
                                implGenNames.isNotEmpty()
                            ) {
                                for (memberItem in item.items) {
                                    if (memberItem !is ImplItem.Fn || implItemHasDocOnlyCfg(memberItem)) continue
                                    if (!memberItem.sig.hasSelfReceiver()) continue
                                    val fnOwnTps =
                                        memberItem.sig.generics
                                            .kotlinTypeParamNames()
                                            .toSet()
                                    val promotesToTopLevel =
                                        memberItem.sig.generics.whereClause
                                            ?.predicates
                                            ?.toList()
                                            .orEmpty()
                                            .any { pred ->
                                                if (pred !is WherePredicate.TypePredicate) return@any false
                                                val seg = unwrapSynType(pred.boundedTy).unqualifiedPath()?.singleSegment() ?: return@any false
                                                val tpKt = rustTypeIdentToKotlin(seg.ident.toString())
                                                tpKt in implGenNames &&
                                                    tpKt !in fnOwnTps &&
                                                    pred.bounds.toList().any { bound ->
                                                        if (bound !is TypeParamBound.Trait || bound.maybe != null) return@any false
                                                        val rawBound = bound.path.lastCleanIdent() ?: return@any false
                                                        rawBound !in IGNORED_TRAIT_BOUNDS && rawBound !in RUST_STD_IMPLICIT_SUPERTRAITS
                                                    }
                                            }
                                    if (promotesToTopLevel) {
                                        val ktFn = rustFunctionIdentToKotlin(memberItem.sig.ident.toString())
                                        recordCompanionExtensionSubpkg(cOwnerKt, ktFn, curSubpkg, isInstanceMethod = true)
                                    }
                                }
                            }
                        }
                        val ptrSelf = unwrapSynType(item.selfType) as? SynType.Ptr
                        val ptrElemTpRaw =
                            ptrSelf
                                ?.let { unwrapSynType(it.elem) as? SynType.Path }
                                ?.takeIf { it.qself == null && it.path.segments.len() == 1 }
                                ?.path
                                ?.lastCleanIdent()
                        if (item.traitPath != null &&
                            ptrElemTpRaw != null &&
                            item.generics.params.any { it is GenericParam.TypeParam && it.ident.cleanIdent() == ptrElemTpRaw }
                        ) {
                            for (memberItem in item.items) {
                                if (memberItem !is ImplItem.Const || implItemHasDocOnlyCfg(memberItem)) continue
                                val constPath = (unwrapExprParens(memberItem.expr) as? Expr.Path)?.takeIf { it.qself == null } ?: continue
                                val segs = constPath.path.segments.toList()
                                val targetConst = segs.getOrNull(1)?.cleanIdent() ?: continue
                                if (segs.size == 2 &&
                                    segs[0].cleanIdent() == ptrElemTpRaw &&
                                    targetConst.all { it.isUpperCase() || it.isDigit() || it == '_' }
                                ) {
                                    pointerTraitConstDelegations.putIfMissing(
                                        rustConstIdentToKotlin(memberItem.ident.cleanIdent()),
                                        rustConstIdentToKotlin(targetConst),
                                    )
                                }
                            }
                        }

                        val dynObjSelf = unwrapSynType(item.selfType) as? SynType.TraitObject
                        if (dynObjSelf != null && item.traitPath != null) {
                            val dynPrincipalKt =
                                dynObjSelf.bounds
                                    .toList()
                                    .filterIsInstance<TypeParamBound.Trait>()
                                    .firstNotNullOfOrNull { it.path.lastKotlinTypeName() }
                            val traitKtForDyn = item.traitPath?.path?.lastKotlinTypeName()
                            if (dynPrincipalKt != null && traitKtForDyn != null) {
                                val explicitDynRawFns = hashSetOf<String>()
                                for (memberItem in item.items) {
                                    if (memberItem !is ImplItem.Fn || implItemHasDocOnlyCfg(memberItem)) continue
                                    val rawFn = memberItem.sig.cleanFnName()
                                    explicitDynRawFns += rawFn
                                    val ktFn = rustFunctionIdentToKotlin(memberItem.sig.ident.toString())
                                    val retTy =
                                        rawFnReturnTypes["$traitKtForDyn.$ktFn"]
                                            ?: rawFnReturnTypes["$curSubpkg.$traitKtForDyn.$ktFn"]
                                    if (!retTy.isNullOrEmpty()) {
                                        recordAgreedReturnType("$dynPrincipalKt.$ktFn", retTy)
                                        if (curSubpkg.isNotEmpty()) {
                                            recordAgreedReturnType("$curSubpkg.$dynPrincipalKt.$ktFn", retTy)
                                        }
                                    }
                                }
                                val dynTraitDecl =
                                    declaredTraitAsts["$curSubpkg.$traitKtForDyn"] ?: declaredTraitAsts[traitKtForDyn]
                                if (dynTraitDecl != null) {
                                    for (tItem in dynTraitDecl.items) {
                                        if (tItem !is TraitItem.Fn || traitItemHasDocOnlyCfg(tItem)) continue
                                        if (tItem.default == null || tItem.sig.hasSelfReceiver()) continue
                                        val rawFn = tItem.sig.cleanFnName()
                                        if (rawFn in explicitDynRawFns) continue
                                        val ktFn = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
                                        val retTy =
                                            rawFnReturnTypes["$traitKtForDyn.$ktFn"]
                                                ?: rawFnReturnTypes["$curSubpkg.$traitKtForDyn.$ktFn"]
                                        if (!retTy.isNullOrEmpty()) {
                                            recordAgreedReturnType("$dynPrincipalKt.$ktFn", retTy)
                                            if (curSubpkg.isNotEmpty()) {
                                                recordAgreedReturnType("$curSubpkg.$dynPrincipalKt.$ktFn", retTy)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        val traitPath = item.traitPath?.path ?: continue
                        val traitRawName = traitPath.lastIdentText() ?: continue
                        val traitKtForNonNom = traitPath.lastKotlinTypeName()
                        if (traitKtForNonNom != null) {
                            val implTpNames =
                                item.generics.params
                                    .toList()
                                    .filterIsInstance<GenericParam.TypeParam>()
                                    .mapTo(hashSetOf()) { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                            traitImplSelfTypes.getOrPut(traitKtForNonNom) { mutableListOf() }.add(item.selfType to implTpNames)
                            if (unwrapSynType(item.selfType) is SynType.Tuple) {
                                val hasSelfTraitBound =
                                    item.generics.params.toList().any { gp ->
                                        gp is GenericParam.TypeParam &&
                                            gp.bounds.toList().any { b ->
                                                b is TypeParamBound.Trait && b.maybe == null && b.path.lastKotlinTypeName() == traitKtForNonNom
                                            }
                                    } ||
                                        item.generics.whereClause?.predicates?.toList().orEmpty().any { pred ->
                                            pred is WherePredicate.TypePredicate &&
                                                pred.bounds.toList().any { b ->
                                                    b is TypeParamBound.Trait && b.maybe == null && b.path.lastKotlinTypeName() == traitKtForNonNom
                                                }
                                        }
                                if (hasSelfTraitBound) {
                                    recursiveTupleBoundTraits += traitKtForNonNom
                                }
                            }
                            if (!isNonNominalImplSelfType(item.selfType, implTpNames) &&
                                extractUnwrappedNominalOwnerName(item.selfType) in fileNominalNames[fileIdx].orEmpty()
                            ) {
                                traitsWithSameFileNominalImpl += traitKtForNonNom
                            }
                            recordImplAssocTypeMetadata(
                                item = item,
                                traitKt = traitKtForNonNom,
                                implTpNames = implTpNames,
                                curSubpkg = curSubpkg,
                            )
                        }
                        if (traitRawName == "From") {
                            val ownerKt = (item.selfType as? SynType.Path)?.path?.lastKotlinTypeName()
                            val traitLastSeg = traitPath.segments.toList().lastOrNull()
                            val fromTy =
                                (traitLastSeg?.arguments as? PathArguments.AngleBracketed)
                                    ?.args
                                    ?.toList()
                                    ?.filterIsInstance<GenericArgument.TypeArg>()
                                    ?.firstOrNull()
                                    ?.type
                            val unwrappedFromRef = fromTy?.let(::unwrapSynType)
                            val isMutFromRef = (unwrappedFromRef as? SynType.Reference)?.mutability != null
                            val fromSimple =
                                when (val uFrom = (unwrappedFromRef as? SynType.Reference)?.elem?.let(::unwrapSynType) ?: unwrappedFromRef) {
                                    is SynType.Path ->
                                        if (uFrom.path.lastIdentText() == "str") {
                                            "String"
                                        } else {
                                            uFrom.path.lastKotlinTypeName()
                                        }
                                    is SynType.Slice ->
                                        if (isMutFromRef) {
                                            "MutableList"
                                        } else {
                                            "List"
                                        }
                                    is SynType.Array -> {
                                        val elemRaw = (unwrapSynType(uFrom.elem) as? SynType.Path)?.path?.lastIdentText()
                                        when (elemRaw) {
                                            "u8" -> "UByteArray"
                                            "u16" -> "UShortArray"
                                            "u32" -> "UIntArray"
                                            "u64" -> "ULongArray"
                                            "i8" -> "ByteArray"
                                            "i16" -> "ShortArray"
                                            "i32" -> "IntArray"
                                            "i64" -> "LongArray"
                                            "f32" -> "FloatArray"
                                            "f64" -> "DoubleArray"
                                            "bool" -> "BooleanArray"
                                            "char" -> "CharArray"
                                            else -> if (isMutFromRef) "MutableList" else "List"
                                        }
                                    }
                                    else -> null
                                }
                            if (ownerKt != null && fromSimple != null) {
                                fromImplPairs += ownerKt to fromSimple
                            }
                            if (fromTy != null) recordNominalCompanionFrom(item, traitPath, fromTy, items, curSubpkg)
                        }
                        if (traitRawName in IGNORED_TRAIT_BOUNDS || isSealedMarkerPath(traitPath)) continue
                        val traitKt = traitPath.lastKotlinTypeName() ?: continue
                        val traitDecl =
                            declaredTraitAsts["$curSubpkg.$traitKt"]
                                ?: declaredTraitAsts[traitKt]
                                ?: continue
                        val traitSubpkg =
                            declaredTraitSubpkgs["$curSubpkg.$traitKt"]
                                ?: declaredTraitSubpkgs[traitKt]
                                ?: curSubpkg
                        if (traitDecl.generics.params
                                .toList()
                                .isNotEmpty()
                        ) {
                            continue
                        }
                        if (traitDefaultlessAssocTypes["$traitSubpkg.$traitKt"]?.isNotEmpty() == true ||
                            traitDefaultlessAssocTypes[traitKt]?.isNotEmpty() == true
                        ) {
                            continue
                        }
                        if (item.generics.whereClause != null) continue
                        if (item.generics.params.toList().any {
                                it is GenericParam.ConstParam ||
                                    (it is GenericParam.TypeParam && it.bounds.toList().isNotEmpty())
                            }
                        ) {
                            continue
                        }
                        val ownerKt = extractUnwrappedNominalOwnerName(item.selfType) ?: continue
                        if (ownerKt in fileNominalNames[fileIdx].orEmpty()) continue
                        val selfPathSegs =
                            (unwrapSynType(item.selfType) as? SynType.Path)
                                ?.path
                                ?.segments
                                ?.toList()
                                .orEmpty()
                        val scopedOwner =
                            if (selfPathSegs.size >= 2) {
                                val resolvedSub = resolveRelativeTokenSubpkg(curSubpkg, selfPathSegs.dropLast(1).map { it.cleanIdent() })
                                val key = if (resolvedSub.isEmpty()) ownerKt else "$resolvedSub.$ownerKt"
                                ownersByScopedKey[key]
                            } else {
                                null
                            } ?: ownersBySimple[ownerKt]?.singleOrNull()
                                ?: continue
                        if (scopedOwner.fileIdx == fileIdx) continue
                        if (scopedOwner.generics.params.size != item.generics.params.size) continue
                        val traitIsPublic = traitDecl.vis is Visibility.Public || traitDecl.vis is Visibility.Restricted
                        if (scopedOwner.isPublic && !traitIsPublic) continue
                        val implFnNames =
                            item.items
                                .filterIsInstance<ImplItem.Fn>()
                                .mapTo(hashSetOf()) { rustFunctionIdentToKotlin(it.sig.ident.toString()) }
                        val traitSupported =
                            traitDecl.items.all { tItem ->
                                when {
                                    tItem is TraitItem.AssocType -> tItem.default != null
                                    tItem is TraitItem.Const -> tItem.default != null
                                    tItem is TraitItem.Fn ->
                                        tItem.sig.generics.params
                                            .isEmpty() &&
                                            if (tItem.sig.hasSelfReceiver()) {
                                                tItem.default != null || rustFunctionIdentToKotlin(tItem.sig.ident.toString()) in implFnNames
                                            } else {
                                                tItem.default != null
                                            }
                                    else -> true
                                }
                            }
                        var superTraitsSupported = true
                        val superQueue = ArrayDeque(traitDecl.supertraits.toList())
                        val visitedSupertraits = linkedSetOf(traitKt)
                        while (superQueue.isNotEmpty()) {
                            val bound = superQueue.removeFirst()
                            if (bound !is TypeParamBound.Trait || bound.maybe != null) continue
                            val superKt = bound.path.lastKotlinTypeName() ?: continue
                            if (!visitedSupertraits.add(superKt)) continue
                            val superDecl =
                                declaredTraitAsts["$traitSubpkg.$superKt"]
                                    ?: declaredTraitAsts[superKt]
                                    ?: declaredTraitAsts.entries.firstOrNull { it.key.endsWith(".$superKt") }?.value
                                    ?: continue
                            val superHasAbstractMember =
                                superDecl.items.any { stItem ->
                                    when {
                                        stItem is TraitItem.AssocType -> stItem.default == null
                                        stItem is TraitItem.Const -> stItem.default == null
                                        stItem is TraitItem.Fn -> stItem.default == null
                                        else -> false
                                    }
                                }
                            if (superHasAbstractMember) {
                                superTraitsSupported = false
                                break
                            }
                            superQueue.addAll(superDecl.supertraits.toList())
                        }
                        if (!traitSupported || !superTraitsSupported) continue
                        val spec =
                            CrossFileTraitImplSpec(
                                ownerSimpleName = ownerKt,
                                ownerSubpkg = scopedOwner.subpkg,
                                traitSimpleName = traitKt,
                                traitSubpkg = traitSubpkg,
                                implSubpkg = curSubpkg,
                            )
                        val scopedOwnerKey = if (scopedOwner.subpkg.isEmpty()) ownerKt else "${scopedOwner.subpkg}.$ownerKt"
                        crossFileTraitImpls.getOrPut(scopedOwnerKey) { mutableListOf() }.let { list ->
                            if (spec !in list) list += spec
                        }
                        if (ownersBySimple[ownerKt]?.size == 1) {
                            crossFileTraitImpls.getOrPut(ownerKt) { mutableListOf() }.let { list ->
                                if (spec !in list) list += spec
                            }
                        }
                    }
                    is Item.Mod -> {
                        val content = item.content
                        if (content is ModContent.Inline && !(skipCfgTestMods && hasCfgTestModAttribute(item.attrs))) {
                            val modKt = rustModuleIdentToKotlin(item.ident.cleanIdent().replace('-', '_'))
                            val childSubpkg =
                                if (item in splitMods && modKt.isNotEmpty()) {
                                    if (curSubpkg.isEmpty()) modKt else "$curSubpkg.$modKt"
                                } else {
                                    curSubpkg
                                }
                            collectImpls(fileIdx, content.items, childSubpkg, splitMods)
                        }
                    }
                    else -> {}
                }
            }
        }

        entries.forEachIndexed { fileIdx, (rootSubpkg, file, splitMods) ->
            collectImpls(fileIdx, file.items, rootSubpkg, splitMods)
        }
        fun resolvePendingAssocSynType(
            ty: SynType,
            selfKeys: List<String>,
            curSubpkg: String,
            visited: MutableSet<String> = hashSetOf(),
        ): Pair<String, String?>? =
            when (val u = unwrapSynType(ty)) {
                is SynType.Path -> {
                    val qself = u.qself
                    if (qself == null) {
                        val segs = u.path.segments.toList()
                        val single = segs.singleOrNull()?.cleanIdent()
                        when {
                            single == "Self" -> selfKeys.firstOrNull()?.let { it to curSubpkg }
                            segs.size == 2 && segs[0].cleanIdent() == "Self" -> {
                                val assocName = rustTypeIdentToKotlin(segs[1].cleanIdent())
                                selfKeys.firstNotNullOfOrNull { ownerAssocTypeTargets[it]?.get(assocName) }
                            }
                            else -> resolveNominalAssocPath(u.path, curSubpkg)
                        }
                    } else {
                        val qOwner = resolvePendingAssocSynType(qself.ty, selfKeys, curSubpkg, visited)?.first ?: return null
                        val remSegs =
                            u.path.segments
                                .toList()
                                .drop(qself.position)
                        val assocRaw = remSegs.lastOrNull()?.cleanIdent() ?: return null
                        val assocKt = rustTypeIdentToKotlin(assocRaw)
                        val traitHint =
                            if (qself.position > 0) {
                                u.path.segments
                                    .toList()
                                    .getOrNull(qself.position - 1)
                                    ?.cleanIdent()
                                    ?.let(::rustTypeIdentToKotlin)
                            } else {
                                null
                            }
                        val guardKey = "${traitHint.orEmpty()}::$qOwner::$assocKt"
                        if (!visited.add(guardKey)) return null
                        traitHint?.let { traitImplAssocTypeTargets["$it::$qOwner::$assocKt"] }
                            ?: ownerAssocTypeTargets[qOwner]?.get(assocKt)
                    }
                }
                else -> resolveAssocTargetSpec(u, curSubpkg)
            }
        var remainingPending = pendingAssocTypeEntries.toList()
        var passes = 0
        while (remainingPending.isNotEmpty() && passes < 8) {
            passes++
            var progressed = false
            val nextRemaining = mutableListOf<PendingAssocTypeEntry>()
            for (entry in remainingPending) {
                val resolved = resolvePendingAssocSynType(entry.synTy, entry.selfKeys, entry.curSubpkg)
                if (resolved != null && resolved.first !in entry.implTpNames) {
                    recordResolvedAssocTarget(entry.traitKt, entry.selfKeys, entry.scopedKey, entry.assocKt, resolved)
                    progressed = true
                } else {
                    nextRemaining += entry
                }
            }
            if (!progressed) break
            remainingPending = nextRemaining
        }
        val crossFileNominalTraits = crossFileTraitImpls.values.flatten().mapTo(hashSetOf()) { it.traitSimpleName }
        for ((traitKt, impls) in traitImplSelfTypes) {
            if (traitKt in declaredTraitSimpleNamesForImpls && impls.isNotEmpty()) {
                val allNonNominal = impls.all { (selfTy, tpNames) -> isNonNominalImplSelfType(selfTy, tpNames) }
                val isCrossFileOptionOnlyTrait =
                    traitKt !in traitsWithSameFileNominalImpl &&
                        traitKt !in crossFileNominalTraits &&
                        traitKt !in supertraitSimpleNames &&
                        impls.any { (selfTy, _) -> isOptionImplSelfType(selfTy) } &&
                        impls.none { (selfTy, tpNames) -> isBlanketTypeParamImplSelfType(selfTy, tpNames) } &&
                        !traitMethodReturnsOwnAssocType(traitKt)
                if ((allNonNominal && traitKt !in recursiveTupleBoundTraits) || isCrossFileOptionOnlyTrait) {
                    nonNominalOnlyTraits += traitKt
                }
            }
        }
        if (!rawAbiMode && crossFileTraitImpls.isNotEmpty()) {
            for (spec in crossFileTraitImpls.values.flatten().distinct()) {
                val traitDecl =
                    declaredTraitAsts["${spec.traitSubpkg}.${spec.traitSimpleName}"]
                        ?: declaredTraitAsts[spec.traitSimpleName]
                        ?: continue
                for (tItem in traitDecl.items) {
                    if (tItem !is TraitItem.Fn) continue
                    val ktFn = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
                    val extKey = "${spec.ownerSimpleName}.$ktFn"
                    val list = companionExtensionSubpackages[extKey] ?: continue
                    if (list.remove(spec.implSubpkg)) {
                        bridgedReceiverExtensions.getOrPut(spec) { linkedSetOf() }.add(extKey)
                    }
                    if (list.isEmpty()) companionExtensionSubpackages.remove(extKey)
                }
            }
        }
    }

    private fun disambiguateScannerTraitArgFnName(ktFn: String, lastSeg: PathSegment?): String {
        if (lastSeg == null) return ktFn
        val angleArgs = (lastSeg.arguments as? PathArguments.AngleBracketed)?.args?.toList()
        val typeArgs = angleArgs?.mapNotNull { (it as? GenericArgument.TypeArg)?.type }.orEmpty()
        if (typeArgs.isNotEmpty()) {
            val suffix = typeArgs.joinToString("") { describeScannerImplSelf(it) }
            if (suffix.isNotEmpty()) return "$ktFn$suffix"
        }
        val traitKt = KotlinNamingPolicy.Default.toTypeIdentifier(lastSeg.ident.toString(), allowRawAbi = rawAbiMode)
        return if (traitKt.isNotEmpty() && !traitKt.equals(ktFn, ignoreCase = true)) "$ktFn$traitKt" else ktFn
    }

    private fun recordFnGenericLiftingSpecs(entries: List<Triple<String, File, Set<Item.Mod>>>) {
        val declaredTraitSimpleNames = declaredTraitAsts.keys.map { it.substringAfterLast('.') }.toSet()
        val seenOwnerInstanceMethodArities = hashSetOf<Triple<String, String, Int>>()
        fun collectFromItems(
            items: List<Item>,
            curSubpkg: String,
            splitInlineMods: Set<Item.Mod>,
        ) {
            // A stored signature may be inspected in another module where its use aliases are not bound.
            val useAliases = SignatureUseAliases(items)
            for (item in items) {
                if (itemHasDocOnlyCfg(item)) continue
                when (item) {
                    is Item.ItemType -> {
                        val name = KotlinNamingPolicy.Default.toTypeIdentifier(item.ident.toString(), allowRawAbi = rawAbiMode)
                        val scopedName = if (curSubpkg.isEmpty()) name else "$curSubpkg.$name"
                        crateTypeNames += item.ident.cleanIdent()
                        for (key in setOf(name, scopedName)) crateTypeAliasCandidates.getOrPut(key) { mutableListOf() }.add(item)
                        val spec = item.projectedTypeAliasSpec() ?: continue
                        projectedTypeAliasCandidates.getOrPut(scopedName) { mutableListOf() }.add(spec)
                    }
                    is Item.Fn -> {
                        val rawIdent = item.sig.ident.toString()
                        val cleanRaw = rawIdent.removePrefix("r#")
                        val ktFn = rustFunctionIdentToKotlin(rawIdent)
                        for (key in setOf(cleanRaw, if (curSubpkg.isEmpty()) cleanRaw else "$curSubpkg.$cleanRaw")) {
                            crateModuleFnCandidates.getOrPut(key) { mutableListOf() }.add(item)
                        }
                        if (!itemHasDocOnlyCfg(item) &&
                            (
                                item.sig.generics.params
                                    .any { it is GenericParam.TypeParam } ||
                                    item.sig.inputs.any { it is FnArg.Typed && unwrapSynType(it.patType.ty) is SynType.ImplTrait }
                            )
                        ) {
                            val signature = useAliases.qualify(item.sig)
                            crateTopFnAstCandidates.getOrPut(cleanRaw) { mutableListOf() }.add(item.copy(sig = signature))
                        }
                        val formalTypeParams =
                            item.sig.generics.params
                                .toList()
                                .filterIsInstance<GenericParam.TypeParam>()
                                .map { rustTypeIdentToKotlin(it.ident.toString()) }
                        val liftedAssocs =
                            collectDefaultlessAssocTypesFromBounds(
                                combinedParams =
                                    item.sig.generics.params
                                        .toList(),
                                ownerWhere = null,
                                fnWhere = item.sig.generics.whereClause,
                                isIgnoredTraitBound = { rawId, ktTrait, path ->
                                    ktTrait !in declaredTraitSimpleNames &&
                                        rawId !in ITERATOR_ASSOC_TRAITS &&
                                        (rawId == "IntoIterator" || path.lastIdentText() in RUST_STD_IMPLICIT_SUPERTRAITS)
                                },
                                lookupDefaultlessAssocs = { ktTrait, _ ->
                                    traitDefaultlessAssocTypes["$curSubpkg.$ktTrait"]?.takeIf { it.isNotEmpty() }
                                        ?: traitDefaultlessAssocTypes[ktTrait]?.takeIf { it.isNotEmpty() }
                                        ?: STDLIB_DEFAULTLESS_ASSOC_TYPES[ktTrait].orEmpty()
                                },
                            )
                        val strippedPtrs = extractStrippedPointerParamTypeParams(item.sig)
                        val witnessTraitFns =
                            buildMap<String, MutableSet<String>> {
                                for (trDecl in declaredTraitAsts.values) {
                                    val trKt = rustTypeIdentToKotlin(trDecl.ident.toString().removePrefix("r#"))
                                    for (tItem in trDecl.items) {
                                        if (tItem is TraitItem.Fn && !traitItemHasDocOnlyCfg(tItem) && !tItem.sig.hasSelfReceiver()) {
                                            getOrPut(trKt) { linkedSetOf() } += tItem.sig.cleanFnName()
                                        }
                                    }
                                }
                            }
                        val strippedOrphans =
                            extractConvertedTypeParams(item.sig) +
                                extractStrippedOrphanTypeParams(item.sig, item.block) +
                                extractDeadPrunedNonNominalTypeParams(
                                    sig = item.sig,
                                    block = item.block,
                                    nonNominalOnlyTraits = nonNominalOnlyTraits,
                                    witnessTraitMethodsByTrait = witnessTraitFns,
                                )
                        val valueArity = item.sig.inputs.count { it is FnArg.Typed }
                        if (formalTypeParams.isNotEmpty() || liftedAssocs.isNotEmpty() || strippedPtrs.isNotEmpty() || strippedOrphans.isNotEmpty()) {
                            val spec =
                                FnGenericLiftingSpec(
                                    formalTypeParams = formalTypeParams,
                                    liftedAssocs = liftedAssocs,
                                    valueArity = valueArity,
                                    strippedPointerParamTypeParams = strippedPtrs,
                                    strippedOrphanTypeParams = strippedOrphans,
                                )
                            fnGenericLiftingSpecs.putScopedAndSimpleIfMissing(curSubpkg, ktFn, spec)
                            if (cleanRaw != ktFn) {
                                fnGenericLiftingSpecs.putScopedAndSimpleIfMissing(curSubpkg, cleanRaw, spec)
                            }
                        }
                    }
                    is Item.Impl -> {
                        val blanketTraitPath = item.traitPath?.path
                        val blanketSelfTpKt = extractBlanketTypeParamImplSelfParam(blanketTraitPath, item.selfType, item.generics)
                        if (blanketTraitPath != null) {
                            val blanketTraitKt = rustTypeIdentToKotlin(blanketTraitPath.lastCleanIdent().orEmpty())
                            if (blanketSelfTpKt == null && blanketTraitKt.isNotEmpty()) {
                                nonBlanketTraitImplNames += blanketTraitKt
                            } else if (blanketSelfTpKt != null && blanketTraitKt.isNotEmpty()) {
                                if (item.items.isEmpty()) {
                                    val traitDecl =
                                        declaredTraitAsts["$curSubpkg.$blanketTraitKt"]
                                            ?: declaredTraitAsts[blanketTraitKt]
                                    if (traitDecl != null) {
                                        for (tItem in traitDecl.items) {
                                            if (tItem !is TraitItem.Fn || traitItemHasDocOnlyCfg(tItem)) continue
                                            if (tItem.sig.hasSelfReceiver()) continue
                                            val defaultBlk = tItem.default ?: continue
                                            val ktFn = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
                                            crateBlanketTraitDefaultFns +=
                                                BlanketTraitDefaultFnSpec(
                                                    traitKt = blanketTraitKt,
                                                    rawFn = tItem.sig.cleanFnName(),
                                                    ktFn = ktFn,
                                                    helperFnName = blanketTraitDefaultFnHelperName(blanketTraitKt, ktFn),
                                                    selfTypeParamKt = blanketSelfTpKt,
                                                    valueArity = tItem.sig.inputs.count { it is FnArg.Typed },
                                                    sig = rewriteBlanketDefaultTraitFnSig(tItem.sig, blanketSelfTpKt),
                                                    block = defaultBlk,
                                                    sourceSubpkg = curSubpkg,
                                                )
                                        }
                                    }
                                } else {
                                    for (m in item.items) {
                                        if (m !is ImplItem.Fn || implItemHasDocOnlyCfg(m)) continue
                                        if (m.sig.hasSelfReceiver()) continue
                                        val ktFn = rustFunctionIdentToKotlin(m.sig.ident.toString())
                                        val helperBase =
                                            if (blanketTraitKt.equals(ktFn, ignoreCase = true)) {
                                                ktFn
                                            } else {
                                                "${blanketTraitKt.replaceFirstChar { it.lowercase() }}${ktFn.replaceFirstChar { it.uppercase() }}"
                                            }
                                        crateBlanketTraitDefaultFns +=
                                            BlanketTraitDefaultFnSpec(
                                                traitKt = blanketTraitKt,
                                                rawFn = m.sig.cleanFnName(),
                                                ktFn = ktFn,
                                                helperFnName = "$helperBase$blanketSelfTpKt",
                                                selfTypeParamKt = blanketSelfTpKt,
                                                valueArity = m.sig.inputs.count { it is FnArg.Typed },
                                                sig = rewriteBlanketDefaultTraitFnSig(m.sig, blanketSelfTpKt),
                                                block = m.block,
                                                sourceSubpkg = curSubpkg,
                                            )
                                    }
                                }
                                for (member in item.items) {
                                    if (member is ImplItem.Const && !implItemHasDocOnlyCfg(member)) {
                                        val memberRaw = member.ident.cleanIdent()
                                        crateBlanketTraitConsts +=
                                            curSubpkg to
                                            BlanketTraitConstSpec(
                                                traitPath = blanketTraitPath,
                                                traitKt = blanketTraitKt,
                                                selfTypeParamKt = blanketSelfTpKt,
                                                implGenerics = item.generics,
                                                implConst = member,
                                                constRaw = memberRaw,
                                                helperFnName = blanketTraitConstHelperFnName(blanketTraitKt, memberRaw),
                                                sourceSubpkg = curSubpkg,
                                            )
                                    }
                                }
                            }
                        }
                        val implOwnerKt = extractUnwrappedNominalOwnerName(item.selfType)
                        if (implOwnerKt != null) {
                            val implTypeParams =
                                item.generics.params
                                    .filterIsInstance<GenericParam.TypeParam>()
                                    .mapTo(hashSetOf()) { it.ident.cleanIdent() }
                            val implTraitKt = item.traitPath?.path?.lastKotlinTypeName()
                            if (implTraitKt != null) {
                                ownerImplementedTraits.getOrPut(implOwnerKt) { linkedSetOf() }.add(implTraitKt)
                                if (curSubpkg.isNotEmpty()) {
                                    ownerImplementedTraits.getOrPut("$curSubpkg.$implOwnerKt") { linkedSetOf() }.add(implTraitKt)
                                }
                            }
                            val ownerTps = extractGenericTypeParamsReferencedInSelfType(item.selfType, item.generics)

                            val hasNonImplicitImplTraitBounds =
                                item.traitPath != null &&
                                    (
                                        item.generics.params.toList().any { gp ->
                                            gp is GenericParam.TypeParam &&
                                                gp.bounds.toList().any { b ->
                                                    b is TypeParamBound.Trait &&
                                                        b.maybe == null &&
                                                        b.path.lastIdentText() !in RUST_STD_IMPLICIT_SUPERTRAITS
                                                }
                                        } ||
                                            item.generics.whereClause
                                                ?.predicates
                                                ?.toList()
                                                .orEmpty()
                                                .any { pred ->
                                                    pred is WherePredicate.TypePredicate &&
                                                        pred.bounds.toList().any { b ->
                                                            b is TypeParamBound.Trait &&
                                                                b.maybe == null &&
                                                                b.path.lastIdentText() !in RUST_STD_IMPLICIT_SUPERTRAITS
                                                        }
                                                }
                                    )

                            fun recordImplFnMetadata(
                                implItem: ImplItem.Fn,
                                fromDirectImplItem: Boolean = true,
                            ) {
                                val rawIdent = implItem.sig.ident.toString()
                                val cleanRaw = rawIdent.removePrefix("r#")
                                val ktFn = rustFunctionIdentToKotlin(rawIdent)
                                if (implItem.sig.hasSelfReceiver()) {
                                    val valArity = implItem.sig.inputs.count { it is FnArg.Typed }
                                    val isCollision =
                                        !implItemHasDocOnlyCfg(implItem) &&
                                            !seenOwnerInstanceMethodArities.add(Triple(implOwnerKt, ktFn, valArity)) &&
                                            item.traitPath != null
                                    val disambigFn =
                                        if (isCollision) {
                                            disambiguateScannerTraitArgFnName(
                                                ktFn,
                                                item.traitPath!!
                                                    .path.segments
                                                    .last(),
                                            )
                                        } else {
                                            ktFn
                                        }
                                    instanceMethodKeys += "$implOwnerKt.$ktFn"
                                    if (curSubpkg.isNotEmpty()) {
                                        instanceMethodKeys += "$curSubpkg.$implOwnerKt.$ktFn"
                                    }
                                    if (disambigFn != ktFn) {
                                        instanceMethodKeys += "$implOwnerKt.$disambigFn"
                                        if (curSubpkg.isNotEmpty()) {
                                            instanceMethodKeys += "$curSubpkg.$implOwnerKt.$disambigFn"
                                        }
                                    }
                                } else if (!implItemHasDocOnlyCfg(implItem) && !hasNonImplicitImplTraitBounds) {
                                    val arity = implItem.sig.inputs.count { it is FnArg.Typed }
                                    companionFnArities.getOrPut("$implOwnerKt.$ktFn") { linkedSetOf() }.add(arity)
                                    if (curSubpkg.isNotEmpty()) {
                                        companionFnArities.getOrPut("$curSubpkg.$implOwnerKt.$ktFn") { linkedSetOf() }.add(arity)
                                    }
                                }
                                val hasImplTraitReturn =
                                    (implItem.sig.output as? ReturnType.TypeReturn)
                                        ?.ty
                                        ?.let(::synTypeContainsImplTrait) == true
                                if (fromDirectImplItem &&
                                    !implItemHasDocOnlyCfg(implItem) &&
                                    (
                                        hasImplTraitReturn ||
                                            implItem.sig.output is ReturnType.TypeReturn ||
                                            implItem.sig.generics.params
                                                .any { it is GenericParam.TypeParam } ||
                                            (implItem.sig.hasSelfReceiver() && ownerTps.isNotEmpty())
                                    )
                                ) {
                                    val signature = useAliases.qualify(implItem.sig, implTypeParams)
                                    val method = Triple(signature, implItem.block, item.generics)
                                    val qualifiedSelf = useAliases.qualifyType(item.selfType, implTypeParams)
                                    crateImplMethodAstCandidates
                                        .getOrPut(implOwnerKt to cleanRaw) { mutableListOf() }
                                        .add(method)
                                    if (curSubpkg.isNotEmpty()) {
                                        crateImplMethodAstCandidates
                                            .getOrPut("$curSubpkg.$implOwnerKt" to cleanRaw) { mutableListOf() }
                                            .add(method)
                                    }
                                    crateImplMethodOverloadCandidates
                                        .getOrPut(implOwnerKt to cleanRaw) { mutableListOf() }
                                        .add(qualifiedSelf to method)
                                    if (ktFn != cleanRaw) {
                                        crateImplMethodAstCandidates
                                            .getOrPut(implOwnerKt to ktFn) { mutableListOf() }
                                            .add(method)
                                        if (curSubpkg.isNotEmpty()) {
                                            crateImplMethodAstCandidates
                                                .getOrPut("$curSubpkg.$implOwnerKt" to ktFn) { mutableListOf() }
                                                .add(method)
                                        }
                                        crateImplMethodOverloadCandidates
                                            .getOrPut(implOwnerKt to ktFn) { mutableListOf() }
                                            .add(qualifiedSelf to method)
                                    }
                                }
                                val prependedOwner = if (!implItem.sig.hasSelfReceiver()) ownerTps else emptyList()
                                val fnTps =
                                    implItem.sig.generics.params
                                        .toList()
                                        .filterIsInstance<GenericParam.TypeParam>()
                                        .map { rustTypeIdentToKotlin(it.ident.toString()) }
                                val formalTypeParams = prependedOwner + fnTps
                                val liftedAssocs =
                                    collectDefaultlessAssocTypesFromBounds(
                                        combinedParams =
                                            implItem.sig.generics.params
                                                .toList(),
                                        ownerWhere = null,
                                        fnWhere = implItem.sig.generics.whereClause,
                                        isIgnoredTraitBound = { rawId, ktTrait, path ->
                                            ktTrait !in declaredTraitSimpleNames &&
                                                rawId !in ITERATOR_ASSOC_TRAITS &&
                                                (rawId == "IntoIterator" || path.lastIdentText() in RUST_STD_IMPLICIT_SUPERTRAITS)
                                        },
                                        lookupDefaultlessAssocs = { ktTrait, _ ->
                                            traitDefaultlessAssocTypes["$curSubpkg.$ktTrait"]?.takeIf { it.isNotEmpty() }
                                                ?: traitDefaultlessAssocTypes[ktTrait]?.takeIf { it.isNotEmpty() }
                                                ?: STDLIB_DEFAULTLESS_ASSOC_TYPES[ktTrait].orEmpty()
                                        },
                                    )
                                val strippedPtrs = extractStrippedPointerParamTypeParams(implItem.sig, prependedOwner)
                                val witnessTraitFns =
                                    buildMap<String, MutableSet<String>> {
                                        for (trDecl in declaredTraitAsts.values) {
                                            val trKt = rustTypeIdentToKotlin(trDecl.ident.toString().removePrefix("r#"))
                                            for (tItem in trDecl.items) {
                                                if (tItem is TraitItem.Fn && !traitItemHasDocOnlyCfg(tItem) && !tItem.sig.hasSelfReceiver()) {
                                                    getOrPut(trKt) { linkedSetOf() } += tItem.sig.cleanFnName()
                                                }
                                            }
                                        }
                                    }
                                val strippedOrphans =
                                    extractConvertedTypeParams(implItem.sig) +
                                        extractStrippedOrphanTypeParams(implItem.sig, implItem.block) +
                                        extractDeadPrunedNonNominalTypeParams(
                                            sig = implItem.sig,
                                            block = implItem.block,
                                            nonNominalOnlyTraits = nonNominalOnlyTraits,
                                            ownerGenerics = item.generics,
                                            witnessTraitMethodsByTrait = witnessTraitFns,
                                        )
                                val valueArity = implItem.sig.inputs.count { it is FnArg.Typed }
                                if (formalTypeParams.isNotEmpty() || liftedAssocs.isNotEmpty() || strippedPtrs.isNotEmpty() || strippedOrphans.isNotEmpty()) {
                                    val spec =
                                        FnGenericLiftingSpec(
                                            formalTypeParams = formalTypeParams,
                                            liftedAssocs = liftedAssocs,
                                            valueArity = valueArity,
                                            strippedPointerParamTypeParams = strippedPtrs,
                                            prependedOwnerTypeParams = prependedOwner,
                                            strippedOrphanTypeParams = strippedOrphans,
                                        )
                                    val ownerKey = "$implOwnerKt.$ktFn"
                                    fnGenericLiftingSpecs.putScopedAndSimpleIfMissing(curSubpkg, ownerKey, spec)
                                    if (cleanRaw != ktFn) {
                                        fnGenericLiftingSpecs.putScopedAndSimpleIfMissing(curSubpkg, "$implOwnerKt.$cleanRaw", spec)
                                    }
                                }
                            }

                            for (implItem in item.items) {
                                when (implItem) {
                                    is ImplItem.Fn -> recordImplFnMetadata(implItem)
                                    is ImplItem.Macro -> {
                                        val macName =
                                            implItem.mac.path
                                                .lastIdentText()
                                                ?.removePrefix("r#")
                                        if (macName != null && macName in activeRules().implExternMethodMacroRulesByName) {
                                            SynAstFragmentParser
                                                .parseNormalizedImplItems(rewriteBodylessExternFnSemisToEmptyBlocks(implItem.mac.tokens.clone()))
                                                ?.filterIsInstance<ImplItem.Fn>()
                                                ?.forEach { recordImplFnMetadata(it, fromDirectImplItem = false) }
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                        }
                    }
                    is Item.Mod -> {
                        val content = item.content
                        if (content is ModContent.Inline && !(skipCfgTestMods && hasCfgTestModAttribute(item.attrs))) {
                            val modKt = rustModuleIdentToKotlin(item.ident.cleanIdent().replace('-', '_'))
                            val childSubpkg =
                                if (item in splitInlineMods && modKt.isNotEmpty()) {
                                    if (curSubpkg.isEmpty()) modKt else "$curSubpkg.$modKt"
                                } else {
                                    curSubpkg
                                }
                            collectFromItems(content.items, childSubpkg, splitInlineMods)
                        }
                    }
                    else -> {}
                }
            }
        }
        for ((subpkg, file, splitMods) in entries) {
            collectFromItems(file.items, subpkg, splitMods)
        }
    }

    private fun synTypeContainsImplTrait(rawTy: SynType): Boolean =
        when (val ty = unwrapSynType(rawTy)) {
            is SynType.ImplTrait -> true
            is SynType.Path ->
                ty.path.segments.toList().any { seg ->
                    (seg.arguments as? PathArguments.AngleBracketed)
                        ?.args
                        ?.toList()
                        ?.any { arg -> arg is GenericArgument.TypeArg && synTypeContainsImplTrait(arg.type) } == true
                }
            is SynType.Reference -> synTypeContainsImplTrait(ty.elem)
            is SynType.Slice -> synTypeContainsImplTrait(ty.elem)
            is SynType.Tuple -> ty.elems.toList().any(::synTypeContainsImplTrait)
            is SynType.Ptr -> synTypeContainsImplTrait(ty.elem)
            is SynType.Array -> synTypeContainsImplTrait(ty.elem)
            else -> false
        }

    private fun resolveTokenTypeScalarKind(
        typeTokens: List<TokenTree>,
        subpkg: String,
        insideExternBlock: Boolean = false,
    ): String? {
        if (typeTokens.isEmpty()) return null
        val cursor = RustTokenCursor(typeTokens)
        val firstCh = cursor.punctCharAt(0)
        if (firstCh == '*' || firstCh == '&') {
            if (rawAbiMode) return if (ptrWidth == 64) "I64" else "I32"
            if (insideExternBlock && firstCh == '*') return "OPAQUE_PTR"
            return null
        }
        val pathIdents = cursor.extractLeadingPathIdents(0).first
        val leaf = cursor.simplePathLeafIdent() ?: return null
        if ((0 until cursor.size).any { cursor.punctCharAt(it) == '<' }) return null
        when (leaf) {
            "isize" -> return "ISIZE"
            "usize" -> return "USIZE"
        }
        val isCoresOwn = pathIdents.size > 1 && pathIdents.first() in setOf("core", "std")
        (SCANNER_RUST_TO_SCALAR_KIND[leaf] ?: if (isCoresOwn) SCANNER_C_ALIAS_TO_SCALAR_KIND[leaf] else cAliasKind(leaf))?.let { return it }
        val ktIdent = KotlinNamingPolicy.Default.toTypeIdentifier(leaf, allowRawAbi = rawAbiMode)
        val scopedKey = if (subpkg.isEmpty()) ktIdent else "$subpkg.$ktIdent"
        if (pathIdents.size > 1) {
            val targetSubpkg = resolveRelativeTokenSubpkg(subpkg, pathIdents.dropLast(1))
            if (targetSubpkg.isEmpty()) {
                if ("" in symbolSubpackages[ktIdent].orEmpty()) {
                    numericKinds[ktIdent]?.let { return it }
                }
                resolveNumericKindAlongPubUse(ktIdent, subpkg)?.let { return it }
                if (subpkg.isNotEmpty()) {
                    resolveNumericKindAlongPubUse(ktIdent, "")?.let { return it }
                }
            } else {
                val targetScopedKey = "$targetSubpkg.$ktIdent"
                numericKinds[targetScopedKey]?.let { return it }
                if (aliasDefaults[targetScopedKey] == "false") return "BOOL"
                resolveNumericKindAlongPubUse(ktIdent, targetSubpkg)?.let { return it }
            }
        }
        numericKinds[scopedKey]?.let { return it }
        resolveNumericKindAlongPubUse(ktIdent, subpkg)?.let { return it }
        numericKinds[ktIdent]?.let { return it }
        if ((aliasDefaults[scopedKey] ?: aliasDefaults[ktIdent]) == "false") return "BOOL"
        return null
    }

    private fun resolveNumericKindAlongPubUse(ktIdent: String, startSubpkg: String): String? {
        if (startSubpkg.isNotEmpty()) {
            numericKinds["$startSubpkg.$ktIdent"]?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val preferSupported =
            startSubpkg.isEmpty() || !isUnsupportedTargetRustRelPath(startSubpkg.replace('.', '/'), cfgProfile)
        val visited = hashSetOf(startSubpkg)
        val queue = ArrayDeque<String>()
        queue += startSubpkg
        val matches = linkedMapOf<String, String>()
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (glob in rawPubUseGlobs[cur].orEmpty()) {
                if (glob.firstOrNull() != "crate") continue
                val nextSub =
                    glob.drop(1).joinToString(".") { rustModuleIdentToKotlin(it.removePrefix("r#").replace('-', '_')) }
                if (!visited.add(nextSub)) continue
                val key = if (nextSub.isEmpty()) ktIdent else "$nextSub.$ktIdent"
                val kind = numericKinds[key]?.takeIf { it.isNotEmpty() }
                if (kind != null) {
                    matches[nextSub] = kind
                }
                if (rawPubUseGlobs[nextSub]?.isNotEmpty() == true) {
                    queue += nextSub
                }
            }
        }
        if (matches.isEmpty()) return null
        val supportedMatches =
            if (preferSupported) {
                matches.keys.filterNot { it.isNotEmpty() && isUnsupportedTargetRustRelPath(it.replace('.', '/'), cfgProfile) }
            } else {
                emptyList()
            }
        val pool = if (supportedMatches.isNotEmpty()) supportedMatches else matches.keys.toList()
        val bestSub =
            if (pool.size == 1) {
                pool[0]
            } else {
                SubpackageAffinityScorer(startSubpkg).pickBest(pool) ?: pool[0]
            }
        return matches[bestSub]
    }

    private fun resolveTokenTypePointerKind(
        typeTokens: List<TokenTree>,
        subpkg: String,
    ): String? {
        if (typeTokens.isEmpty()) return null
        val cursor = RustTokenCursor(typeTokens)
        if (cursor.punctCharAt(0) == '*') {
            return if (cursor.identAt(1) == "mut") "MUT_PTR" else "CONST_PTR"
        }
        val pathIdents = cursor.extractLeadingPathIdents(0).first
        val leaf = cursor.simplePathLeafIdent() ?: return null
        if ((0 until cursor.size).any { cursor.punctCharAt(it) == '<' }) return null
        val ktIdent = KotlinNamingPolicy.Default.toTypeIdentifier(leaf, allowRawAbi = rawAbiMode)
        val aliasSpec =
            if (pathIdents.size > 1) {
                val targetSubpkg = resolveRelativeTokenSubpkg(subpkg, pathIdents.dropLast(1))
                val targetKey = if (targetSubpkg.isEmpty()) ktIdent else "$targetSubpkg.$ktIdent"
                pointerAliases[targetKey]
            } else {
                null
            } ?: (if (subpkg.isNotEmpty()) pointerAliases["$subpkg.$ktIdent"] else null) ?: pointerAliases[ktIdent]
        return aliasSpec?.let { if (it.first) "MUT_PTR" else "CONST_PTR" }
    }

    private fun buildRecordLayout(
        decl: RawRecordTokenDecl,
        computeNested: (String) -> ComputedRecordLayout?,
    ): ComputedRecordLayout? {
        val computedFields = mutableListOf<ComputedFieldLayout>()
        var offset = 0
        var maxAlign = 1
        var maxUnionFieldSize = 0

        for (field in decl.fields) {
            val shape = resolveFieldShape(field.typeTokens, decl.subpkg, computeNested) ?: return null
            if (shape.sizeBytes <= 0) return null
            val effAlign = decl.packAlign?.let { minOf(shape.alignBytes, it) } ?: shape.alignBytes
            maxAlign = maxOf(maxAlign, effAlign)
            if (decl.isUnion) {
                computedFields += ComputedFieldLayout(ktName = field.ktName, offsetBytes = 0, shape = shape)
                maxUnionFieldSize = maxOf(maxUnionFieldSize, shape.sizeBytes)
            } else {
                offset = alignUpBytes(offset, effAlign)
                computedFields += ComputedFieldLayout(ktName = field.ktName, offsetBytes = offset, shape = shape)
                offset += shape.sizeBytes
            }
        }

        val rawTotal = if (decl.isUnion) maxUnionFieldSize else offset
        val totalSize = alignUpBytes(rawTotal, maxAlign)
        return ComputedRecordLayout(
            ktName = decl.ktName,
            subpkg = decl.subpkg,
            isUnion = decl.isUnion,
            sizeBytes = totalSize,
            alignBytes = maxAlign,
            fields = computedFields,
        )
    }

    private fun resolveFieldShape(
        typeTokens: List<TokenTree>,
        subpkg: String,
        computeNested: (String) -> ComputedRecordLayout?,
    ): ComputedFieldShape? {
        val scalarKind = resolveTokenTypeScalarKind(typeTokens, subpkg)
        if (scalarKind != null) {
            val (sz, al) = scalarKindSizeAndAlign(scalarKind) ?: return null
            return ComputedFieldShape.Scalar(sizeBytes = sz, alignBytes = al, kind = scalarKind)
        }

        val typeSlice = RustTypeSliceInspector(typeTokens)
        if (typeSlice.size == 1) {
            val bracketGrp = typeSlice.groupAt(0, Delimiter.Bracket)
            if (bracketGrp != null) {
                val inner = bracketGrp.stream().toList()
                val innerCursor = RustTokenCursor(inner)
                val semiIdx = (0 until innerCursor.size).firstOrNull { innerCursor.punctCharAt(it) == ';' } ?: -1
                if (semiIdx > 0 && semiIdx + 1 < inner.size) {
                    val count = parseArrayLenIntFromTokens(inner.subList(semiIdx + 1, inner.size)) ?: return null
                    if (count <= 0) return null
                    val elemKind = resolveTokenTypeScalarKind(inner.subList(0, semiIdx), subpkg) ?: return null
                    val (elemSz, _) = scalarKindSizeAndAlign(elemKind) ?: return null
                    return ComputedFieldShape.FixedArray(elemKind = elemKind, elemSizeBytes = elemSz, count = count)
                }
            }
        }

        if (typeSlice.extractOptionAngleInnerTokens()?.let { RustTypeSliceInspector(it).tryParseBareFnTokens() } != null) {
            return ComputedFieldShape.CallbackPtr(samKtName = "", isNullable = true)
        }
        if (typeSlice.tryParseBareFnTokens() != null) {
            return ComputedFieldShape.CallbackPtr(samKtName = "", isNullable = false)
        }

        val leaf = typeSlice.simplePathLeafIdent() ?: return null
        if ((0 until typeSlice.size).any { typeSlice.punctCharAt(it) == '<' }) return null
        val ktIdent = KotlinNamingPolicy.Default.toTypeIdentifier(leaf, allowRawAbi = rawAbiMode)
        val scopedKey = if (subpkg.isEmpty()) ktIdent else "$subpkg.$ktIdent"

        if (scopedKey in optionFnTypes || ktIdent in optionFnTypes) {
            return ComputedFieldShape.CallbackPtr(samKtName = "${ktIdent}Fn", isNullable = true)
        }
        if (scopedKey in fnTypeSpecs || ktIdent in fnTypeSpecs) {
            return ComputedFieldShape.CallbackPtr(samKtName = ktIdent, isNullable = false)
        }

        val enumRepr =
            simpleEnumReprs[scopedKey]
                ?: simpleEnumReprs.entries.firstNotNullOfOrNull { (k, v) ->
                    v.takeIf { k.substringAfterLast('.') == ktIdent }
                }
        if (enumRepr != null) {
            val (sz, al) = scalarKindSizeAndAlign(enumRepr) ?: return null
            return ComputedFieldShape.SimpleEnum(sizeBytes = sz, alignBytes = al, enumKtName = ktIdent, reprKind = enumRepr)
        }

        val nestedKey =
            when {
                scopedKey in recordDecls -> scopedKey
                ktIdent in recordDeclsBySimple -> {
                    val found = recordDeclsBySimple.getValue(ktIdent)
                    if (found.subpkg.isEmpty()) found.ktName else "${found.subpkg}.${found.ktName}"
                }
                else -> return null
            }
        val nestedLayout = computeNested(nestedKey) ?: return null
        return ComputedFieldShape.NestedRecord(recordKtName = ktIdent, layout = nestedLayout)
    }

    private fun resolveFnReturnDefaultExpr(
        retTokens: List<TokenTree>,
        subpkg: String,
        ownerKtName: String,
    ): String {
        if (retTokens.isEmpty()) return "Unit"
        val retSlice = RustTypeSliceInspector(retTokens)
        if (retSlice.isUnitParens()) return "Unit"
        if (retSlice.punctCharAt(0) == '*') {
            val qual = retSlice.identAt(1)
            return when {
                rawAbiMode -> "0L"
                qual == "mut" -> "MutPtr(0L)"
                else -> "ConstPtr(0L)"
            }
        }
        if (retSlice.extractOptionAngleInnerTokens() != null) return "null"
        val leaf = retSlice.simplePathLeafIdent() ?: return "Unit"
        classifyBuiltinLeaf(leaf, ownerKtName).first?.let { return it }
        val retKt = KotlinNamingPolicy.Default.toTypeIdentifier(leaf, allowRawAbi = rawAbiMode)
        val scopedRet = if (subpkg.isEmpty()) retKt else "$subpkg.$retKt"
        return aliasDefaults[scopedRet] ?: aliasDefaults[retKt] ?: if (rawAbiMode) "$retKt()" else "Unit"
    }

    private fun buildFnPtrInvokeTemplate(spec: RawFnTypeTokenSpec): String? {
        val paramNames = (0 until spec.paramTokenLists.size).map { "p$it" }
        val slotExprs =
            spec.paramTokenLists.mapIndexed { idx, paramTokens ->
                val pName = paramNames[idx]
                when (val kind = resolveTokenTypeScalarKind(paramTokens, spec.subpkg)) {
                    "BOOL" -> "if ($pName) 1L else 0L"
                    "I64" -> pName
                    "F32" -> "($pName.toRawBits().toLong() and 0xFFFF_FFFFL)"
                    "F64" -> "$pName.toRawBits()"
                    "I8", "U8", "I16", "U16", "I32", "U32", "U64", "ISIZE", "USIZE" -> "$pName.toLong()"
                    in C_KIND_NAMES -> requireNotNull(packScalarBitsToLong(pName, requireNotNull(kind), 0))
                    else -> {
                        val leaf = RustTokenCursor(paramTokens).simplePathLeafIdent()
                        val ktIdent = leaf?.let { KotlinNamingPolicy.Default.toTypeIdentifier(it, allowRawAbi = rawAbiMode) }
                        val scoped = if (ktIdent != null && spec.subpkg.isNotEmpty()) "${spec.subpkg}.$ktIdent" else ktIdent
                        val packTpl = scoped?.let(valueParamPackTemplates::get) ?: ktIdent?.let(valueParamPackTemplates::get)
                        packTpl?.replace("__SELF__", pName) ?: "__FFI__.objectSlot($pName)"
                    }
                }
            }
        val invokeExpr = "__FFI__.invokePtr(rawRet, longArrayOf(${slotExprs.joinToString(", ")}))"
        val specRetSlice = RustTypeSliceInspector(spec.retTokens)
        val retBody =
            if (spec.retTokens.isEmpty() || specRetSlice.isUnitParens()) {
                invokeExpr
            } else {
                val retKind = resolveTokenTypeScalarKind(spec.retTokens, spec.subpkg)
                val coerced = retKind?.let { coerceRawLongToScalarKind(invokeExpr, it, boolMask = "0xFFL") }
                when {
                    coerced != null -> coerced
                    specRetSlice.extractOptionAngleInnerTokens() != null -> "run { $invokeExpr; null }"
                    else -> return null
                }
            }
        val lambdaHeader = if (paramNames.isEmpty()) "" else "${paramNames.joinToString(", ")} -> "
        return "__SAM__ { $lambdaHeader$retBody }"
    }

    private inner class CrateTraitAstCollector(
        private val fileSubpkg: String,
        private val splitInlineMods: Set<Item.Mod>,
    ) : Visit() {
        private val sameFileTraitNames = linkedSetOf<String>()
        private var currentSubpkg: String = fileSubpkg
        private var collectingNamesOnly: Boolean = true
        private var currentRustSubpkg = fileSubpkg

        fun collect(items: List<Item>) {
            collectingNamesOnly = true
            items.forEach(::visitItem)
            collectingNamesOnly = false
            currentSubpkg = fileSubpkg
            items.forEach(::visitItem)
        }

        /** Kotlin's `typealias` has no default arguments, so each use writes them out. */
        private fun recordAliasDefaultTypeArgs(aliasKt: String, generics: Generics) {
            val typeParams = generics.params.toList().filterIsInstance<GenericParam.TypeParam>()
            val defaults = typeParams.map { param -> param.default?.type?.let { renderScannerConstOrStaticTypeQuick(it, rawAbiMode) } }
            recordOwnerDefaultTypeArgs(aliasKt, currentSubpkg, defaults)
        }

        override fun visitItem(i: Item) {
            if (itemHasDocOnlyCfg(i)) return
            if (collectingNamesOnly) {
                when (i) {
                    is Item.Trait ->
                        sameFileTraitNames += KotlinNamingPolicy.Default.toTypeIdentifier(i.ident.toString(), allowRawAbi = rawAbiMode)
                    is Item.Mod -> {
                        val content = i.content
                        if (content is ModContent.Inline && !(skipCfgTestMods && hasCfgTestModAttribute(i.attrs))) {
                            content.items.forEach(::visitItem)
                        }
                    }
                    else -> {}
                }
                return
            }
            when (i) {
                is Item.Trait -> inspectTraitItem(i)
                is Item.Mod -> {
                    val content = i.content
                    if (content is ModContent.Inline && !(skipCfgTestMods && hasCfgTestModAttribute(i.attrs))) {
                        val rawMod = i.ident.cleanIdent()
                        val modKt = rustModuleIdentToKotlin(rawMod.replace('-', '_'))
                        val prevSub = currentSubpkg
                        val prevRustSubpkg = currentRustSubpkg
                        currentRustSubpkg = listOf(prevRustSubpkg, modKt).filter(String::isNotEmpty).joinToString(".")
                        if (i in splitInlineMods && modKt.isNotEmpty()) {
                            val childSub = if (prevSub.isEmpty()) modKt else "$prevSub.$modKt"
                            subpkgToRawLeaf.putIfMissing(childSub, rawMod)
                            currentSubpkg = childSub
                        } else if (modKt.isNotEmpty()) {
                            flattenedInlineModules.putIfMissing(currentRustSubpkg, currentSubpkg)
                        }
                        try {
                            content.items.forEach(::visitItem)
                        } finally {
                            currentSubpkg = prevSub
                            currentRustSubpkg = prevRustSubpkg
                        }
                    }
                }
                else -> {
                    val symKt =
                        when (i) {
                            is Item.Struct -> {
                                val structKt = KotlinNamingPolicy.Default.toTypeIdentifier(i.ident.toString(), allowRawAbi = rawAbiMode)
                                when (val f = i.fields) {
                                    is Fields.Unit -> unitStructs += structKt
                                    is Fields.Unnamed -> {
                                        val unnamed = f.fields.unnamed.toList()
                                        for ((idx, field) in unnamed.withIndex()) {
                                            val fName = tupleFieldPropertyName(idx, unnamed.size)
                                            val fTy = renderScannerConstOrStaticTypeQuick(field.ty, rawAbiMode) ?: continue
                                            if (currentSubpkg.isNotEmpty()) {
                                                structFieldTypes.putIfMissing("$currentSubpkg.$structKt.$fName", fTy)
                                            }
                                            structFieldTypes.putIfMissing("$structKt.$fName", fTy)
                                        }
                                    }
                                    else -> Unit
                                }
                                if (isOpaqueFfiHandleStruct(i)) {
                                    opaqueFfiHandleStructs += structKt
                                    if (currentSubpkg.isNotEmpty()) {
                                        opaqueFfiHandleStructs += "$currentSubpkg.$structKt"
                                    }
                                }
                                structKt.takeIf { i.vis !is Visibility.Inherited }
                            }
                            is Item.Enum ->
                                KotlinNamingPolicy.Default
                                    .toTypeIdentifier(i.ident.toString(), allowRawAbi = rawAbiMode)
                                    .takeIf { i.vis !is Visibility.Inherited }
                            is Item.Union ->
                                KotlinNamingPolicy.Default
                                    .toTypeIdentifier(i.ident.toString(), allowRawAbi = rawAbiMode)
                                    .takeIf { i.vis !is Visibility.Inherited }
                            is Item.ItemType -> {
                                val aliasKt = KotlinNamingPolicy.Default.toTypeIdentifier(i.ident.toString(), allowRawAbi = rawAbiMode)
                                recordAliasDefaultTypeArgs(aliasKt, i.generics)
                                val targetOwnerKt = extractUnwrappedNominalOwnerName(i.ty)
                                if (targetOwnerKt != null && targetOwnerKt != aliasKt) {
                                    typeAliasTargetOwners.putIfMissing(aliasKt, targetOwnerKt)
                                    if (currentSubpkg.isNotEmpty()) {
                                        typeAliasTargetOwners.putIfMissing("$currentSubpkg.$aliasKt", targetOwnerKt)
                                    }
                                }
                                val unwrappedAliasTy = unwrapSynType(i.ty) as? SynType.Path
                                if (unwrappedAliasTy?.qself != null) {
                                    val projectedAssocKt = unwrappedAliasTy.path.lastKotlinTypeName()
                                    if (projectedAssocKt != null && projectedAssocKt != aliasKt) {
                                        assocProjectingTypeAliases.putIfMissing(aliasKt, projectedAssocKt)
                                    }
                                }
                                aliasKt.takeIf { i.vis !is Visibility.Inherited }
                            }
                            is Item.Fn -> rustFunctionIdentToKotlin(i.sig.ident.toString())
                            is Item.Const -> {
                                val ktConst = KotlinNamingPolicy.Default.toConstIdentifier(i.ident.toString())
                                renderScannerConstOrStaticTypeQuick(i.ty, rawAbiMode)?.let { renderedTy ->
                                    recordAgreedReturnType(ktConst, renderedTy)
                                    if (currentSubpkg.isNotEmpty()) {
                                        recordAgreedReturnType("$currentSubpkg.$ktConst", renderedTy)
                                    }
                                }
                                ktConst
                            }
                            is Item.Static -> {
                                val ktStatic = KotlinNamingPolicy.Default.toConstIdentifier(i.ident.toString())
                                renderScannerConstOrStaticTypeQuick(i.ty, rawAbiMode)?.let { renderedTy ->
                                    recordAgreedReturnType(ktStatic, renderedTy)
                                    if (currentSubpkg.isNotEmpty()) {
                                        recordAgreedReturnType("$currentSubpkg.$ktStatic", renderedTy)
                                    }
                                }
                                ktStatic
                            }
                            is Item.ForeignMod -> {
                                for (fi in i.items) {
                                    when (fi) {
                                        is ForeignItem.Fn -> registerSymbol(rustFunctionIdentToKotlin(fi.sig.ident.toString()), currentSubpkg)
                                        is ForeignItem.Static -> registerSymbol(rustValueIdentToKotlin(fi.ident.toString()), currentSubpkg)
                                        else -> Unit
                                    }
                                }
                                null
                            }
                            else -> null
                        }
                    if (symKt != null) registerSymbol(symKt, currentSubpkg)
                }
            }
        }

        private fun inspectTraitItem(item: Item.Trait) {
            val ktTrait = KotlinNamingPolicy.Default.toTypeIdentifier(item.ident.toString(), allowRawAbi = rawAbiMode)
            registerSymbol(ktTrait, currentSubpkg)
            declaredTraitAsts.putScopedAndSimpleIfMissing(fileSubpkg, ktTrait, item)
            declaredTraitSubpkgs.putScopedAndSimpleIfMissing(currentSubpkg, ktTrait, currentSubpkg)
            if (traitReferencesSelfOutsideReceiver(item)) {
                selfParameterizedTraits += ktTrait
            }
            val superEntries = extractTraitSupertraitBindings(item, allowRawAbi = rawAbiMode) { false }
            if (superEntries.isNotEmpty()) {
                val superNames = superEntries.map { it.first }.distinct()
                traitSupertraits[ktTrait] = superNames
                traitSupertraitBindings[ktTrait] = superEntries
                if (fileSubpkg.isNotEmpty()) {
                    traitSupertraits["$fileSubpkg.$ktTrait"] = superNames
                    traitSupertraitBindings["$fileSubpkg.$ktTrait"] = superEntries
                }
            }
            val astDefaultlessAssocs = mutableListOf<String>()
            val astResultMethods = linkedSetOf<String>()
            val superTraitNameSet = superEntries.map { it.first }.toSet()
            for (tItem in item.items) {
                if (traitItemHasDocOnlyCfg(tItem)) continue
                if (tItem is TraitItem.AssocType && tItem.default == null) {
                    val assocKt = KotlinNamingPolicy.Default.toTypeIdentifier(tItem.ident.toString(), allowRawAbi = false)
                    if (assocKt !in astDefaultlessAssocs) astDefaultlessAssocs += assocKt
                }
            }
            for (tItem in item.items) {
                if (traitItemHasDocOnlyCfg(tItem)) continue
                when (tItem) {
                    is TraitItem.AssocType -> Unit
                    is TraitItem.Fn -> {
                        val ktFn = rustFunctionIdentToKotlin(tItem.sig.ident.toString())
                        if (tItem.default != null &&
                            tItem.sig.hasSelfReceiver() &&
                            item.generics.params.isEmpty() &&
                            astDefaultlessAssocs.isEmpty() &&
                            tItem.sig.generics.whereClause?.predicates?.toList().orEmpty().any { pred ->
                                pred is WherePredicate.TypePredicate &&
                                    (unwrapSynType(pred.boundedTy) as? SynType.Path)
                                        ?.takeIf { it.qself == null && it.path.segments.size == 1 }
                                        ?.path
                                        ?.firstCleanIdent() == "Self" &&
                                    pred.bounds.toList().any { b ->
                                        b is TypeParamBound.Trait &&
                                            b.maybe == null &&
                                            b.path.lastIdentText() !in IGNORED_TRAIT_BOUNDS &&
                                            b.path.lastKotlinTypeName() !in superTraitNameSet
                                    }
                            }
                        ) {
                            recordCompanionExtensionSubpkg(ktTrait, ktFn, currentSubpkg, isInstanceMethod = true)
                        }
                        if (isSynResultReturnType(tItem.sig.output)) {
                            astResultMethods += ktFn
                        }
                    }
                    else -> {}
                }
            }
            if (astDefaultlessAssocs.isNotEmpty()) {
                if (fileSubpkg.isNotEmpty()) traitDefaultlessAssocTypes["$fileSubpkg.$ktTrait"] = astDefaultlessAssocs
                traitDefaultlessAssocTypes.putIfMissing(ktTrait, astDefaultlessAssocs)
            }
            if (astResultMethods.isNotEmpty()) {
                val methodsList = astResultMethods.toList()
                if (fileSubpkg.isNotEmpty()) traitResultMethods["$fileSubpkg.$ktTrait"] = methodsList
                traitResultMethods.putIfMissing(ktTrait, methodsList)
            }
        }
    }
}

internal fun lexScannerTokens(sourceText: String): List<TokenTree> =
    scannerTokensCache.getOrPut(sourceText) { lexRustTokenTrees(sourceText) }

private fun scalarKindSizeAndAlign(kind: String): Pair<Int, Int>? {
    if (kind == "ISIZE" || kind == "USIZE") return (TranslationSession.cfgTargetProfile.pointerWidth / 8).let { it to it }
    return SCANNER_SCALAR_DESCRIPTORS_BY_KIND[kind]?.sizeAlign
}

private fun parseArrayLenIntFromTokens(lenTokens: List<TokenTree>): Int? =
    lenTokens.singleOrNull()?.let { RustTokenCursor(listOf(it)).intLiteralAt(0) }

private fun alignUpBytes(value: Int, align: Int): Int {
    if (align <= 1) return value
    val rem = value % align
    return if (rem == 0) value else value + (align - rem)
}

private fun appendLittleEndianByteWrites(
    bufVar: String,
    baseOffset: Int,
    valueExpr: String,
    kind: String,
    stmtsOut: MutableList<String>,
): Boolean {
    fun appendShiftedBytes(byteCount: Int, bitsExpr: String) {
        for (b in 0 until byteCount) {
            val shift = b * 8
            val shifted = if (shift == 0) bitsExpr else "($bitsExpr ushr $shift)"
            stmtsOut += "$bufVar[${baseOffset + b}] = ($shifted and 0xFF).toByte()"
        }
    }
    cNumberNamedByKind(kind)?.takeIf { it.isFloat }?.let { number ->
        val ofRust = kindInRust(kind)
        return appendLittleEndianByteWrites(bufVar, baseOffset, "$valueExpr.${if (number.kind == NumericKind.C_FLOAT) "toFloat" else "toDouble"}()", ofRust, stmtsOut)
    }
    when (kindInRust(kind)) {
        "I8", "U8" -> stmtsOut += "$bufVar[$baseOffset] = $valueExpr.toByte()"
        "BOOL" -> stmtsOut += "$bufVar[$baseOffset] = if ($valueExpr) 1 else 0"
        "I16", "U16" -> appendShiftedBytes(2, "$valueExpr.toInt()")
        "I32", "U32" -> appendShiftedBytes(4, "$valueExpr.toInt()")
        "F32" -> appendShiftedBytes(4, "$valueExpr.toRawBits()")
        "I64", "U64" -> appendShiftedBytes(8, "$valueExpr.toLong()")
        "ISIZE", "USIZE" -> appendShiftedBytes(TranslationSession.cfgTargetProfile.pointerWidth / 8, "$valueExpr.toLong()")
        "F64" -> appendShiftedBytes(8, "$valueExpr.toRawBits()")
        "I128", "U128" -> stmtsOut += "$valueExpr.toLeBytes().asByteArray().copyInto($bufVar, destinationOffset = $baseOffset)"
        else -> return false
    }
    return true
}

private fun appendRecordByteWrites(
    bufVar: String,
    receiverExpr: String,
    baseOffset: Int,
    layout: ComputedRecordLayout,
    stmtsOut: MutableList<String>,
): Boolean {
    if (layout.isUnion) return false
    for (field in layout.fields) {
        val fieldAccess = "$receiverExpr.${field.ktName}"
        val fieldOff = baseOffset + field.offsetBytes
        when (val shape = field.shape) {
            is ComputedFieldShape.Scalar ->
                if (!appendLittleEndianByteWrites(bufVar, fieldOff, fieldAccess, shape.kind, stmtsOut)) return false
            is ComputedFieldShape.SimpleEnum ->
                if (!appendLittleEndianByteWrites(bufVar, fieldOff, "$fieldAccess.value", shape.reprKind, stmtsOut)) return false
            is ComputedFieldShape.CallbackPtr ->
                if (!appendLittleEndianByteWrites(bufVar, fieldOff, "__FFI__.objectSlot($fieldAccess)", "I64", stmtsOut)) return false
            is ComputedFieldShape.FixedArray ->
                when (shape.elemKind) {
                    "U8" ->
                        stmtsOut += "for (i in 0 until minOf(${shape.count}, $fieldAccess.size)) $bufVar[$fieldOff + i] = $fieldAccess[i].toByte()"
                    "I8" ->
                        stmtsOut += "$fieldAccess.copyInto($bufVar, destinationOffset = $fieldOff, startIndex = 0, endIndex = minOf(${shape.count}, $fieldAccess.size))"
                    else ->
                        for (idx in 0 until shape.count) {
                            val elemOff = fieldOff + idx * shape.elemSizeBytes
                            if (!appendLittleEndianByteWrites(bufVar, elemOff, "$fieldAccess[$idx]", shape.elemKind, stmtsOut)) return false
                        }
                }
            is ComputedFieldShape.NestedRecord ->
                if (!appendRecordByteWrites(bufVar, fieldAccess, fieldOff, shape.layout, stmtsOut)) return false
        }
    }
    return true
}

private fun buildMemoryCopySlotExpr(receiverExpr: String, layout: ComputedRecordLayout): String? {
    val stmts = mutableListOf<String>()
    if (!appendRecordByteWrites("buf", receiverExpr, 0, layout, stmts) || stmts.isEmpty()) return null
    return "run { val buf = ByteArray(${layout.sizeBytes}); ${stmts.joinToString("; ")}; val ptr = __FFI__.allocZeroed(${layout.sizeBytes}); __FFI__.writeBytes(ptr, buf); ptr }"
}

private fun packScalarBitsToLong(valueExpr: String, kind: String, bitOffset: Int): String? {
    val lowBitsExpr =
        when (kind) {
            in C_KIND_NAMES -> {
                val ofRust = kindInRust(kind)
                val conversion = NUMERIC_SUFFIX_BY_KIND.getValue(NumericKind.valueOf(ofRust))
                return packScalarBitsToLong("$valueExpr$conversion", ofRust, bitOffset)
            }
            "I64" -> valueExpr
            "U64" -> "$valueExpr.toLong()"
            "ISIZE", "USIZE" ->
                if (TranslationSession.cfgTargetProfile.pointerWidth == 64) "$valueExpr.toLong()" else "($valueExpr.toLong() and 0xFFFF_FFFFL)"
            "F64" -> "$valueExpr.toRawBits()"
            "F32" -> "($valueExpr.toRawBits().toLong() and 0xFFFF_FFFFL)"
            "I32", "U32" -> "($valueExpr.toLong() and 0xFFFF_FFFFL)"
            "I16", "U16" -> "($valueExpr.toLong() and 0xFFFFL)"
            "I8", "U8" -> "($valueExpr.toLong() and 0xFFL)"
            "BOOL" -> "(if ($valueExpr) 1L else 0L)"
            else -> return null
        }
    return if (bitOffset == 0) lowBitsExpr else "($lowBitsExpr shl $bitOffset)"
}

private fun buildRegisterPackExpr(receiverExpr: String, layout: ComputedRecordLayout): String? {
    val terms = mutableListOf<String>()
    for (field in layout.fields) {
        val fieldAccess = "$receiverExpr.${field.ktName}"
        val baseBitOffset = field.offsetBytes * 8
        when (val shape = field.shape) {
            is ComputedFieldShape.Scalar -> terms += packScalarBitsToLong(fieldAccess, shape.kind, baseBitOffset) ?: return null
            is ComputedFieldShape.SimpleEnum -> terms += packScalarBitsToLong("$fieldAccess.value", shape.reprKind, baseBitOffset) ?: return null
            is ComputedFieldShape.CallbackPtr -> {
                val slot = "__FFI__.objectSlot($fieldAccess)"
                terms += if (baseBitOffset == 0) slot else "($slot shl $baseBitOffset)"
            }
            is ComputedFieldShape.FixedArray -> {
                val elemBits = shape.elemSizeBytes * 8
                for (idx in 0 until shape.count) {
                    terms += packScalarBitsToLong("$fieldAccess[$idx]", shape.elemKind, baseBitOffset + idx * elemBits) ?: return null
                }
            }
            is ComputedFieldShape.NestedRecord -> {
                val nested = buildRegisterPackExpr(fieldAccess, shape.layout) ?: return null
                terms += if (baseBitOffset == 0) nested else "(($nested) shl $baseBitOffset)"
            }
        }
    }
    if (terms.isEmpty()) return null
    val deduped = terms.distinct()
    return if (deduped.size == 1) deduped[0] else "(${deduped.joinToString(" or ")})"
}

private fun coerceRawLongToScalarKind(rawLongExpr: String, kind: String, boolMask: String): String? =
    when (kind) {
        "I8" -> "$rawLongExpr.toByte()"
        "U8" -> "$rawLongExpr.toUByte()"
        "I16" -> "$rawLongExpr.toShort()"
        "U16" -> "$rawLongExpr.toUShort()"
        "I32" -> "$rawLongExpr.toInt()"
        "U32" -> "$rawLongExpr.toUInt()"
        "I64" -> rawLongExpr
        "U64" -> "$rawLongExpr.toULong()"
        "ISIZE" -> "$rawLongExpr.toIsize()"
        "USIZE" -> "$rawLongExpr.toUsize()"
        "F32" -> "Float.fromBits($rawLongExpr.toInt())"
        "F64" -> "Double.fromBits($rawLongExpr)"
        "BOOL" -> "(($rawLongExpr and $boolMask) != 0L)"
        in C_KIND_NAMES -> coerceRawLongToScalarKind(rawLongExpr, kindInRust(kind), boolMask) + NUMERIC_SUFFIX_BY_KIND.getValue(NumericKind.valueOf(kind))
        else -> null
    }

private fun unpackScalarFromRawLong(rawLongExpr: String, kind: String, bitOffset: Int): String? {
    val shifted = if (bitOffset == 0) rawLongExpr else "($rawLongExpr ushr $bitOffset)"
    return coerceRawLongToScalarKind(shifted, kind, boolMask = "1L")
}

private fun buildRegisterUnpackExpr(
    ctorTypePlaceholder: String,
    rawLongExpr: String,
    layout: ComputedRecordLayout,
): String? {
    val namedArgs = mutableListOf<String>()
    for (field in layout.fields) {
        val baseBitOffset = field.offsetBytes * 8
        val fieldValueExpr =
            when (val shape = field.shape) {
                is ComputedFieldShape.Scalar ->
                    unpackScalarFromRawLong(rawLongExpr, shape.kind, baseBitOffset) ?: return null
                is ComputedFieldShape.SimpleEnum, is ComputedFieldShape.NestedRecord -> return null
                is ComputedFieldShape.CallbackPtr -> if (shape.isNullable) "null" else return null
                is ComputedFieldShape.FixedArray -> {
                    val arrayFactory = SCANNER_SCALAR_DESCRIPTORS_BY_KIND[shape.elemKind]?.arrayFactory ?: return null
                    val elemBits = shape.elemSizeBytes * 8
                    val elems =
                        (0 until shape.count).map { idx ->
                            unpackScalarFromRawLong(rawLongExpr, shape.elemKind, baseBitOffset + idx * elemBits) ?: return null
                        }
                    "$arrayFactory(${elems.joinToString(", ")})"
                }
            }
        namedArgs += "${field.ktName} = $fieldValueExpr"
    }
    if (namedArgs.isEmpty()) return null
    return "$ctorTypePlaceholder(${namedArgs.joinToString(", ")})"
}

private fun isTupleCtorFieldIdent(name: String): Boolean {
    if (!name.startsWith("field")) return false
    val digits = name.removePrefix("field").removeSuffix("CtorArg")
    return digits.isNotEmpty() && digits.all { it in '0'..'9' }
}

private val KOTLIN_DECL_MODIFIERS =
    wordSet(
        "public internal private protected sealed data enum value annotation abstract open final inner",
        "expect actual inline noinline crossinline infix operator suspend tailrec external const override lateinit companion",
    )

private val KOTLIN_DECL_KEYWORDS = wordSet("class interface object fun typealias val var")

internal fun discoverExternalCrateAbiFromDisk(
    anchorPath: String?,
    crateNamespaces: Map<String, String>,
    cfgTargetProfile: CfgTargetProfile = CfgTargetProfile(),
): ExternalCrateAbiMetadata {
    val externalNs =
        crateNamespaces
            .mapValues { it.value.trim().removeSuffix(".") }
            .filterValues { it.isNotEmpty() }
    if (externalNs.isEmpty() || anchorPath.isNullOrBlank()) return ExternalCrateAbiMetadata()

    val startDir = KmPathFileTreeNavigator.startingDirectory(KmPath(anchorPath)) ?: return ExternalCrateAbiMetadata()

    var currentAnchorRepo: KmPath? = null
    var workspaceRoot: KmPath? = null
    var cur: KmPath? = startDir
    var depth = 0
    while (cur != null && depth < 24) {
        val hasRepoMarker =
            isKmRegularFile(KmPath(cur, "rustkotlin.properties")) ||
                isKmRegularFile(KmPath(cur, "gradle.properties")) ||
                isKmRegularFile(KmPath(cur, "build.gradle.kts"))
        if (hasRepoMarker) {
            currentAnchorRepo = cur
            workspaceRoot = cur.parent
            break
        }
        cur = cur.parent
        depth++
    }
    val resolvedWorkspace = workspaceRoot?.takeIf(::isKmDirectory) ?: return ExternalCrateAbiMetadata()

    val workspaceRepos =
        SystemFileSystem
            .list(resolvedWorkspace)
            .filter { isKmDirectory(it) && it.name.endsWith("-kotlin") }
            .sortedBy { it.name }
    val candidateRepos =
        buildList {
            currentAnchorRepo?.let { add(it) }
            for (dir in workspaceRepos) {
                if (dir.toString() != currentAnchorRepo?.toString()) {
                    add(dir)
                }
            }
        }
    val propsNsCache = linkedMapOf<KmPath, String?>()
    fun readRepoPropsNs(dir: KmPath): String? =
        propsNsCache.getOrPut(dir) {
            val propsFile =
                KmPath(dir, "rustkotlin.properties").takeIf(::isKmRegularFile)
                    ?: KmPath(dir, "gradle.properties").takeIf(::isKmRegularFile)
            if (propsFile == null) {
                null
            } else {
                val parsed = parseRustKotlinProperties(readKmFileText(propsFile))
                parsed.projectNamespace?.trim()?.removeSuffix(".")
            }
        }

    fun collectKtFilesRecursive(dir: KmPath, out: MutableList<KmPath>) {
        for (entry in SystemFileSystem.list(dir).sortedBy { it.toString() }) {
            if (isKmDirectory(entry)) {
                collectKtFilesRecursive(entry, out)
            } else if (isKmRegularFile(entry) && entry.name.endsWith(".kt", ignoreCase = true)) {
                out += entry
            }
        }
    }

    data class MatchedCrateFiles(
        val crateKey: String,
        val crateNs: String,
        val kotlinRoots: List<KmPath>,
        val ktFiles: List<KmPath>,
    )

    val mainRoots = cfgTargetProfile.externalKotlinAbiMainRoots()
    fun kotlinRoots(repo: KmPath, packagePath: String = ""): List<KmPath>? =
        mainRoots
            .mapNotNull { mainRoot ->
                val kotlinRoot = KmPath(repo, "$mainRoot/kotlin")
                val packageRoot = if (packagePath.isEmpty()) kotlinRoot else KmPath(kotlinRoot, packagePath)
                packageRoot.takeIf(::isKmDirectory)
            }.takeIf { it.isNotEmpty() }

    val matchedCrates = mutableListOf<MatchedCrateFiles>()
    for ((crateKey, crateNs) in externalNs) {
        fun dirMatchesCrateKey(dir: KmPath): Boolean {
            val stem = dir.name.removeSuffix("-kotlin")
            return rustModuleIdentToKotlin(stem.replace('-', '_')) == crateKey ||
                stem.replace("-", "").equals(crateKey.replace("_", ""), ignoreCase = true)
        }
        val exactPropsNsRoots =
            candidateRepos.firstNotNullOfOrNull { dir ->
                if (readRepoPropsNs(dir) != crateNs) return@firstNotNullOfOrNull null
                kotlinRoots(dir)
            }
        val selectedRoots =
            exactPropsNsRoots
                ?: candidateRepos.firstNotNullOfOrNull { dir ->
                    val propsNs = readRepoPropsNs(dir) ?: return@firstNotNullOfOrNull null
                    if (!crateNs.startsWith("$propsNs.")) return@firstNotNullOfOrNull null
                    kotlinRoots(dir, crateNs.replace('.', '/'))
                }
                ?: candidateRepos.firstNotNullOfOrNull { dir ->
                    if (readRepoPropsNs(dir) != null || !dirMatchesCrateKey(dir)) return@firstNotNullOfOrNull null
                    kotlinRoots(dir)
                }
                ?: continue
        val ktFiles = mutableListOf<KmPath>()
        selectedRoots.forEach { collectKtFilesRecursive(it, ktFiles) }
        if (ktFiles.isNotEmpty()) {
            matchedCrates += MatchedCrateFiles(crateKey, crateNs, selectedRoots, ktFiles)
        }
    }

    val cacheKey =
        resolvedWorkspace.toString().replace('\\', '/') + "|" +
            matchedCrates
                .sortedBy { it.crateKey }
                .joinToString("|") { crate ->
                    "${crate.crateKey}=${crate.crateNs}:${crate.ktFiles.size}:${crate.kotlinRoots.joinToString(",")}"
                }
    diskExternalCrateAbiCache[cacheKey]?.let { return it }

    val symbolPackages = linkedMapOf<String, Map<String, List<String>>>()
    val twoFieldResultFns = linkedSetOf<String>()
    val nullableReturnFns = linkedSetOf<String>()
    val fnConstParams = linkedMapOf<String, Pair<Int, List<String>>>()
    val tupleStructArity = linkedMapOf<String, Int>()
    val unitStructs = linkedSetOf<String>()
    val enumVariantTypeArity = linkedMapOf<String, Int>()
    val unitEnumVariants = linkedSetOf<String>()
    val companionExtensionPackagesRaw = linkedMapOf<String, LinkedHashSet<String>>()
    val fnReturnTypes = linkedMapOf<String, String>()
    val fnParamSimpleTypes = linkedMapOf<String, List<String>>()
    val traitConstTypes = linkedMapOf<String, String>()
    val structFieldTypes = linkedMapOf<String, String>()
    val classTypeParams = linkedMapOf<String, List<String>>()
    val declarations = mutableListOf<CrateFile>()

    for (matched in matchedCrates) {
        val pkgMapBySym = linkedMapOf<String, LinkedHashSet<String>>()
        val memberFunctions = mutableListOf<DependencyFunction>()
        val typeAliases = linkedMapOf<String, LinkedHashSet<String>>()
        val returnsOfCrate = linkedMapOf<String, String>()
        val parametersOfCrate = linkedMapOf<String, List<String>>()
        for (ktFile in matched.ktFiles) {
            ExternalKotlinSymbolWalker(
                sourceText = readKmFileText(ktFile),
                expectedCrateNs = matched.crateNs,
                pkgMapBySym = pkgMapBySym,
                twoFieldResultFns = twoFieldResultFns,
                nullableReturnFns = nullableReturnFns,
                fnConstParams = fnConstParams,
                tupleStructArity = tupleStructArity,
                unitStructs = unitStructs,
                enumVariantTypeArity = enumVariantTypeArity,
                unitEnumVariants = unitEnumVariants,
                companionExtensionPackages = companionExtensionPackagesRaw,
                fnReturnTypes = returnsOfCrate,
                fnParamSimpleTypes = parametersOfCrate,
                traitConstTypes = traitConstTypes,
                structFieldTypes = structFieldTypes,
                classTypeParams = classTypeParams,
                memberFunctions = memberFunctions,
                typeAliases = typeAliases,
            ).scan()
        }
        for ((function, type) in returnsOfCrate) {
            val isNullable = type.endsWith("?")
            withoutCAlias(type.removeSuffix("?"), typeAliases).takeIf { it.isNotEmpty() }?.let { fnReturnTypes.putIfMissing(function, if (isNullable) "$it?" else it) }
        }
        for ((function, types) in parametersOfCrate) fnParamSimpleTypes.putIfMissing(function, types.map { withoutCAlias(it, typeAliases) })
        if (matched.crateKey !in STANDARD_CRATES) dependencyDeclarations(matched.crateKey, memberFunctions)?.let(declarations::add)
        if (pkgMapBySym.isNotEmpty()) {
            symbolPackages[matched.crateKey] =
                pkgMapBySym.mapValues { (_, pkgs) ->
                    pkgs.sortedWith(
                        compareBy<String>(
                            { it != matched.crateNs },
                            { ".generic." in it || it.endsWith(".generic") },
                            { it.count { ch -> ch == '.' } },
                            { it },
                        ),
                    )
                }
        }
    }

    val metadata =
        ExternalCrateAbiMetadata(
            symbolPackages = symbolPackages,
            twoFieldResultFns = twoFieldResultFns,
            nullableReturnFns = nullableReturnFns,
            fnConstParams = fnConstParams,
            tupleStructArity = tupleStructArity,
            unitStructs = unitStructs,
            enumVariantTypeArity = enumVariantTypeArity,
            unitEnumVariants = unitEnumVariants,
            companionExtensionPackages = companionExtensionPackagesRaw.mapValues { (_, pkgs) -> pkgs.sorted() },
            fnReturnTypes = fnReturnTypes,
            fnParamSimpleTypes = fnParamSimpleTypes,
            traitConstTypes = traitConstTypes,
            structFieldTypes = structFieldTypes,
            classTypeParams = classTypeParams,
            declarations = declarations,
        )
    if (symbolPackages.isNotEmpty()) {
        diskExternalCrateAbiCache.put(cacheKey, metadata)
    }
    return metadata
}

/**
 * The number type that a dependency means by [type], where that is one of C's names: `ULong` for a `SizeT` that is an alias of
 * it, and the library's own type where the dependency has no alias. Nothing where its aliases differ by target.
 */
private fun withoutCAlias(type: String, aliases: Map<String, Set<String>>): String {
    val ofLibrary = C_NAMES_OF_DEPENDENCIES[type] ?: return type
    var named = setOf(type)
    // A port of `libc` has C's `ulong` as an alias by the name of Kotlin's own type, which it is an alias of in the end.
    val numbers = ExternalKotlinSymbolWalker.EXTERNAL_SIMPLE_RETURN_SCALARS
    repeat(MAX_ALIASES) { named = named.flatMapTo(linkedSetOf()) { name -> if (name in numbers) setOf(name) else aliases[name] ?: setOf(name) } }
    val one = named.singleOrNull() ?: return ""
    return if (one == type) ofLibrary else C_NAMES_OF_DEPENDENCIES[one] ?: one
}

/** How many aliases stand one behind the other at most. */
private const val MAX_ALIASES = 4

private fun renderScannerConstOrStaticTypeQuick(
    ty: SynType,
    rawAbiMode: Boolean,
): String? =
    when (val u = unwrapSynType(ty)) {
        is SynType.Reference -> renderScannerConstOrStaticTypeQuick(u.elem, rawAbiMode)
        is SynType.Slice ->
            renderScannerConstOrStaticTypeQuick(u.elem, rawAbiMode)?.let {
                if (rawAbiMode) "List<$it>" else "SliceRef<$it>"
            }
        is SynType.Array -> {
            if (!rawAbiMode) {
                return renderScannerConstOrStaticTypeQuick(u.elem, rawAbiMode)?.let { "RustArray<$it>" }
            }
            val elemRaw = (unwrapSynType(u.elem) as? SynType.Path)?.takeIf { it.qself == null }?.path?.lastCleanIdent()
            when (elemRaw) {
                "u8" -> "UByteArray"
                "i8" -> "ByteArray"
                "u16" -> "UShortArray"
                "i16" -> "ShortArray"
                "u32" -> "UIntArray"
                "i32" -> "IntArray"
                "isize", "usize" ->
                    if (rawAbiMode) {
                        "IntArray"
                    } else if (elemRaw == "usize") {
                        "List<Usize>"
                    } else {
                        "List<Isize>"
                    }
                "u64" -> "ULongArray"
                "i64" -> "LongArray"
                "f32" -> "FloatArray"
                "f64" -> "DoubleArray"
                "bool" -> "BooleanArray"
                "char" -> "CharArray"
                else -> renderScannerConstOrStaticTypeQuick(u.elem, rawAbiMode)?.let { "List<$it>" }
            }
        }
        is SynType.Tuple -> {
            val elems = u.elems.toList().mapNotNull { renderScannerConstOrStaticTypeQuick(it, rawAbiMode) }
            when {
                u.elems.isEmpty() -> "Unit"
                elems.size == u.elems.size && elems.size == 2 -> "Pair<${elems[0]}, ${elems[1]}>"
                elems.size == u.elems.size && elems.size == 3 -> "Triple<${elems[0]}, ${elems[1]}, ${elems[2]}>"
                else -> null
            }
        }
        is SynType.Path -> {
            if (u.qself != null) {
                null
            } else {
                val lastSeg =
                    u.path.segments
                        .toList()
                        .lastOrNull()
                val lastRaw = lastSeg?.cleanIdent()
                if (lastRaw == null) {
                    null
                } else {
                    val args =
                        (lastSeg.arguments as? PathArguments.AngleBracketed)
                            ?.args
                            ?.toList()
                            .orEmpty()
                            .filterIsInstance<GenericArgument.TypeArg>()
                            .mapNotNull { renderScannerConstOrStaticTypeQuick(it.type, rawAbiMode) }
                    when (lastRaw) {
                        "str", "String" -> "String"
                        "bool" -> "Boolean"
                        "char" -> "Char"
                        else -> {
                            val kind = SCANNER_RUST_TO_SCALAR_KIND[lastRaw]
                            val ktName =
                                kind?.let { SCANNER_SCALAR_DESCRIPTORS_BY_KIND[it]?.kotlinType }
                                    ?: KotlinNamingPolicy.Default.toTypeIdentifier(lastRaw, allowRawAbi = rawAbiMode)
                            when {
                                ktName.isEmpty() -> null
                                args.isNotEmpty() -> "$ktName<${args.joinToString(", ")}>"
                                else -> ktName
                            }
                        }
                    }
                }
            }
        }
        else -> null
    }

/**
 * Lexical Kotlin declaration walker extending [KotlinTokenWalker] to extract exported symbol
 * packages, tuple-struct arity, generic enum variant arity, non-default const parameter shapes,
 * two-field result data classes, and nullable return types from sibling crate `.kt` files.
 */
internal class ExternalKotlinSymbolWalker(
    sourceText: String,
    private val expectedCrateNs: String,
    private val pkgMapBySym: MutableMap<String, LinkedHashSet<String>>,
    private val twoFieldResultFns: MutableSet<String>,
    private val nullableReturnFns: MutableSet<String>,
    private val fnConstParams: MutableMap<String, Pair<Int, List<String>>>,
    private val tupleStructArity: MutableMap<String, Int>,
    private val enumVariantTypeArity: MutableMap<String, Int>,
    private val unitEnumVariants: MutableSet<String>,
    private val companionExtensionPackages: MutableMap<String, LinkedHashSet<String>>,
    private val fnReturnTypes: MutableMap<String, String>,
    private val fnParamSimpleTypes: MutableMap<String, List<String>>,
    private val traitConstTypes: MutableMap<String, String>,
    private val structFieldTypes: MutableMap<String, String> = linkedMapOf(),
    private val classTypeParams: MutableMap<String, List<String>> = linkedMapOf(),
    private val unitStructs: MutableSet<String> = linkedSetOf(),
    private val memberFunctions: MutableList<DependencyFunction> = mutableListOf(),
    private val typeAliases: MutableMap<String, LinkedHashSet<String>> = linkedMapOf(),
) : KotlinDeclarationScopeWalker(sourceText) {
    private val twoFieldClasses = linkedSetOf<String>()
    private val candidateTwoFieldFns = mutableListOf<Pair<String, String>>()

    fun scan() {
        val packageName = parsePackageHeader() ?: return
        val groupPrefix = expectedCrateNs.substringBeforeLast('.', missingDelimiterValue = "")
        val matchesExpectedPkg =
            packageName == expectedCrateNs ||
                packageName.startsWith("$expectedCrateNs.") ||
                (
                    !expectedCrateNs.startsWith("io.github.kotlinmania.rustlang.") &&
                        groupPrefix.isNotEmpty() &&
                        packageName.startsWith("$groupPrefix.")
                )
        if (!matchesExpectedPkg) return
        scanScope(
            startIdx = 0,
            endExclusive = tokens.size,
            packageName = packageName,
            ownerCls = null,
            inCompanion = false,
        )
        for ((fnName, retSimple) in candidateTwoFieldFns) {
            if (retSimple in twoFieldClasses) {
                twoFieldResultFns += "$packageName.$fnName"
            }
        }
    }

    private fun recordExternalVariantArity(
        owner: String,
        variant: String,
        arity: Int,
        isUnit: Boolean,
    ) {
        enumVariantTypeArity.putIfMissing("$owner.$variant", arity)
        val prev = enumVariantTypeArity[variant]
        if (prev == null) {
            enumVariantTypeArity[variant] = arity
        } else if (prev != arity) {
            enumVariantTypeArity[variant] = -1
        }
        if (isUnit && arity > 0) {
            unitEnumVariants += "$owner.$variant"
            unitEnumVariants += variant
        }
    }

    private fun scanScope(
        startIdx: Int,
        endExclusive: Int,
        packageName: String,
        ownerCls: String?,
        inCompanion: Boolean,
    ) {
        walkDeclarationStatements(startIdx, endExclusive) { declStartIdx ->
            tryInspectDeclarationAt(declStartIdx, endExclusive, packageName, ownerCls, inCompanion)
        }
    }

    private fun tryInspectDeclarationAt(
        declStartIdx: Int,
        endExclusive: Int,
        packageName: String,
        ownerCls: String?,
        inCompanion: Boolean,
    ): Int? {
        var cur = skipLeadingAnnotations(declStartIdx, endExclusive)
        val modifiers = linkedSetOf<String>()
        while (cur < endExclusive) {
            val mod = identTextAt(cur) ?: break
            if (mod == "fun" && identTextAt(nextNonTriviaIndex(cur + 1, endExclusive)) == "interface") {
                modifiers += "fun"
                cur = nextNonTriviaIndex(cur + 1, endExclusive)
                break
            }
            if (mod !in KOTLIN_DECL_MODIFIERS) break
            modifiers += mod
            cur = nextNonTriviaIndex(cur + 1, endExclusive)
        }
        val declKw = identTextAt(cur) ?: return null
        if (declKw !in KOTLIN_DECL_KEYWORDS) return null

        if (ownerCls != null && !inCompanion && "companion" in modifiers && declKw == "object") {
            val braceIdx = findDeclarationBodyBrace(nextNonTriviaIndex(cur + 1, endExclusive), endExclusive)
            if (braceIdx >= 0) {
                val closeEnd = findMatchingBraceEndToken(braceIdx)
                scanScope(braceIdx + 1, closeEnd - 1, packageName, ownerCls = ownerCls, inCompanion = true)
                return closeEnd
            }
            return null
        }

        val isEffectivelyPublic = modifiers.none { it in setOf("private", "internal", "protected") }
        return when (declKw) {
            "class", "interface", "object" ->
                inspectTypeLikeDeclaration(cur, declKw, modifiers, endExclusive, packageName, ownerCls, inCompanion)
            "fun" -> {
                if (isEffectivelyPublic) {
                    inspectPublicFunctionDeclaration(cur, endExclusive, packageName, ownerCls, inCompanion)
                }
                null
            }
            "typealias", "val", "var" -> {
                if (isEffectivelyPublic) {
                    inspectPublicPropertyOrAlias(cur, declKw, endExclusive, packageName, ownerCls, inCompanion)
                }
                null
            }
            else -> null
        }
    }

    private fun inspectTypeLikeDeclaration(
        kwIdx: Int,
        declKw: String,
        modifiers: Set<String>,
        endExclusive: Int,
        packageName: String,
        ownerCls: String?,
        inCompanion: Boolean,
    ): Int? {
        val nameIdx = nextNonTriviaIndex(kwIdx + 1, endExclusive)
        val clsName = identTextAt(nameIdx)
        var afterName = if (clsName != null) nextNonTriviaIndex(nameIdx + 1, endExclusive) else nameIdx
        var typeParamSlice: String? = null
        if (punctAt(afterName) == '<') {
            val closeAngle = findMatchingTypeAngleToken(afterName)
            if (closeAngle > afterName) {
                typeParamSlice = source.substring(tokens[afterName].end, tokens[closeAngle].start)
                afterName = nextNonTriviaIndex(closeAngle + 1, endExclusive)
            }
        }

        var ctorScan = skipLeadingAnnotations(afterName, endExclusive)
        while (identTextAt(ctorScan) in setOf("public", "internal", "private", "protected")) {
            ctorScan = nextNonTriviaIndex(ctorScan + 1, endExclusive)
        }
        val hasExplicitCtorKw = identTextAt(ctorScan) == "constructor"
        if (hasExplicitCtorKw) {
            ctorScan = nextNonTriviaIndex(ctorScan + 1, endExclusive)
        }
        var openParenIdx = -1
        var closeParenIdx = -1
        if (punctAt(ctorScan) == '(') {
            val cp = findMatchingParenToken(ctorScan)
            if (cp >= ctorScan) {
                openParenIdx = ctorScan
                closeParenIdx = cp
                ctorScan = nextNonTriviaIndex(cp + 1, endExclusive)
            }
        } else if (!hasExplicitCtorKw) {
            ctorScan = afterName
        }

        val isEffectivelyPublic = modifiers.none { it in setOf("private", "internal", "protected") }
        if (ownerCls == null && clsName != null && isEffectivelyPublic) {
            pkgMapBySym.getOrPut(clsName) { linkedSetOf() } += packageName
            // A Rust unit struct is written as a class with no primary constructor.
            if (declKw == "class" &&
                openParenIdx < 0 &&
                !hasExplicitCtorKw &&
                modifiers.none { it in setOf("abstract", "sealed", "enum", "annotation", "data", "value", "inner") }
            ) {
                unitStructs += clsName
            }
            if (typeParamSlice != null) {
                val parsedTpNames =
                    splitTopLevelCommaList(typeParamSlice).mapNotNull { rawTp ->
                        rawTp
                            .substringBefore(':')
                            .trim()
                            .removePrefix("out ")
                            .removePrefix("in ")
                            .removePrefix("reified ")
                            .trim()
                            .takeIf { it.isNotEmpty() }
                    }
                if (parsedTpNames.isNotEmpty()) {
                    if (clsName !in classTypeParams) classTypeParams[clsName] = parsedTpNames
                    if ("$packageName.$clsName" !in classTypeParams) classTypeParams["$packageName.$clsName"] = parsedTpNames
                }
            }
            if (openParenIdx >= 0) {
                val ctorNames = extractNonDefaultParamNames(openParenIdx, closeParenIdx)
                if (ctorNames.size == 1 && ctorNames[0] in setOf("value", "valueCtorArg")) {
                    tupleStructArity.putIfMissing(clsName, 1)
                } else if (ctorNames.size >= 2 && ctorNames[0] in setOf("field0", "field0CtorArg")) {
                    val fieldCount = ctorNames.count(::isTupleCtorFieldIdent)
                    if (fieldCount >= 2) tupleStructArity.putIfMissing(clsName, fieldCount)
                }
                if ("data" in modifiers && declKw == "class" && countPrimaryCtorProperties(openParenIdx, closeParenIdx) == 2) {
                    twoFieldClasses += clsName
                }
                inspectPrimaryCtorFieldTypes(clsName, packageName, openParenIdx, closeParenIdx)
            }
        } else if (ownerCls != null && !inCompanion && clsName != null && "public" in modifiers) {
            inspectNestedVariantDeclaration(
                ownerCls = ownerCls,
                variantName = clsName,
                declKw = declKw,
                modifiers = modifiers,
                packageName = packageName,
                typeParamSlice = typeParamSlice,
                hasExplicitCtorKw = hasExplicitCtorKw,
                openParenIdx = openParenIdx,
                closeParenIdx = closeParenIdx,
                afterHeaderIdx = ctorScan,
                endExclusive = endExclusive,
            )
        }

        val braceIdx = findDeclarationBodyBrace(ctorScan, endExclusive)
        if (braceIdx < 0) return null
        val closeEnd = findMatchingBraceEndToken(braceIdx)
        if (ownerCls == null && clsName != null) {
            scanScope(braceIdx + 1, closeEnd - 1, packageName, ownerCls = clsName, inCompanion = false)
        }
        return closeEnd
    }

    private fun inspectNestedVariantDeclaration(
        ownerCls: String,
        variantName: String,
        declKw: String,
        modifiers: Set<String>,
        packageName: String,
        typeParamSlice: String?,
        hasExplicitCtorKw: Boolean,
        openParenIdx: Int,
        closeParenIdx: Int,
        afterHeaderIdx: Int,
        endExclusive: Int,
    ) {
        if ("data" in modifiers && declKw == "object" && punctAt(afterHeaderIdx) == ':') {
            if (identTextAt(nextNonTriviaIndex(afterHeaderIdx + 1, endExclusive)) == ownerCls) {
                recordExternalVariantArity(ownerCls, variantName, 0, isUnit = false)
            }
            return
        }
        if (declKw == "class" && openParenIdx >= 0 && punctAt(afterHeaderIdx) == ':') {
            val baseIdx = nextNonTriviaIndex(afterHeaderIdx + 1, endExclusive)
            if (identTextAt(baseIdx) != ownerCls) return
            inspectFnParamSimpleTypes("$ownerCls.$variantName", packageName, openParenIdx, closeParenIdx, allowNominalSimpleTypes = true)
            if (typeParamSlice == null || punctAt(nextNonTriviaIndex(baseIdx + 1, endExclusive)) != '<') return
            val typeArity = splitTopLevelCommaList(typeParamSlice).size
            if (typeArity <= 0) return
            val isEmptyUnitParens =
                !hasExplicitCtorKw &&
                    "data" !in modifiers &&
                    nextNonTriviaIndex(openParenIdx + 1, closeParenIdx) == closeParenIdx
            recordExternalVariantArity(ownerCls, variantName, typeArity, isUnit = isEmptyUnitParens)
        }
    }

    private fun findDeclarationBodyBrace(afterHeaderIdx: Int, endExclusive: Int): Int {
        if (punctAt(afterHeaderIdx) == '{') return afterHeaderIdx
        if (punctAt(afterHeaderIdx) != ':' && identTextAt(afterHeaderIdx) != "where") return -1
        var foundBrace = -1
        walkTopLevelTokens(afterHeaderIdx, endExclusive) { idx, tok, isAtTopLevel ->
            if (!isAtTopLevel) return@walkTopLevelTokens true
            if (tok is KotlinLexToken.Newline && startsSiblingDeclaration(nextNonTriviaIndex(idx + 1, endExclusive), endExclusive)) {
                return@walkTopLevelTokens false
            }
            when (punctAt(idx)) {
                '{' -> {
                    foundBrace = idx
                    false
                }
                ';' -> false
                else -> true
            }
        }
        return foundBrace
    }

    private fun startsSiblingDeclaration(tokenIdx: Int, endExclusive: Int): Boolean {
        if (tokenIdx >= endExclusive) return true
        if (punctAt(tokenIdx) == '@' || punctAt(tokenIdx) == '}') return true
        val word = identTextAt(tokenIdx) ?: return false
        return word == "package" ||
            word == "import" ||
            word in KOTLIN_DECL_MODIFIERS ||
            (word in KOTLIN_DECL_KEYWORDS && word != "where")
    }

    private fun inspectPublicFunctionDeclaration(
        funKwIdx: Int,
        endExclusive: Int,
        packageName: String,
        ownerCls: String?,
        inCompanion: Boolean = false,
    ) {
        var cur = nextNonTriviaIndex(funKwIdx + 1, endExclusive)
        if (punctAt(cur) == '<') {
            val closeAngle = findMatchingTypeAngleToken(cur)
            if (closeAngle > cur) {
                cur = nextNonTriviaIndex(closeAngle + 1, endExclusive)
            }
        }
        val firstIdent = identTextAt(cur) ?: return
        val recvSegments = mutableListOf(firstIdent)
        var afterChain = nextNonTriviaIndex(cur + 1, endExclusive)
        if (punctAt(afterChain) == '<') {
            val closeAngle = findMatchingTypeAngleToken(afterChain)
            if (closeAngle > afterChain) {
                afterChain = nextNonTriviaIndex(closeAngle + 1, endExclusive)
            }
        }
        while (punctAt(afterChain) == '.') {
            val nextIdx = nextNonTriviaIndex(afterChain + 1, endExclusive)
            val nextIdent = identTextAt(nextIdx) ?: return
            recvSegments += nextIdent
            afterChain = nextNonTriviaIndex(nextIdx + 1, endExclusive)
            if (punctAt(afterChain) == '<') {
                val closeAngle = findMatchingTypeAngleToken(afterChain)
                if (closeAngle > afterChain) {
                    afterChain = nextNonTriviaIndex(closeAngle + 1, endExclusive)
                }
            }
        }
        if (punctAt(afterChain) != '(') return
        val closeParen = findMatchingParenToken(afterChain)
        if (closeParen < afterChain) return

        val fnName = recvSegments.last()
        val companionRecvOwner =
            if (ownerCls == null && recvSegments.size >= 3 && recvSegments[recvSegments.size - 2] == "Companion") {
                recvSegments[recvSegments.size - 3]
            } else {
                null
            }
        if (companionRecvOwner != null) {
            val compKey = "$companionRecvOwner.$fnName"
            companionExtensionPackages.getOrPut(compKey) { linkedSetOf() } += packageName
            inspectFnParamSimpleTypes(compKey, packageName, afterChain, closeParen)
            inspectFnReturnType(
                returnKey = compKey,
                packageName = packageName,
                afterParenIdx = closeParen + 1,
                endExclusive = endExclusive,
                recordNullableAndTwoField = false,
            )
            return
        }
        if (ownerCls == null && recvSegments.size == 2) {
            val recvOwner = recvSegments[0]
            val extKey = "$recvOwner.${recvSegments[1]}"
            if (recvOwner.firstOrNull()?.isUpperCase() == true &&
                recvOwner !in KOTLIN_STDLIB_SHADOWED_IMPORTS &&
                recvOwner !in KOTLIN_COLLECTION_INTERFACES &&
                recvOwner !in setOf("Any", "String", "CharSequence", "Array", "ByteArray", "UByteArray", "IntArray", "LongArray", "ArrayDeque", "ArrayList", "HashMap", "HashSet", "KMutableProperty0", "Ref", "MutRef", "SliceRef", "SliceMut")
            ) {
                companionExtensionPackages.getOrPut(extKey) { linkedSetOf() } += packageName
            }
            inspectFnParamSimpleTypes(extKey, packageName, afterChain, closeParen)
            inspectFnReturnType(
                returnKey = extKey,
                packageName = packageName,
                afterParenIdx = closeParen + 1,
                endExclusive = endExclusive,
                recordNullableAndTwoField = false,
            )
            return
        }
        if (ownerCls == null && recvSegments.size > 1) return

        val paramNames = extractNonDefaultParamNames(afterChain, closeParen)
        if (paramNames.isNotEmpty()) {
            val shape = paramNames.size to paramNames
            val simpleKey = if (ownerCls == null) fnName else "$ownerCls.$fnName"
            fnConstParams.putScopedAndSimpleIfMissing(packageName, simpleKey, shape)
        }
        if (ownerCls != null) {
            val memberKey = "$ownerCls.$fnName"
            recordMemberFunction(ownerCls, fnName, nextNonTriviaIndex(funKwIdx + 1, endExclusive), afterChain, closeParen, endExclusive, inCompanion)
            inspectFnParamSimpleTypes(memberKey, packageName, afterChain, closeParen)
            inspectFnReturnType(
                returnKey = memberKey,
                packageName = packageName,
                afterParenIdx = closeParen + 1,
                endExclusive = endExclusive,
                recordNullableAndTwoField = false,
                ownerClassName = if (inCompanion) null else ownerCls,
            )
            return
        }

        pkgMapBySym.getOrPut(fnName) { linkedSetOf() } += packageName
        inspectFnParamSimpleTypes(fnName, packageName, afterChain, closeParen)
        inspectFnReturnType(
            returnKey = fnName,
            packageName = packageName,
            afterParenIdx = closeParen + 1,
            endExclusive = endExclusive,
            recordNullableAndTwoField = true,
        )
    }

    private fun returnTypeTokens(retStart: Int, endExclusive: Int): List<KotlinLexToken> {
        val retTokens = mutableListOf<KotlinLexToken>()
        walkTopLevelTokens(retStart, endExclusive) { idx, tok, isAtTopLevel ->
            if (isAtTopLevel) {
                if (tok is KotlinLexToken.Newline && startsSiblingDeclaration(nextNonTriviaIndex(idx + 1, endExclusive), endExclusive)) {
                    return@walkTopLevelTokens false
                }
                if (identTextAt(idx) == "where") return@walkTopLevelTokens false
                val ch = punctAt(idx)
                if (ch == '=' || ch == '{' || ch == ';') return@walkTopLevelTokens false
            }
            if (!isTriviaToken(tok)) {
                retTokens += tok
            }
            true
        }
        return retTokens
    }

    private fun recordMemberFunction(
        owner: String,
        name: String,
        afterFun: Int,
        openParen: Int,
        closeParen: Int,
        endExclusive: Int,
        inCompanion: Boolean,
    ) {
        val typeParameters =
            if (punctAt(afterFun) == '<') {
                splitTopLevelCommaList(source.substring(tokens[afterFun].end, tokens[findMatchingTypeAngleToken(afterFun)].start)).map { it.substringBefore(':').trim() }
            } else {
                emptyList()
            }
        val parameters =
            splitTopLevelCommaList(source.substring(tokens[openParen].end, tokens[closeParen].start))
                .filter { it.isNotBlank() && '=' !in it }
                .map { it.substringAfter(':').trim() }
        val colon = nextNonTriviaIndex(closeParen + 1, endExclusive)
        val returns =
            if (punctAt(colon) == ':') {
                val tokensOfType = returnTypeTokens(nextNonTriviaIndex(colon + 1, endExclusive), endExclusive)
                if (tokensOfType.isEmpty()) return
                source.substring(tokensOfType.first().start, tokensOfType.last().end)
            } else {
                "Unit"
            }
        memberFunctions += DependencyFunction(owner, classTypeParams[owner].orEmpty(), name, typeParameters, parameters, returns, inCompanion)
    }

    private fun inspectFnReturnType(
        returnKey: String,
        packageName: String,
        afterParenIdx: Int,
        endExclusive: Int,
        recordNullableAndTwoField: Boolean,
        ownerClassName: String? = null,
    ) {
        val colonIdx = nextNonTriviaIndex(afterParenIdx, endExclusive)
        if (punctAt(colonIdx) != ':') return
        val retStart = nextNonTriviaIndex(colonIdx + 1, endExclusive)
        if (recordNullableAndTwoField) {
            readDottedIdentifier(retStart, endExclusive)?.first?.let { dotted ->
                candidateTwoFieldFns += returnKey to dotted.substringAfterLast('.')
            }
        }

        val retTokens = returnTypeTokens(retStart, endExclusive)
        if (retTokens.isEmpty()) return
        val hasTrailingQuestion =
            retTokens.last().let { it is KotlinLexToken.Punct && it.ch == '?' }
        val resultEndLimit = if (hasTrailingQuestion) retTokens.size - 1 else retTokens.size
        val angleOpenPos =
            (0 until resultEndLimit - 1).firstOrNull { pos ->
                val tok = retTokens[pos]
                val nextTok = retTokens[pos + 1]
                tok is KotlinLexToken.Ident &&
                    tok.rawText in setOf("Result", "RustResult", "Pair", "Triple") &&
                    nextTok is KotlinLexToken.Punct &&
                    nextTok.ch == '<' &&
                    (pos == 0 || (retTokens[pos - 1] as? KotlinLexToken.Punct)?.ch == '.')
            }
        if (angleOpenPos != null) {
            val openTok = retTokens[angleOpenPos + 1]
            val closeTok = retTokens[resultEndLimit - 1]
            if (closeTok is KotlinLexToken.Punct && closeTok.ch == '>' && closeTok.start > openTok.end) {
                val innerSlice = source.substring(openTok.end, closeTok.start)
                val args = splitTopLevelCommaList(innerSlice)
                val resultHead = (retTokens[angleOpenPos] as KotlinLexToken.Ident).rawText
                if (resultHead in setOf("Result", "RustResult", "Pair") && args.size == 2) {
                    val resultType = "$resultHead<${args[0].trim()}, ${args[1].trim()}>" + if (hasTrailingQuestion) "?" else ""
                    fnReturnTypes.putIfMissing(returnKey, resultType)
                    fnReturnTypes.putIfMissing("$packageName.$returnKey", resultType)
                } else if (resultHead in setOf("Result", "RustResult") && args.size == 1 && ownerClassName != null) {
                    val resultType = "$resultHead<${args[0].trim()}>" + if (hasTrailingQuestion) "?" else ""
                    fnReturnTypes.putIfMissing(returnKey, resultType)
                    fnReturnTypes.putIfMissing("$packageName.$returnKey", resultType)
                } else if (resultHead == "Triple" && args.size == 3) {
                    val resultType = "Triple<${args[0].trim()}, ${args[1].trim()}, ${args[2].trim()}>" + if (hasTrailingQuestion) "?" else ""
                    fnReturnTypes.putIfMissing(returnKey, resultType)
                    fnReturnTypes.putIfMissing("$packageName.$returnKey", resultType)
                }
            }
        } else if (resultEndLimit > 0) {
            val sliceText = source.substring(retTokens.first().start, retTokens[resultEndLimit - 1].end).trim()
            val cleanSimple = sliceText.removePrefix("kotlin.").trim()
            val isOwnerClassTp = ownerClassName != null && cleanSimple in classTypeParams[ownerClassName].orEmpty()
            if (cleanSimple in EXTERNAL_SIMPLE_RETURN_SCALARS || cleanSimple in C_NAMES_OF_DEPENDENCIES || isOwnerClassTp) {
                val scalarTy = cleanSimple + if (hasTrailingQuestion) "?" else ""
                fnReturnTypes.putIfMissing(returnKey, scalarTy)
                fnReturnTypes.putIfMissing("$packageName.$returnKey", scalarTy)
            }
        }
        if (!recordNullableAndTwoField || !hasTrailingQuestion) return
        val hasArrow = retTokens.any { it is KotlinLexToken.Arrow }
        val parenthesizedFnNullable =
            retTokens.size >= 3 &&
                retTokens.first().let { it is KotlinLexToken.Punct && it.ch == '(' } &&
                retTokens[retTokens.size - 2].let { it is KotlinLexToken.Punct && it.ch == ')' }
        if (!hasArrow || parenthesizedFnNullable) {
            nullableReturnFns += "$packageName.$returnKey"
        }
    }

    private fun inspectPublicPropertyOrAlias(
        kwIdx: Int,
        declKw: String,
        endExclusive: Int,
        packageName: String,
        ownerCls: String?,
        inCompanion: Boolean,
    ) {
        var nameIdx = nextNonTriviaIndex(kwIdx + 1, endExclusive)
        if (punctAt(nameIdx) == '<') {
            val closeAngle = findMatchingTypeAngleToken(nameIdx)
            if (closeAngle > nameIdx) {
                nameIdx = nextNonTriviaIndex(closeAngle + 1, endExclusive)
            }
        }
        val symName = identTextAt(nameIdx) ?: return
        var afterSymIdx = nextNonTriviaIndex(nameIdx + 1, endExclusive)
        if (ownerCls == null && (declKw == "val" || declKw == "var") && (punctAt(afterSymIdx) == '<' || punctAt(afterSymIdx) == '.')) {
            val recvSegments = mutableListOf(symName)
            if (punctAt(afterSymIdx) == '<') {
                val closeAngle = findMatchingTypeAngleToken(afterSymIdx)
                if (closeAngle > afterSymIdx) {
                    afterSymIdx = nextNonTriviaIndex(closeAngle + 1, endExclusive)
                }
            }
            while (punctAt(afterSymIdx) == '.') {
                val nextIdx = nextNonTriviaIndex(afterSymIdx + 1, endExclusive)
                val nextIdent = identTextAt(nextIdx) ?: return
                recvSegments += nextIdent
                afterSymIdx = nextNonTriviaIndex(nextIdx + 1, endExclusive)
                if (punctAt(afterSymIdx) == '<') {
                    val closeAngle = findMatchingTypeAngleToken(afterSymIdx)
                    if (closeAngle > afterSymIdx) {
                        afterSymIdx = nextNonTriviaIndex(closeAngle + 1, endExclusive)
                    }
                }
            }
            if (recvSegments.size >= 3 && recvSegments[recvSegments.size - 2] == "Companion") {
                val compKey = "${recvSegments[recvSegments.size - 3]}.${recvSegments.last()}"
                companionExtensionPackages.getOrPut(compKey) { linkedSetOf() } += packageName
            } else if (recvSegments.size == 2 && recvSegments[1].all { it.isUpperCase() || it.isDigit() || it == '_' }) {
                val compKey = "${recvSegments[0]}.${recvSegments[1]}"
                companionExtensionPackages.getOrPut(compKey) { linkedSetOf() } += packageName
            }
            return
        }
        if (ownerCls == null) {
            if (declKw == "typealias" && punctAt(afterSymIdx) == '=') {
                readDottedIdentifier(nextNonTriviaIndex(afterSymIdx + 1, endExclusive), endExclusive)?.first?.let { typeAliases.getOrPut(symName) { linkedSetOf() } += it.substringAfterLast('.') }
            }
            if (punctAt(afterSymIdx) != '.') {
                pkgMapBySym.getOrPut(symName) { linkedSetOf() } += packageName
            }
        } else if (!inCompanion && (declKw == "val" || declKw == "var") && punctAt(afterSymIdx) == ':') {
            if (symName == "value") {
                tupleStructArity.putIfMissing(ownerCls, 1)
            } else if (symName.startsWith("field")) {
                val fieldIdx = symName.removePrefix("field").toIntOrNull()
                if (fieldIdx != null && fieldIdx >= 1) {
                    tupleStructArity[ownerCls] = maxOf(tupleStructArity[ownerCls] ?: 0, fieldIdx + 1)
                }
            } else if (
                declKw == "val" &&
                symName.any { it.isLetter() } &&
                symName.all { !it.isLetter() || it.isUpperCase() }
            ) {
                val typeStart = nextNonTriviaIndex(afterSymIdx + 1, endExclusive)
                val typeTokens = mutableListOf<KotlinLexToken>()
                walkTopLevelTokens(typeStart, endExclusive) { idx, tok, isAtTopLevel ->
                    if (isAtTopLevel) {
                        if (tok is KotlinLexToken.Newline) {
                            val prev = previousNonTriviaToken(idx)
                            if (prev !is KotlinLexToken.Arrow &&
                                (prev as? KotlinLexToken.Punct)?.ch !in setOf('.', '|', '&')
                            ) {
                                return@walkTopLevelTokens false
                            }
                        }
                        if (identTextAt(idx) in setOf("get", "set") &&
                            punctAt(nextNonTriviaIndex(idx + 1, endExclusive)) == '('
                        ) {
                            return@walkTopLevelTokens false
                        }
                        val ch = punctAt(idx)
                        if (ch == '=' || ch == '{' || ch == ';' || ch == '}') return@walkTopLevelTokens false
                    }
                    if (!isTriviaToken(tok)) {
                        typeTokens += tok
                    }
                    true
                }
                if (typeTokens.isNotEmpty()) {
                    val typeText = source.substring(typeTokens.first().start, typeTokens.last().end).trim()
                    if (typeText.isNotEmpty()) {
                        traitConstTypes.putIfMissing("$ownerCls.$symName", typeText)
                    }
                }
            }
        }
    }

    private fun extractNonDefaultParamNames(openParenIdx: Int, closeParenIdx: Int): List<String> {
        val names = mutableListOf<String>()
        for (range in splitTopLevelCommaTokenRanges(openParenIdx + 1, closeParenIdx)) {
            val rangeEnd = range.last + 1
            val start = skipLeadingAnnotations(nextNonTriviaIndex(range.first, rangeEnd), rangeEnd)
            if (start >= rangeEnd) continue
            var colonIdx = -1
            var hasDefault = false
            walkTopLevelTokens(start, rangeEnd) { idx, _, isAtTopLevel ->
                if (isAtTopLevel) {
                    when (punctAt(idx)) {
                        ':' -> if (colonIdx < 0) colonIdx = idx
                        '=' -> {
                            hasDefault = true
                            return@walkTopLevelTokens false
                        }
                    }
                }
                true
            }
            if (hasDefault || colonIdx <= range.first) continue
            val prevTok = previousNonTriviaToken(colonIdx)
            val paramName =
                when (prevTok) {
                    is KotlinLexToken.Ident -> prevTok.rawText
                    is KotlinLexToken.BacktickIdent -> prevTok.ident
                    else -> null
                }
            if (!paramName.isNullOrEmpty()) {
                names += paramName
            }
        }
        return names
    }

    private fun inspectFnParamSimpleTypes(
        paramKey: String,
        packageName: String,
        openParenIdx: Int,
        closeParenIdx: Int,
        allowNominalSimpleTypes: Boolean = false,
    ) {
        val types = mutableListOf<String>()
        for (range in splitTopLevelCommaTokenRanges(openParenIdx + 1, closeParenIdx)) {
            val rangeEnd = range.last + 1
            val start = skipLeadingAnnotations(nextNonTriviaIndex(range.first, rangeEnd), rangeEnd)
            if (start >= rangeEnd) continue
            var colonIdx = -1
            var eqIdx = -1
            walkTopLevelTokens(start, rangeEnd) { idx, _, isAtTopLevel ->
                if (isAtTopLevel) {
                    when (punctAt(idx)) {
                        ':' -> if (colonIdx < 0) colonIdx = idx
                        '=' -> if (eqIdx < 0) eqIdx = idx
                    }
                }
                true
            }
            if (colonIdx < start) {
                types += ""
                continue
            }
            val tyStart = nextNonTriviaIndex(colonIdx + 1, if (eqIdx > colonIdx) eqIdx else rangeEnd)
            val tyEndLimit = if (eqIdx > colonIdx) eqIdx else rangeEnd
            var tyLastEnd = -1
            var tyFirstStart = -1
            for (idx in tyStart until tyEndLimit) {
                val tok = tokens[idx]
                if (!isTriviaToken(tok)) {
                    if (tyFirstStart < 0) tyFirstStart = tok.start
                    tyLastEnd = tok.end
                }
            }
            val rawTy =
                if (tyFirstStart >= 0 && tyLastEnd > tyFirstStart) {
                    source
                        .substring(tyFirstStart, tyLastEnd)
                        .trim()
                        .removeSuffix("?")
                        .trim()
                } else {
                    ""
                }
            val normalizedTy = rawTy.removePrefix("kotlin.")
            val isTrackedSimple =
                normalizedTy in EXTERNAL_SIMPLE_RETURN_SCALARS ||
                    normalizedTy in C_NAMES_OF_DEPENDENCIES ||
                    normalizedTy in setOf("ConstPtr", "MutPtr") ||
                    ((normalizedTy.startsWith("List<") || normalizedTy.startsWith("MutableList<")) && normalizedTy.endsWith(">")) ||
                    normalizedTy.headKotlinTypePath() in setOf("Range", "RangeInclusive", "RangeFrom", "RangeTo", "RangeToInclusive", "RangeFull", "RangeBounds") ||
                    (
                        (allowNominalSimpleTypes || paramKey.endsWith(".from")) &&
                            normalizedTy.length > 1 &&
                            normalizedTy[0].isUpperCase() &&
                            normalizedTy.all { it.isLetterOrDigit() || it == '_' }
                    )
            types += if (isTrackedSimple) normalizedTy else ""
        }
        if (types.any { it.isNotEmpty() }) {
            val arityKey = "$paramKey#${types.size}"
            fnParamSimpleTypes.putIfMissing(arityKey, types)
            fnParamSimpleTypes.putIfMissing(paramKey, types)
            fnParamSimpleTypes.putIfMissing("$packageName.$arityKey", types)
            fnParamSimpleTypes.putIfMissing("$packageName.$paramKey", types)
        }
    }

    private fun inspectPrimaryCtorFieldTypes(
        ownerCls: String,
        packageName: String,
        openParenIdx: Int,
        closeParenIdx: Int,
    ) {
        for (range in splitTopLevelCommaTokenRanges(openParenIdx + 1, closeParenIdx)) {
            val rangeEnd = range.last + 1
            var k = skipLeadingAnnotations(nextNonTriviaIndex(range.first, rangeEnd), rangeEnd)
            var sawPropKw = false
            var propName: String? = null
            var colonIdx = -1
            var eqIdx = -1
            while (k < rangeEnd) {
                val id = identTextAt(k)
                when {
                    colonIdx < 0 && id in setOf("val", "var") -> sawPropKw = true
                    colonIdx < 0 && sawPropKw && propName == null && id != null -> propName = id
                    punctAt(k) == ':' && colonIdx < 0 -> colonIdx = k
                    punctAt(k) == '=' && colonIdx >= 0 && eqIdx < 0 -> eqIdx = k
                }
                k = nextNonTriviaIndex(k + 1, rangeEnd)
            }
            if (!sawPropKw || propName == null || colonIdx < 0) continue
            val tyStart = nextNonTriviaIndex(colonIdx + 1, if (eqIdx > colonIdx) eqIdx else rangeEnd)
            val tyEndLimit = if (eqIdx > colonIdx) eqIdx else rangeEnd
            var tyFirstStart = -1
            var tyLastEnd = -1
            for (idx in tyStart until tyEndLimit) {
                val tok = tokens[idx]
                if (!isTriviaToken(tok)) {
                    if (tyFirstStart < 0) tyFirstStart = tok.start
                    tyLastEnd = tok.end
                }
            }
            if (tyFirstStart < 0 || tyLastEnd <= tyFirstStart) continue
            val rawTy = source.substring(tyFirstStart, tyLastEnd).trim().removePrefix("kotlin.")
            val cleanTy = rawTy.removeSuffix("?").trim()
            if (cleanTy in EXTERNAL_SIMPLE_RETURN_SCALARS ||
                cleanTy in setOf("ConstPtr", "MutPtr", "NonNull") ||
                ((cleanTy.startsWith("List<") || cleanTy.startsWith("MutableList<")) && cleanTy.endsWith(">"))
            ) {
                val simpleKey = "$ownerCls.$propName"
                structFieldTypes.putIfMissing(simpleKey, rawTy)
                structFieldTypes.putIfMissing("$packageName.$simpleKey", rawTy)
            }
        }
    }

    companion object {
        internal val EXTERNAL_SIMPLE_RETURN_SCALARS: Set<String> =
            wordSet("UByte UShort UInt ULong Byte Short Int Long Usize Isize Float Double Boolean Char String")
    }

    private fun countPrimaryCtorProperties(openParenIdx: Int, closeParenIdx: Int): Int {
        var count = 0
        for (range in splitTopLevelCommaTokenRanges(openParenIdx + 1, closeParenIdx)) {
            val rangeEnd = range.last + 1
            var k = skipLeadingAnnotations(nextNonTriviaIndex(range.first, rangeEnd), rangeEnd)
            while (k < rangeEnd) {
                if (punctAt(k) == ':') break
                val word = identTextAt(k)
                if (word == "val" || word == "var") {
                    count++
                    break
                }
                k++
            }
        }
        return count
    }
}
