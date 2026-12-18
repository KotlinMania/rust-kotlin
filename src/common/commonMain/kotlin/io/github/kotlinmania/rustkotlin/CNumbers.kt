package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Block
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.ExprList
import io.github.kotlinmania.syn.Stmt
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.token.As
import io.github.kotlinmania.syn.token.Paren

/**
 * One of C's number types. In Rust `c_int` is another name for `i32`, and one is taken where the other is asked for. The
 * library has a type of its own for each, so the translator writes the conversion that the Rust does not need, and calls on an
 * `Int` what `i32` has.
 */
internal class CNumber(
    val kind: NumericKind,
    val rustName: String,
    val kotlinName: String,
    /** C's own name for it. */
    val cType: String,
    /** What it is in Rust on a target whose `long` has 64 bits. */
    private val rustKind: NumericKind,
) {
    val isUnsigned: Boolean get() = rustKind in UNSIGNED_KINDS

    val isFloat: Boolean get() = rustKind == NumericKind.F32 || rustKind == NumericKind.F64

    /** Whether C has it in another width on another target. */
    val isLong: Boolean get() = kind == NumericKind.C_LONG || kind == NumericKind.C_ULONG

    /** Zero, as the Kotlin of any file writes it that imports the conversion. */
    val zero: String get() = "${if (isFloat) {
        "0.0"
    } else if (isUnsigned) {
        "0u"
    } else {
        "0"
    }}.to$kotlinName()"

    fun rustKindOn(profile: CfgTargetProfile): NumericKind {
        if (!isLong || hasLongOf64Bits(profile)) return rustKind
        return if (isUnsigned) NumericKind.U32 else NumericKind.I32
    }
}

private val UNSIGNED_KINDS = setOf(NumericKind.U8, NumericKind.U16, NumericKind.U32, NumericKind.U64)

private val C_NUMBERS: List<CNumber> =
    listOf(
        CNumber(NumericKind.C_CHAR, "c_char", "CChar", "char", NumericKind.I8),
        CNumber(NumericKind.C_SCHAR, "c_schar", "CSchar", "signed char", NumericKind.I8),
        CNumber(NumericKind.C_UCHAR, "c_uchar", "CUchar", "unsigned char", NumericKind.U8),
        CNumber(NumericKind.C_SHORT, "c_short", "CShort", "short", NumericKind.I16),
        CNumber(NumericKind.C_USHORT, "c_ushort", "CUshort", "unsigned short", NumericKind.U16),
        CNumber(NumericKind.C_INT, "c_int", "CInt", "int", NumericKind.I32),
        CNumber(NumericKind.C_UINT, "c_uint", "CUint", "unsigned int", NumericKind.U32),
        CNumber(NumericKind.C_LONG, "c_long", "CLong", "long", NumericKind.I64),
        CNumber(NumericKind.C_ULONG, "c_ulong", "CUlong", "unsigned long", NumericKind.U64),
        CNumber(NumericKind.C_LONGLONG, "c_longlong", "CLonglong", "long long", NumericKind.I64),
        CNumber(NumericKind.C_ULONGLONG, "c_ulonglong", "CUlonglong", "unsigned long long", NumericKind.U64),
        CNumber(NumericKind.C_FLOAT, "c_float", "CFloat", "float", NumericKind.F32),
        CNumber(NumericKind.C_DOUBLE, "c_double", "CDouble", "double", NumericKind.F64),
    )

/** The functions that make one of C's numbers of another number: `toCInt` and the rest. */
internal val C_CONVERSIONS: List<String> = C_NUMBERS.map { "to${it.kotlinName}" }

