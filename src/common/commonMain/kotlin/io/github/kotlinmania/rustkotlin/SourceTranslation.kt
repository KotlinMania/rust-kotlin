package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Span
import io.github.kotlinmania.quote.ToTokens
import io.github.kotlinmania.rustkotlin.reused.starlark.ModuleScopeBuilder
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.ForeignItem
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.PointerMutability
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TraitItem
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.WherePredicate
import io.github.kotlinmania.syn.gen.Visit
import io.github.kotlinmania.syn.span

internal fun translateRustSourceToKotlin(
    recognized: RecognizedRust,
    headerContext: FileHeaderContext = FileHeaderContext(),
): String = translateRustSourceToKotlinArtifacts(recognized, headerContext).first

internal data class DetailedTranslationResult(
    val text: String,
    val companionFiles: List<CompanionInteropFile>,
    val diagnostics: List<String>,
)

internal fun translateRustSourceToKotlinArtifacts(
    recognized: RecognizedRust,
    headerContext: FileHeaderContext = FileHeaderContext(),
): Pair<String, List<CompanionInteropFile>> =
    translateRustSourceToKotlinDetailed(recognized, headerContext).let { it.text to it.companionFiles }

/** [file] in the form that its versions for all architectures are divided in, when it is written for each of them. */
internal fun preparedForEmission(file: File): File =
    TranslationSession.partialEmission
        ?.items
        ?.prepare(file) ?: file

internal fun translateRustSourceToKotlinDetailed(
    recognized: RecognizedRust,
    headerContext: FileHeaderContext = FileHeaderContext(),
): DetailedTranslationResult =
    TranslationSessionGuard.withHeaderContext(headerContext) { allowStdlibDestructors ->
        if (isDocOnlyCfgAttribute(recognized.file.attrs)) {
            return@withHeaderContext DetailedTranslationResult("", emptyList(), emptyList())
        }
        validateSupportedRustSemantics(recognized.file, allowStdlibDestructors = allowStdlibDestructors)
        val trivia = SourceTrivia.collect(recognized.source, recognized.tokens)
        val macroExpansion = expandFileMacroRules(recognized.file, headerContext)
        val flattenedFile = flattenPrivateDefinitionInlineMods(preparedForEmission(macroExpansion.file))
        if (headerContext.isDocExample) {
            TranslationSession.sourceLayoutFile = flattenedFile
        } else if (TranslationSession.sourceLayoutFile == null) {
            TranslationSession.sourceLayoutFile = flattenedFile
        }
        val emitter =
            KotlinJ2KEmitter(
                source = recognized.source,
                originalFile = recognized.file,
                file = selectParentItemsExcludingSplitInlineMods(flattenedFile, headerContext),
                trivia = trivia,
                macroDefs = macroExpansion.definitions,
                macroWrapperSpansByTargetOffset = macroExpansion.macroWrapperSpansByTargetOffset,
                headerContext = headerContext,
            )
        val parentText = emitter.emitFile()
        val splitModCompanions =
            emitSplitInlineModCompanions(
                expandedFile =
                    TranslationSession.partialEmission?.let { emission ->
                        flattenedFile.copy(items = flattenedFile.items.filter { it !is Item.Mod || emission.mentions(it) })
                    } ?: flattenedFile,
                source = recognized.source,
                trivia = trivia,
                macroDefs = macroExpansion.definitions,
                macroWrapperSpansByTargetOffset = macroExpansion.macroWrapperSpansByTargetOffset,
                headerContext = headerContext,
            )
        val srcLabel = headerContext.sourceFilePath ?: "<input>"
        val diagnostics =
            emitter.unavailableExternalCrates.map { crateName ->
                "WARN [$srcLabel]: unavailable external Rust crate '$crateName' (no Kotlin port or crate.$crateName mapping configured)"
            }
        DetailedTranslationResult(
            text = parentText,
            companionFiles = emitter.emitCompanionFiles() + splitModCompanions,
            diagnostics = diagnostics,
        )
    }

private val UNSIGNED_ARRAY_IDENTS: Set<String>
    get() = activeRules().words("unsignedArrayIdents")

internal class IndexedFnEntry(
    val order: Int,
    val cleanDecl: String,
    val ktDecl: String,
    val isForeign: Boolean,
    val typedParams: List<FnArg.Typed>,
    val sig: Signature? = null,
)

internal class EmitterFnLookupIndex(
    val sharedModFile: File?,
    val entriesByKey: Map<String, List<IndexedFnEntry>>,
    val nonForeignByKtName: Map<String, List<IndexedFnEntry>>,
)

