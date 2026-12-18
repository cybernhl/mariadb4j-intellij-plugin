package ch.vorburger.mariadb4j

import ch.vorburger.exec.ManagedProcess
import ch.vorburger.exec.ManagedProcessBuilder
import ch.vorburger.exec.ManagedProcessException
import ch.vorburger.exec.ManagedProcessListener
import ch.vorburger.mariadb4j.DBConfiguration.Executable
import org.slf4j.LoggerFactory
import java.io.*
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

open class DB(val configuration: DBConfiguration) {

    /**
     * Per-instance sink for mariadbd/client/dump output lines. Set before
     * [start] (or pass via [newEmbeddedDB] overload so install output is
     * captured too). Each instance has its own, so multi-instance logs
     * never mix; see [MariaDBOutputStreamLogDispatcher].
     */
    @Volatile
    var outputLineListener: ((String) -> Unit)? = null

    private fun newLogDispatcher(): MariaDBOutputStreamLogDispatcher =
        MariaDBOutputStreamLogDispatcher(outputLineListener)

    private val logger = LoggerFactory.getLogger(DB::class.java)

    private lateinit var baseDir: File
    private lateinit var libDir: File
    private lateinit var dataDir: File
    private lateinit var tmpDir: File
    private var mysqldProcess: ManagedProcess? = null

    protected var dbStartMaxWaitInMS = 30000

    companion object {
        @JvmStatic
        @Throws(ManagedProcessException::class)
        fun newEmbeddedDB(config: DBConfiguration): DB = newEmbeddedDB(config, null)

        @JvmStatic
        @Throws(ManagedProcessException::class)
        fun newEmbeddedDB(config: DBConfiguration, outputLineListener: ((String) -> Unit)?): DB {
            val db = DB(config)
            db.outputLineListener = outputLineListener
            db.prepareDirectories()
            try {
                val dataPath = config.dataDir.toPath()
                if (dataPath.isDirectory()) {
                    if (dataPath.listDirectoryEntries().isEmpty()) {
                        db.unpackEmbeddedDb()
                        db.install()
                    }
                }
            } catch (e: IOException) {
                throw ManagedProcessException(e.message ?: "Unknown error", e)
            }
            return db
        }

        @JvmStatic
        @Throws(ManagedProcessException::class)
        fun newEmbeddedDB(port: Int): DB {
            val config = DBConfigurationBuilder.newBuilder()
            config.setPort(port)
            return newEmbeddedDB(config.build())
        }
    }

    @Throws(ManagedProcessException::class, IOException::class)
    protected open fun createDBInstallProcess(): ManagedProcess {
        logger.info("Installing a new embedded database to: $baseDir")
        val installDbCmdFile = configuration.getExecutable(Executable.InstallDB)
        val builder = ManagedProcessBuilder(installDbCmdFile)
        builder.setOutputStreamLogDispatcher(newLogDispatcher())
        builder.environment[configuration.osLibraryEnvironmentVarName] = libDir.absolutePath
        builder.setWorkingDirectory(baseDir)
        if (!configuration.isWindows) {
            builder.addFileArgument("--datadir", dataDir)
            builder.addFileArgument("--basedir", baseDir)
            builder.addArgument("--no-defaults")
            builder.addArgument("--force")
            builder.addArgument("--skip-name-resolve")
        } else {
            builder.addFileArgument("--datadir", dataDir.canonicalFile)
        }
        return builder.build()
    }

    @Synchronized
    @Throws(ManagedProcessException::class)
    protected open fun install() {
        try {
            val mysqlInstallProcess = createDBInstallProcess()
            mysqlInstallProcess.start()
            mysqlInstallProcess.waitForExit()
        } catch (e: Exception) {
            throw ManagedProcessException("An error occurred while installing the database", e)
        }
        logger.info("Installation complete.")
    }

    @Synchronized
    @Throws(ManagedProcessException::class)
    open fun start() {
        logger.info("Starting up the database...")
        try {
            mysqldProcess = startPreparation()
            val ready = mysqldProcess!!.startAndWaitForConsoleMessageMaxMs(
                getReadyForConnectionsTag(),
                dbStartMaxWaitInMS.toLong()
            )
            if (!ready) {
                if (mysqldProcess?.isAlive == true) mysqldProcess?.destroy()
                throw ManagedProcessException(
                    "Database does not seem to have started up correctly? Magic string not seen in " +
                            "$dbStartMaxWaitInMS ms: ${getReadyForConnectionsTag()}${mysqldProcess?.lastConsoleLines}"
                )
            }
        } catch (e: Exception) {
            logger.error("failed to start mysqld", e)
            throw ManagedProcessException("An error occurred while starting the database", e)
        }
        logger.info("Database startup complete.")
    }

