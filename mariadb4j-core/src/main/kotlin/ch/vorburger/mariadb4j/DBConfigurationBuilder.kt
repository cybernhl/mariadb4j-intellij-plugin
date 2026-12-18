package ch.vorburger.mariadb4j

import ch.vorburger.exec.ManagedProcessListener
import ch.vorburger.mariadb4j.DBConfiguration.Executable
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.util.*

open class DBConfigurationBuilder {

    private var _osDirectoryName: String = when (Platform.get()) {
        Platform.OS.LINUX -> LINUX
        Platform.OS.MAC -> OSX
        Platform.OS.WINDOWS -> WINX64
    }

    private var _baseDir: File = File(System.getProperty("java.io.tmpdir") + "/MariaDB4j/base")
    private var _libDir: File? = null
    private var _dataDir: File = File(System.getProperty("java.io.tmpdir") + DEFAULT_DATA_DIR)
    private var _tmpDir: File = File(System.getProperty("java.io.tmpdir") + DEFAULT_TMP_DIR)
    private var _socket: String? = null
    private var _port: Int = 0
    private var _isDeletingTemporaryBaseAndDataDirsOnShutdown: Boolean = true
    private var _isUnpackingFromClasspath: Boolean = true
    private val _args: MutableList<String> = mutableListOf()
    private var _isSecurityDisabled: Boolean = true
    private var _frozen: Boolean = false
    private var _listener: ManagedProcessListener? = null
    private var _defaultCharacterSet: String? = null
    private var _executables: MutableMap<Executable, () -> File> = mutableMapOf()
    private var _databaseVersion: String? = null

    companion object {
        const val WINX64 = "winx64"
        const val LINUX = "linux"
        const val OSX = "osx"
        private const val DEFAULT_DATA_DIR = "/data"
        private const val DEFAULT_TMP_DIR = "/tmp"

        @JvmStatic
        fun newBuilder(): DBConfigurationBuilder = DBConfigurationBuilder()
    }

    protected fun checkIfFrozen(setterName: String) {
        if (_frozen) {
            throw IllegalStateException("cannot $setterName() anymore after build()")
        }
    }

    fun getBaseDir(): File = _baseDir

    fun path(): String = "MariaDB4j/${UUID.randomUUID()}-$_port/"

    fun setBaseDir(baseDir: File): DBConfigurationBuilder {
        checkIfFrozen("setBaseDir")
        this._baseDir = baseDir
        return this
    }

    fun getLibDir(): File {
        if (_libDir == null) {
            _libDir = File("$_baseDir/libs")
        }
        return _libDir!!
    }

    fun setLibDir(libDir: File): DBConfigurationBuilder {
        checkIfFrozen("setLibDir")
        this._libDir = libDir
        return this
    }

    fun getDataDir(): File = _dataDir

    fun setDataDir(dataDir: File): DBConfigurationBuilder {
        checkIfFrozen("setDataDir")
        this._dataDir = dataDir
        return this
    }

    fun getTmpDir(): File = _tmpDir

    fun setTmpDir(tmpDir: String?): DBConfigurationBuilder {
        checkIfFrozen("setTmpDir")
        this._tmpDir = File(tmpDir ?: (System.getProperty("java.io.tmpdir") + File.separator + path() + DEFAULT_TMP_DIR))
        return this
    }

    fun getPort(): Int = _port

    fun setPort(port: Int): DBConfigurationBuilder {
        checkIfFrozen("setPort")
        this._port = port
        return this
    }

    fun setProcessListener(listener: ManagedProcessListener?): DBConfigurationBuilder {
        this._listener = listener
        return this
    }

    fun getProcessListener(): ManagedProcessListener? = _listener

    fun isDeletingTemporaryBaseAndDataDirsOnShutdown(): Boolean = _isDeletingTemporaryBaseAndDataDirsOnShutdown

    fun setDeletingTemporaryBaseAndDataDirsOnShutdown(doDelete: Boolean): DBConfigurationBuilder {
        checkIfFrozen("keepsDataAndBaseDir")
        _isDeletingTemporaryBaseAndDataDirsOnShutdown = doDelete
        return this
    }

    protected fun detectFreePort(): Int {
        return try {
            ServerSocket(0).use { ss ->
                ss.reuseAddress = true
                ss.localPort.also { _port = it }
            }
        } catch (e: IOException) {
            throw RuntimeException(e)
        }
    }

    fun getSocket(): String? = _socket

    fun setSocket(socket: String?): DBConfigurationBuilder {
        checkIfFrozen("setSocket")
        this._socket = socket
        return this
    }

    fun build(): DBConfiguration {
        _frozen = true
        return DBConfiguration.Impl(
            _getPort(),
            _getSocket(),
            _getBinariesClassPathLocation(),
            getBaseDir(),
            getLibDir(),
            _getDataDir(),
            _getTmpDir(),
            isWindows(),
            _getArgs(),
            _getOSLibraryEnvironmentVarName(),
            isSecurityDisabled(),
            isDeletingTemporaryBaseAndDataDirsOnShutdown(),
            { dbName -> getURL(dbName) },
            _defaultCharacterSet,
            _getExecutables(),
            getProcessListener()
        )
    }

    fun setSecurityDisabled(isSecurityDisabled: Boolean): DBConfigurationBuilder {
        checkIfFrozen("setSecurityDisabled")
        this._isSecurityDisabled = isSecurityDisabled
        return this
    }

    fun isSecurityDisabled(): Boolean = _isSecurityDisabled

    fun addArg(arg: String): DBConfigurationBuilder {
        checkIfFrozen("addArg")
        _args.add(arg)
        return this
    }

