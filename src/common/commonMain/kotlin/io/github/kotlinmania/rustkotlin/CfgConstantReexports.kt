package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.Visibility
import io.github.kotlinmania.syn.gen.Visit

internal data class CfgConstantModule(
    val path: String,
    val subpackage: String,
    val partition: CfgSourcePartition,
    val profile: CfgTargetProfile,
)

internal data class CfgConstantActual(
    val partition: CfgSourcePartition.TargetSourceSet,
    val profile: CfgTargetProfile,
    val provider: String,
)

internal data class CfgConstantReexport(
    val name: String,
    val type: SynType,
    val actuals: List<CfgConstantActual>,
)

internal data class CfgConstantReexportPlan(
    val declarations: Map<CfgConstantModule, List<CfgConstantReexport>>,
    val visiblePaths: Map<String, String>,
)

/** Find references in a shared source set whose Rust reexports select different target declarations. */
internal fun planCfgConstantReexports(
    modules: List<CfgConstantModule>,
    readModule: (CfgConstantModule, CfgTargetProfile) -> File?,
    crateMetadata: (CfgConstantModule, CfgTargetProfile) -> CrateRawAbiMetadata,
): CfgConstantReexportPlan = CfgConstantReexportPlanner(modules, readModule, crateMetadata).plan()

internal fun renderCfgConstantReexports(
    declarations: List<CfgConstantReexport>,
    header: FileHeaderContext,
    actualPartition: CfgSourcePartition.TargetSourceSet? = null,
): ModuleRootChunkTranslation {
    val byLeaf = declarations.associateBy { UseLeaf(listOf(it.name), alias = null, isSelfImport = false) }
    val providers =
        if (actualPartition == null) {
            emptyMap()
        } else {
            byLeaf.mapValues { (_, export) ->
                val provider = export.actuals.single { it.partition == actualPartition }.provider
                qualifyInModule(header.projectNamespace.orEmpty(), provider)
            }
        }
    val dispatcher =
        CfgModuleDispatcher(
            alias = "",
            types = emptyList(),
            functions = emptySet(),
            constants = byLeaf.mapValues { (_, export) -> export.type },
            constantActualPaths = providers,
        )
    val emission = if (actualPartition == null) CfgModuleEmission.Common(dispatcher) else CfgModuleEmission.Actual(dispatcher)
    return translateModuleRootIntoFocusedChunks("", "TargetConstantReexports", header, emission).single()
}

private data class ScopedConstantName(
    val subpackage: String,
    val rawName: String,
) {
    val key: String get() = qualifyInModule(subpackage, rawName)
    val kotlinPath: String get() = qualifyInModule(subpackage, rustConstIdentToKotlin(rawName))
}

private data class ConstantDeclaration(
    val module: CfgConstantModule,
    val name: ScopedConstantName,
    val type: SynType,
)

private data class ResolvedConstant(
    val declaration: ConstantDeclaration,
    val usePath: List<ScopedConstantName>,
)

