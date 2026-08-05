package ch.vorburger.mariadb4j.intellij;

import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@Service(Service.Level.PROJECT)
@State(name = "MariaDB4jSettings", storages = @Storage("mariadb4j.xml"))
public final class MariaDB4jSettings implements PersistentStateComponent<MariaDB4jSettings.State> {

    public static class State {
        public int port = 3306;
        public boolean autoStart = false;
        public boolean autoStop = true;
        public String databaseName = "test";
    }

    private State myState = new State();

    public static MariaDB4jSettings getInstance(Project project) {
        return project.getService(MariaDB4jSettings.class);
    }

    @Override
    public @Nullable State getState() {
        return myState;
    }

    @Override
    public void loadState(@NotNull State state) {
        myState = state;
    }
}
