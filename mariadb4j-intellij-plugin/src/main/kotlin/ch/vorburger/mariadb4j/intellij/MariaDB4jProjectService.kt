package ch.vorburger.mariadb4j.intellij

import ch.vorburger.mariadb4j.DB
import ch.vorburger.mariadb4j.DBConfigurationBuilder
import ch.vorburger.mariadb4j.MariaDBOutputStreamLogDispatcher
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
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList

/** Lifecycle state of the embedded database, mirrored by the tool window. */
enum class DbState {
    STOPPED, DOWNLOADING, STARTING, RUNNING, STOPPING, ERROR
}

/** Everything a user (or their application config) needs to connect. */
data class ConnectionInfo(
    val port: Int,
    val databaseName: String,
    val jdbcUrl: String,
    val user: String,
    val password: String,
    val dataDir: String,
    val version: String
)

/** One row of the Tables tab. Row count/size are information_schema estimates. */
data class TableInfo(
    val name: String,
    val rowsApprox: Long?,
    val sizeBytes: Long?
)

@Service(Service.Level.PROJECT)
class MariaDB4jProjectService(private val project: Project) : Disposable {
    private val LOG = Logger.getInstance(MariaDB4jProjectService::class.java)
    private var db: DB? = null

    @Volatile
    var state: DbState = DbState.STOPPED
        private set

    @Volatile
    var lastError: String? = null
        private set

    // Health info, refreshed after start and after Verify/Tables refresh.
    @Volatile
    var startedAtMillis: Long = 0L
        private set

    @Volatile
    var serverVersion: String? = null
        private set

    @Volatile
    var tableCount: Int? = null
        private set

    fun uptimeMillis(): Long =
        if (state == DbState.RUNNING && startedAtMillis > 0) System.currentTimeMillis() - startedAtMillis else 0L

    private val stateListeners = CopyOnWriteArrayList<(DbState) -> Unit>()
    private val logListeners = CopyOnWriteArrayList<(String) -> Unit>()

    private val logBuffer = ArrayDeque<String>()
    private val queryHistory = ArrayDeque<String>()

    fun addStateListener(listener: (DbState) -> Unit) = stateListeners.add(listener)
    fun removeStateListener(listener: (DbState) -> Unit) = stateListeners.remove(listener)
    fun addLogListener(listener: (String) -> Unit) = logListeners.add(listener)
    fun removeLogListener(listener: (String) -> Unit) = logListeners.remove(listener)

    fun getLogSnapshot(): List<String> = synchronized(logBuffer) { logBuffer.toList() }

    fun getQueryHistory(): List<String> = synchronized(queryHistory) { queryHistory.toList() }

    private fun addQueryHistory(sql: String) {
        synchronized(queryHistory) {
            queryHistory.remove(sql)
            queryHistory.addFirst(sql)
            while (queryHistory.size > MAX_QUERY_HISTORY) queryHistory.removeLast()
        }
    }

    fun appendLog(message: String) {
        val line = "[${LocalDateTime.now().format(TIME_FORMAT)}] $message"
        synchronized(logBuffer) {
            logBuffer.addLast(line)
            while (logBuffer.size > MAX_LOG_LINES) logBuffer.removeFirst()
        }
        LOG.info(message)
        for (listener in logListeners) {
            try {
                listener(line)
            } catch (ignored: Exception) {
            }
        }
    }

    private fun setState(newState: DbState, error: String? = null) {
        state = newState
        lastError = if (newState == DbState.ERROR) error else null
        if (newState == DbState.RUNNING) {
            startedAtMillis = System.currentTimeMillis()
        } else if (newState == DbState.STOPPED || newState == DbState.ERROR) {
            startedAtMillis = 0L
            if (newState == DbState.STOPPED) {
                serverVersion = null
                tableCount = null
            }
        }
        appendLog("State: $newState" + if (error != null) " ($error)" else "")
        for (listener in stateListeners) {
            try {
                listener(newState)
            } catch (ignored: Exception) {
            }
        }
    }

    override fun dispose() {
        val settings = MariaDB4jSettings.getInstance(project)
        if (settings.state.autoStop) {
            stopDB()
        } else {
            MariaDBOutputStreamLogDispatcher.lineListener = null
        }
    }

