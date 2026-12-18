package ch.vorburger.mariadb4j.intellij

import ch.vorburger.mariadb4j.core.InstanceEngine
import ch.vorburger.mariadb4j.core.NotifyLevel
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * IntelliJ adapter over the headless [InstanceEngine] in :mariadb4j-core
 * (batch 4). This service owns what is IDE-specific: profile CRUD and
 * persistence in [MariaDB4jSettings], legacy .idea path resolution, file
 * choosers, background Tasks with progress, and notifications. All
 * instance lifecycle/data operations delegate to the engine, which the
 * CLI shares. Public API is unchanged from the pre-extraction service so
 * the tool window and Tools actions needed no changes.
 */
@Service(Service.Level.PROJECT)
class MariaDB4jProjectService(private val project: Project) : Disposable {
    private val LOG = Logger.getInstance(MariaDB4jProjectService::class.java)

    private val stateListeners = CopyOnWriteArrayList<(String, DbState) -> Unit>()
    private val logListeners = CopyOnWriteArrayList<(String, String) -> Unit>()
    private val profilesListeners = CopyOnWriteArrayList<() -> Unit>()

    private val engine = InstanceEngine(
        profilesProvider = { settings().ensureProfiles() },
        selectedProfileIdProvider = { settings().state.selectedProfileId },
        maxRunningProvider = { settings().state.maxRunningInstances },
        keyTablesProvider = {
            settings().state.keyTables.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        },
        dataDirResolver = { profile -> legacyDataDir(profile) },
        backupDirResolver = { profile -> legacyBackupDir(profile) },
        binaryEnsurer = { onComplete, onError ->
            BinaryDownloader.checkAndDownload(project, Runnable { onComplete() }, onError)
        },
        listener = object : InstanceEngine.Listener {
            override fun onStateChanged(profileId: String, state: DbState) {
                for (listener in stateListeners) {
                    try {
                        listener(profileId, state)
                    } catch (ignored: Exception) {
                    }
                }
            }

            override fun onLog(profileId: String, line: String) {
                val profileName = profileById(profileId)?.name ?: profileId
                LOG.info("[$profileName] $line")
                for (listener in logListeners) {
                    try {
                        listener(profileId, line)
                    } catch (ignored: Exception) {
                    }
                }
            }

            override fun onNotify(profile: InstanceProfile, message: String, level: NotifyLevel) {
                showNotification(
                    profile, message,
                    when (level) {
                        NotifyLevel.INFO -> NotificationType.INFORMATION
                        NotifyLevel.WARNING -> NotificationType.WARNING
                        NotifyLevel.ERROR -> NotificationType.ERROR
                    }
                )
            }

            override fun onProfileChanged(profile: InstanceProfile) {
                settings().syncLegacyIfDefault(profile)
                notifyProfilesChanged()
            }
        }
    )

    init {
        settings().ensureProfiles()
    }

    private fun settings(): MariaDB4jSettings = MariaDB4jSettings.getInstance(project)

    // ------------------------------------------------------------------
    // Profiles (CRUD + persistence stay in the plugin)
    // ------------------------------------------------------------------

    fun profiles(): List<InstanceProfile> = settings().ensureProfiles()
    fun selectedProfile(): InstanceProfile = settings().selectedProfile()
    fun selectedProfileId(): String = selectedProfile().id
    fun profileById(profileId: String): InstanceProfile? = settings().profileById(profileId)

    fun selectProfile(profileId: String) {
        if (profileById(profileId) == null) return
        settings().state.selectedProfileId = profileId
        notifyProfilesChanged()
    }

