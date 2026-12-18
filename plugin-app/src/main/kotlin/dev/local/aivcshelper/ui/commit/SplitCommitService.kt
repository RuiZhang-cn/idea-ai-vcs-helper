package dev.local.aivcshelper.ui.commit

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.Service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.CommitMessageI
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.vcs.commit.CommitMessageUi
import dev.local.aivcshelper.idea.AiVcsAppServices
import dev.local.aivcshelper.idea.IdeaCommitChangesExtractor
import dev.local.aivcshelper.idea.IdeaProjectSupport
import dev.local.aivcshelper.idea.ProgressIndicatorCancellationHandle
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.model.PluginSettingsSnapshot
import dev.local.aivcshelper.model.SensitiveFinding
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.ui.conflict.ConflictResolveDialog
import dev.local.aivcshelper.ui.precheck.PreCheckDialog
import dev.local.aivcshelper.ui.precheck.PreCheckResult
import dev.local.aivcshelper.ui.precheck.PreCheckRootBundle
import dev.local.aivcshelper.ui.settings.AiVcsSettingsConfigurable
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.table.AbstractTableModel

/**
 * Project-level coordinator connecting PreCheckDialog, sensitive data protection,
 * AI split-commit planning, SplitCommitToolWindow, and ConflictResolveDialog.
 */
@Service(Service.Level.PROJECT)
class SplitCommitService(private val project: Project) {

    private val appServices: AiVcsAppServices
        get() = AiVcsAppServices.getInstance()

    private val stateListeners = CopyOnWriteArrayList<(SplitCommitSessionState) -> Unit>()

    @Volatile
    private var lastPreCheckResult: PreCheckResult? = null

    private val generatingCommitMessage = AtomicBoolean(false)

    fun isGeneratingCommitMessage(): Boolean = generatingCommitMessage.get()

    val controller: SplitCommitController = SplitCommitController(
        vcsService = appServices.vcsService,
        onAfterVcsMutation = { rootPath -> IdeaProjectSupport.refreshVcsAfterMutation(project, rootPath) },
        onStateChanged = { snapshot ->
            IdeaProjectSupport.invokeLaterOnEdt {
                for (listener in stateListeners) {
                    listener(snapshot)
                }
            }
        }
    )

    fun addStateListener(listener: (SplitCommitSessionState) -> Unit): () -> Unit {
        stateListeners.add(listener)
        listener(controller.getState())
        return { stateListeners.remove(listener) }
    }

    fun startSplitCommitWorkflow(scopePaths: List<String>) {
        val normalizedScope = scopePaths.ifEmpty { listOfNotNull(project.basePath) }
        if (normalizedScope.isEmpty()) {
            Messages.showWarningDialog(project, "未能定位当前项目或选中目录路径。", "AI VCS Helper")
            return
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "AI VCS Helper: 检查 VCS 环境与未纳管文件",
            true
        ) {
            private var bundles: List<PreCheckRootBundle> = emptyList()
            private var errorMessage: String? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    val vcsService = appServices.vcsService
                    val detectedEnvironments = vcsService.detectEnvironments(normalizedScope)
                    val environmentsToInspect = if (detectedEnvironments.isNotEmpty()) {
                        detectedEnvironments
                    } else {
                        normalizedScope.map { vcsService.getEnvironmentInfo(it) }
                            .filter { it.vcsType != VcsType.UNKNOWN }
                    }

                    val collected = ArrayList<PreCheckRootBundle>()
                    for (env in environmentsToInspect) {
                        indicator.checkCanceled()
                        if (env.vcsType == VcsType.UNKNOWN) {
                            continue
                        }
                        val scopedForRoot = normalizedScope.filter { scope ->
                            val normScope = IdeaProjectSupport.normalizePath(scope)
                            val normRoot = IdeaProjectSupport.normalizePath(env.rootPath)
                            normScope == normRoot || normScope.startsWith("$normRoot/") || normRoot.startsWith("$normScope/")
                        }.ifEmpty { listOf(env.rootPath) }

                        val unversioned = if (env.clientAvailable) {
                            runCatching {
                                vcsService.listUnversionedFiles(env.rootPath, scopedForRoot, env.vcsType)
                            }.getOrDefault(emptyList())
                        } else {
                            emptyList()
                        }
                        collected.add(
                            PreCheckRootBundle(
                                environment = env,
                                unversionedFiles = unversioned,
                                scopePaths = scopedForRoot
                            )
                        )
                    }
                    bundles = collected
                } catch (e: Exception) {
                    errorMessage = e.message ?: e::class.java.simpleName
                }
            }