    protected open fun getReadyForConnectionsTag(): String = ": ready for connections."

    @Throws(ManagedProcessException::class, IOException::class)
    @Synchronized
    internal fun startPreparation(): ManagedProcess {
        val builder = ManagedProcessBuilder(configuration.getExecutable(Executable.Server))
        builder.setOutputStreamLogDispatcher(newLogDispatcher())
        builder.environment[configuration.osLibraryEnvironmentVarName] = libDir.absolutePath
        builder.addArgument("--no-defaults")
        builder.addArgument("--console")
        if (configuration.isSecurityDisabled) {
            builder.addArgument("--skip-grant-tables")
        }
        if (!hasArgument("--max_allowed_packet")) {
            builder.addArgument("--max_allowed_packet=64M")
        }
        builder.addFileArgument("--basedir", baseDir).setWorkingDirectory(baseDir)
        if (!configuration.isWindows) {
            builder.addFileArgument("--datadir", dataDir)
            builder.addFileArgument("--tmpdir", tmpDir)
        } else {
            builder.addFileArgument("--datadir", dataDir.canonicalFile)
            builder.addFileArgument("--tmpdir", tmpDir.canonicalFile)
        }
        addPortAndMaybeSocketArguments(builder)
        for (arg in configuration.args) {
            builder.addArgument(arg)
        }
        val defaultCharset = configuration.defaultCharacterSet
        if (defaultCharset?.trim()?.isNotEmpty() == true) {
            builder.addArgument("--character-set-server=", defaultCharset)
        }
        cleanupOnExit()
        builder.setDestroyOnShutdown(false)
        logger.info("mysqld executable: ${builder.executable}")
        return builder.build()
    }

    protected open fun hasArgument(argumentName: String): Boolean {
        return configuration.args.any { it.startsWith(argumentName) }
    }

    @Throws(IOException::class)
    protected open fun addPortAndMaybeSocketArguments(builder: ManagedProcessBuilder) {
        builder.addArgument("--port=${configuration.port}")
        if (!configuration.isWindows) {
            builder.addFileArgument("--socket", absoluteSocketFile)
        }
    }

    @Throws(IOException::class)
    protected open fun addSocketOrPortArgument(builder: ManagedProcessBuilder) {
        if (!configuration.isWindows) {
            builder.addFileArgument("--socket", absoluteSocketFile)
        } else {
            builder.addArgument("--port=${configuration.port}")
        }
    }

    protected val absoluteSocketFile: File
        get() {
            val s = configuration.socket ?: throw IllegalStateException("Socket not configured")
            return File(s).absoluteFile
        }

    @Throws(ManagedProcessException::class)
    open fun source(resource: String) = source(resource, null, null, null)

    @Throws(ManagedProcessException::class)
    open fun source(resource: InputStream) = source(resource, null, null, null)

    @Throws(ManagedProcessException::class)
    open fun source(resource: String, dbName: String?) = source(resource, null, null, dbName)

    @Throws(ManagedProcessException::class)
    open fun source(resource: InputStream, dbName: String?) = source(resource, null, null, dbName)

    @Throws(ManagedProcessException::class)
    open fun source(resource: InputStream, username: String?, password: String?, dbName: String?) {
        run("script file sourced from an InputStream", resource, username, password, dbName, false)
    }

    @Throws(ManagedProcessException::class)
    open fun source(resource: String, username: String?, password: String?, dbName: String?) {
        source(resource, username, password, dbName, false)
    }

    @Throws(ManagedProcessException::class)
    open fun source(resource: String, username: String?, password: String?, dbName: String?, force: Boolean) {
        javaClass.classLoader.getResourceAsStream(resource).use { from ->
            if (from == null) {
                throw IllegalArgumentException("Could not find script file on the classpath at: $resource")
            }
            run("script file sourced from the classpath at: $resource", from, username, password, dbName, force)
        }
    }

