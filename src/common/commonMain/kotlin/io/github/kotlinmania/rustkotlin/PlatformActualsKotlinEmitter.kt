package io.github.kotlinmania.rustkotlin

/**
 * A foreign item that cannot be carried across the C boundary. Its file is not translated: the translator writes
 * no body that stands in for a call it cannot make.
 */
internal class UncarriedForeignItemException(
    message: String,
) : IllegalStateException(message)

/**
 * Unified callable entry across both `extern "C"` foreign functions and inline `c!` / `cpp!` blocks.
 */
internal data class CallableInteropEntry(
    val visibilityPrefix: String,
    val kotlinName: String,
    val wrapperSymbolName: String,
    val params: List<InteropParamSpec>,
    val kotlinReturnType: String,
    val returnBridgeKind: CAbiBridgeKind,
    val returnDefaultExpr: String,
    val noStringConvEnabled: Boolean,
    val isVariadicCall: Boolean,
    val isVariadicFallback: Boolean,
    val isBridgeable: Boolean,
    val kotlinTypeParams: List<String> = emptyList(),
    val layoutParams: List<String> = emptyList(),
    val byValueResult: ByValueResultSpec? = null,
)

/**
 * Extensible base class for emitting platform-specific `actual` Kotlin source files
 * (`NativeActuals.kt`, `JvmActuals.kt`, `AndroidActuals.kt`, `JsActuals.kt`, `WasmJsActuals.kt`, `WasmWasiActuals.kt`).
 */
