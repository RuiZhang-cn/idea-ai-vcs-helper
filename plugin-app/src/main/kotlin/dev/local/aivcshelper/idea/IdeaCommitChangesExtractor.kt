package dev.local.aivcshelper.idea

import com.intellij.openapi.diff.impl.patch.FilePatch
import com.intellij.openapi.diff.impl.patch.IdeaTextPatchBuilder
import com.intellij.openapi.diff.impl.patch.TextFilePatch
import com.intellij.openapi.diff.impl.patch.UnifiedDiffWriter
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangesUtil
import com.intellij.openapi.vcs.changes.CommitContext
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsFileStatus
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.spi.CancellationHandle
import dev.local.aivcshelper.spi.NoopCancellationHandle
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

internal data class ExtractedIdeaCommitChanges(
    val vcsType: VcsType,
    val rootPath: String,
    val files: List<VcsChangedFile>
)

/**
 * Extracts checked [Change] items and checked unversioned [FilePath] items directly from
 * IntelliJ IDEA's Commit UI along with unified diffs (without running external CLI scans).
 */
internal object IdeaCommitChangesExtractor {

    fun extract(
        project: Project,
        includedChanges: List<Change>,
        includedUnversionedFiles: List<FilePath>,
        cancellation: CancellationHandle = NoopCancellationHandle
    ): ExtractedIdeaCommitChanges {
        cancellation.checkCancelled()
        val fileChanges = includedChanges.filter { !ChangesUtil.getFilePath(it).isDirectory }
        val fileUnversioned = includedUnversionedFiles.filter { !it.isDirectory }
        val vcsType = resolveVcsType(project, fileChanges, fileUnversioned)
        val baseDir = resolveBaseDir(project, fileChanges, fileUnversioned)
        val rootPathStr = baseDir?.toString()?.replace('\\', '/') ?: project.basePath?.replace('\\', '/').orEmpty()

        if (fileChanges.isEmpty() && fileUnversioned.isEmpty()) {
            return ExtractedIdeaCommitChanges(vcsType = vcsType, rootPath = rootPathStr, files = emptyList())
        }

        val patchLookup = buildPatchLookup(project, fileChanges, baseDir)
        val results = ArrayList<VcsChangedFile>(fileChanges.size + fileUnversioned.size)
        val seenRelPaths = HashSet<String>()

        for (change in fileChanges) {
            cancellation.checkCancelled()
            val afterFp = change.afterRevision?.file
            val beforeFp = change.beforeRevision?.file
            val primaryFp = afterFp ?: beforeFp ?: continue
            val primaryNio = runCatching { primaryFp.ioFile.toPath().toAbsolutePath().normalize() }.getOrNull() ?: continue
            val relPath = relativizePath(baseDir, primaryNio)
            if (relPath.isBlank() || !seenRelPaths.add(relPath)) {
                continue
            }

            val status = mapChangeType(change.type, change.isRenamed)
            val oldRelPath = if (beforeFp != null && afterFp != null) {
                val beforeNio = runCatching { beforeFp.ioFile.toPath().toAbsolutePath().normalize() }.getOrNull()
                val beforeRel = beforeNio?.let { relativizePath(baseDir, it) }
                if (!beforeRel.isNullOrBlank() && beforeRel != relPath) beforeRel else null
            } else {
                null
            }

            val patchEntry = lookupPatch(patchLookup, relPath, oldRelPath)
            val isBinary = IdeaTextPatchBuilder.isBinaryRevision(change.beforeRevision) ||
                IdeaTextPatchBuilder.isBinaryRevision(change.afterRevision) ||
                (patchEntry?.isBinary == true) ||
                (Files.isRegularFile(primaryNio) && isBinaryFile(primaryNio, primaryFp.name))

            val diffText = if (isBinary) {
                "Binary file (${status.name}): $relPath"
            } else {
                val builtPatch = patchEntry?.unifiedDiff?.takeIf { it.isNotBlank() }
                builtPatch ?: buildFallbackTextDiff(
                    relativePath = relPath,
                    status = status,
                    beforeContent = runCatching { change.beforeRevision?.content }.getOrNull(),
                    afterContent = runCatching { change.afterRevision?.content }.getOrNull()
                )
            }

            results.add(
                VcsChangedFile(
                    rootPath = rootPathStr,
                    relativePath = relPath,
                    absolutePath = primaryNio.toString().replace('\\', '/'),
                    status = status,
                    oldRelativePath = oldRelPath,
                    diffText = diffText,
                    isBinary = isBinary
                )
            )
        }

        for (fp in fileUnversioned) {
            cancellation.checkCancelled()
            val nioPath = runCatching { fp.ioFile.toPath().toAbsolutePath().normalize() }.getOrNull() ?: continue
            if (!Files.isRegularFile(nioPath)) {
                continue
            }
            val relPath = relativizePath(baseDir, nioPath)
            if (relPath.isBlank() || !seenRelPaths.add(relPath)) {
                continue
            }
            val isBinary = isBinaryFile(nioPath, fp.name)
            val diffText = if (isBinary) {
                "Binary file (ADDED): $relPath"
            } else {
                buildAddedFileDiffPreview(relPath, nioPath)
            }
            results.add(
                VcsChangedFile(
                    rootPath = rootPathStr,
                    relativePath = relPath,
                    absolutePath = nioPath.toString().replace('\\', '/'),
                    status = VcsFileStatus.ADDED,
                    oldRelativePath = null,
                    diffText = diffText,
                    isBinary = isBinary
                )
            )
        }

        return ExtractedIdeaCommitChanges(
            vcsType = vcsType,
            rootPath = rootPathStr,
            files = results.sortedBy { it.relativePath }
        )
    }

