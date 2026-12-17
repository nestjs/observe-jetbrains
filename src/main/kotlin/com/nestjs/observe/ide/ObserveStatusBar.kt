package com.nestjs.observe.ide

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListPopup
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.openapi.wm.impl.status.EditorBasedStatusBarPopup
import com.intellij.psi.PsiManager
import com.intellij.util.messages.MessageBusConnection
import com.nestjs.observe.core.FailureKind
import com.nestjs.observe.core.coverageLabel

private const val WIDGET_ID = "NestJSObserve"
const val ACTIONS_ID = "NestJSObserve.Actions"

class ObserveStatusBarFactory : StatusBarWidgetFactory {
    override fun getId() = WIDGET_ID
    override fun getDisplayName() = "NestJS Observe"
    override fun createWidget(project: Project): StatusBarWidget = ObserveStatusBar(project)
}

/** Says what is shown, or why nothing is. Only for a file of a Nest application. */
class ObserveStatusBar(project: Project) : EditorBasedStatusBarPopup(project, false) {
    override fun ID() = WIDGET_ID

    override fun createInstance(project: Project): StatusBarWidget = ObserveStatusBar(project)

    override fun registerCustomListeners(connection: MessageBusConnection) {
        connection.subscribe(ObserveProject.CHANGED, Runnable { update() })
    }

    override fun getWidgetState(file: VirtualFile?): WidgetState {
        val (text, tooltip) = describe(file) ?: return WidgetState.HIDDEN
        return WidgetState(tooltip, text, true)
    }

    /** The text and its tooltip, or null where the item does not belong. */
    internal fun describe(file: VirtualFile?): Pair<String, String>? {
        val observe = ObserveProject.get(project)
        if (file == null || DumbService.isDumb(project)) {
            return null
        }
        if (observe.isHeldBack(file)) {
            return "Observe: project not trusted" to "The IDE keeps plugins out of a project's files until you trust the project"
        }
        if (!Session.get().isKnown || !observe.isApplicationCode(file)) {
            return null
        }
        return statusOf(observe, file)
    }

    private fun statusOf(observe: ObserveProject, file: VirtualFile): Pair<String, String> {
        val settings = ObserveSettings.get()
        val selection = observe.selection
        val failure = observe.failure
        val usual = "Production numbers above your methods"
        return when {
            !settings.enabled -> "Observe: off" to usual
            Session.get().token == null -> "Observe: sign in" to (failure?.message ?: usual)
            selection == null -> "Observe: choose application" to (failure?.message ?: usual)
            failure != null -> "Observe · ${selection.applicationName} · ${labelOf(failure.kind)}" to failure.message
            else -> {
                val coverage = PsiManager.getInstance(project).findFile(file)
                    ?.let(observe::fileState)?.let { coverageLabel(it.answer) }
                listOfNotNull("Observe", selection.applicationName, settings.range.label, coverage).joinToString(" · ") to
                    "${selection.projectName}: ${selection.applicationName}, last ${settings.range.label}"
            }
        }
    }

    private fun labelOf(kind: FailureKind) = when (kind) {
        FailureKind.UNREACHABLE -> "offline"
        FailureKind.NOT_INCLUDED -> "not in plan"
        FailureKind.NO_ACCESS -> "no access"
        FailureKind.SIGNED_OUT -> "signed out"
    }

    override fun createPopup(context: DataContext): ListPopup? {
        val group = ActionManager.getInstance().getAction(ACTIONS_ID) as? ActionGroup ?: return null
        val title = ObserveProject.get(project).failure?.message ?: "NestJS Observe"
        return JBPopupFactory.getInstance()
            .createActionGroupPopup(title, group, context, JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false)
    }
}
