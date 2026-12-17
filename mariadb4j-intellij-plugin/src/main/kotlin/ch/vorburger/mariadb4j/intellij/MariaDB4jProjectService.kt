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
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStreamReader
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

    private val stateListeners = CopyOnWriteArrayList<(DbState) -> Unit>()
    private val logListeners = CopyOnWriteArrayList<(String) -> Unit>()

    private val logBuffer = ArrayDeque<String>()

    fun addStateListener(listener: (DbState) -> Unit) = stateListeners.add(listener)
    fun removeStateListener(listener: (DbState) -> Unit) = stateListeners.remove(listener)
    fun addLogListener(listener: (String) -> Unit) = logListeners.add(listener)
    fun removeLogListener(listener: (String) -> Unit) = logListeners.remove(listener)

    fun getLogSnapshot(): List<String> = synchronized(logBuffer) { logBuffer.toList() }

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
            val port = settings.port

            val config = DBConfigurationBuilder.newBuilder()
            config.setPort(port)
            config.setUnpackingFromClasspath(false)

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

            appendLog("Starting MariaDB $VERSION on port $port, data dir ${dataDir.absolutePath}")
            db = DB.newEmbeddedDB(config.build())
            db?.start()

            setState(DbState.RUNNING)
            showNotification("MariaDB4j started at port $port", NotificationType.INFORMATION)
        } catch (e: Exception) {
            db = null
            MariaDBOutputStreamLogDispatcher.lineListener = null
            appendLog("Failed to start MariaDB4j: ${e.message}")
            LOG.error("Failed to start MariaDB4j", e)
            setState(DbState.ERROR, e.message ?: e.javaClass.simpleName)
            showNotification("Failed to start MariaDB4j: ${e.message}", NotificationType.ERROR)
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

    fun loadSql() {
        val currentDb = db ?: run {
            showNotification("Database is not running.", NotificationType.WARNING)
            return
        }

        val descriptor = FileChooserDescriptor(true, false, false, false, false, false)
            .withFileFilter { vf -> "sql".equals(vf.extension, ignoreCase = true) }
        descriptor.title = "Select SQL Script"

        val virtualFile = FileChooser.chooseFile(descriptor, project, null)
        if (virtualFile != null) {
            val settings = MariaDB4jSettings.getInstance(project).state
            val dbName = settings.databaseName

            object : Task.Backgroundable(project, "Executing SQL Script: ${virtualFile.name}") {
                override fun run(indicator: ProgressIndicator) {
                    try {
                        indicator.isIndeterminate = true

                        // Fix for Windows: Ensure database exists before sourcing,
                        // as the mysql client fails if the DB passed via -D is unknown.
                        indicator.text = "Ensuring database '$dbName' exists..."
                        ensureDatabaseExists(dbName)

                        indicator.text = "Opening SQL file..."
                        appendLog("Loading SQL script ${virtualFile.path} into '$dbName'...")

                        virtualFile.inputStream.use { `is` ->
                            indicator.text = "Executing SQL statements (this may take a while for large files)..."
                            currentDb.source(`is`, null, null, dbName)
                        }

                        appendLog("SQL script executed: ${virtualFile.name}")
                        showNotification("Successfully executed SQL script: ${virtualFile.name}", NotificationType.INFORMATION)
                    } catch (e: Exception) {
                        appendLog("Failed to execute SQL ${virtualFile.name}: ${e.message}")
                        LOG.error("Failed to execute SQL script: ${virtualFile.path}", e)
                        showNotification("Failed to execute SQL: ${e.message}", NotificationType.ERROR)
                    }
                }
            }.queue()
        }
    }

    fun isRunning(): Boolean = state == DbState.RUNNING

    fun getDataDir(): File =
        File("${project.basePath}${File.separator}.idea${File.separator}mariadb4j${File.separator}data")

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
                } catch (e: Exception) {
                    appendLog("Reset of '$dbName' aborted/failed: ${e.message}")
                    LOG.error("Reset failed", e)
                    showNotification("Reset failed: ${e.message}", NotificationType.ERROR)
                }
            }
        }.queue()
    }

    private fun backupDatabase(currentDb: DB, dbName: String): File {
        val backupDir = File(
            "${project.basePath}${File.separator}.idea${File.separator}mariadb4j${File.separator}backups"
        )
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

    fun integrateWithDatabaseExplorer() {
        try {
            Class.forName("com.intellij.database.dataSource.LocalDataSourceManager")
            appendLog("Auto Connect: Database Tools detected, automatic data source creation is not implemented yet.")
            showNotification("Database Tools detected. Automatic integration is coming soon!", NotificationType.INFORMATION)
        } catch (e: ClassNotFoundException) {
            appendLog("Auto Connect: Database Tools not found, connect manually with the JDBC URL.")
            showNotification("Database Tools (Ultimate/Plugin) not found. Please connect manually.", NotificationType.WARNING)
        }
    }

    /**
     * Collects table list and key-table row counts. The full, untruncated
     * result is delivered to [onResult] (on a background thread), written to
     * the log, and summarized in a short notification.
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

                    val result = StringBuilder()
                    if (tables.isEmpty()) {
                        result.append("Database '$dbName' is empty (no tables found).")
                    } else {
                        result.append("Database '$dbName' contains ${tables.size} tables.\n")

                        val keyTables = arrayOf("accounts", "characters", "etcitem", "droplist")
                        val presentKeyTables = keyTables.filter { tables.contains(it) }
                        if (presentKeyTables.isNotEmpty()) {
                            result.append("\nKey Table Status:\n")
                            for (kt in presentKeyTables) {
                                val count = try {
                                    queryColumn(mariadbBin, port, "SELECT COUNT(*) FROM $dbName.$kt;")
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

    /** Runs one query through the mariadb client, returns the first column. */
    private fun queryColumn(mariadbBin: File, port: Int, sql: String): List<String> {
        val process = ProcessBuilder(
            mariadbBin.absolutePath,
            "-h", "127.0.0.1",
            "-P", port.toString(),
            "-e", sql
        ).start()
        val rows = mutableListOf<String>()
        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            var first = true
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                if (first) {
                    first = false
                    continue
                }
                rows.add(line!!.trim())
            }
        }
        process.waitFor()
        return rows
    }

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
        private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
        private val BACKUP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