    fun addProfile(name: String? = null): InstanceProfile {
        val state = settings().state
        val profile = InstanceProfile()
        profile.id = UUID.randomUUID().toString()
        profile.name = engine.uniqueName(name?.trim()?.takeIf { it.isNotEmpty() } ?: engine.nextInstanceName())
        profile.port = engine.nextFreeProfilePort(excludeId = null)
        profile.databaseName = "test"
        profile.characterSet = settings().selectedProfile().characterSet
        val (memory, connections) = InstanceProfile.presetDefaults(InstanceProfile.PRESET_NORMAL)!!
        profile.memoryLimitMb = memory
        profile.maxConnections = connections
        profile.preset = InstanceProfile.PRESET_NORMAL
        state.profiles.add(profile)
        state.selectedProfileId = profile.id
        appendLog(profile.id, "Instance profile '${profile.name}' created (port ${profile.port}).")
        notifyProfilesChanged()
        return profile
    }

    fun duplicateProfile(profileId: String): InstanceProfile? {
        val source = profileById(profileId) ?: return null
        val copy = source.copyProfile()
        copy.id = UUID.randomUUID().toString()
        copy.name = engine.uniqueName("${source.name} copy")
        copy.port = engine.nextFreeProfilePort(excludeId = null)
        copy.customDataDir = ""
        copy.autoStart = false
        settings().state.profiles.add(copy)
        settings().state.selectedProfileId = copy.id
        appendLog(copy.id, "Instance profile '${copy.name}' duplicated from '${source.name}' (port ${copy.port}, fresh data dir).")
        notifyProfilesChanged()
        return copy
    }

    fun updateProfile(edited: InstanceProfile): String? {
        val error = validateProfile(edited, excludeId = edited.id)
        if (error != null) return error
        val stored = profileById(edited.id) ?: return "Profile no longer exists."
        val wasRunning = engine.stateOf(edited.id).let {
            it == DbState.DOWNLOADING || it == DbState.STARTING ||
                it == DbState.RUNNING || it == DbState.STOPPING
        }
        stored.name = edited.name.trim()
        stored.port = edited.port
        stored.databaseName = edited.databaseName.trim()
        stored.characterSet = edited.characterSet
        stored.customDataDir = edited.customDataDir.trim()
        stored.memoryLimitMb = edited.memoryLimitMb
        stored.maxConnections = edited.maxConnections
        stored.preset = edited.preset
        stored.autoStart = edited.autoStart
        stored.idleStopMinutes = edited.idleStopMinutes
        settings().syncLegacyIfDefault(stored)
        appendLog(
            stored.id,
            "Instance profile '${stored.name}' updated" +
                if (wasRunning) " (port/data dir/charset/resource changes apply on next start)." else "."
        )
        notifyProfilesChanged()
        for (listener in stateListeners) {
            try {
                listener(stored.id, engine.stateOf(stored.id))
            } catch (ignored: Exception) {
            }
        }
        return null
    }

    fun removeProfile(profileId: String): Boolean {
        val profile = profileById(profileId) ?: return false
        if (profiles().size <= 1) {
            showNotification(profile, "Cannot remove the last instance profile.", NotificationType.WARNING)
            return false
        }
        val state = engine.stateOf(profileId)
        val active = state == DbState.DOWNLOADING || state == DbState.STARTING ||
            state == DbState.RUNNING || state == DbState.STOPPING
        if (active) {
            appendLog(profileId, "Removing '${profile.name}': stopping instance first. Data directory is kept: ${getDataDir(profile).absolutePath}")
            stopDB(profileId) { finishRemoveProfile(profileId) }
        } else {
            finishRemoveProfile(profileId)
        }
        return true
    }

    private fun finishRemoveProfile(profileId: String) {
        val state = settings().state
        val removed = state.profiles.removeIf { it.id == profileId }
        engine.removeRuntime(profileId)
        if (!removed) return
        if (state.selectedProfileId == profileId) {
            state.selectedProfileId = state.profiles.firstOrNull()?.id ?: ""
        }
        settings().ensureProfiles()
        LOG.info("Instance profile removed: $profileId (data directory kept)")
        notifyProfilesChanged()
    }

    fun validateProfile(candidate: InstanceProfile, excludeId: String?): String? =
        engine.validateProfile(candidate, excludeId)

