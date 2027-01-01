package top.roozen.themeworktree.core;

import java.time.Duration;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import run.halo.app.core.extension.Theme;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.controller.Controller;
import run.halo.app.extension.controller.ControllerBuilder;
import run.halo.app.extension.controller.Reconciler;
import top.roozen.themeworktree.config.WorktreeSettingsService;
import top.roozen.themeworktree.extension.ThemeWorktree;

@Slf4j
@Component
@RequiredArgsConstructor
public class ConfigMapMirrorReconciler implements Reconciler<Reconciler.Request> {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String PLUGIN_CONFIGMAP_NAME = "plugin-theme-worktree-configmap";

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
        if (registry.listRoutable().isEmpty() || configMapName.startsWith("plugin-")) {
            return Result.doNotRetry();
        }
        if (registry.hasTrackedBaseConfigMaps() && !registry.isTrackedBaseConfigMap(configMapName)) {
            return Result.doNotRetry();
        }

        var cmOpt = client.fetch(ConfigMap.class, configMapName);
        if (cmOpt.isEmpty()) {
            return Result.doNotRetry();
        }
        ConfigMap cm = cmOpt.get();
        if (cm.getMetadata().getLabels() != null
            && "true".equalsIgnoreCase(cm.getMetadata().getLabels().get(ThemeWorktree.MANAGED_LABEL))) {
            return Result.doNotRetry();
        }

        List<Theme> matchingThemes = client.listAll(Theme.class, ListOptions.builder().build(), Sort.unsorted())
            .stream()
            .filter(t -> !WorktreeOverlayManager.isManagedShadow(t))
            .filter(t -> t.getSpec() != null && configMapName.equals(t.getSpec().getConfigMapName()))
            .toList();

        for (Theme baseTheme : matchingThemes) {
            var targets = registry.listByBaseTheme(baseTheme.getMetadata().getName());
            for (var wt : targets) {
                if (!wt.enabled()
                    || wt.configMode() != ThemeWorktree.ConfigMode.MIRROR
                    || StringUtils.isBlank(wt.shadowConfigMapName())) {
                    continue;
                }
                try {
                    Boolean updated = mirrorService.mirrorDataToShadow(wt.shadowConfigMapName(), cm.getData())
                        .block(TIMEOUT);
                    if (Boolean.TRUE.equals(updated)) {
                        mirrorService.stampMirroredTime(wt.name()).block(TIMEOUT);
                        log.debug("Mirrored base ConfigMap {} -> {}", configMapName, wt.shadowConfigMapName());
                    }
                } catch (Exception e) {
                    log.warn("Error mirroring ConfigMap {} -> {}: {}", configMapName, wt.shadowConfigMapName(), e.getMessage());
                }
            }
        }
        return Result.doNotRetry();
    }

    @Override
    public Controller setupWith(ControllerBuilder builder) {
        return builder
            .extension(new ConfigMap())
            .build();
    }
}
