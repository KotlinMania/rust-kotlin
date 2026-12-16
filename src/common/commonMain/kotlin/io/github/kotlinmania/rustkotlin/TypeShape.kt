package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.gen.Visit

/** As much of a type as tells one implementation of a trait from another: its name, or what a tuple or `Option` holds. */
internal sealed class TypeShape {
    data class Named(
        val name: String,
    ) : TypeShape()

    data class Tuple(
        val parts: List<TypeShape?>,
    ) : TypeShape()

    data class Optional(
        val of: TypeShape?,
    ) : TypeShape()

    val isComplete: Boolean
        get() =
            when (this) {
                is Named -> true
                is Tuple -> parts.all { it?.isComplete == true }
                is Optional -> of?.isComplete == true
            }

    /** The shape as a part of a Rust name: `aes_ssse3` for `(Aes, Ssse3)`. */
    val key: String
        get() =
            when (this) {
                is Named -> name.camelToSnake()
                is Tuple -> if (parts.isEmpty()) "unit" else parts.joinToString("_") { it?.key.orEmpty() }
                is Optional -> "option_${of?.key.orEmpty()}"
            }
}

/** A function or method of the crate, and the module that its signature is read in. */
internal class CrateFn(
    val path: List<String>,
    val module: List<String>,
    val sig: Signature,
)

/** The functions and type aliases of a crate, as one target profile compiles them. */
internal class CrateTypes {
    private val fns = hashMapOf<String, MutableList<CrateFn>>()
    private val aliases = hashMapOf<String, MutableList<Pair<List<String>, SynType>>>()

    fun add(module: List<String>, items: List<Item>) {
        Collector(module).visitAll(items)
    }

    private inner class Collector(
        private val module: List<String>,
        private val owner: String? = null,
    ) : Visit() {
        fun visitAll(items: List<Item>) = items.forEach(::visitItem)

        private fun addFn(sig: Signature) {
            val name = sig.cleanFnName()
            fns.getOrPut(name) { mutableListOf() } += CrateFn(module + listOfNotNull(owner, name), module, sig)
        }

        override fun visitItem(i: Item) {
            if (itemHasDocOnlyCfg(i)) return
            when (i) {
                is Item.Fn -> {
                    addFn(i.sig)
                    visitBlock(i.block)
                }
                is Item.ItemType -> aliases.getOrPut(i.ident.cleanIdent()) { mutableListOf() } += module to i.ty
                is Item.Mod -> (i.content as? ModContent.Inline)?.items?.let { Collector(module + i.ident.cleanIdent()).visitAll(it) }
                is Item.Impl -> {
                    val methods = Collector(module, (unwrapSynType(i.selfType) as? SynType.Path)?.path?.lastIdentText())
                    for (fn in i.items.filterIsInstance<ImplItem.Fn>()) {
                        if (implItemHasDocOnlyCfg(fn)) continue
                        methods.addFn(fn.sig)
                        visitBlock(fn.block)
                    }
                }
                else -> {}
            }
        }
    }

    fun shapeOf(
        type: SynType,
        module: List<String>?,
        arguments: Map<String, TypeShape?> = emptyMap(),
    ): TypeShape? =
        when (val plain = unwrapSynType(type)) {
            is SynType.Reference -> shapeOf(plain.elem, module, arguments)
            is SynType.Tuple -> TypeShape.Tuple(plain.elems.toList().map { shapeOf(it, module, arguments) })
            is SynType.Path -> {
                val segments = plain.path.cleanIdentStrings()
                val name = segments.last()
                val argument =
                    (
                        plain.path.segments
                            .last()
                            ?.arguments as? PathArguments.AngleBracketed
                    )?.args
                        ?.toList()
                        ?.singleOrNull() as? GenericArgument.TypeArg
                when {
                    segments.size == 1 && name in arguments -> arguments[name]
                    name == "Option" && argument != null -> TypeShape.Optional(shapeOf(argument.type, module, arguments))
                    name == "Self" -> null
                    else -> {
                        val named = aliasesNamed(segments, module)
                        if (named.isEmpty()) TypeShape.Named(name) else named.mapTo(hashSetOf()) { (at, aliased) -> shapeOf(aliased, at) }.singleOrNull()
                    }
                }
            }
            else -> null
        }

