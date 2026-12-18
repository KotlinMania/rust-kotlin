package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.SynType

/**
 * A function the crate writes in Rust and its own C calls, by the symbol Rust exports it as: ring's `bn_mul_mont`, where
 * no assembly defines it.
 */
internal data class FunctionCalledByC(
    val cSymbolName: String,
    val kotlinName: String,
    val params: List<InteropParamSpec>,
    /** For a parameter that Rust takes by reference, how the object it is in Kotlin is read at the address C gives. */
    val referents: List<ReferentAtAddress?>,
    val kotlinReturnType: String,
    val returnBridgeKind: CAbiBridgeKind,
    val pointerWidthCReturnType: String?,
)

internal data class ReferentAtAddress(
    val layoutExpr: String,
    val isMut: Boolean,
)

/** The function that a binding to C is called through, where the crate's C calls functions of its Rust. */
internal const val WITH_FUNCTIONS_CALLED_BY_C = "withFunctionsCalledByC"

/**
 * What a WASI binding file has to do with the functions the crate's C calls, which are known once every file is
 * translated: the ones it exports, by their whole names, and its text where there are any. That text calls C through
 * [WITH_FUNCTIONS_CALLED_BY_C] of [packageName].
 */
public data class WasiCallsFromC(
    public val packageName: String,
    public val exportedFunctions: List<String>,
    public val content: String,
)

/** The WASI file of [packageName] that names [functions], as a program takes in only what its Kotlin names. */
internal fun renderFunctionsCalledByCFile(
    packageName: String,
    functions: List<String>,
): String {
    val imports = functions.filter { it.substringBeforeLast('.') != packageName }.sorted()
    return buildString {
        append("package ").append(packageName).append("\n\n")
        for (name in imports) append("import ").append(name).append('\n')
        if (imports.isNotEmpty()) append('\n')
        append("/** What this library's C calls of its Kotlin. */\n")
        append("internal val functionsCalledByC: List<Any> = listOf(")
        append(functions.joinToString(", ") { "::${it.substringAfterLast('.')}" })
        append(")\n\n")
        append("/**\n")
        append(" * Makes [call], a call to this library's C, in a program that has what the C calls: a program takes in only\n")
        append(" * what its Kotlin names, so the functions are named here.\n")
        append(" */\n")
        append("internal inline fun <T> $WITH_FUNCTIONS_CALLED_BY_C(call: () -> T): T {\n")
        append("    check(functionsCalledByC.isNotEmpty())\n")
        append("    return call()\n")
        append("}\n")
    }
}

/** Keeps [item] for the bindings if the crate's C calls it. */
internal fun KotlinJ2KEmitter.recordFunctionCalledByC(item: Item.Fn) {
    val symbol = ffiCollector.exportedSymbolOf(item) ?: return
    if (!TranslationSession.isNamedByCrateC(symbol)) return
    val foreignParams = mutableListOf<InteropParamSpec>()
    scopeBuilder.enterDef()
    val rendered =
        try {
            renderForeignFunctionExpectSignature(
                sig = item.sig,
                visPrefix = "",
                fnName = rustValueIdentToKotlin(item.sig.cleanFnName()),
                scopeSignatures = linkedMapOf(),
                interopParamsOut = foreignParams,
            )
        } finally {
            scopeBuilder.exitDef()
        } ?: return
    val typed =
        item.sig.inputs
            .toList()
            .filterIsInstance<FnArg.Typed>()
    // A `usize` is as wide as C's in a foreign function, and an `Int` in a function of the crate's own.
    val params =
        typed.zip(foreignParams).map { (arg, param) ->
            if (param.pointerWidthCType == null) param else param.copy(kotlinType = renderType(arg.patType.ty, null))
        }
    val referents =
        typed
            .zip(params)
            .map { (arg, param) ->
                val reference = unwrapSynType(arg.patType.ty) as? SynType.Reference ?: return@map null
                if (param.byReference == null) return@map null
                layoutAtAddress(reference.elem)?.let { ReferentAtAddress(it, reference.mutability != null) }
            }
    val returned = extractForeignReturnSynType(item.sig.output)
    val returnBridge = ffiCollector.classifyReturnAbiBridge(returned, rendered.second)
    ffiCollector.functionsCalledByC +=
        FunctionCalledByC(
            cSymbolName = symbol,
            kotlinName = rustValueIdentToKotlin(item.sig.cleanFnName()),
            params = params,
            referents = referents,
            kotlinReturnType = rendered.second,
            returnBridgeKind = returnBridge,
            pointerWidthCReturnType = ffiCollector.pointerWidthCTypeOf(returned).takeIf { returnBridge in POINTER_WIDTH_BRIDGES },
        )
}
