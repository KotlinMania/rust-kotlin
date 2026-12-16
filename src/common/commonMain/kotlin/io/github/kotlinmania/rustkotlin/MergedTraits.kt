package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathSegment
import io.github.kotlinmania.syn.PathSegmentList
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.TypeParamBoundList
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.token.PathSep
import io.github.kotlinmania.syn.token.Plus

/**
 * The traits of a crate that exactly the types with another trait have: `trait SecureRandom: sealed::SecureRandom`
 * beside `impl<T: sealed::SecureRandom> SecureRandom for T`.
 *
 * Kotlin has no implementation for every type of a kind. As the two traits have the same types, they are written as one:
 * the outer trait takes in what the sealed one declares, and the bodies that the implementation has.
 */
internal class MergedTraits(
    private val sources: List<Pair<String, String>>,
) {
    /** `sealed::[sealed]` of the module [module], which its trait [outer] takes in. */
    private class Merge(
        val module: List<String>,
        val inner: String,
        val sealed: String,
        val outer: String,
    )

    private val merges: List<Merge> by lazy(LazyThreadSafetyMode.NONE) {
        sources.flatMap { (path, text) ->
            if (!BLANKET.containsMatchIn(text)) return@flatMap emptyList()
            val segments = path.removeSuffix(".rs").split('/')
            val module = if (segments.last() in setOf("lib", "main", "mod")) segments.dropLast(1) else segments
            val file = lexTokenStreamOrNull(normalizeRustSourceForLexing(text))?.let(SynAstFragmentParser::parseNormalizedFile)
            file?.let { mergesOf(module, it.items) }.orEmpty()
        }
    }

    private fun mergesOf(module: List<String>, items: List<Item>): List<Merge> =
        items.filterIsInstance<Item.Impl>().mapNotNull { impl ->
            val (outer, bound) = blanketOf(impl) ?: return@mapNotNull null
            val (inner, sealed) = bound.cleanIdentStrings().takeIf { it.size == 2 } ?: return@mapNotNull null
            val trait = items.traitNamed(outer) ?: return@mapNotNull null
            val within = items.moduleNamed(inner) ?: return@mapNotNull null
            val isWhole =
                within.traitNamed(sealed) != null &&
                    trait.supertraits.toList().any { it.isPath(bound) } &&
                    within.filterIsInstance<Item.Use>().all { use -> items.any { it is Item.Use && it.tree.toTokenStream().toString() == use.tree.toTokenStream().toString() } }
            if (isWhole) Merge(module, inner, sealed, outer) else null
        }

    /** The trait that [impl] is for each type of, and the one bound that those types have. */
    private fun blanketOf(impl: Item.Impl): Pair<String, Path>? {
        val parameter = impl.generics.parameterNames().singleOrNull() ?: return null
        if ((impl.selfType as? SynType.Path)?.path?.isIdent(parameter) != true) return null
        val trait =
            impl.traitPath
                ?.path
                ?.singleSegment()
                ?.cleanIdent() ?: return null
        val bound =
            impl.generics
                .boundsOf(parameter)
                .singleOrNull { it.lastCleanIdent() != "Sized" } ?: return null
        return if (impl.items.all { it is ImplItem.Fn }) trait to bound else null
    }

    private fun List<Item>.traitNamed(name: String): Item.Trait? = filterIsInstance<Item.Trait>().firstOrNull { it.ident.cleanIdent() == name }

    private fun List<Item>.moduleNamed(name: String): List<Item>? =
        filterIsInstance<Item.Mod>().firstOrNull { it.ident.cleanIdent() == name }?.let { mod -> (mod.content as? ModContent.Inline)?.items }

    private fun TypeParamBound.isPath(path: Path): Boolean = (this as? TypeParamBound.Trait)?.path?.cleanIdentStrings() == path.cleanIdentStrings()

    fun rewrite(file: File): File =
        merges.fold(file) { rewritten, merge ->
            val within = rewritten.items.moduleNamed(merge.inner)
            val declares = within?.traitNamed(merge.sealed) != null && rewritten.items.traitNamed(merge.outer) != null
            if (declares) rewritten.copy(items = merged(rewritten.items, merge)) else named(merge, merge.module.takeLast(1) + merge.inner).foldFile(rewritten)
        }

    private fun merged(items: List<Item>, merge: Merge): List<Item> {
        val sealed = items.moduleNamed(merge.inner)!!.traitNamed(merge.sealed)!!
        val blanket = items.first { it is Item.Impl && blanketOf(it)?.first == merge.outer } as Item.Impl
        return items.filter { it !== blanket }.map { item ->
            val whole =
                when {
                    item is Item.Trait && item.ident.cleanIdent() == merge.outer -> takingIn(sealed, item, blanket)
                    item is Item.Mod && item.ident.cleanIdent() == merge.inner -> without(sealed, item, merge)
                    else -> item
                }
            named(merge, listOf(merge.inner)).foldItem(whole)
        }
    }

    private fun takingIn(sealed: Item.Trait, outer: Item.Trait, blanket: Item.Impl): Item.Trait {
        val bodies = blanket.items.filterIsInstance<ImplItem.Fn>().associate { it.sig.cleanFnName() to it.block }
        val own = outer.items.map { item -> if (item is TraitItem.Fn) item.copy(default = bodies[item.sig.cleanFnName()] ?: item.default, semiToken = null) else item }
        val supertraits = TypeParamBoundList()
        (outer.supertraits.toList().filterNot { (it as? TypeParamBound.Trait)?.path?.lastCleanIdent() == sealed.ident.cleanIdent() } + sealed.supertraits.toList())
            .forEach { supertraits.push(it) { Plus.default() } }
        return outer.copy(supertraits = supertraits, colonToken = if (supertraits.isEmpty()) null else outer.colonToken, items = own + sealed.items)
    }

    /** The module [item] without [sealed], whose implementations there name the trait of the module around it. */
    private fun without(sealed: Item.Trait, item: Item.Mod, merge: Merge): Item.Mod {
        val content = item.content as ModContent.Inline
        val outer =
            object : Fold() {
                override fun foldPath(p: Path): Path = super.foldPath(if (p.isIdent(merge.sealed)) p.ending(1, "super", merge.outer) else p)
            }
        return item.copy(content = content.copy(items = content.items.filter { it !== sealed }.map(outer::foldItem)))
    }

    /** Writes the outer trait for each path that ends with [before] and the name of the sealed one. */
    private fun named(merge: Merge, before: List<String>): Fold =
        object : Fold() {
            override fun foldPath(p: Path): Path {
                val names = p.cleanIdentStrings()
                val isSealed = names.size > before.size && names.takeLast(before.size + 1) == before + merge.sealed
                return super.foldPath(if (isSealed) p.ending(2, merge.outer) else p)
            }
        }

    /** The path with [names] instead of its last [count] segments. */
    private fun Path.ending(count: Int, vararg names: String): Path {
        val last = segments.last()!!
        val written = PathSegmentList()
        val kept = segments.toList().dropLast(count)
        val ending = names.map { PathSegment.from(Ident.new(it, last.ident.span())) }
        (kept + ending.dropLast(1) + ending.last().copy(arguments = last.arguments)).forEach { written.push(it) { PathSep.default() } }
        return Path(leadingColon, written)
    }

    private companion object {
        val BLANKET = Regex("""\bimpl\s*<\s*(\w+)[^>]*>\s+\w+\s+for\s+\1\b""")
    }
}
