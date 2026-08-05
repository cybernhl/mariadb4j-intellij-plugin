package ch.vorburger.mariadb4j

internal object Platform {
    enum class OS {
        LINUX,
        MAC,
        WINDOWS
    }

    private val real: OS = detectRealOS()
    private var simulated: OS = real

    private fun detectRealOS(): OS {
        val osName = System.getProperty("os.name").lowercase()
        return when {
            osName.contains("win") -> OS.WINDOWS
            osName.contains("mac") -> OS.MAC
            else -> OS.LINUX
        }
    }

    fun get(): OS = simulated

    fun setSimulated(os: OS) {
        simulated = os
    }

    fun reset() {
        simulated = real
    }
}