    internal fun mapChangeType(type: Change.Type, isRenamed: Boolean): VcsFileStatus {
        return when (type) {
            Change.Type.NEW -> VcsFileStatus.ADDED
            Change.Type.DELETED -> VcsFileStatus.DELETED
            Change.Type.MOVED -> if (isRenamed) VcsFileStatus.RENAMED else VcsFileStatus.MOVED
            Change.Type.MODIFICATION -> VcsFileStatus.MODIFIED
        }
    }

    internal fun relativizePath(baseDir: Path?, targetPath: Path): String {
        val normTarget = targetPath.toAbsolutePath().normalize()
        if (baseDir != null) {
            val normBase = baseDir.toAbsolutePath().normalize()
            if (normTarget.startsWith(normBase)) {
                val rel = normBase.relativize(normTarget).toString().replace('\\', '/')
                if (rel.isNotEmpty()) {
                    return rel
                }
            }
        }
        return normTarget.fileName?.toString()?.replace('\\', '/')
            ?: normTarget.toString().replace('\\', '/')
    }

    internal fun buildAddedFileDiffPreview(
        relativePath: String,
        file: Path,
        maxLines: Int = DEFAULT_FALLBACK_MAX_LINES,
        maxChars: Int = DEFAULT_FALLBACK_MAX_CHARS
    ): String {
        if (!Files.isRegularFile(file)) {
            return ""
        }
        val bytes = runCatching { Files.readAllBytes(file) }.getOrNull() ?: return ""
        if (hasNulBytes(bytes)) {
            return "Binary file (ADDED): $relativePath"
        }
        val slice = if (bytes.size > maxChars * 4) bytes.copyOf(maxChars * 4) else bytes
        val text = String(slice, StandardCharsets.UTF_8)
        return formatSingleSideLinesDiff(
            relativePath = relativePath,
            isAdded = true,
            rawText = text,
            maxLines = maxLines,
            maxChars = maxChars
        )
    }

