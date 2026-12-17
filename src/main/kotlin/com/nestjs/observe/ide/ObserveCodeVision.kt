package com.nestjs.observe.ide

import com.intellij.codeInsight.codeVision.CodeVisionAnchorKind
import com.intellij.codeInsight.codeVision.CodeVisionProvider
import com.intellij.codeInsight.codeVision.CodeVisionRelativeOrdering
import com.intellij.codeInsight.codeVision.CodeVisionState
import com.intellij.codeInsight.codeVision.settings.CodeVisionGroupSettingProvider
import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.codeInsight.hints.InlayHintsUtils
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.nestjs.observe.core.lensText
import com.nestjs.observe.core.pageOf

/** The line above each method with data. */
class ObserveCodeVision : CodeVisionProvider<Unit> {
    override val id get() = ID
    override val name get() = "NestJS Observe"
    override val defaultAnchor get() = CodeVisionAnchorKind.Top
    override val relativeOrderings: List<CodeVisionRelativeOrdering>
        get() = listOf(CodeVisionRelativeOrdering.CodeVisionRelativeOrderingFirst)

    override fun precomputeOnUiThread(editor: Editor) = Unit

    override fun computeCodeVision(editor: Editor, uiData: Unit): CodeVisionState {
        val project = editor.project ?: return CodeVisionState.READY_EMPTY
        return InlayHintsUtils.computeCodeVisionUnderReadAction {
            val documents = PsiDocumentManager.getInstance(project)
            if (DumbService.isDumb(project) || !documents.isCommitted(editor.document)) {
                // The lines that are there stay until this is asked again.
                return@computeCodeVisionUnderReadAction CodeVisionState.NotReady
            }
            val observe = ObserveProject.get(project)
            val file = documents.getPsiFile(editor.document)?.let(observe::fileState)
                ?: return@computeCodeVisionUnderReadAction CodeVisionState.READY_EMPTY
            val range = ObserveSettings.get().range
            CodeVisionState.Ready(
                file.insights.map { insight ->
                    val method = insight.target.method
                    val text = lensText(insight, file.answer, range)
                    val page = pageOf(insight)
                    TextRange(method.start, method.nameEnd) to ClickableTextCodeVisionEntry(
                        text,
                        ID,
                        { _, _ -> observe.open(page) },
                        longPresentation = text,
                        tooltip = "Open in NestJS Observe",
                    )
                },
            )
        }
    }

    companion object {
        const val ID = "nestjs.observe"
    }
}

/** Its entry under Settings | Editor | Inlay Hints | Code vision. */
class ObserveCodeVisionSettings : CodeVisionGroupSettingProvider {
    override val groupId get() = ObserveCodeVision.ID
    override val groupName get() = "NestJS Observe"
    override val description get() = "Production numbers above the methods of NestJS code"
}
