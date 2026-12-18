package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.SynType

/** What `for (a, b) in x.iter().zip(y)` hands out: a pair of an element of each, or null where one of them is unknown. */
internal fun KotlinJ2KEmitter.zippedElementType(iterated: Expr, selfTypeName: String?): String? {
    val zip = unwrapParenOrGroupExpr(unwrapTrailingIterReceiver(unwrapParenOrGroupExpr(iterated))) as? Expr.MethodCall ?: return null
    val other =
        zip.args
            .toList()
            .singleOrNull()
            ?.takeIf { zip.method.cleanIdent() == "zip" } ?: return null
    val elements =
        listOf(zip.receiver, other).map { part ->
            val source = unwrapTrailingIterReceiver(unwrapParenOrGroupExpr(part))
            zippedElementType(source, selfTypeName) ?: inferForLoopElementRenderedType(source, selfTypeName) ?: return null
        }
    return "Pair<${elements.joinToString(", ")}>"
}

/**
 * What a loop over [renderedType], a type of this crate, hands out: the `Item` of its `IntoIterator` or `Iterator`,
 * with the type's own arguments in place of the parameters of the `impl`.
 */
internal fun KotlinJ2KEmitter.crateIterableElementType(renderedType: KotlinRenderedType, selfTypeName: String?): String? {
    val implementation =
        CrateFnAstRegistry
            .lookupTraitImplAsts(headerContext.crateFnAstRegistryKey, renderedType.simpleName)
            .firstOrNull { it.traitPath?.path?.lastCleanIdent() in ITERABLE_TRAITS && it.selfType is SynType.Path }
            ?: return null
    val item =
        implementation.items
            .filterIsInstance<ImplItem.AssocType>()
            .firstOrNull { it.ident.cleanIdent() == "Item" }
            ?.ty ?: return null
    val parameters =
        implementation.generics.params
            .filterIsInstance<GenericParam.TypeParam>()
            .map { it.ident.cleanIdent() }
    val ownArguments =
        (
            implementation.selfType
                .unqualifiedPath()
                ?.segments
                ?.last()
                ?.arguments as? PathArguments.AngleBracketed
        )?.args
            ?.toList()
            .orEmpty()
            .filterIsInstance<GenericArgument.TypeArg>()
            .mapNotNull { singlePathIdent(it) }
            .filter { it in parameters }
    if (ownArguments.size != renderedType.typeArgs.size) return null
    val rendered = renderType(item, selfTypeName).trim()
    return substituteTypeParamsLexical(rendered, ownArguments.map(::rustTypeIdentToKotlin).zip(renderedType.typeArgs.map(String::trim)).toMap())
}

private fun singlePathIdent(argument: GenericArgument.TypeArg): String? = unwrapSynType(argument.type).unqualifiedPath()?.singleSegment()?.cleanIdent()

private val ITERABLE_TRAITS: Set<String> = setOf("IntoIterator", "Iterator")
