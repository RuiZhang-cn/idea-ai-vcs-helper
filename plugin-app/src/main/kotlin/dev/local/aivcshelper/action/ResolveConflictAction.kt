package dev.local.aivcshelper.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.ui.Messages
import dev.local.aivcshelper.idea.AiVcsAppServices
import dev.local.aivcshelper.idea.IdeaProjectSupport
import dev.local.aivcshelper.model.VcsEnvironmentInfo
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.ui.commit.SplitCommitService

/**
 * Entry action for scanning and resolving 3-way VCS conflicts with AI + double safety gates.
 */
class ResolveConflictAction : AnAction(), DumbAware {

    private data class ConflictCandidate(
        val env: VcsEnvironmentInfo,
        val scopePaths: List<String>,
        val conflictCount: Int
    )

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
            "分析当前模块冲突文件并由 AI 协助三方合并"
        } else {
            "当前选中范围未映射到任何 Git 或 SVN 版本库"
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val scopePaths = VcsScopeExtractor.extractScopePaths(e)
        if (scopePaths.isEmpty()) {
            Messages.showInfoMessage(project, "当前选定范围无可用路径。", "AI VCS Helper")
            return
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "AI VCS Helper: 定位 VCS 仓库根路径",
            true
        ) {
            private var candidates: List<ConflictCandidate> = emptyList()
            private var errorMessage: String? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    val vcsService = AiVcsAppServices.getInstance().vcsService
                    val detected = vcsService.detectEnvironments(scopePaths)
                    val environments = if (detected.isNotEmpty()) {
                        detected
                    } else {
                        scopePaths.map { vcsService.getEnvironmentInfo(it) }
                            .filter { it.vcsType != VcsType.UNKNOWN }
                    }

                    val collected = ArrayList<ConflictCandidate>(environments.size)
                    for (env in environments) {
                        indicator.checkCanceled()
                        val scopedForRoot = scopePaths.filter { scope ->
                            val normScope = IdeaProjectSupport.normalizePath(scope)
                            val normRoot = IdeaProjectSupport.normalizePath(env.rootPath)
                            normScope == normRoot || normScope.startsWith("$normRoot/") || normRoot.startsWith("$normScope/")
                        }.ifEmpty { listOf(env.rootPath) }

                        val conflictCount = if (environments.size > 1 && env.clientAvailable) {
                            val previousPref = vcsService.getPreferredVcsType(env.rootPath)
                            try {
                                vcsService.selectPreferredVcsType(env.rootPath, env.vcsType)
                                runCatching {
                                    vcsService.listConflicts(env.rootPath, scopedForRoot).size
                                }.getOrDefault(0)
                            } finally {
                                vcsService.selectPreferredVcsType(
                                    env.rootPath,
                                    previousPref ?: VcsType.UNKNOWN
                                )
                            }
                        } else {
                            0
                        }
                        collected.add(ConflictCandidate(env, scopedForRoot, conflictCount))
                    }
                    candidates = collected
                } catch (ex: Exception) {
                    errorMessage = ex.message ?: ex::class.java.simpleName
                }
            }

            override fun onSuccess() {
                if (errorMessage != null) {
                    Messages.showErrorDialog(project, "定位 VCS 根路径失败: $errorMessage", "AI VCS Helper")
                    return
                }
                if (candidates.isEmpty()) {
                    Messages.showInfoMessage(
                        project,
                        "选定范围未映射到任何有效的 Git 或 SVN 仓库。",
                        "AI VCS Helper"
                    )
                    return
                }

                val withConflicts = candidates.filter { it.conflictCount > 0 }
                val selectedCandidate = when {
                    withConflicts.size == 1 -> withConflicts.single()
                    withConflicts.size > 1 -> {
                        val options = withConflicts.map {
                            "[${it.env.vcsType.name}] ${it.env.rootPath} (${it.conflictCount} 个冲突)"
                        }.toTypedArray()
                        val chosenIdx = Messages.showChooseDialog(
                            project,
                            "检测到多个存在冲突的 VCS 环境，请选择要解决冲突的目标环境：",
                            "AI VCS Helper - 选择冲突环境",
                            Messages.getQuestionIcon(),
                            options,
                            options.first()
                        )
                        if (chosenIdx !in withConflicts.indices) {
                            return
                        }
                        withConflicts[chosenIdx]
                    }
                    else -> candidates.first()
                }

                AiVcsAppServices.getInstance().vcsService.selectPreferredVcsType(
                    selectedCandidate.env.rootPath,
                    selectedCandidate.env.vcsType
                )
                SplitCommitService.getInstance(project).openConflictResolver(
                    selectedCandidate.env.rootPath,
                    selectedCandidate.scopePaths
                )
            }
        })
    }
}
