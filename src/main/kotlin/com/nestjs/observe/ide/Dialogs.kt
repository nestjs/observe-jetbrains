package com.nestjs.observe.ide

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.WindowManager
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.nestjs.observe.core.ApplicationEntry
import com.nestjs.observe.core.Choice
import com.nestjs.observe.core.ProjectEntry
import com.nestjs.observe.core.ProjectsAnswer
import com.nestjs.observe.core.SignInFailure
import com.nestjs.observe.core.escapeHtml
import javax.swing.JList

private fun notification(text: String, type: NotificationType): Notification =
    NotificationGroupManager.getInstance().getNotificationGroup("NestJS Observe")
        .createNotification("NestJS Observe", escapeHtml(text), type)

fun notifyError(project: Project, text: String) = notification(text, NotificationType.ERROR).notify(project)

fun notifyChosen(project: Project, choice: Choice) =
    notification(
        "Showing production numbers of ${choice.application.shownName} in ${choice.project.name}.",
        NotificationType.INFORMATION,
    ).addAction(
        NotificationAction.createSimpleExpiring("Change") { ObserveProject.get(project).chooseApplication() },
    ).notify(project)

/** Waits for the browser in the background, where it can be cancelled. */
class SignInTask(project: Project) :
    Task.Backgroundable(project, "Finish signing in to NestJS Observe in your browser", true) {
    private var signedIn = false

    override fun run(indicator: ProgressIndicator) {
        indicator.isIndeterminate = true
        signedIn = signIn(indicator)
    }

    override fun onSuccess() {
        if (signedIn) {
            // The browser has the screen; its page says to come back here.
            WindowManager.getInstance().getFrame(project)?.toFront()
            ObserveProject.get(project).chooseAfterSignIn()
        }
    }

    override fun onThrowable(error: Throwable) {
        if (error is SignInFailure) {
            notifyError(project, error.message)
        } else {
            super.onThrowable(error)
        }
    }
}

/** One row of a list to pick from. */
private class Row<T>(val text: String, val hint: String?, val value: T) {
    override fun toString() = text
}

private fun <T> pick(project: Project, title: String, rows: List<Row<T>>, onPick: (T) -> Unit) {
    JBPopupFactory.getInstance().createPopupChooserBuilder(rows)
        .setTitle(title)
        .setRenderer(
            object : ColoredListCellRenderer<Row<T>>() {
                override fun customizeCellRenderer(
                    list: JList<out Row<T>>, row: Row<T>, index: Int, selected: Boolean, hasFocus: Boolean,
                ) {
                    append(row.text)
                    row.hint?.let { append("  $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                }
            },
        )
        .setNamerForFiltering { it.text }
        .setItemChosenCallback { onPick(it.value) }
        .createPopup()
        .showCenteredInCurrentWindow(project)
}

/** Asks for the project and then the application; null is all of them together. */
fun pickApplication(project: Project, answer: ProjectsAnswer, onPick: (ProjectEntry, ApplicationEntry?) -> Unit) {
    fun pickIn(entry: ProjectEntry) = pick(
        project,
        "Application in ${entry.name}",
        entry.applications.map<ApplicationEntry, Row<ApplicationEntry?>> { application ->
            Row(application.shownName, application.name.takeIf { it != application.shownName }, application)
        } + Row("All applications", "numbers added together", null),
    ) { onPick(entry, it) }

    when (answer.projects.size) {
        0 -> notification(
            if (answer.notIncluded > 0) {
                "The editor plugin is part of the paid plans, and none of your projects is on one."
            } else {
                "You have no projects in NestJS Observe yet."
            },
            NotificationType.INFORMATION,
        ).notify(project)
        1 -> pickIn(answer.projects.single())
        else -> pick(project, "NestJS Observe Project", answer.projects.map { Row(it.name, null, it) }, ::pickIn)
    }
}
