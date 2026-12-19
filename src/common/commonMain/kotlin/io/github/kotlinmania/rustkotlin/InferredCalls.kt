package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.ExprList
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericArgumentList
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.PatType
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PathSegment
import io.github.kotlinmania.syn.ReturnType
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.gen.Fold
import io.github.kotlinmania.syn.token.Comma
import io.github.kotlinmania.syn.token.Gt
import io.github.kotlinmania.syn.token.Lt
import io.github.kotlinmania.syn.token.PathSep
import io.github.kotlinmania.syn.token.Underscore

/**
 * The const parameters of [generics] that no array among [types] tells: `N` of `as_chunks<T, N>(slice: &[T])`, and not
 * that of `sum<N>(values: [u32; N])`, where the array knows its length.
 */
internal fun constParametersToPass(generics: Generics, types: List<SynType>): List<String> {
    val told =
        types.mapNotNullTo(hashSetOf()) { type ->
            var plain = unwrapSynType(type)
            while (plain is SynType.Reference) plain = unwrapSynType(plain.elem)
            ((plain as? SynType.Array)?.len as? Expr.Path)?.path?.singleSegment()?.cleanIdent()
        }
    return generics.params
        .toList()
        .filterIsInstance<GenericParam.ConstParam>()
        .filter { it.default == null }
        .map { it.ident.cleanIdent() }
        .filterNot { it in told }
}

/**
 * Writes out what rustc infers of the calls of [module]:
 *
 * The const arguments that the crate leaves out: `slice::as_chunks(data)` is `slice::as_chunks::<_, BLOCK_LEN>(data)`
 * where what becomes of the chunks says so. Kotlin has no const parameters. The length is a value there, which each call
 * and each constructor is given.
 *
 * The type arguments of a function that only its result tells, `Elem::<R>::zero()`, and the type of a local that a Kotlin
 * function cannot tell: `let product: Elem<R> = a.times(b)` where the type of the product depends on those of `a` and `b`.
 *
 * The type that `try_into` converts to, where it is one of the crate: `Tag::try_from(data)`.
 *
 * The types of a closure given to a function whose own type parameters they tell, and the arguments of a struct that only
 * a `PhantomData` in it has.
 *
 * The slice that a type of the crate is taken for: `limbs_double(r.limbs.deref_mut())` for `limbs_double(&mut r.limbs)`.
 *
 * The implementation that a method of an array belongs to, where arrays of several lengths implement its trait: to
 * Kotlin they are one type. Each is written as a function for the types that the crate calls it with.
 */
