package dev.local.aivcshelper.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.CheckinProjectPanel
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.ui.Refreshable
import com.intellij.vcs.commit.CommitMessageUi
import dev.local.aivcshelper.idea.IdeaProjectSupport
import dev.local.aivcshelper.ui.commit.SplitCommitService
import java.awt.Component

/**
 * Toolbar action inside IDEA's native Commit Message panel (`Vcs.MessageActionGroup`).
 * Reads only the checked files and diffs from IDEA's Commit UI and fills the generated message.
 */
class GenerateCommitMessageAction : AnAction(), DumbAware {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        if (project == null || project.isDisposed) {
            e.presentation.isEnabledAndVisible = false
            return
        }
        val hasCommitContext = e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI) != null ||
            e.getData(VcsDataKeys.COMMIT_MESSAGE_CONTROL) != null ||
            e.getData(Refreshable.PANEL_KEY) is CheckinProjectPanel
        e.presentation.isVisible = hasCommitContext
        val isBusy = runCatching { SplitCommitService.getInstance(project).isGeneratingCommitMessage() }
            .getOrDefault(false)
        e.presentation.isEnabled = hasCommitContext && !isBusy
        e.presentation.text = if (isBusy) "AI 正在生成提交信息..." else "AI 生成提交信息"
        e.presentation.description = "根据当前提交窗口勾选的文件及 Diff 自动生成提交信息并填入提交框"
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        IdeaProjectSupport.saveAllDocumentsSafely()

        val workflowUi = e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI)
        val checkinPanel = e.getData(Refreshable.PANEL_KEY) as? CheckinProjectPanel
        val rawMessageControl = e.getData(VcsDataKeys.COMMIT_MESSAGE_CONTROL)
        val commitMessageUi = workflowUi?.commitMessageUi ?: (rawMessageControl as? CommitMessageUi)
        val commitMessageControl = rawMessageControl ?: checkinPanel
        val modalityComponent: Component? = checkinPanel?.component
            ?: (commitMessageUi as? Component)
            ?: (commitMessageControl as? Component)

        if (commitMessageUi == null && commitMessageControl == null) {
            Messages.showInfoMessage(project, "未能获取提交信息输入框，请在 IDEA 提交窗口中使用此功能。", "AI VCS Helper")
            return
        }

        val includedChanges: List<Change> = when {
            workflowUi != null -> workflowUi.getIncludedChanges().toList()
            checkinPanel != null -> checkinPanel.selectedChanges.toList()
            else -> emptyList()
        }
        val includedUnversioned: List<FilePath> = workflowUi?.getIncludedUnversionedFiles()?.toList().orEmpty()

        SplitCommitService.getInstance(project).generateCommitMessageForIdeaCommitUi(
            includedChanges = includedChanges,
            includedUnversionedFiles = includedUnversioned,
            commitMessageUi = commitMessageUi,
            commitMessageControl = commitMessageControl,
            modalityComponent = modalityComponent
        )
    }
}
