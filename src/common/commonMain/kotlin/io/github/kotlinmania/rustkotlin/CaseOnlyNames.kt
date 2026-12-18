package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Group
import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.Visibility
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.gen.Visit

/**
 * [file] with the names that Rust tells apart by their case alone written apart.
 *
 * Rust has `SIGMA_0` beside `sigma_0`, and `let T = h + e`. Kotlin writes both functions `sigma0`, and reads a
 * capital as a type or a constant. The capital of such a pair gets `upper_` in front, and any other capital local is
 * written small. A private `agree_` beside an `agree`, whose underscore Kotlin has no place for, is `agree_inner`.
 */
internal fun separateCaseOnlyNames(file: File): File {
    val functions = file.functions()
    val small = functions.map { it.sig.cleanFnName() }.filterTo(hashSetOf()) { it == it.lowercase() }
    val capitals =
        functions
            .filter { it.vis is Visibility.Inherited }
            .map { it.sig.cleanFnName() }
            .filter { name -> name != name.lowercase() && name.lowercase() in small }
            .associateWith { "upper_${it.lowercase()}" }
    val names = functions.mapTo(hashSetOf()) { it.sig.cleanFnName() }
    val underscored =
        functions
            .filter { it.vis is Visibility.Inherited }
            .map { it.sig.cleanFnName() }
            .filter { it.endsWith("_") && it.trimEnd('_') in names }
            .associateWith { name -> generateSequence("${name}inner") { "${it}_inner" }.first { it !in names } }
    val separated = if (capitals.isEmpty() && underscored.isEmpty()) file else FunctionRenamer(capitals + underscored).foldFile(file)
    val declared = separated.declaredNames()
    return LocalRenamer(declared).foldFile(separated)
}

/** The functions of this file that are no methods, those of its inline modules too. */
private fun File.functions(): List<Item.Fn> {
    val functions = mutableListOf<Item.Fn>()
    object : Visit() {
        override fun visitItem(i: Item) {
            if (i is Item.Fn) functions += i
            if (i is Item.Mod) super.visitItem(i)
        }
    }.visitFile(this)
    return functions
}

private class FunctionRenamer(
    private val names: Map<String, String>,
) : Fold() {
    override fun foldSignature(sig: Signature): Signature {
        val folded = super.foldSignature(sig)
        return names[sig.cleanFnName()]?.let { folded.copy(ident = Ident.new(it, sig.ident.span())) } ?: folded
    }

    override fun foldExpr(e: Expr): Expr = renamedPath(e, names) ?: super.foldExpr(e)

    override fun foldTokenStream(tokens: TokenStream): TokenStream = tokens.renamed(names)
}

/** Gives every capital local of a function the small name it would have in Kotlin anyway. */
private class LocalRenamer(
    private val declared: Set<String>,
) : Fold() {
    override fun foldItem(i: Item): Item {
        if (i !is Item.Fn) return super.foldItem(i)
        val names = renames(i.sig, i.toTokenStream()) { it.visitItem(i) }
        return if (names.isEmpty()) i else BindingRenamer(names).foldItem(i)
    }

    override fun foldImplItem(item: ImplItem): ImplItem {
        if (item !is ImplItem.Fn) return super.foldImplItem(item)
        val names = renames(item.sig, item.toTokenStream()) { it.visitImplItem(item) }
        return if (names.isEmpty()) item else BindingRenamer(names).foldImplItem(item)
    }

    private fun renames(sig: Signature, tokens: TokenStream, visit: (Visit) -> Unit): Map<String, String> {
        val bindings = linkedSetOf<String>()
        visit(CapitalBindings(bindings))
        val parameters = sig.generics.params.mapNotNullTo(hashSetOf()) { (it as? GenericParam.TypeParam)?.ident?.cleanIdent() ?: (it as? GenericParam.ConstParam)?.ident?.cleanIdent() }
        bindings.removeAll { it in declared || it in parameters }
        if (bindings.isEmpty()) return emptyMap()
        val used = hashSetOf<String>()
        tokens.collectIdents(used)
        val usedInKotlin = used.filterNot { it in bindings }.mapTo(hashSetOf(), ::rustValueIdentToKotlin)
        return bindings.associateWith { name ->
            val kotlin = rustValueIdentToKotlin(name)
            val small = if (kotlin.first().isLowerCase()) kotlin else name.replace(WORD_START, "_").lowercase()
            if (usedInKotlin.add(rustValueIdentToKotlin(small))) small else "upper_${name.replace(WORD_START, "_").lowercase()}"
        }
    }

    private companion object {
        val WORD_START = Regex("(?<=[a-z0-9])(?=[A-Z])")
    }
}