internal class InferredCalls(
    private val crate: CompiledCrate,
    module: List<String>,
) : Fold() {
    private var place = Place(module)
    private var types: TypeInference? = null
    private val callees = mutableListOf<Expr>()

    /** Whether what is folded is a `const _: () = assert!(…)`, which rustc computes for the memory of the target. */
    private var isChecked = false

    /** The places around the expression that is folded that are written to or lent to be written to. */
    private val writtenPlaces = mutableListOf<Expr>()

    override fun foldFile(file: File): File {
        val items = withArrayFunctions(file.items)
        return super.foldFile(if (items === file.items) file else file.copy(items = items))
    }

    override fun foldItemMod(item: Item.Mod): Item.Mod {
        val outer = place
        place = place.inside(item.ident.cleanIdent())
        val content = (item.content as? ModContent.Inline)?.let { it.copy(items = withArrayFunctions(it.items)) }
        return super.foldItemMod(if (content == null) item else item.copy(content = content)).also { place = outer }
    }

    private fun withArrayFunctions(items: List<Item>): List<Item> {
        if (crate.index.arrayMethods.isEmpty() || items.none { it is Item.Impl && it.selfType is SynType.Array }) return items
        return items + crate.arrayFunctions.filter { it.module == place.module }.map { it.item }
    }

    override fun foldItemImpl(item: Item.Impl): Item.Impl {
        val outer = place
        place = place.of(item)
        return super.foldItemImpl(item).also { place = outer }
    }

    override fun foldItemFn(item: Item.Fn): Item.Fn = within(item.sig, item.block) { super.foldItemFn(item) }

    override fun foldImplItemFn(item: ImplItem.Fn): ImplItem.Fn = within(item.sig, item.block) { super.foldImplItemFn(item) }

    override fun foldItemConst(item: Item.Const): Item.Const {
        val outer = isChecked
        isChecked = (item.ty as? SynType.Tuple)?.elems?.isEmpty() == true
        return withinValue(item.ty, item.expr) { super.foldItemConst(item) }.also { isChecked = outer }
    }

    override fun foldItemStatic(item: Item.Static): Item.Static = withinValue(item.ty, item.expr) { super.foldItemStatic(item) }

    private fun <T> within(sig: Signature, block: Block, action: () -> T): T {
        val at = place
        val inside = {
            place = at.declaring(block)
            action().also { place = at }
        }
        return if (crate.leavesOut(at.declaring(block), block.toTokenStream()) || WrittenTupleLoop.isIn(block) || holdsOpenRange(sig, block) || crate.index.hasSlices) with(crate.typesIn(at, sig, block), inside) else inside()
    }

    private fun <T> withinValue(type: SynType, value: Expr, action: () -> T): T =
        if (crate.leavesOut(place, value.toTokenStream())) with(crate.typesIn(place, type, value), action) else action()

    private fun <T> with(found: TypeInference, action: () -> T): T {
        val outer = types
        types = found
        return action().also { types = outer }
    }

    /** The local with its type, where Kotlin cannot find it. */
    override fun foldPatType(patType: PatType): PatType =
        super.foldPatType(patType.ty.asWrittenSlice()?.let { patType.copy(ty = it) } ?: patType)

    override fun foldLocal(local: Stmt.Local): Stmt.Local {
        val folded = super.foldLocal(local)
        val types = types ?: return folded
        val init = local.init?.takeIf { it.diverge == null }?.expr ?: return folded
        val ascription = folded.pat as? Pat.TypeAscription
        if (ascription != null) {
            val known = types.typeOf(init) ?: return folded
            if (ascription.ty.leavesOutArguments() && (known as? RustType.Named)?.item != null) {
                val whole = crate.written(known, place.module, types)
                return if (whole != null) {
                    folded.copy(pat = ascription.copy(ty = whole))
                } else if (ascription.pat is Pat.Wild) {
                    folded.copy(pat = ascription.pat)
                } else {
                    folded
                }
            }
            val type = listed(ascription.ty, known, types) ?: return folded
            return folded.copy(pat = ascription.copy(ty = parseRustTypeOrNull(type) ?: return folded))
        }
        if ((local.pat as? Pat.Ident)?.subpat != null || local.pat !is Pat.Ident || !(crate.needsType(init) || isOpenRange(init))) return folded
        val type = types.typeOf(init) as? RustType.Named ?: return folded
        val written = crate.written(type, place.module, types) ?: return folded
        val ascribed = "fn f() { let ${folded.pat.toTokenStream()}: ${written.toTokenStream()}; }"
        val fn = SynAstFragmentParser.parseRawFile(lexTokenStreamOrNull(ascribed) ?: return folded)?.items?.singleOrNull() as? Item.Fn ?: return folded
        return folded.copy(
            pat =
                (
                    fn.block.stmts
                        .toList()
                        .single() as Stmt.Local
                ).pat,
        )
    }

    /** [written] with the arrays in it as slices that are lists in [type], or null where there are none. */
    private fun listed(
        written: SynType,
        type: RustType,
        types: TypeInference,
    ): String? {
        val known = types.known(type) as? RustType.Named ?: return null
        val array = ((written as? SynType.Reference)?.elem ?: written) as? SynType.Array
        if (array != null) {
            if (known.name !in setOf(RustType.SLICE, RustType.MUT_SLICE) || known.arguments.size != 2) return null
            return (if (known.name == RustType.SLICE) "&" else "&mut ") + "[${array.elem.toTokenStream()}]"
        }
        val parts = (written as? SynType.Tuple)?.elems?.toList() ?: return null
        val lists = parts.zip(known.arguments).map { (part, of) -> listed(part, of, types) }
        if (lists.all { it == null }) return null
        return parts.zip(lists).joinToString(", ", "(", ")") { (part, list) -> list ?: part.toTokenStream().toString() }
    }

    override fun foldExpr(e: Expr): Expr {
        if (types == null) return super.foldExpr(e)
        if (e is Expr.Call) callees += e.func
        writtenPlace(e)?.let { writtenPlaces += unwrapExprParens(it) }
        return withSlices(e, withInferred(e, super.foldExpr(e)))
    }

    /** [mac] with what is inferred of the expressions that it is given. */
    override fun foldMacro(mac: Macro): Macro {
        val list = if (types == null) null else crate.index.macroArguments.listOf(mac)
        val folded = list?.let { super.foldExpr(it) }
        if (folded == null || folded.toTokenStream().toString() == list.toTokenStream().toString()) return super.foldMacro(mac)
        val tokens = (folded.toTokenStream().toList().single() as TokenTree.Group).value.stream()
        return mac.copy(tokens = tokens)
    }

    private fun withInferred(e: Expr, folded: Expr): Expr {
        val own = types!!.instantiations[e]
        return when (folded) {
            is Expr.Path -> integerFrom(e) ?: path(e, folded, own, types!!.ownerInstantiations[e])
            is Expr.Struct -> own?.let { folded.copy(path = withPhantoms(folded.path, it) ?: withArguments(named(folded.path), it) ?: return folded) } ?: folded
            is Expr.MethodCall -> {
                val call = withClosures(e, (e as Expr.MethodCall).args.toList(), withTypedLiterals(e, folded).args)
                val typed = folded.copy(args = call)
                arrayCall(e, typed) ?: conversion(e, typed) ?: collected(e, typed) ?: withTurbofish(withShapes(e, typed), own)
            }
            is Expr.Call ->
                defaultArray(e, folded)
                    ?: measured(e as Expr.Call, folded)
                    ?: collecting(e as Expr.Call, folded)
                    ?: withShapes(e as Expr.Call, folded.copy(args = withClosures(e.func, e.args.toList(), folded.args)))
            is Expr.ForLoop -> writtenTuples(e as Expr.ForLoop, folded) ?: folded
            is Expr.Index -> fromStart(e as Expr.Index, folded)
            else -> folded
        }
    }

    /** An index by `start..` for an index by a `RangeFrom` that is held in a value: to Kotlin that is an object, and no index. */
    private fun fromStart(e: Expr.Index, folded: Expr.Index): Expr.Index {
        if (unwrapExprParens(e.index) is Expr.Range || (types!!.typeOf(e.index) as? RustType.Named)?.name != "RangeFrom") return folded
        val copied = (folded.index as? Expr.MethodCall)?.takeIf { it.method.cleanIdent() == "clone" }?.receiver
        return folded.copy(index = parseRustExpr("${(copied ?: folded.index).toTokenStream()}.start.."))
    }

    /** `|value: u32| u64::from(value)` for a `From::<u32>::from` that makes an integer: Kotlin has no trait to find the implementation by. */
    private fun integerFrom(e: Expr): Expr? {
        if ((e as? Expr.Path)?.path?.cleanIdentStrings() != listOf("From", "from")) return null
        val function = types!!.typeOf(e) as? RustType.Named ?: return null
        val (given, made) = listOf(function.arguments.first(), function.arguments.last()).map { (types!!.known(it) as? RustType.Named)?.name?.takeIf { name -> name in RustType.INTEGERS } }
        if (made == null) return null
        return parseRustExpr(
            if (given == null) {
                "$made::from"
            } else if (given == made) {
                "|value: $given| value"
            } else {
                "|value: $given| $made::from(value)"
            },
        )
    }

    /** [path], a struct's, with its arguments where Kotlin cannot find one of them: `Elem::<M, RR> { limbs, encoding: PhantomData }`. */
    private fun withPhantoms(path: Path, of: Instantiation): Path? {
        val struct = of.item?.item as? Item.Struct ?: return null
        if (path.isIdent("Self") || !struct.hasPhantomParameter()) return null
        return typesOf(of)?.let { path.withArgumentsAt(path.segments.size - 1, it) }
    }

    /**
     * The closures among [arguments] with their types, where the function that [called] names or calls takes a function of
     * type parameters of its own: `nested(input, |input: &mut Reader| -> Result<(N, E), Error> { … })`.
     */
    private fun withClosures(called: Expr, arguments: List<Expr>, folded: ExprList): ExprList {
        val taken = types!!.functionsOfOwnTypes(called)
        if (taken.isEmpty()) return folded
        var at = 0
        return folded.copy({ argument ->
            val index = at++
            if (index in taken && argument is Expr.Closure) typed(arguments[index], argument) else argument
        }, { it })
    }

    private fun typed(e: Expr, closure: Expr.Closure): Expr {
        val function = (types!!.typeOf(e) as? RustType.Named)?.takeIf { it.name == RustType.FN } ?: return closure
        val inputs = closure.inputs.toList()
        if (function.arguments.size != inputs.size + 1) return closure
        val written = function.arguments.map { crate.written(it, place.module, types!!)?.toTokenStream()?.toString() }
        // An integer says nothing that the body does not, and may be an alias that Kotlin has as another type: C's `size_t`.
        val tells = (function.arguments.last().let(types!!::known) as? RustType.Named)?.arguments.orEmpty().isNotEmpty()
        val output = written.last()?.takeIf { closure.output is ReturnType.Default && tells }
        val source = written.dropLast(1).withIndex().joinToString(", ", "|", "|") { (at, type) -> "p$at: ${type ?: "_"}" }
        val template = parseRustExpr("$source -> ${output ?: "()"} { body }") as Expr.Closure
        val typedInputs = template.inputs.toList()
        var at = 0
        val patterns =
            closure.inputs.copy({ pat ->
                val index = at++
                val isTyped = pat is Pat.TypeAscription || pat is Pat.Wild || written[index] == null
                if (isTyped) pat else (typedInputs[index] as Pat.TypeAscription).copy(pat = pat)
            }, { it })
        if (output == null) return closure.copy(inputs = patterns)
        val block = template.body as Expr.BlockExpr
        val body = (closure.body as? Expr.BlockExpr)?.takeIf { it.label == null } ?: block.copy(block = block.block.copy(stmts = listOf(Stmt.ExprStmt(closure.body, null))))
        return closure.copy(inputs = patterns, output = template.output, body = body)
    }

    /** `B::from_iter(bytes)` for `bytes.collect()` that makes a type parameter `B`: only the caller knows how one is made. */
    private fun collected(e: Expr.MethodCall, folded: Expr.MethodCall): Expr? {
        if (e.method.cleanIdent() != "collect" || !e.args.isEmpty()) return null
        val made = (types!!.typeOf(e) as? RustType.Named)?.takeIf { it.isParameter } ?: return null
        return callOf(parseRustExpr("${made.name}::from_iter"), listOf(folded.receiver))
    }

    /** `PublicKeyComponents::<Vec<u8>>::from(key, |items| items.collect::<Vec<u8>>())` for a function that collects into what its caller says. */
    private fun collecting(e: Expr.Call, folded: Expr.Call): Expr? {
        val called = types!!.unwrapParen(e.func)
        val made = types!!.collected[called]?.map { crate.written(it, place.module, types!!) ?: return null } ?: return null
        val function = types!!.unwrapParen(folded.func) as? Expr.Path ?: return null
        val owner = types!!.ownerInstantiations[called]?.let(::typesOf) ?: return null
        val path = function.copy(path = function.path.withArgumentsAt(function.path.segments.size - 2, owner, areWritten = true))
        return callOf(path, folded.args.toList() + made.map { parseRustExpr("|items| items.collect::<${it.toTokenStream()}>()") })
    }

    /**
     * `size_of::<u32>()` for `size_of::<Wrapping<u32>>()`, whose value is an object to Kotlin. In what rustc checks, the size of
     * a `usize` or a reference is the target's: elsewhere in the crate a `usize` is the 32 bits that Kotlin counts with.
     */
    private fun measured(e: Expr.Call, folded: Expr.Call): Expr? {
        val function = types!!.unwrapParen(e.func) as? Expr.Path ?: return null
        val type = types!!.measured[function] ?: return null
        val written =
            function.path.segments
                .last()
                ?.arguments
                ?.firstAngleTypeArg() ?: return null
        val isSizedReference =
            written is SynType.Reference && written.elem !is SynType.Slice && written.elem !is SynType.TraitObject &&
                !written.elem.toTokenStream().hasAnyIdent(setOf("str"))
        val isPointer = written is SynType.Ptr || isSizedReference
        val held = types!!.heldInteger(type).takeUnless { isPointer } ?: return null
        val asked = parseRustExpr("f::<$held>") as Expr.Path
        val path = folded.func as? Expr.Path ?: return null
        val arguments =
            asked.path.segments
                .last()
                ?.arguments
        return folded.copy(func = path.copy(path = path.path.withArgumentsAt(path.path.segments.size - 1, arguments, areWritten = true)))
    }

    /** The literals given to [folded], a method of a `dyn Trait`, with their types: `output.write_byte(0u8)`. */
    private fun withTypedLiterals(e: Expr.MethodCall, folded: Expr.MethodCall): Expr.MethodCall {
        if ((types!!.typeOf(e.receiver) as? RustType.Named)?.item?.item !is Item.Trait) return folded
        val arguments = e.args.toList()
        var at = 0
        return folded.copy(
            args =
                folded.args.copy({ argument ->
                    val literal = ((arguments[at] as? Expr.Lit)?.lit as? Lit.Int)?.value?.takeIf { it.suffix().isEmpty() }
                    val type = (types!!.expectedOf(arguments[at++]) as? RustType.Named)?.name?.takeIf { it in RustType.INTEGERS }
                    if (literal == null || type == null) argument else parseRustExpr("${argument.toTokenStream()}$type")
                }, { it }),
        )
    }

    /** Whether [e] is of a type that Rust takes for the slice it dereferences to. */
    private fun isSlice(e: Expr): Boolean = (types!!.typeOf(e) as? RustType.Named)?.item?.let(crate.index::isSlice) == true

    /** The slice that [value] is. */
    private fun sliceOf(value: Expr, isWritten: Boolean): Expr = callOfMethod(value, if (isWritten) "deref_mut" else "deref")

    private fun isDerefCall(e: Expr): Boolean =
        e is Expr.MethodCall && e.method.cleanIdent() in setOf("deref", "deref_mut") && e.args.isEmpty()

    private fun withReadSlices(arguments: List<Expr>, folded: ExprList): ExprList {
        var at = 0
        return folded.copy({ argument ->
            val original = arguments[at++]
            val alreadyWrapped = isDerefCall(argument) && !isDerefCall(original)
            if (isSlice(original) && !alreadyWrapped) {
                sliceOf((argument as? Expr.Reference)?.expr ?: argument, false)
            } else {
                argument
            }
        }, { it })
    }

    private fun callOfMethod(receiver: Expr, name: String): Expr = (parseRustExpr("x.$name()") as Expr.MethodCall).copy(receiver = receiver)

    /** [folded], which is [e], with the slices written that rustc makes of types that dereference to one. */
    private fun withSlices(e: Expr, folded: Expr): Expr {
        if (!crate.index.hasSlices) return folded
        return when (e) {
            is Expr.MethodCall -> {
                if (folded !is Expr.MethodCall) return folded
                val name = e.method.cleanIdent()
                val type = (types!!.typeOf(e.receiver) as? RustType.Named)?.item?.takeIf(crate.index::isSlice)
                val isOwn = type == null || name == "deref" || name == "deref_mut" || name == "clone" || crate.index.hasMethod(type, name)
                if (!isOwn && (name == "as_ref" || name == "as_mut")) return sliceOf(folded.receiver, name == "as_mut")
                folded.copy(
                    receiver = if (isOwn) folded.receiver else sliceOf(folded.receiver, writesSlice(name)),
                    args = if (name in TAKING_A_SLICE) withReadSlices(e.args.toList(), folded.args) else folded.args,
                )
            }
            is Expr.Index -> if (folded is Expr.Index && isSlice(e.expr)) folded.copy(expr = sliceOf(folded.expr, writtenPlaces.any { it === e })) else folded
            is Expr.Reference, is Expr.Path, is Expr.Field -> {
                val expected = types!!.expectedOf(e) as? RustType.Named ?: return folded
                if (expected.name !in setOf(RustType.SLICE, RustType.MUT_SLICE) || !isSlice(e)) return folded
                if (e is Expr.Reference && folded is Expr.Reference && isDerefCall(folded.expr) && !isDerefCall(e.expr)) {
                    return folded.expr
                }
                sliceOf((folded as? Expr.Reference)?.expr ?: folded, expected.name == RustType.MUT_SLICE)
            }
            else -> folded
        }
    }

    private fun writtenTuples(e: Expr.ForLoop, folded: Expr.ForLoop): Expr? {
        val loop = WrittenTupleLoop.of(e) ?: return null
        val sequence = types!!.typeOf(loop.sequence) as? RustType.Named ?: return null
        val element = sequence.arguments.firstOrNull()?.let(types!!::known) as? RustType.Named
        if (sequence.name !in setOf("Vec", RustType.ARRAY, RustType.MUT_SLICE) || element?.name != RustType.TUPLE) return null
        return loop.throughIndices(folded.body)
    }

    /** `[0; N]` for the `Default::default()` of an array of numbers: the name of the trait alone tells Kotlin no type. */
    private fun defaultArray(e: Expr, folded: Expr.Call): Expr? {
        if ((folded.func as? Expr.Path)?.path?.cleanIdentStrings()?.takeLast(2) != listOf("Default", "default")) return null
        val array = (types!!.typeOf(e) as? RustType.Named)?.takeIf { it.name == RustType.ARRAY } ?: return null
        val type = crate.written(array, place.module, types!!) as? SynType.Array ?: return null
        val number = (types!!.known(array.arguments.first()) as? RustType.Named)?.takeIf { it.name in NUMBERS } ?: return null
        val zero = if (number.name.startsWith("f")) "0.0" else "0"
        return parseRustExpr("[$zero; ${type.len.toTokenStream()}]")
    }

    private fun withShapes(e: Expr.Call, folded: Expr.Call): Expr.Call = folded.copy(args = withShapes(e.func, e.args.toList(), folded.args))

    private fun withShapes(e: Expr.MethodCall, folded: Expr.MethodCall): Expr.MethodCall {
        val trait = crate.index.shapeTrait(e.method.cleanIdent())
        return folded.copy(
            receiver = trait?.let { shaped(e.receiver, folded.receiver, it) } ?: folded.receiver,
            args = withShapes(e, e.args.toList(), folded.args),
        )
    }

    /** The [arguments] of the function that [called] names or calls, with those that it asks a trait of shapes of as [shaped]. */
    private fun withShapes(called: Expr, arguments: List<Expr>, folded: ExprList): ExprList {
        val asked = types!!.asked[called]?.takeIf { traits -> traits.any { it != null } } ?: return folded
        val written = folded.toList().zip(arguments).zip(asked) { (value, argument), trait -> trait?.let { shaped(argument, value, it) } ?: value }
        return (callOf(called, written) as Expr.Call).args
    }

    /** [folded], which is [e], in the struct that implements [trait] for the slice or the tuple that it is. */
    private fun shaped(e: Expr, folded: Expr, trait: CrateItem): Expr? = shaped(types!!.typeOf(e) ?: return null, folded, trait)

    private fun shaped(type: RustType, value: Expr, trait: CrateItem): Expr? {
        val (shape, names) = types!!.shapeOf(type, trait) ?: return null
        val path = crate.pathOf(shape.struct, place.module).joinToString("::")
        return callOf(parseRustExpr(path), listOf(withShapedParts(shape, names, value)))
    }

    /** [value], a tuple, with each part in a struct that [shape] asks a trait of shapes of in turn. */
    private fun withShapedParts(shape: CrateShape, names: Map<String, RustType>, value: Expr): Expr {
        val held = (shape.held as? SynType.Tuple)?.elems?.toList() ?: return value
        val generics = (shape.struct.item as Item.Struct).generics
        val parts =
            held.map { part ->
                (part as? SynType.Path)
                    ?.path
                    ?.singleSegment()
                    ?.cleanIdent()
                    ?.takeIf { it in names }
            }
        val traits =
            parts.map { name ->
                generics.boundsOf(name ?: return@map null).firstNotNullOfOrNull { crate.index.resolve(it.cleanIdentStrings(), shape.struct.module) }
            }
        val written = (types!!.unwrapParen(value) as? Expr.Tuple)?.elems?.toList() ?: held.indices.map { parseRustExpr("part$it") }
        val shaped = written.withIndex().map { (at, part) -> traits[at]?.let { shaped(names.getValue(parts[at]!!), part, it) } }
        if (shaped.all { it == null }) return value
        val tuple = written.zip(shaped) { part, inStruct -> (inStruct ?: part).toTokenStream().toString() }.joinToString(", ", "(", ")")
        if (types!!.unwrapParen(value) is Expr.Tuple) return parseRustExpr(tuple)
        return parseRustExpr("{ let (${held.indices.joinToString(", ") { "part$it" }}) = ${value.toTokenStream()}; $tuple }")
    }

    private fun withTurbofish(call: Expr.MethodCall, own: Instantiation?): Expr {
        if (own == null || call.turbofish != null) return call
        return call.copy(turbofish = argumentsOf(own) ?: return call)
    }

    private fun path(e: Expr, folded: Expr.Path, own: Instantiation?, owner: Instantiation?): Expr {
        if (owner != null) {
            val at = folded.path.segments.size - 2
            val isSelf =
                folded.path.segments
                    .first()
                    ?.cleanIdent() == "Self"
            val untold = if (!crate.isOfUntoldType(folded.path.lastCleanIdent())) null else owner.item?.let { typesOf(owner) }
            if (untold != null) {
                val named = parseRustExpr((crate.pathOf(owner.item!!, place.module) + folded.path.lastCleanIdent()!!).joinToString("::")) as Expr.Path
                val function = named.path.withArgumentsAt(named.path.segments.size - 2, untold)
                return named.copy(path = own?.let { withArguments(function, it) } ?: function)
            }
            val withOwner = folded.path.withArgumentsAt(at, if (isSelf) null else argumentsOf(owner))
            return folded.copy(path = own?.let { withArguments(withOwner, it) } ?: withOwner)
        }
        if (own == null) return folded
        if (crate.isUntold(folded.path.lastCleanIdent(), place)) {
            typesOf(own)?.let { return folded.copy(path = folded.path.withArgumentsAt(folded.path.segments.size - 1, it)) }
        }
        val isConstructor =
            folded.path
                .lastCleanIdent()
                ?.firstOrNull()
                ?.isLowerCase() != true
        val path = withArguments(if (isConstructor) named(folded.path) else folded.path, own) ?: return folded
        val written = folded.copy(path = path)
        if (!isConstructor || callees.any { it === e }) return written
        return parseRustExpr("|value| ${written.toTokenStream()}(value)")
    }

    private fun arrayCall(e: Expr, folded: Expr.MethodCall): Expr? {
        val function = types!!.arrayCalls[e]?.let { crate.arrayFunctionFor(it, types!!) } ?: return null
        val path = if (function.module == place.module) function.name else (listOf("crate") + function.module + function.name).joinToString("::")
        return callOf(parseRustExpr(path), listOf(folded.receiver) + folded.args.toList())
    }

    /** `T::try_from(x)` for `x.try_into()`, where the crate declares both `T` and the conversion. */
    private fun conversion(e: Expr.MethodCall, folded: Expr.MethodCall): Expr? {
        if (e.method.cleanIdent() != "try_into" || !folded.args.isEmpty()) return null
        val target = (types!!.typeOf(e) as? RustType.Named)?.arguments?.firstOrNull()?.let(types!!::known) as? RustType.Named ?: return null
        val item = target.item ?: return null
        val source = types!!.typeOf(e.receiver) ?: return null
        if (source is RustType.Unknown || ((source as? RustType.Named)?.item?.path == item.path && !types!!.differ(source, target))) return null
        if (crate.index.implsOf(item).none {
                it.item.traitPath
                    ?.path
                    ?.lastCleanIdent() == "TryFrom"
            }
        ) {
            return null
        }
        val path = (parseRustExpr((crate.pathOf(item, place.module) + "try_from").joinToString("::")) as Expr.Path)
        val generics = (item.item as? Item.Struct)?.generics ?: Generics()
        val arguments = argumentsOf(Instantiation(generics, generics.parameterNames().zip(target.arguments).toMap()))
        return callOf(path.copy(path = path.path.withArgumentsAt(path.path.segments.size - 2, arguments)), listOf(folded.receiver))
    }

    private fun callOf(function: Expr, arguments: List<Expr>): Expr {
        val call = parseRustExpr("f()") as Expr.Call
        val list = ExprList()
        arguments.forEach { list.push(it) { Comma.default() } }
        return call.copy(func = function, args = list)
    }

    /** [path], with the name of the type where it is `Self`. */
    private fun named(path: Path): Path = if (path.isIdent("Self")) (unwrapSynType(place.impl!!.selfType) as SynType.Path).path.bare() else path

    private fun withArguments(path: Path, of: Instantiation): Path? = argumentsOf(of)?.let { path.withArgumentsAt(path.segments.size - 1, it) }

    /** The arguments of [of] in full, or null where one is not known. */
    private fun typesOf(of: Instantiation): PathArguments.AngleBracketed? {
        val arguments = GenericArgumentList()
        for (name in of.generics.parameterNames()) {
            val argument =
                when (val known = types!!.known(of.arguments[name] ?: return null)) {
                    is RustType.Constant -> GenericArgument.ConstArg(crate.here(known, place.module))
                    else -> GenericArgument.TypeArg(crate.written(known, place.module, types!!) ?: return null)
                }
            arguments.push(argument) { Comma.default() }
        }
        return if (arguments.isEmpty()) null else PathArguments.AngleBracketed(PathSep.default(), Lt.default(), arguments, Gt.default())
    }

    private fun argumentsOf(of: Instantiation): PathArguments.AngleBracketed? {
        val parameters =
            of.generics.params
                .toList()
                .filter { it !is GenericParam.LifetimeParam }
        if (parameters.none { it is GenericParam.ConstParam }) return null
        val arguments = GenericArgumentList()
        for (parameter in parameters) {
            val argument =
                if (parameter is GenericParam.ConstParam) {
                    val value = types!!.known(of.arguments[parameter.ident.cleanIdent()] ?: return null) as? RustType.Constant ?: return null
                    GenericArgument.ConstArg(crate.here(value, place.module))
                } else {
                    GenericArgument.TypeArg(SynType.Infer(Underscore.default()))
                }
            arguments.push(argument) { Comma.default() }
        }
        return PathArguments.AngleBracketed(PathSep.default(), Lt.default(), arguments, Gt.default())
    }
}

