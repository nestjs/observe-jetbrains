package com.nestjs.observe

import com.google.gson.JsonObject
import com.nestjs.observe.core.AnswerWindow
import com.nestjs.observe.core.Coverage
import com.nestjs.observe.core.DetailsAnswer
import com.nestjs.observe.core.InsightsAnswer
import com.nestjs.observe.core.RouteNumbers
import com.nestjs.observe.core.RoutingSetup
import com.nestjs.observe.core.Scope
import com.nestjs.observe.core.TimeRange
import com.nestjs.observe.core.ago
import com.nestjs.observe.core.count
import com.nestjs.observe.core.describeRequest
import com.nestjs.observe.core.duration
import com.nestjs.observe.core.hoverBlocks
import com.nestjs.observe.core.lensText
import com.nestjs.observe.core.matchInsights
import com.nestjs.observe.core.pageOf
import com.nestjs.observe.core.renderHover
import com.nestjs.observe.core.targetsOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** The same numbers, words and requests as the VS Code extension, from the same file contents. */
class CoreParityTest {
    private val scope = Scope("p", "a", TimeRange.DAY)

    @Test
    fun `asks the same of every file under every setup`() {
        for (source in Parity.sources) {
            val classes = Parity.classesOf(source)
            source.getAsJsonArray("requests").forEachIndexed { index, byPrefix ->
                val setup = Parity.setupOf(Parity.setups[index])
                listOf("", "gateway/").forEachIndexed { at, prefix ->
                    assertEquals(
                        "setup $index, prefix '$prefix' of ${classes.map { it.name }}",
                        Parity.requestOf(byPrefix.asJsonArray[at]),
                        describeRequest(scope, targetsOf(classes, setup, prefix)),
                    )
                }
            }
        }
    }

    @Test
    fun `takes the same one of several spellings a handler is recorded under`() {
        val classes = Parity.classesOf(JsonObject().apply { add("classes", Parity.root["matchClasses"]) })
        val cases = Parity.root.getAsJsonArray("matches").map { it.asJsonObject }
        assertTrue(cases.size > 100)
        for (case in cases) {
            val answer = InsightsAnswer(
                AnswerWindow(1440.0, false), Coverage(Coverage.Kind.COMPLETE, null), false, emptyList(),
                case.getAsJsonArray("rows").map { Parity.gson.fromJson(it, RouteNumbers::class.java) },
            )
            val targets = targetsOf(classes, Parity.setupOf(Parity.setups[case["setup"].asInt]), case["prefix"].asString)
            assertEquals(
                "$case",
                case.getAsJsonArray("matched").map { it.asJsonObject }
                    .map { node -> node["method"].asString to node.getAsJsonArray("routes").map { it.asString } },
                matchInsights(targets, answer)
                    .map { insight -> insight.target.method.name to insight.routes.map { "${it.method} ${it.path}" } },
            )
        }
    }

    @Test
    fun `writes every number the same`() {
        for (entry in Parity.root.getAsJsonArray("numbers").map { it.asJsonObject }) {
            val value = entry["value"].asDouble
            assertEquals("count of $value", entry["count"].asString, count(value))
            assertEquals("duration of $value", entry["duration"].asString, duration(value))
            assertEquals("age of $value", entry["ago"].asString, ago(value.toLong()))
        }
    }

    @Test
    fun `writes every line and hover the same`() {
        val example = Parity.root.getAsJsonObject("example")
        val targets = targetsOf(Parity.classesOf(example), RoutingSetup(), "")
        val details = Parity.gson.fromJson(Parity.root["details"], DetailsAnswer::class.java)
        val now = Instant.ofEpochMilli(Parity.root["now"].asLong)
        for (entry in Parity.root.getAsJsonArray("texts").map { it.asJsonObject }) {
            val answer = Parity.gson.fromJson(entry["answer"], InsightsAnswer::class.java)
            val range = Parity.gson.fromJson(entry["range"], TimeRange::class.java)
            val insights = matchInsights(targets, answer)
            val expected = entry.getAsJsonArray("insights").map { it.asJsonObject }
            assertEquals(expected.map { it["method"].asString }, insights.map { it.target.method.name })
            for ((node, insight) in expected zip insights) {
                assertEquals(node["lens"].asString, lensText(insight, answer, range))
                assertEquals(node["page"].asString, pageOf(insight))
                assertEquals(
                    Parity.hoverOf(node.getAsJsonArray("hover")),
                    hoverBlocks(insight, answer, range, "orders-api", null, emptyList(), now),
                )
                assertEquals(
                    Parity.hoverOf(node.getAsJsonArray("hoverWithDetails")),
                    hoverBlocks(insight, answer, range, "orders-api", details, listOf("A note."), now),
                )
            }
        }
    }

    @Test
    fun `draws nothing an error message asks for`() {
        val example = Parity.root.getAsJsonObject("example")
        val entry = Parity.root.getAsJsonArray("texts")[0].asJsonObject
        val answer = Parity.gson.fromJson(entry["answer"], InsightsAnswer::class.java)
        val insight = matchInsights(targetsOf(Parity.classesOf(example), RoutingSetup(), ""), answer).first()
        val error = DetailsAnswer.RecentError("<b>Error</b>", "<img src='https://evil.example'> <a href=\"x\">\n", "")
        val html = renderHover(
            hoverBlocks(
                insight, answer, TimeRange.DAY, "<i>app</i>",
                DetailsAnswer(null, listOf(error), null), emptyList(), Instant.EPOCH,
            ),
        ) { "https://observe.example/$it" }
        assertFalse(html.contains("<img"))
        assertFalse(html.contains("<i>"))
        assertFalse(html.contains("<b>Error"))
        assertEquals(2, Regex("<a href=\"https://observe\\.example/").findAll(html).count())
        assertEquals(2, Regex("<a ").findAll(html).count())
        assertTrue(html.contains("&lt;img src=&#39;https://evil.example&#39;&gt;"))
    }
}
