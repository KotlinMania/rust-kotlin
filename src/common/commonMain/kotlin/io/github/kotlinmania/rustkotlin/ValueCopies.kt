package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.span

/** A value about to be read out of [source] into a place of its own. See [copyReadValue]. */
internal class CopiedRead(
    val source: Expr,
    val isWritten: Boolean,
)

/**
 * [rendered], the value read from the place [source], as a value of its own.
 *
 * Reading a place of a `Copy` type copies it in Rust. A Kotlin array or object is a reference, so the copy has to be
 * made wherever the new value or the old one can still be written. A path is copied only where [isWritten] says that
 * the new value is, since the place it names is most often not used again.
 */
internal fun KotlinJ2KEmitter.copyReadValue(
    source: Expr,
    rendered: String,
    isWritten: Boolean,
    selfTypeName: String?,
): String {
    val place = unwrapParenOrGroupExpr(source)
    val isPlace =
        when (place) {
            is Expr.Path -> isWritten && place.qself == null
            is Expr.Field -> true
            is Expr.Index -> unwrapParenOrGroupExpr(place.index) !is Expr.Range
            is Expr.Unary -> place.op is UnOp.Deref
            else -> false
        }
    if (!isPlace || rendered.endsWith(".copyOf()") || rendered.endsWith(".copy()") || rendered.endsWith(".clone()")) return rendered
    if (place !is Expr.Unary && !readsValue(place, selfTypeName)) return rendered
    val type = inferExprRenderedType(place, selfTypeName)?.trim() ?: return rendered
    val head = type.headKotlinTypePath().simpleKotlinTypeName()
    val atom = if (isAtomicPostfixReceiver(place, rendered)) rendered else "($rendered)"
    return when {
        head == "RustArray" -> "$atom.copy()"
        place is Expr.Unary && head in setOf("SliceRef", "SliceMut") && isArrayPlace(place) -> {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            CoreIntrinsicLowering.registerCoreImport(this, "$coreNs.array.RustArray")
            "RustArray.fromSliceCopy($atom)"
        }
        type in PRIMITIVE_ARRAY_TYPES -> "$atom.copyOf()"
        isWritten && place is Expr.Unary && type.startsWith("List<") && isArrayPlace(place) -> "$atom.toMutableList()"
        isClonedCopyType(type) -> {
            memberResolvedCloneCallCount++
            recordMemberResolvedCoreExt("clone")
            "$atom.clone()"
        }
        else -> rendered
    }
}

/**
 * [rendered], what `let x = source` binds, as a value of its own. The name that [source] gives can be written as well:
 * `let before = block; block[0] = 1;`. It is where it is bound with `mut` and the [remaining] statements still use it.
 */
internal fun KotlinJ2KEmitter.copyBoundValue(
    source: Expr,
    rendered: String,
    isWritten: Boolean,
    remaining: List<Stmt>,
    selfTypeName: String?,
): String {
    val given = namesGiven(source)
    val isShared =
        isWritten ||
            given.any { name ->
                val raw = name.path.singleSegment()?.cleanIdent()
                raw != null && scopeBuilder.isWrittenLocal(raw) == true && isRawIdentReferencedInStmts(raw, remaining)
            }
    if (given.isEmpty() || unwrapParenOrGroupExpr(source) is Expr.Path) return copyReadValue(source, rendered, isShared, selfTypeName)
    val type = given.firstOrNull { readsValue(it, selfTypeName) }?.let { inferExprRenderedType(it, selfTypeName)?.trim() }
    return when {
        !isShared || type == null -> rendered
        type.headKotlinTypePath().simpleKotlinTypeName() == "RustArray" -> "($rendered).copy()"
        type in PRIMITIVE_ARRAY_TYPES -> "($rendered).copyOf()"
        isClonedCopyType(type) -> {
            memberResolvedCloneCallCount++
            recordMemberResolvedCoreExt("clone")
            "($rendered).clone()"
        }
        else -> rendered
    }
}

