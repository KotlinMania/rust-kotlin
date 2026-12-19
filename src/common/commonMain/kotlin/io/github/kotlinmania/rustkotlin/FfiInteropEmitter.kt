package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.parse2

public sealed class CompanionInteropKind {
    public data object CInteropDef : CompanionInteropKind()

    public data object CHeader : CompanionInteropKind()

    public data object CSource : CompanionInteropKind()

    public data object CppSource : CompanionInteropKind()

    public data object AsmSource : CompanionInteropKind()

    public data object CommonKotlinSupport : CompanionInteropKind()

    public data object NativeKotlinActuals : CompanionInteropKind()

    public data object JvmKotlinActuals : CompanionInteropKind()

    public data object AndroidKotlinActuals : CompanionInteropKind()

    public data object JniCSource : CompanionInteropKind()

    public data object JsKotlinActuals : CompanionInteropKind()

    public data object NapiCppSource : CompanionInteropKind()

    public data object NapiDistFile : CompanionInteropKind()

    public data object WasmJsKotlinActuals : CompanionInteropKind()

    public data object WasmWasiKotlinActuals : CompanionInteropKind()

    public val isFfiChannelArtifact: Boolean
        get() = this !is CommonKotlinSupport

    /** Whether only Kotlin/Native uses the file: its actuals, and the C that cinterop compiles for them. */
    internal val isNativeOnly: Boolean
        get() = this is CInteropDef || this is CHeader || this is CSource || this is NativeKotlinActuals
}

public data class CompanionInteropFile(
    public val relativePath: String,
    public val kind: CompanionInteropKind,
    public val content: String,
    public val ffiModuleName: String = "ffi",
    public val callsFromC: WasiCallsFromC? = null,
) {
    public val isFfiChannelArtifact: Boolean
        get() = kind.isFfiChannelArtifact
}

private enum class FfiKotlinPlatform(
    val companionKind: CompanionInteropKind,
) {
    Jvm(CompanionInteropKind.JvmKotlinActuals),
    AndroidJvm(CompanionInteropKind.AndroidKotlinActuals),
    Native(CompanionInteropKind.NativeKotlinActuals),
    WasmWasi(CompanionInteropKind.WasmWasiKotlinActuals),
}

private fun ffiPlatformForSourceRoot(root: String): FfiKotlinPlatform? =
    when {
        root.startsWith("src/jvm/") -> FfiKotlinPlatform.Jvm
        root.startsWith("src/android/jvm/") -> FfiKotlinPlatform.AndroidJvm
        root.startsWith("src/native/") || root.startsWith("src/apple/") || root.startsWith("src/android/native/") -> FfiKotlinPlatform.Native
        root == "src/js/wasm/wasmWasiMain" || root == "src/js/wasm/wasmWasiTest" -> FfiKotlinPlatform.WasmWasi
        else -> null
    }

/**
 * Whether [root] is a build of its own that every platform can be part of: a Cargo feature's, or an architecture's.
 * An `expect` there has its actuals in that build's `ffi` folder, not in the platforms' shared source sets.
 */
private fun isSelectiveBuildSourceRoot(root: String): Boolean =
    root.startsWith("src/features/") || isArchitectureSourceRoot(root)

private fun isArchitectureSourceRoot(root: String?): Boolean =
    root?.startsWith("$PORTABLE_SOURCE_DIR/") == true || cArchitectureConditionForSourceRoot(root) != null

/**
 * The C preprocessor condition for the architecture a source root is compiled for, or null when every
 * architecture compiles it. The compiler defines these names itself for the target it is run for.
 */
internal fun cArchitectureConditionForSourceRoot(root: String?): String? =
    when {
        root == null -> null
        root.startsWith("src/targets/aarch64/") -> "defined(__aarch64__) || defined(_M_ARM64)"
        root.startsWith("src/targets/x86_64/") -> "defined(__x86_64__) || defined(_M_X64)"
        else -> null
    }

/**
 * [content] compiled under [condition] alone. The build compiles every wrapper for every target, and the Rust this
 * one binds is compiled for one architecture: the C it calls exists there only.
 *
 * A header keeps its include guard outermost, so it reads as empty where the condition does not hold.
 */
internal fun withinCArchitectureCondition(
    content: String,
    condition: String?,
    isHeader: Boolean,
): String {
    if (condition == null) return content
    val open = "#if $condition\n"
    val close = "#endif /* $condition */\n"
    if (!isHeader) return open + content + close
    val defineEnd = content.indexOf('\n', content.indexOf("#define ")) + 1
    val lastEndif = content.lastIndexOf("#endif")
    if (defineEnd <= 0 || lastEndif < defineEnd) return open + content + close
    return content.substring(0, defineEnd) + open + content.substring(defineEnd, lastEndif) + close + content.substring(lastEndif)
}

private fun kotlinOutputSourceRoot(outputPath: String): String? {
    val normalized = outputPath.replace('\\', '/')
    val projectRoot = extractProjectRootPrefixFromKotlinPath(normalized) ?: return null
    val kotlinMarker = normalized.lastIndexOf("/kotlin/")
    return normalized.substring(projectRoot.length, kotlinMarker)
}

internal data class ReprCStructFieldCSpec(
    val cType: String,
    val cName: String,
    val arrayLen: Long? = null,
    val offsetBytes: Long,
)

internal data class ReprCStructCCompanionSpec(
    val cName: String,
    val fields: List<ReprCStructFieldCSpec>,
    val sizeBytes: Long,
    val alignBytes: Long,
    val packedAlign: Long? = null,
    val explicitAlign: Long? = null,
)

internal data class ForeignLinkSpec(
    val name: String,
    val kind: String? = null,
)

internal data class CAbiEnumParamSpec(
    val bridgeKind: CAbiBridgeKind,
    val usesValueProperty: Boolean,
    val valueNumericKind: NumericKind? = null,
)

internal data class TransparentNewtypeAbiSpec(
    val fieldName: String,
    val bridgeKind: CAbiBridgeKind,
    val wrapKind: String,
    /** The kind of the Kotlin value [fieldName] yields, where it is not the one [bridgeKind] carries. */
    val valueKind: NumericKind? = null,
    /** True where only the way in is known: a value of the type is unwrapped for C, and none is built from what C returns. */
    val paramOnly: Boolean = false,
) {
    /** The kind of the integer that C is given. */
    val carriedKind: NumericKind
        get() =
            NUMERIC_KIND_TO_BRIDGE_KIND.entries
                .first { it.value == bridgeKind }
                .key
}

/** core's atomics that hold one scalar: each is a view of the address it is given, with a `TYPE_LAYOUT` that makes one. */
internal val CORE_ATOMIC_TYPES: Set<String> =
    setOf(
        "AtomicBool",
        "AtomicI8",
        "AtomicU8",
        "AtomicI16",
        "AtomicU16",
        "AtomicI32",
        "AtomicU32",
        "AtomicI64",
        "AtomicU64",
        "AtomicIsize",
        "AtomicUsize",
    )

/** Splits the text between a type's angle brackets at the commas that are not inside a nested pair. */
internal fun splitTopLevelCommaList(text: String): List<String> {
    val parts = mutableListOf<String>()
    var depth = 0
    var start = 0
    for ((idx, ch) in text.withIndex()) {
        when (ch) {
            '<', '(' -> depth++
            '>', ')' -> depth--
            ',' ->
                if (depth == 0) {
                    parts += text.substring(start, idx)
                    start = idx + 1
                }
        }
    }
    parts += text.substring(start)
    return parts.map(String::trim).filter(String::isNotEmpty)
}

/** The wrap kind of core's NonZero integers: unwrapped with `get()`, built with `newUnchecked`. */
internal const val NON_ZERO_WRAP_KIND = "NON_ZERO"

/** A newtype over a `Wrapping` integer, which is built from the integer in two steps. */
private const val WRAPPING_WRAP_KIND = "WRAPPING"

private val SCALAR_NEWTYPE_WRAP_KINDS = setOf("DIRECT_CTOR", NON_ZERO_WRAP_KIND, WRAPPING_WRAP_KIND)

/**
 * core's NonZero integers, each with the kind of the Kotlin value its `get()` yields. In C each is the integer it holds.
 */
internal val CORE_NON_ZERO_INTEGER_VALUE_KINDS: Map<String, NumericKind> =
    mapOf(
        "NonZeroU8" to NumericKind.U8,
        "NonZeroU16" to NumericKind.U16,
        "NonZeroU32" to NumericKind.U32,
        "NonZeroU64" to NumericKind.U64,
        "NonZeroUsize" to NumericKind.USIZE,
        "NonZeroI8" to NumericKind.I8,
        "NonZeroI16" to NumericKind.I16,
        "NonZeroI32" to NumericKind.I32,
        "NonZeroI64" to NumericKind.I64,
        "NonZeroIsize" to NumericKind.ISIZE,
    )

internal enum class CAbiBridgeKind {
    VOID,
    NEVER,
    BOOL,
    I8,
    U8,
    I16,
    U16,
    I32,
    U32,
    I64,
    U64,
    F32,
    F64,
    CONST_CSTR,
    MUT_CSTR,
    OPAQUE_PTR,
    FILE_PTR,
    DIR_PTR,
    CALLBACK_PTR,
    BY_VALUE_OBJECT,
}

/**
 * How a parameter that Rust takes by reference reaches C when its Kotlin form is an object, which has no address.
 * The value is written to native memory through its layout, C is given that address, and for `&mut` what C left
 * there is read back into the object before the memory is freed.
 */
internal data class ByReferenceMarshalSpec(
    /** The local the written value is read from: the parameter, or a local holding a transparent newtype's field. */
    val valueLocal: String,
    /** What [valueLocal] is initialised from, where it is not the parameter itself. */
    val valueInit: String?,
    /** The layout of the value: an expression of type `TypeLayout`. */
    val layoutExpr: String,
    /** Statements that put the value read back, held in the local `<parameter>After`, into the object. Empty for `&T`. */
    val copyBack: List<String>,
    val imports: List<String>,
    /**
     * Set where reading through the layout gives a view of the memory read, not a value of its own: the
     * constructor that makes an owned value, and the field of the view it is given.
     */
    val ownedCopy: Pair<String, String>? = null,
)

internal data class InteropParamSpec(
    val kotlinName: String,
    val cName: String,
    val kotlinType: String,
    val cType: String = "",
    val bridgeKind: CAbiBridgeKind,
    val byReference: ByReferenceMarshalSpec? = null,
    /**
     * Set for a struct or union that C takes by value: the C type it is declared as. The wrapper is given the
     * address of a copy, as for a reference, and passes what is there.
     */
    val byValueCType: String? = null,
    /** True for the address a by-value result is stored at: an argument of the wrapper, not of the C function. */
    val isResultSlot: Boolean = false,
    /**
     * `size_t` or `ptrdiff_t` where the Rust has an integer as wide as a pointer. The wrapper takes 64 bits on every
     * target, and the C function what its target has: 32 bits on `wasm32`.
     */
    val pointerWidthCType: String? = null,
) {
    /** The local that holds the address of this parameter's native copy while C runs. */
    val byReferenceAddressLocal: String
        get() = "${kotlinName}Addr"

    fun isDirectStringBridge(noStringConvEnabled: Boolean): Boolean =
        bridgeKind == CAbiBridgeKind.CONST_CSTR &&
            !noStringConvEnabled &&
            (kotlinType == "String?" || kotlinType == "String")
}

internal data class ForeignFnInteropSpec(
    val visibilityPrefix: String,
    val kotlinName: String,
    val cSymbolName: String,
    val wrapperSymbolName: String,
    val params: List<InteropParamSpec>,
    val kotlinReturnType: String,
    val cReturnType: String,
    val returnBridgeKind: CAbiBridgeKind,
    val isVariadic: Boolean,
    val returnDefaultExpr: String = "0",
    val dllName: String? = null,
    val linkLibrary: String? = null,
    val linkKind: String? = null,
    val isSystemAbi: Boolean = false,
    /** Type parameters of the Kotlin function: each stands for a struct local to the function that declares the C function. */
    val kotlinTypeParams: List<String> = emptyList(),
    /** Parameters of the Kotlin function that C does not receive: the layout of each such struct, as `name: Type`. */
    val layoutParams: List<String> = emptyList(),
    /** Set where C returns a struct or union by value. The wrapper then returns nothing and stores the result. */
    val byValueResult: ByValueResultSpec? = null,
    /** As [InteropParamSpec.pointerWidthCType], for what the C function returns. */
    val pointerWidthCReturnType: String? = null,
) {
    /** The parameters the C function itself takes. */
    val cFunctionParams: List<InteropParamSpec> get() = params.filterNot { it.isResultSlot }

    /** The type the C function itself returns. */
    val cFunctionReturnType: String
        get() = byValueResult?.cType ?: pointerWidthCReturnType ?: cHeaderTypeForBridge(returnBridgeKind)
}

internal data class ForeignStaticInteropSpec(
    val visibilityPrefix: String,
    val kotlinName: String,
    val cSymbolName: String,
    val getterSymbolName: String,
    val setterSymbolName: String,
    val kotlinType: String,
    val bridgeKind: CAbiBridgeKind,
    val isMutable: Boolean,
    val defaultExpr: String,
    /**
     * Set for a static that is not one scalar: the wrapper gives the address of the C symbol, and the Kotlin side
     * reads and writes there through this layout. An atomic is then a view of C's own storage.
     */
    val addressLayoutExpr: String? = null,
    val addressLayoutImports: List<String> = emptyList(),
    /**
     * Set for a C function used as a value: the property is the address of the C symbol itself, which is what
     * Rust hands on when it passes the function to C.
     */
    val isSymbolAddress: Boolean = false,
    /** The Windows library the symbol is looked up in first. */
    val dllName: String? = null,
) {
    /** Whether the wrapper has a function that stores a value in the static. */
    val hasWrapperSetter: Boolean get() = isMutable && addressLayoutExpr == null

    /** Whether the wrapper's getter gives where the symbol is, in place of what it holds. */
    val getterReturnsAddress: Boolean get() = addressLayoutExpr != null || isSymbolAddress

    val getterWrapperSymbolName: String get() = getterSymbolName
    val setterWrapperSymbolName: String get() = setterSymbolName

    fun asSetterParamSpec(): InteropParamSpec =
        InteropParamSpec(kotlinName = "value", cName = "value", kotlinType = kotlinType, bridgeKind = bridgeKind)
}

internal data class InlineCFunctionSpec(
    val visibilityPrefix: String,
    val kotlinName: String,
    val wrapperSymbolName: String,
    val params: List<InteropParamSpec>,
    val kotlinReturnType: String,
    val cReturnType: String,
    val returnBridgeKind: CAbiBridgeKind,
    val rawBody: String,
    val isCpp: Boolean,
    val returnDefaultExpr: String = "0",
    val isVariadic: Boolean = false,
)

internal data class ParsedInlineCMacro(
    val captureArgs: List<InlineCaptureArg>,
    val returnRustType: SynType?,
    val explicitCReturnType: String?,
    val rawBody: String,
    val isCpp: Boolean,
)

internal data class InlineCaptureArg(
    val rawRustIdent: String,
    val isMut: Boolean,
    val rustType: SynType?,
    val explicitCType: String?,
)

internal data class PlatformHeaderSpec(
    val header: String,
    val guardCondition: String? = null,
    val windowsFallbackHeaders: List<String> = emptyList(),
)

internal data class CAbiBridgeDescriptor(
    val cType: String,
    val cFailureLiteral: String,
    val numericKind: NumericKind? = null,
    val defaultReturnConv: String? = null,
    val wasmWasiScalarType: String? = null,
    val wasmJsType: String? = null,
    val jniKotlinType: String,
    val jniCType: String,
    val kotlinScalarType: String? = null,
    val isPointerAddress: Boolean = false,
)

internal data class BridgeReturnConversionProfile(
    val subIntBase: String,
    val i64Base: String,
    val u64Base: String,
    val ptrLongExpr: String,
    val ptrLongReceiverExpr: String = ptrLongExpr,
    val boolExpr: String,
    val f32Expr: String,
    val f64Expr: String,
    val signedSubIntKeepsRaw: Boolean = false,
    val nativeTypedIntegrals: Boolean = false,
    val callbackConvertsNonLongNumeric: Boolean = false,
    val pointerImport: String? = null,
    val fallbackNonScalar: String,
)

internal data class TargetCWidthProfile(
    val ptrSigned: CAbiBridgeKind,
    val ptrUnsigned: CAbiBridgeKind,
    val cLongSigned: CAbiBridgeKind,
    val cLongUnsigned: CAbiBridgeKind,
) {
    companion object {
        fun from(cfgProfile: CfgTargetProfile): TargetCWidthProfile {
            val ptrWidth = cfgProfile.pointerWidth
            val isWindows =
                cfgProfile.targetOs == "windows" ||
                    cfgProfile.targetFamilies?.contains("windows") == true
            val ptrSigned =
                when (ptrWidth) {
                    64 -> CAbiBridgeKind.I64
                    16 -> CAbiBridgeKind.I16
                    else -> CAbiBridgeKind.I32
                }
            val ptrUnsigned =
                when (ptrWidth) {
                    64 -> CAbiBridgeKind.U64
                    16 -> CAbiBridgeKind.U16
                    else -> CAbiBridgeKind.U32
                }
            val cLongSigned = if (ptrWidth == 64 && !isWindows) CAbiBridgeKind.I64 else CAbiBridgeKind.I32
            val cLongUnsigned = if (ptrWidth == 64 && !isWindows) CAbiBridgeKind.U64 else CAbiBridgeKind.U32
            return TargetCWidthProfile(ptrSigned, ptrUnsigned, cLongSigned, cLongUnsigned)
        }
    }
}

private class CAbiBridgeTables(
    val byKind: Map<CAbiBridgeKind, CAbiBridgeDescriptor>,
    val numericToBridge: Map<NumericKind, CAbiBridgeKind>,
)

private val C_ABI_BRIDGE_TABLES_MEMO =
    RegistryMemo { reg ->
        val byKind =
            reg.mappings("cAbiBridgeDescriptors").associate { node ->
                val kind = CAbiBridgeKind.valueOf(node.string("kind"))
                kind to
                    CAbiBridgeDescriptor(
                        cType = node.string("cType"),
                        cFailureLiteral = node.string("cFailureLiteral"),
                        numericKind = node.optionalString("numericKind")?.let(NumericKind::valueOf),
                        defaultReturnConv = node.optionalString("defaultReturnConv"),
                        wasmWasiScalarType = node.optionalString("wasmWasiScalarType"),
                        wasmJsType = node.optionalString("wasmJsType"),
                        jniKotlinType = node.string("jniKotlinType"),
                        jniCType = node.string("jniCType"),
                        kotlinScalarType = node.optionalString("kotlinScalarType"),
                        isPointerAddress = node.bool("isPointerAddress"),
                    )
            }
        CAbiBridgeTables(
            byKind = byKind,
            numericToBridge =
                byKind.entries
                    .mapNotNull { (kind, desc) -> desc.numericKind?.let { it to kind } }
                    .toMap(),
        )
    }

internal val C_ABI_BRIDGE_DESCRIPTORS: Map<CAbiBridgeKind, CAbiBridgeDescriptor>
    get() = C_ABI_BRIDGE_TABLES_MEMO.get().byKind

private val NUMERIC_KIND_TO_BRIDGE_KIND: Map<NumericKind, CAbiBridgeKind>
    get() = C_ABI_BRIDGE_TABLES_MEMO.get().numericToBridge

/** How a wrapper carries a number of [kind], of which `usize` and `isize` are as wide as the target's pointers. */
private fun bridgeKindOf(
    kind: NumericKind,
    cfgProfile: CfgTargetProfile,
): CAbiBridgeKind? =
    when (kind) {
        NumericKind.USIZE -> TargetCWidthProfile.from(cfgProfile).ptrUnsigned
        NumericKind.ISIZE -> TargetCWidthProfile.from(cfgProfile).ptrSigned
        else -> NUMERIC_KIND_TO_BRIDGE_KIND[kind.inRust(cfgProfile)]
    }

internal fun bridgeDescriptorFor(kind: CAbiBridgeKind): CAbiBridgeDescriptor =
    C_ABI_BRIDGE_DESCRIPTORS.getValue(kind)

internal fun cHeaderTypeForBridge(kind: CAbiBridgeKind): String =
    bridgeDescriptorFor(kind).cType

/** How a wrapper carries an integer that C has as wide as a pointer. */
internal val POINTER_WIDTH_BRIDGES: Set<CAbiBridgeKind> =
    setOf(CAbiBridgeKind.I32, CAbiBridgeKind.U32, CAbiBridgeKind.I64, CAbiBridgeKind.U64)

internal fun cHeaderTypeForParam(param: InteropParamSpec): String =
    cHeaderTypeForBridge(param.bridgeKind)

/** A parameter's type in the C function itself: the struct it takes by value, or the integer as wide as a pointer. */
internal fun cFunctionTypeForParam(param: InteropParamSpec): String =
    param.byValueCType ?: param.pointerWidthCType ?: cHeaderTypeForParam(param)

