package com.nestjs.observe.core

data class Route(val httpMethod: String, val path: String)

/**
 * The routes a handler may be recorded under, likeliest first.
 *
 * The path is asked for by equality, so it has to be spelled the way Nest's
 * router spells it: `/prefix/v1/controller/method`. What the decorators say
 * is certain; the prefix and the versioning come from main.ts and may be set
 * some other way, so the spelling without them is tried as well. The groups
 * are alternatives - the first with data is the handler's - while the routes
 * within one group are all the handler's at once.
 */
fun routeGroups(
    source: SourceClass,
    routes: List<RouteDecorator>,
    setup: RoutingSetup,
    configuredPrefix: String,
): List<List<Route>> {
    val controller = source.controller ?: return emptyList()
    val controllerPaths = controller.paths ?: return emptyList()
    if (routes.any { it.paths == null }) {
        return emptyList()
    }
    val prefixes = listOfNotNull(configuredPrefix.ifEmpty { null }, setup.globalPrefix.orEmpty(), "").distinct()
    return prefixes.flatMap { prefix ->
        listOf(setup.versioning, null).distinct().map { versioning ->
            routes.flatMap { route ->
                versionSegments(route.versions, controller.versions, versioning).flatMap { version ->
                    controllerPaths.flatMap { controllerPath ->
                        route.paths.orEmpty().map { Route(route.httpMethod, joinPath(prefix, version, controllerPath, it)) }
                    }
                }
            }
        }
    }.distinct()
}

/** The path segment of each version a route answers; `""` for none. */
private fun versionSegments(route: Said<Version>, controller: Said<Version>, versioning: Versioning?): List<String> {
    if (versioning == null) {
        return listOf("")
    }
    val versions = (route as? Said.These ?: controller as? Said.These)?.values ?: versioning.defaultVersions
    return versions.map { version -> version.text?.let { versioning.prefix + it }.orEmpty() }.ifEmpty { listOf("") }
}

private fun joinPath(vararg parts: String) =
    "/" + parts.map { it.trim('/') }.filter { it.isNotEmpty() }.joinToString("/")