internal class KotlinJ2KEmitter(
    internal val source: String,
    internal val originalFile: File,
    internal val file: File,
    internal val trivia: SourceTrivia,
    internal val macroDefs: Map<String, MacroRulesDef>,
    internal val macroWrapperSpansByTargetOffset: Map<Int, List<Span>>,
    internal val headerContext: FileHeaderContext,
    internal val sharedFfiCollector: FfiInteropCollector? = null,
    internal val sharedDeclaredTypeNames: MutableSet<String>? = null,
    internal val sharedSamNamesByShape: MutableMap<String, String>? = null,
    internal val sharedSamDefaultsByName: MutableMap<String, String>? = null,
    internal val sharedSamFnPtrByName: MutableMap<String, SynType.FnPtr>? = null,
    internal val itemEmitterRegistry: RustItemEmitterRegistry = RustItemEmitterRegistry.Default,
    internal val outerScopeInspector: CrateSymbolInspector? = null,
    internal val allowScopeObjectHoisting: Boolean = true,
    internal val cfgModuleEmission: CfgModuleEmission? = null,
) {
    /** The types that rustc infers in this file. */
    internal val expressionTypes: ExpressionTypes? by lazy(LazyThreadSafetyMode.NONE) { TranslationSession.crateInference.typesOf(file) }

    /** Whether the file writes `Result<T, E>` for the type that every Rust file knows, so that another `Result` needs its package. */
    internal val namesStandardResult: Boolean by lazy(LazyThreadSafetyMode.NONE) {
        var found = false
        object : Visit() {
            override fun visitTypePath(t: SynType.Path) {
                val segment = t.path.singleSegment()?.takeIf { t.qself == null && it.cleanIdent() == "Result" }
                if ((segment?.arguments as? PathArguments.AngleBracketed)?.args?.size == 2) found = true
                super.visitTypePath(t)
            }
        }.visitFile(file)
        found
    }

    internal val inspector =
        CrateSymbolInspector(headerContext.selfCrateAliases).also { sym ->
            sym.declaredTypeNames.addAll(headerContext.moduleDeclaredTypeNames)
            if (sharedDeclaredTypeNames != null) {
                sym.declaredTypeNames.addAll(sharedDeclaredTypeNames)
            }
            val sharedModFile = TranslationSession.sharedModuleFile
            if (sharedModFile != null) {
                val sharedInsp = CrateSymbolInspector(headerContext.selfCrateAliases).also { it.visitFile(sharedModFile) }
                sym.mergeSharedModuleSymbols(sharedInsp)
            }
            if (outerScopeInspector != null) {
                sym.mergeSharedModuleSymbols(outerScopeInspector)
            }
            sym.visitFile(file)
            sym.selfParameterizedTraits.addAll(headerContext.crateSelfParameterizedTraits)
            closeTraitSupertraitMetadata(
                selfParameterizedTraits = sym.selfParameterizedTraits,
                traitSupertraits = sym.traitSupertraits,
                traitSupertraitBindings = sym.traitSupertraitBindings,
                traitDefaultlessAssocTypes = sym.traitDefaultlessAssocTypes,
                fallbackDefaultlessAssocTypes = headerContext.crateTraitDefaultlessAssocTypes,
                skipImplicitSupertrait = { superKt ->
                    superKt in RUST_STD_IMPLICIT_SUPERTRAITS &&
                        superKt !in sym.declaredTraitsByName &&
                        superKt !in headerContext.crateTraitDefaultlessAssocTypes &&
                        superKt !in headerContext.crateSelfParameterizedTraits
                },
            )
            sym.closeFfiReferencedTypeAliases()
            if (sharedModFile != null && sym.allUseItems.size > 1) {
                val deduped =
                    sym.allUseItems.distinctBy { useItem ->
                        val start = useItem.span().startOffset()
                        if (start > 0) "off:$start" else "tok:${useItem.toTokenStream()}"
                    }
                sym.allUseItems.clear()
                sym.allUseItems.addAll(deduped)
            }
            for ((rawConst, ktConst) in sym.declaredConstNames.map { it.key to it.value }) {
                if (ktConst in sym.declaredTypeNames) {
                    val disamb = KotlinNamingPolicy.Default.toConstIdentifier("${rawConst}_CONST")
                    sym.declaredConstNames[rawConst] = disamb
                    sym.declaredConstTypes[ktConst]?.let { cTy -> sym.declaredConstTypes[disamb] = cTy }
                }
            }
        }
    internal val ffiCollector =
        sharedFfiCollector
            ?: FfiInteropCollector(
                source = source,
                headerContext = headerContext,
                resolveNumericKind = { ktType -> resolveNumericKind(ktType) },
                resolveTypeAliasTarget = { ktType ->
                    val simple = ktType.substringAfterLast('.').removeSuffix("?")
                    inspector.typeAliasTargets[ktType]
                        ?: inspector.typeAliasTargets[simple]
                        ?: inspector.typeAliasTargets[rustTypeIdentToKotlin(simple)]
                },
                resolveParamEnumSpec = { ktType -> resolveSameFileEnumParamSpec(ktType) },
                resolveImportedSymbolPkg = { simple ->
                    importedSimpleNameToPkg[simple]
                        ?: scopeBuilder
                            .resolveModuleBinding(simple)
                            ?.takeIf { !it.isModuleImport }
                            ?.importedPath
                            ?.substringBeforeLast('.', missingDelimiterValue = "")
                            ?.takeIf { it.isNotEmpty() }
                },
            )
    internal val scopeBuilder = ModuleScopeBuilder()
    internal val topLevelSignatureCounts = linkedMapOf<String, Int>()
    internal val emittedTriviaStartBytes = hashSetOf<Int>()
    internal val pendingHoistedScopeObjects = mutableListOf<String>()
    internal val synthesizedSamDeclarations = linkedMapOf<String, String>()
    internal val synthesizedSamNamesByShape = sharedSamNamesByShape ?: linkedMapOf<String, String>()
    internal val synthesizedSamDefaultsByName = sharedSamDefaultsByName ?: linkedMapOf<String, String>()
    internal val synthesizedSamFnPtrByName = sharedSamFnPtrByName ?: linkedMapOf<String, SynType.FnPtr>()
    internal val importedSimpleNameToPkg = linkedMapOf<String, String>()
    internal val extraTypePathImports = linkedSetOf<String>()
    internal val overloadableExtensionImports = linkedSetOf<String>()
    internal val calledReturnDispatchedReceivers = linkedMapOf<String, MutableSet<String>>()
    internal var activeIgnoredForLoopDepth: Int = 0

    /** The imports of operators, whose names no expression has: `<` is the extension `compareTo`. */
    internal val operatorImports = linkedSetOf<String>()
    internal val runtimeDeficitReports = linkedSetOf<String>()
    internal val hoistedLocalUseImports = mutableListOf<String>()
    internal val samePackageUseRenames = linkedMapOf<String, String>()
    internal val builtinShadowedEnumVariantOwners = linkedMapOf<String, String>()
    internal val usedExperimentalBitwiseOps = linkedSetOf<String>()
    internal val unavailableExternalCrates = linkedSetOf<String>()
    internal var currentDirectStmtExpr: Expr? = null
    internal val standaloneTraitImplKeys = linkedSetOf<Pair<String, String>>()
    internal val witnessedSuppressedTraitNames = linkedSetOf<String>()
    internal var callArgumentNestingDepth: Int = 0
    internal var activeLocalBlockItems: List<Item> = emptyList()
    internal var activeEnclosingEnumVariantNames: Set<String> = emptySet()
    internal var inTopLevelExtensionImpl: Boolean = false
    internal var activeLocalForeignFnRenames: Map<String, String> = emptyMap()
    internal var renamedTypeParamIdentifiers: Map<String, String> = emptyMap()
    internal var currentImplAssocTypes: Map<String, SynType> = emptyMap()
    internal val activeQSelfAssocResolutions: MutableSet<Pair<String, String>> = hashSetOf()
    internal var currentTraitAssocParamNames: Set<String> = emptySet()
    internal var currentAssocParamNameByOwner: Map<Pair<String, String>, String> = emptyMap()
    internal var currentTypeParamWitnessCalls: Map<Pair<String, String>, String> = emptyMap()
    internal val activeWitnessInspectionKeys: MutableSet<String> = mutableSetOf()
    internal val calleeWitnessCache: MutableMap<String, List<TypeParamWitnessSpec>> = mutableMapOf()
    internal val inFlightWitnessMemo: MutableMap<String, List<TypeParamWitnessSpec>> = mutableMapOf()
    internal val activeWitnessInspectionDepth: MutableMap<String, Int> = mutableMapOf()
    internal var witnessInspectionMinBackEdgeDepth: Int = Int.MAX_VALUE
    internal var currentAttachedImplTraitPath: Path? = null
    internal var currentAttachedImplSelfSynType: SynType? = null
    internal var currentAttachedImplIsRefSelf: Boolean = false
    internal var currentStandaloneImplItem: Item.Impl? = null
    internal var currentStandaloneImplTraitPath: Path? = null
    internal var currentStandaloneImplSelfSynType: SynType? = null
    internal var currentStandaloneImplEmittedFnName: String? = null
    internal var currentStandaloneImplReceiverlessFnTargets: Map<String, String> = emptyMap()
    internal var currentBoundedTypeName: String? = null
    internal var substitutedTypeParamTypes: Map<String, String> = emptyMap()
    internal var currentIntoSubstitutedTypeParams: Set<String> = emptySet()
    internal var currentIntoSubstitutedParams: Set<String> = emptySet()
    internal var activeGuardBindingSubstitutions: Map<String, String> = emptyMap()
    internal var activeBlockEnumGlobOwners: List<String> = emptyList()
    internal var activeTypeParamNames: Set<String> = emptySet()
    internal var currentSamNameHint: String? = null
    internal var currentEnclosingFunctionName: String? = null
    internal var currentEnclosingReturnRenderedType: String? = null
    internal var outerEnclosingReturnRenderedType: String? = null
    internal var currentDirectTailReturnExpr: Expr? = null
    internal var currentEnclosingReturnSynType: SynType? = null
    internal var currentExpectedParseTargetType: String? = null
    internal var currentMutableListLocals: Set<String> = emptySet()
    internal var currentVecLocals: Set<String> = emptySet()

    /** The local that stands for the array of a newtype in native memory, while a statement writes to parts of it. */
    internal var currentHeldArrays: Map<String, String> = emptyMap()
    internal var currentDequeLocals: Set<String> = emptySet()
    internal var currentIterableLocals: Set<String> = emptySet()
    internal var currentTypedLocals: Map<String, String> = emptyMap()
    internal var currentScrutineeSynTypes: Map<String, SynType> = emptyMap()
    internal var currentRefTypedLocals: Set<String> = emptySet()
    internal var currentDefaultPrimitiveLitLocals: Set<String> = emptySet()
    internal var currentBlockStaticConstTypedLocals: Map<String, String> = emptyMap()
    internal var currentLocalClosureParamSynTypes: Map<String, List<SynType?>> = emptyMap()
    internal var currentClosureInferredParamTypes: Map<Int, String> = emptyMap()
    internal var currentClosureExpectedParamTypes: Map<Int, String> = emptyMap()
    internal var currentClosureExpectedReturnType: String? = null
    internal var currentSourceParameterTypes: Map<String, SynType> = emptyMap()
    internal var currentBorrowedPlaceLocals: Set<String> = emptySet()
    internal var currentAddressableLocals: Map<String, String> = emptyMap()
    internal var currentArrayPointerLocals: Map<String, ArrayPointee> = emptyMap()

    /** Whether the file needs [renderReadBackByValue]. */
    internal var readsBackByValue: Boolean = false
    internal var currentCopiedRead: CopiedRead? = null
    internal var currentStackMutRefLocals: Map<String, String> = emptyMap()
    internal var currentSlicePointerAliases: Map<String, SlicePointerAlias> = emptyMap()
    internal var currentMutListIterLocals: Set<String> = emptySet()
    internal var currentMutIterElemToIter: Map<String, String> = emptyMap()
    internal var currentBoxedResultLocals: Set<String> = emptySet()
    internal var currentBlockUsesStackFrame: Boolean = false
    internal var currentBlockStackFrameVar: String = "stackFrame"
    internal var activeBlockStackFrameVars: Set<String> = emptySet()
    internal var activeCallStackFrameVars: Set<String> = emptySet()

    internal fun allocateBlockStackFrameVarName(): String =
        nextAvailableStackFrameName("stackFrame", activeBlockStackFrameVars)

    internal fun allocateCallStackFrameVarName(): String =
        nextAvailableStackFrameName("callFrame", activeCallStackFrameVars)

    private fun nextAvailableStackFrameName(prefix: String, active: Set<String>): String {
        if (prefix !in active) return prefix
        var idx = 1
        while ("$prefix$idx" in active) {
            idx++
        }
        return "$prefix$idx"
    }
    internal var currentAddressableArrayElementTypes: Map<String, SynType> = emptyMap()
    internal var currentWitnessedTraitBounds: Map<String, Set<String>> = emptyMap()
    internal var currentTypeParamTraitBounds: Map<String, Set<String>> = emptyMap()
    internal var currentTypeParamAssocBindings: Map<String, Map<String, SynType>> = emptyMap()
    internal var currentTypeParamBoundTraitPaths: Map<String, List<Path>> = emptyMap()
    internal var currentEnclosingTraitDecl: Item.Trait? = null
    internal var currentTraitMethodExtraSelfBounds: List<Pair<String, String>> = emptyList()
    internal var currentTraitMethodExtraAssocBounds: Map<String, List<Pair<String, String>>> = emptyMap()
    internal var currentStructOverrideMethodNames: Set<String> = emptySet()
    internal var currentStructOverrideMethodArities: Set<Pair<String, Int>> = emptySet()
    internal var currentAttachedStructSuperTraitBaseNames: Set<String> = emptySet()
    internal var currentStructAbstractConstSpecs: Map<String, String> = emptyMap()
    internal var currentStructAbstractReceiverlessFnNames: Set<String> = emptySet()
    internal var currentAttachedImplIsObjectOwner: Boolean = false
    internal var currentAttachedImplIsFinalClass: Boolean = false
    internal var inTraitDefaultMethodBody: Boolean = false
    internal var currentTraitSelfTypeParam: String? = null
    internal var currentTraitDefaultMethodNeedsUncheckedCastSuppress: Boolean = false
    internal var currentTraitMethodRawNames: Set<String> = emptySet()
    internal var currentModPathPrefix: List<String> = emptyList()
    internal var currentHasherStateParam: String? = null
    internal var currentNullableLocals: Set<String> = emptySet()
    internal var currentSmartCastNonNullLocals: Set<String> = emptySet()
    internal var currentExpectedNumericKind: NumericKind? = null
    internal var currentFunctionParamNumericKinds: Map<String, List<NumericKind?>> = emptyMap()
    internal var currentFunctionParamPointerKinds: Map<String, List<String>> = emptyMap()
    internal var currentClosureLabel: String? = null
    internal var currentLoopBreakLabel: String? = null
    internal var currentLabeledLoopValueBreakLabels: Map<String, String> = emptyMap()
    internal var currentLabeledLoopBreakLabels: Map<String, String> = emptyMap()
    internal var currentClosureTupleElemType: String? = null
    internal var currentClosureSingleParamType: String? = null
    internal var closureLabelCounter: Int = 0
    internal var inExternAbiSignature: Boolean = false
    internal var inExternParamType: Boolean = false
    internal val aliasedUnderlyingSelfCalls: MutableMap<String, String> = linkedMapOf()
    internal var currentReceiverIsSharedBorrow: Boolean = false
    internal var currentReceiverIsMutBorrow: Boolean = false
    internal var usesRustChar: Boolean = false
    internal var memberResolvedCloneCallCount: Int = 0
    internal var memberResolvedLenCallCount: Int = 0
    internal val memberResolvedCoreExtCounts: MutableMap<String, Int> = hashMapOf()
    internal val observedCoreExtTargetPkgs: MutableMap<String, MutableSet<String>> = hashMapOf()
    internal val observedCoreExtCallCounts: MutableMap<String, Int> = hashMapOf()
    internal val unclassifiedCoreExtCalls: MutableSet<String> = hashSetOf()

    internal fun recordMemberResolvedCoreExt(method: String) {
        memberResolvedCoreExtCounts[method] = (memberResolvedCoreExtCounts[method] ?: 0) + 1
    }

    internal fun recordCoreExtTargetPkg(
        method: String,
        pkg: String,
    ) {
        observedCoreExtTargetPkgs.getOrPut(method) { hashSetOf() }.add(pkg)
        observedCoreExtCallCounts[method] = (observedCoreExtCallCounts[method] ?: 0) + 1
    }

    internal fun recordUnclassifiedCoreExt(method: String) {
        unclassifiedCoreExtCalls += method
    }
    internal val memberResolvedConversionCalls: MutableMap<String, MutableSet<String>> = hashMapOf()
    internal val extensionResolvedConversionMethods: MutableSet<String> = hashSetOf()
    internal var inWrappingMethodChain: Boolean = false
    internal var inInlineComparatorClosure: Boolean = false
    internal var usesSourceOption: Boolean = false
    internal var usesSourceResult: Boolean = false
    internal var usesSourceResultResidual: Boolean = false
    internal var currentEnclosingReturnsFmtResult: Boolean = false
    internal var currentTailExpectsUnitResultOk: Boolean = false
    internal var inLocalInitializerPosition: Boolean = false
    internal var suppressTraitAssocPlaceholders: Boolean = false
    internal var allowStarSelfProjection: Boolean = true
    internal var inSignatureInspectionDefScope: Boolean = false
    internal var inConstItemInit: Boolean = false
    internal var activeConstParamNames: Set<String> = emptySet()

    /** The array type each `try_into()` of a slice makes, where that has been found. */
    internal val sliceConversionTargets: SliceConversionTargets = SliceConversionTargets()

    internal val rustPreludePath by lazy(LazyThreadSafetyMode.NONE) {
        originalFile.rustPreludePath(headerContext.crateRustPreludePath)
    }

    internal fun effectiveStructKotlinName(baseKtName: String): String {
        if (baseKtName != "String") return baseKtName
        val ownedString = headerContext.ownedRustStringPath()
        return if (headerContext.packageName == ownedString.substringBeforeLast('.')) ownedString.substringAfterLast('.') else baseKtName
    }
    internal val computedStructLayoutCache: MutableMap<String, ComputedStructLayout?> = linkedMapOf()

    /**
     * Set while the layout of a struct declared in another file of the crate is worked out: the scope that
     * file's module names, and the structs it declares. A field's struct is then looked up among those, as
     * the declaring file looks it up among its own.
     */
    internal var declaringFileLayoutScope: DeclaringFileLayoutScope? = null
    internal val requiredTypeLayoutParamsCache: MutableMap<String, List<Pair<String, String>>> = linkedMapOf()
    internal val inferExprRenderedTypeCache: MutableMap<InferExprCacheKey, String?> = hashMapOf()
    internal val activeSourceAssocLookupKeys: MutableSet<String> = hashSetOf()
    internal var cachedFnLookupIndex: EmitterFnLookupIndex? = null
    internal var cachedMethodLookupIndex: EmitterMethodLookupIndex? = null
    internal var buildingMethodLookupIndex: Boolean = false
    internal val verifiedCrateSubmoduleSymbolCache: MutableMap<Pair<String, String>, Boolean> = hashMapOf()
    internal val activeCfgProfile: CfgTargetProfile
        get() = headerContext.cfgTargetProfile ?: TranslationSession.cfgTargetProfile

    internal fun isRuntimePointerWidthCfgAllowed(): Boolean =
        !headerContext.rawAbiMode &&
            !inConstItemInit &&
            activeCfgProfile.targetArch == null &&
            activeCfgProfile.targetOs == null &&
            activeCfgProfile.pointerWidth == 64

    internal fun emitCompanionFiles(): List<CompanionInteropFile> = ffiCollector.emitCompanionFiles()

    internal fun loweredDispatcherImports(): Set<Item.Use> =
        (cfgModuleEmission as? CfgModuleEmission.Actual)?.dispatcher?.loweredInlineReexportUses(file).orEmpty()

    internal fun renderKDocFromAttributes(attrs: List<Attribute>, indent: String): String =
        io.github.kotlinmania.rustkotlin.renderKDocFromAttributes(
            attrs = attrs,
            indent = indent,
            includeDocExampleAnnotations = headerContext.isDocExample,
        )

    private val ownerMatcher by lazy(LazyThreadSafetyMode.NONE) { BlanketImplAndOwnerMatcher(this) }
    internal val literalEmitter = RustLiteralKotlinEmitter(this)

    internal fun emitFile(): String {
        val (renderedItems, indexedTopLevelFnKeys, standaloneItems) = emitTopLevelBodyDeclarations(emitTestSuite = true)
        cfgModuleEmission?.let {
            renderedItems.addAll(
                0,
                renderCfgModuleTypes(it) +
                    renderCfgModuleConstants(it) +
                    renderCfgModuleFunctions(it) +
                    renderCfgModuleExtensionMethods(it),
            )
        }

        val activeCoreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val srcPathNorm = headerContext.portLintSourcePath?.replace('\\', '/')
        if (headerContext.packageName?.startsWith("$activeCoreNs.ptr.") == true) {
            if (isRawPtrImplSource(srcPathNorm, standaloneItems, "const_ptr.rs", isMut = false) &&
                "ConstPtr" !in inspector.declaredTypeNames
            ) {
                CoreIntrinsicLowering.registerCoreImport(this, "$activeCoreNs.ptr.ConstPtr")
            }
            if (isRawPtrImplSource(srcPathNorm, standaloneItems, "mut_ptr.rs", isMut = true) &&
                "MutPtr" !in inspector.declaredTypeNames
            ) {
                CoreIntrinsicLowering.registerCoreImport(this, "$activeCoreNs.ptr.MutPtr")
            }
        }

        renderedItems.addAll(ffiCollector.renderInlineExpectDeclarations())

        val preMacroBodyEmpty =
            synthesizedSamDeclarations.isEmpty() &&
                renderedItems.isEmpty() &&
                ffiCollector.emitCompanionFiles().isEmpty()
        val standaloneMacros =
            if (headerContext.isDocExample) {
                StandaloneMacroEmission(emptyList(), emptySet())
            } else {
                val existingNames =
                    buildSet {
                        addAll(inspector.declaredTypeNames)
                        addAll(inspector.declaredConstNames.values)
                        addAll(indexedTopLevelFnKeys)
                    }
                emitStandaloneMacroApproximations(
                    originalFile = originalFile,
                    existingBodyItemsEmpty = preMacroBodyEmpty && !headerContext.isModuleRootSource,
                    includeDocExampleAnnotations = headerContext.isDocExample,
                    declaredNames = existingNames,
                    rawAbiMode = headerContext.rawAbiMode,
                )
            }
        renderedItems.addAll(standaloneMacros.declarations)
        sharedDeclaredTypeNames?.addAll(inspector.declaredTypeNames)

        val emptiedPhantomFns =
            if (TranslationSession.collectBatchPhantomFnStats) TranslationSession.batchEmptiedPhantomFnNames else null
        val stillGenericPhantomFns =
            if (TranslationSession.collectBatchPhantomFnStats) TranslationSession.batchStillGenericPhantomFnNames else null
        fun stripItem(decl: String): String =
            PhantomRawPointerTypeStripper.stripWithStats(decl, emptiedPhantomFns, stillGenericPhantomFns)
        val allBodyItems =
            buildList {
                for (samDecl in synthesizedSamDeclarations.values) {
                    add(stripItem(samDecl))
                }
                for (itemDecl in renderedItems) {
                    add(stripItem(itemDecl))
                }
                for (scopeDecl in pendingHoistedScopeObjects) {
                    add(stripItem(scopeDecl))
                }
            }
        if (allBodyItems.isEmpty() &&
            ffiCollector.emitCompanionFiles().isEmpty() &&
            !headerContext.isDocExample &&
            !headerContext.isModuleRootSource &&
            !headerContext.isBatchCrateOutput
        ) {
            val unemittedItems = describeUnemittedSubstantiveItems(originalFile = originalFile, expandedFile = file)
            if (unemittedItems.isNotEmpty()) {
                throw IllegalArgumentException(
                    "Unsupported macro-only Rust source: macro invocations (${unemittedItems.joinToString(", ")}) " +
                        "have no standalone Kotlin item translation",
                )
            }
        }

        val bodyTokens = KotlinCodeTokenIndex(allBodyItems.joinToString("\n\n"))
        val needsUnsignedArrayOptIn = UNSIGNED_ARRAY_IDENTS.any(bodyTokens::hasIdent)
        val importLines =
            KotlinFileImportSynthesizer(this).synthesizeImports(
                activeCoreNs = activeCoreNs,
                bodyTokens = bodyTokens,
                standaloneMacrosExtraImports = standaloneMacros.extraImports,
            )
        val fileDocLines =
            collectFileHeaderDocLines(
                emittedMacroNames = standaloneMacros.emittedMacroNames,
                hasBodyItems = allBodyItems.isNotEmpty(),
            )
        val renderedTrailing =
            if (!headerContext.isModuleRootSource && sharedDeclaredTypeNames == null && trivia.trailingComments.isNotEmpty()) {
                renderInlineComments(trivia.trailingComments, indent = "")
            } else {
                ""
            }
        return KotlinFileDocumentEmitter(headerContext)
            .emitPortLintHeaderIfPresent()
            .emitRuntimeDeficitReports(runtimeDeficitReports)
            .emitUnsignedOptInIfNeeded(needsUnsignedArrayOptIn)
            .emitPackageHeaderIfPresent()
            .emitImportBlock(importLines)
            .emitFileDocComments(fileDocLines)
            .emitBodyItemsAndTrailingComments(allBodyItems, renderedTrailing)
    }

    internal fun emitHoistedFunctionScopeObject(
        scopeName: String,
        hoistedItems: List<Item>,
        runFn: Item.Fn,
    ) {
        val outerUses = file.items.filterIsInstance<Item.Use>().filterNot(::itemHasDocOnlyCfg)
        val scopeFile =
            File(
                shebang = null,
                attrs = emptyList(),
                items = outerUses + hoistedItems + runFn,
            )
        val child =
            KotlinJ2KEmitter(
                source = source,
                originalFile = scopeFile,
                file = scopeFile,
                trivia = trivia,
                macroDefs = macroDefs,
                macroWrapperSpansByTargetOffset = emptyMap(),
                headerContext =
                    headerContext.copy(
                        isDocExample = false,
                        isModuleRootSource = false,
                        testClassName = null,
                    ),
                sharedFfiCollector = ffiCollector,
                sharedDeclaredTypeNames = null,
                sharedSamNamesByShape = null,
                sharedSamDefaultsByName = null,
                sharedSamFnPtrByName = null,
                itemEmitterRegistry = itemEmitterRegistry,
                outerScopeInspector = inspector,
                allowScopeObjectHoisting = false,
            )
        child.importedSimpleNameToPkg.putAll(importedSimpleNameToPkg)
        child.samePackageUseRenames.putAll(samePackageUseRenames)
        child.builtinShadowedEnumVariantOwners.putAll(builtinShadowedEnumVariantOwners)
        val hoistedEnumGlobOwners =
            hoistedItems
                .filterIsInstance<Item.Use>()
                .flatMap { useItem ->
                    val leaves = mutableListOf<UseLeaf>()
                    collectUseLeaves(useItem.tree, emptyList(), leaves)
                    leaves.mapNotNull { leaf ->
                        val segs = leaf.segments
                        if (segs.size >= 2 && segs.last() == "*") {
                            val rawOwner = segs[segs.lastIndex - 1].removePrefix("r#")
                            if (rawOwner.firstOrNull()?.isUpperCase() == true) rustTypeIdentToKotlin(rawOwner) else null
                        } else {
                            null
                        }
                    }
                }
        if (hoistedEnumGlobOwners.isNotEmpty()) {
            child.activeBlockEnumGlobOwners = child.activeBlockEnumGlobOwners + hoistedEnumGlobOwners
        }
        val (memberDecls, _, _) = child.emitTopLevelBodyDeclarations(emitTestSuite = false)
        extraTypePathImports.addAll(child.extraTypePathImports)
        operatorImports.addAll(child.operatorImports)
        hoistedLocalUseImports.addAll(child.hoistedLocalUseImports)
        memberResolvedCloneCallCount += child.memberResolvedCloneCallCount
        memberResolvedLenCallCount += child.memberResolvedLenCallCount
        for ((k, v) in child.memberResolvedCoreExtCounts) {
            memberResolvedCoreExtCounts[k] = (memberResolvedCoreExtCounts[k] ?: 0) + v
        }
        for ((k, pkgs) in child.observedCoreExtTargetPkgs) {
            observedCoreExtTargetPkgs.getOrPut(k) { hashSetOf() }.addAll(pkgs)
        }
        for ((k, v) in child.observedCoreExtCallCounts) {
            observedCoreExtCallCounts[k] = (observedCoreExtCallCounts[k] ?: 0) + v
        }
        unclassifiedCoreExtCalls.addAll(child.unclassifiedCoreExtCalls)
        for ((k, v) in child.importedSimpleNameToPkg) {
            if (k !in importedSimpleNameToPkg) importedSimpleNameToPkg[k] = v
        }
        for ((k, v) in child.samePackageUseRenames) {
            if (k !in samePackageUseRenames) samePackageUseRenames[k] = v
        }
        usedExperimentalBitwiseOps.addAll(child.usedExperimentalBitwiseOps)
        usesRustChar = usesRustChar || child.usesRustChar
        usesSourceOption = usesSourceOption || child.usesSourceOption
        usesSourceResult = usesSourceResult || child.usesSourceResult
        usesSourceResultResidual = usesSourceResultResidual || child.usesSourceResultResidual
        val scopedMemberDecls = child.synthesizedSamDeclarations.values.toList() + memberDecls
        if (scopedMemberDecls.isNotEmpty()) {
            val indentedBody =
                scopedMemberDecls
                    .joinToString("\n\n")
                    .lines()
                    .joinToString("\n") { line -> if (line.isBlank()) "" else "    $line" }
            pendingHoistedScopeObjects += "private object $scopeName {\n$indentedBody\n}"
        }
    }

    private fun emitTopLevelBodyDeclarations(emitTestSuite: Boolean): Triple<MutableList<String>, Set<String>, List<Item>> {
        closeEnumVariantTypeParamArities()

        // Partition impl blocks into those belonging to a local type declared in this file
        // vs standalone/external impl blocks, and hoist all `use` imports to the top.
        val localTypeImpls = linkedMapOf<String, MutableList<Item.Impl>>()
        val standaloneItems = mutableListOf<Item>()

        val sharedModFile = TranslationSession.sharedModuleFile
        if (sharedModFile != null) {
            for (sharedItem in sharedModFile.items) {
                if (!itemHasDocOnlyCfg(sharedItem) && sharedItem is Item.Use) {
                    registerUseItemInScope(sharedItem)
                }
            }
        }
        for (item in file.items) {
            if (itemHasDocOnlyCfg(item)) continue
            if (item is Item.Use) {
                if (sharedModFile == null || sharedModFile.items.none { it === item }) {
                    registerUseItemInScope(item)
                }
                continue
            }
            if (item is Item.Impl &&
                (item.isReturnDispatchedInstance() || (emitTestSuite && TranslationSession.partialEmission?.addsMethods(item) == true))
            ) {
                standaloneItems += item
                continue
            }
            if (item is Item.Impl) {
                val ownerType = extractAttachableDirectOwnerTypeName(item)
                if (ownerType != null && ownerType in inspector.attachableTypeNames) {
                    val ownerGenerics = inspector.attachableGenericsByName[ownerType]
                    val hasExtraImplTraitBounds =
                        item.traitPath == null &&
                            ownerGenerics != null &&
                            declaresExtraNonImplicitImplTraitBounds(item, ownerGenerics, ::isImplicitStdlibSupertraitPath)
                    val extraConstrainedInherentInstanceImpl =
                        hasExtraImplTraitBounds &&
                            item.items.all { it !is ImplItem.Fn || it.sig.hasSelfReceiver() }
                    if (!extraConstrainedInherentInstanceImpl) {
                        val (promotedFns, keptItems) =
                            if (item.traitPath == null && ownerGenerics != null) {
                                val ownerTpNames = collectGenericTypeParamNames(ownerGenerics).toSet()
                                item.items.partition { member ->
                                    member is ImplItem.Fn &&
                                        !implItemHasDocOnlyCfg(member) &&
                                        member.sig.hasSelfReceiver() &&
                                        (hasExtraImplTraitBounds || fnWhereClauseConstrainsOwnerTypeParams(member.sig, ownerTpNames))
                                }
                            } else {
                                emptyList<ImplItem>() to item.items.toList()
                            }
                        if (promotedFns.isEmpty()) {
                            localTypeImpls.getOrPut(ownerType) { mutableListOf() }.add(item)
                            continue
                        } else {
                            if (keptItems.isNotEmpty()) {
                                localTypeImpls.getOrPut(ownerType) { mutableListOf() }.add(item.copy(items = keptItems))
                            }
                            standaloneItems += item.copy(items = promotedFns)
                            continue
                        }
                    }
                }
            }
            standaloneItems += item
        }

        val attachedBlanketImpls = mutableListOf<Item.Impl>()
        for (item in standaloneItems) {
            if (item is Item.Impl && item.traitPath != null) {
                val matchedOwners = ownerMatcher.matchBlanketLocalIteratorImplOwners(item, localTypeImpls)
                if (matchedOwners.isNotEmpty()) {
                    for (owner in matchedOwners) {
                        localTypeImpls.getOrPut(owner) { mutableListOf() }.add(item)
                    }
                    attachedBlanketImpls += item
                }
            }
        }
        if (attachedBlanketImpls.isNotEmpty()) {
            standaloneItems.removeAll(attachedBlanketImpls.toSet())
        }
        for (item in standaloneItems) {
            if (item is Item.Impl) {
                val traitKt = item.traitPath?.path?.lastKotlinTypeName() ?: continue
                val selfDesc =
                    withGenericParamScope(item.generics) {
                        describeSynTypeForDisambiguation(item.selfType)
                    }
                if (traitKt.isNotEmpty() && selfDesc.isNotEmpty()) {
                    standaloneTraitImplKeys += (traitKt to selfDesc)
                }
            }
        }
        val sortedStandalone = topologicallySortConstItems(standaloneItems)
        if (sortedStandalone !== standaloneItems) {
            standaloneItems.clear()
            standaloneItems.addAll(sortedStandalone)
        }
        val indexedTopLevelFnKeys = FileFunctionNumericParamIndexer(this).indexAndApply(standaloneItems)

        val renderedItems = mutableListOf<String>()
        emitMissingAssocTypeAliases(renderedItems)

        val pendingTopLevelTestFns = mutableListOf<String>()
        val topLevelTestSignatures = linkedMapOf<String, Int>()
        for (item in standaloneItems) {
            val isTopLevelTestFn = emitTestSuite && item is Item.Fn && hasTestAttribute(item.attrs)
            val targetSignatures = if (isTopLevelTestFn) topLevelTestSignatures else topLevelSignatureCounts
            val write = { renderItem(item, indent = "", localTypeImpls = localTypeImpls, scopeSignatures = targetSignatures) }
            val rendered = TranslationSession.partialEmission?.takeIf { emitTestSuite }?.render(item, write) ?: write()
            if (rendered.isNotBlank()) {
                val trimmed = rendered.trimEnd()
                if (isTopLevelTestFn && trimmed.lines().any { it.trimStart() == "@kotlin.test.Test" || it.trimStart() == "// Rust #[ignore]: omitted from default test execution" }) {
                    pendingTopLevelTestFns += trimmed
                } else {
                    renderedItems += trimmed
                }
            }
        }
        if (pendingTopLevelTestFns.isNotEmpty()) {
            val suiteCandidate = headerContext.testClassName ?: "InlineTests"
            val suiteName = allocateTopLevelTestSuiteClassName(suiteCandidate, topLevelSignatureCounts)
            renderedItems +=
                KotlinDeclarationEmitter()
                    .emitSuiteClass(
                        visibility = "public",
                        className = suiteName,
                        memberDeclarations = pendingTopLevelTestFns,
                    ).render()
        }
        if (readsBackByValue) renderedItems += renderReadBackByValue()
        return Triple(renderedItems, indexedTopLevelFnKeys, standaloneItems)
    }

    private fun closeEnumVariantTypeParamArities() {
        val allEnumItems =
            sameFileNestedItems(TranslationSession.sharedModuleFile?.items.orEmpty() + file.items)
                .filterIsInstance<Item.Enum>()
        for (enumItem in allEnumItems) {
            val enumKt = rustTypeIdentToKotlin(enumItem.ident.toString())
            val explicitParams = enumItem.generics.kotlinTypeParamNames()
            val assocParams = sourceAssociatedParameters(enumItem.generics).map { it.associated }
            val fullParams = (explicitParams + assocParams).distinct()
            if (fullParams.size > explicitParams.size) {
                for (v in enumItem.variants.toList()) {
                    val vName = rustTypeIdentToKotlin(v.ident.toString())
                    inspector.enumTypeParamsByVariant["$enumKt.$vName"] = fullParams
                    val prevSimple = inspector.enumTypeParamsByVariant[vName]
                    if (prevSimple == null || prevSimple.size == explicitParams.size) {
                        inspector.enumTypeParamsByVariant[vName] = fullParams
                    }
                }
            }
        }
    }

    private fun emitMissingAssocTypeAliases(renderedItems: MutableList<String>) {
        val nestedAllItems = sameFileNestedItems(file.items)
        val implementedOrImportedTraitNames =
            buildSet {
                for (it in nestedAllItems) {
                    when (it) {
                        is Item.Trait -> add(rustTypeIdentToKotlin(it.ident.toString()))
                        is Item.Impl -> {
                            val traitKt = it.traitPath?.path?.lastKotlinTypeName()
                            if (traitKt != null) add(traitKt)
                        }
                        else -> {}
                    }
                }
                addAll(importedSimpleNameToPkg.keys)
            }
        for ((assocName, assocDecl) in inspector.associatedTypeDecls) {
            val bindingCount =
                nestedAllItems.filterIsInstance<Item.Impl>().sumOf { implementation ->
                    implementation.items.count { it is ImplItem.AssocType && it.ident.toString() == assocName }
                }
            if (bindingCount > 1) continue
            if (assocName !in inspector.declaredTypeNames &&
                assocName !in implementedOrImportedTraitNames &&
                assocName !in KOTLIN_STDLIB_SHADOWED_IMPORTS
            ) {
                val targetType =
                    renderTypeAliasRhs(
                        rawIdent = assocName,
                        ktName = assocName,
                        ty = assocDecl.ty,
                        hasTypeParams = assocDecl.generics.kotlinTypeParamNames().isNotEmpty(),
                    )
                if (targetType.isEmpty() || targetType == assocName) continue
                val candidateParams = assocDecl.generics.kotlinTypeParamNames().distinct()
                val strippedTarget = targetType.trim().removeSuffix("?")
                val projectsTypeParam =
                    '.' in strippedTarget &&
                        strippedTarget.substringBefore('.').trim().let { head ->
                            head in candidateParams || head in activeTypeParamNames
                        }
                if (strippedTarget in candidateParams || strippedTarget in activeTypeParamNames || projectsTypeParam) continue
                inspector.declaredTypeNames += assocName
                val targetIds = KotlinTokenWalker(targetType).collectFilteredIdentifiers()
                val usedParams = candidateParams.filter { it in targetIds }
                val typeParamSuffix = if (usedParams.isEmpty()) "" else "<${usedParams.joinToString(", ")}>"
                renderedItems +=
                    KotlinDeclarationEmitter()
                        .emitTypeAliasDeclaration(
                            visibilityPrefix = "public",
                            name = assocName,
                            typeParamsSuffix = typeParamSuffix,
                            rhsType = targetType,
                        ).render()
            }
        }
    }

    private fun isRawPtrImplSource(
        srcPathNorm: String?,
        standaloneItems: List<Item>,
        fileName: String,
        isMut: Boolean,
    ): Boolean =
        srcPathNorm?.endsWith("/$fileName") == true ||
            srcPathNorm == fileName ||
            (
                srcPathNorm == null &&
                    standaloneItems.any { item ->
                        item is Item.Impl &&
                            item.traitPath == null &&
                            (unwrapSynType(item.selfType) as? SynType.Ptr)?.let { ptr ->
                                (ptr.mutability is PointerMutability.Mut) == isMut
                            } == true
                    }
            )

    private fun collectFileHeaderDocLines(
        emittedMacroNames: Set<String>,
        hasBodyItems: Boolean,
    ): List<String> {
        val fileDocLines = mutableListOf<String>()
        fileDocLines.addAll(extractDocLinesFromAttributes(file.attrs))
        val rawInnerDocLines = mutableListOf<String>()
        for (innerDoc in trivia.fileInnerDocs) {
            val raw =
                when (innerDoc.style) {
                    TriviaStyle.InnerDocLine -> innerDoc.text.removePrefix("//!")
                    TriviaStyle.InnerDocBlock -> innerDoc.text.removePrefix("/*!").removeSuffix("*/")
                    else -> innerDoc.text
                }
            for (line in raw.split('\n')) {
                val trimmed = line.trimEnd('\r')
                rawInnerDocLines +=
                    if (innerDoc.style == TriviaStyle.InnerDocBlock) trimmed.trim().removePrefix("*") else trimmed
            }
        }
        for (sanitized in sanitizeDocLines(rawInnerDocLines)) {
            if (sanitized.isNotEmpty()) {
                fileDocLines += sanitized
            }
        }
        if (hasBodyItems) {
            for (origItem in originalFile.items) {
                if (origItem is Item.Macro && origItem.mac.path.isIdent("macro_rules") && !itemHasDocOnlyCfg(origItem)) {
                    val origMacroName = origItem.ident?.cleanIdent()
                    if (origMacroName != null && origMacroName in emittedMacroNames) continue
                    val macroDocs = extractDocLinesFromAttributes(origItem.attrs)
                    if (macroDocs.isNotEmpty()) {
                        if (fileDocLines.isNotEmpty()) fileDocLines += ""
                        fileDocLines.addAll(macroDocs)
                    }
                }
            }
        }
        return fileDocLines
    }

    internal fun extractDirectOwnerTypeName(
        selfTy: SynType,
        generics: Generics,
        scopeItems: List<Item> = file.items,
        allowOmittedTrailingDefaults: Boolean = false,
    ): String? = ownerMatcher.extractDirectOwnerTypeName(selfTy, generics, scopeItems, allowOmittedTrailingDefaults)

    internal fun extractAttachableDirectOwnerTypeName(
        impl: Item.Impl,
        scopeItems: List<Item> = file.items,
    ): String? = ownerMatcher.extractAttachableDirectOwnerTypeName(impl, scopeItems)

    internal fun renderLeadingTriviaForSpan(span: Span, indent: String): String {
        val startByte = span.startOffset()
        if (!emittedTriviaStartBytes.add(startByte)) return ""
        val comments = trivia.leadingBefore(span)
        return renderInlineComments(comments, indent)
    }

    internal fun renderLeadingTrivia(node: ToTokens, indent: String): String {
        val headerSpans = collectHeaderSourceSpans(node)
        if (headerSpans.isEmpty()) return ""
        val sb = StringBuilder()
        val firstOffset = headerSpans.first().startOffset()
        val wrapperSpans = macroWrapperSpansByTargetOffset[firstOffset].orEmpty()
        for (sp in wrapperSpans) {
            sb.append(renderLeadingTriviaForSpan(sp, indent))
        }
        for (sp in headerSpans) {
            sb.append(renderLeadingTriviaForSpan(sp, indent))
        }
        return sb.toString()
    }

    internal fun renderItem(
        item: Item,
        indent: String,
        localTypeImpls: Map<String, List<Item.Impl>>,
        isLocalItem: Boolean = false,
        scopeSignatures: MutableMap<String, Int> = topLevelSignatureCounts,
    ): String {
        if (itemHasDocOnlyCfg(item)) return ""
        return itemEmitterRegistry.emitItem(
            item = item,
            ctx =
                ItemEmissionContext(
                    emitter = this,
                    indent = indent,
                    localTypeImpls = localTypeImpls,
                    isLocalItem = isLocalItem,
                    scopeSignatures = scopeSignatures,
                ),
        )
    }
}

