package io.github.twelnina.sabr.innertube

import com.google.javascript.jscomp.CodePrinter
import com.google.javascript.jscomp.Compiler
import com.google.javascript.jscomp.CompilerOptions
import com.google.javascript.jscomp.NodeTraversal
import com.google.javascript.jscomp.NodeUtil
import com.google.javascript.jscomp.SourceFile
import com.google.javascript.rhino.IR
import com.google.javascript.rhino.Node
import com.google.javascript.rhino.Token

internal actual fun extractNTransformScript(baseJs: String): NParameterTransformScript {
    val compiler = Compiler()
    val options = CompilerOptions().apply {
        languageIn = CompilerOptions.LanguageMode.ECMASCRIPT_NEXT
    }
    compiler.initOptions(options)

    val script = compiler.parse(SourceFile.fromCode("base.js", baseJs))
    val error = compiler.errors.firstOrNull()
    if (error != null) {
        throw NTransformException("Failed to parse player base.js: $error")
    }
    if (script == null || !script.isScript) {
        throw NTransformException("Failed to parse player base.js: missing script node")
    }

    val bindings = indexPlayerBindings(compiler, script)
    val factories = findNUrlFactories(script, bindings)
    if (factories.isNotEmpty()) return assembleNUrlTransform(baseJs, script, factories)

    val call = findNTransformExpression(script, bindings)
    val declaration = bindings.declarations[call.function]
        ?: throw NTransformException("Failed to locate the n transform function declaration")
    val scope = checkNotNull(declaration.parent?.parent)
    val wrapper = NodeUtil.getEnclosingFunction(scope)
    val wrapperCall = wrapper?.parent?.takeIf {
        val statement = it.parent
        it.isCall && it.firstChild === wrapper && statement?.isExprResult == true && statement.parent === script
    }
    if (scope !== script && (wrapper?.lastChild !== scope || wrapperCall == null)) {
        throw NTransformException("Unsupported scope for the n transform function")
    }

    val wrapperArguments = generateSequence(wrapper?.next) { it.next }.toList()
    val dependencies = try {
        collectTransformDefinitions(
            bindings,
            declaration,
            listOf(call.firstArgument, call.secondArgument),
            wrapper,
            wrapperArguments,
            script,
            scope
        )
    } catch (_: NTransformException) {
        return assemblePlayerScope(script, scope, wrapper, call, options)
    }
    return assembleTransformScript(baseJs, script, scope, wrapper, wrapperCall, wrapperArguments, dependencies, call)
}

private data class NTransformCall(
    val function: Node,
    val firstArgument: Int,
    val secondArgument: Int
) {
    val parameterName: String get() = if (function.string == "n") "input" else "n"

    val expression: String
        get() {
            val name = function.string
            return "($parameterName) => $name($firstArgument, $secondArgument, $parameterName)"
        }
}

private data class TableLookup(val table: Node, val index: Node)

private fun findNTransformExpression(script: Node, bindings: PlayerBindings): NTransformCall {
    val tables = script.walk().mapNotNull { it.readStringTable(bindings) }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, initializers) -> initializers.singleOrNull() }

    val candidates = script.walk()
        .mapNotNull { it.readNTransformCall(bindings, tables) }
        .take(2)
        .toList()

    return candidates.singleOrNull() ?: throw NTransformException("Failed to locate a unique n transform call in player base.js")
}

private data class PlayerBindings(
    val declarations: Map<Node, Node>,
    val assignments: Map<Node, List<Node>>,
    val writes: Map<Node, List<Node>>,
    val propertyWrites: Map<Node, List<Node>>
)

private fun indexPlayerBindings(compiler: Compiler, script: Node): PlayerBindings {
    val declarations = mutableMapOf<Node, Node>()
    val assignments = mutableMapOf<Node, MutableList<Node>>()
    val writes = mutableMapOf<Node, MutableList<Node>>()
    val propertyWrites = mutableMapOf<Node, MutableList<Node>>()

    NodeTraversal.traverse(compiler, script, object : NodeTraversal.AbstractPostOrderCallback() {
        override fun visit(traversal: NodeTraversal, node: Node, parent: Node?) {
            if (!node.isName || node.string.isEmpty()) return
            val declaration = traversal.scope.getVar(node.string)?.nameNode ?: return
            declarations[node] = declaration

            if (node !== declaration && NodeUtil.isLValue(node)) {
                writes.getOrPut(declaration) { mutableListOf() }.add(node)
            }

            var target = node
            while (target.parent?.let { (it.isGetProp || it.isGetElem) && it.firstChild === target } == true) {
                target = checkNotNull(target.parent)
            }
            if (target !== node && (NodeUtil.isLValue(target) || target.parent?.token == Token.DELPROP)) {
                propertyWrites.getOrPut(declaration) { mutableListOf() }.add(target)
            }

            if (parent?.isAssign == true && parent.firstChild === node) {
                val statement = parent.parent
                if (statement?.isExprResult == true && statement.parent === declaration.parent?.parent) {
                    assignments.getOrPut(declaration) { mutableListOf() }.add(checkNotNull(node.next))
                }
            }
        }
    })

    return PlayerBindings(declarations, assignments, writes, propertyWrites)
}

private data class DependencyVisit(val expression: Node, val arguments: List<Int?>)

private data class TransformDependencies(val definitions: Map<Node, Node>, val propertyWrites: Set<Node>)

