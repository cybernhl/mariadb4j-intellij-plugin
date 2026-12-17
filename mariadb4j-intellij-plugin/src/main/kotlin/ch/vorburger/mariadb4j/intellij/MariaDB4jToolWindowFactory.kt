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
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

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
        private val versionLabel = JBLabel("")

        private val jdbcField = readOnlyField()
        private val userField = readOnlyField()
        private val databaseField = readOnlyField()
        private val dataDirField = readOnlyField()

        private val startButton = JButton("Start", AllIcons.Actions.Execute)
        private val stopButton = JButton("Stop", AllIcons.Actions.Suspend)
        private val loadSqlButton = JButton("Load SQL", AllIcons.Actions.Upload)
        private val resetButton = JButton("Reset", AllIcons.Actions.Rollback)
        private val verifyButton = JButton("Verify", AllIcons.Actions.Refresh)
        private val autoConnectButton = JButton("Auto Connect", AllIcons.Nodes.DataTables)
        private val copyUrlButton = JButton("Copy JDBC URL", AllIcons.Actions.Copy)

        private val verifyArea = JBTextArea().apply {
            isEditable = false
            lineWrap = true
            text = "Press Verify while the database is running to inspect its tables."
        }
        private val logArea = JBTextArea().apply { isEditable = false }
        private val tabs = JBTabbedPane()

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
            header.add(versionLabel)

            val connectionPanel = JPanel(GridBagLayout())
            connectionPanel.border = JBUI.Borders.empty(4, 8)
            addRow(connectionPanel, 0, "JDBC URL:", jdbcField)
            addRow(connectionPanel, 1, "User / Password:", userField)
            addRow(connectionPanel, 2, "Database:", databaseField)
            addRow(connectionPanel, 3, "Data Dir:", dataDirField)

            val actions = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2)))
            actions.add(startButton)
            actions.add(stopButton)
            actions.add(loadSqlButton)
            actions.add(resetButton)
            actions.add(verifyButton)
            actions.add(autoConnectButton)
            actions.add(copyUrlButton)

            val top = JPanel()
            top.layout = BoxLayout(top, BoxLayout.Y_AXIS)
            top.border = JBUI.Borders.empty(6, 4, 2, 4)
            top.add(header)
            top.add(connectionPanel)
            top.add(actions)

            val logPanel = JPanel(BorderLayout())
            val logToolbar = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), JBUI.scale(2)))
            val clearLogButton = JButton("Clear", AllIcons.Actions.GC)
            clearLogButton.addActionListener { logArea.text = "" }
            logToolbar.add(clearLogButton)
            logPanel.add(logToolbar, BorderLayout.NORTH)
            logPanel.add(JBScrollPane(logArea), BorderLayout.CENTER)

            tabs.addTab("Verify", JBScrollPane(verifyArea))
            tabs.addTab("Log", logPanel)

            contentPanel.add(top, BorderLayout.NORTH)
            contentPanel.add(tabs, BorderLayout.CENTER)

            startButton.addActionListener { service.startDB() }
            stopButton.addActionListener { service.stopDB() }
            loadSqlButton.addActionListener { service.loadSql() }
            resetButton.addActionListener { confirmReset() }
            verifyButton.addActionListener {
                verifyArea.text = "Verifying..."
                tabs.selectedIndex = 0
                service.verifyDatabase { text ->
                    ApplicationManager.getApplication().invokeLater { verifyArea.text = text }
                }
            }
            autoConnectButton.addActionListener { service.integrateWithDatabaseExplorer() }
            copyUrlButton.addActionListener {
                val url = service.getJdbcUrl()
                val selection = StringSelection(url)
                Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, selection)
                service.appendLog("JDBC URL copied: $url")
            }

            for (line in service.getLogSnapshot()) {
                logArea.append(line + "\n")
            }
            logArea.caretPosition = logArea.document.length

            service.addStateListener(stateListener)
            service.addLogListener(logListener)
            refresh()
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
            versionLabel.text = "MariaDB ${info.version} · port ${info.port}"

            jdbcField.text = info.jdbcUrl
            userField.text = "${info.user} / (empty)"
            databaseField.text = info.databaseName
            dataDirField.text = info.dataDir

            val running = state == DbState.RUNNING
            startButton.isEnabled = state == DbState.STOPPED || state == DbState.ERROR
            stopButton.isEnabled = running
            loadSqlButton.isEnabled = running
            resetButton.isEnabled = running
            verifyButton.isEnabled = running
            autoConnectButton.isEnabled = running
            copyUrlButton.isEnabled = true
        }

        override fun dispose() {
            service.removeStateListener(stateListener)
            service.removeLogListener(logListener)
        }
    }
}