/**
 * Shared render context passed to [RustItemEmissionRule] instances by [RustItemEmitterRegistry].
 */
internal data class ItemEmissionContext(
    val emitter: KotlinJ2KEmitter,
    val indent: String,
    val localTypeImpls: Map<String, List<Item.Impl>>,
    val isLocalItem: Boolean,
    val scopeSignatures: MutableMap<String, Int>,
) {
    fun attachedImplsFor(rawIdent: String): List<Item.Impl> =
        localTypeImpls[rustTypeIdentToKotlin(rawIdent)].orEmpty()
}

/**
 * Extensible OOP rule contract for lowering top-level and local `syn.Item` AST nodes into Kotlin declarations.
 */
internal abstract class RustItemEmissionRule {
    abstract fun tryEmit(item: Item, ctx: ItemEmissionContext): String?
}

internal abstract class TypedRustItemEmissionRule<I : Item> : RustItemEmissionRule() {
    protected abstract fun castOrNull(item: Item): I?

    protected abstract fun emitTyped(item: I, ctx: ItemEmissionContext): String

    final override fun tryEmit(item: Item, ctx: ItemEmissionContext): String? =
        castOrNull(item)?.let { emitTyped(it, ctx) }
}

private object UseAndExternCrateSkipItemRule : RustItemEmissionRule() {
    override fun tryEmit(item: Item, ctx: ItemEmissionContext): String? =
        when (item) {
            is Item.Use, is Item.ExternCrate -> ""
            else -> null
        }
}

