package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Field
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PathSegmentList
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.QSelf
import io.github.kotlinmania.syn.RangeLimits
import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.token.PathSep

/** A type as inference sees it: a reference is what it points at, and the length of an array is a type of its own. */
internal sealed class RustType {
    /** A type that nothing has told yet. */
    class Unknown : RustType() {
        var known: RustType? = null
        val waiting = mutableListOf<(RustType) -> Unit>()
    }

    /** A named type with its arguments. Tuples, arrays, slices and functions have the names below. */
    class Named(
        val name: String,
        val arguments: List<RustType>,
        val item: CrateItem? = null,
        /** Whether this is a type parameter of the body itself. */
        val isParameter: Boolean = false,
    ) : RustType()

    /** The value of a const argument, as [module] writes it, or a generic parameter of the function itself. */
    class Constant(
        val expr: Expr,
        val module: List<String>?,
    ) : RustType()

    companion object {
        const val TUPLE = "()"
        const val ARRAY = "[;]"
        const val SLICE = "[]"
        const val MUT_SLICE = "&mut []"
        const val POINTER = "*const"
        const val MUT_POINTER = "*mut"
        const val FN = "fn"
        const val ITERATOR = "Iterator"

        val INTEGERS = listOf("8", "16", "32", "64", "128", "size").flatMap { listOf("u$it", "i$it") }

        /** The integer that each of the types has which are named [prefix] and an integer's name, as `NonZeroU32` is. */
        fun ofIntegers(prefix: String): Map<String, String> = INTEGERS.associateBy { prefix + it.replaceFirstChar(Char::uppercase) }

        val NON_ZERO = ofIntegers("NonZero")
    }
}

/** What the names of a signature or a body stand for where it is read. */
internal class TypeScope(
    val module: List<String>,
    val names: Map<String, RustType> = emptyMap(),
    val self: RustType? = null,
    val associated: Map<String, SynType> = emptyMap(),
    /** What the functions around this place declare in their bodies. */
    val declared: Map<String, CrateItem> = emptyMap(),
    /** The traits that the type parameters of this place implement. */
    val bounds: Map<String, List<Path>> = emptyMap(),
    /** The type parameters whose arrays Kotlin has as lists, for it does not know their elements. */
    val listed: Set<String> = emptySet(),
) {
    fun with(more: Map<String, RustType>) = TypeScope(module, names + more, self, associated, declared, bounds, listed)

    fun listing(parameters: List<String>) = TypeScope(module, names, self, associated, declared, bounds, parameters.toSet())
}

/** The generic arguments that one mention of an item is compiled with, by parameter. */
internal class Instantiation(
    val generics: Generics,
    val arguments: Map<String, RustType>,
    val item: CrateItem? = null,
)

/**
 * Finds the types of the expressions of one body as rustc does, by unifying what each place says of them.
 *
 * The crate's own items tell their types. Of the standard library only the methods that pass an element or a length on
 * are known; what the others give stays unknown, and so does all that nothing else tells.
 */