    private fun aliasesNamed(segments: List<String>, module: List<String>?): List<Pair<List<String>, SynType>> {
        val named = aliases[segments.last()].orEmpty()
        if (segments.size == 1) return if (module == null) named else named.filter { it.first == module }
        val within = segments.dropLast(1).filterNot { it in RELATIVE }
        return named.filter { it.first.takeLast(within.size) == within }
    }

    /** The type of parameter [index] of the function that [call] names, where every function it can name agrees. */
    fun parameterOf(call: Expr.Path, index: Int, owner: String?, module: List<String>?): TypeShape? {
        val segments =
            call.path
                .cleanIdentStrings()
                .mapNotNull { if (it == "Self") owner else it }
                .filterNot { it in RELATIVE }
        val named = fns[segments.lastOrNull()].orEmpty().filter { it.path.takeLast(segments.size) == segments }
        val given =
            (
                call.path.segments
                    .last()
                    ?.arguments as? PathArguments.AngleBracketed
            )?.args
                ?.toList()
                ?.filter { it !is GenericArgument.LifetimeArg }
        return agreed(named) { fn ->
            val names =
                fn.sig.generics.params.toList().mapNotNull { param ->
                    (param as? GenericParam.TypeParam)?.ident?.cleanIdent() ?: (param as? GenericParam.ConstParam)?.ident?.cleanIdent()
                }
            val arguments =
                names.withIndex().associate { (at, name) ->
                    name to (given?.getOrNull(at) as? GenericArgument.TypeArg)?.let { shapeOf(it.type, module) }
                }
            parameter(fn, index, arguments)
        }
    }

    /** The type of parameter [index], after the receiver, of the crate's methods with this name. */
    fun parameterOfMethod(name: String, index: Int): TypeShape? =
        agreed(fns[name].orEmpty().filter { it.sig.hasSelfReceiver() }) { fn ->
            parameter(
                fn,
                index + 1,
                fn.sig.generics.params
                    .toList()
                    .mapNotNull { (it as? GenericParam.TypeParam)?.ident?.cleanIdent() }
                    .associateWith { null },
            )
        }

    private fun parameter(fn: CrateFn, index: Int, arguments: Map<String, TypeShape?>): TypeShape? =
        (
            fn.sig.inputs
                .toList()
                .getOrNull(index) as? FnArg.Typed
        )?.let { shapeOf(it.patType.ty, fn.module, arguments) }

    private fun agreed(candidates: List<CrateFn>, shape: (CrateFn) -> TypeShape?): TypeShape? =
        candidates.mapTo(hashSetOf(), shape).singleOrNull()

    fun hasFn(name: String): Boolean = name in fns

    private companion object {
        val RELATIVE = setOf("crate", "super", "self")
    }
}

/**
 * Walks the body of a function with the type that each expression has to be of, where its place tells: an argument has
 * its parameter's type, a tail its function's, and the value of a pattern the type that the names it binds are used as.
 */