    internal fun buildFallbackTextDiff(
        relativePath: String,
        status: VcsFileStatus,
        beforeContent: String?,
        afterContent: String?,
        maxLines: Int = DEFAULT_FALLBACK_MAX_LINES,
        maxChars: Int = DEFAULT_FALLBACK_MAX_CHARS
    ): String {
        return when (status) {
            VcsFileStatus.ADDED -> formatSingleSideLinesDiff(
                relativePath = relativePath,
                isAdded = true,
                rawText = afterContent.orEmpty(),
                maxLines = maxLines,
                maxChars = maxChars
            )
            VcsFileStatus.DELETED -> formatSingleSideLinesDiff(
                relativePath = relativePath,
                isAdded = false,
                rawText = beforeContent.orEmpty(),
                maxLines = maxLines,
                maxChars = maxChars
            )
            else -> {
                val beforeLines = normalizeTextLines(beforeContent.orEmpty())
                val afterLines = normalizeTextLines(afterContent.orEmpty())
                if (beforeLines.isEmpty() && afterLines.isEmpty()) {
                    return "--- a/$relativePath\n+++ b/$relativePath\n"
                }
                val sb = StringBuilder()
                sb.append("--- a/").append(relativePath).append('\n')
                sb.append("+++ b/").append(relativePath).append('\n')
                sb.append("@@ -1,").append(beforeLines.size).append(" +1,").append(afterLines.size).append(" @@\n")
                var remainingLines = maxLines
                for (line in beforeLines) {
                    if (remainingLines <= 0 || sb.length >= maxChars) {
                        sb.append("\\ ... preview truncated ...\n")
                        return sb.toString().take(maxChars)
                    }
                    sb.append('-').append(line).append('\n')
                    remainingLines--
                }
                for (line in afterLines) {
                    if (remainingLines <= 0 || sb.length >= maxChars) {
                        sb.append("\\ ... preview truncated ...\n")
                        return sb.toString().take(maxChars)
                    }
                    sb.append('+').append(line).append('\n')
                    remainingLines--
                }
                sb.toString().take(maxChars)
            }
        }
    }

    private fun formatSingleSideLinesDiff(
        relativePath: String,
        isAdded: Boolean,
        rawText: String,
        maxLines: Int,
        maxChars: Int
    ): String {
        val lines = normalizeTextLines(rawText)
        val header = if (isAdded) {
            "--- /dev/null\n+++ b/$relativePath\n@@ -0,0 +1,${lines.size} @@\n"
        } else {
            "--- a/$relativePath\n+++ /dev/null\n@@ -1,${lines.size} +0,0 @@\n"
        }
        val prefix = if (isAdded) '+' else '-'
        val sb = StringBuilder(header)
        var truncated = false
        for ((idx, line) in lines.withIndex()) {
            if (idx >= maxLines || sb.length + line.length + 2 > maxChars) {
                truncated = true
                break
            }
            sb.append(prefix).append(line).append('\n')
        }
        if (truncated) {
            sb.append("\\ ... preview truncated ...\n")
        }
        return sb.toString()
    }

    private fun normalizeTextLines(rawText: String): List<String> {
        if (rawText.isEmpty()) return emptyList()
        val raw = rawText.replace("\r\n", "\n").split('\n')
        return if (raw.isNotEmpty() && raw.last().isEmpty()) raw.dropLast(1) else raw
    }

    private data class PatchEntry(val isBinary: Boolean, val unifiedDiff: String)

    private fun buildPatchLookup(
        project: Project,
        fileChanges: List<Change>,
        baseDir: Path?
    ): Map<String, PatchEntry> {
        if (fileChanges.isEmpty() || baseDir == null) {
            return emptyMap()
        }
        val patches: List<FilePatch> = runCatching {
            IdeaTextPatchBuilder.buildPatch(project, fileChanges, baseDir, false)
        }.getOrNull().orEmpty()
        if (patches.isEmpty()) {
            return emptyMap()
        }
        val map = LinkedHashMap<String, PatchEntry>(patches.size * 2)
        val commitContext = CommitContext()
        for (patch in patches) {
            val isText = patch is TextFilePatch
            val diffText = if (isText) {
                runCatching {
                    val writer = StringWriter()
                    UnifiedDiffWriter.write(project, listOf(patch), writer, "\n", commitContext)
                    writer.toString()
                }.getOrDefault("")
            } else {
                ""
            }
            val entry = PatchEntry(isBinary = !isText, unifiedDiff = diffText)
            for (candidate in listOfNotNull(patch.afterName, patch.beforeName)) {
                val clean = candidate.replace('\\', '/').trimStart('/')
                if (clean.isNotEmpty()) {
                    map.putIfAbsent(clean, entry)
                    map.putIfAbsent(clean.lowercase(), entry)
                }
            }
        }
        return map
    }