/** Whether this leaves an argument to be found: `Elem<_>`. */
private fun SynType.leavesOutArguments(): Boolean =
    (
        (this as? SynType.Path)
            ?.path
            ?.segments
            ?.last()
            ?.arguments as? PathArguments.AngleBracketed
    )?.args
        ?.toList()
        .orEmpty()
        .any { (it as? GenericArgument.TypeArg)?.type is SynType.Infer }

private fun Path.bare(): Path = Path(leadingColon, segments.copy({ it.copy(arguments = PathArguments.None) }, { it }))

private fun Path.withArgumentsAt(index: Int, arguments: PathArguments?, areWritten: Boolean = false): Path {
    val segment: PathSegment = segments.toList()[index]
    if (arguments == null || (!areWritten && segment.arguments !is PathArguments.None)) return this
    return Path(leadingColon, segments.copy({ if (it === segment) it.copy(arguments = arguments) else it }, { it }))
}

/** A function that an implementation of a trait on arrays is written as, for the types that the crate calls it with. */
internal class ArrayFunction(
    val module: List<String>,
    val item: Item.Fn,
) {
    val name: String = item.sig.cleanFnName()
}

/** The call of a method that arrays of several lengths implement, and the implementation that rustc chooses for it. */
internal class ArrayCall(
    val impl: CrateImpl,
    val arguments: Map<String, RustType>,
    val method: String,
)

