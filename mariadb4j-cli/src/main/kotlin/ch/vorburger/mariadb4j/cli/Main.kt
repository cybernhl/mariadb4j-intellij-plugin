package ch.vorburger.mariadb4j.cli

import ch.vorburger.mariadb4j.core.BinaryDownloaderCore
import ch.vorburger.mariadb4j.core.InstanceEngine
import ch.vorburger.mariadb4j.core.NotifyLevel
import ch.vorburger.mariadb4j.intellij.InstanceProfile
import java.io.File
import java.util.Properties
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

/**
 * Headless CLI over :mariadb4j-core (batch 4). Hand-written argument
 * parsing on purpose: the surface is five commands and a dozen options,
 * so picocli would be a new dependency for little gain; --help below is
 * the contract.
 *
 * Commands:
 *   serve   start one instance in the foreground (Ctrl+C / SIGTERM stops)
 *   load    start, import SQL file(s)/folder(s), stop (or --keep-running)
 *   verify  start, report tables + key-table row counts, stop; exit code
 *           is non-zero when the database is empty or key tables missing
 *   query   run SQL (starts its own instance, or --existing to connect to
 *           an already-running server on --port)
 *   backup  start, dump the database, stop
 *
 * Exit codes: 0 success, 1 operation/verification failure, 2 usage error.
 */
object Main {
    private val HELP = """
        MariaDB4j headless CLI (embedded MariaDB ${BinaryDownloaderCore.VERSION}, no IDE needed)

        Usage:
          mariadb4j-cli <command> [options] [paths...]

        Commands:
          serve                 Start in foreground; prints JDBC URL; Ctrl+C stops cleanly
          load <sql...>         Start, import SQL file(s)/folder(s) in order, then stop
                                (--keep-running turns into serve after loading)
          verify                Start, print tables + key-table row counts, stop
                                exit 1 if empty or key tables are missing
          query --sql "<SQL>"   Run SQL and print batch-mode output
                                default: start own instance, query, stop
                                --existing: connect to a server already on --port
          backup                Start, dump database to a .sql file, stop

        Options (also settable via --config, command line wins):
          --port <n>            Port (default 3306; auto-switches with a message if taken)
          --db <name>           Database name (default test)
          --data-dir <path>     Data directory (default ./.mariadb4j/data)
          --charset <name>      Server charset (default utf8mb4; utf8/big5/latin1...)
          --memory <MB>         InnoDB buffer pool cap 16..8192 (default by preset)
          --max-connections <n> Max connections 10..1000 (default by preset)
          --preset <name>       LIGHT (64MB/20) | NORMAL (256MB/100) | CUSTOM
          --key-tables <a,b,c>  Verify key tables (default accounts,characters,etcitem,droplist)
          --sql <SQL>           SQL for query (repeatable for load: file/folder paths)
          --out <path>          Backup output file (default <data-dir>/../backups/<db>-<ts>.sql)
          --keep-running        load only: keep serving after import
          --existing            query only: do not start; connect to --port
          --config <path>       Profile config file (.properties or flat .json)
          --help                This help

        Config file example (mariadb4j.properties):
          port=3307
          db=lineage
          dataDir=./.mariadb4j/lineage-data
          charset=utf8mb4
          preset=LIGHT
          keyTables=accounts,characters,etcitem,droplist
        Flat JSON with the same keys also works:
          {"port": 3307, "db": "lineage", "preset": "LIGHT"}

        Examples:
          mariadb4j-cli serve --port 3306 --db lineage --data-dir ./.mariadb4j/data
          mariadb4j-cli load schema.sql seed/ --db lineage
          mariadb4j-cli verify --db lineage --key-tables accounts,characters
          mariadb4j-cli query --existing --port 3306 --db lineage --sql "SELECT COUNT(*) FROM accounts;"
          mariadb4j-cli backup --db lineage --out ./lineage-backup.sql

        First run downloads MariaDB binaries (~50-100MB) to ~/.mariadb4j/bin.
        JDBC: jdbc:mariadb://localhost:<port>/<db>  user root, empty password.
    """.trimIndent()

