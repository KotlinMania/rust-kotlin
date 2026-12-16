package io.github.kotlinmania.rustkotlin

internal enum class KotlinDeclarationKind { TYPE, OBJECT, FUNCTION, PROPERTY, TYPE_ALIAS, CONSTRUCTOR }

/** One parameter of a function or a primary constructor, with the offsets an edit needs. */
internal class KotlinParameter(
    val modifiers: List<String>,
    val name: String,
    val type: String,
    val default: String?,
    val start: Int,
    val typeEnd: Int,
    val end: Int,
) {
    val isProperty: Boolean get() = "val" in modifiers || "var" in modifiers
    val typeKey: String = type.filterNot(Char::isWhitespace)
}

/**
 * A declaration in Kotlin the translator has written: its header in parts, its members, and where the header starts.
 * [keyword] is `class`, `interface`, `object`, `fun`, `val`, `var`, `typealias` or `constructor`.
 */
internal class KotlinDeclaration(
    val kind: KotlinDeclarationKind,
    val keyword: String,
    val name: String,
    val modifiers: List<String>,
    val documentation: String,
    val start: Int,
    val typeParameters: String = "",
    val receiver: String = "",
    val parameters: List<KotlinParameter>? = null,
    val parametersStart: Int = -1,
    val constructorModifiers: List<String> = emptyList(),
    val type: String? = null,
    val superTypes: List<String> = emptyList(),
    val constraints: String = "",
    val hasExpressionBody: Boolean = false,
    val members: List<KotlinDeclaration> = emptyList(),
) {
    val visibility: String? = modifiers.firstOrNull { it in VISIBILITIES }

    /** What tells this declaration from the others of its scope: a function's parameter types are part of it. */
    val id: String =
        when (kind) {
            KotlinDeclarationKind.FUNCTION, KotlinDeclarationKind.CONSTRUCTOR ->
                "fun ${receiver.filterNot(Char::isWhitespace)}.$name(${parameters.orEmpty().joinToString(",") { it.typeKey }})"
            KotlinDeclarationKind.PROPERTY -> "val ${receiver.filterNot(Char::isWhitespace)}.$name"
            else -> "type $name"
        }

    companion object {
        val VISIBILITIES: Set<String> = setOf("public", "internal", "private", "protected")
    }
}

/**
 * Reads the declarations of Kotlin source as the translator writes it. A declaration ends at the line break after
 * which the text is back at its own column, so a body without braces needs no grammar of expressions.
 */
