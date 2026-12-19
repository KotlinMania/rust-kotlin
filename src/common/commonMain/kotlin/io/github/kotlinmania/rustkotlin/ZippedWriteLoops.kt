package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.rustkotlin.reused.starlark.AssignCount
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Pat
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.token.Brace
import io.github.kotlinmania.syn.token.Semi

/** One of the sequences a zipped loop goes through, and the name the loop gives its elements. */
private class ZippedSequence(
    val source: Expr,
    val ident: Ident?,
) {
    val rawName: String? = ident?.cleanIdent()
}

/**
 * `for (a, b) in x.iter_mut().zip(y) { *a = f(b); }`: a loop that writes elements of the sequences it goes through.
 *
 * Kotlin's `zip` hands out the elements and not the places they are in, so the loop goes through the indices of the
 * written sequences and `*a` is `x[index]`. A sequence that has no index is read with its iterator, after the others,
 * and the loop ends with the shortest. Null for a loop that writes none of them.
 */
internal fun KotlinJ2KEmitter.renderZippedWriteLoop(expr: Expr.ForLoop, indent: String, selfTypeName: String?): String? {
    if (expr.label != null) return null
    val unwrappedIter = unwrapParenOrGroupExpr(expr.expr)
    if (unwrappedIter is Expr.MethodCall &&
        unwrappedIter.method.cleanIdent() == "enumerate" &&
        unwrappedIter.args.isEmpty() &&
        unwrappedIter.turbofish == null
    ) {
        val tupleElems = (unwrapReferencePattern(expr.pat) as? Pat.Tuple)?.elems?.toList()
        if (tupleElems?.size == 2) {
            val idxUnwrapped = unwrapReferencePattern(tupleElems[0])
            val idxIdent = (idxUnwrapped as? Pat.Ident)?.takeIf { it.subpat == null }?.ident
            if (idxUnwrapped is Pat.Wild || idxIdent != null) {
                val secondPat = tupleElems[1]
                val partIdent = (unwrapReferencePattern(secondPat) as? Pat.Ident)?.takeIf { it.subpat == null }?.ident?.cleanIdent()
                val stmts = expr.body.stmts.toList()
                val firstLocal = stmts.firstOrNull() as? Stmt.Local
                val steppedInitExpr =
                    firstLocal
                        ?.init
                        ?.takeIf { it.diverge == null }
                        ?.expr
                        ?.let(::unwrapParenOrGroupExpr)
                val unwrapsStepped =
                    partIdent != null &&
                        firstLocal != null &&
                        steppedInitExpr is Expr.Path &&
                        steppedInitExpr.qself == null &&
                        steppedInitExpr.path.isIdent(partIdent)
                val effectivePat = if (unwrapsStepped) firstLocal.pat else secondPat
                val effectiveBody = if (unwrapsStepped) expr.body.copy(stmts = stmts.drop(1)) else expr.body
                renderZippedWrites(
                    unwrappedIter.receiver,
                    effectivePat,
                    effectiveBody,
                    atLeast = 2,
                    indent = indent,
                    selfTypeName = selfTypeName,
                    enumerateIdent = idxIdent,
                )?.let { return it }
            }
        }
    }
    return renderZippedWrites(expr.expr, expr.pat, expr.body, atLeast = 2, indent, selfTypeName)
}

/** The same loop written `x.iter_mut().zip(y).for_each(|(a, b)| *a = f(b))`, or over one sequence, `x.iter_mut().for_each(|a| *a ^= b)`. */
internal fun KotlinJ2KEmitter.renderZippedWriteForEach(expr: Expr.MethodCall, indent: String, selfTypeName: String?): String? {
    val closure = expr.args.first()?.let(::unwrapParenOrGroupExpr) as? Expr.Closure ?: return null
    val pattern = closure.inputs.toList().singleOrNull() ?: return null
    val body = unwrapParenOrGroupExpr(closure.body)
    val block = (body as? Expr.BlockExpr)?.takeIf { it.label == null }?.block ?: Block(Brace.default(), listOf(Stmt.ExprStmt(body, Semi.default())))
    if (returnsFromClosure(block)) return null
    return renderZippedWrites(expr.receiver, pattern, block, atLeast = 1, indent, selfTypeName)
}

