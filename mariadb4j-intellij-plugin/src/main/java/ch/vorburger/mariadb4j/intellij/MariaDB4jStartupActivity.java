package ch.vorburger.mariadb4j.intellij;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.startup.ProjectActivity;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class MariaDB4jStartupActivity implements ProjectActivity {
    @Nullable
    @Override
    public Object execute(@NotNull Project project, @NotNull Continuation<? super Unit> continuation) {
        MariaDB4jSettings settings = MariaDB4jSettings.getInstance(project);
        MariaDB4jSettings.State state = settings.getState();
        if (state != null && state.autoStart) {
            MariaDB4jProjectService service = project.getService(MariaDB4jProjectService.class);
            service.startDB();
        }
        return Unit.INSTANCE;
    }
}
