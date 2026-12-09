package io.github.kotlinmania.rustkotlin

/**
 * Strips phantom raw-pointer type arguments (`ConstPtr<...>`, `MutPtr<...>`, `NonNull<...>`,
 * `Unique<...>`, `AtomicPtr<...>`, `constPtrLayout<...>`, `mutPtrLayout<...>`,
 * `constPtrFromRustCast<...>`, `mutPtrFromRustCast<...>`, `nullPtr<...>`, `nullMut<...>`,
 * and zero-arg `.cast<...>()` calls) at the Kotlin emission boundary after type/layout
 * inference has already used `<Pointee>` to thread concrete [TypeLayout] descriptors.
 *
 * Also prunes `fun <T>` type parameters that only existed inside stripped phantom pointer
 * type arguments and no longer appear anywhere in the function signature or body.
 */
internal object PhantomRawPointerTypeStripper {
    private val PHANTOM_RAW_POINTER_IDENTIFIERS: Set<String> =
        wordSet(
            "ConstPtr MutPtr NonNull Unique AtomicPtr constPtrLayout mutPtrLayout",
            "constPtrFromRustCast mutPtrFromRustCast nullPtr nullMut",
        )

    fun strip(code: String): String =
        stripWithStats(
            code = code,
            emptiedFnNamesOut = null,
            stillGenericFnNamesOut = null,
        )

    fun stripWithStats(
        code: String,
        emptiedFnNamesOut: MutableSet<String>?,
        stillGenericFnNamesOut: MutableSet<String>?,
    ): String {
        if ('<' !in code) return code
        val strippedIdents = linkedSetOf<String>()
        val pass1 = TypeArgumentSiteRewriter(code, strippedIdents).rewrite()
        val hasFunAngle = "fun <" in pass1
        if (!hasFunAngle) {
            return pass1
        }
        if (strippedIdents.isEmpty()) {
            if (emptiedFnNamesOut != null && stillGenericFnNamesOut != null) {
                OrphanedFunTypeParamRewriter(pass1, strippedIdents, emptiedFnNamesOut, stillGenericFnNamesOut).rewrite()
            }
            return pass1
        }
        val emptiedFnNames = linkedSetOf<String>()
        val stillGenericFnNames = linkedSetOf<String>()
        val pass2 = OrphanedFunTypeParamRewriter(pass1, strippedIdents, emptiedFnNames, stillGenericFnNames).rewrite()
        emptiedFnNamesOut?.addAll(emptiedFnNames)
        stillGenericFnNamesOut?.addAll(stillGenericFnNames)
        val callStripTargets = emptiedFnNames - stillGenericFnNames
        return stripErasedCallSiteTypeArgs(pass2, callStripTargets)
    }

    fun stripErasedCallSiteTypeArgs(code: String, callStripTargets: Set<String>): String =
        if (callStripTargets.isEmpty() || '<' !in code) {
            code
        } else {
            CallSiteErasedTypeArgRewriter(code, callStripTargets).rewrite()
        }

    internal fun splitTopLevelCommaList(segment: String): List<String> =
        KotlinTokenWalker.splitTopLevelCommaList(segment)

    private class TypeArgumentSiteRewriter(
        code: String,
        private val strippedIdentsOut: MutableSet<String>,
    ) : KotlinTokenRewriter(code) {
        override fun emitAt(index: Int, out: StringBuilder): Int {
            val tok = tokens[index]
            if (tok is KotlinLexToken.Ident) {
                val ident = tok.rawText
                val prev = previousNonTriviaToken(index)
                val precededByDot = prev is KotlinLexToken.Punct && prev.ch == '.'
                if (ident in PHANTOM_RAW_POINTER_IDENTIFIERS || (ident == "cast" && precededByDot)) {
                    val wsIdx = skipHorizontalWhitespace(index + 1)
                    val closeAngleIdx = findMatchingTypeAngleToken(wsIdx)
                    if (closeAngleIdx > wsIdx && (ident != "cast" || isFollowedByEmptyParens(closeAngleIdx + 1))) {
                        collectCodeIdentifiers(wsIdx + 1, closeAngleIdx, strippedIdentsOut)
                        out.append(ident)
                        return closeAngleIdx + 1
                    }
                }
            }
            out.append(tok.rawText)
            return index + 1
        }
    }