    protected fun _getDataDir(): File {
        val defaultDataFile = File(System.getProperty("java.io.tmpdir"), DEFAULT_DATA_DIR)
        return if (_dataDir == defaultDataFile) {
            File(System.getProperty("java.io.tmpdir") + File.separator + DEFAULT_DATA_DIR + File.separator + _getPort())
        } else _dataDir
    }

    protected fun _getTmpDir(): File {
        val defaultTmpFile = File(System.getProperty("java.io.tmpdir"), DEFAULT_TMP_DIR)
        return if (_tmpDir == defaultTmpFile) {
            File(System.getProperty("java.io.tmpdir") + File.separator + DEFAULT_TMP_DIR + File.separator + getPort())
        } else _tmpDir
    }

    protected fun _getPort(): Int {
        var p = getPort()
        if (p == 0) {
            p = detectFreePort()
        }
        return p
    }

    protected fun _getSocket(): String {
        var s = getSocket()
        if (s == null) {
            val portStr = _getPort().toString()
            s = System.getProperty("java.io.tmpdir") + "/MariaDB4j." + portStr + ".sock"
        }
        return s
    }

    fun getDatabaseVersion(): String? = _databaseVersion

    fun setDatabaseVersion(databaseVersion: String?): DBConfigurationBuilder {
        checkIfFrozen("setDatabaseVersion")
        this._databaseVersion = databaseVersion
        return this
    }

    protected fun _getDatabaseVersion(): String {
        return _databaseVersion ?: when (getOS()) {
            WINX64 -> "mariadb-11.8.6"
            OSX, LINUX -> "mariadb-11.4.5"
            else -> throw IllegalStateException("OS not directly supported: ${System.getProperty("os.version")}")
        }
    }

    protected fun getBinariesClassPathLocation(): String {
        return buildString {
            append("ch/vorburger/mariadb4j")
            append("/").append(_getDatabaseVersion()).append("/")
            append(getOS())
        }
    }

    fun setOS(osDirectoryName: String): DBConfigurationBuilder {
        checkIfFrozen("setOS")
        this._osDirectoryName = osDirectoryName
        return this
    }

    fun getOS(): String = _osDirectoryName

    protected fun _getOSLibraryEnvironmentVarName(): String = when (Platform.get()) {
        Platform.OS.LINUX -> "LD_LIBRARY_PATH"
        Platform.OS.MAC -> "DYLD_FALLBACK_LIBRARY_PATH"
        Platform.OS.WINDOWS -> "PATH"
    }

    protected fun _getBinariesClassPathLocation(): String? {
        return if (isUnpackingFromClasspath()) getBinariesClassPathLocation() else null
    }

    fun isUnpackingFromClasspath(): Boolean = _isUnpackingFromClasspath

    fun setUnpackingFromClasspath(isUnpackingFromClasspath: Boolean): DBConfigurationBuilder {
        checkIfFrozen("setUnpackingFromClasspath")
        this._isUnpackingFromClasspath = isUnpackingFromClasspath
        return this
    }

    fun getURL(databaseName: String): String = "jdbc:mariadb://localhost:${getPort()}/$databaseName"

    fun _getArgs(): List<String> = _args

    fun setDefaultCharacterSet(defaultCharacterSet: String?): DBConfigurationBuilder {
        checkIfFrozen("setDefaultCharacterSet")
        this._defaultCharacterSet = defaultCharacterSet
        return this
    }

    fun getDefaultCharacterSet(): String? = _defaultCharacterSet

    fun setExecutable(executable: Executable, path: String): DBConfigurationBuilder {
        checkIfFrozen("setExecutable")
        _executables[executable] = { File(path) }
        return this
    }

    fun setExecutable(executable: Executable, pathSupplier: () -> File): DBConfigurationBuilder {
        checkIfFrozen("setExecutable")
        _executables[executable] = pathSupplier
        return this
    }

    protected fun _getExecutables(): Map<Executable, () -> File> {
        _executables.putIfAbsent(Executable.PrintDefaults) { File(_baseDir, "bin/my_print_defaults" + getExtension()) }
        _executables.putIfAbsent(Executable.Dump) {
            if (isWindows()) File(_baseDir, "bin/mysqldump.exe") else File(_baseDir, "bin/mariadb-dump")
        }
        _executables.putIfAbsent(Executable.Admin) {
            if (isWindows()) File(_baseDir, "bin/mysqladmin.exe") else File(_baseDir, "bin/mariadb-admin")
        }

        val name = if (isWindows()) "mysql" else "mariadb"
        _executables.putIfAbsent(Executable.Server) { File(_baseDir, "bin/${name}d" + getExtension()) }
        _executables.putIfAbsent(Executable.Client) { File(_baseDir, "bin/$name" + getExtension()) }
        _executables.putIfAbsent(Executable.InstallDB) {
            var bin = File(_baseDir, "bin/mariadb-install-db" + getExtension())
            if (bin.exists()) return@putIfAbsent bin

            bin = File(_baseDir, "bin/mysql_install_db" + getExtension())
            if (bin.exists()) return@putIfAbsent bin

            bin = File(_baseDir, "scripts/$name-install-db" + getExtension())
            if (bin.exists()) return@putIfAbsent bin

            throw IllegalStateException("Could not find installDB tool...")
        }
        return _executables
    }

    fun getExecutable(executable: Executable): File = _getExecutables()[executable]!!.invoke()

    fun isWindows(): Boolean = Platform.get() == Platform.OS.WINDOWS

    fun isMacOS(): Boolean = Platform.get() == Platform.OS.MAC

    protected fun getExtension(): String = if (isWindows()) ".exe" else ""
}
