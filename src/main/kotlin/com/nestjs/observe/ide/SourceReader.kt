package com.nestjs.observe.ide

import com.intellij.lang.javascript.psi.JSArrayLiteralExpression
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSObjectLiteralExpression
import com.intellij.lang.javascript.psi.JSProperty
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSVarStatement
import com.intellij.lang.javascript.psi.ecma6.ES6Decorator
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.lang.javascript.psi.ecma6.TypeScriptAsExpression
import com.intellij.lang.javascript.psi.ecma6.TypeScriptClass
import com.intellij.lang.javascript.psi.ecma6.TypeScriptClassExpression
import com.intellij.lang.javascript.psi.ecmal4.JSAttributeList
import com.intellij.lang.javascript.psi.ecmal4.JSAttributeListOwner
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.endOffset
import com.intellij.psi.util.startOffset
import com.nestjs.observe.core.ControllerDecorator
import com.nestjs.observe.core.RouteDecorator
import com.nestjs.observe.core.RoutingSetup
import com.nestjs.observe.core.Said
import com.nestjs.observe.core.SourceClass
import com.nestjs.observe.core.SourceMethod
import com.nestjs.observe.core.Version
import com.nestjs.observe.core.Versioning

/*
 * Reads a TypeScript file by its syntax alone. Nothing is resolved: what
 * another file defines is left unknown rather than looked up, so the same
 * text always reads the same, and no index is needed.
 */

private val ROUTE_DECORATORS = mapOf(
    "Get" to "GET",
    "Sse" to "GET",
    "Post" to "POST",
    "Put" to "PUT",
    "Patch" to "PATCH",
    "Delete" to "DELETE",
    "Options" to "OPTIONS",
    "Head" to "HEAD",
    "All" to "ALL",
)

/** Classes that hold data or wiring, not work: the agent does not trace them. */
private val DATA_DECORATORS = setOf(
    "Module", "Entity", "ViewEntity", "ChildEntity", "Schema",
    "ObjectType", "InputType", "ArgsType", "InterfaceType",
)

/** Strings that are read straight from a file's top-level constants. */
private typealias Constants = Map<String, String>

fun readClasses(file: PsiFile): List<SourceClass> {
    val constants = stringConstants(file)
    return PsiTreeUtil.findChildrenOfType(file, TypeScriptClass::class.java)
        .filter { it !is TypeScriptClassExpression }
        .mapNotNull { readClass(it, constants) }
}

private fun readClass(node: TypeScriptClass, constants: Constants): SourceClass? {
    val name = node.nameIdentifier?.text ?: return null
    val decorators = decoratorsOf(node)
    if (decorators.any { it.name in DATA_DECORATORS }) {
        return null
    }
    val controller = decorators.find { it.name == "Controller" }
    val members = node.members.toList()
    val methods = members.filterIsInstance<JSFunction>().mapNotNull { readMethod(it, controller != null, constants) }
    if (methods.isEmpty()) {
        return null
    }
    return SourceClass(
        name,
        controller?.let { readController(it.argument, constants) },
        hasPrivateNames = members.any { (it as? PsiNameIdentifierOwner)?.nameIdentifier?.text?.startsWith("#") == true },
        methods,
    )
}

private fun readMethod(node: JSFunction, inController: Boolean, constants: Constants): SourceMethod? {
    // Signatures have no body. Getters and constructors are not methods here,
    // and the agent does not trace them.
    if (
        node.block == null ||
        node.kind != JSFunction.FunctionKind.SIMPLE ||
        node.attributeList?.hasModifier(JSAttributeList.ModifierType.STATIC) == true
    ) {
        return null
    }
    val identifier = node.nameIdentifier ?: return null
    val name = memberName(identifier) ?: return null
    val decorators = decoratorsOf(node)
    val versions = decorators.find { it.name == "Version" }?.let { readVersions(it.argument, constants) } ?: Said.Nothing
    return SourceMethod(
        name,
        start = startWithoutComments(node),
        nameStart = identifier.startOffset,
        nameEnd = identifier.endOffset,
        routes = if (!inController) {
            emptyList()
        } else {
            decorators.mapNotNull { decorator ->
                ROUTE_DECORATORS[decorator.name]?.let { RouteDecorator(it, readPaths(decorator.argument, constants), versions) }
            }
        },
    )
}

/** The name as spelled: an identifier or a string. Computed, numeric and `#private` names are none. */
private fun memberName(identifier: PsiElement): String? {
    val text = identifier.text
    return when {
        text.startsWith("'") || text.startsWith("\"") ->
            (identifier as? JSLiteralExpression ?: identifier.parent as? JSLiteralExpression)?.stringValue
                ?: text.substring(1, maxOf(1, text.length - 1))
        text.firstOrNull()?.let { it.isLetter() || it == '_' || it == '$' } == true -> text
        else -> null
    }
}

private fun startWithoutComments(node: PsiElement): Int {
    var first = node.firstChild
    while (first != null) {
        when {
            first is PsiComment || first is PsiWhiteSpace || first.textLength == 0 -> first = first.nextSibling
            first.firstChild == null -> break
            else -> {
                // A doc comment may sit inside the modifiers instead of before them.
                val inner = startWithoutComments(first)
                return inner
            }
        }
    }
    return first?.startOffset ?: node.startOffset
}

