package com.nestjs.observe.core

import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URLEncoder
import java.time.Instant
import kotlin.math.roundToLong

/** Up to one decimal, as JavaScript's `Number(x.toFixed(n))` writes it. */
private fun fixed(value: Double, digits: Int): String =
    BigDecimal(value).setScale(digits, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

private fun figures(value: Double) = fixed(value, if (value >= 99.95) 0 else 1)

/** `4.2k`, `310`, `1.3M`: three figures at most. */
fun count(value: Double): String {
    for ((size, unit) in listOf(1e9 to "B", 1e6 to "M", 1e3 to "k")) {
        // From the point where rounding would carry into the unit: 999.6 -> 1k.
        if (value >= size * 0.9995) {
            return figures(value / size) + unit
        }
    }
    return if (value >= 10) value.roundToLong().toString() else figures(value)
}

fun duration(ms: Double): String = when {
    ms >= 59_950 -> "${figures(ms / 60_000)} min"
    ms >= 999.5 -> "${fixed(ms / 1000, if (ms >= 9_950) 0 else 1)} s"
    ms >= 9.95 -> "${ms.roundToLong()} ms"
    ms < 0.05 -> "under 0.1 ms"
    else -> "${fixed(ms, 1)} ms"
}

private fun plural(value: Double, one: String) = "${count(value)} $one${if (value == 1.0) "" else "s"}"

private fun percent(rate: Double?) = "${fixed((rate ?: 0.0) * 100, 1)}%"

private fun joined(vararg parts: String?) = parts.filterNotNull().joinToString(" · ")

/** Traffic as a rate, or as a count where a rate would read as a fraction of a call. */
private fun traffic(total: Double, noun: String, answer: InsightsAnswer, range: TimeRange): String {
    val perHour = total * 60 / answer.window.minutes
    return if (range == TimeRange.HOUR || !(perHour >= 1)) {
        "${plural(total, noun)} in ${windowLabel(answer, range)}"
    } else {
        "${count(perHour)} ${noun}s/h"
    }
}

/** The range asked for, or what the plan leaves of it. */
fun windowLabel(answer: InsightsAnswer, range: TimeRange): String {
    if (!answer.window.clampedByPlan) {
        return range.label
    }
    val hours = answer.window.minutes / 60
    return if (hours < 48) "${hours.roundToLong()} h" else "${(hours / 24).roundToLong()} days"
}

fun coverageLabel(answer: InsightsAnswer): String? = when {
    answer.keepRateChanged -> "sampling changed"
    answer.coverage.kind == Coverage.Kind.COMPLETE -> null
    answer.coverage.kind == Coverage.Kind.SAMPLED -> "sampled ${percent(answer.coverage.keepRate)}"
    else -> "partial data"
}

/**
 * A quantile over several routes of one handler. The routes' own cannot be
 * merged here, but the handler's lies between the lowest and the highest.
 */
private fun MethodInsight.quantile(of: (RouteNumbers) -> Double?): String? {
    val values = routes.mapNotNull(of).ifEmpty { return null }
    val low = duration(values.min())
    val high = duration(values.max())
    return if (low == high) high else "$low to $high"
}

/** The line above a method. */
fun lensText(insight: MethodInsight, answer: InsightsAnswer, range: TimeRange): String {
    val inWindow = "in ${windowLabel(answer, range)}"
    if (insight.routes.isNotEmpty()) {
        val serverErrors = insight.routes.sumOf { it.serverErrors }
        return joined(
            traffic(insight.routes.sumOf { it.requests }, "request", answer, range),
            insight.quantile { it.p95Ms }?.let { "p95 $it" },
            if (serverErrors > 0) "${plural(serverErrors, "server error")} $inWindow" else null,
        )
    }
    val method = insight.method!!
    if (answer.isExact) {
        return joined(
            traffic(method.calls, "call", answer, range),
            "avg ${duration(method.avgMs)}",
            if (method.errors > 0) "${plural(method.errors, "error")} $inWindow" else null,
        )
    }
    // Kept traces lean slow and failing, so an average would overstate.
    return joined(
        "≥ ${traffic(method.calls, "call", answer, range)}",
        if (method.errors > 0) "≥ ${plural(method.errors, "error")} $inWindow" else null,
        coverageLabel(answer),
    )
}

/**
 * The hover, as blocks of lines. Names and messages come from production and
 * are never to be read as markup: whoever renders a part escapes it.
 */
sealed interface HoverPart {
    data class Text(val text: String, val bold: Boolean = false) : HoverPart
    data class Code(val text: String) : HoverPart
    data class Link(val text: String, val page: String) : HoverPart
}

typealias HoverBlock = List<List<HoverPart>>

fun hoverBlocks(
    insight: MethodInsight,
    answer: InsightsAnswer,
    range: TimeRange,
    applicationName: String,
    details: DetailsAnswer?,
    notes: List<String>,
    now: Instant,
): List<HoverBlock> {
    val window = windowLabel(answer, range)
    val routes = insight.routes
    val isRoute = routes.isNotEmpty()
    fun text(value: String) = listOf(HoverPart.Text(value))

    val heading = listOf(
        HoverPart.Text(
            if (isRoute) {
                routes.joinToString(", ") { "${it.method ?: "ANY"} ${it.path}" }
            } else {
                "${insight.target.source.name}.${insight.target.method.name}"
            },
            bold = true,
        ),
        HoverPart.Text(" · $applicationName · last $window"),
    )

    return buildList {
        // The links right under the heading: the end of a long hover is cut off.
        add(listOf(heading, links(insight, details)))
        if (isRoute) {
            add(
                listOf(
                    text(
                        joined(
                            plural(routes.sumOf { it.requests }, "request"),
                            insight.quantile { it.p50Ms }?.let { "p50 $it" },
                            insight.quantile { it.p95Ms }?.let { "p95 $it" },
                        ),
                    ),
                    text(
                        joined(
                            plural(routes.sumOf { it.serverErrors }, "server error"),
                            plural(routes.sumOf { it.clientErrors }, "client error"),
                            details?.previousP95Ms?.let { "p95 was ${duration(it)} in the $window before" },
                        ),
                    ),
                ),
            )
        }
        insight.method?.let { numbers ->
            val floor = if (answer.isExact) "" else "at least "
            add(
                listOfNotNull(
                    if (isRoute) listOf(HoverPart.Text("The method itself", bold = true)) else null,
                    text(
                        joined(
                            floor + plural(numbers.calls, "call"),
                            "avg ${duration(numbers.avgMs)}",
                            "own code ${duration(numbers.ownMs)}",
                            "slowest ${duration(numbers.maxMs)}",
                            floor + plural(numbers.errors, "error"),
                        ),
                    ),
                    if (answer.isExact) null else text(coverageNote(answer)),
                ),
            )
        }
        if (details != null && details.errors.isNotEmpty()) {
            add(
                listOf(listOf(HoverPart.Text("Recent errors", bold = true))) + details.errors.map { error ->
                    val age = runCatching { Instant.parse(error.lastSeenAt) }.getOrNull()
                        ?.let { " · ${ago(now.toEpochMilli() - it.toEpochMilli())}" }.orEmpty()
                    listOf(HoverPart.Code(error.name ?: "Error"), HoverPart.Text(" ${error.message.orEmpty()}$age"))
                },
            )
        }
        details?.slowestQuery?.let { query ->
            val among = if (query.amongRequests > 1) "${query.amongRequests} requests" else "request"
            add(
                listOf(
                    listOf(HoverPart.Text("Slowest query", bold = true), HoverPart.Text(" in the newest $among")),
                    listOf(HoverPart.Code(query.statement), HoverPart.Text(" ${duration(query.durationMs)}")),
                ),
            )
        }
        if (notes.isNotEmpty()) {
            add(notes.map(::text))
        }
    }
}

private fun links(insight: MethodInsight, details: DetailsAnswer?): List<HoverPart> {
    val links = listOfNotNull(
        HoverPart.Link(if (insight.routes.isNotEmpty()) "Open route" else "Open class", pageOf(insight)),
        details?.slowestQuery?.let {
            HoverPart.Link("Open slowest request", "requests/${encode(it.requestId)}/details")
        },
        if (details?.errors.isNullOrEmpty()) null else HoverPart.Link("Open errors", "errors"),
    )
    return links.flatMapIndexed { index, link -> if (index == 0) listOf(link) else listOf(HoverPart.Text(" · "), link) }
}

private fun coverageNote(answer: InsightsAnswer): String = when {
    answer.keepRateChanged ->
        "The share of traces kept changed in this window, so counts are the least there was and averages may be off."
    answer.coverage.kind == Coverage.Kind.SAMPLED ->
        "${percent(answer.coverage.keepRate)} of ordinary traces are kept, and every slow or failed one: " +
            "counts are the least there was, and averages lean slow."
    else ->
        "Part of this window was recorded at a reduced rate: counts are the least there was, and averages lean slow."
}

/** The dashboard page behind a line, under the project's own root. */
fun pageOf(insight: MethodInsight): String {
    val route = insight.busiestRoute ?: return "services?class=${encode(insight.target.source.name)}"
    return "requests/details?id=${encode(route.path)}${route.method?.let { "&method=${encode(it)}" }.orEmpty()}"
}

fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")

fun ago(ms: Long): String {
    val minutes = maxOf(0, (ms / 60_000.0).roundToLong())
    val hours = (minutes / 60.0).roundToLong()
    return when {
        minutes < 1 -> "just now"
        minutes < 60 -> "$minutes min ago"
        hours < 48 -> "$hours h ago"
        else -> "${(hours / 24.0).roundToLong()} days ago"
    }
}
