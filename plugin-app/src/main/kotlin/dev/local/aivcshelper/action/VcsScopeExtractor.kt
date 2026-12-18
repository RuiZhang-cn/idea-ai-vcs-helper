package dev.local.aivcshelper.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.LangDataKeys
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDataKeys
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

internal object VcsScopeExtractor {

    fun extractScopePaths(event: AnActionEvent): List<String> {
        val project = event.project ?: return emptyList()
        val paths = LinkedHashSet<String>()

        event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.forEach { vf ->
            if (vf.isInLocalFileSystem) {
                paths.add(normalize(vf.path))
            }
        }
        if (paths.isEmpty()) {
            event.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { it.isInLocalFileSystem }?.let {
                paths.add(normalize(it.path))
            }
        }
        if (paths.isEmpty()) {
            val selectedChanges = event.getData(VcsDataKeys.SELECTED_CHANGES) ?: event.getData(VcsDataKeys.CHANGES)
            selectedChanges?.forEach { change ->
                val fp = change.afterRevision?.file ?: change.beforeRevision?.file
                if (fp != null && !fp.isNonLocal) {
                    paths.add(normalize(fp.path))
                }
            }
        }
        if (paths.isEmpty()) {
            val modules = event.getData(LangDataKeys.MODULE_CONTEXT_ARRAY)
                ?: event.getData(PlatformCoreDataKeys.MODULE)?.let { arrayOf(it) }
            modules?.forEach { module ->
                if (!module.isDisposed) {
                    ModuleRootManager.getInstance(module).contentRoots.forEach { root ->
                        if (root.isInLocalFileSystem) {
                            paths.add(normalize(root.path))
                        }
                    }
                }
            }
        }
        if (paths.isEmpty()) {
            runCatching {
                ProjectLevelVcsManager.getInstance(project).allVersionedRoots.forEach { vf ->
                    if (vf.isInLocalFileSystem) {
                        paths.add(normalize(vf.path))
                    }
                }
            }
        }
        if (paths.isEmpty()) {
            project.basePath?.takeIf { it.isNotBlank() }?.let { paths.add(normalize(it)) }
        }
        return paths.toList()
    }

    fun hasVcsContext(project: Project?, event: AnActionEvent): Boolean {
        if (project == null || project.isDisposed) return false

        val vcsManager = runCatching { ProjectLevelVcsManager.getInstance(project) }.getOrNull()
        val selectedFiles = event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)
            ?: event.getData(CommonDataKeys.VIRTUAL_FILE)?.let { arrayOf(it) }

        if (selectedFiles != null && selectedFiles.isNotEmpty()) {
            for (vf in selectedFiles) {
                if (vcsManager != null && runCatching { vcsManager.getVcsRootFor(vf) }.getOrNull() != null) {
                    return true
                }
                if (vf.isInLocalFileSystem && hasLocalVcsMarker(vf.path)) {
                    return true
                }
            }
            return false
        }

        if (vcsManager != null) {
            if (runCatching { vcsManager.hasAnyMappings() }.getOrDefault(false)) return true
            if (runCatching { vcsManager.allVersionedRoots.isNotEmpty() }.getOrDefault(false)) return true
        }

        val scopePaths = extractScopePaths(event)
        return scopePaths.any { hasLocalVcsMarker(it) }
    }

    private fun hasLocalVcsMarker(pathStr: String): Boolean {
        var current: Path? = runCatching {
            val p = Paths.get(pathStr.trim()).toAbsolutePath().normalize()
            if (Files.isRegularFile(p)) p.parent else p
        }.getOrNull()

        var depth = 0
        while (current != null && depth < 12) {
            if (Files.exists(current.resolve(".git")) || Files.isDirectory(current.resolve(".svn"))) {
                return true
            }
            current = current.parent
            depth++
        }
        return false
    }

    private fun normalize(path: String): String =
        path.trim().replace('\\', '/')
}
