package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.parse2

/**
 * Extracts the direct superclass constructor call and openness flag declared on a struct via a
 * configured wrapper macro attribute rule (such as `#[unsafe(super(NSObject))]`).
 */
internal fun extractRuleDrivenSuperClass(
    attrs: List<Attribute>,
    emitter: KotlinJ2KEmitter,
): Pair<String, Boolean>? {
    for (rule in activeRules().classSuperAttrRules) {
        val superAttr = rule.superAttr ?: continue
        val tokens = extractAttrParenTokens(attrs, superAttr) ?: continue
        val firstSuperTokens = takeFirstCommaArg(tokens.clone().toList())
        if (firstSuperTokens.isEmpty()) continue
        val parsedSuper =
            parse2(SynType.Companion::parse, TokenStream.fromTokenTrees(firstSuperTokens))
                .getOrNull()
        val renderedSuper =
            parsedSuper?.let { emitter.renderType(it, selfTypeName = null) }
                ?: RustTokenCursor(firstSuperTokens)
                    .identAt(0)
                    ?.let(::rustTypeIdentToKotlin)
                ?: continue
        val ctorText =
            rule.superCtorTemplate?.render { key ->
                if (key == "super") renderedSuper else null
            } ?: "$renderedSuper()"
        return ctorText to rule.forceOpenClass
    }
    return null
}

/**
 * Renders the Kotlin method body for a bodyless `impl` method annotated by a configured external
 * method rule (such as `#[unsafe(method(startCaptureWithDescriptor:error:_))]` inside
 * `extern_methods!`). Returns `null` if no rule matches or the method already has a body.
 */
internal fun KotlinJ2KEmitter.renderRuleDrivenExternMethodBody(
    item: ImplItem.Fn,
    selfTypeName: String?,
    bodyIndent: String,
): String? =
    renderRuleDrivenExternMethodBody(
        attrs = item.attrs,
        sig = item.sig,
        block = item.block,
        selfTypeName = selfTypeName,
        bodyIndent = bodyIndent,
    )

internal fun KotlinJ2KEmitter.renderRuleDrivenExternMethodBody(
    attrs: List<Attribute>,
    sig: Signature,
    block: Block,
    selfTypeName: String?,
    bodyIndent: String,
): String? {
    if (block.stmts.isNotEmpty()) return null
    for (rule in activeRules().implExternMethodRules) {
        val methodTokens = extractAttrParenTokens(attrs, rule.methodAttr) ?: continue
        val rawSelector = flattenSelectorTokens(methodTokens.clone().toList())
        if (rawSelector.isEmpty()) continue

        val isErrorOut =
            rule.errorSelectorSuffix.isNotEmpty() && rawSelector.endsWith(rule.errorSelectorSuffix)
        val selector = if (isErrorOut) rawSelector.removeSuffix("_") else rawSelector

        val explicitSelfReceiver =
            sig.inputs
                .toList()
                .any { it is FnArg.Receiver }
        val typedParams = currentSourceParameterTypes.entries.toList()
        val useFirstParamAsInstanceReceiver =
            !explicitSelfReceiver && selfTypeName == null && typedParams.isNotEmpty()
        val hasReceiver = explicitSelfReceiver || useFirstParamAsInstanceReceiver
        val receiverExpr = if (useFirstParamAsInstanceReceiver) typedParams.first().key else "this"
        val effectiveParams = if (useFirstParamAsInstanceReceiver) typedParams.drop(1) else typedParams
        val firstTypedHead =
            effectiveParams
                .firstOrNull()
                ?.value
                ?.let { unwrapSynType(it) as? SynType.Path }
                ?.path
                ?.lastIdentText()
        val isInit = !hasReceiver && firstTypedHead == rule.initParamType

        val renderedCall =
            renderExternMethodDispatchCall(
                rule = rule,
                selector = selector,
                hasReceiver = hasReceiver,
                receiverExpr = receiverExpr,
                isInit = isInit,
                isErrorOut = isErrorOut,
                owner = selfTypeName?.headKotlinTypePath().orEmpty(),
                ret = currentEnclosingReturnRenderedType ?: "Unit",
                paramNames = effectiveParams.map { it.key },
            )
        registerExternMethodRuntimeImports(rule.runtimeCrate, rule.runtimeSubpkg, rule.runtimeFunctions, renderedCall)
        return "{\n$bodyIndent    $renderedCall\n$bodyIndent}"
    }
    return null
}