private class CfgConstantReexportPlanner(
    private val modules: List<CfgConstantModule>,
    private val readModule: (CfgConstantModule, CfgTargetProfile) -> File?,
    private val crateMetadata: (CfgConstantModule, CfgTargetProfile) -> CrateRawAbiMetadata,
) {
    private val modulesByPackage = modules.groupBy { it.subpackage }
    private val sourceSets = modules.mapTo(hashSetOf()) { it.partition.mainRoot }
    private val moduleItems = mutableMapOf<Pair<CfgConstantModule, CfgTargetProfile>, List<Item>>()

    fun plan(): CfgConstantReexportPlan {
        val declarations = linkedMapOf<CfgConstantModule, MutableMap<String, CfgConstantReexport>>()
        val aliases = linkedMapOf<String, String>()
        for (consumer in modules) {
            val shared = consumer.partition as? CfgSourcePartition.TargetSourceSet ?: continue
            val partitions = shared.retainedRoutes()
            if (partitions.size < 2 || partitions.any { it.mainRoot !in sourceSets }) continue
            val routes =
                partitions.map { partition ->
                    val profile = consumer.profile.forPartition(partition, emptySet())
                    ConstantRoute(partition, profile, crateMetadata(consumer, profile), shared.mainRoot)
                }
            val items = activeItems(consumer, consumer.profile)
            for (path in constantReferences(items, consumer.subpackage, routes.first().abi.selfCrateAliases)) {
                val bindings = routes.mapNotNull { it.resolve(path) }
                if (bindings.size != routes.size || bindings.map { it.declaration.module }.distinct().size < 2) continue
                val type = bindings.first().declaration.type
                if (bindings.any {
                        it.declaration.type
                            .toTokenStream()
                            .toString() != type.toTokenStream().toString()
                    }
                ) {
                    continue
                }
                val commonPath =
                    bindings
                        .first()
                        .usePath
                        .dropLast(1)
                        .withIndex()
                        .takeWhile { (index, key) ->
                            bindings.all { it.usePath.getOrNull(index) == key }
                        }.map { it.value }
                val (owner, exportedName) =
                    commonPath.asReversed().firstNotNullOfOrNull { key ->
                        modulesByPackage[key.subpackage].orEmpty().singleOrNull { it.partition == shared }?.let { it to key }
                    } ?: continue
                val reexport =
                    CfgConstantReexport(
                        name = exportedName.rawName,
                        type = type,
                        actuals =
                            routes.zip(bindings).map { (route, binding) ->
                                CfgConstantActual(route.partition, route.profile, binding.declaration.name.kotlinPath)
                            },
                    )
                declarations.getOrPut(owner) { linkedMapOf() }.getOrPut(exportedName.rawName) { reexport }
                for (key in commonPath) aliases.getOrPut(key.key) { exportedName.kotlinPath }
            }
        }
        return CfgConstantReexportPlan(declarations.mapValues { it.value.values.toList() }, aliases)
    }

    private fun activeItems(module: CfgConstantModule, profile: CfgTargetProfile): List<Item> =
        moduleItems.getOrPut(module to profile) {
            val previous = TranslationSession.cfgTargetProfile
            TranslationSession.cfgTargetProfile = profile
            try {
                val file = readModule(module, profile)
                if (file == null || isDocOnlyCfgAttribute(file.attrs)) emptyList() else file.items.filterNot(::itemHasDocOnlyCfg)
            } finally {
                TranslationSession.cfgTargetProfile = previous
            }
        }

    private inner class ConstantRoute(
        val partition: CfgSourcePartition.TargetSourceSet,
        val profile: CfgTargetProfile,
        val abi: CrateRawAbiMetadata,
        sharedSourceSet: String,
    ) {
        private val visibleRoots = profile.externalKotlinAbiMainRoots().toSet() + partition.mainRoot + sharedSourceSet

        fun resolve(name: ScopedConstantName, seen: Set<ScopedConstantName> = emptySet()): ResolvedConstant? {
            if (name in seen) return null
            if (name.subpackage in abi.symbolSubpackages[rustConstIdentToKotlin(name.rawName)].orEmpty()) {
                sourceDeclaration(name)?.let { return ResolvedConstant(it, listOf(name)) }
            }
            val nextSeen = seen + name
            val explicit = abi.pubUseReexports[name.key]
            if (explicit != null) {
                val target = scopedConstantName(name.subpackage, explicit, abi.selfCrateAliases) ?: return null
                return resolve(target, nextSeen)?.let { it.copy(usePath = listOf(name) + it.usePath) }
            }
            val available =
                abi.pubUseGlobs[name.subpackage]
                    .orEmpty()
                    .mapNotNull { prefix ->
                        val target = scopedConstantName(name.subpackage, prefix + name.rawName, abi.selfCrateAliases)
                        target?.let { resolve(it, nextSeen) }
                    }.distinctBy { it.declaration.module to it.declaration.name }
            return available.singleOrNull()?.let { it.copy(usePath = listOf(name) + it.usePath) }
        }

        private fun sourceDeclaration(name: ScopedConstantName): ConstantDeclaration? =
            modulesByPackage[name.subpackage]
                .orEmpty()
                .filter { it.partition.mainRoot in visibleRoots }
                .mapNotNull { module ->
                    val items = activeItems(module, profile)
                    val constant =
                        items.filterIsInstance<Item.Const>().singleOrNull { it.ident.cleanIdent() == name.rawName && it.vis is Visibility.Public }
                            ?: return@mapNotNull null
                    val aliases =
                        explicitUsePaths(items).mapValues { (_, path) ->
                            val target = scopedConstantName(module.subpackage, path, abi.selfCrateAliases)
                            if (target != null && path.first() in setOf("self", "super")) {
                                listOf("crate") + target.subpackage.split('.').filter(String::isNotEmpty) + target.rawName
                            } else {
                                path
                            }
                        }
                    ConstantDeclaration(module, name, SignatureUseAliases(aliases).qualifyType(constant.ty))
                }.singleOrNull()
    }
}

private fun constantReferences(items: List<Item>, subpackage: String, aliases: Set<String>): Set<ScopedConstantName> {
    val usePaths = explicitUsePaths(items)
    return buildSet {
        val visitor =
            object : Visit() {
                override fun visitExprPath(e: Expr.Path) {
                    val segments = e.path.segments.toList()
                    if (e.qself == null && e.path.leadingColon == null && segments.all { it.arguments is PathArguments.None }) {
                        val path = segments.map { it.cleanIdent() }
                        val imported = path.firstOrNull()?.let(usePaths::get)
                        val target = if (imported != null) imported + path.drop(1) else path
                        scopedConstantName(subpackage, target, aliases)?.let(::add)
                    }
                    super.visitExprPath(e)
                }

                override fun visitItemMod(i: Item.Mod) = Unit
            }
        items.forEach(visitor::visitItem)
    }
}

private fun explicitUsePaths(items: List<Item>): Map<String, List<String>> =
    items
        .filterIsInstance<Item.Use>()
        .flatMap(::moduleUseLeaves)
        .filter { it.segments.lastOrNull() !in setOf(null, "*") && it.alias != "_" }
        .groupBy({ (it.alias ?: it.segments.last()).removePrefix("r#") }, { it.segments })
        .mapNotNull { (alias, paths) -> paths.distinct().singleOrNull()?.let { alias to it } }
        .toMap()

private fun scopedConstantName(subpackage: String, path: List<String>, aliases: Set<String>): ScopedConstantName? {
    val tokens = path.map { it.removePrefix("r#") }
    val first = tokens.firstOrNull() ?: return null
    val local = subpackage.split('.').filter(String::isNotEmpty)
    val superCount = tokens.takeWhile { it == "super" }.size
    if (superCount > local.size) return null
    val (prefix, tail) =
        when {
            first == "crate" || first in aliases -> emptyList<String>() to tokens.drop(1)
            first == "self" -> local to tokens.drop(1)
            superCount > 0 -> local.dropLast(superCount) to tokens.drop(superCount)
            else -> local to tokens
        }
    val name = tail.lastOrNull() ?: return null
    val module = (prefix + tail.dropLast(1).map { rustModuleIdentToKotlin(it.replace('-', '_')) }).joinToString(".")
    return ScopedConstantName(module, name)
}

private fun qualifyInModule(subpackage: String, name: String): String =
    if (subpackage.isEmpty()) name else "$subpackage.$name"