internal abstract class PlatformActualsKotlinEmitter(
    protected val collector: FfiInteropCollector,
    protected val pkgName: String?,
) {
    protected val imports: LinkedHashSet<String> = linkedSetOf()
    protected val actualBlocks: MutableList<String> = mutableListOf()
    protected val emittedActuals: LinkedHashSet<String> = linkedSetOf()
    protected val ktStringType: String = if (collector.shadowsKotlinString(pkgName)) "kotlin.String" else "String"
    protected val declaredSymbolsInModule: Set<String> by lazy { collector.declaredModuleSymbolNames() }

    protected abstract val fileOptIns: List<String>

    protected open val leadingComment: String? = null

    protected open val stringifyVariadicArgs: Boolean = false

    protected open fun initializeImports() = Unit

    protected open fun convertParamArg(param: InteropParamSpec, noStringConvEnabled: Boolean): String = param.kotlinName

    protected open fun convertReturnExpr(
        rawCall: String,
        kotlinReturnType: String,
        returnBridgeKind: CAbiBridgeKind,
        returnDefaultExpr: String,
    ): String = rawCall

    protected abstract fun renderBridgeableStatic(st: ForeignStaticInteropSpec): String

    // A static whose type C cannot be told is not written: no body stands in for reading what C holds.
    protected open fun renderUnbridgeableStatic(st: ForeignStaticInteropSpec): String =
        throw UncarriedForeignItemException(
            "The foreign static ${st.cSymbolName} cannot be bound: its type ${st.kotlinType} has no layout to be read through at the address of the C symbol",
        )

    protected open fun onBeforeDedupBridgeableCallable(entry: CallableInteropEntry) = Unit

    protected abstract fun renderBridgeableCallable(entry: CallableInteropEntry): String

    // A C function with a parameter or result C cannot be told is not written: no body stands in for the call.
    protected open fun renderUnbridgeableCallable(entry: CallableInteropEntry): String {
        val reasons =
            buildList {
                for (param in entry.params) {
                    if (param.bridgeKind == CAbiBridgeKind.BY_VALUE_OBJECT) {
                        add("parameter ${param.kotlinName}: ${param.kotlinType} has no C type or no layout to be passed through")
                    }
                }
                if (entry.returnBridgeKind == CAbiBridgeKind.BY_VALUE_OBJECT) {
                    add("the result ${entry.kotlinReturnType} has no C type or no layout to be returned through")
                }
                if (entry.isVariadicFallback && entry.params.isEmpty()) add("it takes only variadic arguments")
            }
        throw UncarriedForeignItemException(
            "The foreign function ${entry.kotlinName} cannot be bound: ${reasons.joinToString("; ")}",
        )
    }

    protected open fun prependPreambleBlocks(blocks: MutableList<String>) = Unit

    /** [call], a call to the wrapper's function, as the platform makes it. */
    protected open fun renderWrapperCall(call: String): String = call

    /** What a platform has beside the bindings to C. */
    protected open fun appendOwnBlocks(blocks: MutableList<String>) = Unit

    fun emit(): String {
        val sb = StringBuilder()
        if (fileOptIns.isNotEmpty()) {
            sb.append("@file:OptIn(").append(fileOptIns.joinToString(", ")).append(")\n\n")
        }
        if (!pkgName.isNullOrBlank()) {
            sb.append("package ").append(pkgName).append("\n\n")
        }
        initializeImports()

        for (st in collector.foreignStatics) {
            if (!emittedActuals.add("val:${st.kotlinName}")) continue
            actualBlocks +=
                if (collector.isBridgeableStaticInCWrapper(st)) {
                    renderBridgeableStatic(st)
                } else {
                    renderUnbridgeableStatic(st)
                }
        }

        for (entry in collectAllCallableEntries()) {
            if (entry.isBridgeable) {
                onBeforeDedupBridgeableCallable(entry)
            }
            if (!emittedActuals.add("fn:${entry.kotlinName}:${entry.params.size}")) continue
            actualBlocks +=
                if (entry.isBridgeable) {
                    renderBridgeableCallable(entry)
                } else {
                    renderUnbridgeableCallable(entry)
                }
        }

        appendOwnBlocks(actualBlocks)
        prependPreambleBlocks(actualBlocks)
        return collector.finalizeActualsKotlinFile(
            sb = sb,
            actualBlocks = actualBlocks,
            imports = imports,
            pkgName = pkgName,
            leadingComment = leadingComment,
        )
    }

    private fun collectAllCallableEntries(): List<CallableInteropEntry> =
        buildList(collector.foreignFunctions.size + collector.inlineFunctions.size) {
            for (fn in collector.foreignFunctions) {
                add(
                    CallableInteropEntry(
                        visibilityPrefix = fn.visibilityPrefix,
                        kotlinName = fn.kotlinName,
                        wrapperSymbolName = fn.wrapperSymbolName,
                        params = fn.params,
                        kotlinReturnType = fn.kotlinReturnType,
                        returnBridgeKind = fn.returnBridgeKind,
                        returnDefaultExpr = fn.returnDefaultExpr,
                        noStringConvEnabled = requiresNoStringConversion(fn.params),
                        isVariadicCall = fn.isVariadic,
                        isVariadicFallback = fn.isVariadic,
                        isBridgeable = collector.isBridgeableInCWrapper(fn),
                        kotlinTypeParams = fn.kotlinTypeParams,
                        layoutParams = fn.layoutParams,
                        byValueResult = fn.byValueResult,
                    ),
                )
            }
            for (fn in collector.inlineFunctions) {
                add(
                    CallableInteropEntry(
                        visibilityPrefix = fn.visibilityPrefix,
                        kotlinName = fn.kotlinName,
                        wrapperSymbolName = fn.wrapperSymbolName,
                        params = fn.params,
                        kotlinReturnType = fn.kotlinReturnType,
                        returnBridgeKind = fn.returnBridgeKind,
                        returnDefaultExpr = fn.returnDefaultExpr,
                        noStringConvEnabled = requiresNoStringConversion(fn.params),
                        isVariadicCall = false,
                        isVariadicFallback = fn.isVariadic,
                        isBridgeable = collector.isBridgeableInlineInCWrapper(fn),
                    ),
                )
            }
        }

    /**
     * A static read and written through the wrapper's functions. [leadingArg] is passed before any other
     * argument, where the platform's functions take the loaded library first.
     */
    protected fun renderStandardStaticProperty(
        st: ForeignStaticInteropSpec,
        getterCallee: String,
        setterCallee: String? = null,
        leadingArg: String? = null,
    ): String {
        val getterCall = renderWrapperCall("$getterCallee(${leadingArg.orEmpty()})")
        if (st.isSymbolAddress) {
            return renderStaticPropertyDecl(st, convertReturnExpr(getterCall, "Long", CAbiBridgeKind.OPAQUE_PTR, "0L"))
        }
        val addressLayout = st.addressLayoutExpr
        if (addressLayout != null) {
            imports += st.addressLayoutImports
            val address = convertReturnExpr(getterCall, "Long", CAbiBridgeKind.OPAQUE_PTR, "0L")
            return renderStaticPropertyDecl(
                st,
                "$addressLayout.readNative($address)",
                if (st.isMutable) "$addressLayout.writeNative($address, value)" else null,
            )
        }
        val getBody = convertReturnExpr(getterCall, st.kotlinType, st.bridgeKind, st.defaultExpr)
        val setCall =
            if (st.hasWrapperSetter) {
                val setArg = convertParamArg(st.asSetterParamSpec(), noStringConvEnabled = true)
                renderWrapperCall("${setterCallee ?: st.setterWrapperSymbolName}(${listOfNotNull(leadingArg, setArg).joinToString(", ")})")
            } else {
                null
            }
        return renderStaticPropertyDecl(st, getBody, setCall)
    }

    protected fun renderStaticPropertyDecl(
        st: ForeignStaticInteropSpec,
        getExpr: String,
        setCallExpr: String? = null,
    ): String {
        val declarationPrefix = st.visibilityPrefix + collector.kotlinImplementationModifier
        if (!st.isMutable) {
            return "${declarationPrefix}val ${st.kotlinName}: ${st.kotlinType}\n" +
                "    get() = $getExpr"
        }
        val setterStmt = setCallExpr ?: error("Mutable static ${st.kotlinName} requires setCallExpr")
        return "${declarationPrefix}var ${st.kotlinName}: ${st.kotlinType}\n" +
            "    get() = $getExpr\n" +
            "    set(value) {\n" +
            "        $setterStmt\n" +
            "    }"
    }

    protected fun renderStandardCallable(
        entry: CallableInteropEntry,
        calleeExpr: String,
        leadingArg: String? = null,
    ): String {
        val baseArgs = entry.params.map { convertParamArg(it, entry.noStringConvEnabled) }
        val allArgs =
            if (entry.isVariadicCall) {
                appendVariadicKotlinArgs(baseArgs, stringifyArgs = stringifyVariadicArgs)
            } else {
                baseArgs
            }
        val rawCall = renderWrapperCall("$calleeExpr(${(listOfNotNull(leadingArg) + allArgs).joinToString(", ")})")
        val coreNamespace = CoreIntrinsicLowering.resolveCoreNamespace(collector.headerContext)
        if (entry.returnBridgeKind == CAbiBridgeKind.NEVER || entry.kotlinReturnType == "Nothing") {
            // Rust traps if a function declared never to return does; so does the port.
            imports += "$coreNamespace.intrinsics.kmAbort"
        }
        val bodyExpr = convertReturnExpr(rawCall, entry.kotlinReturnType, entry.returnBridgeKind, entry.returnDefaultExpr)
        if (entry.params.any { it.byReference != null } || entry.byValueResult != null) {
            val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(collector.headerContext)
            imports += "$coreNs.intrinsics.kmAlloc"
            imports += "$coreNs.intrinsics.kmAllocZeroed"
            imports += "$coreNs.intrinsics.kmDealloc"
            imports += entry.byValueResult?.imports.orEmpty()
            for (param in entry.params) imports += param.byReference?.imports.orEmpty()
            return renderByReferenceActualFunctionDecl(
                visibilityPrefix = entry.visibilityPrefix,
                kotlinName = entry.kotlinName,
                params = entry.params,
                kotlinReturnType = entry.kotlinReturnType,
                returnBridgeKind = entry.returnBridgeKind,
                isVariadic = entry.isVariadicCall,
                bodyExpr = bodyExpr,
                declarationModifier = collector.kotlinImplementationModifier,
                kotlinTypeParams = entry.kotlinTypeParams,
                layoutParams = entry.layoutParams,
                byValueResult = entry.byValueResult,
            )
        }
        return renderActualFunctionDecl(
            visibilityPrefix = entry.visibilityPrefix,
            kotlinName = entry.kotlinName,
            params = entry.params,
            kotlinReturnType = entry.kotlinReturnType,
            returnBridgeKind = entry.returnBridgeKind,
            isVariadic = entry.isVariadicCall,
            rawCall = rawCall,
            bodyExpr = bodyExpr,
            declarationModifier = collector.kotlinImplementationModifier,
        )
    }
}

