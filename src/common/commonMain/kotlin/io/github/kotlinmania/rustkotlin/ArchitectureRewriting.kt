package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.ForeignItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.Visibility
import io.github.kotlinmania.syn.gen.Fold

/**
 * Gives a file, as one target compiles it, the form that its versions for all targets can be divided in.
 *
 * Where one target has `use darwin as detect` and another an inline `mod detect { … }`, every target gets the inline
 * module of [modules], whose items call those of the module that is chosen there: the rest of the file then names the same
 * items everywhere. C is bound once for an architecture, whichever of its systems call it: the functions that a function
 * of [callers] declares in its body are declared beside it, and every system has the [declarations] of the others.
 */
internal class ArchitectureRewriting(
    private val modules: Map<String, List<Item>>,
    private val callers: Set<String>,
    private val declarations: CDeclarations = CDeclarations(emptyMap()),
) {
    fun rewrite(file: File): File {
        if (modules.isEmpty() && callers.isEmpty()) return file
        return file.copy(items = declarations.completing(withDeclaredC(file.items.map(::withSelectedModule), emptyList()), emptyList()))
    }

    private fun withSelectedModule(item: Item): Item {
        val leaf = (item as? Item.Use)?.let(::moduleUseLeaves)?.singleOrNull()?.takeIf { it.segments.size == 1 } ?: return item
        val declared = modules[leaf.alias] ?: return item
        val chosen = leaf.segments.single()
        val items =
            declared.joinToString("\n") { declaration ->
                when (declaration) {
                    is Item.Const -> "pub const ${declaration.ident}: ${declaration.ty.toTokenStream()} = super::$chosen::${declaration.ident};"
                    is Item.Fn -> {
                        val arguments =
                            declaration.sig
                                .parameterNames()
                                .orEmpty()
                                .joinToString(", ")
                        "pub ${declaration.sig.toTokenStream()} { super::$chosen::${declaration.sig.ident}($arguments) }"
                    }
                    else -> ""
                }
            }
        return recognizeRust("mod ${leaf.alias} {\n$items\n}").file.items.single()
    }

    private fun withDeclaredC(items: List<Item>, path: List<String>): List<Item> {
        if (callers.isEmpty()) return items
        val declared = items.declaredC()
        return items.flatMap { item ->
            val inline = (item as? Item.Mod)?.content as? ModContent.Inline
            when {
                inline != null -> listOf(item.copy(content = inline.copy(items = withDeclaredC(inline.items, path + item.ident.cleanIdent()))))
                item is Item.Fn && path.joinToString("") { "$it::" } + "fn ${item.sig.cleanFnName()}" in callers -> {
                    val lifted = mutableListOf<Item>()
                    val rewritten =
                        object : Fold() {
                            override fun foldBlock(block: Block): Block {
                                val folded = super.foldBlock(block)
                                val (own, kept) = folded.stmts.partition { ((it as? Stmt.ItemStmt)?.item as? Item.ForeignMod)?.canBeLifted(declared) == true }
                                own.mapTo(lifted) { (it as Stmt.ItemStmt).item }
                                return folded.copy(stmts = kept)
                            }

                            override fun foldStmt(s: Stmt): Stmt = if (isLeadingCfgStmtDisabled(s)) s else super.foldStmt(s)
                        }.foldItem(item)
                    lifted.distinctBy { it.toTokenStream().toString() } + rewritten
                }
                else -> listOf(item)
            }
        }
    }

    private fun Item.ForeignMod.canBeLifted(declared: Set<String>): Boolean = functionNames().let { names -> names.isNotEmpty() && names.none { it in declared } }
}

private fun Item.ForeignMod.functionNames(): List<String> = items.filterIsInstance<ForeignItem.Fn>().map { it.sig.cleanFnName() }

private fun List<Item>.declaredC(): Set<String> = filterIsInstance<Item.ForeignMod>().flatMapTo(hashSetOf()) { it.functionNames() }

/** The `extern` blocks that some system of each architecture compiles, by the module of the file that has them. */
internal class CDeclarations(
    private val byArchitecture: Map<String?, Map<List<String>, List<Item.ForeignMod>>>,
) {
    /** [items], of the module [path], with the blocks that only other systems of the architecture compile. */
    fun completing(items: List<Item>, path: List<String>): List<Item> {
        val blocks = byArchitecture[TranslationSession.cfgTargetProfile.targetArch] ?: return items
        val declared = items.declaredC()
        return items.map { item ->
            val inline = (item as? Item.Mod)?.content as? ModContent.Inline
            if (inline == null) item else item.copy(content = inline.copy(items = completing(inline.items, path + item.ident.cleanIdent())))
        } + blocks[path].orEmpty().filter { block -> block.functionNames().none { it in declared } }
    }

    companion object {
        /** The blocks of [versions], a file as each target compiles it. */
        fun of(versions: Map<CfgTargetProfile, File>): CDeclarations {
            val found = hashMapOf<String?, MutableMap<List<String>, LinkedHashMap<String, Item.ForeignMod>>>()

            fun collect(items: List<Item>, path: List<String>, blocks: MutableMap<List<String>, LinkedHashMap<String, Item.ForeignMod>>) {
                for (item in items) {
                    val inline = (item as? Item.Mod)?.content as? ModContent.Inline
                    when {
                        inline != null -> collect(inline.items, path + item.ident.cleanIdent(), blocks)
                        item is Item.ForeignMod && item.functionNames().isNotEmpty() ->
                            blocks.getOrPut(path) { linkedMapOf() }.getOrPut(item.toTokenStream().toString()) { item }
                    }
                }
            }
            for ((profile, file) in versions) collect(file.items, emptyList(), found.getOrPut(profile.targetArch) { hashMapOf() })
            return CDeclarations(found.mapValues { (_, blocks) -> blocks.mapValues { it.value.values.toList() } })
        }
    }
}

/**
 * The inline modules that some version of a file has where another one gives a file of its own that name, with their
 * constants and functions. One that declares anything else is not among them.
 */
internal fun selectedModules(versions: Collection<File>): Map<String, List<Item>> {
    val chosen =
        versions.flatMapTo(hashSetOf()) { file ->
            file.items
                .filterIsInstance<Item.Use>()
                .flatMap(::moduleUseLeaves)
                .mapNotNull { it.alias }
        }
    val inline = versions.flatMap { it.items }.filterIsInstance<Item.Mod>().filter { it.content is ModContent.Inline && it.ident.cleanIdent() in chosen }
    return inline
        .associate { module -> module.ident.cleanIdent() to (module.content as ModContent.Inline).items.filterNot { it is Item.Use } }
        .filterValues { items -> items.all { (it is Item.Const && it.vis !is Visibility.Inherited) || (it is Item.Fn && it.sig.parameterNames() != null) } }
}

/** The names of the parameters, or null where one is a pattern or `self`. */
private fun Signature.parameterNames(): List<String>? =
    inputs.toList().map { ((it as? FnArg.Typed)?.patType?.pat as? Pat.Ident)?.ident?.toString() ?: return null }