private fun PlayerBindings.findWritesFromInitializationCalls(script: Node, scope: Node): Map<Node, Set<String?>> {
    val functionWrites = mutableMapOf<Node, MutableList<Pair<Node, String?>>>()
    for (index in listOf(writes, propertyWrites)) {
        for ((declaration, targets) in index) {
            for (target in targets) {
                val function = NodeUtil.getEnclosingFunction(target) ?: continue
                if (!declaration.isDescendantOf(function)) {
                    functionWrites.getOrPut(function) { mutableListOf() }.add(declaration to target.writtenProperty())
                }
            }
        }
    }

    val pending = ArrayDeque(listOf(script, scope).distinct())
    val visited = mutableSetOf<Node>()
    val affected = mutableMapOf<Node, MutableSet<String?>>()
    while (pending.isNotEmpty()) {
        val body = pending.removeFirst()
        for (node in body.walk { !it.isFunction }) {
            if (!node.isCall && !node.isNew) continue
            val callee = checkNotNull(node.firstChild)
            val function = if (callee.isFunction) callee else declarations[callee]?.let { initializers(it).singleOrNull() }
            if (function?.isFunction != true || function.lastChild === scope || !visited.add(function)) continue

            for ((declaration, property) in functionWrites[function].orEmpty()) {
                affected.getOrPut(declaration) { mutableSetOf() }.add(property)
            }
            pending.addLast(checkNotNull(function.lastChild))
        }
    }
    return affected
}

private fun Node.referencedProperty(): String? {
    val member = parent?.takeIf { it.firstChild === this } ?: return null
    return when (member.token) {
        Token.GETPROP, Token.OPTCHAIN_GETPROP -> member.string
        Token.GETELEM, Token.OPTCHAIN_GETELEM -> member.secondChild?.takeIf { it.isStringLit }?.string
        else -> null
    }
}

private fun Node.writtenProperty(): String? {
    val root = generateSequence(this) { target ->
        target.firstChild?.takeIf { target.isGetProp || target.isGetElem }
    }.last()
    return if (root === this) null else root.referencedProperty()
}

private fun collectTransformDefinitions(
    bindings: PlayerBindings,
    transform: Node,
    arguments: List<Int?>,
    wrapper: Node?,
    wrapperArguments: List<Node>,
    script: Node,
    scope: Node
): TransformDependencies {
    val definitions = findDependencyInitializers(bindings, setOf(transform)).toMutableMap()
    val function = definitions.getValue(transform)
    if (!function.isFunction) {
        throw NTransformException("The n transform declaration does not initialize a function")
    }

    val pending = ArrayDeque<DependencyVisit>()
    pending.addLast(DependencyVisit(function, arguments))
    wrapperArguments.forEach { pending.addLast(DependencyVisit(it, emptyList())) }
    val visited = mutableMapOf<Node, List<Int?>>()
    val propertyWrites = linkedSetOf<Node>()
    val wrapperParameters = wrapper?.secondChild
    val literalArguments = generateSequence(wrapperParameters?.firstChild) { it.next }
        .zip(wrapperArguments.asSequence().takeWhile { !it.isSpread })
        .filter { (parameter, argument) -> parameter.isName && (argument.isObjectLit || argument.isArrayLit) }
        .map { (parameter, _) -> parameter }
        .toSet()
    val initializedByCalls = bindings.findWritesFromInitializationCalls(script, scope)
    val checkedProperties = mutableMapOf<Node, MutableSet<String?>>()

    while (pending.isNotEmpty()) {
        val (expression, argumentsAtCall) = pending.removeFirst()
        val incoming = if (argumentsAtCall.any { it != null } && expression.hasNamedSelfReference(bindings)) {
            emptyList()
        } else {
            argumentsAtCall
        }
        val previous = visited[expression]
        // Discard a constant if any path uses a different or unknown value.
        val known = (previous?.mapIndexed { index, value ->
            value?.takeIf { incoming.getOrNull(index) == it }
        } ?: incoming).dropLastWhile { it == null }
        if (known == previous) continue
        visited[expression] = known

        val references = findExternalReferences(bindings, expression, known)
        val localReferences = references.filterKeys {
            wrapperParameters == null || it.parent !== wrapperParameters
        }
        if (!expression.isFunction && references.size != localReferences.size && expression !in propertyWrites) {
            throw NTransformException("A dependency initializer requires the player scope")
        }
        val unresolved = localReferences.keys - definitions.keys
        if (unresolved.isNotEmpty()) {
            definitions.putAll(findDependencyInitializers(bindings, unresolved))
        }
        for ((declaration, uses) in localReferences) {
            val initializer = definitions.getValue(declaration)
            val callArguments = if (initializer.isFunction) {
                commonCallArguments(expression, uses, known)
            } else {
                emptyList()
            }
            pending.addLast(DependencyVisit(initializer, callArguments))
        }
        for ((declaration, uses) in references) {
            // Parameters backed by existing objects can have aliases outside this scope.
            if (wrapperParameters != null && declaration.parent === wrapperParameters && declaration !in literalArguments) {
                continue
            }
            val checked = checkedProperties.getOrPut(declaration) { mutableSetOf() }
            val properties = uses.map { it.referencedProperty() }.toSet() - checked
            if (null in checked || properties.isEmpty()) continue
            checked.addAll(properties)

            fun affectsReference(property: String?): Boolean =
                property == null || null in properties || property in properties

            if (initializedByCalls[declaration].orEmpty().any(::affectsReference)) {
                throw NTransformException("An initialization call writes to ${declaration.string}")
            }
            for (target in bindings.propertyWrites[declaration].orEmpty()) {
                if (!affectsReference(target.writtenProperty())) continue
                val enclosingFunction = NodeUtil.getEnclosingFunction(target)
                if (enclosingFunction != null && enclosingFunction !== wrapper) continue

                val statement = target.parent?.parent?.takeIf {
                    it.isExprResult && (it.parent === script || it.parent === scope)
                } ?: throw NTransformException("A property write requires the player scope")
                if (propertyWrites.add(statement)) {
                    pending.addLast(DependencyVisit(statement, emptyList()))
                }
            }
        }
    }

    return TransformDependencies(definitions, propertyWrites)
}

