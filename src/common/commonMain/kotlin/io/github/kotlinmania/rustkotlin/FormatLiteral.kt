package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.rustkotlin.reused.starlark.FormatParser
import io.github.kotlinmania.rustkotlin.reused.starlark.FormatToken

internal data class FormatNamedArg(
    val name: String,
    val renderedExpr: String,
)

internal sealed interface FormatTemplatePiece {
    data class LiteralText(
        val text: String,
    ) : FormatTemplatePiece
    data class Interpolation(
        val expr: String,
        /** Whether [expr] is a string already, as the digits are that a format such as `{:x}` asks for. */
        val isText: Boolean = false,
    ) : FormatTemplatePiece
}

internal fun renderRustFormatStringToKotlin(
    rawFormatContent: String,
    positionalExprs: List<String>,
    namedExprs: List<FormatNamedArg> = emptyList(),
    identFallbackTransform: (String) -> String = ::rustIdentToKotlin,
    withSpec: (selector: String, spec: String) -> String? = { _, _ -> null },
): String {
    val parser = FormatParser(rawFormatContent)
    val pieces = mutableListOf<FormatTemplatePiece>()
    var nextAutoIndex = 0
    val namedLookup = namedExprs.associate { it.name to it.renderedExpr }

    while (true) {
        val tokenResult = parser.next()
        if (tokenResult.isFailure) {
            return renderKotlinDoubleQuotedString(rawFormatContent)
        }
        val token = tokenResult.getOrNull() ?: break
        when (token) {
            is FormatToken.Text -> {
                if (token.text.isNotEmpty()) {
                    pieces += FormatTemplatePiece.LiteralText(token.text)
                }
            }
            is FormatToken.Escape -> {
                pieces += FormatTemplatePiece.LiteralText(token.escape.asStr())
            }
            is FormatToken.Capture -> {
                val selector = token.capture.substringBefore(':').trim()
                val rawSpec = token.capture.substringAfter(':', "")
                val spec =
                    if (rawSpec.length >= 2 && rawSpec[0] == ' ' && rawSpec[1] in setOf('<', '>', '^')) {
                        rawSpec.trimEnd()
                    } else {
                        rawSpec.trim()
                    }
                val written = withSpec(selector.ifEmpty { nextAutoIndex.toString() }, spec)
                val resolvedExpr =
                    when {
                        written != null -> {
                            if (selector.isEmpty()) nextAutoIndex++
                            written
                        }
                        selector.isEmpty() -> {
                            val idx = nextAutoIndex++
                            positionalExprs.getOrNull(idx) ?: "arg$idx"
                        }
                        selector.all { it.isDigit() } -> {
                            val idx = selector.toIntOrNull() ?: 0
                            positionalExprs.getOrNull(idx) ?: "arg$idx"
                        }
                        else -> {
                            namedLookup[selector] ?: identFallbackTransform(selector)
                        }
                    }
                pieces += FormatTemplatePiece.Interpolation(resolvedExpr, isText = written != null)
            }
        }
    }

    val hasNestedQuotes =
        pieces.any { piece ->
            piece is FormatTemplatePiece.Interpolation && piece.expr.contains('"')
        }
    if (hasNestedQuotes) {
        if (pieces.isEmpty()) return "\"\""
        return pieces
            .mapIndexed { index, piece ->
                when (piece) {
                    is FormatTemplatePiece.LiteralText -> renderKotlinDoubleQuotedString(piece.text)
                    is FormatTemplatePiece.Interpolation -> formatPlusConcatPiece(piece.expr, isFirst = index == 0 && !piece.isText)
                }
            }.joinToString(" + ")
    }

    val sb = StringBuilder("\"")
    for (index in pieces.indices) {
        when (val piece = pieces[index]) {
            is FormatTemplatePiece.LiteralText -> {
                sb.append(escapeKotlinStringContent(piece.text))
            }
            is FormatTemplatePiece.Interpolation -> {
                val nextLiteral = (pieces.getOrNull(index + 1) as? FormatTemplatePiece.LiteralText)?.text
                val nextContinuesIdent =
                    nextLiteral?.firstOrNull()?.let { ch ->
                        ch.isLetterOrDigit() || ch == '_'
                    } ?: false
                when {
                    piece.expr == "true" || piece.expr == "false" -> {
                        sb.append(piece.expr)
                    }
                    isSimpleKotlinIdentifier(piece.expr) && !nextContinuesIdent -> {
                        sb.append('$').append(piece.expr)
                    }
                    else -> {
                        sb.append("\${").append(piece.expr).append('}')
                    }
                }
            }
        }
    }
    sb.append('"')
    return sb.toString()
}

