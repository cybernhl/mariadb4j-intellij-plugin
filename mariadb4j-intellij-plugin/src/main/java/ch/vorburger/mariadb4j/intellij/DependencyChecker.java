package ch.vorburger.mariadb4j.intellij;

import com.intellij.openapi.diagnostic.Logger;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

public class DependencyChecker {
    private static final Logger LOG = Logger.getInstance(DependencyChecker.class);

    public static List<String> checkMissingDependencies(File localLibDir) {
        List<String> missing = new ArrayList<>();
        if (PlatformDetector.isWindows()) {
            return missing;
        }

        LOG.info("Checking dependencies. Local lib dir: " + (localLibDir != null ? localLibDir.getAbsolutePath() : "null"));

        // Check for libncurses
        if (!isLibraryPresent("libncurses", localLibDir)) {
            LOG.warn("Dependency missing: libncurses");
            missing.add("libncurses5");
        }
        
        // Check for openssl
        if (!isLibraryPresent("libssl", localLibDir)) {
            LOG.warn("Dependency missing: libssl");
            missing.add("openssl");
        }

        if (missing.isEmpty()) {
            LOG.info("All OS dependencies satisfied.");
        }
        return missing;
    }

    private static boolean isLibraryPresent(String libraryName, File localLibDir) {
        // First check local lib dir (downloaded area)
        if (localLibDir != null && localLibDir.exists()) {
            File[] files = localLibDir.listFiles();
            if (files != null) {
                for (File file : files) {
                    String name = file.getName().toLowerCase();
                    if (name.contains(libraryName.toLowerCase()) && (name.endsWith(".so") || name.contains(".so.") || name.endsWith(".dylib"))) {
                        LOG.info("Found library " + libraryName + " in local lib dir: " + file.getAbsolutePath());
                        return true;
                    }
                }
            }
        }

        try {
            String os = System.getProperty("os.name").toLowerCase();
            
            // On MacOS, we assume system libraries are available in the dyld cache 
            // even if they are not visible in /usr/lib as physical files.
            if (os.contains("mac")) {
                LOG.info("Assuming " + libraryName + " is present on macOS dyld cache");
                return true; 
            }

            // Only use ldconfig on Linux
            if (os.contains("linux")) {
                Process process = Runtime.getRuntime().exec(new String[]{"ldconfig", "-p"});
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.contains(libraryName)) {
                            LOG.info("Found library " + libraryName + " in system via ldconfig");
                            return true;
                        }
                    }
                }
            }
        } catch (Exception e) {
            LOG.warn("Failed to check for library: " + libraryName + ". Error: " + e.getMessage());
        }
        return false;
    }
}
