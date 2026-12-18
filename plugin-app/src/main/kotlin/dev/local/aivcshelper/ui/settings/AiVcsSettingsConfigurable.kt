package dev.local.aivcshelper.ui.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.serviceContainer.NonInjectable
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.local.aivcshelper.idea.AiVcsAppServices
import dev.local.aivcshelper.idea.IdeaProjectSupport
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.AiRoutingSettings
import dev.local.aivcshelper.model.CommitConventionSettings
import dev.local.aivcshelper.model.CommitLanguage
import dev.local.aivcshelper.model.CommitStyle
import dev.local.aivcshelper.model.ConnectionTestResult
import dev.local.aivcshelper.model.PluginSettingsSnapshot
import dev.local.aivcshelper.model.ProxyMode
import dev.local.aivcshelper.settings.AiProfileTemplate
import dev.local.aivcshelper.settings.DefaultSettingsRepository
import dev.local.aivcshelper.spi.AiGatewayClient
import dev.local.aivcshelper.spi.SettingsRepository
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.util.UUID
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JSpinner
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.SpinnerNumberModel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel

/**
 * Settings page under `Settings -> Tools -> AI VCS Helper`.
 * Lazily constructs Swing/IDEA UI widgets in [createComponent] so instantiating
 * the configurable during IDE discovery or headless tests does not trigger UI scale init.
 */
