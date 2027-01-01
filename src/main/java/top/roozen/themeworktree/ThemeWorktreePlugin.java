package top.roozen.themeworktree;

import org.springframework.stereotype.Component;
import run.halo.app.extension.SchemeManager;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;
import top.roozen.themeworktree.extension.ThemeWorktree;

@Component
public class ThemeWorktreePlugin extends BasePlugin {

    private final SchemeManager schemeManager;
    private final WorktreeStartupLifecycle startupLifecycle;

    public ThemeWorktreePlugin(
        PluginContext pluginContext,
        SchemeManager schemeManager,
        WorktreeStartupLifecycle startupLifecycle
    ) {
        super(pluginContext);
        this.schemeManager = schemeManager;
        this.startupLifecycle = startupLifecycle;
    }

    @Override
    public void start() {
        schemeManager.register(ThemeWorktree.class);
        startupLifecycle.onPluginStarted();
    }

    @Override
    public void stop() {
        startupLifecycle.onPluginStopped();
        schemeManager.unregister(schemeManager.get(ThemeWorktree.class));
    }
}
