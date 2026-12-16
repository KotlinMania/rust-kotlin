package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.quote.ToTokens
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericArgumentList
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PathSegment
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.token.Comma

/**
 * The structs of a crate that hold an adapter of the standard library over an iterator of their caller's choosing:
 * `struct Stripped<I: Iterator> { inner: Peekable<I> }`.
 *
 * Rust gives every iterator and every closure a type of its own, so such a struct has them among its parameters. Kotlin
 * has one interface for all iterators, and what is left of those parameters is the type of what the iterator gives. The
 * struct is written in Rust with that parameter only, and holds a `Box<dyn Iterator>`, or for a `Peekable` the sequence
 * of what is still to come. The functions that make one have the parameters that they need themselves.
 */
internal class HeldIterators(
    private val sources: List<Pair<String, String>>,
) {
    /** A struct with the type and const [parameters], of which the adapter alone has the [erased] ones. */
    private class Holder(
        val parameters: List<String>,
        val erased: Set<String>,
        val iterator: String,
        /** What the adapter gives, or null where that is what its iterator gives. */
        val mapped: SynType?,
        val field: String,
    ) {
        /** What the struct holds instead of the adapter, for an iterator that gives [item]. */
        fun heldType(item: String): String = if (mapped == null) "std::vec::IntoIter<$item>" else "Box<dyn Iterator<Item = $item>>"
    }

    private val holders: Map<String, Holder> by lazy(LazyThreadSafetyMode.NONE) {
        holdersOf(
            sources.mapNotNull { (_, text) ->
                if (!ADAPTER.containsMatchIn(text)) return@mapNotNull null
                lexTokenStreamOrNull(normalizeRustSourceForLexing(text))?.let(SynAstFragmentParser::parseNormalizedFile)
            },
        )
    }

    fun rewrite(file: File): File {
        val known = if (sources.isEmpty()) holdersOf(listOf(file)) else holders
        return if (known.isEmpty()) file else Rewriter(known).foldFile(file)
    }

    private fun holdersOf(files: List<File>): Map<String, Holder> {
        val structs = files.flatMap { it.items.withInlineModules() }.filterIsInstance<Item.Struct>().groupBy { it.ident.cleanIdent() }
        if (structs.keys.any(ADAPTERS::contains)) return emptyMap()
        return structs
            .mapNotNull { (name, declared) -> declared.singleOrNull()?.let(::holderOf)?.let { name to it } }
            .toMap()
    }

    private fun List<Item>.withInlineModules(): List<Item> =
        flatMap { item -> listOf(item) + ((item as? Item.Mod)?.content as? ModContent.Inline)?.items.orEmpty().withInlineModules() }

    private fun holderOf(struct: Item.Struct): Holder? {
        val fields = (struct.fields as? Fields.Named)?.fields?.named?.toList() ?: return null
        val parameters = struct.generics.parameterNames()
        val field = fields.singleOrNull { (it.ty as? SynType.Path)?.path?.lastCleanIdent() in ADAPTERS } ?: return null
        val adapter = (field.ty as SynType.Path).path
        val arguments = adapter.lastAngleTypeArgs()
        val iterator = arguments.firstOrNull()?.parameterName()?.takeIf { it in parameters } ?: return null
        if (struct.generics.boundsOf(iterator).any { it.lastCleanIdent() !in ITERATOR_BOUNDS }) return null
        val mapped = if (adapter.lastCleanIdent() == "FlatMap") arguments.getOrNull(1)?.elementType() ?: return null else null
        val kept = fields.filter { it !== field }.map { it.ty } + listOfNotNull(mapped)
        val erased = parameters.filter { name -> field.ty.mentions(name) && kept.none { it.mentions(name) } }.toSet()
        if (iterator !in erased || (mapped == null && ITEM in parameters)) return null
        return Holder(parameters, erased, iterator, mapped, field.ident!!.cleanIdent())
    }

    /** What an array or a vector of this type has. */
    private fun SynType.elementType(): SynType? =
        when (this) {
            is SynType.Array -> elem
            is SynType.Path -> if (path.lastCleanIdent() == "Vec") path.lastAngleTypeArgs().firstOrNull() else null
            else -> null
        }

    private class Rewriter(
        private val holders: Map<String, Holder>,
    ) : Fold() {
        /** The parameters of the items around the one that is rewritten, the innermost last. */
        private val scopes = mutableListOf<Generics>()

        private fun <T> within(generics: Generics, action: () -> T): T {
            scopes += generics
            return action().also { scopes.removeLast() }
        }

        override fun foldItemFn(item: Item.Fn): Item.Fn = within(item.sig.generics) { super.foldItemFn(item) }

        override fun foldImplItemFn(item: ImplItem.Fn): ImplItem.Fn = within(item.sig.generics) { super.foldImplItemFn(item) }

        override fun foldItemStruct(item: Item.Struct): Item.Struct {
            val holder = holders[item.ident.cleanIdent()] ?: return within(item.generics) { super.foldItemStruct(item) }
            val given = holder.mapped?.text() ?: ITEM
            val declared =
                item.generics.params
                    .toList()
                    .mapNotNull { it.keptIn(holder.erased) ?: if (it.isNamed(holder.iterator) && holder.mapped == null) ITEM else null }
            val fields = item.fields as Fields.Named
            val held = fields.fields.named.copy({ if (it.ident?.cleanIdent() == holder.field) it.copy(ty = typeOf(holder.heldType(given))) else it }, { it })
            return item.copy(
                generics = genericsOf(declared, item.generics.keptPredicates(holder.erased)),
                fields = fields.copy(fields = fields.fields.copy(named = held)),
            )
        }

        override fun foldItemImpl(item: Item.Impl): Item.Impl =
            within(item.generics) {
                val path = (item.selfType as? SynType.Path)?.path
                val holder = path?.lastCleanIdent()?.let(holders::get)
                val arguments = path?.parameterArguments().orEmpty()
                if (holder == null || arguments.size != holder.parameters.size) {
                    super.foldItemImpl(item)
                } else {
                    val folded = item.copy(items = item.items.mapTo(mutableListOf(), ::foldImplItem))
                    implOf(folded, holder, holder.parameters.zip(arguments).toMap())
                }
            }

        private fun implOf(
            impl: Item.Impl,
            holder: Holder,
            arguments: Map<String, GenericArgument>,
        ): Item.Impl {
            val erased = holder.erased.mapNotNullTo(linkedSetOf()) { (arguments[it] as? GenericArgument.TypeArg)?.type?.parameterName() ?: arguments[it]?.constName() }
            erased.retainAll(impl.generics.parameterNames().toSet())
            val iterator = (arguments.getValue(holder.iterator) as GenericArgument.TypeArg).type
            val parameter = iterator.parameterName()?.takeIf(erased::contains)
            val bound = itemOf(iterator)
            val isNamed = parameter != null && holder.mapped == null && bound.text() == "$parameter :: $ITEM"
            val given =
                if (holder.mapped != null) {
                    null
                } else if (isNamed) {
                    ITEM
                } else {
                    bound.text()
                }
            val declared =
                impl.generics.params
                    .toList()
                    .mapNotNull { it.keptIn(erased) } + listOfNotNull(ITEM.takeIf { isNamed })
            val self = (impl.selfType as SynType.Path).path
            val kept = holder.parameters.mapNotNull { name -> if (name == holder.iterator) given else arguments.getValue(name).text().takeIf { name !in holder.erased } }
            val projected = if (parameter != null && given != null) mapOf(parameter to given) else emptyMap()
            val items =
                impl.items.map { item ->
                    when (item) {
                        is ImplItem.Fn -> maker(item, impl.generics, erased, parameter, projected, holder, given)
                        is ImplItem.AssocType -> item.copy(ty = Projections(projected).foldType(item.ty))
                        else -> item
                    }
                }
            return impl.copy(
                generics = genericsOf(declared, impl.generics.keptPredicates(erased)),
                selfType = SynType.Path(null, self.withArguments(kept), mutableListOf()),
                items = items,
            )
        }

        /** The function [fn] with the parameters that the struct has no more and that it uses, and what it makes as the field has it. */
        private fun maker(
            fn: ImplItem.Fn,
            around: Generics,
            erased: Set<String>,
            iterator: String?,
            projected: Map<String, String>,
            holder: Holder,
            given: String?,
        ): ImplItem.Fn {
            val used = linkedSetOf<String>()
            var texts = listOf(fn.sig.text(), fn.block.text())
            while (true) {
                val more = erased.filter { name -> name !in used && texts.any { it.mentionsName(name) } }
                if (more.isEmpty()) break
                used += more
                texts = more.flatMap { name -> around.boundsOf(name).map { it.text() } }
            }
            val ascribed = Ascribed(holder.field, holder.heldType(given ?: holder.mapped!!.text())).foldBlock(fn.block)
            if (used.isEmpty()) return fn.copy(sig = Projections(projected).foldSignature(fn.sig), block = Projections(projected).foldBlock(ascribed))
            val own = iterator?.takeIf { it in used && itemOf(typeOf(it)).text() == "$it :: $ITEM" }
            val item = own?.let { projected[it] ?: "$it$ITEM" }
            val names = projected + listOfNotNull(own?.let { it to item!! })
            val parameters =
                fn.sig.generics.params
                    .toList()
                    .map { it.text() } +
                    used.map { name ->
                        around.params
                            .toList()
                            .first { it.isNamed(name) }
                            .withoutBounds()
                    } +
                    listOfNotNull(item?.takeIf { holder.mapped != null })
            val bounds =
                used.mapNotNull { name ->
                    val all = around.boundsOf(name).map { path -> if (name == own && path.lastCleanIdent() in ITERATOR_TRAITS) "${path.text()}<$ITEM = $item>" else path.text() }
                    if (all.isEmpty()) null else "$name: ${all.joinToString(" + ")}"
                }
            val generics = genericsOf(parameters, fn.sig.generics.keptPredicates(emptySet()) + bounds)
            val written = Projections(names)
            return fn.copy(sig = written.foldSignature(fn.sig.copy(generics = generics)), block = written.foldBlock(ascribed))
        }

        override fun foldPathSegment(segment: PathSegment): PathSegment {
            val folded = super.foldPathSegment(segment)
            val holder = holders[segment.cleanIdent()] ?: return folded
            val arguments = folded.parameterArguments()
            if (arguments.size != holder.parameters.size) return folded
            val kept =
                holder.parameters.zip(arguments).mapNotNull { (name, argument) ->
                    when {
                        name == holder.iterator && holder.mapped == null -> (argument as? GenericArgument.TypeArg)?.let { itemOf(it.type).text() }
                        name in holder.erased -> null
                        else -> argument.text()
                    }
                }
            return folded.withArguments(kept)
        }

        /** What an iterator of the [type] gives. */
        private fun itemOf(type: SynType): SynType {
            val bounds = type.parameterName()?.let { name -> scopes.flatMap { it.boundsOf(name) } } ?: (type as? SynType.ImplTrait)?.bounds?.toList()?.mapNotNull { (it as? TypeParamBound.Trait)?.path }
            bounds.orEmpty().firstNotNullOfOrNull { it.boundItem() }?.let { return it }
            val path = (type as? SynType.Path)?.path
            return when (path?.lastCleanIdent()) {
                "Chars" -> typeOf("char")
                "Bytes" -> typeOf("u8")
                "IntoIter" -> path.lastAngleTypeArgs().firstOrNull()
                "Iter" -> path.lastAngleTypeArgs().firstOrNull()?.let { typeOf("&${it.text()}") }
                else -> null
            } ?: typeOf("${type.text()}::$ITEM")
        }

        private fun Path.boundItem(): SynType? =
            (segments.last()?.arguments as? PathArguments.AngleBracketed)
                ?.args
                ?.toList()
                ?.firstNotNullOfOrNull { (it as? GenericArgument.AssocTypeArg)?.assoc?.takeIf { assoc -> assoc.ident.cleanIdent() == ITEM }?.ty }
    }

    /** Writes the types in [given] for the `Item` of the iterator parameters that they are of. */
    private class Projections(
        private val given: Map<String, String>,
    ) : Fold() {
        override fun foldType(t: SynType): SynType {
            val names = (t as? SynType.Path)?.takeIf { it.qself == null }?.path?.cleanIdentStrings()
            return if (names?.size == 2 && names[1] == ITEM && names[0] in given) typeOf(given.getValue(names[0])) else super.foldType(t)
        }
    }

    /** Writes the [type] on the variables that a struct expression takes for its [field]. */
    private class Ascribed(
        private val field: String,
        private val type: String,
    ) : Fold() {
        override fun foldBlock(block: Block): Block {
            val folded = super.foldBlock(block)
            val names = hashSetOf<String>()
            object : Fold() {
                override fun foldExpr(e: Expr): Expr {
                    if (e is Expr.Struct) {
                        e.fields
                            .toList()
                            .filter { it.member.text() == field }
                            .mapNotNullTo(names) { (it.expr as? Expr.Path)?.path?.singleSegment()?.cleanIdent() }
                    }
                    return super.foldExpr(e)
                }
            }.foldBlock(folded)
            val last = folded.stmts.toList().lastOrNull { it is Stmt.Local && (it.pat as? Pat.Ident)?.ident?.cleanIdent() in names } as? Stmt.Local ?: return folded
            val statements = folded.stmts.toList().map { if (it === last) last.copy(pat = patternOf("${last.pat.text()}: $type")) else it }
            return folded.copy(stmts = statements)
        }
    }

    private companion object {
        const val ITEM = "Item"
        val ADAPTERS = setOf("Peekable", "FlatMap")
        val ADAPTER = Regex("""\b(Peekable|FlatMap)\s*<""")
        val ITERATOR_TRAITS = setOf("Iterator", "ExactSizeIterator", "DoubleEndedIterator", "FusedIterator")
        val ITERATOR_BOUNDS = ITERATOR_TRAITS + "Clone"

        fun ToTokens.text(): String = toTokenStream().toString()

        fun String.mentionsName(name: String): Boolean = Regex("""\b$name\b""").containsMatchIn(this)

        fun SynType.mentions(name: String): Boolean = text().mentionsName(name)

        fun SynType.parameterName(): String? =
            (this as? SynType.Path)
                ?.takeIf { it.qself == null }
                ?.path
                ?.singleSegment()
                ?.takeIf { it.arguments is PathArguments.None }
                ?.cleanIdent()

        fun GenericArgument.constName(): String? = ((this as? GenericArgument.ConstArg)?.expr as? Expr.Path)?.path?.singleSegment()?.cleanIdent()

        fun typeOf(source: String): SynType = parseRustTypeOrNull(source)!!

        fun itemOfSource(source: String): Item = SynAstFragmentParser.parseRawFile(lexTokenStreamOrNull(source)!!)!!.items.single()

        fun patternOf(source: String): Pat =
            (
                (itemOfSource("fn f() { let $source; }") as Item.Fn)
                    .block.stmts
                    .toList()
                    .single() as Stmt.Local
            ).pat

        fun genericsOf(parameters: List<String>, predicates: List<String>): Generics {
            val where = if (predicates.isEmpty()) "" else " where ${predicates.joinToString(", ")}"
            return (itemOfSource("fn f<${parameters.joinToString(", ")}>()$where {}") as Item.Fn).sig.generics
        }

        fun GenericParam.name(): String? = (this as? GenericParam.TypeParam)?.ident?.cleanIdent() ?: (this as? GenericParam.ConstParam)?.ident?.cleanIdent()

        fun GenericParam.isNamed(name: String): Boolean = name() == name

        fun GenericParam.keptIn(erased: Set<String>): String? = if (name() in erased) null else text()

        fun GenericParam.withoutBounds(): String = if (this is GenericParam.TypeParam) ident.toString() else text()

        fun Generics.keptPredicates(erased: Set<String>): List<String> =
            wherePredicatesList().map { it.text() }.filter { text -> erased.none { text.mentionsName(it) } }

        fun PathSegment.parameterArguments(): List<GenericArgument> =
            (arguments as? PathArguments.AngleBracketed)
                ?.args
                ?.toList()
                .orEmpty()
                .filter { it !is GenericArgument.LifetimeArg }

        fun Path.parameterArguments(): List<GenericArgument> = segments.last()?.parameterArguments().orEmpty()

        fun Path.withArguments(kept: List<String>): Path {
            val last = segments.last()
            return Path(leadingColon, segments.copy({ if (it === last) it.withArguments(kept) else it }, { it }))
        }

        /** This segment with its lifetimes and then the arguments [kept]. */
        fun PathSegment.withArguments(kept: List<String>): PathSegment {
            val written = arguments as PathArguments.AngleBracketed
            val all = written.args.toList().filterIsInstance<GenericArgument.LifetimeArg>() + kept.map { GenericArgument.TypeArg(typeOf(it)) }
            val arguments = GenericArgumentList()
            all.forEach { argument -> arguments.push(argument) { Comma.default() } }
            return copy(arguments = if (all.isEmpty()) PathArguments.None else written.copy(args = arguments))
        }
    }
}
