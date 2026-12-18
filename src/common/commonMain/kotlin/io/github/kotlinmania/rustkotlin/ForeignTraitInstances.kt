package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.ExprList
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.FnArgList
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.GenericParamList
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.LitInt
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.UseTree
import io.github.kotlinmania.syn.UseTreeList
import io.github.kotlinmania.syn.Visibility
import io.github.kotlinmania.syn.WhereClause
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.WherePredicateList
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.token.Comma

/**
 * A crate's own traits that it implements only for types such as `Wrapping<u32>` and `Wrapping<u64>`: another crate's
 * generic type, once for each primitive argument.
 *
 * A Kotlin class implements an interface where it is declared, and once for all its type arguments, so neither the
 * trait nor a function generic over it can be written as it is. They are written as rustc compiles them: the items of
 * each implementation stand on their own, and each generic function is there once for each implementing type.
 */
internal class ForeignTraitModule private constructor(
    private val path: List<String>,
    private val traits: Map<String, ForeignTrait>,
    private val instances: Map<String, SynType>,
    private val genericFns: Map<String, String>,
) {
    /** One of the traits: the names of its items, and its implementations by the key of the implementing type. */
    private class ForeignTrait(
        val item: Item.Trait,
        val impls: Map<String, Item.Impl>,
    ) {
        val name: String = item.ident.cleanIdent()
        val consts = item.items.filterIsInstance<TraitItem.Const>().mapTo(linkedSetOf()) { it.ident.cleanIdent() }
        val fns = item.items.filterIsInstance<TraitItem.Fn>().mapTo(linkedSetOf()) { it.sig.cleanFnName() }
        val methods =
            item.items
                .filterIsInstance<TraitItem.Fn>()
                .filter { fn -> fn.sig.inputs.any { it is FnArg.Receiver } }
                .mapTo(linkedSetOf()) { it.sig.cleanFnName() }
    }

    /** The name [member] of one of the traits has for the type with [key], or null where no trait has such an item. */
    private fun itemName(member: String, key: String): String? {
        val owner = traits.values.firstOrNull { member in it.consts || member in it.fns } ?: return null
        val name = "${owner.name.camelToSnake()}_${member}_$key"
        return if (member in owner.consts) name.uppercase() else name
    }

    private fun isMethod(member: String): Boolean = traits.values.any { member in it.methods }

    private fun associatedType(name: String, key: String): SynType? =
        traits.values.firstNotNullOfOrNull { trait ->
            trait.impls[key]
                ?.items
                ?.filterIsInstance<ImplItem.AssocType>()
                ?.firstOrNull { it.ident.cleanIdent() == name }
                ?.ty
        }

    /** The file that declares the traits, with their items and generic functions written out for each type. */
    fun instantiate(file: File): File =
        file.copy(
            items =
                file.items.flatMap { item ->
                    when {
                        item is Item.Trait && item.ident.cleanIdent() in traits -> emptyList()
                        item is Item.Impl -> implItems(item) ?: listOf(item)
                        item is Item.Fn && item.sig.cleanFnName() in genericFns -> instances.keys.map { instantiateFn(item, it) }
                        else -> listOf(item)
                    }
                },
        )

    private fun implItems(impl: Item.Impl): List<Item>? {
        val trait =
            impl.traitPath
                ?.path
                ?.singleSegment()
                ?.cleanIdent()
                ?.let(traits::get) ?: return null
        val key =
            trait.impls.entries
                .firstOrNull { it.value === impl }
                ?.key ?: return null
        val folder = InstanceFolder(key, setOf("Self"), emptyMap())
        val visibility = trait.item.vis
        return impl.items.mapNotNull { item ->
            when (item) {
                is ImplItem.Const ->
                    Item.Const(
                        attrs = item.attrs,
                        vis = visibility,
                        constToken = item.constToken,
                        ident = item.ident.renamed(itemName(item.ident.cleanIdent(), key)!!),
                        generics = item.generics,
                        colonToken = item.colonToken,
                        ty = folder.foldType(item.ty),
                        eqToken = item.eqToken,
                        expr = folder.foldExpr(item.expr),
                        semiToken = item.semiToken,
                    )
                is ImplItem.Fn -> {
                    val sig = folder.foldSignature(item.sig)
                    Item.Fn(
                        attrs = item.attrs,
                        vis = visibility,
                        sig = sig.copy(ident = sig.ident.renamed(itemName(sig.cleanFnName(), key)!!), inputs = receiverAsValue(sig.inputs, key)),
                        block = folder.foldBlock(item.block),
                    )
                }
                else -> null
            }
        }
    }

    private fun receiverAsValue(inputs: FnArgList, key: String): FnArgList {
        if (inputs.none { it is FnArg.Receiver }) return inputs
        val receiver =
            (parseItem("fn f($RECEIVER_NAME: ${instances.getValue(key).toTokenStream()}) {}") as Item.Fn).sig.inputs.first() as FnArg
        return inputs.copy({ if (it is FnArg.Receiver) receiver else it }, { it })
    }

    private fun instantiateFn(fn: Item.Fn, key: String): Item.Fn {
        val param = fn.sig.generics.foreignParam()!!
        val typeOnly = InstanceFolder(key, setOf(param), emptyMap())
        val predicates =
            fn.sig.generics.whereClause
                ?.predicates
                ?.toList()
                .orEmpty()
        val (ofParam, others) = predicates.partition { it.mentions(param) }
        val lengths = ofParam.mapNotNull { solveArrayLength(typeOnly.foldWherePredicate(it)) }.toMap()
        val folder = InstanceFolder(key, setOf(param), lengths)
        val sig = folder.foldSignature(fn.sig)
        val generics =
            Generics(
                params =
                    GenericParamList().also { kept ->
                        sig.generics.params
                            .filter { it.paramName() != param && it.paramName() !in lengths }
                            .forEach { kept.push(it as GenericParam) { Comma.default() } }
                    },
                whereClause =
                    others.takeIf { it.isNotEmpty() }?.let { kept ->
                        WhereClause(
                            fn.sig.generics.whereClause!!
                                .whereToken,
                            WherePredicateList().also { list -> kept.forEach { list.push(it) { Comma.default() } } },
                        )
                    },
            )
        return fn.copy(
            sig = sig.copy(ident = sig.ident.renamed("${fn.sig.cleanFnName()}_$key"), generics = generics),
            block = folder.foldBlock(fn.block),
        )
    }

    /** `&[u8; 4]: From<&[u8; N]>` holds only for `N = 4`: the length that a bound on an associated type settles. */
    private fun solveArrayLength(predicate: WherePredicate): Pair<String, Expr>? {
        val type = predicate as? WherePredicate.TypePredicate ?: return null
        val target = type.boundedTy.withoutReference() as? SynType.Array ?: return null
        val from = type.bounds.traitPaths().firstOrNull { it.lastCleanIdent() == "From" } ?: return null
        val arguments = from.segments.last()?.arguments as? PathArguments.AngleBracketed ?: return null
        val source = (arguments.args.first() as? GenericArgument.TypeArg)?.type?.withoutReference() as? SynType.Array ?: return null
        val length = (source.len as? Expr.Path)?.path?.singleSegment()?.cleanIdent() ?: return null
        if (target.elem.toTokenStream().toString() != source.elem.toTokenStream().toString()) return null
        return length to target.len
    }

    private fun Generics.foreignParam(): String? {
        val inline =
            params.filterIsInstance<GenericParam.TypeParam>().filter { param -> param.bounds.traitPaths().any(::isForeignTrait) }.map { it.ident.cleanIdent() }
        val inWhere =
            whereClause
                ?.predicates
                ?.filterIsInstance<WherePredicate.TypePredicate>()
                ?.filter { predicate -> predicate.bounds.traitPaths().any(::isForeignTrait) }
                ?.mapNotNull { (it.boundedTy as? SynType.Path)?.path?.singleSegment()?.cleanIdent() }
                .orEmpty()
        return (inline + inWhere).distinct().singleOrNull()
    }

    private fun isForeignTrait(path: Path): Boolean = path.singleSegment()?.cleanIdent() in traits

    /** Writes the type with [key] in place of the type parameters [names], and the settled [lengths] in place of theirs. */
    private inner class InstanceFolder(
        private val key: String,
        private val names: Set<String>,
        private val lengths: Map<String, Expr>,
    ) : Fold() {
        private val type = instances.getValue(key)

        override fun foldType(t: SynType): SynType {
            val path = (t as? SynType.Path)?.path ?: return super.foldType(t)
            if (path.singleSegment()?.cleanIdent() in names) return type.deepCopy()
            val associated = projectedItem(path, t.qself != null)?.let { associatedType(it, key) } ?: return super.foldType(t)
            return InstanceFolder(key, names + "Self", lengths).foldType(associated.deepCopy())
        }

        override fun foldGenericArgument(genArg: GenericArgument): GenericArgument {
            val name = ((genArg as? GenericArgument.TypeArg)?.type as? SynType.Path)?.path?.singleSegment()?.cleanIdent()
            return lengths[name]?.let { GenericArgument.ConstArg(it.deepCopy()) } ?: super.foldGenericArgument(genArg)
        }

        override fun foldExpr(e: Expr): Expr =
            when (e) {
                is Expr.Call -> foldConstructor(e) ?: super.foldExpr(e)
                is Expr.MethodCall -> {
                    val method = e.method.cleanIdent()
                    if (isMethod(method)) {
                        val args = ExprList()
                        (listOf(e.receiver) + e.args.toList()).forEach { arg -> args.push(foldExpr(arg)) { Comma.default() } }
                        Expr.Call(e.attrs, pathExpr(itemName(method, key)!!, e.method), e.parenToken, args)
                    } else {
                        super.foldExpr(e)
                    }
                }
                is Expr.Path -> foldPathExpr(e) ?: super.foldExpr(e)
                else -> super.foldExpr(e)
            }

        private fun foldPathExpr(e: Expr.Path): Expr? {
            projectedItem(e.path, e.qself != null)?.let { member ->
                itemName(member, key)?.let {
                    return pathExpr(
                        it,
                        e.path.segments
                            .last()!!
                            .ident,
                    )
                }
            }
            val segment = e.path.singleSegment() ?: return null
            val name = segment.cleanIdent()
            return when {
                name in names -> pathExpr(typeName(type), segment.ident)
                name == "self" && "Self" in names -> pathExpr(RECEIVER_NAME, segment.ident)
                name in genericFns -> pathExpr("${name}_$key", segment.ident)
                else -> lengths[name]?.deepCopy()
            }
        }

        /** `Self(0)` for `Wrapping<u32>` is `Wrapping(0u32)`: the literal keeps the type that the name `Self` gave it. */
        private fun foldConstructor(call: Expr.Call): Expr? {
            val segment = (call.func as? Expr.Path)?.path?.singleSegment()?.takeIf { it.cleanIdent() in names } ?: return null
            val literal = ((call.args.toList().singleOrNull() as? Expr.Lit)?.lit as? Lit.Int)?.value?.takeIf { it.suffix().isEmpty() } ?: return null
            val args = ExprList()
            val typed = LitInt(literal.toTokenStream().toString(), primitiveArgument(type)!!, literal.span())
            args.push(Expr.Lit(mutableListOf(), Lit.Int(typed))) { Comma.default() }
            return Expr.Call(call.attrs, pathExpr(typeName(type), segment.ident), call.parenToken, args)
        }

        private fun projectedItem(path: Path, isQualified: Boolean): String? {
            val segments = path.cleanIdentStrings()
            return when {
                isQualified && segments.size == 2 && segments[0] in traits -> segments[1]
                !isQualified && segments.size == 2 && segments[0] in names -> segments[1]
                else -> null
            }
        }
    }

    /**
     * [file], another module that uses the traits or the generic functions, with the items for the one implementing
     * type that it works with in their place. A file that works with more than one is left as it is.
     */
    fun useInstances(file: File): File {
        val used = linkedSetOf<String>()
        for (item in file.items.filterIsInstance<Item.Use>()) {
            val leaves = mutableListOf<UseLeaf>()
            collectUseLeaves(item.tree, emptyList(), leaves)
            leaves.filter { isOwnPath(it.segments.dropLast(1)) && it.alias == null }.mapTo(used) { it.segments.last() }
        }
        val key = instanceIn(file) ?: return file
        val aliases =
            file.items
                .filterIsInstance<Item.ItemType>()
                .filter { it.ty.toTokenStream().toString() == instances.getValue(key).toTokenStream().toString() }
                .mapTo(hashSetOf()) { it.ident.cleanIdent() }
        val needed = linkedSetOf<String>()
        val rewritten =
            object : Fold() {
                override fun foldExpr(e: Expr): Expr {
                    if (e !is Expr.Path || e.qself != null) return super.foldExpr(e)
                    val segments = e.path.cleanIdentStrings()
                    val last =
                        e.path.segments
                            .last()!!
                            .ident
                    if (segments.size == 1 && segments[0] in used && segments[0] in genericFns) return pathExpr("${segments[0]}_$key", last)
                    if (segments.size == 2 && segments[0] in aliases && used.any(traits::containsKey)) {
                        itemName(segments[1], key)?.let {
                            needed += it
                            return pathExpr(it, last)
                        }
                    }
                    return if (isOwnFunction(e)) e.copy(path = e.path.withLastIdent("${segments.last()}_$key")) else super.foldExpr(e)
                }
            }.foldFile(file)
        return rewritten.copy(
            items =
                rewritten.items.map { item ->
                    if (item is Item.Use) item.copy(tree = foldUse(item.tree, emptyList(), key, needed) ?: UseTree.Group(item.emptyBraces(), UseTreeList())) else item
                },
        )
    }

    /** The implementing type that [file] works with, or null where it is none or more than one. */
    private fun instanceIn(file: File): String? {
        val text =
            WITH_OWN_TOKENS
                .foldFile(file)
                .toTokenStream()
                .toString()
                .filterNot(Char::isWhitespace)
        return instances.entries.singleOrNull { (_, type) -> type.toTokenStream().toString().filterNot(Char::isWhitespace) in text }?.key
    }

    /** Whether [e] names one of the generic functions by its module, as `fallback::block_data_order` does. */
    private fun isOwnFunction(e: Expr): Boolean {
        val segments = (e as? Expr.Path)?.takeIf { it.qself == null }?.path?.cleanIdentStrings() ?: return false
        return segments.size > 1 && segments.last() in genericFns && isOwnPath(segments.dropLast(1))
    }

    /** [file] with the calls of the generic functions that its macros wrote, which [useInstances] could not see. */
    fun nameCalls(file: File): File {
        var isUsed = false
        object : Visit() {
            override fun visitExpr(e: Expr) {
                isUsed = isUsed || isOwnFunction(e)
                super.visitExpr(e)
            }
        }.visitFile(file)
        val key = (if (isUsed) instanceIn(file) else null) ?: return file
        return object : Fold() {
            override fun foldExpr(e: Expr): Expr {
                if (!isOwnFunction(e)) return super.foldExpr(e)
                val path = (e as Expr.Path).path
                return e.copy(path = path.withLastIdent("${path.lastCleanIdent()}_$key"))
            }
        }.foldFile(file)
    }

    private fun Item.Use.emptyBraces() = ((parseItem("use {};") as Item.Use).tree as UseTree.Group).braceToken

    private fun foldUse(tree: UseTree, prefix: List<String>, key: String, needed: Set<String>): UseTree? =
        when (tree) {
            is UseTree.Path -> tree.tree?.let { foldUse(it, prefix + tree.ident.cleanIdent(), key, needed) }?.let { tree.copy(tree = it) }
            is UseTree.Group -> {
                val items = UseTreeList()
                tree.items
                    .toList()
                    .mapNotNull { foldUse(it, prefix, key, needed) }
                    .forEach { items.push(it) { Comma.default() } }
                if (items.isEmpty()) null else tree.copy(items = items)
            }
            is UseTree.Name -> {
                val name = tree.ident.cleanIdent()
                when {
                    !isOwnPath(prefix) || tree.rename != null -> tree
                    name in genericFns -> tree.copy(ident = tree.ident.renamed("${name}_$key"))
                    name in traits -> {
                        val items = UseTreeList()
                        needed.filter { it in traits.getValue(name).itemNames(key) }.forEach { items.push(UseTree.Name(tree.ident.renamed(it), null)) { Comma.default() } }
                        if (items.isEmpty()) null else UseTree.Group(((parseItem("use {a};") as Item.Use).tree as UseTree.Group).braceToken, items)
                    }
                    else -> tree
                }
            }
            else -> tree
        }

    private fun ForeignTrait.itemNames(key: String): Set<String> = (consts + fns).mapNotNullTo(hashSetOf()) { itemName(it, key) }

    /** Whether [module], as another file of the crate writes it, is this one. */
    private fun isOwnPath(module: List<String>): Boolean {
        val segments = module.dropWhile { it == "crate" || it == "super" || it == "self" }
        return segments.isNotEmpty() && path.takeLast(segments.size) == segments
    }

    companion object {
        private const val RECEIVER_NAME = "value"
        private val PRIMITIVES = setOf("u8", "u16", "u32", "u64", "u128", "usize", "i8", "i16", "i32", "i64", "i128", "isize", "f32", "f64")

        /** The traits of this kind in [file], the module at [path], or null where it has none. */
        fun of(path: List<String>, file: File): ForeignTraitModule? {
            val declared = file.items.mapNotNullTo(hashSetOf()) { it.declaredTypeName() }
            val impls =
                file.items
                    .filterIsInstance<Item.Impl>()
                    .mapNotNull { impl ->
                        impl.traitPath
                            ?.path
                            ?.singleSegment()
                            ?.cleanIdent()
                            ?.let { it to impl }
                    }.groupBy({ it.first }, { it.second })
            var traits =
                file.items
                    .filterIsInstance<Item.Trait>()
                    .filter { trait ->
                        trait.vis !is Visibility.Public && trait.generics.params.none() && trait.items.none(::hasDefault) &&
                            impls[trait.ident.cleanIdent()].orEmpty().let { of -> of.isNotEmpty() && of.all { isForeignInstance(it, declared) } }
                    }.associate { trait ->
                        val name = trait.ident.cleanIdent()
                        name to ForeignTrait(trait, impls.getValue(name).associateBy { instanceKey(it.selfType) })
                    }
            val ownTraits = file.items.filterIsInstance<Item.Trait>().mapTo(hashSetOf()) { it.ident.cleanIdent() }
            while (true) {
                val kept =
                    traits.filterValues { trait ->
                        trait.item.supertraits.traitPaths().all { bound ->
                            val name = bound.singleSegment()?.cleanIdent()
                            name !in ownTraits || traits[name]?.impls?.keys == trait.impls.keys
                        }
                    }
                if (kept.size == traits.size) break
                traits = kept
            }
            if (traits.values.none { trait -> trait.consts.isNotEmpty() || trait.fns.size > trait.methods.size }) return null
            val instances =
                traits.values
                    .first()
                    .impls
                    .mapValues { it.value.selfType }
            if (traits.values.any { it.impls.keys != instances.keys }) return null
            val module = ForeignTraitModule(path, traits, instances, emptyMap())
            val generics =
                file.items
                    .filterIsInstance<Item.Fn>()
                    .mapNotNull { fn -> with(module) { fn.sig.generics.foreignParam() }?.let { fn.sig.cleanFnName() to it } }
                    .toMap()
            return ForeignTraitModule(path, traits, instances, generics)
        }

        private fun isForeignInstance(impl: Item.Impl, declared: Set<String>): Boolean =
            impl.generics.params.none() && primitiveArgument(impl.selfType) != null && typeName(impl.selfType) !in declared

        private fun hasDefault(item: TraitItem): Boolean =
            when (item) {
                is TraitItem.Const -> item.default != null
                is TraitItem.Fn -> item.default != null
                is TraitItem.AssocType -> item.default != null
                else -> true
            }

        private fun typeName(type: SynType): String = (type as SynType.Path).path.lastIdentText().orEmpty()

        /** `u32` for `Wrapping<u32>`, and null for a type that is not a generic one with a single primitive argument. */
        private fun primitiveArgument(type: SynType): String? {
            val segment =
                (type as? SynType.Path)
                    ?.takeIf { it.qself == null }
                    ?.path
                    ?.segments
                    ?.last() ?: return null
            val argument = (segment.arguments as? PathArguments.AngleBracketed)?.args?.toList()?.singleOrNull() as? GenericArgument.TypeArg
            return (argument?.type as? SynType.Path)
                ?.path
                ?.singleSegment()
                ?.cleanIdent()
                ?.takeIf { it in PRIMITIVES }
        }

        private fun instanceKey(type: SynType): String = "${typeName(type).camelToSnake()}_${primitiveArgument(type)}"
    }
}

