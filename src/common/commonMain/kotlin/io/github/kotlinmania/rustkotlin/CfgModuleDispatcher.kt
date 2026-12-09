package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Ident
import io.github.kotlinmania.procmacro2.TokenStream
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Fields
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.FnArg
import io.github.kotlinmania.syn.GenericArgument
import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.TypeParamBound
import io.github.kotlinmania.syn.Visibility

internal data class CfgModuleDispatcher(
    val alias: String?,
    val types: List<UseLeaf>,
    val functions: Set<String>,
    val typeApis: Map<String, CfgDispatcherTypeApi> = emptyMap(),
    val constants: Map<UseLeaf, SynType> = emptyMap(),
    val targets: List<CfgModuleTarget> = emptyList(),
    val refinedPosixBackendPath: String? = null,
    val constantActualPaths: Map<UseLeaf, String> = emptyMap(),
    val forwardedFunctions: Map<UseLeaf, CfgDispatcherFunction> = emptyMap(),
    val typeActualPaths: Map<CfgTargetProfile, Map<UseLeaf, List<String>>> = emptyMap(),
    val constantBackendPaths: Map<CfgTargetProfile, Map<UseLeaf, List<String>>> = emptyMap(),
    val inlineSelectorModName: String? = null,
    val forwardedExtensionMethods: List<CfgDispatcherExtensionMethod> = emptyList(),
) {
    val typeNames: Set<String> = types.mapTo(linkedSetOf()) { rustTypeIdentToKotlin(it.alias ?: it.segments.last()) }
}

internal data class CfgDispatcherExtensionMethod(
    val ownerType: String,
    val member: CfgDispatcherMember,
    val isCompanion: Boolean,
    val actualBackendModulePaths: Map<CfgTargetProfile, List<String>?> = emptyMap(),
)

internal data class CfgDispatcherFunction(
    val declaration: Item.Fn,
    val actualPaths: Map<CfgTargetProfile, List<String>>,
    val platformParamGuards: Map<CfgTargetProfile, Map<Int, SynType>> = emptyMap(),
)

internal data class CfgDispatcherTypeApi(
    val methods: List<CfgDispatcherMember> = emptyList(),
    val constants: List<ImplItem.Const> = emptyList(),
    val superTraits: Set<String> = emptySet(),
    val unitEnumVariants: Set<String> = emptySet(),
)

internal data class CfgDispatcherMember(
    val method: ImplItem.Fn,
    val implGenerics: Generics,
    val isPublic: Boolean = method.vis is Visibility.Public,
    val declaredOwner: String? = null,
)

internal data class CfgModuleTarget(
    val name: String,
    val sourceRoot: String,
    val profile: CfgTargetProfile,
)

internal fun cfgModuleDispatcherTargets(base: CfgTargetProfile): List<CfgModuleTarget> =
    listOf(
        CfgModuleTarget(
            "Posix",
            "src/native/posix/posixMain",
            base.copy(targetFamilies = setOf("unix")),
        ),
        CfgModuleTarget(
            "Mingw",
            "src/native/mingw/mingwMain",
            base.copy(
                targetOs = "windows",
                targetArch = "x86_64",
                targetVendor = "pc",
                targetEnv = "gnu",
                targetFamilies = setOf("windows"),
            ),
        ),
        CfgModuleTarget(
            "WasmWasi",
            "src/js/wasm/wasmWasiMain",
            base.copy(targetOs = "wasi", targetArch = "wasm32", targetEnv = "p1", targetFamilies = setOf("wasm"), pointerWidth = 32),
        ),
        CfgModuleTarget(
            "Web",
            "src/js/webMain",
            base.copy(
                targetOs = "unknown",
                targetArch = "wasm32",
                targetVendor = "unknown",
                targetEnv = "",
                targetFamilies = setOf("wasm"),
                pointerWidth = 32,
            ),
        ),
    )

internal fun vendorSpecificPosixTargets(posix: CfgTargetProfile): List<CfgModuleTarget> =
    listOf(
        CfgModuleTarget("Apple", "src/apple/appleMain", posix.copy(targetVendor = "apple")),
        CfgModuleTarget("Linux", "src/native/linux/linuxMain", posix.copy(targetVendor = "unknown", targetOs = "linux", targetEnv = "gnu")),
        CfgModuleTarget("AndroidNative", "src/android/native/androidNativeMain", posix.copy(targetVendor = "unknown", targetOs = "android", targetEnv = "")),
    )

internal sealed interface CfgModuleEmission {
    val dispatcher: CfgModuleDispatcher

    data class Common(
        override val dispatcher: CfgModuleDispatcher,
    ) : CfgModuleEmission

    data class Actual(
        override val dispatcher: CfgModuleDispatcher,
    ) : CfgModuleEmission
}

private data class DispatcherBackend(
    val module: String,
    val alias: String?,
    val exports: List<UseLeaf> = emptyList(),
    val inlineItems: List<Item>? = null,
)