/** The names that [source] gives the value of: of a block its last, and of an `if` or a `match` those of its branches. */
private fun KotlinJ2KEmitter.namesGiven(source: Expr): List<Expr.Path> {
    fun last(block: Block): List<Expr.Path> =
        (block.stmts.toList().lastOrNull() as? Stmt.ExprStmt)?.takeIf { it.semiToken == null }?.let { namesGiven(it.expr) }.orEmpty()
    return when (val place = unwrapParenOrGroupExpr(source)) {
        is Expr.Path -> listOf(place).filter { it.qself == null }
        is Expr.BlockExpr -> last(place.block)
        is Expr.If -> last(place.thenBranch) + place.elseBranch?.let { namesGiven(it.expr) }.orEmpty()
        is Expr.Match -> place.arms.flatMap { namesGiven(it.body) }
        else -> emptyList()
    }
}

/** Whether [place] holds a value, and not a reference to one: `let r = self.out` copies the reference. */
private fun KotlinJ2KEmitter.readsValue(place: Expr, selfTypeName: String?): Boolean {
    val declared =
        when (place) {
            is Expr.Field -> declaredFieldType(place, selfTypeName)
            is Expr.Index -> declaredElementType(place, selfTypeName)
            else -> null
        } ?: sourceInitializerType(place) ?: expressionTypes?.typeOf(place)
    return declared != null && unwrapSynType(declared) !is SynType.Reference && unwrapSynType(declared) !is SynType.Ptr
}

private fun KotlinJ2KEmitter.declaredFieldType(place: Expr.Field, selfTypeName: String?): SynType? {
    val field = (place.member as? Member.Named)?.let { rustFieldIdentToKotlin(it.ident.toString()) } ?: return null
    val owner = inferExprRenderedType(place.base, selfTypeName)?.let(::expandAliasedType) ?: return null
    inspector.structFieldSynTypesByType[owner.simpleKotlinTypeName()]?.get(field)?.let { return it }
    return scopedAbiKeysForRenderedType(owner).firstNotNullOfOrNull {
        CrateFnAstRegistry.lookupStructFieldSynType(headerContext.crateFnAstRegistryKey, it, field)
    }
}

private fun KotlinJ2KEmitter.declaredElementType(place: Expr.Index, selfTypeName: String?): SynType? {
    val array = unwrapParenOrGroupExpr(place.expr)
    val declared = (array as? Expr.Field)?.let { declaredFieldType(it, selfTypeName) } ?: sourceInitializerType(array) ?: return null
    val pointee = (unwrapSynType(declared) as? SynType.Reference)?.elem ?: declared
    return declaredArray(pointee)?.elem ?: (unwrapSynType(pointee) as? SynType.Slice)?.elem
}

private fun KotlinJ2KEmitter.isArrayPlace(place: Expr.Unary): Boolean {
    val type = sourceInitializerType(place) ?: sourceInitializerType(place.expr) ?: return false
    return declaredArray(type) != null
}

/** Whether [renderedType] is a struct of this crate that is `Copy` and has a Kotlin `clone()` that copies it. */
private fun KotlinJ2KEmitter.isClonedCopyType(renderedType: String): Boolean {
    val owner = expandAliasedType(renderedType)
    val struct =
        inspector.structFieldSynTypesByType[owner.simpleKotlinTypeName()]?.let { file.findStructByKotlinName(owner.simpleKotlinTypeName()) }
            ?: scopedAbiKeysForRenderedType(owner).firstNotNullOfOrNull {
                CrateFnAstRegistry.lookupStruct(headerContext.crateFnAstRegistryKey, it)
            }
            ?: return false
    return hasDeriveTrait(struct.attrs, "Copy") && holdsWritableValue(struct, depth = 0)
}

private const val MAX_FIELD_DEPTH = 6

private fun KotlinJ2KEmitter.holdsWritableValue(struct: Item.Struct, depth: Int): Boolean =
    struct.fields.iter().asSequence().any { field ->
        val type = field.ty
        declaredValueArray(type) != null ||
            (
                depth < MAX_FIELD_DEPTH &&
                    (unwrapSynType(type) as? SynType.Path)
                        ?.let { CrateFnAstRegistry.lookupStruct(headerContext.crateFnAstRegistryKey, rustTypeIdentToKotlin(it.path.lastIdentText().orEmpty())) }
                        ?.let { holdsWritableValue(it, depth + 1) } == true
            )
    }

