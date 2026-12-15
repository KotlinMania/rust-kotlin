package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenTree

/*
 * Where a crate's own C is compiled and called.
 *
 * Cargo's build of a crate compiles a C source for the architectures its build script lists it for, and rustc
 * compiles a call to a C function only where the `cfg` around it holds. A port's build compiles every C file for
 * every target, so each of the two is written as a condition the C compiler tests for the target it is run for.
 */

/** A condition on the target a C compiler is run for. */
internal sealed interface CTargetCondition {
    object True : CTargetCondition

    object False : CTargetCondition

    /**
     * [expression] is a complete C preprocessor expression. Two atoms of one [exclusiveGroup] never hold together:
     * a target has one architecture and one operating system.
     */
    data class Atom(
        val expression: String,
        val exclusiveGroup: String? = null,
    ) : CTargetCondition

    data class Not(
        val inner: CTargetCondition,
    ) : CTargetCondition

    data class All(
        val terms: List<CTargetCondition>,
    ) : CTargetCondition

    data class Any(
        val terms: List<CTargetCondition>,
    ) : CTargetCondition
}

/** What the C compiler defines for each architecture Rust names in `target_arch`. */
private val C_ARCHITECTURE_EXPRESSIONS =
    mapOf(
        "aarch64" to "(defined(__aarch64__) || defined(_M_ARM64))",
        "x86_64" to "(defined(__x86_64__) || defined(_M_X64))",
        "x86" to "(defined(__i386__) || defined(_M_IX86))",
        "arm" to "(defined(__arm__) || defined(_M_ARM))",
        "wasm32" to "defined(__wasm32__)",
    )

/** What the C compiler defines for each operating system Rust names in `target_os`, where one name says it. */
private val C_OPERATING_SYSTEM_EXPRESSIONS =
    mapOf(
        "windows" to "defined(_WIN32)",
        "android" to "defined(__ANDROID__)",
        "linux" to "(defined(__linux__) && !defined(__ANDROID__))",
    )

/** The C condition for a Rust `target_arch` value, or null for one this program has no C test for. */
internal fun cArchitectureExpression(rustTargetArch: String): String? = C_ARCHITECTURE_EXPRESSIONS[rustTargetArch]

private fun architectureAtom(rustTargetArch: String): CTargetCondition.Atom? =
    C_ARCHITECTURE_EXPRESSIONS[rustTargetArch]?.let { CTargetCondition.Atom(it, exclusiveGroup = "target_arch") }

private fun operatingSystemAtom(rustTargetOs: String): CTargetCondition.Atom? =
    C_OPERATING_SYSTEM_EXPRESSIONS[rustTargetOs]?.let { CTargetCondition.Atom(it, exclusiveGroup = "target_os") }

/** Whether [term] holds wherever [other] does, by what the two say alone. */
private fun isImpliedBy(term: CTargetCondition, other: CTargetCondition): Boolean =
    when {
        term == other -> true
        term is CTargetCondition.Any ->
            other in term.terms || (other is CTargetCondition.Any && term.terms.containsAll(other.terms))
        // An atom rules out every other atom of its group.
        term is CTargetCondition.Not ->
            term.inner.let { ruledOut ->
                ruledOut is CTargetCondition.Atom && other is CTargetCondition.Atom &&
                    ruledOut.exclusiveGroup != null && ruledOut.exclusiveGroup == other.exclusiveGroup && ruledOut != other
            }
        else -> false
    }