internal class TypeInference(
    private val crate: CrateIndex,
    private val scope: TypeScope,
    /** What `return` gives a value of: the result of the body, or of the closure that is being read. */
    private var returned: RustType,
) {
    /** The generic arguments of each path, method call and struct expression that names an item of the crate. */
    val instantiations = ExprMap<Instantiation>()

    /** The instantiations of the types that own the function a path names: `PartialBlock` of `PartialBlock::new`. */
    val ownerInstantiations = ExprMap<Instantiation>()

    /** The calls of the methods of [CrateIndex.arrayMethods]. */
    val arrayCalls = ExprMap<ArrayCall>()
    private val types = ExprMap<RustType>()

    /** The type of what each literal of a pattern is compared with. */
    private val compared = LitMap<RustType>()

    /** The type that the parameter has which each argument is given to. */
    private val expected = ExprMap<RustType>()

    /** The function that each path names, or method call calls, and the module that declares it. */
    private val signatures = ExprMap<Pair<Signature, List<String>>>()

    private val lentToGrow = ExprMap<Boolean>()

    /** Whether [e] is the argument for an `&mut T` whose `T: AsMut<[u8]> + Extend<&u8>` is written to and grows. */
    fun isLentToGrow(e: Expr): Boolean = lentToGrow[e] == true

    private val takenAsArray = ExprMap<Boolean>()

    /** Whether [e] is the argument for a parameter that is an array of integers, and not of what a type parameter stands for. */
    fun isTakenAsArray(e: Expr): Boolean = takenAsArray[e] == true

    private val takenForArrays = ExprMap<Boolean>()

    /**
     * Whether [e] is a function that gives an array of integers, for a parameter whose function gives arrays of
     * what a type parameter stands for.
     */
    fun givesArrayForList(e: Expr): Boolean {
        if (takenForArrays[e] != true) return false
        val given =
            (typeOf(e) as? RustType.Named)
                ?.takeIf { it.name == RustType.FN }
                ?.arguments
                ?.last()
                ?.let(::known) as? RustType.Named
        return given?.name == RustType.ARRAY && (known(given.arguments.first()) as? RustType.Named)?.name in RustType.INTEGERS
    }

    /** What an array has that the functions give which [sig] takes as a [type], a type parameter. */
    private fun givenElement(type: SynType, sig: Signature): SynType? {
        val name = (type as? SynType.Path)?.path?.singleSegment()?.cleanIdent() ?: return null
        val function =
            sig.generics.boundsOf(name).firstNotNullOfOrNull { it.segments.last()?.arguments as? PathArguments.Parenthesized }
        return ((function?.output as? ReturnType.TypeReturn)?.ty as? SynType.Array)?.elem
    }

    private fun noteArrays(called: Expr, arguments: List<Expr>) {
        val (sig, module) = signatures[called] ?: return
        val parameters = sig.inputs.toList().filterIsInstance<FnArg.Typed>()
        for ((parameter, argument) in parameters.zip(arguments.takeLast(parameters.size))) {
            val own = ((parameter.patType.ty as? SynType.Reference)?.elem as? SynType.Path)?.path?.singleSegment()?.cleanIdent()
            val bounds = own?.let(sig.generics::boundsOf).orEmpty().map { it.lastCleanIdent() }
            if ("AsMut" in bounds && "Extend" in bounds) lentToGrow[argument] = true
            givenElement(parameter.patType.ty, sig)?.let { element ->
                takenForArrays[argument] = (known(typeOf(element, TypeScope(module))) as? RustType.Named)?.name !in RustType.INTEGERS
            }
            val array = (known(typeOf(parameter.patType.ty, TypeScope(module))) as? RustType.Named)?.takeIf { it.name == RustType.ARRAY } ?: continue
            if ((known(array.arguments.first()) as? RustType.Named)?.name in RustType.INTEGERS) takenAsArray[argument] = true
        }
    }

    /** For each function that is named or called: the trait that each parameter asks for, where it is an `impl Trait`. */
    val asked = ExprMap<List<CrateItem?>>()

    /** What each function that is called makes with `collect()` of a type parameter `B: FromIterator<u8>`, which only the caller knows. */
    val collected = ExprMap<List<RustType>>()

    /** The types that `size_of::<T>()` and `align_of::<T>()` are asked about. */
    val measured = ExprMap<RustType>()

    /** The arguments of the function that [called] names or calls that are functions of its own type parameters. */
    fun functionsOfOwnTypes(called: Expr): Set<Int> = signatures[called]?.first?.functionsOfOwnTypes().orEmpty()

    private fun askedOf(type: SynType, module: List<String>): CrateItem? =
        (type as? SynType.ImplTrait)
            ?.bounds
            ?.toList()
            ?.filterIsInstance<TypeParamBound.Trait>()
            ?.singleOrNull()
            ?.let { crate.resolve(it.path.cleanIdentStrings(), module) }

    /** The element that `x.as_mut_ptr()` points to for an `x` of [type], and the fields of `x` that lead to what holds it. */
    fun pointeeOf(type: RustType): Pair<List<String>, RustType>? {
        val holder = known(type) as? RustType.Named ?: return null
        if (holder.name in SEQUENCES && holder.item == null) return emptyList<String>() to holder.arguments.first()
        if (holder.name in POINTERS && holder.item == null) return emptyList<String>() to holder.arguments.first()
        val struct = holder.item?.item as? Item.Struct ?: return null
        val method =
            crate
                .implsOf(holder.item)
                .flatMap { it.item.items }
                .filterIsInstance<ImplItem.Fn>()
                .firstOrNull { it.sig.cleanFnName() == "as_mut_ptr" } ?: return null
        val field = POINTER_OF_FIELD.matchEntire(method.block.toTokenStream().toString())?.groupValues?.get(1) ?: return null
        val arguments =
            struct.generics
                .parameterNames()
                .zip(holder.arguments)
                .toMap()
        val (_, declared) =
            struct.fields
                .toList()
                .withIndex()
                .firstOrNull { (at, one) -> one.nameAt(at) == field } ?: return null
        val (fields, element) = pointeeOf(typeOf(declared.ty, TypeScope(holder.item.module, arguments, holder))) ?: return null
        return (listOf(field) + fields) to element
    }

    /** What implements [trait] for a slice or a tuple of [type], and the types that its parameters are then. */
    fun shapeOf(type: RustType, trait: CrateItem): Pair<CrateShape, Map<String, RustType>>? {
        val given = known(type) as? RustType.Named ?: return null
        if (given.item != null || given.isParameter) return null
        return crate
            .shapesOf(trait)
            .mapNotNull { shape ->
                val names = instantiate((shape.struct.item as Item.Struct).generics, emptyList(), scope, shape.struct.module)
                val held = typeOf(shape.held, TypeScope(shape.struct.module, names))
                Triple(shape, names, held).takeIf { accepts(held, given) }
            }.singleOrNull()
            ?.let { (shape, names, held) ->
                unify(held, given)
                shape to names
            }
    }

    private class ImplementedCall(
        val self: RustType,
        val parameters: List<RustType>,
        val candidates: List<Pair<CrateImpl, Signature>>,
    )

    /** What is known of each call of a function that implementations of the crate have. */
    private val implemented = ExprMap<ImplementedCall>()

    /** The implementations of one trait that a call's result decides between. */
    private val chosenMethods = ExprMap<ChosenMethod>()
    private var locals: Map<String, RustType> = emptyMap()

    /** The functions and constants that the blocks around the current place declare. */
    private var declaredInBlocks: Map<String, CrateItem> = scope.declared

    fun typeOf(e: Expr): RustType? = types[e]?.let(::known)

    /** Whether [type] is a type parameter of this place that is not `Copy`, so that an array of it is never copied. */
    fun isNeverCopied(type: RustType): Boolean {
        val parameter = (known(type) as? RustType.Named)?.takeIf { it.isParameter } ?: return false
        return scope.bounds[parameter.name].orEmpty().none { it.lastCleanIdent() == "Copy" }
    }

    fun expectedOf(e: Expr): RustType? = expected[e]?.let(::known)

    fun comparedWith(lit: Lit): RustType? = compared[lit]?.let(::known)

    fun chosenMethodOf(e: Expr): ChosenMethod? = chosenMethods[e]

    /** The function without a receiver that [e] names or calls, by what is known of its types when all of the body is read. */
    fun implementationOf(e: Expr): ImplementedFunction? {
        val call = implemented[e] ?: return null
        return call.candidates
            .singleOrNull { (impl, sig) -> isCalled(impl, sig, known(call.self) as? RustType.Named ?: return null, call.parameters, call.self) }
            ?.let { (impl, sig) -> ImplementedFunction(impl, sig.cleanFnName()) }
    }

    fun known(type: RustType): RustType {
        var at = type
        while (at is RustType.Unknown) at = at.known ?: return at
        return at
    }

    private fun named(name: String, vararg arguments: RustType) = RustType.Named(name, arguments.toList())

    private fun unknown() = RustType.Unknown()

    /** Runs [action] with the type that [type] turns out to be. */
    private fun whenKnown(type: RustType, action: (RustType.Named) -> Unit) {
        when (val now = known(type)) {
            is RustType.Unknown -> now.waiting += { if (it is RustType.Named) action(it) }
            is RustType.Named -> action(now)
            is RustType.Constant -> {}
        }
    }

    fun unify(a: RustType, b: RustType) {
        val left = known(a)
        val right = known(b)
        if (left === right) return
        when {
            left is RustType.Unknown -> bind(left, right)
            right is RustType.Unknown -> bind(right, left)
            left is RustType.Named && right is RustType.Named ->
                when {
                    left.item?.path != right.item?.path -> {}
                    left.name == right.name && left.arguments.size == right.arguments.size ->
                        left.arguments.zip(right.arguments).forEach { (x, y) -> unify(x, y) }
                    left.name in SEQUENCES && right.name in SEQUENCES -> left.arguments.zip(right.arguments).forEach { (x, y) -> unify(x, y) }
                    left.name in POINTERS && right.name in POINTERS -> unify(left.arguments.first(), right.arguments.first())
                }
        }
    }

    private fun bind(unknown: RustType.Unknown, to: RustType) {
        if (contains(to, unknown)) return
        unknown.known = to
        val waiting = unknown.waiting.toList()
        unknown.waiting.clear()
        when (to) {
            is RustType.Unknown -> to.waiting += waiting
            else -> waiting.forEach { it(to) }
        }
    }

    private fun contains(type: RustType, unknown: RustType.Unknown): Boolean =
        when (val now = known(type)) {
            is RustType.Unknown -> now === unknown
            is RustType.Named -> now.arguments.any { contains(it, unknown) }
            is RustType.Constant -> false
        }

    // Types as they are written.

    fun typeOf(type: SynType, scope: TypeScope): RustType =
        when (val plain = unwrapSynType(type)) {
            is SynType.Reference -> referenceTo(typeOf(plain.elem, scope), plain.mutability != null)
            is SynType.Ptr -> named(if (plain.mutability is PointerMutability.Mut) RustType.MUT_POINTER else RustType.POINTER, typeOf(plain.elem, scope))
            is SynType.Array -> {
                val element = (plain.elem as? SynType.Path)?.path?.singleSegment()?.cleanIdent()
                named(if (element in scope.listed) RustType.SLICE else RustType.ARRAY, typeOf(plain.elem, scope), constant(plain.len, scope))
            }
            is SynType.Slice -> named(RustType.SLICE, typeOf(plain.elem, scope))
            is SynType.Tuple -> RustType.Named(RustType.TUPLE, plain.elems.toList().map { typeOf(it, scope) })
            is SynType.FnPtr -> RustType.Named(RustType.FN, plain.inputs.toList().map { typeOf(it.ty, scope) } + typeOf(plain.output, scope))
            is SynType.ImplTrait -> plain.asWrittenSlice()?.let { typeOf(it, scope) } ?: fnBound(plain.bounds.toList(), scope) ?: implementor(plain.bounds.toList(), scope)
            is SynType.TraitObject -> fnBound(plain.bounds.toList(), scope) ?: objectOf(plain.bounds.toList(), scope) ?: unknown()
            is SynType.Path -> plain.qself?.let { projection(typeOf(it.ty, scope), it, plain.path, scope) } ?: typeAt(plain.path, scope, isType = true)
            else -> unknown()
        }

    /** `<(A, B) as Trait>::Output`: what the implementation of the trait for [self] says, once [self] is known. */
    private fun projection(self: RustType, qself: QSelf, path: Path, scope: TypeScope): RustType {
        val segments = path.cleanIdentStrings()
        val result = unknown()
        if (qself.position != segments.size - 1) return result
        val trait = crate.resolve(segments.dropLast(1), scope.module)?.path ?: return result
        whenComplete(self) {
            val chosen =
                crate.impls.singleOrNull { impl ->
                    val of =
                        impl.item.traitPath
                            ?.path
                            ?.cleanIdentStrings()
                    of?.last() == trait.last() && crate.resolve(of, impl.module)?.path == trait && accepts(selfOf(impl).first, self)
                } ?: return@whenComplete
            val (own, names) = selfOf(chosen)
            unify(own, self)
            chosen.item.associatedTypes()[segments.last()]?.let { unify(result, typeOf(it, implScope(chosen, own, names))) }
        }
        return result
    }

    /** Runs [action] once every part of [type] is known. */
    private fun whenComplete(type: RustType, action: () -> Unit) {
        val missing = missingIn(type)
        if (missing == null) action() else missing.waiting += { whenComplete(type, action) }
    }

    private fun missingIn(type: RustType): RustType.Unknown? =
        when (val now = known(type)) {
            is RustType.Unknown -> now
            is RustType.Named -> now.arguments.firstNotNullOfOrNull(::missingIn)
            is RustType.Constant -> null
        }

    /** What a reference to [type] is: a slice tells whether it is written through, and all else is what it is. */
    private fun referenceTo(type: RustType, isMutable: Boolean): RustType {
        val of = known(type) as? RustType.Named ?: return type
        val name = if (isMutable) RustType.MUT_SLICE else RustType.SLICE
        return if (of.name in SLICES && of.name != name) RustType.Named(name, of.arguments) else type
    }

    fun typeOf(output: ReturnType, scope: TypeScope): RustType =
        extractReturnSynType(output)?.let { typeOf(it, scope) } ?: named(RustType.TUPLE)

    /** The `dyn Trait` of a trait of the crate that has no parameters, named as the trait. */
    private fun objectOf(bounds: List<TypeParamBound>, scope: TypeScope): RustType? {
        val path = bounds.firstNotNullOfOrNull { (it as? TypeParamBound.Trait)?.path } ?: return null
        val trait = itemAt(path.cleanIdentStrings(), scope.module) ?: return null
        val declared = trait.item as? Item.Trait ?: return null
        return if (declared.generics.parameterNames().isEmpty()) nominal(trait, emptyMap()) else null
    }

    /**
     * The type that is given for an `impl Trait<Limb>`. Where the crate implements the trait in one way for such a type, that
     * tells what is open in it: `(&mut [Limb], &[_])` is a pair of `Limb`s by `impl<T, RA> Slices<T> for (RA, &[T])`.
     */
    private fun implementor(bounds: List<TypeParamBound>, scope: TypeScope): RustType = unknown().also { implements(it, bounds, scope) }

    /**
     * What the [bounds] of [given] tell of it: `My(2)` is a `My<usize>` for an `L: KeyType` where that is the one `My` which
     * implements `KeyType`.
     */
    private fun implements(given: RustType, bounds: List<TypeParamBound>, scope: TypeScope) {
        for (path in bounds.mapNotNull { (it as? TypeParamBound.Trait)?.path }) {
            val trait = itemAt(path.cleanIdentStrings(), scope.module)?.takeIf { it.item is Item.Trait } ?: continue
            whenKnown(given) { type ->
                if (missingIn(type) == null) return@whenKnown
                val implementations =
                    crate.impls.filter { impl ->
                        val implemented = impl.item.traitPath?.path ?: return@filter false
                        crate.resolve(implemented.cleanIdentStrings(), impl.module)?.path == trait.path && accepts(selfOf(impl).first, type)
                    }
                val chosen = implementations.singleOrNull() ?: return@whenKnown
                val (self, names) = selfOf(chosen)
                val implemented =
                    argumentsOf(
                        chosen.item.traitPath!!
                            .path.segments
                            .last()
                            ?.arguments,
                    )
                val asked = argumentsOf(path.segments.last()?.arguments)
                val within = implScope(chosen, self, names)
                for ((wanted, own) in asked.zip(implemented)) {
                    if (wanted is GenericArgument.TypeArg && own is GenericArgument.TypeArg) unify(typeOf(own.type, within), typeOf(wanted.type, scope))
                }
                unify(self, type)
            }
        }
    }

    private fun fnBound(bounds: List<TypeParamBound>, scope: TypeScope): RustType? {
        for (bound in bounds) {
            val segment = (bound as? TypeParamBound.Trait)?.path?.segments?.last() ?: continue
            val arguments = segment.arguments as? PathArguments.Parenthesized ?: continue
            return RustType.Named(RustType.FN, arguments.inputs.toList().map { typeOf(it.ty, scope) } + typeOf(arguments.output, scope))
        }
        return null
    }

    private fun constant(expr: Expr, scope: TypeScope): RustType {
        val plain =
            (expr as? Expr.BlockExpr)
                ?.block
                ?.stmts
                ?.singleOrNull()
                ?.let { (it as? Stmt.ExprStmt)?.expr } ?: expr
        val name = (plain as? Expr.Path)?.path?.singleSegment()?.cleanIdent()
        return scope.names[name] ?: if (plain is Expr.Infer) unknown() else RustType.Constant(measuredInteger(plain, scope) ?: plain, scope.module)
    }

    /** `size_of::<u32>()` for `size_of::<Wrapping<u32>>()`, whose value is an object to Kotlin. */
    private fun measuredInteger(e: Expr, scope: TypeScope): Expr? {
        val function = ((e as? Expr.Call)?.func as? Expr.Path)?.path?.takeIf { it.lastCleanIdent() in SIZES } ?: return null
        val type =
            function.segments
                .last()
                ?.arguments
                ?.firstAngleTypeArg()
                ?.takeUnless { it is SynType.Reference } ?: return null
        return heldInteger(typeOf(type, scope))?.let { parseRustExpr("${function.cleanIdentStrings().joinToString("::")}::<$it>()") }
    }

    /** The integer that a value of [type] is in memory, where [type] is another type than that. */
    fun heldInteger(type: RustType): String? = integerInMemory(type)?.takeIf { (known(type) as RustType.Named).let { own -> own.item != null || own.name in HOLDERS || own.name in ATOMICS } }

    /** The item that [segments] name in [module], which a block around this place may declare. */
    private fun itemAt(segments: List<String>, module: List<String>): CrateItem? =
        segments.singleOrNull()?.takeIf { module == scope.module }?.let(declaredInBlocks::get) ?: crate.resolve(segments, module)

    /** The type that [path] names. Where it [isType], and not the owner of a function, what it leaves out is the default. */
    private fun typeAt(path: Path, scope: TypeScope, isType: Boolean = false): RustType {
        val segments = path.cleanIdentStrings()
        val first = segments.first()
        if (segments.size == 1) scope.names[first]?.let { return it }
        if (first == "Self") {
            if (segments.size == 1) return scope.self ?: unknown()
            return scope.associated[segments[1]]?.takeIf { segments.size == 2 }?.let { typeOf(it, scope) } ?: unknown()
        }
        scope.names[first]?.let { return associatedWhenKnown(it, segments[1]) }
        val written = argumentsOf(path.segments.last()?.arguments)
        val item = itemAt(segments, scope.module)
        return when (val declared = item?.item) {
            is Item.ItemType -> {
                val arguments = instantiate(declared.generics, written, scope, item.module, withDefaults = isType)
                typeOf(declared.ty, TypeScope(item.module, arguments))
            }
            is Item.Struct -> nominal(item, instantiate(declared.generics, written, scope, item.module, withDefaults = isType))
            is Item.Enum -> nominal(item, instantiate(declared.generics, written, scope, item.module, withDefaults = isType))
            is Item.Union -> nominal(item, instantiate(declared.generics, written, scope, item.module, withDefaults = isType))
            is Item.Trait -> unknown()
            else ->
                RustType.Named(
                    crate.externalLeafName(segments, scope.module) ?: segments.last(),
                    written.mapNotNull { argument ->
                        when (argument) {
                            is GenericArgument.TypeArg -> typeOf(argument.type, scope)
                            is GenericArgument.ConstArg -> constant(argument.expr, scope)
                            else -> null
                        }
                    },
                )
        }
    }

    /** `E::Output` of a parameter that stands for [type]: what the one implementation that names it says. */
    private fun associatedWhenKnown(type: RustType, name: String): RustType {
        val result = unknown()
        whenKnown(type) { of -> of.item?.let { associatedOf(it, of, name) }?.let { unify(result, it) } }
        return result
    }

    /** The type [item] with [arguments]. One that its functions only turn into a slice is that slice, as it is in Kotlin. */
    private fun nominal(item: CrateItem, arguments: Map<String, RustType>): RustType.Named {
        val given = arguments.values.toMutableList()
        for ((at, conversion) in crate.convertedArguments(item)) {
            val (target, module) = conversion
            val now = known(given.getOrNull(at) ?: continue)
            if (now is RustType.Named && now.isParameter) continue
            val converted = typeOf(target, TypeScope(module))
            if (now is RustType.Unknown) unify(now, converted) else given[at] = converted
        }
        return RustType.Named(item.path.last(), given, item)
    }

    private fun argumentsOf(arguments: PathArguments?): List<GenericArgument> =
        (arguments as? PathArguments.AngleBracketed)
            ?.args
            ?.toList()
            .orEmpty()
            .filter { it !is GenericArgument.LifetimeArg }

    /** A type for each parameter of [generics]: what [written] says in [scope], or else what is still to be found. */
    private fun instantiate(
        generics: Generics,
        written: List<GenericArgument>,
        scope: TypeScope,
        module: List<String>,
        outer: Map<String, RustType> = emptyMap(),
        self: RustType? = null,
        withDefaults: Boolean = false,
    ): Map<String, RustType> {
        val arguments = linkedMapOf<String, RustType>()
        for ((at, parameter) in generics.params
            .toList()
            .filter { it !is GenericParam.LifetimeParam }
            .withIndex()) {
            val given = written.getOrNull(at)
            when (parameter) {
                is GenericParam.ConstParam ->
                    arguments[parameter.ident.cleanIdent()] =
                        when (given) {
                            is GenericArgument.ConstArg -> constant(given.expr, scope).also { types[given.expr] = typeOf(parameter.ty, TypeScope(module)) }
                            is GenericArgument.TypeArg -> constantNamed(given.type, scope)
                            else -> unknown()
                        }
                is GenericParam.TypeParam ->
                    arguments[parameter.ident.cleanIdent()] =
                        (given as? GenericArgument.TypeArg)?.let { typeOf(it.type, scope) }
                            ?: parameter.default?.takeIf { withDefaults }?.let { typeOf(it.type, TypeScope(module, outer + arguments, self)) }
                            ?: unknown()
                else -> {}
            }
        }
        val within = TypeScope(module, outer + arguments, self)
        for (parameter in generics.params.toList()) {
            if (parameter !is GenericParam.TypeParam) continue
            val argument = arguments.getValue(parameter.ident.cleanIdent())
            fnBound(parameter.bounds.toList(), within)?.let { unify(argument, it) }
            implements(argument, parameter.bounds.toList(), within)
        }
        for (predicate in generics.whereClause
            ?.predicates
            ?.toList()
            .orEmpty()) {
            if (predicate !is WherePredicate.TypePredicate) continue
            val name = (predicate.boundedTy as? SynType.Path)?.path?.singleSegment()?.cleanIdent()
            val bounded = within.names[name] ?: continue
            fnBound(predicate.bounds.toList(), within)?.let { unify(bounded, it) }
            implements(bounded, predicate.bounds.toList(), within)
        }
        return arguments
    }

    /** `BLOCK_LEN` of `AsChunks<u8, BLOCK_LEN>`, which is read as a type until its parameter is known. */
    private fun constantNamed(type: SynType, scope: TypeScope): RustType {
        val path = (type as? SynType.Path)?.path ?: return unknown()
        return scope.names[path.singleSegment()?.cleanIdent()]
            ?: RustType.Constant(Expr.Path(attrs = mutableListOf(), qself = null, path = path), scope.module)
    }

    // Statements and patterns.

    /** Finds the types of [block], the body of a function whose parameters [inputs] have the types of the signature. */
    fun body(inputs: List<FnArg>, block: Block) {
        for (input in inputs) {
            when (input) {
                is FnArg.Typed -> bind(input.patType.pat, typeOf(input.patType.ty, scope))
                is FnArg.Receiver -> scope.self?.let { locals = locals + ("self" to it) }
            }
        }
        unify(returned, block(block))
    }

    private fun <T> scoped(action: () -> T): T {
        val outer = locals
        val outerItems = declaredInBlocks
        return action().also {
            locals = outer
            declaredInBlocks = outerItems
        }
    }

    private fun block(block: Block): RustType =
        scoped {
            var last: RustType = named(RustType.TUPLE)
            val stmts = block.stmts.toList()
            declaredInBlocks = declaredInBlocks + block.declaredItems(scope.module)
            for ((at, stmt) in stmts.withIndex()) {
                last = named(RustType.TUPLE)
                when (stmt) {
                    is Stmt.Local -> {
                        if (isDocOnlyCfgAttribute(stmt.attrs)) continue
                        val type = unknown()
                        (stmt.pat as? Pat.TypeAscription)?.let { unify(type, typeOf(it.ty, scope)) }
                        stmt.init?.let { init ->
                            unify(type, expr(init.expr))
                            init.diverge?.let { expr(it.expr) }
                        }
                        bind(stmt.pat, type)
                    }
                    is Stmt.ExprStmt -> {
                        if ((stmt.expr as? Expr.BlockExpr)?.attrs?.let(::isDocOnlyCfgAttribute) == true) continue
                        val type = expr(stmt.expr)
                        last = if (at == stmts.lastIndex && stmt.semiToken == null && !diverges(stmt.expr)) type else unknown()
                    }
                    is Stmt.MacroStmt -> {
                        if (isDocOnlyCfgAttribute(stmt.attrs)) continue
                        val type = macro(stmt.mac)
                        last = if (at == stmts.lastIndex && stmt.semiToken == null) type else unknown()
                    }
                    is Stmt.ItemStmt -> {}
                }
            }
            last
        }

    private fun diverges(e: Expr): Boolean = e is Expr.Return || e is Expr.Break || e is Expr.Continue

    private fun bind(pat: Pat, type: RustType) {
        when (pat) {
            is Pat.Ident -> {
                if (pat.ident
                        .cleanIdent()
                        .first()
                        .isUpperCase() && pat.subpat == null
                ) {
                    return
                }
                locals = locals + (pat.ident.cleanIdent() to type)
                pat.subpat?.let { bind(it, type) }
            }
            is Pat.TypeAscription -> {
                unify(type, typeOf(pat.ty, scope))
                bind(pat.pat, type)
            }
            is Pat.Lit -> compared[pat.lit] = type
            is Pat.Reference -> bind(pat.pat, type)
            is Pat.PatParen -> bind(pat.pat, type)
            is Pat.Guard -> bind(pat.pat, type)
            is Pat.Or -> pat.cases.toList().forEach { bind(it, type) }
            is Pat.Tuple -> {
                val elems = pat.elems.toList()
                val parts = elems.map { unknown() }
                if (elems.none { it is Pat.Rest }) unify(type, RustType.Named(RustType.TUPLE, parts))
                elems.zip(parts).forEach { (elem, part) -> bind(elem, part) }
            }
            is Pat.Slice -> {
                val elem = unknown()
                unify(type, named(RustType.SLICE, elem))
                for (part in pat.elems.toList()) {
                    if ((part as? Pat.Ident)?.subpat is Pat.Rest) bind(part, named(RustType.SLICE, elem)) else bind(part, elem)
                }
            }
            is Pat.TupleStruct -> {
                val parts = constructor(pat.path, null)
                val elems = pat.elems.toList()
                if (parts == null || parts.arguments.size != elems.size + 1) {
                    elems.forEach { bind(it, unknown()) }
                } else {
                    unify(type, parts.arguments.last())
                    elems.zip(parts.arguments).forEach { (elem, part) -> bind(elem, part) }
                }
            }
            is Pat.Struct -> {
                val (own, fields) = structure(pat.path, null) ?: (unknown() to emptyMap())
                unify(type, own)
                for (field in pat.fields.toList()) bind(field.pat, fields[nameOf(field.member)] ?: unknown())
            }
            else -> {}
        }
    }

    private fun nameOf(member: Member): String =
        when (member) {
            is Member.Named -> member.ident.cleanIdent()
            is Member.Unnamed -> member.index.index.toString()
        }

    // Expressions.

    fun expr(e: Expr, expected: RustType): RustType = expr(e).also { unify(expected, it) }

    private fun expr(e: Expr): RustType {
        val type = find(e)
        types[e] = type
        return type
    }

    private fun find(e: Expr): RustType =
        when (e) {
            is Expr.Paren -> expr(e.expr)
            is Expr.Group -> expr(e.expr)
            is Expr.Reference -> referenceTo(expr(e.expr), e.mutability != null)
            is Expr.Unsafe -> block(e.block)
            is Expr.BlockExpr -> block(e.block)
            is Expr.Const -> block(e.block)
            is Expr.Lit -> literal(e.lit)
            is Expr.Tuple -> RustType.Named(RustType.TUPLE, e.elems.toList().map(::expr))
            is Expr.Array -> {
                val elem = unknown()
                e.elems.toList().forEach { unify(elem, expr(it)) }
                named(RustType.ARRAY, elem, RustType.Constant(integer(e.elems.size), null))
            }
            is Expr.Repeat -> {
                if (e.len !is Expr.Infer) unify(expr(e.len), named("usize"))
                named(RustType.ARRAY, expr(e.expr), constant(e.len, scope))
            }
            is Expr.Path -> path(e)
            is Expr.Call -> call(e)
            is Expr.MethodCall -> {
                val receiver = expr(e.receiver)
                val arguments = e.args.toList().map(::argument)
                val result = unknown()
                whenKnown(receiver) { method(e, it, arguments, result) }
                readClosures(e.args.toList())
                result
            }
            is Expr.Field -> {
                val base = expr(e.base)
                val result = unknown()
                whenKnown(base) { type -> field(type, nameOf(e.member))?.let { unify(result, it) } }
                result
            }
            is Expr.Struct -> {
                val (own, fields) = structure(e.path, e) ?: (unknown() to emptyMap())
                for (field in e.fields.toList()) {
                    val value = expr(field.expr)
                    fields[nameOf(field.member)]?.let {
                        expect(field.expr, it)
                        unify(it, value)
                    }
                }
                e.rest?.let { unify(own, expr(it)) }
                own
            }
            is Expr.Index -> {
                val base = expr(e.expr)
                val result = unknown()
                val index = known(expr(e.index)) as? RustType.Named
                val isRange = unwrapParen(e.index) is Expr.Range || index?.name in RANGES
                whenKnown(base) { type ->
                    if (type.name in SEQUENCES && index?.name in RANGES) index?.arguments?.firstOrNull()?.let { unify(it, named("usize")) }
                    val elem = type.arguments.firstOrNull()
                    if (type.name in SEQUENCES && elem != null) unify(result, if (isRange) named(RustType.SLICE, elem) else elem)
                    type.item?.let { item ->
                        val slice = if (crate.isSlice(item)) (dereferenced(type) as? RustType.Named) else null
                        (slice?.let { if (isRange) it else it.arguments.first() } ?: associatedOf(item, type, "Output"))?.let { unify(result, it) }
                    }
                }
                result
            }
            is Expr.Unary -> if (e.op is UnOp.Deref) dereferenced(expr(e.expr)) else expr(e.expr)
            is Expr.Cast -> {
                expr(e.expr)
                typeOf(e.ty, scope)
            }
            is Expr.Binary -> binary(e)
            is Expr.Macro -> macro(e.mac)
            is Expr.Assign -> {
                unify(expr(e.left), expr(e.right))
                named(RustType.TUPLE)
            }
            is Expr.Let -> {
                bind(e.pat, expr(e.expr))
                named("bool")
            }
            is Expr.If -> {
                val then =
                    scoped {
                        expr(e.cond)
                        block(e.thenBranch)
                    }
                e.elseBranch?.let { unify(then, expr(it.expr)) }
                then
            }
            is Expr.Match -> {
                val value = expr(e.expr)
                val result = unknown()
                for (arm in e.arms) {
                    if (isDocOnlyCfgAttribute(arm.attrs)) continue
                    scoped {
                        bind(arm.pat, value)
                        (arm.pat as? Pat.Guard)?.let { expr(it.guard) }
                        val body = expr(arm.body)
                        if (!diverges(arm.body)) unify(result, body)
                    }
                }
                result
            }
            is Expr.Closure -> {
                val type = types[e] as? RustType.Named ?: closureType(e)
                scoped {
                    e.inputs
                        .toList()
                        .zip(type.arguments)
                        .forEach { (input, given) -> bind(input, given) }
                    val outer = returned
                    returned = type.arguments.last()
                    unify(returned, expr(e.body))
                    returned = outer
                    type
                }
            }
            is Expr.Return -> {
                e.expr?.let { unify(returned, expr(it)) }
                unknown()
            }
            is Expr.Break -> {
                e.expr?.let(::expr)
                unknown()
            }
            is Expr.Try -> {
                val of = expr(e.expr)
                val result = unknown()
                val enclosingReturn = returned
                whenKnown(of) { type ->
                    if (type.name in FALLIBLE) type.arguments.firstOrNull()?.let { unify(result, it) }
                    if (type.name == "Result" && type.arguments.size >= 2) {
                        val curRet = known(enclosingReturn)
                        if (curRet is RustType.Unknown) {
                            unify(enclosingReturn, named("Result", unknown(), type.arguments[1]))
                        } else if (curRet is RustType.Named && curRet.name == "Result" && curRet.arguments.size >= 2 && known(curRet.arguments[1]) is RustType.Unknown) {
                            unify(curRet.arguments[1], type.arguments[1])
                        }
                    }
                }
                result
            }
            is Expr.ForLoop -> {
                val over = expr(e.expr)
                val elem = unknown()
                whenKnown(over) { type -> elementOf(type)?.let { unify(elem, it) } }
                scoped {
                    bind(e.pat, elem)
                    block(e.body)
                }
                named(RustType.TUPLE)
            }
            is Expr.While ->
                scoped {
                    expr(e.cond)
                    block(e.body)
                    named(RustType.TUPLE)
                }
            is Expr.Loop -> {
                block(e.body)
                unknown()
            }
            is Expr.Range -> {
                val bound = unknown()
                e.start?.let { unify(bound, expr(it)) }
                e.end?.let { unify(bound, expr(it)) }
                when {
                    e.end == null -> if (e.start == null) named("RangeFull") else named("RangeFrom", bound)
                    e.limits is RangeLimits.Closed -> named(if (e.start == null) "RangeToInclusive" else "RangeInclusive", bound)
                    else -> named(if (e.start == null) "RangeTo" else "Range", bound)
                }
            }
            else -> unknown()
        }

    private fun macro(mac: Macro): RustType {
        val list = crate.macroArguments.listOf(mac) ?: return unknown()
        val given = list.listed().map(::expr)
        return when (mac.path.lastCleanIdent()) {
            "assert", "debug_assert" -> {
                given.firstOrNull()?.let { unify(named("bool"), it) }
                named(RustType.TUPLE)
            }
            "assert_eq", "assert_ne", "debug_assert_eq", "debug_assert_ne" -> {
                if (given.size >= 2) unify(given[0], given[1])
                named(RustType.TUPLE)
            }
            "vec" -> {
                val elem = unknown()
                for (one in if (list is Expr.Repeat) given.take(1) else given) unify(elem, one)
                if (list is Expr.Repeat) unify(given[1], named("usize"))
                named("Vec", elem)
            }
            "format" -> named("String")
            "print", "println", "eprint", "eprintln" -> named(RustType.TUPLE)
            else -> unknown()
        }
    }

    /** What `*` gives of [type]: what a smart pointer holds, or for a reference, what it points at. */
    private fun dereferenced(type: RustType): RustType {
        val of = known(type) as? RustType.Named ?: return type
        of.item?.let { item -> return associatedOf(item, of, "Target") ?: of }
        return if (of.name == "Box") of.arguments.firstOrNull() ?: unknown() else type
    }

    fun unwrapParen(e: Expr): Expr =
        when (e) {
            is Expr.Paren -> unwrapParen(e.expr)
            is Expr.Group -> unwrapParen(e.expr)
            else -> e
        }

    private fun literal(lit: Lit): RustType =
        when (lit) {
            is Lit.Int -> lit.suffix().takeIf { it.isNotEmpty() }?.let { named(it) } ?: unknown()
            is Lit.Bool -> named("bool")
            is Lit.Str -> named("str")
            is Lit.Byte -> named("u8")
            is Lit.ByteStr -> named(RustType.ARRAY, named("u8"), RustType.Constant(integer(lit.value.value().size), null))
            else -> unknown()
        }

    private fun binary(e: Expr.Binary): RustType {
        val left = expr(e.left)
        val right = expr(e.right)
        return when (e.op) {
            is BinOp.Eq, is BinOp.Ne, is BinOp.Lt, is BinOp.Le, is BinOp.Gt, is BinOp.Ge -> {
                unify(left, right)
                named("bool")
            }
            is BinOp.And, is BinOp.Or -> named("bool")
            is BinOp.Shl, is BinOp.Shr -> left
            is BinOp.ShlAssign, is BinOp.ShrAssign -> named(RustType.TUPLE)
            is BinOp.Add, is BinOp.Sub, is BinOp.Mul, is BinOp.Div, is BinOp.Rem, is BinOp.BitXor, is BinOp.BitAnd, is BinOp.BitOr -> {
                unify(left, right)
                left
            }
            else -> {
                unify(left, right)
                named(RustType.TUPLE)
            }
        }
    }

    // Names of the crate.

    private fun path(e: Expr.Path): RustType {
        val path = e.path
        val segments = path.cleanIdentStrings()
        if (segments.size == 1) {
            locals[segments.single()]?.let { return it }
            scope.names[segments.single()]?.takeIf { it is RustType.Constant }?.let { return named("usize") }
            if (segments.single() == "None") return named("Option", unknown())
        }
        e.qself?.let { return traitFunction(e, it) ?: unknown() }
        constructor(path, e)?.let { return it }
        variantOf(path)?.takeIf { (_, declared) -> declared.first is Fields.Unit }?.let { (own, _) -> return own }
        if (segments.size > 1) (associatedFunction(e, emptyList()) ?: associatedConstant(path))?.let { return it }
        val item = itemAt(segments, scope.module)
        when (val declared = item?.item) {
            is Item.Fn -> return function(e, declared.sig, instantiate(declared.sig.generics, argumentsOf(path.segments.last()?.arguments), scope, item.module), TypeScope(item.module))
            is Item.Const -> return typeOf(declared.ty, TypeScope(item.module))
            is Item.Static -> return typeOf(declared.ty, TypeScope(item.module))
            is Item.Struct -> return nominal(item, instantiate(declared.generics, emptyList(), scope, item.module))
            else -> {}
        }
        return unknown()
    }

    /** The function that `<T as Trait>::name` names, as the trait declares it. */
    private fun traitFunction(e: Expr.Path, qself: QSelf): RustType.Named? {
        val segments = e.path.segments.toList()
        if (qself.position == 0 || qself.position != segments.size - 1) return null
        val path = e.path.withoutLast()
        val trait = crate.resolve(path.cleanIdentStrings(), scope.module) ?: return null
        val declared = trait.item as? Item.Trait ?: return null
        val sig =
            declared.items
                .filterIsInstance<TraitItem.Fn>()
                .firstOrNull { it.sig.cleanFnName() == segments.last().cleanIdent() }
                ?.sig ?: return null
        val self = typeOf(qself.ty, scope)
        val ofTrait = instantiate(declared.generics, argumentsOf(path.segments.last()?.arguments), scope, trait.module)
        val own = instantiate(sig.generics, argumentsOf(segments.last().arguments), scope, trait.module, ofTrait, self)
        return function(e, sig, own, TypeScope(trait.module, ofTrait, self))
    }

    private fun function(e: Expr, sig: Signature, arguments: Map<String, RustType>, at: TypeScope): RustType.Named {
        instantiations[e] = Instantiation(sig.generics, arguments)
        signatures[e] = sig to at.module
        asked[e] =
            sig.inputs
                .toList()
                .filterIsInstance<FnArg.Typed>()
                .map { askedOf(it.patType.ty, at.module) }
        val within = at.with(arguments)
        return RustType.Named(RustType.FN, parametersOf(sig, within) + typeOf(sig.output, within.listing(sig.generics.parameterNames())))
    }

    private fun parametersOf(sig: Signature, at: TypeScope): List<RustType> =
        sig.inputs.toList().map { input ->
            when (input) {
                is FnArg.Typed -> typeOf(input.patType.ty, at)
                is FnArg.Receiver -> at.self ?: unknown()
            }
        }

    private fun closureType(e: Expr.Closure): RustType.Named =
        RustType.Named(RustType.FN, e.inputs.toList().map { unknown() } + (extractReturnSynType(e.output)?.let { typeOf(it, scope) } ?: unknown()))

    /**
     * The type of the argument [e]. The body of a closure is read by [readClosures] when the function that it is given to
     * has told what the closure takes, as rustc reads it.
     */
    private fun argument(e: Expr): RustType {
        val closure = unwrapParen(e) as? Expr.Closure ?: return expr(e)
        return closureType(closure).also {
            types[closure] = it
            types[e] = it
        }
    }

    private fun readClosures(arguments: List<Expr>) = arguments.filter { unwrapParen(it) is Expr.Closure }.forEach(::expr)

    private fun call(e: Expr.Call): RustType {
        val arguments = e.args.toList().map(::argument)
        return called(e, arguments).also { readClosures(e.args.toList()) }
    }

    private fun called(e: Expr.Call, arguments: List<RustType>): RustType {
        val callee = unwrapParen(e.func)
        if (callee is Expr.Path && callee.qself == null && callee.path.segments.size > 1) {
            if (callee.path.cleanIdentStrings().takeLast(2) == ARRAY_FROM_FUNCTION) {
                val element = unknown()
                arguments.singleOrNull()?.let { unify(it, named(RustType.FN, named("usize"), element)) }
                return named(RustType.ARRAY, element, unknown())
            }
            val boxTail = callee.path.cleanIdentStrings().takeLast(2)
            if (boxTail.firstOrNull() == "Box" && !crate.declaresType("Box")) {
                when (boxTail[1]) {
                    "new" -> if (arguments.size == 1) return named("Box", arguments[0])
                    "into_raw" ->
                        if (arguments.size == 1) {
                            val elem = unknown()
                            unify(arguments[0], named("Box", elem))
                            return named(RustType.MUT_POINTER, elem)
                        }
                    "from_raw" ->
                        if (arguments.size == 1) {
                            val ownerTypeArg =
                                callee.path.segments
                                    .toList()
                                    .dropLast(1)
                                    .lastOrNull()
                                    ?.arguments
                                    ?.firstAngleTypeArg()
                                    ?.let { typeOf(it, scope) }
                            val elem = ownerTypeArg ?: unknown()
                            unify(arguments[0], named(RustType.MUT_POINTER, elem))
                            return named("Box", elem)
                        }
                }
            }
            val owned = associatedFunction(callee, arguments)
            if (owned != null) {
                noteArrays(callee, e.args.toList())
                return apply(owned, arguments, e.args.toList())
            }
        }
        if (callee is Expr.Path && callee.path.lastCleanIdent() in SIZES && crate.resolve(callee.path.cleanIdentStrings(), scope.module) == null) {
            callee.path.segments
                .last()
                ?.arguments
                ?.firstAngleTypeArg()
                ?.let { measured[callee] = typeOf(it, scope) }
            return named("usize")
        }
        if (callee is Expr.Path && callee.path.lastCleanIdent() == "once" && arguments.size == 1 && crate.resolve(callee.path.cleanIdentStrings(), scope.module) == null) {
            return named(RustType.ITERATOR, arguments.single())
        }
        if (callee is Expr.Path && callee.path.lastCleanIdent() in SMALLER_OR_GREATER && arguments.size == 2 && crate.resolve(callee.path.cleanIdentStrings(), scope.module) == null) {
            unify(arguments[0], arguments[1])
            return arguments[0]
        }
        val result = unknown()
        whenKnown(expr(e.func)) { type -> functionOf(type)?.let { unify(result, apply(it, arguments, e.args.toList())) } }
        noteArrays(e.func, e.args.toList())
        return result
    }

    /** The function that a value of [type] is: of a type parameter, the one that its bound `F: Fn(usize) -> T` tells. */
    private fun functionOf(type: RustType.Named): RustType.Named? {
        if (!type.isParameter) return type.takeIf { it.name == RustType.FN }
        val bound = scope.bounds[type.name].orEmpty().firstNotNullOfOrNull { it.segments.last()?.arguments as? PathArguments.Parenthesized } ?: return null
        return RustType.Named(RustType.FN, bound.inputs.toList().map { typeOf(it.ty, scope) } + typeOf(bound.output, scope))
    }

    /** Notes that [e] is where a [type] is wanted, and with `&[a, b]` the array too. */
    private fun expect(e: Expr, type: RustType) {
        expected[e] = type
        val lent = (unwrapParen(e) as? Expr.Reference)?.expr ?: return
        if (lent is Expr.Array || lent is Expr.Repeat) expected[lent] = type
    }

    private fun apply(fn: RustType.Named, arguments: List<RustType>, written: List<Expr>): RustType {
        val parameters = fn.arguments.dropLast(1)
        parameters.takeLast(written.size).zip(written).forEach { (parameter, argument) -> expect(argument, parameter) }
        parameters.zip(arguments).forEach { (parameter, argument) -> unify(parameter, argument) }
        return fn.arguments.last()
    }

    /** Where [parameters] have the bound `B: FromIterator<u8>`: a `Vec` that is made so is one of those items. */
    private fun noteCollected(parameters: Generics, within: TypeScope) {
        for (name in parameters.parameterNames()) {
            val item = parameters.itemsCollectedInto(name) ?: continue
            whenKnown(within.names[name] ?: continue) { made ->
                if (made.name == "Vec" && made.item == null) unify(made.arguments.first(), typeOf(item, within))
            }
        }
    }

    /** The function that is one of [overloads], which the port of a dependency has by one name, where they all give one type. */
    private fun sameResult(overloads: List<Pair<CrateImpl, Signature>>, type: RustType.Named, given: List<RustType>): RustType.Named? {
        val (impl, sig) = overloads.first()
        val results = overloads.map { (_, sig) -> extractReturnSynType(sig.output)?.toTokenStream()?.toString() }
        if (results.distinct().size > 1 || sig.generics.parameterNames().isNotEmpty()) return null
        val (self, names) = selfOf(impl)
        unify(self, type)
        return RustType.Named(RustType.FN, given.map { unknown() } + typeOf(sig.output, implScope(impl, self, names)))
    }

    /** The type of `N0::LIMBS_USED`, a constant that the type has from one `impl` of its own. */
    private fun associatedConstant(path: Path): RustType? {
        val type = typeAt(path.withoutLast(), scope) as? RustType.Named ?: return null
        val name = path.lastCleanIdent()
        val (impl, constant) =
            crate
                .implsOf(type.item ?: return null)
                .flatMap { impl ->
                    impl.item.items
                        .filterIsInstance<ImplItem.Const>()
                        .filter { it.ident.cleanIdent() == name }
                        .map { impl to it }
                }.singleOrNull() ?: return null
        val (self, names) = selfOf(impl)
        unify(self, type)
        return typeOf(constant.ty, implScope(impl, self, names))
    }

    /** The function that `AsChunks::from` names, of the implementation that takes [given]. */
    private fun associatedFunction(e: Expr.Path, given: List<RustType>): RustType.Named? {
        val segments = e.path.segments.toList()
        val owner = e.path.withoutLast()
        val type = typeAt(owner, scope) as? RustType.Named ?: return null
        val name = segments.last().cleanIdent()
        val item = type.item ?: return libraryFunction(type, name) ?: integerFunction(type, name) ?: foreignConversion(e, type, name, given)
        val written = argumentsOf(segments.last().arguments)
        val candidates =
            crate.implsOf(item).flatMap { impl ->
                impl.item
                    .fns()
                    .filter { it.sig.cleanFnName() == name }
                    .map { impl to it.sig }
            }
        val called = if (candidates.size == 1) candidates else candidates.filter { (impl, sig) -> isCalled(impl, sig, type, given, type) }
        val isOfDependency = item.module.firstOrNull()?.startsWith(DEPENDENCY) == true
        if (called.size > 1) declaredFunction(e, type, called)?.let { return it }
        if (isOfDependency && called.size != 1 && candidates.isNotEmpty()) return sameResult(called.ifEmpty { candidates }, type, given)
        val (impl, sig) = called.firstOrNull() ?: return null
        if (impl.item.traitPath != null) implemented[e] = ImplementedCall(type, given, called.take(1))
        val (self, names) = selfOf(impl)
        unify(self, type)
        noteCollected(impl.item.generics, TypeScope(impl.module, names))
        impl.item.collectedParameters(sig).let { if (it.isNotEmpty()) collected[e] = it.map(names::getValue) }
        (type.item.item as? Item.Struct)?.let { declared ->
            ownerInstantiations[e] =
                Instantiation(
                    declared.generics,
                    declared.generics
                        .parameterNames()
                        .zip(type.arguments)
                        .toMap(),
                    type.item,
                )
        }
        return function(e, sig, instantiate(sig.generics, written, scope, impl.module, names, self), implScope(impl, self, names))
    }

    /** The functions that make a `Vec` or a `String`, and `From::<A>::from`, whose result is what the place it is used in takes. */
    private fun libraryFunction(type: RustType.Named, name: String): RustType.Named? {
        val given = unknown()
        return when (type.name) {
            "Vec" -> {
                val elem = type.arguments.firstOrNull() ?: unknown()
                val made = named("Vec", elem)
                when (name) {
                    "new" -> named(RustType.FN, made)
                    "with_capacity" -> named(RustType.FN, named("usize"), made)
                    "from", "from_iter" -> {
                        whenKnown(given) { of ->
                            // `Vec::from("text")` is its bytes.
                            if (of.name == "str") unify(elem, named("u8")) else elementOf(of)?.let { unify(elem, it) }
                        }
                        named(RustType.FN, given, made)
                    }
                    else -> null
                }
            }
            "String" ->
                when (name) {
                    "new" -> named(RustType.FN, type)
                    "with_capacity" -> named(RustType.FN, named("usize"), type)
                    "from" -> named(RustType.FN, given, type)
                    else -> null
                }
            "From" -> if (name == "from") named(RustType.FN, type.arguments.firstOrNull() ?: given, unknown()) else null
            MAYBE_UNINIT -> {
                val held = type.arguments.firstOrNull() ?: unknown()
                val made = named(MAYBE_UNINIT, held)
                when (name) {
                    "uninit", "zeroed" -> named(RustType.FN, made)
                    "new" -> named(RustType.FN, held, made)
                    else -> null
                }
            }
            else -> null
        }
    }

    /** What the method [name] of a `str` or a `String` results in, or null where it is none of those that tell it. */
    private fun textMethod(name: String): RustType? =
        when (name) {
            "as_str", "trim", "trim_start", "trim_end" -> named("str")
            "to_string", "to_owned", "to_lowercase", "to_uppercase" -> named("String")
            "as_bytes" -> named(RustType.SLICE, named("u8"))
            "into_bytes" -> named("Vec", named("u8"))
            "is_empty", "starts_with", "ends_with", "contains" -> named("bool")
            "split", "lines", "split_whitespace" -> named(RustType.ITERATOR, named("str"))
            "chars" -> named(RustType.ITERATOR, named("char"))
            "bytes" -> named(RustType.ITERATOR, named("u8"))
            else -> null
        }

    /** `Result::from(x)`, where the crate converts its own type of `x` to the type of another crate. */
    private fun foreignConversion(e: Expr.Path, type: RustType.Named, name: String, given: List<RustType>): RustType.Named? {
        if (name !in CONVERSIONS.values || type.name.first().isLowerCase() || (given.singleOrNull()?.let(::known) as? RustType.Named)?.item == null) return null
        val (impl, sig) =
            crate.foreignImpls
                .filter { it.item.traitPath != null }
                .flatMap { impl ->
                    impl.item
                        .fns()
                        .filter { it.sig.cleanFnName() == name }
                        .map { impl to it.sig }
                }.singleOrNull { (impl, sig) -> isCalled(impl, sig, type, given, type) } ?: return null
        implemented[e] = ImplementedCall(type, given, listOf(impl to sig))
        val (self, names) = selfOf(impl)
        unify(self, type)
        return function(e, sig, instantiate(sig.generics, emptyList(), scope, impl.module, names, self), implScope(impl, self, names))
    }

    /** Whether the function [sig] of [impl] can be the one that is called on [type] with [given]. */
    private fun isCalled(impl: CrateImpl, sig: Signature, type: RustType.Named, given: List<RustType>, result: RustType): Boolean {
        val (self, names) = selfOf(impl)
        val within = implScope(impl, self, names).with(instantiate(sig.generics, emptyList(), scope, impl.module, names, self))
        return accepts(self, type) && accepts(self, result) &&
            parametersOf(sig, within).zip(given).all { (parameter, argument) -> accepts(parameter, argument) }
    }

    /**
     * The function that [e] names as its trait declares it, where more than one of [candidates] can be it so far:
     * `BitLength::from_byte_len(n)` is told apart by what is done with the result.
     */
    private fun declaredFunction(e: Expr, type: RustType, candidates: List<Pair<CrateImpl, Signature>>): RustType.Named? {
        val traits =
            candidates.map { (impl, _) ->
                impl.item.traitPath
                    ?.path
                    ?.cleanIdentStrings()
                    ?.let { crate.resolve(it, impl.module) }
            }
        val trait = traits.distinctBy { it?.path }.singleOrNull() ?: return null
        val declared = trait.item as? Item.Trait ?: return null
        val name = candidates.first().second.cleanFnName()
        val sig =
            declared.items
                .filterIsInstance<TraitItem.Fn>()
                .firstOrNull { it.sig.cleanFnName() == name }
                ?.sig ?: return null
        val names = instantiate(declared.generics, emptyList(), scope, trait.module)
        val fn = function(e, sig, names, TypeScope(trait.module, names, type))
        implemented[e] = ImplementedCall(type, fn.arguments.dropLast(1), candidates)
        return fn
    }

    /** The conversion that `x.into()` or `x.try_into()` is, of those that the crate has for the type it results in. */
    private fun conversion(e: Expr.MethodCall, source: RustType, result: RustType) {
        val function = CONVERSIONS[e.method.cleanIdent()] ?: return
        whenKnown(result) { type ->
            val candidates =
                crate.implsOf(type.item ?: return@whenKnown).flatMap { impl ->
                    impl.item
                        .fns()
                        .filter { it.sig.cleanFnName() == function && impl.item.traitPath != null }
                        .map { impl to it.sig }
                }
            implemented[e] = ImplementedCall(type, listOf(source), candidates)
        }
    }

    /** `u64::to_be_bytes` and the functions of its kind, whose arrays are as long as the integer. */
    private fun integerFunction(type: RustType.Named, name: String): RustType.Named? {
        heldByNonZero(type)?.let { held ->
            return when (name) {
                "new" -> named(RustType.FN, held, named("Option", type))
                "get" -> named(RustType.FN, type, held)
                else -> null
            }
        }
        if (name == "try_from" && (type.name in RustType.INTEGERS || rustIntegerOfC(type.name) != null)) return named(RustType.FN, unknown(), named("Result", type, unknown()))
        val canonical = rustIntegerOfC(type.name) ?: type.name
        val lengthExpr =
            when (canonical) {
                "usize", "isize" -> parseRustExpr("core::mem::size_of::<$canonical>()")
                else -> integer(INTEGER_BYTES[canonical] ?: return null)
            }
        val array = named(RustType.ARRAY, named("u8"), RustType.Constant(lengthExpr, null))
        return when (name) {
            "to_be_bytes", "to_le_bytes", "to_ne_bytes" -> named(RustType.FN, type, array)
            "from_be_bytes", "from_le_bytes", "from_ne_bytes" -> named(RustType.FN, array, type)
            "from" -> named(RustType.FN, unknown(), type)
            else -> null
        }
    }

    /** The integer of `NonZeroUsize` and of `NonZero<usize>`, which are one type. */
    private fun heldByNonZero(type: RustType.Named): RustType? =
        RustType.NON_ZERO[type.name]?.let { named(it) } ?: type.arguments.singleOrNull().takeIf { type.name == "NonZero" && type.item == null }

    /** Whether [a] and [b] are known to be two types. */
    fun differ(a: RustType, b: RustType): Boolean = !accepts(a, b)

    /** Whether a value of type [given] can be where [wanted] is. */
    private fun accepts(wanted: RustType, given: RustType): Boolean {
        val to = known(wanted)
        val from = known(given)
        return when {
            to is RustType.Named && from is RustType.Named ->
                to.item?.path == from.item?.path &&
                    (to.name == from.name || (to.name in SEQUENCES && from.name in SEQUENCES) || (to.name in POINTERS && from.name in POINTERS)) &&
                    (to.name != RustType.TUPLE || to.arguments.size == from.arguments.size) &&
                    to.arguments.zip(from.arguments).all { (x, y) -> accepts(x, y) }
            to is RustType.Constant && from is RustType.Constant -> {
                val length = crate.valueOf(to.expr, to.module ?: scope.module)
                val other = crate.valueOf(from.expr, from.module ?: scope.module)
                if (length != null && other != null) length == other else to.expr.toTokenStream().toString() == from.expr.toTokenStream().toString()
            }
            else -> true
        }
    }

    private fun selfOf(impl: CrateImpl): Pair<RustType, Map<String, RustType>> {
        val names = instantiate(impl.item.generics, emptyList(), scope, impl.module)
        return typeOf(impl.item.implementedType(), TypeScope(impl.module, names)) to names
    }

    private fun implScope(impl: CrateImpl, self: RustType, names: Map<String, RustType>) = TypeScope(impl.module, names, self, impl.item.associatedTypes())

    /** The tuple struct or enum variant that [path] names, as the function that makes it. */
    private fun constructor(path: Path, e: Expr?): RustType.Named? {
        val segments = path.cleanIdentStrings()
        when (segments.last()) {
            "Some" -> return unknown().let { named(RustType.FN, it, named("Option", it)) }
            "Ok" -> return unknown().let { named(RustType.FN, it, named("Result", it, unknown())) }
            "Err" -> return unknown().let { named(RustType.FN, it, named("Result", unknown(), it)) }
        }
        val (own, fields) =
            declaredFields(path, e) ?: return if (segments.last() == WRAPPING) unknown().let { named(RustType.FN, it, named(WRAPPING, it)) } else null
        val unnamed = fields.first as? Fields.Unnamed ?: return null
        return RustType.Named(RustType.FN, unnamed.toList().map { typeOf(it.ty, fields.second) } + own)
    }

    /** The struct or variant with named fields that [path] names, with the type of each field. */
    private fun structure(path: Path, e: Expr?): Pair<RustType, Map<String, RustType>>? {
        val (own, fields) = declaredFields(path, e) ?: return range(path)
        return own to
            fields.first
                .toList()
                .withIndex()
                .associate { (at, field) -> field.nameAt(at) to typeOf(field.ty, fields.second) }
    }

    /** One of core's ranges, which is written `Range { start: 7, end: 12 }` where a constant names its type. */
    private fun range(path: Path): Pair<RustType, Map<String, RustType>>? {
        val name = path.lastCleanIdent()?.takeIf { it in RANGES } ?: return null
        val element = unknown()
        return named(name, element) to mapOf("start" to element, "end" to element)
    }

    private fun declaredFields(path: Path, e: Expr?): Pair<RustType.Named, Pair<Fields, TypeScope>>? {
        val segments = path.segments.toList()
        val own = known(if (path.isIdent("Self")) scope.self ?: return null else structAt(path) ?: return variantOf(path)) as? RustType.Named ?: return null
        val declared = own.item?.item as? Item.Struct ?: return null
        val arguments =
            declared.generics
                .parameterNames()
                .zip(own.arguments)
                .toMap()
        if (e != null && segments.isNotEmpty()) instantiations[e] = Instantiation(declared.generics, arguments, own.item)
        return own to (declared.fields to TypeScope(own.item.module, arguments, own))
    }

    private fun structAt(path: Path): RustType.Named? {
        val item = itemAt(path.cleanIdentStrings(), scope.module) ?: return null
        val type = if (item.item is Item.Struct || item.item is Item.ItemType) typeAt(path, scope) else return null
        return (known(type) as? RustType.Named)?.takeIf { it.item?.item is Item.Struct }
    }

    private fun variantOf(path: Path): Pair<RustType.Named, Pair<Fields, TypeScope>>? {
        val size = path.segments.size
        if (size < 2) return null
        val own = known(typeAt(path.withoutLast(), scope)) as? RustType.Named ?: return null
        val declared = own.item?.item as? Item.Enum ?: return null
        val variant = declared.variants.toList().firstOrNull { it.ident.cleanIdent() == path.lastCleanIdent() } ?: return null
        return own to (
            variant.fields to
                TypeScope(
                    own.item.module,
                    declared.generics
                        .parameterNames()
                        .zip(own.arguments)
                        .toMap(),
                    own,
                )
        )
    }

    /** The integer that a value of [type] is in memory: `u32` for `Wrapping<u32>`, `AtomicU32` and `#[repr(transparent)] struct Word(u32)`. */
    fun integerInMemory(type: RustType): String? {
        val known = known(type) as? RustType.Named ?: return null
        val struct = known.item?.item as? Item.Struct
        return when {
            struct != null -> {
                val held =
                    struct.fields
                        .toList()
                        .withIndex()
                        .filter { (_, field) -> "PhantomData" !in field.ty.toTokenStream().toString() }
                val (at, field) = held.singleOrNull()?.takeIf { StructLayoutComputer.parseStructRepr(struct.attrs).isTransparent } ?: return null
                field(known, field.ident?.cleanIdent() ?: at.toString())?.let(::integerInMemory)
            }
            known.item != null || known.isParameter -> null
            known.name in HOLDERS -> known.arguments.firstOrNull()?.let(::integerInMemory)
            else -> ATOMICS[known.name] ?: rustIntegerOfC(known.name) ?: known.name.takeIf { it in RustType.INTEGERS }
        }
    }

    private fun field(type: RustType.Named, name: String): RustType? {
        if (type.name == RustType.TUPLE) return name.toIntOrNull()?.let(type.arguments::getOrNull)
        if (type.name == WRAPPING && type.item == null) return type.arguments.firstOrNull()
        val declared = type.item?.item as? Item.Struct ?: return null
        val at =
            TypeScope(
                type.item.module,
                declared.generics
                    .parameterNames()
                    .zip(type.arguments)
                    .toMap(),
                type,
            )
        return declared.fields
            .toList()
            .withIndex()
            .firstOrNull { (index, field) -> field.nameAt(index) == name }
            ?.let { typeOf(it.value.ty, at) }
    }

    private fun associatedOf(item: CrateItem, type: RustType, name: String): RustType? {
        for (impl in crate.implsOf(item)) {
            val associated = impl.item.associatedTypes()[name] ?: continue
            val (self, names) = selfOf(impl)
            unify(self, type)
            return typeOf(associated, implScope(impl, self, names))
        }
        return null
    }

    private fun elementOf(type: RustType.Named): RustType? =
        when {
            type.item != null -> associatedOf(type.item, type, "Item")
            type.name in CHUNKS -> type.arguments.firstOrNull()?.let { named(if ("Mut" in type.name) RustType.MUT_SLICE else RustType.SLICE, it) }
            type.name in SEQUENCES || type.name in ITERATORS || type.name in RANGES || type.name == "Option" -> type.arguments.firstOrNull()
            else -> null
        }

    // Methods.

    private fun method(e: Expr.MethodCall, receiver: RustType.Named, arguments: List<RustType>, result: RustType) {
        val name = e.method.cleanIdent()
        val item = receiver.item
        val ofRust = if (item == null && name in activeRules().words("methodsOfRustNumbers")) rustIntegerOfC(receiver.name) else null
        if (ofRust != null) return method(e, named(ofRust), arguments, result)
        if (name == "into" && (item == null || !crate.hasOwnMethod(item, name))) conversion(e, receiver, result)
        if (name == "try_into") {
            val converted = unknown()
            e.firstTurbofishTypeArg()?.let { unify(converted, typeOf(it, scope)) }
            unify(result, named("Result", converted, unknown()))
            conversion(e, receiver, converted)
        }
        if (item != null) {
            val candidates =
                crate.implsOf(item).flatMap { impl ->
                    impl.item
                        .fns()
                        .filter { it.sig.cleanFnName() == name && it.sig.hasSelfReceiver() }
                        .map { impl to it.sig }
                }
            val accepting = candidates.filter { (impl, _) -> accepts(selfOf(impl).first, receiver) }
            if (accepting.size > 1 && chosenByResult(e, accepting, receiver, arguments, result)) return
            val chosen = candidates.singleOrNull() ?: accepting.firstOrNull()
            if (chosen != null) {
                methodOf(chosen.first, chosen.second, e, receiver, arguments, result)
                return
            }
            if (objectMethod(e, receiver, arguments, result)) return
            if (defaultMethod(e, receiver, arguments, result)) return
            val blanket = crate.blanketMethods[name]?.singleOrNull()
            if (blanket != null) {
                methodOf(
                    blanket,
                    blanket.item
                        .fns()
                        .first { it.sig.cleanFnName() == name }
                        .sig,
                    e,
                    receiver,
                    arguments,
                    result,
                )
                return
            }
            if (name in SAME) unify(result, receiver)
            if (name in ITERATES) associatedOf(item, receiver, "Item")?.let { unify(result, named(RustType.ITERATOR, it)) }
            if (name in OF_ITERATORS) associatedOf(item, receiver, "Item")?.let { sequence(name, it, receiver, arguments, result) }
            if (name !in SAME && crate.isSlice(item)) (dereferenced(receiver) as? RustType.Named)?.let { method(e, it, arguments, result) }
            return
        }
        if (receiver.isParameter && boundMethod(e, receiver, arguments, result)) return
        val shape = crate.shapeTrait(name)?.let { shapeOf(receiver, it) }
        if (shape != null) {
            method(e, nominal(shape.first.struct, shape.second), arguments, result)
            return
        }
        if (receiver.name == RustType.ARRAY && arrayMethod(e, receiver, arguments, result)) return
        val elem = elementOf(receiver)
        val text = if (receiver.name in TEXTS) textMethod(name) else null
        if (receiver.name in TEXTS) countIn(name, arguments)
        when {
            name in CONVERSIONS -> {}
            text != null -> unify(result, text)
            name in SAME -> unify(result, receiver)
            name == "len" -> unify(result, named("usize"))
            receiver.name == "RangeInclusive" && (name == "start" || name == "end") -> receiver.arguments.firstOrNull()?.let { unify(result, it) }
            receiver.name in FALLIBLE -> fallible(name, receiver, arguments, result)
            receiver.name == MAYBE_UNINIT -> receiver.arguments.firstOrNull()?.let { uninitialized(name, it, arguments, result) }
            elem != null -> sequence(name, elem, receiver, arguments, result)
            heldByNonZero(receiver) != null -> if (name == "get") unify(result, requireNotNull(heldByNonZero(receiver)))
            receiver.name in ATOMICS -> atomic(name, named(ATOMICS.getValue(receiver.name)), arguments, result)
            name in SAME_INTEGER || INTEGER_PREFIXES.any(name::startsWith) || name.startsWith("checked_") || name.startsWith("overflowing_") -> {
                if (name in OF_TWO_ALIKE) arguments.firstOrNull()?.let { unify(it, receiver) }
                val gives =
                    when {
                        name.startsWith("checked_") -> named("Option", receiver)
                        name.startsWith("overflowing_") -> named(RustType.TUPLE, receiver, named("bool"))
                        else -> receiver
                    }
                unify(result, gives)
            }
            else -> integerFunction(receiver, name)?.takeIf { name.startsWith("to_") }?.let { unify(result, it.arguments.last()) }
        }
    }

    /** The method [name] of the memory for a value of the type [held]. */
    private fun uninitialized(name: String, held: RustType, arguments: List<RustType>, result: RustType) {
        when (name) {
            "assume_init", "assume_init_ref", "assume_init_mut", "assume_init_read" -> unify(result, held)
            "as_ptr" -> unify(result, named(RustType.POINTER, held))
            "as_mut_ptr" -> unify(result, named(RustType.MUT_POINTER, held))
            "write" -> {
                arguments.firstOrNull()?.let { unify(it, held) }
                unify(result, held)
            }
        }
    }

    /**
     * Whether the type that [e] has to have decides which of the [candidates] it calls: `x.convert(q)` for a type that
     * implements `Convert<A>` and `Convert<B>`.
     */
    private fun chosenByResult(
        e: Expr.MethodCall,
        candidates: List<Pair<CrateImpl, Signature>>,
        receiver: RustType.Named,
        arguments: List<RustType>,
        result: RustType,
    ): Boolean {
        if (missingIn(receiver) != null) return false
        val results =
            candidates.map { (impl, sig) ->
                val (self, names) = selfOf(impl)
                unify(self, receiver)
                typeOf(sig.output, implScope(impl, self, names))
            }
        if (results.indices.any { a -> (a + 1..results.lastIndex).any { b -> !differ(results[a], results[b]) } }) return false
        whenComplete(result) {
            val at = results.indices.singleOrNull { accepts(results[it], result) } ?: return@whenComplete
            chosenMethods[e] = ChosenMethod(candidates[at].first, at)
            methodOf(candidates[at].first, candidates[at].second, e, receiver, arguments, result)
        }
        return true
    }

    /** The call [e] of the method [sig] of [impl]. */
    private fun methodOf(impl: CrateImpl, sig: Signature, e: Expr.MethodCall, receiver: RustType.Named, arguments: List<RustType>, result: RustType) {
        val (self, names) = selfOf(impl)
        unify(self, receiver)
        val own = instantiate(sig.generics, argumentsOf(e.turbofish), scope, impl.module, names, self)
        val fn = function(e, sig, own, implScope(impl, self, names))
        noteArrays(e, e.args.toList())
        unify(result, apply(fn, listOf(receiver) + arguments, e.args.toList()))
    }

    /** Finds the method that [e] calls where [receiver] is a type parameter, among the traits it is bound to. */
    private fun boundMethod(e: Expr.MethodCall, receiver: RustType.Named, arguments: List<RustType>, result: RustType): Boolean {
        for (bound in scope.bounds[receiver.name].orEmpty()) {
            val trait = crate.resolve(bound.cleanIdentStrings(), scope.module) ?: continue
            val declared = trait.item as? Item.Trait ?: continue
            val sig =
                declared.items
                    .filterIsInstance<TraitItem.Fn>()
                    .firstOrNull { it.sig.cleanFnName() == e.method.cleanIdent() && it.sig.hasSelfReceiver() }
                    ?.sig ?: continue
            val ofTrait = instantiate(declared.generics, argumentsOf(bound.segments.last()?.arguments), scope, trait.module)
            val own = instantiate(sig.generics, argumentsOf(e.turbofish), scope, trait.module, ofTrait, receiver)
            val fn = function(e, sig, own, TypeScope(trait.module, ofTrait, receiver))
            unify(result, apply(fn, listOf(receiver) + arguments, e.args.toList()))
            return true
        }
        return false
    }

    /** Finds the method that [e] calls where [receiver] is a `dyn Trait`. */
    private fun objectMethod(e: Expr.MethodCall, receiver: RustType.Named, arguments: List<RustType>, result: RustType): Boolean {
        val trait = receiver.item!!
        val sig =
            (trait.item as? Item.Trait)
                ?.items
                ?.filterIsInstance<TraitItem.Fn>()
                ?.firstOrNull { it.sig.cleanFnName() == e.method.cleanIdent() && it.sig.hasSelfReceiver() }
                ?.sig ?: return false
        val own = instantiate(sig.generics, argumentsOf(e.turbofish), scope, trait.module, emptyMap(), receiver)
        val fn = function(e, sig, own, TypeScope(trait.module, emptyMap(), receiver))
        unify(result, apply(fn, listOf(receiver) + arguments, e.args.toList()))
        return true
    }

    /** Finds the method that [e] calls where a trait that the type of [receiver] implements has the body of it. */
    private fun defaultMethod(e: Expr.MethodCall, receiver: RustType.Named, arguments: List<RustType>, result: RustType): Boolean {
        val name = e.method.cleanIdent()
        for (impl in crate.implsOf(receiver.item!!)) {
            val path = impl.item.traitPath?.path ?: continue
            val trait = crate.resolve(path.cleanIdentStrings(), impl.module) ?: continue
            val declared = trait.item as? Item.Trait ?: continue
            val sig =
                declared.items
                    .filterIsInstance<TraitItem.Fn>()
                    .firstOrNull { it.sig.cleanFnName() == name && it.default != null }
                    ?.sig ?: continue
            val (self, names) = selfOf(impl)
            unify(self, receiver)
            val ofTrait = instantiate(declared.generics, argumentsOf(path.segments.last()?.arguments), implScope(impl, self, names), trait.module)
            val own = instantiate(sig.generics, argumentsOf(e.turbofish), scope, trait.module, ofTrait, self)
            val fn = function(e, sig, own, TypeScope(trait.module, ofTrait, self))
            unify(result, apply(fn, listOf(receiver) + arguments, e.args.toList()))
            return true
        }
        return false
    }

    /** Finds the implementation that [e] calls, a method that arrays of several lengths implement. */
    private fun arrayMethod(e: Expr.MethodCall, receiver: RustType.Named, arguments: List<RustType>, result: RustType): Boolean {
        val name = e.method.cleanIdent()
        val chosen =
            crate.arrayMethods[name].orEmpty().singleOrNull { impl ->
                val (self, names) = selfOf(impl)
                val sig =
                    impl.item
                        .fns()
                        .first { it.sig.cleanFnName() == name }
                        .sig
                accepts(self, receiver) && parametersOf(sig, implScope(impl, self, names)).drop(1).zip(arguments).all { (parameter, argument) -> accepts(parameter, argument) }
            } ?: return false
        val (self, names) = selfOf(chosen)
        unify(self, receiver)
        val sig =
            chosen.item
                .fns()
                .first { it.sig.cleanFnName() == name }
                .sig
        val within = implScope(chosen, self, names)
        unify(result, apply(RustType.Named(RustType.FN, parametersOf(sig, within) + typeOf(sig.output, within)), listOf(receiver) + arguments, e.args.toList()))
        arrayCalls[e] = ArrayCall(chosen, names, name)
        return true
    }

    private fun fallible(name: String, receiver: RustType.Named, arguments: List<RustType>, result: RustType) {
        val value = receiver.arguments.firstOrNull() ?: return
        val error = receiver.arguments.getOrNull(1) ?: unknown()
        val given = arguments.firstOrNull() ?: unknown()

        fun ofClosure(from: RustType): RustType = unknown().also { unify(given, named(RustType.FN, from, it)) }
        when (name) {
            "unwrap", "expect", "unwrap_or_default", "unwrap_unchecked" -> unify(result, value)
            "unwrap_or" -> {
                unify(value, given)
                unify(result, value)
            }
            "unwrap_or_else" -> {
                unify(result, value)
                whenKnown(given) { if (it.name == RustType.FN) unify(value, it.arguments.last()) }
            }
            "is_some", "is_none", "is_ok", "is_err" -> unify(result, named("bool"))
            "ok" -> unify(result, named("Option", value))
            "err" -> unify(result, named("Option", error))
            "ok_or" -> unify(result, named("Result", value, given))
            "ok_or_else" -> whenKnown(given) { if (it.name == RustType.FN) unify(result, named("Result", value, it.arguments.last())) }
            "map" -> unify(result, if (receiver.name == "Option") named("Option", ofClosure(value)) else named("Result", ofClosure(value), error))
            "map_err" -> unify(result, named("Result", value, ofClosure(error)))
            "and_then" -> unify(result, ofClosure(value))
            "filter", "or", "or_else" -> unify(result, receiver)
            "iter", "iter_mut", "into_iter" -> unify(result, named(RustType.ITERATOR, value))
        }
    }

    private fun atomic(name: String, of: RustType, arguments: List<RustType>, result: RustType) {
        if (name != "load") arguments.firstOrNull()?.let { unify(it, of) }
        if (name == "load" || name == "swap" || name.startsWith("fetch_")) unify(result, of)
    }

    private fun countIn(name: String, arguments: List<RustType>) {
        COUNTS[name]?.forEach { at -> arguments.getOrNull(at)?.let { unify(it, named("usize")) } }
    }

    private fun sequence(name: String, elem: RustType, receiver: RustType.Named, arguments: List<RustType>, result: RustType) {
        val given = arguments.firstOrNull() ?: unknown()
        val slice = named(if ("_mut" in name) RustType.MUT_SLICE else RustType.SLICE, elem)
        countIn(name, arguments)
        when (name) {
            "iter", "iter_mut", "into_iter", "rev", "skip", "take", "step_by", "by_ref", "copied", "cloned", "peekable", "fuse", "filter" ->
                unify(result, named(RustType.ITERATOR, elem))
            "chain" -> {
                whenKnown(given) { type -> elementOf(type)?.let { unify(it, elem) } }
                unify(result, named(RustType.ITERATOR, elem))
            }
            "enumerate" -> unify(result, named(RustType.ITERATOR, named(RustType.TUPLE, named("usize"), elem)))
            "zip" -> {
                val other = unknown()
                whenKnown(given) { type -> elementOf(type)?.let { unify(other, it) } }
                unify(result, named(RustType.ITERATOR, named(RustType.TUPLE, elem, other)))
            }
            "map" -> {
                val to = unknown()
                if (receiver.name == RustType.ARRAY) {
                    unify(result, named(RustType.ARRAY, to, receiver.arguments[1]))
                } else {
                    unify(result, named(RustType.ITERATOR, to))
                }
                unify(given, named(RustType.FN, elem, to))
            }
            "for_each" -> unify(given, named(RustType.FN, elem, unknown()))
            "fold" -> {
                unify(result, given)
                arguments.getOrNull(1)?.let { unify(it, named(RustType.FN, given, elem, given)) }
            }
            "next", "last", "nth", "next_back", "first", "first_mut", "last_mut" -> unify(result, named("Option", elem))
            "get", "get_mut" ->
                whenKnown(given) { unify(result, named("Option", if (it.name.startsWith("Range")) slice else elem)) }
            "chunks", "chunks_mut", "chunks_exact", "chunks_exact_mut", "rchunks", "windows" -> unify(result, named(RustType.ITERATOR, slice))
            "split_at", "split_at_mut" -> unify(result, named(RustType.TUPLE, slice, slice))
            "split_first", "split_first_mut", "split_last" -> unify(result, named("Option", named(RustType.TUPLE, elem, slice)))
            "as_slice", "as_mut_slice", "as_ref", "as_mut" -> unify(result, slice)
            "to_vec" -> unify(result, named("Vec", elem))
            "as_flattened", "as_flattened_mut" ->
                whenKnown(elem) { if (it.name in SEQUENCES) unify(result, named(slice.name, it.arguments.first())) }
            "fill", "push", "contains" -> unify(given, elem)
            "resize", "insert" -> arguments.getOrNull(1)?.let { unify(it, elem) }
            "count" -> unify(result, named("usize"))
            "partition_point" -> {
                unify(given, named(RustType.FN, elem, named("bool")))
                unify(result, named("usize"))
            }
            "binary_search", "binary_search_by", "binary_search_by_key" -> unify(result, named("Result", named("usize"), named("usize")))
            "collect" ->
                whenKnown(result) { if (it.name == "Vec") it.arguments.firstOrNull()?.let { made -> unify(made, elem) } }
            "copy_from_slice", "clone_from_slice", "extend_from_slice", "extend", "starts_with", "ends_with" ->
                whenKnown(given) { type -> elementOf(type)?.let { unify(it, elem) } }
            "any", "all", "position", "rposition" -> {
                unify(given, named(RustType.FN, elem, named("bool")))
                unify(result, if (name.endsWith("position")) named("Option", named("usize")) else named("bool"))
            }
            "as_ptr" -> unify(result, named(RustType.POINTER, elem))
            "as_mut_ptr" -> unify(result, named(RustType.MUT_POINTER, elem))
        }
    }

    private fun Field.nameAt(index: Int): String = ident?.cleanIdent() ?: index.toString()

    private companion object {
        /** The body of an `as_mut_ptr` that gives the pointer to what a field holds. */
        val POINTER_OF_FIELD = Regex("""\{\s*self\s*\.\s*(\w+)\s*\.\s*as_mut_ptr\s*\(\s*\)\s*(?:\.\s*cast\s*\(\s*\)\s*)?\}""")
        val SLICES = setOf(RustType.SLICE, RustType.MUT_SLICE)
        val SEQUENCES = SLICES + setOf(RustType.ARRAY, "Vec", "Box")
        val POINTERS = setOf(RustType.POINTER, RustType.MUT_POINTER)
        val ITERATORS = setOf(RustType.ITERATOR, "Iter", "IterMut")
        val RANGES = setOf("Range", "RangeInclusive", "RangeFrom", "RangeTo", "RangeToInclusive")
        val OF_ITERATORS = setOf("for_each", "map", "enumerate", "zip", "fold", "any", "all", "position", "count")
        val SMALLER_OR_GREATER = setOf("min", "max")
        val SIZES = setOf("size_of", "size_of_val", "align_of", "align_of_val")

        /** The types of the standard library that are in memory what they hold. */
        const val MAYBE_UNINIT = "MaybeUninit"

        private val HOLDERS = setOf(WRAPPING, "Saturating", "Cell", "UnsafeCell", MAYBE_UNINIT, "ManuallyDrop")
        val CHUNKS = setOf("Chunks", "ChunksMut", "ChunksExact", "ChunksExactMut", "Windows")
        val CONVERSIONS = mapOf("into" to "from", "try_into" to "try_from")

        const val WRAPPING = "Wrapping"
        val ARRAY_FROM_FUNCTION = listOf("array", "from_fn")
        val INTEGER_BYTES = mapOf("usize" to 8, "isize" to 8, "u8" to 1, "i8" to 1, "u16" to 2, "i16" to 2, "u32" to 4, "i32" to 4, "u64" to 8, "i64" to 8, "u128" to 16, "i128" to 16)
        val ATOMICS = RustType.ofIntegers("Atomic") + ("AtomicBool" to "bool")
        val FALLIBLE = setOf("Option", "Result")
        val TEXTS = setOf("str", "String")
        val SAME = setOf("clone", "to_owned", "borrow", "borrow_mut", "deref", "deref_mut")
        val ITERATES = setOf("iter", "iter_mut", "into_iter", "by_ref", "rev", "skip", "take")
        val SAME_INTEGER = setOf("pow", "swap_bytes", "to_be", "to_le", "reverse_bits", "min", "max", "abs_diff", "next_multiple_of", "div_ceil")

        /** The methods of an integer that take another of its type. */
        val OF_TWO_ALIKE =
            setOf("wrapping", "checked", "overflowing", "saturating").flatMap { way -> listOf("add", "sub", "mul", "div", "rem").map { "${way}_$it" } } +
                listOf("min", "max", "abs_diff", "next_multiple_of", "checked_next_multiple_of", "div_ceil")

        /** Which arguments of a method of a slice, a `Vec`, a `String` or an iterator are `usize`. */
        val COUNTS: Map<String, List<Int>> =
            listOf("split_at", "split_at_mut", "split_at_checked", "split_at_mut_checked", "split_off", "chunks", "chunks_mut", "chunks_exact")
                .plus(listOf("chunks_exact_mut", "rchunks", "rchunks_mut", "rchunks_exact", "windows", "rotate_left", "rotate_right", "repeat"))
                .plus(listOf("skip", "take", "step_by", "nth", "nth_back", "advance_by", "truncate", "reserve", "reserve_exact", "try_reserve", "try_reserve_exact", "remove", "swap_remove"))
                .plus(listOf("insert", "resize", "splitn", "rsplitn", "select_nth_unstable", "shrink_to", "insert_str", "is_char_boundary"))
                .associateWith { listOf(0) } + mapOf("swap" to listOf(0, 1), "copy_within" to listOf(1))
        val INTEGER_PREFIXES = listOf("wrapping_", "rotate_", "saturating_")
    }
}