private fun Node.hasNamedSelfReference(bindings: PlayerBindings): Boolean {
    val name = firstChild?.takeIf { isFunction && it.isName && it.string.isNotEmpty() } ?: return false
    return walk().any { it !== name && bindings.declarations[it] === name }
}

private data class SourceStatement(val offset: Int, val text: String)

private fun assembleTransformScript(
    baseJs: String,
    script: Node,
    scope: Node,
    wrapper: Node?,
    wrapperCall: Node?,
    wrapperArguments: List<Node>,
    dependencies: TransformDependencies,
    call: NTransformCall
): NParameterTransformScript {
    val globals = mutableListOf<SourceStatement>()
    val locals = mutableListOf<SourceStatement>()
    for ((declaration, initializer) in dependencies.definitions) {
        val statements = when (declaration.parent?.parent) {
            script -> globals
            scope -> locals
            else -> throw NTransformException("Unsupported scope for n transform dependency ${declaration.string}")
        }
        statements.addAll(renderDefinition(baseJs, declaration, initializer))
    }
    for (statement in dependencies.propertyWrites) {
        val statements = if (statement.parent === script) globals else locals
        statements.add(SourceStatement(statement.sourceOffset, CodePrinter.Builder(statement).build()))
    }

    var entry = call.expression
    if (wrapper != null && wrapperCall != null) {
        val names = script.walk().filter { it.isName }.map { it.string }.toHashSet()
        val export = generateSequence("_sabrNTransform") { "${it}_" }.first { it !in names }
        val header = baseJs.substring(wrapper.sourceOffset, scope.sourceOffset)
        val initializer = buildString {
            append("var ").append(export).append(" = (").append(header).appendLine("{")
            if (wrapper.isUseStrict || scope.isUseStrict) appendLine("\"use strict\";")
            locals.sortedBy { it.offset }.forEach { appendLine(it.text) }
            append("return (").append(entry).appendLine(");")
            append("})(")
            append(wrapperArguments.joinToString(",\n") { argument ->
                val source = argument.sourceText(baseJs)
                if (argument.isComma) "($source)" else source
            })
            appendLine(");")
        }
        globals.add(SourceStatement(wrapperCall.sourceOffset, initializer))
        entry = export
    }

    val source = buildString {
        if (script.isUseStrict) appendLine("\"use strict\";")
        globals.sortedBy { it.offset }.forEach { appendLine(it.text) }
    }
    return NParameterTransformScript(source, entry)
}

private fun renderDefinition(baseJs: String, declaration: Node, value: Node): List<SourceStatement> {
    val parent = checkNotNull(declaration.parent)
    if (NodeUtil.isFunctionDeclaration(parent)) {
        return listOf(SourceStatement(value.sourceOffset, value.sourceText(baseJs)))
    }
    val keyword = when (parent.token) {
        Token.VAR -> "var"
        Token.LET -> "let"
        Token.CONST -> "const"
        else -> throw NTransformException("Unsupported declaration for n transform dependency ${declaration.string}")
    }
    val name = declaration.string
    val expression = value.sourceText(baseJs)
    if (declaration.firstChild === value) {
        return listOf(SourceStatement(value.sourceOffset, "$keyword $name = ($expression);"))
    }
    return listOf(
        SourceStatement(declaration.sourceOffset, "$keyword $name;"),
        SourceStatement(value.sourceOffset, "$name = ($expression);")
    )
}

private fun Node.sourceText(baseJs: String): String =
    baseJs.substring(sourceOffset, sourceOffset + length)

private fun findExternalReferences(
    playerBindings: PlayerBindings,
    expression: Node,
    knownArguments: List<Int?>
): Map<Node, List<Node>> {
    val references = linkedMapOf<Node, MutableList<Node>>()
    val bindings = expression.unchangedParameterValues(knownArguments)
    val body = expression.lastChild

    val nodes = expression.walk { node ->
        val parent = node.parent
        if (bindings.isEmpty() || parent?.isIf != true || parent.parent !== body) {
            return@walk true
        }
        val condition = checkNotNull(parent.firstChild)
        if (node === condition) return@walk true
        val result = condition.evaluateCondition(bindings) ?: return@walk true
        (node === condition.next) == result
    }

    for (node in nodes) {
        val declaration = playerBindings.declarations[node] ?: continue
        if (declaration !== expression && !declaration.isDescendantOf(expression)) {
            references.getOrPut(declaration) { mutableListOf() }.add(node)
        }
    }

    return references
}

private fun commonCallArguments(
    caller: Node,
    references: List<Node>,
    callerArguments: List<Int?>
): List<Int?> {
    val calls = references.map { reference ->
        val call = reference.parent?.takeIf { it.isCall && it.firstChild === reference }
            ?: return emptyList()
        readKnownCallArguments(caller, call, callerArguments)
    }
    val first = calls.firstOrNull() ?: return emptyList()
    return first.mapIndexed { index, value ->
        value?.takeIf { calls.all { arguments -> arguments.getOrNull(index) == value } }
    }
}

