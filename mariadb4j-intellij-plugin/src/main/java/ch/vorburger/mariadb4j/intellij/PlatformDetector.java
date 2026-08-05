package ch.vorburger.mariadb4j.intellij;

public class PlatformDetector {
    public static String getPlatformKey() {
        String os = System.getProperty("os.name").toLowerCase();
        String arch = System.getProperty("os.arch").toLowerCase();
        
        String osKey = os.contains("win") ? "win" : (os.contains("mac") ? "mac" : "linux");
        // Consider M1/M2 (aarch64) vs Intel (x64)
        String archKey = (arch.contains("64")) ? "x64" : "x86";
        if (arch.contains("aarch64") || arch.contains("arm64")) {
            archKey = "arm64";
        }
        
        return osKey + "-" + archKey;
    }

    public static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase().contains("win");
    }
}