private object ConstItemEmissionRule : TypedRustItemEmissionRule<Item.Const>() {
    override fun castOrNull(item: Item): Item.Const? = item as? Item.Const

    override fun emitTyped(item: Item.Const, ctx: ItemEmissionContext): String =
        ctx.emitter.renderItemConst(item, ctx.indent, ctx.scopeSignatures, isLocalItem = ctx.isLocalItem)
}

private object StaticItemEmissionRule : TypedRustItemEmissionRule<Item.Static>() {
    override fun castOrNull(item: Item): Item.Static? = item as? Item.Static

    override fun emitTyped(item: Item.Static, ctx: ItemEmissionContext): String =
        ctx.emitter.renderItemStatic(item, ctx.indent, ctx.scopeSignatures, isLocalItem = ctx.isLocalItem)
}

private object TypeAliasItemEmissionRule : TypedRustItemEmissionRule<Item.ItemType>() {
    override fun castOrNull(item: Item): Item.ItemType? = item as? Item.ItemType

    override fun emitTyped(item: Item.ItemType, ctx: ItemEmissionContext): String =
        ctx.emitter.renderItemType(item, ctx.indent, ctx.scopeSignatures, isLocalItem = ctx.isLocalItem)
}

private object FnItemEmissionRule : TypedRustItemEmissionRule<Item.Fn>() {
    override fun castOrNull(item: Item): Item.Fn? = item as? Item.Fn

    override fun emitTyped(item: Item.Fn, ctx: ItemEmissionContext): String =
        ctx.emitter.renderItemFn(item, ctx.indent, ctx.scopeSignatures, isLocalItem = ctx.isLocalItem)
}

