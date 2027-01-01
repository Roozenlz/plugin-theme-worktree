package top.roozen.themeworktree.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.domain.Sort;
import org.yaml.snakeyaml.Yaml;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Theme;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.PluginsRootGetter;
import top.roozen.themeworktree.config.WorktreePluginSettings;
import top.roozen.themeworktree.extension.ThemeWorktree;

class WorktreeOverlayManagerTest {

    private List<WorktreePluginSettings.ScanRoot> allowRoot(Path root) {
        var scanRoot = new WorktreePluginSettings.ScanRoot();
        scanRoot.setPath(root.toAbsolutePath().normalize().toString());
        scanRoot.setMaxDepth(3);
        return List.of(scanRoot);
    }

    private Theme makeTheme(String name, boolean managed) {
        var theme = new Theme();
        var meta = new Metadata();
        meta.setName(name);
        if (managed) {
            meta.setLabels(Map.of(ThemeWorktree.MANAGED_LABEL, "true"));
        }
        theme.setMetadata(meta);
        return theme;
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildsOverlayWithoutUiPluginAndRewritesManifests(@TempDir Path tempDir) throws IOException {
        Path themesRoot = Files.createDirectories(tempDir.resolve("themes"));
        Path wt = Files.createDirectories(tempDir.resolve("wt-feat"));
        Files.createDirectories(wt.resolve("templates"));
        Files.writeString(wt.resolve("templates").resolve("index.html"), "<h1>WT</h1>");
        Files.createDirectories(wt.resolve("ui-plugin").resolve("dist"));
        Files.writeString(wt.resolve("ui-plugin").resolve("dist").resolve("main.js"), "// ui");
        Files.writeString(wt.resolve("theme.yaml"), """
            apiVersion: theme.halo.run/v1alpha1
            kind: Theme
            metadata:
              name: theme-demo
            spec:
              displayName: Demo
              version: 2.0.0
              settingName: theme-demo-setting
              configMapName: theme-demo-configmap
            """);
        Files.writeString(wt.resolve("settings.yaml"), """
            apiVersion: v1alpha1
            kind: Setting
            metadata:
              name: theme-demo-setting
            spec:
              forms: []
            """);
        Files.writeString(wt.resolve("annotations.yaml"), """
            apiVersion: v1alpha1
            kind: AnnotationSetting
            metadata:
              name: post-ext
              labels:
                theme.halo.run/theme-name: theme-demo
            """);

        // Skip symlink assertions on Windows hosts without symlink privilege
        Path probeLink = tempDir.resolve("probe-link");
        try {
            Files.createSymbolicLink(probeLink, wt.resolve("templates"));
            Files.deleteIfExists(probeLink);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "OS environment does not allow creating symlinks: " + e.getMessage());
        }

        PluginsRootGetter rootGetter = () -> tempDir.resolve("plugins");
        var manager = new WorktreeOverlayManager(rootGetter, mock(ReactiveExtensionClient.class));

        ThemeWorktree cr = new ThemeWorktree();
        var meta = new Metadata();
        meta.setName("wt-theme-demo-feat");
        cr.setMetadata(meta);
        var spec = new ThemeWorktree.Spec();
        spec.setSlug("feat");
        spec.setBaseThemeName("theme-demo");
        spec.setWorktreePath(wt.toString());
        spec.setDisplayName("feat");
        cr.setSpec(spec);

        Theme baseTheme = new Theme();
        baseTheme.setMetadata(new Metadata());
        baseTheme.getMetadata().setName("theme-demo");

        var result = manager.buildOverlayFiles(themesRoot, cr, baseTheme, allowRoot(tempDir));
        assertThat(result.shadowThemeName()).isEqualTo("wt-theme-demo-feat");
        assertThat(result.shadowSettingName()).isEqualTo("wt-theme-demo-feat-setting");
        assertThat(result.shadowConfigMapName()).isEqualTo("wt-theme-demo-feat-config");
        assertThat(result.hasUiPluginDist()).isTrue();

        Path overlayDir = themesRoot.resolve("wt-theme-demo-feat");
        assertThat(Files.isSymbolicLink(overlayDir.resolve("templates"))).isTrue();
        // Critical: ui-plugin must NEVER be symlinked into overlay
        assertThat(Files.exists(overlayDir.resolve("ui-plugin"))).isFalse();

        Map<String, Object> rewrittenTheme = new Yaml().load(Files.readString(overlayDir.resolve("theme.yaml")));
        assertThat(((Map<String, Object>) rewrittenTheme.get("metadata")).get("name")).isEqualTo("wt-theme-demo-feat");
        Map<String, Object> rewrittenSpec = (Map<String, Object>) rewrittenTheme.get("spec");
        assertThat(rewrittenSpec.get("settingName")).isEqualTo("wt-theme-demo-feat-setting");
        assertThat(rewrittenSpec.get("configMapName")).isEqualTo("wt-theme-demo-feat-config");

        Map<String, Object> rewrittenSetting = new Yaml().load(Files.readString(overlayDir.resolve("settings.yaml")));
        assertThat(((Map<String, Object>) rewrittenSetting.get("metadata")).get("name"))
            .isEqualTo("wt-theme-demo-feat-setting");

        // Deleting overlay must NOT delete source worktree templates
        manager.deletePathNoFollow(overlayDir);
        assertThat(Files.exists(overlayDir)).isFalse();
        assertThat(Files.isRegularFile(wt.resolve("templates").resolve("index.html"))).isTrue();
    }

