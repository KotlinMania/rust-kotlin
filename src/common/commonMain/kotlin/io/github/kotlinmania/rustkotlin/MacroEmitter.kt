package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.files.readBytes
import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.Punct
import io.github.kotlinmania.procmacro2.Spacing
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.BinOp
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.ExprParse
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.ForeignItem
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.Member
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PathSegment
import io.github.kotlinmania.syn.PathSegmentList
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.UnOp
import io.github.kotlinmania.syn.parse2
import io.github.kotlinmania.syn.token.PathSep
import kotlin.io.encoding.Base64
import io.github.kotlinmania.io.files.Path as KmPath

private val RUST_FLOAT_MATH_CONSTANTS: Map<String, Pair<String, String>>
    get() = activeRules().rustFloatMathConstants

private val INT_BITS_BY_PRIM: Map<String, String>
    get() = activeRules().map("intBitsByPrim")

private val F16_F128_ASSOC_CONSTS: Set<String>
    get() = activeRules().words("f16F128AssocConsts")

private val BOOLEAN_CAST_SOURCE_METHODS: Set<String>
    get() = activeRules().words("booleanCastSourceMethods")

private val VALUE_POS_INSTANCE_CONV_METHODS: Set<String>
    get() = activeRules().words("valuePosInstanceConvMethods")

private val SELF_TYPE_TO_RUST_PRIM: Map<String, String>
    get() = activeRules().map("selfTypeToRustPrim")

internal fun KotlinJ2KEmitter.renderSelfReturningTraitFunctionReference(
    expr: Expr,
    expectedReturn: String,
): String? {
    val sourcePath = unwrapParenOrGroupExpr(expr).unqualifiedPath() ?: return null
    val segments = sourcePath.segments.toList()
    if (segments.size < 2) return null
    val method = segments.last()
    if (method.arguments !is PathArguments.None) return null
    val traitSegments =
        PathSegmentList().apply {
            segments.dropLast(1).forEach { push(it) { PathSep.default() } }
        }
    val traitPath = Path(sourcePath.leadingColon, traitSegments)
    val traitName = traitPath.lastKotlinTypeName() ?: return null
    val trait = lookupDeclaredTraitAst(traitName, traitPath) ?: return null
    val methodName = method.cleanIdent()
    val signature =
        trait.items
            .filterIsInstance<TraitItem.Fn>()
            .singleOrNull { it.sig.cleanFnName() == methodName }
            ?.sig
            ?: return null
    if (signature.inputs.toList().singleOrNull() !is FnArg.Typed ||
        extractReturnSynType(signature.output)?.unqualifiedPath()?.isIdent("Self") != true
    ) {
        return null
    }

    val owner = expectedReturn.asKotlinRenderedType()?.takeUnless { it.isNullable }?.headPath ?: return null
    val ownerName = resolveTypeAliasOwnerName(owner.simpleKotlinTypeName())
    val indexedImplementation =
        scopedAbiKeysForRenderedType(owner).any { key ->
            traitName in headerContext.crateOwnerImplementedTraits[key].orEmpty()
        }
    val implementationInFile = getMethodLookupIndex().implTraitsByOwner[ownerName]?.contains(traitName) == true
    if (!indexedImplementation && !implementationInFile) return null
    return "{ $owner.${rustFunctionIdentToKotlin(methodName)}(it) }"
}

internal inline fun <T> KotlinJ2KEmitter.withExpectedTargetAndKind(
    targetType: String?,
    numericKind: NumericKind?,
    block: () -> T,
): T {
    val savedTarget = currentExpectedParseTargetType
    val savedKind = currentExpectedNumericKind
    currentExpectedParseTargetType = targetType
    currentExpectedNumericKind = numericKind
    return try {
        block()
    } finally {
        currentExpectedParseTargetType = savedTarget
        currentExpectedNumericKind = savedKind
    }
}

internal fun KotlinJ2KEmitter.resolveCrateSubpackageTargetPkg(symbol: String): String? {
    val subpkg = resolveBestSubpackageForSymbol(symbol) ?: return null
    val ns = currentNamespacePrefix() ?: return null
    return if (subpkg.isEmpty()) ns else "$ns.$subpkg"
}

internal fun KotlinJ2KEmitter.registerCrateSubpackageSymbolImport(
    symbol: String,
    targetPkg: String,
    qualifyOnCollision: Boolean = false,
): String {
    if (targetPkg.isEmpty() || targetPkg == headerContext.packageName) return symbol
    val collidedPkg = importedSimpleNameToPkg[symbol]
    if (qualifyOnCollision && collidedPkg != null && collidedPkg != targetPkg) {
        return "$targetPkg.$symbol"
    }
    importedSimpleNameToPkg[symbol] = targetPkg
    extraTypePathImports += "import $targetPkg.$symbol"
    return symbol
}

internal fun KotlinJ2KEmitter.ensureCrateSubpackageTypeImport(typeName: String) {
    if (typeName in inspector.declaredTypeNames ||
        typeName in activeTypeParamNames ||
        (typeName.length == 1 && typeName[0] in 'A'..'Z') ||
        typeName in importedSimpleNameToPkg ||
        scopeBuilder.resolveModuleBinding(typeName) != null
    ) {
        return
    }
    val pkg = resolveCrateSubpackageTargetPkg(typeName)
    if (pkg != null) {
        registerCrateSubpackageSymbolImport(typeName, pkg)
    } else {
        tryRegisterExternalStdSymbolImport(typeName)
    }
}

internal fun KotlinJ2KEmitter.renderMacroInvocationAsStmtOrExpr(
    mac: Macro,
    indent: String,
    selfTypeName: String?,
): String {
    CoreIntrinsicLowering.renderConstEvalSelectMacro(mac, this, indent, selfTypeName)?.let { return it }
    renderRuleDrivenExternExprMacro(mac, indent, selfTypeName)?.let { return it }
    val macroName = mac.path.lastIdentText() ?: "macroCall"
    val ctx =
        MacroInvocationContext(
            emitter = this,
            mac = mac,
            macroName = macroName,
            tokens = mac.tokens.clone(),
            indent = indent,
            selfTypeName = selfTypeName,
        )
    ctx.tryRenderOwnedStringWrite()?.let { return it }
    ctx.tryRenderDeclarativeMacroRules()?.let { return ctx.withExpectedPanicText(it) }
    val rule = BUILTIN_MACRO_CALL_RULES_BY_NAME[macroName]
    return if (rule != null) rule.render(ctx) else ctx.renderUserOrCrateMacroCall()
}

private val WHITESPACE = Regex("\\s+")

private class MacroInvocationContext(
    val emitter: KotlinJ2KEmitter,
    val mac: Macro,
    val macroName: String,
    val tokens: TokenStream,
    val indent: String,
    val selfTypeName: String?,
) {
    fun splitArgs(): List<List<TokenTree>> =
        RustTokenCursor.splitMacroArguments(tokens)

    /** [check], which an assertion without a message of its own is, with what Rust says where it fails, if a test of the crate looks for it. */
    fun withExpectedPanicText(check: String): String {
        if (macroName !in setOf("assert", "debug_assert") || !check.startsWith("check(") || !check.endsWith(")")) return check
        val condition = splitArgs().singleOrNull { it.isNotEmpty() } ?: return check
        val written =
            condition
                .first()
                .span()
                .join(condition.last().span())
                ?.sourceText() ?: return check
        val message = "assertion failed: ${written.replace(WHITESPACE, " ")}"
        if (TranslationSession.crateInference.expectedPanics.none { it in message }) return check
        return "$check { ${renderKotlinDoubleQuotedString(message)} }"
    }

    private val arguments: List<Expr> by lazy(LazyThreadSafetyMode.NONE) { emitter.expressionTypes?.argumentsOf(mac).orEmpty() }

    /** The type of the elements of `vec![a, b]` and of `vec![x; n]`, as the place that the vector is used in tells it. */
    val inferredElement: String?
        get() = arguments.firstOrNull()?.let { emitter.inferredRenderedType(it, selfTypeName) }

    /** The expression that [trees] are, as the one whose type is known where the macro is given it. */
    fun parse(trees: List<TokenTree>): Expr? {
        val stream = TokenStream.fromTokenTrees(trees)
        // A token written by the parser and the one in the source can have other spaces around them.
        val source = stream.toString().filterNot(Char::isWhitespace)
        return arguments.firstOrNull { argument -> argument.toTokenStream().toString().filterNot(Char::isWhitespace) == source } ?: parse2(ExprParse::parse, stream).getOrNull()
    }

    fun renderTreesAsExpr(trees: List<TokenTree>): String =
        parse(trees)?.let { emitter.renderExpr(it, indent, selfTypeName) }
            ?: emitter.parseAndRenderTokenStreamAsExpr(TokenStream.fromTokenTrees(trees), indent, selfTypeName)

    fun renderStreamAsExpr(stream: TokenStream): String =
        emitter.parseAndRenderTokenStreamAsExpr(stream, indent, selfTypeName)

    fun renderCommaExprs(): List<String> =
        splitArgs()
            .map(::renderTreesAsExpr)
            .filter { it.isNotBlank() }

    fun renderPlainFnCallFallback(callee: String = rustFunctionIdentToKotlin(macroName)): String =
        "$callee(${renderCommaExprs().joinToString(", ")})"

    fun joinCommaSeparatedTail(parts: List<List<TokenTree>>, fromIndex: Int = 1): TokenStream {
        val joined = mutableListOf<TokenTree>()
        for (i in fromIndex until parts.size) {
            if (i > fromIndex) {
                joined += TokenTree.Punct(Punct(',', Spacing.Alone))
            }
            joined.addAll(parts[i])
        }
        return TokenStream.fromTokenTrees(joined)
    }

    fun tryRenderOwnedStringWrite(): String? {
        if (macroName !in setOf("write", "writeln")) return null
        val parts = splitArgs()
        val destination =
            parts.firstOrNull()?.let {
                parse2(ExprParse::parse, TokenStream.fromTokenTrees(it)).getOrNull()
            } ?: return null
        if (!emitter.isRenderedRustOwnedString(emitter.inferExprRenderedType(destination, selfTypeName))) return null
        val target = emitter.atomicRecvExpr(destination, emitter.renderExpr(destination, indent, selfTypeName))
        val text =
            when {
                parts.size == 1 && macroName == "writeln" -> "\"\\n\""
                parts.size == 1 -> "\"\""
                macroName == "writeln" -> "(${renderFormat(joinCommaSeparatedTail(parts))} + \"\\n\")"
                else -> renderFormat(joinCommaSeparatedTail(parts))
            }
        return "$target.pushStr($text)"
    }

    fun renderFormat(stream: TokenStream = tokens): String {
        val parts = RustTokenCursor.splitMacroArguments(stream)
        if (parts.isEmpty()) return "\"\""
        val rawFormatBody =
            CompileTimeMacroStringEvaluator(
                rawTrees = parts[0],
                sourceFilePath = emitter.headerContext.sourceFilePath,
                profile = emitter.activeCfgProfile,
            ).takeIf { !it.evaluate().isNullOrEmpty() || parts[0].size == 1 }?.let { ev ->
                val text = ev.evaluate()
                if (ev.referencesUnresolvedBuildEnv) null else text
            }
        if (rawFormatBody != null) {
            val positional = mutableListOf<String>()
            val named = linkedMapOf<String, String>()
            val values = mutableMapOf<String, List<TokenTree>>()
            for (i in 1 until parts.size) {
                val argTrees = parts[i]
                val argCursor = RustTokenCursor(argTrees)
                if (argCursor.size >= 3 && argCursor.identAt(0) != null && argCursor.punctCharAt(1) == '=') {
                    val key = argCursor.identAt(0)!!
                    val renderedVal = renderTreesAsExpr(argTrees.drop(2))
                    named[key] = renderedVal
                    positional += renderedVal
                    values[key] = argTrees.drop(2)
                    values[(i - 1).toString()] = argTrees.drop(2)
                } else {
                    positional += renderTreesAsExpr(argTrees)
                    values[(i - 1).toString()] = argTrees
                }
            }
            return renderRustFormatAsKotlinTemplate(
                rawFormatContent = rawFormatBody,
                positionalExprs = positional,
                namedExprs = named,
                identFallbackTransform = { raw -> emitter.scopeBuilder.resolveLocalKotlinName(raw) ?: rustIdentToKotlin(raw) },
                withSpec = { selector, spec ->
                    IntegerFormat.of(spec)?.let { format ->
                        (values[selector]?.let(::parse) ?: parseRustExpr(selector).takeIf { selector.toIntOrNull() == null })?.let { value ->
                            val inferredType =
                                emitter.inferExprRenderedType(value, selfTypeName)
                                    ?: emitter.inferExprNumericKind(value, selfTypeName)?.let(emitter::numericKindToPureTypeName)
                                    ?: run {
                                        val core = emitter.unwrapParenOrGroupExpr(value)
                                        val intCore =
                                            (core as? Expr.Unary)?.takeIf { it.op is UnOp.Neg }?.expr?.let(emitter::unwrapParenOrGroupExpr)
                                                ?: core
                                        if ((intCore as? Expr.Lit)?.lit is Lit.Int) "Int" else null
                                    }
                            inferredType?.let { type ->
                                format.textOf(emitter.atomicRecvExpr(value, emitter.renderExpr(value, indent, selfTypeName)), type)
                            }
                        }
                    }
                },
            )
        }
        return parts.joinToString(" + ", transform = ::renderTreesAsExpr)
    }

    fun renderUserOrCrateMacroCall(): String {
        val segStrings = mac.path.identStrings()
        val args = renderCommaExprs()
        val fnName = rustFunctionIdentToKotlin(macroName)
        val rawMacro = macroName.removePrefix("r#")
        val callee =
            when {
                segStrings.size >= 2 -> {
                    val crossTarget = emitter.resolveCrossModulePathTarget(segStrings)
                    val firstModRaw = segStrings.first().removePrefix("r#")
                    when {
                        crossTarget != null && crossTarget.second.isEmpty() ->
                            emitter.bindOrQualifyResolvedCrossSymbol(crossTarget.first)
                        emitter.scopeBuilder.isImportedModuleInScope(firstModRaw) -> {
                            val modKt =
                                emitter.scopeBuilder.resolveModuleBinding(firstModRaw)?.kotlinName
                                    ?: rustModuleIdentToKotlin(segStrings.first())
                            "$modKt.$fnName"
                        }
                        else -> fnName
                    }
                }
                rawMacro !in emitter.inspector.declaredTopLevelFnRawNames &&
                    fnName !in KOTLIN_STDLIB_SHADOWED_IMPORTS &&
                    !(fnName.length == 1 && fnName[0] in 'A'..'Z') &&
                    fnName !in emitter.inspector.enumVariantSimpleNames &&
                    fnName !in emitter.inspector.importedEnumVariantSimpleNames &&
                    emitter.scopeBuilder.resolveLocalKotlinName(rawMacro) == null &&
                    emitter.headerContext.crateSymbolSubpackages.isNotEmpty() ->
                    emitter.resolveCrateSubpackageTargetPkg(fnName)?.let { targetPkg ->
                        emitter.bindOrQualifyResolvedCrossSymbol("$targetPkg.$fnName")
                    } ?: fnName
                else -> fnName
            }
        return "$callee(${args.joinToString(", ")})"
    }

    /** True when a `write!` destination is the transliterated `core::fmt::Formatter` class rather than a `StringBuilder`. */
    fun isCoreFormatterDestination(destinationTrees: List<TokenTree>?): Boolean {
        if (destinationTrees.isNullOrEmpty()) return false
        val destination = parse2(ExprParse::parse, TokenStream.fromTokenTrees(destinationTrees)).getOrNull() ?: return false
        return emitter.isCoreFormatterExpr(destination, selfTypeName)
    }

    fun tryRenderDeclarativeMacroRules(): String? {
        val candidates = activeRules().macroRulesByName[macroName] ?: return null
        val isTokensEmpty = tokens.isEmpty()
        var cachedSplitArgs: List<List<TokenTree>>? = null
        fun argsList(): List<List<TokenTree>> = cachedSplitArgs ?: splitArgs().also { cachedSplitArgs = it }

        val headerCtx = emitter.headerContext
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerCtx)
        val matched =
            candidates.firstOrNull { rule ->
                rule.matches(
                    isTokensEmpty = isTokensEmpty,
                    argCountProvider = { argsList().size },
                ) { guard ->
                    when (guard) {
                        "rawAbiUnkinded" -> headerCtx.rawAbiMode && emitter.currentExpectedNumericKind == null
                        "coreFormatterArg0" -> isCoreFormatterDestination(argsList().firstOrNull())
                        else -> false
                    }
                }
            } ?: return null

        val renderedArgs = HashMap<Int, String>()
        val rendered =
            matched.action.render(
                rawAbi = headerCtx.rawAbiMode,
                finalClasses = headerCtx.finalClasses,
                onImport = { CoreIntrinsicLowering.registerCoreImport(emitter, it) },
            ) { key ->
                when (key) {
                    "macroName" -> macroName
                    "macroKtName" -> rustFunctionIdentToKotlin(macroName)
                    "coreNs" -> coreNs
                    "expr" -> renderStreamAsExpr(tokens)
                    "tryExpr" -> emitter.renderSourceResultTry(renderStreamAsExpr(tokens), "return")
                    "format" -> {
                        val fmtText = renderFormat()
                        if (macroName == "format_args" &&
                            emitter.currentExpectedParseTargetType
                                ?.removeSuffix("?")
                                ?.trim()
                                ?.simpleKotlinTypeName() == "Arguments"
                        ) {
                            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.fmt.Arguments")
                            "Arguments.fromStr($fmtText)"
                        } else {
                            fmtText
                        }
                    }
                    "ownedFormat" -> {
                        val owner = emitter.bindOrQualifyResolvedCrossSymbol(headerCtx.ownedRustStringPath())
                        "$owner.from(${renderFormat()})"
                    }
                    "tailFormat" -> renderFormat(joinCommaSeparatedTail(argsList()))
                    "arg0" -> renderedArgs.getOrPut(0) { renderTreesAsExpr(argsList()[0]) }
                    "arg1" -> renderedArgs.getOrPut(1) { renderTreesAsExpr(argsList()[1]) }
                    "spanLine" -> {
                        val startPos = mac.path.span().start()
                        startPos.line.toString()
                    }
                    "spanCol1" -> {
                        val startPos = mac.path.span().start()
                        (startPos.column + 1).toString()
                    }
                    "quotedSourcePath" -> renderKotlinDoubleQuotedString(headerCtx.portLintSourcePath.orEmpty())
                    "quotedRawTokens" ->
                        renderKotlinDoubleQuotedString(
                            tokens
                                .clone()
                                .toList()
                                .joinToString("") { it.toString().removePrefix("r#") },
                        )
                    "plainFallbackNamed" -> renderPlainFnCallFallback(macroName)
                    "quoteUnspanned" ->
                        QuoteMacroTokenEmitter(tokens.clone().toList(), emitter, selfTypeName)
                            .renderCall("quote", indent, spanned = false)
                    "quoteUnspannedNamed" ->
                        QuoteMacroTokenEmitter(tokens.clone().toList(), emitter, selfTypeName)
                            .renderCall(rustFunctionIdentToKotlin(macroName), indent, spanned = false)
                    "quoteSpannedNamed" ->
                        QuoteMacroTokenEmitter(tokens.clone().toList(), emitter, selfTypeName)
                            .renderCall(rustFunctionIdentToKotlin(macroName), indent, spanned = true)
                    "ioErrorRef" -> emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.io.error.Error")
                    "ioSimpleMsgRef" -> emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.io.error.SimpleMessage")
                    "ioErrorKindRef" -> emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.io.error.ErrorKind")
                    "zeroIntLit" -> emitter.renderIntLiteral("0", "")
                    else -> null
                }
            }
        if (rendered.startsWith("error(")) {
            val curSub = emitter.currentSubpackageString()
            val errorShadowedInPkg =
                "error" in emitter.inspector.declaredTopLevelFnRawNames ||
                    curSub in headerCtx.crateSymbolSubpackages["error"].orEmpty() ||
                    headerCtx.crateFnReturnTypes.keys.any { k ->
                        k == "error" || (curSub.isNotEmpty() && k == "$curSub.error")
                    }
            if (errorShadowedInPkg) {
                return "kotlin.$rendered"
            }
        }
        return rendered
    }
}

private abstract class BuiltinMacroCallRule(
    val names: Set<String>,
) {
    constructor(vararg names: String) : this(names.toSet())

    abstract fun render(ctx: MacroInvocationContext): String
}

