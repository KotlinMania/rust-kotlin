package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lifetime
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.gen.Fold

/**
 * The traits of a crate that it implements for slices and tuples, and that its functions take as `impl Trait`.
 *
 * A Kotlin class implements an interface where it is declared, so no `MutableList` is an `AliasingSlices2`. Each such
 * implementation is written for a struct of its own that holds the slice or the tuple, and [InferredCalls] puts a value
 * into the struct where the trait is asked of it.
 */
internal class ShapeImplementations(
    private val sources: List<Pair<String, String>>,
) {
    /** The names of the structs that the implementations of each trait are written for, by the name of the trait. */
    val structs: Map<String, List<String>> by lazy(LazyThreadSafetyMode.NONE) {
        val asked = sources.flatMapTo(hashSetOf()) { (_, text) -> ASKED.findAll(text).map { it.groupValues[1] } }
        if (asked.isEmpty()) return@lazy emptyMap()
        val traits =
            sources
                .filter { (_, text) -> "trait " in text && SHAPE.containsMatchIn(text) }
                .mapNotNull { (_, text) -> lexTokenStreamOrNull(normalizeRustSourceForLexing(text))?.let(SynAstFragmentParser::parseNormalizedFile) }
                .flatMap { file ->
                    file.items
                        .filterIsInstance<Item.Trait>()
                        .filter { isOfMethods(it) }
                        .map { it to file.items }
                }.associate { (trait, items) -> trait.ident.cleanIdent().let { name -> name to shapesOf(name, items).map { it to structName(name, it, items) } } }
                .filterValues { it.isNotEmpty() }
        val written = linkedMapOf<String, List<String>>()
        val waiting = ArrayDeque(asked)
        while (waiting.isNotEmpty()) {
            val name = waiting.removeFirst()
            val shapes = traits[name]?.takeIf { name !in written } ?: continue
            written[name] = shapes.map { it.second }
            // A trait that the parts of a tuple are bounded by is asked of them in turn.
            for ((impl, _) in shapes) {
                impl.generics
                    .parameterNames()
                    .flatMap(impl.generics::boundsOf)
                    .mapNotNullTo(waiting) { it.lastCleanIdent() }
            }
        }
        written
    }

    /** Whether the implementations of [trait] can be written so: all that it has are methods. */
    private fun isOfMethods(trait: Item.Trait): Boolean = trait.items.all { item -> item is TraitItem.Fn && item.sig.inputs.any { it is FnArg.Receiver } }

    private fun shapesOf(trait: String, items: List<Item>): List<Item.Impl> =
        items.filterIsInstance<Item.Impl>().filter { impl ->
            impl.traitPath?.path?.lastCleanIdent() == trait && shapeName(impl.selfType) != null
        }

    private fun shapeName(type: SynType): String? =
        when {
            type is SynType.Tuple && type.elems.size > 1 -> "Tuple${type.elems.size}"
            type is SynType.Reference && type.elem is SynType.Slice -> if (type.mutability != null) "MutSlice" else "Slice"
            else -> null
        }

    private fun structName(trait: String, impl: Item.Impl, items: List<Item>): String {
        val shape = shapeName(impl.selfType)!!
        val before = shapesOf(trait, items).takeWhile { it !== impl }.count { shapeName(it.selfType) == shape }
        return "${trait}Of$shape" + if (before == 0) "" else "${before + 1}"
    }

    fun rewrite(file: File): File = if (structs.isEmpty()) file else folder.foldFile(file)

    private val folder =
        object : Fold() {
            override fun foldFile(file: File): File = super.foldFile(file.copy(items = withStructs(file.items)))

            override fun foldItemMod(item: Item.Mod): Item.Mod {
                val content = item.content as? ModContent.Inline ?: return super.foldItemMod(item)
                return super.foldItemMod(item.copy(content = content.copy(items = withStructs(content.items))))
            }

            /** `x.method(y)` for `<X as Trait>::method(x, y)`: `X` is no longer what implements the trait. */
            override fun foldExpr(e: Expr): Expr {
                val folded = super.foldExpr(e)
                val callee = (folded as? Expr.Call)?.func as? Expr.Path ?: return folded
                val trait = callee.qself?.let { callee.path.withoutLast().lastCleanIdent() } ?: return folded
                val arguments = folded.args.toList()
                if (trait !in structs || arguments.isEmpty()) return folded
                val rest = arguments.drop(1).joinToString(", ") { it.toTokenStream().toString() }
                return parseRustExpr("(${arguments.first().toTokenStream()}).${callee.path.lastCleanIdent()}($rest)")
            }
        }

    private fun withStructs(items: List<Item>): List<Item> {
        val traits =
            items
                .filterIsInstance<Item.Trait>()
                .filter { it.ident.cleanIdent() in structs }
                .associateBy { it.ident.cleanIdent() }
        if (traits.isEmpty()) return items
        return items.flatMap { item ->
            val trait =
                (item as? Item.Impl)
                    ?.traitPath
                    ?.path
                    ?.lastCleanIdent()
                    ?.let(traits::get)
            if (trait == null || shapeName(item.selfType) == null) listOf(item) else structFor(trait, item, items)
        }
    }

    /** The struct that holds what [impl] is for, and the implementation for it. */
    private fun structFor(trait: Item.Trait, impl: Item.Impl, items: List<Item>): List<Item> {
        val name = structName(trait.ident.cleanIdent(), impl, items)
        val parameters =
            impl.generics.params
                .toTokenStream()
                .toString()
        val arguments = impl.generics.parameterNames().joinToString(", ")
        val where = impl.generics.whereClause?.toTokenStream() ?: ""
        val held =
            object : Fold() {
                override fun foldType(t: SynType): SynType =
                    super.foldType(if (t is SynType.Reference && t.lifetime == null) t.copy(lifetime = Lifetime.new("'s", trait.ident.span())) else t)
            }.foldType(impl.selfType)
        val source =
            """
            /// What [`${trait.ident}`] is implemented on as `${impl.selfType.toTokenStream()}`.
            ${trait.vis.toTokenStream()} struct $name<'s, $parameters>(${trait.vis.toTokenStream()} ${held.toTokenStream()}) $where;
            impl<$parameters> X for $name<'_, $arguments> $where {}
            """.trimIndent()
        val (struct, header) = SynAstFragmentParser.parseRawFile(lexTokenStreamOrNull(source)!!)!!.items
        val ofValue =
            object : Fold() {
                override fun foldExpr(e: Expr): Expr = if ((e as? Expr.Path)?.path?.isIdent("self") == true) parseRustExpr("self.0") else super.foldExpr(e)
            }
        val written = impl.items.map { if (it is ImplItem.Fn) it.copy(block = ofValue.foldBlock(it.block)) else it }
        return listOf(struct, impl.copy(selfType = (header as Item.Impl).selfType, items = written))
    }

    private companion object {
        val ASKED = Regex("""\w\s*:\s*impl\s+(\w+)""")
        val SHAPE = Regex("""\bfor\s+[&(]""")
    }
}
