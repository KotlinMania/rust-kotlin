package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.GenericParam
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.PathArguments
import io.github.kotlinmania.syn.SynType

/**
 * [renderedType] with the type alias of this file at its head replaced by what it names: with
 * `type Elem<E> = elem::Elem<Q, E>`, `Elem<R>` is `ops.elem.Elem<Q, R>`. Any other type is returned as it is.
 */
internal fun KotlinJ2KEmitter.expandAliasedType(renderedType: String): String {
    val type = renderedType.trim()
    val parsed = type.asKotlinRenderedType() ?: return type
    if ('.' in parsed.headPath) return type
    val target = inspector.typeAliasTargets[parsed.simpleName] ?: return expandCrateAlias(type, parsed.simpleName, parsed.typeArgs)
    val expanded = renderType(target, null).trim()
    if (expanded.headKotlinTypePath() == parsed.headPath) return type
    val alias =
        sameFileLayoutItems()
            .filterIsInstance<Item.ItemType>()
            .firstOrNull { rustTypeIdentToKotlin(it.ident.toString()) == parsed.simpleName }
    return substituteAliasArguments(expanded, alias, parsed.typeArgs)
}

/** [type], whose head [name] another module of the crate declares as an alias of one of the crate's structs. */
private fun KotlinJ2KEmitter.expandCrateAlias(type: String, name: String, typeArgs: List<String>): String {
    if (name in inspector.declaredTypeNames) return type
    val key = headerContext.crateFnAstRegistryKey
    val namespace = currentNamespacePrefix() ?: return type
    val alias = scopedAbiKeysForRenderedType(name).firstNotNullOfOrNull { CrateFnAstRegistry.lookupTypeAlias(key, it) } ?: return type
    val target = (unwrapSynType(alias.ty) as? SynType.Path)?.takeIf { it.qself == null }?.path ?: return type
    val module = CrateFnAstRegistry.lookupTypeAliasSubpackage(key, alias).orEmpty()
    val segments = target.cleanIdentStrings()
    val owner = rustTypeIdentToKotlin(segments.last())
    val modules = segments.dropLast(1).filter { it !in setOf("crate", "self") }.map { it.replace("_", "").lowercase() }
    val struct = (listOf(module) + modules).filter(String::isNotEmpty).joinToString(".") + ".$owner"
    if (CrateFnAstRegistry.lookupStruct(key, struct) == null) return type
    val arguments =
        (target.segments.last()?.arguments as? PathArguments.AngleBracketed)
            ?.args
            ?.toList()
            .orEmpty()
            .mapNotNull { renderGenericArgument(it, null) }
    val expanded = "$namespace.$struct" + if (arguments.isEmpty()) "" else arguments.joinToString(", ", "<", ">")
    return substituteAliasArguments(expanded, alias, typeArgs)
}

internal fun substituteAliasArguments(expanded: String, alias: Item.ItemType?, typeArgs: List<String>): String {
    val formals =
        alias
            ?.generics
            ?.params
            ?.toList()
            .orEmpty()
            .filterIsInstance<GenericParam.TypeParam>()
            .map { rustTypeIdentToKotlin(it.ident.cleanIdent()) }
    if (formals.size != typeArgs.size) return expanded
    return substituteTypeParamsLexical(expanded, formals.zip(typeArgs.map(String::trim)).toMap())
}

/** The Kotlin type of the integer [elementType] names, as `ULong` for `Limb`, or [elementType] itself. */
internal fun KotlinJ2KEmitter.aliasedElementType(elementType: String): String =
    resolveNumericKind(elementType)?.let(::numericKindToPureTypeName) ?: elementType

/** The type the alias [ktName] names, where this file or another module of the crate declares it. */
internal fun KotlinJ2KEmitter.aliasTarget(ktName: String): SynType? {
    inspector.typeAliasTargets[ktName]?.let { return it }
    if (ktName in inspector.declaredTypeNames || ktName in activeTypeParamNames) return null
    if (expressionTypes?.mayBeAlias(ktName) == false) return null
    val key = headerContext.crateFnAstRegistryKey
    return scopedAbiKeysForRenderedType(ktName).firstNotNullOfOrNull { CrateFnAstRegistry.lookupTypeAlias(key, it) }?.ty
}

/**
 * The Kotlin type that [renderedType] is, where it is the alias of a Rust array or of a `Wrapping` integer: `State` is
 * `UIntArray` and `W32` is `Wrapping<UInt>`.
 */
internal fun KotlinJ2KEmitter.expandValueAlias(renderedType: String?): String? {
    val type = renderedType?.trim().orEmpty()
    if (type.isEmpty() || !type.first().isUpperCase() || !type.all { it.isLetterOrDigit() } || type in PRIMITIVE_ARRAY_TYPES) return renderedType
    val target = aliasTarget(type) ?: return renderedType
    if (unwrapSynType(target).unqualifiedPath()?.lastCleanIdent() == "Wrapping") return renderType(target, null).trim()
    return declaredValueArray(target)?.let { renderType(it, null).trim() } ?: renderedType
}
