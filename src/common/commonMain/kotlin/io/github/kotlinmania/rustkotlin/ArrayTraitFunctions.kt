package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.SynType

/** The Kotlin package below the one of the crate that [impl] is written in. */
internal fun subpackageOf(impl: CrateImpl): String =
    TranslationSession.crateInference.index
        .fileModule(impl.module)
        .joinToString(".", transform = ::rustModuleIdentToKotlin)

/**
 * The function [name] of a trait, as what a generic function is given for a type parameter that is the array [type].
 *
 * An array has no companion and no members, so the functions of `impl<const N: usize> Trait for [u8; N]` are functions
 * of their own, which take the length of the array.
 */
internal fun KotlinJ2KEmitter.arrayTraitFunction(type: SynType?, name: String, selfTypeName: String?): String? {
    val array = type?.let(::unwrapSynType) as? SynType.Array ?: return null
    val element = array.elem.toTokenStream().toString()
    val (impl, fn) =
        TranslationSession.crateInference.index.impls
            .filter { (it.item.selfType as? SynType.Array)?.elem?.toTokenStream()?.toString() == element && it.item.traitPath != null }
            .mapNotNull { impl ->
                impl.item
                    .fns()
                    .firstOrNull { it.sig.cleanFnName() == name }
                    ?.let { impl to it }
            }.singleOrNull() ?: return null
    val implemented = impl.item.selfType as SynType.Array
    val length =
        (implemented.len as? Expr.Path)
            ?.path
            ?.singleSegment()
            ?.cleanIdent()
            ?.takeIf { it in impl.item.generics.parameterNames() }
    val subpackage = subpackageOf(impl)
    val pkg = listOfNotNull(currentNamespacePrefix(), subpackage.ifEmpty { null }).joinToString(".")
    val values =
        fn.sig.inputs
            .toList()
            .filterIsInstance<FnArg.Typed>()
            .indices
            .map { "value$it" }
    val arguments = values + listOfNotNull(length?.let { renderExpr(array.len, "", selfTypeName) })
    val self = if (length == null) implemented else implemented.copy(len = parseRustExpr(rustValueIdentToKotlin(length)))
    val trait = impl.item.traitPath!!.path
    if (fn.sig.hasSelfReceiver()) {
        val method = disambiguateReceiverTraitImplFnName(trait, rustMethodIdentToKotlin(name), self)
        registerCrateSubpackageSymbolImport(method, pkg, qualifyOnCollision = false)
        return "{ ${(listOf("array") + values).joinToString(", ")} -> array.$method(${arguments.joinToString(", ")}) }"
    }
    val function = disambiguateReceiverlessTraitImplFnName(trait, rustMethodIdentToKotlin(name), self)
    val call = "${bindOrQualifyResolvedCrossSymbol("$pkg.$function")}(${arguments.joinToString(", ")})"
    return if (values.isEmpty()) "{ $call }" else "{ ${values.joinToString(", ")} -> $call }"
}
