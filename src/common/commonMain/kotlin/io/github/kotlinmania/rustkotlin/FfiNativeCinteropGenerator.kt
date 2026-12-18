package io.github.kotlinmania.rustkotlin

internal fun FfiInteropCollector.buildDefFileContent(
    cinteropPkg: String,
    headerFileName: String,
    stemSnake: String,
): String {
    val sb = StringBuilder()
    sb.append("package = ").append(cinteropPkg).append('\n')
    sb.append("headers = ").append(headerFileName).append('\n')
    sb.append("headerFilter = ").append(headerFileName).append('\n')
    sb.append("compilerOpts = -Isrc/native/interop/cinterop\n")
    sb.append("staticLibraries = ").append(stemSnake).append("_wrapper.a\n")
    val directForeignFunctions = foreignFunctions.filter(::canCallDirectlyInCWrapper)
    val preambleIncludes = extractIncludedHeadersFromPreambles(preambles)
    val inferredSpecs = inferRequiredHeaders(directForeignFunctions, inlineFunctions, explicitHeaders, preambleIncludes)
    if (inferredSpecs.any { it.windowsFallbackHeaders.isNotEmpty() }) {
        sb.append("linkerOpts.mingw = -lws2_32\n")
    }
    val foreignPtrFns =
        foreignFunctions
            .filter { isBridgeableInCWrapper(it) && requiresNoStringConversion(it.params) }
            .map { it.wrapperSymbolName }
    val inlinePtrFns =
        inlineFunctions
            .filter { isBridgeableInlineInCWrapper(it) && requiresNoStringConversion(it.params) }
            .map { it.wrapperSymbolName }
    val pointerStringFns = (foreignPtrFns + inlinePtrFns).distinct()
    if (pointerStringFns.isNotEmpty()) {
        sb.append("noStringConversion = ").append(pointerStringFns.joinToString(" ")).append('\n')
    }
    return sb.toString()
}

private fun formatCParamsDecl(params: List<InteropParamSpec>, isVariadic: Boolean = false): String {
    val fixedParams = params.map { "${cHeaderTypeForParam(it)} ${it.cName}" }
    val allParams =
        if (isVariadic) {
            fixedParams + listOf("int32_t km_vac", "int64_t km_va0", "int64_t km_va1", "int64_t km_va2", "int64_t km_va3")
        } else {
            fixedParams
        }
    return if (allParams.isEmpty()) "void" else allParams.joinToString(", ")
}

internal fun FfiInteropCollector.buildCHeaderContent(stemSnake: String): String {
    val guard = "${cSymbolPrefix.uppercase()}_${stemSnake.uppercase()}_WRAPPER_H"
    val sb = StringBuilder()
    sb.append("#ifndef $guard\n#define $guard\n\n")
    sb.append("#include <stdbool.h>\n#include <stddef.h>\n#include <stdint.h>\n\n")
    sb.append("#ifdef __cplusplus\nextern \"C\" {\n#endif\n\n")

    for (st in reprCStructs) {
        val usePragmaPack = st.packedAlign != null && st.packedAlign > 1L
        if (usePragmaPack) sb.append("#pragma pack(push, ${st.packedAlign})\n")
        val attrsPrefix =
            buildString {
                if (st.packedAlign == 1L) append("__attribute__((packed)) ")
                if (st.explicitAlign != null) append("__attribute__((aligned(${st.explicitAlign}))) ")
            }
        sb.append("typedef struct ${attrsPrefix}km_c_${st.cName} {\n")
        for (f in st.fields) {
            val arrSuffix = f.arrayLen?.let { "[$it]" }.orEmpty()
            sb.append("    ${f.cType} ${f.cName}$arrSuffix;\n")
        }
        sb.append("} km_c_${st.cName}_t;\n")
        if (usePragmaPack) sb.append("#pragma pack(pop)\n")
        sb.append("#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L\n")
        sb.append("_Static_assert(sizeof(km_c_${st.cName}_t) == ${st.sizeBytes}, \"km_c_${st.cName}_t size mismatch\");\n")
        for (f in st.fields) {
            sb.append("_Static_assert(offsetof(km_c_${st.cName}_t, ${f.cName}) == ${f.offsetBytes}, \"km_c_${st.cName}_t.${f.cName} offset mismatch\");\n")
        }
        sb.append("#endif\n\n")
    }

    sb.append(renderCAggregateTypedefs())

    val emittedPrototypes = linkedSetOf<String>()
    for (st in foreignStatics) {
        if (!isBridgeableStaticInCWrapper(st)) continue
        val stCType = cHeaderTypeForBridge(st.bridgeKind)
        if (emittedPrototypes.add(st.getterSymbolName)) {
            sb.append("$stCType ${st.getterSymbolName}(void);\n")
        }
        if (st.hasWrapperSetter && emittedPrototypes.add(st.setterSymbolName)) {
            sb.append("void ${st.setterSymbolName}($stCType km_val);\n")
        }
    }
    for (fn in foreignFunctions) {
        if (isBridgeableInCWrapper(fn) && emittedPrototypes.add(fn.wrapperSymbolName)) {
            sb.append("${cHeaderTypeForReturn(fn)} ${fn.wrapperSymbolName}(${formatCParamsDecl(fn.params, fn.isVariadic)});\n")
        }
    }
    for (fn in inlineFunctions) {
        if (isBridgeableInlineInCWrapper(fn) && emittedPrototypes.add(fn.wrapperSymbolName)) {
            sb.append("${cHeaderTypeForInlineReturn(fn)} ${fn.wrapperSymbolName}(${formatCParamsDecl(fn.params)});\n")
        }
    }

    sb.append("\n#ifdef __cplusplus\n}\n#endif\n\n#endif /* $guard */\n")
    return sb.toString()
}

