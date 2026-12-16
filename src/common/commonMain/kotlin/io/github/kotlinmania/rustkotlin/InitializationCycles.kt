package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.syn.Expr
import io.github.kotlinmania.syn.Generics
import io.github.kotlinmania.syn.ImplItem
import io.github.kotlinmania.syn.Item
import io.github.kotlinmania.syn.Macro
import io.github.kotlinmania.syn.Path
import io.github.kotlinmania.syn.Signature
import io.github.kotlinmania.syn.SynType
import io.github.kotlinmania.syn.gen.Visit

/**
 * The constants of a crate that are in files which need each other while they are initialized.
 *
 * To rustc constants have no order. Kotlin computes the properties of a file together, when anything of the file is first
 * used, and those of a companion object when its class is: where that needs a second file whose properties need the first
 * one, the second reads 0 or null from it, without a word. A constant of such a file is written `by lazy`, which computes it
 * when it is first read.
 */
internal class InitializationCycles(
    private val index: CrateIndex,
) {
    /**
     * A constant or a static, which has a [name], or a function: [unit] is the file or the companion object that it is
     * initialized with. Only a `const fn` runs while a constant is computed, and it cannot call what it holds a pointer to.
     */
    private class Node(
        val unit: List<String>,
        val module: List<String>,
        val owner: CrateItem?,
        val parameters: Set<String>,
        val name: String?,
        val isLiteral: Boolean,
        val visit: (Visit) -> Unit,
    )

    private val ofItems = hashMapOf<List<String>, Node>()
    private val ofTypes = hashMapOf<List<String>, MutableMap<String, MutableList<Node>>>()
    private val ofImplementations = hashMapOf<String, MutableList<Node>>()
    private val nodes = mutableListOf<Node>()

    init {
        for (found in index.items) addItem(found)
        for (impl in index.impls) addImplementation(impl)
    }

    private fun Generics.names(): Set<String> = parameterNames().toSet()

    private fun Signature.isConst(): Boolean = toTokenStream().hasAnyIdent(setOf("const"))

    private fun addItem(found: CrateItem) {
        val unit = index.fileModule(found.module)

        fun constant(
            name: String,
            value: Expr,
        ) = Node(unit, found.module, null, emptySet(), name, value is Expr.Lit) { it.visitExpr(value) }
        val node =
            when (val item = found.item) {
                is Item.Const -> constant(item.ident.cleanIdent(), item.expr)
                is Item.Static -> constant(item.ident.cleanIdent(), item.expr)
                is Item.Fn ->
                    if (item.sig.isConst()) {
                        Node(unit, found.module, null, item.sig.generics.names(), null, false) { it.visitBlock(item.block) }
                    } else {
                        return
                    }
                else -> return
            }
        ofItems[found.path] = node
        nodes += node
    }

    private fun addImplementation(impl: CrateImpl) {
        val owner = (impl.item.selfType as? SynType.Path)?.path?.let { index.resolve(it.cleanIdentStrings(), impl.module) }
        val parameters = impl.item.generics.names()
        val file = index.fileModule(impl.module)
        for (item in impl.item.items) {
            val name: String
            val node: Node
            if (item is ImplItem.Const) {
                name = item.ident.cleanIdent()
                val unit = owner?.let { index.fileModule(it.module) + it.path.last() } ?: file
                node = Node(unit, impl.module, owner, parameters, name, item.expr is Expr.Lit) { it.visitExpr(item.expr) }
            } else if (item is ImplItem.Fn && item.sig.isConst()) {
                name = item.sig.cleanFnName()
                node = Node(file, impl.module, owner, parameters + item.sig.generics.names(), null, false) { it.visitBlock(item.block) }
            } else {
                continue
            }
            owner?.let { ofTypes.getOrPut(it.path, ::hashMapOf).getOrPut(name, ::mutableListOf) += node }
            ofImplementations.getOrPut(name, ::mutableListOf) += node
            nodes += node
        }
    }

    /** What computing [node] reads and calls: for a method, every one of that name in the crate. */
    private fun neededFor(node: Node): Set<Node> {
        val found = linkedSetOf<Node>()

        fun typeOf(path: List<String>): CrateItem? =
            when {
                path.isEmpty() -> null
                path == listOf("Self") -> node.owner
                else -> index.resolve(path, node.module)
            }

        fun add(
            path: List<String>,
            isCalled: Boolean,
        ) {
            fun add(named: List<Node>) = found.addAll(named.filter { isCalled || it.name != null })
            index.resolve(path, node.module)?.let { item -> ofItems[item.path]?.let { add(listOf(it)) } }
            if (path.size == 2 && path.first() in node.parameters) add(ofImplementations[path.last()].orEmpty())
            typeOf(path.dropLast(1))?.let { add(ofTypes[it.path]?.get(path.last()).orEmpty()) }
            // Naming a variant, or making a value, initializes the companion object of the type too.
            for (type in listOfNotNull(typeOf(path), typeOf(path.dropLast(1)))) {
                add(
                    ofTypes[type.path]
                        ?.values
                        .orEmpty()
                        .flatten()
                        .filter { it.name != null },
                )
            }
        }
        node.visit(
            object : Visit() {
                override fun visitPath(p: Path) {
                    add(p.cleanIdentStrings(), isCalled = false)
                    super.visitPath(p)
                }

                override fun visitExprCall(e: Expr.Call) {
                    (e.func as? Expr.Path)?.let { add(it.path.cleanIdentStrings(), isCalled = true) }
                    super.visitExprCall(e)
                }

                override fun visitExprMethodCall(e: Expr.MethodCall) {
                    found += ofImplementations[e.method.cleanIdent()].orEmpty()
                    super.visitExprMethodCall(e)
                }

                override fun visitMacro(m: Macro) {
                    index.macroArguments.listOf(m)?.let(::visitExpr)
                    super.visitMacro(m)
                }

                // A closure in a constant runs when the constant is used.
                override fun visitExprClosure(e: Expr.Closure) = Unit
            },
        )
        return found
    }

    private val needed: Map<Node, Set<Node>> = nodes.associateWith(::neededFor)

    /** The files and companion objects that computing [value] initializes. */
    private fun unitsFor(value: Node): Set<List<String>> {
        val units = linkedSetOf<List<String>>()
        val seen = hashSetOf<Node>()
        val open = ArrayDeque(listOf(value))
        while (open.isNotEmpty()) {
            for (next in needed.getValue(open.removeFirst())) {
                units += next.unit
                if (next.name == null && seen.add(next)) open += next
            }
        }
        return units
    }

    /** The constants of such files by their names, each with the module of its file. */
    val constants: Set<Pair<List<String>, String>> = constantsInCycles()

    private fun constantsInCycles(): Set<Pair<List<String>, String>> {
        val values = nodes.filter { it.name != null && !it.isLiteral }.groupBy { it.unit }
        val needs = values.mapValues { (unit, own) -> own.flatMap(::unitsFor).filter { it in values && it != unit }.toSet() }

        fun reachesItself(unit: List<String>): Boolean {
            val seen = hashSetOf<List<String>>()
            val open = ArrayDeque(needs.getValue(unit))
            while (open.isNotEmpty()) {
                val next = open.removeFirst()
                if (next == unit) return true
                if (seen.add(next)) open += needs.getValue(next)
            }
            return false
        }
        return values
            .filterKeys(::reachesItself)
            .values
            .flatten()
            .map { index.fileModule(it.module) to it.name!! }
            .toSet()
    }
}