/**
 * The copy of a field a derived `clone()` makes: an array, a vector or a struct of its own, not the one the original
 * holds. [declared] is the type of the field in Rust.
 */
internal fun KotlinJ2KEmitter.cloneFieldText(name: String, renderedType: String, declared: SynType?): String {
    val type = expandValueAlias(renderedType)?.trim().orEmpty()
    // In a class that a function declares, a bare name is the function's own variable before it is the field.
    if (!name.startsWith("this.") && scopeBuilder.resolveLocalKotlinName(name) != null) return cloneFieldText("this.$name", renderedType, declared)
    return when {
        type.headKotlinTypePath().simpleKotlinTypeName() == "RustArray" -> "$name.copy()"
        type in PRIMITIVE_ARRAY_TYPES -> "$name.copyOf()"
        type.startsWith("MutableList<") -> "$name.toMutableList()"
        isClonedOnItsOwn(type, declared) -> {
            memberResolvedCloneCallCount++
            recordMemberResolvedCoreExt("clone")
            if (type.endsWith("?")) "$name?.clone()" else "$name.clone()"
        }
        else -> name
    }
}

/** Whether a value of this type has a `clone()` that the clone of what holds it needs, for the two to be apart. */
private fun KotlinJ2KEmitter.isClonedOnItsOwn(type: String, declared: SynType?): Boolean {
    if (headerContext.rawAbiMode || headerContext.finalClasses || declared == null) return false
    val unwrappedDeclared = unwrapSynType(unwrapPaddingSynType(declared))
    if (unwrappedDeclared is SynType.Reference || unwrappedDeclared is SynType.Ptr || unwrappedDeclared is SynType.Array) return false
    val nonNullType = type.removeSuffix("?")
    val head = nonNullType.asKotlinRenderedType()?.simpleName
    if (head in OWNED_BUFFERS && head !in inspector.declaredTypeNames) return true
    if (head in CLONED_ITERATORS && !hasCrateDeclaredTrait("Iterator")) return true
    if (type.startsWith("List<") ||
        head in NON_CLONED_SCALAR_OR_PTR_HEADS ||
        head?.let(::cNumberNamed) != null ||
        resolveNumericKind(nonNullType) != null ||
        (head != null && file.findUnionByKotlinName(head) != null)
    ) {
        return false
    }
    return expressionTypes?.hasOwnClone(unwrappedDeclared) == true
}

private val NON_CLONED_SCALAR_OR_PTR_HEADS = setOf("ConstPtr", "MutPtr", "CFnPtr", "Usize", "Isize", "U128", "I128")
private val OWNED_BUFFERS = setOf("Vec", "RustAllocString")
private val CLONED_ITERATORS = setOf("FlatMap", "Peekable", "Iter", "Once", "Rev", "Copied", "RChunks", "RChunksExact")

/**
 * The derived `clone()` of an enum whose variants hold arrays: the copy has arrays of its own. Null for an enum that
 * holds none, where the library's `clone()` gives the value itself.
 */
internal fun KotlinJ2KEmitter.enumCloneText(item: Item.Enum, typeName: String, indent: String): String? {
    if (!hasDeriveTrait(item.attrs, "Clone")) return null
    val branches =
        item.variants.toList().filterNot { isDocOnlyCfgAttribute(it.attrs) }.map { variant ->
            val fields = variant.fields.toList()
            val names =
                fields.mapIndexed { at, field -> field.ident?.let { rustFieldIdentToKotlin(it.toString()) } ?: tupleFieldPropertyName(at, fields.size) }
            val copies = fields.zip(names).map { (field, name) -> cloneFieldText("this.$name", renderType(field.ty, typeName), field.ty) }
            val variantName = rustTypeIdentToKotlin(variant.ident.toString())
            variantName to copies.takeIf { it != names.map { name -> "this.$name" } }
        }
    if (branches.all { it.second == null }) return null
    val lines = branches.joinToString("") { (name, copies) -> "$indent        is $name -> ${copies?.let { "$name(${it.joinToString(", ")})" } ?: "this"}\n" }
    return "${indent}public open fun clone(): $typeName =\n$indent    when (this) {\n$lines$indent    }"
}

