package ch.vorburger.mariadb4j.intellij

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.table.JBTable
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSplitPane
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.Timer
import javax.swing.table.DefaultTableModel

class MariaDB4jToolWindowFactory : ToolWindowFactory {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val toolWindowContent = MariaDB4jToolWindowContent(project)
        val content = ContentFactory.getInstance().createContent(toolWindowContent.contentPanel, "", false)
        content.setDisposer(toolWindowContent)
        toolWindow.contentManager.addContent(content)
    }

    private class MariaDB4jToolWindowContent(private val project: Project) : Disposable {
        val contentPanel = JBPanel<JBPanel<*>>(BorderLayout())

        private val service = project.getService(MariaDB4jProjectService::class.java)

        // Instance selector row
        private val profileModel = DefaultComboBoxModel<InstanceProfile>()
        private val profileCombo = JComboBox(profileModel)
        private var updatingProfileCombo = false
        private val addProfileButton = JButton("Add", AllIcons.General.Add)
        private val editProfileButton = JButton("Edit", AllIcons.Actions.Edit)
        private val duplicateProfileButton = JButton("Duplicate", AllIcons.Actions.Copy)
        private val removeProfileButton = JButton("Remove", AllIcons.General.Remove)
        private val startAllButton = JButton("Start All", AllIcons.Actions.Execute)
        private val stopAllButton = JButton("Stop All", AllIcons.Actions.Suspend)

        private val statusDot = JBLabel("●")
        private val statusLabel = JBLabel("Stopped")
        private val healthLabel = JBLabel("")

        private val jdbcField = readOnlyField()
        private val userField = readOnlyField()
        private val databaseField = readOnlyField()
        private val dataDirField = readOnlyField()

        private val startButton = JButton("Start", AllIcons.Actions.Execute)
        private val stopButton = JButton("Stop", AllIcons.Actions.Suspend)
        private val restartButton = JButton("Restart", AllIcons.Actions.Restart)
        private val loadSqlButton = JButton("Load SQL", AllIcons.Actions.Upload)
        private val resetButton = JButton("Reset", AllIcons.Actions.Rollback)
        private val backupButton = JButton("Backup", AllIcons.Actions.Download)
        private val restoreButton = JButton("Restore", AllIcons.Actions.Upload)
        private val verifyButton = JButton("Verify", AllIcons.Actions.Refresh)
        private val autoConnectButton = JButton("Auto Connect", AllIcons.Nodes.DataTables)
        private val copyUrlButton = JButton("Copy JDBC URL", AllIcons.Actions.Copy)
        private val openBackupsButton = JButton("Open Backups")
        private val openDataDirButton = JButton("Open Data Dir")

        // Query Console tab
        private val queryInput = JBTextArea(6, 40).apply {
            font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
            text = "SELECT * FROM accounts LIMIT 20;"
        }
        private val queryResult = JBTextArea().apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
            text = "Results appear here. Ctrl+Enter executes."
        }
        private val executeButton = JButton("Execute (Ctrl+Enter)", AllIcons.Actions.Execute)
        private val crossInstanceButton = JButton("Cross-Instance SQL...", AllIcons.Nodes.DataTables)
        private val historyModel = DefaultComboBoxModel<String>()
        private val historyCombo = JComboBox(historyModel)
        private var updatingHistory = false

        // Tables tab
        private val tablesModel = object : DefaultTableModel(arrayOf("Table", "Rows (approx)", "Size"), 0) {
            override fun isCellEditable(row: Int, column: Int): Boolean = false
        }
        private val tablesTable = JBTable(tablesModel).apply {
            setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
            autoCreateRowSorter = true
        }
        private val refreshTablesButton = JButton("Refresh", AllIcons.Actions.Refresh)
        private val previewTableButton = JButton("Preview (SELECT * LIMIT 100)")

        private val verifyArea = JBTextArea().apply {
            isEditable = false
            lineWrap = true
            text = "Press Verify while the instance is running to inspect its tables."
        }
        private val logArea = JBTextArea().apply { isEditable = false }
        private val tabs = JBTabbedPane()

        private val uptimeTimer = Timer(1000) {
            if (service.state == DbState.RUNNING) refreshHealth()
        }

        private val stateListener: (String, DbState) -> Unit = { profileId, _ ->
            ApplicationManager.getApplication().invokeLater {
                profileCombo.repaint()
                if (profileId == service.selectedProfileId()) refresh()
                refreshInstanceButtons()
            }
        }
        private val logListener: (String, String) -> Unit = { profileId, line ->
            if (profileId == service.selectedProfileId()) {
                ApplicationManager.getApplication().invokeLater {
                    logArea.append(line + "\n")
                    logArea.caretPosition = logArea.document.length
                }
            }
        }
        private val profilesListener: () -> Unit = {
            ApplicationManager.getApplication().invokeLater {
                refreshProfileCombo()
                reloadSelectedInstanceViews()
                refresh()
            }
        }

        init {
            profileCombo.renderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?, value: Any?, index: Int,
                    isSelected: Boolean, cellHasFocus: Boolean
                ): Component {
                    val component = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                    val profile = value as? InstanceProfile
                    if (profile != null) {
                        val dot = when (service.stateOf(profile.id)) {
                            DbState.RUNNING -> "●"
                            DbState.DOWNLOADING, DbState.STARTING, DbState.STOPPING -> "◐"
                            DbState.ERROR -> "✖"
                            DbState.STOPPED -> "○"
                        }
                        text = "$dot ${profile.name}  :${profile.port}  (${service.stateOf(profile.id)})"
                    }
                    return component
                }
            }
            profileCombo.preferredSize = Dimension(JBUI.scale(280), profileCombo.preferredSize.height)
            profileCombo.addActionListener {
                if (!updatingProfileCombo) {
                    (profileCombo.selectedItem as? InstanceProfile)?.let { service.selectProfile(it.id) }
                }
            }

            val instanceRow = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2)))
            instanceRow.add(JBLabel("Instance:"))
            instanceRow.add(profileCombo)
            instanceRow.add(addProfileButton)
            instanceRow.add(editProfileButton)
            instanceRow.add(duplicateProfileButton)
            instanceRow.add(removeProfileButton)
            instanceRow.add(startAllButton)
            instanceRow.add(stopAllButton)

            val header = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0))
            header.add(statusDot)
            header.add(statusLabel)
            header.add(healthLabel)

            val connectionPanel = JPanel(GridBagLayout())
            connectionPanel.border = JBUI.Borders.empty(4, 8)
            addRow(connectionPanel, 0, "JDBC URL:", jdbcField)
            addRow(connectionPanel, 1, "User / Password:", userField)
            addRow(connectionPanel, 2, "Database:", databaseField)
            addRow(connectionPanel, 3, "Data Dir:", dataDirField)

            val actions = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2)))
            actions.add(startButton)
            actions.add(stopButton)
            actions.add(restartButton)
            actions.add(loadSqlButton)
            actions.add(resetButton)
            actions.add(backupButton)
            actions.add(restoreButton)
            actions.add(verifyButton)
            actions.add(autoConnectButton)
            actions.add(copyUrlButton)
            actions.add(openBackupsButton)
            actions.add(openDataDirButton)

            val top = JPanel()
            top.layout = BoxLayout(top, BoxLayout.Y_AXIS)
            top.border = JBUI.Borders.empty(6, 4, 2, 4)
            top.add(instanceRow)
            top.add(header)
            top.add(connectionPanel)
            top.add(actions)

            tabs.addTab("Query", buildQueryPanel())
            tabs.addTab("Tables", buildTablesPanel())
            tabs.addTab("Verify", JBScrollPane(verifyArea))
            tabs.addTab("Log", buildLogPanel())

            contentPanel.add(top, BorderLayout.NORTH)
            contentPanel.add(tabs, BorderLayout.CENTER)

            addProfileButton.addActionListener {
                val created = service.addProfile()
                editProfile(created)
            }
            editProfileButton.addActionListener { editProfile(service.selectedProfile()) }
            duplicateProfileButton.addActionListener {
                service.duplicateProfile(service.selectedProfileId())
            }
            removeProfileButton.addActionListener { confirmRemoveProfile() }
            startAllButton.addActionListener { service.startAll() }
            stopAllButton.addActionListener { service.stopAll() }

            startButton.addActionListener { service.startDB(service.selectedProfileId()) }
            stopButton.addActionListener { service.stopDB(service.selectedProfileId()) }
            restartButton.addActionListener { service.restartDB(service.selectedProfileId()) }
            loadSqlButton.addActionListener { service.loadSql(service.selectedProfileId()) }
            resetButton.addActionListener { confirmReset() }
            backupButton.addActionListener { service.exportBackup(service.selectedProfileId()) }
            restoreButton.addActionListener { chooseRestore() }
            verifyButton.addActionListener {
                val profileId = service.selectedProfileId()
                verifyArea.text = "Verifying..."
                tabs.selectedIndex = TAB_VERIFY
                service.verifyDatabase(profileId) { text ->
                    ApplicationManager.getApplication().invokeLater {
                        if (profileId == service.selectedProfileId()) {
                            verifyArea.text = text
                            refreshHealth()
                        }
                    }
                }
            }
            autoConnectButton.addActionListener { service.integrateWithDatabaseExplorer(service.selectedProfileId()) }
            copyUrlButton.addActionListener {
                val profileId = service.selectedProfileId()
                val url = service.getJdbcUrl(profileId)
                val selection = StringSelection(url)
                Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, selection)
                service.appendLog(profileId, "JDBC URL copied: $url")
            }
            openBackupsButton.addActionListener {
                val profileId = service.selectedProfileId()
                service.openFolder(service.getBackupDir(profileId), profileId)
            }
            openDataDirButton.addActionListener {
                val profileId = service.selectedProfileId()
                service.openFolder(service.getDataDir(profileId), profileId)
            }

            service.addStateListener(stateListener)
            service.addLogListener(logListener)
            service.addProfilesListener(profilesListener)
            refreshProfileCombo()
            reloadSelectedInstanceViews()
            uptimeTimer.start()
            refresh()
        }

        private fun refreshProfileCombo() {
            updatingProfileCombo = true
            try {
                profileModel.removeAllElements()
                for (profile in service.profiles()) {
                    profileModel.addElement(profile)
                }
                val selected = service.selectedProfile()
                profileCombo.selectedItem = service.profiles().firstOrNull { it.id == selected.id }
            } finally {
                updatingProfileCombo = false
            }
            profileCombo.repaint()
            refreshInstanceButtons()
        }

        private fun refreshInstanceButtons() {
            removeProfileButton.isEnabled = service.profiles().size > 1
            val anyActive = service.profiles().any {
                val s = service.stateOf(it.id)
                s == DbState.DOWNLOADING || s == DbState.STARTING ||
                    s == DbState.RUNNING || s == DbState.STOPPING
            }
            val anyInactive = service.profiles().any {
                val s = service.stateOf(it.id)
                s == DbState.STOPPED || s == DbState.ERROR
            }
            startAllButton.isEnabled = anyInactive
            stopAllButton.isEnabled = anyActive
        }

        /** Log/history/tables/verify views all follow the selected instance. */
        private fun reloadSelectedInstanceViews() {
            logArea.text = service.getLogSnapshot().joinToString("") { it + "\n" }
            logArea.caretPosition = logArea.document.length
            refreshHistory()
            tablesModel.rowCount = 0
            verifyArea.text = "Press Verify while the instance is running to inspect its tables."
        }

        private fun editProfile(profile: InstanceProfile) {
            val dialog = InstanceProfileDialog(project, service, profile.copyProfile())
            if (dialog.showAndGet()) {
                val error = service.updateProfile(dialog.editedProfile())
                if (error != null) {
                    Messages.showErrorDialog(project, error, "Instance Profile")
                }
            }
        }

        private fun confirmRemoveProfile() {
            val profile = service.selectedProfile()
            if (service.profiles().size <= 1) {
                Messages.showInfoMessage(project, "Cannot remove the last instance profile.", "Remove Instance")
                return
            }
            val running = service.stateOf(profile.id) != DbState.STOPPED &&
                service.stateOf(profile.id) != DbState.ERROR
            val choice = Messages.showYesNoDialog(
                project,
                "確定要移除實例 '${profile.name}' 嗎？\n" +
                    (if (running) "它目前正在運行，會先停止再移除。\n" else "") +
                    "資料目錄不會被刪除，保留在：\n${service.getDataDir(profile).absolutePath}",
                "Remove Instance",
                Messages.getWarningIcon()
            )
            if (choice == Messages.YES) {
                service.removeProfile(profile.id)
            } else {
                service.appendLog(profile.id, "Remove instance cancelled.")
            }
        }

        private fun buildQueryPanel(): JComponent {
            val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2)))
            toolbar.add(executeButton)
            toolbar.add(crossInstanceButton)
            toolbar.add(JBLabel("History:"))
            historyCombo.prototypeDisplayValue = "SELECT * FROM accounts LIMIT 20; -- history"
            toolbar.add(historyCombo)

            executeButton.addActionListener { executeQuery() }
            crossInstanceButton.addActionListener { generateCrossInstanceSql() }
            historyCombo.addActionListener {
                if (!updatingHistory) {
                    (historyCombo.selectedItem as? String)?.let { queryInput.text = it }
                }
            }
            queryInput.inputMap.put(
                KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, KeyEvent.CTRL_DOWN_MASK),
                "mariaDB4jExecuteQuery"
            )
            queryInput.actionMap.put("mariaDB4jExecuteQuery", object : AbstractAction() {
                override fun actionPerformed(e: java.awt.event.ActionEvent?) {
                    executeQuery()
                }
            })

            val split = JSplitPane(
                JSplitPane.VERTICAL_SPLIT,
                JBScrollPane(queryInput),
                JBScrollPane(queryResult)
            )
            split.resizeWeight = 0.35

            val panel = JPanel(BorderLayout())
            panel.add(toolbar, BorderLayout.NORTH)
            panel.add(split, BorderLayout.CENTER)
            return panel
        }

        /**
         * Picks a source instance + table and fills the Query Console with
         * a FEDERATED template to review/edit before executing. Nothing is
         * executed automatically.
         */
        private fun generateCrossInstanceSql() {
            val selected = service.selectedProfile()
            val others = service.profiles().filter { it.id != selected.id }
            if (others.isEmpty()) {
                Messages.showInfoMessage(
                    project,
                    "目前只有一個實例。先用 Add 新增第二個實例（例如 Company B），" +
                        "再產生跨實例 FEDERATED 範本。\n\n" +
                        "提醒：同一實例內的多個 schema 可以直接 JOIN" +
                        "（SELECT ... FROM company_a.t JOIN company_b.t ...），不需要 FEDERATED。",
                    "Cross-Instance SQL"
                )
                return
            }
            val labels = others.map { "${it.name}  :${it.port}/${it.databaseName}" }.toTypedArray()
            val picked = Messages.showChooseDialog(
                project,
                "選擇來源實例（要把它的表映射進 '${selected.name}'）：",
                "Cross-Instance SQL",
                Messages.getQuestionIcon(),
                labels,
                labels[0]
            )
            if (picked < 0) return
            val source = others[picked]
            val tableName = Messages.showInputDialog(
                project,
                "來源表名（${source.name} / ${source.databaseName}）：",
                "Cross-Instance SQL",
                Messages.getQuestionIcon(),
                "accounts",
                null
            )?.trim().orEmpty()
            if (tableName.isEmpty()) return
            queryInput.text = service.federatedTemplate(source.id, tableName)
            tabs.selectedIndex = TAB_QUERY
            service.appendLog(
                selected.id,
                "Generated FEDERATED template for ${source.name}.${source.databaseName}.$tableName; review the TODO column definitions before executing."
            )
        }

        private fun buildTablesPanel(): JComponent {
            val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2)))
            toolbar.add(refreshTablesButton)
            toolbar.add(previewTableButton)
            toolbar.add(JBLabel("Rows/size are information_schema estimates. Double-click a table to preview."))

            refreshTablesButton.addActionListener { refreshTables() }
            previewTableButton.addActionListener { previewSelectedTable() }
            tablesTable.addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2) previewSelectedTable()
                }
            })

            val panel = JPanel(BorderLayout())
            panel.add(toolbar, BorderLayout.NORTH)
            panel.add(JBScrollPane(tablesTable), BorderLayout.CENTER)
            return panel
        }

        private fun buildLogPanel(): JComponent {
            val logPanel = JPanel(BorderLayout())
            val logToolbar = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), JBUI.scale(2)))
            val clearLogButton = JButton("Clear", AllIcons.Actions.GC)
            clearLogButton.addActionListener { logArea.text = "" }
            logToolbar.add(clearLogButton)
            logPanel.add(logToolbar, BorderLayout.NORTH)
            logPanel.add(JBScrollPane(logArea), BorderLayout.CENTER)
            return logPanel
        }

        private fun executeQuery() {
            val profileId = service.selectedProfileId()
            val sql = queryInput.text.trim()
            if (sql.isEmpty()) return
            if (isDangerous(sql)) {
                val choice = Messages.showYesNoDialog(
                    project,
                    "這段 SQL 含有危險語句（DROP / TRUNCATE / 無 WHERE 的 DELETE），確定要在 '${service.selectedProfile().name}' 執行嗎？\n\n${sql.take(300)}",
                    "Dangerous SQL",
                    Messages.getWarningIcon()
                )
                if (choice != Messages.YES) {
                    service.appendLog(profileId, "Dangerous query cancelled by user.")
                    return
                }
            }
            executeButton.isEnabled = false
            queryResult.text = "Executing..."
            service.executeQuery(profileId, sql) { text ->
                ApplicationManager.getApplication().invokeLater {
                    if (profileId == service.selectedProfileId()) {
                        queryResult.text = text
                        queryResult.caretPosition = 0
                        refreshHistory()
                    }
                    executeButton.isEnabled = service.state == DbState.RUNNING
                }
            }
        }

        /** Rough guard: DROP/TRUNCATE anywhere, or DELETE without WHERE. */
        private fun isDangerous(sql: String): Boolean {
            val upper = sql.uppercase()
            if (Regex("""\bDROP\s+(TABLE|DATABASE|SCHEMA)\b""").containsMatchIn(upper)) return true
            if (Regex("""\bTRUNCATE\b""").containsMatchIn(upper)) return true
            for (statement in upper.split(';')) {
                if (Regex("""\bDELETE\s+FROM\b""").containsMatchIn(statement) &&
                    !Regex("""\bWHERE\b""").containsMatchIn(statement)
                ) return true
            }
            return false
        }

        private fun refreshHistory() {
            updatingHistory = true
            try {
                historyModel.removeAllElements()
                for (entry in service.getQueryHistory()) {
                    historyModel.addElement(entry)
                }
                historyCombo.selectedIndex = -1
            } finally {
                updatingHistory = false
            }
        }

        private fun refreshTables() {
            val profileId = service.selectedProfileId()
            refreshTablesButton.isEnabled = false
            service.listTables(profileId) { tables, error ->
                ApplicationManager.getApplication().invokeLater {
                    refreshTablesButton.isEnabled = service.state == DbState.RUNNING
                    if (profileId != service.selectedProfileId()) return@invokeLater
                    tablesModel.rowCount = 0
                    if (error != null) {
                        tablesModel.addRow(arrayOf<Any>(error, "", ""))
                    } else {
                        for (table in tables) {
                            tablesModel.addRow(
                                arrayOf<Any>(
                                    table.name,
                                    table.rowsApprox?.toString() ?: "?",
                                    formatBytes(table.sizeBytes)
                                )
                            )
                        }
                    }
                    refreshHealth()
                }
            }
        }

        private fun previewSelectedTable() {
            val viewRow = tablesTable.selectedRow
            if (viewRow < 0) return
            val modelRow = tablesTable.convertRowIndexToModel(viewRow)
            val tableName = tablesModel.getValueAt(modelRow, 0)?.toString() ?: return
            if (tableName.isBlank() || tableName.contains(' ')) return
            queryInput.text = "SELECT * FROM `$tableName` LIMIT 100;"
            tabs.selectedIndex = TAB_QUERY
            executeQuery()
        }

        private fun formatBytes(bytes: Long?): String {
            if (bytes == null) return "?"
            if (bytes < 1024) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024) return String.format("%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024) return String.format("%.1f MB", mb)
            return String.format("%.2f GB", mb / 1024.0)
        }

        private fun readOnlyField(): JBTextField = JBTextField().apply {
            isEditable = false
            border = JBUI.Borders.empty()
        }

        private fun addRow(panel: JPanel, row: Int, label: String, field: JBTextField) {
            val labelConstraints = GridBagConstraints().apply {
                gridx = 0
                gridy = row
                anchor = GridBagConstraints.WEST
                insets = JBUI.insets(2, 0, 2, 8)
            }
            val fieldConstraints = GridBagConstraints().apply {
                gridx = 1
                gridy = row
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
                insets = JBUI.insets(2, 0)
            }
            panel.add(JBLabel(label), labelConstraints)
            panel.add(field, fieldConstraints)
        }

        private fun confirmReset() {
            val profile = service.selectedProfile()
            val info = service.getConnectionInfo(profile.id)
            val choice = Messages.showDialog(
                project,
                "確定要重置實例 '${profile.name}' 的資料庫 '${info.databaseName}' 嗎？\n所有資料表將被刪除並重建空資料庫。",
                "Reset Database",
                arrayOf("先備份再重置", "直接重置", "取消"),
                0,
                Messages.getWarningIcon()
            )
            when (choice) {
                0 -> service.resetAndMock(backupFirst = true, profileId = profile.id)
                1 -> service.resetAndMock(backupFirst = false, profileId = profile.id)
                else -> service.appendLog(profile.id, "Reset cancelled.")
            }
        }

        private fun chooseRestore() {
            val profile = service.selectedProfile()
            val backups = service.listBackups(profile.id)
            if (backups.isEmpty()) {
                Messages.showInfoMessage(
                    project,
                    "實例 '${profile.name}' 的備份目錄裡還沒有 .sql 備份檔。\n${service.getBackupDir(profile.id).absolutePath}",
                    "Restore Backup"
                )
                return
            }
            val labels = backups.map { "${it.name}  (${formatBytes(it.length())})" }.toTypedArray()
            val picked = Messages.showChooseDialog(
                project,
                "選擇要還原到 '${profile.name}' 的備份檔（新到舊）：",
                "Restore Backup",
                Messages.getQuestionIcon(),
                labels,
                labels[0]
            )
            if (picked < 0) {
                service.appendLog(profile.id, "Restore cancelled.")
                return
            }
            val backupFile = backups[picked]
            val info = service.getConnectionInfo(profile.id)
            val choice = Messages.showDialog(
                project,
                "確定要把 ${backupFile.name} 還原進實例 '${profile.name}' 的資料庫 '${info.databaseName}' 嗎？\n同名資料表會被備份內容覆寫。",
                "Restore Backup",
                arrayOf("先備份目前資料再還原", "直接還原", "取消"),
                0,
                Messages.getWarningIcon()
            )
            when (choice) {
                0 -> service.restoreBackup(backupFile, backupFirst = true, profileId = profile.id)
                1 -> service.restoreBackup(backupFile, backupFirst = false, profileId = profile.id)
                else -> service.appendLog(profile.id, "Restore cancelled.")
            }
        }

        private fun refreshHealth() {
            val profile = service.selectedProfile()
            val info = service.getConnectionInfo(profile.id)
            val version = service.serverVersionOf(profile.id) ?: info.version
            val parts = mutableListOf("MariaDB $version", "port ${info.port}")
            service.tableCountOf(profile.id)?.let { parts.add("$it tables") }
            parts.add("${profile.preset} ${profile.memoryLimitMb}MB/${profile.maxConnections} conn")
            if (service.stateOf(profile.id) == DbState.RUNNING) {
                parts.add("up ${formatUptime(service.uptimeMillis(profile.id))}")
            }
            val active = service.activeInstanceCount()
            if (service.profiles().size > 1) {
                parts.add("$active/${service.profiles().size} instances active")
            }
            healthLabel.text = parts.joinToString(" · ")
        }

        private fun formatUptime(millis: Long): String {
            val totalSeconds = millis / 1000
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60
            val seconds = totalSeconds % 60
            return if (hours > 0) "${hours}h ${minutes}m ${seconds}s"
            else if (minutes > 0) "${minutes}m ${seconds}s"
            else "${seconds}s"
        }

        private fun refresh() {
            val profile = service.selectedProfile()
            val state = service.stateOf(profile.id)
            val info = service.getConnectionInfo(profile.id)

            statusDot.foreground = when (state) {
                DbState.RUNNING -> JBColor(Color(0x59, 0xA8, 0x69), Color(0x6A, 0xB8, 0x7A))
                DbState.ERROR -> JBColor(Color(0xC7, 0x54, 0x50), Color(0xE0, 0x6C, 0x75))
                DbState.DOWNLOADING, DbState.STARTING, DbState.STOPPING ->
                    JBColor(Color(0xD9, 0x8A, 0x2B), Color(0xE5, 0xA5, 0x4B))
                DbState.STOPPED -> JBColor(Color(0x8A, 0x8A, 0x8A), Color(0x6E, 0x6E, 0x6E))
            }
            statusLabel.text = when (state) {
                DbState.STOPPED -> "Stopped"
                DbState.DOWNLOADING -> "Downloading binaries..."
                DbState.STARTING -> "Starting..."
                DbState.RUNNING -> "Running"
                DbState.STOPPING -> "Stopping..."
                DbState.ERROR -> "Error: ${service.lastErrorOf(profile.id) ?: "unknown"}"
            }
            refreshHealth()
            refreshInstanceButtons()

            jdbcField.text = info.jdbcUrl
            userField.text = "${info.user} / (empty)"
            databaseField.text = info.databaseName
            dataDirField.text = info.dataDir

            val running = state == DbState.RUNNING
            startButton.isEnabled = state == DbState.STOPPED || state == DbState.ERROR
            stopButton.isEnabled = running
            restartButton.isEnabled = running || state == DbState.STOPPED || state == DbState.ERROR
            loadSqlButton.isEnabled = running
            resetButton.isEnabled = running
            backupButton.isEnabled = running
            restoreButton.isEnabled = running
            verifyButton.isEnabled = running
            autoConnectButton.isEnabled = running
            executeButton.isEnabled = running
            crossInstanceButton.isEnabled = true
            refreshTablesButton.isEnabled = running
            previewTableButton.isEnabled = running
            copyUrlButton.isEnabled = true
            openBackupsButton.isEnabled = true
            openDataDirButton.isEnabled = true
        }

        override fun dispose() {
            uptimeTimer.stop()
            service.removeStateListener(stateListener)
            service.removeLogListener(logListener)
            service.removeProfilesListener(profilesListener)
        }

        companion object {
            private const val TAB_QUERY = 0
            private const val TAB_TABLES = 1
            private const val TAB_VERIFY = 2
            private const val TAB_LOG = 3
        }
    }
}

