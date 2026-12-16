package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericArgumentList
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PathSegment
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.token.Comma
import io.github.kotlinmania.syn.token.Gt
import io.github.kotlinmania.syn.token.Lt
import io.github.kotlinmania.syn.token.PathSep
import io.github.kotlinmania.syn.token.Underscore

/**
 * The const parameters of [generics] that no array among [types] tells: `N` of `as_chunks<T, N>(slice: &[T])`, and not
 * that of `sum<N>(values: [u32; N])`, where the array knows its length.
 */
internal fun constParametersToPass(generics: Generics, types: List<SynType>): List<String> {
    val told =
        types.mapNotNullTo(hashSetOf()) { type ->
            var plain = unwrapSynType(type)
            while (plain is SynType.Reference) plain = unwrapSynType(plain.elem)
            ((plain as? SynType.Array)?.len as? Expr.Path)?.path?.singleSegment()?.cleanIdent()
        }
    return generics.params
        .toList()
        .filterIsInstance<GenericParam.ConstParam>()
        .filter { it.default == null }
        .map { it.ident.cleanIdent() }
        .filterNot { it in told }
}

internal fun Signature.inputTypes(): List<SynType> = inputs.toList().filterIsInstance<FnArg.Typed>().map { it.patType.ty }

/**
 * Writes the const arguments that rustc infers where the crate leaves them out: `slice::as_chunks(data)` is
 * `slice::as_chunks::<_, BLOCK_LEN>(data)` where what becomes of the chunks says so.
 *
 * Kotlin has no const parameters. The length is a value there, which each call and each constructor is given.
 */