/** What the wrapper passes to the C function for [param], given the pointer expression it holds. */
internal fun cFunctionArgForParam(
    param: InteropParamSpec,
    pointerExpr: String,
): String = param.byValueCType?.let { "*($it*)$pointerExpr" } ?: pointerExpr

internal fun cHeaderTypeForReturn(fn: ForeignFnInteropSpec): String =
    cHeaderTypeForBridge(fn.returnBridgeKind)

internal fun cHeaderTypeForInlineReturn(fn: InlineCFunctionSpec): String =
    cHeaderTypeForBridge(fn.returnBridgeKind)

internal fun cDefaultFailureLiteral(kind: CAbiBridgeKind): String =
    bridgeDescriptorFor(kind).cFailureLiteral

internal fun requiresNoStringConversion(params: List<InteropParamSpec>): Boolean =
    params.any { it.bridgeKind == CAbiBridgeKind.MUT_CSTR } ||
        params.count { it.bridgeKind == CAbiBridgeKind.CONST_CSTR && (it.kotlinType == "String?" || it.kotlinType == "String") } > 1 ||
        params.any { it.bridgeKind == CAbiBridgeKind.CONST_CSTR && it.kotlinType != "String?" && it.kotlinType != "String" }

internal fun appendVariadicKotlinArgs(
    baseArgs: List<String>,
    stringifyArgs: Boolean,
): List<String> =
    baseArgs +
        listOf("variadicArgs.size.coerceAtMost(4)") +
        (0 until 4).map { idx ->
            val raw = "if (variadicArgs.size > $idx) variadicArgs[$idx] else 0L"
            if (stringifyArgs) "($raw).toString()" else raw
        }

internal fun formatKotlinActualParamsSig(
    params: List<InteropParamSpec>,
    isVariadic: Boolean,
    layoutParams: List<String> = emptyList(),
): String {
    val baseParams = params.filterNot { it.isResultSlot }.map { "${it.kotlinName}: ${it.kotlinType}" } + layoutParams
    return (if (isVariadic) baseParams + "vararg variadicArgs: Long" else baseParams).joinToString(", ")
}

/**
 * The declaration of a bridged function with parameters taken by reference as objects. Each is copied to native
 * memory before the call; the call is given the addresses; what C wrote through a `&mut` is copied back; the
 * memory is freed whether or not the call returns.
 */
internal fun renderByReferenceActualFunctionDecl(
    visibilityPrefix: String,
    kotlinName: String,
    params: List<InteropParamSpec>,
    kotlinReturnType: String,
    returnBridgeKind: CAbiBridgeKind,
    isVariadic: Boolean,
    bodyExpr: String,
    declarationModifier: String,
    kotlinTypeParams: List<String> = emptyList(),
    layoutParams: List<String> = emptyList(),
    byValueResult: ByValueResultSpec? = null,
): String {
    val paramsSig = formatKotlinActualParamsSig(params, isVariadic, layoutParams)
    val typeParamsPart = if (kotlinTypeParams.isEmpty()) "" else "<${kotlinTypeParams.joinToString(", ")}> "
    if (byValueResult != null) {
        return renderByValueResultActualFunctionDecl(
            signature = "$visibilityPrefix${declarationModifier}fun $typeParamsPart$kotlinName($paramsSig): ${byValueResult.kotlinType}",
            params = params,
            callStatement = bodyExpr,
            byValueResult = byValueResult,
        )
    }
    val returnsValue = returnBridgeKind != CAbiBridgeKind.VOID && returnBridgeKind != CAbiBridgeKind.NEVER && kotlinReturnType != "Nothing"
    val retSuffix =
        when {
            returnsValue -> ": $kotlinReturnType"
            returnBridgeKind == CAbiBridgeKind.NEVER || kotlinReturnType == "Nothing" -> ": Nothing"
            else -> ""
        }
    val byRef = params.filter { it.byReference != null }
    return buildString {
        append("$visibilityPrefix${declarationModifier}fun $typeParamsPart$kotlinName($paramsSig)$retSuffix {\n")
        for (p in byRef) {
            val spec = p.byReference!!
            val n = p.kotlinName
            if (spec.valueInit != null) append("    val ${spec.valueLocal} = ${spec.valueInit}\n")
            append("    val ${n}Layout = ${spec.layoutExpr}\n")
            append("    val ${n}Size = maxOf(1L, ${n}Layout.sizeBytes)\n")
            append("    val ${n}Align = maxOf(1L, ${n}Layout.alignBytes)\n")
            append("    var ${p.byReferenceAddressLocal} = 0L\n")
        }
        append("    try {\n")
        for (p in byRef) {
            val spec = p.byReference!!
            val n = p.kotlinName
            append("        ${p.byReferenceAddressLocal} = kmAlloc(${n}Size, ${n}Align)\n")
            append("        ${n}Layout.writeNative(${p.byReferenceAddressLocal}, ${spec.valueLocal})\n")
        }
        append(if (returnsValue) "        val kmResult = $bodyExpr\n" else "        $bodyExpr\n")
        for (p in byRef) {
            val spec = p.byReference!!
            if (spec.copyBack.isEmpty()) continue
            append("        val ${p.kotlinName}After = ${p.kotlinName}Layout.readNative(${p.byReferenceAddressLocal})\n")
            for (stmt in spec.copyBack) append("        $stmt\n")
        }
        when {
            returnsValue -> append("        return kmResult\n")
            retSuffix == ": Nothing" -> append("        kmAbort()\n")
        }
        append("    } finally {\n")
        for (p in byRef.asReversed()) {
            val n = p.kotlinName
            append("        if (${p.byReferenceAddressLocal} != 0L) kmDealloc(${p.byReferenceAddressLocal}, ${n}Size, ${n}Align)\n")
        }
        append("    }\n")
        append("}")
    }
}

/**
 * The body of a function whose C counterpart returns a struct or union by value: the result has an address to be
 * stored at, C stores it there, and the value is read through its layout before the memory is freed.
 */
private fun renderByValueResultActualFunctionDecl(
    signature: String,
    params: List<InteropParamSpec>,
    callStatement: String,
    byValueResult: ByValueResultSpec,
): String {
    val byRef = params.filter { it.byReference != null }
    val slot = RESULT_SLOT_ADDRESS_LOCAL
    return buildString {
        append("$signature {\n")
        for (p in byRef) {
            val spec = p.byReference!!
            val n = p.kotlinName
            if (spec.valueInit != null) append("    val ${spec.valueLocal} = ${spec.valueInit}\n")
            append("    val ${n}Layout = ${spec.layoutExpr}\n")
            append("    val ${n}Size = maxOf(1L, ${n}Layout.sizeBytes)\n")
            append("    val ${n}Align = maxOf(1L, ${n}Layout.alignBytes)\n")
            append("    var ${p.byReferenceAddressLocal} = 0L\n")
        }
        append("    val kmRetLayout = ${byValueResult.layoutExpr}\n")
        append("    val kmRetSize = maxOf(1L, kmRetLayout.sizeBytes)\n")
        append("    val kmRetAlign = maxOf(1L, kmRetLayout.alignBytes)\n")
        append("    var $slot = 0L\n")
        append("    try {\n")
        for (p in byRef) {
            val spec = p.byReference!!
            val n = p.kotlinName
            append("        ${p.byReferenceAddressLocal} = kmAlloc(${n}Size, ${n}Align)\n")
            append("        ${n}Layout.writeNative(${p.byReferenceAddressLocal}, ${spec.valueLocal})\n")
        }
        append("        $slot = kmAllocZeroed(kmRetSize, kmRetAlign)\n")
        append("        $callStatement\n")
        for (p in byRef) {
            val spec = p.byReference!!
            if (spec.copyBack.isEmpty()) continue
            append("        val ${p.kotlinName}After = ${p.kotlinName}Layout.readNative(${p.byReferenceAddressLocal})\n")
            for (stmt in spec.copyBack) append("        $stmt\n")
        }
        append("        return ${byValueResult.ownedReadExpr}\n")
        append("    } finally {\n")
        append("        if ($slot != 0L) kmDealloc($slot, kmRetSize, kmRetAlign)\n")
        for (p in byRef.asReversed()) {
            val n = p.kotlinName
            append("        if (${p.byReferenceAddressLocal} != 0L) kmDealloc(${p.byReferenceAddressLocal}, ${n}Size, ${n}Align)\n")
        }
        append("    }\n")
        append("}")
    }
}

internal fun renderActualFunctionDecl(
    visibilityPrefix: String,
    kotlinName: String,
    params: List<InteropParamSpec>,
    kotlinReturnType: String,
    returnBridgeKind: CAbiBridgeKind,
    isVariadic: Boolean,
    rawCall: String,
    bodyExpr: String,
    declarationModifier: String = "actual ",
): String {
    val paramsSig = formatKotlinActualParamsSig(params, isVariadic)
    val retSuffix = if (returnBridgeKind == CAbiBridgeKind.VOID) "" else ": $kotlinReturnType"
    val signature = "$visibilityPrefix${declarationModifier}fun $kotlinName($paramsSig)"
    return when {
        returnBridgeKind == CAbiBridgeKind.VOID ->
            "$signature {\n    $bodyExpr\n}"
        // Rust traps if a function declared never to return does; so does the port.
        returnBridgeKind == CAbiBridgeKind.NEVER || kotlinReturnType == "Nothing" ->
            "$signature: Nothing {\n    $rawCall\n    kmAbort()\n}"
        else ->
            "$signature$retSuffix =\n    $bodyExpr"
    }
}

internal fun napiRelativeCandidatesJsArray(ffiModName: String): String {
    val binNames =
        buildList {
            add("${ffiModName}_native.node")
            if (ffiModName.startsWith("lib") && ffiModName.length > 3) {
                add("${ffiModName.substring(3)}_native.node")
            }
        }
    val prefixes =
        listOf(
            "",
            "build/node-ffi/",
            "build/node-ffi/release/",
            "build/node-ffi/debug/",
            "src/js/node-$ffiModName/build/Release/",
            "src/js/node-$ffiModName/build/Debug/",
            "src/js/node-$ffiModName/dist/build/Release/",
            "src/js/node-$ffiModName/dist/build/Debug/",
        )
    val indexCandidates =
        listOf(
            "node-$ffiModName/index.js",
            "kotlin/node-$ffiModName/index.js",
            "src/js/node-$ffiModName/dist/index.js",
        )
    return (indexCandidates + binNames.flatMap { b -> prefixes.map { "$it$b" } })
        .joinToString(", ", prefix = "[", postfix = "]") { "'$it'" }
}

internal fun buildNodeNapiLoaderJsBody(
    ffiModName: String,
    returnBooleanStatus: Boolean,
): String {
    val relsJs = napiRelativeCandidatesJsArray(ffiModName)
    val globalProp = "globalThis.__km_napi_$ffiModName"
    val pkgSpec = "@kotlinmania/$ffiModName-native-bindings"
    val cachedGuard =
        if (returnBooleanStatus) {
            "if (typeof $globalProp !== 'undefined') return $globalProp !== null; "
        } else {
            "if (typeof globalThis !== 'undefined' && typeof $globalProp !== 'undefined') return $globalProp; "
        }
    val failAndCache = if (returnBooleanStatus) "{ $globalProp = null; return false; }" else "return null;"
    val finalFail =
        if (returnBooleanStatus) {
            "$globalProp = null; return false; "
        } else {
            "if (typeof globalThis !== 'undefined') $globalProp = null; return null; "
        }

    fun storeLoaded(localName: String, loadExpr: String): String =
        if (returnBooleanStatus) {
            "$globalProp = $loadExpr; return true;"
        } else {
            "var $localName = $loadExpr; if (typeof globalThis !== 'undefined') $globalProp = $localName; return $localName;"
        }

    return buildString {
        append(cachedGuard)
        append("if (typeof process === 'undefined' || !process.versions || !process.versions.node) $failAndCache ")
        append(
            "var mod = process.getBuiltinModule ? process.getBuiltinModule('module') : (process.mainModule && process.mainModule.constructor); " +
                "var req = (mod && mod.createRequire) ? mod.createRequire((process.cwd ? process.cwd() : '.') + '/package.json') : (process.mainModule ? process.mainModule.require : null); ",
        )
        append("if (!req) $failAndCache ")
        append("try { ${storeLoaded("pkg", "req('$pkgSpec')")} } catch (_) {} ")
        // Beneath a library that uses this one, npm's copy of the package has the files in the folder the library has them in.
        append("try { ${storeLoaded("nested", "req('$pkgSpec/node-$ffiModName/index.js')")} } catch (_) {} ")
        append(
            "var fs = req('fs'); var path = req('path'); var dir = process.cwd ? process.cwd() : '.'; var rels = $relsJs; " +
                "for (var d = 0; d < 8; d++) { for (var i = 0; i < rels.length; i++) { var c = path.resolve(dir, rels[i]); ",
        )
        append("if (fs.existsSync(c)) { ${storeLoaded("loaded", "req(c)")} } ")
        append("} var parent = path.dirname(dir); if (parent === dir) break; dir = parent; } ")
        append(finalFail)
    }
}