/** The function for [call], whose types [types] tells. */
internal fun CompiledCrate.arrayFunctionFor(call: ArrayCall, types: TypeInference): ArrayFunction? {
    val method =
        call.impl.item
            .fns()
            .first { it.sig.cleanFnName() == call.method }
    val written = call.arguments.mapValues { (_, type) -> written(type, call.impl.module, types) ?: return null }
    val concrete =
        object : Fold() {
            override fun foldType(t: SynType): SynType = written[(t as? SynType.Path)?.path?.singleSegment()?.cleanIdent()] ?: super.foldType(t)

            override fun foldExpr(e: Expr): Expr =
                if ((e as? Expr.Path)?.path?.isIdent("self") == true) parseRustExpr(RECEIVER) else super.foldExpr(e)
        }
    val self = concrete.foldType(call.impl.item.selfType) as SynType.Array
    val output = extractReturnSynType(method.sig.output)?.let(concrete::foldType) ?: return null
    val parameters =
        method.sig.inputs
            .toList()
            .filterIsInstance<FnArg.Typed>()
            .map { "${it.patType.pat.toTokenStream()}: ${concrete.foldType(it.patType.ty).toTokenStream()}" }
    val name = "${call.method}_${shapeOf(self)}_to_${shapeOf(output)}"
    val source =
        "pub(crate) fn $name(${(listOf("$RECEIVER: ${self.toTokenStream()}") + parameters).joinToString(", ")}) " +
            "-> ${output.toTokenStream()} ${concrete.foldBlock(method.block).toTokenStream()}"
    val item = SynAstFragmentParser.parseRawFile(lexTokenStreamOrNull(source) ?: return null)?.items?.singleOrNull() as? Item.Fn ?: return null
    return ArrayFunction(call.impl.module, item)
}