internal class ConstArguments(
    private val crate: ExpandedCrate,
) {
    private val mayHaveAny: Boolean by lazy(LazyThreadSafetyMode.NONE) { crate.sources.any { (_, text) -> CONST_PARAMETER.containsMatchIn(text) } }
    private val crates = hashMapOf<CfgTargetProfile, Crate>()

    fun rewrite(file: File): File {
        if (!mayHaveAny) return file
        val of = current()
        val module = of.moduleOf(file) ?: return file
        return of.Rewriter(module).foldFile(file)
    }

    /** The struct that the crate declares as [name], where it declares one only. */
    fun structNamed(name: String): Item.Struct? {
        if (!mayHaveAny) return null
        return current().structs[name]?.singleOrNull()
    }

    private fun current(): Crate {
        val profile = TranslationSession.cfgTargetProfile
        return crates.getOrPut(profile) { Crate(crate.files(profile)) }
    }

    private class Crate(
        private val files: List<CrateFile>,
    ) {
        private val index = CrateIndex(files)

        val structs: Map<String, List<Item.Struct>> by lazy(LazyThreadSafetyMode.NONE) {
            index.items.mapNotNull { it.item as? Item.Struct }.groupBy { it.ident.cleanIdent() }
        }

        /** The names whose mention can leave a const argument out. */
        private val names: Set<String> =
            buildSet {
                for (item in index.items) {
                    val generics =
                        when (val declared = item.item) {
                            is Item.Fn -> declared.sig.generics
                            is Item.Struct -> declared.generics
                            else -> continue
                        }
                    if (generics.hasConst()) add(item.path.last())
                }
                for (impl in index.impls) {
                    impl.item
                        .fns()
                        .filter { it.sig.generics.hasConst() }
                        .mapTo(this) { it.sig.cleanFnName() }
                }
                val aliases = index.items.mapNotNull { item -> (item.item as? Item.ItemType)?.let { item.path.last() to it.ty.toTokenStream() } }
                do {
                    val grew = addAll(aliases.filter { (_, of) -> of.hasAnyIdent(this) }.map { it.first })
                } while (grew)
            }

        private val heads: List<Pair<List<String>, Set<String>>> by lazy(LazyThreadSafetyMode.NONE) {
            buildList {
                fun visit(module: List<String>, items: List<Item>) {
                    add(module to items.mapNotNullTo(hashSetOf(), ::headOf))
                    for (item in items) {
                        if (item is Item.Mod) (item.content as? ModContent.Inline)?.let { visit(module + item.ident.cleanIdent(), it.items) }
                    }
                }
                for (file in files) visit(file.module, file.file.items)
            }
        }

        /** The module that [file] holds, or holds a part of, told by what it declares. */
        fun moduleOf(file: File): List<String>? {
            val declared = file.items.mapNotNullTo(hashSetOf(), ::headOf)
            if (declared.isEmpty()) return null
            return heads.filter { (_, all) -> all.containsAll(declared) }.minByOrNull { (_, all) -> all.size }?.first
        }

        private fun headOf(item: Item): String? =
            when (item) {
                is Item.Fn -> "fn ${item.sig.toTokenStream()}"
                is Item.Struct -> "struct ${item.ident} ${item.fields.toTokenStream()}"
                is Item.Enum -> "enum ${item.ident}"
                is Item.Trait -> "trait ${item.ident}"
                is Item.Const -> "const ${item.ident} ${item.expr.toTokenStream()}"
                is Item.Impl ->
                    "impl ${item.traitPath?.path?.toTokenStream()} for ${item.selfType.toTokenStream()} " +
                        item.items.filterIsInstance<ImplItem.Fn>().joinToString(" ") { it.sig.ident.toString() }
                else -> null
            }

        inner class Rewriter(
            private var module: List<String>,
        ) : Fold() {
            private var impl: Item.Impl? = null
            private var written = emptyList<Pair<Expr, Instantiation>>()
            private var owners = emptyList<Pair<Expr, Instantiation>>()
            private var inference: TypeInference? = null
            private val callees = mutableListOf<Expr>()

            override fun foldItemMod(item: Item.Mod): Item.Mod {
                val outer = module
                module = module + item.ident.cleanIdent()
                return super.foldItemMod(item).also { module = outer }
            }

            override fun foldItemImpl(item: Item.Impl): Item.Impl {
                val outer = impl
                impl = item
                return super.foldItemImpl(item).also { impl = outer }
            }

            override fun foldItemFn(item: Item.Fn): Item.Fn = within(item.sig, item.block) { super.foldItemFn(item) }

            override fun foldImplItemFn(item: ImplItem.Fn): ImplItem.Fn = within(item.sig, item.block) { super.foldImplItemFn(item) }

            override fun foldItemConst(item: Item.Const): Item.Const = withinValue(item.ty, item.expr) { super.foldItemConst(item) }

            override fun foldItemStatic(item: Item.Static): Item.Static = withinValue(item.ty, item.expr) { super.foldItemStatic(item) }

            private fun scopeOf(generics: Generics?): TypeScope {
                val parameters =
                    listOfNotNull(impl?.generics, generics)
                        .flatMap { it.params.toList() }
                        .mapNotNull { parameter ->
                            when (parameter) {
                                is GenericParam.ConstParam -> parameter.ident.cleanIdent().let { it to RustType.Constant(parseRustExpr(it), null) }
                                is GenericParam.TypeParam -> parameter.ident.cleanIdent().let { it to RustType.Named(it, emptyList()) }
                                else -> null
                            }
                        }.toMap()
                return TypeScope(module, parameters)
            }

            private fun <T> within(sig: Signature, block: Block, action: () -> T): T {
                if (!mayLeaveOut(block.toTokenStream())) return action()
                val bare = scopeOf(sig.generics)
                val reader = TypeInference(index, bare, RustType.Unknown())
                val scope =
                    impl?.let { TypeScope(module, bare.names, reader.typeOf(it.selfType, bare), it.associatedTypes()) } ?: bare
                val returned = extractReturnSynType(sig.output)?.let { reader.typeOf(it, scope) } ?: RustType.Named(RustType.TUPLE, emptyList())
                val found = TypeInference(index, scope, returned)
                found.body(sig.inputs.toList(), block)
                return with(found, action)
            }

            private fun <T> withinValue(type: SynType, value: Expr, action: () -> T): T {
                if (!mayLeaveOut(value.toTokenStream())) return action()
                val scope = scopeOf(null)
                val found = TypeInference(index, scope, RustType.Unknown())
                found.expr(value, found.typeOf(type, scope))
                return with(found, action)
            }

            private fun mayLeaveOut(tokens: TokenStream): Boolean =
                tokens.hasAnyIdent(if (impl?.generics?.hasConst() == true || impl?.mentionsAny() == true) names + "Self" else names)

            private fun Item.Impl.mentionsAny(): Boolean = selfType.toTokenStream().hasAnyIdent(names)

            private fun <T> with(found: TypeInference, action: () -> T): T {
                val outer = Triple(inference, written, owners)
                inference = found
                written = found.instantiations
                owners = found.ownerInstantiations
                return action().also {
                    inference = outer.first
                    written = outer.second
                    owners = outer.third
                }
            }

            override fun foldExpr(e: Expr): Expr {
                if (inference == null) return super.foldExpr(e)
                if (e is Expr.Call) callees += e.func
                val folded = super.foldExpr(e)
                val own = written.lastOrNull { it.first === e }?.second
                val owner = owners.lastOrNull { it.first === e }?.second
                return when (folded) {
                    is Expr.Path -> path(e, folded, own, owner)
                    is Expr.Struct -> own?.let { folded.copy(path = withArguments(named(folded.path), it) ?: return folded) } ?: folded
                    is Expr.MethodCall ->
                        if (own == null || folded.turbofish != null) {
                            folded
                        } else {
                            folded.copy(turbofish = argumentsOf(own) ?: return folded)
                        }
                    else -> folded
                }
            }

            private fun path(e: Expr, folded: Expr.Path, own: Instantiation?, owner: Instantiation?): Expr {
                if (owner != null) {
                    val at = folded.path.segments.size - 2
                    val withOwner =
                        folded.path.withArgumentsAt(
                            at,
                            argumentsOf(owner).takeIf {
                                folded.path.segments
                                    .first()
                                    ?.cleanIdent() != "Self"
                            },
                        )
                    return folded.copy(path = own?.let { withArguments(withOwner, it) } ?: withOwner)
                }
                if (own == null) return folded
                val isConstructor =
                    !folded.path
                        .lastIdentText()
                        .orEmpty()
                        .first()
                        .isLowerCase()
                val path = withArguments(if (isConstructor) named(folded.path) else folded.path, own) ?: return folded
                val written = folded.copy(path = path)
                if (!isConstructor || callees.any { it === e }) return written
                val source = "|value| ${written.toTokenStream()}(value)"
                return parseRustExpr(source)
            }

            /** [path], with the name of the type where it is `Self`. */
            private fun named(path: Path): Path = if (path.isIdent("Self")) (unwrapSynType(impl!!.selfType) as SynType.Path).path.bare() else path

            private fun withArguments(path: Path, of: Instantiation): Path? = argumentsOf(of)?.let { path.withArgumentsAt(path.segments.size - 1, it) }

            private fun argumentsOf(of: Instantiation): PathArguments.AngleBracketed? {
                val parameters =
                    of.generics.params
                        .toList()
                        .filter { it !is GenericParam.LifetimeParam }
                if (parameters.none { it is GenericParam.ConstParam }) return null
                val arguments = GenericArgumentList()
                for (parameter in parameters) {
                    val argument =
                        if (parameter is GenericParam.ConstParam) {
                            val value = inference!!.known(of.arguments[parameter.ident.cleanIdent()] ?: return null) as? RustType.Constant ?: return null
                            GenericArgument.ConstArg(here(value))
                        } else {
                            GenericArgument.TypeArg(SynType.Infer(Underscore.default()))
                        }
                    arguments.push(argument) { Comma.default() }
                }
                return PathArguments.AngleBracketed(PathSep.default(), Lt.default(), arguments, Gt.default())
            }

            /** [value] as this module names it. */
            private fun here(value: RustType.Constant): Expr {
                val from = value.module ?: return value.expr
                if (from == module) return value.expr
                return object : Fold() {
                    override fun foldExpr(e: Expr): Expr {
                        val path = (e as? Expr.Path)?.path?.takeIf { e.qself == null } ?: return super.foldExpr(e)
                        val segments = path.cleanIdentStrings()
                        val item = index.resolve(segments, from) ?: return super.foldExpr(e)
                        if (index.resolve(segments, module)?.path == item.path) return e
                        return parseRustExpr((listOf("crate") + item.path).joinToString("::"))
                    }
                }.foldExpr(value.expr)
            }
        }

        private fun Generics.hasConst(): Boolean = params.toList().any { it is GenericParam.ConstParam }
    }

    private companion object {
        val CONST_PARAMETER = Regex("""[<,]\s*const\s+\w+\s*:""")
    }
}

private fun Path.bare(): Path = Path(leadingColon, segments.copy({ it.copy(arguments = PathArguments.None) }, { it }))

private fun Path.withArgumentsAt(index: Int, arguments: PathArguments?): Path {
    val segment: PathSegment = segments.toList()[index]
    if (arguments == null || segment.arguments !is PathArguments.None) return this
    return Path(leadingColon, segments.copy({ if (it === segment) it.copy(arguments = arguments) else it }, { it }))
}

private fun TokenStream.hasAnyIdent(names: Set<String>): Boolean =
    clone().toList().any { tree ->
        when (tree) {
            is TokenTree.Ident -> tree.value.toString() in names
            is TokenTree.Group -> tree.value.stream().hasAnyIdent(names)
            else -> false
        }
    }