private fun readKnownCallArguments(
    caller: Node,
    call: Node,
    callerArguments: List<Int?>
): List<Int?> {
    val body = caller.lastChild ?: return emptyList()
    if (NodeUtil.getEnclosingFunction(call) !== caller || !call.isDescendantOf(body)) return emptyList()

    val bindings = caller.unchangedParameterValues(callerArguments).toMutableMap()
    val declaration = body.firstChild
        ?.takeIf { it.isVar && it.childCount == 1 && !call.isDescendantOf(it) }
        ?.firstChild
        ?.takeIf { it.isName }

    if (bindings.isNotEmpty() && declaration != null) {
        val name = declaration.string
        val hasOtherWrite = caller.walk().any {
            it !== declaration && it.isName && it.string == name && NodeUtil.isLValue(it)
        }
        if (!hasOtherWrite) {
            val value = declaration.firstChild?.evaluateInteger(bindings)
            if (value != null) bindings[name] = value
        }
    }

    val callee = call.firstChild ?: return emptyList()
    return generateSequence(callee.next) { it.next }
        .takeWhile { !it.isSpread }
        .map { it.evaluateInteger(bindings) }
        .toList()
}

private fun Node.unchangedParameterValues(arguments: List<Int?>): Map<String, Int> {
    if (arguments.isEmpty()) return emptyMap()

    val parameters = secondChild?.takeIf { it.isParamList } ?: return emptyMap()
    val parameterNodes = generateSequence(parameters.firstChild) { it.next }
        .take(arguments.size)
        .toList()
    if (parameterNodes.any { !it.isName }) return emptyMap()
    if (parameterNodes.map { it.string }.toSet().size != parameterNodes.size) return emptyMap()

    val parameterSet = parameterNodes.toSet()
    val reassignedNames = mutableSetOf<String>()
    for (node in walk()) {
        if (node.token == Token.WITH) return emptyMap()
        if (!node.isName) continue
        // Sloppy-mode arguments and direct eval can change parameters indirectly.
        if (node.string == "arguments" || node.string == "eval") return emptyMap()
        if (node !in parameterSet && NodeUtil.isLValue(node)) {
            reassignedNames.add(node.string)
        }
    }

    return parameterNodes.zip(arguments).mapNotNull { (parameter, argument) ->
        argument?.let { parameter.string to it }
    }.toMap() - reassignedNames
}

private fun Node.evaluateInteger(bindings: Map<String, Int>): Int? =
    evaluateInteger { if (it.isName) bindings[it.string] else null }

private fun Node.evaluateInteger(resolveReference: (Node) -> Int?): Int? {
    if (isName || isGetProp || isGetElem) return resolveReference(this)
    if (isNumber) {
        val number = double
        return number.toInt().takeIf { it.toDouble() == number }
    }

    val left = firstChild ?: return null
    if (token == Token.NEG) {
        return left.evaluateInteger(resolveReference)?.let { (-it.toLong()).toIntIfInRange() }
    }
    val right = left.next ?: return null
    val lhs = left.evaluateInteger(resolveReference) ?: return null
    val rhs = right.evaluateInteger(resolveReference) ?: return null

    return token.applyIntegerOperator(lhs, rhs)
}

private fun Token.applyIntegerOperator(lhs: Int, rhs: Int): Int? =
    when (this) {
        Token.ADD -> (lhs.toLong() + rhs).toIntIfInRange()
        Token.SUB -> (lhs.toLong() - rhs).toIntIfInRange()
        Token.MOD -> if (rhs == 0) null else lhs % rhs
        Token.BITXOR -> lhs xor rhs
        Token.BITAND -> lhs and rhs
        Token.BITOR -> lhs or rhs
        Token.LSH -> lhs shl rhs
        Token.RSH -> lhs shr rhs
        else -> null
    }

private fun Long.toIntIfInRange(): Int? = toInt().takeIf { it.toLong() == this }

private fun Node.evaluateCondition(bindings: Map<String, Int>): Boolean? {
    val left = firstChild ?: return null
    val right = left.next ?: return null

    if (token == Token.AND || token == Token.OR) {
        val lhs = left.evaluateCondition(bindings) ?: return null
        return if ((token == Token.OR) == lhs) lhs else right.evaluateCondition(bindings)
    }

    val lhs = left.evaluateInteger(bindings) ?: return null
    val rhs = right.evaluateInteger(bindings) ?: return null
    return when (token) {
        Token.LT -> lhs < rhs
        Token.LE -> lhs <= rhs
        Token.GT -> lhs > rhs
        Token.GE -> lhs >= rhs
        Token.EQ, Token.SHEQ -> lhs == rhs
        Token.NE, Token.SHNE -> lhs != rhs
        else -> null
    }
}

private fun PlayerBindings.initializers(declaration: Node): List<Node> {
    val parent = checkNotNull(declaration.parent)
    val initializer = when {
        NodeUtil.isNameDeclaration(parent) -> declaration.firstChild
        NodeUtil.isFunctionDeclaration(parent) -> parent
        else -> null
    }
    return listOfNotNull(initializer) + assignments[declaration].orEmpty()
}

private fun findDependencyInitializers(bindings: PlayerBindings, declarations: Set<Node>): Map<Node, Node> =
    declarations.associateWith { declaration ->
        bindings.initializers(declaration).singleOrNull()
            ?: throw NTransformException("Failed to resolve a unique initializer for ${declaration.string}")
    }

