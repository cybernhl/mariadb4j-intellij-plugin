package ch.vorburger.mariadb4j

import org.slf4j.LoggerFactory
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import java.io.File
import java.io.IOException
import java.nio.file.StandardCopyOption
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.inputStream

object Util {
    private val logger = LoggerFactory.getLogger(Util::class.java)

    @JvmStatic
    fun getDirectory(dir: File): File {
        var log = false
        if (!dir.exists()) {
            log = true
            try {
                dir.toPath().createDirectories()
            } catch (e: IOException) {
                throw IllegalArgumentException("Unable to create new directory at path: $dir", e)
            }
        }
        val absPath = dir.absolutePath
        if (absPath.trim().isEmpty()) {
            throw IllegalArgumentException("$dir is empty")
        }
        if (!dir.isDirectory) {
            throw IllegalArgumentException("$dir is not a directory")
        }
        if (!dir.canRead()) {
            throw IllegalArgumentException("$dir is not a readable directory")
        }
        if (log) {
            logger.info("Created directory: $absPath")
        }
        return dir
    }

    @JvmStatic
    fun isTemporaryDirectory(directory: File?): Boolean {
        return directory?.absolutePath?.startsWith(System.getProperty("java.io.tmpdir")) == true
    }

    @JvmStatic
    @Throws(IOException::class)
    fun forceExecutable(executableFile: File) {
        if (executableFile.exists()) {
            if (!executableFile.canExecute()) {
                val succeeded = executableFile.setExecutable(true)
                if (!succeeded) {
                    throw IOException("Failed to do chmod +x $executableFile using java.io.File.setExecutable, which will be a problem on *NIX...")
                }
                logger.info("chmod +x {} (using java.io.File.setExecutable)", executableFile)
            }
        } else {
            logger.info("chmod +x requested on non-existing file: {}", executableFile)
        }
    }

    @JvmStatic
    @Throws(IOException::class)
    fun extractFromClasspathToFile(packagePath: String, toDir: File): Int {
        val locationPattern = "classpath*:$packagePath/**"
        val resourcePatternResolver = PathMatchingResourcePatternResolver()
        val resources = resourcePatternResolver.getResources(locationPattern)
        if (resources.isEmpty()) {
            throw IOException("Nothing found at $locationPattern")
        }
        var counter = 0
        for (resource in resources) {
            if (resource.isReadable) {
                val url = resource.url
                var path = url.toString()
                if (!path.endsWith("/")) {
                    val p = path.lastIndexOf(packagePath) + packagePath.length
                    path = path.substring(p)
                    val targetFile = File(toDir, path)
                    val len = resource.contentLength()
                    if (!targetFile.exists() || targetFile.length() != len) {
                        tryN(5, 500) {
                            url.openStream().use { input ->
                                targetFile.outputStream().use { output ->
                                    input.copyTo(output)
                                }
                            }
                        }
                        counter++
                    }
                }
            }
        }
        if (counter > 0) {
            logger.info("Unpacked $counter files from $locationPattern to $toDir")
        }
        return counter
    }

    @Throws(IOException::class)
    private fun tryN(n: Int, msToWait: Long, procedure: () -> Unit) {
        var lastIOException: IOException? = null
        var numAttempts = 0
        while (numAttempts++ < n) {
            try {
                procedure()
                return
            } catch (e: IOException) {
                lastIOException = e
                logger.warn("Failure $numAttempts of $n, retrying again in ${msToWait}ms", e)
                try {
                    Thread.sleep(msToWait)
                } catch (interruptedException: InterruptedException) {
                    // Ignore
                }
            }
        }
        throw lastIOException!!
    }
}