internal fun FfiInteropCollector.buildCOrCppSourceContent(headerFileName: String): String =
    CWrapperHostSourceEmitter(this, headerFileName).emit()

private class CWrapperHostSourceEmitter(
    collector: FfiInteropCollector,
    private val headerFileName: String,
) : NativeHostBridgeSourceEmitter(collector, isCpp = false) {
    override val directReturnOnDispatch: Boolean = true
    override val declaresAggregateTypes: Boolean = false
    override val defaultWindowsDllOrder: Pair<String, String> = "msvcrt.dll" to "ucrtbase.dll"

    override fun staticGetterDedupKey(st: ForeignStaticInteropSpec): String = st.getterSymbolName

    override fun staticSetterDedupKey(st: ForeignStaticInteropSpec): String = st.setterSymbolName

    override fun emitFileHeader(sb: StringBuilder) {
        val needsDynamicLookup =
            collector.foreignFunctions.any { collector.isBridgeableInCWrapper(it) && !collector.canCallDirectlyInCWrapper(it) } ||
                collector.foreignStatics.any { collector.isBridgeableStaticInCWrapper(it) && !collector.isCrateNativeSymbol(it.cSymbolName) }
        if (needsDynamicLookup) {
            sb.append("#ifndef _GNU_SOURCE\n#define _GNU_SOURCE\n#endif\n")
        }
        sb.append("#include \"$headerFileName\"\n#include <errno.h>\n")

        val directForeignFunctions = collector.foreignFunctions.filter(collector::canCallDirectlyInCWrapper)
        val preambleIncludes = extractIncludedHeadersFromPreambles(collector.preambles)
        val inferredSpecs = inferRequiredHeaders(directForeignFunctions, collector.inlineFunctions, collector.explicitHeaders, preambleIncludes)

        val unguardedHeaders = linkedSetOf<String>()
        val guardedGroups = linkedMapOf<String, MutableSet<String>>()
        val winFallbackGroups = linkedSetOf<String>()

        if (collector.foreignFunctions.any { collector.isBridgeableInCWrapper(it) && isAtexitForeignFn(it) }) {
            unguardedHeaders += "stdlib.h"
        }
        for (spec in inferredSpecs) {
            if (spec.guardCondition == null) {
                unguardedHeaders += spec.header
            } else {
                guardedGroups.getOrPut(spec.guardCondition) { linkedSetOf() } += spec.header
                winFallbackGroups.addAll(spec.windowsFallbackHeaders)
            }
        }
        for (hdr in unguardedHeaders) {
            if (hdr !in preambleIncludes) sb.append("#include ${formatIncludeTarget(hdr)}\n")
        }
        if (winFallbackGroups.isNotEmpty()) {
            sb.append("#ifdef _WIN32\n")
            for (hdr in winFallbackGroups) {
                if (hdr !in preambleIncludes) sb.append("#include ${formatIncludeTarget(hdr)}\n")
            }
            sb.append("#endif\n")
        }
        for ((cond, hdrs) in guardedGroups) {
            val filtered = hdrs.filter { it !in preambleIncludes }
            if (filtered.isEmpty()) continue
            sb.append("#if $cond\n")
            for (hdr in filtered) sb.append("#include ${formatIncludeTarget(hdr)}\n")
            sb.append("#endif\n")
        }
        if (needsDynamicLookup) appendWin32OrDlfcnDynamicHeaders(sb)
        sb.append('\n')
        appendPreambles(sb)
        if (collector.usesCppLanguage) sb.append("extern \"C\" {\n\n")
        appendCrateNativeDeclarations(sb)
    }

    override fun renderStaticGetter(st: ForeignStaticInteropSpec): String {
        val sb = StringBuilder()
        val cType = cHeaderTypeForBridge(st.bridgeKind)
        sb.append("$cType ${st.getterSymbolName}(void) {\n")
        // A function the wrapper calls by name is taken by name too: a header may give it no dynamic symbol.
        val directFn = if (st.isSymbolAddress) collector.foreignFunctionOfSymbol(st.cSymbolName)?.takeIf(collector::canCallDirectlyInCWrapper) else null
        if (directFn != null) {
            val symGuard = symbolPlatformGuard(directFn.cSymbolName) ?: collector.crateNativeSymbolGuard(directFn.cSymbolName)
            if (symGuard != null) sb.append("#if $symGuard\n")
            sb.append("    return ($cType)(uintptr_t)&${directFn.cSymbolName};\n")
            if (symGuard != null) sb.append("#else\n    return NULL;\n#endif\n")
            sb.append("}\n")
            return sb.toString()
        }
        appendStaticSymbolPtr(sb, st)
        if (st.getterReturnsAddress) {
            sb.append("    return km_sym_ptr;\n}\n")
            return sb.toString()
        }
        sb.append("    if (km_sym_ptr != NULL) {\n        return *km_sym_ptr;\n    }\n")
        sb.append("    return ${cDefaultFailureLiteral(st.bridgeKind)};\n}\n")
        return sb.toString()
    }

    override fun renderStaticSetter(st: ForeignStaticInteropSpec): String {
        val sb = StringBuilder()
        val cType = cHeaderTypeForBridge(st.bridgeKind)
        sb.append("void ${st.setterSymbolName}($cType km_val) {\n")
        appendStaticSymbolPtr(sb, st)
        sb.append("    if (km_sym_ptr != NULL) {\n        *km_sym_ptr = km_val;\n    }\n}\n")
        return sb.toString()
    }

    override fun renderForeignFunction(fn: ForeignFnInteropSpec): String =
        if (collector.canCallDirectlyInCWrapper(fn)) {
            renderDirectForeignWrapperCFunction(fn)
        } else {
            renderDynamicForeignWrapperCFunction(fn)
        }

    private fun renderDirectForeignWrapperCFunction(fn: ForeignFnInteropSpec): String {
        val sb = StringBuilder()
        val retType = cHeaderTypeForReturn(fn)
        sb.append("$retType ${fn.wrapperSymbolName}(${formatCParamsDecl(fn.params)}) {\n")

        val symGuard = symbolPlatformGuard(fn.cSymbolName) ?: collector.crateNativeSymbolGuard(fn.cSymbolName)
        val callArgs =
            fn.cFunctionParams.joinToString(", ") { param ->
                when (param.bridgeKind) {
                    CAbiBridgeKind.FILE_PTR -> "(FILE*)${param.cName}"
                    CAbiBridgeKind.DIR_PTR -> "(DIR*)${param.cName}"
                    else -> cFunctionArgForParam(param, param.cName)
                }
            }
        val callExpr = "${fn.cSymbolName}($callArgs)"

        if (symGuard != null) sb.append("#if $symGuard\n")
        when (fn.returnBridgeKind) {
            CAbiBridgeKind.VOID, CAbiBridgeKind.NEVER -> sb.append("    ${resultSinkOf(fn)}$callExpr;\n")
            else -> sb.append("    return ($retType)$callExpr;\n")
        }
        if (symGuard != null) {
            sb.append("#else\n")
            for (param in fn.params) sb.append("    (void)${param.cName};\n")
            sb.append("    errno = ENOSYS;\n")
            if (hasNonVoidReturn(fn.returnBridgeKind)) sb.append("    return ${cFailureReturnExpr(fn)};\n")
            sb.append("#endif\n")
        }
        sb.append("}\n")
        return sb.toString()
    }

    private fun renderDynamicForeignWrapperCFunction(fn: ForeignFnInteropSpec): String {
        val sb = StringBuilder()
        val retType = cHeaderTypeForReturn(fn)
        val isAtexit = isAtexitForeignFn(fn)

        sb.append("$retType ${fn.wrapperSymbolName}(${formatCParamsDecl(fn.params, fn.isVariadic)}) {\n")
        if (isAtexit) {
            val cbName = fn.params[0].cName
            appendAtexitGuardPrefix(
                sb = sb,
                nullCheckCond = "$cbName == NULL",
                invalidReturnStmt = "return -1;",
                androidReturnBlock = "    return (int32_t)atexit((void (*)(void))(uintptr_t)$cbName);\n",
            )
        }
        appendDynamicOrWin32DllDispatch(
            sb = sb,
            fn = fn,
            cRet = fn.cFunctionReturnType,
            cParamTypes = formatCFunctionParamTypes(fn),
            callArgs = fn.cFunctionParams.joinToString(", ") { cFunctionArgForParam(it, it.cName) },
            hasReturn = hasNonVoidReturn(fn.returnBridgeKind),
            resultSink = resultSinkOf(fn),
        )
        if (isAtexit) sb.append("#endif\n")
        sb.append("}\n")
        return sb.toString()
    }

    /** Where a by-value result goes: the address the wrapper was given. */
    private fun resultSinkOf(fn: ForeignFnInteropSpec): String =
        fn.byValueResult?.let { "*(${it.cType}*)$RESULT_SLOT_C_PARAM = " }.orEmpty()

    override fun renderInlineFunction(fn: InlineCFunctionSpec): String =
        renderInlineWrapperCFunction(fn)

    override fun emitFileFooter(sb: StringBuilder, emittedSymbols: Set<String>) {
        if (collector.usesCppLanguage) sb.append("} /* extern \"C\" */\n")
    }
}

