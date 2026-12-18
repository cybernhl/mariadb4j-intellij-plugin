package ch.vorburger.mariadb4j.core

import ch.vorburger.mariadb4j.DB
import ch.vorburger.mariadb4j.DBConfigurationBuilder
import ch.vorburger.mariadb4j.intellij.ConnectionInfo
import ch.vorburger.mariadb4j.intellij.DbState
import ch.vorburger.mariadb4j.intellij.DependencyChecker
import ch.vorburger.mariadb4j.intellij.InstanceProfile
import ch.vorburger.mariadb4j.intellij.PlatformDetector
import ch.vorburger.mariadb4j.intellij.TableInfo
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

enum class NotifyLevel { INFO, WARNING, ERROR }

data class QueryResult(val output: String, val exitCode: Int, val elapsedMs: Long)

data class VerifyResult(
    val text: String,
    val tables: List<String>,
    val keyTableCounts: Map<String, Long?>,
    val missingKeyTables: List<String>
)

/**
 * Headless multi-instance engine extracted from the IntelliJ plugin's
 * project service (batch 4). Every [InstanceProfile] gets its own runtime:
 * mariadbd process, state machine, log buffer, query history, health info.
 *
 * The engine knows nothing about IntelliJ: profiles, limits and paths are
 * supplied by the host (plugin settings / CLI options) through provider
 * lambdas, and state/log/notification events go out through [Listener].
 * The plugin adapts those to notifications and the tool window; the CLI
 * prints them. Blocking variants of the operations exist for the CLI and
 * for the plugin's background Tasks.
 */