private object NominalTypeItemEmissionRule : RustItemEmissionRule() {
    override fun tryEmit(item: Item, ctx: ItemEmissionContext): String? =
        when (item) {
            is Item.Struct ->
                ctx.emitter.renderItemStruct(
                    item = item,
                    attachedImpls = ctx.attachedImplsFor(item.ident.toString()),
                    indent = ctx.indent,
                    scopeSignatures = ctx.scopeSignatures,
                    isLocalItem = ctx.isLocalItem,
                )
            is Item.Enum ->
                ctx.emitter.renderItemEnum(
                    item = item,
                    attachedImpls = ctx.attachedImplsFor(item.ident.toString()),
                    indent = ctx.indent,
                    scopeSignatures = ctx.scopeSignatures,
                    isLocalItem = ctx.isLocalItem,
                )
            is Item.Union ->
                ctx.emitter.renderItemUnion(
                    item = item,
                    attachedImpls = ctx.attachedImplsFor(item.ident.toString()),
                    indent = ctx.indent,
                    scopeSignatures = ctx.scopeSignatures,
                    isLocalItem = ctx.isLocalItem,
                )
            else -> null
        }
}

private object TraitAndTraitAliasItemEmissionRule : RustItemEmissionRule() {
    override fun tryEmit(item: Item, ctx: ItemEmissionContext): String? =
        when (item) {
            is Item.Trait -> ctx.emitter.renderItemTrait(item, ctx.indent, ctx.scopeSignatures, isLocalItem = ctx.isLocalItem)
            is Item.TraitAlias -> ctx.emitter.renderItemTraitAlias(item, ctx.indent, ctx.scopeSignatures, isLocalItem = ctx.isLocalItem)
            else -> null
        }
}

private object ImplAndModItemEmissionRule : RustItemEmissionRule() {
    override fun tryEmit(item: Item, ctx: ItemEmissionContext): String? =
        when (item) {
            is Item.Impl -> ctx.emitter.renderStandaloneItemImpl(item, ctx.indent, ctx.scopeSignatures, isLocalItem = ctx.isLocalItem)
            is Item.Mod -> ctx.emitter.renderItemMod(item, ctx.indent, ctx.scopeSignatures, ctx.isLocalItem, ctx.localTypeImpls)
            else -> null
        }
}

private object MacroForeignAndVerbatimItemEmissionRule : RustItemEmissionRule() {
    override fun tryEmit(item: Item, ctx: ItemEmissionContext): String? =
        when (item) {
            is Item.Macro -> ctx.emitter.renderItemMacro(item, ctx.indent, isLocalItem = ctx.isLocalItem)
            is Item.ForeignMod -> ctx.emitter.renderItemForeignMod(item, ctx.indent, isLocalItem = ctx.isLocalItem)
            is Item.Verbatim -> CoreIntrinsicLowering.renderRustcIntrinsicVerbatimItem(item, ctx.emitter, ctx.indent).orEmpty()
            else -> null
        }
}

internal open class RustItemEmitterRegistry(
    protected val rules: List<RustItemEmissionRule> = DEFAULT_RULES,
) {
    open fun emitItem(item: Item, ctx: ItemEmissionContext): String {
        for (rule in rules) {
            rule.tryEmit(item, ctx)?.let { return it }
        }
        return ""
    }

    fun withPrependedRule(rule: RustItemEmissionRule): RustItemEmitterRegistry =
        RustItemEmitterRegistry(listOf(rule) + rules)

    companion object {
        val DEFAULT_RULES: List<RustItemEmissionRule> =
            listOf(
                UseAndExternCrateSkipItemRule,
                ConstItemEmissionRule,
                StaticItemEmissionRule,
                TypeAliasItemEmissionRule,
                FnItemEmissionRule,
                NominalTypeItemEmissionRule,
                TraitAndTraitAliasItemEmissionRule,
                ImplAndModItemEmissionRule,
                MacroForeignAndVerbatimItemEmissionRule,
            )

        val Default: RustItemEmitterRegistry = RustItemEmitterRegistry()
    }
}

private class FileFunctionNumericParamIndexer(
    private val emitter: KotlinJ2KEmitter,
) {
    private val inspector get() = emitter.inspector
    private val headerContext get() = emitter.headerContext

    fun indexAndApply(standaloneItems: List<Item>): Set<String> {
        val topLevelFnParamKinds = linkedMapOf<String, List<NumericKind?>?>()
        val fnScanItems = TranslationSession.sharedModuleFile?.items ?: standaloneItems
        for (item in fnScanItems) {
            if (item is Item.Fn && !itemHasDocOnlyCfg(item)) {
                emitter.extractFnParamNumericKinds(item, selfTypeName = null)?.let { (fnName, kinds) ->
                    topLevelFnParamKinds.recordTopLevelFn(fnName, kinds)
                }
            } else if (item is Item.ForeignMod && !itemHasDocOnlyCfg(item)) {
                val prevExtern = emitter.inExternAbiSignature
                emitter.inExternAbiSignature = true
                try {
                    for (foreign in item.items) {
                        if (foreign is ForeignItem.Fn && !foreignItemHasDocOnlyCfg(foreign)) {
                            emitter.extractSigParamNumericKinds(foreign.sig, selfTypeName = null)?.let { (defaultKtName, kinds) ->
                                val rawForeignFn = foreign.sig.cleanFnName()
                                val fnName = inspector.collidingTopLevelForeignFnRenames[rawForeignFn] ?: defaultKtName
                                topLevelFnParamKinds.recordTopLevelFn(fnName, kinds)
                            }
                        }
                    }
                } finally {
                    emitter.inExternAbiSignature = prevExtern
                }
            }
        }
        val implScanItems = TranslationSession.sharedModuleFile?.items ?: emitter.file.items
        val implScanTraitByName = linkedMapOf<String, Item.Trait>()
        implScanTraitByName.putAll(inspector.declaredTraitsByName)
        for (item in implScanItems + emitter.file.items) {
            if (item is Item.Trait && !itemHasDocOnlyCfg(item)) {
                val tName = rustTypeIdentToKotlin(item.ident.toString())
                if (tName !in implScanTraitByName) implScanTraitByName[tName] = item
            }
        }
        val implTraitsByOwner = linkedMapOf<String, MutableSet<String>>()
        for (item in implScanItems) {
            if (item is Item.Impl && !itemHasDocOnlyCfg(item)) {
                val ownerType = emitter.extractDirectOwnerTypeName(item.selfType, item.generics) ?: continue
                val traitKt = item.traitPath?.path?.lastKotlinTypeName()
                if (traitKt != null) {
                    implTraitsByOwner.getOrPut(ownerType, ::linkedSetOf).add(traitKt)
                }
                for (implItem in item.items) {
                    if (implItem is ImplItem.Fn && !implItemHasDocOnlyCfg(implItem)) {
                        emitter.extractSigParamNumericKinds(implItem.sig, ownerType)?.let { (fnName, kinds) ->
                            topLevelFnParamKinds.recordOverloadable("$ownerType.$fnName", kinds)
                        }
                    }
                }
            }
        }
        for ((ownerType, traitNames) in implTraitsByOwner) {
            for (traitName in traitNames) {
                val traitItem = implScanTraitByName[traitName] ?: continue
                for (tItem in traitItem.items) {
                    if (tItem is TraitItem.Fn && !traitItemHasDocOnlyCfg(tItem)) {
                        val (fnName, kinds) = emitter.extractSigParamNumericKinds(tItem.sig, ownerType) ?: continue
                        val qualKey = "$ownerType.$fnName"
                        if (qualKey !in topLevelFnParamKinds) topLevelFnParamKinds[qualKey] = kinds
                    }
                }
            }
        }
        for ((traitName, traitItem) in implScanTraitByName) {
            for (tItem in traitItem.items) {
                if (tItem is TraitItem.Fn && !traitItemHasDocOnlyCfg(tItem) && !tItem.sig.hasSelfReceiver()) {
                    val (fnName, kinds) = emitter.extractSigParamNumericKinds(tItem.sig, traitName) ?: continue
                    val qualKey = "$traitName.$fnName"
                    if (qualKey !in topLevelFnParamKinds) topLevelFnParamKinds[qualKey] = kinds
                }
            }
        }
        for (aliasName in inspector.typeAliasTargets.keys) {
            var cur = aliasName
            val seen = hashSetOf<String>()
            while (seen.add(cur) && seen.size <= 8) {
                val ty = inspector.typeAliasTargets[cur] ?: break
                val next =
                    unwrapSynType(ty)
                        .unqualifiedPath()
                        ?.lastCleanIdent()
                        ?.let(::rustTypeIdentToKotlin) ?: break
                if (next == cur) break
                cur = next
            }
            if (cur != aliasName) {
                val ownerPrefix = "$cur."
                for ((k, v) in topLevelFnParamKinds.entries.map { it.key to it.value }) {
                    if (k.startsWith(ownerPrefix)) {
                        val aliasKey = "$aliasName.${k.removePrefix(ownerPrefix)}"
                        if (aliasKey !in topLevelFnParamKinds) topLevelFnParamKinds[aliasKey] = v
                    }
                }
            }
        }
        for ((variantKey, fieldSynTys) in inspector.enumVariantFieldTypes) {
            val kinds = fieldSynTys.map { emitter.resolveNumericKind(emitter.renderType(it, null)) }
            if (kinds.any { it != null }) {
                topLevelFnParamKinds.recordOverloadable(variantKey, kinds)
            }
        }
        for ((crateFnKey, kindCodes) in headerContext.crateFnParamNumericKinds) {
            if (crateFnKey !in topLevelFnParamKinds) {
                topLevelFnParamKinds[crateFnKey] =
                    kindCodes.map { emitter.numericKindFromScannerCode(it.takeIf(String::isNotEmpty)) }
            }
        }
        emitter.currentFunctionParamNumericKinds =
            topLevelFnParamKinds.entries
                .mapNotNull { (k, v) -> v?.let { k to it } }
                .toMap()
        emitter.currentFunctionParamPointerKinds = headerContext.crateFnParamPointerKinds
        return topLevelFnParamKinds.keys.toSet()
    }

    private fun MutableMap<String, List<NumericKind?>?>.recordOverloadable(
        key: String,
        kinds: List<NumericKind?>,
    ) {
        this[key] = if (key in this) null else kinds
    }

    private fun MutableMap<String, List<NumericKind?>?>.recordTopLevelFn(
        fnName: String,
        kinds: List<NumericKind?>,
    ) {
        recordOverloadable(fnName, kinds)
        recordOverloadable("$fnName#${kinds.size}", kinds)
    }
}