/**
 * Extensible base class for emitting native host C/C++ bridge files
 * (`*_wrapper.c`, `*_jni.c`, and `*_bindings.cpp` N-API addons).
 */
internal abstract class NativeHostBridgeSourceEmitter(
    protected val collector: FfiInteropCollector,
    protected val isCpp: Boolean,
) {
    protected val nullLit: String = if (isCpp) "nullptr" else "NULL"

    protected open val directReturnOnDispatch: Boolean = false

    /** False where the file includes a header that declares the structs and unions already. */
    protected open val declaresAggregateTypes: Boolean = true

    protected open val defaultWindowsDllOrder: Pair<String, String> = "ucrtbase.dll" to "msvcrt.dll"

    protected open fun staticGetterDedupKey(st: ForeignStaticInteropSpec): String = st.getterWrapperSymbolName

    protected open fun staticSetterDedupKey(st: ForeignStaticInteropSpec): String = st.setterWrapperSymbolName

    protected abstract fun emitFileHeader(sb: StringBuilder)

    protected abstract fun renderStaticGetter(st: ForeignStaticInteropSpec): String

    protected abstract fun renderStaticSetter(st: ForeignStaticInteropSpec): String

    protected abstract fun renderForeignFunction(fn: ForeignFnInteropSpec): String

    protected abstract fun renderInlineFunction(fn: InlineCFunctionSpec): String

    protected open fun emitFileFooter(
        sb: StringBuilder,
        emittedSymbols: Set<String>,
    ) = Unit

    fun emit(): String {
        val sb = StringBuilder()
        emitFileHeader(sb)
        if (declaresAggregateTypes) {
            sb.append(collector.renderCAggregateTypedefs())
            appendCrateNativeDeclarations(sb)
        }
        val emitted = linkedSetOf<String>()
        for (st in collector.foreignStatics) {
            if (!collector.isBridgeableStaticInCWrapper(st)) continue
            if (emitted.add(staticGetterDedupKey(st))) {
                sb.append(renderStaticGetter(st)).append('\n')
            }
            if (st.hasWrapperSetter && emitted.add(staticSetterDedupKey(st))) {
                sb.append(renderStaticSetter(st)).append('\n')
            }
        }
        for (fn in collector.foreignFunctions) {
            if (!collector.isBridgeableInCWrapper(fn)) continue
            if (!emitted.add(fn.wrapperSymbolName)) continue
            sb.append(renderForeignFunction(fn)).append('\n')
        }
        for (fn in collector.inlineFunctions) {
            if (!collector.isBridgeableInlineInCWrapper(fn)) continue
            if (!emitted.add(fn.wrapperSymbolName)) continue
            sb.append(renderInlineFunction(fn)).append('\n')
        }
        emitFileFooter(sb, emitted)
        return sb.toString()
    }

    protected fun appendWin32OrDlfcnDynamicHeaders(sb: StringBuilder) {
        sb.append("#ifdef _WIN32\n")
        sb.append("#ifndef WIN32_LEAN_AND_MEAN\n#define WIN32_LEAN_AND_MEAN\n#endif\n")
        sb.append("#include <windows.h>\n")
        sb.append("#else\n")
        sb.append("#include <dlfcn.h>\n")
        sb.append("#ifndef RTLD_DEFAULT\n#define RTLD_DEFAULT ((void*)0)\n#endif\n")
        sb.append("#endif\n")
    }

    protected fun appendPreambles(sb: StringBuilder) {
        for (chunk in collector.preambles) {
            sb.append(chunk).append("\n\n")
        }
    }

    protected fun formatCFunctionParamTypes(fn: ForeignFnInteropSpec): String {
        val cParams = fn.cFunctionParams
        val cParamTypesOnly = cParams.joinToString(", ", transform = ::cFunctionTypeForParam)
        return when {
            fn.isVariadic -> "$cParamTypesOnly, ..."
            cParams.isEmpty() -> "void"
            else -> cParamTypesOnly
        }
    }

    protected fun hasNonVoidReturn(returnBridgeKind: CAbiBridgeKind): Boolean =
        returnBridgeKind != CAbiBridgeKind.VOID && returnBridgeKind != CAbiBridgeKind.NEVER

    protected fun appendAtexitGuardPrefix(
        sb: StringBuilder,
        nullCheckCond: String,
        invalidReturnStmt: String,
        androidReturnBlock: String,
    ) {
        sb.append("    if ($nullCheckCond) {\n")
        sb.append("        errno = EINVAL;\n")
        sb.append("        $invalidReturnStmt\n")
        sb.append("    }\n")
        sb.append("#ifdef __ANDROID__\n")
        sb.append(androidReturnBlock)
        sb.append("#else\n")
    }

    /** Whether [fn] is a function the crate's own C defines and this file calls by name. */
    protected fun callsCrateNative(fn: ForeignFnInteropSpec): Boolean =
        collector.isCrateNativeSymbol(fn.cSymbolName) && collector.canCallDirectlyInCWrapper(fn)

    /**
     * Declares what the crate's own C or assembly defines and this file calls. The port compiles that C into the
     * same library, so the linker joins the two: nothing is looked up when the program runs.
     */
    protected fun appendCrateNativeDeclarations(sb: StringBuilder) {
        val declared = linkedMapOf<String, String>()
        for (fn in collector.foreignFunctions) {
            if (!callsCrateNative(fn)) continue
            declared.getOrPut(fn.cSymbolName) { "extern ${fn.cFunctionReturnType} ${fn.cSymbolName}(${formatCFunctionParamTypes(fn)});" }
        }
        for (st in collector.foreignStatics) {
            if (!collector.isCrateNativeSymbol(st.cSymbolName) || !collector.isBridgeableStaticInCWrapper(st)) continue
            declared.getOrPut(st.cSymbolName) { "extern ${cHeaderTypeForBridge(st.bridgeKind)} ${st.cSymbolName};" }
        }
        if (declared.isEmpty()) return
        sb.append("/* Defined by the crate's own C or assembly, which this port compiles and links. */\n")
        if (isCpp) sb.append("extern \"C\" {\n")
        declared.values.forEach { sb.append(it).append('\n') }
        if (isCpp) sb.append("}\n")
        sb.append('\n')
    }

    /**
     * Calls [fn], which the crate's own C defines, by name, and leaves what it returns in `km_res`.
     *
     * Where the Rust does not name the function the C may have none: the call is compiled where the Rust names it,
     * and elsewhere the wrapper answers as it does for a function that is not there.
     */
    protected fun appendCrateNativeCall(
        sb: StringBuilder,
        fn: ForeignFnInteropSpec,
        callArgs: String,
        hasReturn: Boolean,
        unusedParams: List<InteropParamSpec> = fn.params,
        resultSink: String = "",
    ) {
        val guard = collector.crateNativeSymbolGuard(fn.cSymbolName)
        val cRet = fn.cFunctionReturnType
        val call = "${fn.cSymbolName}($callArgs)"
        if (guard != null) sb.append("#if $guard\n")
        sb.append(if (hasReturn) "    $cRet km_res = $call;\n" else "    $resultSink$call;\n")
        if (guard != null) {
            sb.append("#else\n")
            for (p in unusedParams) sb.append("    (void)${p.cName};\n")
            sb.append("    errno = ENOSYS;\n")
            if (hasReturn) sb.append("    $cRet km_res = ${cFailureReturnExpr(fn, isCpp = isCpp)};\n")
            sb.append("#endif\n")
        }
    }

    /** The address of a static in `km_sym_ptr`: the linker's for one the crate's own C defines, otherwise looked up. */
    protected fun appendStaticSymbolPtr(sb: StringBuilder, st: ForeignStaticInteropSpec): String {
        if (!collector.isCrateNativeSymbol(st.cSymbolName)) return appendStaticSymbolPtrLookup(sb, st)
        val cType = cHeaderTypeForBridge(st.bridgeKind)
        val guard = collector.crateNativeSymbolGuard(st.cSymbolName)
        if (guard != null) sb.append("#if $guard\n")
        sb.append("    $cType* km_sym_ptr = &${st.cSymbolName};\n")
        if (guard != null) sb.append("#else\n    $cType* km_sym_ptr = $nullLit;\n#endif\n")
        return cType
    }

    protected fun appendStaticSymbolPtrLookup(sb: StringBuilder, st: ForeignStaticInteropSpec): String {
        val cType = cHeaderTypeForBridge(st.bridgeKind)
        appendDynamicSymbolLookup(
            sb = sb,
            ptrVarName = "km_sym_ptr",
            ptrTypeDecl = "$cType*",
            castTargetType = "$cType*",
            cSymbolName = st.cSymbolName,
            preferredWin32Dll = st.dllName,
        )
        return cType
    }

    protected fun appendDynamicSymbolLookup(
        sb: StringBuilder,
        ptrVarName: String,
        ptrTypeDecl: String,
        castTargetType: String,
        cSymbolName: String,
        preferredWin32Dll: String? = null,
        extraPosixFallback: ((StringBuilder) -> Unit)? = null,
        win32SymbolName: String = cSymbolName,
    ) {
        val symEsc = escapeCString(cSymbolName)
        val windowsDlls = defaultWindowsDllOrder
        fun winCast(expr: String): String =
            if (isCpp) {
                "reinterpret_cast<$castTargetType>(reinterpret_cast<void*>($expr))"
            } else {
                "($castTargetType)(void*)$expr"
            }
        fun dlsymCast(expr: String): String =
            if (isCpp) "reinterpret_cast<$castTargetType>($expr)" else "($castTargetType)$expr"

        fun winHandleVarForDll(dllName: String): String =
            when {
                dllName.startsWith("msvcrt", ignoreCase = true) -> "km_h_msvcrt"
                dllName.startsWith("ucrtbase", ignoreCase = true) -> "km_h_ucrt"
                else -> {
                    val stem = if (dllName.endsWith(".dll", ignoreCase = true)) dllName.dropLast(4) else dllName
                    "km_h_${sanitizeLinkLibraryHandleIdent(stem)}"
                }
            }

        fun appendWinDllLookupChain(dllNames: List<String>, index: Int, indent: String, winSymEsc: String, winSymRaw: String) {
            if (index >= dllNames.size) return
            val dllName = dllNames[index]
            val dllEsc = escapeCString(dllName)
            val handleVar = winHandleVarForDll(dllName)
            sb.append("${indent}HMODULE $handleVar = GetModuleHandleA(\"$dllEsc\");\n")
            sb.append("${indent}if ($handleVar == $nullLit) $handleVar = LoadLibraryA(\"$dllEsc\");\n")
            sb.append("${indent}if ($handleVar != $nullLit) $ptrVarName = ${winCast("GetProcAddress($handleVar, \"$winSymEsc\")")};\n")
            if (!winSymRaw.startsWith("_")) {
                sb.append("${indent}if ($ptrVarName == $nullLit && $handleVar != $nullLit) $ptrVarName = ${winCast("GetProcAddress($handleVar, \"_$winSymEsc\")")};\n")
            }
            if (index + 1 < dllNames.size) {
                sb.append("${indent}if ($ptrVarName == $nullLit) {\n")
                appendWinDllLookupChain(dllNames, index + 1, "$indent    ", winSymEsc, winSymRaw)
                sb.append("$indent}\n")
            }
        }

        val winDllChain =
            buildList {
                if (preferredWin32Dll != null) add(preferredWin32Dll)
                add(windowsDlls.first)
                add(windowsDlls.second)
            }.distinctBy { it.lowercase() }

        val winSymEsc = escapeCString(win32SymbolName)
        sb.append("    static $ptrTypeDecl $ptrVarName = $nullLit;\n")
        sb.append("#ifdef _WIN32\n")
        sb.append("    if ($ptrVarName == $nullLit) {\n")
        appendWinDllLookupChain(winDllChain, 0, "        ", winSymEsc, win32SymbolName)
        sb.append("    }\n")
        sb.append("#else\n")
        sb.append("    if ($ptrVarName == $nullLit) {\n")
        sb.append("        $ptrVarName = ${dlsymCast("dlsym(RTLD_DEFAULT, \"$symEsc\")")};\n")
        extraPosixFallback?.invoke(sb)
        sb.append("    }\n")
        sb.append("#endif\n")
    }

    protected fun appendDynamicOrWin32DllDispatch(
        sb: StringBuilder,
        fn: ForeignFnInteropSpec,
        cRet: String,
        cParamTypes: String,
        callArgs: String,
        hasReturn: Boolean,
        unusedParams: List<InteropParamSpec> = fn.params,
        resultSink: String = "",
    ) {
        val symEsc = escapeCString(fn.cSymbolName)
        val failExpr = cFailureReturnExpr(fn, isCpp = isCpp)
        if (fn.dllName != null) {
            val procCast =
                if (isCpp) {
                    "reinterpret_cast<km_fn_t>(reinterpret_cast<void*>(GetProcAddress(km_h_mod, \"$symEsc\")))"
                } else {
                    "(km_fn_t)(void*)GetProcAddress(km_h_mod, \"$symEsc\")"
                }
            sb.append("#ifdef _WIN32\n")
            sb.append("    typedef $cRet (${if (fn.isVariadic) "" else "__stdcall "}*km_fn_t)($cParamTypes);\n")
            sb.append("    static km_fn_t km_fn_ptr = $nullLit;\n")
            sb.append("    if (km_fn_ptr == $nullLit) {\n")
            sb.append("        HMODULE km_h_mod = LoadLibraryA(\"${escapeCString(fn.dllName)}\");\n")
            sb.append("        if (km_h_mod != $nullLit) km_fn_ptr = $procCast;\n")
            sb.append("    }\n")
            appendDynamicFunctionCall(sb, fn, cRet, callArgs, hasReturn, failExpr, resultSink)
            sb.append("#else\n")
            for (p in unusedParams) {
                sb.append("    (void)${p.cName};\n")
            }
            if (fn.isVariadic) {
                sb.append("    (void)km_vac; (void)km_va0; (void)km_va1; (void)km_va2; (void)km_va3;\n")
            }
            sb.append("    errno = ENOSYS;\n")
            if (hasReturn) {
                sb.append(if (directReturnOnDispatch) "    return $failExpr;\n" else "    $cRet km_res = $failExpr;\n")
            }
            sb.append("#endif\n")
        } else {
            val isWin32ReadWrite32 =
                !fn.isVariadic &&
                    fn.cSymbolName in setOf("read", "write") &&
                    cRet == "int64_t" &&
                    fn.params.size == 3
            val win32LookupSym =
                if (fn.cSymbolName == "lseek" && cRet == "int64_t") "_lseeki64" else fn.cSymbolName
            if (isWin32ReadWrite32) {
                val firstTwoTypes = cParamTypes.split(',').take(2).joinToString(",")
                sb.append("#ifdef _WIN32\n")
                sb.append("    typedef int32_t (*km_fn_t)($firstTwoTypes, uint32_t);\n")
                sb.append("#else\n")
                sb.append("    typedef $cRet (*km_fn_t)($cParamTypes);\n")
                sb.append("#endif\n")
            } else if (fn.isSystemAbi && !fn.isVariadic) {
                sb.append("#ifdef _WIN32\n")
                sb.append("    typedef $cRet (__stdcall *km_fn_t)($cParamTypes);\n")
                sb.append("#else\n")
                sb.append("    typedef $cRet (*km_fn_t)($cParamTypes);\n")
                sb.append("#endif\n")
            } else {
                sb.append("    typedef $cRet (*km_fn_t)($cParamTypes);\n")
            }
            appendDynamicSymbolLookup(
                sb = sb,
                ptrVarName = "km_fn_ptr",
                ptrTypeDecl = "km_fn_t",
                castTargetType = "km_fn_t",
                cSymbolName = fn.cSymbolName,
                preferredWin32Dll = resolvePreferredWin32Dll(fn),
                extraPosixFallback = { appendPosixDynamicLookupFallbacks(it, fn, isCpp = isCpp) },
                win32SymbolName = win32LookupSym,
            )
            appendDynamicFunctionCall(sb, fn, cRet, callArgs, hasReturn, failExpr, resultSink, isWin32ReadWrite32)
        }
    }

    private fun appendVariadicSwitch(
        sb: StringBuilder,
        callArgs: String,
        stmtPrefix: String,
        stmtSuffix: String,
    ) {
        fun castIntPtr(va: String): String =
            if (isCpp) "static_cast<intptr_t>($va)" else "(intptr_t)$va"

        sb.append("        switch (km_vac) {\n")
        for (arity in 0..4) {
            val label = if (arity < 4) "case $arity" else "default"
            val vaArgs = (0 until arity).joinToString(", ") { castIntPtr("km_va$it") }
            val fullArgs = listOf(callArgs, vaArgs).filter(String::isNotEmpty).joinToString(", ")
            sb.append("            $label: ${stmtPrefix}km_fn_ptr($fullArgs);$stmtSuffix\n")
        }
        sb.append("        }\n")
    }

    private fun appendDynamicFunctionCall(
        sb: StringBuilder,
        fn: ForeignFnInteropSpec,
        cRet: String,
        callArgs: String,
        hasReturn: Boolean,
        failExpr: String,
        resultSink: String = "",
        isWin32ReadWrite32: Boolean = false,
    ) {
        fun win32ReadWriteCallExpr(): String {
            val parts = callArgs.split(',').map { it.trim() }
            return if (isCpp) {
                "static_cast<int64_t>(km_fn_ptr(${parts[0]}, ${parts[1]}, static_cast<uint32_t>(${parts[2]})))"
            } else {
                "(int64_t)km_fn_ptr(${parts[0]}, ${parts[1]}, (uint32_t)(${parts[2]}))"
            }
        }
        if (directReturnOnDispatch) {
            sb.append("    if (km_fn_ptr != $nullLit) {\n")
            if (fn.isVariadic) {
                appendVariadicSwitch(
                    sb = sb,
                    callArgs = callArgs,
                    stmtPrefix = if (hasReturn) "return " else resultSink,
                    stmtSuffix = if (hasReturn) "" else " break;",
                )
                if (!hasReturn) sb.append("        return;\n")
            } else if (hasReturn) {
                if (isWin32ReadWrite32) {
                    sb.append("#ifdef _WIN32\n")
                    sb.append("        return ${win32ReadWriteCallExpr()};\n")
                    sb.append("#else\n")
                    sb.append("        return km_fn_ptr($callArgs);\n")
                    sb.append("#endif\n")
                } else {
                    sb.append("        return km_fn_ptr($callArgs);\n")
                }
            } else {
                sb.append("        ${resultSink}km_fn_ptr($callArgs);\n        return;\n")
            }
            sb.append("    }\n")
            sb.append("    errno = ENOSYS;\n")
            if (hasReturn) sb.append("    return $failExpr;\n")
            return
        }

        if (!fn.isVariadic) {
            if (hasReturn) sb.append("    $cRet km_res;\n")
            sb.append("    if (km_fn_ptr != $nullLit) {\n")
            if (hasReturn && isWin32ReadWrite32) {
                sb.append("#ifdef _WIN32\n")
                sb.append("        km_res = ${win32ReadWriteCallExpr()};\n")
                sb.append("#else\n")
                sb.append("        km_res = km_fn_ptr($callArgs);\n")
                sb.append("#endif\n")
            } else {
                sb.append(if (hasReturn) "        km_res = km_fn_ptr($callArgs);\n" else "        ${resultSink}km_fn_ptr($callArgs);\n")
            }
            sb.append("    } else {\n")
            sb.append("        errno = ENOSYS;\n")
            if (hasReturn) sb.append("        km_res = $failExpr;\n")
            sb.append("    }\n")
            return
        }

        if (hasReturn) sb.append("    $cRet km_res = $failExpr;\n")
        sb.append("    if (km_fn_ptr != $nullLit) {\n")
        appendVariadicSwitch(
            sb = sb,
            callArgs = callArgs,
            stmtPrefix = if (hasReturn) "km_res = " else resultSink,
            stmtSuffix = " break;",
        )
        sb.append("    } else {\n")
        sb.append("        errno = ENOSYS;\n")
        sb.append("    }\n")
    }
}

internal fun renderNapiRegistrarHeader(): String =
    """
struct KmNapiRegistrarNode {
    void (*register_fn)(Napi::Env, Napi::Object);
    KmNapiRegistrarNode* next;
};
#if defined(__GNUC__) || defined(__clang__)
__attribute__((visibility("hidden")))
#endif
extern KmNapiRegistrarNode* km_napi_registrar_head;
    """.trimIndent()

internal fun renderNapiRegistrarFooter(registerFnName: String): String =
    """
static KmNapiRegistrarNode registrar_node = { &$registerFnName, nullptr };
struct KmNapiAutoRegister {
    KmNapiAutoRegister() {
        registrar_node.next = km_napi_registrar_head;
        km_napi_registrar_head = &registrar_node;
    }
};
static KmNapiAutoRegister auto_register_instance;

} // namespace

#ifdef KM_NAPI_STANDALONE_MODULE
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
#endif
    """.trimIndent()