/** Recognize a Rust module that exposes the API of a cfg-selected backend. */
internal fun findCfgModuleDispatcher(
    file: File,
    moduleRelativePath: String? = null,
    baseProfile: CfgTargetProfile = CfgTargetProfile(),
    readModuleSource: (String) -> String? = { null },
    canRefineBackend: (String) -> Boolean = { false },
): CfgModuleDispatcher? {
    val topLevelSelector =
        file.items.filterIsInstance<Item.Macro>().singleOrNull { it.mac.path.isIdent("cfg_select") }
    val inlineSelectorMod: Pair<Item.Mod, Item.Macro>? =
        if (topLevelSelector == null) {
            file.items
                .filterIsInstance<Item.Mod>()
                .mapNotNull { modItem ->
                    val inlineItems = (modItem.content as? ModContent.Inline)?.items ?: return@mapNotNull null
                    val modSel =
                        inlineItems.filterIsInstance<Item.Macro>().singleOrNull { it.mac.path.isIdent("cfg_select") }
                            ?: return@mapNotNull null
                    if (inlineItems.any { it !== modSel && it !is Item.Use && it !is Item.Mod }) return@mapNotNull null
                    modItem to modSel
                }.singleOrNull()
        } else {
            null
        }
    val selector = topLevelSelector ?: inlineSelectorMod?.second ?: return null
    val inlineSelectorModName = inlineSelectorMod?.first?.ident?.cleanIdent()
    if (file.items.any {
            it !== selector &&
                it !== inlineSelectorMod?.first &&
                it !is Item.Use &&
                it !is Item.Fn &&
                !(it is Item.Macro && it.mac.path.isIdent("macro_rules")) &&
                (it !is Item.Mod || it.content is ModContent.Inline)
        }
    ) {
        return null
    }
    val selectorTokens = selector.mac.tokens.toList()
    val arms = parseCfgSelectArms(selectorTokens) ?: return null
    if (arms.size < 2) return null
    val nonWildcardArms = if (arms.last().predicateTokens == null) arms.dropLast(1) else arms
    if (nonWildcardArms.any { arm -> !isPlatformCfgPredicate(arm.predicateTokens.orEmpty()) }) return null

    val modulePath =
        moduleRelativePath
            ?.substringBeforeLast('/', missingDelimiterValue = "")
            ?.split('/')
            ?.filter(String::isNotEmpty)
            .orEmpty()
    val selectorModulePath =
        if (inlineSelectorModName != null) modulePath + inlineSelectorModName else modulePath
    val explicitUses = file.items.filterIsInstance<Item.Use>().filter { it.vis is Visibility.Public }
    val explicitUseRoots = explicitUses.flatMap(::moduleUseLeaves).mapTo(hashSetOf()) { it.segments.first() }
    val inlineReexportedNames =
        if (inlineSelectorModName != null) {
            explicitUses
                .filterNot(::itemHasDocOnlyCfg)
                .flatMap(::moduleUseLeaves)
                .filter { it.segments.size == 2 && it.segments.first() == inlineSelectorModName && it.segments.last() != "*" }
                .mapTo(hashSetOf()) { it.segments.last() }
                .takeIf { it.isNotEmpty() }
                ?: return null
        } else {
            null
        }
    fun selectBackend(target: CfgModuleTarget): DispatcherBackend? =
        withDispatcherProfile(target.profile, selectorModulePath) {
            val body = selectActiveCfgSelectBodies(selectorTokens)?.singleOrNull() ?: return@withDispatcherProfile null
            dispatcherArmBackend(body, explicitUseRoots)
        }

    val backends =
        cfgModuleDispatcherTargets(baseProfile).map { target ->
            target to (selectBackend(target) ?: return null)
        }
    val (posix, posixBackend) = backends.first { it.first.name == "Posix" }
    val backendStem = (selectorModulePath + posixBackend.module).joinToString("/")
    val vendorSpecificBackend =
        listOf("$backendStem.rs", "$backendStem/mod.rs").firstOrNull { path ->
            canRefineBackend(path) && readModuleSource(path)?.let(::hasAppleVendorCfg) == true
        }
    val vendorBackends =
        vendorSpecificBackend?.let { _ ->
            val candidates = vendorSpecificPosixTargets(posix.profile).map { target -> target to selectBackend(target) }
            candidates
                .takeIf { lanes -> lanes.all { (_, selected) -> selected == posixBackend } }
                ?.map { (target, selected) -> target to requireNotNull(selected) }
        }
    val selectedBackends =
        if (vendorBackends == null) {
            backends
        } else {
            backends.flatMap { pair -> if (pair.first == posix) vendorBackends else listOf(pair) }
        }
    val aliases = selectedBackends.map { it.second }
    val bindingNames = aliases.map { it.alias }.distinct()
    if (bindingNames.size != 1 || aliases.map { it.module }.distinct().size < 2) return null
    val alias = bindingNames.single()
    val sourceFunctions =
        file.items
            .filterIsInstance<Item.Fn>()
            .filter { it.vis !is Visibility.Inherited }
            .groupBy { it.sig.cleanFnName() }
    val sourcesByTarget =
        selectedBackends.associate { (target, backend) ->
            val path = selectorModulePath + backend.module
            val inlineModules = backend.inlineItems?.let { mapOf(path to it) }.orEmpty()
            target.profile to (DispatcherTypeSources(readModuleSource, target.profile, inlineModules) to path)
        }
    val backendsByProfile = selectedBackends.associate { (target, backend) -> target.profile to backend }
    val exportsByTarget =
        sourcesByTarget.mapValues { (profile, provider) ->
            withDispatcherProfile(profile, selectorModulePath) {
                val rawExports =
                    if (alias == null) {
                        val (sources, path) = provider
                        backendsByProfile.getValue(profile).exports.flatMap { leaf ->
                            if (leaf.segments.last() == "*") {
                                sources.exportedNames(path).map { UseLeaf(listOf(it), alias = null, isSelfImport = false) }
                            } else {
                                listOf(leaf.copy(segments = leaf.segments.drop(1)))
                            }
                        }
                    } else {
                        explicitUses
                            .filterNot(::itemHasDocOnlyCfg)
                            .flatMap(::moduleUseLeaves)
                            .filter { it.segments.size == 2 && it.segments.first() == alias && it.segments.last() != "*" }
                    }
                if (inlineReexportedNames != null) {
                    rawExports.filter { (it.alias ?: it.segments.last()) in inlineReexportedNames }
                } else {
                    rawExports
                }
            }
        }
    val exports = exportsByTarget.values.flatten().distinct()
    val shadowed = exports.mapTo(hashSetOf()) { it.segments.last() }
    val functions =
        sourceFunctions
            .filterValues { declarations ->
                sourcesByTarget.keys.all { profile ->
                    withDispatcherProfile(profile, modulePath) { declarations.count { !itemHasDocOnlyCfg(it) } == 1 }
                }
            }.keys
            .toMutableSet()
    val constants = linkedMapOf<UseLeaf, SynType>()
    val constantBackendPaths = linkedMapOf<CfgTargetProfile, MutableMap<UseLeaf, List<String>>>()
    val types = mutableListOf<UseLeaf>()
    val forwardedFunctions = linkedMapOf<UseLeaf, CfgDispatcherFunction>()
    for (leaf in exports) {
        val name = leaf.segments.last()
        val exposed = exportsByTarget.filterValues { leaf in it }.keys
        val localName = leaf.alias ?: name
        val localDeclarations = sourceFunctions[localName].orEmpty()
        val functionSources =
            sourcesByTarget.mapValues { (profile, provider) ->
                val (sources, path) = provider
                val local =
                    withDispatcherProfile(profile, modulePath) {
                        localDeclarations.singleOrNull { !itemHasDocOnlyCfg(it) }
                    }
                if (local != null) {
                    CfgDispatcherFunctionSource(local, null)
                } else if (profile in exposed) {
                    sources.findFunction(path, name, shadowed)
                } else {
                    null
                }
            }
        val prototype = functionSources.values.first()?.declaration
        if (prototype != null && functionSources.values.all { it?.declaration?.sig?.dispatcherSignatureKey() == prototype.sig.dispatcherSignatureKey() }) {
            val actuals = functionSources.mapNotNull { (profile, source) -> source?.path?.let { profile to it } }.toMap()
            if (actuals.isNotEmpty()) {
                forwardedFunctions[leaf] = CfgDispatcherFunction(prototype, actuals)
                functions += localName
                continue
            }
        } else if (prototype != null && exposed.size == sourcesByTarget.size) {
            tryBuildPlatformPolymorphicDispatcherFunction(functionSources)?.let { polyFn ->
                forwardedFunctions[leaf] = polyFn
                functions += localName
                continue
            }
        }
        if (exposed.size != sourcesByTarget.size || functionSources.values.any { it != null }) continue
        val declarations =
            sourcesByTarget.mapValues { (_, provider) ->
                val (sources, path) = provider
                sources.findConstant(path, name, shadowed)
            }
        val commonType = declarations.values.first()?.type
        if (commonType != null && declarations.values.all { it?.type?.toTokenStream()?.toString() == commonType.toTokenStream().toString() }) {
            constants[leaf] = commonType
            for ((profile, source) in declarations) {
                constantBackendPaths.getOrPut(profile) { linkedMapOf() }[leaf] = requireNotNull(source).path
            }
        } else if (declarations.values.all { it == null } &&
            (
                (alias != null && name.firstOrNull()?.isUpperCase() == true) ||
                    sourcesByTarget.values.all { (sources, path) -> sources.findTypePath(path, name) != null }
            )
        ) {
            types += leaf
        }
    }
    if (types.isEmpty() && functions.isEmpty() && constants.isEmpty() && forwardedFunctions.isEmpty()) return null
    val typeApis =
        types.associate { leaf ->
            val name = leaf.segments.last()
            name to
                matchingDispatcherTypeApis(
                    sourcesByTarget.values.map { (sources, path) ->
                        sources.findTypeApi(path, name, dispatcherTypeNames = shadowed)
                    },
                )
        }
    val underlyingToDispatcherByTarget =
        sourcesByTarget.mapValues { (_, provider) ->
            val (sources, path) = provider
            buildMap {
                for (leaf in types) {
                    val dispatcherType = leaf.segments.last()
                    val underlying = sources.resolveUnderlyingTypeName(path, dispatcherType)
                    if (underlying != null && underlying != dispatcherType && underlying !in shadowed) {
                        put(underlying, dispatcherType)
                    }
                }
            }
        }
    val forwardedExtensionMethods =
        buildList {
            for (leaf in types) {
                val typeName = leaf.segments.last()
                val existingMemberKeys = typeApis[typeName]?.methods.orEmpty().mapTo(hashSetOf(), CfgDispatcherMember::key)
                val candidatesByProfile =
                    sourcesByTarget.mapValues { (profile, provider) ->
                        val (sources, path) = provider
                        sources.findExtensionMethodCandidates(
                            path = path,
                            type = typeName,
                            dispatcherTypeNames = shadowed,
                            underlyingToDispatcher = underlyingToDispatcherByTarget[profile].orEmpty(),
                        )
                    }
                val firstEntries = candidatesByProfile.values.firstOrNull().orEmpty()
                val remainingKeyMaps =
                    candidatesByProfile.values.drop(1).map { entries ->
                        entries.associateBy { it.first.key() }
                    }
                val seenKeys = hashSetOf<DispatcherMemberKey>()
                for ((member, _) in firstEntries) {
                    val key = member.key()
                    if (key in existingMemberKeys || !seenKeys.add(key)) continue
                    if (remainingKeyMaps.all { key in it }) {
                        val backendPaths =
                            candidatesByProfile.mapValues { (_, entries) ->
                                entries.firstOrNull { it.first.key() == key }?.second
                            }
                        val hasSiblingExtension = backendPaths.values.any { it != null }
                        val isAliasNormalizedFrom = !member.method.sig.hasSelfReceiver() && member.method.sig.cleanFnName() == "from"
                        if (hasSiblingExtension || isAliasNormalizedFrom) {
                            add(
                                CfgDispatcherExtensionMethod(
                                    ownerType = leaf.alias ?: typeName,
                                    member = member,
                                    isCompanion = !member.method.sig.hasSelfReceiver(),
                                    actualBackendModulePaths = backendPaths,
                                ),
                            )
                        }
                    }
                }
            }
        }
    val typeActualPaths =
        sourcesByTarget.mapValues { (_, provider) ->
            val (sources, path) = provider
            types
                .mapNotNull { leaf ->
                    sources.findTypePath(path, leaf.segments.last())?.let { leaf to it }
                }.toMap()
        }
    return CfgModuleDispatcher(
        alias,
        types,
        functions,
        typeApis,
        constants,
        targets = selectedBackends.map { it.first },
        refinedPosixBackendPath = vendorSpecificBackend.takeIf { vendorBackends != null },
        forwardedFunctions = forwardedFunctions,
        typeActualPaths = typeActualPaths,
        constantBackendPaths = constantBackendPaths,
        inlineSelectorModName = inlineSelectorModName,
        forwardedExtensionMethods = forwardedExtensionMethods,
    )
}

