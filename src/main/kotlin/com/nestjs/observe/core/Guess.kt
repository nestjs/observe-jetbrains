package com.nestjs.observe.core

data class Choice(val project: ProjectEntry, val application: ApplicationEntry)

/**
 * The application this project is, when its own names say so: `hints` are the
 * agent's `serviceId`, package names and the folder, strongest first. A name
 * that fits two applications settles nothing, and the next is tried.
 */
fun guessApplication(projects: List<ProjectEntry>, hints: List<String>): Choice? {
    val all = projects.flatMap { project -> project.applications.map { Choice(project, it) } }
    for (hint in hints.map(::normalize).filter { it.isNotEmpty() }) {
        val fitting = all.filter { (_, application) ->
            normalize(application.name) == hint || normalize(application.displayName.orEmpty()) == hint
        }
        if (fitting.size == 1) {
            return fitting.single()
        }
    }
    return all.singleOrNull()
}

/** `@acme/orders-api`, `Orders API` and `orders_api` are one name. */
private fun normalize(name: String) =
    name.replace(Regex("^@[^/]+/"), "").lowercase().replace(Regex("[^a-z0-9]"), "")

private val SERVICE_ID = Regex("""\bserviceId\s*:\s*(['"`])([^'"`$]+)\1""")

/** `serviceId: 'orders-api'` in the agent's options. */
fun serviceIdsIn(text: CharSequence): List<String> = SERVICE_ID.findAll(text).map { it.groupValues[2] }.toList()