private fun returnsFromClosure(block: Block): Boolean {
    var returns = false
    object : Visit() {
        override fun visitExprReturn(e: Expr.Return) {
            returns = true
        }

        override fun visitExprTry(e: Expr.Try) {
            returns = true
        }
    }.visitBlock(block)
    return returns
}

private fun KotlinJ2KEmitter.renderZippedWrites(
    chain: Expr,
    pattern: Pat,
    body: Block,
    atLeast: Int,
    indent: String,
    selfTypeName: String?,
    enumerateIdent: Ident? = null,
): String? {
    val sequences = mutableListOf<ZippedSequence>()
    if (!collectZippedSequences(chain, pattern, sequences) || sequences.size < atLeast) return null
    val written = sequences.filter { sequence -> sequence.rawName?.let { writesThroughReference(it, body) } == true }
    val types = sequences.map { inferExprRenderedType(it.source, selfTypeName)?.removeSuffix("?")?.trim() }
    if (written.isEmpty() || written.any { !isArrayOrListType(types[sequences.indexOf(it)]) }) return null

    val bodyIndent = "$indent    "
    val preparation = mutableListOf<String>()
    val indexed = mutableListOf<String>()
    val indexedIsNative = linkedSetOf<String>()
    val iterators = mutableListOf<String>()
    val references =
        sequences.mapIndexed { position, sequence ->
            val rendered =
                (if (sequence in written) renderWrittenPart(sequence.source, indent, selfTypeName) else null)
                    ?: renderExpr(sequence.source, indent, selfTypeName)
            val isName = (sequence.source as? Expr.Path)?.let { it.qself == null && it.path.segments.len() == 1 } == true
            val isNativeSliceOrArr =
                !headerContext.rawAbiMode &&
                    types[position]
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.asKotlinRenderedType()
                        ?.simpleName in setOf("SliceRef", "SliceMut", "RustArray")
            when {
                !isArrayOrListType(types[position]) || rendered.contains(".asSequence()") || rendered.contains("generateSequence") -> {
                    val atom = if (isAtomicPostfixReceiver(sequence.source, rendered)) rendered else "($rendered)"
                    "zipIter$position".also {
                        preparation += "val $it = $atom.iterator()"
                        iterators += it
                    }
                }
                isName ->
                    rendered.also {
                        indexed.add(it)
                        if (isNativeSliceOrArr) indexedIsNative.add(it)
                    }
                else ->
                    "zipSlice$position".also {
                        preparation += "val $it = $rendered"
                        indexed += it
                        if (isNativeSliceOrArr) indexedIsNative.add(it)
                    }
            }
        }
    val names = (sequences.mapNotNull { it.rawName } + listOfNotNull(enumerateIdent?.cleanIdent())).toSet()
    val index = listOf("i", "zipIdx", "zipIndex").firstOrNull { it !in names && scopeBuilder.resolveLocalKotlinName(it) == null } ?: "zipIdx0"
    val loopIndent = if (preparation.isEmpty()) indent else bodyIndent
    val previousSubstitutions = activeGuardBindingSubstitutions
    val loop =
        withComprehensionTypedScope {
            try {
                val firstLines = mutableListOf<String>()
                if (iterators.isNotEmpty()) firstLines += "if (${iterators.joinToString(" || ") { "!$it.hasNext()" }}) break"
                if (enumerateIdent != null) {
                    val enumRaw = enumerateIdent.cleanIdent()
                    val enumLocal =
                        scopeBuilder
                            .bindLocal(enumRaw, rustValueIdentToKotlin(enumRaw), enumerateIdent.span(), assignCount = AssignCount.AtMostOnce)
                            .kotlinName
                    currentTypedLocals = currentTypedLocals + (enumLocal to "Usize")
                    currentNullableLocals = currentNullableLocals - enumLocal
                    CoreIntrinsicLowering.registerCoreImport(this, "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.toUsize")
                    firstLines += "val $enumLocal = $index.toUsize()"
                }
                val slots = linkedMapOf<String, String>()
                for ((position, sequence) in sequences.withIndex()) {
                    val reference = references[position]
                    val element = types[position]?.let { extractIndexedElementRenderedType(it, selfTypeName) }
                    val slot = if (reference in iterators) "$reference.next()" else "$reference[$index]"
                    val raw = sequence.rawName
                    if (raw == null || sequence.ident == null) {
                        if (reference in iterators) firstLines += slot
                        continue
                    }
                    if (sequence in written) {
                        slots[raw] = slot
                        if (element != null) currentTypedLocals = currentTypedLocals + (slot to element)
                        continue
                    }
                    val local = scopeBuilder.bindLocal(raw, rustValueIdentToKotlin(raw), sequence.ident.span(), assignCount = AssignCount.AtMostOnce).kotlinName
                    currentTypedLocals = if (element == null) currentTypedLocals - local else currentTypedLocals + (local to element)
                    firstLines += "val $local = $slot"
                }
                activeGuardBindingSubstitutions = previousSubstitutions - names + slots
                val block = renderBlock(body, loopIndent, selfTypeName)
                val bound =
                    if (indexed.size == 1) {
                        val single = indexed.single()
                        if (single in indexedIsNative) "0 until $single.len.toInt()" else "$single.indices"
                    } else {
                        "0 until minOf(${indexed.joinToString(", ") { if (it in indexedIsNative) "$it.len.toInt()" else "$it.size" }})"
                    }
                val first = firstLines.joinToString("") { "\n$loopIndent    $it" }
                "for ($index in $bound) {$first${block.trimStart().removePrefix("{")}"
            } finally {
                activeGuardBindingSubstitutions = previousSubstitutions
            }
        }
    if (preparation.isEmpty()) return loop
    return (listOf("run {") + (preparation + loop).map { "$bodyIndent$it" } + "$indent}").joinToString("\n")
}

internal fun isArrayOrListType(renderedType: String?): Boolean =
    renderedType != null &&
        (
            renderedType in PRIMITIVE_ARRAY_TYPES ||
                renderedType.startsWith("List<") ||
                renderedType.startsWith("MutableList<") ||
                renderedType.startsWith("RustArray<") ||
                renderedType.startsWith("SliceRef<") ||
                renderedType.startsWith("SliceMut<")
        )

private fun KotlinJ2KEmitter.collectZippedSequences(chain: Expr, pattern: Pat, into: MutableList<ZippedSequence>): Boolean {
    val source = unwrapParenOrGroupExpr(unwrapTrailingIterReceiver(unwrapParenOrGroupExpr(chain)))
    val pat = unwrapReferencePattern(pattern)
    if (source is Expr.MethodCall && source.method.cleanIdent() == "zip" && source.args.len() == 1) {
        val parts = (pat as? Pat.Tuple)?.elems?.toList()?.takeIf { it.size == 2 } ?: return false
        val other = source.args.first() ?: return false
        return collectZippedSequences(source.receiver, parts[0], into) && collectZippedSequences(other, parts[1], into)
    }
    val borrowed = (source as? Expr.Reference)?.let { unwrapParenOrGroupExpr(it.expr) } ?: source
    return when {
        pat is Pat.Wild -> into.add(ZippedSequence(borrowed, null))
        pat is Pat.Ident && pat.subpat == null -> into.add(ZippedSequence(borrowed, pat.ident))
        else -> false
    }
}

private fun unwrapReferencePattern(pattern: Pat): Pat =
    when (pattern) {
        is Pat.Reference -> unwrapReferencePattern(pattern.pat)
        is Pat.PatParen -> unwrapReferencePattern(pattern.pat)
        else -> pattern
    }
