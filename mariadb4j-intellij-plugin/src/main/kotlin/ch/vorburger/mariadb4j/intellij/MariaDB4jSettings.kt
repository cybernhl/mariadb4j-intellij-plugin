package ch.vorburger.mariadb4j.intellij

import com.intellij.openapi.components.*
import com.intellij.openapi.project.Project

@Service(Service.Level.PROJECT)
@State(name = "MariaDB4jSettings", storages = [Storage("mariadb4j.xml")])
class MariaDB4jSettings : PersistentStateComponent<MariaDB4jSettings.State> {

    class State {
        var port: Int = 3306
        var autoStart: Boolean = false
        var autoStop: Boolean = true
        var databaseName: String = "test"

        /** Server default character set, applied on next start. */
        var characterSet: String = "utf8mb4"

        /** Empty = default <project>/.idea/mariadb4j/data. */
        var customDataDir: String = ""

        /** Comma-separated tables whose row counts Verify reports. */
        var keyTables: String = "accounts,characters,etcitem,droplist"

        /** Last path chosen in Load SQL (file or folder), for reopening there. */
        var lastSqlPath: String = ""
    }

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    companion object {
        @JvmStatic
        fun getInstance(project: Project): MariaDB4jSettings = project.getService(MariaDB4jSettings::class.java)

        val CHARACTER_SETS = listOf("utf8mb4", "utf8", "big5", "latin1")
    }
}
