package ch.vorburger.mariadb4j.intellij

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import org.jetbrains.annotations.Nls
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel

class MariaDB4jConfigurable(private val project: Project) : Configurable {
    private var mainPanel: JPanel? = null
    private var portField: JBTextField? = null
    private var autoStartCheckBox: JBCheckBox? = null
    private var autoStopCheckBox: JBCheckBox? = null
    private var dbNameField: JBTextField? = null
    private var characterSetCombo: JComboBox<String>? = null
    private var customDataDirField: JBTextField? = null
    private var keyTablesField: JBTextField? = null

    @Nls(capitalization = Nls.Capitalization.Title)
    override fun getDisplayName(): String = "MariaDB4j"

    override fun createComponent(): JComponent {
        portField = JBTextField()
        autoStartCheckBox = JBCheckBox("Auto Start with Project")
        autoStopCheckBox = JBCheckBox("Auto Stop on Project Close")
        dbNameField = JBTextField()
        characterSetCombo = JComboBox(MariaDB4jSettings.CHARACTER_SETS.toTypedArray())
        customDataDirField = JBTextField().apply {
            emptyText.text = "Empty = <project>/.idea/mariadb4j/data"
        }
        keyTablesField = JBTextField().apply {
            emptyText.text = "accounts,characters,etcitem,droplist"
        }

        val panel = FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel("Database Port:"), portField!!)
            .addLabeledComponent(JBLabel("Default Database Name:"), dbNameField!!)
            .addLabeledComponent(JBLabel("Character Set (next start):"), characterSetCombo!!)
            .addLabeledComponent(JBLabel("Custom Data Dir:"), customDataDirField!!)
            .addLabeledComponent(JBLabel("Key Tables (comma-separated):"), keyTablesField!!)
            .addComponent(autoStartCheckBox!!)
            .addComponent(autoStopCheckBox!!)
            .addComponentFillVertically(JPanel(), 0)
            .panel
        mainPanel = panel
        return panel
    }

    override fun isModified(): Boolean {
        val state = MariaDB4jSettings.getInstance(project).state
        return portField?.text != state.port.toString() ||
                autoStartCheckBox?.isSelected != state.autoStart ||
                autoStopCheckBox?.isSelected != state.autoStop ||
                dbNameField?.text != state.databaseName ||
                (characterSetCombo?.selectedItem as? String) != state.characterSet ||
                customDataDirField?.text != state.customDataDir ||
                keyTablesField?.text != state.keyTables
    }

    override fun apply() {
        val state = MariaDB4jSettings.getInstance(project).state
        portField?.text?.toIntOrNull()?.takeIf { it in 1..65535 }?.let { state.port = it }
        autoStartCheckBox?.isSelected?.let { state.autoStart = it }
        autoStopCheckBox?.isSelected?.let { state.autoStop = it }
        dbNameField?.text?.trim()?.takeIf { it.isNotEmpty() }?.let { state.databaseName = it }
        (characterSetCombo?.selectedItem as? String)?.let { state.characterSet = it }
        customDataDirField?.text?.let { state.customDataDir = it.trim() }
        keyTablesField?.text?.let { state.keyTables = it.trim() }
    }

    override fun reset() {
        val state = MariaDB4jSettings.getInstance(project).state
        portField?.text = state.port.toString()
        autoStartCheckBox?.isSelected = state.autoStart
        autoStopCheckBox?.isSelected = state.autoStop
        dbNameField?.text = state.databaseName
        characterSetCombo?.selectedItem = state.characterSet
        customDataDirField?.text = state.customDataDir
        keyTablesField?.text = state.keyTables
    }
}