internal class FfiInteropCollector(
    private val source: String,
    internal val headerContext: FileHeaderContext,
    internal val resolveNumericKind: (String) -> NumericKind? = { null },
    private val resolveTypeAliasTarget: (String) -> SynType? = { null },
    private val resolveParamEnumSpec: (String) -> CAbiEnumParamSpec? = { null },
    private val resolveImportedSymbolPkg: (String) -> String? = { null },
) {
    internal val preambles = mutableListOf<String>()
    internal val foreignFunctions = mutableListOf<ForeignFnInteropSpec>()

    /** The functions of this file that the crate's C calls. */
    internal val functionsCalledByC = mutableListOf<FunctionCalledByC>()
    internal val foreignStatics = mutableListOf<ForeignStaticInteropSpec>()
    internal val inlineFunctions = mutableListOf<InlineCFunctionSpec>()
    internal val reprCStructs = mutableListOf<ReprCStructCCompanionSpec>()
    private val recordedReprCStructNames = linkedSetOf<String>()

    /** The C declarations of the structs and unions that cross by value, each after the ones its members name. */
    internal val cAggregateTypedefs = linkedMapOf<String, String>()

    internal fun recordCAggregateTypedef(
        cTypeName: String,
        declaration: String,
    ) {
        cAggregateTypedefs.getOrPut(cTypeName) { declaration }
    }

    internal fun renderCAggregateTypedefs(): String =
        cAggregateTypedefs.values.joinToString("") { "$it\n" }

    internal fun recordReprCStruct(
        layout: ComputedStructLayout,
        emitter: KotlinJ2KEmitter,
    ) {
        if (!layout.repr.isReprC || layout.requiredTypeLayoutParams.isNotEmpty()) return
        val totalSize = layout.staticSizeBytes ?: return
        val totalAlign = layout.staticAlignBytes ?: return
        if (layout.fields.isEmpty()) return
        val cName = layout.structKotlinName.removeSurrounding("`")
        if (cName in recordedReprCStructNames) return
        val cFields = mutableListOf<ReprCStructFieldCSpec>()
        val usedFieldNames = mutableSetOf<String>()
        for ((fieldIdx, field) in layout.fields.withIndex()) {
            val offset = field.staticOffsetBytes ?: return
            val fieldTypeClean = field.kotlinFieldType.trim()
            val numKind = emitter.resolveNumericKind(fieldTypeClean)
            val cType =
                when {
                    fieldTypeClean == "Boolean" -> "bool"
                    fieldTypeClean == "RustChar" || fieldTypeClean == "Char" -> "uint32_t"
                    rawPointerPointeeType(fieldTypeClean) != null || fieldTypeClean in setOf("ConstPtr", "MutPtr", "NonNull") -> "void*"
                    numKind != null ->
                        when (numKind) {
                            NumericKind.I8 -> "int8_t"
                            NumericKind.U8 -> "uint8_t"
                            NumericKind.I16 -> "int16_t"
                            NumericKind.U16 -> "uint16_t"
                            NumericKind.I32 -> "int32_t"
                            NumericKind.U32 -> "uint32_t"
                            NumericKind.I64 -> "int64_t"
                            NumericKind.U64 -> "uint64_t"
                            NumericKind.F32 -> "float"
                            NumericKind.F64 -> "double"
                            else -> numKind.cNumber?.cType
                        }
                    else -> null
                } ?: return
            var cFieldName = sanitizeCFieldIdentifier(field.kotlinFieldName, fieldIdx)
            while (!usedFieldNames.add(cFieldName)) {
                cFieldName = "${cFieldName}_$fieldIdx"
            }
            cFields +=
                ReprCStructFieldCSpec(
                    cType = cType,
                    cName = cFieldName,
                    offsetBytes = offset,
                )
        }
        recordedReprCStructNames += cName
        reprCStructs +=
            ReprCStructCCompanionSpec(
                cName = cName,
                fields = cFields,
                sizeBytes = totalSize,
                alignBytes = totalAlign,
                packedAlign = layout.repr.packedAlign,
                explicitAlign = layout.repr.explicitAlign,
            )
    }
    private val linkLibraries = linkedSetOf<String>()
    internal val explicitHeaders = linkedSetOf<String>()
    private val recordedImportLines = linkedSetOf<String>()
    internal val localDeclaredTypeNames = linkedSetOf<String>()
    private val usedWrapperSymbolNames = linkedSetOf<String>()
    private val hoistedExpectDeclarations = mutableListOf<String>()
    private val allocatedHoistedExpectNames = linkedSetOf<String>()
    internal var usesCppLanguage = false
    private var inlineCounter = 0
    private var renderedInlineExpectCount = 0
    private var renderedHoistedExpectCount = 0

    init {
        extractHeaderCommentsFromSource(source, explicitHeaders)
    }

    private val kotlinSourceRoot = headerContext.kotlinOutputPath?.let(::kotlinOutputSourceRoot)
    private val kotlinPlatform = kotlinSourceRoot?.let(::ffiPlatformForSourceRoot)
    private val kotlinSourceSet = kotlinSourceRoot.orEmpty().substringAfterLast('/')

    // A module's inline tests are a second file of the same module, in a test source set that every platform
    // compiles. Their bindings are named for that source set, so they stand beside the module's own.
    private val isSharedTestSourceSet = kotlinPlatform == null && kotlinSourceSet.endsWith("Test")

    // Two architectures can hold the same module, and every C file of the port is in one folder and one library.
    private val isArchitectureSourceSet = isArchitectureSourceRoot(kotlinSourceRoot)

    // So can common code and a Cargo feature, where only a part of the module is behind the feature.
    private val isFeaturePart = TranslationSession.partialEmission != null && kotlinSourceRoot.orEmpty().startsWith("src/features/")
    private val sourceSetSuffix =
        when {
            kotlinPlatform == FfiKotlinPlatform.WasmWasi -> ""
            kotlinPlatform != null || isSharedTestSourceSet || isArchitectureSourceSet || isFeaturePart -> "_${sanitizeCSymbolPart(kotlinSourceSet)}"
            else -> ""
        }

    internal val emitsExpectDeclarations: Boolean
        get() = kotlinPlatform == null

    internal val kotlinImplementationModifier: String
        get() = if (emitsExpectDeclarations) "actual " else ""

    val cSymbolPrefix: String = computeCSymbolPrefix(headerContext) + sourceSetSuffix
    val cSymbolPrefixCamel: String = toCamelCaseIdentifierPart(cSymbolPrefix)

    private val activeCfgProfile: CfgTargetProfile
        get() = headerContext.cfgTargetProfile ?: TranslationSession.cfgTargetProfile

    internal fun declaredModuleSymbolNames(): Set<String> =
        buildSet {
            addAll(localDeclaredTypeNames)
            addAll(headerContext.moduleDeclaredTypeNames)
            for (fn in foreignFunctions) add(fn.kotlinName)
            for (fn in inlineFunctions) add(fn.kotlinName)
            for (st in foreignStatics) add(st.kotlinName)
        }

    private fun decodePointerAliasSpec(encoded: String?): Pair<Boolean, String>? {
        if (encoded == null) return null
        val sep = encoded.indexOf(':')
        if (sep <= 0) return null
        return (encoded.substring(0, sep) == "mut") to encoded.substring(sep + 1)
    }

    private fun currentSubpackageKey(): String? {
        val pkg = headerContext.packageName?.trim()?.removeSuffix(".")
        val projNs = headerContext.projectNamespace?.trim()?.removeSuffix(".")
        if (!pkg.isNullOrEmpty() && !projNs.isNullOrEmpty()) {
            if (pkg == projNs) return null
            if (pkg.startsWith("$projNs.")) return pkg.removePrefix("$projNs.")
        }
        return headerContext
            .currentRelativeSourceDir
            ?.split('/')
            ?.filter { it.isNotEmpty() }
            ?.joinToString(".") { rustModuleIdentToKotlin(it) }
            ?.takeIf { it.isNotEmpty() }
    }

    internal fun shadowsKotlinString(pkgName: String?): Boolean {
        if ("String" in localDeclaredTypeNames) return true
        if (recordedImportLines.any { it.endsWith(".String") && !it.startsWith("kotlin.") }) return true
        val projNs = headerContext.projectNamespace?.trim()?.removeSuffix(".")
        val subpkg =
            when {
                pkgName == null || projNs.isNullOrEmpty() -> currentSubpackageKey()
                pkgName == projNs -> ""
                pkgName.startsWith("$projNs.") -> pkgName.removePrefix("$projNs.")
                else -> currentSubpackageKey()
            }
        val stringSubpkgs = headerContext.crateSymbolSubpackages["String"]
        return subpkg != null && stringSubpkgs?.contains(subpkg) == true
    }

    private sealed class ScopedSymbolOwner {
        data class CrateSubpackage(
            val subpkg: String,
        ) : ScopedSymbolOwner()

        data object External : ScopedSymbolOwner()

        data object Unknown : ScopedSymbolOwner()
    }

    private fun resolveScopedSymbolOwner(simple: String): ScopedSymbolOwner {
        val curSub = currentSubpackageKey().orEmpty()
        if (simple in localDeclaredTypeNames || simple in headerContext.moduleDeclaredTypeNames) {
            return ScopedSymbolOwner.CrateSubpackage(curSub)
        }
        val projNs = headerContext.projectNamespace?.trim()?.removeSuffix(".")
        fun pkgToOwner(pkg: String): ScopedSymbolOwner =
            when {
                projNs.isNullOrEmpty() -> ScopedSymbolOwner.Unknown
                pkg == projNs -> ScopedSymbolOwner.CrateSubpackage("")
                pkg.startsWith("$projNs.") -> ScopedSymbolOwner.CrateSubpackage(pkg.removePrefix("$projNs."))
                else -> ScopedSymbolOwner.External
            }
        resolveImportedSymbolPkg(simple)?.let { pkg ->
            return pkgToOwner(pkg)
        }
        val importedLine =
            recordedImportLines.firstOrNull { line ->
                val target = line.substringBefore(" as ").trim()
                val bound = if (" as " in line) line.substringAfterLast(" as ").trim() else target.substringAfterLast('.')
                bound == simple && !target.endsWith(".*")
            }
        if (importedLine != null) {
            val impPkg = importedLine.substringBefore(" as ").trim().substringBeforeLast('.', "")
            if (impPkg.isNotEmpty()) return pkgToOwner(impPkg)
        }
        val symSubs = headerContext.crateSymbolSubpackages[simple].orEmpty()
        if (symSubs.isNotEmpty()) {
            val best =
                if (curSub in symSubs) {
                    curSub
                } else {
                    SubpackageAffinityScorer(curSub).pickBest(symSubs)
                }
            if (best != null) return ScopedSymbolOwner.CrateSubpackage(best)
        }
        return ScopedSymbolOwner.Unknown
    }

    internal fun lookupCrossFilePointerAlias(ident: String): Pair<Boolean, String>? {
        val simple = ident.substringAfterLast('.').removeSuffix("?").removePrefix("r#")
        if ('.' in ident) {
            decodePointerAliasSpec(headerContext.cratePointerTypeAliases[ident])?.let { return it }
        }
        val mappedKt = KotlinNamingPolicy.Default.toTypeIdentifier(simple, allowRawAbi = headerContext.rawAbiMode)
        val curRel = headerContext.currentRelativeSourceDir?.replace('/', '.')?.takeIf { it.isNotEmpty() }
        val curSub = currentSubpackageKey()
        for (scopePrefix in listOfNotNull(curSub, curRel).distinct()) {
            decodePointerAliasSpec(headerContext.cratePointerTypeAliases["$scopePrefix.$simple"])?.let { return it }
            decodePointerAliasSpec(headerContext.cratePointerTypeAliases["$scopePrefix.$mappedKt"])?.let { return it }
            if ("$scopePrefix.$simple" in headerContext.crateNumericTypeKinds ||
                "$scopePrefix.$mappedKt" in headerContext.crateNumericTypeKinds ||
                "$scopePrefix.$simple" in headerContext.crateStructFieldNames ||
                "$scopePrefix.$mappedKt" in headerContext.crateStructFieldNames
            ) {
                return null
            }
        }
        when (val owner = resolveScopedSymbolOwner(mappedKt)) {
            is ScopedSymbolOwner.External -> return null
            is ScopedSymbolOwner.CrateSubpackage -> {
                val prefix = owner.subpkg
                val keySimple = if (prefix.isEmpty()) simple else "$prefix.$simple"
                val keyKt = if (prefix.isEmpty()) mappedKt else "$prefix.$mappedKt"
                decodePointerAliasSpec(headerContext.cratePointerTypeAliases[keySimple])?.let { return it }
                decodePointerAliasSpec(headerContext.cratePointerTypeAliases[keyKt])?.let { return it }
                return null
            }
            ScopedSymbolOwner.Unknown -> Unit
        }
        return decodePointerAliasSpec(headerContext.cratePointerTypeAliases[simple])
            ?: decodePointerAliasSpec(headerContext.cratePointerTypeAliases[mappedKt])
    }

    private fun isScopedStructType(renderedKotlinType: String): Boolean {
        val clean = renderedKotlinType.removeSuffix("?").trim()
        val simple = clean.substringAfterLast('.')
        val projNs = headerContext.projectNamespace?.trim()?.removeSuffix(".")
        if ('.' in clean && !clean.startsWith("kotlin.")) {
            val relKey = if (!projNs.isNullOrEmpty() && clean.startsWith("$projNs.")) clean.removePrefix("$projNs.") else clean
            if (headerContext.crateTypeAliasDefaults[relKey] == "$simple()") return true
        }
        val curRel = headerContext.currentRelativeSourceDir?.replace('/', '.')?.takeIf { it.isNotEmpty() }
        val curSub = currentSubpackageKey()
        return listOfNotNull(curSub, curRel).distinct().any { scopePrefix ->
            headerContext.crateTypeAliasDefaults["$scopePrefix.$simple"] == "$simple()"
        }
    }

    private fun lookupScopedEnumParamSpec(renderedKotlinType: String): CAbiEnumParamSpec? {
        if (renderedKotlinType.endsWith("?")) return null
        val clean = renderedKotlinType.trim()
        val simple = clean.substringAfterLast('.')
        resolveParamEnumSpec(clean)?.let { return it }
        if (simple != clean) resolveParamEnumSpec(simple)?.let { return it }
        val reprMap = headerContext.crateSimpleEnumReprs
        if (reprMap.isEmpty()) return null
        val projNs = headerContext.projectNamespace?.trim()?.removeSuffix(".")
        val matchedRepr =
            when {
                '.' in clean && !clean.startsWith("kotlin.") -> {
                    val relKey = if (!projNs.isNullOrEmpty() && clean.startsWith("$projNs.")) clean.removePrefix("$projNs.") else clean
                    reprMap[relKey]
                }
                else -> {
                    val curRel = headerContext.currentRelativeSourceDir?.replace('/', '.')?.takeIf { it.isNotEmpty() }
                    val curSub = currentSubpackageKey()
                    val directScoped =
                        listOfNotNull(curSub, curRel).distinct().firstNotNullOfOrNull { reprMap["$it.$simple"] }
                    directScoped
                        ?: when (val owner = resolveScopedSymbolOwner(simple)) {
                            is ScopedSymbolOwner.External -> null
                            is ScopedSymbolOwner.CrateSubpackage ->
                                reprMap[if (owner.subpkg.isEmpty()) simple else "${owner.subpkg}.$simple"]
                            ScopedSymbolOwner.Unknown -> reprMap[simple]
                        }
                }
            } ?: return null
        val numKind = NumericKind.entries.firstOrNull { it.name == matchedRepr } ?: NumericKind.U32
        val bridgeKind = bridgeKindOf(numKind, activeCfgProfile) ?: CAbiBridgeKind.I32
        return CAbiEnumParamSpec(bridgeKind = bridgeKind, usesValueProperty = true, valueNumericKind = numKind)
    }

    private fun coreNonZeroAbiSpec(coreName: String): TransparentNewtypeAbiSpec? {
        val valueKind = CORE_NON_ZERO_INTEGER_VALUE_KINDS[coreName] ?: return null
        val bridgeKind = bridgeKindOf(valueKind, activeCfgProfile) ?: return null
        return TransparentNewtypeAbiSpec(fieldName = "get()", bridgeKind = bridgeKind, wrapKind = NON_ZERO_WRAP_KIND, valueKind = valueKind)
    }

    /**
     * A transparent newtype over its own type parameter, with the argument given: `BitLength<NonZeroU64>`. In C it
     * is what the argument is, so it is unwrapped through its field and then as the argument is.
     */
    private fun genericNewtypeInstanceSpec(clean: String): TransparentNewtypeAbiSpec? {
        val head = clean.substringBefore('<')
        if (head == clean || !clean.endsWith(">")) return null
        val args = splitTopLevelCommaList(clean.substring(head.length + 1, clean.length - 1))
        val simple = head.trim().substringAfterLast('.')
        val decl = crateStructNamed(simple) ?: return null
        if (!StructLayoutComputer.parseStructRepr(decl.attrs).isTransparent) return null
        val field = sourceSingleField(decl) ?: return null
        val typeParams =
            decl.generics.params
                .toList()
                .filterIsInstance<GenericParam.TypeParam>()
                .map { it.ident.toString().removePrefix("r#") }
        val fieldPath = (unwrapSynType(field.ty) as? SynType.Path)?.takeIf { it.qself == null && it.path.segments.size == 1 } ?: return null
        val index = typeParams.indexOf(fieldPath.path.lastCleanIdent())
        if (index < 0 || args.size != typeParams.size) return null
        val arg = args[index].trim()
        if (arg.endsWith("?")) return null
        val fieldName = field.ident?.toString()?.let(::rustFieldIdentToKotlin) ?: tupleFieldPropertyName(0, 1)
        val inner = lookupTransparentNewtypeSpec(arg)
        if (inner != null) {
            if (inner.wrapKind !in SCALAR_NEWTYPE_WRAP_KINDS) return null
            return TransparentNewtypeAbiSpec(
                fieldName = "$fieldName.${inner.fieldName}",
                bridgeKind = inner.bridgeKind,
                wrapKind = "DIRECT_CTOR",
                valueKind = inner.valueKind ?: NUMERIC_KIND_TO_BRIDGE_KIND.entries.firstOrNull { it.value == inner.bridgeKind }?.key,
                paramOnly = true,
            )
        }
        val kind = resolveNumericKind(arg) ?: return null
        val bridgeKind = bridgeKindOf(kind, activeCfgProfile) ?: return null
        return TransparentNewtypeAbiSpec(fieldName = fieldName, bridgeKind = bridgeKind, wrapKind = "DIRECT_CTOR", valueKind = kind, paramOnly = true)
    }

    /**
     * How C takes the transparent newtype [decl] over a `usize`, an `isize` or a `Wrapping` integer, or null for any other
     * type. C has the first two as wide as a pointer.
     */
    internal fun integerNewtypeSpec(decl: Item.Struct): TransparentNewtypeAbiSpec? {
        if (!StructLayoutComputer.parseStructRepr(decl.attrs).isTransparent) return null
        val field = sourceSingleField(decl) ?: return null
        val fieldName = field.ident?.toString()?.let(::rustFieldIdentToKotlin) ?: tupleFieldPropertyName(0, 1)
        val held = unwrapTypeAliases(field.ty, resolveTypeAliasTarget) as? SynType.Path ?: return null
        val wrapped =
            if (held.path.lastCleanIdent() == "Wrapping") {
                held.path.segments
                    .last()
                    ?.arguments
                    ?.firstAngleTypeArg()
            } else {
                null
            }
        val integer = (unwrapTypeAliases(wrapped ?: held, resolveTypeAliasTarget) as? SynType.Path)?.path?.lastCleanIdent() ?: return null
        val valueKind =
            when {
                integer == "usize" || isCPointerWidthUnsignedTypeName(integer) -> NumericKind.USIZE
                integer == "isize" || isCPointerWidthSignedTypeName(integer) -> NumericKind.ISIZE
                wrapped == null -> return null
                else -> NumericKind.entries.firstOrNull { it.name == integer.uppercase() } ?: return null
            }
        val bridgeKind = bridgeKindOf(valueKind, activeCfgProfile) ?: return null
        return TransparentNewtypeAbiSpec(
            fieldName = if (wrapped == null) fieldName else "$fieldName.value",
            bridgeKind = bridgeKind,
            wrapKind = if (wrapped == null) "DIRECT_CTOR" else WRAPPING_WRAP_KIND,
            valueKind = valueKind,
        )
    }

    /**
     * C's name for the integer that [ty] is, by itself or through aliases, `NonZero`, `Wrapping` and transparent newtypes,
     * where C has it in another width on another target: one as wide as a pointer, or a `long`. Null for any other type.
     */
    internal fun pointerWidthCTypeOf(
        ty: SynType?,
        depth: Int = 0,
    ): String? {
        if (ty == null || depth > 8) return null
        val path = (unwrapTypeAliases(ty, resolveTypeAliasTarget) as? SynType.Path)?.takeIf { it.qself == null } ?: return null
        val name = path.path.lastCleanIdent() ?: return null
        val argument =
            path.path.segments
                .last()
                ?.arguments
                ?.firstAngleTypeArg()
        return when {
            name == "usize" || name == "NonZeroUsize" || isCPointerWidthUnsignedTypeName(name) -> "size_t"
            name == "isize" || name == "NonZeroIsize" || isCPointerWidthSignedTypeName(name) -> "ptrdiff_t"
            name == "Wrapping" || name == "NonZero" -> pointerWidthCTypeOf(argument, depth + 1)
            else -> {
                crateAliasNamed(path.path)?.let { return pointerWidthCTypeOf(it.ty, depth + 1) }
                cNumberNamed(name)?.let { number -> return number.cType.takeIf { number.isLong } }
                val decl = crateStructNamed(name)?.takeIf { StructLayoutComputer.parseStructRepr(it.attrs).isTransparent } ?: return null
                val held = sourceSingleField(decl)?.ty ?: return null
                val ownParams =
                    decl.generics.params
                        .toList()
                        .filterIsInstance<GenericParam.TypeParam>()
                        .map { it.ident.toString().removePrefix("r#") }
                val isOwnParam = (unwrapSynType(held) as? SynType.Path)?.path?.lastCleanIdent() in ownParams
                pointerWidthCTypeOf(if (isOwnParam) argument else held, depth + 1)
            }
        }
    }

    /** The alias that [path] names, such as `c::NonZero_size_t`, where a module of the crate declares it. */
    private fun crateAliasNamed(path: Path): Item.ItemType? {
        val simple = rustTypeIdentToKotlin(path.lastCleanIdent() ?: return null)
        val module =
            path.segments
                .toList()
                .dropLast(1)
                .lastOrNull()
                ?.cleanIdent()
        return listOfNotNull(module?.let { "$it.$simple" }, currentSubpackageKey()?.let { "$it.$simple" }, simple)
            .firstNotNullOfOrNull { CrateFnAstRegistry.lookupTypeAlias(headerContext.crateFnAstRegistryKey, it) }
    }

    /** The struct of the crate that [simple], the last part of a Kotlin type's name, is in this file. */
    private fun crateStructNamed(simple: String): Item.Struct? {
        val registryKey = headerContext.crateFnAstRegistryKey
        val curRel = headerContext.currentRelativeSourceDir?.replace('/', '.')?.takeIf { it.isNotEmpty() }
        return listOfNotNull(currentSubpackageKey(), curRel).distinct().firstNotNullOfOrNull { CrateFnAstRegistry.lookupStruct(registryKey, "$it.$simple") }
            ?: CrateFnAstRegistry.lookupStruct(registryKey, simple)
    }

    internal fun lookupTransparentNewtypeSpec(renderedKotlinType: String): TransparentNewtypeAbiSpec? {
        val rawMap = headerContext.crateTransparentNewtypes
        val clean = renderedKotlinType.removeSuffix("?").trim()
        if ('<' in clean) return if (renderedKotlinType.trim().endsWith("?")) null else genericNewtypeInstanceSpec(clean)
        val simple = clean.substringAfterLast('.')
        val projNs = headerContext.projectNamespace?.trim()?.removeSuffix(".")
        val curRel = headerContext.currentRelativeSourceDir?.replace('/', '.')?.takeIf { it.isNotEmpty() }
        val curSub = currentSubpackageKey()
        val rawSpec =
            if ('.' in clean && !clean.startsWith("kotlin.")) {
                val relKey = if (!projNs.isNullOrEmpty() && clean.startsWith("$projNs.")) clean.removePrefix("$projNs.") else clean
                rawMap[relKey]
            } else {
                val localScoped = listOfNotNull(curSub, curRel).distinct().firstNotNullOfOrNull { rawMap["$it.$simple"] }
                localScoped
                    ?: when (val owner = resolveScopedSymbolOwner(simple)) {
                        is ScopedSymbolOwner.External -> null
                        is ScopedSymbolOwner.CrateSubpackage -> {
                            val sub = owner.subpkg
                            if (sub.isEmpty()) {
                                rawMap[simple]?.takeUnless { rawMap.keys.any { k -> k.endsWith(".$simple") } }
                            } else {
                                rawMap["$sub.$simple"]
                            }
                        }
                        ScopedSymbolOwner.Unknown -> {
                            if (resolveNumericKind(clean) != null) null else rawMap[simple]
                        }
                    }
            }
        // `Option<NonZero…>` is the bare integer in C, zero for `None`; that form is not carried here.
        val isNullable = renderedKotlinType.trim().endsWith("?")
        if (rawSpec == null) {
            val declaredHere = simple in localDeclaredTypeNames || !headerContext.crateSymbolSubpackages[simple].isNullOrEmpty()
            return when {
                isNullable -> null
                declaredHere -> crateStructNamed(simple)?.let(::integerNewtypeSpec)
                else -> coreNonZeroAbiSpec(simple)
            }
        }
        val parts = rawSpec.split(':')
        if (parts.size != 3) return null
        if (parts[2] == NON_ZERO_WRAP_KIND) return if (isNullable) null else coreNonZeroAbiSpec(parts[1])
        val bridgeKind = CAbiBridgeKind.entries.firstOrNull { it.name == parts[1] } ?: return null
        if (bridgeKind == CAbiBridgeKind.I32) crateStructNamed(simple)?.let(::integerNewtypeSpec)?.let { return it }
        return TransparentNewtypeAbiSpec(fieldName = parts[0], bridgeKind = bridgeKind, wrapKind = parts[2])
    }

    internal fun isCrossFileFnPtrAlias(renderedKotlinType: String): Boolean {
        val fnSet = headerContext.crateFnPtrTypeAliases
        if (fnSet.isEmpty()) return false
        val clean = renderedKotlinType.removeSuffix("?").trim()
        val simple = clean.substringAfterLast('.')
        val projNs = headerContext.projectNamespace?.trim()?.removeSuffix(".")
        if ('.' in clean && !clean.startsWith("kotlin.")) {
            val relKey = if (!projNs.isNullOrEmpty() && clean.startsWith("$projNs.")) clean.removePrefix("$projNs.") else clean
            return relKey in fnSet
        }
        val curRel = headerContext.currentRelativeSourceDir?.replace('/', '.')?.takeIf { it.isNotEmpty() }
        val curSub = currentSubpackageKey()
        if (listOfNotNull(curSub, curRel).distinct().any { "$it.$simple" in fnSet }) return true
        return when (val owner = resolveScopedSymbolOwner(simple)) {
            is ScopedSymbolOwner.External -> false
            is ScopedSymbolOwner.CrateSubpackage -> {
                val sub = owner.subpkg
                if (sub.isEmpty()) {
                    simple in fnSet && fnSet.none { it.endsWith(".$simple") }
                } else {
                    "$sub.$simple" in fnSet
                }
            }
            ScopedSymbolOwner.Unknown -> resolveNumericKind(clean) == null && simple in fnSet
        }
    }

    private fun classifyScopedAbiBridge(
        synType: SynType?,
        renderedKotlinType: String,
        allowEnumParamBridge: Boolean = false,
    ): CAbiBridgeKind {
        if (isCFnPtrType(renderedKotlinType)) return CAbiBridgeKind.CALLBACK_PTR
        lookupTransparentNewtypeSpec(renderedKotlinType)?.takeIf { allowEnumParamBridge || !it.paramOnly }?.let { return it.bridgeKind }
        if (isCrossFileFnPtrAlias(renderedKotlinType)) {
            return CAbiBridgeKind.CALLBACK_PTR
        }
        if (!renderedKotlinType.endsWith("?") && isScopedStructType(renderedKotlinType)) {
            return CAbiBridgeKind.BY_VALUE_OBJECT
        }
        val baseBridge =
            classifyAbiBridge(
                synType = synType,
                renderedKotlinType = renderedKotlinType,
                cfgProfile = activeCfgProfile,
                resolveNumericKind = resolveNumericKind,
                resolveTypeAliasTarget = resolveTypeAliasTarget,
                resolvePointerAlias = ::lookupCrossFilePointerAlias,
            )
        if (allowEnumParamBridge && baseBridge == CAbiBridgeKind.BY_VALUE_OBJECT) {
            lookupScopedEnumParamSpec(renderedKotlinType)?.let { return it.bridgeKind }
        }
        return baseBridge
    }

    fun classifyParamAbiBridge(synType: SynType?, renderedKotlinType: String): CAbiBridgeKind =
        classifyScopedAbiBridge(synType, renderedKotlinType, allowEnumParamBridge = true)

    fun classifyReturnAbiBridge(synType: SynType?, renderedKotlinType: String): CAbiBridgeKind =
        classifyScopedAbiBridge(synType, renderedKotlinType, allowEnumParamBridge = true)

    fun hasInteropContent(): Boolean =
        preambles.isNotEmpty() || foreignFunctions.isNotEmpty() || foreignStatics.isNotEmpty() || inlineFunctions.isNotEmpty()

    fun recordImportLines(lines: List<String>) {
        for (line in lines) {
            val trimmed = line.trim().removePrefix("import ").trim()
            if (trimmed.isNotEmpty()) recordedImportLines += trimmed
        }
    }

    fun recordLocalTypeNames(names: Collection<String>) {
        localDeclaredTypeNames.addAll(names)
    }

    fun recordForeignModAttributes(attrs: List<Attribute>): ForeignLinkSpec? {
        val modSpecs = mutableListOf<ForeignLinkSpec>()
        for (attr in attrs) {
            val meta = attr.meta
            if (meta is Meta.List && meta.path.isIdent("link")) {
                extractLinkSpecsFromLinkArgs(meta.tokens, modSpecs)
            } else if (meta is Meta.List && meta.path.isIdent("cfg_attr")) {
                for (part in RustTokenCursor.splitMacroArguments(meta.tokens.clone()).drop(1)) {
                    val partCursor = RustTokenCursor(part)
                    val linkGroup = partCursor.groupAt(1, Delimiter.Parenthesis)
                    if (partCursor.size == 2 && partCursor.identAt(0) == "link" && linkGroup != null) {
                        extractLinkSpecsFromLinkArgs(linkGroup.stream(), modSpecs)
                    }
                }
            }
        }
        for (spec in modSpecs) {
            if (spec.name != "c") linkLibraries += spec.name
        }
        return modSpecs.firstOrNull { it.name !in UMBRELLA_LINK_LIBRARIES }
    }

    fun recordTopLevelInlineMacro(mac: Macro): Boolean {
        val lastSeg = mac.path.segments.last() ?: return false
        val macroName = lastSeg.ident.toString()
        if (macroName != "cpp" && macroName != "c" && macroName != "inline_c") return false
        if (macroName == "cpp") usesCppLanguage = true
        val cursor = RustTokenCursor(mac.tokens.clone().toList())
        val rawChunk =
            (if (cursor.size == 1) cursor.extractGroupInnerSource(source, 0, Delimiter.Brace) else null)
                ?.trim()
                ?: cursor.extractSliceSource(source).trim()
        if (rawChunk.isNotEmpty()) {
            preambles += rawChunk
            if (looksLikeCppCode(rawChunk)) usesCppLanguage = true
        }
        return true
    }

    private fun allocateUniqueWrapperSymbol(suffix: String): String {
        val baseWrapperName = "${cSymbolPrefixCamel}${toPascalCaseIdentifierPart(suffix)}"
        var wrapperName = baseWrapperName
        var dupIdx = 2
        while (!usedWrapperSymbolNames.add(wrapperName)) {
            wrapperName = "${baseWrapperName}$dupIdx"
            dupIdx++
        }
        return wrapperName
    }

    fun recordForeignFunction(
        visibilityPrefix: String,
        kotlinName: String,
        rawRustName: String,
        attrs: List<Attribute>,
        params: List<InteropParamSpec>,
        kotlinReturnType: String,
        returnSynType: SynType?,
        isVariadic: Boolean,
        returnDefaultExpr: String = defaultKotlinFallbackForBridge(classifyReturnAbiBridge(returnSynType, kotlinReturnType), kotlinReturnType),
        dllName: String? = null,
        linkLibrary: String? = null,
        linkKind: String? = null,
        isSystemAbi: Boolean = false,
        kotlinTypeParams: List<String> = emptyList(),
        layoutParams: List<String> = emptyList(),
        byValueResult: ByValueResultSpec? = null,
    ) {
        val linkName = linkNameOf(attrs) ?: rawRustName.removePrefix("r#")
        rememberCrateNativeGuard(linkName, rawRustName)
        if (byValueResult != null) {
            // The wrapper returns nothing: it is given the address the result is stored at, after the others.
            val slot =
                InteropParamSpec(
                    kotlinName = RESULT_SLOT_ADDRESS_LOCAL,
                    cName = RESULT_SLOT_C_PARAM,
                    kotlinType = "Long",
                    bridgeKind = CAbiBridgeKind.OPAQUE_PTR,
                    isResultSlot = true,
                )
            foreignFunctions +=
                ForeignFnInteropSpec(
                    visibilityPrefix = visibilityPrefix,
                    kotlinName = kotlinName,
                    cSymbolName = linkName,
                    wrapperSymbolName = allocateUniqueWrapperSymbol(kotlinName),
                    params = params.mapIndexed { idx, p -> p.copy(cName = sanitizeCParamIdentifier(p.cName, idx)) } + slot,
                    kotlinReturnType = "Unit",
                    cReturnType = cHeaderTypeForBridge(CAbiBridgeKind.VOID),
                    returnBridgeKind = CAbiBridgeKind.VOID,
                    isVariadic = isVariadic,
                    returnDefaultExpr = "",
                    dllName = dllName,
                    linkLibrary = linkLibrary,
                    linkKind = linkKind,
                    isSystemAbi = isSystemAbi,
                    kotlinTypeParams = kotlinTypeParams,
                    layoutParams = layoutParams,
                    byValueResult = byValueResult,
                )
            return
        }
        val retBridge = classifyReturnAbiBridge(returnSynType, kotlinReturnType)
        foreignFunctions +=
            ForeignFnInteropSpec(
                visibilityPrefix = visibilityPrefix,
                kotlinName = kotlinName,
                cSymbolName = linkName,
                wrapperSymbolName = allocateUniqueWrapperSymbol(kotlinName),
                params = params.mapIndexed { idx, p -> p.copy(cName = sanitizeCParamIdentifier(p.cName, idx)) },
                kotlinReturnType = kotlinReturnType,
                cReturnType = cHeaderTypeForBridge(retBridge),
                returnBridgeKind = retBridge,
                isVariadic = isVariadic,
                returnDefaultExpr = returnDefaultExpr,
                dllName = dllName,
                linkLibrary = linkLibrary,
                linkKind = linkKind,
                isSystemAbi = isSystemAbi,
                kotlinTypeParams = kotlinTypeParams,
                layoutParams = layoutParams,
                pointerWidthCReturnType = pointerWidthCTypeOf(returnSynType).takeIf { retBridge in POINTER_WIDTH_BRIDGES },
            )
    }

    fun recordForeignStatic(
        visibilityPrefix: String,
        kotlinName: String,
        rawRustName: String,
        attrs: List<Attribute>,
        synType: SynType? = null,
        kotlinType: String,
        isMutable: Boolean,
        defaultExpr: String,
        valueLayoutExpr: String? = null,
        valueLayoutImports: List<String> = emptyList(),
    ) {
        val linkName = linkNameOf(attrs) ?: rawRustName.removePrefix("r#")
        rememberCrateNativeGuard(linkName, rawRustName)
        val rawBridge = classifyReturnAbiBridge(synType, kotlinType)
        // Rust reaches an atomic static by its address and stores through it; so does the Kotlin side. A static
        // of struct type is read and written at that address through its layout.
        val atomicLayout =
            kotlinType
                .trim()
                .takeIf { !isMutable && it.substringAfterLast('.') in CORE_ATOMIC_TYPES && it.substringAfterLast('.') !in localDeclaredTypeNames }
                ?.let { "$it.TYPE_LAYOUT" }
        val addressLayoutExpr = atomicLayout ?: valueLayoutExpr.takeIf { rawBridge == CAbiBridgeKind.BY_VALUE_OBJECT }
        val bridgeKind =
            if (addressLayoutExpr != null ||
                (
                    (rawBridge == CAbiBridgeKind.CONST_CSTR || rawBridge == CAbiBridgeKind.MUT_CSTR) &&
                        kotlinType != "String?" && kotlinType != "String"
                )
            ) {
                CAbiBridgeKind.OPAQUE_PTR
            } else {
                rawBridge
            }
        foreignStatics +=
            ForeignStaticInteropSpec(
                visibilityPrefix = visibilityPrefix,
                kotlinName = kotlinName,
                cSymbolName = linkName,
                getterSymbolName = allocateUniqueWrapperSymbol("get_$kotlinName"),
                setterSymbolName = allocateUniqueWrapperSymbol("set_$kotlinName"),
                kotlinType = kotlinType,
                bridgeKind = bridgeKind,
                isMutable = isMutable,
                defaultExpr = defaultExpr,
                addressLayoutExpr = addressLayoutExpr,
                addressLayoutImports = if (atomicLayout == null && addressLayoutExpr != null) valueLayoutImports else emptyList(),
            )
    }

    /** The C symbol a foreign item binds: its `link_name`, else its own name. */
    internal fun foreignLinkName(attrs: List<Attribute>, rawRustName: String): String =
        linkNameOf(attrs) ?: rawRustName.removePrefix("r#")

    /**
     * Whether a type of a foreign declaration is a C function pointer: null when it is not, else whether it may
     * be null (an `Option` of one). Rust hands C the function's address there, so the Kotlin type is the address
     * too, [C_FN_PTR_TYPE], and never a Kotlin function, which has none.
     */
    internal fun foreignFunctionPointerNullability(synType: SynType?): Boolean? {
        if (headerContext.rawAbiMode || synType == null) return null
        val unwrapped = unwrapTypeAliases(synType, resolveTypeAliasTarget)
        if (unwrapped is SynType.FnPtr) return false
        if (unwrapped is SynType.Path && unwrapped.qself == null) {
            val lastSeg = unwrapped.path.segments.last()
            if (lastSeg?.cleanIdent() == "Option") {
                val inner = lastSeg.arguments.firstAngleTypeArg()
                if (inner != null && unwrapTypeAliases(inner, resolveTypeAliasTarget) is SynType.FnPtr) return true
            }
        }
        return null
    }

    /**
     * Whether [synType] is an explicit `extern` function pointer (e.g. `extern "C" fn(...)`) or `Option` of one.
     * Used for `#[repr(C)]` struct and union fields, where an explicit ABI marks a C function address while a plain
     * Rust `fn(...)` remains a Kotlin callable.
     */
    internal fun explicitExternFnPtrNullability(synType: SynType?): Boolean? {
        if (headerContext.rawAbiMode || synType == null) return null
        val unwrapped = unwrapTypeAliases(synType, resolveTypeAliasTarget)
        if (unwrapped is SynType.FnPtr && unwrapped.abi != null) return false
        if (unwrapped is SynType.Path && unwrapped.qself == null) {
            val lastSeg = unwrapped.path.segments.last()
            if (lastSeg?.cleanIdent() == "Option") {
                val inner = lastSeg.arguments.firstAngleTypeArg()?.let { unwrapTypeAliases(it, resolveTypeAliasTarget) }
                if (inner is SynType.FnPtr && inner.abi != null) return true
            }
        }
        return null
    }

    /** The import of [C_FN_PTR_TYPE], unless this file is in its package. */
    internal fun cFnPtrImport(pkgName: String?): String? {
        val pkg = "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.ffi"
        return if (pkgName == pkg) null else "$pkg.$C_FN_PTR_TYPE"
    }

    private val foreignFunctionAddressNames = linkedMapOf<String, String>()

    /**
     * The property that is the address of the C function [cSymbolName], declared once however often the function
     * is used as a value. Its getter finds the symbol the way a static bound by its address is found.
     */
    fun recordForeignFunctionAddress(
        fnKotlinName: String,
        cSymbolName: String,
        existingScopeNames: Set<String>,
    ): String =
        foreignFunctionAddressNames.getOrPut(cSymbolName) {
            var name = "${fnKotlinName}Address"
            var suffix = 2
            while (name in existingScopeNames || name in localDeclaredTypeNames || !allocatedHoistedExpectNames.add(name)) {
                name = "${fnKotlinName}Address$suffix"
                suffix++
            }
            foreignStatics +=
                ForeignStaticInteropSpec(
                    visibilityPrefix = "internal ",
                    kotlinName = name,
                    cSymbolName = cSymbolName,
                    getterSymbolName = allocateUniqueWrapperSymbol("get_$name"),
                    setterSymbolName = allocateUniqueWrapperSymbol("set_$name"),
                    kotlinType = "Long",
                    bridgeKind = CAbiBridgeKind.OPAQUE_PTR,
                    isMutable = false,
                    defaultExpr = "0L",
                    isSymbolAddress = true,
                )
            recordHoistedExpectDeclaration("internal expect val $name: Long")
            name
        }

    /** The foreign function that binds [cSymbolName], once its declaration has been read. */
    internal fun foreignFunctionOfSymbol(cSymbolName: String): ForeignFnInteropSpec? =
        foreignFunctions.firstOrNull { it.cSymbolName == cSymbolName }

    fun recordInlineExpressionMacro(
        mac: Macro,
        enclosingFnKotlinName: String?,
        renderRustType: (SynType, Boolean) -> String,
        resolveLocalExprName: (String) -> String,
    ): String? {
        val lastSeg = mac.path.segments.last() ?: return null
        val macroName = lastSeg.ident.toString()
        if (macroName != "cpp" && macroName != "c" && macroName != "inline_c") return null
        val parsed = InlineCMacroTokenParser(source, mac.tokens).parse(isCpp = macroName == "cpp") ?: return null
        if (parsed.isCpp || looksLikeCppCode(parsed.rawBody)) {
            usesCppLanguage = true
        }
        val idx = inlineCounter++
        val basePrefix = enclosingFnKotlinName?.takeIf { it.isNotEmpty() } ?: "inlineBlock"
        val suffixTag = if (parsed.isCpp) "Cpp" else "C"
        val helperKtName = if (idx == 0) "${basePrefix}$suffixTag" else "${basePrefix}$suffixTag$idx"
        val wrapperSymbol = "${cSymbolPrefixCamel}Inline${idx}${toPascalCaseIdentifierPart(basePrefix)}"
        usedWrapperSymbolNames += wrapperSymbol

        fun resolveInlineBridgeTriple(
            rustTy: SynType?,
            explicitC: String?,
            isParam: Boolean,
            defaultKt: String,
            defaultBridge: CAbiBridgeKind,
        ): Triple<String, CAbiBridgeKind, String> {
            val cleanC = explicitC?.trim()
            val ktTy =
                when {
                    rustTy != null -> renderRustType(rustTy, isParam)
                    cleanC != null -> inferKotlinTypeFromCType(cleanC, headerContext.rawAbiMode, activeCfgProfile)
                    else -> defaultKt
                }
            val bridge =
                when {
                    rustTy != null -> if (isParam) classifyParamAbiBridge(rustTy, ktTy) else classifyReturnAbiBridge(rustTy, ktTy)
                    cleanC != null -> classifyExplicitCTypeBridge(cleanC, activeCfgProfile)
                    else -> defaultBridge
                }
            val finalC = cleanC?.takeIf { it.isNotEmpty() } ?: cHeaderTypeForBridge(bridge)
            return Triple(ktTy, bridge, finalC)
        }

        val paramSpecs =
            parsed.captureArgs.mapIndexed { pIdx, cap ->
                val ktParamName = rustValueIdentToKotlin(cap.rawRustIdent).ifEmpty { "arg$pIdx" }
                val cParamName = sanitizeCParamIdentifier(cap.rawRustIdent.removePrefix("r#").ifEmpty { "arg$pIdx" }, pIdx)
                val (ktType, bridge, finalCType) =
                    resolveInlineBridgeTriple(cap.rustType, cap.explicitCType, true, "Long", CAbiBridgeKind.I64)
                InteropParamSpec(ktParamName, cParamName, ktType, finalCType, bridge)
            }

        val (ktReturnType, retBridge, finalCRetType) =
            resolveInlineBridgeTriple(parsed.returnRustType, parsed.explicitCReturnType, false, "Unit", CAbiBridgeKind.VOID)

        inlineFunctions +=
            InlineCFunctionSpec(
                visibilityPrefix = "internal ",
                kotlinName = helperKtName,
                wrapperSymbolName = wrapperSymbol,
                params = paramSpecs,
                kotlinReturnType = ktReturnType,
                cReturnType = finalCRetType,
                returnBridgeKind = retBridge,
                rawBody = parsed.rawBody,
                isCpp = parsed.isCpp,
                returnDefaultExpr = defaultKotlinFallbackForBridge(retBridge, ktReturnType),
            )

        val callArgs = parsed.captureArgs.joinToString(", ") { resolveLocalExprName(it.rawRustIdent.removePrefix("r#")) }
        return "$helperKtName($callArgs)"
    }

    fun allocateHoistedExpectName(
        enclosingFnKotlinName: String?,
        baseKotlinName: String,
        existingScopeNames: Set<String>,
    ): String {
        val cleanBase = baseKotlinName.removePrefix("extern")
        val pascalBase = cleanBase.replaceFirstChar { it.uppercaseChar() }
        val prefix = enclosingFnKotlinName?.takeIf { it.isNotEmpty() }
        val seed = if (prefix != null) "${prefix}Extern$pascalBase" else "extern$pascalBase"
        var candidate = seed
        var suffix = 2
        while (candidate in existingScopeNames ||
            candidate in localDeclaredTypeNames ||
            !allocatedHoistedExpectNames.add(candidate)
        ) {
            candidate = "$seed$suffix"
            suffix++
        }
        return candidate
    }

    fun recordHoistedExpectDeclaration(declaration: String) {
        if (emitsExpectDeclarations) hoistedExpectDeclarations += declaration
    }

    fun renderInlineExpectDeclarations(): List<String> {
        if (!emitsExpectDeclarations) return emptyList()
        val pendingHoisted = hoistedExpectDeclarations.subList(renderedHoistedExpectCount, hoistedExpectDeclarations.size).toList()
        renderedHoistedExpectCount = hoistedExpectDeclarations.size
        val pending = inlineFunctions.subList(renderedInlineExpectCount, inlineFunctions.size)
        renderedInlineExpectCount = inlineFunctions.size
        val renderedInline =
            pending.map { fn ->
                val paramsStr = formatKotlinActualParamsSig(fn.params, isVariadic = false)
                val retSuffix = if (fn.returnBridgeKind == CAbiBridgeKind.VOID) "" else ": ${fn.kotlinReturnType}"
                "${fn.visibilityPrefix}expect fun ${fn.kotlinName}($paramsStr)$retSuffix"
            }
        return pendingHoisted + renderedInline
    }

    fun emitCompanionFiles(): List<CompanionInteropFile> {
        // WebAssembly is an architecture of its own, which has no part in the code of another.
        val hasWasm = cArchitectureConditionForSourceRoot(kotlinSourceRoot) == null
        val hasBindings = hasInteropContent()
        // Every other target's C is linked with assembly that defines what the crate writes in Rust for the rest.
        if (!hasBindings && !(hasWasm && kotlinPlatform == null && functionsCalledByC.isNotEmpty())) return emptyList()
        val localStemSnake = computeStemSnake(headerContext)
        // The JVM gives each file a class named for it: the actuals of a test file, of an architecture's part of a module
        // or of a feature's must not take the name that the module's own actuals have.
        val localStemPascal =
            KotlinNamingPolicy.Default.toTypeIdentifier(localStemSnake, allowRawAbi = false) +
                when {
                    isSharedTestSourceSet -> kotlinSourceSet.replaceFirstChar(Char::uppercaseChar)
                    isArchitectureSourceSet || isFeaturePart ->
                        KotlinNamingPolicy.Default.toTypeIdentifier(kotlinSourceSet.removeSuffix("Main"), allowRawAbi = false)
                    else -> ""
                }
        val cinteropStemSnake = computeCInteropStemSnake(headerContext) + sourceSetSuffix
        val cinteropStemPascal = KotlinNamingPolicy.Default.toTypeIdentifier(cinteropStemSnake, allowRawAbi = false)
        val ffiModName = computeFfiModuleNameLower(headerContext)

        val headerFileName = "${cinteropStemSnake}_wrapper.h"
        val sourceExt = if (usesCppLanguage) "cpp" else "c"
        val pkgName = headerContext.packageName
        val cinteropPkg = if (!pkgName.isNullOrBlank()) "$pkgName.cinterop" else "ffi.cinterop"
        val jniObjectName = "${cinteropStemPascal}JniBridge"
        val jniLibName = "${ffiModName}_jni"

        fun file(path: String, kind: CompanionInteropKind, content: String): CompanionInteropFile =
            CompanionInteropFile(relativePath = path, kind = kind, content = content, ffiModuleName = ffiModName)

        val wasmWasiFile = {
            file("${localStemPascal}WasmWasiActuals.kt", CompanionInteropKind.WasmWasiKotlinActuals, buildWasmWasiActualsKotlinContent(pkgName))
                .copy(callsFromC = wasiCallsFromC(pkgName))
        }
        if (!hasBindings) return listOf(wasmWasiFile())
        return buildList {
            if (kotlinPlatform == null || kotlinPlatform == FfiKotlinPlatform.Native) {
                add(file("$cinteropStemPascal.def", CompanionInteropKind.CInteropDef, buildDefFileContent(cinteropPkg, headerFileName, cinteropStemSnake)))
                add(
                    file(
                        headerFileName,
                        CompanionInteropKind.CHeader,
                        withinCArchitectureCondition(buildCHeaderContent(cinteropStemSnake), cArchitectureCondition, isHeader = true),
                    ),
                )
                add(
                    file(
                        "${cinteropStemSnake}_wrapper.$sourceExt",
                        if (usesCppLanguage) CompanionInteropKind.CppSource else CompanionInteropKind.CSource,
                        withinCArchitectureCondition(buildCOrCppSourceContent(headerFileName), cArchitectureCondition, isHeader = false),
                    ),
                )
                add(file("${localStemPascal}NativeActuals.kt", CompanionInteropKind.NativeKotlinActuals, buildNativeActualsKotlinContent(pkgName, cinteropPkg)))
            }
            if (kotlinPlatform == null || kotlinPlatform == FfiKotlinPlatform.Jvm) {
                add(
                    file(
                        "${localStemPascal}JvmActuals.kt",
                        CompanionInteropKind.JvmKotlinActuals,
                        buildJvmOrAndroidActualsKotlinContent(pkgName, jniObjectName, jniLibName, includeJarResourceLoader = true),
                    ),
                )
            }
            if (kotlinPlatform == null || kotlinPlatform == FfiKotlinPlatform.AndroidJvm) {
                add(
                    file(
                        "${localStemPascal}AndroidActuals.kt",
                        CompanionInteropKind.AndroidKotlinActuals,
                        buildJvmOrAndroidActualsKotlinContent(pkgName, jniObjectName, jniLibName, includeJarResourceLoader = false),
                    ),
                )
            }
            if (kotlinPlatform == null || kotlinPlatform in setOf(FfiKotlinPlatform.Jvm, FfiKotlinPlatform.AndroidJvm)) {
                val jniSource = buildJniCSourceContent(pkgName, jniObjectName)
                // Desktop and Android JNI tasks read the same C source directory.
                val compilationGuard =
                    when (kotlinPlatform) {
                        FfiKotlinPlatform.AndroidJvm -> "defined(__ANDROID__)"
                        FfiKotlinPlatform.Jvm -> "!defined(__ANDROID__)"
                        else -> null
                    }
                val content = if (compilationGuard == null) jniSource else "#if $compilationGuard\n$jniSource\n#endif\n"
                add(
                    file(
                        "${cSymbolPrefix}_jni.c",
                        CompanionInteropKind.JniCSource,
                        withinCArchitectureCondition(content, cArchitectureCondition, isHeader = false),
                    ),
                )
            }
            if (kotlinPlatform == null) {
                add(file("${localStemPascal}JsActuals.kt", CompanionInteropKind.JsKotlinActuals, buildJsActualsKotlinContent(pkgName, cinteropStemPascal, ffiModName)))
                add(
                    file(
                        "${cSymbolPrefix}_bindings.cpp",
                        CompanionInteropKind.NapiCppSource,
                        withinCArchitectureCondition(buildNapiCppSourceContent(cinteropStemSnake), cArchitectureCondition, isHeader = false),
                    ),
                )
                add(file("package.json", CompanionInteropKind.NapiDistFile, buildNapiPackageJsonContent(ffiModName)))
                add(file("binding.gyp", CompanionInteropKind.NapiDistFile, buildNapiBindingGypContent(ffiModName, cSymbolPrefix)))
                add(file("index.js", CompanionInteropKind.NapiDistFile, buildNapiIndexJsContent(ffiModName)))
                if (hasWasm) {
                    add(
                        file(
                            "${localStemPascal}WasmJsActuals.kt",
                            CompanionInteropKind.WasmJsKotlinActuals,
                            buildWasmJsActualsKotlinContent(pkgName, cinteropStemPascal, ffiModName),
                        ),
                    )
                }
            }
            if ((kotlinPlatform == null && hasWasm) || kotlinPlatform == FfiKotlinPlatform.WasmWasi) {
                add(wasmWasiFile())
            }
        }
    }

    internal fun isBridgeableInCWrapper(fn: ForeignFnInteropSpec): Boolean =
        (!fn.isVariadic || fn.params.isNotEmpty()) &&
            fn.returnBridgeKind != CAbiBridgeKind.BY_VALUE_OBJECT &&
            fn.params.none { it.bridgeKind == CAbiBridgeKind.BY_VALUE_OBJECT }

    internal fun isBridgeableStaticInCWrapper(st: ForeignStaticInteropSpec): Boolean =
        st.bridgeKind != CAbiBridgeKind.BY_VALUE_OBJECT &&
            st.bridgeKind != CAbiBridgeKind.VOID &&
            st.bridgeKind != CAbiBridgeKind.NEVER

    internal fun isBridgeableInlineInCWrapper(fn: InlineCFunctionSpec): Boolean =
        fn.returnBridgeKind != CAbiBridgeKind.BY_VALUE_OBJECT &&
            fn.params.none { it.bridgeKind == CAbiBridgeKind.BY_VALUE_OBJECT }

    /** Whether the crate's own C, which the port compiles, defines [symbol]: such a symbol is linked, not looked up. */
    internal fun isCrateNativeSymbol(symbol: String): Boolean = symbol in TranslationSession.crateNativeSymbols

    private val crateNativeGuards = hashMapOf<String, String>()

    private fun rememberCrateNativeGuard(cSymbol: String, rawRustName: String) {
        if (!isCrateNativeSymbol(cSymbol)) return
        TranslationSession.crateNativeNameConditions[rawRustName.removePrefix("r#")]?.let { crateNativeGuards[cSymbol] = it }
    }

    /**
     * The C condition under which the Rust names [cSymbol], a symbol the crate's own C defines, or null when it
     * names it everywhere. The C has the symbol where the Rust uses it, so a wrapper calls it there alone.
     */
    internal fun crateNativeSymbolGuard(cSymbol: String): String? = crateNativeGuards[cSymbol]

    /** The C condition for the one architecture this file's source set is compiled for, or null. */
    internal val cArchitectureCondition: String?
        get() = cArchitectureConditionForSourceRoot(kotlinSourceRoot)

    internal fun canCallDirectlyInCWrapper(fn: ForeignFnInteropSpec): Boolean {
        if (!isBridgeableInCWrapper(fn) || fn.dllName != null || fn.isVariadic) return false
        if (isCrateNativeSymbol(fn.cSymbolName)) return true
        if (isAtexitForeignFn(fn)) return false
        if (fn.returnBridgeKind == CAbiBridgeKind.CALLBACK_PTR || fn.params.any { it.bridgeKind == CAbiBridgeKind.CALLBACK_PTR }) {
            return false
        }
        return preambles.any { CHostPreambleTokenScanner(it).containsCIdentifier(fn.cSymbolName) } || isDirectCallSafeSymbol(fn)
    }

    internal fun finalizeActualsKotlinFile(
        sb: StringBuilder,
        actualBlocks: List<String>,
        imports: MutableSet<String>,
        pkgName: String?,
        leadingComment: String? = null,
    ): String {
        val bodyJoined = PhantomRawPointerTypeStripper.strip(actualBlocks.joinToString("\n\n"))
        addRecordedImportsForBody(bodyJoined, pkgName, imports)
        if (imports.isNotEmpty()) {
            for (imp in sortImportsForKtlint(imports)) {
                sb.append("import ").append(imp).append('\n')
            }
            sb.append('\n')
        }
        if (leadingComment != null) {
            sb.append(leadingComment).append('\n')
        }
        sb.append(bodyJoined)
        if (actualBlocks.isNotEmpty()) {
            sb.append('\n')
        }
        return sb.toString()
    }

    internal fun renderBridgeReturnConversion(
        rawCall: String,
        kotlinReturnType: String,
        returnBridgeKind: CAbiBridgeKind,
        returnDefaultExpr: String,
        pkgName: String?,
        importsOut: MutableSet<String>,
        profile: BridgeReturnConversionProfile,
    ): String {
        val retNonNullNumeric = if (!kotlinReturnType.endsWith("?")) resolveNumericKind(kotlinReturnType) else null
        val isRawPointerReturn = headerContext.rawAbiMode || kotlinReturnType == "Long" || retNonNullNumeric != null
        val desc = bridgeDescriptorFor(returnBridgeKind)
        val transSpec = lookupTransparentNewtypeSpec(kotlinReturnType)
        val enumRetSpec = if (transSpec == null && !kotlinReturnType.endsWith("?")) lookupScopedEnumParamSpec(kotlinReturnType) else null
        val wrapScalarIfTransparent: (String) -> String = { expr ->
            val ctorName = kotlinReturnType.removeSuffix("?").trim()
            val held = transSpec?.valueKind
            val heldExpr = if (held == null || held == desc.numericKind) expr else "($expr).${conversionMethodForNumericKind(held)}()"
            when {
                transSpec?.wrapKind == "DIRECT_CTOR" -> "$ctorName($heldExpr)"
                transSpec?.wrapKind == WRAPPING_WRAP_KIND -> {
                    importsOut += "${CoreIntrinsicLowering.resolveCoreNamespace(headerContext)}.num.wrapping.Wrapping"
                    "$ctorName(Wrapping($heldExpr))"
                }
                transSpec?.wrapKind == NON_ZERO_WRAP_KIND -> "$ctorName.newUnchecked($heldExpr)"
                enumRetSpec != null -> {
                    val value = enumRetSpec.valueNumericKind
                    val valueExpr = if (value == null || value == desc.numericKind) expr else "($expr).${conversionMethodForNumericKind(value)}()"
                    "$ctorName.fromValue($valueExpr)"
                }
                else -> expr
            }
        }
        return when (returnBridgeKind) {
            CAbiBridgeKind.VOID -> rawCall
            CAbiBridgeKind.BOOL ->
                if (transSpec != null && transSpec.wrapKind == "DIRECT_CTOR") {
                    "${kotlinReturnType.removeSuffix("?").trim()}(${profile.boolExpr})"
                } else {
                    profile.boolExpr
                }
            CAbiBridgeKind.F32 ->
                wrapScalarIfTransparent(
                    if (retNonNullNumeric != null && retNonNullNumeric != NumericKind.F32) {
                        val recv =
                            if (KotlinTokenWalker.hasNoTopLevelSpacesOrColons(profile.f32Expr)) {
                                profile.f32Expr
                            } else {
                                "(${profile.f32Expr})"
                            }
                        "$recv.${conversionMethodForNumericKind(retNonNullNumeric)}()"
                    } else {
                        profile.f32Expr
                    },
                )
            CAbiBridgeKind.F64 ->
                wrapScalarIfTransparent(
                    if (retNonNullNumeric != null && retNonNullNumeric != NumericKind.F64) {
                        val recv =
                            if (KotlinTokenWalker.hasNoTopLevelSpacesOrColons(profile.f64Expr)) {
                                profile.f64Expr
                            } else {
                                "(${profile.f64Expr})"
                            }
                        "$recv.${conversionMethodForNumericKind(retNonNullNumeric)}()"
                    } else {
                        profile.f64Expr
                    },
                )
            CAbiBridgeKind.I8, CAbiBridgeKind.U8,
            CAbiBridgeKind.I16, CAbiBridgeKind.U16,
            CAbiBridgeKind.I32, CAbiBridgeKind.U32,
            -> {
                val targetKind = desc.numericKind!!
                val baseScalar =
                    if (retNonNullNumeric != null && retNonNullNumeric != targetKind) {
                        "${profile.subIntBase}.${conversionMethodForNumericKind(retNonNullNumeric)}()"
                    } else if (profile.nativeTypedIntegrals) {
                        profile.subIntBase
                    } else {
                        val isUnsigned =
                            returnBridgeKind == CAbiBridgeKind.U8 ||
                                returnBridgeKind == CAbiBridgeKind.U16 ||
                                returnBridgeKind == CAbiBridgeKind.U32
                        val conv = if (profile.signedSubIntKeepsRaw && !isUnsigned) null else desc.defaultReturnConv
                        if (conv == null) profile.subIntBase else "${profile.subIntBase}.$conv()"
                    }
                wrapScalarIfTransparent(baseScalar)
            }
            CAbiBridgeKind.I64 ->
                wrapScalarIfTransparent(
                    if (retNonNullNumeric != null && retNonNullNumeric != NumericKind.I64) {
                        "${profile.i64Base}.${conversionMethodForNumericKind(retNonNullNumeric)}()"
                    } else {
                        profile.i64Base
                    },
                )
            CAbiBridgeKind.U64 ->
                wrapScalarIfTransparent(
                    if (retNonNullNumeric != null && retNonNullNumeric != NumericKind.U64) {
                        "${profile.u64Base}.${conversionMethodForNumericKind(retNonNullNumeric)}()"
                    } else if (!profile.nativeTypedIntegrals && profile.u64Base == rawCall) {
                        "$rawCall.toULong()"
                    } else {
                        profile.u64Base
                    },
                )
            CAbiBridgeKind.CALLBACK_PTR ->
                if (isRawPointerReturn) {
                    profile.pointerImport?.let { importsOut += it }
                    renderRawPointerNumericReturn(profile, kotlinReturnType, retNonNullNumeric, profile.callbackConvertsNonLongNumeric)
                } else if (isCFnPtrType(kotlinReturnType)) {
                    // The function pointer C returns is the address it gave; a null one is no function.
                    profile.pointerImport?.let { importsOut += it }
                    cFnPtrImport(pkgName)?.let { importsOut += it }
                    if (kotlinReturnType.endsWith("?")) {
                        "(${profile.ptrLongExpr}).let { if (it == 0L) null else $C_FN_PTR_TYPE.fromRawAddress(it) }"
                    } else {
                        "$C_FN_PTR_TYPE.fromRawAddress(${profile.ptrLongExpr})"
                    }
                } else {
                    throw UncarriedForeignItemException(
                        "A foreign function cannot be bound: its result $kotlinReturnType is a function pointer of a type whose C address cannot be made a value",
                    )
                }
            CAbiBridgeKind.CONST_CSTR,
            CAbiBridgeKind.MUT_CSTR,
            CAbiBridgeKind.OPAQUE_PTR,
            CAbiBridgeKind.FILE_PTR,
            CAbiBridgeKind.DIR_PTR,
            -> {
                profile.pointerImport?.let { importsOut += it }
                if (isRawPointerReturn) {
                    renderRawPointerNumericReturn(profile, kotlinReturnType, retNonNullNumeric, allowNonLongConversion = true)
                } else if (transSpec != null) {
                    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
                    val simpleRet = kotlinReturnType.removeSuffix("?").substringAfterLast('.').trim()
                    when (transSpec.wrapKind) {
                        "NON_NULL_PTR" -> {
                            importsOut += "$coreNs.ptr.nonnull.NonNull"
                            if (pkgName != "$coreNs.ptr") importsOut += "$coreNs.ptr.MutPtr"
                            if (kotlinReturnType.endsWith("?")) {
                                "(${profile.ptrLongExpr}).let { if (it == 0L) null else $simpleRet(NonNull.newUnchecked(MutPtr(it))) }"
                            } else {
                                "$simpleRet(NonNull.newUnchecked(MutPtr(${profile.ptrLongExpr})))"
                            }
                        }
                        "CONST_PTR" -> {
                            if (pkgName != "$coreNs.ptr") importsOut += "$coreNs.ptr.ConstPtr"
                            "$simpleRet(ConstPtr(${profile.ptrLongExpr}))"
                        }
                        "MUT_PTR" -> {
                            if (pkgName != "$coreNs.ptr") importsOut += "$coreNs.ptr.MutPtr"
                            "$simpleRet(MutPtr(${profile.ptrLongExpr}))"
                        }
                        "HANDLE_LONG" ->
                            if (kotlinReturnType.endsWith("?")) {
                                "(${profile.ptrLongExpr}).let { if (it == 0L) null else $simpleRet(it) }"
                            } else {
                                "$simpleRet(${profile.ptrLongExpr})"
                            }
                        else ->
                            wrapLongAddressForPointerReturn(
                                addrExpr = profile.ptrLongExpr,
                                kotlinReturnType = kotlinReturnType,
                                returnBridgeKind = returnBridgeKind,
                                returnDefaultExpr = returnDefaultExpr,
                                pkgName = pkgName,
                                importsOut = importsOut,
                            )
                    }
                } else {
                    wrapLongAddressForPointerReturn(
                        addrExpr = profile.ptrLongExpr,
                        kotlinReturnType = kotlinReturnType,
                        returnBridgeKind = returnBridgeKind,
                        returnDefaultExpr = returnDefaultExpr,
                        pkgName = pkgName,
                        importsOut = importsOut,
                    )
                }
            }
            else -> profile.fallbackNonScalar
        }
    }

    private fun renderRawPointerNumericReturn(
        profile: BridgeReturnConversionProfile,
        kotlinReturnType: String,
        retNonNullNumeric: NumericKind?,
        allowNonLongConversion: Boolean,
    ): String =
        if (!allowNonLongConversion ||
            retNonNullNumeric == NumericKind.I64 ||
            kotlinReturnType == "Long" ||
            retNonNullNumeric == null
        ) {
            profile.ptrLongExpr
        } else {
            "${profile.ptrLongReceiverExpr}.${conversionMethodForNumericKind(retNonNullNumeric)}()"
        }

    internal fun addRecordedImportsForBody(
        bodyText: String,
        pkgName: String?,
        importsOut: MutableSet<String>,
    ) {
        val usedIdents = extractIdentifierTokens(bodyText)
        val localDeclaredNames = declaredModuleSymbolNames()
        val explicitlyImportedNames =
            importsOut
                .filterNot { it.endsWith(".*") }
                .mapTo(linkedSetOf(), ::extractImportLocalName)
        for (imp in recordedImportLines) {
            if (imp.endsWith(".*")) continue
            val simpleName = extractImportLocalName(imp)
            if (simpleName in usedIdents && simpleName !in localDeclaredNames) {
                val aliasSep = imp.indexOf(" as ")
                val impPkg = if (aliasSep > 0) imp.substring(0, aliasSep).trim().substringBeforeLast('.') else imp.substringBeforeLast('.')
                if (impPkg != pkgName) {
                    importsOut += imp
                }
                explicitlyImportedNames += simpleName
            }
        }
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
        val extCoreSymbols = headerContext.externalCrateSymbolPackages["core"]
        val cVoidSub = headerContext.crateSymbolSubpackages["CVoid"]?.firstOrNull()
        val rawProjNs = headerContext.projectNamespace
        val projNs = rawProjNs?.trim()?.removeSuffix(".").orEmpty()
        val cVoidPkg =
            when {
                cVoidSub != null && projNs.isNotEmpty() -> if (cVoidSub.isEmpty()) projNs else "$projNs.$cVoidSub"
                else -> {
                    val extCVoid = extCoreSymbols?.get("CVoid")
                    extCVoid?.filter { ".ffi." in it || it.endsWith(".ffi") }?.minByOrNull { it.length }
                        ?: extCVoid?.minByOrNull { it.length }
                        ?: "$coreNs.ffi"
                }
            }
        val ffiPairs =
            buildList {
                add("ConstPtr" to "$coreNs.ptr")
                add("MutPtr" to "$coreNs.ptr")
                add("Ref" to "$coreNs.ptr")
                add("MutRef" to "$coreNs.ptr")
                add("SliceRef" to "$coreNs.ptr")
                add("SliceMut" to "$coreNs.ptr")
                add("RustArray" to "$coreNs.array")
                add("RustMutableReference" to "$coreNs.mem")
                // A generic struct's layout is built from its arguments' layouts: `BitLength.typeLayout<CInt>(PrimitiveLayouts.I32)`.
                add("PrimitiveLayouts" to "$coreNs.mem")
                add("F16" to coreNs)
                add("F128" to coreNs)
                add("I128" to coreNs)
                add("U128" to coreNs)
                for (name in listOf("Usize", "Isize", "toUsize", "toIsize")) add(name to coreNs)
                for (name in C_CONVERSIONS) add(name to "$coreNs.ffi.primitives")
                add("CVoid" to cVoidPkg)
                if (!headerContext.rawAbiMode) {
                    for (ffiSym in CoreIntrinsicLowering.STDLIB_CORE_FFI_SYMBOLS.values.distinct()) {
                        if (ffiSym != "CVoid") {
                            add(ffiSym to CoreIntrinsicLowering.defaultStdlibFfiSymbolPackage(ffiSym, coreNs, allocNs))
                        }
                    }
                    add("CString" to CoreIntrinsicLowering.defaultStdlibFfiSymbolPackage("CString", coreNs, allocNs))
                }
            }
        for ((sym, targetPkg) in ffiPairs) {
            if (targetPkg != pkgName && sym in usedIdents && sym !in localDeclaredNames && sym !in explicitlyImportedNames) {
                importsOut += "$targetPkg.$sym"
                explicitlyImportedNames += sym
            }
        }
        val hasUnresolvedTypeIdent =
            usedIdents.any { ident ->
                ident !in BUILTIN_KOTLIN_IDENTS &&
                    ident !in localDeclaredNames &&
                    ident !in explicitlyImportedNames &&
                    (ident.first().isUpperCase() || ident.endsWith("_t") || ident.startsWith("c_") || ident.startsWith("__"))
            }
        if (hasUnresolvedTypeIdent) {
            for (imp in recordedImportLines) {
                if (imp.endsWith(".*") && imp.removeSuffix(".*") != pkgName) {
                    importsOut += imp
                }
            }
        }
        val rawIdents = extractIdentifierTokens(bodyText, includeBuiltins = true)
        importsOut.retainAll { existing ->
            existing.endsWith(".*") ||
                existing == "kotlinx.cinterop.ExperimentalForeignApi" ||
                extractImportLocalName(existing) in rawIdents
        }
    }

    internal fun wrapLongAddressForPointerReturn(
        addrExpr: String,
        kotlinReturnType: String,
        returnBridgeKind: CAbiBridgeKind,
        returnDefaultExpr: String,
        pkgName: String?,
        importsOut: MutableSet<String>,
    ): String {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val ptrPkg = "$coreNs.ptr"
        val simpleRet = kotlinReturnType.substringAfterLast('.')
        val isConstPtr =
            when {
                simpleRet.startsWith("ConstPtr") -> true
                simpleRet.startsWith("MutPtr") -> false
                returnDefaultExpr.trim().startsWith("ConstPtr(") -> true
                returnDefaultExpr.trim().startsWith("MutPtr(") -> false
                returnBridgeKind == CAbiBridgeKind.CONST_CSTR -> true
                returnBridgeKind == CAbiBridgeKind.MUT_CSTR -> false
                else -> lookupCrossFilePointerAlias(kotlinReturnType)?.first == false
            }
        val wrapperClass = if (isConstPtr) "ConstPtr" else "MutPtr"
        if (pkgName != ptrPkg && wrapperClass !in localDeclaredTypeNames) {
            importsOut += "$ptrPkg.$wrapperClass"
        }
        return "$wrapperClass($addrExpr)"
    }

    internal fun renderBoolParamArg(param: InteropParamSpec): String {
        val spec = lookupTransparentNewtypeSpec(param.kotlinType)
        return if (spec != null && spec.bridgeKind == CAbiBridgeKind.BOOL) {
            "${param.kotlinName}.${spec.fieldName}"
        } else {
            param.kotlinName
        }
    }

    internal fun renderScalarParamArg(
        param: InteropParamSpec,
        targetKind: NumericKind,
        convMethod: String,
    ): String {
        val transSpec = lookupTransparentNewtypeSpec(param.kotlinType)
        if (transSpec != null && transSpec.wrapKind in SCALAR_NEWTYPE_WRAP_KINDS) {
            val unwrappedExpr = "${param.kotlinName}.${transSpec.fieldName}"
            val transNk = transSpec.valueKind ?: NUMERIC_KIND_TO_BRIDGE_KIND.entries.firstOrNull { it.value == transSpec.bridgeKind }?.key
            return if (transNk == targetKind) unwrappedExpr else "$unwrappedExpr.$convMethod()"
        }
        val paramKind = if (!param.kotlinType.endsWith("?")) resolveNumericKind(param.kotlinType) else null
        if (paramKind != null) {
            return if (paramKind == targetKind) param.kotlinName else "${param.kotlinName}.$convMethod()"
        }
        val enumSpec = lookupScopedEnumParamSpec(param.kotlinType)
        if (enumSpec != null && enumSpec.usesValueProperty) {
            val valExpr = "${param.kotlinName}.value"
            return if (enumSpec.valueNumericKind == targetKind) valExpr else "$valExpr.$convMethod()"
        }
        return "${param.kotlinName}.$convMethod()"
    }

    internal fun renderPointerParamToLong(param: InteropParamSpec): String {
        if (param.byReference != null) return param.byReferenceAddressLocal
        val ktType = param.kotlinType
        val transSpec = lookupTransparentNewtypeSpec(ktType)
        if (transSpec != null && transSpec.wrapKind in setOf("NON_NULL_PTR", "CONST_PTR", "MUT_PTR")) {
            return if (ktType.endsWith("?")) {
                "(${param.kotlinName}?.${transSpec.fieldName}?.rawAddress ?: 0L)"
            } else {
                "${param.kotlinName}.${transSpec.fieldName}.rawAddress"
            }
        }
        if (transSpec != null && transSpec.wrapKind == "HANDLE_LONG") {
            return if (ktType.endsWith("?")) {
                "(${param.kotlinName}?.${transSpec.fieldName} ?: 0L)"
            } else {
                "${param.kotlinName}.${transSpec.fieldName}"
            }
        }
        val simpleKt = ktType.substringAfterLast('.')
        if (simpleKt.startsWith("MutRef") ||
            simpleKt.startsWith("Ref<") ||
            simpleKt.startsWith("SliceRef") ||
            simpleKt.startsWith("SliceMut") ||
            simpleKt.startsWith("RustArray")
        ) {
            return "${param.kotlinName}.rawAddress"
        }
        if (simpleKt.startsWith("RustMutableReference")) {
            return "${param.kotlinName}.pointer.rawAddress"
        }
        val nonNullNumeric = if (!ktType.endsWith("?")) resolveNumericKind(ktType) else null
        if (headerContext.rawAbiMode || ktType == "Long" || nonNullNumeric != null) {
            return if (ktType == "Long" || nonNullNumeric == NumericKind.I64) param.kotlinName else "${param.kotlinName}.toLong()"
        }
        if (param.bridgeKind == CAbiBridgeKind.CALLBACK_PTR && !isCFnPtrType(ktType)) {
            // C is never handed a null in place of a function Rust passes.
            throw UncarriedForeignItemException(
                "A foreign function cannot be bound: parameter ${param.kotlinName}: $ktType is a function pointer of a type whose C address cannot be had",
            )
        }
        // In parentheses: each platform goes on from the address with a call of its own.
        return if (ktType.endsWith("?")) "(${param.kotlinName}?.rawAddress ?: 0L)" else "${param.kotlinName}.rawAddress"
    }

    companion object {
        private val POINTEE_STOP_IDENTS = setOf("c_char", "FILE", "DIR", "c_void")

        private fun unwrapTypeAliases(
            ty: SynType,
            resolveTypeAliasTarget: (String) -> SynType?,
            stopIdents: Set<String> = emptySet(),
        ): SynType {
            var cur = unwrapSynType(ty)
            var depth = 0
            while (depth < 8 && cur is SynType.Path && cur.qself == null) {
                val lastSeg = cur.path.segments.last() ?: break
                if (lastSeg.arguments !is PathArguments.None) break
                val rawIdent = lastSeg.cleanIdent()
                if (rawIdent in stopIdents) break
                val target = resolveTypeAliasTarget(rawIdent) ?: break
                cur = unwrapSynType(target)
                depth++
            }
            return cur
        }

        private fun pointeeBridgeKind(isMut: Boolean, pointeeIdent: String?): CAbiBridgeKind =
            when (pointeeIdent) {
                "c_char" -> if (isMut) CAbiBridgeKind.MUT_CSTR else CAbiBridgeKind.CONST_CSTR
                "FILE" -> CAbiBridgeKind.FILE_PTR
                "DIR" -> CAbiBridgeKind.DIR_PTR
                else -> CAbiBridgeKind.OPAQUE_PTR
            }

        internal fun classifyAbiBridge(
            synType: SynType?,
            renderedKotlinType: String,
            cfgProfile: CfgTargetProfile = TranslationSession.cfgTargetProfile,
            resolveNumericKind: (String) -> NumericKind? = { null },
            resolveTypeAliasTarget: (String) -> SynType? = { null },
            resolvePointerAlias: (String) -> Pair<Boolean, String>? = { null },
        ): CAbiBridgeKind {
            if (synType == null) return CAbiBridgeKind.VOID
            val unwrapped = unwrapTypeAliases(synType, resolveTypeAliasTarget)
            if (unwrapped is SynType.Tuple && unwrapped.elems.isEmpty()) return CAbiBridgeKind.VOID
            if (renderedKotlinType == "Unit" && resolveNumericKind(renderedKotlinType) == null && unwrapped == synType) {
                return CAbiBridgeKind.VOID
            }
            if (unwrapped is SynType.Never || renderedKotlinType == "Nothing") return CAbiBridgeKind.NEVER
            if (unwrapped is SynType.FnPtr) return CAbiBridgeKind.CALLBACK_PTR
            if (unwrapped is SynType.Ptr) {
                val elem = unwrapTypeAliases(unwrapped.elem, resolveTypeAliasTarget, POINTEE_STOP_IDENTS)
                val elemIdent = elem.unqualifiedPath()?.lastCleanIdent()
                return pointeeBridgeKind(unwrapped.mutability is PointerMutability.Mut, elemIdent)
            }
            if (unwrapped is SynType.Reference) {
                val elem = unwrapTypeAliases(unwrapped.elem, resolveTypeAliasTarget, POINTEE_STOP_IDENTS)
                val elemIdent = elem.unqualifiedPath()?.lastCleanIdent()
                return pointeeBridgeKind(unwrapped.mutability != null, elemIdent)
            }
            var unwrappedPathIdent: String? = null
            if (unwrapped is SynType.Path && unwrapped.qself == null) {
                val lastSeg = unwrapped.path.segments.last()
                val pathIdent = lastSeg?.cleanIdent()
                unwrappedPathIdent = pathIdent
                if (pathIdent == "Option") {
                    val firstTypeArg = lastSeg.arguments.firstAngleTypeArg()
                    if (firstTypeArg != null && unwrapTypeAliases(firstTypeArg, resolveTypeAliasTarget) is SynType.FnPtr) {
                        return CAbiBridgeKind.CALLBACK_PTR
                    }
                }
                val ptrAlias = (pathIdent?.let(resolvePointerAlias)) ?: resolvePointerAlias(renderedKotlinType)
                if (ptrAlias != null) return pointeeBridgeKind(ptrAlias.first, ptrAlias.second)
            }
            if (!renderedKotlinType.endsWith("?")) {
                val numericKind = resolveNumericKind(renderedKotlinType) ?: unwrappedPathIdent?.let(resolveNumericKind)
                val mappedBridge = numericKind?.let { bridgeKindOf(it, cfgProfile) }
                if (mappedBridge != null) return mappedBridge
            }
            val widths = TargetCWidthProfile.from(cfgProfile)
            val simpleType = renderedKotlinType.substringAfterLast('.')
            if (isCPointerWidthSignedTypeName(simpleType)) return widths.ptrSigned
            if (isCPointerWidthUnsignedTypeName(simpleType)) return widths.ptrUnsigned
            return when (simpleType) {
                "Boolean" -> CAbiBridgeKind.BOOL
                "Byte", "CChar", "c_char", "CSchar", "c_schar", "Int8T", "int8_t" -> CAbiBridgeKind.I8
                "UByte", "CUchar", "c_uchar", "Uint8T", "uint8_t" -> CAbiBridgeKind.U8
                "Short", "CShort", "c_short", "Int16T", "int16_t" -> CAbiBridgeKind.I16
                "UShort", "CUshort", "c_ushort", "Uint16T", "uint16_t", "SaFamilyT", "sa_family_t", "InPortT", "in_port_t" ->
                    CAbiBridgeKind.U16
                "Int", "CInt", "c_int", "Int32T", "int32_t", "PidT", "pid_t", "ClockidT", "clockid_t", "WcharT", "wchar_t" ->
                    CAbiBridgeKind.I32
                "UInt", "CUint", "c_uint", "Uint32T", "uint32_t", "UidT", "uid_t", "GidT", "gid_t",
                "ModeT", "mode_t", "SocklenT", "socklen_t", "InAddrT", "in_addr_t",
                -> CAbiBridgeKind.U32
                "CLong", "c_long" -> widths.cLongSigned
                "CUlong", "c_ulong" -> widths.cLongUnsigned
                "Long", "CLonglong", "c_longlong", "OffT", "off_t", "TimeT", "time_t", "Int64T", "int64_t" -> CAbiBridgeKind.I64
                "ULong", "CUlonglong", "c_ulonglong", "Uint64T", "uint64_t" -> CAbiBridgeKind.U64
                "Float", "CFloat", "c_float" -> CAbiBridgeKind.F32
                "Double", "CDouble", "c_double" -> CAbiBridgeKind.F64
                else ->
                    when {
                        simpleType == "ConstPtr" || simpleType.startsWith("ConstPtr<") ||
                            simpleType == "MutPtr" || simpleType.startsWith("MutPtr<") ||
                            simpleType.startsWith("MutRef") || simpleType.startsWith("Ref<") ||
                            simpleType.startsWith("SliceRef") || simpleType.startsWith("SliceMut") ||
                            simpleType.startsWith("RustArray") ||
                            simpleType.startsWith("RustMutableReference") ||
                            renderedKotlinType.endsWith("?") -> CAbiBridgeKind.OPAQUE_PTR
                        simpleType.startsWith("Cfn") ||
                            simpleType.endsWith("Callback") ||
                            simpleType.endsWith("Handler") ||
                            simpleType.endsWith("Routine") ||
                            simpleType.endsWith("Proc") -> CAbiBridgeKind.CALLBACK_PTR
                        else -> CAbiBridgeKind.BY_VALUE_OBJECT
                    }
            }
        }

        private val IGNORED_C_TYPE_QUALIFIERS = setOf("const", "volatile", "restrict", "__restrict", "struct", "enum")

        private fun classifyExplicitCTypeBridge(
            cType: String,
            cfgProfile: CfgTargetProfile = TranslationSession.cfgTargetProfile,
        ): CAbiBridgeKind {
            val cursor = RustTokenCursor(lexRustTokenTrees(cType))
            val hasPointer = (0 until cursor.size).any { cursor.punctCharAt(it) == '*' }
            val allIdents = (0 until cursor.size).mapNotNull(cursor::identAt)
            val hasConst = "const" in allIdents
            val coreIdents = allIdents.filter { it !in IGNORED_C_TYPE_QUALIFIERS }
            if (hasPointer) {
                return when (coreIdents) {
                    listOf("char") -> if (hasConst) CAbiBridgeKind.CONST_CSTR else CAbiBridgeKind.MUT_CSTR
                    listOf("FILE") -> CAbiBridgeKind.FILE_PTR
                    listOf("DIR") -> CAbiBridgeKind.DIR_PTR
                    else -> CAbiBridgeKind.OPAQUE_PTR
                }
            }
            val widths = TargetCWidthProfile.from(cfgProfile)
            val ptrSigned32Or64 = if (cfgProfile.pointerWidth == 64) CAbiBridgeKind.I64 else CAbiBridgeKind.I32
            val ptrUnsigned32Or64 = if (cfgProfile.pointerWidth == 64) CAbiBridgeKind.U64 else CAbiBridgeKind.U32
            val isUnsigned = "unsigned" in coreIdents
            val longCount = coreIdents.count { it == "long" }
            return when {
                coreIdents == listOf("void") -> CAbiBridgeKind.VOID
                coreIdents == listOf("bool") || coreIdents == listOf("_Bool") -> CAbiBridgeKind.BOOL
                coreIdents == listOf("int8_t") || coreIdents == listOf("signed", "char") || coreIdents == listOf("char") ->
                    CAbiBridgeKind.I8
                coreIdents == listOf("uint8_t") || coreIdents == listOf("unsigned", "char") -> CAbiBridgeKind.U8
                coreIdents == listOf("int16_t") || (!isUnsigned && "short" in coreIdents) -> CAbiBridgeKind.I16
                coreIdents == listOf("uint16_t") || (isUnsigned && "short" in coreIdents) -> CAbiBridgeKind.U16
                coreIdents == listOf("uint32_t") || (isUnsigned && longCount == 0) -> CAbiBridgeKind.U32
                longCount == 1 -> if (isUnsigned) widths.cLongUnsigned else widths.cLongSigned
                longCount >= 2 -> if (isUnsigned) CAbiBridgeKind.U64 else CAbiBridgeKind.I64
                coreIdents == listOf("ssize_t") || coreIdents == listOf("intptr_t") || coreIdents == listOf("ptrdiff_t") ->
                    ptrSigned32Or64
                coreIdents == listOf("size_t") || coreIdents == listOf("uintptr_t") -> ptrUnsigned32Or64
                coreIdents == listOf("int64_t") -> CAbiBridgeKind.I64
                coreIdents == listOf("uint64_t") -> CAbiBridgeKind.U64
                coreIdents == listOf("float") -> CAbiBridgeKind.F32
                coreIdents == listOf("double") -> CAbiBridgeKind.F64
                else -> CAbiBridgeKind.I32
            }
        }

        private fun inferKotlinTypeFromCType(
            cType: String,
            rawAbiMode: Boolean = false,
            cfgProfile: CfgTargetProfile = TranslationSession.cfgTargetProfile,
        ): String {
            val kind = classifyExplicitCTypeBridge(cType, cfgProfile)
            bridgeDescriptorFor(kind).kotlinScalarType?.let { return it }
            if (rawAbiMode) return "Long"
            return when {
                kind == CAbiBridgeKind.CONST_CSTR -> "ConstPtr"
                kind == CAbiBridgeKind.MUT_CSTR -> "MutPtr"
                RustTokenCursor(lexRustTokenTrees(cType)).identAt(0) == "const" -> "ConstPtr"
                else -> "MutPtr"
            }
        }

        internal fun resolveLibcNamespace(headerContext: FileHeaderContext): String {
            val fromCrate = headerContext.crateNamespaces["libc"]?.trim()?.removeSuffix(".")
            if (!fromCrate.isNullOrEmpty()) return fromCrate
            val fromProj = headerContext.projectNamespace?.trim()?.removeSuffix(".")
            if (!fromProj.isNullOrEmpty() && (fromProj == "libc" || fromProj.endsWith(".libc"))) {
                return fromProj
            }
            return "io.github.kotlinmania.libc"
        }

        internal fun extractLinkNameAttribute(attrs: List<Attribute>): String? =
            extractStringMetaAttribute(attrs, "link_name")
    }

    /**
     * The C symbol a foreign item's `link_name` gives it. rustc takes a string literal there, so a crate that computes
     * the name writes it through a macro: ring's is `concat!(env!("RING_CORE_PREFIX"), stringify!(name))`.
     */
    private fun linkNameOf(attrs: List<Attribute>): String? = symbolNameOf(attrs, "link_name")

    /** The C symbol that a Rust function is exported as, by its `export_name` or `no_mangle`, or null where it has none. */
    internal fun exportedSymbolOf(fn: Item.Fn): String? =
        symbolNameOf(fn.attrs, "export_name")
            ?: fn.sig.ident.toString().removePrefix("r#").takeIf {
                fn.attrs.any { attr ->
                    attr.path().isIdent("no_mangle") || (attr.meta as? Meta.List)?.let { it.path.isIdent("unsafe") && it.tokens.toString().trim() == "no_mangle" } == true
                }
            }

    private fun symbolNameOf(attrs: List<Attribute>, attribute: String): String? {
        extractStringMetaAttribute(attrs, attribute)?.let { return it }
        val value =
            attrs.firstNotNullOfOrNull { attr ->
                (attr.meta as? Meta.NameValue)?.takeIf { it.path.isIdent(attribute) }?.value
            } ?: return null
        return evaluateCompileTimeString(
            value.toTokenStream().toList(),
            headerContext.sourceFilePath,
            headerContext.cfgTargetProfile ?: CfgTargetProfile(),
        )?.first
    }
}

