package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.WhereClause
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.WherePredicateList
import io.github.kotlinmania.syn.token.Comma

/**
 * [file] with `impl<B> Key<B> where B: AsRef<[u8]> { fn verify(&self) { … } }` beside the rest of an `impl<B> Key<B>` whose
 * function `verify` alone asks that of `B`. It is the same to Rust. In Kotlin the function is then one of the `Key` that
 * holds the slice, as it is where the whole implementation asks for it.
 */
internal fun withSeparateBounds(file: File): File = file.copy(items = separated(file.items))

private fun separated(items: List<Item>): List<Item> =
    items.flatMap { item ->
        when {
            item is Item.Mod && item.content is ModContent.Inline -> {
                val content = item.content as ModContent.Inline
                listOf(item.copy(content = content.copy(items = separated(content.items))))
            }
            item is Item.Impl && item.traitPath == null -> separated(item)
            else -> listOf(item)
        }
    }

private fun separated(impl: Item.Impl): List<Item> {
    val open = impl.generics.parameterNames().filterTo(hashSetOf()) { impl.generics.boundsOf(it).isEmpty() }
    if (open.isEmpty()) return listOf(impl)
    val (asking, others) = impl.items.partition { conversions(it, open).isNotEmpty() }
    if (asking.isEmpty()) return listOf(impl)
    val parts =
        asking.groupBy { item -> conversions(item, open).joinToString { it.toTokenStream().toString() } }.values.map { functions ->
            val moved = conversions(functions.first(), open)
            val own =
                impl.generics.whereClause
                    ?.predicates
                    ?.toList()
                    .orEmpty()
            val where = (functions.first() as ImplItem.Fn).sig.generics.whereClause!!
            impl.copy(generics = impl.generics.copy(whereClause = where.copy(predicates = listOfPredicates(own + moved))), items = functions.map { without(it as ImplItem.Fn, open) })
        }
    return (if (others.isEmpty()) emptyList() else listOf(impl.copy(items = others))) + parts
}

/** What the function [item] asks of the parameters [open] of its implementation: to be turned into one type. */
private fun conversions(item: ImplItem, open: Set<String>): List<WherePredicate> {
    val clause = (item as? ImplItem.Fn)?.sig?.generics?.whereClause ?: return emptyList()
    return clause.predicates.toList().filter { predicate ->
        val name = ((predicate as? WherePredicate.TypePredicate)?.boundedTy as? SynType.Path)?.path?.singleSegment()?.cleanIdent()
        name in open && item.sig.generics.conversionOf(name!!) != null
    }
}

private fun without(function: ImplItem.Fn, open: Set<String>): ImplItem.Fn {
    val clause = function.sig.generics.whereClause!!
    val moved = conversions(function, open)
    val left = clause.predicates.toList().filter { kept -> moved.none { it === kept } }
    val where: WhereClause? = if (left.isEmpty()) null else clause.copy(predicates = listOfPredicates(left))
    return function.copy(sig = function.sig.copy(generics = function.sig.generics.copy(whereClause = where)))
}

private fun listOfPredicates(predicates: List<WherePredicate>): WherePredicateList =
    WherePredicateList().also { list -> predicates.forEach { predicate -> list.push(predicate) { Comma.default() } } }