/**
 * Add/Edit form for one instance profile. Preset selection fills the
 * resource fields (LIGHT 64MB/20, NORMAL 256MB/100); CUSTOM leaves them
 * to manual input. Validation delegates to the service so dialog and
 * settings page agree.
 */
private class InstanceProfileDialog(
    project: Project,
    private val service: MariaDB4jProjectService,
    private val initial: InstanceProfile
) : DialogWrapper(project) {

    private val nameField = JBTextField(initial.name)
    private val portField = JBTextField(initial.port.toString())
    private val databaseField = JBTextField(initial.databaseName)
    private val charsetCombo = JComboBox(MariaDB4jSettings.CHARACTER_SETS.toTypedArray()).apply {
        selectedItem = initial.characterSet
    }
    private val presetCombo = JComboBox(InstanceProfile.PRESETS.toTypedArray()).apply {
        selectedItem = initial.preset
    }
    private val memoryField = JBTextField(initial.memoryLimitMb.toString())
    private val connectionsField = JBTextField(initial.maxConnections.toString())
    private val idleField = JBTextField(initial.idleStopMinutes.toString())
    private val customDataDirField = JBTextField(initial.customDataDir).apply {
        emptyText.text = "Empty = default per-instance data dir"
    }
    private val autoStartCheckBox = JBCheckBox("Auto Start with Project", initial.autoStart)

    init {
        title = "Instance Profile: ${initial.name}"
        presetCombo.addActionListener {
            val preset = presetCombo.selectedItem as? String
            InstanceProfile.presetDefaults(preset ?: "")?.let { (memory, connections) ->
                memoryField.text = memory.toString()
                connectionsField.text = connections.toString()
            }
            updateResourceFieldsEnabled()
        }
        updateResourceFieldsEnabled()
        init()
    }

    private fun updateResourceFieldsEnabled() {
        val custom = presetCombo.selectedItem == InstanceProfile.PRESET_CUSTOM
        memoryField.isEnabled = custom
        connectionsField.isEnabled = custom
    }

    fun editedProfile(): InstanceProfile {
        val edited = initial.copyProfile()
        edited.name = nameField.text.trim()
        edited.port = portField.text.trim().toIntOrNull() ?: -1
        edited.databaseName = databaseField.text.trim()
        edited.characterSet = charsetCombo.selectedItem as? String ?: edited.characterSet
        edited.preset = presetCombo.selectedItem as? String ?: edited.preset
        edited.memoryLimitMb = memoryField.text.trim().toIntOrNull() ?: -1
        edited.maxConnections = connectionsField.text.trim().toIntOrNull() ?: -1
        edited.idleStopMinutes = idleField.text.trim().toIntOrNull() ?: -1
        edited.customDataDir = customDataDirField.text.trim()
        edited.autoStart = autoStartCheckBox.isSelected
        return edited
    }

    override fun doValidate(): ValidationInfo? {
        val edited = editedProfile()
        if (portField.text.trim().toIntOrNull() == null) {
            return ValidationInfo("Port must be a number.", portField)
        }
        if (memoryField.text.trim().toIntOrNull() == null) {
            return ValidationInfo("Memory limit must be a number (MB).", memoryField)
        }
        if (connectionsField.text.trim().toIntOrNull() == null) {
            return ValidationInfo("Max connections must be a number.", connectionsField)
        }
        if (idleField.text.trim().toIntOrNull() == null) {
            return ValidationInfo("Idle auto-stop must be a number (minutes, 0 = off).", idleField)
        }
        val error = service.validateProfile(edited, excludeId = edited.id)
        return error?.let { ValidationInfo(it) }
    }

    override fun createCenterPanel(): JComponent {
        return FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel("Name:"), nameField)
            .addLabeledComponent(JBLabel("Port:"), portField)
            .addLabeledComponent(JBLabel("Database Name:"), databaseField)
            .addLabeledComponent(JBLabel("Character Set:"), charsetCombo)
            .addLabeledComponent(JBLabel("Resource Preset:"), presetCombo)
            .addLabeledComponent(JBLabel("Memory Limit MB (buffer pool):"), memoryField)
            .addLabeledComponent(JBLabel("Max Connections:"), connectionsField)
            .addLabeledComponent(JBLabel("Idle Auto-Stop Minutes (0=off):"), idleField)
            .addLabeledComponent(JBLabel("Custom Data Dir:"), customDataDirField)
            .addComponent(autoStartCheckBox)
            .addComponent(
                JBLabel(
                    "Port / data dir / charset / resource changes apply on next start. " +
                        "Renaming changes the default data dir (instances/<slug>) unless a custom data dir is set."
                )
            )
            .panel
    }
}