/**
 * Renders an expression/statement macro invocation matching `exprExternDispatchMacros`
 * (such as `msg_send!`, `sel!`, `class!`, and `__class_inner!`).
 */
internal fun KotlinJ2KEmitter.renderRuleDrivenExternExprMacro(
    mac: Macro,
    indent: String,
    selfTypeName: String?,
): String? {
    val macroName = mac.path.lastIdentText() ?: return null
    val rule = activeRules().exprExternDispatchMacroRulesByName[macroName] ?: return null
    val rendered =
        when (rule.mode) {
            "selector" -> {
                val firstArgTrees = takeFirstCommaArg(mac.tokens.clone().toList())
                val selectorText =
                    evaluateCompileTimeMacroString(firstArgTrees)
                        ?: unquoteMacroArg(flattenSelectorTokens(firstArgTrees).trim())
                if (selectorText.isEmpty()) return null
                rule.callTemplate?.render { key -> if (key == "selector") selectorText else null }
            }
            "class_lookup" -> {
                val firstArgTrees = takeFirstCommaArg(mac.tokens.clone().toList())
                val className =
                    evaluateCompileTimeMacroString(firstArgTrees)
                        ?: unquoteMacroArg(flattenSelectorTokens(firstArgTrees).trim())
                if (className.isEmpty()) return null
                rule.callTemplate?.render { key -> if (key == "name") className else null }
            }
            "message_send" -> renderRuleDrivenMessageSend(rule, mac, indent, selfTypeName)
            else -> null
        } ?: return null
    registerExternMethodRuntimeImports(rule.runtimeCrate, rule.runtimeSubpkg, rule.runtimeFunctions, rendered)
    return rendered
}

