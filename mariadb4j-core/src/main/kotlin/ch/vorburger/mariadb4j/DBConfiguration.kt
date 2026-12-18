package ch.vorburger.mariadb4j

import ch.vorburger.exec.ManagedProcessListener
import java.io.File

interface DBConfiguration {
    val port: Int
    val socket: String?
    val binariesClassPathLocation: String?
    val baseDir: File
    val libDir: File
    val dataDir: File
    val tmpDir: File
    val isDeletingTemporaryBaseAndDataDirsOnShutdown: Boolean
    val isWindows: Boolean
    val args: List<String>
    val osLibraryEnvironmentVarName: String
    val processListener: ManagedProcessListener?
    val isSecurityDisabled: Boolean
    val defaultCharacterSet: String?

    fun getURL(dbName: String): String
    fun getExecutable(executable: Executable): File

    enum class Executable {
        InstallDB,
        Server,
        Client,
        Dump,
        PrintDefaults,
        Admin
    }

    class Impl(
        override val port: Int,
        override val socket: String?,
        override val binariesClassPathLocation: String?,
        override val baseDir: File,
        override val libDir: File,
        override val dataDir: File,
        override val tmpDir: File,
        override val isWindows: Boolean,
        override val args: List<String>,
        override val osLibraryEnvironmentVarName: String,
        override val isSecurityDisabled: Boolean,
        override val isDeletingTemporaryBaseAndDataDirsOnShutdown: Boolean,
        private val getURLFunction: (String) -> String,
        override val defaultCharacterSet: String?,
        private val executables: Map<Executable, () -> File>,
        override val processListener: ManagedProcessListener?
    ) : DBConfiguration {
        override fun getURL(dbName: String): String = getURLFunction(dbName)

        override fun getExecutable(executable: Executable): File {
            return executables[executable]?.invoke()
                ?: throw IllegalArgumentException(executable.name)
        }
    }
}