private const val RECEIVER = "array"

/** The methods of a slice whose argument is a slice as well. */
private val TAKING_A_SLICE = setOf("copy_from_slice", "clone_from_slice", "extend_from_slice", "starts_with", "ends_with")

private fun shapeOf(type: SynType): String =
    when (val plain = unwrapSynType(type)) {
        is SynType.Array -> "${shapeOf(plain.elem)}x${plain.len.toTokenStream()}"
        else ->
            plain
                .toTokenStream()
                .toString()
                .replace(Regex("""\W+"""), "_")
                .trim('_')
                .lowercase()
    }

internal fun TokenStream.hasAnyIdent(names: Set<String>): Boolean =
    clone().toList().any { tree ->
        when (tree) {
            is TokenTree.Ident -> tree.value.toString() in names
            is TokenTree.Group -> tree.value.stream().hasAnyIdent(names)
            else -> false
        }
    }

/** Whether [e] is `start..`. */
private fun isOpenRange(e: Expr): Boolean = (unwrapExprParens(e) as? Expr.Range)?.let { it.start != null && it.end == null } == true

/** Whether a function may hold a `start..` in a value: one that it is given, or a local. */
private fun holdsOpenRange(sig: Signature, block: Block): Boolean =
    sig.inputs.toList().any {
        (it as? FnArg.Typed)
            ?.patType
            ?.ty
            ?.toTokenStream()
            ?.hasAnyIdent(setOf("RangeFrom")) == true
    } || block.toTokenStream().hasOpenRange()

private fun TokenStream.hasOpenRange(): Boolean {
    val trees = clone().toList()
    return trees.indices.any { at ->
        val tree = trees[at]
        (tree is TokenTree.Group && tree.value.stream().hasOpenRange()) || "..;".indices.all { trees.getOrNull(at + it)?.isPunct("..;"[it]) == true }
    }
}

private fun TokenTree.isPunct(char: Char): Boolean = this is TokenTree.Punct && value.asChar() == char