private val MEMBER_C_CONVERSIONS_BY_KIND: Map<NumericKind, Set<String>> =
    mapOf(
        NumericKind.C_CHAR to C_CONVERSIONS.toSet(),
        NumericKind.C_SCHAR to setOf("toCChar", "toCSchar", "toCUchar", "toCInt"),
        NumericKind.C_UCHAR to setOf("toCChar", "toCSchar", "toCUchar", "toCInt"),
        NumericKind.C_SHORT to setOf("toCShort", "toCUshort", "toCInt"),
        NumericKind.C_USHORT to setOf("toCShort", "toCUshort", "toCInt"),
        NumericKind.C_INT to setOf("toCInt", "toCUint", "toCLong", "toCUlong", "toCLonglong", "toCUlonglong"),
        NumericKind.C_UINT to setOf("toCInt", "toCUint", "toCLong", "toCUlong", "toCLonglong", "toCUlonglong"),
        NumericKind.C_LONG to setOf("toCInt", "toCLong", "toCUlong", "toCLonglong"),
        NumericKind.C_ULONG to setOf("toCUint", "toCLong", "toCUlong", "toCUlonglong"),
        NumericKind.C_LONGLONG to setOf("toCLong", "toCLonglong", "toCUlonglong"),
        NumericKind.C_ULONGLONG to setOf("toCUlong", "toCLonglong", "toCUlonglong"),
        NumericKind.C_FLOAT to setOf("toCFloat", "toCDouble"),
        NumericKind.C_DOUBLE to setOf("toCFloat", "toCDouble"),
    )

internal fun hasMemberNumericConversion(sourceKind: NumericKind?, methodName: String): Boolean {
    if (sourceKind == null) return false
    return when (methodName) {
        "toUsize", "toIsize" ->
            sourceKind == NumericKind.USIZE || sourceKind == NumericKind.ISIZE || sourceKind.isOfC
        else -> methodName in MEMBER_C_CONVERSIONS_BY_KIND[sourceKind].orEmpty()
    }
}

internal fun KotlinJ2KEmitter.recordNumericConversionCall(
    methodName: String,
    emittedCall: String,
    sourceKind: NumericKind?,
) {
    if (methodName != "toUsize" && methodName != "toIsize" && methodName !in C_CONVERSIONS) return
    if (hasMemberNumericConversion(sourceKind, methodName)) {
        memberResolvedConversionCalls.getOrPut(methodName) { hashSetOf() }.add(emittedCall)
    } else {
        extensionResolvedConversionMethods += methodName
    }
}

private val C_NUMBERS_BY_KIND: Map<NumericKind, CNumber> = C_NUMBERS.associateBy(CNumber::kind)

private val C_NUMBERS_BY_NAME: Map<String, CNumber> = C_NUMBERS.associateBy(CNumber::rustName) + C_NUMBERS.associateBy(CNumber::kotlinName)

/** The names that a port of `libc` has for C's number types, and what the library has for them. */
internal val C_NAMES_OF_DEPENDENCIES: Map<String, String> =
    C_NUMBERS.associate { it.kotlinName to it.kotlinName } + mapOf("SizeT" to "Usize", "SsizeT" to "Isize")

/** The layout in `PrimitiveLayouts` of each of C's number types, by the library's name for the type. */
internal val C_NUMBER_LAYOUTS: Map<String, String> = C_NUMBERS.associate { it.kotlinName to it.kind.name }

/** C's number type named [name], as Rust or as the library names it. */
internal fun cNumberNamed(name: String): CNumber? = C_NUMBERS_BY_NAME[name]

/** The number type of C's that this is the kind of, and null for one of Rust's own. */
internal val NumericKind.cNumber: CNumber? get() = C_NUMBERS_BY_KIND[this]

/** The name that Rust has for this number type. */
internal val NumericKind.rustName: String get() = cNumber?.rustName ?: name.lowercase()

internal val NumericKind.isOfC: Boolean get() = this in C_NUMBERS_BY_KIND

/** The kind that Rust has for this one on the target of [profile]: `I32` for a `c_int`, and itself for a kind of Rust's. */
internal fun NumericKind.inRust(profile: CfgTargetProfile): NumericKind = cNumber?.rustKindOn(profile) ?: this

private fun hasLongOf64Bits(profile: CfgTargetProfile): Boolean =
    profile.pointerWidth == 64 && profile.targetOs != "windows" && profile.targetFamilies?.contains("windows") != true

/**
 * Whether the name of C's number type [number] is here that of an alias of the crate's, and not of `core::ffi`'s own type.
 *
 * The file tells it by what it imports, where `libc`'s name is written as the library's type too. Another module of the crate
 * may have an alias by the name that is not meant here.
 */