private class KotlinFileImportSynthesizer(
    private val emitter: KotlinJ2KEmitter,
) {
    private val inspector get() = emitter.inspector
    private val headerContext get() = emitter.headerContext

    fun synthesizeImports(
        activeCoreNs: String,
        bodyTokens: KotlinCodeTokenIndex,
        standaloneMacrosExtraImports: Set<String>,
    ): List<String> {
        val loweredDispatcherImports = emitter.loweredDispatcherImports()
        val writtenUses =
            TranslationSession.partialEmission?.usesWithin(emitter.file.items)
                ?: TranslationSession.sharedModuleFile?.let { emitter.file.items.flatMapTo(hashSetOf(), ::usesIn) }
        val useImportLines =
            inspector.allUseItems
                .filterNot { it in loweredDispatcherImports || (writtenUses != null && it in inspector.blockLocalUseItems && it !in writtenUses) }
                .flatMap { useItem ->
                    val renderedLines = emitter.renderItemUse(useItem, indent = "", bodyTokensForPubUseFilter = bodyTokens).lines()
                    if (useItem in inspector.blockLocalUseItems) {
                        renderedLines.mapNotNull { line ->
                            val trimmed = line.trim()
                            if (trimmed.endsWith(".*")) {
                                val target = trimmed.removePrefix("import ").removeSuffix(".*").trim()
                                val ownerSeg = target.substringAfterLast('.')
                                if (ownerSeg.firstOrNull()?.isUpperCase() == true) {
                                    val ownerPkg = target.substringBeforeLast('.', missingDelimiterValue = "")
                                    if ((headerContext.packageName != null && ownerPkg == headerContext.packageName) ||
                                        ownerSeg in inspector.declaredTypeNames
                                    ) {
                                        null
                                    } else {
                                        "import $target"
                                    }
                                } else {
                                    trimmed
                                }
                            } else {
                                trimmed
                            }
                        }
                    } else {
                        renderedLines
                    }
                }.map(String::trim)
                .filter(String::isNotEmpty)

        val extraImports = mutableListOf<String>()
        if (emitter.usesSourceOption && !emitter.hasDeclaredOptionEnum() && headerContext.packageName != "$activeCoreNs.option") {
            val conflict = emitter.hasConflictingOptionBinding()
            val optIdent = if (conflict) "RustOption" else "Option"
            if (bodyTokens.hasIdent(optIdent)) {
                extraImports +=
                    if (conflict) {
                        "import $activeCoreNs.option.Option as RustOption"
                    } else {
                        "import $activeCoreNs.option.Option"
                    }
            }
        }
        if (emitter.usesSourceResult && emitter.usesTaggedCoreResult() && !emitter.hasDeclaredResultEnum()) {
            val conflict = emitter.hasConflictingResultBinding()
            val resIdent = if (conflict) "RustResult" else "Result"
            if (bodyTokens.hasIdent(resIdent)) {
                extraImports +=
                    if (conflict) {
                        "import $activeCoreNs.result.Result as RustResult"
                    } else {
                        "import $activeCoreNs.result.Result"
                    }
            }
        }
        val combinedExtraTypeImports = linkedSetOf<String>()
        TranslationSession.partialEmission?.let { combinedExtraTypeImports.addAll(it.imports()) }
        combinedExtraTypeImports.addAll(emitter.extraTypePathImports)
        for (ext in TranslationSession.returnDispatchedTraits.extensions()) {
            val name = rustFunctionIdentToKotlin(ext.method)
            val observedReceivers = emitter.calledReturnDispatchedReceivers[name] ?: continue
            val receiverMatches = "*" in observedReceivers || ext.receiverType == null || ext.receiverType in observedReceivers
            if (!receiverMatches) continue
            val declaringPackage = (listOfNotNull(headerContext.projectNamespace) + ext.module.map(::rustModuleIdentToKotlin)).joinToString(".")
            if (declaringPackage != headerContext.packageName && bodyTokens.hasMemberCall(name)) {
                emitter.overloadableExtensionImports += "import $declaringPackage.$name"
                combinedExtraTypeImports += "import $declaringPackage.$name"
            }
        }
        val indexing = "import $activeCoreNs.slice.get"
        if (indexing in emitter.operatorImports && bodyTokens.hasIndexedWrite) {
            emitter.operatorImports += "import $activeCoreNs.slice.set"
            combinedExtraTypeImports += "import $activeCoreNs.slice.set"
        }
        for (macroImp in standaloneMacrosExtraImports) {
            combinedExtraTypeImports += if (macroImp.startsWith("import ")) macroImp else "import $macroImp"
        }

        val usesExternalCore = !headerContext.isDocExample
        val stdlibOverloadExtImports = hashSetOf<String>()
        stdlibOverloadExtImports.addAll(emitter.overloadableExtensionImports)
        stdlibOverloadExtImports.addAll(emitter.operatorImports)
        for (imp in combinedExtraTypeImports) {
            if (isCoreOverloadableImport(imp, activeCoreNs)) {
                stdlibOverloadExtImports += imp
            }
        }
        for ((symSimple, symPkg) in buildAutoCoreSymbols(activeCoreNs, usesExternalCore)) {
            if (headerContext.scalarChar &&
                symPkg == "$activeCoreNs.char.methods" &&
                (
                    (symSimple in setOf("lenUtf8", "encodeUtf8") && !bodyTokens.hasUnqualifiedIdent("Char")) ||
                        (
                            symSimple == "isAscii" &&
                                !bodyTokens.hasUnqualifiedIdent("Char") &&
                                !bodyTokens.hasUnqualifiedIdent("UByte") &&
                                !bodyTokens.hasUnqualifiedIdent("String")
                        )
                )
            ) {
                continue
            }
            val isMemGet = symPkg == "$activeCoreNs.mem" && symSimple == "get"
            val isCharExtensionMethod =
                symPkg == "$activeCoreNs.char.methods" ||
                    (symPkg == "$activeCoreNs.str" && symSimple == "rustChars") ||
                    (symPkg == "$activeCoreNs.char" && symSimple == "rustCharIndices")
            val usedInBody =
                when {
                    isMemGet -> bodyTokens.hasIdent(symSimple)
                    isCharExtensionMethod -> bodyTokens.hasMemberCall(symSimple)
                    symSimple.firstOrNull()?.isLowerCase() == true -> bodyTokens.hasUnqualifiedCall(symSimple)
                    else -> bodyTokens.hasUnqualifiedIdent(symSimple)
                }
            if (canSynthesizeSymbolImport(symSimple, symPkg, allowDeclaredTopFn = isMemGet || isCharExtensionMethod) && usedInBody) {
                val imp = "import $symPkg.$symSimple"
                if (isMemGet || isCharExtensionMethod) stdlibOverloadExtImports += imp
                combinedExtraTypeImports += imp
            }
        }
        if (usesExternalCore && !headerContext.rawAbiMode) {
            synthesizeCoreEnumVariantImports(activeCoreNs, bodyTokens, combinedExtraTypeImports)
            if (headerContext.packageName != "$activeCoreNs.mem") {
                for (compIdx in 6..minOf(bodyTokens.maxTupleDestructuringArity, 12)) {
                    val compImp = "import $activeCoreNs.mem.component$compIdx"
                    if (compImp !in extraImports) extraImports += compImp
                }
            }
        }
        if (emitter.usesRustChar &&
            headerContext.packageName != "$activeCoreNs.char" &&
            "RustChar" !in inspector.declaredTypeNames
        ) {
            combinedExtraTypeImports += "import $activeCoreNs.char.RustChar"
        }
        if (usesExternalCore && !headerContext.rawAbiMode) {
            val hasAtomicOrderingImport =
                bodyTokens.hasIdent("Ordering") &&
                    (
                        emitter.importedSimpleNameToPkg["Ordering"] == "$activeCoreNs.sync.atomic" ||
                            extraImports.any { it.startsWith("import $activeCoreNs.sync.atomic.") } ||
                            combinedExtraTypeImports.any { it.startsWith("import $activeCoreNs.sync.atomic.") }
                    )
            val explicitlyRegisteredCoreExtNames =
                (extraImports + combinedExtraTypeImports)
                    .mapNotNull { line ->
                        if (isCoreOverloadableImport(line, activeCoreNs)) {
                            line.removePrefix("import ").trim().substringAfterLast('.')
                        } else {
                            null
                        }
                    }.toSet()
            for ((extName, extPkg) in buildCoreExtensionSymbols(activeCoreNs, bodyTokens, hasAtomicOrderingImport)) {
                if (extName in explicitlyRegisteredCoreExtNames) continue
                val memberResolvedCount = emitter.memberResolvedCoreExtCounts[extName] ?: 0
                val targetPkgCallCount = emitter.observedCoreExtCallCounts[extName] ?: 0
                val targetPkgs = emitter.observedCoreExtTargetPkgs[extName].orEmpty()
                val fullyClassified =
                    extName in TRACKED_CORE_EXT_METHODS &&
                        extName !in emitter.unclassifiedCoreExtCalls &&
                        (memberResolvedCount + targetPkgCallCount) >= bodyTokens.memberCallCount(extName)
                if (fullyClassified) {
                    if (extPkg in targetPkgs && canSynthesizeSymbolImport(extName, extPkg, allowDeclaredTopFn = extName == "clone")) {
                        val imp = "import $extPkg.$extName"
                        stdlibOverloadExtImports += imp
                        combinedExtraTypeImports += imp
                    }
                    continue
                }
                val isOnlyThisFmtCall =
                    extName == "fmt" &&
                        extPkg == "$activeCoreNs.fmt" &&
                        !bodyTokens.hasNonThisMemberCall("fmt")
                val isOnlyLocalMemberCloneCall =
                    extName == "clone" &&
                        extPkg == "$activeCoreNs.clone" &&
                        emitter.memberResolvedCloneCallCount > 0 &&
                        emitter.memberResolvedCloneCallCount == bodyTokens.memberCallCount("clone")
                val isOnlyLocalMemberLenCall =
                    extName == "len" &&
                        extPkg in
                        setOf(
                            "$activeCoreNs.slice",
                            "$activeCoreNs.str",
                            "$activeCoreNs.ptr.constptr",
                            "$activeCoreNs.ptr.mutptr",
                        ) &&
                        emitter.memberResolvedLenCallCount > 0 &&
                        emitter.memberResolvedLenCallCount == bodyTokens.memberCallCount("len")
                val isOnlyLocalMemberConversionCall =
                    (
                        (extPkg == activeCoreNs && extName in setOf("toUsize", "toIsize")) ||
                            (extPkg == "$activeCoreNs.ffi.primitives" && extName in C_CONVERSIONS)
                    ) &&
                        extName !in emitter.extensionResolvedConversionMethods &&
                        bodyTokens.allZeroArgMemberCallsMatch(
                            extName,
                            emitter.memberResolvedConversionCalls[extName].orEmpty(),
                        )
                if (!isOnlyThisFmtCall &&
                    !isOnlyLocalMemberCloneCall &&
                    !isOnlyLocalMemberLenCall &&
                    !isOnlyLocalMemberConversionCall &&
                    canSynthesizeSymbolImport(extName, extPkg, allowDeclaredTopFn = extName == "clone") &&
                    bodyTokens.hasMemberCall(extName)
                ) {
                    val imp = "import $extPkg.$extName"
                    stdlibOverloadExtImports += imp
                    combinedExtraTypeImports += imp
                }
            }
        }
        synthesizeExperimentalBitwiseImports(combinedExtraTypeImports)
        synthesizeImportedTypeExtensionImports(bodyTokens, combinedExtraTypeImports, stdlibOverloadExtImports)

        extraImports.addAll(
            combinedExtraTypeImports.filter { imp ->
                imp in emitter.operatorImports || shouldRetainSynthesizedImport(imp, bodyTokens)
            },
        )
        synthesizeSpecialFallbackImports(extraImports, bodyTokens)

        val rawUseImports =
            (useImportLines + emitter.hoistedLocalUseImports)
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()
        val usedUseImportLines =
            if (headerContext.isBatchCrateOutput) {
                rawUseImports.filter { line ->
                    if (line.endsWith(".*") || line in emitter.operatorImports) return@filter true
                    val afterImport = line.removePrefix("import ").trim()
                    val impPath = afterImport.substringBefore(" as ").trim()
                    val boundName =
                        if (" as " in afterImport) {
                            afterImport.substringAfterLast(" as ").trim()
                        } else {
                            impPath.substringAfterLast('.').trim()
                        }
                    if (boundName in KOTLIN_IMPLICIT_OPERATOR_NAMES) return@filter true
                    val isPascalTypeIdent = boundName.firstOrNull()?.isUpperCase() == true && boundName.any { it.isLowerCase() }
                    if (isPascalTypeIdent) {
                        val camelMember = boundName.replaceFirstChar { it.lowercaseChar() }
                        bodyTokens.hasUnqualifiedIdent(boundName) || bodyTokens.hasMemberCall(camelMember)
                    } else {
                        bodyTokens.hasIdent(boundName)
                    }
                }
            } else {
                rawUseImports
            }

        val seenImportedSimpleNames = hashSetOf<String>()
        val primitiveImports = shadowedPrimitivesOf(emitter.file).filter(bodyTokens::hasUnqualifiedIdent).map { "import $activeCoreNs.$it" }
        val importLines =
            (primitiveImports + usedUseImportLines + extraImports)
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()
                .filter { line ->
                    if (!headerContext.rawAbiMode &&
                        headerContext.packageName?.startsWith("io.github.kotlinmania.rustlang.") == true
                    ) {
                        val impTarget = line.removePrefix("import ").substringBefore(" as ").trim()
                        if (impTarget.endsWith(".os.raw") || impTarget.endsWith(".ffi")) {
                            return@filter false
                        }
                    }
                    if (line.endsWith(".*")) {
                        true
                    } else {
                        val afterImport = line.removePrefix("import ").trim()
                        val boundName =
                            if (" as " in afterImport) {
                                afterImport.substringAfterLast(" as ").trim()
                            } else {
                                afterImport.substringAfterLast('.').trim()
                            }
                        seenImportedSimpleNames.add(boundName) || line in stdlibOverloadExtImports
                    }
                }.filter { line ->
                    val trimmed = line.removePrefix("import ").trim()
                    when (trimmed) {
                        "$activeCoreNs.mem.asPtr", "$activeCoreNs.slice.asPtr" -> bodyTokens.hasIdent("asPtr")
                        "$activeCoreNs.mem.asMutPtr", "$activeCoreNs.slice.asMutPtr" -> bodyTokens.hasIdent("asMutPtr")
                        else -> true
                    }
                }.let { filtered ->
                    if (headerContext.isBatchCrateOutput || headerContext.testClassName != null || TranslationSession.finalStructs) {
                        sortImportsForKtlint(filtered)
                    } else {
                        filtered.sorted()
                    }
                }
        emitter.ffiCollector.recordImportLines(importLines)
        emitter.ffiCollector.recordLocalTypeNames(inspector.declaredTypeNames)
        return importLines
    }

    private fun canSynthesizeSymbolImport(
        symSimple: String,
        symPkg: String,
        allowDeclaredTopFn: Boolean = false,
    ): Boolean {
        if (headerContext.packageName == symPkg ||
            symSimple in inspector.declaredTypeNames ||
            symSimple in inspector.declaredConstNames.values ||
            symSimple in emitter.importedSimpleNameToPkg ||
            (!allowDeclaredTopFn && emitter.isDeclaredTopLevelFnKotlinName(symSimple))
        ) {
            return false
        }
        val boundPkg =
            emitter.scopeBuilder
                .resolveModuleBinding(symSimple)
                ?.takeIf { !it.isModuleImport }
                ?.importedPath
                ?.substringBeforeLast('.', missingDelimiterValue = "")
        if (!boundPkg.isNullOrEmpty() && boundPkg != symPkg) return false
        val currentPkg = headerContext.packageName
        if (currentPkg != null) {
            val currentSubpkg = emitter.currentSubpackageString()
            if (currentSubpkg in headerContext.crateSymbolSubpackages[symSimple].orEmpty()) return false
            if (headerContext.externalCrateSymbolPackages.values.any { currentPkg in it[symSimple].orEmpty() }) return false
        }
        return true
    }

    private fun buildAutoCoreSymbols(
        activeCoreNs: String,
        usesExternalCore: Boolean,
    ): List<Pair<String, String>> {
        if (headerContext.isDocExample) return emptyList()
        val activeAllocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
        val hasCoreCrate = "core" in headerContext.crateNamespaces
        return buildList {
            var emittedAlwaysFfi = false
            for (route in activeRules().coreImportRoutes("coreAutoImportRoutes")) {
                if (route.condition != "always" && !emittedAlwaysFfi) {
                    emittedAlwaysFfi = true
                    if (!headerContext.rawAbiMode) {
                        for (ffiSym in CoreIntrinsicLowering.STDLIB_CORE_FFI_SYMBOLS.values.distinct() + "CString") {
                            if (emitter.resolveBestSubpackageForSymbol(ffiSym) == null) {
                                add(ffiSym to CoreIntrinsicLowering.defaultStdlibFfiSymbolPackage(ffiSym, activeCoreNs, activeAllocNs))
                            }
                        }
                    }
                }
                val active =
                    when (route.condition) {
                        "always" -> true
                        "externalCore" -> usesExternalCore
                        "coreOrScalarChar" -> hasCoreCrate || headerContext.scalarChar
                        "coreManagedAbi" -> hasCoreCrate && !headerContext.rawAbiMode
                        else -> false
                    }
                if (active) {
                    val pkg = route.targetPackage(activeCoreNs)
                    for (sym in route.symbols) add(sym to pkg)
                }
            }
        }
    }

    private fun synthesizeCoreEnumVariantImports(
        activeCoreNs: String,
        bodyTokens: KotlinCodeTokenIndex,
        combinedExtraTypeImports: MutableSet<String>,
    ) {
        for ((ownerSubpkg, variants) in activeRules().coreEnumVariantImports) {
            val variantOwner = "$activeCoreNs.$ownerSubpkg"
            val ownerPkg = variantOwner.substringBeforeLast('.')
            for (variantName in variants) {
                if (canSynthesizeSymbolImport(variantName, ownerPkg) &&
                    variantName !in inspector.enumVariantSimpleNames &&
                    variantName !in inspector.importedEnumVariantSimpleNames &&
                    bodyTokens.hasUnqualifiedIdent(variantName)
                ) {
                    combinedExtraTypeImports += "import $variantOwner.$variantName"
                }
            }
        }
    }

    private fun buildCoreExtensionSymbols(
        activeCoreNs: String,
        bodyTokens: KotlinCodeTokenIndex,
        hasAtomicOrderingImport: Boolean = false,
    ): List<Pair<String, String>> =
        buildList {
            for (route in activeRules().coreImportRoutes("coreExtensionImportRoutes")) {
                val active =
                    when (route.condition) {
                        "always" -> true
                        "atomicIdent" -> bodyTokens.hasAtomicTypeIdent || hasAtomicOrderingImport
                        "mutPtrIdent" ->
                            bodyTokens.hasIdent("MutPtr") ||
                                bodyTokens.hasIdent("asMutPtr") ||
                                bodyTokens.hasIdent("nullMut")
                        "constPtrIdent" -> bodyTokens.hasIdent("ConstPtr") || bodyTokens.hasIdent("asPtr")
                        "asciiCharIdent" -> bodyTokens.hasIdent("AsciiChar")
                        "formatterIdent" -> bodyTokens.hasIdent("StringBuilder") || bodyTokens.hasIdent("Formatter")
                        "stringBuilderFormatter" -> emitter.declaredCoreFmtFormatterPath() == null
                        else -> false
                    }
                if (active) {
                    val pkg = route.targetPackage(activeCoreNs)
                    for (sym in route.symbols) add(sym to pkg)
                }
            }
        }

    private fun synthesizeExperimentalBitwiseImports(
        combinedExtraTypeImports: MutableSet<String>,
    ) {
        for (op in emitter.usedExperimentalBitwiseOps) {
            if (!emitter.isDeclaredTopLevelFnKotlinName(op) && op !in emitter.importedSimpleNameToPkg) {
                combinedExtraTypeImports += "import kotlin.experimental.$op"
            }
        }
    }

    private fun synthesizeImportedTypeExtensionImports(
        bodyTokens: KotlinCodeTokenIndex,
        combinedExtraTypeImports: MutableSet<String>,
        stdlibOverloadExtImports: MutableSet<String>,
    ) {
        val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val nsPrefixForExt = emitter.currentNamespacePrefix()
        for ((symSimple, symPkg) in emitter.importedSimpleNameToPkg.toList()) {
            if (symSimple.firstOrNull()?.isUpperCase() != true || symPkg == headerContext.packageName) continue
            if (symSimple == "NonZero" && symPkg == "$coreNs.num.nonzero") {
                if (canSynthesizeSymbolImport("checkedAdd", symPkg) && bodyTokens.hasMemberCall("checkedAdd")) {
                    val imp = "import $symPkg.checkedAdd"
                    stdlibOverloadExtImports += imp
                    combinedExtraTypeImports += imp
                }
            }
            val camelFn = symSimple.replaceFirstChar { it.lowercaseChar() }
            if (camelFn == "flatMap" && symPkg.endsWith(".iter.adapters.flatten")) {
                continue
            }
            if (!canSynthesizeSymbolImport(camelFn, symPkg) || !bodyTokens.hasNonThisMemberCall(camelFn)) {
                continue
            }
            val memberCount = emitter.memberResolvedCoreExtCounts[camelFn] ?: 0
            val targetCount = emitter.observedCoreExtCallCounts[camelFn] ?: 0
            if (camelFn in TRACKED_CORE_EXT_METHODS &&
                camelFn !in emitter.unclassifiedCoreExtCalls &&
                symPkg !in emitter.observedCoreExtTargetPkgs[camelFn].orEmpty() &&
                (memberCount + targetCount) >= bodyTokens.memberCallCount(camelFn)
            ) {
                continue
            }
            val relSub =
                when {
                    nsPrefixForExt == null -> null
                    symPkg == nsPrefixForExt -> ""
                    symPkg.startsWith("$nsPrefixForExt.") -> symPkg.removePrefix("$nsPrefixForExt.")
                    else -> null
                }
            val existsInPkg =
                (relSub != null && relSub in headerContext.crateSymbolSubpackages[camelFn].orEmpty()) ||
                    headerContext.externalCrateSymbolPackages.values.any { symMap ->
                        symPkg in symMap[camelFn].orEmpty()
                    }
            if (existsInPkg) {
                combinedExtraTypeImports += "import $symPkg.$camelFn"
            }
        }
    }

    private fun shouldRetainSynthesizedImport(imp: String, bodyTokens: KotlinCodeTokenIndex): Boolean {
        val afterImport = imp.removePrefix("import ").trim()
        val impPath = afterImport.substringBefore(" as ").trim()
        val rawSimple = impPath.substringAfterLast('.')
        val boundSimple = if (" as " in afterImport) afterImport.substringAfter(" as ").trim() else rawSimple
        val targetPkg = impPath.substringBeforeLast('.', missingDelimiterValue = "")
        val activeCoreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
        val isSingleUpperTypeParam =
            boundSimple.length == 1 && boundSimple[0] in 'A'..'Z' && emitter.importedSimpleNameToPkg[boundSimple] != targetPkg
        val isEnumVariantShadowed =
            (boundSimple in inspector.enumVariantSimpleNames || boundSimple in inspector.importedEnumVariantSimpleNames) &&
                !impPath.endsWith(".Result.$rawSimple") &&
                impPath != "Result.$rawSimple" &&
                !impPath.endsWith(".Option.$rawSimple") &&
                impPath != "Option.$rawSimple"
        val isCoreMemGetOperator =
            boundSimple == "get" &&
                targetPkg == "$activeCoreNs.mem"
        val isPascalTypeIdent =
            boundSimple.firstOrNull()?.isUpperCase() == true && boundSimple.any { it.isLowerCase() }
        val usedInBody =
            when {
                isCoreMemGetOperator || boundSimple in KOTLIN_IMPLICIT_OPERATOR_NAMES -> true
                isPascalTypeIdent -> bodyTokens.hasUnqualifiedIdent(boundSimple)
                boundSimple in TRACKED_CORE_EXT_METHODS || isCoreOverloadableImport(imp, activeCoreNs) ->
                    bodyTokens.hasMemberCall(boundSimple) || bodyTokens.hasUnqualifiedCall(boundSimple)
                else -> bodyTokens.hasIdent(boundSimple)
            }
        return targetPkg != headerContext.packageName &&
            boundSimple !in inspector.declaredTypeNames &&
            !isSingleUpperTypeParam &&
            !isEnumVariantShadowed &&
            usedInBody
    }

    private fun synthesizeSpecialFallbackImports(
        extraImports: MutableList<String>,
        bodyTokens: KotlinCodeTokenIndex,
    ) {
        val projNs = headerContext.projectNamespace.nonBlankNormalizedNs()
        val libcNs = FfiInteropCollector.resolveLibcNamespace(headerContext)
        if (headerContext.packageName != libcNs &&
            projNs == libcNs &&
            headerContext.crateSymbolSubpackages.isNotEmpty() &&
            "CEnumRepr" !in inspector.declaredTypeNames &&
            "CEnumRepr" !in emitter.importedSimpleNameToPkg &&
            bodyTokens.hasIdent("CEnumRepr")
        ) {
            emitter.resolveBestSubpackageForSymbol("CEnumRepr")?.let { cenumSub ->
                val cenumPkg = if (cenumSub.isEmpty()) libcNs else "$libcNs.$cenumSub"
                if (headerContext.packageName != cenumPkg) {
                    extraImports += "import $cenumPkg.CEnumRepr"
                }
            }
        }
        if (emitter.aliasedUnderlyingSelfCalls.isNotEmpty()) {
            val fallbackPkg = headerContext.packageName.nonBlankNormalizedNs() ?: projNs
            for ((aliasKt, targetSpec) in emitter.aliasedUnderlyingSelfCalls) {
                val fqcn = if ('.' in targetSpec) targetSpec else fallbackPkg?.let { "$it.$targetSpec" }
                if (fqcn != null) {
                    extraImports += "import $fqcn as $aliasKt"
                }
            }
        }
    }

    private fun isCoreOverloadableImport(line: String, activeCoreNs: String): Boolean {
        val afterImport = line.removePrefix("import ").trim()
        if (" as " in afterImport) return false
        val simple = afterImport.substringAfterLast('.')
        if (simple.firstOrNull()?.isLowerCase() != true) return false
        if (afterImport.startsWith("$activeCoreNs.")) {
            val rel = afterImport.removePrefix("$activeCoreNs.")
            val subpkg = rel.substringBeforeLast('.', missingDelimiterValue = "")
            return subpkg in OVERLOADABLE_CORE_SUBPKGS
        }
        val activeAllocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
        if (afterImport.startsWith("$activeAllocNs.")) {
            val rel = afterImport.removePrefix("$activeAllocNs.")
            val subpkg = rel.substringBeforeLast('.', missingDelimiterValue = "")
            return subpkg in OVERLOADABLE_ALLOC_SUBPKGS
        }
        return false
    }

    private fun String?.nonBlankNormalizedNs(): String? =
        this?.trim()?.removeSuffix(".")?.takeIf(String::isNotEmpty)

    private companion object {
        val OVERLOADABLE_CORE_SUBPKGS =
            setOf("ptr", "ptr.constptr", "ptr.mutptr", "mem", "num", "num.f32", "num.f64", "slice", "str", "sync.atomic", "clone", "hash")

        val OVERLOADABLE_ALLOC_SUBPKGS =
            setOf("boxed", "vec", "rawvec", "slice", "string", "sync", "rc", "collections.vecdeque", "collections.btree.map", "collections.btree.set", "io.error")

        val TRACKED_CORE_EXT_METHODS =
            setOf(
                "clone",
                "len",
                "peekable",
                "asRef",
                "asPtr",
                "asMutPtr",
                "chunksMut",
                "splitFirstChunk",
                "splitFirstChunkMut",
                "chunks",
                "chunksExact",
                "chunksExactMut",
                "splitAt",
                "splitAtMut",
                "copyFromSlice",
                "cloneFromSlice",
                "getUnchecked",
                "getUncheckedMut",
            )

        val KOTLIN_IMPLICIT_OPERATOR_NAMES =
            setOf(
                "get",
                "set",
                "plus",
                "minus",
                "times",
                "div",
                "rem",
                "unaryPlus",
                "unaryMinus",
                "not",
                "inc",
                "dec",
                "invoke",
                "iterator",
                "next",
                "hasNext",
                "contains",
                "rangeTo",
                "rangeUntil",
                "compareTo",
                "getValue",
                "setValue",
                "provideDelegate",
            ) + (1..20).map { "component$it" }
    }
}

