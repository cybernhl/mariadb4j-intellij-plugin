package ch.vorburger.mariadb4j.intellij

object BinaryUrlProvider {
    @JvmStatic
    fun getDownloadUrl(version: String, platformKey: String): String {
        val baseUrl = "https://repo1.maven.org/maven2/ch/vorburger/mariaDB4j/"
        val v = "11.4.5" // Unified version for stability

        return when {
            platformKey.startsWith("win") -> {
                "${baseUrl}mariaDB4j-db-winx64/$v/mariaDB4j-db-winx64-$v.jar"
            }
            platformKey.startsWith("mac") -> {
                if (platformKey.contains("arm64")) {
                    "${baseUrl}mariaDB4j-db-macos-arm64/$v/mariaDB4j-db-macos-arm64-$v.jar"
                } else {
                    "${baseUrl}mariaDB4j-db-macos-x86_64/$v/mariaDB4j-db-macos-x86_64-$v.jar"
                }
            }
            else -> {
                // Linux
                "${baseUrl}mariaDB4j-db-linux-x86_64/$v/mariaDB4j-db-linux-x86_64-$v.jar"
            }
        }
    }

    @JvmStatic
    fun getDependencyUrl(dep: String, platformKey: String): String? {
        // Verified 2026/08/05: Use official Debian stable archives for legacy portable dependencies
        val baseUrl = "http://ftp.debian.org/debian/pool/main/"

        if (platformKey.contains("linux-x86_64")) {
            return when (dep) {
                "libncurses5" -> "${baseUrl}n/ncurses/libncurses5_6.4-4_amd64.deb"
                "openssl" -> "${baseUrl}o/openssl/libssl1.1_1.1.1w-0+deb11u1_amd64.deb"
                else -> null
            }
        }

        return null
    }
}