    @Throws(ManagedProcessException::class)
    open fun run(command: String, username: String?, password: String?, dbName: String?) {
        run(command, username, password, dbName, force = false, verbose = true)
    }

    @Throws(ManagedProcessException::class)
    open fun run(command: String) = run(command, null, null, null)

    @Throws(ManagedProcessException::class)
    open fun run(command: String, username: String?, password: String?) = run(command, username, password, null)

    @Throws(ManagedProcessException::class)
    open fun run(command: String, username: String?, password: String?, dbName: String?, force: Boolean) {
        run(command, username, password, dbName, force, true)
    }

    @Throws(ManagedProcessException::class)
    open fun run(command: String, username: String?, password: String?, dbName: String?, force: Boolean, verbose: Boolean) {
        command.byteInputStream().use { from ->
            val logInfoText = if (verbose) "command: $command" else "command (${command.length / 1024} KiB long)"
            run(logInfoText, from, username, password, dbName, force)
        }
    }

    @Throws(ManagedProcessException::class)
    protected open fun run(logInfoText: String, fromIS: InputStream?, username: String?, password: String?, dbName: String?, force: Boolean) {
        logger.info("Running a $logInfoText")
        try {
            val builder = ManagedProcessBuilder(configuration.getExecutable(Executable.Client))
            builder.setOutputStreamLogDispatcher(newLogDispatcher())
            builder.setWorkingDirectory(baseDir)
            builder.addArgument("--default-character-set=utf8")
            username?.takeIf { it.isNotEmpty() }?.let { builder.addArgument("-u", it) }
            password?.takeIf { it.isNotEmpty() }?.let { builder.addArgument("-p", it) }
            dbName?.takeIf { it.isNotEmpty() }?.let { builder.addArgument("-D", it) }
            if (force) builder.addArgument("-f")
            addSocketOrPortArgument(builder)
            fromIS?.let { builder.setInputStream(it) }
            configuration.processListener?.let { builder.setProcessListener(it) }
            configuration.defaultCharacterSet?.let { builder.addArgument("--default-character-set=", it) }

            val process = builder.build()
            process.start()
            process.waitForExit()
        } catch (e: Exception) {
            throw ManagedProcessException("An error occurred while running a $logInfoText", e)
        }
        logger.info("Successfully ran the $logInfoText")
    }

    @Throws(ManagedProcessException::class)
    open fun createDB(dbName: String) = run("create database if not exists `$dbName`;")

    @Throws(ManagedProcessException::class)
    open fun createDB(dbName: String, username: String?, password: String?) = run("create database if not exists `$dbName`;", username, password)

    protected open fun getOutputStreamLogDispatcher(exec: String): MariaDBOutputStreamLogDispatcher = newLogDispatcher()

    @Synchronized
    @Throws(ManagedProcessException::class)
    open fun stop() {
        mysqldProcess?.let {
            if (it.isAlive) {
                logger.debug("Stopping the database...")
                if (configuration.isWindows) {
                    shutdownGracefullyOnWindows()
                } else {
                    it.destroy()
                }
                logger.info("Database stopped.")
            } else {
                logger.debug("Database was already stopped.")
            }
        } ?: logger.debug("Database was already stopped.")
    }

    @Throws(ManagedProcessException::class)
    private fun shutdownGracefullyOnWindows() {
        val adminExe = configuration.getExecutable(Executable.Admin)
        if (adminExe.exists()) {
            try {
                val builder = ManagedProcessBuilder(adminExe)
                builder.setOutputStreamLogDispatcher(newLogDispatcher())
                builder.addArgument("--port=${configuration.port}")
                builder.addArgument("-h")
                builder.addArgument("127.0.0.1")
                builder.addArgument("shutdown")
                builder.addArgument("--wait-for-all-slaves")
                val adminProcess = builder.build()
                adminProcess.start()
                adminProcess.waitForExit()
                mysqldProcess?.waitForExitMaxMsOrDestroy(dbStartMaxWaitInMS.toLong())
                return
            } catch (e: Exception) {
                logger.warn("Graceful shutdown via mysqladmin failed, falling back to destroy()", e)
            }
        } else {
            logger.debug("mysqladmin not found at $adminExe, falling back to destroy()")
        }
        mysqldProcess?.takeIf { it.isAlive }?.destroy()
    }

