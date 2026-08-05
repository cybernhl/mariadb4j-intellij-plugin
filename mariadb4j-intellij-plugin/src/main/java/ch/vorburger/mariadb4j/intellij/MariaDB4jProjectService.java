package ch.vorburger.mariadb4j.intellij;

import ch.vorburger.mariadb4j.DB;
import ch.vorburger.mariadb4j.DBConfigurationBuilder;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.fileChooser.FileChooser;
import com.intellij.openapi.fileChooser.FileChooserDescriptor;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.Disposable;
import java.io.File;
import java.util.List;
import org.jetbrains.annotations.NotNull;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.progress.ProgressIndicator;

@Service(Service.Level.PROJECT)
public final class MariaDB4jProjectService implements Disposable {
    private static final Logger LOG = Logger.getInstance(MariaDB4jProjectService.class);
    private final Project project;
    private DB db;
    private int runningPort = 3306;

    public MariaDB4jProjectService(Project project) {
        this.project = project;
    }

    @Override
    public void dispose() {
        MariaDB4jSettings settings = MariaDB4jSettings.getInstance(project);
        if (settings.getState() != null && settings.getState().autoStop) {
            stopDB();
        }
    }

    public void startDB() {
        BinaryDownloader.checkAndDownload(project, () -> {
            try {
                if (db != null) {
                    showNotification("MariaDB4j is already running.", NotificationType.INFORMATION);
                    return;
                }

                String platformKey = PlatformDetector.getPlatformKey();
                File userHome = new File(System.getProperty("user.home"));
                String version = "11.4.5";
                File binDir = new File(userHome, ".mariadb4j/bin/" + version + "/" + platformKey);
                
                // Precise path based on Agent inspection of Maven JAR
                String osFolder = platformKey.contains("mac") ? "osx" : (platformKey.contains("win") ? "winx64" : "linux");
                File actualBaseDir = new File(binDir, "ch/vorburger/mariadb4j/mariadb-" + version + "/" + osFolder);
                
                // Fallback using smart search if the precise path doesn't exist
                if (!actualBaseDir.exists()) {
                    LOG.info("Precise path not found, searching for base dir in: " + binDir.getAbsolutePath());
                    actualBaseDir = findBaseDir(binDir);
                }
                
                if (actualBaseDir == null) actualBaseDir = binDir;

                File libDir = new File(actualBaseDir, "libs");
                if (!libDir.exists() && !libDir.mkdirs()) {
                    LOG.warn("Failed to create libs directory: " + libDir.getAbsolutePath());
                }

                List<String> missingDeps = DependencyChecker.checkMissingDependencies(libDir);
                if (!missingDeps.isEmpty()) {
                    LOG.warn("Startup attempt with missing dependencies: " + String.join(", ", missingDeps));
                    showNotification("Missing OS dependencies: " + String.join(", ", missingDeps) + 
                        ". Database might fail to start. Check IDE log (Help -> Show Log in Finder) for details.", NotificationType.WARNING);
                }

                MariaDB4jSettings.State settings = MariaDB4jSettings.getInstance(project).getState();
                int port = settings != null ? settings.port : 3306;

                DBConfigurationBuilder config = DBConfigurationBuilder.newBuilder();
                config.setPort(port);
                config.setUnpackingFromClasspath(false); 
                
                if (actualBaseDir.exists()) {
                    config.setBaseDir(actualBaseDir);
                    // Ensure the binaries have correct permissions
                    BinaryDownloader.setExecutablePermissions(actualBaseDir);
                }
                if (libDir.exists()) {
                    config.setLibDir(libDir);
                }

                String dataDirPath = project.getBasePath() + File.separator + ".idea" + File.separator + "mariadb4j" + File.separator + "data";
                config.setDataDir(new File(dataDirPath));

                db = DB.newEmbeddedDB(config.build());
                db.start();
                
                showNotification("MariaDB4j started at port " + runningPort, NotificationType.INFORMATION);
                LOG.info("MariaDB4j started at port " + runningPort + ". Data dir: " + dataDirPath);
            } catch (Exception e) {
                showNotification("Failed to start MariaDB4j: " + e.getMessage(), NotificationType.ERROR);
                LOG.error("Failed to start MariaDB4j", e);
            }
        });
    }