private fun Node.walk(includeSubtree: (Node) -> Boolean = { true }): Sequence<Node> = sequence {
    val pending = ArrayDeque<Node>()
    pending.addLast(this@walk)
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        if (!includeSubtree(node)) continue
        yield(node)

        var child = node.lastChild
        while (child != null) {
            pending.addLast(child)
            child = child.previous
        }
    }
}

private fun Node.readStringTable(bindings: PlayerBindings): Pair<Node, List<String?>>? {
    val (target, initializer) = when {
        isAssign -> firstChild to lastChild
        isName && parent?.let(NodeUtil::isNameDeclaration) == true -> this to firstChild
        else -> return null
    }
    val declaration = bindings.declarations[target] ?: return null
    val value = initializer ?: return null
    if (value.isArrayLit) {
        val entries = ArrayList<String?>(value.childCount)
        for (entry in value.directChildren()) {
            if (entry.isSpread) return null
            entries.add(entry.takeIf { it.isStringLit }?.string)
        }
        return declaration to entries
    }

    val call = value.takeIf { it.isCall && it.childCount == 2 } ?: return null
    val member = call.firstChild?.takeIf { it.isGetProp && it.string == "split" } ?: return null
    val text = member.firstChild?.takeIf { it.isStringLit }?.string ?: return null
    val delimiter = member.next?.takeIf { it.isStringLit }?.string ?: return null
    val entries = if (delimiter.isEmpty()) text.map(Char::toString) else text.split(delimiter)

    return declaration to entries
}

private fun Node.readNTransformCall(bindings: PlayerBindings, tables: Map<Node, List<String?>?>): NTransformCall? {
    if (!isCall || childCount != 3) return null

    val method = firstChild?.takeIf { it.isGetElem } ?: return null
    val key = method.next ?: return null
    val result = key.next?.takeIf { it.isName } ?: return null

    val methodLookup = method.secondChild?.readTableLookup() ?: return null
    val keyLookup = key.readTableLookup() ?: return null
    val tableBinding = bindings.declarations[methodLookup.table] ?: return null
    if (bindings.declarations[keyLookup.table] !== tableBinding) return null

    val base = methodLookup.index.firstChild?.takeIf { it.isName } ?: return null
    val baseBinding = bindings.declarations[base] ?: return null
    val methodMask = methodLookup.index.xorMask() ?: return null
    val keyMask = keyLookup.index.xorMask() ?: return null
    if (bindings.declarations[keyLookup.index.firstChild] !== baseBinding) return null

    val table = tables[tableBinding] ?: return null
    // The obfuscated dispatcher can compute its base from runtime parameters.
    val baseValue = bindings.constantInteger(base) ?: table.indices
        .singleOrNull { table[it] == "set" && table.getOrNull(it xor methodMask xor keyMask) == "n" }
        ?.xor(methodMask) ?: return null
    if (table.getOrNull(baseValue xor methodMask) != "set" || table.getOrNull(baseValue xor keyMask) != "n") {
        return null
    }

    val initializer = findTransformInitializer(result, bindings)
        ?.takeIf { it.isCall && it.childCount == 4 } ?: return null
    val function = initializer.firstChild?.takeIf { it.isName } ?: return null
    val resolveArgument: (Node) -> Int? = { reference ->
        bindings.constantInteger(reference) ?: baseValue.takeIf { bindings.declarations[reference] === baseBinding }
    }
    val firstArgument = initializer.getChildAtIndex(1).evaluateInteger(resolveArgument) ?: return null
    val secondArgument = initializer.getChildAtIndex(2).evaluateInteger(resolveArgument) ?: return null
    if (!initializer.getChildAtIndex(3).isName) return null

    return NTransformCall(function, firstArgument, secondArgument)
}

private fun Node.readTableLookup(): TableLookup? {
    if (!isGetElem) return null

    val table = firstChild?.takeIf { it.isName } ?: return null
    val index = table.next ?: return null
    return TableLookup(table, index)
}

private fun Node.xorMask(): Int? {
    if (token != Token.BITXOR) return null

    val left = firstChild?.takeIf { it.isName } ?: return null
    val right = left.next?.takeIf { it.isNumber } ?: return null
    val number = right.double
    return number.toInt().takeIf { it.toDouble() == number }
}

private fun PlayerBindings.constantInteger(reference: Node): Int? {
    fun resolve(node: Node): Int? {
        val declaration = declarations[node] ?: return null
        val statement = declaration.parent?.takeIf(NodeUtil::isNameDeclaration) ?: return null
        val assigned = assignments[declaration].orEmpty()
        if (assigned.size != writes[declaration].orEmpty().size || !node.isDescendantOf(statement.parent)) return null

        val initializer = (listOfNotNull(declaration.firstChild) + assigned)
            .filter { it.sourceOffset + it.length <= node.sourceOffset }
            .maxByOrNull { it.sourceOffset } ?: return null
        return initializer.evaluateInteger(::resolve)
    }
    return resolve(reference)
}

private fun Node.findTransformInitializer(result: Node, bindings: PlayerBindings): Node? {
    val declaration = bindings.declarations[result] ?: return null
    var expression = this
    var enclosing = expression.parent
    while (enclosing?.isComma == true) {
        if (enclosing.lastChild === expression) {
            var previous = enclosing.firstChild
            while (previous?.isComma == true) previous = previous.lastChild
            if (previous?.isAssign == true && bindings.declarations[previous.firstChild] === declaration) {
                return previous.lastChild
            }
            return null
        }
        expression = enclosing
        enclosing = expression.parent
    }

    val declarationStatement = enclosing?.takeIf { it.isExprResult }?.previous
        ?.takeIf { NodeUtil.isNameDeclaration(it) } ?: return null
    return generateSequence(declarationStatement.firstChild) { it.next }
        .firstOrNull { it === declaration }?.firstChild
}

