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
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

class SvnVcsAdapter(
    private val executor: VcsCommandExecutor = ProcessVcsCommandExecutor()
) : VcsBackend {

    override val vcsType: VcsType = VcsType.SVN

    private data class SvnStatusEntry(
        val relativePath: String,
        val item: String,
        val props: String,
        val treeConflicted: Boolean,
        val movedFrom: String?
    )

    companion object {
        private val COMMIT_REV_REGEX = Regex("""Committed revision (\d+)\.""")
        private val UPDATE_CONFLICT_LINE_REGEX = Regex("""^[C\s][C\s][B\s][C\s]\s+(.+)$""")
        private val UPDATE_CHANGED_LINE_REGEX = Regex("""^[AUDGRC][AUDG\s][B\s][C\s]\s+(.+)$""")
        private val REV_SUFFIX_REGEX = Regex("""\.r(\d+)$""")
        private val MERGE_LEFT_REGEX = Regex("""\.merge-left\.r\d+$""")
        private val MERGE_RIGHT_REGEX = Regex("""\.merge-right\.r\d+$""")
        private val BINARY_TEXT_MIME_EXCEPTIONS = setOf(
            "application/xml",
            "application/json",
            "application/javascript",
            "application/x-javascript"
        )
    }

    fun findRootPath(path: String): String? {
        if (path.isBlank()) return null
        var current: Path? = runCatching { VcsPathUtils.toDirectoryPath(path) }.getOrNull()
        var topSvnDir: Path? = null
        while (current != null) {
            if (Files.isDirectory(current.resolve(".svn"))) {
                topSvnDir = current
            } else if (topSvnDir != null) {
                break
            }
            current = current.parent
        }
        return topSvnDir?.toAbsolutePath()?.normalize()?.toString()?.replace('\\', '/')
    }

    override fun supportsRoot(path: String): Boolean = findRootPath(path) != null

    override fun getEnvironmentInfo(scopePath: String, bridge: IdeaVcsBridge?): VcsEnvironmentInfo {
        val targetDir = runCatching { VcsPathUtils.toDirectoryPath(scopePath) }
            .getOrElse {
                return VcsEnvironmentInfo(
                    vcsType = VcsType.SVN,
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
        val bridgeEnv = if (bridge != null && bridge.supportedVcsType == VcsType.SVN) {
            runCatching { bridge.detectEnvironment(workingDir, scopePath) }.getOrNull()
        } else {
            null
        }

        val clientExe = resolveSvnExecutable(bridgeEnv?.clientPath?.takeIf { it.isNotBlank() })
        val versionOut = runCatching {
            executor.execute(workingDir, listOf(clientExe, "--version", "--quiet"), timeoutSeconds = 15)
        }
        if (versionOut.isFailure || versionOut.getOrNull()?.exitCode != 0) {
            val err = versionOut.exceptionOrNull()?.message
                ?: versionOut.getOrNull()?.stderr?.trim()?.ifBlank { versionOut.getOrNull()?.stdout?.trim() }
                ?: "SVN 客户端不可用"
            return VcsEnvironmentInfo(
                vcsType = VcsType.SVN,
                rootPath = bridgeEnv?.rootPath?.takeIf { it.isNotBlank() } ?: workingDir,
                repositoryUrl = bridgeEnv?.repositoryUrl.orEmpty(),
                branchOrRevision = bridgeEnv?.branchOrRevision.orEmpty(),
                clientPath = clientExe,
                clientVersion = bridgeEnv?.clientVersion.orEmpty(),
                clientAvailable = bridgeEnv?.clientAvailable == true,
                errorMessage = if (bridgeEnv?.clientAvailable == true) bridgeEnv.errorMessage else err
            )
        }

        val clientVersion = versionOut.getOrThrow().stdout.trim()
        val infoDir = targetDir.toString().replace('\\', '/')
        val infoOut = runCatching {
            runSvn(infoDir, listOf("info", "--xml", "--non-interactive"), clientExe)
        }.getOrNull()

        var resolvedRoot = bridgeEnv?.rootPath?.takeIf { it.isNotBlank() }
            ?.let { VcsPathUtils.normalizeAbsolutePath(it) } ?: workingDir
        var repoUrl = bridgeEnv?.repositoryUrl.orEmpty()
        var branchOrRev = bridgeEnv?.branchOrRevision.orEmpty()

        if (infoOut != null && infoOut.exitCode == 0 && infoOut.stdout.isNotBlank()) {
            val doc = parseXml(infoOut.stdout)
            val entryElem = firstElementByTag(doc, "entry")
            val wcRoot = firstTextByTag(doc, "wcroot-abspath")
            if (!wcRoot.isNullOrBlank()) {
                resolvedRoot = VcsPathUtils.normalizeAbsolutePath(wcRoot)
            }
            val url = firstTextByTag(doc, "url")?.trim().orEmpty()
            val repoRootUrl = firstElementByTag(doc, "repository")
                ?.let { firstTextByTag(it, "root")?.trim() }
                .orEmpty()
            if (url.isNotBlank()) {
                repoUrl = url
            } else if (repoRootUrl.isNotBlank()) {
                repoUrl = repoRootUrl
            }
            val revAttr = entryElem?.getAttribute("revision")?.trim().orEmpty()
            val relUrl = firstTextByTag(doc, "relative-url")?.trim().orEmpty()
            if (revAttr.isNotBlank()) {
                branchOrRev = if (relUrl.isNotBlank() && relUrl != "^/") {
                    "r$revAttr ($relUrl)"
                } else {
                    "r$revAttr"
                }
            }
        }

        return VcsEnvironmentInfo(
            vcsType = VcsType.SVN,
            rootPath = resolvedRoot,
            repositoryUrl = repoUrl,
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
        val clientExe = resolveSvnExecutable(clientPathOverride)
        val scopePrefixes = VcsPathUtils.toScopeRelativePrefixes(normRoot, scopePaths)
        if (scopePrefixes.isEmpty()) {
            return emptyList()
        }

        val statusOut = runSvnOrThrow(normRoot, listOf("status", "--xml", "--non-interactive"), clientExe)
        val entries = parseStatusXml(normRoot, statusOut.stdout)
        val resultMap = LinkedHashMap<String, VcsUnversionedFile>()

        for (entry in entries) {
            if (entry.item != "unversioned" || entry.relativePath.isEmpty()) {
                continue
            }
            val abs = VcsPathUtils.resolveSafePath(normRoot, entry.relativePath)
            if (Files.isDirectory(abs)) {
                if (VcsPathUtils.isIgnoredBuildArtifact(entry.relativePath)) {
                    continue
                }
                collectUnversionedInDirectory(normRoot, abs, scopePrefixes, resultMap)
            } else if (Files.isRegularFile(abs)) {
                val rel = VcsPathUtils.normalizeRelativePath(normRoot, entry.relativePath)
                if (!VcsPathUtils.matchesScope(rel, scopePrefixes)) {
                    continue
                }
                if (VcsPathUtils.isIgnoredBuildArtifact(rel)) {
                    continue
                }
                resultMap.putIfAbsent(
                    rel,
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
        }
        return resultMap.values.sortedBy { it.relativePath }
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
        val clientExe = resolveSvnExecutable(clientPathOverride)
        val normalized = relativePaths.map { VcsPathUtils.normalizeRelativePath(normRoot, it) }.distinct()
        val targetsContent = normalized.joinToString("\n", postfix = "\n")

        VcsPathUtils.withTempUtf8File("aivcs-svn-add-", ".txt", targetsContent) { targetsFile ->
            runSvnOrThrow(
                normRoot,
                listOf("add", "--parents", "--targets", targetsFile.toAbsolutePath().toString(), "--non-interactive"),
                clientExe
            )
        }
        return normalized.size
    }

    override fun listChangedFiles(
        rootPath: String,
        scopePaths: List<String>,
        clientPathOverride: String?
    ): List<VcsChangedFile> {
        val normRoot = VcsPathUtils.normalizeAbsolutePath(rootPath)
        val clientExe = resolveSvnExecutable(clientPathOverride)
        val scopePrefixes = VcsPathUtils.toScopeRelativePrefixes(normRoot, scopePaths)
        if (scopePrefixes.isEmpty()) {
            return emptyList()
        }

        val statusOut = runSvnOrThrow(normRoot, listOf("status", "--xml", "--non-interactive"), clientExe)
        val entries = parseStatusXml(normRoot, statusOut.stdout)
        val results = ArrayList<VcsChangedFile>()

        for (entry in entries) {
            if (entry.relativePath.isEmpty()) {
                continue
            }
            if (entry.item in setOf("unversioned", "ignored", "external")) {
                continue
            }
            val isNormalNoConflict = entry.item == "normal" &&
                !entry.treeConflicted &&
                entry.props != "modified" &&
                entry.props != "conflicted"
            if (isNormalNoConflict) {
                continue
            }

            val rel = entry.relativePath
            val oldRel = entry.movedFrom
            val inScope = VcsPathUtils.matchesScope(rel, scopePrefixes) ||
                (oldRel != null && VcsPathUtils.matchesScope(oldRel, scopePrefixes))
            if (!inScope) {
                continue
            }

            val abs = VcsPathUtils.resolveSafePath(normRoot, rel)
            val status = mapSvnStatus(entry)
            if (Files.isDirectory(abs) && status != VcsFileStatus.CONFLICTED) {
                // 新建或改属性目录不在文件变更列表展示（提交时会自动补齐父目录）
                continue
            }

            val absStr = abs.toString().replace('\\', '/')
            val diffOut = runSvn(
                normRoot,
                listOf("diff", "--non-interactive", "--", escapeSvnPegPath(rel)),
                clientExe
            )
            var diffText = if (diffOut.exitCode == 0) diffOut.stdout else ""
            val isBinary = diffText.contains("Cannot display: file marked as a binary type.") ||
                diffText.contains("application/octet-stream") ||
                (Files.isRegularFile(abs) && VcsPathUtils.isLikelyBinaryFile(abs))

            if (!isBinary && status == VcsFileStatus.ADDED && diffText.isBlank()) {
                diffText = VcsPathUtils.buildAddedTextDiffPreview(rel, abs)
            } else if (isBinary && diffText.isBlank()) {
                diffText = "Binary file (${status.name}): $rel"
            }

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
        val clientExe = resolveSvnExecutable(clientPathOverride)

        val updateOut = runSvn(
            normRoot,
            listOf("update", "--non-interactive", "--accept", "postpone"),
            clientExe,
            timeoutSeconds = 120
        )

        val conflicted = LinkedHashSet<String>()
        val statusOut = runSvn(normRoot, listOf("status", "--xml", "--non-interactive"), clientExe)
        if (statusOut.exitCode == 0 && statusOut.stdout.isNotBlank()) {
            parseStatusXml(normRoot, statusOut.stdout)
                .filter { it.item == "conflicted" || it.props == "conflicted" || it.treeConflicted }
                .filter { it.relativePath.isNotEmpty() }
                .forEach { conflicted.add(it.relativePath) }
        }
        updateOut.stdout.lineSequence().forEach { line ->
            val match = UPDATE_CONFLICT_LINE_REGEX.matchEntire(line.trimEnd('\r'))
            if (match != null && line.length >= 4 && (line[0] == 'C' || line[1] == 'C' || line[3] == 'C')) {
                val p = match.groupValues[1].trim()
                if (p.isNotEmpty() && p != ".") {
                    runCatching { VcsPathUtils.normalizeRelativePath(normRoot, p) }
                        .getOrNull()
                        ?.let { conflicted.add(it) }
                }
            }
        }

        val updated = updateOut.stdout.contains("Updated to revision") ||
            updateOut.stdout.lineSequence().any { UPDATE_CHANGED_LINE_REGEX.matches(it.trimEnd('\r')) }

        if (conflicted.isNotEmpty()) {
            val detail = updateOut.stderr.ifBlank { updateOut.stdout }.trim()
            return VcsUpdateResult(
                success = false,
                updated = updated,
                summary = "SVN 提交前更新产生 ${conflicted.size} 个冲突，请先解决冲突",
                hasConflicts = true,
                conflictedFiles = conflicted.toList().sorted(),
                errorMessage = detail.ifBlank { null }
            )
        }

        if (updateOut.exitCode != 0) {
            val detail = updateOut.stderr.ifBlank { updateOut.stdout }.trim()
            return VcsUpdateResult(
                success = false,
                updated = false,
                summary = "SVN 提交前更新失败",
                hasConflicts = false,
                errorMessage = detail.ifBlank { "svn update 退出码 ${updateOut.exitCode}" }
            )
        }

        val summary = if (updated) {
            updateOut.stdout.lineSequence().lastOrNull { it.isNotBlank() }?.trim() ?: "SVN 更新成功"
        } else {
            "SVN 工作副本已是最新"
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
        val clientExe = resolveSvnExecutable(clientPathOverride)
        val normalizedTargets = relativePaths.map { VcsPathUtils.normalizeRelativePath(normRoot, it) }.distinct()

        // 若目标位于尚未提交的新建父目录下，需先按由浅到深顺序把新增父目录加入 targets（--depth empty 保证只提目录本身）
        val statusOut = runSvnOrThrow(normRoot, listOf("status", "--xml", "--non-interactive"), clientExe)
        val addedDirs = parseStatusXml(normRoot, statusOut.stdout)
            .filter { it.item == "added" && it.relativePath.isNotEmpty() }
            .filter { Files.isDirectory(VcsPathUtils.resolveSafePath(normRoot, it.relativePath)) }
            .map { it.relativePath }
            .toSet()

        val finalTargets = LinkedHashSet<String>()
        for (rel in normalizedTargets) {
            val parts = rel.split('/')
            val ancestorChain = ArrayList<String>()
            var acc = ""
            for (i in 0 until parts.size - 1) {
                acc = if (acc.isEmpty()) parts[i] else "$acc/${parts[i]}"
                if (acc in addedDirs) {
                    ancestorChain.add(acc)
                }
            }
            finalTargets.addAll(ancestorChain)
            finalTargets.add(rel)
        }

        val targetsContent = finalTargets.joinToString("\n", postfix = "\n")
        val commitOut = VcsPathUtils.withTempUtf8File("aivcs-svn-msg-", ".txt", commitMessage) { msgFile ->
            VcsPathUtils.withTempUtf8File("aivcs-svn-targets-", ".txt", targetsContent) { targetsFile ->
                runSvn(
                    normRoot,
                    listOf(
                        "commit",
                        "-F", msgFile.toAbsolutePath().toString(),
                        "--encoding", "UTF-8",
                        "--targets", targetsFile.toAbsolutePath().toString(),
                        "--depth", "empty",
                        "--non-interactive"
                    ),
                    clientExe,
                    timeoutSeconds = 120
                )
            }
        }

        if (commitOut.exitCode != 0) {
            val detail = commitOut.stderr.ifBlank { commitOut.stdout }.trim()
            return VcsCommitResult(
                success = false,
                summary = "SVN 提交失败",
                errorMessage = detail.ifBlank { "svn commit 退出码 ${commitOut.exitCode}" }
            )
        }

        val revMatch = COMMIT_REV_REGEX.find(commitOut.stdout)
        val revision = revMatch?.let { "r${it.groupValues[1]}" }
        return VcsCommitResult(
            success = true,
            revisionOrHash = revision,
            summary = commitOut.stdout.trim().ifBlank { "SVN 提交成功" }
        )
    }

    override fun listConflicts(
        rootPath: String,
        scopePaths: List<String>,
        clientPathOverride: String?
    ): List<VcsConflictFile> {
        val normRoot = VcsPathUtils.normalizeAbsolutePath(rootPath)
        val clientExe = resolveSvnExecutable(clientPathOverride)
        val scopePrefixes = VcsPathUtils.toScopeRelativePrefixes(normRoot, scopePaths)
        if (scopePrefixes.isEmpty()) {
            return emptyList()
        }

        val statusOut = runSvnOrThrow(normRoot, listOf("status", "--xml", "--non-interactive"), clientExe)
        val entries = parseStatusXml(normRoot, statusOut.stdout)
        val conflicts = ArrayList<VcsConflictFile>()

        for (entry in entries) {
            if (entry.relativePath.isEmpty()) {
                continue
            }
            if (!entry.treeConflicted && entry.item != "conflicted" && entry.props != "conflicted") {
                continue
            }
            if (!VcsPathUtils.matchesScope(entry.relativePath, scopePrefixes)) {
                continue
            }

            val abs = VcsPathUtils.resolveSafePath(normRoot, entry.relativePath)
            val absStr = abs.toString().replace('\\', '/')
            val (type, desc) = classifySvnConflict(normRoot, clientExe, entry, abs)

            conflicts.add(
                VcsConflictFile(
                    rootPath = normRoot,
                    relativePath = entry.relativePath,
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

        if (bridge != null && bridge.supportedVcsType == VcsType.SVN) {
            val fromBridge = runCatching { bridge.loadThreeWayContent(normRoot, absStr) }.getOrNull()
            if (fromBridge != null) {
                return fromBridge.copy(relativePath = rel)
            }
        }

        val clientExe = resolveSvnExecutable(clientPathOverride)
        val infoOut = runSvn(
            normRoot,
            listOf("info", "--xml", "--non-interactive", escapeSvnPegPath(rel)),
            clientExe
        )

        var basePath: Path? = null
        var oursPath: Path? = null
        var theirsPath: Path? = null

        if (infoOut.exitCode == 0 && infoOut.stdout.isNotBlank()) {
            val doc = parseXml(infoOut.stdout)
            basePath = findFirstConflictArtifactPath(
                normRoot,
                abs.parent,
                doc,
                listOf("prev-base-file", "conflict-old", "base-file")
            )
            oursPath = findFirstConflictArtifactPath(
                normRoot,
                abs.parent,
                doc,
                listOf("prev-wc-file", "conflict-wrk", "working-file", "mine-file")
            )
            theirsPath = findFirstConflictArtifactPath(
                normRoot,
                abs.parent,
                doc,
                listOf("cur-base-file", "conflict-new", "their-file")
            )
        }

        if (basePath == null || oursPath == null || theirsPath == null) {
            val fallback = findSiblingConflictArtifacts(abs)
            if (basePath == null) basePath = fallback.first
            if (oursPath == null) oursPath = fallback.second
            if (theirsPath == null) theirsPath = fallback.third
        }

        val baseContent = basePath?.takeIf { Files.isRegularFile(it) }?.let { Files.readString(it, StandardCharsets.UTF_8) }
        val oursContent = oursPath?.takeIf { Files.isRegularFile(it) }?.let { Files.readString(it, StandardCharsets.UTF_8) }
        val theirsContent = theirsPath?.takeIf { Files.isRegularFile(it) }?.let { Files.readString(it, StandardCharsets.UTF_8) }
        val workingContent = if (Files.isRegularFile(abs)) Files.readString(abs, StandardCharsets.UTF_8) else null

        return ThreeWayContent(
            relativePath = rel,
            baseContent = baseContent,
            oursContent = oursContent,
            theirsContent = theirsContent,
            workingContent = workingContent,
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
        val clientExe = resolveSvnExecutable(clientPathOverride)

        if (conflictFile.conflictType == VcsConflictType.BINARY && choice != ConflictChoice.CUSTOM_CONTENT) {
            val acceptArg = when (choice) {
                ConflictChoice.USE_OURS -> "mine-full"
                ConflictChoice.USE_THEIRS -> "theirs-full"
                ConflictChoice.CUSTOM_CONTENT -> error("unreachable")
            }
            runSvnOrThrow(
                normRoot,
                listOf("resolve", "--accept", acceptArg, "--non-interactive", "--", escapeSvnPegPath(rel)),
                clientExe
            )
            return
        }

        val targetContent = when (choice) {
            ConflictChoice.USE_OURS -> loadThreeWayContent(normRoot, conflictFile, bridge, clientPathOverride).oursContent
                ?: throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "无法读取 SVN 本地版本 (Ours): $rel")
            ConflictChoice.USE_THEIRS -> loadThreeWayContent(normRoot, conflictFile, bridge, clientPathOverride).theirsContent
                ?: throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "无法读取 SVN 远端版本 (Theirs): $rel")
            ConflictChoice.CUSTOM_CONTENT -> customContent
                ?: throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "CUSTOM_CONTENT 模式必须提供合并后内容: $rel")
        }

        abs.parent?.let { Files.createDirectories(it) }
        Files.writeString(abs, targetContent, StandardCharsets.UTF_8)

        val resolvedViaBridge = if (bridge != null && bridge.supportedVcsType == VcsType.SVN) {
            runCatching { bridge.markResolved(normRoot, absStr) }.getOrDefault(false)
        } else {
            false
        }
        if (!resolvedViaBridge) {
            val resolveOut = runSvn(
                normRoot,
                listOf("resolve", "--accept", "working", "--non-interactive", "--", escapeSvnPegPath(rel)),
                clientExe
            )
            if (resolveOut.exitCode != 0) {
                val fallbackOut = runSvn(
                    normRoot,
                    listOf("resolved", "--non-interactive", "--", escapeSvnPegPath(rel)),
                    clientExe
                )
                if (fallbackOut.exitCode != 0) {
                    val detail = resolveOut.stderr.ifBlank { fallbackOut.stderr }.ifBlank { resolveOut.stdout }.trim()
                    throw AiVcsException(AiVcsErrorCode.VCS_COMMAND_FAILED, "SVN 标记冲突已解决失败 ($rel): $detail")
                }
            }
        }
    }

    private fun resolveSvnExecutable(clientPathOverride: String?): String =
        VcsPathUtils.findExecutable(listOf("svn.exe", "svn"), clientPathOverride)

    private fun runSvn(
        workingDir: String,
        args: List<String>,
        clientExe: String,
        timeoutSeconds: Int = 60
    ): CommandOutput =
        executor.execute(workingDir, listOf(clientExe) + args, timeoutSeconds)

    private fun runSvnOrThrow(
        workingDir: String,
        args: List<String>,
        clientExe: String,
        timeoutSeconds: Int = 60
    ): CommandOutput {
        val out = runSvn(workingDir, args, clientExe, timeoutSeconds)
        if (out.exitCode != 0) {
            val detail = out.stderr.ifBlank { out.stdout }.trim()
            throw AiVcsException(
                AiVcsErrorCode.VCS_COMMAND_FAILED,
                "SVN 命令执行失败 (${args.firstOrNull()}): $detail"
            )
        }
        return out
    }

    private fun escapeSvnPegPath(path: String): String =
        if (path.contains('@')) "$path@" else path

    private fun parseXml(xmlText: String): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            isExpandEntityReferences = false
        }
        return factory.newDocumentBuilder().parse(InputSource(StringReader(xmlText)))
    }

    private fun firstElementByTag(node: Node, tagName: String): Element? {
        val list = when (node) {
            is Document -> node.getElementsByTagName(tagName)
            is Element -> node.getElementsByTagName(tagName)
            else -> return null
        }
        return if (list.length > 0) list.item(0) as? Element else null
    }

    private fun firstTextByTag(node: Node, tagName: String): String? =
        firstElementByTag(node, tagName)?.textContent

    private fun parseStatusXml(rootPath: String, xmlText: String): List<SvnStatusEntry> {
        if (xmlText.isBlank()) {
            return emptyList()
        }
        val doc = parseXml(xmlText)
        val entryNodes = doc.getElementsByTagName("entry")
        val results = ArrayList<SvnStatusEntry>(entryNodes.length)
        for (i in 0 until entryNodes.length) {
            val entryElem = entryNodes.item(i) as? Element ?: continue
            val rawPath = entryElem.getAttribute("path").trim()
            if (rawPath.isEmpty()) continue
            val rel = resolveSvnEntryRelativePath(rootPath, rawPath) ?: continue
            val wcStatus = directChildElement(entryElem, "wc-status") ?: continue
            val item = wcStatus.getAttribute("item").trim()
            val props = wcStatus.getAttribute("props").trim()
            val treeConflicted = wcStatus.getAttribute("tree-conflicted").equals("true", ignoreCase = true)
            val movedFromRaw = wcStatus.getAttribute("moved-from").trim()
            val movedFrom = if (movedFromRaw.isNotEmpty()) {
                resolveSvnEntryRelativePath(rootPath, movedFromRaw)
            } else {
                null
            }
            results.add(
                SvnStatusEntry(
                    relativePath = rel,
                    item = item,
                    props = props,
                    treeConflicted = treeConflicted,
                    movedFrom = movedFrom
                )
            )
        }
        return results
    }

    private fun directChildElement(parent: Element, tagName: String): Element? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child is Element && child.tagName == tagName) {
                return child
            }
        }
        return null
    }

    private fun resolveSvnEntryRelativePath(rootPath: String, rawPath: String): String? {
        val trimmed = rawPath.trim()
        if (trimmed == ".") {
            return ""
        }
        val root = java.nio.file.Paths.get(rootPath).toAbsolutePath().normalize()
        val candidate = java.nio.file.Paths.get(trimmed)
        val resolved = if (candidate.isAbsolute) {
            candidate.normalize()
        } else {
            root.resolve(trimmed).normalize()
        }
        if (resolved == root) {
            return ""
        }
        if (!resolved.startsWith(root)) {
            return null
        }
        return root.relativize(resolved).toString().replace('\\', '/')
    }

    private fun collectUnversionedInDirectory(
        rootPath: String,
        dir: Path,
        scopePrefixes: List<String>,
        out: MutableMap<String, VcsUnversionedFile>
    ) {
        val root = java.nio.file.Paths.get(rootPath).toAbsolutePath().normalize()
        Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult {
                val name = d.fileName?.toString().orEmpty()
                if (VcsPathUtils.isIgnoredDirectoryName(name)) {
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile) {
                    return FileVisitResult.CONTINUE
                }
                val normFile = file.toAbsolutePath().normalize()
                if (!normFile.startsWith(root) || normFile == root) {
                    return FileVisitResult.CONTINUE
                }
                val rel = root.relativize(normFile).toString().replace('\\', '/')
                if (!VcsPathUtils.matchesScope(rel, scopePrefixes)) {
                    return FileVisitResult.CONTINUE
                }
                if (VcsPathUtils.isIgnoredBuildArtifact(rel)) {
                    return FileVisitResult.CONTINUE
                }
                out.putIfAbsent(
                    rel,
                    VcsUnversionedFile(
                        rootPath = rootPath,
                        relativePath = rel,
                        absolutePath = normFile.toString().replace('\\', '/'),
                        sizeBytes = attrs.size(),
                        lastModifiedEpochMillis = attrs.lastModifiedTime().toMillis().coerceAtLeast(0L)
                    )
                )
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun mapSvnStatus(entry: SvnStatusEntry): VcsFileStatus {
        return when {
            entry.treeConflicted || entry.item == "conflicted" || entry.props == "conflicted" ->
                VcsFileStatus.CONFLICTED
            entry.item == "added" && entry.movedFrom != null -> VcsFileStatus.MOVED
            entry.item == "added" -> VcsFileStatus.ADDED
            entry.item == "deleted" || entry.item == "missing" -> VcsFileStatus.DELETED
            else -> VcsFileStatus.MODIFIED
        }
    }

    private fun classifySvnConflict(
        rootPath: String,
        clientExe: String,
        entry: SvnStatusEntry,
        abs: Path
    ): Pair<VcsConflictType, String> {
        if (entry.treeConflicted) {
            val infoOut = runSvn(
                rootPath,
                listOf("info", "--xml", "--non-interactive", escapeSvnPegPath(entry.relativePath)),
                clientExe
            )
            var treeDetail = "树冲突（涉及删除、移动或目录结构变更）: ${entry.relativePath}"
            if (infoOut.exitCode == 0 && infoOut.stdout.isNotBlank()) {
                val doc = parseXml(infoOut.stdout)
                val tcElem = firstElementByTag(doc, "tree-conflict")
                if (tcElem != null) {
                    val action = tcElem.getAttribute("action")
                    val reason = tcElem.getAttribute("reason")
                    val kind = tcElem.getAttribute("kind")
                    treeDetail = "树冲突 ($kind, action=$action, reason=$reason): ${entry.relativePath}"
                }
            }
            return VcsConflictType.TREE to treeDetail
        }

        val mimeOut = runSvn(
            rootPath,
            listOf("propget", "svn:mime-type", "--non-interactive", escapeSvnPegPath(entry.relativePath)),
            clientExe
        )
        val mime = if (mimeOut.exitCode == 0) mimeOut.stdout.trim().lowercase() else ""
        if (mime.isNotEmpty() && !mime.startsWith("text/") && mime !in BINARY_TEXT_MIME_EXCEPTIONS) {
            return VcsConflictType.BINARY to "二进制文件冲突 (svn:mime-type=$mime): ${entry.relativePath}"
        }
        if (Files.isRegularFile(abs) && VcsPathUtils.isLikelyBinaryFile(abs)) {
            return VcsConflictType.BINARY to "二进制文件冲突（工作区包含二进制字节）: ${entry.relativePath}"
        }
        val (_, oursPath, theirsPath) = findSiblingConflictArtifacts(abs)
        if ((oursPath != null && VcsPathUtils.isLikelyBinaryFile(oursPath)) ||
            (theirsPath != null && VcsPathUtils.isLikelyBinaryFile(theirsPath))
        ) {
            return VcsConflictType.BINARY to "二进制文件冲突（冲突副本包含二进制字节）: ${entry.relativePath}"
        }
        return VcsConflictType.TEXT to "SVN 文本冲突: ${entry.relativePath}"
    }

    private fun findFirstConflictArtifactPath(
        rootPath: String,
        parentDir: Path?,
        doc: Document,
        tagNames: List<String>
    ): Path? {
        for (tag in tagNames) {
            val raw = firstTextByTag(doc, tag)?.trim()
            if (raw.isNullOrEmpty()) continue
            val candidate = resolveArtifactPath(rootPath, parentDir, raw)
            if (candidate != null && Files.isRegularFile(candidate)) {
                return candidate
            }
        }
        return null
    }

    private fun resolveArtifactPath(rootPath: String, parentDir: Path?, raw: String): Path? {
        val p = runCatching { java.nio.file.Paths.get(raw) }.getOrNull() ?: return null
        if (p.isAbsolute && Files.isRegularFile(p)) {
            return p.normalize()
        }
        if (parentDir != null) {
            val sibling = parentDir.resolve(raw).normalize()
            if (Files.isRegularFile(sibling)) {
                return sibling
            }
        }
        val fromRoot = java.nio.file.Paths.get(rootPath).resolve(raw).normalize()
        return if (Files.isRegularFile(fromRoot)) fromRoot else null
    }

    private fun findSiblingConflictArtifacts(abs: Path): Triple<Path?, Path?, Path?> {
        val parent = abs.parent ?: return Triple(null, null, null)
        if (!Files.isDirectory(parent)) {
            return Triple(null, null, null)
        }
        val baseName = abs.fileName.toString()
        val prefix = "$baseName."

        var oursPath: Path? = null
        var mergeLeftPath: Path? = null
        var mergeRightPath: Path? = null
        val revCandidates = ArrayList<Pair<Long, Path>>()

        Files.list(parent).use { stream ->
            stream.forEach { sibling ->
                if (!Files.isRegularFile(sibling)) return@forEach
                val name = sibling.fileName.toString()
                if (!name.startsWith(prefix)) return@forEach
                val suffix = name.removePrefix(baseName)
                when {
                    suffix == ".mine" || suffix == ".working" -> {
                        if (oursPath == null || suffix == ".mine") {
                            oursPath = sibling
                        }
                    }
                    MERGE_LEFT_REGEX.matches(suffix) -> mergeLeftPath = sibling
                    MERGE_RIGHT_REGEX.matches(suffix) -> mergeRightPath = sibling
                    else -> {
                        val revMatch = REV_SUFFIX_REGEX.matchEntire(suffix)
                        if (revMatch != null) {
                            val rev = revMatch.groupValues[1].toLongOrNull() ?: 0L
                            revCandidates.add(rev to sibling)
                        }
                    }
                }
            }
        }

        val sortedRevs = revCandidates.sortedBy { it.first }
        val basePath = mergeLeftPath ?: sortedRevs.firstOrNull()?.second
        val theirsPath = mergeRightPath ?: if (sortedRevs.size >= 2) sortedRevs.last().second else null
        return Triple(basePath, oursPath, theirsPath)
    }
}