    fun nextFreeProfilePort(excludeId: String?): Int = engine.nextFreeProfilePort(excludeId)

    private fun notifyProfilesChanged() {
        for (listener in profilesListeners) {
            try {
                listener()
            } catch (ignored: Exception) {
            }
        }
    }

    fun addProfilesListener(listener: () -> Unit) = profilesListeners.add(listener)
    fun removeProfilesListener(listener: () -> Unit) = profilesListeners.remove(listener)
    fun addStateListener(listener: (String, DbState) -> Unit) = stateListeners.add(listener)
    fun removeStateListener(listener: (String, DbState) -> Unit) = stateListeners.remove(listener)
    fun addLogListener(listener: (String, String) -> Unit) = logListeners.add(listener)
    fun removeLogListener(listener: (String, String) -> Unit) = logListeners.remove(listener)

    // ------------------------------------------------------------------
    // Engine views
    // ------------------------------------------------------------------

    val state: DbState get() = engine.state
    val lastError: String? get() = engine.lastErrorOf(selectedProfileId())
    val serverVersion: String? get() = engine.serverVersionOf(selectedProfileId())
    val tableCount: Int? get() = engine.tableCountOf(selectedProfileId())

    fun stateOf(profileId: String): DbState = engine.stateOf(profileId)
    fun lastErrorOf(profileId: String): String? = engine.lastErrorOf(profileId)
    fun serverVersionOf(profileId: String): String? = engine.serverVersionOf(profileId)
    fun tableCountOf(profileId: String): Int? = engine.tableCountOf(profileId)
    fun isRunning(profileId: String = selectedProfileId()): Boolean = engine.isRunning(profileId)
    fun uptimeMillis(profileId: String = selectedProfileId()): Long = engine.uptimeMillis(profileId)
    fun activeInstanceCount(): Int = engine.activeInstanceCount()
    fun getLogSnapshot(profileId: String = selectedProfileId()): List<String> =
        engine.getLogSnapshot(profileId)
    fun getQueryHistory(profileId: String = selectedProfileId()): List<String> =
        engine.getQueryHistory(profileId)
    fun appendLog(message: String) = engine.appendLog(message)
    fun appendLog(profileId: String, message: String) = engine.appendLog(profileId, message)

    override fun dispose() {
        // Global autoStop semantics: stop every running instance on
        // project close when enabled.
        engine.close(stopActiveInstances = settings().state.autoStop)
    }

    // ------------------------------------------------------------------
    // Lifecycle (delegated)
    // ------------------------------------------------------------------

    fun startDB(profileId: String = selectedProfileId()) {
        engine.startDB(profileId)
    }

    fun startAll() = engine.startAll()
    fun stopAll() = engine.stopAll()
    fun startAutoStartProfiles() = engine.startAutoStartProfiles()
    fun restartDB(profileId: String = selectedProfileId()) = engine.restartDB(profileId)
    fun stopDB(profileId: String = selectedProfileId(), onStopped: (() -> Unit)? = null) =
        engine.stopDB(profileId, onStopped)

    private fun showNotification(profile: InstanceProfile, content: String, type: NotificationType) {
        ApplicationManager.getApplication().invokeLater {
            NotificationGroupManager.getInstance()
                .getNotificationGroup("MariaDB4j Notifications")
                .createNotification("MariaDB4j · ${profile.name}", content, type)
                .notify(project)
        }
    }

    // ------------------------------------------------------------------
    // Paths (legacy .idea layout) & connection info
    // ------------------------------------------------------------------

