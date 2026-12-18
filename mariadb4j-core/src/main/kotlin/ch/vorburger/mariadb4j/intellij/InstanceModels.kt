package ch.vorburger.mariadb4j.intellij

// Batch 4: these model types live in :mariadb4j-core so the headless CLI
// and the IntelliJ plugin share them. The package name is intentionally
// kept as the legacy "...intellij" package: the fully-qualified class
// names are unchanged, so existing .idea/mariadb4j.xml settings (which
// persist InstanceProfile lists) deserialize exactly as before, and no
// import in the plugin module had to change. Core code must still not
// depend on IntelliJ APIs.

import java.util.UUID

/** Lifecycle state of one embedded database instance. */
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
 * One embedded-MariaDB instance definition ("profile"), e.g. "Company A" on
 * port 3306 and "Company B" on port 3307, each with its own data directory.
 * Persisted as part of [MariaDB4jSettings.State.profiles]; plain vars so the
 * IntelliJ XML serializer can round-trip it.
 */
class InstanceProfile {
    var id: String = UUID.randomUUID().toString()
    var name: String = "Instance"
    var port: Int = 3306
    var databaseName: String = "test"
    var characterSet: String = "utf8mb4"

    /** Empty = default location (legacy path for Default, instances/<slug> otherwise). */
    var customDataDir: String = ""

    /** InnoDB buffer pool cap in MB (the main per-instance memory knob). */
    var memoryLimitMb: Int = 256

    var maxConnections: Int = 100

    /** LIGHT / NORMAL / CUSTOM; LIGHT and NORMAL preset memory/connections. */
    var preset: String = PRESET_NORMAL

    var autoStart: Boolean = false

    /** Auto-stop after this many idle minutes; 0 = disabled. */
    var idleStopMinutes: Int = 0

    fun copyProfile(): InstanceProfile {
        val copy = InstanceProfile()
        copy.id = id
        copy.name = name
        copy.port = port
        copy.databaseName = databaseName
        copy.characterSet = characterSet
        copy.customDataDir = customDataDir
        copy.memoryLimitMb = memoryLimitMb
        copy.maxConnections = maxConnections
        copy.preset = preset
        copy.autoStart = autoStart
        copy.idleStopMinutes = idleStopMinutes
        return copy
    }

    companion object {
        const val PRESET_LIGHT = "LIGHT"
        const val PRESET_NORMAL = "NORMAL"
        const val PRESET_CUSTOM = "CUSTOM"
        val PRESETS = listOf(PRESET_LIGHT, PRESET_NORMAL, PRESET_CUSTOM)

        const val DEFAULT_ID = "default"

        /** Preset resource defaults: preset -> (memoryLimitMb, maxConnections). */
        fun presetDefaults(preset: String): Pair<Int, Int>? = when (preset) {
            PRESET_LIGHT -> 64 to 20
            PRESET_NORMAL -> 256 to 100
            else -> null
        }

        /** Filesystem-safe slug used for the default per-instance directories. */
        fun slug(name: String): String {
            val slug = name.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
            return slug.ifEmpty { "instance" }
        }
    }
}