private object VecMacroRule : BuiltinMacroCallRule("vec") {
    override fun render(ctx: MacroInvocationContext): String {
        val emitter = ctx.emitter
        val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(emitter.headerContext)
        CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.Vec")
        val outerListTarget = emitter.currentExpectedParseTargetType?.removeSuffix("?")?.trim()
        val parsedOuter = outerListTarget?.asKotlinRenderedType()
        val elemTarget =
            when {
                parsedOuter != null && parsedOuter.simpleName == "Vec" && parsedOuter.typeArgs.isNotEmpty() ->
                    parsedOuter.typeArgs[0].trim().takeIf { it.isNotEmpty() && it != "*" }
                outerListTarget != null && outerListTarget.startsWith("MutableList<") && outerListTarget.endsWith(">") ->
                    outerListTarget.removePrefix("MutableList<").dropLast(1).trim()
                outerListTarget != null && outerListTarget.startsWith("List<") && outerListTarget.endsWith(">") ->
                    outerListTarget.removePrefix("List<").dropLast(1).trim()
                else -> ctx.inferredElement
            }
        val repeatStreams = repeatedParts(ctx.tokens)
        if (repeatStreams != null) {
            val (elemStream, countStream) = repeatStreams
            val elemKind = elemTarget?.let(emitter::resolveNumericKind)
            val elemRendered =
                emitter.withExpectedTargetAndKind(elemTarget, elemKind) {
                    val parsedElem = parse2(ExprParse::parse, elemStream.clone()).getOrNull()
                    if (parsedElem != null) {
                        emitter.renderTypedNumericInitializer(parsedElem, elemKind, ctx.indent, ctx.selfTypeName)
                    } else {
                        ctx.renderStreamAsExpr(elemStream)
                    }
                }
            val countKind = if (emitter.headerContext.rawAbiMode) NumericKind.I32 else NumericKind.USIZE
            val countInt =
                emitter.withExpectedTargetAndKind(null, countKind) {
                    val parsedCount = parse2(ExprParse::parse, countStream.clone()).getOrNull()
                    val rawCount =
                        if (parsedCount != null) {
                            emitter.renderTypedNumericInitializer(parsedCount, countKind, ctx.indent, ctx.selfTypeName)
                        } else {
                            ctx.renderStreamAsExpr(countStream)
                        }
                    if (countKind == NumericKind.USIZE) rawCount else emitter.normalizeArrayLengthToIntExpr(rawCount, parsedCount, ctx.selfTypeName)
                }
            val repeatElemTy =
                elemTarget?.takeIf { it !in setOf("Any", "Any?", "Nothing", "*") }
                    ?: parse2(ExprParse::parse, elemStream.clone()).getOrNull()?.let { parsed ->
                        (
                            emitter.inferExprRenderedType(parsed, ctx.selfTypeName)
                                ?: emitter.inferExprNumericKind(parsed, ctx.selfTypeName)?.let(emitter::numericKindToPureTypeName)
                        )?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "Nothing", "*") }
                    }
            val repeatLayoutArg = repeatElemTy?.let { ", ${emitter.resolveRenderedTypeLayoutExpr(it)}" }.orEmpty()
            return if (elemRendered == "null" && elemTarget != null) {
                "Vec.fromElem<$elemTarget>(null, $countInt$repeatLayoutArg)"
            } else {
                "Vec.fromElem($elemRendered, $countInt$repeatLayoutArg)"
            }
        }
        val parsedElemsForInference =
            ctx.splitArgs().mapNotNull { seg ->
                if (seg.isEmpty()) null else parse2(ExprParse::parse, TokenStream.fromTokenTrees(seg)).getOrNull()
            }
        val inferredSiblingTarget =
            if (elemTarget == null && ctx.emitter.currentExpectedParseTargetType == null) {
                ctx.emitter.inferTaggedOptionSiblingElementType(parsedElemsForInference, ctx.selfTypeName)
            } else {
                null
            }
        val targetArgType = elemTarget ?: inferredSiblingTarget ?: emitter.currentExpectedParseTargetType
        val targetArgKind = elemTarget?.let(emitter::resolveNumericKind) ?: emitter.currentExpectedNumericKind
        val written = emitter.withExpectedTargetAndKind(targetArgType, targetArgKind) { ctx.renderCommaExprs() }
        val args =
            if (written.size != parsedElemsForInference.size) {
                written
            } else {
                written.zip(parsedElemsForInference) { text, elem -> emitter.acrossC(elem, text, targetArgKind, ctx.selfTypeName) }
            }
        if (args.isEmpty()) {
            CoreIntrinsicLowering.registerCoreImport(emitter, "$allocNs.vec.new")
            return if (elemTarget != null && elemTarget !in setOf("Any", "Any?", "Nothing", "Unit", "*")) {
                val layoutArg = emitter.resolveRenderedTypeLayoutExpr(elemTarget)
                "Vec.new<$elemTarget>($layoutArg)"
            } else {
                "Vec.new()"
            }
        }
        val listElemTy =
            elemTarget?.takeIf { it !in setOf("Any", "Any?", "Nothing", "*") }
                ?: inferredSiblingTarget?.takeIf { it !in setOf("Any", "Any?", "Nothing", "*") }
                ?: parsedElemsForInference.firstOrNull()?.let { firstElem ->
                    (
                        emitter.inferExprRenderedType(firstElem, ctx.selfTypeName)
                            ?: emitter.inferExprNumericKind(firstElem, ctx.selfTypeName)?.let(emitter::numericKindToPureTypeName)
                    )?.takeIf { it.isNotEmpty() && it !in setOf("Any", "Any?", "Nothing", "*") }
                }
        val listLayoutArg = listElemTy?.let { ", ${emitter.resolveRenderedTypeLayoutExpr(it)}" }.orEmpty()
        return "Vec.from(listOf(${args.joinToString(", ")})$listLayoutArg)"
    }
}

/** The `x` and the `n` of `vec![x; n]`. */
internal fun repeatedParts(tokens: TokenStream): Pair<TokenStream, TokenStream>? {
    val cursor = RustTokenCursor(tokens.clone().toList())
    if (cursor.size == 0) return null
    var semiIndex = -1
    for (idx in 0 until cursor.size) {
        if (cursor.punctCharAt(idx) == ';') {
            if (semiIndex >= 0) return null
            semiIndex = idx
        }
    }
    if (semiIndex <= 0 || semiIndex >= cursor.size - 1) return null
    return TokenStream.fromTokenTrees(cursor.trees.subList(0, semiIndex)) to
        TokenStream.fromTokenTrees(cursor.trees.subList(semiIndex + 1, cursor.size))
}

private object EqualityAssertMacroRule : BuiltinMacroCallRule("assert_eq", "debug_assert_eq", "assert_ne", "debug_assert_ne") {
    override fun render(ctx: MacroInvocationContext): String {
        val parts = RustTokenCursor.splitMacroCommaArgsWithComparisonFallback(ctx.tokens)
        val isNotEq = ctx.macroName.endsWith("_ne")
        return when {
            parts.isEmpty() -> "check(true)"
            parts.size == 1 -> "check(${ctx.renderTreesAsExpr(parts[0])})"
            else -> {
                val leftStream = TokenStream.fromTokenTrees(parts[0])
                val rightStream = TokenStream.fromTokenTrees(parts[1])
                val left = ctx.parse(parts[0])
                val right = ctx.parse(parts[1])
                if (left != null && right != null) {
                    "check(${ctx.emitter.renderSourceEquality(left, right, isNotEq, ctx.indent, ctx.selfTypeName)})"
                } else {
                    val lRendered = left?.let { ctx.emitter.renderExpr(it, ctx.indent, ctx.selfTypeName) } ?: ctx.renderStreamAsExpr(leftStream)
                    val rRendered = right?.let { ctx.emitter.renderExpr(it, ctx.indent, ctx.selfTypeName) } ?: ctx.renderStreamAsExpr(rightStream)
                    val op = if (isNotEq) "!=" else "=="
                    "check(($lRendered) $op ($rRendered))"
                }
            }
        }
    }
}

internal fun renderRuntimePointerWidthCfgExpr(
    emitter: KotlinJ2KEmitter,
    tokens: List<TokenTree>,
    registerImport: Boolean = true,
    forRuntimeCfgMacro: Boolean = true,
): String? {
    fun evalClause(clauseTokens: List<TokenTree>): String? {
        val cursor = RustTokenCursor(clauseTokens)
        if (cursor.size == 2) {
            val fnIdent = cursor.cleanIdentAt(0)
            val grp = cursor.groupAt(1, Delimiter.Parenthesis)
            if (fnIdent != null && grp != null) {
                val clauses = RustTokenCursor(grp.stream().clone().toList()).splitByTopLevelPunct(',')
                when (fnIdent) {
                    "not" -> {
                        if (clauses.size != 1) return null
                        return when (val inner = evalClause(clauses[0]) ?: return null) {
                            "true" -> "false"
                            "false" -> "true"
                            else -> if (inner.startsWith("(") && inner.endsWith(")")) "!$inner" else "!($inner)"
                        }
                    }
                    "all" -> {
                        val parts = mutableListOf<String>()
                        for (clause in clauses) {
                            when (val sub = evalClause(clause) ?: return null) {
                                "false" -> return "false"
                                "true" -> {}
                                else -> parts += sub
                            }
                        }
                        return when (parts.size) {
                            0 -> "true"
                            1 -> parts[0]
                            else -> parts.joinToString(" && ") { if (" || " in it) "($it)" else it }
                        }
                    }
                    "any" -> {
                        val parts = mutableListOf<String>()
                        for (clause in clauses) {
                            when (val sub = evalClause(clause) ?: return null) {
                                "true" -> return "true"
                                "false" -> {}
                                else -> parts += sub
                            }
                        }
                        return when (parts.size) {
                            0 -> "false"
                            1 -> parts[0]
                            else -> parts.joinToString(" || ")
                        }
                    }
                }
            }
        }
        if (cursor.size == 3 &&
            cursor.cleanIdentAt(0) == "target_pointer_width" &&
            cursor.punctCharAt(1) == '='
        ) {
            val litText = (cursor.trees[2] as? TokenTree.Literal)?.let(::unquoteCfgStringLiteral)
            if (litText in setOf("16", "32", "64")) {
                return "Usize.BITS == ${litText}u"
            }
        }
        return if (forRuntimeCfgMacro) {
            evalCfgExpressionTokens(clauseTokens).toString()
        } else {
            evalCfgTriState(clauseTokens, forRuntimeCfgMacro = false)?.toString()
        }
    }

    val evaluated = evalClause(tokens) ?: return null
    if (evaluated == "true" || evaluated == "false") return null
    if (registerImport) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.Usize")
    }
    return evaluated
}

private object CompileTimeTextMacroRule : BuiltinMacroCallRule("cfg", "stringify", "concat", "module_path") {
    override fun render(ctx: MacroInvocationContext): String =
        when (ctx.macroName) {
            "cfg" -> {
                val rawTokens = ctx.tokens.clone().toList()
                if (ctx.emitter.isRuntimePointerWidthCfgAllowed()) {
                    renderRuntimePointerWidthCfgExpr(ctx.emitter, rawTokens)?.let { return it }
                }
                evalCfgExpressionTokens(rawTokens).toString()
            }
            "stringify" -> renderKotlinDoubleQuotedString(CompileTimeMacroStringEvaluator.stringifyStream(ctx.tokens))
            "module_path" ->
                renderKotlinDoubleQuotedString(
                    ctx.emitter.headerContext.packageName
                        .orEmpty()
                        .replace(".", "::"),
                )
            else ->
                CompileTimeMacroStringEvaluator
                    .evaluateConcat(
                        tokens = ctx.tokens,
                        sourceFilePath = ctx.emitter.headerContext.sourceFilePath,
                        profile = ctx.emitter.activeCfgProfile,
                    )?.first
                    ?.let(::renderKotlinDoubleQuotedString) ?: run {
                    val parts = ctx.renderCommaExprs()
                    if (parts.isEmpty()) "\"\"" else parts.joinToString(" + ")
                }
        }
}

private object EnvMacroRule : BuiltinMacroCallRule("env", "option_env") {
    override fun render(ctx: MacroInvocationContext): String {
        val firstPart = ctx.splitArgs().firstOrNull { it.isNotEmpty() }
        val varName =
            firstPart?.let {
                CompileTimeMacroStringEvaluator(
                    rawTrees = it,
                    sourceFilePath = ctx.emitter.headerContext.sourceFilePath,
                    profile = ctx.emitter.activeCfgProfile,
                ).evaluate()
            } ?: error("${ctx.macroName}! expects a compile-time environment variable name")
        val resolved =
            resolveCompileTimeCargoEnv(
                varName = varName,
                sourceFilePath = ctx.emitter.headerContext.sourceFilePath,
                profile = ctx.emitter.activeCfgProfile,
            )
        return when (ctx.macroName) {
            "option_env" -> resolved?.let(::renderKotlinDoubleQuotedString) ?: "null"
            else -> renderKotlinDoubleQuotedString(resolved.orEmpty())
        }
    }
}

private object IncludeFileMacroRule : BuiltinMacroCallRule("include_bytes", "include_str") {
    override fun render(ctx: MacroInvocationContext): String {
        val singlePart =
            ctx.splitArgs().singleOrNull { it.isNotEmpty() }
                ?: error("${ctx.macroName}! expects a compile-time string path argument")
        val sourceFilePath = ctx.emitter.headerContext.sourceFilePath
        val evaluator =
            CompileTimeMacroStringEvaluator(
                rawTrees = singlePart,
                sourceFilePath = sourceFilePath,
                profile = ctx.emitter.activeCfgProfile,
            )
        val relPath =
            evaluator.evaluate()
                ?: error("${ctx.macroName}! expects a compile-time string path argument")
        if (evaluator.referencesUnresolvedBuildEnv) {
            return when (ctx.macroName) {
                "include_bytes" ->
                    if (!ctx.emitter.headerContext.rawAbiMode) {
                        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(ctx.emitter.headerContext)
                        CoreIntrinsicLowering.registerCoreImport(ctx.emitter, "$coreNs.ptr.SliceRef")
                        CoreIntrinsicLowering.registerCoreImport(ctx.emitter, "$coreNs.mem.PrimitiveLayouts")
                        "SliceRef.empty(PrimitiveLayouts.U8)"
                    } else {
                        "emptyList()"
                    }
                "include_str" -> "\"\""
                else -> error("unsupported include macro: ${ctx.macroName}")
            }
        }
        val resolvedPath = resolveIncludeTargetOnDisk(sourceFilePath, relPath)
        val kmPath = KmPath(resolvedPath)
        val meta = SystemFileSystem.metadataOrNull(kmPath)
        require(meta != null && meta.isRegularFile) {
            "${ctx.macroName}! target file not found: $resolvedPath"
        }
        val bytes = SystemFileSystem.readBytes(kmPath)
        return when (ctx.macroName) {
            "include_bytes" -> {
                if (!ctx.emitter.headerContext.rawAbiMode) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(ctx.emitter.headerContext)
                    if (bytes.isEmpty()) {
                        CoreIntrinsicLowering.registerCoreImport(ctx.emitter, "$coreNs.ptr.SliceRef")
                        CoreIntrinsicLowering.registerCoreImport(ctx.emitter, "$coreNs.mem.PrimitiveLayouts")
                        "SliceRef.empty(PrimitiveLayouts.U8)"
                    } else {
                        CoreIntrinsicLowering.registerCoreImport(ctx.emitter, "$coreNs.array.RustArray")
                        ctx.emitter.extraTypePathImports += "import kotlin.io.encoding.Base64"
                        "RustArray.fromBytes(${renderChunkedBase64ByteArrayExpr(Base64.Default.encode(bytes), ctx.indent)})"
                    }
                } else if (bytes.isEmpty()) {
                    "emptyList()"
                } else {
                    ctx.emitter.extraTypePathImports += "import kotlin.io.encoding.Base64"
                    "${renderChunkedBase64ByteArrayExpr(Base64.Default.encode(bytes), ctx.indent)}.map { it.toUByte() }"
                }
            }
            "include_str" -> renderChunkedStringLiteralExpr(bytes.decodeToString(throwOnInvalidSequence = true), ctx.indent)
            else -> error("unsupported include macro: ${ctx.macroName}")
        }
    }
}

private object MatchesMacroRule : BuiltinMacroCallRule("matches") {
    private val matchArmTail: List<TokenTree> =
        listOf(
            RustTokenCursor.punctTree('=', Spacing.Joint),
            RustTokenCursor.punctTree('>'),
            RustTokenCursor.identTree("true"),
            RustTokenCursor.punctTree(','),
            RustTokenCursor.identTree("_"),
            RustTokenCursor.punctTree('=', Spacing.Joint),
            RustTokenCursor.punctTree('>'),
            RustTokenCursor.identTree("false"),
        )

    override fun render(ctx: MacroInvocationContext): String {
        val parts = ctx.splitArgs().filter { it.isNotEmpty() }
        if (parts.size < 2) return "false"
        val scrutineeTokens =
            if (parts[0].any { it is TokenTree.Group && it.value.delimiter() == Delimiter.Brace }) {
                listOf(RustTokenCursor.groupTree(Delimiter.Parenthesis, parts[0]))
            } else {
                parts[0]
            }
        val armTokens = parts[1] + matchArmTail
        val fullTokens = listOf(RustTokenCursor.identTree("match")) + scrutineeTokens + RustTokenCursor.groupTree(Delimiter.Brace, armTokens)
        return ctx.renderTreesAsExpr(fullTokens)
    }
}

private object SynDelimiterOrTokenMacroRule : BuiltinMacroCallRule("Token", "parenthesized", "braced", "bracketed") {
    override fun render(ctx: MacroInvocationContext): String {
        if (ctx.macroName == "Token") {
            return RustTokenCursor.resolveSynTokenStreamTypeName(ctx.tokens)?.let { "$it.default()" } ?: "Token"
        }
        val delim = ctx.emitter.extractDelimitedMacroParts(ctx.mac, ctx.indent, ctx.selfTypeName)
        return if (delim != null) {
            ctx.emitter.renderSourceResultTry("${delim.first}(${delim.third})", "return")
        } else {
            ctx.renderPlainFnCallFallback()
        }
    }
}

private object InlineHostMacroRule : BuiltinMacroCallRule("cpp", "c", "inline_c") {
    override fun render(ctx: MacroInvocationContext): String {
        val emitter = ctx.emitter
        val inlineCall =
            emitter.ffiCollector.recordInlineExpressionMacro(
                mac = ctx.mac,
                enclosingFnKotlinName = emitter.currentEnclosingFunctionName,
                renderRustType = { rustTy, isParam ->
                    val prevAbi = emitter.inExternAbiSignature
                    val prevParam = emitter.inExternParamType
                    emitter.inExternAbiSignature = true
                    emitter.inExternParamType = isParam
                    try {
                        emitter.renderType(rustTy, ctx.selfTypeName)
                    } finally {
                        emitter.inExternParamType = prevParam
                        emitter.inExternAbiSignature = prevAbi
                    }
                },
                resolveLocalExprName = { raw -> emitter.scopeBuilder.resolveLocalKotlinName(raw) ?: rustValueIdentToKotlin(raw) },
            )
        return inlineCall ?: ctx.renderPlainFnCallFallback()
    }
}

private object StaticAssertionsMacroRule : BuiltinMacroCallRule(
    "assert_impl_all",
    "assert_not_impl_any",
    "assert_impl_any",
    "assert_impl_one",
) {
    override fun render(ctx: MacroInvocationContext): String = ""
}

private val BUILTIN_MACRO_CALL_RULES: List<BuiltinMacroCallRule> =
    listOf(
        StaticAssertionsMacroRule,
        VecMacroRule,
        EqualityAssertMacroRule,
        CompileTimeTextMacroRule,
        EnvMacroRule,
        IncludeFileMacroRule,
        MatchesMacroRule,
        SynDelimiterOrTokenMacroRule,
        InlineHostMacroRule,
    )

private val BUILTIN_MACRO_CALL_RULES_BY_NAME: Map<String, BuiltinMacroCallRule> =
    buildMap {
        for (rule in BUILTIN_MACRO_CALL_RULES) {
            for (name in rule.names) {
                put(name, rule)
            }
        }
    }

/**
 * Typed token hierarchy for `quote!` / `quote_spanned!` template emission.
 */
internal sealed class QuoteEmitToken {
    data class Placeholder(
        val kotlinIdent: String,
    ) : QuoteEmitToken()

    data class AttrGroup(
        val inner: List<QuoteEmitToken>,
    ) : QuoteEmitToken()

    data class Word(
        val text: String,
    ) : QuoteEmitToken()

    data class Punct(
        val ch: Char,
        val isAlone: Boolean,
    ) : QuoteEmitToken()

    data class DelimitedGroup(
        val delimiter: Delimiter,
        val inner: List<QuoteEmitToken>,
    ) : QuoteEmitToken()
}

internal open class QuoteTemplateTokenEmitter {
    private val emitted = ArrayList<QuoteEmitToken>()
    private val boundVariables = LinkedHashMap<String, String>()

    fun tokens(): List<QuoteEmitToken> = emitted.toList()

    fun bindings(): Map<String, String> = boundVariables.toMap()

    fun placeholder(kotlinIdent: String) {
        emitted += QuoteEmitToken.Placeholder(kotlinIdent)
        if (kotlinIdent != "this") {
            boundVariables[kotlinIdent] = kotlinIdent
        }
    }

    fun attrGroup(buildInner: (QuoteTemplateTokenEmitter) -> Unit) {
        val child = spawnChild()
        buildInner(child)
        boundVariables.putAll(child.boundVariables)
        emitted += QuoteEmitToken.AttrGroup(child.tokens())
    }

    fun group(delimiter: Delimiter, buildInner: (QuoteTemplateTokenEmitter) -> Unit) {
        val child = spawnChild()
        buildInner(child)
        boundVariables.putAll(child.boundVariables)
        emitted += QuoteEmitToken.DelimitedGroup(delimiter, child.tokens())
    }

    fun inlineRepetition(buildInner: (QuoteTemplateTokenEmitter) -> Unit) {
        val child = spawnChild()
        buildInner(child)
        boundVariables.putAll(child.boundVariables)
        emitted.addAll(child.tokens())
    }

    fun word(text: String) {
        emitted += QuoteEmitToken.Word(text)
    }

    fun punct(ch: Char, spacing: Spacing) {
        emitted += QuoteEmitToken.Punct(ch, isAlone = spacing == Spacing.Alone)
    }

    protected open fun spawnChild(): QuoteTemplateTokenEmitter = QuoteTemplateTokenEmitter()

    open fun renderTemplate(): String {
        val sb = StringBuilder()
        renderListInto(emitted, sb)
        return sb.toString().trim()
    }

    protected open fun renderListInto(list: List<QuoteEmitToken>, out: StringBuilder) {
        for (tok in list) {
            when (tok) {
                is QuoteEmitToken.Placeholder -> out.append("`#`").append(tok.kotlinIdent).append(' ')
                is QuoteEmitToken.AttrGroup -> {
                    out.append("`#`[")
                    renderListInto(tok.inner, out)
                    out.append("] ")
                }
                is QuoteEmitToken.Word -> out.append(tok.text).append(' ')
                is QuoteEmitToken.Punct -> {
                    out.append(tok.ch)
                    if (tok.isAlone) out.append(' ')
                }
                is QuoteEmitToken.DelimitedGroup -> {
                    val (open, close) =
                        when (tok.delimiter) {
                            Delimiter.Brace -> "{ " to " } "
                            Delimiter.Parenthesis -> "(" to ") "
                            Delimiter.Bracket -> "[" to "] "
                            Delimiter.None -> "" to " "
                        }
                    out.append(open)
                    renderListInto(tok.inner, out)
                    out.append(close)
                }
            }
        }
    }
}