private fun extractImportLocalName(imp: String): String {
    val aliasSep = imp.indexOf(" as ")
    return if (aliasSep > 0) imp.substring(aliasSep + 4).trim() else imp.substringAfterLast('.')
}

internal val UMBRELLA_LINK_LIBRARIES: Set<String>
    get() = activeRules().words("umbrellaLinkLibraries")

private val WIN32_SYMBOL_DLLS: Map<String, String>
    get() = activeRules().groupedMap("win32SymbolDlls")

internal fun resolvePreferredWin32Dll(fn: ForeignFnInteropSpec): String? {
    val linkLib = fn.linkLibrary
    if (!linkLib.isNullOrEmpty() && fn.linkKind != "framework") {
        return if (linkLib.endsWith(".dll", ignoreCase = true)) linkLib else "$linkLib.dll"
    }
    WIN32_SYMBOL_DLLS[fn.cSymbolName]?.let { return it }
    if (fn.isSystemAbi && fn.linkKind != "framework") return "kernel32.dll"
    return null
}

internal fun extractLinkSpecsFromLinkArgs(
    tokens: TokenStream,
    out: MutableList<ForeignLinkSpec>,
) {
    var linkName: String? = null
    var linkKind: String? = null
    for (part in RustTokenCursor.splitMacroArguments(tokens.clone())) {
        val cursor = RustTokenCursor(part)
        if (cursor.size >= 3 && cursor.punctCharAt(1) == '=') {
            val key = cursor.identAt(0)
            val strVal = cursor.stringLiteralAt(2)?.trim().orEmpty()
            if (strVal.isNotEmpty()) {
                when (key) {
                    "name" -> linkName = strVal
                    "kind" -> linkKind = strVal
                }
            }
        }
    }
    if (!linkName.isNullOrEmpty()) {
        out += ForeignLinkSpec(name = linkName, kind = linkKind)
    }
}