/** Every [ForeignTraitModule] of the crate being translated. */
internal class ForeignTraitInstances(
    sources: List<Pair<String, String>>,
    /** Those and the files that only tests have. */
    sourcesWithTests: List<Pair<String, String>> = sources,
) {
    val shapes = ShapeImplementations(sources)
    private val merged = MergedTraits(sources)
    private val held = HeldIterators(sources)
    private val passed = PassedFunctions(sourcesWithTests)

    private val modules: List<ForeignTraitModule> by lazy(LazyThreadSafetyMode.NONE) {
        sources.mapNotNull { (path, text) ->
            if ("trait " !in text || !FOREIGN_IMPL.containsMatchIn(text)) return@mapNotNull null
            val segments = path.removeSuffix(".rs").split('/')
            val module = if (segments.last() in setOf("lib", "main", "mod")) segments.dropLast(1) else segments
            val file = lexTokenStreamOrNull(normalizeRustSourceForLexing(text))?.let(SynAstFragmentParser::parseNormalizedFile)
            file?.let { ForeignTraitModule.of(module, it) }
        }
    }

    fun rewrite(file: File): File {
        ForeignTraitModule.of(emptyList(), file)?.let { return it.instantiate(file) }
        return modules.fold(shapes.rewrite(merged.rewrite(held.rewrite(passed.rewrite(file))))) { rewritten, module -> module.useInstances(rewritten) }
    }

    /** [file], whose macros are expanded, with the calls that they wrote. */
    fun rewriteExpanded(file: File): File = modules.fold(file) { rewritten, module -> module.nameCalls(rewritten) }

    private companion object {
        val FOREIGN_IMPL = Regex("""\bimpl\s+\w+\s+for\s+\w+<\w+>""")
    }
}

