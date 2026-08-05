package ch.vorburger.mariadb4j.intellij;

public class BinaryUrlProvider {
    public static String getDownloadUrl(String version, String platformKey) {
        String baseUrl = "https://repo1.maven.org/maven2/ch/vorburger/mariaDB4j/";
        String v = "11.4.5"; // Unified version for stability
        
        if (platformKey.startsWith("win")) {
            return baseUrl + "mariaDB4j-db-winx64/" + v + "/mariaDB4j-db-winx64-" + v + ".jar";
        } else if (platformKey.startsWith("mac")) {
            if (platformKey.contains("arm64")) {
                return baseUrl + "mariaDB4j-db-macos-arm64/" + v + "/mariaDB4j-db-macos-arm64-" + v + ".jar";
            } else {
                return baseUrl + "mariaDB4j-db-macos-x86_64/" + v + "/mariaDB4j-db-macos-x86_64-" + v + ".jar";
            }
        } else {
            // Linux
            return baseUrl + "mariaDB4j-db-linux-x86_64/" + v + "/mariaDB4j-db-linux-x86_64-" + v + ".jar";
        }
    }

    public static String getDependencyUrl(String dep, String platformKey) {
        // Verified 2026/08/05: Use official Debian stable archives for legacy portable dependencies
        // These are very stable and support extraction via 'ar x'
        String baseUrl = "http://ftp.debian.org/debian/pool/main/";
        
        if (platformKey.contains("linux-x86_64")) {
            if ("libncurses5".equals(dep)) {
                return baseUrl + "n/ncurses/libncurses5_6.4-4_amd64.deb";
            }
            if ("openssl".equals(dep)) {
                // Provides libssl.so.1.1 and libcrypto.so.1.1
                return baseUrl + "o/openssl/libssl1.1_1.1.1w-0+deb11u1_amd64.deb";
            }
        }
        
        return null;
    }
}
