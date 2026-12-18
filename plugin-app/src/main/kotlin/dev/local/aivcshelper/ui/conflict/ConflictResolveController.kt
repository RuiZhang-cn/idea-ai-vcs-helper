package dev.local.aivcshelper.ui.conflict

import dev.local.aivcshelper.ai.DefaultConflictAiResolver
import dev.local.aivcshelper.idea.ConflictSyntaxChecker
import dev.local.aivcshelper.model.AiConflictResult
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.ConflictChoice
import dev.local.aivcshelper.model.ConflictResolutionStatus
import dev.local.aivcshelper.model.ThreeWayContent
import dev.local.aivcshelper.model.VcsConflictFile
import dev.local.aivcshelper.model.VcsConflictType
import dev.local.aivcshelper.spi.CancellationHandle
import dev.local.aivcshelper.spi.ConflictAiResolver
import dev.local.aivcshelper.spi.NoopCancellationHandle
import dev.local.aivcshelper.spi.VcsService

enum class ConflictUserAction {
    KEEP_OURS,
    KEEP_THEIRS,
    OPEN_IDEA_THREE_WAY_MERGE,
    RETRY_WITH_USER_HINT,
    SKIP_MANUAL
}

enum class ConflictItemResolutionState {
    PENDING_ANALYSIS,
    ANALYZING,
    READY_TO_APPLY,
    NEEDS_DECISION,
    APPLIED,
    SKIPPED
}

data class ConflictWorkItem(
    val conflictFile: VcsConflictFile,
    val threeWayContent: ThreeWayContent? = null,
    val aiResult: AiConflictResult? = null,
    val state: ConflictItemResolutionState = ConflictItemResolutionState.PENDING_ANALYSIS,
    val markerGatePassed: Boolean? = null,
    val syntaxGatePassed: Boolean? = null,
    val statusReason: String = "",
    val availableActions: List<ConflictUserAction> = emptyList()
)

data class ConflictSessionSnapshot(
    val rootPath: String = "",
    val scopePaths: List<String> = emptyList(),
    val items: List<ConflictWorkItem> = emptyList()
)

/**
 * Pure workflow controller for 3-way conflict scanning, BINARY/TREE short-circuiting,
 * double safety gates (conflict markers + PSI syntax), confirmation-gated apply,
 * and 5 explicit user fallback choices.
 */