    @JvmStatic
    fun main(args: Array<String>) {
        exitProcess(run(args))
    }

    fun run(args: Array<String>): Int {
        if (args.isEmpty() || args[0] in listOf("--help", "-h", "help")) {
            println(HELP)
            return if (args.isEmpty()) 2 else 0
        }
        val command = args[0]
        if (command !in listOf("serve", "load", "verify", "query", "backup")) {
            System.err.println("Unknown command: $command\n")
            println(HELP)
            return 2
        }
        val options = try {
            Options.parse(args.drop(1))
        } catch (e: IllegalArgumentException) {
            System.err.println("Usage error: ${e.message}\nRun with --help for usage.")
            return 2
        }
        if (options.help) {
            println(HELP)
            return 0
        }

        val profile = options.toProfile()
        val engine = InstanceEngine(
            profilesProvider = { listOf(profile) },
            selectedProfileIdProvider = { profile.id },
            maxRunningProvider = { 1 },
            keyTablesProvider = { options.keyTables },
            dataDirResolver = { File(options.dataDir) },
            backupDirResolver = { File(File(options.dataDir).absoluteFile.parentFile, "backups") },
            binaryEnsurer = { onComplete, onError ->
                BinaryDownloaderCore.ensureBinaries(
                    progress = { text, _ -> println("[download] $text") },
                    onComplete = onComplete,
                    onError = onError
                )
            },
            listener = object : InstanceEngine.Listener {
                override fun onLog(profileId: String, line: String) = println(line)
                override fun onNotify(profile: InstanceProfile, message: String, level: NotifyLevel) {
                    println("[$level] $message")
                }
            }
        )

        return try {
            when (command) {
                "serve" -> serve(engine, profile)
                "load" -> load(engine, profile, options)
                "verify" -> verify(engine, profile)
                "query" -> query(engine, profile, options)
                "backup" -> backup(engine, profile, options)
                else -> 2
            }
        } catch (e: Exception) {
            System.err.println("ERROR: ${e.message}")
            runCatching { engine.stopBlocking(profile.id, 30_000) }
            1
        }
    }

    private fun serve(engine: InstanceEngine, profile: InstanceProfile): Int {
        engine.startBlocking(profile.id)
        val info = engine.getConnectionInfo(profile.id)
        println("MariaDB ${info.version} running: ${info.jdbcUrl} (user root, empty password)")
        println("Data dir: ${info.dataDir}")
        println("Press Ctrl+C to stop.")
        val latch = CountDownLatch(1)
        Runtime.getRuntime().addShutdownHook(Thread {
            println("Stopping...")
            runCatching { engine.stopBlocking(profile.id, 60_000) }
            latch.countDown()
        })
        latch.await()
        return 0
    }

    private fun load(engine: InstanceEngine, profile: InstanceProfile, options: Options): Int {
        val paths = (options.positionals + options.sqlPaths).map { File(it) }
        if (paths.isEmpty()) {
            System.err.println("Usage error: load needs at least one SQL file or folder path.")
            return 2
        }
        val missing = paths.filter { !it.exists() }
        if (missing.isNotEmpty()) {
            System.err.println("ERROR: path not found: ${missing.joinToString { it.path }}")
            return 1
        }
        val sqlFiles = engine.expandSqlFiles(paths)
        if (sqlFiles.isEmpty()) {
            System.err.println("ERROR: no .sql files found in: ${paths.joinToString { it.path }}")
            return 1
        }
        engine.startBlocking(profile.id)
        try {
            engine.loadSqlFilesBlocking(profile.id, sqlFiles) { index, total, name ->
                println("Load (${index + 1}/$total): $name")
            }
            println("Loaded ${sqlFiles.size} SQL file(s) into '${profile.databaseName}'.")
        } catch (e: Exception) {
            runCatching { engine.stopBlocking(profile.id, 30_000) }
            throw e
        }
        return if (options.keepRunning) {
            val info = engine.getConnectionInfo(profile.id)
            println("MariaDB ${info.version} running: ${info.jdbcUrl} (user root, empty password)")
            println("Press Ctrl+C to stop.")
            val latch = CountDownLatch(1)
            Runtime.getRuntime().addShutdownHook(Thread {
                println("Stopping...")
                runCatching { engine.stopBlocking(profile.id, 60_000) }
                latch.countDown()
            })
            latch.await()
            0
        } else {
            engine.stopBlocking(profile.id)
            0
        }
    }

