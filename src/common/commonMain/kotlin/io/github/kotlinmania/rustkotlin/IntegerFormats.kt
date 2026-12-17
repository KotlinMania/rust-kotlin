package io.github.kotlinmania.rustkotlin

/** What a format such as `{:#06x}` asks of an integer: the base of its digits and how many characters they fill. */
internal class IntegerFormat private constructor(
    private val hasPrefix: Boolean,
    private val fillsWithZeros: Boolean,
    private val width: Int,
    private val base: Char,
) {
    /** The text of [value], an atomic Kotlin expression of the integer type [type], or null where it is no integer. */
    fun textOf(value: String, type: String): String? {
        val unsigned = UNSIGNED[type] ?: return null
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

    companion object {
        private val SPEC = Regex("(#?)(0?)([0-9]*)([xXbo])")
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
                "CLonglong" to "toULong",
                "CUlonglong" to "toULong",
            )

        fun of(spec: String): IntegerFormat? {
            val parts = SPEC.matchEntire(spec)?.groupValues ?: return null
            return IntegerFormat(hasPrefix = parts[1].isNotEmpty(), fillsWithZeros = parts[2].isNotEmpty(), width = parts[3].toIntOrNull() ?: 0, base = parts[4].single())
        }
    }
}