internal fun renderKotlinDoubleQuotedString(text: String): String =
    "\"${escapeKotlinStringContent(text)}\""

internal fun escapeKotlinStringContent(text: String): String =
    buildString(text.length + 8) {
        for (ch in text) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '$' -> append("\\$")
                else -> {
                    if (ch.code < 0x20) {
                        val hex = ch.code.toString(16).padStart(4, '0')
                        append("\\u").append(hex)
                    } else {
                        append(ch)
                    }
                }
            }
        }
    }

private val KOTLIN_HARD_KEYWORDS: Set<String>
    get() = activeRules().map("kotlinHardKeywordEscapes").keys

private fun isSimpleKotlinIdentifier(expr: String): Boolean {
    if (expr.isEmpty()) return false
    if (expr in KOTLIN_HARD_KEYWORDS) return false
    val first = expr.first()
    if (!(first.isLetter() || first == '_')) return false
    return expr.all { it.isLetterOrDigit() || it == '_' }
}

private fun isPlainKotlinStringLiteral(expr: String): Boolean {
    if (expr.length < 2 || !expr.startsWith("\"") || !expr.endsWith("\"")) return false
    var i = 1
    while (i < expr.length - 1) {
        val ch = expr[i]
        if (ch == '\\') {
            if (i + 1 >= expr.length - 1) return false
            i += 2
            continue
        }
        if (ch == '"' || ch == '$') return false
        i++
    }
    return true
}

private fun isObviouslyStringTypedKotlinExpr(expr: String): Boolean {
    var s = expr.trim()
    while (s.length >= 2 && s.startsWith("(") && s.endsWith(")") && KotlinTokenWalker.hasOuterBalancedParens(s)) {
        s = s.substring(1, s.length - 1).trim()
    }
    if (isPlainKotlinStringLiteral(s)) return true
    val elvisIdx = s.lastIndexOf("?:")
    if (elvisIdx > 0 && isPlainKotlinStringLiteral(s.substring(elvisIdx + 2).trim())) return true
    if (s.startsWith("if ") || s.startsWith("if(")) {
        val elseIdx = s.lastIndexOf(" else ")
        if (elseIdx > 0) {
            val thenPart =
                s
                    .substring(s.indexOf(')') + 1, elseIdx)
                    .trim()
                    .removeSurrounding("{", "}")
                    .trim()
            val elsePart =
                s
                    .substring(elseIdx + 6)
                    .trim()
                    .removeSurrounding("{", "}")
                    .trim()
            if (isPlainKotlinStringLiteral(thenPart) && isPlainKotlinStringLiteral(elsePart)) return true
        }
    }
    return false
}

private fun formatPlusConcatPiece(
    expr: String,
    isFirst: Boolean,
): String {
    val trimmed = expr.trim()
    if (isPlainKotlinStringLiteral(trimmed)) {
        return trimmed
    }
    if (!isFirst || isObviouslyStringTypedKotlinExpr(trimmed)) {
        return if (isSimpleKotlinIdentifier(trimmed)) trimmed else "($trimmed)"
    }
    return "($trimmed).toString()"
}

internal fun renderRustFormatAsKotlinTemplate(
    rawFormatContent: String,
    positionalExprs: List<String>,
    namedExprs: Map<String, String> = emptyMap(),
    identFallbackTransform: (String) -> String = ::rustIdentToKotlin,
    withSpec: (selector: String, spec: String) -> String? = { _, _ -> null },
): String =
    renderRustFormatStringToKotlin(
        rawFormatContent = rawFormatContent,
        positionalExprs = positionalExprs,
        namedExprs = namedExprs.map { (k, v) -> FormatNamedArg(k, v) },
        identFallbackTransform = identFallbackTransform,
        withSpec = withSpec,
    )
