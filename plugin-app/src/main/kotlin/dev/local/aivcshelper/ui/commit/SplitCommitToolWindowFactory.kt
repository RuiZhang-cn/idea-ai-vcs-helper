package dev.local.aivcshelper.ui.commit

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory

/**
 * Registers the non-modal "AI VCS Helper" ToolWindow for split-commit review and execution.
 */
class SplitCommitToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val service = SplitCommitService.getInstance(project)
        val panel = SplitCommitPanel(project, service)
        val content = ContentFactory.getInstance().createContent(panel, "拆分提交", false)
        Disposer.register(content, panel)
        toolWindow.contentManager.addContent(content)
    }
}
