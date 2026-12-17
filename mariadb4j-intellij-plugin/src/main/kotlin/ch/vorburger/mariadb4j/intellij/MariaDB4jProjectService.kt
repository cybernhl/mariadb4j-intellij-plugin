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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Lifecycle state of one embedded database instance, mirrored by the tool window. */
enum class DbState {
    STOPPED, DOWNLOADING, STARTING, RUNNING, STOPPING, ERROR
}

/** Everything a user (or their application config) needs to connect. */
data class ConnectionInfo(
    val profileId: String,
    val profileName: String,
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

/**
 * Multi-instance manager: every [InstanceProfile] (e.g. "Company A",
 * "Company B") gets its own runtime — mariadbd process, state machine, log
 * buffer, health info — keyed by profile id. Operations take a profileId
 * and default to the selected profile, which is what the Tools-menu
 * actions and other single-instance call sites use.
 */
@Service(Service.Level.PROJECT)
class MariaDB4jProjectService(private val project: Project) : Disposable {
    private val LOG = Logger.getInstance(MariaDB4jProjectService::class.java)

    /** Per-instance runtime state; the profile itself lives in settings. */
    private class InstanceRuntime(val profileId: String) {
        @Volatile var db: DB? = null
        @Volatile var state: DbState = DbState.STOPPED
        @Volatile var lastError: String? = null
        @Volatile var startedAtMillis: Long = 0L
        @Volatile var lastActivityAtMillis: Long = 0L
        @Volatile var serverVersion: String? = null
        @Volatile var tableCount: Int? = null

        /** Actual bound port while running (may differ after port fallback). */
        @Volatile var activePort: Int? = null

        val logBuffer = ArrayDeque<String>()
        val queryHistory = ArrayDeque<String>()

        val isActive: Boolean
            get() = state == DbState.DOWNLOADING || state == DbState.STARTING ||
                state == DbState.RUNNING || state == DbState.STOPPING
    }

    private val runtimes = ConcurrentHashMap<String, InstanceRuntime>()

    private val stateListeners = CopyOnWriteArrayList<(String, DbState) -> Unit>()
    private val logListeners = CopyOnWriteArrayList<(String, String) -> Unit>()
    private val profilesListeners = CopyOnWriteArrayList<() -> Unit>()

    private val idleScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "MariaDB4j idle auto-stop").apply { isDaemon = true }
        }

    init {
        settings().ensureProfiles()
        idleScheduler.scheduleAtFixedRate(
            { checkIdleInstances() }, IDLE_CHECK_SECONDS, IDLE_CHECK_SECONDS, TimeUnit.SECONDS
        )
    }

    private fun settings(): MariaDB4jSettings = MariaDB4jSettings.getInstance(project)

    private fun runtime(profileId: String): InstanceRuntime =
        runtimes.computeIfAbsent(profileId) { InstanceRuntime(it) }

    // ------------------------------------------------------------------
    // Profiles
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
        profile.name = uniqueName(name?.trim()?.takeIf { it.isNotEmpty() } ?: nextInstanceName())
        profile.port = nextFreeProfilePort(excludeId = null)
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
        copy.name = uniqueName("${source.name} copy")
        copy.port = nextFreeProfilePort(excludeId = null)
        // Never share a data directory with the source instance.
        copy.customDataDir = ""
        copy.autoStart = false
        settings().state.profiles.add(copy)
        settings().state.selectedProfileId = copy.id
        appendLog(copy.id, "Instance profile '${copy.name}' duplicated from '${source.name}' (port ${copy.port}, fresh data dir).")
        notifyProfilesChanged()
        return copy
    }

    /**
     * Validates and applies an edited profile. Returns an error message, or
     * null on success. Port/data-dir/charset/resource changes apply on the
     * next start when the instance is currently running.
     */
    fun updateProfile(edited: InstanceProfile): String? {
        val error = validateProfile(edited, excludeId = edited.id)
        if (error != null) return error
        val stored = profileById(edited.id) ?: return "Profile no longer exists."
        val wasRunning = runtime(edited.id).isActive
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
        notifyState(stored.id, runtime(stored.id).state)
        return null
    }

    /**
     * Removes a profile. A running instance is stopped first (async), then
     * removed. The data directory is deliberately kept on disk.
     * Returns false when removal is refused (last remaining profile).
     */
    fun removeProfile(profileId: String): Boolean {
        val profile = profileById(profileId) ?: return false
        if (profiles().size <= 1) {
            showNotification(profile, "Cannot remove the last instance profile.", NotificationType.WARNING)
            return false
        }
        val rt = runtime(profileId)
        if (rt.isActive) {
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
        runtimes.remove(profileId)
        if (!removed) return
        if (state.selectedProfileId == profileId) {
            state.selectedProfileId = state.profiles.firstOrNull()?.id ?: ""
        }
        settings().ensureProfiles()
        LOG.info("Instance profile removed: $profileId (data directory kept)")
        notifyProfilesChanged()
    }

    /** Returns a validation error message, or null when [candidate] is usable. */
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

    private fun uniqueName(base: String): String {
        val existing = profiles().map { it.name.lowercase() }.toSet()
        if (base.lowercase() !in existing) return base
        var n = 2
        while ("$base $n".lowercase() in existing) n++
        return "$base $n"
    }

    private fun nextInstanceName(): String {
        var n = profiles().size + 1
        val existing = profiles().map { it.name.lowercase() }.toSet()
        while ("instance $n" in existing) n++
        return "Instance $n"
    }

    /**
     * Next port from 3306 up that no other profile claims and that is
     * currently free on this machine.
     */
    fun nextFreeProfilePort(excludeId: String?): Int {
        val claimed = profiles().filter { it.id != excludeId }.map { it.port }.toSet()
        for (port in 3306..(3306 + 200)) {
            if (port !in claimed && isPortFree(port)) return port
        }
        return ServerSocket(0).use { it.localPort }
    }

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
    // Selected-profile compatibility views (Tools actions, health label)
    // ------------------------------------------------------------------

    val state: DbState get() = stateOf(selectedProfileId())
    val lastError: String? get() = runtime(selectedProfileId()).lastError
    val serverVersion: String? get() = runtime(selectedProfileId()).serverVersion
    val tableCount: Int? get() = runtime(selectedProfileId()).tableCount

    fun stateOf(profileId: String): DbState = runtime(profileId).state
    fun lastErrorOf(profileId: String): String? = runtime(profileId).lastError
    fun serverVersionOf(profileId: String): String? = runtime(profileId).serverVersion
    fun tableCountOf(profileId: String): Int? = runtime(profileId).tableCount
    fun isRunning(profileId: String = selectedProfileId()): Boolean =
        runtime(profileId).state == DbState.RUNNING

    fun uptimeMillis(profileId: String = selectedProfileId()): Long {
        val rt = runtime(profileId)
        return if (rt.state == DbState.RUNNING && rt.startedAtMillis > 0) {
            System.currentTimeMillis() - rt.startedAtMillis
        } else 0L
    }

    fun activeInstanceCount(): Int = runtimes.values.count { it.isActive }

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
        val profileName = profileById(profileId)?.name ?: profileId
        LOG.info("[$profileName] $message")
        for (listener in logListeners) {
            try {
                listener(profileId, line)
            } catch (ignored: Exception) {
            }
        }
    }

    private fun touch(rt: InstanceRuntime) {
        rt.lastActivityAtMillis = System.currentTimeMillis()
    }

    private fun notifyState(profileId: String, state: DbState) {
        for (listener in stateListeners) {
            try {
                listener(profileId, state)
            } catch (ignored: Exception) {
            }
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
        notifyState(rt.profileId, newState)
    }

    override fun dispose() {
        idleScheduler.shutdownNow()
        if (settings().state.autoStop) {
            // Global autoStop semantics: stop every running instance on
            // project close.
            for (profile in profiles()) {
                if (runtime(profile.id).isActive) stopDB(profile.id)
            }
        } else {
            for (rt in runtimes.values) {
                rt.db?.outputLineListener = null
            }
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
                        "Idle for ${profile.idleStopMinutes} minute(s) (no plugin activity); auto-stopping. " +
                            "Note: external app connections are not tracked."
                    )
                    showNotification(
                        profile,
                        "Instance '${profile.name}' auto-stopped after ${profile.idleStopMinutes} idle minute(s).",
                        NotificationType.INFORMATION
                    )
                    stopDB(profile.id)
                }
            }
        } catch (e: Exception) {
            LOG.warn("Idle auto-stop check failed", e)
        }
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    fun startDB(profileId: String = selectedProfileId()) {
        val profile = profileById(profileId) ?: return
        val rt = runtime(profileId)
        if (rt.isActive) {
            appendLog(profileId, "Start ignored: instance '${profile.name}' is ${rt.state}.")
            return
        }
        val maxRunning = settings().state.maxRunningInstances.coerceAtLeast(1)
        if (activeInstanceCount() >= maxRunning) {
            val message = "Cannot start '${profile.name}': $maxRunning instance(s) already active " +
                "(maxRunningInstances=$maxRunning). Stop another instance or raise the limit in Settings."
            appendLog(profileId, message)
            showNotification(profile, message, NotificationType.WARNING)
            return
        }
        // Two instances must never share a data directory.
        val dataDir = getDataDir(profile).absolutePath
        val conflict = profiles().firstOrNull {
            it.id != profileId && runtime(it.id).isActive && getDataDir(it).absolutePath == dataDir
        }
        if (conflict != null) {
            val message = "Cannot start '${profile.name}': data directory $dataDir is already in use by '${conflict.name}'."
            appendLog(profileId, message)
            showNotification(profile, message, NotificationType.ERROR)
            return
        }
        setState(rt, DbState.DOWNLOADING)
        appendLog(profileId, "Checking MariaDB $VERSION binaries...")
        // BinaryDownloader may invoke onComplete synchronously when the
        // binaries already exist; never start the DB on the caller's (EDT)
        // thread. Concurrent first starts share one download (queued
        // callbacks in BinaryDownloader).
        ApplicationManager.getApplication().executeOnPooledThread {
            BinaryDownloader.checkAndDownload(
                project,
                onComplete = { doStart(profileId) },
                onError = { e ->
                    appendLog(profileId, "Binary download failed: ${e.message}")
                    setState(rt, DbState.ERROR, "Download failed: ${e.message}")
                    showNotification(profile, "Failed to download MariaDB binaries: ${e.message}", NotificationType.ERROR)
                }
            )
        }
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

    /** Project-open auto-start: every autoStart profile, up to the cap. */
    fun startAutoStartProfiles() {
        val maxRunning = settings().state.maxRunningInstances.coerceAtLeast(1)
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
                return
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

    /**
     * Probes the profile's port. If it is taken (by the OS or claimed by
     * another profile), picks the next free unclaimed port, updates the
     * profile, and says so in log + notification (never silent). There is
     * an inherent race between probing and mariadbd binding.
     */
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
        settings().syncLegacyIfDefault(profile)
        appendLog(profile.id, "Port $wanted is already in use; '${profile.name}' switched to free port $candidate (profile updated).")
        showNotification(
            profile,
            "Port $wanted was already in use; instance '${profile.name}' switched to port $candidate. Update your app config / JDBC URL.",
            NotificationType.WARNING
        )
        notifyProfilesChanged()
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

    private fun doStart(profileId: String) {
        val profile = profileById(profileId) ?: return
        val rt = runtime(profileId)
        setState(rt, DbState.STARTING)
        try {
            val platformKey = PlatformDetector.getPlatformKey()
            val userHome = File(System.getProperty("user.home"))
            val binDir = File(userHome, ".mariadb4j/bin/$VERSION/$platformKey")

            val osFolder = if (platformKey.contains("mac")) "osx" else if (platformKey.contains("win")) "winx64" else "linux"
            var actualBaseDir = File(binDir, "ch/vorburger/mariadb4j/mariadb-$VERSION/$osFolder")

            if (!actualBaseDir.exists()) {
                appendLog(profileId, "Precise binary path not found, searching under ${binDir.absolutePath}")
                actualBaseDir = findBaseDir(binDir) ?: binDir
            }

            val libDir = File(actualBaseDir, "libs")
            if (!libDir.exists() && !libDir.mkdirs()) {
                appendLog(profileId, "Warning: failed to create libs directory ${libDir.absolutePath}")
            }

            val missingDeps = DependencyChecker.checkMissingDependencies(libDir)
            if (missingDeps.isNotEmpty()) {
                appendLog(profileId, "Warning: missing OS dependencies: ${missingDeps.joinToString(", ")}. Database might fail to start.")
                showNotification(profile, "Missing OS dependencies: ${missingDeps.joinToString(", ")}. Database might fail to start. Check the MariaDB4j log.", NotificationType.WARNING)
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
                BinaryDownloader.setExecutablePermissions(actualBaseDir)
            }
            if (libDir.exists()) {
                config.setLibDir(libDir)
            }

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
            // Per-instance output listener: this instance's mariadbd lines
            // land only in this instance's log buffer.
            val newDb = DB.newEmbeddedDB(config.build()) { line ->
                appendLog(profileId, "[mariadbd] $line")
            }
            rt.db = newDb
            rt.activePort = port
            newDb.start()

            setState(rt, DbState.RUNNING)
            showNotification(profile, "Instance '${profile.name}' started at port $port", NotificationType.INFORMATION)
            refreshHealthInfo(profileId)
        } catch (e: Exception) {
            rt.db?.outputLineListener = null
            rt.db = null
            appendLog(profileId, "Failed to start '${profile.name}': ${e.message}")
            LOG.error("Failed to start MariaDB4j instance ${profile.name}", e)
            setState(rt, DbState.ERROR, e.message ?: e.javaClass.simpleName)
            showNotification(profile, "Failed to start '${profile.name}': ${e.message}", NotificationType.ERROR)
        }
    }

    /**
     * Per-instance resource limits, passed as mariadbd arguments. All names
     * are long-standing MariaDB 11.4 server options. LIGHT additionally
     * turns off performance_schema and shrinks caches; these apply on
     * (re)start only.
     */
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

    /** Caches SELECT VERSION() and table count; runs off the EDT. */
    private fun refreshHealthInfo(profileId: String) {
        val profile = profileById(profileId) ?: return
        val rt = runtime(profileId)
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val mariadbBin = findMariadbBinary() ?: return@executeOnPooledThread
                val port = rt.activePort ?: profile.port
                rt.serverVersion = queryColumn(mariadbBin, port, "SELECT VERSION();").firstOrNull()
                rt.tableCount = queryColumn(
                    mariadbBin, port,
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = '${profile.databaseName}';"
                ).firstOrNull()?.toIntOrNull()
                appendLog(profileId, "Server version: ${rt.serverVersion ?: "?"}, tables in '${profile.databaseName}': ${rt.tableCount ?: "?"}")
                // Nudge the UI to repaint health info without a state change.
                notifyState(profileId, rt.state)
            } catch (e: Exception) {
                appendLog(profileId, "Warning: could not query server version/table count: ${e.message}")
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
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                currentDb.stop()
                currentDb.outputLineListener = null
                rt.db = null
                appendLog(profileId, "Instance '${profile?.name ?: profileId}' stopped.")
                setState(rt, DbState.STOPPED)
                if (profile != null) {
                    showNotification(profile, "Instance '${profile.name}' stopped.", NotificationType.INFORMATION)
                }
                onStopped?.invoke()
            } catch (e: Exception) {
                appendLog(profileId, "Failed to stop '${profile?.name ?: profileId}': ${e.message}")
                LOG.error("Failed to stop MariaDB4j instance", e)
                setState(rt, DbState.ERROR, e.message ?: e.javaClass.simpleName)
                if (profile != null) {
                    showNotification(profile, "Failed to stop '${profile.name}': ${e.message}", NotificationType.ERROR)
                }
            }
        }
    }

    /**
     * Ensures that the specified database exists on this instance.
     * On Windows, the mysql client fails if the database doesn't exist when passed via -D.
     */
    private fun ensureDatabaseExists(rt: InstanceRuntime, dbName: String?) {
        val currentDb = rt.db
        if (currentDb == null || dbName.isNullOrEmpty()) return
        try {
            // We use a null database name here so the command can run even if the target DB doesn't exist
            val sql = "CREATE DATABASE IF NOT EXISTS `$dbName`;"
            ByteArrayInputStream(sql.toByteArray()).use { `is` ->
                currentDb.source(`is`, null, null, null)
            }
            appendLog(rt.profileId, "Ensured database exists: $dbName")
        } catch (e: Exception) {
            appendLog(rt.profileId, "Warning: failed to ensure database exists: $dbName (${e.message})")
        }
    }

    private fun showNotification(profile: InstanceProfile, content: String, type: NotificationType) {
        ApplicationManager.getApplication().invokeLater {
            NotificationGroupManager.getInstance()
                .getNotificationGroup("MariaDB4j Notifications")
                .createNotification("MariaDB4j · ${profile.name}", content, type)
                .notify(project)
        }
    }

    // ------------------------------------------------------------------
    // Paths & connection info
    // ------------------------------------------------------------------

    /**
     * Data directory for a profile. Hard compatibility rule: the Default
     * profile keeps the legacy .idea/mariadb4j/data path; other profiles
     * default to .idea/mariadb4j/instances/<slug>/data. A non-blank
     * customDataDir wins over both.
     */
    fun getDataDir(profile: InstanceProfile): File {
        val custom = profile.customDataDir.trim()
        if (custom.isNotEmpty()) return File(custom)
        val base = "${project.basePath}${File.separator}.idea${File.separator}mariadb4j"
        return if (profile.id == InstanceProfile.DEFAULT_ID) {
            File("$base${File.separator}data")
        } else {
            File("$base${File.separator}instances${File.separator}${InstanceProfile.slug(profile.name)}${File.separator}data")
        }
    }

    fun getDataDir(profileId: String = selectedProfileId()): File =
        getDataDir(profileById(profileId) ?: selectedProfile())

    /** Backups: legacy path for Default, per-instance subdir otherwise. */
    fun getBackupDir(profile: InstanceProfile): File {
        val base = "${project.basePath}${File.separator}.idea${File.separator}mariadb4j"
        return if (profile.id == InstanceProfile.DEFAULT_ID) {
            File("$base${File.separator}backups")
        } else {
            File("$base${File.separator}instances${File.separator}${InstanceProfile.slug(profile.name)}${File.separator}backups")
        }
    }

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
    // Data operations (all per-instance)
    // ------------------------------------------------------------------

    /**
     * Load SQL into an instance: multi-select files and/or folders. A
     * folder contributes its top-level *.sql files in name order. Files run
     * sequentially; the first failure stops the batch and reports which
     * file failed.
     */
    fun loadSql(profileId: String = selectedProfileId()) {
        val profile = profileById(profileId) ?: return
        val rt = runtime(profileId)
        val currentDb = rt.db ?: run {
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

        val sqlFiles = mutableListOf<File>()
        for (vf in chosen) {
            val file = File(vf.path)
            if (file.isDirectory) {
                val inFolder = file.listFiles { f -> f.isFile && f.extension.equals("sql", ignoreCase = true) }
                    ?.sortedBy { it.name.lowercase() } ?: emptyList()
                if (inFolder.isEmpty()) appendLog(profileId, "Load SQL: no .sql files in folder ${file.absolutePath}")
                sqlFiles.addAll(inFolder)
            } else {
                sqlFiles.add(file)
            }
        }
        if (sqlFiles.isEmpty()) {
            showNotification(profile, "No .sql files selected.", NotificationType.WARNING)
            return
        }

        val dbName = profile.databaseName
        touch(rt)
        object : Task.Backgroundable(project, "Loading ${sqlFiles.size} SQL file(s) into '${profile.name}'/'$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                // Fix for Windows: ensure the database exists before sourcing,
                // as the mysql client fails if the DB passed via -D is unknown.
                indicator.text = "Ensuring database '$dbName' exists..."
                ensureDatabaseExists(rt, dbName)

                for ((index, file) in sqlFiles.withIndex()) {
                    indicator.fraction = index.toDouble() / sqlFiles.size
                    indicator.text = "(${index + 1}/${sqlFiles.size}) ${file.name}"
                    appendLog(profileId, "Load SQL (${index + 1}/${sqlFiles.size}): ${file.absolutePath}")
                    try {
                        FileInputStream(file).use { input ->
                            currentDb.source(input, null, null, dbName)
                        }
                        touch(rt)
                        appendLog(profileId, "Load SQL OK: ${file.name}")
                    } catch (e: Exception) {
                        appendLog(profileId, "Load SQL FAILED at ${file.name} (${index + 1}/${sqlFiles.size}): ${e.message}. Batch stopped.")
                        LOG.error("Failed to execute SQL script: ${file.absolutePath}", e)
                        showNotification(
                            profile,
                            "SQL load stopped at ${file.name}: ${e.message}",
                            NotificationType.ERROR
                        )
                        return
                    }
                }
                indicator.fraction = 1.0
                appendLog(profileId, "Load SQL finished: ${sqlFiles.size} file(s) into '$dbName'.")
                showNotification(profile, "Loaded ${sqlFiles.size} SQL file(s) into '${profile.name}'/'$dbName'.", NotificationType.INFORMATION)
                refreshHealthInfo(profileId)
            }
        }.queue()
    }

    /**
     * Drops and recreates the profile's database. When [backupFirst] is
     * true, a SQL dump is written to the profile's backups dir first and
     * the reset is aborted if the backup fails.
     */
    fun resetAndMock(backupFirst: Boolean, profileId: String = selectedProfileId()) {
        val profile = profileById(profileId) ?: return
        val rt = runtime(profileId)
        val currentDb = rt.db ?: run {
            showNotification(profile, "Instance '${profile.name}' is not running.", NotificationType.WARNING)
            return
        }
        val dbName = profile.databaseName
        touch(rt)

        object : Task.Backgroundable(project, "Resetting '${profile.name}'/'$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    if (backupFirst) {
                        indicator.text = "Backing up '$dbName'..."
                        val backupFile = backupDatabase(profile, currentDb, dbName)
                        appendLog(profileId, "Backup written to ${backupFile.absolutePath}")
                    }
                    indicator.text = "Dropping and recreating '$dbName'..."
                    val sql = "DROP DATABASE IF EXISTS `$dbName`; CREATE DATABASE `$dbName`;"
                    ByteArrayInputStream(sql.toByteArray()).use { `is` ->
                        currentDb.source(`is`, null, null, null)
                    }
                    touch(rt)
                    appendLog(profileId, "Database '$dbName' has been reset.")
                    showNotification(profile, "Database '$dbName' on '${profile.name}' has been reset.", NotificationType.INFORMATION)
                    refreshHealthInfo(profileId)
                } catch (e: Exception) {
                    appendLog(profileId, "Reset of '$dbName' aborted/failed: ${e.message}")
                    LOG.error("Reset failed", e)
                    showNotification(profile, "Reset failed: ${e.message}", NotificationType.ERROR)
                }
            }
        }.queue()
    }

    private fun backupDatabase(profile: InstanceProfile, currentDb: DB, dbName: String): File {
        val backupDir = getBackupDir(profile)
        if (!backupDir.exists() && !backupDir.mkdirs()) {
            throw IllegalStateException("Cannot create backup directory ${backupDir.absolutePath}")
        }
        val stamp = LocalDateTime.now().format(BACKUP_FORMAT)
        val backupFile = File(backupDir, "$dbName-$stamp.sql")
        appendLog(profile.id, "Backing up '$dbName' to ${backupFile.absolutePath}...")
        val dumpProcess = currentDb.dumpSQL(backupFile, dbName, "root", null)
        dumpProcess.start()
        dumpProcess.waitForExit()
        if (!backupFile.exists() || backupFile.length() == 0L) {
            throw IllegalStateException("Backup file is missing or empty: ${backupFile.absolutePath}")
        }
        return backupFile
    }

    /** Export Backup button: dump to the profile's backups dir, timestamped. */
    fun exportBackup(profileId: String = selectedProfileId()) {
        val profile = profileById(profileId) ?: return
        val rt = runtime(profileId)
        val currentDb = rt.db ?: run {
            showNotification(profile, "Instance '${profile.name}' is not running.", NotificationType.WARNING)
            return
        }
        val dbName = profile.databaseName
        touch(rt)
        object : Task.Backgroundable(project, "Backing Up '${profile.name}'/'$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    val backupFile = backupDatabase(profile, currentDb, dbName)
                    touch(rt)
                    appendLog(profileId, "Backup written to ${backupFile.absolutePath} (${backupFile.length()} bytes)")
                    showNotification(profile, "Backup written to ${backupFile.name}", NotificationType.INFORMATION)
                } catch (e: Exception) {
                    appendLog(profileId, "Backup of '$dbName' failed: ${e.message}")
                    LOG.error("Backup failed", e)
                    showNotification(profile, "Backup failed: ${e.message}", NotificationType.ERROR)
                }
            }
        }.queue()
    }

    /** Backup files for a profile, newest first. */
    fun listBackups(profileId: String = selectedProfileId()): List<File> {
        val profile = profileById(profileId) ?: return emptyList()
        val dir = getBackupDir(profile)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.extension.equals("sql", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    /**
     * Restore = ensure database exists, then source the backup file into
     * it. Caller (UI) confirms first and decides [backupFirst].
     */
    fun restoreBackup(backupFile: File, backupFirst: Boolean, profileId: String = selectedProfileId()) {
        val profile = profileById(profileId) ?: return
        val rt = runtime(profileId)
        val currentDb = rt.db ?: run {
            showNotification(profile, "Instance '${profile.name}' is not running.", NotificationType.WARNING)
            return
        }
        val dbName = profile.databaseName
        touch(rt)
        object : Task.Backgroundable(project, "Restoring ${backupFile.name} into '${profile.name}'/'$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    if (backupFirst) {
                        indicator.text = "Backing up current '$dbName' first..."
                        val safety = backupDatabase(profile, currentDb, dbName)
                        appendLog(profileId, "Pre-restore backup written to ${safety.absolutePath}")
                    }
                    indicator.text = "Ensuring database '$dbName' exists..."
                    ensureDatabaseExists(rt, dbName)
                    indicator.text = "Restoring ${backupFile.name}..."
                    appendLog(profileId, "Restoring ${backupFile.absolutePath} into '$dbName'...")
                    FileInputStream(backupFile).use { input ->
                        currentDb.source(input, null, null, dbName)
                    }
                    touch(rt)
                    appendLog(profileId, "Restore finished: ${backupFile.name} -> '$dbName'.")
                    showNotification(profile, "Restored ${backupFile.name} into '${profile.name}'/'$dbName'.", NotificationType.INFORMATION)
                    refreshHealthInfo(profileId)
                } catch (e: Exception) {
                    appendLog(profileId, "Restore of ${backupFile.name} failed: ${e.message}")
                    LOG.error("Restore failed", e)
                    showNotification(profile, "Restore failed: ${e.message}", NotificationType.ERROR)
                }
            }
        }.queue()
    }

    /** Opens a folder in the OS file manager; safe no-op with log on failure. */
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

    /**
     * Cross-instance linkage helper: generates a FEDERATED table template
     * that maps [tableName] from [sourceProfileId]'s instance into the
     * current instance, for the user to review/edit in the Query Console.
     * Deliberately not auto-executed: the column definition must match the
     * source table, and the FEDERATED engine must be available
     * (INSTALL SONAME 'ha_federatedx'). Same-instance multi-schema JOINs
     * need none of this — see docs/Feature_Roadmap.md section 5.
     */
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
     * Query Console backend: feeds [sql] to the mariadb client over stdin
     * in batch mode (tab-separated output, header row kept). Result text
     * with a footer (exit code + elapsed ms) goes to [onResult] on a
     * background thread. Dangerous-statement confirmation is the UI's job.
     */
    fun executeQuery(sql: String, onResult: (String) -> Unit) =
        executeQuery(selectedProfileId(), sql, onResult)

    fun executeQuery(profileId: String, sql: String, onResult: (String) -> Unit) {
        val profile = profileById(profileId) ?: run {
            onResult("Unknown instance profile.")
            return
        }
        val rt = runtime(profileId)
        val trimmed = sql.trim()
        if (trimmed.isEmpty()) {
            onResult("(empty query)")
            return
        }
        if (rt.db == null) {
            onResult("Instance '${profile.name}' is not running.")
            return
        }
        addQueryHistory(rt, trimmed)
        touch(rt)
        val port = rt.activePort ?: profile.port
        val dbName = profile.databaseName

        object : Task.Backgroundable(project, "Executing Query on '${profile.name}'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val mariadbBin = findMariadbBinary()
                if (mariadbBin == null || !mariadbBin.exists()) {
                    onResult("Could not find 'mariadb' client.")
                    return
                }
                appendLog(profileId, "Query: ${trimmed.lineSequence().first().take(120)}")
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
                    touch(rt)
                    appendLog(profileId, "Query finished: exit $exit, $elapsed ms")
                    val body = output.trimEnd().ifEmpty { "(no output)" }
                    onResult("$body\n\n[exit $exit · $elapsed ms]")
                } catch (e: Exception) {
                    val elapsed = System.currentTimeMillis() - started
                    appendLog(profileId, "Query failed: ${e.message}")
                    onResult("Query failed: ${e.message}\n\n[$elapsed ms]")
                }
            }
        }.queue()
    }

    /**
     * Tables tab backend: table name + approximate rows/size from
     * information_schema (InnoDB estimates, not exact counts).
     */
    fun listTables(onResult: (List<TableInfo>, String?) -> Unit) =
        listTables(selectedProfileId(), onResult)

    fun listTables(profileId: String, onResult: (List<TableInfo>, String?) -> Unit) {
        val profile = profileById(profileId) ?: run {
            onResult(emptyList(), "Unknown instance profile.")
            return
        }
        val rt = runtime(profileId)
        if (rt.db == null) {
            onResult(emptyList(), "Instance '${profile.name}' is not running.")
            return
        }
        touch(rt)
        val port = rt.activePort ?: profile.port
        object : Task.Backgroundable(project, "Listing Tables on '${profile.name}'") {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    val mariadbBin = findMariadbBinary()
                        ?: throw IllegalStateException("Could not find 'mariadb' client.")
                    val rows = queryRows(
                        mariadbBin, port,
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
                    onResult(tables, null)
                } catch (e: Exception) {
                    appendLog(profileId, "Tables refresh failed: ${e.message}")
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
    fun verifyDatabase(onResult: (String) -> Unit) =
        verifyDatabase(selectedProfileId(), onResult)

    fun verifyDatabase(profileId: String, onResult: (String) -> Unit) {
        val profile = profileById(profileId) ?: run {
            onResult("Unknown instance profile.")
            return
        }
        val rt = runtime(profileId)
        if (rt.db == null) {
            val message = "Instance '${profile.name}' is not running."
            appendLog(profileId, "Verify: $message")
            showNotification(profile, message, NotificationType.WARNING)
            onResult(message)
            return
        }
        touch(rt)
        val port = rt.activePort ?: profile.port
        val dbName = profile.databaseName

        object : Task.Backgroundable(project, "Verifying '${profile.name}'/'$dbName'") {
            override fun run(indicator: ProgressIndicator) {
                try {
                    indicator.isIndeterminate = true
                    val mariadbBin = findMariadbBinary()
                    if (mariadbBin == null || !mariadbBin.exists()) {
                        val message = "Could not find 'mariadb' client for verification."
                        appendLog(profileId, "Verify: $message")
                        showNotification(profile, message, NotificationType.ERROR)
                        onResult(message)
                        return
                    }

                    val tables = queryColumn(
                        mariadbBin, port,
                        "SELECT table_name FROM information_schema.tables WHERE table_schema = '$dbName' ORDER BY table_name;"
                    )
                    rt.tableCount = tables.size

                    val result = StringBuilder()
                    if (tables.isEmpty()) {
                        result.append("Database '$dbName' on '${profile.name}' is empty (no tables found).")
                    } else {
                        result.append("Database '$dbName' on '${profile.name}' contains ${tables.size} tables.\n")

                        val keyTables = settings().state.keyTables.split(',')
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
                    touch(rt)
                    appendLog(profileId, "Verify result:\n$text")
                    showNotification(
                        profile,
                        if (tables.isEmpty()) "Database '$dbName' on '${profile.name}' is empty (no tables found)."
                        else "Database '$dbName' on '${profile.name}' contains ${tables.size} tables. See the MariaDB4j tool window for details.",
                        NotificationType.INFORMATION
                    )
                    onResult(text)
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
        private const val IDLE_CHECK_SECONDS = 30L
        private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
        private val BACKUP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
