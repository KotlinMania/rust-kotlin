package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.serderive.internals.RenameRule
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.Visibility

public class KotlinNamingPolicy {
    public fun toValueIdentifier(raw: String, preserveScreamingSnake: Boolean = false): String {
        val cleaned = raw.removePrefix("r#").trim()
        if (cleaned.isEmpty() || cleaned == "_") return "unused"
        if (cleaned == "self") return "this"
        if (cleaned == "Self") return "Self"

        if (TranslationSession.rawAbiMode) {
            val safeIdent = if (cleaned.first().isDigit()) "v$cleaned" else cleaned
            val nonStub = sanitizeStubWord(safeIdent)
            return escapeKotlinHardKeyword(nonStub)
        }

        if (preserveScreamingSnake && isScreamingSnakeCase(cleaned)) {
            return sanitizeStubWord(cleaned)
        }

        val hasLower = cleaned.any { it.isLowerCase() }
        val hasUpper = cleaned.any { it.isUpperCase() }
        val hasUnderscore = cleaned.contains('_')

        val converted =
            when {
                !hasUnderscore && hasLower && !cleaned.first().isUpperCase() -> cleaned
                !hasUnderscore && !hasLower && hasUpper -> cleaned.lowercase()
                !hasUnderscore && cleaned.first().isUpperCase() ->
                    RenameRule.CamelCase.applyToVariant(cleaned)
                else -> {
                    val normalizedInput = normalizeMixedUnderscoreSegments(cleaned)
                    RenameRule.CamelCase.applyToField(normalizedInput)
                }
            }.ifEmpty { "unused" }

        val cleanConverted = if (preserveScreamingSnake) converted else converted.replace("_", "").ifEmpty { "unused" }
        val safeIdent = if (cleanConverted.first().isDigit()) "v$cleanConverted" else cleanConverted
        val nonStub = sanitizeStubWord(safeIdent)
        return escapeKotlinHardKeyword(nonStub)
    }

    public fun toConstIdentifier(raw: String): String {
        val cleaned = raw.removePrefix("r#").trim()
        if (cleaned.isEmpty() || cleaned.all { it == '_' }) return "UNUSED_CONST"
        if (TranslationSession.rawAbiMode) {
            val safeConst = if (cleaned.first().isDigit()) "C_$cleaned" else cleaned
            return escapeKotlinHardKeyword(sanitizeConstStubWord(safeConst))
        }
        if (isScreamingSnakeCase(cleaned)) {
            return sanitizeConstStubWord(cleaned)
        }
        val segments = cleaned.split('_').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return "UNUSED_CONST"
        val screamingSegments =
            segments.map { seg ->
                if (seg.all { it.isUpperCase() || it.isDigit() }) {
                    seg
                } else if (seg.all { it.isLowerCase() || it.isDigit() }) {
                    seg.uppercase()
                } else {
                    buildString(seg.length + 4) {
                        for ((idx, ch) in seg.withIndex()) {
                            if (idx > 0 && ch.isUpperCase()) {
                                val prev = seg[idx - 1]
                                val nextIsLower = idx + 1 < seg.length && seg[idx + 1].isLowerCase()
                                if (prev.isLowerCase() || (prev.isUpperCase() && nextIsLower)) {
                                    append('_')
                                }
                            }
                            append(ch.uppercaseChar())
                        }
                    }
                }
            }
        val joined = screamingSegments.joinToString("_").ifEmpty { "UNUSED_CONST" }
        val safeConst = if (joined.first().isDigit()) "C_$joined" else joined
        return sanitizeConstStubWord(safeConst)
    }

    public fun toTypeIdentifier(raw: String): String =
        toTypeIdentifier(raw, allowRawAbi = true)

    public fun toTypeIdentifier(raw: String, allowRawAbi: Boolean): String {
        val cleaned = raw.removePrefix("r#").trim()
        if (cleaned.isEmpty() || cleaned == "_") return "Any"
        PRIMITIVE_AND_BUILTIN_TYPE_MAP[cleaned]?.let { return it }
        if (TranslationSession.rawAbiMode && allowRawAbi) {
            val safeType = if (cleaned.first().isDigit()) "T$cleaned" else cleaned
            return escapeKotlinHardKeyword(sanitizeStubWord(safeType))
        }

        val hasUnderscore = cleaned.contains('_')
        val converted =
            if (!hasUnderscore && cleaned.first().isUpperCase()) {
                if (cleaned.all { it.isUpperCase() || it.isDigit() } && cleaned.length > 2) {
                    cleaned.first() + cleaned.substring(1).lowercase()
                } else {
                    cleaned
                }
            } else {
                val normalizedInput = normalizeMixedUnderscoreSegments(cleaned)
                RenameRule.PascalCase.applyToField(normalizedInput)
            }.replace("_", "").ifEmpty { "GeneratedType" }

        val safeType = if (converted.first().isDigit()) "T$converted" else converted
        return PRIMITIVE_AND_BUILTIN_TYPE_MAP[safeType] ?: sanitizeStubWord(safeType)
    }

