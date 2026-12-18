package dev.local.aivcshelper.ui.commit

import dev.local.aivcshelper.model.GroupCommitStatus
import dev.local.aivcshelper.model.SplitCommitGroup
import dev.local.aivcshelper.model.SplitCommitPlan
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsEnvironmentInfo
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.spi.VcsService
import java.util.UUID

enum class CommitExecutionOutcome {
    COMPLETED,
    STOPPED_ON_UPDATE_CONFLICT,
    STOPPED_ON_GROUP_FAILURE,
    NOTHING_TO_COMMIT
}

data class CommitExecutionReport(
    val outcome: CommitExecutionOutcome,
    val attemptedGroups: Int = 0,
    val succeededGroups: Int = 0,
    val failedGroupId: String? = null,
    val failedReason: String? = null,
    val conflictedFiles: List<String> = emptyList(),
    val summary: String = ""
)

data class SplitCommitSessionState(
    val rootPath: String = "",
    val vcsType: VcsType = VcsType.UNKNOWN,
    val environment: VcsEnvironmentInfo? = null,
    val scopePaths: List<String> = emptyList(),
    val changedFiles: List<VcsChangedFile> = emptyList(),
    val groups: List<SplitCommitGroup> = emptyList(),
    val warnings: List<String> = emptyList(),
    val updateBeforeCommit: Boolean = true,
    val alreadyUpdatedThisSession: Boolean = false,
    val blockedByUpdateConflict: Boolean = false,
    val conflictedFiles: List<String> = emptyList(),
    val isExecuting: Boolean = false
)

/**
 * Pure state machine driving split-commit editing, single-update enforcement,
 * sequential commit execution with immediate abort-on-failure, and resume support.
 */
