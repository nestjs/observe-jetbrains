package com.nestjs.observe

import com.google.gson.JsonObject
import com.nestjs.observe.core.AnswerCache
import com.nestjs.observe.core.ApiFailure
import com.nestjs.observe.core.ApplicationEntry
import com.nestjs.observe.core.DetailsRequest
import com.nestjs.observe.core.FailureKind
import com.nestjs.observe.core.HttpAnswer
import com.nestjs.observe.core.HttpSender
import com.nestjs.observe.core.ObserveApi
import com.nestjs.observe.core.ProjectEntry
import com.nestjs.observe.core.SignInFailure
import com.nestjs.observe.core.TimeRange
import com.nestjs.observe.core.beginSignIn
import com.nestjs.observe.core.finishSignIn
import com.nestjs.observe.core.guessApplication
import com.nestjs.observe.core.httpSender
import com.nestjs.observe.core.parseQuery
import com.nestjs.observe.core.serviceIdsIn
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Flow
import java.util.concurrent.atomic.AtomicInteger

class NetworkTest {
    private fun bodyOf(request: HttpRequest): String {
        val reader = HttpResponse.BodySubscribers.ofString(Charsets.UTF_8)
        request.bodyPublisher().get().subscribe(object : Flow.Subscriber<java.nio.ByteBuffer> {
            override fun onSubscribe(subscription: Flow.Subscription) = reader.onSubscribe(subscription)
            override fun onNext(item: java.nio.ByteBuffer) = reader.onNext(listOf(item))
            override fun onError(error: Throwable) = reader.onError(error)
            override fun onComplete() = reader.onComplete()
        })
        return reader.body.toCompletableFuture().get()
    }

    // ---- The API ----

    private fun failureOf(answer: () -> HttpAnswer): FailureKind =
        assertThrows(ApiFailure::class.java) {
            ObserveApi("https://api.example", "omcp_x") { answer() }.projects()
        }.kind

    @Test
    fun `reads every refusal as what to do about it`() {
        assertEquals(FailureKind.SIGNED_OUT, failureOf { HttpAnswer(401, "{}") })
        assertEquals(FailureKind.NOT_INCLUDED, failureOf { HttpAnswer(403, """{"feature":"mcp"}""") })
        assertEquals(FailureKind.NO_ACCESS, failureOf { HttpAnswer(403, "{}") })
        assertEquals(FailureKind.NO_ACCESS, failureOf { HttpAnswer(403, "<html>") })
        assertEquals(FailureKind.NO_ACCESS, failureOf { HttpAnswer(404, "{}") })
        for (status in listOf(302, 429, 503)) {
            assertEquals(FailureKind.UNREACHABLE, failureOf { HttpAnswer(status, "{}") })
        }
        for (body in listOf("<html>", "", "null", "{}", "[]")) {
            assertEquals(body, FailureKind.UNREACHABLE, failureOf { HttpAnswer(200, body) })
        }
        assertEquals(FailureKind.UNREACHABLE, failureOf { throw IOException("offline") })
    }

    @Test
    fun `an address that is not one is unreachable, not a crash`() {
        for (address in listOf("", "observe api", "ftp://x")) {
            val failure = assertThrows(ApiFailure::class.java) {
                ObserveApi(address, "t", httpSender()).projects()
            }
            assertEquals(FailureKind.UNREACHABLE, failure.kind)
        }
    }

    @Test
    fun `follows no redirect with the token in hand`() {
        val asked = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            asked += exchange.requestURI.path
            exchange.responseHeaders.add("Location", "/elsewhere")
            exchange.sendResponseHeaders(307, -1)
            exchange.close()
        }
        server.start()
        try {
            val api = ObserveApi("http://127.0.0.1:${server.address.port}", "omcp_x", httpSender())
            assertThrows(ApiFailure::class.java) { api.projects() }
            assertEquals(listOf("/editor/projects"), asked)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `leaves out what it does not have`() {
        lateinit var sent: HttpRequest
        val api = ObserveApi("https://api.example", "omcp_x") {
            sent = it
            HttpAnswer(200, """{"errors":[],"previousP95Ms":null,"slowestQuery":null}""")
        }
        api.methodDetails(DetailsRequest("p", null, TimeRange.WEEK, "A", "b", null))
        assertEquals("""{"projectId":"p","range":"7d","className":"A","methodKey":"b"}""", bodyOf(sent))
        assertEquals("Bearer omcp_x", sent.headers().firstValue("Authorization").get())
        api.methodDetails(DetailsRequest("p", "a", TimeRange.HOUR, "A", "b", DetailsRequest.Route(null, "/x")))
        assertTrue(bodyOf(sent).endsWith(""""route":{"path":"/x"}}"""))
    }

    // ---- The cache ----

    private var now = 1_000_000L
    private val cache = AnswerCache { now }
    private fun pass(minutes: Int) {
        now += minutes * 60_000L
    }

    @Test
    fun `asks once for two who look at the same time, then not for five minutes`() {
        val asked = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<String?> {
                cache.get("a") { asked.incrementAndGet(); started.countDown(); release.await(); "answer" }
            }
            started.await()
            assertFalse(cache.isDue("a"))
            val second = pool.submit<String?> { cache.get("a") { asked.incrementAndGet(); "other" } }
            release.countDown()
            assertEquals("answer", first.get())
            assertEquals("answer", second.get())
        } finally {
            pool.shutdownNow()
        }
        pass(4)
        assertEquals("answer", cache.get("a") { asked.incrementAndGet(); "other" })
        assertEquals(1, asked.get())
        pass(1)
        assertEquals("newer", cache.get("a") { asked.incrementAndGet(); "newer" })
    }