/** The names with a capital that a function binds where no constant can stand: its parameters, locals and loops. */
private class CapitalBindings(
    private val into: MutableSet<String>,
) : Visit() {
    private fun bind(pattern: Pat) {
        object : Visit() {
            override fun visitPat(p: Pat) {
                if (p is Pat.Ident) {
                    val name = p.ident.cleanIdent()
                    if (name.first().isUpperCase() && name != "None") into += name
                }
                super.visitPat(p)
            }
        }.visitPat(pattern)
    }

    override fun visitFnArg(a: FnArg) {
        if (a is FnArg.Typed) bind(a.patType.pat)
    }

    override fun visitStmt(s: Stmt) {
        if (s is Stmt.Local && s.init?.diverge == null) bind(s.pat)
        super.visitStmt(s)
    }

    override fun visitExprForLoop(e: Expr.ForLoop) {
        bind(e.pat)
        super.visitExprForLoop(e)
    }

    override fun visitExprClosure(e: Expr.Closure) {
        e.inputs.toList().forEach(::bind)
        super.visitExprClosure(e)
    }
}

private class BindingRenamer(
    private val names: Map<String, String>,
) : Fold() {
    override fun foldExpr(e: Expr): Expr = renamedPath(e, names) ?: super.foldExpr(e)

    override fun foldPatIdent(patIdent: Pat.Ident): Pat.Ident {
        val folded = super.foldPatIdent(patIdent)
        return names[patIdent.ident.cleanIdent()]?.let { folded.copy(ident = Ident.new(it, patIdent.ident.span())) } ?: folded
    }

    override fun foldTokenStream(tokens: TokenStream): TokenStream = tokens.renamed(names)
}

private fun renamedPath(e: Expr, names: Map<String, String>): Expr? {
    if (e !is Expr.Path || e.qself != null) return null
    val segment = e.path.singleSegment() ?: return null
    return names[segment.cleanIdent()]?.let { e.copy(path = Path.from(Ident.new(it, segment.ident.span()))) }
}

private fun TokenStream.renamed(names: Map<String, String>): TokenStream =
    TokenStream.fromTokenTrees(
        clone().toList().map { tree ->
            when (tree) {
                is TokenTree.Ident -> names[tree.value.toString()]?.let { TokenTree.Ident(Ident.new(it, tree.value.span())) } ?: tree
                is TokenTree.Group -> TokenTree.Group(Group(tree.value.delimiter(), tree.value.stream().renamed(names)).also { it.setSpan(tree.value.span()) })
                else -> tree
            }
        },
    )

private fun TokenStream.collectIdents(into: MutableSet<String>) {
    for (tree in clone().toList()) {
        when (tree) {
            is TokenTree.Ident -> into += tree.value.toString()
            is TokenTree.Group -> tree.value.stream().collectIdents(into)
            else -> Unit
        }
    }
}

private fun File.declaredNames(): Set<String> {
    val names = hashSetOf<String>()
    object : Visit() {
        override fun visitItem(i: Item) {
            when (i) {
                is Item.Const -> names += i.ident.cleanIdent()
                is Item.Static -> names += i.ident.cleanIdent()
                is Item.Struct -> names += i.ident.cleanIdent()
                is Item.Use -> {
                    val leaves = mutableListOf<UseLeaf>()
                    collectUseLeaves(i.tree, emptyList(), leaves)
                    leaves.mapTo(names) { it.alias ?: it.segments.last() }
                }
                else -> Unit
            }
            super.visitItem(i)
        }
    }.visitFile(this)
    return names
}