            override fun onSuccess() {
                if (errorMessage != null) {
                    Messages.showErrorDialog(project, "VCS 环境检测失败: $errorMessage", "AI VCS Helper")
                    return
                }
                if (bundles.isEmpty()) {
                    Messages.showInfoMessage(
                        project,
                        "所选目录或项目未处于任何 Git 或 SVN 版本控制下。",
                        "AI VCS Helper"
                    )
                    return
                }

                val defaultUpdate = appServices.settingsRepository.getSnapshot().defaultUpdateBeforeCommit
                val dialog = PreCheckDialog(
                    project = project,
                    bundles = bundles,
                    vcsService = appServices.vcsService,
                    initialUpdateBeforeCommit = defaultUpdate,
                    onRefreshVcs = { root -> IdeaProjectSupport.refreshVcsAfterMutation(project, root) }
                )
                if (dialog.showAndGet()) {
                    val result = dialog.getResult()
                    appServices.vcsService.selectPreferredVcsType(result.selectedRootPath, result.environment.vcsType)
                    generatePlanForPreCheck(result)
                }
            }
        })
    }

    fun regenerateCurrentPlan() {
        val current = lastPreCheckResult
        if (current != null) {
            val state = controller.getState()
            generatePlanForPreCheck(
                current.copy(updateBeforeCommit = state.updateBeforeCommit)
            )
        } else {
            val state = controller.getState()
            val env = state.environment
            if (state.rootPath.isBlank() || env == null) {
                startSplitCommitWorkflow(listOfNotNull(project.basePath))
            } else {
                generatePlanForPreCheck(
                    PreCheckResult(
                        selectedRootPath = state.rootPath,
                        scopePaths = state.scopePaths,
                        environment = env,
                        updateBeforeCommit = state.updateBeforeCommit
                    )
                )
            }
        }
    }

    fun generateCommitMessageForIdeaCommitUi(
        includedChanges: List<Change>,
        includedUnversionedFiles: List<FilePath>,
        commitMessageUi: CommitMessageUi?,
        commitMessageControl: CommitMessageI?,
        modalityComponent: Component? = null
    ) {
        if (includedChanges.isEmpty() && includedUnversionedFiles.isEmpty()) {
            showInfoMessage("请先在提交窗口中勾选至少一个要提交的文件。", modalityComponent)
            return
        }
        val (profile, snapshot) = ensureSplitProfileConfigured() ?: return
        if (!generatingCommitMessage.compareAndSet(false, true)) {
            notify("正在生成提交信息，请稍候...", NotificationType.INFORMATION)
            return
        }
        val apiKey = appServices.settingsRepository.getApiKey(profile.id)
        runCatching { commitMessageUi?.startLoading() }

        try {
            ProgressManager.getInstance().run(object : Task.Backgroundable(
                project,
                "AI VCS Helper: 生成提交信息",
                true
            ) {
                override fun run(indicator: ProgressIndicator) {
                    val cancellation = ProgressIndicatorCancellationHandle(indicator)
                    try {
                        cancellation.checkCancelled()
                        indicator.text = "正在读取已勾选文件的 Diff 信息..."
                        val extracted = IdeaCommitChangesExtractor.extract(
                            project = project,
                            includedChanges = includedChanges,
                            includedUnversionedFiles = includedUnversionedFiles,
                            cancellation = cancellation
                        )
                        if (extracted.files.isEmpty()) {
                            IdeaProjectSupport.invokeLaterOnEdt(modalityComponent) {
                                showInfoMessage("勾选条目中无有效文件变更（已忽略纯目录项）。", modalityComponent)
                            }
                            return
                        }

                        val outboundChanges = resolveOutboundChanges(
                            changes = extracted.files,
                            enableSensitiveScan = snapshot.enableSensitiveScan,
                            indicator = indicator,
                            modalityComponent = modalityComponent
                        ) ?: return

                        cancellation.checkCancelled()
                        indicator.text = "正在调用 AI 模型 (${profile.name}) 生成提交信息..."
                        val message = appServices.commitMessageGenerator.generate(
                            vcsType = extracted.vcsType,
                            changes = outboundChanges,
                            convention = snapshot.convention,
                            profile = profile,
                            apiKey = apiKey,
                            cancellation = cancellation
                        )

                        IdeaProjectSupport.invokeLaterOnEdt(modalityComponent) {
                            if (project.isDisposed) return@invokeLaterOnEdt
                            if (commitMessageUi != null) {
                                commitMessageUi.setText(message)
                            } else {
                                commitMessageControl?.setCommitMessage(message)
                            }
                            runCatching { commitMessageUi?.focus() }
                            notify("已根据 ${outboundChanges.size} 个勾选文件生成提交信息", NotificationType.INFORMATION)
                        }
                    } catch (e: AiVcsException) {
                        if (e.code == AiVcsErrorCode.CANCELLED) {
                            notify("已取消生成提交信息", NotificationType.INFORMATION)
                            return
                        }
                        handleAiFailure(e, "生成提交信息", modalityComponent)
                    } catch (e: Exception) {
                        handleAiFailure(e, "生成提交信息", modalityComponent)
                    } finally {
                        generatingCommitMessage.set(false)
                        IdeaProjectSupport.invokeLaterOnEdt(modalityComponent) {
                            runCatching { commitMessageUi?.stopLoading() }
                        }
                    }
                }
            })
        } catch (e: Throwable) {
            generatingCommitMessage.set(false)
            runCatching { commitMessageUi?.stopLoading() }
            throw e
        }
    }

    fun generatePlanForPreCheck(preCheck: PreCheckResult) {
        lastPreCheckResult = preCheck
        appServices.vcsService.selectPreferredVcsType(preCheck.selectedRootPath, preCheck.environment.vcsType)
        val (profile, snapshot) = ensureSplitProfileConfigured() ?: return
        val apiKey = appServices.settingsRepository.getApiKey(profile.id)

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "AI VCS Helper: 分析变更并生成拆分提交方案",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                val cancellation = ProgressIndicatorCancellationHandle(indicator)
                try {
                    cancellation.checkCancelled()
                    indicator.text = "正在收集待提交文件与 Diff..."
                    appServices.vcsService.selectPreferredVcsType(
                        preCheck.selectedRootPath,
                        preCheck.environment.vcsType
                    )
                    val changes = appServices.vcsService.listChangedFiles(
                        preCheck.selectedRootPath,
                        preCheck.scopePaths
                    )
                    if (changes.isEmpty()) {
                        IdeaProjectSupport.invokeLaterOnEdt {
                            Messages.showInfoMessage(project, "当前模块没有待提交的改动。", "AI VCS Helper")
                        }
                        return
                    }

                    val outboundChanges = resolveOutboundChanges(
                        changes = changes,
                        enableSensitiveScan = snapshot.enableSensitiveScan,
                        indicator = indicator,
                        modalityComponent = null
                    ) ?: return

                    cancellation.checkCancelled()
                    indicator.text = "正在调用 AI 模型 (${profile.name}) 生成智能拆分方案..."
                    val plan = appServices.splitCommitPlanner.plan(
                        rootPath = preCheck.selectedRootPath,
                        vcsType = preCheck.environment.vcsType,
                        changes = outboundChanges,
                        convention = snapshot.convention,
                        profile = profile,
                        apiKey = apiKey,
                        cancellation = cancellation
                    )

                    IdeaProjectSupport.invokeLaterOnEdt {
                        controller.loadPlan(
                            plan = plan,
                            environment = preCheck.environment,
                            scopePaths = preCheck.scopePaths,
                            changedFiles = changes,
                            updateBeforeCommit = preCheck.updateBeforeCommit
                        )
                        ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.show(null)
                    }
                } catch (e: AiVcsException) {
                    if (e.code == AiVcsErrorCode.CANCELLED) {
                        notify("已取消生成拆分提交方案", NotificationType.INFORMATION)
                        return
                    }
                    handleAiFailure(e, "生成拆分提交方案")
                } catch (e: Exception) {
                    handleAiFailure(e, "生成拆分提交方案")
                }
            }
        })
    }

    private fun ensureSplitProfileConfigured(): Pair<AiProfile, PluginSettingsSnapshot>? {
        val settingsRepo = appServices.settingsRepository
        val profile = settingsRepo.resolveProfileForSplit()
        if (profile != null) {
            return profile to settingsRepo.getSnapshot()
        }
        val choice = Messages.showOkCancelDialog(
            project,
            "尚未配置可用的 AI 模型 Profile（需至少配置 Base URL 与 Model）。是否立即打开设置页？",
            "AI VCS Helper - 缺少模型配置",
            "打开设置",
            "取消",
            Messages.getWarningIcon()
        )
        if (choice == Messages.OK) {
            IdeaProjectSupport.runWithWriteIntent {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, AiVcsSettingsConfigurable::class.java)
            }
        }
        return null
    }

    private fun resolveOutboundChanges(
        changes: List<VcsChangedFile>,
        enableSensitiveScan: Boolean,
        indicator: ProgressIndicator,
        modalityComponent: Component?
    ): List<VcsChangedFile>? {
        if (!enableSensitiveScan) {
            return changes
        }
        indicator.text = "正在执行敏感词与密钥扫描..."
        val scanResult = appServices.sensitiveDataScanner.scanAndRedact(changes)
        if (scanResult.findings.isEmpty()) {
            return changes
        }
        return when (promptSensitiveFindingsOnEdt(scanResult.findings, modalityComponent)) {
            SensitiveDecision.USE_REDACTED -> scanResult.redactedFiles
            SensitiveDecision.SEND_ORIGINAL -> changes
            SensitiveDecision.CANCEL -> null
        }
    }

    private fun showInfoMessage(message: String, modalityComponent: Component?) {
        if (modalityComponent != null) {
            Messages.showInfoMessage(modalityComponent, message, "AI VCS Helper")
        } else {
            Messages.showInfoMessage(project, message, "AI VCS Helper")
        }
    }

    fun openConflictResolver(rootPath: String, scopePaths: List<String>) {
        val dialog = ConflictResolveDialog(
            project = project,
            rootPath = rootPath,
            scopePaths = scopePaths,
            appServices = appServices
        )
        dialog.show()
        controller.clearConflictBlock()
        IdeaProjectSupport.refreshVcsAfterMutation(project, rootPath)
    }

    fun notify(message: String, type: NotificationType = NotificationType.INFORMATION) {
        runCatching {
            val group = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP_ID)
            group?.createNotification("AI VCS Helper", message, type)?.notify(project)
        }
    }

    private fun handleAiFailure(
        error: Throwable,
        actionLabel: String,
        modalityComponent: Component? = null
    ) {
        val msg = error.message ?: error::class.java.simpleName
        val isConfigOrAuth = error is AiVcsException &&
            (error.code == AiVcsErrorCode.AI_CONFIG_MISSING || error.code == AiVcsErrorCode.AI_AUTH_ERROR)
        IdeaProjectSupport.invokeLaterOnEdt(modalityComponent) {
            if (isConfigOrAuth) {
                val choice = Messages.showOkCancelDialog(
                    project,
                    "${actionLabel}失败：$msg\n\n是否前往设置检查 AI 模型配置或 API Key？",
                    "AI VCS Helper - 生成失败",
                    "打开设置",
                    "关闭",
                    Messages.getErrorIcon()
                )
                if (choice == Messages.OK) {
                    IdeaProjectSupport.runWithWriteIntent {
                        ShowSettingsUtil.getInstance().showSettingsDialog(project, AiVcsSettingsConfigurable::class.java)
                    }
                }
            } else if (modalityComponent != null) {
                Messages.showErrorDialog(modalityComponent, "${actionLabel}失败：$msg", "AI VCS Helper")
            } else {
                Messages.showErrorDialog(project, "${actionLabel}失败：$msg", "AI VCS Helper")
            }
        }
    }

    private fun promptSensitiveFindingsOnEdt(
        findings: List<SensitiveFinding>,
        modalityComponent: Component? = null
    ): SensitiveDecision {
        val app = ApplicationManager.getApplication() ?: return SensitiveDecision.USE_REDACTED
        val ref = AtomicReference(SensitiveDecision.CANCEL)
        val modality = if (modalityComponent != null) {
            ModalityState.stateForComponent(modalityComponent)
        } else {
            ModalityState.defaultModalityState()
        }
        app.invokeAndWait({
            IdeaProjectSupport.runWithWriteIntent {
                val dialog = SensitiveFindingsDialog(project, findings)
                dialog.show()
                ref.set(dialog.decision)
            }
        }, modality)
        return ref.get()
    }

    private enum class SensitiveDecision {
        USE_REDACTED,
        SEND_ORIGINAL,
        CANCEL
    }

    private class SensitiveFindingsDialog(
        project: Project,
        private val findings: List<SensitiveFinding>
    ) : DialogWrapper(project, true) {

        var decision: SensitiveDecision = SensitiveDecision.CANCEL
            private set

        private val tableModel = object : AbstractTableModel() {
            override fun getRowCount(): Int = findings.size
            override fun getColumnCount(): Int = 4
            override fun getColumnName(column: Int): String = when (column) {
                0 -> "文件路径"
                1 -> "命中规则"
                2 -> "行号"
                3 -> "脱敏片段"
                else -> ""
            }

            override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
                val f = findings[rowIndex]
                return when (columnIndex) {
                    0 -> f.filePath
                    1 -> f.ruleName
                    2 -> f.lineNumber
                    3 -> f.maskedSnippet
                    else -> ""
                }
            }
        }

        init {
            title = "AI VCS Helper - 敏感信息外发提醒"
            init()
        }

        override fun createCenterPanel(): JComponent {
            val panel = JPanel(BorderLayout(0, 8)).apply {
                preferredSize = Dimension(700, 340)
                border = JBUI.Borders.empty(6)
            }
            val header = JBLabel(
                "检测到待发送给 AI 的 Diff 中包含 ${findings.size} 处疑似敏感凭证，请选择处理方式："
            )
            panel.add(header, BorderLayout.NORTH)
            val table = JBTable(tableModel).apply {
                rowHeight = JBUI.scale(24)
            }
            panel.add(JBScrollPane(table), BorderLayout.CENTER)
            return panel
        }

        override fun createActions(): Array<Action> {
            val redactAction = object : DialogWrapperAction("脱敏后发送") {
                override fun doAction(e: java.awt.event.ActionEvent?) {
                    decision = SensitiveDecision.USE_REDACTED
                    close(OK_EXIT_CODE)
                }
            }.apply {
                putValue(DEFAULT_ACTION, true)
            }
            val sendRawAction = object : DialogWrapperAction("仍发送原文") {
                override fun doAction(e: java.awt.event.ActionEvent?) {
                    decision = SensitiveDecision.SEND_ORIGINAL
                    close(OK_EXIT_CODE)
                }
            }
            val cancelAction = object : DialogWrapperAction("取消") {
                override fun doAction(e: java.awt.event.ActionEvent?) {
                    decision = SensitiveDecision.CANCEL
                    close(CANCEL_EXIT_CODE)
                }
            }
            return arrayOf(redactAction, sendRawAction, cancelAction)
        }
    }

    companion object {
        const val TOOL_WINDOW_ID = "AI VCS Helper"
        const val NOTIFICATION_GROUP_ID = "AI VCS Helper"

        fun getInstance(project: Project): SplitCommitService =
            project.getService(SplitCommitService::class.java)
    }
}