    /**
     * Hard compatibility rule: the Default profile keeps the legacy
     * .idea/mariadb4j/data path; other profiles default to
     * .idea/mariadb4j/instances/<slug>/data. customDataDir wins over both.
     */
    private fun legacyDataDir(profile: InstanceProfile): File {
        val custom = profile.customDataDir.trim()
        if (custom.isNotEmpty()) return File(custom)
        val base = "${project.basePath}${File.separator}.idea${File.separator}mariadb4j"
        return if (profile.id == InstanceProfile.DEFAULT_ID) {
            File("$base${File.separator}data")
        } else {
            File("$base${File.separator}instances${File.separator}${InstanceProfile.slug(profile.name)}${File.separator}data")
        }
    }

    private fun legacyBackupDir(profile: InstanceProfile): File {
        val base = "${project.basePath}${File.separator}.idea${File.separator}mariadb4j"
        return if (profile.id == InstanceProfile.DEFAULT_ID) {
            File("$base${File.separator}backups")
        } else {
            File("$base${File.separator}instances${File.separator}${InstanceProfile.slug(profile.name)}${File.separator}backups")
        }
    }

    fun getDataDir(profile: InstanceProfile): File = engine.getDataDir(profile)
    fun getDataDir(profileId: String = selectedProfileId()): File = engine.getDataDir(profileId)
    fun getBackupDir(profile: InstanceProfile): File = engine.getBackupDir(profile)
    fun getBackupDir(profileId: String = selectedProfileId()): File = engine.getBackupDir(profileId)
    fun getConnectionInfo(profileId: String = selectedProfileId()): ConnectionInfo =
        engine.getConnectionInfo(profileId)
    fun getJdbcUrl(profileId: String = selectedProfileId()): String = engine.getJdbcUrl(profileId)

    // ------------------------------------------------------------------
    // Data operations: IDE chooser/Task wrappers around engine blocking ops
    // ------------------------------------------------------------------