private fun parseItem(source: String): Item = SynAstFragmentParser.parseRawFile(lexTokenStreamOrNull(source)!!)!!.items.single()

private fun pathExpr(name: String, at: Ident): Expr.Path = Expr.Path(mutableListOf(), null, Path.from(at.renamed(name)))

private fun Ident.renamed(name: String): Ident = Ident.new(name, span())

private fun Path.withLastIdent(name: String): Path {
    val last = segments.last()
    return Path(leadingColon, segments.copy({ if (it === last) it.copy(ident = it.ident.renamed(name)) else it }, { it }))
}

private fun SynType.withoutReference(): SynType = (this as? SynType.Reference)?.elem ?: this

private fun Iterable<*>.traitPaths(): List<Path> = filterIsInstance<TypeParamBound.Trait>().map { it.path }

private fun Any?.paramName(): String? =
    when (this) {
        is GenericParam.TypeParam -> ident.cleanIdent()
        is GenericParam.ConstParam -> ident.cleanIdent()
        else -> null
    }

private fun WherePredicate.mentions(param: String): Boolean = toTokenStream().toString().let { Regex("\\b$param\\b").containsMatchIn(it) }

private fun Item.declaredTypeName(): String? =
    when (this) {
        is Item.Struct -> ident.cleanIdent()
        is Item.Enum -> ident.cleanIdent()
        is Item.Union -> ident.cleanIdent()
        is Item.ItemType -> ident.cleanIdent()
        else -> null
    }

internal fun String.camelToSnake(): String = replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), "_").lowercase()

/** Copies the tokens of what `syn` keeps unread, such as a `macro` item, which writing it as a token stream would take out of the file. */
private val WITH_OWN_TOKENS =
    object : Fold() {
        override fun foldItem(i: Item): Item = if (i is Item.Verbatim) Item.Verbatim(i.tokens.clone()) else super.foldItem(i)

        override fun foldImplItem(item: ImplItem): ImplItem = if (item is ImplItem.Verbatim) ImplItem.Verbatim(item.tokens.clone()) else super.foldImplItem(item)
    }
