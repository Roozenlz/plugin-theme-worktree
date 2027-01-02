package top.roozen.themeworktree.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Theme;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import top.roozen.themeworktree.config.WorktreePluginSettings;
import top.roozen.themeworktree.config.WorktreeSettingsService;
import top.roozen.themeworktree.extension.ThemeWorktree;

class WorktreeManagerServiceTest {

    private Theme baseTheme() {
        var theme = new Theme();
        var meta = new Metadata();
        meta.setName("theme-demo");
        theme.setMetadata(meta);
        var spec = new Theme.ThemeSpec();
        spec.setDisplayName("Demo");
        spec.setConfigMapName("theme-demo-configmap");
        theme.setSpec(spec);
        return theme;
    }

    private WorktreePluginSettings settingsWithRoot(Path root) {
        var settings = WorktreePluginSettings.defaults();
        var scanRoot = new WorktreePluginSettings.ScanRoot();
        scanRoot.setPath(root.toAbsolutePath().normalize().toString());
        scanRoot.setMaxDepth(2);
        settings.getBasic().setScanRoots(List.of(scanRoot));
        return settings;
    }

    private ThemeWorktree existingWorktree(Path wtDir, boolean enabled, String shadowThemeName) {
        var wt = new ThemeWorktree();
        var meta = new Metadata();
        meta.setName("wt-theme-demo-feat");
        wt.setMetadata(meta);
        var spec = new ThemeWorktree.Spec();
        spec.setSlug("feat");
        spec.setBaseThemeName("theme-demo");
        spec.setWorktreePath(wtDir.toAbsolutePath().normalize().toString());
        spec.setDisplayName("feat");
        spec.setEnabled(enabled);
        spec.setConfigMode(ThemeWorktree.ConfigMode.MIRROR);
        wt.setSpec(spec);
        var status = new ThemeWorktree.Status();
        status.setShadowThemeName(shadowThemeName);
        status.setShadowSettingName(shadowThemeName != null ? shadowThemeName + "-setting" : null);
        status.setShadowConfigMapName(shadowThemeName != null ? shadowThemeName + "-config" : null);
        status.setPhase(ThemeWorktree.Phase.READY);
        wt.setStatus(status);
        return wt;
    }

