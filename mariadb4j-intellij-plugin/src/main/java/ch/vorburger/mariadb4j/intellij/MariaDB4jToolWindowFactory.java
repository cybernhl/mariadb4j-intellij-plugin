package ch.vorburger.mariadb4j.intellij;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.awt.*;

public class MariaDB4jToolWindowFactory implements ToolWindowFactory {

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        MariaDB4jToolWindowContent toolWindowContent = new MariaDB4jToolWindowContent(project);
        Content content = ContentFactory.getInstance().createContent(toolWindowContent.getContentPanel(), "", false);
        toolWindow.getContentManager().addContent(content);
    }

    private static class MariaDB4jToolWindowContent {
        private final JPanel contentPanel = new JPanel();
        private final JButton startButton = new JButton("Start MariaDB");
        private final JButton stopButton = new JButton("Stop MariaDB");
        private final JButton loadSqlButton = new JButton("Load SQL");
        private final JButton resetMockButton = new JButton("Reset & Mock");
        private final JButton verifyButton = new JButton("Verify Content");
        private final JButton copyUrlButton = new JButton("Copy JDBC URL");
        private final JButton autoConnectButton = new JButton("Auto Connect");
        private final JLabel statusLabel = new JLabel("Status: Stopped");

        public MariaDB4jToolWindowContent(Project project) {
            contentPanel.setLayout(new BorderLayout());
            
            JPanel controls = new JPanel();
            controls.setLayout(new GridLayout(3, 2));
            controls.add(startButton);
            controls.add(stopButton);
            controls.add(loadSqlButton);
            controls.add(resetMockButton);
            controls.add(verifyButton);
            controls.add(copyUrlButton);
            controls.add(autoConnectButton);
            
            contentPanel.add(statusLabel, BorderLayout.NORTH);
            contentPanel.add(controls, BorderLayout.CENTER);

            MariaDB4jProjectService service = project.getService(MariaDB4jProjectService.class);

            startButton.addActionListener(e -> {
                service.startDB();
                updateStatus(service);
            });

            stopButton.addActionListener(e -> {
                service.stopDB();
                updateStatus(service);
            });

            loadSqlButton.addActionListener(e -> {
                service.loadSql();
            });

            resetMockButton.addActionListener(e -> {
                service.resetAndMock();
            });

            verifyButton.addActionListener(e -> {
                service.verifyDatabase();
            });

            copyUrlButton.addActionListener(e -> {
                String url = service.getJdbcUrl();
                java.awt.datatransfer.StringSelection selection = new java.awt.datatransfer.StringSelection(url);
                java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(selection, selection);
            });

            autoConnectButton.addActionListener(e -> {
                service.integrateWithDatabaseExplorer();
            });
            
            updateStatus(service);
        }

        private void updateStatus(MariaDB4jProjectService service) {
            boolean running = service.isRunning();
            statusLabel.setText("Status: " + (running ? "Running" : "Stopped"));
            startButton.setEnabled(!running);
            stopButton.setEnabled(running);
            loadSqlButton.setEnabled(running);
            resetMockButton.setEnabled(running);
            verifyButton.setEnabled(running);
            copyUrlButton.setEnabled(running);
            autoConnectButton.setEnabled(running);
        }

        public JPanel getContentPanel() {
            return contentPanel;
        }
    }
}