private class QuoteMacroTokenEmitter(
    trees: List<TokenTree>,
    private val emitter: KotlinJ2KEmitter,
    private val selfTypeName: String?,
) : RustTokenCursor(trees) {
    fun renderCall(
        fnName: String,
        indent: String,
        spanned: Boolean,
    ): String {
        var bodyStartIdx = 0
        var spanArg: String? = null
        if (spanned) {
            for (i in 0 until size - 1) {
                if (punctCharAt(i) == '=' && punctCharAt(i + 1) == '>') {
                    val spanStream = TokenStream.fromTokenTrees(trees.subList(0, i))
                    spanArg = emitter.parseAndRenderTokenStreamAsExpr(spanStream, indent, selfTypeName)
                    bodyStartIdx = i + 2
                    break
                }
            }
        }
        val bodyEmitter =
            if (bodyStartIdx > 0) {
                QuoteMacroTokenEmitter(trees.subList(bodyStartIdx, size), emitter, selfTypeName)
            } else {
                this
            }
        val templateOut = QuoteTemplateTokenEmitter()
        bodyEmitter.emitInto(templateOut)
        val templateLit = renderKotlinDoubleQuotedString(templateOut.renderTemplate())
        val callArgs = mutableListOf<String>()
        if (spanArg != null) callArgs += spanArg
        callArgs += templateLit
        for ((k, v) in templateOut.bindings()) {
            callArgs += "\"$k\" to $v"
        }
        return KotlinTokenEmitter()
            .macroCall(callee = fnName, open = "(", close = ")") { inner ->
                callArgs.forEachIndexed { idx, arg ->
                    if (idx > 0) inner.punct(',')
                    inner.raw(arg)
                }
            }.render()
    }

    fun emitInto(out: QuoteTemplateTokenEmitter) {
        var i = 0
        while (i < size) {
            if (punctCharAt(i) == '#' && i + 1 < size) {
                val nextIdent = cleanIdentAt(i + 1)
                val nextBracket = groupAt(i + 1, Delimiter.Bracket)
                val nextParen = groupAt(i + 1, Delimiter.Parenthesis)
                when {
                    nextIdent != null -> {
                        val ktIdent =
                            when {
                                nextIdent == "self" -> "this"
                                nextIdent == "Self" -> selfTypeName ?: "Self"
                                nextIdent.first().isUpperCase() -> rustTypeIdentToKotlin(nextIdent)
                                else -> emitter.scopeBuilder.resolveLocalKotlinName(nextIdent) ?: rustValueIdentToKotlin(nextIdent)
                            }
                        out.placeholder(ktIdent)
                        i += 2
                        continue
                    }
                    nextBracket != null -> {
                        out.attrGroup { child ->
                            QuoteMacroTokenEmitter(nextBracket.stream().toList(), emitter, selfTypeName).emitInto(child)
                        }
                        i += 2
                        continue
                    }
                    nextParen != null -> {
                        out.inlineRepetition { child ->
                            QuoteMacroTokenEmitter(nextParen.stream().toList(), emitter, selfTypeName).emitInto(child)
                        }
                        i += 2
                        if (punctCharAt(i) == '*') i++
                        continue
                    }
                }
            }
            when (val tt = trees[i]) {
                is TokenTree.Ident -> out.word(tt.value.toString())
                is TokenTree.Literal -> out.word(tt.value.toString())
                is TokenTree.Punct -> out.punct(tt.value.asChar(), tt.value.spacing())
                is TokenTree.Group ->
                    out.group(tt.value.delimiter()) { child ->
                        QuoteMacroTokenEmitter(tt.value.stream().toList(), emitter, selfTypeName).emitInto(child)
                    }
            }
            i++
        }
    }

    fun collectFlatMacroTokenArgs(): List<String> {
        val out = mutableListOf<String>()
        for (tt in trees) {
            when (tt) {
                is TokenTree.Ident -> {
                    val raw = tt.value.toString().removePrefix("r#")
                    if (raw != "_" && raw !in IGNORED_QUOTE_KEYWORDS) {
                        val localName = emitter.scopeBuilder.resolveLocalKotlinName(raw)
                        out +=
                            when {
                                raw == "self" -> "this"
                                raw == "Self" -> selfTypeName ?: "Self"
                                raw == "true" || raw == "false" -> raw
                                localName != null -> localName
                                raw in emitter.inspector.declaredConstNames -> emitter.inspector.declaredConstNames.getValue(raw)
                                emitter.isScreamingSnakeIdent(raw) -> rustConstIdentToKotlin(raw)
                                raw.first().isUpperCase() -> rustTypeIdentToKotlin(raw)
                                else -> rustValueIdentToKotlin(raw)
                            }
                    }
                }
                is TokenTree.Literal -> out += emitter.renderLit(Lit.new(tt.value))
                is TokenTree.Group ->
                    out.addAll(QuoteMacroTokenEmitter(tt.value.stream().toList(), emitter, selfTypeName).collectFlatMacroTokenArgs())
                is TokenTree.Punct -> Unit
            }
        }
        return out
    }
}

internal fun evaluateCompileTimeMacroString(trees: List<TokenTree>): String? = CompileTimeMacroStringEvaluator(trees).evaluate()

private class CompileTimeMacroStringEvaluator(
    rawTrees: List<TokenTree>,
    private val sourceFilePath: String? = null,
    private val profile: CfgTargetProfile = CfgTargetProfile(),
) : RustTokenCursor(unwrapNoneGroupSlice(rawTrees)) {
    var referencesUnresolvedBuildEnv: Boolean = false
        private set

    fun evaluate(): String? {
        if (size == 0) return null
        if (size == 1) {
            when (val single = trees[0]) {
                is TokenTree.Literal -> {
                    val strRes = single.value.strValue()
                    strRes.value?.let { return it }
                    return when (val lit = Lit.new(single.value)) {
                        is Lit.Str -> lit.value.value()
                        is Lit.Char -> {
                            val cp = lit.value.value()
                            if (cp in 0x10000..0x10FFFF) {
                                val hi = ((cp - 0x10000) ushr 10) + 0xD800
                                val lo = ((cp - 0x10000) and 0x3FF) + 0xDC00
                                charArrayOf(hi.toChar(), lo.toChar()).concatToString()
                            } else {
                                cp.toChar().toString()
                            }
                        }
                        is Lit.Int -> lit.value.base10Digits()
                        is Lit.Float -> lit.value.base10Digits()
                        is Lit.Bool -> lit.value.value().toString()
                        else -> null
                    }
                }
                is TokenTree.Ident -> {
                    val id = single.value.toString()
                    if (id == "true" || id == "false") return id
                }
                else -> Unit
            }
        }
        val lastGrp = if (size >= 3 && punctCharAt(size - 2) == '!') groupAt(size - 1) else null
        if (lastGrp != null) {
            val validPath = (0 until size - 2).all { idx -> identAt(idx) != null || punctCharAt(idx) == ':' }
            val macroIdent = identAt(size - 3)?.removePrefix("r#")
            if (validPath && macroIdent != null) {
                val argStream = lastGrp.stream()
                return when (macroIdent) {
                    "stringify" -> stringifyStream(argStream)
                    "concat" -> {
                        val res = evaluateConcat(argStream, sourceFilePath, profile) ?: return null
                        if (res.second) referencesUnresolvedBuildEnv = true
                        res.first
                    }
                    "env" -> {
                        val firstArg = splitMacroArguments(argStream).firstOrNull { it.isNotEmpty() } ?: return null
                        val varEval = CompileTimeMacroStringEvaluator(firstArg, sourceFilePath, profile)
                        val varName = varEval.evaluate() ?: return null
                        if (varEval.referencesUnresolvedBuildEnv) referencesUnresolvedBuildEnv = true
                        val resolved = resolveCompileTimeCargoEnv(varName, sourceFilePath, profile)
                        if (resolved != null) {
                            resolved
                        } else {
                            referencesUnresolvedBuildEnv = true
                            ""
                        }
                    }
                    else -> null
                }
            }
        }
        return null
    }

    companion object {
        fun stringifyStream(tokens: TokenStream): String {
            val flat = mutableListOf<TokenTree>()
            flattenNoneDelimitedGroups(tokens, flat)
            return TokenStream.fromTokenTrees(flat).toString()
        }

        fun evaluateConcat(
            tokens: TokenStream,
            sourceFilePath: String? = null,
            profile: CfgTargetProfile = CfgTargetProfile(),
        ): Pair<String, Boolean>? {
            val sb = StringBuilder()
            var hasUnresolvedEnv = false
            for (part in splitMacroArguments(tokens)) {
                if (part.isEmpty()) continue
                val child = CompileTimeMacroStringEvaluator(part, sourceFilePath, profile)
                val piece = child.evaluate() ?: return null
                if (child.referencesUnresolvedBuildEnv) hasUnresolvedEnv = true
                sb.append(piece)
            }
            return sb.toString() to hasUnresolvedEnv
        }
    }
}

private fun toAbsoluteLexicalIfAnchorExists(path: String): String {
    val norm = normalizeLexicalPath(path)
    if (norm.startsWith("/") || (norm.length >= 3 && norm[0].isLetter() && norm[1] == ':' && norm[2] == '/')) {
        return norm
    }
    if (SystemFileSystem.exists(KmPath(norm))) {
        return normalizeLexicalPath(SystemFileSystem.resolve(KmPath(norm)).toString())
    }
    val slashIdx = norm.lastIndexOf('/')
    if (slashIdx > 0) {
        val parent = norm.substring(0, slashIdx)
        val tail = norm.substring(slashIdx + 1)
        if (SystemFileSystem.exists(KmPath(parent))) {
            val resolvedParent = normalizeLexicalPath(SystemFileSystem.resolve(KmPath(parent)).toString())
            return normalizeLexicalPath("$resolvedParent/$tail")
        }
    }
    return norm
}

private fun findCargoManifestDirectory(sourceFilePath: String?): String? {
    val raw = sourceFilePath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    var dir = toAbsoluteLexicalIfAnchorExists(raw)
    val lastSlash = dir.lastIndexOf('/')
    if (lastSlash < 0) return null
    dir = if (lastSlash == 0) "/" else dir.substring(0, lastSlash)
    while (dir.isNotEmpty()) {
        val candidate = if (dir == "/") "/Cargo.toml" else "$dir/Cargo.toml"
        val meta = SystemFileSystem.metadataOrNull(KmPath(candidate))
        if (meta != null && meta.isRegularFile) return dir
        val parentSlash = dir.lastIndexOf('/')
        if (parentSlash < 0 || dir == "/") break
        dir = if (parentSlash == 0) "/" else dir.substring(0, parentSlash)
    }
    return null
}

private fun parseCargoPackageMetadata(manifestDir: String): Map<String, String> {
    val cargoPath = KmPath(if (manifestDir == "/") "/Cargo.toml" else "$manifestDir/Cargo.toml")
    val meta = SystemFileSystem.metadataOrNull(cargoPath)
    if (meta == null || !meta.isRegularFile) return emptyMap()
    val text = SystemFileSystem.readBytes(cargoPath).decodeToString()
    val out = linkedMapOf<String, String>()
    var inPackage = false
    for (rawLine in text.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith('#')) continue
        if (line.startsWith('[') && line.endsWith(']')) {
            inPackage = line == "[package]"
            continue
        }
        if (!inPackage) continue
        val eqIdx = line.indexOf('=')
        if (eqIdx <= 0) continue
        val key = line.substring(0, eqIdx).trim()
        val rhs = line.substring(eqIdx + 1).trim()
        if (rhs.startsWith('"') && rhs.indexOf('"', 1) > 0) {
            out[key] = rhs.substring(1, rhs.indexOf('"', 1))
        }
    }
    return out
}

/**
 * The text a compile-time string expression stands for (a literal, `concat!`, `stringify!`, `env!`), and whether it
 * reads an environment variable only the crate's build script sets, which is then taken as empty.
 */
internal fun evaluateCompileTimeString(
    tokens: List<TokenTree>,
    sourceFilePath: String?,
    profile: CfgTargetProfile,
): Pair<String, Boolean>? {
    val evaluator = CompileTimeMacroStringEvaluator(tokens, sourceFilePath, profile)
    return evaluator.evaluate()?.let { it to evaluator.referencesUnresolvedBuildEnv }
}

internal fun resolveCompileTimeCargoEnv(
    varName: String,
    sourceFilePath: String?,
    profile: CfgTargetProfile,
): String? {
    if (varName == "TARGET") {
        val arch = profile.targetArch ?: return null
        val os = profile.targetOs ?: return null
        val vendor = profile.targetVendor ?: "unknown"
        val envSuffix =
            profile.targetEnv
                ?.takeIf { it.isNotEmpty() }
                ?.let { "-$it" }
                .orEmpty()
        return "$arch-$vendor-$os$envSuffix"
    }
    val manifestDir = findCargoManifestDirectory(sourceFilePath) ?: return null
    if (varName == "CARGO_MANIFEST_DIR") return manifestDir
    if (varName == "OUT_DIR") {
        val outDir = if (manifestDir == "/") "/out" else "$manifestDir/out"
        return outDir.takeIf { SystemFileSystem.metadataOrNull(KmPath(it))?.isDirectory == true }
    }
    val pkg = parseCargoPackageMetadata(manifestDir)
    return when (varName) {
        "CARGO_PKG_NAME" -> pkg["name"]
        "CARGO_CRATE_NAME" -> pkg["name"]?.replace('-', '_')
        "CARGO_PKG_VERSION" -> pkg["version"]
        "CARGO_PKG_VERSION_MAJOR" -> pkg["version"]?.split('.')?.getOrNull(0)
        "CARGO_PKG_VERSION_MINOR" -> pkg["version"]?.split('.')?.getOrNull(1)
        "CARGO_PKG_VERSION_PATCH" ->
            pkg["version"]
                ?.split('.')
                ?.getOrNull(2)
                ?.substringBefore('-')
                ?.substringBefore('+')
        "CARGO_PKG_DESCRIPTION" -> pkg["description"]
        "CARGO_PKG_HOMEPAGE" -> pkg["homepage"]
        "CARGO_PKG_REPOSITORY" -> pkg["repository"]
        else -> null
    }
}

private const val INCLUDE_CONSTANT_POOL_CHUNK_BYTES: Int = 48_000

/** The path of the file that an `include_str!` or `include_bytes!` names, when the crate does not have it. */
internal fun Macro.missingIncludedFile(sourceFilePath: String?): String? {
    if (path.lastCleanIdent() !in setOf("include_bytes", "include_str") || sourceFilePath == null) return null
    val evaluator = CompileTimeMacroStringEvaluator(clonedTokenList(), sourceFilePath, TranslationSession.cfgTargetProfile)
    val named = evaluator.evaluate()?.takeUnless { evaluator.referencesUnresolvedBuildEnv } ?: return null
    val file = SystemFileSystem.metadataOrNull(KmPath(resolveIncludeTargetOnDisk(sourceFilePath, named)))
    return named.takeUnless { file?.isRegularFile == true }
}

internal fun resolveIncludeTargetPath(
    sourceFilePath: String?,
    relativeIncludePath: String,
): String {
    val baseFile =
        sourceFilePath?.trim()?.takeIf { it.isNotEmpty() }
            ?: error("include_bytes!/include_str! requires FileHeaderContext.sourceFilePath")
    val normalizedInclude = relativeIncludePath.replace('\\', '/')
    val isAbsoluteInclude =
        normalizedInclude.startsWith("/") ||
            (normalizedInclude.length >= 3 && normalizedInclude[0].isLetter() && normalizedInclude[1] == ':' && normalizedInclude[2] == '/')
    val combined =
        if (isAbsoluteInclude) {
            normalizedInclude
        } else {
            val normBase = baseFile.replace('\\', '/')
            val slashIdx = normBase.lastIndexOf('/')
            if (slashIdx >= 0) "${normBase.substring(0, slashIdx)}/$normalizedInclude" else normalizedInclude
        }
    return normalizeLexicalPath(combined)
}

internal fun resolveIncludeTargetOnDisk(
    sourceFilePath: String?,
    relativeIncludePath: String,
): String {
    val primary = resolveIncludeTargetPath(sourceFilePath, relativeIncludePath)
    if (SystemFileSystem.metadataOrNull(KmPath(primary))?.isRegularFile == true) {
        return primary
    }
    if (!sourceFilePath.isNullOrBlank() && relativeIncludePath.replace('\\', '/').startsWith("../")) {
        val manifestDir = findCargoManifestDirectory(sourceFilePath)
        val manifestParent = manifestDir?.substringBeforeLast('/', "")
        val resolvedPrimary = toAbsoluteLexicalIfAnchorExists(primary)
        if (!manifestDir.isNullOrEmpty() &&
            !manifestParent.isNullOrEmpty() &&
            resolvedPrimary.startsWith("$manifestParent/") &&
            !resolvedPrimary.startsWith("$manifestDir/")
        ) {
            val escapedTail = resolvedPrimary.removePrefix("$manifestParent/")
            val packagedCrateRootCandidate = normalizeLexicalPath("$manifestDir/$escapedTail")
            if (SystemFileSystem.metadataOrNull(KmPath(packagedCrateRootCandidate))?.isRegularFile == true) {
                return packagedCrateRootCandidate
            }
        }
    }
    return primary
}

internal fun normalizeLexicalPath(path: String): String {
    val normalized = path.replace('\\', '/')
    val hasDrivePrefix = normalized.length >= 3 && normalized[0].isLetter() && normalized[1] == ':' && normalized[2] == '/'
    val rootPrefix =
        when {
            hasDrivePrefix -> normalized.substring(0, 3)
            normalized.startsWith("/") -> "/"
            else -> ""
        }
    val stack = mutableListOf<String>()
    for (seg in normalized.substring(rootPrefix.length).split('/')) {
        when (seg) {
            "", "." -> Unit
            ".." ->
                when {
                    stack.isNotEmpty() && stack.last() != ".." -> stack.removeAt(stack.lastIndex)
                    rootPrefix.isEmpty() -> stack += ".."
                }
            else -> stack += seg
        }
    }
    return rootPrefix + stack.joinToString("/")
}

private fun renderIndentedBuildStringChunks(
    chunks: List<String>,
    outerIndent: String,
): String =
    buildString {
        append("buildString {\n")
        for (chunk in chunks) {
            append(outerIndent)
                .append("    append(")
                .append(renderKotlinDoubleQuotedString(chunk))
                .append(")\n")
        }
        append(outerIndent).append('}')
    }

private fun renderChunkedBase64ByteArrayExpr(
    encoded: String,
    indent: String,
): String {
    if (encoded.length <= INCLUDE_CONSTANT_POOL_CHUNK_BYTES) {
        return "Base64.decode(${renderKotlinDoubleQuotedString(encoded)})"
    }
    val chunks = encoded.chunked(INCLUDE_CONSTANT_POOL_CHUNK_BYTES)
    val innerBuildString = renderIndentedBuildStringChunks(chunks, "$indent    ")
    return "Base64.decode(\n$indent    $innerBuildString,\n$indent)"
}

private fun renderChunkedStringLiteralExpr(
    text: String,
    indent: String,
): String {
    val chunks = chunkModifiedUtf8String(text, INCLUDE_CONSTANT_POOL_CHUNK_BYTES)
    if (chunks.size <= 1) return renderKotlinDoubleQuotedString(text)
    return renderIndentedBuildStringChunks(chunks, indent)
}

internal fun chunkModifiedUtf8String(
    text: String,
    maxBytesPerChunk: Int = INCLUDE_CONSTANT_POOL_CHUNK_BYTES,
): List<String> {
    if (text.isEmpty()) return listOf("")
    val chunks = mutableListOf<String>()
    var chunkStart = 0
    var chunkBytes = 0
    var idx = 0
    while (idx < text.length) {
        val ch = text[idx]
        val isSurrogatePair = ch.isHighSurrogate() && idx + 1 < text.length && text[idx + 1].isLowSurrogate()
        val charLen = if (isSurrogatePair) 2 else 1
        // JVM constant-pool Strings use Modified UTF-8: NUL or U+0080..U+07FF takes 2 bytes,
        // other BMP chars take 3 bytes, and supplementary pairs take 2 * 3 = 6 bytes.
        val addedBytes =
            when {
                isSurrogatePair -> 6
                ch.code in 0x0001..0x007F -> 1
                ch.code <= 0x07FF -> 2
                else -> 3
            }
        if (chunkBytes + addedBytes > maxBytesPerChunk && idx > chunkStart) {
            chunks += text.substring(chunkStart, idx)
            chunkStart = idx
            chunkBytes = 0
        }
        chunkBytes += addedBytes
        idx += charLen
    }
    if (chunkStart < text.length) {
        chunks += text.substring(chunkStart)
    }
    return chunks
}

internal fun KotlinJ2KEmitter.parseAndRenderTokenStreamAsExpr(
    stream: TokenStream,
    indent: String,
    selfTypeName: String?,
): String {
    val parsed = parse2(ExprParse::parse, stream.clone()).getOrNull()
    if (parsed != null) return renderExpr(parsed, indent, selfTypeName)
    return QuoteMacroTokenEmitter(stream.clone().toList(), this, selfTypeName)
        .collectFlatMacroTokenArgs()
        .joinToString(", ")
}

internal fun KotlinJ2KEmitter.recordExperimentalBitwiseOpIfNeeded(
    op: String,
    vararg kinds: NumericKind?,
    selfTypeName: String? = null,
    operandExpr: Expr? = null,
) {
    if (kinds.any { it == NumericKind.I8 || it == NumericKind.I16 }) {
        usedExperimentalBitwiseOps += op
        return
    }
    if (kinds.any { it != null }) return
    val operandTy = operandExpr?.let { inferExprRenderedType(it, selfTypeName)?.removeSuffix("?")?.trim() }
    if (operandTy == "Byte" || operandTy == "Short") {
        usedExperimentalBitwiseOps += op
    }
}

internal fun KotlinJ2KEmitter.renderBitwiseComplementOperand(
    operand: Expr,
    indent: String,
    selfTypeName: String?,
): String {
    val rendered = renderExpr(operand, indent, selfTypeName)
    val operandKind = inferExprNumericKind(operand, selfTypeName)
    recordExperimentalBitwiseOpIfNeeded("inv", operandKind, selfTypeName = selfTypeName, operandExpr = operand)
    val recv = if (isAtomicPostfixReceiver(operand, rendered)) rendered else "($rendered)"
    return when (operandKind) {
        NumericKind.I8 -> "($recv.toInt().inv()).toByte()"
        NumericKind.I16 -> "($recv.toInt().inv()).toShort()"
        else -> "$recv.inv()"
    }
}

internal fun KotlinJ2KEmitter.isKnownIntegerBitmaskExpr(expr: Expr): Boolean =
    when (expr) {
        is Expr.Lit -> expr.lit is Lit.Int || expr.lit is Lit.Byte
        is Expr.Paren -> isKnownIntegerBitmaskExpr(expr.expr)
        is Expr.Group -> isKnownIntegerBitmaskExpr(expr.expr)
        is Expr.Unary -> (expr.op is UnOp.NotOp || expr.op is UnOp.Neg) && isKnownIntegerBitmaskExpr(expr.expr)
        is Expr.Cast -> {
            val target = renderType(expr.ty, null)
            target in NUMERIC_CAST_TARGETS || resolveNumericKind(target) != null
        }
        is Expr.Binary ->
            when (expr.op) {
                is BinOp.BitAnd, is BinOp.BitOr, is BinOp.BitXor, is BinOp.Shl, is BinOp.Shr,
                is BinOp.Add, is BinOp.Sub, is BinOp.Mul,
                -> true
                else -> false
            }
        is Expr.Path -> {
            val last = expr.path.lastCleanIdent()
            val inferredTy = inferExprRenderedType(expr, null)?.removeSuffix("?")?.trim()
            last != null &&
                last != "true" &&
                last != "false" &&
                last != "DEFAULT" &&
                !last.startsWith("IS_") &&
                !last.startsWith("HAS_") &&
                !last.startsWith("NEEDS_") &&
                !last.startsWith("CAN_") &&
                !last.startsWith("ALLOW_") &&
                inferredTy != "Boolean" &&
                (inferredTy == null || resolveNumericKind(inferredTy) != null) &&
                (isScreamingSnakeIdent(last) || last in inspector.declaredConstNames)
        }
        else -> false
    }

internal fun KotlinJ2KEmitter.isKnownBooleanCastSource(expr: Expr): Boolean =
    when (expr) {
        is Expr.Lit -> expr.lit is Lit.Bool
        is Expr.Paren -> isKnownBooleanCastSource(expr.expr)
        is Expr.Group -> isKnownBooleanCastSource(expr.expr)
        is Expr.Let -> true
        is Expr.Unary -> expr.op is UnOp.NotOp && !isKnownIntegerBitmaskExpr(expr.expr)
        is Expr.Binary ->
            when (expr.op) {
                is BinOp.Eq, is BinOp.Ne, is BinOp.Lt, is BinOp.Le, is BinOp.Gt, is BinOp.Ge,
                is BinOp.And, is BinOp.Or,
                -> true
                else -> false
            }
        is Expr.MethodCall -> expr.method.toString() in BOOLEAN_CAST_SOURCE_METHODS
        else -> false
    }

