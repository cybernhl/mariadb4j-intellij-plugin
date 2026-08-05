package ch.vorburger.mariadb4j.intellij

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

class MariaDB4jStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        val settings = MariaDB4jSettings.getInstance(project)
        if (settings.state.autoStart) {
            val service = project.getService(MariaDB4jProjectService::class.java)
            service.startDB()
        }
    }
}
