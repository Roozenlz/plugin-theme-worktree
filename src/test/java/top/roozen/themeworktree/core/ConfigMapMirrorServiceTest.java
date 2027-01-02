package top.roozen.themeworktree.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.OptimisticLockingFailureException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Theme;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import top.roozen.themeworktree.extension.ThemeWorktree;

class ConfigMapMirrorServiceTest {

    private ConfigMap makeConfigMap(String name, Map<String, String> data, Map<String, String> labels) {
        var cm = new ConfigMap();
        var meta = new Metadata();
        meta.setName(name);
        if (labels != null) {
            meta.setLabels(new HashMap<>(labels));
        }
        cm.setMetadata(meta);
        cm.setData(new HashMap<>(data));
        return cm;
    }

    @Test
    void backfillsManagedLabelEvenWhenDataIsUnchangedAndPreservesExistingLabels() {
        var client = mock(ReactiveExtensionClient.class);
        var existing = makeConfigMap("wt-demo-feat-config", Map.of("k", "v"), Map.of("custom", "keep"));
        when(client.fetch(ConfigMap.class, "wt-demo-feat-config")).thenReturn(Mono.just(existing));
        when(client.update(any(ConfigMap.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var service = new ConfigMapMirrorService(client);
        Boolean updated = service.mirrorDataToShadow("wt-demo-feat-config", Map.of("k", "v")).block();

        assertThat(updated).isTrue();
        ArgumentCaptor<ConfigMap> captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client).update(captor.capture());
        assertThat(captor.getValue().getMetadata().getLabels())
            .containsEntry("custom", "keep")
            .containsEntry(ThemeWorktree.MANAGED_LABEL, "true");
    }

    @Test
    void skipsUpdateWhenDataMatchesAndManagedLabelAlreadyPresent() {
        var client = mock(ReactiveExtensionClient.class);
        var existing = makeConfigMap(
            "wt-demo-feat-config",
            Map.of("k", "v"),
            Map.of(ThemeWorktree.MANAGED_LABEL, "true")
        );
        when(client.fetch(ConfigMap.class, "wt-demo-feat-config")).thenReturn(Mono.just(existing));

        var service = new ConfigMapMirrorService(client);
        Boolean updated = service.mirrorDataToShadow("wt-demo-feat-config", Map.of("k", "v")).block();

        assertThat(updated).isFalse();
        verify(client, never()).update(any(ConfigMap.class));
    }

    @Test
    void retriesOptimisticLockingFailureUpToThreeTimesAndSucceeds() {
        var client = mock(ReactiveExtensionClient.class);
        AtomicInteger fetchCount = new AtomicInteger(0);
        AtomicInteger updateCount = new AtomicInteger(0);

        when(client.fetch(ConfigMap.class, "wt-demo-feat-config")).thenAnswer(inv -> {
            int n = fetchCount.incrementAndGet();
            return Mono.just(makeConfigMap("wt-demo-feat-config", Map.of("v", String.valueOf(n)), null));
        });
        when(client.update(any(ConfigMap.class))).thenAnswer(inv -> {
            int n = updateCount.incrementAndGet();
            if (n <= 2) {
                return Mono.error(new OptimisticLockingFailureException("version mismatch #" + n));
            }
            return Mono.just(inv.getArgument(0));
        });

        var service = new ConfigMapMirrorService(client);
        Boolean updated = service.mirrorDataToShadow("wt-demo-feat-config", Map.of("v", "latest")).block();

        assertThat(updated).isTrue();
        assertThat(fetchCount.get()).isEqualTo(3);
        assertThat(updateCount.get()).isEqualTo(3);
    }

    @Test
    void returnsFalseAfterExhaustingOptimisticLockRetries() {
        var client = mock(ReactiveExtensionClient.class);
        when(client.fetch(ConfigMap.class, "wt-demo-feat-config"))
            .thenAnswer(inv -> Mono.just(makeConfigMap("wt-demo-feat-config", Map.of("a", "1"), null)));
        when(client.update(any(ConfigMap.class)))
            .thenReturn(Mono.error(new OptimisticLockingFailureException("persistent conflict")));

        var service = new ConfigMapMirrorService(client);
        Boolean updated = service.mirrorDataToShadow("wt-demo-feat-config", Map.of("a", "2")).block();

        assertThat(updated).isFalse();
        verify(client, times(ConfigMapMirrorService.MAX_OPTIMISTIC_RETRIES + 1)).fetch(ConfigMap.class, "wt-demo-feat-config");
    }

    @Test
    void refusesSelfMirrorWhenBaseAndShadowConfigMapNamesMatch() {
        var client = mock(ReactiveExtensionClient.class);
        var base = new Theme();
        base.setMetadata(new Metadata());
        base.getMetadata().setName("theme-demo");
        var baseSpec = new Theme.ThemeSpec();
        baseSpec.setConfigMapName("shared-config");
        base.setSpec(baseSpec);
        when(client.fetch(Theme.class, "theme-demo")).thenReturn(Mono.just(base));

        var wt = new ThemeWorktree();
        var spec = new ThemeWorktree.Spec();
        spec.setBaseThemeName("theme-demo");
        wt.setSpec(spec);
        var status = new ThemeWorktree.Status();
        status.setShadowConfigMapName("shared-config");
        wt.setStatus(status);

        var service = new ConfigMapMirrorService(client);
        assertThat(service.mirrorBaseToShadow(wt).block()).isFalse();
        var outcome = service.mirrorBaseToShadowOutcome(wt).block();
        assertThat(outcome).isNotNull();
        assertThat(outcome.status()).isEqualTo(ConfigMapMirrorService.MirrorStatus.FAILED);
        assertThat(outcome.message()).contains("镜像到自身");
        verify(client, never()).update(any(ConfigMap.class));
        verify(client, never()).create(any(ConfigMap.class));
    }

    @Test
    void returnsThreeStateMirrorOutcome() {
        var client = mock(ReactiveExtensionClient.class);
        var service = new ConfigMapMirrorService(client);

        // UNCHANGED when data matches and MANAGED_LABEL is already set
        var cm = makeConfigMap("wt-demo-config", Map.of("a", "1"), Map.of(ThemeWorktree.MANAGED_LABEL, "true"));
        when(client.fetch(ConfigMap.class, "wt-demo-config")).thenReturn(Mono.just(cm));
        var unchanged = service.mirrorDataToShadowOutcome("wt-demo-config", Map.of("a", "1")).block();
        assertThat(unchanged.status()).isEqualTo(ConfigMapMirrorService.MirrorStatus.UNCHANGED);

        // UPDATED when data changes
        when(client.update(any(ConfigMap.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        var updated = service.mirrorDataToShadowOutcome("wt-demo-config", Map.of("a", "2")).block();
        assertThat(updated.status()).isEqualTo(ConfigMapMirrorService.MirrorStatus.UPDATED);

        // FAILED when base theme is missing
        when(client.fetch(Theme.class, "missing-theme")).thenReturn(Mono.empty());
        var wt = new ThemeWorktree();
        var spec = new ThemeWorktree.Spec();
        spec.setBaseThemeName("missing-theme");
        wt.setSpec(spec);
        var status = new ThemeWorktree.Status();
        status.setShadowConfigMapName("wt-demo-config");
        wt.setStatus(status);
        var failed = service.mirrorBaseToShadowOutcome(wt).block();
        assertThat(failed.status()).isEqualTo(ConfigMapMirrorService.MirrorStatus.FAILED);
        assertThat(failed.message()).contains("missing-theme");
    }
}
