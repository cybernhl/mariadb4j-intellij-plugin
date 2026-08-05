package ch.vorburger.mariadb4j.intellij

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import java.awt.BorderLayout
import java.awt.GridLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel

class MariaDB4jToolWindowFactory : ToolWindowFactory {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val toolWindowContent = MariaDB4jToolWindowContent(project)
        val content = ContentFactory.getInstance().createContent(toolWindowContent.contentPanel, "", false)
        toolWindow.contentManager.addContent(content)
    }

    private class MariaDB4jToolWindowContent(project: Project) {
        val contentPanel = JPanel()
        private val startButton = JButton("Start MariaDB")
        private val stopButton = JButton("Stop MariaDB")
        private val loadSqlButton = JButton("Load SQL")
        private val resetMockButton = JButton("Reset & Mock")
        private val verifyButton = JButton("Verify Content")
        private val copyUrlButton = JButton("Copy JDBC URL")
        private val autoConnectButton = JButton("Auto Connect")
        private val statusLabel = JLabel("Status: Stopped")

        init {
            contentPanel.layout = BorderLayout()

            val controls = JPanel()
            controls.layout = GridLayout(3, 2)
            controls.add(startButton)
            controls.add(stopButton)
            controls.add(loadSqlButton)
            controls.add(resetMockButton)
            controls.add(verifyButton)
            controls.add(copyUrlButton)
            controls.add(autoConnectButton)

            contentPanel.add(statusLabel, BorderLayout.NORTH)
            contentPanel.add(controls, BorderLayout.CENTER)

            val service = project.getService(MariaDB4jProjectService::class.java)

            startButton.addActionListener {
                service.startDB()
                updateStatus(service)
            }

            stopButton.addActionListener {
                service.stopDB()
                updateStatus(service)
            }

            loadSqlButton.addActionListener {
                service.loadSql()
            }

            resetMockButton.addActionListener {
                service.resetAndMock()
            }

            verifyButton.addActionListener {
                service.verifyDatabase()
            }

            copyUrlButton.addActionListener {
                val url = service.getJdbcUrl()
                val selection = StringSelection(url)
                Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, selection)
            }

            autoConnectButton.addActionListener {
                service.integrateWithDatabaseExplorer()
            }

            updateStatus(service)
        }

        private fun updateStatus(service: MariaDB4jProjectService) {
            val running = service.isRunning()
            statusLabel.text = "Status: ${if (running) "Running" else "Stopped"}"
            startButton.isEnabled = !running
            stopButton.isEnabled = running
            loadSqlButton.isEnabled = running
            resetMockButton.isEnabled = running
            verifyButton.isEnabled = running
            copyUrlButton.isEnabled = running
            autoConnectButton.isEnabled = running
        }
    }
}
