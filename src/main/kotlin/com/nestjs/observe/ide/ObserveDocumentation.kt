package com.nestjs.observe.ide

import com.intellij.lang.LanguageDocumentation
import com.intellij.lang.documentation.DocumentationProvider
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.openapi.project.DumbService
import com.intellij.psi.PsiElement
import com.intellij.psi.util.startOffset

/**
 * Adds a method's numbers to the documentation the IDE shows for its name.
 * The first provider with an answer is the only one asked, so this one asks
 * the others itself and puts the numbers under what they say.
 */
class ObserveDocumentation : DocumentationProvider {
    override fun generateDoc(element: PsiElement, originalElement: PsiElement?): String? {
        val name = (element as? JSFunction)?.nameIdentifier ?: return null
        // Where the method is declared, not where it is called.
        if (originalElement == null || !name.textRange.contains(originalElement.textRange) ||
            name.containingFile != originalElement.containingFile || DumbService.isDumb(element.project)
        ) {
            return null
        }
        val file = element.containingFile.originalFile
        val numbers = ObserveProject.get(element.project).hover(file, name.startOffset) ?: return null
        val usual = LanguageDocumentation.INSTANCE.allForLanguage(element.language)
            .filter { it !is ObserveDocumentation }
            .firstNotNullOfOrNull { it.generateDoc(element, originalElement) }
        return listOfNotNull(usual, "<div class='content'>$numbers</div>").joinToString("<hr>")
    }
}
