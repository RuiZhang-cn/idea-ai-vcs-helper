package dev.local.aivcshelper.ui.commit

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.local.aivcshelper.idea.IdeaProjectSupport
import dev.local.aivcshelper.model.GroupCommitStatus
import dev.local.aivcshelper.model.SplitCommitGroup
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsFileStatus
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Paths
import javax.swing.BorderFactory
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTable
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

internal object SplitCommitPanelFormatting {

    fun formatCompactEnvironmentSummary(state: SplitCommitSessionState): String {
        if (state.rootPath.isBlank()) {
            return "尚未生成拆分提交方案，请在项目树或变更视图右键选择「生成提交信息（智能拆分）」。"
        }
        val env = state.environment
        val targetName = resolveCompactTargetName(state)
        val rawBranch = env?.branchOrRevision?.trim().orEmpty()
        val compactBranch = if (rawBranch.startsWith("r") && rawBranch.contains(" (")) {
            rawBranch.substringBefore(" (").trim()
        } else {
            rawBranch
        }
        return if (compactBranch.isNotBlank()) {
            "[${state.vcsType.name}] $targetName | $compactBranch"
        } else {
            "[${state.vcsType.name}] $targetName"
        }
    }

    fun formatEnvironmentTooltipHtml(state: SplitCommitSessionState): String? {
        if (state.rootPath.isBlank()) return null
        val env = state.environment
        val repoUrl = env?.repositoryUrl?.takeIf { it.isNotBlank() } ?: "<无远端或未获取到地址>"
        val branchOrRev = env?.branchOrRevision?.takeIf { it.isNotBlank() } ?: "<未知>"
        val client = env?.let {
            val ver = it.clientVersion.takeIf { v -> v.isNotBlank() }?.let { v -> " ($v)" }.orEmpty()
            "${it.clientPath}$ver"
        }.orEmpty()
        val scopes = if (state.scopePaths.isNotEmpty()) state.scopePaths.joinToString(", ") else state.rootPath
        return buildString {
            append("<html>")
            append("<b>VCS 类型:</b> ").append(escapeHtml(state.vcsType.name)).append("<br/>")
            append("<b>仓库根路径:</b> ").append(escapeHtml(state.rootPath)).append("<br/>")
            append("<b>选中范围:</b> ").append(escapeHtml(scopes)).append("<br/>")
            append("<b>分支 / 修订版:</b> ").append(escapeHtml(branchOrRev)).append("<br/>")
            append("<b>仓库地址:</b> ").append(escapeHtml(repoUrl))
            if (client.isNotBlank()) {
                append("<br/><b>客户端:</b> ").append(escapeHtml(client))
            }
            append("</html>")
        }
    }

    fun formatWarningsText(warnings: List<String>): String =
        warnings.filter { it.isNotBlank() }.joinToString("\n") { "• $it" }

    fun formatWarningsTooltipHtml(warnings: List<String>): String? {
        val clean = warnings.filter { it.isNotBlank() }
        if (clean.isEmpty()) return null
        return clean.joinToString("<br/>", prefix = "<html>", postfix = "</html>") { "• ${escapeHtml(it)}" }
    }

    private fun resolveCompactTargetName(state: SplitCommitSessionState): String {
        val normRoot = state.rootPath.replace('\\', '/').trimEnd('/')
        val subDirs = state.scopePaths
            .map { it.replace('\\', '/').trimEnd('/') }
            .filter { it.isNotBlank() && it != normRoot }
        val chosen = subDirs.minByOrNull { it.length } ?: normRoot
        val lastSeg = chosen.substringAfterLast('/')
        return lastSeg.ifBlank { chosen }
    }

