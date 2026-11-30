package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Meta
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
): String? {
    if (item.block.stmts.isNotEmpty()) return null
    for (rule in activeRules().implExternMethodRules) {
        val methodTokens = extractAttrParenTokens(item.attrs, rule.methodAttr) ?: continue
        val rawSelector = flattenSelectorTokens(methodTokens.clone().toList())
        if (rawSelector.isEmpty()) continue

        val isErrorOut =
            rule.errorSelectorSuffix.isNotEmpty() && rawSelector.endsWith(rule.errorSelectorSuffix)
        val selector = if (isErrorOut) rawSelector.removeSuffix("_") else rawSelector

        val hasReceiver =
            item.sig.inputs
                .toList()
                .any { it is FnArg.Receiver }
        val typedParams = currentSourceParameterTypes.entries.toList()
        val firstTypedHead =
            typedParams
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
                isInit = isInit,
                isErrorOut = isErrorOut,
                owner = selfTypeName?.headKotlinTypePath().orEmpty(),
                ret = currentEnclosingReturnRenderedType ?: "Unit",
                paramNames = typedParams.map { it.key },
            )
        registerExternMethodRuntimeImports(rule, renderedCall)
        return "{\n$bodyIndent    $renderedCall\n$bodyIndent}"
    }
    return null
}

private fun renderExternMethodDispatchCall(
    rule: DeclarativeImplExternMethodMacroRule,
    selector: String,
    hasReceiver: Boolean,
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
    return template.render { key ->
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
}

private fun KotlinJ2KEmitter.registerExternMethodRuntimeImports(
    rule: DeclarativeImplExternMethodMacroRule,
    renderedCall: String,
) {
    val crateNs =
        headerContext.crateNamespaces[rule.runtimeCrate]
            ?.trim()
            ?.removeSuffix(".")
            ?.takeIf { it.isNotEmpty() }
            ?: "io.github.kotlinmania.${rule.runtimeCrate.replace('-', '_').lowercase()}"
    val runtimePkg = if (rule.runtimeSubpkg.isEmpty()) crateNs else "$crateNs.${rule.runtimeSubpkg}"
    for (fnSym in rule.runtimeFunctions) {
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