internal class KotlinDeclarationReader(
    source: String,
) : KotlinTokenWalker(source) {
    fun declarations(): List<KotlinDeclaration> = read(0, tokens.size)

    private fun read(from: Int, limit: Int): List<KotlinDeclaration> {
        val out = mutableListOf<KotlinDeclaration>()
        var at = from
        while (true) {
            val docs = mutableListOf<String>()
            while (at < limit && isTriviaToken(tokens[at])) {
                (tokens[at] as? KotlinLexToken.BlockComment)?.takeIf { it.rawText.startsWith("/**") }?.let { docs += it.rawText }
                at++
            }
            if (at >= limit) return out
            val column = tokens[at].column
            val first = skipLeadingAnnotations(at, limit)
            var keywordAt = first
            val modifiers = mutableListOf<String>()
            while (identTextAt(keywordAt) in MODIFIERS) {
                modifiers += identTextAt(keywordAt)!!
                keywordAt = skipLeadingAnnotations(keywordAt + 1, limit)
            }
            if (identTextAt(keywordAt) == "fun" && identTextAt(nextNonTriviaIndex(keywordAt + 1, limit)) == "interface") {
                modifiers += "fun"
                keywordAt = nextNonTriviaIndex(keywordAt + 1, limit)
            }
            val end = endOfDeclaration(keywordAt, limit, column)
            if (first < limit) {
                val header = Header(modifiers, docs.lastOrNull().orEmpty(), tokens[first].start, keywordAt, end)
                when (identTextAt(keywordAt)) {
                    "class", "interface", "object" -> out += readType(header)
                    "fun" -> readFunction(header)?.let { out += it }
                    "val", "var" -> readProperty(header)?.let { out += it }
                    "typealias" ->
                        out +=
                            KotlinDeclaration(
                                KotlinDeclarationKind.TYPE_ALIAS,
                                "typealias",
                                identTextAt(nextNonTriviaIndex(keywordAt + 1, end)).orEmpty(),
                                modifiers,
                                header.documentation,
                                header.start,
                            )
                    "constructor" -> readSecondaryConstructor(header)?.let { out += it }
                }
            }
            at = maxOf(end, at + 1)
        }
    }

    private class Header(
        val modifiers: List<String>,
        val documentation: String,
        val start: Int,
        val keywordAt: Int,
        val end: Int,
    )

    private fun endOfDeclaration(from: Int, limit: Int, column: Int): Int {
        var depth = 0
        var at = from
        while (at < limit) {
            when (anyPunctAt(at)) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                else ->
                    if (depth == 0 && tokens[at] is KotlinLexToken.Newline) {
                        val next = skipAllWhitespace(at + 1)
                        if (next >= limit || tokens[next].column <= column) return at
                    }
            }
            if (depth < 0) return at
            at++
        }
        return limit
    }

    private fun textBetween(from: Int, until: Int): String =
        if (from >= until) "" else source.substring(tokens[from].start, tokens[until - 1].end).trim()

    /** The first token from [from] outside every bracket that [stop] accepts, or [limit]. */
    private inline fun seek(from: Int, limit: Int, stop: (Int) -> Boolean): Int {
        var round = 0
        var angle = 0
        for (at in from until limit) {
            val punct = punctAt(at)
            if (round == 0 && angle == 0 && stop(at)) return at
            when (punct) {
                '(', '[', '{' -> round++
                ')', ']', '}' -> round--
                '<' -> angle++
                '>' -> if (angle > 0) angle--
            }
        }
        return limit
    }

    private fun typeParametersAt(at: Int, limit: Int): Pair<String, Int> {
        if (punctAt(at) != '<') return "" to at
        val close = findMatchingTypeAngleToken(at)
        if (close < 0) return "" to at
        return textBetween(at, close + 1) to nextNonTriviaIndex(close + 1, limit)
    }

    private fun readParameters(open: Int): List<KotlinParameter> {
        val close = findMatchingParenToken(open)
        val out = mutableListOf<KotlinParameter>()
        var from = open + 1
        while (from < close) {
            val comma = seek(from, close) { punctAt(it) == ',' }
            val first = skipLeadingAnnotations(from, comma)
            var at = first
            val modifiers = mutableListOf<String>()
            while (at < comma && punctAt(nextNonTriviaIndex(at + 1, comma)) != ':') {
                identTextAt(at)?.let { modifiers += it }
                at = nextNonTriviaIndex(at + 1, comma)
            }
            if (at < comma) {
                val typeAt = nextNonTriviaIndex(nextNonTriviaIndex(at + 1, comma) + 1, comma)
                val equals = seek(typeAt, comma) { punctAt(it) == '=' }
                val typeLast = previousNonTriviaIndex(equals)
                out +=
                    KotlinParameter(
                        modifiers = modifiers,
                        name = tokens[at].rawText,
                        type = textBetween(typeAt, typeLast + 1),
                        default = if (equals < comma) textBetween(equals + 1, comma) else null,
                        start = tokens[first].start,
                        typeEnd = tokens[typeLast].end,
                        end = tokens[previousNonTriviaIndex(comma)].end,
                    )
            }
            from = comma + 1
        }
        return out
    }

    private fun readFunction(header: Header): KotlinDeclaration? {
        val end = header.end
        val (typeParameters, receiverAt) = typeParametersAt(nextNonTriviaIndex(header.keywordAt + 1, end), end)
        val open =
            seek(receiverAt, end) { at -> punctAt(at) == '(' && identTextAt(previousNonTriviaIndex(at)) != null }
                .takeIf { it < end } ?: return null
        val nameAt = previousNonTriviaIndex(open)
        val close = findMatchingParenToken(open)
        var at = nextNonTriviaIndex(close + 1, end)
        var type: String? = null
        if (punctAt(at) == ':') {
            val typeAt = nextNonTriviaIndex(at + 1, end)
            at = seek(typeAt, end) { punctAt(it) == '{' || punctAt(it) == '=' || identTextAt(it) == "where" }
            type = textBetween(typeAt, at)
        }
        val bodyAt = if (identTextAt(at) == "where") seek(at, end) { punctAt(it) == '{' || punctAt(it) == '=' } else at
        return KotlinDeclaration(
            kind = KotlinDeclarationKind.FUNCTION,
            keyword = "fun",
            name = tokens[nameAt].rawText,
            modifiers = header.modifiers,
            documentation = header.documentation,
            start = header.start,
            typeParameters = typeParameters,
            receiver = textBetween(receiverAt, nameAt).removeSuffix("."),
            parameters = readParameters(open),
            parametersStart = tokens[open].start,
            type = type,
            constraints = textBetween(at, bodyAt),
            hasExpressionBody = punctAt(bodyAt) == '=',
        )
    }

    private fun readProperty(header: Header): KotlinDeclaration? {
        val end = header.end
        val (typeParameters, receiverAt) = typeParametersAt(nextNonTriviaIndex(header.keywordAt + 1, end), end)
        val stop = seek(receiverAt, end) { punctAt(it) == ':' || punctAt(it) == '=' || tokens[it] is KotlinLexToken.Newline || identTextAt(it) == "by" }
        val nameAt = previousNonTriviaIndex(stop)
        if (nameAt < receiverAt || identTextAt(nameAt) == null) return null
        val type =
            if (stop < end && punctAt(stop) == ':') {
                val typeAt = nextNonTriviaIndex(stop + 1, end)
                textBetween(typeAt, seek(typeAt, end) { punctAt(it) == '=' || tokens[it] is KotlinLexToken.Newline || identTextAt(it) in ACCESSORS })
            } else {
                null
            }
        return KotlinDeclaration(
            kind = KotlinDeclarationKind.PROPERTY,
            keyword = identTextAt(header.keywordAt)!!,
            name = tokens[nameAt].rawText,
            modifiers = header.modifiers,
            documentation = header.documentation,
            start = header.start,
            typeParameters = typeParameters,
            receiver = textBetween(receiverAt, nameAt).removeSuffix("."),
            type = type,
        )
    }

    private fun readSecondaryConstructor(header: Header): KotlinDeclaration? {
        val open = nextNonTriviaIndex(header.keywordAt + 1, header.end)
        if (punctAt(open) != '(') return null
        return KotlinDeclaration(
            kind = KotlinDeclarationKind.CONSTRUCTOR,
            keyword = "constructor",
            name = "constructor",
            modifiers = header.modifiers,
            documentation = header.documentation,
            start = header.start,
            parameters = readParameters(open),
            parametersStart = tokens[open].start,
        )
    }

    private fun readType(header: Header): KotlinDeclaration {
        val end = header.end
        val keyword = identTextAt(header.keywordAt)!!
        var at = nextNonTriviaIndex(header.keywordAt + 1, end)
        val declared = identTextAt(at)
        if (declared != null) at = nextNonTriviaIndex(at + 1, end)
        val (typeParameters, afterTypeParameters) = typeParametersAt(at, end)
        at = afterTypeParameters
        val constructorModifiers = mutableListOf<String>()
        while (identTextAt(at) in MODIFIERS || identTextAt(at) == "constructor") {
            constructorModifiers += identTextAt(at)!!
            at = nextNonTriviaIndex(at + 1, end)
        }
        var parameters: List<KotlinParameter>? = null
        var parametersStart = -1
        if (punctAt(at) == '(') {
            parameters = readParameters(at)
            parametersStart = tokens[at].start
            at = nextNonTriviaIndex(findMatchingParenToken(at) + 1, end)
        }
        val superTypes = mutableListOf<String>()
        if (punctAt(at) == ':') {
            at = nextNonTriviaIndex(at + 1, end)
            val stop = seek(at, end) { punctAt(it) == '{' || identTextAt(it) == "where" }
            while (at < stop) {
                val comma = seek(at, stop) { punctAt(it) == ',' }
                // A superclass call and a delegate are the implementation's; the type is the header's.
                val typeEnd = seek(at, comma) { punctAt(it) == '(' || identTextAt(it) == "by" }
                superTypes += textBetween(at, typeEnd)
                at = nextNonTriviaIndex(comma + 1, stop)
            }
            at = stop
        }
        val bodyAt = if (identTextAt(at) == "where") seek(at, end) { punctAt(it) == '{' } else at
        return KotlinDeclaration(
            kind = if (keyword == "object") KotlinDeclarationKind.OBJECT else KotlinDeclarationKind.TYPE,
            keyword = keyword,
            name = declared ?: "Companion",
            modifiers = header.modifiers,
            documentation = header.documentation,
            start = header.start,
            typeParameters = typeParameters,
            parameters = parameters,
            parametersStart = parametersStart,
            constructorModifiers = constructorModifiers,
            superTypes = superTypes,
            constraints = textBetween(at, bodyAt),
            members = if (punctAt(bodyAt) == '{') read(bodyAt + 1, findMatchingBraceEndToken(bodyAt) - 1) else emptyList(),
        )
    }

    private companion object {
        val ACCESSORS = setOf("by", "get", "set")
        val MODIFIERS =
            (
                "public internal private protected open abstract sealed final data value inner enum annotation companion override " +
                    "operator infix inline tailrec suspend external const lateinit expect actual noinline crossinline vararg"
            ).split(' ').toSet()
    }
}