/** The runtime's type for the address of a C function. */
internal const val C_FN_PTR_TYPE = "CFnPtr"

internal fun isCFnPtrType(kotlinType: String): Boolean =
    kotlinType.trim().removeSuffix("?").substringAfterLast('.') == C_FN_PTR_TYPE

internal fun isAtexitForeignFn(fn: ForeignFnInteropSpec): Boolean =
    fn.dllName == null &&
        !fn.isVariadic &&
        fn.cSymbolName == "atexit" &&
        fn.params.size == 1 &&
        fn.returnBridgeKind == CAbiBridgeKind.I32 &&
        (fn.params[0].bridgeKind == CAbiBridgeKind.CALLBACK_PTR || fn.params[0].bridgeKind == CAbiBridgeKind.OPAQUE_PTR)

internal fun androidLp64BaseSymbolFallback(fn: ForeignFnInteropSpec): String? {
    val sym = fn.cSymbolName
    return if (sym.endsWith("64") && !sym.endsWith("base64") && sym.length > 2 && sym[sym.length - 3].isLetter()) {
        sym.removeSuffix("64")
    } else {
        null
    }
}

internal fun sanitizeLinkLibraryHandleIdent(libName: String): String {
    val raw = buildString { for (ch in libName) append(if (ch.isLetterOrDigit()) ch else '_') }
    return if (raw.isEmpty() || raw[0].isDigit()) "lib_$raw" else raw
}

