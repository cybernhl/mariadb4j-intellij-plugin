package ch.vorburger.mariadb4j.intellij

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.table.JBTable
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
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
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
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
            text = "Press Verify while the database is running to inspect its tables."
        }
        private val logArea = JBTextArea().apply { isEditable = false }
        private val tabs = JBTabbedPane()

        private val uptimeTimer = Timer(1000) {
            if (service.state == DbState.RUNNING) refreshHealth()
        }

        private val stateListener: (DbState) -> Unit = {
            ApplicationManager.getApplication().invokeLater { refresh() }
        }
        private val logListener: (String) -> Unit = { line ->
            ApplicationManager.getApplication().invokeLater {
                logArea.append(line + "\n")
                logArea.caretPosition = logArea.document.length
            }
        }

        init {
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
            top.add(header)
            top.add(connectionPanel)
            top.add(actions)

            tabs.addTab("Query", buildQueryPanel())
            tabs.addTab("Tables", buildTablesPanel())
            tabs.addTab("Verify", JBScrollPane(verifyArea))
            tabs.addTab("Log", buildLogPanel())

            contentPanel.add(top, BorderLayout.NORTH)
            contentPanel.add(tabs, BorderLayout.CENTER)

            startButton.addActionListener { service.startDB() }
            stopButton.addActionListener { service.stopDB() }
            restartButton.addActionListener { service.restartDB() }
            loadSqlButton.addActionListener { service.loadSql() }
            resetButton.addActionListener { confirmReset() }
            backupButton.addActionListener { service.exportBackup() }
            restoreButton.addActionListener { chooseRestore() }
            verifyButton.addActionListener {
                verifyArea.text = "Verifying..."
                tabs.selectedIndex = TAB_VERIFY
                service.verifyDatabase { text ->
                    ApplicationManager.getApplication().invokeLater {
                        verifyArea.text = text
                        refreshHealth()
                    }
                }
            }
            autoConnectButton.addActionListener { service.integrateWithDatabaseExplorer() }
            copyUrlButton.addActionListener {
                val url = service.getJdbcUrl()
                val selection = StringSelection(url)
                Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, selection)
                service.appendLog("JDBC URL copied: $url")
            }
            openBackupsButton.addActionListener { service.openFolder(service.getBackupDir()) }
            openDataDirButton.addActionListener { service.openFolder(service.getDataDir()) }

            for (line in service.getLogSnapshot()) {
                logArea.append(line + "\n")
            }
            logArea.caretPosition = logArea.document.length

            service.addStateListener(stateListener)
            service.addLogListener(logListener)
            uptimeTimer.start()
            refresh()
        }

        private fun buildQueryPanel(): JComponent {
            val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2)))
            toolbar.add(executeButton)
            toolbar.add(JBLabel("History:"))
            historyCombo.prototypeDisplayValue = "SELECT * FROM accounts LIMIT 20; -- history"
            toolbar.add(historyCombo)

            executeButton.addActionListener { executeQuery() }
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
            val sql = queryInput.text.trim()
            if (sql.isEmpty()) return
            if (isDangerous(sql)) {
                val choice = Messages.showYesNoDialog(
                    project,
                    "這段 SQL 含有危險語句（DROP / TRUNCATE / 無 WHERE 的 DELETE），確定要執行嗎？\n\n${sql.take(300)}",
                    "Dangerous SQL",
                    Messages.getWarningIcon()
                )
                if (choice != Messages.YES) {
                    service.appendLog("Dangerous query cancelled by user.")
                    return
                }
            }
            executeButton.isEnabled = false
            queryResult.text = "Executing..."
            service.executeQuery(sql) { text ->
                ApplicationManager.getApplication().invokeLater {
                    queryResult.text = text
                    queryResult.caretPosition = 0
                    executeButton.isEnabled = service.state == DbState.RUNNING
                    refreshHistory()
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
            refreshTablesButton.isEnabled = false
            service.listTables { tables, error ->
                ApplicationManager.getApplication().invokeLater {
                    refreshTablesButton.isEnabled = service.state == DbState.RUNNING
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
            val info = service.getConnectionInfo()
            val choice = Messages.showDialog(
                project,
                "確定要重置資料庫 '${info.databaseName}' 嗎？\n所有資料表將被刪除並重建空資料庫。",
                "Reset Database",
                arrayOf("先備份再重置", "直接重置", "取消"),
                0,
                Messages.getWarningIcon()
            )
            when (choice) {
                0 -> service.resetAndMock(backupFirst = true)
                1 -> service.resetAndMock(backupFirst = false)
                else -> service.appendLog("Reset cancelled.")
            }
        }

        private fun chooseRestore() {
            val backups = service.listBackups()
            if (backups.isEmpty()) {
                Messages.showInfoMessage(
                    project,
                    "備份目錄裡還沒有 .sql 備份檔。\n${service.getBackupDir().absolutePath}",
                    "Restore Backup"
                )
                return
            }
            val labels = backups.map { "${it.name}  (${formatBytes(it.length())})" }.toTypedArray()
            val picked = Messages.showChooseDialog(
                project,
                "選擇要還原的備份檔（新到舊）：",
                "Restore Backup",
                Messages.getQuestionIcon(),
                labels,
                labels[0]
            )
            if (picked < 0) {
                service.appendLog("Restore cancelled.")
                return
            }
            val backupFile = backups[picked]
            val info = service.getConnectionInfo()
            val choice = Messages.showDialog(
                project,
                "確定要把 ${backupFile.name} 還原進資料庫 '${info.databaseName}' 嗎？\n同名資料表會被備份內容覆寫。",
                "Restore Backup",
                arrayOf("先備份目前資料再還原", "直接還原", "取消"),
                0,
                Messages.getWarningIcon()
            )
            when (choice) {
                0 -> service.restoreBackup(backupFile, backupFirst = true)
                1 -> service.restoreBackup(backupFile, backupFirst = false)
                else -> service.appendLog("Restore cancelled.")
            }
        }

        private fun refreshHealth() {
            val info = service.getConnectionInfo()
            val version = service.serverVersion ?: info.version
            val parts = mutableListOf("MariaDB $version", "port ${info.port}")
            service.tableCount?.let { parts.add("$it tables") }
            if (service.state == DbState.RUNNING) {
                parts.add("up ${formatUptime(service.uptimeMillis())}")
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
            val state = service.state
            val info = service.getConnectionInfo()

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
                DbState.ERROR -> "Error: ${service.lastError ?: "unknown"}"
            }
            refreshHealth()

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
        }

        companion object {
            private const val TAB_QUERY = 0
            private const val TAB_TABLES = 1
            private const val TAB_VERIFY = 2
            private const val TAB_LOG = 3
        }
    }
}