/** `[value; N]` copies `value` into each element: one Kotlin object in all of them would be written as one. */
internal fun KotlinJ2KEmitter.copyRepeatedValue(value: Expr, name: String): String {
    val type = inferExprRenderedType(value, null)?.trim() ?: return name
    return when {
        type.headKotlinTypePath().simpleKotlinTypeName() == "RustArray" -> "$name.copy()"
        type in PRIMITIVE_ARRAY_TYPES -> "$name.copyOf()"
        isClonedCopyType(type) -> {
            memberResolvedCloneCallCount++
            recordMemberResolvedCoreExt("clone")
            "$name.clone()"
        }
        else -> name
    }
}

/** `mut h: [T; N]`: the function writes an array of its own, not the caller's. */
internal fun KotlinJ2KEmitter.isWrittenArrayParameter(arg: FnArg.Typed): Boolean =
    (unwrapTransparentPat(arg.patType.pat) as? Pat.Ident)?.mutability != null && declaredValueArray(arg.patType.ty) != null

internal fun KotlinJ2KEmitter.arrayParameterCopy(arg: FnArg.Typed, name: String): String {
    val type = declaredValueArray(arg.patType.ty)?.let { renderType(it, null).trim() }
    return when {
        type?.headKotlinTypePath()?.simpleKotlinTypeName() == "RustArray" -> "$name.copy()"
        type in PRIMITIVE_ARRAY_TYPES -> "$name.copyOf()"
        else -> "$name.toMutableList()"
    }
}

internal fun KotlinJ2KEmitter.writtenArrayParameterShadow(arg: FnArg.Typed, rawName: String, indent: String): String {
    val parameter = scopeBuilder.resolveLocalKotlinName(rawName) ?: rustValueIdentToKotlin(rawName)
    val type = currentTypedLocals[parameter]?.trim()
    val local =
        if (headerContext.isBatchCrateOutput) {
            bindScopedValueIdent(rawName, arg.patType.pat.span(), mutable = false, baseKotlinName = parameter)
        } else {
            parameter
        }
    if (type != null) {
        val isList = type.startsWith("List<") || type.startsWith("MutableList<")
        currentTypedLocals = currentTypedLocals + (local to if (isList) "MutableList<${type.substringAfter('<')}" else type)
        if (isList) currentMutableListLocals = currentMutableListLocals + local
    }
    return "${indent}val $local = ${arrayParameterCopy(arg, parameter)}"
}

/**
 * `*state = value` for a `state: &mut [T; N]`: every element of the array [reference] refers to gets the new value.
 * Assigning to the Kotlin name would make the name refer to another array and leave the caller's as it was.
 */
internal fun KotlinJ2KEmitter.renderArrayWrite(reference: Expr, value: Expr, indent: String, selfTypeName: String?): String? {
    val place = unwrapParenOrGroupExpr(reference) as? Expr.Path ?: return null
    val local = extractSingleSegmentLocalKotlinName(place) ?: return null
    if (place.path.lastCleanIdent() in activeGuardBindingSubstitutions) return null
    val type = inferExprRenderedType(place, selfTypeName)?.trim() ?: return null
    if (isOwnedBuffer(type)) return "$local.cloneFrom(${renderExpr(value, indent, selfTypeName)})"
    val head = type.headKotlinTypePath().simpleKotlinTypeName()
    val isNativeArrayOrSlice = head in setOf("RustArray", "SliceMut")
    // Only a reference is dereferenced, so the name of an array here is always the caller's array.
    val isArray =
        isNativeArrayOrSlice ||
            type in PRIMITIVE_ARRAY_TYPES ||
            (type.startsWith("MutableList<") && sourceInitializerType(place)?.let(::declaredArray) != null)
    if (!isArray) return null
    val previousTarget = currentExpectedParseTargetType
    currentExpectedParseTargetType = type
    val rendered =
        try {
            renderExpr(value, "$indent    ", selfTypeName)
        } finally {
            currentExpectedParseTargetType = previousTarget
        }
    if (isNativeArrayOrSlice) return "$local.cloneFromSlice(${rendered.removeSuffix(".copy()")})"
    if (type in PRIMITIVE_ARRAY_TYPES) return "(${rendered.removeSuffix(".copyOf()")}).copyInto($local)"
    return "run {\n$indent    val newValue = $rendered\n$indent    for (i in newValue.indices) $local[i] = newValue[i]\n$indent}"
}