    @Test
    fun `waits longer after each failure, for every file, and keeps what it had for an hour`() {
        val offline: () -> String = { throw ApiFailure(FailureKind.UNREACHABLE, "") }
        cache.get("a") { "old" }
        pass(5)
        assertThrows(ApiFailure::class.java) { cache.get("a", offline) }
        assertEquals("old", cache.peek<String>("a"))
        assertNull(cache.get("b", offline))
        pass(1)
        assertThrows(ApiFailure::class.java) { cache.get("b", offline) }
        pass(1)
        assertFalse(cache.isDue("b"))
        pass(1)
        assertTrue(cache.isDue("b"))
        pass(60)
        assertNull(cache.peek<String>("a"))
    }

    @Test
    fun `drops an answer that arrives after it was cleared`() {
        cache.get("a") {
            cache.clear()
            "the last account's"
        }
        assertNull(cache.peek<String>("a"))
        assertTrue(cache.isDue("a"))
    }

    @Test
    fun `a question given up on does not count as the server failing`() {
        assertThrows(InterruptedException::class.java) { cache.get<String>("a") { throw InterruptedException() } }
        assertTrue(cache.isDue("a"))
    }

    // ---- Choosing the application ----

    private fun application(name: String, displayName: String? = null) = ApplicationEntry(name, name, displayName)
    private val projects = listOf(
        ProjectEntry("1", "p1", "Shop", listOf(application("orders-api"), application("billing"))),
        ProjectEntry("2", "p2", "Staging", listOf(application("billing", "Billing API"))),
    )

    @Test
    fun `takes the strongest name that fits one application`() {
        assertEquals("orders-api", guessApplication(projects, listOf("billing", "@acme/orders_api"))?.application?.name)
        assertNull(guessApplication(projects, listOf("billing")))
        assertNull(guessApplication(projects, listOf("other")))
        assertEquals("billing", guessApplication(projects.drop(1), emptyList())?.application?.name)
        assertEquals(
            listOf("orders-api"),
            serviceIdsIn("forRoot({ serviceId: 'orders-api' }), { serviceId: env.ID }, { serviceId: `a-\${b}` }"),
        )
    }

    // ---- Signing in ----

    private val sent = mutableListOf<HttpRequest>()
    private val server = HttpSender { request ->
        sent += request
        if (request.uri().path.endsWith("/register")) {
            HttpAnswer(201, """{"client_id":"client"}""")
        } else {
            HttpAnswer(200, """{"access_token":"omcp_token"}""")
        }
    }

    private fun begin() = beginSignIn("https://api.example", "http://127.0.0.1:4000/signed-in", "WebStorm", server)

    @Test
    fun `asks to read only, with a challenge only this editor can answer`() {
        val pending = begin()
        val registered = Parity.gson.fromJson(bodyOf(sent[0]), JsonObject::class.java)
        assertEquals("NestJS Observe for WebStorm", registered["client_name"].asString)
        assertEquals("http://127.0.0.1:4000/signed-in", registered["redirect_uris"].asJsonArray.single().asString)
        val query = parseQuery(URI(pending.authorizeUrl).rawQuery)
        assertEquals("mcp:read", query["scope"])
        assertEquals(pending.redirectUri, query["redirect_uri"])
        val digest = MessageDigest.getInstance("SHA-256").digest(pending.verifier.toByteArray())
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(digest), query["code_challenge"])
        assertFalse(pending.authorizeUrl.contains(pending.verifier))
    }

    @Test
    fun `exchanges the code it is handed for a token`() {
        val pending = begin()
        assertEquals("omcp_token", finishSignIn(pending, "code=a%2Bb&state=${pending.state}", server))
        val body = parseQuery(bodyOf(sent[1]))
        assertEquals(pending.verifier, body["code_verifier"])
        assertEquals("a+b", body["code"])
    }

    @Test
    fun `takes no answer to a question it did not ask`() {
        val pending = begin()
        val stray = assertThrows(SignInFailure::class.java) { finishSignIn(pending, "code=abc&state=other", server) }
        assertTrue(stray.message.contains("started somewhere else"))
        val declined = assertThrows(SignInFailure::class.java) {
            finishSignIn(pending, "error=access_denied&state=${pending.state}", server)
        }
        assertTrue(declined.message.contains("declined"))
        assertEquals(1, sent.size)
    }
}
