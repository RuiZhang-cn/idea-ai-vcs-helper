package dev.local.aivcshelper.ui.precheck

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.WindowWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.local.aivcshelper.idea.IdeaProjectSupport
import dev.local.aivcshelper.model.VcsEnvironmentInfo
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.model.VcsUnversionedFile
import dev.local.aivcshelper.spi.VcsService
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

data class PreCheckRootBundle(
    val environment: VcsEnvironmentInfo,
    val unversionedFiles: List<VcsUnversionedFile>,
    val scopePaths: List<String>
)

data class PreCheckResult(
    val selectedRootPath: String,
    val scopePaths: List<String>,
    val environment: VcsEnvironmentInfo,
    val updateBeforeCommit: Boolean
)

internal data class ExtensionGroupSummary(
    val extensionKey: String,
    val totalCount: Int,
    val selectedCount: Int
)

internal object UnversionedExtensionGrouper {
    const val NO_EXTENSION_LABEL = "无后缀"
    private val LAST_MODIFIED_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun extractExtensionKey(relativePath: String): String {
        val fileName = relativePath.replace('\\', '/').substringAfterLast('/').trim()
        if (fileName.isEmpty()) return NO_EXTENSION_LABEL
        val lastDot = fileName.lastIndexOf('.')
        if (lastDot <= 0 || lastDot == fileName.lastIndex) {
            return NO_EXTENSION_LABEL
        }
        return fileName.substring(lastDot).lowercase()
    }

    fun isInTestDirectory(relativePath: String): Boolean {
        val segments = relativePath.replace('\\', '/')
            .split('/')
            .filter { it.isNotBlank() }
        if (segments.size <= 1) return false
        return segments.dropLast(1).any { seg ->
            seg.equals("test", ignoreCase = true) || seg.equals("tests", ignoreCase = true)
        }
    }

    fun formatLastModified(epochMillis: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
        if (epochMillis <= 0L) return "-"
        return Instant.ofEpochMilli(epochMillis).atZone(zoneId).format(LAST_MODIFIED_FORMATTER)
    }

    fun formatByteSize(bytes: Long): String {
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
            else -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
        }
    }

    fun summarize(
        files: List<VcsUnversionedFile>,
        selectedPaths: Set<String>
    ): List<ExtensionGroupSummary> {
        if (files.isEmpty()) return emptyList()
        val totals = LinkedHashMap<String, Int>()
        val selected = LinkedHashMap<String, Int>()
        for (file in files) {
            val key = extractExtensionKey(file.relativePath)
            totals[key] = (totals[key] ?: 0) + 1
            if (file.relativePath in selectedPaths) {
                selected[key] = (selected[key] ?: 0) + 1
            }
        }
        return totals.entries
            .map { (key, total) ->
                ExtensionGroupSummary(
                    extensionKey = key,
                    totalCount = total,
                    selectedCount = selected[key] ?: 0
                )
            }
            .sortedWith(
                compareBy<ExtensionGroupSummary> { it.extensionKey == NO_EXTENSION_LABEL }
                    .thenByDescending { it.totalCount }
                    .thenBy { it.extensionKey }
            )
    }

    fun formatCheckBoxText(summary: ExtensionGroupSummary): String {
        return if (summary.selectedCount in 1 until summary.totalCount) {
            "${summary.extensionKey} (${summary.selectedCount}/${summary.totalCount})"
        } else {
            "${summary.extensionKey} (${summary.totalCount})"
        }
    }
}

/**
 * Modal pre-check dialog shown before generating an AI split-commit plan.
 * Displays VCS environment status, update-before-commit option, and unversioned files management.
 */