internal fun renderInlineWrapperCFunction(fn: InlineCFunctionSpec): String {
    val sb = StringBuilder()
    sb.append("${cHeaderTypeForInlineReturn(fn)} ${fn.wrapperSymbolName}(${formatCParamsDecl(fn.params)}) {\n")
    val bodyIdents = if (fn.params.isEmpty()) emptySet() else CHostPreambleTokenScanner(fn.rawBody).collectCIdentifiers()
    for (param in fn.params) {
        if (param.cName !in bodyIdents) {
            sb.append("    (void)${param.cName};\n")
        }
    }
    val bodyTrimmed = fn.rawBody.trim()
    if (bodyTrimmed.isNotEmpty()) {
        for (line in bodyTrimmed.lines()) {
            sb.append(if (line.isBlank()) "\n" else "    ${line.trimEnd()}\n")
        }
    }
    sb.append("}\n")
    return sb.toString()
}

internal fun FfiInteropCollector.buildNativeActualsKotlinContent(
    pkgName: String?,
    cinteropPkg: String,
): String = NativeActualsEmitter(this, pkgName, cinteropPkg).emit()

private class NativeActualsEmitter(
    collector: FfiInteropCollector,
    pkgName: String?,
    private val cinteropPkg: String,
) : PlatformActualsKotlinEmitter(collector, pkgName) {
    override val fileOptIns: List<String> = listOf("ExperimentalForeignApi::class", "ExperimentalUnsignedTypes::class")

    override fun initializeImports() {
        imports += "kotlinx.cinterop.ExperimentalForeignApi"
    }

    override fun convertParamArg(param: InteropParamSpec, noStringConvEnabled: Boolean): String =
        collector.renderNativeParamConversion(param, noStringConvEnabled, imports)

    override fun convertReturnExpr(
        rawCall: String,
        kotlinReturnType: String,
        returnBridgeKind: CAbiBridgeKind,
        returnDefaultExpr: String,
    ): String =
        collector.renderNativeReturnConversion(rawCall, kotlinReturnType, returnBridgeKind, returnDefaultExpr, pkgName, imports)

    private fun resolveCinteropCallee(wrapperSym: String): Pair<String, String> =
        if (wrapperSym in declaredSymbolsInModule) {
            val alias = "cinterop${toPascalCaseIdentifierPart(wrapperSym)}"
            alias to "$cinteropPkg.$wrapperSym as $alias"
        } else {
            wrapperSym to "$cinteropPkg.$wrapperSym"
        }

    override fun renderBridgeableStatic(st: ForeignStaticInteropSpec): String {
        val (getterCallee, getterImport) = resolveCinteropCallee(st.getterWrapperSymbolName)
        val setterPair = if (st.hasWrapperSetter) resolveCinteropCallee(st.setterWrapperSymbolName) else null
        val rendered = renderStandardStaticProperty(st, getterCallee, setterPair?.first)
        val renderedTokens = extractIdentifierTokens(rendered)
        if (getterCallee in renderedTokens) imports += getterImport
        if (setterPair != null && setterPair.first in renderedTokens) imports += setterPair.second
        return rendered
    }

    override fun renderBridgeableCallable(entry: CallableInteropEntry): String {
        val (calleeIdent, calleeImport) = resolveCinteropCallee(entry.wrapperSymbolName)
        val rendered = renderStandardCallable(entry, calleeIdent)
        if (calleeIdent in extractIdentifierTokens(rendered)) imports += calleeImport
        return rendered
    }
}

