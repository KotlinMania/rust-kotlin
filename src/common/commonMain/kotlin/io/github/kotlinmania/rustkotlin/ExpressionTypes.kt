package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.gen.Visit

/**
 * The types that rustc infers for the expressions of a file. The emitter asks for those that the text beside an
 * expression does not tell it. A body is only looked at when one of its expressions is asked for.
 */
internal class ExpressionTypes(
    private val crate: CompiledCrate,
    private val module: List<String>,
    file: File,
) {
    private class Body(
        val module: List<String>,
        find: () -> TypeInference,
    ) {
        val types: TypeInference by lazy(LazyThreadSafetyMode.NONE, find)
    }

    private val bodies = ExprMap<Body>()
    private val bodiesOfPatterns = LitMap<Body>()

    init {
        object : BodyVisitor(crate, module) {
            private var body: Body? = null

            override fun visitBody(tokens: TokenStream, types: () -> TypeInference, action: () -> Unit) {
                val outer = body
                body = Body(place.module, types)
                action()
                body = outer
            }

            override fun visitExpr(e: Expr) {
                body?.let { bodies[e] = it }
                super.visitExpr(e)
            }

            override fun visitPat(p: Pat) {
                if (p is Pat.Lit) body?.let { bodiesOfPatterns[p.lit] = it }
                super.visitPat(p)
            }
        }.visitFile(file)
    }

    fun typeOf(e: Expr): SynType? = find(e) { it.typeOf(e) }

    /** The type that the parameter has which [e] is the argument for, or the field that [e] is the value of. */
    fun expectedOf(e: Expr): SynType? = find(e) { it.expectedOf(e) }

    /** The function without a receiver that [e] names or calls, where it is one of an implementation in the crate. */
    fun implementationOf(e: Expr): ImplementedFunction? = bodies[e]?.types?.implementationOf(e)

    /** The `T` of an expression that is an `Option<T>` or a `Result<T, E>`. */
    fun payloadOf(e: Expr): SynType? =
        find(e) { types -> (types.typeOf(e) as? RustType.Named)?.takeIf { it.name in PAYLOADS }?.arguments?.first() }

    /** The type of what [lit], a literal of a pattern, is compared with. */
    fun comparedWith(lit: Lit): SynType? {
        val body = bodiesOfPatterns[lit] ?: return null
        return body.types.comparedWith(lit)?.let { crate.written(it, body.module, body.types) }
    }

    /** The type of what [closure] gives. */
    fun resultOf(closure: Expr.Closure): SynType? =
        find(closure) { types -> (types.typeOf(closure) as? RustType.Named)?.takeIf { it.name == RustType.FN }?.arguments?.last() }

    /** The type of the element at [index] of an expression that is a tuple. */
    fun elementOf(e: Expr, index: Int): SynType? =
        find(e) { types -> (types.typeOf(e) as? RustType.Named)?.takeIf { it.name == RustType.TUPLE }?.arguments?.getOrNull(index) }

    /** What `x.as_mut_ptr()` points to for [e], which is `x`. */
    fun pointeeOf(e: Expr): Pointee? {
        val types = bodies[e]?.types ?: return null
        val (fields, element) = types.pointeeOf(types.typeOf(e) ?: return null) ?: return null
        return Pointee(fields, find(e) { element } ?: return null, (types.known(element) as? RustType.Named)?.isParameter == true)
    }

    /** The item of the crate that [name] is in the module that the file is. */
    fun itemNamed(name: String): CrateItem? = crate.index.resolve(listOf(name), module)

    private fun find(e: Expr, part: (TypeInference) -> RustType?): SynType? {
        val body = bodies[e] ?: return null
        return part(body.types)?.let { crate.written(it, body.module, body.types) }
    }

    private companion object {
        val PAYLOADS = setOf("Option", "Result")
    }
}

/** The elements of type [element] that a pointer points to, which [fields] of a value hold, one in another. */
internal class Pointee(
    val fields: List<String>,
    val element: SynType,
    val isOfParameter: Boolean,
)

/** Visits each body of a file of [crate] with what finds the types in it. */
internal abstract class BodyVisitor(
    private val crate: CompiledCrate,
    module: List<String>,
) : Visit() {
    protected var place = Place(module)
        private set

    /** [action] visits what is inside the body. */
    protected abstract fun visitBody(tokens: TokenStream, types: () -> TypeInference, action: () -> Unit)

    private fun within(place: Place, action: () -> Unit) {
        val outer = this.place
        this.place = place
        action()
        this.place = outer
    }

    private fun visitFn(sig: Signature, block: Block, action: () -> Unit) {
        val at = place
        visitBody(block.toTokenStream(), { crate.typesIn(at, sig, block) }, action)
    }

    private fun visitValue(type: SynType, value: Expr, action: () -> Unit) {
        val at = place
        visitBody(value.toTokenStream(), { crate.typesIn(at, type, value) }, action)
    }

    override fun visitItemMod(i: Item.Mod) = within(place.inside(i.ident.cleanIdent())) { super.visitItemMod(i) }

    override fun visitItemImpl(i: Item.Impl) = within(place.of(i)) { super.visitItemImpl(i) }

    override fun visitItemFn(i: Item.Fn) = visitFn(i.sig, i.block) { super.visitItemFn(i) }

    override fun visitImplItemFn(i: ImplItem.Fn) = visitFn(i.sig, i.block) { super.visitImplItemFn(i) }

    override fun visitTraitItemFn(t: TraitItem.Fn) {
        visitFn(t.sig, t.default ?: return) { super.visitTraitItemFn(t) }
    }

    override fun visitItemConst(i: Item.Const) = visitValue(i.ty, i.expr) { super.visitItemConst(i) }

    override fun visitItemStatic(i: Item.Static) = visitValue(i.ty, i.expr) { super.visitItemStatic(i) }
}