    protected open fun unpackEmbeddedDb() {
        val location = configuration.binariesClassPathLocation ?: run {
            logger.info("Not unpacking any embedded database (as BinariesClassPathLocation configuration is null)")
            return
        }
        try {
            Util.extractFromClasspathToFile(location, baseDir)
            if (!configuration.isWindows) {
                Util.forceExecutable(configuration.getExecutable(Executable.PrintDefaults))
                Util.forceExecutable(configuration.getExecutable(Executable.InstallDB))
                Util.forceExecutable(configuration.getExecutable(Executable.Server))
                Util.forceExecutable(configuration.getExecutable(Executable.Dump))
                Util.forceExecutable(configuration.getExecutable(Executable.Client))
                Util.forceExecutable(configuration.getExecutable(Executable.Admin))
            }
        } catch (e: IOException) {
            throw RuntimeException("Error unpacking embedded DB", e)
        }
    }

    @Throws(ManagedProcessException::class)
    protected open fun prepareDirectories() {
        baseDir = Util.getDirectory(configuration.baseDir)
        libDir = Util.getDirectory(configuration.libDir)
        tmpDir = Util.getDirectory(configuration.tmpDir)
        try {
            val dataDirPath = configuration.dataDir
            if (Util.isTemporaryDirectory(dataDirPath)) {
                deleteDirectory(dataDirPath)
            }
            dataDir = Util.getDirectory(dataDirPath)
        } catch (e: Exception) {
            throw ManagedProcessException("An error occurred while preparing the data directory", e)
        }
    }

    @Throws(IOException::class)
    private fun deleteDirectory(directory: File) {
        if (directory.exists()) {
            Files.walkFileTree(directory.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }

    protected open fun cleanupOnExit() {
        val threadName = "Shutdown Hook Deletion Thread for Temporary DB $dataDir"
        Runtime.getRuntime().addShutdownHook(
            DBShutdownHook(
                threadName,
                this,
                { mysqldProcess },
                { baseDir },
                { tmpDir },
                { dataDir },
                configuration
            )
        )
    }

    @Throws(IOException::class, ManagedProcessException::class)
    open fun dumpXML(outputFile: File, dbName: String, user: String?, password: String?): ManagedProcess {
        return dump(outputFile, listOf(dbName), compactDump = true, lockTables = true, asXml = true, user = user, password = password)
    }

    @Throws(IOException::class, ManagedProcessException::class)
    open fun dumpSQL(outputFile: File, dbName: String, user: String?, password: String?): ManagedProcess {
        return dump(outputFile, listOf(dbName), compactDump = true, lockTables = true, asXml = false, user = user, password = password)
    }

    @Throws(ManagedProcessException::class, IOException::class)
    protected open fun dump(
        outputFile: File,
        dbNamesToDump: List<String>,
        compactDump: Boolean,
        lockTables: Boolean,
        asXml: Boolean,
        user: String?,
        password: String?
    ): ManagedProcess {
        val builder = ManagedProcessBuilder(configuration.getExecutable(Executable.Dump))
        val outputStream = BufferedOutputStream(FileOutputStream(outputFile))
        builder.addStdOut(outputStream)
        builder.setOutputStreamLogDispatcher(newLogDispatcher())
        builder.addArgument("--port=${configuration.port}")
        if (!configuration.isWindows) {
            builder.addFileArgument("--socket", absoluteSocketFile)
        }
        if (lockTables) {
            builder.addArgument("--flush-logs")
            builder.addArgument("--lock-tables")
        }
        if (compactDump) builder.addArgument("--compact")
        if (asXml) builder.addArgument("--xml")
        user?.takeIf { it.trim().isNotEmpty() }?.let {
            builder.addArgument("-u")
            builder.addArgument(it)
            password?.takeIf { it.trim().isNotEmpty() }?.let { p ->
                builder.addArgument("-p$p")
            }
        }
        builder.addArgument(dbNamesToDump.joinToString(" "))
        builder.setDestroyOnShutdown(true)
        builder.setProcessListener(object : ManagedProcessListener {
            override fun onProcessComplete(i: Int) = closeOutputStream()
            override fun onProcessFailed(i: Int, throwable: Throwable) = closeOutputStream()

            private fun closeOutputStream() {
                try {
                    outputStream.close()
                } catch (exception: IOException) {
                    logger.error("Problem while trying to close the stream to the file containing the DB dump", exception)
                }
            }
        })
        return builder.build()
    }
}
