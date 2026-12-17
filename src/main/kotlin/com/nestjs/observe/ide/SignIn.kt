package com.nestjs.observe.ide

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationNamesInfo
import com.intellij.openapi.progress.ProgressIndicator
import com.nestjs.observe.core.beginSignIn
import com.nestjs.observe.core.finishSignIn
import com.nestjs.observe.core.parseQuery
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val SIGN_IN_TIMEOUT_MS = 10 * 60_000L

/**
 * Takes the one answer of a sign-in from the browser. It listens on this
 * computer only, on a port the system picks, for as long as the sign-in runs.
 */
class SignInListener : AutoCloseable {
    private val answer = CompletableFuture<String>()

    @Volatile
    private var state: String? = null

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
        createContext("/") { exchange -> exchange.use(::respond) }
        start()
    }

    val redirectUri = "http://127.0.0.1:${server.address.port}/signed-in"

    /** Only an answer that carries this is taken; any other page that calls is told nothing. */
    fun expect(state: String) {
        this.state = state
    }

    /** The answer's query, or null when nobody answered in time. */
    fun await(indicator: ProgressIndicator): String? {
        val deadline = System.currentTimeMillis() + SIGN_IN_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            indicator.checkCanceled()
            try {
                return answer.get(200, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // Not yet.
            }
        }
        return null
    }

    private fun respond(exchange: HttpExchange) {
        // Raw: `parseQuery` decodes it, and once is enough.
        val query = exchange.requestURI.rawQuery.orEmpty()
        val expected = exchange.requestMethod == "GET" &&
            exchange.requestURI.path == "/signed-in" &&
            state.let { it != null && parseQuery(query)["state"] == it }
        if (!expected) {
            exchange.sendResponseHeaders(404, -1)
            return
        }
        // The same page whatever was answered, with nothing of the request in it.
        val page = REPLY.toByteArray()
        exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        exchange.responseHeaders.add("Cache-Control", "no-store")
        exchange.responseHeaders.add("Referrer-Policy", "no-referrer")
        exchange.responseHeaders.add("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'")
        exchange.sendResponseHeaders(200, page.size.toLong())
        exchange.responseBody.write(page)
        answer.complete(query)
    }

    private inline fun HttpExchange.use(block: (HttpExchange) -> Unit) = try {
        block(this)
    } finally {
        close()
    }

    override fun close() = server.stop(1)
}

private val REPLY = """
    <!doctype html>
    <html lang="en">
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width">
    <title>NestJS Observe</title>
    <style>
      :root { color-scheme: light dark; }
      body { font: 16px/1.5 system-ui, sans-serif; display: grid; place-content: center; min-height: 90vh; text-align: center; padding: 0 1rem; }
      h1 { font-size: 1.4rem; margin: 0 0 .25rem; }
      p { margin: 0; opacity: .7; }
    </style>
    <h1>Back to your editor</h1>
    <p>NestJS Observe has your answer. You can close this tab.</p>
    </html>
""".trimIndent()

/** Signs in through the browser and keeps the token. False when it was not finished. */
fun signIn(indicator: ProgressIndicator): Boolean = SignInListener().use { listener ->
    val session = Session.get()
    val editorName = ApplicationNamesInfo.getInstance().fullProductName
    val pending = beginSignIn(ObserveSettings.get().apiUrl, listener.redirectUri, editorName, session.http)
    listener.expect(pending.state)
    BrowserUtil.browse(pending.authorizeUrl)
    val query = listener.await(indicator) ?: return false
    session.signedIn(pending.apiUrl, finishSignIn(pending, query, session.http))
    true
}
