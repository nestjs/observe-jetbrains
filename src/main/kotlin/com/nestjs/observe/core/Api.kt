package com.nestjs.observe.core

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/*
 * The Observe API as the plugin uses it. Every request the plugin makes to
 * it, sign-in aside, is one of the three methods of `ObserveApi`.
 */

enum class TimeRange(val label: String) {
    @SerializedName("1h")
    HOUR("1 h"),

    @SerializedName("1d")
    DAY("24 h"),

    @SerializedName("7d")
    WEEK("7 days"),
}

data class ApplicationEntry(val id: String, val name: String, val displayName: String?) {
    val shownName get() = displayName?.ifEmpty { null } ?: name
}

data class ProjectEntry(
    val id: String,
    val publicId: String,
    val name: String,
    val applications: List<ApplicationEntry>,
)

data class ProjectsAnswer(
    val dashboardUrl: String,
    val projects: List<ProjectEntry>,
    val notIncluded: Int,
)

data class Coverage(val kind: Kind?, val keepRate: Double?) {
    enum class Kind {
        @SerializedName("complete")
        COMPLETE,

        @SerializedName("sampled")
        SAMPLED,

        @SerializedName("notable-only")
        NOTABLE_ONLY,

        @SerializedName("errors-only")
        ERRORS_ONLY,
    }
}

data class MethodNumbers(
    val className: String,
    val methodKey: String,
    val calls: Double,
    val avgMs: Double,
    val maxMs: Double,
    val ownMs: Double,
    val errors: Double,
)

data class RouteNumbers(
    val method: String?,
    val path: String,
    val requests: Double,
    val p50Ms: Double?,
    val p95Ms: Double?,
    val clientErrors: Double,
    val serverErrors: Double,
)

data class AnswerWindow(val minutes: Double, val clampedByPlan: Boolean)

data class InsightsAnswer(
    val window: AnswerWindow,
    val coverage: Coverage,
    val keepRateChanged: Boolean,
    val methods: List<MethodNumbers>,
    val routes: List<RouteNumbers>,
)

/** What is asked about: the project, the application (null for all of them) and the range. */
data class Scope(val projectId: String, val applicationId: String?, val range: TimeRange)

data class InsightsRequest(
    val projectId: String,
    val applicationId: String?,
    val range: TimeRange,
    val classes: List<String>,
    val paths: List<String>,
)

data class DetailsRequest(
    val projectId: String,
    val applicationId: String?,
    val range: TimeRange,
    val className: String,
    val methodKey: String,
    val route: Route?,
) {
    data class Route(val method: String?, val path: String)
}

data class DetailsAnswer(
    val previousP95Ms: Double?,
    val errors: List<RecentError>,
    val slowestQuery: SlowestQuery?,
) {
    data class RecentError(val name: String?, val message: String?, val lastSeenAt: String)

    data class SlowestQuery(
        val statement: String,
        val durationMs: Double,
        val requestId: String,
        val amongRequests: Int,
    )
}

/** Why an answer did not come, in the terms the plugin acts on. */
enum class FailureKind {
    /** The token is gone, revoked or expired: sign in again. */
    SIGNED_OUT,

    /** The plan behind the project does not include the plugin. */
    NOT_INCLUDED,

    /** Not a member any more, or the project or application is gone. */
    NO_ACCESS,

    /** No network, a timeout, or a server that is busy or down. */
    UNREACHABLE,
}

class ApiFailure(val kind: FailureKind, override val message: String) : Exception(message)

/** Status and body. An exception means no answer came at all. */
class HttpAnswer(val status: Int, val body: String)

/** The one way out to the network, so a test can stand in for it. */
fun interface HttpSender {
    @Throws(IOException::class, InterruptedException::class)
    fun send(request: HttpRequest): HttpAnswer
}

/**
 * `configure` is where the IDE adds its proxy and certificates. Redirects are
 * never followed: the token goes to the configured server and nowhere it
 * points to.
 */
fun httpSender(configure: HttpClient.Builder.() -> Unit = {}): HttpSender {
    val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .apply(configure)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()
    return HttpSender { request ->
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        HttpAnswer(response.statusCode(), response.body())
    }
}

/** Leaves out what is null, as the API expects of an absent field. */
internal val gson = Gson()

class ObserveApi(
    private val apiUrl: String,
    private val token: String,
    private val http: HttpSender,
) {
    fun projects(): ProjectsAnswer =
        call("/editor/projects", null, ProjectsAnswer::class.java) { listOf(it.dashboardUrl, it.projects) }

    fun insights(request: InsightsRequest): InsightsAnswer =
        call("/editor/insights", request, InsightsAnswer::class.java) {
            listOf(it.window, it.coverage, it.methods, it.routes)
        }

    fun methodDetails(request: DetailsRequest): DetailsAnswer =
        call("/editor/method-details", request, DetailsAnswer::class.java) { listOf(it.errors) }

    /** `needed` is what an answer cannot do without: Gson fills in null for a field that is missing. */
    private fun <T : Any> call(path: String, body: Any?, type: Class<T>, needed: (T) -> List<Any?>): T {
        val answer = try {
            http.send(
                HttpRequest.newBuilder(URI.create(apiUrl + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer $token")
                    .apply {
                        if (body != null) {
                            header("Content-Type", "application/json")
                            POST(HttpRequest.BodyPublishers.ofString(gson.toJson(body)))
                        }
                    }
                    .build(),
            )
        } catch (_: IOException) {
            throw unreachable()
        } catch (_: IllegalArgumentException) {
            // An address in the settings that is not one.
            throw unreachable()
        }
        if (answer.status !in 200..299) {
            throw failureOf(answer)
        }
        return try {
            gson.fromJson(answer.body, type)?.takeIf { null !in needed(it) }
        } catch (_: RuntimeException) {
            null
        } ?: throw unreachable()
    }
}

private fun unreachable() = ApiFailure(FailureKind.UNREACHABLE, "NestJS Observe cannot be reached.")

private fun failureOf(answer: HttpAnswer): ApiFailure = when (answer.status) {
    401 -> ApiFailure(FailureKind.SIGNED_OUT, "Your sign-in has expired.")
    403 -> {
        val feature = runCatching { gson.fromJson(answer.body, JsonObject::class.java)?.get("feature") }.getOrNull()
        if (feature != null && !feature.isJsonNull) {
            ApiFailure(FailureKind.NOT_INCLUDED, "This project's plan does not include the editor plugin.")
        } else {
            ApiFailure(FailureKind.NO_ACCESS, "You have no access to this project.")
        }
    }
    404 -> ApiFailure(FailureKind.NO_ACCESS, "The project or application is not there any more.")
    else -> ApiFailure(FailureKind.UNREACHABLE, "NestJS Observe answered with an error (${answer.status}).")
}