    fun startDB() {
        if (state == DbState.DOWNLOADING || state == DbState.STARTING ||
            state == DbState.RUNNING || state == DbState.STOPPING
        ) {
            appendLog("Start ignored: database is $state.")
            return
        }
        setState(DbState.DOWNLOADING)
        appendLog("Checking MariaDB $VERSION binaries...")
        // BinaryDownloader may invoke onComplete synchronously when the
        // binaries already exist; never start the DB on the caller's (EDT)
        // thread.
        ApplicationManager.getApplication().executeOnPooledThread {
            BinaryDownloader.checkAndDownload(
                project,
                onComplete = { doStart() },
                onError = { e ->
                    appendLog("Binary download failed: ${e.message}")
                    setState(DbState.ERROR, "Download failed: ${e.message}")
                    showNotification("Failed to download MariaDB binaries: ${e.message}", NotificationType.ERROR)
                }
            )
        }
    }

    fun restartDB() {
        when (state) {
            DbState.DOWNLOADING, DbState.STARTING, DbState.STOPPING -> {
                appendLog("Restart ignored: database is $state.")
                return
            }
            DbState.STOPPED, DbState.ERROR -> {
                appendLog("Restart requested while $state; starting.")
                startDB()
            }
            DbState.RUNNING -> {
                val currentDb = db
                if (currentDb == null) {
                    startDB()
                    return
                }
                appendLog("Restarting MariaDB4j...")
                setState(DbState.STOPPING)
                ApplicationManager.getApplication().executeOnPooledThread {
                    try {
                        currentDb.stop()
                        db = null
                        MariaDBOutputStreamLogDispatcher.lineListener = null
                        appendLog("Stopped for restart.")
                        setState(DbState.STOPPED)
                        startDB()
                    } catch (e: Exception) {
                        appendLog("Restart failed while stopping: ${e.message}")
                        LOG.error("Restart failed", e)
                        setState(DbState.ERROR, e.message ?: e.javaClass.simpleName)
                        showNotification("Restart failed: ${e.message}", NotificationType.ERROR)
                    }
                }
            }
        }
    }

    /**
     * Probes the configured port. If it is taken, picks the next free port,
     * updates settings, and says so in log + notification (never silent).
     * There is an inherent race between probing and mariadbd binding.
     */
    private fun resolvePort(settings: MariaDB4jSettings.State): Int {
        val wanted = settings.port
        if (isPortFree(wanted)) return wanted

        var candidate = -1
        for (p in (wanted + 1)..(wanted + 100)) {
            if (p > 65535) break
            if (isPortFree(p)) {
                candidate = p
                break
            }
        }
        if (candidate < 0) {
            ServerSocket(0).use { candidate = it.localPort }
        }
        settings.port = candidate
        appendLog("Port $wanted is already in use; switched to free port $candidate (settings updated).")
        showNotification(
            "Port $wanted was already in use; MariaDB4j switched to port $candidate. Update your app config / JDBC URL.",
            NotificationType.WARNING
        )
        return candidate
    }