private fun KotlinJ2KEmitter.renderRuleDrivenMessageSend(
    rule: DeclarativeExprExternDispatchMacroRule,
    mac: Macro,
    indent: String,
    selfTypeName: String?,
): String? {
    val commaArgs = RustTokenCursor.splitMacroArguments(mac.tokens.clone())
    if (commaArgs.size < 2) return null
    val recvTrees = commaArgs[0]
    val recvCursor = RustTokenCursor(recvTrees)
    var isSuper = false
    var superClassExpr = "null"
    val receiverExpr: String
    if (recvCursor.size == 2 && recvCursor.identAt(0) == "super" && recvCursor.groupAt(1, Delimiter.Parenthesis) != null) {
        val superParts = RustTokenCursor.splitMacroArguments(recvCursor.groupAt(1, Delimiter.Parenthesis)!!.stream())
        if (superParts.isEmpty()) return null
        isSuper = true
        receiverExpr = parseAndRenderTokenStreamAsExpr(TokenStream.fromTokenTrees(superParts[0]), indent, selfTypeName)
        if (superParts.size >= 2) {
            superClassExpr = parseAndRenderTokenStreamAsExpr(TokenStream.fromTokenTrees(superParts[1]), indent, selfTypeName)
        }
    } else {
        receiverExpr = parseAndRenderTokenStreamAsExpr(TokenStream.fromTokenTrees(recvTrees), indent, selfTypeName)
    }

    val restArgs = commaArgs.drop(1)
    val selectorBuilder = StringBuilder()
    val renderedArgs = ArrayList<String>()
    if (restArgs.size == 1 && findFirstSingleColonIndex(restArgs[0]) == null) {
        selectorBuilder.append(flattenSelectorTokens(restArgs[0]).trim())
    } else {
        for (argTrees in restArgs) {
            val colonIdx = findFirstSingleColonIndex(argTrees) ?: return null
            val labelTokens = argTrees.subList(0, colonIdx)
            val labelText = flattenSelectorTokens(labelTokens).trim()
            selectorBuilder.append(labelText).append(':')
            val valTokens = argTrees.subList(colonIdx + 1, argTrees.size)
            val isUnderscorePlaceholder =
                valTokens.singleOrNull()?.let { it is TokenTree.Ident && it.value.toString() == "_" } == true
            if (valTokens.isNotEmpty() && !isUnderscorePlaceholder) {
                val savedExpected = currentExpectedParseTargetType
                currentExpectedParseTargetType = null
                renderedArgs +=
                    try {
                        parseAndRenderTokenStreamAsExpr(TokenStream.fromTokenTrees(valTokens), indent, selfTypeName)
                    } finally {
                        currentExpectedParseTargetType = savedExpected
                    }
            }
        }
    }
    val selectorText = unquoteMacroArg(selectorBuilder.toString())
    if (selectorText.isEmpty()) return null

    val expectedRet = currentExpectedParseTargetType?.trim()
    val isUnit = expectedRet == "Unit"
    val typedRet = expectedRet?.takeIf { !isUnit && it.isNotEmpty() && it != "*" && !it.contains("uninferred") }
    val template =
        if (isSuper) {
            when {
                isUnit -> rule.superUnitCallTemplate ?: rule.superUntypedCallTemplate
                typedRet != null -> rule.superTypedCallTemplate ?: rule.superUntypedCallTemplate
                else -> rule.superUntypedCallTemplate ?: rule.superTypedCallTemplate
            }
        } else {
            when {
                isUnit -> rule.unitCallTemplate ?: rule.untypedCallTemplate
                typedRet != null -> rule.typedCallTemplate ?: rule.untypedCallTemplate
                else -> rule.untypedCallTemplate ?: rule.typedCallTemplate
            }
        } ?: return null
    val argsPrefix = if (renderedArgs.isEmpty()) "" else ", ${renderedArgs.joinToString(", ")}"
    return template.render { key ->
        when (key) {
            "receiver" -> receiverExpr
            "superClass" -> superClassExpr
            "selector" -> selectorText
            "ret" -> typedRet ?: "Any?"
            "argsPrefix" -> argsPrefix
            else -> null
        }
    }
}

private fun findFirstSingleColonIndex(trees: List<TokenTree>): Int? {
    val cursor = RustTokenCursor(trees)
    for (idx in 0 until cursor.size) {
        if (cursor.isSingleColonAt(idx)) return idx
    }
    return null
}

private fun unquoteMacroArg(raw: String): String =
    if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) {
        raw.substring(1, raw.length - 1)
    } else {
        raw
    }

private fun renderExternMethodDispatchCall(
    rule: DeclarativeImplExternMethodMacroRule,
    selector: String,
    hasReceiver: Boolean,
    receiverExpr: String = "this",
    isInit: Boolean,
    isErrorOut: Boolean,
    owner: String,
    ret: String,
    paramNames: List<String>,
): String {
    val template =
        when {
            hasReceiver && isErrorOut -> rule.instanceErrorCallTemplate
            hasReceiver && ret == "Unit" -> rule.instanceUnitCallTemplate
            hasReceiver -> rule.instanceCallTemplate
            isInit && isErrorOut -> rule.initErrorCallTemplate
            isInit -> rule.initCallTemplate
            isErrorOut -> rule.classErrorCallTemplate
            ret == "Unit" -> rule.classUnitCallTemplate
            else -> rule.classCallTemplate
        }
    val (okRet, errRet) = extractResultTypeArgs(ret)
    val argsPrefix = if (paramNames.isEmpty()) "" else ", ${paramNames.joinToString(", ")}"
    val firstArg = paramNames.firstOrNull().orEmpty()
    val restArgsPrefix = if (paramNames.size <= 1) "" else ", ${paramNames.drop(1).joinToString(", ")}"
    val rendered =
        template.render { key ->
            when (key) {
                "owner" -> owner
                "selector" -> selector
                "ret" -> ret
                "okRet" -> okRet
                "errRet" -> errRet
                "argsPrefix" -> argsPrefix
                "firstArg" -> firstArg
                "restArgsPrefix" -> restArgsPrefix
                else -> null
            }
        }
    return if (hasReceiver && receiverExpr != "this") {
        rendered.replace("(this, ", "($receiverExpr, ")
    } else {
        rendered
    }
}