internal fun wasmWasiScalarType(kind: CAbiBridgeKind): String? =
    bridgeDescriptorFor(kind).wasmWasiScalarType

internal fun FfiInteropCollector.renderWasmWasiScalarArgument(param: InteropParamSpec): String =
    when (param.bridgeKind) {
        CAbiBridgeKind.BOOL -> "if (${param.kotlinName}) 1 else 0"
        CAbiBridgeKind.I8, CAbiBridgeKind.U8,
        CAbiBridgeKind.I16, CAbiBridgeKind.U16,
        CAbiBridgeKind.I32, CAbiBridgeKind.U32,
        -> renderScalarParamArg(param, NumericKind.I32, "toInt")
        CAbiBridgeKind.I64, CAbiBridgeKind.U64 -> renderScalarParamArg(param, NumericKind.I64, "toLong")
        CAbiBridgeKind.F32 -> renderScalarParamArg(param, NumericKind.F32, "toFloat")
        CAbiBridgeKind.F64 -> renderScalarParamArg(param, NumericKind.F64, "toDouble")
        else -> error("Not a scalar Wasm ABI parameter: ${param.bridgeKind}")
    }

internal fun FfiInteropCollector.buildWasmWasiActualsKotlinContent(pkgName: String?): String =
    WasmWasiActualsEmitter(this, pkgName).emit()

/** See [WasiCallsFromC]. Null where the port gets no C of the crate's. */
internal fun FfiInteropCollector.wasiCallsFromC(pkgName: String?): WasiCallsFromC? {
    if (TranslationSession.crateNativeSymbols.isEmpty()) return null
    val packageName = headerContext.rootProjectNamespace ?: headerContext.projectNamespace ?: return null
    return WasiCallsFromC(
        packageName = packageName,
        exportedFunctions = functionsCalledByC.map { listOfNotNull(pkgName, "${it.kotlinName}CalledByC").joinToString(".") },
        content = WasmWasiActualsEmitter(this, pkgName, functionsCalledByCPackage = packageName).emit(),
    )
}

/**
 * The bindings of a module on wasm32-wasi. The C wrapper is an import module, and a Rust function that the C calls an
 * export of this one. An address it is given lies in this module's linear memory, which is where the runtime allocates
 * on this target, so a pointer is passed as the 32-bit address it is, as it is in a Rust build for the same target.
 *
 * [functionsCalledByCPackage] has the function that each call to C is made through, where the C calls the crate's Rust.
 */
