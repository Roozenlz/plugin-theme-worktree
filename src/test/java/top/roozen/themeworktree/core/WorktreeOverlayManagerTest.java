package top.roozen.themeworktree.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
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
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.springframework.data.domain.Sort;
import org.yaml.snakeyaml.Yaml;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.AnnotationSetting;
import run.halo.app.core.extension.Theme;
import run.halo.app.extension.ConfigMap;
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

    private Theme makeTheme(String name, boolean managed, String configMapName, Map<String, String> extraLabels) {
        var theme = new Theme();
        var meta = new Metadata();
        meta.setName(name);
        Map<String, String> labels = new java.util.HashMap<>();
        if (managed) {
            labels.put(ThemeWorktree.MANAGED_LABEL, "true");
        }
        if (extraLabels != null) {
            labels.putAll(extraLabels);
        }
        if (!labels.isEmpty()) {
            meta.setLabels(labels);
        }
        theme.setMetadata(meta);
        if (configMapName != null) {
            var spec = new Theme.ThemeSpec();
            spec.setConfigMapName(configMapName);
            theme.setSpec(spec);
        }
        return theme;
    }

    private ConfigMap makeConfigMap(String name, boolean managed) {
        var cm = new ConfigMap();
        var meta = new Metadata();
        meta.setName(name);
        if (managed) {
            meta.setLabels(Map.of(ThemeWorktree.MANAGED_LABEL, "true"));
        }
        cm.setMetadata(meta);
        cm.setData(Map.of("k", "v"));
        return cm;
    }

    private AnnotationSetting makeAnnotationSetting(String name, String themeName) {
        var as = new AnnotationSetting();
        var meta = new Metadata();
        meta.setName(name);
        meta.setLabels(Map.of(Theme.THEME_NAME_LABEL, themeName));
        as.setMetadata(meta);
        return as;
    }

    @Test
    @SuppressWarnings("unchecked")
    void rewritesYamlAndYmlManifestsAtomicallyAndCleansOppositeSuffix(@TempDir Path tempDir) throws IOException {
        Path wt = Files.createDirectories(tempDir.resolve("wt-yml"));
        Path overlayDir = Files.createDirectories(tempDir.resolve("themes").resolve("wt-theme-demo-yml"));
        Files.writeString(wt.resolve("theme.yml"), """
            apiVersion: theme.halo.run/v1alpha1
            kind: Theme
            metadata:
              name: theme-demo
            spec:
              displayName: Demo YML
              version: 2.0.0
            """);
        Files.writeString(wt.resolve("settings.yml"), """
            apiVersion: v1alpha1
            kind: Setting
            metadata:
              name: theme-demo-setting
            spec:
              forms: []
            """);
        Files.writeString(wt.resolve("annotations.yml"), """
            apiVersion: v1alpha1
            kind: AnnotationSetting
            metadata:
              name: post-ext
              labels:
                theme.halo.run/theme-name: theme-demo
            ---
            apiVersion: v1alpha1
            kind: AnnotationSetting
            metadata:
              name: page-ext
              labels:
                theme.halo.run/theme-name: theme-demo
            """);

        // Pre-seed stale opposite suffixes in overlay
        Files.writeString(overlayDir.resolve("theme.yaml"), "stale: true\n");
        Files.writeString(overlayDir.resolve("settings.yaml"), "stale: true\n");
        Files.writeString(overlayDir.resolve("annotations.yaml"), "stale: true\n");

        var manager = new WorktreeOverlayManager(() -> tempDir.resolve("plugins"), mock(ReactiveExtensionClient.class));
        Set<String> expectedAnnotations = manager.rewriteManifestFiles(
            wt,
            overlayDir,
            wt.resolve("theme.yml"),
            Optional.of(wt.resolve("settings.yml")),
            Optional.of(wt.resolve("annotations.yml")),
            "wt-theme-demo-yml",
            "[WT] yml",
            "2.0.0-wt-yml",
            "wt-theme-demo-yml-setting",
            "wt-theme-demo-yml-config"
        );

        assertThat(expectedAnnotations).containsExactlyInAnyOrder(
            "wt-theme-demo-yml-post-ext",
            "wt-theme-demo-yml-page-ext"
        );
        // Opposite suffixes removed
        assertThat(Files.exists(overlayDir.resolve("theme.yaml"))).isFalse();
        assertThat(Files.exists(overlayDir.resolve("settings.yaml"))).isFalse();
        assertThat(Files.exists(overlayDir.resolve("annotations.yaml"))).isFalse();
        // No leftover temp files
        try (var stream = Files.list(overlayDir)) {
            assertThat(stream.map(p -> p.getFileName().toString()))
                .noneMatch(name -> name.startsWith(".wt-tmp-"));
        }
        Map<String, Object> rewrittenTheme = new Yaml().load(Files.readString(overlayDir.resolve("theme.yml")));
        assertThat(((Map<String, Object>) rewrittenTheme.get("metadata")).get("name")).isEqualTo("wt-theme-demo-yml");
        Map<String, Object> rewrittenSpec = (Map<String, Object>) rewrittenTheme.get("spec");
        assertThat(rewrittenSpec.get("settingName")).isEqualTo("wt-theme-demo-yml-setting");
        assertThat(rewrittenSpec.get("configMapName")).isEqualTo("wt-theme-demo-yml-config");
    }

    @Test
    void rejectsDualSuffixManifestConflictWithoutCreatingOverlay(@TempDir Path tempDir) throws IOException {
        Path themesRoot = Files.createDirectories(tempDir.resolve("themes"));
        Path wt = Files.createDirectories(tempDir.resolve("wt-conflict"));
        Files.createDirectories(wt.resolve("templates"));
        Files.writeString(wt.resolve("theme.yaml"), "metadata:\n  name: theme-demo\n");
        Files.writeString(wt.resolve("theme.yml"), "metadata:\n  name: theme-demo\n");

        var manager = new WorktreeOverlayManager(() -> tempDir.resolve("plugins"), mock(ReactiveExtensionClient.class));
        ThemeWorktree cr = new ThemeWorktree();
        cr.setMetadata(new Metadata());
        cr.getMetadata().setName("wt-theme-demo-conflict");
        var spec = new ThemeWorktree.Spec();
        spec.setSlug("conflict");
        spec.setBaseThemeName("theme-demo");
        spec.setWorktreePath(wt.toString());
        cr.setSpec(spec);

        assertThatThrownBy(() -> manager.buildOverlayFiles(
            themesRoot, cr, makeTheme("theme-demo", false, null, null), allowRoot(tempDir)))
            .isInstanceOf(WorktreeInvalidManifestException.class)
            .hasMessageContaining("theme.yaml")
            .hasMessageContaining("theme.yml");
        assertThat(Files.exists(themesRoot.resolve("wt-theme-demo-conflict"))).isFalse();
    }

    @Test
    void upsertShadowThemeCrRefusesCrossSlugAndCrossBaseOverwrite(@TempDir Path tempDir) {
        var client = mock(ReactiveExtensionClient.class);
        var existing = makeTheme(
            "wt-theme-demo-shared",
            true,
            "wt-theme-demo-shared-config",
            Map.of(ThemeWorktree.SLUG_LABEL, "slug-a", ThemeWorktree.BASE_THEME_LABEL, "theme-demo")
        );
        when(client.fetch(Theme.class, "wt-theme-demo-shared")).thenReturn(Mono.just(existing));

        var manager = new WorktreeOverlayManager(() -> tempDir.resolve("plugins"), client);
        var result = new WorktreeOverlayManager.OverlayResult(
            "wt-theme-demo-shared", "wt-theme-demo-shared-setting", "wt-theme-demo-shared-config",
            true, false, null, "1.0.0-wt-slug-b"
        );

        var otherSlug = new ThemeWorktree();
        var spec1 = new ThemeWorktree.Spec();
        spec1.setSlug("slug-b");
        spec1.setBaseThemeName("theme-demo");
        otherSlug.setSpec(spec1);
        assertThatThrownBy(() -> manager.upsertShadowThemeCr(otherSlug, makeTheme("theme-demo", false, null, null), result, false).block())
            .isInstanceOf(WorktreeConflictException.class)
            .hasMessageContaining("slug-a");

        var otherBase = new ThemeWorktree();
        var spec2 = new ThemeWorktree.Spec();
        spec2.setSlug("slug-a");
        spec2.setBaseThemeName("theme-other");
        otherBase.setSpec(spec2);
        assertThatThrownBy(() -> manager.upsertShadowThemeCr(otherBase, makeTheme("theme-other", false, null, null), result, false).block())
            .isInstanceOf(WorktreeConflictException.class)
            .hasMessageContaining("theme-demo");

        verify(client, never()).update(any(Theme.class));
    }

    @Test
    void cleanupShadowThemeDeletesThemeBeforeDeclaredConfigMapAndProtectsBaseThemeConfigMap(@TempDir Path tempDir)
        throws IOException {
        Path themesRoot = Files.createDirectories(tempDir.resolve("themes"));
        Path overlayDir = Files.createDirectories(themesRoot.resolve("wt-demo-feat"));
        Files.writeString(overlayDir.resolve("theme.yaml"), "name: wt-demo-feat\n");

        var baseTheme = makeTheme("theme-demo", false, "theme-demo-config", null);
        // Unlabeled ConfigMap created preemptively by Halo ThemeReconciler for managed shadow theme
        var shadowCm = makeConfigMap("wt-demo-feat-config", false);
        var shadowTheme = makeTheme("wt-demo-feat", true, "wt-demo-feat-config", null);

        var client = mock(ReactiveExtensionClient.class);
        when(client.listAll(Theme.class, ListOptions.builder().build(), Sort.unsorted()))
            .thenReturn(Flux.just(baseTheme, shadowTheme));
        when(client.fetch(Theme.class, "wt-demo-feat")).thenReturn(Mono.just(shadowTheme));
        when(client.delete(shadowTheme)).thenReturn(Mono.just(shadowTheme));
        when(client.fetch(ConfigMap.class, "wt-demo-feat-config")).thenReturn(Mono.just(shadowCm));
        when(client.delete(shadowCm)).thenReturn(Mono.just(shadowCm));

        var manager = new WorktreeOverlayManager(() -> tempDir.resolve("plugins"), client);
        manager.cleanupShadowTheme("wt-demo-feat").block();

        InOrder order = inOrder(client);
        order.verify(client).delete(shadowTheme);
        order.verify(client).delete(shadowCm);
        assertThat(Files.exists(overlayDir)).isFalse();

        // Guard: if a non-managed theme references the same ConfigMap name, refuse to delete that ConfigMap
        var baseClaimingSameCm = makeTheme("theme-user", false, "wt-shared-config", null);
        var shadowClaimingSameCm = makeTheme("wt-shared", true, "wt-shared-config", null);
        var sharedCm = makeConfigMap("wt-shared-config", true);
        when(client.listAll(Theme.class, ListOptions.builder().build(), Sort.unsorted()))
            .thenReturn(Flux.just(baseClaimingSameCm, shadowClaimingSameCm));
        when(client.fetch(Theme.class, "wt-shared")).thenReturn(Mono.just(shadowClaimingSameCm));
        when(client.delete(shadowClaimingSameCm)).thenReturn(Mono.just(shadowClaimingSameCm));
        when(client.fetch(ConfigMap.class, "wt-shared-config")).thenReturn(Mono.just(sharedCm));

        manager.cleanupShadowTheme("wt-shared").block();
        verify(client).delete(shadowClaimingSameCm);
        verify(client, never()).delete(sharedCm);
    }

    @Test
    void cleanupStaleAnnotationSettingsDeletesRemovedOnlyAndProtectsBaseTheme(@TempDir Path tempDir) {
        var stale = makeAnnotationSetting("wt-demo-feat-old", "wt-demo-feat");
        var retained = makeAnnotationSetting("wt-demo-feat-keep", "wt-demo-feat");
        var baseAnn = makeAnnotationSetting("theme-demo-old", "theme-demo");

        var client = mock(ReactiveExtensionClient.class);
        when(client.listAll(AnnotationSetting.class, ListOptions.builder().build(), Sort.unsorted()))
            .thenReturn(Flux.just(stale, retained, baseAnn));
        when(client.delete(stale)).thenReturn(Mono.just(stale));

        var manager = new WorktreeOverlayManager(() -> tempDir.resolve("plugins"), client);
        manager.cleanupStaleAnnotationSettings("wt-demo-feat", Set.of("wt-demo-feat-keep")).block();

        verify(client).delete(stale);
        verify(client, never()).delete(retained);
        verify(client, never()).delete(baseAnn);
    }

    @Test
    void rejectsWorktreePathOutsideAllowedRootsWithoutCreatingOverlay(@TempDir Path tempDir) throws IOException {
        Path themesRoot = Files.createDirectories(tempDir.resolve("themes"));
        Path allowedRoot = Files.createDirectories(tempDir.resolve("allowed"));
        Path outsideWt = Files.createDirectories(tempDir.resolve("outside-wt"));
        Files.createDirectories(outsideWt.resolve("templates"));

        var manager = new WorktreeOverlayManager(() -> tempDir.resolve("plugins"), mock(ReactiveExtensionClient.class));

        ThemeWorktree cr = new ThemeWorktree();
        cr.setMetadata(new Metadata());
        cr.getMetadata().setName("wt-theme-demo-outside");
        var spec = new ThemeWorktree.Spec();
        spec.setSlug("outside");
        spec.setBaseThemeName("theme-demo");
        spec.setWorktreePath(outsideWt.toString());
        cr.setSpec(spec);

        assertThatThrownBy(() -> manager.buildOverlayFiles(
            themesRoot, cr, makeTheme("theme-demo", false, null, null), allowRoot(allowedRoot)))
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
        var userTheme = makeTheme("wt-user-custom", false, "wt-user-custom-config", null);
        when(client.listAll(Theme.class, ListOptions.builder().build(), Sort.unsorted()))
            .thenReturn(Flux.just(userTheme));
        when(client.fetch(Theme.class, "wt-user-custom")).thenReturn(Mono.just(userTheme));

        var manager = new WorktreeOverlayManager(() -> tempDir.resolve("plugins"), client);

        manager.cleanupShadowTheme("wt-user-custom").block();
        verify(client, never()).delete(any(Theme.class));
        verify(client, never()).delete(any(ConfigMap.class));
        assertThat(Files.isRegularFile(userThemeDir.resolve("marker.txt"))).isTrue();
    }

    @Test
    void cleanupOrphanManagedShadowsRemovesOrphanThemeDirAndConfigMapWhileProtectingNonManaged(@TempDir Path tempDir)
        throws IOException {
        Path themesRoot = Files.createDirectories(tempDir.resolve("themes"));
        Path activeDir = Files.createDirectories(themesRoot.resolve("wt-demo-active"));
        Path orphanCrDir = Files.createDirectories(themesRoot.resolve("wt-demo-orphan"));
        Path userDir = Files.createDirectories(themesRoot.resolve("wt-user-custom"));
        Files.writeString(userDir.resolve("marker.txt"), "keep-non-managed");
        Files.setLastModifiedTime(userDir, FileTime.from(Instant.now().minus(Duration.ofMinutes(10))));
        Path staleDiskDir = Files.createDirectories(themesRoot.resolve("wt-demo-stale-dir"));
        Path freshDiskDir = Files.createDirectories(themesRoot.resolve("wt-demo-fresh-dir"));
        Files.setLastModifiedTime(staleDiskDir, FileTime.from(Instant.now().minus(Duration.ofMinutes(10))));

        var activeTheme = makeTheme("wt-demo-active", true, "wt-demo-active-config", null);
        var orphanTheme = makeTheme("wt-demo-orphan", true, "wt-demo-orphan-config", null);
        var userTheme = makeTheme("wt-user-custom", false, "wt-user-custom-config", null);

        var activeCm = makeConfigMap("wt-demo-active-config", true);
        var orphanThemeCm = makeConfigMap("wt-demo-orphan-config", true);
        var strayOrphanCm = makeConfigMap("wt-demo-stray-config", true);
        var userCm = makeConfigMap("wt-user-custom-config", true);

        var client = mock(ReactiveExtensionClient.class);
        when(client.listAll(Theme.class, ListOptions.builder().build(), Sort.unsorted()))
            .thenReturn(Flux.just(activeTheme, orphanTheme, userTheme));
        when(client.fetch(Theme.class, "wt-demo-orphan")).thenReturn(Mono.just(orphanTheme));
        when(client.delete(orphanTheme)).thenReturn(Mono.just(orphanTheme));
        when(client.fetch(ConfigMap.class, "wt-demo-orphan-config")).thenReturn(Mono.just(orphanThemeCm));
        when(client.delete(orphanThemeCm)).thenReturn(Mono.just(orphanThemeCm));
        when(client.listAll(ConfigMap.class, ListOptions.builder().build(), Sort.unsorted()))
            .thenReturn(Flux.just(activeCm, strayOrphanCm, userCm));
        when(client.delete(strayOrphanCm)).thenReturn(Mono.just(strayOrphanCm));

        var manager = new WorktreeOverlayManager(() -> tempDir.resolve("plugins"), client);

        Integer cleaned = manager.cleanupOrphanManagedShadows(Set.of("wt-demo-active")).block();
        assertThat(cleaned).isEqualTo(3); // 1 orphan CR + 1 stale orphan dir + 1 stray orphan CM

        verify(client).delete(orphanTheme);
        verify(client).delete(orphanThemeCm);
        verify(client).delete(strayOrphanCm);
        verify(client, never()).delete(activeTheme);
        verify(client, never()).delete(userTheme);
        verify(client, never()).delete(activeCm);
        verify(client, never()).delete(userCm);

        assertThat(Files.exists(orphanCrDir)).isFalse();
        assertThat(Files.exists(staleDiskDir)).isFalse();
        assertThat(Files.exists(activeDir)).isTrue();
        assertThat(Files.isRegularFile(userDir.resolve("marker.txt"))).isTrue();
        assertThat(Files.exists(freshDiskDir)).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildsOverlaySymlinksWithoutUiPlugin(@TempDir Path tempDir) throws IOException {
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

        // Skip symlink-only assertions on Windows hosts without symlink privilege
        Path probeLink = tempDir.resolve("probe-link");
        try {
            Files.createSymbolicLink(probeLink, wt.resolve("templates"));
            Files.deleteIfExists(probeLink);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "OS environment does not allow creating symlinks: " + e.getMessage());
        }

        var manager = new WorktreeOverlayManager(() -> tempDir.resolve("plugins"), mock(ReactiveExtensionClient.class));
        ThemeWorktree cr = new ThemeWorktree();
        cr.setMetadata(new Metadata());
        cr.getMetadata().setName("wt-theme-demo-feat");
        var spec = new ThemeWorktree.Spec();
        spec.setSlug("feat");
        spec.setBaseThemeName("theme-demo");
        spec.setWorktreePath(wt.toString());
        spec.setDisplayName("feat");
        cr.setSpec(spec);

        var result = manager.buildOverlayFiles(
            themesRoot, cr, makeTheme("theme-demo", false, null, null), allowRoot(tempDir));
        Path overlayDir = themesRoot.resolve(result.shadowThemeName());
        assertThat(Files.isSymbolicLink(overlayDir.resolve("templates"))).isTrue();
        assertThat(Files.exists(overlayDir.resolve("ui-plugin"))).isFalse();

        Map<String, Object> rewrittenTheme = new Yaml().load(Files.readString(overlayDir.resolve("theme.yaml")));
        assertThat(((Map<String, Object>) rewrittenTheme.get("metadata")).get("name")).isEqualTo("wt-theme-demo-feat");

        // Deleting overlay must NOT delete source worktree templates
        manager.deletePathNoFollow(overlayDir);
        assertThat(Files.exists(overlayDir)).isFalse();
        assertThat(Files.isRegularFile(wt.resolve("templates").resolve("index.html"))).isTrue();
    }
}
