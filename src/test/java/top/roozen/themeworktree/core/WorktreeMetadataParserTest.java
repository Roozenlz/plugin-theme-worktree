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
    void supportsYmlVariantAndDetectsDualSuffixConflicts(@TempDir Path tempDir) throws IOException {
        Path ymlWt = Files.createDirectories(tempDir.resolve("yml-wt"));
        Files.createDirectories(ymlWt.resolve("templates"));
        Files.writeString(ymlWt.resolve("theme.yml"), """
            metadata:
              name: theme-demo
            spec:
              displayName: Demo YML
              version: 1.2.3
            """);
        Files.writeString(ymlWt.resolve("settings.yml"), "metadata:\n  name: demo-setting\n");
        Files.writeString(ymlWt.resolve("annotations.yml"), "metadata:\n  name: ann-ext\n");

        var ymlResult = parser.parseDetailed(ymlWt);
        assertThat(ymlResult.isValid()).isTrue();
        assertThat(ymlResult.metadata().baseThemeName()).isEqualTo("theme-demo");
        assertThat(ymlResult.metadata().hasSettingsYaml()).isTrue();
        assertThat(ymlResult.metadata().hasAnnotationsYaml()).isTrue();

        // Dual theme.yaml + theme.yml conflict
        Files.writeString(ymlWt.resolve("theme.yaml"), "metadata:\n  name: theme-demo\n");
        var themeConflict = parser.parseDetailed(ymlWt);
        assertThat(themeConflict.status()).isEqualTo(WorktreeMetadataParser.ParseStatus.INVALID);
        assertThat(themeConflict.errorMessage()).contains("theme.yaml").contains("theme.yml");
        assertThat(parser.parse(ymlWt)).isEmpty();

        // Dual settings.yaml + settings.yml conflict
        Files.deleteIfExists(ymlWt.resolve("theme.yaml"));
        Files.writeString(ymlWt.resolve("settings.yaml"), "metadata:\n  name: demo-setting\n");
        var settingsConflict = parser.parseDetailed(ymlWt);
        assertThat(settingsConflict.status()).isEqualTo(WorktreeMetadataParser.ParseStatus.INVALID);
        assertThat(settingsConflict.errorMessage()).contains("settings.yaml").contains("settings.yml");

        // Corrupt YAML reports INVALID
        Files.deleteIfExists(ymlWt.resolve("settings.yaml"));
        Files.writeString(ymlWt.resolve("theme.yml"), ": [broken yaml");
        var corrupt = parser.parseDetailed(ymlWt);
        assertThat(corrupt.status()).isEqualTo(WorktreeMetadataParser.ParseStatus.INVALID);
    }

    @Test
    void parsesReachableRelativeGitdirPointerAndFallsBackForWindowsPath(@TempDir Path tempDir) throws IOException {
        Path fakeGitDir = Files.createDirectories(tempDir.resolve("fake-gitdir"));
        Files.writeString(fakeGitDir.resolve("HEAD"), "ref: refs/heads/feat/real-branch\n");

        Path relWt = Files.createDirectories(tempDir.resolve("feat-rel-wt"));
        Files.createDirectories(relWt.resolve("templates"));
        Files.writeString(relWt.resolve("theme.yaml"), """
            metadata:
              name: theme-demo
            spec:
              version: 1.0.0
            """);
        Files.writeString(relWt.resolve(".git"), "gitdir: ../fake-gitdir\n");
        assertThat(parser.parse(relWt)).isPresent().get()
            .extracting(WorktreeMetadataParser.ThemeMetadata::branch)
            .isEqualTo("feat/real-branch");

        Path winWt = Files.createDirectories(tempDir.resolve("feat-win-wt"));
        Files.writeString(winWt.resolve("theme.yaml"), """
            metadata:
              name: theme-demo
            spec:
              displayName: Demo
              version: 1.0.0
            """);
        Files.createDirectories(winWt.resolve("templates"));
        Files.writeString(winWt.resolve(".git"), "gitdir: C:/work/theme-demo/.git/worktrees/feat-win-wt\n");
        assertThat(parser.parse(winWt)).isPresent().get()
            .extracting(WorktreeMetadataParser.ThemeMetadata::branch)
            .isEqualTo("feat-win-wt");
    }
}
