package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.gen.Fold

/** Where a body stands: its module, and the implementation around it. */
internal class Place(
    val module: List<String>,
    val impl: Item.Impl? = null,
    /** What the functions around this place declare in their bodies. */
    val declared: Map<String, CrateItem> = emptyMap(),
) {
    fun inside(module: String) = Place(this.module + module, impl)

    fun of(impl: Item.Impl) = Place(module, impl, declared)

    /** The place of a function that the body [block] declares. */
    fun declaring(block: Block): Place {
        val items = block.declaredItems(module)
        return if (items.isEmpty()) this else Place(module, impl, declared + items)
    }
}

private val EXPECTED_PANIC = Regex("should_panic\\s*\\(\\s*expected\\s*=\\s*\"([^\"\\\\]+)\"")

/** What rustc infers of the bodies of the crate being translated, for each target profile. */
internal class CrateInference(
    private val crate: ExpandedCrate,
) {
    private val compiled = hashMapOf<CfgTargetProfile, CompiledCrate>()
    private val cycles = hashMapOf<List<CfgTargetProfile>, Set<Pair<List<String>, String>>>()
    private val differsByTarget: Boolean by lazy(LazyThreadSafetyMode.NONE) {
        !crate.isOfIntegrationTest && crate.sources.any { (_, text) -> "target_arch" in text || SYSTEM_PREDICATES.any { it in text } }
    }

    /** What the tests of the crate look for in the message of a panic: `#[should_panic(expected = "…")]`. */
    val expectedPanics: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        crate.sources.flatMapTo(linkedSetOf()) { (_, text) -> EXPECTED_PANIC.findAll(text).map { it.groupValues[1] } }
    }

    /** What the crates declare that this one is compiled with. */
    var dependencies: List<CrateFile> = emptyList()
        set(declared) {
            if (field === declared || declared.isEmpty()) return
            field = declared
            compiled.clear()
            cycles.clear()
        }

    private fun current(): CompiledCrate {
        val profile = TranslationSession.cfgTargetProfile
        return compiled.getOrPut(profile) { CompiledCrate(crate.files(profile), dependencies) }
    }

    /**
     * Whether the constant [name] of [module] is in one of those files that need each other while they are initialized, on any
     * target: which files a file needs can depend on the target, where the Kotlin for several of them is written once.
     */
    fun isInInitializationCycle(module: List<String>, name: String): Boolean {
        val profile = TranslationSession.cfgTargetProfile
        val constant = index.fileModule(module) to name
        if (constant in cycles.getOrPut(listOf(profile)) { InitializationCycles(index).constants }) return true
        if (!differsByTarget) return false
        val product = profile.copy(enabledCfgFlags = profile.enabledCfgFlags - "test", disabledCfgFlags = profile.disabledCfgFlags + "test")
        val targets = ArchitectureTarget.all.profiles(product).distinctBy { Triple(it.targetArch, it.targetOs, it.systems.isNotEmpty()) }
        return constant in
            cycles.getOrPut(targets) {
                targets.flatMapTo(hashSetOf()) { target ->
                    TranslationSession.cfgTargetProfile = target
                    InitializationCycles(CrateIndex(crate.compile(target))).constants.also { TranslationSession.cfgTargetProfile = profile }
                }
            }
    }

    /** [file] with what rustc infers of its calls written out. */
    fun rewrite(file: File): File {
        val of = if (crate.sources.isEmpty()) CompiledCrate(listOf(CrateFile(emptyList(), file))) else current()
        return InferredCalls(of, of.moduleOf(file) ?: return file).foldFile(file)
    }

    /** The types of the expressions of [file], a file of the crate or a part of one. */
    fun typesOf(file: File): ExpressionTypes? {
        val of = if (crate.sources.isEmpty()) CompiledCrate(listOf(CrateFile(emptyList(), file))) else current()
        return ExpressionTypes(of, of.moduleOf(file) ?: return null, file)
    }

    /** The package beneath the crate's own that the items of [module] are in. */
    fun packageOf(module: List<String>): String = index.fileModule(module).joinToString(".", transform = ::rustModuleIdentToKotlin)

    /** The items of the crate, as the target profile that is translated compiles them. */
    val index: CrateIndex get() = current().index

    /**
     * The members that Cargo features and `cfg(test)` give types which [common], the profile of common code, has without them,
     * each with the module of its block. They are extensions, as [FeatureItems] and the files of tests write them, which a file
     * of another package has to import.
     */
    fun membersAddedTo(common: CfgTargetProfile): Map<String, List<List<String>>> {
        val feature = TranslationSession.cfgTargetProfile
        val hasFeatures = feature.enabledFeatures.orEmpty().isNotEmpty() && feature.enabledFeatures != common.enabledFeatures
        val hasTests = "test" in feature.enabledCfgFlags && "test" !in common.enabledCfgFlags
        if (crate.sources.isEmpty() || !(hasFeatures || hasTests)) return emptyMap()
        val product = feature.copy(enabledCfgFlags = feature.enabledCfgFlags - "test", disabledCfgFlags = feature.disabledCfgFlags + "test")

        fun isAdded(attributes: List<Attribute>): Boolean {
            if (hasFeatures && featurePartitionOf(attributes, emptyMap()) != null) return true
            if (!hasTests) return false
            TranslationSession.cfgTargetProfile = product
            return isDocOnlyCfgAttribute(attributes).also { TranslationSession.cfgTargetProfile = feature }
        }
        val index = index
        TranslationSession.cfgTargetProfile = common
        val without = this.index
        TranslationSession.cfgTargetProfile = feature
        val commonTypes = without.items.mapTo(hashSetOf()) { it.path }
        return index.impls
            .filter { it.item.traitPath == null }
            .flatMap { impl ->
                val path = (unwrapSynType(impl.item.selfType) as? SynType.Path)?.path?.cleanIdentStrings() ?: return@flatMap emptyList()
                val type = index.resolve(path, impl.module)?.takeIf { it.path in commonTypes } ?: return@flatMap emptyList()
                impl.item.items
                    .filter { !implItemHasDocOnlyCfg(it) && isAdded(impl.item.attrs + it.attributes) }
                    .mapNotNull { member ->
                        when (member) {
                            is ImplItem.Fn -> rustFunctionIdentToKotlin(member.sig.ident.toString())
                            is ImplItem.Const -> member.ident.cleanIdent()
                            else -> null
                        }
                    }.map { "${rustTypeIdentToKotlin(type.path.last())}.$it" to impl.module }
            }.groupBy({ it.first }, { it.second })
    }

    /** The struct that the crate declares as [name], where it declares one only. */
    fun structNamed(name: String): Item.Struct? = current().structs[name]?.singleOrNull()
}