    private fun isPortFree(port: Int): Boolean = try {
        ServerSocket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress(port))
            true
        }
    } catch (e: Exception) {
        false
    }

    private fun doStart() {
        setState(DbState.STARTING)
        try {
            val platformKey = PlatformDetector.getPlatformKey()
            val userHome = File(System.getProperty("user.home"))
            val binDir = File(userHome, ".mariadb4j/bin/$VERSION/$platformKey")

            val osFolder = if (platformKey.contains("mac")) "osx" else if (platformKey.contains("win")) "winx64" else "linux"
            var actualBaseDir = File(binDir, "ch/vorburger/mariadb4j/mariadb-$VERSION/$osFolder")

            if (!actualBaseDir.exists()) {
                appendLog("Precise binary path not found, searching under ${binDir.absolutePath}")
                actualBaseDir = findBaseDir(binDir) ?: binDir
            }

            val libDir = File(actualBaseDir, "libs")
            if (!libDir.exists() && !libDir.mkdirs()) {
                appendLog("Warning: failed to create libs directory ${libDir.absolutePath}")
            }

            val missingDeps = DependencyChecker.checkMissingDependencies(libDir)
            if (missingDeps.isNotEmpty()) {
                appendLog("Warning: missing OS dependencies: ${missingDeps.joinToString(", ")}. Database might fail to start.")
                showNotification("Missing OS dependencies: ${missingDeps.joinToString(", ")}. Database might fail to start. Check the MariaDB4j log.", NotificationType.WARNING)
            }

            val settings = MariaDB4jSettings.getInstance(project).state
            val port = resolvePort(settings)

            val config = DBConfigurationBuilder.newBuilder()
            config.setPort(port)
            config.setUnpackingFromClasspath(false)
            if (settings.characterSet.isNotBlank()) {
                config.setDefaultCharacterSet(settings.characterSet)
            }

            if (actualBaseDir.exists()) {
                config.setBaseDir(actualBaseDir)
                BinaryDownloader.setExecutablePermissions(actualBaseDir)
            }
            if (libDir.exists()) {
                config.setLibDir(libDir)
            }

            val dataDir = getDataDir()
            config.setDataDir(dataDir)

            // Feed mariadbd output into the log console. Global listener:
            // with several projects running, the last started one wins.
            MariaDBOutputStreamLogDispatcher.lineListener = { line -> appendLog("[mariadbd] $line") }

            appendLog("Starting MariaDB $VERSION on port $port (charset ${settings.characterSet}), data dir ${dataDir.absolutePath}")
            db = DB.newEmbeddedDB(config.build())
            db?.start()

            setState(DbState.RUNNING)
            showNotification("MariaDB4j started at port $port", NotificationType.INFORMATION)
            refreshHealthInfo()
        } catch (e: Exception) {
            db = null
            MariaDBOutputStreamLogDispatcher.lineListener = null
            appendLog("Failed to start MariaDB4j: ${e.message}")
            LOG.error("Failed to start MariaDB4j", e)
            setState(DbState.ERROR, e.message ?: e.javaClass.simpleName)
            showNotification("Failed to start MariaDB4j: ${e.message}", NotificationType.ERROR)
        }
    }

    /** Caches SELECT VERSION() and table count; runs off the EDT. */
    private fun refreshHealthInfo() {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val settings = MariaDB4jSettings.getInstance(project).state
                val mariadbBin = findMariadbBinary() ?: return@executeOnPooledThread
                serverVersion = queryColumn(mariadbBin, settings.port, "SELECT VERSION();").firstOrNull()
                tableCount = queryColumn(
                    mariadbBin, settings.port,
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = '${settings.databaseName}';"
                ).firstOrNull()?.toIntOrNull()
                appendLog("Server version: ${serverVersion ?: "?"}, tables in '${settings.databaseName}': ${tableCount ?: "?"}")
                // Nudge the UI to repaint health info without a state change.
                for (listener in stateListeners) {
                    try {
                        listener(state)
                    } catch (ignored: Exception) {
                    }
                }
            } catch (e: Exception) {
                appendLog("Warning: could not query server version/table count: ${e.message}")
            }
        }
    }

    private fun findBaseDir(root: File?): File? {
        if (root == null || !root.exists()) return null

        val binDir = File(root, "bin")
        if (binDir.exists() && (File(binDir, "mariadbd").exists() || File(binDir, "mysqld.exe").exists() || File(binDir, "mariadb").exists())) {
            return root
        }

        val files = root.listFiles()
        if (files != null) {
            for (f in files) {
                if (f.isDirectory) {
                    val found = findBaseDir(f)
                    if (found != null) return found
                }
            }
        }
        return null
    }

    fun stopDB() {
        val currentDb = db
        if (currentDb == null) {
            if (state != DbState.STOPPED) setState(DbState.STOPPED)
            return
        }
        if (state == DbState.STOPPING) return
        setState(DbState.STOPPING)
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                currentDb.stop()
                db = null
                MariaDBOutputStreamLogDispatcher.lineListener = null
                appendLog("MariaDB4j stopped.")
                setState(DbState.STOPPED)
                showNotification("MariaDB4j stopped.", NotificationType.INFORMATION)
            } catch (e: Exception) {
                appendLog("Failed to stop MariaDB4j: ${e.message}")
                LOG.error("Failed to stop MariaDB4j", e)
                setState(DbState.ERROR, e.message ?: e.javaClass.simpleName)
                showNotification("Failed to stop MariaDB4j: ${e.message}", NotificationType.ERROR)
            }
        }
    }

    /**
     * Ensures that the specified database exists.
     * On Windows, the mysql client fails if the database doesn't exist when passed via -D.
     */
    private fun ensureDatabaseExists(dbName: String?) {
        if (db == null || dbName.isNullOrEmpty()) return
        try {
            // We use a null database name here so the command can run even if the target DB doesn't exist
            val sql = "CREATE DATABASE IF NOT EXISTS `$dbName`;"
            ByteArrayInputStream(sql.toByteArray()).use { `is` ->
                db?.source(`is`, null, null, null)
            }
            appendLog("Ensured database exists: $dbName")
        } catch (e: Exception) {
            appendLog("Warning: failed to ensure database exists: $dbName (${e.message})")
        }
    }

    private fun showNotification(content: String, type: NotificationType) {
        ApplicationManager.getApplication().invokeLater {
            NotificationGroupManager.getInstance()
                .getNotificationGroup("MariaDB4j Notifications")
                .createNotification("MariaDB4j", content, type)
                .notify(project)
        }
    }

    /**
     * Load SQL: multi-select files and/or folders. A folder contributes its
     * top-level *.sql files in name order. Files run sequentially; the first
     * failure stops the batch and reports which file failed.
     */
    fun loadSql() {
        val currentDb = db ?: run {
            showNotification("Database is not running.", NotificationType.WARNING)
            return
        }
        val settings = MariaDB4jSettings.getInstance(project).state

        val descriptor = FileChooserDescriptor(true, true, false, false, false, true)
            .withFileFilter { vf -> vf.isDirectory || "sql".equals(vf.extension, ignoreCase = true) }
        descriptor.title = "Select SQL Files or Folder"

        val toSelect = settings.lastSqlPath.takeIf { it.isNotBlank() }
            ?.let { LocalFileSystem.getInstance().findFileByPath(it) }
        val chosen = FileChooser.chooseFiles(descriptor, project, toSelect)
        if (chosen.isEmpty()) return

        settings.lastSqlPath = chosen.first().path

        val sqlFiles = mutableListOf<File>()
        for (vf in chosen) {
            val file = File(vf.path)
            if (file.isDirectory) {
                val inFolder = file.listFiles { f -> f.isFile && f.extension.equals("sql", ignoreCase = true) }
                    ?.sortedBy { it.name.lowercase() } ?: emptyList()
                if (inFolder.isEmpty()) appendLog("Load SQL: no .sql files in folder ${file.absolutePath}")
                sqlFiles.addAll(inFolder)
            } else {
                sqlFiles.add(file)
            }
        }
        if (sqlFiles.isEmpty()) {
            showNotification("No .sql files selected.", NotificationType.WARNING)
            return
        }

        val dbName = settings.databaseName
        object : Task.Backgroundable(project, "Loading ${sqlFiles.size} SQL file(s) into '$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                // Fix for Windows: ensure the database exists before sourcing,
                // as the mysql client fails if the DB passed via -D is unknown.
                indicator.text = "Ensuring database '$dbName' exists..."
                ensureDatabaseExists(dbName)

                for ((index, file) in sqlFiles.withIndex()) {
                    indicator.fraction = index.toDouble() / sqlFiles.size
                    indicator.text = "(${index + 1}/${sqlFiles.size}) ${file.name}"
                    appendLog("Load SQL (${index + 1}/${sqlFiles.size}): ${file.absolutePath}")
                    try {
                        FileInputStream(file).use { input ->
                            currentDb.source(input, null, null, dbName)
                        }
                        appendLog("Load SQL OK: ${file.name}")
                    } catch (e: Exception) {
                        appendLog("Load SQL FAILED at ${file.name} (${index + 1}/${sqlFiles.size}): ${e.message}. Batch stopped.")
                        LOG.error("Failed to execute SQL script: ${file.absolutePath}", e)
                        showNotification(
                            "SQL load stopped at ${file.name}: ${e.message}",
                            NotificationType.ERROR
                        )
                        return
                    }
                }
                indicator.fraction = 1.0
                appendLog("Load SQL finished: ${sqlFiles.size} file(s) into '$dbName'.")
                showNotification("Loaded ${sqlFiles.size} SQL file(s) into '$dbName'.", NotificationType.INFORMATION)
                refreshHealthInfo()
            }
        }.queue()
    }

    fun isRunning(): Boolean = state == DbState.RUNNING

    fun getDataDir(): File {
        val custom = MariaDB4jSettings.getInstance(project).state.customDataDir.trim()
        return if (custom.isNotEmpty()) File(custom)
        else File("${project.basePath}${File.separator}.idea${File.separator}mariadb4j${File.separator}data")
    }

    fun getBackupDir(): File =
        File("${project.basePath}${File.separator}.idea${File.separator}mariadb4j${File.separator}backups")

    fun getConnectionInfo(): ConnectionInfo {
        val settings = MariaDB4jSettings.getInstance(project).state
        return ConnectionInfo(
            port = settings.port,
            databaseName = settings.databaseName,
            jdbcUrl = "jdbc:mariadb://localhost:${settings.port}/${settings.databaseName}",
            user = "root",
            password = "",
            dataDir = getDataDir().absolutePath,
            version = VERSION
        )
    }

    fun getJdbcUrl(): String = getConnectionInfo().jdbcUrl

    /**
     * Drops and recreates the configured database. When [backupFirst] is
     * true, a SQL dump is written to .idea/mariadb4j/backups/ first and the
     * reset is aborted if the backup fails.
     */
    fun resetAndMock(backupFirst: Boolean) {
        val currentDb = db ?: run {
            showNotification("Database is not running.", NotificationType.WARNING)
            return
        }
        val dbName = MariaDB4jSettings.getInstance(project).state.databaseName

        object : Task.Backgroundable(project, "Resetting Database '$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    if (backupFirst) {
                        indicator.text = "Backing up '$dbName'..."
                        val backupFile = backupDatabase(currentDb, dbName)
                        appendLog("Backup written to ${backupFile.absolutePath}")
                    }
                    indicator.text = "Dropping and recreating '$dbName'..."
                    val sql = "DROP DATABASE IF EXISTS `$dbName`; CREATE DATABASE `$dbName`;"
                    ByteArrayInputStream(sql.toByteArray()).use { `is` ->
                        currentDb.source(`is`, null, null, null)
                    }
                    appendLog("Database '$dbName' has been reset.")
                    showNotification("Database '$dbName' has been reset.", NotificationType.INFORMATION)
                    refreshHealthInfo()
                } catch (e: Exception) {
                    appendLog("Reset of '$dbName' aborted/failed: ${e.message}")
                    LOG.error("Reset failed", e)
                    showNotification("Reset failed: ${e.message}", NotificationType.ERROR)
                }
            }
        }.queue()
    }

    private fun backupDatabase(currentDb: DB, dbName: String): File {
        val backupDir = getBackupDir()
        if (!backupDir.exists() && !backupDir.mkdirs()) {
            throw IllegalStateException("Cannot create backup directory ${backupDir.absolutePath}")
        }
        val stamp = LocalDateTime.now().format(BACKUP_FORMAT)
        val backupFile = File(backupDir, "$dbName-$stamp.sql")
        appendLog("Backing up '$dbName' to ${backupFile.absolutePath}...")
        val dumpProcess = currentDb.dumpSQL(backupFile, dbName, "root", null)
        dumpProcess.start()
        dumpProcess.waitForExit()
        if (!backupFile.exists() || backupFile.length() == 0L) {
            throw IllegalStateException("Backup file is missing or empty: ${backupFile.absolutePath}")
        }
        return backupFile
    }

    /** Export Backup button: dump to backups/ with a timestamped name. */
    fun exportBackup() {
        val currentDb = db ?: run {
            showNotification("Database is not running.", NotificationType.WARNING)
            return
        }
        val dbName = MariaDB4jSettings.getInstance(project).state.databaseName
        object : Task.Backgroundable(project, "Backing Up Database '$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    val backupFile = backupDatabase(currentDb, dbName)
                    appendLog("Backup written to ${backupFile.absolutePath} (${backupFile.length()} bytes)")
                    showNotification("Backup written to ${backupFile.name}", NotificationType.INFORMATION)
                } catch (e: Exception) {
                    appendLog("Backup of '$dbName' failed: ${e.message}")
                    LOG.error("Backup failed", e)
                    showNotification("Backup failed: ${e.message}", NotificationType.ERROR)
                }
            }
        }.queue()
    }

    /** Backup files, newest first. */
    fun listBackups(): List<File> {
        val dir = getBackupDir()
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.extension.equals("sql", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    /**
     * Restore = ensure database exists, then source the backup file into it.
     * Caller (UI) confirms first and decides [backupFirst].
     */
    fun restoreBackup(backupFile: File, backupFirst: Boolean) {
        val currentDb = db ?: run {
            showNotification("Database is not running.", NotificationType.WARNING)
            return
        }
        val dbName = MariaDB4jSettings.getInstance(project).state.databaseName
        object : Task.Backgroundable(project, "Restoring ${backupFile.name} into '$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    if (backupFirst) {
                        indicator.text = "Backing up current '$dbName' first..."
                        val safety = backupDatabase(currentDb, dbName)
                        appendLog("Pre-restore backup written to ${safety.absolutePath}")
                    }
                    indicator.text = "Ensuring database '$dbName' exists..."
                    ensureDatabaseExists(dbName)
                    indicator.text = "Restoring ${backupFile.name}..."
                    appendLog("Restoring ${backupFile.absolutePath} into '$dbName'...")
                    FileInputStream(backupFile).use { input ->
                        currentDb.source(input, null, null, dbName)
                    }
                    appendLog("Restore finished: ${backupFile.name} -> '$dbName'.")
                    showNotification("Restored ${backupFile.name} into '$dbName'.", NotificationType.INFORMATION)
                    refreshHealthInfo()
                } catch (e: Exception) {
                    appendLog("Restore of ${backupFile.name} failed: ${e.message}")
                    LOG.error("Restore failed", e)
                    showNotification("Restore failed: ${e.message}", NotificationType.ERROR)
                }
            }
        }.queue()
    }

    /** Opens a folder in the OS file manager; safe no-op with log on failure. */
    fun openFolder(dir: File) {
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
                appendLog("Opened folder ${dir.absolutePath}")
            } catch (e: Exception) {
                appendLog("Could not open folder ${dir.absolutePath}: ${e.message}")
                showNotification("Could not open folder: ${dir.absolutePath}", NotificationType.WARNING)
            }
        }
    }

    fun integrateWithDatabaseExplorer() {
        try {
            Class.forName("com.intellij.database.dataSource.LocalDataSourceManager")
            appendLog("Auto Connect: Database Tools detected, automatic data source creation is not implemented yet (see docs/Feature_Roadmap.md).")
            showNotification("Database Tools detected. Automatic integration is coming soon!", NotificationType.INFORMATION)
        } catch (e: ClassNotFoundException) {
            appendLog("Auto Connect: Database Tools not found, connect manually with the JDBC URL.")
            showNotification("Database Tools (Ultimate/Plugin) not found. Please connect manually.", NotificationType.WARNING)
        }
    }

    /**
     * Query Console backend: feeds [sql] to the mariadb client over stdin in
     * batch mode (tab-separated output, header row kept). Result text with a
     * footer (exit code + elapsed ms) goes to [onResult] on a background
     * thread. Dangerous-statement confirmation is the UI's job.
     */
    fun executeQuery(sql: String, onResult: (String) -> Unit) {
        val trimmed = sql.trim()
        if (trimmed.isEmpty()) {
            onResult("(empty query)")
            return
        }
        if (db == null) {
            onResult("Database is not running.")
            return
        }
        addQueryHistory(trimmed)
        val settings = MariaDB4jSettings.getInstance(project).state
        val port = settings.port
        val dbName = settings.databaseName

        object : Task.Backgroundable(project, "Executing Query") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val mariadbBin = findMariadbBinary()
                if (mariadbBin == null || !mariadbBin.exists()) {
                    onResult("Could not find 'mariadb' client.")
                    return
                }
                appendLog("Query: ${trimmed.lineSequence().first().take(120)}")
                val started = System.currentTimeMillis()
                try {
                    val process = ProcessBuilder(
                        mariadbBin.absolutePath,
                        "-h", "127.0.0.1",
                        "-P", port.toString(),
                        "-u", "root",
                        "-D", dbName,
                        "--batch"
                    ).redirectErrorStream(true).start()

                    // Feed SQL on a side thread so a large result set cannot
                    // deadlock against a full stdin pipe.
                    val writer = Thread {
                        try {
                            process.outputStream.use { out ->
                                out.write(trimmed.toByteArray(Charsets.UTF_8))
                                out.flush()
                            }
                        } catch (ignored: Exception) {
                        }
                    }
                    writer.isDaemon = true
                    writer.start()

                    val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
                    val exit = process.waitFor()
                    writer.join(2000)
                    val elapsed = System.currentTimeMillis() - started
                    appendLog("Query finished: exit $exit, $elapsed ms")
                    val body = output.trimEnd().ifEmpty { "(no output)" }
                    onResult("$body\n\n[exit $exit · $elapsed ms]")
                } catch (e: Exception) {
                    val elapsed = System.currentTimeMillis() - started
                    appendLog("Query failed: ${e.message}")
                    onResult("Query failed: ${e.message}\n\n[$elapsed ms]")
                }
            }
        }.queue()
    }

    /**
     * Tables tab backend: table name + approximate rows/size from
     * information_schema (InnoDB estimates, not exact counts).
     */
    fun listTables(onResult: (List<TableInfo>, String?) -> Unit) {
        if (db == null) {
            onResult(emptyList(), "Database is not running.")
            return
        }
        val settings = MariaDB4jSettings.getInstance(project).state
        object : Task.Backgroundable(project, "Listing Tables") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    val mariadbBin = findMariadbBinary()
                        ?: throw IllegalStateException("Could not find 'mariadb' client.")
                    val rows = queryRows(
                        mariadbBin, settings.port,
                        "SELECT table_name, IFNULL(table_rows, -1), " +
                            "IFNULL(data_length, 0) + IFNULL(index_length, 0) " +
                            "FROM information_schema.tables " +
                            "WHERE table_schema = '${settings.databaseName}' ORDER BY table_name;"
                    )
                    val tables = rows.mapNotNull { cols ->
                        if (cols.isEmpty()) null
                        else TableInfo(
                            name = cols[0],
                            rowsApprox = cols.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0 },
                            sizeBytes = cols.getOrNull(2)?.toLongOrNull()
                        )
                    }
                    tableCount = tables.size
                    appendLog("Tables refresh: ${tables.size} table(s) in '${settings.databaseName}'.")
                    onResult(tables, null)
                } catch (e: Exception) {
                    appendLog("Tables refresh failed: ${e.message}")
                    onResult(emptyList(), "Failed to list tables: ${e.message}")
                }
            }
        }.queue()
    }

    /**
     * Collects table list and key-table row counts (key tables come from
     * settings). The full result goes to [onResult] on a background thread,
     * is written to the log, and summarized in a short notification.
     */
    fun verifyDatabase(onResult: (String) -> Unit) {
        if (db == null) {
            val message = "Database is not running."
            appendLog("Verify: $message")
            showNotification(message, NotificationType.WARNING)
            onResult(message)
            return
        }

        object : Task.Backgroundable(project, "Verifying Database Content") {
            override fun run(indicator: ProgressIndicator) {
                try {
                    indicator.isIndeterminate = true
                    val settings = MariaDB4jSettings.getInstance(project).state
                    val port = settings.port
                    val dbName = settings.databaseName

                    val mariadbBin = findMariadbBinary()
                    if (mariadbBin == null || !mariadbBin.exists()) {
                        val message = "Could not find 'mariadb' client for verification."
                        appendLog("Verify: $message")
                        showNotification(message, NotificationType.ERROR)
                        onResult(message)
                        return
                    }

                    val tables = queryColumn(
                        mariadbBin, port,
                        "SELECT table_name FROM information_schema.tables WHERE table_schema = '$dbName' ORDER BY table_name;"
                    )
                    tableCount = tables.size

                    val result = StringBuilder()
                    if (tables.isEmpty()) {
                        result.append("Database '$dbName' is empty (no tables found).")
                    } else {
                        result.append("Database '$dbName' contains ${tables.size} tables.\n")

                        val keyTables = settings.keyTables.split(',')
                            .map { it.trim() }.filter { it.isNotEmpty() }
                        val presentKeyTables = keyTables.filter { tables.contains(it) }
                        if (presentKeyTables.isNotEmpty()) {
                            result.append("\nKey Table Status:\n")
                            for (kt in presentKeyTables) {
                                val count = try {
                                    queryColumn(mariadbBin, port, "SELECT COUNT(*) FROM `$dbName`.`$kt`;")
                                        .firstOrNull() ?: "?"
                                } catch (ignored: Exception) {
                                    "?"
                                }
                                result.append("• ").append(kt).append(": ").append(count).append(" rows\n")
                            }
                        }

                        result.append("\nTables:\n")
                        for (table in tables) {
                            result.append("• ").append(table).append("\n")
                        }
                    }

                    val text = result.toString().trimEnd()
                    appendLog("Verify result:\n$text")
                    showNotification(
                        if (tables.isEmpty()) "Database '$dbName' is empty (no tables found)."
                        else "Database '$dbName' contains ${tables.size} tables. See the MariaDB4j tool window for details.",
                        NotificationType.INFORMATION
                    )
                    onResult(text)
                } catch (e: Exception) {
                    val message = "Verification failed: ${e.message}"
                    appendLog(message)
                    LOG.error("Verification failed", e)
                    showNotification(message, NotificationType.ERROR)
                    onResult(message)
                }
            }
        }.queue()
    }

    /** Runs one query through the mariadb client, returns tab-separated rows. */
    private fun queryRows(mariadbBin: File, port: Int, sql: String): List<List<String>> {
        val process = ProcessBuilder(
            mariadbBin.absolutePath,
            "-h", "127.0.0.1",
            "-P", port.toString(),
            "-u", "root",
            "--batch",
            "--skip-column-names",
            "-e", sql
        ).start()
        val rows = mutableListOf<List<String>>()
        BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                rows.add(line!!.split('\t'))
            }
        }
        process.waitFor()
        return rows
    }

    /** Runs one query through the mariadb client, returns the first column. */
    private fun queryColumn(mariadbBin: File, port: Int, sql: String): List<String> =
        queryRows(mariadbBin, port, sql).mapNotNull { it.firstOrNull()?.trim() }

    private fun findMariadbBinary(): File? {
        val platformKey = PlatformDetector.getPlatformKey()
        val userHome = File(System.getProperty("user.home"))
        val binRootDir = File(userHome, ".mariadb4j/bin/$VERSION/$platformKey")

        // Search recursively for the 'mariadb' or 'mysql' binary
        return if (platformKey.contains("win")) {
            searchFile(binRootDir, "mariadb.exe") ?: searchFile(binRootDir, "mysql.exe")
        } else {
            searchFile(binRootDir, "mariadb") ?: searchFile(binRootDir, "mysql")
        }
    }

    private fun searchFile(dir: File?, fileName: String): File? {
        if (dir == null || !dir.exists() || !dir.isDirectory) return null
        val target = File(dir, fileName)
        if (target.exists()) return target

        val binDir = File(dir, "bin")
        if (binDir.exists()) {
            val t = File(binDir, fileName)
            if (t.exists()) return t
        }

        val files = dir.listFiles()
        if (files != null) {
            for (f in files) {
                if (f.isDirectory) {
                    val found = searchFile(f, fileName)
                    if (found != null) return found
                }
            }
        }
        return null
    }

    companion object {
        const val VERSION = "11.4.5"
        private const val MAX_LOG_LINES = 500
        private const val MAX_QUERY_HISTORY = 20
        private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
        private val BACKUP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
