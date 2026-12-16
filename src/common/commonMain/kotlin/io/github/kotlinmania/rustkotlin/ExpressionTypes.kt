package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Path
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
    val module: List<String>,
    file: File,
) {
    private class Body(
        val module: List<String>,
        find: () -> TypeInference,
    ) {
        val types: TypeInference by lazy(LazyThreadSafetyMode.NONE, find)
    }

    /** Whether the constant [name] of the file is in one of those that need each other while they are initialized. */
    fun isInInitializationCycle(name: String): Boolean = TranslationSession.crateInference.isInInitializationCycle(module, name)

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

            override fun visitMacro(m: Macro) {
                crate.index.macroArguments
                    .listOf(m)
                    ?.listed()
                    ?.forEach(::visitExpr)
                super.visitMacro(m)
            }

            override fun visitPat(p: Pat) {
                if (p is Pat.Lit) body?.let { bodiesOfPatterns[p.lit] = it }
                super.visitPat(p)
            }
        }.visitFile(file)
    }

    fun typeOf(e: Expr): SynType? = find(e) { it.typeOf(e) }

    /** The expressions that [mac] is given, whose types are known here, or null where it does not take expressions. */
    fun argumentsOf(mac: Macro): List<Expr>? =
        crate.index.macroArguments
            .listOf(mac)
            ?.listed()

    /** The item of the crate that the type of [e] is. */
    fun itemOf(e: Expr): CrateItem? = (bodies[e]?.types?.typeOf(e) as? RustType.Named)?.item

    /** What the crate implements for the type [item]. */
    fun implementationsOf(item: CrateItem): List<Item> = crate.index.implsOf(item).map { it.item }

    /** The type of the value that [e], a `MaybeUninit`, is the memory for. */
    fun uninitializedOf(e: Expr): SynType? =
        find(e) { types ->
            types
                .typeOf(e)
                ?.let { types.known(it) as? RustType.Named }
                ?.takeIf { it.name == "MaybeUninit" }
                ?.arguments
                ?.firstOrNull()
        }

    /** Whether the crate gives values of [type] a `clone()` that makes something apart of the original. */
    fun hasOwnClone(type: SynType): Boolean = crate.index.hasOwnClone(type, module)

    /** Whether [e] is one of core's `NonZero` integers. */
    fun isNonZero(e: Expr): Boolean = (bodies[e]?.types?.typeOf(e) as? RustType.Named)?.name in RustType.NON_ZERO

    /** The type that the parameter has which [e] is the argument for, or the field that [e] is the value of. */
    fun expectedOf(e: Expr): SynType? = find(e) { it.expectedOf(e) }

    /** Whether [conversion] makes a borrow of an array, whose elements nothing lets it copy: they are of a type parameter. */
    fun onlyBorrows(conversion: Expr): Boolean {
        val types = bodies[conversion]?.types ?: return false
        val array = (types.typeOf(conversion) as? RustType.Named)?.arguments?.firstOrNull()?.let(types::known) as? RustType.Named ?: return false
        return array.name == RustType.ARRAY && types.isNeverCopied(array.arguments.first())
    }

    /** Whether [e] is a function whose arrays of integers are to be given as lists. */
    fun givesArrayForList(e: Expr): Boolean = bodies[e]?.types?.givesArrayForList(e) == true

    /** Whether the crate implements `ExactSizeIterator` for its type [name]. */
    fun hasExactSize(name: String): Boolean =
        crate.index.impls.any { impl ->
            impl.item.traitPath
                ?.path
                ?.lastCleanIdent() == "ExactSizeIterator" &&
                (impl.item.selfType as? SynType.Path)?.path?.lastKotlinTypeName() == name
        }

    /** Whether [e] is lent to a function that writes to it and makes it grow. */
    fun isLentToGrow(e: Expr): Boolean = bodies[e]?.types?.isLentToGrow(e) == true

    /** Whether [e] is given to a parameter that is an array of integers. */
    fun isTakenAsArray(e: Expr): Boolean = bodies[e]?.types?.isTakenAsArray(e) == true

    /** The type arguments of [path] that its Kotlin type has as the list they are turned into. */
    fun convertedArguments(path: Path): Set<Int> =
        crate.index
            .resolve(path.cleanIdentStrings(), module)
            ?.let(crate.index::convertedArguments)
            ?.keys
            .orEmpty()

    /** The function without a receiver that [e] names or calls, where it is one of an implementation in the crate. */
    fun implementationOf(e: Expr): ImplementedFunction? = bodies[e]?.types?.implementationOf(e)

    fun chosenMethodOf(e: Expr): ChosenMethod? = bodies[e]?.types?.chosenMethodOf(e)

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

    /**
     * The alias that [name], the last part of a type's name, can be here: none where the name is another type in this
     * module, or where the crate has a type of that name that it might be instead.
     */
    fun mayBeAlias(name: String): Boolean = itemNamed(name)?.let { it.item is Item.ItemType } ?: !crate.index.declaresType(name)

    /** Whether [name] is an alias here that takes no type arguments, as `type InputTooLongError = error::InputTooLongError<u64>`. */
    fun isWholeAlias(name: String): Boolean =
        (itemNamed(name)?.item as? Item.ItemType)
            ?.generics
            ?.params
            ?.toList()
            ?.isEmpty() == true

    /** The block for some architectures only that gives the type [owner] its [method]. */
    fun architectureImplOf(owner: String, method: String): CrateImpl? = crate.index.architectureImplOf(owner, method)

    /** Whether the type [owner] has a method [name] of its own, so that `owner.name()` is no trait's. */
    fun hasOwnMethod(owner: String, name: String): Boolean = itemNamed(owner)?.let { crate.index.hasOwnMethod(it, name) } == true

    /**
     * Whether the length or index [e] is made of constants and literals that are `usize`, which Kotlin has as `Int`,
     * and of [parameters], the constant parameters of this place in Kotlin, which as a length can be nothing else.
     */
    fun isUsizeConstant(e: Expr, parameters: Set<String>): Boolean =
        (typeOf(e) as? SynType.Path)?.path?.isIdent("usize") == true || isUsizeConstantOfTheFile(e, parameters)

    private fun isUsizeConstantOfTheFile(e: Expr, parameters: Set<String>): Boolean =
        when (e) {
            is Expr.Paren -> isUsizeConstant(e.expr, parameters)
            is Expr.Group -> isUsizeConstant(e.expr, parameters)
            is Expr.Lit -> (e.lit as? Lit.Int)?.value?.suffix() in setOf("", "usize")
            is Expr.Binary -> isUsizeConstant(e.left, parameters) && isUsizeConstant(e.right, parameters)
            is Expr.Path ->
                e.qself == null &&
                    (
                        e.path
                            .singleSegment()
                            ?.cleanIdent()
                            ?.let(::rustValueIdentToKotlin) in parameters || constantType(e.path.cleanIdentStrings())?.toTokenStream()?.toString() == "usize"
                    )
            else -> false
        }

    /** The type of the constant that [path] names, one of a module or of a type. */
    private fun constantType(path: List<String>): SynType? {
        when (val item = crate.index.resolve(path, module)?.item) {
            is Item.Const -> return item.ty
            null -> {}
            else -> return null
        }
        val owner = path.dropLast(1).ifEmpty { return null }.let { crate.index.resolve(it, module) } ?: return null
        return crate.index.implsOf(owner).firstNotNullOfOrNull { impl ->
            impl.item.items
                .filterIsInstance<ImplItem.Const>()
                .firstOrNull { it.ident.cleanIdent() == path.last() }
                ?.ty
        }
    }

    /** The item of the crate that [name] is in the module that the file is. */
    fun itemNamed(name: String): CrateItem? = crate.index.resolve(listOf(name), module)

    /** The item of the crate that [path] names here. */
    fun itemAt(path: Path): CrateItem? = crate.index.resolve(path.cleanIdentStrings(), module)

    /** Whether [owner] is an enum of the crate and [name] none of its variants, so that `owner::name` is a function. */
    fun isFunctionOfEnum(owner: String, name: String): Boolean {
        val enum = itemNamed(owner)?.item as? Item.Enum ?: return false
        return enum.variants.toList().none { it.ident.cleanIdent() == name }
    }

    /** Whether [e] is an `Option` of a slice. */
    fun isOptionalSlice(e: Expr): Boolean = optionalHead(e) in setOf(RustType.SLICE, RustType.MUT_SLICE)

    /** Whether [e] is an `Option` of a vector. */
    fun isOptionalVec(e: Expr): Boolean = optionalHead(e) == "Vec"

    /** The name of the type that [e] is an `Option` of. */
    private fun optionalHead(e: Expr): String? {
        val types = bodies[e]?.types ?: return null
        val option = (types.typeOf(e) as? RustType.Named)?.takeIf { it.name == "Option" } ?: return null
        return (option.arguments.firstOrNull()?.let(types::known) as? RustType.Named)?.name
    }

    /** The names of the integers that the function [e] takes and gives, where it turns one into another. */
    fun integerConversionOf(e: Expr): Pair<String, String>? {
        val types = bodies[e]?.types ?: return null
        val function = (types.typeOf(e) as? RustType.Named)?.takeIf { it.name == RustType.FN && it.arguments.size == 2 } ?: return null
        val (from, to) = function.arguments.map { (types.known(it) as? RustType.Named)?.name?.takeIf { name -> name in RustType.INTEGERS } ?: return null }
        return from to to
    }

    /** The type of what [e], an iterator of the standard library, gives, or null where it is something else. */
    fun itemOfIterator(e: Expr): SynType? =
        find(e) { types -> (types.typeOf(e) as? RustType.Named)?.takeIf { it.name == RustType.ITERATOR }?.arguments?.first() }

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
        visitBody(block.toTokenStream(), { crate.typesIn(at, sig, block) }) { within(at.declaring(block), action) }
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