private fun assemblePlayerScope(
    script: Node,
    scope: Node,
    wrapper: Node?,
    call: NTransformCall,
    options: CompilerOptions
): NParameterTransformScript {
    val export = generateSequence("_sabrNTransform") { "${it}_" }
        .first { candidate -> script.walk().none { it.matchesName(candidate) } }
    val transform = IR.arrowFunction(
        IR.name(""),
        IR.paramList(IR.name(call.parameterName)),
        IR.call(
            IR.name(call.function.string),
            IR.number(call.firstArgument.toDouble()),
            IR.number(call.secondArgument.toDouble()),
            IR.name(call.parameterName)
        )
    )
    script.addChildToFront(IR.`var`(IR.name(export)))
    if (scope !== script && (wrapper?.isUseStrict == true || scope.isUseStrict)) {
        scope.addChildToFront(IR.exprResult(IR.string("use strict")))
    }
    scope.addChildToBack(IR.exprResult(IR.assign(IR.name(export), transform)))
    val source = CodePrinter.Builder(script).setCompilerOptions(options).build()
    val strict = if (script.isUseStrict) "\"use strict\";\n" else ""
    return NParameterTransformScript("$strict$N_PLAYER_SETUP\n$source", export)
}

private val N_PLAYER_SETUP = """
    if (typeof XMLHttpRequest === "undefined") globalThis.XMLHttpRequest = { prototype: {} };
    if (typeof document === "undefined") globalThis.document = {};
    if (typeof navigator === "undefined") globalThis.navigator = {};
    if (typeof self === "undefined") globalThis.self = globalThis;
    if (typeof window === "undefined") globalThis.window = globalThis;
    if (typeof location === "undefined") {
        globalThis.location = typeof URL === "function"
            ? new URL("https://www.youtube.com/watch")
            : {
                protocol: "https:", host: "www.youtube.com", hostname: "www.youtube.com",
                origin: "https://www.youtube.com", href: "https://www.youtube.com/watch",
                pathname: "/watch", search: "", hash: "", port: ""
            };
    }
""".trimIndent()

private data class FactoryReference(val declaration: Node, val properties: List<String> = emptyList())

private data class FactoryCall(val prefix: List<Int> = emptyList(), val unbound: Boolean = false)

private data class FactoryProperty(val reference: FactoryReference, val receiver: Node, val value: Int)

private data class NUrlFactory(
    val scope: Node,
    val target: Node,
    val call: FactoryCall = FactoryCall(),
    val property: FactoryProperty? = null
)

private fun PlayerBindings.factoryReference(node: Node): FactoryReference? {
    if (node.isName) return declarations[node]?.let(::FactoryReference)
    val property = node.staticPropertyName() ?: return null
    val receiver = node.firstChild?.let(::factoryReference) ?: return null
    return receiver.copy(properties = receiver.properties + property)
}

private fun Node.staticPropertyName(): String? {
    if (isGetProp) return string
    if (!isGetElem) return null
    val key = secondChild ?: return null
    return if (key.isStringLit) key.string else key.evaluateInteger { null }?.toString()
}

private fun PlayerBindings.factoryCallSites(script: Node): Map<FactoryReference, List<Node>> =
    script.walk().filter { it.isCall }.mapNotNull { call ->
        val callee = checkNotNull(call.firstChild)
        val target = generateSequence(callee) { if (it.isComma) it.lastChild else null }.last()
        val reference = factoryReference(target) ?: return@mapNotNull null
        reference to call
    }.groupBy({ it.first }, { it.second })

private fun PlayerBindings.readFactoryCall(call: Node, reference: FactoryReference): FactoryCall {
    val callee = checkNotNull(call.firstChild)
    val prefix = generateSequence(callee.next) { it.next }.take(2)
        .takeWhile { it.next?.isSpread == false }
        .map { it.evaluateInteger(::constantInteger) }
        .takeWhile { it != null }
        .filterNotNull()
        .toList()
    val unbound = reference.properties.isNotEmpty() && (callee.isComma || call.getBooleanProp(Node.FREE_CALL))
    return FactoryCall(prefix, unbound)
}

