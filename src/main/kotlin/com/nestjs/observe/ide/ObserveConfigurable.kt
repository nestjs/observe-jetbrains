package com.nestjs.observe.ide

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.toNullableProperty
import com.nestjs.observe.core.TimeRange

class ObserveConfigurable(private val project: Project) : BoundConfigurable("NestJS Observe") {
    private val settings = ObserveSettings.get()
    private val projectSettings = ObserveProjectSettings.get(project)

    override fun createPanel(): DialogPanel = panel {
        row {
            checkBox("Show production numbers above methods and in their documentation")
                .bindSelected(settings::enabled)
                .comment("When off, nothing is requested.")
        }
        row("Time range:") {
            comboBox(TimeRange.entries, SimpleListCellRenderer.create("") { "Last ${it.label}" })
                .bindItem(settings::range.toNullableProperty())
        }
        row("Route prefix in this project:") {
            textField()
                .bindText(projectSettings::routePrefix)
                .comment(
                    "A path in front of every route, such as <code>api</code>. Only needed when it is not a plain " +
                        "string in <code>setGlobalPrefix()</code>, or when routes are mounted with <code>RouterModule</code>.",
                )
        }
        collapsibleGroup("Server") {
            row("API address:") {
                textField().columns(COLUMNS_LARGE)
                    .bindText(settings::apiUrl)
                    .comment("Change it only for a self-run or test server. You sign in to each server separately.")
            }
        }
    }

    override fun apply() {
        val server = settings.apiUrl
        super.apply()
        ObserveListener.publish(sessionChanged = settings.apiUrl != server)
        ObserveProject.get(project).reset(keepAnswers = true)
    }
}
