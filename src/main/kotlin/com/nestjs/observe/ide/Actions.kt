package com.nestjs.observe.ide

import com.google.gson.GsonBuilder
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.nestjs.observe.core.InsightsRequest
import com.nestjs.observe.core.TimeRange
import java.util.concurrent.Callable

/** Shown where `isOffered`, and run with the project it was called in. */
abstract class ObserveAction : DumbAwareAction() {
    protected open fun isOffered(project: Project): Boolean = true
    protected abstract fun run(project: Project, event: AnActionEvent)

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible = event.project?.let(::isOffered) == true
    }

    override fun actionPerformed(event: AnActionEvent) {
        event.project?.let { run(it, event) }
    }

    protected val isSignedIn get() = Session.get().token != null
}

class SignInAction : ObserveAction() {
    override fun isOffered(project: Project) = !isSignedIn
    override fun run(project: Project, event: AnActionEvent) = ObserveProject.get(project).signIn()
}

class SignOutAction : ObserveAction() {
    override fun isOffered(project: Project) = isSignedIn
    override fun run(project: Project, event: AnActionEvent) = Session.get().signOut()
}

class ChooseApplicationAction : ObserveAction() {
    override fun isOffered(project: Project) = isSignedIn
    override fun run(project: Project, event: AnActionEvent) = ObserveProject.get(project).chooseApplication()
}

class RefreshAction : ObserveAction() {
    override fun isOffered(project: Project) = isSignedIn
    override fun run(project: Project, event: AnActionEvent) = ObserveProject.get(project).reset()
}

class OpenDashboardAction : ObserveAction() {
    override fun isOffered(project: Project) = isSignedIn && ObserveProject.get(project).selection != null
    override fun run(project: Project, event: AnActionEvent) = ObserveProject.get(project).open()
}

class OpenSettingsAction : ObserveAction() {
    override fun run(project: Project, event: AnActionEvent) =
        ShowSettingsUtil.getInstance().showSettingsDialog(project, ObserveConfigurable::class.java)
}

class ShowNumbersAction : ToggleAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun isDumbAware() = true
    override fun isSelected(event: AnActionEvent) = ObserveSettings.get().enabled

    override fun setSelected(event: AnActionEvent, state: Boolean) {
        ObserveSettings.get().enabled = state
        ObserveListener.publish(sessionChanged = false)
    }
}

/** One of the three time ranges. */
abstract class RangeAction(private val range: TimeRange) : ToggleAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun isDumbAware() = true
    override fun isSelected(event: AnActionEvent) = ObserveSettings.get().range == range

    override fun setSelected(event: AnActionEvent, state: Boolean) {
        if (state) {
            ObserveSettings.get().range = range
            ObserveListener.publish(sessionChanged = false)
        }
    }
}

class LastHourAction : RangeAction(TimeRange.HOUR)
class LastDayAction : RangeAction(TimeRange.DAY)
class LastWeekAction : RangeAction(TimeRange.WEEK)

/** The request body for the file in front, as it goes out. */
class ShowSentAction : ObserveAction() {
    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible =
            event.project != null && event.getData(CommonDataKeys.VIRTUAL_FILE)?.extension in setOf("ts", "mts", "cts")
    }

    override fun run(project: Project, event: AnActionEvent) {
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        ReadAction.nonBlocking(
            Callable { sentPage(PsiManager.getInstance(project).findFile(file)?.let(ObserveProject.get(project)::requestFor)) },
        )
            .inSmartMode(project)
            .expireWith(ObserveProject.get(project))
            .finishOnUiThread(ModalityState.nonModal()) { text ->
                val type = FileTypeManager.getInstance().getFileTypeByFileName("sent.json5")
                val page = LightVirtualFile("Sent to NestJS Observe", type, text)
                page.isWritable = false
                FileEditorManager.getInstance(project).openFile(page, true)
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }
}

internal fun sentPage(request: InsightsRequest?): String =
    if (request == null) {
        "// Nothing is sent for this file."
    } else {
        """
        // Everything NestJS Observe is sent about this file: the names of its
        // classes, and the paths its routes may have. No code, no file names.
        // Hovering a method sends its name, its class and its route as well.

        """.trimIndent() + GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(request)
    }