    private fun verify(engine: InstanceEngine, profile: InstanceProfile): Int {
        engine.startBlocking(profile.id)
        try {
            val result = engine.verifyBlocking(profile.id)
            println(result.text)
            return if (result.tables.isNotEmpty() && result.missingKeyTables.isEmpty()) 0 else 1
        } finally {
            runCatching { engine.stopBlocking(profile.id, 30_000) }
        }
    }

    private fun query(engine: InstanceEngine, profile: InstanceProfile, options: Options): Int {
        val sql = options.sql ?: options.positionals.joinToString(" ").takeIf { it.isNotBlank() }
        if (sql.isNullOrBlank()) {
            System.err.println("Usage error: query needs --sql \"<SQL>\".")
            return 2
        }
        if (options.existing) {
            // Client binary lives in the downloaded distribution; fetch it
            // first if this machine has never run an instance.
            BinaryDownloaderCore.ensureBinariesBlocking { text, _ -> println("[download] $text") }
            val result = engine.queryExternalBlocking(profile.port, profile.databaseName, sql)
            if (result.output.isNotEmpty()) println(result.output)
            println("[exit ${result.exitCode} · ${result.elapsedMs} ms]")
            return if (result.exitCode == 0) 0 else 1
        }
        engine.startBlocking(profile.id)
        try {
            val result = engine.queryBlocking(profile.id, sql)
            if (result.output.isNotEmpty()) println(result.output)
            println("[exit ${result.exitCode} · ${result.elapsedMs} ms]")
            return if (result.exitCode == 0) 0 else 1
        } finally {
            runCatching { engine.stopBlocking(profile.id, 30_000) }
        }
    }

    private fun backup(engine: InstanceEngine, profile: InstanceProfile, options: Options): Int {
        engine.startBlocking(profile.id)
        try {
            val out = options.out?.let { File(it) }
            val file = engine.exportBackupBlocking(profile.id, out)
            println("Backup written: ${file.absolutePath} (${file.length()} bytes)")
            return 0
        } finally {
            runCatching { engine.stopBlocking(profile.id, 30_000) }
        }
    }