private class WasmWasiActualsEmitter(
    collector: FfiInteropCollector,
    pkgName: String?,
    private val functionsCalledByCPackage: String? = null,
) : PlatformActualsKotlinEmitter(collector, pkgName) {
    private val module: String = computeFfiModuleNameLower(collector.headerContext)
    private val emittedImports = linkedSetOf<String>()

    override val fileOptIns: List<String> = listOf("ExperimentalUnsignedTypes::class", "ExperimentalWasmInterop::class")
    override val leadingComment: String? =
        "// The C wrapper is import module $module, over this module's linear memory.".takeIf { collector.hasInteropContent() }

    /** What the wrapper takes or returns for a bridge kind: a scalar as itself, an address as 32 bits. */
    private fun wasmTypeOf(kind: CAbiBridgeKind): String = wasmWasiScalarType(kind) ?: "Int"

    private fun importFunction(
        symbol: String,
        paramTypes: List<String>,
        returnType: String,
    ): String {
        val name = "wasi${toPascalCaseIdentifierPart(symbol)}"
        if (emittedImports.add(symbol)) {
            val paramsSig = paramTypes.mapIndexed { idx, type -> "p$idx: $type" }.joinToString(", ")
            val retSuffix = if (returnType == "Unit") "" else ": $returnType"
            actualBlocks +=
                "@kotlin.wasm.WasmImport(\"$module\", \"$symbol\")\n" +
                "private external fun $name($paramsSig)$retSuffix"
        }
        return name
    }

    /** A Kotlin string handed to C: its bytes and a terminating zero, copied to linear memory for the call. */
    private fun withStringMarshal(
        param: InteropParamSpec,
        noStringConvEnabled: Boolean,
    ): InteropParamSpec {
        if (!param.isDirectStringBridge(noStringConvEnabled)) return param
        val name = param.kotlinName
        val text = if (param.kotlinType.endsWith("?")) "($name ?: \"\")" else name
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(collector.headerContext)
        return param.copy(
            byReference =
                ByReferenceMarshalSpec(
                    valueLocal = "${name}Bytes",
                    valueInit = "($text.encodeToByteArray() + 0.toByte()).toUByteArray()",
                    layoutExpr = "PrimitiveArrayLayouts.uByteArray(${name}Bytes.size)",
                    copyBack = emptyList(),
                    imports = listOf("$coreNs.mem.PrimitiveArrayLayouts"),
                ),
        )
    }

    override fun convertParamArg(param: InteropParamSpec, noStringConvEnabled: Boolean): String {
        if (param.byReference != null && param.isDirectStringBridge(noStringConvEnabled) && param.kotlinType.endsWith("?")) {
            return "if (${param.kotlinName} == null) 0 else ${param.byReferenceAddressLocal}.toInt()"
        }
        return if (wasmWasiScalarType(param.bridgeKind) == null) {
            "${collector.renderPointerParamToLong(param)}.toInt()"
        } else {
            collector.renderWasmWasiScalarArgument(param)
        }
    }

    override fun convertReturnExpr(
        rawCall: String,
        kotlinReturnType: String,
        returnBridgeKind: CAbiBridgeKind,
        returnDefaultExpr: String,
    ): String =
        collector.renderBridgeReturnConversion(
            rawCall = rawCall,
            kotlinReturnType = kotlinReturnType,
            returnBridgeKind = returnBridgeKind,
            returnDefaultExpr = returnDefaultExpr,
            pkgName = pkgName,
            importsOut = imports,
            profile =
                BridgeReturnConversionProfile(
                    subIntBase =
                        when (returnBridgeKind) {
                            CAbiBridgeKind.I8 -> "$rawCall.toByte()"
                            CAbiBridgeKind.I16 -> "$rawCall.toShort()"
                            else -> rawCall
                        },
                    i64Base = rawCall,
                    u64Base = "$rawCall.toULong()",
                    // An address is an unsigned 32-bit offset into linear memory.
                    ptrLongExpr = "$rawCall.toUInt().toLong()",
                    boolExpr = "($rawCall != 0)",
                    f32Expr = rawCall,
                    f64Expr = rawCall,
                    fallbackNonScalar = returnDefaultExpr,
                ),
        )

    override fun renderBridgeableStatic(st: ForeignStaticInteropSpec): String {
        val getter = importFunction(st.getterSymbolName, emptyList(), wasmTypeOf(st.bridgeKind))
        val setter = if (st.hasWrapperSetter) importFunction(st.setterSymbolName, listOf(wasmTypeOf(st.bridgeKind)), "Unit") else null
        return renderStandardStaticProperty(st, getter, setter)
    }

    override fun renderBridgeableCallable(entry: CallableInteropEntry): String {
        val prepared = entry.copy(params = entry.params.map { withStringMarshal(it, entry.noStringConvEnabled) })
        val variadicTypes = if (entry.isVariadicCall) listOf("Int", "Long", "Long", "Long", "Long") else emptyList()
        val callee =
            importFunction(
                symbol = entry.wrapperSymbolName,
                paramTypes = prepared.params.map { wasmTypeOf(it.bridgeKind) } + variadicTypes,
                returnType = if (entry.returnBridgeKind == CAbiBridgeKind.NEVER) "Unit" else wasmTypeOf(entry.returnBridgeKind),
            )
        return renderStandardCallable(prepared, callee)
    }

    override fun renderWrapperCall(call: String): String {
        if (functionsCalledByCPackage == null) return call
        if (functionsCalledByCPackage != pkgName) imports += "$functionsCalledByCPackage.$WITH_FUNCTIONS_CALLED_BY_C"
        return "$WITH_FUNCTIONS_CALLED_BY_C { $call }"
    }

    override fun appendOwnBlocks(blocks: MutableList<String>) {
        collector.functionsCalledByC.mapTo(blocks) { renderFunctionCalledByC(it) }
    }

    /** C's way in to a function of the crate: each argument is made of the number C gives for it, as Rust reads it. */
    private fun renderFunctionCalledByC(fn: FunctionCalledByC): String {
        val written = mutableListOf<String>()
        val locals = mutableListOf<String>()
        val args =
            fn.params.mapIndexed { idx, param ->
                val name = param.kotlinName
                if (param.byReference != null) {
                    val referent =
                        fn.referents[idx]
                            ?: throw UncarriedForeignItemException(
                                "The function ${fn.kotlinName} cannot be called from C: parameter $name: ${param.kotlinType} has no layout to be read through",
                            )
                    val address = "$name.toUInt().toLong()"
                    if (!referent.isMut) return@mapIndexed "${referent.layoutExpr}.readNative($address)"
                    locals += "val ${name}Value = ${referent.layoutExpr}.readNative($address)"
                    written += "${referent.layoutExpr}.writeNative($address, ${name}Value)"
                    return@mapIndexed "${name}Value"
                }
                if (param.bridgeKind == CAbiBridgeKind.BY_VALUE_OBJECT) {
                    throw UncarriedForeignItemException(
                        "The function ${fn.kotlinName} cannot be called from C: parameter $name: ${param.kotlinType} has no C type",
                    )
                }
                val given =
                    when (param.pointerWidthCType) {
                        null -> name
                        "size_t", "unsigned long" -> "$name.toUInt().toLong()"
                        else -> "$name.toLong()"
                    }
                convertReturnExpr(given, param.kotlinType, param.bridgeKind, "")
            }
        val paramsSig =
            fn.params.joinToString(", ") { "${it.kotlinName}: ${if (it.pointerWidthCType != null) "Int" else wasmTypeOf(it.bridgeKind)}" }
        val call = "${fn.kotlinName}(${args.joinToString(", ")})"
        val returnsValue = fn.returnBridgeKind != CAbiBridgeKind.VOID && fn.returnBridgeKind != CAbiBridgeKind.NEVER
        val returned =
            if (!returnsValue) {
                null
            } else {
                val result = InteropParamSpec(kotlinName = "kmResult", cName = "", kotlinType = fn.kotlinReturnType, bridgeKind = fn.returnBridgeKind)
                convertParamArg(result, noStringConvEnabled = true).let { if (fn.pointerWidthCReturnType != null) "($it).toInt()" else it }
            }
        val returnType = if (fn.pointerWidthCReturnType != null) "Int" else wasmTypeOf(fn.returnBridgeKind)
        val lines = locals + (if (returned != null) "val kmResult = $call" else call) + written + listOfNotNull(returned?.let { "return $it" })
        return "@kotlin.wasm.WasmExport(\"${fn.cSymbolName}\")\n" +
            "internal fun ${fn.kotlinName}CalledByC($paramsSig)${if (returned != null) ": $returnType" else ""} {\n" +
            lines.joinToString("") { "    $it\n" } +
            "}"
    }
}

