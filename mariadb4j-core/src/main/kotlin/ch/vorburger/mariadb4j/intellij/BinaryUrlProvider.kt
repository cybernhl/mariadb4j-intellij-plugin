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
                    // No macOS x86_64 artifact is published for 11.4.5
                    // (only winx64/linux64/macos-arm64); fail clearly
                    // instead of a Maven 404.
                    throw IllegalStateException(
                        "MariaDB $v binaries are not published for macOS Intel (x86_64); " +
                            "supported: Windows x64, Linux x64, macOS arm64."
                    )
                }
            }
            else -> {
                // Linux x86_64 artifact is named linux64 (not linux-x86_64);
                // the wrong name 404s, caught by the CI cli-smoke job.
                "${baseUrl}mariaDB4j-db-linux64/$v/mariaDB4j-db-linux64-$v.jar"
            }
        }
    }

    @JvmStatic
    fun getDependencyUrl(dep: String, platformKey: String): String? {
        // Verified 2026/08/05: Use official Debian stable archives for legacy portable dependencies
        val baseUrl = "http://ftp.debian.org/debian/pool/main/"

        if (platformKey.contains("linux")) {
            return when (dep) {
                "libncurses5" -> "${baseUrl}n/ncurses/libncurses5_6.4-4_amd64.deb"
                "openssl" -> "${baseUrl}o/openssl/libssl1.1_1.1.1w-0+deb11u1_amd64.deb"
                else -> null
            }
        }

        return null
    }
}
