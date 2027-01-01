package top.roozen.themeworktree.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.Theme;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.PluginsRootGetter;
import top.roozen.themeworktree.config.WorktreePluginSettings;
import top.roozen.themeworktree.extension.ThemeWorktree;

@Slf4j
@Component
@RequiredArgsConstructor
public class WorktreeOverlayManager {

    private static final Duration IO_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration DEFAULT_ORPHAN_DIR_GRACE_PERIOD = Duration.ofMinutes(2);
    private static final List<String> SCREENSHOT_CANDIDATES = List.of(
        "screenshot.png", "screenshot.jpg", "screenshot.jpeg", "screenshot.webp"
    );

    private final PluginsRootGetter pluginsRootGetter;
    private final ReactiveExtensionClient client;
    private final WorktreeMetadataParser metadataParser = new WorktreeMetadataParser();

    public record OverlayResult(
        String shadowThemeName,
        String shadowSettingName,
        String shadowConfigMapName,
        boolean hasTemplates,
        boolean hasUiPluginDist,
        Instant uiPluginDistModifiedAt,
        String version
    ) {
    }

    public Path getThemesRoot() {
        Path pluginsRoot = pluginsRootGetter.get();
        return pluginsRoot.toAbsolutePath().normalize().getParent().resolve("themes");
    }

    public Mono<OverlayResult> ensureOverlayAndShadowTheme(
        ThemeWorktree wt,
        Theme baseTheme,
        boolean requestReload,
        List<WorktreePluginSettings.ScanRoot> allowedScanRoots
    ) {
        return Mono.fromCallable(() -> buildOverlayFiles(getThemesRoot(), wt, baseTheme, allowedScanRoots))
            .subscribeOn(Schedulers.boundedElastic())
            .timeout(IO_TIMEOUT)
            .flatMap(result -> upsertShadowThemeCr(wt, baseTheme, result, requestReload).thenReturn(result));
    }