    @Test
    void rejectsWorktreePathOutsideAllowedRootsWithoutCreatingOverlay(@TempDir Path tempDir) throws IOException {
        Path themesRoot = Files.createDirectories(tempDir.resolve("themes"));
        Path allowedRoot = Files.createDirectories(tempDir.resolve("allowed"));
        Path outsideWt = Files.createDirectories(tempDir.resolve("outside-wt"));
        Files.createDirectories(outsideWt.resolve("templates"));

        PluginsRootGetter rootGetter = () -> tempDir.resolve("plugins");
        var manager = new WorktreeOverlayManager(rootGetter, mock(ReactiveExtensionClient.class));

        ThemeWorktree cr = new ThemeWorktree();
        cr.setMetadata(new Metadata());
        cr.getMetadata().setName("wt-theme-demo-outside");
        var spec = new ThemeWorktree.Spec();
        spec.setSlug("outside");
        spec.setBaseThemeName("theme-demo");
        spec.setWorktreePath(outsideWt.toString());
        cr.setSpec(spec);

        Theme baseTheme = makeTheme("theme-demo", false);

        assertThatThrownBy(() -> manager.buildOverlayFiles(themesRoot, cr, baseTheme, allowRoot(allowedRoot)))
            .isInstanceOf(SecurityException.class)
            .hasMessageContaining("扫描根目录");
        assertThat(Files.exists(themesRoot.resolve("wt-theme-demo-outside"))).isFalse();
    }

    @Test
    void cleanupShadowThemeRefusesNonManagedThemeAndDirectory(@TempDir Path tempDir) throws IOException {
        Path themesRoot = Files.createDirectories(tempDir.resolve("themes"));
        Path userThemeDir = Files.createDirectories(themesRoot.resolve("wt-user-custom"));
        Files.writeString(userThemeDir.resolve("marker.txt"), "keep");

        var client = mock(ReactiveExtensionClient.class);
        var userTheme = makeTheme("wt-user-custom", false);
        when(client.fetch(Theme.class, "wt-user-custom")).thenReturn(Mono.just(userTheme));

        PluginsRootGetter rootGetter = () -> tempDir.resolve("plugins");
        var manager = new WorktreeOverlayManager(rootGetter, client);

        manager.cleanupShadowTheme("wt-user-custom").block();
        verify(client, never()).delete(any(Theme.class));
        assertThat(Files.isRegularFile(userThemeDir.resolve("marker.txt"))).isTrue();
    }

    @Test
    void cleanupOrphanManagedShadowsRemovesOnlyOrphansAndRespectsGracePeriod(@TempDir Path tempDir) throws IOException {
        Path themesRoot = Files.createDirectories(tempDir.resolve("themes"));
        Path activeDir = Files.createDirectories(themesRoot.resolve("wt-demo-active"));
        Path orphanCrDir = Files.createDirectories(themesRoot.resolve("wt-demo-orphan"));
        Path userDir = Files.createDirectories(themesRoot.resolve("wt-user-custom"));
        Files.writeString(userDir.resolve("marker.txt"), "keep-non-managed");
        Files.setLastModifiedTime(userDir, FileTime.from(Instant.now().minus(Duration.ofMinutes(10))));
        Path staleDiskDir = Files.createDirectories(themesRoot.resolve("wt-demo-stale-dir"));
        Path freshDiskDir = Files.createDirectories(themesRoot.resolve("wt-demo-fresh-dir"));
        Files.setLastModifiedTime(staleDiskDir, FileTime.from(Instant.now().minus(Duration.ofMinutes(10))));

        var activeTheme = makeTheme("wt-demo-active", true);
        var orphanTheme = makeTheme("wt-demo-orphan", true);
        var userTheme = makeTheme("wt-user-custom", false);

        var client = mock(ReactiveExtensionClient.class);
        when(client.listAll(Theme.class, ListOptions.builder().build(), Sort.unsorted()))
            .thenReturn(Flux.just(activeTheme, orphanTheme, userTheme));
        when(client.fetch(Theme.class, "wt-demo-orphan")).thenReturn(Mono.just(orphanTheme));
        when(client.delete(orphanTheme)).thenReturn(Mono.just(orphanTheme));

        PluginsRootGetter rootGetter = () -> tempDir.resolve("plugins");
        var manager = new WorktreeOverlayManager(rootGetter, client);

        Integer cleaned = manager.cleanupOrphanManagedShadows(Set.of("wt-demo-active")).block();
        assertThat(cleaned).isEqualTo(2); // 1 orphan CR + 1 stale orphan disk dir

        verify(client).delete(orphanTheme);
        verify(client, never()).delete(activeTheme);
        verify(client, never()).delete(userTheme);

        assertThat(Files.exists(orphanCrDir)).isFalse();
        assertThat(Files.exists(staleDiskDir)).isFalse();
        assertThat(Files.exists(activeDir)).isTrue();
        assertThat(Files.isRegularFile(userDir.resolve("marker.txt"))).isTrue();
        assertThat(Files.exists(freshDiskDir)).isTrue();
    }
}