    private fun lookupPatch(
        patchLookup: Map<String, PatchEntry>,
        relPath: String,
        oldRelPath: String?
    ): PatchEntry? {
        return patchLookup[relPath]
            ?: patchLookup[relPath.lowercase()]
            ?: oldRelPath?.let { patchLookup[it] ?: patchLookup[it.lowercase()] }
    }

    private fun resolveVcsType(
        project: Project,
        fileChanges: List<Change>,
        fileUnversioned: List<FilePath>
    ): VcsType {
        val affected = runCatching { ChangesUtil.getAffectedVcses(fileChanges, project) }.getOrNull().orEmpty()
        for (vcs in affected) {
            mapVcsName(vcs.name)?.let { return it }
        }
        val vcsManager = runCatching { ProjectLevelVcsManager.getInstance(project) }.getOrNull()
        if (vcsManager != null) {
            for (fp in fileUnversioned) {
                val vcs = runCatching { vcsManager.getVcsFor(fp) }.getOrNull()
                if (vcs != null) {
                    mapVcsName(vcs.name)?.let { return it }
                }
            }
            for (vcs in vcsManager.getAllActiveVcss()) {
                mapVcsName(vcs.name)?.let { return it }
            }
        }
        return VcsType.UNKNOWN
    }

    private fun mapVcsName(name: String): VcsType? {
        val lower = name.trim().lowercase()
        return when {
            lower == "git" -> VcsType.GIT
            lower == "svn" || lower.contains("subversion") -> VcsType.SVN
            else -> null
        }
    }

    private fun resolveBaseDir(
        project: Project,
        fileChanges: List<Change>,
        fileUnversioned: List<FilePath>
    ): Path? {
        project.basePath?.takeIf { it.isNotBlank() }?.let { base ->
            runCatching { Paths.get(base).toAbsolutePath().normalize() }.getOrNull()?.let { return it }
        }
        if (fileChanges.isNotEmpty()) {
            runCatching { ChangesUtil.findCommonAncestor(fileChanges)?.toPath()?.toAbsolutePath()?.normalize() }
                .getOrNull()
                ?.let { return it }
        }
        val firstUnv = fileUnversioned.firstOrNull()
        return firstUnv?.let { runCatching { it.ioFile.toPath().toAbsolutePath().normalize().parent }.getOrNull() }
    }

    private fun isBinaryFile(path: Path, fileName: String): Boolean {
        val typeBinary = runCatching {
            FileTypeRegistry.getInstance().getFileTypeByFileName(fileName).isBinary
        }.getOrDefault(false)
        if (typeBinary) return true
        val head = runCatching {
            Files.newInputStream(path).use { input ->
                val buf = ByteArray(8192)
                val read = input.read(buf)
                if (read <= 0) ByteArray(0) else buf.copyOf(read)
            }
        }.getOrDefault(ByteArray(0))
        return hasNulBytes(head)
    }

    private fun hasNulBytes(bytes: ByteArray): Boolean {
        val limit = minOf(bytes.size, 8192)
        for (i in 0 until limit) {
            if (bytes[i] == 0.toByte()) return true
        }
        return false
    }

    private const val DEFAULT_FALLBACK_MAX_LINES = 200
    private const val DEFAULT_FALLBACK_MAX_CHARS = 16_000
}