internal fun wasmJsInteropTypeForParam(
    param: InteropParamSpec,
    noStringConvEnabled: Boolean,
    ktStringType: String = "String",
): String =
    when {
        param.isDirectStringBridge(noStringConvEnabled) -> "$ktStringType?"
        param.bridgeKind == CAbiBridgeKind.BY_VALUE_OBJECT -> ktStringType
        else -> bridgeDescriptorFor(param.bridgeKind).wasmJsType ?: ktStringType
    }

internal fun wasmJsInteropTypeForReturn(
    returnBridgeKind: CAbiBridgeKind,
    ktStringType: String = "String",
): String =
    bridgeDescriptorFor(returnBridgeKind).wasmJsType ?: ktStringType

internal fun renderWasmJsExternalDecl(
    wrapperSymbolName: String,
    paramTypes: List<String>,
    returnType: String,
    ffiModName: String,
): String {
    // The loaded addon is the first argument, so a call reads the property that loads it.
    val jsParamNames = paramTypes.indices.joinToString(", ") { "p$it" }
    val jsAllParams = (listOf("addon") + paramTypes.indices.map { "p$it" }).joinToString(", ")
    val ktParams = (listOf("addon: JsAny?") + paramTypes.mapIndexed { idx, t -> "p$idx: $t" }).joinToString(", ")
    val retSuffix = if (returnType == "Unit") "" else ": $returnType"
    val wasmFnName = "wasm${toPascalCaseIdentifierPart(wrapperSymbolName)}"
    return "@JsFun(\"($jsAllParams) => addon.$wrapperSymbolName($jsParamNames)\")\n" +
        "private external fun $wasmFnName($ktParams)$retSuffix"
}

internal fun FfiInteropCollector.buildWasmJsActualsKotlinContent(
    pkgName: String?,
    stemPascal: String,
    ffiModName: String,
): String = WasmJsActualsEmitter(this, pkgName, stemPascal, ffiModName).emit()