    OverlayResult buildOverlayFiles(
        Path themesRoot,
        ThemeWorktree wt,
        Theme baseTheme,
        List<WorktreePluginSettings.ScanRoot> allowedScanRoots
    ) throws IOException {
        if (wt == null || wt.getSpec() == null || StringUtils.isBlank(wt.getSpec().getWorktreePath())) {
            throw new SecurityException("Missing worktreePath");
        }
        if (!WorktreePathSecurity.isWithinAllowedRoots(wt.getSpec().getWorktreePath(), allowedScanRoots)) {
            throw new SecurityException(
                "路径不在允许的扫描根目录内，已拒绝构建覆盖层: " + wt.getSpec().getWorktreePath()
            );
        }
        String baseName = wt.getSpec().getBaseThemeName();
        String slug = wt.getSpec().getSlug();
        Path worktreePath = Path.of(wt.getSpec().getWorktreePath()).toAbsolutePath().normalize();

        if (!Files.isDirectory(worktreePath)) {
            throw new IOException("Worktree directory does not exist: " + worktreePath);
        }

        var meta = metadataParser.parse(worktreePath)
            .orElseThrow(() -> new IOException("Missing or invalid theme.yaml in " + worktreePath));
        if (!meta.hasTemplates()) {
            throw new IOException("Missing templates directory in " + worktreePath);
        }

        String shadowThemeName = WorktreePathSecurity.buildShadowThemeName(baseName, slug);
        String shadowSettingName = meta.hasSettingsYaml() ? shadowThemeName + "-setting" : null;
        String shadowConfigMapName = meta.hasSettingsYaml() ? shadowThemeName + "-config" : null;
        String shadowVersion = StringUtils.defaultIfBlank(meta.version(), "0.0.0") + "-wt-" + slug;
        String displayName = "[WT] " + StringUtils.defaultIfBlank(wt.getSpec().getDisplayName(), slug);

        Path overlayDir = themesRoot.resolve(shadowThemeName).normalize();
        if (!overlayDir.startsWith(themesRoot.toAbsolutePath().normalize())) {
            throw new SecurityException("Overlay path escaped themes root: " + overlayDir);
        }
        Files.createDirectories(overlayDir);

        // Symlink live template assets (NEVER symlink ui-plugin to avoid duplicate Console workbenches!)
        ensureSymlinkOrReplace(overlayDir.resolve("templates"), worktreePath.resolve("templates"));

        Path i18nSource = worktreePath.resolve("i18n");
        Path i18nTarget = overlayDir.resolve("i18n");
        if (Files.isDirectory(i18nSource)) {
            ensureSymlinkOrReplace(i18nTarget, i18nSource);
        } else {
            deletePathNoFollow(i18nTarget);
        }

        // Clean any accidentally present ui-plugin entry in overlay
        deletePathNoFollow(overlayDir.resolve("ui-plugin"));

        for (String candidate : SCREENSHOT_CANDIDATES) {
            Path src = worktreePath.resolve(candidate);
            Path dst = overlayDir.resolve(candidate);
            if (Files.isRegularFile(src)) {
                ensureSymlinkOrReplace(dst, src);
            } else {
                deletePathNoFollow(dst);
            }
        }

        // Rewrite theme.yaml with shadow identifiers
        writeRewrittenThemeYaml(
            worktreePath.resolve("theme.yaml"),
            overlayDir.resolve("theme.yaml"),
            shadowThemeName,
            displayName,
            shadowVersion,
            shadowSettingName,
            shadowConfigMapName
        );

        // Rewrite settings.yaml if present
        Path settingsOut = overlayDir.resolve("settings.yaml");
        if (meta.hasSettingsYaml()) {
            writeRewrittenSettingsYaml(worktreePath.resolve("settings.yaml"), settingsOut, shadowSettingName);
        } else {
            deletePathNoFollow(settingsOut);
        }

        // Rewrite annotations.yaml if present
        Path annotationsOut = overlayDir.resolve("annotations.yaml");
        if (meta.hasAnnotationsYaml()) {
            writeRewrittenAnnotationsYaml(worktreePath.resolve("annotations.yaml"), annotationsOut, shadowThemeName);
        } else {
            deletePathNoFollow(annotationsOut);
        }

        return new OverlayResult(
            shadowThemeName,
            shadowSettingName,
            shadowConfigMapName,
            meta.hasTemplates(),
            meta.hasUiPluginDist(),
            meta.uiPluginDistModifiedAt(),
            shadowVersion
        );
    }

    private Mono<Theme> upsertShadowThemeCr(
        ThemeWorktree wt,
        Theme baseTheme,
        OverlayResult result,
        boolean requestReload
    ) {
        String shadowName = result.shadowThemeName();
        String baseName = wt.getSpec().getBaseThemeName();
        String slug = wt.getSpec().getSlug();
        String displayName = "[WT] " + StringUtils.defaultIfBlank(wt.getSpec().getDisplayName(), slug);

        return client.fetch(Theme.class, shadowName)
            .flatMap(existing -> {
                if (!isManagedShadow(existing)) {
                    return Mono.error(new IllegalStateException(
                        "Refusing to overwrite non-managed theme: " + shadowName
                    ));
                }
                applyShadowSpecAndMeta(existing, baseTheme, result, baseName, slug, displayName, requestReload);
                return client.update(existing);
            })
            .switchIfEmpty(Mono.defer(() -> {
                var theme = new Theme();
                var meta = new Metadata();
                meta.setName(shadowName);
                theme.setMetadata(meta);
                theme.setSpec(new Theme.ThemeSpec());
                applyShadowSpecAndMeta(theme, baseTheme, result, baseName, slug, displayName, requestReload);
                return client.create(theme);
            }));
    }

