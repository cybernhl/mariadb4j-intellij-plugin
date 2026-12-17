package ch.vorburger.mariadb4j.intellij

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import org.jetbrains.annotations.Nls
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Global settings plus the Default instance profile. Additional instance
 * profiles are created/edited in the MariaDB4j tool window (instance
 * selector at the top), which is also where per-instance resource limits
 * (preset, memory, connections, idle auto-stop) live.
 */
class MariaDB4jConfigurable(private val project: Project) : Configurable {
    private var mainPanel: JPanel? = null
    private var portField: JBTextField? = null
    private var autoStartCheckBox: JBCheckBox? = null
    private var autoStopCheckBox: JBCheckBox? = null
    private var dbNameField: JBTextField? = null
    private var characterSetCombo: JComboBox<String>? = null
    private var customDataDirField: JBTextField? = null
    private var keyTablesField: JBTextField? = null
    private var maxRunningField: JBTextField? = null

    @Nls(capitalization = Nls.Capitalization.Title)
    override fun getDisplayName(): String = "MariaDB4j"

    private fun defaultProfile(): InstanceProfile {
        val settings = MariaDB4jSettings.getInstance(project)
        return settings.profileById(InstanceProfile.DEFAULT_ID)
            ?: settings.ensureProfiles().first()
    }

    override fun createComponent(): JComponent {
        portField = JBTextField()
        autoStartCheckBox = JBCheckBox("Auto Start Default Instance with Project")
        autoStopCheckBox = JBCheckBox("Auto Stop All Instances on Project Close")
        dbNameField = JBTextField()
        characterSetCombo = JComboBox(MariaDB4jSettings.CHARACTER_SETS.toTypedArray())
        customDataDirField = JBTextField().apply {
            emptyText.text = "Empty = <project>/.idea/mariadb4j/data"
        }
        keyTablesField = JBTextField().apply {
            emptyText.text = "accounts,characters,etcitem,droplist"
        }
        maxRunningField = JBTextField()

        val panel = FormBuilder.createFormBuilder()
            .addComponent(JBLabel("Instance profiles (add/edit/remove, resource limits) are managed in the MariaDB4j tool window."))
            .addComponent(JBLabel("The fields below edit the Default instance."))
            .addLabeledComponent(JBLabel("Default Instance Port:"), portField!!)
            .addLabeledComponent(JBLabel("Default Database Name:"), dbNameField!!)
            .addLabeledComponent(JBLabel("Character Set (next start):"), characterSetCombo!!)
            .addLabeledComponent(JBLabel("Custom Data Dir:"), customDataDirField!!)
            .addLabeledComponent(JBLabel("Key Tables (comma-separated):"), keyTablesField!!)
            .addLabeledComponent(JBLabel("Max Running Instances:"), maxRunningField!!)
            .addComponent(autoStartCheckBox!!)
            .addComponent(autoStopCheckBox!!)
            .addComponentFillVertically(JPanel(), 0)
            .panel
        mainPanel = panel
        return panel
    }

    override fun isModified(): Boolean {
        val state = MariaDB4jSettings.getInstance(project).state
        val profile = defaultProfile()
        return portField?.text != profile.port.toString() ||
                autoStartCheckBox?.isSelected != profile.autoStart ||
                autoStopCheckBox?.isSelected != state.autoStop ||
                dbNameField?.text != profile.databaseName ||
                (characterSetCombo?.selectedItem as? String) != profile.characterSet ||
                customDataDirField?.text != profile.customDataDir ||
                keyTablesField?.text != state.keyTables ||
                maxRunningField?.text != state.maxRunningInstances.toString()
    }

    override fun apply() {
        val settings = MariaDB4jSettings.getInstance(project)
        val state = settings.state

        val maxRunning = maxRunningField?.text?.toIntOrNull()
            ?: throw ConfigurationException("Max Running Instances must be a number.")
        if (maxRunning !in 1..32) {
            throw ConfigurationException("Max Running Instances must be between 1 and 32.")
        }

        val edited = defaultProfile().copyProfile()
        edited.port = portField?.text?.toIntOrNull()
            ?: throw ConfigurationException("Port must be a number.")
        edited.databaseName = dbNameField?.text?.trim().orEmpty()
        edited.characterSet = (characterSetCombo?.selectedItem as? String) ?: edited.characterSet
        edited.customDataDir = customDataDirField?.text?.trim().orEmpty()
        edited.autoStart = autoStartCheckBox?.isSelected ?: edited.autoStart

        val service = project.getService(MariaDB4jProjectService::class.java)
        val error = service.updateProfile(edited)
        if (error != null) throw ConfigurationException(error)

        state.maxRunningInstances = maxRunning
        autoStopCheckBox?.isSelected?.let { state.autoStop = it }
        keyTablesField?.text?.let { state.keyTables = it.trim() }
    }

    override fun reset() {
        val state = MariaDB4jSettings.getInstance(project).state
        val profile = defaultProfile()
        portField?.text = profile.port.toString()
        autoStartCheckBox?.isSelected = profile.autoStart
        autoStopCheckBox?.isSelected = state.autoStop
        dbNameField?.text = profile.databaseName
        characterSetCombo?.selectedItem = profile.characterSet
        customDataDirField?.text = profile.customDataDir
        keyTablesField?.text = state.keyTables
        maxRunningField?.text = state.maxRunningInstances.toString()
    }
}