class ConflictResolveController(
    private val vcsService: VcsService,
    private val conflictAiResolver: ConflictAiResolver,
    private val syntaxChecker: ConflictSyntaxChecker,
    private val onAfterResolved: (rootPath: String) -> Unit = {},
    private val onSnapshotChanged: ((ConflictSessionSnapshot) -> Unit)? = null
) {

    private val lock = Any()
    private var snapshot = ConflictSessionSnapshot()

    fun getSnapshot(): ConflictSessionSnapshot = synchronized(lock) { snapshot }

    fun scanConflicts(rootPath: String, scopePaths: List<String>): List<ConflictWorkItem> {
        val conflicts = vcsService.listConflicts(rootPath, scopePaths)
        val initialItems = conflicts.map { conflict ->
            ConflictWorkItem(
                conflictFile = conflict,
                state = ConflictItemResolutionState.PENDING_ANALYSIS,
                statusReason = conflict.description.ifBlank { "等待分析" }
            )
        }
        val next = ConflictSessionSnapshot(
            rootPath = rootPath,
            scopePaths = scopePaths.toList(),
            items = initialItems
        )
        publishSnapshot(next)
        return initialItems
    }

    fun analyzeAll(
        profile: AiProfile?,
        apiKey: String?,
        cancellation: CancellationHandle = NoopCancellationHandle
    ): List<ConflictWorkItem> {
        val currentPaths = getSnapshot().items.map { it.conflictFile.relativePath }
        for (rel in currentPaths) {
            cancellation.checkCancelled()
            analyzeItem(rel, userHint = null, profile = profile, apiKey = apiKey, cancellation = cancellation)
        }
        return getSnapshot().items
    }

    fun analyzeItem(
        relativePath: String,
        userHint: String?,
        profile: AiProfile?,
        apiKey: String?,
        cancellation: CancellationHandle = NoopCancellationHandle
    ): ConflictWorkItem? {
        cancellation.checkCancelled()
        val currentRoot = getSnapshot().rootPath
        val targetItem = getSnapshot().items.firstOrNull {
            normalizePath(it.conflictFile.relativePath) == normalizePath(relativePath)
        } ?: return null

        val conflict = targetItem.conflictFile
        if (conflict.conflictType == VcsConflictType.BINARY || conflict.conflictType == VcsConflictType.TREE) {
            val reason = when (conflict.conflictType) {
                VcsConflictType.BINARY ->
                    conflict.description.ifBlank { "二进制文件不支持文本级自动合并，已跳过 AI 分析。" }
                VcsConflictType.TREE ->
                    conflict.description.ifBlank { "树冲突涉及文件删除、移动或重命名，无法自动合并，已跳过 AI 分析。" }
                VcsConflictType.TEXT -> ""
            }
            val result = AiConflictResult(
                relativePath = conflict.relativePath,
                status = ConflictResolutionStatus.CANNOT_RESOLVE,
                reason = reason,
                confidence = 0.0,
                mergedContent = null,
                suggestedOptions = DECISION_LABELS
            )
            val updated = targetItem.copy(
                threeWayContent = null,
                aiResult = result,
                state = ConflictItemResolutionState.NEEDS_DECISION,
                markerGatePassed = null,
                syntaxGatePassed = null,
                statusReason = reason,
                availableActions = ALL_FIVE_ACTIONS
            )
            replaceItem(updated)
            return updated
        }

        if (profile == null) {
            val reason = "未配置可用 AI 模型 Profile，请先在 Settings -> Tools -> AI VCS Helper 配置后再试，或使用手动解决方式。"
            val threeWay = runCatching { vcsService.loadThreeWayContent(currentRoot, conflict) }.getOrNull()
            val updated = targetItem.copy(
                threeWayContent = threeWay,
                aiResult = AiConflictResult(
                    relativePath = conflict.relativePath,
                    status = ConflictResolutionStatus.CANNOT_RESOLVE,
                    reason = reason,
                    confidence = 0.0,
                    mergedContent = null,
                    suggestedOptions = DECISION_LABELS
                ),
                state = ConflictItemResolutionState.NEEDS_DECISION,
                markerGatePassed = null,
                syntaxGatePassed = null,
                statusReason = reason,
                availableActions = ALL_FIVE_ACTIONS
            )
            replaceItem(updated)
            return updated
        }

        replaceItem(
            targetItem.copy(
                state = ConflictItemResolutionState.ANALYZING,
                statusReason = "正在读取三方内容并调用 AI 推理..."
            )
        )

        val threeWay = try {
            vcsService.loadThreeWayContent(currentRoot, conflict)
        } catch (e: Exception) {
            val reason = "读取三方冲突内容失败: ${e.message ?: e::class.java.simpleName}"
            val updated = targetItem.copy(
                threeWayContent = null,
                aiResult = AiConflictResult(
                    relativePath = conflict.relativePath,
                    status = ConflictResolutionStatus.CANNOT_RESOLVE,
                    reason = reason,
                    confidence = 0.0,
                    mergedContent = null,
                    suggestedOptions = DECISION_LABELS
                ),
                state = ConflictItemResolutionState.NEEDS_DECISION,
                markerGatePassed = null,
                syntaxGatePassed = null,
                statusReason = reason,
                availableActions = ALL_FIVE_ACTIONS
            )
            replaceItem(updated)
            return updated
        }

        val rawResult = try {
            conflictAiResolver.resolve(
                conflictFile = conflict,
                threeWay = threeWay,
                userHint = userHint,
                profile = profile,
                apiKey = apiKey,
                cancellation = cancellation
            )
        } catch (e: dev.local.aivcshelper.model.AiVcsException) {
            if (e.code == dev.local.aivcshelper.model.AiVcsErrorCode.CANCELLED) throw e
            val reason = "AI 解冲突调用失败: ${e.message}"
            val updated = targetItem.copy(
                threeWayContent = threeWay,
                aiResult = AiConflictResult(
                    relativePath = conflict.relativePath,
                    status = ConflictResolutionStatus.CANNOT_RESOLVE,
                    reason = reason,
                    confidence = 0.0,
                    mergedContent = null,
                    suggestedOptions = DECISION_LABELS
                ),
                state = ConflictItemResolutionState.NEEDS_DECISION,
                markerGatePassed = null,
                syntaxGatePassed = null,
                statusReason = reason,
                availableActions = ALL_FIVE_ACTIONS
            )
            replaceItem(updated)
            return updated
        } catch (e: Exception) {
            val reason = "AI 解冲突调用异常: ${e.message ?: e::class.java.simpleName}"
            val updated = targetItem.copy(
                threeWayContent = threeWay,
                aiResult = AiConflictResult(
                    relativePath = conflict.relativePath,
                    status = ConflictResolutionStatus.CANNOT_RESOLVE,
                    reason = reason,
                    confidence = 0.0,
                    mergedContent = null,
                    suggestedOptions = DECISION_LABELS
                ),
                state = ConflictItemResolutionState.NEEDS_DECISION,
                markerGatePassed = null,
                syntaxGatePassed = null,
                statusReason = reason,
                availableActions = ALL_FIVE_ACTIONS
            )
            replaceItem(updated)
            return updated
        }

        val gatedItem = applyDoubleSafetyGates(targetItem, threeWay, rawResult)
        replaceItem(gatedItem)
        return gatedItem
    }

    fun confirmApplyResolved(relativePath: String): Boolean {
        val currentRoot = getSnapshot().rootPath
        val item = findItem(relativePath) ?: return false
        val ai = item.aiResult ?: return false
        if (item.state != ConflictItemResolutionState.READY_TO_APPLY ||
            ai.status != ConflictResolutionStatus.RESOLVED ||
            ai.mergedContent.isNullOrBlank()
        ) {
            return false
        }

        vcsService.applyConflictChoice(
            rootPath = currentRoot,
            conflictFile = item.conflictFile,
            choice = ConflictChoice.CUSTOM_CONTENT,
            customContent = ai.mergedContent
        )
        runCatching { onAfterResolved(currentRoot) }

        replaceItem(
            item.copy(
                state = ConflictItemResolutionState.APPLIED,
                statusReason = "已确认写入 AI 合并结果并标记为已解决"
            )
        )
        return true
    }

    fun applyAllResolved(): Int {
        val readyPaths = getSnapshot().items
            .filter { it.state == ConflictItemResolutionState.READY_TO_APPLY }
            .map { it.conflictFile.relativePath }
        var appliedCount = 0
        for (path in readyPaths) {
            if (confirmApplyResolved(path)) {
                appliedCount++
            }
        }
        return appliedCount
    }

    fun applyKeepOurs(relativePath: String): Boolean {
        val currentRoot = getSnapshot().rootPath
        val item = findItem(relativePath) ?: return false
        vcsService.applyConflictChoice(
            rootPath = currentRoot,
            conflictFile = item.conflictFile,
            choice = ConflictChoice.USE_OURS,
            customContent = null
        )
        runCatching { onAfterResolved(currentRoot) }
        replaceItem(
            item.copy(
                state = ConflictItemResolutionState.APPLIED,
                statusReason = "已保留本地版本（Ours）并标记已解决"
            )
        )
        return true
    }

    fun applyKeepTheirs(relativePath: String): Boolean {
        val currentRoot = getSnapshot().rootPath
        val item = findItem(relativePath) ?: return false
        vcsService.applyConflictChoice(
            rootPath = currentRoot,
            conflictFile = item.conflictFile,
            choice = ConflictChoice.USE_THEIRS,
            customContent = null
        )
        runCatching { onAfterResolved(currentRoot) }
        replaceItem(
            item.copy(
                state = ConflictItemResolutionState.APPLIED,
                statusReason = "已保留远端版本（Theirs）并标记已解决"
            )
        )
        return true
    }

    fun applyExternalMergeResult(relativePath: String, mergedContent: String): Boolean {
        val currentRoot = getSnapshot().rootPath
        val item = findItem(relativePath) ?: return false
        val residual = DefaultConflictAiResolver.findResidualConflictMarkers(mergedContent)
        if (residual.isNotEmpty()) {
            return false
        }
        vcsService.applyConflictChoice(
            rootPath = currentRoot,
            conflictFile = item.conflictFile,
            choice = ConflictChoice.CUSTOM_CONTENT,
            customContent = mergedContent
        )
        runCatching { onAfterResolved(currentRoot) }
        replaceItem(
            item.copy(
                state = ConflictItemResolutionState.APPLIED,
                statusReason = "已通过 IDEA 三方合并器合并并标记已解决"
            )
        )
        return true
    }

    fun markSkipped(relativePath: String): Boolean {
        val item = findItem(relativePath) ?: return false
        replaceItem(
            item.copy(
                state = ConflictItemResolutionState.SKIPPED,
                statusReason = "已跳过，保留冲突状态待人工手动处理"
            )
        )
        return true
    }

    private fun applyDoubleSafetyGates(
        original: ConflictWorkItem,
        threeWay: ThreeWayContent,
        rawResult: AiConflictResult
    ): ConflictWorkItem {
        if (rawResult.status != ConflictResolutionStatus.RESOLVED) {
            val content = rawResult.mergedContent
            val markerClean = content != null && DefaultConflictAiResolver.findResidualConflictMarkers(content).isEmpty()
            return original.copy(
                threeWayContent = threeWay,
                aiResult = rawResult,
                state = ConflictItemResolutionState.NEEDS_DECISION,
                markerGatePassed = if (content == null) null else markerClean,
                syntaxGatePassed = null,
                statusReason = rawResult.reason,
                availableActions = ALL_FIVE_ACTIONS
            )
        }

        val mergedContent = rawResult.mergedContent
        if (mergedContent.isNullOrBlank()) {
            val downgraded = rawResult.copy(
                status = ConflictResolutionStatus.UNCERTAIN,
                confidence = minOf(rawResult.confidence, 0.3),
                reason = "合并结果为空，已被残留冲突标记门禁拦截并降级为存疑状态。原说明: ${rawResult.reason}"
            )
            return original.copy(
                threeWayContent = threeWay,
                aiResult = downgraded,
                state = ConflictItemResolutionState.NEEDS_DECISION,
                markerGatePassed = false,
                syntaxGatePassed = null,
                statusReason = downgraded.reason,
                availableActions = ALL_FIVE_ACTIONS
            )
        }

        val residualMarkers = DefaultConflictAiResolver.findResidualConflictMarkers(mergedContent)
        if (residualMarkers.isNotEmpty()) {
            val downgraded = rawResult.copy(
                status = ConflictResolutionStatus.UNCERTAIN,
                confidence = minOf(rawResult.confidence, 0.3),
                reason = "合并结果仍包含残留冲突标记（${residualMarkers.joinToString(" / ")}），已自动降级为存疑状态。原说明: ${rawResult.reason}"
            )
            return original.copy(
                threeWayContent = threeWay,
                aiResult = downgraded,
                state = ConflictItemResolutionState.NEEDS_DECISION,
                markerGatePassed = false,
                syntaxGatePassed = null,
                statusReason = downgraded.reason,
                availableActions = ALL_FIVE_ACTIONS
            )
        }

        val baselineContents = listOfNotNull(
            threeWay.oursContent,
            threeWay.theirsContent,
            threeWay.baseContent
        )
        val syntaxResult = syntaxChecker.check(
            relativePath = original.conflictFile.relativePath,
            mergedContent = mergedContent,
            baselineContents = baselineContents
        )
        if (!syntaxResult.passed) {
            val detail = syntaxResult.errorSummary?.takeIf { it.isNotBlank() }
                ?: "PSI 语法检查发现新增语法错误"
            val downgraded = rawResult.copy(
                status = ConflictResolutionStatus.UNCERTAIN,
                confidence = minOf(rawResult.confidence, 0.3),
                reason = "$detail。已自动降级为存疑状态。原AI说明: ${rawResult.reason}"
            )
            return original.copy(
                threeWayContent = threeWay,
                aiResult = downgraded,
                state = ConflictItemResolutionState.NEEDS_DECISION,
                markerGatePassed = true,
                syntaxGatePassed = false,
                statusReason = downgraded.reason,
                availableActions = ALL_FIVE_ACTIONS
            )
        }

        return original.copy(
            threeWayContent = threeWay,
            aiResult = rawResult,
            state = ConflictItemResolutionState.READY_TO_APPLY,
            markerGatePassed = true,
            syntaxGatePassed = true,
            statusReason = rawResult.reason,
            availableActions = ALL_FIVE_ACTIONS
        )
    }

    private fun findItem(relativePath: String): ConflictWorkItem? {
        val norm = normalizePath(relativePath)
        return getSnapshot().items.firstOrNull { normalizePath(it.conflictFile.relativePath) == norm }
    }

    private fun replaceItem(updated: ConflictWorkItem) {
        val norm = normalizePath(updated.conflictFile.relativePath)
        val next = synchronized(lock) {
            val mutable = snapshot.items.toMutableList()
            val idx = mutable.indexOfFirst { normalizePath(it.conflictFile.relativePath) == norm }
            if (idx >= 0) {
                mutable[idx] = updated
            } else {
                mutable.add(updated)
            }
            snapshot.copy(items = mutable)
        }
        publishSnapshot(next)
    }

    private fun publishSnapshot(next: ConflictSessionSnapshot) {
        synchronized(lock) {
            snapshot = next
        }
        onSnapshotChanged?.invoke(next)
    }

    private fun normalizePath(path: String): String =
        path.trim().replace('\\', '/').trimStart('/')

    companion object {
        val ALL_FIVE_ACTIONS: List<ConflictUserAction> = ConflictUserAction.entries.toList()
        private val DECISION_LABELS = listOf(
            "保留本地（Ours）",
            "保留远端（Theirs）",
            "打开 IDEA 原生三方合并器",
            "补充意图让 AI 重试",
            "跳过手动处理"
        )
    }
}
