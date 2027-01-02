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

    public enum MirrorStatus {
        UPDATED,
        UNCHANGED,
        FAILED
    }

    public record MirrorOutcome(MirrorStatus status, String message) {
        public boolean isUpdated() {
            return status == MirrorStatus.UPDATED;
        }

        public boolean isFailed() {
            return status == MirrorStatus.FAILED;
        }
    }

    private final ReactiveExtensionClient client;

    public Mono<Boolean> mirrorBaseToShadow(ThemeWorktree wt) {
        return mirrorBaseToShadowOutcome(wt).map(MirrorOutcome::isUpdated);
    }

    public Mono<MirrorOutcome> mirrorBaseToShadowOutcome(ThemeWorktree wt) {
        if (wt == null || wt.getSpec() == null || wt.getStatus() == null) {
            return Mono.just(new MirrorOutcome(MirrorStatus.FAILED, "缺少主主题或影子 ConfigMap 配置"));
        }
        String baseThemeName = wt.getSpec().getBaseThemeName();
        String shadowConfigMapName = wt.getStatus().getShadowConfigMapName();
        if (StringUtils.isAnyBlank(baseThemeName, shadowConfigMapName)) {
            return Mono.just(new MirrorOutcome(MirrorStatus.FAILED, "缺少主主题名或影子 ConfigMap 名"));
        }
        return client.fetch(Theme.class, baseThemeName)
            .filter(theme -> !WorktreeOverlayManager.isManagedShadow(theme))
            .flatMap(theme -> {
                String baseConfigMapName = theme.getSpec() != null ? theme.getSpec().getConfigMapName() : null;
                if (StringUtils.isBlank(baseConfigMapName)) {
                    return Mono.just(new MirrorOutcome(
                        MirrorStatus.FAILED, "主主题未声明 ConfigMap: " + baseThemeName
                    ));
                }
                if (baseConfigMapName.equals(shadowConfigMapName)) {
                    log.warn("Guard triggered: refusing to mirror ConfigMap onto itself ({})", baseConfigMapName);
                    return Mono.just(new MirrorOutcome(
                        MirrorStatus.FAILED, "拒绝将 ConfigMap 镜像到自身: " + baseConfigMapName
                    ));
                }
                return client.fetch(ConfigMap.class, baseConfigMapName)
                    .flatMap(baseCm -> upsertShadowConfigMapOutcome(shadowConfigMapName, baseCm.getData()))
                    .defaultIfEmpty(new MirrorOutcome(
                        MirrorStatus.FAILED, "未找到主主题 ConfigMap: " + baseConfigMapName
                    ));
            })
            .defaultIfEmpty(new MirrorOutcome(MirrorStatus.FAILED, "未找到主主题: " + baseThemeName))
            .onErrorResume(e -> {
                log.warn("Failed to mirror base ConfigMap for {}: {}", baseThemeName, e.getMessage());
                return Mono.just(new MirrorOutcome(MirrorStatus.FAILED, "镜像 ConfigMap 失败: " + e.getMessage()));
            });
    }

    public Mono<Boolean> mirrorDataToShadow(String shadowConfigMapName, Map<String, String> sourceData) {
        return mirrorDataToShadowOutcome(shadowConfigMapName, sourceData).map(MirrorOutcome::isUpdated);
    }

    public Mono<MirrorOutcome> mirrorDataToShadowOutcome(String shadowConfigMapName, Map<String, String> sourceData) {
        if (StringUtils.isBlank(shadowConfigMapName)) {
            return Mono.just(new MirrorOutcome(MirrorStatus.FAILED, "影子 ConfigMap 名不能为空"));
        }
        return upsertShadowConfigMapOutcome(shadowConfigMapName, sourceData);
    }

    private Mono<MirrorOutcome> upsertShadowConfigMapOutcome(String shadowConfigMapName, Map<String, String> sourceData) {
        Map<String, String> copied = sourceData != null ? new HashMap<>(sourceData) : new HashMap<>();
        return upsertShadowConfigMapWithRetry(shadowConfigMapName, copied, 0)
            .map(updated -> updated
                ? new MirrorOutcome(MirrorStatus.UPDATED, "已从主主题同步最新配置")
                : new MirrorOutcome(MirrorStatus.UNCHANGED, "配置与主主题一致（无需更新）"))
            .onErrorResume(e -> {
                log.warn("Failed to mirror ConfigMap {}: {}", shadowConfigMapName, e.getMessage());
                return Mono.just(new MirrorOutcome(MirrorStatus.FAILED, "镜像 ConfigMap 失败: " + e.getMessage()));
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
