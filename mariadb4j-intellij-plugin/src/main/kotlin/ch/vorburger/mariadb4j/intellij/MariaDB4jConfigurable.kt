package ch.vorburger.mariadb4j.intellij

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import org.jetbrains.annotations.Nls
import java.awt.GridLayout
import javax.swing.*

class MariaDB4jConfigurable(private val project: Project) : Configurable {
    private var mainPanel: JPanel? = null
    private var portField: JTextField? = null
    private var autoStartCheckBox: JCheckBox? = null
    private var autoStopCheckBox: JCheckBox? = null
    private var dbNameField: JTextField? = null

    @Nls(capitalization = Nls.Capitalization.Title)
    override fun getDisplayName(): String = "MariaDB4j"

    override fun createComponent(): JComponent {
        val panel = JPanel(GridLayout(4, 2))
        mainPanel = panel

        panel.add(JLabel("Database Port:"))
        portField = JTextField().also { panel.add(it) }

        panel.add(JLabel("Auto Start with Project:"))
        autoStartCheckBox = JCheckBox().also { panel.add(it) }

        panel.add(JLabel("Auto Stop on Project Close:"))
        autoStopCheckBox = JCheckBox().also { panel.add(it) }

        panel.add(JLabel("Default Database Name:"))
        dbNameField = JTextField().also { panel.add(it) }

        return panel
    }

    override fun isModified(): Boolean {
        val state = MariaDB4jSettings.getInstance(project).state
        return portField?.text != state.port.toString() ||
                autoStartCheckBox?.isSelected != state.autoStart ||
                autoStopCheckBox?.isSelected != state.autoStop ||
                dbNameField?.text != state.databaseName
    }

    override fun apply() {
        val state = MariaDB4jSettings.getInstance(project).state
        portField?.text?.toIntOrNull()?.let { state.port = it }
        autoStartCheckBox?.isSelected?.let { state.autoStart = it }
        autoStopCheckBox?.isSelected?.let { state.autoStop = it }
        dbNameField?.text?.let { state.databaseName = it }
    }

    override fun reset() {
        val state = MariaDB4jSettings.getInstance(project).state
        portField?.text = state.port.toString()
        autoStartCheckBox?.isSelected = state.autoStart
        autoStopCheckBox?.isSelected = state.autoStop
        dbNameField?.text = state.databaseName
    }
}
