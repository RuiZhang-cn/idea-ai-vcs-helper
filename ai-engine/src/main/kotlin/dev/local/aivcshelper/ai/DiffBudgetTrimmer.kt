package dev.local.aivcshelper.ai

import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsFileStatus

data class TrimmedFileDiff(
    val relativePath: String,
    val status: VcsFileStatus,
    val oldRelativePath: String? = null,
    val isBinary: Boolean = false,
    val skippedDiffReason: String? = null,
    val addedLines: Int = 0,
    val removedLines: Int = 0,
    val diffSnippet: String = "",
    val truncated: Boolean = false
)

data class DiffTrimResult(
    val files: List<TrimmedFileDiff>,
    val omittedDiffPaths: List<String>,
    val warnings: List<String>,
    val totalChars: Int,
    val requiresTwoStageGrouping: Boolean
)

class DiffBudgetTrimmer(
    val maxTotalChars: Int = DEFAULT_MAX_TOTAL_CHARS,
    val maxPerFileChars: Int = DEFAULT_MAX_PER_FILE_CHARS,
    val twoStageCharThreshold: Int = DEFAULT_TWO_STAGE_CHARS,
    val twoStageFileThreshold: Int = DEFAULT_TWO_STAGE_FILES
) {
    init {
        require(maxTotalChars > 0) { "maxTotalChars must be > 0" }
        require(maxPerFileChars > 0) { "maxPerFileChars must be > 0" }
        require(twoStageCharThreshold > 0) { "twoStageCharThreshold must be > 0" }
        require(twoStageFileThreshold > 0) { "twoStageFileThreshold must be > 0" }
    }

    fun shouldOmitDiff(file: VcsChangedFile): String? {
        val normalizedPath = normalizeRelativePath(file.relativePath)
        val lowerPath = normalizedPath.lowercase()
        val fileName = lowerPath.substringAfterLast('/')

        if (file.isBinary ||
            BINARY_EXTENSIONS.any { lowerPath.endsWith(it) } ||
            file.diffText.contains('\u0000') ||
            file.diffText.contains("Binary files ", ignoreCase = false) ||
            file.diffText.contains("GIT binary patch", ignoreCase = false)
        ) {
            return "二进制文件"
        }

        if (fileName in LOCK_FILE_NAMES) {
            return "锁文件"
        }

        val segments = lowerPath.split('/')
        if (segments.dropLast(1).any { it in IGNORED_DIR_SEGMENTS } ||
            ARTIFACT_EXTENSIONS.any { lowerPath.endsWith(it) }
        ) {
            return "编译或构建产物"
        }

        return null
    }

    fun trim(changes: List<VcsChangedFile>): DiffTrimResult {
        if (changes.isEmpty()) {
            return DiffTrimResult(
                files = emptyList(),
                omittedDiffPaths = emptyList(),
                warnings = emptyList(),
                totalChars = 0,
                requiresTwoStageGrouping = false
            )
        }

        val normalizedEntries = changes.mapIndexed { index, file ->
            val path = normalizeRelativePath(file.relativePath)
            val omitReason = shouldOmitDiff(file)
            val (added, removed) = if (omitReason == null) countAddedRemoved(file.diffText) else (0 to 0)
            IndexedFileEntry(
                index = index,
                file = file,
                normalizedPath = path,
                omitReason = omitReason,
                added = added,
                removed = removed
            )
        }

        val rawEligibleChars = normalizedEntries
            .filter { it.omitReason == null }
            .sumOf { it.file.diffText.length }

        val requiresTwoStage = normalizedEntries.size > twoStageFileThreshold ||
            rawEligibleChars > twoStageCharThreshold

        val resultSlots = arrayOfNulls<TrimmedFileDiff>(normalizedEntries.size)
        val omittedDiffPaths = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        val eligibleEntries = mutableListOf<IndexedFileEntry>()
        for (entry in normalizedEntries) {
            if (entry.omitReason != null) {
                omittedDiffPaths.add(entry.normalizedPath)
                warnings.add("已省略 ${entry.normalizedPath} 的详细 Diff（${entry.omitReason}）")
                resultSlots[entry.index] = TrimmedFileDiff(
                    relativePath = entry.normalizedPath,
                    status = entry.file.status,
                    oldRelativePath = entry.file.oldRelativePath?.let(::normalizeRelativePath),
                    isBinary = entry.file.isBinary || entry.omitReason == "二进制文件",
                    skippedDiffReason = entry.omitReason,
                    addedLines = 0,
                    removedLines = 0,
                    diffSnippet = "",
                    truncated = entry.file.diffText.isNotEmpty()
                )
            } else {
                eligibleEntries.add(entry)
            }
        }

        // Allocate smallest diffs first so small files stay untruncated and surplus flows to larger diffs.
        val sortedByLength = eligibleEntries.sortedWith(
            compareBy<IndexedFileEntry> { it.file.diffText.length }.thenBy { it.index }
        )

        var remainingBudget = maxTotalChars
        var remainingEligible = sortedByLength.size
        val truncatedPaths = mutableListOf<String>()

        for (entry in sortedByLength) {
            val rawDiff = entry.file.diffText
            val (snippet, wasTruncated) = if (rawDiff.isEmpty()) {
                "" to false
            } else if (remainingBudget <= 0) {
                "" to true
            } else {
                val fairShare = maxOf(1, remainingBudget / remainingEligible)
                val fileBudget = minOf(maxPerFileChars, remainingBudget, fairShare)
                trimDiffText(rawDiff, entry.added, entry.removed, fileBudget)
            }

            if (wasTruncated) {
                truncatedPaths.add(entry.normalizedPath)
            }

            remainingBudget = maxOf(0, remainingBudget - snippet.length)
            remainingEligible--

            resultSlots[entry.index] = TrimmedFileDiff(
                relativePath = entry.normalizedPath,
                status = entry.file.status,
                oldRelativePath = entry.file.oldRelativePath?.let(::normalizeRelativePath),
                isBinary = entry.file.isBinary,
                skippedDiffReason = null,
                addedLines = entry.added,
                removedLines = entry.removed,
                diffSnippet = snippet,
                truncated = wasTruncated
            )
        }

        if (truncatedPaths.isNotEmpty()) {
            warnings.add(
                "部分文件的 Diff 超出预算已裁剪保留统计与关键片段（${truncatedPaths.size} 个）"
            )
        }

        val finalFiles = resultSlots.map { it!! }
        val totalChars = finalFiles.sumOf { it.diffSnippet.length }

        return DiffTrimResult(
            files = finalFiles,
            omittedDiffPaths = omittedDiffPaths,
            warnings = warnings,
            totalChars = totalChars,
            requiresTwoStageGrouping = requiresTwoStage
        )
    }

    fun renderForPrompt(result: DiffTrimResult): String {
        return renderBatchForPrompt(result.files)
    }

    fun renderBatchForPrompt(batch: List<TrimmedFileDiff>): String {
        if (batch.isEmpty()) return ""
        val sb = StringBuilder()
        for (item in batch) {
            sb.append("### [").append(item.status.name).append("] ").append(item.relativePath)
            if (!item.oldRelativePath.isNullOrBlank()) {
                sb.append(" (from ").append(item.oldRelativePath).append(')')
            }
            if (item.skippedDiffReason != null) {
                sb.append(" (已省略详细 Diff: ").append(item.skippedDiffReason).append(")\n\n")
                continue
            }
            sb.append(" (+").append(item.addedLines).append("/-").append(item.removedLines).append(")")
            if (item.truncated) {
                sb.append(" [已裁剪]")
            }
            sb.append('\n')
            if (item.diffSnippet.isNotBlank()) {
                sb.append("```diff\n")
                sb.append(item.diffSnippet)
                if (!item.diffSnippet.endsWith('\n')) {
                    sb.append('\n')
                }
                sb.append("```\n\n")
            } else {
                sb.append("(无详细文本 Diff)\n\n")
            }
        }
        return sb.toString()
    }

    fun splitIntoStageOneBatches(
        result: DiffTrimResult,
        maxBatchChars: Int = maxOf(2000, maxTotalChars / 2),
        maxFilesPerBatch: Int = 15
    ): List<List<TrimmedFileDiff>> {
        if (result.files.isEmpty()) return emptyList()
        val effectiveMaxFiles = maxOf(1, maxFilesPerBatch)
        val effectiveMaxChars = maxOf(500, maxBatchChars)

        val sorted = result.files.sortedWith(
            compareBy<TrimmedFileDiff> { it.relativePath.substringBefore('/', "") }
                .thenBy { it.relativePath }
        )

        val batches = mutableListOf<List<TrimmedFileDiff>>()
        var currentBatch = mutableListOf<TrimmedFileDiff>()
        var currentChars = 0

        for (file in sorted) {
            val itemChars = file.relativePath.length + file.diffSnippet.length + 120
            val exceedsFileLimit = currentBatch.size >= effectiveMaxFiles
            val exceedsCharLimit = currentBatch.isNotEmpty() && currentChars + itemChars > effectiveMaxChars
            if (exceedsFileLimit || exceedsCharLimit) {
                batches.add(currentBatch)
                currentBatch = mutableListOf()
                currentChars = 0
            }
            currentBatch.add(file)
            currentChars += itemChars
        }
        if (currentBatch.isNotEmpty()) {
            batches.add(currentBatch)
        }
        return batches
    }

    private fun trimDiffText(
        rawDiff: String,
        added: Int,
        removed: Int,
        budget: Int
    ): Pair<String, Boolean> {
        if (rawDiff.length <= budget) {
            return rawDiff to false
        }
        if (budget <= 0) {
            return "" to true
        }

        val lines = rawDiff.lines()
        val headerLines = mutableListOf<String>()
        val keyLines = mutableListOf<String>()
        var contextBudgetAfterChange = 0

        for (line in lines) {
            val isMetaHeader = line.startsWith("diff --git ") ||
                line.startsWith("Index: ") ||
                line.startsWith("--- ") ||
                line.startsWith("+++ ")
            if (isMetaHeader && headerLines.size < 4) {
                headerLines.add(line)
                continue
            }
            val isHunk = line.startsWith("@@")
            val isChange = (line.startsWith("+") && !line.startsWith("+++")) ||
                (line.startsWith("-") && !line.startsWith("---"))
            if (isHunk || isChange) {
                keyLines.add(line)
                contextBudgetAfterChange = 1
            } else if (contextBudgetAfterChange > 0 && line.isNotBlank()) {
                keyLines.add(line)
                contextBudgetAfterChange--
            }
        }

        val statsHeader = "@@ diff-stats: +$added -$removed @@"
        val compacted = buildString {
            append(statsHeader).append('\n')
            for (h in headerLines) {
                append(h).append('\n')
            }
            val bodyLines = if (keyLines.isNotEmpty()) keyLines else lines
            for (k in bodyLines) {
                append(k).append('\n')
            }
        }.trimEnd()

        if (compacted.length <= budget) {
            return compacted to true
        }

        val marker = "\n... [diff truncated] ...\n"
        if (budget <= marker.length + 16) {
            return compacted.take(budget) to true
        }

        val available = budget - marker.length
        val headLen = (available * 65) / 100
        val tailLen = available - headLen
        val clamped = compacted.take(headLen) + marker + compacted.takeLast(tailLen)
        return clamped.take(budget) to true
    }

    private fun countAddedRemoved(diffText: String): Pair<Int, Int> {
        if (diffText.isEmpty()) return 0 to 0
        var added = 0
        var removed = 0
        for (line in diffText.lineSequence()) {
            if (line.startsWith("+") && !line.startsWith("+++")) {
                added++
            } else if (line.startsWith("-") && !line.startsWith("---")) {
                removed++
            }
        }
        return added to removed
    }

    private data class IndexedFileEntry(
        val index: Int,
        val file: VcsChangedFile,
        val normalizedPath: String,
        val omitReason: String?,
        val added: Int,
        val removed: Int
    )

    companion object {
        const val DEFAULT_MAX_TOTAL_CHARS = 24_000
        const val DEFAULT_MAX_PER_FILE_CHARS = 4_000
        const val DEFAULT_TWO_STAGE_CHARS = 32_000
        const val DEFAULT_TWO_STAGE_FILES = 25

        private val LOCK_FILE_NAMES = setOf(
            "package-lock.json",
            "yarn.lock",
            "pnpm-lock.yaml",
            "composer.lock",
            "cargo.lock",
            "gemfile.lock",
            "poetry.lock",
            "pipfile.lock",
            "go.sum",
            "gradle.lockfile",
            "flake.lock",
            "podfile.lock",
            "pubspec.lock",
            "bun.lockb",
            "bun.lock",
            "npm-shrinkwrap.json",
            "shrinkwrap.json"
        )

        private val IGNORED_DIR_SEGMENTS = setOf(
            "target",
            "build",
            "dist",
            "out",
            ".gradle",
            "node_modules",
            "__pycache__"
        )

        private val ARTIFACT_EXTENSIONS = setOf(
            ".class", ".jar", ".war", ".ear", ".pyc", ".pyo",
            ".o", ".obj", ".so", ".dll", ".exe", ".dylib",
            ".min.js", ".min.css", ".map"
        )

        private val BINARY_EXTENSIONS = setOf(
            ".png", ".jpg", ".jpeg", ".gif", ".bmp", ".ico", ".webp",
            ".pdf", ".zip", ".tar", ".gz", ".7z", ".rar",
            ".woff", ".woff2", ".ttf", ".otf", ".eot",
            ".mp3", ".mp4", ".mov", ".avi",
            ".sqlite", ".db", ".xlsx", ".docx", ".pptx"
        )
    }
}