/** The traits that the type parameter [name] is bounded by. */

/** The items of which `B: FromIterator<u8>` says that a `B` is made, where this declares it of the parameter [name]. */
internal fun Generics.itemsCollectedInto(name: String): SynType? =
    boundsOf(name)
        .firstOrNull { it.lastCleanIdent() == "FromIterator" }
        ?.segments
        ?.last()
        ?.arguments
        ?.firstAngleTypeArg()

/** The type parameters of this implementation that its function [sig] makes with `collect()`. */
internal fun Item.Impl.collectedParameters(sig: Signature): List<String> {
    val made = generics.parameterNames().filter { generics.itemsCollectedInto(it) != null }
    if (made.isEmpty() || sig.hasSelfReceiver()) return emptyList()
    val body = fns().first { it.sig === sig }.block.toTokenStream()
    return if (body.hasAnyIdent(setOf("collect"))) made else emptyList()
}

internal fun Generics.boundsOf(name: String): List<Path> {
    val own = params.toList().filterIsInstance<GenericParam.TypeParam>().filter { it.ident.cleanIdent() == name }
    val ofWhere =
        whereClause
            ?.predicates
            ?.toList()
            .orEmpty()
            .filterIsInstance<WherePredicate.TypePredicate>()
            .filter { (it.boundedTy as? SynType.Path)?.path?.singleSegment()?.cleanIdent() == name }
    return (own.flatMap { it.bounds.toList() } + ofWhere.flatMap { it.bounds.toList() }).filterIsInstance<TypeParamBound.Trait>().map { it.path }
}