/** [condition] with what is always true or false folded away, and no term said twice. */
internal fun simplifyCTargetCondition(condition: CTargetCondition): CTargetCondition =
    when (condition) {
        is CTargetCondition.True, is CTargetCondition.False, is CTargetCondition.Atom -> condition
        is CTargetCondition.Not ->
            when (val inner = simplifyCTargetCondition(condition.inner)) {
                is CTargetCondition.True -> CTargetCondition.False
                is CTargetCondition.False -> CTargetCondition.True
                is CTargetCondition.Not -> inner.inner
                else -> CTargetCondition.Not(inner)
            }
        is CTargetCondition.All -> {
            val terms = linkedSetOf<CTargetCondition>()
            var isFalse = false
            for (term in condition.terms.map(::simplifyCTargetCondition)) {
                when (term) {
                    is CTargetCondition.True -> {}
                    is CTargetCondition.False -> isFalse = true
                    is CTargetCondition.All -> terms += term.terms
                    else -> terms += term
                }
            }
            val atoms = terms.filterIsInstance<CTargetCondition.Atom>()
            val holdsTwoOfOneGroup =
                atoms.any { one -> one.exclusiveGroup != null && atoms.any { it != one && it.exclusiveGroup == one.exclusiveGroup } }
            // A term another term already implies says nothing more. Of two that say the same, the first is kept.
            val ordered = terms.toList()
            val needed =
                ordered.filterIndexed { index, term ->
                    ordered.withIndex().none { (other, by) ->
                        other != index && isImpliedBy(term, by) && (!isImpliedBy(by, term) || other < index)
                    }
                }
            when {
                isFalse || holdsTwoOfOneGroup || terms.any { CTargetCondition.Not(it) in terms } -> CTargetCondition.False
                needed.isEmpty() -> CTargetCondition.True
                needed.size == 1 -> needed.first()
                else -> CTargetCondition.All(needed)
            }
        }
        is CTargetCondition.Any -> {
            val terms = linkedSetOf<CTargetCondition>()
            var isTrue = false
            for (term in condition.terms.map(::simplifyCTargetCondition)) {
                when (term) {
                    is CTargetCondition.False -> {}
                    is CTargetCondition.True -> isTrue = true
                    is CTargetCondition.Any -> terms += term.terms
                    else -> terms += term
                }
            }
            // `p || (!p && q)` is `p || q`: the arms of one `cfg_if!` read this way. And `p || (p && q)` is `p`.
            val absorbed = linkedSetOf<CTargetCondition>()
            for (term in terms) {
                if (term !is CTargetCondition.All) {
                    absorbed += term
                } else if (term.terms.none { it in terms }) {
                    absorbed +=
                        simplifyCTargetCondition(
                            CTargetCondition.All(term.terms.filterNot { it is CTargetCondition.Not && it.inner in terms }),
                        )
                }
            }
            when {
                isTrue || absorbed.any { it is CTargetCondition.True || CTargetCondition.Not(it) in absorbed } -> CTargetCondition.True
                absorbed.isEmpty() -> CTargetCondition.False
                absorbed.size == 1 -> absorbed.first()
                // A term that lost a part may now be what another term rules out.
                absorbed != terms -> simplifyCTargetCondition(CTargetCondition.Any(absorbed.toList()))
                else -> CTargetCondition.Any(absorbed.toList())
            }
        }
    }

/** [condition] as a C preprocessor expression. It is simplified first; a condition that always holds has none. */
internal fun renderCTargetCondition(condition: CTargetCondition): String? {
    fun render(node: CTargetCondition, parenthesize: Boolean): String =
        when (node) {
            is CTargetCondition.True -> "1"
            is CTargetCondition.False -> "0"
            is CTargetCondition.Atom -> node.expression
            is CTargetCondition.Not -> {
                val inner = render(node.inner, parenthesize = false)
                val isOneOperand = node.inner is CTargetCondition.Atom && (inner.startsWith("(") || inner.count { it == '(' } == 1)
                if (isOneOperand) "!$inner" else "!($inner)"
            }
            is CTargetCondition.All -> node.terms.joinToString(" && ") { render(it, parenthesize = true) }.let { if (parenthesize) "($it)" else it }
            is CTargetCondition.Any -> node.terms.joinToString(" || ") { render(it, parenthesize = true) }.let { if (parenthesize) "($it)" else it }
        }
    val simplified = simplifyCTargetCondition(condition)
    return if (simplified is CTargetCondition.True) null else render(simplified, parenthesize = false)
}

/**
 * The predicate of a Rust `cfg`, as a condition C can test.
 *
 * Rust tests more than C can: a Cargo feature, `test`, an operating system no one name says. With [isExact] the
 * result is the predicate itself, or null when it turns on any such thing. Without it the result holds wherever
 * the predicate does and may hold elsewhere: a part C cannot test is left out of an `all`, and null means the
 * predicate may hold anywhere.
 */
