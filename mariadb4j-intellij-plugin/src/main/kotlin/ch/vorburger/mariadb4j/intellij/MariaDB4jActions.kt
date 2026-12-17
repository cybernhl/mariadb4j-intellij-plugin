package ch.vorburger.mariadb4j.intellij

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager

/**
 * Tools-menu actions. Each delegates to the project service and acts on
 * the currently selected instance profile; update() only reads the
 * volatile state, so it is safe on a background thread.
 */
abstract class MariaDB4jServiceAction : AnAction() {

    protected fun service(e: AnActionEvent): MariaDB4jProjectService? =
        e.project?.getService(MariaDB4jProjectService::class.java)

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val service = service(e)
        e.presentation.isEnabledAndVisible = service != null && isEnabledFor(service.state)
    }

    protected open fun isEnabledFor(state: DbState): Boolean = true
}

class MariaDB4jStartAction : MariaDB4jServiceAction() {
    override fun actionPerformed(e: AnActionEvent) {
        service(e)?.startDB()
    }

    override fun isEnabledFor(state: DbState): Boolean =
        state == DbState.STOPPED || state == DbState.ERROR
}

class MariaDB4jStopAction : MariaDB4jServiceAction() {
    override fun actionPerformed(e: AnActionEvent) {
        service(e)?.stopDB()
    }

    override fun isEnabledFor(state: DbState): Boolean = state == DbState.RUNNING
}

class MariaDB4jRestartAction : MariaDB4jServiceAction() {
    override fun actionPerformed(e: AnActionEvent) {
        service(e)?.restartDB()
    }

    override fun isEnabledFor(state: DbState): Boolean =
        state == DbState.RUNNING || state == DbState.STOPPED || state == DbState.ERROR
}

class MariaDB4jOpenToolWindowAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project: Project = e.project ?: return
        ToolWindowManager.getInstance(project).getToolWindow("MariaDB4j")?.activate(null)
    }
}
