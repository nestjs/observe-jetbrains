package com.nestjs.observe.core

/** What the server takes in one request. */
private const val MAX_CLASSES = 50
private const val MAX_PATHS = 300
private const val MAX_NAME_LENGTH = 255

/** One method of the open file, with every name it may be recorded under. */
data class Target(val source: SourceClass, val method: SourceMethod, val groups: List<List<Route>>)

fun targetsOf(classes: List<SourceClass>, setup: RoutingSetup, configuredPrefix: String): List<Target> =
    classes.flatMap { source ->
        source.methods.map { method ->
            val groups = if (method.routes.isEmpty()) {
                emptyList()
            } else {
                routeGroups(source, method.routes, setup, configuredPrefix)
            }
            Target(source, method, groups)
        }
    }

/**
 * The whole of what leaves the machine for a file: class names, route paths,
 * and the project, application and range picked. Sorted, so that editing a
 * file without adding a class or a route asks nothing new.
 */
fun describeRequest(scope: Scope, targets: List<Target>): InsightsRequest? {
    fun names(values: List<String>, limit: Int) =
        values.distinct().filter { it.length <= MAX_NAME_LENGTH }.take(limit).sorted()

    val classes = names(targets.map { it.source.name }, MAX_CLASSES)
    val paths = names(targets.flatMap { it.groups.flatten().map(Route::path) }, MAX_PATHS)
    return if (classes.isEmpty()) {
        null
    } else {
        InsightsRequest(scope.projectId, scope.applicationId, scope.range, classes, paths)
    }
}

/** What is known of one method. Never made when nothing is. */
data class MethodInsight(
    val target: Target,
    /** Not empty for a handler with route data; exact, every request counted. */
    val routes: List<RouteNumbers>,
    /** What kept traces saw of the method; read with the coverage. */
    val method: MethodNumbers?,
) {
    val busiestRoute get() = routes.maxByOrNull { it.requests }
}

fun matchInsights(targets: List<Target>, answer: InsightsAnswer): List<MethodInsight> {
    val methods = answer.methods.associateBy { it.className to it.methodKey }
    return targets.mapNotNull { target ->
        val method = methods[target.source.name to target.method.name]
        val routes = routesOf(target.groups, answer.routes)
        if (method == null && routes.isEmpty()) null else MethodInsight(target, routes, method)
    }
}

/** The rows of the first group with any: the groups are alternatives. */
private fun routesOf(groups: List<List<Route>>, rows: List<RouteNumbers>): List<RouteNumbers> =
    groups.firstNotNullOfOrNull { routes ->
        rows.filter { row ->
            routes.any { row.path == it.path && (it.httpMethod == "ALL" || row.method == it.httpMethod) }
        }.ifEmpty { null }
    }.orEmpty()

/** True when the counts are what happened, rather than the least of it. */
val InsightsAnswer.isExact get() = coverage.kind == Coverage.Kind.COMPLETE && !keepRateChanged

/** One route has one history; several are not compared as one. */
fun detailsRequest(scope: Scope, insight: MethodInsight) = DetailsRequest(
    scope.projectId,
    scope.applicationId,
    scope.range,
    insight.target.source.name,
    insight.target.method.name,
    insight.routes.singleOrNull()?.let { DetailsRequest.Route(it.method, it.path) },
)
