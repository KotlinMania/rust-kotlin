package io.github.kotlinmania.rustkotlin

/**
 * What a format such as `{:#06x}`, `{:+05}`, or `{:_>6}` asks of an integer: alignment, sign, base, and padding.
 */
internal class IntegerFormat private constructor(
    private val fillChar: Char,
    private val align: Char?,
    private val sign: Char?,
    private val hasPrefix: Boolean,
    private val fillsWithZeros: Boolean,
    private val width: Int,
    private val base: Char?,
) {
    /** The text of [value], an atomic Kotlin expression of the integer type [type], or null where it is no integer. */
    fun textOf(value: String, type: String): String? {
        val unsigned = UNSIGNED[type] ?: return null
        if (base != null && sign != '+' && align == null) {
            val radix = RADIXES.getValue(base.lowercaseChar())
            val plain = if (unsigned.isEmpty()) "$value.toString($radix)" else "$value.$unsigned().toString($radix)"
            val digits = if (base == 'X') "$plain.uppercase()" else plain
            val prefix = if (hasPrefix) "0${base.lowercaseChar()}" else ""
            val filled = if (fillsWithZeros && width > prefix.length) "$digits.padStart(${width - prefix.length}, '0')" else digits
            val whole = if (hasPrefix) "\"$prefix\" + $filled" else filled
            return when {
                fillsWithZeros || width == 0 -> whole
                hasPrefix -> "($whole).padStart($width)"
                else -> "$whole.padStart($width)"
            }
        }
        val coreText =
            if (base != null) {
                val radix = RADIXES.getValue(base.lowercaseChar())
                val plain = if (unsigned.isEmpty()) "$value.toString($radix)" else "$value.$unsigned().toString($radix)"
                val digits = if (base == 'X') "$plain.uppercase()" else plain
                val prefix = if (hasPrefix) "0${base.lowercaseChar()}" else ""
                if (hasPrefix) "\"$prefix\" + $digits" else digits
            } else {
                val isSigned = type in SIGNED_TO_LONG
                val toLongMethod = SIGNED_TO_LONG[type]
                when {
                    !isSigned -> {
                        val digits =
                            if (fillsWithZeros && width > (if (sign == '+') 1 else 0)) {
                                val padW = width - (if (sign == '+') 1 else 0)
                                "$value.toString().padStart($padW, '0')"
                            } else {
                                "$value.toString()"
                            }
                        if (sign == '+') "\"+\" + $digits" else digits
                    }
                    fillsWithZeros && width > 0 -> {
                        val longExpr = if (toLongMethod.isNullOrEmpty()) value else "$value.$toLongMethod()"
                        val posSign = if (sign == '+') "+" else ""
                        "$longExpr.let { v -> val neg = v < 0L; val padW = if (neg || ${sign == '+'}) ${(width - 1).coerceAtLeast(0)} else $width; val d = (if (neg) 0uL - v.toULong() else v.toULong()).toString().padStart(padW, '0'); (if (neg) \"-\" else \"$posSign\") + d }"
                    }
                    sign == '+' -> {
                        val longExpr = if (toLongMethod.isNullOrEmpty()) value else "$value.$toLongMethod()"
                        "$longExpr.let { v -> (if (v >= 0L) \"+\" else \"\") + v.toString() }"
                    }
                    else -> "$value.toString()"
                }
            }
        val needsAtom = '+' in coreText || ' ' in coreText
        val atom = if (needsAtom) "($coreText)" else coreText
        return when {
            width <= 0 -> coreText
            align == '<' -> if (fillChar == ' ') "$atom.padEnd($width)" else "$atom.padEnd($width, ${kotlinCharLiteral(fillChar)})"
            align == '>' || (align == null && !fillsWithZeros) ->
                if (fillChar == ' ') "$atom.padStart($width)" else "$atom.padStart($width, ${kotlinCharLiteral(fillChar)})"
            align == '^' -> {
                val fillStr = renderKotlinDoubleQuotedString(fillChar.toString())
                "$atom.let { s -> val p = ($width - s.length).coerceAtLeast(0); val l = p / 2; $fillStr.repeat(l) + s + $fillStr.repeat(p - l) }"
            }
            else -> coreText
        }
    }

    private fun kotlinCharLiteral(ch: Char): String =
        when (ch) {
            '\'' -> "'\\''"
            '\\' -> "'\\\\'"
            '\n' -> "'\\n'"
            '\r' -> "'\\r'"
            '\t' -> "'\\t'"
            else -> "'$ch'"
        }

    companion object {
        private val SPEC = Regex("(?:(.)?([<>^]))?([+-]?)(#?)(0?)([0-9]*)([xXbo]?)")
        private val RADIXES = mapOf('x' to 16, 'b' to 2, 'o' to 8)

        /** The digits of a negative integer are those of its bits, so it is read as the unsigned one. */
        private val UNSIGNED =
            mapOf(
                "UByte" to "",
                "UShort" to "",
                "UInt" to "",
                "ULong" to "",
                "Usize" to "toULong",
                "Byte" to "toUByte",
                "Short" to "toUShort",
                "Int" to "toUInt",
                "Long" to "toULong",
                "Isize" to "toUsize().toULong",
                "CChar" to "toUByte",
                "CSchar" to "toUByte",
                "CUchar" to "toUByte",
                "CShort" to "toUShort",
                "CUshort" to "toUShort",
                "CInt" to "toUInt",
                "CUint" to "toUInt",
                "CLong" to "toCUlong().toULong",
                "CUlong" to "toULong",
                "CLonglong" to "toULong",
                "CUlonglong" to "toULong",
            )

        private val SIGNED_TO_LONG =
            mapOf(
                "Byte" to "toLong",
                "Short" to "toLong",
                "Int" to "toLong",
                "Long" to "",
                "Isize" to "toLong",
                "CChar" to "toLong",
                "CSchar" to "toLong",
                "CShort" to "toLong",
                "CInt" to "toLong",
                "CLong" to "toLong",
                "CLonglong" to "toLong",
            )

        fun of(spec: String): IntegerFormat? {
            if (spec.isEmpty()) return null
            val parts = SPEC.matchEntire(spec)?.groupValues ?: return null
            val fill = parts[1].singleOrNull() ?: ' '
            val align = parts[2].singleOrNull()
            val sign = parts[3].singleOrNull()
            val hasPrefix = parts[4].isNotEmpty()
            val fillsWithZeros = align == null && parts[5].isNotEmpty()
            val width = parts[6].toIntOrNull() ?: 0
            val base = parts[7].singleOrNull()
            if (align == null && sign == null && !hasPrefix && !fillsWithZeros && width == 0 && base == null) {
                return null
            }
            return IntegerFormat(
                fillChar = fill,
                align = align,
                sign = sign,
                hasPrefix = hasPrefix,
                fillsWithZeros = fillsWithZeros,
                width = width,
                base = base,
            )
        }
    }
}
