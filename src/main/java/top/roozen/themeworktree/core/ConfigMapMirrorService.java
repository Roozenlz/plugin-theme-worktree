package top.roozen.themeworktree.core;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Theme;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import top.roozen.themeworktree.extension.ThemeWorktree;

@Slf4j
@Component
@RequiredArgsConstructor
public class ConfigMapMirrorService {

    private final ReactiveExtensionClient client;

    public Mono<Boolean> mirrorBaseToShadow(ThemeWorktree wt) {
        if (wt == null || wt.getSpec() == null || wt.getStatus() == null) {
            return Mono.just(false);
        }
        String baseThemeName = wt.getSpec().getBaseThemeName();
        String shadowConfigMapName = wt.getStatus().getShadowConfigMapName();
        if (StringUtils.isAnyBlank(baseThemeName, shadowConfigMapName)) {
            return Mono.just(false);
        }
        return client.fetch(Theme.class, baseThemeName)
            .filter(theme -> !WorktreeOverlayManager.isManagedShadow(theme))
            .mapNotNull(theme -> theme.getSpec() != null ? theme.getSpec().getConfigMapName() : null)
            .filter(StringUtils::isNotBlank)
            .flatMap(baseConfigMapName -> {
                if (baseConfigMapName.equals(shadowConfigMapName)) {
                    log.warn("Guard triggered: refusing to mirror ConfigMap onto itself ({})", baseConfigMapName);
                    return Mono.just(false);
                }
                return client.fetch(ConfigMap.class, baseConfigMapName)
                    .flatMap(baseCm -> upsertShadowConfigMap(shadowConfigMapName, baseCm.getData()));
            })
            .defaultIfEmpty(false);
    }

    public Mono<Boolean> mirrorDataToShadow(String shadowConfigMapName, Map<String, String> sourceData) {
        if (StringUtils.isBlank(shadowConfigMapName)) {
            return Mono.just(false);
        }
        return upsertShadowConfigMap(shadowConfigMapName, sourceData);
    }

    private Mono<Boolean> upsertShadowConfigMap(String shadowConfigMapName, Map<String, String> sourceData) {
        Map<String, String> copied = sourceData != null ? new HashMap<>(sourceData) : new HashMap<>();
        return client.fetch(ConfigMap.class, shadowConfigMapName)
            .flatMap(existing -> {
                if (copied.equals(existing.getData())) {
                    return Mono.just(false);
                }
                existing.setData(copied);
                return client.update(existing).thenReturn(true);
            })
            .switchIfEmpty(Mono.defer(() -> {
                var cm = new ConfigMap();
                var meta = new Metadata();
                meta.setName(shadowConfigMapName);
                Map<String, String> labels = new HashMap<>();
                labels.put(ThemeWorktree.MANAGED_LABEL, "true");
                meta.setLabels(labels);
                cm.setMetadata(meta);
                cm.setData(copied);
                return client.create(cm).thenReturn(true);
            }))
            .onErrorResume(e -> {
                log.warn("Failed to mirror ConfigMap {}: {}", shadowConfigMapName, e.getMessage());
                return Mono.just(false);
            });
    }

    public Mono<Void> stampMirroredTime(String worktreeCrName) {
        if (StringUtils.isBlank(worktreeCrName)) {
            return Mono.empty();
        }
        return client.fetch(ThemeWorktree.class, worktreeCrName)
            .flatMap(wt -> {
                var status = wt.getStatus() != null ? wt.getStatus() : new ThemeWorktree.Status();
                status.setLastConfigMirroredAt(Instant.now());
                wt.setStatus(status);
                return client.update(wt);
            })
            .then();
    }
}