private fun findNUrlFactories(script: Node, bindings: PlayerBindings): List<NUrlFactory> {
    val scopes = sequenceOf(script) + script.directChildren().mapNotNull { statement ->
        val call = statement.firstChild?.takeIf { statement.isExprResult && it.isCall }
        val callee = call?.firstChild ?: return@mapNotNull null
        val wrapper = when {
            callee.isFunction -> callee
            callee.isGetProp && (callee.string == "call" || callee.string == "apply") -> callee.firstChild
            else -> null
        }
        wrapper?.takeIf { it.isFunction }?.lastChild?.takeIf { it.isBlock }
    }
    val tables by lazy {
        script.walk().mapNotNull { it.readStringTable(bindings) }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, values) -> values.singleOrNull() }
    }
    val callSites by lazy { bindings.factoryCallSites(script) }

    return buildList {
        for (scope in scopes) {
            for (statement in scope.directChildren()) {
                for ((target, function) in statement.urlFactoryDefinitions()) {
                    val body = function.lastChild?.takeIf { it.isBlock } ?: continue
                    val returned = body.walk { !it.isFunction }
                        .filter { it.isReturn }
                        .mapNotNull { bindings.declarations[it.firstChild] }
                        .toSet()
                    if (returned.isEmpty()) continue

                    val calls = body.walk { !it.isFunction }.filter { call ->
                        val method = call.firstChild
                        call.isCall && call.childCount == 3 &&
                            (method?.isGetProp == true || method?.isGetElem == true) &&
                            bindings.declarations[method.firstChild] in returned
                    }.toList()
                    if (calls.isEmpty()) continue

                    fun matches(call: Node, factory: NUrlFactory): Boolean {
                        val method = checkNotNull(call.firstChild)
                        val key = checkNotNull(method.next)
                        val value = checkNotNull(key.next)

                        fun readString(node: Node): String? {
                            if (node.isStringLit) return node.string
                            if (!node.isGetElem) return null
                            val table = bindings.declarations[node.firstChild] ?: return null
                            val index = node.secondChild?.evaluateInteger {
                                bindings.resolveFactoryInteger(it, function, factory)
                            } ?: return null
                            return tables[table]?.getOrNull(index)
                        }

                        val methodName = if (method.isGetProp) method.string else method.secondChild?.let(::readString)
                        return methodName == "set" && readString(key) == "alr" && readString(value) == "yes"
                    }

                    val factory = NUrlFactory(scope, target)
                    val reference = bindings.factoryReference(target)
                    val matchesWithoutPrefix = calls.any { matches(it, factory) }
                    val seenCalls = if (reference != null && (reference.properties.isNotEmpty() || !matchesWithoutPrefix)) {
                        callSites[reference].orEmpty().map { bindings.readFactoryCall(it, reference) }
                    } else {
                        emptyList()
                    }
                    val unbound = seenCalls.isNotEmpty() && seenCalls.all { it.unbound }
                    val ordinaryCalls = (seenCalls + FactoryCall(unbound = unbound)).distinct()
                        .map { factory.copy(call = it) }
                        .filter { candidate -> calls.any { matches(it, candidate) } }
                    if (ordinaryCalls.isNotEmpty()) {
                        addAll(ordinaryCalls)
                    } else {
                        addAll(calls.flatMap { call ->
                            bindings.recoverFactoryCalls(
                                call, function, factory.copy(call = FactoryCall(unbound = unbound)), tables
                            )
                                .filter { matches(call, it) }
                        }.distinct())
                    }
                }
            }
        }
    }
}

private fun Node.directChildren(): Sequence<Node> = generateSequence(firstChild) { it.next }

private fun Node.urlFactoryDefinitions(): List<Pair<Node, Node>> = when {
    NodeUtil.isFunctionDeclaration(this) -> listOf(checkNotNull(firstChild) to this)
    NodeUtil.isNameDeclaration(this) -> directChildren().mapNotNull { name ->
        name.firstChild?.takeIf { name.isName && it.isFunction }?.let { name to it }
    }.toList()
    isExprResult && firstChild?.isAssign == true -> {
        val assignment = checkNotNull(firstChild)
        val target = checkNotNull(assignment.firstChild)
        val function = target.next
        if ((target.isName || target.staticPropertyName() != null) && function?.isFunction == true) {
            listOf(target to function)
        } else {
            emptyList()
        }
    }
    else -> emptyList()
}

private fun PlayerBindings.resolveFactoryInteger(reference: Node, function: Node, factory: NUrlFactory): Int? {
    val property = factory.property
    if (property != null && factoryReference(reference) == property.reference) return property.value

    val declaration = declarations[reference] ?: return null
    val parameters = checkNotNull(function.secondChild)
    if (declaration.parent === parameters) {
        if (writes[declaration].orEmpty().isNotEmpty()) return null
        return factory.call.prefix.getOrNull(parameters.directChildren().indexOf(declaration))
    }

    val initializer = factoryLocalInitializer(reference, declaration, function)
        ?: return constantInteger(reference)
    return initializer.evaluateInteger { resolveFactoryInteger(it, function, factory) }
}

private fun PlayerBindings.factoryLocalInitializer(reference: Node, declaration: Node, function: Node): Node? {
    val body = function.lastChild
    val statement = declaration.parent
    if (statement?.parent !== body || !NodeUtil.isNameDeclaration(statement) ||
        writes[declaration].orEmpty().isNotEmpty()
    ) {
        return null
    }
    val initializer = declaration.firstChild ?: return null
    if (initializer.sourceOffset + initializer.length > reference.sourceOffset) return null
    return initializer
}

private fun PlayerBindings.recoverFactoryCalls(
    call: Node,
    function: Node,
    factory: NUrlFactory,
    tables: Map<Node, List<String?>?>
): Sequence<NUrlFactory> {
    val method = call.firstChild?.takeIf { it.isGetElem } ?: return emptySequence()
    val lookups = listOf(method.secondChild, method.next, method.next?.next).map {
        it?.readTableLookup() ?: return emptySequence()
    }
    val tableDeclaration = declarations[lookups.first().table] ?: return emptySequence()
    if (lookups.any { declarations[it.table] !== tableDeclaration }) return emptySequence()
    val table = tables[tableDeclaration] ?: return emptySequence()

    // Verify each recovered key against all three lookups before using it.
    return lookups.asSequence().zip(sequenceOf("set", "alr", "yes")).flatMap { (lookup, word) ->
        table.indices.asSequence().filter { table[it] == word }.mapNotNull { index ->
            recoverFactoryInput(lookup.index, index, function, factory)
        }
    }
}