    private void applyShadowSpecAndMeta(
        Theme target,
        Theme baseTheme,
        OverlayResult result,
        String baseName,
        String slug,
        String displayName,
        boolean requestReload
    ) {
        var meta = target.getMetadata();
        Map<String, String> labels = meta.getLabels() != null ? new HashMap<>(meta.getLabels()) : new HashMap<>();
        labels.put(ThemeWorktree.MANAGED_LABEL, "true");
        labels.put(ThemeWorktree.SLUG_LABEL, slug);
        labels.put(ThemeWorktree.BASE_THEME_LABEL, baseName);
        meta.setLabels(labels);

        Map<String, String> annotations = meta.getAnnotations() != null
            ? new HashMap<>(meta.getAnnotations())
            : new HashMap<>();
        if (requestReload) {
            annotations.put(Theme.REQUEST_RELOAD_ANNOTATION, Instant.now().toString());
        }
        meta.setAnnotations(annotations);

        var spec = target.getSpec() != null ? target.getSpec() : new Theme.ThemeSpec();
        var baseSpec = baseTheme != null ? baseTheme.getSpec() : null;
        spec.setDisplayName(displayName);
        spec.setVersion(result.version());
        spec.setRequires(baseSpec != null && StringUtils.isNotBlank(baseSpec.getRequires())
            ? baseSpec.getRequires() : ">=2.28.0");
        spec.setDescription("Worktree 影子预览主题 (" + baseName + " / " + slug + ")");
        if (baseSpec != null && baseSpec.getAuthor() != null) {
            spec.setAuthor(baseSpec.getAuthor());
        } else {
            var author = new Theme.Author();
            author.setName("Theme Worktree");
            spec.setAuthor(author);
        }
        spec.setSettingName(result.shadowSettingName());
        spec.setConfigMapName(result.shadowConfigMapName());
        if (baseSpec != null) {
            spec.setCustomTemplates(baseSpec.getCustomTemplates());
            spec.setHomepage(baseSpec.getHomepage());
            spec.setRepo(baseSpec.getRepo());
            spec.setLogo(baseSpec.getLogo());
        }
        target.setSpec(spec);
    }

    public Mono<Void> cleanupShadowTheme(String shadowThemeName) {
        if (StringUtils.isBlank(shadowThemeName)) {
            return Mono.empty();
        }
        return client.fetch(Theme.class, shadowThemeName)
            .flatMap(theme -> {
                if (!isManagedShadow(theme)) {
                    log.warn("Refusing to delete non-managed theme: {}", shadowThemeName);
                    return Mono.just(false);
                }
                return client.delete(theme).thenReturn(true);
            })
            .defaultIfEmpty(true)
            .flatMap(canDeleteOverlay -> {
                if (!Boolean.TRUE.equals(canDeleteOverlay)) {
                    return Mono.empty();
                }
                return Mono.fromRunnable(() -> {
                    try {
                        Path themesRoot = getThemesRoot().toAbsolutePath().normalize();
                        Path overlayDir = themesRoot.resolve(shadowThemeName).normalize();
                        if (overlayDir.startsWith(themesRoot)
                            && !overlayDir.equals(themesRoot)
                            && shadowThemeName.startsWith("wt-")) {
                            deletePathNoFollow(overlayDir);
                        }
                    } catch (IOException e) {
                        log.warn("Failed to remove overlay directory for {}: {}", shadowThemeName, e.getMessage());
                    }
                }).subscribeOn(Schedulers.boundedElastic()).then();
            });
    }

    public Mono<Void> cleanupAllManagedShadows() {
        return client.listAll(Theme.class, ListOptions.builder().build(), org.springframework.data.domain.Sort.unsorted())
            .filter(WorktreeOverlayManager::isManagedShadow)
            .flatMap(theme -> cleanupShadowTheme(theme.getMetadata().getName()))
            .then();
    }

