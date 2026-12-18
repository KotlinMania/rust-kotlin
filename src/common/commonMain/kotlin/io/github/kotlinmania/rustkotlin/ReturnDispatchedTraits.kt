package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Group
import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.UseTree
import io.github.kotlinmania.syn.UseTreeList
import io.github.kotlinmania.syn.Visibility
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.token.Comma

/**
 * A crate's own `trait GetFeature<T> { fn get_feature(&self) -> Option<T>; }`, which one type implements many times:
 * the type a call is expected to give chooses the implementation, and Kotlin has no such choice.
 *
 * Each implementation is written as a method named for its type, `get_feature_aes`, and each call names the one that
 * rustc chooses. A generic implementation is written once for each type it is used with, as rustc compiles it.
 */
internal class ReturnDispatchedTrait(
    val item: Item.Trait,
) {
    val name: String = item.ident.cleanIdent()
    val method: String = (item.items.single() as TraitItem.Fn).sig.cleanFnName()
    private val parameter: String =
        (
            item.generics.params
                .toList()
                .single() as GenericParam.TypeParam
        ).ident.cleanIdent()
    private val output: SynType = extractReturnSynType((item.items.single() as TraitItem.Fn).sig.output)!!

    fun methodFor(type: TypeShape): String = "${method}_${type.key}"

    /** The type argument of a call that is expected to give [result]: `Aes` where it is `Option<Aes>`. */
    fun argumentFor(result: TypeShape?): TypeShape? = solve(output, result, setOf(parameter))[parameter]?.takeIf { it.isComplete }

    fun argumentOf(impl: Item.Impl): SynType? =
        (
            (
                impl.traitPath
                    ?.path
                    ?.segments
                    ?.last()
                    ?.takeIf { it.cleanIdent() == name }
                    ?.arguments as? PathArguments.AngleBracketed
            )?.args?.toList()?.singleOrNull() as? GenericArgument.TypeArg
        )?.type

    companion object {
        fun of(item: Item): ReturnDispatchedTrait? {
            if (item !is Item.Trait || item.vis is Visibility.Public) return null
            val parameter =
                (
                    item.generics.params
                        .toList()
                        .singleOrNull() as? GenericParam.TypeParam
                )?.ident?.cleanIdent() ?: return null
            val sig = (item.items.singleOrNull() as? TraitItem.Fn)?.takeIf { it.default == null }?.sig ?: return null
            val output = extractReturnSynType(sig.output) ?: return null
            val isInArguments =
                sig.inputs.toList().any {
                    it is FnArg.Typed &&
                        it.patType.ty
                            .toTokenStream()
                            .hasIdent(parameter)
                }
            return if (sig.hasSelfReceiver() && !isInArguments && output.toTokenStream().hasIdent(parameter)) ReturnDispatchedTrait(item) else null
        }

        /** The types that [names] stand for where [pattern] is [shape]. */
        fun solve(pattern: SynType, shape: TypeShape?, names: Set<String>): Map<String, TypeShape> =
            when (val plain = unwrapSynType(pattern)) {
                is SynType.Tuple -> {
                    val parts = (shape as? TypeShape.Tuple)?.parts.orEmpty()
                    plain.elems
                        .toList()
                        .flatMapIndexed { at, part -> solve(part, parts.getOrNull(at), names).entries }
                        .associate { it.key to it.value }
                }
                is SynType.Path -> {
                    val argument =
                        (
                            plain.path.segments
                                .last()
                                ?.arguments as? PathArguments.AngleBracketed
                        )?.args?.toList()?.singleOrNull() as? GenericArgument.TypeArg
                    when {
                        plain.path.singleSegment()?.cleanIdent() in names && shape != null -> mapOf(plain.path.lastIdentText()!! to shape)
                        plain.path.lastIdentText() == "Option" && argument != null -> solve(argument.type, (shape as? TypeShape.Optional)?.of, names)
                        else -> emptyMap()
                    }
                }
                else -> emptyMap()
            }
    }
}

