package com.nestjs.observe.ide

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.nestjs.observe.core.Scope
import com.nestjs.observe.core.TimeRange

const val DEFAULT_API_URL = "https://observe-api.nestjs.com"

/**
 * Kept for the whole IDE, and never in a project's files: a repository must
 * not be able to say where the token is sent or which site a click opens.
 */
@Service(Service.Level.APP)
@State(name = "NestJSObserve", storages = [Storage("nestjs-observe.xml")])
class ObserveSettings : SimplePersistentStateComponent<ObserveSettings.Values>(Values()) {
    class Values : BaseState() {
        var enabled by property(true)
        var range by enum(TimeRange.DAY)
        var apiUrl by string(DEFAULT_API_URL)

        /** Where the dashboard is, as the API last said. */
        var dashboardUrl by string()
    }

    var enabled by state::enabled
    var range by state::range
    var apiUrl: String
        get() = state.apiUrl.orEmpty().trim().trimEnd('/').ifEmpty { DEFAULT_API_URL }
        set(value) {
            state.apiUrl = value
        }
    var dashboardUrl by state::dashboardUrl

    companion object {
        fun get(): ObserveSettings = service()
    }
}

/** What a team may share: in the project's own `.idea` folder. */
@Service(Service.Level.PROJECT)
@State(name = "NestJSObserveProject", storages = [Storage("nestjs-observe.xml")])
class ObserveProjectSettings : SimplePersistentStateComponent<ObserveProjectSettings.Values>(Values()) {
    class Values : BaseState() {
        var routePrefix by string()
    }

    var routePrefix: String
        get() = state.routePrefix.orEmpty()
        set(value) {
            state.routePrefix = value.trim()
        }

    companion object {
        fun get(project: Project): ObserveProjectSettings = project.service()
    }
}

/** The project and application picked for an open project. */
data class Selection(
    val projectId: String,
    val publicId: String,
    val projectName: String,
    /** Null for every application of the project together. */
    val applicationId: String?,
    val applicationName: String,
) {
    fun scope(range: TimeRange) = Scope(projectId, applicationId, range)
}

/** Kept in the workspace file, which is one person's own. */
@Service(Service.Level.PROJECT)
@State(name = "NestJSObserveSelection", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class SelectionStore : SimplePersistentStateComponent<SelectionStore.Values>(Values()) {
    class Values : BaseState() {
        var projectId by string()
        var publicId by string()
        var projectName by string()
        var applicationId by string()
        var applicationName by string()
    }

    var selection: Selection?
        get() = with(state) {
            Selection(
                projectId ?: return null,
                publicId ?: return null,
                projectName.orEmpty(),
                applicationId,
                applicationName.orEmpty(),
            )
        }
        set(value) {
            with(state) {
                projectId = value?.projectId
                publicId = value?.publicId
                projectName = value?.projectName
                applicationId = value?.applicationId
                applicationName = value?.applicationName
            }
        }
}
