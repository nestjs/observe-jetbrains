package com.nestjs.observe

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.codeInsight.codeVision.CodeVisionHost
import com.intellij.codeInsight.codeVision.CodeVisionState
import com.intellij.lang.documentation.ide.IdeDocumentationTargetProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.WindowManager
import com.intellij.openapi.wm.impl.status.TextPanel
import com.intellij.platform.backend.documentation.impl.computeDocumentationBlocking
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestModeFlags
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.nestjs.observe.core.TimeRange
import com.nestjs.observe.core.beginSignIn
import com.nestjs.observe.core.finishSignIn
import com.nestjs.observe.ide.ObserveCodeVision
import com.nestjs.observe.ide.ObserveConfigurable
import com.nestjs.observe.ide.ObserveListener
import com.nestjs.observe.ide.ObserveProject
import com.nestjs.observe.ide.ObserveProjectSettings
import com.nestjs.observe.ide.ObserveSettings
import com.nestjs.observe.ide.ObserveStatusBar
import com.nestjs.observe.ide.ObserveStatusBarFactory
import com.nestjs.observe.ide.Selection
import com.nestjs.observe.ide.SelectionStore
import com.nestjs.observe.ide.Session
import com.nestjs.observe.ide.SignInListener
import com.nestjs.observe.ide.sentPage
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JTextField

/** The plugin in an editor, against a stand-in for the Observe API. */
class EditorTest : BasePlatformTestCase() {
    private class Asked(val path: String, val token: String?, val body: JsonObject?)

    private val asked = CopyOnWriteArrayList<Asked>()
    private lateinit var server: HttpServer

    @Volatile
    private var status = 200

    @Volatile
    private var detailsTakeMs = 0L

    @Volatile
    private var projects = "{}"

