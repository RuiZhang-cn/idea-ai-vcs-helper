package dev.local.aivcshelper.idea

import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.vcsUtil.VcsUtil
import dev.local.aivcshelper.model.ThreeWayContent
import dev.local.aivcshelper.model.VcsEnvironmentInfo
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.spi.IdeaVcsBridge
import git4idea.GitVcs
import git4idea.config.GitExecutableManager
import git4idea.repo.GitRemote
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Optional Git4Idea bridge registered via `META-INF/plugin-git.xml`.
 * Isolates all `git4idea.*` imports so the plugin still loads if Git4Idea is disabled.
 */
class GitIdeaVcsBridge : IdeaVcsBridge {

    override val supportedVcsType: VcsType = VcsType.GIT

    override fun isActivelyMapped(projectBasePath: String, targetPath: String): Boolean {
        val project = IdeaProjectSupport.findOpenProjectForPath(projectBasePath, targetPath) ?: return false
        val targetFile = runCatching { Paths.get(targetPath.trim()).toAbsolutePath().normalize().toFile() }.getOrNull()
            ?: return false
        val filePath = VcsUtil.getFilePath(targetFile, targetFile.isDirectory)
        val mappedVcs = runCatching { ProjectLevelVcsManager.getInstance(project).getVcsFor(filePath) }.getOrNull()
            ?: return false
        return mappedVcs is GitVcs || mappedVcs.name.equals("Git", ignoreCase = true)
    }

    override fun detectEnvironment(projectBasePath: String, targetPath: String): VcsEnvironmentInfo? {
        val project = IdeaProjectSupport.findOpenProjectForPath(projectBasePath, targetPath) ?: return null
        val execManager = runCatching { GitExecutableManager.getInstance() }.getOrNull()
        val clientPath = runCatching { execManager?.getPathToGit(project)?.trim().orEmpty() }.getOrDefault("")
        val gitVersion = runCatching { execManager?.tryGetVersion(project) }.getOrNull()
        val clientVersion = if (gitVersion != null && !gitVersion.isNull) {
            gitVersion.presentation.orEmpty()
        } else {
            ""
        }

        val repo = findGitRepository(project, projectBasePath, targetPath)
        if (repo == null && clientPath.isBlank()) {
            return null
        }

        val rootPath = repo?.root?.path?.let { IdeaProjectSupport.normalizePath(it) }
            ?: IdeaProjectSupport.normalizePath(projectBasePath)
        val remoteUrl = repo?.let { resolvePrimaryRemoteUrl(it) }.orEmpty()
        val branchOrRevision = repo?.let { resolveBranchOrRevision(it) }.orEmpty()
        val clientAvailable = if (gitVersion != null && !gitVersion.isNull) {
            gitVersion.isSupported
        } else {
            clientPath.isNotBlank()
        }

        return VcsEnvironmentInfo(
            vcsType = VcsType.GIT,
            rootPath = rootPath,
            repositoryUrl = remoteUrl,
            branchOrRevision = branchOrRevision,
            clientPath = clientPath,
            clientVersion = clientVersion,
            clientAvailable = clientAvailable,
            errorMessage = if (clientAvailable) null else "Git 客户端未配置或版本不受支持"
        )
    }

    override fun loadThreeWayContent(projectBasePath: String, conflictAbsolutePath: String): ThreeWayContent? {
        val project = IdeaProjectSupport.findOpenProjectForPath(projectBasePath, conflictAbsolutePath) ?: return null
        val nioPath = runCatching { Paths.get(conflictAbsolutePath.trim()).toAbsolutePath().normalize() }.getOrNull()
            ?: return null
        val vFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(nioPath) ?: return null
        val mergeProvider = runCatching { GitVcs.getInstance(project).mergeProvider }.getOrNull() ?: return null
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
        val mergeProvider = runCatching { GitVcs.getInstance(project).mergeProvider }.getOrNull() ?: return false

        return runCatching {
            mergeProvider.conflictResolvedForFile(vFile)
            VcsDirtyScopeManager.getInstance(project).fileDirty(vFile)
            true
        }.getOrDefault(false)
    }

    private fun findGitRepository(
        project: com.intellij.openapi.project.Project,
        projectBasePath: String,
        targetPath: String
    ): GitRepository? {
        val repoManager = runCatching { GitRepositoryManager.getInstance(project) }.getOrNull() ?: return null
        val candidateNio = runCatching { Paths.get(targetPath.trim()).toAbsolutePath().normalize() }.getOrNull()
        if (candidateNio != null) {
            LocalFileSystem.getInstance().findFileByNioFile(candidateNio)?.let { vf ->
                repoManager.getRepositoryForFileQuick(vf)?.let { return it }
            }
            val filePath = VcsUtil.getFilePath(File(candidateNio.toString()), Files.isDirectory(candidateNio))
            repoManager.getRepositoryForFileQuick(filePath)?.let { return it }
        }

        val normTarget = IdeaProjectSupport.normalizePath(targetPath)
        val normBase = IdeaProjectSupport.normalizePath(projectBasePath)
        return repoManager.repositories
            .mapNotNull { repo ->
                val repoRoot = IdeaProjectSupport.normalizePath(repo.root.path)
                val matchesTarget = normTarget == repoRoot || normTarget.startsWith("$repoRoot/")
                val matchesBase = normBase == repoRoot || normBase.startsWith("$repoRoot/")
                if (matchesTarget || matchesBase) repoRoot.length to repo else null
            }
            .maxByOrNull { it.first }
            ?.second
    }

    private fun resolvePrimaryRemoteUrl(repo: GitRepository): String {
        val origin = repo.remotes.firstOrNull { it.name == GitRemote.ORIGIN }
        return origin?.firstUrl?.trim().orEmpty()
            .ifBlank { repo.remotes.firstNotNullOfOrNull { it.firstUrl?.trim()?.takeIf { url -> url.isNotEmpty() } }.orEmpty() }
    }

    private fun resolveBranchOrRevision(repo: GitRepository): String {
        val branch = repo.currentBranchName?.trim().orEmpty()
        if (branch.isNotEmpty()) {
            return branch
        }
        val rev = repo.currentRevision?.trim().orEmpty()
        if (rev.isNotEmpty()) {
            return "HEAD detached at ${rev.take(8)}"
        }
        return if (repo.isFresh) "unborn" else ""
    }
}