/** Whether [type] is a vector or a string of the library, which is written anew in its place. */
private fun KotlinJ2KEmitter.isOwnedBuffer(type: String): Boolean =
    type
        .asKotlinRenderedType()
        ?.takeIf { !it.isNullable }
        ?.simpleName
        ?.let { it in OWNED_BUFFERS && it !in inspector.declaredTypeNames } == true

/** Whether [target] is `*name` for a vector or a string that `name` borrows: the caller's is written, and `name` stays. */
internal fun KotlinJ2KEmitter.writesBorrowedBuffer(target: Expr): Boolean {
    val place = (unwrapParenOrGroupExpr(target) as? Expr.Unary)?.takeIf { it.op is UnOp.Deref } ?: return false
    val local = extractSingleSegmentLocalKotlinName(unwrapParenOrGroupExpr(place.expr)) ?: return false
    return currentTypedLocals[local]?.trim()?.let(::isOwnedBuffer) == true
}

/**
 * The type of the local of `let mut x = array`, where Kotlin holds the array in a list: a list that can be written.
 *
 * A type alias of the array is spelled out, since the alias names the read-only list. Null for any other local.
 */
internal fun KotlinJ2KEmitter.writtenListArrayType(pattern: Pat, initializer: Expr, selfTypeName: String?): String? {
    if (!isMutablePattern(pattern) || unwrapTransparentPat(pattern) !is Pat.Ident) return null
    val declared =
        (pattern as? Pat.TypeAscription)?.ty
            ?: (unwrapParenOrGroupExpr(initializer) as? Expr.Call)?.let { resolveCalleeExprReturnSynType(it.func, selfTypeName) }
            ?: return null
    val array = declaredValueArray(declared) ?: return null
    val type = renderType(array, selfTypeName).trim()
    return if (type.startsWith("MutableList<Wrapping<")) type else type.takeIf { it.startsWith("List<") }?.let { "Mutable$it" }
}

/** [rendered], a list made by [initializer], as a list of its own that can be written. */
internal fun KotlinJ2KEmitter.asMutableListValue(initializer: Expr, rendered: String): String =
    when {
        rendered.startsWith("Mutable") || rendered.startsWith("mutable") || rendered.endsWith(".toMutableList()") -> rendered
        initializer is Expr.Repeat && (rendered.startsWith("List(") || rendered.startsWith("List<")) -> "Mutable$rendered"
        initializer is Expr.Repeat && rendered.startsWith("run { val repeatElem") -> rendered.replaceFirst("; List", "; MutableList")
        initializer is Expr.Array && rendered.startsWith("listOf(") -> "mutable" + rendered.replaceFirstChar { 'L' }
        else -> "${atomicRecvExpr(initializer, rendered)}.toMutableList()"
    }