private class WasmJsActualsEmitter(
    collector: FfiInteropCollector,
    pkgName: String?,
    private val stemPascal: String,
    private val ffiModName: String,
) : PlatformActualsKotlinEmitter(collector, pkgName) {
    private val addonPropName = "${stemPascal.replaceFirstChar { it.lowercase() }}NapiAddon"
    private val externalDecls = mutableListOf<String>()
    private val emittedExternals = linkedSetOf<String>()
    private var usesAddon = false

    override val fileOptIns: List<String> = listOf("ExperimentalUnsignedTypes::class", "ExperimentalWasmJsInterop::class")
    override val stringifyVariadicArgs: Boolean = true

    override fun convertParamArg(param: InteropParamSpec, noStringConvEnabled: Boolean): String =
        collector.renderJsOrWasmParamConversion(param, noStringConvEnabled)

    override fun convertReturnExpr(
        rawCall: String,
        kotlinReturnType: String,
        returnBridgeKind: CAbiBridgeKind,
        returnDefaultExpr: String,
    ): String =
        collector.renderWasmJsReturnConversion(rawCall, kotlinReturnType, returnBridgeKind, returnDefaultExpr, pkgName, imports)

    private fun registerExternalIfNeeded(wrapperSymbol: String, paramTypes: List<String>, returnType: String) {
        if (emittedExternals.add(wrapperSymbol)) {
            externalDecls += renderWasmJsExternalDecl(wrapperSymbol, paramTypes, returnType, ffiModName)
        }
    }

    override fun renderBridgeableStatic(st: ForeignStaticInteropSpec): String {
        usesAddon = true
        registerExternalIfNeeded(st.getterWrapperSymbolName, emptyList(), wasmJsInteropTypeForReturn(st.bridgeKind, ktStringType))
        if (st.hasWrapperSetter) {
            val setterType = wasmJsInteropTypeForParam(st.asSetterParamSpec(), noStringConvEnabled = true, ktStringType = ktStringType)
            registerExternalIfNeeded(st.setterWrapperSymbolName, listOf(setterType), "Unit")
        }
        return renderStandardStaticProperty(
            st = st,
            getterCallee = "wasm${toPascalCaseIdentifierPart(st.getterWrapperSymbolName)}",
            setterCallee = "wasm${toPascalCaseIdentifierPart(st.setterWrapperSymbolName)}",
            leadingArg = addonPropName,
        )
    }

    override fun onBeforeDedupBridgeableCallable(entry: CallableInteropEntry) {
        val baseParamTypes = entry.params.map { wasmJsInteropTypeForParam(it, entry.noStringConvEnabled, ktStringType) }
        val allParamTypes =
            if (entry.isVariadicCall) {
                baseParamTypes + listOf("Int", ktStringType, ktStringType, ktStringType, ktStringType)
            } else {
                baseParamTypes
            }
        registerExternalIfNeeded(entry.wrapperSymbolName, allParamTypes, wasmJsInteropTypeForReturn(entry.returnBridgeKind, ktStringType))
    }

    override fun renderBridgeableCallable(entry: CallableInteropEntry): String {
        usesAddon = true
        return renderStandardCallable(entry, "wasm${toPascalCaseIdentifierPart(entry.wrapperSymbolName)}", leadingArg = addonPropName)
    }

    override fun prependPreambleBlocks(blocks: MutableList<String>) {
        if (!usesAddon) return
        val loadJs = "() => { ${buildNodeNapiLoaderJsBody(ffiModName, returnBooleanStatus = false)}}"
        blocks.add(
            0,
            "@JsFun(\"$loadJs\")\n" +
                "private external fun load${stemPascal}NapiAddon(): JsAny?\n\n" +
                "private val $addonPropName: JsAny? = load${stemPascal}NapiAddon()\n\n" +
                externalDecls.joinToString("\n\n"),
        )
    }
}

internal fun FfiInteropCollector.renderWasmJsReturnConversion(
    rawCall: String,
    kotlinReturnType: String,
    returnBridgeKind: CAbiBridgeKind,
    returnDefaultExpr: String,
    pkgName: String?,
    importsOut: MutableSet<String>,
): String =
    renderBridgeReturnConversion(
        rawCall = rawCall,
        kotlinReturnType = kotlinReturnType,
        returnBridgeKind = returnBridgeKind,
        returnDefaultExpr = returnDefaultExpr,
        pkgName = pkgName,
        importsOut = importsOut,
        profile =
            BridgeReturnConversionProfile(
                subIntBase = rawCall,
                i64Base = "$rawCall.toLong()",
                u64Base = "$rawCall.toULong()",
                ptrLongExpr = "$rawCall.toLong()",
                boolExpr = rawCall,
                f32Expr = "$rawCall.toFloat()",
                f64Expr = rawCall,
                fallbackNonScalar = returnDefaultExpr,
            ),
    )

internal fun FfiInteropCollector.renderPointerParamToCPointer(
    param: InteropParamSpec,
    importsOut: MutableSet<String>,
): String {
    importsOut += "kotlinx.cinterop.ByteVar"
    importsOut += "kotlinx.cinterop.toCPointer"
    val longAddr = renderPointerParamToLong(param)
    return "$longAddr.toCPointer<ByteVar>()"
}

internal fun FfiInteropCollector.renderNativeParamConversion(
    param: InteropParamSpec,
    noStringConvEnabled: Boolean,
    importsOut: MutableSet<String>,
): String {
    val desc = bridgeDescriptorFor(param.bridgeKind)
    if (param.bridgeKind == CAbiBridgeKind.CONST_CSTR) {
        return when {
            !noStringConvEnabled -> param.kotlinName
            param.kotlinType == "String?" -> {
                importsOut += "kotlinx.cinterop.cstr"
                "${param.kotlinName}?.cstr"
            }
            param.kotlinType == "String" -> {
                importsOut += "kotlinx.cinterop.cstr"
                "${param.kotlinName}.cstr"
            }
            else -> renderPointerParamToCPointer(param, importsOut)
        }
    }
    if (desc.isPointerAddress) return renderPointerParamToCPointer(param, importsOut)
    if (param.bridgeKind == CAbiBridgeKind.BOOL) return renderBoolParamArg(param)
    val nk = desc.numericKind
    if (nk != null && (nk.isIntegerNumericKind() || nk == NumericKind.F32 || nk == NumericKind.F64)) {
        return renderScalarParamArg(param, nk, conversionMethodForNumericKind(nk))
    }
    return param.kotlinName
}

internal fun FfiInteropCollector.renderNativeReturnConversion(
    rawCall: String,
    kotlinReturnType: String,
    returnBridgeKind: CAbiBridgeKind,
    returnDefaultExpr: String,
    pkgName: String?,
    importsOut: MutableSet<String>,
): String {
    val ptrLong = "$rawCall?.toLong() ?: 0L"
    return renderBridgeReturnConversion(
        rawCall = rawCall,
        kotlinReturnType = kotlinReturnType,
        returnBridgeKind = returnBridgeKind,
        returnDefaultExpr = returnDefaultExpr,
        pkgName = pkgName,
        importsOut = importsOut,
        profile =
            BridgeReturnConversionProfile(
                subIntBase = rawCall,
                i64Base = rawCall,
                u64Base = rawCall,
                ptrLongExpr = ptrLong,
                ptrLongReceiverExpr = "($ptrLong)",
                boolExpr = rawCall,
                f32Expr = rawCall,
                f64Expr = rawCall,
                nativeTypedIntegrals = true,
                callbackConvertsNonLongNumeric = true,
                pointerImport = "kotlinx.cinterop.toLong",
                fallbackNonScalar = rawCall,
            ),
    )
}

