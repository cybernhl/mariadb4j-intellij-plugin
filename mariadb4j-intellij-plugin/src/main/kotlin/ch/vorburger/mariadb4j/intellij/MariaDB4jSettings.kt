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
    }

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    companion object {
        @JvmStatic
        fun getInstance(project: Project): MariaDB4jSettings = project.getService(MariaDB4jSettings::class.java)
    }
}