    private fun sanitizeStubWord(ident: String): String =
        activeRules().map("valueStubWordReplacements")[ident.lowercase()] ?: ident

    private fun sanitizeConstStubWord(ident: String): String =
        activeRules().map("constStubWordReplacements")[ident.uppercase()] ?: ident

    /** Whether [raw], the name of a member of a type, is that of a constant that begins with a number: `_65537`. */
    internal fun isNumberedConstant(raw: String): Boolean = raw.length > 1 && raw[0] == '_' && raw[1].isDigit() && raw.none { it.isLowerCase() }

    internal fun isScreamingSnakeCase(s: String): Boolean {
        var hasUpper = false
        for (ch in s) {
            if (ch.isLowerCase()) return false
            if (ch.isUpperCase()) hasUpper = true
            if (!(ch.isUpperCase() || ch.isDigit() || ch == '_')) return false
        }
        return hasUpper && !s.startsWith('_') && !s.endsWith('_') && "__" !in s
    }

    private fun normalizeMixedUnderscoreSegments(s: String): String {
        val segments = s.split('_').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return "unused"
        return segments.joinToString("_") { seg ->
            if (seg.all { it.isUpperCase() || it.isDigit() }) {
                seg.lowercase()
            } else {
                buildString(seg.length) {
                    for ((idx, ch) in seg.withIndex()) {
                        if (idx > 0 && ch.isUpperCase() && !seg[idx - 1].isUpperCase()) {
                            append('_')
                        }
                        append(ch.lowercaseChar())
                    }
                }
            }
        }
    }

    private fun escapeKotlinHardKeyword(ident: String): String =
        KOTLIN_KEYWORD_REPLACEMENTS[ident] ?: ident

    public companion object {
        public val Default: KotlinNamingPolicy = KotlinNamingPolicy()

        private val PRIMITIVE_AND_BUILTIN_TYPE_MAP: Map<String, String>
            get() = activeRules().map("primitiveAndBuiltinTypes")

        private val KOTLIN_KEYWORD_REPLACEMENTS: Map<String, String>
            get() = activeRules().map("kotlinHardKeywordEscapes")
    }
}

internal fun rustIdentToKotlin(raw: String, preserveScreamingSnake: Boolean = false): String =
    KotlinNamingPolicy.Default.toValueIdentifier(raw, preserveScreamingSnake)

internal fun rustValueIdentToKotlin(raw: String): String =
    KotlinNamingPolicy.Default.toValueIdentifier(raw, preserveScreamingSnake = false)

internal fun rustFunctionIdentToKotlin(raw: String): String =
    KotlinNamingPolicy.Default.toValueIdentifier(raw, preserveScreamingSnake = false)

internal fun rustMethodIdentToKotlin(raw: String): String =
    KotlinNamingPolicy.Default.toValueIdentifier(raw, preserveScreamingSnake = false)

internal data class LocalInherentMethod(
    val kotlinName: String,
    val signature: Signature?,
)

/**
 * Assigns names only when distinct Rust receiver methods on a local owner
 * have the same Kotlin spelling. Declarations and calls use the original
 * Rust name to select the same spelling regardless of source order.
 */