internal fun cTargetConditionOfCfg(predicate: List<TokenTree>, isExact: Boolean): CTargetCondition? {
    val cursor = RustTokenCursor(predicate)
    if (cursor.size == 2) {
        val operator = cursor.cleanIdentAt(0)
        val group = cursor.groupAt(1, Delimiter.Parenthesis)
        if (operator != null && group != null) {
            val clauses = RustTokenCursor(group.stream().toList()).splitByTopLevelPunct(',').filter { it.isNotEmpty() }
            return when (operator) {
                "all" -> {
                    val terms = clauses.map { cTargetConditionOfCfg(it, isExact) }
                    when {
                        isExact && terms.any { it == null } -> null
                        clauses.isNotEmpty() && terms.all { it == null } -> null
                        else -> CTargetCondition.All(terms.filterNotNull())
                    }
                }
                "any" -> {
                    val terms = clauses.map { cTargetConditionOfCfg(it, isExact) }
                    if (terms.any { it == null }) null else CTargetCondition.Any(terms.filterNotNull())
                }
                // What a `not` leaves out is what its inside holds, so the inside is read exactly.
                "not" -> clauses.singleOrNull()?.let { cTargetConditionOfCfg(it, isExact = true) }?.let(CTargetCondition::Not)
                else -> null
            }
        }
    }
    if (cursor.size == 3 && cursor.punctCharAt(1) == '=') {
        val key = cursor.cleanIdentAt(0) ?: return null
        val value = (predicate[2] as? TokenTree.Literal)?.let(::unquoteCfgStringLiteral) ?: return null
        return when (key) {
            "target_arch" -> architectureAtom(value)
            "target_os" -> operatingSystemAtom(value)
            "target_vendor" -> if (value == "apple") CTargetCondition.Atom("defined(__APPLE__)") else null
            // Every target a port is built for has one byte order, which the translation is told.
            "target_endian" -> if (value == TranslationSession.cfgTargetProfile.targetEndian) CTargetCondition.True else CTargetCondition.False
            else -> null
        }
    }
    if (cursor.size == 1) {
        return when (cursor.cleanIdentAt(0)) {
            "windows" -> operatingSystemAtom("windows")
            "true" -> CTargetCondition.True
            "false" -> CTargetCondition.False
            else -> null
        }
    }
    return null
}

private val RUST_KEYWORDS_BEFORE_NOT = setOf("if", "while", "return", "match", "in", "break", "else", "yield")

/**
 * Reads where a crate's Rust names each identifier.
 *
 * A name inside the item, statement or block a `#[cfg(…)]` is written on, or inside an arm of `cfg_if!` or
 * `cfg_select!`, is named under that condition. The reading never says a name is used in fewer places than it is:
 * where the end of what an attribute covers is not plain, it is taken to end early, and what a macro is given is
 * read as named wherever the macro is called.
 */
internal class RustNameConditionScanner {
    private val everywhere = hashSetOf<String>()
    private val conditions = hashMapOf<String, LinkedHashSet<CTargetCondition>>()

    /** Reads one source file's tokens. */
    fun scan(tokens: List<TokenTree>) = walk(tokens, CTargetCondition.True)

    /** Each name that is not named everywhere, with the condition under which it is named. */
    fun result(): Map<String, CTargetCondition> {
        val out = hashMapOf<String, CTargetCondition>()
        for ((name, terms) in conditions) {
            if (name in everywhere) continue
            val condition = simplifyCTargetCondition(CTargetCondition.Any(terms.toList()))
            if (condition !is CTargetCondition.True) out[name] = condition
        }
        return out
    }

    private fun record(name: String, context: CTargetCondition) {
        if (name in everywhere) return
        if (context is CTargetCondition.True) {
            everywhere += name
            conditions.remove(name)
        } else {
            conditions.getOrPut(name) { linkedSetOf() } += context
        }
    }

    private fun recordAll(tokens: List<TokenTree>, context: CTargetCondition) {
        for (token in tokens) {
            when (token) {
                is TokenTree.Ident -> record(token.value.toString().removePrefix("r#"), context)
                is TokenTree.Group -> recordAll(token.value.stream().toList(), context)
                else -> {}
            }
        }
    }

    private fun and(context: CTargetCondition, more: List<CTargetCondition>): CTargetCondition =
        simplifyCTargetCondition(CTargetCondition.All(listOf(context) + more))

    /** The predicate of `cfg(…)` when [attribute] is one, as the tokens inside an attribute's brackets. */
    private fun cfgPredicateOf(attribute: List<TokenTree>): List<TokenTree>? {
        val cursor = RustTokenCursor(attribute)
        if (cursor.size != 2 || cursor.cleanIdentAt(0) != "cfg") return null
        return cursor.groupAt(1, Delimiter.Parenthesis)?.stream()?.toList()
    }

    /**
     * Where what an attribute before [start] covers ends: at the first `;` or `,`, or after the first block that no
     * `else` follows. An item or statement may run on past that, and then the rest is read without the attribute.
     */
    private fun extentEnd(cursor: RustTokenCursor, start: Int): Int {
        var idx = start
        while (idx < cursor.size) {
            val punct = cursor.punctCharAt(idx)
            if (punct == ';' || punct == ',') return idx + 1
            if (cursor.groupAt(idx, Delimiter.Brace) != null) {
                idx++
                if (cursor.identAt(idx) == "else") continue
                return idx
            }
            idx++
        }
        return idx
    }

