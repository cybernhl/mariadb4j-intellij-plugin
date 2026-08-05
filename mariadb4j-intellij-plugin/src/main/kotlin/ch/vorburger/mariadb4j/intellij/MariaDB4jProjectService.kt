package ch.vorburger.mariadb4j.intellij

import ch.vorburger.mariadb4j.DB
import ch.vorburger.mariadb4j.DBConfigurationBuilder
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
import java.nio.charset.Charset

@Service(Service.Level.PROJECT)
class MariaDB4jProjectService(private val project: Project) : Disposable {
    private val LOG = Logger.getInstance(MariaDB4jProjectService::class.java)
    private var db: DB? = null
    private val runningPort = 3306

    override fun dispose() {
        val settings = MariaDB4jSettings.getInstance(project)
        if (settings.state.autoStop) {
            stopDB()
        }
    }

    fun startDB() {
        BinaryDownloader.checkAndDownload(project) {
            try {
                if (db != null) {
                    showNotification("MariaDB4j is already running.", NotificationType.INFORMATION)
                    return@checkAndDownload
                }

                val platformKey = PlatformDetector.getPlatformKey()
                val userHome = File(System.getProperty("user.home"))
                val version = "11.4.5"
                val binDir = File(userHome, ".mariadb4j/bin/$version/$platformKey")

                val osFolder = if (platformKey.contains("mac")) "osx" else if (platformKey.contains("win")) "winx64" else "linux"
                var actualBaseDir = File(binDir, "ch/vorburger/mariadb4j/mariadb-$version/$osFolder")

                if (!actualBaseDir.exists()) {
                    LOG.info("Precise path not found, searching for base dir in: ${binDir.absolutePath}")
                    actualBaseDir = findBaseDir(binDir) ?: binDir
                }

                val libDir = File(actualBaseDir, "libs")
                if (!libDir.exists() && !libDir.mkdirs()) {
                    LOG.warn("Failed to create libs directory: ${libDir.absolutePath}")
                }

                val missingDeps = DependencyChecker.checkMissingDependencies(libDir)
                if (missingDeps.isNotEmpty()) {
                    LOG.warn("Startup attempt with missing dependencies: ${missingDeps.joinToString(", ")}")
                    showNotification("Missing OS dependencies: ${missingDeps.joinToString(", ")}. Database might fail to start. Check IDE log for details.", NotificationType.WARNING)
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

                val dataDirPath = "${project.basePath}${File.separator}.idea${File.separator}mariadb4j${File.separator}data"
                config.setDataDir(File(dataDirPath))

                db = DB.newEmbeddedDB(config.build())
                db?.start()

                showNotification("MariaDB4j started at port $port", NotificationType.INFORMATION)
                LOG.info("MariaDB4j started at port $port. Data dir: $dataDirPath")
            } catch (e: Exception) {
                showNotification("Failed to start MariaDB4j: ${e.message}", NotificationType.ERROR)
                LOG.error("Failed to start MariaDB4j", e)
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
        try {
            db?.let {
                it.stop()
                db = null
                showNotification("MariaDB4j stopped.", NotificationType.INFORMATION)
                LOG.info("MariaDB4j stopped.")
            }
        } catch (e: Exception) {
            showNotification("Failed to stop MariaDB4j: ${e.message}", NotificationType.ERROR)
            LOG.error("Failed to stop MariaDB4j", e)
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
            LOG.info("Ensured database exists: $dbName")
        } catch (e: Exception) {
            LOG.warn("Failed to ensure database exists: $dbName. This might be okay if it already exists.", e)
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

                        virtualFile.inputStream.use { `is` ->
                            indicator.text = "Executing SQL statements (this may take a while for large files)..."
                            currentDb.source(`is`, null, null, dbName)
                        }

                        showNotification("Successfully executed SQL script: ${virtualFile.name}", NotificationType.INFORMATION)
                        LOG.info("Executed SQL script: ${virtualFile.path}")
                    } catch (e: Exception) {
                        showNotification("Failed to execute SQL: ${e.message}", NotificationType.ERROR)
                        LOG.error("Failed to execute SQL script: ${virtualFile.path}", e)
                    }
                }
            }.queue()
        }
    }

