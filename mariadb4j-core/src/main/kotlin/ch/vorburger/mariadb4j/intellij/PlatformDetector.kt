package ch.vorburger.mariadb4j.intellij

object PlatformDetector {
    @JvmStatic
    fun getPlatformKey(): String {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()

        val osKey = when {
            os.contains("win") -> "win"
            os.contains("mac") -> "mac"
            else -> "linux"
        }

        val archKey = when {
            arch.contains("aarch64") || arch.contains("arm64") -> "arm64"
            arch.contains("64") -> "x64"
            else -> "x86"
        }

        return "$osKey-$archKey"
    }

    @JvmStatic
    fun isWindows(): Boolean {
        return System.getProperty("os.name").lowercase().contains("win")
    }
}
