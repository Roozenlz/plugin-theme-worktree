package top.roozen.themeworktree.core;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Theme;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.MetadataOperator;
import run.halo.app.extension.ReactiveExtensionClient;
import top.roozen.themeworktree.extension.ThemeWorktree;

@Slf4j
@Component
@RequiredArgsConstructor
public class ConfigMapMirrorService {

    static final int MAX_OPTIMISTIC_RETRIES = 3;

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
        return upsertShadowConfigMapWithRetry(shadowConfigMapName, copied, 0)
            .onErrorResume(e -> {
                log.warn("Failed to mirror ConfigMap {}: {}", shadowConfigMapName, e.getMessage());
                return Mono.just(false);
            });
    }

    private Mono<Boolean> upsertShadowConfigMapWithRetry(
        String shadowConfigMapName,
        Map<String, String> copied,
        int attempt
    ) {
        return client.fetch(ConfigMap.class, shadowConfigMapName)
            .flatMap(existing -> {
                MetadataOperator meta = existing.getMetadata() != null ? existing.getMetadata() : new Metadata();
                Map<String, String> labels = meta.getLabels() != null
                    ? new HashMap<>(meta.getLabels())
                    : new HashMap<>();
                boolean hasManagedLabel = "true".equalsIgnoreCase(labels.get(ThemeWorktree.MANAGED_LABEL));
                boolean dataChanged = !copied.equals(existing.getData());
                if (!dataChanged && hasManagedLabel) {
                    return Mono.just(false);
                }
                if (!hasManagedLabel) {
                    labels.put(ThemeWorktree.MANAGED_LABEL, "true");
                    meta.setLabels(labels);
                    existing.setMetadata(meta);
                }
                if (dataChanged) {
                    existing.setData(new HashMap<>(copied));
                }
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
                cm.setData(new HashMap<>(copied));
                return client.create(cm).thenReturn(true);
            }))
            .onErrorResume(e -> {
                if (isRetryableConflict(e) && attempt < MAX_OPTIMISTIC_RETRIES) {
                    log.debug(
                        "Retrying ConfigMap mirror for {} after conflict (attempt {}/{}): {}",
                        shadowConfigMapName, attempt + 1, MAX_OPTIMISTIC_RETRIES, e.getMessage()
                    );
                    return Mono.defer(() -> upsertShadowConfigMapWithRetry(shadowConfigMapName, copied, attempt + 1));
                }
                return Mono.error(e);
            });
    }

    private static boolean isRetryableConflict(Throwable error) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth < 5) {
            if (cursor instanceof OptimisticLockingFailureException
                || cursor instanceof DuplicateKeyException) {
                return true;
            }
            String simpleName = cursor.getClass().getSimpleName();
            if ("OptimisticLockingFailureException".equals(simpleName)
                || "DuplicateNameException".equals(simpleName)) {
                return true;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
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