/** The files of a crate as one target profile compiles them. */
internal class CompiledCrate(
    private val files: List<CrateFile>,
    dependencies: List<CrateFile> = emptyList(),
) {
    val index = CrateIndex(files, dependencies)

    val structs: Map<String, List<Item.Struct>> by lazy(LazyThreadSafetyMode.NONE) {
        index.items.mapNotNull { it.item as? Item.Struct }.groupBy { it.ident.cleanIdent() }
    }

    /** The names whose mention in a body leaves something for rustc to infer that Kotlin does not. */
    private val inferred: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        buildSet {
            for (item in index.items) {
                val generics = (item.item as? Item.Fn)?.sig?.generics ?: (item.item as? Item.Struct)?.generics ?: continue
                if (generics.hasConst()) add(item.path.last())
            }
            for (impl in index.impls) {
                impl.item
                    .fns()
                    .filter { it.sig.generics.hasConst() }
                    .mapTo(this) { it.sig.cleanFnName() }
            }
            val aliases = index.items.mapNotNull { item -> (item.item as? Item.ItemType)?.let { item.path.last() to it.ty.toTokenStream() } }
            do {
                val grew = addAll(aliases.filter { (_, of) -> of.hasAnyIdent(this) }.map { it.first })
            } while (grew)
        }
    }

    /** The functions with a type parameter that only their result has: `fn generate<T: Random>(rng: &Rng) -> T`. */
    private val untold: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        val functions = index.items.mapNotNull { (it.item as? Item.Fn)?.sig } + index.impls.flatMap { impl -> impl.item.fns().map { it.sig } }
        functions.filter { onlyInResult(it, it.generics).isNotEmpty() }.mapTo(hashSetOf()) { it.cleanFnName() }
    }

    /** The functions of types whose parameters only the result tells: `zero` of `impl<E> Elem<E> { fn zero() -> Self }`. */
    private val ofUntoldTypes: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        index.impls
            .filter { it.item.traitPath == null }
            .flatMap { impl ->
                impl.item
                    .fns()
                    .map { it.sig }
                    .filter { !it.hasSelfReceiver() && onlyInResult(it, impl.item.generics).isNotEmpty() }
            }.mapTo(hashSetOf()) { it.cleanFnName() }
    }

    /** The structs with a type parameter that only a `PhantomData` in them has. */
    private val ofPhantoms: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        index.items
            .mapNotNull { it.item as? Item.Struct }
            .filter { it.hasPhantomParameter() }
            .mapTo(hashSetOf()) { it.ident.cleanIdent() }
    }

    /** The functions that take a function of type parameters of their own. */
    private val takingFunctions: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        val functions = index.items.mapNotNull { (it.item as? Item.Fn)?.sig } + index.impls.flatMap { impl -> impl.item.fns().map { it.sig } }
        functions.filter { it.functionsOfOwnTypes().isNotEmpty() }.mapTo(hashSetOf()) { it.cleanFnName() }
    }

    /** `collect`, where the crate has a type parameter that is made by it, and the functions whose caller says what is made. */
    private val ofCollected: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        val generics = index.items.mapNotNull { (it.item as? Item.Fn)?.sig?.generics } + index.impls.flatMap { impl -> impl.item.fns().map { it.sig.generics } + impl.item.generics }
        val isMade = generics.any { own -> own.parameterNames().any { name -> own.boundsOf(name).any { it.lastCleanIdent() == "FromIterator" } } }
        if (!isMade) return@lazy emptySet()
        index.impls.flatMap { impl -> impl.item.fns().filter { impl.item.collectedParameters(it.sig).isNotEmpty() } }.mapTo(hashSetOf("collect")) { it.sig.cleanFnName() }
    }

    /** The methods of the crate's traits that take integers, which a literal given to one of a `dyn Trait` has to be. */
    private val ofObjects: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        index.items
            .flatMap { (it.item as? Item.Trait)?.items.orEmpty() }
            .filterIsInstance<TraitItem.Fn>()
            .map { it.sig }
            .filter { sig -> sig.hasSelfReceiver() && sig.inputs.toList().any { ((it as? FnArg.Typed)?.patType?.ty as? SynType.Path)?.path?.lastCleanIdent() in RustType.INTEGERS } }
            .mapTo(hashSetOf()) { it.cleanFnName() }
    }

    private fun onlyInResult(sig: Signature, generics: Generics): List<String> {
        val output = extractReturnSynType(sig.output)?.toTokenStream() ?: return emptyList()
        val inputs = sig.inputs.toTokenStream()
        val bounds = "${sig.generics.toTokenStream()} ${sig.generics.whereClause?.toTokenStream()}"
        val isOfType = generics !== sig.generics
        if (isOfType && inputs.hasAnyIdent(setOf("Self"))) return emptyList()
        return generics.typeParameters().filter { name ->
            output.hasAnyIdent(if (isOfType) setOf(name, "Self") else setOf(name)) &&
                !inputs.hasAnyIdent(setOf(name)) &&
                !Regex("""->[^,{]*\b$name\b""").containsMatchIn(bounds)
        }
    }

    private fun Generics.typeParameters(): List<String> = params.toList().mapNotNull { (it as? GenericParam.TypeParam)?.ident?.cleanIdent() }

    fun isUntold(function: String?, place: Place): Boolean = function in untold || function in untoldIn(place)

    /** Those of the functions that the bodies around [place] declare. */
    private fun untoldIn(place: Place): Set<String> =
        place.declared.filterValues { declared -> (declared.item as? Item.Fn)?.sig?.let { onlyInResult(it, it.generics).isNotEmpty() } == true }.keys

    fun isOfUntoldType(function: String?): Boolean = function in ofUntoldTypes

    /** The functions whose result is a projection: `Elem<<(A, B) as Product>::Output>`. */
    private val projecting: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        (index.items.mapNotNull { (it.item as? Item.Fn)?.sig } + index.impls.flatMap { impl -> impl.item.fns().map { it.sig } })
            .filter { sig -> extractReturnSynType(sig.output)?.toTokenStream()?.hasProjection() == true }
            .mapTo(hashSetOf()) { it.cleanFnName() }
    }

    /** Whether Kotlin needs the type of a local that is [value] written. */
    fun needsType(value: Expr): Boolean = value.toTokenStream().hasAnyIdent(projecting)

    private fun Generics.hasConst(): Boolean = params.toList().any { it is GenericParam.ConstParam }

    /** The methods of the traits of [ShapeImplementations], and the functions that ask those traits of a parameter. */
    private val ofShapes: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        val traits = TranslationSession.foreignTraits.shapes.structs.keys
        if (traits.isEmpty()) return@lazy emptySet()
        val functions = index.items.mapNotNull { (it.item as? Item.Fn)?.sig } + index.impls.flatMap { impl -> impl.item.fns().map { it.sig } }
        val asking =
            functions.filter { sig ->
                sig.inputs.toList().any { input -> ((input as? FnArg.Typed)?.patType?.ty as? SynType.ImplTrait)?.toTokenStream()?.hasAnyIdent(traits) == true }
            }
        val methods = index.items.filter { it.path.last() in traits }.flatMap { (it.item as? Item.Trait)?.items.orEmpty().filterIsInstance<TraitItem.Fn>() }
        (asking + methods.map { it.sig }).mapTo(hashSetOf()) { it.cleanFnName() }
    }

    private val inferredAnywhere: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        inferred + index.arrayMethods.keys + untold + ofUntoldTypes + projecting + ofShapes + ofPhantoms + takingFunctions + ofObjects + ofCollected + setOf("try_into", "default", "From", "size_of", "align_of")
    }

    /** Whether [tokens], a body at [place], may leave something out that [InferredCalls] writes. */
    fun leavesOut(place: Place, tokens: TokenStream): Boolean {
        val impl = place.impl
        val isInferredType = impl != null && (impl.generics.hasConst() || impl.selfType.toTokenStream().hasAnyIdent(inferred))
        return tokens.hasAnyIdent(if (isInferredType) inferredAnywhere + "Self" else inferredAnywhere) || tokens.hasAnyIdent(untoldIn(place))
    }

    /** The functions that the crate calls instead of the methods of [CrateIndex.arrayMethods]. */
    val arrayFunctions: List<ArrayFunction> by lazy(LazyThreadSafetyMode.NONE) {
        val found = linkedMapOf<String, ArrayFunction>()
        for (file in files) {
            object : BodyVisitor(this, file.module) {
                override fun visitBody(tokens: TokenStream, types: () -> TypeInference, action: () -> Unit) {
                    if (tokens.hasAnyIdent(index.arrayMethods.keys)) {
                        val inferred = types()
                        for (call in inferred.arrayCalls.values) arrayFunctionFor(call, inferred)?.let { found[it.name] = it }
                    }
                }
            }.visitFile(file.file)
        }
        found.values.toList()
    }

    /** What each module declares, for a file to be known by. */
    private val heads: List<Pair<List<String>, Set<String>>> by lazy(LazyThreadSafetyMode.NONE) {
        buildList {
            fun visit(module: List<String>, items: List<Item>) {
                add(module to headsOf(items))
                for (item in items) {
                    if (item is Item.Mod) (item.content as? ModContent.Inline)?.let { visit(module + item.ident.cleanIdent(), it.items) }
                }
            }
            for (file in files) visit(file.module, file.file.items)
        }
    }

    /** The module that [file] holds, or holds a part of. */
    fun moduleOf(file: File): List<String>? {
        files.firstOrNull { it.file === file }?.let { return it.module }
        val declared = headsOf(file.items.filterNot(::itemHasDocOnlyCfg))
        if (declared.isEmpty()) return null
        val possible = heads.filter { (_, all) -> all.containsAll(declared) }
        // The tests of two modules can read the same: those are meant that are in the file being translated.
        val translated = translatedModule()
        val own = possible.filter { (module, _) -> index.fileModule(module) == translated }
        own.ifEmpty { possible }.minByOrNull { (_, all) -> all.size }?.let { return it.first }
        // What was rewritten of the file reads otherwise than in the crate: it is the module that alone has the most of what is left.
        val candidates = if (translated != null) heads.filter { (module, _) -> index.fileModule(module) == translated } else heads
        val alone =
            declared.mapNotNull { head ->
                candidates
                    .filter { (_, all) -> head in all }
                    .map { it.first }
                    .distinct()
                    .singleOrNull()
                    ?: heads
                        .filter { (_, all) -> head in all }
                        .map { it.first }
                        .distinct()
                        .singleOrNull()
            }
        val counts = alone.groupingBy { it }.eachCount()
        val most = counts.values.maxOrNull() ?: return null
        return counts.filterValues { it == most }.keys.singleOrNull()
    }

    /** The module whose file is being translated, or null where none is. */
    private fun translatedModule(): List<String>? {
        val path = TranslationSession.translatedPath?.removeSuffix(".rs")?.split('/') ?: return null
        val place = if (path.last() in ExpandedCrate.MODULE_ROOTS) path.dropLast(1) else path
        return files.map { it.module }.filter { place.takeLast(it.size) == it }.maxByOrNull { it.size }
    }

    /** What [items] declare and use, with the same of each module inside them: all that a file of inline tests has. */
    private fun headsOf(items: List<Item>): Set<String> =
        items.flatMapTo(hashSetOf()) { item ->
            val inline = (item as? Item.Mod)?.content as? ModContent.Inline
            if (inline == null) listOfNotNull(headOf(item)) else headsOf(inline.items).map { "${item.ident.cleanIdent()}::$it" }
        }

    private fun headOf(item: Item): String? =
        when (item) {
            is Item.Use -> "use ${item.tree.toTokenStream()}"
            is Item.Fn -> "fn ${item.sig.toTokenStream()}"
            is Item.Struct -> "struct ${item.ident} ${item.fields.toTokenStream()}"
            is Item.Enum -> "enum ${item.ident}"
            is Item.Trait -> "trait ${item.ident}"
            is Item.Const -> "const ${item.ident} ${item.ty.toTokenStream()}"
            is Item.Static -> "static ${item.ident} ${item.ty.toTokenStream()}"
            is Item.Impl ->
                "impl ${item.traitPath?.path?.toTokenStream()} for ${item.selfType.toTokenStream()} " +
                    item.items.filterIsInstance<ImplItem.Fn>().joinToString(" ") { it.sig.ident.toString() }
            else -> null
        }

    private fun scopeOf(place: Place, generics: Generics?): TypeScope {
        val parameters =
            listOfNotNull(place.impl?.generics, generics)
                .flatMap { it.params.toList() }
                .mapNotNull { parameter ->
                    when (parameter) {
                        is GenericParam.ConstParam -> parameter.ident.cleanIdent().let { it to RustType.Constant(parseRustExpr(it), null) }
                        is GenericParam.TypeParam -> parameter.ident.cleanIdent().let { it to RustType.Named(it, emptyList(), isParameter = true) }
                        else -> null
                    }
                }.toMap()
        val bounds =
            listOfNotNull(place.impl?.generics, generics).let { all ->
                parameters.keys.associateWith { name -> all.flatMap { it.boundsOf(name) } }.filterValues { it.isNotEmpty() }
            }
        val bare = TypeScope(place.module, parameters, declared = place.declared, bounds = bounds)
        val impl = place.impl ?: return bare
        val self = TypeInference(index, bare, RustType.Unknown()).typeOf(impl.selfType, bare)
        return TypeScope(place.module, parameters, self, impl.associatedTypes(), place.declared, bounds)
    }

    /** The types of [block], the body of the function that [sig] declares at [place]. */
    fun typesIn(place: Place, sig: Signature, block: Block): TypeInference {
        val scope = scopeOf(place, sig.generics)
        val returned = TypeInference(index, scope, RustType.Unknown()).typeOf(sig.output, scope)
        return TypeInference(index, scope, returned).also { it.body(sig.inputs.toList(), block) }
    }

    /** The types of [value], which a constant of type [type] is at [place]. */
    fun typesIn(place: Place, type: SynType, value: Expr): TypeInference {
        val scope = scopeOf(place, null)
        return TypeInference(index, scope, RustType.Unknown()).also { it.expr(value, it.typeOf(type, scope)) }
    }

    /** [type] as [module] writes it, or null where a part of it is not known. */
    fun written(type: RustType, module: List<String>, types: TypeInference): SynType? = textOf(type, module, types)?.let(::parseRustTypeOrNull)

    /** The name of [type] where [module] has an alias of that name for it, as `type Error = error::Error<u64>;` is. */
    private fun aliasOf(type: RustType.Named, module: List<String>, types: TypeInference): String? {
        val alias = index.resolve(listOf(type.name), module) ?: return null
        val declared = (alias.item as? Item.ItemType)?.takeIf { it.generics.parameterNames().isEmpty() } ?: return null
        return type.name.takeIf { !types.differ(types.typeOf(declared.ty, TypeScope(alias.module)), type) }
    }

    private fun textOf(type: RustType, module: List<String>, types: TypeInference): String? {
        val known = types.known(type) as? RustType.Named ?: return null
        val arguments =
            known.arguments.map { argument ->
                when (val one = types.known(argument)) {
                    is RustType.Constant -> "{ ${here(one, module).toTokenStream()} }"
                    else -> textOf(one, module, types) ?: return null
                }
            }
        val generics = if (arguments.isEmpty()) "" else arguments.joinToString(", ", "<", ">")
        return when {
            known.item != null -> aliasOf(known, module, types) ?: (pathOf(known.item, module).joinToString("::") + generics)
            known.name == RustType.TUPLE -> arguments.joinToString("", "(", ")") { "$it, " }
            known.name == RustType.ARRAY -> "[${arguments[0]}; ${arguments[1].removeSurrounding("{ ", " }")}]"
            known.name == RustType.SLICE -> "&[${arguments[0]}]"
            known.name == RustType.MUT_SLICE -> "&mut [${arguments[0]}]"
            known.name == RustType.POINTER -> "*const ${arguments[0]}"
            known.name == RustType.MUT_POINTER -> "*mut ${arguments[0]}"
            known.name == "Wrapping" -> "core::num::Wrapping$generics"
            known.name == "str" -> "&str"
            known.name == "String" -> "alloc::string::String"
            known.isParameter || known.name in WRITABLE || cNumberNamed(known.name) != null -> known.name + generics
            known.name in RustType.NON_ZERO -> "core::num::${known.name}"
            known.name == "RangeFrom" -> "core::ops::${known.name}$generics"
            else -> null
        }
    }

    /** The names that [module] has for [item]. */
    fun pathOf(item: CrateItem, module: List<String>): List<String> {
        val name = item.path.last()
        val dependency = item.path.first()
        if (dependency.startsWith(DEPENDENCY)) return listOf(dependency.removePrefix(DEPENDENCY)) + item.path.drop(1)
        return if (index.resolve(listOf(name), module)?.path == item.path) listOf(name) else listOf("crate") + item.path
    }

    /** [value] as [module] names it. */
    fun here(value: RustType.Constant, module: List<String>): Expr {
        val from = value.module ?: return value.expr
        if (from == module) return value.expr
        return object : Fold() {
            override fun foldExpr(e: Expr): Expr {
                val path = (e as? Expr.Path)?.path?.takeIf { e.qself == null } ?: return super.foldExpr(e)
                val segments = path.cleanIdentStrings()
                val item = index.resolve(segments, from) ?: return super.foldExpr(e)
                if (index.resolve(segments, module)?.path == item.path) return e
                return parseRustExpr((listOf("crate") + item.path).joinToString("::"))
            }
        }.foldExpr(value.expr)
    }

    private companion object {
        val WRITABLE =
            setOf("Option", "Result", "Vec", "String", "Box", "bool", "char", "f32", "f64") +
                listOf("8", "16", "32", "64", "128", "size").flatMap { listOf("u$it", "i$it") }
    }
}

