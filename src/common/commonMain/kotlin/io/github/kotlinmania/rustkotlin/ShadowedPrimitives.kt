package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.syn.AsIdent
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.UseTree
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.token.As

/** Rust's 128-bit integers, by the Kotlin type they become. */
private val WIDE_INTEGERS = mapOf("U128" to "u128", "I128" to "i128")

/**
 * [file] with each imported type that has the Kotlin name of a primitive the file also uses imported under a name of
 * its own, as `use ffi::U128 as FfiU128` would. Rust tells `U128` from `u128`; in Kotlin both are `U128`.
 */
internal fun separateShadowedPrimitives(file: File, source: String): File {
    val shadowed = WIDE_INTEGERS.filterValues { primitive -> Regex("""(?<![A-Za-z_])$primitive\b""").containsMatchIn(source) }.keys
    if (shadowed.isEmpty() || shadowed.none { it in source }) return file
    val aliases = mutableMapOf<String, String>()
    val imported =
        object : Fold() {
            override fun foldUseTree(useTree: UseTree): UseTree {
                val leaf = (useTree as? UseTree.Path)?.tree as? UseTree.Name
                val name = leaf?.ident?.cleanIdent()
                if (leaf == null || leaf.rename != null || name !in shadowed) return super.foldUseTree(useTree)
                val module =
                    useTree.ident
                        .cleanIdent()
                        .takeIf { it !in setOf("crate", "self", "super") }
                        .orEmpty()
                val alias = rustTypeIdentToKotlin(module).ifEmpty { "Crate" } + name
                aliases[name!!] = alias
                val span = leaf.ident.span()
                return useTree.copy(tree = leaf.copy(rename = AsIdent(As(span), Ident.new(alias, span))))
            }
        }.foldFile(file)
    if (aliases.isEmpty()) return file
    return object : Fold() {
        override fun foldPath(p: Path): Path {
            val folded = super.foldPath(p)
            if (folded.leadingColon != null) return folded
            val first = folded.segments.first() ?: return folded
            val alias = aliases[first.ident.toString()] ?: return folded
            var isFirst = true
            return Path(
                leadingColon = null,
                segments =
                    folded.segments.copy(
                        { segment -> if (isFirst) segment.copy(ident = Ident.new(alias, segment.ident.span())).also { isFirst = false } else segment },
                        { it },
                    ),
            )
        }
    }.foldFile(imported)
}

/** The primitives whose Kotlin names an import of [file] had before [separateShadowedPrimitives]: here they are Rust's. */
internal fun shadowedPrimitivesOf(file: File): Set<String> {
    val names = mutableSetOf<String>()
    object : Visit() {
        override fun visitUseTree(u: UseTree) {
            val name = (u as? UseTree.Name)?.ident?.cleanIdent()
            if (name in WIDE_INTEGERS && (u as UseTree.Name).rename != null) names += name!!
            super.visitUseTree(u)
        }
    }.visitFile(file)
    return names
}
