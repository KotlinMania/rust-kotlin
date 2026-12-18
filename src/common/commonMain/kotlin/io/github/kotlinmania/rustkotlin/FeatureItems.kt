package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.ModContent

/**
 * What a file of common code has only where a Cargo feature is on. It goes to the source set of the feature, with the
 * modules that only the feature has: functions and types as they are, and what an `impl` block gives a type of common code
 * as extensions, for Kotlin cannot add to a class that is already compiled.
 */
internal class FeatureItems private constructor(
    private val common: CfgTargetProfile,
    /** The types of the file that common code has. */
    private val commonTypes: Set<String>,
    override val usesRawMemory: Boolean,
) : DividedItems {
    override fun keyOf(item: Item, path: List<String>): String? =
        (if (item is Item.Impl && addsMethods(item, path)) "impl ${item.toTokenStream()}" else itemKey(item, commonTypes))
            ?.let { pathed(path, it) }

    override fun addsMethods(item: Item.Impl, path: List<String>): Boolean =
        extractSimpleSelfOwnerTypeName(item.selfType, item.generics) in commonTypes && !under(common) { isCompiled(item.attrs) }

    /** [file] with what a block has only with the feature in a block of its own. */
    override fun prepare(file: File): File = file.copy(items = separated(file.items))

    private fun separated(items: List<Item>): List<Item> =
        items.flatMap { item ->
            val inline = (item as? Item.Mod)?.content as? ModContent.Inline
            when {
                inline != null -> listOf(item.copy(content = inline.copy(items = separated(inline.items))))
                item is Item.Impl && item.traitPath == null && !addsMethods(item, emptyList()) -> {
                    val (kept, added) = under(common) { item.items.partition { isCompiled(it.attributes) } }
                    val blocks = added.groupBy { member -> member.predicates().joinToString { it.toTokenStream().toString() } }.values
                    listOf(item.copy(items = kept)) + blocks.map { item.copy(attrs = item.attrs + it.first().predicates(), items = it) }
                }
                else -> listOf(item)
            }
        }

    /** The names of the items of [file] that [partition] has and common code does not. */
    private fun addedTo(partition: CfgSourcePartition.Feature, file: File, directories: Map<String, Pair<String, String>>): Set<String> {
        val added = linkedSetOf<String>()

        fun collect(items: List<Item>, path: List<String>, outer: List<Attribute>) {
            for (item in items) {
                val attributes = outer + item.attributes
                if (!isCompiled(attributes)) continue
                val inline = (item as? Item.Mod)?.content as? ModContent.Inline
                if (inline != null) {
                    collect(inline.items, path + item.ident.cleanIdent(), attributes)
                } else if (!under(common) { isCompiled(attributes) } && featurePartitionOf(attributes, directories) == partition) {
                    keyOf(item, path)?.let { added += it }
                }
            }
        }
        collect(prepare(file).items, emptyList(), emptyList())
        return added
    }

    companion object {
        /**
         * What [partition] has more than common code of a file that [expand] gives as the current profile compiles it, and the
         * names of those items, or null when that is nothing. [feature] is the profile of the partition.
         */
        fun of(
            partition: CfgSourcePartition.Feature,
            common: CfgTargetProfile,
            feature: CfgTargetProfile,
            directories: Map<String, Pair<String, String>>,
            expand: () -> File,
        ): Pair<FeatureItems, Set<String>>? {
            val ownTypes = under(common) { declaredTypeNames(expand().items.filter { isCompiled(it.attributes) }).toSet() }
            return under(feature) {
                val file = expand()
                val items = FeatureItems(common, ownTypes, SameFileLayoutIndex(file).hasRawMemoryOrFfiUsage)
                items.addedTo(partition, file, directories).ifEmpty { null }?.let { items to it }
            }
        }
    }
}

/** The source sets of the Cargo features that items of [file] need, beside common code. */
internal fun featurePartitionsOf(file: File, directories: Map<String, Pair<String, String>>): Set<CfgSourcePartition.Feature> {
    val partitions = linkedSetOf<CfgSourcePartition.Feature>()

    fun collect(items: List<Item>, outer: List<Attribute>) {
        for (item in items) {
            val attributes = outer + item.attributes
            if (item is Item.Mod && item.content == null) continue
            featurePartitionOf(attributes, directories)?.let { partitions += it }
            if (item is Item.Impl) item.items.forEach { member -> featurePartitionOf(attributes + member.attributes, directories)?.let { partitions += it } }
            ((item as? Item.Mod)?.content as? ModContent.Inline)?.let { collect(it.items, attributes) }
        }
    }
    collect(file.items, emptyList())
    return partitions
}

private fun ImplItem.predicates(): List<Attribute> = attributes.filter { it.path().isIdent("cfg") }

private fun isCompiled(attributes: List<Attribute>): Boolean = !isDocOnlyCfgAttribute(attributes)

private inline fun <T> under(profile: CfgTargetProfile, block: () -> T): T {
    val outer = TranslationSession.cfgTargetProfile
    TranslationSession.cfgTargetProfile = profile
    try {
        return block()
    } finally {
        TranslationSession.cfgTargetProfile = outer
    }
}