private fun KotlinJ2KEmitter.fnWhereClauseConstrainsOwnerTypeParams(
    sig: Signature,
    ownerTpNames: Set<String>,
): Boolean {
    if (ownerTpNames.isEmpty()) return false
    val fnOwnTpNames = collectGenericTypeParamNames(sig.generics).toSet()
    return sig.generics.whereClause
        ?.predicates
        ?.toList()
        .orEmpty()
        .any { pred ->
            if (pred !is WherePredicate.TypePredicate) return@any false
            val seg = unwrapSynType(pred.boundedTy).unqualifiedPath()?.singleSegment() ?: return@any false
            val tpKt = rustTypeIdentToKotlin(seg.ident.toString())
            if (tpKt !in ownerTpNames || tpKt in fnOwnTpNames) return@any false
            pred.bounds.toList().any { bound ->
                bound is TypeParamBound.Trait &&
                    bound.maybe == null &&
                    bound.path.lastIdentText() !in IGNORED_TRAIT_BOUNDS &&
                    !isImplicitStdlibSupertraitPath(bound.path)
            }
        }
}

private class BlanketImplAndOwnerMatcher(
    private val emitter: KotlinJ2KEmitter,
) {
    private val inspector get() = emitter.inspector

    fun extractDirectOwnerTypeName(
        selfTy: SynType,
        generics: Generics,
        scopeItems: List<Item>,
        allowOmittedTrailingDefaults: Boolean = false,
    ): String? {
        val typeParamNames = generics.kotlinTypeParamNames().toSet()
        return when (val unwrapped = unwrapSynType(selfTy)) {
            is SynType.Reference -> extractDirectOwnerTypeName(unwrapped.elem, generics, scopeItems, allowOmittedTrailingDefaults)
            is SynType.Path -> {
                val seg = unwrapped.unqualifiedPath()?.singleSegment() ?: return null
                val rawSeg = seg.ident.toString()
                if (rawSeg == "Box" && "Box" !in inspector.declaredTypeNames) {
                    val innerTy = seg.arguments.firstAngleTypeArg() ?: return null
                    return extractDirectOwnerTypeName(innerTy, generics, scopeItems, allowOmittedTrailingDefaults)
                }
                if (rawSeg in PRIMITIVE_TYPE_NAMES) return null
                val name = rustTypeIdentToKotlin(rawSeg)
                val declarationGenerics =
                    findDeclGenericsForOwner(scopeItems) { it == rawSeg }
                        ?: findDeclGenericsForOwner(emitter.file.items) { it == rawSeg }
                if (declarationGenerics != null &&
                    !matchesUnspecializedOwnerGenerics(seg.arguments, declarationGenerics, allowOmittedTrailingDefaults)
                ) {
                    return null
                }
                if (name in typeParamNames) null else name
            }
            else -> null
        }
    }

    fun extractAttachableDirectOwnerTypeName(
        impl: Item.Impl,
        scopeItems: List<Item>,
    ): String? {
        val isReceiverlessInherentImpl =
            impl.traitPath == null &&
                impl.items.isNotEmpty() &&
                impl.items.none { item ->
                    item is ImplItem.Fn && item.sig.inputs.any { it is FnArg.Receiver }
                }
        val ownerType =
            extractDirectOwnerTypeName(
                selfTy = impl.selfType,
                generics = impl.generics,
                scopeItems = scopeItems,
                allowOmittedTrailingDefaults = isReceiverlessInherentImpl,
            ) ?: return null
        val ownerDeclGenerics =
            findDeclGenericsForOwner(scopeItems) { rustTypeIdentToKotlin(it) == ownerType }
                ?: findDeclGenericsForOwner(emitter.file.items) { rustTypeIdentToKotlin(it) == ownerType }
                ?: return ownerType
        val ownerTypeParamNames = emitter.collectGenericTypeParamNames(ownerDeclGenerics).toSet()
        if (emitter.collectGenericTypeParamNames(impl.generics).any { it !in ownerTypeParamNames }) {
            return null
        }
        val implTraitPath = impl.traitPath?.path
        val implTraitKt = implTraitPath?.lastKotlinTypeName()
        if (implTraitKt == "From" && unwrapSynType(impl.selfType) is SynType.Reference) {
            return null
        }
        val isDeclaredTraitInterface =
            implTraitPath != null &&
                implTraitKt != null &&
                !emitter.isImplicitStdlibSupertraitPath(implTraitPath) &&
                emitter.lookupDeclaredTraitAst(implTraitKt, implTraitPath) != null
        val hasExtraBounds =
            declaresExtraNonImplicitImplTraitBounds(impl, ownerDeclGenerics) { path ->
                emitter.isImplicitStdlibSupertraitPath(path) &&
                    !(isDeclaredTraitInterface && path.lastKotlinTypeName() in setOf("Default", "Hasher"))
            }
        val hasNonNominalImplBound =
            impl.traitPath != null &&
                (
                    impl.generics.params
                        .toList()
                        .filterIsInstance<GenericParam.TypeParam>()
                        .flatMap { it.bounds.toList() } +
                        impl.generics.whereClause
                            ?.predicates
                            ?.toList()
                            .orEmpty()
                            .filterIsInstance<WherePredicate.TypePredicate>()
                            .flatMap { it.bounds.toList() }
                ).any { bound ->
                    bound is TypeParamBound.Trait &&
                        bound.maybe == null &&
                        bound.path.lastKotlinTypeName()?.let(emitter::isNonNominalOnlyTrait) == true
                }
        if (hasExtraBounds || hasNonNominalImplBound) {
            if (impl.traitPath != null) return null
            val activeImplItems = impl.items.filterNot(::implItemHasDocOnlyCfg)
            if (activeImplItems.none { it is ImplItem.Const } &&
                activeImplItems.any { it is ImplItem.Fn } &&
                activeImplItems.filterIsInstance<ImplItem.Fn>().all { it.sig.hasSelfReceiver() }
            ) {
                return null
            }
        }
        return ownerType
    }

    fun matchBlanketLocalIteratorImplOwners(
        item: Item.Impl,
        localTypeImpls: Map<String, List<Item.Impl>>,
    ): List<String> {
        val blanketTraitKt = item.traitPath?.path?.lastKotlinTypeName() ?: return emptyList()
        if (blanketTraitKt !in inspector.declaredTraitsByName) return emptyList()
        val firstSelfSeg = unwrapSynType(item.selfType).unqualifiedPath()?.singleSegment() ?: return emptyList()
        val blanketParam = rustTypeIdentToKotlin(firstSelfSeg.ident.toString())
        if (blanketParam !in emitter.collectGenericTypeParamNames(item.generics)) return emptyList()

        val requiredStdTraits = linkedSetOf<String>()
        var expectedItemSpec: Pair<String, String>? = null
        fun inspectBoundList(bounds: List<TypeParamBound>): Boolean {
            for (b in bounds) {
                if (b !is TypeParamBound.Trait || b.maybe != null) continue
                val lastSeg = b.path.segments.last() ?: continue
                val rawName = lastSeg.ident.toString()
                if (rawName in IGNORED_TRAIT_BOUNDS) continue
                val ktName = rustTypeIdentToKotlin(rawName)
                if (ktName !in RUST_STD_IMPLICIT_SUPERTRAITS) return false
                requiredStdTraits += ktName
                val angle = lastSeg.arguments as? PathArguments.AngleBracketed ?: continue
                for (ga in angle.args.toList()) {
                    if (ga is GenericArgument.AssocTypeArg && ga.assoc.ident.toString() == "Item") {
                        expectedItemSpec = emitter.renderType(ga.assoc.ty, null) to classifySynRefKind(ga.assoc.ty)
                    }
                }
            }
            return true
        }
        for (gp in item.generics.params.toList()) {
            if (gp is GenericParam.TypeParam && rustTypeIdentToKotlin(gp.ident.toString()) == blanketParam) {
                if (!inspectBoundList(gp.bounds.toList())) return emptyList()
            }
        }
        for (pred in item.generics.wherePredicatesList()) {
            if (pred is WherePredicate.TypePredicate && emitter.renderType(pred.boundedTy, null) == blanketParam) {
                if (!inspectBoundList(pred.bounds.toList())) return emptyList()
            }
        }
        val targetSpec = expectedItemSpec ?: return emptyList()
        if (requiredStdTraits.isEmpty()) return emptyList()

        return inspector.attachableTypeNames.filter { structName ->
            val wrapsTrait =
                inspector.structFieldSynTypesByType[structName]
                    ?.values
                    ?.any { emitter.renderType(it, null).headKotlinTypePath() == blanketTraitKt } == true
            if (wrapsTrait) return@filter false
            val candidateImpls = localTypeImpls[structName].orEmpty()
            val implementedTraits =
                candidateImpls
                    .mapNotNull { c ->
                        if (isDocOnlyCfgAttribute(c.attrs)) null else c.traitPath?.path?.lastKotlinTypeName()
                    }.toSet()
            if (!implementedTraits.containsAll(requiredStdTraits)) return@filter false
            var candidateIterSpec: Pair<String, String>? = null
            for (c in candidateImpls) {
                if (!isDocOnlyCfgAttribute(c.attrs) && c.traitPath?.path?.lastIdentText() == "Iterator") {
                    for (sub in c.items) {
                        if (sub is ImplItem.AssocType && sub.ident.toString() == "Item") {
                            candidateIterSpec = emitter.renderType(sub.ty, null) to classifySynRefKind(sub.ty)
                        }
                    }
                }
            }
            candidateIterSpec == targetSpec
        }
    }

    private fun findDeclGenericsForOwner(
        items: List<Item>,
        matchesRawIdent: (String) -> Boolean,
    ): Generics? =
        items.firstNotNullOfOrNull { declaration ->
            when (declaration) {
                is Item.Struct -> declaration.generics.takeIf { matchesRawIdent(declaration.ident.toString()) }
                is Item.Enum -> declaration.generics.takeIf { matchesRawIdent(declaration.ident.toString()) }
                is Item.Union -> declaration.generics.takeIf { matchesRawIdent(declaration.ident.toString()) }
                else -> null
            }
        }

    private fun classifySynRefKind(ty: SynType): String =
        when (val u = unwrapSynType(ty)) {
            is SynType.Reference -> if (u.mutability != null) "mut_ref" else "shared_ref"
            else -> "owned"
        }
}

