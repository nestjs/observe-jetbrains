package com.nestjs.observe.ide

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.nestjs.observe.core.RoutingSetup
import com.nestjs.observe.core.serviceIdsIn
import java.util.concurrent.ConcurrentHashMap

/** Where Nest applications set their prefix and versions, main.ts above all. */
private val SETUP_FILES = listOf("main", "bootstrap", "server", "app.setup", "setup-app").map { "$it.ts" }
private val BUILT = setOf("node_modules", "dist", "build", "coverage")
private val NEST = Regex("\"@nestjs/(core|common)\"")

/**
 * What the plugin reads of the project besides the open file. It reads, and
 * sends none of it but a route prefix and versions. Every call needs a read
 * action, and those that search need the indexes.
 */
class WorkspaceFacts(private val project: Project) {
    private class Setup(val directory: List<String>, val setup: RoutingSetup)

    private val nestDirectories = ConcurrentHashMap<VirtualFile, Boolean>()

    @Volatile
    private var setups: List<Setup>? = null

    /** Whether these changes make what was read stale; if so it is forgotten. */
    fun forgetAfter(events: List<VFileEvent>): Boolean {
        val stale = events.any { event ->
            val path = event.path
            val name = path.substringAfterLast('/')
            (name == "package.json" || name in SETUP_FILES) && "/node_modules/" !in path
        }
        if (stale) {
            nestDirectories.clear()
            setups = null
        }
        return stale
    }

    /** Whether a package.json between the file and the project's root depends on Nest. */
    fun isNest(file: VirtualFile, evenExcluded: Boolean = false): Boolean {
        val root = ProjectFileIndex.getInstance(project).getContentRootForFile(file, !evenExcluded) ?: return false
        var directory = file.parent
        while (directory != null) {
            val depends = nestDirectories.getOrPut(directory) {
                directory.findChild("package.json")?.let { NEST.containsMatchIn(read(it)) } == true
            }
            if (depends) {
                return true
            }
            if (directory == root) {
                return false
            }
            directory = directory.parent
        }
        return false
    }

    /** How the application nearest to this file sets up its routes. */
    fun routingSetup(file: VirtualFile): RoutingSetup {
        val known = setups ?: readSetups().also { setups = it }
        val directory = file.parent?.path.orEmpty().split('/')
        return known.maxByOrNull { candidate ->
            candidate.directory.zip(directory).takeWhile { (a, b) -> a == b }.size
        }?.setup ?: RoutingSetup()
    }

    private fun readSetups(): List<Setup> {
        val psi = PsiManager.getInstance(project)
        return SETUP_FILES.flatMap(::named).sortedBy { it.path }.take(100)
            .groupBy { it.parent }
            .map { (directory, files) ->
                val setup = files.mapNotNull { psi.findFile(it) }.map(::readRoutingSetup)
                    .fold(RoutingSetup()) { known, next ->
                        RoutingSetup(known.globalPrefix ?: next.globalPrefix, known.versioning ?: next.versioning)
                    }
                Setup(directory.path.split('/'), setup)
            }
    }

    /** Names this project's application goes by, strongest first. */
    fun applicationHints(): List<String> {
        val modules = FilenameIndex.getAllFilesByExt(project, "ts", GlobalSearchScope.projectScope(project))
            .filter { it.name.endsWith(".module.ts") || it.name == "main.ts" || "observe" in it.name }
            .filter(::isOwnSource).sortedBy { it.path }.take(200)
        return modules.flatMap { serviceIdsIn(read(it)) } +
            named("package.json").sortedBy { it.path }.take(20).mapNotNull(::packageName) +
            listOfNotNull(project.guessProjectDir()?.name, project.name)
    }

    private fun packageName(file: VirtualFile): String? = runCatching {
        Gson().fromJson(read(file).toString(), JsonObject::class.java)?.get("name")?.asString
    }.getOrNull()

    private fun named(name: String): List<VirtualFile> =
        FilenameIndex.getVirtualFilesByName(name, GlobalSearchScope.projectScope(project)).filter(::isOwnSource)

    private fun isOwnSource(file: VirtualFile): Boolean {
        val root = ProjectFileIndex.getInstance(project).getContentRootForFile(file) ?: return false
        return generateSequence(file.parent) { it.parent }.takeWhile { it != root }.none { it.name in BUILT }
    }

    private fun read(file: VirtualFile): CharSequence =
        if (file.isValid && !file.isDirectory) LoadTextUtil.loadText(file) else ""
}