internal fun appendPosixDynamicLookupFallbacks(
    sb: StringBuilder,
    fn: ForeignFnInteropSpec,
    isCpp: Boolean = false,
) {
    val nullLit = if (isCpp) "nullptr" else "NULL"
    fun castFnPtr(expr: String): String =
        if (isCpp) "reinterpret_cast<km_fn_t>($expr)" else "(km_fn_t)$expr"

    val symEsc = escapeCString(fn.cSymbolName)
    androidLp64BaseSymbolFallback(fn)?.let { androidBaseSym ->
        val baseEsc = escapeCString(androidBaseSym)
        sb.append("#if defined(__ANDROID__) && defined(__LP64__)\n")
        sb.append("        if (km_fn_ptr == $nullLit) {\n")
        sb.append("            km_fn_ptr = ${castFnPtr("dlsym(RTLD_DEFAULT, \"$baseEsc\")")};\n")
        sb.append("        }\n")
        sb.append("#endif\n")
    }
    val linkLib = fn.linkLibrary ?: return
    val libIdent = sanitizeLinkLibraryHandleIdent(linkLib)
    val libEsc = escapeCString(linkLib)
    fun appendLibDlopen(guard: String, dlTarget: String) {
        sb.append("$guard\n")
        sb.append("        if (km_fn_ptr == $nullLit) {\n")
        sb.append("            static void* km_h_$libIdent = $nullLit;\n")
        sb.append("            static bool km_h_${libIdent}_init = false;\n")
        sb.append("            if (!km_h_${libIdent}_init) {\n")
        sb.append("                km_h_${libIdent}_init = true;\n")
        sb.append("                km_h_$libIdent = dlopen(\"$dlTarget\", RTLD_LAZY | RTLD_LOCAL);\n")
        sb.append("            }\n")
        sb.append("            if (km_h_$libIdent != $nullLit) km_fn_ptr = ${castFnPtr("dlsym(km_h_$libIdent, \"$symEsc\")")};\n")
        sb.append("        }\n")
    }
    if (fn.linkKind == "framework") {
        appendLibDlopen("#ifdef __APPLE__", "/System/Library/Frameworks/$libEsc.framework/$libEsc")
        sb.append("#endif\n")
    } else {
        appendLibDlopen("#ifdef __APPLE__", "/usr/lib/lib$libEsc.dylib")
        appendLibDlopen("#elif defined(__linux__) && !defined(__ANDROID__)", "lib$libEsc.so")
        sb.append("#endif\n")
    }
}

