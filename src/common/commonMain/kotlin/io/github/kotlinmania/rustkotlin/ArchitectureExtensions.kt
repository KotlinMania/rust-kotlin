package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.SynType

/**
 * Brings in [rawMethod] of the type [owner], where the crate has it on some architectures only. The type is common
 * code, so the method is an extension there, which a file of another package has to import.
 */
internal fun KotlinJ2KEmitter.importArchitectureMethod(
    owner: String,
    rawMethod: String,
) {
    val impl = expressionTypes?.architectureImplOf(resolveTypeAliasOwnerName(owner), rawMethod) ?: return
    val subpackage = subpackageOf(impl)
    if (subpackage == currentSubpackageString()) return
    val function = listOfNotNull(currentNamespacePrefix(), subpackage.ifEmpty { null }, rustFunctionIdentToKotlin(rawMethod))
    CoreIntrinsicLowering.registerCoreImport(this, function.joinToString("."))
}

/** The block of [impls] for architectures only that gives the type [owner], which every architecture has, its [method]. */
internal fun CrateIndex.architectureImplOf(
    owner: String,
    method: String,
): CrateImpl? =
    impls
        .filter { impl -> impl.item.addsMethodsForAnArchitecture() }
        .filter { impl -> impl.item.fns().any { it.sig.cleanFnName() == method } }
        .singleOrNull { impl ->
            val path = (unwrapSynType(impl.item.selfType) as? SynType.Path)?.path?.cleanIdentStrings() ?: return@singleOrNull false
            val type = resolve(path, impl.module)?.item ?: return@singleOrNull false
            rustTypeIdentToKotlin(path.last()) == owner && type.isOfEveryArchitecture()
        }

private fun Item.isOfEveryArchitecture(): Boolean = attributes.none { ARCHITECTURE in it.toTokenStream().toString() }

private const val ARCHITECTURE = "target_arch"