    @Test
    @SuppressWarnings("unchecked")
    void disablingWorktreeCleansShadowThemeAndClearsStatus(@TempDir Path tempDir) {
        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        var overlayManager = mock(WorktreeOverlayManager.class);
        when(overlayManager.getThemesRoot()).thenReturn(Path.of(".").toAbsolutePath().normalize().resolve("unused-themes"));
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        var existing = existingWorktree(tempDir, true, "wt-theme-demo-feat");
        when(client.fetch(ThemeWorktree.class, "wt-theme-demo-feat")).thenReturn(Mono.just(existing));
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(inv -> {
                Class<?> type = inv.getArgument(0);
                if (type.equals(Theme.class)) return Flux.just(baseTheme());
                if (type.equals(ThemeWorktree.class)) return Flux.just(existing);
                return Flux.empty();
            });
        when(overlayManager.cleanupShadowTheme("wt-theme-demo-feat")).thenReturn(Mono.empty());
        when(client.update(any(ThemeWorktree.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);
        var updated = service.update(
            "wt-theme-demo-feat",
            new WorktreeManagerService.UpdateRequest(null, null, null, false, null)
        ).block();

        assertThat(updated).isNotNull();
        assertThat(updated.isEnabled()).isFalse();
        assertThat(updated.getStatus().getShadowThemeName()).isNull();
        assertThat(updated.getStatus().getMessage()).isEqualTo("已禁用");
        verify(overlayManager).cleanupShadowTheme("wt-theme-demo-feat");
        verify(overlayManager, never()).ensureOverlayAndShadowTheme(any(), any(), any(Boolean.class), anyList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void scanDoesNotResurrectDisabledWorktree(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("worktrees"));
        Path wtDir = Files.createDirectories(root.resolve("feat"));
        Files.createDirectories(wtDir.resolve("templates"));
        Files.writeString(wtDir.resolve("theme.yaml"), """
            metadata:
              name: theme-demo
            spec:
              displayName: Demo
              version: 2.0.0
            """);

        var settings = settingsWithRoot(root);

        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        var overlayManager = mock(WorktreeOverlayManager.class);
        when(overlayManager.getThemesRoot()).thenReturn(tempDir.resolve("themes"));
        when(overlayManager.cleanupOrphanManagedShadows(anySet())).thenReturn(Mono.just(0));
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        var disabled = existingWorktree(wtDir, false, null);
        when(settingsService.getSettings()).thenReturn(Mono.just(settings));
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(inv -> {
                Class<?> type = inv.getArgument(0);
                if (type.equals(Theme.class)) return Flux.just(baseTheme());
                if (type.equals(ThemeWorktree.class)) return Flux.just(disabled);
                return Flux.empty();
            });
        when(client.update(any(ThemeWorktree.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);
        var result = service.scanAllRoots().block();

        assertThat(result).isNotNull();
        assertThat(result.discovered()).isEqualTo(1);
        assertThat(result.updated()).isEqualTo(1);
        verify(overlayManager, never()).ensureOverlayAndShadowTheme(any(), any(), any(Boolean.class), anyList());
        assertThat(registry.findRoutableBySlug("feat")).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void concurrentScanIsRejected() throws InterruptedException {
        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        var overlayManager = mock(WorktreeOverlayManager.class);
        when(overlayManager.getThemesRoot()).thenReturn(Path.of(".").toAbsolutePath().normalize().resolve("unused-themes"));
        when(overlayManager.cleanupOrphanManagedShadows(anySet())).thenReturn(Mono.just(0));
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(settingsService.getSettings()).thenAnswer(inv ->
            Mono.fromRunnable(() -> {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }).thenReturn(WorktreePluginSettings.defaults())
        );
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);

        var t = new Thread(() -> service.scanAllRoots().block());
        t.start();
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(() -> service.scanAllRoots().block())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("正在进行中");

        release.countDown();
        t.join(2000);
        assertThat(service.isScanning()).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void scanAutoCleansMissingRecordWhenEnabled(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("worktrees"));
        Path deletedDir = tempDir.resolve("worktrees").resolve("gone");

        var settings = settingsWithRoot(root);
        settings.getBasic().setAutoCleanupMissing(true);

        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        var overlayManager = mock(WorktreeOverlayManager.class);
        when(overlayManager.getThemesRoot()).thenReturn(tempDir.resolve("themes"));
        when(overlayManager.cleanupShadowTheme("wt-theme-demo-gone")).thenReturn(Mono.empty());
        when(overlayManager.cleanupOrphanManagedShadows(anySet())).thenReturn(Mono.just(0));
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        var stale = existingWorktree(deletedDir, true, "wt-theme-demo-gone");
        registry.replaceAll(List.of(stale));
        when(settingsService.getSettings()).thenReturn(Mono.just(settings));
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(inv -> {
                Class<?> type = inv.getArgument(0);
                if (type.equals(Theme.class)) return Flux.just(baseTheme());
                if (type.equals(ThemeWorktree.class)) return Flux.just(stale);
                return Flux.empty();
            });
        when(client.delete(stale)).thenReturn(Mono.just(stale));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);
        var result = service.scanAllRoots().block();

        assertThat(result).isNotNull();
        assertThat(result.markedMissing()).isEqualTo(1);
        verify(overlayManager).cleanupShadowTheme("wt-theme-demo-gone");
        verify(client).delete(stale);
        assertThat(registry.findRoutableBySlug("feat")).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void batchSyncAndReloadRunAcrossReadyWorktrees(@TempDir Path tempDir) {
        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(settingsWithRoot(tempDir)));
        var overlayManager = mock(WorktreeOverlayManager.class);
        when(overlayManager.getThemesRoot()).thenReturn(tempDir.resolve("themes"));
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        var wt = existingWorktree(tempDir, true, "wt-theme-demo-feat");
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(inv -> {
                Class<?> type = inv.getArgument(0);
                if (type.equals(Theme.class)) return Flux.just(baseTheme());
                if (type.equals(ThemeWorktree.class)) return Flux.just(wt);
                return Flux.empty();
            });
        when(client.fetch(ThemeWorktree.class, "wt-theme-demo-feat")).thenReturn(Mono.just(wt));
        when(mirrorService.mirrorBaseToShadow(any(ThemeWorktree.class))).thenReturn(Mono.just(true));
        when(mirrorService.mirrorBaseToShadowOutcome(any(ThemeWorktree.class)))
            .thenReturn(Mono.just(new ConfigMapMirrorService.MirrorOutcome(
                ConfigMapMirrorService.MirrorStatus.UPDATED, "已从主主题同步最新配置")));
        when(client.update(any(ThemeWorktree.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(overlayManager.ensureOverlayAndShadowTheme(
            any(ThemeWorktree.class), any(Theme.class), any(Boolean.class), anyList()))
            .thenReturn(Mono.just(new WorktreeOverlayManager.OverlayResult(
                "wt-theme-demo-feat", "wt-theme-demo-feat-setting", "wt-theme-demo-feat-config",
                true, true, java.time.Instant.now(), "2.0.0-wt-feat"
            )));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);

        var syncResult = service.syncConfigAll().block();
        assertThat(syncResult).isNotNull();
        assertThat(syncResult.total()).isEqualTo(1);
        assertThat(syncResult.succeeded()).isEqualTo(1);
        assertThat(syncResult.failed()).isZero();

        var reloadResult = service.reloadAll().block();
        assertThat(reloadResult).isNotNull();
        assertThat(reloadResult.total()).isEqualTo(1);
        assertThat(reloadResult.succeeded()).isEqualTo(1);
        assertThat(reloadResult.failed()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void scanSkipsHiddenSubdirectories(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectories(tempDir.resolve(".worktrees-root"));
        String manifest = """
            metadata:
              name: theme-demo
            spec:
              displayName: Demo
              version: 1.0.0
            """;

        Path validWt = Files.createDirectories(root.resolve("repo").resolve("feat-a"));
        Files.createDirectories(validWt.resolve("templates"));
        Files.writeString(validWt.resolve("theme.yaml"), manifest);

        Path hiddenStagingWt = Files.createDirectories(root.resolve(".staging-tmp").resolve("temp-wt"));
        Files.createDirectories(hiddenStagingWt.resolve("templates"));
        Files.writeString(hiddenStagingWt.resolve("theme.yaml"), manifest);

        var settings = settingsWithRoot(root);

        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        var overlayManager = mock(WorktreeOverlayManager.class);
        when(overlayManager.cleanupOrphanManagedShadows(anySet())).thenReturn(Mono.just(0));
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        when(settingsService.getSettings()).thenReturn(Mono.just(settings));
        when(overlayManager.getThemesRoot()).thenReturn(tempDir.resolve("themes"));
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(inv -> {
                Class<?> type = inv.getArgument(0);
                if (type.equals(Theme.class)) return Flux.just(baseTheme());
                return Flux.empty();
            });
        when(client.create(any(ThemeWorktree.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(client.update(any(ThemeWorktree.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(overlayManager.ensureOverlayAndShadowTheme(
            any(ThemeWorktree.class), any(Theme.class), any(Boolean.class), anyList()))
            .thenReturn(Mono.just(new WorktreeOverlayManager.OverlayResult(
                "wt-theme-demo-feat-a", "wt-theme-demo-feat-a-setting", "wt-theme-demo-feat-a-config",
                true, false, null, "1.0.0-wt-feat-a"
            )));
        when(mirrorService.mirrorBaseToShadow(any(ThemeWorktree.class))).thenReturn(Mono.just(true));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);
        var result = service.scanAllRoots().block();

        assertThat(result).isNotNull();
        assertThat(result.discovered()).isEqualTo(1);
        assertThat(result.created()).isEqualTo(1);
        assertThat(result.errors()).isEmpty();
        assertThat(registry.findRoutableBySlug("feat-a")).isPresent();
        assertThat(registry.findRoutableBySlug("temp-wt")).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void listAllExcludesSoftDeletedWorktrees(@TempDir Path tempDir) {
        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        var overlayManager = mock(WorktreeOverlayManager.class);
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        var active = existingWorktree(tempDir.resolve("active"), true, "wt-theme-demo-active");
        var deleted = existingWorktree(tempDir.resolve("deleted"), true, "wt-theme-demo-deleted");
        deleted.getMetadata().setName("wt-theme-demo-deleted");
        deleted.getMetadata().setDeletionTimestamp(java.time.Instant.now());

        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(active, deleted));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);
        var result = service.listAll().block();

        assertThat(result).isNotNull().hasSize(1);
        assertThat(result.get(0).getMetadata().getName()).isEqualTo("wt-theme-demo-feat");
    }

    @Test
    @SuppressWarnings("unchecked")
    void browseDirectoriesRespectsAllowedRootsAndDetectsThemes(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("worktrees"));
        Path repoDir = Files.createDirectories(root.resolve("repo-group"));
        Files.createDirectories(repoDir.resolve("sub-wt"));
        Path themeDir = Files.createDirectories(root.resolve("alpha-wt"));
        Files.createDirectories(themeDir.resolve("templates"));
        Files.writeString(themeDir.resolve("theme.yaml"), """
            metadata:
              name: theme-demo
            spec:
              displayName: Demo
              version: 1.0.0
            """);
        Files.createDirectories(root.resolve(".hidden-tmp"));
        Files.createDirectories(root.resolve("node_modules"));

        var settings = settingsWithRoot(root);

        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        var overlayManager = mock(WorktreeOverlayManager.class);
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        when(settingsService.getSettings()).thenReturn(Mono.just(settings));
        when(overlayManager.getThemesRoot()).thenReturn(tempDir.resolve("themes"));
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);

        var browse = service.browseDirectories(null).block();
        assertThat(browse).isNotNull();
        assertThat(browse.entries()).hasSize(2);
        assertThat(browse.entries().get(0).name()).isEqualTo("alpha-wt");
        assertThat(browse.entries().get(0).hasThemeYaml()).isTrue();
        assertThat(browse.entries().get(0).baseThemeName()).isEqualTo("theme-demo");
        assertThat(browse.entries().get(0).hasTemplates()).isTrue();
        assertThat(browse.entries().get(1).name()).isEqualTo("repo-group");
        assertThat(browse.entries().get(1).hasThemeYaml()).isFalse();
        assertThat(browse.entries().get(1).hasChildren()).isTrue();

        assertThatThrownBy(() -> service.browseDirectories(tempDir.toString()).block())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("扫描根目录");
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncRejectsWorktreePathOutsideAllowedRoots(@TempDir Path tempDir) {
        Path allowedRoot = tempDir.resolve("allowed");
        Path tamperedDir = tempDir.resolve("outside");

        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(settingsWithRoot(allowedRoot)));
        var overlayManager = mock(WorktreeOverlayManager.class);
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        var tampered = existingWorktree(tamperedDir, true, "wt-theme-demo-feat");
        when(client.fetch(ThemeWorktree.class, "wt-theme-demo-feat")).thenReturn(Mono.just(tampered));
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(baseTheme()));
        when(client.update(any(ThemeWorktree.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);
        var reloaded = service.reload("wt-theme-demo-feat").block();

        assertThat(reloaded).isNotNull();
        assertThat(reloaded.getStatus().getPhase()).isEqualTo(ThemeWorktree.Phase.ERROR);
        assertThat(reloaded.getStatus().getShadowThemeName()).isNull();
        assertThat(reloaded.getStatus().getMessage()).contains("扫描根目录");
        verify(overlayManager, never()).ensureOverlayAndShadowTheme(any(), any(), any(Boolean.class), anyList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void registerManualRejectsDuplicatePathAndDuplicateSlugWithConflict(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("worktrees"));
        Path existingDir = Files.createDirectories(root.resolve("feat-a"));
        Files.createDirectories(existingDir.resolve("templates"));
        Files.writeString(existingDir.resolve("theme.yaml"), """
            metadata:
              name: theme-demo
            spec:
              displayName: Demo
              version: 1.0.0
            """);
        Path secondDir = Files.createDirectories(root.resolve("feat-b"));
        Files.createDirectories(secondDir.resolve("templates"));
        Files.writeString(secondDir.resolve("theme.yaml"), """
            metadata:
              name: theme-demo
            spec:
              displayName: Demo
              version: 1.0.0
            """);

        var existing = existingWorktree(existingDir, true, "wt-theme-demo-feat");

        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(settingsWithRoot(root)));
        var overlayManager = mock(WorktreeOverlayManager.class);
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(inv -> {
                Class<?> type = inv.getArgument(0);
                if (type.equals(Theme.class)) return Flux.just(baseTheme());
                if (type.equals(ThemeWorktree.class)) return Flux.just(existing);
                return Flux.empty();
            });

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);

        // Non-normalized duplicate path pointing to the same directory
        String unnormalized = root.resolve("sub").resolve("..").resolve("feat-a").toString();
        assertThatThrownBy(() -> service.registerManual(
            new WorktreeManagerService.RegisterRequest(unnormalized, "new-slug", "Dup", "MIRROR", true, true)
        ).block())
            .isInstanceOf(WorktreeConflictException.class)
            .hasMessageContaining("feat");

        // Different directory requesting already-occupied slug
        assertThatThrownBy(() -> service.registerManual(
            new WorktreeManagerService.RegisterRequest(secondDir.toString(), "feat", "DupSlug", "MIRROR", true, true)
        ).block())
            .isInstanceOf(WorktreeConflictException.class)
            .hasMessageContaining("feat");

        verify(client, never()).create(any(ThemeWorktree.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void refreshRegistryAndRestoreShadowsReconcilesOrphans(@TempDir Path tempDir) {
        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(settingsWithRoot(tempDir)));
        var overlayManager = mock(WorktreeOverlayManager.class);
        when(overlayManager.cleanupOrphanManagedShadows(anySet())).thenReturn(Mono.just(1));
        var mirrorService = mock(ConfigMapMirrorService.class);
        when(mirrorService.mirrorBaseToShadow(any(ThemeWorktree.class))).thenReturn(Mono.just(true));
        var registry = new WorktreeRegistry();

        var active = existingWorktree(tempDir.resolve("active"), true, "wt-theme-demo-feat");
        var disabled = existingWorktree(tempDir.resolve("disabled"), false, null);
        disabled.getMetadata().setName("wt-theme-demo-paused");
        disabled.getSpec().setSlug("paused");

        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(inv -> {
                Class<?> type = inv.getArgument(0);
                if (type.equals(Theme.class)) return Flux.just(baseTheme());
                if (type.equals(ThemeWorktree.class)) return Flux.just(active, disabled);
                return Flux.empty();
            });
        when(client.update(any(ThemeWorktree.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(overlayManager.ensureOverlayAndShadowTheme(
            any(ThemeWorktree.class), any(Theme.class), any(Boolean.class), anyList()))
            .thenReturn(Mono.just(new WorktreeOverlayManager.OverlayResult(
                "wt-theme-demo-feat", null, null, true, false, null, "1.0.0-wt-feat"
            )));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);
        service.refreshRegistryAndRestoreShadows().block();

        ArgumentCaptor<Set<String>> captor = ArgumentCaptor.forClass(Set.class);
        verify(overlayManager).cleanupOrphanManagedShadows(captor.capture());
        assertThat(captor.getValue()).contains("wt-theme-demo-feat");
        assertThat(captor.getValue()).doesNotContain("wt-theme-demo-paused");
    }

    static final class DuplicateNameException extends RuntimeException {
        DuplicateNameException(String message) {
            super(message);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void registerManualMapsConcurrentDuplicateKeyAndDuplicateNameToConflict(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("worktrees"));
        Path wtDir = Files.createDirectories(root.resolve("feat-race"));
        Files.createDirectories(wtDir.resolve("templates"));
        Files.writeString(wtDir.resolve("theme.yaml"), """
            metadata:
              name: theme-demo
            spec:
              displayName: Demo
              version: 1.0.0
            """);

        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(settingsWithRoot(root)));
        var overlayManager = mock(WorktreeOverlayManager.class);
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(inv -> {
                Class<?> type = inv.getArgument(0);
                if (type.equals(Theme.class)) return Flux.just(baseTheme());
                return Flux.empty();
            });

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);
        var req = new WorktreeManagerService.RegisterRequest(wtDir.toString(), "race-slug", "Race", "MIRROR", true, true);

        when(client.create(any(ThemeWorktree.class)))
            .thenReturn(Mono.error(new org.springframework.dao.DuplicateKeyException("pk conflict")));
        assertThatThrownBy(() -> service.registerManual(req).block())
            .isInstanceOf(WorktreeConflictException.class)
            .hasMessageContaining("race-slug");

        when(client.create(any(ThemeWorktree.class)))
            .thenReturn(Mono.error(new DuplicateNameException("name already exists")));
        assertThatThrownBy(() -> service.registerManual(req).block())
            .isInstanceOf(WorktreeConflictException.class)
            .hasMessageContaining("race-slug");
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncMapsInvalidManifestToInvalidPhaseAndMissingDirToMissingPhase(@TempDir Path tempDir) {
        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(settingsWithRoot(tempDir)));
        var overlayManager = mock(WorktreeOverlayManager.class);
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        var wt = existingWorktree(tempDir.resolve("bad-wt"), true, "wt-theme-demo-feat");
        when(client.fetch(ThemeWorktree.class, "wt-theme-demo-feat")).thenReturn(Mono.just(wt));
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(baseTheme()));
        when(client.update(any(ThemeWorktree.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);

        when(overlayManager.ensureOverlayAndShadowTheme(
            any(ThemeWorktree.class), any(Theme.class), any(Boolean.class), anyList()))
            .thenReturn(Mono.error(new WorktreeInvalidManifestException("缺少 templates 目录")));
        var invalidResult = service.reload("wt-theme-demo-feat").block();
        assertThat(invalidResult).isNotNull();
        assertThat(invalidResult.getStatus().getPhase()).isEqualTo(ThemeWorktree.Phase.INVALID);
        assertThat(invalidResult.getStatus().getShadowThemeName()).isNull();

        when(overlayManager.ensureOverlayAndShadowTheme(
            any(ThemeWorktree.class), any(Theme.class), any(Boolean.class), anyList()))
            .thenReturn(Mono.error(new java.nio.file.NoSuchFileException("dir gone")));
        var missingResult = service.reload("wt-theme-demo-feat").block();
        assertThat(missingResult).isNotNull();
        assertThat(missingResult.getStatus().getPhase()).isEqualTo(ThemeWorktree.Phase.MISSING);
        assertThat(missingResult.getStatus().getShadowThemeName()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void scanMarksInvalidExistingDirAsInvalidAndCleansShadow(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("worktrees"));
        Path brokenDir = Files.createDirectories(root.resolve("broken-wt"));
        // Directory exists, but theme.yaml is corrupted
        Files.writeString(brokenDir.resolve("theme.yaml"), ": [bad");

        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(settingsWithRoot(root)));
        var overlayManager = mock(WorktreeOverlayManager.class);
        when(overlayManager.getThemesRoot()).thenReturn(tempDir.resolve("themes"));
        when(overlayManager.cleanupShadowTheme("wt-theme-demo-feat")).thenReturn(Mono.empty());
        when(overlayManager.cleanupOrphanManagedShadows(anySet())).thenReturn(Mono.just(0));
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        var existing = existingWorktree(brokenDir, true, "wt-theme-demo-feat");
        registry.replaceAll(List.of(existing));
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(inv -> {
                Class<?> type = inv.getArgument(0);
                if (type.equals(Theme.class)) return Flux.just(baseTheme());
                if (type.equals(ThemeWorktree.class)) return Flux.just(existing);
                return Flux.empty();
            });
        when(client.update(any(ThemeWorktree.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);
        service.scanAllRoots().block();

        verify(overlayManager).cleanupShadowTheme("wt-theme-demo-feat");
        assertThat(existing.getStatus().getPhase()).isEqualTo(ThemeWorktree.Phase.INVALID);
        assertThat(existing.getStatus().getShadowThemeName()).isNull();
        assertThat(registry.findRoutableBySlug("feat")).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void refreshRegistryMarksMissingBaseThemeAsInvalidAndDropsStaleReadyRoute(@TempDir Path tempDir) {
        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(settingsWithRoot(tempDir)));
        var overlayManager = mock(WorktreeOverlayManager.class);
        when(overlayManager.cleanupShadowTheme("wt-theme-demo-feat")).thenReturn(Mono.empty());
        when(overlayManager.cleanupOrphanManagedShadows(anySet())).thenReturn(Mono.just(0));
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        var orphanedBase = existingWorktree(tempDir.resolve("wt-a"), true, "wt-theme-demo-feat");
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(inv -> {
                Class<?> type = inv.getArgument(0);
                if (type.equals(Theme.class)) return Flux.empty(); // base theme uninstalled
                if (type.equals(ThemeWorktree.class)) return Flux.just(orphanedBase);
                return Flux.empty();
            });
        when(client.update(any(ThemeWorktree.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);
        service.refreshRegistryAndRestoreShadows().block();

        verify(overlayManager).cleanupShadowTheme("wt-theme-demo-feat");
        assertThat(orphanedBase.getStatus().getPhase()).isEqualTo(ThemeWorktree.Phase.INVALID);
        assertThat(orphanedBase.getStatus().getShadowThemeName()).isNull();
        assertThat(registry.findRoutableBySlug("feat")).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void scanRestoresExternallyDeletedShadowThemeForValidDirOutsideDiscovery(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("worktrees"));
        Path deepDir = Files.createDirectories(root.resolve("a").resolve("b").resolve("c").resolve("deep-wt"));
        Files.createDirectories(deepDir.resolve("templates"));
        Files.writeString(deepDir.resolve("theme.yaml"), """
            metadata:
              name: theme-demo
            spec:
              displayName: Demo
              version: 1.0.0
            """);

        var settings = settingsWithRoot(root);
        settings.getBasic().getScanRoots().get(0).setMaxDepth(1); // skips deepDir during walkFileTree

        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(settings));
        var overlayManager = mock(WorktreeOverlayManager.class);
        when(overlayManager.getThemesRoot()).thenReturn(tempDir.resolve("themes"));
        when(overlayManager.cleanupOrphanManagedShadows(anySet())).thenReturn(Mono.just(0));
        when(overlayManager.ensureOverlayAndShadowTheme(
            any(ThemeWorktree.class), any(Theme.class), any(Boolean.class), anyList()))
            .thenReturn(Mono.just(new WorktreeOverlayManager.OverlayResult(
                "wt-theme-demo-feat", null, null, true, false, null, "1.0.0-wt-feat"
            )));
        var mirrorService = mock(ConfigMapMirrorService.class);
        when(mirrorService.mirrorBaseToShadow(any(ThemeWorktree.class))).thenReturn(Mono.just(true));
        var registry = new WorktreeRegistry();

        var existing = existingWorktree(deepDir, true, "wt-theme-demo-feat");
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(inv -> {
                Class<?> type = inv.getArgument(0);
                if (type.equals(Theme.class)) return Flux.just(baseTheme());
                if (type.equals(ThemeWorktree.class)) return Flux.just(existing);
                return Flux.empty();
            });
        // Shadow Theme CR was deleted externally
        when(client.fetch(Theme.class, "wt-theme-demo-feat")).thenReturn(Mono.empty());
        when(client.update(any(ThemeWorktree.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);
        service.scanAllRoots().block();

        verify(overlayManager).ensureOverlayAndShadowTheme(any(ThemeWorktree.class), any(Theme.class), any(Boolean.class), anyList());
        assertThat(registry.findRoutableBySlug("feat")).isPresent();
    }

    @Test
    @SuppressWarnings("unchecked")
    void enforcesStrictConfigModeAndHonestThreeStateSync(@TempDir Path tempDir) {
        var client = mock(ReactiveExtensionClient.class);
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(settingsWithRoot(tempDir)));
        var overlayManager = mock(WorktreeOverlayManager.class);
        var mirrorService = mock(ConfigMapMirrorService.class);
        var registry = new WorktreeRegistry();

        var mirrorUpdated = existingWorktree(tempDir.resolve("a"), true, "wt-theme-demo-a");
        mirrorUpdated.getMetadata().setName("wt-theme-demo-a");
        mirrorUpdated.getSpec().setSlug("a");
        mirrorUpdated.getSpec().setConfigMode(ThemeWorktree.ConfigMode.MIRROR);

        var mirrorUnchanged = existingWorktree(tempDir.resolve("b"), true, "wt-theme-demo-b");
        mirrorUnchanged.getMetadata().setName("wt-theme-demo-b");
        mirrorUnchanged.getSpec().setSlug("b");
        mirrorUnchanged.getSpec().setConfigMode(ThemeWorktree.ConfigMode.MIRROR);

        var isolated = existingWorktree(tempDir.resolve("c"), true, "wt-theme-demo-c");
        isolated.getMetadata().setName("wt-theme-demo-c");
        isolated.getSpec().setSlug("c");
        isolated.getSpec().setConfigMode(ThemeWorktree.ConfigMode.ISOLATED);

        when(client.fetch(ThemeWorktree.class, "wt-theme-demo-a")).thenReturn(Mono.just(mirrorUpdated));
        when(client.fetch(ThemeWorktree.class, "wt-theme-demo-b")).thenReturn(Mono.just(mirrorUnchanged));
        when(client.fetch(ThemeWorktree.class, "wt-theme-demo-c")).thenReturn(Mono.just(isolated));
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(inv -> {
                Class<?> type = inv.getArgument(0);
                if (type.equals(Theme.class)) return Flux.just(baseTheme());
                if (type.equals(ThemeWorktree.class)) return Flux.just(mirrorUpdated, mirrorUnchanged, isolated);
                return Flux.empty();
            });
        when(client.update(any(ThemeWorktree.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(mirrorService.mirrorBaseToShadowOutcome(mirrorUpdated))
            .thenReturn(Mono.just(new ConfigMapMirrorService.MirrorOutcome(
                ConfigMapMirrorService.MirrorStatus.UPDATED, "已从主主题同步最新配置")));
        when(mirrorService.mirrorBaseToShadowOutcome(mirrorUnchanged))
            .thenReturn(Mono.just(new ConfigMapMirrorService.MirrorOutcome(
                ConfigMapMirrorService.MirrorStatus.UNCHANGED, "配置与主主题一致（无需更新）")));

        var service = new WorktreeManagerService(client, settingsService, overlayManager, mirrorService, registry);

        // 1. Invalid configMode rejected with IllegalArgumentException (never coerced to MIRROR)
        assertThatThrownBy(() -> service.update(
            "wt-theme-demo-a",
            new WorktreeManagerService.UpdateRequest(null, null, "ISOLATD", null, null)
        ).block())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("MIRROR");

        // 2. ISOLATED worktree rejects manual sync without touching mirrorService
        assertThatThrownBy(() -> service.syncConfigDetailed("wt-theme-demo-c").block())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("ISOLATED");
        verify(mirrorService, never()).mirrorBaseToShadowOutcome(isolated);

        // 3. Batch sync skips ISOLATED and reports UPDATED + UNCHANGED counts honestly
        var batch = service.syncConfigAll().block();
        assertThat(batch).isNotNull();
        assertThat(batch.total()).isEqualTo(2);
        assertThat(batch.succeeded()).isEqualTo(1);
        assertThat(batch.unchanged()).isEqualTo(1);
        assertThat(batch.failed()).isZero();

        // 4. FAILED mirror outcome surfaces error without stamping lastConfigMirroredAt
        mirrorUpdated.getStatus().setLastConfigMirroredAt(null);
        when(mirrorService.mirrorBaseToShadowOutcome(mirrorUpdated))
            .thenReturn(Mono.just(new ConfigMapMirrorService.MirrorOutcome(
                ConfigMapMirrorService.MirrorStatus.FAILED, "主主题 ConfigMap 缺失")));
        assertThatThrownBy(() -> service.syncConfigDetailed("wt-theme-demo-a").block())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("缺失");
        assertThat(mirrorUpdated.getStatus().getLastConfigMirroredAt()).isNull();
    }
}
