package ch.vorburger.mariadb4j.intellij;

import com.intellij.openapi.options.Configurable;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.*;

public class MariaDB4jConfigurable implements Configurable {
    private final Project project;
    private JPanel mainPanel;
    private JTextField portField;
    private JCheckBox autoStartCheckBox;
    private JCheckBox autoStopCheckBox;
    private JTextField dbNameField;

    public MariaDB4jConfigurable(Project project) {
        this.project = project;
    }

    @Nls(capitalization = Nls.Capitalization.Title)
    @Override
    public String getDisplayName() {
        return "MariaDB4j";
    }

    @Nullable
    @Override
    public JComponent createComponent() {
        mainPanel = new JPanel(new GridLayout(4, 2));
        
        mainPanel.add(new JLabel("Database Port:"));
        portField = new JTextField();
        mainPanel.add(portField);
        
        mainPanel.add(new JLabel("Auto Start with Project:"));
        autoStartCheckBox = new JCheckBox();
        mainPanel.add(autoStartCheckBox);
        
        mainPanel.add(new JLabel("Auto Stop on Project Close:"));
        autoStopCheckBox = new JCheckBox();
        mainPanel.add(autoStopCheckBox);
        
        mainPanel.add(new JLabel("Default Database Name:"));
        dbNameField = new JTextField();
        mainPanel.add(dbNameField);
        
        return mainPanel;
    }

    @Override
    public boolean isModified() {
        MariaDB4jSettings.State state = MariaDB4jSettings.getInstance(project).getState();
        return !portField.getText().equals(String.valueOf(state.port)) ||
               autoStartCheckBox.isSelected() != state.autoStart ||
               autoStopCheckBox.isSelected() != state.autoStop ||
               !dbNameField.getText().equals(state.databaseName);
    }

    @Override
    public void apply() {
        MariaDB4jSettings.State state = MariaDB4jSettings.getInstance(project).getState();
        try {
            state.port = Integer.parseInt(portField.getText());
        } catch (NumberFormatException ignored) {}
        state.autoStart = autoStartCheckBox.isSelected();
        state.autoStop = autoStopCheckBox.isSelected();
        state.databaseName = dbNameField.getText();
    }

    @Override
    public void reset() {
        MariaDB4jSettings.State state = MariaDB4jSettings.getInstance(project).getState();
        portField.setText(String.valueOf(state.port));
        autoStartCheckBox.setSelected(state.autoStart);
        autoStopCheckBox.setSelected(state.autoStop);
        dbNameField.setText(state.databaseName);
    }
}
