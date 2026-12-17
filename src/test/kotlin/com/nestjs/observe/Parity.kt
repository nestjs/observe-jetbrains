package com.nestjs.observe

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.nestjs.observe.core.ControllerDecorator
import com.nestjs.observe.core.HoverBlock
import com.nestjs.observe.core.HoverPart
import com.nestjs.observe.core.InsightsRequest
import com.nestjs.observe.core.RouteDecorator
import com.nestjs.observe.core.RoutingSetup
import com.nestjs.observe.core.Said
import com.nestjs.observe.core.SourceClass
import com.nestjs.observe.core.SourceMethod
import com.nestjs.observe.core.Version
import com.nestjs.observe.core.Versioning

/** What the VS Code extension makes of the same inputs. Written by `scripts/parity.sh`. */
object Parity {
    val gson = Gson()
    val root: JsonObject by lazy {
        gson.fromJson(javaClass.getResource("/parity.json")!!.readText(), JsonObject::class.java)
    }

    val sources get() = root.getAsJsonArray("sources").map { it.asJsonObject }
    val setups get() = root.getAsJsonArray("setups").map { it.asJsonObject }

    fun classesOf(source: JsonObject): List<SourceClass> =
        source.getAsJsonArray("classes").map { it.asJsonObject }.map { node ->
            SourceClass(
                node["name"].asString,
                node["controller"].orNull()?.asJsonObject?.let {
                    ControllerDecorator(strings(it["paths"]), said(it["versions"]))
                },
                node["hasPrivateNames"].asBoolean,
                node.getAsJsonArray("methods").map { it.asJsonObject }.map { method ->
                    SourceMethod(
                        method["name"].asString,
                        method["start"].asInt,
                        method["nameStart"].asInt,
                        method["nameEnd"].asInt,
                        method.getAsJsonArray("routes").map { it.asJsonObject }.map {
                            RouteDecorator(it["httpMethod"].asString, strings(it["paths"]), said(it["versions"]))
                        },
                    )
                },
            )
        }

    fun setupOf(entry: JsonObject): RoutingSetup = entry.getAsJsonObject("setup").let { setup ->
        RoutingSetup(
            setup["globalPrefix"].orNull()?.asString,
            setup["versioning"].orNull()?.asJsonObject?.let { versioning ->
                Versioning(versioning["prefix"].asString, versioning.getAsJsonArray("defaultVersions").map(::version))
            },
        )
    }

    fun requestOf(node: JsonElement): InsightsRequest? = node.orNull()?.let { gson.fromJson(it, InsightsRequest::class.java) }

    fun hoverOf(node: JsonArray): List<HoverBlock> = node.map { block ->
        block.asJsonArray.map { line ->
            line.asJsonArray.map { part ->
                val fields = part.asJsonObject
                val text = fields["text"].asString
                when (fields["kind"].asString) {
                    "code" -> HoverPart.Code(text)
                    "link" -> HoverPart.Link(text, fields["page"].asString)
                    else -> HoverPart.Text(text, fields["bold"]?.asBoolean == true)
                }
            }
        }
    }

    private fun strings(node: JsonElement): List<String>? = node.orNull()?.asJsonArray?.map { it.asString }

    private fun version(node: JsonElement) = Version(if (node.isJsonObject) null else node.asString)

    private fun said(node: JsonElement): Said<Version> = when {
        node.isJsonArray -> Said.These(node.asJsonArray.map(::version))
        node.asString == "nothing" -> Said.Nothing
        else -> Said.Unreadable
    }

    private fun JsonElement?.orNull() = this?.takeUnless { it.isJsonNull }
}
