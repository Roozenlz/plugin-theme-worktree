package top.roozen.themeworktree.core;

import java.time.Duration;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.controller.Controller;
import run.halo.app.extension.controller.ControllerBuilder;
import run.halo.app.extension.controller.Reconciler;
import top.roozen.themeworktree.config.WorktreeSettingsService;
import top.roozen.themeworktree.extension.ThemeWorktree;

@Slf4j
@Component
@RequiredArgsConstructor
public class ConfigMapMirrorReconciler implements Reconciler<Reconciler.Request> {

    static final Duration REQUEUE_BACKOFF = Duration.ofSeconds(5);
    static final String PLUGIN_CONFIGMAP_NAME = "plugin-theme-worktree-configmap";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final ExtensionClient client;
    private final WorktreeRegistry registry;
    private final ConfigMapMirrorService mirrorService;
    private final WorktreeSettingsService settingsService;

    @Override
    public Result reconcile(Request request) {
        String configMapName = request.name();
        if (StringUtils.isBlank(configMapName)) {
            return Result.doNotRetry();
        }
        // Invalidate cached plugin settings immediately when settings ConfigMap updates
        if (PLUGIN_CONFIGMAP_NAME.equals(configMapName)) {
            settingsService.invalidate();
            return Result.doNotRetry();
        }
        if (configMapName.startsWith("plugin-") || !registry.isTrackedBaseConfigMap(configMapName)) {
            return Result.doNotRetry();
        }

        Set<String> baseThemeNames = registry.getBaseThemesForConfigMap(configMapName);
        if (baseThemeNames.isEmpty()) {
            return Result.doNotRetry();
        }

        var cmOpt = client.fetch(ConfigMap.class, configMapName);
        if (cmOpt.isEmpty()) {
            return Result.doNotRetry();
        }
        ConfigMap cm = cmOpt.get();
        if (cm.getMetadata() != null
            && cm.getMetadata().getLabels() != null
            && "true".equalsIgnoreCase(cm.getMetadata().getLabels().get(ThemeWorktree.MANAGED_LABEL))) {
            return Result.doNotRetry();
        }

        boolean needsRetry = false;
        for (String baseThemeName : baseThemeNames) {
            var targets = registry.listByBaseTheme(baseThemeName);
            for (var wt : targets) {
                if (!wt.enabled()
                    || wt.configMode() != ThemeWorktree.ConfigMode.MIRROR
                    || StringUtils.isBlank(wt.shadowConfigMapName())) {
                    continue;
                }
                try {
                    var outcome = mirrorService.mirrorDataToShadowOutcome(wt.shadowConfigMapName(), cm.getData())
                        .block(TIMEOUT);
                    if (outcome == null || outcome.isFailed()) {
                        needsRetry = true;
                        log.warn(
                            "Mirroring ConfigMap {} -> {} failed: {}",
                            configMapName,
                            wt.shadowConfigMapName(),
                            outcome != null ? outcome.message() : "null outcome"
                        );
                    } else if (outcome.isUpdated()) {
                        mirrorService.stampMirroredTime(wt.name()).block(TIMEOUT);
                        log.debug("Mirrored base ConfigMap {} -> {}", configMapName, wt.shadowConfigMapName());
                    }
                } catch (Exception e) {
                    needsRetry = true;
                    log.warn("Error mirroring ConfigMap {} -> {}: {}", configMapName, wt.shadowConfigMapName(), e.getMessage());
                }
            }
        }
        return needsRetry ? Result.requeue(REQUEUE_BACKOFF) : Result.doNotRetry();
    }

    boolean shouldWatchConfigMap(ConfigMap cm) {
        if (cm == null || cm.getMetadata() == null || StringUtils.isBlank(cm.getMetadata().getName())) {
            return false;
        }
        String name = cm.getMetadata().getName();
        return PLUGIN_CONFIGMAP_NAME.equals(name) || registry.isTrackedBaseConfigMap(name);
    }

    @Override
    public Controller setupWith(ControllerBuilder builder) {
        return builder
            .extension(new ConfigMap())
            .syncAllOnStart(false)
            .onAddMatcher(ext -> ext instanceof ConfigMap cm && shouldWatchConfigMap(cm))
            .onUpdateMatcher(ext -> ext instanceof ConfigMap cm && shouldWatchConfigMap(cm))
            .build();
    }
}