class PreCheckDialog(
    private val project: Project,
    bundles: List<PreCheckRootBundle>,
    private val vcsService: VcsService,
    initialUpdateBeforeCommit: Boolean = true,
    private val onRefreshVcs: (String) -> Unit = {}
) : DialogWrapper(project, true) {

    private val mutableBundles: MutableList<PreCheckRootBundle> = bundles.toMutableList()
    private var selectedIndex: Int = 0
    private var isAddingFiles: Boolean = false

    private val rootComboBox = ComboBox<PreCheckRootBundle>()
    private val clientWarningPanel = JPanel(BorderLayout(8, 4))
    private val clientWarningLabel = JBLabel()
    private val openVcsSettingsButton = JButton("打开 VCS 设置")

    private val vcsTypeValueLabel = JBLabel()
    private val rootPathValueLabel = JBLabel()
    private val repoUrlValueLabel = JBLabel()
    private val branchValueLabel = JBLabel()
    private val clientInfoValueLabel = JBLabel()

    private val updateBeforeCommitCheckBox = JBCheckBox("提交前更新", initialUpdateBeforeCommit)

    private val unversionedCardLayout = CardLayout()
    private val unversionedContainerPanel = JPanel(unversionedCardLayout)
    private val emptyUnversionedLabel = JBLabel(DEFAULT_EMPTY_UNVERSIONED_TEXT).apply {
        foreground = JBColor(Color(0x1E7E34), Color(0x6AAB73))
    }
    private val unversionedPromptLabel = JBLabel()
    private val selectAllCheckBox = JBCheckBox("全选 / 取消全选", true)
    private val invertSelectionButton = JButton("反选")
    private val unselectTestDirButton = JButton("取消 test 目录")
    private val previewFileButton = JButton("预览文件")
    private val extensionChipsPanel = JPanel(FlowLayout(FlowLayout.LEFT, 8, 2))
    private val extensionScrollPane = JBScrollPane(extensionChipsPanel).apply {
        verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
        border = BorderFactory.createEmptyBorder()
        preferredSize = Dimension(100, JBUI.scale(34))
        minimumSize = Dimension(0, JBUI.scale(30))
    }
    private val extensionCheckBoxes = LinkedHashMap<String, JBCheckBox>()
    private val unversionedTableModel = UnversionedTableModel()
    private val unversionedTable = JBTable(unversionedTableModel)
    private val addFilesButton = JButton("加入选中文件")
    private val unversionedStatusLabel = JBLabel()
    private val unversionedFootHintLabel = JBLabel()

    private var suppressSelectAllListener = false
    private var suppressExtensionListener = false

    init {
        require(mutableBundles.isNotEmpty()) { "At least one PreCheckRootBundle is required" }
        title = "AI VCS Helper - 提交前检查"
        setOKButtonText("开始生成提交方案")
        setCancelButtonText("取消")
        init()
        configureListeners()
        populateRootComboBox()
        bindBundle(0)
    }

    fun getResult(): PreCheckResult {
        val current = mutableBundles[selectedIndex]
        return PreCheckResult(
            selectedRootPath = current.environment.rootPath,
            scopePaths = current.scopePaths,
            environment = current.environment,
            updateBeforeCommit = updateBeforeCommitCheckBox.isSelected
        )
    }

    override fun createCenterPanel(): JComponent {
        val mainPanel = JPanel(BorderLayout(0, 12)).apply {
            preferredSize = Dimension(880, 600)
            border = JBUI.Borders.empty(6)
        }

        val topStack = JPanel(GridBagLayout())
        val gbc = GridBagConstraints().apply {
            gridx = 0
            gridy = 0
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            insets = JBUI.insetsBottom(8)
        }

        if (mutableBundles.size > 1) {
            val rootSwitchPanel = JPanel(BorderLayout(8, 0)).apply {
                add(JBLabel("检测到多个 VCS 环境（可切换）:"), BorderLayout.WEST)
                add(rootComboBox, BorderLayout.CENTER)
            }
            topStack.add(rootSwitchPanel, gbc)
            gbc.gridy++
        }

        clientWarningPanel.apply {
            background = JBColor(Color(0xFDEDED), Color(0x4A2323))
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(JBColor(Color(0xD93025), Color(0xC94F4F))),
                JBUI.Borders.empty(8)
            )
            clientWarningLabel.foreground = JBColor(Color(0xA50E0E), Color(0xFF9E9E))
            add(clientWarningLabel, BorderLayout.CENTER)
            add(openVcsSettingsButton, BorderLayout.EAST)
            isVisible = false
        }
        topStack.add(clientWarningPanel, gbc)
        gbc.gridy++

        topStack.add(createEnvironmentPanel(), gbc)
        gbc.gridy++

        topStack.add(createUpdateOptionPanel(), gbc)
        mainPanel.add(topStack, BorderLayout.NORTH)
        mainPanel.add(createUnversionedFilesSection(), BorderLayout.CENTER)

        return mainPanel
    }

    private fun createEnvironmentPanel(): JPanel {
        val panel = JPanel(GridBagLayout()).apply {
            border = BorderFactory.createTitledBorder("版本控制环境信息")
        }
        val rows = listOf(
            "VCS 软件:" to vcsTypeValueLabel,
            "仓库根路径:" to rootPathValueLabel,
            "仓库地址:" to repoUrlValueLabel,
            "分支 / 版本:" to branchValueLabel,
            "客户端路径与版本:" to clientInfoValueLabel
        )
        rows.forEachIndexed { rowIdx, (labelText, valueLabel) ->
            val labelGbc = GridBagConstraints().apply {
                gridx = 0
                gridy = rowIdx
                anchor = GridBagConstraints.WEST
                insets = JBUI.insets(3, 8, 3, 12)
            }
            val valueGbc = GridBagConstraints().apply {
                gridx = 1
                gridy = rowIdx
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.WEST
                insets = JBUI.insets(3, 0, 3, 8)
            }
            panel.add(JBLabel(labelText).apply { font = font.deriveFont(Font.BOLD) }, labelGbc)
            panel.add(valueLabel, valueGbc)
        }
        return panel
    }

    private fun createUpdateOptionPanel(): JPanel {
        val panel = JPanel(BorderLayout(0, 4)).apply {
            border = BorderFactory.createTitledBorder("提交策略")
        }
        val descLabel = JBLabel("将在第一笔提交前执行一次更新（仅执行一次）；若更新引发代码冲突将立即中止提交并引导至解冲突。").apply {
            foreground = JBColor.GRAY
            border = JBUI.Borders.emptyLeft(24)
        }
        panel.add(updateBeforeCommitCheckBox, BorderLayout.NORTH)
        panel.add(descLabel, BorderLayout.CENTER)
        return panel
    }

    private fun createUnversionedFilesSection(): JPanel {
        val outer = JPanel(BorderLayout()).apply {
            border = BorderFactory.createTitledBorder("未纳入版本控制的新增文件")
        }

        val emptyView = JPanel(FlowLayout(FlowLayout.LEFT, 8, 8)).apply {
            add(emptyUnversionedLabel)
        }

        val listView = JPanel(BorderLayout(0, 6)).apply {
            border = JBUI.Borders.empty(4)
        }
        val headerBar = JPanel(BorderLayout(8, 2)).apply {
            add(unversionedPromptLabel, BorderLayout.NORTH)
            val selectionControlsPanel = JPanel(BorderLayout(0, 2))
            val selectionBar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 2)).apply {
                add(selectAllCheckBox)
                add(invertSelectionButton)
                add(unselectTestDirButton)
                add(previewFileButton)
            }
            selectionControlsPanel.add(selectionBar, BorderLayout.NORTH)

            val extensionBarPanel = JPanel(BorderLayout(6, 0)).apply {
                border = JBUI.Borders.emptyLeft(4)
                add(JBLabel("按后缀勾选:").apply { foreground = JBColor.GRAY }, BorderLayout.WEST)
                add(extensionScrollPane, BorderLayout.CENTER)
            }
            selectionControlsPanel.add(extensionBarPanel, BorderLayout.SOUTH)
            add(selectionControlsPanel, BorderLayout.SOUTH)
        }
        listView.add(headerBar, BorderLayout.NORTH)

        unversionedTable.apply {
            setShowGrid(false)
            autoResizeMode = JTable.AUTO_RESIZE_OFF
            rowHeight = JBUI.scale(24)
            setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
            columnModel.getColumn(0).apply {
                minWidth = JBUI.scale(48)
                maxWidth = JBUI.scale(54)
                preferredWidth = JBUI.scale(50)
            }
            columnModel.getColumn(1).cellRenderer = FileNamePathTooltipRenderer(bold = true) { row ->
                unversionedTableModel.getPathAt(row)
            }
            columnModel.getColumn(2).cellRenderer = FileNamePathTooltipRenderer(bold = false) { row ->
                unversionedTableModel.getPathAt(row)
            }
            columnModel.getColumn(3).apply {
                minWidth = JBUI.scale(136)
                maxWidth = JBUI.scale(175)
                preferredWidth = JBUI.scale(148)
            }
            columnModel.getColumn(4).apply {
                minWidth = JBUI.scale(80)
                maxWidth = JBUI.scale(116)
                preferredWidth = JBUI.scale(92)
            }
        }
        listView.add(JBScrollPane(unversionedTable), BorderLayout.CENTER)

        val actionFooter = JPanel(BorderLayout(8, 4)).apply {
            val btnPanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                add(addFilesButton)
                add(unversionedStatusLabel)
            }
            add(btnPanel, BorderLayout.NORTH)
            unversionedFootHintLabel.apply {
                foreground = JBColor.GRAY
                text = "提示：双击文件或点击「预览文件」可查看内容；未加入版本控制的新增文件不会参与本次拆分提交。"
            }
            add(unversionedFootHintLabel, BorderLayout.SOUTH)
        }
        listView.add(actionFooter, BorderLayout.SOUTH)

        unversionedContainerPanel.add(emptyView, CARD_EMPTY)
        unversionedContainerPanel.add(listView, CARD_LIST)
        outer.add(unversionedContainerPanel, BorderLayout.CENTER)
        return outer
    }

    private fun configureListeners() {
        rootComboBox.renderer = SimpleListCellRenderer.create { label, value, _ ->
            if (value != null) {
                val env = value.environment
                val remoteText = env.repositoryUrl.ifBlank { "无远端" }
                label.text = "[${env.vcsType.name}] ${env.rootPath} ($remoteText)"
            }
        }
        rootComboBox.addActionListener {
            val idx = rootComboBox.selectedIndex
            if (idx in mutableBundles.indices && idx != selectedIndex) {
                val chosen = mutableBundles[idx]
                vcsService.selectPreferredVcsType(chosen.environment.rootPath, chosen.environment.vcsType)
                bindBundle(idx)
            }
        }

        openVcsSettingsButton.addActionListener {
            val env = mutableBundles[selectedIndex].environment
            val targetName = when (env.vcsType) {
                VcsType.GIT -> "Git"
                VcsType.SVN -> "Subversion"
                VcsType.UNKNOWN -> "Version Control"
            }
            val util = ShowSettingsUtil.getInstance()
            IdeaProjectSupport.runWithWriteIntent {
                runCatching { util.showSettingsDialog(project, targetName) }
                    .onFailure { runCatching { util.showSettingsDialog(project, "Version Control") } }
            }
        }

        selectAllCheckBox.addActionListener {
            if (!suppressSelectAllListener) {
                unversionedTableModel.setAllSelected(selectAllCheckBox.isSelected)
                refreshSelectionControls()
            }
        }

        invertSelectionButton.addActionListener {
            unversionedTableModel.invertSelection()
            refreshSelectionControls()
        }

        unselectTestDirButton.addActionListener {
            if (unversionedTableModel.unselectTestDirectoryFiles() > 0) {
                refreshSelectionControls()
            }
        }

        previewFileButton.addActionListener {
            previewSelectedUnversionedFile()
        }

        unversionedTable.selectionModel.addListSelectionListener { e ->
            if (!e.valueIsAdjusting) {
                updateButtonsEnabled()
            }
        }

        unversionedTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    val row = unversionedTable.rowAtPoint(e.point)
                    val col = unversionedTable.columnAtPoint(e.point)
                    if (row in 0 until unversionedTableModel.rowCount && col > 0) {
                        unversionedTable.setRowSelectionInterval(row, row)
                        previewUnversionedFile(unversionedTableModel.getFileAt(row))
                    }
                }
            }

            override fun mousePressed(e: MouseEvent) = maybeShowPopup(e)
            override fun mouseReleased(e: MouseEvent) = maybeShowPopup(e)

            private fun maybeShowPopup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val row = unversionedTable.rowAtPoint(e.point)
                if (row !in 0 until unversionedTableModel.rowCount) return
                unversionedTable.setRowSelectionInterval(row, row)
                val popup = JPopupMenu()
                popup.add(JMenuItem("预览文件").apply {
                    addActionListener { previewUnversionedFile(unversionedTableModel.getFileAt(row)) }
                })
                popup.show(unversionedTable, e.x, e.y)
            }
        })

        unversionedTableModel.addTableModelListener {
            refreshSelectionControls()
        }

        addFilesButton.addActionListener {
            addSelectedUnversionedFiles()
        }
    }

    private fun populateRootComboBox() {
        rootComboBox.removeAllItems()
        for (bundle in mutableBundles) {
            rootComboBox.addItem(bundle)
        }
        if (mutableBundles.isNotEmpty()) {
            rootComboBox.selectedIndex = 0
        }
    }

    private fun bindBundle(index: Int) {
        selectedIndex = index
        val bundle = mutableBundles[index]
        val env = bundle.environment

        vcsTypeValueLabel.text = when (env.vcsType) {
            VcsType.GIT -> "Git"
            VcsType.SVN -> "SVN (Subversion)"
            VcsType.UNKNOWN -> "未识别"
        }
        rootPathValueLabel.text = env.rootPath
        repoUrlValueLabel.text = env.repositoryUrl.ifBlank { "<无远端或未获取到地址>" }
        branchValueLabel.text = env.branchOrRevision.ifBlank { "<未知>" }

        if (env.clientAvailable) {
            clientInfoValueLabel.foreground = JBColor.foreground()
            val verSuffix = env.clientVersion.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            clientInfoValueLabel.text = "${env.clientPath}$verSuffix"
            clientWarningPanel.isVisible = false
        } else {
            clientInfoValueLabel.foreground = JBColor.RED
            clientInfoValueLabel.text = "${env.clientPath.ifBlank { "未检测到客户端" }}（不可用）"
            clientWarningLabel.text = env.errorMessage?.takeIf { it.isNotBlank() }
                ?: "VCS 客户端不可用，请检查 IDEA 设置或系统 PATH"
            clientWarningPanel.isVisible = true
        }

        renderUnversionedFiles(bundle.unversionedFiles, preservedStatusText = null)
        updateButtonsEnabled()
    }

    private fun renderUnversionedFiles(files: List<VcsUnversionedFile>, preservedStatusText: String?) {
        unversionedTableModel.setFiles(files)
        adjustUnversionedTableColumnWidths()
        rebuildExtensionCheckBoxes()
        if (files.isEmpty()) {
            emptyUnversionedLabel.text = if (!preservedStatusText.isNullOrBlank()) {
                "✓ $preservedStatusText"
            } else {
                DEFAULT_EMPTY_UNVERSIONED_TEXT
            }
            unversionedCardLayout.show(unversionedContainerPanel, CARD_EMPTY)
            unversionedStatusLabel.text = preservedStatusText.orEmpty()
        } else {
            unversionedCardLayout.show(unversionedContainerPanel, CARD_LIST)
            unversionedPromptLabel.text = "检测到以下 ${files.size} 个新增文件尚未加入版本控制，是否全部加入？"
            unversionedStatusLabel.text = preservedStatusText.orEmpty()
            refreshSelectionControls()
        }
    }

    private fun rebuildExtensionCheckBoxes() {
        extensionChipsPanel.removeAll()
        extensionCheckBoxes.clear()
        val summaries = unversionedTableModel.getExtensionSummaries()
        extensionScrollPane.isVisible = summaries.isNotEmpty()
        for (summary in summaries) {
            val cb = JBCheckBox(
                UnversionedExtensionGrouper.formatCheckBoxText(summary),
                summary.selectedCount == summary.totalCount && summary.totalCount > 0
            ).apply {
                toolTipText = "点击批量勾选或取消勾选所有「${summary.extensionKey}」文件（共 ${summary.totalCount} 个）"
                addActionListener {
                    if (!suppressExtensionListener) {
                        unversionedTableModel.setSelectedByExtension(summary.extensionKey, isSelected)
                        refreshSelectionControls()
                    }
                }
            }
            extensionCheckBoxes[summary.extensionKey] = cb
            extensionChipsPanel.add(cb)
        }
        extensionChipsPanel.revalidate()
        extensionChipsPanel.repaint()
    }

    private fun syncExtensionCheckBoxes() {
        val summaries = unversionedTableModel.getExtensionSummaries()
        suppressExtensionListener = true
        try {
            for (summary in summaries) {
                val cb = extensionCheckBoxes[summary.extensionKey] ?: continue
                cb.isSelected = summary.totalCount > 0 && summary.selectedCount == summary.totalCount
                cb.text = UnversionedExtensionGrouper.formatCheckBoxText(summary)
                cb.toolTipText = "已选 ${summary.selectedCount}/${summary.totalCount} 个「${summary.extensionKey}」文件，点击切换全选/全不选"
            }
            extensionChipsPanel.revalidate()
            extensionChipsPanel.repaint()
        } finally {
            suppressExtensionListener = false
        }
    }

    private fun refreshSelectionControls() {
        val total = unversionedTableModel.rowCount
        val selected = unversionedTableModel.selectedPaths().size
        suppressSelectAllListener = true
        selectAllCheckBox.isSelected = total > 0 && selected == total
        suppressSelectAllListener = false
        syncExtensionCheckBoxes()
        updateButtonsEnabled()
    }

    private fun updateButtonsEnabled() {
        val env = mutableBundles[selectedIndex].environment
        val selectedCount = unversionedTableModel.selectedPaths().size
        val totalRows = unversionedTableModel.rowCount
        val totalTest = unversionedTableModel.countTotalTestDirectoryFiles()
        val selectedTest = unversionedTableModel.countSelectedTestDirectoryFiles()
        addFilesButton.text = if (selectedCount > 0) "加入选中文件 ($selectedCount)" else "加入选中文件"
        addFilesButton.isEnabled = !isAddingFiles && env.clientAvailable && selectedCount > 0
        selectAllCheckBox.isEnabled = !isAddingFiles && totalRows > 0
        invertSelectionButton.isEnabled = !isAddingFiles && totalRows > 0
        unselectTestDirButton.isVisible = totalTest > 0
        unselectTestDirButton.text = if (selectedTest > 0) "取消 test 目录 ($selectedTest)" else "取消 test 目录"
        unselectTestDirButton.toolTipText =
            "一键取消勾选位于 test/tests 目录下的文件（当前已选 $selectedTest / 共 $totalTest 个）"
        unselectTestDirButton.isEnabled = !isAddingFiles && selectedTest > 0
        previewFileButton.isEnabled = !isAddingFiles && unversionedTable.selectedRow in 0 until totalRows
        for (cb in extensionCheckBoxes.values) {
            cb.isEnabled = !isAddingFiles
        }
        okAction.isEnabled = !isAddingFiles && env.clientAvailable
    }

    private fun previewSelectedUnversionedFile() {
        val row = unversionedTable.selectedRow
        if (row !in 0 until unversionedTableModel.rowCount) return
        previewUnversionedFile(unversionedTableModel.getFileAt(row))
    }

    private fun previewUnversionedFile(file: VcsUnversionedFile) {
        val nioPath = runCatching { Paths.get(file.absolutePath).toAbsolutePath().normalize() }.getOrNull()
        if (nioPath == null) {
            Messages.showWarningDialog(contentPanel, "文件路径无效: ${file.absolutePath}", "无法预览")
            return
        }
        runCatching { IdeaProjectSupport.saveAllDocumentsSafely() }

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "AI VCS Helper: 加载新增文件预览",
            true
        ) {
            private var fileMissing = false
            private var binaryUnsupported = false
            private var isBinaryFile = false
            private var vFile: VirtualFile? = null
            private var truncatedText: String? = null
            private var fallbackText: String? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在读取新增文件: ${file.relativePath}"
                if (!Files.isRegularFile(nioPath)) {
                    fileMissing = true
                    return
                }
                val fileType = FileTypeRegistry.getInstance().getFileTypeByFileName(nioPath.fileName.toString())
                val sizeBytes = runCatching { Files.size(nioPath) }.getOrDefault(file.sizeBytes)
                val headBytes = runCatching {
                    Files.newInputStream(nioPath).use { input ->
                        val buf = ByteArray(8192)
                        val read = input.read(buf)
                        if (read <= 0) ByteArray(0) else buf.copyOf(read)
                    }
                }.getOrDefault(ByteArray(0))
                val hasNulByte = headBytes.any { it == 0.toByte() }
                isBinaryFile = fileType.isBinary || hasNulByte

                vFile = runCatching {
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(nioPath)
                }.getOrNull()

                if (isBinaryFile) {
                    if (vFile == null || !vFile!!.isValid) {
                        binaryUnsupported = true
                    }
                    return
                }

                if (sizeBytes > PREVIEW_MAX_FULL_BYTES) {
                    val previewBytes = runCatching {
                        Files.newInputStream(nioPath).use { input ->
                            val buf = ByteArray(PREVIEW_TRUNCATE_BYTES)
                            val read = input.read(buf)
                            if (read <= 0) ByteArray(0) else buf.copyOf(read)
                        }
                    }.getOrDefault(ByteArray(0))
                    val sizeText = UnversionedExtensionGrouper.formatByteSize(sizeBytes)
                    truncatedText = "// [文件较大 ($sizeText), 仅预览前 256 KB]\n\n" +
                        String(previewBytes, StandardCharsets.UTF_8)
                } else if (vFile == null || !vFile!!.isValid) {
                    fallbackText = runCatching { Files.readString(nioPath, StandardCharsets.UTF_8) }.getOrDefault("")
                }
            }

            override fun onSuccess() {
                IdeaProjectSupport.invokeLaterOnEdt(contentPanel) {
                    if (project.isDisposed) return@invokeLaterOnEdt
                    if (fileMissing) {
                        Messages.showWarningDialog(contentPanel, "文件不存在或已被移除: ${file.absolutePath}", "无法预览")
                        return@invokeLaterOnEdt
                    }
                    if (binaryUnsupported) {
                        Messages.showInfoMessage(
                            contentPanel,
                            "该文件为二进制文件（${file.relativePath}），暂不支持文本预览。",
                            "文件预览"
                        )
                        return@invokeLaterOnEdt
                    }

                    val contentFactory = DiffContentFactory.getInstance()
                    val fileType = FileTypeRegistry.getInstance().getFileTypeByFileName(nioPath.fileName.toString())
                    val currentVFile = vFile
                    val leftContent = if (isBinaryFile) {
                        contentFactory.createEmpty()
                    } else {
                        contentFactory.create(project, "", fileType)
                    }
                    val rightContent = when {
                        truncatedText != null -> contentFactory.create(project, truncatedText!!, fileType)
                        currentVFile != null && currentVFile.isValid -> contentFactory.create(project, currentVFile)
                        else -> contentFactory.create(project, fallbackText.orEmpty(), fileType)
                    }

                    val request = SimpleDiffRequest(
                        "AI VCS Helper - 新增文件预览: ${file.relativePath}",
                        leftContent,
                        rightContent,
                        "新增前（空）",
                        "新增文件内容"
                    )
                    DiffManager.getInstance().showDiff(
                        project,
                        request,
                        DiffDialogHints(WindowWrapper.Mode.MODAL, contentPanel)
                    )
                }
            }
        })
    }

    private fun addSelectedUnversionedFiles() {
        val bundle = mutableBundles[selectedIndex]
        val selectedPaths = unversionedTableModel.selectedPaths()
        if (selectedPaths.isEmpty()) {
            Messages.showInfoMessage(contentPanel, "请至少勾选一个需要加入版本控制的文件。", "提示")
            return
        }

        isAddingFiles = true
        unversionedStatusLabel.foreground = JBColor.GRAY
        unversionedStatusLabel.text = "正在加入 ${selectedPaths.size} 个文件到版本控制..."
        updateButtonsEnabled()

        val targetIndex = selectedIndex
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "AI VCS Helper: 加入未纳管文件",
            false
        ) {
            private var addedCount: Int = 0
            private var refreshedFiles: List<VcsUnversionedFile> = bundle.unversionedFiles
            private var errorMessage: String? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在将 ${selectedPaths.size} 个新增文件加入版本控制..."
                try {
                    addedCount = vcsService.addUnversionedFiles(
                        bundle.environment.rootPath,
                        selectedPaths,
                        bundle.environment.vcsType
                    )
                    refreshedFiles = vcsService.listUnversionedFiles(
                        bundle.environment.rootPath,
                        bundle.scopePaths,
                        bundle.environment.vcsType
                    )
                    runCatching { onRefreshVcs(bundle.environment.rootPath) }
                } catch (e: Exception) {
                    errorMessage = e.message ?: e::class.java.simpleName
                }
            }

            override fun onFinished() {
                IdeaProjectSupport.invokeLaterOnEdt(contentPanel) {
                    isAddingFiles = false
                    if (errorMessage != null) {
                        unversionedStatusLabel.foreground = JBColor.RED
                        unversionedStatusLabel.text = "加入失败: $errorMessage"
                        Messages.showErrorDialog(contentPanel, errorMessage!!, "加入版本控制失败")
                        updateButtonsEnabled()
                        return@invokeLaterOnEdt
                    }

                    val updatedBundle = bundle.copy(unversionedFiles = refreshedFiles)
                    mutableBundles[targetIndex] = updatedBundle
                    if (targetIndex == selectedIndex) {
                        val successMsg = "已加入 $addedCount 个文件，将在下一步参与 AI 拆分分析"
                        unversionedStatusLabel.foreground = JBColor(Color(0x1E7E34), Color(0x6AAB73))
                        renderUnversionedFiles(refreshedFiles, successMsg)
                    }
                    updateButtonsEnabled()
                }
            }
        })
    }

    private fun adjustUnversionedTableColumnWidths() {
        val fm = unversionedTable.getFontMetrics(unversionedTable.font)
        var maxNamePx = JBUI.scale(150)
        var maxPathPx = JBUI.scale(340)
        for (i in 0 until unversionedTableModel.rowCount) {
            val fileName = unversionedTableModel.getValueAt(i, 1).toString()
            val fullPath = unversionedTableModel.getValueAt(i, 2).toString()
            maxNamePx = maxOf(maxNamePx, fm.stringWidth(fileName) + JBUI.scale(24))
            maxPathPx = maxOf(maxPathPx, fm.stringWidth(fullPath) + JBUI.scale(28))
        }
        unversionedTable.columnModel.getColumn(1).apply {
            minWidth = JBUI.scale(140)
            preferredWidth = maxNamePx.coerceIn(JBUI.scale(160), JBUI.scale(320))
        }
        unversionedTable.columnModel.getColumn(2).apply {
            minWidth = JBUI.scale(260)
            preferredWidth = maxOf(JBUI.scale(380), maxPathPx)
        }
    }

    private class FileNamePathTooltipRenderer(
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

    internal class UnversionedTableModel : AbstractTableModel() {
        private data class Row(
            val file: VcsUnversionedFile,
            val lastModifiedEpochMillis: Long,
            var selected: Boolean
        )

        private val rows = mutableListOf<Row>()

        fun setFiles(files: List<VcsUnversionedFile>) {
            rows.clear()
            files.forEach { file ->
                val resolvedMtime = if (file.lastModifiedEpochMillis > 0L) {
                    file.lastModifiedEpochMillis
                } else {
                    runCatching {
                        val p = Paths.get(file.absolutePath)
                        if (Files.isRegularFile(p)) Files.getLastModifiedTime(p).toMillis() else 0L
                    }.getOrDefault(0L).coerceAtLeast(0L)
                }
                rows.add(Row(file, resolvedMtime, selected = true))
            }
            fireTableDataChanged()
        }

        fun setAllSelected(selected: Boolean) {
            rows.forEach { it.selected = selected }
            fireTableDataChanged()
        }

        fun invertSelection() {
            rows.forEach { it.selected = !it.selected }
            fireTableDataChanged()
        }

        fun setSelectedByExtension(extensionKey: String, selected: Boolean) {
            for (row in rows) {
                if (UnversionedExtensionGrouper.extractExtensionKey(row.file.relativePath) == extensionKey) {
                    row.selected = selected
                }
            }
            fireTableDataChanged()
        }

        fun countTotalTestDirectoryFiles(): Int =
            rows.count { UnversionedExtensionGrouper.isInTestDirectory(it.file.relativePath) }

        fun countSelectedTestDirectoryFiles(): Int =
            rows.count { it.selected && UnversionedExtensionGrouper.isInTestDirectory(it.file.relativePath) }

        fun unselectTestDirectoryFiles(): Int {
            var changed = 0
            for (row in rows) {
                if (row.selected && UnversionedExtensionGrouper.isInTestDirectory(row.file.relativePath)) {
                    row.selected = false
                    changed++
                }
            }
            if (changed > 0) {
                fireTableDataChanged()
            }
            return changed
        }

        fun getExtensionSummaries(): List<ExtensionGroupSummary> {
            val files = rows.map { it.file }
            val selected = rows.filter { it.selected }.mapTo(HashSet()) { it.file.relativePath }
            return UnversionedExtensionGrouper.summarize(files, selected)
        }

        fun selectedPaths(): List<String> =
            rows.filter { it.selected }.map { it.file.relativePath }

        fun getPathAt(row: Int): String = rows[row].file.relativePath

        fun getFileAt(row: Int): VcsUnversionedFile = rows[row].file

        override fun getRowCount(): Int = rows.size

        override fun getColumnCount(): Int = 5

        override fun getColumnName(column: Int): String = when (column) {
            0 -> "加入"
            1 -> "文件名"
            2 -> "完整相对路径"
            3 -> "末次更新时间"
            4 -> "文件大小"
            else -> ""
        }

        override fun getColumnClass(columnIndex: Int): Class<*> = when (columnIndex) {
            0 -> java.lang.Boolean::class.java
            else -> String::class.java
        }

        override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean = columnIndex == 0

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val row = rows[rowIndex]
            return when (columnIndex) {
                0 -> row.selected
                1 -> row.file.relativePath.replace('\\', '/').substringAfterLast('/')
                2 -> row.file.relativePath
                3 -> UnversionedExtensionGrouper.formatLastModified(row.lastModifiedEpochMillis)
                4 -> UnversionedExtensionGrouper.formatByteSize(row.file.sizeBytes)
                else -> ""
            }
        }

        override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
            if (columnIndex == 0 && aValue is Boolean) {
                rows[rowIndex].selected = aValue
                fireTableCellUpdated(rowIndex, columnIndex)
            }
        }
    }

    private companion object {
        const val CARD_EMPTY = "EMPTY"
        const val CARD_LIST = "LIST"
        const val DEFAULT_EMPTY_UNVERSIONED_TEXT = "✓ 当前模块无未纳入版本控制的新增文件"
        const val PREVIEW_MAX_FULL_BYTES = 1_048_576L
        const val PREVIEW_TRUNCATE_BYTES = 262_144
    }
}