private fun dispatcherArmBackend(tokens: List<TokenTree>, explicitUseRoots: Set<String>): DispatcherBackend? {
    val parsed = SynAstFragmentParser.parseNormalizedFile(TokenStream.fromTokenTrees(tokens)) ?: return null
    val modules = parsed.items.filterIsInstance<Item.Mod>().associateBy { it.ident.cleanIdent() }
    val uses = parsed.items.filterIsInstance<Item.Use>()
    val alias =
        uses.flatMap(::moduleUseLeaves).singleOrNull { leaf ->
            leaf.alias != null && leaf.segments.size == 1 && leaf.segments.single() in modules
        }
    if (alias != null) return DispatcherBackend(alias.segments.single(), alias.alias)
    val inline =
        modules.entries.singleOrNull { (name, module) ->
            name in explicitUseRoots && (module.content as? ModContent.Inline)?.items?.all { it is Item.Use } == true
        }
    if (inline != null) {
        val content = inline.value.content as ModContent.Inline
        return DispatcherBackend(inline.key, inline.key, inlineItems = content.items)
    }
    val forwards =
        uses
            .filter { it.vis is Visibility.Public }
            .flatMap(::moduleUseLeaves)
            .filter { it.segments.size == 2 && it.segments.first() in modules }
            .groupBy { it.segments.first() }
    return forwards.entries.singleOrNull()?.let { (module, exports) ->
        DispatcherBackend(module, alias = null, exports = exports)
    }
}

private inline fun <T> withDispatcherProfile(profile: CfgTargetProfile, modulePath: List<String>, block: () -> T): T {
    val previousProfile = TranslationSession.cfgTargetProfile
    val previousPath = TranslationSession.currentRelativeSourceDir
    TranslationSession.cfgTargetProfile = profile
    TranslationSession.currentRelativeSourceDir = modulePath.joinToString("/")
    return try {
        block()
    } finally {
        TranslationSession.cfgTargetProfile = previousProfile
        TranslationSession.currentRelativeSourceDir = previousPath
    }
}

private data class CfgDispatcherFunctionSource(
    val declaration: Item.Fn,
    val path: List<String>?,
)
private data class CfgDispatcherConstantSource(
    val type: SynType,
    val path: List<String>,
)