internal fun KotlinJ2KEmitter.crateHasItsOwn(number: CNumber): Boolean {
    if (!headerContext.rawAbiMode &&
        headerContext.projectNamespace == FfiInteropCollector.resolveLibcNamespace(headerContext)
    ) {
        return false
    }
    val leaves = mutableListOf<UseLeaf>()
    inspector.allUseItems.forEach { collectUseLeaves(it.tree, emptyList(), leaves) }
    val imported = leaves.firstOrNull { (it.alias ?: it.segments.last()).removePrefix("r#") == number.rustName }
    if (imported != null) return imported.segments.first() != "libc" && (imported.segments.first() !in setOf("core", "std") || imported.segments.getOrNull(1) !in setOf("ffi", "os"))
    val module = currentSubpackageString()
    return listOf(number.rustName, number.kotlinName).any {
        it in inspector.typeAliasTargets || (module.isNotEmpty() && "$module.$it" in headerContext.crateNumericTypeKinds)
    }
}

/** The value that stands for none in a place of the type [kotlinType], as the name of it is meant in this file. */
internal fun KotlinJ2KEmitter.defaultOfType(kotlinType: String): String {
    val number = cNumberNamed(kotlinType) ?: return defaultInitializerForType(kotlinType)
    return if (crateHasItsOwn(number)) defaultInitializerForType(requireNotNull(numericKindToPureTypeName(number.rustKindOn(activeCfgProfile)))) else number.zero
}

/** [digits], whose value is [value], as the C number type [number]. */
internal fun cNumberLiteral(
    number: CNumber,
    digits: String,
    value: ULong?,
): String {
    val suffix =
        when {
            number.isUnsigned -> if (value != null && value > UInt.MAX_VALUE) "uL" else "u"
            value != null && value > Long.MAX_VALUE.toULong() -> "uL"
            value != null && value > Int.MAX_VALUE.toUInt() -> "L"
            else -> ""
        }
    return "$digits$suffix.to${number.kotlinName}()"
}

/** What Rust has for the integer type of C's named [name] on the target, as `i32` for `c_int`, and null for any other type. */
internal fun rustIntegerOfC(name: String): String? =
    cNumberNamed(name)
        ?.takeUnless { it.isFloat }
        ?.rustKindOn(TranslationSession.cfgTargetProfile)
        ?.name
        ?.lowercase()

/** Whether a value of the one kind is written with a conversion where the other is wanted, though they are one type in Rust. */
private fun areOneInRustOnly(
    given: NumericKind?,
    wanted: NumericKind?,
): Boolean = given != null && wanted != null && given != wanted && (given.isOfC || wanted.isOfC)

/** [rendered] for [expr], as the number type [wanted] where one of the two is C's and the other is not. */
internal fun KotlinJ2KEmitter.acrossC(
    expr: Expr,
    rendered: String,
    wanted: NumericKind?,
    selfTypeName: String?,
): String {
    if (!areOneInRustOnly(inferExprNumericKind(expr, selfTypeName), wanted)) return rendered
    return coerceRenderedNumericExpr(expr, rendered, requireNotNull(wanted))
}

/**
 * [expr], an `if`, a `match` or a block, with the conversion to [wanted] written in each of its ends that is of C's type
 * while [wanted] is not, or the other way round. Null where there is none.
 */
internal fun KotlinJ2KEmitter.withEndsAcrossC(
    expr: Expr,
    wanted: NumericKind,
    selfTypeName: String?,
): Expr? {
    var isChanged = false
    val type = wanted.rustName
    val written =
        expr.withEnds { end ->
            if (!areOneInRustOnly(inferExprNumericKind(end, selfTypeName), wanted)) return@withEnds end
            isChanged = true
            Expr.Cast(emptyList(), end, As.default(), requireNotNull(parseRustTypeOrNull(type)))
        }
    return written.takeIf { isChanged && it !is Expr.Cast }
}

private fun Expr.withEnds(change: (Expr) -> Expr): Expr =
    when (this) {
        is Expr.If -> copy(thenBranch = thenBranch.withEnd(change), elseBranch = elseBranch?.let { it.copy(expr = it.expr.withEnds(change)) })
        is Expr.Match -> copy(arms = arms.map { it.copy(body = it.body.withEnds(change)) })
        is Expr.BlockExpr -> copy(block = block.withEnd(change))
        is Expr.Unsafe -> copy(block = block.withEnd(change))
        is Expr.Paren -> copy(expr = expr.withEnds(change))
        else -> change(this)
    }

