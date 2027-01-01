package top.roozen.themeworktree.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorktreeMetadataParserTest {

    private final WorktreeMetadataParser parser = new WorktreeMetadataParser();

    @Test
    void parsesThemeYamlAndDetectsAssets(@TempDir Path tempDir) throws IOException {
        Path wt = Files.createDirectories(tempDir.resolve("theme-demo-feat"));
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
        Files.createDirectories(wt.resolve("templates"));
        Files.createDirectories(wt.resolve("ui-plugin").resolve("dist"));
        Files.writeString(wt.resolve("ui-plugin").resolve("dist").resolve("main.js"), "//");
        Files.writeString(wt.resolve("settings.yaml"), "metadata:\n  name: theme-demo-setting\n");
        Files.writeString(wt.resolve("annotations.yaml"), "metadata:\n  name: ann\n");

        Path gitDir = Files.createDirectories(wt.resolve(".git"));
        Files.writeString(gitDir.resolve("HEAD"), "ref: refs/heads/feat/home-grid\n");

        var metaOpt = parser.parse(wt);
        assertThat(metaOpt).isPresent();
        var meta = metaOpt.get();
        assertThat(meta.baseThemeName()).isEqualTo("theme-demo");
        assertThat(meta.version()).isEqualTo("2.0.0");
        assertThat(meta.branch()).isEqualTo("feat/home-grid");
        assertThat(meta.hasTemplates()).isTrue();
        assertThat(meta.hasUiPluginDist()).isTrue();
        assertThat(meta.uiPluginDistModifiedAt()).isNotNull();
        assertThat(meta.hasSettingsYaml()).isTrue();
        assertThat(meta.hasAnnotationsYaml()).isTrue();
    }

    @Test
    void fallsBackGracefullyForUnreachableWindowsGitdirPointer(@TempDir Path tempDir) throws IOException {
        Path wt = Files.createDirectories(tempDir.resolve("feat-win-wt"));
        Files.writeString(wt.resolve("theme.yaml"), """
            metadata:
              name: theme-demo
            spec:
              displayName: Demo
              version: 1.0.0
            """);
        Files.createDirectories(wt.resolve("templates"));
        Files.writeString(wt.resolve(".git"), "gitdir: C:/work/theme-demo/.git/worktrees/feat-win-wt\n");

        var metaOpt = parser.parse(wt);
        assertThat(metaOpt).isPresent();
        assertThat(metaOpt.get().branch()).isEqualTo("feat-win-wt");
    }
}
