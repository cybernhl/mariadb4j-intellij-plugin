package ch.vorburger.mariadb4j.intellij

import com.intellij.openapi.diagnostic.Logger
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

object DependencyChecker {
    private val LOG = Logger.getInstance(DependencyChecker::class.java)

    @JvmStatic
    fun checkMissingDependencies(localLibDir: File?): List<String> {
        val missing = mutableListOf<String>()
        if (PlatformDetector.isWindows()) {
            return missing
        }

        LOG.info("Checking dependencies. Local lib dir: ${localLibDir?.absolutePath}")

        if (!isLibraryPresent("libncurses", localLibDir)) {
            LOG.warn("Dependency missing: libncurses")
            missing.add("libncurses5")
        }

        if (!isLibraryPresent("libssl", localLibDir)) {
            LOG.warn("Dependency missing: libssl")
            missing.add("openssl")
        }

        if (missing.isEmpty()) {
            LOG.info("All OS dependencies satisfied.")
        }
        return missing
    }

    private fun isLibraryPresent(libraryName: String, localLibDir: File?): Boolean {
        if (localLibDir != null && localLibDir.exists()) {
            val files = localLibDir.listFiles()
            if (files != null) {
                for (file in files) {
                    val name = file.name.lowercase()
                    if (name.contains(libraryName.lowercase()) && (name.endsWith(".so") || name.contains(".so.") || name.endsWith(".dylib"))) {
                        LOG.info("Found library $libraryName in local lib dir: ${file.absolutePath}")
                        return true
                    }
                }
            }
        }

        try {
            val os = System.getProperty("os.name").lowercase()

            if (os.contains("mac")) {
                LOG.info("Assuming $libraryName is present on macOS dyld cache")
                return true
            }

            if (os.contains("linux")) {
                val process = Runtime.getRuntime().exec(arrayOf("ldconfig", "-p"))
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        if (line!!.contains(libraryName)) {
                            LOG.info("Found library $libraryName in system via ldconfig")
                            return true
                        }
                    }
                }
            }
        } catch (e: Exception) {
            LOG.warn("Failed to check for library: $libraryName. Error: ${e.message}")
        }
        return false
    }
}