    override fun setUp() {
        super.setUp()
        server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val body = exchange.requestBody.readAllBytes().decodeToString()
            asked += Asked(
                path,
                exchange.requestHeaders.getFirst("Authorization"),
                body.takeIf { it.startsWith("{") }?.let { Parity.gson.fromJson(it, JsonObject::class.java) },
            )
            val answer = when (path) {
                "/editor/insights" -> INSIGHTS
                "/editor/method-details" -> DETAILS.also { Thread.sleep(detailsTakeMs) }
                "/editor/projects" -> projects
                "/oauth/register" -> """{"client_id":"client"}"""
                "/oauth/token" -> """{"access_token":"omcp_new"}"""
                else -> "{}"
            }.toByteArray()
            exchange.sendResponseHeaders(status, answer.size.toLong())
            exchange.responseBody.write(answer)
            exchange.close()
        }
        // Several at once, as a server does: one slow answer holds up no other.
        server.executor = Executors.newCachedThreadPool()
        server.start()
        ObserveSettings.get().apiUrl = apiUrl
        project.service<SelectionStore>().selection = Selection("p", "pub", "Shop", "a", "orders-api")
        Session.get().signedIn(apiUrl, "omcp_test")
        myFixture.addFileToProject("package.json", """{"dependencies":{"@nestjs/core":"^11.0.0"}}""")
        myFixture.addFileToProject("src/main.ts", "app.setGlobalPrefix('api');")
    }

    override fun tearDown() {
        try {
            server.stop(0)
            Session.get().signOut()
            project.service<SelectionStore>().selection = null
            ObserveSettings.get().apiUrl = ""
            ObserveProject.get(project).reset()
        } catch (error: Throwable) {
            addSuppressedException(error)
        } finally {
            super.tearDown()
        }
    }

    private val apiUrl get() = "http://127.0.0.1:${server.address.port}"
    private val insightsAsked get() = asked.filter { it.path == "/editor/insights" }

    private fun openController() {
        val file = myFixture.addFileToProject(
            "src/orders.controller.ts",
            """
            @Controller('orders')
            export class OrdersController {
              /** Finds one order. */
              @Get(':id')
              findOne(id: string): string { return this.price(id); }
              private price(id: string) { return id; }
              unseen() {}
            }
            """.trimIndent(),
        )
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
    }

    private fun <T> inBackground(compute: () -> T): T =
        PlatformTestUtil.waitForFuture(ApplicationManager.getApplication().executeOnPooledThread(Callable(compute)), 20_000)

    private fun lines(): List<Pair<String, String>> {
        // "Not ready" is the answer whenever a write was waiting: the editor asks again, and so does this.
        var state: CodeVisionState = CodeVisionState.NotReady
        PlatformTestUtil.waitWithEventsDispatching(
            "never ready",
            {
                state = inBackground { ObserveCodeVision().computeCodeVision(myFixture.editor, Unit) }
                state.isReady
            },
            10,
        )
        return state.result.map { (range, entry) ->
            myFixture.editor.document.getText(range).substringBefore("\n") to entry.longPresentation
        }
    }

    /** Looks until the numbers are in, as the editor does when it is told to draw again. */
    private fun linesOnceAsked(): List<Pair<String, String>> {
        PlatformTestUtil.waitWithEventsDispatching("no lines", { lines().isNotEmpty() }, 10)
        return lines()
    }

    private fun documentation(at: String): String? {
        val offset = myFixture.editor.document.text.indexOf(at)
        return inBackground { hoverAt(offset) }
    }

    private fun hoverAt(offset: Int): String? =
            ProgressManager.getInstance().runProcess<String?>(
                {
                    val target = ReadAction.compute<_, Throwable> {
                        IdeDocumentationTargetProvider.getInstance(project)
                            .documentationTargets(myFixture.editor, myFixture.file, offset).firstOrNull()?.createPointer()
                    } ?: return@runProcess null
                    computeDocumentationBlocking(target)?.html
                },
                EmptyProgressIndicator(),
            )

    fun `test draws a line above each method with data, and none above the others`() {
        openController()
        assertEquals(
            listOf(
                "@Get(':id')" to "4.2k requests/h · p95 180 ms · 3 server errors in 24 h",
                "private price" to "4.2k calls/h · avg 64 ms",
            ),
            linesOnceAsked(),
        )
        assertEquals("Bearer omcp_test", insightsAsked.single().token)
        assertEquals(
            """{"projectId":"p","applicationId":"a","range":"1d","classes":["OrdersController"],"paths":["/api/orders/:id","/orders/:id"]}""",
            insightsAsked.single().body.toString(),
        )
    }

    fun `test the IDE itself draws the lines, and takes them away when switched off`() {
        TestModeFlags.set(CodeVisionHost.isCodeVisionTestKey, true, testRootDisposable)
        openController()
        myFixture.doHighlighting()
        fun drawn() = myFixture.editor.inlayModel.getBlockElementsInRange(0, myFixture.editor.document.textLength).size
        fun show(enabled: Boolean) {
            ObserveSettings.get().enabled = enabled
            ObserveListener.publish(sessionChanged = false)
        }
        PlatformTestUtil.waitWithEventsDispatching("not drawn", { drawn() == 2 }, 20)
        show(false)
        PlatformTestUtil.waitWithEventsDispatching("still drawn", { drawn() == 0 }, 20)
        show(true)
        PlatformTestUtil.waitWithEventsDispatching("not drawn again", { drawn() == 2 }, 20)
        assertEquals("off and on again asks nothing new", 1, insightsAsked.size)
    }

    fun `test asks about names once they are saved, and keeps the numbers while typing`() {
        openController()
        linesOnceAsked()
        WriteCommandAction.runWriteCommandAction(project) {
            val document = myFixture.editor.document
            document.insertString(0, "class HalfTyp { x() {} }\n")
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
        assertEquals(2, lines().size)
        Thread.sleep(300)
        assertEquals(1, insightsAsked.size)
        FileDocumentManager.getInstance().saveAllDocuments()
        linesOnceAsked()
        assertEquals(2, insightsAsked.size)
        assertTrue(insightsAsked.last().body.toString().contains("HalfTyp"))
    }

    fun `test says nothing of a test file, or of a project without Nest`() {
        val spec = myFixture.addFileToProject("src/orders.spec.ts", "class OrdersSpec { run() {} }")
        myFixture.configureFromExistingVirtualFile(spec.virtualFile)
        assertEmpty(lines())
        assertEquals("// Nothing is sent for this file.", inRead { sentPage(ObserveProject.get(project).requestFor(myFixture.file)) })
        val other = myFixture.addFileToProject("src/plain.ts", "class Plain { run() {} }")
        WriteCommandAction.runWriteCommandAction(project) {
            myFixture.findFileInTempDir("package.json").setBinaryContent("{}".toByteArray())
        }
        myFixture.configureFromExistingVirtualFile(other.virtualFile)
        assertEmpty(lines())
        assertEmpty(insightsAsked)
    }

    private fun <T> inRead(compute: () -> T): T = inBackground { ReadAction.compute<T, Throwable> { compute() } }

    fun `test adds the numbers to the documentation of a method, and keeps what it said`() {
        openController()
        linesOnceAsked()
        val html = documentation("findOne")!!
        assertTrue(html, html.contains("Finds one order."))
        assertTrue("the numbers come after it, set apart", html.indexOf("Finds one order.") < html.indexOf("<hr>"))
        assertTrue(html, html.contains("101k requests"))
        assertTrue(html, html.contains("<code>QueryFailedError</code>"))
        assertTrue(html, html.contains("&lt;img src=x&gt;"))
        assertFalse(html, html.contains("<img src=x"))
        assertEquals("/api/orders/:id", asked.last().body!!["route"].asJsonObject["path"].asString)
        // Where it is called, the documentation is the IDE's own.
        assertFalse(documentation("price(id);").orEmpty().contains("calls"))
    }

    fun `test a token that no longer works signs out, once and quietly`() {
        openController()
        status = 401
        lines()
        PlatformTestUtil.waitWithEventsDispatching("still signed in", { Session.get().token == null }, 10)
        assertEmpty(lines())
        assertEquals(1, insightsAsked.size)
    }

    private fun projectsWith(vararg names: String) =
        """{"dashboardUrl":"https://dash.example","notIncluded":0,"projects":[{"id":"p1","publicId":"pub1","name":"Shop","applications":[""" +
            names.joinToString(",") { """{"id":"id-$it","name":"$it","displayName":null}""" } + "]}]}"

    fun `test finds the application by name once Nest code is open, and shows its numbers`() {
        project.service<SelectionStore>().selection = null
        projects = projectsWith("orders-api", "billing")
        myFixture.addFileToProject("src/app.module.ts", "ObserveModule.forRoot({ serviceId: 'orders-api' })")
        openController()
        assertEquals(2, linesOnceAsked().size)
        assertEquals("orders-api", project.service<SelectionStore>().selection?.applicationName)
        assertEquals("id-orders-api", insightsAsked.single().body!!["applicationId"].asString)
        assertEquals("https://dash.example", ObserveSettings.get().dashboardUrl)
        assertEquals(1, asked.count { it.path == "/editor/projects" })
    }

    fun `test chooses nothing between two it cannot tell apart, and looks once`() {
        project.service<SelectionStore>().selection = null
        projects = projectsWith("one", "two")
        openController()
        repeat(3) {
            assertEmpty(lines())
            settle(200)
        }
        assertNull(project.service<SelectionStore>().selection)
        assertEquals(listOf("/editor/projects"), asked.map { it.path })
    }

    fun `test a project without Nest asks nothing at all, signed in or not`() {
        project.service<SelectionStore>().selection = null
        projects = projectsWith("orders-api")
        WriteCommandAction.runWriteCommandAction(project) {
            myFixture.findFileInTempDir("package.json").setBinaryContent("{}".toByteArray())
        }
        openController()
        Session.get().signedIn(apiUrl, "omcp_again")
        repeat(3) {
            assertEmpty(lines())
            settle(200)
        }
        assertNull(status())
        assertEmpty(asked)
    }

    private fun settle(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(10)
        }
    }

    fun `test typing does not wait for a hover that waits for the server`() {
        openController()
        linesOnceAsked()
        detailsTakeMs = 1_500
        val offset = myFixture.editor.document.text.indexOf("findOne")
        val html = ApplicationManager.getApplication().executeOnPooledThread(Callable { hoverAt(offset) })
        PlatformTestUtil.waitWithEventsDispatching(
            "never asked", { asked.any { it.path == "/editor/method-details" } }, 10,
        )
        val started = System.nanoTime()
        WriteCommandAction.runWriteCommandAction(project) { myFixture.editor.document.insertString(0, " ") }
        val waited = (System.nanoTime() - started) / 1_000_000
        assertTrue("typing waited $waited ms", waited < 500)
        assertFalse("the hover was still waiting", html.isDone)
        PlatformTestUtil.waitForFuture(html, 10_000)
    }

    fun `test the status bar item redraws itself when something changes`() {
        openController()
        linesOnceAsked()
        val widget = ObserveStatusBarFactory().createWidget(project) as ObserveStatusBar
        Disposer.register(testRootDisposable, widget)
        widget.install(WindowManager.getInstance().getStatusBar(project))
        widget.setEditor(myFixture.editor)
        widget.updateInTests(true)
        fun text() = (widget.component as TextPanel).text
        PlatformTestUtil.waitWithEventsDispatching("never shown", { text() == "Observe · orders-api · 24 h" }, 10)
        ObserveSettings.get().range = TimeRange.WEEK
        try {
            ObserveListener.publish(sessionChanged = false)
            PlatformTestUtil.waitWithEventsDispatching("not redrawn: ${text()}", { text() == "Observe · orders-api · 7 days" }, 10)
        } finally {
            ObserveSettings.get().range = TimeRange.DAY
        }
    }

    private fun status(): String? {
        val bar = ObserveStatusBar(project)
        Disposer.register(testRootDisposable, bar)
        return inRead { bar.describe(myFixture.file.virtualFile)?.first }
    }

    fun `test the status bar says what is shown, or why nothing is`() {
        openController()
        linesOnceAsked()
        assertEquals("Observe · orders-api · 24 h", status())
        ObserveSettings.get().enabled = false
        assertEquals("Observe: off", status())
        ObserveSettings.get().enabled = true
        project.service<SelectionStore>().selection = null
        assertEquals("Observe: choose application", status())
        Session.get().signOut()
        assertEquals("Observe: sign in", status())
    }

    fun `test a project that is not trusted says so and asks nothing`() {
        openController()
        val nothingAsked = asked.size
        val observe = ObserveProject.get(project)
        val usual = observe.isTrusted
        observe.isTrusted = { false }
        try {
            assertEquals("Observe: project not trusted", status())
            assertEquals(nothingAsked, asked.size)
        } finally {
            observe.isTrusted = usual
        }
        assertFalse(status() == "Observe: project not trusted")
    }

    fun `test the status bar says when Observe is not answering, and keeps the rest quiet`() {
        openController()
        status = 503
        lines()
        PlatformTestUtil.waitWithEventsDispatching(
            "never offline", { status() == "Observe · orders-api · offline" }, 10,
        )
        assertNotNull(Session.get().token)
        lines()
        Thread.sleep(300)
        assertEquals("it waits before asking again", 1, insightsAsked.size)
    }

    fun `test the settings page keeps what is set on it`() {
        val page = ObserveConfigurable(project)
        try {
            val content = page.createComponent()!!
            page.reset()
            assertFalse(page.isModified)
            @Suppress("UNCHECKED_CAST")
            val ranges = UIUtil.findComponentOfType(content, JComboBox::class.java) as JComboBox<Any?>
            val shown = ranges.renderer.getListCellRendererComponent(JList(), ranges.selectedItem, -1, false, false)
            assertEquals("Last 24 h", (shown as JLabel).text)
            UIUtil.findComponentOfType(content, JCheckBox::class.java)!!.isSelected = false
            UIUtil.findComponentsOfType(content, JTextField::class.java).first().text = " gateway "
            assertTrue(page.isModified)
            page.apply()
            assertFalse(ObserveSettings.get().enabled)
            assertEquals("gateway", ObserveProjectSettings.get(project).routePrefix)
            assertEquals(apiUrl, ObserveSettings.get().apiUrl)
            assertNotNull("the same server, so still signed in", Session.get().token)
        } finally {
            page.disposeUIResources()
            ObserveSettings.get().enabled = true
            ObserveProjectSettings.get(project).routePrefix = ""
        }
    }

    fun `test a token is never offered to another server`() {
        assertNotNull(Session.get().token)
        ObserveSettings.get().apiUrl = "https://elsewhere.example"
        assertNull(Session.get().token)
    }

    fun `test signs in through the browser's answer, and takes no other`() {
        SignInListener().use { listener ->
            val http = Session.get().http
            val pending = inBackground { beginSignIn(apiUrl, listener.redirectUri, "WebStorm", http) }
            fun visit(url: String) = inBackground {
                HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.ofString(),
                )
            }
            val answer = "${listener.redirectUri}?code=a%2Bb&state=${pending.state}"
            assertEquals("before it is expected", 404, visit(answer).statusCode())
            listener.expect(pending.state)
            assertEquals(404, visit("${listener.redirectUri}?code=x&state=other").statusCode())
            assertEquals(404, visit(answer.replace("signed-in", "other")).statusCode())
            val page = visit(answer)
            assertEquals(200, page.statusCode())
            assertFalse(page.body().contains(pending.state))
            val query = inBackground { listener.await(EmptyProgressIndicator()) }!!
            assertEquals("omcp_new", inBackground { finishSignIn(pending, query, http) })
        }
    }

    private companion object {
        val INSIGHTS = JsonObject().apply {
            add("window", Parity.gson.toJsonTree(mapOf("minutes" to 1440, "clampedByPlan" to false)))
            add("coverage", Parity.gson.fromJson("""{"kind":"complete","keepRate":null}""", JsonObject::class.java))
            addProperty("keepRateChanged", false)
            add(
                "methods",
                Parity.gson.fromJson(
                    """[{"className":"OrdersController","methodKey":"price","calls":100800,"avgMs":64,"maxMs":900,"ownMs":4,"errors":0}]""",
                    JsonArray::class.java,
                ),
            )
            add(
                "routes",
                Parity.gson.fromJson(
                    """[{"method":"GET","path":"/api/orders/:id","requests":100800,"p50Ms":41,"p95Ms":180,"clientErrors":0,"serverErrors":3}]""",
                    JsonArray::class.java,
                ),
            )
        }.toString()
        const val DETAILS = """{"previousP95Ms":121,"slowestQuery":null,
            "errors":[{"fingerprint":"f","name":"QueryFailedError","message":"<img src=x>","lastSeenAt":"2026-12-16T10:00:00Z"}]}"""
    }
}