/** A generated method from a [ReturnDispatchedTrait] impl, its module path, and its Kotlin receiver simple name. */
internal data class ReturnDispatchedExtension(
    val method: String,
    val module: List<String>,
    val receiverType: String?,
)

/** The [ReturnDispatchedTrait]s of the crate that [sources] holds, and what its files are without them. */
internal class ReturnDispatchedTraits(
    private val crate: ExpandedCrate,
) {
    private val mayHaveAny: Boolean by lazy(LazyThreadSafetyMode.NONE) { crate.sources.any { (_, text) -> GENERIC_TRAIT.containsMatchIn(text) } }
    private val crates = hashMapOf<CfgTargetProfile, Crate?>()

    /** [file], with its macros expanded, as it is written without the traits. */
    fun rewrite(file: File): File {
        if (!mayHaveAny) return file
        val profile = TranslationSession.cfgTargetProfile
        val of = crates.getOrPut(profile) { Crate.of(crate, profile) } ?: return file
        return of.rewrite(file)
    }

    /** The methods that the implementations are written as, each with the modules that declare it. */
    fun extensions(): Set<ReturnDispatchedExtension> = crates[TranslationSession.cfgTargetProfile]?.extensions.orEmpty()

    /** Kotlin method names generated for active [ReturnDispatchedTrait] impls. */
    fun extensionMethodKotlinNames(): Set<String> = crates[TranslationSession.cfgTargetProfile]?.extensionMethodKotlinNames.orEmpty()

    private class Crate(
        private val traits: List<ReturnDispatchedTrait>,
        private val types: CrateTypes,
        private val files: List<Pair<List<String>, File>>,
    ) {
        /** Where the crate declares each type that has an implementation of its own, for another module to name it. */
        private val typePaths = hashMapOf<String, SynType>()

        /** The types that the crate asks each trait for. */
        private val asked = traits.associateWith { linkedSetOf<TypeShape>() }

        init {
            for ((module, file) in files) {
                file.forEachImpl(module) { at, impl ->
                    for (trait in traits) {
                        val type = trait.argumentOf(impl) as? SynType.Path ?: continue
                        if (impl.generics.params
                                .toList()
                                .isNotEmpty()
                        ) {
                            continue
                        }
                        val name = type.path.lastIdentText()!!
                        typePaths.getOrPut(name) { parseRustType((listOf("crate") + at + name).joinToString("::")) }
                    }
                }
            }
            for ((module, file) in files) {
                val calls = CallRewriter(module)
                calls.foldFile(file)
            }
            for ((trait, shapes) in asked) {
                val pending = ArrayDeque(shapes)
                while (pending.isNotEmpty()) {
                    val parts = (pending.removeFirst() as? TypeShape.Tuple)?.parts.orEmpty()
                    parts.filterNotNull().filterTo(pending) { asked.getValue(trait).add(it) }
                }
            }
        }

        val extensions: Set<ReturnDispatchedExtension> by lazy(LazyThreadSafetyMode.NONE) {
            files.flatMapTo(linkedSetOf()) { (module, file) ->
                buildList {
                    file.forEachImpl(module) { _, impl ->
                        val trait = traits.firstOrNull { it.argumentOf(impl) != null } ?: return@forEachImpl
                        val receiverType = (unwrapSynType(impl.selfType) as? SynType.Path)?.path?.lastIdentText()?.let(::rustTypeIdentToKotlin)
                        for (method in methodsOf(trait, impl)) {
                            method.items.filterIsInstance<ImplItem.Fn>().mapTo(this) {
                                ReturnDispatchedExtension(it.sig.cleanFnName(), module, receiverType)
                            }
                        }
                    }
                }
            }
        }

        val extensionMethodKotlinNames: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
            extensions.mapTo(hashSetOf()) { rustFunctionIdentToKotlin(it.method) }
        }

        fun rewrite(file: File): File {
            val calls = CallRewriter(null)
            return calls.foldFile(file.copy(items = withoutTraits(file.items)))
        }

        private fun withoutTraits(items: List<Item>): List<Item> =
            items.flatMap { item ->
                when (item) {
                    is Item.Trait -> if (traits.any { it.name == item.ident.cleanIdent() }) emptyList() else listOf(item)
                    is Item.Impl -> {
                        val trait = traits.firstOrNull { it.argumentOf(item) != null }
                        if (trait == null) listOf(item) else methodsOf(trait, item)
                    }
                    is Item.Mod -> {
                        val inline = item.content as? ModContent.Inline
                        listOf(if (inline == null) item else item.copy(content = inline.copy(items = withoutTraits(inline.items))))
                    }
                    else -> listOf(item)
                }
            }

        private fun methodsOf(trait: ReturnDispatchedTrait, impl: Item.Impl): List<Item.Impl> {
            val argument = trait.argumentOf(impl)!!
            val parameters =
                impl.generics.params
                    .toList()
                    .mapNotNullTo(hashSetOf()) { (it as? GenericParam.TypeParam)?.ident?.cleanIdent() }
            if (parameters.isEmpty()) return listOfNotNull(types.shapeOf(argument, null)?.let { method(trait, impl, it, emptyMap()) })
            val isTuple = unwrapSynType(argument) is SynType.Tuple
            return asked.getValue(trait).mapNotNull { shape ->
                if (isTuple && (shape as? TypeShape.Tuple)?.parts?.size != parameters.size) return@mapNotNull null
                val given = ReturnDispatchedTrait.solve(argument, shape, parameters)
                if (given.keys != parameters) return@mapNotNull null
                method(trait, impl, shape, given.mapValues { typeOf(it.value) ?: return@mapNotNull null })
            }
        }

        private fun method(trait: ReturnDispatchedTrait, impl: Item.Impl, type: TypeShape, arguments: Map<String, SynType>): Item.Impl {
            val written =
                object : Fold() {
                    override fun foldType(t: SynType): SynType =
                        arguments[(t as? SynType.Path)?.path?.singleSegment()?.cleanIdent()]?.deepCopy() ?: super.foldType(t)
                }.foldItemImpl(impl)
            return written.copy(
                attrs = written.attrs + INSTANCE_MARKER,
                generics = if (arguments.isEmpty()) written.generics else Generics(),
                traitPath = null,
                items =
                    written.items.map { item ->
                        if (item !is ImplItem.Fn) return@map item
                        val ident = item.sig.ident.let { Ident.new(trait.methodFor(type), it.span()) }
                        item.copy(vis = trait.item.vis, sig = item.sig.copy(ident = ident))
                    },
            )
        }

        private fun typeOf(shape: TypeShape): SynType? =
            when (shape) {
                is TypeShape.Named -> typePaths[shape.name]
                is TypeShape.Tuple -> {
                    val parts = shape.parts.map { part -> part?.let(::typeOf)?.toTokenStream()?.toString() ?: return null }
                    parseRustType(parts.joinToString("") { "$it, " }.let { if (it.isEmpty()) "()" else "($it)" })
                }
                is TypeShape.Optional -> shape.of?.let(::typeOf)?.let { parseRustType("Option<${it.toTokenStream()}>") }
            }

        /** Names the implementation in each call of one of the traits' methods. */
        private inner class CallRewriter(
            private val module: List<String>?,
        ) : Fold() {
            private val named = mutableListOf<Pair<Expr.MethodCall, String>>()
            private var owner: String? = null

            private fun traitOf(e: Expr): ReturnDispatchedTrait? =
                (e as? Expr.MethodCall)?.takeIf { it.args.isEmpty() }?.let { call -> traits.firstOrNull { it.method == call.method.cleanIdent() } }

            private fun isWanted(e: Expr): Boolean = traitOf(e) != null || (e is Expr.Tuple && e.elems.toList().any(::isWanted))

            private fun nameCalls(sig: Signature, block: Block) {
                val text = block.toTokenStream()
                if (traits.none { text.hasIdent(it.method) }) return
                val returned = extractReturnSynType(sig.output)?.let { types.shapeOf(it, module) }
                ExpectedTypes(types, module, owner, returned, ::isWanted) { e, expected ->
                    traitOf(e)?.let { trait -> nameCall(trait, expected)?.let { named += (e as Expr.MethodCall) to it } }
                }.block(block, returned)
            }

            private fun nameCall(trait: ReturnDispatchedTrait, expected: TypeShape?): String? {
                val argument = trait.argumentFor(expected) ?: return null
                asked.getValue(trait) += argument
                return trait.methodFor(argument)
            }

            override fun foldItemImpl(item: Item.Impl): Item.Impl {
                val outer = owner
                owner = (unwrapSynType(item.selfType) as? SynType.Path)?.path?.lastIdentText()
                return super.foldItemImpl(item).also { owner = outer }
            }

            override fun foldItemFn(item: Item.Fn): Item.Fn {
                nameCalls(item.sig, item.block)
                return super.foldItemFn(item)
            }

            override fun foldImplItemFn(item: ImplItem.Fn): ImplItem.Fn {
                nameCalls(item.sig, item.block)
                return super.foldImplItemFn(item)
            }

            override fun foldExpr(e: Expr): Expr {
                val name = named.firstOrNull { it.first === e }?.second ?: return super.foldExpr(e)
                val call = super.foldExpr(e) as Expr.MethodCall
                return call.copy(method = Ident.new(name, call.method.span()))
            }

            override fun foldItem(i: Item): Item =
                if (i is Item.Use) {
                    val next = withoutTraitNames(i.tree)
                    if (next === i.tree) i else i.copy(tree = next ?: emptyUse())
                } else {
                    super.foldItem(i)
                }

            private fun withoutTraitNames(tree: UseTree): UseTree? =
                when (tree) {
                    is UseTree.Path -> {
                        val child = tree.tree ?: return tree
                        val next = withoutTraitNames(child) ?: return null
                        if (next === child) tree else tree.copy(tree = next)
                    }
                    is UseTree.Name -> tree.takeIf { name -> traits.none { it.name == name.ident.cleanIdent() } }
                    is UseTree.Group -> {
                        val orig = tree.items.toList()
                        val kept = orig.mapNotNull(::withoutTraitNames)
                        if (kept.size == orig.size && kept.zip(orig).all { (a, b) -> a === b }) {
                            tree
                        } else if (kept.isEmpty()) {
                            null
                        } else {
                            val items = UseTreeList()
                            kept.forEach { items.push(it) { Comma.default() } }
                            tree.copy(items = items)
                        }
                    }
                    else -> tree
                }

            override fun foldMacro(mac: Macro): Macro =
                if (traits.none { mac.tokens.hasIdent(it.method) }) mac else mac.copy(tokens = nameCallsWithin(mac.path.lastIdentText(), mac.tokens))

            /** `matches!(cpu.get_feature(), Some(Sse2 { .. }))`: the pattern says which implementation is called. */
            private fun nameCallsWithin(macro: String?, tokens: TokenStream): TokenStream {
                val trees = tokens.clone().toList()
                if (macro == "matches") {
                    val comma = trees.indexOfFirst { (it as? TokenTree.Punct)?.value?.asChar() == ',' }
                    val value = TokenStream.fromTokenTrees(trees.take(comma))
                    val trait = traits.firstOrNull { value.hasIdent(it.method) } ?: return tokens
                    val match = "fn f() { match ($value) { ${TokenStream.fromTokenTrees(trees.drop(comma + 1))} => {} } }"
                    val fn = SynAstFragmentParser.parseRawFile(lexTokenStreamOrNull(match)!!)?.items?.single() as? Item.Fn ?: return tokens
                    var name: String? = null
                    ExpectedTypes(types, module, owner, null, { true }) { e, expected ->
                        if (traitOf(e) != null) name = nameCall(trait, expected)
                    }.block(fn.block, null)
                    return name?.let { tokens.withIdent(trait.method, it) } ?: tokens
                }
                return TokenStream.fromTokenTrees(
                    trees.mapIndexed { at, tree ->
                        if (tree !is TokenTree.Group) return@mapIndexed tree
                        val called = (trees.getOrNull(at - 2) as? TokenTree.Ident)?.value?.toString()
                        val inner = nameCallsWithin(called, tree.value.stream())
                        TokenTree.Group(Group(tree.value.delimiter(), inner).also { it.setSpan(tree.value.span()) })
                    },
                )
            }
        }

        companion object {
            fun of(crate: ExpandedCrate, profile: CfgTargetProfile): Crate? {
                val traits =
                    crate.sources.filter { (_, text) -> GENERIC_TRAIT.containsMatchIn(text) }.flatMap { (_, text) ->
                        recognizeRustOrNull(text)
                            ?.file
                            ?.items
                            ?.mapNotNull(ReturnDispatchedTrait::of)
                            .orEmpty()
                    }
                if (traits.isEmpty()) return null
                val types = CrateTypes()
                val files = crate.files(profile).map { it.module to it.file }
                for ((module, file) in files) types.add(module, file.items)
                val implementing = hashMapOf<String, Int>()
                for ((module, file) in files) {
                    file.forEachImpl(module) { _, impl ->
                        traits.firstOrNull { it.argumentOf(impl) != null }?.let { implementing[it.name] = (implementing[it.name] ?: 0) + 1 }
                    }
                }
                val dispatched = traits.filter { (implementing[it.name] ?: 0) > 1 }
                return if (dispatched.isEmpty()) null else Crate(dispatched, types, files)
            }
        }
    }

    private companion object {
        val GENERIC_TRAIT = Regex("""\btrait\s+\w+\s*<\s*\w+\s*>""")
    }
}

