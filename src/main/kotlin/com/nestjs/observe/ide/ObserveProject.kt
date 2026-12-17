package com.nestjs.observe.ide

import com.intellij.codeInsight.codeVision.CodeVisionHost
import com.intellij.ide.BrowserUtil
import com.intellij.lang.javascript.psi.ecma6.TypeScriptClass
import com.intellij.lang.javascript.psi.stubs.JSClassIndex
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.IdeFrame
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.util.messages.Topic
import com.nestjs.observe.core.AnswerCache
import com.nestjs.observe.core.ApiFailure
import com.nestjs.observe.core.ApplicationEntry
import com.nestjs.observe.core.DetailsAnswer
import com.nestjs.observe.core.FailureKind
import com.nestjs.observe.core.InsightsAnswer
import com.nestjs.observe.core.InsightsRequest
import com.nestjs.observe.core.MethodInsight
import com.nestjs.observe.core.ProjectEntry
import com.nestjs.observe.core.ProjectsAnswer
import com.nestjs.observe.core.Scope
import com.nestjs.observe.core.Target
import com.nestjs.observe.core.describeRequest
import com.nestjs.observe.core.detailsRequest
import com.nestjs.observe.core.encode
import com.nestjs.observe.core.guessApplication
import com.nestjs.observe.core.hoverBlocks
import com.nestjs.observe.core.matchInsights
import com.nestjs.observe.core.renderHover
import com.nestjs.observe.core.targetsOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** How long a hover waits for its second half before showing the first alone. */
private const val HOVER_WAIT_MS = 2_000L
private val TYPESCRIPT = setOf("ts", "mts", "cts")
private val NOT_APPLICATION_CODE = Regex("""(\.(spec|test|e2e-spec|int-spec|d)\.[mc]?ts$)|/node_modules/""")
private const val DEFAULT_DASHBOARD_URL = "https://observe.nestjs.com"
private val LOG = logger<ObserveProject>()

/** What one open file shows. */
class FileState(val answer: InsightsAnswer, val insights: List<MethodInsight>)

