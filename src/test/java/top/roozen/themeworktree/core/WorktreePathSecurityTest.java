package top.roozen.themeworktree.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.roozen.themeworktree.config.WorktreePluginSettings;

class WorktreePathSecurityTest {

    @Test
    void sanitizeSlugNormalizesAndCapsLength() {
        assertThat(WorktreePathSecurity.sanitizeSlug("Feat/Home_Hero.v2!")).isEqualTo("feat-home-hero-v2");
        assertThat(WorktreePathSecurity.sanitizeSlug("   ---   ")).isEqualTo("wt");
        assertThat(WorktreePathSecurity.sanitizeSlug("a".repeat(60))).hasSize(40);
    }

    @Test
    void buildShadowThemeNameStaysDnsSafeAndPreservesShortNames() {
        String name = WorktreePathSecurity.buildShadowThemeName("theme-demo", "feat/header-v2");
        assertThat(name).isEqualTo("wt-theme-demo-feat-header-v2");
        assertThat(name.length()).isLessThanOrEqualTo(55);
    }

    @Test
    void buildShadowThemeNamePreventsTruncationCollisionsAndLeavesRoomForSettingSuffix() {
        String longSlugA = "feature-very-long-shared-prefix-12345678-alpha";
        String longSlugB = "feature-very-long-shared-prefix-12345678-beta";
        String nameA = WorktreePathSecurity.buildShadowThemeName("theme-demo", longSlugA);
        String nameB = WorktreePathSecurity.buildShadowThemeName("theme-demo", longSlugB);

        assertThat(nameA).isNotEqualTo(nameB);
        assertThat(nameA.length()).isLessThanOrEqualTo(55);
        assertThat(nameB.length()).isLessThanOrEqualTo(55);
        assertThat((nameA + "-setting").length()).isLessThanOrEqualTo(63);
        assertThat((nameB + "-setting").length()).isLessThanOrEqualTo(63);

        // Two long base theme names differing only after char 20 must not collide either
        String baseA = "theme-with-very-long-name-one";
        String baseB = "theme-with-very-long-name-two";
        String baseShadowA = WorktreePathSecurity.buildShadowThemeName(baseA, "feat");
        String baseShadowB = WorktreePathSecurity.buildShadowThemeName(baseB, "feat");
        assertThat(baseShadowA).isNotEqualTo(baseShadowB);
        assertThat((baseShadowA + "-setting").length()).isLessThanOrEqualTo(63);
        assertThat((baseShadowB + "-setting").length()).isLessThanOrEqualTo(63);

        // Deterministic output
        assertThat(WorktreePathSecurity.buildShadowThemeName("theme-demo", longSlugA)).isEqualTo(nameA);
    }

    @Test
    void isWithinAllowedRootsRejectsTraversalAndOutside(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("worktrees"));
        Path inside = Files.createDirectories(root.resolve("wt-a"));
        Path outside = Files.createDirectories(tempDir.resolve("other"));

        var scanRoot = new WorktreePluginSettings.ScanRoot();
        scanRoot.setPath(root.toString());
        scanRoot.setMaxDepth(2);

        assertThat(WorktreePathSecurity.isWithinAllowedRoots(inside.toString(), List.of(scanRoot))).isTrue();
        assertThat(WorktreePathSecurity.isWithinAllowedRoots(outside.toString(), List.of(scanRoot))).isFalse();
        assertThat(WorktreePathSecurity.isWithinAllowedRoots(
            root.resolve("../other").toString(), List.of(scanRoot))).isFalse();
        assertThat(WorktreePathSecurity.isWithinAllowedRoots(
            inside.toString() + "\0bad", List.of(scanRoot))).isFalse();
    }

    @Test
    void resolveSafeChildBlocksParentTraversal(@TempDir Path tempDir) throws IOException {
        Path assets = Files.createDirectories(tempDir.resolve("assets"));
        Path good = Files.writeString(assets.resolve("app.js"), "console.log(1);");
        Files.writeString(tempDir.resolve("secret.txt"), "nope");

        assertThat(WorktreePathSecurity.resolveSafeChild(assets, "app.js"))
            .isPresent()
            .get()
            .isEqualTo(good.toRealPath());
        assertThat(WorktreePathSecurity.resolveSafeChild(assets, "../secret.txt")).isEmpty();
        assertThat(WorktreePathSecurity.resolveSafeChild(assets, "/../../secret.txt")).isEmpty();
        assertThat(WorktreePathSecurity.resolveSafeChild(assets, "missing.js")).isEmpty();
    }
}