    private File findBaseDir(File root) {
        if (root == null || !root.exists()) return null;
        
        // Search for bin/mariadbd (Unix) or bin/mysqld.exe (Windows)
        File binDir = new File(root, "bin");
        if (binDir.exists() && (new File(binDir, "mariadbd").exists() || new File(binDir, "mysqld.exe").exists() || new File(binDir, "mariadb").exists())) {
            return root;
        }
        
        File[] files = root.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {
                    File found = findBaseDir(f);
                    if (found != null) return found;
                }
            }
        }
        return null;
    }

    public void stopDB() {
        try {
            if (db != null) {
                db.stop();
                db = null;
                showNotification("MariaDB4j stopped.", NotificationType.INFORMATION);
                LOG.info("MariaDB4j stopped.");
            }
        } catch (Exception e) {
            showNotification("Failed to stop MariaDB4j: " + e.getMessage(), NotificationType.ERROR);
            LOG.error("Failed to stop MariaDB4j", e);
        }
    }

    /**
     * Ensures that the specified database exists.
     * On Windows, the mysql client fails if the database doesn't exist when passed via -D.
     */
    private void ensureDatabaseExists(String dbName) {
        if (db == null || dbName == null || dbName.isEmpty()) return;
        try {
            // We use a null database name here so the command can run even if the target DB doesn't exist
            String sql = "CREATE DATABASE IF NOT EXISTS `" + dbName + "`;";
            try (java.io.InputStream is = new java.io.ByteArrayInputStream(sql.getBytes())) {
                db.source(is, null, null, null);
            }
            LOG.info("Ensured database exists: " + dbName);
        } catch (Exception e) {
            LOG.warn("Failed to ensure database exists: " + dbName + ". This might be okay if it already exists.", e);
        }
    }

    private void showNotification(String content, NotificationType type) {
        ApplicationManager.getApplication().invokeLater(() -> {
            NotificationGroupManager.getInstance()
                .getNotificationGroup("MariaDB4j Notifications")
                .createNotification("MariaDB4j", content, type)
                .notify(project);
        });
    }
    
    public void loadSql() {
        if (db == null) {
            showNotification("Database is not running.", NotificationType.WARNING);
            return;
        }
        
        FileChooserDescriptor descriptor = new FileChooserDescriptor(true, false, false, false, false, false)
                .withFileFilter(vf -> "sql".equalsIgnoreCase(vf.getExtension()));
        descriptor.setTitle("Select SQL Script");
        
        VirtualFile virtualFile = FileChooser.chooseFile(descriptor, project, null);
        if (virtualFile != null) {
            MariaDB4jSettings.State settings = MariaDB4jSettings.getInstance(project).getState();
            String dbName = settings != null ? settings.databaseName : "test";
            
            new Task.Backgroundable(project, "Executing SQL Script: " + virtualFile.getName()) {
                @Override
                public void run(@NotNull ProgressIndicator indicator) {
                    try {
                        indicator.setIndeterminate(true);
                        
                        // Fix for Windows: Ensure database exists before sourcing, 
                        // as the mysql client fails if the DB passed via -D is unknown.
                        indicator.setText("Ensuring database '" + dbName + "' exists...");
                        ensureDatabaseExists(dbName);

                        indicator.setText("Opening SQL file...");
                        
                        try (java.io.InputStream is = virtualFile.getInputStream()) {
                            indicator.setText("Executing SQL statements (this may take a while for large files)...");
                            // Source from InputStream handles absolute paths correctly and supports large files via streaming
                            db.source(is, null, null, dbName);
                        }
                        
                        showNotification("Successfully executed SQL script: " + virtualFile.getName(), NotificationType.INFORMATION);
                        LOG.info("Executed SQL script: " + virtualFile.getPath());
                    } catch (Exception e) {
                        showNotification("Failed to execute SQL: " + e.getMessage(), NotificationType.ERROR);
                        LOG.error("Failed to execute SQL script: " + virtualFile.getPath(), e);
                    }
                }
            }.queue();
        }
    }

    public boolean isRunning() {
        return db != null;
    }

    public void resetAndMock() {
        if (db == null) return;
        try {
            MariaDB4jSettings.State settings = MariaDB4jSettings.getInstance(project).getState();
            String dbName = settings != null ? settings.databaseName : "test";
            
            String sql = "DROP DATABASE IF EXISTS `" + dbName + "`; CREATE DATABASE `" + dbName + "`;";
            try (java.io.InputStream is = new java.io.ByteArrayInputStream(sql.getBytes())) {
                // Source from InputStream to avoid classpath resource lookup errors
                db.source(is, null, null, null); 
            }
            showNotification("Database '" + dbName + "' has been reset.", NotificationType.INFORMATION);
        } catch (Exception e) {
            showNotification("Reset failed: " + e.getMessage(), NotificationType.ERROR);
            LOG.error("Reset failed", e);
        }
    }

    public void integrateWithDatabaseExplorer() {
        try {
            Class.forName("com.intellij.database.dataSource.LocalDataSourceManager");
            showNotification("Database Tools detected. Automatic integration is coming soon!", NotificationType.INFORMATION);
        } catch (ClassNotFoundException e) {
            showNotification("Database Tools (Ultimate/Plugin) not found. Please connect manually.", NotificationType.WARNING);
        }
    }

    public String getJdbcUrl() {
        MariaDB4jSettings.State settings = MariaDB4jSettings.getInstance(project).getState();
        int port = settings != null ? settings.port : 3306;
        String dbName = settings != null ? settings.databaseName : "test";
        return "jdbc:mariadb://localhost:" + port + "/" + dbName;
    }

    public void verifyDatabase() {
        if (db == null) {
            showNotification("Database is not running.", NotificationType.WARNING);
            return;
        }

        new Task.Backgroundable(project, "Verifying Database Content") {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try {
                    indicator.setIndeterminate(true);
                    MariaDB4jSettings.State settings = MariaDB4jSettings.getInstance(project).getState();
                    int port = settings != null ? settings.port : 3306;
                    String dbName = settings != null ? settings.databaseName : "test";

                    File mariadbBin = findMariadbBinary();
                    if (mariadbBin == null || !mariadbBin.exists()) {
                        showNotification("Could not find 'mariadb' client for verification.", NotificationType.ERROR);
                        return;
                    }

                    // Use the client to get table names
                    ProcessBuilder pb = new ProcessBuilder(
                        mariadbBin.getAbsolutePath(),
                        "-h", "127.0.0.1",
                        "-P", String.valueOf(port),
                        "-e", "SELECT table_name FROM information_schema.tables WHERE table_schema = '" + dbName + "';"
                    );
                    
                    Process process = pb.start();
                    java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream()));
                    java.util.List<String> tables = new java.util.ArrayList<>();
                    String line;
                    boolean first = true;
                    while ((line = reader.readLine()) != null) {
                        if (first) { first = false; continue; } // Skip header "table_name"
                        tables.add(line.trim());
                    }
                    process.waitFor();

                    if (tables.isEmpty()) {
                        showNotification("Database '" + dbName + "' is empty (no tables found).", NotificationType.INFORMATION);
                    } else {
                        // Intelligent check: if some common tables from 182_user.sql exist, check their row counts
                        StringBuilder extraInfo = new StringBuilder();
                        String[] keyTables = {"accounts", "characters", "etcitem", "droplist"};
                        for (String kt : keyTables) {
                            if (tables.contains(kt)) {
                                try {
                                    Process pRow = new ProcessBuilder(mariadbBin.getAbsolutePath(), "-h", "127.0.0.1", "-P", String.valueOf(port), "-e", "SELECT COUNT(*) FROM " + dbName + "." + kt + ";").start();
                                    java.io.BufferedReader rRow = new java.io.BufferedReader(new java.io.InputStreamReader(pRow.getInputStream()));
                                    rRow.readLine(); // skip header
                                    String count = rRow.readLine();
                                    if (count != null) {
                                        extraInfo.append("\n• ").append(kt).append(": ").append(count.trim()).append(" rows");
                                    }
                                } catch (Exception ignored) {}
                            }
                        }

                        String tableList = String.join(", ", tables);
                        if (tableList.length() > 300) {
                            tableList = tableList.substring(0, 300) + "...";
                        }
                        
                        String message = "Database '" + dbName + "' contains " + tables.size() + " tables." +
                            (extraInfo.length() > 0 ? "\n\nKey Table Status:" + extraInfo.toString() : "") +
                            "\n\nTables: " + tableList;
                            
                        showNotification(message, NotificationType.INFORMATION);
                        LOG.info("DB Verification: Found " + tables.size() + " tables. Key status: " + extraInfo.toString().replace("\n", " "));
                    }
                } catch (Exception e) {
                    showNotification("Verification failed: " + e.getMessage(), NotificationType.ERROR);
                    LOG.error("Verification failed", e);
                }
            }
        }.queue();
    }

    private File findMariadbBinary() {
        String platformKey = PlatformDetector.getPlatformKey();
        File userHome = new File(System.getProperty("user.home"));
        String version = "11.4.5";
        File binRootDir = new File(userHome, ".mariadb4j/bin/" + version + "/" + platformKey);
        
        // Search recursively for the 'mariadb' or 'mysql' binary
        if (platformKey.contains("win")) {
            File found = searchFile(binRootDir, "mariadb.exe");
            if (found == null) found = searchFile(binRootDir, "mysql.exe");
            return found;
        } else {
            File found = searchFile(binRootDir, "mariadb");
            if (found == null) found = searchFile(binRootDir, "mysql");
            return found;
        }
    }

    private File searchFile(File dir, String fileName) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return null;
        File target = new File(dir, fileName);
        if (target.exists()) return target;
        
        File binDir = new File(dir, "bin");
        if (binDir.exists()) {
            target = new File(binDir, fileName);
            if (target.exists()) return target;
        }

        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {
                    File found = searchFile(f, fileName);
                    if (found != null) return found;
                }
            }
        }
        return null;
    }
}