/** A value for each of some expressions. Two that read the same are two expressions. */
internal class ExprMap<V> : NodeMap<Expr, V>() {
    override fun keyOf(node: Expr): String {
        val e = node
        return when (e) {
            is Expr.MethodCall -> ".${e.method}"
            is Expr.Call -> "(${e.args.size} ${(e.func as? Expr.Path)?.path?.lastCleanIdent()}"
            is Expr.Path -> e.path.lastCleanIdent().orEmpty()
            else -> e::class.simpleName.orEmpty()
        }
    }
}

/** A value for each of some literals of patterns. */
internal class LitMap<V> : NodeMap<Lit, V>() {
    override fun keyOf(node: Lit): String = node.toTokenStream().toString()
}

/** A value for each of some parts of a file, where two that read the same are two. */
internal abstract class NodeMap<K : Any, V> {
    private val found = hashMapOf<String, MutableList<Pair<K, V>>>()

    val values: List<V> get() = found.values.flatMap { bucket -> bucket.map { it.second } }

    operator fun get(node: K): V? = found[keyOf(node)]?.lastOrNull { it.first === node }?.second

    operator fun set(node: K, value: V) {
        found.getOrPut(keyOf(node)) { mutableListOf() } += node to value
    }

    /** What is quick to read of [node] and keeps most others apart from it. */
    protected abstract fun keyOf(node: K): String
}

/** Whether a type of this starts with `<`, as in `<T as Trait>::Output`. */
private fun TokenStream.hasProjection(): Boolean {
    val trees = clone().toList()
    return trees.withIndex().any { (at, tree) ->
        when (tree) {
            is TokenTree.Punct -> tree.value.asChar() == '<' && (at == 0 || trees[at - 1] is TokenTree.Punct)
            is TokenTree.Group -> tree.value.stream().hasProjection()
            else -> false
        }
    }
}

internal fun parseRustTypeOrNull(source: String): SynType? =
    (SynAstFragmentParser.parseRawFile(lexTokenStreamOrNull("type T = $source;") ?: return null)?.items?.singleOrNull() as? Item.ItemType)?.ty
