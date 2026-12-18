package dev.local.aivcshelper.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.ui.Messages
import dev.local.aivcshelper.ui.commit.SplitCommitService

/**
 * Entry action for pre-check + AI split-commit generation.
 * Supports Project View popup, Changes View popup, and Commit Toolbar.
 */
class GenerateSplitCommitAction : AnAction(), DumbAware {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        if (project == null || project.isDisposed) {
            e.presentation.isEnabledAndVisible = false
            return
        }
        e.presentation.isVisible = true
        val hasVcs = VcsScopeExtractor.hasVcsContext(project, e)
        e.presentation.isEnabled = hasVcs
        e.presentation.description = if (hasVcs) {
            "检查 VCS 环境与未纳管文件，并按功能/改动拆分生成多笔提交"
        } else {
            "当前选中范围未映射到任何 Git 或 SVN 版本库"
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val scopePaths = VcsScopeExtractor.extractScopePaths(e)
        if (scopePaths.isEmpty()) {
            Messages.showInfoMessage(project, "当前选定范围无可用路径，无法启动拆分提交。", "AI VCS Helper")
            return
        }
        SplitCommitService.getInstance(project).startSplitCommitWorkflow(scopePaths)
    }
}
