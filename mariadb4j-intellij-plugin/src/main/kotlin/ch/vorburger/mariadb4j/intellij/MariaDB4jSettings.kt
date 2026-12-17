package ch.vorburger.mariadb4j.intellij

import com.intellij.openapi.components.*
import com.intellij.openapi.project.Project
import java.util.UUID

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

@Service(Service.Level.PROJECT)
@State(name = "MariaDB4jSettings", storages = [Storage("mariadb4j.xml")])
class MariaDB4jSettings : PersistentStateComponent<MariaDB4jSettings.State> {

    class State {
        // --- Legacy single-instance settings (pre-multi-instance) ---
        // Kept for migration and downgrade compatibility: the Default
        // profile is created from these, and edits to Default are synced
        // back into them.
        var port: Int = 3306
        var autoStart: Boolean = false
        var autoStop: Boolean = true
        var databaseName: String = "test"

        /** Server default character set, applied on next start. */
        var characterSet: String = "utf8mb4"

        /** Empty = default <project>/.idea/mariadb4j/data. */
        var customDataDir: String = ""

        /** Comma-separated tables whose row counts Verify reports. */
        var keyTables: String = "accounts,characters,etcitem,droplist"

        /** Last path chosen in Load SQL (file or folder), for reopening there. */
        var lastSqlPath: String = ""

        // --- Multi-instance ---
        var profiles: MutableList<InstanceProfile> = mutableListOf()
        var selectedProfileId: String = ""

        /** Cap on simultaneously active (downloading/starting/running) instances. */
        var maxRunningInstances: Int = 3
    }

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    /**
     * Returns the profile list, migrating legacy single-instance settings
     * into a "Default" profile on first use. The Default profile keeps the
     * legacy data path (.idea/mariadb4j/data) so existing data (e.g. the
     * Lineage server schema) is never orphaned.
     */
    @Synchronized
    fun ensureProfiles(): List<InstanceProfile> {
        val state = myState
        if (state.profiles.isEmpty()) {
            val default = InstanceProfile()
            default.id = InstanceProfile.DEFAULT_ID
            default.name = "Default"
            default.port = state.port
            default.databaseName = state.databaseName
            default.characterSet = state.characterSet
            default.customDataDir = state.customDataDir
            default.autoStart = state.autoStart
            val (memory, connections) = InstanceProfile.presetDefaults(InstanceProfile.PRESET_NORMAL)!!
            default.memoryLimitMb = memory
            default.maxConnections = connections
            default.preset = InstanceProfile.PRESET_NORMAL
            state.profiles.add(default)
        }
        if (state.profiles.none { it.id == state.selectedProfileId }) {
            state.selectedProfileId = state.profiles.first().id
        }
        if (state.maxRunningInstances < 1) state.maxRunningInstances = 1
        return state.profiles.toList()
    }

    fun profileById(id: String): InstanceProfile? =
        ensureProfiles().firstOrNull { it.id == id }

    fun selectedProfile(): InstanceProfile {
        val profiles = ensureProfiles()
        return profiles.firstOrNull { it.id == myState.selectedProfileId } ?: profiles.first()
    }

    /** Mirrors Default-profile edits back into the legacy fields. */
    @Synchronized
    fun syncLegacyIfDefault(profile: InstanceProfile) {
        if (profile.id != InstanceProfile.DEFAULT_ID) return
        myState.port = profile.port
        myState.databaseName = profile.databaseName
        myState.characterSet = profile.characterSet
        myState.customDataDir = profile.customDataDir
        myState.autoStart = profile.autoStart
    }

    companion object {
        @JvmStatic
        fun getInstance(project: Project): MariaDB4jSettings = project.getService(MariaDB4jSettings::class.java)

        val CHARACTER_SETS = listOf("utf8mb4", "utf8", "big5", "latin1")
    }
}