internal fun KotlinJ2KEmitter.renderBinOp(op: BinOp): String =
    when (op) {
        is BinOp.Add -> "+"
        is BinOp.Sub -> "-"
        is BinOp.Mul -> "*"
        is BinOp.Div -> "/"
        is BinOp.Rem -> "%"
        is BinOp.And -> "&&"
        is BinOp.Or -> "||"
        is BinOp.BitXor -> "xor"
        is BinOp.BitAnd -> "and"
        is BinOp.BitOr -> "or"
        is BinOp.Shl -> "shl"
        is BinOp.Shr -> "shr"
        is BinOp.Eq -> "=="
        is BinOp.Lt -> "<"
        is BinOp.Le -> "<="
        is BinOp.Ne -> "!="
        is BinOp.Ge -> ">="
        is BinOp.Gt -> ">"
        is BinOp.AddAssign -> "+="
        is BinOp.SubAssign -> "-="
        is BinOp.MulAssign -> "*="
        is BinOp.DivAssign -> "/="
        is BinOp.RemAssign -> "%="
        is BinOp.BitXorAssign,
        is BinOp.BitAndAssign,
        is BinOp.BitOrAssign,
        is BinOp.ShlAssign,
        is BinOp.ShrAssign,
        -> "="
    }

/**
 * Extensible OOP rule and emitter hierarchy for lowering `syn.Lit` AST literals into Kotlin literal tokens.
 */
internal abstract class RustLiteralEmissionRule {
    abstract fun tryEmit(lit: Lit, ctx: RustLiteralKotlinEmitter): String?
}

internal object StrAndCStrLiteralEmissionRule : RustLiteralEmissionRule() {
    override fun tryEmit(lit: Lit, ctx: RustLiteralKotlinEmitter): String? =
        when (lit) {
            is Lit.Str -> renderKotlinDoubleQuotedString(lit.value.value())
            is Lit.CStr -> renderKotlinDoubleQuotedString(lit.value.value().decodeToString())
            else -> null
        }
}

internal object ByteStrAndByteLiteralEmissionRule : RustLiteralEmissionRule() {
    override fun tryEmit(lit: Lit, ctx: RustLiteralKotlinEmitter): String? =
        when (lit) {
            is Lit.ByteStr -> ctx.emitByteStrLiteral(lit)
            is Lit.Byte -> ctx.emitByteLiteral(lit)
            else -> null
        }
}

internal object IntLiteralEmissionRule : RustLiteralEmissionRule() {
    override fun tryEmit(lit: Lit, ctx: RustLiteralKotlinEmitter): String? =
        (lit as? Lit.Int)?.let(ctx::emitSynIntLiteral)
}

internal object FloatLiteralEmissionRule : RustLiteralEmissionRule() {
    override fun tryEmit(lit: Lit, ctx: RustLiteralKotlinEmitter): String? =
        (lit as? Lit.Float)?.let { ctx.emitFloatLiteral(it.value.base10Digits(), it.value.suffix()) }
}

internal object ScalarAndVerbatimLiteralEmissionRule : RustLiteralEmissionRule() {
    override fun tryEmit(lit: Lit, ctx: RustLiteralKotlinEmitter): String? =
        when (lit) {
            is Lit.Char -> ctx.emitCharLiteral(lit.value.value())
            is Lit.Bool -> lit.value.value().toString()
            is Lit.Verbatim -> lit.value.toString()
            else -> null
        }
}

internal open class RustLiteralKotlinEmitter(
    val emitter: KotlinJ2KEmitter,
    protected val rules: List<RustLiteralEmissionRule> = DEFAULT_RULES,
) {
    open fun emitLiteral(lit: Lit): String {
        for (rule in rules) {
            rule.tryEmit(lit, this)?.let { return it }
        }
        return lit.toString()
    }

    open fun emitByteStrLiteral(lit: Lit.ByteStr): String {
        val bytes = lit.value.value()
        val expectedTarget =
            emitter.currentExpectedParseTargetType
                ?: if (emitter.callArgumentNestingDepth == 0) emitter.currentEnclosingReturnRenderedType else null
        val cleanTarget = expectedTarget?.removeSuffix("?")?.trim()
        if (!emitter.headerContext.rawAbiMode) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(emitter.headerContext)
            val isAscii = bytes.all { it <= Byte.MAX_VALUE.toUByte() }
            if (cleanTarget == "RustArray<UByte>") {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.array.RustArray")
                return if (isAscii) {
                    "RustArray.fromUtf8(${renderKotlinDoubleQuotedString(bytes.joinToString("") { it.toInt().toChar().toString() })})"
                } else {
                    CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.PrimitiveLayouts")
                    "RustArray.of(PrimitiveLayouts.U8, ${bytes.joinToString(", ") { "${it}u.toUByte()" }})"
                }
            }
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.ptr.SliceRef")
            return if (isAscii) {
                "SliceRef.staticBytes(${renderKotlinDoubleQuotedString(bytes.joinToString("") { it.toInt().toChar().toString() })})"
            } else {
                "SliceRef.staticUBytes(${bytes.joinToString(", ") { "${it}u.toUByte()" }})"
            }
        }
        return if (bytes.any { it > Byte.MAX_VALUE.toUByte() }) {
            val ubyteArrayExpr = "ubyteArrayOf(${bytes.joinToString(", ") { "${it}u.toUByte()" }})"
            when (cleanTarget) {
                "List<UByte>" -> "$ubyteArrayExpr.asList()"
                "MutableList<UByte>" -> "$ubyteArrayExpr.toMutableList()"
                else -> ubyteArrayExpr
            }
        } else {
            val asciiEncoded = "${renderKotlinDoubleQuotedString(bytes.joinToString("") { it.toInt().toChar().toString() })}.encodeToByteArray()"
            when (cleanTarget) {
                "List<UByte>", "MutableList<UByte>" -> "$asciiEncoded.map { it.toUByte() }"
                else -> "$asciiEncoded.toUByteArray()"
            }
        }
    }

    open fun emitByteLiteral(lit: Lit.Byte): String =
        when (emitter.currentExpectedNumericKind) {
            NumericKind.U32 -> "${lit.value.value()}u"
            NumericKind.U64 -> "${lit.value.value()}uL"
            NumericKind.I32 -> "${lit.value.value()}"
            NumericKind.I64 -> "${lit.value.value()}L"
            else -> "${lit.value.value()}u.toUByte()"
        }

    open fun emitSynIntLiteral(lit: Lit.Int): String {
        val suffix = lit.value.suffix()
        val rawToken = lit.value.token().toString()
        val rawDigits = if (suffix.isNotEmpty() && rawToken.endsWith(suffix)) rawToken.dropLast(suffix.length) else rawToken
        val isOctal = rawDigits.startsWith("0o") || rawDigits.startsWith("0O")
        val expectedKind = emitter.currentExpectedNumericKind
        val is128Context =
            suffix == "u128" ||
                suffix == "i128" ||
                expectedKind == NumericKind.U128 ||
                expectedKind == NumericKind.I128 ||
                parseUnsigned128LiteralDigits(rawDigits)?.exceeds64BitUnsigned == true
        val digits =
            when {
                rawDigits.startsWith("0x") || rawDigits.startsWith("0X") -> rawDigits
                rawDigits.startsWith("0b") || rawDigits.startsWith("0B") ->
                    if (is128Context) rawDigits else binaryDigitsToHexLiteral(rawDigits)
                isOctal && is128Context -> rawDigits
                else -> lit.value.base10Digits()
            }
        return emitIntLiteral(digits, suffix)
    }

    open fun binaryDigitsToHexLiteral(rawDigits: String): String {
        val bits = rawDigits.substring(2).replace("_", "")
        if (bits.isEmpty() || bits.any { it != '0' && it != '1' }) return rawDigits
        val pad = (4 - bits.length % 4) % 4
        val padded = "0".repeat(pad) + bits
        val hexChars = "0123456789ABCDEF"
        val hex = StringBuilder(padded.length / 4)
        var idx = 0
        while (idx < padded.length) {
            val nibble =
                ((padded[idx] - '0') shl 3) or
                    ((padded[idx + 1] - '0') shl 2) or
                    ((padded[idx + 2] - '0') shl 1) or
                    (padded[idx + 3] - '0')
            hex.append(hexChars[nibble])
            idx += 4
        }
        return "0x${hex.toString().trimStart('0').ifEmpty { "0" }}"
    }

    open fun emitIntLiteral(digits: String, suffix: String): String {
        val parsed128 = parseUnsigned128LiteralDigits(digits)
        val expected = emitter.currentExpectedNumericKind
        if (suffix == "u128" || (suffix.isEmpty() && expected == NumericKind.U128)) {
            return if (parsed128 != null) formatU128ConstructorCall(parsed128.high, parsed128.low) else "U128()"
        }
        if (suffix == "i128" || (suffix.isEmpty() && expected == NumericKind.I128)) {
            return if (parsed128 != null) formatI128ConstructorCall(parsed128.high, parsed128.low) else "I128()"
        }
        if (suffix.isEmpty() && parsed128?.exceeds64BitUnsigned == true) {
            return formatU128ConstructorCall(parsed128.high, parsed128.low)
        }
        val clean = digits.replace("_", "")
        val low64 = if (parsed128 != null && parsed128.high == 0uL) parsed128.low else null
        val ofC = expected?.cNumber
        if (ofC != null && (suffix.isEmpty() || suffix == ofC.rustKindOn(emitter.activeCfgProfile).name.lowercase())) return cNumberLiteral(ofC, clean, low64)
        val nonDecAtom =
            when {
                low64 != null && low64 >= 0x8000000000000000uL -> "${clean}uL"
                low64 != null && low64 >= 0x80000000uL -> "${clean}L"
                else -> clean
            }
        if (suffix.isEmpty()) {
            if (expected != null) {
                renderIntAsFloatKind(clean, nonDecAtom, expected)?.let { return it }
            }
            return when (expected) {
                NumericKind.U8 -> "${clean}u.toUByte()"
                NumericKind.U16 -> "${clean}u.toUShort()"
                NumericKind.U32 -> if (low64 != null && low64 > 0xFFFFFFFFuL) "${clean}uL.toUInt()" else "${clean}u"
                NumericKind.U64 -> "${clean}uL"
                NumericKind.I8 -> if (low64 != null && low64 > 0x7FuL) "$clean.toByte()" else clean
                NumericKind.I16 -> if (low64 != null && low64 > 0x7FFFuL) "$clean.toShort()" else clean
                NumericKind.I32 ->
                    when {
                        low64 != null && low64 > 0xFFFFFFFFuL -> "${clean}L.toInt()"
                        low64 != null && low64 >= 0x80000000uL -> "$clean.toInt()"
                        else -> clean
                    }
                NumericKind.I64 -> if (low64 != null && low64 >= 0x8000000000000000uL) "${clean}uL.toLong()" else "${clean}L"
                NumericKind.USIZE -> usizeLiteral(clean, low64)
                NumericKind.ISIZE -> isizeLiteral(clean, low64)
                else -> if (low64 != null && low64 >= 0x8000000000000000uL) "${clean}uL" else clean
            }
        }
        return when (suffix) {
            "u8" -> "${clean}u.toUByte()"
            "u16" -> "${clean}u.toUShort()"
            "u32" -> "${clean}u"
            "usize" ->
                when {
                    expected == NumericKind.U64 -> "${clean}uL"
                    expected == NumericKind.U32 -> if (low64 != null && low64 > 0xFFFFFFFFuL) "${clean}uL.toUInt()" else "${clean}u"
                    expected == NumericKind.I64 -> if (low64 != null && low64 >= 0x8000000000000000uL) "${clean}uL.toLong()" else "${clean}L"
                    else -> usizeLiteral(clean, low64)
                }
            "u64" -> "${clean}uL"
            "i8" -> if (low64 != null && low64 in 0x80uL..0xFFuL) "$clean.toByte()" else clean
            "i16" -> if (low64 != null && low64 in 0x8000uL..0xFFFFuL) "$clean.toShort()" else clean
            "i32" -> if (low64 != null && low64 in 0x80000000uL..0xFFFFFFFFuL) "$clean.toInt()" else clean
            "isize" ->
                when {
                    expected == NumericKind.I64 -> if (low64 != null && low64 >= 0x8000000000000000uL) "${clean}uL.toLong()" else "${clean}L"
                    expected == NumericKind.U64 -> "${clean}uL"
                    expected == NumericKind.U32 -> if (low64 != null && low64 > 0xFFFFFFFFuL) "${clean}uL.toUInt()" else "${clean}u"
                    else -> isizeLiteral(clean, low64)
                }
            "i64" -> if (low64 != null && low64 >= 0x8000000000000000uL) "${clean}uL.toLong()" else "${clean}L"
            "f16" -> renderIntAsFloatKind(clean, nonDecAtom, NumericKind.F16)!!
            "f32" -> renderIntAsFloatKind(clean, nonDecAtom, NumericKind.F32)!!
            "f64" -> renderIntAsFloatKind(clean, nonDecAtom, NumericKind.F64)!!
            "f128" -> renderIntAsFloatKind(clean, nonDecAtom, NumericKind.F128)!!
            else -> clean
        }
    }

    private fun usizeLiteral(digits: String, value: ULong?): String =
        if (value != null && value > UInt.MAX_VALUE) "${digits}uL.toUsize()" else "${digits}u.toUsize()"

    private fun isizeLiteral(digits: String, value: ULong?): String =
        when {
            value != null && value > Long.MAX_VALUE.toULong() -> "${digits}uL.toIsize()"
            value != null && value > Int.MAX_VALUE.toUInt() -> "${digits}L.toIsize()"
            else -> "$digits.toIsize()"
        }

    open fun emitFloatLiteral(digits: String, suffix: String): String {
        val clean = digits.replace("_", "")
        val normalized = if (clean.endsWith('.')) "${clean}0" else clean
        val expected = emitter.currentExpectedNumericKind
        return when {
            suffix == "f16" || (suffix.isEmpty() && expected == NumericKind.F16) -> "F16.fromFloat(${normalized}f)"
            suffix == "f128" || (suffix.isEmpty() && expected == NumericKind.F128) -> "F128.fromDouble($normalized)"
            suffix == "f32" || (suffix.isEmpty() && expected == NumericKind.F32) -> "${normalized}f"
            expected?.cNumber?.isFloat == true -> "$normalized${NUMERIC_SUFFIX_BY_KIND.getValue(expected)}"
            else -> normalized
        }
    }

    open fun emitCharLiteral(codePoint: Int): String {
        if (emitter.headerContext.scalarChar) {
            emitter.usesRustChar = true
            return "RustChar(0x${codePoint.toString(16)}u)"
        }
        if (codePoint > 0xFFFF) return "0x${codePoint.toString(16)}"
        return formatBmpKotlinCharLiteral(codePoint.toChar())
    }

    companion object {
        val DEFAULT_RULES: List<RustLiteralEmissionRule> =
            listOf(
                StrAndCStrLiteralEmissionRule,
                ByteStrAndByteLiteralEmissionRule,
                IntLiteralEmissionRule,
                FloatLiteralEmissionRule,
                ScalarAndVerbatimLiteralEmissionRule,
            )

        private fun renderIntAsFloatKind(
            clean: String,
            nonDecAtom: String,
            kind: NumericKind,
        ): String? {
            val isDec = clean.all { it.isDigit() }
            return when (kind) {
                NumericKind.F16 -> if (isDec) "F16.fromFloat($clean.0f)" else "F16.fromDouble(($nonDecAtom).toDouble())"
                NumericKind.F32 -> if (isDec) "$clean.0f" else "($nonDecAtom).toFloat()"
                NumericKind.F64 -> if (isDec) "$clean.0" else "($nonDecAtom).toDouble()"
                NumericKind.F128 -> if (isDec) "F128.fromDouble($clean.0)" else "F128.fromDouble(($nonDecAtom).toDouble())"
                else -> null
            }
        }
    }
}

internal fun KotlinJ2KEmitter.renderLit(lit: Lit): String = literalEmitter.emitLiteral(lit)

internal fun KotlinJ2KEmitter.binaryDigitsToHexLiteral(rawDigits: String): String =
    literalEmitter.binaryDigitsToHexLiteral(rawDigits)

internal fun KotlinJ2KEmitter.renderIntLiteral(digits: String, suffix: String): String =
    literalEmitter.emitIntLiteral(digits, suffix)

internal fun KotlinJ2KEmitter.renderFloatLiteral(digits: String, suffix: String): String =
    literalEmitter.emitFloatLiteral(digits, suffix)

internal fun formatBmpKotlinCharLiteral(
    ch: Char,
    useUnicodeEscapeForNonAscii: Boolean = true,
): String =
    when (ch) {
        '\'' -> "'\\''"
        '\\' -> "'\\\\'"
        '\n' -> "'\\n'"
        '\r' -> "'\\r'"
        '\t' -> "'\\t'"
        '\b' -> if (useUnicodeEscapeForNonAscii) "'\\b'" else "'$ch'"
        else ->
            if (!useUnicodeEscapeForNonAscii || ch.code in 32..126) {
                "'$ch'"
            } else {
                "'\\u${ch.code.toString(16).padStart(4, '0')}'"
            }
    }

internal fun KotlinJ2KEmitter.renderKotlinCharLiteral(codePoint: Int): String =
    literalEmitter.emitCharLiteral(codePoint)

internal fun KotlinJ2KEmitter.extractFnParamNumericKinds(
    item: Item.Fn,
    selfTypeName: String?,
): Pair<String, List<NumericKind?>>? =
    extractSigParamNumericKinds(item.sig, selfTypeName)

internal fun KotlinJ2KEmitter.extractSigParamNumericKinds(
    sig: Signature,
    selfTypeName: String?,
): Pair<String, List<NumericKind?>>? {
    val inputs = sig.inputs.toList()
    if (inputs.any { it is FnArg.Receiver } || sig.generics.params.any { it is GenericParam.ConstParam }) {
        return null
    }
    val fnTypeParams = collectGenericTypeParamNames(sig.generics)
    val prevTypeParams = activeTypeParamNames
    activeTypeParamNames = activeTypeParamNames + fnTypeParams
    val kinds =
        try {
            inputs.map { arg ->
                val typed = arg as? FnArg.Typed ?: return null
                val unwrappedTy = unwrapSynType(typed.patType.ty)
                if (unwrappedTy is SynType.FnPtr ||
                    (!headerContext.rawAbiMode && unwrappedTy is SynType.Ptr) ||
                    extractOptionBareFn(unwrappedTy) != null
                ) {
                    null
                } else {
                    val renderedType = renderType(typed.patType.ty, selfTypeName)
                    if (renderedType in fnTypeParams) null else resolveNumericKind(renderedType)
                }
            }
        } finally {
            activeTypeParamNames = prevTypeParams
        }
    return rustFunctionIdentToKotlin(sig.ident.toString()) to kinds
}

internal fun KotlinJ2KEmitter.renderCalleeExpr(funcExpr: Expr, indent: String, selfTypeName: String?): String {
    if (funcExpr is Expr.Path && funcExpr.qself == null) {
        return renderPathAsExpression(funcExpr.path, selfTypeName, asCallee = true)
    }
    return renderExpr(funcExpr, indent, selfTypeName)
}

private fun KotlinJ2KEmitter.qualifyShadowedEnclosingEnumExprPath(
    path: Path,
    selfTypeName: String?,
    rendered: String,
    isQSelf: Boolean,
): String {
    if (isQSelf || path.leadingColon != null || activeEnclosingEnumVariantNames.isEmpty()) return rendered
    val firstRaw = path.firstCleanIdent() ?: return rendered
    if (firstRaw in setOf("Self", "crate", "self", "super")) return rendered
    val firstKt = rustTypeIdentToKotlin(firstRaw)
    if (firstKt !in activeEnclosingEnumVariantNames ||
        firstKt == selfTypeName?.headKotlinTypePath() ||
        firstKt in activeTypeParamNames ||
        !rendered.startsWith("$firstKt.")
    ) {
        return rendered
    }
    val outerPkg =
        importedSimpleNameToPkg[firstKt]
            ?: headerContext.packageName?.takeIf {
                it.isNotEmpty() &&
                    (firstKt in inspector.declaredTypeNames || firstKt in headerContext.moduleDeclaredTypeNames)
            }
            ?: resolveBestSubpackageForSymbol(firstKt)?.let { sub ->
                currentNamespacePrefix()?.let { ns -> if (sub.isEmpty()) ns else "$ns.$sub" }
            }
    return if (!outerPkg.isNullOrEmpty()) "$outerPkg.$rendered" else rendered
}

/** `u64::from` named as a value: the conversion of the integer that it is given. */
private fun KotlinJ2KEmitter.renderIntegerConversion(function: Expr.Path): String? {
    if (function.qself != null || function.path.segments.size < 2 || function.path.lastCleanIdent() != "from") return null
    val (from, to) = expressionTypes?.integerConversionOf(function) ?: return null
    val source = rustPrimitivePathNameToKind(from) ?: return null
    val target = rustPrimitivePathNameToKind(to) ?: return null
    val type = numericKindToPureTypeName(source)
    return "{ value: $type -> ${if (source == target) "value" else convertNumericReceiver("value", numericKindToPureTypeName(target), source)} }"
}

internal fun KotlinJ2KEmitter.renderExprPath(exprPath: Expr.Path, selfTypeName: String?): String {
    if (exprPath.qself == null && exprPath.path.segments.size == 1) {
        val rawSingle = exprPath.path.firstCleanIdent()
        if (rawSingle != null) {
            val localKt = scopeBuilder.resolveLocalKotlinName(rawSingle) ?: rustValueIdentToKotlin(rawSingle)
            currentStackMutRefLocals[localKt]?.let { storage ->
                return "$storage.read()"
            }
            if (localKt in currentBoxedResultLocals) {
                return "$localKt[0]"
            }
        }
    }
    renderIntegerConversion(exprPath)?.let { return it }
    val rendered =
        qualifyShadowedEnclosingEnumExprPath(
            path = exprPath.path,
            selfTypeName = selfTypeName,
            rendered = ExprPathResolutionEmitter(this, selfTypeName).renderExprPath(exprPath),
            isQSelf = exprPath.qself != null,
        )
    if ('.' in rendered) {
        registerCompanionExtensionImportIfNeeded(rendered)
    }
    return rendered
}

internal fun KotlinJ2KEmitter.renderPathAsExpression(
    path: Path,
    selfTypeName: String?,
    asCallee: Boolean = true,
): String =
    qualifyShadowedEnclosingEnumExprPath(
        path = path,
        selfTypeName = selfTypeName,
        rendered = ExprPathResolutionEmitter(this, selfTypeName).renderPath(path, asCallee),
        isQSelf = false,
    )

internal fun KotlinJ2KEmitter.isKotlinFloatShadowed(): Boolean =
    "Float" in inspector.declaredTypeNames ||
        "Float" in importedSimpleNameToPkg ||
        "Float" in headerContext.crateSymbolSubpackages ||
        resolveBestSubpackageForSymbol("Float") != null

internal fun KotlinJ2KEmitter.kotlinF32TypeName(): String =
    if (isKotlinFloatShadowed()) "kotlin.Float" else "Float"

internal fun isScreamingSnakeName(raw: String): Boolean {
    val clean = raw.removePrefix("r#")
    return clean.length >= 2 &&
        clean.any { it.isUpperCase() } &&
        clean.all { it.isUpperCase() || it.isDigit() || it == '_' }
}