private fun KotlinJ2KEmitter.registerExternMethodRuntimeImports(
    runtimeCrate: String,
    runtimeSubpkg: String,
    runtimeFunctions: Set<String>,
    renderedCall: String,
) {
    val crateNs =
        headerContext.crateNamespaces[runtimeCrate]
            ?.trim()
            ?.removeSuffix(".")
            ?.takeIf { it.isNotEmpty() }
            ?: "io.github.kotlinmania.${runtimeCrate.replace('-', '_').lowercase()}"
    val runtimePkg = if (runtimeSubpkg.isEmpty()) crateNs else "$crateNs.$runtimeSubpkg"
    for (fnSym in runtimeFunctions) {
        if (renderedCall.contains("$fnSym(") || renderedCall.contains("$fnSym<")) {
            CoreIntrinsicLowering.registerCoreImport(this, "$runtimePkg.$fnSym")
        }
    }
}

private fun extractAttrParenTokens(
    attrs: List<Attribute>,
    targetAttr: String,
): TokenStream? {
    for (attr in attrs) {
        val meta = attr.meta as? Meta.List ?: continue
        if (meta.path.isIdent(targetAttr)) {
            return meta.tokens.clone()
        }
        if (meta.path.isIdent("unsafe")) {
            val cursor = RustTokenCursor(meta.tokens.clone().toList())
            if (cursor.identAt(0) == targetAttr) {
                cursor.groupAt(1)?.let { return it.stream() }
            }
        }
    }
    return null
}

private fun takeFirstCommaArg(trees: List<TokenTree>): List<TokenTree> {
    val out = ArrayList<TokenTree>()
    for (tt in trees) {
        if (tt is TokenTree.Punct && tt.value.asChar() == ',') break
        out += tt
    }
    return out
}

private fun flattenSelectorTokens(trees: List<TokenTree>): String =
    buildString {
        for (tt in trees) {
            when (tt) {
                is TokenTree.Ident -> append(tt.value.toString().removePrefix("r#"))
                is TokenTree.Punct -> append(tt.value.asChar())
                is TokenTree.Literal -> append(tt.value.toString())
                is TokenTree.Group -> append(flattenSelectorTokens(tt.value.stream().toList()))
            }
        }
    }

private fun extractResultTypeArgs(renderedReturn: String): Pair<String, String> {
    val openIdx = renderedReturn.indexOf('<')
    val closeIdx = renderedReturn.lastIndexOf('>')
    if (openIdx < 0 || closeIdx <= openIdx) return "Unit" to "NSError"
    val inner = renderedReturn.substring(openIdx + 1, closeIdx)
    val parts = splitTopLevelGenericArgs(inner)
    val okType = parts.getOrNull(0)?.trim()?.ifEmpty { "Unit" } ?: "Unit"
    val errType = parts.getOrNull(1)?.trim()?.ifEmpty { "NSError" } ?: "NSError"
    return okType to errType
}

private fun splitTopLevelGenericArgs(text: String): List<String> {
    val result = ArrayList<String>()
    var angleDepth = 0
    var parenDepth = 0
    var start = 0
    for (i in text.indices) {
        when (text[i]) {
            '<' -> angleDepth++
            '>' -> if (angleDepth > 0) angleDepth--
            '(' -> parenDepth++
            ')' -> if (parenDepth > 0) parenDepth--
            ',' ->
                if (angleDepth == 0 && parenDepth == 0) {
                    result += text.substring(start, i)
                    start = i + 1
                }
        }
    }
    result += text.substring(start)
    return result
}