/**
 * The typed parameters of this function that take a function of the type parameters it declares itself:
 * `decoder: F` where `F: FnOnce(&mut Reader) -> Result<R, E>`.
 */
internal fun Signature.functionsOfOwnTypes(): Set<Int> {
    val parameters = generics.parameterNames().toSet()
    if (parameters.isEmpty()) return emptySet()
    return inputs
        .toList()
        .filterIsInstance<FnArg.Typed>()
        .withIndex()
        .filter { (_, input) ->
            val type = unwrapSynType(input.patType.ty).let { if (it is SynType.Reference) unwrapSynType(it.elem) else it }
            val bounds =
                when (type) {
                    is SynType.ImplTrait -> type.bounds.toList().mapNotNull { (it as? TypeParamBound.Trait)?.path }
                    is SynType.Path ->
                        type.path
                            .singleSegment()
                            ?.cleanIdent()
                            ?.takeIf { it in parameters }
                            ?.let(generics::boundsOf)
                            .orEmpty()
                    else -> emptyList()
                }
            bounds.any { (it.segments.last()?.arguments as? PathArguments.Parenthesized)?.toTokenStream()?.hasAnyIdent(parameters) == true }
        }.mapTo(hashSetOf()) { it.index }
}

/** Whether a type parameter of this struct is in none of its fields but a `PhantomData`. */
internal fun Item.Struct.hasPhantomParameter(): Boolean {
    val (phantoms, others) = fields.toList().partition { (unwrapSynType(it.ty) as? SynType.Path)?.path?.lastCleanIdent() == "PhantomData" }
    if (phantoms.isEmpty()) return false
    return generics.params
        .toList()
        .filterIsInstance<GenericParam.TypeParam>()
        .map { setOf(it.ident.cleanIdent()) }
        .any { name -> phantoms.any { it.ty.toTokenStream().hasAnyIdent(name) } && others.none { it.ty.toTokenStream().hasAnyIdent(name) } }
}

internal fun Generics.parameterNames(): List<String> =
    params.toList().mapNotNull { parameter ->
        (parameter as? GenericParam.TypeParam)?.ident?.cleanIdent() ?: (parameter as? GenericParam.ConstParam)?.ident?.cleanIdent()
    }

internal fun Item.Impl.associatedTypes(): Map<String, SynType> =
    items.filterIsInstance<ImplItem.AssocType>().associate { it.ident.cleanIdent() to it.ty }

internal fun Path.withoutLast(): Path {
    val segments = PathSegmentList()
    this.segments
        .toList()
        .dropLast(1)
        .forEach { segments.push(it) { PathSep.default() } }
    return Path(leadingColon, segments)
}

private fun integer(value: Int): Expr = parseRustExpr(value.toString())

internal fun parseRustExpr(source: String): Expr =
    (SynAstFragmentParser.parseRawFile(lexTokenStreamOrNull("const C: () = $source;")!!)!!.items.single() as Item.Const).expr
