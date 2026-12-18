package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.procmacro2.Delimiter
import io.github.kotlinmania.procmacro2.TokenTree
import io.github.kotlinmania.syn.Attribute
import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.File
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Lit
import io.github.kotlinmania.syn.Meta
import io.github.kotlinmania.syn.ModContent
import io.github.kotlinmania.syn.SynType

private val stdPreludeModules = setOf("v1", "rust_2015", "rust_2018", "rust_2021", "rust_2024")

internal fun FileHeaderContext.ownedRustStringPath(): String =
    "${CoreIntrinsicLowering.resolveAllocNamespace(this)}.string.RustAllocString"

private fun FileHeaderContext.rustToStringTraitPath(): String =
    "${CoreIntrinsicLowering.resolveAllocNamespace(this)}.string.ToString"

internal const val RUST_TO_STRING_METHOD = "toRustString"

internal val RUST_STR_BORROWED_TRIM_METHODS = setOf("trim", "trim_start", "trim_end")
internal val RUST_STR_OWNED_CASE_METHODS = mapOf("to_lowercase" to "lowercase", "to_uppercase" to "uppercase")

private val RUST_INTEGER_PARSE_TYPES =
    setOf(
        "Byte",
        "Short",
        "Int",
        "Long",
        "I128",
        "UByte",
        "UShort",
        "UInt",
        "ULong",
        "U128",
        "Isize",
        "Usize",
    )

internal fun FileHeaderContext.rustIntParseProvider(type: String): String? {
    val name = type.removePrefix("kotlin.")
    if (name !in RUST_INTEGER_PARSE_TYPES) return null
    return "${CoreIntrinsicLowering.resolveCoreNamespace(this)}.num.rustFromStrRadix$name"
}

internal fun FileHeaderContext.rustParseIntErrorPath(): String =
    "${CoreIntrinsicLowering.resolveCoreNamespace(this)}.num.error.ParseIntError"

internal fun File.rustPreludePath(inherited: List<String>? = null): List<String> {
    if (attrs.hasActivePreludeAttribute("no_implicit_prelude")) return emptyList()
    val imports =
        items.filterIsInstance<Item.Use>().filter {
            !itemHasDocOnlyCfg(it) && it.attrs.hasActivePreludeAttribute("prelude_import")
        }
    if (imports.isNotEmpty()) {
        val leaves = mutableListOf<UseLeaf>()
        for (item in imports) collectUseLeaves(item.tree, emptyList(), leaves)
        return leaves
            .singleOrNull()
            ?.segments
            ?.takeIf { it.lastOrNull() == "*" }
            ?.dropLast(1)
            .orEmpty()
    }
    if (attrs.hasActivePreludeAttribute("no_std")) return listOf("core", "prelude")
    return inherited ?: listOf("std", "prelude")
}

private fun List<Attribute>.hasActivePreludeAttribute(name: String): Boolean =
    any { attr ->
        attr.path().isIdent(name) ||
            (attr.meta as? Meta.List)?.takeIf { it.path.isIdent("cfg_attr") }?.let {
                activeConditionalAttribute(it.tokens.toList(), name)
            } == true
    }

private fun activeConditionalAttribute(tokens: List<TokenTree>, name: String): Boolean {
    val clauses = RustTokenCursor(tokens).splitByTopLevelPunct(',')
    if (clauses.isEmpty() || evalCfgTriState(clauses.first(), forRuntimeCfgMacro = false) != true) return false
    return clauses.drop(1).any { clause ->
        val cursor = RustTokenCursor(clause)
        when {
            cursor.size == 1 && cursor.identAt(0) == name -> true
            cursor.size == 2 && cursor.identAt(0) == "cfg_attr" ->
                cursor.groupAt(1, Delimiter.Parenthesis)?.let { activeConditionalAttribute(it.stream().toList(), name) } == true
            else -> false
        }
    }
}

private fun KotlinJ2KEmitter.ownsRustStdNamespace(): Boolean =
    currentNamespacePrefix() == CoreIntrinsicLowering.resolveStdNamespace(headerContext)

private fun KotlinJ2KEmitter.hasStdStringPrelude(): Boolean {
    val path = rustPreludePath
    val atStdRoot =
        path.firstOrNull() == "std" ||
            (path.firstOrNull() in setOf("crate", "self", "prelude") && ownsRustStdNamespace())
    if (!atStdRoot) return false
    val modules = if (path.first() == "prelude") path else path.drop(1)
    if (modules.firstOrNull() != "prelude" || modules.size > 2 || modules.getOrNull(1)?.let { it !in stdPreludeModules } == true) {
        return false
    }

    var items = originalFile.items
    for (segment in currentModPathPrefix) {
        val module = items.filterIsInstance<Item.Mod>().firstOrNull { it.ident.cleanIdent() == segment && !itemHasDocOnlyCfg(it) } ?: break
        if (module.attrs.hasActivePreludeAttribute("no_implicit_prelude")) return false
        items = (module.content as? ModContent.Inline)?.items ?: break
    }
    return true
}

