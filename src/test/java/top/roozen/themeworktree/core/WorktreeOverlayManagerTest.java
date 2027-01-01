package top.roozen.themeworktree.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;
import java.util.Map;
import run.halo.app.core.extension.Theme;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.PluginsRootGetter;
import top.roozen.themeworktree.extension.ThemeWorktree;

class WorktreeOverlayManagerTest {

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

        var result = manager.buildOverlayFiles(themesRoot, cr, baseTheme);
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
}