    private class OrphanedFunTypeParamRewriter(
        code: String,
        private val strippedIdents: Set<String>,
        private val emptiedFnNamesOut: MutableSet<String>,
        private val stillGenericFnNamesOut: MutableSet<String>,
    ) : KotlinTokenRewriter(code) {
        private fun extractDeclaredFnNameAfterAngle(closeAngleIdx: Int, declEndIdx: Int): String? {
            var cur = nextNonTriviaIndex(closeAngleIdx + 1, declEndIdx)
            while (cur < declEndIdx) {
                val tok = tokens[cur]
                if (tok is KotlinLexToken.Ident || tok is KotlinLexToken.BacktickIdent) {
                    val name = identTextAt(cur)
                    var afterName = nextNonTriviaIndex(cur + 1, declEndIdx)
                    if (punctAt(afterName) == '<') {
                        val innerClose = findMatchingTypeAngleToken(afterName)
                        if (innerClose > afterName) afterName = nextNonTriviaIndex(innerClose + 1, declEndIdx)
                    }
                    when (punctAt(afterName)) {
                        '(' -> return name
                        '.' -> cur = nextNonTriviaIndex(afterName + 1, declEndIdx)
                        else -> cur = afterName
                    }
                } else {
                    cur = nextNonTriviaIndex(cur + 1, declEndIdx)
                }
            }
            return null
        }

        override fun emitAt(index: Int, out: StringBuilder): Int {
            val tok = tokens[index]
            if (tok.interpolationDepth == 0 && tok is KotlinLexToken.Ident && tok.rawText == "fun") {
                val wsIdx = skipAllWhitespace(index + 1)
                val closeAngleIdx = findMatchingTypeAngleToken(wsIdx)
                if (closeAngleIdx > wsIdx) {
                    val openAngleTok = tokens[wsIdx]
                    val closeAngleTok = tokens[closeAngleIdx]
                    val declEndIdx = findFunctionDeclarationEndToken(closeAngleIdx + 1)
                    val declFnName = extractDeclaredFnNameAfterAngle(closeAngleIdx, declEndIdx)
                    val bodyIdents = linkedSetOf<String>()
                    collectCodeIdentifiers(closeAngleIdx + 1, declEndIdx, bodyIdents)
                    val rawTypeParams = splitTopLevelCommaList(source.substring(openAngleTok.end, closeAngleTok.start))
                    val boundIdentsByParam =
                        rawTypeParams.map { rawParam ->
                            val colonIdx = rawParam.indexOf(':')
                            if (colonIdx >= 0) {
                                KotlinTokenWalker(rawParam.substring(colonIdx + 1)).collectFilteredIdentifiers()
                            } else {
                                emptySet()
                            }
                        }
                    val retainedFlags = BooleanArray(rawTypeParams.size) { true }
                    var changed: Boolean
                    do {
                        changed = false
                        val referencedByRetainedParams = linkedSetOf<String>()
                        for (pIdx in rawTypeParams.indices) {
                            if (retainedFlags[pIdx]) referencedByRetainedParams.addAll(boundIdentsByParam[pIdx])
                        }
                        for (pIdx in rawTypeParams.indices) {
                            if (!retainedFlags[pIdx]) continue
                            val paramName = extractTypeParamName(rawTypeParams[pIdx]) ?: continue
                            if (':' !in rawTypeParams[pIdx] &&
                                (paramName in strippedIdents || declFnName == "cast") &&
                                paramName !in bodyIdents &&
                                paramName !in referencedByRetainedParams
                            ) {
                                retainedFlags[pIdx] = false
                                changed = true
                            }
                        }
                    } while (changed)
                    val retainedParams = rawTypeParams.filterIndexed { pIdx, _ -> retainedFlags[pIdx] }
                    if (declFnName != null) {
                        if (retainedParams.isEmpty() && rawTypeParams.isNotEmpty()) {
                            emptiedFnNamesOut += declFnName
                        } else if (retainedParams.isNotEmpty()) {
                            stillGenericFnNamesOut += declFnName
                        }
                    }
                    if (retainedParams.size != rawTypeParams.size) {
                        out.append("fun")
                        return if (retainedParams.isNotEmpty()) {
                            out.append(" <").append(retainedParams.joinToString(", ") { it.trim() }).append('>')
                            closeAngleIdx + 1
                        } else {
                            out.append(' ')
                            skipHorizontalWhitespace(closeAngleIdx + 1)
                        }
                    }
                }
            }
            out.append(tok.rawText)
            return index + 1
        }
    }

    private class CallSiteErasedTypeArgRewriter(
        code: String,
        private val targetFnNames: Set<String>,
    ) : KotlinTokenRewriter(code) {
        override fun emitAt(index: Int, out: StringBuilder): Int {
            val tok = tokens[index]
            if (tok is KotlinLexToken.Ident && tok.rawText in targetFnNames) {
                val prev = previousNonTriviaToken(index)
                val isFunDecl = prev is KotlinLexToken.Ident && prev.rawText == "fun"
                if (!isFunDecl) {
                    val wsIdx = skipHorizontalWhitespace(index + 1)
                    val closeAngleIdx = findMatchingTypeAngleToken(wsIdx)
                    if (closeAngleIdx > wsIdx) {
                        val afterAngle = nextNonTriviaIndex(closeAngleIdx + 1, tokens.size)
                        if (punctAt(afterAngle) == '(') {
                            out.append(tok.rawText)
                            return closeAngleIdx + 1
                        }
                    }
                }
            }
            out.append(tok.rawText)
            return index + 1
        }
    }

    private fun extractTypeParamName(rawParam: String): String? {
        val walker = KotlinTokenWalker(rawParam.substringBefore(':'))
        var candidate: String? = null
        for (idx in walker.tokens.indices) {
            val id = walker.identTextAt(idx) ?: continue
            if (id != "in" && id != "out" && id != "reified") {
                candidate = id
            }
        }
        return candidate
    }
}
