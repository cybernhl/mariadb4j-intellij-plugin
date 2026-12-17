package ch.vorburger.mariadb4j.intellij

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

class MariaDB4jStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        // Starts every profile with autoStart=true, capped by
        // maxRunningInstances; skipped profiles are logged explicitly.
        val service = project.getService(MariaDB4jProjectService::class.java)
        service.startAutoStartProfiles()
    }
}