internal fun KotlinJ2KEmitter.resolveQualifiedRustStringLibrarySymbol(segments: List<String>): String? {
    if (segments.size < 2) return null
    val rawName = segments.last()
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val symbolPath =
        when (rawName) {
            "String" -> headerContext.ownedRustStringPath()
            "ToString" -> headerContext.rustToStringTraitPath()
            "FromUtf8Error", "FromUtf16Error" -> "${CoreIntrinsicLowering.resolveAllocNamespace(headerContext)}.string.$rawName"
            "Utf8Error", "ParseBoolError" -> "$coreNs.str.error.$rawName"
            else -> return null
        }
    val root = segments.first()
    val allocNs = CoreIntrinsicLowering.resolveAllocNamespace(headerContext)
    val stdNs = CoreIntrinsicLowering.resolveStdNamespace(headerContext)
    val boundModule = scopeBuilder.resolveModuleBinding(root)?.takeIf { it.isModuleImport }
    if (boundModule != null) {
        val modules = boundModule.importedPath?.split('.').orEmpty()
        val path = (modules + segments.drop(1)).joinToString(".")
        if (path == "$allocNs.string.$rawName" ||
            path == "$stdNs.string.$rawName" ||
            path == "$coreNs.str.$rawName" ||
            path == "$stdNs.str.$rawName"
        ) {
            return symbolPath
        }
        if (modules.joinToString(".") != stdNs) return null
    }
    if (root in inspector.localInlineModuleNames || root in inspector.localExternalModuleNames) return null
    val modules = segments.subList(1, segments.lastIndex)
    val sameCrate = root == "crate" || root in headerContext.selfCrateAliases
    val fromCore = root == "core" || (sameCrate && currentNamespacePrefix() == coreNs)
    val fromStd = root == "std" || boundModule != null || (sameCrate && ownsRustStdNamespace())
    val fromAlloc =
        root == "alloc" ||
            (sameCrate && currentNamespacePrefix() == allocNs) ||
            (
                sameCrate &&
                    modules == listOf("string") &&
                    "string" !in headerContext.crateSubpackageRawLeafNames &&
                    headerContext.crateNamespaces["alloc"] != null
            )
    return when {
        rawName in setOf("Utf8Error", "ParseBoolError") ->
            if ((root == "str" && modules.isEmpty()) ||
                ((modules == listOf("str") || modules == listOf("str", "error")) && (fromStd || fromCore))
            ) {
                symbolPath
            } else {
                null
            }
        modules == listOf("string") && (fromStd || fromAlloc) -> symbolPath
        modules.size == 2 && modules[0] == "prelude" && modules[1] in stdPreludeModules && fromStd -> symbolPath
        else -> null
    }
}

internal fun KotlinJ2KEmitter.resolveRustOwnedStringType(segments: List<String>): String? =
    resolveRustStringLibraryType(segments, "String", headerContext.ownedRustStringPath())

internal fun KotlinJ2KEmitter.resolveRustToStringTrait(segments: List<String>): String? =
    resolveRustStringLibraryType(segments, "ToString", headerContext.rustToStringTraitPath())

private fun KotlinJ2KEmitter.resolveRustStringLibraryType(segments: List<String>, rawName: String, symbolPath: String): String? {
    if (segments.size != 1) {
        return (
            resolveQualifiedRustStringLibrarySymbol(segments)
                ?: resolveQualifiedRustStringLibrarySymbol(rewriteCrateRootAliasAndReexportSegments(segments))
        )?.takeIf { it == symbolPath }
    }
    val raw = segments.single()
    val kotlinName = rustTypeIdentToKotlin(raw)
    if (kotlinName in activeTypeParamNames) return null
    val binding = scopeBuilder.resolveModuleBinding(raw)
    if (binding != null) {
        if (binding.isModuleImport || binding.importedPath != symbolPath) return null
        return if (binding.kotlinName == symbolPath.substringAfterLast('.')) symbolPath else "$symbolPath as ${binding.kotlinName}"
    }
    if (raw != rawName) return null
    if (headerContext.packageName == symbolPath.substringBeforeLast('.') && raw in inspector.declaredTypeNames) return symbolPath
    if (kotlinName in inspector.declaredTypeNames || kotlinName in headerContext.moduleDeclaredTypeNames) return null
    return symbolPath.takeIf { hasStdStringPrelude() }
}

internal fun KotlinJ2KEmitter.isRenderedRustOwnedString(type: String?): Boolean {
    val rendered = type?.removeSuffix("?")?.trim() ?: return false
    val ownedPath = headerContext.ownedRustStringPath()
    if (rendered == ownedPath) return true
    val ownerPackage = ownedPath.substringBeforeLast('.')
    if (rendered == ownedPath.substringAfterLast('.')) {
        return importedSimpleNameToPkg[rendered] == ownerPackage || headerContext.packageName == ownerPackage
    }
    val binding = scopeBuilder.resolveModuleBinding(rendered)
    return binding?.importedPath == ownedPath && binding.kotlinName == rendered
}