internal fun cFailureReturnExpr(
    fn: ForeignFnInteropSpec,
    isCpp: Boolean = false,
): String {
    val expr =
        if (fn.returnBridgeKind == CAbiBridgeKind.I32 &&
            fn.cSymbolName.startsWith("pthread_") &&
            fn.cSymbolName != "pthread_equal"
        ) {
            "ENOSYS"
        } else {
            cDefaultFailureLiteral(fn.returnBridgeKind)
        }
    return if (isCpp && expr == "NULL") "nullptr" else expr
}

internal fun extractHeaderCommentsFromSource(source: String, out: MutableSet<String>) {
    for (tok in KotlinSourceTokenizer.tokenize(source)) {
        if (tok !is KotlinLexToken.LineComment) continue
        val body = tok.rawText.drop(2).trimStart { it == '!' || it == '/' || it == '*' || it.isWhitespace() }
        if (!body.startsWith("Header:")) continue
        val rest = body.removePrefix("Header:").trimStart { it.isWhitespace() || it == '`' }
        val hdr = rest.takeWhile { !it.isWhitespace() && it != '`' && it != '*' }
        if (hdr.endsWith(".h") || hdr.endsWith(".hpp")) out += hdr
    }
}

private val CPP_STDLIB_INCLUDE_HEADERS = setOf("iostream", "vector", "string")
private val CPP_CAST_KEYWORDS = setOf("reinterpret_cast", "static_cast")

internal class CHostPreambleTokenScanner(
    source: String,
) : KotlinTokenWalker(source) {
    fun collectCIdentifiers(): Set<String> {
        val out = HashSet<String>(maxOf(8, tokens.size / 4))
        collectCodeIdentifiers(0, tokens.size, out)
        return out
    }

    fun containsCIdentifier(ident: String): Boolean {
        if (ident.isEmpty()) return false
        return tokens.any { it.interpolationDepth == 0 && it is KotlinLexToken.Ident && it.rawText == ident }
    }
    fun collectIncludedHeaders(out: MutableSet<String>) {
        var idx = 0
        while (idx < tokens.size) {
            if (punctAt(idx) == '#' && identTextAt(skipHorizontalWhitespace(idx + 1)) == "include") {
                val targetIdx = skipHorizontalWhitespace(skipHorizontalWhitespace(idx + 1) + 1)
                when {
                    punctAt(targetIdx) == '<' -> {
                        var closeIdx = targetIdx + 1
                        while (closeIdx < tokens.size && tokens[closeIdx] !is KotlinLexToken.Newline && punctAt(closeIdx) != '>') {
                            closeIdx++
                        }
                        if (punctAt(closeIdx) == '>' && closeIdx > targetIdx + 1) {
                            val hdr = source.substring(tokens[targetIdx].end, tokens[closeIdx].start).trim()
                            if (hdr.isNotEmpty()) out += hdr
                            idx = closeIdx + 1
                            continue
                        }
                    }
                    tokens.getOrNull(targetIdx) is KotlinLexToken.StringOpen -> {
                        var closeIdx = targetIdx + 1
                        while (closeIdx < tokens.size && tokens[closeIdx] !is KotlinLexToken.StringClose) closeIdx++
                        if (closeIdx < tokens.size && closeIdx > targetIdx) {
                            val hdr = source.substring(tokens[targetIdx].end, tokens[closeIdx].start).trim()
                            if (hdr.isNotEmpty()) out += hdr
                            idx = closeIdx + 1
                            continue
                        }
                    }
                }
            }
            idx++
        }
    }

    fun hasCppConstructs(): Boolean {
        val headers = linkedSetOf<String>()
        collectIncludedHeaders(headers)
        if (headers.any { it in CPP_STDLIB_INCLUDE_HEADERS }) return true
        for (idx in tokens.indices) {
            when (identTextAt(idx)) {
                "std" -> if (punctAt(idx + 1) == ':' && punctAt(idx + 2) == ':') return true
                "namespace" -> if (identTextAt(nextNonTriviaIndex(idx + 1)) != null) return true
                in CPP_CAST_KEYWORDS -> if (punctAt(nextNonTriviaIndex(idx + 1)) == '<') return true
            }
        }
        return false
    }
}

internal fun extractIncludedHeadersFromPreambles(preambles: List<String>): Set<String> {
    val found = linkedSetOf<String>()
    for (chunk in preambles) {
        CHostPreambleTokenScanner(chunk).collectIncludedHeaders(found)
    }
    return found
}

internal fun formatIncludeTarget(hdr: String): String =
    if (hdr.startsWith('<') || hdr.startsWith('"')) hdr else "<$hdr>"

internal fun looksLikeCppCode(code: String): Boolean =
    CHostPreambleTokenScanner(code).hasCppConstructs()

internal fun computeStemSnake(headerContext: FileHeaderContext): String {
    val rawRel = headerContext.portLintSourcePath ?: headerContext.sourceFilePath
    if (!rawRel.isNullOrBlank()) {
        val fileName = rawRel.replace('\\', '/').substringAfterLast('/')
        val stem = fileName.removeSuffix(".rs").removeSuffix(".RS")
        if (stem != "mod" && stem != "lib") {
            val clean = sanitizeCSymbolPart(stem)
            if (clean.isNotEmpty()) return clean
        }
    }
    val pkgTail = headerContext.packageName?.substringAfterLast('.')?.takeIf { it.isNotEmpty() }
    return sanitizeCSymbolPart(pkgTail ?: "ffi")
}

internal fun computeCInteropStemSnake(headerContext: FileHeaderContext): String {
    val stem = computeStemSnake(headerContext)
    val rootNs = headerContext.rootProjectNamespace?.trim()?.removeSuffix(".")
    val projNs = headerContext.projectNamespace?.trim()?.removeSuffix(".")
    val isMultiCrateSubproject = !rootNs.isNullOrEmpty() && !projNs.isNullOrEmpty() && projNs.startsWith("$rootNs.")
    if (!isMultiCrateSubproject && !headerContext.isBatchCrateOutput && !headerContext.isModuleRootSource) {
        return stem
    }
    val anchorNs = if (isMultiCrateSubproject) rootNs else projNs
    val pkg = headerContext.packageName?.trim()?.removeSuffix(".")
    if (!anchorNs.isNullOrEmpty() && !pkg.isNullOrEmpty() && pkg.startsWith("$anchorNs.")) {
        val segs =
            pkg
                .removePrefix("$anchorNs.")
                .split('.')
                .filter { it.isNotEmpty() }
                .map { sanitizeCSymbolPart(it) }
        if (segs.isNotEmpty()) {
            if (stem.isNotEmpty() && segs.last().replace("_", "") == stem.replace("_", "")) {
                return (segs.dropLast(1) + stem).joinToString("_")
            }
            val relSnake = segs.joinToString("_")
            return if (stem.isNotEmpty() && relSnake != stem && !relSnake.endsWith("_$stem")) "${relSnake}_$stem" else relSnake
        }
    }
    return stem
}

internal fun computeFfiModuleNameLower(headerContext: FileHeaderContext): String {
    val ffiOverride =
        headerContext
            .projectFfiName
            ?.trim()
            ?.lowercase()
            ?.filter { it.isLetterOrDigit() || it == '_' }
            ?.takeIf { it.isNotEmpty() }
    if (ffiOverride != null) return ffiOverride
    return sanitizeCSymbolPart(resolveNamespaceTailSegment(headerContext)).replace("_", "")
}

internal fun computeCSymbolPrefix(headerContext: FileHeaderContext): String {
    val stem = computeCInteropStemSnake(headerContext)
    val cleanNs = sanitizeCSymbolPart(resolveNamespaceTailSegment(headerContext))
    return if (cleanNs == stem || stem.startsWith("${cleanNs}_")) stem else "${cleanNs}_$stem"
}

private fun resolveNamespaceTailSegment(headerContext: FileHeaderContext): String =
    headerContext.projectNamespace?.substringAfterLast('.')?.takeIf { it.isNotEmpty() }
        ?: headerContext.packageName?.substringAfterLast('.')?.takeIf { it.isNotEmpty() }
        ?: "ffi"

private fun sanitizeCSymbolPart(raw: String): String {
    val sb = StringBuilder(raw.length + 4)
    for ((idx, ch) in raw.withIndex()) {
        when {
            ch.isUpperCase() -> {
                if (idx > 0 && raw[idx - 1].isLowerCase()) sb.append('_')
                sb.append(ch.lowercaseChar())
            }
            ch.isLowerCase() || ch.isDigit() -> sb.append(ch)
            ch == '_' || ch == '-' -> if (sb.isNotEmpty() && sb.last() != '_') sb.append('_')
        }
    }
    val trimmed = sb.toString().trim('_')
    if (trimmed.isEmpty()) return "fn"
    return if (trimmed.first().isDigit()) "n_$trimmed" else trimmed
}

internal fun toPascalCaseIdentifierPart(raw: String): String {
    val sb = StringBuilder(raw.length)
    var capitalizeNext = true
    for (ch in raw) {
        if (ch.isLetterOrDigit()) {
            sb.append(if (capitalizeNext) ch.uppercaseChar() else ch)
            capitalizeNext = false
        } else {
            capitalizeNext = true
        }
    }
    val res = sb.toString()
    if (res.isEmpty()) return "Fn"
    return if (res.first().isDigit()) "N$res" else res
}

internal fun toCamelCaseIdentifierPart(raw: String): String =
    toPascalCaseIdentifierPart(raw).replaceFirstChar { it.lowercaseChar() }

internal fun sanitizeCParamIdentifier(raw: String, index: Int): String {
    val clean = toCamelCaseIdentifierPart(raw)
    return if (clean in C_RESERVED_PARAM_NAMES) "arg${index}${toPascalCaseIdentifierPart(clean)}" else clean
}

internal fun sanitizeCFieldIdentifier(raw: String, index: Int): String {
    val clean = raw.removeSurrounding("`").ifEmpty { "field$index" }
    val valid = if (clean[0].isDigit()) "field_$clean" else clean
    return if (valid in C_RESERVED_PARAM_NAMES) "field$index${toPascalCaseIdentifierPart(valid)}" else valid
}

private val C_RESERVED_PARAM_NAMES: Set<String>
    get() = activeRules().words("cReservedParamNames")

internal fun jniMangleSegment(segment: String): String =
    buildString(segment.length + 4) {
        for (ch in segment) {
            when {
                ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' -> append(ch)
                ch == '_' -> append("_1")
                ch == ';' -> append("_2")
                ch == '[' -> append("_3")
                else -> append("_0").append(ch.code.toString(16).padStart(4, '0'))
            }
        }
    }

internal fun buildJniResourceLoaderBody(
    jniObjectName: String,
    jniLibName: String,
    resourcePrefix: String,
): String =
    """
    private fun loadNativeLibrary() {
        val osRaw = System.getProperty("os.name", "").lowercase()
        val archRaw = System.getProperty("os.arch", "").lowercase()
        val hostPlatform =
            when {
                osRaw.contains("win") -> "windows"
                osRaw.contains("mac") || osRaw.contains("darwin") -> "macos"
                else -> "linux"
            }
        val hostArch =
            when {
                archRaw == "aarch64" || archRaw == "arm64" -> "aarch64"
                archRaw == "amd64" || archRaw == "x86_64" -> "x86_64"
                else -> archRaw
            }
        val libFileName =
            when (hostPlatform) {
                "windows" -> "$jniLibName.dll"
                "macos" -> "lib$jniLibName.dylib"
                else -> "lib$jniLibName.so"
            }
        val pathSep = System.getProperty("path.separator", ":")
        val libPathProp = System.getProperty("java.library.path", "")
        for (dirEntry in libPathProp.split(pathSep)) {
            if (dirEntry.isEmpty()) continue
            val candidate = java.io.File(dirEntry, libFileName)
            if (candidate.isFile) {
                System.load(candidate.absolutePath)
                return
            }
        }
        val preferDebug =
            System.getProperty("kotlinmania.ffi.debug", "").equals("true", ignoreCase = true) ||
                System.getenv("KOTLINMANIA_FFI_DEBUG").let { it == "1" || it.equals("true", ignoreCase = true) }
        val resourcePaths =
            if (preferDebug) {
                listOf(
                    "$resourcePrefix/native/${'$'}hostPlatform-${'$'}hostArch/debug/${'$'}libFileName",
                    "$resourcePrefix/native/${'$'}hostPlatform-${'$'}hostArch/${'$'}libFileName",
                )
            } else {
                listOf(
                    "$resourcePrefix/native/${'$'}hostPlatform-${'$'}hostArch/${'$'}libFileName",
                    "$resourcePrefix/native/${'$'}hostPlatform-${'$'}hostArch/debug/${'$'}libFileName",
                )
            }
        val stream =
            resourcePaths.firstNotNullOfOrNull { path ->
                $jniObjectName::class.java.classLoader?.getResourceAsStream(path)
            }
        if (stream != null) {
            val suffix = "." + libFileName.substringAfterLast('.')
            val extracted =
                java.nio.file.Files
                    .createTempFile("$jniLibName-", suffix)
                    .toFile()
            extracted.deleteOnExit()
            stream.use { input ->
                extracted.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            System.load(extracted.absolutePath)
            return
        }
        System.loadLibrary("$jniLibName")
    }
    """.trimIndent().prependIndent("    ") + "\n\n"

