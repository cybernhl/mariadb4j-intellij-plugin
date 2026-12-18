package ch.vorburger.mariadb4j.core

import ch.vorburger.mariadb4j.intellij.BinaryUrlProvider
import ch.vorburger.mariadb4j.intellij.DependencyChecker
import ch.vorburger.mariadb4j.intellij.PlatformDetector
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.ZipInputStream

/**
 * Headless MariaDB binary management: downloads the MariaDB distribution
 * jar from Maven Central into ~/.mariadb4j/bin/<version>/<platformKey>,
 * extracts it, and fetches legacy OS dependencies on Linux when missing.
 *
 * This is the IntelliJ-free core of the plugin's BinaryDownloader; the
 * plugin wraps it in a background Task with a ProgressIndicator, the CLI
 * prints progress to stdout. Concurrent callers are serialized on a lock
 * so several instances starting at once share a single download (later
 * callers observe the finished result instead of extracting into the
 * same directory concurrently).
 */
object BinaryDownloaderCore {
    const val VERSION = "11.4.5"

    /** Progress callback: human-readable text plus 0.0..1.0 or null when indeterminate. */
    fun interface Progress {
        fun onProgress(text: String, fraction: Double?)
    }

    private val downloadLock = Any()

    fun platformKey(): String = PlatformDetector.getPlatformKey()

    fun binDir(): File =
        File(File(System.getProperty("user.home")), ".mariadb4j/bin/$VERSION/${platformKey()}")

    /** Directory holding downloaded OS dependency libraries. */
    fun libDir(): File = File(binDir(), "libs")

    fun binariesReady(): Boolean {
        val binDir = binDir()
        val binariesExist = binDir.exists() && binDir.list()?.isNotEmpty() == true
        if (!binariesExist) return false
        return DependencyChecker.checkMissingDependencies(File(binDir, "libs")).isEmpty()
    }

    /**
     * Async variant used by the instance engine. Exactly one of
     * [onComplete]/[onError] runs; when binaries already exist [onComplete]
     * runs synchronously on the caller's thread.
     */
    fun ensureBinaries(
        progress: Progress? = null,
        onComplete: () -> Unit,
        onError: (Exception) -> Unit
    ) {
        if (binariesReady()) {
            onComplete()
            return
        }
        Thread {
            try {
                ensureBinariesBlocking(progress)
                onComplete()
            } catch (e: Exception) {
                onError(e)
            }
        }.apply {
            isDaemon = true
            name = "MariaDB4j binary download"
            start()
        }
    }

    /** Blocking variant; serialized so concurrent first-starts download once. */
    fun ensureBinariesBlocking(progress: Progress? = null) {
        synchronized(downloadLock) {
            val platformKey = platformKey()
            val binDir = binDir()
            val libDir = File(binDir, "libs")
            val binariesExist = binDir.exists() && binDir.list()?.isNotEmpty() == true
            val missingDeps = DependencyChecker.checkMissingDependencies(libDir)
            if (binariesExist && missingDeps.isEmpty()) return

            binDir.mkdirs()
            libDir.mkdirs()

            if (!binariesExist) {
                val url = BinaryUrlProvider.getDownloadUrl(VERSION, platformKey)
                val downloadFile = File(binDir, "mariadb-binary.zip")
                progress?.onProgress("Downloading MariaDB $VERSION from Maven Central...", 0.0)
                download(url, downloadFile, progress)
                progress?.onProgress("Extracting binaries...", null)
                extractZip(downloadFile, binDir)
                downloadFile.delete()
            }

            for (dep in missingDeps) {
                val depUrl = BinaryUrlProvider.getDependencyUrl(dep, platformKey) ?: continue
                val extension = if (depUrl.endsWith(".deb")) ".deb" else ".tar.gz"
                val depFile = File(libDir, dep + extension)
                progress?.onProgress("Downloading dependency: $dep", 0.0)
                download(depUrl, depFile, progress)
                progress?.onProgress("Extracting $dep...", null)
                if (extension == ".deb") extractDeb(depFile, libDir) else extractTarGz(depFile, libDir)
                depFile.delete()
            }

            if (!PlatformDetector.isWindows()) {
                setExecutablePermissions(binDir)
            }
            progress?.onProgress("Download complete", 1.0)
        }
    }

