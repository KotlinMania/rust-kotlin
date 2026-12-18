package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.gen.Visit

/**
 * `impl KeyType for My<usize>`, the one implementation of a trait for a generic struct, as one for `My<T>`.
 *
 * A Kotlin class implements an interface for all its type arguments or for none. rustc has seen to it that only a
 * `My<usize>` is ever used as a `KeyType`, so the methods can take `self` for one.
 */
internal fun withWidenedImplementations(file: File): File = file.copy(items = widened(file.items, importsOf(file.items)))

private fun widened(items: List<Item>, imports: Map<String, List<String>>): List<Item> {
    val structs = items.filterIsInstance<Item.Struct>().associateBy { it.ident.cleanIdent() }
    val implementations = items.filterIsInstance<Item.Impl>().groupingBy { it.traitName() to it.ownerName() }.eachCount()
    return items.map { item ->
        when {
            item is Item.Mod && item.content is ModContent.Inline -> {
                val content = item.content as ModContent.Inline
                item.copy(content = content.copy(items = widened(content.items, importsOf(content.items))))
            }
            item is Item.Impl && implementations[item.traitName() to item.ownerName()] == 1 ->
                structs[item.ownerName()]?.takeIf { item.isOfOneInstance(it) && item.isOfOwnTrait(items, imports) }?.let { widened(item, it) } ?: item
            else -> item
        }
    }
}

private fun importsOf(items: List<Item>): Map<String, List<String>> =
    items.filterIsInstance<Item.Use>().flatMap(::moduleUseLeaves).associate { (it.alias ?: it.segments.last()) to it.segments }

private fun Item.Impl.traitName(): String? = traitPath?.path?.lastCleanIdent()

private fun Item.Impl.ownerName(): String? =
    (selfType as? SynType.Path)
        ?.takeIf { it.qself == null }
        ?.path
        ?.singleSegment()
        ?.cleanIdent()

/**
 * Whether the implementation is for one instance of [struct], all of whose parameters are types, and has methods alone. A
 * method that names a `Self::Item` is of that instance only: for the whole class, `Item` is another type each time.
 */
private fun Item.Impl.isOfOneInstance(struct: Item.Struct): Boolean {
    val parameters = struct.generics.params.toList()
    val arguments =
        (
            (selfType as SynType.Path)
                .path.segments
                .last()
                ?.arguments as? PathArguments.AngleBracketed
        )?.args?.toList().orEmpty()
    return generics.params.isEmpty() &&
        parameters.isNotEmpty() &&
        parameters.all { it is GenericParam.TypeParam } &&
        struct.fields !is Fields.Unit &&
        arguments.size == parameters.size &&
        arguments.all { it is GenericArgument.TypeArg } &&
        items.isNotEmpty() &&
        items.all { item -> item is ImplItem.Fn && item.sig.inputs.any { it is FnArg.Receiver } && !item.sig.namesOwnAssociatedType() }
}

private fun Signature.namesOwnAssociatedType(): Boolean {
    var isNamed = false
    object : Visit() {
        override fun visitTypePath(t: SynType.Path) {
            isNamed = isNamed || (t.path.segments.size > 1 && t.path.cleanIdentStrings().first() == "Self")
            super.visitTypePath(t)
        }
    }.visitSignature(this)
    return isNamed
}

/** Whether the trait is of a crate that is translated: those of the standard library are written in ways of their own. */
private fun Item.Impl.isOfOwnTrait(items: List<Item>, imports: Map<String, List<String>>): Boolean {
    val path = traitPath?.path?.cleanIdentStrings() ?: return false
    val root = imports[path.first()]?.first() ?: path.first()
    val isNamed = path.size > 1 || path.first() in imports || items.any { it is Item.Trait && it.ident.cleanIdent() == path.first() }
    return isNamed && root !in setOf("core", "std", "alloc")
}

private fun widened(impl: Item.Impl, struct: Item.Struct): Item.Impl {
    val instance = impl.selfType.toTokenStream()
    val ofInstance =
        object : Fold() {
            var isLent = true

            override fun foldExpr(e: Expr): Expr =
                if ((e as? Expr.Path)?.path?.isIdent("self") == true) parseRustExpr("(self as ${if (isLent) "&" else ""}$instance)") else super.foldExpr(e)
        }
    val parameters = struct.generics.parameterNames().joinToString(", ")
    val written =
        impl.items.map { item ->
            val fn = item as ImplItem.Fn
            ofInstance.isLent =
                fn.sig.inputs
                    .filterIsInstance<FnArg.Receiver>()
                    .single()
                    .toTokenStream()
                    .toString()
                    .startsWith("&")
            fn.copy(block = ofInstance.foldBlock(fn.block))
        }
    return impl.copy(
        attrs =
            impl.attrs +
                recognizeRust("#[$INSTANCE($instance)] struct Of;")
                    .file.items
                    .single()
                    .attributes(),
        generics = Generics(struct.generics),
        selfType = parseRustTypeOrNull("${struct.ident}<$parameters>")!!,
        items = written,
    )
}

private fun Item.attributes(): List<Attribute> = (this as Item.Struct).attrs

/** Marks an implementation that is written for every instance of its type with the one that the Rust has it for. */
private const val INSTANCE = "__km_instance"

/** The type that the Rust has the implementation for: `My<usize>`, also where it is written for `My<T>`. */
internal fun Item.Impl.implementedType(): SynType {
    val mark = attrs.firstOrNull { it.path().isIdent(INSTANCE) }?.meta as? Meta.List ?: return selfType
    return parseRustTypeOrNull(mark.tokens.toString()) ?: selfType
}

private fun Generics(of: Generics): Generics =
    of.copy(
        params =
            of.params.copy({ parameter -> if (parameter is GenericParam.TypeParam) parameter.copy(default = null) else parameter }, { it }),
    )