class AiVcsSettingsConfigurable @NonInjectable constructor(
    private val settingsRepository: SettingsRepository,
    private val aiGatewayClient: AiGatewayClient
) : SearchableConfigurable {

    constructor() : this(
        settingsRepository = AiVcsAppServices.getInstance().settingsRepository,
        aiGatewayClient = AiVcsAppServices.getInstance().aiGatewayClient
    )

    private data class ProfileDraft(
        var profile: AiProfile,
        var apiKey: String?,
        var apiKeyDirty: Boolean
    )

    private data class RoutingProfileOption(
        val id: String,
        val displayLabel: String
    )

    private class UiControls {
        val rootPanel = JPanel(BorderLayout(0, 10))

        val profileListModel = DefaultListModel<ProfileDraft>()
        val profileList = JBList(profileListModel)
        val addTemplateButton = JButton("模板新增…")
        val duplicateButton = JButton("复制")
        val deleteButton = JButton("删除")

        val nameField = JBTextField()
        val baseUrlField = JBTextField()
        val modelField = JBTextField()
        val apiKeyField = JBPasswordField()
        val timeoutSpinner = JSpinner(SpinnerNumberModel(60, 10, 300, 5))

        val proxyDirectRadio = JRadioButton("DIRECT（直连，内网模型推荐）")
        val proxyFollowIdeRadio = JRadioButton("FOLLOW_IDE（跟随 IDEA 全局代理）")
        val proxyCustomRadio = JRadioButton("CUSTOM_HTTP（自定义代理）")
        val customProxyHostField = JBTextField(16)
        val customProxyPortSpinner = JSpinner(SpinnerNumberModel(8080, 1, 65535, 1))
        val allowSelfSignedSslCheckBox = JBCheckBox("允许自签名 SSL 证书（仅限可信企业内网网关）")

        val headersTableModel = HeadersTableModel()
        val headersTable = JBTable(headersTableModel)
        val addHeaderButton = JButton("添加 Header")
        val removeHeaderButton = JButton("删除选中 Header")

        val testConnectionButton = JButton("测试连接")
        val testResultLabel = JBLabel()

        val splitRoutingCombo = ComboBox<RoutingProfileOption>()
        val conflictRoutingCombo = ComboBox<RoutingProfileOption>()

        val commitStyleCombo = ComboBox(CommitStyle.entries.toTypedArray())
        val commitLanguageCombo = ComboBox(CommitLanguage.entries.toTypedArray())
        val ticketPrefixField = JBTextField()
        val customPromptArea = JBTextArea(3, 30)
        val enableSensitiveScanCheckBox = JBCheckBox("发送 Diff 给模型前检测疑似密钥/凭证并提醒", true)
        val defaultUpdateBeforeCommitCheckBox = JBCheckBox("提交前检查弹窗默认勾选「提交前更新」", true)
    }

    private var ui: UiControls? = null
    private val drafts = mutableListOf<ProfileDraft>()
    private var selectedProfileIndex: Int = -1
    private var suppressUiEvents = false

    override fun getId(): String = CONFIGURABLE_ID

    override fun getDisplayName(): String = "AI VCS Helper"

    override fun createComponent(): JComponent {
        val controls = UiControls()
        ui = controls

        controls.rootPanel.apply {
            preferredSize = Dimension(920, 680)
            border = JBUI.Borders.empty(6)
        }

        val topSplitter = JBSplitter(false, 0.28f).apply {
            firstComponent = buildProfileListPanel(controls)
            secondComponent = buildProfileEditorPanel(controls)
        }
        controls.rootPanel.add(topSplitter, BorderLayout.CENTER)
        controls.rootPanel.add(buildRoutingAndConventionPanel(controls), BorderLayout.SOUTH)

        wireListeners(controls)
        reset()
        return controls.rootPanel
    }

    private fun buildProfileListPanel(c: UiControls): JPanel {
        val panel = JPanel(BorderLayout(0, 6)).apply {
            border = BorderFactory.createTitledBorder("模型 Profile 列表")
        }

        val btnRow = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply {
            add(c.addTemplateButton)
            add(c.duplicateButton)
            add(c.deleteButton)
        }
        panel.add(btnRow, BorderLayout.NORTH)

        c.profileList.apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = ProfileCellRenderer()
        }
        panel.add(JBScrollPane(c.profileList), BorderLayout.CENTER)
        return panel
    }

    private fun buildProfileEditorPanel(c: UiControls): JPanel {
        val outer = JPanel(BorderLayout(0, 8)).apply {
            border = BorderFactory.createTitledBorder("Profile 详情配置")
        }

        val form = JPanel(GridBagLayout())
        var row = 0

        fun addFormRow(label: String, component: JComponent) {
            form.add(
                JBLabel(label),
                GridBagConstraints().apply {
                    gridx = 0
                    gridy = row
                    anchor = GridBagConstraints.WEST
                    insets = JBUI.insets(3, 6, 3, 10)
                }
            )
            form.add(
                component,
                GridBagConstraints().apply {
                    gridx = 1
                    gridy = row
                    weightx = 1.0
                    fill = GridBagConstraints.HORIZONTAL
                    insets = JBUI.insets(3, 0, 3, 6)
                }
            )
            row++
        }

        c.apiKeyField.emptyText.text = "允许留空（兼容本地 Ollama 或内网免鉴权网关）"
        c.baseUrlField.emptyText.text = "如 https://api.openai.com/v1 或完整 /v1/chat/completions"

        addFormRow("名称:", c.nameField)
        addFormRow("Base URL:", c.baseUrlField)
        addFormRow("Model ID:", c.modelField)
        addFormRow("API Key (PasswordSafe):", c.apiKeyField)
        addFormRow("请求超时 (秒, 10-300):", c.timeoutSpinner)

        ButtonGroup().apply {
            add(c.proxyDirectRadio)
            add(c.proxyFollowIdeRadio)
            add(c.proxyCustomRadio)
        }
        val proxyPanel = JPanel(GridBagLayout())
        val pGbc = GridBagConstraints().apply {
            gridx = 0
            gridy = 0
            gridwidth = 4
            anchor = GridBagConstraints.WEST
        }
        proxyPanel.add(c.proxyDirectRadio, pGbc)
        pGbc.gridy++
        proxyPanel.add(c.proxyFollowIdeRadio, pGbc)
        pGbc.gridy++
        proxyPanel.add(c.proxyCustomRadio, pGbc)
        pGbc.gridy++
        pGbc.gridwidth = 1
        pGbc.insets = JBUI.insets(2, 20, 2, 4)
        proxyPanel.add(JBLabel("Host:"), pGbc)
        pGbc.gridx = 1
        pGbc.weightx = 1.0
        pGbc.fill = GridBagConstraints.HORIZONTAL
        pGbc.insets = JBUI.insets(2, 0, 2, 8)
        proxyPanel.add(c.customProxyHostField, pGbc)
        pGbc.gridx = 2
        pGbc.weightx = 0.0
        pGbc.fill = GridBagConstraints.NONE
        pGbc.insets = JBUI.insets(2, 0, 2, 4)
        proxyPanel.add(JBLabel("Port:"), pGbc)
        pGbc.gridx = 3
        pGbc.insets = JBUI.insets(2, 0, 2, 0)
        proxyPanel.add(c.customProxyPortSpinner, pGbc)
        addFormRow("代理策略:", proxyPanel)

        form.add(
            c.allowSelfSignedSslCheckBox,
            GridBagConstraints().apply {
                gridx = 1
                gridy = row++
                anchor = GridBagConstraints.WEST
                insets = JBUI.insets(2, 0, 4, 6)
            }
        )

        outer.add(form, BorderLayout.NORTH)

        val headersPanel = JPanel(BorderLayout(0, 4)).apply {
            border = BorderFactory.createTitledBorder("自定义 HTTP Headers")
            preferredSize = Dimension(420, 125)
        }
        c.headersTable.rowHeight = JBUI.scale(22)
        headersPanel.add(JBScrollPane(c.headersTable), BorderLayout.CENTER)
        val headerBtnBar = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
            add(c.addHeaderButton)
            add(c.removeHeaderButton)
        }
        headersPanel.add(headerBtnBar, BorderLayout.SOUTH)
        outer.add(headersPanel, BorderLayout.CENTER)

        val testBar = JPanel(BorderLayout(8, 0)).apply {
            border = JBUI.Borders.emptyTop(4)
            add(c.testConnectionButton, BorderLayout.WEST)
            add(c.testResultLabel, BorderLayout.CENTER)
        }
        outer.add(testBar, BorderLayout.SOUTH)

        return outer
    }

    private fun buildRoutingAndConventionPanel(c: UiControls): JPanel {
        val wrapper = JPanel(GridBagLayout())
        val routingPanel = JPanel(GridBagLayout()).apply {
            border = BorderFactory.createTitledBorder("场景路由配置")
        }
        val rGbc = GridBagConstraints().apply {
            gridx = 0
            gridy = 0
            anchor = GridBagConstraints.WEST
            insets = JBUI.insets(3, 6, 3, 8)
        }
        routingPanel.add(JBLabel("拆分提交使用模型:"), rGbc)
        rGbc.gridx = 1
        rGbc.weightx = 1.0
        rGbc.fill = GridBagConstraints.HORIZONTAL
        routingPanel.add(c.splitRoutingCombo, rGbc)

        rGbc.gridx = 2
        rGbc.weightx = 0.0
        rGbc.fill = GridBagConstraints.NONE
        routingPanel.add(JBLabel("解决冲突使用模型:"), rGbc)
        rGbc.gridx = 3
        rGbc.weightx = 1.0
        rGbc.fill = GridBagConstraints.HORIZONTAL
        routingPanel.add(c.conflictRoutingCombo, rGbc)

        val optionRenderer = SimpleListCellRenderer.create<RoutingProfileOption> { label, value, _ ->
            label.text = value?.displayLabel.orEmpty()
        }
        c.splitRoutingCombo.renderer = optionRenderer
        c.conflictRoutingCombo.renderer = optionRenderer

        val conventionPanel = JPanel(GridBagLayout()).apply {
            border = BorderFactory.createTitledBorder("Commit 规范与隐私设置")
        }
        val cGbc = GridBagConstraints().apply {
            gridx = 0
            gridy = 0
            anchor = GridBagConstraints.WEST
            insets = JBUI.insets(3, 6, 3, 8)
        }
        conventionPanel.add(JBLabel("提交风格:"), cGbc)
        cGbc.gridx = 1
        cGbc.weightx = 1.0
        cGbc.fill = GridBagConstraints.HORIZONTAL
        conventionPanel.add(c.commitStyleCombo, cGbc)

        cGbc.gridx = 2
        cGbc.weightx = 0.0
        cGbc.fill = GridBagConstraints.NONE
        conventionPanel.add(JBLabel("语言:"), cGbc)
        cGbc.gridx = 3
        cGbc.weightx = 1.0
        cGbc.fill = GridBagConstraints.HORIZONTAL
        conventionPanel.add(c.commitLanguageCombo, cGbc)

        cGbc.gridy = 1
        cGbc.gridx = 0
        cGbc.weightx = 0.0
        cGbc.fill = GridBagConstraints.NONE
        conventionPanel.add(JBLabel("单号前缀模板:"), cGbc)
        cGbc.gridx = 1
        cGbc.gridwidth = 3
        cGbc.weightx = 1.0
        cGbc.fill = GridBagConstraints.HORIZONTAL
        c.ticketPrefixField.emptyText.text = "可选，如 [#\${ticket}] "
        conventionPanel.add(c.ticketPrefixField, cGbc)

        cGbc.gridy = 2
        cGbc.gridx = 0
        cGbc.gridwidth = 1
        cGbc.weightx = 0.0
        cGbc.fill = GridBagConstraints.NONE
        conventionPanel.add(JBLabel("附加提示词:"), cGbc)
        cGbc.gridx = 1
        cGbc.gridwidth = 3
        cGbc.weightx = 1.0
        cGbc.fill = GridBagConstraints.HORIZONTAL
        c.customPromptArea.lineWrap = true
        c.customPromptArea.wrapStyleWord = true
        conventionPanel.add(JBScrollPane(c.customPromptArea), cGbc)

        cGbc.gridy = 3
        cGbc.gridx = 0
        cGbc.gridwidth = 2
        conventionPanel.add(c.enableSensitiveScanCheckBox, cGbc)
        cGbc.gridx = 2
        cGbc.gridwidth = 2
        conventionPanel.add(c.defaultUpdateBeforeCommitCheckBox, cGbc)

        val wGbc = GridBagConstraints().apply {
            gridx = 0
            gridy = 0
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
        }
        wrapper.add(routingPanel, wGbc)
        wGbc.gridy = 1
        wrapper.add(conventionPanel, wGbc)
        return wrapper
    }

    private fun wireListeners(c: UiControls) {
        c.profileList.addListSelectionListener { e ->
            if (!e.valueIsAdjusting && !suppressUiEvents) {
                commitEditorFieldsToCurrentDraft(c)
                selectedProfileIndex = c.profileList.selectedIndex
                loadCurrentDraftIntoEditor(c)
            }
        }

        c.addTemplateButton.addActionListener {
            addProfileFromTemplateDialog(c)
        }

        c.duplicateButton.addActionListener {
            commitEditorFieldsToCurrentDraft(c)
            val current = drafts.getOrNull(selectedProfileIndex) ?: return@addActionListener
            val duplicated = DefaultSettingsRepository.duplicateProfile(current.profile)
            drafts.add(ProfileDraft(duplicated, current.apiKey, apiKeyDirty = true))
            refreshProfileListAndRouting(c, selectIdx = drafts.lastIndex)
        }

        c.deleteButton.addActionListener {
            val idx = selectedProfileIndex
            if (idx !in drafts.indices) return@addActionListener
            drafts.removeAt(idx)
            val nextIdx = if (drafts.isEmpty()) -1 else minOf(idx, drafts.lastIndex)
            refreshProfileListAndRouting(c, selectIdx = nextIdx)
        }

        val liveSyncListener = object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = syncFromEditor()
            override fun removeUpdate(e: DocumentEvent?) = syncFromEditor()
            override fun changedUpdate(e: DocumentEvent?) = syncFromEditor()

            private fun syncFromEditor() {
                if (suppressUiEvents) return
                commitEditorFieldsToCurrentDraft(c)
                c.profileList.repaint()
                refreshRoutingCombosPreserveSelection(c)
            }
        }
        c.nameField.document.addDocumentListener(liveSyncListener)
        c.baseUrlField.document.addDocumentListener(liveSyncListener)
        c.modelField.document.addDocumentListener(liveSyncListener)
        c.customProxyHostField.document.addDocumentListener(liveSyncListener)

        c.apiKeyField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = markKeyDirty()
            override fun removeUpdate(e: DocumentEvent?) = markKeyDirty()
            override fun changedUpdate(e: DocumentEvent?) = markKeyDirty()

            private fun markKeyDirty() {
                if (suppressUiEvents) return
                val draft = drafts.getOrNull(selectedProfileIndex) ?: return
                draft.apiKey = String(c.apiKeyField.password)
                draft.apiKeyDirty = true
            }
        })

        c.timeoutSpinner.addChangeListener {
            if (!suppressUiEvents) commitEditorFieldsToCurrentDraft(c)
        }
        c.customProxyPortSpinner.addChangeListener {
            if (!suppressUiEvents) commitEditorFieldsToCurrentDraft(c)
        }
        c.allowSelfSignedSslCheckBox.addActionListener {
            if (!suppressUiEvents) commitEditorFieldsToCurrentDraft(c)
        }

        val proxyRadioListener = {
            updateCustomProxyFieldsEnabled(c)
            if (!suppressUiEvents) commitEditorFieldsToCurrentDraft(c)
        }
        c.proxyDirectRadio.addActionListener { proxyRadioListener() }
        c.proxyFollowIdeRadio.addActionListener { proxyRadioListener() }
        c.proxyCustomRadio.addActionListener { proxyRadioListener() }

        c.addHeaderButton.addActionListener {
            c.headersTableModel.addEmptyRow()
            commitEditorFieldsToCurrentDraft(c)
        }
        c.removeHeaderButton.addActionListener {
            val row = c.headersTable.selectedRow
            if (row >= 0) {
                c.headersTableModel.removeRow(row)
                commitEditorFieldsToCurrentDraft(c)
            }
        }
        c.headersTableModel.addTableModelListener {
            if (!suppressUiEvents) commitEditorFieldsToCurrentDraft(c)
        }

        c.testConnectionButton.addActionListener {
            runConnectionTest(c)
        }
    }

    private fun addProfileFromTemplateDialog(c: UiControls) {
        commitEditorFieldsToCurrentDraft(c)
        val templates = AiProfileTemplate.entries
        val labels = arrayOf(
            "OpenAI（公网默认）",
            "DeepSeek（深度求索）",
            "Ollama Local（本机免密钥）",
            "自定义内网网关（DIRECT 直连）"
        )
        val idx = Messages.showChooseDialog(
            "请选择要添加的模型 Profile 模板：",
            "新增模型 Profile",
            labels,
            labels.first(),
            Messages.getQuestionIcon()
        )
        if (idx !in templates.indices) return
        val template = templates[idx]
        val profile = DefaultSettingsRepository.createTemplateProfile(
            template = template,
            id = "${template.idPrefix}-${UUID.randomUUID().toString().take(8)}"
        )
        drafts.add(ProfileDraft(profile = profile, apiKey = "", apiKeyDirty = false))
        refreshProfileListAndRouting(c, selectIdx = drafts.lastIndex)
    }

    private fun runConnectionTest(c: UiControls) {
        commitEditorFieldsToCurrentDraft(c)
        val draft = drafts.getOrNull(selectedProfileIndex) ?: return
        val profile = draft.profile
        if (profile.baseUrl.isBlank() || profile.model.isBlank()) {
            c.testResultLabel.foreground = JBColor.RED
            c.testResultLabel.text = "请先填写 Base URL 与 Model ID 再测试连接"
            return
        }

        c.testConnectionButton.isEnabled = false
        c.testResultLabel.foreground = JBColor.GRAY
        c.testResultLabel.text = "正在向 ${profile.model} 发送最小探活请求..."

        val apiKey = draft.apiKey?.takeIf { it.isNotBlank() }
        val task = Runnable {
            val result: ConnectionTestResult = try {
                aiGatewayClient.testConnection(profile, apiKey)
            } catch (e: Exception) {
                ConnectionTestResult(
                    success = false,
                    latencyMs = 0L,
                    message = "测试连接异常: ${e.message ?: e::class.java.simpleName}"
                )
            }
            IdeaProjectSupport.invokeLaterOnEdt(c.rootPanel) {
                if (ui !== c) return@invokeLaterOnEdt
                c.testConnectionButton.isEnabled = true
                if (result.success) {
                    c.testResultLabel.foreground = JBColor(Color(0x1E7E34), Color(0x6AAB73))
                    c.testResultLabel.text = result.message
                } else {
                    c.testResultLabel.foreground = JBColor.RED
                    c.testResultLabel.text = "失败 (${result.latencyMs}ms): ${result.message}"
                }
            }
        }

        val app = ApplicationManager.getApplication()
        if (app != null && !app.isDisposed) {
            app.executeOnPooledThread(task)
        } else {
            Thread(task, "aivcs-test-connection").start()
        }
    }

    private fun commitEditorFieldsToCurrentDraft(c: UiControls) {
        val draft = drafts.getOrNull(selectedProfileIndex) ?: return
        val proxyMode = when {
            c.proxyFollowIdeRadio.isSelected -> ProxyMode.FOLLOW_IDE
            c.proxyCustomRadio.isSelected -> ProxyMode.CUSTOM_HTTP
            else -> ProxyMode.DIRECT
        }
        val timeout = (c.timeoutSpinner.value as? Number)?.toInt()?.coerceIn(10, 300) ?: 60
        val port = (c.customProxyPortSpinner.value as? Number)?.toInt()?.coerceIn(1, 65535) ?: 8080

        draft.profile = draft.profile.copy(
            name = c.nameField.text.trim(),
            baseUrl = c.baseUrlField.text.trim(),
            model = c.modelField.text.trim(),
            customHeaders = c.headersTableModel.toHeadersMap(),
            timeoutSeconds = timeout,
            proxyMode = proxyMode,
            customProxyHost = c.customProxyHostField.text.trim(),
            customProxyPort = port,
            allowSelfSignedSsl = c.allowSelfSignedSslCheckBox.isSelected
        )
        draft.apiKey = String(c.apiKeyField.password)
    }

    private fun loadCurrentDraftIntoEditor(c: UiControls) {
        suppressUiEvents = true
        try {
            val draft = drafts.getOrNull(selectedProfileIndex)
            val hasSelection = draft != null
            setEditorEnabled(c, hasSelection)
            c.duplicateButton.isEnabled = hasSelection
            c.deleteButton.isEnabled = hasSelection
            c.testConnectionButton.isEnabled = hasSelection
            c.testResultLabel.text = ""

            if (draft == null) {
                c.nameField.text = ""
                c.baseUrlField.text = ""
                c.modelField.text = ""
                c.apiKeyField.text = ""
                c.timeoutSpinner.value = 60
                c.proxyDirectRadio.isSelected = true
                c.customProxyHostField.text = ""
                c.customProxyPortSpinner.value = 8080
                c.allowSelfSignedSslCheckBox.isSelected = false
                c.headersTableModel.setHeaders(emptyMap())
                updateCustomProxyFieldsEnabled(c)
                return
            }

            val p = draft.profile
            c.nameField.text = p.name
            c.baseUrlField.text = p.baseUrl
            c.modelField.text = p.model
            c.apiKeyField.text = draft.apiKey.orEmpty()
            c.timeoutSpinner.value = p.timeoutSeconds.coerceIn(10, 300)
            when (p.proxyMode) {
                ProxyMode.DIRECT -> c.proxyDirectRadio.isSelected = true
                ProxyMode.FOLLOW_IDE -> c.proxyFollowIdeRadio.isSelected = true
                ProxyMode.CUSTOM_HTTP -> c.proxyCustomRadio.isSelected = true
            }
            c.customProxyHostField.text = p.customProxyHost
            c.customProxyPortSpinner.value = p.customProxyPort.coerceIn(1, 65535)
            c.allowSelfSignedSslCheckBox.isSelected = p.allowSelfSignedSsl
            c.headersTableModel.setHeaders(p.customHeaders)
            updateCustomProxyFieldsEnabled(c)
        } finally {
            suppressUiEvents = false
        }
    }

    private fun setEditorEnabled(c: UiControls, enabled: Boolean) {
        c.nameField.isEnabled = enabled
        c.baseUrlField.isEnabled = enabled
        c.modelField.isEnabled = enabled
        c.apiKeyField.isEnabled = enabled
        c.timeoutSpinner.isEnabled = enabled
        c.proxyDirectRadio.isEnabled = enabled
        c.proxyFollowIdeRadio.isEnabled = enabled
        c.proxyCustomRadio.isEnabled = enabled
        c.allowSelfSignedSslCheckBox.isEnabled = enabled
        c.headersTable.isEnabled = enabled
        c.addHeaderButton.isEnabled = enabled
        c.removeHeaderButton.isEnabled = enabled
        if (!enabled) {
            c.customProxyHostField.isEnabled = false
            c.customProxyPortSpinner.isEnabled = false
        } else {
            updateCustomProxyFieldsEnabled(c)
        }
    }

    private fun updateCustomProxyFieldsEnabled(c: UiControls) {
        val enabled = drafts.getOrNull(selectedProfileIndex) != null && c.proxyCustomRadio.isSelected
        c.customProxyHostField.isEnabled = enabled
        c.customProxyPortSpinner.isEnabled = enabled
    }

    private fun refreshProfileListAndRouting(c: UiControls, selectIdx: Int) {
        suppressUiEvents = true
        try {
            c.profileListModel.clear()
            for (draft in drafts) {
                c.profileListModel.addElement(draft)
            }
            selectedProfileIndex = if (selectIdx in drafts.indices) selectIdx else -1
            if (selectedProfileIndex >= 0) {
                c.profileList.selectedIndex = selectedProfileIndex
            }
        } finally {
            suppressUiEvents = false
        }
        refreshRoutingCombosPreserveSelection(c)
        loadCurrentDraftIntoEditor(c)
    }

    private fun refreshRoutingCombosPreserveSelection(
        c: UiControls,
        overrideSplitId: String? = null,
        overrideConflictId: String? = null
    ) {
        val prevSplitId = overrideSplitId ?: (c.splitRoutingCombo.selectedItem as? RoutingProfileOption)?.id.orEmpty()
        val prevConflictId = overrideConflictId ?: (c.conflictRoutingCombo.selectedItem as? RoutingProfileOption)?.id.orEmpty()

        val options = buildList {
            add(RoutingProfileOption("", "<自动选择首个可用 Profile>"))
            for (draft in drafts) {
                val label = "${draft.profile.name.ifBlank { draft.profile.id }} (${draft.profile.model.ifBlank { "未设模型" }})"
                add(RoutingProfileOption(draft.profile.id, label))
            }
        }

        suppressUiEvents = true
        try {
            c.splitRoutingCombo.removeAllItems()
            c.conflictRoutingCombo.removeAllItems()
            for (opt in options) {
                c.splitRoutingCombo.addItem(opt)
                c.conflictRoutingCombo.addItem(opt)
            }
            selectRoutingOption(c.splitRoutingCombo, prevSplitId)
            selectRoutingOption(c.conflictRoutingCombo, prevConflictId)
        } finally {
            suppressUiEvents = false
        }
    }

    private fun selectRoutingOption(combo: ComboBox<RoutingProfileOption>, targetId: String) {
        for (i in 0 until combo.itemCount) {
            if (combo.getItemAt(i).id == targetId) {
                combo.selectedIndex = i
                return
            }
        }
        if (combo.itemCount > 0) {
            combo.selectedIndex = 0
        }
    }

    private fun buildCandidateSnapshot(c: UiControls): PluginSettingsSnapshot {
        commitEditorFieldsToCurrentDraft(c)
        val splitId = (c.splitRoutingCombo.selectedItem as? RoutingProfileOption)?.id.orEmpty()
        val conflictId = (c.conflictRoutingCombo.selectedItem as? RoutingProfileOption)?.id.orEmpty()
        val style = (c.commitStyleCombo.selectedItem as? CommitStyle) ?: CommitStyle.CONVENTIONAL_COMMITS
        val lang = (c.commitLanguageCombo.selectedItem as? CommitLanguage) ?: CommitLanguage.ZH_CN

        return PluginSettingsSnapshot(
            profiles = drafts.map { it.profile },
            routing = AiRoutingSettings(
                splitCommitProfileId = splitId,
                conflictResolveProfileId = conflictId
            ),
            convention = CommitConventionSettings(
                style = style,
                language = lang,
                ticketPrefixTemplate = c.ticketPrefixField.text.trim(),
                customPrompt = c.customPromptArea.text.trim()
            ),
            enableSensitiveScan = c.enableSensitiveScanCheckBox.isSelected,
            defaultUpdateBeforeCommit = c.defaultUpdateBeforeCommitCheckBox.isSelected
        )
    }

    override fun isModified(): Boolean {
        val c = ui ?: return false
        val current = buildCandidateSnapshot(c)
        val saved = settingsRepository.getSnapshot()
        if (current != saved) return true
        return drafts.any { it.apiKeyDirty }
    }

    override fun apply() {
        val c = ui ?: return
        val candidate = buildCandidateSnapshot(c)
        for ((index, draft) in drafts.withIndex()) {
            val p = draft.profile
            val displayIdx = index + 1
            if (p.name.isBlank()) {
                throw ConfigurationException("第 $displayIdx 个 Profile 名称不能为空。")
            }
            if (p.baseUrl.isBlank()) {
                throw ConfigurationException("Profile「${p.name}」的 Base URL 不能为空。")
            }
            if (p.model.isBlank()) {
                throw ConfigurationException("Profile「${p.name}」的 Model ID 不能为空。")
            }
            if (p.proxyMode == ProxyMode.CUSTOM_HTTP && p.customProxyHost.isBlank()) {
                throw ConfigurationException("Profile「${p.name}」选择了 CUSTOM_HTTP 代理，请填写代理 Host。")
            }
        }

        settingsRepository.saveSnapshot(candidate)
        for (draft in drafts) {
            if (draft.apiKeyDirty) {
                val cleanKey = draft.apiKey?.takeIf { it.isNotBlank() }
                settingsRepository.saveApiKey(draft.profile.id, cleanKey)
                draft.apiKeyDirty = false
            }
        }
    }

    override fun reset() {
        val c = ui ?: return
        val saved = settingsRepository.getSnapshot()
        drafts.clear()
        for (profile in saved.profiles) {
            val existingKey = runCatching { settingsRepository.getApiKey(profile.id) }.getOrNull()
            drafts.add(ProfileDraft(profile = profile, apiKey = existingKey.orEmpty(), apiKeyDirty = false))
        }

        suppressUiEvents = true
        try {
            c.commitStyleCombo.selectedItem = saved.convention.style
            c.commitLanguageCombo.selectedItem = saved.convention.language
            c.ticketPrefixField.text = saved.convention.ticketPrefixTemplate
            c.customPromptArea.text = saved.convention.customPrompt
            c.enableSensitiveScanCheckBox.isSelected = saved.enableSensitiveScan
            c.defaultUpdateBeforeCommitCheckBox.isSelected = saved.defaultUpdateBeforeCommit
        } finally {
            suppressUiEvents = false
        }

        refreshProfileListAndRouting(c, selectIdx = if (drafts.isNotEmpty()) 0 else -1)
        refreshRoutingCombosPreserveSelection(
            c,
            overrideSplitId = saved.routing.splitCommitProfileId,
            overrideConflictId = saved.routing.conflictResolveProfileId
        )
    }

    override fun disposeUIResources() {
        ui = null
    }

    private class ProfileCellRenderer : JPanel(BorderLayout(4, 2)), ListCellRenderer<ProfileDraft> {
        private val nameLabel = JBLabel()
        private val modelLabel = JBLabel()

        init {
            isOpaque = true
            border = JBUI.Borders.empty(5, 6)
            nameLabel.font = nameLabel.font.deriveFont(Font.BOLD)
            add(nameLabel, BorderLayout.NORTH)
            add(modelLabel, BorderLayout.SOUTH)
        }

        override fun getListCellRendererComponent(
            list: JList<out ProfileDraft>?,
            value: ProfileDraft?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean
        ): Component {
            if (value == null) return this
            val p = value.profile
            nameLabel.text = p.name.ifBlank { p.id }
            modelLabel.text = "${p.model.ifBlank { "<未设模型>" }} [${p.proxyMode.name}]"
            background = if (isSelected) list?.selectionBackground else list?.background
            nameLabel.foreground = if (isSelected) list?.selectionForeground else JBColor.foreground()
            modelLabel.foreground = if (isSelected) list?.selectionForeground else JBColor.GRAY
            return this
        }
    }

    private class HeadersTableModel : AbstractTableModel() {
        private data class HeaderRow(var key: String, var value: String)

        private val rows = mutableListOf<HeaderRow>()

        fun setHeaders(headers: Map<String, String>) {
            rows.clear()
            headers.forEach { (k, v) -> rows.add(HeaderRow(k, v)) }
            fireTableDataChanged()
        }

        fun addEmptyRow() {
            rows.add(HeaderRow("", ""))
            val idx = rows.lastIndex
            fireTableRowsInserted(idx, idx)
        }

        fun removeRow(rowIndex: Int) {
            if (rowIndex in rows.indices) {
                rows.removeAt(rowIndex)
                fireTableRowsDeleted(rowIndex, rowIndex)
            }
        }

        fun toHeadersMap(): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            for (row in rows) {
                val k = row.key.trim()
                if (k.isNotEmpty()) {
                    map[k] = row.value
                }
            }
            return map
        }

        override fun getRowCount(): Int = rows.size
        override fun getColumnCount(): Int = 2
        override fun getColumnName(column: Int): String = if (column == 0) "Header Name" else "Header Value"
        override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean = true

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any =
            if (columnIndex == 0) rows[rowIndex].key else rows[rowIndex].value

        override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
            val str = aValue?.toString().orEmpty()
            if (columnIndex == 0) {
                rows[rowIndex].key = str
            } else {
                rows[rowIndex].value = str
            }
            fireTableCellUpdated(rowIndex, columnIndex)
        }
    }

    companion object {
        const val CONFIGURABLE_ID = "dev.local.aivcshelper.settings"
    }
}
