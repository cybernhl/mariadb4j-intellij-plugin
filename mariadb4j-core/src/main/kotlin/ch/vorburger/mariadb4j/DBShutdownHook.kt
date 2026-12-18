package ch.vorburger.mariadb4j

import ch.vorburger.exec.ManagedProcess
import ch.vorburger.exec.ManagedProcessException
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.nio.file.*
import java.nio.file.attribute.*
import kotlin.io.path.*

internal class DBShutdownHook(
    threadName: String,
    private val db: DB,
    private val mysqldProcessSupplier: () -> ManagedProcess?,
    private val baseDirSupplier: () -> File,
    private val tmpDirSupplier: () -> File,
    private val dataDirSupplier: () -> File,
    private val configuration: DBConfiguration
) : Thread(threadName), FileVisitor<Path> {

    private val logger = LoggerFactory.getLogger(DB::class.java)
    private val linkOptions = emptyArray<LinkOption>()

    override fun run() {
        val mysqldProcess = mysqldProcessSupplier()
        try {
            if (mysqldProcess?.isAlive == true) {
                logger.info("cleanupOnExit() ShutdownHook now stopping database")
                db.stop()
            }
        } catch (e: ManagedProcessException) {
            logger.warn("cleanupOnExit() ShutdownHook: An error occurred while stopping the database", e)
        }

        val dataDir = dataDirSupplier()
        if (dataDir.exists() &&
            configuration.isDeletingTemporaryBaseAndDataDirsOnShutdown &&
            Util.isTemporaryDirectory(dataDir.absoluteFile)
        ) {
            logger.info("cleanupOnExit() ShutdownHook quietly deleting temporary DB data directory: $dataDir")
            deleteQuietly(dataDir)
        }
        val baseDir = baseDirSupplier()
        if (baseDir.exists() &&
            configuration.isDeletingTemporaryBaseAndDataDirsOnShutdown &&
            Util.isTemporaryDirectory(baseDir.absoluteFile)
        ) {
            logger.info("cleanupOnExit() ShutdownHook quietly deleting temporary DB base directory: $baseDir")
            deleteQuietly(baseDir)
        }
        val tmpDir = tmpDirSupplier()
        if (tmpDir.exists() && Util.isTemporaryDirectory(tmpDir.absoluteFile)) {
            logger.info("cleanupOnExit() ShutdownHook quietly deleting temporary DB tmp directory: $tmpDir")
            deleteQuietly(tmpDir)
        }
    }

    private fun deleteQuietly(file: File): Boolean {
        try {
            if (file.isDirectory) {
                cleanDirectory(file)
            }
        } catch (ignore: Exception) {}

        return try {
            file.delete()
        } catch (ignore: Exception) {
            false
        }
    }

    @Throws(IOException::class)
    private fun cleanDirectory(directory: File) {
        val files = directory.listFiles() ?: throw IOException("Unknown I/O error listing contents of directory: $directory")
        val causeList = mutableListOf<Exception>()
        for (file in files) {
            try {
                forceDelete(file)
            } catch (exception: IOException) {
                causeList.add(exception)
            }
        }
        if (causeList.isNotEmpty()) {
            val ioException = IOException(directory.toString())
            causeList.forEach { ioException.addSuppressed(it) }
            throw ioException
        }
    }

    @Throws(IOException::class)
    private fun forceDelete(file: File) {
        try {
            delete(file.toPath())
        } catch (exception: IOException) {
            throw IOException("Cannot delete file: $file", exception)
        }
    }

    @Throws(IOException::class)
    private fun delete(path: Path) {
        if (path.isDirectory(*linkOptions)) {
            deleteDirectory(path)
        } else {
            deleteFile(path)
        }
    }

    @Throws(IOException::class)
    private fun deleteDirectory(directory: Path) {
        Files.walkFileTree(directory, this)
    }

    @Throws(IOException::class)
    private fun deleteFile(path: Path) {
        if (path.isDirectory(*linkOptions)) {
            throw NoSuchFileException(path.toString())
        }
        if (path.exists(*linkOptions)) {
            setReadOnly(path, false)
        }
        path.deleteIfExists()
    }

    @Throws(IOException::class)
    private fun setReadOnly(path: Path, readOnly: Boolean): Path {
        val causeList = mutableListOf<Exception>()
        val dosView = Files.getFileAttributeView(path, DosFileAttributeView::class.java, *linkOptions)
        if (dosView != null) {
            try {
                dosView.setReadOnly(readOnly)
                return path
            } catch (exception: IOException) {
                causeList.add(exception)
            }
        }

        val posixView = Files.getFileAttributeView(path, PosixFileAttributeView::class.java, *linkOptions)
        if (posixView != null) {
            val permissions = posixView.readAttributes().permissions()
            permissions.remove(PosixFilePermission.OWNER_WRITE)
            permissions.remove(PosixFilePermission.GROUP_WRITE)
            permissions.remove(PosixFilePermission.OTHERS_WRITE)
            try {
                Files.setPosixFilePermissions(path, permissions)
                return path
            } catch (exception: IOException) {
                causeList.add(exception)
            }
        }

        if (causeList.isNotEmpty()) {
            val ioException = IOException(path.toString())
            causeList.forEach { ioException.addSuppressed(it) }
            throw ioException
        }
        throw IOException("No DosFileAttributeView or PosixFileAttributeView for '$path'")
    }

    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult = FileVisitResult.CONTINUE

    @Throws(IOException::class)
    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
        if (file.exists(*linkOptions)) {
            setReadOnly(file, false)
            file.deleteIfExists()
        }
        if (file.isSymbolicLink()) {
            try {
                file.deleteExisting()
            } catch (ignore: NoSuchFileException) {}
        }
        return FileVisitResult.CONTINUE
    }

    @Throws(IOException::class)
    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
        throw exc
    }

    @Throws(IOException::class)
    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
        Files.newDirectoryStream(dir).use { stream ->
            if (!stream.iterator().hasNext()) {
                Files.deleteIfExists(dir)
            }
        }
        if (exc != null) throw exc
        return FileVisitResult.CONTINUE
    }
}