/** `array.into()` where the target is the array type itself: the array, in the form [targetType] has in Kotlin. */
internal fun renderArrayIntoItself(rendered: String, type: String?, targetType: String?): String? {
    val source = type?.trim() ?: return null
    val target = targetType?.trim() ?: return null
    val sourceHead = source.headKotlinTypePath().simpleKotlinTypeName()
    val targetHead = target.headKotlinTypePath().simpleKotlinTypeName()
    if (sourceHead == "RustArray" && targetHead in setOf("RustArray", "SliceRef", "SliceMut")) return rendered
    if (sourceHead == "SliceMut" && targetHead in setOf("SliceRef", "SliceMut")) return rendered
    if (sourceHead == "SliceRef" && targetHead == "SliceRef") return rendered
    val element = PrimitiveArrayTypeCatalog.elemType(target, "Float")
    return when {
        element != null && source == target -> rendered
        element != null && source in setOf("List<$element>", "MutableList<$element>") -> "$rendered.to$target()"
        source.startsWith("List<") && source == target -> rendered
        else -> null
    }
}

/**
 * An argument whose form follows from the type of its parameter alone: a list given to a `&[u8; N]` that Kotlin holds in
 * a primitive array, and the literal of a `Wrapping` integer. Null for any other argument.
 */
internal fun KotlinJ2KEmitter.renderArgumentOfKnownForm(callee: Expr, argIdx: Int, argument: Expr, indent: String, selfTypeName: String?): String? {
    val parameter = resolveCalleeExprParamSynType(callee, argIdx, selfTypeName) ?: return null
    val type = expandValueAlias(renderType(parameter, selfTypeName).trim()) ?: return null
    val value = unwrapParenOrGroupExpr(argument)
    if (type in PRIMITIVE_ARRAY_TYPES) {
        if ((unwrapSynType(parameter) as? SynType.Reference)?.mutability != null) return null
        val source = inferExprRenderedType(value, selfTypeName)?.trim() ?: return null
        if (!source.startsWith("List<") && !source.startsWith("MutableList<")) return null
        return renderArrayIntoItself(atomicRecvExpr(value, renderExpr(value, indent, selfTypeName)), source, type)
    }
    val kind = type.asKotlinRenderedType()?.singleArgOf("Wrapping")?.let(::resolveNumericKind) ?: return null
    val literal =
        (value as? Expr.Call)
            ?.takeIf { (it.func as? Expr.Path)?.path?.isIdent("Wrapping") == true }
            ?.args
            ?.toList()
            ?.singleOrNull() ?: return null
    if (unwrapParenOrGroupExpr(literal) !is Expr.Lit) return null
    registerCoreMemberImport("num.wrapping", "Wrapping")
    return "Wrapping(${renderTypedNumericInitializer(literal, kind, indent, selfTypeName)})"
}

/**
 * Whether [elem] may come as an object that holds the number: from a function that is passed, a list, or a value that could be missing.
 * Kotlin's JS compiler leaves such an object as it is in a `ulongArrayOf`, and takes the number out of it everywhere else.
 */
internal fun KotlinJ2KEmitter.mayComeBoxed(elem: Expr, selfTypeName: String?): Boolean =
    when (val value = unwrapParenOrGroupExpr(elem)) {
        is Expr.Index -> {
            val base = inferredRenderedType(value.expr, selfTypeName)
            base != null && base !in PRIMITIVE_ARRAY_TYPES
        }
        is Expr.Call -> {
            val name =
                (unwrapParenOrGroupExpr(value.func) as? Expr.Path)
                    ?.path
                    ?.segments
                    ?.toList()
                    ?.singleOrNull()
                    ?.ident
                    ?.cleanIdent()
            name != null && !isKnownFunctionLeafIdent(name)
        }
        is Expr.MethodCall -> value.method.cleanIdent().let { it == "expect" || it.startsWith("unwrap") }
        else -> false
    }

/** An array whose elements are set one at a time, in their order. */
internal fun KotlinJ2KEmitter.renderArraySetByElement(
    arrayType: String,
    elems: List<Expr>,
    elemKind: NumericKind?,
    indent: String,
    selfTypeName: String?,
): String {
    val name = "elems${closureLabelCounter++}"
    val sets =
        elems.withIndex().joinToString("; ") { (at, elem) ->
            "$name[$at] = ${renderTypedNumericInitializer(elem, elemKind, indent, selfTypeName)}"
        }
    return "$arrayType(${elems.size}).also { $name -> $sets }"
}
