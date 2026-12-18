package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TypeParamBound

internal val NUMBERS =
    setOf("u8", "u16", "u32", "u64", "u128", "usize", "i8", "i16", "i32", "i64", "i128", "isize", "f32", "f64")

/**
 * `&mut [u8]` for `impl IntoIterator<Item = &mut u8>`: a parameter that the function writes each number of.
 *
 * A Kotlin iterator gives a number, not the place that holds it, so what it gives cannot be written. The slice can, by
 * index, and an array, a slice and a vector are all lent as one. Null for every other type.
 */
internal fun SynType.asWrittenSlice(): SynType? {
    val bounds = (unwrapSynType(this) as? SynType.ImplTrait)?.bounds?.toList() ?: return null
    val trait =
        bounds
            .filterIsInstance<TypeParamBound.Trait>()
            .singleOrNull()
            ?.path
            ?.segments
            ?.last() ?: return null
    if (trait.cleanIdent() != "IntoIterator") return null
    val arguments = (trait.arguments as? PathArguments.AngleBracketed)?.args?.toList().orEmpty()
    val item = arguments.filterIsInstance<GenericArgument.AssocTypeArg>().singleOrNull()?.assoc ?: return null
    val reference = (unwrapSynType(item.ty) as? SynType.Reference)?.takeIf { it.mutability != null } ?: return null
    val number = (unwrapSynType(reference.elem) as? SynType.Path)?.path?.lastCleanIdent()?.takeIf { it in NUMBERS } ?: return null
    return parseRustTypeOrNull("&mut [$number]")
}
