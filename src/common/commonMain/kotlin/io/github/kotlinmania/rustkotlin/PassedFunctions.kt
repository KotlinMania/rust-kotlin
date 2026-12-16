package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.quote.ToTokens
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.ExprList
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.token.Comma

/**
 * The functions of a crate that call a trait's functions where Kotlin has nothing to find them by: each such function
 * takes them as arguments, and its callers, which know the types, give them.
 *
 * - `fn check<E>(point: &Point<E>) where Elem<R>: Convert<E>` calls the `convert` that its caller's `E` decides, and Kotlin
 *   has no `E` when the program runs.
 * - `fn check(mut it: impl ExactSizeIterator)` that calls `it.next()` takes the iterator's elements one by one. An iterator
 *   that knows its length is a collection in Kotlin, which has no `next`, and the iterators of the crate have their own.
 */
internal class PassedFunctions(
    private val sources: List<Pair<String, String>>,
) {
    /** A function that is passed: the parameter's [name] and [type], and the [closure] that a caller gives for it. */
    private class Passed(
        val name: String,
        val type: String,
        val closure: String,
        val isMutating: Boolean = false,
    )

    /** What a function takes: the functions of its parameter at [iterator], or else those that [predicate] asked for. */
    private class Taker(
        val passed: List<Passed>,
        val iterator: Int? = null,
        val predicate: String? = null,
    ) {
        val names = passed.mapTo(hashSetOf()) { it.name }
    }

    private val ofIterators: Map<String, Taker> by lazy(LazyThreadSafetyMode.NONE) {
        val texts = sources.map { it.second }
        val files =
            texts.filter { "ExactSizeIterator" in it && NEXT.containsMatchIn(it) }.mapNotNull { text ->
                lexTokenStreamOrNull(normalizeRustSourceForLexing(text))?.let(SynAstFragmentParser::parseNormalizedFile)
            }
        takersOfIterators(files).filterKeys { name -> texts.sumOf { Regex("""\bfn\s+$name\b""").findAll(it).count() } == 1 }
    }

    fun rewrite(file: File): File {
        val takers = (if (sources.isEmpty()) takersOfIterators(listOf(file)) else ofIterators) + takersOfConversions(file)
        return if (takers.isEmpty()) file else Rewriter(takers).foldFile(file)
    }

    private fun takersOfIterators(files: List<File>): Map<String, Taker> {
        val candidates =
            files
                .flatMap { file -> modulesOf(file.items).flatten().filterIsInstance<Item.Fn>() }
                .filter { iteratorOf(it.sig) != null }
                .groupBy { it.sig.cleanFnName() }
                .mapNotNull { (name, declared) -> declared.singleOrNull()?.let { name to it } }
                .toMap()
        val asked = candidates.mapValues { (_, function) -> askedOf(function.block.toTokenStream().toList(), iteratorName(function.sig)) }.toMutableMap()
        do {
            val before = asked.toMap()
            for ((name, function) in candidates) {
                val own = iteratorName(function.sig)
                val calls = callsIn(function.block).filter { (callee, arguments) -> candidates[callee]?.let { arguments.getOrNull(iteratorOf(it.sig)!!)?.mentions(own) } == true }
                asked[name] = calls.fold(asked.getValue(name)) { all, (callee, _) -> all + asked.getValue(callee) }
            }
        } while (asked != before)
        return candidates.filterKeys { "next" in asked.getValue(it) }.mapValues { (name, function) -> takerOf(function.sig, asked.getValue(name)) }
    }

    private fun takerOf(sig: Signature, asked: Set<String>): Taker {
        val at = iteratorOf(sig)!!
        val bounds = boundsAt(sig, at)
        val item = bounds.firstNotNullOf(::itemOf)
        val self = typeParameterAt(sig, at) ?: freeName(sig)
        val passed =
            listOf(
                Passed("next", "impl Fn(&mut $self) -> Option<$item>", "|it| it.next()", isMutating = true),
                Passed("size_hint", "impl Fn(&$self) -> (usize, Option<usize>)", "|it| it.size_hint()"),
                Passed("clone", "impl Fn(&$self) -> $self", "|it| it.clone()"),
            )
        return Taker(passed.filter { it.name in asked }, iterator = at)
    }

    /** The functions of [file] that ask of a type that is not a parameter of theirs what a parameter decides. */
    private fun takersOfConversions(file: File): Map<String, Taker> {
        val declared = hashMapOf<String, Int>()
        object : Visit() {
            override fun visitItemFn(i: Item.Fn) {
                declared[i.sig.cleanFnName()] = (declared[i.sig.cleanFnName()] ?: 0) + 1
                super.visitItemFn(i)
            }
        }.visitFile(file)
        return modulesOf(file.items)
            .flatMap { items ->
                val traits = items.filterIsInstance<Item.Trait>().associateBy { it.ident.cleanIdent() }
                items.filterIsInstance<Item.Fn>().mapNotNull { function ->
                    val name = function.sig.cleanFnName()
                    if (declared[name] != 1) return@mapNotNull null
                    function.sig.generics
                        .wherePredicatesList()
                        .firstNotNullOfOrNull { conversionOf(it, function.sig.generics, traits) }
                        ?.let { name to it }
                }
            }.toMap()
    }

    private fun conversionOf(predicate: WherePredicate, generics: Generics, traits: Map<String, Item.Trait>): Taker? {
        val asking = predicate as? WherePredicate.TypePredicate ?: return null
        val type = asking.boundedTy as? SynType.Path ?: return null
        val bound = (asking.bounds.toList().singleOrNull() as? TypeParamBound.Trait)?.path ?: return null
        val parameters = generics.parameterNames()
        if (type.path.singleSegment()?.cleanIdent() in parameters || parameters.none { bound.mentions(it) }) return null
        val trait = traits[bound.singleSegment()?.cleanIdent()] ?: return null
        val arguments = (bound.segments.last()?.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
        if (arguments.size != trait.generics.params.size || arguments.any { it !is GenericArgument.TypeArg }) return null
        val given =
            trait.generics
                .parameterNames()
                .zip(arguments.map { it.text() })
                .toMap() + ("Self" to type.text())
        val functions = trait.items.map { (it as? TraitItem.Fn)?.sig?.let { sig -> passedFor(sig, given) } ?: return null }
        return Taker(functions, predicate = predicate.text())
    }

    private fun passedFor(sig: Signature, given: Map<String, String>): Passed? {
        val receiver = sig.inputs.toList().firstOrNull() as? FnArg.Receiver ?: return null
        if (!sig.generics.params.isEmpty()) return null
        val others =
            sig.inputs
                .toList()
                .drop(1)
                .map { it as? FnArg.Typed ?: return null }

        fun told(type: SynType): String? =
            given.entries.fold(type.text()) { text, (name, argument) -> text.replace(Regex("""\b$name\b""")) { argument } }.takeIf { "Self ::" !in type.text() }
        val lent = receiver.text()
        val self =
            when {
                !lent.startsWith("&") -> ""
                "mut" in lent -> "&mut "
                else -> "&"
            }
        val types = listOf(self + given.getValue("Self")) + others.map { told(it.patType.ty) ?: return null }
        val result = (sig.output as? ReturnType.TypeReturn)?.let { " -> " + (told(it.ty) ?: return null) }.orEmpty()
        val names =
            others.mapIndexed { at, argument ->
                (argument.patType.pat as? Pat.Ident)
                    ?.ident
                    ?.cleanIdent()
                    ?.trimStart('_')
                    ?.takeIf { it.isNotEmpty() && it != "value" } ?: "argument$at"
            }
        val name = sig.cleanFnName()
        return Passed(name, "impl Fn(${types.joinToString(", ")})$result", "|${(listOf("value") + names).joinToString(", ")}| value.$name(${names.joinToString(", ")})")
    }

    private class Rewriter(
        private val takers: Map<String, Taker>,
    ) : Fold() {
        private var around: Taker? = null
        private var iterator: String? = null

        override fun foldItemFn(item: Item.Fn): Item.Fn {
            val outside = around to iterator
            val taker = takers[item.sig.cleanFnName()]
            around = taker
            iterator = taker?.iterator?.let { iteratorName(item.sig) }
            return try {
                if (taker == null) {
                    super.foldItemFn(item)
                } else {
                    val own = iterator
                    val block = if (own == null) item.block else blockOf(callingPassed(item.block.toTokenStream().toList(), own, taker))
                    item.copy(sig = taking(item.sig, taker), block = foldBlock(block))
                }
            } finally {
                around = outside.first
                iterator = outside.second
            }
        }

        override fun foldExpr(e: Expr): Expr {
            val folded = super.foldExpr(e)
            val own = around
            if (folded is Expr.MethodCall && own?.predicate != null && folded.method.cleanIdent() in own.names) {
                return Expr.Call(folded.attrs, parseRustExpr(folded.method.toString()), folded.parenToken, argumentsOf(listOf(folded.receiver) + folded.args.toList()))
            }
            val taker = (folded as? Expr.Call)?.let { (it.func as? Expr.Path)?.path?.lastCleanIdent() }?.let(takers::get) ?: return folded
            val isOwn =
                own != null && (
                    taker.iterator == null || iterator?.let { name ->
                        folded.args
                            .toList()
                            .getOrNull(taker.iterator)
                            ?.mentions(name)
                    } == true
                )
            val given = taker.passed.map { parseRustExpr(if (isOwn && it.name in own.names) it.name else it.closure) }
            return folded.copy(args = argumentsOf(folded.args.toList() + given))
        }
    }

    private companion object {
        val NEXT = Regex("""\.\s*next\s*\(\s*\)""")

        fun ToTokens.text(): String = toTokenStream().toString()

        fun ToTokens.mentions(name: String): Boolean = Regex("""\b$name\b""").containsMatchIn(text())

        fun modulesOf(items: List<Item>): List<List<Item>> =
            listOf(items) + items.flatMap { item -> ((item as? Item.Mod)?.content as? ModContent.Inline)?.let { modulesOf(it.items) }.orEmpty() }

        fun typesOf(sig: Signature): List<SynType?> = sig.inputs.toList().map { (it as? FnArg.Typed)?.patType?.ty }

        fun typeParameterAt(sig: Signature, at: Int): String? =
            (typesOf(sig)[at] as? SynType.Path)
                ?.path
                ?.singleSegment()
                ?.cleanIdent()
                ?.takeIf { it in sig.generics.parameterNames() }

        fun boundsAt(sig: Signature, at: Int): List<io.github.kotlinmania.syn.Path> =
            (typesOf(sig)[at] as? SynType.ImplTrait)
                ?.bounds
                ?.toList()
                ?.filterIsInstance<TypeParamBound.Trait>()
                ?.map { it.path }
                ?: typeParameterAt(sig, at)?.let(sig.generics::boundsOf).orEmpty()

        /** What an `ExactSizeIterator<Item = T>` gives. */
        fun itemOf(bound: io.github.kotlinmania.syn.Path): String? {
            if (bound.lastCleanIdent() != "ExactSizeIterator") return null
            val arguments = (bound.segments.last()?.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
            return arguments
                .filterIsInstance<GenericArgument.AssocTypeArg>()
                .singleOrNull()
                ?.assoc
                ?.ty
                ?.text()
        }

        /** The one parameter that is an iterator of the caller's choosing that knows its length. */
        fun iteratorOf(sig: Signature): Int? =
            sig.inputs
                .toList()
                .indices
                .singleOrNull { at -> boundsAt(sig, at).any { itemOf(it) != null } }
                ?.takeIf { iteratorNameAt(sig, it) != null }

        fun iteratorNameAt(sig: Signature, at: Int): String? = ((sig.inputs.toList()[at] as? FnArg.Typed)?.patType?.pat as? Pat.Ident)?.ident?.cleanIdent()

        fun iteratorName(sig: Signature): String = iteratorNameAt(sig, iteratorOf(sig)!!)!!

        fun freeName(sig: Signature): String = listOf("I", "Iter").first { it !in sig.generics.parameterNames() }

        fun callsIn(block: Block): List<Pair<String, List<Expr>>> =
            buildList {
                object : Visit() {
                    override fun visitExprCall(e: Expr.Call) {
                        (e.func as? Expr.Path)?.path?.lastCleanIdent()?.let { add(it to e.args.toList()) }
                        super.visitExprCall(e)
                    }
                }.visitBlock(block)
            }

        /** The functions without arguments that [trees] call on [iterator]. */
        fun askedOf(trees: List<TokenTree>, iterator: String): Set<String> =
            trees.indices.mapNotNullTo(hashSetOf()) { calledAt(trees, it, iterator) } +
                trees.filterIsInstance<TokenTree.Group>().flatMap { askedOf(it.value.stream().toList(), iterator) }

        fun calledAt(trees: List<TokenTree>, at: Int, iterator: String): String? {
            fun punctuation(index: Int): Char? = (trees.getOrNull(index) as? TokenTree.Punct)?.value?.asChar()
            if ((trees[at] as? TokenTree.Ident)?.value?.cleanIdent() != iterator || punctuation(at - 1) == '.' || punctuation(at + 1) != '.') return null
            val arguments = (trees.getOrNull(at + 3) as? TokenTree.Group)?.value ?: return null
            if (arguments.delimiter() != Delimiter.Parenthesis || !arguments.stream().isEmpty()) return null
            return (trees[at + 2] as? TokenTree.Ident)?.value?.cleanIdent()
        }

        /** [trees] with `next(&mut it)` for `it.next()`, also in the arguments of macros. */
        fun callingPassed(trees: List<TokenTree>, iterator: String, taker: Taker): List<TokenTree> =
            buildList {
                var at = 0
                while (at < trees.size) {
                    val tree = trees[at]
                    val called = taker.passed.firstOrNull { it.name == calledAt(trees, at, iterator) }
                    if (called != null) {
                        val lent = lexTokenStreamOrNull(if (called.isMutating) "&mut" else "&")!!.toList() + tree
                        add(trees[at + 2])
                        add(RustTokenCursor.groupTree(Delimiter.Parenthesis, lent, trees[at + 3].span()))
                        at += 4
                        continue
                    }
                    add(if (tree is TokenTree.Group) RustTokenCursor.groupTree(tree.value.delimiter(), callingPassed(tree.value.stream().toList(), iterator, taker), tree.value.span()) else tree)
                    at++
                }
            }

        fun functionOf(source: TokenStream): Item.Fn = SynAstFragmentParser.parseRawFile(source)!!.items.single() as Item.Fn

        fun functionOf(source: String): Item.Fn = functionOf(lexTokenStreamOrNull(source)!!)

        fun blockOf(trees: List<TokenTree>): Block = functionOf(TokenStream.fromTokenTrees(lexTokenStreamOrNull("fn f()")!!.toList() + trees)).block

        fun argumentsOf(arguments: List<Expr>): ExprList = ExprList().also { list -> arguments.forEach { argument -> list.push(argument) { Comma.default() } } }

        fun taking(sig: Signature, taker: Taker): Signature {
            val added = taker.passed.map { "${it.name}: ${it.type}" }
            val predicates =
                sig.generics
                    .wherePredicatesList()
                    .map { it.text() }
                    .filter { it != taker.predicate }
            val declared =
                sig.generics.params
                    .toList()
                    .map { it.text() }
            val own = taker.iterator?.takeIf { typeParameterAt(sig, it) == null }
            val iterator =
                own?.let { at ->
                    val bounds = boundsAt(sig, at).filter { it.lastCleanIdent() !in setOf("Clone", "Copy") || "clone" !in taker.names }
                    "${freeName(sig)}: ${bounds.joinToString(" + ") { it.text() }}"
                }
            val inputs =
                sig.inputs.toList().mapIndexed { at, input ->
                    if (at == own) "${(input as FnArg.Typed).patType.pat.text()}: ${freeName(sig)}" else input.text()
                }
            val where = if (predicates.isEmpty()) "" else " where ${predicates.joinToString(", ")}"
            val written = functionOf("fn f<${(declared + listOfNotNull(iterator)).joinToString(", ")}>(${(inputs + added).joinToString(", ")})$where {}").sig
            return sig.copy(generics = written.generics, inputs = written.inputs)
        }
    }
}