internal fun inferRequiredHeaders(
    foreignFunctions: List<ForeignFnInteropSpec>,
    inlineFunctions: List<InlineCFunctionSpec>,
    explicitHeaders: Set<String>,
    preambleIncludes: Set<String>,
): List<PlatformHeaderSpec> {
    val specs = mutableListOf<PlatformHeaderSpec>()
    explicitHeaders.mapTo(specs, ::classifyHeaderGuard)
    for (fn in foreignFunctions) {
        specs.addAll(headersForCSymbol(fn.cSymbolName))
        if (fn.returnBridgeKind == CAbiBridgeKind.FILE_PTR || fn.params.any { it.bridgeKind == CAbiBridgeKind.FILE_PTR }) {
            specs += PlatformHeaderSpec("stdio.h")
        }
        if (fn.returnBridgeKind == CAbiBridgeKind.DIR_PTR || fn.params.any { it.bridgeKind == CAbiBridgeKind.DIR_PTR }) {
            specs += PlatformHeaderSpec("dirent.h", guardCondition = "!defined(_WIN32)")
        }
    }
    for (fn in inlineFunctions) {
        val bodyIdents = CHostPreambleTokenScanner(fn.rawBody).collectCIdentifiers()
        for ((sym, hdrList) in C_SYMBOL_HEADERS) {
            if (sym in bodyIdents) specs.addAll(hdrList)
        }
    }
    return specs.filter { it.header !in preambleIncludes }.distinct()
}

private const val BSD_APPLE_GUARD =
    "defined(__APPLE__) || defined(__FreeBSD__) || defined(__NetBSD__) || defined(__OpenBSD__)"

private fun classifyHeaderGuard(header: String): PlatformHeaderSpec {
    val target = formatIncludeTarget(header)
    return when {
        header in PORTABLE_STD_HEADERS -> PlatformHeaderSpec(header)
        header.startsWith("linux/") || header == "sys/epoll.h" || header == "sys/eventfd.h" || header == "sys/signalfd.h" ->
            PlatformHeaderSpec(header, guardCondition = "defined(__linux__)")
        header == "sys/event.h" || header.startsWith("mach/") ->
            PlatformHeaderSpec(header, guardCondition = BSD_APPLE_GUARD)
        header in WINDOWS_ONLY_HEADERS ->
            PlatformHeaderSpec(header, guardCondition = "defined(_WIN32)")
        header in COMMON_POSIX_HEADERS ->
            PlatformHeaderSpec(header, guardCondition = "!defined(_WIN32)")
        else ->
            PlatformHeaderSpec(header, guardCondition = "!defined(_WIN32) && defined(__has_include) && __has_include($target)")
    }
}

internal fun symbolPlatformGuard(cSymbol: String): String? =
    when (cSymbol) {
        in LINUX_ONLY_SYMBOLS -> "defined(__linux__)"
        in BSD_APPLE_ONLY_SYMBOLS -> BSD_APPLE_GUARD
        in POSIX_NON_WIN32_SYMBOLS -> "!defined(_WIN32)"
        else -> null
    }

private fun headersForCSymbol(symbol: String): List<PlatformHeaderSpec> =
    C_SYMBOL_HEADERS[symbol].orEmpty()

private val WINDOWS_ONLY_HEADERS: Set<String>
    get() = activeRules().words("windowsOnlyHeaders")
private val PORTABLE_STD_HEADERS: Set<String>
    get() = activeRules().words("portableStdHeaders")
private val COMMON_POSIX_HEADERS: Set<String>
    get() = activeRules().words("commonPosixHeaders")
private val LINUX_ONLY_SYMBOLS: Set<String>
    get() = activeRules().words("linuxOnlySymbols")
private val BSD_APPLE_ONLY_SYMBOLS: Set<String>
    get() = activeRules().words("bsdAppleOnlySymbols")
private val POSIX_NON_WIN32_SYMBOLS: Set<String>
    get() = activeRules().words("posixNonWin32Symbols")

internal fun isDirectCallSafeSymbol(fn: ForeignFnInteropSpec): Boolean =
    fn.dllName == null && DIRECT_C_SYMBOL_ARITY[fn.cSymbolName] == fn.params.size

private val DIRECT_C_SYMBOL_ARITY: Map<String, Int>
    get() = activeRules().intGroupMap("directCSymbolArity")

private val C_SYMBOL_HEADERS_MEMO =
    RegistryMemo { reg ->
        buildMap {
            for (ruleNode in reg.mappings("cSymbolHeaderRules")) {
                val specs =
                    ruleNode.mappingList("headers").map { hdrNode ->
                        PlatformHeaderSpec(
                            hdrNode.string("name"),
                            hdrNode.optionalString("guard"),
                            hdrNode.explicitStringList("windowsFallbacks"),
                        )
                    }
                for (sym in ruleNode.wordSet("symbols")) {
                    put(sym, specs)
                }
            }
        }
    }

private val C_SYMBOL_HEADERS: Map<String, List<PlatformHeaderSpec>>
    get() = C_SYMBOL_HEADERS_MEMO.get()