/** The plugin in one open project: what it shows, and when it asks. */
@Service(Service.Level.PROJECT)
class ObserveProject(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val cache = AnswerCache()
    private val facts = WorkspaceFacts(project)
    private val store = project.service<SelectionStore>()
    private val settings get() = ObserveSettings.get()

    /** Each open file's methods as of its last save. */
    private val saved = ConcurrentHashMap<VirtualFile, List<Target>>()
    private val settingUp = Mutex()
    private val triedByName = AtomicBoolean()

    @Volatile
    var failure: ApiFailure? = null
        private set

    val selection: Selection? get() = store.selection

    /** Replaced in tests, where the IDE trusts every project. */
    internal var isTrusted = { TrustedProjects.isProjectTrusted(project) }

    init {
        // What asks again: saving, and coming back to a file or to the window.
        // An answer under five minutes old is not asked for again by either.
        ApplicationManager.getApplication().messageBus.connect(this).apply {
            subscribe(
                ObserveListener.TOPIC,
                ObserveListener { sessionChanged ->
                    if (sessionChanged) {
                        triedByName.set(false)
                    }
                    reset(keepAnswers = !sessionChanged)
                },
            )
            subscribe(
                ApplicationActivationListener.TOPIC,
                object : ApplicationActivationListener {
                    override fun applicationActivated(ideFrame: IdeFrame) = redraw()
                },
            )
            subscribe(
                VirtualFileManager.VFS_CHANGES,
                object : BulkFileListener {
                    override fun after(events: List<VFileEvent>) {
                        val stale = facts.forgetAfter(events)
                        val open = FileEditorManager.getInstance(project).openFiles
                        if (stale || events.any { event -> event.file?.let { it in open } == true }) {
                            redraw()
                        }
                    }
                },
            )
        }
        project.messageBus.connect(this).apply {
            subscribe(
                FileEditorManagerListener.FILE_EDITOR_MANAGER,
                object : FileEditorManagerListener {
                    override fun selectionChanged(event: FileEditorManagerEvent) = redraw()

                    override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                        saved.remove(file)
                    }
                },
            )
            subscribe(
                DumbService.DUMB_MODE,
                object : DumbService.DumbModeListener {
                    override fun exitDumbMode() = redraw()
                },
            )
        }
    }

    override fun dispose() = Unit

    // ---- What is shown ----

    /**
     * The file's methods with the numbers known for them, or null when it
     * shows none. Answers at once with what is at hand and asks for the rest
     * behind it; the lines are drawn again when that arrives. Needs a read
     * action and the indexes.
     */
    fun fileState(file: PsiFile): FileState? {
        if (!settings.enabled || Session.get().token == null || !isApplicationCode(file.virtualFile)) {
            return null
        }
        val selection = selection
        if (selection == null) {
            chooseByName()
            return null
        }
        val targets = targets(file)
        val request = describeRequest(selection.scope(settings.range), savedTargets(file, targets)) ?: return null
        // A file in a tab behind another is asked about when it is looked at.
        if (cache.isDue(request) && file.virtualFile in FileEditorManager.getInstance(project).selectedFiles) {
            scope.launch(Dispatchers.IO) { ask(request) }
        }
        val answer = cache.peek<InsightsAnswer>(request) ?: return null
        return FileState(answer, matchInsights(targets, answer))
    }

    /** The exact body sent for a file, or null when nothing is. Needs a read action and the indexes. */
    fun requestFor(file: PsiFile): InsightsRequest? {
        val scope = selection?.scope(settings.range) ?: Scope("(none chosen yet)", null, settings.range)
        val targets = if (isApplicationCode(file.virtualFile)) savedTargets(file, targets(file)) else emptyList()
        return describeRequest(scope, targets)
    }

    fun isApplicationCode(file: VirtualFile?): Boolean =
        file != null &&
            file.extension in TYPESCRIPT &&
            !NOT_APPLICATION_CODE.containsMatchIn(file.path) &&
            facts.isNest(file)

    /** Nest code in a project opened in safe mode: the IDE counts all its files as excluded. */
    fun isHeldBack(file: VirtualFile): Boolean =
        file.extension in TYPESCRIPT &&
            !isTrusted() &&
            facts.isNest(file, evenExcluded = true)

    private fun targets(file: PsiFile): List<Target> {
        val classes = CachedValuesManager.getCachedValue(file) {
            CachedValueProvider.Result.create(readClasses(file), file)
        }
        return targetsOf(classes, facts.routingSetup(file.virtualFile), ObserveProjectSettings.get(project).routePrefix)
    }

    /**
     * What to ask about: the file as last saved. A name being typed is not a
     * name to send, so until the next save the lines follow the code with the
     * numbers of the names it had.
     */
    private fun savedTargets(file: PsiFile, targets: List<Target>): List<Target> {
        val virtualFile = file.virtualFile
        val document = FileDocumentManager.getInstance().getCachedDocument(virtualFile)
        val isSaved = document == null ||
            !FileDocumentManager.getInstance().isDocumentUnsaved(document) &&
            PsiDocumentManager.getInstance(project).isCommitted(document)
        if (isSaved) {
            saved[virtualFile] = targets
        }
        return saved[virtualFile].orEmpty()
    }

    /**
     * The numbers for the method whose name is at `offset`, as HTML. Waits a
     * moment for its second half, and gives way to typing meanwhile.
     */
    fun hover(file: PsiFile, offset: Int): String? {
        val selection = selection ?: return null
        val state = fileState(file) ?: return null
        val insight = state.insights.find { offset in it.target.method.nameStart..it.target.method.nameEnd } ?: return null
        val details = within(HOVER_WAIT_MS) { details(insight, selection.scope(settings.range)) }
        val blocks = hoverBlocks(
            insight, state.answer, settings.range, selection.applicationName, details, notes(insight), Instant.now(),
        )
        return renderHover(blocks) { pageUrl(selection, it) }
    }

    /** What to know about a method's numbers that the numbers do not say. */
    private fun notes(insight: MethodInsight): List<String> = buildList {
        val source = insight.target.source
        if (source.hasPrivateNames) {
            add("This class has #private members, so calls it makes to its own methods are not counted.")
        }
        val files = JSClassIndex.getElements(source.name, project, GlobalSearchScope.projectScope(project))
            .filterIsInstance<TypeScriptClass>()
            .mapNotNull { it.containingFile?.virtualFile }
            .filterNot { NOT_APPLICATION_CODE.containsMatchIn(it.path) }
            .distinct()
        if (files.size > 1) {
            add("${files.size} classes here are named ${source.name}. Within one application their numbers are added together.")
        }
    }

    private fun pageUrl(selection: Selection, page: String): String {
        val root = settings.dashboardUrl?.ifEmpty { null } ?: DEFAULT_DASHBOARD_URL
        return "$root/dashboard/projects/${encode(selection.publicId)}" + if (page.isEmpty()) "" else "/$page"
    }

    fun open(page: String = "") {
        selection?.let { BrowserUtil.browse(pageUrl(it, page)) }
    }

    // ---- Asking ----

    private fun ask(request: InsightsRequest) {
        val session = Session.get()
        val token = session.token
        val api = session.api ?: return
        try {
            cache.get(request) {
                LOG.debug("Asking about ${request.classes.size} classes and ${request.paths.size} route paths")
                api.insights(request)
            }
            failure = null
        } catch (error: ApiFailure) {
            failed(error, token)
        }
        redraw()
    }

    private fun details(insight: MethodInsight, scope: Scope): DetailsAnswer? {
        val session = Session.get()
        val token = session.token
        val api = session.api ?: return null
        val request = detailsRequest(scope, insight)
        return try {
            cache.get(request) { api.methodDetails(request) }
        } catch (error: ApiFailure) {
            failed(error, token)
            redraw()
            null
        }
    }

    /** Quiet: the status bar says what is wrong, and nothing pops up. */
    private fun failed(error: ApiFailure, token: String?) {
        LOG.info("${error.kind}: ${error.message}")
        // Unless someone has signed in again since the question was asked.
        if (error.kind == FailureKind.SIGNED_OUT && Session.get().token == token) {
            Session.get().signOut()
        }
        failure = error
    }

    /** Asks for everything again; with `keepAnswers`, only for what is not at hand. */
    fun reset(keepAnswers: Boolean = false) {
        if (!keepAnswers) {
            cache.clear()
        }
        failure = null
        redraw()
    }

    /** Draws the lines and the status bar again from what is known now. */
    fun redraw() {
        ApplicationManager.getApplication().invokeLater(
            {
                project.service<CodeVisionHost>()
                    .invalidateProvider(CodeVisionHost.LensInvalidateSignal(null, listOf(ObserveCodeVision.ID)))
                project.messageBus.syncPublisher(CHANGED).run()
            },
            ModalityState.any(),
            project.disposed,
        )
    }

    // ---- Choosing ----

    fun signIn() = SignInTask(project).queue()

    /**
     * Quietly, when a name settles it: once, and only when code of a Nest
     * application is being looked at. A project without any asks nothing.
     */
    private fun chooseByName() {
        if (triedByName.compareAndSet(false, true)) {
            scope.launch { setUp(ask = false) }
        }
    }

    /** Right after signing in: by name, or by asking once. */
    fun chooseAfterSignIn() {
        scope.launch { setUp(ask = true) }
    }

    /** One at a time: signing in can set off both of the above. */
    private suspend fun setUp(ask: Boolean) = settingUp.withLock {
        if (!ask && selection != null) {
            return@withLock
        }
        val answer = projects() ?: return@withLock
        if (answer.projects.any { it.id == selection?.projectId }) {
            return@withLock
        }
        val guess = guessApplication(answer.projects, smartReadAction(project) { facts.applicationHints() })
        if (guess != null) {
            select(guess.project, guess.application)
            notifyChosen(project, guess)
        } else if (ask) {
            withContext(Dispatchers.Main) { pickApplication(project, answer, ::select) }
        }
    }

    fun chooseApplication() {
        if (Session.get().token == null) {
            return signIn()
        }
        scope.launch {
            val answer = projects()
            withContext(Dispatchers.Main) {
                if (answer == null) {
                    failure?.let { notifyError(project, it.message) }
                } else {
                    pickApplication(project, answer, ::select)
                }
            }
        }
    }

    private suspend fun projects(): ProjectsAnswer? = withContext(Dispatchers.IO) {
        val token = Session.get().token
        try {
            Session.get().api?.projects()?.also { settings.dashboardUrl = it.dashboardUrl }
        } catch (error: ApiFailure) {
            failed(error, token)
            redraw()
            null
        }
    }

    private fun select(chosen: ProjectEntry, application: ApplicationEntry?) {
        store.selection = Selection(
            chosen.id,
            chosen.publicId,
            chosen.name,
            application?.id,
            application?.shownName ?: chosen.name,
        )
        reset()
    }

    companion object {
        @Topic.ProjectLevel
        val CHANGED: Topic<Runnable> = Topic(Runnable::class.java, Topic.BroadcastDirection.NONE)

        fun get(project: Project): ObserveProject = project.service()
    }
}

/** The value, or null when it takes longer than someone waits for it. */
private fun <T> within(ms: Long, compute: () -> T?): T? {
    val future: Future<T?> = ApplicationManager.getApplication().executeOnPooledThread(Callable { compute() })
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
    while (System.nanoTime() < deadline) {
        ProgressManager.checkCanceled()
        try {
            return future.get(20, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // Not yet.
        } catch (error: ExecutionException) {
            LOG.warn(error)
            return null
        }
    }
    return null
}
