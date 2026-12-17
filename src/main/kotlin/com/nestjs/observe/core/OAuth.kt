package com.nestjs.observe.core

import com.google.gson.JsonObject
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpRequest
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64

/*
 * Sign-in through the browser: the OAuth flow of Observe's MCP server, as any
 * MCP client uses it. The plugin registers itself, sends the person to
 * approve, and exchanges the code it is handed back, which only the holder of
 * the PKCE verifier can do. It asks for a read-only token.
 */

class SignInFailure(override val message: String) : Exception(message)

class PendingSignIn(
    val apiUrl: String,
    val clientId: String,
    val redirectUri: String,
    val state: String,
    val verifier: String,
    val authorizeUrl: String,
)

fun beginSignIn(apiUrl: String, redirectUri: String, editorName: String, http: HttpSender): PendingSignIn {
    val registered = post(
        "$apiUrl/oauth/register",
        gson.toJson(
            mapOf(
                "client_name" to "NestJS Observe for $editorName",
                "redirect_uris" to listOf(redirectUri),
                "token_endpoint_auth_method" to "none",
                "grant_types" to listOf("authorization_code"),
                "response_types" to listOf("code"),
            ),
        ),
        "application/json",
        http,
    )
    val clientId = registered.text("client_id")
        ?: throw SignInFailure("NestJS Observe did not accept the sign-in request.")
    val verifier = randomText(32)
    val state = randomText(16)
    val challenge = base64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
    val authorizeUrl = "$apiUrl/oauth/authorize?" + formEncode(
        "response_type" to "code",
        "client_id" to clientId,
        "redirect_uri" to redirectUri,
        "code_challenge" to challenge,
        "code_challenge_method" to "S256",
        "scope" to "mcp:read",
        "state" to state,
    )
    return PendingSignIn(apiUrl, clientId, redirectUri, state, verifier, authorizeUrl)
}

/** The token for what the browser handed back. Throws when it was refused. */
fun finishSignIn(pending: PendingSignIn, query: String, http: HttpSender): String {
    val params = parseQuery(query)
    if (params["state"] != pending.state) {
        throw SignInFailure("This sign-in was started somewhere else. Try again.")
    }
    val code = params["code"]?.ifEmpty { null } ?: throw SignInFailure(
        if (params["error"] == "access_denied") "Sign-in was declined." else "Sign-in did not finish. Try again.",
    )
    val answer = post(
        "${pending.apiUrl}/oauth/token",
        formEncode(
            "grant_type" to "authorization_code",
            "code" to code,
            "client_id" to pending.clientId,
            "redirect_uri" to pending.redirectUri,
            "code_verifier" to pending.verifier,
        ),
        "application/x-www-form-urlencoded",
        http,
    )
    return answer.text("access_token") ?: throw SignInFailure("Sign-in did not finish. Try again.")
}

fun parseQuery(query: String): Map<String, String> =
    query.split("&").filter { it.isNotEmpty() }.associate {
        val (name, value) = it.split("=", limit = 2).let { parts -> parts[0] to parts.getOrElse(1) { "" } }
        decode(name) to decode(value)
    }

/** A stray `%` is kept as it is rather than refused. */
private fun decode(value: String) =
    runCatching { URLDecoder.decode(value, Charsets.UTF_8) }.getOrDefault(value)

private fun formEncode(vararg fields: Pair<String, String>) =
    fields.joinToString("&") { (name, value) -> "${encode(name)}=${encode(value)}" }

private fun randomText(bytes: Int) = base64(ByteArray(bytes).also(SecureRandom()::nextBytes))

private fun base64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

private fun JsonObject.text(name: String) =
    get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

private fun post(url: String, body: String, contentType: String, http: HttpSender): JsonObject {
    val answer = try {
        http.send(
            HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", contentType)
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
        )
    } catch (_: IOException) {
        throw SignInFailure("NestJS Observe cannot be reached. Try again later.")
    } catch (_: IllegalArgumentException) {
        throw SignInFailure("The Observe address in the settings is not a valid one.")
    }
    if (answer.status !in 200..299) {
        throw SignInFailure("Sign-in was refused (${answer.status}). Try again.")
    }
    return runCatching { gson.fromJson(answer.body, JsonObject::class.java) }.getOrNull()
        ?: throw SignInFailure("Sign-in did not finish. Try again.")
}