class SplitCommitController(
    private val vcsService: VcsService,
    private val onAfterVcsMutation: (rootPath: String) -> Unit = {},
    private val onStateChanged: ((SplitCommitSessionState) -> Unit)? = null
) {

    private val lock = Any()
    private var state: SplitCommitSessionState = SplitCommitSessionState()

    fun getState(): SplitCommitSessionState = synchronized(lock) { state }

    fun loadPlan(
        plan: SplitCommitPlan,
        environment: VcsEnvironmentInfo?,
        scopePaths: List<String>,
        changedFiles: List<VcsChangedFile>,
        updateBeforeCommit: Boolean
    ): SplitCommitSessionState {
        val normalizedGroups = reindexGroups(plan.groups)
        val next = SplitCommitSessionState(
            rootPath = plan.rootPath,
            vcsType = plan.vcsType,
            environment = environment,
            scopePaths = scopePaths.toList(),
            changedFiles = changedFiles.toList(),
            groups = normalizedGroups,
            warnings = plan.warnings.toList(),
            updateBeforeCommit = updateBeforeCommit,
            alreadyUpdatedThisSession = false,
            blockedByUpdateConflict = false,
            conflictedFiles = emptyList(),
            isExecuting = false
        )
        return commitState(next)
    }

    fun setUpdateBeforeCommit(enabled: Boolean): Boolean {
        val next = synchronized(lock) {
            if (state.alreadyUpdatedThisSession || state.isExecuting) {
                return false
            }
            state.copy(updateBeforeCommit = enabled)
        }
        commitState(next)
        return true
    }

    fun clearConflictBlock() {
        val next = synchronized(lock) {
            state.copy(
                blockedByUpdateConflict = false,
                conflictedFiles = emptyList()
            )
        }
        commitState(next)
    }

    fun findChangedFile(relativePath: String): VcsChangedFile? = synchronized(lock) {
        val normalized = normalizePath(relativePath)
        state.changedFiles.firstOrNull { normalizePath(it.relativePath) == normalized }
    }

    fun updateCommitMessage(groupId: String, newMessage: String): Boolean {
        val next = synchronized(lock) {
            if (state.isExecuting) return false
            val idx = state.groups.indexOfFirst { it.id == groupId }
            if (idx < 0) return false
            val target = state.groups[idx]
            if (target.status == GroupCommitStatus.SUCCESS || target.status == GroupCommitStatus.RUNNING) {
                return false
            }
            val firstLine = newMessage.lineSequence().firstOrNull()?.trim().orEmpty()
            val updatedTitle = if (firstLine.isNotEmpty()) firstLine else target.title
            val mutable = state.groups.toMutableList()
            mutable[idx] = target.copy(
                title = updatedTitle,
                commitMessage = newMessage
            )
            state.copy(groups = mutable)
        }
        commitState(next)
        return true
    }

    fun setFileSelected(groupId: String, relativePath: String, selected: Boolean): Boolean {
        val normalized = normalizePath(relativePath)
        val next = synchronized(lock) {
            if (state.isExecuting) return false
            val idx = state.groups.indexOfFirst { it.id == groupId }
            if (idx < 0) return false
            val target = state.groups[idx]
            if (target.status == GroupCommitStatus.SUCCESS || target.status == GroupCommitStatus.RUNNING) {
                return false
            }
            if (target.filePaths.none { normalizePath(it) == normalized }) {
                return false
            }
            val updatedSelection = target.selectedFilePaths.toMutableSet()
            if (selected) {
                updatedSelection.add(normalized)
            } else {
                updatedSelection.remove(normalized)
            }
            val mutable = state.groups.toMutableList()
            mutable[idx] = target.copy(selectedFilePaths = updatedSelection)
            state.copy(groups = mutable)
        }
        commitState(next)
        return true
    }

    fun moveGroupUp(groupId: String): Boolean {
        val next = synchronized(lock) {
            if (state.isExecuting) return false
            val idx = state.groups.indexOfFirst { it.id == groupId }
            if (idx <= 0) return false
            val mutable = state.groups.toMutableList()
            val current = mutable[idx]
            mutable[idx] = mutable[idx - 1]
            mutable[idx - 1] = current
            state.copy(groups = reindexGroups(mutable))
        }
        commitState(next)
        return true
    }

    fun moveGroupDown(groupId: String): Boolean {
        val next = synchronized(lock) {
            if (state.isExecuting) return false
            val idx = state.groups.indexOfFirst { it.id == groupId }
            if (idx < 0 || idx >= state.groups.lastIndex) return false
            val mutable = state.groups.toMutableList()
            val current = mutable[idx]
            mutable[idx] = mutable[idx + 1]
            mutable[idx + 1] = current
            state.copy(groups = reindexGroups(mutable))
        }
        commitState(next)
        return true
    }

    fun createEmptyGroup(
        title: String = "新建提交组",
        commitMessage: String = "chore: 新建提交组"
    ): SplitCommitGroup {
        val created: SplitCommitGroup
        val next = synchronized(lock) {
            val cleanMsg = commitMessage.trim().ifBlank { "chore: 新建提交组" }
            val cleanTitle = title.trim().ifBlank { cleanMsg.lineSequence().first().trim() }
            created = SplitCommitGroup(
                id = "group-${UUID.randomUUID().toString().take(8)}",
                orderIndex = state.groups.size,
                title = cleanTitle,
                commitMessage = cleanMsg,
                rationale = "用户手动新建分组",
                filePaths = emptyList(),
                selectedFilePaths = emptySet(),
                status = GroupCommitStatus.PENDING
            )
            state.copy(groups = reindexGroups(state.groups + created))
        }
        commitState(next)
        return created
    }

    fun mergeGroupIntoPrevious(groupId: String): Boolean {
        val next = synchronized(lock) {
            if (state.isExecuting) return false
            val idx = state.groups.indexOfFirst { it.id == groupId }
            if (idx <= 0) return false
            val source = state.groups[idx]
            val target = state.groups[idx - 1]
            if (source.status == GroupCommitStatus.SUCCESS ||
                source.status == GroupCommitStatus.RUNNING ||
                target.status == GroupCommitStatus.SUCCESS ||
                target.status == GroupCommitStatus.RUNNING
            ) {
                return false
            }

            val mergedPaths = (target.filePaths + source.filePaths).distinct()
            val mergedSelection = (target.selectedFilePaths + source.selectedFilePaths).intersect(mergedPaths.toSet())
            val mergedMsg = target.commitMessage.ifBlank { source.commitMessage }
            val mergedTitle = mergedMsg.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { target.title }

            val mutable = state.groups.toMutableList()
            mutable[idx - 1] = target.copy(
                title = mergedTitle,
                commitMessage = mergedMsg,
                filePaths = mergedPaths,
                selectedFilePaths = mergedSelection,
                status = GroupCommitStatus.PENDING,
                lastError = null
            )
            mutable.removeAt(idx)
            state.copy(groups = reindexGroups(mutable))
        }
        commitState(next)
        return true
    }

    fun deleteEmptyGroup(groupId: String): Boolean {
        val next = synchronized(lock) {
            if (state.isExecuting) return false
            val idx = state.groups.indexOfFirst { it.id == groupId }
            if (idx < 0) return false
            val target = state.groups[idx]
            if (target.filePaths.isNotEmpty()) {
                return false
            }
            if (target.status == GroupCommitStatus.SUCCESS || target.status == GroupCommitStatus.RUNNING) {
                return false
            }
            val mutable = state.groups.toMutableList()
            mutable.removeAt(idx)
            state.copy(groups = reindexGroups(mutable))
        }
        commitState(next)
        return true
    }

    fun moveFileToGroup(relativePath: String, fromGroupId: String, toGroupId: String): Boolean {
        if (fromGroupId == toGroupId) return false
        val normalized = normalizePath(relativePath)
        val next = synchronized(lock) {
            if (state.isExecuting) return false
            val fromIdx = state.groups.indexOfFirst { it.id == fromGroupId }
            val toIdx = state.groups.indexOfFirst { it.id == toGroupId }
            if (fromIdx < 0 || toIdx < 0) return false

            val fromGroup = state.groups[fromIdx]
            val toGroup = state.groups[toIdx]
            if (fromGroup.status == GroupCommitStatus.SUCCESS ||
                fromGroup.status == GroupCommitStatus.RUNNING ||
                toGroup.status == GroupCommitStatus.SUCCESS ||
                toGroup.status == GroupCommitStatus.RUNNING
            ) {
                return false
            }
            if (fromGroup.filePaths.none { normalizePath(it) == normalized }) {
                return false
            }

            val wasSelected = fromGroup.selectedFilePaths.any { normalizePath(it) == normalized }
            val updatedFromPaths = fromGroup.filePaths.filterNot { normalizePath(it) == normalized }
            val updatedFromSelection = fromGroup.selectedFilePaths.filterNotTo(LinkedHashSet()) {
                normalizePath(it) == normalized
            }

            val updatedToPaths = (toGroup.filePaths + normalized).distinct()
            val updatedToSelection = toGroup.selectedFilePaths.toMutableSet().apply {
                if (wasSelected) add(normalized)
            }

            val mutable = state.groups.toMutableList()
            mutable[fromIdx] = fromGroup.copy(
                filePaths = updatedFromPaths,
                selectedFilePaths = updatedFromSelection
            )
            mutable[toIdx] = toGroup.copy(
                filePaths = updatedToPaths,
                selectedFilePaths = updatedToSelection
            )
            state.copy(groups = mutable)
        }
        commitState(next)
        return true
    }

    fun hasRemainingPendingGroups(): Boolean = synchronized(lock) {
        state.groups.any {
            it.status != GroupCommitStatus.SUCCESS && it.filePaths.any { path -> path in it.selectedFilePaths }
        }
    }

    fun hasCommittedOrFailedGroups(): Boolean = synchronized(lock) {
        state.groups.any { it.status == GroupCommitStatus.SUCCESS || it.status == GroupCommitStatus.FAILED }
    }

    fun commitSingleGroup(groupId: String): CommitExecutionReport {
        val snapshot = synchronized(lock) {
            if (state.isExecuting) {
                return CommitExecutionReport(
                    outcome = CommitExecutionOutcome.STOPPED_ON_GROUP_FAILURE,
                    failedGroupId = groupId,
                    failedReason = "当前已有提交任务正在执行",
                    summary = "当前已有提交任务正在执行"
                )
            }
            val group = state.groups.firstOrNull { it.id == groupId }
                ?: return CommitExecutionReport(
                    outcome = CommitExecutionOutcome.NOTHING_TO_COMMIT,
                    summary = "未找到目标提交分组"
                )
            if (group.status == GroupCommitStatus.SUCCESS) {
                return CommitExecutionReport(
                    outcome = CommitExecutionOutcome.NOTHING_TO_COMMIT,
                    summary = "该分组已成功提交，无需重复提交"
                )
            }
            val selectedFiles = selectedFilesOf(group)
            if (selectedFiles.isEmpty()) {
                return CommitExecutionReport(
                    outcome = CommitExecutionOutcome.NOTHING_TO_COMMIT,
                    summary = "当前分组没有勾选需要提交的文件"
                )
            }
            if (group.commitMessage.isBlank()) {
                updateGroup(groupId) {
                    it.copy(status = GroupCommitStatus.FAILED, lastError = "提交信息不能为空")
                }
                return CommitExecutionReport(
                    outcome = CommitExecutionOutcome.STOPPED_ON_GROUP_FAILURE,
                    failedGroupId = groupId,
                    failedReason = "提交信息不能为空",
                    summary = "提交信息不能为空"
                )
            }
            state = state.copy(isExecuting = true)
            state
        }
        notifyStateChanged(snapshot)

        return try {
            val updateFailure = ensureUpdatedOnceIfNeeded()
            if (updateFailure != null) {
                return updateFailure
            }
            val group = getState().groups.firstOrNull { it.id == groupId }
                ?: return CommitExecutionReport(CommitExecutionOutcome.NOTHING_TO_COMMIT, summary = "分组不存在")
            val (success, errorMsg) = executeGroupCommit(group)
            if (success) {
                CommitExecutionReport(
                    outcome = CommitExecutionOutcome.COMPLETED,
                    attemptedGroups = 1,
                    succeededGroups = 1,
                    summary = "分组「${group.title}」提交成功"
                )
            } else {
                CommitExecutionReport(
                    outcome = CommitExecutionOutcome.STOPPED_ON_GROUP_FAILURE,
                    attemptedGroups = 1,
                    succeededGroups = 0,
                    failedGroupId = group.id,
                    failedReason = errorMsg,
                    summary = "分组「${group.title}」提交失败: $errorMsg"
                )
            }
        } finally {
            setExecuting(false)
        }
    }

    fun commitAllRemaining(): CommitExecutionReport {
        val targetGroupIds: List<String>
        val snapshot = synchronized(lock) {
            if (state.isExecuting) {
                return CommitExecutionReport(
                    outcome = CommitExecutionOutcome.STOPPED_ON_GROUP_FAILURE,
                    failedReason = "当前已有提交任务正在执行",
                    summary = "当前已有提交任务正在执行"
                )
            }
            targetGroupIds = state.groups
                .filter { it.status != GroupCommitStatus.SUCCESS && selectedFilesOf(it).isNotEmpty() }
                .map { it.id }
            if (targetGroupIds.isEmpty()) {
                return CommitExecutionReport(
                    outcome = CommitExecutionOutcome.NOTHING_TO_COMMIT,
                    summary = "没有待提交的有效分组"
                )
            }
            state = state.copy(isExecuting = true)
            state
        }
        notifyStateChanged(snapshot)

        return try {
            val updateFailure = ensureUpdatedOnceIfNeeded()
            if (updateFailure != null) {
                return updateFailure
            }

            var attempted = 0
            var succeeded = 0
            for (groupId in targetGroupIds) {
                val currentGroup = getState().groups.firstOrNull { it.id == groupId } ?: continue
                if (currentGroup.status == GroupCommitStatus.SUCCESS) continue
                if (currentGroup.commitMessage.isBlank()) {
                    val reason = "提交信息不能为空"
                    updateGroup(groupId) { it.copy(status = GroupCommitStatus.FAILED, lastError = reason) }
                    return CommitExecutionReport(
                        outcome = CommitExecutionOutcome.STOPPED_ON_GROUP_FAILURE,
                        attemptedGroups = attempted + 1,
                        succeededGroups = succeeded,
                        failedGroupId = groupId,
                        failedReason = reason,
                        summary = "第 ${currentGroup.orderIndex + 1} 组「${currentGroup.title}」提交信息为空，已中断后续组提交"
                    )
                }

                attempted++
                val (ok, errorMsg) = executeGroupCommit(currentGroup)
                if (ok) {
                    succeeded++
                } else {
                    return CommitExecutionReport(
                        outcome = CommitExecutionOutcome.STOPPED_ON_GROUP_FAILURE,
                        attemptedGroups = attempted,
                        succeededGroups = succeeded,
                        failedGroupId = currentGroup.id,
                        failedReason = errorMsg,
                        summary = "第 ${currentGroup.orderIndex + 1} 组「${currentGroup.title}」提交失败，已中断后续提交: $errorMsg"
                    )
                }
            }

            CommitExecutionReport(
                outcome = CommitExecutionOutcome.COMPLETED,
                attemptedGroups = attempted,
                succeededGroups = succeeded,
                summary = "已完成全部 $succeeded 组提交"
            )
        } finally {
            setExecuting(false)
        }
    }

    private fun ensureUpdatedOnceIfNeeded(): CommitExecutionReport? {
        val current = getState()
        if (!current.updateBeforeCommit || current.alreadyUpdatedThisSession) {
            return null
        }

        if (current.vcsType != VcsType.UNKNOWN) {
            vcsService.selectPreferredVcsType(current.rootPath, current.vcsType)
        }
        val updateResult = try {
            vcsService.updateBeforeCommit(current.rootPath)
        } catch (e: Exception) {
            val msg = e.message ?: e::class.java.simpleName
            return CommitExecutionReport(
                outcome = CommitExecutionOutcome.STOPPED_ON_GROUP_FAILURE,
                failedReason = "提交前更新失败: $msg",
                summary = "提交前更新失败: $msg"
            )
        }

        runCatching { onAfterVcsMutation(current.rootPath) }

        if (updateResult.hasConflicts) {
            val conflicted = updateResult.conflictedFiles.toList()
            val next = synchronized(lock) {
                state.copy(
                    blockedByUpdateConflict = true,
                    conflictedFiles = conflicted
                )
            }
            commitState(next)
            val reason = updateResult.errorMessage?.takeIf { it.isNotBlank() }
                ?: "提交前更新产生文件冲突（${conflicted.size} 个文件），请先解决冲突后再提交"
            return CommitExecutionReport(
                outcome = CommitExecutionOutcome.STOPPED_ON_UPDATE_CONFLICT,
                failedReason = reason,
                conflictedFiles = conflicted,
                summary = reason
            )
        }

        if (!updateResult.success) {
            val reason = updateResult.errorMessage?.takeIf { it.isNotBlank() }
                ?: updateResult.summary.ifBlank { "提交前更新失败" }
            return CommitExecutionReport(
                outcome = CommitExecutionOutcome.STOPPED_ON_GROUP_FAILURE,
                failedReason = reason,
                summary = reason
            )
        }

        val next = synchronized(lock) {
            state.copy(
                alreadyUpdatedThisSession = true,
                blockedByUpdateConflict = false,
                conflictedFiles = emptyList()
            )
        }
        commitState(next)
        return null
    }

    private fun executeGroupCommit(group: SplitCommitGroup): Pair<Boolean, String> {
        val selectedFiles = selectedFilesOf(group)
        val snapshot = getState()
        val rootPath = snapshot.rootPath
        if (snapshot.vcsType != VcsType.UNKNOWN) {
            vcsService.selectPreferredVcsType(rootPath, snapshot.vcsType)
        }
        updateGroup(group.id) {
            it.copy(status = GroupCommitStatus.RUNNING, lastError = null)
        }

        val result = try {
            vcsService.commitFiles(rootPath, selectedFiles, group.commitMessage)
        } catch (e: Exception) {
            val err = e.message ?: e::class.java.simpleName
            updateGroup(group.id) {
                it.copy(status = GroupCommitStatus.FAILED, lastError = err)
            }
            return false to err
        }

        return if (result.success) {
            updateGroup(group.id) {
                it.copy(
                    status = GroupCommitStatus.SUCCESS,
                    lastError = null,
                    revisionOrHash = result.revisionOrHash
                )
            }
            runCatching { onAfterVcsMutation(rootPath) }
            true to ""
        } else {
            val err = result.errorMessage?.takeIf { it.isNotBlank() }
                ?: result.summary.ifBlank { "VCS 提交失败" }
            updateGroup(group.id) {
                it.copy(status = GroupCommitStatus.FAILED, lastError = err)
            }
            false to err
        }
    }

    private fun selectedFilesOf(group: SplitCommitGroup): List<String> =
        group.filePaths.filter { it in group.selectedFilePaths }

    private fun updateGroup(groupId: String, transform: (SplitCommitGroup) -> SplitCommitGroup) {
        val next = synchronized(lock) {
            val idx = state.groups.indexOfFirst { it.id == groupId }
            if (idx < 0) return
            val mutable = state.groups.toMutableList()
            mutable[idx] = transform(mutable[idx])
            state.copy(groups = mutable)
        }
        commitState(next)
    }

    private fun setExecuting(executing: Boolean) {
        val next = synchronized(lock) {
            if (state.isExecuting == executing) return
            state.copy(isExecuting = executing)
        }
        commitState(next)
    }

    private fun reindexGroups(groups: List<SplitCommitGroup>): List<SplitCommitGroup> =
        groups.mapIndexed { index, group ->
            val cleanPaths = group.filePaths.map { normalizePath(it) }.distinct()
            val cleanSelection = group.selectedFilePaths
                .map { normalizePath(it) }
                .filterTo(LinkedHashSet()) { it in cleanPaths }
            group.copy(
                orderIndex = index,
                filePaths = cleanPaths,
                selectedFilePaths = cleanSelection
            )
        }

    private fun normalizePath(path: String): String =
        path.trim().replace('\\', '/').trimStart('/')

    private fun commitState(next: SplitCommitSessionState): SplitCommitSessionState {
        synchronized(lock) {
            state = next
        }
        notifyStateChanged(next)
        return next
    }

    private fun notifyStateChanged(snapshot: SplitCommitSessionState) {
        onStateChanged?.invoke(snapshot)
    }
}