    private fun escapeHtml(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}

/**
 * Non-modal ToolWindow UI panel for inspecting, editing, reordering, and committing split commit groups.
 */
class SplitCommitPanel(
    private val project: Project,
    private val service: SplitCommitService
) : JPanel(BorderLayout()), Disposable {

    private val controller: SplitCommitController = service.controller
    private var currentState: SplitCommitSessionState = controller.getState()
    private var selectedGroupId: String? = null
    private var isProgrammaticUpdate = false

    private val envSummaryLabel = JBLabel("尚未生成拆分提交方案，请在项目树或变更视图右键选择「生成提交信息（智能拆分）」。")
    private val updateCheckBox = JBCheckBox("提交前更新", true)
    private val commitAllButton = JButton("全部提交")
    private val regenerateButton = JButton("重新生成")
    private val openConflictDialogButton = JButton("一键解冲突")

    private val conflictBannerPanel = JPanel(BorderLayout(8, 4))
    private val conflictBannerLabel = JBLabel()
    private val resolveConflictNowButton = JButton("立即一键解决冲突")
    private val warningArea = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        foreground = JBColor(Color(0x8A5700), Color(0xE0A526))
        background = JBColor(Color(0xFFF8E1), Color(0x3B301B))
        border = JBUI.Borders.empty(4, 6)
    }
    private val warningScrollPane = JBScrollPane(warningArea).apply {
        verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        border = BorderFactory.createLineBorder(JBColor(Color(0xE6C67C), Color(0x6E5629)))
        preferredSize = Dimension(100, JBUI.scale(68))
        minimumSize = Dimension(0, JBUI.scale(48))
        maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(84))
        isVisible = false
    }

    private val groupListModel = DefaultListModel<SplitCommitGroup>()
    private val groupList = JBList(groupListModel)
    private val moveUpButton = JButton("上移")
    private val moveDownButton = JButton("下移")
    private val newGroupButton = JButton("新建")
    private val mergePrevButton = JButton("合并到上一组")
    private val deleteEmptyButton = JButton("删除空组")

    private val groupDetailHeaderLabel = JBLabel("未选中分组")
    private val groupRationaleArea = JBTextArea().apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        foreground = JBColor.GRAY
        border = JBUI.Borders.empty()
    }
    private val groupErrorArea = JBTextArea(3, 40)
    private val groupErrorScroll = JBScrollPane(groupErrorArea)
    private val commitMessageArea = JBTextArea(5, 40)
    private val filesTableModel = GroupFilesTableModel()
    private val filesTable = JBTable(filesTableModel)

    private val viewDiffButton = JButton("查看 Diff")
    private val moveToGroupButton = JButton("移动到其他组…")
    private val commitSingleGroupButton = JButton("提交本组")

    private val unsubscribeListener: () -> Unit

    init {
        border = JBUI.Borders.empty(6)
        buildLayout()
        wireEvents()
        unsubscribeListener = service.addStateListener { state ->
            renderState(state)
        }
    }

    override fun dispose() {
        unsubscribeListener()
    }

    private fun buildLayout() {
        val topContainer = JPanel(BorderLayout(0, 4))

        val toolbarRow = JPanel(BorderLayout(8, 4)).apply {
            border = JBUI.Borders.emptyBottom(4)
            envSummaryLabel.minimumSize = Dimension(0, JBUI.scale(18))
            add(envSummaryLabel, BorderLayout.CENTER)
            val rightActions = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
                add(updateCheckBox)
                add(commitAllButton)
                add(regenerateButton)
                add(openConflictDialogButton)
            }
            add(rightActions, BorderLayout.EAST)
        }
        topContainer.add(toolbarRow, BorderLayout.NORTH)

        val bannersPanel = JPanel(BorderLayout(0, 4))
        conflictBannerPanel.apply {
            background = JBColor(Color(0xFDEDED), Color(0x4A2323))
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(JBColor(Color(0xD93025), Color(0xC94F4F))),
                JBUI.Borders.empty(6)
            )
            conflictBannerLabel.foreground = JBColor(Color(0xA50E0E), Color(0xFF9E9E))
            add(conflictBannerLabel, BorderLayout.CENTER)
            add(resolveConflictNowButton, BorderLayout.EAST)
            isVisible = false
        }
        bannersPanel.add(conflictBannerPanel, BorderLayout.NORTH)
        bannersPanel.add(warningScrollPane, BorderLayout.SOUTH)
        topContainer.add(bannersPanel, BorderLayout.CENTER)
        add(topContainer, BorderLayout.NORTH)

        val splitter = JBSplitter(false, 0.35f)
        splitter.firstComponent = buildLeftGroupListPanel()
        splitter.secondComponent = buildRightGroupDetailPanel()
        add(splitter, BorderLayout.CENTER)
    }

    private fun buildLeftGroupListPanel(): JPanel {
        val panel = JPanel(BorderLayout(0, 4)).apply {
            border = BorderFactory.createTitledBorder("拆分提交分组列表")
        }

        val groupActionToolbar = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply {
            add(moveUpButton)
            add(moveDownButton)
            add(newGroupButton)
            add(mergePrevButton)
            add(deleteEmptyButton)
        }
        panel.add(groupActionToolbar, BorderLayout.NORTH)

        groupList.apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = GroupListCellRenderer()
        }
        panel.add(JBScrollPane(groupList), BorderLayout.CENTER)
        return panel
    }

    private fun buildRightGroupDetailPanel(): JPanel {
        val panel = JPanel(BorderLayout(0, 6)).apply {
            border = BorderFactory.createTitledBorder("分组详情与文件预览")
        }

        val detailTop = JPanel(BorderLayout(0, 4))
        val headerMetaPanel = JPanel(BorderLayout(0, 2)).apply {
            groupDetailHeaderLabel.font = groupDetailHeaderLabel.font.deriveFont(Font.BOLD)
            add(groupDetailHeaderLabel, BorderLayout.NORTH)
            add(groupRationaleArea, BorderLayout.CENTER)
        }
        detailTop.add(headerMetaPanel, BorderLayout.NORTH)

        groupErrorArea.apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            foreground = JBColor(Color(0xA50E0E), Color(0xFF9E9E))
            background = JBColor(Color(0xFFF3F3), Color(0x3D2222))
        }
        groupErrorScroll.isVisible = false
        detailTop.add(groupErrorScroll, BorderLayout.CENTER)

        val messagePanel = JPanel(BorderLayout(0, 4)).apply {
            add(JBLabel("Commit Message（可直接编辑）:"), BorderLayout.NORTH)
            commitMessageArea.apply {
                lineWrap = true
                wrapStyleWord = true
            }
            add(JBScrollPane(commitMessageArea), BorderLayout.CENTER)
        }
        detailTop.add(messagePanel, BorderLayout.SOUTH)
        panel.add(detailTop, BorderLayout.NORTH)

        val filesPanel = JPanel(BorderLayout(0, 4))
        val filesToolbar = JPanel(BorderLayout()).apply {
            add(JBLabel("组内文件（双击打开 IDEA 原生 Diff 对比）:"), BorderLayout.WEST)
            val fileBtnGroup = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply {
                add(viewDiffButton)
                add(moveToGroupButton)
            }
            add(fileBtnGroup, BorderLayout.EAST)
        }
        filesPanel.add(filesToolbar, BorderLayout.NORTH)

        filesTable.apply {
            setShowGrid(false)
            autoResizeMode = JTable.AUTO_RESIZE_OFF
            rowHeight = JBUI.scale(24)
            columnModel.getColumn(0).apply {
                minWidth = JBUI.scale(48)
                maxWidth = JBUI.scale(54)
                preferredWidth = JBUI.scale(50)
            }
            columnModel.getColumn(1).cellRenderer = FileCellRenderer(bold = true) { row ->
                filesTableModel.getPathAt(row)
            }
            columnModel.getColumn(2).cellRenderer = FileCellRenderer(bold = false) { row ->
                filesTableModel.getPathAt(row)
            }
            columnModel.getColumn(3).apply {
                minWidth = JBUI.scale(84)
                maxWidth = JBUI.scale(116)
                preferredWidth = JBUI.scale(96)
            }
        }
        filesPanel.add(JBScrollPane(filesTable), BorderLayout.CENTER)
        panel.add(filesPanel, BorderLayout.CENTER)

        val bottomBar = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 2)).apply {
            add(commitSingleGroupButton)
        }
        panel.add(bottomBar, BorderLayout.SOUTH)
        return panel
    }

    private fun wireEvents() {
        updateCheckBox.addActionListener {
            if (!isProgrammaticUpdate) {
                controller.setUpdateBeforeCommit(updateCheckBox.isSelected)
            }
        }

        commitAllButton.addActionListener {
            runCommitInBackground(singleGroupId = null)
        }

        commitSingleGroupButton.addActionListener {
            val groupId = selectedGroupId ?: return@addActionListener
            runCommitInBackground(singleGroupId = groupId)
        }

        regenerateButton.addActionListener {
            service.regenerateCurrentPlan()
        }

        val openConflictAction = {
            val state = controller.getState()
            val root = state.rootPath.ifBlank { project.basePath.orEmpty() }
            if (root.isNotBlank()) {
                service.openConflictResolver(root, state.scopePaths.ifEmpty { listOf(root) })
            }
        }
        openConflictDialogButton.addActionListener { openConflictAction() }
        resolveConflictNowButton.addActionListener { openConflictAction() }

        groupList.addListSelectionListener { e ->
            if (!e.valueIsAdjusting && !isProgrammaticUpdate) {
                selectedGroupId = groupList.selectedValue?.id
                renderSelectedGroupDetails()
                updateActionStates()
            }
        }

        moveUpButton.addActionListener {
            selectedGroupId?.let { controller.moveGroupUp(it) }
        }
        moveDownButton.addActionListener {
            selectedGroupId?.let { controller.moveGroupDown(it) }
        }
        newGroupButton.addActionListener {
            val created = controller.createEmptyGroup()
            selectedGroupId = created.id
            renderState(controller.getState())
        }
        mergePrevButton.addActionListener {
            val currentIdx = currentState.groups.indexOfFirst { it.id == selectedGroupId }
            if (currentIdx > 0) {
                val prevId = currentState.groups[currentIdx - 1].id
                if (controller.mergeGroupIntoPrevious(currentState.groups[currentIdx].id)) {
                    selectedGroupId = prevId
                    renderState(controller.getState())
                }
            }
        }
        deleteEmptyButton.addActionListener {
            selectedGroupId?.let { controller.deleteEmptyGroup(it) }
        }

        commitMessageArea.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = syncMessage()
            override fun removeUpdate(e: DocumentEvent?) = syncMessage()
            override fun changedUpdate(e: DocumentEvent?) = syncMessage()

            private fun syncMessage() {
                if (isProgrammaticUpdate) return
                val groupId = selectedGroupId ?: return
                controller.updateCommitMessage(groupId, commitMessageArea.text)
            }
        })

        filesTableModel.onSelectionToggled = { relPath, selected ->
            selectedGroupId?.let { controller.setFileSelected(it, relPath, selected) }
        }

        filesTable.selectionModel.addListSelectionListener { e ->
            if (!e.valueIsAdjusting) {
                updateActionStates()
            }
        }

        viewDiffButton.addActionListener {
            val row = filesTable.selectedRow
            if (row >= 0) {
                showNativeDiffForFile(filesTableModel.getPathAt(row))
            }
        }

        moveToGroupButton.addActionListener {
            val row = filesTable.selectedRow
            if (row >= 0) {
                promptMoveFileToGroup(filesTableModel.getPathAt(row))
            }
        }

        filesTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    val row = filesTable.rowAtPoint(e.point)
                    if (row >= 0) {
                        showNativeDiffForFile(filesTableModel.getPathAt(row))
                    }
                }
            }

            override fun mousePressed(e: MouseEvent) = maybeShowPopup(e)
            override fun mouseReleased(e: MouseEvent) = maybeShowPopup(e)

            private fun maybeShowPopup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val row = filesTable.rowAtPoint(e.point)
                if (row >= 0) {
                    filesTable.setRowSelectionInterval(row, row)
                    val path = filesTableModel.getPathAt(row)
                    val menu = JPopupMenu().apply {
                        add(JMenuItem("查看 IDEA Diff").apply {
                            addActionListener { showNativeDiffForFile(path) }
                        })
                        add(JMenuItem("移动到其他组…").apply {
                            isEnabled = isGroupEditable(selectedGroup())
                            addActionListener { promptMoveFileToGroup(path) }
                        })
                    }
                    menu.show(e.component, e.x, e.y)
                }
            }
        })
    }

    private fun renderState(state: SplitCommitSessionState) {
        currentState = state
        isProgrammaticUpdate = true
        try {
            envSummaryLabel.text = SplitCommitPanelFormatting.formatCompactEnvironmentSummary(state)
            envSummaryLabel.toolTipText = SplitCommitPanelFormatting.formatEnvironmentTooltipHtml(state)

            updateCheckBox.isSelected = state.updateBeforeCommit
            updateCheckBox.isEnabled = !state.alreadyUpdatedThisSession && !state.isExecuting && state.groups.isNotEmpty()
            updateCheckBox.text = if (state.alreadyUpdatedThisSession) {
                "提交前更新（本轮已更新）"
            } else {
                "提交前更新"
            }

            if (state.blockedByUpdateConflict) {
                val count = state.conflictedFiles.size
                val fileSummary = if (count > 0) "（共 $count 个冲突文件）" else ""
                conflictBannerLabel.text = "提交前更新产生文件冲突$fileSummary，已中止全部提交，请先解决冲突！"
                conflictBannerPanel.isVisible = true
            } else {
                conflictBannerPanel.isVisible = false
            }

            if (state.warnings.isNotEmpty()) {
                warningArea.text = SplitCommitPanelFormatting.formatWarningsText(state.warnings)
                warningArea.caretPosition = 0
                val warningsHtml = SplitCommitPanelFormatting.formatWarningsTooltipHtml(state.warnings)
                warningArea.toolTipText = warningsHtml
                warningScrollPane.toolTipText = warningsHtml
                warningScrollPane.isVisible = true
            } else {
                warningArea.text = ""
                warningArea.toolTipText = null
                warningScrollPane.toolTipText = null
                warningScrollPane.isVisible = false
            }

            val previousSelectedId = selectedGroupId
            groupListModel.clear()
            for (group in state.groups) {
                groupListModel.addElement(group)
            }
            val targetIdx = when {
                previousSelectedId != null -> state.groups.indexOfFirst { it.id == previousSelectedId }
                else -> -1
            }.let { idx -> if (idx >= 0) idx else if (state.groups.isNotEmpty()) 0 else -1 }

            if (targetIdx >= 0) {
                groupList.selectedIndex = targetIdx
                selectedGroupId = state.groups[targetIdx].id
            } else {
                selectedGroupId = null
            }

            renderSelectedGroupDetails()
            updateActionStates()
        } finally {
            isProgrammaticUpdate = false
        }
    }

    private fun renderSelectedGroupDetails() {
        val group = selectedGroup()
        val prevProgrammatic = isProgrammaticUpdate
        isProgrammaticUpdate = true
        try {
            if (group == null) {
                groupDetailHeaderLabel.text = "未选中分组"
                groupRationaleArea.text = ""
                groupRationaleArea.toolTipText = null
                groupRationaleArea.isVisible = false
                groupErrorScroll.isVisible = false
                commitMessageArea.text = ""
                commitMessageArea.isEditable = false
                filesTableModel.setGroupFiles(emptyList(), emptySet(), emptyList())
                adjustFilesTableColumnWidths()
                return
            }

            val hashSuffix = group.revisionOrHash?.takeIf { it.isNotBlank() }?.let { " | 提交号: $it" }.orEmpty()
            groupDetailHeaderLabel.text =
                "#${group.orderIndex + 1} [${statusLabel(group.status)}] ${group.title}$hashSuffix"
            val rationale = group.rationale.trim()
            if (rationale.isNotBlank()) {
                val rationaleText = "拆分理由: $rationale"
                groupRationaleArea.text = rationaleText
                groupRationaleArea.toolTipText = rationaleText
                groupRationaleArea.caretPosition = 0
                groupRationaleArea.isVisible = true
            } else {
                groupRationaleArea.text = ""
                groupRationaleArea.toolTipText = null
                groupRationaleArea.isVisible = false
            }

            if (!group.lastError.isNullOrBlank()) {
                groupErrorArea.text = "失败原因: ${group.lastError}"
                groupErrorScroll.isVisible = true
            } else {
                groupErrorArea.text = ""
                groupErrorScroll.isVisible = false
            }

            if (commitMessageArea.text != group.commitMessage) {
                commitMessageArea.text = group.commitMessage
                commitMessageArea.caretPosition = 0
            }
            commitMessageArea.isEditable = isGroupEditable(group) && !currentState.isExecuting

            filesTableModel.setGroupFiles(
                filePaths = group.filePaths,
                selectedPaths = group.selectedFilePaths,
                changedFiles = currentState.changedFiles
            )
            filesTableModel.editable = isGroupEditable(group) && !currentState.isExecuting
            adjustFilesTableColumnWidths()
        } finally {
            isProgrammaticUpdate = prevProgrammatic
        }
    }

    private fun updateActionStates() {
        val executing = currentState.isExecuting
        val hasGroups = currentState.groups.isNotEmpty()
        val group = selectedGroup()
        val groupIdx = currentState.groups.indexOfFirst { it.id == group?.id }
        val editable = isGroupEditable(group)

        commitAllButton.text = if (controller.hasCommittedOrFailedGroups() && controller.hasRemainingPendingGroups()) {
            "继续提交剩余组"
        } else {
            "全部提交"
        }
        commitAllButton.isEnabled = !executing && controller.hasRemainingPendingGroups()
        regenerateButton.isEnabled = !executing && hasGroups
        openConflictDialogButton.isEnabled = !executing && (currentState.rootPath.isNotBlank() || !project.basePath.isNullOrBlank())

        moveUpButton.isEnabled = !executing && group != null && groupIdx > 0
        moveDownButton.isEnabled = !executing && group != null && groupIdx in 0 until currentState.groups.lastIndex
        newGroupButton.isEnabled = !executing && currentState.rootPath.isNotBlank()
        mergePrevButton.isEnabled = !executing && group != null && groupIdx > 0 &&
            editable && isGroupEditable(currentState.groups[groupIdx - 1])
        deleteEmptyButton.isEnabled = !executing && group != null && editable && group.filePaths.isEmpty()

        val hasSelectedRow = filesTable.selectedRow >= 0
        viewDiffButton.isEnabled = hasSelectedRow
        moveToGroupButton.isEnabled = !executing && editable && hasSelectedRow &&
            currentState.groups.any { it.id != group?.id && isGroupEditable(it) }

        val selectedFilesInGroup = group?.filePaths?.count { it in group.selectedFilePaths } ?: 0
        commitSingleGroupButton.isEnabled = !executing && editable && selectedFilesInGroup > 0
    }

    private fun selectedGroup(): SplitCommitGroup? =
        currentState.groups.firstOrNull { it.id == selectedGroupId }

    private fun isGroupEditable(group: SplitCommitGroup?): Boolean =
        group != null && group.status != GroupCommitStatus.SUCCESS && group.status != GroupCommitStatus.RUNNING

    private fun promptMoveFileToGroup(relativePath: String) {
        val fromGroup = selectedGroup() ?: return
        val targets = currentState.groups.filter { it.id != fromGroup.id && isGroupEditable(it) }
        if (targets.isEmpty()) {
            Messages.showInfoMessage(this, "当前没有其他可移动到的目标分组，请先新建空白组。", "移动到其他组")
            return
        }
        val options = targets.map { "#${it.orderIndex + 1} ${it.title}" }.toTypedArray()
        val chosen = Messages.showChooseDialog(
            project,
            "将文件「$relativePath」移动到哪个提交组？",
            "移动到其他组",
            Messages.getQuestionIcon(),
            options,
            options.first()
        )
        if (chosen in targets.indices) {
            controller.moveFileToGroup(relativePath, fromGroup.id, targets[chosen].id)
        }
    }

    private fun showNativeDiffForFile(relativePath: String) {
        val state = controller.getState()
        if (state.rootPath.isBlank()) return
        val changed = controller.findChangedFile(relativePath)
        val absPath = changed?.absolutePath?.takeIf { it.isNotBlank() }
            ?: Paths.get(state.rootPath, relativePath).toAbsolutePath().normalize().toString()
        val nioPath = Paths.get(absPath)

        runCatching { IdeaProjectSupport.saveAllDocumentsSafely() }

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "AI VCS Helper: 加载文件 Diff 对比",
            true
        ) {
            private var vFile: VirtualFile? = null
            private var beforeContentStr: String? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在读取文件变更内容: $relativePath"
                val foundFile = runCatching {
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(nioPath)
                }.getOrNull()
                vFile = foundFile
                if (foundFile != null) {
                    beforeContentStr = runCatching {
                        ChangeListManager.getInstance(project).getChange(foundFile)?.beforeRevision?.content
                    }.getOrNull()
                }
            }

            override fun onSuccess() {
                IdeaProjectSupport.invokeLaterOnEdt(this@SplitCommitPanel) {
                    if (project.isDisposed) return@invokeLaterOnEdt
                    val fileType = FileTypeRegistry.getInstance().getFileTypeByFileName(nioPath.fileName.toString())
                    val contentFactory = DiffContentFactory.getInstance()
                    val currentVFile = vFile
                    val loadedBefore = beforeContentStr

                    val leftContent = if (loadedBefore != null) {
                        contentFactory.create(project, loadedBefore, fileType)
                    } else if (changed != null && changed.status == VcsFileStatus.ADDED) {
                        contentFactory.create(project, "", fileType)
                    } else {
                        contentFactory.create(project, changed?.diffText.orEmpty())
                    }

                    val rightContent = if (currentVFile != null && currentVFile.isValid) {
                        contentFactory.create(project, currentVFile)
                    } else {
                        contentFactory.create(project, changed?.diffText.orEmpty(), fileType)
                    }

                    val leftTitle = if (loadedBefore != null || changed?.status == VcsFileStatus.ADDED) {
                        "变更前 (Base)"
                    } else {
                        "Unified Diff 预览"
                    }
                    val request = SimpleDiffRequest(
                        "AI VCS Helper - 文件对比: $relativePath",
                        leftContent,
                        rightContent,
                        leftTitle,
                        "当前工作区"
                    )
                    DiffManager.getInstance().showDiff(project, request)
                }
            }
        })
    }

    private fun runCommitInBackground(singleGroupId: String?) {
        IdeaProjectSupport.saveAllDocumentsSafely()
        val taskTitle = if (singleGroupId == null) {
            "AI VCS Helper: 执行拆分提交"
        } else {
            "AI VCS Helper: 提交指定分组"
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, taskTitle, false) {
            private var report: CommitExecutionReport? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在执行提交前检查与 VCS 提交..."
                report = if (singleGroupId == null) {
                    controller.commitAllRemaining()
                } else {
                    controller.commitSingleGroup(singleGroupId)
                }
            }

            override fun onFinished() {
                val res = report ?: return
                IdeaProjectSupport.invokeLaterOnEdt {
                    when (res.outcome) {
                        CommitExecutionOutcome.COMPLETED -> {
                            service.notify(res.summary, NotificationType.INFORMATION)
                        }

                        CommitExecutionOutcome.NOTHING_TO_COMMIT -> {
                            Messages.showInfoMessage(project, res.summary, "AI VCS Helper")
                        }

                        CommitExecutionOutcome.STOPPED_ON_UPDATE_CONFLICT -> {
                            val choice = Messages.showOkCancelDialog(
                                project,
                                "提交前更新产生文件冲突，请先解决冲突后再提交。\n\n冲突文件：\n${
                                    res.conflictedFiles.joinToString("\n")
                                }",
                                "AI VCS Helper - 更新冲突中断",
                                "立即一键解决冲突",
                                "稍后处理",
                                Messages.getErrorIcon()
                            )
                            if (choice == Messages.OK) {
                                val st = controller.getState()
                                service.openConflictResolver(
                                    st.rootPath,
                                    st.scopePaths.ifEmpty { listOf(st.rootPath) }
                                )
                            }
                        }

                        CommitExecutionOutcome.STOPPED_ON_GROUP_FAILURE -> {
                            Messages.showErrorDialog(
                                project,
                                "${res.summary}\n\n请修复报错后点击「继续提交剩余组」。",
                                "AI VCS Helper - 提交中断"
                            )
                        }
                    }
                }
            }
        })
    }

    private fun statusLabel(status: GroupCommitStatus): String = when (status) {
        GroupCommitStatus.PENDING -> "待提交"
        GroupCommitStatus.RUNNING -> "提交中"
        GroupCommitStatus.SUCCESS -> "已提交"
        GroupCommitStatus.FAILED -> "失败"
    }

    private inner class GroupListCellRenderer : JPanel(BorderLayout(6, 2)), ListCellRenderer<SplitCommitGroup> {
        private val titleLabel = JBLabel()
        private val metaLabel = JBLabel()
        private val badgeLabel = JBLabel()

        init {
            isOpaque = true
            border = JBUI.Borders.empty(6, 8)
            titleLabel.font = titleLabel.font.deriveFont(Font.BOLD)
            metaLabel.foreground = JBColor.GRAY
            add(titleLabel, BorderLayout.NORTH)
            val bottom = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(metaLabel, BorderLayout.WEST)
                add(badgeLabel, BorderLayout.EAST)
            }
            add(bottom, BorderLayout.SOUTH)
        }

        override fun getListCellRendererComponent(
            list: JList<out SplitCommitGroup>?,
            value: SplitCommitGroup?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean
        ): Component {
            if (value == null) return this
            titleLabel.text = "#${value.orderIndex + 1}  ${value.title}"
            val selectedCount = value.filePaths.count { it in value.selectedFilePaths }
            metaLabel.text = "文件: $selectedCount/${value.filePaths.size}"
            badgeLabel.text = statusLabel(value.status)

            background = if (isSelected) list?.selectionBackground else list?.background
            titleLabel.foreground = if (isSelected) list?.selectionForeground else JBColor.foreground()
            metaLabel.foreground = if (isSelected) list?.selectionForeground else JBColor.GRAY
            badgeLabel.foreground = when (value.status) {
                GroupCommitStatus.PENDING -> JBColor.GRAY
                GroupCommitStatus.RUNNING -> JBColor(Color(0x1A73E8), Color(0x6897BB))
                GroupCommitStatus.SUCCESS -> JBColor(Color(0x1E7E34), Color(0x6AAB73))
                GroupCommitStatus.FAILED -> JBColor(Color(0xD93025), Color(0xFF6B68))
            }
            return this
        }
    }

    private fun adjustFilesTableColumnWidths() {
        val fm = filesTable.getFontMetrics(filesTable.font)
        var maxNamePx = JBUI.scale(150)
        var maxPathPx = JBUI.scale(340)
        for (i in 0 until filesTableModel.rowCount) {
            val fileName = filesTableModel.getValueAt(i, 1).toString()
            val fullPath = filesTableModel.getValueAt(i, 2).toString()
            maxNamePx = maxOf(maxNamePx, fm.stringWidth(fileName) + JBUI.scale(24))
            maxPathPx = maxOf(maxPathPx, fm.stringWidth(fullPath) + JBUI.scale(28))
        }
        filesTable.columnModel.getColumn(1).apply {
            minWidth = JBUI.scale(140)
            preferredWidth = maxNamePx.coerceIn(JBUI.scale(160), JBUI.scale(320))
        }
        filesTable.columnModel.getColumn(2).apply {
            minWidth = JBUI.scale(260)
            preferredWidth = maxOf(JBUI.scale(380), maxPathPx)
        }
    }

    private class FileCellRenderer(
        private val bold: Boolean,
        private val fullPathProvider: (Int) -> String
    ) : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable?,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int
        ): Component {
            val comp = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            if (bold) {
                comp.font = comp.font.deriveFont(Font.BOLD)
            }
            toolTipText = runCatching { fullPathProvider(row) }.getOrNull() ?: value?.toString()
            return comp
        }
    }

    private class GroupFilesTableModel : AbstractTableModel() {
        private data class FileRow(val path: String, var selected: Boolean, val statusText: String)

        private val rows = mutableListOf<FileRow>()
        var editable: Boolean = true
        var onSelectionToggled: ((String, Boolean) -> Unit)? = null

        fun setGroupFiles(
            filePaths: List<String>,
            selectedPaths: Set<String>,
            changedFiles: List<VcsChangedFile>
        ) {
            rows.clear()
            val byPath = changedFiles.associateBy { it.relativePath.replace('\\', '/') }
            for (path in filePaths) {
                val changed = byPath[path.replace('\\', '/')]
                val statusName = changed?.status?.name ?: "MODIFIED"
                rows.add(FileRow(path, path in selectedPaths, statusName))
            }
            fireTableDataChanged()
        }

        fun getPathAt(row: Int): String = rows[row].path

        override fun getRowCount(): Int = rows.size
        override fun getColumnCount(): Int = 4
        override fun getColumnName(column: Int): String = when (column) {
            0 -> "提交"
            1 -> "文件名"
            2 -> "完整相对路径"
            3 -> "变更状态"
            else -> ""
        }

        override fun getColumnClass(columnIndex: Int): Class<*> = when (columnIndex) {
            0 -> java.lang.Boolean::class.java
            else -> String::class.java
        }

        override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean =
            editable && columnIndex == 0

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val row = rows[rowIndex]
            return when (columnIndex) {
                0 -> row.selected
                1 -> row.path.replace('\\', '/').substringAfterLast('/')
                2 -> row.path
                3 -> row.statusText
                else -> ""
            }
        }

        override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
            if (columnIndex == 0 && aValue is Boolean && editable) {
                rows[rowIndex].selected = aValue
                fireTableCellUpdated(rowIndex, columnIndex)
                onSelectionToggled?.invoke(rows[rowIndex].path, aValue)
            }
        }
    }
}
