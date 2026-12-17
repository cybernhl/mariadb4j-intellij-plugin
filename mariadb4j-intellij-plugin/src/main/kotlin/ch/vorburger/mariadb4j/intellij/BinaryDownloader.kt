package ch.vorburger.mariadb4j.intellij

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.util.io.HttpRequests
import com.intellij.util.io.ZipUtil
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

object BinaryDownloader {
    private val LOG = Logger.getInstance(BinaryDownloader::class.java)
    private const val VERSION = "11.4.5" // Stable version

    // Multi-instance: several instances may Start at once on first use.
    // Only one download runs; later callers queue their callbacks instead
    // of downloading/extracting into the same directory concurrently.
    private val downloadLock = Any()
    private var downloadInProgress = false
    private val pendingCallbacks = mutableListOf<Pair<Runnable, (Exception) -> Unit>>()

    /**
     * Ensures the MariaDB binaries (and OS dependencies) are present.
     * Exactly one of [onComplete] / [onError] is invoked; when a download is
     * needed both run on the background task thread, otherwise [onComplete]
     * runs synchronously on the caller's thread.
     */
    @JvmStatic
    fun checkAndDownload(project: Project, onComplete: Runnable, onError: (Exception) -> Unit = {}) {
        val platformKey = PlatformDetector.getPlatformKey()
        val userHome = File(System.getProperty("user.home"))
        val binDir = File(userHome, ".mariadb4j/bin/$VERSION/$platformKey")
        val libDir = File(binDir, "libs")

        val binariesExist = binDir.exists() && binDir.list()?.isNotEmpty() == true
        val missingDeps = DependencyChecker.checkMissingDependencies(libDir)

        if (binariesExist && missingDeps.isEmpty()) {
            onComplete.run()
            return
        }

        synchronized(downloadLock) {
            if (downloadInProgress) {
                pendingCallbacks.add(onComplete to onError)
                return
            }
            downloadInProgress = true
        }

        object : Task.Backgroundable(project, "Downloading MariaDB Binaries and Dependencies") {
            override fun run(indicator: ProgressIndicator) {
                try {
                    indicator.isIndeterminate = false

                    if (!binDir.exists()) {
                        binDir.mkdirs()
                    }
                    if (!libDir.exists()) {
                        libDir.mkdirs()
                    }

                    if (!binariesExist) {
                        indicator.text = "Preparing download for $platformKey..."
                        val url = BinaryUrlProvider.getDownloadUrl(VERSION, platformKey)
                        val downloadFile = File(binDir, "mariadb-binary.zip")

                        indicator.text = "Downloading from Maven Central..."
                        HttpRequests.request(url).saveToFile(downloadFile, indicator)

                        indicator.text = "Extracting binaries..."
                        indicator.isIndeterminate = true

                        ZipUtil.extract(downloadFile, binDir, null)
                        downloadFile.delete()
                        indicator.isIndeterminate = false
                    }

                    if (missingDeps.isNotEmpty()) {
                        for (dep in missingDeps) {
                            val depUrl = BinaryUrlProvider.getDependencyUrl(dep, platformKey) ?: continue

                            indicator.text = "Downloading dependency: $dep"
                            val extension = if (depUrl.endsWith(".deb")) ".deb" else ".tar.gz"
                            val depFile = File(libDir, dep + extension)
                            HttpRequests.request(depUrl).saveToFile(depFile, indicator)

                            indicator.text = "Extracting $dep..."
                            if (extension == ".deb") {
                                extractDeb(depFile, libDir)
                            } else {
                                extractTarGz(depFile, libDir)
                            }
                            depFile.delete()
                        }
                    }

                    indicator.fraction = 1.0
                    indicator.text = "Download complete"

                    if (!PlatformDetector.isWindows()) {
                        setExecutablePermissions(binDir)
                    }

                    finishDownload(onComplete, onError, null)
                } catch (e: Exception) {
                    LOG.error("Failed to download MariaDB binaries or dependencies", e)
                    finishDownload(onComplete, onError, e)
                }
            }
        }.queue()
    }

    /** Runs this caller's callback plus every queued one, exactly once each. */
    private fun finishDownload(onComplete: Runnable, onError: (Exception) -> Unit, failure: Exception?) {
        val queued: List<Pair<Runnable, (Exception) -> Unit>>
        synchronized(downloadLock) {
            queued = pendingCallbacks.toList()
            pendingCallbacks.clear()
            downloadInProgress = false
        }
        val all = listOf(onComplete to onError) + queued
        for ((complete, error) in all) {
            try {
                if (failure == null) complete.run() else error(failure)
            } catch (ignored: Exception) {
                LOG.warn("Binary download callback failed", ignored)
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
            val p = pb.start()
            p.waitFor()

            val dataFiles = tempDir.listFiles { _, name -> name.startsWith("data.tar") }
            if (dataFiles != null && dataFiles.isNotEmpty()) {
                val dataTar = dataFiles[0]
                ProcessBuilder("tar", "xf", dataTar.absolutePath, "-C", destination.absolutePath).start().waitFor()
                flattenLibraries(destination)
            } else {
                ProcessBuilder("dpkg-deb", "-x", archive.absolutePath, destination.absolutePath).start().waitFor()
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
            if (file.isDirectory) {
                flattenLibrariesRecursive(file, dir)
            }
        }
    }

    private fun flattenLibrariesRecursive(current: File, rootDestination: File) {
        val files = current.listFiles() ?: return
        for (f in files) {
            if (f.isDirectory) {
                flattenLibrariesRecursive(f, rootDestination)
            } else if (f.name.contains(".so")) {
                val dest = File(rootDestination, f.name)
                f.renameTo(dest)
            }
        }
    }

    private fun extractTarGz(archive: File, destination: File) {
        if (PlatformDetector.isWindows()) return
        val pb = ProcessBuilder("tar", "-xzf", archive.absolutePath, "--strip-components=1", "-C", destination.absolutePath)
        try {
            val process = pb.start()
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                LOG.warn("Tar extraction with --strip-components=1 failed (exit $exitCode), trying without it")
                val process2 = ProcessBuilder("tar", "-xzf", archive.absolutePath, "-C", destination.absolutePath).start()
                process2.waitFor()
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Tar extraction interrupted", e)
        }
    }

    fun setExecutablePermissions(dir: File) {
        if (PlatformDetector.isWindows()) {
            return
        }
        try {
            val files = dir.listFiles() ?: return
            for (file in files) {
                if (file.isDirectory) {
                    setExecutablePermissions(file)
                } else {
                    val perms = HashSet<PosixFilePermission>()
                    perms.add(PosixFilePermission.OWNER_READ)
                    perms.add(PosixFilePermission.OWNER_WRITE)
                    perms.add(PosixFilePermission.OWNER_EXECUTE)
                    perms.add(PosixFilePermission.GROUP_READ)
                    perms.add(PosixFilePermission.GROUP_EXECUTE)
                    perms.add(PosixFilePermission.OTHERS_READ)
                    perms.add(PosixFilePermission.OTHERS_EXECUTE)
                    Files.setPosixFilePermissions(file.toPath(), perms)
                }
            }
        } catch (e: Exception) {
            LOG.warn("Failed to set executable permissions", e)
        }
    }
}