private fun Block.withEnd(change: (Expr) -> Expr): Block {
    val end = stmts.lastOrNull() as? Stmt.ExprStmt ?: return this
    if (end.semiToken != null) return this
    return copy(stmts = stmts.dropLast(1) + end.copy(expr = end.expr.withEnds(change)))
}

private fun KotlinJ2KEmitter.rustNameOf(number: CNumber): String = number.rustKindOn(activeCfgProfile).name.lowercase()

/**
 * [call] on a C number, as the call on the number of Rust's that it is: `(x as i32).count_ones()` for `x.count_ones()`.
 * The library gives C's types the operators and the conversions, and the rest only to Rust's.
 */
internal fun KotlinJ2KEmitter.onRustNumber(
    call: Expr.MethodCall,
    selfTypeName: String?,
): Expr.MethodCall? {
    if (call.method.cleanIdent() !in activeRules().words("methodsOfRustNumbers")) return null
    val number = inferExprNumericKind(call.receiver, selfTypeName)?.cNumber ?: return null
    val targetRustName = rustNameOf(number)
    val unwrappedReceiver = unwrapParenOrGroupExpr(call.receiver)
    if (unwrappedReceiver is Expr.Cast &&
        (unwrappedReceiver.ty as? SynType.Path)?.path?.lastCleanIdent() == targetRustName
    ) {
        return null
    }
    val ofRust = Expr.Cast(emptyList(), call.receiver, As.default(), requireNotNull(parseRustTypeOrNull(targetRustName)))
    return call.copy(receiver = Expr.Paren(emptyList(), Paren.default(), ofRust))
}

/** A function of a C number type, as the one of Rust's number: `i32::from(x) as c_int` for `c_int::from(x)`. */
internal fun KotlinJ2KEmitter.onRustNumber(
    call: Expr.Call,
    selfTypeName: String?,
): Expr? {
    val path = unwrapParenOrGroupExpr(call.func) as? Expr.Path ?: return null
    val function =
        path.path.segments
            .last()
            ?.cleanIdent() ?: return null
    val makesOne = function in activeRules().words("makersOfRustNumbers")
    val mayMakeOne = function in activeRules().words("fallibleMakersOfRustNumbers")
    if (!makesOne && !mayMakeOne && function !in activeRules().words("methodsOfRustNumbers")) return null
    val kind = PrimitiveNumericOpCatalog.extractPrimitiveOwnerRawName(path.path, path.qself)?.let(::rustPrimitivePathNameToKind) ?: return null
    if (function == "default" && call.args.isEmpty()) return parseRustExpr("0 as ${path.path.cleanIdentStrings().dropLast(1).joinToString("::")}").takeIf { path.qself == null }
    val number = kind.cNumber ?: return if (mayMakeOne) ofRustNumber(call, selfTypeName) else null
    val ofRust = call.copy(func = parseRustExpr("${rustNameOf(number)}::$function"))
    return when {
        makesOne -> Expr.Cast(emptyList(), ofRust, As.default(), requireNotNull(parseRustTypeOrNull("core::ffi::${number.rustName}")))
        mayMakeOne -> (parseRustExpr("x.map(|number| number as core::ffi::${number.rustName})") as Expr.MethodCall).copy(receiver = ofRust)
        else -> ofRust
    }
}

/** `u8::try_from(x as i32)` for `u8::try_from(x)` of a `c_int`. */
private fun KotlinJ2KEmitter.ofRustNumber(
    call: Expr.Call,
    selfTypeName: String?,
): Expr? {
    val given = call.args.toList().singleOrNull() ?: return null
    val number = inferExprNumericKind(given, selfTypeName)?.cNumber ?: return null
    val ofRust = Expr.Cast(emptyList(), given, As.default(), requireNotNull(parseRustTypeOrNull(rustNameOf(number))))
    return callWith(call.func, ofRust)
}

/** The call of [function] with the one argument [given]. */
internal fun callWith(
    function: Expr,
    given: Expr,
): Expr.Call = (parseRustExpr("f()") as Expr.Call).copy(func = function, args = ExprList().also { it.pushValue(given) })
