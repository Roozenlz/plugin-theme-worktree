package top.roozen.themeworktree.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Theme;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.controller.Reconciler;
import top.roozen.themeworktree.config.WorktreeSettingsService;
import top.roozen.themeworktree.extension.ThemeWorktree;

class ConfigMapMirrorReconcilerTest {

    private ConfigMap makeCm(String name, Map<String, String> data, Map<String, String> labels) {
        var cm = new ConfigMap();
        var meta = new Metadata();
        meta.setName(name);
        if (labels != null) {
            meta.setLabels(labels);
        }
        cm.setMetadata(meta);
        cm.setData(data);
        return cm;
    }

    private ThemeWorktree makeWt(String name, String slug, ThemeWorktree.ConfigMode mode) {
        var wt = new ThemeWorktree();
        var meta = new Metadata();
        meta.setName(name);
        wt.setMetadata(meta);
        var spec = new ThemeWorktree.Spec();
        spec.setSlug(slug);
        spec.setBaseThemeName("theme-demo");
        spec.setWorktreePath("/worktrees/" + slug);
        spec.setConfigMode(mode);
        spec.setEnabled(true);
        wt.setSpec(spec);
        var status = new ThemeWorktree.Status();
        status.setShadowThemeName(name);
        status.setShadowConfigMapName(name + "-config");
        status.setPhase(ThemeWorktree.Phase.READY);
        wt.setStatus(status);
        return wt;
    }

    @Test
    void invalidatesSettingsCacheWhenPluginConfigMapUpdates() {
        var client = mock(ExtensionClient.class);
        var registry = new WorktreeRegistry();
        var mirror = mock(ConfigMapMirrorService.class);
        var settings = mock(WorktreeSettingsService.class);

        var reconciler = new ConfigMapMirrorReconciler(client, registry, mirror, settings);
        var result = reconciler.reconcile(new Reconciler.Request(ConfigMapMirrorReconciler.PLUGIN_CONFIGMAP_NAME));

        assertThat(result).isEqualTo(Reconciler.Result.doNotRetry());
        verify(settings).invalidate();
        verifyNoInteractions(client, mirror);
    }

    @Test
    void ignoresUntrackedConfigMapsWithoutListingThemes() {
        var client = mock(ExtensionClient.class);
        var registry = new WorktreeRegistry();
        registry.replaceTrackedBaseConfigMapMappings(Map.of("theme-demo-config", Set.of("theme-demo")));
        var mirror = mock(ConfigMapMirrorService.class);
        var settings = mock(WorktreeSettingsService.class);

        var reconciler = new ConfigMapMirrorReconciler(client, registry, mirror, settings);
        var result = reconciler.reconcile(new Reconciler.Request("unrelated-configmap"));

        assertThat(result).isEqualTo(Reconciler.Result.doNotRetry());
        verify(client, never()).listAll(any(), any(ListOptions.class), any(Sort.class));
        verifyNoInteractions(mirror);
        assertThat(reconciler.shouldWatchConfigMap(makeCm("unrelated-configmap", Map.of(), null))).isFalse();
        assertThat(reconciler.shouldWatchConfigMap(makeCm("theme-demo-config", Map.of(), null))).isTrue();
        assertThat(reconciler.shouldWatchConfigMap(makeCm(ConfigMapMirrorReconciler.PLUGIN_CONFIGMAP_NAME, Map.of(), null))).isTrue();
    }

    @Test
    void mirrorsOnlyMirrorWorktreesAndSkipsIsolatedWithoutListingThemes() {
        var client = mock(ExtensionClient.class);
        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(
            makeWt("wt-demo-mirror", "mirror", ThemeWorktree.ConfigMode.MIRROR),
            makeWt("wt-demo-iso", "iso", ThemeWorktree.ConfigMode.ISOLATED)
        ));
        registry.replaceTrackedBaseConfigMapMappings(Map.of("theme-demo-config", Set.of("theme-demo")));

        when(client.fetch(ConfigMap.class, "theme-demo-config"))
            .thenReturn(Optional.of(makeCm("theme-demo-config", Map.of("k", "v"), null)));

        var mirror = mock(ConfigMapMirrorService.class);
        when(mirror.mirrorDataToShadowOutcome("wt-demo-mirror-config", Map.of("k", "v")))
            .thenReturn(Mono.just(new ConfigMapMirrorService.MirrorOutcome(
                ConfigMapMirrorService.MirrorStatus.UPDATED, "ok")));
        when(mirror.stampMirroredTime("wt-demo-mirror")).thenReturn(Mono.empty());

        var settings = mock(WorktreeSettingsService.class);
        var reconciler = new ConfigMapMirrorReconciler(client, registry, mirror, settings);
        var result = reconciler.reconcile(new Reconciler.Request("theme-demo-config"));

        assertThat(result).isEqualTo(Reconciler.Result.doNotRetry());
        verify(mirror).mirrorDataToShadowOutcome("wt-demo-mirror-config", Map.of("k", "v"));
        verify(mirror).stampMirroredTime("wt-demo-mirror");
        verify(mirror, never()).mirrorDataToShadowOutcome("wt-demo-iso-config", Map.of("k", "v"));
        verify(client, never()).listAll(Theme.class, ListOptions.builder().build(), Sort.unsorted());
    }

    @Test
    void requeuesWithBackoffWhenMirrorFails() {
        var client = mock(ExtensionClient.class);
        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(makeWt("wt-demo-mirror", "mirror", ThemeWorktree.ConfigMode.MIRROR)));
        registry.replaceTrackedBaseConfigMapMappings(Map.of("theme-demo-config", Set.of("theme-demo")));

        when(client.fetch(ConfigMap.class, "theme-demo-config"))
            .thenReturn(Optional.of(makeCm("theme-demo-config", Map.of("k", "v"), null)));

        var mirror = mock(ConfigMapMirrorService.class);
        when(mirror.mirrorDataToShadowOutcome(anyString(), anyMap()))
            .thenReturn(Mono.just(new ConfigMapMirrorService.MirrorOutcome(
                ConfigMapMirrorService.MirrorStatus.FAILED, "conflict")));

        var settings = mock(WorktreeSettingsService.class);
        var reconciler = new ConfigMapMirrorReconciler(client, registry, mirror, settings);
        var result = reconciler.reconcile(new Reconciler.Request("theme-demo-config"));

        assertThat(result.reEnqueue()).isTrue();
        assertThat(result.retryAfter()).isEqualTo(ConfigMapMirrorReconciler.REQUEUE_BACKOFF);
        verify(mirror, never()).stampMirroredTime(anyString());
    }
}