private fun Item.initializedName(): String? =
    when (this) {
        is Item.Const -> ident.cleanIdent()
        is Item.Static -> ident.cleanIdent()
        else -> null
    }

private fun Item.initializer(): Expr? =
    when (this) {
        is Item.Const -> expr
        is Item.Static -> expr
        else -> null
    }

private fun Item.isCheck(): Boolean = this is Item.Const && (ty as? SynType.Tuple)?.elems?.isEmpty() == true

/**
 * [items] with the constants and statics in the order their initializers need: Rust lets one name another that is
 * declared after it, where a Kotlin property would be read before it is set.
 */
internal fun topologicallySortConstItems(items: List<Item>): List<Item> {
    val constIndices = mutableListOf<Int>()
    val constItems = mutableListOf<Item>()
    val indexByRawName = linkedMapOf<String, Int>()
    for ((idx, item) in items.withIndex()) {
        val raw = item.initializedName()
        if (raw != null) {
            if (raw != "_" && raw !in indexByRawName) {
                val cIdx = constItems.size
                constIndices += idx
                constItems += item
                indexByRawName[raw] = cIdx
                val ktConst = KotlinNamingPolicy.Default.toConstIdentifier(raw)
                if (ktConst != raw && ktConst !in indexByRawName) {
                    indexByRawName[ktConst] = cIdx
                }
            }
        }
    }
    if (constItems.size <= 1) return items

    val hasCall = BooleanArray(constItems.size)
    val deps = Array(constItems.size) { mutableListOf<Int>() }
    for ((cIdx, cItem) in constItems.withIndex()) {
        val collector =
            object : Visit() {
                override fun visitExprCall(e: Expr.Call) {
                    hasCall[cIdx] = true
                    super.visitExprCall(e)
                }

                override fun visitExprMethodCall(e: Expr.MethodCall) {
                    hasCall[cIdx] = true
                    super.visitExprMethodCall(e)
                }

                override fun visitPath(p: Path) {
                    p.lastCleanIdent()?.let(::addDependency)
                    super.visitPath(p)
                }

                /** `assert!(A == B)` reads the constants that its tokens name. */
                override fun visitMacro(m: Macro) {
                    indexByRawName.keys.filter { m.tokens.hasAnyIdent(setOf(it)) }.forEach(::addDependency)
                    super.visitMacro(m)
                }

                private fun addDependency(raw: String) {
                    val depIdx = indexByRawName[raw] ?: indexByRawName[KotlinNamingPolicy.Default.toConstIdentifier(raw)]
                    if (depIdx != null && depIdx != cIdx) deps[cIdx] += depIdx
                }
            }
        cItem.initializer()?.let(collector::visitExpr)
    }

    val state = IntArray(constItems.size)
    val orderedConsts = ArrayList<Item>(constItems.size)
    fun dfs(u: Int) {
        state[u] = 1
        for (v in deps[u]) {
            if (state[v] == 0) dfs(v)
        }
        state[u] = 2
        orderedConsts += constItems[u]
    }
    for (i in constItems.indices) {
        if (!hasCall[i] && state[i] == 0) dfs(i)
    }
    for (i in constItems.indices) {
        if (state[i] == 0) dfs(i)
    }
    // What a check reads can be in a file that reads the constants of this one.
    orderedConsts.sortBy { it.isCheck() }

    val result = items.toMutableList()
    for ((slotIdx, targetPos) in constIndices.withIndex()) {
        result[targetPos] = orderedConsts[slotIdx]
    }
    return result
}
