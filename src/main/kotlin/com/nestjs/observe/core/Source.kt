package com.nestjs.observe.core

/*
 * What is read of a TypeScript file: the classes and methods the Observe
 * agent traces by name. `ide/SourceReader.kt` fills these in; nothing of
 * them leaves the machine but what `describeRequest` lists.
 */

/** A version a decorator names: its text, or null for `VERSION_NEUTRAL`. */
@JvmInline
value class Version(val text: String?)

/** What a decorator says of something: nothing, something unreadable, or these. */
sealed interface Said<out T> {
    data object Nothing : Said<kotlin.Nothing>
    data object Unreadable : Said<kotlin.Nothing>
    data class These<T>(val values: List<T>) : Said<T>
}

/** `httpMethod` is `ALL` for `@All()`; `paths` is null when a path is not a literal this file can tell. */
data class RouteDecorator(val httpMethod: String, val paths: List<String>?, val versions: Said<Version>)

data class ControllerDecorator(val paths: List<String>?, val versions: Said<Version>)

data class SourceMethod(
    val name: String,
    /** Where the line above the method is placed: its first decorator or modifier. */
    val start: Int,
    val nameStart: Int,
    val nameEnd: Int,
    val routes: List<RouteDecorator>,
)

data class SourceClass(
    val name: String,
    val controller: ControllerDecorator?,
    /** The class has `#private` members, which the agent cannot see nested calls through. */
    val hasPrivateNames: Boolean,
    val methods: List<SourceMethod>,
)

/** URI versioning: the only kind that changes the path. */
data class Versioning(val prefix: String = "v", val defaultVersions: List<Version> = emptyList())

/** How main.ts sets up routing, as far as its source says. */
data class RoutingSetup(val globalPrefix: String? = null, val versioning: Versioning? = null)
