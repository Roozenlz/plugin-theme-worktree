package top.roozen.themeworktree.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.AnnotationSetting;
import run.halo.app.core.extension.Theme;
import run.halo.app.extension.ConfigMap;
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
        String version,
        boolean hasAnnotationsYaml,
        Set<String> expectedAnnotationNames
    ) {
        public OverlayResult(
            String shadowThemeName,
            String shadowSettingName,
            String shadowConfigMapName,
            boolean hasTemplates,
            boolean hasUiPluginDist,
            Instant uiPluginDistModifiedAt,
            String version
        ) {
            this(
                shadowThemeName,
                shadowSettingName,
                shadowConfigMapName,
                hasTemplates,
                hasUiPluginDist,
                uiPluginDistModifiedAt,
                version,
                false,
                Set.of()
            );
        }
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
            .flatMap(result -> upsertShadowThemeCr(wt, baseTheme, result, requestReload)
                .then(cleanupStaleAnnotationSettings(result.shadowThemeName(), result.expectedAnnotationNames()))
                .thenReturn(result));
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
            throw new NoSuchFileException("Worktree directory does not exist: " + worktreePath);
        }

        WorktreeMetadataParser.ParseResult parseResult = metadataParser.parseDetailed(worktreePath);
        if (!parseResult.isValid()) {
            throw new WorktreeInvalidManifestException(
                StringUtils.defaultIfBlank(parseResult.errorMessage(), "Missing or invalid theme manifest in " + worktreePath)
            );
        }
        var meta = parseResult.metadata();
        if (!meta.hasTemplates()) {
            throw new WorktreeInvalidManifestException("Missing templates directory in " + worktreePath);
        }

        Path themeSrc;
        Optional<Path> settingsSrcOpt;
        Optional<Path> annotationsSrcOpt;
        try {
            themeSrc = WorktreeMetadataParser.resolveSingleManifestFile(worktreePath, "theme")
                .orElseThrow(() -> new WorktreeInvalidManifestException("Missing theme.yaml or theme.yml in " + worktreePath));
            settingsSrcOpt = WorktreeMetadataParser.resolveSingleManifestFile(worktreePath, "settings");
            annotationsSrcOpt = WorktreeMetadataParser.resolveSingleManifestFile(worktreePath, "annotations");
        } catch (IllegalStateException e) {
            throw new WorktreeInvalidManifestException(e.getMessage());
        }

        String shadowThemeName = WorktreePathSecurity.buildShadowThemeName(baseName, slug);
        String shadowSettingName = settingsSrcOpt.isPresent() ? shadowThemeName + "-setting" : null;
        String shadowConfigMapName = settingsSrcOpt.isPresent() ? shadowThemeName + "-config" : null;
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

        // Rewrite manifests (theme/settings/annotations, .yaml or .yml) atomically and clean opposite suffixes
        Set<String> expectedAnnotationNames = rewriteManifestFiles(
            worktreePath,
            overlayDir,
            themeSrc,
            settingsSrcOpt,
            annotationsSrcOpt,
            shadowThemeName,
            displayName,
            shadowVersion,
            shadowSettingName,
            shadowConfigMapName
        );

        return new OverlayResult(
            shadowThemeName,
            shadowSettingName,
            shadowConfigMapName,
            meta.hasTemplates(),
            meta.hasUiPluginDist(),
            meta.uiPluginDistModifiedAt(),
            shadowVersion,
            annotationsSrcOpt.isPresent(),
            expectedAnnotationNames
        );
    }

    Set<String> rewriteManifestFiles(
        Path worktreePath,
        Path overlayDir,
        Path themeSrc,
        Optional<Path> settingsSrcOpt,
        Optional<Path> annotationsSrcOpt,
        String shadowThemeName,
        String displayName,
        String shadowVersion,
        String shadowSettingName,
        String shadowConfigMapName
    ) throws IOException {
        Files.createDirectories(overlayDir);

        // Rewrite theme.yaml/theme.yml with shadow identifiers and remove opposite suffix
        String themeFileName = themeSrc.getFileName().toString();
        deletePathNoFollow(overlayDir.resolve(oppositeYamlSuffix(themeFileName)));
        writeRewrittenThemeYaml(
            themeSrc,
            overlayDir.resolve(themeFileName),
            shadowThemeName,
            displayName,
            shadowVersion,
            shadowSettingName,
            shadowConfigMapName
        );

        // Rewrite settings.yaml/settings.yml if present; otherwise delete both suffixes
        if (settingsSrcOpt.isPresent()) {
            Path settingsSrc = settingsSrcOpt.get();
            String settingsFileName = settingsSrc.getFileName().toString();
            deletePathNoFollow(overlayDir.resolve(oppositeYamlSuffix(settingsFileName)));
            writeRewrittenSettingsYaml(settingsSrc, overlayDir.resolve(settingsFileName), shadowSettingName);
        } else {
            deletePathNoFollow(overlayDir.resolve("settings.yaml"));
            deletePathNoFollow(overlayDir.resolve("settings.yml"));
        }

        // Rewrite annotations.yaml/annotations.yml if present; otherwise delete both suffixes
        Set<String> expectedAnnotationNames = Set.of();
        if (annotationsSrcOpt.isPresent()) {
            Path annotationsSrc = annotationsSrcOpt.get();
            String annotationsFileName = annotationsSrc.getFileName().toString();
            deletePathNoFollow(overlayDir.resolve(oppositeYamlSuffix(annotationsFileName)));
            expectedAnnotationNames = writeRewrittenAnnotationsYaml(
                annotationsSrc, overlayDir.resolve(annotationsFileName), shadowThemeName
            );
        } else {
            deletePathNoFollow(overlayDir.resolve("annotations.yaml"));
            deletePathNoFollow(overlayDir.resolve("annotations.yml"));
        }
        return expectedAnnotationNames;
    }

    private static String oppositeYamlSuffix(String fileName) {
        return fileName.endsWith(".yml")
            ? fileName.substring(0, fileName.length() - 4) + ".yaml"
            : fileName.substring(0, fileName.length() - 5) + ".yml";
    }

    Mono<Theme> upsertShadowThemeCr(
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
                Map<String, String> existingLabels = existing.getMetadata() != null
                    ? existing.getMetadata().getLabels()
                    : null;
                if (existingLabels != null) {
                    String existingSlug = existingLabels.get(ThemeWorktree.SLUG_LABEL);
                    if (StringUtils.isNotBlank(existingSlug) && !existingSlug.equalsIgnoreCase(slug)) {
                        return Mono.error(new WorktreeConflictException(
                            "影子主题 " + shadowName + " 已归属其他 slug (" + existingSlug + ")，拒绝覆盖 (" + slug + ")"
                        ));
                    }
                    String existingBase = existingLabels.get(ThemeWorktree.BASE_THEME_LABEL);
                    if (StringUtils.isNotBlank(existingBase) && !existingBase.equalsIgnoreCase(baseName)) {
                        return Mono.error(new WorktreeConflictException(
                            "影子主题 " + shadowName + " 已归属其他主主题 (" + existingBase + ")，拒绝覆盖 (" + baseName + ")"
                        ));
                    }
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

    Mono<Void> cleanupStaleAnnotationSettings(String shadowThemeName, Set<String> expectedAnnotationNames) {
        if (StringUtils.isBlank(shadowThemeName) || !shadowThemeName.startsWith("wt-")) {
            return Mono.empty();
        }
        Set<String> expected = expectedAnnotationNames != null ? expectedAnnotationNames : Set.of();
        return client.listAll(AnnotationSetting.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(as -> as != null && as.getMetadata() != null && StringUtils.isNotBlank(as.getMetadata().getName()))
            .filter(as -> {
                Map<String, String> labels = as.getMetadata().getLabels();
                return labels != null && shadowThemeName.equals(labels.get(Theme.THEME_NAME_LABEL));
            })
            .filter(as -> !expected.contains(as.getMetadata().getName()))
            .concatMap(as -> client.delete(as)
                .doOnSuccess(ignored -> log.debug(
                    "Deleted stale AnnotationSetting {} for shadow theme {}",
                    as.getMetadata().getName(), shadowThemeName
                ))
                .onErrorResume(e -> {
                    log.warn(
                        "Failed deleting stale AnnotationSetting {} for {}: {}",
                        as.getMetadata().getName(), shadowThemeName, e.getMessage()
                    );
                    return Mono.empty();
                }))
            .then()
            .onErrorResume(e -> {
                log.warn("Failed cleaning stale AnnotationSettings for {}: {}", shadowThemeName, e.getMessage());
                return Mono.empty();
            });
    }

    public Mono<Void> cleanupShadowTheme(String shadowThemeName) {
        if (StringUtils.isBlank(shadowThemeName)) {
            return Mono.empty();
        }
        return loadNonManagedThemeConfigMaps()
            .flatMap(protectedConfigMaps -> cleanupShadowThemeInternal(shadowThemeName, protectedConfigMaps));
    }

    private Mono<Void> cleanupShadowThemeInternal(String shadowThemeName, Set<String> protectedConfigMaps) {
        record CleanupPlan(boolean canDelete, String configMapName, boolean allowUnlabeledDeclaredCm) {
        }

        return client.fetch(Theme.class, shadowThemeName)
            .flatMap(theme -> {
                if (!isManagedShadow(theme)) {
                    log.warn("Refusing to delete non-managed theme: {}", shadowThemeName);
                    return Mono.just(new CleanupPlan(false, null, false));
                }
                String declaredCm = theme.getSpec() != null ? theme.getSpec().getConfigMapName() : null;
                boolean declaredShadowCm = StringUtils.isNotBlank(declaredCm)
                    && declaredCm.startsWith("wt-")
                    && declaredCm.endsWith("-config");
                // Delete Theme CR first so Halo ThemeReconciler stops referencing its resources.
                return client.delete(theme)
                    .thenReturn(new CleanupPlan(
                        true,
                        StringUtils.isNotBlank(declaredCm) ? declaredCm : shadowThemeName + "-config",
                        declaredShadowCm
                    ));
            })
            .defaultIfEmpty(new CleanupPlan(true, shadowThemeName + "-config", false))
            .flatMap(plan -> {
                if (!plan.canDelete()) {
                    return Mono.empty();
                }
                Mono<Boolean> cmDelete = deleteShadowConfigMapIfSafe(
                    plan.configMapName(),
                    protectedConfigMaps,
                    plan.allowUnlabeledDeclaredCm()
                );
                return cmDelete.then(Mono.fromRunnable(() -> {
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
                }).subscribeOn(Schedulers.boundedElastic()).then());
            });
    }

    public Mono<Void> cleanupAllManagedShadows() {
        Set<String> protectedConfigMaps = ConcurrentHashMap.newKeySet();
        List<String> managedNames = new ArrayList<>();
        return client.listAll(Theme.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(theme -> theme != null && theme.getMetadata() != null && StringUtils.isNotBlank(theme.getMetadata().getName()))
            .doOnNext(theme -> {
                if (isManagedShadow(theme)) {
                    String name = theme.getMetadata().getName();
                    if (name.startsWith("wt-")) {
                        managedNames.add(name);
                    }
                } else if (theme.getSpec() != null && StringUtils.isNotBlank(theme.getSpec().getConfigMapName())) {
                    protectedConfigMaps.add(theme.getSpec().getConfigMapName());
                }
            })
            .then(Mono.defer(() -> reactor.core.publisher.Flux.fromIterable(managedNames)
                .concatMap(name -> cleanupShadowThemeInternal(name, protectedConfigMaps))
                .then()))
            .then(Mono.defer(() -> cleanupOrphanManagedConfigMaps(Set.of(), protectedConfigMaps, Set.of())))
            .then();
    }

    /**
     * Reconcile orphan managed shadow Theme CRs, orphan managed shadow ConfigMaps, and stale {@code wt-*}
     * overlay directories left behind when a {@link ThemeWorktree} CR is deleted externally. Only touches
     * Themes labeled {@code worktree.roozen.top/managed=true}, ConfigMaps passing double-verification,
     * and non-symlink {@code wt-*} overlay directories not referenced by any active worktree or non-managed theme.
     */
    public Mono<Integer> cleanupOrphanManagedShadows(Set<String> activeShadowThemeNames) {
        return cleanupOrphanManagedShadows(activeShadowThemeNames, DEFAULT_ORPHAN_DIR_GRACE_PERIOD);
    }

    Mono<Integer> cleanupOrphanManagedShadows(Set<String> activeShadowThemeNames, Duration orphanDirGracePeriod) {
        Set<String> active = activeShadowThemeNames != null ? activeShadowThemeNames : Set.of();
        Duration grace = orphanDirGracePeriod != null ? orphanDirGracePeriod : DEFAULT_ORPHAN_DIR_GRACE_PERIOD;
        Set<String> cleanedCrNames = ConcurrentHashMap.newKeySet();
        Set<String> cleanedConfigMaps = ConcurrentHashMap.newKeySet();
        Set<String> nonManagedThemeNames = ConcurrentHashMap.newKeySet();
        Set<String> protectedConfigMaps = ConcurrentHashMap.newKeySet();
        Set<String> activeConfigMaps = ConcurrentHashMap.newKeySet();
        for (String shadowName : active) {
            if (StringUtils.isNotBlank(shadowName)) {
                activeConfigMaps.add(shadowName + "-config");
            }
        }
        AtomicInteger orphanCrCount = new AtomicInteger(0);

        return client.listAll(Theme.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(theme -> theme != null && theme.getMetadata() != null && StringUtils.isNotBlank(theme.getMetadata().getName()))
            .filter(theme -> {
                String name = theme.getMetadata().getName();
                if (!isManagedShadow(theme)) {
                    // Protect non-managed themes whose name happens to start with "wt-" and their ConfigMaps.
                    nonManagedThemeNames.add(name);
                    if (theme.getSpec() != null && StringUtils.isNotBlank(theme.getSpec().getConfigMapName())) {
                        protectedConfigMaps.add(theme.getSpec().getConfigMapName());
                    }
                    return false;
                }
                if (active.contains(name)) {
                    if (theme.getSpec() != null && StringUtils.isNotBlank(theme.getSpec().getConfigMapName())) {
                        activeConfigMaps.add(theme.getSpec().getConfigMapName());
                    }
                    return false;
                }
                return name.startsWith("wt-");
            })
            .concatMap(theme -> {
                String name = theme.getMetadata().getName();
                cleanedCrNames.add(name);
                if (theme.getSpec() != null && StringUtils.isNotBlank(theme.getSpec().getConfigMapName())) {
                    cleanedConfigMaps.add(theme.getSpec().getConfigMapName());
                } else {
                    cleanedConfigMaps.add(name + "-config");
                }
                return cleanupShadowThemeInternal(name, protectedConfigMaps)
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
            .flatMap(dirCount -> cleanupOrphanManagedConfigMaps(activeConfigMaps, protectedConfigMaps, cleanedConfigMaps)
                .map(cmCount -> orphanCrCount.get() + dirCount + cmCount));
    }

    private Mono<Integer> cleanupOrphanManagedConfigMaps(
        Set<String> activeConfigMaps,
        Set<String> protectedConfigMaps,
        Set<String> alreadyProcessedConfigMaps
    ) {
        AtomicInteger removedCms = new AtomicInteger(0);
        return client.listAll(ConfigMap.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(cm -> cm != null && cm.getMetadata() != null && StringUtils.isNotBlank(cm.getMetadata().getName()))
            .filter(WorktreeOverlayManager::isManagedConfigMap)
            .filter(cm -> {
                String name = cm.getMetadata().getName();
                return name.startsWith("wt-")
                    && name.endsWith("-config")
                    && !protectedConfigMaps.contains(name)
                    && !activeConfigMaps.contains(name)
                    && !alreadyProcessedConfigMaps.contains(name);
            })
            .concatMap(cm -> client.delete(cm)
                .doOnSuccess(ignored -> {
                    removedCms.incrementAndGet();
                    log.info("Removed orphan shadow ConfigMap: {}", cm.getMetadata().getName());
                })
                .onErrorResume(e -> {
                    log.warn("Failed deleting orphan shadow ConfigMap {}: {}", cm.getMetadata().getName(), e.getMessage());
                    return Mono.empty();
                }))
            .then(Mono.fromSupplier(removedCms::get))
            .onErrorResume(e -> {
                log.warn("Failed scanning orphan shadow ConfigMaps: {}", e.getMessage());
                return Mono.just(0);
            });
    }

    private Mono<Set<String>> loadNonManagedThemeConfigMaps() {
        return client.listAll(Theme.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(theme -> theme != null && !isManagedShadow(theme))
            .filter(theme -> theme.getSpec() != null && StringUtils.isNotBlank(theme.getSpec().getConfigMapName()))
            .map(theme -> theme.getSpec().getConfigMapName())
            .collect(java.util.stream.Collectors.toSet());
    }

    private Mono<Boolean> deleteShadowConfigMapIfSafe(
        String configMapName,
        Set<String> protectedConfigMaps,
        boolean allowUnlabeledDeclaredByManagedTheme
    ) {
        if (StringUtils.isBlank(configMapName) || !configMapName.startsWith("wt-")) {
            return Mono.just(false);
        }
        if (protectedConfigMaps != null && protectedConfigMaps.contains(configMapName)) {
            log.warn("Refusing to delete ConfigMap {} referenced by a non-managed theme", configMapName);
            return Mono.just(false);
        }
        return client.fetch(ConfigMap.class, configMapName)
            .flatMap(cm -> {
                boolean managedLabel = isManagedConfigMap(cm);
                boolean declaredMatch = allowUnlabeledDeclaredByManagedTheme && configMapName.endsWith("-config");
                if (!managedLabel && !declaredMatch) {
                    log.warn("Refusing to delete unlabeled/unverified ConfigMap: {}", configMapName);
                    return Mono.just(false);
                }
                return client.delete(cm)
                    .doOnSuccess(ignored -> log.debug("Deleted shadow ConfigMap: {}", configMapName))
                    .thenReturn(true);
            })
            .defaultIfEmpty(false)
            .onErrorResume(e -> {
                log.warn("Failed deleting shadow ConfigMap {}: {}", configMapName, e.getMessage());
                return Mono.just(false);
            });
    }

    public static boolean isManagedConfigMap(ConfigMap cm) {
        if (cm == null || cm.getMetadata() == null || cm.getMetadata().getLabels() == null) {
            return false;
        }
        return "true".equalsIgnoreCase(cm.getMetadata().getLabels().get(ThemeWorktree.MANAGED_LABEL));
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
        writeFileAtomically(dst, createDumperYaml().dump(doc));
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
        writeFileAtomically(dst, createDumperYaml().dump(doc));
    }

    @SuppressWarnings("unchecked")
    private Set<String> writeRewrittenAnnotationsYaml(Path src, Path dst, String shadowThemeName) throws IOException {
        Yaml reader = createSafeYaml();
        String content = Files.readString(src, StandardCharsets.UTF_8);
        List<Object> docs = new ArrayList<>();
        Set<String> expectedNames = ConcurrentHashMap.newKeySet();
        for (Object item : reader.loadAll(content)) {
            if (item instanceof Map<?, ?> rawMap) {
                Map<String, Object> doc = (Map<String, Object>) rawMap;
                Map<String, Object> metadata = ensureMap(doc, "metadata");
                Object origName = metadata.get("name");
                if (origName != null) {
                    String rewrittenName = shadowThemeName + "-" + origName;
                    metadata.put("name", rewrittenName);
                    expectedNames.add(rewrittenName);
                }
                Map<String, Object> labels = ensureMap(metadata, "labels");
                labels.put(Theme.THEME_NAME_LABEL, shadowThemeName);
                docs.add(doc);
            }
        }
        if (!docs.isEmpty()) {
            writeFileAtomically(dst, createDumperYaml().dumpAll(docs.iterator()));
        } else {
            deletePathNoFollow(dst);
        }
        return Set.copyOf(expectedNames);
    }

    /**
     * Write UTF-8 content atomically into {@code target}. Removes a pre-existing symlink at {@code target}
     * first so writes never traverse into the read-only source worktree.
     */
    void writeFileAtomically(Path target, String content) throws IOException {
        Path normalized = target.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent == null) {
            throw new IOException("Target file has no parent directory: " + normalized);
        }
        Files.createDirectories(parent);
        if (Files.isSymbolicLink(normalized)) {
            Files.delete(normalized);
        }
        Path tempFile = Files.createTempFile(parent, ".wt-tmp-", ".tmp");
        try {
            Files.writeString(tempFile, content, StandardCharsets.UTF_8);
            try {
                Files.move(tempFile, normalized, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile, normalized, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tempFile);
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
