package dev.local.aivcshelper.vcs

import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.model.ConflictChoice
import dev.local.aivcshelper.model.ThreeWayContent
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsCommitResult
import dev.local.aivcshelper.model.VcsConflictFile
import dev.local.aivcshelper.model.VcsConflictType
import dev.local.aivcshelper.model.VcsEnvironmentInfo
import dev.local.aivcshelper.model.VcsFileStatus
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.model.VcsUnversionedFile
import dev.local.aivcshelper.model.VcsUpdateResult
import dev.local.aivcshelper.spi.CommandOutput
import dev.local.aivcshelper.spi.IdeaVcsBridge
import dev.local.aivcshelper.spi.VcsBackend
import dev.local.aivcshelper.spi.VcsCommandExecutor
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class GitVcsAdapter(
    private val executor: VcsCommandExecutor = ProcessVcsCommandExecutor()
) : VcsBackend {

    override val vcsType: VcsType = VcsType.GIT

    internal data class GitStatusEntry(
        val x: Char,
        val y: Char,
        val path: String,
        val oldPath: String? = null
    ) {
        val code: String get() = "$x$y"
    }

    companion object {
        private val TREE_CONFLICT_CODES = setOf("DD", "AU", "UD", "UA", "DU")
        private val TEXT_OR_BINARY_CONFLICT_CODES = setOf("UU", "AA")
        private val ALL_CONFLICT_CODES = TREE_CONFLICT_CODES + TEXT_OR_BINARY_CONFLICT_CODES
        private val NUMSTAT_BINARY_LINE = Regex("""^-\t-\t.*""", RegexOption.MULTILINE)
        private const val ADD_BATCH_SIZE = 100
    }

    fun findRootPath(path: String): String? {
        if (path.isBlank()) return null
        var current: Path? = runCatching { VcsPathUtils.toDirectoryPath(path) }.getOrNull()
        while (current != null) {
            if (Files.exists(current.resolve(".git"))) {
                return current.toAbsolutePath().normalize().toString().replace('\\', '/')
            }
            current = current.parent
        }
        return null
    }

    override fun supportsRoot(path: String): Boolean = findRootPath(path) != null

    override fun getEnvironmentInfo(scopePath: String, bridge: IdeaVcsBridge?): VcsEnvironmentInfo {
        val targetDir = runCatching { VcsPathUtils.toDirectoryPath(scopePath) }
            .getOrElse {
                return VcsEnvironmentInfo(
                    vcsType = VcsType.GIT,
                    rootPath = scopePath,
                    repositoryUrl = "",
                    branchOrRevision = "",
                    clientPath = "",
                    clientVersion = "",
                    clientAvailable = false,
                    errorMessage = "无效路径: $scopePath"
                )
            }
        val localRoot = findRootPath(scopePath)
        val workingDir = localRoot ?: targetDir.toString().replace('\\', '/')
        val bridgeEnv = if (bridge != null && bridge.supportedVcsType == VcsType.GIT) {
            runCatching { bridge.detectEnvironment(workingDir, scopePath) }.getOrNull()
        } else {
            null
        }

        val clientExe = resolveGitExecutable(bridgeEnv?.clientPath?.takeIf { it.isNotBlank() })
        val versionOut = runCatching {
            executor.execute(workingDir, listOf(clientExe, "--version"), timeoutSeconds = 15)
        }
        if (versionOut.isFailure || versionOut.getOrNull()?.exitCode != 0) {
            val err = versionOut.exceptionOrNull()?.message
                ?: versionOut.getOrNull()?.stderr?.trim()?.ifBlank { versionOut.getOrNull()?.stdout?.trim() }
                ?: "Git 客户端不可用"
            return VcsEnvironmentInfo(
                vcsType = VcsType.GIT,
                rootPath = bridgeEnv?.rootPath?.takeIf { it.isNotBlank() } ?: workingDir,
                repositoryUrl = bridgeEnv?.repositoryUrl.orEmpty(),
                branchOrRevision = bridgeEnv?.branchOrRevision.orEmpty(),
                clientPath = clientExe,
                clientVersion = bridgeEnv?.clientVersion.orEmpty(),
                clientAvailable = bridgeEnv?.clientAvailable == true,
                errorMessage = if (bridgeEnv?.clientAvailable == true) bridgeEnv.errorMessage else err
            )
        }

        val rawVersion = versionOut.getOrThrow().stdout.trim()
        val clientVersion = rawVersion.removePrefix("git version ").trim().ifBlank { rawVersion }

        val topLevelOut = runCatching { runGit(workingDir, listOf("rev-parse", "--show-toplevel"), clientExe) }.getOrNull()
        val resolvedRoot = if (topLevelOut != null && topLevelOut.exitCode == 0 && topLevelOut.stdout.isNotBlank()) {
            VcsPathUtils.normalizeAbsolutePath(topLevelOut.stdout.trim())
        } else {
            bridgeEnv?.rootPath?.takeIf { it.isNotBlank() }?.let { VcsPathUtils.normalizeAbsolutePath(it) } ?: workingDir
        }

        val remoteUrl = resolveRemoteUrl(resolvedRoot, clientExe)
            .ifBlank { bridgeEnv?.repositoryUrl.orEmpty() }

        val branchOrRev = resolveBranchOrDetached(resolvedRoot, clientExe)
            .ifBlank { bridgeEnv?.branchOrRevision.orEmpty() }

        return VcsEnvironmentInfo(
            vcsType = VcsType.GIT,
            rootPath = resolvedRoot,
            repositoryUrl = remoteUrl,
            branchOrRevision = branchOrRev,
            clientPath = clientExe,
            clientVersion = clientVersion,
            clientAvailable = true,
            errorMessage = null
        )
    }

    override fun listUnversionedFiles(rootPath: String, scopePaths: List<String>): List<VcsUnversionedFile> =
        listUnversionedFiles(rootPath, scopePaths, null)

    fun listUnversionedFiles(
        rootPath: String,
        scopePaths: List<String>,
        clientPathOverride: String? = null
    ): List<VcsUnversionedFile> {
        val normRoot = VcsPathUtils.normalizeAbsolutePath(rootPath)
        val clientExe = resolveGitExecutable(clientPathOverride)
        val scopePrefixes = VcsPathUtils.toScopeRelativePrefixes(normRoot, scopePaths)
        if (scopePrefixes.isEmpty()) {
            return emptyList()
        }

        val out = runGitOrThrow(
            normRoot,
            listOf("status", "--porcelain=v1", "-z", "-uall", "--ignored=no"),
            clientExe
        )
        val entries = parsePorcelainZ(out.stdout)
        val result = ArrayList<VcsUnversionedFile>()
        val seen = HashSet<String>()

        for (entry in entries) {
            if (entry.code != "??") {
                continue
            }
            val rel = VcsPathUtils.normalizeRelativePath(normRoot, entry.path)
            if (!seen.add(rel)) {
                continue
            }
            if (!VcsPathUtils.matchesScope(rel, scopePrefixes)) {
                continue
            }
            if (VcsPathUtils.isIgnoredBuildArtifact(rel)) {
                continue
            }
            val abs = VcsPathUtils.resolveSafePath(normRoot, rel)
            if (!Files.isRegularFile(abs)) {
                continue
            }
            result.add(
                VcsUnversionedFile(
                    rootPath = normRoot,
                    relativePath = rel,
                    absolutePath = abs.toString().replace('\\', '/'),
                    sizeBytes = Files.size(abs),
                    lastModifiedEpochMillis = runCatching { Files.getLastModifiedTime(abs).toMillis() }
                        .getOrDefault(0L)
                        .coerceAtLeast(0L)
                )
            )
        }
        return result.sortedBy { it.relativePath }
    }

    override fun addUnversionedFiles(
        rootPath: String,
        relativePaths: List<String>,
        clientPathOverride: String?
    ): Int {
        if (relativePaths.isEmpty()) {
            return 0
        }
        val normRoot = VcsPathUtils.normalizeAbsolutePath(rootPath)
        val clientExe = resolveGitExecutable(clientPathOverride)
        val normalized = relativePaths.map { VcsPathUtils.normalizeRelativePath(normRoot, it) }.distinct()

        for (batch in normalized.chunked(ADD_BATCH_SIZE)) {
            runGitOrThrow(normRoot, listOf("add", "--") + batch, clientExe)
        }
        return normalized.size
    }

    override fun listChangedFiles(
        rootPath: String,
        scopePaths: List<String>,
        clientPathOverride: String?
    ): List<VcsChangedFile> {
        val normRoot = VcsPathUtils.normalizeAbsolutePath(rootPath)
        val clientExe = resolveGitExecutable(clientPathOverride)
        val scopePrefixes = VcsPathUtils.toScopeRelativePrefixes(normRoot, scopePaths)
        if (scopePrefixes.isEmpty()) {
            return emptyList()
        }

        val statusOut = runGitOrThrow(
            normRoot,
            listOf("status", "--porcelain=v1", "-z", "-uall", "--ignored=no"),
            clientExe
        )
        val entries = parsePorcelainZ(statusOut.stdout)
        val hasHead = runGit(normRoot, listOf("rev-parse", "--verify", "HEAD"), clientExe).exitCode == 0

        val results = ArrayList<VcsChangedFile>()
        val seen = HashSet<String>()

        for (entry in entries) {
            if (entry.code == "??" || entry.code == "!!" || entry.code == "AD") {
                continue
            }
            val rel = VcsPathUtils.normalizeRelativePath(normRoot, entry.path)
            if (!seen.add(rel)) {
                continue
            }
            val oldRel = entry.oldPath?.let { VcsPathUtils.normalizeRelativePath(normRoot, it) }

            val inScope = VcsPathUtils.matchesScope(rel, scopePrefixes) ||
                (oldRel != null && VcsPathUtils.matchesScope(oldRel, scopePrefixes))
            if (!inScope) {
                continue
            }

            val status = mapGitStatus(entry)
            val abs = VcsPathUtils.resolveSafePath(normRoot, rel)
            val absStr = abs.toString().replace('\\', '/')

            val (diffText, isBinary) = collectFileDiff(
                rootPath = normRoot,
                clientExe = clientExe,
                hasHead = hasHead,
                status = status,
                rel = rel,
                oldRel = oldRel,
                abs = abs
            )

            results.add(
                VcsChangedFile(
                    rootPath = normRoot,
                    relativePath = rel,
                    absolutePath = absStr,
                    status = status,
                    oldRelativePath = oldRel,
                    diffText = diffText,
                    isBinary = isBinary
                )
            )
        }
        return results.sortedBy { it.relativePath }
    }

    override fun updateBeforeCommit(rootPath: String, clientPathOverride: String?): VcsUpdateResult {
        val normRoot = VcsPathUtils.normalizeAbsolutePath(rootPath)
        val clientExe = resolveGitExecutable(clientPathOverride)

        val upstreamOut = runGit(
            normRoot,
            listOf("rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}"),
            clientExe
        )
        if (upstreamOut.exitCode != 0) {
            return VcsUpdateResult(
                success = true,
                updated = false,
                summary = "当前分支未配置上游跟踪分支，已跳过提交前更新",
                hasConflicts = false
            )
        }

        val beforeHead = runGit(normRoot, listOf("rev-parse", "HEAD"), clientExe).let {
            if (it.exitCode == 0) it.stdout.trim() else ""
        }
        val statusBefore = runGit(normRoot, listOf("status", "--porcelain=v1", "-z"), clientExe)
        val hasLocalChanges = statusBefore.exitCode == 0 && statusBefore.stdout.isNotEmpty()

        val pullArgs = if (hasLocalChanges) {
            listOf("pull", "--rebase", "--autostash")
        } else {
            listOf("pull", "--rebase")
        }
        val pullOut = runGit(normRoot, pullArgs, clientExe, timeoutSeconds = 120)

        val conflictedFiles = collectCurrentConflicts(normRoot, clientExe)
        if (conflictedFiles.isNotEmpty()) {
            val detail = pullOut.stderr.ifBlank { pullOut.stdout }.trim()
            return VcsUpdateResult(
                success = false,
                updated = false,
                summary = "提交前更新触发 ${conflictedFiles.size} 个冲突，请先解决冲突",
                hasConflicts = true,
                conflictedFiles = conflictedFiles,
                errorMessage = detail.ifBlank { null }
            )
        }

        if (pullOut.exitCode != 0) {
            val detail = pullOut.stderr.ifBlank { pullOut.stdout }.trim()
            return VcsUpdateResult(
                success = false,
                updated = false,
                summary = "提交前更新失败",
                hasConflicts = false,
                errorMessage = detail.ifBlank { "git pull 退出码 ${pullOut.exitCode}" }
            )
        }

        val afterHead = runGit(normRoot, listOf("rev-parse", "HEAD"), clientExe).let {
            if (it.exitCode == 0) it.stdout.trim() else ""
        }
        val updated = beforeHead.isNotEmpty() && afterHead.isNotEmpty() && beforeHead != afterHead
        val summary = if (updated) {
            "提交前更新成功，已同步远端变更"
        } else {
            "已是最新，无远端新提交"
        }
        return VcsUpdateResult(
            success = true,
            updated = updated,
            summary = summary,
            hasConflicts = false
        )
    }

    override fun commitFiles(
        rootPath: String,
        relativePaths: List<String>,
        commitMessage: String,
        clientPathOverride: String?
    ): VcsCommitResult {
        if (relativePaths.isEmpty()) {
            throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "待提交文件列表不能为空")
        }
        if (commitMessage.isBlank()) {
            throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "提交信息不能为空")
        }

        val normRoot = VcsPathUtils.normalizeAbsolutePath(rootPath)
        val clientExe = resolveGitExecutable(clientPathOverride)
        val targetRelPaths = relativePaths.map { VcsPathUtils.normalizeRelativePath(normRoot, it) }.distinct()

        val statusOut = runGitOrThrow(
            normRoot,
            listOf("status", "--porcelain=v1", "-z", "-uall", "--ignored=no"),
            clientExe
        )
        val entries = parsePorcelainZ(statusOut.stdout)
        val entryByPath = entries.associateBy { VcsPathUtils.normalizeRelativePath(normRoot, it.path) }

        val untrackedToStage = ArrayList<String>()
        val commitPathSet = LinkedHashSet<String>()

        for (rel in targetRelPaths) {
            val entry = entryByPath[rel]
            if (entry != null && entry.code == "??") {
                untrackedToStage.add(rel)
            }
            if (entry != null && (entry.x == 'R' || entry.y == 'R') && entry.oldPath != null) {
                val oldRel = VcsPathUtils.normalizeRelativePath(normRoot, entry.oldPath)
                commitPathSet.add(oldRel)
            }
            commitPathSet.add(rel)
        }

        if (untrackedToStage.isNotEmpty()) {
            for (batch in untrackedToStage.chunked(ADD_BATCH_SIZE)) {
                val addOut = runGit(normRoot, listOf("add", "--") + batch, clientExe)
                if (addOut.exitCode != 0) {
                    val err = addOut.stderr.ifBlank { addOut.stdout }.trim()
                    return VcsCommitResult(
                        success = false,
                        summary = "暂存新增文件失败",
                        errorMessage = err.ifBlank { "git add 退出码 ${addOut.exitCode}" }
                    )
                }
            }
        }

        val hasHead = runGit(normRoot, listOf("rev-parse", "--verify", "HEAD"), clientExe).exitCode == 0
        val commitPathsList = commitPathSet.toList()
        val commitOut = VcsPathUtils.withTempUtf8File("aivcs-git-msg-", ".txt", commitMessage) { msgFile ->
            val args = if (hasHead) {
                listOf("commit", "--only", "-F", msgFile.toAbsolutePath().toString(), "--") + commitPathsList
            } else {
                // 无 HEAD 的空仓首次提交时，通过临时索引仅提交选中文件，防止误提其他已暂存文件
                commitOnUnbornBranch(normRoot, clientExe, msgFile, commitPathsList)
            }
            if (args is CommandOutput) {
                args
            } else {
                @Suppress("UNCHECKED_CAST")
                runGit(normRoot, args as List<String>, clientExe, timeoutSeconds = 120)
            }
        }

        if (commitOut.exitCode != 0) {
            val err = commitOut.stderr.ifBlank { commitOut.stdout }.trim()
            return VcsCommitResult(
                success = false,
                summary = "Git 提交失败",
                errorMessage = err.ifBlank { "git commit 退出码 ${commitOut.exitCode}" }
            )
        }

        val hashOut = runGit(normRoot, listOf("rev-parse", "--short", "HEAD"), clientExe)
        val hash = if (hashOut.exitCode == 0) hashOut.stdout.trim().ifBlank { null } else null
        return VcsCommitResult(
            success = true,
            revisionOrHash = hash,
            summary = commitOut.stdout.trim().ifBlank { "提交成功" }
        )
    }

    override fun listConflicts(
        rootPath: String,
        scopePaths: List<String>,
        clientPathOverride: String?
    ): List<VcsConflictFile> {
        val normRoot = VcsPathUtils.normalizeAbsolutePath(rootPath)
        val clientExe = resolveGitExecutable(clientPathOverride)
        val scopePrefixes = VcsPathUtils.toScopeRelativePrefixes(normRoot, scopePaths)
        if (scopePrefixes.isEmpty()) {
            return emptyList()
        }

        val statusOut = runGitOrThrow(
            normRoot,
            listOf("status", "--porcelain=v1", "-z", "-uall", "--ignored=no"),
            clientExe
        )
        val entries = parsePorcelainZ(statusOut.stdout)
        val conflicts = ArrayList<VcsConflictFile>()
        val seen = HashSet<String>()

        for (entry in entries) {
            if (entry.code !in ALL_CONFLICT_CODES) {
                continue
            }
            val rel = VcsPathUtils.normalizeRelativePath(normRoot, entry.path)
            if (!seen.add(rel)) {
                continue
            }
            if (!VcsPathUtils.matchesScope(rel, scopePrefixes)) {
                continue
            }
            val abs = VcsPathUtils.resolveSafePath(normRoot, rel)
            val absStr = abs.toString().replace('\\', '/')
            val (type, desc) = classifyGitConflict(normRoot, clientExe, entry.code, rel, abs)
            conflicts.add(
                VcsConflictFile(
                    rootPath = normRoot,
                    relativePath = rel,
                    absolutePath = absStr,
                    conflictType = type,
                    description = desc
                )
            )
        }
        return conflicts.sortedBy { it.relativePath }
    }

    override fun loadThreeWayContent(
        rootPath: String,
        conflictFile: VcsConflictFile,
        bridge: IdeaVcsBridge?,
        clientPathOverride: String?
    ): ThreeWayContent {
        val normRoot = VcsPathUtils.normalizeAbsolutePath(rootPath)
        val rel = VcsPathUtils.normalizeRelativePath(normRoot, conflictFile.relativePath)
        val abs = VcsPathUtils.resolveSafePath(normRoot, rel)
        val absStr = abs.toString().replace('\\', '/')

        if (bridge != null && bridge.supportedVcsType == VcsType.GIT) {
            val fromBridge = runCatching { bridge.loadThreeWayContent(normRoot, absStr) }.getOrNull()
            if (fromBridge != null) {
                return fromBridge.copy(relativePath = rel)
            }
        }

        val clientExe = resolveGitExecutable(clientPathOverride)
        val base = readGitStageText(normRoot, clientExe, 1, rel)
        val ours = readGitStageText(normRoot, clientExe, 2, rel)
        val theirs = readGitStageText(normRoot, clientExe, 3, rel)
        val working = if (Files.isRegularFile(abs)) {
            Files.readString(abs, StandardCharsets.UTF_8)
        } else {
            null
        }
        return ThreeWayContent(
            relativePath = rel,
            baseContent = base,
            oursContent = ours,
            theirsContent = theirs,
            workingContent = working,
            charsetName = "UTF-8"
        )
    }

    override fun applyConflictChoice(
        rootPath: String,
        conflictFile: VcsConflictFile,
        choice: ConflictChoice,
        customContent: String?,
        bridge: IdeaVcsBridge?,
        clientPathOverride: String?
    ) {
        val normRoot = VcsPathUtils.normalizeAbsolutePath(rootPath)
        val rel = VcsPathUtils.normalizeRelativePath(normRoot, conflictFile.relativePath)
        val abs = VcsPathUtils.resolveSafePath(normRoot, rel)
        val absStr = abs.toString().replace('\\', '/')
        val clientExe = resolveGitExecutable(clientPathOverride)

        if (conflictFile.conflictType == VcsConflictType.BINARY && choice != ConflictChoice.CUSTOM_CONTENT) {
            val sideFlag = when (choice) {
                ConflictChoice.USE_OURS -> "--ours"
                ConflictChoice.USE_THEIRS -> "--theirs"
                ConflictChoice.CUSTOM_CONTENT -> error("unreachable")
            }
            runGitOrThrow(normRoot, listOf("checkout", sideFlag, "--", rel), clientExe)
        } else {
            val targetContent = when (choice) {
                ConflictChoice.USE_OURS -> loadThreeWayContent(normRoot, conflictFile, bridge, clientPathOverride).oursContent
                    ?: throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "无法读取本地版本 (Ours): $rel")
                ConflictChoice.USE_THEIRS -> loadThreeWayContent(normRoot, conflictFile, bridge, clientPathOverride).theirsContent
                    ?: throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "无法读取远端版本 (Theirs): $rel")
                ConflictChoice.CUSTOM_CONTENT -> customContent
                    ?: throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "CUSTOM_CONTENT 模式必须提供合并后内容: $rel")
            }
            abs.parent?.let { Files.createDirectories(it) }
            Files.writeString(abs, targetContent, StandardCharsets.UTF_8)
        }

        val resolvedViaBridge = if (bridge != null && bridge.supportedVcsType == VcsType.GIT) {
            runCatching { bridge.markResolved(normRoot, absStr) }.getOrDefault(false)
        } else {
            false
        }
        if (!resolvedViaBridge) {
            runGitOrThrow(normRoot, listOf("add", "--", rel), clientExe)
        }
    }

    internal fun parsePorcelainZ(stdout: String): List<GitStatusEntry> {
        if (stdout.isEmpty()) {
            return emptyList()
        }
        val tokens = stdout.split('\u0000')
        val entries = ArrayList<GitStatusEntry>()
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i]
            i++
            if (token.length < 4) {
                continue
            }
            val x = token[0]
            val y = token[1]
            val path = token.substring(3)
            var oldPath: String? = null
            if (x == 'R' || y == 'R' || x == 'C' || y == 'C') {
                if (i < tokens.size) {
                    oldPath = tokens[i]
                    i++
                }
            }
            entries.add(GitStatusEntry(x = x, y = y, path = path, oldPath = oldPath))
        }
        return entries
    }

    private fun resolveGitExecutable(clientPathOverride: String?): String =
        VcsPathUtils.findExecutable(listOf("git.exe", "git"), clientPathOverride)

    private fun runGit(
        workingDir: String,
        args: List<String>,
        clientExe: String,
        timeoutSeconds: Int = 60,
        envOverrides: Map<String, String> = emptyMap()
    ): CommandOutput {
        val cmd = ArrayList<String>(args.size + 3)
        cmd.add(clientExe)
        cmd.add("-c")
        cmd.add("core.quotepath=false")
        cmd.addAll(args)
        return executor.execute(workingDir, cmd, timeoutSeconds, envOverrides)
    }

    private fun runGitOrThrow(
        workingDir: String,
        args: List<String>,
        clientExe: String,
        timeoutSeconds: Int = 60
    ): CommandOutput {
        val out = runGit(workingDir, args, clientExe, timeoutSeconds)
        if (out.exitCode != 0) {
            val detail = out.stderr.ifBlank { out.stdout }.trim()
            throw AiVcsException(
                AiVcsErrorCode.VCS_COMMAND_FAILED,
                "Git 命令执行失败 (${args.firstOrNull()}): $detail"
            )
        }
        return out
    }

    private fun resolveRemoteUrl(rootPath: String, clientExe: String): String {
        val originOut = runGit(rootPath, listOf("config", "--get", "remote.origin.url"), clientExe)
        if (originOut.exitCode == 0 && originOut.stdout.isNotBlank()) {
            return originOut.stdout.trim()
        }
        val remotesOut = runGit(rootPath, listOf("remote"), clientExe)
        if (remotesOut.exitCode == 0) {
            val firstRemote = remotesOut.stdout.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            if (firstRemote != null) {
                val urlOut = runGit(rootPath, listOf("config", "--get", "remote.$firstRemote.url"), clientExe)
                if (urlOut.exitCode == 0 && urlOut.stdout.isNotBlank()) {
                    return urlOut.stdout.trim()
                }
            }
        }
        return ""
    }

    private fun resolveBranchOrDetached(rootPath: String, clientExe: String): String {
        val branchOut = runGit(rootPath, listOf("symbolic-ref", "--short", "HEAD"), clientExe)
        if (branchOut.exitCode == 0 && branchOut.stdout.isNotBlank()) {
            return branchOut.stdout.trim()
        }
        val hashOut = runGit(rootPath, listOf("rev-parse", "--short", "HEAD"), clientExe)
        if (hashOut.exitCode == 0 && hashOut.stdout.isNotBlank()) {
            return "HEAD detached at ${hashOut.stdout.trim()}"
        }
        return ""
    }

    private fun mapGitStatus(entry: GitStatusEntry): VcsFileStatus {
        return when {
            entry.code in ALL_CONFLICT_CODES -> VcsFileStatus.CONFLICTED
            entry.x == 'R' || entry.y == 'R' -> VcsFileStatus.RENAMED
            entry.x == 'A' || entry.x == 'C' -> VcsFileStatus.ADDED
            entry.x == 'D' || entry.y == 'D' -> VcsFileStatus.DELETED
            else -> VcsFileStatus.MODIFIED
        }
    }

    private fun collectFileDiff(
        rootPath: String,
        clientExe: String,
        hasHead: Boolean,
        status: VcsFileStatus,
        rel: String,
        oldRel: String?,
        abs: Path
    ): Pair<String, Boolean> {
        if (status == VcsFileStatus.ADDED) {
            if (VcsPathUtils.isLikelyBinaryFile(abs)) {
                return "Binary file added: $rel" to true
            }
            val diffOut = if (hasHead) {
                runGit(rootPath, listOf("diff", "HEAD", "--", rel), clientExe)
            } else {
                runGit(rootPath, listOf("diff", "--cached", "--", rel), clientExe)
            }
            val text = if (diffOut.exitCode == 0 && diffOut.stdout.isNotBlank()) {
                diffOut.stdout
            } else {
                VcsPathUtils.buildAddedTextDiffPreview(rel, abs)
            }
            val binary = isBinaryDiffOutput(text)
            return text to binary
        }

        if (status == VcsFileStatus.RENAMED && oldRel != null) {
            val diffArgs = if (hasHead) {
                listOf("diff", "-M", "HEAD", "--", oldRel, rel)
            } else {
                listOf("diff", "-M", "--cached", "--", oldRel, rel)
            }
            val numstatArgs = if (hasHead) {
                listOf("diff", "-M", "--numstat", "HEAD", "--", oldRel, rel)
            } else {
                listOf("diff", "-M", "--numstat", "--cached", "--", oldRel, rel)
            }
            val diffOut = runGit(rootPath, diffArgs, clientExe)
            val numstatOut = runGit(rootPath, numstatArgs, clientExe)
            val diffText = if (diffOut.exitCode == 0) diffOut.stdout else ""
            val isBinary = NUMSTAT_BINARY_LINE.containsMatchIn(numstatOut.stdout) ||
                isBinaryDiffOutput(diffText) ||
                VcsPathUtils.isLikelyBinaryFile(abs)
            return diffText to isBinary
        }

        val diffArgs = if (hasHead) {
            listOf("diff", "HEAD", "--", rel)
        } else {
            listOf("diff", "--cached", "--", rel)
        }
        val numstatArgs = if (hasHead) {
            listOf("diff", "--numstat", "HEAD", "--", rel)
        } else {
            listOf("diff", "--numstat", "--cached", "--", rel)
        }
        val diffOut = runGit(rootPath, diffArgs, clientExe)
        val numstatOut = runGit(rootPath, numstatArgs, clientExe)
        val diffText = if (diffOut.exitCode == 0) diffOut.stdout else ""
        val isBinary = NUMSTAT_BINARY_LINE.containsMatchIn(numstatOut.stdout) ||
            isBinaryDiffOutput(diffText) ||
            (Files.isRegularFile(abs) && VcsPathUtils.isLikelyBinaryFile(abs))
        return diffText to isBinary
    }

    private fun isBinaryDiffOutput(diffText: String): Boolean {
        if (diffText.isEmpty()) return false
        return diffText.contains("Binary files ") ||
            diffText.contains("GIT binary patch") ||
            diffText.contains("Cannot merge binary files")
    }

    private fun collectCurrentConflicts(rootPath: String, clientExe: String): List<String> {
        val conflictPaths = LinkedHashSet<String>()
        val diffU = runGit(rootPath, listOf("diff", "--name-only", "--diff-filter=U"), clientExe)
        if (diffU.exitCode == 0) {
            diffU.stdout.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { conflictPaths.add(VcsPathUtils.normalizeRelativePath(rootPath, it)) }
        }
        val statusOut = runGit(rootPath, listOf("status", "--porcelain=v1", "-z"), clientExe)
        if (statusOut.exitCode == 0) {
            parsePorcelainZ(statusOut.stdout)
                .filter { it.code in ALL_CONFLICT_CODES }
                .forEach { conflictPaths.add(VcsPathUtils.normalizeRelativePath(rootPath, it.path)) }
        }
        return conflictPaths.toList().sorted()
    }

    private fun classifyGitConflict(
        rootPath: String,
        clientExe: String,
        code: String,
        rel: String,
        abs: Path
    ): Pair<VcsConflictType, String> {
        if (code in TREE_CONFLICT_CODES) {
            val detail = when (code) {
                "DD" -> "树冲突（双方均删除了文件: $rel）"
                "AU" -> "树冲突（本地新增 vs 远端冲突修改: $rel）"
                "UA" -> "树冲突（远端新增 vs 本地冲突修改: $rel）"
                "DU" -> "树冲突（本地删除 vs 远端修改: $rel）"
                "UD" -> "树冲突（远端删除 vs 本地修改: $rel）"
                else -> "树冲突（$code）: $rel"
            }
            return VcsConflictType.TREE to detail
        }

        val numstatWork = runGit(rootPath, listOf("diff", "--numstat", "--", rel), clientExe)
        if (NUMSTAT_BINARY_LINE.containsMatchIn(numstatWork.stdout)) {
            return VcsConflictType.BINARY to "二进制文件冲突（numstat 检测为二进制）: $rel"
        }
        val numstatStages = runGit(rootPath, listOf("diff", "--numstat", ":2:$rel", ":3:$rel"), clientExe)
        if (NUMSTAT_BINARY_LINE.containsMatchIn(numstatStages.stdout)) {
            return VcsConflictType.BINARY to "二进制文件冲突（三方阶段内容为二进制）: $rel"
        }
        val diffOut = runGit(rootPath, listOf("diff", "--", rel), clientExe)
        if (isBinaryDiffOutput(diffOut.stdout)) {
            return VcsConflictType.BINARY to "二进制文件冲突（无法进行文本级三方合并）: $rel"
        }
        if (Files.isRegularFile(abs) && VcsPathUtils.isLikelyBinaryFile(abs)) {
            return VcsConflictType.BINARY to "二进制文件冲突（工作区包含二进制字节）: $rel"
        }
        val stage2 = runGit(rootPath, listOf("show", ":2:$rel"), clientExe)
        val stage3 = runGit(rootPath, listOf("show", ":3:$rel"), clientExe)
        if ((stage2.exitCode == 0 && stage2.stdout.indexOf('\u0000') >= 0) ||
            (stage3.exitCode == 0 && stage3.stdout.indexOf('\u0000') >= 0)
        ) {
            return VcsConflictType.BINARY to "二进制文件冲突（阶段内容包含 NUL 字节）: $rel"
        }

        return VcsConflictType.TEXT to "文本冲突（$code）: $rel"
    }

    private fun readGitStageText(
        rootPath: String,
        clientExe: String,
        stage: Int,
        rel: String
    ): String? {
        val out = runGit(rootPath, listOf("show", ":$stage:$rel"), clientExe)
        return if (out.exitCode == 0) out.stdout else null
    }

    private fun commitOnUnbornBranch(
        rootPath: String,
        clientExe: String,
        msgFile: Path,
        commitPaths: List<String>
    ): CommandOutput {
        val tempIndex = Files.createTempFile("aivcs-git-idx-", ".index")
        try {
            Files.deleteIfExists(tempIndex)
            val env = mapOf("GIT_INDEX_FILE" to tempIndex.toAbsolutePath().toString())
            val addOut = runGit(rootPath, listOf("add", "--") + commitPaths, clientExe, envOverrides = env)
            if (addOut.exitCode != 0) {
                return addOut
            }
            val commitOut = runGit(
                rootPath,
                listOf("commit", "-F", msgFile.toAbsolutePath().toString()),
                clientExe,
                timeoutSeconds = 120,
                envOverrides = env
            )
            if (commitOut.exitCode == 0) {
                // 从主暂存区移除本次已提交文件，保持后续组状态准确
                runGit(rootPath, listOf("reset", "-q", "HEAD", "--") + commitPaths, clientExe)
            }
            return commitOut
        } finally {
            runCatching { Files.deleteIfExists(tempIndex) }
        }
    }
}