    private fun walkArms(arms: List<CfgBranchArm>, context: CTargetCondition) {
        val earlier = mutableListOf<CTargetCondition>()
        for (arm in arms) {
            val predicate = arm.predicateTokens
            val own = predicate?.let { cTargetConditionOfCfg(it, isExact = false) }
            walk(arm.bodyTokens, and(context, earlier + listOfNotNull(own)))
            // An arm is taken where no earlier one is. An earlier predicate C cannot test rules nothing out.
            predicate?.let { cTargetConditionOfCfg(it, isExact = true) }?.let { earlier += CTargetCondition.Not(it) }
        }
    }

    private fun walk(tokens: List<TokenTree>, outer: CTargetCondition) {
        val cursor = RustTokenCursor(tokens)
        var context = outer
        var idx = 0
        while (idx < cursor.size) {
            if (cursor.punctCharAt(idx) == '#') {
                val inner = if (cursor.punctCharAt(idx + 1) == '!') cursor.groupAt(idx + 2, Delimiter.Bracket) else null
                if (inner != null) {
                    // An inner attribute covers the rest of what it is written in.
                    val attribute = inner.stream().toList()
                    val predicate = cfgPredicateOf(attribute)
                    if (predicate == null) {
                        recordAll(attribute, context)
                    } else {
                        cTargetConditionOfCfg(predicate, isExact = false)?.let { context = and(context, listOf(it)) }
                    }
                    idx += 3
                    continue
                }
                if (cursor.groupAt(idx + 1, Delimiter.Bracket) != null) {
                    val own = mutableListOf<CTargetCondition>()
                    var after = idx
                    while (cursor.punctCharAt(after) == '#' && cursor.groupAt(after + 1, Delimiter.Bracket) != null) {
                        val attribute = cursor.groupAt(after + 1, Delimiter.Bracket)!!.stream().toList()
                        val predicate = cfgPredicateOf(attribute)
                        if (predicate == null) {
                            recordAll(attribute, context)
                        } else {
                            cTargetConditionOfCfg(predicate, isExact = false)?.let { own += it }
                        }
                        after += 2
                    }
                    if (own.isEmpty()) {
                        idx = after
                        continue
                    }
                    val end = extentEnd(cursor, after)
                    walk(tokens.subList(after, end), and(context, own))
                    idx = end
                    continue
                }
            }
            val name = cursor.cleanIdentAt(idx)
            if (name != null && cursor.punctCharAt(idx + 1) == '!') {
                val definedName = if (name == "macro_rules") cursor.identAt(idx + 2) else null
                val group = cursor.groupAt(if (definedName == null) idx + 2 else idx + 3)
                if (group != null && name !in RUST_KEYWORDS_BEFORE_NOT) {
                    // What a macro is given is not read as Rust: a name in it is named wherever the macro is called.
                    val inside = group.stream().toList()
                    val arms =
                        when (name) {
                            "cfg_if" -> parseCfgIfArms(inside)
                            "cfg_select" -> parseCfgSelectArms(inside)
                            else -> null
                        }
                    record(name, context)
                    if (arms.isNullOrEmpty()) recordAll(inside, context) else walkArms(arms, context)
                    idx += if (definedName == null) 3 else 4
                    continue
                }
            }
            when (val token = tokens[idx]) {
                is TokenTree.Ident -> record(token.value.toString().removePrefix("r#"), context)
                is TokenTree.Group -> walk(token.value.stream().toList(), context)
                else -> {}
            }
            idx++
        }
    }
}

/**
 * The C condition under which the Rust of a crate names each identifier it does not name everywhere.
 *
 * [rustSources] is the text of every Rust file of the crate. If one cannot be read as tokens, nothing is known of
 * the names in it, and no name has a condition.
 */
internal fun rustNameCConditions(rustSources: List<String>): Map<String, String> {
    val scanner = RustNameConditionScanner()
    for (source in rustSources) {
        val tokens = lexRustTokenStreamOrNull(source)?.toList() ?: return emptyMap()
        scanner.scan(tokens)
    }
    val out = hashMapOf<String, String>()
    for ((name, condition) in scanner.result()) {
        renderCTargetCondition(condition)?.let { out[name] = it }
    }
    return out
}

private val SOURCE_ARCHITECTURE_TABLE_TYPE = "&[(&[&str],&str)]"