private class DispatcherTypeSources(
    private val readModuleSource: (String) -> String?,
    private val profile: CfgTargetProfile,
    private val inlineModules: Map<List<String>, List<Item>>,
) {
    private val modules = mutableMapOf<List<String>, File?>()
    private val importsByModule = mutableMapOf<List<String>, SignatureUseAliases>()

    fun exportedNames(path: List<String>, visited: Set<List<String>> = emptySet()): Set<String> {
        if (path in visited) return emptySet()
        val items = activeItems(path)
        return buildSet {
            items.mapNotNullTo(this, ::dispatcherSymbolName)
            for (leaf in publishedUseLeaves(items)) {
                if (leaf.segments.last() == "*") {
                    resolveDispatcherTypePath(path, leaf.segments.dropLast(1))?.let { target ->
                        addAll(exportedNames(target, visited + setOf(path)))
                    }
                } else if (!leaf.isSelfImport) {
                    add((leaf.alias ?: leaf.segments.last()).removePrefix("r#"))
                }
            }
        }
    }

    fun findFunction(path: List<String>, name: String, shadowed: Set<String>): CfgDispatcherFunctionSource? =
        findExport(path, name) { items, owner, symbol ->
            items
                .filterIsInstance<Item.Fn>()
                .firstOrNull {
                    it.sig.cleanFnName() == symbol && it.vis !is Visibility.Inherited
                }?.let { item ->
                    val sig = signatureImports(owner, items).qualify(item.sig, shadowed, qualifyImportedTypes = true)
                    CfgDispatcherFunctionSource(item.copy(sig = sig), owner + symbol)
                }
        }

    fun findTypePath(path: List<String>, name: String): List<String>? =
        findExport(path, name) { items, owner, symbol ->
            (owner + symbol).takeIf { items.any { item -> item.isDispatcherType(symbol) } }
        }

    fun findConstant(path: List<String>, name: String, shadowed: Set<String>): CfgDispatcherConstantSource? =
        findExport(path, name) { items, owner, symbol ->
            items.filterIsInstance<Item.Const>().firstOrNull { it.ident.cleanIdent() == symbol }?.let { declaration ->
                CfgDispatcherConstantSource(signatureImports(owner, items).qualifyType(declaration.ty, shadowed), owner + symbol)
            }
        }

    private fun <T : Any> findExport(
        path: List<String>,
        name: String,
        visited: Set<Pair<List<String>, String>> = emptySet(),
        declaration: (List<Item>, List<String>, String) -> T?,
    ): T? {
        if ((path to name) in visited) return null
        val items = activeItems(path)
        declaration(items, path, name)?.let { return it }
        return reexportTargets(items, path, name)
            .mapNotNull { (target, symbol) ->
                findExport(target, symbol, visited + (path to name), declaration)
            }.distinct()
            .singleOrNull()
    }

    private fun resolveModulePath(
        path: List<String>,
        visited: Set<List<String>> = emptySet(),
    ): List<String> {
        if (path.isEmpty() || path in visited) return path
        if (path in inlineModules) return path
        if (modules.getOrPut(path) { loadModule(path) } != null) return path
        if (path.size < 2) return path
        val nextVisited = visited + setOf(path)
        val parentPath = resolveModulePath(path.dropLast(1), nextVisited)
        val parentItems = rawActiveItems(parentPath)
        val leafName = path.last()
        for ((reexportMod, targetName) in reexportTargets(parentItems, parentPath, leafName)) {
            val candidate = reexportMod + targetName
            if (candidate in visited) continue
            val resolved = resolveModulePath(candidate, nextVisited)
            if (resolved in inlineModules || modules.getOrPut(resolved) { loadModule(resolved) } != null) {
                return resolved
            }
        }
        return path
    }

    private fun rawActiveItems(path: List<String>): List<Item> {
        val items = inlineModules[path] ?: modules.getOrPut(path) { loadModule(path) }?.items.orEmpty()
        return items.filterNot(::itemHasDocOnlyCfg)
    }

    private fun activeItems(path: List<String>): List<Item> =
        withDispatcherProfile(profile, path) {
            rawActiveItems(resolveModulePath(path))
        }

    private fun signatureImports(path: List<String>, items: List<Item>): SignatureUseAliases =
        importsByModule.getOrPut(path) {
            val imports =
                items
                    .filterIsInstance<Item.Use>()
                    .flatMap(::moduleUseLeaves)
                    .filter { it.segments.last() != "*" && it.alias != "_" }
                    .groupBy({ (it.alias ?: it.segments.last()).removePrefix("r#") }) { leaf ->
                        if (leaf.segments.first() in setOf("self", "super")) {
                            resolveDispatcherTypePath(path, leaf.segments)?.let { listOf("crate") + it }
                        } else {
                            leaf.segments
                        }
                    }.mapNotNull { (name, paths) ->
                        paths
                            .filterNotNull()
                            .distinct()
                            .singleOrNull()
                            ?.let { name to it }
                    }.toMap()
            SignatureUseAliases(imports)
        }

    private fun reexportTargets(items: List<Item>, path: List<String>, name: String): List<Pair<List<String>, String>> {
        val imports = items.filterIsInstance<Item.Use>().flatMap(::moduleUseLeaves)
        return publishedUseLeaves(items)
            .mapNotNull { leaf ->
                val symbol = leaf.segments.last()
                if (leaf.segments.size < 2 || (symbol != "*" && (leaf.alias ?: symbol) != name)) return@mapNotNull null
                val module = leaf.segments.dropLast(1)
                val alias = imports.singleOrNull { it.alias == module.first() }
                val target = if (alias == null) module else alias.segments + module.drop(1)
                resolveDispatcherTypePath(path, target)?.let { it to if (symbol == "*") name else symbol }
            }.distinct()
    }

    private fun publishedUseLeaves(items: List<Item>): List<UseLeaf> =
        items.filterIsInstance<Item.Use>().filter { it.vis !is Visibility.Inherited }.flatMap(::moduleUseLeaves)

    private fun Item.isDispatcherType(name: String): Boolean =
        when (this) {
            is Item.Struct, is Item.Enum, is Item.ItemType -> dispatcherSymbolName(this) == name
            else -> false
        }

    fun findTypeApi(
        path: List<String>,
        type: String,
        dispatcherTypeNames: Set<String>,
        visited: Set<Pair<List<String>, String>> = emptySet(),
    ): CfgDispatcherTypeApi =
        withDispatcherProfile(profile, path) {
            if ((path to type) in visited) return@withDispatcherProfile CfgDispatcherTypeApi()
            val activeItems = activeItems(path)
            val declaresType =
                activeItems.any {
                    (it is Item.Struct && it.ident.cleanIdent() == type) ||
                        (it is Item.Enum && it.ident.cleanIdent() == type)
                }
            if (declaresType) {
                val signatureImports = signatureImports(path, activeItems)
                val owners =
                    activeItems.filterIsInstance<Item.Impl>().filter { impl ->
                        (unwrapSynType(impl.selfType) as? SynType.Path)?.path?.lastCleanIdent() == type
                    }
                val superTraits = linkedSetOf<String>()
                for (impl in owners) {
                    val traitLast = impl.traitPath?.path?.lastCleanIdent() ?: continue
                    if (traitLast == "Read" || traitLast == "Write" || traitLast == "Error") {
                        superTraits += traitLast
                    } else if (traitLast == "Iterator" && impl.usesStdlibIterator(activeItems)) {
                        superTraits += "Iterable"
                    }
                }
                val methods =
                    buildList {
                        for (impl in owners) {
                            val iteratorImpl = impl.usesStdlibIterator(activeItems)
                            val commonTraitImpl = impl.usesStdlibDispatcherCommonTrait(activeItems)
                            val shadowed = dispatcherTypeNames + impl.generics.typeParamIdentNames()
                            for (member in impl.items.filterIsInstance<ImplItem.Fn>().filterNot(::implItemHasDocOnlyCfg)) {
                                val fnName = member.sig.cleanFnName()
                                val isPublic =
                                    when {
                                        impl.traitPath == null && member.vis !is Visibility.Inherited -> member.vis is Visibility.Public
                                        iteratorImpl &&
                                            fnName in
                                            setOf("next", "size_hint", "advance_by", "try_fold", "next_chunk", "next_back", "advance_back_by", "len") -> true
                                        commonTraitImpl == "Default" && fnName == "default" -> true
                                        commonTraitImpl == "From" && fnName == "from" -> true
                                        commonTraitImpl == "Display" && fnName == "fmt" -> true
                                        else -> continue
                                    }
                                val method = member.copy(sig = signatureImports.qualify(member.sig, shadowed, qualifyImportedTypes = true))
                                add(CfgDispatcherMember(method, impl.generics, isPublic, declaredOwner = type))
                            }
                        }
                        val hasDefault = any { it.method.sig.cleanFnName() == "default" && !it.method.sig.hasSelfReceiver() }
                        val derivesDefault =
                            !hasDefault &&
                                activeItems
                                    .filterIsInstance<Item.Struct>()
                                    .any { st -> st.ident.cleanIdent() == type && hasDeriveTrait(st.attrs, "Default") }
                        if (derivesDefault) {
                            synthesizedDefaultDispatcherMember(type)?.let(::add)
                        }
                        val hasSizeHint = any { it.method.sig.cleanFnName() == "size_hint" && it.method.sig.hasSelfReceiver() }
                        if (!hasSizeHint && "Iterable" in superTraits) {
                            synthesizedSizeHintDispatcherMember(type)?.let(::add)
                        }
                    }
                val constants =
                    owners.filter { it.traitPath == null }.flatMap { impl ->
                        impl.items
                            .filterIsInstance<ImplItem.Const>()
                            .filter { constant ->
                                constant.vis !is Visibility.Inherited && !implItemHasDocOnlyCfg(constant)
                            }.map { constant ->
                                val shadowed = dispatcherTypeNames + impl.generics.typeParamIdentNames()
                                constant.copy(ty = signatureImports.qualifyType(constant.ty, shadowed))
                            }
                    }
                val unitEnumVariants =
                    activeItems
                        .filterIsInstance<Item.Enum>()
                        .firstOrNull { it.ident.cleanIdent() == type }
                        ?.variants
                        ?.toList()
                        ?.filter { !isDocOnlyCfgAttribute(it.attrs) && it.fields is Fields.Unit }
                        ?.mapTo(linkedSetOf()) { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
                        .orEmpty()
                return@withDispatcherProfile CfgDispatcherTypeApi(methods, constants, superTraits, unitEnumVariants)
            }
            val typeAlias = activeItems.filterIsInstance<Item.ItemType>().firstOrNull { it.ident.cleanIdent() == type }
            val aliasImports = signatureImports(path, activeItems)
            val aliasedType = typeAlias?.let { aliasImports.qualifyType(it.ty) } as? SynType.Path
            val shadowedForAlias = dispatcherTypeNames + (typeAlias?.generics?.typeParamIdentNames().orEmpty())
            aliasedType?.let { mapPath ->
                extractIterMapItemSynType(mapPath)?.let { rawItemTy ->
                    val qualifiedItem = aliasImports.qualifyType(rawItemTy, shadowedForAlias)
                    val synth = synthesizedIteratorDispatcherMembers(type, qualifiedItem)
                    if (synth.isNotEmpty()) {
                        return@withDispatcherProfile CfgDispatcherTypeApi(methods = synth)
                    }
                }
            }
            val aliasSegments = aliasedType?.path?.cleanIdentStrings().orEmpty()
            val aliasTarget =
                if (aliasSegments.isEmpty()) {
                    null
                } else if (aliasSegments.size == 1) {
                    path to aliasSegments.single()
                } else {
                    resolveDispatcherTypePath(path, aliasSegments.dropLast(1))?.let { it to aliasSegments.last() }
                }
            val next = listOfNotNull(aliasTarget) + reexportTargets(activeItems, path, type)
            matchingDispatcherTypeApis(
                next.distinct().map { (nextPath, rawType) ->
                    findTypeApi(nextPath, rawType, dispatcherTypeNames, visited + (path to type))
                },
            )
        }

    fun resolveUnderlyingTypeName(
        path: List<String>,
        type: String,
        visited: Set<Pair<List<String>, String>> = emptySet(),
    ): String? =
        withDispatcherProfile(profile, path) {
            if ((path to type) in visited) return@withDispatcherProfile null
            val activeItems = activeItems(path)
            if (activeItems.any { (it is Item.Struct && it.ident.cleanIdent() == type) || (it is Item.Enum && it.ident.cleanIdent() == type) }) {
                return@withDispatcherProfile type
            }
            val typeAlias = activeItems.filterIsInstance<Item.ItemType>().firstOrNull { it.ident.cleanIdent() == type }
            val aliasImports = signatureImports(path, activeItems)
            val aliasedType = typeAlias?.let { aliasImports.qualifyType(it.ty) } as? SynType.Path
            val aliasSegments = aliasedType?.path?.cleanIdentStrings().orEmpty()
            val aliasTarget =
                if (aliasSegments.isEmpty()) {
                    null
                } else if (aliasSegments.size == 1) {
                    path to aliasSegments.single()
                } else {
                    resolveDispatcherTypePath(path, aliasSegments.dropLast(1))?.let { it to aliasSegments.last() }
                }
            val next = listOfNotNull(aliasTarget) + reexportTargets(activeItems, path, type)
            for ((nextPath, rawType) in next.distinct()) {
                resolveUnderlyingTypeName(nextPath, rawType, visited + (path to type))?.let { return@withDispatcherProfile it }
            }
            aliasSegments.lastOrNull()
        }

    fun findExtensionMethodCandidates(
        path: List<String>,
        type: String,
        dispatcherTypeNames: Set<String>,
        underlyingToDispatcher: Map<String, String>,
    ): List<Pair<CfgDispatcherMember, List<String>?>> =
        withDispatcherProfile(profile, path) {
            val out = mutableListOf<Pair<CfgDispatcherMember, List<String>?>>()
            val typeApi = findTypeApi(path, type, dispatcherTypeNames)
            for (member in typeApi.methods) {
                out += member to null
                if (!member.method.sig.hasSelfReceiver() && member.method.sig.cleanFnName() == "from") {
                    val typedArgs =
                        member.method.sig.inputs
                            .toList()
                            .filterIsInstance<FnArg.Typed>()
                    if (typedArgs.size == 1) {
                        val paramLast = (unwrapSynType(typedArgs[0].patType.ty) as? SynType.Path)?.path?.lastCleanIdent()
                        val mappedDispatcher = paramLast?.let { underlyingToDispatcher[it] }
                        if (mappedDispatcher != null) {
                            synthesizedFromDispatcherMember(type, mappedDispatcher)?.let { out += it to null }
                        }
                    }
                }
            }
            val ownerModulePath = findTypePath(path, type)?.dropLast(1)
            val branchItems = activeItems(path)
            for (modItem in branchItems.filterIsInstance<Item.Mod>()) {
                val modName = modItem.ident.cleanIdent()
                if (modName.isEmpty()) continue
                val siblingPath = path + modName
                if (siblingPath == ownerModulePath) continue
                val siblingItems = activeItems(siblingPath)
                val sigImports = signatureImports(siblingPath, siblingItems)
                for (impl in siblingItems.filterIsInstance<Item.Impl>()) {
                    if (impl.traitPath != null) continue
                    val implTarget = (unwrapSynType(impl.selfType) as? SynType.Path)?.path?.lastCleanIdent()
                    if (implTarget != type) continue
                    val shadowed = dispatcherTypeNames + impl.generics.typeParamIdentNames()
                    for (member in impl.items.filterIsInstance<ImplItem.Fn>().filterNot(::implItemHasDocOnlyCfg)) {
                        if (member.vis is Visibility.Inherited || !member.sig.hasSelfReceiver()) continue
                        val qualified = member.copy(sig = sigImports.qualify(member.sig, shadowed, qualifyImportedTypes = true))
                        out += CfgDispatcherMember(qualified, impl.generics, isPublic = member.vis is Visibility.Public, declaredOwner = type) to siblingPath
                    }
                }
            }
            out
        }

    private fun loadModule(path: List<String>): File? {
        val pathText = path.joinToString("/")
        val source = if (path.isEmpty()) readModuleSource("lib.rs") else readModuleSource("$pathText.rs") ?: readModuleSource("$pathText/mod.rs")
        if (source == null) return null
        val ancestorMacroSources =
            buildList {
                readModuleSource("lib.rs")?.takeIf { "macro_rules" in it || "macro " in it }?.let(::add)
                for (depth in 1 until path.size) {
                    val modRel = "${path.take(depth).joinToString("/")}/mod.rs"
                    readModuleSource(modRel)?.takeIf { "macro_rules" in it || "macro " in it }?.let(::add)
                }
            }
        return expandFileMacroRules(recognizeRust(source).file, crateMacroSources = ancestorMacroSources).file
    }
}

private fun dispatcherSymbolName(item: Item): String? =
    when (item) {
        is Item.Fn -> item.sig.cleanFnName().takeIf { item.vis !is Visibility.Inherited }
        is Item.Struct -> item.ident.cleanIdent().takeIf { item.vis !is Visibility.Inherited }
        is Item.Enum -> item.ident.cleanIdent().takeIf { item.vis !is Visibility.Inherited }
        is Item.ItemType -> item.ident.cleanIdent().takeIf { item.vis !is Visibility.Inherited }
        is Item.Const -> item.ident.cleanIdent().takeIf { item.vis !is Visibility.Inherited }
        else -> null
    }

private data class DispatcherSignatureKey(
    val parameters: List<String>,
    val result: String?,
    val generics: String,
    val where: String?,
)

private fun Signature.dispatcherSignatureKey(): DispatcherSignatureKey =
    DispatcherSignatureKey(
        inputs.filterIsInstance<FnArg.Typed>().map {
            it.patType.ty
                .toTokenStream()
                .toString()
        },
        extractReturnSynType(output)?.toTokenStream()?.toString(),
        generics.toTokenStream().toString(),
        generics.whereClause?.toTokenStream()?.toString(),
    )

private fun Item.Impl.usesStdlibIterator(activeItems: List<Item>): Boolean {
    val trait = traitPath?.path?.cleanIdentStrings() ?: return false
    val stdlibIterTraits = setOf("Iterator", "DoubleEndedIterator", "ExactSizeIterator")
    val last = trait.lastOrNull() ?: return false
    if (last !in stdlibIterTraits) return false
    if (trait.size == 3 && (trait[0] == "core" || trait[0] == "std") && trait[1] == "iter") return true
    if (trait.size != 1 || activeItems.filterIsInstance<Item.Trait>().any { it.ident.cleanIdent() == last }) return false
    val imported =
        activeItems
            .filterIsInstance<Item.Use>()
            .flatMap(::moduleUseLeaves)
            .filter { (it.alias ?: it.segments.last()) == last }
    return imported.all { it.segments == listOf("core", "iter", last) || it.segments == listOf("std", "iter", last) }
}

private fun Item.Impl.usesStdlibDispatcherCommonTrait(activeItems: List<Item>): String? {
    val trait = traitPath?.path?.cleanIdentStrings() ?: return null
    val last = trait.lastOrNull() ?: return null
    val expectedMod =
        when (last) {
            "Default" -> "default"
            "From" -> "convert"
            "Display" -> "fmt"
            else -> return null
        }
    if (trait.size >= 2 && trait[trait.size - 2] == expectedMod) return last
    if (trait.size == 3 && (trait[0] == "core" || trait[0] == "std") && trait[1] == expectedMod) return last
    if (trait.size != 1 || activeItems.filterIsInstance<Item.Trait>().any { it.ident.cleanIdent() == last }) return null
    val imported =
        activeItems
            .filterIsInstance<Item.Use>()
            .flatMap(::moduleUseLeaves)
            .filter { (it.alias ?: it.segments.last()) == last }
    return last.takeIf {
        imported.all { leaf -> leaf.segments == listOf("core", expectedMod, last) || leaf.segments == listOf("std", expectedMod, last) }
    }
}

private fun synthesizedDefaultDispatcherMember(ownerType: String): CfgDispatcherMember? {
    val parsed = recognizeRust("impl $ownerType { pub fn default() -> Self {} }").file
    val impl = parsed.items.filterIsInstance<Item.Impl>().singleOrNull() ?: return null
    val fn = impl.items.filterIsInstance<ImplItem.Fn>().singleOrNull() ?: return null
    return CfgDispatcherMember(fn, impl.generics, isPublic = true, declaredOwner = ownerType)
}

private fun synthesizedSizeHintDispatcherMember(ownerType: String): CfgDispatcherMember? {
    val parsed = recognizeRust("impl $ownerType { pub fn size_hint(&self) -> (usize, Option<usize>) { (0, None) } }").file
    val impl = parsed.items.filterIsInstance<Item.Impl>().singleOrNull() ?: return null
    val fn = impl.items.filterIsInstance<ImplItem.Fn>().singleOrNull() ?: return null
    return CfgDispatcherMember(fn, impl.generics, isPublic = true, declaredOwner = ownerType)
}

private fun synthesizedFromDispatcherMember(ownerType: String, sourceType: String): CfgDispatcherMember? {
    val parsed = recognizeRust("impl $ownerType { pub fn from(value: $sourceType) -> Self {} }").file
    val impl = parsed.items.filterIsInstance<Item.Impl>().singleOrNull() ?: return null
    val fn = impl.items.filterIsInstance<ImplItem.Fn>().singleOrNull() ?: return null
    return CfgDispatcherMember(fn, impl.generics, isPublic = true, declaredOwner = ownerType)
}

private fun extractIterMapItemSynType(pathType: SynType.Path): SynType? {
    val lastSeg =
        pathType.path.segments
            .toList()
            .lastOrNull() ?: return null
    if (lastSeg.ident.cleanIdent() != "Map") return null
    val typeArgs =
        (lastSeg.arguments as? PathArguments.AngleBracketed)
            ?.args
            ?.toList()
            .orEmpty()
            .filterIsInstance<GenericArgument.TypeArg>()
    if (typeArgs.size != 2) return null
    return when (val mapperTy = unwrapSynType(typeArgs[1].type)) {
        is SynType.FnPtr -> extractReturnSynType(mapperTy.output)
        is SynType.ImplTrait ->
            mapperTy.bounds.toList().filterIsInstance<TypeParamBound.Trait>().firstNotNullOfOrNull { bound ->
                val seg =
                    bound.path.segments
                        .toList()
                        .lastOrNull() ?: return@firstNotNullOfOrNull null
                if (seg.ident.cleanIdent() !in setOf("Fn", "FnMut", "FnOnce")) return@firstNotNullOfOrNull null
                val paren = seg.arguments as? PathArguments.Parenthesized ?: return@firstNotNullOfOrNull null
                extractReturnSynType(paren.output)
            }
        else -> null
    }
}

private fun synthesizedIteratorDispatcherMembers(
    ownerType: String,
    itemType: SynType,
): List<CfgDispatcherMember> {
    val itemText = itemType.toTokenStream().toString().trim()
    if (itemText.isEmpty()) return emptyList()
    val parsed =
        recognizeRustOrNull(
            "impl $ownerType { pub fn next(&mut self) -> Option<$itemText> {} pub fn size_hint(&self) -> (usize, Option<usize>) {} }",
        )?.file ?: return emptyList()
    val impl = parsed.items.filterIsInstance<Item.Impl>().singleOrNull() ?: return emptyList()
    return impl.items.filterIsInstance<ImplItem.Fn>().map { fn ->
        CfgDispatcherMember(fn, impl.generics, isPublic = true, declaredOwner = ownerType)
    }
}

private fun tryBuildPlatformPolymorphicDispatcherFunction(
    functionSources: Map<CfgTargetProfile, CfgDispatcherFunctionSource?>,
): CfgDispatcherFunction? {
    val entries = functionSources.entries.toList()
    if (entries.isEmpty() || entries.any { it.value?.path == null }) return null
    val declarations = entries.map { it.key to requireNotNull(it.value) }
    val firstSig =
        declarations
            .first()
            .second.declaration.sig
    if (firstSig.hasSelfReceiver()) return null
    val returnText = extractReturnSynType(firstSig.output)?.toTokenStream()?.toString()?.trim()
    if (returnText != "bool") return null
    val typedParamsByTarget =
        declarations.map { (profile, source) ->
            val sig = source.declaration.sig
            if (sig.hasSelfReceiver()) return null
            if (extractReturnSynType(sig.output)?.toTokenStream()?.toString()?.trim() != returnText) return null
            profile to sig.inputs.filterIsInstance<FnArg.Typed>()
        }
    val arity = typedParamsByTarget.first().second.size
    if (arity == 0 || typedParamsByTarget.any { it.second.size != arity }) return null

    val guardsByProfile = linkedMapOf<CfgTargetProfile, MutableMap<Int, SynType>>()
    val syntheticParamSpecs = mutableListOf<String>()
    var hasDivergentParam = false
    for (idx in 0 until arity) {
        val paramTypeTexts =
            typedParamsByTarget.map { (_, params) ->
                params[idx]
                    .patType.ty
                    .toTokenStream()
                    .toString()
                    .trim()
            }
        if (paramTypeTexts.distinct().size == 1) {
            syntheticParamSpecs += "arg$idx: ${paramTypeTexts.first()}"
            continue
        }
        hasDivergentParam = true
        for ((profile, source) in declarations) {
            val sig = source.declaration.sig
            val fnTypeParams =
                sig.generics.params
                    .toList()
                    .filterIsInstance<GenericParam.TypeParam>()
                    .mapTo(hashSetOf()) { it.ident.cleanIdent() }
            val rawTy =
                sig.inputs
                    .filterIsInstance<FnArg.Typed>()[idx]
                    .patType.ty
            val innerTy =
                when (val unwrapped = unwrapSynType(rawTy)) {
                    is SynType.Reference -> unwrapSynType(unwrapped.elem)
                    else -> unwrapped
                }
            when (innerTy) {
                is SynType.ImplTrait -> {
                    val traitBound =
                        innerTy.bounds
                            .toList()
                            .filterIsInstance<TypeParamBound.Trait>()
                            .singleOrNull { it.maybe == null }
                            ?: return null
                    guardsByProfile.getOrPut(profile) { linkedMapOf() }[idx] = SynType.Path(null, traitBound.path)
                }
                is SynType.Path -> {
                    val ident = innerTy.path.singleSegment()?.cleanIdent()
                    if (innerTy.qself != null || ident == null || ident !in fnTypeParams) return null
                }
                else -> return null
            }
        }
        syntheticParamSpecs += "arg$idx: Any"
    }
    if (!hasDivergentParam) return null
    val fnName = firstSig.cleanFnName()
    val syntheticSource = "pub fn $fnName(${syntheticParamSpecs.joinToString(", ")}) -> bool { false }"
    val syntheticFn =
        recognizeRust(syntheticSource)
            .file
            .items
            .filterIsInstance<Item.Fn>()
            .singleOrNull()
            ?: return null
    val actuals = declarations.associate { (profile, source) -> profile to requireNotNull(source.path) }
    return CfgDispatcherFunction(
        declaration = syntheticFn,
        actualPaths = actuals,
        platformParamGuards = guardsByProfile,
    )
}

private fun resolveDispatcherTypePath(module: List<String>, path: List<String>): List<String>? {
    if (path.first() == "crate") return path.drop(1)
    if (path.first() == "self") return module + path.drop(1)
    val parents = path.takeWhile { it == "super" }.size
    if (parents > module.size) return null
    return module.dropLast(parents) + path.drop(parents)
}

private data class DispatcherMemberKey(
    val name: String,
    val hasReceiver: Boolean,
    val parameters: List<String>,
    val returnType: String?,
    val generics: String,
    val implGenerics: String,
    val isPublic: Boolean,
)

private fun normalizeDispatcherTypeKeyText(raw: String, declaredOwner: String?): String {
    var normalized = raw.replace(Regex("""\b(?:crate|self|super)\s*::\s*"""), "")
    normalized = normalized.replace(Regex("""'\s*[A-Za-z_][A-Za-z0-9_]*\s*"""), "")
    normalized = normalized.replace(Regex("""\s+"""), " ").trim()
    if (!declaredOwner.isNullOrEmpty()) {
        normalized = normalized.replace(Regex("""\b${Regex.escape(declaredOwner)}\b"""), "Self")
    }
    return normalized
}

private fun normalizeDispatcherGenericsKeyText(generics: Generics): String {
    val nonLifetime =
        generics.params
            .toList()
            .filter { it is GenericParam.TypeParam || it is GenericParam.ConstParam }
    if (nonLifetime.isEmpty()) return ""
    return nonLifetime.joinToString(", ", "<", ">") { it.toTokenStream().toString().trim() }
}

private fun CfgDispatcherMember.key(): DispatcherMemberKey =
    DispatcherMemberKey(
        name = method.sig.cleanFnName(),
        hasReceiver = method.sig.hasSelfReceiver(),
        parameters =
            method.sig.inputs
                .filterIsInstance<FnArg.Typed>()
                .map {
                    normalizeDispatcherTypeKeyText(
                        it.patType.ty
                            .toTokenStream()
                            .toString(),
                        declaredOwner,
                    )
                },
        returnType =
            extractReturnSynType(method.sig.output)
                ?.toTokenStream()
                ?.toString()
                ?.let { normalizeDispatcherTypeKeyText(it, declaredOwner) },
        generics = normalizeDispatcherGenericsKeyText(method.sig.generics),
        implGenerics = normalizeDispatcherGenericsKeyText(implGenerics),
        isPublic = isPublic,
    )

private fun matchingDispatcherMembers(platforms: List<List<CfgDispatcherMember>>): List<CfgDispatcherMember> {
    val first = platforms.firstOrNull() ?: return emptyList()
    val remaining = platforms.drop(1).map { members -> members.mapTo(hashSetOf(), CfgDispatcherMember::key) }
    return first.distinctBy(CfgDispatcherMember::key).filter { member ->
        val key = member.key()
        remaining.all { key in it }
    }
}

private fun matchingDispatcherTypeApis(platforms: List<CfgDispatcherTypeApi>): CfgDispatcherTypeApi {
    val first = platforms.firstOrNull() ?: return CfgDispatcherTypeApi()
    fun ImplItem.Const.key() = Triple(ident.cleanIdent(), ty.toTokenStream().toString(), vis is Visibility.Public)
    val remainingConstants = platforms.drop(1).map { api -> api.constants.map { it.key() }.toSet() }
    val commonSuperTraits =
        first.superTraits.filterTo(linkedSetOf()) { trait ->
            platforms.drop(1).all { trait in it.superTraits }
        }
    val commonUnitEnumVariants =
        first.unitEnumVariants.filterTo(linkedSetOf()) { variant ->
            platforms.drop(1).all { variant in it.unitEnumVariants }
        }
    return CfgDispatcherTypeApi(
        methods = matchingDispatcherMembers(platforms.map { it.methods }),
        constants =
            first.constants.distinctBy { it.key() }.filter { constant ->
                remainingConstants.all { constant.key() in it }
            },
        superTraits = commonSuperTraits,
        unitEnumVariants = commonUnitEnumVariants,
    )
}

private fun isPlatformCfgPredicate(tokens: List<TokenTree>): Boolean {
    val cursor = RustTokenCursor(tokens)
    return when {
        cursor.size == 1 -> cursor.identAt(0) in setOf("unix", "windows", "wasm")
        cursor.size == 3 && cursor.punctCharAt(1) == '=' ->
            cursor.identAt(0) in setOf("target_os", "target_family", "target_arch", "target_vendor", "target_env")
        cursor.size == 2 && cursor.identAt(0) in setOf("all", "any", "not") ->
            cursor.groupAt(1)?.let { group ->
                RustTokenCursor(group.stream().toList())
                    .splitByTopLevelPunct(',')
                    .filter { it.isNotEmpty() }
                    .all(::isPlatformCfgPredicate)
            } == true
        else -> false
    }
}

internal fun moduleUseLeaves(item: Item.Use): List<UseLeaf> =
    mutableListOf<UseLeaf>().also { collectUseLeaves(item.tree, emptyList(), it) }

internal fun CfgModuleDispatcher.commonItems(file: File): List<Item> {
    val forwardedNames = forwardedFunctions.keys.mapTo(hashSetOf()) { it.alias ?: it.segments.last() }
    return file.items.filter { item ->
        when (item) {
            is Item.Fn -> item.sig.cleanFnName() in functions && item.sig.cleanFnName() !in forwardedNames
            is Item.Use ->
                moduleUseLeaves(item).none {
                    it.segments.first() == alias ||
                        (inlineSelectorModName != null && it.segments.first() == inlineSelectorModName)
                }
            else -> false
        }
    }
}

internal fun CfgModuleDispatcher.actualItems(file: File): List<Item> =
    if (inlineSelectorModName == null) {
        file.items
    } else {
        file.items.filter { item ->
            when (item) {
                is Item.Mod -> item.ident.cleanIdent() != inlineSelectorModName
                is Item.Use -> moduleUseLeaves(item).none { it.segments.first() == inlineSelectorModName }
                else -> true
            }
        }
    }

internal fun CfgModuleDispatcher.loweredInlineReexportUses(file: File): Set<Item.Use> {
    val proxy = file.items.filterIsInstance<Item.Mod>().singleOrNull { it.ident.cleanIdent() == alias }
    val items = (proxy?.content as? ModContent.Inline)?.items ?: return emptySet()
    if (items.any { it !is Item.Use }) return emptySet()
    val lowered = (types + constants.keys + forwardedFunctions.keys).mapTo(hashSetOf()) { it.segments.last() }
    return items.filterIsInstance<Item.Use>().filterTo(hashSetOf()) { use ->
        moduleUseLeaves(use).all { (it.alias ?: it.segments.last()) in lowered }
    }
}

internal fun KotlinJ2KEmitter.renderCfgModuleTypes(emission: CfgModuleEmission): List<String> =
    emission.dispatcher.types.map { leaf ->
        val rawType = leaf.segments.last()
        val name = rustTypeIdentToKotlin(leaf.alias ?: rawType)
        when (emission) {
            is CfgModuleEmission.Common -> renderDispatcherExpectClass(name, emission.dispatcher.typeApis[rawType] ?: CfgDispatcherTypeApi())
            is CfgModuleEmission.Actual -> {
                val owner = emission.dispatcher.typeActualPaths[activeCfgProfile]?.get(leaf)
                val type =
                    if (owner != null) {
                        resolveStdOsTypeTarget(listOf("crate") + owner)?.first
                            ?: dispatcherBackendSymbol(owner, ::rustTypeIdentToKotlin)
                    } else {
                        val target =
                            requireNotNull(resolveCrossModulePathTarget(leaf.segments, inTypePosition = true)) {
                                "Cannot resolve ${leaf.segments.joinToString("::")} for the selected Rust target"
                            }
                        (listOf(target.first) + target.second.map(::rustTypeIdentToKotlin)).joinToString(".")
                    }
                "public actual typealias $name = $type"
            }
        }
    }

internal fun KotlinJ2KEmitter.renderCfgModuleFunctions(emission: CfgModuleEmission): List<String> {
    val signatures = linkedMapOf<String, Int>()
    return emission.dispatcher.forwardedFunctions.mapNotNull { (leaf, function) ->
        val actualPath =
            when (emission) {
                is CfgModuleEmission.Common -> null
                is CfgModuleEmission.Actual -> function.actualPaths[activeCfgProfile] ?: return@mapNotNull null
            }
        val declaration = function.declaration
        val name = leaf.alias ?: leaf.segments.last()
        val sig =
            if (name == declaration.sig.cleanFnName()) {
                declaration.sig
            } else {
                declaration.sig.copy(ident = Ident.new(name, declaration.sig.ident.span()))
            }
        val modifier = if (actualPath == null) "expect " else "actual "
        withFunctionRenderScope(sig, selfTypeName = null) {
            val signature =
                renderFunctionSignatureParts(
                    sig = sig,
                    visPrefix = renderVisibility(declaration.vis) + modifier,
                    openPrefix = "",
                    selfTypeName = null,
                    ownerGenerics = null,
                    scopeSignatures = signatures,
                    isInterfaceMethod = false,
                    fnBlock = declaration.block,
                ) ?: return@withFunctionRenderScope null
            val docs = renderKDocFromAttributes(declaration.attrs, "")
            if (actualPath == null) {
                docs + signature.header
            } else {
                val callee = dispatcherBackendSymbol(actualPath, ::rustFunctionIdentToKotlin)
                val typeArguments =
                    signature.typeParamNames
                        .takeIf { it.isNotEmpty() }
                        ?.joinToString(", ", "<", ">")
                        .orEmpty()
                val guards = function.platformParamGuards[activeCfgProfile].orEmpty()
                val callExpr = "$callee$typeArguments(${signature.paramForwardArgs.joinToString(", ")})"
                if (guards.isNotEmpty()) {
                    val cond =
                        guards.entries.joinToString(" && ") { (idx, guardSyn) ->
                            val paramName = signature.paramForwardArgs.getOrNull(idx) ?: "arg$idx"
                            val guardType = renderType(guardSyn, selfTypeName = null)
                            "$paramName is $guardType"
                        }
                    "$docs${signature.header} = if ($cond) $callExpr else false"
                } else {
                    "$docs${signature.header} = $callExpr"
                }
            }
        }
    }
}

private fun KotlinJ2KEmitter.dispatcherBackendSymbol(path: List<String>, symbolName: (String) -> String): String =
    (listOfNotNull(currentNamespacePrefix()) + path.dropLast(1).map(::rustModuleIdentToKotlin) + symbolName(path.last())).joinToString(".")

internal fun KotlinJ2KEmitter.renderCfgModuleConstants(emission: CfgModuleEmission): List<String> =
    emission.dispatcher.constants.map { (leaf, type) ->
        val name = rustConstIdentToKotlin(leaf.alias ?: leaf.segments.last())
        val renderedType = renderType(type, selfTypeName = null)
        when (emission) {
            is CfgModuleEmission.Common -> "public expect val $name: $renderedType"
            is CfgModuleEmission.Actual -> {
                val backend = emission.dispatcher.constantBackendPaths[activeCfgProfile]?.get(leaf)
                val value =
                    backend?.let { dispatcherBackendSymbol(it, ::rustConstIdentToKotlin) }
                        ?: emission.dispatcher.constantActualPaths[leaf] ?: run {
                        val (prefix, suffix) =
                            requireNotNull(resolveCrossModulePathTarget(leaf.segments)) {
                                "Cannot resolve ${leaf.segments.joinToString("::")} for the selected Rust target"
                            }
                        if (suffix.isEmpty()) {
                            prefix
                        } else {
                            (listOf(prefix) + suffix.dropLast(1) + rustConstIdentToKotlin(suffix.last())).joinToString(".")
                        }
                    }
                "public actual val $name: $renderedType get() = $value"
            }
        }
    }

private fun KotlinJ2KEmitter.renderDispatcherExpectClass(name: String, api: CfgDispatcherTypeApi): String {
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
    val (instanceMembers, associatedMembers) = api.methods.partition { it.method.sig.hasSelfReceiver() }
    val iterableElemTy =
        if ("Iterable" in api.superTraits) {
            instanceMembers
                .firstOrNull {
                    it.method.sig.cleanFnName() == "next" &&
                        it.method.sig.inputs
                            .toList()
                            .none { arg -> arg is FnArg.Typed }
                }?.let { nextMember ->
                    extractReturnSynType(nextMember.method.sig.output)
                        ?.let { renderType(it, selfTypeName = name).trim() }
                        ?.takeIf { it.endsWith("?") }
                        ?.removeSuffix("?")
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                }
        } else {
            null
        }
    val superList =
        api.superTraits.mapNotNull { trait ->
            when (trait) {
                "Read" -> "${bindOrQualifyResolvedCrossSymbol("$allocNs.io.read.Read")}<$name>"
                "Write" -> "${bindOrQualifyResolvedCrossSymbol("$coreNs.io.write.Write")}<$name>"
                "Error" -> bindOrQualifyResolvedCrossSymbol("$coreNs.error.Error")
                "Iterable" -> iterableElemTy?.let { "Iterable<$it>" }
                else -> null
            }
        }
    val superClause = if (superList.isEmpty()) "" else " : ${superList.joinToString(", ")}"
    val iterableOverrides =
        if (iterableElemTy != null) {
            listOf("public override fun iterator(): ${stdlibIteratorTypeName()}<$iterableElemTy>")
        } else {
            emptyList()
        }
    val diamondOverrides =
        if ("Read" in api.superTraits && "Write" in api.superTraits && instanceMembers.none { it.method.sig.cleanFnName() == "by_ref" }) {
            listOf("public override fun byRef(): $name")
        } else {
            emptyList()
        }
    if (api.methods.isEmpty() && api.constants.isEmpty() && diamondOverrides.isEmpty() && iterableOverrides.isEmpty()) {
        return "public expect class $name$superClause"
    }
    val instance = iterableOverrides + diamondOverrides + renderDispatcherMemberSignatures(name, instanceMembers, isCompanionMember = false)
    val associatedConstants =
        api.constants.map { constant ->
            val visibility = if (constant.vis is Visibility.Public) "public" else "internal"
            "$visibility val ${rustConstIdentToKotlin(constant.ident.cleanIdent())}: ${renderType(constant.ty, name)}"
        }
    val associated = associatedConstants + renderDispatcherMemberSignatures(name, associatedMembers, isCompanionMember = true)
    return buildString {
        appendLine("public expect class $name$superClause {")
        instance.forEach { appendLine("    $it") }
        if (associated.isNotEmpty()) {
            appendLine("    public companion object {")
            associated.forEach { appendLine("        $it") }
            appendLine("    }")
        }
        append('}')
    }
}

internal fun KotlinJ2KEmitter.renderCfgModuleExtensionMethods(emission: CfgModuleEmission): List<String> {
    val variantProps =
        buildList {
            for (leaf in emission.dispatcher.types) {
                val rawType = leaf.segments.last()
                val ownerKt = rustTypeIdentToKotlin(leaf.alias ?: rawType)
                val variants =
                    emission.dispatcher.typeApis[rawType]
                        ?.unitEnumVariants
                        .orEmpty()
                for (variant in variants) {
                    if (emission is CfgModuleEmission.Common) {
                        add("public expect val $ownerKt.Companion.$variant: $ownerKt")
                    } else {
                        add("public actual val $ownerKt.Companion.$variant: $ownerKt get() = $ownerKt.$variant")
                    }
                }
            }
        }
    val signatures = linkedMapOf<String, Int>()
    val extFns =
        emission.dispatcher.forwardedExtensionMethods.mapNotNull { ext ->
            val ownerKt = rustTypeIdentToKotlin(ext.ownerType)
            val sig = ext.member.method.sig
            val ktFn = rustFunctionIdentToKotlin(sig.cleanFnName())
            val modifier = if (emission is CfgModuleEmission.Common) "expect " else "actual "
            val visPrefix = if (ext.member.isPublic) "public " else "internal "
            withFunctionRenderScope(sig, selfTypeName = ownerKt) {
                val rendered =
                    renderFunctionSignatureParts(
                        sig = sig,
                        visPrefix = visPrefix + modifier,
                        openPrefix = "",
                        selfTypeName = ownerKt,
                        ownerGenerics = ext.member.implGenerics.takeIf { !it.params.isEmpty() },
                        scopeSignatures = signatures,
                        isInterfaceMethod = false,
                        fnBlock = ext.member.method.block,
                    ) ?: return@withFunctionRenderScope null
                val receiverPrefix = if (ext.isCompanion) "$ownerKt.Companion" else ownerKt
                val funMarker = "fun "
                val funIdx = rendered.header.indexOf(funMarker)
                val headerWithReceiver =
                    if (funIdx >= 0) {
                        val afterFun = rendered.header.substring(funIdx + funMarker.length)
                        val insertAt =
                            if (afterFun.startsWith("<")) {
                                var depth = 0
                                var end = -1
                                for (i in afterFun.indices) {
                                    when (afterFun[i]) {
                                        '<' -> depth++
                                        '>' -> {
                                            depth--
                                            if (depth == 0) {
                                                end = i
                                                break
                                            }
                                        }
                                    }
                                }
                                if (end >= 0) funIdx + funMarker.length + end + 2 else funIdx + funMarker.length
                            } else {
                                funIdx + funMarker.length
                            }
                        rendered.header.substring(0, insertAt) + "$receiverPrefix." + rendered.header.substring(insertAt)
                    } else {
                        rendered.header
                    }
                if (emission is CfgModuleEmission.Common) {
                    headerWithReceiver
                } else {
                    val forwardArgs = rendered.paramForwardArgs.joinToString(", ")
                    val backendPath = ext.actualBackendModulePaths[activeCfgProfile]
                    if (ext.isCompanion) {
                        "$headerWithReceiver = $ownerKt.$ktFn($forwardArgs)"
                    } else if (backendPath != null) {
                        val backendPkg = (listOfNotNull(currentNamespacePrefix()) + backendPath.map(::rustModuleIdentToKotlin)).joinToString(".")
                        val aliasName = "kmBackend$ownerKt${ktFn.replaceFirstChar { it.uppercaseChar() }}"
                        val impLine = "import $backendPkg.$ktFn as $aliasName"
                        if (impLine !in hoistedLocalUseImports) hoistedLocalUseImports += impLine
                        "$headerWithReceiver = this.$aliasName($forwardArgs)"
                    } else {
                        "$headerWithReceiver = this.$ktFn($forwardArgs)"
                    }
                }
            }
        }
    return variantProps + extFns
}

private fun KotlinJ2KEmitter.renderDispatcherMemberSignatures(
    owner: String,
    members: List<CfgDispatcherMember>,
    isCompanionMember: Boolean,
): List<String> {
    val signatures = linkedMapOf<String, Int>()
    return members.mapNotNull { member ->
        val method = member.method
        val rendered =
            withFunctionRenderScope(method.sig, owner, implGenerics = member.implGenerics) {
                renderFunctionSignature(
                    sig = method.sig,
                    visPrefix = if (member.isPublic) "public " else "internal ",
                    openPrefix = "",
                    selfTypeName = owner,
                    ownerGenerics = null,
                    implGenerics = member.implGenerics,
                    scopeSignatures = signatures,
                    isInterfaceMethod = false,
                    isCompanionMember = isCompanionMember,
                    fnBlock = method.block,
                )
            }
        val declaredOwnerKt = member.declaredOwner?.let(::rustTypeIdentToKotlin)
        if (rendered != null && !declaredOwnerKt.isNullOrEmpty() && declaredOwnerKt != owner) {
            rendered.replace(Regex("""\b${Regex.escape(declaredOwnerKt)}\b"""), owner)
        } else {
            rendered
        }
    }
}