    fun loadSql(profileId: String = selectedProfileId()) {
        val profile = profileById(profileId) ?: return
        if (!engine.isRunning(profileId)) {
            showNotification(profile, "Instance '${profile.name}' is not running.", NotificationType.WARNING)
            return
        }
        val state = settings().state
        val descriptor = FileChooserDescriptor(true, true, false, false, false, true)
            .withFileFilter { vf -> vf.isDirectory || "sql".equals(vf.extension, ignoreCase = true) }
        descriptor.title = "Select SQL Files or Folder for '${profile.name}'"
        val toSelect = state.lastSqlPath.takeIf { it.isNotBlank() }
            ?.let { LocalFileSystem.getInstance().findFileByPath(it) }
        val chosen = FileChooser.chooseFiles(descriptor, project, toSelect)
        if (chosen.isEmpty()) return
        state.lastSqlPath = chosen.first().path

        val chosenFiles = chosen.map { File(it.path) }
        for (file in chosenFiles) {
            if (file.isDirectory && engine.expandSqlFiles(listOf(file)).isEmpty()) {
                appendLog(profileId, "Load SQL: no .sql files in folder ${file.absolutePath}")
            }
        }
        val sqlFiles = engine.expandSqlFiles(chosenFiles)
        if (sqlFiles.isEmpty()) {
            showNotification(profile, "No .sql files selected.", NotificationType.WARNING)
            return
        }
        val dbName = profile.databaseName
        object : Task.Backgroundable(project, "Loading ${sqlFiles.size} SQL file(s) into '${profile.name}'/'$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                try {
                    engine.loadSqlFilesBlocking(profileId, sqlFiles) { index, total, fileName ->
                        indicator.fraction = index.toDouble() / total
                        indicator.text = "(${index + 1}/$total) $fileName"
                    }
                    indicator.fraction = 1.0
                    showNotification(profile, "Loaded ${sqlFiles.size} SQL file(s) into '${profile.name}'/'$dbName'.", NotificationType.INFORMATION)
                } catch (e: Exception) {
                    LOG.error("Load SQL failed", e)
                    showNotification(profile, e.message ?: "SQL load failed.", NotificationType.ERROR)
                }
            }
        }.queue()
    }

    fun resetAndMock(backupFirst: Boolean, profileId: String = selectedProfileId()) {
        val profile = profileById(profileId) ?: return
        if (!engine.isRunning(profileId)) {
            showNotification(profile, "Instance '${profile.name}' is not running.", NotificationType.WARNING)
            return
        }
        val dbName = profile.databaseName
        object : Task.Backgroundable(project, "Resetting '${profile.name}'/'$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    indicator.text = if (backupFirst) "Backing up and resetting '$dbName'..." else "Resetting '$dbName'..."
                    engine.resetBlocking(profileId, backupFirst)
                    showNotification(profile, "Database '$dbName' on '${profile.name}' has been reset.", NotificationType.INFORMATION)
                } catch (e: Exception) {
                    appendLog(profileId, "Reset of '$dbName' aborted/failed: ${e.message}")
                    LOG.error("Reset failed", e)
                    showNotification(profile, "Reset failed: ${e.message}", NotificationType.ERROR)
                }
            }
        }.queue()
    }

    fun exportBackup(profileId: String = selectedProfileId()) {
        val profile = profileById(profileId) ?: return
        if (!engine.isRunning(profileId)) {
            showNotification(profile, "Instance '${profile.name}' is not running.", NotificationType.WARNING)
            return
        }
        val dbName = profile.databaseName
        object : Task.Backgroundable(project, "Backing Up '${profile.name}'/'$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    val backupFile = engine.exportBackupBlocking(profileId)
                    showNotification(profile, "Backup written to ${backupFile.name}", NotificationType.INFORMATION)
                } catch (e: Exception) {
                    appendLog(profileId, "Backup of '$dbName' failed: ${e.message}")
                    LOG.error("Backup failed", e)
                    showNotification(profile, "Backup failed: ${e.message}", NotificationType.ERROR)
                }
            }
        }.queue()
    }

    fun listBackups(profileId: String = selectedProfileId()): List<File> =
        engine.listBackups(profileId)

    fun restoreBackup(backupFile: File, backupFirst: Boolean, profileId: String = selectedProfileId()) {
        val profile = profileById(profileId) ?: return
        if (!engine.isRunning(profileId)) {
            showNotification(profile, "Instance '${profile.name}' is not running.", NotificationType.WARNING)
            return
        }
        val dbName = profile.databaseName
        object : Task.Backgroundable(project, "Restoring ${backupFile.name} into '${profile.name}'/'$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    engine.restoreBlocking(profileId, backupFile, backupFirst)
                    showNotification(profile, "Restored ${backupFile.name} into '${profile.name}'/'$dbName'.", NotificationType.INFORMATION)
                } catch (e: Exception) {
                    appendLog(profileId, "Restore of ${backupFile.name} failed: ${e.message}")
                    LOG.error("Restore failed", e)
                    showNotification(profile, "Restore failed: ${e.message}", NotificationType.ERROR)
                }
            }
        }.queue()
    }

    fun openFolder(dir: File, profileId: String = selectedProfileId()) {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                if (!dir.exists()) dir.mkdirs()
                val os = System.getProperty("os.name").lowercase()
                val command = when {
                    os.contains("win") -> listOf("explorer.exe", dir.absolutePath)
                    os.contains("mac") -> listOf("open", dir.absolutePath)
                    else -> listOf("xdg-open", dir.absolutePath)
                }
                ProcessBuilder(command).start()
                appendLog(profileId, "Opened folder ${dir.absolutePath}")
            } catch (e: Exception) {
                appendLog(profileId, "Could not open folder ${dir.absolutePath}: ${e.message}")
                profileById(profileId)?.let {
                    showNotification(it, "Could not open folder: ${dir.absolutePath}", NotificationType.WARNING)
                }
            }
        }
    }

    fun integrateWithDatabaseExplorer(profileId: String = selectedProfileId()) {
        val profile = profileById(profileId) ?: return
        try {
            Class.forName("com.intellij.database.dataSource.LocalDataSourceManager")
            appendLog(profileId, "Auto Connect: Database Tools detected, automatic data source creation is not implemented yet (see docs/Feature_Roadmap.md).")
            showNotification(profile, "Database Tools detected. Automatic integration is coming soon!", NotificationType.INFORMATION)
        } catch (e: ClassNotFoundException) {
            appendLog(profileId, "Auto Connect: Database Tools not found, connect manually with the JDBC URL.")
            showNotification(profile, "Database Tools (Ultimate/Plugin) not found. Please connect manually.", NotificationType.WARNING)
        }
    }

    fun federatedTemplate(sourceProfileId: String, tableName: String): String =
        engine.federatedTemplate(sourceProfileId, tableName)

    fun executeQuery(sql: String, onResult: (String) -> Unit) =
        executeQuery(selectedProfileId(), sql, onResult)

    fun executeQuery(profileId: String, sql: String, onResult: (String) -> Unit) {
        val profile = profileById(profileId) ?: run {
            onResult("Unknown instance profile.")
            return
        }
        if (sql.isBlank()) {
            onResult("(empty query)")
            return
        }
        if (!engine.isRunning(profileId)) {
            onResult("Instance '${profile.name}' is not running.")
            return
        }
        object : Task.Backgroundable(project, "Executing Query on '${profile.name}'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    val result = engine.queryBlocking(profileId, sql)
                    val body = result.output.ifEmpty { "(no output)" }
                    onResult("$body\n\n[exit ${result.exitCode} · ${result.elapsedMs} ms]")
                } catch (e: Exception) {
                    onResult("Query failed: ${e.message}")
                }
            }
        }.queue()
    }

    fun listTables(onResult: (List<TableInfo>, String?) -> Unit) =
        listTables(selectedProfileId(), onResult)

    fun listTables(profileId: String, onResult: (List<TableInfo>, String?) -> Unit) {
        val profile = profileById(profileId) ?: run {
            onResult(emptyList(), "Unknown instance profile.")
            return
        }
        if (!engine.isRunning(profileId)) {
            onResult(emptyList(), "Instance '${profile.name}' is not running.")
            return
        }
        object : Task.Backgroundable(project, "Listing Tables on '${profile.name}'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    onResult(engine.listTablesBlocking(profileId), null)
                } catch (e: Exception) {
                    appendLog(profileId, "Tables refresh failed: ${e.message}")
                    onResult(emptyList(), "Failed to list tables: ${e.message}")
                }
            }
        }.queue()
    }

    fun verifyDatabase(onResult: (String) -> Unit) =
        verifyDatabase(selectedProfileId(), onResult)

    fun verifyDatabase(profileId: String, onResult: (String) -> Unit) {
        val profile = profileById(profileId) ?: run {
            onResult("Unknown instance profile.")
            return
        }
        if (!engine.isRunning(profileId)) {
            val message = "Instance '${profile.name}' is not running."
            appendLog(profileId, "Verify: $message")
            showNotification(profile, message, NotificationType.WARNING)
            onResult(message)
            return
        }
        object : Task.Backgroundable(project, "Verifying '${profile.name}'/'${profile.databaseName}'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    val result = engine.verifyBlocking(profileId)
                    showNotification(
                        profile,
                        if (result.tables.isEmpty()) {
                            "Database '${profile.databaseName}' on '${profile.name}' is empty (no tables found)."
                        } else {
                            "Database '${profile.databaseName}' on '${profile.name}' contains ${result.tables.size} tables. See the MariaDB4j tool window for details."
                        },
                        NotificationType.INFORMATION
                    )
                    onResult(result.text)
                } catch (e: Exception) {
                    val message = "Verification failed: ${e.message}"
                    appendLog(profileId, message)
                    LOG.error("Verification failed", e)
                    showNotification(profile, message, NotificationType.ERROR)
                    onResult(message)
                }
            }
        }.queue()
    }

    companion object {
        const val VERSION = InstanceEngine.VERSION
    }
}