private fun tokensText(tokens: List<TokenTree>): String {
    val sb = StringBuilder()
    for (token in tokens) {
        when (token) {
            is TokenTree.Group -> {
                val (open, close) =
                    when (token.value.delimiter()) {
                        Delimiter.Parenthesis -> "(" to ")"
                        Delimiter.Bracket -> "[" to "]"
                        Delimiter.Brace -> "{" to "}"
                        else -> "" to ""
                    }
                sb.append(open).append(tokensText(token.value.stream().toList())).append(close)
            }
            is TokenTree.Ident -> sb.append(token.value.toString())
            is TokenTree.Punct -> sb.append(token.value.asChar())
            is TokenTree.Literal -> sb.append(token.value.toString())
        }
    }
    return sb.toString()
}

/**
 * The architectures a crate's build script compiles each of its sources for.
 *
 * A build script that chooses sources by architecture says so in a table: a constant of type
 * `&[(&[&str], &str)]`, each entry the `target_arch` values and the path of one source, where no value means every
 * architecture. That table is read, with the string constants it names. The result has the sources compiled for
 * some architectures only, by their path from the crate's root.
 *
 * A table with an entry that is not such a pair, or that names an architecture this program has no C test for, is
 * not read at all: half a table would compile a source where the crate does not.
 */
internal fun readBuildScriptSourceArchitectures(buildScript: String): Map<String, Set<String>> {
    val tokens = lexRustTokenStreamOrNull(buildScript)?.toList() ?: return emptyMap()
    val cursor = RustTokenCursor(tokens)

    data class Constant(
        val type: List<TokenTree>,
        val value: List<TokenTree>,
    )

    val constants = linkedMapOf<String, Constant>()
    var idx = 0
    while (idx < cursor.size) {
        if (cursor.identAt(idx) == "const" && cursor.punctCharAt(idx + 2) == ':') {
            val name = cursor.identAt(idx + 1)
            var equals = idx + 3
            while (equals < cursor.size && cursor.punctCharAt(equals) != '=' && cursor.punctCharAt(equals) != ';') equals++
            var end = equals
            while (end < cursor.size && cursor.punctCharAt(end) != ';') end++
            if (name != null && cursor.punctCharAt(equals) == '=' && end < cursor.size) {
                constants[name] = Constant(tokens.subList(idx + 3, equals), tokens.subList(equals + 1, end))
            }
            idx = end + 1
        } else {
            idx++
        }
    }

    fun string(expression: List<TokenTree>): String? {
        val one = expression.singleOrNull() ?: return null
        return when (one) {
            is TokenTree.Literal -> unquoteCfgStringLiteral(one)
            is TokenTree.Ident ->
                constants[one.value.toString()]
                    ?.takeIf { tokensText(it.type) == "&str" }
                    ?.value
                    ?.singleOrNull()
                    ?.let { it as? TokenTree.Literal }
                    ?.let(::unquoteCfgStringLiteral)
            else -> null
        }
    }

    val restricted = linkedMapOf<String, MutableSet<String>>()
    val everywhere = hashSetOf<String>()
    for (constant in constants.values) {
        if (tokensText(constant.type) != SOURCE_ARCHITECTURE_TABLE_TYPE) continue
        val value = RustTokenCursor(constant.value)
        val list = if (value.size == 2 && value.punctCharAt(0) == '&') value.groupAt(1, Delimiter.Bracket) else null
        val entries = list?.let { RustTokenCursor(it.stream().toList()).splitByTopLevelPunct(',').filter { entry -> entry.isNotEmpty() } } ?: continue
        val read = mutableListOf<Pair<String, List<String>>>()
        for (entry in entries) {
            val pair = (entry.singleOrNull() as? TokenTree.Group)?.value?.takeIf { it.delimiter() == Delimiter.Parenthesis }
            val parts = pair?.let { RustTokenCursor(it.stream().toList()).splitByTopLevelPunct(',').filter { part -> part.isNotEmpty() } }
            val first = parts?.getOrNull(0)?.let(::RustTokenCursor)
            val architectureList = first?.takeIf { it.size == 2 && it.punctCharAt(0) == '&' }?.groupAt(1, Delimiter.Bracket)
            val path = parts?.takeIf { it.size == 2 }?.let { string(it[1]) }
            val architectures =
                architectureList?.let { group ->
                    RustTokenCursor(group.stream().toList())
                        .splitByTopLevelPunct(',')
                        .filter { it.isNotEmpty() }
                        .map { string(it)?.takeIf { arch -> arch in C_ARCHITECTURE_EXPRESSIONS } }
                }
            if (path == null || architectures == null || architectures.any { it == null }) {
                read.clear()
                break
            }
            read += path to architectures.filterNotNull()
        }
        for ((path, architectures) in read) {
            if (architectures.isEmpty()) everywhere += path else restricted.getOrPut(path) { linkedSetOf() } += architectures
        }
    }
    return restricted.filterKeys { it !in everywhere }
}
