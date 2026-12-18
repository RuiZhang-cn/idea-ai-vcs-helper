package dev.local.aivcshelper.ui.conflict

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.DiffRequestFactory
import com.intellij.diff.DiffRequestPanel
import com.intellij.diff.merge.MergeResult
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import dev.local.aivcshelper.idea.AiVcsAppServices
import dev.local.aivcshelper.idea.IdeaProjectSupport
import dev.local.aivcshelper.idea.ProgressIndicatorCancellationHandle
import dev.local.aivcshelper.idea.PsiConflictSyntaxChecker
import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.model.ConflictResolutionStatus
import dev.local.aivcshelper.model.VcsConflictType
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import javax.swing.Action
import javax.swing.BorderFactory
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel

/**
 * Modal dialog for scanning conflicts, routing TEXT/BINARY/TREE conflicts,
 * showing double-gated AI merge previews, and exposing 5 explicit fallback user choices.
 */
class ConflictResolveDialog(
    private val project: Project,
    private val rootPath: String,
    private val scopePaths: List<String>,
    private val appServices: AiVcsAppServices = AiVcsAppServices.getInstance()
) : DialogWrapper(project, true) {

    val controller: ConflictResolveController = ConflictResolveController(
        vcsService = appServices.vcsService,
        conflictAiResolver = appServices.conflictAiResolver,
        syntaxChecker = PsiConflictSyntaxChecker(project),
        onAfterResolved = { root -> IdeaProjectSupport.refreshVcsAfterMutation(project, root) },
        onSnapshotChanged = { snap ->
            IdeaProjectSupport.invokeLaterOnEdt(contentPanel) {
                renderSnapshot(snap)
            }
        }
    )

    private var currentSnapshot: ConflictSessionSnapshot = controller.getSnapshot()
    private var selectedPath: String? = null
    private var isBusy: Boolean = false
    private var suppressSelectionListener = false

    private val summaryLabel = JBLabel("正在扫描工作区冲突文件...")
    private val rescanButton = JButton("重新扫描并分析")
    private val applyAllButton = JButton("全部应用已解决项")

    private val listModel = DefaultListModel<ConflictWorkItem>()
    private val conflictList = JBList(listModel)

    private val fileHeaderLabel = JBLabel("未选中冲突文件")
    private val gatesStatusLabel = JBLabel()
    private val reasonTextArea = JBTextArea(4, 40)
    private lateinit var diffPanel: DiffRequestPanel

    private val confirmApplyButton = JButton("确认写入并标记已解决")
    private val keepOursButton = JButton("保留本地 (Ours)")
    private val keepTheirsButton = JButton("保留远端 (Theirs)")
    private val openIdeaMergeButton = JButton("打开 IDEA 三方合并器")
    private val retryWithHintButton = JButton("补充意图让 AI 重试")
    private val skipManualButton = JButton("跳过手动处理")

    init {
        title = "AI VCS Helper - 一键解决冲突 ($rootPath)"
        setCancelButtonText("关闭")
        init()
        wireListeners()
        runScanAndAnalyzeInBackground()
    }

    override fun createActions(): Array<Action> = arrayOf(cancelAction)

    override fun createCenterPanel(): JComponent {
        diffPanel = DiffManager.getInstance().createRequestPanel(project, disposable, null)

        val root = JPanel(BorderLayout(0, 8)).apply {
            preferredSize = Dimension(1080, 680)
            border = JBUI.Borders.empty(6)
        }

        val topBar = JPanel(BorderLayout(8, 4)).apply {
            add(summaryLabel, BorderLayout.CENTER)
            val topRight = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
                add(rescanButton)
                add(applyAllButton)
            }
            add(topRight, BorderLayout.EAST)
        }
        root.add(topBar, BorderLayout.NORTH)

        val splitter = JBSplitter(false, 0.30f)
        splitter.firstComponent = buildLeftListPanel()
        splitter.secondComponent = buildRightDetailPanel()
        root.add(splitter, BorderLayout.CENTER)
        return root
    }

    private fun buildLeftListPanel(): JPanel {
        val panel = JPanel(BorderLayout()).apply {
            border = BorderFactory.createTitledBorder("冲突文件列表")
        }
        conflictList.apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = ConflictCellRenderer()
        }
        panel.add(JBScrollPane(conflictList), BorderLayout.CENTER)
        return panel
    }

    private fun buildRightDetailPanel(): JPanel {
        val panel = JPanel(BorderLayout(0, 8)).apply {
            border = BorderFactory.createTitledBorder("AI 分析与合并预览")
        }

        val metaPanel = JPanel(BorderLayout(0, 4)).apply {
            fileHeaderLabel.font = fileHeaderLabel.font.deriveFont(Font.BOLD)
            add(fileHeaderLabel, BorderLayout.NORTH)
            add(gatesStatusLabel, BorderLayout.CENTER)
            reasonTextArea.apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
            }
            add(JBScrollPane(reasonTextArea), BorderLayout.SOUTH)
        }
        panel.add(metaPanel, BorderLayout.NORTH)

        val diffContainer = JPanel(BorderLayout()).apply {
            border = BorderFactory.createTitledBorder("Diff 预览（冲突原文 vs AI 合并方案）")
            add(diffPanel.component, BorderLayout.CENTER)
        }
        panel.add(diffContainer, BorderLayout.CENTER)

        val footerActions = JPanel(BorderLayout(0, 6))
        val applyRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            confirmApplyButton.font = confirmApplyButton.font.deriveFont(Font.BOLD)
            add(confirmApplyButton)
        }
        val decisionRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            add(keepOursButton)
            add(keepTheirsButton)
            add(openIdeaMergeButton)
            add(retryWithHintButton)
            add(skipManualButton)
        }
        footerActions.add(applyRow, BorderLayout.NORTH)
        footerActions.add(decisionRow, BorderLayout.SOUTH)
        panel.add(footerActions, BorderLayout.SOUTH)

        return panel
    }

    private fun wireListeners() {
        conflictList.addListSelectionListener { e ->
            if (!e.valueIsAdjusting && !suppressSelectionListener) {
                selectedPath = conflictList.selectedValue?.conflictFile?.relativePath
                renderSelectedItemDetails()
                updateActionStates()
            }
        }

        rescanButton.addActionListener {
            runScanAndAnalyzeInBackground()
        }

        applyAllButton.addActionListener {
            runMutationInBackground("正在写入并标记全部已解决冲突...") {
                controller.applyAllResolved()
            }
        }

        confirmApplyButton.addActionListener {
            val path = selectedPath ?: return@addActionListener
            runMutationInBackground("正在写入合并结果并标记已解决: $path") {
                controller.confirmApplyResolved(path)
            }
        }

        keepOursButton.addActionListener {
            val path = selectedPath ?: return@addActionListener
            runMutationInBackground("正在保留本地版本 (Ours): $path") {
                controller.applyKeepOurs(path)
            }
        }

        keepTheirsButton.addActionListener {
            val path = selectedPath ?: return@addActionListener
            runMutationInBackground("正在保留远端版本 (Theirs): $path") {
                controller.applyKeepTheirs(path)
            }
        }

        openIdeaMergeButton.addActionListener {
            openNativeIdeaMergeDialog()
        }

        retryWithHintButton.addActionListener {
            retrySelectedItemWithUserHint()
        }

        skipManualButton.addActionListener {
            val path = selectedPath ?: return@addActionListener
            controller.markSkipped(path)
        }
    }

    private fun runScanAndAnalyzeInBackground() {
        isBusy = true
        updateActionStates()

        val settingsRepo = appServices.settingsRepository
        val profile = settingsRepo.resolveProfileForConflict()
        val apiKey = profile?.let { settingsRepo.getApiKey(it.id) }

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "AI VCS Helper: 扫描并分析冲突文件",
            true
        ) {
            private var errorMsg: String? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val cancellation = ProgressIndicatorCancellationHandle(indicator)
                try {
                    indicator.text = "正在扫描工作区冲突文件..."
                    val items = controller.scanConflicts(rootPath, scopePaths)
                    if (items.isEmpty()) return
                    indicator.text = "正在分析冲突并执行双层安全门禁..."
                    controller.analyzeAll(profile, apiKey, cancellation)
                } catch (e: AiVcsException) {
                    if (e.code != AiVcsErrorCode.CANCELLED) {
                        errorMsg = e.message
                    }
                } catch (e: Exception) {
                    errorMsg = e.message ?: e::class.java.simpleName
                }
            }

            override fun onFinished() {
                IdeaProjectSupport.invokeLaterOnEdt(contentPanel) {
                    isBusy = false
                    renderSnapshot(controller.getSnapshot())
                    if (errorMsg != null) {
                        Messages.showErrorDialog(contentPanel, "冲突扫描或分析失败：$errorMsg", "AI VCS Helper")
                    }
                }
            }
        })
    }

    private fun retrySelectedItemWithUserHint() {
        val item = selectedItem() ?: return
        val rel = item.conflictFile.relativePath
        if (item.conflictFile.conflictType != VcsConflictType.TEXT) {
            Messages.showInfoMessage(
                contentPanel,
                "${item.conflictFile.conflictType.name} 类型冲突不支持文本级 AI 重试，请选择保留本地、保留远端或跳过手动处理。",
                "提示"
            )
            return
        }

        val settingsRepo = appServices.settingsRepository
        val profile = settingsRepo.resolveProfileForConflict()
        if (profile == null) {
            Messages.showWarningDialog(
                contentPanel,
                "未配置可用 AI 模型 Profile，请先在 Settings -> Tools -> AI VCS Helper 配置后再试。",
                "AI VCS Helper"
            )
            return
        }
        val apiKey = settingsRepo.getApiKey(profile.id)

        val hint = Messages.showMultilineInputDialog(
            project,
            "请输入补充合并意图（例如：保留本地的校验逻辑，同时合并远端的新增字段）：",
            "补充意图让 AI 重试 - $rel",
            null,
            Messages.getQuestionIcon(),
            null
        )?.trim()

        if (hint.isNullOrEmpty()) return

        isBusy = true
        updateActionStates()
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "AI VCS Helper: 根据用户意图重新合并 $rel",
            true
        ) {
            private var errMsg: String? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    controller.analyzeItem(
                        relativePath = rel,
                        userHint = hint,
                        profile = profile,
                        apiKey = apiKey,
                        cancellation = ProgressIndicatorCancellationHandle(indicator)
                    )
                } catch (e: AiVcsException) {
                    if (e.code != AiVcsErrorCode.CANCELLED) errMsg = e.message
                } catch (e: Exception) {
                    errMsg = e.message ?: e::class.java.simpleName
                }
            }

            override fun onFinished() {
                IdeaProjectSupport.invokeLaterOnEdt(contentPanel) {
                    isBusy = false
                    renderSnapshot(controller.getSnapshot())
                    if (errMsg != null) {
                        Messages.showErrorDialog(contentPanel, "AI 重试失败：$errMsg", "AI VCS Helper")
                    }
                }
            }
        })
    }

    private fun openNativeIdeaMergeDialog() {
        val item = selectedItem() ?: return
        val conflict = item.conflictFile
        if (conflict.conflictType == VcsConflictType.TREE) {
            Messages.showInfoMessage(
                contentPanel,
                "树冲突（文件删改/重命名）不支持三方文本合并窗，请选择「保留本地」「保留远端」或「跳过手动处理」。",
                "提示"
            )
            return
        }

        val threeWay = item.threeWayContent ?: runCatching {
            appServices.vcsService.loadThreeWayContent(rootPath, conflict)
        }.getOrNull()

        try {
            IdeaProjectSupport.runWithWriteIntent {
                val nioPath = runCatching { Paths.get(conflict.absolutePath).toAbsolutePath().normalize() }.getOrNull()
                val vFile = nioPath?.let { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(it) }
                if (vFile == null || !vFile.isValid) {
                    Messages.showErrorDialog(
                        contentPanel,
                        "无法定位本地文件（可能已被删除）: ${conflict.absolutePath}",
                        "打开三方合并器失败"
                    )
                    return@runWithWriteIntent
                }

                val charset = runCatching { Charset.forName(threeWay?.charsetName ?: "UTF-8") }
                    .getOrDefault(StandardCharsets.UTF_8)
                val oursBytes = (threeWay?.oursContent ?: "").toByteArray(charset)
                val baseBytes = (threeWay?.baseContent ?: "").toByteArray(charset)
                val theirsBytes = (threeWay?.theirsContent ?: "").toByteArray(charset)

                val mergeRequest = DiffRequestFactory.getInstance().createMergeRequest(
                    project,
                    vFile,
                    listOf(oursBytes, baseBytes, theirsBytes),
                    "三方合并 - ${conflict.relativePath}",
                    listOf("本地 (Ours)", "共同祖先 (Base)", "远端 (Theirs)")
                ) { result ->
                    IdeaProjectSupport.invokeLaterOnEdt(contentPanel) {
                        when (result) {
                            MergeResult.CANCEL -> Unit
                            MergeResult.LEFT -> {
                                runMutationInBackground("正在应用本地版本并标记已解决...") {
                                    controller.applyKeepOurs(conflict.relativePath)
                                }
                            }

                            MergeResult.RIGHT -> {
                                runMutationInBackground("正在应用远端版本并标记已解决...") {
                                    controller.applyKeepTheirs(conflict.relativePath)
                                }
                            }

                            MergeResult.RESOLVED -> {
                                runCatching { IdeaProjectSupport.saveAllDocumentsSafely() }
                                val mergedText = runCatching {
                                    if (nioPath != null && Files.isRegularFile(nioPath)) {
                                        Files.readString(nioPath, charset)
                                    } else {
                                        String(vFile.contentsToByteArray(), charset)
                                    }
                                }.getOrNull()
                                if (mergedText != null) {
                                    runMutationInBackground("正在保存三方合并结果并标记已解决...") {
                                        val ok = controller.applyExternalMergeResult(conflict.relativePath, mergedText)
                                        if (!ok) {
                                            throw IllegalStateException("合并结果仍包含冲突标记，请检查文件内容。")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                DiffManager.getInstance().showMerge(project, mergeRequest)
            }
        } catch (e: Exception) {
            Messages.showErrorDialog(
                contentPanel,
                "无法打开 IDEA 三方合并器: ${e.message ?: e::class.java.simpleName}",
                "AI VCS Helper"
            )
        }
    }

    private fun runMutationInBackground(titleText: String, action: () -> Unit) {
        isBusy = true
        updateActionStates()
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, titleText, false) {
            private var errMsg: String? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = titleText
                try {
                    action()
                } catch (e: Exception) {
                    errMsg = e.message ?: e::class.java.simpleName
                }
            }

            override fun onFinished() {
                IdeaProjectSupport.invokeLaterOnEdt(contentPanel) {
                    isBusy = false
                    renderSnapshot(controller.getSnapshot())
                    if (errMsg != null) {
                        Messages.showErrorDialog(contentPanel, errMsg!!, "操作失败")
                    }
                }
            }
        })
    }

    private fun renderSnapshot(snapshot: ConflictSessionSnapshot) {
        currentSnapshot = snapshot
        suppressSelectionListener = true
        try {
            val total = snapshot.items.size
            val ready = snapshot.items.count { it.state == ConflictItemResolutionState.READY_TO_APPLY }
            val decision = snapshot.items.count { it.state == ConflictItemResolutionState.NEEDS_DECISION }
            val applied = snapshot.items.count { it.state == ConflictItemResolutionState.APPLIED }
            val skipped = snapshot.items.count { it.state == ConflictItemResolutionState.SKIPPED }

            summaryLabel.text = if (total == 0) {
                "当前范围未检测到待处理的 VCS 冲突文件。"
            } else {
                "共 $total 个冲突：待确认应用 $ready | 需人工决策 $decision | 已解决 $applied | 已跳过 $skipped"
            }

            val prevPath = selectedPath
            listModel.clear()
            for (item in snapshot.items) {
                listModel.addElement(item)
            }

            val targetIdx = if (prevPath != null) {
                snapshot.items.indexOfFirst { it.conflictFile.relativePath == prevPath }
            } else {
                -1
            }.let { idx -> if (idx >= 0) idx else if (snapshot.items.isNotEmpty()) 0 else -1 }

            if (targetIdx >= 0) {
                conflictList.selectedIndex = targetIdx
                selectedPath = snapshot.items[targetIdx].conflictFile.relativePath
            } else {
                selectedPath = null
            }

            renderSelectedItemDetails()
            updateActionStates()
        } finally {
            suppressSelectionListener = false
        }
    }

    private fun renderSelectedItemDetails() {
        val item = selectedItem()
        if (item == null) {
            fileHeaderLabel.text = "未选中冲突文件"
            gatesStatusLabel.text = ""
            reasonTextArea.text = ""
            diffPanel.setRequest(DiffRequestFactory.getInstance().createNothingToShow("暂无冲突文件"))
            return
        }

        val conflict = item.conflictFile
        fileHeaderLabel.text = "[${conflict.conflictType.name}] ${conflict.relativePath}  (${stateDisplayText(item)})"

        val markerText = when (item.markerGatePassed) {
            true -> "冲突标记检查: 通过"
            false -> "冲突标记检查: 未通过"
            null -> "冲突标记检查: 未执行"
        }
        val syntaxText = when (item.syntaxGatePassed) {
            true -> "PSI 语法检查: 通过"
            false -> "PSI 语法检查: 未通过"
            null -> "PSI 语法检查: 未执行"
        }
        val confidenceText = item.aiResult?.let { " | 置信度: ${String.format("%.2f", it.confidence)}" }.orEmpty()
        gatesStatusLabel.text = "$markerText | $syntaxText$confidenceText"
        gatesStatusLabel.foreground = when {
            item.state == ConflictItemResolutionState.READY_TO_APPLY ||
                item.state == ConflictItemResolutionState.APPLIED -> JBColor(Color(0x1E7E34), Color(0x6AAB73))
            item.markerGatePassed == false || item.syntaxGatePassed == false -> JBColor(Color(0xB06000), Color(0xE0A526))
            else -> JBColor.GRAY
        }

        val reasonLines = buildString {
            append(item.statusReason.ifBlank { conflict.description })
            val opts = item.aiResult?.suggestedOptions.orEmpty()
            if (opts.isNotEmpty()) {
                append("\n建议操作: ").append(opts.joinToString(" / "))
            }
        }
        reasonTextArea.text = reasonLines
        reasonTextArea.caretPosition = 0

        updateDiffPreview(item)
    }

    private fun updateDiffPreview(item: ConflictWorkItem) {
        val conflict = item.conflictFile
        if (conflict.conflictType != VcsConflictType.TEXT) {
            diffPanel.setRequest(
                DiffRequestFactory.getInstance().createNothingToShow(
                    item.statusReason.ifBlank { "${conflict.conflictType.name} 冲突不支持文本级 Diff 预览" }
                )
            )
            return
        }

        val fileName = runCatching { Paths.get(conflict.relativePath).fileName?.toString() }.getOrNull() ?: conflict.relativePath
        val fileType = FileTypeRegistry.getInstance().getFileTypeByFileName(fileName)
        val contentFactory = DiffContentFactory.getInstance()
        val threeWay = item.threeWayContent
        val merged = item.aiResult?.mergedContent

        if (merged != null) {
            val leftText = threeWay?.workingContent ?: threeWay?.oursContent.orEmpty()
            val left = contentFactory.create(project, leftText, fileType)
            val right = contentFactory.create(project, merged, fileType)
            diffPanel.setRequest(
                SimpleDiffRequest(
                    "合并方案预览: ${conflict.relativePath}",
                    left,
                    right,
                    "冲突原文 (Working)",
                    "AI 合并方案"
                )
            )
        } else if (threeWay != null) {
            val left = contentFactory.create(project, threeWay.oursContent.orEmpty(), fileType)
            val right = contentFactory.create(project, threeWay.theirsContent.orEmpty(), fileType)
            diffPanel.setRequest(
                SimpleDiffRequest(
                    "本地 vs 远端: ${conflict.relativePath}",
                    left,
                    right,
                    "本地 (Ours)",
                    "远端 (Theirs)"
                )
            )
        } else {
            diffPanel.setRequest(DiffRequestFactory.getInstance().createNothingToShow("暂无三方文本内容可展示"))
        }
    }

    private fun updateActionStates() {
        val item = selectedItem()
        val canDecide = !isBusy && item != null &&
            item.state != ConflictItemResolutionState.APPLIED &&
            item.state != ConflictItemResolutionState.SKIPPED &&
            item.state != ConflictItemResolutionState.ANALYZING

        rescanButton.isEnabled = !isBusy
        applyAllButton.isEnabled = !isBusy && currentSnapshot.items.any {
            it.state == ConflictItemResolutionState.READY_TO_APPLY
        }

        confirmApplyButton.isEnabled = !isBusy && item?.state == ConflictItemResolutionState.READY_TO_APPLY
        keepOursButton.isEnabled = canDecide
        keepTheirsButton.isEnabled = canDecide
        openIdeaMergeButton.isEnabled = canDecide && item?.conflictFile?.conflictType != VcsConflictType.TREE
        retryWithHintButton.isEnabled = canDecide && item?.conflictFile?.conflictType == VcsConflictType.TEXT
        skipManualButton.isEnabled = canDecide
    }

    private fun selectedItem(): ConflictWorkItem? =
        currentSnapshot.items.firstOrNull { it.conflictFile.relativePath == selectedPath }

    private fun stateDisplayText(item: ConflictWorkItem): String = when (item.state) {
        ConflictItemResolutionState.PENDING_ANALYSIS -> "待分析"
        ConflictItemResolutionState.ANALYZING -> "分析中"
        ConflictItemResolutionState.READY_TO_APPLY -> "已生成合并方案"
        ConflictItemResolutionState.NEEDS_DECISION -> when (item.aiResult?.status) {
            ConflictResolutionStatus.UNCERTAIN -> "存疑"
            else -> "无法自动解决"
        }
        ConflictItemResolutionState.APPLIED -> "已应用"
        ConflictItemResolutionState.SKIPPED -> "已跳过"
    }

    private inner class ConflictCellRenderer : JPanel(BorderLayout(6, 2)), ListCellRenderer<ConflictWorkItem> {
        private val pathLabel = JBLabel()
        private val typeLabel = JBLabel()
        private val statusLabel = JBLabel()

        init {
            isOpaque = true
            border = JBUI.Borders.empty(6, 8)
            pathLabel.font = pathLabel.font.deriveFont(Font.BOLD)
            add(pathLabel, BorderLayout.NORTH)
            val bottom = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(typeLabel, BorderLayout.WEST)
                add(statusLabel, BorderLayout.EAST)
            }
            add(bottom, BorderLayout.SOUTH)
        }

        override fun getListCellRendererComponent(
            list: JList<out ConflictWorkItem>?,
            value: ConflictWorkItem?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean
        ): Component {
            if (value == null) return this
            pathLabel.text = value.conflictFile.relativePath
            typeLabel.text = value.conflictFile.conflictType.name
            statusLabel.text = stateDisplayText(value)

            background = if (isSelected) list?.selectionBackground else list?.background
            pathLabel.foreground = if (isSelected) list?.selectionForeground else JBColor.foreground()
            typeLabel.foreground = if (isSelected) list?.selectionForeground else JBColor.GRAY
            statusLabel.foreground = when (value.state) {
                ConflictItemResolutionState.READY_TO_APPLY,
                ConflictItemResolutionState.APPLIED -> JBColor(Color(0x1E7E34), Color(0x6AAB73))
                ConflictItemResolutionState.NEEDS_DECISION -> when (value.aiResult?.status) {
                    ConflictResolutionStatus.UNCERTAIN -> JBColor(Color(0xB06000), Color(0xE0A526))
                    else -> JBColor(Color(0xD93025), Color(0xFF6B68))
                }
                else -> JBColor.GRAY
            }
            return this
        }
    }
}