    /**
     * Reconcile orphan managed shadow Theme CRs and stale {@code wt-*} overlay directories left behind
     * when a {@link ThemeWorktree} CR is deleted externally. Only touches Themes labeled
     * {@code worktree.roozen.top/managed=true} and non-symlink {@code wt-*} overlay directories not
     * referenced by any active worktree.
     */
    public Mono<Integer> cleanupOrphanManagedShadows(Set<String> activeShadowThemeNames) {
        return cleanupOrphanManagedShadows(activeShadowThemeNames, DEFAULT_ORPHAN_DIR_GRACE_PERIOD);
    }

    Mono<Integer> cleanupOrphanManagedShadows(Set<String> activeShadowThemeNames, Duration orphanDirGracePeriod) {
        Set<String> active = activeShadowThemeNames != null ? activeShadowThemeNames : Set.of();
        Duration grace = orphanDirGracePeriod != null ? orphanDirGracePeriod : DEFAULT_ORPHAN_DIR_GRACE_PERIOD;
        Set<String> cleanedCrNames = ConcurrentHashMap.newKeySet();
        Set<String> nonManagedThemeNames = ConcurrentHashMap.newKeySet();
        AtomicInteger orphanCrCount = new AtomicInteger(0);

        return client.listAll(Theme.class, ListOptions.builder().build(), org.springframework.data.domain.Sort.unsorted())
            .filter(theme -> theme != null && theme.getMetadata() != null && StringUtils.isNotBlank(theme.getMetadata().getName()))
            .filter(theme -> {
                String name = theme.getMetadata().getName();
                if (!isManagedShadow(theme)) {
                    // Protect non-managed themes whose name happens to start with "wt-" from orphan dir cleanup.
                    nonManagedThemeNames.add(name);
                    return false;
                }
                return name.startsWith("wt-") && !active.contains(name);
            })
            .concatMap(theme -> {
                String name = theme.getMetadata().getName();
                cleanedCrNames.add(name);
                return cleanupShadowTheme(name)
                    .doOnSuccess(ignored -> orphanCrCount.incrementAndGet())
                    .onErrorResume(e -> {
                        log.warn("Failed cleaning orphan shadow theme {}: {}", name, e.getMessage());
                        return Mono.empty();
                    });
            })
            .then(Mono.fromCallable(() -> {
                int removedDirs = 0;
                Path themesRoot = getThemesRoot().toAbsolutePath().normalize();
                if (!Files.isDirectory(themesRoot, LinkOption.NOFOLLOW_LINKS)) {
                    return 0;
                }
                Instant cutoff = Instant.now().minus(grace);
                try (var stream = Files.list(themesRoot)) {
                    for (Path child : stream.toList()) {
                        Path fileNamePath = child.getFileName();
                        if (fileNamePath == null) {
                            continue;
                        }
                        String name = fileNamePath.toString();
                        if (!name.startsWith("wt-")
                            || active.contains(name)
                            || cleanedCrNames.contains(name)
                            || nonManagedThemeNames.contains(name)) {
                            continue;
                        }
                        Path normalizedChild = child.toAbsolutePath().normalize();
                        if (!normalizedChild.startsWith(themesRoot) || normalizedChild.equals(themesRoot)) {
                            continue;
                        }
                        // Never follow symlinks when scanning orphan overlay directories.
                        if (!Files.isDirectory(normalizedChild, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        Instant lastModified = Files.getLastModifiedTime(normalizedChild, LinkOption.NOFOLLOW_LINKS)
                            .toInstant();
                        if (!grace.isZero() && lastModified.isAfter(cutoff)) {
                            continue;
                        }
                        deletePathNoFollow(normalizedChild);
                        removedDirs++;
                        log.info("Removed orphan overlay directory: {}", name);
                    }
                } catch (IOException e) {
                    log.warn("Failed scanning orphan overlay directories in {}: {}", themesRoot, e.getMessage());
                }
                return removedDirs;
            }).subscribeOn(Schedulers.boundedElastic()).timeout(IO_TIMEOUT).onErrorReturn(0))
            .map(dirCount -> orphanCrCount.get() + dirCount);
    }

    public static boolean isManagedShadow(Theme theme) {
        if (theme == null || theme.getMetadata() == null || theme.getMetadata().getLabels() == null) {
            return false;
        }
        return "true".equalsIgnoreCase(theme.getMetadata().getLabels().get(ThemeWorktree.MANAGED_LABEL));
    }

    private void ensureSymlinkOrReplace(Path link, Path target) throws IOException {
        if (Files.isSymbolicLink(link)) {
            Path existingTarget = Files.readSymbolicLink(link);
            if (existingTarget.equals(target)) {
                return;
            }
            Files.delete(link);
        } else if (Files.exists(link)) {
            deletePathNoFollow(link);
        }
        Files.createSymbolicLink(link, target);
    }

    void deletePathNoFollow(Path path) throws IOException {
        if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(path);
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    @SuppressWarnings("unchecked")
    private void writeRewrittenThemeYaml(
        Path src,
        Path dst,
        String shadowThemeName,
        String displayName,
        String version,
        String shadowSettingName,
        String shadowConfigMapName
    ) throws IOException {
        Yaml reader = createSafeYaml();
        Map<String, Object> doc = (Map<String, Object>) reader.load(Files.readString(src, StandardCharsets.UTF_8));
        if (doc == null) {
            doc = new LinkedHashMap<>();
        }
        Map<String, Object> metadata = ensureMap(doc, "metadata");
        metadata.put("name", shadowThemeName);

        Map<String, Object> spec = ensureMap(doc, "spec");
        spec.put("displayName", displayName);
        spec.put("version", version);
        if (shadowSettingName != null) {
            spec.put("settingName", shadowSettingName);
        } else {
            spec.remove("settingName");
        }
        if (shadowConfigMapName != null) {
            spec.put("configMapName", shadowConfigMapName);
        } else {
            spec.remove("configMapName");
        }
        Files.writeString(dst, createDumperYaml().dump(doc), StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private void writeRewrittenSettingsYaml(Path src, Path dst, String shadowSettingName) throws IOException {
        Yaml reader = createSafeYaml();
        Map<String, Object> doc = (Map<String, Object>) reader.load(Files.readString(src, StandardCharsets.UTF_8));
        if (doc == null) {
            return;
        }
        Map<String, Object> metadata = ensureMap(doc, "metadata");
        metadata.put("name", shadowSettingName);
        Files.writeString(dst, createDumperYaml().dump(doc), StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private void writeRewrittenAnnotationsYaml(Path src, Path dst, String shadowThemeName) throws IOException {
        Yaml reader = createSafeYaml();
        String content = Files.readString(src, StandardCharsets.UTF_8);
        List<Object> docs = new ArrayList<>();
        for (Object item : reader.loadAll(content)) {
            if (item instanceof Map<?, ?> rawMap) {
                Map<String, Object> doc = (Map<String, Object>) rawMap;
                Map<String, Object> metadata = ensureMap(doc, "metadata");
                Object origName = metadata.get("name");
                if (origName != null) {
                    metadata.put("name", shadowThemeName + "-" + origName);
                }
                Map<String, Object> labels = ensureMap(metadata, "labels");
                labels.put(Theme.THEME_NAME_LABEL, shadowThemeName);
                docs.add(doc);
            }
        }
        if (!docs.isEmpty()) {
            Files.writeString(dst, createDumperYaml().dumpAll(docs.iterator()), StandardCharsets.UTF_8);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> ensureMap(Map<String, Object> parent, String key) {
        Object existing = parent.get(key);
        if (existing instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        parent.put(key, created);
        return created;
    }

    private Yaml createSafeYaml() {
        return new Yaml(new SafeConstructor(new LoaderOptions()));
    }

    private Yaml createDumperYaml() {
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setIndent(2);
        Representer representer = new Representer(options);
        return new Yaml(representer, options);
    }
}