private fun PlayerBindings.recoverFactoryInput(
    expression: Node,
    expected: Int,
    function: Node,
    factory: NUrlFactory
): NUrlFactory? {
    if (expression.isName) {
        val declaration = declarations[expression] ?: return null
        if (writes[declaration].orEmpty().isNotEmpty()) return null
        if (function.secondChild?.firstChild === declaration) {
            return factory.copy(call = factory.call.copy(prefix = listOf(expected)))
        }
        val initializer = factoryLocalInitializer(expression, declaration, function) ?: return null
        return recoverFactoryInput(initializer, expected, function, factory)
    }

    if (expression.isGetProp || expression.isGetElem) {
        val reference = factoryReference(expression) ?: return null
        if (reference.declaration.isDescendantOf(function)) return null
        val receiver = checkNotNull(expression.firstChild)
        return factory.copy(property = FactoryProperty(reference, receiver, expected))
    }

    val left = expression.firstChild ?: return null
    if (expression.token == Token.NEG) {
        val operand = (-expected.toLong()).toIntIfInRange() ?: return null
        return recoverFactoryInput(left, operand, function, factory)
    }
    val right = left.next ?: return null
    fun readInteger(node: Node): Int? = node.evaluateInteger { resolveFactoryInteger(it, function, factory) }

    val lhs = readInteger(left)
    val rhs = readInteger(right)
    if ((lhs == null) == (rhs == null)) return null
    val unknown = if (lhs == null) left else right
    val known = checkNotNull(lhs ?: rhs)
    val operand = when (expression.token) {
        Token.BITXOR -> expected xor known
        Token.ADD -> (expected.toLong() - known).toIntIfInRange()
        Token.SUB -> {
            val value = if (lhs == null) expected.toLong() + known else known.toLong() - expected
            value.toIntIfInRange()
        }
        Token.BITAND, Token.BITOR -> expected
        Token.MOD -> expected.takeIf { lhs == null }
        else -> null
    } ?: return null
    if (expression.token.applyIntegerOperator(lhs ?: operand, rhs ?: operand) != expected) return null
    return recoverFactoryInput(unknown, operand, function, factory)
}

private fun assembleNUrlTransform(
    baseJs: String,
    script: Node,
    factories: List<NUrlFactory>
): NParameterTransformScript {
    val names = script.walk().filter { it.isName }.map { it.string }.toHashSet()
    val export = generateSequence("_sabrNUrlFactories") { "${it}_" }.first { it !in names }
    val insertions = factories.groupBy { it.scope }.map { (scope, entries) ->
        val offset = if (scope === script) baseJs.length else scope.sourceOffset + scope.length - 1
        val code = buildString {
            for ((_, target, call, property) in entries) {
                val arguments = (call.prefix.map(Int::toString) + listOf(
                    "\"https://www.youtube.com/watch\"", "\"s\"", "void 0"
                )).joinToString(", ")
                val callee = CodePrinter.Builder(target).build()
                val called = if (call.unbound) "(0, $callee)" else "($callee)"
                val initialization = if (property != null) {
                    val receiver = CodePrinter.Builder(property.receiver).build()
                    val key = CodePrinter.Builder(IR.string(property.reference.properties.last())).build()
                    ", owner: () => $receiver, key: $key, value: ${property.value}"
                } else ""
                appendLine(";$export.push({ makeUrl: () => $called($arguments)$initialization });")
            }
        }
        offset to "\n$code"
    }
    val player = StringBuilder(baseJs)
    for ((offset, code) in insertions.sortedByDescending { it.first }) {
        player.insert(offset, code)
    }

    val expression = """
        (n) => {
            if (n === "") return n;
            const results = new Set();
            let lastError;
            for (const { makeUrl, owner, key, value: keyValue } of $export) {
                const withUrl = (useUrl) => {
                    if (!owner) return useUrl(makeUrl());
                    const object = owner();
                    const previous = Object.getOwnPropertyDescriptor(object, key);
                    Object.defineProperty(object, key, {
                        value: keyValue,
                        writable: previous?.writable ?? true,
                        enumerable: previous?.enumerable ?? true,
                        configurable: previous?.configurable ?? true
                    });
                    try {
                        return useUrl(makeUrl());
                    } finally {
                        if (previous) Object.defineProperty(object, key, previous);
                        else delete object[key];
                    }
                };
                try {
                    const prototype = withUrl(Object.getPrototypeOf);
                    for (const name of Object.getOwnPropertyNames(prototype)) {
                        if (["constructor", "set", "get", "clone"].includes(name)) continue;
                        const method = Object.getOwnPropertyDescriptor(prototype, name).value;
                        if (typeof method !== "function" || method.length !== 0) continue;
                        try {
                            const value = withUrl(url => {
                                url.set("n", n);
                                Reflect.apply(method, url, []);
                                return url.get("n");
                            });
                            if (typeof value === "string" && value.length > 0 && value !== n) {
                                results.add(value);
                            }
                        } catch (error) {
                            lastError = error;
                        }
                    }
                } catch (error) {
                    lastError = error;
                }
            }
            if (results.size === 1) return results.values().next().value;
            if (results.size > 1) throw new Error("Conflicting n transform results");
            throw new Error("No n transform result", { cause: lastError });
        }
    """.trimIndent()
    val strict = if (script.isUseStrict) "\"use strict\";\n" else ""
    return NParameterTransformScript(
        "$strict$N_PLAYER_SETUP\nvar $export = [];\n$player",
        expression
    )
}