private fun File.forEachImpl(module: List<String>, action: (List<String>, Item.Impl) -> Unit) {
    fun visit(at: List<String>, items: List<Item>) {
        for (item in items) {
            if (item is Item.Impl) action(at, item)
            if (item is Item.Mod) (item.content as? ModContent.Inline)?.let { visit(at + item.ident.cleanIdent(), it.items) }
        }
    }
    visit(module, items)
}

private const val INSTANCE_MARKER_NAME = "__km_return_dispatched"

private val INSTANCE_MARKER: Attribute by lazy {
    (SynAstFragmentParser.parseRawFile(lexTokenStreamOrNull("#[$INSTANCE_MARKER_NAME] struct S;")!!)!!.items.single() as Item.Struct).attrs.single()
}

/** Whether this is an implementation written as a method of its own, which is an extension function wherever it stands. */
internal fun Item.Impl.isReturnDispatchedInstance(): Boolean = attrs.any { it.path().isIdent(INSTANCE_MARKER_NAME) }

private fun emptyUse(): UseTree = (SynAstFragmentParser.parseRawFile(lexTokenStreamOrNull("use {};")!!)!!.items.single() as Item.Use).tree

private fun parseRustType(source: String): SynType =
    (SynAstFragmentParser.parseRawFile(lexTokenStreamOrNull("type T = $source;")!!)!!.items.single() as Item.ItemType).ty

private fun TokenStream.hasIdent(name: String): Boolean =
    clone().toList().any { tree ->
        when (tree) {
            is TokenTree.Ident -> tree.value.toString() == name
            is TokenTree.Group -> tree.value.stream().hasIdent(name)
            else -> false
        }
    }

private fun TokenStream.withIdent(name: String, other: String): TokenStream =
    TokenStream.fromTokenTrees(
        clone().toList().map { tree ->
            when (tree) {
                is TokenTree.Ident -> if (tree.value.toString() == name) TokenTree.Ident(Ident.new(other, tree.value.span())) else tree
                is TokenTree.Group -> TokenTree.Group(Group(tree.value.delimiter(), tree.value.stream().withIdent(name, other)).also { it.setSpan(tree.value.span()) })
                else -> tree
            }
        },
    )