    fun isRunning(): Boolean = db != null

    fun resetAndMock() {
        val currentDb = db ?: return
        try {
            val settings = MariaDB4jSettings.getInstance(project).state
            val dbName = settings.databaseName

            val sql = "DROP DATABASE IF EXISTS `$dbName`; CREATE DATABASE `$dbName`;"
            ByteArrayInputStream(sql.toByteArray()).use { `is` ->
                currentDb.source(`is`, null, null, null)
            }
            showNotification("Database '$dbName' has been reset.", NotificationType.INFORMATION)
        } catch (e: Exception) {
            showNotification("Reset failed: ${e.message}", NotificationType.ERROR)
            LOG.error("Reset failed", e)
        }
    }

    fun integrateWithDatabaseExplorer() {
        try {
            Class.forName("com.intellij.database.dataSource.LocalDataSourceManager")
            showNotification("Database Tools detected. Automatic integration is coming soon!", NotificationType.INFORMATION)
        } catch (e: ClassNotFoundException) {
            showNotification("Database Tools (Ultimate/Plugin) not found. Please connect manually.", NotificationType.WARNING)
        }
    }

    fun getJdbcUrl(): String {
        val settings = MariaDB4jSettings.getInstance(project).state
        return "jdbc:mariadb://localhost:${settings.port}/${settings.databaseName}"
    }

    fun verifyDatabase() {
        val currentDb = db ?: run {
            showNotification("Database is not running.", NotificationType.WARNING)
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
                        showNotification("Could not find 'mariadb' client for verification.", NotificationType.ERROR)
                        return
                    }

                    val pb = ProcessBuilder(
                        mariadbBin.absolutePath,
                        "-h", "127.0.0.1",
                        "-P", port.toString(),
                        "-e", "SELECT table_name FROM information_schema.tables WHERE table_schema = '$dbName';"
                    )

                    val process = pb.start()
                    val reader = BufferedReader(InputStreamReader(process.inputStream))
                    val tables = mutableListOf<String>()
                    var line: String?
                    var first = true
                    while (reader.readLine().also { line = it } != null) {
                        if (first) {
                            first = false; continue
                        }
                        tables.add(line!!.trim())
                    }
                    process.waitFor()

                    if (tables.isEmpty()) {
                        showNotification("Database '$dbName' is empty (no tables found).", NotificationType.INFORMATION)
                    } else {
                        val extraInfo = StringBuilder()
                        val keyTables = arrayOf("accounts", "characters", "etcitem", "droplist")
                        for (kt in keyTables) {
                            if (tables.contains(kt)) {
                                try {
                                    val pRow = ProcessBuilder(mariadbBin.absolutePath, "-h", "127.0.0.1", "-P", port.toString(), "-e", "SELECT COUNT(*) FROM $dbName.$kt;").start()
                                    val rRow = BufferedReader(InputStreamReader(pRow.inputStream))
                                    rRow.readLine() // skip header
                                    val count = rRow.readLine()
                                    if (count != null) {
                                        extraInfo.append("\n• ").append(kt).append(": ").append(count.trim()).append(" rows")
                                    }
                                } catch (ignored: Exception) {
                                }
                            }
                        }

                        var tableList = tables.joinToString(", ")
                        if (tableList.length > 300) {
                            tableList = tableList.substring(0, 300) + "..."
                        }

                        val message = "Database '$dbName' contains ${tables.size} tables." +
                                (if (extraInfo.isNotEmpty()) "\n\nKey Table Status:$extraInfo" else "") +
                                "\n\nTables: $tableList"

                        showNotification(message, NotificationType.INFORMATION)
                        LOG.info("DB Verification: Found ${tables.size} tables. Key status: ${extraInfo.toString().replace("\n", " ")}")
                    }
                } catch (e: Exception) {
                    showNotification("Verification failed: ${e.message}", NotificationType.ERROR)
                    LOG.error("Verification failed", e)
                }
            }
        }.queue()
    }

    private fun findMariadbBinary(): File? {
        val platformKey = PlatformDetector.getPlatformKey()
        val userHome = File(System.getProperty("user.home"))
        val version = "11.4.5"
        val binRootDir = File(userHome, ".mariadb4j/bin/$version/$platformKey")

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
}
