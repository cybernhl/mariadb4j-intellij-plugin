package ch.vorburger.mariadb4j.intellij

// Moved to :mariadb4j-core in batch 4. Package name intentionally kept
// (legacy) so existing imports and persisted settings stay compatible;
// this module must not depend on IntelliJ APIs.

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

object DependencyChecker {
    @JvmStatic
    fun checkMissingDependencies(localLibDir: File?): List<String> {
        val missing = mutableListOf<String>()
        if (PlatformDetector.isWindows()) {
            return missing
        }

        println("[DependencyChecker] " + ("Checking dependencies. Local lib dir: ${localLibDir?.absolutePath}"))

        if (!isLibraryPresent("libncurses", localLibDir)) {
            println("[DependencyChecker] " + ("Dependency missing: libncurses"))
            missing.add("libncurses5")
        }

        if (!isLibraryPresent("libssl", localLibDir)) {
            println("[DependencyChecker] " + ("Dependency missing: libssl"))
            missing.add("openssl")
        }

        if (missing.isEmpty()) {
            println("[DependencyChecker] " + ("All OS dependencies satisfied."))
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
                        println("[DependencyChecker] " + ("Found library $libraryName in local lib dir: ${file.absolutePath}"))
                        return true
                    }
                }
            }
        }

        try {
            val os = System.getProperty("os.name").lowercase()

            if (os.contains("mac")) {
                println("[DependencyChecker] " + ("Assuming $libraryName is present on macOS dyld cache"))
                return true
            }

            if (os.contains("linux")) {
                val process = Runtime.getRuntime().exec(arrayOf("ldconfig", "-p"))
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        if (line!!.contains(libraryName)) {
                            println("[DependencyChecker] " + ("Found library $libraryName in system via ldconfig"))
                            return true
                        }
                    }
                }
            }
        } catch (e: Exception) {
            println("[DependencyChecker] " + ("Failed to check for library: $libraryName. Error: ${e.message}"))
        }
        return false
    }
}
