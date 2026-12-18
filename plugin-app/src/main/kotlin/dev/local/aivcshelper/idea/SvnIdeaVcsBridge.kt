package dev.local.aivcshelper.idea

import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.vcsUtil.VcsUtil
import dev.local.aivcshelper.model.ThreeWayContent
import dev.local.aivcshelper.model.VcsEnvironmentInfo
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.spi.IdeaVcsBridge
import org.jetbrains.idea.svn.SvnApplicationSettings
import org.jetbrains.idea.svn.SvnVcs
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Optional Subversion bridge registered via `META-INF/plugin-svn.xml`.
 * Isolates all `org.jetbrains.idea.svn.*` imports so the plugin still loads if Subversion is disabled.
 */
class SvnIdeaVcsBridge : IdeaVcsBridge {

    override val supportedVcsType: VcsType = VcsType.SVN

    override fun isActivelyMapped(projectBasePath: String, targetPath: String): Boolean {
        val project = IdeaProjectSupport.findOpenProjectForPath(projectBasePath, targetPath) ?: return false
        val targetFile = runCatching { Paths.get(targetPath.trim()).toAbsolutePath().normalize().toFile() }.getOrNull()
            ?: return false
        val filePath = VcsUtil.getFilePath(targetFile, targetFile.isDirectory)
        val mappedVcs = runCatching { ProjectLevelVcsManager.getInstance(project).getVcsFor(filePath) }.getOrNull()
            ?: return false
        return mappedVcs is SvnVcs ||
            mappedVcs.name.equals("svn", ignoreCase = true) ||
            mappedVcs.name.equals("Subversion", ignoreCase = true)
    }

    override fun detectEnvironment(projectBasePath: String, targetPath: String): VcsEnvironmentInfo? {
        val project = IdeaProjectSupport.findOpenProjectForPath(projectBasePath, targetPath) ?: return null
        val clientPath = runCatching {
            SvnApplicationSettings.getInstance().commandLinePath?.trim().orEmpty()
        }.getOrDefault("")

        val svnVcs = runCatching { SvnVcs.getInstance(project) }.getOrNull()
        val targetFile = File(targetPath.trim())
        val baseFile = File(projectBasePath.trim())
        val info = runCatching {
            svnVcs?.getInfo(targetFile) ?: svnVcs?.getInfo(baseFile)
        }.getOrNull()
        val wcRootInfo = runCatching {
            val filePath = VcsUtil.getFilePath(targetFile, targetFile.isDirectory)
            svnVcs?.svnFileUrlMapping?.getWcRootForFilePath(filePath)
        }.getOrNull()

        if (info == null && wcRootInfo == null && clientPath.isBlank()) {
            return null
        }

        val rootPath = wcRootInfo?.virtualFile?.path?.let { IdeaProjectSupport.normalizePath(it) }
            ?: wcRootInfo?.path?.let { IdeaProjectSupport.normalizePath(it) }
            ?: info?.file?.absolutePath?.let { IdeaProjectSupport.normalizePath(it) }
            ?: IdeaProjectSupport.normalizePath(projectBasePath)

        val repositoryUrl = info?.url?.toDecodedString()?.trim().orEmpty()
            .ifBlank { info?.repositoryRootUrl?.toDecodedString()?.trim().orEmpty() }
            .ifBlank { wcRootInfo?.url?.toDecodedString()?.trim().orEmpty() }
            .ifBlank { wcRootInfo?.repositoryUrl?.toDecodedString()?.trim().orEmpty() }

        val revision = info?.revision
        val branchOrRevision = if (revision != null && revision.isValid && revision.number >= 0L) {
            "r${revision.number}"
        } else {
            ""
        }

        val clientAvailable = info != null || wcRootInfo != null || clientPath.isNotBlank()

        return VcsEnvironmentInfo(
            vcsType = VcsType.SVN,
            rootPath = rootPath,
            repositoryUrl = repositoryUrl,
            branchOrRevision = branchOrRevision,
            clientPath = clientPath,
            clientVersion = "",
            clientAvailable = clientAvailable,
            errorMessage = null
        )
    }

    override fun loadThreeWayContent(projectBasePath: String, conflictAbsolutePath: String): ThreeWayContent? {
        val project = IdeaProjectSupport.findOpenProjectForPath(projectBasePath, conflictAbsolutePath) ?: return null
        val nioPath = runCatching { Paths.get(conflictAbsolutePath.trim()).toAbsolutePath().normalize() }.getOrNull()
            ?: return null
        val vFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(nioPath) ?: return null
        val mergeProvider = runCatching { SvnVcs.getInstance(project).mergeProvider }.getOrNull() ?: return null
        if (runCatching { mergeProvider.isBinary(vFile) }.getOrDefault(false)) {
            return null
        }

        val mergeData = runCatching { mergeProvider.loadRevisions(vFile) }.getOrNull() ?: return null
        val charset = vFile.charset ?: StandardCharsets.UTF_8
        val working = if (Files.isRegularFile(nioPath)) {
            runCatching { Files.readString(nioPath, charset) }.getOrNull()
        } else {
            null
        }

        return ThreeWayContent(
            relativePath = conflictAbsolutePath.replace('\\', '/'),
            baseContent = mergeData.ORIGINAL?.let { String(it, charset) },
            oursContent = mergeData.CURRENT?.let { String(it, charset) },
            theirsContent = mergeData.LAST?.let { String(it, charset) },
            workingContent = working,
            charsetName = charset.name()
        )
    }

    override fun markResolved(projectBasePath: String, resolvedAbsolutePath: String): Boolean {
        val project = IdeaProjectSupport.findOpenProjectForPath(projectBasePath, resolvedAbsolutePath) ?: return false
        val nioPath = runCatching { Paths.get(resolvedAbsolutePath.trim()).toAbsolutePath().normalize() }.getOrNull()
            ?: return false
        val vFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(nioPath) ?: return false
        val mergeProvider = runCatching { SvnVcs.getInstance(project).mergeProvider }.getOrNull() ?: return false

        return runCatching {
            mergeProvider.conflictResolvedForFile(vFile)
            VcsDirtyScopeManager.getInstance(project).fileDirty(vFile)
            true
        }.getOrDefault(false)
    }
}