class InstanceEngine(
    private val profilesProvider: () -> List<InstanceProfile>,
    private val selectedProfileIdProvider: () -> String,
    private val maxRunningProvider: () -> Int = { 3 },
    private val keyTablesProvider: () -> List<String> = {
        listOf("accounts", "characters", "etcitem", "droplist")
    },
    private val dataDirResolver: (InstanceProfile) -> File,
    private val backupDirResolver: (InstanceProfile) -> File,
    private val binaryEnsurer: (onComplete: () -> Unit, onError: (Exception) -> Unit) -> Unit =
        { onComplete, onError -> BinaryDownloaderCore.ensureBinaries(null, onComplete, onError) },
    private val listener: Listener = object : Listener {}
) {
    interface Listener {
        fun onStateChanged(profileId: String, state: DbState) {}
        fun onLog(profileId: String, line: String) {}
        fun onNotify(profile: InstanceProfile, message: String, level: NotifyLevel) {}
        /** Profile fields changed by the engine (e.g. port fallback); host persists/notifies. */
        fun onProfileChanged(profile: InstanceProfile) {}
    }

    private class InstanceRuntime(val profileId: String) {
        @Volatile var db: DB? = null
        @Volatile var state: DbState = DbState.STOPPED
        @Volatile var lastError: String? = null
        @Volatile var startedAtMillis: Long = 0L
        @Volatile var lastActivityAtMillis: Long = 0L
        @Volatile var serverVersion: String? = null
        @Volatile var tableCount: Int? = null
        @Volatile var activePort: Int? = null
        val logBuffer = ArrayDeque<String>()
        val queryHistory = ArrayDeque<String>()
        val isActive: Boolean
            get() = state == DbState.DOWNLOADING || state == DbState.STARTING ||
                state == DbState.RUNNING || state == DbState.STOPPING
    }

    private val runtimes = ConcurrentHashMap<String, InstanceRuntime>()
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "MariaDB4j engine").apply { isDaemon = true }
    }
    private val idleScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "MariaDB4j idle auto-stop").apply { isDaemon = true }
        }

    init {
        idleScheduler.scheduleAtFixedRate(
            { checkIdleInstances() }, IDLE_CHECK_SECONDS, IDLE_CHECK_SECONDS, TimeUnit.SECONDS
        )
    }

    // ------------------------------------------------------------------
    // Profiles / views
    // ------------------------------------------------------------------

    fun profiles(): List<InstanceProfile> = profilesProvider()
    fun profileById(profileId: String): InstanceProfile? = profiles().firstOrNull { it.id == profileId }
    fun selectedProfile(): InstanceProfile =
        profiles().firstOrNull { it.id == selectedProfileIdProvider() } ?: profiles().first()
    fun selectedProfileId(): String = selectedProfile().id

    private fun runtime(profileId: String): InstanceRuntime =
        runtimes.computeIfAbsent(profileId) { InstanceRuntime(it) }

    fun removeRuntime(profileId: String) {
        runtimes.remove(profileId)
    }

    val state: DbState get() = stateOf(selectedProfileId())
    fun stateOf(profileId: String): DbState = runtime(profileId).state
    fun lastErrorOf(profileId: String): String? = runtime(profileId).lastError
    fun serverVersionOf(profileId: String): String? = runtime(profileId).serverVersion
    fun tableCountOf(profileId: String): Int? = runtime(profileId).tableCount
    fun activePortOf(profileId: String): Int? = runtime(profileId).activePort
    fun isRunning(profileId: String = selectedProfileId()): Boolean =
        runtime(profileId).state == DbState.RUNNING
    fun activeInstanceCount(): Int = runtimes.values.count { it.isActive }

    fun uptimeMillis(profileId: String = selectedProfileId()): Long {
        val rt = runtime(profileId)
        return if (rt.state == DbState.RUNNING && rt.startedAtMillis > 0) {
            System.currentTimeMillis() - rt.startedAtMillis
        } else 0L
    }

    fun getLogSnapshot(profileId: String = selectedProfileId()): List<String> {
        val rt = runtime(profileId)
        return synchronized(rt.logBuffer) { rt.logBuffer.toList() }
    }

    fun getQueryHistory(profileId: String = selectedProfileId()): List<String> {
        val rt = runtime(profileId)
        return synchronized(rt.queryHistory) { rt.queryHistory.toList() }
    }

    private fun addQueryHistory(rt: InstanceRuntime, sql: String) {
        synchronized(rt.queryHistory) {
            rt.queryHistory.remove(sql)
            rt.queryHistory.addFirst(sql)
            while (rt.queryHistory.size > MAX_QUERY_HISTORY) rt.queryHistory.removeLast()
        }
    }

    fun appendLog(message: String) = appendLog(selectedProfileId(), message)

    fun appendLog(profileId: String, message: String) {
        val rt = runtime(profileId)
        val line = "[${LocalDateTime.now().format(TIME_FORMAT)}] $message"
        synchronized(rt.logBuffer) {
            rt.logBuffer.addLast(line)
            while (rt.logBuffer.size > MAX_LOG_LINES) rt.logBuffer.removeFirst()
        }
        try {
            listener.onLog(profileId, line)
        } catch (ignored: Exception) {
        }
    }

    private fun touch(rt: InstanceRuntime) {
        rt.lastActivityAtMillis = System.currentTimeMillis()
    }

    private fun notify(profile: InstanceProfile, message: String, level: NotifyLevel) {
        try {
            listener.onNotify(profile, message, level)
        } catch (ignored: Exception) {
        }
    }

    private fun setState(rt: InstanceRuntime, newState: DbState, error: String? = null) {
        rt.state = newState
        rt.lastError = if (newState == DbState.ERROR) error else null
        if (newState == DbState.RUNNING) {
            rt.startedAtMillis = System.currentTimeMillis()
            touch(rt)
        } else if (newState == DbState.STOPPED || newState == DbState.ERROR) {
            rt.startedAtMillis = 0L
            rt.activePort = null
            if (newState == DbState.STOPPED) {
                rt.serverVersion = null
                rt.tableCount = null
            }
        }
        appendLog(rt.profileId, "State: $newState" + if (error != null) " ($error)" else "")
        try {
            listener.onStateChanged(rt.profileId, newState)
        } catch (ignored: Exception) {
        }
    }

    fun close(stopActiveInstances: Boolean) {
        idleScheduler.shutdownNow()
        if (stopActiveInstances) {
            for (profile in profiles()) {
                if (runtime(profile.id).isActive) stopDB(profile.id)
            }
        } else {
            for (rt in runtimes.values) rt.db?.outputLineListener = null
        }
    }

    private fun checkIdleInstances() {
        try {
            val now = System.currentTimeMillis()
            for (profile in profiles()) {
                if (profile.idleStopMinutes <= 0) continue
                val rt = runtime(profile.id)
                if (rt.state != DbState.RUNNING) continue
                val idleMillis = now - rt.lastActivityAtMillis
                if (rt.lastActivityAtMillis > 0 && idleMillis >= profile.idleStopMinutes * 60_000L) {
                    appendLog(
                        profile.id,
                        "Idle for ${profile.idleStopMinutes} minute(s) (no plugin/CLI activity); auto-stopping. " +
                            "Note: external app connections are not tracked."
                    )
                    notify(
                        profile,
                        "Instance '${profile.name}' auto-stopped after ${profile.idleStopMinutes} idle minute(s).",
                        NotifyLevel.INFO
                    )
                    stopDB(profile.id)
                }
            }
        } catch (e: Exception) {
            // Idle check must never kill the scheduler thread.
        }
    }

    // ------------------------------------------------------------------
    // Profile validation helpers (host owns CRUD/persistence)
    // ------------------------------------------------------------------

    fun validateProfile(candidate: InstanceProfile, excludeId: String?): String? {
        val name = candidate.name.trim()
        if (name.isEmpty()) return "Name must not be empty."
        val others = profiles().filter { it.id != excludeId }
        if (others.any { it.name.equals(name, ignoreCase = true) }) {
            return "Another instance is already named '$name'."
        }
        if (candidate.port !in 1..65535) return "Port must be between 1 and 65535."
        others.firstOrNull { it.port == candidate.port }?.let {
            return "Port ${candidate.port} is already used by instance '${it.name}'."
        }
        if (!candidate.databaseName.trim().matches(Regex("[A-Za-z0-9_$-]+"))) {
            return "Database name may only contain letters, digits, '_', '-' and '$'."
        }
        if (candidate.memoryLimitMb !in 16..8192) return "Memory limit must be between 16 and 8192 MB."
        if (candidate.maxConnections !in 10..1000) return "Max connections must be between 10 and 1000."
        if (candidate.idleStopMinutes !in 0..1440) return "Idle auto-stop must be between 0 (off) and 1440 minutes."
        if (candidate.preset !in InstanceProfile.PRESETS) return "Unknown preset '${candidate.preset}'."
        val candidateDir = getDataDir(candidate).absolutePath
        others.firstOrNull { getDataDir(it).absolutePath == candidateDir }?.let {
            return "Data directory $candidateDir is already used by instance '${it.name}'."
        }
        return null
    }

    fun uniqueName(base: String): String {
        val existing = profiles().map { it.name.lowercase() }.toSet()
        if (base.lowercase() !in existing) return base
        var n = 2
        while ("$base $n".lowercase() in existing) n++
        return "$base $n"
    }

    fun nextInstanceName(): String {
        var n = profiles().size + 1
        val existing = profiles().map { it.name.lowercase() }.toSet()
        while ("instance $n" in existing) n++
        return "Instance $n"
    }

    fun nextFreeProfilePort(excludeId: String?): Int {
        val claimed = profiles().filter { it.id != excludeId }.map { it.port }.toSet()
        for (port in 3306..(3306 + 200)) {
            if (port !in claimed && isPortFree(port)) return port
        }
        return ServerSocket(0).use { it.localPort }
    }

    fun isPortFree(port: Int): Boolean = try {
        ServerSocket().use { socket ->
            // SO_REUSEADDR: a just-stopped mariadbd leaves the port in
            // TIME_WAIT; without this the probe false-positives as "in use"
            // and every restart switches ports (caught by CI cli-smoke).
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
            true
        }
    } catch (e: Exception) {
        false
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    /** Returns true when the start was accepted (async), false when refused/ignored. */
    fun startDB(profileId: String = selectedProfileId()): Boolean {
        val profile = profileById(profileId) ?: return false
        val rt = runtime(profileId)
        if (rt.isActive) {
            appendLog(profileId, "Start ignored: instance '${profile.name}' is ${rt.state}.")
            return rt.state == DbState.RUNNING
        }
        val maxRunning = maxRunningProvider().coerceAtLeast(1)
        if (activeInstanceCount() >= maxRunning) {
            val message = "Cannot start '${profile.name}': $maxRunning instance(s) already active " +
                "(maxRunningInstances=$maxRunning). Stop another instance or raise the limit."
            appendLog(profileId, message)
            notify(profile, message, NotifyLevel.WARNING)
            return false
        }
        val dataDir = getDataDir(profile).absolutePath
        val conflict = profiles().firstOrNull {
            it.id != profileId && runtime(it.id).isActive && getDataDir(it).absolutePath == dataDir
        }
        if (conflict != null) {
            val message = "Cannot start '${profile.name}': data directory $dataDir is already in use by '${conflict.name}'."
            appendLog(profileId, message)
            notify(profile, message, NotifyLevel.ERROR)
            return false
        }
        setState(rt, DbState.DOWNLOADING)
        appendLog(profileId, "Checking MariaDB $VERSION binaries...")
        // Binary ensurer may invoke onComplete synchronously when binaries
        // already exist; never start the DB on the caller's thread.
        executor.execute {
            binaryEnsurer(
                { executor.execute { doStart(profileId) } },
                { e ->
                    appendLog(profileId, "Binary download failed: ${e.message}")
                    setState(rt, DbState.ERROR, "Download failed: ${e.message}")
                    notify(profile, "Failed to download MariaDB binaries: ${e.message}", NotifyLevel.ERROR)
                }
            )
        }
        return true
    }

    /** Blocking start for CLI/headless use. Throws on failure/timeout. */
    fun startBlocking(profileId: String = selectedProfileId(), timeoutMs: Long = 15 * 60_000L) {
        if (isRunning(profileId)) return
        if (!startDB(profileId)) {
            throw IllegalStateException(
                "Start refused for '${profileById(profileId)?.name ?: profileId}' (state ${stateOf(profileId)})"
            )
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (stateOf(profileId)) {
                DbState.RUNNING -> return
                DbState.ERROR -> throw IllegalStateException(
                    "Instance failed to start: ${lastErrorOf(profileId) ?: "unknown error"}"
                )
                else -> Thread.sleep(200)
            }
        }
        throw IllegalStateException("Timed out waiting for instance to start (state ${stateOf(profileId)})")
    }

    fun startAll() {
        for (profile in profiles()) {
            if (!runtime(profile.id).isActive) startDB(profile.id)
        }
    }

    fun stopAll() {
        for (profile in profiles()) {
            if (runtime(profile.id).isActive) stopDB(profile.id)
        }
    }

    fun startAutoStartProfiles() {
        val maxRunning = maxRunningProvider().coerceAtLeast(1)
        for (profile in profiles().filter { it.autoStart }) {
            if (activeInstanceCount() >= maxRunning) {
                appendLog(
                    profile.id,
                    "Auto-start skipped for '${profile.name}': maxRunningInstances=$maxRunning already reached."
                )
            } else {
                appendLog(profile.id, "Auto-starting '${profile.name}'...")
                startDB(profile.id)
            }
        }
    }

    fun restartDB(profileId: String = selectedProfileId()) {
        val profile = profileById(profileId) ?: return
        val rt = runtime(profileId)
        when (rt.state) {
            DbState.DOWNLOADING, DbState.STARTING, DbState.STOPPING -> {
                appendLog(profileId, "Restart ignored: instance '${profile.name}' is ${rt.state}.")
            }
            DbState.STOPPED, DbState.ERROR -> {
                appendLog(profileId, "Restart requested while ${rt.state}; starting.")
                startDB(profileId)
            }
            DbState.RUNNING -> {
                appendLog(profileId, "Restarting '${profile.name}'...")
                stopDB(profileId) { startDB(profileId) }
            }
        }
    }

    private fun resolvePort(profile: InstanceProfile): Int {
        val claimed = profiles().filter { it.id != profile.id }.map { it.port }.toSet()
        val wanted = profile.port
        if (wanted !in claimed && isPortFree(wanted)) return wanted
        var candidate = -1
        for (p in (wanted + 1)..(wanted + 200)) {
            if (p > 65535) break
            if (p !in claimed && isPortFree(p)) {
                candidate = p
                break
            }
        }
        if (candidate < 0) {
            do {
                candidate = ServerSocket(0).use { it.localPort }
            } while (candidate in claimed)
        }
        profile.port = candidate
        appendLog(profile.id, "Port $wanted is already in use; '${profile.name}' switched to free port $candidate (profile updated).")
        notify(
            profile,
            "Port $wanted was already in use; instance '${profile.name}' switched to port $candidate. Update your app config / JDBC URL.",
            NotifyLevel.WARNING
        )
        try {
            listener.onProfileChanged(profile)
        } catch (ignored: Exception) {
        }
        return candidate
    }

    private fun doStart(profileId: String) {
        val profile = profileById(profileId) ?: return
        val rt = runtime(profileId)
        setState(rt, DbState.STARTING)
        try {
            val actualBaseDir = BinaryDownloaderCore.findBaseDir() ?: BinaryDownloaderCore.binDir()
            val libDir = BinaryDownloaderCore.libDir()
            if (!libDir.exists() && !libDir.mkdirs()) {
                appendLog(profileId, "Warning: failed to create libs directory ${libDir.absolutePath}")
            }
            val missingDeps = DependencyChecker.checkMissingDependencies(libDir)
            if (missingDeps.isNotEmpty()) {
                appendLog(profileId, "Warning: missing OS dependencies: ${missingDeps.joinToString(", ")}. Database might fail to start.")
                notify(profile, "Missing OS dependencies: ${missingDeps.joinToString(", ")}. Database might fail to start. Check the MariaDB4j log.", NotifyLevel.WARNING)
            }

            val port = resolvePort(profile)
            val config = DBConfigurationBuilder.newBuilder()
            config.setPort(port)
            config.setUnpackingFromClasspath(false)
            if (profile.characterSet.isNotBlank()) {
                config.setDefaultCharacterSet(profile.characterSet)
            }
            applyResourceLimits(config, profile)
            if (actualBaseDir.exists()) {
                config.setBaseDir(actualBaseDir)
                BinaryDownloaderCore.setExecutablePermissions(actualBaseDir)
            }
            if (libDir.exists()) config.setLibDir(libDir)
            val dataDir = getDataDir(profile)
            config.setDataDir(dataDir)

            appendLog(
                profileId,
                "Starting '${profile.name}' MariaDB $VERSION on port $port " +
                    "(charset ${profile.characterSet}, preset ${profile.preset}, " +
                    "buffer pool ${profile.memoryLimitMb.coerceIn(16, 8192)}M, " +
                    "max connections ${profile.maxConnections.coerceIn(10, 1000)}), " +
                    "data dir ${dataDir.absolutePath}"
            )
            val newDb = DB.newEmbeddedDB(config.build()) { line ->
                appendLog(profileId, "[mariadbd] $line")
            }
            rt.db = newDb
            rt.activePort = port
            newDb.start()
            setState(rt, DbState.RUNNING)
            notify(profile, "Instance '${profile.name}' started at port $port", NotifyLevel.INFO)
            refreshHealthInfo(profileId)
        } catch (e: Exception) {
            rt.db?.outputLineListener = null
            rt.db = null
            appendLog(profileId, "Failed to start '${profile.name}': ${e.message}")
            setState(rt, DbState.ERROR, e.message ?: e.javaClass.simpleName)
            notify(profile, "Failed to start '${profile.name}': ${e.message}", NotifyLevel.ERROR)
        }
    }

    private fun applyResourceLimits(config: DBConfigurationBuilder, profile: InstanceProfile) {
        val memoryMb = profile.memoryLimitMb.coerceIn(16, 8192)
        val connections = profile.maxConnections.coerceIn(10, 1000)
        config.addArg("--innodb-buffer-pool-size=${memoryMb}M")
        config.addArg("--max-connections=$connections")
        if (profile.preset == InstanceProfile.PRESET_LIGHT) {
            config.addArg("--performance-schema=OFF")
            config.addArg("--table-open-cache=64")
            config.addArg("--key-buffer-size=8M")
        }
    }

    private fun refreshHealthInfo(profileId: String) {
        val profile = profileById(profileId) ?: return
        val rt = runtime(profileId)
        executor.execute {
            try {
                val mariadbBin = BinaryDownloaderCore.findMariadbClient() ?: return@execute
                val port = rt.activePort ?: profile.port
                rt.serverVersion = queryColumn(profileId, mariadbBin, port, "SELECT VERSION();").firstOrNull()
                rt.tableCount = queryColumn(
                    profileId, mariadbBin, port,
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = '${profile.databaseName}';"
                ).firstOrNull()?.toIntOrNull()
                appendLog(profileId, "Server version: ${rt.serverVersion ?: "?"}, tables in '${profile.databaseName}': ${rt.tableCount ?: "?"}")
                try {
                    listener.onStateChanged(profileId, rt.state)
                } catch (ignored: Exception) {
                }
            } catch (e: Exception) {
                appendLog(profileId, "Warning: could not query server version/table count: ${e.message}")
            }
        }
    }

    fun stopDB(profileId: String = selectedProfileId(), onStopped: (() -> Unit)? = null) {
        val profile = profileById(profileId)
        val rt = runtime(profileId)
        val currentDb = rt.db
        if (currentDb == null) {
            if (rt.state != DbState.STOPPED) setState(rt, DbState.STOPPED)
            onStopped?.invoke()
            return
        }
        if (rt.state == DbState.STOPPING) return
        setState(rt, DbState.STOPPING)
        executor.execute {
            try {
                currentDb.stop()
                currentDb.outputLineListener = null
                rt.db = null
                appendLog(profileId, "Instance '${profile?.name ?: profileId}' stopped.")
                setState(rt, DbState.STOPPED)
                if (profile != null) {
                    notify(profile, "Instance '${profile.name}' stopped.", NotifyLevel.INFO)
                }
                onStopped?.invoke()
            } catch (e: Exception) {
                appendLog(profileId, "Failed to stop '${profile?.name ?: profileId}': ${e.message}")
                setState(rt, DbState.ERROR, e.message ?: e.javaClass.simpleName)
                if (profile != null) {
                    notify(profile, "Failed to stop '${profile.name}': ${e.message}", NotifyLevel.ERROR)
                }
            }
        }
    }

    fun stopBlocking(profileId: String = selectedProfileId(), timeoutMs: Long = 120_000L) {
        if (stateOf(profileId) == DbState.STOPPED) return
        stopDB(profileId)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (stateOf(profileId)) {
                DbState.STOPPED -> return
                DbState.ERROR -> throw IllegalStateException(
                    "Instance failed to stop: ${lastErrorOf(profileId) ?: "unknown error"}"
                )
                else -> Thread.sleep(100)
            }
        }
        throw IllegalStateException("Timed out waiting for instance to stop (state ${stateOf(profileId)})")
    }

    private fun ensureDatabaseExists(rt: InstanceRuntime, dbName: String?) {
        val currentDb = rt.db
        if (currentDb == null || dbName.isNullOrEmpty()) return
        try {
            val sql = "CREATE DATABASE IF NOT EXISTS `$dbName`;"
            ByteArrayInputStream(sql.toByteArray()).use { input ->
                currentDb.source(input, null, null, null)
            }
            appendLog(rt.profileId, "Ensured database exists: $dbName")
        } catch (e: Exception) {
            appendLog(rt.profileId, "Warning: failed to ensure database exists: $dbName (${e.message})")
        }
    }

    // ------------------------------------------------------------------
    // Paths & connection info
    // ------------------------------------------------------------------

    fun getDataDir(profile: InstanceProfile): File = dataDirResolver(profile)
    fun getDataDir(profileId: String = selectedProfileId()): File =
        getDataDir(profileById(profileId) ?: selectedProfile())
    fun getBackupDir(profile: InstanceProfile): File = backupDirResolver(profile)
    fun getBackupDir(profileId: String = selectedProfileId()): File =
        getBackupDir(profileById(profileId) ?: selectedProfile())

    fun getConnectionInfo(profileId: String = selectedProfileId()): ConnectionInfo {
        val profile = profileById(profileId) ?: selectedProfile()
        val rt = runtime(profile.id)
        val port = rt.activePort ?: profile.port
        return ConnectionInfo(
            profileId = profile.id,
            profileName = profile.name,
            port = port,
            databaseName = profile.databaseName,
            jdbcUrl = "jdbc:mariadb://localhost:$port/${profile.databaseName}",
            user = "root",
            password = "",
            dataDir = getDataDir(profile).absolutePath,
            version = VERSION
        )
    }

    fun getJdbcUrl(profileId: String = selectedProfileId()): String = getConnectionInfo(profileId).jdbcUrl

    // ------------------------------------------------------------------
    // Data operations (blocking cores; hosts wrap with UI/CLI handling)
    // ------------------------------------------------------------------

    private fun runningDb(profileId: String): Pair<InstanceProfile, InstanceRuntime> {
        val profile = profileById(profileId)
            ?: throw IllegalStateException("Unknown instance profile.")
        val rt = runtime(profileId)
        if (rt.db == null) throw IllegalStateException("Instance '${profile.name}' is not running.")
        return profile to rt
    }

    /**
     * Loads SQL files sequentially into the profile's database. First
     * failure stops the batch and throws naming the file.
     * [progress] receives (index, total, fileName).
     */
    fun loadSqlFilesBlocking(
        profileId: String,
        sqlFiles: List<File>,
        progress: ((Int, Int, String) -> Unit)? = null
    ) {
        val (profile, rt) = runningDb(profileId)
        val currentDb = rt.db!!
        val dbName = profile.databaseName
        touch(rt)
        ensureDatabaseExists(rt, dbName)
        for ((index, file) in sqlFiles.withIndex()) {
            progress?.invoke(index, sqlFiles.size, file.name)
            appendLog(profileId, "Load SQL (${index + 1}/${sqlFiles.size}): ${file.absolutePath}")
            try {
                FileInputStream(file).use { input ->
                    currentDb.source(input, null, null, dbName)
                }
                touch(rt)
                appendLog(profileId, "Load SQL OK: ${file.name}")
            } catch (e: Exception) {
                appendLog(profileId, "Load SQL FAILED at ${file.name} (${index + 1}/${sqlFiles.size}): ${e.message}. Batch stopped.")
                throw IllegalStateException("SQL load stopped at ${file.name}: ${e.message}", e)
            }
        }
        appendLog(profileId, "Load SQL finished: ${sqlFiles.size} file(s) into '$dbName'.")
        refreshHealthInfo(profileId)
    }

    /** Expands files/folders into an ordered .sql file list (folder = top-level *.sql by name). */
    fun expandSqlFiles(paths: List<File>): List<File> {
        val sqlFiles = mutableListOf<File>()
        for (file in paths) {
            if (file.isDirectory) {
                val inFolder = file.listFiles { f -> f.isFile && f.extension.equals("sql", ignoreCase = true) }
                    ?.sortedBy { it.name.lowercase() } ?: emptyList()
                sqlFiles.addAll(inFolder)
            } else {
                sqlFiles.add(file)
            }
        }
        return sqlFiles
    }

    fun resetBlocking(profileId: String, backupFirst: Boolean) {
        val (profile, rt) = runningDb(profileId)
        val currentDb = rt.db!!
        val dbName = profile.databaseName
        touch(rt)
        if (backupFirst) {
            val backupFile = backupDatabase(profile, currentDb, dbName, null)
            appendLog(profileId, "Backup written to ${backupFile.absolutePath}")
        }
        val sql = "DROP DATABASE IF EXISTS `$dbName`; CREATE DATABASE `$dbName`;"
        ByteArrayInputStream(sql.toByteArray()).use { input ->
            currentDb.source(input, null, null, null)
        }
        touch(rt)
        appendLog(profileId, "Database '$dbName' has been reset.")
        refreshHealthInfo(profileId)
    }

    private fun backupDatabase(
        profile: InstanceProfile,
        currentDb: DB,
        dbName: String,
        outFile: File?
    ): File {
        val backupFile = outFile ?: run {
            val backupDir = getBackupDir(profile)
            if (!backupDir.exists() && !backupDir.mkdirs()) {
                throw IllegalStateException("Cannot create backup directory ${backupDir.absolutePath}")
            }
            File(backupDir, "$dbName-${LocalDateTime.now().format(BACKUP_FORMAT)}.sql")
        }
        backupFile.parentFile?.mkdirs()
        appendLog(profile.id, "Backing up '$dbName' to ${backupFile.absolutePath}...")
        val dumpProcess = currentDb.dumpSQL(backupFile, dbName, "root", null)
        dumpProcess.start()
        dumpProcess.waitForExit()
        if (!backupFile.exists() || backupFile.length() == 0L) {
            throw IllegalStateException("Backup file is missing or empty: ${backupFile.absolutePath}")
        }
        return backupFile
    }

    fun exportBackupBlocking(profileId: String, outFile: File? = null): File {
        val (profile, rt) = runningDb(profileId)
        touch(rt)
        val backupFile = backupDatabase(profile, rt.db!!, profile.databaseName, outFile)
        touch(rt)
        appendLog(profileId, "Backup written to ${backupFile.absolutePath} (${backupFile.length()} bytes)")
        return backupFile
    }

    fun listBackups(profileId: String = selectedProfileId()): List<File> {
        val profile = profileById(profileId) ?: return emptyList()
        val dir = getBackupDir(profile)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.extension.equals("sql", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    fun restoreBlocking(profileId: String, backupFile: File, backupFirst: Boolean) {
        val (profile, rt) = runningDb(profileId)
        val currentDb = rt.db!!
        val dbName = profile.databaseName
        touch(rt)
        if (backupFirst) {
            val safety = backupDatabase(profile, currentDb, dbName, null)
            appendLog(profileId, "Pre-restore backup written to ${safety.absolutePath}")
        }
        ensureDatabaseExists(rt, dbName)
        appendLog(profileId, "Restoring ${backupFile.absolutePath} into '$dbName'...")
        FileInputStream(backupFile).use { input ->
            currentDb.source(input, null, null, dbName)
        }
        touch(rt)
        appendLog(profileId, "Restore finished: ${backupFile.name} -> '$dbName'.")
        refreshHealthInfo(profileId)
    }

    fun federatedTemplate(sourceProfileId: String, tableName: String): String {
        val source = profileById(sourceProfileId)
        val sourcePort = source?.let { runtime(it.id).activePort ?: it.port } ?: 3306
        val sourceDb = source?.databaseName ?: "test"
        val sourceName = source?.name ?: sourceProfileId
        val table = tableName.trim().ifEmpty { "your_table" }
        return """
            -- Cross-instance link: map `$table` from instance '$sourceName'
            -- (127.0.0.1:$sourcePort/$sourceDb) into THIS instance as `ext_$table`.
            -- 1) The FEDERATED engine must be available; if CREATE TABLE fails
            --    with "Unknown storage engine", run once:
            --      INSTALL SONAME 'ha_federatedx';
            -- 2) TODO: replace the column list below with the EXACT definition
            --    of $sourceDb.$table (SHOW CREATE TABLE on the source).
            --    Types/columns must match or queries will misbehave.
            -- 3) This is a live remote mapping, not a copy: reads hit the
            --    source instance; keep it running while querying.
            CREATE TABLE IF NOT EXISTS `ext_$table` (
                -- TODO: column definitions matching $sourceDb.$table, e.g.
                -- id INT NOT NULL,
                -- name VARCHAR(255),
                -- PRIMARY KEY (id)
            ) ENGINE=FEDERATED
              CONNECTION='mysql://root@127.0.0.1:$sourcePort/$sourceDb/$table';

            -- Then join across instances, e.g.:
            -- SELECT * FROM `ext_$table` LIMIT 20;
        """.trimIndent()
    }

    /**
     * Runs SQL through the mariadb client in batch mode (tab-separated,
     * header kept). Ensures the target database exists first so a fresh
     * instance accepts CREATE TABLE immediately.
     */
    fun queryBlocking(profileId: String, sql: String): QueryResult {
        val (profile, rt) = runningDb(profileId)
        val trimmed = sql.trim()
        require(trimmed.isNotEmpty()) { "Empty query." }
        addQueryHistory(rt, trimmed)
        touch(rt)
        ensureDatabaseExists(rt, profile.databaseName)
        val port = rt.activePort ?: profile.port
        appendLog(profileId, "Query: ${trimmed.lineSequence().first().take(120)}")
        val result = runClientQuery(port, profile.databaseName, trimmed)
        touch(rt)
        appendLog(profileId, "Query finished: exit ${result.exitCode}, ${result.elapsedMs} ms")
        return result
    }

    /** Query an already-running server (not managed by this engine) by port. */
    fun queryExternalBlocking(port: Int, databaseName: String, sql: String): QueryResult =
        runClientQuery(port, databaseName, sql.trim())

    private fun runClientQuery(port: Int, databaseName: String, sql: String): QueryResult {
        val mariadbBin = BinaryDownloaderCore.findMariadbClient()
            ?: throw IllegalStateException("Could not find 'mariadb' client (binaries not downloaded yet?).")
        val started = System.currentTimeMillis()
        val process = ProcessBuilder(
            mariadbBin.absolutePath,
            "-h", "127.0.0.1",
            "-P", port.toString(),
            "-u", "root",
            "-D", databaseName,
            "--batch"
        ).start()
        // Drain stderr separately so client warnings (e.g. passwordless
        // login ssl warning) do not pollute query output; keep real errors.
        val stderr = StringBuilder()
        val errReader = Thread {
            try {
                process.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                    if (!line.startsWith("WARNING: option --ssl-verify-server-cert")) {
                        synchronized(stderr) { stderr.appendLine(line) }
                    }
                }
            } catch (ignored: Exception) {
            }
        }
        errReader.isDaemon = true
        errReader.start()
        val writer = Thread {
            try {
                process.outputStream.use { out ->
                    out.write(sql.toByteArray(Charsets.UTF_8))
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
        errReader.join(2000)
        val combined = listOf(output.trimEnd(), stderr.toString().trimEnd())
            .filter { it.isNotEmpty() }.joinToString("\n")
        return QueryResult(combined, exit, System.currentTimeMillis() - started)
    }

    fun executeQuery(profileId: String, sql: String, onResult: (String) -> Unit) {
        if (sql.isBlank()) {
            onResult("(empty query)")
            return
        }
        executor.execute {
            try {
                val result = queryBlocking(profileId, sql)
                val body = result.output.ifEmpty { "(no output)" }
                onResult("$body\n\n[exit ${result.exitCode} · ${result.elapsedMs} ms]")
            } catch (e: Exception) {
                onResult("Query failed: ${e.message}")
            }
        }
    }

    fun listTablesBlocking(profileId: String): List<TableInfo> {
        val (profile, rt) = runningDb(profileId)
        touch(rt)
        val mariadbBin = BinaryDownloaderCore.findMariadbClient()
            ?: throw IllegalStateException("Could not find 'mariadb' client.")
        val port = rt.activePort ?: profile.port
        val rows = queryRows(
            profileId, mariadbBin, port,
            "SELECT table_name, IFNULL(table_rows, -1), " +
                "IFNULL(data_length, 0) + IFNULL(index_length, 0) " +
                "FROM information_schema.tables " +
                "WHERE table_schema = '${profile.databaseName}' ORDER BY table_name;"
        )
        val tables = rows.mapNotNull { cols ->
            if (cols.isEmpty()) null
            else TableInfo(
                name = cols[0],
                rowsApprox = cols.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0 },
                sizeBytes = cols.getOrNull(2)?.toLongOrNull()
            )
        }
        rt.tableCount = tables.size
        touch(rt)
        appendLog(profileId, "Tables refresh: ${tables.size} table(s) in '${profile.databaseName}'.")
        return tables
    }

    fun listTables(profileId: String, onResult: (List<TableInfo>, String?) -> Unit) {
        executor.execute {
            try {
                onResult(listTablesBlocking(profileId), null)
            } catch (e: Exception) {
                appendLog(profileId, "Tables refresh failed: ${e.message}")
                onResult(emptyList(), "Failed to list tables: ${e.message}")
            }
        }
    }

    fun verifyBlocking(profileId: String): VerifyResult {
        val (profile, rt) = runningDb(profileId)
        touch(rt)
        val mariadbBin = BinaryDownloaderCore.findMariadbClient()
            ?: throw IllegalStateException("Could not find 'mariadb' client for verification.")
        val port = rt.activePort ?: profile.port
        val dbName = profile.databaseName
        val tables = queryColumn(
            profileId, mariadbBin, port,
            "SELECT table_name FROM information_schema.tables WHERE table_schema = '$dbName' ORDER BY table_name;"
        )
        rt.tableCount = tables.size
        val keyTables = keyTablesProvider()
        val present = keyTables.filter { tables.contains(it) }
        val missing = keyTables.filter { !tables.contains(it) }
        val counts = linkedMapOf<String, Long?>()
        val result = StringBuilder()
        if (tables.isEmpty()) {
            result.append("Database '$dbName' on '${profile.name}' is empty (no tables found).")
        } else {
            result.append("Database '$dbName' on '${profile.name}' contains ${tables.size} tables.\n")
            if (present.isNotEmpty()) {
                result.append("\nKey Table Status:\n")
                for (kt in present) {
                    val count = try {
                        queryColumn(profileId, mariadbBin, port, "SELECT COUNT(*) FROM `$dbName`.`$kt`;")
                            .firstOrNull()?.toLongOrNull()
                    } catch (ignored: Exception) {
                        null
                    }
                    counts[kt] = count
                    result.append("• ").append(kt).append(": ").append(count ?: "?").append(" rows\n")
                }
            }
            if (missing.isNotEmpty()) {
                result.append("\nMissing Key Tables: ").append(missing.joinToString(", ")).append("\n")
            }
            result.append("\nTables:\n")
            for (table in tables) {
                result.append("• ").append(table).append("\n")
            }
        }
        val text = result.toString().trimEnd()
        touch(rt)
        appendLog(profileId, "Verify result:\n$text")
        return VerifyResult(text, tables, counts, missing)
    }

    fun verifyDatabase(profileId: String, onResult: (String) -> Unit) {
        val profile = profileById(profileId)
        executor.execute {
            try {
                val result = verifyBlocking(profileId)
                if (profile != null) {
                    notify(
                        profile,
                        if (result.tables.isEmpty()) {
                            "Database '${profile.databaseName}' on '${profile.name}' is empty (no tables found)."
                        } else {
                            "Database '${profile.databaseName}' on '${profile.name}' contains ${result.tables.size} tables. See the MariaDB4j tool window for details."
                        },
                        NotifyLevel.INFO
                    )
                }
                onResult(result.text)
            } catch (e: Exception) {
                val message = "Verification failed: ${e.message}"
                appendLog(profileId, message)
                if (profile != null) notify(profile, message, NotifyLevel.ERROR)
                onResult(message)
            }
        }
    }

    private fun queryRows(profileId: String, mariadbBin: File, port: Int, sql: String): List<List<String>> {
        val process = ProcessBuilder(
            mariadbBin.absolutePath,
            "-h", "127.0.0.1",
            "-P", port.toString(),
            "-u", "root",
            "--batch",
            "--skip-column-names",
            "-e", sql
        ).start()
        // stderr drained separately: client warnings must not be parsed as
        // result rows (verify/health queries), but real errors are logged.
        Thread {
            try {
                process.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                    if (!line.startsWith("WARNING: option --ssl-verify-server-cert")) {
                        appendLog(profileId, "[client] $line")
                    }
                }
            } catch (ignored: Exception) {
            }
        }.apply { isDaemon = true; start() }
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

    private fun queryColumn(profileId: String, mariadbBin: File, port: Int, sql: String): List<String> =
        queryRows(profileId, mariadbBin, port, sql).mapNotNull { it.firstOrNull()?.trim() }

    companion object {
        const val VERSION = BinaryDownloaderCore.VERSION
        private const val MAX_LOG_LINES = 500
        private const val MAX_QUERY_HISTORY = 20
        private const val IDLE_CHECK_SECONDS = 30L
        private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
        private val BACKUP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