    class Options private constructor(
        val help: Boolean,
        val port: Int,
        val db: String,
        val dataDir: String,
        val charset: String,
        val memoryMb: Int,
        val maxConnections: Int,
        val preset: String,
        val keyTables: List<String>,
        val sql: String?,
        val sqlPaths: List<String>,
        val out: String?,
        val keepRunning: Boolean,
        val existing: Boolean,
        val positionals: List<String>
    ) {
        fun toProfile(): InstanceProfile {
            val profile = InstanceProfile()
            profile.id = InstanceProfile.DEFAULT_ID
            profile.name = "CLI"
            profile.port = port
            profile.databaseName = db
            profile.characterSet = charset
            profile.customDataDir = dataDir
            profile.memoryLimitMb = memoryMb
            profile.maxConnections = maxConnections
            profile.preset = preset
            return profile
        }

        companion object {
            fun parse(args: List<String>): Options {
                val values = mutableMapOf<String, String>()
                val sqlPaths = mutableListOf<String>()
                val positionals = mutableListOf<String>()
                var help = false
                var keepRunning = false
                var existing = false
                var configPath: String? = null

                var i = 0
                while (i < args.size) {
                    val arg = args[i]
                    fun nextValue(name: String): String {
                        if (i + 1 >= args.size) throw IllegalArgumentException("$name needs a value")
                        return args[++i]
                    }
                    when {
                        arg == "--help" || arg == "-h" -> help = true
                        arg == "--keep-running" -> keepRunning = true
                        arg == "--existing" -> existing = true
                        arg == "--config" -> configPath = nextValue(arg)
                        arg.startsWith("--config=") -> configPath = arg.substringAfter('=')
                        arg == "--sql" -> {
                            val v = nextValue(arg)
                            // For load, --sql names paths; for query it is SQL
                            // text. Keep both interpretations: store as sql
                            // and as a path candidate; commands pick.
                            values["sql"] = v
                            sqlPaths.add(v)
                        }
                        arg.startsWith("--") && arg.contains('=') -> {
                            values[arg.substringBefore('=').removePrefix("--")] = arg.substringAfter('=')
                        }
                        arg.startsWith("--") -> {
                            values[arg.removePrefix("--")] = nextValue(arg)
                        }
                        else -> positionals.add(arg)
                    }
                    i++
                }

                // Config file provides defaults; command line wins.
                val merged = mutableMapOf<String, String>()
                if (configPath != null) merged.putAll(readConfig(File(configPath)))
                merged.putAll(values)

                fun get(vararg keys: String): String? = keys.firstNotNullOfOrNull { merged[it] }
                fun intValue(name: String, raw: String?): Int? = raw?.let {
                    it.toIntOrNull() ?: throw IllegalArgumentException("--$name must be a number, got '$it'")
                }

                val preset = (get("preset") ?: InstanceProfile.PRESET_NORMAL).uppercase()
                if (preset !in InstanceProfile.PRESETS) {
                    throw IllegalArgumentException("--preset must be LIGHT, NORMAL or CUSTOM, got '$preset'")
                }
                val defaults = InstanceProfile.presetDefaults(preset) ?: (256 to 100)
                val port = intValue("port", get("port")) ?: 3306
                if (port !in 1..65535) throw IllegalArgumentException("--port must be 1..65535")
                val memory = intValue("memory", get("memory", "memoryLimitMb")) ?: defaults.first
                if (memory !in 16..8192) throw IllegalArgumentException("--memory must be 16..8192")
                val connections = intValue("max-connections", get("max-connections", "maxConnections"))
                    ?: defaults.second
                if (connections !in 10..1000) throw IllegalArgumentException("--max-connections must be 10..1000")
                val db = get("db", "databaseName") ?: "test"
                if (!db.matches(Regex("[A-Za-z0-9_$-]+"))) {
                    throw IllegalArgumentException("--db may only contain letters, digits, '_', '-' and '$'")
                }

                return Options(
                    help = help,
                    port = port,
                    db = db,
                    dataDir = get("data-dir", "dataDir") ?: ".mariadb4j/data",
                    charset = get("charset", "characterSet") ?: "utf8mb4",
                    memoryMb = memory,
                    maxConnections = connections,
                    preset = preset,
                    keyTables = (get("key-tables", "keyTables")
                        ?: "accounts,characters,etcitem,droplist")
                        .split(',').map { it.trim() }.filter { it.isNotEmpty() },
                    sql = merged["sql"],
                    sqlPaths = sqlPaths,
                    out = get("out"),
                    keepRunning = keepRunning,
                    existing = existing,
                    positionals = positionals
                )
            }

            private fun readConfig(file: File): Map<String, String> {
                if (!file.isFile) throw IllegalArgumentException("Config file not found: ${file.path}")
                val text = file.readText(Charsets.UTF_8).trim()
                if (text.startsWith("{")) {
                    // Flat JSON object: string/number/boolean values only.
                    val result = mutableMapOf<String, String>()
                    val pattern = Regex(""""([^"]+)"\s*:\s*("(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?|true|false)""")
                    for (match in pattern.findAll(text)) {
                        val raw = match.groupValues[2]
                        result[match.groupValues[1]] =
                            if (raw.startsWith("\"")) raw.substring(1, raw.length - 1)
                                .replace("\\\"", "\"").replace("\\\\", "\\")
                            else raw
                    }
                    if (result.isEmpty()) {
                        throw IllegalArgumentException("Could not parse JSON config (flat object expected): ${file.path}")
                    }
                    return result
                }
                val props = Properties()
                file.inputStream().use { props.load(it) }
                return props.stringPropertyNames().associateWith { props.getProperty(it).trim() }
            }
        }
    }
}

fun main(args: Array<String>) {
    Main.main(args)
}