internal fun KotlinJ2KEmitter.isScreamingSnakeIdent(raw: String): Boolean = isScreamingSnakeName(raw)

internal fun KotlinJ2KEmitter.resolveImportedUppercaseTypeBinding(rawIdent: String): String? {
    val clean = rawIdent.removePrefix("r#")
    val binding = scopeBuilder.resolveModuleBinding(clean) ?: return null
    return if (!binding.isModuleImport && binding.kotlinName.firstOrNull()?.isUpperCase() == true) {
        binding.kotlinName
    } else {
        null
    }
}

internal fun KotlinJ2KEmitter.renderMemberName(member: Member): String =
    when (member) {
        is Member.Named -> rustFieldIdentToKotlin(member.ident.toString())
        is Member.Unnamed -> "field${member.index.index}"
    }

/**
 * Resolves Rust value-position and callee-position [Expr.Path] / [Path] AST nodes into Kotlin
 * expressions, unifying `<QSelf as Trait>::item`, primitive associated constants, cross-module
 * paths, enum variants, witness calls, and value-position callable references.
 */
private class ExprPathResolutionEmitter(
    private val emitter: KotlinJ2KEmitter,
    private val selfTypeName: String?,
) {
    private val inspector get() = emitter.inspector
    private val headerContext get() = emitter.headerContext
    private val scopeBuilder get() = emitter.scopeBuilder
    private val selfBase: String? = selfTypeName?.headKotlinTypePath()
    private val selfSimpleBase: String? = selfTypeName?.simpleKotlinTypeName()

    private fun selfBaseOrTypeIdent(raw: String, stripOwnerQualification: Boolean = false): String =
        if (raw.removePrefix("r#") == "Self") {
            if (stripOwnerQualification) selfSimpleBase.orEmpty() else selfBase.orEmpty()
        } else {
            rustTypeIdentToKotlin(raw)
        }

    private fun renderAngleTypeArgs(
        arguments: PathArguments,
        rawIdent: String = "a",
        requireLowercaseIdent: Boolean = true,
    ): String {
        val angle = arguments as? PathArguments.AngleBracketed ?: return ""
        if (requireLowercaseIdent && rawIdent.firstOrNull()?.isUpperCase() == true) return ""
        val rendered = angle.args.toList().mapNotNull { emitter.renderGenericArgument(it, selfTypeName) }
        return if (rendered.isNotEmpty()) rendered.joinToString(", ", prefix = "<", postfix = ">") else ""
    }

    private fun resolveTypeParamWitnessExpr(typeParamName: String): String? {
        if (selfTypeName == typeParamName || emitter.currentTypedLocals["this"] == typeParamName) {
            return "this"
        }
        return emitter.currentTypedLocals.entries
            .firstOrNull { (k, v) -> v == typeParamName && k !in emitter.currentNullableLocals && k != "_" && k != "this" }
            ?.key
    }

    private fun renderBlanketTraitConstCall(
        spec: BlanketTraitConstSpec,
        targetArgSyn: SynType,
    ): String {
        val (synSig, synBlock) = emitter.syntheticBlanketImplConstFn(spec)
        val explicitTypeArgs = listOf(targetArgSyn)
        val baseTypeKt = emitter.renderType(targetArgSyn, selfTypeName)
        val liftedAssocs =
            emitter
                .liftDefaultlessAssocTypesFromBounds(
                    combinedParams = synSig.generics.params.toList(),
                    ownerWhere = null,
                    fnWhere = synSig.generics.whereClause,
                ).mapNotNull { it.substringBefore(':').trim().takeIf(String::isNotEmpty) }
        val assocArgs =
            if (liftedAssocs.isEmpty()) {
                emptyList()
            } else if (liftedAssocs.all { it in emitter.activeTypeParamNames }) {
                liftedAssocs
            } else {
                liftedAssocs
                    .mapNotNull { assoc ->
                        if (assoc in emitter.activeTypeParamNames) {
                            assoc
                        } else {
                            emitter.resolveOwnerAssocTypeForLifting(baseTypeKt, assoc, selfTypeName)
                        }
                    }.takeIf { it.size == liftedAssocs.size }
                    .orEmpty()
            }
        val typeArgsSuffix =
            when {
                assocArgs.isNotEmpty() -> "<${(assocArgs + baseTypeKt).joinToString(", ")}>"
                liftedAssocs.isEmpty() -> "<$baseTypeKt>"
                else -> "<$baseTypeKt>"
            }
        val layoutArgs =
            CoreIntrinsicLowering.resolveCalleeTypeLayoutArgs(
                calleeSig = synSig,
                calleeBlock = synBlock,
                explicitTypes = explicitTypeArgs,
                callArgsList = emptyList(),
                selfTypeName = selfTypeName,
                emitter = emitter,
            )
        val witnessArgs =
            emitter.resolveForwardedWitnessArgsForSignature(
                calleeSig = synSig,
                calleeBlock = synBlock,
                explicitTypeArgs = explicitTypeArgs,
                renderedExistingArgs = emptyList(),
                selfTypeName = selfTypeName,
            )
        val allArgs = (layoutArgs + witnessArgs).joinToString(", ")
        val crossSubpkg = spec.sourceSubpkg
        val calleeSym =
            if (crossSubpkg != null) {
                emitter.currentNamespacePrefix()?.let { ns ->
                    val pkg = if (crossSubpkg.isEmpty()) ns else "$ns.$crossSubpkg"
                    emitter.bindOrQualifyResolvedCrossSymbol("$pkg.${spec.helperFnName}")
                } ?: spec.helperFnName
            } else {
                spec.helperFnName
            }
        return "$calleeSym$typeArgsSuffix($allArgs)"
    }

    private fun tryRenderTypeParamWitnessAssocConst(ownerKt: String, tailSeg: PathSegment): String? {
        if (tailSeg.arguments !is PathArguments.None) return null
        val constRaw = tailSeg.ident.toString().removePrefix("r#")
        if (!emitter.isScreamingSnakeIdent(constRaw) || constRaw in SIZED_TYPE_PROPERTY_NAMES) return null
        if (ownerKt !in emitter.activeTypeParamNames) return null
        emitter.currentTypeParamWitnessCalls[ownerKt to constRaw]?.let { return it }
        if (emitter.findBlanketTraitConstSpec(traitNameOrNull = null, constRaw = constRaw) != null) return null
        return resolveTypeParamWitnessExpr(ownerKt)?.let { "$it.${rustConstIdentToKotlin(constRaw)}" }
    }

    /** Whether [name], which reads as a type, is a function that the body around it declares: `fn ChaCha20_ctr32_neon`. */
    private fun isCapitalForeignFunction(name: String): Boolean =
        name.first().isUpperCase() &&
            emitter.activeLocalBlockItems.any { item ->
                item is Item.ForeignMod && item.items.any { it is ForeignItem.Fn && it.sig.cleanFnName() == name }
            }

    fun renderExprPath(exprPath: Expr.Path): String {
        emitter.implementedFunction(exprPath)?.let { return "::${emitter.bindOrQualifyResolvedCrossSymbol(it)}" }
        exprPath.path
            .singleSegment()
            ?.cleanIdent()
            ?.takeIf(::isCapitalForeignFunction)
            ?.let { return "::${rustFunctionIdentToKotlin(it)}" }
        val qself = exprPath.qself ?: return renderPath(exprPath.path, asCallee = false)
        val path = exprPath.path
        val allSegs = path.segments.toList()
        val lastConst = path.lastCleanIdent()
        if (lastConst != null && lastConst in SIZED_TYPE_PROPERTY_NAMES) {
            val traitSegName =
                if (qself.position > 0) allSegs.getOrNull(qself.position - 1)?.cleanIdent() else null
            val qselfInner = unwrapSynType(qself.ty)
            val qselfSingleKt =
                (qselfInner as? SynType.Path)
                    ?.takeIf { it.qself == null && it.path.segments.size == 1 }
                    ?.path
                    ?.firstKotlinTypeName()
            val isSizedTraitOrTypeParam =
                traitSegName == "SizedTypeProperties" ||
                    (qselfSingleKt != null && qselfSingleKt in emitter.activeTypeParamNames) ||
                    ((qself.position == 0 || traitSegName == null) && lastConst in SIZED_DIRECT_OWNER_CONSTS)
            if (isSizedTraitOrTypeParam) {
                emitter.renderSizedTypePropertyConst(qself.ty, lastConst, selfTypeName)?.let { return it }
            }
        }
        val baseTy = emitter.renderType(qself.ty, selfTypeName)
        if (lastConst != null) {
            emitter.currentTypeParamWitnessCalls[baseTy to lastConst]?.let { return it }
            val ktConst = rustConstIdentToKotlin(lastConst)
            if (emitter.hasEncodeCrateInScope() && ktConst in setOf("ENCODING", "ENCODING_REF", "ENCODING_RETURN", "ENCODING_ARGUMENT", "ENCODINGS")) {
                val uq = unwrapSynType(qself.ty)
                val innerAssocSeg = if (allSegs.size >= qself.position + 2) allSegs[allSegs.size - 2].cleanIdent() else null
                val hasInnerAssocSeg = innerAssocSeg in setOf("__Inner", "Inner")
                val shouldDelegateEncode =
                    uq is SynType.Ptr ||
                        uq is SynType.Reference ||
                        uq is SynType.Tuple ||
                        uq is SynType.Array ||
                        emitter.isFnPtrSamEncodeType(uq) ||
                        ktConst in setOf("ENCODING_RETURN", "ENCODING_ARGUMENT", "ENCODINGS") ||
                        hasInnerAssocSeg ||
                        (uq is SynType.Path && uq.qself != null && uq.path.lastCleanIdent() in setOf("__Inner", "Inner")) ||
                        (
                            uq is SynType.Path &&
                                uq.qself == null &&
                                uq.path.lastCleanIdent() in
                                setOf("AtomicPtr", "Option", "ManuallyDrop", "UnsafeCell", "Cell", "MaybeUninit", "Wrapping")
                        )
                if (shouldDelegateEncode) {
                    if (hasInnerAssocSeg && uq is SynType.Path && uq.qself == null && uq.path.lastCleanIdent() == "bool") {
                        emitter.registerEncodeConstImport("Bool", "ENCODING")
                        return "Bool.ENCODING"
                    }
                    return emitter.renderEncodeAssociatedConstExpr(qself.ty, baseTy.headKotlinTypePath(), ktConst, selfTypeName)
                }
            }
        }
        val unwrappedPtrQSelf = unwrapSynType(qself.ty) as? SynType.Ptr
        if (unwrappedPtrQSelf != null && lastConst != null && emitter.isScreamingSnakeIdent(lastConst)) {
            val delegatedConst = emitter.headerContext.cratePointerTraitConstDelegations[rustConstIdentToKotlin(lastConst)]
            if (delegatedConst != null) {
                val elemType = emitter.renderType(unwrappedPtrQSelf.elem, selfTypeName).headKotlinTypePath()
                if (elemType.isNotEmpty()) {
                    emitter.registerCompanionExtensionImportIfNeeded("$elemType.$delegatedConst")
                    return "$elemType.$delegatedConst"
                }
            }
        }
        if (lastConst != null && lastConst !in SIZED_TYPE_PROPERTY_NAMES && emitter.isScreamingSnakeIdent(lastConst)) {
            val traitHint = if (qself.position > 0) allSegs.getOrNull(qself.position - 1)?.cleanIdent() else null
            emitter.findBlanketTraitConstSpec(traitHint, lastConst)?.let { spec ->
                return renderBlanketTraitConstCall(spec, qself.ty)
            }
        }
        if (qself.position > 0 && qself.position < allSegs.size) {
            val traitSegs = allSegs.take(qself.position)
            val remSegs = allSegs.drop(qself.position)
            if (traitSegs.isNotEmpty() && remSegs.size == 1 && !emitter.isScreamingSnakeIdent(remSegs[0].cleanIdent())) {
                val traitKt = rustTypeIdentToKotlin(traitSegs.last().ident.toString())
                val resolvedMethodFamily = resolveMethodFamilyQSelfDisambigName(qself.ty)
                val selfDesc = resolvedMethodFamily ?: emitter.describeSynTypeForDisambiguation(qself.ty)
                val fnKt = rustFunctionIdentToKotlin(remSegs[0].ident.toString())
                val isSameFileStandalone = (traitKt to selfDesc) in emitter.standaloneTraitImplKeys
                val crossSubpkg = emitter.headerContext.crateStandaloneTraitImplSubpackages[traitKt to selfDesc]
                val blanketCrossSubpkg =
                    if (crossSubpkg == null) {
                        emitter.headerContext.crateStandaloneTraitImplSubpackages[traitKt to "T"]
                    } else {
                        null
                    }
                val matchedSelfDesc =
                    when {
                        crossSubpkg != null -> selfDesc
                        blanketCrossSubpkg != null -> "T"
                        else -> selfDesc
                    }
                val effectiveCrossSubpkg = crossSubpkg ?: blanketCrossSubpkg
                if (isSameFileStandalone || effectiveCrossSubpkg != null) {
                    val isReceiverMethod =
                        Triple(traitKt, matchedSelfDesc, fnKt) in emitter.headerContext.crateStandaloneTraitImplReceiverMethods
                    if (!isReceiverMethod) {
                        val synthSegments =
                            PathSegmentList().apply {
                                traitSegs.forEach { push(it) { PathSep.default() } }
                            }
                        val synthTraitPath = Path(leadingColon = path.leadingColon, segments = synthSegments)
                        val fnName =
                            if (resolvedMethodFamily == null && matchedSelfDesc == selfDesc) {
                                emitter.disambiguateReceiverlessTraitImplFnName(synthTraitPath, fnKt, qself.ty)
                            } else {
                                "${traitKt.replaceFirstChar { it.lowercase() }}${fnKt.replaceFirstChar { it.uppercase() }}$matchedSelfDesc"
                            }
                        if (!isSameFileStandalone && effectiveCrossSubpkg != null) {
                            val nsPrefix = emitter.currentNamespacePrefix()
                            if (nsPrefix != null) {
                                val targetPkg = if (effectiveCrossSubpkg.isEmpty()) nsPrefix else "$nsPrefix.$effectiveCrossSubpkg"
                                return emitter.bindOrQualifyResolvedCrossSymbol("$targetPkg.$fnName")
                            }
                        }
                        return fnName
                    }
                }
            }
        }
        val qselfTypePath = qself.ty as? SynType.Path
        val qselfSegs = if (qselfTypePath != null && qselfTypePath.qself == null) qselfTypePath.path.cleanIdentStrings() else emptyList()
        val qselfPrim =
            when {
                qselfSegs.size == 1 && qselfSegs[0] in PRIMITIVE_TYPE_NAMES -> qselfSegs[0]
                qselfSegs.size == 3 &&
                    (qselfSegs[0] == "core" || qselfSegs[0] == "std") &&
                    qselfSegs[1] == "primitive" &&
                    qselfSegs[2] in PRIMITIVE_TYPE_NAMES -> qselfSegs[2]
                else -> null
            }
        val tailRawSegs = allSegs.drop(qself.position)
        if (qselfPrim != null && qself.position == 0 && tailRawSegs.size == 1) {
            val seg = tailRawSegs[0]
            renderPrimitiveAssociatedConst(
                rawSegNames = listOf(qselfPrim, seg.ident.toString().removePrefix("r#")),
                hasTrailingArgs = seg.arguments !is PathArguments.None,
            )?.let { return it }
        }
        val receiverBase = baseTy.headKotlinTypePath()
        if (tailRawSegs.size >= 2) {
            val assocSeg = tailRawSegs[tailRawSegs.lastIndex - 1]
            val assocKt = rustTypeIdentToKotlin(assocSeg.cleanIdent())
            val memberSeg = tailRawSegs.last()
            val memberRaw = memberSeg.cleanIdent()
            emitter.currentTypeParamWitnessCalls[assocKt to memberRaw]?.let { return it }
            if (assocKt in emitter.activeTypeParamNames) {
                tryRenderTypeParamWitnessAssocConst(assocKt, memberSeg)?.let { return it }
            }
        }
        if (tailRawSegs.size == 1) {
            tryRenderTypeParamWitnessAssocConst(receiverBase, tailRawSegs[0])?.let { return it }
        }
        val tailSegs = tailRawSegs.map { seg -> renderSegment(seg.ident.toString(), seg.arguments, isLast = true) }
        return (listOf(receiverBase) + tailSegs).joinToString(".")
    }

    fun renderPath(path: Path, asCallee: Boolean): String {
        val rawSegments = path.segments.toList()
        if (rawSegments.isEmpty()) return "Unit"

        val rawSegNames = rawSegments.map { it.ident.toString().removePrefix("r#") }
        if (rawSegments.size >= 2 && rawSegments.dropLast(1).all { it.arguments is PathArguments.None }) {
            emitter.resolveRustOwnedStringType(rawSegNames.dropLast(1))?.let { owner ->
                val type = emitter.bindOrQualifyResolvedCrossSymbol(owner)
                val method = rustFunctionIdentToKotlin(rawSegNames.last())
                val typeArgs = renderAngleTypeArgs(rawSegments.last().arguments, requireLowercaseIdent = false)
                return if (asCallee) "$type.$method$typeArgs" else "$type::$method"
            }
        }
        if (emitter.inTraitDefaultMethodBody &&
            rawSegments.size == 2 &&
            rawSegNames[0] == "Self" &&
            rawSegNames[1] in emitter.currentTraitMethodRawNames
        ) {
            val ktMethod = rustFunctionIdentToKotlin(rawSegNames[1])
            val methodTypeArgs = renderAngleTypeArgs(rawSegments[1].arguments, requireLowercaseIdent = false)
            return if (asCallee) "this.$ktMethod$methodTypeArgs" else "this::$ktMethod"
        }
        if (asCallee && rawSegments.size == 2 && emitter.currentStandaloneImplReceiverlessFnTargets.isNotEmpty() && rawSegNames[0] == "Self") {
            emitter.currentStandaloneImplReceiverlessFnTargets[rawSegNames[1]]?.let { target ->
                val methodTypeArgs = renderAngleTypeArgs(rawSegments[1].arguments, requireLowercaseIdent = false)
                return "$target$methodTypeArgs"
            }
        }
        if (!asCallee && rawSegments.size >= 2) {
            val constIdent = rawSegNames.last()
            if (constIdent in SIZED_TYPE_PROPERTY_NAMES) {
                val headKt = rustTypeIdentToKotlin(rawSegNames[0])
                val isSizedOwner =
                    headKt in emitter.activeTypeParamNames ||
                        (rawSegNames[0] == "Self" && selfTypeName?.trim() in emitter.activeTypeParamNames) ||
                        (
                            rawSegments.size == 2 &&
                                constIdent in SIZED_DIRECT_OWNER_CONSTS &&
                                constIdent !in inspector.declaredConstNames &&
                                headKt !in inspector.unitStructNames &&
                                (rawSegNames[0] == "Self" || headKt in inspector.declaredTypeNames || !emitter.isScreamingSnakeIdent(rawSegNames[0]))
                        )
                if (isSizedOwner) {
                    val ownerSegIdent = if (rawSegments.size == 2) rawSegments[0].ident else rawSegments[rawSegments.lastIndex - 1].ident
                    emitter.renderSizedTypePropertyConst(SynType.Path(null, Path.from(ownerSegIdent)), constIdent, selfTypeName)?.let { return it }
                }
            }
        }
        renderPrimitiveAssociatedConst(
            rawSegNames = rawSegNames,
            hasTrailingArgs = rawSegments.last().arguments !is PathArguments.None,
        )?.let { return it }
        if (rawSegNames.size == 2 && rawSegments[0].arguments is PathArguments.None) {
            tryRenderTypeParamWitnessAssocConst(rustTypeIdentToKotlin(rawSegNames[0]), rawSegments[1])?.let { return it }
        }
        if (rawSegNames.size >= 3 && rawSegments.last().arguments is PathArguments.None) {
            val headKt = rustTypeIdentToKotlin(rawSegNames[0])
            val assocKt = rustTypeIdentToKotlin(rawSegNames[rawSegments.lastIndex - 1])
            if (headKt in emitter.activeTypeParamNames || assocKt in emitter.activeTypeParamNames) {
                tryRenderTypeParamWitnessAssocConst(assocKt, rawSegments.last())?.let { return it }
            }
        }
        val stdlibFfiDropCount = computeStdlibFfiDropCount(rawSegNames)
        val effectiveRawSegments = if (stdlibFfiDropCount > 0) rawSegments.drop(stdlibFfiDropCount) else rawSegments
        if (rawSegments.size == 2 &&
            rawSegments[0].arguments is PathArguments.None &&
            rawSegments[1].arguments is PathArguments.None
        ) {
            inspector.collidingInlineForeignFnRenames[rawSegNames[0] to rawSegNames[1]]?.let { collidedRename ->
                return if (asCallee) collidedRename else "::$collidedRename"
            }
        }

        val filtered =
            effectiveRawSegments.filterIndexed { idx, seg ->
                val id = seg.ident.toString()
                val cleanId = id.removePrefix("r#")
                val idKtType = rustTypeIdentToKotlin(cleanId)
                val isNavOrLocalMod =
                    cleanId in IGNORED_PATH_PREFIXES ||
                        cleanId in STDLIB_CRATE_ROOTS ||
                        cleanId in STDLIB_PRELUDE_REEXPORT_MODULES ||
                        cleanId in inspector.localInlineModuleNames ||
                        cleanId in headerContext.selfCrateAliases
                idx == effectiveRawSegments.lastIndex ||
                    id.first().isUpperCase() ||
                    id in PRIMITIVE_TYPE_NAMES ||
                    (scopeBuilder.isImportedModuleInScope(id) && !emitter.isSuppressedStdlibModuleAlias(id)) ||
                    emitter.resolveImportedUppercaseTypeBinding(id) != null ||
                    idKtType in inspector.declaredTypeNames ||
                    emitter.scopedAbiKeysForRenderedType(idKtType).any { it in headerContext.crateSymbolSubpackages } ||
                    (!isNavOrLocalMod && !emitter.isSuppressedStdlibModuleAlias(id) && cleanId !in STDLIB_UNIMPORTED_SUBMODULES)
            }
        if (filtered.isEmpty()) {
            val only = rawSegments.last().ident.toString()
            val cleanOnly = only.removePrefix("r#")
            return when (only) {
                "self" -> scopeBuilder.resolveLocalKotlinName("self") ?: "this"
                "Self" -> selfBase ?: "Self"
                else ->
                    emitter.activeGuardBindingSubstitutions[cleanOnly]
                        ?: scopeBuilder.resolveLocalKotlinName(cleanOnly)
                        ?: rustValueIdentToKotlin(only)
            }
        }
        if (!emitter.hasDeclaredOptionEnum() && !inspector.hasLocalNoneVariant) {
            val isPlainNone = filtered.size == 1 && filtered[0].ident.toString() == "None"
            val isQualifiedOptionNone = filtered.size == 2 && filtered[0].ident.toString() == "Option" && filtered[1].ident.toString() == "None"
            if (isPlainNone || isQualifiedOptionNone) {
                val explicitInner =
                    if (isQualifiedOptionNone) {
                        val angle = filtered[0].arguments as? PathArguments.AngleBracketed
                        val tfTy =
                            angle
                                ?.args
                                ?.toList()
                                ?.filterIsInstance<GenericArgument.TypeArg>()
                                ?.singleOrNull()
                                ?.type
                        tfTy?.let { emitter.renderType(it, selfTypeName).trim() }?.takeIf { it.isNotEmpty() && it != "_" }
                    } else {
                        null
                    }
                val expectedPayload =
                    explicitInner?.takeIf { emitter.requiresTaggedOptionForInnerType(it) }
                        ?: taggedOptionPayloadType(emitter.currentExpectedParseTargetType)
                return if (expectedPayload != null) {
                    val typeArg = if (isUsableExplicitResultTypeArg(expectedPayload)) "<$expectedPayload>" else ""
                    "${emitter.sourceOptionName()}.None$typeArg()"
                } else {
                    "null"
                }
            }
        }
        if (filtered.size == 1 && filtered[0].ident.toString() == "PhantomData" && "PhantomData" !in inspector.declaredTypeNames) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            val bound = emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.marker.PhantomData")
            val tf = renderAngleTypeArgs(filtered[0].arguments, "PhantomData")
            return "$bound$tf()"
        }
        val isStdStrFromUtf8 =
            !headerContext.rawAbiMode &&
                "str" !in inspector.declaredTypeNames &&
                scopeBuilder.resolveLocalKotlinName("str") == null &&
                (
                    (rawSegNames.size == 2 && rawSegNames[0] == "str") ||
                        (rawSegNames.size == 3 && (rawSegNames[0] == "core" || rawSegNames[0] == "std") && rawSegNames[1] == "str")
                ) &&
                rawSegNames.last() in setOf("from_utf8", "from_utf8_mut", "from_utf8_unchecked", "from_utf8_unchecked_mut", "from_utf8_lossy")
        if (isStdStrFromUtf8) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            val ktFn = rustFunctionIdentToKotlin(rawSegNames.last())
            if (headerContext.packageName != "$coreNs.str") {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.str.$ktFn")
            }
            return ktFn
        }
        if (!asCallee &&
            filtered.size == 2 &&
            filtered[1].arguments is PathArguments.None &&
            emitter.hasEncodeCrateInScope()
        ) {
            val constKt = rustConstIdentToKotlin(filtered[1].cleanIdent())
            if (constKt in setOf("ENCODING", "ENCODING_REF", "ENCODING_RETURN", "ENCODING_ARGUMENT", "ENCODINGS")) {
                val ownerSeg = filtered[0]
                val ownerRaw = ownerSeg.cleanIdent()
                val ownerKt = rustTypeIdentToKotlin(ownerRaw)
                val ownerSyn = SynType.Path(null, Path.from(ownerSeg))
                if (ownerRaw == "AtomicPtr" || emitter.isFnPtrSamEncodeType(ownerSyn)) {
                    return emitter.renderEncodeAssociatedConstExpr(ownerSyn, ownerKt, constKt, selfTypeName)
                }
            }
        }
        if (filtered.size == 2 && filtered[1].arguments is PathArguments.None) {
            val firstSeg = filtered[0]
            val firstRaw = firstSeg.ident.toString()
            val cleanSecond = filtered[1].ident.toString().removePrefix("r#")
            if (firstRaw != "Self" &&
                emitter.isScreamingSnakeIdent(cleanSecond) &&
                cleanSecond !in SIZED_TYPE_PROPERTY_NAMES
            ) {
                val ownerKt = rustTypeIdentToKotlin(firstRaw)
                val constKt = rustConstIdentToKotlin(cleanSecond)
                val hasGenericCompanionConst =
                    sameFileNestedItems(emitter.file.items).filterIsInstance<Item.Impl>().any { imp ->
                        !itemHasDocOnlyCfg(imp) &&
                            imp.traitPath == null &&
                            emitter.extractDirectOwnerTypeName(imp.selfType, imp.generics) == ownerKt &&
                            imp.generics.params
                                .toList()
                                .filterIsInstance<GenericParam.TypeParam>()
                                .isNotEmpty() &&
                            imp.items.filterIsInstance<ImplItem.Const>().any { c ->
                                !implItemHasDocOnlyCfg(c) &&
                                    rustConstIdentToKotlin(c.ident.toString()) == constKt &&
                                    imp.generics.params.toList().filterIsInstance<GenericParam.TypeParam>().any { tp ->
                                        synNodeMentionsRawIdent(tp.ident.cleanIdent()) { v ->
                                            v.visitType(c.ty)
                                            v.visitExpr(c.expr)
                                        }
                                    }
                            }
                    }
                if (hasGenericCompanionConst) {
                    val explicitArgs =
                        (firstSeg.arguments as? PathArguments.AngleBracketed)
                            ?.args
                            ?.toList()
                            ?.filterIsInstance<GenericArgument.TypeArg>()
                            ?.map { emitter.renderType(it.type, selfTypeName).trim() }
                            .orEmpty()
                    val typeArgsSuffix = if (explicitArgs.isNotEmpty()) "<${explicitArgs.joinToString(", ")}>" else ""
                    return "$ownerKt.$constKt$typeArgsSuffix()"
                }
            }
        }
        if (filtered.size == 2 && filtered[0].arguments is PathArguments.None) {
            tryRenderTwoSegmentPrimitiveOrWitness(filtered[0], filtered[1], asCallee)?.let { return it }
        }
        if (rawSegments.size >= 2) {
            tryRenderCrossModulePath(rawSegments, rawSegNames, asCallee)?.let { return it }
        }
        if (!asCallee && filtered.size == 1 && filtered[0].arguments is PathArguments.None) {
            tryRenderSingleValuePositionSegment(filtered[0].ident.toString())?.let { return it }
        }

        val isSingleSegment = rawSegments.size == 1
        if (filtered.size >= 2 && !asCallee && filtered.last().cleanIdent() == "ZERO") {
            val ownerRaw = filtered[filtered.size - 2].cleanIdent()
            val simdSpec = parseSimdLaneVectorSpec(ownerRaw, emitter)
            if (simdSpec != null) {
                registerSimdWrapperImport(emitter, simdSpec.wrapperName)
                val zeroLit = simdZeroLiteralExpr(simdSpec.elemTy, simdSpec.elemKind, emitter)
                return "${simdSpec.wrapperName}<${simdSpec.elemTy}>(List(${simdSpec.lanes}) { $zeroLit })"
            }
        }
        if (filtered.size == 2) {
            val ownerRaw = filtered[0].ident.toString()
            val memberRaw = filtered[1].ident.toString()
            val cleanMember = memberRaw.removePrefix("r#")
            val ownerKt = if (ownerRaw == "Self") selfBase else rustTypeIdentToKotlin(ownerRaw)
            if (ownerKt != null &&
                ownerKt in emitter.activeTypeParamNames &&
                cleanMember.firstOrNull()?.let { it.isLowerCase() || it == '_' } == true &&
                !emitter.isScreamingSnakeIdent(memberRaw)
            ) {
                val memberRendered = renderSegment(memberRaw, filtered[1].arguments, isLast = true, asCallee = asCallee)
                return if (asCallee) memberRendered else "::$memberRendered"
            }
        }
        val parts =
            filtered
                .mapIndexed { idx, seg ->
                    renderSegment(
                        rawIdent = seg.ident.toString(),
                        arguments = seg.arguments,
                        isLast = idx == filtered.lastIndex,
                        isSingleSegment = isSingleSegment,
                        asCallee = asCallee,
                    )
                }.toMutableList()
        if (parts.size >= 2) {
            val ownerIdx = parts.size - 2
            val ownerRaw = filtered[ownerIdx].ident.toString().removePrefix("r#")
            if (ownerRaw != "Self" && ownerRaw !in PRIMITIVE_TYPE_NAMES) {
                val ownerKt = rustTypeIdentToKotlin(ownerRaw)
                if (ownerKt in inspector.typeAliasTargets ||
                    (ownerKt !in inspector.declaredTypeNames && ownerKt in headerContext.crateTypeAliasTargetOwners)
                ) {
                    val resolvedOwner = emitter.resolveTypeAliasOwnerName(ownerKt)
                    if (resolvedOwner != ownerKt &&
                        (
                            resolvedOwner in inspector.declaredTypeNames ||
                                resolvedOwner in headerContext.crateSymbolSubpackages ||
                                headerContext.externalCrateSymbolPackages.values.any { resolvedOwner in it }
                        )
                    ) {
                        emitter.ensureCrateSubpackageTypeImport(resolvedOwner)
                        parts[ownerIdx] = resolvedOwner
                    }
                }
            }
            val lastRaw = filtered.last().ident.toString()
            val prevRaw = filtered[filtered.size - 2].ident.toString()
            if (prevRaw != "Self" && prevRaw.first().isUpperCase() && !emitter.isScreamingSnakeIdent(prevRaw)) {
                val ownerKt = rustTypeIdentToKotlin(prevRaw)
                if (ownerKt !in emitter.activeTypeParamNames && ownerKt !in KOTLIN_STDLIB_SHADOWED_IMPORTS) {
                    emitter.ensureCrateSubpackageTypeImport(ownerKt)
                }
            }
            return finalizeMultiPartPath(
                fullParts = parts,
                prevRaw = prevRaw,
                lastRaw = lastRaw,
                lastSegArguments = filtered.last().arguments,
                asCallee = asCallee,
                allowImportedOrPrimStaticOwner = true,
            )
        }
        return parts.joinToString(".")
    }

    private fun computeStdlibFfiDropCount(rawSegNames: List<String>): Int {
        if (headerContext.rawAbiMode || rawSegNames.size < 2) return 0
        fun isStdFfiSym(sym: String): Boolean = sym == "CString" || sym in CoreIntrinsicLowering.STDLIB_CORE_FFI_SYMBOLS
        val imp = scopeBuilder.resolveModuleBinding(rawSegNames[0])?.importedPath
        val isStdFfiAlias = imp == null || STDLIB_ROOT_CRATES.any { imp.startsWith("$it.") }
        return when {
            rawSegNames.size >= 3 && rawSegNames[0] in STDLIB_ROOT_CRATES && rawSegNames[1] == "ffi" && isStdFfiSym(rawSegNames[2]) -> 2
            rawSegNames.size >= 4 && rawSegNames[0] == "std" && rawSegNames[1] == "os" && rawSegNames[2] == "raw" && isStdFfiSym(rawSegNames[3]) -> 3
            (rawSegNames[0] == "ffi" || rawSegNames[0] == "raw") && isStdFfiSym(rawSegNames[1]) && isStdFfiAlias -> 1
            else -> 0
        }
    }

    private fun tryRenderTwoSegmentPrimitiveOrWitness(
        firstSeg: PathSegment,
        secondSeg: PathSegment,
        asCallee: Boolean,
    ): String? {
        val firstRaw = firstSeg.ident.toString()
        val secondRaw = secondSeg.ident.toString()
        val cleanSecond = secondRaw.removePrefix("r#")
        val firstKtType = rustTypeIdentToKotlin(firstRaw)
        if (secondSeg.arguments is PathArguments.None &&
            firstRaw != "f16" &&
            firstRaw != "f128" &&
            (firstRaw in PRIMITIVE_TYPE_NAMES || emitter.resolveNumericKind(firstKtType) != null) &&
            (secondRaw == "MAX" || secondRaw == "MIN")
        ) {
            val kind = emitter.resolveNumericKind(firstKtType)
            val boundOwner = if (firstRaw in PRIMITIVE_TYPE_NAMES) emitter.kotlinBuiltinTypeName(firstKtType) else firstKtType
            return if (secondRaw == "MIN" && (kind == NumericKind.F32 || kind == NumericKind.F64)) {
                "(-$boundOwner.MAX_VALUE)"
            } else {
                "$boundOwner.${secondRaw}_VALUE"
            }
        }
        if (secondSeg.arguments is PathArguments.None &&
            (firstRaw == "u128" || firstRaw == "i128" || firstRaw == "f16" || firstRaw == "f128")
        ) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            val ownerPrim =
                when (firstRaw) {
                    "u128" -> "U128"
                    "i128" -> "I128"
                    "f16" -> {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.F16")
                        "F16"
                    }
                    else -> {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.F128")
                        "F128"
                    }
                }
            fun refOrCall(fn: String): String = if (asCallee) "$ownerPrim.$fn" else "$ownerPrim::$fn"
            when (cleanSecond) {
                "from_be_bytes" -> return refOrCall("fromBeBytes")
                "from_le_bytes" -> return refOrCall("fromLeBytes")
                "from_ne_bytes" -> return refOrCall(if (emitter.activeCfgProfile.targetEndian == "big") "fromBeBytes" else "fromLeBytes")
                "from_bits" -> if (firstRaw == "f16" || firstRaw == "f128") return refOrCall("fromBits")
                "to_bits" -> if (firstRaw == "f16" || firstRaw == "f128") return refOrCall("toBits")
                "ZERO" -> return "$ownerPrim.ZERO"
                "BITS" -> return if (firstRaw == "f16") "16u" else "128u"
            }
        }
        if (!asCallee &&
            secondSeg.arguments is PathArguments.None &&
            (cleanSecond in PRIMITIVE_TO_BYTES_METHODS || cleanSecond in PRIMITIVE_FROM_BYTES_METHODS)
        ) {
            emitter.renderPrimitiveBytesFunction(firstRaw, cleanSecond)?.let { return it }
        }
        val firstWitnessKey = if (firstRaw == "Self" && selfBase != null) selfBase else firstKtType
        emitter.currentTypeParamWitnessCalls[firstWitnessKey to cleanSecond]?.let { return it }
        if (!asCallee &&
            firstKtType in emitter.activeTypeParamNames &&
            secondSeg.arguments is PathArguments.None &&
            cleanSecond.firstOrNull()?.isLowerCase() == true
        ) {
            val ktMethod = rustMethodIdentToKotlin(cleanSecond)
            val hasNominalZeroArgMethod =
                emitter.currentTypeParamTraitBounds[firstKtType].orEmpty().any { tr ->
                    !emitter.isNonNominalOnlyTrait(tr) &&
                        emitter.lookupDeclaredTraitAst(tr)?.items?.any { tItem ->
                            tItem is TraitItem.Fn &&
                                !traitItemHasDocOnlyCfg(tItem) &&
                                tItem.sig.hasSelfReceiver() &&
                                tItem.sig.inputs.none { it is FnArg.Typed } &&
                                tItem.sig.cleanFnName() == cleanSecond
                        } == true
                }
            if (hasNominalZeroArgMethod) {
                return "{ it.$ktMethod() }"
            }
        }
        if (firstRaw == "Self" &&
            emitter.inTraitDefaultMethodBody &&
            secondSeg.arguments is PathArguments.None &&
            emitter.isScreamingSnakeIdent(cleanSecond) &&
            cleanSecond !in SIZED_TYPE_PROPERTY_NAMES
        ) {
            return "this.${rustConstIdentToKotlin(cleanSecond)}"
        }
        if (secondSeg.arguments is PathArguments.None &&
            firstRaw != "Self" &&
            emitter.isScreamingSnakeIdent(cleanSecond) &&
            cleanSecond !in SIZED_TYPE_PROPERTY_NAMES
        ) {
            emitter.findBlanketTraitConstSpec(traitNameOrNull = null, constRaw = cleanSecond)?.let { spec ->
                return renderBlanketTraitConstCall(spec, SynType.Path(null, Path.from(firstSeg.ident)))
            }
        }
        if (firstRaw == "Default" && cleanSecond == "default") {
            val targetTp = emitter.currentExpectedParseTargetType?.trim()
            if (targetTp != null) {
                emitter.currentTypeParamWitnessCalls[targetTp to "default"]?.let { return it }
                if (targetTp.headKotlinTypePath() !in emitter.activeTypeParamNames) {
                    return null
                }
            }
            emitter.currentTypeParamWitnessCalls["*" to "default"]?.let { return it }
        }
        return null
    }

    private fun tryRenderUnitStructOrVariantValue(typeIdent: String, rawSegNames: List<String>): String? =
        if (typeIdent in inspector.unitStructNames ||
            typeIdent in headerContext.crateUnitStructs ||
            emitter.isGenericUnitEnumVariant(typeIdent) ||
            emitter.isExternalCrateUnitStruct(typeIdent)
        ) {
            "$typeIdent()"
        } else {
            emitter.resolveStdlibUnitStructValueExpr(rawSegNames)
        }

    private fun bindTopLevelCallableReference(qualifiedName: String): String {
        if ('.' !in qualifiedName) return qualifiedName
        val function = qualifiedName.substringAfterLast('.').removeSurrounding("`")
        val module = qualifiedName.substringBeforeLast('.').substringAfterLast('.')
        val baseAlias = "${function}From${toPascalCaseIdentifierPart(module)}"
        var alias = baseAlias
        var suffix = 2
        while (true) {
            val bound = emitter.bindOrQualifyResolvedCrossSymbol("$qualifiedName as $alias")
            if ('.' !in bound) return bound
            alias = "$baseAlias${suffix++}"
        }
    }

    private fun tryRenderCrossModulePath(
        rawSegments: List<PathSegment>,
        rawSegNames: List<String>,
        asCallee: Boolean,
    ): String? {
        val (resolvedSym, trailing) = emitter.resolveCrossModulePathTarget(rawSegments.map { it.ident.toString() }) ?: return null
        if (!rawSegments.dropLast(1 + trailing.size).all { it.arguments is PathArguments.None }) return null
        val boundHead = emitter.bindOrQualifyResolvedCrossSymbol(resolvedSym)
        val headSeg = rawSegments[rawSegments.lastIndex - trailing.size]
        val headIdent = headSeg.ident.toString()
        if (trailing.isEmpty()) {
            val cleanLast = headIdent.removePrefix("r#")
            if (!asCallee) {
                val ktFnIdent = rustFunctionIdentToKotlin(cleanLast)
                val isCrossModuleFn =
                    cleanLast in inspector.declaredTopLevelFnRawNames ||
                        ktFnIdent in headerContext.crateFnReturnTypes ||
                        emitter.scopedAbiKeysForRenderedType(ktFnIdent).any { it in headerContext.crateFnReturnTypes } ||
                        CrateFnAstRegistry.lookupTopFn(headerContext.crateFnAstRegistryKey, cleanLast) != null ||
                        headerContext.crateSymbolSubpackages[ktFnIdent]?.isNotEmpty() == true
                if (headSeg.arguments is PathArguments.None) {
                    if (headIdent.first().isUpperCase() && !emitter.isScreamingSnakeIdent(headIdent)) {
                        tryRenderUnitStructOrVariantValue(boundHead, rawSegNames)?.let { return it }
                    }
                    if (headIdent.first().isLowerCase() &&
                        !emitter.isScreamingSnakeIdent(headIdent) &&
                        cleanLast !in inspector.declaredConstNames &&
                        ktFnIdent !in inspector.declaredTypeNames &&
                        isCrossModuleFn
                    ) {
                        val fnRef = "::${bindTopLevelCallableReference(boundHead)}"
                        val expectedSamType =
                            (emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType.takeIf { emitter.callArgumentNestingDepth == 0 })
                                ?.removeSuffix("?")
                                ?.trim()
                        val expectedSamSimple = expectedSamType?.headKotlinTypePath()?.substringAfterLast('.')
                        val isSamFnPtrType =
                            expectedSamSimple != null &&
                                (
                                    expectedSamSimple in headerContext.crateFnPtrTypeAliases ||
                                        emitter.scopedAbiKeysForRenderedType(expectedSamSimple).any { it in headerContext.crateFnPtrTypeAliases } ||
                                        emitter.inspector.typeAliasTargets[expectedSamSimple]?.let(::unwrapSynType) is SynType.FnPtr
                                )
                        return if (isSamFnPtrType) "$expectedSamType($fnRef)" else fnRef
                    }
                } else if (headSeg.arguments is PathArguments.AngleBracketed &&
                    headIdent.first().isLowerCase() &&
                    !emitter.isScreamingSnakeIdent(headIdent) &&
                    cleanLast !in inspector.declaredConstNames &&
                    ktFnIdent !in inspector.declaredTypeNames &&
                    isCrossModuleFn
                ) {
                    val explicitArgs = (headSeg.arguments as PathArguments.AngleBracketed).args.toList()
                    val constArgs =
                        explicitArgs.mapNotNull { arg ->
                            when (arg) {
                                is GenericArgument.ConstArg -> emitter.renderConstArgument(arg.expr, "", selfTypeName)
                                is GenericArgument.TypeArg -> emitter.runtimeConstTypeArgument(arg)
                                else -> null
                            }
                        }
                    val rawHeadTypeArgs = renderAngleTypeArgs(headSeg.arguments, headIdent)
                    val topFn = CrateFnAstRegistry.lookupTopFn(headerContext.crateFnAstRegistryKey, cleanLast)
                    val headTypeArgs =
                        if (topFn != null && rawHeadTypeArgs.startsWith("<") && rawHeadTypeArgs.endsWith(">")) {
                            val apitCount = emitter.desugarSelfParamImplTraitArgs(topFn.sig).second.size
                            val origTpCount =
                                topFn.sig.generics.params
                                    .toList()
                                    .count { it is GenericParam.TypeParam }
                            val explicitArgCount =
                                KotlinTokenWalker.splitTopLevelCommaList(rawHeadTypeArgs.removePrefix("<").removeSuffix(">")).size
                            if (apitCount > 0 && explicitArgCount == origTpCount) {
                                val extraUnderscores = List(apitCount) { "_" }.joinToString(", ")
                                "<${rawHeadTypeArgs.removePrefix("<").removeSuffix(">")}, $extraUnderscores>"
                            } else {
                                rawHeadTypeArgs
                            }
                        } else {
                            rawHeadTypeArgs
                        }
                    val valueArity =
                        topFn
                            ?.sig
                            ?.inputs
                            ?.toList()
                            ?.count { it is FnArg.Typed }
                            ?.takeIf { it > 0 } ?: 1
                    val firstArgExpectsImplIterator =
                        topFn?.sig?.inputs?.toList()?.filterIsInstance<FnArg.Typed>()?.firstOrNull()?.patType?.ty?.let { rawTy ->
                            var u = unwrapSynType(rawTy)
                            while (u is SynType.Reference) u = unwrapSynType(u.elem)
                            (u as? SynType.ImplTrait)?.bounds?.toList()?.any { b ->
                                (b as? TypeParamBound.Trait)?.path?.lastKotlinTypeName() == "Iterator"
                            } == true
                        } == true
                    val wrapsFirstArgAsIterator =
                        firstArgExpectsImplIterator &&
                            selfTypeName != null &&
                            emitter.resolveConditionalTraitAdapterMethod(
                                selfTypeName.removeSurrounding("(", ")").headKotlinTypePath().simpleKotlinTypeName(),
                                "Iterator",
                            ) == "asIterator"
                    val lambdaParams = (0 until valueArity).map { idx -> if (valueArity == 1) "it" else "arg$idx" }
                    val forwardedParams =
                        lambdaParams.mapIndexed { idx, p ->
                            if (idx == 0 && wrapsFirstArgAsIterator) "$p.asIterator()" else p
                        }
                    val callArgs = (forwardedParams + constArgs).joinToString(", ")
                    val paramDecl =
                        when {
                            valueArity == 1 && wrapsFirstArgAsIterator ->
                                "it: ${selfTypeName.removeSurrounding("(", ")")} -> "
                            valueArity == 1 -> ""
                            else -> "${lambdaParams.joinToString(", ")} -> "
                        }
                    return "{ $paramDecl$boundHead$headTypeArgs($callArgs) }"
                }
            }
            val headTypeArgs = renderAngleTypeArgs(headSeg.arguments, headIdent)
            return "$boundHead$headTypeArgs"
        }
        val tailSegs = rawSegments.takeLast(trailing.size)
        val renderedTail =
            tailSegs.mapIndexed { idx, seg ->
                renderSegment(seg.ident.toString(), seg.arguments, isLast = idx == tailSegs.lastIndex)
            }
        val fullParts = (listOf(boundHead) + renderedTail).toMutableList()
        val lastRaw = tailSegs.last().ident.toString()
        val prevRaw = if (tailSegs.size >= 2) tailSegs[tailSegs.size - 2].ident.toString() else headIdent
        return finalizeMultiPartPath(
            fullParts = fullParts,
            prevRaw = prevRaw,
            lastRaw = lastRaw,
            lastSegArguments = tailSegs.last().arguments,
            asCallee = asCallee,
            allowImportedOrPrimStaticOwner = false,
        )
    }

    private fun tryRenderSingleValuePositionSegment(singleRaw: String): String? {
        val cleanSingle = singleRaw.removePrefix("r#")
        if (singleRaw == "Ok" && "Ok" !in inspector.declaredTypeNames && !emitter.hasDeclaredResultEnum()) {
            val resName = emitter.sourceResultName()
            val resultArgs =
                rustResultTypeArguments(emitter.currentExpectedParseTargetType)
                    ?: rustResultTypeArguments(emitter.currentEnclosingReturnRenderedType)?.takeIf { it.second == "Unit" }
            val typeSuffix =
                if (resultArgs != null &&
                    isUsableExplicitResultTypeArg(resultArgs.first) &&
                    isUsableExplicitResultTypeArg(resultArgs.second)
                ) {
                    "<${resultArgs.first}, ${resultArgs.second}>"
                } else {
                    ""
                }
            return "{ $resName.Ok$typeSuffix(it) }"
        }
        if (singleRaw == "Err" && "Err" !in inspector.declaredTypeNames && !emitter.hasDeclaredResultEnum()) {
            val resName = emitter.sourceResultName()
            val resultArgs =
                rustResultTypeArguments(emitter.currentExpectedParseTargetType)
                    ?: rustResultTypeArguments(emitter.currentEnclosingReturnRenderedType)?.takeIf { it.first == "Unit" }
            val typeSuffix =
                if (resultArgs != null &&
                    isUsableExplicitResultTypeArg(resultArgs.first) &&
                    isUsableExplicitResultTypeArg(resultArgs.second)
                ) {
                    "<${resultArgs.first}, ${resultArgs.second}>"
                } else {
                    ""
                }
            return "{ $resName.Err$typeSuffix(it) }"
        }
        if (singleRaw == "Some" && "Some" !in inspector.declaredTypeNames && !emitter.hasDeclaredOptionEnum()) {
            return "{ it }"
        }
        if (singleRaw.first().isUpperCase() &&
            (!emitter.isScreamingSnakeIdent(singleRaw) || emitter.isKnownScreamingSnakeEnumVariant(singleRaw))
        ) {
            val rawKt = rustTypeIdentToKotlin(singleRaw)
            val singleTypeIdent = emitter.samePackageUseRenames[rawKt] ?: rawKt
            tryRenderUnitStructOrVariantValue(singleTypeIdent, listOf(singleRaw))?.let { return it }
        }
        if (cleanSingle != "self" &&
            singleRaw.first().isLowerCase() &&
            cleanSingle !in emitter.activeGuardBindingSubstitutions &&
            scopeBuilder.resolveLocalKotlinName(cleanSingle) == null &&
            cleanSingle in inspector.declaredTopLevelFnRawNames &&
            cleanSingle !in inspector.declaredConstNames
        ) {
            val fnKt = inspector.collidingTopLevelForeignFnRenames[cleanSingle] ?: rustFunctionIdentToKotlin(singleRaw)
            return "::$fnKt"
        }
        // A function of another module of the crate, passed as a value.
        if (singleRaw.first().isLowerCase() && scopeBuilder.resolveLocalKotlinName(cleanSingle) == null && cleanSingle !in emitter.activeGuardBindingSubstitutions) {
            val imported = scopeBuilder.resolveModuleBinding(cleanSingle)?.importedPath
            val function = imported?.let { emitter.importedCrateFunction(cleanSingle, it) }
            if (function != null) return "::${rustFunctionIdentToKotlin(singleRaw)}"
        }
        if (cleanSingle == "drop" &&
            scopeBuilder.resolveLocalKotlinName("drop") == null &&
            "drop" !in inspector.declaredTopLevelFnRawNames &&
            "drop" !in inspector.declaredConstNames &&
            (
                "core" in headerContext.crateNamespaces ||
                    headerContext.packageName?.startsWith(CoreIntrinsicLowering.resolveCoreNamespace(headerContext)) == true
            )
        ) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            if (headerContext.packageName != "$coreNs.mem") {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.drop")
            }
            return "{ drop(it) }"
        }
        return null
    }

    private fun finalizeMultiPartPath(
        fullParts: MutableList<String>,
        prevRaw: String,
        lastRaw: String,
        asCallee: Boolean,
        allowImportedOrPrimStaticOwner: Boolean,
        lastSegArguments: PathArguments = PathArguments.None,
    ): String {
        fun resolveTupleVariantArity(
            enumKt: String,
            varKt: String,
        ): Int? =
            inspector.tupleEnumVariantArity[enumKt to varKt]
                ?: emitter
                    .scopedAbiKeysForRenderedType(enumKt)
                    .firstNotNullOfOrNull { headerContext.crateEnumVariantTupleFieldTypes["$it.$varKt"]?.size }
                ?: headerContext.crateEnumVariantTupleFieldTypes["$enumKt.$varKt"]?.size

        val effectivePrevRaw =
            if (fullParts.size >= 2 && prevRaw.firstOrNull()?.isLowerCase() == true) {
                fullParts[fullParts.lastIndex - 1].substringAfterLast('.')
            } else {
                prevRaw
            }
        val isTypeScopedAllCapsVariantCall =
            asCallee &&
                fullParts.size >= 2 &&
                effectivePrevRaw.firstOrNull()?.isUpperCase() == true &&
                !emitter.isScreamingSnakeIdent(effectivePrevRaw) &&
                lastRaw.removePrefix("r#").let { clean ->
                    clean.isNotEmpty() &&
                        clean.first().isUpperCase() &&
                        '_' !in clean &&
                        emitter.isScreamingSnakeIdent(clean)
                }
        if (fullParts.size >= 2 && (isKnownEnumVariantPair(effectivePrevRaw, lastRaw) || isTypeScopedAllCapsVariantCall)) {
            val varKt = rustTypeIdentToKotlin(lastRaw)
            val prevRendered = fullParts[fullParts.lastIndex]
            val typeArgSuffix = prevRendered.indexOf('<').let { if (it >= 0) prevRendered.substring(it) else "" }
            fullParts[fullParts.lastIndex] = varKt + typeArgSuffix
            val joined = fullParts.joinToString(".")
            if (!asCallee && effectivePrevRaw.first().isUpperCase()) {
                val enumKt = selfBaseOrTypeIdent(effectivePrevRaw)
                val arity = resolveTupleVariantArity(enumKt, varKt)
                if (arity != null && arity > 0) return renderTupleVariantConstructorLambda(joined, arity)
                if (enumKt == "Option" &&
                    varKt == "None" &&
                    !emitter.hasDeclaredOptionEnum() &&
                    taggedOptionPayloadType(emitter.currentExpectedParseTargetType ?: emitter.currentEnclosingReturnRenderedType) == null
                ) {
                    return "null"
                }
                if (enumKt.isNotEmpty() && emitter.isGenericUnitEnumVariant("$enumKt.$varKt")) return "$joined()"
            }
            return joined
        }
        val joined = fullParts.joinToString(".")
        if (!asCallee && fullParts.size >= 2) {
            if (prevRaw.first().isUpperCase() && lastRaw.first().isUpperCase()) {
                val enumKt = selfBaseOrTypeIdent(prevRaw)
                val varKt = rustTypeIdentToKotlin(lastRaw)
                val arity = resolveTupleVariantArity(enumKt, varKt)
                if (arity != null && arity > 0) return renderTupleVariantConstructorLambda(joined, arity)
            }
            val validStaticOwner =
                prevRaw.first().isUpperCase() ||
                    (allowImportedOrPrimStaticOwner && (prevRaw in PRIMITIVE_TYPE_NAMES || emitter.resolveImportedUppercaseTypeBinding(prevRaw) != null))
            val isStaticFnRef =
                validStaticOwner &&
                    lastRaw.first().isLowerCase() &&
                    !lastRaw.all { it.isUpperCase() || it.isDigit() || it == '_' }
            if (isStaticFnRef) {
                val constArgs =
                    (lastSegArguments as? PathArguments.AngleBracketed)
                        ?.args
                        ?.toList()
                        .orEmpty()
                        .mapNotNull { arg ->
                            when (arg) {
                                is GenericArgument.ConstArg -> emitter.renderConstArgument(arg.expr, "", selfTypeName)
                                is GenericArgument.TypeArg -> emitter.runtimeConstTypeArgument(arg)
                                else -> null
                            }
                        }
                return renderValuePositionStaticFnRef(
                    prevRaw = prevRaw,
                    ownerPath = fullParts.dropLast(1).joinToString("."),
                    methodKt = fullParts.last(),
                    constArgs = constArgs,
                )
            }
        }
        return joined
    }

    private fun renderSegment(
        rawIdent: String,
        arguments: PathArguments,
        isLast: Boolean,
        isSingleSegment: Boolean = false,
        asCallee: Boolean = false,
    ): String {
        val cleanIdent = rawIdent.removePrefix("r#")
        val importedTypeKotlinName = emitter.resolveImportedUppercaseTypeBinding(rawIdent)
        val localKotlinName = scopeBuilder.resolveLocalKotlinName(cleanIdent)
        val rawTypeKt = rustTypeIdentToKotlin(rawIdent)
        val resolvedBinding = scopeBuilder.resolveModuleBinding(cleanIdent)
        val ktFnIdent = rustFunctionIdentToKotlin(cleanIdent)
        val isImportedLowercaseFn =
            cleanIdent.firstOrNull()?.isLowerCase() == true &&
                resolvedBinding != null &&
                (
                    ktFnIdent in headerContext.crateSymbolSubpackages ||
                        ktFnIdent in headerContext.crateFnReturnTypes ||
                        resolvedBinding.importedPath?.endsWith(".$ktFnIdent") == true
                )
        val isSingleCalleeUnshadowed =
            isSingleSegment &&
                isLast &&
                asCallee &&
                !isImportedLowercaseFn &&
                cleanIdent !in inspector.declaredTopLevelFnRawNames &&
                localKotlinName == null
        val base =
            when {
                rawIdent == "self" -> scopeBuilder.resolveLocalKotlinName("self") ?: "this"
                rawIdent == "Self" -> selfBase ?: "Self"
                isSingleSegment && isLast && arguments is PathArguments.None && cleanIdent in emitter.activeGuardBindingSubstitutions ->
                    emitter.activeGuardBindingSubstitutions.getValue(cleanIdent)
                isSingleSegment && isLast && arguments is PathArguments.None && localKotlinName != null -> localKotlinName
                isLast && !isSingleSegment && KotlinNamingPolicy.Default.isNumberedConstant(cleanIdent) -> rustConstIdentToKotlin(rawIdent)
                isLast && emitter.isScreamingSnakeIdent(rawIdent) && !emitter.isKnownScreamingSnakeEnumVariant(rawIdent) ->
                    if (cleanIdent in inspector.declaredTopLevelFnRawNames ||
                        (asCallee && cleanIdent !in inspector.declaredConstNames && cleanIdent !in inspector.declaredTypeNames)
                    ) {
                        inspector.collidingTopLevelForeignFnRenames[cleanIdent] ?: rustFunctionIdentToKotlin(rawIdent)
                    } else {
                        inspector.declaredConstNames[cleanIdent] ?: rustConstIdentToKotlin(rawIdent)
                    }
                isLast &&
                    arguments is PathArguments.None &&
                    localKotlinName == null &&
                    cleanIdent !in emitter.activeGuardBindingSubstitutions &&
                    cleanIdent in inspector.declaredConstNames -> inspector.declaredConstNames.getValue(cleanIdent)
                !isLast && rawIdent in PRIMITIVE_TYPE_NAMES ->
                    if (rawIdent == "f32") emitter.kotlinF32TypeName() else rawTypeKt
                isSingleSegment && asCallee && cleanIdent in emitter.activeLocalForeignFnRenames ->
                    emitter.activeLocalForeignFnRenames.getValue(cleanIdent)
                rawIdent.first().isUpperCase() -> {
                    val ktSym = if (isSingleSegment) (emitter.samePackageUseRenames[rawTypeKt] ?: rawTypeKt) else rawTypeKt
                    if (isSingleSegment && isLast && asCallee && emitter.isKnownFunctionLeafIdent(cleanIdent)) {
                        ktFnIdent
                    } else if (isSingleSegment && ktSym in emitter.builtinShadowedEnumVariantOwners) {
                        "${emitter.builtinShadowedEnumVariantOwners.getValue(ktSym)}.$ktSym"
                    } else if (isSingleSegment && ktSym in emitter.activeTypeParamNames && ktSym in inspector.enumVariantSimpleNames) {
                        val ownerEnum =
                            selfSimpleBase?.takeIf { "$it.$ktSym" in inspector.enumVariantFieldTypes || ktSym in inspector.enumVariantSimpleNames }
                                ?: inspector.enumVariantFieldTypes.keys
                                    .firstOrNull { it.endsWith(".$ktSym") && '.' in it }
                                    ?.substringBeforeLast('.')
                        if (ownerEnum != null && ownerEnum !in emitter.activeTypeParamNames) "$ownerEnum.$ktSym" else ktSym
                    } else if (isSingleSegment &&
                        emitter.activeBlockEnumGlobOwners.isNotEmpty() &&
                        (ktSym !in inspector.declaredTypeNames || asCallee || arguments !is PathArguments.None)
                    ) {
                        emitter.findActiveBlockEnumGlobOwner(ktSym)?.let { blockOwner -> "$blockOwner.$ktSym" } ?: ktSym
                    } else {
                        ktSym
                    }
                }
                (!isLast || isSingleCalleeUnshadowed) && rawTypeKt in inspector.declaredTypeNames && rawTypeKt !in inspector.typeAliasTargets ->
                    rawTypeKt
                (!isLast || isSingleCalleeUnshadowed) && importedTypeKotlinName != null -> importedTypeKotlinName
                !isLast && scopeBuilder.isImportedModuleInScope(rawIdent) ->
                    scopeBuilder.resolveModuleBinding(rawIdent)?.kotlinName ?: rustModuleIdentToKotlin(rawIdent)
                (!isLast || (asCallee && isSingleSegment && !isImportedLowercaseFn)) &&
                    rawIdent.first().isLowerCase() &&
                    rawIdent !in PRIMITIVE_TYPE_NAMES &&
                    rawIdent != "self" &&
                    cleanIdent != "drop" &&
                    !scopeBuilder.isImportedModuleInScope(rawIdent) &&
                    localKotlinName == null &&
                    cleanIdent !in inspector.declaredTopLevelFnRawNames &&
                    rawTypeKt !in inspector.declaredTraitsByName &&
                    !emitter.hasCrateDeclaredTrait(rawTypeKt) &&
                    (
                        rawTypeKt in inspector.declaredTypeNames ||
                            rawTypeKt in emitter.importedSimpleNameToPkg ||
                            rawTypeKt in headerContext.crateSymbolSubpackages
                    ) -> {
                    emitter.ensureCrateSubpackageTypeImport(rawTypeKt)
                    rawTypeKt
                }
                isSingleSegment ->
                    when {
                        asCallee && emitter.activeLocalForeignFnRenames[cleanIdent] != null ->
                            emitter.activeLocalForeignFnRenames.getValue(cleanIdent)
                        arguments is PathArguments.None && cleanIdent in emitter.activeGuardBindingSubstitutions ->
                            emitter.activeGuardBindingSubstitutions.getValue(cleanIdent)
                        localKotlinName != null -> localKotlinName
                        else -> inspector.collidingTopLevelForeignFnRenames[cleanIdent] ?: rustValueIdentToKotlin(rawIdent)
                    }
                else -> rustValueIdentToKotlin(rawIdent)
            }
        val resolvedBase =
            if (isSingleSegment &&
                isLast &&
                (arguments is PathArguments.None || (arguments is PathArguments.AngleBracketed && !rawIdent.first().isUpperCase())) &&
                base != "this" &&
                base != "Self" &&
                base != "true" &&
                base != "false" &&
                base !in KOTLIN_STDLIB_SHADOWED_IMPORTS &&
                localKotlinName == null &&
                cleanIdent !in emitter.activeGuardBindingSubstitutions &&
                cleanIdent !in inspector.declaredConstNames &&
                cleanIdent !in inspector.declaredTopLevelFnRawNames &&
                base !in inspector.declaredTypeNames &&
                headerContext.crateSymbolSubpackages.isNotEmpty()
            ) {
                val platformConstant =
                    if (!asCallee && arguments is PathArguments.None && resolvedBinding == null) {
                        emitter.resolvePlatformDispatcherExport(listOf(cleanIdent))
                    } else {
                        null
                    }
                val importedConstant =
                    resolvedBinding?.takeIf {
                        !asCallee && arguments is PathArguments.None && !it.isModuleImport &&
                            emitter.isScreamingSnakeIdent(cleanIdent) && it.importedPath?.contains('.') == true
                    }
                if (platformConstant != null) {
                    emitter.registerCrateSubpackageSymbolImport(
                        platformConstant.substringAfterLast('.'),
                        platformConstant.substringBeforeLast('.'),
                        qualifyOnCollision = true,
                    )
                } else if (importedConstant != null) {
                    importedConstant.kotlinName
                } else {
                    val explicitImportedPkg =
                        if (asCallee && base.firstOrNull()?.isLowerCase() == true) {
                            emitter.importedSimpleNameToPkg[base]?.takeIf { it.isNotEmpty() }
                                ?: resolvedBinding
                                    ?.takeIf { it.importedPath?.contains('.') == true }
                                    ?.importedPath
                                    ?.substringBeforeLast('.')
                                    ?.takeIf { it.isNotEmpty() }
                        } else {
                            null
                        }
                    if (explicitImportedPkg != null) {
                        val isShadowedByEnclosingMember =
                            asCallee &&
                                (!selfTypeName.isNullOrEmpty() || emitter.inTopLevelExtensionImpl) &&
                                (
                                    base == emitter.currentEnclosingFunctionName ||
                                        base in inspector.instanceMethodsByType[selfTypeName?.headKotlinTypePath()].orEmpty()
                                )
                        if (isShadowedByEnclosingMember && explicitImportedPkg != headerContext.packageName) {
                            "$explicitImportedPkg.$base"
                        } else {
                            emitter.registerCrateSubpackageSymbolImport(base, explicitImportedPkg, qualifyOnCollision = true)
                        }
                    } else {
                        val constCandidate =
                            if (arguments is PathArguments.None && cleanIdent.contains('_') && cleanIdent.any { it.isUpperCase() }) {
                                rustConstIdentToKotlin(rawIdent)
                            } else {
                                null
                            }
                        val primaryPkg = emitter.resolveCrateSubpackageTargetPkg(base)
                        val altPkg = if (primaryPkg == null && constCandidate != null) emitter.resolveCrateSubpackageTargetPkg(constCandidate) else null
                        val effectiveSym = if (primaryPkg != null) base else (constCandidate ?: base)
                        val targetPkg = primaryPkg ?: altPkg
                        if (targetPkg != null) {
                            emitter.registerCrateSubpackageSymbolImport(effectiveSym, targetPkg, qualifyOnCollision = true)
                        } else {
                            base
                        }
                    }
                }
            } else {
                base
            }
        val typeArgs = if (isLast) renderAngleTypeArgs(arguments, rawIdent) else ""
        if (!asCallee &&
            isLast &&
            arguments is PathArguments.AngleBracketed &&
            !rawIdent.first().isUpperCase() &&
            !rawIdent.first().isDigit()
        ) {
            val fnSpec = emitter.resolveFnGenericLiftingSpec(resolvedBase)
            if (fnSpec == null && typeArgs.isNotEmpty()) {
                val localGenericFn =
                    emitter.activeLocalBlockItems
                        .filterIsInstance<Item.Fn>()
                        .lastOrNull {
                            !itemHasDocOnlyCfg(it) &&
                                (it.sig.cleanFnName() == cleanIdent || rustFunctionIdentToKotlin(it.sig.cleanFnName()) == resolvedBase)
                        }
                val localTypedInputs =
                    localGenericFn
                        ?.sig
                        ?.inputs
                        ?.toList()
                        ?.filterIsInstance<FnArg.Typed>()
                        .orEmpty()
                if (localGenericFn != null && localTypedInputs.isNotEmpty()) {
                    val paramNames = (0 until localTypedInputs.size).map { idx -> "arg$idx" }
                    return "{ ${paramNames.joinToString(", ")} -> $resolvedBase$typeArgs(${paramNames.joinToString(", ")}) }"
                }
            }
            if (fnSpec != null) {
                val explicitArgs = arguments.args.toList()
                val explicitTypeArgs = explicitArgs.filterIsInstance<GenericArgument.TypeArg>().map { it.type }
                val rawFullTypeArgs = emitter.augmentCalleeGenericTypeArgs(resolvedBase, explicitArgs, emptyList(), typeArgs, selfTypeName)
                val sameFileFn = emitter.sameFileUniqueTopFn(rawIdent)
                val targetTopFn =
                    sameFileFn ?: CrateFnAstRegistry.lookupTopFn(headerContext.crateFnAstRegistryKey, rawIdent.removePrefix("r#"))
                val fullTypeArgs =
                    if (targetTopFn != null && rawFullTypeArgs.startsWith("<") && rawFullTypeArgs.endsWith(">")) {
                        val apitCount = emitter.desugarSelfParamImplTraitArgs(targetTopFn.sig).second.size
                        val origTpCount =
                            targetTopFn.sig.generics.params
                                .toList()
                                .count { it is GenericParam.TypeParam }
                        val explicitArgCount =
                            KotlinTokenWalker.splitTopLevelCommaList(rawFullTypeArgs.removePrefix("<").removeSuffix(">")).size
                        if (apitCount > 0 && explicitArgCount == origTpCount) {
                            val extraUnderscores = List(apitCount) { "_" }.joinToString(", ")
                            "<${rawFullTypeArgs.removePrefix("<").removeSuffix(">")}, $extraUnderscores>"
                        } else {
                            rawFullTypeArgs
                        }
                    } else {
                        rawFullTypeArgs
                    }
                val typedInputs =
                    sameFileFn
                        ?.sig
                        ?.inputs
                        ?.toList()
                        ?.filterIsInstance<FnArg.Typed>()
                        .orEmpty()
                val firstArgExpectsImplIterator =
                    targetTopFn?.sig?.inputs?.toList()?.filterIsInstance<FnArg.Typed>()?.firstOrNull()?.patType?.ty?.let { rawTy ->
                        var u = unwrapSynType(rawTy)
                        while (u is SynType.Reference) u = unwrapSynType(u.elem)
                        (u as? SynType.ImplTrait)?.bounds?.toList()?.any { b ->
                            (b as? TypeParamBound.Trait)?.path?.lastKotlinTypeName() == "Iterator"
                        } == true
                    } == true
                val wrapsFirstArgAsIterator =
                    firstArgExpectsImplIterator &&
                        selfTypeName != null &&
                        emitter.resolveConditionalTraitAdapterMethod(
                            selfTypeName.removeSurrounding("(", ")").headKotlinTypePath().simpleKotlinTypeName(),
                            "Iterator",
                        ) == "asIterator"
                val lambdaParams =
                    (0 until fnSpec.valueArity).map { idx ->
                        if (idx == 0 && wrapsFirstArgAsIterator) {
                            "arg$idx: ${selfTypeName.removeSurrounding("(", ")")}"
                        } else {
                            val paramTy =
                                typedInputs
                                    .getOrNull(idx)
                                    ?.patType
                                    ?.ty
                                    ?.let { emitter.renderType(it, selfTypeName) }
                            if (paramTy != null) "arg$idx: $paramTy" else "arg$idx"
                        }
                    }
                val lambdaCallArgs =
                    (0 until fnSpec.valueArity).map { idx ->
                        if (idx == 0 && wrapsFirstArgAsIterator) "arg$idx.asIterator()" else "arg$idx"
                    }
                val extraArgs =
                    if (sameFileFn != null) {
                        val constArgs =
                            explicitArgs.mapNotNull { arg ->
                                when (arg) {
                                    is GenericArgument.ConstArg -> emitter.renderConstArgument(arg.expr, "", selfTypeName)
                                    is GenericArgument.TypeArg -> emitter.runtimeConstTypeArgument(arg)
                                    else -> null
                                }
                            }
                        val layoutArgs =
                            CoreIntrinsicLowering.resolveCalleeTypeLayoutArgs(
                                calleeSig = sameFileFn.sig,
                                calleeBlock = sameFileFn.block,
                                explicitTypes = explicitTypeArgs,
                                callArgsList = emptyList(),
                                selfTypeName = selfTypeName,
                                emitter = emitter,
                            )
                        val witnessArgs =
                            emitter.resolveForwardedWitnessArgsForSignature(
                                calleeSig = sameFileFn.sig,
                                calleeBlock = sameFileFn.block,
                                explicitTypeArgs = explicitTypeArgs,
                                renderedExistingArgs = lambdaCallArgs,
                                selfTypeName = selfTypeName,
                            )
                        constArgs + layoutArgs + witnessArgs
                    } else {
                        emptyList()
                    }
                val allCallArgs = (lambdaCallArgs + extraArgs).joinToString(", ")
                return if (lambdaParams.isEmpty()) {
                    "{ $resolvedBase$fullTypeArgs($allCallArgs) }"
                } else {
                    "{ ${lambdaParams.joinToString(", ")} -> $resolvedBase$fullTypeArgs($allCallArgs) }"
                }
            }
        }
        return "$resolvedBase$typeArgs"
    }

    private fun renderPrimitiveAssociatedConst(
        rawSegNames: List<String>,
        hasTrailingArgs: Boolean,
    ): String? {
        if (hasTrailingArgs || rawSegNames.isEmpty()) return null
        if (rawSegNames.size == 1 && scopeBuilder.resolveLocalKotlinName(rawSegNames[0]) != null) return null
        if (rawSegNames.size == 2 && rawSegNames[0] == "Self" && (rawSegNames[1] == "MIN" || rawSegNames[1] == "MAX")) {
            val selfParsed = selfTypeName?.asKotlinRenderedType()
            if (selfParsed?.simpleName == "NonZero" && selfParsed.typeArgs.size == 2) {
                val prim = selfParsed.typeArgs[0].trim()
                val inner = selfParsed.typeArgs[1].trim()
                val constName = rawSegNames[1]
                val valExpr =
                    when (prim) {
                        "UByte" -> if (constName == "MIN") "1u.toUByte()" else "UByte.MAX_VALUE"
                        "UShort" -> if (constName == "MIN") "1u.toUShort()" else "UShort.MAX_VALUE"
                        "UInt" -> if (constName == "MIN") "1u" else "UInt.MAX_VALUE"
                        "ULong" -> if (constName == "MIN") "1uL" else "ULong.MAX_VALUE"
                        "U128" -> if (constName == "MIN") "U128.ONE" else "U128.MAX_VALUE"
                        "Byte" -> if (constName == "MIN") "Byte.MIN_VALUE" else "Byte.MAX_VALUE"
                        "Short" -> if (constName == "MIN") "Short.MIN_VALUE" else "Short.MAX_VALUE"
                        "Usize" -> if (constName == "MIN") "Usize.ONE" else "Usize.MAX_VALUE"
                        "Isize" -> if (constName == "MIN") "Isize.MIN_VALUE" else "Isize.MAX_VALUE"
                        "Int" -> if (constName == "MIN") "Int.MIN_VALUE" else "Int.MAX_VALUE"
                        "Long" -> if (constName == "MIN") "Long.MIN_VALUE" else "Long.MAX_VALUE"
                        "I128" -> if (constName == "MIN") "I128.MIN_VALUE" else "I128.MAX_VALUE"
                        else -> null
                    }
                if (valExpr != null) {
                    return "NonZero.newUnchecked<$inner, $prim>($valExpr)"
                }
            }
        }
        val mappedSelfSegs =
            when {
                rawSegNames.size == 2 && rawSegNames[0] == "Self" && selfBase != null -> {
                    val mappedPrim = SELF_TYPE_TO_RUST_PRIM[selfBase]
                    if (mappedPrim != null) listOf(mappedPrim, rawSegNames[1]) else rawSegNames
                }
                rawSegNames.size == 1 &&
                    emitter.isScreamingSnakeIdent(rawSegNames[0]) &&
                    scopeBuilder.resolveModuleBinding(rawSegNames[0]) == null -> {
                    val globPrims = collectGlobImportedFloatConstsPrims()
                    if (globPrims.size == 1) listOf(globPrims.single(), "consts", rawSegNames[0]) else rawSegNames
                }
                else -> rawSegNames
            }
        val resolvedFirst = scopeBuilder.resolveModuleBinding(mappedSelfSegs.first())?.importedPath?.split(".")
        val withImportedPrefix =
            if (resolvedFirst != null && (resolvedFirst.firstOrNull() == "core" || resolvedFirst.firstOrNull() == "std")) {
                resolvedFirst + mappedSelfSegs.drop(1)
            } else {
                mappedSelfSegs
            }
        val afterStdRoot =
            if (withImportedPrefix.size >= 3 && (withImportedPrefix[0] == "core" || withImportedPrefix[0] == "std")) {
                withImportedPrefix.drop(1)
            } else {
                withImportedPrefix
            }
        val norm =
            if (afterStdRoot.size >= 3 && afterStdRoot[0] == "primitive") {
                afterStdRoot.drop(1)
            } else {
                afterStdRoot
            }
        if (norm.size == 2) {
            val prim = norm[0]
            val c = norm[1]
            if (prim == "char" && !headerContext.scalarChar) {
                when (c) {
                    "MIN" -> return "Char.MIN_VALUE"
                    "MAX" -> return "Char.MAX_VALUE"
                    "REPLACEMENT_CHARACTER" -> return "'\\uFFFD'"
                    "MAX_LEN_UTF8" -> return "4"
                    "MAX_LEN_UTF16" -> return "2"
                }
            }
            if (prim == "f32") {
                val f32Name = emitter.kotlinF32TypeName()
                return activeRules().templates("f32AssocConstTemplates")[c]?.render { if (it == "typeName") f32Name else null }
            }
            if (prim == "f64") {
                return activeRules().templates("f64AssocConstTemplates")[c]?.render { if (it == "typeName") "Double" else null }
            }
            if (prim == "f16" || prim == "f128") {
                if (c !in F16_F128_ASSOC_CONSTS) return null
                val owner = if (prim == "f16") "F16" else "F128"
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.$owner")
                return "$owner.$c"
            }
            val fixedBits = INT_BITS_BY_PRIM[prim]
            if (fixedBits != null || prim == "usize" || prim == "isize") {
                val pointerSized =
                    if (fixedBits == null) resolvedPrimOwnerAndBits(emitter.resolvePointerSizedNumericKind(signed = prim == "isize")) else null
                if (c == "BITS") return fixedBits ?: pointerSized?.second
                if (c == "MIN" || c == "MAX") {
                    if (pointerSized != null) return "${pointerSized.first}.${c}_VALUE"
                    return when (prim) {
                        "u128" -> "U128.${c}_VALUE"
                        "i128" -> "I128.${c}_VALUE"
                        else -> "${rustTypeIdentToKotlin(prim)}.${c}_VALUE"
                    }
                }
            }
            val primKt = rustTypeIdentToKotlin(prim)
            val isPrimitiveAliasOrLower =
                prim.firstOrNull()?.isLowerCase() == true ||
                    primKt in inspector.typeAliasTargets ||
                    emitter.scopedAbiKeysForRenderedType(primKt).any { it in headerContext.crateNumericTypeKinds }
            if (isPrimitiveAliasOrLower && primKt !in emitter.activeTypeParamNames && (c == "MIN" || c == "MAX" || c == "BITS")) {
                val kind = emitter.resolveNumericKind(primKt)
                val mapped = resolvedPrimOwnerAndBits(kind)
                if (mapped != null) {
                    val (ktOwner, bitsStr) = mapped
                    if (c == "BITS") return bitsStr
                    return if (c == "MIN" && (kind == NumericKind.F32 || kind == NumericKind.F64)) {
                        "(-$ktOwner.MAX_VALUE)"
                    } else {
                        "$ktOwner.${c}_VALUE"
                    }
                }
            }
        }
        if (norm.size == 3 && norm[1] == "consts") {
            val constName = norm[2]
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            val mathPair = RUST_FLOAT_MATH_CONSTANTS[constName]
            fun resolveFloatConstExpr(template: String?, prim: String): String =
                when {
                    template == null -> emitter.bindOrQualifyResolvedCrossSymbol("$coreNs.num.$prim.$constName")
                    template.startsWith("{coreNs}.") ->
                        emitter.bindOrQualifyResolvedCrossSymbol(template.replace("{coreNs}", coreNs))
                    else -> template
                }
            return when (norm[0]) {
                "f32" -> resolveFloatConstExpr(mathPair?.first, "f32")
                "f64" -> resolveFloatConstExpr(mathPair?.second, "f64")
                "f16" -> "F16.fromFloat(${resolveFloatConstExpr(mathPair?.first, "f32")})"
                "f128" -> "F128.fromDouble(${resolveFloatConstExpr(mathPair?.second, "f64")})"
                else -> null
            }
        }
        return null
    }

    private fun collectGlobImportedFloatConstsPrims(): Set<String> {
        val globPrims = linkedSetOf<String>()
        val leaves = mutableListOf<UseLeaf>()
        for (u in inspector.allUseItems) {
            collectUseLeaves(u.tree, emptyList(), leaves)
        }
        for (leaf in leaves) {
            val segs = leaf.segments.map { it.removePrefix("r#") }
            if (segs.size == 4 &&
                (segs[0] == "core" || segs[0] == "std") &&
                segs[1] in FLOAT_PRIMS &&
                segs[2] == "consts" &&
                segs[3] == "*"
            ) {
                globPrims += segs[1]
            }
        }
        return globPrims
    }

    private fun renderValuePositionStaticFnRef(
        prevRaw: String,
        ownerPath: String,
        methodKt: String,
        constArgs: List<String> = emptyList(),
    ): String {
        val cleanPrev = prevRaw.removePrefix("r#")
        val methodShape = KotlinCalleeShape.parse(methodKt)
        val baseMethodKt = methodShape.basePath
        val typeArgContent = methodShape.typeArgs.singleOrNull()
        if ((cleanPrev == "str" || cleanPrev == "String") && baseMethodKt == "parse") {
            val strParseMethod = typeArgContent?.let { STR_PRIMITIVE_PARSE_METHODS[it] }
            if (strParseMethod != null) {
                val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                when (typeArgContent) {
                    "Usize" -> {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.Usize")
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.toUsize")
                    }
                    "Isize" -> {
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.Isize")
                        CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.toIsize")
                    }
                }
                val res = emitter.sourceResultName()
                return "{ (it.$strParseMethod?.let { v -> $res.Ok(v) } ?: $res.Err(\"failed to parse $typeArgContent\")) }"
            }
            return "{ it.$methodKt() }"
        }
        if (baseMethodKt == "cmp" &&
            !emitter.hasCrateDeclaredTrait("Ord") &&
            "Ord" !in inspector.declaredTypeNames &&
            (cleanPrev in emitter.currentImplAssocTypes || cleanPrev in emitter.activeTypeParamNames || cleanPrev == "Ord")
        ) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.mem.kmCompareValues")
            CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.cmp.Ordering")
            return "{ a, b -> kmCompareValues(a, b).let { cmpSign -> when { cmpSign < 0 -> Ordering.Less; cmpSign > 0 -> Ordering.Greater; else -> Ordering.Equal } } }"
        }
        if (cleanPrev == "Ord" &&
            baseMethodKt in setOf("max", "min") &&
            (
                "core" in headerContext.crateNamespaces ||
                    headerContext.packageName?.startsWith(CoreIntrinsicLowering.resolveCoreNamespace(headerContext)) == true
            )
        ) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
            if (headerContext.packageName != "$coreNs.cmp") {
                CoreIntrinsicLowering.registerCoreImport(emitter, "$coreNs.cmp.$baseMethodKt")
            }
            return "{ a, b -> $baseMethodKt(a, b) }"
        }
        val ownerKt = selfBaseOrTypeIdent(cleanPrev)
        val crateTraitAst =
            ownerKt.takeIf { it.isNotEmpty() }?.let {
                inspector.declaredTraitsByName[it]
                    ?: CrateTraitAstRegistry.lookup(headerContext.crateTraitAstRegistryKey)[it]
            }
        val crateTraitFn =
            crateTraitAst?.items?.filterIsInstance<TraitItem.Fn>()?.firstOrNull {
                rustFunctionIdentToKotlin(it.sig.ident.cleanIdent()) == baseMethodKt
            }
        if ((crateTraitFn != null && crateTraitFn.sig.hasSelfReceiver() && crateTraitFn.sig.inputs.none { it is FnArg.Typed }) ||
            (ownerKt in setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator") && baseMethodKt in setOf("next", "nextBack", "len"))
        ) {
            return "{ it.$methodKt() }"
        }
        val isTraitOwner =
            ownerKt.isNotEmpty() &&
                (ownerKt in inspector.declaredTraitsByName || ownerKt in headerContext.crateTraitSupertraits || ownerKt.endsWith("Ext"))
        if (isTraitOwner) return "{ $ownerPath.$methodKt(it) }"
        val matchedMethodSig =
            emitter.sameFileUniqueMethodWitnessTarget(ownerKt, methodKt)?.first
                ?: emitter.resolveMethodSignatureForOwner(ownerKt, baseMethodKt)?.second
        val takesExtraTypedParams = matchedMethodSig?.inputs?.any { it is FnArg.Typed } == true
        val isInstanceMethodRef =
            !takesExtraTypedParams &&
                (
                    (
                        baseMethodKt in inspector.instanceMethodsByType[ownerKt].orEmpty() &&
                            baseMethodKt !in inspector.companionMethodsByType[ownerKt].orEmpty()
                    ) ||
                        (baseMethodKt in VALUE_POS_INSTANCE_CONV_METHODS && ownerKt !in inspector.declaredTypeNames)
                )
        if (isInstanceMethodRef) {
            return if (constArgs.isNotEmpty() && cleanPrev == "Self" && !selfTypeName.isNullOrBlank()) {
                "{ self0: $selfTypeName -> self0.$methodKt(${constArgs.joinToString(", ")}) }"
            } else {
                "{ it.$methodKt(${constArgs.joinToString(", ")}) }"
            }
        }
        if ('<' in methodKt || constArgs.isNotEmpty()) {
            val callArgs = (listOf("it") + constArgs).joinToString(", ")
            return "{ $ownerPath.$methodKt($callArgs) }"
        }
        return "$ownerPath::$methodKt"
    }

    private fun isKnownEnumVariantPair(prevRaw: String, lastRaw: String): Boolean {
        val cleanPrev = prevRaw.removePrefix("r#")
        val cleanLast = lastRaw.removePrefix("r#")
        if (cleanPrev.isEmpty() || cleanLast.isEmpty() || cleanLast == "new" || cleanLast == "default") return false
        val enumKt = selfBaseOrTypeIdent(cleanPrev, stripOwnerQualification = true)
        if (enumKt.isEmpty()) return false
        if (emitter.expressionTypes?.isFunctionOfEnum(if (cleanPrev == "Self") enumKt else cleanPrev, cleanLast) == true) return false
        if (enumKt == "Feature" &&
            cleanLast != "to_str" &&
            cleanLast != "from_str" &&
            !emitter.isScreamingSnakeIdent(cleanLast) &&
            (
                headerContext.packageName?.contains(".stddetect.") == true ||
                    emitter.importedSimpleNameToPkg["Feature"]?.contains(".detect.arch.") == true
            )
        ) {
            return true
        }
        val varKt = rustTypeIdentToKotlin(cleanLast)
        if (varKt.isEmpty()) return false
        val directKey = "$enumKt.$varKt"
        if (directKey in headerContext.crateEnumVariantTypeArity ||
            directKey in headerContext.externalEnumVariantTypeArity ||
            directKey in headerContext.crateEnumVariantTupleFieldTypes ||
            directKey in inspector.enumVariantFieldTypes ||
            (enumKt to varKt) in inspector.tupleEnumVariantArity ||
            (enumKt in inspector.enumTypeNames && varKt in inspector.enumVariantSimpleNames)
        ) {
            return true
        }
        emitter.importedSimpleNameToPkg[enumKt]?.let { pkg ->
            val ns = emitter.currentNamespacePrefix()
            val sub = if (ns != null && pkg.startsWith("$ns.")) pkg.removePrefix("$ns.") else pkg.substringAfterLast('.')
            if (sub.isNotEmpty() &&
                (
                    "$sub.$directKey" in headerContext.crateEnumVariantTypeArity ||
                        "$sub.$directKey" in headerContext.crateEnumVariantTupleFieldTypes
                )
            ) {
                return true
            }
        }
        return emitter.scopedAbiKeysForRenderedType(enumKt).any {
            "$it.$varKt" in headerContext.crateEnumVariantTypeArity ||
                "$it.$varKt" in headerContext.crateEnumVariantTupleFieldTypes
        }
    }

    companion object {
        private val SIZED_DIRECT_OWNER_CONSTS: Set<String>
            get() = activeRules().words("sizedCoreConstNames")
        private val STDLIB_ROOT_CRATES: Set<String>
            get() = STDLIB_CRATE_ROOTS
        private val FLOAT_PRIMS: Set<String>
            get() = activeRules().numericKindValMap("floatSuffixNumericKinds").keys

        private fun resolvedPrimOwnerAndBits(kind: NumericKind?): Pair<String, String>? =
            kind?.let(activeRules().primOwnerAndBitsByKind::get)

        private fun renderTupleVariantConstructorLambda(ctorRef: String, arity: Int): String {
            if (arity == 1) return "{ $ctorRef(it) }"
            val pNames = (0 until arity).joinToString(", ") { "p$it" }
            return "{ $pNames -> $ctorRef($pNames) }"
        }
    }

    private fun resolveMethodFamilyQSelfDisambigName(ty: SynType): String? {
        val pathTy = unwrapSynType(ty) as? SynType.Path ?: return null
        if (pathTy.qself != null) return null
        val lastSeg =
            pathTy.path.segments
                .toList()
                .lastOrNull() ?: return null
        if (lastSeg.cleanIdent() != "MethodFamily") return null
        val angle = lastSeg.arguments as? PathArguments.AngleBracketed ?: return null
        val constArg = angle.args.toList().singleOrNull() as? GenericArgument.ConstArg ?: return null
        var curExpr: Expr? = emitter.unwrapParenOrGroupExpr(constArg.expr)
        var curMac: Macro? = null
        while (curExpr is Expr.BlockExpr) {
            val onlyStmt = curExpr.block.stmts.singleOrNull() ?: break
            when (onlyStmt) {
                is Stmt.ExprStmt -> curExpr = emitter.unwrapParenOrGroupExpr(onlyStmt.expr)
                is Stmt.MacroStmt -> {
                    curMac = onlyStmt.mac
                    curExpr = null
                }
                else -> break
            }
        }
        val activeMac = curMac ?: (curExpr as? Expr.Macro)?.mac
        val argExprOrTrees: Pair<Expr?, List<TokenTree>?> =
            when {
                curExpr is Expr.Call -> {
                    val callExpr = curExpr
                    val calleeIdent = (callExpr.func as? Expr.Path)?.path?.lastCleanIdent()
                    if (calleeIdent != "method_family") return null
                    callExpr.args.toList().singleOrNull() to null
                }
                activeMac != null -> {
                    if (activeMac.path.lastCleanIdent() != "method_family") return null
                    null to activeMac.tokens.clone().toList()
                }
                else -> return null
            }
        fun flattenTokens(trees: List<TokenTree>): String =
            buildString {
                for (tt in trees) {
                    when (tt) {
                        is TokenTree.Ident -> append(tt.value.toString().removePrefix("r#"))
                        is TokenTree.Punct -> append(tt.value.asChar())
                        is TokenTree.Literal -> append(tt.value.toString())
                        is TokenTree.Group -> append(flattenTokens(tt.value.stream().toList()))
                    }
                }
            }
        val selectorText: String =
            (
                if (argExprOrTrees.first != null) {
                    val inner = emitter.unwrapParenOrGroupExpr(argExprOrTrees.first!!)
                    when {
                        inner is Expr.Lit -> (inner.lit as? Lit.Str)?.value?.value()
                        inner is Expr.Macro && inner.mac.path.lastCleanIdent() == "stringify" ->
                            flattenTokens(
                                inner.mac.tokens
                                    .clone()
                                    .toList(),
                            )
                        else -> null
                    }
                } else if (argExprOrTrees.second != null) {
                    flattenTokens(argExprOrTrees.second!!).trim('"')
                } else {
                    null
                }
            ) ?: return null
        val stripped = selectorText.trimStart('_')
        fun inFamily(fam: String): Boolean =
            stripped.startsWith(fam) && (stripped.length == fam.length || stripped[fam.length] !in 'a'..'z')
        return when {
            inFamily("alloc") -> "AllocFamily"
            inFamily("new") -> "NewFamily"
            inFamily("init") -> "InitFamily"
            inFamily("copy") -> "CopyFamily"
            inFamily("mutableCopy") -> "MutableCopyFamily"
            else -> "NoneFamily"
        }
    }
}
