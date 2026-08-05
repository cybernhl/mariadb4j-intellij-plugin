package ch.vorburger.mariadb4j.intellij;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HashSet;
import java.util.Set;

import com.intellij.util.io.HttpRequests;
import com.intellij.util.io.ZipUtil;
import java.io.IOException;

import java.util.List;

public class BinaryDownloader {
    private static final Logger LOG = Logger.getInstance(BinaryDownloader.class);
    private static final String VERSION = "11.4.5"; // Stable version

    public static void checkAndDownload(Project project, Runnable onComplete) {
        String platformKey = PlatformDetector.getPlatformKey();
        File userHome = new File(System.getProperty("user.home"));
        File binDir = new File(userHome, ".mariadb4j/bin/" + VERSION + "/" + platformKey);
        File libDir = new File(binDir, "libs");

        boolean binariesExist = binDir.exists() && binDir.list() != null && binDir.list().length > 0;
        List<String> missingDeps = DependencyChecker.checkMissingDependencies(libDir);

        if (binariesExist && missingDeps.isEmpty()) {
            onComplete.run();
            return;
        }

        new Task.Backgroundable(project, "Downloading MariaDB Binaries and Dependencies") {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try {
                    indicator.setIndeterminate(false);
                    
                    if (!binDir.exists()) {
                        binDir.mkdirs();
                    }
                    if (!libDir.exists()) {
                        libDir.mkdirs();
                    }

                    if (!binariesExist) {
                        indicator.setText("Preparing download for " + platformKey + "...");
                        String url = BinaryUrlProvider.getDownloadUrl(VERSION, platformKey);
                        // All sources are now JAR/ZIP format from Maven
                        File downloadFile = new File(binDir, "mariadb-binary.zip");

                        indicator.setText("Downloading from Maven Central...");
                        HttpRequests.request(url).saveToFile(downloadFile, indicator);

                        indicator.setText("Extracting binaries...");
                        indicator.setIndeterminate(true);
                        
                        // Maven JAR is just a ZIP, extract everything directly into binDir
                        ZipUtil.extract(downloadFile, binDir, null);
                        
                        downloadFile.delete();
                        indicator.setIndeterminate(false);
                    }

                    // Download missing OS dependencies
                    if (!missingDeps.isEmpty()) {
                        for (String dep : missingDeps) {
                            String depUrl = BinaryUrlProvider.getDependencyUrl(dep, platformKey);
                            if (depUrl == null) continue;

                            indicator.setText("Downloading dependency: " + dep);
                            String extension = depUrl.endsWith(".deb") ? ".deb" : ".tar.gz";
                            File depFile = new File(libDir, dep + extension);
                            HttpRequests.request(depUrl).saveToFile(depFile, indicator);
                            
                            indicator.setText("Extracting " + dep + "...");
                            if (extension.equals(".deb")) {
                                extractDeb(depFile, libDir);
                            } else {
                                extractTarGz(depFile, libDir);
                            }
                            depFile.delete();
                        }
                    }
                    
                    indicator.setFraction(1.0);
                    indicator.setText("Download complete");

                    if (!PlatformDetector.isWindows()) {
                        setExecutablePermissions(binDir);
                    }
                    
                    onComplete.run();
                } catch (Exception e) {
                    LOG.error("Failed to download MariaDB binaries or dependencies", e);
                }
            }
        }.queue();
    }

    private static void extractDeb(File archive, File destination) throws IOException {
        if (PlatformDetector.isWindows()) return;
        
        // deb is an ar archive. Inside is data.tar.xz or data.tar.gz
        // We use a temporary directory for intermediate files
        File tempDir = new File(destination, "temp_deb_" + System.currentTimeMillis());
        tempDir.mkdirs();
        
        try {
            // Try extracting using ar (common on Linux)
            ProcessBuilder pb = new ProcessBuilder("ar", "x", archive.getAbsolutePath());
            pb.directory(tempDir);
            Process p = pb.start();
            p.waitFor();
            
            // Find the data tarball
            File[] dataFiles = tempDir.listFiles((dir, name) -> name.startsWith("data.tar"));
            if (dataFiles != null && dataFiles.length > 0) {
                File dataTar = dataFiles[0];
                // Extract the data tarball to the final destination
                new ProcessBuilder("tar", "xf", dataTar.getAbsolutePath(), "-C", destination.getAbsolutePath()).start().waitFor();
                
                // Optional: Flatten the directory if libraries are buried deep (e.g., ./lib/x86_64-linux-gnu/)
                flattenLibraries(destination);
            } else {
                // Fallback: try dpkg-deb if available
                new ProcessBuilder("dpkg-deb", "-x", archive.getAbsolutePath(), destination.getAbsolutePath()).start().waitFor();
                flattenLibraries(destination);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Deb extraction interrupted", e);
        } finally {
            deleteDirectory(tempDir);
        }
    }

    private static void flattenLibraries(File dir) {
        // Find all .so files in subdirectories and move them to the root of dir
        File[] subFiles = dir.listFiles();
        if (subFiles == null) return;
        
        for (File file : subFiles) {
            if (file.isDirectory()) {
                flattenLibrariesRecursive(file, dir);
            }
        }
    }

    private static void flattenLibrariesRecursive(File current, File rootDestination) {
        File[] files = current.listFiles();
        if (files == null) return;
        
        for (File f : files) {
            if (f.isDirectory()) {
                flattenLibrariesRecursive(f, rootDestination);
            } else if (f.getName().contains(".so")) {
                File dest = new File(rootDestination, f.getName());
                f.renameTo(dest);
            }
        }
    }

    private static void deleteDirectory(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) deleteDirectory(f);
                else f.delete();
            }
        }
        dir.delete();
    }

    private static void extractTarGz(File archive, File destination) throws IOException {
        if (PlatformDetector.isWindows()) return;
        // Strip 1 component to get rid of the root folder in the tar.gz
        ProcessBuilder pb = new ProcessBuilder("tar", "-xzf", archive.getAbsolutePath(), "--strip-components=1", "-C", destination.getAbsolutePath());
        try {
            Process process = pb.start();
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                LOG.warn("Tar extraction with --strip-components=1 failed (exit " + exitCode + "), trying without it");
                Process process2 = new ProcessBuilder("tar", "-xzf", archive.getAbsolutePath(), "-C", destination.getAbsolutePath()).start();
                process2.waitFor();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Tar extraction interrupted", e);
        }
    }

    public static void setExecutablePermissions(File dir) {
        if (PlatformDetector.isWindows()) {
            return;
        }
        try {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (file.isDirectory()) {
                        setExecutablePermissions(file);
                    } else {
                        Set<PosixFilePermission> perms = new HashSet<>();
                        perms.add(PosixFilePermission.OWNER_READ);
                        perms.add(PosixFilePermission.OWNER_WRITE);
                        perms.add(PosixFilePermission.OWNER_EXECUTE);
                        perms.add(PosixFilePermission.GROUP_READ);
                        perms.add(PosixFilePermission.GROUP_EXECUTE);
                        perms.add(PosixFilePermission.OTHERS_READ);
                        perms.add(PosixFilePermission.OTHERS_EXECUTE);
                        Files.setPosixFilePermissions(file.toPath(), perms);
                    }
                }
            }
        } catch (Exception e) {
            LOG.warn("Failed to set executable permissions", e);
        }
    }
}