internal fun KotlinJ2KEmitter.isRustOwnedStringType(ty: SynType?): Boolean =
    ty
        ?.let(::unwrapSynType)
        ?.unqualifiedPath()
        ?.cleanIdentStrings()
        ?.let(::resolveRustOwnedStringType) != null

internal fun KotlinJ2KEmitter.isRenderedRustStr(type: String?): Boolean =
    type == "kotlin.String" || (type == "String" && kotlinBuiltinTypeName("String") == "String")

internal fun FileHeaderContext.stdOsTypePath(name: String): String {
    val std = CoreIntrinsicLowering.resolveStdNamespace(this)
    if (packageName == "$std.ffi.osstr" ||
        crateSymbolSubpackages[name]?.contains("ffi.osstr") == true ||
        externalCrateSymbolPackages["std"]?.get(name)?.any { it.endsWith(".ffi.osstr") } == true
    ) {
        return "$std.ffi.osstr.$name"
    }
    return "$std.ffi.$name"
}

internal fun KotlinJ2KEmitter.isRenderedStdOsType(type: String?, name: String): Boolean {
    val path = headerContext.stdOsTypePath(name)
    if (type == path) return true
    if (type == null) return false
    return scopeBuilder.resolveModuleBinding(type)?.importedPath == path ||
        (type == name && (importedSimpleNameToPkg[name] == path.substringBeforeLast('.') || headerContext.packageName == path.substringBeforeLast('.')))
}

internal fun KotlinJ2KEmitter.isStdOsStringCopy(type: String?, rustMethod: String): Boolean =
    when (rustMethod) {
        "clone" -> isRenderedStdOsType(type, "OsString")
        "to_owned" -> isRenderedStdOsType(type, "OsStr") || isRenderedStdOsType(type, "OsString")
        else -> false
    }

internal fun KotlinJ2KEmitter.renderStringAsOsStr(arg: Expr, rendered: String, type: String?): String? {
    val text =
        when {
            isRenderedRustStr(type) -> rendered
            isRenderedRustOwnedString(type) -> "${atomicRecvExpr(arg, rendered)}.asStr()"
            else -> return null
        }
    val osStr = bindOrQualifyResolvedCrossSymbol(headerContext.stdOsTypePath("OsStr"))
    return "$osStr.new($text)"
}

internal fun KotlinJ2KEmitter.isRenderedRustParseIntError(type: String?): Boolean {
    val path = headerContext.rustParseIntErrorPath()
    if (type == path) return true
    val name = path.substringAfterLast('.')
    val pkg = path.substringBeforeLast('.')
    return type == name && (importedSimpleNameToPkg[name] == pkg || headerContext.packageName == pkg)
}

internal fun KotlinJ2KEmitter.hasRustToStringReceiver(type: String?): Boolean {
    val rendered = type?.removeSuffix("?")?.trim() ?: return false
    if (rendered == headerContext.rustToStringTraitPath() || resolveRustToStringTrait(listOf(rendered)) != null) return true
    return currentTypeParamTraitBounds[rendered].orEmpty().any { resolveRustToStringTrait(listOf(it)) != null }
}

internal fun KotlinJ2KEmitter.renderRustStringCopy(
    receiver: Expr,
    rendered: String,
    receiverType: String?,
    method: String,
): String? {
    if (isRenderedRustStr(receiverType)) {
        val owner = bindOrQualifyResolvedCrossSymbol(headerContext.ownedRustStringPath())
        return "$owner.from($rendered)"
    }
    if (!isRenderedRustOwnedString(receiverType)) return null
    val atom = atomicRecvExpr(receiver, rendered)
    if (method == "to_owned") return "$atom.clone()"
    val owner = bindOrQualifyResolvedCrossSymbol(headerContext.ownedRustStringPath())
    return "$owner.from($atom.asStr())"
}

internal fun KotlinJ2KEmitter.renderRuntimeRustCharText(expr: Expr, rendered: String, selfTypeName: String?): String? {
    val scalarLiteral = headerContext.scalarChar && (unwrapParenOrGroupExpr(expr) as? Expr.Lit)?.lit is Lit.Char
    if (!scalarLiteral && inferExprRenderedType(expr, selfTypeName)?.let(::isRuntimeRustCharType) != true) return null
    return renderRustCharScalarText(atomicRecvExpr(expr, rendered))
}

internal fun KotlinJ2KEmitter.renderRustCharScalarText(atom: String): String {
    val coreNs = CoreIntrinsicLowering.resolveCoreNamespace(headerContext)
    val encode = bindOrQualifyResolvedCrossSymbol("$coreNs.char.methods.encodeUtf16Raw")
    return "$encode($atom.value, mutableListOf(0u.toUShort(), 0u.toUShort()))" +
        ".map { it.toInt().toChar() }.toCharArray().concatToString()"
}