internal fun escapeCString(raw: String): String =
    buildString(raw.length + 4) {
        for (ch in raw) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

internal fun conversionMethodForNumericKind(kind: NumericKind): String =
    activeRules().numericKindKeyMap("numericConversionMethodByKind").getValue(kind)

private fun defaultKotlinFallbackForNumericKind(numKind: NumericKind): String =
    activeRules().numericKindKeyMap("numericDefaultFallbackByKind").getValue(numKind)

internal fun defaultKotlinFallbackForBridge(
    kind: CAbiBridgeKind,
    kotlinType: String,
    resolveNumericKind: (String) -> NumericKind? = { null },
): String {
    resolveNumericKind(kotlinType)?.let { return defaultKotlinFallbackForNumericKind(it) }
    bridgeDescriptorFor(kind).numericKind?.let { return defaultKotlinFallbackForNumericKind(it) }
    return when (kind) {
        CAbiBridgeKind.VOID -> "Unit"
        CAbiBridgeKind.NEVER -> "error(\"unreachable\")"
        CAbiBridgeKind.BOOL -> "false"
        CAbiBridgeKind.CONST_CSTR -> if (kotlinType == "Long") "0L" else "ConstPtr(0L)"
        CAbiBridgeKind.MUT_CSTR -> if (kotlinType == "Long") "0L" else "MutPtr(0L)"
        CAbiBridgeKind.OPAQUE_PTR,
        CAbiBridgeKind.FILE_PTR,
        CAbiBridgeKind.DIR_PTR,
        ->
            when {
                kotlinType == "Long" -> "0L"
                kotlinType.substringAfterLast('.').startsWith("ConstPtr") -> "ConstPtr(0L)"
                else -> "MutPtr(0L)"
            }
        CAbiBridgeKind.CALLBACK_PTR ->
            when {
                kotlinType.endsWith("?") -> "null"
                isCFnPtrType(kotlinType) -> "$C_FN_PTR_TYPE.fromRawAddress(0L)"
                else -> "$kotlinType { }"
            }
        CAbiBridgeKind.BY_VALUE_OBJECT -> if (kotlinType.endsWith("?")) "null" else "$kotlinType()"
        else -> "0"
    }
}

internal fun extractIdentifierTokens(
    expr: String,
    includeBuiltins: Boolean = false,
): Set<String> =
    KotlinTokenWalker(expr).collectFilteredIdentifiers(if (includeBuiltins) emptySet() else BUILTIN_KOTLIN_IDENTS)

internal val BUILTIN_KOTLIN_IDENTS: Set<String>
    get() = activeRules().words("builtinKotlinIdents")

/**
 * Token-cursor parser for `c!` / `cpp!` inline FFI blocks (`[mut x: T as "CType", ...] -> Ret as "CRet" { ... }`).
 */
private class InlineCMacroTokenParser(
    private val source: String,
    stream: TokenStream,
) : RustTokenCursor(stream.clone().toList()) {
    fun parse(isCpp: Boolean): ParsedInlineCMacro? {
        if (size == 0) return null
        var cursor = if (identAt(0) == "unsafe") 1 else 0
        val captureArgs = mutableListOf<InlineCaptureArg>()
        groupAt(cursor, Delimiter.Bracket)?.let { bracketGroup ->
            for (part in splitMacroArguments(bracketGroup.stream())) {
                parseCaptureArg(RustTokenCursor(part))?.let { captureArgs += it }
            }
            cursor++
        }

        var returnRustType: SynType? = null
        var explicitCReturnType: String? = null
        if (punctCharAt(cursor) == '-' && punctCharAt(cursor + 1) == '>') {
            cursor += 2
            val bodyGroupIdx = (cursor until size).lastOrNull { groupAt(it, Delimiter.Brace) != null } ?: return null
            val asIdx = (cursor until bodyGroupIdx).firstOrNull { identAt(it) == "as" }
            val rustTyEnd = asIdx ?: bodyGroupIdx
            if (cursor < rustTyEnd) {
                returnRustType = parse2(SynType.Companion::parse, TokenStream.fromTokenTrees(trees.subList(cursor, rustTyEnd))).getOrNull()
            }
            if (asIdx != null && asIdx + 1 < bodyGroupIdx) {
                explicitCReturnType = stringLiteralAt(asIdx + 1)
            }
            cursor = bodyGroupIdx
        }

        if (cursor >= size) return null
        val rawBody = extractGroupInnerSource(source, cursor, Delimiter.Brace) ?: extractSliceSource(source, cursor, size)
        return ParsedInlineCMacro(
            captureArgs = captureArgs,
            returnRustType = returnRustType,
            explicitCReturnType = explicitCReturnType,
            rawBody = rawBody,
            isCpp = isCpp,
        )
    }

    private fun parseCaptureArg(argCursor: RustTokenCursor): InlineCaptureArg? {
        if (argCursor.size == 0) return null
        var idx = 0
        val isMut = argCursor.identAt(idx) == "mut"
        if (isMut) idx++
        val rawIdent = argCursor.identAt(idx) ?: return null
        idx++

        val asIdx = (idx until argCursor.size).firstOrNull { argCursor.identAt(it) == "as" }
        val typeEnd = asIdx ?: argCursor.size
        val rustType =
            if (idx < typeEnd && argCursor.punctCharAt(idx) == ':' && idx + 1 < typeEnd) {
                parse2(SynType.Companion::parse, TokenStream.fromTokenTrees(argCursor.trees.subList(idx + 1, typeEnd))).getOrNull()
            } else {
                null
            }
        val explicitCType = if (asIdx != null) argCursor.stringLiteralAt(asIdx + 1) else null
        return InlineCaptureArg(rawRustIdent = rawIdent, isMut = isMut, rustType = rustType, explicitCType = explicitCType)
    }
}

internal fun ktlintImportSortBucket(rawImportSpec: String): Int {
    val clean = rawImportSpec.removePrefix("import ").trim().replace("`", "")
    return when {
        " as " in clean -> 4
        clean.startsWith("java.") -> 1
        clean.startsWith("javax.") -> 2
        clean.startsWith("kotlin.") -> 3
        else -> 0
    }
}

internal fun sortImportsForKtlint(imports: Collection<String>): List<String> =
    imports.sortedWith(
        compareBy<String>(
            { ktlintImportSortBucket(it) },
            { it.removePrefix("import ").trim().replace("`", "") },
        ),
    )

internal fun buildNapiPackageJsonContent(ffiModName: String): String =
    """
    {
      "name": "@kotlinmania/$ffiModName-native-bindings",
      "version": "0.1.0",
      "description": "N-API C++ addon providing native FFI bindings for Kotlin/JS and Kotlin/WASM targets",
      "main": "index.js",
      "dependencies": {
        "node-addon-api": "^8.0.0"
      },
      "gypfile": false
    }
    """.trimIndent() + "\n"

internal fun buildNapiStandaloneModuleCppContent(): String =
    """
    #include <napi.h>

    struct KmNapiRegistrarNode {
        void (*register_fn)(Napi::Env, Napi::Object);
        KmNapiRegistrarNode* next;
    };
    #if defined(__GNUC__) || defined(__clang__)
    __attribute__((visibility("hidden")))
    #endif
    KmNapiRegistrarNode* km_napi_registrar_head = nullptr;

    static Napi::Object KmNapiStandaloneInit(Napi::Env env, Napi::Object exports) {
        for (KmNapiRegistrarNode* cur = km_napi_registrar_head; cur != nullptr; cur = cur->next) {
            cur->register_fn(env, exports);
        }
        return exports;
    }

    NODE_API_MODULE(NODE_GYP_MODULE_NAME, KmNapiStandaloneInit)
    """.trimIndent() + "\n"

internal fun buildNapiBindingGypContent(
    ffiModName: String,
    cSymbolPrefix: String,
): String =
    buildNapiBindingGypContent(
        ffiModName = ffiModName,
        sources = listOf("../src/${ffiModName}_napi_module.cpp", "../src/${cSymbolPrefix}_bindings.cpp"),
    )

/** [path] as written from [folder]: both are paths under one root, with `/` between their parts. */
internal fun relativePathFromFolder(folder: String, path: String): String {
    val from = folder.split('/').filter { it.isNotEmpty() }
    val to = path.split('/').filter { it.isNotEmpty() }
    var shared = 0
    while (shared < from.size && shared < to.size - 1 && from[shared] == to[shared]) shared++
    return (List(from.size - shared) { ".." } + to.drop(shared)).joinToString("/")
}

/**
 * Objects a crate ships already assembled for one platform the addon is built on: [os] and [arch] as a
 * `binding.gyp` condition tests them (`OS`, `target_arch`), and the objects' [paths].
 */
internal data class NapiPrebuiltObjects(
    val os: String,
    val arch: String,
    val paths: List<String>,
)

/** [target] as a `binding.gyp` condition tests it: `OS` and `target_arch`. Null where the addon is not built. */
internal fun napiPlatformOf(target: CratePrebuiltObjectTarget): Pair<String, String>? {
    val os = if (target.os == "windows") "win" else return null
    val arch =
        when (target.architecture) {
            "x86_64" -> "x64"
            "aarch64" -> "arm64"
            else -> return null
        }
    return os to arch
}

/** What one side of a `binding.gyp` condition adds: lists by their key, and conditions of its own. */
private class GypBranch(
    val lists: List<Pair<String, List<String>>> = emptyList(),
    val conditions: List<GypCondition> = emptyList(),
)

/** One entry of a `conditions` list: [test], what is added where it holds, and where it does not. */
private class GypCondition(
    val test: String,
    val then: GypBranch,
    val otherwise: GypBranch?,
)

private fun renderGypBranch(
    branch: GypBranch,
    indent: String,
): String {
    val entries =
        branch.lists.map { (key, values) ->
            "$indent  \"$key\": [\n" + values.joinToString(",\n") { "$indent    \"$it\"" } + "\n$indent  ]"
        } +
            listOfNotNull(
                branch.conditions.takeIf { it.isNotEmpty() }?.let { conditions ->
                    "$indent  \"conditions\": [\n" +
                        conditions.joinToString(",\n") { renderGypCondition(it, "$indent    ") } +
                        "\n$indent  ]"
                },
            )
    return "$indent{\n" + entries.joinToString(",\n") + "\n$indent}"
}

private fun renderGypCondition(
    condition: GypCondition,
    indent: String,
): String {
    val sides = listOfNotNull(condition.then, condition.otherwise).joinToString(",\n") { renderGypBranch(it, "$indent  ") }
    return "$indent[\n$indent  \"${condition.test}\",\n$sides\n$indent]"
}

/**
 * The conditions that give the addon a crate's prebuilt objects.
 *
 * On a platform the crate has objects for, the objects are linked and [assemblySources] are left out: the objects
 * are that assembly, already assembled, and the crate's own build links them in its place. Everywhere else the
 * assembly is compiled.
 */
private fun napiPrebuiltObjectConditions(
    assemblySources: List<String>,
    prebuiltObjects: List<NapiPrebuiltObjects>,
): List<GypCondition> {
    val assembly = if (assemblySources.isEmpty()) null else GypBranch(lists = listOf("sources" to assemblySources))
    val byOs = prebuiltObjects.groupBy { it.os }.toList().sortedBy { it.first }

    fun architectures(groups: List<NapiPrebuiltObjects>): GypBranch? {
        val first = groups.firstOrNull() ?: return assembly
        val objects = GypBranch(lists = listOf("libraries" to first.paths))
        return GypBranch(conditions = listOf(GypCondition("target_arch=='${first.arch}'", objects, architectures(groups.drop(1)))))
    }

    fun operatingSystems(groups: List<Pair<String, List<NapiPrebuiltObjects>>>): GypBranch? {
        val (os, ofOs) = groups.firstOrNull() ?: return assembly
        val then = architectures(ofOs.sortedBy { it.arch }) ?: return assembly
        return GypBranch(conditions = listOf(GypCondition("OS=='$os'", then, operatingSystems(groups.drop(1)))))
    }

    return operatingSystems(byOs)?.conditions.orEmpty()
}

/**
 * The addon's build file. [sources] are compiled on every platform. With [prebuiltObjects], [assemblySources] are
 * compiled where the crate has no objects, and the objects linked where it has (see
 * [napiPrebuiltObjectConditions]); a caller with no objects gives its assembly among [sources].
 */
internal fun buildNapiBindingGypContent(
    ffiModName: String,
    sources: List<String>,
    includeDirs: List<String> = emptyList(),
    assemblySources: List<String> = emptyList(),
    prebuiltObjects: List<NapiPrebuiltObjects> = emptyList(),
): String {
    val sourcesLines = sources.joinToString(",\n            ") { "\"$it\"" }
    val includeDirLines = includeDirs.joinToString("") { ",\n                \"$it\"" }
    val objectConditions =
        napiPrebuiltObjectConditions(assemblySources, prebuiltObjects)
            .joinToString("") { ",\n" + renderGypCondition(it, "        ") }
            .replace("\n", "\n        ")
    return """
        {
          "targets": [
            {
              "target_name": "${ffiModName}_native",
              "sources": [
                $sourcesLines
              ],
              "include_dirs": [
                "<!@(node -p \"require('node-addon-api').include\")"$includeDirLines
              ],
              "dependencies": [
                "<!(node -p \"require('node-addon-api').gyp\")"
              ],
              "cflags!": [ "-fno-exceptions" ],
              "cflags_cc!": [ "-fno-exceptions" ],
              "defines": [ "NAPI_DISABLE_CPP_EXCEPTIONS" ],
              "conditions": [
                [
                  "OS=='linux'",
                  {
                    "libraries": [ "-lm" ]
                  }
                ]$objectConditions
              ],
              "xcode_settings": {
                "GCC_ENABLE_CPP_EXCEPTIONS": "YES",
                "CLANG_CXX_LIBRARY": "libc++",
                "MACOSX_DEPLOYMENT_TARGET": "11.0"
              }
            }
          ]
        }
        """.trimIndent() + "\n"
}

internal fun buildNapiIndexJsContent(ffiModName: String): String {
    val binNames =
        buildList {
            add("${ffiModName}_native.node")
            if (ffiModName.startsWith("lib") && ffiModName.length > 3) {
                add("${ffiModName.substring(3)}_native.node")
            }
        }
    val primary = binNames.first()
    val prebuildReleaseLines =
        binNames.joinToString("\n") { bin -> "        candidates.push(`./prebuilds/${'$'}{hostSlug}/$bin`);" }
    val prebuildDebugLines =
        binNames.joinToString("\n") { bin -> "        candidates.push(`./prebuilds/${'$'}{hostSlug}/debug/$bin`);" }
    val buildReleaseLines =
        binNames.joinToString("\n") { bin -> "    candidates.push('./build/Release/$bin');" }
    val buildDebugLines =
        binNames.joinToString("\n") { bin -> "    candidates.push('./build/Debug/$bin');" }
    return """
        const platformMap = { darwin: 'macos', linux: 'linux', win32: 'windows' };
        const archMap = { arm64: 'aarch64', x64: 'x86_64' };
        const hostSlug =
            platformMap[process.platform] && archMap[process.arch]
                ? `${'$'}{platformMap[process.platform]}-${'$'}{archMap[process.arch]}`
                : null;
        const preferDebug =
            process.env.KOTLINMANIA_FFI_DEBUG === '1' ||
            String(process.env.KOTLINMANIA_FFI_DEBUG || '').toLowerCase() === 'true';

        const candidates = [];
        if (hostSlug) {
            if (preferDebug) {
        $prebuildDebugLines
        $prebuildReleaseLines
            } else {
        $prebuildReleaseLines
        $prebuildDebugLines
            }
        }
        if (preferDebug) {
        $buildDebugLines
        $buildReleaseLines
        } else {
        $buildReleaseLines
        $buildDebugLines
        }

        let loaded = null;
        const errors = [];
        for (const candidate of candidates) {
            try {
                loaded = require(candidate);
                break;
            } catch (err) {
                errors.push(`${'$'}{candidate}: ${'$'}{err.message}`);
            }
        }
        if (!loaded) {
            throw new Error('Could not load $primary addon:\n' + errors.join('\n'));
        }
        module.exports = loaded;
        """.trimIndent() + "\n"
}

private fun extractDeclaredPackageDirectory(kotlinSource: String): String? {
    for (rawLine in kotlinSource.lineSequence()) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) {
            continue
        }
        if (trimmed.startsWith("@file:")) continue
        if (trimmed.startsWith("package ")) {
            val pkg =
                trimmed
                    .removePrefix("package ")
                    .trim()
                    .removeSuffix(";")
                    .trim()
            return pkg.takeIf { it.isNotEmpty() }?.replace('.', '/')
        }
        break
    }
    return null
}

private const val ANDROID_MAIN_SOURCE_ROOT = "src/android/jvm/androidMain"
private const val ANDROID_HOST_TEST_SOURCE_ROOT = "src/android/jvm/androidHostTest"
private const val ANDROID_DEVICE_TEST_SOURCE_ROOT = "src/android/jvm/androidDeviceTest"

/** The source root of the test compilation beside [mainSourceRoot]; Android's first, of its two. */
private fun testSourceRootBeside(mainSourceRoot: String): String =
    if (mainSourceRoot == ANDROID_MAIN_SOURCE_ROOT) ANDROID_HOST_TEST_SOURCE_ROOT else mainSourceRoot.removeSuffix("Main") + "Test"

/** Whether [sourceRoot] is a test source set that every platform compiles, outside the feature directories. */
private fun isSharedTestSourceRoot(sourceRoot: String): Boolean =
    sourceRoot.endsWith("Test") && !isSelectiveBuildSourceRoot(sourceRoot) && ffiPlatformForSourceRoot(sourceRoot) == null

private fun renderStructuredKmpCompanionPath(
    projectRootPrefix: String,
    pkgDir: String,
    companion: CompanionInteropFile,
    featureSourceRoot: String? = null,
    expectInSharedTestSourceSet: Boolean = false,
): String {
    val relKtPath = if (pkgDir.isEmpty()) companion.relativePath else "$pkgDir/${companion.relativePath}"
    fun kotlinActualPath(baseSourceRoot: String): String {
        if (featureSourceRoot == null) {
            // An `expect` in a test source set is seen by test compilations only, so its actuals go there.
            val sourceRoot = if (expectInSharedTestSourceSet) testSourceRootBeside(baseSourceRoot) else baseSourceRoot
            return "$projectRootPrefix$sourceRoot/kotlin/$relKtPath"
        }
        val featureDir = featureSourceRoot.substringBeforeLast('/')
        val expectSourceSet = featureSourceRoot.substringAfterLast('/')
        val actualMainSourceSet = baseSourceRoot.substringAfterLast('/')
        val actualSourceSet =
            if (expectSourceSet.endsWith("Test")) actualMainSourceSet.removeSuffix("Main") + "Test" else actualMainSourceSet
        return "$projectRootPrefix$featureDir/ffi/$expectSourceSet/$actualSourceSet/kotlin/$relKtPath"
    }
    return when (companion.kind) {
        is CompanionInteropKind.CommonKotlinSupport -> "${projectRootPrefix}src/common/commonMain/kotlin/$relKtPath"
        is CompanionInteropKind.CInteropDef,
        is CompanionInteropKind.CHeader,
        is CompanionInteropKind.CSource,
        is CompanionInteropKind.CppSource,
        is CompanionInteropKind.AsmSource,
        -> "${projectRootPrefix}src/native/interop/cinterop/${companion.relativePath}"
        is CompanionInteropKind.NativeKotlinActuals -> kotlinActualPath("src/native/nativeMain")
        is CompanionInteropKind.JvmKotlinActuals -> kotlinActualPath("src/jvm/jvmMain")
        is CompanionInteropKind.AndroidKotlinActuals -> kotlinActualPath("src/android/jvm/androidMain")
        is CompanionInteropKind.JniCSource -> "${projectRootPrefix}src/jvm/jvmMain/c/${companion.relativePath}"
        is CompanionInteropKind.JsKotlinActuals -> kotlinActualPath("src/js/jsMain")
        is CompanionInteropKind.NapiCppSource -> {
            val ffiMod = companion.ffiModuleName.ifEmpty { "ffi" }
            "${projectRootPrefix}src/js/node-$ffiMod/src/${companion.relativePath}"
        }
        is CompanionInteropKind.NapiDistFile -> {
            val ffiMod = companion.ffiModuleName.ifEmpty { "ffi" }
            "${projectRootPrefix}src/js/node-$ffiMod/dist/${companion.relativePath}"
        }
        is CompanionInteropKind.WasmJsKotlinActuals -> kotlinActualPath("src/js/wasm/wasmJsMain")
        is CompanionInteropKind.WasmWasiKotlinActuals -> kotlinActualPath("src/js/wasm/wasmWasiMain")
    }
}

/**
 * Every path [companion] is written to. One, except for the Android actuals of an `expect` in a shared test
 * source set: Android compiles that source set twice, for host tests and for device tests, and each needs them.
 */
public fun resolveCompanionOutputPaths(
    targetKotlinPath: String,
    companion: CompanionInteropFile,
    batchOutputRoot: String? = null,
): List<String> {
    val path = resolveCompanionOutputPath(targetKotlinPath, companion, batchOutputRoot)
    if (companion.kind !is CompanionInteropKind.AndroidKotlinActuals) return listOf(path)
    val primarySourceRoot = kotlinOutputSourceRoot(targetKotlinPath) ?: return listOf(path)
    if (!isSharedTestSourceRoot(primarySourceRoot)) return listOf(path)
    return listOf(path, path.replace("$ANDROID_HOST_TEST_SOURCE_ROOT/kotlin/", "$ANDROID_DEVICE_TEST_SOURCE_ROOT/kotlin/"))
}

public fun resolveCompanionOutputPath(
    targetKotlinPath: String,
    companion: CompanionInteropFile,
    batchOutputRoot: String? = null,
): String {
    val normalizedTarget = targetKotlinPath.replace('\\', '/')
    val detectedRootPrefix = extractProjectRootPrefixFromKotlinPath(normalizedTarget)
    if (detectedRootPrefix != null) {
        val kotlinMarkerIdx = normalizedTarget.lastIndexOf("/kotlin/")
        if (kotlinMarkerIdx >= 0) {
            val sourceSetKotlinRoot = normalizedTarget.substring(0, kotlinMarkerIdx + "/kotlin/".length)
            val afterKotlin = normalizedTarget.substring(kotlinMarkerIdx + "/kotlin/".length)
            val pkgDir = afterKotlin.substringBeforeLast('/', missingDelimiterValue = "")
            if (companion.kind is CompanionInteropKind.CommonKotlinSupport) {
                val relKtPath = if (pkgDir.isEmpty()) companion.relativePath else "$pkgDir/${companion.relativePath}"
                return "$sourceSetKotlinRoot$relKtPath"
            }
            val companionPkgDir =
                if (companion.relativePath.endsWith(".kt")) extractDeclaredPackageDirectory(companion.content) else null
            val kotlinSourceRoot = normalizedTarget.substring(detectedRootPrefix.length, kotlinMarkerIdx)
            val outputPkgDir = companionPkgDir ?: pkgDir
            if (ffiPlatformForSourceRoot(kotlinSourceRoot)?.companionKind == companion.kind) {
                val relativePath = if (outputPkgDir.isEmpty()) companion.relativePath else "$outputPkgDir/${companion.relativePath}"
                return "$sourceSetKotlinRoot$relativePath"
            }
            val featureSourceRoot = kotlinSourceRoot.takeIf(::isSelectiveBuildSourceRoot)
            return renderStructuredKmpCompanionPath(
                detectedRootPrefix,
                outputPkgDir,
                companion,
                featureSourceRoot,
                expectInSharedTestSourceSet = isSharedTestSourceRoot(kotlinSourceRoot),
            )
        }
    }
    if (batchOutputRoot != null) {
        if (companion.kind is CompanionInteropKind.CommonKotlinSupport) {
            val parentDir = normalizedTarget.substringBeforeLast('/', missingDelimiterValue = "")
            return if (parentDir.isEmpty()) companion.relativePath else "$parentDir/${companion.relativePath}"
        }
        val normBatchRoot = batchOutputRoot.replace('\\', '/').trimEnd('/')
        val rootPrefix = if (normBatchRoot.isEmpty() || normBatchRoot == ".") "" else "$normBatchRoot/"
        val fallbackRelDir =
            if (rootPrefix.isNotEmpty() && normalizedTarget.startsWith(rootPrefix)) {
                normalizedTarget.removePrefix(rootPrefix).substringBeforeLast('/', missingDelimiterValue = "")
            } else {
                normalizedTarget.substringBeforeLast('/', missingDelimiterValue = "")
            }
        val pkgDir = extractDeclaredPackageDirectory(companion.content) ?: fallbackRelDir
        return renderStructuredKmpCompanionPath(rootPrefix, pkgDir, companion)
    }
    val parentDir = normalizedTarget.substringBeforeLast('/', missingDelimiterValue = "")
    val subRel =
        when (companion.kind) {
            is CompanionInteropKind.NapiDistFile -> "node-${companion.ffiModuleName.ifEmpty { "ffi" }}/dist/${companion.relativePath}"
            else -> companion.relativePath
        }
    return if (parentDir.isEmpty()) subRel else "$parentDir/$subRel"
}