/** `const PATH = 'orders'` at the top of the file, for decorators that use it. */
private fun stringConstants(file: PsiFile): Constants = buildMap {
    for (statement in file.children.filterIsInstance<JSVarStatement>()) {
        if (statement.varKeyword != JSVarStatement.VarKeyword.CONST) {
            continue
        }
        for (variable in statement.variables) {
            val name = variable.name
            val value = variable.initializer?.let(::literalText)
            if (name != null && value != null) {
                put(name, value)
            }
        }
    }
}

private class Decorator(val name: String, val argument: JSExpression?)

private fun decoratorsOf(node: JSAttributeListOwner): List<Decorator> =
    node.attributeList?.decorators.orEmpty().mapNotNull(::readDecorator)

private fun readDecorator(node: ES6Decorator): Decorator? {
    val expression = node.expression
    val call = expression as? JSCallExpression
    val callee = (if (call != null) call.methodExpression else expression) as? JSReferenceExpression
    return callee?.referenceName?.let { Decorator(it, call?.argumentList?.arguments?.firstOrNull()) }
}

private fun readController(argument: JSExpression?, constants: Constants): ControllerDecorator {
    if (argument !is JSObjectLiteralExpression) {
        return ControllerDecorator(readPaths(argument, constants), Said.Nothing)
    }
    val properties = argument.propertiesIncludingSpreads
    if (properties.any { it !is JSProperty || it.isShorthanded }) {
        // A spread or a shorthand: either could be the path.
        return ControllerDecorator(null, Said.Unreadable)
    }
    return ControllerDecorator(
        readPaths(argument.findProperty("path")?.value, constants),
        argument.findProperty("version")?.value?.let { readVersions(it, constants) } ?: Said.Nothing,
    )
}

private fun readPaths(argument: JSExpression?, constants: Constants): List<String>? =
    if (argument == null) listOf("") else readList(argument) { textOf(it, constants) }

private fun readVersions(argument: JSExpression?, constants: Constants): Said<Version> {
    if (argument == null) {
        return Said.Nothing
    }
    val versions = readList(argument) { item ->
        if (plainName(item) == "VERSION_NEUTRAL") Version(null) else textOf(item, constants)?.let(::Version)
    }
    return if (versions == null) Said.Unreadable else Said.These(versions)
}

/** Every item read, or null when one of them cannot be. */
private fun <T : Any> readList(argument: JSExpression, read: (JSExpression) -> T?): List<T>? {
    val items = if (argument is JSArrayLiteralExpression) argument.expressions.toList() else listOf(argument)
    return items.map { read(it) ?: return null }
}

private fun textOf(node: JSExpression, constants: Constants): String? =
    plainName(node)?.let { constants[it] } ?: literalText(node)

/** The name of an expression that is nothing but a name. */
private fun plainName(node: JSExpression): String? =
    (node as? JSReferenceExpression)?.takeIf { it.qualifier == null }?.referenceName

private fun literalText(node: JSExpression): String? {
    val inner = if (node is TypeScriptAsExpression) node.expression else node
    return when {
        inner is JSStringTemplateExpression ->
            if (inner.arguments.isEmpty()) inner.text.removeSurrounding("`") else null
        inner is JSLiteralExpression && inner.isStringLiteral -> inner.stringValue
        else -> null
    }
}

/** What a main.ts says of the routes' prefix and versions. */
fun readRoutingSetup(file: PsiFile): RoutingSetup {
    val constants = stringConstants(file)
    var globalPrefix: String? = null
    var versioning: Versioning? = null
    for (call in PsiTreeUtil.findChildrenOfType(file, JSCallExpression::class.java)) {
        val callee = call.methodExpression as? JSReferenceExpression ?: continue
        if (callee.qualifier == null) {
            continue
        }
        val argument = call.argumentList?.arguments?.firstOrNull()
        when (callee.referenceName) {
            "setGlobalPrefix" -> if (argument != null) globalPrefix = textOf(argument, constants)
            "enableVersioning" -> versioning = readVersioning(argument, constants)
        }
    }
    return RoutingSetup(globalPrefix, versioning)
}

private fun readVersioning(argument: JSExpression?, constants: Constants): Versioning? {
    if (argument !is JSObjectLiteralExpression) {
        // Nest's own default is URI versioning.
        return Versioning()
    }
    fun valueOf(name: String) = argument.findProperty(name)?.takeUnless { it.isShorthanded }?.value
    valueOf("type")?.let { type ->
        if (type !is JSReferenceExpression || type.qualifier == null || type.referenceName != "URI") {
            return null
        }
    }
    return Versioning(
        prefix = valueOf("prefix")?.let { if (it.text == "false") "" else textOf(it, constants) } ?: "v",
        defaultVersions = valueOf("defaultVersion")
            ?.let { readVersions(it, constants) as? Said.These }?.values.orEmpty(),
    )
}