    private fun download(url: String, destination: File, progress: Progress?) {
        var current = url
        var redirects = 0
        while (true) {
            val connection = URI.create(current).toURL().openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 30_000
            connection.readTimeout = 120_000
            connection.setRequestProperty("User-Agent", "MariaDB4j-Manager")
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                    ?: throw IOException("Redirect without Location from $current")
                connection.disconnect()
                if (++redirects > 10) throw IOException("Too many redirects downloading $url")
                current = URI.create(current).resolve(location).toString()
                continue
            }
            if (code !in 200..299) {
                connection.disconnect()
                throw IOException("Download failed: HTTP $code from $current")
            }
            val total = connection.contentLengthLong
            connection.inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0) {
                            progress?.onProgress(
                                "Downloading... ${downloaded / (1024 * 1024)} / ${total / (1024 * 1024)} MB",
                                downloaded.toDouble() / total.toDouble()
                            )
                        }
                    }
                }
            }
            connection.disconnect()
            return
        }
    }

    /** Zip extraction with a zip-slip guard (entries must stay under [destination]). */
    private fun extractZip(archive: File, destination: File) {
        val destCanonical = destination.canonicalFile
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val target = File(destCanonical, entry.name).canonicalFile
                if (!target.path.startsWith(destCanonical.path + File.separator) && target != destCanonical) {
                    throw IOException("Zip entry escapes destination: ${entry.name}")
                }
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { out -> zip.copyTo(out) }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    private fun extractDeb(archive: File, destination: File) {
        if (PlatformDetector.isWindows()) return
        val tempDir = File(destination, "temp_deb_${System.currentTimeMillis()}")
        tempDir.mkdirs()
        try {
            val pb = ProcessBuilder("ar", "x", archive.absolutePath)
            pb.directory(tempDir)
            pb.start().waitFor()
            val dataFiles = tempDir.listFiles { _, name -> name.startsWith("data.tar") }
            if (dataFiles != null && dataFiles.isNotEmpty()) {
                ProcessBuilder("tar", "xf", dataFiles[0].absolutePath, "-C", destination.absolutePath)
                    .start().waitFor()
                flattenLibraries(destination)
            } else {
                ProcessBuilder("dpkg-deb", "-x", archive.absolutePath, destination.absolutePath)
                    .start().waitFor()
                flattenLibraries(destination)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Deb extraction interrupted", e)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun flattenLibraries(dir: File) {
        val subFiles = dir.listFiles() ?: return
        for (file in subFiles) {
            if (file.isDirectory) flattenLibrariesRecursive(file, dir)
        }
    }

    private fun flattenLibrariesRecursive(current: File, rootDestination: File) {
        val files = current.listFiles() ?: return
        for (f in files) {
            if (f.isDirectory) {
                flattenLibrariesRecursive(f, rootDestination)
            } else if (f.name.contains(".so")) {
                f.renameTo(File(rootDestination, f.name))
            }
        }
    }

    private fun extractTarGz(archive: File, destination: File) {
        if (PlatformDetector.isWindows()) return
        try {
            val process = ProcessBuilder(
                "tar", "-xzf", archive.absolutePath, "--strip-components=1", "-C", destination.absolutePath
            ).start()
            if (process.waitFor() != 0) {
                ProcessBuilder("tar", "-xzf", archive.absolutePath, "-C", destination.absolutePath)
                    .start().waitFor()
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Tar extraction interrupted", e)
        }
    }

    fun setExecutablePermissions(dir: File) {
        if (PlatformDetector.isWindows()) return
        try {
            val files = dir.listFiles() ?: return
            for (file in files) {
                if (file.isDirectory) {
                    setExecutablePermissions(file)
                } else {
                    Files.setPosixFilePermissions(
                        file.toPath(),
                        setOf(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE,
                            PosixFilePermission.GROUP_READ,
                            PosixFilePermission.GROUP_EXECUTE,
                            PosixFilePermission.OTHERS_READ,
                            PosixFilePermission.OTHERS_EXECUTE
                        )
                    )
                }
            }
        } catch (ignored: Exception) {
            // Best effort; mariadbd start will surface a clear error if not executable.
        }
    }

    /** Locates the extracted server base dir (contains bin/mariadbd), or null. */
    fun findBaseDir(): File? {
        val binDir = binDir()
        val platformKey = platformKey()
        val osFolder = when {
            platformKey.contains("mac") -> "osx"
            platformKey.contains("win") -> "winx64"
            else -> "linux"
        }
        val precise = File(binDir, "ch/vorburger/mariadb4j/mariadb-$VERSION/$osFolder")
        if (precise.exists()) return precise
        return searchBaseDir(binDir)
    }

    private fun searchBaseDir(root: File?): File? {
        if (root == null || !root.exists()) return null
        val binDir = File(root, "bin")
        if (binDir.exists() &&
            (File(binDir, "mariadbd").exists() || File(binDir, "mysqld.exe").exists() || File(binDir, "mariadb").exists())
        ) {
            return root
        }
        root.listFiles()?.forEach { f ->
            if (f.isDirectory) searchBaseDir(f)?.let { return it }
        }
        return null
    }

    /** Locates the mariadb/mysql client binary in the downloaded distribution. */
    fun findMariadbClient(): File? {
        val root = binDir()
        return if (platformKey().contains("win")) {
            searchFile(root, "mariadb.exe") ?: searchFile(root, "mysql.exe")
        } else {
            searchFile(root, "mariadb") ?: searchFile(root, "mysql")
        }
    }

    private fun searchFile(dir: File?, fileName: String): File? {
        if (dir == null || !dir.exists() || !dir.isDirectory) return null
        val target = File(dir, fileName)
        if (target.exists()) return target
        val inBin = File(File(dir, "bin"), fileName)
        if (inBin.exists()) return inBin
        dir.listFiles()?.forEach { f ->
            if (f.isDirectory) searchFile(f, fileName)?.let { return it }
        }
        return null
    }
}