internal class ExpectedTypes(
    private val types: CrateTypes,
    private val module: List<String>?,
    private val owner: String?,
    private val returned: TypeShape?,
    /** Whether the type of an expression that a pattern takes apart is wanted: finding it reads all uses of the pattern's names. */
    private val isWanted: (Expr) -> Boolean,
    private val tracked: String? = null,
    private val found: (Expr, TypeShape?) -> Unit,
) {
    private val children =
        object : Visit() {
            fun of(e: Expr) = super.visitExpr(e)

            override fun visitExpr(e: Expr) = expr(e, null)

            override fun visitBlock(b: Block) = block(b, null)

            override fun visitItem(i: Item) = Unit
        }

    fun block(block: Block, expected: TypeShape?) {
        val stmts = block.stmts.toList()
        for ((at, stmt) in stmts.withIndex()) {
            when (stmt) {
                is Stmt.Local -> {
                    stmt.init?.let { init ->
                        val type = (stmt.pat as? Pat.TypeAscription)?.let { types.shapeOf(it.ty, module) }
                        expr(init.expr, type ?: shapeFromPattern(init.expr, stmt.pat) { it.statements(stmts.drop(at + 1), expected) })
                        init.diverge?.let { expr(it.expr, null) }
                    }
                    if (binds(stmt.pat)) return
                }
                is Stmt.ExprStmt -> expr(stmt.expr, expected.takeIf { at == stmts.lastIndex && stmt.semiToken == null })
                is Stmt.MacroStmt, is Stmt.ItemStmt -> {}
            }
        }
    }

    private fun statements(stmts: List<Stmt>, expected: TypeShape?) =
        block(EMPTY_BLOCK.copy(stmts = stmts.toMutableList()), expected)

    private fun binds(pat: Pat): Boolean = tracked != null && patBindsRawIdent(pat, tracked)

    fun expr(e: Expr, expected: TypeShape?) {
        found(e, expected)
        when (e) {
            is Expr.Paren -> expr(e.expr, expected)
            is Expr.Group -> expr(e.expr, expected)
            is Expr.Reference -> expr(e.expr, expected)
            is Expr.Unsafe -> block(e.block, expected)
            is Expr.BlockExpr -> block(e.block, expected)
            is Expr.Return -> e.expr?.let { expr(it, returned) }
            is Expr.If -> {
                val condition = e.cond
                if (condition is Expr.Let) {
                    expr(condition.expr, shapeFromPattern(condition.expr, condition.pat) { it.block(e.thenBranch, expected) })
                    if (!binds(condition.pat)) block(e.thenBranch, expected)
                } else {
                    expr(condition, null)
                    block(e.thenBranch, expected)
                }
                e.elseBranch?.let { expr(it.expr, expected) }
            }
            is Expr.Match -> {
                expr(e.expr, e.arms.firstNotNullOfOrNull { arm -> shapeFromPattern(e.expr, arm.pat) { it.expr(arm.body, expected) }?.takeIf(TypeShape::isComplete) })
                e.arms.filterNot { binds(it.pat) }.forEach { expr(it.body, expected) }
            }
            is Expr.Tuple -> e.elems.toList().forEachIndexed { at, part -> expr(part, (expected as? TypeShape.Tuple)?.parts?.getOrNull(at)) }
            is Expr.Closure -> if (e.inputs.toList().none(::binds)) expr(e.body, null)
            is Expr.Call -> {
                val callee = e.func as? Expr.Path
                val args = e.args.toList()
                if (callee?.path?.lastIdentText() == "Some") {
                    expr(args.single(), (expected as? TypeShape.Optional)?.of)
                } else {
                    expr(e.func, null)
                    args.forEachIndexed { at, arg -> expr(arg, callee?.let { types.parameterOf(it, at, owner, module) }) }
                }
            }
            is Expr.MethodCall -> {
                expr(e.receiver, null)
                e.args.toList().forEachIndexed { at, arg -> expr(arg, types.parameterOfMethod(e.method.cleanIdent(), at)) }
            }
            else -> children.of(e)
        }
    }

    private fun shapeFromPattern(value: Expr, pat: Pat, scope: (ExpectedTypes) -> Unit): TypeShape? =
        if (isWanted(value) || (tracked != null && (value as? Expr.Path)?.path?.isIdent(tracked) == true)) shapeOf(pat, scope) else null

    /** The type that [pat] takes apart, from the types its names are used as in [scope]. */
    private fun shapeOf(pat: Pat, scope: (ExpectedTypes) -> Unit): TypeShape? =
        when (pat) {
            is Pat.Ident -> usedAs(pat.ident.cleanIdent(), scope)
            is Pat.TypeAscription -> types.shapeOf(pat.ty, module)
            is Pat.Reference -> shapeOf(pat.pat, scope)
            is Pat.PatParen -> shapeOf(pat.pat, scope)
            is Pat.Tuple -> TypeShape.Tuple(pat.elems.toList().map { shapeOf(it, scope) })
            is Pat.Struct -> TypeShape.Named(pat.path.lastIdentText().orEmpty())
            is Pat.TupleStruct ->
                if (pat.path.lastIdentText() == "Some") {
                    TypeShape.Optional(shapeOf(pat.elems.toList().single(), scope))
                } else {
                    TypeShape.Named(pat.path.lastIdentText().orEmpty())
                }
            else -> null
        }

    private fun usedAs(name: String, scope: (ExpectedTypes) -> Unit): TypeShape? {
        var used: TypeShape? = null
        scope(
            ExpectedTypes(types, module, owner, returned, { false }, name) { e, expected ->
                if (used == null && expected?.isComplete == true && (e as? Expr.Path)?.path?.isIdent(name) == true) used = expected
            },
        )
        return used
    }

    private companion object {
        val EMPTY_BLOCK = (SynAstFragmentParser.parseRawFile(lexTokenStreamOrNull("fn f() {}")!!)!!.items.single() as Item.Fn).block
    }
}