internal fun KotlinJ2KEmitter.resolveLocalInherentMethod(ownerType: String?, rawMethod: String): LocalInherentMethod? {
    val head = ownerType?.headKotlinTypePath()?.takeIf { it.isNotEmpty() } ?: return null
    if ('.' in head && head.substringBeforeLast('.') != headerContext.packageName) return null
    val owner = resolveTypeAliasOwnerName(head.substringAfterLast('.'))
    if (owner !in inspector.attachableTypeNames) return null

    val ownerImpls =
        file.items.filterIsInstance<Item.Impl>().filter { impl ->
            !itemHasDocOnlyCfg(impl) &&
                unwrapSynType(impl.selfType).unqualifiedPath()?.singleSegment()?.let { rustTypeIdentToKotlin(it.cleanIdent()) } == owner
        }
    fun receiverMethods(impl: Item.Impl): List<ImplItem.Fn> =
        impl.items.filterIsInstance<ImplItem.Fn>().filter { it.sig.hasSelfReceiver() && !implItemHasDocOnlyCfg(it) }

    val members = ownerImpls.filter { it.traitPath == null }.flatMap(::receiverMethods)
    val sourceName = rawMethod.removePrefix("r#")
    val normalizedName = rustMethodIdentToKotlin(sourceName)
    val nameGroups = members.groupBy { rustMethodIdentToKotlin(it.sig.cleanFnName()) }
    val collisions = nameGroups[normalizedName]?.groupBy { it.sig.cleanFnName() } ?: return null
    if (collisions.size < 2 || sourceName !in collisions) return null

    val occupied = ownerImpls.flatMap(::receiverMethods).mapTo(hashSetOf()) { rustMethodIdentToKotlin(it.sig.cleanFnName()) }
    for ((base, declarations) in nameGroups.entries.sortedBy { it.key }) {
        val bySource = declarations.groupBy { it.sig.cleanFnName() }
        if (bySource.size < 2) continue
        val ordered =
            bySource.keys.sortedWith(
                compareBy<String> { name -> bySource.getValue(name).all { it.vis is Visibility.Inherited } }
                    .thenBy { it != base }
                    .thenBy { it.count { ch -> ch == '_' } }
                    .thenBy { it },
            )
        var suffix = 0
        for ((index, original) in ordered.withIndex()) {
            var kotlinName = base
            if (index > 0) {
                do {
                    suffix++
                    kotlinName = "$base$suffix"
                } while (!occupied.add(kotlinName))
            }
            if (original == sourceName) {
                return LocalInherentMethod(kotlinName, bySource.getValue(original).singleOrNull()?.sig)
            }
        }
    }
    return null
}

internal fun rustFieldIdentToKotlin(raw: String): String {
    val ident = KotlinNamingPolicy.Default.toValueIdentifier(raw, preserveScreamingSnake = false)
    if (TranslationSession.rawAbiMode || TranslationSession.finalStructs) {
        return activeRules().map("rawAbiFieldRenames")[ident] ?: ident
    }
    return ident
}

public fun rustModuleIdentToKotlin(raw: String): String {
    val cleaned = raw.removePrefix("r#").trim().removePrefix("__")
    if (cleaned == "private") return "priv"
    val prevRaw = TranslationSession.rawAbiMode
    TranslationSession.rawAbiMode = false
    return try {
        KotlinNamingPolicy.Default.toValueIdentifier(cleaned, preserveScreamingSnake = false).lowercase()
    } finally {
        TranslationSession.rawAbiMode = prevRaw
    }
}

internal fun rustConstIdentToKotlin(raw: String): String =
    KotlinNamingPolicy.Default.toConstIdentifier(raw)

internal fun rustTypeIdentToKotlin(raw: String): String =
    KotlinNamingPolicy.Default.toTypeIdentifier(raw)

internal fun tupleFieldPropertyName(index: Int, arity: Int): String =
    when {
        arity <= 1 && index == 0 -> "value"
        else -> "field$index"
    }

internal fun defaultInitializerForType(kotlinType: String): String {
    if (kotlinType == "CChar") return if (TranslationSession.rawAbiMode) "0" else "0u"
    activeRules().groupedMap("defaultTypeInitializers")[kotlinType.removePrefix("kotlin.")]?.let { return it }
    if (isConstRawPointerRenderedType(kotlinType)) return "ConstPtr(0L)"
    if (isMutRawPointerRenderedType(kotlinType)) return "MutPtr(0L)"
    if (kotlinType.endsWith("?") || kotlinType in TranslationSession.crateOptionFnTypes) return "null"
    for ((prefix, initExpr) in activeRules().prefixDefaultTypeInitializers) {
        if (kotlinType.startsWith(prefix)) return initExpr
    }
    TranslationSession.crateTypeAliasDefaults[kotlinType]?.let { return it }
    if (TranslationSession.rawAbiMode || TranslationSession.finalStructs) {
        return if (kotlinType == "Any") "Unit" else "$kotlinType()"
    }
    return "null as $kotlinType"
}
